package att.server;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class JobSourceSnapshotOwnershipTest {
    private static final String JOB = "J0123456789ABCDEF";
    private static final JobSourceSnapshotOwnership.FinalizedManagedSource SOURCE =
            new JobSourceSnapshotOwnership.FinalizedManagedSource("tree-0123456789", "a".repeat(64));
    private static final JobSourceSnapshotOwnership.Binding BINDING =
            new JobSourceSnapshotOwnership.Binding(JOB, SOURCE);

    @Test void bindingIsIdempotentAndCannotBeRetargeted() {
        assertEquals(BINDING, JobSourceSnapshotOwnership.bind(null, JOB, SOURCE));
        assertSame(BINDING, JobSourceSnapshotOwnership.bind(BINDING, JOB, SOURCE));
        assertThrows(JobSourceSnapshotOwnership.OwnershipConflictException.class,
                () -> JobSourceSnapshotOwnership.bind(BINDING, JOB,
                        new JobSourceSnapshotOwnership.FinalizedManagedSource("tree-new", "b".repeat(64))));
        assertThrows(IllegalArgumentException.class,
                () -> new JobSourceSnapshotOwnership.FinalizedManagedSource("../tree", "a".repeat(64)));
    }

    @Test void activeJobRetainsOneSnapshotAndTerminalQuiescenceAllowsRelease() {
        var active = JobSourceSnapshotOwnership.reconcile(BINDING, evidence(
                JobSourceSnapshotOwnership.AdmissionCommit.ACCEPTED,
                JobSourceSnapshotOwnership.JobState.ACTIVE,
                JobSourceSnapshotOwnership.ProcessState.QUIESCENT));
        assertEquals(JobSourceSnapshotOwnership.Disposition.RETAIN, active.disposition());
        assertEquals(JobSourceSnapshotOwnership.Reason.ACTIVE_JOB, active.reason());

        var finished = JobSourceSnapshotOwnership.reconcile(BINDING, evidence(
                JobSourceSnapshotOwnership.AdmissionCommit.ACCEPTED,
                JobSourceSnapshotOwnership.JobState.TERMINAL,
                JobSourceSnapshotOwnership.ProcessState.QUIESCENT));
        assertEquals(JobSourceSnapshotOwnership.Disposition.RELEASE, finished.disposition());
        assertEquals(JobSourceSnapshotOwnership.Reason.TERMINAL_QUIESCENT, finished.reason());
    }

    @Test void uncertainCommitAndProcessEvidenceQuarantineWithoutRelease() {
        var uncertainCommit = JobSourceSnapshotOwnership.reconcile(BINDING, evidence(
                JobSourceSnapshotOwnership.AdmissionCommit.UNKNOWN,
                JobSourceSnapshotOwnership.JobState.UNKNOWN,
                JobSourceSnapshotOwnership.ProcessState.UNKNOWN));
        assertEquals(JobSourceSnapshotOwnership.Disposition.QUARANTINE, uncertainCommit.disposition());
        assertEquals(JobSourceSnapshotOwnership.Reason.COMMIT_UNKNOWN, uncertainCommit.reason());

        var uncertainProcess = JobSourceSnapshotOwnership.reconcile(BINDING, evidence(
                JobSourceSnapshotOwnership.AdmissionCommit.ACCEPTED,
                JobSourceSnapshotOwnership.JobState.TERMINAL,
                JobSourceSnapshotOwnership.ProcessState.UNKNOWN));
        assertEquals(JobSourceSnapshotOwnership.Disposition.QUARANTINE, uncertainProcess.disposition());
        assertEquals(JobSourceSnapshotOwnership.Reason.PROCESS_STATE_UNKNOWN, uncertainProcess.reason());
    }

    @Test void rejectedAdmissionReleasesOnlyAfterPositiveAbsenceAndQuiescence() {
        var rejected = JobSourceSnapshotOwnership.reconcile(BINDING, evidence(
                JobSourceSnapshotOwnership.AdmissionCommit.REJECTED,
                JobSourceSnapshotOwnership.JobState.ABSENT_CONFIRMED,
                JobSourceSnapshotOwnership.ProcessState.QUIESCENT));
        assertEquals(JobSourceSnapshotOwnership.Disposition.RELEASE, rejected.disposition());

        var missingProcessProof = JobSourceSnapshotOwnership.reconcile(BINDING, evidence(
                JobSourceSnapshotOwnership.AdmissionCommit.REJECTED,
                JobSourceSnapshotOwnership.JobState.ABSENT_CONFIRMED,
                JobSourceSnapshotOwnership.ProcessState.UNKNOWN));
        assertEquals(JobSourceSnapshotOwnership.Disposition.QUARANTINE, missingProcessProof.disposition());

        var conflictingJob = JobSourceSnapshotOwnership.reconcile(BINDING, evidence(
                JobSourceSnapshotOwnership.AdmissionCommit.REJECTED,
                JobSourceSnapshotOwnership.JobState.ACTIVE,
                JobSourceSnapshotOwnership.ProcessState.QUIESCENT));
        assertEquals(JobSourceSnapshotOwnership.Disposition.QUARANTINE, conflictingJob.disposition());
    }

    @Test void cancellationAndRestartRequireIdentityAwareProcessQuiescence() {
        assertEquals(JobSourceSnapshotOwnership.Disposition.RELEASE,
                JobSourceSnapshotOwnership.reconcile(BINDING, evidence(
                        JobSourceSnapshotOwnership.AdmissionCommit.ACCEPTED,
                        JobSourceSnapshotOwnership.jobState("CANCELLED", false),
                        JobSourceSnapshotOwnership.ProcessState.QUIESCENT)).disposition());

        var cancelledWithLiveDescendant = JobSourceSnapshotOwnership.reconcile(BINDING, evidence(
                JobSourceSnapshotOwnership.AdmissionCommit.ACCEPTED,
                JobSourceSnapshotOwnership.jobState("CANCELLED", false),
                JobSourceSnapshotOwnership.ProcessState.ACTIVE));
        assertEquals(JobSourceSnapshotOwnership.Disposition.RETAIN, cancelledWithLiveDescendant.disposition());
        assertEquals(JobSourceSnapshotOwnership.Reason.ACTIVE_PROCESS, cancelledWithLiveDescendant.reason());

        var afterRestartBeforeProcessProof = JobSourceSnapshotOwnership.reconcile(BINDING, evidence(
                JobSourceSnapshotOwnership.AdmissionCommit.ACCEPTED,
                JobSourceSnapshotOwnership.jobState("RUNNING", false),
                JobSourceSnapshotOwnership.ProcessState.UNKNOWN));
        assertEquals(JobSourceSnapshotOwnership.Disposition.QUARANTINE, afterRestartBeforeProcessProof.disposition());

        var recoveredInterruptedJob = JobSourceSnapshotOwnership.reconcile(BINDING, evidence(
                JobSourceSnapshotOwnership.AdmissionCommit.ACCEPTED,
                JobSourceSnapshotOwnership.jobState("ERROR", false),
                JobSourceSnapshotOwnership.ProcessState.QUIESCENT));
        assertEquals(JobSourceSnapshotOwnership.Disposition.RELEASE, recoveredInterruptedJob.disposition());
        assertEquals(JobSourceSnapshotOwnership.JobState.UNKNOWN,
                JobSourceSnapshotOwnership.jobState(null, false));
        assertEquals(JobSourceSnapshotOwnership.JobState.ABSENT_CONFIRMED,
                JobSourceSnapshotOwnership.jobState(null, true));
    }

    private static JobSourceSnapshotOwnership.Evidence evidence(
            JobSourceSnapshotOwnership.AdmissionCommit commit,
            JobSourceSnapshotOwnership.JobState job,
            JobSourceSnapshotOwnership.ProcessState process) {
        return new JobSourceSnapshotOwnership.Evidence(commit, job, process);
    }
}
