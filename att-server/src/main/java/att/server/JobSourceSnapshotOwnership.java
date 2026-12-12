package att.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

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
    private static final String METADATA_VERSION = "att-job-source-snapshot/v1";
    private static final Pattern JOB_ID = Pattern.compile("J[A-F0-9]{16}");
    private static final Pattern HANDLE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");
    private static final Pattern SOURCE_DIGEST = Pattern.compile("[a-f0-9]{64}");
    private static final Set<String> ACTIVE_JOB_STATES = Set.of("QUEUED", "PREPARING", "RUNNING");
    private static final Set<String> TERMINAL_JOB_STATES = Set.of("PASS", "FAIL", "ERROR", "INVALID", "CANCELLED");

    private JobSourceSnapshotOwnership() { }

    /**
     * An opaque #473-managed handle paired with the exact #449 approval logical sourceDigest;
     * this digest is not a new tree checksum. The handle itself is never a path.
     */
    record FinalizedManagedSource(String handle, String sourceDigest) {
        FinalizedManagedSource {
            if (handle == null || !HANDLE.matcher(handle).matches())
                throw new IllegalArgumentException("Managed source handle is invalid");
            if (sourceDigest == null || !SOURCE_DIGEST.matcher(sourceDigest).matches())
                throw new IllegalArgumentException("Approval logical source digest is invalid");
        }
    }

    /** Immutable one-to-one binding. Replays may repeat this pair but may not retarget it. */
    record Binding(String jobId, FinalizedManagedSource source) {
        Binding {
            if (jobId == null || !JOB_ID.matcher(jobId).matches())
                throw new IllegalArgumentException("Job id is invalid");
            Objects.requireNonNull(source, "a finalized managed source is required");
        }
    }

    enum LookupState { JOB_ABSENT_CONFIRMED, LEGACY_NO_BINDING, INVALID_METADATA, BOUND }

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
    static String addBindingToRequestSummary(String summary, Binding binding) throws Exception {
        Objects.requireNonNull(binding, "a single Job source binding is required");
        if (summary == null || summary.isBlank())
            throw new IllegalArgumentException("Job request summary must be a JSON object");
        JsonNode parsed = ServerRuntime.JSON.readTree(summary);
        if (parsed == null || !parsed.isObject())
            throw new IllegalArgumentException("Job request summary must be a JSON object");

        JsonNode existing = parsed.get(SUMMARY_FIELD);
        if (existing != null) {
            Binding persisted = decodeBinding(existing);
            if (!persisted.equals(binding)) throw new OwnershipConflictException();
            return ServerRuntime.JSON.writeValueAsString(parsed);
        }

        ObjectNode enriched = ((ObjectNode) parsed).deepCopy();
        ObjectNode value = enriched.putObject(SUMMARY_FIELD);
        value.put("schemaVersion", METADATA_VERSION);
        value.put("jobId", binding.jobId());
        value.put("handle", binding.source().handle());
        value.put("sourceDigest", binding.source().sourceDigest());
        return ServerRuntime.JSON.writeValueAsString(enriched);
    }

    /** Reads the private metadata only; legacy summaries remain distinguishable from malformed data. */
    static Lookup fromRequestSummary(String summary) {
        if (summary == null || summary.isBlank()) return new Lookup(LookupState.INVALID_METADATA, null);
        try {
            JsonNode parsed = ServerRuntime.JSON.readTree(summary);
            if (parsed == null || !parsed.isObject()) return new Lookup(LookupState.INVALID_METADATA, null);
            JsonNode metadata = parsed.get(SUMMARY_FIELD);
            if (metadata == null) return new Lookup(LookupState.LEGACY_NO_BINDING, null);
            return new Lookup(LookupState.BOUND, decodeBinding(metadata));
        } catch (Exception malformed) {
            return new Lookup(LookupState.INVALID_METADATA, null);
        }
    }

    private static Binding decodeBinding(JsonNode metadata) {
        if (metadata == null || !metadata.isObject() || metadata.size() != 4
                || !METADATA_VERSION.equals(metadata.path("schemaVersion").asText(null)))
            throw new IllegalArgumentException("Source ownership metadata is invalid");
        for (String field : Set.of("schemaVersion", "jobId", "handle", "sourceDigest"))
            if (!metadata.path(field).isTextual())
                throw new IllegalArgumentException("Source ownership metadata is incomplete");
        FinalizedManagedSource source = new FinalizedManagedSource(
                metadata.path("handle").asText(), metadata.path("sourceDigest").asText());
        return new Binding(metadata.path("jobId").asText(), source);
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
