package att.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Offline ownership contract for one managed source snapshot per Job.
 *
 * This is deliberately a pure policy component: it has no filesystem path,
 * database, queue, process-launch, or deletion capability. A storage adapter
 * must provide a finalized opaque handle, a confirmed admission outcome, the
 * persisted Job state, and process evidence gathered with the existing
 * identity-aware process fence. Unknown evidence never authorizes release.
 */
final class JobSourceSnapshotOwnership {
    private static final String SUMMARY_FIELD = "sourceSnapshotOwnership";
    private static final String METADATA_VERSION = "att-job-source-snapshot/v3";
    private static final String LEGACY_METADATA_VERSION = "att-job-source-snapshot/v2";
    private static final String ADMISSION_INTENT_VERSION = "att-job-source-intent/v1";
    private static final Pattern JOB_ID = Pattern.compile("J[A-F0-9]{16}");
    private static final Pattern HANDLE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");
    private static final Pattern SOURCE_DIGEST = Pattern.compile("[a-f0-9]{64}");
    private static final Set<String> NON_INTENT_WORKER_FIELDS = Set.of(
            "jobId", "requestId", "protocolVersion", "packageRoot", "config",
            "sourceSnapshotArchivePath", "sourceSnapshotArchiveSha256", "sourceSnapshotDirectory",
            "sourceSnapshotConfigPath", "inspectionSourceRevision", "packageRegistryRevision",
            "expectedExecutionRevisionDigest", "expectedRevisionDigest", "expectedSchemaRegistryDigest",
            "sourceOperationValidationFingerprint", "sourceOperationExpectedExecutionRevisionDigest",
            "sourceOperationExpectedSchemaRegistryDigest", "sourceOperationExpectedManifestDigest",
            "sourceOperationExpectedConfigurationIdentity", "sourceOperationExpectedEffectiveFingerprint");
    private static final Set<String> ACTIVE_JOB_STATES = Set.of("QUEUED", "PREPARING", "RUNNING");
    private static final Set<String> TERMINAL_JOB_STATES = Set.of("PASS", "FAIL", "ERROR", "INVALID", "CANCELLED");

    private JobSourceSnapshotOwnership() { }

    /**
     * An opaque #473-managed handle paired with the exact #449 approval logical sourceDigest;
     * this digest is not a new tree checksum. The handle itself is never a path.
     */
    /**
     * Finalized source plus its approved compiled file-plan identity. A null
     * {@code filePlansSha256} with size {@code -1} records that no plans were approved;
     * size {@code -2} is a legacy binding that predates plan identity and must fail
     * closed for managed use rather than being read as absent plans.
     */
    record FinalizedManagedSource(String handle, String sourceDigest,
                                  String filePlansSha256, long filePlansSize) {
        FinalizedManagedSource {
            if (handle == null || !HANDLE.matcher(handle).matches())
                throw new IllegalArgumentException("Managed source handle is invalid");
            if (sourceDigest == null || !SOURCE_DIGEST.matcher(sourceDigest).matches())
                throw new IllegalArgumentException("Approval logical source digest is invalid");
            boolean absent = filePlansSha256 == null && filePlansSize == -1L;
            boolean unknown = filePlansSha256 == null && filePlansSize == -2L;
            boolean present = filePlansSha256 != null && SOURCE_DIGEST.matcher(filePlansSha256).matches()
                    && filePlansSize >= 1 && filePlansSize <= 128L * 1024L * 1024L;
            if (!absent && !unknown && !present)
                throw new IllegalArgumentException("Managed source file-plan identity is invalid");
        }

        /** No compiled plans were approved for this source. */
        FinalizedManagedSource(String handle, String sourceDigest) {
            this(handle, sourceDigest, null, -1L);
        }

        boolean filePlansIdentityKnown() { return filePlansSize != -2L; }
    }

    /** Immutable one-to-one binding. Replays may repeat this pair but may not retarget it. */
    record Binding(String jobId, FinalizedManagedSource source) {
        Binding {
            if (jobId == null || !JOB_ID.matcher(jobId).matches())
                throw new IllegalArgumentException("Job id is invalid");
            Objects.requireNonNull(source, "a finalized managed source is required");
        }
    }

    /** Transient immutable value captured after JobStore normalization and before source-store I/O. */
    record AdmissionIntent(String jobId, String digest, String originatingScheduleId, String submissionSource) {
        AdmissionIntent {
            if (jobId == null || !JOB_ID.matcher(jobId).matches())
                throw new IllegalArgumentException("Admission intent Job id is invalid");
            requireDigest(digest, "Admission intent digest is invalid");
            Objects.requireNonNull(submissionSource, "normalized submission source is required");
        }
    }

    enum LookupState { JOB_ABSENT_CONFIRMED, LEGACY_NO_BINDING, INVALID_METADATA, BOUND, RELEASED }

    /** A failed database read is thrown by the adapter and must be mapped to UNKNOWN, never to absence. */
    record Lookup(LookupState state, Binding binding) {
        Lookup {
            Objects.requireNonNull(state, "ownership lookup state is required");
            if ((state == LookupState.BOUND) != (binding != null))
                throw new IllegalArgumentException("Only a bound ownership lookup has a binding");
        }
    }

    static Lookup absentJob() { return new Lookup(LookupState.JOB_ABSENT_CONFIRMED, null); }

    /**
     * Adds one opaque finalized-source reference to the existing Job request summary. The resulting
     * value is stored in the same JobStore transaction as the QUEUED row; this method does not
     * finalize, lease, inspect, or delete the referenced source tree.
     */
    static String addBindingToRequestSummary(String summary, Binding binding, String admissionIntentDigest)
            throws Exception {
        Objects.requireNonNull(binding, "a single Job source binding is required");
        requireDigest(admissionIntentDigest, "Admission intent digest is invalid");
        if (summary == null || summary.isBlank())
            throw new IllegalArgumentException("Job request summary must be a JSON object");
        JsonNode parsed = ServerRuntime.JSON.readTree(summary);
        if (parsed == null || !parsed.isObject())
            throw new IllegalArgumentException("Job request summary must be a JSON object");

        JsonNode existing = parsed.get(SUMMARY_FIELD);
        if (existing != null) {
            PersistedOwnership persisted = decodeOwnership(existing);
            if (!persisted.binding().equals(binding)
                    || !constantTimeEquals(persisted.admissionIntentDigest(), admissionIntentDigest))
                throw new OwnershipConflictException();
            return ServerRuntime.JSON.writeValueAsString(parsed);
        }

        ObjectNode enriched = ((ObjectNode) parsed).deepCopy();
        ObjectNode value = enriched.putObject(SUMMARY_FIELD);
        value.put("schemaVersion", METADATA_VERSION);
        value.put("jobId", binding.jobId());
        value.put("handle", binding.source().handle());
        value.put("sourceDigest", binding.source().sourceDigest());
        if (binding.source().filePlansSha256() == null) value.putNull("filePlansSha256");
        else value.put("filePlansSha256", binding.source().filePlansSha256());
        value.put("filePlansSize", binding.source().filePlansSize());
        value.put("admissionIntentDigest", admissionIntentDigest);
        return ServerRuntime.JSON.writeValueAsString(enriched);
    }

    /**
     * Hashes the immutable accepted intent beside the source binding. Request IDs, source paths,
     * selected-source fingerprints and provenance fingerprints are intentionally excluded: the
     * sourceDigest already identifies approved bytes, and freshness data must not invalidate a
     * recovery after admission.
     */
    static String admissionIntentDigest(Job job, String requestSummary) throws Exception {
        if (job == null || job.request == null || job.command == null || job.packageId == null || job.principal == null)
            throw new IllegalArgumentException("A complete Job admission intent is required");

        ObjectNode intent = ServerRuntime.JSON.createObjectNode();
        intent.put("schemaVersion", ADMISSION_INTENT_VERSION);
        intent.put("jobId", job.id);
        intent.put("command", job.command);
        intent.put("packageId", job.packageId);
        intent.put("principal", job.principal);
        putNullable(intent, "submissionSource", job.submissionSource);
        putNullable(intent, "originatingScheduleId", job.originatingScheduleId);
        putNullable(intent, "scheduleOccurrenceId", job.scheduleOccurrenceId);
        putNullable(intent, "scheduleOwner", job.scheduleOwner);
        putNullable(intent, "executionPrincipal", job.executionPrincipal);
        putNullable(intent, "submittedBy", job.submittedBy);
        putNullable(intent, "triggeredBy", job.triggeredBy);
        putNullable(intent, "rerunOfJobId", job.rerunOfJobId);
        putNullable(intent, "replayIntent", job.replayIntent);
        putNullable(intent, "replayOwner", job.replayOwner);

        JsonNode executionSpec = job.executionSpec == null ? NullNode.instance
                : JobExecutionSpec.parse(job.executionSpec).value.deepCopy();
        if (executionSpec instanceof ObjectNode object) object.remove("sourceProvenance");
        intent.set("executionSpec", canonicalize(executionSpec));

        JsonNode workerRequest = ServerRuntime.JSON.valueToTree(job.request);
        if (!(workerRequest instanceof ObjectNode requestObject))
            throw new IllegalArgumentException("Worker request intent is unavailable");
        NON_INTENT_WORKER_FIELDS.forEach(requestObject::remove);
        intent.set("workerRequest", canonicalize(requestObject));
        intent.set("targetIdentity", job.targetIdentity == null ? NullNode.instance
                : canonicalize(ServerRuntime.JSON.valueToTree(job.targetIdentity)));

        JsonNode summaryNode = ServerRuntime.JSON.readTree(requestSummary);
        if (!(summaryNode instanceof ObjectNode summaryObject))
            throw new IllegalArgumentException("Job request summary must be a JSON object");
        summaryObject.remove(SUMMARY_FIELD);
        summaryObject.remove("sourceProvenance");
        intent.set("requestSummary", canonicalize(summaryObject));

        byte[] canonicalBytes = ServerRuntime.JSON.writeValueAsBytes(canonicalize(intent));
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonicalBytes));
    }

    static AdmissionIntent prepareAdmissionIntent(Job job, String requestSummary) throws Exception {
        return new AdmissionIntent(job.id, admissionIntentDigest(job, requestSummary),
                job.originatingScheduleId, job.submissionSource);
    }

    private static void putNullable(ObjectNode target, String name, String value) {
        if (value == null) target.putNull(name);
        else target.put(name, value);
    }

    private static JsonNode canonicalize(JsonNode value) {
        if (value == null || value.isNull()) return NullNode.instance;
        if (value instanceof ObjectNode object) {
            ObjectNode canonical = ServerRuntime.JSON.createObjectNode();
            ArrayList<String> names = new ArrayList<>();
            object.fieldNames().forEachRemaining(names::add);
            names.sort(String::compareTo);
            for (String name : names) canonical.set(name, canonicalize(object.get(name)));
            return canonical;
        }
        if (value instanceof ArrayNode array) {
            ArrayNode canonical = ServerRuntime.JSON.createArrayNode();
            for (JsonNode child : array) canonical.add(canonicalize(child));
            return canonical;
        }
        return value.deepCopy();
    }

    /** Reads the private metadata only; legacy summaries remain distinguishable from malformed data. */
    static Lookup fromRequestSummary(String summary) {
        if (summary == null || summary.isBlank()) return new Lookup(LookupState.INVALID_METADATA, null);
        try {
            JsonNode parsed = ServerRuntime.JSON.readTree(summary);
            if (parsed == null || !parsed.isObject()) return new Lookup(LookupState.INVALID_METADATA, null);
            JsonNode metadata = parsed.get(SUMMARY_FIELD);
            if (metadata == null) return new Lookup(LookupState.LEGACY_NO_BINDING, null);
            return new Lookup(LookupState.BOUND, decodeOwnership(metadata).binding());
        } catch (Exception malformed) {
            return new Lookup(LookupState.INVALID_METADATA, null);
        }
    }

    /** Returns the persisted admission-intent digest, or null when the summary has no binding. */
    static String admissionIntentDigest(String summary) {
        if (summary == null || summary.isBlank()) return null;
        try {
            JsonNode parsed = ServerRuntime.JSON.readTree(summary);
            if (parsed == null || !parsed.isObject() || parsed.get(SUMMARY_FIELD) == null) return null;
            return decodeOwnership(parsed.get(SUMMARY_FIELD)).admissionIntentDigest();
        } catch (Exception malformed) {
            return null;
        }
    }

    /** Returns BOUND only when the persisted Job intent exactly matches this retry. */
    static Lookup fromRequestSummary(String summary, String expectedAdmissionIntentDigest) {
        if (expectedAdmissionIntentDigest == null || !SOURCE_DIGEST.matcher(expectedAdmissionIntentDigest).matches())
            return new Lookup(LookupState.INVALID_METADATA, null);
        Lookup lookup = fromRequestSummary(summary);
        if (lookup.state() != LookupState.BOUND) return lookup;
        try {
            JsonNode parsed = ServerRuntime.JSON.readTree(summary);
            PersistedOwnership persisted = decodeOwnership(parsed.path(SUMMARY_FIELD));
            return constantTimeEquals(persisted.admissionIntentDigest(), expectedAdmissionIntentDigest)
                    ? lookup : new Lookup(LookupState.INVALID_METADATA, null);
        } catch (Exception malformed) {
            return new Lookup(LookupState.INVALID_METADATA, null);
        }
    }

    private record PersistedOwnership(Binding binding, String admissionIntentDigest) { }

    private static PersistedOwnership decodeOwnership(JsonNode metadata) {
        if (metadata == null || !metadata.isObject())
            throw new IllegalArgumentException("Source ownership metadata is invalid");
        String version = metadata.path("schemaVersion").asText(null);
        boolean legacy = LEGACY_METADATA_VERSION.equals(version);
        if (!legacy && !METADATA_VERSION.equals(version))
            throw new IllegalArgumentException("Source ownership metadata is invalid");
        if (metadata.size() != (legacy ? 5 : 7))
            throw new IllegalArgumentException("Source ownership metadata is invalid");
        for (String field : Set.of("schemaVersion", "jobId", "handle", "sourceDigest", "admissionIntentDigest"))
            if (!metadata.path(field).isTextual())
                throw new IllegalArgumentException("Source ownership metadata is incomplete");
        String filePlansSha256 = null;
        long filePlansSize = -2L;
        if (!legacy) {
            JsonNode plansDigest = metadata.get("filePlansSha256");
            JsonNode plansSize = metadata.get("filePlansSize");
            if (plansDigest == null || plansSize == null || !plansSize.canConvertToLong()
                    || (!plansDigest.isNull() && !plansDigest.isTextual()))
                throw new IllegalArgumentException("Source ownership metadata is incomplete");
            filePlansSha256 = plansDigest.isNull() ? null : plansDigest.asText();
            filePlansSize = plansSize.asLong();
        }
        FinalizedManagedSource source = new FinalizedManagedSource(
                metadata.path("handle").asText(), metadata.path("sourceDigest").asText(),
                filePlansSha256, filePlansSize);
        Binding binding = new Binding(metadata.path("jobId").asText(), source);
        String admissionIntentDigest = metadata.path("admissionIntentDigest").asText();
        requireDigest(admissionIntentDigest, "Admission intent digest is invalid");
        return new PersistedOwnership(binding, admissionIntentDigest);
    }

    private static void requireDigest(String digest, String message) {
        if (digest == null || !SOURCE_DIGEST.matcher(digest).matches()) throw new IllegalArgumentException(message);
    }

    private static boolean constantTimeEquals(String left, String right) {
        return left != null && right != null && MessageDigest.isEqual(
                left.getBytes(StandardCharsets.US_ASCII), right.getBytes(StandardCharsets.US_ASCII));
    }

    /** Idempotent recovery returns the same binding; any different handle or digest is a conflict. */
    static Binding bind(Binding existing, String jobId, FinalizedManagedSource source) {
        Binding requested = new Binding(jobId, source);
        if (existing == null) return requested;
        if (!existing.equals(requested)) throw new OwnershipConflictException();
        return existing;
    }

    enum AdmissionCommit { ACCEPTED, REJECTED, UNKNOWN }
    enum JobState { ACTIVE, TERMINAL, ABSENT_CONFIRMED, UNKNOWN }
    /** QUIESCENT means no Worker/Tool process can still read the tree, including descendants. */
    enum ProcessState { QUIESCENT, ACTIVE, UNKNOWN }
    enum ResultFinalization { NOT_APPLICABLE, COMPLETE, PENDING, UNKNOWN }
    enum Disposition { RETAIN, QUARANTINE, RELEASE }

    enum Reason {
        ACTIVE_JOB("ATT-SNAPSHOT-OWNER-ACTIVE-JOB", "The accepted Job is still active; keep its source snapshot."),
        ACTIVE_PROCESS("ATT-SNAPSHOT-OWNER-ACTIVE-PROCESS", "A tracked Worker or Tool process may still read the source snapshot."),
        RESULT_FINALIZATION_PENDING("ATT-SNAPSHOT-OWNER-RESULT-PENDING", "Job result or artifact finalization is still pending; keep the source snapshot."),
        RESULT_FINALIZATION_UNKNOWN("ATT-SNAPSHOT-OWNER-RESULT-UNKNOWN", "Job result or artifact finalization is uncertain; retain the source snapshot for reconciliation."),
        COMMIT_UNKNOWN("ATT-SNAPSHOT-OWNER-COMMIT-UNKNOWN", "Admission outcome is uncertain; retain the source snapshot for reconciliation."),
        JOB_STATE_UNKNOWN("ATT-SNAPSHOT-OWNER-JOB-STATE-UNKNOWN", "Persisted Job state is unavailable or incomplete; retain the source snapshot."),
        PROCESS_STATE_UNKNOWN("ATT-SNAPSHOT-OWNER-PROCESS-UNKNOWN", "Process quiescence is unproven; retain the source snapshot."),
        CONFLICTING_EVIDENCE("ATT-SNAPSHOT-OWNER-EVIDENCE-CONFLICT", "Admission and Job metadata disagree; retain the source snapshot for operator review."),
        ADMISSION_REJECTED("ATT-SNAPSHOT-OWNER-ADMISSION-REJECTED", "Admission was rejected and no Job or source reader remains; the snapshot can be released."),
        TERMINAL_QUIESCENT("ATT-SNAPSHOT-OWNER-TERMINAL-QUIESCENT", "The Job is terminal and all source readers are quiescent; the snapshot can be released.");

        private final String code;
        private final String summary;
        Reason(String code, String summary) { this.code = code; this.summary = summary; }
        String code() { return code; }
        String summary() { return summary; }
    }

    record Evidence(AdmissionCommit admissionCommit, JobState jobState, ProcessState processState,
                    ResultFinalization resultFinalization) {
        Evidence {
            Objects.requireNonNull(admissionCommit, "admission commit state is required");
            Objects.requireNonNull(jobState, "Job state is required");
            Objects.requireNonNull(processState, "process state is required");
            Objects.requireNonNull(resultFinalization, "result finalization state is required");
        }
    }

    record Assessment(Disposition disposition, Reason reason) {
        Assessment {
            Objects.requireNonNull(disposition, "disposition is required");
            Objects.requireNonNull(reason, "reason is required");
        }
    }

    /** Maps existing JobStore status values; a missing row is distinct from a failed lookup. */
    static JobState jobState(String persistedStatus, boolean absenceConfirmed) {
        if (persistedStatus == null) return absenceConfirmed ? JobState.ABSENT_CONFIRMED : JobState.UNKNOWN;
        if (absenceConfirmed) throw new IllegalArgumentException("A present Job row cannot also be confirmed absent");
        if (ACTIVE_JOB_STATES.contains(persistedStatus)) return JobState.ACTIVE;
        if (TERMINAL_JOB_STATES.contains(persistedStatus)) return JobState.TERMINAL;
        return JobState.UNKNOWN;
    }

    /**
     * Releases only a definitely rejected admission with a confirmed absent Job,
     * or an accepted terminal Job whose process fence is positively quiescent and
     * whose result/artifact finalization is durably complete.
     * This decision does not delete data; callers must apply it under their own
     * storage/metadata transaction and honor RETAIN/QUARANTINE without cleanup.
     */
    static Assessment reconcile(Binding binding, Evidence evidence) {
        Objects.requireNonNull(binding, "a single Job source binding is required");
        Objects.requireNonNull(evidence, "reconciliation evidence is required");

        if (evidence.admissionCommit() == AdmissionCommit.UNKNOWN)
            return assessment(Disposition.QUARANTINE, Reason.COMMIT_UNKNOWN);
        if (evidence.jobState() == JobState.UNKNOWN)
            return assessment(Disposition.QUARANTINE, Reason.JOB_STATE_UNKNOWN);
        if (evidence.processState() == ProcessState.UNKNOWN)
            return assessment(Disposition.QUARANTINE, Reason.PROCESS_STATE_UNKNOWN);

        if (evidence.admissionCommit() == AdmissionCommit.REJECTED) {
            if (evidence.jobState() == JobState.ABSENT_CONFIRMED
                    && evidence.processState() == ProcessState.QUIESCENT
                    && evidence.resultFinalization() == ResultFinalization.NOT_APPLICABLE)
                return assessment(Disposition.RELEASE, Reason.ADMISSION_REJECTED);
            return assessment(Disposition.QUARANTINE, Reason.CONFLICTING_EVIDENCE);
        }

        if (evidence.jobState() == JobState.ABSENT_CONFIRMED)
            return assessment(Disposition.QUARANTINE, Reason.CONFLICTING_EVIDENCE);
        if (evidence.processState() == ProcessState.ACTIVE)
            return assessment(Disposition.RETAIN, Reason.ACTIVE_PROCESS);
        if (evidence.jobState() == JobState.ACTIVE)
            return assessment(Disposition.RETAIN, Reason.ACTIVE_JOB);
        if (evidence.jobState() == JobState.TERMINAL) {
            if (evidence.resultFinalization() == ResultFinalization.PENDING)
                return assessment(Disposition.RETAIN, Reason.RESULT_FINALIZATION_PENDING);
            if (evidence.resultFinalization() == ResultFinalization.UNKNOWN)
                return assessment(Disposition.QUARANTINE, Reason.RESULT_FINALIZATION_UNKNOWN);
            if (evidence.resultFinalization() != ResultFinalization.COMPLETE)
                return assessment(Disposition.QUARANTINE, Reason.CONFLICTING_EVIDENCE);
            return assessment(Disposition.RELEASE, Reason.TERMINAL_QUIESCENT);
        }
        return assessment(Disposition.QUARANTINE, Reason.CONFLICTING_EVIDENCE);
    }

    private static Assessment assessment(Disposition disposition, Reason reason) {
        return new Assessment(disposition, reason);
    }

    static final class OwnershipConflictException extends IllegalStateException {
        OwnershipConflictException() { super("A Job source binding cannot be reassigned"); }
    }
}
