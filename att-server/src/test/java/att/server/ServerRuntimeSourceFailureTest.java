package att.server;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InvalidClassException;

import static org.junit.jupiter.api.Assertions.*;

class ServerRuntimeSourceFailureTest {
    @Test void snapshotAdmissionMapsStaleSizeAndInternalFailuresWithoutDroppingTheirCauses() {
        att.server.api.source.SourceManagementContracts.StaleSourceException stale=
                new att.server.api.source.SourceManagementContracts.StaleSourceException();
        Exception staleMapped=ServerRuntime.sourceSnapshotAdmissionFailure("req-stale",stale);
        assertInstanceOf(ServerRuntime.JobConflictException.class,staleMapped);
        assertEquals("ATT-SOURCE-REVISION-STALE",((ServerRuntime.JobConflictException)staleMapped).code);
        assertSame(stale,staleMapped.getCause());

        JobSourceClosureStore.SnapshotSizeLimitException tooLarge=new JobSourceClosureStore.SnapshotSizeLimitException("ATT-SOURCE-SNAPSHOT-MANIFEST-LIMIT",
                "manifest too large");
        Exception sizeMapped=ServerRuntime.sourceSnapshotAdmissionFailure("req-size",tooLarge);
        assertInstanceOf(ServerRuntime.SubmissionFailureException.class,sizeMapped);
        assertEquals(413,((ServerRuntime.SubmissionFailureException)sizeMapped).status);
        assertEquals(tooLarge.code,((ServerRuntime.SubmissionFailureException)sizeMapped).code);
        assertSame(tooLarge,sizeMapped.getCause());

        IOException restore=new IOException("archive restore failed");
        Exception internalMapped=ServerRuntime.sourceSnapshotAdmissionFailure("req-restore",restore);
        assertInstanceOf(ServerRuntime.SubmissionFailureException.class,internalMapped);
        assertEquals(500,((ServerRuntime.SubmissionFailureException)internalMapped).status);
        assertEquals("ATT-SERVER-SOURCE-SNAPSHOT-FAILED",((ServerRuntime.SubmissionFailureException)internalMapped).code);
        assertSame(restore,internalMapped.getCause());
        assertFalse(((ServerRuntime.SubmissionFailureException)internalMapped).summary.contains("archive restore failed"));
    }

    @Test void protectedAdmissionLogKeepsRequestStageCauseAndSuppressedStackWithoutSecrets() {
        IOException cause=new IOException("token: visible-canary");
        IllegalStateException failure=new IllegalStateException("snapshot restore failed",cause);
        failure.addSuppressed(new IOException("password=visible-canary"));

        String message=ServerRuntime.protectedSubmissionFailure("req-2026-12-08","source-snapshot.restore",failure);

        assertTrue(message.contains("requestId=req-2026-12-08"));
        assertTrue(message.contains("stage=source-snapshot.restore"));
        assertTrue(message.contains("Caused by:"));
        assertTrue(message.contains("Suppressed:"));
        assertTrue(message.contains("stackTrace:"));
        assertFalse(message.contains("visible-canary"),message);
    }


    @Test void compiledPlanRestoreFailureKeepsInvalidClassCauseAndDoesNotMasqueradeAsStaleSource() {
        InvalidClassException rejected=new InvalidClassException("Unsupported compiled plan class","[B");
        IOException restore=new IOException("The compiled File-expression snapshot could not be restored",rejected);

        Exception mapped=ServerRuntime.sourceSnapshotAdmissionFailure("req-numeric-plan",restore);
        String protectedLog=ServerRuntime.protectedSubmissionFailure("req-numeric-plan","source-snapshot.admission",restore);

        assertInstanceOf(ServerRuntime.SubmissionFailureException.class,mapped);
        assertEquals("ATT-SERVER-SOURCE-SNAPSHOT-FAILED",((ServerRuntime.SubmissionFailureException)mapped).code);
        assertSame(restore,mapped.getCause());
        assertFalse(((ServerRuntime.SubmissionFailureException)mapped).summary.contains("InvalidClassException"));
        assertTrue(((ServerRuntime.SubmissionFailureException)mapped).summary.contains("Revalidate the selected Package sources"));
        assertTrue(protectedLog.contains("requestId=req-numeric-plan"),protectedLog);
        assertTrue(protectedLog.contains("stage=source-snapshot.admission"),protectedLog);
        assertTrue(protectedLog.contains("InvalidClassException"),protectedLog);
        assertTrue(protectedLog.contains("java.io.InvalidClassException: Unsupported compiled plan class; [B"),protectedLog);
    }

    @Test void malformedCorrelationIdentifiersAreNotCopiedIntoProtectedLogs() {
        String message=ServerRuntime.protectedSubmissionFailure("bad\nrequest-id","source-snapshot.admission",
                new IOException("capture failed"));
        assertTrue(message.contains("requestId=unavailable"));
        assertFalse(message.contains("bad\nrequest-id"));
    }

    @Test void workerCauseTraceIsCorrelatedAndSecretProtected() {
        String trace="java.io.IOException: source failed\n"
                +"\tat att.worker.SourceCapture.capture(SourceCapture.java:17)\n"
                +"Caused by: java.lang.IllegalStateException: token=visible-canary\n"
                +"\t... 1 more\nSuppressed: java.io.IOException: cleanup failed\n";
        String message=ServerRuntime.protectedWorkerFailureText("req-worker-7","source-closure.worker",trace);

        assertTrue(message.contains("requestId=req-worker-7"));
        assertTrue(message.contains("stage=source-closure.worker"));
        assertTrue(message.contains("Caused by:"));
        assertTrue(message.contains("Suppressed:"));
        assertFalse(message.contains("visible-canary"),message);
    }
}
