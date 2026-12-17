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

        att.template.FileExpressionResolver.FileExpressionPlanException filePlan=
                att.template.FileExpressionResolver.FileExpressionPlanException.io(
                        "ATT-FILE-PLAN-SOURCE-INTEGRITY","flows/CTI_HK/Pacs008.xml","./Pacs008.xml",
                        "flows/CTI_HK/template.yaml#actions[call]","FILE_PLAN_REBUILD",
                        "Unable to compile approved file reference flows/CTI_HK/Pacs008.xml");
        Exception fileMapped=ServerRuntime.sourceSnapshotAdmissionFailure("req-file-plan",filePlan);
        assertInstanceOf(ServerRuntime.SubmissionFailureException.class,fileMapped);
        assertEquals("ATT-FILE-PLAN-SOURCE-INTEGRITY",((ServerRuntime.SubmissionFailureException)fileMapped).code);
        assertTrue(((ServerRuntime.SubmissionFailureException)fileMapped).summary.contains("flows/CTI_HK/Pacs008.xml"));
        assertSame(filePlan,fileMapped.getCause());

        att.template.FileExpressionResolver.FileExpressionPlanException incompatible=
                att.template.FileExpressionResolver.FileExpressionPlanException.io(
                        "ATT-FILE-PLAN-ENGINE-INCOMPATIBLE",null,null,null,"FILE_PLAN_REBUILD",
                        "Approved File-expression references require Engine 9.9.9");
        Exception incompatibleMapped=ServerRuntime.sourceSnapshotAdmissionFailure("req-engine",incompatible);
        assertInstanceOf(ServerRuntime.JobConflictException.class,incompatibleMapped);
        assertEquals("ATT-FILE-PLAN-ENGINE-INCOMPATIBLE",((ServerRuntime.JobConflictException)incompatibleMapped).code);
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

    @Test void unexpectedJobFailureRetainsCauseChainWithJobAndProcessCorrelation() {
        IOException cause=new IOException("password=visible-canary");
        IllegalStateException failure=new IllegalStateException("transport failed",cause);
        failure.addSuppressed(new IOException("worker stream close failed"));

        String message=ServerRuntime.protectedJobFailureText("req-job-7","J7",1234L,"payments",
                "worker.transport",failure);

        assertTrue(message.contains("requestId=req-job-7"),message);
        assertTrue(message.contains("jobId=J7"),message);
        assertTrue(message.contains("pid=1234"),message);
        assertTrue(message.contains("packageId=payments"),message);
        assertTrue(message.contains("stage=worker.transport"),message);
        assertTrue(message.contains("Caused by:"),message);
        assertTrue(message.contains("Suppressed:"),message);
        assertFalse(message.contains("visible-canary"),message);
    }
}
