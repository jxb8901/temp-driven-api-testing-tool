package att.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.Objects;

/**
 * Uncalled H2 adapter for one managed-source ownership handoff. It writes the Job row and the
 * private source binding in the existing JobStore transaction, then rebuilds the ownership proof
 * from the persisted row. It does not queue, dispatch, or delete source trees.
 *
 * The binding object uses the same {@code sourceSnapshotOwnership} v2 field as the #450 Job
 * metadata seam. Approval identity that cannot be recomputed from the Job row is stored beside
 * that binding and is never copied from the caller's expected intent on readback.
 */
final class ManagedSourceJobOwnershipAdapter implements ManagedSourcePromotionStore.DurableOwnershipPort {
    static final String BINDING_FIELD = "sourceSnapshotOwnership";
    static final String BINDING_VERSION = "att-job-source-snapshot/v2";
    static final String APPROVAL_FIELD = "managedSourceApprovalIdentity";
    static final String APPROVAL_VERSION = "att-managed-source-approval/v1";

    private final JobStore store;
    private final Job job;
    private final String requestSummary;
    private final boolean loseCommitAcknowledgement;

    ManagedSourceJobOwnershipAdapter(JobStore store, Job job, String requestSummary) {
        this(store, job, requestSummary, false);
    }

    ManagedSourceJobOwnershipAdapter(JobStore store, Job job, String requestSummary,
                                     boolean loseCommitAcknowledgement) {
        this.store = Objects.requireNonNull(store, "job store");
        this.job = Objects.requireNonNull(job, "job");
        this.requestSummary = Objects.requireNonNull(requestSummary, "request summary");
        this.loseCommitAcknowledgement = loseCommitAcknowledgement;
    }

    @Override
    public ManagedSourcePromotionStore.DurableOwnershipLookup lookup(
            ManagedSourcePromotionStore.OwnershipIntent intent) throws Exception {
        Objects.requireNonNull(intent, "ownership intent");
        if (!intent.jobId().equals(job.id))
            return conflict();
        JobStore.SourceOwnershipRow row = store.sourceOwnershipRow(intent.jobId());
        if (row == null)
            return absent();
        return readPersisted(intent, row);
    }

    @Override
    public ManagedSourcePromotionStore.DurableOwnershipLookup commitIfAbsentAndReadBound(
            ManagedSourcePromotionStore.OwnershipIntent intent) throws Exception {
        ManagedSourcePromotionStore.DurableOwnershipLookup existing = lookup(intent);
        if (existing.state() != ManagedSourcePromotionStore.DurableOwnershipState.ABSENT_CONFIRMED)
            return existing;
        if (!intent.jobId().equals(job.id) || job.executionSpec == null || job.executionSpec.isBlank())
            return unknown();
        store.insert(job, enrich(requestSummary, intent));
        ManagedSourcePromotionStore.DurableOwnershipLookup readback = lookup(intent);
        if (loseCommitAcknowledgement)
            throw new IOException("H2 commit acknowledgement was lost");
        return readback;
    }

    private ManagedSourcePromotionStore.DurableOwnershipLookup readPersisted(
            ManagedSourcePromotionStore.OwnershipIntent intent, JobStore.SourceOwnershipRow row)
            throws Exception {
        if (row.requestSummary() == null || row.requestSummary().isBlank())
            return unknown();
        JsonNode parsed;
        try { parsed = ServerRuntime.JSON.readTree(row.requestSummary()); }
        catch (Exception malformed) { return unknown(); }
        if (parsed == null || !parsed.isObject())
            return unknown();
        JsonNode binding = parsed.get(BINDING_FIELD);
        if (binding == null)
            return unknown();
        if (!binding.isObject() || binding.size() != 5
                || !BINDING_VERSION.equals(text(binding, "schemaVersion"))
                || !isDigest(text(binding, "admissionIntentDigest"))
                || !isDigest(text(binding, "sourceDigest")))
            return unknown();
        if (!intent.jobId().equals(text(binding, "jobId"))
                || !intent.handle().equals(text(binding, "handle"))
                || !same(intent.sourceDigest(), text(binding, "sourceDigest"))
                || !same(intent.admissionIntentDigest(), text(binding, "admissionIntentDigest")))
            return conflict();

        JsonNode approval = parsed.get(APPROVAL_FIELD);
        if (approval == null || !approval.isObject() || approval.size() != 3
                || !APPROVAL_VERSION.equals(text(approval, "schemaVersion"))
                || !isDigest(text(approval, "executionFingerprint"))
                || !isDigest(text(approval, "definitionDigest")))
            return unknown();
        String persistedFingerprint = text(approval, "executionFingerprint");
        String persistedDefinition = text(approval, "definitionDigest");
        String recomputedDefinition = definitionDigest(row.executionSpec());
        if (recomputedDefinition == null)
            return unknown();
        if (!same(persistedDefinition, recomputedDefinition)
                || !same(intent.executionFingerprint(), persistedFingerprint)
                || !same(intent.definitionDigest(), persistedDefinition))
            return conflict();
        return new ManagedSourcePromotionStore.DurableOwnershipLookup(
                ManagedSourcePromotionStore.DurableOwnershipState.BOUND,
                new ManagedSourcePromotionStore.DurableOwnershipProof(intent.jobId(),
                        text(binding, "handle"), text(binding, "sourceDigest"),
                        text(binding, "admissionIntentDigest"), persistedFingerprint,
                        recomputedDefinition));
    }

    private static String enrich(String summary, ManagedSourcePromotionStore.OwnershipIntent intent)
            throws Exception {
        JsonNode parsed = ServerRuntime.JSON.readTree(summary);
        if (!(parsed instanceof ObjectNode object))
            throw new IOException("Job request summary must be a JSON object");
        ObjectNode enriched = object.deepCopy();
        if (enriched.has(BINDING_FIELD) || enriched.has(APPROVAL_FIELD))
            throw new IOException("Job request summary already contains source ownership metadata");
        ObjectNode binding = enriched.putObject(BINDING_FIELD);
        binding.put("schemaVersion", BINDING_VERSION);
        binding.put("jobId", intent.jobId());
        binding.put("handle", intent.handle());
        binding.put("sourceDigest", intent.sourceDigest());
        binding.put("admissionIntentDigest", intent.admissionIntentDigest());
        ObjectNode approval = enriched.putObject(APPROVAL_FIELD);
        approval.put("schemaVersion", APPROVAL_VERSION);
        approval.put("executionFingerprint", intent.executionFingerprint());
        approval.put("definitionDigest", intent.definitionDigest());
        return ServerRuntime.JSON.writeValueAsString(enriched);
    }

    private static String definitionDigest(String executionSpec) {
        if (executionSpec == null || executionSpec.isBlank()) return null;
        try {
            return LiveSourceIdentity.definitionDigest(JobExecutionSpec.parse(executionSpec).definition());
        } catch (Exception unavailable) {
            return null;
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }

    private static boolean isDigest(String value) {
        return value != null && value.matches("[a-f0-9]{64}");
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
