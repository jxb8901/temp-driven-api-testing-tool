package att.server;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Approved compiled file-plan identity is bound to durable promotion/ownership, so a
 * substituted {@code file-plans.bin} is rejected even if a launch checksum is recomputed
 * from the substituted bytes.
 */
class ManagedSourceFilePlansOwnershipTest {
    private static final Instant NOW = Instant.parse("2026-12-11T23:00:00Z");
    private static final Instant EXPIRY = Instant.parse("2026-12-12T00:00:00Z");
    private static final String JOB_ID = "J0123456789ABCDEF";
    private static final List<String> PACKAGE_PATHS = List.of("templates/use.yaml", "tools/runner.sh");
    private static final List<String> CONFIG_PATHS = List.of("config.yaml");

    @TempDir Path temp;

    @Test void promotionRecordsApprovedPlanIdentityAndResolverReturnsDurableIdentity() throws Exception {
        Fixture fixture = fixture(temp.resolve("recorded"));
        var approval = approval(fixture);
        byte[] plans = approvedPlans(fixture);
        ManagedSourcePromotionStore store = new ManagedSourcePromotionStore(temp.resolve("recorded-store"));
        var candidate = promote(fixture, store, approval, plans);

        assertEquals(sha256(plans), candidate.filePlansSha256());
        assertEquals(plans.length, candidate.filePlansSize());
        var manifest = store.inspect(candidate.handle());
        assertTrue(manifest.filePlansIdentityRecorded());
        assertEquals(sha256(plans), manifest.filePlansSha256());
        assertEquals(plans.length, manifest.filePlansSize());
        ObjectNode persisted = (ObjectNode) ServerRuntime.JSON.readTree(Files.readAllBytes(
                temp.resolve("recorded-store").resolve("metadata").resolve(candidate.handle() + ".json")));
        assertEquals(ManagedSourcePromotionStore.MANIFEST_VERSION, persisted.path("schemaVersion").asText());
        assertEquals(sha256(plans), persisted.path("filePlansSha256").asText());
        assertEquals(plans.length, persisted.path("filePlansSize").asLong());

        String intentDigest = "d".repeat(64);
        var h2 = boundAfterFirstRead();
        store.acknowledgeOwnership(candidate, approval, fixture.context, intentDigest, fixedClock(), h2);
        var resolved = ManagedWorkerSourceResolver.resolve(
                store, ManagedWorkerSourceHandoff.from(candidate), approval, intentDigest, h2);
        assertEquals(sha256(plans), resolved.filePlansSha256());
        assertEquals(plans.length, resolved.filePlansSize());
        assertArrayEquals(plans, Files.readAllBytes(resolved.filePlansPath()));
        assertTrue(store.ownedTreeIntact(candidate.handle()));
    }

    @Test void prelaunchSubstitutionRejectedEvenWithRecomputedChecksum() throws Exception {
        Fixture fixture = fixture(temp.resolve("substituted"));
        var approval = approval(fixture);
        byte[] plans = approvedPlans(fixture);
        ManagedSourcePromotionStore store = new ManagedSourcePromotionStore(temp.resolve("substituted-store"));
        var candidate = promote(fixture, store, approval, plans);
        String intentDigest = "d".repeat(64);
        var h2 = boundAfterFirstRead();
        store.acknowledgeOwnership(candidate, approval, fixture.context, intentDigest, fixedClock(), h2);

        // Attacker swaps the payload and recomputes a matching launch checksum from it.
        byte[] substituted = plans.clone();
        substituted[substituted.length - 1] ^= 0x01;
        String recomputedChecksum = sha256(substituted);
        assertFalse(recomputedChecksum.equals(candidate.filePlansSha256()));
        Path ownedPlans = store.ownedManagedTree(candidate.handle()).resolve("file-plans.bin");
        Files.write(ownedPlans, substituted);

        assertFalse(store.ownedTreeIntact(candidate.handle()));
        IOException failure = assertThrows(IOException.class, () -> ManagedWorkerSourceResolver.resolve(
                store, ManagedWorkerSourceHandoff.from(candidate), approval, intentDigest, h2));
        assertTrue(failure.getMessage().contains("file plans"), failure.getMessage());

        // Presenting the recomputed checksum as the handoff identity is also rejected:
        // it does not match the durable manifest/binding identity.
        var forgedHandoff = new ManagedWorkerSourceHandoff(candidate.jobId(), candidate.handle(),
                candidate.sourceDigest(), recomputedChecksum, substituted.length);
        assertThrows(IOException.class, () -> ManagedWorkerSourceResolver.resolve(
                store, forgedHandoff, approval, intentDigest, h2));
        Path output = Files.createDirectories(temp.resolve("substituted-output"));
        var request = new att.server.api.WorkerRequest();
        request.jobId = candidate.jobId();
        // For managed v3 the execution revision is the approved mounted source digest.
        request.setExpectedExecutionRevisionDigest(candidate.sourceDigest());
        assertThrows(IOException.class, () -> ManagedWorkerSourceResolver.prepareDispatch(
                store, ManagedWorkerSourceHandoff.from(candidate), approval, intentDigest, h2,
                request, List.of("/bin/echo"), output));
    }

    @Test void frozenApprovalRetainsOnlyResolvedCasesAndRejectsConflictingScope() throws Exception {
        Fixture fixture = fixture(temp.resolve("scope"));
        var config = config("scope");
        var input = ServerRuntime.JSON.createObjectNode();
        input.put("environment", "SIT").put("all", true).put("config", "/temporary/config.yaml");
        input.putArray("caseIds").add("suite.C1");
        var definition = ServerRuntime.frozenCaseDefinition(input, "pkg", false);
        input.withArray("caseIds").add("suite.C2");
        var expected = runDefinition();
        expected.put("environment", "SIT").putObject("options").put("debug", false);
        assertEquals(expected, definition);
        var approvedJob = job(config, definition);
        var approvedIdentity = approval(fixture, definition);
        approvedJob.request.safeTextSources = List.of("scripts/**/*.yaml");
        approvedJob.request.externalTextSources = List.of("tools/runner.sh");
        approvedJob.request.externalSourceRoots = List.of("tools");
        approvedJob.request.maxSourceBytes = 1024;
        approvedJob.request.maxResponseBytes = 2048;
        approvedJob.request.sourceBrowsingEnabled = true;
        approvedJob.request.sourceBrowsingPolicy = "allowlisted";
        approvedJob.request.sourceDenyGlobs = List.of("**/secrets/**");
        approvedJob.request.redactionEnabled = true;
        approvedJob.request.sensitivePaths = List.of("password");
        approvedJob.request.sensitiveFieldPatterns = List.of("(?i).*token.*");
        assertTrue(ApprovedExecutionRequest.mismatchedFields(approvedJob, approvedIdentity).isEmpty());
        assertTrue(ApprovedExecutionRequest.matches(approvedJob, approvedIdentity));
        approvedJob.request.caseIds = List.of("suite.C2");
        assertTrue(ApprovedExecutionRequest.mismatchedFields(approvedJob, approvedIdentity).contains("caseIds"),
                "Safe mismatch diagnostics name the changed semantic field without exposing its value");
        for (String field : List.of("environment", "packageId")) {
            var conflict = definition.deepCopy().put(field, "other");
            assertFalse(ApprovedExecutionRequest.matches(job(config, conflict), approval(fixture, conflict)));
        }
    }

    @Test void manualCaseRunBuildsOwnedPathRequestOnlyAfterDurableAcknowledgement() throws Exception {
        Fixture fixture = fixture(temp.resolve("manual-run"));
        var input = ServerRuntime.JSON.createObjectNode();
        input.put("environment", "SIT").put("all", true);
        input.putArray("caseIds").add("suite.C1");
        var definition = ServerRuntime.frozenCaseDefinition(input, "pkg", false);
        var approval = approval(fixture, definition);
        byte[] plans = approvedPlans(fixture);
        var store = new ManagedSourcePromotionStore(temp.resolve("manual-store"));
        var candidate = promote(fixture, store, approval, plans);
        ServerConfig config = config("manual");
        try (JobStore jobs = new JobStore(config)) {
            Job job = job(config, definition);
            String summary = "{\"environment\":\"SIT\"}";
            var port = new ManagedSourceOwnershipPort(store, candidate, approval, fixture.context,
                    jobs, job, summary, fixedClock());
            assertThrows(IOException.class, port::ownedCaseRunRequest);
            var result = JobSourceOwnershipHandoffCoordinator.recordOwnership(
                    port, jobs, binding(candidate), job, summary, Set.of());
            assertEquals(JobSourceOwnershipHandoffCoordinator.Outcome.ACKNOWLEDGED, result.outcome());
            Files.writeString(fixture.packageRoot.resolve("templates/use.yaml"), "name: updated\n");
            var wire = port.ownedCaseRunRequest();
            assertEquals("att-worker/v3", wire.protocolVersion);
            assertEquals(JOB_ID, wire.jobId);
            assertEquals(List.of("suite.C1"), wire.caseIds);
            assertEquals(store.ownedManagedTree(candidate.handle()).resolve("package").toRealPath().toString(), wire.packageRoot);
            assertEquals(store.ownedManagedTree(candidate.handle()).resolve("config/config.yaml").toRealPath().toString(), wire.config);
            assertEquals(job.request.outputDirectory, wire.outputDirectory);
            assertEquals(candidate.handle(), wire.managedSourceHandle);
            assertEquals(approval.sourceDigest(), wire.managedSourceDigest);
            assertEquals(sha256(plans), wire.managedFilePlansSha256);
            assertEquals(approval.sourceDigest(), wire.expectedExecutionRevisionDigest);
            assertEquals(approval.workerSchemaRegistryDigest(), wire.expectedSchemaRegistryDigest);
            assertNull(wire.sourceSnapshotArchivePath);
            assertNull(job.request.managedSourceHandle);
            assertFalse(JobSourceDispatchFence.mayStartWorker(jobs, store, JOB_ID));
            job.request.caseIds = List.of("suite.C2");
            assertThrows(IOException.class, port::ownedCaseRunRequest);
        }
    }

    @Test void recoveryVerifiesPlanIdentityAndQuarantinesSubstitutedPlans() throws Exception {
        Fixture fixture = fixture(temp.resolve("recovery"));
        var definition = runDefinition();
        var approval = approval(fixture, definition);
        byte[] plans = approvedPlans(fixture);
        ManagedSourcePromotionStore store = new ManagedSourcePromotionStore(temp.resolve("recovery-store"));
        var candidate = promote(fixture, store, approval, plans);
        ServerConfig config = config("recovery");
        try (JobStore jobs = new JobStore(config)) {
            Job job = job(config, definition);
            String summary = "{\"environment\":\"SIT\"}";
            ManagedSourceOwnershipPort lost = new ManagedSourceOwnershipPort(store, candidate, approval,
                    fixture.context, jobs, job, summary, fixedClock(), true);
            JobSourceOwnershipHandoffCoordinator.recordOwnership(
                    lost, jobs, binding(candidate), job, summary, Set.of());
            assertEquals(ManagedSourcePromotionStore.State.PENDING_DB,
                    store.inspect(candidate.handle()).state());
            // The durable H2 binding carries the same plan identity as the manifest.
            var persisted = jobs.sourceOwnership(JOB_ID).binding();
            assertEquals(candidate.filePlansSha256(), persisted.source().filePlansSha256());
            assertEquals(candidate.filePlansSize(), persisted.source().filePlansSize());

            store.reconcileStartup(new ManagedSourceStartupOwnership(jobs));
            assertEquals(ManagedSourcePromotionStore.State.OWNED, store.inspect(candidate.handle()).state());
            assertTrue(JobSourceDispatchFence.ownershipRecorded(jobs, store, JOB_ID));

            byte[] substituted = plans.clone();
            substituted[0] ^= 0x01;
            Files.write(store.ownedManagedTree(candidate.handle()).resolve("file-plans.bin"), substituted);
            assertFalse(JobSourceDispatchFence.ownershipRecorded(jobs, store, JOB_ID));
            store.reconcileStartup(new ManagedSourceStartupOwnership(jobs));
            assertEquals(ManagedSourcePromotionStore.State.QUARANTINED,
                    store.inspect(candidate.handle()).state());
            assertFalse(JobSourceDispatchFence.mayStartWorker(jobs, store, JOB_ID));
        }
    }

    @Test void legacyManifestWithoutPlanIdentityFailsClosedButIsRetained() throws Exception {
        Fixture fixture = fixture(temp.resolve("legacy"));
        var approval = approval(fixture);
        Path storeRoot = temp.resolve("legacy-store");
        ManagedSourcePromotionStore store = new ManagedSourcePromotionStore(storeRoot);
        var candidate = promote(fixture, store, approval, approvedPlans(fixture));
        Path manifestPath = storeRoot.resolve("metadata").resolve(candidate.handle() + ".json");
        ObjectNode legacy = (ObjectNode) ServerRuntime.JSON.readTree(Files.readAllBytes(manifestPath));
        legacy.put("schemaVersion", "att-managed-source-promotion/v2");
        legacy.remove("filePlansIdentityRecorded");
        legacy.remove("filePlansSha256");
        legacy.remove("filePlansSize");
        Files.write(manifestPath, ServerRuntime.JSON.writeValueAsBytes(legacy));

        var inspected = store.inspect(candidate.handle());
        assertFalse(inspected.filePlansIdentityRecorded());
        assertNull(inspected.filePlansSha256());
        assertFalse(store.ownedTreeIntact(candidate.handle()));
        IOException failure = assertThrows(IOException.class, () -> store.acknowledgeOwnership(
                candidate, approval, fixture.context, "d".repeat(64), fixedClock(), boundAfterFirstRead()));
        assertTrue(failure.getMessage().contains("file-plan identity"), failure.getMessage());
        // Retention/quarantine of legacy data remains possible; it is never dispatched.
        store.quarantine(candidate);
        assertEquals(ManagedSourcePromotionStore.State.QUARANTINED,
                store.inspect(candidate.handle()).state());
        assertTrue(Files.isDirectory(storeRoot.resolve("managed").resolve(candidate.handle())));
    }

    @Test void absentPlansAreRecordedAndAnAddedPayloadIsRejected() throws Exception {
        Fixture fixture = fixture(temp.resolve("absent"));
        var approval = approval(fixture);
        ManagedSourcePromotionStore store = new ManagedSourcePromotionStore(temp.resolve("absent-store"));
        var candidate = promote(fixture, store, approval, null);
        assertNull(candidate.filePlansSha256());
        assertEquals(-1L, candidate.filePlansSize());
        assertTrue(store.inspect(candidate.handle()).filePlansIdentityRecorded());

        String intentDigest = "d".repeat(64);
        var h2 = boundAfterFirstRead();
        store.acknowledgeOwnership(candidate, approval, fixture.context, intentDigest, fixedClock(), h2);
        var resolved = ManagedWorkerSourceResolver.resolve(
                store, ManagedWorkerSourceHandoff.from(candidate), approval, intentDigest, h2);
        assertNull(resolved.filePlansPath());
        assertNull(resolved.filePlansSha256());

        Files.write(store.ownedManagedTree(candidate.handle()).resolve("file-plans.bin"),
                approvedPlans(fixture));
        assertFalse(store.ownedTreeIntact(candidate.handle()));
        assertThrows(IOException.class, () -> ManagedWorkerSourceResolver.resolve(
                store, ManagedWorkerSourceHandoff.from(candidate), approval, intentDigest, h2));
    }

    @Test void bindingPersistenceRoundTripsPlanIdentityAndLegacyBindingIsUnknown() throws Exception {
        String plansDigest = "e".repeat(64);
        var binding = new JobSourceSnapshotOwnership.Binding(JOB_ID,
                new JobSourceSnapshotOwnership.FinalizedManagedSource(
                        "M" + "a".repeat(32), "c".repeat(64), plansDigest, 42L));
        String summary = JobSourceSnapshotOwnership.addBindingToRequestSummary(
                "{\"environment\":\"SIT\"}", binding, "d".repeat(64));
        var lookup = JobSourceSnapshotOwnership.fromRequestSummary(summary);
        assertEquals(JobSourceSnapshotOwnership.LookupState.BOUND, lookup.state());
        assertEquals(binding, lookup.binding());
        assertTrue(lookup.binding().source().filePlansIdentityKnown());

        String legacySummary = "{\"sourceSnapshotOwnership\":{"
                + "\"schemaVersion\":\"att-job-source-snapshot/v2\",\"jobId\":\"" + JOB_ID + "\","
                + "\"handle\":\"M" + "a".repeat(32) + "\",\"sourceDigest\":\"" + "c".repeat(64) + "\","
                + "\"admissionIntentDigest\":\"" + "d".repeat(64) + "\"}}";
        var legacy = JobSourceSnapshotOwnership.fromRequestSummary(legacySummary);
        assertEquals(JobSourceSnapshotOwnership.LookupState.BOUND, legacy.state());
        assertFalse(legacy.binding().source().filePlansIdentityKnown(),
                "A legacy binding must not be read as absent plans");
        assertFalse(legacy.binding().equals(binding));
    }

    private static byte[] approvedPlans(Fixture fixture) throws Exception {
        return att.template.FileExpressionResolver.FileExpressionSnapshot.empty(fixture.packageRoot)
                .encodeApprovedReferences();
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static JobSourceSnapshotOwnership.Binding binding(
            ManagedSourcePromotionStore.FinalizedCandidate candidate) {
        return new JobSourceSnapshotOwnership.Binding(candidate.jobId(),
                new JobSourceSnapshotOwnership.FinalizedManagedSource(candidate.handle(),
                        candidate.sourceDigest(), candidate.filePlansSha256(), candidate.filePlansSize()));
    }

    private ManagedSourcePromotionStore.FinalizedCandidate promote(Fixture fixture,
            ManagedSourcePromotionStore store, LiveSourceIdentity.ValidatedExecutionIdentity approval,
            byte[] plans) throws Exception {
        try (JobSourceClosureStore.StagedSourceTrees staged =
                     JobSourceClosureStore.stageApprovedSourceForVerification(
                             approval, fixture.context, store.stagingParent(), plans, fixedClock())) {
            return store.promote(JOB_ID, staged, approval, fixture.context, fixedClock());
        }
    }

    private static ManagedSourcePromotionStore.DurableOwnershipPort boundAfterFirstRead() {
        AtomicInteger readCalls = new AtomicInteger();
        return new ManagedSourcePromotionStore.DurableOwnershipPort() {
            @Override public ManagedSourcePromotionStore.DurableOwnershipLookup lookup(
                    ManagedSourcePromotionStore.OwnershipIntent intent) {
                if (readCalls.getAndIncrement() == 0)
                    return new ManagedSourcePromotionStore.DurableOwnershipLookup(
                            ManagedSourcePromotionStore.DurableOwnershipState.ABSENT_CONFIRMED, null);
                return boundLookup(intent);
            }
            @Override public ManagedSourcePromotionStore.DurableOwnershipLookup commitIfAbsentAndReadBound(
                    ManagedSourcePromotionStore.OwnershipIntent intent) {
                return boundLookup(intent);
            }
        };
    }

    private static ManagedSourcePromotionStore.DurableOwnershipLookup boundLookup(
            ManagedSourcePromotionStore.OwnershipIntent intent) {
        return new ManagedSourcePromotionStore.DurableOwnershipLookup(
                ManagedSourcePromotionStore.DurableOwnershipState.BOUND,
                new ManagedSourcePromotionStore.DurableOwnershipProof(intent.jobId(), intent.handle(),
                        intent.sourceDigest(), intent.admissionIntentDigest(), intent.executionFingerprint(),
                        intent.definitionDigest(), intent.filePlansSha256(), intent.filePlansSize()));
    }

    private Fixture fixture(Path root) throws IOException {
        Path packageRoot = Files.createDirectories(root.resolve("package"));
        Files.createDirectories(packageRoot.resolve("templates"));
        Files.writeString(packageRoot.resolve("templates/use.yaml"), "name: approved\n");
        Files.createDirectories(packageRoot.resolve("tools"));
        Files.writeString(packageRoot.resolve("tools/runner.sh"), "#!/bin/sh\nexit 0\n");
        Path configRoot = Files.createDirectories(root.resolve("config"));
        Path config = configRoot.resolve("config.yaml");
        Files.writeString(config, "schemaVersion: att-runtime/v1\nenvironment: SIT\n");
        ResolvedLiveSourceContext context = new ResolvedLiveSourceContext("pkg", packageRoot, "registry-1", 9,
                configRoot, config, "SIT", null, "4.7.0", "commit-a", "b".repeat(64));
        return new Fixture(packageRoot, context);
    }

    private LiveSourceIdentity.ValidatedExecutionIdentity approval(Fixture fixture) throws IOException {
        ObjectNode definition = ServerRuntime.JSON.createObjectNode();
        definition.put("command", "RUN");
        return approval(fixture, definition);
    }

    private LiveSourceIdentity.ValidatedExecutionIdentity approval(Fixture fixture, ObjectNode definition)
            throws IOException {
        String digest = LiveSourceIdentity.sourceDigest(fixture.context, PACKAGE_PATHS, CONFIG_PATHS);
        return LiveSourceIdentity.bind(fixture.context, "operator", definition, EXPIRY,
                PACKAGE_PATHS, CONFIG_PATHS, digest, digest);
    }

    private Job job(ServerConfig config, ObjectNode definition) throws Exception {
        var request = new att.server.api.WorkerRequest();
        request.command = "run";
        request.environment = "SIT";
        request.caseIds = List.of("suite.C1");
        Path output=config.dataDir.resolve("jobs").resolve(JOB_ID).resolve("output");
        Files.createDirectories(output);
        request.outputDirectory=output.toRealPath().toString();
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

    private static ObjectNode runDefinition() {
        var definition = ServerRuntime.JSON.createObjectNode();
        definition.put("schemaVersion", RunDefinition.VERSION);
        definition.put("executionType", "run");
        definition.put("packageId", "pkg");
        definition.putObject("selection").putArray("caseIds").add("suite.C1");
        return definition;
    }

    private static Clock fixedClock() { return Clock.fixed(NOW, ZoneOffset.UTC); }

    private record Fixture(Path packageRoot, ResolvedLiveSourceContext context) { }
}
