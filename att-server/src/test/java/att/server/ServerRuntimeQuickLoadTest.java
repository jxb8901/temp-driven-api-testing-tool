package att.server;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

/** Quick Load draft cases. A separate class so Surefire can run them on their own JVM. */
class ServerRuntimeQuickLoadTest {
    @TempDir Path temp;

    @Test void quickLoadDraftOmitsDebugImportsAndRunsOnlyExplicitLoadTestdata() throws Exception {
        Path allowed=Files.createDirectory(temp.resolve("quick-load-packages"));Path packageRoot=Files.createDirectory(allowed.resolve("p"));
        Path templates=Files.createDirectories(packageRoot.resolve("templates/FORM"));Files.createDirectories(packageRoot.resolve("testcase"));
        Path jobsDirectory=temp.resolve("quick-load-data/jobs");
        Path runtimeConfig=temp.resolve("quick-load-runtime/config/config.yaml");Files.createDirectories(runtimeConfig.getParent());
        Path toolScript=Files.createDirectories(packageRoot.resolve("tools")).resolve("check-load-inputs.sh");
        Files.writeString(toolScript,"#!/bin/sh\nprintf 'called\\n' >> \"$ATT_CASE_OUTPUT_DIR/tool-invocations.log\"\n[ \"$1\" = CORR-176 ] && [ \"$2\" = ARG-176 ]\n");
        toolScript.toFile().setExecutable(true);
        Files.writeString(runtimeConfig,"schemaVersion: att-config/v2.12\nenvironment: SIT\n"
                +"environments:\n  SIT: {}\ntestcase:\n  root: testcase\ntemplates:\n  root: templates\n"
                );
        Files.writeString(packageRoot.resolve("tools/echo.yaml"),"schemaVersion: att-tool/v1\nid: echo\nname: Echo\n"
                +"description: Echo typed Load values\n"
                +"command: [./tools/check-load-inputs.sh, \"\u0024{input.correlationId}\", \"\u0024{value}\"]\nstdoutFormat: text\n"
                +"arguments:\n  correlationId: {name: Correlation ID, required: false}\n"
                +"  value: {name: Value, required: true}\n");
        Files.writeString(templates.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: FORM\ndescription: Quick Load test\nactions:\n"
                +"  log:\n    type: log\n    message: '${EXEC.INPUT.value}'\n");
        Path brokenFlow=Files.createDirectories(packageRoot.resolve("templates/flows/demo")).resolve("flow.yaml");
        Files.writeString(brokenFlow,"schemaVersion: att-flow/v3.6\nid: broken.outer.v1\nname: Broken outer\ndescription: Nested dependency regression\nactions:\n"
                +"  nested:\n    type: flow\n    use: missing.inner.v1\n");
        Path debugData=Files.createDirectories(packageRoot.resolve("debug-data")).resolve("debug.yaml");
        Files.writeString(debugData,"schemaVersion: att-testdata/v1.0\nid: debugAccounts\nrecords: [{id: 17}]\n");
        Path loadData=Files.createDirectories(packageRoot.resolve("testdata")).resolve("load.yaml");
        Files.writeString(loadData,"schemaVersion: att-testdata/v1.0\nid: loadAccounts\nrecords: [{id: 42}]\n");
        Path debugSidecar=templates.resolve("debug.yaml");
        Files.writeString(debugSidecar,"schemaVersion: att-debug/v1.2\ntestdata: [debug-data/debug.yaml]\ninputs: {value: default}\nvars: {reference: REF001}\n");
        byte[] originalSidecar=Files.readAllBytes(debugSidecar);
        Path toolSidecar=Files.createDirectories(packageRoot.resolve("tools/debug")).resolve("echo.yaml");
        Files.writeString(toolSidecar,"schemaVersion: att-debug/v1.2\ninputs: {correlationId: CORR-176}\narguments: {value: ARG-176}\n");
        byte[] originalToolSidecar=Files.readAllBytes(toolSidecar);
        Path loadPolicy=Files.createDirectories(packageRoot.resolve("load")).resolve("load.visualuser.yaml");
        Files.writeString(loadPolicy,"schemaVersion: att-load/v1.6\nload: {users: 1, duration: 1s}\n");
        // Present before Server start so the initial immutable Package revision includes it.
        // Post-start mirror writes stay unpublished until an explicit configured-source import (#448).
        Path arrivalPolicy=packageRoot.resolve("load/load.arrivalrate.yaml");
        Files.writeString(arrivalPolicy,"schemaVersion: att-load/v1.6\nload: {arrivalRate: '2/s', maxConcurrent: 3, overloadPolicy: drop, duration: 2m}\n");
        Path javaBin=Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name","").toLowerCase().contains("win")?"java.exe":"java");
        Path configFile=temp.resolve("quick-load-server.yaml");Files.writeString(configFile,"server:\n  runtimeConfigPath: "+ServerRuntimeTestSupport.yaml(runtimeConfig)+"\n  dataDir: "+ServerRuntimeTestSupport.yaml(temp.resolve("quick-load-data"))+"\n  javaExecutable: "+ServerRuntimeTestSupport.yaml(javaBin)
                +"\n  auth: {mode: local}\n  packageConfiguration: {sourceEditingEnabled: true}\n  inlineLoad:\n    enabled: true\n  inspection:\n    maxConcurrent: 1\n    queuedLimit: 2\n    timeoutMs: 30000\n    heapMaxMb: 256\nworkers:\n  maxConcurrent: 1\n  queuedLimit: 2\n  maxConcurrentLoad: 1\npackages:\n  allowedRoots:\n    - "+ServerRuntimeTestSupport.yaml(allowed)+"\n  entries:\n    p:\n      path: "+ServerRuntimeTestSupport.yaml(packageRoot)+"\n      editors: [alice]\n");
        Path libs=Files.createDirectory(temp.resolve("quick-load-WEB-INF-lib"));
        ServerRuntimeTestSupport.addModuleJar(libs,"att-worker",Path.of("att-worker/target/classes"));ServerRuntimeTestSupport.addModuleJar(libs,"att-engine",Path.of("att-engine/target/classes"));
        ServerRuntimeTestSupport.addModuleJar(libs,"att-server-api",Path.of("att-server-api/target/classes"));ServerRuntimeTestSupport.addModuleJar(libs,"att-security",Path.of("att-security/target/classes"));
        String classpath=System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"));
        for(String element:classpath.split(java.util.regex.Pattern.quote(System.getProperty("path.separator")))) {
            Path candidate=Path.of(element);if(Files.isRegularFile(candidate)&&candidate.toString().endsWith(".jar")
                    &&!candidate.getFileName().toString().startsWith("att-worker-")&&!candidate.getFileName().toString().startsWith("att-engine-")) {
                Path target=libs.resolve(candidate.getFileName());try{Files.createSymbolicLink(target,candidate);}catch(Exception unsupported){Files.copy(candidate,target);}
            }
        }
        ServerRuntimeTestSupport.MutableClock clock=new ServerRuntimeTestSupport.MutableClock();AtomicInteger inspectorStarts=new AtomicInteger();
        ServerRuntime runtime=new ServerRuntime(ServerConfig.load(configFile),libs.toString(),builder->{
            if(builder.command().contains("--inspection-daemon"))inspectorStarts.incrementAndGet();
            return builder.start();
        },clock);
        try {
            runtime.store.createAuthUser("alice","Alice","unused","USER","csrf");
            runtime.store.createAuthUser("bob","Bob","unused","USER","csrf");
            Map<String,Object> selectedPolicy=runtime.inspectQuickLoadPolicy("p","arrivalRate",null,"load/load.arrivalrate.yaml","alice");
            @SuppressWarnings("unchecked") Map<String,Object> selectedPolicyBody=(Map<String,Object>)selectedPolicy.get("policy");
            @SuppressWarnings("unchecked") Map<String,Object> selectedLoad=(Map<String,Object>)selectedPolicyBody.get("load");
            assertEquals("2/s",selectedLoad.get("arrivalRate"));
            @SuppressWarnings("unchecked") List<Map<String,Object>> policyTemplates=(List<Map<String,Object>>)selectedPolicy.get("templates");
            assertTrue(policyTemplates.stream().anyMatch(item->"load/load.arrivalrate.yaml".equals(item.get("id"))));
            Map<String,Object> page=runtime.inspectResource("p","list","template",null,null,10,null,"alice");
            @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)page.get("items");
            String resourceId=String.valueOf(items.get(0).get("resourceId"));
            Map<String,Object> form=runtime.inspectQuickLoadForm("p","template",resourceId,"virtualUsers",null,"alice");
            assertEquals(Boolean.TRUE,form.get("debugLocalTestdataOmitted"));
            assertFalse(form.toString().contains("debug-data/debug.yaml"));assertFalse(form.toString().contains("debugAccounts"));
            com.fasterxml.jackson.databind.node.ObjectNode body=ServerRuntime.JSON.createObjectNode();body.put("packageId","p");
            body.set("target",ServerRuntime.JSON.valueToTree(Map.of("type","template","id","FORM")));
            body.put("model","virtualUsers");body.set("input",ServerRuntime.JSON.valueToTree(Map.of("inputs",Map.of("value","draft"),"vars",Map.of("reference","REF002"))));
            body.set("load",ServerRuntime.JSON.valueToTree(Map.of("users",1,"duration","1s")));
            body.set("testdata",ServerRuntime.JSON.valueToTree(List.of("testdata/load.yaml")));
            com.fasterxml.jackson.databind.node.ObjectNode brokenFlowBody=body.deepCopy();
            brokenFlowBody.set("target",ServerRuntime.JSON.valueToTree(Map.of("type","flow","id","broken.outer.v1")));
            ServerRuntime.DraftValidationException brokenFlowError=assertThrows(ServerRuntime.DraftValidationException.class,
                    ()->runtime.createQuickLoadDraft(brokenFlowBody,"alice"));
            assertFalse(brokenFlowError.diagnostics.isEmpty());
            assertTrue(brokenFlowError.diagnostics.toString().contains("missing.inner.v1"),brokenFlowError.diagnostics.toString());
            assertTrue(brokenFlowError.diagnostics.toString().contains("suggestion"),brokenFlowError.diagnostics.toString());
            String approvedPackageRevision=runtime.executionPackageRoot("p").getFileName().toString();
            String approvedConfigRevision=runtime.executionCentralSourceRoot().getFileName().toString();
            long beforeCapture=runtime.sourceClosureCaptureCount();
            Map<String,Object> draft=runtime.createQuickLoadDraft(body,"alice");String draftId=String.valueOf(draft.get("draftId"));
            Path dataDir=temp.resolve("quick-load-data").toRealPath();
            JobSourceClosureStore recoveredReferences=new JobSourceClosureStore(dataDir);
            assertTrue(recoveredReferences.retainedSourceRevisionIds(ChangeSetPublisher.PACKAGE_SOURCE,"p").contains(approvedPackageRevision));
            assertTrue(recoveredReferences.retainedSourceRevisionIds(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,
                    ChangeSetPublisher.CENTRAL_SCOPE_ID).contains(approvedConfigRevision));
            var cleanup=ServerRuntime.class.getDeclaredMethod("cleanupSourceHistoryScope",String.class,String.class,Path.class);
            cleanup.setAccessible(true);
            cleanup.invoke(runtime,ChangeSetPublisher.PACKAGE_SOURCE,"p",packageRoot.toRealPath());
            cleanup.invoke(runtime,ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,ChangeSetPublisher.CENTRAL_SCOPE_ID,
                    runtimeConfig.getParent().getParent().toRealPath());
            assertThrows(ServerRuntime.NotFoundException.class,()->runtime.submitQuickLoadDraft(
                    ServerRuntime.JSON.readTree("{\"packageId\":\"p\",\"draftId\":\""+draftId+"\"}"),"bob"));
            assertTrue(new JobSourceClosureStore(dataDir).retainedSourceRevisionIds(
                    ChangeSetPublisher.PACKAGE_SOURCE,"p").contains(approvedPackageRevision),
                    "a rejected admission must preserve the owner's live draft");
            assertEquals(beforeCapture+1,runtime.sourceClosureCaptureCount());
            assertEquals(1,inspectorStarts.get(),"Quick Load inspection and draft validation should reuse one bounded Inspector Worker");
            assertFalse(hasToolInvocation(jobsDirectory),"Draft validation must not invoke package Tools");
            assertFalse(draft.toString().contains("debugAccounts"));assertFalse(draft.toString().contains("testdata/load.yaml"));
            assertThrows(ServerRuntime.NotFoundException.class,()->runtime.getQuickLoadDraft(draftId,"bob"));
            assertArrayEquals(originalSidecar,Files.readAllBytes(debugSidecar),"Draft validation must leave Debug sidecars unchanged");
            Map<String,Object> accepted=runtime.submitQuickLoadDraft(ServerRuntime.JSON.readTree("{\"packageId\":\"p\",\"draftId\":\""+draftId+"\"}"),"alice");
            assertEquals(beforeCapture+1,runtime.sourceClosureCaptureCount(),"Quick Load admission reuses its approved closure");
            String jobId=String.valueOf(accepted.get("jobId"));long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);Map<String,Object> record=runtime.jobRecord(jobId);
            assertTrue(new JobSourceClosureStore(dataDir).hasOwner("job:"+jobId),"accepted Job ownership is durable");
            while(!List.of("PASS","FAIL","ERROR","INVALID","CANCELLED").contains(record.get("status"))&&System.nanoTime()<deadline){Thread.sleep(20);record=runtime.jobRecord(jobId);}
            assertEquals("PASS",record.get("status"),String.valueOf(runtime.resultRecord(jobId)));
            JobExecutionSpec spec=JobExecutionSpec.parse(runtime.store.executionSpec(jobId).get("spec"));
            JsonNode revisions=spec.path("sourceProvenance").path("revisions");
            assertEquals("p",revisions.path("packageSourceRevision").path("scopeId").asText());
            assertEquals(approvedPackageRevision,revisions.path("packageSourceRevision").path("revision").asText());
            assertEquals("central-runtime-config",revisions.path("configSource").path("scopeId").asText());
            assertEquals(approvedConfigRevision,revisions.path("configSource").path("revision").asText());
            assertEquals("load",record.get("command"));assertArrayEquals(originalSidecar,Files.readAllBytes(debugSidecar));
            long releaseDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            while(((Number)runtime.counts().get("activeWorkers")).intValue()>0&&System.nanoTime()<releaseDeadline)Thread.sleep(10);
            assertEquals(0,((Number)runtime.counts().get("activeWorkers")).intValue(),"Completed Load jobs must release admission before the stale-draft check");
            assertTrue(Files.exists(loadPolicy));

            Map<String,Object> toolScenario=Map.of("schemaVersion","att-load/v1.6","load",Map.of("users",1,"duration","1s"),
                    "workloads",List.of(Map.of("id","echo-tool","load",Map.of("users",1),
                            "target",Map.of("type","tool","id","echo","arguments",Map.of("value",Map.of("$attDebugKeepDefault","/arguments/value"))),
                            "inputs",Map.of("correlationId",Map.of("$attDebugKeepDefault","/inputs/correlationId")))));
            com.fasterxml.jackson.databind.node.ObjectNode advancedBody=ServerRuntime.JSON.createObjectNode();advancedBody.put("packageId","p");advancedBody.set("scenario",ServerRuntime.JSON.valueToTree(toolScenario));
            Map<String,Object> brokenAdvancedScenario=Map.of("schemaVersion","att-load/v1.6","load",Map.of("users",1,"duration","1s"),
                    "workloads",List.of(Map.of("id","broken-flow","load",Map.of("users",1),
                            "target",Map.of("type","flow","id","broken.outer.v1"))));
            com.fasterxml.jackson.databind.node.ObjectNode brokenAdvancedBody=advancedBody.deepCopy();
            brokenAdvancedBody.set("scenario",ServerRuntime.JSON.valueToTree(brokenAdvancedScenario));
            ServerRuntime.DraftValidationException brokenAdvancedError=assertThrows(ServerRuntime.DraftValidationException.class,
                    ()->runtime.createAdvancedLoadDraft(brokenAdvancedBody,"alice"));
            assertFalse(brokenAdvancedError.diagnostics.isEmpty());
            assertTrue(brokenAdvancedError.diagnostics.toString().contains("missing.inner.v1"),brokenAdvancedError.diagnostics.toString());
            assertEquals(1,inspectorStarts.get(),"Failed Advanced Load validation should stay on the existing Inspector");
            assertFalse(hasToolInvocation(jobsDirectory),"A rejected Advanced Load draft must not invoke package Tools");
            long beforeAdvancedCapture=runtime.sourceClosureCaptureCount();
            Map<String,Object> advancedDraft;
            try { advancedDraft=runtime.createAdvancedLoadDraft(advancedBody,"alice"); }
            catch(ServerRuntime.DraftValidationException invalid) { throw new AssertionError(invalid.diagnostics.toString(),invalid); }
            assertEquals(beforeAdvancedCapture+1,runtime.sourceClosureCaptureCount());
            String advancedDraftId=String.valueOf(advancedDraft.get("draftId"));
            assertEquals(Boolean.FALSE,advancedDraft.get("redacted"));assertTrue(advancedDraft.toString().contains("CORR-176"));assertTrue(advancedDraft.toString().contains("ARG-176"));
            assertThrows(ServerRuntime.NotFoundException.class,()->runtime.getAdvancedLoadDraft(advancedDraftId,"bob"));
            com.fasterxml.jackson.databind.node.ObjectNode save=ServerRuntime.JSON.createObjectNode();
            save.put("draftId",advancedDraftId);save.put("name","Tool scenario");save.putArray("tags").add("nightly");
            assertThrows(ServerRuntime.NotFoundException.class,()->runtime.saveLoadScenario(save,"bob"));
            Map<String,Object> saved=runtime.saveLoadScenario(save,"alice");
            String aliceSubject=runtime.store.localPreferenceSubject("alice");
            SavedLoadScenario savedRecord=runtime.store.savedLoadScenario(String.valueOf(saved.get("id")),aliceSubject);
            assertNotNull(savedRecord);assertTrue(savedRecord.authoredJson.contains("$attDebugKeepDefault"));
            assertFalse(savedRecord.authoredJson.contains("CORR-176"));assertFalse(savedRecord.authoredJson.contains("ARG-176"));
            assertNull(runtime.store.savedLoadScenario(savedRecord.id,runtime.store.localPreferenceSubject("bob")));
            com.fasterxml.jackson.databind.node.ObjectNode sensitiveBody=advancedBody.deepCopy();
            ((com.fasterxml.jackson.databind.node.ObjectNode)sensitiveBody.path("scenario").path("workloads").get(0).path("inputs")).put("password","private-value");
            long beforeSensitiveCapture=runtime.sourceClosureCaptureCount();
            Map<String,Object> sensitiveDraft=runtime.createAdvancedLoadDraft(sensitiveBody,"alice");
            assertEquals(beforeSensitiveCapture,runtime.sourceClosureCaptureCount(),"Sensitive inputs do not retain a closure");
            save.put("draftId",String.valueOf(sensitiveDraft.get("draftId")));
            assertThrows(IllegalArgumentException.class,()->runtime.saveLoadScenario(save,"alice"));
            assertEquals(1,runtime.store.savedLoadScenarioSummaries(aliceSubject,10,0).size());
            assertArrayEquals(originalToolSidecar,Files.readAllBytes(toolSidecar),"Advanced Load validation must leave Tool sidecars unchanged");
            assertEquals(1,inspectorStarts.get(),"Quick and Advanced Load validation should share the bounded Inspector Worker");
            assertFalse(hasToolInvocation(jobsDirectory),"Advanced Load draft validation must not invoke package Tools");
            Map<String,Object> advancedAccepted=runtime.submitAdvancedLoadDraft(ServerRuntime.JSON.readTree("{\"packageId\":\"p\",\"draftId\":\""+advancedDraftId+"\"}"),"alice");
            assertEquals(beforeSensitiveCapture,runtime.sourceClosureCaptureCount(),"Advanced Load admission reuses its approved closure");
            String advancedJobId=String.valueOf(advancedAccepted.get("jobId"));long advancedDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);Map<String,Object> advancedRecord=runtime.jobRecord(advancedJobId);
            while(!List.of("PASS","FAIL","ERROR","INVALID","CANCELLED").contains(advancedRecord.get("status"))&&System.nanoTime()<advancedDeadline){Thread.sleep(20);advancedRecord=runtime.jobRecord(advancedJobId);}
            assertEquals("PASS",advancedRecord.get("status"),"The executable Tool asserts it received both restored values: "+runtime.resultRecord(advancedJobId));
            long advancedReleaseDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            while(((Number)runtime.counts().get("activeWorkers")).intValue()>0&&System.nanoTime()<advancedReleaseDeadline)Thread.sleep(10);
            assertEquals(0,((Number)runtime.counts().get("activeWorkers")).intValue(),"The Advanced Load Worker must exit before the test temp directory is removed");
            com.fasterxml.jackson.databind.JsonNode advancedResult=(com.fasterxml.jackson.databind.JsonNode)
                    runtime.resultRecord(advancedJobId).get("result");
            assertTrue(advancedResult.path("summary").path("metrics").path("completed").asLong()>0,
                    "The submitted Tool workload must complete iterations: "+advancedResult);
            assertTrue(advancedResult.path("summary").path("metrics").path("success").asLong()>0,
                    "The configured Tool must receive the restored inputs and succeed: "+advancedResult);
            clearToolInvocations(jobsDirectory);
            assertArrayEquals(originalToolSidecar,Files.readAllBytes(toolSidecar));
            // Catalog discovery has no Environment; composition must still pin the selected executable revision.
            Map<String,Object> catalogPage=runtime.inspectLoadTemplates("p",null,0,100,"alice");
            assertEquals(6,((List<?>)catalogPage.get("items")).size());
            Map<String,Object> binding=Map.of("target",Map.of("type","tool","id","echo"));
            Map<String,Object> composition=Map.of("templateId","builtin:multi-vu","revision",catalogPage.get("revisionDigest"),
                    "bindings",Map.of("schemaVersion","att-load-bindings/v1","bindings",Map.of("workload-1",binding,"workload-2",binding)));
            com.fasterxml.jackson.databind.node.ObjectNode composedBody=ServerRuntime.JSON.createObjectNode();
            composedBody.put("packageId","p");composedBody.put("environment","SIT");composedBody.set("templateComposition",ServerRuntime.JSON.valueToTree(composition));
            Map<String,Object> composedDraft=runtime.createAdvancedLoadDraft(composedBody,"alice");
            assertTrue(String.valueOf(composedDraft.get("previewYaml")).contains("workload-2"));
            assertTrue(String.valueOf(composedDraft.get("previewYaml")).contains("CORR-176"));
            assertThrows(ServerRuntime.NotFoundException.class,()->runtime.getAdvancedLoadDraft(String.valueOf(composedDraft.get("draftId")),"bob"));
            assertFalse(hasToolInvocation(jobsDirectory),"Template composition validation must not invoke package Tools");
            assertEquals(0,((Number)runtime.counts().get("activeWorkers")).intValue(),"Template validation starts no execution Worker");
            composedBody.withObject("/templateComposition").put("revision","0".repeat(64));
            assertThrows(ServerRuntime.StaleCursorException.class,()->runtime.createAdvancedLoadDraft(composedBody,"alice"));

            Set<String> ownersBeforeStaleDraft=sourceOwners(dataDir);
            Map<String,Object> stale=runtime.createQuickLoadDraft(body,"alice");
            JsonNode staleSubmit=ServerRuntime.JSON.valueToTree(Map.of("packageId","p","draftId",stale.get("draftId")));
            Set<String> liveDraftOwners=new HashSet<>(sourceOwners(dataDir));
            liveDraftOwners.removeAll(ownersBeforeStaleDraft);
            assertEquals(1,liveDraftOwners.size());
            assertTrue(liveDraftOwners.iterator().next().startsWith("draft:"));
            int jobsBeforeStaleSubmit=runtime.store.list(100).size();
            Files.writeString(templates.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: FORM\ndescription: changed\nactions:\n"
                    +"  log:\n    type: log\n    message: '${EXEC.INPUT.value}'\n");

            // Gate admission before its freshness check, leaving the real publisher free to inspect its candidate.
            var lifecycleField=ServerRuntime.class.getDeclaredField("admissionLifecycle");
            lifecycleField.setAccessible(true);
            var lifecycle=(java.util.concurrent.locks.ReentrantReadWriteLock)lifecycleField.get(runtime);
            FutureTask<Map<String,Object>> admission=new FutureTask<>(()->runtime.submitQuickLoadDraft(staleSubmit,"alice"));
            Thread submitter=new Thread(admission,"quick-load-stale-admission");
            submitter.setDaemon(true);
            try {
                lifecycle.writeLock().lock();
                try {
                    submitter.start();
                    long queuedDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
                    while(!lifecycle.hasQueuedThread(submitter)&&!admission.isDone()&&System.nanoTime()<queuedDeadline)
                        java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
                    assertTrue(lifecycle.hasQueuedThread(submitter),"admission has retained its reference and is queued at the fence");
                    assertTrue(sourceOwners(dataDir).stream().anyMatch(owner->owner.startsWith("admission:")));
                    assertEquals(Boolean.TRUE,runtime.importConfiguredPackageSource(
                            "p","alice","test-import-stale-quick-load-template").get("published"));
                    assertNotEquals(approvedPackageRevision,runtime.executionPackageRoot("p").getFileName().toString());
                } finally {lifecycle.writeLock().unlock();}
                var rejected=assertThrows(java.util.concurrent.ExecutionException.class,()->admission.get(10,TimeUnit.SECONDS));
                assertInstanceOf(ServerRuntime.StaleDraftException.class,rejected.getCause());
            } finally {
                admission.cancel(true);
                submitter.join(TimeUnit.SECONDS.toMillis(10));
                assertFalse(submitter.isAlive(),"the admission thread must exit before runtime cleanup");
            }
            assertEquals(jobsBeforeStaleSubmit,runtime.store.list(100).size());
            assertTrue(Collections.disjoint(liveDraftOwners,sourceOwners(dataDir)));
            assertFalse(sourceOwners(dataDir).stream().anyMatch(owner->owner.startsWith("admission:")));

            cleanup.invoke(runtime,ChangeSetPublisher.PACKAGE_SOURCE,"p",packageRoot.toRealPath());
            cleanup.invoke(runtime,ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,ChangeSetPublisher.CENTRAL_SCOPE_ID,
                    runtimeConfig.getParent().getParent().toRealPath());
            var retainedAfterPublication=new JobSourceClosureStore(dataDir).snapshotForOwner("job:"+jobId);
            assertEquals(approvedPackageRevision,retainedAfterPublication.revisions.packageSourceRevision.revision);
            assertEquals(approvedConfigRevision,retainedAfterPublication.revisions.configSource.revision);

            Map<String,Object> expired=runtime.createQuickLoadDraft(body,"alice");
            clock.advance(Duration.ofMinutes(11));
            assertThrows(ServerRuntime.NotFoundException.class,()->runtime.getQuickLoadDraft(String.valueOf(expired.get("draftId")),"alice"));
            try(var files=Files.list(temp.resolve("quick-load-data/job-source-closures/leases"))) {
                for(Path file:files.toList()) {
                    JsonNode owners=ServerRuntime.JSON.readTree(file.toFile()).path("owners");
                    for(JsonNode owner:owners) assertFalse(owner.asText().startsWith("draft:"),"expired drafts release their references");
                }
            }
            assertTrue(new JobSourceClosureStore(dataDir).hasOwner("job:"+jobId),"draft expiry must not release the retained Job");
            Map<String,Object> cancellationDraft=runtime.createQuickLoadDraft(body,"alice");
            var workersField=ServerRuntime.class.getDeclaredField("workers");workersField.setAccessible(true);
            java.util.concurrent.ThreadPoolExecutor workers=(java.util.concurrent.ThreadPoolExecutor)workersField.get(runtime);
            CountDownLatch workerOccupied=new CountDownLatch(1),releaseWorker=new CountDownLatch(1);
            workers.execute(()->{workerOccupied.countDown();try {releaseWorker.await();}catch(InterruptedException e){Thread.currentThread().interrupt();}});
            assertTrue(workerOccupied.await(5,TimeUnit.SECONDS));
            try {
                String queued=String.valueOf(runtime.submitQuickLoadDraft(ServerRuntime.JSON.valueToTree(Map.of(
                        "packageId","p","draftId",cancellationDraft.get("draftId"))),"alice").get("jobId"));
                assertEquals("QUEUED",runtime.jobRecord(queued).get("status"));
                assertEquals("CANCELLED",runtime.cancel(queued,"alice"));
                assertTrue(new JobSourceClosureStore(dataDir).hasOwner("job:"+queued),
                        "a cancelled retained Job must keep its source owner");
            } finally {releaseWorker.countDown();}
            JsonNode expiredSubmit=ServerRuntime.JSON.valueToTree(Map.of("packageId","p","draftId",expired.get("draftId")));
            assertEquals("ATT-SERVER-DRAFT-EXPIRED",assertThrows(ServerRuntime.JobConflictException.class,
                    ()->runtime.submitQuickLoadDraft(expiredSubmit,"alice")).code);
            assertThrows(ServerRuntime.NotFoundException.class,()->runtime.submitQuickLoadDraft(expiredSubmit,"bob"));
            assertThrows(ServerRuntime.NotFoundException.class,()->runtime.submitQuickLoadDraft(staleSubmit,"bob"));

            Map<String,Object> unavailable=runtime.createQuickLoadDraft(body,"alice");
            JsonNode unavailableSubmit=ServerRuntime.JSON.valueToTree(Map.of("packageId","p","draftId",unavailable.get("draftId")));
            Path approvedRoot=runtime.packageRoot("p");
            Path approvedTemplate=approvedRoot.resolve("templates/FORM/template.yaml");
            var permissions=Files.getPosixFilePermissions(approvedTemplate);
            var writable=new java.util.HashSet<>(permissions);
            writable.add(java.nio.file.attribute.PosixFilePermission.OWNER_WRITE);
            byte[] approvedBytes=Files.readAllBytes(approvedTemplate);
            try {
                Files.setPosixFilePermissions(approvedTemplate,writable);
                Files.writeString(approvedTemplate,"corrupt");
                assertEquals("ATT-SOURCE-REVISION-CORRUPT",assertThrows(ServerRuntime.JobConflictException.class,
                        ()->runtime.submitQuickLoadDraft(unavailableSubmit,"alice")).code);
            } finally {
                Files.write(approvedTemplate,approvedBytes);
                Files.setPosixFilePermissions(approvedTemplate,permissions);
            }
            Path moved=approvedRoot.resolveSibling(approvedRoot.getFileName()+".missing-fixture");
            var rootPermissions=Files.getPosixFilePermissions(approvedRoot);
            var writableRoot=new java.util.HashSet<>(rootPermissions);
            writableRoot.add(java.nio.file.attribute.PosixFilePermission.OWNER_WRITE);
            Files.setPosixFilePermissions(approvedRoot,writableRoot);
            try {
                Files.move(approvedRoot,moved);
                assertEquals("ATT-SOURCE-REVISION-MISSING",assertThrows(ServerRuntime.JobConflictException.class,
                        ()->runtime.submitQuickLoadDraft(unavailableSubmit,"alice")).code);
                assertThrows(ServerRuntime.NotFoundException.class,()->runtime.submitQuickLoadDraft(unavailableSubmit,"bob"));
            } finally {
                if(Files.exists(moved))Files.move(moved,approvedRoot);
                Files.setPosixFilePermissions(approvedRoot,rootPermissions);
            }
        } finally {runtime.close();}
    }

    private static Set<String> sourceOwners(Path dataDir) throws Exception {
        Set<String> owners=new HashSet<>();
        try(var files=Files.list(dataDir.resolve("job-source-closures/leases"))) {
            for(Path path:files.filter(file->file.getFileName().toString().endsWith(".json")).toList())
                for(JsonNode owner:ServerRuntime.JSON.readTree(path.toFile()).path("owners"))owners.add(owner.asText());
        }
        return owners;
    }

    private static boolean hasToolInvocation(Path root) {
        return findToolInvocation(root) != null;
    }

    private static Path findToolInvocation(Path root) {
        if (root == null || !Files.isDirectory(root)) return null;
        try (var paths = Files.walk(root)) {
            return paths.filter(path -> path.getFileName() != null
                    && "tool-invocations.log".equals(path.getFileName().toString())).findFirst().orElse(null);
        } catch (Exception unavailable) { return null; }
    }

    private static void clearToolInvocations(Path root) throws Exception {
        if(root==null||!Files.isDirectory(root))return;
        try(var paths=Files.walk(root)) {
            for(Path path:paths.filter(candidate->candidate.getFileName()!=null
                    &&"tool-invocations.log".equals(candidate.getFileName().toString())).toList())
                Files.deleteIfExists(path);
        }
    }

}
