package att.server;

import java.io.IOException;
import java.util.Objects;
import java.util.Set;

/**
 * Uncalled H2 adapter for one managed-source ownership handoff. It uses the shared #450
 * admission-intent and ownership-metadata contract, rejects a mismatched Job before any row is
 * written, and rebuilds the ownership proof from the persisted Job. It does not queue, dispatch,
 * or delete source trees.
 */
final class ManagedSourceJobOwnershipAdapter implements ManagedSourcePromotionStore.DurableOwnershipPort {
    private final JobStore store;
    private final Job job;
    private final String requestSummary;
    private final LiveSourceIdentity.ValidatedExecutionIdentity approval;
    private final boolean loseCommitAcknowledgement;

    ManagedSourceJobOwnershipAdapter(JobStore store, Job job, String requestSummary,
                                     LiveSourceIdentity.ValidatedExecutionIdentity approval) {
        this(store, job, requestSummary, approval, false);
    }

    ManagedSourceJobOwnershipAdapter(JobStore store, Job job, String requestSummary,
                                     LiveSourceIdentity.ValidatedExecutionIdentity approval,
                                     boolean loseCommitAcknowledgement) {
        this.store = Objects.requireNonNull(store, "job store");
        this.job = Objects.requireNonNull(job, "job");
        this.requestSummary = Objects.requireNonNull(requestSummary, "request summary");
        this.approval = Objects.requireNonNull(approval, "validated approval");
        this.loseCommitAcknowledgement = loseCommitAcknowledgement;
    }

    @Override
    public ManagedSourcePromotionStore.DurableOwnershipLookup lookup(
            ManagedSourcePromotionStore.OwnershipIntent intent) throws Exception {
        Objects.requireNonNull(intent, "ownership intent");
        JobStore.SourceOwnershipRow row = store.sourceOwnershipRow(intent.jobId());
        if (row == null)
            return absent();
        if (!matchesApprovedJob(intent) || !persistedJobMatchesApproval(row))
            return conflict();
        JobSourceSnapshotOwnership.AdmissionIntent prepared =
                JobStore.prepareSourceOwnershipAdmission(job, requestSummary);
        if (!same(prepared.digest(), intent.admissionIntentDigest()))
            return conflict();
        JobSourceSnapshotOwnership.Lookup ownership =
                store.sourceOwnershipForAdmissionIntent(intent.jobId(), prepared.digest());
        if (ownership.state() == JobSourceSnapshotOwnership.LookupState.JOB_ABSENT_CONFIRMED)
            return absent();
        if (ownership.state() == JobSourceSnapshotOwnership.LookupState.LEGACY_NO_BINDING)
            return unknown();
        if (ownership.state() != JobSourceSnapshotOwnership.LookupState.BOUND || ownership.binding() == null)
            return conflict();
        JobSourceSnapshotOwnership.Binding binding = ownership.binding();
        if (!intent.jobId().equals(binding.jobId())
                || !intent.handle().equals(binding.source().handle())
                || !same(intent.sourceDigest(), binding.source().sourceDigest()))
            return conflict();
        String recomputedDefinition = definitionDigest(row.executionSpec());
        if (recomputedDefinition == null || !same(recomputedDefinition, intent.definitionDigest())
                || !same(recomputedDefinition, approval.definitionDigest()))
            return conflict();
        return new ManagedSourcePromotionStore.DurableOwnershipLookup(
                ManagedSourcePromotionStore.DurableOwnershipState.BOUND,
                new ManagedSourcePromotionStore.DurableOwnershipProof(binding.jobId(),
                        binding.source().handle(), binding.source().sourceDigest(), prepared.digest(),
                        approval.executionFingerprint(), recomputedDefinition));
    }

    @Override
    public ManagedSourcePromotionStore.DurableOwnershipLookup commitIfAbsentAndReadBound(
            ManagedSourcePromotionStore.OwnershipIntent intent) throws Exception {
        ManagedSourcePromotionStore.DurableOwnershipLookup existing = lookup(intent);
        if (existing.state() != ManagedSourcePromotionStore.DurableOwnershipState.ABSENT_CONFIRMED)
            return existing;
        if (!matchesApprovedJob(intent))
            return conflict();
        JobSourceSnapshotOwnership.AdmissionIntent prepared =
                JobStore.prepareSourceOwnershipAdmission(job, requestSummary);
        if (!same(prepared.digest(), intent.admissionIntentDigest()))
            return conflict();
        JobSourceSnapshotOwnership.Binding binding = new JobSourceSnapshotOwnership.Binding(
                intent.jobId(), new JobSourceSnapshotOwnership.FinalizedManagedSource(
                        intent.handle(), intent.sourceDigest()));
        store.insertWithSourceOwnership(job, requestSummary, Set.of(), binding, prepared);
        ManagedSourcePromotionStore.DurableOwnershipLookup readback = lookup(intent);
        if (loseCommitAcknowledgement)
            throw new IOException("H2 commit acknowledgement was lost");
        return readback;
    }

    boolean matchesApprovedJob(ManagedSourcePromotionStore.OwnershipIntent intent) {
        if (!intent.jobId().equals(job.id) || !approval.packageId().equals(job.packageId)
                || !approval.principal().equals(job.principal)
                || !same(intent.definitionDigest(), approval.definitionDigest())
                || !same(intent.executionFingerprint(), approval.executionFingerprint())
                || !same(intent.sourceDigest(), approval.sourceDigest()))
            return false;
        if (job.request != null) {
            if (job.request.command != null && !job.request.command.isBlank()
                    && !job.command.equalsIgnoreCase(job.request.command))
                return false;
            if (job.request.environment != null && !job.request.environment.isBlank()
                    && !approval.environment().equals(job.request.environment))
                return false;
        }
        String summaryEnvironment = summaryEnvironment();
        if (summaryEnvironment != null && !approval.environment().equals(summaryEnvironment))
            return false;
        String recomputed = definitionDigest(job.executionSpec);
        return recomputed != null && same(recomputed, approval.definitionDigest())
                && workerRequestMatchesApprovedDefinition();
    }

    /** A Worker selector or override must not invent an admission the approved definition did not grant. */
    private boolean workerRequestMatchesApprovedDefinition() {
        if (job.request == null || job.executionSpec == null) return false;
        try {
            var definition = JobExecutionSpec.parse(job.executionSpec).definition();
            if (job.request.overrides != null && !job.request.overrides.isEmpty()) {
                var approved = definition.get("overrides");
                if (approved == null || !approved.equals(ServerRuntime.JSON.valueToTree(job.request.overrides)))
                    return false;
            }
            if (job.request.caseIds != null && !job.request.caseIds.isEmpty()) {
                var selected = definition.path("selection").path("caseIds");
                if (!selected.isArray() || selected.size() != job.request.caseIds.size()) return false;
                for (int i = 0; i < job.request.caseIds.size(); i++)
                    if (!job.request.caseIds.get(i).equals(selected.get(i).asText())) return false;
            }
            if (job.request.target != null) {
                var approvedTarget = definition.get("target");
                if (approvedTarget == null || !approvedTarget.equals(ServerRuntime.JSON.valueToTree(job.request.target)))
                    return false;
            }
            return true;
        } catch (Exception unavailable) {
            return false;
        }
    }

    private boolean persistedJobMatchesApproval(JobStore.SourceOwnershipRow row) {
        return approval.packageId().equals(row.packageId())
                && approval.principal().equals(row.principal())
                && approval.environment().equals(row.environment());
    }

    private String summaryEnvironment() {
        try {
            var parsed = ServerRuntime.JSON.readTree(requestSummary);
            if (parsed != null && parsed.path("environment").isTextual())
                return parsed.path("environment").asText();
            return null;
        } catch (Exception malformed) {
            return null;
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

    private static boolean same(String left, String right) {
        return left != null && right != null && java.security.MessageDigest.isEqual(
                left.getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                right.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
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
