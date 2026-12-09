package att.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.nio.file.attribute.PosixFilePermission;
import java.util.LinkedHashMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class SourceFileTransactionTest {
    private static final String BEFORE_REVISION = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String AFTER_REVISION = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String PACKAGE = ChangeSetPublisher.PACKAGE_SOURCE;
    private static final String SCOPE = "owner";
    @TempDir Path temp;

    @Test void interruptedCandidateBuildLeavesTheOldCompleteRevisionActiveAndRecoversWithoutRestore() throws Exception {
        Path root = initialTree();
        Path data = Files.createDirectories(temp.resolve("data"));
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier(), applied -> {
            if (applied == 1) throw new SourceFileTransaction.SimulatedCrash();
        });
        registerPackage(transaction, root);
        Path oldPin = transaction.pin(PACKAGE, SCOPE, root);
        assertThrows(SourceFileTransaction.SimulatedCrash.class, () -> transaction.commit(
                PACKAGE, SCOPE, oldPin, "owner", BEFORE_REVISION, AFTER_REVISION,
                writes("old-a", "old-b", "new-a", "new-b"), () -> { }));

        assertPair(oldPin, "old-a", "old-b");
        assertPair(transaction.pin(PACKAGE, SCOPE, root), "old-a", "old-b");
        AtomicReference<SourceFileTransaction.AuditRecord> recovered = new AtomicReference<>();
        Map<String, Path> trusted = Map.of(PACKAGE + ":" + SCOPE, root);
        assertEquals(1, transaction.recover(trusted, recovered::set));
        assertPair(transaction.pin(PACKAGE, SCOPE, root), "old-a", "old-b");
        assertEquals("ROLLED_BACK", recovered.get().outcome);
        assertEquals(BEFORE_REVISION, recovered.get().beforeRevision);
        assertEquals(AFTER_REVISION, recovered.get().afterRevision);
    }

    @Test void startupRecoveryWaitsForLivePublisherBeforePreJournalCleanupAndCandidateReconciliation() throws Exception {
        for (String pauseAt : List.of("pre-journal", "candidate-delete")) {
            Path scenario = Files.createDirectories(temp.resolve("recovery-race-" + pauseAt));
            Path root = initialTree(scenario.resolve("package"));
            Path data = Files.createDirectories(scenario.resolve("data"));
            SourceFileTransaction primed = new SourceFileTransaction(data, new SourcePublicationBarrier());
            registerPackage(primed, root);
            primed.pin(PACKAGE, SCOPE, root);

            Path recoveryStarted = scenario.resolve("recovery.started");
            Path allowRecovery = scenario.resolve("recovery.go");
            Path recoveryResult = scenario.resolve("recovery.result");
            Process recovery = startProbe("--recover", data.toString(), root.toString(), recoveryStarted.toString(),
                    allowRecovery.toString(), recoveryResult.toString());
            awaitFile(recoveryStarted, "recovery process did not register its source root");

            Path publisherReady = scenario.resolve("publisher.ready");
            Path allowPublisher = scenario.resolve("publisher.go");
            Path publisherResult = scenario.resolve("publisher.result");
            Process publisher = startProbe("--publish-paused", data.toString(), root.toString(), publisherReady.toString(),
                    allowPublisher.toString(), publisherResult.toString(), pauseAt);
            awaitFile(publisherReady, "publisher did not reach " + pauseAt + " window");
            Files.writeString(allowRecovery, "go", StandardCharsets.UTF_8);
            Thread.sleep(300);
            assertTrue(recovery.isAlive(), "recovery must wait for the live publisher at " + pauseAt);
            assertFalse(Files.exists(recoveryResult), "recovery must not reconcile an in-flight transaction");

            Files.writeString(allowPublisher, "go", StandardCharsets.UTF_8);
            assertProcessSuccess(publisher, "publisher failed at " + pauseAt);
            assertProcessSuccess(recovery, "recovery failed at " + pauseAt);
            assertEquals("published", Files.readString(publisherResult, StandardCharsets.UTF_8));
            assertTrue(Files.readString(recoveryResult, StandardCharsets.UTF_8).startsWith("recovered:"));
            SourceFileTransaction verified = new SourceFileTransaction(data, new SourcePublicationBarrier());
            registerPackage(verified, root);
            assertPair(verified.pin(PACKAGE, SCOPE, root), "new-a", "new-b");
        }
    }

    @Test void configuredSourceExternalEditsAreInvisibleToReadersUntilExplicitImport() throws Exception {
        Path root = initialTree();
        Path data = Files.createDirectories(temp.resolve("data"));
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier());
        registerPackage(transaction, root);
        Path active = transaction.pin(PACKAGE, SCOPE, root);
        transaction.commit(PACKAGE, SCOPE, active, "owner", BEFORE_REVISION, AFTER_REVISION,
                writes("old-a", "old-b", "published-a", "published-b"), () -> { });
        assertPair(root, "published-a", "published-b");

        Files.writeString(root.resolve("templates/a.yaml"), "deployment-a", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("templates/b.yaml"), "deployment-b", StandardCharsets.UTF_8);
        SourceFileTransaction restarted = new SourceFileTransaction(data, new SourcePublicationBarrier());
        registerPackage(restarted, root);
        Path observed = restarted.pin(PACKAGE, SCOPE, root);
        assertPair(observed, "published-a", "published-b");
        assertFalse(restarted.configuredSourceMatchesActive(PACKAGE, SCOPE, root));
        assertPair(root, "deployment-a", "deployment-b");

        SourceFileTransaction.ImportResult imported = restarted.importConfiguredSource(PACKAGE, SCOPE, root);
        assertTrue(imported.published);
        assertFalse(imported.noop);
        assertPair(imported.root, "deployment-a", "deployment-b");
        assertPair(restarted.pin(PACKAGE, SCOPE, root), "deployment-a", "deployment-b");
        assertTrue(restarted.configuredSourceMatchesActive(PACKAGE, SCOPE, root));

        SourceFileTransaction.ImportResult noop = restarted.importConfiguredSource(PACKAGE, SCOPE, root);
        assertTrue(noop.noop);
        assertFalse(noop.published);
        assertEquals(imported.revisionId, noop.revisionId);
    }

    @Test void centralRevisionCapturesOnlyApprovedConfigSourcesAndPreservesUnrelatedInstallationFiles() throws Exception {
        String domain = ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG;
        Path root = Files.createDirectories(temp.resolve("att-home-central")).toRealPath();
        Path config = Files.createDirectories(root.resolve("config"));
        Files.writeString(config.resolve("config.yaml"), "schemaVersion: att-config/v2.15\nenvironment: SIT\n"
                + "dbhelpers: [config/custom/dependencies/db-discovery.yaml]\n"
                + "sutMetrics: {dataSources: [config/sut-metrics/prometheus.yaml]}\n");
        Files.writeString(config.resolve("source-references.yaml"), "payload: '&{config/tools/echo.sh}'\n");
        Path nestedHelper = Files.createDirectories(config.resolve("custom/dependencies")).resolve("db-discovery.yaml");
        Files.writeString(nestedHelper, "schemaVersion: att-dbhelper/v2.6\nid: orders\nconnection: {url: 'jdbc:unused'}\n");
        Path metricSources = Files.createDirectories(config.resolve("sut-metrics"));
        Files.writeString(metricSources.resolve("prometheus.yaml"), "schemaVersion: att-sut-metrics-source/v1\nid: prom\nname: Prometheus\nurl: http://127.0.0.1:9090\n");
        Files.writeString(config.resolve("not-referenced.yaml"), "not part of the current Config dependency closure\n");
        Path tools = Files.createDirectories(config.resolve("tools"));
        Files.writeString(tools.resolve("echo.yaml"), "schemaVersion: att-tool/v1\ncommand: [echo]\n");
        Files.writeString(tools.resolve("echo.sh"), "#!/bin/sh\necho helper\n");
        Path unrelatedNodeModules = Files.createDirectories(root.resolve("node_modules/.bin"));
        Files.writeString(unrelatedNodeModules.resolve("yaml"), "mutable build output");
        Path unrelatedOutput = Files.createDirectories(root.resolve("output"));
        Path outputMarker = Files.writeString(unrelatedOutput.resolve("server.log"), "before");
        Path unrelatedConfig = Files.createDirectories(config.resolve("schemas"));
        Files.writeString(unrelatedConfig.resolve("private.json"), "not an authorable central descriptor");

        Path data = Files.createDirectories(temp.resolve("central-revision-data"));
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier());
        registerCentral(transaction, "central", root);
        Path firstPin = transaction.pin(domain, "central", root);
        assertTrue(Files.exists(firstPin.resolve("config/config.yaml")));
        assertTrue(Files.exists(firstPin.resolve("config/source-references.yaml")),
                "The source-link index is part of the bounded inspection closure, not an editable Config category");
        assertTrue(Files.exists(firstPin.resolve("config/tools/echo.yaml")));
        assertTrue(Files.exists(firstPin.resolve("config/tools/echo.sh")));
        assertTrue(Files.exists(firstPin.resolve("config/custom/dependencies/db-discovery.yaml")),
                "Direct Helper paths named by Config are part of the immutable candidate closure");
        assertTrue(Files.exists(firstPin.resolve("config/sut-metrics/prometheus.yaml")),
                "Runtime Config v2.15 Data Source descriptors are part of the immutable central snapshot");
        assertFalse(Files.exists(firstPin.resolve("config/not-referenced.yaml")),
                "Unreferenced Config-root files are not captured");
        assertFalse(ChangeSetPublisher.centralPath("config/source-references.yaml"),
                "Inspection metadata is retained without making it a central authoring path");
        assertFalse(Files.exists(firstPin.resolve("node_modules")));
        assertFalse(Files.exists(firstPin.resolve("output")));
        assertFalse(Files.exists(firstPin.resolve("config/schemas")));

        Files.writeString(unrelatedNodeModules.resolve("yaml"), "changed unrelated build output");
        Files.writeString(outputMarker, "changed unrelated runtime output");
        AtomicBoolean mutate = new AtomicBoolean(true);
        Thread outputWriter = new Thread(() -> {
            int sequence = 0;
            while (mutate.get()) {
                try { Files.writeString(outputMarker, "concurrent runtime output " + sequence++); }
                catch (Exception unavailable) { return; }
            }
        }, "central-unrelated-output-writer-test");
        outputWriter.start();
        Path afterUnrelatedChanges;
        try { afterUnrelatedChanges = transaction.pin(domain, "central", root); }
        finally { mutate.set(false); outputWriter.join(5000); }
        assertFalse(outputWriter.isAlive());
        assertEquals(firstPin, afterUnrelatedChanges, "unrelated ATT_HOME writes must not create Config revisions");

        byte[] replacement = bytes("schemaVersion: att-config/v2.15\nenvironment: UAT\n");
        Map<String, SourceFileTransaction.Write> writes = new LinkedHashMap<>();
        writes.put("config/config.yaml", new SourceFileTransaction.Write("config/config.yaml", replacement,
                digest(bytes("schemaVersion: att-config/v2.15\nenvironment: SIT\ndbhelpers: [config/custom/dependencies/db-discovery.yaml]\n"
                        + "sutMetrics: {dataSources: [config/sut-metrics/prometheus.yaml]}\n"))));
        transaction.commit(domain, "central", afterUnrelatedChanges, "admin", BEFORE_REVISION,
                AFTER_REVISION, writes, () -> { });

        assertEquals("changed unrelated build output", Files.readString(unrelatedNodeModules.resolve("yaml")));
        assertTrue(Files.readString(outputMarker).startsWith("concurrent runtime output "));
        assertEquals("not an authorable central descriptor", Files.readString(unrelatedConfig.resolve("private.json")));
        assertEquals(replacement.length, Files.size(config.resolve("config.yaml")));
        assertEquals("schemaVersion: att-config/v2.15\nenvironment: UAT\n", Files.readString(config.resolve("config.yaml")));
        assertFalse(Files.exists(transaction.pin(domain, "central", root).resolve("config/custom/dependencies/db-discovery.yaml")),
                "Removed Helper references are retired from the next immutable central revision");
    }

    @Test void customRuntimeConfigPathIsCapturedAtTheStableWorkerPathAndExportedBack() throws Exception {
        String domain = ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG;
        Path root = Files.createDirectories(temp.resolve("custom-runtime-root")).toRealPath();
        Path configured = Files.writeString(root.resolve("runtime.yaml"),
                "schemaVersion: att-config/v2.12\nenvironment: SIT\n");
        Files.writeString(Files.createDirectories(root.resolve("config/tools")).resolve("ping.yaml"),
                "schemaVersion: att-tool/v1\ncommand: [echo]\n");
        Files.writeString(Files.createDirectories(root.resolve("node_modules/.bin")).resolve("yaml"), "unrelated");
        Path data = Files.createDirectories(temp.resolve("custom-runtime-data"));
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier());
        transaction.registerRoot(domain, "central-custom", root, configured);
        Path active = transaction.pin(domain, "central-custom", root);
        assertEquals(Files.readString(configured), Files.readString(active.resolve("config/config.yaml")));
        assertTrue(Files.exists(active.resolve("config/tools/ping.yaml")));
        assertFalse(Files.exists(active.resolve("runtime.yaml")));
        assertFalse(Files.exists(active.resolve("node_modules")));

        byte[] replacement = bytes("schemaVersion: att-config/v2.12\nenvironment: UAT\n");
        Map<String, SourceFileTransaction.Write> writes = new LinkedHashMap<>();
        writes.put("config/config.yaml", new SourceFileTransaction.Write("config/config.yaml", replacement,
                digest(bytes("schemaVersion: att-config/v2.12\nenvironment: SIT\n"))));
        transaction.commit(domain, "central-custom", active, "admin", BEFORE_REVISION, AFTER_REVISION, writes, () -> { });
        assertEquals(new String(replacement, StandardCharsets.UTF_8), Files.readString(configured));
        assertFalse(Files.exists(root.resolve("config/config.yaml")), "The stable revision path must map back to the configured filename");
        assertEquals("unrelated", Files.readString(root.resolve("node_modules/.bin/yaml")));
    }

    @Test void centralExecutionPinDoesNotPromoteExternalMirrorEditsIntoTheActiveRevision() throws Exception {
        String domain = ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG;
        String scope = ChangeSetPublisher.CENTRAL_SCOPE_ID;
        Path root = Files.createDirectories(temp.resolve("central-external-edit-home")).toRealPath();
        Path configured = Files.createDirectories(root.resolve("config")).resolve("config.yaml");
        Files.writeString(configured, "schemaVersion: att-config/v2.12\nenvironment: SIT\n", StandardCharsets.UTF_8);
        Path data = Files.createDirectories(temp.resolve("central-external-edit-data"));
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier());
        transaction.registerRoot(domain, scope, root, configured);
        Path published = transaction.pin(domain, scope, root);
        Files.writeString(configured, "schemaVersion: att-config/v2.12\nenvironment: UAT\n", StandardCharsets.UTF_8);

        Path active = transaction.activeRevisionRoot(domain, scope, root);
        assertFalse(transaction.configuredSourceMatchesActive(domain, scope, root),
                "The central mirror mismatch must be observable without importing it as a revision.");
        assertEquals(published, transaction.pin(domain, scope, root),
                "Studio staging remains based on the verified immutable revision while drift is reported.");
        Path execution = transaction.executionPin(domain, scope, root);

        assertEquals(published, active, "An external mirror edit must not move the published pointer.");
        assertEquals("schemaVersion: att-config/v2.12\nenvironment: SIT\n",
                Files.readString(execution.resolve("config/config.yaml")),
                "New Worker closures must use the approved immutable Config revision.");
        assertEquals("schemaVersion: att-config/v2.12\nenvironment: UAT\n", Files.readString(configured),
                "The external mirror edit remains visible to deployment tooling until explicitly reviewed.");
    }

    @Test void activationRollbackCrashRecoversTheLastKnownGoodPointerAndConfiguredMirror() throws Exception {
        String domain = ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG;
        String scope = ChangeSetPublisher.CENTRAL_SCOPE_ID;
        Path root = Files.createDirectories(temp.resolve("activation-rollback-home")).toRealPath();
        Path configured = Files.createDirectories(root.resolve("config")).resolve("config.yaml");
        String before = "schemaVersion: att-config/v2.12\nenvironment: SIT\n";
        String after = "schemaVersion: att-config/v2.12\nenvironment: UAT\n";
        Files.writeString(configured, before, StandardCharsets.UTF_8);
        Path data = Files.createDirectories(temp.resolve("activation-rollback-data"));
        SourceFileTransaction.FaultInjector crashDuringRollback = new SourceFileTransaction.FaultInjector() {
            @Override public void afterApply(int appliedCount) { }
            @Override public void afterActivationRollbackPointerSwitch() throws java.io.IOException {
                throw new SourceFileTransaction.SimulatedCrash();
            }
        };
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier(), crashDuringRollback);
        transaction.registerRoot(domain, scope, root, configured);
        Path activeBefore = transaction.pin(domain, scope, root);
        String beforeId = activeBefore.getFileName().toString();
        Map<String, SourceFileTransaction.Write> writes = Map.of("config/config.yaml",
                new SourceFileTransaction.Write("config/config.yaml", bytes(after), digest(bytes(before))));

        assertThrows(ChangeSetPublisher.ValidationRejected.class, () -> transaction.commitWithAudit(domain, scope,
                activeBefore, "admin", BEFORE_REVISION, AFTER_REVISION, writes, () -> { },
                "request-activation-rollback", List.of("config/config.yaml"), "CONFIG_CHANGE_SET_PUBLISH", record -> {
                    try { transaction.rollbackActivation(record, "FAILED"); }
                    catch (SourceFileTransaction.SimulatedCrash interrupted) {
                        throw new ChangeSetPublisher.ValidationRejected("ATT-CONFIG-ACTIVATION-FAILED");
                    }
                }));

        Path switchedBack = transaction.activeRevisionRoot(domain, scope, root);
        assertEquals(beforeId, switchedBack.getFileName().toString());
        assertEquals(after, Files.readString(configured), "The injected crash occurs before the mirror export step.");

        AtomicReference<SourceFileTransaction.AuditRecord> recovered = new AtomicReference<>();
        assertEquals(1, transaction.recover(Map.of(domain + ":" + scope, root), recovered::set));
        assertEquals("ROLLED_BACK", recovered.get().outcome);
        assertEquals(beforeId, transaction.activeRevisionRoot(domain, scope, root).getFileName().toString());
        assertEquals(before, Files.readString(configured));
        assertEquals(0, transaction.recover(Map.of(domain + ":" + scope, root), ignored -> fail("rollback audit replayed twice")));
    }

    @Test void activationRollbackIntentRecoversWhenTheProcessStopsBeforePointerSwitch() throws Exception {
        String domain = ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG;
        String scope = ChangeSetPublisher.CENTRAL_SCOPE_ID;
        Path root = Files.createDirectories(temp.resolve("activation-rollback-before-switch-home")).toRealPath();
        Path configured = Files.createDirectories(root.resolve("config")).resolve("config.yaml");
        String before = "schemaVersion: att-config/v2.12\nenvironment: SIT\n";
        String after = "schemaVersion: att-config/v2.12\nenvironment: UAT\n";
        Files.writeString(configured, before, StandardCharsets.UTF_8);
        Path data = Files.createDirectories(temp.resolve("activation-rollback-before-switch-data"));
        SourceFileTransaction.FaultInjector crashBeforeSwitch = new SourceFileTransaction.FaultInjector() {
            @Override public void afterApply(int appliedCount) { }
            @Override public void beforeActivationRollbackPointerSwitch() throws java.io.IOException {
                throw new SourceFileTransaction.SimulatedCrash();
            }
        };
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier(), crashBeforeSwitch);
        transaction.registerRoot(domain, scope, root, configured);
        Path activeBefore = transaction.pin(domain, scope, root);
        String beforeId = activeBefore.getFileName().toString();
        Map<String, SourceFileTransaction.Write> writes = Map.of("config/config.yaml",
                new SourceFileTransaction.Write("config/config.yaml", bytes(after), digest(bytes(before))));

        assertThrows(ChangeSetPublisher.ValidationRejected.class, () -> transaction.commitWithAudit(domain, scope,
                activeBefore, "admin", BEFORE_REVISION, AFTER_REVISION, writes, () -> { },
                "request-activation-rollback-before-switch", List.of("config/config.yaml"),
                "CONFIG_CHANGE_SET_PUBLISH", record -> {
                    try { transaction.rollbackActivation(record, "FAILED"); }
                    catch (SourceFileTransaction.SimulatedCrash interrupted) {
                        throw new ChangeSetPublisher.ValidationRejected("ATT-CONFIG-ACTIVATION-FAILED");
                    }
                }));
        assertEquals(after, Files.readString(configured));
        assertNotEquals(beforeId, transaction.activeRevisionRoot(domain, scope, root).getFileName().toString());

        AtomicReference<SourceFileTransaction.AuditRecord> recovered = new AtomicReference<>();
        assertEquals(1, transaction.recover(Map.of(domain + ":" + scope, root), recovered::set));
        assertEquals("ROLLED_BACK", recovered.get().outcome);
        assertEquals(beforeId, transaction.activeRevisionRoot(domain, scope, root).getFileName().toString());
        assertEquals(before, Files.readString(configured));
    }

    @Test void failedActivationRollbackDeletesTheCandidateAndRestoresTheConfiguredMirror() throws Exception {
        String domain = ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG;
        String scope = ChangeSetPublisher.CENTRAL_SCOPE_ID;
        Path root = Files.createDirectories(temp.resolve("activation-rollback-success-home")).toRealPath();
        Path configured = Files.createDirectories(root.resolve("config")).resolve("config.yaml");
        String before = "schemaVersion: att-config/v2.12\nenvironment: SIT\n";
        String after = "schemaVersion: att-config/v2.12\nenvironment: UAT\n";
        Files.writeString(configured, before, StandardCharsets.UTF_8);
        Path data = Files.createDirectories(temp.resolve("activation-rollback-success-data"));
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier());
        transaction.registerRoot(domain, scope, root, configured);
        Path activeBefore = transaction.pin(domain, scope, root);
        String beforeId = activeBefore.getFileName().toString();
        AtomicReference<String> candidateId = new AtomicReference<>();
        Map<String, SourceFileTransaction.Write> writes = Map.of("config/config.yaml",
                new SourceFileTransaction.Write("config/config.yaml", bytes(after), digest(bytes(before))));

        assertThrows(ChangeSetPublisher.ValidationRejected.class, () -> transaction.commitWithAudit(domain, scope,
                activeBefore, "admin", BEFORE_REVISION, AFTER_REVISION, writes, () -> { },
                "request-activation-rollback-success", List.of("config/config.yaml"), "CONFIG_CHANGE_SET_PUBLISH", record -> {
                    candidateId.set(record.afterSnapshotId);
                    transaction.rollbackActivation(record, "FAILED");
                    throw new ChangeSetPublisher.ValidationRejected("ATT-CONFIG-ACTIVATION-FAILED");
                }));

        assertEquals(beforeId, transaction.activeRevisionRoot(domain, scope, root).getFileName().toString());
        assertEquals(before, Files.readString(configured));
        assertNotNull(candidateId.get());
        assertThrows(java.io.IOException.class, () -> transaction.revisionRoot(domain, scope, root, candidateId.get()),
                "A fully audited rollback must reclaim the unpublished candidate revision.");
        assertEquals(0, transaction.recover(Map.of(domain + ":" + scope, root), ignored -> fail("completed rollback remained journaled")));
    }

    @Test void committedConfigCanRollBackAfterItsPublicationJournalWasCleaned() throws Exception {
        String domain = ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG;
        String scope = ChangeSetPublisher.CENTRAL_SCOPE_ID;
        Path root = Files.createDirectories(temp.resolve("post-commit-rollback-home")).toRealPath();
        Path configured = Files.createDirectories(root.resolve("config")).resolve("config.yaml");
        String before = "schemaVersion: att-config/v2.12\nenvironment: SIT\n";
        String after = "schemaVersion: att-config/v2.12\nenvironment: UAT\n";
        Files.writeString(configured, before, StandardCharsets.UTF_8);
        Path data = Files.createDirectories(temp.resolve("post-commit-rollback-data"));
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier());
        transaction.registerRoot(domain, scope, root, configured);
        Path activeBefore = transaction.pin(domain, scope, root);
        String beforeId = activeBefore.getFileName().toString();
        AtomicReference<SourceFileTransaction.AuditRecord> committed = new AtomicReference<>();
        Map<String, SourceFileTransaction.Write> writes = Map.of("config/config.yaml",
                new SourceFileTransaction.Write("config/config.yaml", bytes(after), digest(bytes(before))));

        transaction.commitWithAudit(domain, scope, activeBefore, "admin", BEFORE_REVISION, AFTER_REVISION, writes,
                () -> { }, "request-post-commit-rollback", List.of("config/config.yaml"),
                "CONFIG_CHANGE_SET_PUBLISH", record -> committed.set(record));

        assertNotNull(committed.get());
        assertEquals(after, Files.readString(configured));
        assertEquals(committed.get().afterSnapshotId,
                transaction.activeRevisionRoot(domain, scope, root).getFileName().toString());
        transaction.rollbackActivation(committed.get(), "FAILED");
        assertEquals(beforeId, transaction.activeRevisionRoot(domain, scope, root).getFileName().toString());
        assertEquals(before, Files.readString(configured));
        assertTrue(Files.exists(transaction.revisionRoot(domain, scope, root, committed.get().afterSnapshotId)),
                "The rejected candidate stays available until its rollback audit is durable.");

        transaction.completeActivationRollback(committed.get());

        assertThrows(java.io.IOException.class,
                () -> transaction.revisionRoot(domain, scope, root, committed.get().afterSnapshotId));
        assertEquals(0, transaction.recover(Map.of(domain + ":" + scope, root), ignored -> fail("completed rollback remained journaled")));
    }

    @Test void executionSnapshotKeepsBothReadsOnTheAcceptedBytesWhenSameOwnerMutatesPinnedRevision() throws Exception {
        Path root = initialTree();
        Path data = Files.createDirectories(temp.resolve("execution-snapshot-data"));
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier());
        registerPackage(transaction, root);
        Path revision = transaction.pin(PACKAGE, SCOPE, root);
        Path execution = transaction.executionPin(PACKAGE, SCOPE, root);
        assertNotEquals(revision, execution);
        String expectedExecutionDigest = SourceRevisionStore.treeDigest(PACKAGE, execution);

        String firstRead = Files.readString(execution.resolve("templates/a.yaml"), StandardCharsets.UTF_8);
        Path changed = revision.resolve("templates/b.yaml");
        if (!Files.getFileStore(changed).supportsFileAttributeView("posix")) return;
        Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(changed);
        permissions.add(PosixFilePermission.OWNER_WRITE);
        Files.setPosixFilePermissions(changed, permissions);
        Files.writeString(changed, "tampered between Worker reads", StandardCharsets.UTF_8);
        String secondRead = Files.readString(execution.resolve("templates/b.yaml"), StandardCharsets.UTF_8);
        assertEquals("old-a", firstRead);
        assertEquals("old-b", secondRead);
        assertEquals(expectedExecutionDigest, SourceRevisionStore.treeDigest(PACKAGE, execution));
        assertThrows(java.io.IOException.class, () -> transaction.executionPin(PACKAGE, SCOPE, root),
                "A corrupted published revision must fail closed for new execution snapshots");
    }

    @Test void historyRetentionKeepsCurrentAndReferencedRevisionsAndReclaimsOrphanCopies() throws Exception {
        Path root=initialTree(),data=Files.createDirectories(temp.resolve("history-retention-data"));
        SourceFileTransaction transaction=new SourceFileTransaction(data,new SourcePublicationBarrier());
        registerPackage(transaction, root);
        Path initial=transaction.pin(PACKAGE,SCOPE,root);String initialId=initial.getFileName().toString();
        transaction.executionPin(PACKAGE,SCOPE,root);
        transaction.commit(PACKAGE,SCOPE,initial,"owner",BEFORE_REVISION,AFTER_REVISION,
                writes("old-a","old-b","first-a","first-b"),()->{});
        Path first=transaction.pin(PACKAGE,SCOPE,root);String firstId=first.getFileName().toString();
        transaction.executionPin(PACKAGE,SCOPE,root);
        transaction.commit(PACKAGE,SCOPE,first,"owner",AFTER_REVISION,BEFORE_REVISION,
                writes("first-a","first-b","second-a","second-b"),()->{});
        Path active=transaction.pin(PACKAGE,SCOPE,root);String activeId=active.getFileName().toString();
        transaction.executionPin(PACKAGE,SCOPE,root);

        Path store=active.getParent().getParent();
        Path interruptedCopy=Files.createDirectories(store.resolve("executions/.copy-interrupted"));
        Files.writeString(interruptedCopy.resolve("partial"),"partial");
        // No concurrent publication is present in this fixture; the WriterLock is the cross-process GC fence.
        try(SourceRevisionStore.WriterLock ignored=transaction.lock(PACKAGE,SCOPE,root)) {
            transaction.pruneUnreferencedRevisions(PACKAGE,SCOPE,root,Set.of(firstId));
        }

        assertTrue(Files.isDirectory(transaction.revisionRoot(PACKAGE,SCOPE,root,firstId)));
        assertTrue(Files.isDirectory(transaction.revisionRoot(PACKAGE,SCOPE,root,activeId)));
        assertThrows(java.io.IOException.class,()->transaction.revisionRoot(PACKAGE,SCOPE,root,initialId));
        assertFalse(Files.exists(store.resolve("executions").resolve(initialId)));
        assertTrue(Files.isDirectory(store.resolve("executions").resolve(firstId)));
        assertTrue(Files.isDirectory(store.resolve("executions").resolve(activeId)));
        assertFalse(Files.exists(interruptedCopy));
    }

    @Test void durableAdmissionHoldsBothScopeLocksUntilCollectorCanSeeLeaseAcrossProcesses() throws Exception {
        pairReferenceBlocksCollector(false);
    }

    @Test void directDraftReferenceBlocksCollectorAcrossProcesses() throws Exception {
        pairReferenceBlocksCollector(true);
    }

    private void pairReferenceBlocksCollector(boolean direct) throws Exception {
        Path root=initialTree(), data=Files.createDirectories(temp.resolve("pair-lock-data"));
        Path central=Files.createDirectories(temp.resolve("central")).toRealPath();
        Files.createDirectories(central.resolve("config"));
        Files.writeString(central.resolve("config/config.yaml"),"schemaVersion: att-config/v2.12\nenvironment: SIT\n");
        SourceFileTransaction tx=new SourceFileTransaction(data,new SourcePublicationBarrier());
        registerPackage(tx,root);
        registerCentral(tx,ChangeSetPublisher.CENTRAL_SCOPE_ID,central);
        Path old=tx.pin(PACKAGE,SCOPE,root), config=tx.pin(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,
                ChangeSetPublisher.CENTRAL_SCOPE_ID,central);
        tx.commit(PACKAGE,SCOPE,old,"owner",BEFORE_REVISION,AFTER_REVISION,
                writes("old-a","old-b","new-a","new-b"),()->{});
        var kind=att.server.api.source.SourceManagementContracts.RevisionKind.PACKAGE_SOURCE;
        var packageId=att.server.api.source.SourceManagementContracts.RevisionIdentity.of(kind,SCOPE,old.getFileName().toString());
        var configId=att.server.api.source.SourceManagementContracts.RevisionIdentity.of(
                att.server.api.source.SourceManagementContracts.RevisionKind.CONFIG_SOURCE,
                ChangeSetPublisher.CENTRAL_SCOPE_ID,config.getFileName().toString());
        var revisions=new att.server.api.source.SourceManagementContracts.RevisionSet(null,null,null,null,configId,
                null,null,null,null,packageId,null);
        JobSourceClosureStore closures=new JobSourceClosureStore(data);
        closures.registerSnapshot(packageId,PACKAGE,old);
        closures.registerSnapshot(configId,ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,config);
        Path ready=temp.resolve("collector.ready"), go=temp.resolve("collector.go"), result=temp.resolve("collector.result");
        Process collector=startProbe("--collect",data.toString(),root.toString(),ready.toString(),go.toString(),result.toString());
        try {
            awaitFile(ready,"collector did not start");
            tx.withRevisionPairLocks(SCOPE,root,central,()->{
                Files.writeString(go,"go");
                Thread.sleep(300);
                assertFalse(Files.exists(result),"collector must wait until ownership is durable");
                if(direct) closures.acquireRevisionPair(revisions.packageSourceRevision,old,revisions.configSource,config,"draft:test");
                else closures.acquire(new att.server.api.source.SourceManagementContracts.SourceLeaseRequest(
                        SCOPE,"SIT",revisions,List.of("templates/a.yaml","config/config.yaml"),"job:J0000000000000001"));
                return null;
            });
            assertProcessSuccess(collector,"collector failed");
            assertEquals(old.getFileName().toString(),Files.readString(result));
            assertTrue(Files.isDirectory(old));
        } finally { collector.destroyForcibly(); }
    }

    @Test void pinnedRevisionsAreReadOnlyAndDelayedReadersKeepTheirOriginalTree() throws Exception {
        Path root = initialTree();
        Path data = Files.createDirectories(temp.resolve("data"));
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier());
        registerPackage(transaction, root);
        Path delayedPin = transaction.pin(PACKAGE, SCOPE, root);
        Path pinnedFile = delayedPin.resolve("templates/a.yaml");
        if (Files.getFileStore(pinnedFile).supportsFileAttributeView("posix")) {
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(pinnedFile);
            assertFalse(permissions.contains(PosixFilePermission.OWNER_WRITE));
            assertFalse(permissions.contains(PosixFilePermission.GROUP_WRITE));
            assertFalse(permissions.contains(PosixFilePermission.OTHERS_WRITE));
            assertThrows(java.io.IOException.class, () -> Files.writeString(pinnedFile, "tampered", StandardCharsets.UTF_8));
        }
        assertPair(delayedPin, "old-a", "old-b");

        transaction.commit(PACKAGE, SCOPE, delayedPin, "owner", BEFORE_REVISION, AFTER_REVISION,
                writes("old-a", "old-b", "new-a", "new-b"), () -> { });
        assertPair(delayedPin, "old-a", "old-b");
        assertPair(transaction.pin(PACKAGE, SCOPE, root), "new-a", "new-b");
    }

    @Test void sameOwnerRevisionMutationIsDetectedByTheNextContentVerifiedPin() throws Exception {
        Path root = initialTree();
        Path data = Files.createDirectories(temp.resolve("same-owner-tamper-data"));
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier());
        registerPackage(transaction, root);
        Path revision = transaction.pin(PACKAGE, SCOPE, root);
        Path file = revision.resolve("templates/a.yaml");
        if (!Files.getFileStore(file).supportsFileAttributeView("posix")) return;

        Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(file);
        permissions.add(PosixFilePermission.OWNER_WRITE);
        Files.setPosixFilePermissions(file, permissions);
        Files.writeString(file, "tampered by the owning Server identity", StandardCharsets.UTF_8);
        java.io.IOException rejected = assertThrows(java.io.IOException.class, () -> transaction.pin(PACKAGE, SCOPE, root));
        assertTrue(rejected.getMessage().contains("integrity check"), rejected.getMessage());
    }

    @Test void sameOwnerCentralRevisionMutationIsRejectedAtDelayedUse() throws Exception {
        String domain = ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG;
        Path root = Files.createDirectories(temp.resolve("same-owner-central-tamper-home")).toRealPath();
        Path config = Files.createDirectories(root.resolve("config"));
        Files.writeString(config.resolve("config.yaml"), "schemaVersion: att-config/v2.12\nenvironment: SIT\n");
        Path data = Files.createDirectories(temp.resolve("same-owner-central-tamper-data"));
        SourceFileTransaction centralTx = new SourceFileTransaction(data, new SourcePublicationBarrier());
        registerCentral(centralTx, "central", root);
        Path revision = centralTx.pin(domain, "central", root);
        String expectedDigest = SourceRevisionStore.treeDigest(domain, revision);
        Path pinnedConfig = revision.resolve("config/config.yaml");
        if (!Files.getFileStore(pinnedConfig).supportsFileAttributeView("posix")) return;

        Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(pinnedConfig);
        permissions.add(PosixFilePermission.OWNER_WRITE);
        Files.setPosixFilePermissions(pinnedConfig, permissions);
        Files.writeString(pinnedConfig, "tampered central config", StandardCharsets.UTF_8);

        java.io.IOException rejected = assertThrows(java.io.IOException.class,
                () -> ServerRuntime.verifyAcceptedCentralSource(revision, expectedDigest));
        assertTrue(rejected.getMessage().contains("integrity check"), rejected.getMessage());
    }

    @Test void atomicSwitchKeepsDelayedWorkerPinnedAndSeparateProcessReadersCoherent() throws Exception {
        Path root = initialTree();
        Path data = Files.createDirectories(temp.resolve("data"));
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier());
        registerPackage(transaction, root);
        Path delayedWorkerPin = transaction.pin(PACKAGE, SCOPE, root);
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch allowWorkerExit = new CountDownLatch(1);
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        Thread delayedWorker = new Thread(() -> {
            try {
                workerStarted.countDown();
                assertTrue(allowWorkerExit.await(10, TimeUnit.SECONDS));
                assertPair(delayedWorkerPin, "old-a", "old-b");
            } catch (Throwable failure) { workerFailure.set(failure); }
        }, "delayed-source-worker-test");
        delayedWorker.start();
        assertTrue(workerStarted.await(2, TimeUnit.SECONDS));

        Path done = temp.resolve("reader.done");
        Path result = temp.resolve("reader.result");
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        Process reader = new ProcessBuilder(java.toString(), "-cp", classpath,
                "att.server.SourceRevisionProbe", data.toString(), root.toString(), done.toString(), result.toString())
                .redirectErrorStream(true).start();
        long readerStartDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        while(!Files.exists(result)&&System.nanoTime()<readerStartDeadline)Thread.sleep(10);
        assertTrue(Files.exists(result),"separate reader process did not start");

        AtomicBoolean apiDone=new AtomicBoolean();
        AtomicReference<Throwable> apiFailure=new AtomicReference<>();
        Thread apiReader=new Thread(()->{
            try {
                while(!apiDone.get()) {
                    Path pinned=transaction.pin(PACKAGE,SCOPE,root);
                    String first=Files.readString(pinned.resolve("templates/a.yaml"));
                    String second=Files.readString(pinned.resolve("templates/b.yaml"));
                    boolean initial="old-a".equals(first)&&"old-b".equals(second);
                    boolean published=first.equals(second)&&first.startsWith("pair-");
                    if(!initial&&!published)throw new AssertionError("in-process API read observed a mixed source revision");
                }
            } catch(Throwable failure) { apiFailure.set(failure); }
        },"pinned-source-api-reader-test");
        apiReader.setDaemon(true);apiReader.start();

        String beforeA="old-a",beforeB="old-b";
        for (int index = 1; index <= 20; index++) {
            Path active = transaction.pin(PACKAGE, SCOPE, root);
            String suffix = Integer.toString(index);
            transaction.commit(PACKAGE, SCOPE, active, "owner", BEFORE_REVISION, digest("revision-" + suffix),
                    writes(beforeA,beforeB,"pair-"+suffix,"pair-"+suffix), () -> { });
            beforeA="pair-"+suffix;beforeB=beforeA;
        }
        apiDone.set(true);apiReader.join(5000);
        assertFalse(apiReader.isAlive());
        assertNull(apiFailure.get());
        Files.writeString(done, "done", StandardCharsets.UTF_8);
        assertTrue(reader.waitFor(20, TimeUnit.SECONDS), "separate reader process did not finish");
        String processOutput = new String(reader.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, reader.exitValue(), processOutput);
        assertTrue(Files.exists(result), processOutput);
        assertEquals("coherent", Files.readString(result, StandardCharsets.UTF_8));
        assertPair(transaction.pin(PACKAGE, SCOPE, root), "pair-20", "pair-20");

        allowWorkerExit.countDown();
        delayedWorker.join(5000);
        assertFalse(delayedWorker.isAlive());
        assertNull(workerFailure.get());
        assertPair(delayedWorkerPin, "old-a", "old-b");
    }

    @Test void staleFileHashesAreCheckedBeforeTheActivePointerMoves() throws Exception {
        Path root = initialTree();
        Path data = Files.createDirectories(temp.resolve("data"));
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier());
        registerPackage(transaction, root);
        Path active = transaction.pin(PACKAGE, SCOPE, root);
        Map<String, SourceFileTransaction.Write> writes = writes("old-a", "old-b", "changed-a", "changed-b");
        writes.put("templates/b.yaml", new SourceFileTransaction.Write("templates/b.yaml", bytes("changed-b"), digest(bytes("stale"))));
        assertThrows(SourceFileTransaction.RevisionConflict.class, () -> transaction.commit(
                PACKAGE, SCOPE, active, "owner", BEFORE_REVISION, AFTER_REVISION, writes, () -> { }));
        assertPair(transaction.pin(PACKAGE, SCOPE, root), "old-a", "old-b");
    }

    @Test void publishedRevisionFilesKeepReaderModesWithoutWritePermissions() throws Exception {
        Path root=initialTree();
        if(!Files.getFileStore(root).supportsFileAttributeView("posix"))return;
        Path source=root.resolve("templates/a.yaml");
        Set<PosixFilePermission> readable=EnumSet.of(PosixFilePermission.OWNER_READ,PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.GROUP_READ);
        Files.setPosixFilePermissions(source,readable);
        SourceFileTransaction transaction=new SourceFileTransaction(Files.createDirectories(temp.resolve("data")),new SourcePublicationBarrier());
        registerPackage(transaction, root);
        Path active=transaction.pin(PACKAGE,SCOPE,root);
        Map<String,SourceFileTransaction.Write> writes=new LinkedHashMap<>();
        writes.put("templates/a.yaml",new SourceFileTransaction.Write("templates/a.yaml",bytes("replacement"),digest(bytes("old-a"))));
        writes.put("templates/new.yaml",new SourceFileTransaction.Write("templates/new.yaml",bytes("new"),null));
        transaction.commit(PACKAGE,SCOPE,active,"owner",BEFORE_REVISION,AFTER_REVISION,writes,()->{});
        Path published=transaction.pin(PACKAGE,SCOPE,root);
        assertEquals(EnumSet.of(PosixFilePermission.OWNER_READ,PosixFilePermission.GROUP_READ),
                Files.getPosixFilePermissions(published.resolve("templates/a.yaml")));
        assertEquals(EnumSet.of(PosixFilePermission.OWNER_READ),
                Files.getPosixFilePermissions(published.resolve("templates/new.yaml")));
    }

    @Test void ownerChmodMutationIsDetectedBeforeTheRevisionCanBePinnedAgain() throws Exception {
        Path root = initialTree();
        if (!Files.getFileStore(root).supportsFileAttributeView("posix")) return;
        SourceFileTransaction transaction = new SourceFileTransaction(Files.createDirectories(temp.resolve("data")),
                new SourcePublicationBarrier());
        registerPackage(transaction, root);
        Path pinned = transaction.pin(PACKAGE, SCOPE, root);
        Path file = pinned.resolve("templates/a.yaml");
        Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(file);
        permissions.add(PosixFilePermission.OWNER_WRITE);
        Files.setPosixFilePermissions(file, permissions);
        Files.writeString(file, "tamper", StandardCharsets.UTF_8);

        java.io.IOException rejected = assertThrows(java.io.IOException.class,
                () -> transaction.pin(PACKAGE, SCOPE, root));
        assertTrue(rejected.getMessage().contains("integrity check"), rejected.getMessage());
    }

    @Test void sameSizeConfiguredReplacementRequiresExplicitImportToCreateANewRevision() throws Exception {
        Path root = initialTree();
        SourceFileTransaction transaction = new SourceFileTransaction(Files.createDirectories(temp.resolve("data")),
                new SourcePublicationBarrier());
        registerPackage(transaction, root);
        Path pinnedBefore = transaction.pin(PACKAGE, SCOPE, root);
        Path configuredFile = root.resolve("templates/a.yaml");
        java.nio.file.attribute.FileTime originalTime = Files.getLastModifiedTime(configuredFile);
        Files.writeString(configuredFile, "new-a", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(configuredFile, originalTime);

        Path pinnedAfterRead = transaction.pin(PACKAGE, SCOPE, root);
        assertEquals(pinnedBefore, pinnedAfterRead);
        assertEquals("old-a", Files.readString(pinnedAfterRead.resolve("templates/a.yaml"), StandardCharsets.UTF_8));

        SourceFileTransaction.ImportResult imported = transaction.importConfiguredSource(PACKAGE, SCOPE, root);
        assertTrue(imported.published);
        assertNotEquals(pinnedBefore, imported.root);
        assertEquals("new-a", Files.readString(imported.root.resolve("templates/a.yaml"), StandardCharsets.UTF_8));
    }

    @Test void identicalPublishCandidateIsANoOpAndLeavesTheActiveRevision() throws Exception {
        Path root = initialTree();
        SourceFileTransaction transaction = new SourceFileTransaction(Files.createDirectories(temp.resolve("data")),
                new SourcePublicationBarrier());
        registerPackage(transaction, root);
        Path active = transaction.pin(PACKAGE, SCOPE, root);
        String beforeId = active.getFileName().toString();
        Map<String, SourceFileTransaction.Write> identical = writes("old-a", "old-b", "old-a", "old-b");
        SourceFileTransaction.CommitResult result = transaction.commitWithAudit(PACKAGE, SCOPE, active, "alice",
                BEFORE_REVISION, AFTER_REVISION, identical, () -> { },
                "request-noop", List.of("templates/a.yaml", "templates/b.yaml"), "SOURCE_CHANGE_SET_PUBLISH",
                "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd", "NOT_APPLICABLE", null,
                record -> { });
        assertTrue(result.noop);
        assertFalse(result.published);
        assertEquals(beforeId, transaction.pin(PACKAGE, SCOPE, root).getFileName().toString());
        assertPair(transaction.pin(PACKAGE, SCOPE, root), "old-a", "old-b");
    }

    @Test void packageExecutionPinDoesNotPromoteExternalMirrorEditsIntoTheActiveRevision() throws Exception {
        Path root = initialTree();
        Path data = Files.createDirectories(temp.resolve("package-external-edit-data"));
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier());
        registerPackage(transaction, root);
        Path published = transaction.pin(PACKAGE, SCOPE, root);
        Files.writeString(root.resolve("templates/a.yaml"), "deployment-a", StandardCharsets.UTF_8);

        Path active = transaction.activeRevisionRoot(PACKAGE, SCOPE, root);
        assertFalse(transaction.configuredSourceMatchesActive(PACKAGE, SCOPE, root));
        assertEquals(published, transaction.pin(PACKAGE, SCOPE, root));
        Path execution = transaction.executionPin(PACKAGE, SCOPE, root);

        assertEquals(published, active);
        assertEquals("old-a", Files.readString(execution.resolve("templates/a.yaml"), StandardCharsets.UTF_8));
        assertEquals("deployment-a", Files.readString(root.resolve("templates/a.yaml"), StandardCharsets.UTF_8));
    }

    @Test void auditFailureKeepsCommittedJournalForIdempotentRecoveryReplay() throws Exception {
        Path root = initialTree();
        Path data = Files.createDirectories(temp.resolve("data"));
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier());
        registerPackage(transaction, root);
        Path active = transaction.pin(PACKAGE, SCOPE, root);
        String validationRevision = "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc";
        SourceFileTransaction.CommitResult committed = transaction.commitWithAudit(PACKAGE, SCOPE, active, "alice",
                BEFORE_REVISION, AFTER_REVISION, writes("old-a", "old-b", "new-a", "new-b"), () -> { },
                "request-252", List.of("templates/b.yaml", "templates/a.yaml"), "SOURCE_RESTORE_PUBLISH",
                validationRevision, "NOT_APPLICABLE","R22222222222222222222222222222222",
                record -> { throw new java.io.IOException("injected durable audit failure"); });
        assertEquals(AFTER_REVISION, committed.revision);
        assertFalse(committed.auditConfirmed);
        assertPair(transaction.pin(PACKAGE, SCOPE, root), "new-a", "new-b");

        Map<String, SourceFileTransaction.AuditRecord> events = new LinkedHashMap<>();
        Map<String, Path> trusted = Map.of(PACKAGE + ":" + SCOPE, root);
        assertEquals(1, transaction.recover(trusted, record -> events.putIfAbsent(record.transactionId, record)));
        assertEquals(0, transaction.recover(trusted, record -> events.putIfAbsent(record.transactionId, record)));
        assertEquals(1, events.size());
        SourceFileTransaction.AuditRecord record = events.values().iterator().next();
        assertEquals("alice", record.actor);
        assertEquals(PACKAGE, record.domain);
        assertEquals(SCOPE, record.scopeId);
        assertEquals(List.of("templates/a.yaml", "templates/b.yaml"), record.resources);
        assertEquals(BEFORE_REVISION, record.beforeRevision);
        assertEquals(AFTER_REVISION, record.afterRevision);
        assertEquals("request-252", record.requestId);
        assertTrue(record.beforeSnapshotId.matches("R[A-F0-9]{32}"));
        assertTrue(record.afterSnapshotId.matches("R[A-F0-9]{32}"));
        assertTrue(Files.isDirectory(transaction.revisionRoot(PACKAGE, SCOPE, root, record.afterSnapshotId)));
        assertEquals(validationRevision, record.validationRevision);
        assertEquals("NOT_APPLICABLE", record.activationStatus);
        assertEquals("R22222222222222222222222222222222",record.restoredFromSnapshotId);
        assertDoesNotThrow(() -> java.time.Instant.parse(record.createdAt));
        assertEquals("COMMITTED", record.outcome);
    }

    @Test void crashImmediatelyAfterPointerSwitchRecoversTheCommittedAuditOutcome() throws Exception {
        Path root = initialTree();
        Path data = Files.createDirectories(temp.resolve("data"));
        SourceFileTransaction.FaultInjector afterSwitch = new SourceFileTransaction.FaultInjector() {
            @Override public void afterApply(int appliedCount) { }
            @Override public void afterPointerSwitch() throws java.io.IOException { throw new SourceFileTransaction.SimulatedCrash(); }
        };
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier(), afterSwitch);
        registerPackage(transaction, root);
        Path active = transaction.pin(PACKAGE, SCOPE, root);
        assertThrows(SourceFileTransaction.SimulatedCrash.class, () -> transaction.commitWithAudit(PACKAGE, SCOPE,
                active, "alice", BEFORE_REVISION, AFTER_REVISION, writes("old-a", "old-b", "new-a", "new-b"),
                () -> { }, "request-after-switch", List.of("templates/a.yaml", "templates/b.yaml"),
                "SOURCE_CHANGE_SET_PUBLISH", record -> fail("audit must be replayed on recovery")));
        assertPair(transaction.pin(PACKAGE, SCOPE, root), "new-a", "new-b");
        AtomicReference<SourceFileTransaction.AuditRecord> recovered = new AtomicReference<>();
        assertEquals(1, transaction.recover(Map.of(PACKAGE + ":" + SCOPE, root), recovered::set));
        assertEquals("COMMITTED", recovered.get().outcome);
        assertEquals("request-after-switch", recovered.get().requestId);
        assertEquals(AFTER_REVISION, recovered.get().afterRevision);
        assertTrue(recovered.get().beforeSnapshotId.matches("R[A-F0-9]{32}"));
        assertTrue(recovered.get().afterSnapshotId.matches("R[A-F0-9]{32}"));
        assertEquals("NOT_APPLICABLE", recovered.get().activationStatus);
        assertDoesNotThrow(() -> java.time.Instant.parse(recovered.get().createdAt));
        assertPair(transaction.pin(PACKAGE, SCOPE, root), "new-a", "new-b");
    }

    @Test void configuredImportPublishesExecutableBitOnlyChangesAndTreatsIdenticalContentAsNoOp() throws Exception {
        Path root = initialTree();
        if (!Files.getFileStore(root).supportsFileAttributeView("posix")) return;
        Path script = Files.writeString(Files.createDirectories(root.resolve("tools")).resolve("run.sh"),
                "#!/bin/sh\necho ok\n", StandardCharsets.UTF_8);
        Path data = Files.createDirectories(temp.resolve("configured-import-exec-data"));
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier());
        registerPackage(transaction, root);
        Path active = transaction.pin(PACKAGE, SCOPE, root);
        String beforeId = active.getFileName().toString();

        Files.setPosixFilePermissions(script, EnumSet.of(
                PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE));
        SourceFileTransaction.CommitResult published = transaction.commitConfiguredImport(
                PACKAGE, SCOPE, root, "alice", "request-chmod-on", () -> { }, null, record -> { });
        assertTrue(published.published);
        assertFalse(published.noop);
        String afterChmodId = transaction.activeRevisionId(PACKAGE, SCOPE, root);
        assertNotEquals(beforeId, afterChmodId);
        assertTrue(Files.isExecutable(transaction.pin(PACKAGE, SCOPE, root).resolve("tools/run.sh")));

        Files.setPosixFilePermissions(script, EnumSet.of(
                PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        SourceFileTransaction.CommitResult chmodOff = transaction.commitConfiguredImport(
                PACKAGE, SCOPE, root, "alice", "request-chmod-off", () -> { }, null, record -> { });
        assertTrue(chmodOff.published);
        assertFalse(chmodOff.noop);
        assertNotEquals(afterChmodId, transaction.activeRevisionId(PACKAGE, SCOPE, root));

        String identicalBefore = transaction.activeRevisionId(PACKAGE, SCOPE, root);
        SourceFileTransaction.CommitResult noop = transaction.commitConfiguredImport(
                PACKAGE, SCOPE, root, "alice", "request-identical", () -> { }, null, record -> { });
        assertTrue(noop.noop);
        assertFalse(noop.published);
        assertEquals(identicalBefore, transaction.activeRevisionId(PACKAGE, SCOPE, root));
    }

    @Test void configuredImportValidationFailureLeavesLastKnownGoodRevision() throws Exception {
        Path root = initialTree();
        Path data = Files.createDirectories(temp.resolve("configured-import-reject-data"));
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier());
        registerPackage(transaction, root);
        Path before = transaction.pin(PACKAGE, SCOPE, root);
        String beforeId = before.getFileName().toString();
        Files.writeString(root.resolve("templates/a.yaml"), "deployed-a", StandardCharsets.UTF_8);

        ChangeSetPublisher.ValidationRejected rejected = assertThrows(ChangeSetPublisher.ValidationRejected.class,
                () -> transaction.commitConfiguredImport(PACKAGE, SCOPE, root, "alice", "request-reject",
                        () -> { },
                        (candidate, configured) -> {
                            throw new ChangeSetPublisher.ValidationRejected("ATT-CONFIGURED-IMPORT-INVALID-MANIFEST");
                        },
                        record -> fail("audit must not record a rejected import")));
        assertEquals("ATT-CONFIGURED-IMPORT-INVALID-MANIFEST", rejected.code);
        assertEquals(beforeId, transaction.pin(PACKAGE, SCOPE, root).getFileName().toString());
        assertPair(transaction.pin(PACKAGE, SCOPE, root), "old-a", "old-b");
        assertEquals("deployed-a", Files.readString(root.resolve("templates/a.yaml"), StandardCharsets.UTF_8));
    }

    @Test void recoversExistingRevisionJournalV2WithoutInventingMissingMetadata() throws Exception {
        Path root = initialTree();
        Path data = Files.createDirectories(temp.resolve("data"));
        SourceFileTransaction.FaultInjector afterSwitch = new SourceFileTransaction.FaultInjector() {
            @Override public void afterApply(int appliedCount) { }
            @Override public void afterPointerSwitch() throws java.io.IOException { throw new SourceFileTransaction.SimulatedCrash(); }
        };
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier(), afterSwitch);
        registerPackage(transaction, root);
        Path active = transaction.pin(PACKAGE, SCOPE, root);
        assertThrows(SourceFileTransaction.SimulatedCrash.class, () -> transaction.commitWithAudit(PACKAGE, SCOPE,
                active, "alice", BEFORE_REVISION, AFTER_REVISION, writes("old-a", "old-b", "new-a", "new-b"),
                () -> { }, "request-v2", List.of("templates/a.yaml"), "SOURCE_CHANGE_SET_PUBLISH",
                record -> fail("audit must be replayed on recovery")));

        Path transactionDirectory;
        try (java.util.stream.Stream<Path> entries = Files.list(data.resolve("source-transactions"))) {
            transactionDirectory = entries.findFirst().orElseThrow();
        }
        Path journal = transactionDirectory.resolve("journal");
        List<String> lines = new java.util.ArrayList<>(Files.readAllLines(journal, StandardCharsets.UTF_8));
        String[] header = lines.get(0).split("\\t", -1);
        assertEquals(18, header.length);
        header[0] = "att-source-revision-transaction-v2";
        lines.set(0, String.join("\t", java.util.Arrays.copyOf(header, 13)));
        Files.write(journal, lines, StandardCharsets.UTF_8);

        AtomicReference<SourceFileTransaction.AuditRecord> recovered = new AtomicReference<>();
        assertEquals(1, transaction.recover(Map.of(PACKAGE + ":" + SCOPE, root), recovered::set));
        assertTrue(recovered.get().beforeSnapshotId.matches("R[A-F0-9]{32}"));
        assertTrue(recovered.get().afterSnapshotId.matches("R[A-F0-9]{32}"));
        assertNull(recovered.get().validationRevision);
        assertEquals("NOT_APPLICABLE", recovered.get().activationStatus);
        assertEquals("UNKNOWN", recovered.get().createdAt);
    }


    private void registerPackage(SourceFileTransaction transaction, Path root) throws Exception {
        transaction.registerRoot(PACKAGE, SCOPE, root);
    }

    private void registerCentral(SourceFileTransaction transaction, String scope, Path root) throws Exception {
        transaction.registerRoot(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG, scope, root);
    }

    private Path initialTree() throws Exception {
        return initialTree(temp.resolve("package"));
    }

    private Path initialTree(Path directory) throws Exception {
        Path root = Files.createDirectories(directory).toRealPath();
        Files.createDirectories(root.resolve("templates"));
        Files.write(root.resolve("templates/a.yaml"), bytes("old-a"));
        Files.write(root.resolve("templates/b.yaml"), bytes("old-b"));
        return root;
    }

    private Process startProbe(String... args) throws Exception {
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Path javaExecutable = Path.of(System.getProperty("java.home"), "bin", "java");
        List<String> command = new java.util.ArrayList<>();
        command.add(javaExecutable.toString()); command.add("-cp"); command.add(classpath);
        command.add("att.server.SourceRevisionProbe"); command.addAll(List.of(args));
        return new ProcessBuilder(command).redirectErrorStream(true).start();
    }

    private static void awaitFile(Path file, String message) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!Files.exists(file) && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(Files.exists(file), message);
    }

    private static void assertProcessSuccess(Process process, String message) throws Exception {
        assertTrue(process.waitFor(20, TimeUnit.SECONDS), message + ": timed out");
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.exitValue(), message + ": " + output);
    }

    private static Map<String, SourceFileTransaction.Write> writes(String oldA, String oldB, String newA, String newB) throws Exception {
        Map<String, SourceFileTransaction.Write> writes = new LinkedHashMap<>();
        writes.put("templates/a.yaml", new SourceFileTransaction.Write("templates/a.yaml", bytes(newA), digest(bytes(oldA))));
        writes.put("templates/b.yaml", new SourceFileTransaction.Write("templates/b.yaml", bytes(newB), digest(bytes(oldB))));
        return writes;
    }

    private static void assertPair(Path root, String first, String second) throws Exception {
        assertEquals(first, Files.readString(root.resolve("templates/a.yaml"), StandardCharsets.UTF_8));
        assertEquals(second, Files.readString(root.resolve("templates/b.yaml"), StandardCharsets.UTF_8));
    }

    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }
    private static String digest(String value) throws Exception { return digest(bytes(value)); }
    private static String digest(byte[] value) throws Exception {
        return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
    }
}
