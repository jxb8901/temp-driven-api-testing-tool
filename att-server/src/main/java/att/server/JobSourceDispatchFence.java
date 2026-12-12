package att.server;

/**
 * Queue and Worker start stay closed until the Job has no managed binding, or the matching
 * manifest is OWNED and the H2 binding still names the same admission intent. Legacy Jobs keep
 * the existing dispatch path. A failed read refuses managed dispatch.
 */
final class JobSourceDispatchFence {
    private JobSourceDispatchFence() { }

    static boolean mayStartWorker(JobStore jobs, ManagedSourcePromotionStore sources, String jobId) {
        if (jobs == null || sources == null || jobId == null) return false;
        try {
            JobSourceSnapshotOwnership.Lookup ownership = jobs.sourceOwnership(jobId);
            if (ownership.state() == JobSourceSnapshotOwnership.LookupState.LEGACY_NO_BINDING)
                return true;
            if (ownership.state() != JobSourceSnapshotOwnership.LookupState.BOUND
                    || ownership.binding() == null)
                return false;
            JobSourceSnapshotOwnership.Binding binding = ownership.binding();
            JobStore.SourceOwnershipRow row = jobs.sourceOwnershipRow(jobId);
            if (row == null) return false;
            String intentDigest = JobSourceSnapshotOwnership.admissionIntentDigest(row.requestSummary());
            if (intentDigest == null) return false;
            ManagedSourcePromotionStore.ManifestSnapshot manifest = sources.inspect(binding.source().handle());
            if (manifest.state() != ManagedSourcePromotionStore.State.OWNED
                    || !jobId.equals(manifest.jobId())
                    || !binding.source().handle().equals(manifest.handle())
                    || !binding.source().sourceDigest().equals(manifest.sourceDigest())
                    || !intentDigest.equals(manifest.admissionIntentDigest()))
                return false;
            JobSourceSnapshotOwnership.Lookup confirmed =
                    jobs.sourceOwnershipForAdmissionIntent(jobId, intentDigest);
            return confirmed.state() == JobSourceSnapshotOwnership.LookupState.BOUND
                    && binding.equals(confirmed.binding());
        } catch (Exception unavailable) {
            return false;
        }
    }
}
