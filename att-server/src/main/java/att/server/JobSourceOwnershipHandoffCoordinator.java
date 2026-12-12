package att.server;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Uncalled #450 coordinator core. Its source-store port is a narrow boundary over the existing
 * Job binding; it does not define a manifest format, manifest states, queue API, or deletion policy.
 */
final class JobSourceOwnershipHandoffCoordinator {
    enum SourceAcknowledgementState { ACKNOWLEDGED, QUARANTINED, UNKNOWN }

    /** Transient result only; it is not persisted metadata or a runnable token. */
    record SourceAcknowledgement(SourceAcknowledgementState state,
                                 JobSourceSnapshotOwnership.Binding binding, String diagnostic) {
        SourceAcknowledgement {
            Objects.requireNonNull(state, "source acknowledgement state is required");
            if ((state == SourceAcknowledgementState.ACKNOWLEDGED) != (binding != null))
                throw new IllegalArgumentException("Only a final source-store acknowledgement carries a binding");
        }
    }

    /**
     * Implement this with the authoritative managed-source store. Before invoking the H2 callback,
     * it must verify that the exact Job ID, opaque handle, and #449 logical sourceDigest identify
     * the already durable candidate eligible for ownership transfer. It must acquire its canonical
     * root JVM mutex and OS file lock before H2 and hold both through the final durable OWNED write.
     *
     * Return ACKNOWLEDGED only after the callback returned the exact BOUND H2 identity and the
     * source-store acknowledgement was committed and fsynced. On H2 uncertainty, mismatch, an
     * unknown commit, or acknowledgement-write failure, retain/quarantine and return QUARANTINED
     * or UNKNOWN. Do not rerun admission, release data, or queue work here. The H2 callback must run
     * under the source lock and must never call back into the source store.
     */
    @FunctionalInterface
    interface SourceOwnershipPort {
        SourceAcknowledgement acknowledge(JobSourceSnapshotOwnership.Binding exactBinding,
                                           H2OwnershipCommit commitAndReadH2,
                                           JobSourceSnapshotOwnership.AdmissionIntent intent) throws Exception;
    }

    @FunctionalInterface
    interface H2OwnershipCommit {
        JobSourceSnapshotOwnership.Lookup commitAndRead(JobSourceSnapshotOwnership.Binding exactBinding)
                throws Exception;
    }

    enum Outcome { ACKNOWLEDGED, QUARANTINED, UNVERIFIED }

    record Result(Outcome outcome, JobSourceSnapshotOwnership.Binding acknowledgedBinding,
                  String diagnostic) {
        Result {
            Objects.requireNonNull(outcome, "handoff outcome is required");
            if ((outcome == Outcome.ACKNOWLEDGED) != (acknowledgedBinding != null))
                throw new IllegalArgumentException("Only a final acknowledgement carries a binding");
        }

        /** This core never grants queue permission, even when ownership is durable. */
        boolean dispatchAuthorized() { return false; }
    }

    private JobSourceOwnershipHandoffCoordinator() { }

    static Result recordOwnership(SourceOwnershipPort sourceStore, JobStore jobStore,
            JobSourceSnapshotOwnership.Binding exactBinding, Job job, String requestSummary,
            Set<Map<String, String>> targets) {
        if (sourceStore == null || jobStore == null || exactBinding == null || job == null
                || requestSummary == null || targets == null)
            return new Result(Outcome.UNVERIFIED, null, "Required handoff input is unavailable.");
        if (!exactBinding.jobId().equals(job.id))
            return new Result(Outcome.UNVERIFIED, null, "Job ID does not match the ownership binding.");

        try {
            Set<Map<String, String>> stableTargets = targets.stream()
                    .map(Map::copyOf).collect(java.util.stream.Collectors.toUnmodifiableSet());
            JobSourceSnapshotOwnership.AdmissionIntent intent =
                    JobStore.prepareSourceOwnershipAdmission(job, requestSummary);
            H2OwnershipAdapter h2 = new H2OwnershipAdapter(jobStore, job, requestSummary, stableTargets,
                    intent);
            AtomicInteger callbackAttempts = new AtomicInteger();
            AtomicReference<JobSourceSnapshotOwnership.Lookup> durableProof = new AtomicReference<>();
            H2OwnershipCommit exactH2Commit = requested -> {
                if (!exactBinding.equals(requested))
                    throw new IllegalArgumentException("Source store changed the exact H2 ownership binding");
                if (callbackAttempts.incrementAndGet() != 1)
                    throw new IllegalStateException("H2 ownership callback may run only once per handoff attempt");
                JobSourceSnapshotOwnership.Lookup proof = h2.commitAndRead(exactBinding);
                if (isExactBinding(exactBinding, proof)) durableProof.set(proof);
                return proof;
            };

            SourceAcknowledgement acknowledgement = sourceStore.acknowledge(exactBinding, exactH2Commit, intent);
            if (acknowledgement == null)
                return new Result(Outcome.UNVERIFIED, null, "Source store returned no acknowledgement.");
            return switch (acknowledgement.state()) {
                case ACKNOWLEDGED -> {
                    if (!exactBinding.equals(acknowledgement.binding())
                            || callbackAttempts.get() != 1 || !isExactBinding(exactBinding, durableProof.get()))
                        yield new Result(Outcome.UNVERIFIED, null,
                                "Final acknowledgement lacks the exact persisted Job ownership proof.");
                    yield new Result(Outcome.ACKNOWLEDGED, exactBinding, acknowledgement.diagnostic());
                }
                case QUARANTINED -> new Result(Outcome.QUARANTINED, null, acknowledgement.diagnostic());
                case UNKNOWN -> new Result(Outcome.UNVERIFIED, null, acknowledgement.diagnostic());
            };
        } catch (Exception unavailable) {
            return new Result(Outcome.UNVERIFIED, null,
                    "Durable ownership could not be verified (" + unavailable.getClass().getSimpleName() + ").");
        }
    }

    private static boolean isExactBinding(JobSourceSnapshotOwnership.Binding expected,
            JobSourceSnapshotOwnership.Lookup proof) {
        return proof != null && proof.state() == JobSourceSnapshotOwnership.LookupState.BOUND
                && expected.equals(proof.binding());
    }

    /** Private H2 adapter: the existing JobStore transaction remains the only metadata authority. */
    private static final class H2OwnershipAdapter implements H2OwnershipCommit {
        private final JobStore store;
        private final Job job;
        private final String requestSummary;
        private final Set<Map<String, String>> targets;
        private final JobSourceSnapshotOwnership.AdmissionIntent intent;

        private H2OwnershipAdapter(JobStore store, Job job, String requestSummary,
                                   Set<Map<String, String>> targets,
                                   JobSourceSnapshotOwnership.AdmissionIntent intent) {
            this.store = store;
            this.job = job;
            this.requestSummary = requestSummary;
            this.targets = targets;
            this.intent = intent;
        }

        @Override public JobSourceSnapshotOwnership.Lookup commitAndRead(
                JobSourceSnapshotOwnership.Binding exactBinding) throws Exception {
            JobSourceSnapshotOwnership.Lookup existing =
                    store.sourceOwnershipForAdmissionIntent(exactBinding.jobId(), intent.digest());
            if (existing.state() == JobSourceSnapshotOwnership.LookupState.BOUND)
                return existing; // Exact owner and admission intent are idempotent recovery; never rerun.
            if (existing.state() != JobSourceSnapshotOwnership.LookupState.JOB_ABSENT_CONFIRMED)
                return existing; // Legacy, invalid, conflicting-intent, and ambiguous rows cannot be retargeted.

            store.insertWithSourceOwnership(job, requestSummary, targets, exactBinding, intent);
            return store.sourceOwnershipForAdmissionIntent(exactBinding.jobId(), intent.digest());
        }
    }
}
