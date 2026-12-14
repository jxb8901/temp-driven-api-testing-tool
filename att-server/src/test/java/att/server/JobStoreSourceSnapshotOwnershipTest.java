package att.server;

import att.server.api.WorkerRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Uses only a temporary JobStore database; no ServerRuntime queue or Worker is created. */
@Timeout(value = 90, unit = TimeUnit.SECONDS)
class JobStoreSourceSnapshotOwnershipTest {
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
        System.out.println("[ci-test] JobStoreSourceSnapshotOwnershipTest PHASE " + phase);
        System.out.flush();
    }

    private static final String JOB_ID = "J0123456789ABCDEF";
    private static final String OTHER_JOB_ID = "J0000000000000003";
    private static final JobSourceSnapshotOwnership.FinalizedManagedSource SOURCE =
            new JobSourceSnapshotOwnership.FinalizedManagedSource("managed-tree-4f8d2", "c".repeat(64));

    @TempDir Path temp;

    @Test void queuedJobAndExactSourceBindingCommitTogetherAndSurviveRestart() throws Exception {
        reportPhase("before-config");
        ServerConfig config = config("handoff");
        reportPhase("after-config");
        JobSourceSnapshotOwnership.Binding expected = new JobSourceSnapshotOwnership.Binding(JOB_ID, SOURCE);

        reportPhase("before-first-store-open");
        try (JobStore store = new JobStore(config)) {
            reportPhase("first-store-open");
            store.insertWithSourceOwnership(job(config, JOB_ID), "{\"command\":\"run\"}", Set.of(), expected);
            reportPhase("inserted");
            assertEquals("QUEUED", store.get(JOB_ID).get("status"));
            assertEquals(new JobSourceSnapshotOwnership.Lookup(
                            JobSourceSnapshotOwnership.LookupState.BOUND, expected),
                    store.sourceOwnership(JOB_ID));
            reportPhase("first-read-complete");
            // Private ownership metadata is not added to the public Job view.
            assertFalse(store.get(JOB_ID).containsKey("sourceSnapshotOwnership"));
        }

        reportPhase("first-store-closed");
        // Reopening the H2 database models process restart before any queue dispatch.
        reportPhase("before-reopen");
        try (JobStore restored = new JobStore(config)) {
            reportPhase("reopened");
            assertEquals("QUEUED", restored.get(JOB_ID).get("status"));
            assertEquals(new JobSourceSnapshotOwnership.Lookup(
                            JobSourceSnapshotOwnership.LookupState.BOUND, expected),
                    restored.sourceOwnership(JOB_ID));
            reportPhase("reopen-reads-complete");
        }
    }

    @Test void failedInsertRollsBackTheJobAndItsOwnershipMetadataTogether() throws Exception {
        ServerConfig config = config("rollback");
        JobSourceSnapshotOwnership.Binding binding = new JobSourceSnapshotOwnership.Binding(JOB_ID, SOURCE);
        try (JobStore store = new JobStore(config)) {
            // Missing target id throws after the jobs INSERT but before commit, exercising transaction rollback.
            assertThrows(Exception.class, () -> store.insertWithSourceOwnership(job(config, JOB_ID), "{}",
                    Set.of(Map.of("type", "flow")), binding));
            assertNull(store.get(JOB_ID));
            assertEquals(JobSourceSnapshotOwnership.LookupState.JOB_ABSENT_CONFIRMED,
                    store.sourceOwnership(JOB_ID).state());
        }
    }

    @Test void legacyRowsAndConfirmedAbsenceDoNotBecomeValidOwnershipBindings() throws Exception {
        ServerConfig config = config("legacy");
        try (JobStore store = new JobStore(config)) {
            assertEquals(JobSourceSnapshotOwnership.LookupState.JOB_ABSENT_CONFIRMED,
                    store.sourceOwnership(JOB_ID).state());
            assertEquals(JobSourceSnapshotOwnership.ResultFinalization.UNKNOWN,
                    store.sourceResultFinalization(JOB_ID));
            store.insert(job(config, JOB_ID), "{\"command\":\"run\"}", Set.of());
            assertEquals(JobSourceSnapshotOwnership.LookupState.LEGACY_NO_BINDING,
                    store.sourceOwnership(JOB_ID).state());
        }
    }

    @Test void ownershipMetadataMustNameTheJobRowItWasStoredWith() throws Exception {
        ServerConfig config = config("mismatch");
        var wrongBinding = new JobSourceSnapshotOwnership.Binding(OTHER_JOB_ID, SOURCE);
        Job job = job(config, JOB_ID);
        String summary = "{}";
        String intentDigest = JobSourceSnapshotOwnership.admissionIntentDigest(job, summary);
        String enriched = JobSourceSnapshotOwnership.addBindingToRequestSummary(summary, wrongBinding, intentDigest);
        try (JobStore store = new JobStore(config)) {
            store.insert(job, enriched, Set.of());
            assertEquals(JobSourceSnapshotOwnership.LookupState.INVALID_METADATA,
                    store.sourceOwnership(JOB_ID).state());
        }
    }

    @Test void userVisibleJobHistoryDetailAndReplayProjectionsDoNotExposeThePrivateHandle() throws Exception {
        ServerConfig config = config("projection");
        String loadId = "J0000000000000004";
        try (JobStore store = new JobStore(config)) {
            var runBinding = new JobSourceSnapshotOwnership.Binding(JOB_ID, SOURCE);
            store.insertWithSourceOwnership(job(config, JOB_ID), "{\"command\":\"run\"}", Set.of(), runBinding);

            Job load = new Job(loadId, "load", "p", "alice", new WorkerRequest(),
                    new JobEvents(config.dataDir.resolve("jobs").resolve(loadId).resolve("events.jsonl"), 100));
            var loadBinding = new JobSourceSnapshotOwnership.Binding(loadId,
                    new JobSourceSnapshotOwnership.FinalizedManagedSource("managed-tree-load", "d".repeat(64)));
            store.insertWithSourceOwnership(load, "{\"scenario\":{\"name\":\"fixture\"}}", Set.of(), loadBinding);

            assertNoPrivateHandle(store.get(JOB_ID));
            assertNoPrivateHandle(store.list(20));
            assertNoPrivateHandle(store.listLoad(20, 0));
            Map<String,Object> jobsPage = store.queryJobs(JobQuery.parse(Map.of(), "alice"));
            assertNoPrivateHandle(jobsPage);
            assertNoPrivateHandle(store.executionSpec(JOB_ID));
        }
    }

    @Test void terminalOwnershipWaitsForPersistedArtifactAndLoadReportRecovery() throws Exception {
        ServerConfig config = config("recovery");
        String runId = JOB_ID;
        String loadId = "J0000000000000002";
        try (JobStore store = new JobStore(config)) {
            Job run = job(config, runId);
            var runBinding = new JobSourceSnapshotOwnership.Binding(runId, SOURCE);
            store.insertWithSourceOwnership(run, "{}", Set.of(), runBinding);
            run.status = "PASS";
            run.finishedAt = java.time.Instant.now();
            store.update(run);

            assertEquals(JobSourceSnapshotOwnership.ResultFinalization.PENDING,
                    store.sourceResultFinalization(runId));
            var pendingRun = JobSourceSnapshotOwnership.reconcile(runBinding,
                    new JobSourceSnapshotOwnership.Evidence(JobSourceSnapshotOwnership.AdmissionCommit.ACCEPTED,
                            JobSourceSnapshotOwnership.JobState.TERMINAL,
                            JobSourceSnapshotOwnership.ProcessState.QUIESCENT,
                            store.sourceResultFinalization(runId)));
            assertEquals(JobSourceSnapshotOwnership.Disposition.RETAIN, pendingRun.disposition());
            store.artifactRecoveryNeeded(runId, false);
            assertEquals(JobSourceSnapshotOwnership.ResultFinalization.COMPLETE,
                    store.sourceResultFinalization(runId));

            Job load = new Job(loadId, "load", "p", "alice", new WorkerRequest(),
                    new JobEvents(config.dataDir.resolve("jobs").resolve(loadId).resolve("events.jsonl"), 100));
            var loadBinding = new JobSourceSnapshotOwnership.Binding(loadId,
                    new JobSourceSnapshotOwnership.FinalizedManagedSource("managed-tree-load", "d".repeat(64)));
            store.insertWithSourceOwnership(load, "{}", Set.of(), loadBinding);
            load.status = "PASS";
            load.finishedAt = java.time.Instant.now();
            store.update(load);
            store.artifactRecoveryNeeded(loadId, false);
            store.markLoadReportPublicationPending(loadId);
            assertEquals(JobSourceSnapshotOwnership.ResultFinalization.PENDING,
                    store.sourceResultFinalization(loadId));
            store.completeLoadReportPublication(loadId, false);
            assertEquals(JobSourceSnapshotOwnership.ResultFinalization.COMPLETE,
                    store.sourceResultFinalization(loadId));
        }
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

    private Job job(ServerConfig config, String id) throws Exception {
        return new Job(id, "run", "p", "alice", new WorkerRequest(),
                new JobEvents(config.dataDir.resolve("jobs").resolve(id).resolve("events.jsonl"), 100));
    }

    private static void assertNoPrivateHandle(Object projection) {
        String serialized = String.valueOf(projection);
        assertFalse(serialized.contains(SOURCE.handle()));
        assertFalse(serialized.contains(SOURCE.sourceDigest()));
        assertFalse(serialized.contains("sourceSnapshotOwnership"));
        assertFalse(serialized.contains("admissionIntentDigest"));
    }
}
