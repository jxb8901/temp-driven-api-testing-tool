package att.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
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
    private static final String PACKAGE = SourceRevisionDomains.PACKAGE_SOURCE;
    private static final String SCOPE = "owner";
    @TempDir Path temp;

    @Test void configuredSourceImportsExternalEditsAfterRestart() throws Exception {
        Path root = initialTree();
        Path data = Files.createDirectories(temp.resolve("data"));
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier());
        Path before = transaction.pin(PACKAGE, SCOPE, root);
        assertPair(before, "old-a", "old-b");

        Files.writeString(root.resolve("templates/a.yaml"), "deployment-a", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("templates/b.yaml"), "deployment-b", StandardCharsets.UTF_8);
        SourceFileTransaction restarted = new SourceFileTransaction(data, new SourcePublicationBarrier());
        Path imported = restarted.pin(PACKAGE, SCOPE, root);
        assertPair(imported, "deployment-a", "deployment-b");
        assertPair(root, "deployment-a", "deployment-b");
    }

    @Test void firstRegistrationCreatesOneBaselinePointerWithoutImportingLaterLiveEdits() throws Exception {
        Path root=initialTree();
        Path data=Files.createDirectories(temp.resolve("first-registration-data"));
        SourceFileTransaction transaction=new SourceFileTransaction(data,new SourcePublicationBarrier());

        transaction.registerRoot(PACKAGE,SCOPE,root);
        Path initialActive=transaction.activeRevisionRoot(PACKAGE,SCOPE,root);
        assertTrue(Files.isDirectory(initialActive),"Registration creates the initial legacy baseline before read-only startup inspection.");
        assertTrue(transaction.configuredSourceMatchesActive(PACKAGE,SCOPE,root));

        Files.writeString(root.resolve("templates/a.yaml"),"live edit after registration",StandardCharsets.UTF_8);
        assertEquals(initialActive,transaction.activeRevisionRoot(PACKAGE,SCOPE,root),
                "A live-source read of an already registered root must not move the legacy pointer.");
        assertFalse(transaction.configuredSourceMatchesActive(PACKAGE,SCOPE,root),
                "The live/legacy divergence remains visible for the migration handoff.");
        assertEquals("old-a",Files.readString(initialActive.resolve("templates/a.yaml"),StandardCharsets.UTF_8));
        assertEquals("live edit after registration",Files.readString(root.resolve("templates/a.yaml"),StandardCharsets.UTF_8));
    }

    @Test void managedRecoveryDefersOnlyAbsentStoresWhenThereAreNoTransactions() throws Exception {
        Path root=initialTree();
        Path data=Files.createDirectories(temp.resolve("managed-recovery"));
        var transaction=new SourceFileTransaction(data,new SourcePublicationBarrier());
        Map<String,Path> trusted=Map.of(PACKAGE+":"+SCOPE,root);
        assertEquals(0,transaction.recover(trusted,ignored->{},false,Set.of(SCOPE)));
        assertTrue(transaction.packageStoreAbsent(SCOPE,root));
        Path pending=Files.createDirectory(data.resolve("source-transactions/Tpending"));
        assertEquals(0,transaction.recover(trusted,ignored->{},false,Set.of(SCOPE)));
        assertFalse(Files.exists(pending));
        assertFalse(transaction.packageStoreAbsent(SCOPE,root),"Pending recovery requires the full lock set");
        Path original=transaction.activeRevisionRoot(PACKAGE,SCOPE,root);
        var restarted=new SourceFileTransaction(data,new SourcePublicationBarrier());
        assertEquals(0,restarted.recover(trusted,ignored->{},false,Set.of(SCOPE)));
        assertEquals(original,restarted.activeRevisionRoot(PACKAGE,SCOPE,root));
    }

    @Test void startupRecoveryCanPreservePackagePointerForLiveSourceReads() throws Exception {
        Path root=initialTree();
        Path data=Files.createDirectories(temp.resolve("live-source-recovery-data"));
        SourceFileTransaction initial=new SourceFileTransaction(data,new SourcePublicationBarrier());
        Path active=initial.pin(PACKAGE,SCOPE,root);
        Files.writeString(root.resolve("templates/a.yaml"),"external edit",StandardCharsets.UTF_8);

        SourceFileTransaction restarted=new SourceFileTransaction(data,new SourcePublicationBarrier());
        assertEquals(0,restarted.recover(Map.of(PACKAGE+":"+SCOPE,root),ignored->{},false));

        assertEquals(active,restarted.activeRevisionRoot(PACKAGE,SCOPE,root),
                "Live-source startup recovery must leave the legacy Package pointer unchanged");
        assertFalse(restarted.configuredSourceMatchesActive(PACKAGE,SCOPE,root),
                "The live/legacy divergence remains detectable for migration reconciliation");
        assertEquals("external edit",Files.readString(root.resolve("templates/a.yaml")));
    }

    @Test void centralRevisionCapturesOnlyApprovedConfigSourcesAndPreservesUnrelatedInstallationFiles() throws Exception {
        String domain = SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG;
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
        Path unrelatedTool = Files.writeString(unrelatedNodeModules.resolve("yaml"), "mutable build output");
        Path unrelatedOutput = Files.createDirectories(root.resolve("output"));
        Path outputMarker = Files.writeString(unrelatedOutput.resolve("server.log"), "before");
        Path unrelatedConfig = Files.createDirectories(config.resolve("schemas"));
        Files.writeString(unrelatedConfig.resolve("private.json"), "not an authorable central descriptor");

        Path data = Files.createDirectories(temp.resolve("central-revision-data"));
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier());
        Path firstPin = transaction.pin(domain, "central", root);
        assertTrue(Files.exists(firstPin.resolve("config/config.yaml")));
        assertTrue(Files.exists(firstPin.resolve("config/custom/dependencies/db-discovery.yaml")));
        assertTrue(Files.exists(firstPin.resolve("config/sut-metrics/prometheus.yaml")));
        assertTrue(Files.exists(firstPin.resolve("config/tools/echo.yaml")));
        assertTrue(Files.exists(firstPin.resolve("config/tools/echo.sh")));
        assertFalse(Files.exists(firstPin.resolve("config/not-referenced.yaml")));
        assertFalse(Files.exists(firstPin.resolve("node_modules")));
        assertFalse(Files.exists(firstPin.resolve("output")));
        assertFalse(Files.exists(firstPin.resolve("config/schemas")));

        Files.writeString(unrelatedTool, "changed unrelated build output");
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
        assertEquals("changed unrelated build output", Files.readString(unrelatedTool));
        assertTrue(Files.readString(outputMarker).startsWith("concurrent runtime output "));
        assertEquals("not an authorable central descriptor", Files.readString(unrelatedConfig.resolve("private.json")));
        assertEquals("schemaVersion: att-config/v2.15\nenvironment: SIT\n"
                + "dbhelpers: [config/custom/dependencies/db-discovery.yaml]\n"
                + "sutMetrics: {dataSources: [config/sut-metrics/prometheus.yaml]}\n",
                Files.readString(config.resolve("config.yaml")));
    }

    @Test void customRuntimeConfigPathIsCapturedAtStableWorkerPathForReadOnlyUse() throws Exception {
        String domain = SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG;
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

        Files.writeString(configured, "schemaVersion: att-config/v2.12\nenvironment: UAT\n");
        assertFalse(transaction.configuredSourceMatchesActive(domain, "central-custom", root));
        assertEquals(active, transaction.pin(domain, "central-custom", root),
                "An external Config edit is visible as drift and is not promoted into an approved revision.");
        Path execution = transaction.executionPin(domain, "central-custom", root);
        assertEquals("schemaVersion: att-config/v2.12\nenvironment: SIT\n",
                Files.readString(execution.resolve("config/config.yaml")));
        assertEquals("schemaVersion: att-config/v2.12\nenvironment: UAT\n", Files.readString(configured));
        assertFalse(Files.exists(root.resolve("config/config.yaml")),
                "The stable worker path must map back to the configured filename.");
        assertEquals("unrelated", Files.readString(root.resolve("node_modules/.bin/yaml")));
    }

    @Test void centralExecutionPinDoesNotPromoteExternalMirrorEditsIntoTheActiveRevision() throws Exception {
        String domain = SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG;
        String scope = SourceRevisionDomains.CENTRAL_SCOPE_ID;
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

    @Test void executionSnapshotKeepsBothReadsOnTheAcceptedBytesWhenSameOwnerMutatesPinnedRevision() throws Exception {
        Path root = initialTree();
        Path data = Files.createDirectories(temp.resolve("execution-snapshot-data"));
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier());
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
        Path root = initialTree();
        Path data = Files.createDirectories(temp.resolve("history-retention-data"));
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier());
        Path initial = transaction.pin(PACKAGE, SCOPE, root);
        String initialId = initial.getFileName().toString();
        transaction.executionPin(PACKAGE, SCOPE, root);

        Files.writeString(root.resolve("templates/a.yaml"), "first-a", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("templates/b.yaml"), "first-b", StandardCharsets.UTF_8);
        Path first = transaction.pin(PACKAGE, SCOPE, root);
        String firstId = first.getFileName().toString();
        transaction.executionPin(PACKAGE, SCOPE, root);

        Files.writeString(root.resolve("templates/a.yaml"), "second-a", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("templates/b.yaml"), "second-b", StandardCharsets.UTF_8);
        Path active = transaction.pin(PACKAGE, SCOPE, root);
        String activeId = active.getFileName().toString();
        transaction.executionPin(PACKAGE, SCOPE, root);

        Path store = active.getParent().getParent();
        Path interruptedCopy = Files.createDirectories(store.resolve("executions/.copy-interrupted"));
        Files.writeString(interruptedCopy.resolve("partial"), "partial");
        // The cross-process writer lock fences pruning against concurrent legacy source refresh.
        try (SourceRevisionStore.WriterLock ignored = transaction.lock(PACKAGE, SCOPE, root)) {
            transaction.pruneUnreferencedRevisions(PACKAGE, SCOPE, root, Set.of(firstId));
        }

        assertTrue(Files.isDirectory(transaction.revisionRoot(PACKAGE, SCOPE, root, firstId)));
        assertTrue(Files.isDirectory(transaction.revisionRoot(PACKAGE, SCOPE, root, activeId)));
        assertThrows(java.io.IOException.class, () -> transaction.revisionRoot(PACKAGE, SCOPE, root, initialId));
        assertFalse(Files.exists(store.resolve("executions").resolve(initialId)));
        assertTrue(Files.isDirectory(store.resolve("executions").resolve(firstId)));
        assertTrue(Files.isDirectory(store.resolve("executions").resolve(activeId)));
        assertFalse(Files.exists(interruptedCopy));
    }

    @Test void pinnedRevisionsAreReadOnlyAndDelayedReadersKeepTheirOriginalTree() throws Exception {
        Path root = initialTree();
        Path data = Files.createDirectories(temp.resolve("data"));
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier());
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

        Files.writeString(root.resolve("templates/a.yaml"), "new-a", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("templates/b.yaml"), "new-b", StandardCharsets.UTF_8);
        Path refreshed = transaction.pin(PACKAGE, SCOPE, root);
        assertPair(delayedPin, "old-a", "old-b");
        assertPair(refreshed, "new-a", "new-b");
    }

    @Test void sameOwnerRevisionMutationIsDetectedByTheNextContentVerifiedPin() throws Exception {
        Path root = initialTree();
        Path data = Files.createDirectories(temp.resolve("same-owner-tamper-data"));
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier());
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
        String domain = SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG;
        Path root = Files.createDirectories(temp.resolve("same-owner-central-tamper-home")).toRealPath();
        Path config = Files.createDirectories(root.resolve("config"));
        Files.writeString(config.resolve("config.yaml"), "schemaVersion: att-config/v2.12\nenvironment: SIT\n");
        Path data = Files.createDirectories(temp.resolve("same-owner-central-tamper-data"));
        Path revision = new SourceFileTransaction(data, new SourcePublicationBarrier()).pin(domain, "central", root);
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

    @Test void atomicLiveRefreshKeepsDelayedWorkerPinnedAndProcessReadersCoherent() throws Exception {
        Path root = Files.createDirectories(temp.resolve("atomic-refresh-package")).toRealPath();
        Path templates = Files.createDirectories(root.resolve("templates"));
        Path revisionFile = Files.writeString(templates.resolve("revision.yaml"), "old-a\nold-b\n");
        Path data = Files.createDirectories(temp.resolve("data"));
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier());
        Path delayedWorkerPin = transaction.pin(PACKAGE, SCOPE, root);
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch allowWorkerExit = new CountDownLatch(1);
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        Thread delayedWorker = new Thread(() -> {
            try {
                workerStarted.countDown();
                assertTrue(allowWorkerExit.await(10, TimeUnit.SECONDS));
                assertEquals("old-a\nold-b\n", Files.readString(delayedWorkerPin.resolve("templates/revision.yaml")));
            } catch (Throwable failure) { workerFailure.set(failure); }
        }, "delayed-source-worker-test");
        delayedWorker.start();
        assertTrue(workerStarted.await(2, TimeUnit.SECONDS));

        Path done = temp.resolve("reader.done");
        Path result = temp.resolve("reader.result");
        Process reader = startProbe(data.toString(), root.toString(), done.toString(), result.toString());
        awaitFile(result, "separate source reader did not start");

        AtomicBoolean apiDone = new AtomicBoolean();
        AtomicReference<Throwable> apiFailure = new AtomicReference<>();
        Thread apiReader = new Thread(() -> {
            try {
                while (!apiDone.get()) {
                    try {
                        Path pinned = transaction.pin(PACKAGE, SCOPE, root);
                        String contents = Files.readString(pinned.resolve("templates/revision.yaml"));
                        if (!coherentSnapshot(contents))
                            throw new AssertionError("in-process reader observed a partial live-source revision");
                    } catch (java.io.IOException concurrentRefresh) {
                        if (concurrentRefresh.getMessage() == null
                                || !concurrentRefresh.getMessage().contains("changed while its revision was being imported"))
                            throw concurrentRefresh;
                    }
                }
            } catch (Throwable failure) { apiFailure.set(failure); }
        }, "pinned-source-api-reader-test");
        apiReader.setDaemon(true);
        apiReader.start();

        String latest = "old-a\nold-b\n";
        for (int index = 1; index <= 20; index++) {
            String version = "pair-" + index;
            Path staged = Files.createTempFile(temp, "source-refresh-", ".yaml");
            Files.writeString(staged, version + "\n" + version + "\n", StandardCharsets.UTF_8);
            Files.move(staged, revisionFile, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            Path refreshed = transaction.pin(PACKAGE, SCOPE, root);
            latest = version + "\n" + version + "\n";
            assertEquals(latest, Files.readString(refreshed.resolve("templates/revision.yaml")));
        }
        apiDone.set(true);
        apiReader.join(5000);
        assertFalse(apiReader.isAlive());
        assertNull(apiFailure.get());
        Files.writeString(done, "done", StandardCharsets.UTF_8);
        assertProcessSuccess(reader, "separate source reader did not finish");
        assertEquals("coherent", Files.readString(result, StandardCharsets.UTF_8));

        allowWorkerExit.countDown();
        delayedWorker.join(5000);
        assertFalse(delayedWorker.isAlive());
        assertNull(workerFailure.get());
        assertEquals("old-a\nold-b\n", Files.readString(delayedWorkerPin.resolve("templates/revision.yaml")));
        assertEquals(latest, Files.readString(transaction.pin(PACKAGE, SCOPE, root)
                .resolve("templates/revision.yaml")));
    }

    @Test void refreshedRevisionFilesKeepReaderModesWithoutWritePermissions() throws Exception {
        Path root = initialTree();
        if (!Files.getFileStore(root).supportsFileAttributeView("posix")) return;
        Path existing = root.resolve("templates/a.yaml");
        Set<PosixFilePermission> readable = EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.GROUP_READ);
        Files.setPosixFilePermissions(existing, readable);
        Path created = Files.writeString(root.resolve("templates/new.yaml"), "new");
        Files.setPosixFilePermissions(created,
                EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));

        SourceFileTransaction transaction = new SourceFileTransaction(
                Files.createDirectories(temp.resolve("data")), new SourcePublicationBarrier());
        Path refreshed = transaction.pin(PACKAGE, SCOPE, root);
        assertEquals(EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.GROUP_READ),
                Files.getPosixFilePermissions(refreshed.resolve("templates/a.yaml")));
        assertEquals(EnumSet.of(PosixFilePermission.OWNER_READ),
                Files.getPosixFilePermissions(refreshed.resolve("templates/new.yaml")));
    }

    @Test void ownerChmodMutationIsDetectedBeforeTheRevisionCanBePinnedAgain() throws Exception {
        Path root = initialTree();
        if (!Files.getFileStore(root).supportsFileAttributeView("posix")) return;
        SourceFileTransaction transaction = new SourceFileTransaction(Files.createDirectories(temp.resolve("data")),
                new SourcePublicationBarrier());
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

    @Test void sameSizeConfiguredReplacementWithRestoredMtimeCreatesANewRevision() throws Exception {
        Path root = initialTree();
        SourceFileTransaction transaction = new SourceFileTransaction(Files.createDirectories(temp.resolve("data")),
                new SourcePublicationBarrier());
        Path pinnedBefore = transaction.pin(PACKAGE, SCOPE, root);
        Path configuredFile = root.resolve("templates/a.yaml");
        java.nio.file.attribute.FileTime originalTime = Files.getLastModifiedTime(configuredFile);
        Files.writeString(configuredFile, "new-a", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(configuredFile, originalTime);

        Path pinnedAfter = transaction.pin(PACKAGE, SCOPE, root);
        assertNotEquals(pinnedBefore, pinnedAfter);
        assertEquals("new-a", Files.readString(pinnedAfter.resolve("templates/a.yaml"), StandardCharsets.UTF_8));
    }

    @Test void committedRevisionJournalRetriesAuditReplayAndCleansOnce() throws Exception {
        Path root = initialTree();
        Path data = Files.createDirectories(temp.resolve("committed-recovery-data"));
        String validationRevision = "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc";
        String restoredFromSnapshotId = "R22222222222222222222222222222222";
        RevisionJournalFixture fixture = seedCommittedRevisionJournal(root, data, "v5",
                "request-after-switch", validationRevision, restoredFromSnapshotId);
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier());
        Map<String, Path> trusted = Map.of(PACKAGE + ":" + SCOPE, root);

        assertThrows(java.io.IOException.class, () -> transaction.recover(trusted, record -> {
            throw new java.io.IOException("synthetic audit sink outage");
        }));
        assertTrue(Files.exists(fixture.journal), "An unconfirmed audit must retain the legacy journal for retry.");
        assertPair(root, "new-a", "new-b");

        AtomicReference<SourceFileTransaction.AuditRecord> recovered = new AtomicReference<>();
        assertEquals(1, transaction.recover(trusted, recovered::set));
        assertEquals(0, transaction.recover(trusted, ignored -> fail("completed revision recovery replayed twice")));
        SourceFileTransaction.AuditRecord record = recovered.get();
        assertEquals("COMMITTED", record.outcome);
        assertEquals("alice", record.actor);
        assertEquals(PACKAGE, record.domain);
        assertEquals(SCOPE, record.scopeId);
        assertEquals("SOURCE_CHANGE_SET_PUBLISH", record.action);
        assertEquals(List.of("templates/a.yaml", "templates/b.yaml"), record.resources);
        assertEquals(BEFORE_REVISION, record.beforeRevision);
        assertEquals(AFTER_REVISION, record.afterRevision);
        assertEquals("request-after-switch", record.requestId);
        assertEquals(fixture.beforeSnapshotId, record.beforeSnapshotId);
        assertEquals(fixture.afterSnapshotId, record.afterSnapshotId);
        assertEquals(validationRevision, record.validationRevision);
        assertEquals(restoredFromSnapshotId, record.restoredFromSnapshotId);
        assertEquals("NOT_APPLICABLE", record.activationStatus);
        assertDoesNotThrow(() -> java.time.Instant.parse(record.createdAt));
        assertTrue(Files.isDirectory(transaction.revisionRoot(PACKAGE, SCOPE, root, record.afterSnapshotId)));
        assertPair(root, "new-a", "new-b");
        assertFalse(Files.exists(fixture.journal));
    }

    @Test void recoversExistingRevisionJournalV2WithoutInventingMissingMetadata() throws Exception {
        Path root = initialTree();
        Path data = Files.createDirectories(temp.resolve("legacy-revision-recovery-data"));
        RevisionJournalFixture fixture = seedCommittedRevisionJournal(root, data, "v2", "request-v2", null, null);
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier());
        AtomicReference<SourceFileTransaction.AuditRecord> recovered = new AtomicReference<>();

        assertEquals(1, transaction.recover(Map.of(PACKAGE + ":" + SCOPE, root), recovered::set));
        assertTrue(recovered.get().beforeSnapshotId.matches("R[A-F0-9]{32}"));
        assertEquals(fixture.beforeSnapshotId, recovered.get().beforeSnapshotId);
        assertEquals(fixture.afterSnapshotId, recovered.get().afterSnapshotId);
        assertNull(recovered.get().validationRevision);
        assertEquals("NOT_APPLICABLE", recovered.get().activationStatus);
        assertEquals("UNKNOWN", recovered.get().createdAt);
        assertPair(root, "new-a", "new-b");
    }

    private static final class RevisionJournalFixture {
        final String beforeSnapshotId, afterSnapshotId;
        final Path journal;
        RevisionJournalFixture(String beforeSnapshotId, String afterSnapshotId, Path journal) {
            this.beforeSnapshotId = beforeSnapshotId;
            this.afterSnapshotId = afterSnapshotId;
            this.journal = journal;
        }
    }

    private RevisionJournalFixture seedCommittedRevisionJournal(Path root, Path data, String version, String requestId,
                                                                  String validationRevision, String restoredFromSnapshotId)
            throws Exception {
        SourceRevisionStore store = new SourceRevisionStore();
        store.register(PACKAGE, SCOPE, root);
        SourceRevisionStore.Revision before = store.pin(PACKAGE, SCOPE, root);
        store.switchTo(PACKAGE, SCOPE, root, before.id, BEFORE_REVISION, null);
        before = store.readActive(PACKAGE, SCOPE, root);

        String transactionId = "T11111111111111111111111111111111";
        String afterId = "R11111111111111111111111111111111";
        Path afterRoot = before.root.getParent().resolve(afterId);
        copyRevisionTree(before.root, afterRoot);
        writeReadonlyFixtureFile(afterRoot.resolve("templates/a.yaml"), "new-a");
        writeReadonlyFixtureFile(afterRoot.resolve("templates/b.yaml"), "new-b");
        String afterTreeDigest = SourceRevisionStore.treeDigest(PACKAGE, afterRoot);
        store.switchTo(PACKAGE, SCOPE, root, afterId, AFTER_REVISION, transactionId);

        Path transaction = Files.createDirectories(data.resolve("source-transactions").resolve(transactionId));
        String revisionVersion = "v2".equals(version)
                ? "att-source-revision-transaction-v2" : "att-source-revision-transaction-v5";
        String[] fields = {
            revisionVersion, encodeJournal(transactionId), encodeJournal(PACKAGE), encodeJournal(SCOPE),
            encodeJournal(root.toRealPath().toString()), encodeJournal("alice"),
            encodeJournal("SOURCE_CHANGE_SET_PUBLISH"), encodeJournal(BEFORE_REVISION), encodeJournal(AFTER_REVISION),
            encodeJournal(before.id), encodeJournal(afterId), afterTreeDigest,
            requestId == null ? "-" : encodeJournal(requestId),
            validationRevision == null ? "-" : encodeJournal(validationRevision),
            encodeJournal("NOT_APPLICABLE"), encodeJournal("2026-12-12T08:00:00Z"),
            restoredFromSnapshotId == null ? "-" : encodeJournal(restoredFromSnapshotId), encodeJournal("COMMITTED")
        };
        int fieldCount = "v2".equals(version) ? 13 : fields.length;
        String journalContents = String.join("\t", java.util.Arrays.copyOf(fields, fieldCount)) + "\n"
                + "R\t" + encodeJournal("templates/a.yaml") + "\n"
                + "R\t" + encodeJournal("templates/b.yaml") + "\n";
        Path journal = transaction.resolve("journal");
        Files.writeString(journal, journalContents, StandardCharsets.UTF_8);
        Files.writeString(transaction.resolve("COMMITTED"), transactionId + "\n" + AFTER_REVISION + "\n",
                StandardCharsets.UTF_8);
        return new RevisionJournalFixture(before.id, afterId, journal);
    }

    private static String encodeJournal(String value) {
        return java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static void copyRevisionTree(Path source, Path destination) throws Exception {
        Files.createDirectories(destination);
        try (java.util.stream.Stream<Path> entries = Files.walk(source)) {
            java.util.Iterator<Path> iterator = entries.iterator();
            while (iterator.hasNext()) {
                Path entry = iterator.next();
                Path target = destination.resolve(source.relativize(entry));
                if (Files.isDirectory(entry)) Files.createDirectories(target);
                else Files.copy(entry, target, java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
            }
        }
        if (Files.getFileStore(source).supportsFileAttributeView("posix")) {
            try (java.util.stream.Stream<Path> entries = Files.walk(source)) {
                java.util.Iterator<Path> iterator = entries.iterator();
                while (iterator.hasNext()) {
                    Path entry = iterator.next();
                    if (Files.isDirectory(entry)) {
                        Path target = destination.resolve(source.relativize(entry));
                        Files.setPosixFilePermissions(target, Files.getPosixFilePermissions(entry));
                    }
                }
            }
        }
    }

    private static void writeReadonlyFixtureFile(Path file, String contents) throws Exception {
        if (Files.getFileStore(file).supportsFileAttributeView("posix")) {
            Set<PosixFilePermission> original = Files.getPosixFilePermissions(file);
            EnumSet<PosixFilePermission> writable = EnumSet.copyOf(original);
            writable.add(PosixFilePermission.OWNER_WRITE);
            Files.setPosixFilePermissions(file, writable);
            try { Files.writeString(file, contents, StandardCharsets.UTF_8); }
            finally { Files.setPosixFilePermissions(file, original); }
            return;
        }
        if (!file.toFile().setWritable(true, true)) throw new java.io.IOException("Fixture revision file could not be made writable");
        try { Files.writeString(file, contents, StandardCharsets.UTF_8); }
        finally { file.toFile().setWritable(false, false); }
    }

    private static boolean coherentSnapshot(String contents) {
        String[] lines = contents.strip().split("\\R", -1);
        if (lines.length != 2) return false;
        return "old-a".equals(lines[0]) && "old-b".equals(lines[1])
                || lines[0].matches("pair-[0-9]+") && lines[0].equals(lines[1]);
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

    private static void assertPair(Path root, String first, String second) throws Exception {
        assertEquals(first, Files.readString(root.resolve("templates/a.yaml"), StandardCharsets.UTF_8));
        assertEquals(second, Files.readString(root.resolve("templates/b.yaml"), StandardCharsets.UTF_8));
    }

    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }
}
