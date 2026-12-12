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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real managed-source promotion joined to the #450 coordinator and temporary H2. */
class ManagedSourceOwnershipHandoffTest {
    private static final Instant NOW = Instant.parse("2026-12-11T23:00:00Z");
    private static final Instant EXPIRY = Instant.parse("2026-12-12T00:00:00Z");
    private static final String JOB_ID = "J0123456789ABCDEF";
    private static final List<String> PACKAGE_PATHS = List.of("templates/use.yaml", "tools/runner.sh");
    private static final List<String> CONFIG_PATHS = List.of("config.yaml");

    @TempDir Path temp;

    @Test void coordinatorAcknowledgesPromotedSourceAndKeepsQueueClosedUntilOwned() throws Exception {
        Fixture fixture = fixture(temp.resolve("handoff"));
        var definition = runDefinition();
        var approval = approval(fixture, definition);
        Path managedRoot = temp.resolve("handoff-store");
        ManagedSourcePromotionStore store = new ManagedSourcePromotionStore(managedRoot);
        var candidate = promote(fixture, store, approval);
        JobSourceSnapshotOwnership.Binding binding = binding(candidate);
        ServerConfig config = config("handoff");
        try (JobStore jobs = new JobStore(config)) {
            Job job = job(config, definition);
            String summary = "{\"environment\":\"SIT\"}";
            ManagedSourceOwnershipPort port = new ManagedSourceOwnershipPort(store, candidate, approval,
                    fixture.context, jobs, job, summary, Clock.fixed(NOW, ZoneOffset.UTC));

            assertFalse(port.readyForQueue(binding), "PENDING_DB must not open the queue fence");
            JobSourceOwnershipHandoffCoordinator.Result result =
                    JobSourceOwnershipHandoffCoordinator.recordOwnership(port, jobs, binding, job, summary, Set.of());

            assertEquals(JobSourceOwnershipHandoffCoordinator.Outcome.ACKNOWLEDGED, result.outcome());
            assertFalse(result.dispatchAuthorized());
            assertEquals(ManagedSourcePromotionStore.State.OWNED, store.inspect(candidate.handle()).state());
            assertTrue(port.readyForQueue(binding));
            assertEquals("QUEUED", jobs.get(JOB_ID).get("status"));
        }
    }

    @Test void lostH2AcknowledgementStaysOffTheQueueUntilExactRecovery() throws Exception {
        Fixture fixture = fixture(temp.resolve("lost"));
        var definition = runDefinition();
        var approval = approval(fixture, definition);
        ManagedSourcePromotionStore store = new ManagedSourcePromotionStore(temp.resolve("lost-store"));
        var candidate = promote(fixture, store, approval);
        JobSourceSnapshotOwnership.Binding binding = binding(candidate);
        ServerConfig config = config("lost");
        try (JobStore jobs = new JobStore(config)) {
            Job job = job(config, definition);
            String summary = "{\"environment\":\"SIT\"}";
            ManagedSourceOwnershipPort lost = new ManagedSourceOwnershipPort(store, candidate, approval,
                    fixture.context, jobs, job, summary, Clock.fixed(NOW, ZoneOffset.UTC), true);

            JobSourceOwnershipHandoffCoordinator.Result failed =
                    JobSourceOwnershipHandoffCoordinator.recordOwnership(lost, jobs, binding, job, summary, Set.of());
            assertEquals(JobSourceOwnershipHandoffCoordinator.Outcome.QUARANTINED, failed.outcome());
            assertFalse(failed.dispatchAuthorized());
            assertEquals(ManagedSourcePromotionStore.State.PENDING_DB, store.inspect(candidate.handle()).state());
            assertEquals("QUEUED", jobs.get(JOB_ID).get("status"));
            assertFalse(lost.readyForQueue(binding));

            Job retry = job(config, definition);
            ManagedSourceOwnershipPort recovery = new ManagedSourceOwnershipPort(store, candidate, approval,
                    fixture.context, jobs, retry, summary, Clock.fixed(EXPIRY, ZoneOffset.UTC));
            JobSourceOwnershipHandoffCoordinator.Result recovered =
                    JobSourceOwnershipHandoffCoordinator.recordOwnership(
                            recovery, jobs, binding, retry, summary, Set.of());
            assertEquals(JobSourceOwnershipHandoffCoordinator.Outcome.ACKNOWLEDGED, recovered.outcome());
            assertFalse(recovered.dispatchAuthorized());
            assertEquals(ManagedSourcePromotionStore.State.OWNED, store.inspect(candidate.handle()).state());
            assertTrue(recovery.readyForQueue(binding));
        }
    }

    @Test void unapprovedDefinitionPrincipalEnvironmentOrWorkerInputWritesNoJob() throws Exception {
        assertRejected(job -> {
            var other = runDefinition();
            other.putObject("selection").putArray("caseIds").add("suite.OTHER");
            job.executionSpec = new JobExecutionSpec(other, "a".repeat(64), null).json();
        });
        assertRejected(job -> job.request.environment = "UAT");
        assertRejected(job -> job.request.caseIds = List.of("suite.OTHER"));
        assertRejected(job -> job.request.overrides = List.of("timeout=9"));
        assertRejected(job -> job.request.caseIds = null);
        assertRejected(job -> job.request.all = true);
        assertRejected(job -> job.request.suites = List.of("suite"));
        assertRejected(job -> job.request.nativeCaseDefinitionId = "native.case");
        assertRejected(job -> job.request.inlineDebugInput = java.util.Map.of("value", "changed"));
        assertRejected(job -> job.request.inlineLoadScenario = java.util.Map.of("name", "changed"));
        assertRejected(job -> job.request.command = "debug");
        assertRejectedSummary("{\"command\":\"run\"}");
        assertRejectedPrincipal();
    }

    private void assertRejectedSummary(String summary) throws Exception {
        Path root = temp.resolve("reject-summary");
        Fixture fixture = fixture(root);
        var definition = runDefinition();
        var approval = approval(fixture, definition);
        ManagedSourcePromotionStore store = new ManagedSourcePromotionStore(root.resolve("store"));
        var candidate = promote(fixture, store, approval);
        ServerConfig config = config("reject-summary");
        try (JobStore jobs = new JobStore(config)) {
            Job job = job(config, definition);
            job.replayIntent = "replay-operator";
            job.rerunOfJobId = "JAAAAAAAAAAAAAAAA";
            ManagedSourceOwnershipPort port = new ManagedSourceOwnershipPort(store, candidate, approval,
                    fixture.context, jobs, job, summary, Clock.fixed(NOW, ZoneOffset.UTC));
            JobSourceOwnershipHandoffCoordinator.Result result =
                    JobSourceOwnershipHandoffCoordinator.recordOwnership(
                            port, jobs, binding(candidate), job, summary, Set.of());
            assertEquals(JobSourceOwnershipHandoffCoordinator.Outcome.QUARANTINED, result.outcome());
            assertNull(jobs.get(JOB_ID));
            assertNull(jobs.replayJob("operator", "replay-operator", "JAAAAAAAAAAAAAAAA"));
        }
    }

    private void assertRejectedPrincipal() throws Exception {
        Path root = temp.resolve("reject-principal");
        Fixture fixture = fixture(root);
        var definition = runDefinition();
        var approval = approval(fixture, definition);
        ManagedSourcePromotionStore store = new ManagedSourcePromotionStore(root.resolve("store"));
        var candidate = promote(fixture, store, approval);
        ServerConfig config = config("reject-principal");
        try (JobStore jobs = new JobStore(config)) {
            var request = new att.server.api.WorkerRequest();
            request.command = "run";
            request.environment = "SIT";
            request.caseIds = List.of("suite.C1");
            Job job = new Job(JOB_ID, "run", "pkg", "other-operator", request,
                    new JobEvents(config.dataDir.resolve("jobs").resolve(JOB_ID).resolve("events.jsonl"), 100));
            job.executionSpec = new JobExecutionSpec(definition, "a".repeat(64), null).json();
            job.replayIntent = "replay-operator";
            job.rerunOfJobId = "JAAAAAAAAAAAAAAAA";
            String summary = "{\"environment\":\"SIT\"}";
            ManagedSourceOwnershipPort port = new ManagedSourceOwnershipPort(store, candidate, approval,
                    fixture.context, jobs, job, summary, Clock.fixed(NOW, ZoneOffset.UTC));
            JobSourceOwnershipHandoffCoordinator.Result result =
                    JobSourceOwnershipHandoffCoordinator.recordOwnership(
                            port, jobs, binding(candidate), job, summary, Set.of());
            assertEquals(JobSourceOwnershipHandoffCoordinator.Outcome.QUARANTINED, result.outcome());
            assertNull(jobs.get(JOB_ID));
            assertNull(jobs.replayJob("other-operator", "replay-operator", "JAAAAAAAAAAAAAAAA"));
        }
    }

    @Test void mutationAfterIntentPreparationWritesNoJob() throws Exception {
        Fixture fixture = fixture(temp.resolve("mutate"));
        var definition = runDefinition();
        var approval = approval(fixture, definition);
        ManagedSourcePromotionStore store = new ManagedSourcePromotionStore(temp.resolve("mutate-store"));
        var candidate = promote(fixture, store, approval);
        ServerConfig config = config("mutate");
        try (JobStore jobs = new JobStore(config)) {
            Job job = job(config, definition);
            job.replayIntent = "replay-operator";
            job.rerunOfJobId = "JAAAAAAAAAAAAAAAA";
            String summary = "{\"environment\":\"SIT\"}";
            ManagedSourceOwnershipPort port = new ManagedSourceOwnershipPort(store, candidate, approval,
                    fixture.context, jobs, job, summary, Clock.fixed(NOW, ZoneOffset.UTC));
            port.beforeH2Commit = () -> job.request.caseIds = List.of("suite.CHANGED");
            JobSourceOwnershipHandoffCoordinator.Result result =
                    JobSourceOwnershipHandoffCoordinator.recordOwnership(
                            port, jobs, binding(candidate), job, summary, Set.of());
            assertEquals(JobSourceOwnershipHandoffCoordinator.Outcome.QUARANTINED, result.outcome());
            assertNull(jobs.get(JOB_ID));
            assertNull(jobs.replayJob("operator", "replay-operator", "JAAAAAAAAAAAAAAAA"));
        }
    }

    private void assertRejected(JobMutation mutate) throws Exception {
        Path root = temp.resolve("reject-" + System.nanoTime());
        Fixture fixture = fixture(root);
        var definition = runDefinition();
        var approval = approval(fixture, definition);
        ManagedSourcePromotionStore store = new ManagedSourcePromotionStore(root.resolve("store"));
        var candidate = promote(fixture, store, approval);
        ServerConfig config = config("reject-" + root.getFileName());
        try (JobStore jobs = new JobStore(config)) {
            Job job = job(config, definition);
            job.replayIntent = "replay-operator";
            job.rerunOfJobId = "JAAAAAAAAAAAAAAAA";
            mutate.apply(job);
            String summary = "{\"environment\":\"SIT\"}";
            ManagedSourceOwnershipPort port = new ManagedSourceOwnershipPort(store, candidate, approval,
                    fixture.context, jobs, job, summary, Clock.fixed(NOW, ZoneOffset.UTC));
            JobSourceOwnershipHandoffCoordinator.Result result =
                    JobSourceOwnershipHandoffCoordinator.recordOwnership(
                            port, jobs, binding(candidate), job, summary, Set.of());
            assertEquals(JobSourceOwnershipHandoffCoordinator.Outcome.QUARANTINED, result.outcome());
            assertNull(jobs.get(JOB_ID));
            assertNull(jobs.replayJob("operator", "replay-operator", "JAAAAAAAAAAAAAAAA"));
        }
    }

    @FunctionalInterface
    private interface JobMutation { void apply(Job job) throws Exception; }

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
