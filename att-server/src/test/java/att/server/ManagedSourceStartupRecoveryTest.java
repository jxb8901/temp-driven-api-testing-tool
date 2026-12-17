package att.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Startup reconstruction and the queue fence over real H2 and the managed-source store. */
@Timeout(value = 90, unit = TimeUnit.SECONDS)
class ManagedSourceStartupRecoveryTest {
    @BeforeEach
    void reportTestStart(TestInfo testInfo) {
        System.out.println("[ci-test] " + getClass().getSimpleName() + " START " + testInfo.getDisplayName());
        System.out.flush();
    }

    @AfterEach
    void reportTestEnd(TestInfo testInfo) {
        System.out.println("[ci-test] " + getClass().getSimpleName() + " END " + testInfo.getDisplayName());
        System.out.flush();
    }

    private static void reportPhase(String phase) {
        System.out.println("[ci-test] ManagedSourceStartupRecoveryTest PHASE " + phase);
        System.out.flush();
    }

    private static final Instant NOW = Instant.parse("2026-12-11T23:00:00Z");
    private static final Instant EXPIRY = Instant.parse("2026-12-12T00:00:00Z");
    private static final String JOB_ID = "J0123456789ABCDEF";
    private static final List<String> PACKAGE_PATHS = List.of("templates/use.yaml", "tools/runner.sh");
    private static final List<String> CONFIG_PATHS = List.of("config.yaml");

    @TempDir Path temp;

    @Test void successfulRunReleasesOnlyAfterVerifiedExitAndDurableFinalization() throws Exception {
        assumeLinuxProcessInspection();
        Fixture fixture = fixture(temp.resolve("release"));
        var definition = runDefinition();
        var approval = approval(fixture, definition);
        ServerConfig config = config("release");
        Path root = config.dataDir.resolve("managed-sources");
        var sources = new ManagedSourcePromotionStore(root);
        var candidate = promote(fixture, sources, approval);
        Path tree = root.resolve("managed").resolve(candidate.handle());
        try (JobStore jobs = new JobStore(config)) {
            Job job = job(config, definition);
            String summary = "{\"environment\":\"SIT\"}";
            var port = new ManagedSourceOwnershipPort(sources, candidate, approval,
                    fixture.context, jobs, job, summary, Clock.fixed(NOW, ZoneOffset.UTC));
            JobSourceOwnershipHandoffCoordinator.recordOwnership(port, jobs, binding(candidate), job, summary, Set.of());
            assertTrue(JobSourceDispatchFence.ownershipRecorded(jobs, sources, JOB_ID));
            // The parent and descendant have independent completion signals.
            Path signal = temp.resolve("finish-parent");
            Path done = temp.resolve("finish-descendant");
            Path descendantReady = temp.resolve("descendant-ready");
            Process child = new ProcessBuilder("/bin/sh", "-c",
                    "(echo ready > \"$3\"; i=0; while [ ! -f \"$2\" ] && [ $i -lt 400 ]; do i=$((i+1)); sleep 0.05; done) >/dev/null 2>&1 & child=$!; "
                    + "i=0; while [ ! -f \"$3\" ] && [ $i -lt 400 ]; do i=$((i+1)); sleep 0.05; done; echo $child; "
                    + "i=0; while [ ! -f \"$1\" ] && [ $i -lt 400 ]; do i=$((i+1)); sleep 0.05; done",
                    "fixture", signal.toString(), done.toString(), descendantReady.toString()).start();
            try {
                long descendant = Long.parseLong(child.inputReader().readLine());
                job.workerPid = child.pid();
                job.workerStartTime = child.info().startInstant().orElseThrow();
                job.processFence = new WorkerProcessFence(child);
                assertTrue(job.processFence.identities().stream().anyMatch(p -> p.pid() == descendant));
                jobs.rememberWorkerProcesses(job.id, job.processFence.identities());
                job.resultReceived = true;
                job.resultJson = "{\"status\":\"PASS\"}";
                job.status = "PASS";
                job.exitCode = 0;
                job.finishedAt = Instant.now();
                jobs.update(job);
                assertFalse(sources.releaseSuccessfulRun(jobs, job));
                Files.createFile(signal);
                assertTrue(child.waitFor(10, java.util.concurrent.TimeUnit.SECONDS));
                assertEquals(0, child.exitValue());
                assertTrue(ProcessHandle.of(descendant).orElseThrow().isAlive());
                assertFalse(sources.releaseSuccessfulRun(jobs, job));
                Files.createFile(done);
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while (!job.processFence.stopped() && System.nanoTime() < deadline) Thread.sleep(20);
                assertTrue(job.processFence.stopped());
                assertFalse(sources.releaseSuccessfulRun(jobs, job));
                assertTrue(Files.isDirectory(tree));
                jobs.artifactRecoveryNeeded(job.id, false);
                assertTrue(job.processFence.confirmedExit(job.workerPid, job.workerStartTime),
                        "Process identity and descendant quiescence must be verifiable");
                assertFalse(jobs.workerMayBeAlive(job.id));
                assertTrue(sources.releaseSuccessfulRun(jobs, job));
                assertFalse(Files.exists(tree));
                assertTrue(sources.releaseSuccessfulRun(jobs, job));
            } finally {
                Files.writeString(done, "");
                if (child.isAlive()) child.destroyForcibly().waitFor();
            }
        }
        try (JobStore reopened = new JobStore(config)) {
            var restarted = new ManagedSourcePromotionStore(root);
            assertTrue(restarted.reconcileStartup(new ManagedSourceStartupOwnership(reopened)).isEmpty());
            assertEquals(JobSourceSnapshotOwnership.LookupState.RELEASED, reopened.sourceOwnership(JOB_ID).state());
            assertFalse(JobSourceDispatchFence.mayStartWorker(reopened, restarted, JOB_ID));
            assertEquals("PASS", reopened.get(JOB_ID).get("status"));
            assertTrue(Files.exists(temp.resolve("release/package/templates/use.yaml")));
        }
    }

    @Test void failedRunCanReleaseAfterVerifiedNonzeroExit() throws Exception {
        assumeLinuxProcessInspection();
        Fixture fixture = fixture(temp.resolve("failed-release"));
        var definition = runDefinition();
        var approval = approval(fixture, definition);
        ServerConfig config = config("failed-release");
        Path root = config.dataDir.resolve("managed-sources");
        var sources = new ManagedSourcePromotionStore(root);
        var candidate = promote(fixture, sources, approval);
        try (JobStore jobs = new JobStore(config)) {
            Job job = job(config, definition);
            String summary = "{\"environment\":\"SIT\"}";
            var port = new ManagedSourceOwnershipPort(sources, candidate, approval,
                    fixture.context, jobs, job, summary, Clock.fixed(NOW, ZoneOffset.UTC));
            JobSourceOwnershipHandoffCoordinator.recordOwnership(port, jobs, binding(candidate), job, summary, Set.of());

            Process worker = new ProcessBuilder("/bin/sh", "-c", "read value; exit 7").start();
            job.workerPid = worker.pid();
            job.workerStartTime = worker.info().startInstant().orElseThrow();
            job.processFence = new WorkerProcessFence(worker);
            jobs.rememberWorkerProcesses(job.id, job.processFence.identities());
            assertTrue(job.processFence.identities().stream().anyMatch(p -> p.pid() == worker.pid()));
            job.resultReceived = true;
            job.resultJson = "{\"status\":\"FAIL\"}";
            job.status = "FAIL";
            job.exitCode = 7;
            job.finishedAt = Instant.now();
            jobs.update(job);
            jobs.artifactRecoveryNeeded(job.id, false);
            assertFalse(sources.releaseTerminalRun(jobs, job));

            worker.getOutputStream().close();
            assertTrue(worker.waitFor(10, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(7, worker.exitValue());
            assertTrue(job.processFence.awaitStopped(5_000));
            assertTrue(job.processFence.confirmedStopped(job.workerPid, job.workerStartTime),
                    "processFence stopped="+job.processFence.stopped()+", identities="+job.processFence.identities()
                            +", pid="+job.workerPid+", start="+job.workerStartTime);
            assertFalse(jobs.workerMayBeAlive(job.id));
            assertTrue(sources.releaseTerminalRun(jobs, job), "finalization="+jobs.sourceResultFinalization(job.id)
                    +", ownership="+jobs.sourceOwnership(job.id).state()+", workerAlive="+jobs.workerMayBeAlive(job.id)
                    +", status="+job.status+", exit="+job.exitCode+", result="+job.resultReceived
                    +", fence="+job.processFence.confirmedStopped(job.workerPid,job.workerStartTime));
            JobStore.TerminalReleaseReceipt receipt = jobs.terminalRunReleaseReceipt(job.id);
            assertNotNull(receipt);
            assertEquals("FAIL", receipt.status());
            assertEquals(7, receipt.exitCode());
            assertEquals(JobStore.TerminalReleaseReason.WORKER_RESULT, receipt.reason());
            assertFalse(Files.exists(root.resolve("managed").resolve(candidate.handle()),
                    java.nio.file.LinkOption.NOFOLLOW_LINKS));
        }
        try (JobStore reopened = new JobStore(config)) {
            assertEquals(JobSourceSnapshotOwnership.LookupState.RELEASED, reopened.sourceOwnership(JOB_ID).state());
            assertEquals("FAIL", reopened.terminalRunReleaseReceipt(JOB_ID).status());
        }
    }

    @Test void queuedCancellationReleasesOnlyWithProofThatNoWorkerWasStarted() throws Exception {
        Fixture fixture = fixture(temp.resolve("queued-cancel"));
        var definition = runDefinition();
        var approval = approval(fixture, definition);
        ServerConfig config = config("queued-cancel");
        Path root = config.dataDir.resolve("managed-sources");
        var sources = new ManagedSourcePromotionStore(root);
        var candidate = promote(fixture, sources, approval);
        try (JobStore jobs = new JobStore(config)) {
            Job job = job(config, definition);
            String summary = "{\"environment\":\"SIT\"}";
            var port = new ManagedSourceOwnershipPort(sources, candidate, approval,
                    fixture.context, jobs, job, summary, Clock.fixed(NOW, ZoneOffset.UTC));
            JobSourceOwnershipHandoffCoordinator.recordOwnership(port, jobs, binding(candidate), job, summary, Set.of());

            job.status = "CANCELLED";
            job.exitCode = 143;
            job.finishedAt = Instant.now();
            jobs.update(job);
            jobs.artifactRecoveryNeeded(job.id, false);
            job.workerSpawnStartedNanos = 1;
            assertFalse(sources.releaseTerminalRun(jobs, job),
                    "An attempted launch without process identity is ambiguous and must retain its source");

            job.workerSpawnStartedNanos = 0;
            boolean released=sources.releaseTerminalRun(jobs, job);
            JobStore.TerminalReleaseReceipt releaseReceipt=jobs.terminalRunReleaseReceipt(job.id);
            assertTrue(released, "A queued cancellation with no launch attempt has a safe cleanup boundary; ownership="
                    +jobs.sourceOwnership(job.id).state()
                    +", receipt="+(releaseReceipt==null?"null":releaseReceipt.status()+"/"+releaseReceipt.reason())
                    +", finalized="+jobs.sourceResultFinalization(job.id)+", workerAlive="+jobs.workerMayBeAlive(job.id));
            JobStore.TerminalReleaseReceipt receipt = releaseReceipt;
            assertNotNull(receipt);
            assertEquals("CANCELLED", receipt.status());
            assertEquals(JobStore.TerminalReleaseReason.NEVER_DISPATCHED, receipt.reason());
            assertFalse(Files.exists(root.resolve("managed").resolve(candidate.handle()),
                    java.nio.file.LinkOption.NOFOLLOW_LINKS));
        }
        try (JobStore reopened = new JobStore(config)) {
            JobStore.TerminalReleaseReceipt receipt = reopened.terminalRunReleaseReceipt(JOB_ID);
            assertNotNull(receipt);
            assertEquals("CANCELLED", receipt.status());
        }
    }

    @Test void quarantinedNeverOwnedCandidateIsRetriedOnlyAfterH2ConfirmsAbsence() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                Files.getFileStore(temp).supportsFileAttributeView("posix"),
                "Managed-source cleanup requires private POSIX permission checks");
        Fixture fixture = fixture(temp.resolve("unowned-recovery"));
        Files.setPosixFilePermissions(fixture.context.packageRoot().resolve("templates/use.yaml"),
                Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.GROUP_READ, PosixFilePermission.OTHERS_READ));
        Files.setPosixFilePermissions(fixture.context.packageRoot().resolve("tools/runner.sh"),
                Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.OWNER_EXECUTE, PosixFilePermission.GROUP_READ,
                        PosixFilePermission.GROUP_EXECUTE, PosixFilePermission.OTHERS_READ,
                        PosixFilePermission.OTHERS_EXECUTE));
        var definition = runDefinition();
        var approval = approval(fixture, definition);
        ServerConfig config = config("unowned-recovery");
        Path root = config.dataDir.resolve("managed-sources");
        var sources = new ManagedSourcePromotionStore(root);
        var candidate = promote(fixture, sources, approval);
        Path tree = root.resolve("managed").resolve(candidate.handle());
        Path manifest = root.resolve("metadata").resolve(candidate.handle() + ".json");
        assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.GROUP_READ, PosixFilePermission.OTHERS_READ),
                Files.getPosixFilePermissions(tree.resolve("package/templates/use.yaml")));
        assertTrue(Files.isExecutable(tree.resolve("package/tools/runner.sh")),
                "promoted package execute mode must be preserved");
        sources.quarantine(candidate);

        var unknown = sources.reconcileRetainedCleanup(ignored ->
                new ManagedSourcePromotionStore.DurableOwnershipLookup(
                        ManagedSourcePromotionStore.DurableOwnershipState.UNKNOWN, null), Set.of());
        assertEquals(1, unknown.size());
        assertTrue(Files.exists(tree), "unknown H2 evidence must keep a quarantined tree");
        assertTrue(Files.exists(manifest), "unknown H2 evidence must keep its recovery record");

        try (JobStore jobs = new JobStore(config)) {
            var actual = new ManagedSourceStartupOwnership(jobs).lookup(sources.inspect(candidate.handle()));
            assertEquals(ManagedSourcePromotionStore.DurableOwnershipState.ABSENT_CONFIRMED, actual.state());
            var retried = sources.reconcileRetainedCleanup(new ManagedSourceStartupOwnership(jobs), Set.of());
            assertEquals(1, retried.size());
            assertEquals(ManagedSourcePromotionStore.State.QUARANTINED, retried.get(0).state());
            String retryDiagnostic = retried.get(0).diagnostic();
            assertFalse(Files.exists(tree), "only exact H2 absence proof permits candidate removal; diagnostic: "
                    + retryDiagnostic);
            assertFalse(Files.exists(manifest), "the recovery record is removed after the tree; diagnostic: "
                    + retryDiagnostic);
        }
    }

    @Test void aggregateManagedSourceCapacityRejectsBeforeCopyAndSerializesReservations() throws Exception {
        assumeLinuxProcessInspection();
        Path root = temp.resolve("capacity");
        var limited = new ManagedSourcePromotionStore(root, ignored -> { },
                2L * 1024L * 1024L, 10L);
        Path staged = Files.createTempDirectory(limited.stagingParent(), ".att-live-source-");
        Path existing = Files.createFile(staged.resolve("existing.bin"));
        Files.write(existing, new byte[1536 * 1024]);
        Files.setPosixFilePermissions(staged, Set.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE));
        Files.setPosixFilePermissions(existing, Set.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE));
        var capacity = org.junit.jupiter.api.Assertions.assertThrows(
                ManagedSourcePromotionStore.ManagedSourceCapacityException.class,
                () -> limited.reserveCapture(0, 0));
        assertEquals("ATT-SOURCE-STORE-CAPACITY", capacity.code);
        assertTrue(capacity.getMessage().contains("no Job was admitted"));
        assertTrue(Files.exists(existing), "capacity rejection must preserve existing source files");
        try (var entries = Files.list(limited.stagingParent())) {
            assertEquals(1, entries.count(),
                    "capacity rejection must happen before starting another copy");
        }

        var storeA = new ManagedSourcePromotionStore(temp.resolve("reservation-lock"));
        var storeB = new ManagedSourcePromotionStore(temp.resolve("reservation-lock"));
        var entered = new java.util.concurrent.CountDownLatch(1);
        var second = new java.util.concurrent.FutureTask<Boolean>(() -> {
            entered.countDown();
            try (var reservation = storeB.reserveCapture(0, 0)) { return true; }
        });
        Thread waiter = new Thread(second, "managed-source-capacity-test");
        waiter.start();
        try (var first = storeA.reserveCapture(0, 0)) {
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
            assertFalse(second.isDone(), "a second capture must wait for the aggregate capacity reservation");
        }
        assertTrue(second.get(5, java.util.concurrent.TimeUnit.SECONDS));
    }

    @Test void interruptedReleaseRetriesAfterPartialTreeAndManifestDeletionFailure() throws Exception {
        assumeLinuxProcessInspection();
        runDirectTestProbe("cleanup-retry");
    }

    private void runDirectTestProbe(String scenario) throws Exception {
        Path logFile = temp.resolve(scenario + ".probe.log");
        Path javaBinary = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("win")
                        ? "java.exe" : "java");
        Process probe = new ProcessBuilder(javaBinary.toString(), "-cp", restartProbeClassPath(),
                ManagedSourceStartupRecoveryDirectTestProbe.class.getName(), temp.toString(), scenario)
                .redirectErrorStream(true)
                .redirectOutput(logFile.toFile())
                .start();
        try {
            boolean exited = probe.waitFor(60, TimeUnit.SECONDS);
            if (!exited) {
                probe.destroyForcibly();
                probe.waitFor(5, TimeUnit.SECONDS);
            }
            String output = Files.exists(logFile) ? Files.readString(logFile) : "";
            if (!output.isBlank()) {
                System.out.println("[ci-child-output] " + scenario + "\n" + output);
                System.out.flush();
            }
            assertTrue(exited, scenario + " test process did not exit within 60 seconds");
            assertEquals(0, probe.exitValue(), scenario + " test process failed");
        } finally {
            if (probe.isAlive()) probe.destroyForcibly();
        }
    }

    void interruptedReleaseRetriesAfterPartialTreeAndManifestDeletionFailureBody() throws Exception {
        assumeLinuxProcessInspection();
        reportPhase("cleanup-retry-body-start");
        Fixture fixture = fixture(temp.resolve("release-retry"));
        var definition = runDefinition();
        var approval = approval(fixture, definition);
        ServerConfig config = config("release-retry");
        Path root = config.dataDir.resolve("managed-sources");
        Path metadata = root.resolve("metadata");
        var candidateStore = new ManagedSourcePromotionStore(root);
        var candidate = promote(fixture, candidateStore, approval);
        reportPhase("candidate-promoted");
        Path tree = root.resolve("managed").resolve(candidate.handle());
        Path manifestFile = metadata.resolve(candidate.handle() + ".json");
        java.util.Set<PosixFilePermission> originalPermissions;
        try (JobStore jobs = new JobStore(config)) {
            Job job = job(config, definition);
            String summary = "{\"environment\":\"SIT\"}";
            var port = new ManagedSourceOwnershipPort(candidateStore, candidate, approval,
                    fixture.context, jobs, job, summary, Clock.fixed(NOW, ZoneOffset.UTC));
            JobSourceOwnershipHandoffCoordinator.recordOwnership(
                    port, jobs, binding(candidate), job, summary, Set.of());

            Process worker = new ProcessBuilder("/bin/cat").start();
            job.workerPid = worker.pid();
            job.workerStartTime = worker.info().startInstant().orElseThrow();
            job.processFence = new WorkerProcessFence(worker);
            jobs.rememberWorkerProcesses(job.id, job.processFence.identities());
            assertTrue(job.processFence.identities().stream().anyMatch(p -> p.pid() == worker.pid()));
            worker.getOutputStream().close();
            assertTrue(worker.waitFor(10, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(0, worker.exitValue());
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (!job.processFence.stopped() && System.nanoTime() < deadline) {
                job.processFence.observe();
                Thread.sleep(10);
            }
            assertTrue(job.processFence.confirmedExit(job.workerPid, job.workerStartTime),
                    "processFence stopped="+job.processFence.stopped()+", identities="+job.processFence.identities()
                            +", pid="+job.workerPid+", start="+job.workerStartTime+", exit="+worker.exitValue());
            job.resultReceived = true;
            job.resultJson = "{\"status\":\"PASS\"}";
            job.status = "PASS";
            job.exitCode = worker.exitValue();
            job.finishedAt = Instant.now();
            jobs.update(job);
            jobs.artifactRecoveryNeeded(job.id, false);
            assertFalse(jobs.workerMayBeAlive(job.id));

            // Simulate a crash after the durable H2 release receipt commits.
            String persistedSummary = jobs.sourceOwnershipRow(job.id).requestSummary();
            assertTrue(jobs.releaseSuccessfulRunSource(job, persistedSummary));
            assertEquals(JobSourceSnapshotOwnership.LookupState.RELEASED, jobs.sourceOwnership(job.id).state());
            assertFalse(JobSourceDispatchFence.mayStartWorker(jobs, candidateStore, job.id));
            assertFalse(jobs.managedSourceCleanupComplete(JOB_ID));
            assertTrue(jobs.storageCandidates().stream().noneMatch(row -> JOB_ID.equals(row.get("jobId"))),
                    "automatic quota eviction must not claim a Job with outstanding managed files");
            assertFalse(jobs.markDeleting(JOB_ID, Instant.parse("9999-12-31T23:59:59Z")),
                    "retention claims must wait for physical managed-source cleanup");
            reportPhase("before-release-receipt-assertions");
            assertFalse(jobs.markManualDeleting(JOB_ID, "cleanup-retry-test"),
                    "manual deletion must keep the durable cleanup receipt available");
            assertThrows(IllegalStateException.class, () -> jobs.deleteJob(JOB_ID));
            assertThrows(IllegalStateException.class,
                    () -> jobs.deleteJobWithAudit(JOB_ID, "cleanup-retry-test", "JOB_DELETE", "DELETED"));

            // Recreate the last durable cleanup phase and a partially removed source tree.
            assertTrue(Files.deleteIfExists(tree.resolve("package/templates/use.yaml")));
            var manifest = (com.fasterxml.jackson.databind.node.ObjectNode)
                    ServerRuntime.JSON.readTree(Files.readAllBytes(manifestFile));
            manifest.put("state", "RELEASING");
            Files.write(manifestFile, ServerRuntime.JSON.writeValueAsBytes(manifest));
            ManagedSourcePromotionStore.forceDirectoryStrict(metadata);

            var unknown = candidateStore.reconcileStartup(ignored ->
                    new ManagedSourcePromotionStore.DurableOwnershipLookup(
                            ManagedSourcePromotionStore.DurableOwnershipState.UNKNOWN, null));
            assertEquals(ManagedSourcePromotionStore.State.RELEASING, unknown.get(0).state());
            assertTrue(Files.exists(tree), "unknown H2 evidence must retain the partial source tree");
            var conflict = candidateStore.reconcileStartup(ignored ->
                    new ManagedSourcePromotionStore.DurableOwnershipLookup(
                            ManagedSourcePromotionStore.DurableOwnershipState.CONFLICT, null));
            assertEquals(ManagedSourcePromotionStore.State.QUARANTINED, conflict.get(0).state());
            assertTrue(Files.exists(tree), "conflicting H2 evidence must retain the source tree");
            manifest = (com.fasterxml.jackson.databind.node.ObjectNode)
                    ServerRuntime.JSON.readTree(Files.readAllBytes(manifestFile));
            manifest.put("state", "RELEASING");
            Files.write(manifestFile, ServerRuntime.JSON.writeValueAsBytes(manifest));
            ManagedSourcePromotionStore.forceDirectoryStrict(metadata);
            originalPermissions = Files.getPosixFilePermissions(metadata);
            reportPhase("prepared-partial-tree-and-release-receipt");
        }

        JobStoreRestartTestSupport.shutdown(config);
        reportPhase("before-first-store-reopen");
        try (JobStore reopened = new JobStore(config)) {
            var restarted = new ManagedSourcePromotionStore(root, ignored ->
                    Files.setPosixFilePermissions(metadata, Set.of(PosixFilePermission.OWNER_READ,
                            PosixFilePermission.OWNER_EXECUTE)));
            reportPhase("before-first-reconcile");
            var reconciled = restarted.reconcileStartup(new ManagedSourceStartupOwnership(reopened));
            reportPhase("after-first-reconcile");
            assertEquals(1, reconciled.size());
            assertEquals(ManagedSourcePromotionStore.State.RELEASING, reconciled.get(0).state());
            assertFalse(Files.exists(tree), "startup must resume deletion from a partial tree");
            assertTrue(Files.exists(manifestFile), "failed manifest deletion must leave a retry receipt");
            assertEquals(JobSourceSnapshotOwnership.LookupState.RELEASED,
                    reopened.sourceOwnership(JOB_ID).state());
            assertFalse(JobSourceDispatchFence.mayStartWorker(reopened, restarted, JOB_ID));
        } finally {
            Files.setPosixFilePermissions(metadata, originalPermissions);
        }
        JobStoreRestartTestSupport.shutdown(config);
        reportPhase("before-second-store-reopen");
        try (JobStore reopened = new JobStore(config)) {
            var restarted = new ManagedSourcePromotionStore(root);
            reportPhase("before-second-reconcile");
            var reconciled = restarted.reconcileStartup(new ManagedSourceStartupOwnership(reopened));
            reportPhase("after-second-reconcile");
            assertEquals(1, reconciled.size());
            assertEquals(ManagedSourcePromotionStore.State.RELEASED, reconciled.get(0).state());
            assertFalse(Files.exists(tree));
            assertFalse(Files.exists(manifestFile));
            assertEquals(JobSourceSnapshotOwnership.LookupState.RELEASED,
                    reopened.sourceOwnership(JOB_ID).state());
            assertFalse(JobSourceDispatchFence.mayStartWorker(reopened, restarted, JOB_ID));
        }
        JobStoreRestartTestSupport.shutdown(config);
        reportPhase("before-history-store-reopen");
        try (JobStore reopenedAgain = new JobStore(config)) {
            var restartedAgain = new ManagedSourcePromotionStore(root);
            reportPhase("before-history-reconcile");
            assertTrue(restartedAgain.reconcileStartup(new ManagedSourceStartupOwnership(reopenedAgain)).isEmpty());
            reportPhase("after-history-reconcile");
            assertEquals("PASS", reopenedAgain.get(JOB_ID).get("status"));
            assertTrue(Files.exists(temp.resolve("release-retry/package/templates/use.yaml")));
            assertTrue(reopenedAgain.managedSourceCleanupComplete(JOB_ID),
                    "history becomes eligible only after tree and manifest are absent");
            assertTrue(reopenedAgain.storageCandidates().stream().anyMatch(row -> JOB_ID.equals(row.get("jobId"))),
                    "ordinary quota history deletion resumes after cleanup");
            assertTrue(reopenedAgain.markManualDeleting(JOB_ID, "cleanup-retry-test"));
            reopenedAgain.deleteJobWithAudit(JOB_ID, "cleanup-retry-test", "JOB_DELETE", "DELETED");
            assertFalse(reopenedAgain.jobRowExists(JOB_ID));
            reportPhase("history-check-complete");
        }
    }

    private static void assumeLinuxProcessInspection() {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("linux"),
                "Managed Worker process-fence checks require the supported Linux process-inspection boundary");
    }

    @Test void lostAcknowledgementIsOwnedAtStartupAndStaysOffDispatchUntilThen() throws Exception {
        Fixture fixture = fixture(temp.resolve("recover"));
        var definition = runDefinition();
        var approval = approval(fixture, definition);
        ManagedSourcePromotionStore store = new ManagedSourcePromotionStore(temp.resolve("recover-store"));
        var candidate = promote(fixture, store, approval);
        JobSourceSnapshotOwnership.Binding binding = binding(candidate);
        ServerConfig config = config("recover");
        try (JobStore jobs = new JobStore(config)) {
            Job job = job(config, definition);
            String summary = "{\"environment\":\"SIT\"}";
            ManagedSourceOwnershipPort lost = new ManagedSourceOwnershipPort(store, candidate, approval,
                    fixture.context, jobs, job, summary, Clock.fixed(NOW, ZoneOffset.UTC), true);
            JobSourceOwnershipHandoffCoordinator.recordOwnership(lost, jobs, binding, job, summary, Set.of());

            assertEquals(ManagedSourcePromotionStore.State.PENDING_DB, store.inspect(candidate.handle()).state());
            assertEquals("QUEUED", jobs.get(JOB_ID).get("status"));
            assertFalse(JobSourceDispatchFence.mayStartWorker(jobs, store, JOB_ID));

            store.reconcileStartup(new ManagedSourceStartupOwnership(jobs));

            assertEquals(ManagedSourcePromotionStore.State.OWNED, store.inspect(candidate.handle()).state());
            assertEquals("QUEUED", jobs.get(JOB_ID).get("status"));
            assertTrue(JobSourceDispatchFence.ownershipRecorded(jobs, store, JOB_ID));
            assertFalse(JobSourceDispatchFence.mayStartWorker(jobs, store, JOB_ID));
            assertEquals(approval.executionFingerprint(),
                    LiveSourceIdentity.executionFingerprint(ManagedSourcePromotionStore.approvalFrom(
                            store.inspect(candidate.handle()))));
        }
    }

    @Test void periodicCleanupKeepsInFlightAdmissionAndStillReclaimsAbandonedCandidate() throws Exception {
        Fixture fixture = fixture(temp.resolve("inflight"));
        var approval = approval(fixture, runDefinition());
        Path storeRoot = temp.resolve("inflight-store");
        ManagedSourcePromotionStore store = new ManagedSourcePromotionStore(storeRoot);
        ManagedSourcePromotionStore.FinalizedCandidate live;
        try (JobSourceClosureStore.StagedSourceTrees staged = JobSourceClosureStore.stageApprovedSourceForVerification(
                approval, fixture.context, store.stagingParent(), Clock.fixed(NOW, ZoneOffset.UTC))) {
            live = store.promoteForAdmission(JOB_ID, staged, approval, fixture.context, Clock.fixed(NOW, ZoneOffset.UTC));
        }
        Path liveTree = storeRoot.resolve("managed").resolve(live.handle());
        Path liveManifest = storeRoot.resolve("metadata").resolve(live.handle() + ".json");
        ServerConfig config = config("inflight");
        try (JobStore jobs = new JobStore(config)) {
            var retained = store.reconcileRetainedCleanup(new ManagedSourceStartupOwnership(jobs), Set.of());
            assertEquals(1, retained.size());
            assertTrue(retained.get(0).diagnostic().contains("admission is still in progress"),
                    retained.get(0).diagnostic());
            assertEquals(ManagedSourcePromotionStore.State.PENDING_DB, store.inspect(live.handle()).state());
            assertTrue(Files.exists(liveTree), "periodic cleanup must keep a live pre-H2 candidate");
            assertTrue(Files.exists(liveManifest), "periodic cleanup must keep the live admission record");

            store.endAdmission(live);
            var reclaimed = store.reconcileRetainedCleanup(new ManagedSourceStartupOwnership(jobs), Set.of());
            assertEquals(1, reclaimed.size());
            assertTrue(reclaimed.get(0).diagnostic().contains("H2 confirmed no Job owner"),
                    reclaimed.get(0).diagnostic());
            assertFalse(Files.exists(liveTree), "an abandoned candidate remains reclaimable after admission ends");
            assertFalse(Files.exists(liveManifest), "abandoned recovery metadata is removed after its tree");
        }

        Path restartRoot = temp.resolve("inflight-restart-store");
        ManagedSourcePromotionStore crashed = new ManagedSourcePromotionStore(restartRoot);
        ManagedSourcePromotionStore.FinalizedCandidate abandoned;
        try (JobSourceClosureStore.StagedSourceTrees staged = JobSourceClosureStore.stageApprovedSourceForVerification(
                approval, fixture.context, crashed.stagingParent(), Clock.fixed(NOW, ZoneOffset.UTC))) {
            abandoned = crashed.promoteForAdmission(JOB_ID, staged, approval, fixture.context,
                    Clock.fixed(NOW, ZoneOffset.UTC));
        }
        Path abandonedTree = restartRoot.resolve("managed").resolve(abandoned.handle());
        Path abandonedManifest = restartRoot.resolve("metadata").resolve(abandoned.handle() + ".json");
        ServerConfig restartConfig = config("inflight-restart");
        try (JobStore jobs = new JobStore(restartConfig)) {
            ManagedSourcePromotionStore restarted = new ManagedSourcePromotionStore(restartRoot);
            var recovered = restarted.reconcileStartup(new ManagedSourceStartupOwnership(jobs));
            assertEquals(1, recovered.size());
            assertFalse(Files.exists(abandonedTree),
                    "startup after a crashed admission must still reclaim the never-owned tree");
            assertFalse(Files.exists(abandonedManifest),
                    "startup after a crashed admission must still reclaim the never-owned manifest");
        }
    }

    @Test void pendingCandidateWithoutAJobRowIsCleanedAfterH2ConfirmsAbsence() throws Exception {
        Fixture fixture = fixture(temp.resolve("pending"));
        var approval = approval(fixture, runDefinition());
        ManagedSourcePromotionStore store = new ManagedSourcePromotionStore(temp.resolve("pending-store"));
        var candidate = promote(fixture, store, approval);
        ServerConfig config = config("pending");
        Path managedTree = temp.resolve("pending-store/managed").resolve(candidate.handle());
        Path manifest = temp.resolve("pending-store/metadata").resolve(candidate.handle() + ".json");
        try (JobStore jobs = new JobStore(config)) {
            var recovery = store.reconcileStartup(new ManagedSourceStartupOwnership(jobs));
            assertEquals(1, recovery.size());
            assertTrue(recovery.get(0).diagnostic().contains("H2 confirmed no Job owner"));
            assertFalse(Files.exists(managedTree), "H2-confirmed never-admitted trees are safe to remove");
            assertFalse(Files.exists(manifest), "remove metadata only after its candidate tree");
            assertFalse(JobSourceDispatchFence.mayStartWorker(jobs, store, JOB_ID));
        }
    }

    @Test void conflictingBindingIsQuarantinedAndLegacyJobsKeepTheExistingFence() throws Exception {
        Fixture fixture = fixture(temp.resolve("conflict"));
        var definition = runDefinition();
        var approval = approval(fixture, definition);
        ManagedSourcePromotionStore store = new ManagedSourcePromotionStore(temp.resolve("conflict-store"));
        var candidate = promote(fixture, store, approval);
        ServerConfig config = config("conflict");
        try (JobStore jobs = new JobStore(config)) {
            Job job = job(config, definition);
            String summary = "{\"environment\":\"SIT\"}";
            JobSourceSnapshotOwnership.Binding other = new JobSourceSnapshotOwnership.Binding(JOB_ID,
                    new JobSourceSnapshotOwnership.FinalizedManagedSource("M" + "b".repeat(32), "c".repeat(64)));
            jobs.insertWithSourceOwnership(job, summary, Set.of(), other);

            store.reconcileStartup(new ManagedSourceStartupOwnership(jobs));
            assertEquals(ManagedSourcePromotionStore.State.QUARANTINED, store.inspect(candidate.handle()).state());
            assertFalse(JobSourceDispatchFence.mayStartWorker(jobs, store, JOB_ID));

            Job legacy = job(config, definition);
            legacy = new Job("JABCDEF0123456789", "run", "pkg", "operator", legacy.request,
                    new JobEvents(config.dataDir.resolve("jobs").resolve("JABCDEF0123456789").resolve("events.jsonl"), 100));
            legacy.executionSpec = job.executionSpec;
            jobs.insert(legacy, summary);
            assertTrue(JobSourceDispatchFence.mayStartWorker(jobs, store, legacy.id));
            assertFalse(JobSourceDispatchFence.ownershipRecorded(jobs, store, legacy.id));
        }
    }

    @Test void serverRestartReconcilesOwnershipAndDoesNotRerunTheQueuedJob() throws Exception {
        reportPhase("before-config");
        ServerConfig config = config("restart");
        Path configFile = temp.resolve("restart-server.yaml");
        Path fixtureRoot = temp.resolve("restart-source");
        Path libs = Files.createDirectories(temp.resolve("restart-libs"));
        reportPhase("after-config");

        // Persist ownership in one JVM, let that process exit, and recover it through ServerRuntime
        // in another JVM. Reopening the same file store inside this test JVM is not a process restart.
        reportPhase("before-owner-write-process");
        runRestartProbe("write", configFile, fixtureRoot, libs);
        reportPhase("owner-write-process-exited");
        reportPhase("before-server-recovery-process");
        runRestartProbe("verify", configFile, fixtureRoot, libs);
        reportPhase("server-recovery-process-exited");
    }

    @Test void ownedReceiptDoesNotAuthorizeAWorkerWhenTheTreeIsMissingOrChanged() throws Exception {
        Fixture fixture = fixture(temp.resolve("tree"));
        var definition = runDefinition();
        var approval = approval(fixture, definition);
        ManagedSourcePromotionStore store = new ManagedSourcePromotionStore(temp.resolve("tree-store"));
        var candidate = promote(fixture, store, approval);
        ServerConfig config = config("tree");
        try (JobStore jobs = new JobStore(config)) {
            Job job = job(config, definition);
            String summary = "{\"environment\":\"SIT\"}";
            ManagedSourceOwnershipPort port = new ManagedSourceOwnershipPort(store, candidate, approval,
                    fixture.context, jobs, job, summary, Clock.fixed(NOW, ZoneOffset.UTC));
            JobSourceOwnershipHandoffCoordinator.recordOwnership(port, jobs,
                    binding(candidate), job, summary, Set.of());
            assertTrue(JobSourceDispatchFence.ownershipRecorded(jobs, store, JOB_ID));
            assertFalse(JobSourceDispatchFence.mayStartWorker(jobs, store, JOB_ID));

            Path captured = temp.resolve("tree-store").resolve("managed").resolve(candidate.handle())
                    .resolve("package").resolve("templates").resolve("use.yaml");
            Files.writeString(captured, "name: changed\n");
            assertFalse(JobSourceDispatchFence.ownershipRecorded(jobs, store, JOB_ID));
            assertFalse(JobSourceDispatchFence.mayStartWorker(jobs, store, JOB_ID));

            Files.delete(captured);
            assertFalse(JobSourceDispatchFence.ownershipRecorded(jobs, store, JOB_ID));
            assertFalse(JobSourceDispatchFence.mayStartWorker(jobs, store, JOB_ID));
        }
    }

    @Test void unsupportedManagedStorageDoesNotStopLegacyServerStartup() throws Exception {
        ServerConfig config = config("unsupported");
        Path libs = Files.createDirectories(temp.resolve("unsupported-libs"));
        try (JobStore jobs = new JobStore(config)) {
            Job legacy = job(config, runDefinition());
            jobs.insert(legacy, "{\"environment\":\"SIT\"}");
        }
        try (ServerRuntime runtime = new ServerRuntime(config, libs.toString(), false)) {
            assertNotNull(runtime.managedSourceUnavailableReason());
            assertTrue(runtime.managedSourceUnavailableReason().contains("legacy Jobs continue"));
            assertTrue(runtime.managedSourceMayDispatch(JOB_ID));
            assertEquals("ERROR", runtime.store.get(JOB_ID).get("status"));
        }
    }

    @Test void supportedLinuxStartupCreatesThePrivateManagedStore() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        ServerConfig config = config("linux-store");
        Path libs = Files.createDirectories(temp.resolve("linux-libs"));
        try (ServerRuntime runtime = new ServerRuntime(config, libs.toString())) {
            assertEquals(null, runtime.managedSourceUnavailableReason());
            Path root = config.dataDir.resolve("managed-sources");
            assertTrue(Files.isDirectory(root));
            assertEquals(java.util.Set.of(
                    java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                    java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                    java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE),
                    Files.getPosixFilePermissions(root));
        }
    }

    @Test void startupRestrictsKnownLegacyStoreModesAndRetainsJobHistory() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        ServerConfig config = config("legacy-store-modes");
        Path root = Files.createDirectories(config.dataDir.resolve("managed-sources"));
        Path staging = Files.createDirectories(root.resolve("staging"));
        Path managed = Files.createDirectories(root.resolve("managed"));
        Path metadata = Files.createDirectories(root.resolve("metadata"));
        Path marker = metadata.resolve("retained.marker");
        Files.writeString(marker, "legacy-data\n");
        Set<PosixFilePermission> broad = java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x");
        try {
            Files.setPosixFilePermissions(root, broad);
            Files.setPosixFilePermissions(staging, broad);
            Files.setPosixFilePermissions(managed, broad);
            Files.setPosixFilePermissions(metadata, broad);
        } catch (UnsupportedOperationException unsupported) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false,
                    "Legacy permission migration fixture requires POSIX mode support");
        }
        try (JobStore jobs = new JobStore(config)) {
            Job history = job(config, runDefinition());
            history.status = "PASS";
            history.exitCode = 0;
            history.finishedAt = NOW;
            jobs.insert(history, "{\"environment\":\"SIT\"}");
        }

        Path libs = Files.createDirectories(temp.resolve("legacy-store-modes-libs"));
        try (ServerRuntime runtime = new ServerRuntime(config, libs.toString())) {
            assertNull(runtime.managedSourceUnavailableReason(),
                    "A legacy mode on the known service-owned store directories must not disable managed execution");
            assertEquals("PASS", runtime.store.get(JOB_ID).get("status"),
                    "Startup must preserve existing Job history");
        }

        Set<PosixFilePermission> privateMode = java.nio.file.attribute.PosixFilePermissions.fromString("rwx------");
        assertEquals(privateMode, Files.getPosixFilePermissions(root));
        assertEquals(privateMode, Files.getPosixFilePermissions(staging));
        assertEquals(privateMode, Files.getPosixFilePermissions(managed));
        assertEquals(privateMode, Files.getPosixFilePermissions(metadata));
        assertEquals("legacy-data\n", Files.readString(marker));
    }

    @Test void privateManagedStoreStartsWhenDataDirectoryParentIsNotOwnerOnly() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        ServerConfig config = config("nonprivate-data-dir");
        Files.createDirectories(config.dataDir);
        Set<PosixFilePermission> dataDirectoryMode =
                java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x");
        try {
            Files.setPosixFilePermissions(config.dataDir, dataDirectoryMode);
        } catch (UnsupportedOperationException unsupported) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false,
                    "Data-directory permission fixture requires POSIX mode support");
        }
        Path libs = Files.createDirectories(temp.resolve("nonprivate-data-dir-libs"));

        try (ServerRuntime runtime = new ServerRuntime(config, libs.toString())) {
            assertNull(runtime.managedSourceUnavailableReason(),
                    "A service-owned private store does not require its parent dataDir to be owner-only");
        }

        assertEquals(dataDirectoryMode, Files.getPosixFilePermissions(config.dataDir),
                "Startup must not change dataDir permissions when only the child store is private");
        Path root = config.dataDir.resolve("managed-sources");
        Set<PosixFilePermission> privateMode = java.nio.file.attribute.PosixFilePermissions.fromString("rwx------");
        assertEquals(privateMode, Files.getPosixFilePermissions(root));
    }

    @Test void brokenManifestIsReportedAndLegacyRecoveryContinues() throws Exception {
        ServerConfig config = config("broken-recovery");
        ManagedSourcePromotionStore store = new ManagedSourcePromotionStore(
                config.dataDir.resolve("managed-sources"));
        Files.writeString(config.dataDir.resolve("managed-sources").resolve("metadata").resolve("broken.json"), "{");
        try (JobStore jobs = new JobStore(config)) {
            jobs.insert(job(config, runDefinition()), "{\"environment\":\"SIT\"}");
        }
        Path libs = Files.createDirectories(temp.resolve("broken-libs"));
        try (ServerRuntime runtime = new ServerRuntime(config, libs.toString())) {
            assertEquals("ERROR", runtime.store.get(JOB_ID).get("status"));
            assertTrue(runtime.lastManagedSourceRecovery().stream().anyMatch(entry ->
                    entry.handle().contains("broken") && entry.diagnostic().contains("retained")));
        }
        assertTrue(Files.exists(config.dataDir.resolve("managed-sources").resolve("metadata").resolve("broken.json")));
    }

    @Test void unverifiedOwnedManifestIsReportedAsRetained() throws Exception {
        Fixture fixture = fixture(temp.resolve("unknown-owned"));
        var definition = runDefinition();
        var approval = approval(fixture, definition);
        ManagedSourcePromotionStore store = new ManagedSourcePromotionStore(temp.resolve("unknown-owned-store"));
        var candidate = promote(fixture, store, approval);
        ServerConfig config = config("unknown-owned");
        try (JobStore jobs = new JobStore(config)) {
            Job job = job(config, definition);
            String summary = "{\"environment\":\"SIT\"}";
            ManagedSourceOwnershipPort port = new ManagedSourceOwnershipPort(store, candidate, approval,
                    fixture.context, jobs, job, summary, Clock.fixed(NOW, ZoneOffset.UTC));
            JobSourceOwnershipHandoffCoordinator.recordOwnership(port, jobs, binding(candidate), job, summary, Set.of());
            assertEquals(ManagedSourcePromotionStore.State.OWNED, store.inspect(candidate.handle()).state());

            var recovered = store.reconcileStartup(manifest -> {
                throw new IllegalStateException("H2 unavailable");
            });
            assertEquals(1, recovered.size());
            assertEquals(ManagedSourcePromotionStore.State.OWNED, recovered.get(0).state());
            assertTrue(recovered.get(0).diagnostic().contains("retained"));
            assertEquals(ManagedSourcePromotionStore.State.OWNED, store.inspect(candidate.handle()).state());
        }
    }

    @Test void failedRunReleasesAfterVerifiedExitAndFinalization() throws Exception {
        assumeLinuxProcessInspection();
        var setup = terminalSetup("fail-release");
        try (JobStore jobs = new JobStore(setup.config())) {
            Job job = recordOwned(setup, jobs);
            Process worker = new ProcessBuilder("/bin/sh", "-c", "sleep 1; exit 3").start();
            job.workerPid = worker.pid();
            job.workerStartTime = worker.info().startInstant().orElseThrow();
            job.processFence = new WorkerProcessFence(worker);
            jobs.rememberWorkerProcesses(job.id, job.processFence.identities());
            assertTrue(worker.waitFor(10, java.util.concurrent.TimeUnit.SECONDS));
            job.resultReceived = true;
            job.resultJson = "{\"status\":\"FAIL\"}";
            job.status = "FAIL";
            job.exitCode = worker.exitValue();
            job.finishedAt = Instant.now();
            jobs.update(job);
            assertFalse(setup.sources().releaseTerminalRun(jobs, job),
                    "artifact finalization must precede durable release");
            assertTrue(Files.isDirectory(setup.tree()));
            jobs.artifactRecoveryNeeded(job.id, false);
            assertTrue(setup.sources().releaseTerminalRun(jobs, job));
            assertFalse(Files.exists(setup.tree()));
            var receipt = jobs.terminalRunReleaseReceipt(job.id);
            assertNotNull(receipt);
            assertEquals("FAIL", receipt.status());
            assertEquals(JobStore.TerminalReleaseReason.WORKER_RESULT, receipt.reason());
            assertEquals(3, receipt.exitCode());
            assertTrue(setup.sources().releaseTerminalRun(jobs, job), "release is idempotent");
        }
    }

    @Test void errorAndNeverDispatchedCancelReleaseWithTheirEvidence() throws Exception {
        assumeLinuxProcessInspection();
        var errorSetup = terminalSetup("error-release");
        try (JobStore jobs = new JobStore(errorSetup.config())) {
            Job job = recordOwned(errorSetup, jobs);
            Process worker = new ProcessBuilder("/bin/sh", "-c", "sleep 1; exit 7").start();
            job.workerPid = worker.pid();
            job.workerStartTime = worker.info().startInstant().orElseThrow();
            job.processFence = new WorkerProcessFence(worker);
            jobs.rememberWorkerProcesses(job.id, job.processFence.identities());
            assertTrue(worker.waitFor(10, java.util.concurrent.TimeUnit.SECONDS));
            job.status = "ERROR";
            job.exitCode = worker.exitValue();
            job.finishedAt = Instant.now();
            jobs.update(job);
            jobs.artifactRecoveryNeeded(job.id, false);
            assertTrue(errorSetup.sources().releaseTerminalRun(jobs, job));
            assertFalse(Files.exists(errorSetup.tree()));
            assertEquals(JobStore.TerminalReleaseReason.WORKER_TERMINATED,
                    jobs.terminalRunReleaseReceipt(job.id).reason());
        }

        var cancelSetup = terminalSetup("queued-cancel-release");
        try (JobStore jobs = new JobStore(cancelSetup.config())) {
            Job job = recordOwned(cancelSetup, jobs);
            job.status = "CANCELLED";
            job.exitCode = 143;
            job.finishedAt = Instant.now();
            jobs.update(job);
            jobs.artifactRecoveryNeeded(job.id, false);
            job.workerSpawnStartedNanos = 1;
            assertFalse(cancelSetup.sources().releaseTerminalRun(jobs, job),
                    "A launch attempt without a process identity is ambiguous and must retain the source");
            assertTrue(Files.isDirectory(cancelSetup.tree()));
            job.workerSpawnStartedNanos = 0;
            assertTrue(cancelSetup.sources().releaseTerminalRun(jobs, job),
                    "queued cancel proven in-process releases without a Worker");
            assertFalse(Files.exists(cancelSetup.tree()));
            assertEquals(JobStore.TerminalReleaseReason.NEVER_DISPATCHED,
                    jobs.terminalRunReleaseReceipt(job.id).reason());
        }
    }

    @Test void startupInitiatesTerminalReleaseButNeverInfersNonDispatch() throws Exception {
        assumeLinuxProcessInspection();
        runDirectTestProbe("startup-terminal");
    }

    void startupInitiatesTerminalReleaseButNeverInfersNonDispatchBody() throws Exception {
        assumeLinuxProcessInspection();
        reportPhase("startup-terminal-body-start");
        var setup = terminalSetup("startup-terminal-release");
        reportPhase("first-terminal-setup-complete");
        reportPhase("before-first-terminal-store-open");
        try (JobStore jobs = new JobStore(setup.config())) {
            Job job = recordOwned(setup, jobs);
            Process worker = new ProcessBuilder("/bin/sh", "-c", "sleep 1; exit 5").start();
            job.workerPid = worker.pid();
            job.workerStartTime = worker.info().startInstant().orElseThrow();
            jobs.rememberWorkerProcesses(job.id,
                    List.of(new WorkerProcessFence.ProcessIdentity(job.workerPid, job.workerStartTime)));
            assertTrue(worker.waitFor(10, java.util.concurrent.TimeUnit.SECONDS));
            job.resultReceived = true;
            job.resultJson = "{\"status\":\"FAIL\"}";
            job.status = "FAIL";
            job.exitCode = worker.exitValue();
            job.finishedAt = Instant.now();
            jobs.update(job);
            jobs.artifactRecoveryNeeded(job.id, false);
            // Crash before any release receipt: startup must initiate and clean up.
            reportPhase("first-terminal-writer-complete");
        }
        JobStoreRestartTestSupport.shutdown(setup.config());
        reportPhase("before-first-terminal-recovery");
        try (JobStore reopened = new JobStore(setup.config())) {
            var restarted = new ManagedSourcePromotionStore(setup.root());
            var reconciled = restarted.reconcileStartup(new ManagedSourceStartupOwnership(reopened));
            reportPhase("first-terminal-recovery-complete");
            assertEquals(1, reconciled.size());
            assertEquals(ManagedSourcePromotionStore.State.RELEASED, reconciled.get(0).state());
            assertFalse(Files.exists(setup.tree()));
            assertEquals(JobSourceSnapshotOwnership.LookupState.RELEASED,
                    reopened.sourceOwnership(JOB_ID).state());
        }

        JobStoreRestartTestSupport.shutdown(setup.config());
        reportPhase("first-terminal-recovery-store-closed");
        var queued = terminalSetup("startup-queued-retained");
        reportPhase("queued-terminal-setup-complete");
        reportPhase("before-queued-terminal-store-open");
        try (JobStore jobs = new JobStore(queued.config())) {
            Job job = recordOwned(queued, jobs);
            job.status = "CANCELLED";
            job.exitCode = 143;
            job.finishedAt = Instant.now();
            jobs.update(job);
            jobs.artifactRecoveryNeeded(job.id, false);
            reportPhase("queued-terminal-writer-complete");
        }
        JobStoreRestartTestSupport.shutdown(queued.config());
        reportPhase("before-queued-terminal-recovery");
        try (JobStore reopened = new JobStore(queued.config())) {
            var restarted = new ManagedSourcePromotionStore(queued.root());
            var reconciled = restarted.reconcileStartup(new ManagedSourceStartupOwnership(reopened));
            reportPhase("queued-terminal-recovery-complete");
            assertEquals(1, reconciled.size());
            assertEquals(ManagedSourcePromotionStore.State.OWNED, reconciled.get(0).state(),
                    "pid absence after restart never proves non-dispatch");
            assertTrue(Files.isDirectory(queued.tree()));
        }
    }

    @Test void periodicRetryCompletesInterruptedReleaseWithoutRestart() throws Exception {
        assumeLinuxProcessInspection();
        var setup = terminalSetup("periodic-release-retry");
        Path metadata = setup.root().resolve("metadata");
        Path manifestFile = metadata.resolve(setup.candidate().handle() + ".json");
        java.util.Set<PosixFilePermission> originalPermissions = Files.getPosixFilePermissions(metadata);
        try (JobStore jobs = new JobStore(setup.config())) {
            Job job = recordOwned(setup, jobs);
            Process worker = new ProcessBuilder("/bin/sh", "-c", "cat >/dev/null; exit 0").start();
            job.workerPid = worker.pid();
            job.workerStartTime = worker.info().startInstant().orElseThrow();
            job.processFence = new WorkerProcessFence(worker);
            jobs.rememberWorkerProcesses(job.id, job.processFence.identities());
            worker.getOutputStream().close();
            assertTrue(worker.waitFor(10, java.util.concurrent.TimeUnit.SECONDS));
            job.resultReceived = true;
            job.resultJson = "{\"status\":\"PASS\"}";
            job.status = "PASS";
            job.exitCode = 0;
            job.finishedAt = Instant.now();
            jobs.update(job);
            jobs.artifactRecoveryNeeded(job.id, false);
            assertTrue(jobs.releaseSuccessfulRunSource(job,
                    jobs.sourceOwnershipRow(job.id).requestSummary()));
            assertTrue(Files.deleteIfExists(setup.tree().resolve("package/templates/use.yaml")));
            var manifest = (com.fasterxml.jackson.databind.node.ObjectNode)
                    ServerRuntime.JSON.readTree(Files.readAllBytes(manifestFile));
            manifest.put("state", "RELEASING");
            Files.write(manifestFile, ServerRuntime.JSON.writeValueAsBytes(manifest));
            ManagedSourcePromotionStore.forceDirectoryStrict(metadata);

            java.util.concurrent.atomic.AtomicBoolean failManifestDeleteOnce =
                    new java.util.concurrent.atomic.AtomicBoolean(true);
            var retrying = new ManagedSourcePromotionStore(setup.root(), ignored -> {
                if (failManifestDeleteOnce.compareAndSet(true, false))
                    Files.setPosixFilePermissions(metadata, Set.of(PosixFilePermission.OWNER_READ,
                            PosixFilePermission.OWNER_EXECUTE));
            });
            try {
                var first = retrying.reconcileRetainedCleanup(new ManagedSourceStartupOwnership(jobs), Set.of());
                assertEquals(1, first.size());
                assertEquals(ManagedSourcePromotionStore.State.RELEASING, first.get(0).state(),
                        "transient manifest-deletion failure retains the candidate for retry");
                assertTrue(Files.exists(manifestFile));
            } finally {
                Files.setPosixFilePermissions(metadata, originalPermissions);
            }
            var second = retrying.reconcileRetainedCleanup(new ManagedSourceStartupOwnership(jobs), Set.of());
            assertEquals(1, second.size());
            assertEquals(ManagedSourcePromotionStore.State.RELEASED, second.get(0).state(),
                    "the next periodic retry completes cleanup without a restart");
            assertFalse(failManifestDeleteOnce.get(), "the injected deletion failure is one-shot");
            assertFalse(Files.exists(setup.tree()));
            assertFalse(Files.exists(manifestFile));
            assertTrue(retrying.reconcileRetainedCleanup(
                    new ManagedSourceStartupOwnership(jobs), Set.of()).isEmpty(),
                    "completed cleanup is idempotent: later cycles see nothing");
        }
    }

    @Test void periodicRetryInitiatesTerminalReleaseOnlyAfterFinalization() throws Exception {
        assumeLinuxProcessInspection();
        var setup = terminalSetup("periodic-terminal-release");
        try (JobStore jobs = new JobStore(setup.config())) {
            Job job = recordOwned(setup, jobs);
            assertTrue(setup.sources().reconcileRetainedCleanup(
                    new ManagedSourceStartupOwnership(jobs), Set.of()).isEmpty(),
                    "an active OWNED Job is never verified or released by periodic retry");
            Process worker = new ProcessBuilder("/bin/sh", "-c", "cat >/dev/null; exit 5").start();
            job.workerPid = worker.pid();
            job.workerStartTime = worker.info().startInstant().orElseThrow();
            jobs.rememberWorkerProcesses(job.id,
                    List.of(new WorkerProcessFence.ProcessIdentity(job.workerPid, job.workerStartTime)));
            worker.getOutputStream().close();
            assertTrue(worker.waitFor(10, java.util.concurrent.TimeUnit.SECONDS));
            job.resultReceived = true;
            job.resultJson = "{\"status\":\"FAIL\"}";
            job.status = "FAIL";
            job.exitCode = worker.exitValue();
            job.finishedAt = Instant.now();
            jobs.update(job);
            assertTrue(setup.sources().reconcileRetainedCleanup(
                    new ManagedSourceStartupOwnership(jobs), Set.of()).isEmpty(),
                    "terminal evidence without artifact finalization is retained, not released");
            assertTrue(Files.isDirectory(setup.tree()));
            jobs.artifactRecoveryNeeded(job.id, false);
            var retried = setup.sources().reconcileRetainedCleanup(
                    new ManagedSourceStartupOwnership(jobs), Set.of());
            assertEquals(1, retried.size());
            assertEquals(ManagedSourcePromotionStore.State.RELEASED, retried.get(0).state());
            assertFalse(Files.exists(setup.tree()));
            assertEquals(JobSourceSnapshotOwnership.LookupState.RELEASED,
                    jobs.sourceOwnership(JOB_ID).state());
        }
    }

    @Test void periodicRetryRetainsConflictAndQuarantineWithoutDeleting() throws Exception {
        var setup = terminalSetup("periodic-conflict-retained");
        Path manifestFile = setup.root().resolve("metadata")
                .resolve(setup.candidate().handle() + ".json");
        try (JobStore jobs = new JobStore(setup.config())) {
            recordOwned(setup, jobs);
            var manifest = (com.fasterxml.jackson.databind.node.ObjectNode)
                    ServerRuntime.JSON.readTree(Files.readAllBytes(manifestFile));
            manifest.put("state", "RELEASING");
            Files.write(manifestFile, ServerRuntime.JSON.writeValueAsBytes(manifest));
            var conflict = setup.sources().reconcileRetainedCleanup(ignored ->
                    new ManagedSourcePromotionStore.DurableOwnershipLookup(
                            ManagedSourcePromotionStore.DurableOwnershipState.CONFLICT, null), Set.of());
            assertEquals(1, conflict.size());
            assertEquals(ManagedSourcePromotionStore.State.RELEASING, conflict.get(0).state(),
                    "periodic retry retains conflicting authorized cleanup for a later cycle");
            assertTrue(Files.isDirectory(setup.tree()),
                    "conflicting evidence must retain the tree");
            manifest = (com.fasterxml.jackson.databind.node.ObjectNode)
                    ServerRuntime.JSON.readTree(Files.readAllBytes(manifestFile));
            manifest.put("state", "QUARANTINED");
            Files.write(manifestFile, ServerRuntime.JSON.writeValueAsBytes(manifest));
            var again = setup.sources().reconcileRetainedCleanup(
                    new ManagedSourceStartupOwnership(jobs), Set.of());
            assertEquals(1, again.size());
            assertEquals(ManagedSourcePromotionStore.State.QUARANTINED, again.get(0).state(),
                    "quarantine is a bounded diagnostic wedge, never silent deletion");
            assertTrue(Files.isDirectory(setup.tree()));
            assertTrue(Files.exists(manifestFile));
        }
    }

    private record TerminalSetup(Fixture fixture, ServerConfig config, Path root,
                                 ManagedSourcePromotionStore sources,
                                 ManagedSourcePromotionStore.FinalizedCandidate candidate,
                                 LiveSourceIdentity.ValidatedExecutionIdentity approval,
                                 com.fasterxml.jackson.databind.node.ObjectNode definition,
                                 Path tree) { }

    private TerminalSetup terminalSetup(String suffix) throws Exception {
        Fixture fixture = fixture(temp.resolve(suffix));
        var definition = runDefinition();
        var approval = approval(fixture, definition);
        ServerConfig config = config(suffix);
        Path root = config.dataDir.resolve("managed-sources");
        var sources = new ManagedSourcePromotionStore(root);
        var candidate = promote(fixture, sources, approval);
        return new TerminalSetup(fixture, config, root, sources, candidate, approval, definition,
                root.resolve("managed").resolve(candidate.handle()));
    }

    private Job recordOwned(TerminalSetup setup, JobStore jobs) throws Exception {
        Job job = job(setup.config(), setup.definition());
        String summary = "{\"environment\":\"SIT\"}";
        var port = new ManagedSourceOwnershipPort(setup.sources(), setup.candidate(), setup.approval(),
                setup.fixture().context, jobs, job, summary, Clock.fixed(NOW, ZoneOffset.UTC));
        JobSourceOwnershipHandoffCoordinator.recordOwnership(
                port, jobs, binding(setup.candidate()), job, summary, Set.of());
        return job;
    }

    private static JobSourceSnapshotOwnership.Binding binding(
            ManagedSourcePromotionStore.FinalizedCandidate candidate) {
        return new JobSourceSnapshotOwnership.Binding(candidate.jobId(),
                new JobSourceSnapshotOwnership.FinalizedManagedSource(candidate.handle(), candidate.sourceDigest(),
                        candidate.filePlansSha256(), candidate.filePlansSize()));
    }

    private ManagedSourcePromotionStore.FinalizedCandidate promote(Fixture fixture,
            ManagedSourcePromotionStore store, LiveSourceIdentity.ValidatedExecutionIdentity approval)
            throws Exception {
        try (JobSourceClosureStore.StagedSourceTrees staged = JobSourceClosureStore.stageApprovedSourceForVerification(
                approval, fixture.context, store.stagingParent(), Clock.fixed(NOW, ZoneOffset.UTC))) {
            return store.promote(JOB_ID, staged, approval, fixture.context, Clock.fixed(NOW, ZoneOffset.UTC));
        }
    }

    private static void runRestartProbe(String phase, Path configFile, Path fixtureRoot, Path libs)
            throws Exception {
        String classPath = restartProbeClassPath();
        Path javaBinary = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("win")
                        ? "java.exe" : "java");
        Path logFile = configFile.resolveSibling(configFile.getFileName() + "." + phase + ".probe.log");
        Process probe = new ProcessBuilder(javaBinary.toString(), "-cp", classPath,
                ManagedSourceStartupRecoveryRestartProbe.class.getName(), phase,
                configFile.toString(), fixtureRoot.toString(), libs.toString())
                .redirectErrorStream(true)
                .redirectOutput(logFile.toFile())
                .start();
        try {
            boolean exited = probe.waitFor(30, TimeUnit.SECONDS);
            if (!exited) {
                probe.destroyForcibly();
                probe.waitFor(5, TimeUnit.SECONDS);
            }
            String output = Files.exists(logFile) ? Files.readString(logFile) : "";
            if (!output.isBlank()) {
                System.out.println("[ci-child-output] " + phase + "\n" + output);
                System.out.flush();
            }
            assertTrue(exited, phase + " startup recovery probe did not exit within 30 seconds");
            assertEquals(0, probe.exitValue(), phase + " startup recovery probe failed");
        } finally {
            if (probe.isAlive()) probe.destroyForcibly();
        }
    }

    private static String restartProbeClassPath() throws Exception {
        LinkedHashSet<String> entries = new LinkedHashSet<>();
        addClassPath(entries, System.getProperty("surefire.test.class.path"));
        addClassPath(entries, System.getProperty("java.class.path"));
        addCodeSource(entries, ManagedSourceStartupRecoveryTest.class);
        addCodeSource(entries, ServerRuntime.class);
        return String.join(java.io.File.pathSeparator, entries);
    }

    private static void addClassPath(Set<String> entries, String classPath) {
        if (classPath == null || classPath.isBlank()) return;
        for (String entry : classPath.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator))) {
            if (!entry.isBlank()) entries.add(entry);
        }
    }

    private static void addCodeSource(Set<String> entries, Class<?> type) throws Exception {
        entries.add(Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
    }

    private Fixture fixture(Path root) throws Exception {
        Path packageRoot = Files.createDirectories(root.resolve("package"));
        Files.createDirectories(packageRoot.resolve("templates"));
        Files.writeString(packageRoot.resolve("templates/use.yaml"), "name: approved\n");
        Files.createDirectories(packageRoot.resolve("tools"));
        Files.writeString(packageRoot.resolve("tools/runner.sh"), "#!/bin/sh\nexit 0\n");
        Path configRoot = Files.createDirectories(root.resolve("config"));
        Path config = configRoot.resolve("config.yaml");
        Files.writeString(config, "schemaVersion: att-runtime/v1\nenvironment: SIT\n");
        ResolvedLiveSourceContext context = new ResolvedLiveSourceContext("pkg", packageRoot, "registry-1", 9,
                configRoot, config, "SIT", null, "4.7.0", "commit-a", "schema-a");
        return new Fixture(context);
    }

    private LiveSourceIdentity.ValidatedExecutionIdentity approval(Fixture fixture,
            com.fasterxml.jackson.databind.node.ObjectNode definition) throws Exception {
        String digest = LiveSourceIdentity.sourceDigest(fixture.context, PACKAGE_PATHS, CONFIG_PATHS);
        return LiveSourceIdentity.bind(fixture.context, "operator", definition, EXPIRY,
                PACKAGE_PATHS, CONFIG_PATHS, digest, digest);
    }

    private Job job(ServerConfig config, com.fasterxml.jackson.databind.node.ObjectNode definition) throws Exception {
        var request = new att.server.api.WorkerRequest();
        request.command = "run";
        request.environment = "SIT";
        request.caseIds = java.util.List.of("suite.C1");
        Job job = new Job(JOB_ID, "run", "pkg", "operator", request,
                new JobEvents(config.dataDir.resolve("jobs").resolve(JOB_ID).resolve("events.jsonl"), 100));
        job.executionSpec = new JobExecutionSpec(definition, "a".repeat(64), null).json();
        return job;
    }

    private ServerConfig config(String suffix) throws Exception {
        Path allowed = Files.createDirectory(temp.resolve(suffix + "-packages"));
        Path pkg = Files.createDirectory(allowed.resolve("p"));
        Path data = temp.resolve(suffix + "-data");
        Path configFile = temp.resolve(suffix + "-server.yaml");
        Files.writeString(configFile, "server:\n  dataDir: " + data + "\nworkers: {}\npackages:\n  allowedRoots:\n    - "
                + allowed + "\n  entries:\n    p: " + pkg + "\n");
        return ServerConfig.load(configFile);
    }

    private static com.fasterxml.jackson.databind.node.ObjectNode runDefinition() {
        var definition = ServerRuntime.JSON.createObjectNode();
        definition.put("schemaVersion", RunDefinition.VERSION);
        definition.put("executionType", "run");
        definition.put("packageId", "pkg");
        definition.putObject("selection").putArray("caseIds").add("suite.C1");
        return definition;
    }

    private record Fixture(ResolvedLiveSourceContext context) { }
}
