package att.server;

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
    private static final Pattern JOB_ID = Pattern.compile("J[A-F0-9]{16}");
    private static final Pattern HANDLE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");
    private static final Pattern SHA256 = Pattern.compile("[a-f0-9]{64}");
    private static final Set<String> ACTIVE_JOB_STATES = Set.of("QUEUED", "PREPARING", "RUNNING");
    private static final Set<String> TERMINAL_JOB_STATES = Set.of("PASS", "FAIL", "ERROR", "INVALID", "CANCELLED");

    private JobSourceSnapshotOwnership() { }

    /** An opaque managed-storage key and digest for one already finalized tree; never a path. */
    record FinalizedManagedSource(String handle, String sha256) {
        FinalizedManagedSource {
            if (handle == null || !HANDLE.matcher(handle).matches())
                throw new IllegalArgumentException("Managed source handle is invalid");
            if (sha256 == null || !SHA256.matcher(sha256).matches())
                throw new IllegalArgumentException("Managed source digest is invalid");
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
    enum Disposition { RETAIN, QUARANTINE, RELEASE }

    enum Reason {
        ACTIVE_JOB("ATT-SNAPSHOT-OWNER-ACTIVE-JOB", "The accepted Job is still active; keep its source snapshot."),
        ACTIVE_PROCESS("ATT-SNAPSHOT-OWNER-ACTIVE-PROCESS", "A tracked Worker or Tool process may still read the source snapshot."),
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

    record Evidence(AdmissionCommit admissionCommit, JobState jobState, ProcessState processState) {
        Evidence {
            Objects.requireNonNull(admissionCommit, "admission commit state is required");
            Objects.requireNonNull(jobState, "Job state is required");
            Objects.requireNonNull(processState, "process state is required");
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
     * or an accepted terminal Job whose process fence is positively quiescent.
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
                    && evidence.processState() == ProcessState.QUIESCENT)
                return assessment(Disposition.RELEASE, Reason.ADMISSION_REJECTED);
            return assessment(Disposition.QUARANTINE, Reason.CONFLICTING_EVIDENCE);
        }

        if (evidence.jobState() == JobState.ABSENT_CONFIRMED)
            return assessment(Disposition.QUARANTINE, Reason.CONFLICTING_EVIDENCE);
        if (evidence.processState() == ProcessState.ACTIVE)
            return assessment(Disposition.RETAIN, Reason.ACTIVE_PROCESS);
        if (evidence.jobState() == JobState.ACTIVE)
            return assessment(Disposition.RETAIN, Reason.ACTIVE_JOB);
        if (evidence.jobState() == JobState.TERMINAL)
            return assessment(Disposition.RELEASE, Reason.TERMINAL_QUIESCENT);
        return assessment(Disposition.QUARANTINE, Reason.CONFLICTING_EVIDENCE);
    }

    private static Assessment assessment(Disposition disposition, Reason reason) {
        return new Assessment(disposition, reason);
    }

    static final class OwnershipConflictException extends IllegalStateException {
        OwnershipConflictException() { super("A Job source binding cannot be reassigned"); }
    }
}
