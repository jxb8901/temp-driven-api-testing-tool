package att.server;

import com.fasterxml.jackson.databind.JsonNode;
import att.server.api.WorkerRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

/** Unified RUN cases. A separate class so Surefire can run them on their own JVM. */
class ServerRuntimeUnifiedRunTest {
    @TempDir Path temp;

    @Test void unifiedRunExecutesAllTargetsAndFreezesCaseSelectionsAcrossEnvironments() throws Exception {
        Path root=Files.createDirectories(temp.resolve("unified-package"));
        Files.createDirectories(root.resolve("testcase"));
        Files.createDirectories(root.resolve("templates/SIMPLE"));Files.createDirectories(root.resolve("templates/BAD"));Files.createDirectories(root.resolve("templates/flows/simple"));
        Path javaBin=Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name","").toLowerCase().contains("win")?"java.exe":"java");
        Path runtimeConfig=temp.resolve("unified-runtime/config/config.yaml");Files.createDirectories(runtimeConfig.getParent());
        Files.writeString(runtimeConfig,"schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments: {SIT: {}, UAT: {}}\ntemplates: {root: templates}\ntestcase: {root: testcase}\n");

        Files.writeString(Files.createDirectories(root.resolve("tools")).resolve("version.yaml"),
                "schemaVersion: att-tool/v1\nid: version\nname: Version\ndescription: Local runtime version\n"
                +"command: ["+ServerRuntimeTestSupport.yaml(javaBin)+", '-version']\nstdoutFormat: text\narguments: {}\n");
        Files.writeString(root.resolve("templates/SIMPLE/template.yaml"),"schemaVersion: att-template/v3.6\nname: SIMPLE\ndescription: Unified RUN fixture\nactions:\n  show: {type: log, message: once}\n");
        Files.writeString(root.resolve("templates/BAD/template.yaml"),"schemaVersion: att-template/v3.6\nname: BAD\ndescription: Failed Case fixture\nactions:\n  check: {type: assert, assert: '#{1 == 2}'}\n");
        Files.writeString(root.resolve("templates/flows/simple/flow.yaml"),"schemaVersion: att-flow/v3.6\nid: simple.flow.v1\nname: Simple flow\ndescription: Unified RUN flow\nactions:\n  show: {type: log, message: once}\n");
        Path workbook=root.resolve("testcase/cases.xlsx");
        try(var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook();var out=Files.newOutputStream(workbook)) {
            var sheet=book.createSheet("Cases");String[] columns={"ID","Tags","Template"};var header=sheet.createRow(0);
            for(int i=0;i<columns.length;i++)header.createCell(i).setCellValue(columns[i]);
            for(int i=1;i<=2;i++){var row=sheet.createRow(i);row.createCell(0).setCellValue("C"+i);row.createCell(1).setCellValue(i==1?"smoke":"slow");row.createCell(2).setCellValue("name: "+(i==1?"SIMPLE":"BAD"));}
            book.write(out);
        }
        Files.writeString(root.resolve("testcase/cases.yaml"),"schemaVersion: att-sidecar/v2.2\nid: cases\nexcel:\n  sheet: default=Cases\n  caseId: ID\n  tags: Tags\nstages:\n  - key: main\n    template: Template\n    required: true\n");
        new att.api.DefaultAttService().snapshot(new att.api.SnapshotRequest(root,runtimeConfig,"SIT",List.of(workbook),null,java.util.Set.of(),false));
        Path server=temp.resolve("unified-server.yaml");
        Files.writeString(server,"server:\n  runtimeConfigPath: "+ServerRuntimeTestSupport.yaml(runtimeConfig)+"\n  dataDir: "+ServerRuntimeTestSupport.yaml(temp.resolve("unified-data"))+"\n  javaExecutable: "+ServerRuntimeTestSupport.yaml(javaBin)+"\n  auth: {mode: local}\n  inspection:\n    enabled: true\n    timeoutMs: 30000\n  scheduling:\n    enabled: true\nworkers:\n  maxConcurrent: 1\n  queuedLimit: 2\npackages:\n  allowedRoots: ["+ServerRuntimeTestSupport.yaml(root)+"]\n  entries:\n    p: "+ServerRuntimeTestSupport.yaml(root)+"\n");
        Path libs=Files.createDirectory(temp.resolve("unified-libs"));
        for(String module:List.of("att-worker","att-engine","att-server-api","att-security"))ServerRuntimeTestSupport.addModuleJar(libs,module,Path.of(module+"/target/classes"));
        ServerRuntimeTestSupport.addWorkerClasspathJars(libs);
        try(ServerRuntime runtime=new ServerRuntime(ServerConfig.load(server),libs.toString(),false)) {
            runtime.store.createAuthUser("alice","Alice","unused","USER","csrf");
            runtime.store.createAuthUser("legacy-admin","Legacy administrator","unused","ADMIN","csrf");
            for(String environment:List.of("SIT","UAT"))for(String type:List.of("case","template","flow","tool")) {
                var body=ServerRuntime.JSON.createObjectNode();body.put("schemaVersion",RunDefinition.VERSION);body.put("executionType","run");body.put("packageId","p");body.put("environment",environment);
                String id=switch(type){case "case"->"cases.default.C1";case "template"->"SIMPLE";case "flow"->"simple.flow.v1";default->"version";};
                body.set("target",ServerRuntime.JSON.valueToTree(Map.of("type",type,"id",id)));if(!"case".equals(type))body.set("input",ServerRuntime.JSON.createObjectNode());
                body.set("options",ServerRuntime.JSON.valueToTree(Map.of("debug","UAT".equals(environment))));
                Map<String,Object> draft;
                try {draft=runtime.createRunDraft(body,"alice");}catch(Exception failure){throw new AssertionError(environment+" "+type+" "+runtime.inspectResource("p","list",type,null,null,100,null,"alice"),failure);}
                String draftId=String.valueOf(draft.get("draftId"));
                assertThrows(ServerRuntime.NotFoundException.class,()->runtime.getRunDraft(draftId,"bob"));
                LoadSchedule scheduled=runtime.createLoadSchedule(ServerRuntime.JSON.valueToTree(Map.of("name",environment+" "+type,
                        "packageId","p","environment",environment,"executionType","run","draftId",draftId,
                        "timezone","UTC","cron","0 2 * * *","enabled",false)),"alice");
                boolean migratedLegacyAdmin="SIT".equals(environment)&&"case".equals(type);
                if(migratedLegacyAdmin) {
                    scheduled.createdBy="legacy-admin";scheduled.executionPrincipal=null;
                    scheduled.executionIdentityMigratedFrom=null;runtime.store.saveSchedule(scheduled);
                    if(ServerBuildInfo.GIT_COMMIT!=null&&!ServerBuildInfo.GIT_COMMIT.isBlank()
                            &&!"unknown".equalsIgnoreCase(ServerBuildInfo.GIT_COMMIT.trim())) {
                        LiveSourceReplayProvenance accepted=LiveSourceReplayProvenance.parse(scheduled.liveSourceProvenance);
                        assertNotNull(accepted,"A validated schedule must retain live-source provenance on identified builds");
                        String current=LiveSourceIdentity.sourceDigest("p",root,ServerConfig.runtimeConfigRoot(runtimeConfig),
                                runtimeConfig,accepted.packageLogicalPaths,accepted.configLogicalPaths);
                        assertEquals(accepted.sourceDigest,current,
                                "Schedule provenance must retain the approved live modes after immutable snapshot capture");
                    } else assertNull(scheduled.liveSourceProvenance,
                            "Schedule replay provenance is unavailable on builds without a commit identity");
                }
                Map<String,Object> occurrence=runtime.triggerLoadSchedule(scheduled.id,"alice");
                if(migratedLegacyAdmin) {
                    LoadSchedule migrated=runtime.loadSchedule(scheduled.id);
                    assertEquals("legacy-admin",migrated.createdBy,"Keep the original creator for audit");
                    assertEquals("alice",migrated.executionPrincipal);
                    assertEquals("legacy-admin",migrated.executionIdentityMigratedFrom);
                    assertEquals("alice",migrated.executionIdentityMigratedBy);
                    assertNotNull(migrated.executionIdentityMigratedAt);
                    assertEquals("submitted",occurrence.get("status"),"The authorized legacy-owner trigger must reach admission: "+occurrence);
                    String url="jdbc:h2:file:"+temp.resolve("unified-data/db/att-server").toString().replace('\\','/')+";DB_CLOSE_ON_EXIT=FALSE;AUTO_SERVER=FALSE";
                    try(var connection=java.sql.DriverManager.getConnection(url,"sa","");var audit=connection.prepareStatement(
                            "SELECT COUNT(*) FROM audit WHERE principal=? AND action=? AND outcome=?")) {
                        audit.setString(1,"alice");audit.setString(2,"SCHEDULE_IDENTITY_MIGRATE");audit.setString(3,"LEGACY_ADMIN_TO_USER");
                        try(var rows=audit.executeQuery()){assertTrue(rows.next());assertEquals(1,rows.getInt(1));}
                        try(var execution=connection.prepareStatement("SELECT COUNT(*) FROM audit WHERE principal=? AND action=? AND outcome=?")) {
                            execution.setString(1,"alice");execution.setString(2,"SCHEDULE_EXECUTE");execution.setString(3,"ACCEPTED");
                            try(var rows=execution.executeQuery()){assertTrue(rows.next());assertEquals(1,rows.getInt(1));}
                        }
                    }
                }
                Map<String,Object> scheduledResult=ServerRuntimeTestSupport.awaitUnifiedJob(runtime,String.valueOf(occurrence.get("jobId")));
                assertEquals("PASS",((Map<?,?>)scheduledResult.get("job")).get("status"),environment+" scheduled "+type+" "+scheduledResult);
                assertEquals("alice",((Map<?,?>)scheduledResult.get("job")).get("principal"));
                runtime.deleteLoadSchedule(scheduled.id,"alice");
                Map<String,Object> accepted=runtime.submitRunDraft(ServerRuntime.JSON.valueToTree(Map.of("packageId","p","draftId",draftId)),"alice","alice");
                Map<String,Object> result=ServerRuntimeTestSupport.awaitUnifiedJob(runtime,String.valueOf(accepted.get("jobId")));
                assertEquals("PASS",((Map<?,?>)result.get("job")).get("status"),environment+" "+type+" "+result);
                assertEquals("run",((Map<?,?>)result.get("job")).get("executionType"));
                assertTrue(runtime.events(String.valueOf(accepted.get("jobId"))).after(0).stream().anyMatch(event->"result".equals(event.get("event"))));
                assertThrows(ServerRuntime.NotFoundException.class,()->runtime.submitRunDraft(ServerRuntime.JSON.valueToTree(Map.of("packageId","p","draftId",draftId)),"alice","alice"));
            }
            var selection=ServerRuntime.JSON.readTree("{\"schemaVersion\":\"att-execution/v1\",\"executionType\":\"run\",\"packageId\":\"p\",\"selection\":{\"all\":true,\"tags\":[\"smoke\"]}}");
            Map<String,Object> draft=runtime.createRunDraft(selection,"alice");assertEquals(List.of("cases.default.C1"),draft.get("selectedCaseIds"));
            var all=ServerRuntime.JSON.readTree("{\"schemaVersion\":\"att-execution/v1\",\"executionType\":\"run\",\"packageId\":\"p\",\"selection\":{\"all\":true}}");
            for(Map<String,Object> filters:List.<Map<String,Object>>of(Map.of("suiteDirectory","testcase","tags",List.of("smoke")),Map.of("suites",List.of("testcase/cases.xlsx"),"caseIds",List.of("cases.default.C1","cases.default.C2"),"excludeTags",List.of("slow")))) {
                var filtered=all.deepCopy();((com.fasterxml.jackson.databind.node.ObjectNode)filtered).set("selection",ServerRuntime.JSON.valueToTree(filters));
                assertEquals(List.of("cases.default.C1"),runtime.createRunDraft(filtered,"filters").get("selectedCaseIds"));
            }
            var unknown=all.deepCopy();((com.fasterxml.jackson.databind.node.ObjectNode)unknown).set("selection",ServerRuntime.JSON.valueToTree(Map.of("caseIds",List.of("cases.default.C1","cases.default.MISSING"))));
            assertThrows(ServerRuntime.DraftValidationException.class,()->runtime.createRunDraft(unknown,"unknown"));
            Map<String,Object> allDraft=runtime.createRunDraft(all,"alice");
            Map<String,Object> accepted=runtime.submitRunDraft(ServerRuntime.JSON.valueToTree(Map.of("packageId","p","draftId",allDraft.get("draftId"))),"alice","alice");
            Map<String,Object> allResult=ServerRuntimeTestSupport.awaitUnifiedJob(runtime,String.valueOf(accepted.get("jobId")));
            assertEquals("FAIL",((Map<?,?>)allResult.get("job")).get("status"),allResult.toString());
            String completedJobId=String.valueOf(accepted.get("jobId"));
            Path completedOutput=temp.resolve("unified-data").resolve("jobs").resolve(completedJobId).resolve("output");
            awaitArchivedOutput(runtime,completedJobId,completedOutput);
            assertTrue(runtime.archiveEntry(completedJobId,"latest-run.yaml").length>0,allResult.toString());
            var rerun=(com.fasterxml.jackson.databind.node.ObjectNode)all.deepCopy();rerun.set("selection",ServerRuntime.JSON.valueToTree(Map.of("rerunFailed",true)));
            Map<String,Object> failed=runtime.createRunDraft(rerun,"alice");assertEquals(List.of("cases.default.C2"),failed.get("selectedCaseIds"));
            Map<String,Object> stale=runtime.createRunDraft(selection,"alice");
            Files.writeString(root.resolve("templates/SIMPLE/template.yaml"),"\n# package changed\n",java.nio.file.StandardOpenOption.APPEND);
            assertThrows(ServerRuntime.StaleDraftException.class,()->runtime.submitRunDraft(ServerRuntime.JSON.valueToTree(Map.of("packageId","p","draftId",stale.get("draftId"))),"alice","alice"));

            var debugInput=ServerRuntime.JSON.createObjectNode();debugInput.put("packageId","p");
            debugInput.set("target",ServerRuntime.JSON.valueToTree(Map.of("type","template","id","SIMPLE")));
            debugInput.set("input",ServerRuntime.JSON.valueToTree(Map.of("schemaVersion","att-debug/v1.2","inputs",Map.of())));
            for(int i=0;i<ServerRuntime.MAX_DRAFTS_PER_PRINCIPAL-1;i++)runtime.createDebugDraft(debugInput,"quota-boundary");
            var resourceRun=ServerRuntime.JSON.createObjectNode();resourceRun.put("schemaVersion",RunDefinition.VERSION);resourceRun.put("executionType","run");resourceRun.put("packageId","p");
            resourceRun.set("target",ServerRuntime.JSON.valueToTree(Map.of("type","template","id","SIMPLE")));
            resourceRun.set("input",ServerRuntime.JSON.createObjectNode());resourceRun.set("options",ServerRuntime.JSON.valueToTree(Map.of("debug",false)));
            Map<String,Object> oneSlotRun=runtime.createRunDraft(resourceRun,"quota-boundary");
            assertThrows(ServerRuntime.DraftCapacityException.class,()->runtime.createDebugDraft(debugInput,"quota-boundary"));
            Map<String,Object> oneSlotAccepted=runtime.submitRunDraft(ServerRuntime.JSON.valueToTree(Map.of("packageId","p","draftId",oneSlotRun.get("draftId"))),"quota-boundary","quota-boundary");
            assertEquals("PASS",((Map<?,?>)ServerRuntimeTestSupport.awaitUnifiedJob(runtime,String.valueOf(oneSlotAccepted.get("jobId"))).get("job")).get("status"));
            assertDoesNotThrow(()->runtime.createDebugDraft(debugInput,"quota-boundary"),"A resource RUN draft must occupy and release one quota slot");
        }
    }

    @Test void runApprovalRejectsChangedLiveCaseSelectionAgainstLegacyPreview() throws Exception {
        workbookApproval(false,false);
    }

    @Test void submitValidatedWorkbookUsesJobOwnedCaptureAndRejectsChangedDraft() throws Exception {
        workbookApproval(false,true);
    }

    @Test void managedAllowlistedCaseRunUsesDurableOwnerAndCleansAfterVerifiedPass() throws Exception {
        workbookApproval(false,true,true);
    }

    @Test void managedAllowlistedQueuedCancelReleasesWithoutStartingAWorker() throws Exception {
        workbookApproval(false,true,true,true);
    }

    @Test void managedCaseSubmitRetriesLostAcknowledgementAfterH2Commit() throws Exception {
        workbookApproval(false,true,true,false,"after-h2-commit-before-ack");
    }

    @Test void managedCaseSubmitTerminalizesAfterOwnedH2BeforeWorkerEnvelopeFailure() throws Exception {
        workbookApproval(false,true,true,false,"before-worker-envelope");
    }

    @Test void managedCaseSubmitTerminalizesAfterOwnedH2BeforeEnqueueFailure() throws Exception {
        workbookApproval(false,true,true,false,"before-worker-enqueue");
    }

    @Test void managedCaseSubmitKeepsPendingTreeWhenPeriodicCleanupRunsBeforeH2() throws Exception {
        Path allowed=Files.createDirectories(temp.resolve("admission-race-packages"));
        Path root=Files.createDirectories(allowed.resolve("p"));
        Files.createDirectories(root.resolve("testcase"));
        Files.createDirectories(root.resolve("templates/SIMPLE"));
        Path runtimeConfig=Files.createDirectories(temp.resolve("admission-race-runtime/config")).resolve("config.yaml");
        Files.writeString(runtimeConfig,"schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments: {SIT: {}}\n"
                +"templates: {root: templates}\ntestcase: {root: testcase}\n");
        Files.writeString(root.resolve("templates/SIMPLE/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: SIMPLE\ndescription: Admission race fixture\n"
                        +"actions:\n  show: {type: log, message: once}\n");
        Path workbook=root.resolve("testcase/cases.xlsx");
        writeCaseWorkbook(workbook,List.of("C1"));
        Files.writeString(root.resolve("testcase/cases.yaml"),
                "schemaVersion: att-sidecar/v2.2\nid: cases\nexcel:\n  sheet: default=Cases\n"
                        +"  caseId: ID\n  tags: Tags\nstages:\n  - key: main\n    template: Template\n    required: true\n");
        new att.api.DefaultAttService().snapshot(new att.api.SnapshotRequest(root,runtimeConfig,"SIT",
                List.of(workbook),null,java.util.Set.of(),false));
        Path javaBin=Path.of(System.getProperty("java.home"),"bin",
                System.getProperty("os.name","").toLowerCase().contains("win")?"java.exe":"java");
        Path data=temp.resolve("admission-race-data");
        Path server=temp.resolve("admission-race-server.yaml");
        Files.writeString(server,"server:\n  runtimeConfigPath: "+ServerRuntimeTestSupport.yaml(runtimeConfig)
                +"\n  dataDir: "+ServerRuntimeTestSupport.yaml(data)
                +"\n  javaExecutable: "+ServerRuntimeTestSupport.yaml(javaBin)
                +"\n  auth: {mode: local}\n  inspection: {enabled: true, timeoutMs: 30000}\n"
                +"  scheduling: {enabled: true}\n"
                +"  managedSourceDispatch: {enabled: true, packageIds: [p]}\n"
                +"workers: {maxConcurrent: 1, queuedLimit: 2}\n"
                +"packages:\n  allowedRoots: ["+ServerRuntimeTestSupport.yaml(allowed)+"]\n"
                +"  entries: {p: "+ServerRuntimeTestSupport.yaml(root)+"}\n");
        Path libs=Files.createDirectory(temp.resolve("admission-race-libs"));
        for(String module:List.of("att-worker","att-engine","att-server-api","att-security"))
            ServerRuntimeTestSupport.addModuleJar(libs,module,Path.of(module+"/target/classes"));
        ServerRuntimeTestSupport.addWorkerClasspathJars(libs);

        CountDownLatch beforeH2=new CountDownLatch(1);
        CountDownLatch releaseAdmission=new CountDownLatch(1);
        try(ServerRuntime runtime=new ServerRuntime(ServerConfig.load(server),libs.toString());
                AutoCloseable release=releaseAdmission::countDown) {
            runtime.store.createAuthUser("alice","Alice","unused","USER","csrf");
            assertTrue(ServerBuildInfo.GIT_COMMIT.matches("[a-f0-9]{40}"),
                    "The managed admission identity must contain the exact tested build commit");
            JsonNode definition=ServerRuntime.JSON.readTree("{\"schemaVersion\":\"att-execution/v1\","
                    +"\"executionType\":\"run\",\"packageId\":\"p\",\"selection\":{\"caseIds\":[\"cases.default.C1\"]}}");
            Map<String,Object> draft=runtime.createRunDraft(definition,"alice");
            assertEquals("validated",ServerRuntime.JSON.valueToTree(draft).at("/liveSourceApproval/status").asText());
            runtime.managedCaseSubmitProbe=(stage,jobId)->{
                if(!"before-h2-ownership".equals(stage))return;
                beforeH2.countDown();
                if(!releaseAdmission.await(30,TimeUnit.SECONDS))
                    throw new java.io.IOException("Timed out waiting to release managed admission before H2 commit");
            };
            var body=ServerRuntime.JSON.valueToTree(Map.of("packageId","p","draftId",draft.get("draftId")));
            FutureTask<Map<String,Object>> submit=new FutureTask<>(()->runtime.submitRunDraft(body,"alice","alice"));
            Thread admission=new Thread(submit,"managed-admission-race");
            admission.start();
            assertTrue(beforeH2.await(30,TimeUnit.SECONDS),
                    "Managed admission must reach the pre-H2 checkpoint");
            assertTrue(runtime.store.jobIds(10).isEmpty(),
                    "The latch must hold admission before the durable Job row exists");
            Path managed=data.resolve("managed-sources/managed");
            Path metadata=data.resolve("managed-sources/metadata");
            List<Path> pendingTrees;
            try(var entries=Files.list(managed)) {
                pendingTrees=entries.filter(path->Files.isDirectory(path,java.nio.file.LinkOption.NOFOLLOW_LINKS)).toList();
            }
            assertEquals(1,pendingTrees.size(),"Promotion must publish exactly one pending managed tree");
            Path pendingTree=pendingTrees.get(0);
            Path pendingManifest=metadata.resolve(pendingTree.getFileName()+".json");
            assertTrue(Files.isRegularFile(pendingManifest,java.nio.file.LinkOption.NOFOLLOW_LINKS));
            runtime.reconcileManagedSourceCleanup();
            assertTrue(Files.isDirectory(pendingTree,java.nio.file.LinkOption.NOFOLLOW_LINKS),
                    "Periodic cleanup must not remove a live pre-H2 managed tree");
            assertTrue(Files.isRegularFile(pendingManifest,java.nio.file.LinkOption.NOFOLLOW_LINKS),
                    "Periodic cleanup must not remove a live pre-H2 recovery record");
            assertTrue(runtime.store.jobIds(10).isEmpty());
            releaseAdmission.countDown();
            Map<String,Object> accepted=submit.get(30,TimeUnit.SECONDS);
            String jobId=String.valueOf(accepted.get("jobId"));
            Map<String,Object> result=ServerRuntimeTestSupport.awaitUnifiedJob(runtime,jobId);
            assertEquals("PASS",((Map<?,?>)result.get("job")).get("status"),result.toString());
        }
    }

    private void workbookApproval(boolean admit,boolean submit) throws Exception {
        workbookApproval(admit,submit,false);
    }

    private void workbookApproval(boolean admit,boolean submit,boolean managedDispatch) throws Exception {
        workbookApproval(admit,submit,managedDispatch,false);
    }

    private void workbookApproval(boolean admit,boolean submit,boolean managedDispatch,
                                  boolean queuedCancellation) throws Exception {
        workbookApproval(admit,submit,managedDispatch,queuedCancellation,null);
    }

    private void workbookApproval(boolean admit,boolean submit,boolean managedDispatch,
                                  boolean queuedCancellation,String managedSubmitFaultStage) throws Exception {
        Path allowed=Files.createDirectories(temp.resolve("run-divergence-packages"));
        Path root=Files.createDirectories(allowed.resolve("p"));
        Files.createDirectories(root.resolve("testcase"));Files.createDirectories(root.resolve("templates/SIMPLE"));
        Path runtimeConfig=Files.createDirectories(temp.resolve("run-divergence-runtime/config")).resolve("config.yaml");
        Files.writeString(runtimeConfig,"schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments: {SIT: {}}\n"
                +"templates: {root: templates}\ntestcase: {root: testcase}\n");
        Files.writeString(root.resolve("templates/SIMPLE/template.yaml"),"schemaVersion: att-template/v3.6\nname: SIMPLE\n"
                +"description: RUN divergence fixture\nactions:\n  show: {type: log, message: once}\n");
        if(queuedCancellation)
            Files.writeString(Files.createDirectories(root.resolve("templates/flows/simple")).resolve("flow.yaml"),
                    "schemaVersion: att-flow/v3.6\nid: simple.flow.v1\nname: Queue cancellation fixture\n"
                            +"description: Holds the worker slot while a managed Case is cancelled in queue\nactions:\n"
                            +"  show: {type: log, message: once}\n");
        if(queuedCancellation)
            Files.writeString(root.resolve("templates/flows/simple/debug.yaml"),
                    "schemaVersion: att-debug/v1.2\ninputs: {}\n");
        Path workbook=root.resolve("testcase/cases.xlsx");
        if(managedDispatch) {
            Files.writeString(Files.createDirectories(root.resolve("templates/BAD")).resolve("template.yaml"),
                    "schemaVersion: att-template/v3.6\nname: BAD\ndescription: Failed managed Case fixture\n"
                            +"actions:\n  check: {type: assert, assert: '#{1 == 2}'}\n");
            writeCaseWorkbookTemplates(workbook,Map.of("C1","name: SIMPLE","C2","name: BAD"));
        } else writeCaseWorkbook(workbook,List.of("C1"));
        Files.writeString(root.resolve("testcase/cases.yaml"),"schemaVersion: att-sidecar/v2.2\nid: cases\nexcel:\n"
                +"  sheet: default=Cases\n  caseId: ID\n  tags: Tags\nstages:\n  - key: main\n    template: Template\n    required: true\n");
        new att.api.DefaultAttService().snapshot(new att.api.SnapshotRequest(root,runtimeConfig,"SIT",
                List.of(workbook),null,java.util.Set.of(),false));
        Path javaBin=Path.of(System.getProperty("java.home"),"bin",
                System.getProperty("os.name","").toLowerCase().contains("win")?"java.exe":"java");
        Path data=temp.resolve("run-divergence-data");
        Path server=temp.resolve("run-divergence-server.yaml");
        Files.writeString(server,"server:\n  runtimeConfigPath: "+ServerRuntimeTestSupport.yaml(runtimeConfig)
                +"\n  dataDir: "+ServerRuntimeTestSupport.yaml(data)
                +"\n  javaExecutable: "+ServerRuntimeTestSupport.yaml(javaBin)
                +"\n  auth: {mode: local}\n  inspection: {enabled: true, timeoutMs: 30000}\n"
                +"  scheduling: {enabled: true}\n"
                +(managedDispatch?"  managedSourceDispatch: {enabled: true, packageIds: [p]}\n":"")
                +"workers: {maxConcurrent: 1, queuedLimit: 2}\n"
                +"packages:\n  allowedRoots: ["+ServerRuntimeTestSupport.yaml(allowed)+"]\n"
                +"  entries: {p: "+ServerRuntimeTestSupport.yaml(root)+"}\n");
        Path libs=Files.createDirectory(temp.resolve("run-divergence-libs"));
        for(String module:List.of("att-worker","att-engine","att-server-api","att-security"))
            ServerRuntimeTestSupport.addModuleJar(libs,module,Path.of(module+"/target/classes"));
        ServerRuntimeTestSupport.addWorkerClasspathJars(libs);

        CountDownLatch firstWorkerLaunchEntered=new CountDownLatch(1),releaseFirstWorkerLaunch=new CountDownLatch(1);
        CountDownLatch firstArtifactPublishEntered=new CountDownLatch(1),releaseFirstArtifactPublish=new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean countFixtureLaunches=new java.util.concurrent.atomic.AtomicBoolean();
        AtomicInteger workerLaunchAttempts=new AtomicInteger();
        AtomicBoolean managedSubmitFaultInjected=new AtomicBoolean();
        AtomicInteger artifactPublishAttempts=new AtomicInteger();
        ServerRuntime.WorkerProcessLauncher processLauncher=(queuedCancellation||managedSubmitFaultStage!=null)?builder->{
            // Count actual WorkerMain launches so the queue-cancel assertion measures dispatch.
            boolean workerMain=builder.command().stream().anyMatch("att.worker.WorkerMain"::equals);
            int fixtureAttempt=countFixtureLaunches.get()&&workerMain?workerLaunchAttempts.incrementAndGet():0;
            if(queuedCancellation&&fixtureAttempt==1) {
                firstWorkerLaunchEntered.countDown();
                try {
                    if(!releaseFirstWorkerLaunch.await(30,TimeUnit.SECONDS))
                        throw new java.io.IOException("Timed out waiting to release the fixture Worker launch");
                } catch(InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new java.io.IOException("Interrupted while holding the fixture Worker launch",interrupted);
                }
            }
            return builder.start();
        }:null;
        ServerRuntime.ArtifactPublisher artifactPublisher=queuedCancellation?(output,archive,validator)->{
            if(artifactPublishAttempts.getAndIncrement()==0) {
                firstArtifactPublishEntered.countDown();
                try {
                    if(!releaseFirstArtifactPublish.await(30,TimeUnit.SECONDS))
                        throw new java.io.IOException("Timed out waiting to release the fixture artifact publication");
                } catch(InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new java.io.IOException("Interrupted while holding the fixture artifact publication",interrupted);
                }
            }
            return ArtifactArchive.build(output,archive,validator);
        }:(output,archive,validator)->ArtifactArchive.build(output,archive,validator);
        ServerRuntime opened=processLauncher==null
                ?new ServerRuntime(ServerConfig.load(server),libs.toString())
                :new ServerRuntime(ServerConfig.load(server),libs.toString(),processLauncher,
                        Clock.systemUTC(),artifactPublisher);
        try(ServerRuntime runtime=opened;
                AutoCloseable releaseFixtureLatches=()->{
                    releaseFirstWorkerLaunch.countDown();
                    releaseFirstArtifactPublish.countDown();
                }) {
            runtime.store.createAuthUser("alice","Alice","unused","USER","csrf");
            if(managedDispatch)try(var stores=Files.newDirectoryStream(allowed,".p.att-source-revisions-*")) {
                assertFalse(stores.iterator().hasNext(),"Startup should leave a fresh managed Package live-only");
            }
            JsonNode definition=managedDispatch
                    ?ServerRuntime.JSON.readTree("{\"schemaVersion\":\"att-execution/v1\","
                            +"\"executionType\":\"run\",\"packageId\":\"p\",\"selection\":{\"caseIds\":[\"cases.default.C1\"]}}")
                    :ServerRuntime.JSON.readTree("{\"schemaVersion\":\"att-execution/v1\","
                            +"\"executionType\":\"run\",\"packageId\":\"p\",\"selection\":{\"all\":true}}");
            if(managedDispatch) {
                var fresh=runtime.createRunDraft(definition,"alice");
                assertEquals("validated",ServerRuntime.JSON.valueToTree(fresh).at("/liveSourceApproval/status").asText());
                try(var stores=Files.newDirectoryStream(allowed,".p.att-source-revisions-*")) {
                    assertFalse(stores.iterator().hasNext(),"Fresh Validate must not create a Package revision store");
                }
            }
            // Exercise the still-supported legacy reader separately from managed Validate.
            Path legacyPin=runtime.packageRoot("p");
            assertEquals(managedDispatch?2:1,countWorkbookCases(legacyPin.resolve("testcase/cases.xlsx")));
            Path pointer=sourceRevisionStore(root).resolve("active");
            String beforeValidation=Files.readString(pointer);
            if(managedDispatch)Files.writeString(root.resolve("templates/SIMPLE/template.yaml"),
                    "# live preview edit\n",java.nio.file.StandardOpenOption.APPEND);
            var approvedDraft=runtime.createRunDraft(definition,"alice");
            JsonNode live=ServerRuntime.JSON.valueToTree(approvedDraft.get("liveSourceApproval"));
            assertEquals("validated",live.path("status").asText(),live.toString());
            assertEquals(Boolean.FALSE,live.get("dispatchable").booleanValue());
            JsonNode retained=ServerRuntime.JSON.readTree("""
                    {"schemaVersion":"att-execution/v1","executionType":"run","packageId":"p",
                     "environment":"SIT","selection":{"caseIds":["cases.default.C1"]},"options":{"debug":false}}
                    """);
            assertEquals(LiveSourceIdentity.definitionDigest(retained),live.at("/identity/definitionDigest").asText());
            assertTrue(runtime.store.jobIds(10).isEmpty());
            if(submit) {
                assertFalse(live.has("casePlans"));
                var body=ServerRuntime.JSON.valueToTree(Map.of("packageId","p","draftId",approvedDraft.get("draftId")));
                if(managedDispatch) {
                    Path snapshots=data.resolve("job-source-closures/snapshots");
                    Path leases=data.resolve("job-source-closures/leases");
                    Path packageExecutions=sourceRevisionStore(root).resolve("executions");
                    long legacyZipCount=countMatchingFiles(snapshots,"*.zip");
                    long legacyLeaseCount=countMatchingFiles(leases,"*.json");
                    long legacyExecutionSnapshotCount=countMatchingFiles(packageExecutions,"R*");
                    assertEquals(beforeValidation,Files.readString(pointer));
                    var acceptedInput=runtime.managedCaseInput((String)approvedDraft.get("draftId"),"alice","p");
                    var selection=new att.server.api.WorkerRequest();
                    selection.command="run";selection.caseIds=List.of("cases.default.C1");
                    selection.expectedExecutionRevisionDigest=acceptedInput.spec().revision();
                    var selectedConfig=runtime.managedCaseConfiguration(acceptedInput,"SIT",
                            ServerRuntime.JSON.convertValue(approvedDraft.get("configuration"),Map.class),acceptedInput.spec().revision());
                    assertEquals(runtimeConfig.toRealPath(),selectedConfig.workerConfigPath);
                    try(var proof=runtime.managedCaseProvenance(acceptedInput,selectedConfig.evidence,selection)) {
                        acceptedInput.spec().withSourceProvenance(proof.view());
                        assertEquals(acceptedInput.approval().packageLogicalPaths(),proof.packageLogicalPaths);
                        assertEquals(acceptedInput.approval().configLogicalPaths(),proof.configLogicalPaths);
                        assertEquals(acceptedInput.plans(),ServerRuntime.CasePlans.from(proof.compiledFilePlans));
                    }
                    assertEquals(beforeValidation,Files.readString(pointer));
                    assertTrue(ServerBuildInfo.GIT_COMMIT.matches("[a-f0-9]{40}"),
                            "The managed admission identity must contain the exact tested build commit");
                    if(managedSubmitFaultStage!=null) {
                        runtime.managedCaseSubmitProbe=(stage,jobId)->{
                            if(managedSubmitFaultStage.equals(stage)&&managedSubmitFaultInjected.compareAndSet(false,true))
                                throw new java.io.IOException("Synthetic managed submit failure at "+stage);
                        };
                        countFixtureLaunches.set(true);
                    }
                    if(queuedCancellation) {
                        // Draft creation itself starts an inspection Worker through the same
                        // launcher. Arm the fixture only after that preflight is complete so
                        // this latch holds the submitted legacy RUN in the sole worker slot.
                        countFixtureLaunches.set(true);
                        Map<String,Object> legacyAccepted=runtime.submit("run",ServerRuntime.JSON.valueToTree(Map.of(
                                "packageId","p","environment","SIT",
                                "target",Map.of("type","flow","id","simple.flow.v1"))),"alice");
                        String legacyJobId=String.valueOf(legacyAccepted.get("jobId"));
                        assertTrue(firstWorkerLaunchEntered.await(20,TimeUnit.SECONDS),
                                "The first legacy Worker must hold the only active slot");
                        legacyZipCount=countMatchingFiles(snapshots,"*.zip");
                        legacyLeaseCount=countMatchingFiles(leases,"*.json");
                        legacyExecutionSnapshotCount=countMatchingFiles(packageExecutions,"R*");
                        String approvedDraftId=String.valueOf(approvedDraft.get("draftId"));
                        assertNotNull(runtime.getRunDraft(approvedDraftId,"alice"),
                                "A legacy pointer refresh must not delete the current live-approved Case draft");
                        assertNotNull(runtime.managedCaseInput(approvedDraftId,"alice","p"),
                                "Managed admission must re-verify the retained live approval after legacy refresh");

                        Map<String,Object> queued=runtime.submitRunDraft(body,"alice","alice");
                        String queuedJobId=String.valueOf(queued.get("jobId"));
                        assertEquals("QUEUED",queued.get("status"));
                        assertEquals("CANCELLED",runtime.cancel(queuedJobId,"alice"));
                        assertTrue(firstArtifactPublishEntered.await(20,TimeUnit.SECONDS),
                                "The cancelled Job's terminal artifact publication must start");
                        releaseFirstArtifactPublish.countDown();

                        JobStore.TerminalReleaseReceipt receipt=null;
                        long releaseDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
                        while(System.nanoTime()<releaseDeadline) {
                            receipt=runtime.store.terminalRunReleaseReceipt(queuedJobId);
                            if(receipt!=null&&runtime.store.sourceOwnership(queuedJobId).state()
                                    ==JobSourceSnapshotOwnership.LookupState.RELEASED)break;
                            Thread.sleep(20);
                        }
                        assertNotNull(receipt,"A cancelled queued owner must reach durable terminal cleanup");
                        assertEquals(JobSourceSnapshotOwnership.LookupState.RELEASED,
                            runtime.store.sourceOwnership(queuedJobId).state(),
                            "the terminal receipt must release the exact durable source owner");
                        assertEquals("CANCELLED",receipt.status());
                        assertEquals(JobStore.TerminalReleaseReason.NEVER_DISPATCHED,receipt.reason());
                        String handle=receipt.binding().source().handle();
                        assertFalse(Files.exists(data.resolve("managed-sources/managed").resolve(handle),
                                java.nio.file.LinkOption.NOFOLLOW_LINKS));
                        assertFalse(Files.exists(data.resolve("managed-sources/metadata").resolve(handle+".json"),
                                java.nio.file.LinkOption.NOFOLLOW_LINKS));
                        assertFalse(runtime.store.workerQuarantined(queuedJobId),
                                "A provably never-dispatched queue cancellation is not process uncertainty");
                        Map<String,Object> changedAfterApproval=runtime.createRunDraft(definition,"alice");
                        JsonNode changedBody=ServerRuntime.JSON.valueToTree(Map.of(
                                "packageId","p","draftId",changedAfterApproval.get("draftId")));
                        int jobsBeforeChangedAdmission=runtime.store.jobIds(10).size();
                        Files.writeString(root.resolve("templates/SIMPLE/template.yaml"),
                                "# changed after Validate\n",java.nio.file.StandardOpenOption.APPEND);
                        assertThrows(ServerRuntime.StaleDraftException.class,
                                ()->runtime.submitRunDraft(changedBody,"alice","alice"),
                                "A real source edit after Validate must still reject managed admission");
                        assertEquals(jobsBeforeChangedAdmission,runtime.store.jobIds(10).size(),
                                "A stale live approval must not create a Job");
                        assertEquals(1,workerLaunchAttempts.get(),
                                "The cancelled managed Job must not reach the Worker launcher");
                        assertEquals(legacyZipCount,countMatchingFiles(snapshots,"*.zip"),
                                "The managed queue cancellation must not create a legacy Worker ZIP");
                        assertEquals(legacyLeaseCount,countMatchingFiles(leases,"*.json"),
                                "The managed queue cancellation must not create a legacy source lease");
                        assertEquals(legacyExecutionSnapshotCount,countMatchingFiles(packageExecutions,"R*"),
                                "The managed queue cancellation must not create a persistent Package execution snapshot");

                        releaseFirstWorkerLaunch.countDown();
                        Map<String,Object> legacyResult=ServerRuntimeTestSupport.awaitUnifiedJob(runtime,legacyJobId);
                        assertEquals("PASS",((Map<?,?>)legacyResult.get("job")).get("status"),legacyResult.toString());
                        assertEquals(1,workerLaunchAttempts.get(),
                                "the cancelled managed Job must still not launch after the worker slot opens");
                        return;
                    }
                    Map<String,Object> accepted;
                    if("after-h2-commit-before-ack".equals(managedSubmitFaultStage)) {
                        accepted=runtime.submitRunDraft(body,"alice","alice");
                        assertTrue(managedSubmitFaultInjected.get(),
                                "The synthetic lost acknowledgement must occur after the durable H2 binding");
                    } else if(managedSubmitFaultStage!=null) {
                        assertThrows(java.io.IOException.class,()->runtime.submitRunDraft(body,"alice","alice"));
                        assertTrue(managedSubmitFaultInjected.get(),"The requested submit checkpoint must be reached");
                        assertEquals(0,workerLaunchAttempts.get(),"A failed managed admission must never launch a Worker");
                        List<String> failedIds=runtime.store.jobIds(10);
                        assertEquals(1,failedIds.size(),"The committed owner must remain attached to one terminal Job");
                        String failedId=failedIds.get(0);
                        assertEquals("ERROR",runtime.store.get(failedId).get("status"));
                        JobStore.TerminalReleaseReceipt failedReceipt=null;
                        long failedReleaseDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
                        while(System.nanoTime()<failedReleaseDeadline) {
                            failedReceipt=runtime.store.terminalRunReleaseReceipt(failedId);
                            if(failedReceipt!=null&&runtime.store.sourceOwnership(failedId).state()
                                    ==JobSourceSnapshotOwnership.LookupState.RELEASED
                                    &&!Files.exists(data.resolve("managed-sources/managed")
                                            .resolve(failedReceipt.binding().source().handle()),
                                            java.nio.file.LinkOption.NOFOLLOW_LINKS)
                                    &&!Files.exists(data.resolve("managed-sources/metadata")
                                            .resolve(failedReceipt.binding().source().handle()+".json"),
                                            java.nio.file.LinkOption.NOFOLLOW_LINKS))break;
                            Thread.sleep(20);
                        }
                        assertNotNull(failedReceipt,"A durably bound but unqueued Job must terminalize and release safely");
                        assertEquals("ERROR",failedReceipt.status());
                        assertEquals(JobStore.TerminalReleaseReason.NEVER_DISPATCHED,failedReceipt.reason());
                        assertEquals(JobSourceSnapshotOwnership.LookupState.RELEASED,
                                runtime.store.sourceOwnership(failedId).state());
                        assertEquals(0,workerLaunchAttempts.get(),"Admission fault injection must remain before Worker dispatch");
                        awaitArchivedOutput(runtime,failedId,data.resolve("jobs").resolve(failedId).resolve("output"));
                        return;
                    } else {
                        accepted=runtime.submitRunDraft(body,"alice","alice");
                    }
                    String jobId=String.valueOf(accepted.get("jobId"));
                    Map<String,Object> result=ServerRuntimeTestSupport.awaitUnifiedJob(runtime,jobId);
                    assertEquals("PASS",((Map<?,?>)result.get("job")).get("status"),result.toString());
                    assertTrue(runtime.events(jobId).after(0).stream().anyMatch(event->"result".equals(event.get("event"))),
                            "The user-facing Case RUN must deliver its Worker result");
                    // Release follows artifact finalization and the deferred release
                    // retry, so poll for the durable receipt and exact cleanup.
                    JobStore.SuccessfulRunReleaseReceipt receipt=null;
                    long releaseDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
                    while(System.nanoTime()<releaseDeadline) {
                        receipt=runtime.store.successfulRunReleaseReceipt(jobId);
                        if(receipt!=null
                                &&runtime.store.sourceOwnership(jobId).state()
                                        ==JobSourceSnapshotOwnership.LookupState.RELEASED
                                &&!Files.exists(data.resolve("managed-sources/managed")
                                        .resolve(receipt.binding().source().handle()),
                                        java.nio.file.LinkOption.NOFOLLOW_LINKS)
                                &&!Files.exists(data.resolve("managed-sources/metadata")
                                        .resolve(receipt.binding().source().handle()+".json"),
                                        java.nio.file.LinkOption.NOFOLLOW_LINKS))break;
                        Thread.sleep(20);
                    }
                    assertNotNull(receipt,"Only a verified PASS with durable finalization may release this owner");
                    assertEquals(jobId,receipt.binding().jobId());
                    String handle=receipt.binding().source().handle();
                    assertEquals(JobSourceSnapshotOwnership.LookupState.RELEASED,runtime.store.sourceOwnership(jobId).state());
                    assertFalse(runtime.managedSourceMayDispatch(jobId),"Released ownership must never dispatch again");
                    assertFalse(Files.exists(data.resolve("managed-sources/managed").resolve(handle),
                            java.nio.file.LinkOption.NOFOLLOW_LINKS),"The exact owned tree must be removed after its verified exit");
                    assertFalse(Files.exists(data.resolve("managed-sources/metadata").resolve(handle+".json"),
                            java.nio.file.LinkOption.NOFOLLOW_LINKS),"The exact release manifest must be removed after its verified exit");
                    assertEquals(0,countMatchingFiles(data.resolve("managed-sources/staging"),"*"),
                            "Managed staging must be empty after admission returns");
                    assertEquals(legacyZipCount,countMatchingFiles(snapshots,"*.zip"),
                            "Managed RUN must not create another legacy Worker ZIP");
                    assertEquals(legacyLeaseCount,countMatchingFiles(leases,"*.json"),
                            "Managed RUN must not create another legacy source lease");
                    assertEquals(legacyExecutionSnapshotCount,countMatchingFiles(packageExecutions,"R*"),
                            "Managed RUN must not create a persistent Package execution snapshot");
                    assertThrows(att.server.api.source.SourceManagementContracts.StaleSourceException.class,
                            ()->runtime.sourceSnapshotForOwner(JobSourceClosureStore.JOB_OWNER_PREFIX+jobId),
                            "The managed Job must not retain a legacy source owner");
                    assertEquals(managedDispatch?2:1,countWorkbookCases(legacyPin.resolve("testcase/cases.xlsx")),
                            "The preexisting legacy-readable Package snapshot remains available");
                    awaitArchivedOutput(runtime,jobId,data.resolve("jobs").resolve(jobId).resolve("output"));
                    assertTrue(runtime.archiveEntry(jobId,"latest-run.yaml").length>0,
                            "The completed Case result remains readable after source cleanup");

                    JsonNode failedDefinition=ServerRuntime.JSON.readTree("{\"schemaVersion\":\"att-execution/v1\","
                            +"\"executionType\":\"run\",\"packageId\":\"p\",\"selection\":{\"caseIds\":[\"cases.default.C2\"]}}");
                    Map<String,Object> failedDraft=runtime.createRunDraft(failedDefinition,"alice");
                    Map<String,Object> failedAccepted=runtime.submitRunDraft(ServerRuntime.JSON.valueToTree(
                            Map.of("packageId","p","draftId",failedDraft.get("draftId"))),"alice","alice");
                    String failedJobId=String.valueOf(failedAccepted.get("jobId"));
                    Map<String,Object> failedResult=ServerRuntimeTestSupport.awaitUnifiedJob(runtime,failedJobId);
                    assertEquals("FAIL",((Map<?,?>)failedResult.get("job")).get("status"),failedResult.toString());
                    JobStore.TerminalReleaseReceipt failedReceipt=null;
                    long failedReleaseDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
                    while(System.nanoTime()<failedReleaseDeadline) {
                        failedReceipt=runtime.store.terminalRunReleaseReceipt(failedJobId);
                        if(failedReceipt!=null&&runtime.store.sourceOwnership(failedJobId).state()
                                ==JobSourceSnapshotOwnership.LookupState.RELEASED
                                &&!Files.exists(data.resolve("managed-sources/managed")
                                        .resolve(failedReceipt.binding().source().handle()),
                                        java.nio.file.LinkOption.NOFOLLOW_LINKS)
                                &&!Files.exists(data.resolve("managed-sources/metadata")
                                        .resolve(failedReceipt.binding().source().handle()+".json"),
                                        java.nio.file.LinkOption.NOFOLLOW_LINKS))break;
                        Thread.sleep(20);
                    }
                    assertNotNull(failedReceipt,"A completed failing Case must keep its result and release only after verified exit");
                    assertEquals("FAIL",failedReceipt.status());
                    assertEquals(JobStore.TerminalReleaseReason.WORKER_RESULT,failedReceipt.reason());
                    String failedHandle=failedReceipt.binding().source().handle();
                    assertEquals(JobSourceSnapshotOwnership.LookupState.RELEASED,
                            runtime.store.sourceOwnership(failedJobId).state());
                    assertFalse(Files.exists(data.resolve("managed-sources/managed").resolve(failedHandle),
                            java.nio.file.LinkOption.NOFOLLOW_LINKS));
                    assertFalse(Files.exists(data.resolve("managed-sources/metadata").resolve(failedHandle+".json"),
                            java.nio.file.LinkOption.NOFOLLOW_LINKS));
                    assertEquals(legacyZipCount,countMatchingFiles(snapshots,"*.zip"));
                    assertEquals(legacyLeaseCount,countMatchingFiles(leases,"*.json"));
                    awaitArchivedOutput(runtime,failedJobId,data.resolve("jobs").resolve(failedJobId).resolve("output"));
                    assertTrue(runtime.archiveEntry(failedJobId,"latest-run.yaml").length>0,
                            "The failing Case result remains readable after source cleanup");
                    return;
                }
                Path snapshots=data.resolve("job-source-closures/snapshots");
                Path leases=data.resolve("job-source-closures/leases");
                Path packageExecutions=sourceRevisionStore(root).resolve("executions");
                long legacyZipCount=countMatchingFiles(snapshots,"*.zip");
                long legacyLeaseCount=countMatchingFiles(leases,"*.json");
                long legacyExecutionSnapshotCount=countMatchingFiles(packageExecutions,"R*");
                assertEquals(beforeValidation,Files.readString(pointer));
                Map<String,Object> accepted=runtime.submitRunDraft(body,"alice","alice");
                String jobId=String.valueOf(accepted.get("jobId"));
                Job job=runtime.jobs.get(jobId);
                assertNotNull(job);
                assertEquals(WorkerRequest.JOB_OWNED_SOURCE_PROTOCOL,job.request.protocolVersion);
                assertNotNull(job.request.sourceSnapshotDirectory);
                assertNull(job.request.sourceSnapshotArchiveSha256);
                assertEquals(jobId,job.request.jobId);
                assertEquals(data.resolve("jobs").resolve(jobId).resolve("source").toRealPath(),
                        Path.of(job.request.sourceSnapshotDirectory).toRealPath());
                assertEquals(data.resolve("jobs").resolve(jobId).resolve("output").toRealPath(),
                        Path.of(job.request.outputDirectory).toRealPath());
                Path jobsDirectory=data.resolve("jobs").toRealPath();
                Path jobDirectory=jobsDirectory.resolve(jobId);
                Path sourceDirectory=jobDirectory.resolve("source");
                Path outputDirectory=jobDirectory.resolve("output");
                assertEquals(jobsDirectory,Path.of(job.request.sourceSnapshotDirectory).getParent().getParent());
                assertEquals(jobId,Path.of(job.request.sourceSnapshotDirectory).getParent().getFileName().toString());
                assertEquals(outputDirectory,Path.of(job.request.outputDirectory));
                assertTrue(Files.isDirectory(jobsDirectory,java.nio.file.LinkOption.NOFOLLOW_LINKS));
                assertFalse(Files.isSymbolicLink(jobsDirectory));
                assertTrue(Files.isDirectory(jobDirectory,java.nio.file.LinkOption.NOFOLLOW_LINKS));
                assertFalse(Files.isSymbolicLink(jobDirectory));
                assertTrue(Files.isDirectory(sourceDirectory,java.nio.file.LinkOption.NOFOLLOW_LINKS));
                assertFalse(Files.isSymbolicLink(sourceDirectory));
                assertTrue(Files.isDirectory(outputDirectory,java.nio.file.LinkOption.NOFOLLOW_LINKS));
                assertFalse(Files.isSymbolicLink(outputDirectory));
                try(var children=Files.list(sourceDirectory)) {
                    assertEquals(java.util.Set.of("package","config"),children.map(path->path.getFileName().toString())
                            .collect(java.util.stream.Collectors.toSet()));
                }
                assertEquals(job.request.expectedExecutionRevisionDigest,job.request.expectedRevisionDigest);
                assertNull(job.request.sourceSnapshotArchivePath);
                assertNotNull(job.request.sourceSnapshotConfigPath);
                Path configRelative=Path.of(job.request.sourceSnapshotConfigPath);
                assertFalse(configRelative.isAbsolute());
                assertEquals(configRelative,configRelative.normalize());
                assertFalse(job.request.sourceSnapshotConfigPath.indexOf('\\')>=0);
                Path configFile=sourceDirectory.resolve("config").resolve(configRelative).normalize();
                assertTrue(configFile.startsWith(sourceDirectory.resolve("config")));
                assertTrue(Files.isRegularFile(configFile,java.nio.file.LinkOption.NOFOLLOW_LINKS));
                assertFalse(Files.isSymbolicLink(configFile));
                assertEquals(configFile,configFile.toRealPath());
                String capturedDigest=att.exec.JobSourceInventory.inspect(List.of(
                        new att.exec.JobSourceInventory.Root("package",
                                Path.of(job.request.sourceSnapshotDirectory).resolve("package"),Collections.emptyList()),
                        new att.exec.JobSourceInventory.Root("config",
                                Path.of(job.request.sourceSnapshotDirectory).resolve("config"),Collections.emptyList())))
                        .digest();
                assertEquals(capturedDigest,job.request.expectedExecutionRevisionDigest);
                assertTrue(JobOwnedSourceBinding.matches(runtime.config.dataDir.resolve("jobs"),jobId,job.request));
                Map<String,Object> result=ServerRuntimeTestSupport.awaitUnifiedJob(runtime,jobId);
                assertEquals("PASS",((Map<?,?>)result.get("job")).get("status"),result.toString());
                assertEquals(beforeValidation,Files.readString(pointer),
                        "A v4 Job must not create or advance a legacy Package revision pin");
                assertEquals(legacyZipCount,countMatchingFiles(snapshots,"*.zip"));
                assertEquals(legacyLeaseCount,countMatchingFiles(leases,"*.json"));
                assertEquals(legacyExecutionSnapshotCount,countMatchingFiles(packageExecutions,"R*"));
                assertThrows(att.server.api.source.SourceManagementContracts.StaleSourceException.class,
                        ()->runtime.sourceSnapshotForOwner(JobSourceClosureStore.JOB_OWNER_PREFIX+jobId),
                        "A Job-owned v4 capture must not create a legacy source-closure owner");
                assertEquals(1,countWorkbookCases(legacyPin.resolve("testcase/cases.xlsx")));
                awaitArchivedOutput(runtime,jobId,data.resolve("jobs").resolve(jobId).resolve("output"));

                Map<String,Object> changedDraft=runtime.createRunDraft(definition,"alice");
                JsonNode changedBody=ServerRuntime.JSON.valueToTree(Map.of(
                        "packageId","p","draftId",changedDraft.get("draftId")));
                int jobsBeforeChange=runtime.store.jobIds(10).size();
                writeCaseWorkbook(workbook,List.of("C2"));
                assertThrows(ServerRuntime.StaleDraftException.class,
                        ()->runtime.submitRunDraft(changedBody,"alice","alice"),
                        "Live Package edits after validation must still make a v4 draft stale");
                assertEquals(jobsBeforeChange,runtime.store.jobIds(10).size(),
                        "A stale approved identity must not create another Job");
                return;
            }
            if(admit) {
                String id=approvedDraft.get("draftId").toString();
                assertThrows(ServerRuntime.NotFoundException.class,()->runtime.managedCaseInput(id,"bob","p"));
                var prepared=runtime.managedCaseInput(id,"alice","p");
                var approval=prepared.approval();
                var body=ServerRuntime.JSON.valueToTree(Map.of("packageId","p","draftId",id));
                var captured=new AtomicReference<att.server.api.WorkerRequest>();
                runtime.beforeValidatedCaseIsolation=(jobId,step)->captured.set(step.record());
                if(!ServerBuildInfo.GIT_COMMIT.matches("[a-f0-9]{40}")) {
                    assertEquals("ATT-SOURCE-IDENTITY-UNAVAILABLE",assertThrows(ServerRuntime.JobConflictException.class,
                            ()->runtime.submitRunDraft(body,"alice","alice")).code);
                    assertNull(captured.get());
                    assertTrue(runtime.store.jobIds(10).isEmpty());
                    return;
                }
                assertEquals("ATT-SOURCE-CAPTURE-ONLY",assertThrows(ServerRuntime.JobConflictException.class,
                        ()->runtime.submitRunDraft(body,"alice","alice")).code);
                var wire=captured.get();
                assertNotNull(wire);
                assertEquals(List.of("cases.default.C1"),wire.caseIds);
                assertEquals(data.resolve("jobs").resolve(wire.jobId).resolve("output").toRealPath().toString(),
                        wire.outputDirectory);
                assertEquals(approval.sourceDigest(),wire.managedSourceDigest);
                assertEquals(prepared.plans().sha256(),wire.managedFilePlansSha256);
                assertEquals(approval.sourceDigest(),wire.expectedExecutionRevisionDigest);
                assertTrue(runtime.managedSourceOwnershipRecorded(wire.jobId));
                assertFalse(runtime.managedSourceMayDispatch(wire.jobId));
                assertEquals(List.of(wire.jobId),runtime.store.jobIds(10));
                assertThrows(att.server.api.source.SourceManagementContracts.StaleSourceException.class,
                        ()->runtime.sourceSnapshotForOwner(JobSourceClosureStore.JOB_OWNER_PREFIX+wire.jobId));
                assertEquals(1,countWorkbookCases(legacyPin.resolve("testcase/cases.xlsx")));
                return;
            }
            SourceFileTransaction mirrorTransaction=new SourceFileTransaction(data,new SourcePublicationBarrier());
            Path registeredRoot=root.toRealPath();
            mirrorTransaction.registerRoot(SourceRevisionDomains.PACKAGE_SOURCE,"p",registeredRoot);
            Map<String,Object> draft;
            try(SourceRevisionStore.WriterLock ignored=mirrorTransaction.lock(SourceRevisionDomains.PACKAGE_SOURCE,"p",registeredRoot)) {
                writeCaseWorkbook(workbook,List.of("C2"));
                assertEquals(1,countWorkbookCases(legacyPin.resolve("testcase/cases.xlsx")),
                        "The legacy revision remains pinned while the live registered source changes");
                draft=runtime.createRunDraft(definition,"alice");
            }
            @SuppressWarnings("unchecked") Map<String,Object> approval=(Map<String,Object>)draft.get("liveSourceApproval");
            assertNotNull(approval,draft.toString());assertEquals("unavailable",approval.get("status"),draft.toString());
            assertEquals(Boolean.FALSE,approval.get("dispatchable"));
            @SuppressWarnings("unchecked") Map<String,Object> diagnostic=(Map<String,Object>)approval.get("diagnostic");
            assertEquals("ATT-SOURCE-EXECUTION-REVISION-STALE",diagnostic.get("code"),draft.toString());
            assertEquals(List.of("cases.default.C1"),draft.get("selectedCaseIds"),
                    "The visible RUN draft remains tied to the legacy normalized preview");
            assertTrue(runtime.store.jobIds(10).isEmpty());assertTrue(runtime.store.schedules().isEmpty());
        }
    }

    private static void writeCaseWorkbook(Path workbook,List<String> ids) throws Exception {
        try(var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook();var out=Files.newOutputStream(workbook)) {
            var sheet=book.createSheet("Cases");String[] columns={"ID","Tags","Template"};var header=sheet.createRow(0);
            for(int index=0;index<columns.length;index++)header.createCell(index).setCellValue(columns[index]);
            for(int index=0;index<ids.size();index++) {
                var row=sheet.createRow(index+1);row.createCell(0).setCellValue(ids.get(index));
                row.createCell(1).setCellValue("smoke");row.createCell(2).setCellValue("name: SIMPLE");
            }
            book.write(out);
        }
    }

    private static void writeCaseWorkbookTemplates(Path workbook,Map<String,String> templates) throws Exception {
        try(var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook();var out=Files.newOutputStream(workbook)) {
            var sheet=book.createSheet("Cases");String[] columns={"ID","Tags","Template"};var header=sheet.createRow(0);
            for(int index=0;index<columns.length;index++)header.createCell(index).setCellValue(columns[index]);
            int rowIndex=1;
            for(Map.Entry<String,String> entry:templates.entrySet()) {
                var row=sheet.createRow(rowIndex++);row.createCell(0).setCellValue(entry.getKey());
                row.createCell(1).setCellValue("smoke");row.createCell(2).setCellValue(entry.getValue());
            }
            book.write(out);
        }
    }

    private static int countWorkbookCases(Path workbook) throws Exception {
        try(var input=Files.newInputStream(workbook);var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook(input)) {
            return Math.max(0,book.getSheet("Cases").getPhysicalNumberOfRows()-1);
        }
    }

    private static long countMatchingFiles(Path directory,String glob) throws Exception {
        if(!Files.isDirectory(directory))return 0;
        try(var entries=Files.newDirectoryStream(directory,glob)) {
            long count=0;for(Path ignored:entries)count++;
            return count;
        }
    }

    private static Path sourceRevisionStore(Path sourceRoot) throws Exception {
        String glob="."+sourceRoot.getFileName()+".att-source-revisions-*";
        try(var entries=Files.newDirectoryStream(sourceRoot.getParent(),glob)) {
            Path found=null;
            for(Path entry:entries) {
                if(found!=null)throw new java.io.IOException("Package source has ambiguous revision stores");
                found=entry;
            }
            if(found==null)throw new java.io.IOException("Package source revision store was not initialized");
            return found;
        }
    }

    @Test void caseRunScheduleProjectsTopLevelFailFastAndAllowsDisable() throws Exception {
        Path root=Files.createDirectories(temp.resolve("failfast-package"));
        Files.createDirectories(root.resolve("testcase"));
        Files.createDirectories(root.resolve("templates/SIMPLE"));
        Path javaBin=Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name","").toLowerCase().contains("win")?"java.exe":"java");
        Path runtimeConfig=temp.resolve("failfast-runtime/config/config.yaml");Files.createDirectories(runtimeConfig.getParent());
        Files.writeString(runtimeConfig,"schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments: {SIT: {}}\ntemplates: {root: templates}\ntestcase: {root: testcase}\n");
        Files.writeString(root.resolve("templates/SIMPLE/template.yaml"),"schemaVersion: att-template/v3.6\nname: SIMPLE\ndescription: Fail-fast fixture\nactions:\n  show: {type: log, message: once}\n");
        Path workbook=root.resolve("testcase/cases.xlsx");
        try(var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook();var out=Files.newOutputStream(workbook)) {
            var sheet=book.createSheet("Cases");String[] columns={"ID","Tags","Template"};var header=sheet.createRow(0);
            for(int i=0;i<columns.length;i++)header.createCell(i).setCellValue(columns[i]);
            var row=sheet.createRow(1);row.createCell(0).setCellValue("C1");row.createCell(1).setCellValue("smoke");row.createCell(2).setCellValue("name: SIMPLE");
            book.write(out);
        }
        Files.writeString(root.resolve("testcase/cases.yaml"),"schemaVersion: att-sidecar/v2.2\nid: cases\nexcel:\n  sheet: default=Cases\n  caseId: ID\n  tags: Tags\nstages:\n  - key: main\n    template: Template\n    required: true\n");
        new att.api.DefaultAttService().snapshot(new att.api.SnapshotRequest(root,runtimeConfig,"SIT",List.of(workbook),null,java.util.Set.of(),false));
        Path server=temp.resolve("failfast-server.yaml");
        Files.writeString(server,"server:\n  runtimeConfigPath: "+ServerRuntimeTestSupport.yaml(runtimeConfig)+"\n  dataDir: "+ServerRuntimeTestSupport.yaml(temp.resolve("failfast-data"))+"\n  javaExecutable: "+ServerRuntimeTestSupport.yaml(javaBin)+"\n  auth: {mode: local}\n  inspection:\n    enabled: true\n    timeoutMs: 30000\n  scheduling:\n    enabled: true\nworkers:\n  maxConcurrent: 1\n  queuedLimit: 2\npackages:\n  allowedRoots: ["+ServerRuntimeTestSupport.yaml(root)+"]\n  entries:\n    p: "+ServerRuntimeTestSupport.yaml(root)+"\n");
        Path libs=Files.createDirectory(temp.resolve("failfast-libs"));
        for(String module:List.of("att-worker","att-engine","att-server-api","att-security"))ServerRuntimeTestSupport.addModuleJar(libs,module,Path.of(module+"/target/classes"));
        ServerRuntimeTestSupport.addWorkerClasspathJars(libs);
        try(ServerRuntime runtime=new ServerRuntime(ServerConfig.load(server),libs.toString())) {
            runtime.store.createAuthUser("alice","Alice","unused","USER","csrf");
            Map<String,Object> draft=runtime.createRunDraft(ServerRuntime.JSON.readTree(
                    "{\"schemaVersion\":\"att-execution/v1\",\"executionType\":\"run\",\"packageId\":\"p\",\"selection\":{\"all\":true},\"options\":{\"failFast\":true}}"),"alice");
            LoadSchedule schedule=runtime.createLoadSchedule(ServerRuntime.JSON.valueToTree(Map.of(
                    "name","Fail fast Case RUN","packageId","p","environment","SIT","executionType","run","draftId",draft.get("draftId"),
                    "timezone","UTC","cron","0 2 * * *","enabled",false)),"alice");
            assertEquals(Boolean.TRUE,schedule.runInput.get("failFast"));
            assertFalse(schedule.runInput.containsKey("options"),"Persisted WorkerRequest keeps failFast at the top level");
            assertEquals(Map.of("debug",Boolean.FALSE,"failFast",Boolean.TRUE),runtime.loadScheduleView(schedule).get("runOptions"));

            JsonNode disable=ServerRuntime.JSON.readTree("{\"expectedDefinitionVersion\":"+schedule.definitionVersion+",\"overrides\":{\"options\":{\"failFast\":false}}}");
            Map<String,Object> review=runtime.createScheduleExecutionDraft(schedule.id,disable,"alice");
            LoadSchedule replaced=runtime.replaceScheduleExecution(schedule.id,ServerRuntime.JSON.readTree(
                    "{\"draftId\":\""+review.get("draftId")+"\",\"expectedDefinitionVersion\":"+schedule.definitionVersion+",\"confirm\":true}"),"alice");
            assertEquals(Boolean.FALSE,replaced.runInput.get("failFast"));
            assertEquals(Map.of("debug",Boolean.FALSE,"failFast",Boolean.FALSE),runtime.loadScheduleView(replaced).get("runOptions"));

            Map<String,Object> occurrence=runtime.triggerLoadSchedule(replaced.id,"alice");
            String jobId=String.valueOf(occurrence.get("jobId"));
            Job submitted=runtime.jobs.get(jobId);
            assertNotNull(submitted);assertEquals(Boolean.FALSE,submitted.request.failFast);
            assertEquals("PASS",((Map<?,?>)ServerRuntimeTestSupport.awaitUnifiedJob(runtime,jobId).get("job")).get("status"));
        }
    }

    private static void awaitArchivedOutput(ServerRuntime runtime,String jobId,Path output) throws Exception {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
        while(System.nanoTime()<deadline) {
            if("READY".equals(runtime.artifactIndex(jobId).get("archiveStatus"))&&!Files.exists(output))return;
            Thread.sleep(20);
        }
        fail("Archive cleanup did not remove the RUN output: "+runtime.artifactIndex(jobId));
    }
}
