package att.server;

import java.nio.file.Path;

/** Child-process probe for JobStore persistence across a real JVM restart. */
public final class JobStoreSourceSnapshotRestartProbe {
    private static final String JOB_ID = "J0123456789ABCDEF";
    private static final JobSourceSnapshotOwnership.FinalizedManagedSource SOURCE =
            new JobSourceSnapshotOwnership.FinalizedManagedSource(
                    "managed-tree-4f8d2", "c".repeat(64));

    private JobStoreSourceSnapshotRestartProbe() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("Expected a phase and Server config path");
        reportPhase("before-config");
        ServerConfig config = ServerConfig.load(Path.of(args[1]));
        reportPhase("after-config");
        try (RestartProbeThreadDump ignored = RestartProbeThreadDump.after("JobStore " + args[0])) {
            switch (args[0]) {
                case "write" -> writeAndVerifyInitialState(config);
                case "verify" -> verifyRestartedState(config);
                default -> throw new IllegalArgumentException("Unknown probe phase: " + args[0]);
            }
        }
    }

    private static void writeAndVerifyInitialState(ServerConfig config) throws Exception {
        JobSourceSnapshotOwnership.Binding expected =
                new JobSourceSnapshotOwnership.Binding(JOB_ID, SOURCE);
        reportPhase("before-store-open");
        try (JobStore store = new JobStore(config)) {
            reportPhase("store-open");
            store.insertWithSourceOwnership(job(config, JOB_ID),
                    "{\"command\":\"run\"}", java.util.Set.of(), expected);
            if (!"QUEUED".equals(store.get(JOB_ID).get("status")))
                throw new IllegalStateException("Inserted Job did not remain QUEUED");
            var ownership = store.sourceOwnership(JOB_ID);
            if (ownership.state() != JobSourceSnapshotOwnership.LookupState.BOUND
                    || !expected.equals(ownership.binding()))
                throw new IllegalStateException("Inserted source ownership binding did not match");
            if (store.get(JOB_ID).containsKey("sourceSnapshotOwnership"))
                throw new IllegalStateException("Private source ownership leaked into the public Job view");
        }
        JobStoreRestartTestSupport.shutdown(config);
        reportPhase("store-closed");
    }

    private static void verifyRestartedState(ServerConfig config) throws Exception {
        JobSourceSnapshotOwnership.Binding expected =
                new JobSourceSnapshotOwnership.Binding(JOB_ID, SOURCE);
        reportPhase("before-store-open");
        try (JobStore store = new JobStore(config)) {
            reportPhase("store-open");
            if (!"QUEUED".equals(store.get(JOB_ID).get("status")))
                throw new IllegalStateException("Restarted Job did not remain QUEUED");
            var ownership = store.sourceOwnership(JOB_ID);
            if (ownership.state() != JobSourceSnapshotOwnership.LookupState.BOUND
                    || !expected.equals(ownership.binding()))
                throw new IllegalStateException("Restarted source ownership binding did not match");
            if (store.get(JOB_ID).containsKey("sourceSnapshotOwnership"))
                throw new IllegalStateException("Private source ownership leaked into the public Job view");
        }
        JobStoreRestartTestSupport.shutdown(config);
        reportPhase("store-closed");
    }

    private static void reportPhase(String phase) {
        System.out.println("[restart-probe] JobStore " + phase);
        System.out.flush();
    }

    private static Job job(ServerConfig config, String id) throws Exception {
        return new Job(id, "run", "p", "alice", new att.server.api.WorkerRequest(),
                new JobEvents(config.dataDir.resolve("jobs").resolve(id).resolve("events.jsonl"), 100));
    }
}
