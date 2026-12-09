package att.server;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.fail;

/** Shared fixtures for the ServerRuntime test classes. Each class still runs in its own JVM. */
final class ServerRuntimeTestSupport {
    private ServerRuntimeTestSupport() {}

    /** Execution-only fake launchers still need a valid configuration-resolution protocol. */
    static ServerRuntime.WorkerProcessLauncher resolvingConfiguration(ServerRuntime.WorkerProcessLauncher execution) {
        return resolvingConfiguration(execution,null);
    }

    static ServerRuntime.WorkerProcessLauncher resolvingConfiguration(ServerRuntime.WorkerProcessLauncher execution,
            Path sourceOperationErrorFile) {
        return builder -> {
            if (!builder.command().contains("--inspection-daemon")) return execution.start(builder);
            ProcessBuilder configuration=new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                    ConfigurationProcess.class.getName());
            if(sourceOperationErrorFile!=null)configuration.command().add(sourceOperationErrorFile.toString());
            return configuration.start();
        };
    }

    public static class ConfigurationProcess {
        public static void main(String[] args) throws Exception {
            Path sourceOperationErrorFile=args.length==0?null:Path.of(args[0]);
            var reader = new java.io.BufferedReader(new java.io.InputStreamReader(System.in, java.nio.charset.StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                var request = ServerRuntime.JSON.readTree(line);
                if("source-operation".equals(request.path("inspectionAction").asText())) {
                    String sourceOperationError=sourceOperationErrorFile==null||!Files.isRegularFile(sourceOperationErrorFile)
                            ?null:Files.readString(sourceOperationErrorFile).trim();
                    if(sourceOperationError==null||sourceOperationError.isBlank())sourceOperation(request);
                    else {
                        System.out.println(ServerRuntime.JSON.writeValueAsString(Map.of("type","DIAGNOSTIC",
                                "code",sourceOperationError,"summary","fixture source operation failure",
                                "protectedCause","java.io.IOException: selected dependency capture failed\n"
                                        +"\\tat fixture.SourceClosure.capture(SourceClosure.java:42)\n"
                                        +"Caused by: java.lang.IllegalStateException: token=visible-canary\n"
                                        +"Suppressed: java.io.IOException: cleanup failed\n")));
                        System.out.println(ServerRuntime.JSON.writeValueAsString(Map.of("type","RESULT","status","ERROR","exitCode",1)));
                        System.out.flush();
                        continue;
                    }
                    continue;
                }
                if("run-input".equals(request.path("inspectionAction").asText())) {
                    Map<String,Object> evidence=Map.of("selectedCaseIds",List.of("cases.default.C1"),
                            "revisionDigest","b".repeat(64));
                    System.out.println(ServerRuntime.JSON.writeValueAsString(Map.of("type","RESULT","status","PASS","exitCode",0,
                            "result",Map.of("summary",Map.of("inspection",evidence)))));
                    System.out.flush();
                    continue;
                }
                if("revision".equals(request.path("inspectionAction").asText())) {
                    Map<String,Object> evidence=Map.of("revisionDigest","b".repeat(64),
                            "packageSourceRevision","b".repeat(64),"executionRevisionDigest","b".repeat(64));
                    System.out.println(ServerRuntime.JSON.writeValueAsString(Map.of("type","RESULT","status","PASS","exitCode",0,
                            "result",Map.of("summary",Map.of("inspection",evidence)))));
                    System.out.flush();
                    continue;
                }
                if (!"package-configuration".equals(request.path("inspectionType").asText()) || !"resolve".equals(request.path("inspectionAction").asText()))
                    throw new IllegalArgumentException("Execution fixture only supports configuration resolution");
                String environment = request.path("environment").asText("SIT");
                Map<String,Object> evidence=new java.util.LinkedHashMap<>();evidence.put("environment",environment);
                evidence.put("environmentOrigin",request.hasNonNull("environment")?"request":"global");
                for(String key:List.of("configurationIdentity","manifestDigest","globalDigest","schemaRegistryDigest"))evidence.put(key,"a".repeat(64));
                evidence.put("packageRevision",request.path("expectedRevisionDigest").asText("b".repeat(64)));
                evidence.put("engineVersion","fixture");evidence.put("engineRevision","fixture");
                evidence.put("origins",Map.of("environment",evidence.get("environmentOrigin")));
                evidence.put("authoredPaths",Map.of("environment",request.hasNonNull("environment")?"request.environment":"config/config.yaml"));
                System.out.println(ServerRuntime.JSON.writeValueAsString(Map.of("type", "RESULT", "status", "PASS", "exitCode", 0,
                        "result", Map.of("summary", Map.of("inspection", evidence)))));
                System.out.flush();
            }
        }

        private static void sourceOperation(com.fasterxml.jackson.databind.JsonNode request) throws Exception {
            String operation=request.path("sourceOperation").asText();
            String packageId=request.path("sourceOperationPackageId").asText();
            String environment=request.path("sourceOperationEnvironment").asText("SIT");
            @SuppressWarnings("unchecked") Map<String,Object> revisions=ServerRuntime.JSON.convertValue(
                    request.path("sourceOperationRevisions"),Map.class);
            Map<String,Object> result=new java.util.LinkedHashMap<>();
            byte[] payload=null;
            if("effective-resolution".equals(operation)) {
                Path packageRoot=Path.of(request.path("packageRoot").asText());
                Path configFile=Path.of(request.path("config").asText());
                var resolution=new att.validation.SourceCandidateValidator().resolveEffective(packageId,environment,
                        packageRoot,configFile,att.config.RuntimeConfigPath.root(configFile),
                        ServerRuntime.JSON.convertValue(request.path("sourceOperationRevisions"),
                                att.server.api.source.SourceManagementContracts.RevisionSet.class));
                @SuppressWarnings("unchecked") Map<String,Object> resolved=ServerRuntime.JSON.convertValue(resolution,Map.class);
                result.putAll(resolved);
            } else if("execution-source-closure".equals(operation)) {
                String fingerprint=request.path("sourceOperationExpectedConfigurationIdentity").asText();
                if(fingerprint.isBlank()) {
                    Object effective=revisions.get("effectiveConfig");
                    if(effective instanceof Map<?,?>)fingerprint=String.valueOf(((Map<?,?>)effective).get("revision"));
                }
                result.put("schemaVersion","att-effective-resolution/v1");
                result.put("packageId",packageId);result.put("environment",environment);
                result.put("effectiveFingerprint",fingerprint);result.put("complete",Boolean.TRUE);
                result.put("revisions",revisions);result.put("origins",Map.of());
                result.put("semanticFingerprints",Map.of());result.put("bindings",List.of());
                result.put("dependencies",List.of());result.put("diagnostics",List.of());
                Path packageRoot=Path.of(request.path("packageRoot").asText());
                payload=att.template.FileExpressionResolver.FileExpressionSnapshot.empty(packageRoot).encodeApprovedReferences();
            } else if("candidate-package".equals(operation)||"candidate-central".equals(operation)) {
                result.put("schemaVersion","att-source-candidate-validation/v1");
                result.put("domain","candidate-package".equals(operation)?"PACKAGE_SOURCE":"CENTRAL_RUNTIME_CONFIG");
                result.put("scopeId",packageId);result.put("state","VALID");
                result.put("coverageComplete",Boolean.TRUE);result.put("executionEligible",Boolean.TRUE);
                result.put("validationFingerprint",request.path("sourceOperationValidationFingerprint").asText());
                result.put("revisions",revisions);result.put("dependencies",List.of());result.put("diagnostics",List.of());
            } else if("testcase-snapshot".equals(operation)) {
                payload="{}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                result.put("schemaVersion","att-source-snapshot/v1");
                result.put("workbookPath",request.path("sourceOperationWorkbookPath").asText());
                result.put("snapshotBytes",payload.length);
                result.put("snapshotSha256",sha256(payload));
            } else throw new IllegalArgumentException("Unsupported source operation in execution fixture: "+operation);
            Path artifactDirectory=Path.of(request.path("sourceOperationArtifactDirectory").asText());
            Map<String,Object> artifact=att.server.api.internal.WorkerInspectionArtifact.write(artifactDirectory,
                    ServerRuntime.JSON.writeValueAsBytes(result),payload);
            System.out.println(ServerRuntime.JSON.writeValueAsString(Map.of("type","RESULT","status","PASS","exitCode",0,
                    "result",Map.of("summary",Map.of("inspection",Map.of("sourceOperationArtifact",artifact))))));
            System.out.flush();
        }

        private static String sha256(byte[] bytes) throws Exception {
            byte[] digest=java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder result=new StringBuilder(digest.length*2);
            for(byte value:digest)result.append(String.format(java.util.Locale.ROOT,"%02x",value&0xff));
            return result.toString();
        }
    }

    static Map<String,Object> awaitUnifiedJob(ServerRuntime runtime,String id) throws Exception {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
        while(System.nanoTime()<deadline) {
            Map<String,Object> job=runtime.jobRecord(id);
            if(List.of("PASS","FAIL","ERROR","INVALID","CANCELLED").contains(job.get("status"))) {
                while(runtime.workers.getActiveCount()>0&&System.nanoTime()<deadline)Thread.sleep(10);
                return runtime.resultRecord(id);
            }
            Thread.sleep(20);
        }
        fail("RUN did not terminate: "+runtime.jobRecord(id));return Map.of();
    }

    static void addModuleJar(Path lib,String name,Path classes)throws Exception {
        Path target=lib.resolve(name+".jar");try(OutputStream file=Files.newOutputStream(target);JarOutputStream jar=new JarOutputStream(file);var paths=Files.walk(classes)) {
            paths.filter(Files::isRegularFile).forEach(path->{try{jar.putNextEntry(new JarEntry(classes.relativize(path).toString().replace('\\','/')));Files.copy(path,jar);jar.closeEntry();}catch(Exception e){throw new IllegalStateException(e);}});
        }
    }

    static void addWorkerClasspathJars(Path libs)throws Exception {
        Path runtime=libs.resolve("att-local-"+ServerBuildInfo.PRODUCT+".jar");
        if(!Files.exists(runtime))addModuleJar(libs,"att-local-"+ServerBuildInfo.PRODUCT,Path.of("att-engine/target/classes"));
        String classpath=System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"));
        for(String element:classpath.split(java.util.regex.Pattern.quote(System.getProperty("path.separator")))) {
            Path candidate=Path.of(element);
            if(Files.isRegularFile(candidate)&&candidate.toString().endsWith(".jar")&&!candidate.getFileName().toString().startsWith("att-worker-")&&!candidate.getFileName().toString().startsWith("att-engine-")) {
                Path target=libs.resolve(candidate.getFileName());if(!Files.exists(target))try{Files.createSymbolicLink(target,candidate);}catch(Exception unsupported){Files.copy(candidate,target);}
            }
        }
    }

    static void copySchemas(Path packageRoot)throws Exception {
        Path source=Path.of("schemas").toRealPath(),destination=packageRoot.resolve("schemas");
        try(var paths=Files.walk(source)) {
            for(Path path:(Iterable<Path>)paths::iterator) {
                Path target=destination.resolve(source.relativize(path));
                if(Files.isDirectory(path))Files.createDirectories(target);
                else {Files.createDirectories(target.getParent());Files.copy(path,target);}
            }
        }
    }

    static String yaml(Path path){return "'"+path.toAbsolutePath().toString().replace("'","''")+"'";}

    static final class MutableClock extends Clock {
        volatile Instant current=Instant.now();
        MutableClock(){}
        MutableClock(Instant initial){current=initial;}
        @Override public ZoneId getZone(){return java.time.ZoneOffset.UTC;}
        @Override public Clock withZone(ZoneId zone){return this;}
        @Override public Instant instant(){return current;}
        void advance(Duration duration){current=current.plus(duration);}
    }
}
