package att.server;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ChangeSetPublisherTest {
    private static final String VALIDATION_REVISION = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String SCHEMA_REVISION = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

    @TempDir Path temp;
    private Path packageRoot;
    private Path centralRoot;
    private Path dataRoot;
    private SourceFileTransaction transaction;
    private AtomicReference<String> registryRevision;
    private final List<String> audit = new ArrayList<String>();
    private final List<SourceFileTransaction.AuditRecord> publicationHistory = new ArrayList<>();
    private AtomicInteger validatorCalls;
    private AtomicInteger gateCalls;

    @BeforeEach void setUp() throws Exception {
        packageRoot = Files.createDirectories(temp.resolve("packages/owner")).toRealPath();
        centralRoot = Files.createDirectories(temp.resolve("runtime")).toRealPath();
        dataRoot = Files.createDirectories(temp.resolve("data"));
        Files.createDirectories(centralRoot.resolve("config"));
        Files.write(centralRoot.resolve("config/config.yaml"), "schemaVersion: att-config/v2.13\n".getBytes(StandardCharsets.UTF_8));
        registryRevision = new AtomicReference<String>(digest("registry-1"));
        validatorCalls = new AtomicInteger();
        gateCalls = new AtomicInteger();
        audit.clear();
        publicationHistory.clear();
    }

    @Test void publishesMultiFileCandidatesAllOrNoneAndDraftValidationNeverTouchesLiveFiles() throws Exception {
        ChangeSetPublisher publisher = publisher(acceptingValidator(), allowingGate());
        try {
            List<ChangeSetPublisher.OperationInput> operations = Arrays.asList(
                    ChangeSetPublisher.OperationInput.create("templates/payment.yaml", bytes("schemaVersion: att-template/v3.6\n")),
                    ChangeSetPublisher.OperationInput.create("templates/payment/request.xml", bytes("<request/>\n")),
                    ChangeSetPublisher.OperationInput.create("flows/payment.yaml", bytes("schemaVersion: att-flow/v1\n")));
            Map<String, Object> draft = stagePackage(publisher, operations);
            assertFalse(Files.exists(activePackageRoot().resolve("templates/payment.yaml")));
            assertFalse(Files.exists(activePackageRoot().resolve("templates/payment/request.xml")));
            String id = String.valueOf(draft.get("changeSetId"));
            publisher.validate(ChangeSetPublisher.PACKAGE_SOURCE, "owner", "owner", false, id);
            assertFalse(Files.exists(activePackageRoot().resolve("templates/payment.yaml")));
            assertFalse(Files.exists(activePackageRoot().resolve("flows/payment.yaml")));
            publisher.review(ChangeSetPublisher.PACKAGE_SOURCE, "owner", "owner", false, id);
            Map<String, Object> result = publisher.publish(ChangeSetPublisher.PACKAGE_SOURCE, "owner", "owner", false, id);
            assertEquals(Boolean.TRUE, result.get("published"));
            assertEquals("schemaVersion: att-template/v3.6\n", read("templates/payment.yaml"));
            assertEquals("<request/>\n", read("templates/payment/request.xml"));
            assertEquals("schemaVersion: att-flow/v1\n", read("flows/payment.yaml"));
            Map<String, Object> next = stagePackage(publisher, Arrays.asList(
                    ChangeSetPublisher.OperationInput.create("templates/next.yaml", bytes("id: next\n"))));
            assertEquals(result.get("revision"), next.get("baseSourceRevision"));
        } finally { publisher.close(); }
    }

    @Test void classifiesCustomFlowRootDescriptorsAsFlowCategory() throws Exception {
        ChangeSetPublisher publisher = publisher(acceptingValidator(), allowingGate());
        try {
            String manifest = "schemaVersion: att-package/v2\nresources:\n  flowRoot: custom-flows\n  testcaseRoot: testcase\n";
            String flow = "schemaVersion: att-flow/v3.6\nid: payments.offline.v1\nname: Offline\n"
                    + "description: Custom root Flow.\nactions:\n  note:\n    type: log\n    message: hi\n";
            Map<String, Object> draft = stagePackage(publisher, Arrays.asList(
                    ChangeSetPublisher.OperationInput.create("package.yaml", bytes(manifest)),
                    ChangeSetPublisher.OperationInput.create("custom-flows/payments/flow.yaml", bytes(flow))));
            @SuppressWarnings("unchecked") List<String> categories = (List<String>) draft.get("categories");
            assertNotNull(categories);
            assertTrue(categories.contains("FLOW"), String.valueOf(categories));
            assertFalse(categories.contains("FILE"), String.valueOf(categories));
            String id = String.valueOf(draft.get("changeSetId"));
            validateReview(publisher, id);
            Map<String, Object> published = publisher.publish(ChangeSetPublisher.PACKAGE_SOURCE, "owner", "owner", false, id);
            assertEquals(Boolean.TRUE, published.get("published"));
            assertEquals(manifest, read("package.yaml"));
            assertEquals(flow, read("custom-flows/payments/flow.yaml"));
        } finally { publisher.close(); }
    }

    @Test void nestedCustomFlowRootUnderTestcaseIsCategorizedAsFlow() throws Exception {
        ChangeSetPublisher publisher = publisher(acceptingValidator(), allowingGate());
        try {
            String manifest = "schemaVersion: att-package/v2\nresources:\n  flowRoot: testcase/flows\n  testcaseRoot: testcase\n";
            String flow = "schemaVersion: att-flow/v3.6\nid: nested.v1\nname: Nested\n"
                    + "description: Nested custom Flow root.\nactions:\n  note:\n    type: log\n    message: hi\n";
            Map<String, Object> draft = stagePackage(publisher, Arrays.asList(
                    ChangeSetPublisher.OperationInput.create("package.yaml", bytes(manifest)),
                    ChangeSetPublisher.OperationInput.create("testcase/flows/payments/flow.yaml", bytes(flow)),
                    ChangeSetPublisher.OperationInput.create("testcase/payments/testcase.yaml",
                            bytes("schemaVersion: att-testcase/v1\nid: payments.nested\nflow: nested.v1\ninputs: {}\n"))));
            @SuppressWarnings("unchecked") List<String> categories = (List<String>) draft.get("categories");
            assertTrue(categories.contains("FLOW"), String.valueOf(categories));
            assertTrue(categories.contains("TESTCASE"), String.valueOf(categories));
            assertFalse(categories.size() == 1 && categories.contains("TESTCASE"),
                    "Flow under testcase/flows must not collapse to TESTCASE only: " + categories);
        } finally { publisher.close(); }
    }

    @Test void sameDraftCustomFlowRootMoveKeepsDescriptorSemanticsAndRewritesPayloadRefs() throws Exception {
        ChangeSetPublisher publisher = publisher(acceptingValidator(), allowingGate());
        try {
            String manifest = "schemaVersion: att-package/v2\nresources:\n  flowRoot: custom-flows\n";
            String flow = "schemaVersion: att-flow/v3.6\nid: payments.offline.v1\nname: Offline\n"
                    + "description: Custom root move fixture.\n"
                    + "actions:\n  body:\n    type: assign\n    expression: '&{custom-flows/payments/payload.txt}'\n";
            // Place the Flow under custom-flows before the Package declares that root.
            Map<String, Object> orphan = stagePackage(publisher, Arrays.asList(
                    ChangeSetPublisher.OperationInput.create("custom-flows/payments/flow.yaml", bytes(flow)),
                    ChangeSetPublisher.OperationInput.create("custom-flows/payments/payload.txt", bytes("body\n"))));
            String orphanId = String.valueOf(orphan.get("changeSetId"));
            validateReview(publisher, orphanId);
            publisher.publish(ChangeSetPublisher.PACKAGE_SOURCE, "owner", "owner", false, orphanId);

            // Same Draft introduces resources.flowRoot and relocates the descriptor under that root.
            Map<String, Object> introduced = stagePackage(publisher, Arrays.asList(
                    ChangeSetPublisher.OperationInput.create("package.yaml", bytes(manifest)),
                    ChangeSetPublisher.OperationInput.move(
                            "custom-flows/payments/flow.yaml", "custom-flows/payments-v2/flow.yaml")));
            @SuppressWarnings("unchecked") List<String> introducedCategories = (List<String>) introduced.get("categories");
            assertTrue(introducedCategories.contains("FLOW"), String.valueOf(introducedCategories));
            assertFalse(introducedCategories.contains("FILE"), String.valueOf(introducedCategories));
            boolean sawDescriptorMove = ((List<?>) introduced.get("changedFiles")).stream().map(Map.class::cast)
                    .anyMatch(row -> "custom-flows/payments/flow.yaml".equals(row.get("path"))
                            && "custom-flows/payments-v2/flow.yaml".equals(row.get("targetPath")));
            assertTrue(sawDescriptorMove, String.valueOf(introduced.get("changedFiles")));
            String introducedId = String.valueOf(introduced.get("changeSetId"));
            validateReview(publisher, introducedId);
            publisher.publish(ChangeSetPublisher.PACKAGE_SOURCE, "owner", "owner", false, introducedId);

            Map<String, Object> movedPayload = stagePackage(publisher, Arrays.asList(
                    ChangeSetPublisher.OperationInput.move(
                            "custom-flows/payments/payload.txt", "custom-flows/payments/moved.txt")));
            @SuppressWarnings("unchecked") List<String> moveCategories = (List<String>) movedPayload.get("categories");
            assertTrue(moveCategories.contains("FLOW"), String.valueOf(moveCategories));
            Map<?, ?> rewritten = ((List<?>) movedPayload.get("changedFiles")).stream().map(Map.class::cast)
                    .filter(row -> "custom-flows/payments-v2/flow.yaml".equals(row.get("path"))).findFirst()
                    .orElseThrow(() -> new AssertionError("Custom-root Flow descriptor was not rewritten: "
                            + movedPayload.get("changedFiles")));
            assertTrue(rewritten.get("contentDiff").toString().contains("&{custom-flows/payments/moved.txt}"),
                    String.valueOf(rewritten.get("contentDiff")));
        } finally { publisher.close(); }
    }

    @Test void sourceHistoryReturnsSafeDiffsAndStagesRestoreAsANewCurrentChangeSet() throws Exception {
        ChangeSetPublisher publisher=publisher(acceptingValidator(),allowingGate());
        try {
            Map<String,Object> first=stagePackage(publisher,List.of(
                    ChangeSetPublisher.OperationInput.create("templates/history.yaml",bytes("id: first\n"))));
            String firstDraft=String.valueOf(first.get("changeSetId"));validateReview(publisher,firstDraft);
            publisher.publish(ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false,firstDraft);
            @SuppressWarnings("unchecked") List<Map<String,Object>> firstItems=(List<Map<String,Object>>)publisher.sourceHistory(
                    ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false,0,10).get("items");
            String firstSnapshot=String.valueOf(firstItems.get(0).get("afterSnapshotId"));

            Map<String,Object> second=publisher.stage(ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false,
                    (String)publisher.currentRevisions(ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false).get("baseSourceRevision"),
                    registryRevision.get(),List.of(ChangeSetPublisher.OperationInput.replace("templates/history.yaml",bytes("id: second\n"))));
            String secondDraft=String.valueOf(second.get("changeSetId"));validateReview(publisher,secondDraft);
            publisher.publish(ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false,secondDraft);
            @SuppressWarnings("unchecked") List<Map<String,Object>> entries=(List<Map<String,Object>>)publisher.sourceHistory(
                    ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false,0,10).get("items");
            String secondSnapshot=String.valueOf(entries.get(0).get("afterSnapshotId"));
            Map<String,Object> diff=publisher.sourceHistoryDiff(ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false,
                    firstSnapshot,secondSnapshot,"templates/history.yaml",0,10);
            @SuppressWarnings("unchecked") Map<String,Object> changed=(Map<String,Object>)((List<?>)diff.get("items")).get(0);
            assertEquals("id: first\n",changed.get("beforeContent"));
            assertEquals("id: second\n",changed.get("afterContent"));
            assertTrue(changed.get("contentDiff").toString().contains("+id: second"));

            Map<String,String> current=publisher.currentRevisions(ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false);
            Map<String,Object> restore=publisher.stageRestore(ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false,
                    firstSnapshot,current.get("baseSourceRevision"),current.get("registryRevision"),"restore-request");
            assertEquals(firstSnapshot,restore.get("restoredFromSnapshotId"));
            String restoreDraft=String.valueOf(restore.get("changeSetId"));validateReview(publisher,restoreDraft);
            Map<String,Object> restored=publisher.publish(ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false,restoreDraft);
            assertEquals(firstSnapshot,restored.get("restoredFromSnapshotId"));
            assertEquals("id: first\n",read("templates/history.yaml"));
            @SuppressWarnings("unchecked") List<Map<String,Object>> finalHistory=(List<Map<String,Object>>)publisher.sourceHistory(
                    ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false,0,10).get("items");
            assertEquals("SOURCE_RESTORE_PUBLISH",finalHistory.get(0).get("action"));
            assertEquals(firstSnapshot,finalHistory.get(0).get("restoredFromSnapshotId"));

            Map<String,Object> summary=publisher.sourceHistorySummary("owner",0,10);
            @SuppressWarnings("unchecked") Map<String,Object> safe=(Map<String,Object>)((List<?>)summary.get("items")).get(0);
            assertFalse(safe.containsKey("changedResources"));assertFalse(safe.containsKey("author"));
            assertFalse(safe.containsKey("afterRevision"));assertTrue(safe.containsKey("changedResourceCount"));
        } finally {publisher.close();}
    }

    @Test void packageRestorePublishesManifestFlowLoadTestdataAndFileAsANewCurrentRevision() throws Exception {
        ChangeSetPublisher publisher=publisher(acceptingValidator(),allowingGate());
        Map<String,String> original=Map.of(
                "package.yaml","schemaVersion: att-package/v1\nmetadata: {name: checkout}\n",
                "flows/checkout.yaml","schemaVersion: att-flow/v1\nid: checkout\n",
                "load/checkout.yaml","schemaVersion: att-load/v1.6\nworkloads: []\n",
                "testdata/checkout.yaml","schemaVersion: att-testdata/v1.0\nid: checkout\n",
                "files/request.xml","<request>revision-a</request>\n");
        Map<String,String> replacement=Map.of(
                "package.yaml","schemaVersion: att-package/v1\nmetadata: {name: changed}\n",
                "flows/checkout.yaml","schemaVersion: att-flow/v1\nid: changed\n",
                "load/checkout.yaml","schemaVersion: att-load/v1.6\nworkloads: [{id: changed}]\n",
                "testdata/checkout.yaml","schemaVersion: att-testdata/v1.0\nid: changed\n",
                "files/request.xml","<request>revision-b</request>\n");
        try {
            List<ChangeSetPublisher.OperationInput> initialOperations=original.entrySet().stream()
                    .map(entry->ChangeSetPublisher.OperationInput.create(entry.getKey(),bytes(entry.getValue())))
                    .toList();
            Map<String,Object> first=stagePackage(publisher,initialOperations);
            String firstDraft=String.valueOf(first.get("changeSetId"));validateReview(publisher,firstDraft);
            Map<String,Object> firstPublish=publisher.publish(ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false,firstDraft);
            String firstRevision=String.valueOf(firstPublish.get("revision"));
            @SuppressWarnings("unchecked") List<Map<String,Object>> initialHistory=(List<Map<String,Object>>)publisher.sourceHistory(
                    ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false,0,20).get("items");
            String firstSnapshot=String.valueOf(initialHistory.get(0).get("afterSnapshotId"));

            List<ChangeSetPublisher.OperationInput> replacementOperations=replacement.entrySet().stream()
                    .map(entry->ChangeSetPublisher.OperationInput.replace(entry.getKey(),bytes(entry.getValue())))
                    .toList();
            Map<String,Object> second=stagePackage(publisher,replacementOperations);
            String secondDraft=String.valueOf(second.get("changeSetId"));validateReview(publisher,secondDraft);
            Map<String,Object> secondPublish=publisher.publish(ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false,secondDraft);
            assertNotEquals(firstRevision,secondPublish.get("revision"));

            Map<String,String> current=publisher.currentRevisions(ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false);
            Map<String,Object> restore=publisher.stageRestore(ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false,
                    firstSnapshot,current.get("baseSourceRevision"),current.get("registryRevision"),"multi-file-restore");
            String restoreId=String.valueOf(restore.get("changeSetId"));
            @SuppressWarnings("unchecked") List<Map<String,Object>> changes=(List<Map<String,Object>>)restore.get("changedFiles");
            assertEquals(original.size(),changes.size(),"Restore stages the complete affected closure in one current-base Change Set");
            assertEquals(firstSnapshot,restore.get("restoredFromSnapshotId"));
            validateReview(publisher,restoreId);
            Map<String,Object> restored=publisher.publish(ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false,restoreId);
            assertNotEquals(secondPublish.get("revision"),restored.get("revision"),"Restore creates a new source revision");
            for(Map.Entry<String,String> entry:original.entrySet()) assertEquals(entry.getValue(),read(entry.getKey()));

            @SuppressWarnings("unchecked") List<Map<String,Object>> finalHistory=(List<Map<String,Object>>)publisher.sourceHistory(
                    ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false,0,20).get("items");
            assertEquals("SOURCE_RESTORE_PUBLISH",finalHistory.get(0).get("action"));
            assertEquals(firstSnapshot,finalHistory.get(0).get("restoredFromSnapshotId"));
            assertEquals(3,finalHistory.size(),"Restore appends history and preserves both original publication records");
            assertEquals(firstSnapshot,finalHistory.get(2).get("afterSnapshotId"));
        } finally {publisher.close();}
    }

    @Test void centralHistoryRestoreIsAdminOnlyAndPublishesOnlyAsANewValidatedChangeSet() throws Exception {
        ChangeSetPublisher publisher=publisher(acceptingValidator(),allowingGate());
        try {
            String initial=Files.readString(activeCentralRoot().resolve("config/config.yaml"));
            String changed="schemaVersion: att-config/v2.13\nname: central-history-candidate\n";
            Map<String,Object> first=stageCentral(publisher,List.of(ChangeSetPublisher.OperationInput.replace(
                    "config/config.yaml",bytes(changed))));
            String firstId=String.valueOf(first.get("changeSetId"));
            validateReview(publisher,firstId,ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,
                    ChangeSetPublisher.CENTRAL_SCOPE_ID,"admin",true);
            publisher.publish(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,ChangeSetPublisher.CENTRAL_SCOPE_ID,
                    "admin",true,firstId);
            int gateCallsAfterFirstPublication=gateCalls.get();

            @SuppressWarnings("unchecked") List<Map<String,Object>> rows=(List<Map<String,Object>>)publisher.sourceHistory(
                    ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,ChangeSetPublisher.CENTRAL_SCOPE_ID,"admin",true,0,20).get("items");
            Map<String,Object> published=rows.get(0);
            String beforeSnapshot=String.valueOf(published.get("beforeSnapshotId"));
            String afterSnapshot=String.valueOf(published.get("afterSnapshotId"));
            Map<String,Object> diff=publisher.sourceHistoryDiff(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,
                    ChangeSetPublisher.CENTRAL_SCOPE_ID,"admin",true,beforeSnapshot,afterSnapshot,
                    "config/config.yaml",0,20);
            @SuppressWarnings("unchecked") Map<String,Object> item=(Map<String,Object>)((List<?>)diff.get("items")).get(0);
            assertEquals(initial,item.get("beforeContent"));
            assertEquals(changed,item.get("afterContent"));
            assertThrows(ChangeSetPublisher.Denied.class,()->publisher.sourceHistory(
                    ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,ChangeSetPublisher.CENTRAL_SCOPE_ID,"owner",false,0,20));
            assertThrows(ChangeSetPublisher.Denied.class,()->publisher.stageRestore(
                    ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,ChangeSetPublisher.CENTRAL_SCOPE_ID,"owner",false,
                    beforeSnapshot,String.valueOf(published.get("afterRevision")),null,"unauthorized-restore"));

            Map<String,String> current=publisher.currentRevisions(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,
                    ChangeSetPublisher.CENTRAL_SCOPE_ID,"admin",true);
            Map<String,Object> restore=publisher.stageRestore(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,
                    ChangeSetPublisher.CENTRAL_SCOPE_ID,"admin",true,beforeSnapshot,
                    current.get("baseSourceRevision"),null,"central-restore-request");
            String restoreId=String.valueOf(restore.get("changeSetId"));
            assertNotEquals(firstId,restoreId);
            assertEquals(beforeSnapshot,restore.get("restoredFromSnapshotId"));
            assertEquals(changed,Files.readString(activeCentralRoot().resolve("config/config.yaml")),
                    "Staging a history restore must not rewind the active Config in place");
            validateReview(publisher,restoreId,ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,
                    ChangeSetPublisher.CENTRAL_SCOPE_ID,"admin",true);
            publisher.publish(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,ChangeSetPublisher.CENTRAL_SCOPE_ID,
                    "admin",true,restoreId);
            assertEquals(initial,Files.readString(activeCentralRoot().resolve("config/config.yaml")));
            @SuppressWarnings("unchecked") List<Map<String,Object>> restoredRows=(List<Map<String,Object>>)publisher.sourceHistory(
                    ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,ChangeSetPublisher.CENTRAL_SCOPE_ID,"admin",true,0,20).get("items");
            assertEquals("SOURCE_RESTORE_PUBLISH",restoredRows.get(0).get("action"));
            assertEquals(beforeSnapshot,restoredRows.get(0).get("restoredFromSnapshotId"));
            assertTrue(gateCalls.get()>gateCallsAfterFirstPublication,
                    "The restored candidate must pass fresh validation, review, and publication gate checks");
        } finally {publisher.close();}
    }

    @Test void expiredPrivateChangeSetDraftsAreReclaimedWithoutAnotherStageRequest() throws Exception {
        MutableClock clock=new MutableClock(Instant.parse("2026-11-18T00:00:00Z"));
        ChangeSetPublisher publisher=publisher(clock,1,1,acceptingValidator(),allowingGate(),null);
        try {
            Map<String,Object> first=stagePackage(publisher,List.of(
                    ChangeSetPublisher.OperationInput.create("templates/expired.yaml",bytes("id: first\n"))));
            String expiredId=String.valueOf(first.get("changeSetId"));
            clock.advanceSeconds(2);

            publisher.expireDrafts();

            Map<String,Object> next=stagePackage(publisher,List.of(
                    ChangeSetPublisher.OperationInput.create("templates/next.yaml",bytes("id: next\n"))));
            assertNotEquals(expiredId,next.get("changeSetId"));
            assertThrows(ChangeSetPublisher.Missing.class,()->publisher.review(
                    ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false,expiredId));
        } finally { publisher.close(); }
    }

    @Test void sourceHistoryDiffNeverReturnsStructuredSecretValues() throws Exception {
        ChangeSetPublisher publisher=publisher(acceptingValidator(),allowingGate());
        try {
            Map<String,Object> first=stagePackage(publisher,List.of(ChangeSetPublisher.OperationInput.create(
                    "templates/secret-history.yaml",bytes("password: first-secret-value\n"))));
            String firstDraft=String.valueOf(first.get("changeSetId"));validateReview(publisher,firstDraft);
            publisher.publish(ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false,firstDraft);
            @SuppressWarnings("unchecked") List<Map<String,Object>> firstRows=(List<Map<String,Object>>)publisher.sourceHistory(
                    ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false,0,10).get("items");
            String before=(String)firstRows.get(0).get("afterSnapshotId");
            Map<String,String> current=publisher.currentRevisions(ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false);
            Map<String,Object> second=publisher.stage(ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false,
                    current.get("baseSourceRevision"),current.get("registryRevision"),List.of(ChangeSetPublisher.OperationInput.replace(
                            "templates/secret-history.yaml",bytes("password: second-secret-value\n"))));
            String secondDraft=String.valueOf(second.get("changeSetId"));validateReview(publisher,secondDraft);
            publisher.publish(ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false,secondDraft);
            @SuppressWarnings("unchecked") List<Map<String,Object>> rows=(List<Map<String,Object>>)publisher.sourceHistory(
                    ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false,0,10).get("items");
            String after=(String)rows.get(0).get("afterSnapshotId");
            Map<String,Object> diff=publisher.sourceHistoryDiff(ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false,
                    before,after,"templates/secret-history.yaml",0,10);
            @SuppressWarnings("unchecked") Map<String,Object> item=(Map<String,Object>)((List<?>)diff.get("items")).get(0);
            assertEquals(Boolean.FALSE,item.get("contentAvailable"));assertEquals(Boolean.TRUE,item.get("redacted"));
            assertFalse(item.containsKey("beforeContent"));assertFalse(item.containsKey("afterContent"));
            assertFalse(ServerRuntime.JSON.writeValueAsString(diff).contains("secret-value"));
        } finally {publisher.close();}
    }

    @Test void concurrentEditorsFromOneBaseRevisionHaveOneSuccessAndOneTypedConflict() throws Exception {
        ChangeSetPublisher publisher = publisher(acceptingValidator(), allowingGate());
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Map<String, Object> first = stagePackage(publisher, Arrays.asList(
                    ChangeSetPublisher.OperationInput.create("templates/first.yaml", bytes("id: first\n"))));
            Map<String, Object> second = stagePackage(publisher, Arrays.asList(
                    ChangeSetPublisher.OperationInput.create("templates/second.yaml", bytes("id: second\n"))));
            String firstId = String.valueOf(first.get("changeSetId"));
            String secondId = String.valueOf(second.get("changeSetId"));
            assertEquals(first.get("baseSourceRevision"), second.get("baseSourceRevision"));
            validateReview(publisher, firstId);
            validateReview(publisher, secondId);
            CountDownLatch start = new CountDownLatch(1);
            Future<Boolean> one = executor.submit(() -> publishAfter(start, publisher, firstId));
            Future<Boolean> two = executor.submit(() -> publishAfter(start, publisher, secondId));
            start.countDown();
            int successes = (one.get(15, TimeUnit.SECONDS) ? 1 : 0) + (two.get(15, TimeUnit.SECONDS) ? 1 : 0);
            assertEquals(1, successes);
            Path active=activePackageRoot();
            assertTrue(Files.exists(active.resolve("templates/first.yaml"))
                    ^ Files.exists(active.resolve("templates/second.yaml")));
        } finally {
            executor.shutdownNow();
            publisher.close();
        }
    }

    @Test void requiresObservedSourceAndRegistryRevisionsAndRejectsStaleEditorAtDraftCreation() throws Exception {
        ChangeSetPublisher publisher = publisher(acceptingValidator(), allowingGate());
        try {
            Map<String,String> observed=publisher.currentRevisions(ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false);
            assertThrows(IllegalArgumentException.class,()->publisher.stage(ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false,
                    null,observed.get("registryRevision"),List.of(ChangeSetPublisher.OperationInput.create("templates/omitted-base.yaml",bytes("id: omitted\n")))));
            assertThrows(IllegalArgumentException.class,()->publisher.stage(ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false,
                    observed.get("baseSourceRevision"),null,List.of(ChangeSetPublisher.OperationInput.create("templates/omitted-registry.yaml",bytes("id: omitted\n")))));

            Map<String,Object> first=publisher.stage(ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false,
                    observed.get("baseSourceRevision"),observed.get("registryRevision"),
                    List.of(ChangeSetPublisher.OperationInput.create("templates/first-editor.yaml",bytes("id: first\n"))));
            String firstId=String.valueOf(first.get("changeSetId"));
            validateReview(publisher,firstId);
            publisher.publish(ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false,firstId);

            assertThrows(ChangeSetPublisher.Conflict.class,()->publisher.stage(ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false,
                    observed.get("baseSourceRevision"),observed.get("registryRevision"),
                    List.of(ChangeSetPublisher.OperationInput.create("templates/stale-editor.yaml",bytes("id: stale\n")))));
            assertFalse(Files.exists(activePackageRoot().resolve("templates/stale-editor.yaml")));
        } finally { publisher.close(); }
    }

    @Test void externalToolScriptEditInvalidatesDraftAndScriptIsMaterializedButNotAuthorable() throws Exception {
        Path script = Files.createDirectories(packageRoot.resolve("templates/payment")).resolve("worker.sh");
        Files.write(script, bytes("#!/bin/sh\necho FIRST\n"));
        Path custom = Files.createDirectories(packageRoot.resolve("custom")).resolve("tool.groovy");
        Files.write(custom, bytes("println 'FIRST'\n"));
        ChangeSetPublisher publisher = publisher(candidate -> {
            assertTrue(candidate.files().contains("templates/payment/worker.sh"),
                    "A runtime script must be in the validation closure even though editing is forbidden");
            assertArrayEquals(bytes("#!/bin/sh\necho FIRST\n"), candidate.read("templates/payment/worker.sh"));
            assertTrue(candidate.files().contains("custom/tool.groovy"));
            assertArrayEquals(bytes("println 'FIRST'\n"), candidate.read("custom/tool.groovy"));
            return ChangeSetPublisher.ValidationResult.accepted(VALIDATION_REVISION);
        }, allowingGate());
        try {
            assertThrows(IllegalArgumentException.class, () -> stagePackage(publisher, List.of(
                    ChangeSetPublisher.OperationInput.replace("templates/payment/worker.sh", bytes("echo INVALID\n")))));
            Map<String,Object> staged = stagePackage(publisher, List.of(
                    ChangeSetPublisher.OperationInput.create("templates/payment.yaml", bytes("id: payment\nscript: '&{custom/tool.groovy}'\n"))));
            String id = String.valueOf(staged.get("changeSetId"));
            validateReview(publisher, id);
            externalPackageWrite("custom/tool.groovy", bytes("println 'SECOND'\n"));
            assertThrows(ChangeSetPublisher.Conflict.class, () ->
                    publisher.publish(ChangeSetPublisher.PACKAGE_SOURCE, "owner", "owner", false, id),
                    "A changed script must invalidate the Package source CAS fence");
        } finally { publisher.close(); }
    }

    @Test void configCandidateRevisionIncludesHelperClosureAndDiffersFromBase() throws Exception {
        Path tools = Files.createDirectories(centralRoot.resolve("config/tools"));
        Files.write(tools.resolve("notify.yaml"), bytes("schemaVersion: att-tool/v1\nname: before\n"));
        ChangeSetPublisher publisher = publisher(acceptingValidator(), allowingGate());
        try {
            Map<String,Object> draft = stageCentral(publisher, List.of(
                    ChangeSetPublisher.OperationInput.replace("config/tools/notify.yaml",
                            bytes("schemaVersion: att-tool/v1\nname: after\n"))));
            @SuppressWarnings("unchecked") Map<String,Object> revisions = (Map<String,Object>)draft.get("revisions");
            @SuppressWarnings("unchecked") Map<String,Object> config = (Map<String,Object>)revisions.get("configSource");
            String candidateRevision = String.valueOf(config.get("revision"));
            String baseRevision = String.valueOf(draft.get("baseConfigRevision"));
            assertNotEquals(baseRevision, candidateRevision, "A Helper edit must change CONFIG_SOURCE, not only the aggregate CAS fence");
            String id = String.valueOf(draft.get("changeSetId"));
            Map<String,Object> validated = publisher.validate(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,
                    ChangeSetPublisher.CENTRAL_SCOPE_ID, "admin", true, id);
            @SuppressWarnings("unchecked") Map<String,Object> validatedRevisions = (Map<String,Object>)validated.get("revisions");
            @SuppressWarnings("unchecked") Map<String,Object> validatedConfig = (Map<String,Object>)validatedRevisions.get("configSource");
            assertEquals(candidateRevision, validatedConfig.get("revision"));
        } finally { publisher.close(); }
    }

    @Test void packageSourceHasSameIdentityAtDraftValidationAndPublication() throws Exception {
        ChangeSetPublisher publisher = publisher(acceptingValidator(), allowingGate());
        try {
            byte[] source = bytes("schemaVersion: att-template/v3.6\nname: payment\n");
            Map<String,Object> staged = stagePackage(publisher, List.of(
                    ChangeSetPublisher.OperationInput.create("templates/payment.yaml", source)));
            @SuppressWarnings("unchecked") Map<String,Object> stagedRevisions =
                    (Map<String,Object>)staged.get("revisions");
            @SuppressWarnings("unchecked") Map<String,Object> stagedSource =
                    (Map<String,Object>)stagedRevisions.get("packageSourceRevision");
            String expected = att.server.api.source.PackageSourceRevision.digest(activePackageRoot(),
                    Map.of("templates/payment.yaml", source));
            assertEquals(expected, stagedSource.get("revision"));
            String id = String.valueOf(staged.get("changeSetId"));
            Map<String,Object> validated = publisher.validate(ChangeSetPublisher.PACKAGE_SOURCE,
                    "owner", "owner", false, id);
            @SuppressWarnings("unchecked") Map<String,Object> checkedRevisions =
                    (Map<String,Object>)validated.get("revisions");
            @SuppressWarnings("unchecked") Map<String,Object> checkedSource =
                    (Map<String,Object>)checkedRevisions.get("packageSourceRevision");
            assertEquals(expected, checkedSource.get("revision"));
            publisher.review(ChangeSetPublisher.PACKAGE_SOURCE, "owner", "owner", false, id);
            publisher.publish(ChangeSetPublisher.PACKAGE_SOURCE, "owner", "owner", false, id);
            assertEquals(expected, att.server.api.source.PackageSourceRevision.digest(activePackageRoot()));
        } finally { publisher.close(); }
    }

    @Test void changeSetRevisionSetKeepsPackageSourceAndCentralConfigSeparateFromAggregateFence() throws Exception {
        ChangeSetPublisher publisher = publisher(acceptingValidator(), allowingGate());
        try {
            Map<String,Object> packageDraft = stagePackage(publisher, List.of(
                    ChangeSetPublisher.OperationInput.create("files/source.txt", bytes("package source\n"))));
            @SuppressWarnings("unchecked") Map<String,Object> packageRevisions = (Map<String,Object>)packageDraft.get("revisions");
            @SuppressWarnings("unchecked") Map<String,Object> packageSource = (Map<String,Object>)packageRevisions.get("packageSourceRevision");
            @SuppressWarnings("unchecked") Map<String,Object> legacyBusiness = (Map<String,Object>)packageRevisions.get("businessSource");
            assertEquals("PACKAGE_SOURCE", packageSource.get("kind"));
            assertEquals(packageSource.get("revision"), legacyBusiness.get("revision"));
            assertNotEquals(packageDraft.get("baseSourceRevision"), packageSource.get("revision"),
                    "The aggregate source CAS fence is not the Package-owned source identity");
            assertNull(packageRevisions.get("executionRevisionDigest"),
                    "A source draft must not invent an execution-bound revision");

            Map<String,Object> configDraft = stageCentral(publisher, List.of(
                    ChangeSetPublisher.OperationInput.replace("config/config.yaml", bytes("schemaVersion: att-config/v2.13\ntimeoutMs: 2500\n"))));
            @SuppressWarnings("unchecked") Map<String,Object> configRevisions = (Map<String,Object>)configDraft.get("revisions");
            @SuppressWarnings("unchecked") Map<String,Object> configSource = (Map<String,Object>)configRevisions.get("configSource");
            assertNull(configRevisions.get("packageSourceRevision"));
            assertNull(configRevisions.get("businessSource"));
            assertEquals("CONFIG_SOURCE", configSource.get("kind"));
            assertNotEquals(configDraft.get("baseSourceRevision"), configSource.get("revision"));
        } finally { publisher.close(); }
    }

    @Test void invalidatesApprovalWhenPackageOrRegistryRevisionChanges() throws Exception {
        ChangeSetPublisher publisher = publisher(acceptingValidator(), allowingGate());
        try {
            Map<String, Object> draft = stagePackage(publisher, Arrays.asList(
                    ChangeSetPublisher.OperationInput.create("templates/candidate.yaml", bytes("id: candidate\n"))));
            String id = String.valueOf(draft.get("changeSetId"));
            validateReview(publisher, id);
            externalPackageWrite("templates/external.yaml",bytes("id: outside-change\n"));
            assertThrows(ChangeSetPublisher.Conflict.class,
                    () -> publisher.publish(ChangeSetPublisher.PACKAGE_SOURCE, "owner", "owner", false, id));
            assertFalse(Files.exists(activePackageRoot().resolve("templates/candidate.yaml")));

            Map<String, Object> next = stagePackage(publisher, Arrays.asList(
                    ChangeSetPublisher.OperationInput.create("templates/next.yaml", bytes("id: next\n"))));
            String nextId = String.valueOf(next.get("changeSetId"));
            validateReview(publisher, nextId);
            registryRevision.set(digest("registry-2"));
            assertThrows(ChangeSetPublisher.Conflict.class,
                    () -> publisher.publish(ChangeSetPublisher.PACKAGE_SOURCE, "owner", "owner", false, nextId));
        } finally { publisher.close(); }
    }

    @Test void separatesPackageOwnerAndCentralAdminAuthorities() throws Exception {
        ChangeSetPublisher publisher = publisher(acceptingValidator(), allowingGate());
        try {
            assertThrows(ChangeSetPublisher.Denied.class, () -> publisher.stage(
                    ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG, ChangeSetPublisher.CENTRAL_SCOPE_ID,
                    "owner", false, null, null, Arrays.asList(ChangeSetPublisher.OperationInput.replace(
                            "config/config.yaml", bytes("schemaVersion: att-config/v2.13\n")))));
            assertThrows(ChangeSetPublisher.Denied.class, () -> publisher.stage(
                    ChangeSetPublisher.PACKAGE_SOURCE, "owner", "admin", true, null, null,
                    Arrays.asList(ChangeSetPublisher.OperationInput.create("templates/admin.yaml", bytes("id: admin\n")))));

            Map<String, Object> central = stageCentral(publisher, Arrays.asList(ChangeSetPublisher.OperationInput.replace(
                    "config/config.yaml", bytes("schemaVersion: att-config/v2.13\nname: revised\n"))));
            assertEquals(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG, central.get("domain"));
        } finally { publisher.close(); }
    }

    @Test void rejectsUnsafePaths() throws Exception {
        ChangeSetPublisher publisher = publisher(acceptingValidator(), allowingGate());
        try {
            List<String> rejected = Arrays.asList("../outside.yaml", "/etc/passwd.yaml", "C:/temp/out.yaml",
                    "config/config.yaml", "schemas/att.yaml", "att-server.yaml",
                    temp.resolve("packages/other/templates/a.yaml").toString());
            for (String path : rejected) assertThrows(IllegalArgumentException.class, () -> stagePackage(publisher,
                    Arrays.asList(ChangeSetPublisher.OperationInput.create(path, bytes("id: rejected\n")))), path);

        } finally { publisher.close(); }
    }

    @Test void rejectsCaseCollisionsInPublishedTree() throws Exception {
        Files.createDirectories(packageRoot.resolve("Templates"));
        Files.write(packageRoot.resolve("Templates/Existing.yaml"), bytes("id: existing\n"));
        ChangeSetPublisher publisher = publisher(acceptingValidator(), allowingGate());
        try {
            assertThrows(Exception.class, () -> stagePackage(publisher,
                    Arrays.asList(ChangeSetPublisher.OperationInput.create("templates/new.yaml", bytes("id: new\n")))));
        } finally { publisher.close(); }
    }

    @Test void rejectsManagedSymlinkSources() throws Exception {
        Files.createDirectories(packageRoot.resolve("templates"));
        Path target = packageRoot.resolve("templates/real.yaml");
        Files.write(target, bytes("id: real\n"));
        Path link = packageRoot.resolve("templates/linked.yaml");
        Files.createSymbolicLink(link, target.getFileName());
        ChangeSetPublisher publisher = publisher(acceptingValidator(), allowingGate());
        try {
            assertThrows(Exception.class, () -> stagePackage(publisher,
                    Arrays.asList(ChangeSetPublisher.OperationInput.replace("templates/linked.yaml", bytes("id: changed\n")))));
        } finally { publisher.close(); }
    }

    @Test void testcaseSnapshotRequiresSeparateOwnerActionAndIsBoundToWorkbookAndSidecarHashes() throws Exception {
        Path testcase = Files.createDirectories(packageRoot.resolve("testcase"));
        Path workbook = testcase.resolve("orders.xlsx");
        try (org.apache.poi.xssf.usermodel.XSSFWorkbook xlsx = new org.apache.poi.xssf.usermodel.XSSFWorkbook()) {
            xlsx.createSheet("Orders");
            try (java.io.OutputStream output = Files.newOutputStream(workbook)) { xlsx.write(output); }
        }
        byte[] sidecar = bytes("schemaVersion: att-sidecar/v2.2\nid: orders\n");
        Files.write(testcase.resolve("orders.yaml"), sidecar);
        Files.write(testcase.resolve("orders.xml"), bytes("<old-snapshot/>\n"));
        boolean[] snapshotReleased={false};
        ChangeSetPublisher.SnapshotGenerator snapshotGenerator=new ChangeSetPublisher.SnapshotGenerator() {
            @Override public byte[] generate(ChangeSetPublisher.Candidate candidate,String workbookPath) {
                return bytes("<testcases schemaVersion=\"att-testcase-snapshot/v2.4\"/>\n");
            }
            @Override public void release(byte[] snapshot) { snapshotReleased[0]=true; }
        };
        ChangeSetPublisher publisher = publisher(acceptingValidator(), allowingGate(),snapshotGenerator);
        try {
            assertThrows(IllegalArgumentException.class, () -> stagePackage(publisher, Arrays.asList(
                    ChangeSetPublisher.OperationInput.replace("testcase/orders.xml", bytes("<hand-edited/>\n")))));
            Map<String, Object> draft = stagePackage(publisher, Arrays.asList(
                    ChangeSetPublisher.OperationInput.create("templates/unrelated.yaml", bytes("id: unrelated\n"))));
            String id = String.valueOf(draft.get("changeSetId"));
            assertThrows(ChangeSetPublisher.Conflict.class, () -> publisher.generateSnapshot(ChangeSetPublisher.PACKAGE_SOURCE,
                    "owner", "owner", false, id, String.valueOf(draft.get("baseSourceRevision")),
                    "testcase/orders.xlsx", digest(Files.readAllBytes(workbook)), digest("stale-sidecar"), "snapshot-stale"));
            Map<String, Object> generated = publisher.generateSnapshot(ChangeSetPublisher.PACKAGE_SOURCE, "owner", "owner", false,
                    id, String.valueOf(draft.get("baseSourceRevision")), "testcase/orders.xlsx",
                    digest(Files.readAllBytes(workbook)), digest(sidecar), "snapshot-test");
            assertEquals(Boolean.TRUE, generated.get("snapshotGenerated"));
            assertEquals("testcase/orders.xml", generated.get("snapshotPath"));
            assertTrue(snapshotReleased[0],"The publisher must release the generated snapshot transfer after staging it");
            assertFalse(Files.readString(testcase.resolve("orders.xml")).contains("testcases schemaVersion"),
                    "generation stages the snapshot and leaves the published Package untouched");
            Map<String, Object> validated = publisher.validate(ChangeSetPublisher.PACKAGE_SOURCE, "owner", "owner", false, id);
            assertEquals("validated", validated.get("state"));
        } finally { publisher.close(); }
    }

    @Test void changeSetValidationUsesInstalledEngineSchemasForTheWholeCandidate() throws Exception {
        ChangeSetPublisher publisher = publisher(ChangeSetCandidateValidatorTestSupport.create(), allowingGate());
        try {
            Map<String, Object> draft = stagePackage(publisher, Arrays.asList(ChangeSetPublisher.OperationInput.create(
                    "templates/invalid.yaml", bytes("schemaVersion: att-template/v999\nname: invalid\ndescription: invalid\nactions: {}\n"))));
            ChangeSetPublisher.ValidationRejected rejected = assertThrows(ChangeSetPublisher.ValidationRejected.class,
                    () -> publisher.validate(ChangeSetPublisher.PACKAGE_SOURCE, "owner", "owner", false,
                            String.valueOf(draft.get("changeSetId"))));
            assertTrue(rejected.code.startsWith("ATT-"));
            assertFalse(Files.exists(activePackageRoot().resolve("templates/invalid.yaml")),
                    "static validation must not mutate the published Package");
        } finally { publisher.close(); }
    }

    @Test void configuredPackageSourceImportNoOpAndRejectedMirrorLeaveLastKnownGood() throws Exception {
        ChangeSetPublisher publisher = publisher(acceptingValidator(), allowingGate());
        try {
            Path activeBefore = activePackageRoot();
            String beforeId = activeBefore.getFileName().toString();
            Map<String, Object> noop = publisher.publishConfiguredPackageSource(
                    "owner", "owner", "import-noop", packageRoot);
            assertEquals(Boolean.FALSE, noop.get("published"));
            assertEquals(Boolean.TRUE, noop.get("noop"));
            assertEquals(beforeId, activePackageRoot().getFileName().toString());
            assertTrue(audit.stream().anyMatch(row -> row.contains("SOURCE_CONFIGURED_IMPORT") && row.contains("outcome=NOOP")));

            Files.writeString(Files.createDirectories(packageRoot.resolve("templates")).resolve("deployed.yaml"),
                    "from-mirror\n", StandardCharsets.UTF_8);
            Files.writeString(packageRoot.resolve("package.yaml"), "not: valid: yaml: [[[\n", StandardCharsets.UTF_8);
            publisher.setConfiguredImportValidator((packageId, configured, candidate) -> {
                throw new ChangeSetPublisher.ValidationRejected("ATT-CONFIGURED-IMPORT-INVALID-MANIFEST");
            });
            ChangeSetPublisher.ValidationRejected rejected = assertThrows(ChangeSetPublisher.ValidationRejected.class,
                    () -> publisher.publishConfiguredPackageSource("owner", "owner", "import-reject", packageRoot));
            assertEquals("ATT-CONFIGURED-IMPORT-INVALID-MANIFEST", rejected.code);
            assertEquals(beforeId, activePackageRoot().getFileName().toString());
            assertFalse(Files.exists(activePackageRoot().resolve("templates/deployed.yaml")));
        } finally { publisher.close(); }
    }

    @Test void centralPublisherComparesDeploymentOutputDirectoryToItsPinnedBase() throws Exception {
        String base = "schemaVersion: att-config/v2.15\nenvironment: SIT\noutputDirectory: output\ntimeoutMs: 10000\n";
        Files.writeString(centralRoot.resolve("config/config.yaml"), base, StandardCharsets.UTF_8);
        ChangeSetPublisher publisher = publisher(ChangeSetCandidateValidatorTestSupport.create(), allowingGate());
        try {
            Map<String,Object> unchanged = stageCentral(publisher, List.of(ChangeSetPublisher.OperationInput.replace(
                    "config/config.yaml", bytes("schemaVersion: att-config/v2.15\nenvironment: SIT\n"
                            + "outputDirectory: output\ntimeoutMs: 12000\n"))));
            Map<String,Object> accepted = publisher.validate(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,
                    ChangeSetPublisher.CENTRAL_SCOPE_ID, "admin", true, String.valueOf(unchanged.get("changeSetId")));
            assertEquals("validated", accepted.get("state"));

            Map<String,Object> changed = stageCentral(publisher, List.of(ChangeSetPublisher.OperationInput.replace(
                    "config/config.yaml", bytes("schemaVersion: att-config/v2.15\nenvironment: SIT\n"
                            + "outputDirectory: reports\ntimeoutMs: 12000\n"))));
            ChangeSetPublisher.ValidationRejected rejected = assertThrows(ChangeSetPublisher.ValidationRejected.class,
                    () -> publisher.validate(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,
                            ChangeSetPublisher.CENTRAL_SCOPE_ID, "admin", true,
                            String.valueOf(changed.get("changeSetId"))));
            assertEquals("ATT-CONFIG-ONLINE-UNSUPPORTED", rejected.code);
        } finally { publisher.close(); }
    }

    @Test void unchangedWorkbookAboveIncomingEditLimitCanStillValidateAnUnrelatedChangeSet() throws Exception {
        Path workbook = Files.createDirectories(packageRoot.resolve("testcase")).resolve("orders.xlsx");
        // The revision store accepts this pre-existing file (up to 64 MiB);
        // an unrelated small edit must not fail the candidate materializer's 4 MiB edit gate.
        byte[] workbookBytes = new byte[5 * 1024 * 1024 + 13];
        Arrays.fill(workbookBytes, (byte) 0x5A);
        Files.write(workbook, workbookBytes);
        ChangeSetPublisher publisher = publisher(candidate -> {
            validatorCalls.incrementAndGet();
            assertTrue(candidate.files().contains("testcase/orders.xlsx"));
            assertArrayEquals(workbookBytes, candidate.read("testcase/orders.xlsx"));
            return ChangeSetPublisher.ValidationResult.accepted(VALIDATION_REVISION);
        }, allowingGate());
        try {
            Map<String,Object> draft = stagePackage(publisher, List.of(
                    ChangeSetPublisher.OperationInput.create("templates/small.yaml", bytes("id: small\n"))));
            Map<String,Object> validated = publisher.validate(ChangeSetPublisher.PACKAGE_SOURCE,
                    "owner", "owner", false, String.valueOf(draft.get("changeSetId")));
            assertEquals("validated", validated.get("state"));
            assertEquals(1, validatorCalls.get(), "The unchanged workbook must be part of validation");
            assertTrue(Files.exists(activePackageRoot().resolve("testcase/orders.xlsx")));
        } finally { publisher.close(); }
    }

    @Test void publisherRejectsTruncatedLoadInventoryAsNonExecutable() throws Exception {
        Path scenarios=Files.createDirectories(packageRoot.resolve("load/scenarios"));
        for(int index=0;index<=att.validation.SourceCandidateValidator.MAX_LOAD_DESCRIPTORS;index++)
            Files.writeString(scenarios.resolve(String.format("scenario-%04d.yaml",index)),"schemaVersion: att-load/v1\n");
        ChangeSetPublisher publisher=publisher(ChangeSetCandidateValidatorTestSupport.create(),allowingGate());
        try {
            Map<String,Object> draft=stagePackage(publisher,List.of(ChangeSetPublisher.OperationInput.create(
                    "files/staged.txt",bytes("candidate must be rejected when LOAD coverage is truncated\n"))));
            ChangeSetPublisher.ValidationRejected rejected=assertThrows(ChangeSetPublisher.ValidationRejected.class,
                    ()->publisher.validate(ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false,
                            String.valueOf(draft.get("changeSetId"))));
            assertTrue(rejected.code.contains("LOAD")||rejected.code.contains("CANDIDATE"),rejected.code);
            assertFalse(Files.exists(activePackageRoot().resolve("files/staged.txt")),
                    "An incomplete whole-candidate LOAD inventory cannot be published");
        } finally { publisher.close(); }
    }

    @Test void publisherEndpointResponsesConformToTheVersionedJsonSchema() throws Exception {
        com.fasterxml.jackson.databind.JsonNode schemaNode;
        try (java.io.InputStream input = getClass().getResourceAsStream("/schemas/att-source-management-v1.schema.json")) {
            assertNotNull(input, "the API schema is packaged with the Server");
            schemaNode = ServerRuntime.JSON.readTree(input);
        }
        com.networknt.schema.JsonSchema schema = com.networknt.schema.JsonSchemaFactory
                .getInstance(com.networknt.schema.SpecVersion.VersionFlag.V202012).getSchema(schemaNode);
        ChangeSetPublisher publisher = publisher(acceptingValidator(), allowingGate());
        try {
            Map<String, Object> draft = stagePackage(publisher, List.of(ChangeSetPublisher.OperationInput.create(
                    "templates/wire.yaml", bytes("schemaVersion: att-template/v3.6\nname: Wire\ndescription: Wire\nactions: {}\n"))));
            assertWireResponse(schema, draft);
            String id = String.valueOf(draft.get("changeSetId"));
            Map<String, Object> validated = publisher.validate(ChangeSetPublisher.PACKAGE_SOURCE,
                    "owner", "owner", false, id, "api-request");
            assertWireResponse(schema, validated);
            Map<String, Object> reviewed = publisher.review(ChangeSetPublisher.PACKAGE_SOURCE,
                    "owner", "owner", false, id, "api-request");
            assertWireResponse(schema, reviewed);
            Map<String, Object> published = publisher.publish(ChangeSetPublisher.PACKAGE_SOURCE,
                    "owner", "owner", false, id, "api-request");
            assertWireResponse(schema, published);

            Map<String, Object> discardDraft = stagePackage(publisher, List.of(ChangeSetPublisher.OperationInput.create(
                    "templates/discard.yaml", bytes("schemaVersion: att-template/v3.6\nname: Discard\ndescription: Discard\nactions: {}\n"))));
            Map<String, Object> discarded = publisher.discard(ChangeSetPublisher.PACKAGE_SOURCE,
                    "owner", "owner", false, String.valueOf(discardDraft.get("changeSetId")), "api-request");
            assertWireResponse(schema, discarded);
        } finally { publisher.close(); }
    }

    @Test void movingReferencedFileRewritesEveryStaticLocatorAndDeletingReferencedFileFailsValidation() throws Exception {
        Files.createDirectories(packageRoot.resolve("templates/shared"));
        Files.createDirectories(packageRoot.resolve("flows"));
        Files.write(packageRoot.resolve("templates/shared/payload.txt"), bytes("request-body\n"));
        Files.write(packageRoot.resolve("templates/one.yaml"), bytes("actions:\n  a: {type: assign, expression: '&{./shared/payload.txt}'}\n"));
        Files.write(packageRoot.resolve("flows/two.yaml"), bytes("actions:\n  b: {type: assign, expression: '&{templates/shared/payload.txt}'}\n"));
        ChangeSetPublisher publisher = publisher(acceptingValidator(), allowingGate());
        try {
            Map<String, Object> moved = stagePackage(publisher, Arrays.asList(ChangeSetPublisher.OperationInput.move(
                    "templates/shared/payload.txt", "templates/shared/moved.txt")));
            String id = String.valueOf(moved.get("changeSetId"));
            List<?> changed = (List<?>) moved.get("changedFiles");
            assertEquals(3, changed.size());
            Map<?,?> moveRow=(Map<?,?>)changed.stream().map(Map.class::cast)
                    .filter(row->"templates/shared/payload.txt".equals(row.get("path"))).findFirst().orElseThrow();
            List<?> inbound=(List<?>)moveRow.get("inboundReferences");
            assertEquals(2,inbound.size());
            assertTrue(inbound.toString().contains("templates/one.yaml"));
            assertTrue(inbound.toString().contains("flows/two.yaml"));
            Map<?,?> rewrittenRow=(Map<?,?>)changed.stream().map(Map.class::cast)
                    .filter(row->"templates/one.yaml".equals(row.get("path"))).findFirst().orElseThrow();
            String rewritten="actions:\n  a: {type: assign, expression: '&{templates/shared/moved.txt}'}\n";
            assertEquals(digest(rewritten),rewrittenRow.get("newHash"));
            assertEquals((long)rewritten.getBytes(StandardCharsets.UTF_8).length,rewrittenRow.get("newBytes"));
            assertTrue(rewrittenRow.get("contentDiff").toString().contains("&{./shared/payload.txt}"));
            assertTrue(rewrittenRow.get("contentDiff").toString().contains("&{templates/shared/moved.txt}"));
            validateReview(publisher, id);
            publisher.publish(ChangeSetPublisher.PACKAGE_SOURCE, "owner", "owner", false, id);
            assertTrue(read("templates/one.yaml").contains("&{templates/shared/moved.txt}"));
            assertTrue(read("flows/two.yaml").contains("&{templates/shared/moved.txt}"));
            assertFalse(Files.exists(activePackageRoot().resolve("templates/shared/payload.txt")));
            assertTrue(Files.exists(activePackageRoot().resolve("templates/shared/moved.txt")));

            Map<String, Object> deleting = stagePackage(publisher, Arrays.asList(ChangeSetPublisher.OperationInput.delete(
                    "templates/shared/moved.txt")));
            assertThrows(ChangeSetPublisher.ValidationRejected.class,
                    () -> publisher.validate(ChangeSetPublisher.PACKAGE_SOURCE, "owner", "owner", false,
                            String.valueOf(deleting.get("changeSetId"))));
            assertTrue(Files.exists(activePackageRoot().resolve("templates/shared/moved.txt")));
        } finally { publisher.close(); }
    }

    @Test void reviewShowsAutomaticReferenceRewriteInsideAMovedDescriptor() throws Exception {
        Files.createDirectories(packageRoot.resolve("templates/shared"));
        Files.write(packageRoot.resolve("templates/shared/payload.txt"), bytes("request-body\n"));
        Files.write(packageRoot.resolve("templates/old.yaml"), bytes("request: '&{./shared/payload.txt}'\n"));
        ChangeSetPublisher publisher = publisher(acceptingValidator(), allowingGate());
        try {
            Map<String, Object> draft = stagePackage(publisher, Arrays.asList(
                    ChangeSetPublisher.OperationInput.move("templates/old.yaml", "templates/new.yaml"),
                    ChangeSetPublisher.OperationInput.move("templates/shared/payload.txt", "templates/shared/moved.txt")));
            Map<?, ?> movedDescriptor = ((List<?>) draft.get("changedFiles")).stream().map(Map.class::cast)
                    .filter(row -> "templates/old.yaml".equals(row.get("path"))).findFirst().orElseThrow();
            assertEquals(1, movedDescriptor.get("updatedFileReferences"));
            assertNotEquals("Moved without changing file content", movedDescriptor.get("contentSummary"));
            assertTrue(movedDescriptor.get("contentDiff").toString().contains("&{./shared/payload.txt}"));
            assertTrue(movedDescriptor.get("contentDiff").toString().contains("&{templates/shared/moved.txt}"));
        } finally { publisher.close(); }
    }

    @Test void reviewAuditAndErrorsNeverReturnAuthoredSecretValues() throws Exception {
        Files.createDirectories(packageRoot.resolve("templates"));
        Files.write(packageRoot.resolve("templates/secret.yaml"), bytes("id: secret\n"));
        String secret = "review-secret-6ca7";
        ChangeSetPublisher publisher = publisher(acceptingValidator(), allowingGate());
        try {
            Map<String, Object> draft = stagePackage(publisher, Arrays.asList(ChangeSetPublisher.OperationInput.replace(
                    "templates/secret.yaml", bytes("password: " + secret + "\n"))));
            String id = String.valueOf(draft.get("changeSetId"));
            assertTrue(draft.toString().contains("Protected or unparseable content changed; replace-only summary"));
            Map<String, Object> validated = publisher.validate(ChangeSetPublisher.PACKAGE_SOURCE, "owner", "owner", false, id);
            Map<String, Object> reviewed = publisher.review(ChangeSetPublisher.PACKAGE_SOURCE, "owner", "owner", false, id);
            String safe = draft.toString() + validated.toString() + reviewed.toString() + audit.toString();
            assertFalse(safe.contains(secret), safe);
            Map<String, Object> result = publisher.publish(ChangeSetPublisher.PACKAGE_SOURCE, "owner", "owner", false, id);
            assertFalse(result.toString().contains(secret));
            assertEquals("password: " + secret + "\n", read("templates/secret.yaml"));
        } finally { publisher.close(); }

        ChangeSetPublisher rejecting = publisher(candidate -> { throw new IllegalStateException("validator input=" + secret); }, allowingGate());
        try {
            Map<String, Object> rejectedDraft = stagePackage(rejecting, Arrays.asList(ChangeSetPublisher.OperationInput.replace(
                    "templates/secret.yaml", bytes("password: " + secret + "\n"))));
            ChangeSetPublisher.ValidationRejected rejected = assertThrows(ChangeSetPublisher.ValidationRejected.class,
                    () -> rejecting.validate(ChangeSetPublisher.PACKAGE_SOURCE, "owner", "owner", false,
                            String.valueOf(rejectedDraft.get("changeSetId"))));
            assertFalse(rejected.getMessage().contains(secret));
            assertFalse(audit.toString().contains(secret));
        } finally { rejecting.close(); }
    }

    @Test void configPublishCallsPluggableGateAndAStaleOrUnsafeApprovalCanBlock() throws Exception {
        Files.createDirectories(centralRoot.resolve("config/tools"));
        Files.createDirectories(centralRoot.resolve("config/dbhelpers"));
        Files.write(centralRoot.resolve("config/tools/orders.yaml"), bytes("schemaVersion: att-tool/v1\n"));
        Files.write(centralRoot.resolve("config/dbhelpers/orders.yaml"), bytes("schemaVersion: att-dbhelper/v2.6\n"));
        ChangeSetPublisher blocked = publisher(acceptingValidator(), (candidate, review) -> {
            gateCalls.incrementAndGet(); return ChangeSetPublisher.GateDecision.block("ATT-CONFIG-IMPACT-STALE");
        });
        try {
            List<ChangeSetPublisher.OperationInput> operations = Arrays.asList(
                    ChangeSetPublisher.OperationInput.replace("config/config.yaml", bytes("schemaVersion: att-config/v2.13\nname: revised\n")),
                    ChangeSetPublisher.OperationInput.replace("config/tools/orders.yaml", bytes("schemaVersion: att-tool/v1\nname: revised\n")),
                    ChangeSetPublisher.OperationInput.replace("config/dbhelpers/orders.yaml", bytes("schemaVersion: att-dbhelper/v2.6\nid: orders\n")));
            Map<String, Object> draft = stageCentral(blocked, operations);
            String id = String.valueOf(draft.get("changeSetId"));
            validateReview(blocked, id, ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG, ChangeSetPublisher.CENTRAL_SCOPE_ID, "admin", true);
            ChangeSetPublisher.ValidationRejected rejected = assertThrows(ChangeSetPublisher.ValidationRejected.class,
                    () -> blocked.publish(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG, ChangeSetPublisher.CENTRAL_SCOPE_ID, "admin", true, id));
            assertEquals("ATT-CONFIG-IMPACT-STALE", rejected.code);
            assertEquals(1, gateCalls.get());
            assertEquals("schemaVersion: att-config/v2.13\n", new String(Files.readAllBytes(activeCentralRoot().resolve("config/config.yaml")), StandardCharsets.UTF_8));
            assertEquals("schemaVersion: att-tool/v1\n", new String(Files.readAllBytes(activeCentralRoot().resolve("config/tools/orders.yaml")), StandardCharsets.UTF_8));
        } finally { blocked.close(); }

        ChangeSetPublisher allowed = publisher(acceptingValidator(), (candidate, review) -> {
            gateCalls.incrementAndGet(); return ChangeSetPublisher.GateDecision.allow(VALIDATION_REVISION);
        });
        try {
            Map<String, Object> draft = stageCentral(allowed, Arrays.asList(
                    ChangeSetPublisher.OperationInput.replace("config/config.yaml", bytes("schemaVersion: att-config/v2.13\nname: final\n")),
                    ChangeSetPublisher.OperationInput.replace("config/tools/orders.yaml", bytes("schemaVersion: att-tool/v1\nname: final\n")),
                    ChangeSetPublisher.OperationInput.replace("config/dbhelpers/orders.yaml", bytes("schemaVersion: att-dbhelper/v2.6\nid: orders\n"))));
            validateReview(allowed, String.valueOf(draft.get("changeSetId")), ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,
                    ChangeSetPublisher.CENTRAL_SCOPE_ID, "admin", true);
            Map<String, Object> result = allowed.publish(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,
                    ChangeSetPublisher.CENTRAL_SCOPE_ID, "admin", true, String.valueOf(draft.get("changeSetId")));
            assertEquals(Boolean.TRUE, result.get("published"));
            assertEquals("schemaVersion: att-config/v2.13\nname: final\n",
                    new String(Files.readAllBytes(activeCentralRoot().resolve("config/config.yaml")), StandardCharsets.UTF_8));
            assertTrue(gateCalls.get() >= 2);
        } finally { allowed.close(); }
    }

    @Test void configApprovalFreshnessIsRecheckedAtTheCommitFence() throws Exception {
        Files.createDirectories(centralRoot.resolve("config/tools"));
        AtomicInteger approvals=new AtomicInteger();
        ChangeSetPublisher publisher=publisher(acceptingValidator(),(candidate,review)->
                ChangeSetPublisher.GateDecision.allow(approvals.incrementAndGet()==1?VALIDATION_REVISION:digest("revoked-approval")));
        try {
            Map<String,Object> draft=stageCentral(publisher,List.of(ChangeSetPublisher.OperationInput.replace(
                    "config/config.yaml",bytes("schemaVersion: att-config/v2.13\nname: revised\n"))));
            String id=String.valueOf(draft.get("changeSetId"));
            validateReview(publisher,id,ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,ChangeSetPublisher.CENTRAL_SCOPE_ID,"admin",true);
            ChangeSetPublisher.Conflict stale=assertThrows(ChangeSetPublisher.Conflict.class,
                    ()->publisher.publish(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,ChangeSetPublisher.CENTRAL_SCOPE_ID,"admin",true,id));
            assertEquals("ATT-CONFIG-IMPACT-STALE",stale.code);
            assertTrue(approvals.get()>=2);
            assertEquals("schemaVersion: att-config/v2.13\n",Files.readString(activeCentralRoot().resolve("config/config.yaml")));
        } finally { publisher.close(); }
    }

    @Test void safeDefaultValidatorAndConfigGateFailClosedUntilTheirOwningIssuesSupplyHooks() throws Exception {
        ChangeSetPublisher validatorMissing = publisher(ChangeSetPublisher.unavailableValidator(), allowingGate());
        try {
            Map<String, Object> draft = stagePackage(validatorMissing, Arrays.asList(ChangeSetPublisher.OperationInput.create(
                    "templates/new.yaml", bytes("id: new\n"))));
            ChangeSetPublisher.ValidationRejected rejected = assertThrows(ChangeSetPublisher.ValidationRejected.class,
                    () -> validatorMissing.validate(ChangeSetPublisher.PACKAGE_SOURCE, "owner", "owner", false,
                            String.valueOf(draft.get("changeSetId"))));
            assertEquals("ATT-CHANGESET-VALIDATOR-UNAVAILABLE", rejected.code);
            assertFalse(Files.exists(activePackageRoot().resolve("templates/new.yaml")));
        } finally { validatorMissing.close(); }

        ChangeSetPublisher gateMissing = publisher(acceptingValidator(), ChangeSetPublisher.unavailableConfigGate());
        try {
            Map<String, Object> draft = stageCentral(gateMissing, Arrays.asList(ChangeSetPublisher.OperationInput.replace(
                    "config/config.yaml", bytes("schemaVersion: att-config/v2.13\n"))));
            validateReview(gateMissing, String.valueOf(draft.get("changeSetId")), ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,
                    ChangeSetPublisher.CENTRAL_SCOPE_ID, "admin", true);
            ChangeSetPublisher.ValidationRejected rejected = assertThrows(ChangeSetPublisher.ValidationRejected.class,
                    () -> gateMissing.publish(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,
                            ChangeSetPublisher.CENTRAL_SCOPE_ID, "admin", true, String.valueOf(draft.get("changeSetId"))));
            assertEquals("ATT-CONFIG-PRECOMMIT-UNAVAILABLE", rejected.code);
            assertEquals("schemaVersion: att-config/v2.13\n", new String(Files.readAllBytes(activeCentralRoot().resolve("config/config.yaml")), StandardCharsets.UTF_8));
        } finally { gateMissing.close(); }
    }

    private boolean publishAfter(CountDownLatch start, ChangeSetPublisher publisher, String id) throws Exception {
        start.await();
        try {
            publisher.publish(ChangeSetPublisher.PACKAGE_SOURCE, "owner", "owner", false, id);
            return true;
        } catch (ChangeSetPublisher.Conflict conflict) { return false; }
    }

    private Map<String, Object> stagePackage(ChangeSetPublisher publisher, List<ChangeSetPublisher.OperationInput> operations) throws Exception {
        Map<String,String> revisions=publisher.currentRevisions(ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false);
        return publisher.stage(ChangeSetPublisher.PACKAGE_SOURCE,"owner","owner",false,
                revisions.get("baseSourceRevision"),revisions.get("registryRevision"),operations);
    }

    private Map<String, Object> stageCentral(ChangeSetPublisher publisher, List<ChangeSetPublisher.OperationInput> operations) throws Exception {
        Map<String,String> revisions=publisher.currentRevisions(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,
                ChangeSetPublisher.CENTRAL_SCOPE_ID,"admin",true);
        return publisher.stage(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG, ChangeSetPublisher.CENTRAL_SCOPE_ID,
                "admin", true, revisions.get("baseSourceRevision"), null, operations);
    }

    private void validateReview(ChangeSetPublisher publisher, String id) throws Exception {
        validateReview(publisher, id, ChangeSetPublisher.PACKAGE_SOURCE, "owner", "owner", false);
    }

    private void validateReview(ChangeSetPublisher publisher, String id, String domain, String scope, String actor,
                                boolean systemSettingsWrite) throws Exception {
        publisher.validate(domain, scope, actor, systemSettingsWrite, id);
        publisher.review(domain, scope, actor, systemSettingsWrite, id);
    }

    private ChangeSetPublisher.CandidateValidator acceptingValidator() {
        return candidate -> { validatorCalls.incrementAndGet(); return ChangeSetPublisher.ValidationResult.accepted(VALIDATION_REVISION); };
    }

    private ChangeSetPublisher.ConfigPublishGate allowingGate() {
        return (candidate, review) -> { gateCalls.incrementAndGet(); return ChangeSetPublisher.GateDecision.allow(VALIDATION_REVISION); };
    }

    private ChangeSetPublisher publisher(ChangeSetPublisher.CandidateValidator validator,
                                         ChangeSetPublisher.ConfigPublishGate gate) throws Exception {
        return publisher(validator, gate, null);
    }

    private ChangeSetPublisher publisher(ChangeSetPublisher.CandidateValidator validator,
                                         ChangeSetPublisher.ConfigPublishGate gate,
                                         ChangeSetPublisher.SnapshotGenerator snapshotGenerator) throws Exception {
        return publisher(Clock.systemUTC(),128,900,validator,gate,snapshotGenerator);
    }

    private ChangeSetPublisher publisher(Clock clock,int maxDrafts,int ttlSeconds,
                                         ChangeSetPublisher.CandidateValidator validator,
                                         ChangeSetPublisher.ConfigPublishGate gate,
                                         ChangeSetPublisher.SnapshotGenerator snapshotGenerator) throws Exception {
        transaction = new SourceFileTransaction(dataRoot, new SourcePublicationBarrier());
        ChangeSetPublisher.Audit sourceAudit=new ChangeSetPublisher.Audit() {
            @Override public void record(String actor,String action,String domain,String scope,String detail) {
                audit.add(actor+" "+action+" "+domain+" "+scope+" "+detail);
            }
            @Override public void recordCommitted(SourceFileTransaction.AuditRecord record) {
                publicationHistory.add(record);
                audit.add(record.actor+" "+record.action+" "+record.domain+" "+record.scopeId);
            }
            @Override public ChangeSetPublisher.HistoryBatch history(String domain,String scope,int offset,int limit) {
                List<SourceFileTransaction.AuditRecord> matching=publicationHistory.stream()
                        .filter(record->record.outcome.equals("COMMITTED")&&record.domain.equals(domain)&&record.scopeId.equals(scope))
                        .sorted((a,b)->b.createdAt.compareTo(a.createdAt)).toList();
                int start=Math.min(offset,matching.size()),end=Math.min(matching.size(),start+limit);
                return new ChangeSetPublisher.HistoryBatch(matching.subList(start,end),matching.size());
            }
        };
        transaction.registerRoot(ChangeSetPublisher.PACKAGE_SOURCE, "owner", packageRoot);
        transaction.registerRoot(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG, ChangeSetPublisher.CENTRAL_SCOPE_ID, centralRoot);
        return new ChangeSetPublisher(clock, maxDrafts, 8, ttlSeconds,
                (domain, scope, actor, systemSettingsWrite) -> {
                    if (ChangeSetPublisher.PACKAGE_SOURCE.equals(domain)) {
                        if (!"owner".equals(scope) || !"owner".equals(actor)) throw new ChangeSetPublisher.Denied();
                        return new ChangeSetPublisher.Scope(domain, scope,
                                transaction.pin(ChangeSetPublisher.PACKAGE_SOURCE,scope,packageRoot),
                                transaction.pin(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,ChangeSetPublisher.CENTRAL_SCOPE_ID,centralRoot),
                                registryRevision.get(), SCHEMA_REVISION);
                    }
                    if (!ChangeSetPublisher.CENTRAL_SCOPE_ID.equals(scope) || !"admin".equals(actor) || !systemSettingsWrite)
                        throw new ChangeSetPublisher.Denied();
                    Path active=transaction.pin(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,scope,centralRoot);
                    return new ChangeSetPublisher.Scope(domain, scope, active, active, null, SCHEMA_REVISION);
                }, validator, gate,sourceAudit,
                transaction, snapshotGenerator);
    }

    private static final class MutableClock extends Clock {
        private Instant now;
        MutableClock(Instant now){this.now=now;}
        void advanceSeconds(long seconds){now=now.plusSeconds(seconds);}
        @Override public ZoneId getZone(){return ZoneId.of("UTC");}
        @Override public Clock withZone(ZoneId zone){return this;}
        @Override public Instant instant(){return now;}
    }

    private String read(String path) throws Exception {
        return new String(Files.readAllBytes(activePackageRoot().resolve(path)), StandardCharsets.UTF_8);
    }

    private Path activePackageRoot() throws Exception { return transaction.pin(ChangeSetPublisher.PACKAGE_SOURCE,"owner",packageRoot); }
    private Path activeCentralRoot() throws Exception { return transaction.pin(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,
            ChangeSetPublisher.CENTRAL_SCOPE_ID,centralRoot); }
    private void externalPackageWrite(String path,byte[] bytes) throws Exception {
        Path active=activePackageRoot();Path target=active.resolve(path);
        String old=Files.exists(target)?digest(Files.readAllBytes(target)):null;
        Map<String,SourceFileTransaction.Write> writes=new LinkedHashMap<>();
        writes.put(path,new SourceFileTransaction.Write(path,bytes,old));
        transaction.commit(ChangeSetPublisher.PACKAGE_SOURCE,"owner",active,"external",digest("test-before"),
                digest("test-after"),writes,()->{});
    }

    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }
    private static void assertWireResponse(com.networknt.schema.JsonSchema schema, Map<String, Object> source) {
        Map<String, Object> endpoint = new LinkedHashMap<>(source);
        endpoint.put("requestId", "api-request");
        java.util.Set<com.networknt.schema.ValidationMessage> errors = schema.validate(ServerRuntime.JSON.valueToTree(endpoint));
        assertTrue(errors.isEmpty(), errors.toString());
    }
    private static String digest(String value) throws Exception { return digest(bytes(value)); }
    private static String digest(byte[] value) throws Exception {
        byte[] hashed = MessageDigest.getInstance("SHA-256").digest(value);
        StringBuilder result = new StringBuilder();
        for (byte item : hashed) result.append(String.format("%02x", item & 255));
        return result.toString();
    }
}
