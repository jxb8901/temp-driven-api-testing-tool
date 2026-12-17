package att.server;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

/** Persisted Load-schedule cases. A separate class so Surefire can run them on their own JVM. */
class ServerRuntimeScheduleTest {
    @TempDir Path temp;

    @Test void staleConfigReviewBlocksAutomaticManualTriggerAndResumeAfterRestart() throws Exception {
        Path allowed=Files.createDirectories(temp.resolve("config-review-packages"));Path packageRoot=Files.createDirectories(allowed.resolve("p"));
        Path runtimeConfig=temp.resolve("config-review-runtime/config/config.yaml");Files.createDirectories(runtimeConfig.getParent());
        Files.writeString(runtimeConfig,"schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments: {SIT: {}, UAT: {}}\ntemplates: {root: templates}\ntestcase: {root: testcase}\n");
        Path javaBin=Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name"," ").toLowerCase().contains("win")?"java.exe":"java");
        Path data=temp.resolve("config-review-data"),serverFile=temp.resolve("config-review-server.yaml");
        Files.writeString(serverFile,"server:\n  runtimeConfigPath: "+ServerRuntimeTestSupport.yaml(runtimeConfig)+"\n  dataDir: "+ServerRuntimeTestSupport.yaml(data)
                +"\n  javaExecutable: "+ServerRuntimeTestSupport.yaml(javaBin)+"\n  auth: {mode: local}\n  scheduling: {enabled: true}\nworkers:\n  maxConcurrent: 1\n  queuedLimit: 2\npackages:\n  allowedRoots: ["+ServerRuntimeTestSupport.yaml(allowed)+"]\n  entries:\n    p: "+ServerRuntimeTestSupport.yaml(packageRoot)+"\n");
        ServerConfig config=ServerConfig.load(serverFile);Path libs=Files.createDirectories(temp.resolve("config-review-lib"));
        ServerRuntimeTestSupport.addModuleJar(libs,"att-worker",Path.of("att-worker/target/classes"));
        ServerRuntimeTestSupport.addModuleJar(libs,"att-engine",Path.of("att-engine/target/classes"));
        ServerRuntimeTestSupport.addModuleJar(libs,"att-server-api",Path.of("att-server-api/target/classes"));
        ServerRuntimeTestSupport.addModuleJar(libs,"att-security",Path.of("att-security/target/classes"));
        ServerRuntimeTestSupport.addWorkerClasspathJars(libs);
        String affectedId="S"+"A".repeat(32),unaffectedId="S"+"B".repeat(32);
        try(ServerRuntime runtime=new ServerRuntime(config,libs.toString())) {
            runtime.store.createAuthUser("alice","Alice","unused","USER","csrf");
            LoadSchedule affected=new LoadSchedule();affected.id=affectedId;affected.name="Affected SIT";affected.packageId="p";affected.environment="SIT";
            affected.timezone="UTC";affected.cron="0 2 * * *";affected.enabled=true;affected.createdBy="alice";affected.executionPrincipal="alice";
            affected.updatedAt=Instant.now().toString();affected.createdAt=affected.updatedAt;runtime.store.saveSchedule(affected);
            LoadSchedule unaffected=affected.copy();unaffected.id=unaffectedId;unaffected.name="Unaffected UAT";unaffected.environment="UAT";runtime.store.saveSchedule(unaffected);

            runtime.store.markScheduleConfigurationChanged("p","SIT",Instant.now().toString());
            assertFalse(runtime.loadSchedule(affectedId).enabled);assertEquals("configuration-revision-changed",runtime.loadSchedule(affectedId).configurationStatus);
            assertTrue(runtime.loadSchedule(unaffectedId).enabled);assertNull(runtime.loadSchedule(unaffectedId).configurationStatus);
            assertThrows(ServerRuntime.JobConflictException.class,()->runtime.setLoadScheduleEnabled(affectedId,true,"alice"));
            assertThrows(ServerRuntime.JobConflictException.class,()->runtime.triggerLoadSchedule(affectedId,"alice"));
            LoadSchedule staleButEnabled=runtime.loadSchedule(affectedId);staleButEnabled.enabled=true;
            ServerRuntime.JobConflictException automatic=assertThrows(ServerRuntime.JobConflictException.class,
                    ()->runtime.prepareScheduledExecution(staleButEnabled,"alice"));
            assertEquals("ATT-SCHEDULE-CONFIG-REVIEW-REQUIRED",automatic.code);
        }
        try(ServerRuntime restarted=new ServerRuntime(config,libs.toString())) {
            LoadSchedule affected=restarted.loadSchedule(affectedId);
            assertFalse(affected.enabled);assertEquals("configuration-revision-changed",affected.configurationStatus);
            assertThrows(ServerRuntime.JobConflictException.class,()->restarted.setLoadScheduleEnabled(affectedId,true,"alice"));
            assertThrows(ServerRuntime.JobConflictException.class,()->restarted.triggerLoadSchedule(affectedId,"alice"));
            LoadSchedule staleButEnabled=affected.copy();staleButEnabled.enabled=true;
            ServerRuntime.JobConflictException automatic=assertThrows(ServerRuntime.JobConflictException.class,
                    ()->restarted.prepareScheduledExecution(staleButEnabled,"alice"));
            assertEquals("ATT-SCHEDULE-CONFIG-REVIEW-REQUIRED",automatic.code);
        }
    }

    @Test void pausedScheduleCanRunOnlyAfterFreshlyReviewedReplacement() throws Exception {
        for(boolean packageBacked:List.of(false,true)) {
            ScheduleRaceFixture fixture=scheduleRaceFixture("reviewed-config-replacement-"+packageBacked);
            try(ServerRuntime runtime=new ServerRuntime(fixture.config,fixture.libs)) {
                runtime.store.createAuthUser("alice","Alice","unused","USER","csrf");
                LoadSchedule original;
                if(packageBacked)original=fixture.createSchedule(runtime,false);
                else {
                    Map<String,Object> scenario=Map.of("schemaVersion","att-load/v1.6","workloads",List.of(Map.of(
                            "id","reviewed","target",Map.of("type","template","id","RACE"),
                            "load",Map.of("users",1,"duration","1s"))));
                    var draftRequest=ServerRuntime.JSON.createObjectNode();
                    draftRequest.put("packageId","p");draftRequest.put("environment","SIT");
                    draftRequest.set("scenario",ServerRuntime.JSON.valueToTree(scenario));
                    Map<String,Object> loadDraft=runtime.createAdvancedLoadDraft(draftRequest,"alice");
                    JsonNode scheduleRequest=ServerRuntime.JSON.readTree("{\"name\":\"Reviewed config replacement\",\"packageId\":\"p\",\"draftId\":\""
                            +loadDraft.get("draftId")+"\",\"timezone\":\"UTC\",\"cron\":\"0 2 * * *\"}");
                    original=runtime.createLoadSchedule(scheduleRequest,"alice");
                }

                runtime.invalidateEffectiveConfiguration("p","SIT");
                LoadSchedule paused=runtime.loadSchedule(original.id);
                assertFalse(paused.enabled);
                assertEquals("configuration-revision-changed",paused.configurationStatus);
                ServerRuntime.JobConflictException staleTrigger=assertThrows(ServerRuntime.JobConflictException.class,
                        ()->runtime.triggerLoadSchedule(original.id,"alice"));
                assertEquals("ATT-SCHEDULE-CONFIG-REVIEW-REQUIRED",staleTrigger.code,
                        "The old snapshot must remain blocked until a reviewed replacement is saved");

                var edit=ServerRuntime.JSON.createObjectNode();
                edit.put("expectedDefinitionVersion",paused.definitionVersion);
                if(packageBacked)edit.set("packageEdit",ServerRuntime.JSON.valueToTree(Map.of(
                        "load",Map.of("duration","2s"))));
                else edit.set("overrides",ServerRuntime.JSON.valueToTree(Map.of("workloads",List.of(
                        Map.of("id","reviewed","load",Map.of("duration","2s"))))));
                Map<String,Object> review=runtime.createScheduleExecutionDraft(original.id,edit,"alice");
                assertEquals(paused.definitionVersion,((Number)review.get("definitionVersion")).longValue());
                ServerRuntime.JobConflictException stillStale=assertThrows(ServerRuntime.JobConflictException.class,
                        ()->runtime.triggerLoadSchedule(original.id,"alice"));
                assertEquals("ATT-SCHEDULE-CONFIG-REVIEW-REQUIRED",stillStale.code);

                JsonNode apply=ServerRuntime.JSON.readTree("{\"draftId\":\""+review.get("draftId")
                        +"\",\"expectedDefinitionVersion\":"+paused.definitionVersion+",\"confirm\":true}");
                LoadSchedule replacement=runtime.replaceScheduleExecution(original.id,apply,"alice");
                assertEquals("alice",replacement.executionPrincipal,"A review must preserve the original execution principal");
                assertEquals(paused.snapshotVersion+1,replacement.snapshotVersion);
                assertNull(replacement.configurationStatus,"The approved replacement must clear the stale Config marker");
                if(packageBacked) {
                    assertNull(replacement.inlineScenario);
                    assertEquals("2s",replacement.load.get("duration"));
                } else {
                    assertEquals("2s",((Map<?,?>)((Map<?,?>)((List<?>)replacement.inlineScenario.get("workloads")).get(0)).get("load")).get("duration"));
                }
                LoadSchedule resumed=runtime.setLoadScheduleEnabled(original.id,true,"alice");
                assertTrue(resumed.enabled,"A reviewed replacement can resume recurring execution");
                assertNull(resumed.configurationStatus);

                Map<String,Object> occurrence=runtime.triggerLoadSchedule(original.id,"alice");
                assertEquals("submitted",occurrence.get("status"),occurrence.toString());
                String jobId=String.valueOf(occurrence.get("jobId"));
                ServerRuntimeTestSupport.awaitUnifiedJob(runtime,jobId);
                assertEquals("PASS",runtime.jobRecord(jobId).get("status"),String.valueOf(runtime.resultRecord(jobId)));
                String spec=runtime.store.executionSpec(jobId).get("spec");
                assertTrue(spec.contains("2s"),"The admitted occurrence must use the reviewed execution settings");
                runtime.deleteLoadSchedule(original.id,"alice");
            }
        }
    }

    @Test void runScheduleRejectsMissingOrExpiredDraftApprovalWithoutCreatingFreshIdentity() throws Exception {
        for(String approvalState:List.of("missing","expired")) {
            ScheduleRaceFixture fixture=scheduleRaceFixture("run-draft-approval-"+approvalState);
            try(ServerRuntime runtime=new ServerRuntime(fixture.config,fixture.libs)) {
                runtime.store.createAuthUser("alice","Alice","unused","USER","csrf");
                Map<String,Object> draft=runtime.createRunDraft(ServerRuntime.JSON.valueToTree(Map.of(
                        "schemaVersion",RunDefinition.VERSION,"executionType","run","packageId","p","environment","SIT",
                        "target",Map.of("type","template","id","RACE"),"input",Map.of(),
                        "options",Map.of("debug",false))),"alice");
                String draftId=String.valueOf(draft.get("draftId"));
                Map<String,Object> approval=runDraftApproval(runtime,draftId);
                assertNotNull(approval,"A public RUN draft must retain its server-created approval");
                if("missing".equals(approvalState)) {
                    replaceRunDraftApproval(runtime,draftId,null);
                } else {
                    Map<String,Object> expiredApproval=new LinkedHashMap<>(approval);
                    @SuppressWarnings("unchecked") Map<String,Object> identity=
                            new LinkedHashMap<>((Map<String,Object>)approval.get("identity"));
                    identity.put("expiresAt",Instant.now().minusSeconds(30).toString());
                    expiredApproval.put("identity",identity);
                    replaceRunDraftApproval(runtime,draftId,expiredApproval);
                }
                var schedule=ServerRuntime.JSON.valueToTree(Map.of("name","Approval contract "+approvalState,
                        "packageId","p","executionType","run","draftId",draftId,"environment","SIT",
                        "timezone","UTC","cron","0 2 * * *","enabled",false));
                assertThrows(ServerRuntime.StaleDraftException.class,
                        ()->runtime.createLoadSchedule(schedule,"alice"),approvalState);
                assertFalse(runtime.loadSchedules().stream().anyMatch(item->item.name.equals("Approval contract "+approvalState)),
                        "An absent or expired approval must not persist a schedule with a fresh source identity");
            }
        }
    }

    @Test void reviewedScheduleKeepsExecutionIdentityAndRejectsModeOnlySourceChange() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.getFileStore(temp).supportsFileAttributeView("posix"),
                "This regression requires POSIX executable-mode metadata");
        ScheduleRaceFixture fixture=scheduleRaceFixture("reviewer-principal-and-mode");
        Path script=fixture.packageRoot.resolve("tools/loghelper.sh");
        Files.createDirectories(script.getParent());
        Files.writeString(script,"#!/bin/sh\nprintf 'SYNTHETIC_SCHEDULE_TOOL_OK\\n'\n");
        Files.setPosixFilePermissions(script,java.util.Set.of(
                java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE));
        Path group=Files.createDirectories(fixture.packageRoot.resolve("tools/fpp"));
        Files.writeString(group.resolve("tool-group.yaml"),"schemaVersion: att-tool-group/v3.0\nid: fpp\n"
                +"name: Synthetic schedule tools\ndescription: Controlled executable Tool fixture\ntools: [loghelper.yaml]\n");
        Files.writeString(group.resolve("loghelper.yaml"),"schemaVersion: att-tool/v1\nid: loghelper\n"
                +"name: Synthetic schedule helper\ndescription: Side-effect-free schedule Tool fixture\n"
                +"command: [./tools/loghelper.sh]\nstdoutFormat: text\narguments: {}\n");
        Files.writeString(fixture.packageRoot.resolve("load/scenario.yaml"),"schemaVersion: att-load/v1.6\nworkloads:\n"
                +"  - id: schedule-tool\n    target: {type: tool, id: fpp.loghelper}\n"
                +"    load: {users: 1, duration: 1s}\n");
        byte[] acceptedScriptBytes=Files.readAllBytes(script);

        try(ServerRuntime runtime=new ServerRuntime(fixture.config,fixture.libs)) {
            runtime.store.createAuthUser("alice","Alice","unused","USER","csrf");
            runtime.store.createAuthUser("bob","Bob","unused","USER","csrf");
            LoadSchedule original=fixture.createSchedule(runtime,false);
            assertEquals("alice",original.createdBy);
            assertEquals("alice",original.executionPrincipal);
            assertNotNull(original.expectedRevisionDigest);

            JsonNode edit=ServerRuntime.JSON.valueToTree(Map.of("expectedDefinitionVersion",original.definitionVersion,
                    "packageEdit",Map.of("load",Map.of("duration","2s"))));
            Map<String,Object> review=runtime.createScheduleExecutionDraft(original.id,edit,"bob");
            JsonNode apply=ServerRuntime.JSON.readTree("{\"draftId\":\""+review.get("draftId")
                    +"\",\"expectedDefinitionVersion\":"+original.definitionVersion+",\"confirm\":true}");
            LoadSchedule replacement=runtime.replaceScheduleExecution(original.id,apply,"bob");
            assertEquals("alice",replacement.createdBy);
            assertEquals("alice",replacement.executionPrincipal,
                    "A different reviewer must not replace the approved execution principal");
            assertEquals("bob",replacement.updatedBy);
            assertEquals(original.expectedRevisionDigest,replacement.expectedRevisionDigest,
                    "A settings-only replacement must retain the reviewed Package revision");
            assertEquals(original.snapshotVersion+1,replacement.snapshotVersion);

            Map<String,Object> reviewedOccurrence=runtime.triggerLoadSchedule(original.id,"alice");
            assertEquals("submitted",reviewedOccurrence.get("status"),reviewedOccurrence.toString());
            String reviewedJobId=String.valueOf(reviewedOccurrence.get("jobId"));
            ServerRuntimeTestSupport.awaitUnifiedJob(runtime,reviewedJobId);
            assertEquals("PASS",runtime.jobRecord(reviewedJobId).get("status"),
                    String.valueOf(runtime.resultRecord(reviewedJobId)));
            assertEquals("alice",runtime.jobRecord(reviewedJobId).get("executionPrincipal"),
                    "The reviewed Schedule must still execute as its original principal");

            LoadSchedule modeSensitive=fixture.createSchedule(runtime,false);
            String packageTreeBeforeModeChange=SourceRevisionStore.treeDigest(
                    SourceRevisionDomains.PACKAGE_SOURCE,fixture.packageRoot);
            java.util.Set<java.nio.file.attribute.PosixFilePermission> acceptedPermissions=Files.getPosixFilePermissions(script);
            Files.setPosixFilePermissions(script,java.util.Set.of(
                    java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                    java.nio.file.attribute.PosixFilePermission.OWNER_WRITE));
            assertNotEquals(acceptedPermissions,Files.getPosixFilePermissions(script),
                    "The selected script's executable metadata must change");
            assertArrayEquals(acceptedScriptBytes,Files.readAllBytes(script),
                    "This acceptance changes only executable mode, not source bytes");
            assertEquals(packageTreeBeforeModeChange,SourceRevisionStore.treeDigest(
                    SourceRevisionDomains.PACKAGE_SOURCE,fixture.packageRoot),
                    "The content-based Worker Package revision remains unchanged after a mode-only change");
            List<String> jobsBeforeBlockedTrigger=runtime.store.jobIds(20);
            Map<String,Object> blocked=runtime.triggerLoadSchedule(modeSensitive.id,"alice");
            assertEquals("failed-to-submit",blocked.get("status"),blocked.toString());
            assertEquals("package-revision-changed",blocked.get("reason"),blocked.toString());
            assertNull(blocked.get("jobId"),"A changed executable mode must not admit a Job under stale approval");
            assertEquals(jobsBeforeBlockedTrigger,runtime.store.jobIds(20));
        }
    }

    @Test void automaticOccurrenceReloadsConfigReviewAfterClaimForOrdinaryAndChangedPackages() throws Exception {
        for(boolean packageChanged:List.of(false,true)) {
            ScheduleRaceFixture fixture=scheduleRaceFixture("claim-review-"+packageChanged);
            try(ServerRuntime runtime=new ServerRuntime(fixture.config,fixture.libs)) {
                runtime.store.createAuthUser("alice","Alice","unused","USER","csrf");
                LoadSchedule schedule=fixture.createSchedule(runtime,packageChanged);
                if(packageChanged)Files.writeString(fixture.packageRoot.resolve("templates/RACE/template.yaml"),
                        "\n# package revision changed after the occurrence was claimed\n",StandardOpenOption.APPEND);
                String occurrence="Oclaim-"+System.nanoTime();
                assertTrue(runtime.store.advanceAndClaim(schedule,occurrence,null));

                runtime.invalidateEffectiveConfiguration("p","SIT");

                ServerRuntime.JobConflictException rejected=assertThrows(ServerRuntime.JobConflictException.class,
                        ()->runtime.submitScheduledJob(schedule,occurrence,"alice"));
                assertEquals("ATT-SCHEDULE-CONFIG-REVIEW-REQUIRED",rejected.code);
                assertTrue(runtime.jobs.values().stream().noneMatch(job->occurrence.equals(job.scheduleOccurrenceId)));
            }
        }
    }

    @Test void automaticAdmissionFencesConfigInvalidationAcrossPrepareAndSubmit() throws Exception {
        for(boolean revalidated:List.of(false,true)) {
            ScheduleRaceFixture fixture=scheduleRaceFixture("admission-review-"+revalidated);
            try(ServerRuntime runtime=new ServerRuntime(fixture.config,fixture.libs)) {
                runtime.store.createAuthUser("alice","Alice","unused","USER","csrf");
                LoadSchedule schedule=fixture.createSchedule(runtime,true);
                String acceptedRevision=schedule.expectedRevisionDigest;
                if(revalidated)Files.writeString(fixture.packageRoot.resolve("templates/RACE/template.yaml"),
                        "\n# package revision changed before automatic revalidation\n",StandardOpenOption.APPEND);
                String occurrence="Oadmit-"+System.nanoTime();
                assertTrue(runtime.store.advanceAndClaim(schedule,occurrence,null));

                CountDownLatch prepared=new CountDownLatch(1),continueAdmission=new CountDownLatch(1);
                AtomicReference<String> preparedRevision=new AtomicReference<>();
                runtime.scheduledAdmissionHook=execution->{
                    preparedRevision.set(execution.expectedRevisionDigest);prepared.countDown();
                    if(!continueAdmission.await(30,TimeUnit.SECONDS))throw new IllegalStateException("Test admission release timed out");
                };
                FutureTask<Map<String,Object>> submission=new FutureTask<>(()->runtime.submitScheduledJob(schedule,occurrence,"alice"));
                Thread submitThread=new Thread(submission,"test-schedule-submit");submitThread.start();
                assertTrue(prepared.await(30,TimeUnit.SECONDS),"Scheduled preparation did not reach admission");
                if(revalidated)assertNotEquals(acceptedRevision,preparedRevision.get());
                else assertEquals(acceptedRevision,preparedRevision.get());

                CountDownLatch invalidationStarted=new CountDownLatch(1);
                FutureTask<Void> invalidation=new FutureTask<>(()->{
                    invalidationStarted.countDown();runtime.invalidateEffectiveConfiguration("p","SIT");return null;
                });
                Thread invalidationThread=new Thread(invalidation,"test-config-invalidation");invalidationThread.start();
                assertTrue(invalidationStarted.await(30,TimeUnit.SECONDS));
                long waitingDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
                while(invalidationThread.getState()!=Thread.State.WAITING&&!invalidation.isDone()
                        &&System.nanoTime()<waitingDeadline)Thread.sleep(10L);
                assertEquals(Thread.State.WAITING,invalidationThread.getState(),"Config invalidation must reach the shared write fence");
                assertFalse(invalidation.isDone(),"Config invalidation must wait until Job admission has an ordering point");
                continueAdmission.countDown();

                Map<String,Object> accepted=submission.get(30,TimeUnit.SECONDS);
                invalidation.get(30,TimeUnit.SECONDS);
                assertNotNull(runtime.jobRecord(String.valueOf(accepted.get("jobId"))));
                assertEquals("configuration-revision-changed",runtime.loadSchedule(schedule.id).configurationStatus);
            }
        }
    }

    @Test void malformedLoadCatalogWorkerResponseFinishesItsDurableRecordAsFailed() throws Exception {
        ScheduleRaceFixture fixture=scheduleRaceFixture("malformed-load-validation-worker",true);
        Path javaBin=Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name","").toLowerCase().contains("win")?"java.exe":"java");
        String classpath=System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"));
        try(ServerRuntime runtime=new ServerRuntime(fixture.config,fixture.libs,builder->{
            builder.command(javaBin.toString(),"-cp",classpath,MalformedLoadValidationWorker.class.getName());
            return builder.start();
        })) {
            ServerRuntime.LoadCatalogValidationException failure=assertThrows(ServerRuntime.LoadCatalogValidationException.class,
                    ()->runtime.validateLoadCatalogScenario("p","load/scenario.yaml",null,"alice"));
            assertEquals(500,failure.status);assertEquals("ATT-SERVER-VALIDATION-FAILED",failure.code);
            assertTrue(failure.validationId.matches("V[0-9A-F]{32}"));
            Map<String,Object> record=runtime.validationRecord(failure.validationId,"alice");
            assertEquals(failure.validationId,record.get("validationId"));assertEquals("FAILED",record.get("status"));
            assertEquals("UNVERIFIED",record.get("applicability"));
            assertEquals("ATT-SERVER-VALIDATION-FAILED",record.get("errorCode"));
            Map<?,?> report=(Map<?,?>)record.get("report");
            List<?> sections=(List<?>)report.get("sections");
            Map<?,?> section=(Map<?,?>)sections.get(0);List<?> diagnostics=(List<?>)section.get("diagnostics");
            assertEquals("ATT-SERVER-VALIDATION-RESPONSE-INVALID",((Map<?,?>)diagnostics.get(0)).get("code"));
            assertNotNull(record.get("finishedAt"));
        }
    }

    @Test void catalogValidationKeepsRunNowWhenScheduleDraftCapacityIsFull() throws Exception {
        ScheduleRaceFixture fixture=scheduleRaceFixture("catalog-draft-capacity",true);
        try(ServerRuntime runtime=new ServerRuntime(fixture.config,fixture.libs,builder->{
            builder.redirectError(ProcessBuilder.Redirect.INHERIT);return builder.start();
        })) {
            for(int index=0;index<16;index++) {
                Map<String,Object> admitted=runtime.validateLoadCatalogScenario("p","load/scenario.yaml",null,"alice");
                assertEquals(Boolean.TRUE,admitted.get("scheduleAvailable"),admitted.toString());
                assertEquals(Boolean.TRUE,admitted.get("runNow"),admitted.toString());
            }
            Map<String,Object> unavailable=runtime.validateLoadCatalogScenario("p","load/scenario.yaml",null,"alice");
            assertEquals("valid",unavailable.get("validation"),unavailable.toString());
            assertEquals("CURRENT",unavailable.get("applicability"),unavailable.toString());
            assertEquals(Boolean.TRUE,unavailable.get("runNow"),
                    "Schedule draft capacity does not invalidate a current PASS or block Run Now");
            assertEquals(Boolean.FALSE,unavailable.get("scheduleAvailable"),unavailable.toString());
            assertFalse(unavailable.containsKey("draftId"));
            assertEquals("ATT-SERVER-DRAFT-CAPACITY",
                    ((Map<?,?>)((List<?>)unavailable.get("diagnostics")).get(0)).get("code"));
            Map<?,?> approval=(Map<?,?>)unavailable.get("liveSourceApproval");
            assertEquals("validated",approval.get("status"));
            assertEquals(Boolean.FALSE,approval.get("dispatchable"));
            assertFalse(approval.toString().contains(fixture.packageRoot.toString()),
                    "An unavailable readiness view must not disclose a source path");
            String validationId=String.valueOf(unavailable.get("validationId"));
            assertTrue(validationId.matches("V[0-9A-F]{32}"));
            Map<String,Object> history=runtime.validationRecord(validationId,"alice");
            assertEquals("COMPLETED",history.get("status"));
            assertEquals("PASS",history.get("overallStatus"));
            assertEquals("CURRENT",history.get("applicability"),
                    "A later Schedule draft capacity failure must not rewrite the terminal semantic result.");
            assertNotNull(history.get("report"));
        }
    }

    @Test void catalogValidationCountsSemanticPassAndSeparateLiveSourceChecks() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.getFileStore(temp).supportsFileAttributeView("posix"),
                "This request counter uses a controlled POSIX Java launcher wrapper");
        ScheduleRaceFixture fixture=scheduleRaceFixture("catalog-semantic-inspection-count",true);
        Path requestLog=temp.resolve("catalog-semantic-inspection-requests.jsonl");
        Path realJava=Path.of(System.getProperty("java.home"),"bin",
                System.getProperty("os.name","").toLowerCase().contains("win")?"java.exe":"java");
        Path wrapper=temp.resolve("catalog-inspection-java.sh");
        Files.writeString(wrapper,"#!/bin/sh\nexec tee -a "+shellQuote(requestLog.toString())+" | "+shellQuote(realJava.toString())+" \"$@\"\n");
        Files.setPosixFilePermissions(wrapper,java.util.Set.of(
                java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE));
        String original=Files.readString(fixture.config.sourceFile);
        String oldExecutable="javaExecutable: "+ServerRuntimeTestSupport.yaml(fixture.config.javaExecutable);
        assertTrue(original.contains(oldExecutable),"Fixture Java executable must be present in the generated Server config");
        Path wrappedConfigFile=temp.resolve("catalog-semantic-inspection-server.yaml");
        Files.writeString(wrappedConfigFile,original.replace(oldExecutable,
                "javaExecutable: "+ServerRuntimeTestSupport.yaml(wrapper)));
        ServerConfig wrappedConfig=ServerConfig.load(wrappedConfigFile);

        try(ServerRuntime runtime=new ServerRuntime(wrappedConfig,fixture.libs)) {
            Map<String,Object> result=runtime.validateLoadCatalogScenario("p","load/scenario.yaml",null,"alice");
            assertEquals("PASS",result.get("overallStatus"),result.toString());
            assertEquals("CURRENT",result.get("applicability"),result.toString());
            assertEquals(Boolean.TRUE,result.get("runNow"),result.toString());
            assertEquals(Boolean.TRUE,result.get("scheduleAvailable"),result.toString());
        }

        List<JsonNode> requests=new ArrayList<>();
        for(String line:Files.readAllLines(requestLog))if(!line.isBlank())requests.add(ServerRuntime.JSON.readTree(line));
        long semanticInspections=requests.stream().filter(request->"load-scenario".equals(
                request.path("inspectionAction").asText())).count();
        long sourceClosureChecks=requests.stream().filter(request->"source-operation".equals(
                        request.path("inspectionAction").asText())
                &&"execution-source-closure".equals(request.path("sourceOperation").asText())).count();
        assertEquals(2,semanticInspections,
                "One Validate call performs the Catalog semantic inspection, then a separate live-source semantic revalidation");
        assertEquals(2,sourceClosureChecks,
                "Live-source approval resolves the selected dependency closure before and after its semantic revalidation");
    }

    @Test void persistedScheduleSubmitsAStandardLoadJobAfterRestartAndRejectsInvalidOrUnavailablePackages() throws Exception {
        Path allowed=Files.createDirectory(temp.resolve("scheduled-load-packages"));Path packageRoot=Files.createDirectory(allowed.resolve("p"));
        Path templates=Files.createDirectories(packageRoot.resolve("templates/SCHEDULED"));Path loads=Files.createDirectories(packageRoot.resolve("load"));
        Files.createDirectories(packageRoot.resolve("testcase"));
        Files.createDirectories(packageRoot.resolve("testdata"));
        Path runtimeConfig=temp.resolve("scheduled-runtime/config/config.yaml");Files.createDirectories(runtimeConfig.getParent());
        Files.writeString(runtimeConfig,"schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments: {SIT: {}}\n"
                +"testcase:\n  root: testcase\ntemplates:\n  root: templates\n");
        Files.writeString(packageRoot.resolve("package.yaml"),"schemaVersion: att-package/v1\ntestdata: {environments: {SIT: [testdata/edda.yaml]}}\n");
        Files.writeString(packageRoot.resolve("testdata/edda.yaml"),"schemaVersion: att-testdata/v1.0\nid: edda\nrecords: [{currency: HKD}]\n");
        Files.writeString(packageRoot.resolve("testdata/scenario-overlay.yaml"),"schemaVersion: att-testdata/v1.0\nid: scenarioAccounts\nrecords: [{currency: USD}]\n");
        Files.writeString(templates.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: SCHEDULED\ndescription: scheduled Load smoke target\nactions:\n"
                +"  message:\n    type: log\n    message: scheduled Load passed\n");
        Files.writeString(templates.resolve("debug.yaml"),"schemaVersion: att-debug/v1.2\ntestdata: [testdata/edda.yaml]\ninputs:\n  currency: '@{edda.currency}'\n  password: package-sidecar-secret\n");
        Files.writeString(loads.resolve("scenario.yaml"),"schemaVersion: att-load/v1.6\ntestdata: [testdata/scenario-overlay.yaml]\nworkloads:\n"
                +"  - id: scheduled-smoke\n    target:\n      type: template\n      id: SCHEDULED\n    inputs:\n      currency: '@{scenarioAccounts.currency}'\n"
                +"    load:\n      users: 1\n      duration: 1s\n");
        Files.writeString(loads.resolve("bad.yaml"),"schemaVersion: att-load/invalid\nworkloads: []\n");
        Path javaBin=Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name","").toLowerCase().contains("win")?"java.exe":"java");
        Path data=temp.resolve("scheduled-load-data");Path configFile=temp.resolve("scheduled-load-server.yaml");
        Files.writeString(configFile,"server:\n  runtimeConfigPath: "+ServerRuntimeTestSupport.yaml(runtimeConfig)+"\n  dataDir: "+ServerRuntimeTestSupport.yaml(data)+"\n  javaExecutable: "+ServerRuntimeTestSupport.yaml(javaBin)
                +"\n  inspection:\n    enabled: true\n    maxConcurrent: 1\n    queuedLimit: 2\n    timeoutMs: 30000\n    heapMaxMb: 256\n    redaction:\n      enabled: true\n  scheduling:\n    enabled: true\n    minimumIntervalMinutes: 1\n    maxConcurrentRuns: 1\n  inlineLoad:\n    enabled: true\n    maxAggregateArrivalRatePerSecond: 200\nworkers:\n  maxConcurrent: 1\n  queuedLimit: 1\n  maxConcurrentLoad: 1\npackages:\n  allowedRoots:\n    - "+ServerRuntimeTestSupport.yaml(allowed)+"\n  entries:\n    p: "+ServerRuntimeTestSupport.yaml(packageRoot)+"\n");
        ServerConfig config=ServerConfig.load(configFile);Path libs=Files.createDirectory(temp.resolve("scheduled-load-WEB-INF-lib"));
        ServerRuntimeTestSupport.addModuleJar(libs,"att-worker",Path.of("att-worker/target/classes"));ServerRuntimeTestSupport.addModuleJar(libs,"att-engine",Path.of("att-engine/target/classes"));
        ServerRuntimeTestSupport.addModuleJar(libs,"att-server-api",Path.of("att-server-api/target/classes"));ServerRuntimeTestSupport.addModuleJar(libs,"att-security",Path.of("att-security/target/classes"));
        ServerRuntimeTestSupport.addWorkerClasspathJars(libs);
        ServerRuntimeTestSupport.MutableClock clock=new ServerRuntimeTestSupport.MutableClock(Instant.parse("2026-10-12T17:50:00Z"));
        JsonNode request=ServerRuntime.JSON.readTree("""
                {"name":"Nightly SIT","packageId":"p","scenario":"load/scenario.yaml","environment":"SIT",
                 "timezone":"Asia/Hong_Kong","cron":"0 2 * * *","enabled":false}
                """);
        ServerRuntime setupRuntime=new ServerRuntime(config,libs.toString(),builder->{builder.redirectError(ProcessBuilder.Redirect.INHERIT);return builder.start();},clock);
        String scheduleId,debugScheduleId;
        try {
            Map<String,Object> catalog=setupRuntime.inspectLoadCatalog("p",null,10,null,"alice");
            @SuppressWarnings("unchecked") List<Map<String,Object>> catalogItems=(List<Map<String,Object>>)catalog.get("items");
            Map<String,Object> discovered=catalogItems.stream().filter(item->"load/scenario.yaml".equals(item.get("path"))).findFirst().orElseThrow();
            assertEquals("unverified",discovered.get("validation"),"Catalog discovery should not resolve targets for every environment.");
            Map<String,Object> environmentValidation=setupRuntime.validateLoadCatalogScenario("p","load/scenario.yaml",null,"alice");
            String validationId=String.valueOf(environmentValidation.get("validationId"));
            Map<String,Object> validationRecord=setupRuntime.validationRecord(validationId,"alice");
            assertEquals("valid",environmentValidation.get("validation"),environmentValidation+" record="+validationRecord);
            assertEquals("virtualUsers",environmentValidation.get("model"));
            assertEquals("SIT",validationRecord.get("environment"),"Package default must resolve to the effective Environment");
            assertEquals("PASS",environmentValidation.get("overallStatus"));assertEquals("CURRENT",environmentValidation.get("applicability"));
            assertEquals("COMPLETED",environmentValidation.get("validationStatus"));assertEquals(Boolean.TRUE,environmentValidation.get("runNow"));
            assertTrue(validationId.matches("V[0-9A-F]{32}"));
            assertEquals("load",validationRecord.get("scope"));assertEquals("p",validationRecord.get("packageId"));
            assertEquals("load/scenario.yaml",validationRecord.get("target"));assertEquals("SIT",validationRecord.get("environment"));
            assertEquals("COMPLETED",validationRecord.get("status"));assertEquals("PASS",validationRecord.get("overallStatus"));
            assertEquals("CURRENT",validationRecord.get("applicability"));
            assertEquals("att-validation/v1",((Map<?,?>)validationRecord.get("report")).get("schemaVersion"));
            assertFalse(((Map<?,?>)validationRecord.get("report")).containsKey("normalizedScenario"));
            assertTrue(setupRuntime.loadJobsFor("alice",0,10).isEmpty(),"Validation must not admit a business Job");
            assertEquals(Boolean.TRUE,environmentValidation.get("scheduleAvailable"));
            assertEquals("validated",((Map<?,?>)environmentValidation.get("liveSourceApproval")).get("status"),
                    "A catalog draft used to create a Schedule must retain its live-source approval");
            assertTrue(String.valueOf(environmentValidation.get("draftId")).matches("C[0-9A-F]{32}"));
            assertFalse(environmentValidation.containsKey("normalizedScenario"));
            assertThrows(ServerRuntime.NotFoundException.class,()->setupRuntime.getCatalogLoadDraft(String.valueOf(environmentValidation.get("draftId")),"bob"));
            com.fasterxml.jackson.databind.node.ObjectNode catalogScheduleRequest=ServerRuntime.JSON.createObjectNode();
            catalogScheduleRequest.put("name","Validated Catalog scenario");catalogScheduleRequest.put("packageId","p");
            catalogScheduleRequest.put("draftId",String.valueOf(environmentValidation.get("draftId")));
            catalogScheduleRequest.put("environment","SIT");catalogScheduleRequest.put("timezone","UTC");catalogScheduleRequest.put("cron","0 2 * * *");
            LoadSchedule catalogSnapshotSchedule=setupRuntime.createLoadSchedule(catalogScheduleRequest,"alice");
            assertNotNull(catalogSnapshotSchedule.listSummary);
            assertFalse(((List<?>)catalogSnapshotSchedule.listSummary.get("workloads")).isEmpty());
            assertEquals(ServerRuntime.JSON.writeValueAsString(catalogSnapshotSchedule.listSummary),ServerRuntime.JSON.writeValueAsString(setupRuntime.store.schedule(catalogSnapshotSchedule.id).listSummary));
            assertTrue(catalogSnapshotSchedule.catalogSnapshot);assertNull(catalogSnapshotSchedule.scenario);
            assertNotNull(catalogSnapshotSchedule.inlineScenario);assertNotNull(catalogSnapshotSchedule.expectedRevisionDigest);
            assertTrue(Boolean.TRUE.equals(setupRuntime.loadScheduleView(catalogSnapshotSchedule).get("inlineSnapshot")));
            assertFalse(setupRuntime.loadScheduleView(catalogSnapshotSchedule).containsKey("inlineScenario"));
            setupRuntime.deleteLoadSchedule(catalogSnapshotSchedule.id,"alice");
            ServerRuntime.LoadCatalogValidationException recordedInvalidValidation=assertThrows(ServerRuntime.LoadCatalogValidationException.class,
                    ()->setupRuntime.validateLoadCatalogScenario("p","load/bad.yaml","SIT","alice"));
            assertEquals(400,recordedInvalidValidation.status);assertTrue(recordedInvalidValidation.validationId.matches("V[0-9A-F]{32}"));
            Map<String,Object> invalidRecord=setupRuntime.validationRecord(recordedInvalidValidation.validationId,"alice");
            assertEquals("COMPLETED",invalidRecord.get("status"));assertEquals("INVALID",invalidRecord.get("overallStatus"));
            assertFalse(invalidRecord.containsKey("sourceRevision"),"Invalid results without a stable source revision must remain unverified");
            Map<String,Object> runNow=setupRuntime.submit("load",ServerRuntime.JSON.readTree(
                    "{\"packageId\":\"p\",\"scenario\":\"load/scenario.yaml\",\"environment\":\"SIT\"}"),"alice");
            String runNowId=String.valueOf(runNow.get("jobId"));
            long runNowDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);Map<String,Object> runNowRecord=setupRuntime.jobRecord(runNowId);
            while(!List.of("PASS","FAIL","ERROR","INVALID","CANCELLED").contains(runNowRecord.get("status"))&&System.nanoTime()<runNowDeadline) {
                Thread.sleep(20);runNowRecord=setupRuntime.jobRecord(runNowId);
            }
            assertEquals("PASS",runNowRecord.get("status"));
            Map<String,Object> runNowSummary=setupRuntime.loadJobsFor("alice",0,10).get(0);
            assertEquals("load/scenario.yaml",runNowSummary.get("scenario"));assertEquals("SIT",runNowSummary.get("environment"));

            Map<String,Object> sensitiveWorkload=new java.util.LinkedHashMap<>();
            sensitiveWorkload.put("id","sensitive-snapshot");
            sensitiveWorkload.put("target",Map.of("type","template","id","SCHEDULED"));
            sensitiveWorkload.put("load",Map.of("users",1,"duration","1s"));
            sensitiveWorkload.put("inputs",Map.of("password","inline-secret"));
            Map<String,Object> sensitiveScenario=Map.of("schemaVersion","att-load/v1.6","workloads",List.of(sensitiveWorkload));
            com.fasterxml.jackson.databind.node.ObjectNode sensitiveDraftRequest=ServerRuntime.JSON.createObjectNode();
            sensitiveDraftRequest.put("packageId","p");sensitiveDraftRequest.set("scenario",ServerRuntime.JSON.valueToTree(sensitiveScenario));
            Map<String,Object> sensitiveDraft=setupRuntime.createAdvancedLoadDraft(sensitiveDraftRequest,"alice");
            assertFalse(sensitiveDraft.toString().contains("inline-secret"),"The validated draft preview must not disclose the classified input.");
            assertFalse(sensitiveDraft.containsKey("containsSensitiveValues"),"Internal classification metadata must not become part of the public draft API.");
            JsonNode sensitiveScheduleRequest=ServerRuntime.JSON.readTree("{\"name\":\"Sensitive draft\",\"packageId\":\"p\",\"draftId\":\""
                    +sensitiveDraft.get("draftId")+"\",\"timezone\":\"UTC\",\"cron\":\"0 2 * * *\"}");
            IllegalArgumentException sensitiveScheduleError=assertThrows(IllegalArgumentException.class,
                    ()->setupRuntime.createLoadSchedule(sensitiveScheduleRequest,"alice"));
            assertTrue(sensitiveScheduleError.getMessage().contains("cannot store credentials"));
            assertTrue(setupRuntime.loadSchedules().isEmpty(),"Sensitive inline values must be rejected before the schedule definition is persisted.");

            Map<String,Object> safeScenario=Map.of("schemaVersion","att-load/v1.6","workloads",List.of(
                    Map.of("id","saved","target",Map.of("type","template","id","SCHEDULED"),
                            "vars",Map.of("reference","private-reference-xyz"),
                            "load",Map.of("arrivalRate","100/s","maxConcurrent",2,"overloadPolicy","drop","duration","1s"))));
            com.fasterxml.jackson.databind.node.ObjectNode authored=ServerRuntime.JSON.createObjectNode();
            authored.put("packageId","p");authored.put("environment","SIT");authored.set("scenario",ServerRuntime.JSON.valueToTree(safeScenario));
            Map<String,Object> validated;
            try { validated=setupRuntime.createAdvancedLoadDraft(authored,"alice"); }
            catch(ServerRuntime.DraftValidationException invalid) { throw new AssertionError(invalid.diagnostics.toString(),invalid); }
            com.fasterxml.jackson.databind.node.ObjectNode save=ServerRuntime.JSON.createObjectNode();save.put("name","Saved");save.put("draftId",String.valueOf(validated.get("draftId")));
            String savedId=String.valueOf(setupRuntime.saveLoadScenario(save,"alice").get("id"));
            assertThrows(ServerRuntime.NotFoundException.class,()->setupRuntime.validateSavedLoadScenario(savedId,1,"bob"));
            Map<String,Object> savedDraft=setupRuntime.validateSavedLoadScenario(savedId,1,"alice");
            JsonNode savedScheduleRequest=ServerRuntime.JSON.readTree("{\"name\":\"Saved snapshot\",\"packageId\":\"p\",\"draftId\":\""+savedDraft.get("draftId")+"\",\"timezone\":\"UTC\",\"cron\":\"0 2 * * *\"}");
            LoadSchedule retainedSchedule=setupRuntime.createLoadSchedule(savedScheduleRequest,"alice");
            assertEquals(savedId,retainedSchedule.savedScenarioId);assertEquals(1L,retainedSchedule.savedScenarioRevision);
            SavedLoadScenario changedSaved=setupRuntime.store.savedLoadScenario(savedId,"container:alice");changedSaved.revision=2;
            changedSaved.authoredJson=changedSaved.authoredJson.replace("100/s","150/s");
            assertTrue(setupRuntime.store.updateSavedLoadScenario(changedSaved,1));
            JsonNode staleRun=ServerRuntime.JSON.readTree("{\"packageId\":\"p\",\"draftId\":\""+savedDraft.get("draftId")+"\"}");
            assertThrows(ServerRuntime.SavedScenarioConflictException.class,()->setupRuntime.submitAdvancedLoadDraft(staleRun,"alice"));
            assertThrows(ServerRuntime.SavedScenarioConflictException.class,()->setupRuntime.createLoadSchedule(savedScheduleRequest,"alice"));
            assertEquals(1,setupRuntime.loadSchedules().size());
            Map<String,Object> currentDraft=setupRuntime.validateSavedLoadScenario(savedId,2,"alice");
            assertTrue(String.valueOf(currentDraft.get("previewYaml")).contains("150/s"));
            assertNotNull(retainedSchedule.expectedRevisionDigest);assertNotNull(retainedSchedule.inlineScenario);
            assertEquals(savedId,setupRuntime.loadScheduleView(retainedSchedule,"alice").get("savedScenarioId"));
            assertFalse(setupRuntime.loadScheduleView(retainedSchedule,"bob").containsKey("savedScenarioId"));
            assertTrue(setupRuntime.store.deleteSavedLoadScenario(savedId,"container:alice",2));
            assertEquals(retainedSchedule.inlineScenario,setupRuntime.store.schedule(retainedSchedule.id).inlineScenario);
            long idleDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
            while(((Number)setupRuntime.counts().get("activeWorkers")).intValue()>0&&System.nanoTime()<idleDeadline)Thread.sleep(10);
            assertEquals(0,((Number)setupRuntime.counts().get("activeWorkers")).intValue());
            Map<String,Object> retainedOccurrence=setupRuntime.triggerLoadSchedule(retainedSchedule.id,"alice");
            assertEquals("submitted",retainedOccurrence.get("status"),retainedOccurrence.toString());
            String retainedJobId=String.valueOf(retainedOccurrence.get("jobId"));
            long retainedDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
            Map<String,Object> retainedRecord=setupRuntime.jobRecord(retainedJobId);
            while(!List.of("PASS","FAIL","ERROR","INVALID","CANCELLED").contains(retainedRecord.get("status"))&&System.nanoTime()<retainedDeadline) {
                Thread.sleep(20);retainedRecord=setupRuntime.jobRecord(retainedJobId);
            }
            assertEquals("PASS",retainedRecord.get("status"),String.valueOf(setupRuntime.resultRecord(retainedJobId)));
            assertTrue(String.valueOf(setupRuntime.store.executionSpec(retainedJobId).get("spec")).contains("100/s"));
            idleDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
            while(((Number)setupRuntime.counts().get("activeWorkers")).intValue()>0&&System.nanoTime()<idleDeadline)Thread.sleep(10);
            assertEquals(0,((Number)setupRuntime.counts().get("activeWorkers")).intValue());
            LoadSchedule originalDefinition=setupRuntime.store.schedule(retainedSchedule.id);
            JsonNode edit=ServerRuntime.JSON.readTree("{\"expectedDefinitionVersion\":"+originalDefinition.definitionVersion+",\"overrides\":{\"workloads\":[{\"id\":\"saved\",\"load\":{\"arrivalRate\":\"150/s\"}}]}}");
            Map<String,Object> review=setupRuntime.createScheduleExecutionDraft(retainedSchedule.id,edit,"alice");
            Map<String,Object> competingReview=setupRuntime.createScheduleExecutionDraft(retainedSchedule.id,edit,"alice");
            assertTrue(String.valueOf(review.get("preview")).contains("150/s"));
            JsonNode apply=ServerRuntime.JSON.readTree("{\"draftId\":\""+review.get("draftId")+"\",\"expectedDefinitionVersion\":"+originalDefinition.definitionVersion+",\"confirm\":true}");
            assertThrows(ServerRuntime.NotFoundException.class,()->setupRuntime.replaceScheduleExecution(retainedSchedule.id,apply,"bob"));
            LoadSchedule replacement=setupRuntime.replaceScheduleExecution(retainedSchedule.id,apply,"alice");
            assertEquals(originalDefinition.id,replacement.id);assertEquals(originalDefinition.nextRunAt,replacement.nextRunAt);
            assertEquals(originalDefinition.enabled,replacement.enabled);assertEquals(2,replacement.snapshotVersion);
            Map<String,Object> change=replacement.snapshotHistory.get(replacement.snapshotHistory.size()-1);
            assertEquals(1,((Number)change.get("previousVersion")).intValue());assertEquals(2,((Number)change.get("version")).intValue());
            assertEquals("LOAD execution snapshot replaced",change.get("changeSummary"));
            assertFalse(change.toString().contains("150/s"));assertFalse(change.toString().contains("inline-secret"));
            assertTrue(replacement.inlineScenario.toString().contains("150/s"));
            String originalSpec=setupRuntime.store.executionSpec(retainedJobId).get("spec");
            assertTrue(originalSpec.contains("100/s"));
            assertEquals(1,ServerRuntime.JSON.readTree(originalSpec).path("scheduleSnapshot").path("version").asLong());
            assertThrows(ServerRuntime.NotFoundException.class,()->setupRuntime.replaceScheduleExecution(retainedSchedule.id,apply,"alice"));
            JsonNode staleApply=ServerRuntime.JSON.readTree("{\"draftId\":\""+competingReview.get("draftId")+"\",\"expectedDefinitionVersion\":"+originalDefinition.definitionVersion+",\"confirm\":true}");
            assertThrows(ServerRuntime.ScheduleConflictException.class,()->setupRuntime.replaceScheduleExecution(retainedSchedule.id,staleApply,"alice"));
            JsonNode sharedEdit=ServerRuntime.JSON.readTree("{\"expectedDefinitionVersion\":"+replacement.definitionVersion+",\"overrides\":{\"workloads\":[{\"id\":\"saved\",\"load\":{\"arrivalRate\":\"160/s\"}}]}}");
            Map<String,Object> sharedReview=setupRuntime.createScheduleExecutionDraft(retainedSchedule.id,sharedEdit,"bob");
            assertTrue(String.valueOf(sharedReview.get("draftId")).startsWith("P"));
            assertFalse(sharedReview.toString().contains("draftId=A"));
            assertFalse(sharedReview.toString().contains("package-sidecar-secret"));
            assertFalse(sharedReview.toString().contains("private-reference-xyz"));
            assertTrue(String.valueOf(sharedReview.get("preview")).contains("160/s"));
            assertThrows(ServerRuntime.NotFoundException.class,()->setupRuntime.getDraft(String.valueOf(sharedReview.get("draftId")),"bob"));
            JsonNode sharedApply=ServerRuntime.JSON.readTree("{\"draftId\":\""+sharedReview.get("draftId")+"\",\"expectedDefinitionVersion\":"+replacement.definitionVersion+",\"confirm\":true}");
            assertThrows(ServerRuntime.NotFoundException.class,()->setupRuntime.replaceScheduleExecution(retainedSchedule.id,sharedApply,"alice"));
            LoadSchedule sharedReplacement=setupRuntime.replaceScheduleExecution(retainedSchedule.id,sharedApply,"bob");
            assertEquals(retainedSchedule.id,sharedReplacement.id);assertEquals(originalDefinition.nextRunAt,sharedReplacement.nextRunAt);
            assertEquals("alice",sharedReplacement.executionPrincipal);assertEquals("bob",sharedReplacement.updatedBy);
            assertTrue(sharedReplacement.inlineScenario.toString().contains("160/s"));
            setupRuntime.deleteLoadSchedule(retainedSchedule.id,"alice");

            Map<String,Object> mixScenario=Map.of("schemaVersion","att-load/v1.6","workloads",List.of(Map.of(
                    "id","mixed","mix",List.of(
                            Map.of("id","first","weight",40,"target",Map.of("type","template","id","SCHEDULED"),"vars",Map.of("reference","mix-private-value")),
                            Map.of("id","second","weight",60,"target",Map.of("type","template","id","SCHEDULED"))),
                    "load",Map.of("users",1,"duration","1s"))),
                    "thresholds",Map.of("errorRate","<= 1%"),"evidence",Map.of("mode","failures"));
            var mixRequest=ServerRuntime.JSON.createObjectNode();mixRequest.put("packageId","p");mixRequest.set("scenario",ServerRuntime.JSON.valueToTree(mixScenario));
            Map<String,Object> mixDraft=setupRuntime.createAdvancedLoadDraft(mixRequest,"alice");
            JsonNode mixScheduleRequest=ServerRuntime.JSON.readTree("{\"name\":\"Mix snapshot\",\"packageId\":\"p\",\"draftId\":\""+mixDraft.get("draftId")+"\",\"timezone\":\"UTC\",\"cron\":\"0 2 * * *\"}");
            LoadSchedule mixSchedule=setupRuntime.createLoadSchedule(mixScheduleRequest,"alice");
            mixSchedule.listSummary=Map.of(); // Older stored schedules lack the new mix projection.
            setupRuntime.store.saveSchedule(mixSchedule);
            assertFalse(setupRuntime.loadScheduleListView(mixSchedule,"alice").containsKey("executionSettings"),
                    "List responses must stay summary-only even for the schedule owner");
            assertFalse(setupRuntime.loadScheduleListView(mixSchedule,"alice").containsKey("canEditAdvancedSettings"));
            Map<String,Object> aliceDetail=setupRuntime.loadScheduleView(mixSchedule,"alice");
            assertEquals(Boolean.TRUE,aliceDetail.get("canEditAdvancedSettings"));
            @SuppressWarnings("unchecked") Map<String,Object> ownerSettings=(Map<String,Object>)aliceDetail.get("executionSettings");
            assertNotNull(ownerSettings);assertEquals("<= 1%",((Map<?,?>)ownerSettings.get("thresholds")).get("errorRate"));
            assertEquals("failures",((Map<?,?>)ownerSettings.get("evidence")).get("mode"));
            Map<String,Object> bobDetail=setupRuntime.loadScheduleView(mixSchedule,"bob");
            assertEquals(Boolean.FALSE,bobDetail.get("canEditAdvancedSettings"));
            assertFalse(bobDetail.containsKey("executionSettings"),
                    "Shared operators must not receive another principal's private advanced settings");
            assertFalse(setupRuntime.loadScheduleListView(mixSchedule,"bob").containsKey("executionSettings"));
            String view=bobDetail.toString();
            assertTrue(view.contains("mixEntries"));assertTrue(view.contains("weight=40"));assertFalse(view.contains("mix-private-value"));
            assertFalse(view.contains("errorRate"));assertFalse(view.contains("failures"));
            JsonNode bobAdvanced=ServerRuntime.JSON.readTree("{\"expectedDefinitionVersion\":"+mixSchedule.definitionVersion+",\"overrides\":{\"thresholds\":{\"errorRate\":\"<= 0.1%\"}}}");
            IllegalArgumentException bobAdvancedDenied=assertThrows(IllegalArgumentException.class,
                    ()->setupRuntime.createScheduleExecutionDraft(mixSchedule.id,bobAdvanced,"bob"));
            assertTrue(bobAdvancedDenied.getMessage().contains("could not be validated")||bobAdvancedDenied.getMessage().contains("Advanced LOAD"),
                    bobAdvancedDenied.getMessage());
            JsonNode bobWorkloadAdvanced=ServerRuntime.JSON.readTree("{\"expectedDefinitionVersion\":"+mixSchedule.definitionVersion+",\"overrides\":{\"workloads\":[{\"id\":\"mixed\",\"thresholds\":{\"errorRate\":\"<= 0.1%\"}}]}}");
            IllegalArgumentException bobWorkloadDenied=assertThrows(IllegalArgumentException.class,
                    ()->setupRuntime.createScheduleExecutionDraft(mixSchedule.id,bobWorkloadAdvanced,"bob"));
            assertTrue(bobWorkloadDenied.getMessage().contains("could not be validated")||bobWorkloadDenied.getMessage().contains("Advanced LOAD"),
                    bobWorkloadDenied.getMessage());
            assertEquals("<= 1%",((Map<?,?>)setupRuntime.store.schedule(mixSchedule.id).inlineScenario.get("thresholds")).get("errorRate"));
            JsonNode mixEdit=ServerRuntime.JSON.readTree("{\"expectedDefinitionVersion\":"+mixSchedule.definitionVersion+",\"overrides\":{\"workloads\":[{\"id\":\"mixed\",\"mixEdits\":[{\"id\":\"first\",\"weight\":50}]}]}}");
            Map<String,Object> mixReview=setupRuntime.createScheduleExecutionDraft(mixSchedule.id,mixEdit,"bob");
            assertFalse(mixReview.toString().contains("mix-private-value"));assertTrue(mixReview.toString().contains("weight"));
            JsonNode mixApply=ServerRuntime.JSON.readTree("{\"draftId\":\""+mixReview.get("draftId")+"\",\"expectedDefinitionVersion\":"+mixSchedule.definitionVersion+",\"confirm\":true}");
            LoadSchedule mixedReplacement=setupRuntime.replaceScheduleExecution(mixSchedule.id,mixApply,"bob");
            JsonNode mixedResult=ServerRuntime.JSON.valueToTree(mixedReplacement.inlineScenario).path("workloads").get(0).path("mix");
            assertEquals(50,mixedResult.get(0).path("weight").asInt());assertEquals("mix-private-value",mixedResult.get(0).path("vars").path("reference").asText());
            assertEquals(60,mixedResult.get(1).path("weight").asInt());assertEquals(mixSchedule.nextRunAt,mixedReplacement.nextRunAt);
            assertEquals("<= 1%",((Map<?,?>)mixedReplacement.inlineScenario.get("thresholds")).get("errorRate"));
            assertEquals("failures",((Map<?,?>)mixedReplacement.inlineScenario.get("evidence")).get("mode"));
            LiveSourceReplayProvenance originalMixIdentity=LiveSourceReplayProvenance.parse(mixSchedule.liveSourceProvenance);
            LiveSourceReplayProvenance reviewedMixIdentity=LiveSourceReplayProvenance.parse(mixedReplacement.liveSourceProvenance);
            if(originalMixIdentity!=null&&reviewedMixIdentity!=null) {
                assertEquals(originalMixIdentity.sourceDigest,reviewedMixIdentity.sourceDigest);
                assertNotEquals(originalMixIdentity.definitionDigest,reviewedMixIdentity.definitionDigest,
                        "The replacement must persist the separately reviewed execution definition");
            }
            Map<String,Object> bareScenario=new LinkedHashMap<>(mixedReplacement.inlineScenario);
            bareScenario.remove("thresholds");bareScenario.remove("evidence");
            com.fasterxml.jackson.databind.node.ObjectNode bareDraftRequest=ServerRuntime.JSON.createObjectNode();
            bareDraftRequest.put("packageId","p");bareDraftRequest.put("environment","SIT");
            bareDraftRequest.set("scenario",ServerRuntime.JSON.valueToTree(bareScenario));
            Map<String,Object> bareDraft=setupRuntime.createAdvancedLoadDraft(bareDraftRequest,"alice");
            JsonNode bareScheduleRequest=ServerRuntime.JSON.readTree("{\"name\":\"Bare mix snapshot\",\"packageId\":\"p\",\"draftId\":\""
                    +bareDraft.get("draftId")+"\",\"timezone\":\"UTC\",\"cron\":\"0 2 * * *\"}");
            LoadSchedule bare=setupRuntime.createLoadSchedule(bareScheduleRequest,"alice");
            Map<String,Object> ownerEmpty=setupRuntime.loadScheduleView(bare,"alice");
            assertEquals(Boolean.TRUE,ownerEmpty.get("canEditAdvancedSettings"));
            assertTrue(ownerEmpty.containsKey("executionSettings"));
            assertTrue(((Map<?,?>)ownerEmpty.get("executionSettings")).isEmpty());
            JsonNode ownerAdd=ServerRuntime.JSON.readTree("{\"expectedDefinitionVersion\":"+bare.definitionVersion+",\"overrides\":{\"thresholds\":{\"errorRate\":\"<= 2%\"}}}");
            Map<String,Object> ownerReview=setupRuntime.createScheduleExecutionDraft(bare.id,ownerAdd,"alice");
            JsonNode ownerApply=ServerRuntime.JSON.readTree("{\"draftId\":\""+ownerReview.get("draftId")+"\",\"expectedDefinitionVersion\":"+bare.definitionVersion+",\"confirm\":true}");
            LoadSchedule ownerAdded=setupRuntime.replaceScheduleExecution(bare.id,ownerApply,"alice");
            assertEquals("<= 2%",((Map<?,?>)ownerAdded.inlineScenario.get("thresholds")).get("errorRate"));
            setupRuntime.deleteLoadSchedule(bare.id,"alice");setupRuntime.deleteLoadSchedule(mixSchedule.id,"alice");

            LoadSchedule packageSchedule=setupRuntime.createLoadSchedule(request,"alice");
            JsonNode packageEdit=ServerRuntime.JSON.readTree("{\"expectedDefinitionVersion\":"+packageSchedule.definitionVersion+",\"packageEdit\":{\"load\":{\"duration\":\"2s\"}}}");
            Map<String,Object> packageReview=setupRuntime.createScheduleExecutionDraft(packageSchedule.id,packageEdit,"alice");
            JsonNode packageApply=ServerRuntime.JSON.readTree("{\"draftId\":\""+packageReview.get("draftId")+"\",\"expectedDefinitionVersion\":"+packageSchedule.definitionVersion+",\"confirm\":true}");
            LoadSchedule editedPackage=setupRuntime.replaceScheduleExecution(packageSchedule.id,packageApply,"alice");
            assertEquals("load/scenario.yaml",editedPackage.scenario);assertNull(editedPackage.inlineScenario);
            assertEquals("2s",editedPackage.load.get("duration"));assertEquals(packageSchedule.nextRunAt,editedPackage.nextRunAt);
            assertEquals(2,editedPackage.snapshotVersion);
            Map<String,Object> packageChange=editedPackage.snapshotHistory.get(editedPackage.snapshotHistory.size()-1);
            assertEquals(1,((Number)packageChange.get("previousVersion")).intValue());
            assertEquals("Package scenario settings replaced",packageChange.get("changeSummary"));
            assertFalse(packageChange.toString().contains("scenario.yaml"));
            setupRuntime.deleteLoadSchedule(packageSchedule.id,"alice");

            Map<String,Object> preview=setupRuntime.previewLoadSchedule(ServerRuntime.JSON.readTree("{\"timezone\":\"Asia/Hong_Kong\",\"cron\":\"0 2 * * *\"}"));
            assertEquals("Asia/Hong_Kong",preview.get("timezone"));assertEquals("2026-10-12T18:00:00Z",preview.get("nextRunAt"));
            assertEquals(5,((List<?>)preview.get("nextOccurrences")).size());
            assertEquals(preview.get("nextRunAt"),((List<?>)preview.get("nextOccurrences")).get(0));
            ServerRuntime.DraftValidationException invalid=assertThrows(ServerRuntime.DraftValidationException.class,()->setupRuntime.createLoadSchedule(
                    ServerRuntime.JSON.readTree("{\"name\":\"Bad scenario\",\"packageId\":\"p\",\"scenario\":\"load/bad.yaml\",\"timezone\":\"UTC\",\"cron\":\"0 2 * * *\"}"),"operator"));
            assertFalse(invalid.diagnostics.isEmpty());
            assertThrows(IllegalArgumentException.class,()->setupRuntime.createLoadSchedule(ServerRuntime.JSON.readTree(
                    "{\"name\":\"Over cap\",\"packageId\":\"p\",\"scenario\":\"load/scenario.yaml\",\"timezone\":\"UTC\",\"cron\":\"0 2 * * *\",\"maxConcurrentRuns\":2}"),"operator"));
            LoadSchedule created=setupRuntime.createLoadSchedule(request,"alice");scheduleId=created.id;

            Map<String,Object> resourcePage=setupRuntime.inspectResource("p","list","template",null,null,10,null,"alice");
            @SuppressWarnings("unchecked") List<Map<String,Object>> resources=(List<Map<String,Object>>)resourcePage.get("items");
            String resourceId=String.valueOf(resources.get(0).get("resourceId"));
            Map<String,Object> form=setupRuntime.inspectDebugForm("p","template",resourceId,"SIT","alice");
            assertTrue(form.toString().contains("@{edda.currency}"),"Ordinary sidecar expressions remain visible with masking enabled.");
            assertFalse(form.toString().contains("package-sidecar-secret"),"Password defaults remain protected in the safe form projection.");
            com.fasterxml.jackson.databind.node.ObjectNode debugDraftRequest=ServerRuntime.JSON.createObjectNode();debugDraftRequest.put("packageId","p");debugDraftRequest.put("environment","SIT");
            debugDraftRequest.set("target",ServerRuntime.JSON.valueToTree(Map.of("type","template","id","SCHEDULED")));
            debugDraftRequest.set("input",ServerRuntime.JSON.valueToTree(form.get("input")));
            Map<String,Object> debugDraft;
            try { debugDraft=setupRuntime.createDebugDraft(debugDraftRequest,"alice"); }
            catch(ServerRuntime.DraftValidationException invalidDebugDraft) { throw new AssertionError(invalidDebugDraft.diagnostics.toString(),invalidDebugDraft); }
            assertTrue(debugDraft.toString().contains("@{edda.currency}"));
            assertFalse(debugDraft.toString().contains("package-sidecar-secret"));
            String debugDraftId=String.valueOf(debugDraft.get("draftId"));
            JsonNode debugScheduleRequest=ServerRuntime.JSON.readTree("{\"name\":\"Nightly Debug\",\"packageId\":\"p\",\"jobType\":\"debug\",\"draftId\":\""
                    +debugDraftId+"\",\"environment\":\"SIT\",\"timezone\":\"UTC\",\"cron\":\"0 2 * * *\",\"enabled\":false}");
            LoadSchedule debugSchedule=setupRuntime.createLoadSchedule(debugScheduleRequest,"alice");debugScheduleId=debugSchedule.id;
            assertEquals("debug",debugSchedule.effectiveJobType());
            assertTrue(debugSchedule.inlineDebugInput.toString().contains("@{edda.currency}"));
            assertTrue(debugSchedule.inlineDebugInput.toString().contains("$attDebugKeepDefault"));
            assertFalse(debugSchedule.inlineDebugInput.toString().contains("package-sidecar-secret"));
            Map<String,Object> publicDebugSchedule=setupRuntime.loadScheduleView(debugSchedule);
            assertEquals(Map.of("type","template","id","SCHEDULED"),publicDebugSchedule.get("debugTarget"));
            assertFalse(publicDebugSchedule.containsKey("inlineDebugInput"));assertFalse(publicDebugSchedule.containsKey("expectedRevisionDigest"));
            assertFalse(publicDebugSchedule.containsKey("debugResourceId"));assertFalse(publicDebugSchedule.toString().contains("package-sidecar-secret"));

            // Unified RUN uses the same resource binding, protected defaults and Worker engine.
            com.fasterxml.jackson.databind.node.ObjectNode runRequest=debugDraftRequest.deepCopy();
            runRequest.put("schemaVersion",RunDefinition.VERSION);runRequest.put("executionType","run");
            runRequest.set("options",ServerRuntime.JSON.valueToTree(Map.of("debug",false)));
            Map<String,Object> runDraft=setupRuntime.createRunDraft(runRequest,"alice");
            String runDraftId=String.valueOf(runDraft.get("draftId"));
            assertEquals("run",runDraft.get("executionType"));
            assertFalse(runDraft.toString().contains("package-sidecar-secret"));
            assertThrows(ServerRuntime.NotFoundException.class,()->setupRuntime.getRunDraft(runDraftId,"bob"));
            com.fasterxml.jackson.databind.node.ObjectNode runScheduleRequest=ServerRuntime.JSON.createObjectNode();
            runScheduleRequest.put("name","Unified RUN");runScheduleRequest.put("packageId","p");runScheduleRequest.put("executionType","run");
            runScheduleRequest.put("draftId",runDraftId);runScheduleRequest.put("environment","SIT");
            runScheduleRequest.put("timezone","UTC");runScheduleRequest.put("cron","0 2 * * *");
            LoadSchedule runSchedule=setupRuntime.createLoadSchedule(runScheduleRequest,"alice");
            assertEquals("run",runSchedule.effectiveJobType());
            assertFalse(setupRuntime.loadScheduleView(runSchedule).containsKey("runInput"));
            assertFalse(runSchedule.runInput.toString().contains("package-sidecar-secret"));
            assertTrue(runSchedule.runInput.toString().contains("$attDebugKeepDefault"));
            assertEquals("run",setupRuntime.loadScheduleView(runSchedule).get("executionType"));
            assertEquals(Map.of("debug",Boolean.FALSE,"failFast",Boolean.FALSE),setupRuntime.loadScheduleView(runSchedule).get("runOptions"));
            assertEquals("RUN renamed",setupRuntime.updateLoadSchedule(runSchedule.id,ServerRuntime.JSON.readTree("{\"name\":\"RUN renamed\"}"),"alice").name);
            assertThrows(IllegalArgumentException.class,()->setupRuntime.updateLoadSchedule(runSchedule.id,ServerRuntime.JSON.readTree("{\"environment\":\"UAT\"}"),"alice"));
            Map<String,Object> runOccurrence=setupRuntime.triggerLoadSchedule(runSchedule.id,"alice");
            assertEquals("submitted",runOccurrence.get("status"),runOccurrence.toString());
            String runJobId=String.valueOf(runOccurrence.get("jobId"));
            long runDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
            Map<String,Object> runRecord=setupRuntime.jobRecord(runJobId);
            while(!List.of("PASS","FAIL","ERROR","INVALID","CANCELLED").contains(runRecord.get("status"))&&System.nanoTime()<runDeadline) {
                Thread.sleep(20);runRecord=setupRuntime.jobRecord(runJobId);
            }
            assertEquals("PASS",runRecord.get("status"),setupRuntime.resultRecord(runJobId).toString());
            assertEquals("run",runRecord.get("command"));assertEquals("alice",runRecord.get("principal"));
            LoadSchedule runCurrent=setupRuntime.store.schedule(runSchedule.id);
            JsonNode runEdit=ServerRuntime.JSON.readTree("{\"expectedDefinitionVersion\":"+runCurrent.definitionVersion+",\"overrides\":{\"options\":{\"debug\":false}}}");
            Map<String,Object> runReview=setupRuntime.createScheduleExecutionDraft(runSchedule.id,runEdit,"alice");
            assertFalse(runReview.toString().contains("package-sidecar-secret"));
            JsonNode runApply=ServerRuntime.JSON.readTree("{\"draftId\":\""+runReview.get("draftId")+"\",\"expectedDefinitionVersion\":"+runCurrent.definitionVersion+",\"confirm\":true}");
            LoadSchedule runReplacement=setupRuntime.replaceScheduleExecution(runSchedule.id,runApply,"alice");
            assertEquals("run",runReplacement.effectiveJobType());assertEquals(2,runReplacement.snapshotVersion);
            assertEquals(runCurrent.nextRunAt,runReplacement.nextRunAt);
            assertFalse(runReplacement.runInput.toString().contains("package-sidecar-secret"));
            setupRuntime.deleteLoadSchedule(runSchedule.id,"alice");

            com.fasterxml.jackson.databind.node.ObjectNode overrideDraftRequest=ServerRuntime.JSON.createObjectNode();overrideDraftRequest.put("packageId","p");overrideDraftRequest.put("environment","SIT");
            overrideDraftRequest.set("target",ServerRuntime.JSON.valueToTree(Map.of("type","template","id","SCHEDULED")));
            overrideDraftRequest.set("input",ServerRuntime.JSON.valueToTree(Map.of("schemaVersion","att-debug/v1.2","inputs",Map.of("currency","@{edda.currency}","password","submitted-secret"))));
            var runOverride=overrideDraftRequest.deepCopy();runOverride.put("schemaVersion",RunDefinition.VERSION);runOverride.put("executionType","run");
            runOverride.set("options",ServerRuntime.JSON.valueToTree(Map.of("debug",true)));
            Map<String,Object> privateRunDraft=setupRuntime.createRunDraft(runOverride,"alice");
            assertFalse(privateRunDraft.toString().contains("submitted-secret"));
            IllegalArgumentException privateRunSchedule=assertThrows(IllegalArgumentException.class,()->setupRuntime.createLoadSchedule(
                    ServerRuntime.JSON.valueToTree(Map.of("name","Private RUN","packageId","p","executionType","run","draftId",privateRunDraft.get("draftId"),"environment","SIT","timezone","UTC","cron","0 2 * * *")),"alice"));
            assertTrue(privateRunSchedule.getMessage().contains("cannot persist submitted sensitive values"));
            Map<String,Object> secretOverrideDraft=setupRuntime.createDebugDraft(overrideDraftRequest,"alice");
            JsonNode secretOverrideSchedule=ServerRuntime.JSON.readTree("{\"name\":\"Secret Debug\",\"packageId\":\"p\",\"jobType\":\"debug\",\"draftId\":\""
                    +secretOverrideDraft.get("draftId")+"\",\"environment\":\"SIT\",\"timezone\":\"UTC\",\"cron\":\"0 2 * * *\"}");
            IllegalArgumentException secretScheduleError=assertThrows(IllegalArgumentException.class,
                    ()->setupRuntime.createLoadSchedule(secretOverrideSchedule,"alice"));
            assertTrue(secretScheduleError.getMessage().contains("cannot persist submitted credentials"));
            assertFalse(setupRuntime.loadSchedules().stream().anyMatch(item->"Secret Debug".equals(item.name)));

            LoadSchedule edited=setupRuntime.updateLoadSchedule(scheduleId,ServerRuntime.JSON.readTree("{\"description\":\"edited description\"}"),"bob");
            assertEquals("edited description",edited.description);assertEquals("alice",edited.createdBy);assertEquals("bob",edited.updatedBy);
            assertFalse(setupRuntime.setLoadScheduleEnabled(scheduleId,false,"operator").enabled);
            assertTrue(setupRuntime.setLoadScheduleEnabled(scheduleId,true,"operator").enabled);

            // A schedule holds exactly one trigger, so an editor that switches recurrence replaces the stored trigger instead of retaining the omitted field.
            LoadSchedule triggerSwitch=setupRuntime.createLoadSchedule(ServerRuntime.JSON.readTree(
                    "{\"name\":\"Trigger switch\",\"packageId\":\"p\",\"scenario\":\"load/scenario.yaml\",\"environment\":\"SIT\",\"timezone\":\"UTC\",\"cron\":\"0 2 * * *\",\"enabled\":false}"),"alice");
            assertEquals("2026-10-13T02:00:00Z",triggerSwitch.nextRunAt);
            LoadSchedule cronToOnce=setupRuntime.updateLoadSchedule(triggerSwitch.id,ServerRuntime.JSON.readTree("{\"runAt\":\"2026-10-13T09:30:00Z\"}"),"alice");
            assertEquals("2026-10-13T09:30:00Z",cronToOnce.runAt);assertNull(cronToOnce.cron);assertEquals("2026-10-13T09:30:00Z",cronToOnce.nextRunAt);
            LoadSchedule onceToCron=setupRuntime.updateLoadSchedule(triggerSwitch.id,ServerRuntime.JSON.readTree("{\"cron\":\"30 3 * * *\"}"),"alice");
            assertEquals("30 3 * * *",onceToCron.cron);assertNull(onceToCron.runAt);assertEquals("2026-10-13T03:30:00Z",onceToCron.nextRunAt);
            assertThrows(IllegalArgumentException.class,()->setupRuntime.updateLoadSchedule(triggerSwitch.id,
                    ServerRuntime.JSON.readTree("{\"cron\":\"30 3 * * *\",\"runAt\":\"2026-10-14T09:30:00Z\"}"),"alice"));
            assertEquals("Trigger switch renamed",setupRuntime.updateLoadSchedule(triggerSwitch.id,ServerRuntime.JSON.readTree("{\"name\":\"Trigger switch renamed\"}"),"alice").name);
            assertEquals("30 3 * * *",setupRuntime.loadSchedule(triggerSwitch.id).cron);
            setupRuntime.deleteLoadSchedule(triggerSwitch.id,"alice");

            LoadSchedule completedOnce=setupRuntime.createLoadSchedule(ServerRuntime.JSON.readTree(
                    "{\"name\":\"Completed once\",\"packageId\":\"p\",\"scenario\":\"load/scenario.yaml\",\"timezone\":\"UTC\",\"runAt\":\"2026-10-13T09:30:00Z\",\"enabled\":true}"),"alice");
            completedOnce.nextRunAt=null;setupRuntime.store.saveSchedule(completedOnce);
            setupRuntime.setLoadScheduleEnabled(scheduleId,false,"alice");
            Instant beforeCompletedEdit=clock.instant();clock.current=Instant.parse("2026-10-14T00:00:00Z");
            LoadSchedule completedEdited=setupRuntime.updateLoadSchedule(completedOnce.id,ServerRuntime.JSON.readTree("""
                    {"name":"Completed once renamed","description":"Post-run notes","tags":[],"packageId":"p","jobType":"load",
                     "scenario":"load/scenario.yaml","config":"","environment":"","timezone":"UTC",
                     "runAt":"2026-10-13T09:30:00.000Z","maxConcurrentRuns":1,"load":{},"enabled":true}
                    """),"alice");
            assertEquals("Completed once renamed",completedEdited.name);assertEquals("Post-run notes",completedEdited.description);
            assertEquals("2026-10-13T09:30:00Z",completedEdited.runAt);assertNull(completedEdited.nextRunAt,"A consumed one-time schedule must remain completed after a metadata-only update.");
            clock.current=beforeCompletedEdit;
            setupRuntime.deleteLoadSchedule(completedOnce.id,"alice");
        } finally {setupRuntime.close();}

        Path noInlineConfigFile=temp.resolve("scheduled-catalog-no-inline-server.yaml");
        Files.writeString(noInlineConfigFile,"server:\n  runtimeConfigPath: "+ServerRuntimeTestSupport.yaml(runtimeConfig)+"\n  dataDir: "+ServerRuntimeTestSupport.yaml(temp.resolve("scheduled-catalog-no-inline-data"))
                +"\n  javaExecutable: "+ServerRuntimeTestSupport.yaml(javaBin)+"\n  inspection:\n    enabled: true\n    maxConcurrent: 1\n    queuedLimit: 2\n    timeoutMs: 30000\n    heapMaxMb: 256\n    redaction:\n      enabled: true\n  scheduling:\n    enabled: true\n    minimumIntervalMinutes: 1\n    maxConcurrentRuns: 1\n  inlineLoad:\n    enabled: false\nworkers:\n  maxConcurrent: 1\n  queuedLimit: 1\n  maxConcurrentLoad: 1\npackages:\n  allowedRoots:\n    - "+ServerRuntimeTestSupport.yaml(allowed)+"\n  entries:\n    p: "+ServerRuntimeTestSupport.yaml(packageRoot)+"\n");
        ServerRuntime noInlineRuntime=new ServerRuntime(ServerConfig.load(noInlineConfigFile),libs.toString(),
                builder->{builder.redirectError(ProcessBuilder.Redirect.INHERIT);return builder.start();},clock);
        try {
            Map<String,Object> validated=noInlineRuntime.validateLoadCatalogScenario("p","load/scenario.yaml","SIT","alice");
            assertEquals(Boolean.TRUE,validated.get("scheduleAvailable"),"File-backed Schedule drafts must not depend on browser Inline Load policy.");
            com.fasterxml.jackson.databind.node.ObjectNode snapshotRequest=ServerRuntime.JSON.createObjectNode();
            snapshotRequest.put("name","Catalog file snapshot");snapshotRequest.put("packageId","p");snapshotRequest.put("draftId",String.valueOf(validated.get("draftId")));
            snapshotRequest.put("environment","SIT");snapshotRequest.put("timezone","UTC");snapshotRequest.put("cron","0 2 * * *");
            LoadSchedule fileSnapshot=noInlineRuntime.createLoadSchedule(snapshotRequest,"alice");
            assertTrue(fileSnapshot.catalogSnapshot);assertNotNull(fileSnapshot.inlineScenario);
            JsonNode catalogEdit=ServerRuntime.JSON.readTree("{\"expectedDefinitionVersion\":"+fileSnapshot.definitionVersion+",\"overrides\":{\"workloads\":[{\"id\":\"scheduled-smoke\",\"load\":{\"users\":2}}]}}");
            Map<String,Object> sharedCatalogReview=noInlineRuntime.createScheduleExecutionDraft(fileSnapshot.id,catalogEdit,"bob");
            assertFalse(sharedCatalogReview.toString().contains("package-sidecar-secret"));
            assertThrows(ServerRuntime.NotFoundException.class,()->noInlineRuntime.getDraft(String.valueOf(sharedCatalogReview.get("draftId")),"bob"));
            JsonNode sensitiveCatalogEdit=ServerRuntime.JSON.readTree("{\"expectedDefinitionVersion\":"+fileSnapshot.definitionVersion+",\"overrides\":{\"workloads\":[{\"id\":\"scheduled-smoke\",\"inputs\":{\"password\":\"catalog-secret\"}}]}}");
            assertThrows(IllegalArgumentException.class,()->noInlineRuntime.createScheduleExecutionDraft(fileSnapshot.id,sensitiveCatalogEdit,"alice"));
            assertEquals(fileSnapshot.snapshotVersion,noInlineRuntime.store.schedule(fileSnapshot.id).snapshotVersion);
            Map<String,Object> catalogReview=noInlineRuntime.createScheduleExecutionDraft(fileSnapshot.id,catalogEdit,"alice");
            Map<String,Object> competingCatalogReview=noInlineRuntime.createScheduleExecutionDraft(fileSnapshot.id,catalogEdit,"alice");
            assertFalse(catalogReview.toString().contains("package-sidecar-secret"));
            JsonNode catalogApply=ServerRuntime.JSON.readTree("{\"draftId\":\""+catalogReview.get("draftId")+"\",\"expectedDefinitionVersion\":"+fileSnapshot.definitionVersion+",\"confirm\":true}");
            LoadSchedule catalogReplacement=noInlineRuntime.replaceScheduleExecution(fileSnapshot.id,catalogApply,"alice");
            assertTrue(catalogReplacement.catalogSnapshot);assertNull(catalogReplacement.scenario);
            assertEquals(fileSnapshot.nextRunAt,catalogReplacement.nextRunAt);assertEquals(2,catalogReplacement.snapshotVersion);
            assertEquals(2,ServerRuntime.JSON.valueToTree(catalogReplacement.inlineScenario).path("workloads").get(0).path("load").path("users").asInt());
            JsonNode staleCatalogApply=ServerRuntime.JSON.readTree("{\"draftId\":\""+competingCatalogReview.get("draftId")+"\",\"expectedDefinitionVersion\":"+fileSnapshot.definitionVersion+",\"confirm\":true}");
            assertThrows(ServerRuntime.ScheduleConflictException.class,()->noInlineRuntime.replaceScheduleExecution(fileSnapshot.id,staleCatalogApply,"alice"));
            Map<String,Object> catalogOccurrence=noInlineRuntime.triggerLoadSchedule(fileSnapshot.id,"alice");
            assertEquals("submitted",catalogOccurrence.get("status"),catalogOccurrence.toString());
            String catalogJobId=String.valueOf(catalogOccurrence.get("jobId"));
            long catalogDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);Map<String,Object> catalogRecord=noInlineRuntime.jobRecord(catalogJobId);
            while(!List.of("PASS","FAIL","ERROR","INVALID","CANCELLED").contains(catalogRecord.get("status"))&&System.nanoTime()<catalogDeadline) {
                Thread.sleep(20);catalogRecord=noInlineRuntime.jobRecord(catalogJobId);
            }
            assertEquals("PASS",catalogRecord.get("status"),String.valueOf(noInlineRuntime.resultRecord(catalogJobId)));
            JsonNode catalogSpec=ServerRuntime.JSON.readTree(noInlineRuntime.store.executionSpec(catalogJobId).get("spec"));
            assertEquals(2,catalogSpec.path("definition").path("scenario").path("workloads").get(0).path("load").path("users").asInt());
            assertEquals(2,catalogSpec.path("scheduleSnapshot").path("version").asInt());
            assertThrows(ServerRuntime.InlineLoadDisabledException.class,()->noInlineRuntime.createAdvancedLoadDraft(
                    ServerRuntime.JSON.readTree("{\"packageId\":\"p\",\"scenario\":{\"schemaVersion\":\"att-load/v1.7\",\"workloads\":[]}}"),"alice"));
        } finally {noInlineRuntime.close();}

        Path localConfigFile=temp.resolve("scheduled-local-auth.yaml");
        Files.writeString(localConfigFile,Files.readString(configFile).replace("server:\n","server:\n  auth:\n    mode: local\n")
                .replace(ServerRuntimeTestSupport.yaml(data),ServerRuntimeTestSupport.yaml(temp.resolve("scheduled-local-auth-data"))));
        ServerRuntime localRuntime=new ServerRuntime(ServerConfig.load(localConfigFile),libs.toString(),
                builder->{builder.redirectError(ProcessBuilder.Redirect.INHERIT);return builder.start();},clock);
        try {
            localRuntime.store.createAuthUser("alice","Alice","unused","USER","csrf");
            localRuntime.store.createAuthUser("bob","Bob","unused","USER","csrf");
            localRuntime.store.createAuthUser("admin","Admin","unused","ADMIN","csrf");
            LoadSchedule localSchedule=localRuntime.createLoadSchedule(request,"alice");
            JsonNode localEdit=ServerRuntime.JSON.readTree("{\"expectedDefinitionVersion\":"+localSchedule.definitionVersion+",\"packageEdit\":{\"load\":{\"duration\":\"2s\"}}}");
            assertThrows(ServerRuntime.NotFoundException.class,()->localRuntime.createScheduleExecutionDraft(localSchedule.id,localEdit,"admin"));
            Map<String,Object> localReview=localRuntime.createScheduleExecutionDraft(localSchedule.id,localEdit,"bob");
            assertEquals(localSchedule.expectedRevisionDigest,localReview.get("revisionDigest"),
                    "Revalidating the retained Package snapshot must preserve the Schedule's accepted revision across storage paths");
            JsonNode localApply=ServerRuntime.JSON.readTree("{\"draftId\":\""+localReview.get("draftId")+"\",\"expectedDefinitionVersion\":"+localSchedule.definitionVersion+",\"confirm\":true}");
            localRuntime.store.setAuthActive("bob",false);
            assertThrows(ServerRuntime.NotFoundException.class,()->localRuntime.replaceScheduleExecution(localSchedule.id,localApply,"bob"));
            localRuntime.store.setAuthActive("bob",true);localRuntime.store.setAuthActive("alice",false);
            assertThrows(IllegalArgumentException.class,()->localRuntime.replaceScheduleExecution(localSchedule.id,localApply,"bob"));
            assertEquals(localSchedule.definitionVersion,localRuntime.store.schedule(localSchedule.id).definitionVersion);
            localRuntime.store.setAuthActive("alice",true);
            LoadSchedule updated=localRuntime.replaceScheduleExecution(localSchedule.id,localApply,"bob");
            assertEquals("alice",updated.executionPrincipal);assertEquals("bob",updated.updatedBy);
            assertEquals(localSchedule.nextRunAt,updated.nextRunAt);assertEquals("2s",updated.load.get("duration"));
        } finally {localRuntime.close();}

        ServerRuntime runtime=new ServerRuntime(config,libs.toString(),builder->{builder.redirectError(ProcessBuilder.Redirect.INHERIT);return builder.start();},clock);
        try {
            // Resume only after the runtime that observed the clock jump has stopped.
            // Its scheduler can still see that jump and would misfire this cron forward.
            runtime.setLoadScheduleEnabled(scheduleId,true,"alice");
            LoadSchedule restored=runtime.loadSchedule(scheduleId);
            assertEquals("alice",restored.createdBy);assertEquals("2026-10-12T18:00:00Z",restored.nextRunAt);
            Map<String,Object> occurrence=runtime.triggerLoadSchedule(scheduleId,"operator");
            assertEquals("submitted",occurrence.get("status"));String jobId=String.valueOf(occurrence.get("jobId"));
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);Map<String,Object> record=runtime.jobRecord(jobId);
            Map<?,?> acceptedSource=(Map<?,?>)record.get("sourceProvenance");
            assertNotNull(acceptedSource);List<?> acceptedDependencies=(List<?>)acceptedSource.get("dependencyClosure");
            assertTrue(acceptedDependencies.stream().filter(Map.class::isInstance).map(value->(Map<?,?>)value)
                    .anyMatch(value->"LOAD_OVERLAY".equals(String.valueOf(value.get("kind")))
                            &&"testdata/scenario-overlay.yaml".equals(value.get("canonicalPath"))));
            assertTrue(acceptedDependencies.stream().filter(Map.class::isInstance).map(value->(Map<?,?>)value)
                    .anyMatch(value->"TESTDATA".equals(String.valueOf(value.get("kind")))
                            &&"scenarioAccounts".equals(value.get("logicalId"))
                            &&"testdata/scenario-overlay.yaml".equals(value.get("canonicalPath"))));
            while(!List.of("PASS","FAIL","ERROR","INVALID","CANCELLED").contains(record.get("status"))&&System.nanoTime()<deadline) {
                Thread.sleep(20);record=runtime.jobRecord(jobId);
            }
            assertEquals("PASS",record.get("status"),"Scheduled execution must use the standard Worker and Load path; result="+runtime.resultRecord(jobId));
            assertEquals("load",record.get("command"));assertEquals("load-schedule:"+scheduleId,record.get("principal"));
            Map<String,Object> report=runtime.resultRecord(jobId);
            assertEquals("PASS",((Map<?,?>)report.get("job")).get("status"));assertNotNull(report.get("result"));
            Path output=data.resolve("jobs").resolve(jobId).resolve("output");
            long archiveDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
            while((!"READY".equals(runtime.artifactIndex(jobId).get("archiveStatus"))||Files.exists(output))&&System.nanoTime()<archiveDeadline)Thread.sleep(20);
            assertEquals("READY",runtime.artifactIndex(jobId).get("archiveStatus"));
            assertFalse(Files.exists(output),"Verified scheduled Load artifacts live only in the ZIP");
            assertFalse(((List<?>)runtime.artifactIndex(jobId).get("primaryReports")).isEmpty(),"The archived Load report is discovered independently of pagination");

            LoadSchedule restoredDebug=runtime.loadSchedule(debugScheduleId);
            assertEquals("debug",restoredDebug.effectiveJobType());assertTrue(restoredDebug.inlineDebugInput.toString().contains("@{edda.currency}"));
            assertFalse(restoredDebug.inlineDebugInput.toString().contains("package-sidecar-secret"));
            Map<String,Object> debugOccurrence=runtime.triggerLoadSchedule(debugScheduleId,"operator");
            assertEquals("submitted",debugOccurrence.get("status"));String debugJobId=String.valueOf(debugOccurrence.get("jobId"));
            long debugDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);Map<String,Object> debugRecord=runtime.jobRecord(debugJobId);
            while(!List.of("PASS","FAIL","ERROR","INVALID","CANCELLED").contains(debugRecord.get("status"))&&System.nanoTime()<debugDeadline) {
                Thread.sleep(20);debugRecord=runtime.jobRecord(debugJobId);
            }
            assertEquals("PASS",debugRecord.get("status"),"Scheduled Debug must submit a standard Debug Worker job; result="+runtime.resultRecord(debugJobId));
            assertEquals("debug",debugRecord.get("command"));assertEquals("debug-schedule:"+debugScheduleId,debugRecord.get("principal"));

            JsonNode unavailableRequest=ServerRuntime.JSON.readTree("{\"name\":\"Unavailable package\",\"packageId\":\"p\",\"scenario\":\"load/scenario.yaml\",\"timezone\":\"UTC\",\"cron\":\"0 2 * * *\"}");
            String unavailableId=runtime.createLoadSchedule(unavailableRequest,"alice").id;
            try(var paths=Files.walk(packageRoot)) {
                for(Path path:paths.sorted(java.util.Comparator.reverseOrder()).toList())Files.delete(path);
            }
            Map<String,Object> rejected=runtime.triggerLoadSchedule(unavailableId,"operator");
            assertEquals("failed-to-submit",rejected.get("status"));
            assertTrue(String.valueOf(rejected.get("reason")).contains("no longer available"));
            runtime.deleteLoadSchedule(unavailableId,"operator");
            assertThrows(ServerRuntime.NotFoundException.class,()->runtime.loadSchedule(unavailableId));
            assertEquals("failed-to-submit",runtime.loadScheduleExecutions(unavailableId,10).get(0).get("status"),"delete preserves the occurrence history");
        } finally {runtime.close();}
    }

    @Test void manualRunNowAllowsPausedScheduleButStillRejectsStaleConfigApproval() throws Exception {
        ScheduleRaceFixture fixture=scheduleRaceFixture("paused-manual-approval");
        try(ServerRuntime runtime=new ServerRuntime(fixture.config,fixture.libs)) {
            runtime.store.createAuthUser("alice","Alice","unused","USER","csrf");
            LoadSchedule active=fixture.createSchedule(runtime,false);
            runtime.setLoadScheduleEnabled(active.id,false,"alice");
            assertFalse(runtime.loadSchedule(active.id).enabled);

            Map<String,Object> submitted=runtime.triggerLoadSchedule(active.id,"alice");
            assertEquals("submitted",submitted.get("status"),
                    "Manual Run Now must work without enabling recurring Schedule execution");

            runtime.invalidateEffectiveConfiguration("p","SIT");
            ServerRuntime.JobConflictException blocked=assertThrows(ServerRuntime.JobConflictException.class,
                    ()->runtime.triggerLoadSchedule(active.id,"alice"));
            assertEquals("ATT-SCHEDULE-CONFIG-REVIEW-REQUIRED",blocked.code,
                    "Manual Run Now must not bypass Config review on paused Schedules");
        }
    }

    @Test void manualTriggerDoesNotHoldPublicationReadLockWhileWaitingForSchedulerMonitor() throws Exception {
        ScheduleRaceFixture fixture=scheduleRaceFixture("manual-scheduler-publication-order");
        try(ServerRuntime runtime=new ServerRuntime(fixture.config,fixture.libs)) {
            runtime.store.createAuthUser("alice","Alice","unused","USER","csrf");
            LoadSchedule schedule=fixture.createSchedule(runtime,false);
            var schedulerField=ServerRuntime.class.getDeclaredField("loadScheduleScheduler");
            schedulerField.setAccessible(true);
            LoadScheduleScheduler scheduler=(LoadScheduleScheduler)schedulerField.get(runtime);
            var barrierField=ServerRuntime.class.getDeclaredField("sourcePublicationBarrier");
            barrierField.setAccessible(true);
            SourcePublicationBarrier barrier=(SourcePublicationBarrier)barrierField.get(runtime);

            CountDownLatch monitorHeld=new CountDownLatch(1),releaseMonitor=new CountDownLatch(1);
            Thread holder=new Thread(()->{
                synchronized(scheduler) {
                    monitorHeld.countDown();
                    try { if(!releaseMonitor.await(20,TimeUnit.SECONDS))throw new AssertionError("Scheduler release timed out"); }
                    catch(InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                }
            },"test-hold-scheduler-monitor");
            holder.start();
            FutureTask<Map<String,Object>> manual=null;
            Thread manualThread=null;
            try {
                assertTrue(monitorHeld.await(10,TimeUnit.SECONDS));
                manual=new FutureTask<>(()->runtime.triggerLoadSchedule(schedule.id,"alice"));
                manualThread=new Thread(manual,"test-manual-trigger");
                manualThread.start();
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
                while(manualThread.getState()!=Thread.State.BLOCKED&&System.nanoTime()<deadline)
                    Thread.sleep(10);
                assertEquals(Thread.State.BLOCKED,manualThread.getState(),
                        "Manual trigger must reach the held Scheduler monitor");
                // A publication writer must not be blocked by a manual trigger whose
                // only remaining work is waiting for the Scheduler monitor.
                assertTrue(barrier.writeLock().tryLock(3,TimeUnit.SECONDS),
                        "Manual trigger holds a publication reader while waiting for the Scheduler: lock inversion");
                barrier.writeLock().unlock();
            } finally {
                releaseMonitor.countDown();
                holder.join(10000);
            }
            assertNotNull(manual);
            assertEquals("submitted",manual.get(30,TimeUnit.SECONDS).get("status"));
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String,Object> runDraftApproval(ServerRuntime runtime,String draftId) throws Exception {
        Object draft=runDraftState(runtime,draftId);
        Method accessor=draft.getClass().getDeclaredMethod("liveSourceApproval");
        accessor.setAccessible(true);
        return (Map<String,Object>)accessor.invoke(draft);
    }

    @SuppressWarnings("unchecked")
    private static void replaceRunDraftApproval(ServerRuntime runtime,String draftId,Map<String,Object> approval) throws Exception {
        Map<String,Object> drafts=(Map<String,Object>)draftMap(runtime);
        Object draft=drafts.get(draftId);
        Method replace=draft.getClass().getDeclaredMethod("withLiveSourceApproval",Map.class);
        replace.setAccessible(true);
        drafts.put(draftId,replace.invoke(draft,approval));
    }

    private static Object runDraftState(ServerRuntime runtime,String draftId) throws Exception {
        return ((Map<?,?>)draftMap(runtime)).get(draftId);
    }

    private static Object draftMap(ServerRuntime runtime) throws Exception {
        Field drafts=ServerRuntime.class.getDeclaredField("runDrafts");
        drafts.setAccessible(true);
        return drafts.get(runtime);
    }

    private ScheduleRaceFixture scheduleRaceFixture(String name) throws Exception {
        return scheduleRaceFixture(name,false);
    }

    private static String shellQuote(String value) {
        return "'"+value.replace("'","'\\''")+"'";
    }

    private ScheduleRaceFixture scheduleRaceFixture(String name,boolean inspectionEnabled) throws Exception {
        Path allowed=Files.createDirectories(temp.resolve(name+"-packages"));
        Path packageRoot=Files.createDirectories(allowed.resolve("p"));
        Files.createDirectories(packageRoot.resolve("config"));Files.createDirectories(packageRoot.resolve("testcase"));
        Files.createDirectories(packageRoot.resolve("templates/RACE"));Files.createDirectories(packageRoot.resolve("load"));
        Files.writeString(packageRoot.resolve("package.yaml"),"schemaVersion: att-package/v1\n");
        Files.writeString(packageRoot.resolve("templates/RACE/template.yaml"),"schemaVersion: att-template/v3.6\nname: RACE\n"
                +"description: Schedule race fixture\nactions:\n  ok: {type: log, message: accepted}\n");
        Files.writeString(packageRoot.resolve("load/scenario.yaml"),"schemaVersion: att-load/v1.6\nworkloads:\n"
                +"  - id: schedule-race\n    target: {type: template, id: RACE}\n    load: {users: 1, duration: 1s}\n");
        Path runtimeConfig=temp.resolve(name+"-runtime/config/config.yaml");Files.createDirectories(runtimeConfig.getParent());
        Files.writeString(runtimeConfig,"schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments: {SIT: {}}\n"
                +"testcase: {root: testcase}\ntemplates: {root: templates}\n");
        Path javaBin=Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name","").toLowerCase().contains("win")?"java.exe":"java");
        Path data=temp.resolve(name+"-data"),serverFile=temp.resolve(name+"-server.yaml");
        Files.writeString(serverFile,"server:\n  runtimeConfigPath: "+ServerRuntimeTestSupport.yaml(runtimeConfig)
                +"\n  dataDir: "+ServerRuntimeTestSupport.yaml(data)+"\n  javaExecutable: "+ServerRuntimeTestSupport.yaml(javaBin)
                +(inspectionEnabled?"\n  inspection:\n    enabled: true\n    maxConcurrent: 1\n    queuedLimit: 1\n    timeoutMs: 30000\n    heapMaxMb: 256\n":"")
                +"\n  auth: {mode: local}\n  scheduling: {enabled: true, minimumIntervalMinutes: 1, pollIntervalSeconds: 300}\n"
                +"  inlineLoad: {enabled: true, maxAggregateArrivalRatePerSecond: 200}\nworkers:\n  maxConcurrent: 1\n  queuedLimit: 2\n  maxConcurrentLoad: 1\npackages:\n"
                +"  allowedRoots: ["+ServerRuntimeTestSupport.yaml(allowed)+"]\n  entries:\n    p: "+ServerRuntimeTestSupport.yaml(packageRoot)+"\n");
        ServerConfig config=ServerConfig.load(serverFile);Path libs=Files.createDirectories(temp.resolve(name+"-lib"));
        ServerRuntimeTestSupport.addModuleJar(libs,"att-worker",Path.of("att-worker/target/classes"));
        ServerRuntimeTestSupport.addModuleJar(libs,"att-engine",Path.of("att-engine/target/classes"));
        ServerRuntimeTestSupport.addModuleJar(libs,"att-server-api",Path.of("att-server-api/target/classes"));
        ServerRuntimeTestSupport.addModuleJar(libs,"att-security",Path.of("att-security/target/classes"));
        ServerRuntimeTestSupport.addWorkerClasspathJars(libs);
        return new ScheduleRaceFixture(config,libs.toString(),packageRoot);
    }

    public static final class MalformedLoadValidationWorker {
        public static void main(String[] args)throws Exception {
            try(var input=new java.io.BufferedReader(new java.io.InputStreamReader(System.in,java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                while((line=input.readLine())!=null) {
                    JsonNode request=ServerRuntime.JSON.readTree(line);
                    Map<String,Object> inspection;
                    if("package-configuration".equals(request.path("inspectionType").asText())) {
                        Map<String,Object> evidence=new LinkedHashMap<>();
                        evidence.put("environment","SIT");evidence.put("environmentOrigin","global");
                        evidence.put("configurationIdentity","a".repeat(64));evidence.put("manifestDigest","b".repeat(64));
                        evidence.put("globalDigest","c".repeat(64));evidence.put("schemaRegistryDigest","d".repeat(64));
                        evidence.put("packageRevision","e".repeat(64));evidence.put("engineVersion","fixture");evidence.put("engineRevision","fixture");
                        evidence.put("origins",Map.of("environment","global"));
                        evidence.put("authoredPaths",Map.of("environment","config/config.yaml"));
                        inspection=evidence;
                    } else inspection=Map.of();
                    System.out.println(ServerRuntime.JSON.writeValueAsString(Map.of("type","RESULT","status","PASS","exitCode",0,
                            "result",Map.of("summary",Map.of("inspection",inspection)))));
                    System.out.flush();
                }
            }
        }
    }

    private static final class ScheduleRaceFixture {
        final ServerConfig config;final String libs;final Path packageRoot;
        ScheduleRaceFixture(ServerConfig config,String libs,Path packageRoot){this.config=config;this.libs=libs;this.packageRoot=packageRoot;}
        LoadSchedule createSchedule(ServerRuntime runtime,boolean ignorePackageChanges) throws Exception {
            var input=ServerRuntime.JSON.createObjectNode();input.put("name","Schedule race");input.put("packageId","p");
            input.put("scenario","load/scenario.yaml");input.put("environment","SIT");input.put("timezone","UTC");
            input.put("runAt",Instant.now().plusSeconds(3600).toString());input.put("enabled",true);
            if(ignorePackageChanges)input.put("packageChangePolicy","ignore");
            return runtime.createLoadSchedule(input,"alice");
        }
    }
}
