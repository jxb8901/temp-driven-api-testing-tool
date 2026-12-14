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
import java.util.LinkedHashSet;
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
        Path configFile = temp.resolve("handoff-server.yaml");
        reportPhase("after-config");

        // Each phase is a distinct JVM. The writer process must exit before the reader opens
        // the file database so H2 releases its process lock just as it would on a server restart.
        reportPhase("before-initial-store-process");
        runRestartProbe("write", configFile);
        reportPhase("initial-store-process-complete");
        reportPhase("before-restart-read-process");
        runRestartProbe("verify", configFile);
        reportPhase("restart-read-process-complete");
    }

    private static void runRestartProbe(String phase, Path configFile) throws Exception {
        String classPath = restartProbeClassPath();
        Path javaBinary = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("win")
                        ? "java.exe" : "java");
        Path logFile = configFile.resolveSibling(configFile.getFileName() + "." + phase + ".probe.log");
        Process probe = new ProcessBuilder(javaBinary.toString(), "-cp", classPath,
                JobStoreSourceSnapshotRestartProbe.class.getName(), phase, configFile.toString())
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
            assertTrue(exited, phase + " store probe did not exit within 30 seconds");
            assertEquals(0, probe.exitValue(), phase + " store probe failed");
        } finally {
            if (probe.isAlive()) probe.destroyForcibly();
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

    private static String restartProbeClassPath() throws Exception {
        LinkedHashSet<String> entries = new LinkedHashSet<>();
        addClassPath(entries, System.getProperty("surefire.test.class.path"));
        addClassPath(entries, System.getProperty("java.class.path"));
        addCodeSource(entries, JobStoreSourceSnapshotOwnershipTest.class);
        addCodeSource(entries, JobStore.class);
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

    private static void assertNoPrivateHandle(Object projection) {
        String serialized = String.valueOf(projection);
        assertFalse(serialized.contains(SOURCE.handle()));
        assertFalse(serialized.contains(SOURCE.sourceDigest()));
        assertFalse(serialized.contains("sourceSnapshotOwnership"));
        assertFalse(serialized.contains("admissionIntentDigest"));
    }
}
