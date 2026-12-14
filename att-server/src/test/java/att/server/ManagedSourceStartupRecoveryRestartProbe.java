package att.server;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

/** Child-process setup and recovery for a real managed-source Server restart. */
public final class ManagedSourceStartupRecoveryRestartProbe {
    private static final Instant NOW = Instant.parse("2026-12-11T23:00:00Z");
    private static final Instant EXPIRY = Instant.parse("2026-12-12T00:00:00Z");
    private static final String JOB_ID = "J0123456789ABCDEF";
    private static final List<String> PACKAGE_PATHS = List.of("templates/use.yaml", "tools/runner.sh");
    private static final List<String> CONFIG_PATHS = List.of("config.yaml");

    private ManagedSourceStartupRecoveryRestartProbe() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 4) throw new IllegalArgumentException("Expected phase, config, source root, and libs");
        reportPhase("before-config");
        ServerConfig config = ServerConfig.load(Path.of(args[1]));
        reportPhase("after-config");
        Path fixtureRoot = Path.of(args[2]);
        Path libs = Path.of(args[3]);
        try (RestartProbeThreadDump ignored = RestartProbeThreadDump.after("ManagedSource " + args[0])) {
            switch (args[0]) {
                case "write" -> writeOwnedQueuedJob(config, fixtureRoot);
                case "verify" -> verifyServerRecovery(config, libs);
                default -> throw new IllegalArgumentException("Unknown probe phase: " + args[0]);
            }
        }
    }

    private static void writeOwnedQueuedJob(ServerConfig config, Path fixtureRoot) throws Exception {
        reportPhase("before-source-setup");
        ResolvedLiveSourceContext context = fixture(fixtureRoot);
        var definition = runDefinition();
        String digest = LiveSourceIdentity.sourceDigest(context, PACKAGE_PATHS, CONFIG_PATHS);
        var approval = LiveSourceIdentity.bind(context, "operator", definition, EXPIRY,
                PACKAGE_PATHS, CONFIG_PATHS, digest, digest);
        ManagedSourcePromotionStore sources = new ManagedSourcePromotionStore(
                config.dataDir.resolve("managed-sources"));
        ManagedSourcePromotionStore.FinalizedCandidate candidate;
        try (JobSourceClosureStore.StagedSourceTrees staged =
                     JobSourceClosureStore.stageApprovedSourceForVerification(
                             approval, context, sources.stagingParent(), Clock.fixed(NOW, ZoneOffset.UTC))) {
            candidate = sources.promote(JOB_ID, staged, approval, context, Clock.fixed(NOW, ZoneOffset.UTC));
        }

        Job job = job(config, definition);
        String summary = "{\"environment\":\"SIT\"}";
        reportPhase("before-store-open");
        try (JobStore jobs = new JobStore(config)) {
            reportPhase("store-open");
            ManagedSourceOwnershipPort lostAcknowledgement = new ManagedSourceOwnershipPort(
                    sources, candidate, approval, context, jobs, job, summary,
                    Clock.fixed(NOW, ZoneOffset.UTC), true);
            JobSourceOwnershipHandoffCoordinator.recordOwnership(
                    lostAcknowledgement, jobs, binding(candidate), job, summary, Set.of());
            if (JobSourceDispatchFence.mayStartWorker(jobs, sources, JOB_ID))
                throw new IllegalStateException("Unacknowledged managed ownership allowed a Worker to start");
        }
        JobStoreRestartTestSupport.shutdown(config);
        reportPhase("writer-store-closed");
    }

    private static void verifyServerRecovery(ServerConfig config, Path libs) throws Exception {
        reportPhase("before-server-runtime");
        try (ServerRuntime runtime = new ServerRuntime(config, libs.toString())) {
            reportPhase("server-runtime-open");
            if (!"ERROR".equals(runtime.store.get(JOB_ID).get("status")))
                throw new IllegalStateException("Restart did not fail the queued Job closed");
            var ownership = runtime.store.sourceOwnership(JOB_ID);
            if (ownership.state() != JobSourceSnapshotOwnership.LookupState.BOUND
                    || ownership.binding() == null
                    || !runtime.managedSourceOwnershipRecorded(JOB_ID))
                throw new IllegalStateException("Restarted Server did not recover exact durable ownership");
            if (new ManagedSourcePromotionStore(config.dataDir.resolve("managed-sources"))
                    .inspect(ownership.binding().source().handle()).state()
                    != ManagedSourcePromotionStore.State.OWNED)
                throw new IllegalStateException("Restarted Server did not retain the owned source tree");
            if (runtime.managedSourceMayDispatch(JOB_ID))
                throw new IllegalStateException("Restarted Server allowed the queued Job to dispatch");
        }
        JobStoreRestartTestSupport.shutdown(config);
        reportPhase("server-runtime-closed");
    }

    private static void reportPhase(String phase) {
        System.out.println("[restart-probe] ManagedSource " + phase);
        System.out.flush();
    }

    private static ResolvedLiveSourceContext fixture(Path root) throws Exception {
        Path packageRoot = Files.createDirectories(root.resolve("package"));
        Files.createDirectories(packageRoot.resolve("templates"));
        Files.writeString(packageRoot.resolve("templates/use.yaml"), "name: approved\n");
        Files.createDirectories(packageRoot.resolve("tools"));
        Files.writeString(packageRoot.resolve("tools/runner.sh"), "#!/bin/sh\nexit 0\n");
        Path configRoot = Files.createDirectories(root.resolve("config"));
        Path sourceConfig = configRoot.resolve("config.yaml");
        Files.writeString(sourceConfig, "schemaVersion: att-runtime/v1\nenvironment: SIT\n");
        return new ResolvedLiveSourceContext("pkg", packageRoot, "registry-1", 9,
                configRoot, sourceConfig, "SIT", null, "4.7.0", "commit-a", "schema-a");
    }

    private static com.fasterxml.jackson.databind.node.ObjectNode runDefinition() {
        var definition = ServerRuntime.JSON.createObjectNode();
        definition.put("schemaVersion", RunDefinition.VERSION);
        definition.put("executionType", "run");
        definition.put("packageId", "pkg");
        definition.putObject("selection").putArray("caseIds").add("suite.C1");
        return definition;
    }

    private static JobSourceSnapshotOwnership.Binding binding(
            ManagedSourcePromotionStore.FinalizedCandidate candidate) {
        return new JobSourceSnapshotOwnership.Binding(candidate.jobId(),
                new JobSourceSnapshotOwnership.FinalizedManagedSource(candidate.handle(), candidate.sourceDigest(),
                        candidate.filePlansSha256(), candidate.filePlansSize()));
    }

    private static Job job(ServerConfig config,
                           com.fasterxml.jackson.databind.node.ObjectNode definition) throws Exception {
        var request = new att.server.api.WorkerRequest();
        request.command = "run";
        request.environment = "SIT";
        request.caseIds = List.of("suite.C1");
        Job job = new Job(JOB_ID, "run", "pkg", "operator", request,
                new JobEvents(config.dataDir.resolve("jobs").resolve(JOB_ID).resolve("events.jsonl"), 100));
        job.executionSpec = new JobExecutionSpec(definition, "a".repeat(64), null).json();
        return job;
    }
}
