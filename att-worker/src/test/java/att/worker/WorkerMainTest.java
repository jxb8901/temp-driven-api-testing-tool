package att.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import att.api.DebugRequest;
import att.api.DebugResult;
import att.api.DefaultAttService;
import att.api.ExecutionEvent;
import att.api.LoadRequest;
import att.api.LoadResult;
import att.api.RunRequest;
import att.api.RunResult;
import att.resource.PackageResourceInspector;
import org.junit.jupiter.api.Test;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import org.junit.jupiter.api.io.TempDir;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Collections;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class WorkerMainTest {
    @TempDir Path temp;
    private final ObjectMapper mapper=new ObjectMapper();

    @Test void ordinaryWorkerStdoutIsCorrelatedToStderrWithoutTouchingProtocolOutput() throws Exception {
        java.io.ByteArrayOutputStream protocolBytes=new java.io.ByteArrayOutputStream();
        java.io.ByteArrayOutputStream stderrBytes=new java.io.ByteArrayOutputStream();
        java.io.PrintStream protocol=new java.io.PrintStream(protocolBytes,true,StandardCharsets.UTF_8.name());
        java.io.PrintStream stderr=new java.io.PrintStream(stderrBytes,true,StandardCharsets.UTF_8.name());
        java.lang.reflect.Constructor<WorkerMain> constructor=WorkerMain.class.getDeclaredConstructor(java.io.PrintStream.class);
        constructor.setAccessible(true);
        WorkerMain worker=constructor.newInstance(protocol);
        java.lang.reflect.Field job=WorkerMain.class.getDeclaredField("jobId");job.setAccessible(true);job.set(worker,"J0123456789ABCDEF");
        java.lang.reflect.Method redirect=WorkerMain.class.getDeclaredMethod("correlatedStderrView",java.io.PrintStream.class);
        redirect.setAccessible(true);
        java.io.PrintStream view=(java.io.PrintStream)redirect.invoke(worker,stderr);

        try(att.validation.DiagnosticLogContext.Scope ignored=att.validation.DiagnosticLogContext.bind(
                "REQ-SYNTHETIC","PKG-SYNTHETIC","SIT","PACKAGE","revision",null)) {
            view.println("ordinary synthetic Worker output");
            char[] oversized=new char[20000];
            java.util.Arrays.fill(oversized,'x');
            view.write(new String(oversized).getBytes(StandardCharsets.UTF_8));
            view.write('\n');
            view.flush();
        }

        String diagnostic=new String(stderrBytes.toByteArray(),StandardCharsets.UTF_8);
        assertTrue(diagnostic.contains("requestId=REQ-SYNTHETIC"),diagnostic);
        assertTrue(diagnostic.contains("jobId=J0123456789ABCDEF"),diagnostic);
        assertTrue(diagnostic.contains("packageId=PKG-SYNTHETIC environment=SIT"),diagnostic);
        assertTrue(diagnostic.contains("stage=worker.stdout-redirect"),diagnostic);
        assertTrue(diagnostic.contains("ordinary synthetic Worker output"),diagnostic);
        assertTrue(diagnostic.contains("worker output line truncated at 16384 bytes"),diagnostic);
        assertTrue(diagnostic.length()<1000,"Long Worker output is replaced by one bounded marker");
        assertEquals(0,protocolBytes.size(),"Ordinary output must not corrupt JSON protocol stdout");
    }

    @Test void sourceMutationClassificationPreservesPrimaryCauseAndSuppressedCleanupFailure() {
        java.io.IOException cleanup=new java.io.IOException("capture cleanup failed");
        IllegalStateException primary=new IllegalStateException("execution failed");
        primary.addSuppressed(cleanup);

        WorkerSourceSnapshot.SourceChangedException classified=WorkerSourceSnapshot.sourceChanged(primary);

        assertSame(primary,classified.getCause());
        assertSame(cleanup,classified.getCause().getSuppressed()[0]);
        assertEquals("The accepted source snapshot changed during Worker execution",classified.getMessage());
    }

    @Test void retiredAuthoringSourceWorkerRequestCannotReturnRawPackageBytes() throws Exception {
        String sourceCanary="retired-authoring-source-canary";
        Path root=temp.resolve("retired-authoring-worker");
        Files.createDirectories(root.resolve("config"));Files.createDirectories(root.resolve("templates/TARGET"));
        copyTree(Paths.get("schemas"),root.resolve("schemas"));
        Path config=root.resolve("config/config.yaml");
        Files.write(config,("schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments: {SIT: {}}\n"
                +"templates: {root: templates}\ntestcase: {root: testcase}\n").getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("templates/TARGET/template.yaml"),("schemaVersion: att-template/v3.6\nname: TARGET\n"
                +"description: "+sourceCanary+"\nactions: {note: {type: log, message: safe}}\n").getBytes(StandardCharsets.UTF_8));
        String resourceId;
        try(PackageResourceInspector inspector=new PackageResourceInspector(root,config,"SIT",
                Collections.<String>emptyList(),Collections.<String>emptyList(),Collections.<String>emptyList(),
                65536,262144,false,true,"safe-package-files",Collections.<String>emptyList(),false,
                Collections.<String>emptyList(),Collections.<String>emptyList())) {
            JsonNode page=mapper.valueToTree(inspector.inspect("list","template",null,null,0,100));
            resourceId=page.path("items").get(0).path("resourceId").asText();
            assertTrue(resourceId!=null&&!resourceId.trim().isEmpty(),page.toString());
        }
        Map<String,Object> request=fields("protocolVersion","att-worker/v1","jobId","retired-authoring-job",
                "command","inspect","packageRoot",root.toString(),"config",config.toString(),"environment","SIT",
                "inspectionAction","authoring-source","authoringSourceKind","resource","authoringResourceType","template",
                "inspectionResourceId",resourceId,"maxSourceBytes",65536,"maxResponseBytes",262144,
                "sourceBrowsingEnabled",true,"sourceBrowsingPolicy","safe-package-files",
                "sourceDenyGlobs",Collections.emptyList(),"sensitivePaths",Collections.emptyList(),
                "sensitiveFieldPatterns",Collections.emptyList(),"redactionEnabled",false);
        String java=Paths.get(System.getProperty("java.home"),"bin",isWindows()?"java.exe":"java").toString();
        Process process=new ProcessBuilder(java,"-cp",System.getProperty("java.class.path"),WorkerMain.class.getName()).start();
        process.getOutputStream().write(mapper.writeValueAsBytes(request));process.getOutputStream().close();
        String output=read(process.getInputStream()),error=read(process.getErrorStream());
        assertNotEquals(0,process.waitFor(),error+"\n"+output);
        assertFalse(output.contains(sourceCanary),output);
    }

    @Test void nativeSuiteInputHonorsConfiguredCustomFlowRootWithoutDefaultFlows() throws Exception {
        Path root=temp.resolve("native-suite-custom-flow-root");
        Files.createDirectories(root.resolve("config"));
        Files.createDirectories(root.resolve("custom-flows/payments"));
        Files.createDirectories(root.resolve("testcase/payments"));
        copyTree(Paths.get("schemas"),root.resolve("schemas"));
        Files.write(root.resolve("package.yaml"),
                ("schemaVersion: att-package/v2\nresources:\n  flowRoot: custom-flows\n  testcaseRoot: testcase\n")
                        .getBytes(StandardCharsets.UTF_8));
        Path config=root.resolve("config/config.yaml");
        Files.write(config,("schemaVersion: att-config/v2.15\nenvironment: SIT\n"
                +"templates: {root: templates}\ntestcase: {root: testcase}\n").getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("custom-flows/payments/flow.yaml"),
                ("schemaVersion: att-flow/v3.6\nid: payments.offline.v1\nname: Offline\n"
                        +"description: Custom flowRoot Worker Suite fixture.\n"
                        +"actions:\n  note:\n    type: log\n    message: custom-root\n").getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("testcase/payments/testcase.yaml"),
                ("schemaVersion: att-testcase/v1\nid: payments.offline\nflow: payments.offline.v1\n"
                        +"name: Offline\ndescription: Custom flowRoot suite fixture.\ninputs: {}\n")
                        .getBytes(StandardCharsets.UTF_8));
        assertFalse(Files.exists(root.resolve("flows")));
        assertFalse(Files.exists(root.resolve("templates")));

        Map<String,Object> inspectRequest=fields("protocolVersion","att-worker/v1","jobId","native-suite-custom-root",
                "command","inspect","packageRoot",root.toString(),"config",config.toString(),
                "registeredPackageId","custom","environment","SIT",
                "inspectionAction","native-suite-input",
                "nativeSuiteDefinitionIds",Collections.singletonList("payments.offline"),
                "nativeSuiteAll",Boolean.TRUE,
                "maxSourceBytes",1048576,"maxResponseBytes",262144,
                "safeTextSources",Collections.emptyList(),"externalTextSources",Collections.emptyList(),
                "externalSourceRoots",Collections.emptyList(),"redactionEnabled",true,
                "sensitivePaths",Collections.emptyList(),"sensitiveFieldPatterns",Collections.emptyList());
        JsonNode inspected=runWorkerInspection(inspectRequest).path("result").path("summary").path("inspection");
        assertEquals("ImplicitTestCaseSuite",inspected.path("kind").asText(),inspected.toString());
        assertEquals(1,inspected.path("selectedCount").asInt());
        assertEquals("payments.offline.default",inspected.path("selectedQualifiedCaseIds").path(0).asText());
        assertEquals("payments.offline.v1",inspected.path("cases").path(0).path("flowId").asText());
        assertEquals("testcase/payments/testcase.yaml",inspected.path("sourcePaths").path("payments.offline").asText());
        assertTrue(inspected.path("sourceRevisions").path("payments.offline").asText().matches("[0-9a-f]{64}"));

        Map<String,Object> pinnedSourcePaths=new LinkedHashMap<String,Object>();
        pinnedSourcePaths.put("payments.offline","testcase/payments/testcase.yaml");
        Map<String,Object> runRequest=fields("protocolVersion","att-worker/v1","jobId","native-suite-custom-root-run",
                "command","run","packageRoot",root.toString(),"config",config.toString(),
                "registeredPackageId","custom","environment","SIT",
                "nativeSuiteDefinitionIds",Collections.singletonList("payments.offline"),
                "nativeSuiteQualifiedCaseIds",Collections.singletonList("payments.offline.default"),
                "nativeSuiteSourcePaths",pinnedSourcePaths,
                "maxSourceBytes",1048576,"maxResponseBytes",262144,
                "safeTextSources",Collections.emptyList(),"externalTextSources",Collections.emptyList(),
                "externalSourceRoots",Collections.emptyList(),"redactionEnabled",true,
                "sensitivePaths",Collections.emptyList(),"sensitiveFieldPatterns",Collections.emptyList());
        JsonNode runResult=runWorkerInspection(runRequest);
        assertEquals("RESULT",runResult.path("type").asText(),runResult.toString());
        assertEquals("PASS",runResult.path("status").asText(),runResult.toString());
        assertEquals("PASS",runResult.path("result").path("status").asText(),runResult.toString());
        assertEquals("payments.offline.default",
                runResult.path("result").path("summary").path("cases").path(0).path("qualifiedCaseId").asText());
        assertEquals("payments.offline.v1",
                runResult.path("result").path("summary").path("cases").path(0).path("flowId").asText());
    }

    @Test void sourceOperationIdentityMismatchesRemainTypedWorkerProtocolConflicts() throws Exception {
        Path root=sourceOperationFixture("source-operation-identity-conflict");
        Path config=root.resolve("config/config.yaml");
        Path configArtifact=Files.createDirectories(temp.resolve("source-operation-config-artifact"));
        Map<String,Object> configRequest=sourceOperationWorkerRequest(root,configArtifact,"execution-source-closure");
        configRequest.put("sourceOperationExpectedExecutionRevisionDigest",workerExecutionRevision(root,config));
        configRequest.put("sourceOperationExpectedConfigurationIdentity","not-the-accepted-config");
        List<JsonNode> configEvents=runWorkerInspectionDaemon(configRequest);
        JsonNode configDiagnostic=diagnostic(configEvents);
        assertEquals("ATT-SOURCE-EXECUTION-REVISION-STALE",configDiagnostic.path("code").asText(),configEvents.toString());
        assertTrue(configDiagnostic.path("message").asText().contains(
                "The accepted effective Config identity changed before dependency capture."),configEvents.toString());
        try(java.util.stream.Stream<Path> files=Files.list(configArtifact)) { assertEquals(0,files.count()); }

        Path manifestArtifact=Files.createDirectories(temp.resolve("source-operation-manifest-artifact"));
        Map<String,Object> manifestRequest=sourceOperationWorkerRequest(root,manifestArtifact,"effective-resolution");
        manifestRequest.put("sourceOperationExpectedManifestDigest","not-the-accepted-manifest");
        List<JsonNode> manifestEvents=runWorkerInspectionDaemon(manifestRequest);
        JsonNode manifestDiagnostic=diagnostic(manifestEvents);
        assertEquals("ATT-SOURCE-EXECUTION-REVISION-STALE",manifestDiagnostic.path("code").asText(),manifestEvents.toString());
        assertTrue(manifestDiagnostic.path("message").asText().contains(
                "The accepted Package Manifest identity changed before dependency capture."),manifestEvents.toString());
        try(java.util.stream.Stream<Path> files=Files.list(manifestArtifact)) { assertEquals(0,files.count()); }
    }

    @Test void sourceOperationPostCaptureRevisionChangeUsesTypedConflict() throws Exception {
        Path root=sourceOperationFixture("source-operation-post-capture-stale");
        Path config=root.resolve("config/config.yaml");
        try(PackageResourceInspector inspector=new PackageResourceInspector(root,config,"SIT",
                Collections.<String>emptyList(),Collections.<String>emptyList(),Collections.<String>emptyList(),
                65536,262144,true,false,null,null,false,null,null)) {
            String acceptedRevision=inspector.executionRevisionDigest();
            Files.write(config,"\n# changed during dependency capture\n".getBytes(StandardCharsets.UTF_8),StandardOpenOption.APPEND);
            att.validation.DiagnosticException stale=assertThrows(att.validation.DiagnosticException.class,
                    ()->WorkerMain.verifySourceOperationRevision(inspector,acceptedRevision));
            assertEquals("ATT-SOURCE-EXECUTION-REVISION-STALE",stale.code());
            assertTrue(stale.getMessage().contains("The approved Package source revision changed during dependency capture."));
        }
    }

    @Test void nativeCasePreviewWorkerUsesReadOnlyExcelAdapterAndReturnsStructuredDiagnostics() throws Exception {
        Path root=temp.resolve("native-case-preview-worker");
        Files.createDirectories(root.resolve("config"));Files.createDirectories(root.resolve("templates/flows/checkout/v1"));
        Files.createDirectories(root.resolve("testcase/native"));copyTree(Paths.get("schemas"),root.resolve("schemas"));
        Path config=root.resolve("config/config.yaml");
        Files.write(config,("schemaVersion: att-config/v2.15\nenvironment: SIT\n"
                +"templates: {root: templates}\ntestcase: {root: testcase}\n").getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("templates/flows/checkout/v1/flow.yaml"),
                ("schemaVersion: att-flow/v3.6\nid: checkout.v1\nname: Checkout\ndescription: preview\nactions:\n"
                        +"  record: {type: log, message: preview-must-not-execute}\n").getBytes(StandardCharsets.UTF_8));
        Path workbookPath=root.resolve("testcase/native/cases.xlsx");
        writeNativePreviewWorkbook(workbookPath,"case-1",false);
        byte[] originalWorkbook=Files.readAllBytes(workbookPath);
        String definition="schemaVersion: att-testcase/v1\nid: native.case\nflow: checkout.v1\n"
                +"caseIdExpression: \"${DATA.id}\"\ndataSource:\n  type: excel\n"
                +"  path: testcase/native/cases.xlsx\n  sheet: Cases\n  headerRows: 1\n  caseId: ID\n"
                +"  dataColumns: id=ID, token=Token\n";
        Map<String,Object> request=nativePreviewWorkerRequest(root,config,definition);
        JsonNode valid=runWorkerInspection(request);
        JsonNode inspected=valid.path("result").path("summary").path("inspection");
        assertTrue(inspected.path("valid").asBoolean(),inspected.toString());
        assertEquals("excel",inspected.path("sourceType").asText());
        assertEquals("Cases",inspected.path("cases").path(0).path("provenance").path("sheet").asText());
        assertEquals(2,inspected.path("cases").path(0).path("provenance").path("row").asInt());
        assertEquals("[REDACTED_SECRET]",inspected.path("cases").path(0).path("inputs").path("token").asText());
        assertTrue(inspected.path("cases").path(0).path("redacted").asBoolean());
        assertEquals(sha256(originalWorkbook),inspected.path("workbookRevision").asText());
        assertArrayEquals(originalWorkbook,Files.readAllBytes(workbookPath));

        Path invalidWorkbook=root.resolve("testcase/native/invalid-cases.xlsx");
        writeNativePreviewWorkbook(invalidWorkbook,"case-1",true);
        Map<String,Object> invalidRequest=nativePreviewWorkerRequest(root,config,
                definition.replace("testcase/native/cases.xlsx","testcase/native/invalid-cases.xlsx"));
        JsonNode invalid=runWorkerInspection(invalidRequest).path("result").path("summary").path("inspection");
        JsonNode diagnostic=invalid.path("diagnostics").path(0);
        assertFalse(invalid.path("valid").asBoolean(),invalid.toString());
        assertEquals("Cases",diagnostic.path("sheet").asText());
        assertEquals(2,diagnostic.path("row").asInt());
        assertEquals(1,diagnostic.path("column").asInt());
        assertFalse(invalid.toString().contains("native-preview-secret-canary"));
    }

    @Test void missingCheckpointIsMarkedDegradedAfterExpectedInterval() throws Exception {
        try(WorkerMain.CheckpointProjection projection=new WorkerMain.CheckpointProjection(temp,"missing")) {
            Map<String,Object> progress=new java.util.LinkedHashMap<String,Object>();progress.put("elapsedMs",331_000L);
            long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while(!progress.containsKey("checkpointInterval") && System.nanoTime()<deadline) { projection.addTo(progress); if(!progress.containsKey("checkpointInterval"))Thread.sleep(10L); }
            assertEquals("DEGRADED",((Map<?,?>)progress.get("checkpointInterval")).get("state"));
        }
    }

    @Test void repeatedWorkerJvmsShareOneTrustedSchemaCacheAndRepairPartialExtraction() throws Exception {
        Path temporary=temp.resolve("trusted-schema-temp");
        Files.createDirectories(temporary);
        String javaExecutable=Paths.get(System.getProperty("java.home"),"bin",isWindows()?"java.exe":"java").toString();
        String classpath=System.getProperty("java.class.path");

        Process first=new ProcessBuilder(javaExecutable,"-Djava.io.tmpdir="+temporary.toAbsolutePath(),"-cp",classpath,
                TrustedSchemaCacheProcess.class.getName()).start();
        String firstOut=read(first.getInputStream());
        String firstErr=read(first.getErrorStream());
        assertEquals(0,first.waitFor(),firstErr+"\n"+firstOut);

        Path cacheBase;
        try(java.util.stream.Stream<Path> paths=Files.list(temporary)) {
            cacheBase=paths.filter(path->path.getFileName().toString().startsWith("att-trusted-schema-cache-"))
                    .findFirst().orElseThrow(()->new AssertionError("Worker did not create the shared trusted schema cache"));
        }
        Path cacheRoot;
        try(java.util.stream.Stream<Path> paths=Files.list(cacheBase)) {
            cacheRoot=paths.filter(Files::isDirectory).findFirst().orElseThrow(()->new AssertionError("Trusted schema cache root is missing"));
        }
        Path catalog=cacheRoot.resolve("schemas/catalog.yaml");
        assertTrue(Files.isRegularFile(catalog));
        Files.delete(catalog); // Simulate a Worker being terminated during extraction.

        Process second=new ProcessBuilder(javaExecutable,"-Djava.io.tmpdir="+temporary.toAbsolutePath(),"-cp",classpath,
                TrustedSchemaCacheProcess.class.getName()).start();
        Process third=new ProcessBuilder(javaExecutable,"-Djava.io.tmpdir="+temporary.toAbsolutePath(),"-cp",classpath,
                TrustedSchemaCacheProcess.class.getName()).start();
        String secondErr=read(second.getErrorStream());
        String thirdErr=read(third.getErrorStream());
        assertEquals(0,second.waitFor(),secondErr);
        assertEquals(0,third.waitFor(),thirdErr);
        assertTrue(Files.isRegularFile(catalog),"A following Worker must repair an interrupted schema extraction");
        try(java.util.stream.Stream<Path> paths=Files.list(cacheBase)) {
            assertEquals(1,paths.filter(Files::isDirectory).count(),"Worker JVMs must reuse one schema tree per packaged schema version");
        }

        Path protectedOld=cacheBase.resolve(repeated('0',64));
        Path idleOld=cacheBase.resolve(repeated('1',64));
        Path rollbackCache=cacheBase.resolve(repeated('2',64));
        for(Path old:new Path[]{protectedOld,idleOld,rollbackCache}) {
            Files.createDirectories(old.resolve("schemas"));
            Files.write(old.resolve("schemas/placeholder"),new byte[]{1});
            Files.createFile(old.resolve(".cache-use.lock"));
        }
        Files.setLastModifiedTime(protectedOld,FileTime.fromMillis(946684800000L));
        Files.setLastModifiedTime(idleOld,FileTime.fromMillis(946684801000L));
        Files.setLastModifiedTime(rollbackCache,FileTime.fromMillis(946684802000L));
        try(FileChannel leaseChannel=FileChannel.open(protectedOld.resolve(".cache-use.lock"),StandardOpenOption.READ,StandardOpenOption.WRITE);
            FileLock lease=leaseChannel.lock(0L,Long.MAX_VALUE,true)) {
            Process cleanup=new ProcessBuilder(javaExecutable,"-Djava.io.tmpdir="+temporary.toAbsolutePath(),"-cp",classpath,
                    TrustedSchemaCacheProcess.class.getName()).start();
            String cleanupErr=read(cleanup.getErrorStream());
            assertEquals(0,cleanup.waitFor(),cleanupErr);
            assertTrue(Files.exists(protectedOld),"A cache leased by an older active Worker must not be deleted");
            assertTrue(Files.exists(rollbackCache),"The immediately previous cache remains available for rollback");
            assertFalse(Files.exists(idleOld),"An older unleased cache should be pruned");
        }
        Process afterWorkerExit=new ProcessBuilder(javaExecutable,"-Djava.io.tmpdir="+temporary.toAbsolutePath(),"-cp",classpath,
                TrustedSchemaCacheProcess.class.getName()).start();
        String cleanupAfterExitErr=read(afterWorkerExit.getErrorStream());
        assertEquals(0,afterWorkerExit.waitFor(),cleanupAfterExitErr);
        assertFalse(Files.exists(protectedOld),"An old cache becomes eligible after its Worker releases the OS lease");
        try(java.util.stream.Stream<Path> paths=Files.list(cacheBase)) {
            assertEquals(2,paths.filter(path->Files.isDirectory(path,java.nio.file.LinkOption.NOFOLLOW_LINKS)).count(),
                    "The active and immediately previous registry caches should remain");
        }
    }

    @Test void repairsAnInterruptedFirstExtractionWithoutLease() throws Exception {
        Path temporary=Files.createDirectories(temp.resolve("interrupted-trusted-schema-temp"));
        String javaExecutable=Paths.get(System.getProperty("java.home"),"bin",isWindows()?"java.exe":"java").toString();
        String classpath=System.getProperty("java.class.path");
        Process first=new ProcessBuilder(javaExecutable,"-Djava.io.tmpdir="+temporary.toAbsolutePath(),"-cp",classpath,
                TrustedSchemaCacheProcess.class.getName()).start();
        String firstOut=read(first.getInputStream());
        String firstErr=read(first.getErrorStream());
        assertEquals(0,first.waitFor(),firstErr+"\n"+firstOut);

        Path cacheBase;
        try(java.util.stream.Stream<Path> paths=Files.list(temporary)) {
            cacheBase=paths.filter(path->path.getFileName().toString().startsWith("att-trusted-schema-cache-"))
                    .findFirst().orElseThrow(()->new AssertionError("Worker did not create the shared trusted schema cache"));
        }
        Path cacheRoot;
        try(java.util.stream.Stream<Path> paths=Files.list(cacheBase)) {
            cacheRoot=paths.filter(path->path.getFileName().toString().matches("[0-9a-f]{64}"))
                    .findFirst().orElseThrow(()->new AssertionError("Trusted schema cache root is missing"));
        }
        List<Path> cacheLeases=new ArrayList<Path>();
        try(java.util.stream.Stream<Path> paths=Files.list(cacheRoot)) {
            paths.filter(path->path.getFileName().toString().startsWith(".cache-use.lock"))
                    .forEach(cacheLeases::add);
        }
        for(Path lease:cacheLeases)Files.deleteIfExists(lease);
        Files.delete(cacheRoot.resolve("schemas/catalog.yaml")); // Simulate termination before lease publication.

        Process repair=new ProcessBuilder(javaExecutable,"-Djava.io.tmpdir="+temporary.toAbsolutePath(),"-cp",classpath,
                TrustedSchemaCacheProcess.class.getName()).start();
        String repairOut=read(repair.getInputStream());
        String repairErr=read(repair.getErrorStream());
        assertEquals(0,repair.waitFor(),repairErr+"\n"+repairOut);
        assertTrue(Files.isRegularFile(cacheRoot.resolve("schemas/catalog.yaml")),
                "A fresh Worker must replace an incomplete fingerprint directory that has no lease");
        try(java.util.stream.Stream<Path> paths=Files.list(cacheRoot)) {
            assertTrue(paths.anyMatch(path->path.getFileName().toString().startsWith(".cache-use.lock")
                    &&Files.isRegularFile(path)),"A repaired registry must publish its process lease");
        }
    }

    @Test void workerFailsClosedWhenServerAndEmbeddedRegistryIdentitiesDiffer() throws Exception {
        Path temporary=Files.createDirectories(temp.resolve("registry-handshake-temp"));
        String javaExecutable=Paths.get(System.getProperty("java.home"),"bin",isWindows()?"java.exe":"java").toString();
        String classpath=System.getProperty("java.class.path");
        Process worker=new ProcessBuilder(javaExecutable,"-Djava.io.tmpdir="+temporary.toAbsolutePath(),"-cp",classpath,
                WorkerMain.class.getName()).start();
        String request="{\"protocolVersion\":\"att-worker/v1\",\"jobId\":\"schema-check\",\"command\":\"inspect\","
                +"\"packageRoot\":\".\",\"inspectionAction\":\"revision\",\"expectedSchemaRegistryDigest\":\""+repeated('f',64)+"\"}";
        worker.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
        worker.getOutputStream().close();
        String stdout=read(worker.getInputStream());
        String stderr=read(worker.getErrorStream());
        assertEquals(2,worker.waitFor(),stderr+"\n"+stdout);
        assertTrue(stdout.contains("WORKER_SCHEMA_REGISTRY_MISMATCH"),stdout);
        assertFalse(stdout.contains("schemas/")||stdout.contains("/tmp/"),"Registry mismatch diagnostics must not expose paths");
    }

    @Test void terminatingWorkerStopsAnActiveCommandBackedTool() throws Exception {
        Path root=temp.resolve("worker-tool-termination");
        Files.createDirectories(root.resolve("config"));
        Files.createDirectories(root.resolve("templates/SLOW"));
        Files.createDirectories(root.resolve("testcase"));
        Files.createDirectories(root.resolve("tools"));
        copyTree(Paths.get("schemas"),root.resolve("schemas"));
        Path parentStarted=root.resolve("tool-parent-started.marker");
        Path started=root.resolve("tool-descendant-started.marker"), completed=root.resolve("tool-descendant-completed.marker");
        String javaExecutable=Paths.get(System.getProperty("java.home"),"bin",isWindows()?"java.exe":"java").toString();
        String classpath=System.getProperty("java.class.path");
        Path config=root.resolve("config/config.yaml");
        Files.write(config,("schemaVersion: att-config/v2.13\nenvironment: SIT\noutputDirectory: output\n"
                +"templates: {root: templates}\ntestcase: {root: testcase}\n")
                .getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("tools/slow.yaml"),("schemaVersion: att-tool/v1\nid: slow\n"
                +"name: Slow command\ndescription: Worker termination regression\n"
                +"command: ["+yamlQuote(javaExecutable)+", '-cp', "+yamlQuote(classpath)+", 'att.worker.ToolProcessFixture', 'parent', "
                +yamlQuote(parentStarted)+", "+yamlQuote(started)+", "+yamlQuote(completed)+"]\n"
                +"stdoutFormat: text\narguments: {}\n")
                .getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("templates/SLOW/template.yaml"),("schemaVersion: att-template/v3.4\nname: SLOW\n"
                +"description: command termination boundary\nactions:\n  invoke:\n    type: tool\n    call: \"#{slow()}\"\n")
                .getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("templates/SLOW/debug.yaml"),"schemaVersion: att-debug/v1.2\ninputs: {}\n".getBytes(StandardCharsets.UTF_8));
        String request=mapper.writeValueAsString(fields("protocolVersion","att-worker/v1","jobId","terminate-tool-job",
                "command","debug","packageRoot",root.toString(),"target",fields("type","template","id","SLOW")));
        Path workerError=root.resolve("worker.stderr");
        Process worker=new ProcessBuilder(Paths.get(System.getProperty("java.home"),"bin","java").toString(),"-cp",
                System.getProperty("java.class.path"),WorkerMain.class.getName()).redirectError(workerError.toFile()).start();
        worker.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
        worker.getOutputStream().close();
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while(System.nanoTime()<deadline&&!Files.exists(started)&&worker.isAlive()) Thread.sleep(25L);
        if(!Files.exists(started)) {
            boolean exited=worker.waitFor(1,java.util.concurrent.TimeUnit.SECONDS);
            if(!exited) {
                worker.destroyForcibly();
                exited=worker.waitFor(2,java.util.concurrent.TimeUnit.SECONDS);
            }
            String out=read(worker.getInputStream()), err=read(worker.getErrorStream());
            assertTrue(Files.exists(started),"Worker never started the descendant Tool process. exit="
                    +(exited?worker.exitValue():"still running")+"\n"+out+"\n"+err);
        }
        assertTrue(Files.exists(parentStarted),"Command-backed Tool parent did not start");
        worker.destroy();
        if(!worker.waitFor(4,java.util.concurrent.TimeUnit.SECONDS)) {
            worker.destroyForcibly();
            assertTrue(worker.waitFor(3,java.util.concurrent.TimeUnit.SECONDS),"Worker process could not be stopped");
        }
        if (!isWindowsJava8()) {
            Thread.sleep(7000L);
            assertFalse(Files.exists(completed),"ATT-started Tool command completed after its Worker was terminated. stderr="
                    +new String(Files.readAllBytes(workerError),StandardCharsets.UTF_8));
        } else Thread.sleep(7000L); // Allow a best-effort descendant to finish before @TempDir cleanup.
    }

    @Test void terminatingActiveWorkerLeavesPackageAuthoredFilesUntouched() throws Exception {
        Path root=temp.resolve("terminated-worker-package");
        Files.createDirectories(root.resolve("config"));
        Files.createDirectories(root.resolve("templates/SIMPLE"));
        Files.createDirectories(root.resolve("testcase"));
        Files.createDirectories(root.resolve("load"));
        copyTree(Paths.get("schemas"),root.resolve("schemas"));
        Path config=root.resolve("config/config.yaml");
        Path template=root.resolve("templates/SIMPLE/template.yaml");
        Path scenario=root.resolve("load/long-running.yaml");
        Files.write(config,("schemaVersion: att-config/v2.11\nenvironment: SIT\noutputDirectory: output\n"
                +"templates: {root: templates}\ntestcase: {root: testcase}\n").getBytes(StandardCharsets.UTF_8));
        Files.write(template,("schemaVersion: att-template/v3.4\nname: SIMPLE\ndescription: termination boundary\n"
                +"actions: {show: {type: log, message: worker-termination}}\n").getBytes(StandardCharsets.UTF_8));
        Files.write(scenario,("schemaVersion: att-load/v1.6\nworkloads:\n- id: long-running\n"
                +"  target: {type: template, id: SIMPLE}\n  load: {users: 1, duration: 30s}\n")
                .getBytes(StandardCharsets.UTF_8));
        byte[] originalConfig=Files.readAllBytes(config);
        byte[] originalTemplate=Files.readAllBytes(template);
        byte[] originalScenario=Files.readAllBytes(scenario);
        String request=mapper.writeValueAsString(fields("protocolVersion","att-worker/v1","jobId","terminate-job",
                "command","load","packageRoot",root.toString(),"scenario",root.relativize(scenario).toString(),
                "runId","terminate-run"));
        Process process=new ProcessBuilder(Paths.get(System.getProperty("java.home"),"bin","java").toString(),"-cp",
                System.getProperty("java.class.path"),WorkerMain.class.getName()).start();
        process.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
        process.getOutputStream().close();
        BufferedReader stdout=new BufferedReader(new InputStreamReader(process.getInputStream(),StandardCharsets.UTF_8));
        String statusLine=stdout.readLine();
        assertNotNull(statusLine,"Worker did not initialize its protocol stream");
        assertEquals("STATUS",mapper.readTree(statusLine).get("type").asText());
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        boolean sawProgress=false;
        while(System.nanoTime()<deadline&&!sawProgress) {
            if(stdout.ready()) {
                String line=stdout.readLine();
                if(line==null) break;
                sawProgress="PROGRESS".equals(mapper.readTree(line).get("type").asText());
            } else Thread.sleep(25L);
        }
        process.destroy();
        if(!process.waitFor(3,java.util.concurrent.TimeUnit.SECONDS)) {
            process.destroyForcibly();
            assertTrue(process.waitFor(3,java.util.concurrent.TimeUnit.SECONDS),"Worker process could not be forcibly stopped");
        }
        assertTrue(sawProgress,"Worker never entered its active operation before termination");
        assertArrayEquals(originalConfig,Files.readAllBytes(config));
        assertArrayEquals(originalTemplate,Files.readAllBytes(template));
        assertArrayEquals(originalScenario,Files.readAllBytes(scenario));
        try(java.util.stream.Stream<Path> children=Files.list(root)) {
            assertEquals(new java.util.HashSet<String>(java.util.Arrays.asList("config","templates","testcase","load","schemas","output")),
                    children.map(path -> path.getFileName().toString()).collect(java.util.stream.Collectors.toSet()));
        }
        assertTrue(Files.isDirectory(root.resolve("output")));
    }
    @Test void unsupportedProtocolVersionHasStructuredTerminalFailure() throws Exception {
        String request="{\"protocolVersion\":\"att-worker/v9\",\"jobId\":\"J-invalid\",\"command\":\"validate\",\"packageRoot\":\".\"}";
        Process process=new ProcessBuilder(Paths.get(System.getProperty("java.home"),"bin","java").toString(),"-cp",
                System.getProperty("java.class.path"),WorkerMain.class.getName()).start();
        process.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8)); process.getOutputStream().close();
        String stdout=read(process.getInputStream()); String stderr=read(process.getErrorStream());
        assertEquals(2,process.waitFor(),stderr);
        String[] lines=stdout.trim().split("\\R"); assertEquals(3,lines.length,stdout);
        List<String> types=new ArrayList<String>();
        for(String line:lines) { JsonNode node=mapper.readTree(line); assertTrue(node.isObject(),line); assertEquals("J-invalid",node.get("jobId").asText()); types.add(node.get("type").asText()); }
        assertEquals(java.util.Arrays.asList("STATUS","DIAGNOSTIC","RESULT"),types);
        for(String line:lines) assertTrue(line.startsWith("{"),line);
        JsonNode result=mapper.readTree(lines[lines.length-1]);
        assertTrue(result.path("workerMetrics").path("heapMaxBytes").asLong()>0,result.toString());
        assertTrue(result.path("workerMetrics").path("sampleCount").asLong()>0,result.toString());
    }

    @Test void sourceSnapshotProtocolRequiresSnapshotAndRejectsV1Downgrade() throws Exception {
        Map<String,String> requests=new LinkedHashMap<String,String>();
        requests.put("att-worker/v2 without snapshot","{\"protocolVersion\":\"att-worker/v2\",\"jobId\":\"J-snapshot-v2\",\"command\":\"run\",\"packageRoot\":\".\"}");
        // A managed handle cannot downgrade into the archive-backed v2 protocol.
        requests.put("att-worker/v2 partial snapshot","{\"protocolVersion\":\"att-worker/v2\",\"jobId\":\"J-snapshot-partial\",\"command\":\"run\",\"packageRoot\":\".\",\"sourceSnapshotDirectory\":\"/unresolved-managed-source\",\"sourceSnapshotArchiveSha256\":\"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\",\"sourceSnapshotConfigPath\":\"config/config.yaml\"}");
        requests.put("managed handle envelope","{\"protocolVersion\":\"att-worker/v2\",\"jobId\":\"J-managed-handle\",\"command\":\"run\",\"packageRoot\":\".\",\"managedSourceHandle\":\"M0123456789abcdef0123456789abcdef\",\"managedSourceDigest\":\"cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc\"}");
        requests.put("att-worker/v3 incomplete accepted revision","{\"protocolVersion\":\"att-worker/v3\",\"jobId\":\"J-managed-v3\",\"command\":\"run\",\"packageRoot\":\".\",\"managedSourceHandle\":\"M0123456789abcdef0123456789abcdef\",\"managedSourceDigest\":\"cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc\",\"managedFilePlansSha256\":\"dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd\"}");
        requests.put("v1 snapshot downgrade","{\"protocolVersion\":\"att-worker/v1\",\"jobId\":\"J-snapshot-v1\",\"command\":\"run\",\"packageRoot\":\".\",\"sourceSnapshotArchivePath\":\"unused.zip\"}");
        for(Map.Entry<String,String> entry:requests.entrySet()) {
            Process process=new ProcessBuilder(Paths.get(System.getProperty("java.home"),"bin","java").toString(),"-cp",
                    System.getProperty("java.class.path"),WorkerMain.class.getName()).start();
            process.getOutputStream().write(entry.getValue().getBytes(StandardCharsets.UTF_8));process.getOutputStream().close();
            String stdout=read(process.getInputStream());String stderr=read(process.getErrorStream());
            assertEquals(2,process.waitFor(),entry.getKey()+"\n"+stderr);
            String[] lines=stdout.trim().split("\\R");assertEquals(3,lines.length,entry.getKey()+"\n"+stdout);
            JsonNode diagnostic=mapper.readTree(lines[1]);
            assertEquals("DIAGNOSTIC",diagnostic.path("type").asText(),entry.getKey());
            assertEquals(mapper.readTree(entry.getValue()).path("jobId").asText(),diagnostic.path("jobId").asText(),entry.getKey());
            String expected=entry.getKey().startsWith("v1")?"WORKER_SOURCE_SNAPSHOT_PROTOCOL_REQUIRED"
                    :entry.getKey().equals("managed handle envelope")?"WORKER_MANAGED_SOURCE_PROTOCOL_REQUIRED"
                    :"WORKER_SOURCE_SNAPSHOT_INVALID";
            assertEquals(expected,diagnostic.path("code").asText(),entry.getKey()+"\n"+stdout);
            assertFalse(stdout.contains("\"status\":\"PASS\""),entry.getKey()+" must not fall back to packageRoot");
        }
    }

    @Test void oversizedCaseLogDoesNotLoseMissingJdbcDriverError() throws Exception {
        Path root=temp.resolve("large-jdbc-error");
        Files.createDirectories(root.resolve("config/dbhelpers"));Files.createDirectories(root.resolve("templates/JDBC"));
        Files.createDirectories(root.resolve("testcase"));
        Files.write(root.resolve("config/config.yaml"),("schemaVersion: att-config/v2.12\nenvironment: SIT\n"
                +"templates: {root: templates}\ntestcase: {root: testcase}\ndbhelpers: [config/dbhelpers/orders.yaml]\n").getBytes(StandardCharsets.UTF_8));
        String driver="missing.Driver";
        Files.write(root.resolve("config/dbhelpers/orders.yaml"),("schemaVersion: att-dbhelper/v2.6\nid: orders\nname: Orders\ndescription: missing JDBC driver\n"
                +"connection:\n  driverClass: "+driver+"\n  url: jdbc:missing:test\n").getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("templates/JDBC/template.yaml"),("schemaVersion: att-template/v3.6\nname: JDBC\ndescription: large driver failure\nactions:\n"
                +"  largeLog:\n    type: log\n    message: '"+repeated('x',1100000)+"'\n"
                +"  query:\n    type: tool\n    call: \"#{db.orders.query(sql='select 1')}\"\n").getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("templates/JDBC/debug.yaml"),"schemaVersion: att-debug/v1.2\ninputs: {}\n".getBytes(StandardCharsets.UTF_8));
        Path output=root.resolve("output");Path stderr=temp.resolve("large-jdbc-stderr.log");
        String request=mapper.writeValueAsString(fields("protocolVersion","att-worker/v1","jobId","jdbc-job","command","debug",
                "packageRoot",root.toString(),"outputDirectory",output.toString(),"debugId","jdbc-error","target",fields("type","template","id","JDBC")));
        Process worker=new ProcessBuilder(Paths.get(System.getProperty("java.home"),"bin",isWindows()?"java.exe":"java").toString(),
                "-cp",System.getProperty("java.class.path"),WorkerMain.class.getName()).redirectError(stderr.toFile()).start();
        worker.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));worker.getOutputStream().close();
        JsonNode terminal=null;String diagnostic="";boolean truncatedLog=false;
        try(java.io.BufferedInputStream stream=new java.io.BufferedInputStream(worker.getInputStream())) {
            att.server.api.internal.WorkerProtocol.Frame frame;
            while((frame=att.server.api.internal.WorkerProtocol.read(stream,att.server.api.internal.WorkerProtocol.MAX_FRAME_BYTES))!=null) {
                assertFalse(frame.oversized(),"No Worker frame may exceed the shared UTF-8 budget");
                JsonNode event=mapper.readTree(frame.text());if("RESULT".equals(event.path("type").asText()))terminal=event;
                if("LOG".equals(event.path("type").asText())&&event.path("truncated").asBoolean())truncatedLog=true;
                if("DIAGNOSTIC".equals(event.path("type").asText()))diagnostic=event.toString().substring(0,Math.min(2000,event.toString().length()));
            }
        }
        if(terminal!=null) {String detail=terminal.path("result").toString();diagnostic+=detail.substring(0,Math.min(2000,detail.length()));}
        assertTrue(worker.waitFor(30,java.util.concurrent.TimeUnit.SECONDS));assertEquals(3,worker.exitValue(),diagnostic);
        assertNotNull(terminal);assertEquals("ERROR",terminal.path("status").asText());assertEquals(3,terminal.path("exitCode").asInt());
        assertTrue(truncatedLog,"The large Case log must exercise bounded LOG emission");
        assertTrue(terminal.path("workerMetrics").path("sampleCount").asLong()>0);
        String evidence=new String(Files.readAllBytes(output.resolve("debug/jdbc-error/result.yaml")),StandardCharsets.UTF_8);
        assertTrue(evidence.contains("CONNECTION_ERROR"));
        assertTrue(evidence.contains(driver));
    }

    @Test void malformedEmptyTruncatedAndMultipleRequestsHaveStructuredTerminalFailure() throws Exception {
        for (String request : java.util.Arrays.asList("", "{\"protocolVersion\":", "{not-json",
                "{\"protocolVersion\":\"att-worker/v1\",\"jobId\":\"multi\",\"command\":\"validate\",\"packageRoot\":\".\"} {}")) {
            Process process=new ProcessBuilder(Paths.get(System.getProperty("java.home"),"bin","java").toString(),"-cp",
                    System.getProperty("java.class.path"),WorkerMain.class.getName()).start();
            process.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8)); process.getOutputStream().close();
            String stdout=read(process.getInputStream()); String stderr=read(process.getErrorStream());
            assertEquals(2,process.waitFor(),stderr);
            String[] lines=stdout.trim().split("\\R"); assertEquals(3,lines.length,stdout);
            JsonNode status=mapper.readTree(lines[0]), diagnostic=mapper.readTree(lines[1]), result=mapper.readTree(lines[2]);
            assertEquals("STATUS",status.get("type").asText(),stdout);
            assertEquals("DIAGNOSTIC",diagnostic.get("type").asText(),stdout);
            assertEquals("WORKER_REQUEST_INVALID",diagnostic.get("code").asText(),stdout);
            assertEquals("RESULT",result.get("type").asText(),stdout);
            assertEquals(2,result.get("exitCode").asInt(),stdout);
            assertFalse(stdout.contains("Exception"),stdout);
        }
    }

    @Test void workerAndDirectApiReturnEquivalentDebugOutcomesAndKeepStdoutMachineReadable() throws Exception {
        Path root=temp.resolve("package"); Files.createDirectories(root.resolve("config")); Files.createDirectories(root.resolve("templates/SIMPLE"));
        Files.createDirectories(root.resolve("testcase"));
        copyTree(Paths.get("schemas"),root.resolve("schemas"));
        Files.write(root.resolve("config/config.yaml"),("schemaVersion: att-config/v2.11\nenvironment: SIT\ntemplates: {root: templates}\ntestcase: {root: testcase}\n").getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("templates/SIMPLE/template.yaml"),("schemaVersion: att-template/v3.4\nname: SIMPLE\ndescription: worker parity\nactions: {show: {type: log, message: 'amount=${EXEC.INPUT.amount}|seed=${EXEC.VARS.seed}'}}\n").getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("templates/SIMPLE/debug.yaml"),("schemaVersion: att-debug/v1.2\ninputs: {amount: 1}\nvars: {seed: default}\n").getBytes(StandardCharsets.UTF_8));
        List<String> templateOverrides=java.util.Arrays.asList("input.amount=42","vars.seed=api");
        Path apiOutput=root.resolve("output-api");
        DebugResult direct=new DefaultAttService().debug(new DebugRequest(root,null,null,apiOutput,"api-job","template","SIMPLE",null,false,null,null,templateOverrides));
        assertEquals("api-job", direct.executionId());
        String request=mapper.writeValueAsString(fields("protocolVersion","att-worker/v1","jobId","worker-job","command","debug","packageRoot",root.toString(),"outputDirectory",root.resolve("output-worker").toString(),"runId","worker-run","debugId","worker-debug-id","target",fields("type","template","id","SIMPLE"),"overrides",java.util.Arrays.asList("input.amount=42","vars.seed=worker")));
        Process process=new ProcessBuilder(Paths.get(System.getProperty("java.home"),"bin","java").toString(),"-cp",System.getProperty("java.class.path"),WorkerMain.class.getName()).start();
        process.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8)); process.getOutputStream().close();
        String stdout=read(process.getInputStream()); String stderr=read(process.getErrorStream());
        assertEquals(direct.exitCode(),process.waitFor(),stderr);
        String[] lines=stdout.trim().split("\\R"); assertTrue(lines.length>2,stdout);
        JsonNode status=mapper.readTree(lines[0]), terminal=mapper.readTree(lines[lines.length-1]);
        assertEquals("STATUS",status.get("type").asText()); assertEquals("RESULT",terminal.get("type").asText());
        assertTrue(java.util.Arrays.stream(lines).map(line -> { try { return mapper.readTree(line).get("type").asText(); } catch(Exception error) { throw new IllegalStateException(error); } }).anyMatch("PROGRESS"::equals),stdout);
        assertTrue(java.util.Arrays.stream(lines).map(line -> { try { return mapper.readTree(line).get("type").asText(); } catch(Exception error) { throw new IllegalStateException(error); } }).anyMatch("LOG"::equals),stdout);
        assertEquals("worker-job",terminal.get("jobId").asText());
        assertEquals("worker-debug-id",terminal.get("result").get("executionId").asText());
        assertEquals(direct.status(),terminal.get("result").get("status").asText());
        assertEquals(direct.exitCode(),terminal.get("result").get("exitCode").asInt());
        assertEquals("worker-debug-id",terminal.get("result").get("executionId").asText());
        assertFalse(terminal.get("result").has("jobId"));
        assertTrue(stdout.startsWith("{\"type\":\"STATUS\""),stdout);
        Process cli=new ProcessBuilder(Paths.get(System.getProperty("java.home"),"bin","java").toString(),"-cp",System.getProperty("java.class.path"),"att.FrameworkRunner","debug","template","SIMPLE","--debug-id","cli-job","--output-dir",root.resolve("output-cli").toString(),"--set","input.amount=42","--set","vars.seed=cli","--format","json","--quiet").directory(root.toFile()).start();
        String cliOut=read(cli.getInputStream()); String cliErr=read(cli.getErrorStream()); assertEquals(direct.exitCode(),cli.waitFor(),cliErr+"\\n"+cliOut);
        JsonNode cliResult=mapper.readTree(cliOut); assertEquals(direct.status(),cliResult.get("status").asText()); assertEquals(direct.exitCode(),cliResult.get("exitCode").asInt());
        assertEquals("cli-job",cliResult.get("executionId").asText());
        assertTrue(new String(Files.readAllBytes(apiOutput.resolve("debug/api-job/case.log")), StandardCharsets.UTF_8).contains("amount=42|seed=api"));
        assertTrue(new String(Files.readAllBytes(root.resolve("output-worker/debug/worker-debug-id/case.log")), StandardCharsets.UTF_8).contains("amount=42|seed=worker"));
        assertTrue(new String(Files.readAllBytes(root.resolve("output-cli/debug/cli-job/case.log")), StandardCharsets.UTF_8).contains("amount=42|seed=cli"));
        assertEquals(direct.diagnostics().size(),cliResult.get("diagnostics").size());
        DebugResult failedDirect=new DefaultAttService().debug(new DebugRequest(root,null,null,null,null,"template","MISSING",null,false));
        Process failedCli=new ProcessBuilder(Paths.get(System.getProperty("java.home"),"bin","java").toString(),"-cp",
                System.getProperty("java.class.path"),"att.FrameworkRunner","debug","template","MISSING","--output-dir",
                root.resolve("output-failed-cli").toString(),"--format","json","--quiet").directory(root.toFile()).start();
        String failedOut=read(failedCli.getInputStream()); String failedErr=read(failedCli.getErrorStream());
        assertEquals(failedDirect.exitCode(),failedCli.waitFor(),failedErr+"\\n"+failedOut);
        JsonNode failedResult=mapper.readTree(failedOut);
        JsonNode cliDiagnostic=failedResult.get("diagnostics").get(0);
        assertEquals(failedDirect.diagnostics().get(0).code(),cliDiagnostic.get("code").asText());
        assertEquals(failedDirect.diagnostics().get(0).summary(),cliDiagnostic.get("summary").asText());
        assertEquals(failedDirect.diagnostics().get(0).detail(),cliDiagnostic.get("detail").asText());
        assertEquals(failedDirect.diagnostics().get(0).suggestion(),cliDiagnostic.get("suggestion").asText());
    }

    @Test void debugOverridesReachFlowInputsVarsAndToolArgumentsThroughCliAndWorker() throws Exception {
        Path root=temp.resolve("debug-overrides-package");
        Files.createDirectories(root.resolve("config")); Files.createDirectories(root.resolve("templates/flows/debug/echo"));
        Files.createDirectories(root.resolve("templates")); Files.createDirectories(root.resolve("testcase"));
        copyTree(Paths.get("schemas"),root.resolve("schemas"));
        Files.write(root.resolve("config/config.yaml"),("schemaVersion: att-config/v2.13\nenvironment: SIT\n"
                + "templates: {root: templates}\ntestcase: {root: testcase}\n")
                .getBytes(StandardCharsets.UTF_8));
        Files.createDirectories(root.resolve("tools/debug"));
        Files.write(root.resolve("tools/echo.yaml"),("schemaVersion: att-tool/v1\nid: echo\n"
                + "name: Echo\ndescription: Test echo tool\ncommand: [echo, '${value}']\n"
                + "stdoutFormat: text\narguments:\n  value: {name: Value, description: Value, required: true}\n")
                .getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("tools/debug/echo.yaml"),"schemaVersion: att-debug/v1.2\n".getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("templates/flows/debug/echo/flow.yaml"),("schemaVersion: att-flow/v3.4\n"
                + "id: debug.echo.v1\nname: Debug Echo\ndescription: override flow\nactions:\n"
                + "  show: {type: log, message: 'flow=${EXEC.INPUT.message}|seed=${EXEC.VARS.seed}'}\n")
                .getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("templates/flows/debug/echo/debug.yaml"),("schemaVersion: att-debug/v1.2\n"
                + "inputs: {message: sidecar}\nvars: {seed: default}\n").getBytes(StandardCharsets.UTF_8));

        List<String> flowOverrides=java.util.Arrays.asList("input.message=flow-input","vars.seed=flow-vars");
        runDebugAdapterMatrix(root,"flow","debug.echo.v1","flow",flowOverrides,
                "flow=flow-input|seed=flow-vars");
        runDebugAdapterMatrix(root,"tool","echo","tool",Collections.singletonList("arg.value=tool-argument"),
                "tool-argument");
    }

    private void runDebugAdapterMatrix(Path root,String type,String targetId,String name,List<String> overrides,
                                       String expectedLog) throws Exception {
        Path apiOutput=root.resolve("output-"+name+"-api");
        DebugResult api=new DefaultAttService().debug(new DebugRequest(root,null,null,apiOutput,name+"-api",
                type,targetId,null,false,null,null,overrides));
        assertEquals("PASS",api.status(),api.diagnostics().isEmpty()?"":api.diagnostics().get(0).message());
        assertTrue(debugLog(apiOutput,name+"-api").contains(expectedLog));

        JsonNode worker=runWorkerDebug(root,root.resolve("output-"+name+"-worker"),name+"-worker",type,targetId,overrides);
        assertEquals("PASS",worker.get("status").asText());
        assertTrue(debugLog(root.resolve("output-"+name+"-worker"),name+"-worker").contains(expectedLog));

        JsonNode cli=runCliDebug(root,root.resolve("output-"+name+"-cli"),name+"-cli",type,targetId,overrides);
        assertEquals("PASS",cli.get("status").asText());
        assertTrue(debugLog(root.resolve("output-"+name+"-cli"),name+"-cli").contains(expectedLog));
    }

    private JsonNode runWorkerDebug(Path root,Path output,String id,String type,String targetId,List<String> overrides) throws Exception {
        String request=mapper.writeValueAsString(fields("protocolVersion","att-worker/v1","jobId",id,"command","debug",
                "packageRoot",root.toString(),"outputDirectory",output.toString(),"runId",id,
                "target",fields("type",type,"id",targetId),"overrides",overrides));
        Process process=new ProcessBuilder(Paths.get(System.getProperty("java.home"),"bin","java").toString(),"-cp",
                System.getProperty("java.class.path"),WorkerMain.class.getName()).start();
        process.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8)); process.getOutputStream().close();
        String stdout=read(process.getInputStream()), stderr=read(process.getErrorStream());
        assertEquals(0,process.waitFor(),stderr+"\n"+stdout);
        String[] lines=stdout.trim().split("\\R");
        return mapper.readTree(lines[lines.length-1]).get("result");
    }

    private JsonNode runCliDebug(Path root,Path output,String id,String type,String targetId,List<String> overrides) throws Exception {
        List<String> command=new ArrayList<String>();
        Collections.addAll(command,Paths.get(System.getProperty("java.home"),"bin","java").toString(),"-cp",
                System.getProperty("java.class.path"),"att.FrameworkRunner","debug",type,targetId,"--debug-id",id,
                "--output-dir",output.toString(),"--format","json","--quiet");
        for(String override:overrides) Collections.addAll(command,"--set",override);
        Process process=new ProcessBuilder(command).directory(root.toFile()).start();
        String stdout=read(process.getInputStream()), stderr=read(process.getErrorStream());
        assertEquals(0,process.waitFor(),stderr+"\n"+stdout);
        return mapper.readTree(stdout);
    }

    private String debugLog(Path output,String id) throws Exception {
        return new String(Files.readAllBytes(output.resolve("debug").resolve(id).resolve("case.log")),StandardCharsets.UTF_8);
    }


    @Test void workerAndDirectApiReturnEquivalentLoadOutcomesWithVersionedWorkerSummary() throws Exception {
        Path root=temp.resolve("load-package"); Files.createDirectories(root.resolve("config")); Files.createDirectories(root.resolve("templates/SIMPLE"));
        Files.createDirectories(root.resolve("testcase")); Files.createDirectories(root.resolve("load"));
        copyTree(Paths.get("schemas"),root.resolve("schemas"));
        Files.write(root.resolve("config/config.yaml"),("schemaVersion: att-config/v2.11\nenvironment: SIT\ntemplates: {root: templates}\ntestcase: {root: testcase}\n").getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("templates/SIMPLE/template.yaml"),("schemaVersion: att-template/v3.4\nname: SIMPLE\ndescription: worker load parity\nactions: {show: {type: log, message: worker-load-parity}}\n").getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("load/scenario.yaml"),("schemaVersion: att-load/v1.6\nworkloads:\n- id: worker-parity\n  target: {type: template, id: SIMPLE}\n  load: {users: 1, duration: 20ms}\n").getBytes(StandardCharsets.UTF_8));
        LoadResult direct=new DefaultAttService().load(new LoadRequest(root,null,null,null,"api-load",root.resolve("load/scenario.yaml"),null,null,null,null,null,null,null,null,null,null,null,Collections.<String>emptyList()));
        try (WorkerMain.CheckpointProjection projection=new WorkerMain.CheckpointProjection(root.resolve("output"),"api-load")) {
            Map<String,Object> progress=new java.util.LinkedHashMap<String,Object>();
            long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while(!progress.containsKey("checkpointInterval") && System.nanoTime()<deadline) { projection.addTo(progress); if(!progress.containsKey("checkpointInterval"))Thread.sleep(10L); }
            Map<?,?> interval=(Map<?,?>)progress.get("checkpointInterval");
            assertNotNull(interval,"Worker must asynchronously project real checkpoints");
            assertEquals("VERIFIED",interval.get("state"));
            assertFalse(mapper.writeValueAsString(interval).contains(root.toString()));
        }
        String request=mapper.writeValueAsString(fields("protocolVersion","att-worker/v1","jobId","worker-load-job","command","load","packageRoot",root.toString(),"scenario","load/scenario.yaml","runId","worker-load"));
        Process process=new ProcessBuilder(Paths.get(System.getProperty("java.home"),"bin","java").toString(),"-cp",System.getProperty("java.class.path"),WorkerMain.class.getName()).start();
        process.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8)); process.getOutputStream().close();
        String stdout=read(process.getInputStream()); String stderr=read(process.getErrorStream());
        assertEquals(direct.exitCode(),process.waitFor(),stderr);
        String[] lines=stdout.trim().split("\\R"); assertTrue(lines.length>=2,stdout);
        JsonNode terminal=mapper.readTree(lines[lines.length-1]);
        assertEquals("RESULT",terminal.get("type").asText());
        assertEquals("worker-load-job",terminal.get("jobId").asText());
        assertEquals(direct.status(),terminal.get("result").get("status").asText());
        assertEquals(direct.exitCode(),terminal.get("result").get("exitCode").asInt());
        assertEquals("worker-load",terminal.get("result").get("executionId").asText());
        assertFalse(terminal.get("result").has("jobId"));
        JsonNode workerSummary=terminal.get("result").get("summary");
        assertEquals("att-load-terminal-result/v1",workerSummary.get("schemaVersion").asText());
        JsonNode workerMetrics=workerSummary.get("metrics"),directMetrics=mapper.valueToTree(direct.summary().get("metrics"));
        for(String key:new String[]{"scheduled","started","completed","success","failure","runtimeError","dropped"}) {
            assertTrue(directMetrics.has(key),"direct metric "+key);
            assertTrue(workerMetrics.has(key),"Worker compact metric "+key);
        }
        assertFalse(workerMetrics.has("buckets"));
        assertTrue(directMetrics.has("buckets"),"direct Engine API keeps the detailed CLI summary");
        assertTrue(Files.isRegularFile(root.resolve("output/load/api-load/load-summary.json")));
        assertTrue(Files.isRegularFile(root.resolve("output/load/worker-load/load-summary.json")));
        Process cli=new ProcessBuilder(Paths.get(System.getProperty("java.home"),"bin","java").toString(),"-cp",System.getProperty("java.class.path"),"att.FrameworkRunner","load","load/scenario.yaml","--run-id","cli-load","--output-dir",root.resolve("output-cli").toString(),"--format","json","--quiet").directory(root.toFile()).start();
        String cliOut=read(cli.getInputStream()); String cliErr=read(cli.getErrorStream()); assertEquals(direct.exitCode(),cli.waitFor(),cliErr+"\\n"+cliOut);
        JsonNode cliResult=mapper.readTree(cliOut); assertEquals(direct.status(),cliResult.get("status").asText()); assertEquals(direct.exitCode(),cliResult.get("exitCode").asInt());
        assertEquals("cli-load",cliResult.get("executionId").asText());
        assertEquals(toMap(direct.summary().get("metrics")).keySet(),toMap(cliResult.get("metrics")).keySet());
    }

    @Test void workerLoadWithoutRunIdPrintsTheGeneratedRunId() throws Exception {
        Path root=temp.resolve("load-generated-id"); Files.createDirectories(root.resolve("config")); Files.createDirectories(root.resolve("templates/SIMPLE"));
        Files.createDirectories(root.resolve("testcase")); Files.createDirectories(root.resolve("load"));
        copyTree(Paths.get("schemas"),root.resolve("schemas"));
        Files.write(root.resolve("config/config.yaml"),("schemaVersion: att-config/v2.11\nenvironment: SIT\ntemplates: {root: templates}\ntestcase: {root: testcase}\n").getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("templates/SIMPLE/template.yaml"),("schemaVersion: att-template/v3.4\nname: SIMPLE\ndescription: generated load id\nactions: {show: {type: log, message: generated-load-id}}\n").getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("load/scenario.yaml"),("schemaVersion: att-load/v1.6\nworkloads:\n- id: generated-id\n  target: {type: template, id: SIMPLE}\n  load: {users: 1, duration: 20ms}\n").getBytes(StandardCharsets.UTF_8));
        String request=mapper.writeValueAsString(fields("protocolVersion","att-worker/v1","jobId","worker-generated-load","command","load","packageRoot",root.toString(),"scenario","load/scenario.yaml"));
        Process process=new ProcessBuilder(Paths.get(System.getProperty("java.home"),"bin","java").toString(),"-cp",System.getProperty("java.class.path"),WorkerMain.class.getName()).start();
        process.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8)); process.getOutputStream().close();
        String stdout=read(process.getInputStream()); String stderr=read(process.getErrorStream());
        assertEquals(0,process.waitFor(),stderr+"\n"+stdout);
        String[] lines=stdout.trim().split("\\R");
        JsonNode terminal=mapper.readTree(lines[lines.length-1]);
        assertEquals("RESULT",terminal.get("type").asText());
        String executionId=terminal.get("result").get("executionId").asText();
        assertTrue(executionId.startsWith("load-")&&executionId.length()>"load-".length(),executionId);
        boolean sawStart=false, sawComplete=false;
        for(String line:lines) {
            JsonNode event=mapper.readTree(line);
            if(!event.hasNonNull("console")) continue;
            String console=event.get("console").asText();
            assertFalse(console.contains("runId=unknown"),console);
            if(console.contains("[LOAD]")) assertTrue(console.contains("runId="+executionId),console);
            if(console.contains("[LOAD] START")) sawStart=true;
            if(console.contains("[LOAD] COMPLETE")) sawComplete=true;
        }
        assertTrue(sawStart,stdout);
        assertTrue(sawComplete,stdout);
        assertTrue(terminal.get("console").asText().contains("runId="+executionId),terminal.toString());

        String failed=mapper.writeValueAsString(fields("protocolVersion","att-worker/v1","jobId","worker-load-before-events","command","load","packageRoot",root.toString(),"scenario","load/missing.yaml"));
        Process early=new ProcessBuilder(Paths.get(System.getProperty("java.home"),"bin","java").toString(),"-cp",System.getProperty("java.class.path"),WorkerMain.class.getName()).start();
        early.getOutputStream().write(failed.getBytes(StandardCharsets.UTF_8)); early.getOutputStream().close();
        String earlyOut=read(early.getInputStream()); String earlyErr=read(early.getErrorStream());
        int earlyExit=early.waitFor();
        assertTrue(earlyExit!=0,earlyErr+"\n"+earlyOut);
        String[] earlyLines=earlyOut.trim().split("\\R");
        JsonNode earlyTerminal=mapper.readTree(earlyLines[earlyLines.length-1]);
        assertEquals("RESULT",earlyTerminal.get("type").asText(),earlyOut);
        assertTrue(earlyTerminal.hasNonNull("console"),earlyOut);
        assertTrue(earlyTerminal.get("console").asText().startsWith("[LOAD] COMPLETE runId=unknown"),earlyTerminal.get("console").asText());
    }

    @Test void cliWorkerAndDirectApiReturnEquivalentRunOutcomes() throws Exception {
        Path root=temp.resolve("run-package"); Files.createDirectories(root.resolve("config")); Files.createDirectories(root.resolve("templates")); Files.createDirectories(root.resolve("testcase")); Files.createDirectories(root.resolve("tools"));
        copyTree(Paths.get("schemas"),root.resolve("schemas"));
        Files.copy(Paths.get("packages/legacy/testcase/quick_start.xlsx"),root.resolve("testcase/quick_start.xlsx"));
        Files.copy(Paths.get("packages/legacy/testcase/quick_start.yaml"),root.resolve("testcase/quick_start.yaml"));
        Files.copy(Paths.get("packages/legacy/testcase/quick_start.xml"),root.resolve("testcase/quick_start.xml"));
        copyTree(Paths.get("packages/legacy/templates/QUICK_START"),root.resolve("templates/QUICK_START"));
        Files.createDirectories(root.resolve("tools/sample"));
        Files.copy(Paths.get("packages/default/tools/sample/tool-group.yaml"),root.resolve("tools/sample/tool-group.yaml"));
        Files.copy(Paths.get("packages/default/tools/sample/getAcDate.yaml"),root.resolve("tools/sample/getAcDate.yaml"));
        Files.copy(Paths.get("packages/default/tools/sample/getSeq.yaml"),root.resolve("tools/sample/getSeq.yaml"));
        Path packageRelativeMember=root.resolve("tools/sample/getAcDate.yaml");
        String packageRelativeDescriptor=new String(Files.readAllBytes(packageRelativeMember),StandardCharsets.UTF_8)
                .replace("command: [./tools/get_ac_date.sh]", "command: [tools/get_ac_date.sh]");
        Files.write(packageRelativeMember,packageRelativeDescriptor.getBytes(StandardCharsets.UTF_8));
        Files.copy(Paths.get("packages/default/tools/get_ac_date.sh"),root.resolve("tools/get_ac_date.sh"));
        Files.copy(Paths.get("packages/default/tools/get_seq.sh"),root.resolve("tools/get_seq.sh"));
        Path dispatcher=root.resolve("tools/tool_group_dispatch.sh"); Files.copy(Paths.get("packages/default/tools/tool_group_dispatch.sh"),dispatcher);
        dispatcher.toFile().setExecutable(true,true); root.resolve("tools/get_ac_date.sh").toFile().setExecutable(true,true);
        root.resolve("tools/get_seq.sh").toFile().setExecutable(true,true);
        Files.write(root.resolve("config/config.yaml"),("schemaVersion: att-config/v2.13\nenvironment: SIT\noutputDirectory: output\ntemplates: {root: templates}\ntestcase: {root: testcase}\n").getBytes(StandardCharsets.UTF_8));
        List<ExecutionEvent> directEvents=new ArrayList<ExecutionEvent>();
        RunResult direct=new DefaultAttService().run(new RunRequest(root,null,null,null,null,
                Collections.singletonList(Paths.get("testcase/quick_start.xlsx")),null,Collections.<String>emptySet(),
                Collections.<String>emptySet(),Collections.<String>emptySet(),false,false,false,false,
                null,"reject",false,directEvents::add));
        assertNotNull(direct.executionId()); assertFalse(direct.executionId().trim().isEmpty());
        assertEquals(1,directEvents.stream().filter(event->"RUN_VALIDATION_SUMMARY".equals(event.data().get("event"))).count());
        assertEquals(0,directEvents.stream().filter(event->event.type()==ExecutionEvent.Type.LOG
                && "RUN_VALIDATION_SUMMARY".equals(event.data().get("event"))).count());
        List<ExecutionEvent> executionStarts=directEvents.stream()
                .filter(event->"RUN_EXECUTION_START".equals(event.data().get("event"))).collect(java.util.stream.Collectors.toList());
        assertEquals(1,executionStarts.size());
        assertEquals("Executing cases",executionStarts.get(0).message());
        String request=mapper.writeValueAsString(fields("protocolVersion","att-worker/v1","jobId","worker-run-job","command","run","packageRoot",root.toString(),"runId","worker-run","suites",Collections.singletonList("testcase/quick_start.xlsx")));
        Process worker=new ProcessBuilder(Paths.get(System.getProperty("java.home"),"bin","java").toString(),"-cp",System.getProperty("java.class.path"),WorkerMain.class.getName()).start();
        worker.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8)); worker.getOutputStream().close();
        String stdout=read(worker.getInputStream()); String stderr=read(worker.getErrorStream()); assertEquals(direct.exitCode(),worker.waitFor(),stderr);
        String[] workerLines=stdout.trim().split("\\R"); assertTrue(workerLines.length>2,stdout);
        JsonNode terminal=mapper.readTree(workerLines[workerLines.length-1]);
        JsonNode workerResult=terminal.get("result");
        assertEquals("RESULT",terminal.get("type").asText());
        assertEquals("worker-run-job",terminal.get("jobId").asText());
        assertTrue(java.util.Arrays.stream(workerLines).map(line -> { try { return mapper.readTree(line).get("type").asText(); } catch(Exception error) { throw new IllegalStateException(error); } }).anyMatch("PROGRESS"::equals),stdout);
        assertTrue(java.util.Arrays.stream(workerLines).map(line -> { try { return mapper.readTree(line).get("type").asText(); } catch(Exception error) { throw new IllegalStateException(error); } }).anyMatch("LOG"::equals),stdout);
        assertEquals(1,java.util.Arrays.stream(workerLines).map(line -> { try { return mapper.readTree(line); } catch(Exception error) { throw new IllegalStateException(error); } })
                .filter(event->"PROGRESS".equals(event.get("type").asText())&&"RUN_VALIDATION_SUMMARY".equals(event.path("event").asText())).count(),stdout);
        assertEquals(0,java.util.Arrays.stream(workerLines).map(line -> { try { return mapper.readTree(line); } catch(Exception error) { throw new IllegalStateException(error); } })
                .filter(event->"LOG".equals(event.get("type").asText())&&"RUN_VALIDATION_SUMMARY".equals(event.path("event").asText())).count(),stdout);
        assertEquals("worker-run",workerResult.get("executionId").asText());
        assertFalse(workerResult.has("jobId"));
        Process cli=new ProcessBuilder(Paths.get(System.getProperty("java.home"),"bin","java").toString(),"-cp",System.getProperty("java.class.path"),"att.FrameworkRunner","run","--suite","testcase/quick_start.xlsx","--run-id","cli-run","--output-dir",root.resolve("output-cli").toString(),"--format","json","--quiet").directory(root.toFile()).start();
        String cliOut=read(cli.getInputStream()); String cliErr=read(cli.getErrorStream()); assertEquals(direct.exitCode(),cli.waitFor(),cliErr+"\\n"+cliOut);
        JsonNode cliResult=mapper.readTree(cliOut);
        assertEquals(direct.status(),workerResult.get("status").asText()); assertEquals(direct.exitCode(),workerResult.get("exitCode").asInt());
        assertEquals(direct.summary().keySet(),toMap(workerResult.get("summary")).keySet());
        assertEquals(direct.summary().get("total"),workerResult.get("summary").get("total").asLong());
        assertEquals(java.util.Arrays.asList("total", "passed", "failed", "error", "skipped", "invalid", "report"),
                iterableNames(cliResult.fieldNames()), cliOut+cliErr);
        assertEquals(((Number)direct.summary().get("total")).longValue(),cliResult.get("total").asLong());
        assertEquals(((Number)direct.summary().get("passed")).longValue(),cliResult.get("passed").asLong());
        assertFalse(cliResult.has("status")); assertFalse(cliResult.has("executionId"));
        assertTrue(cliResult.get("report").asText().endsWith("/cli-run/report/index.html"));
    }

    private JsonNode runWorkerInspection(Map<String,Object> request) throws Exception {
        Process process=new ProcessBuilder(Paths.get(System.getProperty("java.home"),"bin",isWindows()?"java.exe":"java").toString(),
                "-cp",System.getProperty("java.class.path"),WorkerMain.class.getName()).start();
        process.getOutputStream().write(mapper.writeValueAsBytes(request));process.getOutputStream().close();
        String stdout=read(process.getInputStream()),stderr=read(process.getErrorStream());
        assertEquals(0,process.waitFor(),stderr+"\n"+stdout);
        JsonNode terminal=null;
        for(String line:stdout.trim().split("\\R")) {
            JsonNode event=mapper.readTree(line);if("RESULT".equals(event.path("type").asText()))terminal=event;
        }
        assertNotNull(terminal,stdout);return terminal;
    }

    private List<JsonNode> runWorkerInspectionDaemon(Map<String,Object> request) throws Exception {
        String java=Paths.get(System.getProperty("java.home"),"bin",isWindows()?"java.exe":"java").toString();
        Process process=new ProcessBuilder(java,"-cp",System.getProperty("java.class.path"),WorkerMain.class.getName(),
                "--inspection-daemon").start();
        try(java.io.OutputStream input=process.getOutputStream()) {
            input.write(mapper.writeValueAsBytes(request));input.write('\n');
        }
        String stdout=read(process.getInputStream()),stderr=read(process.getErrorStream());
        assertEquals(0,process.waitFor(),stderr+"\n"+stdout);
        List<JsonNode> events=new ArrayList<JsonNode>();
        for(String line:stdout.trim().split("\\R"))if(!line.trim().isEmpty())events.add(mapper.readTree(line));
        return events;
    }

    private Path sourceOperationFixture(String name) throws Exception {
        Path root=temp.resolve(name);
        Files.createDirectories(root.resolve("config"));Files.createDirectories(root.resolve("templates"));
        Files.createDirectories(root.resolve("flows"));Files.createDirectories(root.resolve("testcase"));
        copyTree(Paths.get("schemas"),root.resolve("schemas"));
        Files.write(root.resolve("config/config.yaml"),("schemaVersion: att-config/v2.15\nenvironment: SIT\n"
                +"environments:\n  SIT: {}\ntemplates: {root: templates}\ntestcase: {root: testcase}\n")
                .getBytes(StandardCharsets.UTF_8));
        return root;
    }

    private Map<String,Object> sourceOperationWorkerRequest(Path root,Path artifactDirectory,String operation) throws Exception {
        Map<String,Object> request=fields("protocolVersion","att-worker/v1","jobId","source-operation-identity",
                "command","inspect","packageRoot",root.toString(),"config",root.resolve("config/config.yaml").toString(),
                "environment","SIT","registeredPackageId","fixture","inspectionAction","source-operation",
                "sourceOperation",operation,"sourceOperationArtifactDirectory",artifactDirectory.toString(),
                "sourceOperationPackageId","fixture","sourceOperationEnvironment","SIT",
                "sourceOperationRevisions",att.server.api.source.SourceManagementContracts.RevisionSet.empty(),
                "sourceOperationValidationFingerprint",sha256("source-operation-validation".getBytes(StandardCharsets.UTF_8)),
                "sourceOperationExpectedSchemaRegistryDigest",att.validation.SchemaFiles.registryDigest(),
                "maxSourceBytes",65536,"maxResponseBytes",262144,
                "safeTextSources",Collections.emptyList(),"externalTextSources",Collections.emptyList(),
                "externalSourceRoots",Collections.emptyList(),"redactionEnabled",false,
                "sensitivePaths",Collections.emptyList(),"sensitiveFieldPatterns",Collections.emptyList());
        return request;
    }

    private String workerExecutionRevision(Path root,Path config) throws Exception {
        try(PackageResourceInspector inspector=new PackageResourceInspector(root,config,"SIT",
                Collections.<String>emptyList(),Collections.<String>emptyList(),Collections.<String>emptyList(),
                65536,262144,true,false,null,null,false,null,null)) {
            return inspector.executionRevisionDigest();
        }
    }

    private JsonNode diagnostic(List<JsonNode> events) {
        for(JsonNode event:events)if("DIAGNOSTIC".equals(event.path("type").asText()))return event;
        return mapper.createObjectNode().put("missingDiagnostic",events.toString());
    }

    private Map<String,Object> nativePreviewWorkerRequest(Path root,Path config,String definition) {
        return fields("protocolVersion","att-worker/v1","jobId","native-preview-worker","command","inspect",
                "packageRoot",root.toString(),"config",config.toString(),"registeredPackageId","alice",
                "inspectionAction","native-case-preview","inspectionPath","testcase/native/testcase.yaml",
                "nativeCasePreviewSource",definition,"maxSourceBytes",1048576,"maxResponseBytes",262144,
                "safeTextSources",Collections.emptyList(),"externalTextSources",Collections.emptyList(),
                "externalSourceRoots",Collections.emptyList(),"redactionEnabled",true,
                "sensitivePaths",Collections.emptyList(),"sensitiveFieldPatterns",Collections.emptyList());
    }

    private void writeNativePreviewWorkbook(Path path,String caseId,boolean numericCaseId) throws Exception {
        Files.createDirectories(path.getParent());
        try(Workbook workbook=new XSSFWorkbook();java.io.OutputStream output=Files.newOutputStream(path)) {
            Sheet sheet=workbook.createSheet("Cases");Row header=sheet.createRow(0);
            header.createCell(0).setCellValue("ID");header.createCell(1).setCellValue("Token");
            Row row=sheet.createRow(1);
            if(numericCaseId)row.createCell(0).setCellValue(17);else row.createCell(0).setCellValue(caseId);
            row.createCell(1).setCellValue("native-preview-secret-canary");workbook.write(output);
        }
    }

    private static String sha256(byte[] bytes) throws Exception {
        byte[] digest=java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder result=new StringBuilder(digest.length*2);
        for(byte value:digest)result.append(String.format(java.util.Locale.ROOT,"%02x",value&0xff));
        return result.toString();
    }

    private static Map<String,Object> fields(Object... values) { Map<String,Object> result=new java.util.LinkedHashMap<String,Object>(); for(int i=0;i+1<values.length;i+=2)result.put(String.valueOf(values[i]),values[i+1]); return result; }
    private static Map<String,Object> toMap(JsonNode node) { return new ObjectMapper().convertValue(node,Map.class); }
    private static java.util.List<String> iterableNames(java.util.Iterator<String> names) { java.util.List<String> result=new java.util.ArrayList<String>(); while(names.hasNext())result.add(names.next()); return result; }
    @SuppressWarnings("unchecked") private static Map<String,Object> toMap(Object value) { return (Map<String,Object>)value; }
    private static void copyTree(Path source,Path destination) throws Exception { try(java.util.stream.Stream<Path> paths=Files.walk(source)) { for(Path item:(Iterable<Path>)paths::iterator) { Path target=destination.resolve(source.relativize(item)); if(Files.isDirectory(item))Files.createDirectories(target);else Files.copy(item,target,StandardCopyOption.REPLACE_EXISTING); } } }
    private static boolean isWindows() { return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win"); }
    private static boolean isWindowsJava8() { return isWindows() && "1.8".equals(System.getProperty("java.specification.version")); }
    private static String yamlQuote(Object value) { return "'"+String.valueOf(value).replace("'", "''")+"'"; }
    private static String read(InputStream stream) throws Exception { ByteArrayOutputStream out=new ByteArrayOutputStream(); byte[] buffer=new byte[4096]; int n; while((n=stream.read(buffer))>=0)out.write(buffer,0,n); return new String(out.toByteArray(),StandardCharsets.UTF_8); }
    private static String repeated(char character,int count) { StringBuilder value=new StringBuilder(count); for(int index=0;index<count;index++)value.append(character); return value.toString(); }
}
