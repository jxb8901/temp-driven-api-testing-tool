package att.server;

import java.io.IOException;
import java.time.Clock;
import java.util.Objects;

/**
 * Uncalled #450 source-store port over the #473 managed-source tree. The coordinator supplies
 * the single H2 callback; this port verifies the pending manifest, asks that callback once, and
 * acknowledges only after the matching OWNED manifest is durable. It grants no queue permission.
 */
final class ManagedSourceOwnershipPort implements JobSourceOwnershipHandoffCoordinator.SourceOwnershipPort {
    private final ManagedSourcePromotionStore store;
    private final ManagedSourcePromotionStore.FinalizedCandidate candidate;
    private final LiveSourceIdentity.ValidatedExecutionIdentity approval;
    private final ResolvedLiveSourceContext context;
    private final JobStore jobs;
    private final Job job;
    private final String requestSummary;
    private final Clock clock;
    private final boolean loseAcknowledgementAfterH2;

    ManagedSourceOwnershipPort(ManagedSourcePromotionStore store,
                               ManagedSourcePromotionStore.FinalizedCandidate candidate,
                               LiveSourceIdentity.ValidatedExecutionIdentity approval,
                               ResolvedLiveSourceContext context, JobStore jobs, Job job,
                               String requestSummary, Clock clock) {
        this(store, candidate, approval, context, jobs, job, requestSummary, clock, false);
    }

    ManagedSourceOwnershipPort(ManagedSourcePromotionStore store,
                               ManagedSourcePromotionStore.FinalizedCandidate candidate,
                               LiveSourceIdentity.ValidatedExecutionIdentity approval,
                               ResolvedLiveSourceContext context, JobStore jobs, Job job,
                               String requestSummary, Clock clock, boolean loseAcknowledgementAfterH2) {
        this.store = Objects.requireNonNull(store, "managed source store");
        this.candidate = Objects.requireNonNull(candidate, "finalized candidate");
        this.approval = Objects.requireNonNull(approval, "validated approval");
        this.context = Objects.requireNonNull(context, "trusted live context");
        this.jobs = Objects.requireNonNull(jobs, "job store");
        this.job = Objects.requireNonNull(job, "job");
        this.requestSummary = Objects.requireNonNull(requestSummary, "request summary");
        this.clock = Objects.requireNonNull(clock, "trusted clock");
        this.loseAcknowledgementAfterH2 = loseAcknowledgementAfterH2;
    }

    @Override
    public JobSourceOwnershipHandoffCoordinator.SourceAcknowledgement acknowledge(
            JobSourceSnapshotOwnership.Binding exactBinding,
            JobSourceOwnershipHandoffCoordinator.H2OwnershipCommit commitAndRead) {
        if (exactBinding == null || commitAndRead == null
                || !candidate.jobId().equals(exactBinding.jobId())
                || !candidate.handle().equals(exactBinding.source().handle())
                || !candidate.sourceDigest().equals(exactBinding.source().sourceDigest()))
            return quarantined("Managed source candidate does not match the ownership binding.");
        try {
            String intentDigest = JobStore.prepareSourceOwnershipAdmission(job, requestSummary).digest();
            store.acknowledgeOwnership(candidate, approval, context, intentDigest, clock,
                    new CoordinatorOwnership(exactBinding, commitAndRead, intentDigest));
            if (loseAcknowledgementAfterH2)
                throw new IOException("Managed-source acknowledgement was lost after the H2 commit");
            return new JobSourceOwnershipHandoffCoordinator.SourceAcknowledgement(
                    JobSourceOwnershipHandoffCoordinator.SourceAcknowledgementState.ACKNOWLEDGED,
                    exactBinding, "Managed source ownership acknowledged");
        } catch (Exception failure) {
            return quarantined("Managed source ownership could not be acknowledged ("
                    + failure.getClass().getSimpleName() + ").");
        }
    }

    /** Queue exposure stays closed unless the manifest is OWNED and the H2 binding still matches. */
    boolean readyForQueue(JobSourceSnapshotOwnership.Binding exactBinding) {
        try {
            ManagedSourcePromotionStore.ManifestSnapshot manifest = store.inspect(candidate.handle());
            if (manifest.state() != ManagedSourcePromotionStore.State.OWNED
                    || !candidate.jobId().equals(manifest.jobId())
                    || !candidate.handle().equals(exactBinding.source().handle())
                    || !candidate.sourceDigest().equals(manifest.sourceDigest()))
                return false;
            String intentDigest = manifest.admissionIntentDigest();
            if (intentDigest == null) return false;
            JobSourceSnapshotOwnership.Lookup ownership =
                    jobs.sourceOwnershipForAdmissionIntent(candidate.jobId(), intentDigest);
            return ownership.state() == JobSourceSnapshotOwnership.LookupState.BOUND
                    && exactBinding.equals(ownership.binding());
        } catch (Exception unavailable) {
            return false;
        }
    }

    private final class CoordinatorOwnership implements ManagedSourcePromotionStore.DurableOwnershipPort {
        private final JobSourceSnapshotOwnership.Binding binding;
        private final JobSourceOwnershipHandoffCoordinator.H2OwnershipCommit commitAndRead;
        private final String intentDigest;

        private CoordinatorOwnership(JobSourceSnapshotOwnership.Binding binding,
                                     JobSourceOwnershipHandoffCoordinator.H2OwnershipCommit commitAndRead,
                                     String intentDigest) {
            this.binding = binding;
            this.commitAndRead = commitAndRead;
            this.intentDigest = intentDigest;
        }

        @Override
        public ManagedSourcePromotionStore.DurableOwnershipLookup lookup(
                ManagedSourcePromotionStore.OwnershipIntent intent) throws Exception {
            JobStore.SourceOwnershipRow row = jobs.sourceOwnershipRow(intent.jobId());
            if (row == null)
                return absent();
            return map(intent, jobs.sourceOwnershipForAdmissionIntent(intent.jobId(), intentDigest));
        }

        @Override
        public ManagedSourcePromotionStore.DurableOwnershipLookup commitIfAbsentAndReadBound(
                ManagedSourcePromotionStore.OwnershipIntent intent) throws Exception {
            JobSourceSnapshotOwnership.Lookup proof = commitAndRead.commitAndRead(binding);
            ManagedSourcePromotionStore.DurableOwnershipLookup mapped = map(intent, proof);
            if (loseAcknowledgementAfterH2
                    && mapped.state() == ManagedSourcePromotionStore.DurableOwnershipState.BOUND)
                throw new IOException("H2 commit acknowledgement was lost");
            return mapped;
        }

        private ManagedSourcePromotionStore.DurableOwnershipLookup map(
                ManagedSourcePromotionStore.OwnershipIntent intent,
                JobSourceSnapshotOwnership.Lookup ownership) throws Exception {
            if (ownership == null)
                return unknown();
            if (ownership.state() == JobSourceSnapshotOwnership.LookupState.JOB_ABSENT_CONFIRMED)
                return absent();
            if (ownership.state() == JobSourceSnapshotOwnership.LookupState.LEGACY_NO_BINDING)
                return unknown();
            if (ownership.state() != JobSourceSnapshotOwnership.LookupState.BOUND
                    || ownership.binding() == null || !binding.equals(ownership.binding()))
                return conflict();
            JobStore.SourceOwnershipRow row = jobs.sourceOwnershipRow(intent.jobId());
            if (row == null || !approval.packageId().equals(row.packageId())
                    || !approval.principal().equals(row.principal())
                    || !approval.environment().equals(row.environment()))
                return conflict();
            String definition = definitionDigest(row.executionSpec());
            if (definition == null || !definition.equals(approval.definitionDigest())
                    || !definition.equals(intent.definitionDigest()))
                return conflict();
            return new ManagedSourcePromotionStore.DurableOwnershipLookup(
                    ManagedSourcePromotionStore.DurableOwnershipState.BOUND,
                    new ManagedSourcePromotionStore.DurableOwnershipProof(intent.jobId(), intent.handle(),
                            intent.sourceDigest(), intent.admissionIntentDigest(),
                            approval.executionFingerprint(), definition));
        }
    }

    private static String definitionDigest(String executionSpec) {
        if (executionSpec == null || executionSpec.isBlank()) return null;
        try {
            return LiveSourceIdentity.definitionDigest(JobExecutionSpec.parse(executionSpec).definition());
        } catch (Exception unavailable) {
            return null;
        }
    }

    private static JobSourceOwnershipHandoffCoordinator.SourceAcknowledgement quarantined(String diagnostic) {
        return new JobSourceOwnershipHandoffCoordinator.SourceAcknowledgement(
                JobSourceOwnershipHandoffCoordinator.SourceAcknowledgementState.QUARANTINED, null, diagnostic);
    }

    private static ManagedSourcePromotionStore.DurableOwnershipLookup absent() {
        return new ManagedSourcePromotionStore.DurableOwnershipLookup(
                ManagedSourcePromotionStore.DurableOwnershipState.ABSENT_CONFIRMED, null);
    }

    private static ManagedSourcePromotionStore.DurableOwnershipLookup unknown() {
        return new ManagedSourcePromotionStore.DurableOwnershipLookup(
                ManagedSourcePromotionStore.DurableOwnershipState.UNKNOWN, null);
    }

    private static ManagedSourcePromotionStore.DurableOwnershipLookup conflict() {
        return new ManagedSourcePromotionStore.DurableOwnershipLookup(
                ManagedSourcePromotionStore.DurableOwnershipState.CONFLICT, null);
    }
}
