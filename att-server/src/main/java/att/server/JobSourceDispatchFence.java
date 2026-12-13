package att.server;

/**
 * Ownership metadata and Worker permission are separate. A managed Job can have a matching
 * OWNED receipt and still be refused a Worker until a trusted root resolver exists. Legacy Jobs
 * keep the existing dispatch path. A failed read refuses managed work.
 */
final class JobSourceDispatchFence {
    private JobSourceDispatchFence() { }

    /** Metadata receipt only. This is not permission to start a Worker. */
    static boolean ownershipRecorded(JobStore jobs, ManagedSourcePromotionStore sources, String jobId) {
        if (jobs == null || sources == null || jobId == null) return false;
        try {
            JobSourceSnapshotOwnership.Lookup ownership = jobs.sourceOwnership(jobId);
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
                    || !manifest.managedTreePresent()
                    || !jobId.equals(manifest.jobId())
                    || !binding.source().handle().equals(manifest.handle())
                    || !binding.source().sourceDigest().equals(manifest.sourceDigest())
                    || !intentDigest.equals(manifest.admissionIntentDigest())
                    || !manifest.filePlansIdentityRecorded()
                    || !ManagedSourcePromotionStore.sameFilePlansIdentity(
                            manifest.filePlansSha256(), manifest.filePlansSize(),
                            binding.source().filePlansSha256(), binding.source().filePlansSize()))
                return false;
            String definition = definitionDigest(row.executionSpec());
            if (definition == null || !definition.equals(manifest.definitionDigest()))
                return false;
            if (!sources.ownedTreeIntact(manifest.handle()))
                return false;
            JobSourceSnapshotOwnership.Lookup confirmed =
                    jobs.sourceOwnershipForAdmissionIntent(jobId, intentDigest);
            return confirmed.state() == JobSourceSnapshotOwnership.LookupState.BOUND
                    && binding.equals(confirmed.binding());
        } catch (Exception unavailable) {
            return false;
        }
    }

    /**
     * Compatibility entry point without a managed dispatch gate: legacy Jobs remain eligible,
     * while managed Jobs are refused. Runtime managed dispatch must use the gate-aware overload.
     */
    static boolean mayStartWorker(JobStore jobs, ManagedSourcePromotionStore sources, String jobId) {
        return mayStartWorker(jobs, sources, jobId, null, null);
    }

    /**
     * Gate-aware Worker start. Legacy Jobs are unchanged. A BOUND managed Job may
     * start only when the default-off dispatch gate allows its package AND the full
     * ownership receipt re-verifies (OWNED manifest, intent, definition, plan
     * identity, intact tree, confirmed H2 binding). Gate-off, unlisted package,
     * absent Job and every failed read stay closed.
     */
    static boolean mayStartWorker(JobStore jobs, ManagedSourcePromotionStore sources, String jobId,
                                  ServerConfig.ManagedSourceDispatch gate, String packageId) {
        if (jobs == null || jobId == null) return false;
        try {
            JobSourceSnapshotOwnership.Lookup ownership = jobs.sourceOwnership(jobId);
            if (ownership.state() == JobSourceSnapshotOwnership.LookupState.LEGACY_NO_BINDING)
                return true;
            if (ownership.state() != JobSourceSnapshotOwnership.LookupState.BOUND)
                return false;
            if (gate == null || !gate.allows(packageId)) return false;
            JobStore.SourceOwnershipRow row = jobs.sourceOwnershipRow(jobId);
            if (row == null || !packageId.equals(row.packageId())) return false;
            return ownershipRecorded(jobs, sources, jobId);
        } catch (Exception unavailable) {
            return false;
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
}
