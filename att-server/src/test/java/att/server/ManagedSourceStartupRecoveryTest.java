package att.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Startup reconstruction and the queue fence over real H2 and the managed-source store. */
class ManagedSourceStartupRecoveryTest {
    private static final Instant NOW = Instant.parse("2026-12-11T23:00:00Z");
    private static final Instant EXPIRY = Instant.parse("2026-12-12T00:00:00Z");
    private static final String JOB_ID = "J0123456789ABCDEF";
    private static final List<String> PACKAGE_PATHS = List.of("templates/use.yaml", "tools/runner.sh");
    private static final List<String> CONFIG_PATHS = List.of("config.yaml");

    @TempDir Path temp;

    @Test void successfulRunReleasesOnlyAfterVerifiedExitAndDurableFinalization() throws Exception {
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
            Process child = new ProcessBuilder("/bin/sh", "-c",
                    "(i=0; while [ ! -f \"$2\" ] && [ $i -lt 400 ]; do i=$((i+1)); sleep 0.05; done) >/dev/null 2>&1 & echo $!; "
                    + "i=0; while [ ! -f \"$1\" ] && [ $i -lt 400 ]; do i=$((i+1)); sleep 0.05; done", "fixture", signal.toString(), done.toString()).start();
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
                assertFalse(sources.releaseSuccessfulRun(jobs, job));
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

    @Test void pendingCandidateWithoutAJobRowIsRetainedAndNotDispatchable() throws Exception {
        Fixture fixture = fixture(temp.resolve("pending"));
        var approval = approval(fixture, runDefinition());
        ManagedSourcePromotionStore store = new ManagedSourcePromotionStore(temp.resolve("pending-store"));
        var candidate = promote(fixture, store, approval);
        ServerConfig config = config("pending");
        try (JobStore jobs = new JobStore(config)) {
            store.reconcileStartup(new ManagedSourceStartupOwnership(jobs));
            assertEquals(ManagedSourcePromotionStore.State.PENDING_DB, store.inspect(candidate.handle()).state());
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
        Fixture fixture = fixture(temp.resolve("restart-source"));
        var definition = runDefinition();
        var approval = approval(fixture, definition);
        ServerConfig config = config("restart");
        ManagedSourcePromotionStore store = new ManagedSourcePromotionStore(
                config.dataDir.resolve("managed-sources"));
        var candidate = promote(fixture, store, approval);
        JobSourceSnapshotOwnership.Binding binding = binding(candidate);
        try (JobStore jobs = new JobStore(config)) {
            Job job = job(config, definition);
            String summary = "{\"environment\":\"SIT\"}";
            ManagedSourceOwnershipPort lost = new ManagedSourceOwnershipPort(store, candidate, approval,
                    fixture.context, jobs, job, summary, Clock.fixed(NOW, ZoneOffset.UTC), true);
            JobSourceOwnershipHandoffCoordinator.recordOwnership(lost, jobs, binding, job, summary, Set.of());
            assertFalse(JobSourceDispatchFence.mayStartWorker(jobs, store, JOB_ID));
        }

        Path libs = Files.createDirectories(temp.resolve("restart-libs"));
        try (ServerRuntime runtime = new ServerRuntime(config, libs.toString())) {
            assertEquals("ERROR", runtime.store.get(JOB_ID).get("status"));
            assertEquals(ManagedSourcePromotionStore.State.OWNED,
                    new ManagedSourcePromotionStore(config.dataDir.resolve("managed-sources"))
                            .inspect(candidate.handle()).state());
            assertTrue(runtime.managedSourceOwnershipRecorded(JOB_ID));
            assertFalse(runtime.managedSourceMayDispatch(JOB_ID));
        }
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
