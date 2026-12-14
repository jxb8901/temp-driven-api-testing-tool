package att.server;

import java.util.Objects;

/**
 * Rebuilds the durable ownership proof from the persisted Job row and manifest. It does not
 * insert, queue, rerun, or delete. A failed read is thrown so startup retains the candidate.
 */
final class ManagedSourceStartupOwnership implements ManagedSourcePromotionStore.StartupOwnershipPort,
        ManagedSourcePromotionStore.DurableOwnershipPort {
    private final JobStore jobs;
    private final ManagedSourcePromotionStore sources;

    ManagedSourceStartupOwnership(JobStore jobs) {
        this(jobs,null);
    }

    ManagedSourceStartupOwnership(JobStore jobs,ManagedSourcePromotionStore sources) {
        this.jobs = Objects.requireNonNull(jobs, "job store");
        this.sources = sources;
    }

    /** Read-only execute-time adapter: rebuild the proof from the OWNED manifest and H2 row. */
    @Override
    public ManagedSourcePromotionStore.DurableOwnershipLookup lookup(
            ManagedSourcePromotionStore.OwnershipIntent intent) throws Exception {
        Objects.requireNonNull(intent,"ownership intent");
        if(sources==null)return unknown();
        ManagedSourcePromotionStore.ManifestSnapshot manifest=sources.inspect(intent.handle());
        if(!intent.jobId().equals(manifest.jobId())||!intent.handle().equals(manifest.handle())
                ||!same(intent.sourceDigest(),manifest.sourceDigest())
                ||!same(intent.admissionIntentDigest(),manifest.admissionIntentDigest())
                ||!same(intent.executionFingerprint(),manifest.executionFingerprint())
                ||!same(intent.definitionDigest(),manifest.definitionDigest())
                ||!ManagedSourcePromotionStore.sameFilePlansIdentity(intent.filePlansSha256(),intent.filePlansSize(),
                        manifest.filePlansSha256(),manifest.filePlansSize()))return conflict();
        return lookup(manifest);
    }

    /** This adapter never inserts or retargets; execute-time calls may only confirm existing ownership. */
    @Override
    public ManagedSourcePromotionStore.DurableOwnershipLookup commitIfAbsentAndReadBound(
            ManagedSourcePromotionStore.OwnershipIntent intent) throws Exception {
        return lookup(intent);
    }

    @Override
    public void cleanupCompleted(ManagedSourcePromotionStore.ManifestSnapshot manifest) throws Exception {
        Objects.requireNonNull(manifest,"cleaned managed-source manifest");
        if((manifest.state()!=ManagedSourcePromotionStore.State.RELEASING
                &&manifest.state()!=ManagedSourcePromotionStore.State.RELEASED)
                ||manifest.jobId()==null||manifest.handle()==null)
            throw new java.io.IOException("Managed-source cleanup completion has no release identity");
        JobStore.TerminalReleaseReceipt receipt=jobs.terminalRunReleaseReceipt(manifest.jobId());
        if(receipt==null||!manifest.jobId().equals(receipt.binding().jobId())
                ||!manifest.handle().equals(receipt.binding().source().handle())
                ||!same(manifest.sourceDigest(),receipt.binding().source().sourceDigest())
                ||!same(manifest.admissionIntentDigest(),receipt.admissionIntentDigest())
                ||!ManagedSourcePromotionStore.sameFilePlansIdentity(manifest.filePlansSha256(),
                        manifest.filePlansSize(),receipt.binding().source().filePlansSha256(),
                        receipt.binding().source().filePlansSize())
                ||!jobs.markManagedSourceCleanupComplete(manifest.jobId(),receipt))
            throw new java.io.IOException("Managed-source cleanup could not be tied to its exact H2 release receipt");
    }

    @Override
    public ManagedSourcePromotionStore.DurableOwnershipLookup lookup(
            ManagedSourcePromotionStore.ManifestSnapshot manifest) throws Exception {
        Objects.requireNonNull(manifest, "managed-source manifest");
        JobStore.SourceOwnershipRow row = jobs.sourceOwnershipRow(manifest.jobId());
        if (row == null) return absent();
        JobSourceSnapshotOwnership.Lookup ownership = jobs.sourceOwnership(manifest.jobId());
        if (ownership.state() == JobSourceSnapshotOwnership.LookupState.LEGACY_NO_BINDING
                || ownership.state() == JobSourceSnapshotOwnership.LookupState.INVALID_METADATA)
            return unknown();
        boolean released = ownership.state() == JobSourceSnapshotOwnership.LookupState.RELEASED;
        JobSourceSnapshotOwnership.Binding binding;
        String intentDigest;
        if (released) {
            JobStore.TerminalReleaseReceipt receipt = jobs.terminalRunReleaseReceipt(manifest.jobId());
            if (receipt == null || jobs.workerMayBeAlive(manifest.jobId())
                    || jobs.sourceResultFinalization(manifest.jobId())
                    != JobSourceSnapshotOwnership.ResultFinalization.COMPLETE)
                return unknown();
            binding = receipt.binding();
            intentDigest = receipt.admissionIntentDigest();
        } else {
            if (ownership.state() != JobSourceSnapshotOwnership.LookupState.BOUND || ownership.binding() == null)
                return unknown();
            binding = ownership.binding();
            intentDigest = JobSourceSnapshotOwnership.admissionIntentDigest(row.requestSummary());
        }
        if (!manifest.jobId().equals(binding.jobId())
                || !manifest.handle().equals(binding.source().handle())
                || !same(manifest.sourceDigest(), binding.source().sourceDigest())
                || !manifest.filePlansIdentityRecorded()
                || !ManagedSourcePromotionStore.sameFilePlansIdentity(
                        manifest.filePlansSha256(), manifest.filePlansSize(),
                        binding.source().filePlansSha256(), binding.source().filePlansSize()))
            return conflict();
        if (intentDigest == null) return unknown();
        if (!manifest.packageId().equals(row.packageId())
                || !manifest.principal().equals(row.principal())
                || !manifest.environment().equals(row.environment()))
            return conflict();
        String definition = definitionDigest(row.executionSpec());
        if (definition == null) return unknown();
        if (!same(definition, manifest.definitionDigest())) return conflict();
        return new ManagedSourcePromotionStore.DurableOwnershipLookup(
                released ? ManagedSourcePromotionStore.DurableOwnershipState.RELEASED
                        : ManagedSourcePromotionStore.DurableOwnershipState.BOUND,
                new ManagedSourcePromotionStore.DurableOwnershipProof(binding.jobId(),
                        binding.source().handle(), binding.source().sourceDigest(), intentDigest,
                        manifest.executionFingerprint(), definition,
                        binding.source().filePlansSha256(), binding.source().filePlansSize()));
    }

    /**
     * Startup release initiation for a terminal BOUND Job (crash before release, or an
     * interrupted stale Job from a previous restart). Only dispatched-worker evidence
     * in the durable row qualifies; never-dispatched release is never inferred from
     * pid absence after a restart. Identity was already matched by lookup() and the
     * caller's manifest verification before this is invoked.
     */
    @Override
    public boolean initiateTerminalRelease(ManagedSourcePromotionStore.ManifestSnapshot manifest)
            throws Exception {
        if (lookup(manifest).state() != ManagedSourcePromotionStore.DurableOwnershipState.BOUND)
            return false;
        JobStore.SourceOwnershipRow row = jobs.sourceOwnershipRow(manifest.jobId());
        if (row == null) return false;
        if (jobs.sourceResultFinalization(manifest.jobId())
                != JobSourceSnapshotOwnership.ResultFinalization.COMPLETE) return false;
        return jobs.releaseTerminalRunSourceFromRow(manifest.jobId(), row.requestSummary());
    }

    /**
     * Periodic-retry gate: the durable row must already be terminal and finalized
     * with no worker possibly alive. This only permits the caller to verify the
     * tree and attempt release initiation; it authorizes nothing by itself, and
     * never-dispatched evidence is still never inferred from pid absence.
     */
    @Override
    public boolean terminalReleaseCandidate(ManagedSourcePromotionStore.ManifestSnapshot manifest)
            throws Exception {
        if (lookup(manifest).state() != ManagedSourcePromotionStore.DurableOwnershipState.BOUND)
            return false;
        java.util.Map<String,Object> row = jobs.get(manifest.jobId());
        if (row == null || row.get("finishedAt") == null) return false;
        Object status = row.get("status");
        if (!"PASS".equals(status) && !"FAIL".equals(status) && !"ERROR".equals(status)
                && !"INVALID".equals(status) && !"CANCELLED".equals(status)) return false;
        if (jobs.sourceResultFinalization(manifest.jobId())
                != JobSourceSnapshotOwnership.ResultFinalization.COMPLETE) return false;
        return !jobs.workerMayBeAlive(manifest.jobId());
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
