package att.server;

import att.server.api.WorkerRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Tests the #450 coordinator and real temporary H2 adapter with a contract-only in-memory source port. */
class JobSourceOwnershipHandoffCoordinatorTest {
    private static final String JOB_ID = "J0123456789ABCDEF";
    private static final JobSourceSnapshotOwnership.FinalizedManagedSource SOURCE =
            new JobSourceSnapshotOwnership.FinalizedManagedSource("M0123456789abcdef0123456789abcdef", "c".repeat(64));
    private static final JobSourceSnapshotOwnership.Binding BINDING =
            new JobSourceSnapshotOwnership.Binding(JOB_ID, SOURCE);

    @TempDir Path temp;

    @Test void exactH2ProofAndExactSourceAcknowledgementProduceOnlyNonDispatchableResult() throws Exception {
        ServerConfig config = config("exact");
        TestSourcePort port = new TestSourcePort(BINDING, PortMode.ACKNOWLEDGE_EXACT);
        try (JobStore store = new JobStore(config)) {
            JobSourceOwnershipHandoffCoordinator.Result result =
                    JobSourceOwnershipHandoffCoordinator.recordOwnership(port, store, BINDING,
                            job(config, JOB_ID), "{}", Set.of());

            assertEquals(JobSourceOwnershipHandoffCoordinator.Outcome.ACKNOWLEDGED, result.outcome());
            assertEquals(BINDING, result.acknowledgedBinding());
            assertFalse(result.dispatchAuthorized());
            assertEquals(1, port.h2Callbacks);
            assertEquals(new JobSourceSnapshotOwnership.Lookup(JobSourceSnapshotOwnership.LookupState.BOUND, BINDING),
                    store.sourceOwnership(JOB_ID));
        }
    }

    @Test void exactExistingH2BindingIsIdempotentAcrossCoordinatorReentry() throws Exception {
        ServerConfig config = config("existing");
        TestSourcePort port = new TestSourcePort(BINDING, PortMode.ACKNOWLEDGE_EXACT);
        try (JobStore store = new JobStore(config)) {
            store.insertWithSourceOwnership(job(config, JOB_ID), "{}", Set.of(), BINDING);
            JobSourceOwnershipHandoffCoordinator.Result result =
                    JobSourceOwnershipHandoffCoordinator.recordOwnership(port, store, BINDING,
                            job(config, JOB_ID), "{}", Set.of());

            assertEquals(JobSourceOwnershipHandoffCoordinator.Outcome.ACKNOWLEDGED, result.outcome());
            assertFalse(result.dispatchAuthorized());
            assertEquals("QUEUED", store.get(JOB_ID).get("status"));
            assertEquals(new JobSourceSnapshotOwnership.Lookup(JobSourceSnapshotOwnership.LookupState.BOUND, BINDING),
                    store.sourceOwnership(JOB_ID));
        }
    }

    @Test void conflictingH2BindingIsNotRetargetedOrAcknowledged() throws Exception {
        ServerConfig config = config("conflict");
        var conflicting = new JobSourceSnapshotOwnership.Binding(JOB_ID,
                new JobSourceSnapshotOwnership.FinalizedManagedSource(
                        "Mfedcba9876543210fedcba9876543210", "d".repeat(64)));
        TestSourcePort port = new TestSourcePort(BINDING, PortMode.ACKNOWLEDGE_EXACT);
        try (JobStore store = new JobStore(config)) {
            store.insertWithSourceOwnership(job(config, JOB_ID), "{}", Set.of(), conflicting);
            JobSourceOwnershipHandoffCoordinator.Result result =
                    JobSourceOwnershipHandoffCoordinator.recordOwnership(port, store, BINDING,
                            job(config, JOB_ID), "{}", Set.of());

            assertEquals(JobSourceOwnershipHandoffCoordinator.Outcome.QUARANTINED, result.outcome());
            assertNull(result.acknowledgedBinding());
            assertFalse(result.dispatchAuthorized());
            assertEquals(new JobSourceSnapshotOwnership.Lookup(JobSourceSnapshotOwnership.LookupState.BOUND, conflicting),
                    store.sourceOwnership(JOB_ID));
        }
    }

    @Test void H2RollbackIsQuarantinedAndLeavesNoJobBinding() throws Exception {
        ServerConfig config = config("rollback");
        TestSourcePort port = new TestSourcePort(BINDING, PortMode.ACKNOWLEDGE_EXACT);
        try (JobStore store = new JobStore(config)) {
            JobSourceOwnershipHandoffCoordinator.Result result =
                    JobSourceOwnershipHandoffCoordinator.recordOwnership(port, store, BINDING,
                            job(config, JOB_ID), "{}", Set.of(Map.of("type", "flow")));

            assertEquals(JobSourceOwnershipHandoffCoordinator.Outcome.QUARANTINED, result.outcome());
            assertNull(result.acknowledgedBinding());
            assertFalse(result.dispatchAuthorized());
            assertEquals(JobSourceSnapshotOwnership.LookupState.JOB_ABSENT_CONFIRMED,
                    store.sourceOwnership(JOB_ID).state());
        }
    }

    @Test void postCommitSourceStoreUncertaintySuppressesFinalAcknowledgement() throws Exception {
        ServerConfig config = config("uncertain");
        TestSourcePort port = new TestSourcePort(BINDING, PortMode.UNKNOWN_AFTER_H2_PROOF);
        try (JobStore store = new JobStore(config)) {
            JobSourceOwnershipHandoffCoordinator.Result result =
                    JobSourceOwnershipHandoffCoordinator.recordOwnership(port, store, BINDING,
                            job(config, JOB_ID), "{}", Set.of());

            assertEquals(JobSourceOwnershipHandoffCoordinator.Outcome.UNVERIFIED, result.outcome());
            assertNull(result.acknowledgedBinding());
            assertFalse(result.dispatchAuthorized());
            assertEquals(new JobSourceSnapshotOwnership.Lookup(JobSourceSnapshotOwnership.LookupState.BOUND, BINDING),
                    store.sourceOwnership(JOB_ID));
        }
    }

    @Test void sourcePortCannotAcknowledgeAnotherPersistedBinding() throws Exception {
        ServerConfig config = config("wrong-ack");
        var wrongAcknowledgement = new JobSourceSnapshotOwnership.Binding(JOB_ID,
                new JobSourceSnapshotOwnership.FinalizedManagedSource(SOURCE.handle(), "e".repeat(64)));
        TestSourcePort port = new TestSourcePort(BINDING, PortMode.ACKNOWLEDGE_WRONG_BINDING,
                wrongAcknowledgement);
        try (JobStore store = new JobStore(config)) {
            JobSourceOwnershipHandoffCoordinator.Result result =
                    JobSourceOwnershipHandoffCoordinator.recordOwnership(port, store, BINDING,
                            job(config, JOB_ID), "{}", Set.of());

            assertEquals(JobSourceOwnershipHandoffCoordinator.Outcome.UNVERIFIED, result.outcome());
            assertNull(result.acknowledgedBinding());
            assertFalse(result.dispatchAuthorized());
            assertEquals(new JobSourceSnapshotOwnership.Lookup(JobSourceSnapshotOwnership.LookupState.BOUND, BINDING),
                    store.sourceOwnership(JOB_ID));
        }
    }

    @Test void swallowedRepeatH2CallbackCannotProduceFinalAcknowledgement() throws Exception {
        ServerConfig config = config("repeat-callback");
        TestSourcePort port = new TestSourcePort(BINDING, PortMode.SWALLOW_REPEAT_CALLBACK);
        try (JobStore store = new JobStore(config)) {
            JobSourceOwnershipHandoffCoordinator.Result result =
                    JobSourceOwnershipHandoffCoordinator.recordOwnership(port, store, BINDING,
                            job(config, JOB_ID), "{}", Set.of());

            assertEquals(JobSourceOwnershipHandoffCoordinator.Outcome.UNVERIFIED, result.outcome());
            assertNull(result.acknowledgedBinding());
            assertFalse(result.dispatchAuthorized());
            assertEquals(1, port.h2Callbacks);
            assertEquals(new JobSourceSnapshotOwnership.Lookup(JobSourceSnapshotOwnership.LookupState.BOUND, BINDING),
                    store.sourceOwnership(JOB_ID));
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

    /** Contract test double only: it has no manifest, filesystem, lease, or crash-durability model. */
    private static final class TestSourcePort implements JobSourceOwnershipHandoffCoordinator.SourceOwnershipPort {
        private final JobSourceSnapshotOwnership.Binding finalizedBinding;
        private final PortMode mode;
        private final JobSourceSnapshotOwnership.Binding wrongAcknowledgement;
        private int h2Callbacks;

        private TestSourcePort(JobSourceSnapshotOwnership.Binding finalizedBinding, PortMode mode) {
            this(finalizedBinding, mode, null);
        }

        private TestSourcePort(JobSourceSnapshotOwnership.Binding finalizedBinding, PortMode mode,
                JobSourceSnapshotOwnership.Binding wrongAcknowledgement) {
            this.finalizedBinding = finalizedBinding;
            this.mode = mode;
            this.wrongAcknowledgement = wrongAcknowledgement;
        }

        @Override public JobSourceOwnershipHandoffCoordinator.SourceAcknowledgement acknowledge(
                JobSourceSnapshotOwnership.Binding exactBinding,
                JobSourceOwnershipHandoffCoordinator.H2OwnershipCommit commitAndRead) {
            if (!finalizedBinding.equals(exactBinding))
                return new JobSourceOwnershipHandoffCoordinator.SourceAcknowledgement(
                        JobSourceOwnershipHandoffCoordinator.SourceAcknowledgementState.QUARANTINED,
                        null, "candidate identity mismatch");
            try {
                JobSourceSnapshotOwnership.Lookup proof = commitAndRead.commitAndRead(exactBinding);
                h2Callbacks++;
                if (proof.state() != JobSourceSnapshotOwnership.LookupState.BOUND
                        || !exactBinding.equals(proof.binding()))
                    return new JobSourceOwnershipHandoffCoordinator.SourceAcknowledgement(
                            JobSourceOwnershipHandoffCoordinator.SourceAcknowledgementState.QUARANTINED,
                            null, "H2 did not return the exact binding");
                if (mode == PortMode.SWALLOW_REPEAT_CALLBACK) {
                    try {
                        commitAndRead.commitAndRead(exactBinding);
                    } catch (IllegalStateException repeatedCallback) {
                        // Simulate a port that swallows its own duplicate-call failure.
                    }
                }
                if (mode == PortMode.UNKNOWN_AFTER_H2_PROOF)
                    return new JobSourceOwnershipHandoffCoordinator.SourceAcknowledgement(
                            JobSourceOwnershipHandoffCoordinator.SourceAcknowledgementState.UNKNOWN,
                            null, "simulated source-store acknowledgement write uncertainty");
                if (mode == PortMode.ACKNOWLEDGE_WRONG_BINDING)
                    return new JobSourceOwnershipHandoffCoordinator.SourceAcknowledgement(
                            JobSourceOwnershipHandoffCoordinator.SourceAcknowledgementState.ACKNOWLEDGED,
                            wrongAcknowledgement, "simulated source store returned wrong identity");
                return new JobSourceOwnershipHandoffCoordinator.SourceAcknowledgement(
                        JobSourceOwnershipHandoffCoordinator.SourceAcknowledgementState.ACKNOWLEDGED,
                        exactBinding, "contract test double acknowledged exact binding");
            } catch (Exception failure) {
                return new JobSourceOwnershipHandoffCoordinator.SourceAcknowledgement(
                        JobSourceOwnershipHandoffCoordinator.SourceAcknowledgementState.QUARANTINED,
                        null, "H2 operation failed: " + failure.getClass().getSimpleName());
            }
        }
    }

    private enum PortMode {
        ACKNOWLEDGE_EXACT, UNKNOWN_AFTER_H2_PROOF, ACKNOWLEDGE_WRONG_BINDING, SWALLOW_REPEAT_CALLBACK
    }
}
