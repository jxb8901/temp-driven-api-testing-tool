package att.server;

import att.server.api.WorkerRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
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
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Principal;
import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.*;

class ApiServletIntegratedLimitsTest {
    private static final int DEFAULT_INSPECTION_TIMEOUT_MS=30_000;
    @TempDir Path temp;

    @Test void debugDraftRouteReturnsNonDispatchableLiveIdentityWithoutCreatingWork() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("live-approval-api-packages"));
        Path packageRoot=createPackage(packages.resolve("p"));
        Path templateRoot=Files.createDirectories(packageRoot.resolve("templates/FORM"));
        Files.writeString(templateRoot.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: FORM\n"
                +"description: HTTP debug approval fixture\nactions:\n  log:\n    type: log\n    message: '${EXEC.INPUT.value}'\n");
        Files.writeString(templateRoot.resolve("debug.yaml"),"schemaVersion: att-debug/v1.2\ninputs: {value: default}\n");
        Path runtimeConfig=sharedRuntimeConfig("live-approval-api-runtime");
        try(ServerRuntime runtime=runtime(packages,runtimeConfig,"live-approval-api-data",
                DEFAULT_INSPECTION_TIMEOUT_MS,null,workerLibraries("live-approval-api-libs"))) {
            ApiServlet servlet=servlet(runtime);
            com.fasterxml.jackson.databind.node.ObjectNode request=ServerRuntime.JSON.createObjectNode();
            request.put("packageId","p");
            request.set("target",ServerRuntime.JSON.createObjectNode().put("type","template").put("id","FORM"));
            com.fasterxml.jackson.databind.node.ObjectNode debugInput=ServerRuntime.JSON.createObjectNode();
            debugInput.put("schemaVersion","att-debug/v1.2");
            debugInput.set("inputs",ServerRuntime.JSON.createObjectNode().put("value","stable"));
            request.set("input",debugInput);

            Captured response=invoke(servlet,"POST","/drafts/debug",Collections.emptyMap(),
                    ServerRuntime.JSON.writeValueAsBytes(request));
            JsonNode draft=ServerRuntime.JSON.readTree(response.body());
            assertEquals(201,response.status,draft.toString());
            assertTrue(draft.path("draftId").isTextual(),draft.toString());
            JsonNode approval=draft.path("liveSourceApproval");
            assertEquals("validated",approval.path("status").asText(),approval.toString());
            assertFalse(approval.path("dispatchable").asBoolean(true));
            JsonNode identity=approval.path("identity");
            assertTrue(identity.path("sourceDigest").asText().matches("[a-f0-9]{64}"),identity.toString());
            assertFalse(identity.has("packageLogicalPaths"));
            assertFalse(identity.has("configLogicalPaths"));
            assertFalse(identity.has("draftId"));
            assertFalse(draft.toString().contains(packageRoot.toString()),"The HTTP response must not expose the trusted Package root");
            assertFalse(draft.toString().contains(runtimeConfig.toString()),"The HTTP response must not expose the configured Global Config path");

            String firstSourceDigest=identity.path("sourceDigest").asText();
            Captured unchanged=invoke(servlet,"POST","/drafts/debug",Collections.emptyMap(),
                    ServerRuntime.JSON.writeValueAsBytes(request));
            JsonNode unchangedApproval=ServerRuntime.JSON.readTree(unchanged.body()).path("liveSourceApproval");
            assertEquals(201,unchanged.status,unchanged.bodyText());
            assertEquals(firstSourceDigest,unchangedApproval.path("identity").path("sourceDigest").asText(),
                    "Repeated explicit validation over unchanged selected source should retain the logical digest");

            Path templateFile=templateRoot.resolve("template.yaml");
            String templateBefore=Files.readString(templateFile);
            Files.writeString(templateFile,templateBefore.replace("HTTP debug approval fixture","edited Package source fixture"));
            Captured changedPackage=invoke(servlet,"POST","/drafts/debug",Collections.emptyMap(),
                    ServerRuntime.JSON.writeValueAsBytes(request));
            JsonNode changedPackageIdentity=ServerRuntime.JSON.readTree(changedPackage.body())
                    .path("liveSourceApproval").path("identity");
            assertEquals(201,changedPackage.status,changedPackage.bodyText());
            assertNotEquals(firstSourceDigest,changedPackageIdentity.path("sourceDigest").asText(),
                    "A selected Package source edit must affect the real API approval identity");

            String configBefore=Files.readString(runtimeConfig);
            Files.writeString(runtimeConfig,configBefore.replace("timeoutMs: 10000","timeoutMs: 20000"));
            Captured changedConfig=invoke(servlet,"POST","/drafts/debug",Collections.emptyMap(),
                    ServerRuntime.JSON.writeValueAsBytes(request));
            JsonNode changedConfigIdentity=ServerRuntime.JSON.readTree(changedConfig.body())
                    .path("liveSourceApproval").path("identity");
            assertEquals(201,changedConfig.status,changedConfig.bodyText());
            assertNotEquals(changedPackageIdentity.path("sourceDigest").asText(),changedConfigIdentity.path("sourceDigest").asText(),
                    "A selected Global Config edit must affect the real API approval identity");

            Set<java.nio.file.attribute.PosixFilePermission> originalMode=Files.getPosixFilePermissions(
                    templateRoot.resolve("template.yaml"));
            Set<java.nio.file.attribute.PosixFilePermission> changedMode=new java.util.HashSet<>(originalMode);
            changedMode.add(java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE);
            try {
                Files.setPosixFilePermissions(templateRoot.resolve("template.yaml"),changedMode);
                Captured changedModeResponse=invoke(servlet,"POST","/drafts/debug",Collections.emptyMap(),
                        ServerRuntime.JSON.writeValueAsBytes(request));
                JsonNode changedModeIdentity=ServerRuntime.JSON.readTree(changedModeResponse.body())
                        .path("liveSourceApproval");
                assertEquals(201,changedModeResponse.status,changedModeResponse.bodyText());
                assertEquals("unavailable",changedModeIdentity.path("status").asText(),changedModeResponse.bodyText());
                assertEquals("ATT-SOURCE-EXECUTION-REVISION-STALE",
                        changedModeIdentity.path("diagnostic").path("code").asText(),changedModeResponse.bodyText());
            } finally { Files.setPosixFilePermissions(templateRoot.resolve("template.yaml"),originalMode); }

            assertTrue(runtime.store.jobIds(10).isEmpty(),"Posting a draft must not create a Job");
            assertTrue(runtime.store.schedules().isEmpty(),"Posting a draft must not create a Schedule");
        }
    }

    @Test void debugDraftApprovalTracksRelativeFileExpressionAndKeepsBrowsingPolicy() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("live-file-expression-api-packages"));
        Path packageRoot=createPackage(packages.resolve("p"));
        Path templateRoot=Files.createDirectories(packageRoot.resolve("templates/FORM"));
        Files.writeString(templateRoot.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: FORM\n"
                +"description: HTTP Debug approval File Expression fixture\nactions:\n"
                +"  readFixture:\n    type: assign\n    name: fixtureRequest\n    expression: \"&{./request.txt}\"\n");
        Path referencedFile=templateRoot.resolve("request.txt");
        Files.writeString(referencedFile,"phase2d-relative-file-v1\n");
        Files.writeString(templateRoot.resolve("debug.yaml"),"schemaVersion: att-debug/v1.2\n"
                +"inputs:\n  fixtureId: LIVE-SELECTED-DEFAULT\n");
        Path runtimeConfig=sharedRuntimeConfig("live-file-expression-runtime");
        Path libs=workerLibraries("live-file-expression-libs");

        try(ServerRuntime runtime=runtime(packages,runtimeConfig,"live-file-expression-data",
                DEFAULT_INSPECTION_TIMEOUT_MS,null,libs,true)) {
            ApiServlet servlet=servlet(runtime);
            JsonNode first=postRelativeFileDebugDraft(servlet);
            JsonNode firstIdentity=assertValidatedNonDispatchableDebugDraft(first);
            assertNoJobsOrSchedules(runtime);

            JsonNode repeated=postRelativeFileDebugDraft(servlet);
            JsonNode repeatedIdentity=assertValidatedNonDispatchableDebugDraft(repeated);
            assertEquals(firstIdentity.path("sourceDigest").asText(),repeatedIdentity.path("sourceDigest").asText(),
                    "An unchanged selected File Expression closure must produce a stable source digest");
            assertEquals(firstIdentity.path("definitionDigest").asText(),repeatedIdentity.path("definitionDigest").asText());
            // The execution fingerprint binds each approval's owner and expiry; source and definition digests are the comparable inputs.
            assertNoJobsOrSchedules(runtime);

            Files.writeString(referencedFile,"phase2d-relative-file-v2\n");
            JsonNode changed=postRelativeFileDebugDraft(servlet);
            JsonNode changedIdentity=assertValidatedNonDispatchableDebugDraft(changed);
            assertNotEquals(firstIdentity.path("sourceDigest").asText(),changedIdentity.path("sourceDigest").asText(),
                    "Changing only the referenced File Expression source must change the live source digest");
            assertEquals(firstIdentity.path("definitionDigest").asText(),changedIdentity.path("definitionDigest").asText(),
                    "The selected Debug definition is unchanged when only its referenced file changes");
            assertNoJobsOrSchedules(runtime);
        }

        try(ServerRuntime runtime=runtimeWithDisabledSourceBrowsing(packages,runtimeConfig,
                "live-file-expression-disabled-browsing-data",libs)) {
            ApiServlet servlet=servlet(runtime);
            JsonNode disabled=postRelativeFileDebugDraft(servlet);
            assertValidatedNonDispatchableDebugDraft(disabled);
            assertNoJobsOrSchedules(runtime);

            Captured resourceList=invoke(servlet,"GET","/packages/p/resources",Map.of("type","template"),new byte[0]);
            JsonNode items=ServerRuntime.JSON.readTree(resourceList.body()).path("items");
            assertEquals(1,items.size());
            String resourceId=items.path(0).path("resourceId").asText();
            Captured source=invoke(servlet,"GET","/packages/p/resources/template/"+resourceId+"/source",
                    Collections.emptyMap(),new byte[0]);
            JsonNode sourceView=ServerRuntime.JSON.readTree(source.body());
            assertFalse(sourceView.path("available").asBoolean(true),"A Debug approval must not enable disabled source browsing");
            assertEquals("source-disabled",sourceView.path("reason").asText());
            assertNoJobsOrSchedules(runtime);
        }
    }

    @Test void rejectedScopedRefreshDoesNotAdvancePackageEpochButSuccessfulReadDoes() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("refresh-authority-packages"));
        createPackage(packages.resolve("p"));
        Path runtimeConfig=sharedRuntimeConfig("refresh-authority-runtime-config");
        String packagePolicy="    allowedEnvironments: [SIT]\n";
        try(ServerRuntime runtime=runtime(packages,runtimeConfig,"refresh-authority-data",DEFAULT_INSPECTION_TIMEOUT_MS,
                null,workerLibraries("refresh-authority-libs"),true,0,
                ref->System.getenv("ATT_SECRET_"+ref),false,packagePolicy,List.of())) {
            runtime.auth.createUser("alice","Alice","refresh authority fixture password","USER");
            ApiServlet servlet=servlet(runtime);
            assertEquals(0,packageRefreshEpoch(runtime,"p"));

            Captured denied=invokeAs(servlet,"alice","GET","/packages/p/package-configuration/effective",
                    Map.of("refresh","true","environment","PROD"),new byte[0]);
            assertEquals(403,denied.status,denied.bodyText());
            assertEquals("ATT-PACKAGE-ENVIRONMENT-DENIED",
                    ServerRuntime.JSON.readTree(denied.body()).path("error").path("code").asText());
            assertEquals(0,packageRefreshEpoch(runtime,"p"),
                    "A rejected environment must not invalidate other readers' scoped Worker cache");

            Captured accepted=invokeAs(servlet,"alice","GET","/packages/p/package-configuration/effective",
                    Map.of("refresh","true","environment","SIT"),new byte[0]);
            assertEquals(200,accepted.status,accepted.bodyText());
            assertEquals(1,packageRefreshEpoch(runtime,"p"),
                    "An authorized successful read advances only its Package refresh epoch");
            assertTrue(runtime.store.jobIds(10).isEmpty());
            assertTrue(runtime.store.schedules().isEmpty());
        }
    }

    @Test void staleResourceCursorRequiresRefreshAndRefreshRestartsFromCurrentLiveRevision() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("resource-cursor-live-packages"));
        Path packageRoot=createPackage(packages.resolve("p"));
        Path firstTemplate=Files.createDirectories(packageRoot.resolve("templates/FIRST")).resolve("template.yaml");
        Files.writeString(firstTemplate,"schemaVersion: att-template/v3.6\nname: FIRST\n"
                +"description: live cursor fixture\nactions:\n  note:\n    type: log\n    message: first\n");
        Path secondTemplate=Files.createDirectories(packageRoot.resolve("templates/SECOND")).resolve("template.yaml");
        Files.writeString(secondTemplate,"schemaVersion: att-template/v3.6\nname: SECOND BEFORE\n"
                +"description: live cursor fixture\nactions:\n  note:\n    type: log\n    message: second\n");
        Path runtimeConfig=sharedRuntimeConfig("resource-cursor-live-config");
        String packageRevisionState;
        try(ServerRuntime runtime=runtime(packages,runtimeConfig,"resource-cursor-live-data",
                DEFAULT_INSPECTION_TIMEOUT_MS,null,workerLibraries("resource-cursor-live-libs"))) {
            ApiServlet servlet=servlet(runtime);
            packageRevisionState=revisionStoreState(packageRoot);
            Captured first=invoke(servlet,"GET","/packages/p/resources",
                    Map.of("type","template","limit","1"),new byte[0]);
            JsonNode firstPage=ServerRuntime.JSON.readTree(first.body());
            assertEquals(200,first.status,first.bodyText());
            assertTrue(firstPage.path("nextCursor").isTextual(),firstPage.toString());
            String staleCursor=firstPage.path("nextCursor").asText();

            Set<java.nio.file.attribute.PosixFilePermission> originalMode=Files.getPosixFilePermissions(secondTemplate);
            Set<java.nio.file.attribute.PosixFilePermission> changedMode=new java.util.HashSet<>(originalMode);
            if(!changedMode.remove(java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE))
                changedMode.add(java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE);
            try {
                Files.setPosixFilePermissions(secondTemplate,changedMode);
                assertStaleResourceCursor(servlet,staleCursor);

                Captured modeRefresh=invoke(servlet,"GET","/packages/p/resources",
                        Map.of("type","template","limit","1","refresh","true"),new byte[0]);
                JsonNode modeRefreshPage=ServerRuntime.JSON.readTree(modeRefresh.body());
                assertEquals(200,modeRefresh.status,modeRefresh.bodyText());
                assertTrue(modeRefreshPage.path("nextCursor").isTextual(),modeRefreshPage.toString());
                Captured modeNext=invoke(servlet,"GET","/packages/p/resources",
                        Map.of("type","template","limit","1","cursor",modeRefreshPage.path("nextCursor").asText()),
                        new byte[0]);
                JsonNode modeNextPage=ServerRuntime.JSON.readTree(modeNext.body());
                assertEquals(200,modeNext.status,modeNext.bodyText());
                assertEquals("SECOND BEFORE",modeNextPage.path("items").get(0).path("name").asText(),modeNextPage.toString());

                Files.writeString(secondTemplate,"schemaVersion: att-template/v3.6\nname: SECOND AFTER\n"
                        +"description: live cursor fixture\nactions:\n  note:\n    type: log\n    message: second\n");
                assertStaleResourceCursor(servlet,modeRefreshPage.path("nextCursor").asText());

                Captured refreshed=invoke(servlet,"GET","/packages/p/resources",
                        Map.of("type","template","limit","1","refresh","true"),new byte[0]);
                JsonNode refreshedPage=ServerRuntime.JSON.readTree(refreshed.body());
                assertEquals(200,refreshed.status,refreshed.bodyText());
                assertTrue(refreshedPage.path("nextCursor").isTextual(),refreshedPage.toString());
                Captured next=invoke(servlet,"GET","/packages/p/resources",
                        Map.of("type","template","limit","1","cursor",refreshedPage.path("nextCursor").asText()),
                        new byte[0]);
                JsonNode nextPage=ServerRuntime.JSON.readTree(next.body());
                assertEquals(200,next.status,next.bodyText());
                assertEquals("SECOND AFTER",nextPage.path("items").get(0).path("name").asText(),nextPage.toString());
            } finally { Files.setPosixFilePermissions(secondTemplate,originalMode); }
            assertEquals(packageRevisionState,revisionStoreState(packageRoot),
                    "Live listing, stale-cursor rejection and refresh must not publish a persistent Package revision");
            assertTrue(runtime.store.jobIds(10).isEmpty());
            assertTrue(runtime.store.schedules().isEmpty());
        }
    }

    private void assertStaleResourceCursor(ApiServlet servlet,String cursor) throws Exception {
        Captured stale=invoke(servlet,"GET","/packages/p/resources",
                Map.of("type","template","limit","1","cursor",cursor),new byte[0]);
        assertEquals(409,stale.status,stale.bodyText());
        assertEquals("ATT-RESOURCE-CURSOR-STALE",
                ServerRuntime.JSON.readTree(stale.body()).path("error").path("code").asText(),stale.bodyText());
    }

    @Test void nativeArtifactStatusSurvivesNonLoadJobsAndCorruptOptionalLoadMetadata() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("artifact-status-packages"));
        createPackage(packages.resolve("p"));
        try(ServerRuntime runtime=runtime(packages,sharedRuntimeConfig(),"artifact-status-data",
                DEFAULT_INSPECTION_TIMEOUT_MS,null,workerLibraries("artifact-status-libs"))) {
            ApiServlet servlet=servlet(runtime);
            for(String command:List.of("run","debug")) {
                String id="debug".equals(command)?"J0000000000000731":"J0000000000000730";
                Path output=Files.createDirectories(runtime.outputDirectoryForJob(id));
                Files.writeString(output.resolve("native.txt"),"native report");
                Job job=new Job(id,command,"p","alice",new WorkerRequest(),new JobEvents(output.getParent().resolve("events.jsonl"),100));
                runtime.store.insert(job,"{}");job.status="PASS";job.finishedAt=Instant.now();runtime.store.update(job);
                ArtifactArchive.build(output,runtime.artifactArchivePath(id));
                Files.writeString(runtime.artifactArchivePath(id).resolveSibling("archive-status.json"),"{\"state\":\"READY\"}");
                Captured response=invoke(servlet,"GET","/jobs/"+id+"/artifacts/status",Collections.emptyMap(),new byte[0]);
                JsonNode overview=ServerRuntime.JSON.readTree(response.body());
                assertEquals(200,response.status,new String(response.body(),StandardCharsets.UTF_8));
                assertEquals("READY",overview.path("archiveStatus").asText());
                assertFalse(overview.has("loadReportV2"),command+" jobs must not expose a LOAD report extension.");
            }

            String id="J0000000000000732";
            Path output=Files.createDirectories(runtime.outputDirectoryForJob(id));
            Files.writeString(output.resolve("native.txt"),"native report");
            Job job=new Job(id,"load","p","alice",new WorkerRequest(),new JobEvents(output.getParent().resolve("events.jsonl"),100));
            runtime.store.insert(job,"{}");job.status="PASS";job.finishedAt=Instant.now();runtime.store.update(job);
            ArtifactArchive.build(output,runtime.artifactArchivePath(id));
            Files.writeString(runtime.artifactArchivePath(id).resolveSibling("archive-status.json"),"{\"state\":\"READY\"}");
            Path malformedSnapshot=output.getParent().resolve("sut-metrics/snapshot.json");
            Files.createDirectories(malformedSnapshot.getParent());
            Files.writeString(malformedSnapshot,"{not-json");
            Captured response=invoke(servlet,"GET","/jobs/"+id+"/artifacts/status",Collections.emptyMap(),new byte[0]);
            JsonNode overview=ServerRuntime.JSON.readTree(response.body());
            assertEquals(200,response.status,new String(response.body(),StandardCharsets.UTF_8));
            assertEquals("READY",overview.path("archiveStatus").asText());
            assertEquals("FAILED",overview.path("loadReportV2").path("state").asText());
        }
    }

    @Test void nativeResultWorkbookArchiveEntryDownloadsWithXlsxHeaders() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("native-xlsx-download-packages"));
        createPackage(packages.resolve("p"));
        try(ServerRuntime runtime=runtime(packages,sharedRuntimeConfig(),"native-xlsx-download-data",
                DEFAULT_INSPECTION_TIMEOUT_MS,null,workerLibraries("native-xlsx-download-libs"))) {
            String id="J0000000000000781";
            Path output=Files.createDirectories(runtime.outputDirectoryForJob(id));
            String runId="native-download";
            Path runDirectory=Files.createDirectories(output.resolve(runId));
            Path workbookPath=runDirectory.resolve(ArtifactArchive.NATIVE_CASE_RESULT_XLSX);Files.createDirectories(workbookPath.getParent());
            try(org.apache.poi.xssf.usermodel.XSSFWorkbook workbook=new org.apache.poi.xssf.usermodel.XSSFWorkbook();
                java.io.OutputStream stream=Files.newOutputStream(workbookPath)) {
                workbook.createSheet("Cases").createRow(0).createCell(0).setCellValue("Case ID");
                workbook.write(stream);
            }
            Files.writeString(runDirectory.resolve("run.yaml"),"schemaVersion: att-run/v2.1\nrun:\n"
                    +"  id: "+runId+"\n  targetType: nativeCase\n  nativeReportProtection: att-native-report/v1\n"
                    +"outputs:\n  html: report/index.html\n  xlsx: workbooks/native-cases.result.xlsx\n");
            byte[] expected=Files.readAllBytes(workbookPath);
            Job job=new Job(id,"run","p","alice",new WorkerRequest(),new JobEvents(output.getParent().resolve("events.jsonl"),100));
            job.executionSpec=nativeExecutionSpec("p",runId);
            job.resultJson=ServerRuntime.JSON.writeValueAsString(Map.of("executionId",runId,"status","PASS","exitCode",0));
            runtime.store.insert(job,"{}");job.status="PASS";job.finishedAt=Instant.now();runtime.store.update(job);
            ArtifactArchive.build(output,runtime.artifactArchivePath(id));
            Files.writeString(runtime.artifactArchivePath(id).resolveSibling("archive-status.json"),"{\"state\":\"READY\"}");

            ApiServlet servlet=servlet(runtime);
            Captured indexResponse=invoke(servlet,"GET","/jobs/"+id+"/artifacts",Collections.emptyMap(),new byte[0]);
            JsonNode index=ServerRuntime.JSON.readTree(indexResponse.body());
            assertEquals(200,indexResponse.status,index.toString());
            JsonNode workbookEntry=null;
            String expectedPath=runId+"/"+ArtifactArchive.NATIVE_CASE_RESULT_XLSX;
            for(JsonNode item:index.path("items"))if(expectedPath.equals(item.path("path").asText()))workbookEntry=item;
            assertNotNull(workbookEntry,"The XLSX must be visible in the archive-backed artifact index");
            assertEquals("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",workbookEntry.path("mediaType").asText());
            assertFalse(workbookEntry.path("preview").asBoolean());

            Captured download=invoke(servlet,"GET","/jobs/"+id+"/artifacts/view/"+expectedPath,
                    Collections.emptyMap(),new byte[0]);
            assertEquals(200,download.status);
            assertEquals("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",download.headers.get("Content-Type"));
            assertEquals("attachment; filename=\"native-cases.result.xlsx\"",download.headers.get("Content-Disposition"));
            assertArrayEquals(expected,download.body());
        }
    }

    @Test void nativeSourceWorkbookArchiveRequiresCurrentPackageEditor() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("native-source-xlsx-packages"));
        Path packageRoot=createPackage(packages.resolve("alice"));
        Path runtimeConfig=sharedRuntimeConfig("native-source-xlsx-runtime");
        Path data=temp.resolve("native-source-xlsx-data");
        Path serverFile=temp.resolve("native-source-xlsx-server.yaml");
        Path libs=workerLibraries("native-source-xlsx-libs");
        String server="server:\n  dataDir: "+ServerRuntimeTestSupport.yaml(data)+"\n"
                +"  runtimeConfigPath: "+ServerRuntimeTestSupport.yaml(runtimeConfig)+"\n"
                +"  authenticationRequired: true\n  auth: {mode: local}\n"
                +"  packageConfiguration: {sourceEditingEnabled: true}\n  inspection: {enabled: true}\nworkers: {}\npackages:\n"
                +"  allowedRoots: ["+ServerRuntimeTestSupport.yaml(packages)+"]\n  entries:\n"
                +"    alice:\n      path: "+ServerRuntimeTestSupport.yaml(packageRoot)+"\n      editors: [bob]\n";
        try(ServerRuntime runtime=new ServerRuntime(ServerConfig.load(Files.writeString(serverFile,server)),libs.toString())) {
            runtime.auth.createUser("alice","Alice","unused Alice password","USER");
            runtime.auth.createUser("bob","Bob","unused Bob password","USER");
            runtime.auth.createUser("carol","Carol","unused Carol password","USER");
            String id="J0000000000000791",runId="native-source-download";
            byte[] sourceWorkbookBytes=workbookBytes("Source",true);
            byte[] resultWorkbookBytes=workbookBytes("Cases",false);
            createScheduledNativeSourceWorkbookFixture(runtime,id,runId,"alice",sourceWorkbookBytes,resultWorkbookBytes);
            String nonEditorJobId="J0000000000000792",nonEditorRunId="native-source-no-editor";
            createScheduledNativeSourceWorkbookFixture(runtime,nonEditorJobId,nonEditorRunId,"carol",
                    sourceWorkbookBytes,resultWorkbookBytes);

            ApiServlet servlet=servlet(runtime);
            String sourcePath=runId+"/"+ArtifactArchive.NATIVE_SOURCE_WORKBOOK_XLSX;
            Captured editorZip=invokeAs(servlet,"alice","GET","/jobs/"+id+"/artifacts/archive.zip",Collections.emptyMap(),new byte[0],false);
            assertEquals(200,editorZip.status);
            Captured editorWorkbook=invokeAs(servlet,"alice","GET","/jobs/"+id+"/artifacts/view/"+sourcePath,Collections.emptyMap(),new byte[0],false);
            assertEquals(200,editorWorkbook.status);
            assertEquals("attachment; filename=\"native-cases.source-workbook.xlsx\"",editorWorkbook.headers.get("Content-Disposition"));
            assertArrayEquals(sourceWorkbookBytes,editorWorkbook.body());

            Captured nonEditorZip=invokeAs(servlet,"carol","GET","/jobs/"+id+"/artifacts/archive.zip",Collections.emptyMap(),new byte[0],false);
            assertEquals(403,nonEditorZip.status,"A RUN-only USER cannot download an archive containing the source workbook");
            Captured nonEditorWorkbook=invokeAs(servlet,"carol","GET","/jobs/"+id+"/artifacts/view/"+sourcePath,Collections.emptyMap(),new byte[0],false);
            assertEquals(403,nonEditorWorkbook.status,"A RUN-only USER cannot download the source workbook entry");
            Captured nonEditorStandardReport=invokeAs(servlet,"carol","GET","/jobs/"+id+"/artifacts/view/case.log",Collections.emptyMap(),new byte[0],false);
            assertEquals(200,nonEditorStandardReport.status,"Standard artifacts retain their existing access policy");
            Captured nonEditorIndex=invokeAs(servlet,"carol","GET","/jobs/"+id+"/artifacts",Collections.emptyMap(),new byte[0],false);
            assertFalse(new String(nonEditorIndex.body(),StandardCharsets.UTF_8).contains(sourcePath),
                    "The source-workbook path is not listed after editor access is revoked or absent");

            String excludedPath=nonEditorRunId+"/"+ArtifactArchive.NATIVE_SOURCE_WORKBOOK_XLSX;
            Captured nonEditorJobZip=invokeAs(servlet,"carol","GET","/jobs/"+nonEditorJobId+"/artifacts/archive.zip",Collections.emptyMap(),new byte[0],false);
            assertEquals(200,nonEditorJobZip.status,"A non-editor Job still receives ordinary artifacts when its source workbook is omitted at build time");
            Captured nonEditorJobIndex=invokeAs(servlet,"carol","GET","/jobs/"+nonEditorJobId+"/artifacts",Collections.emptyMap(),new byte[0],false);
            assertFalse(new String(nonEditorJobIndex.body(),StandardCharsets.UTF_8).contains(excludedPath),
                    "A source workbook is omitted when the stored Job principal is not a current Package editor");

            runtime.auth.disable("alice");
            assertThrows(ServerRuntime.AuthoringSourceDeniedException.class,()->runtime.openArtifactArchive(id,true,"alice"),
                    "A revoked editor loses access to the containing archive");
            assertThrows(ServerRuntime.AuthoringSourceDeniedException.class,()->runtime.archiveEntry(id,sourcePath,"alice"),
                    "A revoked editor loses access to the individual source workbook");
            Captured otherCurrentEditorZip=invokeAs(servlet,"bob","GET","/jobs/"+id+"/artifacts/archive.zip",Collections.emptyMap(),new byte[0],false);
            assertEquals(200,otherCurrentEditorZip.status,
                    "Another current editor can read the existing workbook after the original principal is disabled");
            Captured otherCurrentEditorWorkbook=invokeAs(servlet,"bob","GET","/jobs/"+id+"/artifacts/view/"+sourcePath,Collections.emptyMap(),new byte[0],false);
            assertEquals(200,otherCurrentEditorWorkbook.status);
            assertArrayEquals(sourceWorkbookBytes,otherCurrentEditorWorkbook.body());
        }
    }

    @Test void nativeSourceWorkbookArchiveIsOmittedWhenLegacyFlagIsFalse() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("native-source-disabled-packages"));
        Path packageRoot=createPackage(packages.resolve("alice"));
        Path runtimeConfig=sharedRuntimeConfig("native-source-disabled-runtime");
        Path data=temp.resolve("native-source-disabled-data");
        Path serverFile=temp.resolve("native-source-disabled-server.yaml");
        Path libs=workerLibraries("native-source-disabled-libs");
        String server="server:\n  dataDir: "+ServerRuntimeTestSupport.yaml(data)+"\n"
                +"  runtimeConfigPath: "+ServerRuntimeTestSupport.yaml(runtimeConfig)+"\n"
                +"  authenticationRequired: true\n  auth: {mode: local}\n"
                +"  packageConfiguration: {sourceEditingEnabled: false}\n  inspection: {enabled: true}\nworkers: {}\npackages:\n"
                +"  allowedRoots: ["+ServerRuntimeTestSupport.yaml(packages)+"]\n  entries:\n"
                +"    alice:\n      path: "+ServerRuntimeTestSupport.yaml(packageRoot)+"\n";
        try(ServerRuntime runtime=new ServerRuntime(ServerConfig.load(Files.writeString(serverFile,server)),libs.toString())) {
            runtime.auth.createUser("alice","Alice","unused Alice password","USER");
            runtime.auth.createUser("bob","Bob","unused Bob password","USER");
            String id="J0000000000000793",runId="native-source-disabled";
            byte[] sourceWorkbookBytes=workbookBytes("Source",true);
            byte[] resultWorkbookBytes=workbookBytes("Cases",false);
            createScheduledNativeSourceWorkbookFixture(runtime,id,runId,"alice",sourceWorkbookBytes,resultWorkbookBytes);

            ApiServlet servlet=servlet(runtime);
            String sourcePath=runId+"/"+ArtifactArchive.NATIVE_SOURCE_WORKBOOK_XLSX;
            assertFalse(runtime.config.packageConfiguration.sourceEditingEnabled);
            Captured ownerZip=invokeAs(servlet,"alice","GET","/jobs/"+id+"/artifacts/archive.zip",Collections.emptyMap(),new byte[0],false);
            assertEquals(200,ownerZip.status,"The owner retains ordinary historical artifacts");
            Captured ownerIndex=invokeAs(servlet,"alice","GET","/jobs/"+id+"/artifacts",Collections.emptyMap(),new byte[0],false);
            assertEquals(200,ownerIndex.status);
            assertFalse(new String(ownerIndex.body(),StandardCharsets.UTF_8).contains(sourcePath),
                    "The legacy flag prevents the private source workbook from appearing in the archive index");
            for(String requester:List.of("alice","bob")) {
                Captured sourceWorkbook=invokeAs(servlet,requester,"GET","/jobs/"+id+"/artifacts/view/"+sourcePath,
                        Collections.emptyMap(),new byte[0],false);
                assertEquals(403,sourceWorkbook.status,requester+" cannot read the private workbook while the legacy flag is false");
            }
            Captured ownerStandardReport=invokeAs(servlet,"alice","GET","/jobs/"+id+"/artifacts/view/case.log",
                    Collections.emptyMap(),new byte[0],false);
            assertEquals(200,ownerStandardReport.status,"The flag does not disable ordinary historical artifacts");
        }
    }

    private static void createScheduledNativeSourceWorkbookFixture(ServerRuntime runtime,String id,String runId,
            String principal,byte[] sourceWorkbookBytes,byte[] resultWorkbookBytes) throws Exception {
        Path output=Files.createDirectories(runtime.outputDirectoryForJob(id));
        Files.writeString(output.resolve("case.log"),"ordinary report remains available\n");
        Path runDirectory=Files.createDirectories(output.resolve(runId));
        Path sourceWorkbook=runDirectory.resolve(ArtifactArchive.NATIVE_SOURCE_WORKBOOK_XLSX);
        Path resultWorkbook=runDirectory.resolve(ArtifactArchive.NATIVE_CASE_RESULT_XLSX);
        Files.createDirectories(sourceWorkbook.getParent());Files.write(sourceWorkbook,sourceWorkbookBytes);
        Files.createDirectories(resultWorkbook.getParent());Files.write(resultWorkbook,resultWorkbookBytes);
        String outputDigest=sha256(sourceWorkbookBytes);
        String formulaDigest=att.report.NativeSourceWorkbookReportWriter.formulaInventorySha256(sourceWorkbookBytes);
        Files.writeString(runDirectory.resolve("run.yaml"),"schemaVersion: att-run/v2.1\nrun:\n"
                +"  id: "+runId+"\n  targetType: nativeCase\n  nativeReportProtection: att-native-report/v1\n"
                +"  sourceWorkbookReport:\n    schemaVersion: att-native-source-workbook-report/v1\n"
                +"    status: written\n    outputPath: "+ArtifactArchive.NATIVE_SOURCE_WORKBOOK_XLSX+"\n"
                +"    sourceSha256: "+outputDigest+"\n    outputSha256: "+outputDigest+"\n"
                +"    formulaSha256: "+formulaDigest+"\noutputs:\n"
                +"  html: report/index.html\n  xlsx: "+ArtifactArchive.NATIVE_CASE_RESULT_XLSX+"\n"
                +"  sourceWorkbookXlsx: "+ArtifactArchive.NATIVE_SOURCE_WORKBOOK_XLSX+"\n");

        Job job=new Job(id,"run","alice",principal,new WorkerRequest(),new JobEvents(output.getParent().resolve("events.jsonl"),100));
        job.submissionSource="manual";
        job.submittedBy=principal;
        job.executionPrincipal=principal;
        job.executionSpec=nativeExecutionSpec("alice",runId);
        job.resultJson=ServerRuntime.JSON.writeValueAsString(Map.of("executionId",runId,"status","PASS","exitCode",0));
        runtime.store.insert(job,"{}");job.status="PASS";job.finishedAt=Instant.now();runtime.store.update(job);
        runtime.scheduleArtifactArchive(id);
        Path status=runtime.artifactArchivePath(id).resolveSibling("archive-status.json");
        for(int attempt=0;attempt<400;attempt++) {
            if(Files.isRegularFile(status)) {
                JsonNode state=ServerRuntime.JSON.readTree(status.toFile()).path("state");
                if("READY".equals(state.asText()))return;
                if("FAILED".equals(state.asText()))throw new AssertionError("Archive publication failed for "+id+": "+Files.readString(status));
            }
            Thread.sleep(25L);
        }
        fail("Timed out waiting for artifact archive for "+id);
    }

    private static byte[] workbookBytes(String sheetName,boolean includeFormula) throws Exception {
        try(XSSFWorkbook workbook=new XSSFWorkbook();ByteArrayOutputStream bytes=new ByteArrayOutputStream()) {
            Sheet sheet=workbook.createSheet(sheetName);Row header=sheet.createRow(0);header.createCell(0).setCellValue("ID");
            Row row=sheet.createRow(1);row.createCell(0).setCellValue("case-1");
            if(includeFormula)row.createCell(1).setCellFormula("1+1");
            workbook.write(bytes);return bytes.toByteArray();
        }
    }

    private static String nativeExecutionSpec(String packageId,String runId) throws Exception {
        var definition=ServerRuntime.JSON.createObjectNode();
        definition.put("schemaVersion",RunDefinition.NATIVE_CASE_VERSION);
        definition.put("executionType","run");definition.put("packageId",packageId);
        var target=definition.putObject("target");target.put("type","nativeCase");target.put("definitionId","fixture.case");
        target.putObject("selection").putArray("resolvedCaseIds").add("one");
        definition.putObject("options").put("runId",runId);
        return new JobExecutionSpec(definition,"a".repeat(64),null).json();
    }

    @Test void centralExternalConfigEditsStayUnreviewedAcrossRestartAndPauseNewJobs() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("external-config-packages"));
        createPackage(packages.resolve("p"));
        Path runtimeConfig=sharedRuntimeConfig();
        Path libs=workerLibraries("external-config-libs");
        String dataName="external-config-data";
        String original=Files.readString(runtimeConfig);
        String baseRevision;
        ServerRuntime first=runtime(packages,runtimeConfig,dataName,DEFAULT_INSPECTION_TIMEOUT_MS,null,libs,true,true);
        try {
            baseRevision=first.changeSetPublisher.currentRevisions(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,
                    ChangeSetPublisher.CENTRAL_SCOPE_ID,"alice",true).get("baseSourceRevision");
            Files.writeString(runtimeConfig,original+"# unreviewed deployment edit\n");
            var status=first.configurationActivationStatus();
            assertEquals(att.server.api.source.SourceManagementContracts.ActivationState.FAILED,status.state);
            assertEquals("ATT-CONFIG-EXTERNAL-SOURCE-DRIFT",status.failureCode);
            assertEquals(baseRevision,first.changeSetPublisher.currentRevisions(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,
                    ChangeSetPublisher.CENTRAL_SCOPE_ID,"alice",true).get("baseSourceRevision"),
                    "An out-of-band edit must not become the Studio draft base revision.");
            Captured blocked=invokeAs(servlet(first),"POST","/jobs/run",Map.of(),
                    ServerRuntime.JSON.writeValueAsBytes(Map.of("packageId","p")),"alice",
                    Set.of(first.config.authorization.userRole));
            assertEquals(409,blocked.status,new String(blocked.body(),StandardCharsets.UTF_8));
            assertEquals("ATT-CONFIG-ACTIVATION-FAILED",ServerRuntime.JSON.readTree(blocked.body()).path("error").path("code").asText());
        } finally { first.close(); }

        try(ServerRuntime restarted=runtime(packages,runtimeConfig,dataName,DEFAULT_INSPECTION_TIMEOUT_MS,null,libs,true,true)) {
            var status=restarted.configurationActivationStatus();
            assertEquals(att.server.api.source.SourceManagementContracts.ActivationState.FAILED,status.state);
            assertEquals("ATT-CONFIG-EXTERNAL-SOURCE-DRIFT",status.failureCode);
            assertEquals(baseRevision,restarted.changeSetPublisher.currentRevisions(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,
                    ChangeSetPublisher.CENTRAL_SCOPE_ID,"alice",true).get("baseSourceRevision"));

            String domain=ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,scope=ChangeSetPublisher.CENTRAL_SCOPE_ID;
            long historyBefore=restarted.store.sourcePublicationHistory(domain,scope,0,20).total;
            Map<String,Object> pending=restarted.changeSetPublisher.stage(domain,scope,"alice",true,baseRevision,null,
                    List.of(ChangeSetPublisher.OperationInput.replace("config/config.yaml",
                            (original+"# pending legacy draft\n").getBytes(StandardCharsets.UTF_8))));
            String draftId=(String)pending.get("changeSetId");
            ApiServlet servlet=servlet(restarted);
            for(String route:List.of("/configuration/change-sets","/configuration/change-sets/"+draftId+"/publish",
                    "/configuration/change-sets/"+draftId+"/discard")) {
                // The request proxy fails the test if the Servlet tries to open the body.
                Captured retired=invokeAsAdmin(servlet,"alice","POST",route,Map.of(),null);
                assertEquals(410,retired.status,retired.bodyText());
            }
            assertEquals(historyBefore,restarted.store.sourcePublicationHistory(domain,scope,0,20).total);
            assertEquals(Boolean.TRUE,restarted.changeSetPublisher.discard(domain,scope,"alice",true,draftId).get("discarded"));
            assertEquals(original+"# unreviewed deployment edit\n",Files.readString(runtimeConfig));
            assertEquals(att.server.api.source.SourceManagementContracts.ActivationState.FAILED,
                    restarted.configurationActivationStatus().state);
        }
    }

    @Test void centralExternalConfigDriftClearsAfterMirrorRestoreAndResumesNewJobs() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("external-drift-recovery-packages"));
        createPackage(packages.resolve("p"));
        Path runtimeConfig=sharedRuntimeConfig();
        Path libs=workerLibraries("external-drift-recovery-libs");
        String original=Files.readString(runtimeConfig);
        try(ServerRuntime runtime=runtime(packages,runtimeConfig,"external-drift-recovery-data",
                DEFAULT_INSPECTION_TIMEOUT_MS,null,libs,true,true)) {
            Files.writeString(runtimeConfig,original+"# unreviewed deployment edit\n");
            var drift=runtime.configurationActivationStatus();
            assertEquals(att.server.api.source.SourceManagementContracts.ActivationState.FAILED,drift.state);
            assertEquals("ATT-CONFIG-EXTERNAL-SOURCE-DRIFT",drift.failureCode);

            byte[] runRequest=ServerRuntime.JSON.writeValueAsBytes(Map.of("packageId","p","all",true));
            Captured blocked=invokeAs(servlet(runtime),"POST","/jobs/run",Map.of(),runRequest,"alice",
                    Set.of(runtime.config.authorization.userRole));
            assertEquals(409,blocked.status,new String(blocked.body(),StandardCharsets.UTF_8));

            Files.writeString(runtimeConfig,original);
            var recovered=runtime.configurationActivationStatus();
            assertEquals(att.server.api.source.SourceManagementContracts.ActivationState.ACTIVE,recovered.state);
            assertNull(recovered.failureCode);
            Captured admitted=invokeAs(servlet(runtime),"POST","/jobs/run",Map.of(),runRequest,"alice",
                    Set.of(runtime.config.authorization.userRole));
            assertEquals(202,admitted.status,new String(admitted.body(),StandardCharsets.UTF_8));
        }
    }

    @Test void emptyRegisteredPackageReturnsEmptyInspectorInventoryAndDoesNotAffectAnotherPackage() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("empty-package-packages"));
        Files.createDirectory(packages.resolve("lilyzhou"));
        createPackage(packages.resolve("healthy"));
        Path broken=createPackage(packages.resolve("broken"));
        Files.delete(broken.resolve("templates"));
        Files.writeString(broken.resolve("templates"),"not a directory");
        try(ServerRuntime runtime=runtime(packages,sharedRuntimeConfig(),"empty-package-data",DEFAULT_INSPECTION_TIMEOUT_MS,null,workerLibraries("empty-package-libs"))) {
            ApiServlet servlet=servlet(runtime);
            Captured catalogResponse=invoke(servlet,"GET","/packages/lilyzhou/load-catalog",Map.of("limit","100"),new byte[0]);
            JsonNode catalog=ServerRuntime.JSON.readTree(catalogResponse.body());
            assertEquals(200,catalogResponse.status,new String(catalogResponse.body(),StandardCharsets.UTF_8));
            assertTrue(catalog.path("items").isArray());assertEquals(0,catalog.path("items").size());
            assertEquals(0,catalog.path("total").asInt());assertTrue(catalog.path("nextCursor").isMissingNode()||catalog.path("nextCursor").isNull(),catalog.toString());
            assertTrue(catalogResponse.headers.get("X-ATT-Inspection-Revision").matches("[A-Za-z0-9_-]{43}"),catalogResponse.headers.toString());

            Captured resourcesResponse=invoke(servlet,"GET","/packages/lilyzhou/resources",Map.of("type","template"),new byte[0]);
            JsonNode resources=ServerRuntime.JSON.readTree(resourcesResponse.body());
            assertEquals(200,resourcesResponse.status,new String(resourcesResponse.body(),StandardCharsets.UTF_8));
            assertTrue(resources.path("items").isArray());assertEquals(0,resources.path("items").size());
            assertFalse(Files.exists(packages.resolve("lilyzhou/templates")));
            assertFalse(Files.exists(packages.resolve("lilyzhou/testcase")));
            assertFalse(Files.exists(packages.resolve("lilyzhou/load")));

            Captured invalidRoot=invoke(servlet,"GET","/packages/broken/resources",Map.of("type","template"),new byte[0]);
            JsonNode invalidBody=ServerRuntime.JSON.readTree(invalidRoot.body());
            assertEquals(422,invalidRoot.status,new String(invalidRoot.body(),StandardCharsets.UTF_8));
            assertEquals("ATT-RESOURCE-ROOT-INVALID",invalidBody.path("diagnostics").path(0).path("code").asText());
            assertEquals("resources.templatesRoot",invalidBody.path("diagnostics").path(0).path("field").asText());
            assertFalse(new String(invalidRoot.body(),StandardCharsets.UTF_8).contains(packages.toString()));

            Captured nextPackage=invoke(servlet,"GET","/packages/healthy/resources",Map.of("type","template"),new byte[0]);
            assertEquals(200,nextPackage.status,new String(nextPackage.body(),StandardCharsets.UTF_8));
            Captured retried=invoke(servlet,"GET","/packages/lilyzhou/load-catalog",Map.of("limit","100"),new byte[0]);
            assertEquals(200,retried.status,new String(retried.body(),StandardCharsets.UTF_8));
            assertEquals(0,ServerRuntime.JSON.readTree(retried.body()).path("items").size());
            stopInspectionProcesses(runtime);
        }
    }

    @Test void packageFileIndexPagesCanonicalReferencesWithCallSitesAndRejectsStaleCursors() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("package-file-index-packages"));
        Path packageRoot=createPackage(packages.resolve("alice"));
        Path template=Files.createDirectories(packageRoot.resolve("templates/SAMPLE")).resolve("template.yaml");
        Files.writeString(template,"schemaVersion: att-template/v3.6\nname: SAMPLE\ndescription: File index fixture\nactions:\n"
                +"  sendRequest:\n    type: log\n    message: '&{./input.json}'\n"
                +"  retryRequest:\n    type: log\n    message: '&{./input.json}'\n"
                +"  sendArchive:\n    type: log\n    message: '&{./archive.xml}'\n");
        Files.writeString(packageRoot.resolve("templates/SAMPLE/input.json"),"{\"ok\":true}\n");
        Files.writeString(packageRoot.resolve("templates/SAMPLE/archive.xml"),"<archive/>\n");
        Path runtimeConfig=sharedRuntimeConfig();
        try(ServerRuntime runtime=runtime(packages,runtimeConfig,"package-file-index-data",DEFAULT_INSPECTION_TIMEOUT_MS,null,
                workerLibraries("package-file-index-libs"))) {
            ApiServlet servlet=servlet(runtime);
            Captured resources=invokeAs(servlet,"alice","GET","/packages/alice/resources",
                    Map.of("type","template"),new byte[0]);
            JsonNode resourcePage=ServerRuntime.JSON.readTree(resources.body());
            assertEquals(200,resources.status,new String(resources.body(),StandardCharsets.UTF_8));
            assertEquals(1,resourcePage.path("total").asInt(),resourcePage.toString());
            assertEquals("ready",resourcePage.path("items").get(0).path("state").asText(),resourcePage.toString());
            assertEquals(true,resourcePage.path("items").get(0).path("sourceAvailable").asBoolean(),resourcePage.toString());
            Captured first=invokeAs(servlet,"alice","GET","/packages/alice/resources/files",
                    Map.of("limit","1"),new byte[0]);
            JsonNode firstPage=ServerRuntime.JSON.readTree(first.body());
            assertEquals(200,first.status,new String(first.body(),StandardCharsets.UTF_8));
            assertEquals(2,firstPage.path("total").asInt(),firstPage.toString());
            assertEquals("COMPLETE",firstPage.path("coverage").path("state").asText());
            JsonNode input=firstPage.path("items").get(0);
            assertEquals("templates/SAMPLE/archive.xml",input.path("path").asText());
            assertFalse(firstPage.path("nextCursor").asText().isBlank());

            String cursor=firstPage.path("nextCursor").asText();
            Captured second=invokeAs(servlet,"alice","GET","/packages/alice/resources/files",
                    Map.of("limit","1","cursor",cursor),new byte[0]);
            JsonNode secondPage=ServerRuntime.JSON.readTree(second.body());
            assertEquals(200,second.status,new String(second.body(),StandardCharsets.UTF_8));
            assertEquals("templates/SAMPLE/input.json",secondPage.path("items").get(0).path("path").asText());
            JsonNode use=secondPage.path("items").get(0).path("uses").get(0);
            assertEquals("SAMPLE",use.path("label").asText());
            assertEquals(2,use.path("callSites").size());
            assertEquals(Set.of("sendRequest","retryRequest"),java.util.stream.StreamSupport.stream(
                    secondPage.path("items").get(0).path("uses").get(0).path("callSites").spliterator(),false)
                    .map(callSite->callSite.path("actionId").asText()).collect(java.util.stream.Collectors.toSet()));
            Files.writeString(packageRoot.resolve("templates/SAMPLE/input.json"),"{\"ok\":false}\n");
            Captured stale=invokeAs(servlet,"alice","GET","/packages/alice/resources/files",
                    Map.of("limit","1","cursor",cursor),new byte[0]);
            JsonNode staleBody=ServerRuntime.JSON.readTree(stale.body());
            assertEquals(409,stale.status,new String(stale.body(),StandardCharsets.UTF_8));
            assertEquals("ATT-RESOURCE-CURSOR-STALE",staleBody.path("error").path("code").asText());
            stopInspectionProcesses(runtime);
        }
    }

    @Test void liveReadApisObserveExternalPackageAndGlobalConfigEditsWithoutMovingRevisionPointers() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("live-read-packages"));
        Path packageRoot=createPackage(packages.resolve("p"));
        Path template=Files.createDirectories(packageRoot.resolve("templates/SAMPLE")).resolve("template.yaml");
        Files.writeString(template,"schemaVersion: att-template/v3.6\nname: SAMPLE\ndescription: Initial live source\nactions:\n"
                +"  log:\n    type: log\n    message: safe\n");
        Path runtimeConfig=sharedRuntimeConfig("live-read-runtime");
        Path libs=workerLibraries("live-read-libs");
        Path data=temp.resolve("live-read-data");
        assertTrue(Files.notExists(data));
        String resourceId;
        String packageSourceRevisionBeforeEdit;
        String executionRevisionBeforeEdit;
        String packageRevisionStateAfterReads;
        String globalConfigRevisionStateAfterReads;
        try(ServerRuntime runtime=runtime(packages,runtimeConfig,"live-read-data",DEFAULT_INSPECTION_TIMEOUT_MS,null,
                libs)) {
            ApiServlet servlet=servlet(runtime);
            String packageRevisionState=revisionStoreState(packageRoot);
            String globalConfigRevisionState=revisionStoreState(ServerConfig.runtimeConfigRoot(runtimeConfig));

            Captured resources=invokeAs(servlet,"alice","GET","/packages/p/resources",
                    Map.of("type","template"),new byte[0]);
            JsonNode resourcePage=ServerRuntime.JSON.readTree(resources.body());
            assertEquals(200,resources.status,new String(resources.body(),StandardCharsets.UTF_8));
            assertEquals(1,resourcePage.path("items").size(),resourcePage.toString());
            resourceId=resourcePage.path("items").get(0).path("resourceId").asText();
            Captured initialScope=invokeAs(servlet,"alice","GET","/packages/p/scope",Collections.emptyMap(),new byte[0]);
            JsonNode initialScopeBody=ServerRuntime.JSON.readTree(initialScope.body());
            assertEquals(200,initialScope.status,initialScope.bodyText());
            packageSourceRevisionBeforeEdit=initialScopeBody.path("packageSourceRevision").asText();
            executionRevisionBeforeEdit=initialScopeBody.path("executionRevisionDigest").asText();

            Files.writeString(template,"schemaVersion: att-template/v3.6\nname: UPDATED SAMPLE\ndescription: External edit is live\nactions:\n"
                    +"  log:\n    type: log\n    message: safe\n");
            Files.writeString(runtimeConfig,Files.readString(runtimeConfig).replace("environment: SIT\n","environment: UAT\n")
                    .replace("  SIT: {}\n","  SIT: {}\n  UAT: {}\n"));

            Captured liveScope=invokeAs(servlet,"alice","GET","/packages/p/scope",Collections.emptyMap(),new byte[0]);
            JsonNode liveScopeBody=ServerRuntime.JSON.readTree(liveScope.body());
            assertEquals(200,liveScope.status,liveScope.bodyText());
            assertNotEquals(packageSourceRevisionBeforeEdit,liveScopeBody.path("packageSourceRevision").asText(),
                    "The execution preview scope must resolve the edited Package from its registered live root");
            assertNotEquals(executionRevisionBeforeEdit,liveScopeBody.path("executionRevisionDigest").asText(),
                    "The execution preview scope must bind the edited Global Config context");
            assertEquals("UAT",liveScopeBody.path("environment").asText(),liveScopeBody.toString());

            Captured source=invokeAs(servlet,"alice","GET","/packages/p/resources/template/"+resourceId+"/source",
                    Collections.emptyMap(),new byte[0]);
            JsonNode sourceBody=ServerRuntime.JSON.readTree(source.body());
            assertEquals(200,source.status,new String(source.body(),StandardCharsets.UTF_8));
            assertTrue(sourceBody.path("available").asBoolean(),sourceBody.toString());
            assertTrue(sourceBody.path("text").asText().contains("External edit is live"),sourceBody.toString());

            Captured refreshedResources=invokeAs(servlet,"alice","GET","/packages/p/resources",
                    Map.of("type","template","refresh","true"),new byte[0]);
            JsonNode refreshedPage=ServerRuntime.JSON.readTree(refreshedResources.body());
            assertEquals(200,refreshedResources.status,refreshedResources.bodyText());
            assertEquals("UPDATED SAMPLE",refreshedPage.path("items").get(0).path("name").asText(),refreshedPage.toString());
            Captured cursorRefresh=invokeAs(servlet,"alice","GET","/packages/p/resources",
                    Map.of("type","template","refresh","true","cursor","ignored"),new byte[0]);
            assertEquals(400,cursorRefresh.status,"a refresh cannot continue a previous resource page");

            Captured refreshedGlobalConfig=invokeAs(servlet,"alice","GET","/configuration/files",
                    Map.of("refresh","true"),new byte[0]);
            assertEquals(200,refreshedGlobalConfig.status,refreshedGlobalConfig.bodyText());
            Captured refreshedPackageConfig=invokeAs(servlet,"alice","GET","/packages/p/package-configuration/effective",
                    Map.of("refresh","true"),new byte[0]);
            assertEquals(200,refreshedPackageConfig.status,refreshedPackageConfig.bodyText());

            Captured configuration=invokeAs(servlet,"alice","GET","/packages/p/configuration",
                    Collections.emptyMap(),new byte[0]);
            assertEquals(200,configuration.status,new String(configuration.body(),StandardCharsets.UTF_8));
            assertTrue(new String(configuration.body(),StandardCharsets.UTF_8).contains("UAT"),
                    new String(configuration.body(),StandardCharsets.UTF_8));
            Captured sharedConfiguration=invokeAsAdmin(servlet,"admin","GET","/configuration/declared",
                    Collections.emptyMap(),new byte[0]);
            assertEquals(200,sharedConfiguration.status,sharedConfiguration.bodyText());
            assertTrue(sharedConfiguration.bodyText().contains("UAT"),sharedConfiguration.bodyText());

            String liveConfig=Files.readString(runtimeConfig);
            Files.delete(runtimeConfig);
            Captured missingConfig=invokeAs(servlet,"alice","GET","/packages/p/configuration",
                    Collections.emptyMap(),new byte[0]);
            assertEquals(400,missingConfig.status,missingConfig.bodyText());
            assertTrue(missingConfig.bodyText().contains("Configured Global Config is missing or unreadable"),
                    missingConfig.bodyText());
            assertFalse(missingConfig.bodyText().contains(runtimeConfig.toString()),missingConfig.bodyText());
            Files.writeString(runtimeConfig,liveConfig);

            assertEquals(packageRevisionState,revisionStoreState(packageRoot),
                    "Package reads must not create or move SourceRevisionStore pointers after an external edit");
            assertEquals(globalConfigRevisionState,revisionStoreState(ServerConfig.runtimeConfigRoot(runtimeConfig)),
                    "Global Config reads must not create or move SourceRevisionStore pointers after an external edit");
            packageRevisionStateAfterReads=revisionStoreState(packageRoot);
            globalConfigRevisionStateAfterReads=revisionStoreState(ServerConfig.runtimeConfigRoot(runtimeConfig));
        }

        assertNoReadOnlySideEffects(data,Map.of());
        try(ServerRuntime restarted=runtime(packages,runtimeConfig,"live-read-data",DEFAULT_INSPECTION_TIMEOUT_MS,null,libs)) {
            String packageRevisionStateAfterRestart=revisionStoreState(packageRoot);
            assertEquals(packageRevisionStateAfterReads,packageRevisionStateAfterRestart,
                    "Restart must not import the configured Package mirror into a persistent revision");
            assertEquals(globalConfigRevisionStateAfterReads,revisionStoreState(ServerConfig.runtimeConfigRoot(runtimeConfig)),
                    "Restart after an external Config edit must not move the legacy revision pointer");
            Captured source=invokeAs(servlet(restarted),"alice","GET","/packages/p/resources/template/"+resourceId+"/source",
                    Collections.emptyMap(),new byte[0]);
            JsonNode sourceBody=ServerRuntime.JSON.readTree(source.body());
            assertEquals(200,source.status,source.bodyText());
            assertTrue(sourceBody.path("text").asText().contains("External edit is live"),sourceBody.toString());
            assertEquals(packageRevisionStateAfterRestart,revisionStoreState(packageRoot),
                    "A live Package source read after restart must not move the legacy revision pointer");
            Captured sharedConfiguration=invokeAsAdmin(servlet(restarted),"admin","GET","/configuration/declared",
                    Collections.emptyMap(),new byte[0]);
            assertEquals(200,sharedConfiguration.status,sharedConfiguration.bodyText());
            assertTrue(sharedConfiguration.bodyText().contains("UAT"),sharedConfiguration.bodyText());
            assertEquals(globalConfigRevisionStateAfterReads,
                    revisionStoreState(ServerConfig.runtimeConfigRoot(runtimeConfig)),
                    "A Shared Config read after restart must not move the legacy Central Config revision pointer");
        }
        assertNoReadOnlySideEffects(data,Map.of());
    }

    // Run only after close so the evidence query cannot initialize or change the scratch database.
    private static void assertNoReadOnlySideEffects(Path data,Map<String,String> expectedValidations) throws Exception {
        String url="jdbc:h2:file:"+data.resolve("db/att-server").toString().replace('\\','/')
                +";IFEXISTS=TRUE;ACCESS_MODE_DATA=r";
        var database=new org.h2.jdbcx.JdbcDataSource();
        database.setURL(url);
        try(var connection=database.getConnection("sa","");
            var query=connection.createStatement()) {
            for(String table:List.of("jobs","job_worker_processes","source_publication_audit",
                    "load_schedules","load_schedule_executions","saved_load_scenarios")) {
                try(var rows=query.executeQuery("SELECT COUNT(*) FROM "+table)) {
                    assertTrue(rows.next());
                    assertEquals(0L,rows.getLong(1),table);
                }
            }
            Map<String,String> validations=new java.util.TreeMap<>();
            try(var rows=query.executeQuery("SELECT validation_id,source_revision,state FROM validation_records")) {
                while(rows.next()) {
                    assertEquals("COMPLETED",rows.getString(3));
                    validations.put(rows.getString(1),rows.getString(2));
                }
            }
            assertEquals(expectedValidations,validations);
        }
        for(String name:List.of("source-transactions","package-source-history","job-source-closures")) {
            Path root=data.resolve(name);
            if(Files.notExists(root,java.nio.file.LinkOption.NOFOLLOW_LINKS))continue;
            assertTrue(Files.isDirectory(root,java.nio.file.LinkOption.NOFOLLOW_LINKS),name);
            try(var entries=Files.walk(root)) {
                assertEquals(List.of(),entries.filter(path->!Files.isDirectory(path,java.nio.file.LinkOption.NOFOLLOW_LINKS))
                        .map(root::relativize).toList(),name);
            }
        }
    }

    @Test void configValidationTracksLiveEditsWithoutPublishingOrReplacingHistory() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("validate-packages"));
        Path pkg=createPackage(packages.resolve("p"));
        Path config=sharedRuntimeConfig("validate-runtime");
        Path configRoot=ServerConfig.runtimeConfigRoot(config);
        Path libs=workerLibraries("validate-libs");
        Path data=temp.resolve("validate-data");
        Map<String,String> history=new java.util.TreeMap<>();
        String packageState,configState;
        try(ServerRuntime runtime=runtime(packages,config,"validate-data",DEFAULT_INSPECTION_TIMEOUT_MS,null,libs,true,1,ref->null,false)) {
            ApiServlet api=servlet(runtime);
            packageState=revisionStoreState(pkg);
            configState=revisionStoreState(configRoot);
            String first=validateConfig(api,history);
            Files.writeString(config,Files.readString(config).replace("timeoutMs: 10000","timeoutMs: 12000"));
            assertEquals("STALE",validationRecord(api,first).path("applicability").asText());
            String next=validateConfig(api,history);
            assertNotEquals(history.get(first),history.get(next));
            assertEquals(packageState,revisionStoreState(pkg));
            assertEquals(configState,revisionStoreState(configRoot));
        }
        assertNoReadOnlySideEffects(data,history);
        try(ServerRuntime runtime=runtime(packages,config,"validate-data",DEFAULT_INSPECTION_TIMEOUT_MS,null,libs,true,1,ref->null,false)) {
            ApiServlet api=servlet(runtime);
            for(var entry:history.entrySet()) {
                JsonNode saved=validationRecord(api,entry.getKey());
                assertEquals(entry.getValue(),saved.path("sourceRevision").asText());
            }
            assertEquals(packageState,revisionStoreState(pkg));
            assertEquals(configState,revisionStoreState(configRoot));
        }
        assertNoReadOnlySideEffects(data,history);
    }

    private String validateConfig(ApiServlet api,Map<String,String> history) throws Exception {
        byte[] body=ServerRuntime.JSON.writeValueAsBytes(Map.of("command","validate","targetKind","config"));
        Captured response=invokeAs(api,"POST","/validations",Map.of(),body,"alice");
        assertEquals(202,response.status,response.bodyText());
        String id=ServerRuntime.JSON.readTree(response.body()).path("validationId").asText();
        assertTrue(id.matches("V[0-9A-F]{32}"));
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
        JsonNode record=validationRecord(api,id);
        while(List.of("QUEUED","RUNNING").contains(record.path("status").asText()) && System.nanoTime()<deadline) {
            Thread.sleep(25);
            record=validationRecord(api,id);
        }
        assertEquals("COMPLETED",record.path("status").asText());
        assertEquals("CURRENT",record.path("applicability").asText());
        assertEquals(0,record.path("report").path("exitCode").asInt(-1),record.toString());
        String digest=record.path("sourceRevision").asText();
        assertTrue(digest.matches("[a-f0-9]{64}"));
        assertNull(history.put(id,digest));
        return id;
    }

    private JsonNode validationRecord(ApiServlet api,String id) throws Exception {
        Captured response=invokeAs(api,"GET","/validations/"+id,Map.of(),new byte[0],"alice");
        assertEquals(200,response.status,response.bodyText());
        return ServerRuntime.JSON.readTree(response.body());
    }

    @Test void asynchronousValidationRecordIsDurableOwnerScopedAndCreatesNoJob() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("validation-record-packages"));
        Path packageRoot=createPackage(packages.resolve("payments"));
        Path runtimeConfig=sharedRuntimeConfig();
        Path sharedHelper=Files.createDirectories(runtimeConfig.getParent().resolve("dbhelpers/sit")).resolve("orders.yaml");
        Files.writeString(sharedHelper,sharedDbHelper("initial helper"));
        Files.writeString(runtimeConfig,"schemaVersion: att-config/v2.15\nenvironment: SIT\n"
                +"environments:\n  SIT:\n    dbhelpers: [config/dbhelpers/sit/orders.yaml]\ntimeoutMs: 10000\n"
                +"testcase: {root: testcase}\ntemplates: {root: templates}\n");
        Path libs=workerLibraries("validation-record-libs");
        try(ServerRuntime runtime=runtime(packages,runtimeConfig,"validation-record-data",DEFAULT_INSPECTION_TIMEOUT_MS,null,libs,
                true,1,ref->System.getenv("ATT_SECRET_"+ref),true)) {
            ApiServlet servlet=servlet(runtime);
            byte[] body="{\"command\":\"validate\",\"targetKind\":\"config\"}".getBytes(StandardCharsets.UTF_8);
            Captured accepted=invokeAs(servlet,"POST","/validations",Map.of(),body,"alice");
            JsonNode queued=ServerRuntime.JSON.readTree(accepted.body());
            assertEquals(202,accepted.status,new String(accepted.body(),StandardCharsets.UTF_8));
            assertTrue(queued.path("validationId").asText().matches("V[0-9A-F]{32}"));
            String id=queued.path("validationId").asText();
            assertEquals("QUEUED",queued.path("status").asText());
            assertFalse(queued.has("environment"),"Shared Config context is canonical with a null Environment");
            assertTrue(accepted.headers.get("Location").endsWith("/api/v1/validations/"+id));

            Captured otherOwner=invokeAs(servlet,"GET","/validations/"+id,Map.of(),new byte[0],"bob");
            assertEquals(404,otherOwner.status,"Record identifiers must not disclose another owner's validation");
            Captured list=invokeAs(servlet,"GET","/validations",Map.of("limit","10"),new byte[0],"alice");
            JsonNode listed=ServerRuntime.JSON.readTree(list.body());
            assertEquals(200,list.status,new String(list.body(),StandardCharsets.UTF_8));
            assertEquals(id,listed.path("items").path(0).path("validationId").asText());
            assertFalse(listed.path("items").path(0).has("report"),"List rows must not duplicate durable reports");

            Captured result=null;long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
            while(System.nanoTime()<deadline) {
                result=invokeAs(servlet,"GET","/validations/"+id,Map.of(),new byte[0],"alice");
                JsonNode record=ServerRuntime.JSON.readTree(result.body());
                if(!List.of("QUEUED","RUNNING").contains(record.path("status").asText()))break;
                Thread.sleep(25);
            }
            assertNotNull(result);
            JsonNode completed=ServerRuntime.JSON.readTree(result.body());
            assertEquals(200,result.status,new String(result.body(),StandardCharsets.UTF_8));
            assertEquals("COMPLETED",completed.path("status").asText());
            assertEquals("att-validation/v1",completed.path("report").path("schemaVersion").asText());
            assertFalse(completed.has("environment"),"The report may describe Runtime default SIT without changing the Shared Config context key");
            assertEquals("SIT",completed.path("report").path("context").path("environment").asText());
            assertTrue(completed.path("sourceRevision").asText().matches("[a-f0-9]{64}"));
            assertEquals("CURRENT",completed.path("applicability").asText());
            assertEquals(0,runtime.jobsFor("alice",null).size(),"Read-only validation must not create a Job");

            Captured matching=invokeAs(servlet,"GET","/validations",Map.of("scope","config","matchContext","true","limit","1"),new byte[0],"alice");
            assertEquals(id,ServerRuntime.JSON.readTree(matching.body()).path("items").path(0).path("validationId").asText());
            Captured summary=invokeAs(servlet,"GET","/validations/summary",Map.of(),new byte[0],"alice");
            JsonNode summaryRecord=ServerRuntime.JSON.readTree(summary.body()).path("record");
            assertEquals(id,summaryRecord.path("validationId").asText());
            assertFalse(summaryRecord.has("report"));

            Semaphore validationAdmission=semaphore(runtime,"validationAdmissionSlots");
            long admissionDeadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while(validationAdmission.availablePermits()==0&&System.nanoTime()<admissionDeadline)Thread.sleep(5);
            assertTrue(validationAdmission.availablePermits()>0,"The next submission must have a free validation admission slot");

            Files.writeString(runtimeConfig,Files.readString(runtimeConfig)+"\n# changed after validation\n");
            Captured mirrorEdit=invokeAs(servlet,"GET","/validations/"+id,Map.of(),new byte[0],"alice");
            assertEquals("STALE",ServerRuntime.JSON.readTree(mirrorEdit.body()).path("applicability").asText(),
                    "A live Global Config edit after validation changes its source applicability");

            Files.writeString(sharedHelper,sharedDbHelper("edited external child helper"));
            Captured sharedHelperStale=invokeAs(servlet,"GET","/validations/"+id,Map.of(),new byte[0],"alice");
            assertEquals("STALE",ServerRuntime.JSON.readTree(sharedHelperStale.body()).path("applicability").asText(),
                    "A live Global Config helper edit after validation changes its source applicability");

            long packageAdmissionDeadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while(validationAdmission.availablePermits()==0&&System.nanoTime()<packageAdmissionDeadline)Thread.sleep(5);
            byte[] packageBody="{\"command\":\"validate\",\"targetKind\":\"config\",\"packageId\":\"payments\"}"
                    .getBytes(StandardCharsets.UTF_8);
            Captured packageAccepted=invokeAs(servlet,"POST","/validations",Map.of(),packageBody,"alice");
            assertEquals(202,packageAccepted.status,new String(packageAccepted.body(),StandardCharsets.UTF_8));
            String packageValidationId=ServerRuntime.JSON.readTree(packageAccepted.body()).path("validationId").asText();
            Captured packageResult=null;long packageDeadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
            while(System.nanoTime()<packageDeadline) {
                packageResult=invokeAs(servlet,"GET","/validations/"+packageValidationId,Map.of(),new byte[0],"alice");
                JsonNode record=ServerRuntime.JSON.readTree(packageResult.body());
                if(!List.of("QUEUED","RUNNING").contains(record.path("status").asText()))break;
                Thread.sleep(25);
            }
            assertNotNull(packageResult);
            JsonNode packageCompleted=ServerRuntime.JSON.readTree(packageResult.body());
            assertEquals("COMPLETED",packageCompleted.path("status").asText());
            assertEquals("CURRENT",packageCompleted.path("applicability").asText());
            Files.writeString(sharedHelper,sharedDbHelper("edited again for Package validation"));
            Captured packageHelperStale=invokeAs(servlet,"GET","/validations/"+packageValidationId,Map.of(),new byte[0],"alice");
            assertEquals("STALE",ServerRuntime.JSON.readTree(packageHelperStale.body()).path("applicability").asText(),
                    "A live helper edit after Package validation changes its source applicability");

            String retainedPackageRevisionState=revisionStoreState(packageRoot);
            Files.writeString(packageRoot.resolve("package.yaml"),Files.readString(packageRoot.resolve("package.yaml"))
                    +"# edited after live validation\n");
            Captured packageSourceStale=invokeAs(servlet,"GET","/validations/"+packageValidationId,Map.of(),new byte[0],"alice");
            assertEquals("STALE",ServerRuntime.JSON.readTree(packageSourceStale.body()).path("applicability").asText(),
                    "A live Package manifest edit after validation changes its source applicability");
            assertEquals(retainedPackageRevisionState,revisionStoreState(packageRoot),
                    "Reading validation applicability after a live Package edit must not import the Package into a new revision");

            // Restore the configured mirror to the accepted bytes before staging an explicit,
            // independently reviewed Config revision. Earlier edits were visible to live validation
            // and did not import or move the retained source revision pointer.
            Path activeRoot=runtime.executionCentralSourceRoot();
            Path activeConfig=activeRoot.resolve("config/config.yaml");
            Files.writeString(runtimeConfig,Files.readString(activeConfig));
            Files.writeString(sharedHelper,Files.readString(activeRoot.resolve("config/dbhelpers/sit/orders.yaml")));
            Map<String,String> revisions=runtime.changeSetPublisher.currentRevisions(
                    ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,ChangeSetPublisher.CENTRAL_SCOPE_ID,"alice",true);
            String candidate=Files.readString(activeConfig)+"\n# published validation source revision\n";
            Map<String,Object> draft=runtime.changeSetPublisher.stage(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,
                    ChangeSetPublisher.CENTRAL_SCOPE_ID,"alice",true,revisions.get("baseSourceRevision"),null,
                    List.of(ChangeSetPublisher.OperationInput.replace("config/config.yaml",candidate.getBytes(StandardCharsets.UTF_8))));
            String changeSetId=String.valueOf(draft.get("changeSetId"));
            try {
                runtime.changeSetPublisher.validate(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,
                        ChangeSetPublisher.CENTRAL_SCOPE_ID,"alice",true,changeSetId);
            } catch(ChangeSetPublisher.ValidationRejected rejected) {
                throw new AssertionError("validation-source revision candidate rejected with "+rejected.code,rejected);
            }
            runtime.changeSetPublisher.review(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,
                    ChangeSetPublisher.CENTRAL_SCOPE_ID,"alice",true,changeSetId);
            var impact=runtime.changeSetPublisher.impactReport(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,
                    ChangeSetPublisher.CENTRAL_SCOPE_ID,"alice",true,changeSetId,null);
            assertNotEquals(att.server.api.source.SourceManagementContracts.ImpactDecision.BLOCKED,impact.decision,
                    "Impact provider="+impact.providerState+" code="+impact.unavailableCode+" coverage="+impact.coverage);
            String freshness=ConfigImpactAnalyzer.freshnessFingerprint(impact.freshness);
            att.server.api.source.SourceManagementContracts.ImpactAcknowledgement acknowledgement=
                    new att.server.api.source.SourceManagementContracts.ImpactAcknowledgement(freshness,"alice",
                            ConfigImpactAnalyzer.acknowledgementDigest(freshness,"alice"));
            Map<String,Object> publication=runtime.publishConfigurationChangeSet("alice",changeSetId,
                    "validation-source-revision-test",acknowledgement);
            assertEquals(Boolean.TRUE,publication.get("published"));

            Captured sharedConfigStale=invokeAs(servlet,"GET","/validations/"+id,Map.of(),new byte[0],"alice");
            assertEquals("STALE",ServerRuntime.JSON.readTree(sharedConfigStale.body()).path("applicability").asText(),
                    "Publishing a new active central Config revision stales the prior Shared Config validation");
            Captured packageConfigStale=invokeAs(servlet,"GET","/validations/"+packageValidationId,Map.of(),new byte[0],"alice");
            assertEquals("STALE",ServerRuntime.JSON.readTree(packageConfigStale.body()).path("applicability").asText(),
                    "Publishing a new active central Config revision stales Package validation too");

            ReentrantLock workerLock=inspectionWorkerLock(runtime);workerLock.lock();
            java.util.concurrent.CountDownLatch blockerStarted=new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.CountDownLatch releaseBlocker=new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.ThreadPoolExecutor executor=validationExecutor(runtime);
            executor.execute(()->{blockerStarted.countDown();try{releaseBlocker.await();}catch(InterruptedException interrupted){Thread.currentThread().interrupt();}});
            assertTrue(blockerStarted.await(5,java.util.concurrent.TimeUnit.SECONDS));
            String secondId;
            try {
                Captured secondAccepted=invokeAs(servlet,"POST","/validations",Map.of(),body,"alice");
                secondId=ServerRuntime.JSON.readTree(secondAccepted.body()).path("validationId").asText();
                assertEquals(202,secondAccepted.status);
                JsonNode queuedAgain=ServerRuntime.JSON.readTree(secondAccepted.body());
                assertEquals("QUEUED",queuedAgain.path("status").asText());
                assertFalse(queuedAgain.has("environment"));
                Captured queuedLookup=invokeAs(servlet,"GET","/validations",Map.of("scope","config","matchContext","true","limit","1"),new byte[0],"alice");
                assertEquals(secondId,ServerRuntime.JSON.readTree(queuedLookup.body()).path("items").path(0).path("validationId").asText(),
                        "A Shared Config lookup recovers the queued record without another submission");
                releaseBlocker.countDown();
                boolean sawRunning=false;long runningDeadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while(System.nanoTime()<runningDeadline) {
                    JsonNode current=ServerRuntime.JSON.readTree(invokeAs(servlet,"GET","/validations/"+secondId,Map.of(),new byte[0],"alice").body());
                    if("RUNNING".equals(current.path("status").asText())){sawRunning=true;break;}
                    Thread.sleep(10);
                }
                assertTrue(sawRunning,"Validation should enter RUNNING while waiting for the held inspection Worker");
                Captured runningLookup=invokeAs(servlet,"GET","/validations",Map.of("scope","config","matchContext","true","limit","1"),new byte[0],"alice");
                assertEquals(secondId,ServerRuntime.JSON.readTree(runningLookup.body()).path("items").path(0).path("validationId").asText(),
                        "A Shared Config lookup recovers the running record without another submission");
            } finally {releaseBlocker.countDown();workerLock.unlock();}
            Captured secondResult=null;long secondDeadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
            while(System.nanoTime()<secondDeadline) {
                secondResult=invokeAs(servlet,"GET","/validations/"+secondId,Map.of(),new byte[0],"alice");
                if(!List.of("QUEUED","RUNNING").contains(ServerRuntime.JSON.readTree(secondResult.body()).path("status").asText()))break;
                Thread.sleep(25);
            }
            assertNotNull(secondResult);
            assertEquals("COMPLETED",ServerRuntime.JSON.readTree(secondResult.body()).path("status").asText());
            Captured completedLookup=invokeAs(servlet,"GET","/validations",Map.of("scope","config","matchContext","true","limit","1"),new byte[0],"alice");
            assertEquals(secondId,ServerRuntime.JSON.readTree(completedLookup.body()).path("items").path(0).path("validationId").asText(),
                    "The Shared Config lookup also recovers the completed record");
            stopInspectionProcesses(runtime);
        }
    }

    @Test void queuedPlanFreezesTheResolvedEnvironmentAcrossConfigurationChanges() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("validation-environment-packages"));
        createPackage(packages.resolve("payments"));
        Path runtimeConfig=sharedRuntimeConfig();
        Files.writeString(runtimeConfig,"schemaVersion: att-config/v2.13\nenvironment: SIT\n"
                +"environments:\n  SIT: {}\n  UAT: {}\ntimeoutMs: 10000\n"
                +"testcase: {root: testcase}\ntemplates: {root: templates}\n");
        Path libs=workerLibraries("validation-environment-libs");
        try(ServerRuntime runtime=runtime(packages,runtimeConfig,"validation-environment-data",DEFAULT_INSPECTION_TIMEOUT_MS,null,libs,true,1)) {
            ApiServlet servlet=servlet(runtime);
            java.util.concurrent.CountDownLatch blockerStarted=new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.CountDownLatch releaseBlocker=new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.ThreadPoolExecutor executor=validationExecutor(runtime);
            String validationId;
            executor.execute(()->{blockerStarted.countDown();try{releaseBlocker.await();}catch(InterruptedException interrupted){Thread.currentThread().interrupt();}});
            assertTrue(blockerStarted.await(5,java.util.concurrent.TimeUnit.SECONDS));
            try {
                byte[] body="{\"command\":\"validate\",\"targetKind\":\"config\",\"packageId\":\"payments\"}"
                        .getBytes(StandardCharsets.UTF_8);
                Captured accepted=invokeAs(servlet,"POST","/validations",Map.of(),body,"alice");
                JsonNode queued=ServerRuntime.JSON.readTree(accepted.body());validationId=queued.path("validationId").asText();
                assertEquals(202,accepted.status,new String(accepted.body(),StandardCharsets.UTF_8));
                assertEquals("QUEUED",queued.path("status").asText());
                assertEquals("SIT",queued.path("environment").asText(),"The durable record must capture the submitted effective Environment");

                Files.writeString(runtimeConfig,Files.readString(runtimeConfig).replace("environment: SIT","environment: UAT"));
                JsonNode stillQueued=ServerRuntime.JSON.readTree(invokeAs(servlet,"GET","/validations/"+validationId,Map.of(),new byte[0],"alice").body());
                assertEquals("QUEUED",stillQueued.path("status").asText());
                assertEquals("SIT",stillQueued.path("environment").asText());
            } finally {releaseBlocker.countDown();}

            JsonNode completed=null;long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
            while(System.nanoTime()<deadline) {
                Captured result=invokeAs(servlet,"GET","/validations/"+validationId,Map.of(),new byte[0],"alice");
                completed=ServerRuntime.JSON.readTree(result.body());
                if(!List.of("QUEUED","RUNNING").contains(completed.path("status").asText()))break;
                Thread.sleep(25);
            }
            assertNotNull(completed);
            assertEquals("COMPLETED",completed.path("status").asText());
            assertEquals("SIT",completed.path("environment").asText());
            assertEquals("SIT",completed.path("report").path("context").path("environment").asText());
            stopInspectionProcesses(runtime);
        }
    }

    @Test void inspectionEndpointRejectsDeterministicWorkbookCountLimit() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("packages"));
        Path counted=createPackage(packages.resolve("counted"));
        Path cases=Files.createDirectories(counted.resolve("testcase"));
        for(int index=0;index<=500;index++)Files.createFile(cases.resolve(String.format("case-%03d.xlsx",index)));
        Path runtimeConfig=sharedRuntimeConfig();
        Path libs=workerLibraries("inspection-libs");
        try(ServerRuntime runtime=runtime(packages,runtimeConfig,"inspection-data",DEFAULT_INSPECTION_TIMEOUT_MS,null,libs)) {
            ApiServlet servlet=servlet(runtime);
            Captured scan=invoke(servlet,"GET","/packages/counted/resources",Collections.singletonMap("type","case"),new byte[0]);
            JsonNode rejected=ServerRuntime.JSON.readTree(scan.body());
            JsonNode diagnostic=rejected.path("diagnostics").path(0);
            assertEquals(413,scan.status);
            assertEquals("ATT-RESOURCE-LIMIT",diagnostic.path("code").asText());
            assertEquals("resourceInspector.maxWorkbooks",diagnostic.path("limitName").asText(),new String(scan.body(),StandardCharsets.UTF_8));
            assertEquals(500,diagnostic.path("configuredLimit").asInt());
            assertEquals(501,diagnostic.path("observed").asInt());
            assertEquals("SUBMISSION_REJECTED",diagnostic.path("outcome").asText());
            assertFalse(new String(scan.body(),StandardCharsets.UTF_8).contains(packages.toString()));
            stopInspectionProcesses(runtime);
        }
    }

    @Test void inspectionEndpointReturnsPartialSuiteForOversizedWorkbook() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("partial-packages"));
        Path oversized=createPackage(packages.resolve("oversized"));
        Path oversizedCases=Files.createDirectories(oversized.resolve("testcase"));
        try(java.io.RandomAccessFile file=new java.io.RandomAccessFile(oversizedCases.resolve("large.xlsx").toFile(),"rw")) {
            file.setLength(32L*1024L*1024L+1L);
        }
        Path runtimeConfig=sharedRuntimeConfig();
        Path libs=workerLibraries("partial-libs");
        try(ServerRuntime runtime=runtime(packages,runtimeConfig,"partial-data",DEFAULT_INSPECTION_TIMEOUT_MS,null,libs)) {
            ApiServlet servlet=servlet(runtime);
            Captured partial=invoke(servlet,"GET","/packages/oversized/resources",Collections.singletonMap("type","case"),new byte[0]);
            JsonNode response=ServerRuntime.JSON.readTree(partial.body());
            assertEquals(200,partial.status);
            assertEquals("invalid",response.path("items").path(0).path("state").asText());
            JsonNode suiteDiagnostic=response.path("items").path(0).path("diagnostics").path(0);
            assertEquals("ATT-RESOURCE-CASE-INVALID",suiteDiagnostic.path("code").asText());
            assertEquals("resourceInspector.maxWorkbookBytes",suiteDiagnostic.path("limitName").asText(),new String(partial.body(),StandardCharsets.UTF_8));
            assertEquals(32L*1024L*1024L,suiteDiagnostic.path("configuredLimit").asLong());
            assertEquals("DATA_TRUNCATED",suiteDiagnostic.path("outcome").asText());
            stopInspectionProcesses(runtime);
        }
    }

    @Test void inspectionEndpointRejectsWhenQueueIsSaturated() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("saturated-packages"));
        createPackage(packages.resolve("oversized"));
        Path runtimeConfig=sharedRuntimeConfig();
        Path libs=workerLibraries("saturated-libs");
        try(ServerRuntime runtime=runtime(packages,runtimeConfig,"saturated-data",DEFAULT_INSPECTION_TIMEOUT_MS,null,libs)) {
            ApiServlet servlet=servlet(runtime);
            Semaphore inspectionSlots=semaphore(runtime,"inspectionTaskSlots");
            inspectionSlots.acquire();
            try {
                Captured saturated=invoke(servlet,"GET","/packages/oversized/resources",Collections.singletonMap("type","case"),new byte[0]);
                JsonNode capacity=ServerRuntime.JSON.readTree(saturated.body()).path("diagnostics").path(0);
                assertEquals(503,saturated.status);
                assertEquals("ATT-SERVER-INSPECTION-CAPACITY",capacity.path("code").asText());
                assertEquals("SUBMISSION_REJECTED",capacity.path("outcome").asText());
                assertEquals("server.inspection.capacity",capacity.path("limitName").asText());
            } finally {inspectionSlots.release();}
            stopInspectionProcesses(runtime);
        }
    }

    @Test void requestAndWorkerAdmissionFailuresUseTheActualServletRoutes() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("admission-packages"));
        createPackage(packages.resolve("p"));
        Path runtimeConfig=sharedRuntimeConfig();
        Path libs=workerLibraries("admission-libs");
        try(ServerRuntime runtime=runtime(packages,runtimeConfig,"admission-data",DEFAULT_INSPECTION_TIMEOUT_MS,null,libs)) {
            ApiServlet servlet=servlet(runtime);
            byte[] oversizedBody=new byte[1025];
            Captured tooLarge=invoke(servlet,"POST","/jobs/run",Collections.emptyMap(),oversizedBody);
            JsonNode requestLimit=ServerRuntime.JSON.readTree(tooLarge.body()).path("diagnostics").path(0);
            assertEquals(413,tooLarge.status);
            assertEquals("ATT-SERVER-REQUEST-TOO-LARGE",requestLimit.path("code").asText());
            assertEquals("SUBMISSION_REJECTED",requestLimit.path("outcome").asText());
            assertEquals("server.maxRequestBytes",requestLimit.path("limitName").asText());

            Semaphore admission=semaphore(runtime,"admissionSlots");
            admission.acquire();
            try {
                Captured full=invoke(servlet,"POST","/jobs/run",Collections.emptyMap(),"{\"packageId\":\"p\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                JsonNode queue=ServerRuntime.JSON.readTree(full.body()).path("diagnostics").path(0);
                assertEquals(429,full.status);
                assertEquals("ATT-SERVER-CAPACITY-EXCEEDED",queue.path("code").asText());
                assertEquals("SUBMISSION_REJECTED",queue.path("outcome").asText());
                assertEquals("server.admission.queue",queue.path("limitName").asText());
            } finally {admission.release();}

            Semaphore inspections=semaphore(runtime,"inspectionTaskSlots");
            inspections.acquire();
            try {
                Captured full=invoke(servlet,"GET","/packages/p/resources",Collections.singletonMap("type","template"),new byte[0]);
                JsonNode queue=ServerRuntime.JSON.readTree(full.body()).path("diagnostics").path(0);
                assertEquals(503,full.status);
                assertEquals("ATT-SERVER-INSPECTION-CAPACITY",queue.path("code").asText());
                assertEquals("SUBMISSION_REJECTED",queue.path("outcome").asText());
            } finally {inspections.release();}
        }
    }

    @Test void sutMetricsRoutesEnforceAdminWritesBoundBodiesAndFilterSourcesForReaders() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("sut-metrics-route-packages"));
        createPackage(packages.resolve("p"));
        Path runtimeConfig=sharedRuntimeConfig();
        List<Map<String,Object>> dataSources=List.of(
                Map.of("schemaVersion","att-sut-metrics-source/v1","id","prom","name","Local Prometheus",
                        "url","http://127.0.0.1:9090","auth",Map.of("mode","BEARER","secretRef","PROM_TOKEN"),
                        "readers",List.of("alice"),"readRoles",List.of(),"allowedTenants",List.of("tenant-a"),"defaultTenant","tenant-a"),
                Map.of("schemaVersion","att-sut-metrics-source/v1","id","role-prom","name","Role-readable Prometheus",
                        "url","http://127.0.0.1:9091","auth",Map.of("mode","NONE"),"readers",List.of(),
                        "readRoles",List.of("USER"),"allowedTenants",List.of()));
        List<Map<String,Object>> metricSources=List.of(
                Map.of("schemaVersion","att-sut-metrics-metric-source/v1","id","private-prom-metrics","name","Private Prometheus metrics",
                        "connection",Map.of("kind","DATA_SOURCE","id","prom"),
                        "fetch",Map.of("id","prom-fetch","mode","prometheus-range","query","up{instance=\"sentinel_prometheus_query\"}",
                                "parameters",Map.of("region","sentinel_prometheus_parameter"),"sampling","range","step","15s"),
                        "mapping",Map.of("labels",Map.of("retain",List.of("instance")),
                                "outputs",List.of(Map.of("id","prom-up","title","Prometheus up","unit","count","kind","gauge","metricName","up"))),
                        "limits",Map.of("maxRows",64,"maxSeries",16,"maxSamples",1000,"maxArtifactBytes",1048576)),
                Map.of("schemaVersion","att-sut-metrics-metric-source/v1","id","private-db-metrics","name","Private DB metrics",
                        "connection",Map.of("kind","DBHELPER","id","orders"),
                        "fetch",Map.of("id","db-fetch","mode","dbhelper-query",
                                "call","#{db.orders.query(sql='select sentinel_dbhelper_sql from private_table')}",
                                "parameters",Map.of("tenant","sentinel_dbhelper_parameter"),"sampling","afterDrain"),
                        "mapping",Map.of("labels",Map.of("instance","sentinel_dbhelper_column"),
                                "outputs",List.of(Map.of("id","db-count","title","DB count","unit","count","kind","gauge","column","COUNT_VALUE"))),
                        "limits",Map.of("maxRows",64,"maxSeries",16,"maxSamples",1000,"maxArtifactBytes",1048576)),
                Map.of("schemaVersion","att-sut-metrics-metric-source/v1","id","private-tool-metrics","name","Private tool metrics",
                        "connection",Map.of("kind","PACKAGE_TOOL","id","private-tool"),
                        "fetch",Map.of("id","tool-fetch","mode","package-tool",
                                "call","#{tools.private.read(path='sentinel_package_tool_call')}",
                                "parameters",Map.of("scope","sentinel_package_tool_parameter"),"sampling","afterDrain"),
                        "mapping",Map.of("labels",Map.of("instance","sentinel_package_tool_column"),
                                "outputs",List.of(Map.of("id","tool-count","title","Tool count","unit","count","kind","gauge","column","COUNT_VALUE"))),
                        "limits",Map.of("maxRows",64,"maxSeries",16,"maxSamples",1000,"maxArtifactBytes",1048576)));
        Map<String,Object> groupedProfile=Map.of("schemaVersion","att-sut-metrics-profile/v2","id","grouped",
                "name","Grouped profile","metricSourceIds",List.of("private-prom-metrics"),
                "groupIds",List.of("private-prom-group"),
                "allowedBindings",Map.of("environments",List.of(),"targets",List.of(Map.of("type","target","id","sut-1")),
                        "tenants",List.of(),"parameters",Map.of()),
                "budgets",Map.of("maxFetches",4,"maxObservations",512,"maxArtifactBytes",1048576));
        List<Map<String,Object>> profiles=List.of(Map.of("schemaVersion","att-sut-metrics-profile/v1","id","base","name","Base profile",
                "kind","base","category","app","metrics",List.of(Map.of("id","requests","title","Requests","unit","count",
                        "kind","gauge","query","up"))),groupedProfile);
        List<Map<String,Object>> groups=List.of(Map.of("schemaVersion","att-sut-metrics-group/v1","id","private-prom-group",
                "title","Private Prometheus group","order",1,"match",Map.of("metricIds",List.of("prom-up"),
                        "sourceIds",List.of("prom"),"labels",Map.of("tenant","sentinel_private_tenant")),
                "groupBy",List.of("instance"),"display","table"));
        writeSutMetricsConfig(runtimeConfig,dataSources,metricSources,groups,profiles,true);
        try(ServerRuntime runtime=runtime(packages,runtimeConfig,"sut-metrics-route-data",DEFAULT_INSPECTION_TIMEOUT_MS,
                null,workerLibraries("sut-metrics-route-libs"),true,ref->"PROM_TOKEN".equals(ref)?"api-test-token":null)) {
            ApiServlet servlet=servlet(runtime);
            String userRole=runtime.config.authorization.userRole;
            String adminRole=runtime.config.authorization.adminRole;
            byte[] source=ServerRuntime.JSON.writeValueAsBytes(Map.of("schemaVersion","att-sut-metrics-source/v1","id","prom",
                    "name","Local Prometheus","url","http://127.0.0.1:9090","auth",Map.of("mode","BEARER","secretRef","PROM_TOKEN"),
                    "readers",List.of("alice"),"readRoles",List.of(),"allowedTenants",List.of("tenant-a"),"defaultTenant","tenant-a"));

            Captured anonymousRead=invokeAs(servlet,"GET","/sut-metrics/sources",Collections.emptyMap(),new byte[0],null,Set.of());
            assertEquals(401,anonymousRead.status);
            assertEquals("private, no-store",anonymousRead.headers.get("Cache-Control"));
            Captured readerWrite=invokeAs(servlet,"POST","/admin/sut-metrics/sources",Collections.emptyMap(),source,"alice",Set.of(userRole));
            assertEquals(403,readerWrite.status);
            assertEquals("private, no-store",readerWrite.headers.get("Cache-Control"));

            byte[] oversized=new byte[1025];
            Captured oversizedPreview=invokeAs(servlet,"POST","/admin/sut-metrics/profiles/preview",Collections.emptyMap(),oversized,"admin",Set.of(adminRole));
            JsonNode diagnostic=ServerRuntime.JSON.readTree(oversizedPreview.body()).path("diagnostics").path(0);
            assertEquals(413,oversizedPreview.status);
            assertEquals("ATT-SERVER-REQUEST-TOO-LARGE",diagnostic.path("code").asText());
            assertEquals("server.maxRequestBytes",diagnostic.path("limitName").asText());
            assertEquals("private, no-store",oversizedPreview.headers.get("Cache-Control"));

            for(String collection:List.of("sources","profiles","metric-sources","groups")) {
                String route="/admin/sut-metrics/"+collection;
                Captured write=invokeAs(servlet,"POST",route,Collections.emptyMap(),null,"admin",Set.of(adminRole));
                assertEquals(410,write.status,write.bodyText());
                assertEquals("ATT-SOURCE-AUTHORING-RETIRED",ServerRuntime.JSON.readTree(write.body()).path("error").path("code").asText());
                Captured delete=invokeAs(servlet,"DELETE",route+"/fixture",Collections.emptyMap(),null,"admin",Set.of(adminRole));
                assertEquals(410,delete.status,delete.bodyText());
            }
            Captured readerList=invokeAs(servlet,"GET","/sut-metrics/sources",Collections.emptyMap(),new byte[0],"alice",Set.of(userRole));
            JsonNode readerItem=ServerRuntime.JSON.readTree(readerList.body()).path("items").path(0);
            assertEquals(200,readerList.status);
            assertEquals("private, no-store",readerList.headers.get("Cache-Control"));
            assertEquals("Local Prometheus",readerItem.path("name").asText());
            assertTrue(readerItem.path("authConfigured").asBoolean());
            assertFalse(readerItem.has("url"),readerItem.toString());
            assertFalse(readerList.bodyText().contains("PROM_TOKEN"),readerList.bodyText());

            String globalConfigRevisionState=revisionStoreState(ServerConfig.runtimeConfigRoot(runtimeConfig));
            Files.writeString(runtimeConfig,Files.readString(runtimeConfig).replace(
                    "\"name\":\"Local Prometheus\"","\"name\":\"External Prometheus edit\""));
            Captured externallyEditedList=invokeAs(servlet,"GET","/sut-metrics/sources",Collections.emptyMap(),
                    new byte[0],"alice",Set.of(userRole));
            JsonNode externallyEdited=ServerRuntime.JSON.readTree(externallyEditedList.body());
            assertEquals(200,externallyEditedList.status,externallyEditedList.bodyText());
            assertEquals("External Prometheus edit",externallyEdited.path("items").path(0).path("name").asText(),
                    externallyEdited.toString());
            assertEquals("LIVE",externallyEdited.path("configuration").path("state").asText(),externallyEdited.toString());
            assertEquals(globalConfigRevisionState,revisionStoreState(ServerConfig.runtimeConfigRoot(runtimeConfig)),
                    "SUT Metrics source reads must not move Central Config revision pointers");

            Captured otherReader=invokeAs(servlet,"GET","/sut-metrics/sources",Collections.emptyMap(),new byte[0],"bob",Set.of(userRole));
            JsonNode roleItem=ServerRuntime.JSON.readTree(otherReader.body()).path("items").path(0);
            assertEquals(200,otherReader.status);
            assertEquals(1,ServerRuntime.JSON.readTree(otherReader.body()).path("items").size());
            assertEquals("role-prom",roleItem.path("id").asText());
            Captured adminList=invokeAs(servlet,"GET","/sut-metrics/sources",Collections.emptyMap(),new byte[0],"admin",Set.of(adminRole));
            JsonNode adminItem=ServerRuntime.JSON.readTree(adminList.body()).path("items").path(0);
            assertEquals("http://127.0.0.1:9090",adminItem.path("url").asText());
            assertEquals("PROM_TOKEN",adminItem.path("auth").path("secretRef").asText());

            Captured readerMetricSources=invokeAs(servlet,"GET","/sut-metrics/metric-sources",Collections.emptyMap(),
                    new byte[0],"alice",Set.of(userRole));
            assertEquals(200,readerMetricSources.status,readerMetricSources.bodyText());
            assertEquals("private, no-store",readerMetricSources.headers.get("Cache-Control"));
            assertFalse(readerMetricSources.bodyText().contains("sentinel_prometheus_query"));
            assertFalse(readerMetricSources.bodyText().contains("sentinel_prometheus_parameter"));
            assertFalse(readerMetricSources.bodyText().contains("sentinel_dbhelper_sql"));
            assertFalse(readerMetricSources.bodyText().contains("sentinel_dbhelper_parameter"));
            assertFalse(readerMetricSources.bodyText().contains("sentinel_dbhelper_column"));
            assertFalse(readerMetricSources.bodyText().contains("sentinel_package_tool_call"));
            assertFalse(readerMetricSources.bodyText().contains("sentinel_package_tool_parameter"));
            assertFalse(readerMetricSources.bodyText().contains("sentinel_package_tool_column"));
            assertFalse(readerMetricSources.bodyText().contains("a".repeat(64)));
            JsonNode safeMetricSource=ServerRuntime.JSON.readTree(readerMetricSources.body()).path("items").path(0);
            assertFalse(safeMetricSource.has("fetch"),safeMetricSource.toString());
            assertEquals("DBHELPER",safeMetricSource.path("connection").path("kind").asText());
            assertEquals("db-count",safeMetricSource.path("mapping").path("outputs").path(0).path("id").asText());

            Captured readerGroups=invokeAs(servlet,"GET","/sut-metrics/groups",Collections.emptyMap(),
                    new byte[0],"bob",Set.of(userRole));
            assertEquals(200,readerGroups.status,readerGroups.bodyText());
            JsonNode safeGroup=ServerRuntime.JSON.readTree(readerGroups.body()).path("items").path(0);
            assertEquals("private-prom-group",safeGroup.path("id").asText());
            assertFalse(safeGroup.has("match"),safeGroup.toString());
            assertFalse(readerGroups.bodyText().contains("sentinel_private_tenant"),readerGroups.bodyText());
            assertFalse(readerGroups.bodyText().contains("prom-up"),readerGroups.bodyText());
            assertFalse(readerGroups.bodyText().contains("sourceIds"),readerGroups.bodyText());

            Captured adminGroups=invokeAs(servlet,"GET","/sut-metrics/groups",Collections.emptyMap(),
                    new byte[0],"admin",Set.of(adminRole));
            assertEquals(200,adminGroups.status,adminGroups.bodyText());
            assertTrue(adminGroups.bodyText().contains("sentinel_private_tenant"),adminGroups.bodyText());
            assertTrue(adminGroups.bodyText().contains("prom-up"),adminGroups.bodyText());

            Captured adminMetricSources=invokeAs(servlet,"GET","/sut-metrics/metric-sources",Collections.emptyMap(),
                    new byte[0],"admin",Set.of(adminRole));
            assertEquals(200,adminMetricSources.status,adminMetricSources.bodyText());
            assertTrue(adminMetricSources.bodyText().contains("sentinel_prometheus_query"));
            assertTrue(adminMetricSources.bodyText().contains("sentinel_dbhelper_sql"));
            assertTrue(adminMetricSources.bodyText().contains("sentinel_package_tool_call"));

            String groupedJobId="J0000000000000812";
            Map<String,Object> groupedScenario=Map.of("schemaVersion","att-load-observability/v1",
                    "collections",List.of(Map.of("id","grouped-binding","profile","grouped","targetIds",List.of("sut-1"))),
                    "collection",Map.of("mode","post-run","before","1m","after","1m","step","15s"),
                    "livePreview",Map.of("enabled",false));
            Map<String,Object> groupedSnapshot=runtime.sutMetrics.resolveScenario(groupedScenario,"alice",false);
            seedLoadJob(runtime,groupedJobId,"alice",groupedSnapshot);
            Captured groupedJobResponse=invokeAs(servlet,"GET","/jobs/"+groupedJobId+"/sut-metrics",Collections.emptyMap(),
                    new byte[0],"alice",Set.of(userRole));
            assertEquals(200,groupedJobResponse.status,groupedJobResponse.bodyText());
            JsonNode apiGroup=ServerRuntime.JSON.readTree(groupedJobResponse.body()).path("groups").path(0);
            assertEquals("private-prom-group",apiGroup.path("id").asText(),groupedJobResponse.bodyText());
            assertEquals("Private Prometheus group",apiGroup.path("title").asText());
            assertFalse(apiGroup.has("match"),apiGroup.toString());
            assertFalse(groupedJobResponse.bodyText().contains("sentinel_private_tenant"),groupedJobResponse.bodyText());

            Map<String,Object> wrongTenant=Map.of("schemaVersion","att-load-observability/v1","collections",List.of(Map.of("profile","base",
                    "source","prom","tenant","tenant-b","targets",List.of(Map.of("id","sut-1","type","app")))),
                    "collection",Map.of("mode","post-run","step","30s","before","1m","after","1m"));
            byte[] previewBody=ServerRuntime.JSON.writeValueAsBytes(Map.of("observability",wrongTenant));
            Captured tenantDenied=invokeAs(servlet,"POST","/admin/sut-metrics/profiles/preview",Collections.emptyMap(),previewBody,"admin",Set.of(adminRole));
            assertEquals(400,tenantDenied.status,new String(tenantDenied.body(),StandardCharsets.UTF_8));
            assertEquals("private, no-store",tenantDenied.headers.get("Cache-Control"));
            assertTrue(tenantDenied.bodyText().contains("tenant"),tenantDenied.bodyText());
        }
    }

    @Test void adminSutMetricsSourceConnectionRouteStillDispatchesAndRequiresAdmin() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("sut-metrics-connection-packages"));
        createPackage(packages.resolve("p"));
        Path runtimeConfig=sharedRuntimeConfig("sut-metrics-connection-config");
        try(ServerRuntime runtime=runtime(packages,runtimeConfig,"sut-metrics-connection-data",
                DEFAULT_INSPECTION_TIMEOUT_MS,null,workerLibraries("sut-metrics-connection-libs"),true)) {
            ApiServlet servlet=servlet(runtime);
            String route="/admin/sut-metrics/sources/missing/test";
            Captured denied=invokeAs(servlet,"POST",route,Collections.emptyMap(),new byte[0],"alice",
                    Set.of(runtime.config.authorization.userRole));
            assertEquals(403,denied.status,denied.bodyText());

            // A missing fixture ID fails before any connection attempt, while proving the retained
            // administrator connection-test route reaches its handler instead of the retirement boundary.
            Captured tested=invokeAs(servlet,"POST",route,Collections.emptyMap(),new byte[0],"admin",
                    Set.of(runtime.config.authorization.adminRole));
            assertEquals(400,tested.status,tested.bodyText());
            assertEquals("ATT-SERVER-INVALID-REQUEST",
                    ServerRuntime.JSON.readTree(tested.body()).path("error").path("code").asText());
        }
    }

    @Test void sutMetricsReadsUseLiveCatalogAndSurfaceTransactionBackedMigrationHandoff() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("live-sut-catalog-packages"));
        Path packageRoot=createPackage(packages.resolve("p"));
        Path testdata=Files.createDirectories(packageRoot.resolve("testdata")).resolve("accounts.yaml");
        Files.writeString(testdata,"schemaVersion: att-testdata/v1.0\nid: accounts\nrecords: [{accountId: A-1001}]\n");
        String packageManifest="schemaVersion: att-package/v1\ndefaultEnvironment: SIT\ntestdata: {descriptors: [testdata/accounts.yaml]}\n";
        Files.writeString(packageRoot.resolve("package.yaml"),packageManifest);
        try(ApiPrometheusFixture legacyStub=new ApiPrometheusFixture(0,0);
            ApiPrometheusFixture liveStub=new ApiPrometheusFixture(0,0)) {
        String legacyEndpoint=legacyStub.url(),liveEndpoint=liveStub.url();
        Path runtimeConfig=writeSutMetricsConfig(sharedRuntimeConfig("live-sut-catalog-config"),
                    List.of(prometheusSource("prom","Legacy endpoint",legacyEndpoint,List.of("alice"),List.of(),List.of(),null,Map.of(),Map.of()),
                            prometheusSource("legacy-only","Legacy only",legacyEndpoint,List.of("alice"),List.of(),List.of(),null,Map.of(),Map.of())),
                    List.of(),List.of(),List.of(baseProfile("legacy-profile","Legacy profile",List.of(
                            Map.of("id","requests","title","Requests","unit","count","kind","gauge","query","up{instance=\"legacy-a\"}")))),false);
            String packagePolicy="    allowedEnvironments: [SIT, UAT]\n    requireExplicitEnvironments: [UAT]\n";
            try(ServerRuntime runtime=runtime(packages,runtimeConfig,"live-sut-catalog-data",DEFAULT_INSPECTION_TIMEOUT_MS,
                    null,workerLibraries("live-sut-catalog-libs"),true,0,ref->System.getenv("ATT_SECRET_"+ref),false,
                    packagePolicy,List.of("config/config.yaml"))) {
                runtime.auth.createUser("alice","Alice","live source read test password","USER");
                runtime.auth.createUser("admin","Admin","live source admin test password","ADMIN");
                ApiServlet servlet=servlet(runtime);
                Captured deniedConnectionTest=invokeAs(servlet,"POST","/admin/sut-metrics/sources/prom/test",
                        Collections.emptyMap(),new byte[0],"alice",Set.of(runtime.config.authorization.userRole));
                assertEquals(403,deniedConnectionTest.status,deniedConnectionTest.bodyText());
                assertEquals(0,legacyStub.requests.get(),"Denied connection tests must not reach the legacy local stub.");
                assertEquals(0,liveStub.requests.get(),"Authorization must complete before any connection probe.");
                String packageState=revisionStoreState(packageRoot);
                Path centralRoot=ServerConfig.runtimeConfigRoot(runtimeConfig);
                String centralState=revisionStoreState(centralRoot);
                Map<String,Object> legacyScenario=Map.of("schemaVersion","att-load-observability/v1",
                        "collections",List.of(Map.of("profile","legacy-profile","source","prom",
                                "targets",List.of(Map.of("id","sut-1","type","target")))),
                        "collection",Map.of("mode","post-run","before","1m","after","1m","step","30s"),
                        "livePreview",Map.of("enabled",false));
                Map<String,Object> legacySnapshot=runtime.sutMetrics.resolveScenario(legacyScenario,"alice",false);
                String legacyJobId="J0000000000000851";
                seedLoadJob(runtime,legacyJobId,"alice",legacySnapshot);
                WorkerRequest acceptedRequest=new WorkerRequest();
                acceptedRequest.packageRoot=activePackageRevisionRoot(packageRoot).toString();
                Job acceptedJob=new Job(legacyJobId,"load","p","alice",acceptedRequest,
                        new JobEvents(runtime.config.dataDir.resolve("jobs").resolve(legacyJobId).resolve("events.jsonl"),100));
                acceptedJob.status="PASS";acceptedJob.exitCode=0;acceptedJob.finishedAt=Instant.now();
                runtime.jobs.put(legacyJobId,acceptedJob);
                JsonNode acceptedLegacyJobSnapshot=ServerRuntime.JSON.valueToTree(runtime.sutMetrics.snapshotForJob(legacyJobId));
                String acceptedLegacySnapshotId=acceptedLegacyJobSnapshot.path("snapshotId").asText();

                Captured defaultPackageCatalog=invokeAsAdmin(servlet,"admin","GET","/packages/p/sut-metrics/catalog",Collections.emptyMap(),null);
                assertEquals(200,defaultPackageCatalog.status,defaultPackageCatalog.bodyText());
                assertEquals("SIT",ServerRuntime.JSON.readTree(defaultPackageCatalog.body()).path("sourceContext").path("environment").asText());
                Captured defaultEffective=invokeAs(servlet,"GET","/packages/p/configuration/effective",Collections.emptyMap(),
                        new byte[0],"alice",Set.of(runtime.config.authorization.userRole));
                assertEquals(200,defaultEffective.status,defaultEffective.bodyText());
                Captured defaultTestdata=invokeAs(servlet,"GET","/packages/p/configuration/testdata/accounts/records",
                        Map.of("offset","0","limit","1"),new byte[0],"alice",Set.of(runtime.config.authorization.userRole));
                assertEquals(200,defaultTestdata.status,defaultTestdata.bodyText());
                JsonNode defaultRecords=ServerRuntime.JSON.readTree(defaultTestdata.body());
                assertEquals("testdata/accounts.yaml",defaultRecords.path("source").asText());
                assertEquals("A-1001",defaultRecords.path("records").get(0).path("value").path("accountId").asText());
                Captured safeConfigSource=invokeAs(servlet,"GET","/packages/p/configuration/source",
                        Map.of("path","config/config.yaml"),new byte[0],"alice",Set.of(runtime.config.authorization.userRole));
                assertEquals(200,safeConfigSource.status,safeConfigSource.bodyText());
                JsonNode safeConfig=ServerRuntime.JSON.readTree(safeConfigSource.body());
                assertTrue(safeConfig.path("available").asBoolean(),safeConfig.toString());
                assertEquals("config/config.yaml",safeConfig.path("logicalPath").asText());
                Captured unsafeConfigSource=invokeAs(servlet,"GET","/packages/p/configuration/source",
                        Map.of("path","config/../../outside.yaml"),new byte[0],"alice",Set.of(runtime.config.authorization.userRole));
                assertEquals(404,unsafeConfigSource.status,unsafeConfigSource.bodyText());
                Captured unsafeTestdata=invokeAs(servlet,"GET","/packages/p/configuration/testdata/../records",
                        Map.of("offset","0","limit","1"),new byte[0],"alice",Set.of(runtime.config.authorization.userRole));
                assertEquals(404,unsafeTestdata.status,unsafeTestdata.bodyText());

                writeSutMetricsConfig(runtimeConfig,
                        List.of(prometheusSource("prom","Live endpoint B",liveEndpoint,List.of("alice"),List.of(),List.of(),null,Map.of(),Map.of()),
                                prometheusSource("live-only","New live source",liveEndpoint,List.of("alice"),List.of(),List.of(),null,Map.of(),Map.of())),
                        List.of(),List.of(),List.of(baseProfile("live-profile","Live profile",List.of(
                                Map.of("id","requests","title","Requests","unit","count","kind","gauge","query","up{instance=\"live-b\"}")))),false);
                String editedConfig=Files.readString(runtimeConfig)
                        .replace("environment: SIT","environment: UAT")
                        .replace("environments:\n  SIT:\n    {}\n  UAT: {}","environments:\n  UAT: {}\n  SIT:\n    {}");
                assertTrue(editedConfig.contains("environment: UAT")&&editedConfig.contains("  UAT: {}"),
                        "The live test fixture selects UAT as the first SUT Environment in this Global Config observation.");
                Files.writeString(runtimeConfig,editedConfig);
                String editedManifest=packageManifest.replace("defaultEnvironment: SIT","defaultEnvironment: UAT");
                Files.writeString(packageRoot.resolve("package.yaml"),editedManifest);
                assertFalse(configuredPackageMatchesActive(packageRoot),
                        "The migration handoff must detect Package mirror edits against the transaction-backed active revision.");
                String editedPackage=Files.readString(packageRoot.resolve("package.yaml"));
                JsonNode retainedJobSnapshot=ServerRuntime.JSON.valueToTree(runtime.sutMetrics.snapshotForJob(legacyJobId));
                assertEquals(acceptedLegacyJobSnapshot,retainedJobSnapshot,"Accepted Job SUT source remains exactly pinned after live Config edits.");

                Captured catalogResponse=invokeAsAdmin(servlet,"admin","GET","/sut-metrics/sources",Collections.emptyMap(),null);
                JsonNode catalog=ServerRuntime.JSON.readTree(catalogResponse.body());
                assertEquals(200,catalogResponse.status,catalogResponse.bodyText());
                JsonNode sharedSource=catalog.path("items").get(1);
                assertEquals("prom",sharedSource.path("id").asText());
                assertEquals("Live endpoint B",sharedSource.path("name").asText());
                assertEquals("UAT",catalog.path("sourceContext").path("environment").asText());
                assertEquals(sha256(Files.readAllBytes(runtimeConfig)),catalog.path("sourceContext").path("globalConfigSha256").asText());
                assertEquals("LIVE",catalog.path("sourceContext").path("sourceRole").asText());
                assertEquals("RECONCILIATION_REQUIRED",catalog.path("sourceContext").path("migrationHandoff").path("state").asText());
                assertEquals("DIVERGED",catalog.path("sourceContext").path("migrationHandoff").path("scopes").get(0).path("state").asText());
                assertEquals("BLOCKED_PENDING_PHASE_3",catalog.path("sourceContext").path("migrationHandoff").path("executionCutover").path("state").asText());
                assertFalse(catalog.path("sourceContext").path("migrationHandoff").path("executionCutover").path("liveApprovalDispatchEnabled").asBoolean());
                assertEquals(packageState,revisionStoreState(packageRoot),"Central SUT catalog must not import Package mirror edits.");
                Captured retainedJobRead=invokeAs(servlet,"GET","/jobs/"+legacyJobId+"/sut-metrics",Collections.emptyMap(),
                        new byte[0],"alice",Set.of(runtime.config.authorization.userRole));
                assertEquals(200,retainedJobRead.status,retainedJobRead.bodyText());
                assertEquals(acceptedLegacySnapshotId,ServerRuntime.JSON.readTree(retainedJobRead.body()).path("snapshotId").asText());
                assertEquals(packageState,revisionStoreState(packageRoot),"Accepted Job reads must keep their existing pinned snapshot without importing mirror edits.");

                Captured sameIdTest=invokeAsAdmin(servlet,"admin","POST","/admin/sut-metrics/sources/prom/test",Collections.emptyMap(),new byte[0]);
                assertEquals(200,sameIdTest.status,sameIdTest.bodyText());
                JsonNode sameIdTestBody=ServerRuntime.JSON.readTree(sameIdTest.body());
                assertEquals("LIVE",sameIdTestBody.path("sourceContext").path("sourceRole").asText());
                assertEquals("UAT",sameIdTestBody.path("sourceContext").path("environment").asText());
                assertEquals(sha256(Files.readAllBytes(runtimeConfig)),sameIdTestBody.path("sourceContext").path("globalConfigSha256").asText());
                assertEquals(packageState,revisionStoreState(packageRoot),"Live SUT source tests must not import Package mirror edits.");
                Captured newIdTest=invokeAsAdmin(servlet,"admin","POST","/admin/sut-metrics/sources/live-only/test",Collections.emptyMap(),new byte[0]);
                assertEquals(200,newIdTest.status,newIdTest.bodyText());
                assertEquals(packageState,revisionStoreState(packageRoot),"New live SUT source tests must not import Package mirror edits.");
                assertEquals(2,liveStub.requests.get(),"Both same-ID updates and newly introduced IDs must query the configured live endpoint stub.");
                assertEquals(0,legacyStub.requests.get(),"No read action may contact the retained legacy endpoint stub.");
                Captured removedIdTest=invokeAsAdmin(servlet,"admin","POST","/admin/sut-metrics/sources/legacy-only/test",Collections.emptyMap(),new byte[0]);
                assertEquals(400,removedIdTest.status,removedIdTest.bodyText());
                assertEquals(0,legacyStub.requests.get());
                assertEquals(packageState,revisionStoreState(packageRoot),"Missing live SUT source tests must not import Package mirror edits.");

                Map<String,Object> previewScenario=Map.of("schemaVersion","att-load-observability/v1",
                        "collections",List.of(Map.of("profile","live-profile","source","live-only",
                                "targets",List.of(Map.of("id","sut-1","type","target")))),
                        "collection",Map.of("mode","post-run","before","1m","after","1m","step","30s"),
                        "livePreview",Map.of("enabled",false));
                Captured previewResponse=invokeAsAdmin(servlet,"admin","POST","/admin/sut-metrics/profiles/preview",
                        Collections.emptyMap(),ServerRuntime.JSON.writeValueAsBytes(Map.of("observability",previewScenario)));
                JsonNode preview=ServerRuntime.JSON.readTree(previewResponse.body());
                assertEquals(200,previewResponse.status,previewResponse.bodyText());
                assertTrue(preview.path("items").get(0).path("queryPreview").asText().contains("live-b"),preview.toString());
                assertEquals("LIVE",preview.path("sourceContext").path("sourceRole").asText());
                assertEquals("UAT",preview.path("sourceContext").path("environment").asText());
                assertEquals(sha256(Files.readAllBytes(runtimeConfig)),preview.path("sourceContext").path("globalConfigSha256").asText());
                assertEquals(2,liveStub.requests.get(),"Preview resolves the same live catalog and performs no connection query.");
                assertEquals(packageState,revisionStoreState(packageRoot),
                        "Central SUT catalog, test, and preview reads must leave the Package active pointer unchanged.");

                Captured implicitPackageCatalog=invokeAsAdmin(servlet,"admin","GET","/packages/p/sut-metrics/catalog",Collections.emptyMap(),null);
                assertEquals(403,implicitPackageCatalog.status,
                        "A default UAT selection requiring explicit authorization must be denied: "+implicitPackageCatalog.bodyText());
                assertEquals(packageState,revisionStoreState(packageRoot),
                        "A denied Package catalog read must leave the Package active pointer unchanged.");
                Captured explicitPackageCatalog=invokeAsAdmin(servlet,"admin","GET","/packages/p/sut-metrics/catalog",
                        Map.of("environment","UAT"),null);
                JsonNode packageCatalog=ServerRuntime.JSON.readTree(explicitPackageCatalog.body());
                assertEquals(200,explicitPackageCatalog.status,explicitPackageCatalog.bodyText());
                assertEquals("UAT",packageCatalog.path("sourceContext").path("environment").asText());
                JsonNode packageScope=packageCatalog.path("sourceContext").path("migrationHandoff").path("scopes").get(1);
                assertEquals("p",packageScope.path("id").asText(),packageCatalog.toString());
                assertEquals("DIVERGED",packageScope.path("state").asText(),packageCatalog.toString());
                Captured deniedEnvironment=invokeAsAdmin(servlet,"admin","GET","/packages/p/sut-metrics/catalog",
                        Map.of("environment","PROD"),null);
                assertEquals(403,deniedEnvironment.status,deniedEnvironment.bodyText());

                Captured implicitEffective=invokeAs(servlet,"GET","/packages/p/configuration/effective",Collections.emptyMap(),
                        new byte[0],"alice",Set.of(runtime.config.authorization.userRole));
                assertEquals(403,implicitEffective.status,implicitEffective.bodyText());
                Captured explicitEffective=invokeAs(servlet,"GET","/packages/p/configuration/effective",
                        Map.of("environment","UAT"),new byte[0],"alice",Set.of(runtime.config.authorization.userRole));
                assertEquals(200,explicitEffective.status,explicitEffective.bodyText());
                Captured comparedEnvironments=invokeAs(servlet,"GET","/packages/p/configuration/compare",
                        Map.of("left","UAT","right","SIT","section","globals"),new byte[0],"alice",Set.of(runtime.config.authorization.userRole));
                assertEquals(200,comparedEnvironments.status,comparedEnvironments.bodyText());
                Captured implicitTestdata=invokeAs(servlet,"GET","/packages/p/configuration/testdata/accounts/records",
                        Map.of("offset","0","limit","1"),new byte[0],"alice",Set.of(runtime.config.authorization.userRole));
                assertEquals(403,implicitTestdata.status,implicitTestdata.bodyText());
                Captured explicitTestdata=invokeAs(servlet,"GET","/packages/p/configuration/testdata/accounts/records",
                        Map.of("environment","UAT","offset","0","limit","1"),new byte[0],"alice",Set.of(runtime.config.authorization.userRole));
                assertEquals(200,explicitTestdata.status,explicitTestdata.bodyText());
                assertEquals("A-1001",ServerRuntime.JSON.readTree(explicitTestdata.body()).path("records").get(0)
                        .path("value").path("accountId").asText());

                Captured blockedRun=invokeAs(servlet,"POST","/jobs/run",Collections.emptyMap(),
                        ServerRuntime.JSON.writeValueAsBytes(Map.of("packageId","p","all",true)),"alice",
                        Set.of(runtime.config.authorization.userRole));
                assertEquals(409,blockedRun.status,blockedRun.bodyText());
                assertEquals("ATT-CONFIG-ACTIVATION-FAILED",ServerRuntime.JSON.readTree(blockedRun.body()).path("error").path("code").asText());
                assertEquals("ATT-CONFIG-EXTERNAL-SOURCE-DRIFT",runtime.configurationActivationStatus().failureCode);
                assertEquals(packageState,revisionStoreState(packageRoot),"Live read and blocked cutover checks must leave Package pointers and revisions unchanged.");
                assertEquals(centralState,revisionStoreState(centralRoot),"Live read and blocked cutover checks must leave Central Config pointers and revisions unchanged.");
                assertEquals(editedPackage,Files.readString(packageRoot.resolve("package.yaml")));
                assertEquals(editedConfig,Files.readString(runtimeConfig));

                Path packageActivePointer=sourceRevisionActiveFile(packageRoot);
                Files.delete(packageActivePointer);
                Captured missingLegacyPointer=invokeAsAdmin(servlet,"admin","GET","/packages/p/sut-metrics/catalog",
                        Map.of("environment","UAT"),null);
                assertEquals(200,missingLegacyPointer.status,missingLegacyPointer.bodyText());
                JsonNode missingPointerContext=ServerRuntime.JSON.readTree(missingLegacyPointer.body()).path("sourceContext");
                JsonNode missingPointerPackageScope=missingPointerContext.path("migrationHandoff").path("scopes").get(1);
                assertEquals("UNVERIFIED",missingPointerPackageScope.path("state").asText(),missingPointerContext.toString());
                assertFalse(Files.exists(packageActivePointer),"A live read must surface a missing legacy pointer without creating it.");
            }
        }
    }

    @Test void sutMetricsJobRouteRequiresJobOwnershipAndAuthorizedSourceReaders() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("sut-metrics-job-packages"));
        createPackage(packages.resolve("p"));
        Path runtimeConfig=writeSutMetricsConfig(sharedRuntimeConfig(),
                List.of(prometheusSource("prom","Prometheus","http://127.0.0.1:9090",List.of("alice"),List.of(),
                        List.of("tenant-a"),"tenant-a",Map.of(),Map.of())),List.of(),List.of(),
                List.of(baseProfile("base","Base profile",List.of(Map.of("id","requests","title","Requests","unit","count",
                        "kind","gauge","query","up")))),false);
        try(ServerRuntime runtime=runtime(packages,runtimeConfig,"sut-metrics-job-data",DEFAULT_INSPECTION_TIMEOUT_MS,
                null,workerLibraries("sut-metrics-job-libs"),true)) {
            Map<String,Object> scenario=Map.of("schemaVersion","att-load-observability/v1","collections",List.of(Map.of("profile","base",
                    "source","prom","tenant","tenant-a","targets",List.of(Map.of("id","sut-1","type","app")))),
                    "collection",Map.of("mode","post-run","step","30s","before","1m","after","1m"),"livePreview",Map.of("enabled",true));
            Map<String,Object> snapshot=runtime.sutMetrics.resolveScenario(scenario,"alice",false);
            seedLoadJob(runtime,"J0000000000000711","alice",snapshot);
            seedLoadJob(runtime,"J0000000000000712","bob",snapshot);

            ApiServlet servlet=servlet(runtime);
            Captured otherOwner=invokeAs(servlet,"GET","/jobs/J0000000000000711/sut-metrics",Collections.emptyMap(),new byte[0],"bob",Set.of(runtime.config.authorization.userRole));
            Captured unauthorizedSource=invokeAs(servlet,"GET","/jobs/J0000000000000712/sut-metrics",Collections.emptyMap(),new byte[0],"bob",Set.of(runtime.config.authorization.userRole));
            Captured owner=invokeAs(servlet,"GET","/jobs/J0000000000000711/sut-metrics",Collections.emptyMap(),new byte[0],"alice",Set.of(runtime.config.authorization.userRole));

            assertEquals(404,otherOwner.status,"Job ownership is checked before reading its SUT Metrics snapshot.");
            assertEquals("private, no-store",otherOwner.headers.get("Cache-Control"));
            assertEquals(404,unauthorizedSource.status,"Owning a Job does not grant access to a Data Source the caller cannot read.");
            assertEquals("private, no-store",unauthorizedSource.headers.get("Cache-Control"));
            assertEquals(200,owner.status,new String(owner.body(),StandardCharsets.UTF_8));
            assertEquals("PENDING",ServerRuntime.JSON.readTree(owner.body()).path("state").asText());
            assertEquals("private, no-store",owner.headers.get("Cache-Control"));
        }
    }

    @Test void sutMetricsRouteExposesCompletedBusinessPhaseAsProvisionalDuringPrometheusBuffer() throws Exception {
        Path packages = Files.createDirectories(temp.resolve("sut-metrics-provisional-packages"));
        createPackage(packages.resolve("p"));
        String jobId = "J0000000000000811";
        try (ApiPrometheusFixture fixture = new ApiPrometheusFixture(0, 0);
             ServerRuntime runtime = runtime(packages, writeSutMetricsConfig(sharedRuntimeConfig(),
                     List.of(prometheusSource("prom","Prometheus",fixture.url(),List.of("alice"),List.of(),List.of(),null,Map.of(),Map.of())),
                     List.of(
                             Map.of("schemaVersion","att-sut-metrics-metric-source/v1","id","prom-metrics","name","Prometheus metrics",
                                     "connection",Map.of("kind","DATA_SOURCE","id","prom"),
                                     "fetch",Map.of("id","prom-fetch","mode","prometheus-range","query","up","parameters",Map.of(),"sampling","range","step","5m"),
                                     "mapping",Map.of("labels",Map.of("retain",List.of("instance")),"outputs",List.of(Map.of(
                                             "id","requests","title","Requests","unit","count","kind","gauge","metricName","up"))),
                                     "limits",Map.of("maxRows",64,"maxSeries",16,"maxSamples",1000,"maxArtifactBytes",1048576)),
                             Map.of("schemaVersion","att-sut-metrics-metric-source/v1","id","business-metrics","name","Business metrics",
                                     "connection",Map.of("kind","DBHELPER","id","orders"),
                                     "fetch",Map.of("id","business-fetch","mode","dbhelper-query",
                                             "call","#{db.orders.query(sql='select count(*) as COUNT_VALUE from orders')}",
                                             "parameters",Map.of(),"sampling","afterDrain"),
                                     "mapping",Map.of("labels",Map.of(),"outputs",List.of(Map.of(
                                             "id","count","title","Count","unit","count","kind","gauge","column","COUNT_VALUE"))),
                                     "limits",Map.of("maxRows",64,"maxSeries",16,"maxSamples",1000,"maxArtifactBytes",1048576))),
                     List.of(),List.of(
                             flatProfile("base","Base",List.of("prom-metrics"),List.of(Map.of("type","target","id","sut-1"))),
                             flatProfile("business","Business",List.of("business-metrics"),List.of())),true), "sut-metrics-provisional-data",
                     DEFAULT_INSPECTION_TIMEOUT_MS, null, workerLibraries("sut-metrics-provisional-libs"), true)) {
            Map<String, Object> scenario = new java.util.LinkedHashMap<>();
            scenario.put("schemaVersion", "att-load-observability/v1");
            scenario.put("collections", List.of(
                    Map.of("id", "prom-binding", "profile", "base", "targetIds", List.of("sut-1")),
                    Map.of("id", "business-binding", "profile", "business")));
            scenario.put("collection", Map.of("mode", "post-run", "before", "1m", "after", "1h", "step", "5m"));
            scenario.put("livePreview", Map.of("enabled", false));
            scenario.put("thresholds", List.of(Map.of("id", "count-max", "profile", "business", "metric", "count", "max", 10.0)));
            Map<String, Object> snapshot = runtime.sutMetrics.resolveScenario(scenario, "alice", false,
                    businessCallContext(runtime,packages.resolve("p")));
            runtime.sutMetrics.setBusinessCallExecutor((ignoredJob, ignoredSnapshot) -> new SutMetricsService.BusinessCallSession() {
                @Override public Object execute(Map<String, Object> query, Instant executionStartedAt,
                                                Instant executionFinishedAt, Instant steadyStart,
                                                Instant steadyEnd, Instant observedAt) { return 12; }
                @Override public void close() { }
            });
            seedLoadJob(runtime, jobId, "alice", snapshot, "{}");
            Instant finishedAt = Instant.now().minusSeconds(2), startedAt = finishedAt.minusSeconds(30);
            runtime.sutMetrics.jobFinished(jobId, startedAt, finishedAt);

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            Map<String, Object> manifest;
            do {
                manifest = runtime.sutMetrics.collectionStatus(jobId);
                if (manifest.get("collectionProgress") instanceof Map<?, ?> progress
                        && "COMPLETE".equals(progress.get("business"))) break;
                Thread.sleep(25);
            } while (System.nanoTime() < deadline);
            assertEquals("PENDING", manifest.get("state"));
            assertEquals(0, fixture.requests.get(), "Prometheus must remain in its configured after-buffer.");

            Captured response = invokeAs(servlet(runtime), "GET", "/jobs/" + jobId + "/sut-metrics",
                    Collections.emptyMap(), new byte[0], "alice", Set.of(runtime.config.authorization.userRole));
            JsonNode body = ServerRuntime.JSON.readTree(response.body());
            assertEquals(200, response.status, response.bodyText());
            assertTrue(body.path("provisional").asBoolean(), body.toString());
            assertEquals("PENDING", body.path("state").asText());
            assertEquals("COMPLETE", body.path("collection").path("collectionProgress").path("business").asText());
            assertEquals("PENDING", body.path("collection").path("collectionProgress").path("prometheus").asText());
            assertTrue(body.path("collection").path("eligibleAt").isTextual(), body.toString());
            assertEquals(1, body.path("items").size(), "The API exposes the completed business value before Prometheus is eligible.");
            assertEquals("count", body.path("items").get(0).path("metricId").asText());
            assertEquals("PENDING", body.path("thresholdEvaluation").path("state").asText());
        }
    }

    @Test void loadResultRouteReturnsNativeAndSutCombinedPerformanceVerdict() throws Exception {
        Path packages = Files.createDirectories(temp.resolve("sut-threshold-result-packages"));
        createPackage(packages.resolve("p"));
        String jobId = "J0000000000000731";
        try (ApiPrometheusFixture fixture = new ApiPrometheusFixture(0, 0, 90.1);
             ServerRuntime runtime = runtime(packages, writeTwoTargetRuntimeConfig(sharedRuntimeConfig(), fixture), "sut-threshold-result-data",
                     DEFAULT_INSPECTION_TIMEOUT_MS, null, workerLibraries("sut-threshold-result-libs"), true)) {
            Map<String, Object> snapshot = twoTargetThresholdSnapshot(runtime, fixture, true);
            seedLoadJob(runtime, jobId, "alice", snapshot, nativeLoadResult(jobId, "MET"));

            Instant finishedAt = Instant.now().minusSeconds(180), startedAt = finishedAt.minusSeconds(30);
            runtime.sutMetrics.jobFinished(jobId, startedAt, finishedAt,
                    List.of(Map.of("phase", "STEADY", "startAt", startedAt.plusSeconds(10).toString(),
                            "endAt", finishedAt.toString(), "measured", true)));
            awaitThresholdEvaluation(runtime, jobId);

            Captured response = invokeAs(servlet(runtime), "GET", "/jobs/" + jobId + "/result",
                    Collections.emptyMap(), new byte[0], "alice", Set.of(runtime.config.authorization.userRole));
            JsonNode acceptance = ServerRuntime.JSON.readTree(response.body()).path("performanceAcceptance");
            assertEquals(200, response.status, response.bodyText());
            assertEquals("MET", acceptance.path("nativePerformanceVerdict").asText());
            assertEquals("NOT_MET", acceptance.path("sutThresholds").path("status").asText());
            assertEquals("NOT_MET", acceptance.path("performanceVerdict").asText());
            JsonNode sutTargets = acceptance.path("sutThresholds").path("items").path(0).path("targets");
            assertEquals("NOT_MET", sutTargets.get(0).path("status").asText());
            assertEquals("sut-a", sutTargets.get(0).path("target").path("id").asText());
            assertEquals("NOT_EVALUATED", sutTargets.get(1).path("status").asText());
            assertEquals("sut-b", sutTargets.get(1).path("target").path("id").asText());
        }
    }

    @Test void corruptExternalEvaluationDoesNotBreakNativeLoadResultRoute() throws Exception {
        Path packages = Files.createDirectories(temp.resolve("sut-threshold-corrupt-result-packages"));
        createPackage(packages.resolve("p"));
        String jobId = "J0000000000000735";
        try (ApiPrometheusFixture fixture = new ApiPrometheusFixture(0, 0, 90.0);
             ServerRuntime runtime = runtime(packages, writeTwoTargetRuntimeConfig(sharedRuntimeConfig(), fixture), "sut-threshold-corrupt-result-data",
                     DEFAULT_INSPECTION_TIMEOUT_MS, null, workerLibraries("sut-threshold-corrupt-result-libs"), true)) {
            Map<String, Object> snapshot = twoTargetThresholdSnapshot(runtime, fixture, true);
            seedLoadJob(runtime, jobId, "alice", snapshot, nativeLoadResult(jobId, "MET"));
            Instant finishedAt = Instant.now().minusSeconds(180), startedAt = finishedAt.minusSeconds(30);
            runtime.sutMetrics.jobFinished(jobId, startedAt, finishedAt,
                    List.of(Map.of("phase", "STEADY", "startAt", startedAt.plusSeconds(10).toString(),
                            "endAt", finishedAt.toString(), "measured", true)));
            awaitThresholdEvaluation(runtime, jobId);
            Path evaluation = runtime.config.dataDir.resolve("jobs").resolve(jobId)
                    .resolve("sut-metrics/threshold-evaluation.json");
            Files.writeString(evaluation, "{truncated");

            Captured response = invokeAs(servlet(runtime), "GET", "/jobs/" + jobId + "/result",
                    Collections.emptyMap(), new byte[0], "alice", Set.of(runtime.config.authorization.userRole));
            JsonNode body = ServerRuntime.JSON.readTree(response.body());
            JsonNode acceptance = body.path("performanceAcceptance");
            assertEquals(200, response.status, response.bodyText());
            assertEquals("MET", body.path("result").path("summary").path("performance").path("verdict").asText());
            assertEquals("ERROR", acceptance.path("externalEvaluationStatus").asText());
            assertEquals("NOT_EVALUATED", acceptance.path("performanceVerdict").asText());
            assertEquals("THRESHOLD_EVALUATION_UNAVAILABLE",
                    acceptance.path("externalEvaluation").path("diagnostics").path(0).path("code").asText());
        }
    }

    @Test void corruptSutSnapshotDoesNotBreakNativeLoadResultRoute() throws Exception {
        Path packages = Files.createDirectories(temp.resolve("sut-threshold-corrupt-snapshot-packages"));
        createPackage(packages.resolve("p"));
        String jobId = "J0000000000000736";
        try (ApiPrometheusFixture fixture = new ApiPrometheusFixture(0, 0, 90.0);
             ServerRuntime runtime = runtime(packages, writeTwoTargetRuntimeConfig(sharedRuntimeConfig(), fixture), "sut-threshold-corrupt-snapshot-data",
                     DEFAULT_INSPECTION_TIMEOUT_MS, null, workerLibraries("sut-threshold-corrupt-snapshot-libs"), true)) {
            Map<String, Object> snapshot = twoTargetThresholdSnapshot(runtime, fixture, true);
            seedLoadJob(runtime, jobId, "alice", snapshot, nativeLoadResult(jobId, "MET"));
            Instant finishedAt = Instant.now().minusSeconds(180), startedAt = finishedAt.minusSeconds(30);
            runtime.sutMetrics.jobFinished(jobId, startedAt, finishedAt,
                    List.of(Map.of("phase", "STEADY", "startAt", startedAt.plusSeconds(10).toString(),
                            "endAt", finishedAt.toString(), "measured", true)));
            awaitThresholdEvaluation(runtime, jobId);
            Path savedSnapshot = runtime.config.dataDir.resolve("jobs").resolve(jobId)
                    .resolve("sut-metrics/snapshot.json");
            Files.writeString(savedSnapshot, "{truncated");

            Captured response = invokeAs(servlet(runtime), "GET", "/jobs/" + jobId + "/result",
                    Collections.emptyMap(), new byte[0], "alice", Set.of(runtime.config.authorization.userRole));
            JsonNode body = ServerRuntime.JSON.readTree(response.body());
            JsonNode acceptance = body.path("performanceAcceptance");
            assertEquals(200, response.status, response.bodyText());
            assertEquals("MET", body.path("result").path("summary").path("performance").path("verdict").asText());
            assertEquals("ERROR", acceptance.path("externalEvaluationStatus").asText());
            assertEquals("NOT_EVALUATED", acceptance.path("performanceVerdict").asText());
            assertEquals("SUT_SNAPSHOT_UNAVAILABLE",
                    acceptance.path("externalEvaluation").path("diagnostics").path(0).path("code").asText());
        }
    }

    @Test void corruptExternalEvaluationDoesNotBreakSutMetricsRoute() throws Exception {
        Path packages = Files.createDirectories(temp.resolve("sut-threshold-corrupt-sut-metrics-packages"));
        createPackage(packages.resolve("p"));
        String jobId = "J0000000000000737";
        try (ApiPrometheusFixture fixture = new ApiPrometheusFixture(0, 0, 90.0);
             ServerRuntime runtime = runtime(packages, writeTwoTargetRuntimeConfig(sharedRuntimeConfig(), fixture), "sut-threshold-corrupt-sut-metrics-data",
                     DEFAULT_INSPECTION_TIMEOUT_MS, null, workerLibraries("sut-threshold-corrupt-sut-metrics-libs"), true)) {
            Map<String, Object> snapshot = twoTargetThresholdSnapshot(runtime, fixture, true);
            seedLoadJob(runtime, jobId, "alice", snapshot, nativeLoadResult(jobId, "MET"));
            Instant finishedAt = Instant.now().minusSeconds(180), startedAt = finishedAt.minusSeconds(30);
            runtime.sutMetrics.jobFinished(jobId, startedAt, finishedAt,
                    List.of(Map.of("phase", "STEADY", "startAt", startedAt.plusSeconds(10).toString(),
                            "endAt", finishedAt.toString(), "measured", true)));
            awaitThresholdEvaluation(runtime, jobId);
            Path evaluation = runtime.config.dataDir.resolve("jobs").resolve(jobId)
                    .resolve("sut-metrics/threshold-evaluation.json");
            Files.writeString(evaluation, "{truncated");

            Captured response = invokeAs(servlet(runtime), "GET", "/jobs/" + jobId + "/sut-metrics",
                    Collections.emptyMap(), new byte[0], "alice", Set.of(runtime.config.authorization.userRole));
            JsonNode body = ServerRuntime.JSON.readTree(response.body());
            assertEquals(200, response.status, response.bodyText());
            assertEquals("READY", body.path("collection").path("state").asText());
            assertTrue(body.path("items").isArray() && body.path("items").size() > 0,
                    "Valid SUT collection evidence should remain available.");
            assertEquals("ERROR", body.path("thresholdEvaluation").path("state").asText());
            assertEquals("THRESHOLD_EVALUATION_UNAVAILABLE",
                    body.path("thresholdEvaluation").path("diagnostics").path(0).path("code").asText());
            assertEquals("NOT_EVALUATED", body.path("performanceAcceptance").path("performanceVerdict").asText());
        }
    }

    @Test void loadResultRouteKeepsAProvenViolationWhenAnotherTargetHasNoEvidence() throws Exception {
        Path packages = Files.createDirectories(temp.resolve("sut-threshold-missing-result-packages"));
        createPackage(packages.resolve("p"));
        String jobId = "J0000000000000732";
        try (ApiPrometheusFixture fixture = new ApiPrometheusFixture(0, 0, 90.1, "sut-b");
             ServerRuntime runtime = runtime(packages, writeTwoTargetRuntimeConfig(sharedRuntimeConfig(), fixture), "sut-threshold-missing-result-data",
                     DEFAULT_INSPECTION_TIMEOUT_MS, null, workerLibraries("sut-threshold-missing-result-libs"), true)) {
            Map<String, Object> snapshot = twoTargetThresholdSnapshot(runtime, fixture, true);
            seedLoadJob(runtime, jobId, "alice", snapshot, nativeLoadResult(jobId, "MET"));
            Instant finishedAt = Instant.now().minusSeconds(180), startedAt = finishedAt.minusSeconds(30);
            runtime.sutMetrics.jobFinished(jobId, startedAt, finishedAt,
                    List.of(Map.of("phase", "STEADY", "startAt", startedAt.plusSeconds(10).toString(),
                            "endAt", finishedAt.toString(), "measured", true)));
            awaitThresholdEvaluation(runtime, jobId);

            Captured response = invokeAs(servlet(runtime), "GET", "/jobs/" + jobId + "/result",
                    Collections.emptyMap(), new byte[0], "alice", Set.of(runtime.config.authorization.userRole));
            JsonNode acceptance = ServerRuntime.JSON.readTree(response.body()).path("performanceAcceptance");
            assertEquals(200, response.status, response.bodyText());
            assertEquals("MET", acceptance.path("nativePerformanceVerdict").asText());
            assertEquals("NOT_MET", acceptance.path("sutThresholds").path("status").asText());
            assertEquals("NOT_MET", acceptance.path("performanceVerdict").asText());
            JsonNode targets = acceptance.path("sutThresholds").path("items").path(0).path("targets");
            assertTargetStatus(targets, "sut-a", "NOT_MET");
            assertTargetStatus(targets, "sut-b", "NOT_EVALUATED");
        }
    }

    @Test void loadResultRouteDoesNotLetAnOptionalSutFailureOverrideNativeMet() throws Exception {
        Path packages = Files.createDirectories(temp.resolve("sut-threshold-optional-result-packages"));
        createPackage(packages.resolve("p"));
        String jobId = "J0000000000000733";
        try (ApiPrometheusFixture fixture = new ApiPrometheusFixture(0, 0, 90.1);
             ServerRuntime runtime = runtime(packages, writeTwoTargetRuntimeConfig(sharedRuntimeConfig(), fixture), "sut-threshold-optional-result-data",
                     DEFAULT_INSPECTION_TIMEOUT_MS, null, workerLibraries("sut-threshold-optional-result-libs"), true)) {
            Map<String, Object> snapshot = twoTargetThresholdSnapshot(runtime, fixture, false);
            seedLoadJob(runtime, jobId, "alice", snapshot, nativeLoadResult(jobId, "MET"));
            Instant finishedAt = Instant.now().minusSeconds(180), startedAt = finishedAt.minusSeconds(30);
            runtime.sutMetrics.jobFinished(jobId, startedAt, finishedAt,
                    List.of(Map.of("phase", "STEADY", "startAt", startedAt.plusSeconds(10).toString(),
                            "endAt", finishedAt.toString(), "measured", true)));
            awaitThresholdEvaluation(runtime, jobId);

            Captured response = invokeAs(servlet(runtime), "GET", "/jobs/" + jobId + "/result",
                    Collections.emptyMap(), new byte[0], "alice", Set.of(runtime.config.authorization.userRole));
            JsonNode acceptance = ServerRuntime.JSON.readTree(response.body()).path("performanceAcceptance");
            assertEquals(200, response.status, response.bodyText());
            assertEquals("MET", acceptance.path("nativePerformanceVerdict").asText());
            assertEquals("MET", acceptance.path("sutThresholds").path("status").asText());
            assertEquals("MET", acceptance.path("performanceVerdict").asText());
            JsonNode rule = acceptance.path("sutThresholds").path("items").path(0);
            assertFalse(rule.path("required").asBoolean());
            assertEquals("NOT_MET", rule.path("status").asText());
        }
    }

    @Test void loadResultRouteResumesPendingEvaluationAfterRestart() throws Exception {
        Path packages = Files.createDirectories(temp.resolve("sut-threshold-restart-result-packages"));
        createPackage(packages.resolve("p"));
        Path runtimeConfig = sharedRuntimeConfig();
        Path libs = workerLibraries("sut-threshold-restart-result-libs");
        String dataName = "sut-threshold-restart-result-data";
        String jobId = "J0000000000000734";
        Instant finishedAt = Instant.now().minusSeconds(180), startedAt = finishedAt.minusSeconds(30);
        try (ApiPrometheusFixture fixture = new ApiPrometheusFixture(0, 0, 90.0)) {
            writeTwoTargetRuntimeConfig(runtimeConfig, fixture);
            ServerRuntime first = runtime(packages, runtimeConfig, dataName, DEFAULT_INSPECTION_TIMEOUT_MS, null, libs, true);
            CountDownLatch releaseEvaluators = null;
            try {
                Map<String, Object> snapshot = twoTargetThresholdSnapshot(first, fixture, true);
                seedLoadJob(first, jobId, "alice", snapshot, nativeLoadResult(jobId, "MET"));
                releaseEvaluators = blockThresholdEvaluators(first);
                first.sutMetrics.jobFinished(jobId, startedAt, finishedAt,
                        List.of(Map.of("phase", "STEADY", "startAt", startedAt.plusSeconds(10).toString(),
                                "endAt", finishedAt.toString(), "measured", true)));
                awaitCollectionState(first, jobId, "READY");
                awaitEvaluationState(first, jobId, "EVALUATING");

                Captured pendingResponse = invokeAs(servlet(first), "GET", "/jobs/" + jobId + "/result",
                        Collections.emptyMap(), new byte[0], "alice", Set.of(first.config.authorization.userRole));
                JsonNode pendingAcceptance = ServerRuntime.JSON.readTree(pendingResponse.body()).path("performanceAcceptance");
                assertEquals(200, pendingResponse.status, pendingResponse.bodyText());
                assertEquals("EVALUATING", pendingAcceptance.path("externalEvaluationStatus").asText());
                assertEquals("PENDING", pendingAcceptance.path("performanceVerdict").asText());
            } finally {
                first.close();
                if (releaseEvaluators != null) releaseEvaluators.countDown();
            }

            try (ServerRuntime recovered = runtime(packages, runtimeConfig, dataName, DEFAULT_INSPECTION_TIMEOUT_MS, null, libs, true)) {
                assertEquals("MET", awaitThresholdEvaluation(recovered, jobId).get("state"));
                Captured finalResponse = invokeAs(servlet(recovered), "GET", "/jobs/" + jobId + "/result",
                        Collections.emptyMap(), new byte[0], "alice", Set.of(recovered.config.authorization.userRole));
                JsonNode finalAcceptance = ServerRuntime.JSON.readTree(finalResponse.body()).path("performanceAcceptance");
                assertEquals(200, finalResponse.status, finalResponse.bodyText());
                assertEquals("MET", finalAcceptance.path("externalEvaluationStatus").asText());
                assertEquals("MET", finalAcceptance.path("performanceVerdict").asText());
            }
        }
    }

    @Test void sutMetricsLiveRouteUsesPinnedTenantAndReturnsBoundedTimeoutAndResponseFailures() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("sut-metrics-live-api-packages"));
        createPackage(packages.resolve("p"));
        Map<String,Map<String,Object>> cases=new LinkedHashMap<>();
        cases.put("ready",Map.of("connectTimeoutMs",30_000,"requestTimeoutMs",30_000));
        cases.put("timeout",Map.of("connectTimeoutMs",30_000,"requestTimeoutMs",5_000));
        cases.put("response-limit",Map.of("connectTimeoutMs",30_000,"requestTimeoutMs",30_000,"maxResponseBytes",1024));
        for(Map.Entry<String,Map<String,Object>> entry:cases.entrySet()) {
            String name=entry.getKey();boolean delay="timeout".equals(name);int responseBytes="response-limit".equals(name)?2048:0;
            try(ApiPrometheusFixture fixture=new ApiPrometheusFixture(delay?7_000:0,responseBytes);
                ServerRuntime runtime=runtime(packages,writeSutMetricsConfig(sharedRuntimeConfig("sut-metrics-live-api-"+name+"-runtime"),
                        List.of(prometheusSource("prom","Prometheus",fixture.url(),List.of(),List.of("USER"),List.of("tenant-a"),"tenant-a",
                                entry.getValue(),Map.of())),List.of(),List.of(),List.of(baseProfile("base","Base profile",
                                List.of(Map.of("id","requests","title","Requests","unit","count","kind","gauge","query","up")))),false),
                        "sut-metrics-live-api-"+name,DEFAULT_INSPECTION_TIMEOUT_MS,
                        null,workerLibraries("sut-metrics-live-api-"+name+"-libs"),true)) {
                Map<String,Object> scenario=Map.of("schemaVersion","att-load-observability/v1","collections",List.of(Map.of("profile","base",
                        "source","prom","tenant","tenant-a","targets",List.of(Map.of("id","sut-1","type","app")))),
                        "collection",Map.of("mode","post-run","step","30s","before","1m","after","1m"),"livePreview",Map.of("enabled",true));
                Map<String,Object> snapshot=runtime.sutMetrics.resolveScenario(scenario,"alice",false);
                seedRunningLoadJob(runtime,"J0000000000000721","alice",snapshot);

                Captured result=invokeAs(servlet(runtime),"GET","/jobs/J0000000000000721/sut-metrics/live",
                        Map.of("range","15m","step","30s"),new byte[0],"alice",Set.of(runtime.config.authorization.userRole));
                JsonNode response=ServerRuntime.JSON.readTree(result.body());
                assertEquals(200,result.status,new String(result.body(),StandardCharsets.UTF_8));
                assertEquals("ready".equals(name)?"READY":"UNAVAILABLE",response.path("state").asText(),response.toString());
                if(!"timeout".equals(name)||fixture.requests.get()>0) {
                    assertEquals(1,fixture.requests.get(),name+": the live query must reach its isolated Prometheus fixture; "+response);
                    assertEquals("tenant-a",fixture.tenant.get(),name);
                    assertEquals("up",fixture.query.get(),name);
                }
                assertEquals("private, no-store",result.headers.get("Cache-Control"));
                assertFalse(result.bodyText().contains(fixture.url()),result.bodyText());
                if(!"ready".equals(name)) {
                    JsonNode item=response.path("items").path(0);
                    assertEquals("UNAVAILABLE",item.path("queryStatus").asText(),item.toString());
                    assertTrue(item.path("error").asText().toLowerCase().contains("timeout")
                            || item.path("error").asText().toLowerCase().contains("timed out")
                            || item.path("error").asText().toLowerCase().contains("limit"),name+" (fixture requests="+fixture.requests.get()+"): "+item);
                }
            }
        }
    }

    @Test void sutMetricsLiveRouteCoalescesConcurrentViewersAndForwardsBearerSecretWithoutLeakingIt() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("sut-metrics-live-auth-packages"));
        createPackage(packages.resolve("p"));
        try(ApiPrometheusFixture fixture=new ApiPrometheusFixture(800,0);
            ServerRuntime runtime=runtime(packages,writeSutMetricsConfig(sharedRuntimeConfig(),
                    List.of(prometheusSource("prom","Authenticated Prometheus",fixture.url(),List.of("alice"),List.of("USER"),
                            List.of("tenant-a"),"tenant-a",Map.of(),Map.of("mode","BEARER","secretRef","PROM_TOKEN"))),
                    List.of(),List.of(),List.of(baseProfile("base","Base profile",
                            List.of(Map.of("id","requests","title","Requests","unit","count","kind","gauge","query","up")))),false),
                    "sut-metrics-live-auth-data",DEFAULT_INSPECTION_TIMEOUT_MS,
                    null,workerLibraries("sut-metrics-live-auth-libs"),true,ref->"PROM_TOKEN".equals(ref)?"api-test-token":"wrong-ref")) {
            Map<String,Object> scenario=Map.of("schemaVersion","att-load-observability/v1","collections",List.of(Map.of("profile","base",
                    "source","prom","tenant","tenant-a","targets",List.of(Map.of("id","sut-1","type","app")))),
                    "collection",Map.of("mode","post-run","step","30s","before","1m","after","1m"),"livePreview",Map.of("enabled",true));
            Map<String,Object> snapshot=runtime.sutMetrics.resolveScenario(scenario,"alice",false);
            seedRunningLoadJob(runtime,"J0000000000000722","alice",snapshot);
            ApiServlet api=servlet(runtime);

            while(Instant.now().getEpochSecond()%30<8||Instant.now().getEpochSecond()%30>21)Thread.sleep(20);
            ExecutorService viewers=Executors.newFixedThreadPool(2);
            CountDownLatch start=new CountDownLatch(1);
            try {
                Future<Captured> first=viewers.submit(()->{start.await();return invokeAs(api,"GET","/jobs/J0000000000000722/sut-metrics/live",
                        Map.of("range","15m","step","30s"),new byte[0],"alice",Set.of(runtime.config.authorization.userRole));});
                Future<Captured> second=viewers.submit(()->{start.await();return invokeAs(api,"GET","/jobs/J0000000000000722/sut-metrics/live",
                        Map.of("range","15m","step","30s"),new byte[0],"alice",Set.of(runtime.config.authorization.userRole));});
                start.countDown();
                Captured firstResponse=first.get(5,TimeUnit.SECONDS),secondResponse=second.get(5,TimeUnit.SECONDS);
                assertEquals(200,firstResponse.status,firstResponse.bodyText());assertEquals(200,secondResponse.status,secondResponse.bodyText());
                assertEquals("READY",ServerRuntime.JSON.readTree(firstResponse.body()).path("state").asText());
                assertEquals("READY",ServerRuntime.JSON.readTree(secondResponse.body()).path("state").asText());
                assertEquals(1,fixture.requests.get(),"Concurrent viewers through the Server route share one Prometheus request.");
                assertEquals("Bearer api-test-token",fixture.authorization.get());
                assertEquals("tenant-a",fixture.tenant.get());
                assertFalse(firstResponse.bodyText().contains("api-test-token"));
                assertFalse(secondResponse.bodyText().contains("api-test-token"));
                assertFalse(runtime.sutMetrics.listSources("alice",false).toString().contains("api-test-token"));
            } finally {viewers.shutdownNow();viewers.awaitTermination(5,TimeUnit.SECONDS);}
        }
    }

    @Test void sutMetricsLiveRouteReturns503WhenBoundedPreviewCapacityIsSaturated() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("sut-metrics-live-capacity-packages"));
        createPackage(packages.resolve("p"));
        try(ApiPrometheusFixture fixture=new ApiPrometheusFixture(10000,0);
            ServerRuntime runtime=runtime(packages,writeSutMetricsConfig(sharedRuntimeConfig(),
                    List.of(prometheusSource("prom","Prometheus",fixture.url(),List.of("alice"),List.of("USER"),List.of(),null,
                            Map.of("requestTimeoutMs",60000),Map.of())),List.of(),List.of(),
                    List.of(baseProfile("base","Base profile",List.of(Map.of("id","requests","title","Requests","unit","count",
                            "kind","gauge","query","up")))),false),
                    "sut-metrics-live-capacity-data",DEFAULT_INSPECTION_TIMEOUT_MS,
                    null,workerLibraries("sut-metrics-live-capacity-libs"),true,ref->null)) {
            List<Map<String,Object>> targets=new java.util.ArrayList<>();
            for(int index=0;index<21;index++)targets.add(Map.of("id","sut-"+index,"type","app"));
            Map<String,Object> scenario=Map.of("schemaVersion","att-load-observability/v1","collections",List.of(Map.of("profile","base",
                    "source","prom","targets",targets)),"collection",Map.of("mode","post-run","step","30s","before","1m","after","1m"),
                    "livePreview",Map.of("enabled",true));
            Map<String,Object> snapshot=runtime.sutMetrics.resolveScenario(scenario,"alice",false);
            seedRunningLoadJob(runtime,"J0000000000000723","alice",snapshot);
            ApiServlet api=servlet(runtime);
            ExecutorService viewers=Executors.newFixedThreadPool(21);
            ExecutorCompletionService<Captured> completed=new ExecutorCompletionService<>(viewers);
            CountDownLatch start=new CountDownLatch(1);
            try {
                for(int index=0;index<4;index++) {
                    String target="sut-"+index;
                    completed.submit(()->{start.await();return invokeAs(api,"GET","/jobs/J0000000000000723/sut-metrics/live",
                            Map.of("range","15m","step","30s","targetId",target),new byte[0],"alice",Set.of(runtime.config.authorization.userRole));});
                }
                start.countDown();
                long sourceDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
                while(fixture.requests.get()<4&&System.nanoTime()<sourceDeadline)Thread.sleep(10);
                assertEquals(4,fixture.requests.get(),"The four active preview workers must be held at the source before filling the queue.");
                for(int index=4;index<21;index++) {
                    String target="sut-"+index;
                    completed.submit(()->invokeAs(api,"GET","/jobs/J0000000000000723/sut-metrics/live",
                            Map.of("range","15m","step","30s","targetId",target),new byte[0],"alice",Set.of(runtime.config.authorization.userRole)));
                }
                Future<Captured> rejected=completed.poll(5,TimeUnit.SECONDS);
                Captured saturated=rejected==null?null:rejected.get(5,TimeUnit.SECONDS);
                assertNotNull(saturated,"A request should be rejected as soon as all bounded preview slots are occupied.");
                JsonNode diagnostic=ServerRuntime.JSON.readTree(saturated.body()).path("diagnostics").path(0);
                assertEquals(503,saturated.status,saturated.bodyText());
                assertEquals("ATT-SUT-METRICS-CAPACITY",diagnostic.path("code").asText());
                assertEquals("private, no-store",saturated.headers.get("Cache-Control"));
                assertEquals(4,fixture.requests.get(),"Only the fixed-size live-preview worker pool may reach Prometheus while saturated.");
            } finally {viewers.shutdownNow();viewers.awaitTermination(5,TimeUnit.SECONDS);}
        }
    }

    private void seedLoadJob(ServerRuntime runtime,String id,String owner,Map<String,Object> snapshot) throws Exception {
        seedLoadJob(runtime, id, owner, snapshot, "{}");
    }

    private void seedLoadJob(ServerRuntime runtime,String id,String owner,Map<String,Object> snapshot,String resultJson) throws Exception {
        Path jobDir=runtime.config.dataDir.resolve("jobs").resolve(id);
        Files.createDirectories(jobDir.resolve("output"));
        Job job=new Job(id,"load","p",owner,new WorkerRequest(),new JobEvents(jobDir.resolve("events.jsonl"),100));
        job.status="PASS";job.exitCode=0;job.finishedAt=Instant.now();
        runtime.store.insert(job,resultJson);
        job.resultJson=resultJson;
        runtime.store.update(job);
        runtime.sutMetrics.writeSnapshot(id,snapshot);
    }

    private Map<String, Object> twoTargetThresholdSnapshot(ServerRuntime runtime, ApiPrometheusFixture fixture, boolean required) throws Exception {
        Map<String, Object> scenario = Map.of("schemaVersion", "att-load-observability/v1",
                "collections", List.of(Map.of("id", "primary", "profile", "base", "source", "prom",
                        "targets", List.of(
                                Map.of("id", "sut-a", "type", "app", "parameters", Map.of("instance", "sut-a")),
                                Map.of("id", "sut-b", "type", "app", "parameters", Map.of("instance", "sut-b"))))),
                "collection", Map.of("mode", "post-run", "step", "15s", "before", "1m", "after", "1m"),
                "thresholds", List.of(Map.of("id", "cpu-max-90", "profile", "primary", "metric", "cpu", "max", 90.0,
                        "unit", "percent", "minimumCoverage", 0.95, "required", required)),
                "livePreview", Map.of("enabled", true));
        return runtime.sutMetrics.resolveScenario(scenario, "alice", false);
    }

    private String nativeLoadResult(String jobId, String verdict) throws Exception {
        return ServerRuntime.JSON.writeValueAsString(Map.of("executionId", jobId, "status", "PASS", "exitCode", 0,
                "summary", Map.of("executionStatus", "PASS", "performanceVerdict", verdict,
                        "thresholds", Map.of("total", 1, "performanceVerdict", verdict, "results", List.of()))));
    }

    private void assertTargetStatus(JsonNode targets, String targetId, String expectedStatus) {
        for (JsonNode target : targets) {
            if (targetId.equals(target.path("target").path("id").asText())) {
                assertEquals(expectedStatus, target.path("status").asText(), target.toString());
                return;
            }
        }
        fail("Missing SUT threshold result for target " + targetId + ": " + targets);
    }

    private CountDownLatch blockThresholdEvaluators(ServerRuntime runtime) throws Exception {
        Field field = SutMetricsService.class.getDeclaredField("evaluators");
        field.setAccessible(true);
        ExecutorService evaluators = (ExecutorService) field.get(runtime.sutMetrics);
        CountDownLatch started = new CountDownLatch(2), release = new CountDownLatch(1);
        for (int index = 0; index < 2; index++) evaluators.execute(() -> {
            started.countDown();
            try { release.await(); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        });
        if (!started.await(5, TimeUnit.SECONDS)) {
            release.countDown();
            fail("Threshold evaluation workers did not start in time.");
        }
        return release;
    }

    private Map<String, Object> awaitCollectionState(ServerRuntime runtime, String jobId, String expectedState) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        do {
            Map<String, Object> manifest = runtime.sutMetrics.collectionStatus(jobId);
            if (expectedState.equals(manifest.get("state"))) return manifest;
            if (Set.of("FAILED", "UNAVAILABLE").contains(manifest.get("state")))
                fail("Collection ended before the expected state: " + manifest);
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        fail("SUT Metrics collection did not reach " + expectedState + " before the test deadline.");
        return Map.of();
    }

    private Map<String, Object> awaitEvaluationState(ServerRuntime runtime, String jobId, String expectedState) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        do {
            Map<String, Object> evaluation = runtime.sutMetrics.thresholdEvaluationStatus(jobId);
            if (expectedState.equals(evaluation.get("state"))) return evaluation;
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        fail("SUT threshold evaluation did not reach " + expectedState + " before the test deadline.");
        return Map.of();
    }

    private Map<String,Object> awaitThresholdEvaluation(ServerRuntime runtime,String jobId) throws Exception {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
        do {
            Map<String,Object> evaluation=runtime.sutMetrics.thresholdEvaluationStatus(jobId);
            if(Set.of("MET","NOT_MET","NOT_EVALUATED","ERROR").contains(evaluation.get("state")))return evaluation;
            Thread.sleep(10);
        } while(System.nanoTime()<deadline);
        fail("SUT threshold evaluation did not finish before the test deadline.");
        return Map.of();
    }

    private void seedRunningLoadJob(ServerRuntime runtime,String id,String owner,Map<String,Object> snapshot) throws Exception {
        Path jobDir=runtime.config.dataDir.resolve("jobs").resolve(id);
        Files.createDirectories(jobDir.resolve("output"));
        Job job=new Job(id,"load","p",owner,new WorkerRequest(),new JobEvents(jobDir.resolve("events.jsonl"),100));
        job.status="RUNNING";job.startedAt=Instant.now();job.loadProgress=Map.of("capturedAt",Instant.now().toString(),"elapsedMs",300_000L);
        runtime.store.insert(job,"{}");runtime.jobs.put(id,job);runtime.sutMetrics.writeSnapshot(id,snapshot);
    }

    @Test void inspectionDeadlineFlowsThroughTheServletAs504WithAContractDiagnostic() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("timeout-packages"));
        createPackage(packages.resolve("p"));
        Path runtimeConfig=sharedRuntimeConfig();
        Path libs=workerLibraries("timeout-libs");
        try(ServerRuntime runtime=runtime(packages,runtimeConfig,"timeout-data",100,null,libs)) {
            Object worker=inspectionWorkers(runtime).get(0);
            Field lockField=worker.getClass().getDeclaredField("lock");lockField.setAccessible(true);
            ReentrantLock lock=(ReentrantLock)lockField.get(worker);
            lock.lock();
            Captured timeout;
            try {timeout=invoke(servlet(runtime),"GET","/packages/p/resources",Collections.singletonMap("type","template"),new byte[0]);}
            finally {lock.unlock();}
            JsonNode diagnostic=ServerRuntime.JSON.readTree(timeout.body()).path("diagnostics").path(0);
            assertEquals(504,timeout.status);
            assertEquals("ATT-SERVER-INSPECTION-TIMEOUT",diagnostic.path("code").asText());
            assertEquals("SUBMISSION_REJECTED",diagnostic.path("outcome").asText());
            assertEquals("server.inspection.timeoutMs",diagnostic.path("limitName").asText());
        }
    }

    private static String sha256(byte[] bytes) throws Exception {
        byte[] digest=java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder result=new StringBuilder(digest.length*2);
        for(byte value:digest)result.append(String.format(java.util.Locale.ROOT,"%02x",value&0xff));
        return result.toString();
    }

    @Test void packageConfigurationByteLimitHasStructuredFieldsOnTheRealInspectionRoute() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("configuration-limit-packages"));createPackage(packages.resolve("p"));
        Path config=sharedRuntimeConfig();
        try(java.io.OutputStream out=Files.newOutputStream(config,java.nio.file.StandardOpenOption.APPEND)) {
            out.write(("#"+"x".repeat(1024*1024)+"\n").getBytes(StandardCharsets.UTF_8));
        }
        try(ServerRuntime runtime=runtime(packages,config,"configuration-limit-data",DEFAULT_INSPECTION_TIMEOUT_MS,null,workerLibraries("configuration-limit-libs"))) {
            Captured response=invoke(servlet(runtime),"GET","/packages/p/configuration/effective",Collections.singletonMap("environment","SIT"),new byte[0]);
            JsonNode diagnostic=ServerRuntime.JSON.readTree(response.body()).path("diagnostics").path(0);
            assertEquals(413,response.status,new String(response.body(),StandardCharsets.UTF_8));
            assertEquals("ATT-RESOURCE-LIMIT",diagnostic.path("code").asText());
            assertEquals("packageConfiguration.maxConfigBytes",diagnostic.path("limitName").asText(),diagnostic.toString());
            assertEquals(1024*1024,diagnostic.path("configuredLimit").asInt());
            assertEquals(1024*1024,diagnostic.path("limit").asInt());
            assertTrue(diagnostic.path("observed").asLong()>diagnostic.path("configuredLimit").asLong());
            assertEquals(diagnostic.path("observed").asLong(),diagnostic.path("actual").asLong());
            assertEquals("SUBMISSION_REJECTED",diagnostic.path("outcome").asText());
            stopInspectionProcesses(runtime);
        }
    }

    @Test void resourcePageSizeOverOneHundredHasStructured400DiagnosticOnRealRoute() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("page-size-packages"));createPackage(packages.resolve("p"));
        try(ServerRuntime runtime=runtime(packages,sharedRuntimeConfig(),"page-size-data",DEFAULT_INSPECTION_TIMEOUT_MS,null,workerLibraries("page-size-libs"))) {
            Map<String,String> parameters=new HashMap<>();parameters.put("type","template");parameters.put("limit","101");
            Captured response=invoke(servlet(runtime),"GET","/packages/p/resources",parameters,new byte[0]);
            JsonNode diagnostic=ServerRuntime.JSON.readTree(response.body()).path("diagnostics").path(0);
            assertEquals(400,response.status);
            assertEquals("ATT-RESOURCE-LIMIT",diagnostic.path("code").asText());
            assertEquals("resourceInspector.maxPageSize",diagnostic.path("limitName").asText());
            assertEquals(100,diagnostic.path("configuredLimit").asInt());
            assertEquals(101,diagnostic.path("observed").asInt());
            assertEquals("SUBMISSION_REJECTED",diagnostic.path("outcome").asText());
        }
    }

    @Test void artifactReadSlotExhaustionNamesItsOwnCapacityOnTheRealArtifactRoute() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("artifact-capacity-packages"));createPackage(packages.resolve("p"));
        try(ServerRuntime runtime=runtime(packages,sharedRuntimeConfig(),"artifact-capacity-data",DEFAULT_INSPECTION_TIMEOUT_MS,null,workerLibraries("artifact-capacity-libs"))) {
            String id="J0000000000000295";Path output=Files.createDirectories(runtime.outputDirectoryForJob(id));
            Files.writeString(output.resolve("case.log"),"approved");
            Job job=new Job(id,"run","p","alice",new WorkerRequest(),new JobEvents(output.getParent().resolve("events.jsonl"),100));
            job.status="PASS";job.exitCode=0;job.finishedAt=Instant.now();runtime.store.insert(job,"{}");
            ArtifactArchive.build(output,runtime.artifactArchivePath(id));
            Files.writeString(runtime.artifactArchivePath(id).resolveSibling("archive-status.json"),"{\"state\":\"READY\"}");
            int acquired=0;while(runtime.acquireArtifactReadSlot())acquired++;
            assertEquals(8,acquired);
            try {
                Captured response=invoke(servlet(runtime),"GET","/jobs/"+id+"/artifacts/view/case.log",Collections.emptyMap(),new byte[0]);
                JsonNode diagnostic=ServerRuntime.JSON.readTree(response.body()).path("diagnostics").path(0);
                assertEquals(503,response.status);
                assertEquals("ATT-SERVER-ARTIFACT-CAPACITY",diagnostic.path("code").asText());
                assertEquals("server.artifacts.readSlots",diagnostic.path("limitName").asText());
                assertEquals("SUBMISSION_REJECTED",diagnostic.path("outcome").asText());
            } finally {for(int index=0;index<acquired;index++)runtime.releaseArtifactReadSlot();}
        }
    }

    @Test void artifactRouteReportsPendingArchivingFailedAndReadyStatesSeparately() throws Exception {
        Path packages=Files.createDirectories(temp.resolve("archive-packages"));
        createPackage(packages.resolve("p"));
        try(ServerRuntime runtime=runtime(packages,sharedRuntimeConfig(),"archive-data",DEFAULT_INSPECTION_TIMEOUT_MS,null,workerLibraries("archive-libs"))) {
            ApiServlet servlet=servlet(runtime);
            assertArchiveState(servlet,runtime,"J0000000000000291","PENDING",false,"ATT-ARCHIVE-NOT-READY",null);
            assertArchiveState(servlet,runtime,"J0000000000000292","ARCHIVING",false,"ATT-ARCHIVE-NOT-READY",null);
            assertArchiveState(servlet,runtime,"J0000000000000293","FAILED",false,"ATT-SERVER-ARCHIVE-UNAVAILABLE","ARCHIVE_FAILED");
            Captured ready=assertArchiveState(servlet,runtime,"J0000000000000294","READY",true,null,null);
            assertEquals(200,ready.status);
            assertEquals("approved",new String(ready.body(),java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    private Captured assertArchiveState(ApiServlet servlet,ServerRuntime runtime,String id,String state,boolean ready,
                                        String expectedCode,String expectedOutcome) throws Exception {
        Path output=Files.createDirectories(runtime.outputDirectoryForJob(id));
        Files.writeString(output.resolve("case.log"),"approved");
        Job job=new Job(id,"run","p","alice",new WorkerRequest(),new JobEvents(output.getParent().resolve("events.jsonl"),100));
        job.status="PASS";job.exitCode=0;job.finishedAt=Instant.now();runtime.store.insert(job,"{}");
        Path status=runtime.artifactArchivePath(id).resolveSibling("archive-status.json");
        if(ready) {
            ArtifactArchive.build(output,runtime.artifactArchivePath(id));
            Files.writeString(status,"{\"state\":\"READY\"}");
        } else if(!"PENDING".equals(state))Files.writeString(status,"{\"state\":\""+state+"\"}");
        Captured result=invoke(servlet,"GET","/jobs/"+id+"/artifacts/view/case.log",Collections.emptyMap(),new byte[0]);
        if(ready)return result;
        JsonNode error=ServerRuntime.JSON.readTree(result.body());
        JsonNode diagnostic=error.path("diagnostics").path(0);
        assertEquals(409,result.status);
        assertEquals(expectedCode,diagnostic.path("code").asText());
        assertEquals(state,diagnostic.path("archiveState").asText());
        if(expectedOutcome==null)assertFalse(diagnostic.has("outcome"));
        else assertEquals(expectedOutcome,diagnostic.path("outcome").asText());
        return result;
    }

    private ServerRuntime runtime(Path packages,Path runtimeConfig,String dataName,int timeout,
                                  ServerRuntime.WorkerProcessLauncher launcher,Path libs) throws Exception {
        return runtime(packages,runtimeConfig,dataName,timeout,launcher,libs,false,false);
    }

    private ServerRuntime runtime(Path packages,Path runtimeConfig,String dataName,int timeout,
                                  ServerRuntime.WorkerProcessLauncher launcher,Path libs,boolean authenticationRequired) throws Exception {
        return runtime(packages,runtimeConfig,dataName,timeout,launcher,libs,authenticationRequired,0,
                ref->System.getenv("ATT_SECRET_"+ref),false);
    }

    private ServerRuntime runtime(Path packages,Path runtimeConfig,String dataName,int timeout,
                                  ServerRuntime.WorkerProcessLauncher launcher,Path libs,boolean authenticationRequired,
                                  int inspectionQueuedLimit) throws Exception {
        return runtime(packages,runtimeConfig,dataName,timeout,launcher,libs,authenticationRequired,
                inspectionQueuedLimit,ref->System.getenv("ATT_SECRET_"+ref),false);
    }

    private ServerRuntime runtime(Path packages,Path runtimeConfig,String dataName,int timeout,
                                  ServerRuntime.WorkerProcessLauncher launcher,Path libs,boolean authenticationRequired,
                                  java.util.function.Function<String,String> secretResolver) throws Exception {
        return runtime(packages,runtimeConfig,dataName,timeout,launcher,libs,authenticationRequired,0,secretResolver,false);
    }

    private ServerRuntime runtime(Path packages,Path runtimeConfig,String dataName,int timeout,
                                  ServerRuntime.WorkerProcessLauncher launcher,Path libs,
                                  boolean authenticationRequired,boolean centralConfigurationEditingEnabled) throws Exception {
        return runtime(packages,runtimeConfig,dataName,timeout,launcher,libs,authenticationRequired,0,
                ref->System.getenv("ATT_SECRET_"+ref),centralConfigurationEditingEnabled);
    }

    private ServerRuntime runtime(Path packages,Path runtimeConfig,String dataName,int timeout,
                                  ServerRuntime.WorkerProcessLauncher launcher,Path libs,boolean authenticationRequired,
                                  int inspectionQueuedLimit,java.util.function.Function<String,String> secretResolver) throws Exception {
        return runtime(packages,runtimeConfig,dataName,timeout,launcher,libs,authenticationRequired,
                inspectionQueuedLimit,secretResolver,false);
    }

    private ServerRuntime runtime(Path packages,Path runtimeConfig,String dataName,int timeout,
                                  ServerRuntime.WorkerProcessLauncher launcher,Path libs,boolean authenticationRequired,
                                  int inspectionQueuedLimit,java.util.function.Function<String,String> secretResolver,
                                  boolean centralConfigurationEditingEnabled) throws Exception {
        return runtime(packages,runtimeConfig,dataName,timeout,launcher,libs,authenticationRequired,
                inspectionQueuedLimit,secretResolver,centralConfigurationEditingEnabled,"");
    }

    private ServerRuntime runtime(Path packages,Path runtimeConfig,String dataName,int timeout,
                                  ServerRuntime.WorkerProcessLauncher launcher,Path libs,boolean authenticationRequired,
                                  int inspectionQueuedLimit,java.util.function.Function<String,String> secretResolver,
                                  boolean centralConfigurationEditingEnabled,String packageConfigurationPolicy) throws Exception {
        return runtime(packages,runtimeConfig,dataName,timeout,launcher,libs,authenticationRequired,inspectionQueuedLimit,
                secretResolver,centralConfigurationEditingEnabled,packageConfigurationPolicy,List.of());
    }

    private ServerRuntime runtime(Path packages,Path runtimeConfig,String dataName,int timeout,
                                  ServerRuntime.WorkerProcessLauncher launcher,Path libs,boolean authenticationRequired,
                                  int inspectionQueuedLimit,java.util.function.Function<String,String> secretResolver,
                                  boolean centralConfigurationEditingEnabled,String packageConfigurationPolicy,
                                  List<String> safePackageConfigPaths) throws Exception {
        Path yaml=temp.resolve(dataName+".yaml");
        StringBuilder entries=new StringBuilder();
        try(java.util.stream.Stream<Path> children=Files.list(packages)) {
            children.filter(Files::isDirectory)
                    .filter(path->path.getFileName().toString().matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}"))
                    .sorted().forEach(path->entries.append("    ").append(path.getFileName())
                    .append(": ").append(ServerRuntimeTestSupport.yaml(path)).append("\n"));
        }
        String config="server:\n  dataDir: "+ServerRuntimeTestSupport.yaml(temp.resolve(dataName))
                +"\n  runtimeConfigPath: "+ServerRuntimeTestSupport.yaml(runtimeConfig)
                +"\n  maxRequestBytes: 1024\n  authenticationRequired: "+authenticationRequired
                +"\n  centralConfigurationEditingEnabled: "+centralConfigurationEditingEnabled
                +(packageConfigurationPolicy==null||packageConfigurationPolicy.isBlank()?"":"\n  packageConfiguration:\n"+packageConfigurationPolicy)
                +"\n  authorization:\n    allowAnonymousOperations: "+(!authenticationRequired)+"\n"
                +"  inspection:\n    enabled: true\n    maxConcurrent: 1\n    queuedLimit: "+inspectionQueuedLimit+"\n    timeoutMs: "+timeout
                +(safePackageConfigPaths==null||safePackageConfigPaths.isEmpty()?"":"\n    safeTextSources:\n      p:\n"+safePackageConfigPaths.stream()
                        .map(path->"        - \""+path.replace("\\","\\\\").replace("\"","\\\"")+"\"\n")
                        .collect(java.util.stream.Collectors.joining()))
                +"\nworkers:\n  maxConcurrent: 1\n  queuedLimit: 0\npackages:\n  allowedRoots:\n    - "+ServerRuntimeTestSupport.yaml(packages)
                +"\n  entries:\n"+entries;
        ServerConfig serverConfig=ServerConfig.load(Files.writeString(yaml,config));
        return new ServerRuntime(serverConfig,libs.toString(),launcher==null?ProcessBuilder::start:launcher,
                java.time.Clock.systemUTC(),(output,archive,validator)->ArtifactArchive.build(output,archive,validator,serverConfig.archiveCompression),
                null,secretResolver);
    }

    private Path createPackage(Path root) throws Exception {
        Files.createDirectories(root.resolve("testcase"));
        Files.createDirectories(root.resolve("templates"));
        Files.writeString(root.resolve("package.yaml"),"schemaVersion: att-package/v1\n");
        return root;
    }

    private static String revisionStoreState(Path sourceRoot) throws Exception {
        Path canonical=sourceRoot.toRealPath();
        String prefix="."+canonical.getFileName()+".att-source-revisions-";
        List<Path> stores;
        try(var entries=Files.list(canonical.getParent())) {
            stores=entries.filter(path->path.getFileName().toString().startsWith(prefix)).toList();
        }
        assertEquals(1,stores.size(),"Expected one registered SourceRevisionStore for "+canonical.getFileName());
        Path store=stores.get(0);
        List<String> revisionIds;
        try(var revisions=Files.list(store.resolve("revisions"))) {
            revisionIds=revisions.map(path->path.getFileName().toString()).sorted().toList();
        }
        return Files.readString(store.resolve("active"))+"\n"+String.join("\n",revisionIds);
    }

    private static Path sourceRevisionActiveFile(Path sourceRoot) throws Exception {
        Path canonical=sourceRoot.toRealPath();
        String prefix="."+canonical.getFileName()+".att-source-revisions-";
        List<Path> stores;
        try(var entries=Files.list(canonical.getParent())) {
            stores=entries.filter(path->path.getFileName().toString().startsWith(prefix)).toList();
        }
        assertEquals(1,stores.size(),"Expected one registered SourceRevisionStore for "+canonical.getFileName());
        return stores.get(0).resolve("active");
    }

    private static boolean configuredPackageMatchesActive(Path sourceRoot) throws Exception {
        Path canonical=sourceRoot.toRealPath();
        String prefix="."+canonical.getFileName()+".att-source-revisions-";
        List<Path> stores;
        try(var entries=Files.list(canonical.getParent())) {
            stores=entries.filter(path->path.getFileName().toString().startsWith(prefix)).toList();
        }
        assertEquals(1,stores.size(),"Expected one registered Package SourceRevisionStore for "+canonical.getFileName());
        Path store=stores.get(0);
        String[] pointer=Files.readString(store.resolve("active")).strip().split("\\t",-1);
        assertTrue(pointer.length>=2&&pointer[1].matches("R[A-F0-9]{32}"),"Active Package source pointer is malformed.");
        Path activeRoot=store.resolve("revisions").resolve(pointer[1]);
        return SourceRevisionStore.treeDigest(ChangeSetPublisher.PACKAGE_SOURCE,canonical)
                .equals(SourceRevisionStore.treeDigest(ChangeSetPublisher.PACKAGE_SOURCE,activeRoot));
    }

    private static Path activePackageRevisionRoot(Path sourceRoot) throws Exception {
        Path canonical=sourceRoot.toRealPath();
        String prefix="."+canonical.getFileName()+".att-source-revisions-";
        List<Path> stores;
        try(var entries=Files.list(canonical.getParent())) {
            stores=entries.filter(path->path.getFileName().toString().startsWith(prefix)).toList();
        }
        assertEquals(1,stores.size(),"Expected one registered Package SourceRevisionStore for "+canonical.getFileName());
        String[] pointer=Files.readString(stores.get(0).resolve("active")).strip().split("\\t",-1);
        assertTrue(pointer.length>=2&&pointer[1].matches("R[A-F0-9]{32}"),"Active Package source pointer is malformed.");
        return stores.get(0).resolve("revisions").resolve(pointer[1]);
    }

    private Path sharedRuntimeConfig() throws Exception {
        return sharedRuntimeConfig("shared-runtime-config");
    }

    private Path sharedRuntimeConfig(String name) throws Exception {
        Path root=Files.createDirectories(temp.resolve(name+"/config"));
        return Files.writeString(root.resolve("config.yaml"),"schemaVersion: att-config/v2.15\nenvironment: SIT\n"
                +"environments:\n  SIT: {}\ntimeoutMs: 10000\ntestcase: {root: testcase}\ntemplates: {root: templates}\n");
    }

    private Path writeTwoTargetRuntimeConfig(Path config, ApiPrometheusFixture fixture) throws Exception {
        Map<String,Object> profile=baseProfile("base","Base profile",List.of(Map.of("id","cpu","title","CPU","unit","percent",
                "kind","gauge","query","up{instance=\"{{instance}}\"}")));
        profile.put("params",Map.of("instance",Map.of("type","promLabelValue","default","sut-a")));
        profile.put("parameters",Map.of("instance","sut-a"));
        profile.put("overridableParams",List.of("instance"));
        return writeSutMetricsConfig(config,
                List.of(prometheusSource("prom","Prometheus",fixture.url(),List.of("alice"),List.of(),List.of(),null,Map.of(),Map.of())),
                List.of(),List.of(),List.of(profile),false);
    }

    private Map<String,Object> prometheusSource(String id,String name,String url,List<String> readers,List<String> roles,
                                                List<String> tenants,String defaultTenant,Map<String,Object> limits,
                                                Map<String,Object> auth) {
        Map<String,Object> source=new LinkedHashMap<>();
        source.put("schemaVersion","att-sut-metrics-source/v1");source.put("id",id);source.put("name",name);source.put("url",url);
        if(!auth.isEmpty())source.put("auth",auth);
        source.put("readers",readers);source.put("readRoles",roles);source.put("allowedTenants",tenants);
        if(defaultTenant!=null)source.put("defaultTenant",defaultTenant);
        if(!limits.isEmpty())source.put("limits",limits);
        return source;
    }

    private Map<String,Object> baseProfile(String id,String name,List<Map<String,Object>> metrics) {
        return new LinkedHashMap<>(Map.of("schemaVersion","att-sut-metrics-profile/v1","id",id,"name",name,
                "kind","base","category","app","metrics",metrics));
    }

    private Map<String,Object> flatProfile(String id,String name,List<String> metricSourceIds,List<Map<String,Object>> targets) {
        return Map.of("schemaVersion","att-sut-metrics-profile/v2","id",id,"name",name,
                "metricSourceIds",metricSourceIds,"groupIds",List.of(),
                "allowedBindings",Map.of("environments",List.of("SIT"),"targets",targets,"tenants",List.of(),"parameters",Map.of()),
                "budgets",Map.of("maxFetches",4,"maxObservations",512,"maxArtifactBytes",1048576));
    }

    private SutMetricsService.BusinessCallContext businessCallContext(ServerRuntime runtime,Path packageRoot) throws Exception {
        byte[] configBytes=Files.readAllBytes(runtime.config.runtimeConfigPath);
        byte[] digest=java.security.MessageDigest.getInstance("SHA-256").digest(configBytes);
        StringBuilder runtimeRevision=new StringBuilder(64);
        for(byte value:digest)runtimeRevision.append(String.format(java.util.Locale.ROOT,"%02x",value&255));
        Path configRoot=ServerConfig.runtimeConfigRoot(runtime.config.runtimeConfigPath);
        att.config.FrameworkConfig framework=new att.config.FrameworkConfigLoader().load(
                runtime.config.runtimeConfigPath,configRoot,packageRoot,"SIT");
        return new SutMetricsService.BusinessCallContext("p",packageRoot,runtime.config.runtimeConfigPath,configRoot,"SIT",
                "a".repeat(64),runtimeRevision.toString(),Set.of(),List.of(),framework);
    }

    private Path writeSutMetricsConfig(Path config,List<Map<String,Object>> sources,List<Map<String,Object>> metricSources,
                                       List<Map<String,Object>> groups,List<Map<String,Object>> profiles,
                                       boolean includeOrdersDbHelper) throws Exception {
        Path configDirectory=config.getParent();
        String environment=includeOrdersDbHelper?"    dbhelpers: [config/dbhelpers/sit/orders.yaml]\n":"    {}\n";
        StringBuilder text=new StringBuilder("schemaVersion: att-config/v2.14\nenvironment: SIT\nenvironments:\n  SIT:\n")
                .append(environment).append("  UAT: {}\ntimeoutMs: 10000\ntestcase: {root: testcase}\ntemplates: {root: templates}\nsutMetrics:\n");
        appendYamlItems(text,"dataSources",sources);
        appendYamlItems(text,"metricSources",metricSources);
        appendYamlItems(text,"groups",groups);
        appendYamlItems(text,"profiles",profiles);
        Files.createDirectories(configDirectory);
        if(includeOrdersDbHelper) {
            Path helper=Files.createDirectories(configDirectory.resolve("dbhelpers/sit")).resolve("orders.yaml");
            Files.writeString(helper,sharedDbHelper("SUT Metrics API test helper"));
        }
        return Files.writeString(config,text.toString());
    }

    private void appendYamlItems(StringBuilder text,String name,List<Map<String,Object>> items) throws Exception {
        text.append("  ").append(name).append(":");
        if(items.isEmpty()) {text.append(" []\n");return;}
        text.append('\n');
        for(Map<String,Object> item:items)
            text.append("    - ").append(ServerRuntime.JSON.writeValueAsString(item)).append('\n');
    }

    private static String sharedDbHelper(String description) {
        return "schemaVersion: att-dbhelper/v2.6\nid: orders\nname: Orders\ndescription: " + description + "\n"
                + "connection:\n  url: 'jdbc:postgresql://localhost/orders'\n  username: test\n  password: test\n"
                + "  driverClass: org.postgresql.Driver\n  readOnly: false\n  isolation: readCommitted\n"
                + "  properties: {sslMode: disable}\nstatement: {timeoutSeconds: 30}\n"
                + "transaction: {scope: case, onEnd: rollback}\nevidence: {sql: full, parameters: masked}\n";
    }

    private Path workerLibraries(String name) throws Exception {
        Path libs=Files.createDirectory(temp.resolve(name));
        ServerRuntimeTestSupport.addModuleJar(libs,"att-worker",Path.of("att-worker/target/classes"));
        ServerRuntimeTestSupport.addModuleJar(libs,"att-engine",Path.of("att-engine/target/classes"));
        ServerRuntimeTestSupport.addModuleJar(libs,"att-server-api",Path.of("att-server-api/target/classes"));
        ServerRuntimeTestSupport.addModuleJar(libs,"att-security",Path.of("att-security/target/classes"));
        ServerRuntimeTestSupport.addWorkerClasspathJars(libs);
        return libs;
    }

    private ServerRuntime runtimeWithDisabledSourceBrowsing(Path packages,Path runtimeConfig,String dataName,Path libs) throws Exception {
        Path packageRoot=packages.resolve("p");
        Path javaBin=Path.of(System.getProperty("java.home"),"bin",
                System.getProperty("os.name","").toLowerCase().contains("win")?"java.exe":"java");
        String config="server:\n  dataDir: "+ServerRuntimeTestSupport.yaml(temp.resolve(dataName))
                +"\n  runtimeConfigPath: "+ServerRuntimeTestSupport.yaml(runtimeConfig)
                +"\n  javaExecutable: "+ServerRuntimeTestSupport.yaml(javaBin)
                +"\n  maxRequestBytes: 1024\n  authenticationRequired: true\n"
                +"  authorization:\n    allowAnonymousOperations: false\n"
                +"  inspection:\n    enabled: true\n    maxConcurrent: 1\n    queuedLimit: 2\n"
                +"    timeoutMs: "+DEFAULT_INSPECTION_TIMEOUT_MS+"\n    heapMaxMb: 256\n"
                +"    sourceBrowsing:\n      enabled: false\n"
                +"workers:\n  maxConcurrent: 1\n  queuedLimit: 0\n"
                +"packages:\n  allowedRoots:\n    - "+ServerRuntimeTestSupport.yaml(packages)
                +"\n  entries:\n    p: "+ServerRuntimeTestSupport.yaml(packageRoot)+"\n";
        Path serverConfigFile=Files.writeString(temp.resolve(dataName+".yaml"),config);
        return new ServerRuntime(ServerConfig.load(serverConfigFile),libs.toString());
    }

    private JsonNode postRelativeFileDebugDraft(ApiServlet servlet) throws Exception {
        com.fasterxml.jackson.databind.node.ObjectNode request=ServerRuntime.JSON.createObjectNode();
        request.put("packageId","p");
        request.set("target",ServerRuntime.JSON.createObjectNode().put("type","template").put("id","FORM"));
        com.fasterxml.jackson.databind.node.ObjectNode debugInput=ServerRuntime.JSON.createObjectNode();
        debugInput.put("schemaVersion","att-debug/v1.2");
        debugInput.set("inputs",ServerRuntime.JSON.createObjectNode().put("fixtureId","LIVE-SELECTED-DEFAULT"));
        request.set("input",debugInput);
        Captured response=invoke(servlet,"POST","/drafts/debug",Collections.emptyMap(),
                ServerRuntime.JSON.writeValueAsBytes(request));
        JsonNode draft=ServerRuntime.JSON.readTree(response.body());
        assertEquals(201,response.status,draft.toString());
        return draft;
    }

    private JsonNode assertValidatedNonDispatchableDebugDraft(JsonNode draft) {
        JsonNode approval=draft.path("liveSourceApproval");
        assertEquals("validated",approval.path("status").asText(),approval.toString());
        assertFalse(approval.path("dispatchable").asBoolean(true),approval.toString());
        JsonNode identity=approval.path("identity");
        assertTrue(identity.path("sourceDigest").asText().matches("[a-f0-9]{64}"),identity.toString());
        assertTrue(identity.path("definitionDigest").asText().matches("[a-f0-9]{64}"),identity.toString());
        assertTrue(identity.path("executionFingerprint").asText().matches("[a-f0-9]{64}"),identity.toString());
        assertEquals("alice",identity.path("principal").asText(),"The approval owner must come from the authenticated request identity");
        return identity;
    }

    private void assertNoJobsOrSchedules(ServerRuntime runtime) throws Exception {
        assertTrue(runtime.store.jobIds(10).isEmpty(),"Draft validation must not create a Job");
        assertTrue(runtime.store.schedules().isEmpty(),"Draft validation must not create a Schedule");
    }

    private ApiServlet servlet(ServerRuntime runtime) throws Exception {
        ServletContext context=proxy(ServletContext.class,(self,method,args)->{
            if("getAttribute".equals(method.getName()))return runtime;
            return defaultValue(method.getReturnType());
        });
        ServletConfig config=proxy(ServletConfig.class,(self,method,args)->"getServletContext".equals(method.getName())?context:defaultValue(method.getReturnType()));
        ApiServlet servlet=new ApiServlet();servlet.init(config);return servlet;
    }

    private Captured invoke(ApiServlet servlet,String method,String path,Map<String,String> parameters,byte[] body) throws Exception {
        return invokeAs(servlet,method,path,parameters,body,"alice",null);
    }

    private Captured invokeAs(ApiServlet servlet,String login,String method,String path,
                              Map<String,String> parameters,byte[] body) throws Exception {
        return invokeAs(servlet,method,path,parameters,body,login,null,false);
    }

    private Captured invokeAs(ApiServlet servlet,String method,String path,Map<String,String> parameters,byte[] body,String actor) throws Exception {
        return invokeAs(servlet,method,path,parameters,body,actor,null,false);
    }

    private Captured invokeAsAdmin(ApiServlet servlet,String login,String method,String path,
                                   Map<String,String> parameters,byte[] body) throws Exception {
        return invokeAs(servlet,method,path,parameters,body,login,null,true);
    }

    private Captured invokeAs(ApiServlet servlet,String login,String method,String path,Map<String,String> parameters,
                              byte[] body,boolean admin) throws Exception {
        return invokeAs(servlet,method,path,parameters,body,login,null,admin);
    }

    private Captured invokeAs(ApiServlet servlet,String method,String path,Map<String,String> parameters,byte[] body,
                              String login,Set<String> roles) throws Exception {
        return invokeAs(servlet,method,path,parameters,body,login,roles,false);
    }

    private Captured invokeAs(ApiServlet servlet,String method,String path,Map<String,String> parameters,byte[] body,
                              String login,Set<String> roles,boolean admin) throws Exception {
        return invokeAsContentType(servlet,method,path,parameters,body,login,roles,admin,"application/json");
    }

    private Captured invokeAsContentType(ApiServlet servlet,String method,String path,Map<String,String> parameters,
                                         byte[] body,String login,Set<String> roles,boolean admin,String contentType) throws Exception {
        return invokeAsCaptured(servlet,method,path,parameters,body,login,roles,admin,contentType,new Captured());
    }

    private Captured invokeAsCaptured(ApiServlet servlet,String method,String path,Map<String,String> parameters,
                                      byte[] body,String login,Set<String> roles,boolean admin,String contentType,
                                      Captured response) throws Exception {
        ServletContext context=servlet.getServletContext();
        HttpServletRequest request=proxy(HttpServletRequest.class,(self,called,args)->{
            switch(called.getName()) {
                case "getServletContext": return context;
                case "getAttribute": return AuthService.IDENTITY.equals(args[0])?login:null;
                case "getMethod": return method;
                case "getPathInfo": return path;
                case "getContextPath": return "";
                case "getParameter": return parameters.get(args[0]);
                case "getHeader": return "X-Request-ID".equals(args[0])?"limits-test":null;
                case "getContentType": return contentType;
                case "getUserPrincipal": return login==null?null:(Principal)()->login;
                case "isUserInRole": return roles!=null?roles.contains(args[0])
                        :admin?runtimeAdminRole(servlet,args[0]):runtimeRole(servlet,args[0]);
                case "getInputStream":
                    assertNotNull(body,"The request body must remain unread");
                    return input(body);
                case "getRemoteAddr": return "127.0.0.1";
                default: return defaultValue(called.getReturnType());
            }
        });
        HttpServletResponse httpResponse=proxy(HttpServletResponse.class,(self,called,args)->{
            if("setStatus".equals(called.getName()))response.status=(Integer)args[0];
            if("getOutputStream".equals(called.getName()))return response.stream;
            if("setHeader".equals(called.getName()))response.headers.put(String.valueOf(args[0]),String.valueOf(args[1]));
            if("setContentType".equals(called.getName()))response.headers.put("Content-Type",String.valueOf(args[0]));
            return defaultValue(called.getReturnType());
        });
        servlet.service(request,httpResponse);
        return response;
    }

    private boolean runtimeRole(ApiServlet servlet,Object role) {
        try {
            Field field=ApiServlet.class.getDeclaredField("runtime");field.setAccessible(true);
            ServerRuntime runtime=(ServerRuntime)field.get(servlet);
            return runtime.config.authorization.userRole.equals(role);
        } catch(Exception failure){throw new IllegalStateException(failure);}
    }

    private boolean runtimeAdminRole(ApiServlet servlet,Object role) {
        try {
            Field field=ApiServlet.class.getDeclaredField("runtime");field.setAccessible(true);
            ServerRuntime runtime=(ServerRuntime)field.get(servlet);
            return runtime.config.authorization.adminRole.equals(role);
        } catch(Exception failure){throw new IllegalStateException(failure);}
    }

    private static ServletInputStream input(byte[] body) {
        InputStream input=new ByteArrayInputStream(body);
        return new ServletInputStream() {
            @Override public int read() throws java.io.IOException {return input.read();}
            @Override public boolean isFinished() {try{return input.available()==0;}catch(Exception unavailable){return true;}}
            @Override public boolean isReady(){return true;}
            @Override public void setReadListener(ReadListener listener) { }
        };
    }

    private static Semaphore semaphore(ServerRuntime runtime,String fieldName) throws Exception {
        Field field=ServerRuntime.class.getDeclaredField(fieldName);field.setAccessible(true);return (Semaphore)field.get(runtime);
    }

    @SuppressWarnings("unchecked")
    private static long packageRefreshEpoch(ServerRuntime runtime,String packageId) throws Exception {
        Field field=ServerRuntime.class.getDeclaredField("packageLiveInspectionCacheEpochs");field.setAccessible(true);
        Map<String,java.util.concurrent.atomic.AtomicLong> epochs=(Map<String,java.util.concurrent.atomic.AtomicLong>)field.get(runtime);
        java.util.concurrent.atomic.AtomicLong epoch=epochs.get(packageId);
        return epoch==null?0:epoch.get();
    }

    private static java.util.List<?> inspectionWorkers(ServerRuntime runtime) throws Exception {
        Field field=ServerRuntime.class.getDeclaredField("inspectionWorkerPool");field.setAccessible(true);
        return (java.util.List<?>)field.get(runtime);
    }

    private static ReentrantLock inspectionWorkerLock(ServerRuntime runtime) throws Exception {
        Object worker=inspectionWorkers(runtime).get(0);Field field=worker.getClass().getDeclaredField("lock");field.setAccessible(true);
        return (ReentrantLock)field.get(worker);
    }

    private static java.util.concurrent.ThreadPoolExecutor validationExecutor(ServerRuntime runtime) throws Exception {
        Field field=ServerRuntime.class.getDeclaredField("validationExecutor");field.setAccessible(true);
        return (java.util.concurrent.ThreadPoolExecutor)field.get(runtime);
    }

    private static void stopInspectionProcesses(ServerRuntime runtime) throws Exception {
        for(Object worker:inspectionWorkers(runtime)) {
            Field processField=worker.getClass().getDeclaredField("process");processField.setAccessible(true);
            Process process=(Process)processField.get(worker);
            if(process!=null&&process.isAlive()) {
                process.destroyForcibly();
                process.waitFor();
            }
        }
    }

    private static boolean isWindows(){return System.getProperty("os.name","").toLowerCase().contains("win");}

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
        final ByteArrayOutputStream output=new ByteArrayOutputStream();
        final Map<String,String> headers=new HashMap<String,String>();
        int status=200;
        private final CountDownLatch writeStarted,allowWrite;
        private final AtomicInteger writes=new AtomicInteger();
        Captured(){this(null,null);}
        Captured(CountDownLatch writeStarted,CountDownLatch allowWrite) {
            this.writeStarted=writeStarted;this.allowWrite=allowWrite;
        }
        private void waitForWriteGate() throws java.io.IOException {
            if(writeStarted==null||writes.getAndIncrement()!=0)return;
            writeStarted.countDown();
            try {
                if(!allowWrite.await(10,TimeUnit.SECONDS))throw new java.io.IOException("Timed out waiting for the test response gate");
            } catch(InterruptedException interrupted) {Thread.currentThread().interrupt();throw new java.io.IOException(interrupted);}
        }
        final ServletOutputStream stream=new ServletOutputStream() {
            @Override public boolean isReady(){return true;}
            @Override public void setWriteListener(WriteListener listener) { }
            @Override public void write(int value) throws java.io.IOException {waitForWriteGate();output.write(value);}
            @Override public void write(byte[] bytes,int offset,int length) throws java.io.IOException {waitForWriteGate();output.write(bytes,offset,length);}
        };
        byte[] body(){return output.toByteArray();}
        String bodyText(){return new String(body(),StandardCharsets.UTF_8);}
    }

    private static final class ApiPrometheusFixture implements AutoCloseable {
        final AtomicInteger requests=new AtomicInteger();
        final AtomicReference<String> tenant=new AtomicReference<>(),query=new AtomicReference<>(),authorization=new AtomicReference<>();
        private final HttpServer server;
        private final ExecutorService executor=Executors.newCachedThreadPool();
        private final long delayMs;
        private final int responseBytes;
        private final Double rangeValue;
        private final String unavailableInstance;
        ApiPrometheusFixture(long delayMs,int responseBytes) throws Exception {
            this(delayMs,responseBytes,null,null);
        }
        ApiPrometheusFixture(long delayMs,int responseBytes,double rangeValue) throws Exception {
            this(delayMs,responseBytes,Double.valueOf(rangeValue),null);
        }
        ApiPrometheusFixture(long delayMs,int responseBytes,double rangeValue,String unavailableInstance) throws Exception {
            this(delayMs,responseBytes,Double.valueOf(rangeValue),unavailableInstance);
        }
        private ApiPrometheusFixture(long delayMs,int responseBytes,Double rangeValue,String unavailableInstance) throws Exception {
            this.delayMs=delayMs;this.responseBytes=responseBytes;this.rangeValue=rangeValue;this.unavailableInstance=unavailableInstance;
            server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.setExecutor(executor);
            server.createContext("/api/v1/query_range",this::respond);server.start();
        }
        String url(){return "http://127.0.0.1:"+server.getAddress().getPort();}
        private void respond(HttpExchange exchange) {
            requests.incrementAndGet();tenant.set(exchange.getRequestHeaders().getFirst("X-Scope-OrgID"));
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            String raw=exchange.getRequestURI().getRawQuery();
            query.set(java.util.Arrays.stream(raw.split("&")).filter(part->part.startsWith("query="))
                    .map(part->java.net.URLDecoder.decode(part.substring("query=".length()),StandardCharsets.UTF_8)).findFirst().orElse(""));
            try {
                if(delayMs>0)Thread.sleep(delayMs);
                long timestamp=Instant.now().getEpochSecond()-1;
                String queryText=queryParameter(raw,"query");
                if(unavailableInstance!=null&&queryText.contains(unavailableInstance)) {
                    exchange.sendResponseHeaders(503,-1);
                    return;
                }
                byte[] body;
                if(responseBytes>0)body=new byte[responseBytes];
                else if(rangeValue!=null) {
                    String startText=queryParameter(raw,"start"),endText=queryParameter(raw,"end"),stepText=queryParameter(raw,"step");
                    long start=Instant.parse(startText).getEpochSecond(),end=Instant.parse(endText).getEpochSecond();
                    long step=Long.parseLong(stepText.substring(0,stepText.length()-1));
                    String instance=queryText.contains("sut-a")?"sut-a":"sut-b";
                    double value="sut-a".equals(instance)?rangeValue:90.0;
                    StringBuilder values=new StringBuilder();
                    for(long at=start;at<=end;at+=step) {
                        if(values.length()>0)values.append(',');
                        values.append('[').append(at).append(",\"").append(value).append("\"]");
                    }
                    body=("{\"status\":\"success\",\"data\":{\"resultType\":\"matrix\",\"result\":[{\"metric\":{\"instance\":\""+instance+"\"},\"values\":["
                            +values+"]}]}}").getBytes(StandardCharsets.UTF_8);
                } else body=("{\"status\":\"success\",\"data\":{\"resultType\":\"matrix\",\"result\":[{\"metric\":{\"instance\":\"sut-1\"},\"values\":[["
                        +timestamp+",\"1.0\"]]}]}}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,body.length);
                exchange.getResponseBody().write(body);
            } catch(Exception ignored) { }
            finally {exchange.close();}
        }
        private static String queryParameter(String raw,String name) {
            return java.util.Arrays.stream(raw.split("&")).filter(part->part.startsWith(name+"="))
                    .map(part->java.net.URLDecoder.decode(part.substring(name.length()+1),StandardCharsets.UTF_8))
                    .findFirst().orElseThrow();
        }
        @Override public void close(){server.stop(0);executor.shutdownNow();}
    }
}
