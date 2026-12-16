package att.server;

import att.server.api.WorkerRequest;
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
    @FunctionalInterface interface AfterH2CommitProbe { void reached() throws Exception; }
    private final AfterH2CommitProbe afterH2CommitProbe;

    ManagedSourceOwnershipPort(ManagedSourcePromotionStore store,
                               ManagedSourcePromotionStore.FinalizedCandidate candidate,
                               LiveSourceIdentity.ValidatedExecutionIdentity approval,
                               ResolvedLiveSourceContext context, JobStore jobs, Job job,
                               String requestSummary, Clock clock) {
        this(store, candidate, approval, context, jobs, job, requestSummary, clock, false, () -> { });
    }

    ManagedSourceOwnershipPort(ManagedSourcePromotionStore store,
                               ManagedSourcePromotionStore.FinalizedCandidate candidate,
                               LiveSourceIdentity.ValidatedExecutionIdentity approval,
                               ResolvedLiveSourceContext context, JobStore jobs, Job job,
                               String requestSummary, Clock clock, boolean loseAcknowledgementAfterH2) {
        this(store, candidate, approval, context, jobs, job, requestSummary, clock,
                loseAcknowledgementAfterH2, () -> { });
    }

    ManagedSourceOwnershipPort(ManagedSourcePromotionStore store,
                               ManagedSourcePromotionStore.FinalizedCandidate candidate,
                               LiveSourceIdentity.ValidatedExecutionIdentity approval,
                               ResolvedLiveSourceContext context, JobStore jobs, Job job,
                               String requestSummary, Clock clock, boolean loseAcknowledgementAfterH2,
                               AfterH2CommitProbe afterH2CommitProbe) {
        this.store = Objects.requireNonNull(store, "managed source store");
        this.candidate = Objects.requireNonNull(candidate, "finalized candidate");
        this.approval = Objects.requireNonNull(approval, "validated approval");
        this.context = Objects.requireNonNull(context, "trusted live context");
        this.jobs = Objects.requireNonNull(jobs, "job store");
        this.job = Objects.requireNonNull(job, "job");
        this.requestSummary = Objects.requireNonNull(requestSummary, "request summary");
        this.clock = Objects.requireNonNull(clock, "trusted clock");
        this.loseAcknowledgementAfterH2 = loseAcknowledgementAfterH2;
        this.afterH2CommitProbe = Objects.requireNonNull(afterH2CommitProbe, "post-commit probe");
    }

    Runnable beforeH2Commit;

    @Override
    public JobSourceOwnershipHandoffCoordinator.SourceAcknowledgement acknowledge(
            JobSourceSnapshotOwnership.Binding exactBinding,
            JobSourceOwnershipHandoffCoordinator.H2OwnershipCommit commitAndRead,
            JobSourceSnapshotOwnership.AdmissionIntent intent) {
        if (exactBinding == null || commitAndRead == null || intent == null
                || !candidate.jobId().equals(exactBinding.jobId())
                || !candidate.handle().equals(exactBinding.source().handle())
                || !candidate.sourceDigest().equals(exactBinding.source().sourceDigest())
                || !ManagedSourcePromotionStore.sameFilePlansIdentity(
                        candidate.filePlansSha256(), candidate.filePlansSize(),
                        exactBinding.source().filePlansSha256(), exactBinding.source().filePlansSize())
                || !intent.jobId().equals(candidate.jobId()))
            return quarantined("Managed source candidate does not match the ownership binding.");
        try {
            store.acknowledgeOwnership(candidate, approval, context, intent.digest(), clock,
                    new CoordinatorOwnership(exactBinding, commitAndRead, intent));
            afterH2CommitProbe.reached();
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

    /** Construct a direct-path manual Case RUN envelope only after durable readback.
     * The original admission request stays unchanged for recovery and intent verification.
     * This method does not grant dispatch permission.
     */
    WorkerRequest ownedCaseRunRequest() throws Exception {
        if (!"run".equals(job.command) || !"manual".equals(job.submissionSource)
                || job.scheduleOccurrenceId != null || job.rerunOfJobId != null
                || !"QUEUED".equals(job.status) || !job.id.equals(candidate.jobId()))
            throw new IOException("A queued manual RUN is required");
        var intent = JobStore.prepareSourceOwnershipAdmission(job, requestSummary);
        var lookup = jobs.sourceOwnershipForAdmissionIntent(job.id, intent.digest());
        if (lookup.state() != JobSourceSnapshotOwnership.LookupState.BOUND || !readyForQueue(lookup.binding()))
            throw new IOException("RUN source ownership is not acknowledged");
        var source = lookup.binding().source();
        var handoff = new ManagedWorkerSourceHandoff(job.id, source.handle(), source.sourceDigest(),
                source.filePlansSha256(), source.filePlansSize());
        var owned = ManagedWorkerSourceResolver.resolve(store, handoff, approval, intent.digest(),
                new ManagedSourceJobOwnershipAdapter(jobs, job, requestSummary, approval));
        var spec = JobExecutionSpec.parse(job.executionSpec);
        var input = RunDefinition.parseRetained(spec.definition()).workerInput.deepCopy();
        if (!input.path("caseIds").isArray() || input.path("caseIds").isEmpty()
                || input.path("all").asBoolean() || input.path("rerunFailed").asBoolean()
                || input.has("tags") || input.has("excludeTags") || input.path("diagnosticMode").asBoolean()
                || !approval.packageId().equals(input.path("packageId").asText())
                || owned.filePlansPath() == null || !spec.revision().matches("[a-f0-9]{64}")
                || approval.workerSchemaRegistryDigest() == null
                || !approval.workerSchemaRegistryDigest().matches("[a-f0-9]{64}"))
            throw new IOException("Managed Case RUN requires a frozen selection and trusted identities");
        input.remove("packageId");
        WorkerRequest wire = ServerRuntime.JSON.treeToValue(input, WorkerRequest.class);
        wire.protocolVersion = WorkerRequest.MANAGED_SOURCE_PROTOCOL;
        wire.command = "run";
        wire.jobId = job.id;
        wire.registeredPackageId = approval.packageId();
        wire.environment = approval.environment();
        if (job.request.outputDirectory == null || job.request.outputDirectory.isBlank())
            throw new IOException("The Job output directory is unavailable");
        wire.packageRoot = owned.packageRoot().toString();
        wire.config = owned.configPath().toString();
        wire.outputDirectory = job.request.outputDirectory;
        wire.managedSourceHandle = source.handle();
        wire.managedSourceDigest = source.sourceDigest();
        wire.managedFilePlansSha256 = owned.filePlansSha256();
        wire.expectedSchemaRegistryDigest = approval.workerSchemaRegistryDigest();
        // v3 Workers verify the selected owned closure digest. The legacy Package index
        // revision can include unrelated resources that were intentionally not captured.
        wire.setExpectedExecutionRevisionDigest(source.sourceDigest());
        if (!"QUEUED".equals(jobs.get(job.id).get("status"))
                || !intent.equals(JobStore.prepareSourceOwnershipAdmission(job, requestSummary))
                || !readyForQueue(lookup.binding()))
            throw new IOException("RUN changed during managed request preparation");
        return wire;
    }

    /** Queue exposure stays closed unless the manifest is OWNED and the H2 binding still matches. */
    boolean readyForQueue(JobSourceSnapshotOwnership.Binding exactBinding) {
        try {
            ManagedSourcePromotionStore.ManifestSnapshot manifest = store.inspect(candidate.handle());
            if (manifest.state() != ManagedSourcePromotionStore.State.OWNED
                    || !candidate.jobId().equals(manifest.jobId())
                    || !candidate.handle().equals(exactBinding.source().handle())
                    || !candidate.sourceDigest().equals(manifest.sourceDigest())
                    || !manifest.filePlansIdentityRecorded()
                    || !ManagedSourcePromotionStore.sameFilePlansIdentity(
                            candidate.filePlansSha256(), candidate.filePlansSize(),
                            manifest.filePlansSha256(), manifest.filePlansSize())
                    || !ManagedSourcePromotionStore.sameFilePlansIdentity(
                            candidate.filePlansSha256(), candidate.filePlansSize(),
                            exactBinding.source().filePlansSha256(), exactBinding.source().filePlansSize()))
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
        private final JobSourceSnapshotOwnership.AdmissionIntent admission;
        private final ManagedSourceJobOwnershipAdapter approvalCheck;

        private CoordinatorOwnership(JobSourceSnapshotOwnership.Binding binding,
                                     JobSourceOwnershipHandoffCoordinator.H2OwnershipCommit commitAndRead,
                                     JobSourceSnapshotOwnership.AdmissionIntent admission) {
            this.binding = binding;
            this.commitAndRead = commitAndRead;
            this.admission = admission;
            this.approvalCheck = new ManagedSourceJobOwnershipAdapter(jobs, job, requestSummary, approval);
        }

        @Override
        public ManagedSourcePromotionStore.DurableOwnershipLookup lookup(
                ManagedSourcePromotionStore.OwnershipIntent intent) throws Exception {
            JobStore.SourceOwnershipRow row = jobs.sourceOwnershipRow(intent.jobId());
            if (row == null)
                return absent();
            return map(intent, jobs.sourceOwnershipForAdmissionIntent(intent.jobId(), admission.digest()));
        }

        @Override
        public ManagedSourcePromotionStore.DurableOwnershipLookup commitIfAbsentAndReadBound(
                ManagedSourcePromotionStore.OwnershipIntent intent) throws Exception {
            if (!approvalCheck.matchesApprovedJob(intent))
                return conflict();
            JobSourceSnapshotOwnership.AdmissionIntent current =
                    JobStore.prepareSourceOwnershipAdmission(job, requestSummary);
            if (!admission.digest().equals(current.digest())
                    || !intent.admissionIntentDigest().equals(admission.digest()))
                return conflict();
            if (beforeH2Commit != null) beforeH2Commit.run();
            current = JobStore.prepareSourceOwnershipAdmission(job, requestSummary);
            if (!admission.digest().equals(current.digest()) || !approvalCheck.matchesApprovedJob(intent))
                return conflict();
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
            if (!ManagedSourcePromotionStore.sameFilePlansIdentity(
                    intent.filePlansSha256(), intent.filePlansSize(),
                    binding.source().filePlansSha256(), binding.source().filePlansSize()))
                return conflict();
            return new ManagedSourcePromotionStore.DurableOwnershipLookup(
                    ManagedSourcePromotionStore.DurableOwnershipState.BOUND,
                    new ManagedSourcePromotionStore.DurableOwnershipProof(intent.jobId(), intent.handle(),
                            intent.sourceDigest(), intent.admissionIntentDigest(),
                            approval.executionFingerprint(), definition,
                            binding.source().filePlansSha256(), binding.source().filePlansSize()));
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
