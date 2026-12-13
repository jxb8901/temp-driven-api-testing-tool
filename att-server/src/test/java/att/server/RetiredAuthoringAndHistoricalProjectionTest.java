package att.server;

import att.server.api.WorkerRequest;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletConfig;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Principal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class RetiredAuthoringAndHistoricalProjectionTest {
    private static final String HISTORY_JOB = "J0123456789ABCDEF";
    private static final String URL = "https://example.test/docs";
    @TempDir Path temp;

    @Test void retiredAuthoringRoutesAuthorizeBeforeReturningGoneEvenWhenLegacyFlagsAreEnabled() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("retired-packages"));
        Path packageRoot=packageRoot(packages.resolve("p"));
        Path sharedConfig=sharedConfig("retired-runtime");
        Path data=temp.resolve("retired-data");
        Path serverFile=temp.resolve("retired-server.yaml");
        Path libs=workerLibraries("retired-libs");
        Files.writeString(serverFile,serverYaml(data,sharedConfig,packages,packageRoot,true));
        try(ServerRuntime runtime=new ServerRuntime(ServerConfig.load(serverFile),libs.toString())) {
            assertTrue(runtime.isFormerPackageEditor("p","bob"));
            ApiServlet servlet=servlet(runtime);

            assertStatus(servlet,null,Set.of(),"GET","/configuration/authoring-source",
                    401,"ATT-SERVER-AUTHENTICATION-REQUIRED");
            assertStatus(servlet,"alice",Set.of(runtime.config.authorization.userRole),
                    "GET","/configuration/authoring-source",403,null);
            Captured globalAdmin=assertStatus(servlet,"admin",Set.of(runtime.config.authorization.adminRole),
                    "GET","/configuration/authoring-source",410,"ATT-SOURCE-AUTHORING-RETIRED");
            assertEquals("private, no-store",globalAdmin.headers.get("Cache-Control"));
            assertEquals("nosniff",globalAdmin.headers.get("X-Content-Type-Options"));

            assertStatus(servlet,null,Set.of(),"GET","/packages/p/authoring-source",
                    401,"ATT-SERVER-AUTHENTICATION-REQUIRED");
            assertStatus(servlet,"alice",Set.of(runtime.config.authorization.userRole),
                    "GET","/packages/p/authoring-source",403,"ATT-PACKAGE-SOURCE-DENIED");
            assertStatus(servlet,"bob",Set.of(runtime.config.authorization.userRole),
                    "GET","/packages/p/authoring-source",410,"ATT-SOURCE-AUTHORING-RETIRED");
            assertStatus(servlet,"alice",Set.of(runtime.config.authorization.userRole),
                    "GET","/packages/p/source-history",410,"ATT-SOURCE-AUTHORING-RETIRED");

            List<String> packageEditorRoutes=List.of(
                    "/packages/p/native-testcase-preview","/packages/p/change-sets",
                    "/packages/p/package-configuration/drafts","/packages/p/package-configuration/history",
                    "/packages/p/package-configuration/rollback","/packages/p/sut-metrics/resource",
                    "/packages/p/sut-metrics/drafts","/packages/p/source-history/restore");
            for(String route:packageEditorRoutes) {
                assertStatus(servlet,null,Set.of(),"GET",route,401,"ATT-SERVER-AUTHENTICATION-REQUIRED");
                assertStatus(servlet,"alice",Set.of(runtime.config.authorization.userRole),
                        "GET",route,403,"ATT-PACKAGE-SOURCE-DENIED");
                assertStatus(servlet,"bob",Set.of(runtime.config.authorization.userRole),
                        "GET",route,410,"ATT-SOURCE-AUTHORING-RETIRED");
            }
            for(String route:List.of("/packages/p/source-history/diff")) {
                assertStatus(servlet,null,Set.of(),"GET",route,401,"ATT-SERVER-AUTHENTICATION-REQUIRED");
                assertStatus(servlet,"alice",Set.of(runtime.config.authorization.userRole),
                        "GET",route,410,"ATT-SOURCE-AUTHORING-RETIRED");
            }

            List<String> settingsRoutes=List.of("/configuration/change-sets",
                    "/configuration/source-history","/configuration/source-history/diff",
                    "/configuration/change-sets/C1/impact");
            for(String route:settingsRoutes) {
                assertStatus(servlet,null,Set.of(),"GET",route,401,"ATT-SERVER-AUTHENTICATION-REQUIRED");
                assertStatus(servlet,"alice",Set.of(runtime.config.authorization.userRole),
                        "GET",route,403,null);
                assertStatus(servlet,"admin",Set.of(runtime.config.authorization.adminRole),
                        "GET",route,410,"ATT-SOURCE-AUTHORING-RETIRED");
            }

            List<String> metricAdminRoutes=List.of("/admin/sut-metrics/sources",
                    "/admin/sut-metrics/sources/fixture","/admin/sut-metrics/profiles",
                    "/admin/sut-metrics/metric-sources","/admin/sut-metrics/groups");
            for(String route:metricAdminRoutes) {
                assertStatus(servlet,null,Set.of(),"GET",route,401,"ATT-SERVER-AUTHENTICATION-REQUIRED");
                assertStatus(servlet,"alice",Set.of(runtime.config.authorization.userRole),
                        "GET",route,403,null);
                assertStatus(servlet,"admin",Set.of(runtime.config.authorization.adminRole),
                        "GET",route,410,"ATT-SOURCE-AUTHORING-RETIRED");
            }
        }
    }

    @Test void terminalManagedHistoryKeepsResultsEventsAndArtifactsRedactedAcrossPackageRemapAndRemoval()
            throws Exception {
        Path packages=Files.createDirectories(temp.resolve("projection-packages"));
        Path originalRoot=packageRoot(packages.resolve("original"));
        Path replacementRoot=packageRoot(packages.resolve("replacement"));
        Path sourceFile=Files.writeString(originalRoot.resolve("templates/fixture.yaml"),"name: synthetic\n");
        Files.writeString(replacementRoot.resolve("templates/fixture.yaml"),"name: replacement\n");
        String sourcePath=sourceFile.toAbsolutePath().toString();
        Path sharedConfig=sharedConfig("projection-runtime");
        Path data=temp.resolve("projection-data");
        Path serverFile=temp.resolve("projection-server.yaml");
        Path libs=workerLibraries("projection-libs");
        Files.writeString(serverFile,serverYaml(data,sharedConfig,packages,originalRoot,false));

        try(ServerRuntime runtime=new ServerRuntime(ServerConfig.load(serverFile),libs.toString())) {
            Job job=new Job(HISTORY_JOB,"run","p","alice",new WorkerRequest(),
                    new JobEvents(data.resolve("jobs").resolve(HISTORY_JOB).resolve("events.jsonl"),100));
            var binding=new JobSourceSnapshotOwnership.Binding(HISTORY_JOB,
                    new JobSourceSnapshotOwnership.FinalizedManagedSource("managed-tree-history","c".repeat(64)));
            runtime.store.insertWithSourceOwnership(job,"{}",Set.of(),binding);
            job.status="PASS";
            job.exitCode=0;
            job.finishedAt=Instant.now();
            job.resultJson=ServerRuntime.JSON.writeValueAsString(Map.of("path",sourcePath,"url",URL));
            runtime.store.update(job);

            Path output=runtime.outputDirectoryForJob(HISTORY_JOB);
            Files.createDirectories(output);
            Files.writeString(output.resolve("history.json"),
                    ServerRuntime.JSON.writeValueAsString(Map.of("path",sourcePath,"url",URL)));
            Map<String,Object> structuredReport=Map.of(
                    sourcePath,Map.of("path",sourcePath,"url",URL,"label","<synthetic> & report"));
            String structuredJson=ServerRuntime.JSON.writeValueAsString(structuredReport);
            Files.writeString(output.resolve("report.json"),structuredJson);
            String quotedPath=ServerRuntime.JSON.writeValueAsString(sourcePath);
            Files.writeString(output.resolve("report.yaml"),quotedPath+":\n  path: "+quotedPath
                    +"\n  url: "+ServerRuntime.JSON.writeValueAsString(URL)
                    +"\n  label: "+ServerRuntime.JSON.writeValueAsString("<synthetic> & report")+"\n");
            Files.writeString(output.resolve("report.html"),"<!doctype html><html><body>"
                    +"<script type=\"application/json\">"+structuredJson+"</script></body></html>");
            ArtifactArchive.build(output,runtime.artifactArchivePath(HISTORY_JOB),
                    ServerRuntime::validateApprovedArtifactBytes);
            Files.writeString(runtime.artifactArchivePath(HISTORY_JOB).resolveSibling("archive-status.json"),
                    "{\"state\":\"READY\"}");

            Map<Path,List<String>> initialStores=revisionStoreState(originalRoot,replacementRoot);
            assertEquals(originalRoot,runtime.packageRootForJob(HISTORY_JOB));
            assertEquals(initialStores,revisionStoreState(originalRoot,replacementRoot),
                    "Resolving terminal managed history must not create or advance a legacy revision store");
            assertProjectedSurfaces(runtime,sourcePath,"package:templates/fixture.yaml");
            assertEquals(initialStores,revisionStoreState(originalRoot,replacementRoot),
                    "Reading terminal managed history must not create or advance a legacy revision store");

            Files.writeString(serverFile,serverYaml(data,sharedConfig,packages,replacementRoot,false));
            settleRegistry(runtime);
            assertEquals(replacementRoot,runtime.packageRootForJob(HISTORY_JOB));
            assertEquals(initialStores.get(originalRoot),revisionStoreState(originalRoot).get(originalRoot),
                    "Re-registering another Package root must not recreate or advance the retired root store");
            Map<Path,List<String>> remappedStores=revisionStoreState(originalRoot,replacementRoot);
            assertProjectedSurfaces(runtime,sourcePath,"$EXTERNAL/fixture.yaml");
            assertEquals(remappedStores,revisionStoreState(originalRoot,replacementRoot),
                    "Result, event and artifact reads after Package remap must remain read-only");

            Files.writeString(serverFile,serverYaml(data,sharedConfig,packages,null,false));
            settleRegistry(runtime);
            assertNull(runtime.packageRootForJob(HISTORY_JOB));
            Map<Path,List<String>> removedStores=revisionStoreState(originalRoot,replacementRoot);
            assertProjectedSurfaces(runtime,sourcePath,"$EXTERNAL/fixture.yaml");
            assertEquals(removedStores,revisionStoreState(originalRoot,replacementRoot),
                    "Result, event and artifact reads after Package removal must not recreate source stores");
        }
    }

    private void assertProjectedSurfaces(ServerRuntime runtime,String sourcePath,String expectedPath) throws Exception {
        byte[] archiveBefore=Files.readAllBytes(runtime.artifactArchivePath(HISTORY_JOB));
        String result=ServerRuntime.JSON.writeValueAsString(runtime.resultRecord(HISTORY_JOB).get("result"));
        Map<String,Object> event=Map.of("path",sourcePath,"url",URL);
        String projectedEvent=ServerRuntime.JSON.writeValueAsString(runtime.publicEventData(event,
                runtime.outputDirectoryForJob(HISTORY_JOB),runtime.packageRootForJob(HISTORY_JOB)));
        Captured view=invoke(servlet(runtime),"alice",Set.of(runtime.config.authorization.userRole),
                "GET","/jobs/"+HISTORY_JOB+"/artifacts/view/history.json");
        assertEquals(200,view.status,view.bodyText());
        String artifact=view.bodyText();
        String[] surfaceNames={"result","event","artifact"};
        String[] surfaces={result,projectedEvent,artifact};
        for(int index=0;index<surfaces.length;index++) {
            String surface=surfaceNames[index];
            String projected=surfaces[index];
            assertTrue(projected.contains(expectedPath),
                    surface+" did not contain "+expectedPath+":\n"+projected);
            assertTrue(projected.contains(URL),surface+" did not retain URL:\n"+projected);
            assertFalse(projected.contains(temp.toString()),surface+" exposed test root:\n"+projected);
            assertFalse(projected.contains(sourcePath),surface+" exposed original Package path:\n"+projected);
        }
        assertStructuredArtifactPreviews(runtime,sourcePath,expectedPath);
        assertArrayEquals(archiveBefore,Files.readAllBytes(runtime.artifactArchivePath(HISTORY_JOB)),
                "Artifact previews must leave the verified ZIP bytes unchanged");
    }

    private void assertStructuredArtifactPreviews(ServerRuntime runtime,String sourcePath,String expectedPath)
            throws Exception {
        Set<String> roles=Set.of(runtime.config.authorization.userRole);
        Captured jsonView=invoke(servlet(runtime),"alice",roles,"GET",
                "/jobs/"+HISTORY_JOB+"/artifacts/view/report.json");
        assertEquals(200,jsonView.status,jsonView.bodyText());
        assertPreviewHeaders(jsonView,false);
        JsonNode json=ServerRuntime.JSON.readTree(jsonView.body.toByteArray());
        JsonNode jsonReport=json.get(expectedPath);
        assertNotNull(jsonReport,json.toString());
        assertEquals(expectedPath,jsonReport.path("path").asText(),json.toString());
        assertEquals(URL,jsonReport.path("url").asText(),json.toString());
        assertEquals("<synthetic> & report",jsonReport.path("label").asText(),json.toString());
        assertFalse(jsonView.bodyText().contains(sourcePath),jsonView.bodyText());
        assertFalse(jsonView.bodyText().contains(temp.toString()),jsonView.bodyText());

        Captured yamlView=invoke(servlet(runtime),"alice",roles,"GET",
                "/jobs/"+HISTORY_JOB+"/artifacts/view/report.yaml");
        assertEquals(200,yamlView.status,yamlView.bodyText());
        assertPreviewHeaders(yamlView,false);
        assertTrue(yamlView.bodyText().contains(expectedPath),yamlView.bodyText());
        assertTrue(yamlView.bodyText().contains(URL),yamlView.bodyText());
        assertTrue(yamlView.bodyText().contains("<synthetic> & report"),yamlView.bodyText());
        assertFalse(yamlView.bodyText().contains(sourcePath),yamlView.bodyText());
        assertFalse(yamlView.bodyText().contains(temp.toString()),yamlView.bodyText());

        Captured htmlView=invoke(servlet(runtime),"alice",roles,"GET",
                "/jobs/"+HISTORY_JOB+"/artifacts/view/report.html");
        assertEquals(200,htmlView.status,htmlView.bodyText());
        assertPreviewHeaders(htmlView,true);
        String html=htmlView.bodyText();
        String marker="<script type=\"application/json\">";
        int start=html.indexOf(marker);
        assertTrue(start>=0,html);
        start+=marker.length();
        int end=html.indexOf("</script>",start);
        assertTrue(end>=start,html);
        String embedded=html.substring(start,end);
        assertFalse(embedded.contains("<"),embedded);
        assertTrue(embedded.contains("\\u003c"),embedded);
        assertTrue(embedded.contains("\\u003e"),embedded);
        assertTrue(embedded.contains("\\u0026"),embedded);
        JsonNode htmlJson=ServerRuntime.JSON.readTree(embedded);
        JsonNode htmlReport=htmlJson.get(expectedPath);
        assertNotNull(htmlReport,htmlJson.toString());
        assertEquals(expectedPath,htmlReport.path("path").asText(),htmlJson.toString());
        assertEquals(URL,htmlReport.path("url").asText(),htmlJson.toString());
        assertEquals("<synthetic> & report",htmlReport.path("label").asText(),htmlJson.toString());
        assertFalse(html.contains(sourcePath),html);
        assertFalse(html.contains(temp.toString()),html);
    }

    private void assertPreviewHeaders(Captured view,boolean html) {
        assertEquals("private, no-store",view.headers.get("Cache-Control"));
        assertEquals("nosniff",view.headers.get("X-Content-Type-Options"));
        String csp=html
                ?"sandbox allow-scripts; "+ArtifactPreviewPolicy.CONTENT_POLICY+"; frame-ancestors 'self'"
                :"sandbox; default-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'self'";
        assertEquals(csp,view.headers.get("Content-Security-Policy"));
    }

    private Captured assertStatus(ApiServlet servlet,String actor,Set<String> roles,String method,String path,
                                  int status,String diagnosticCode) throws Exception {
        Captured captured=invoke(servlet,actor,roles,method,path);
        assertEquals(status,captured.status,captured.bodyText());
        if(diagnosticCode!=null)assertTrue(captured.bodyText().contains(diagnosticCode),captured.bodyText());
        return captured;
    }

    private Captured invoke(ApiServlet servlet,String actor,Set<String> roles,String method,String path) throws Exception {
        ServletContext context=servlet.getServletContext();
        HttpServletRequest request=proxy(HttpServletRequest.class,(self,called,args)->{
            switch(called.getName()) {
                case "getServletContext": return context;
                case "getAttribute": return AuthService.IDENTITY.equals(args[0])?actor:null;
                case "getMethod": return method;
                case "getPathInfo": return path;
                case "getContextPath": return "";
                case "getHeader": return "X-Request-ID".equals(args[0])?"retired-route-test":null;
                case "getContentType": return "application/json";
                case "getUserPrincipal": return actor==null?null:(Principal)()->actor;
                case "isUserInRole": return roles.contains(String.valueOf(args[0]));
                case "getRemoteAddr": return "127.0.0.1";
                case "getInputStream": return input();
                default: return defaultValue(called.getReturnType());
            }
        });
        Captured captured=new Captured();
        HttpServletResponse response=proxy(HttpServletResponse.class,(self,called,args)->{
            if("setStatus".equals(called.getName()))captured.status=(Integer)args[0];
            if("getOutputStream".equals(called.getName()))return captured.stream;
            if("setHeader".equals(called.getName()))captured.headers.put(String.valueOf(args[0]),String.valueOf(args[1]));
            return defaultValue(called.getReturnType());
        });
        servlet.service(request,response);
        return captured;
    }

    private ApiServlet servlet(ServerRuntime runtime) throws Exception {
        ServletContext context=proxy(ServletContext.class,(self,called,args)->
                "getAttribute".equals(called.getName())?runtime:defaultValue(called.getReturnType()));
        ServletConfig config=proxy(ServletConfig.class,(self,called,args)->
                "getServletContext".equals(called.getName())?context:defaultValue(called.getReturnType()));
        ApiServlet servlet=new ApiServlet();
        servlet.init(config);
        return servlet;
    }

    private Path packageRoot(Path root) throws Exception {
        Files.createDirectories(root.resolve("testcase"));
        Files.createDirectories(root.resolve("templates"));
        Files.writeString(root.resolve("package.yaml"),"schemaVersion: att-package/v1\n");
        return root;
    }

    private Path sharedConfig(String name) throws Exception {
        Path config=Files.createDirectories(temp.resolve(name+"/config")).resolve("config.yaml");
        return Files.writeString(config,"schemaVersion: att-config/v2.15\nenvironment: SIT\n"
                +"environments:\n  SIT: {}\ntimeoutMs: 10000\ntestcase: {root: testcase}\ntemplates: {root: templates}\n");
    }

    private String serverYaml(Path data,Path sharedConfig,Path packages,Path packageRoot,boolean legacyEditing) {
        String entries=packageRoot==null?"  entries: {}\n":"  entries:\n    p:\n      path: "+ServerRuntimeTestSupport.yaml(packageRoot)
                +(legacyEditing?"\n      editors: [bob]\n":"\n");
        return "server:\n  dataDir: "+ServerRuntimeTestSupport.yaml(data)+"\n"
                +"  runtimeConfigPath: "+ServerRuntimeTestSupport.yaml(sharedConfig)+"\n"
                +"  authenticationRequired: true\n  auth: {mode: container}\n"
                +(legacyEditing?"  centralConfigurationEditingEnabled: true\n"
                        +"  packageConfiguration: {sourceEditingEnabled: true}\n":"")
                +"  inspection: {enabled: false}\nworkers: {}\npackages:\n"
                +"  allowedRoots:\n    - "+ServerRuntimeTestSupport.yaml(packages)+"\n"+entries;
    }

    private void settleRegistry(ServerRuntime runtime) throws Exception {
        runtime.packageRegistry.pollNow();
        Thread.sleep(PackageRegistry.DEBOUNCE_MILLIS+75L);
        runtime.packageRegistry.pollNow();
    }

    private static Map<Path,List<String>> revisionStoreState(Path... roots) throws Exception {
        java.util.LinkedHashMap<Path,List<String>> result=new java.util.LinkedHashMap<>();
        for(Path root:roots) {
            String prefix="."+root.toRealPath().getFileName()+".att-source-revisions-";
            try(var entries=Files.list(root.toRealPath().getParent())) {
                result.put(root,entries.map(path->path.getFileName().toString())
                        .filter(name->name.startsWith(prefix)).sorted().toList());
            }
        }
        return result;
    }

    private Path workerLibraries(String name) throws Exception {
        Path libs=Files.createDirectory(temp.resolve(name));
        for(String module:List.of("att-worker","att-engine","att-server-api","att-security"))
            ServerRuntimeTestSupport.addModuleJar(libs,module,Path.of(module+"/target/classes"));
        ServerRuntimeTestSupport.addWorkerClasspathJars(libs);
        return libs;
    }

    private static ServletInputStream input() {
        InputStream input=new ByteArrayInputStream(new byte[0]);
        return new ServletInputStream() {
            @Override public int read() throws java.io.IOException {return input.read();}
            @Override public boolean isFinished() {try{return input.available()==0;}catch(Exception unavailable){return true;}}
            @Override public boolean isReady() {return true;}
            @Override public void setReadListener(ReadListener listener) { }
        };
    }

    private static ServletOutputStream output(ByteArrayOutputStream bytes) {
        return new ServletOutputStream() {
            @Override public void write(int value) {bytes.write(value);}
            @Override public boolean isReady() {return true;}
            @Override public void setWriteListener(WriteListener listener) { }
        };
    }

    private static Object defaultValue(Class<?> type) {
        if(type==boolean.class)return Boolean.FALSE;
        if(type==int.class)return Integer.valueOf(0);
        if(type==long.class)return Long.valueOf(0L);
        if(type==double.class)return Double.valueOf(0.0d);
        return null;
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type,java.lang.reflect.InvocationHandler handler) {
        return (T)Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},handler);
    }

    private static final class Captured {
        final ByteArrayOutputStream body=new ByteArrayOutputStream();
        final ServletOutputStream stream=output(body);
        final java.util.Map<String,String> headers=new java.util.HashMap<>();
        int status=200;
        byte[] body() {return body.toByteArray();}
        String bodyText() {return body.toString(StandardCharsets.UTF_8);}
    }
}
