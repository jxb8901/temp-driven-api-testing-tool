package att.worker;

import att.exec.SourceSnapshotIsolation;
import att.server.api.WorkerRequest;
import java.io.IOException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Pins the current fail-closed Worker boundary while #473/#450 coordinate a shared managed-handle
 * resolver. These tests deliberately do not introduce a second Worker request or handle protocol.
 */
class WorkerManagedSourceHandoffGapTest {
    @Test void sourceTreeEnvelopeWithoutArchiveIsRejectedBeforeAnyFallback() {
        WorkerRequest request = new WorkerRequest();
        request.protocolVersion = WorkerRequest.SOURCE_SNAPSHOT_PROTOCOL;
        request.jobId = "J0123456789ABCDEF";
        request.packageRoot = "/mutable/live-package";
        request.sourceSnapshotDirectory = "/unresolved-managed-source";
        request.sourceSnapshotArchiveSha256 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        request.sourceSnapshotConfigPath = "config/config.yaml";

        IOException failure = assertThrows(IOException.class, () -> WorkerSourceSnapshot.stage(request));

        assertEquals("The accepted source snapshot request is incomplete", failure.getMessage());
    }

    @Test void completeArchiveEnvelopeRequiresTheDeclaredWorkerIsolationBoundaryBeforePathReads() {
        String prior = System.getProperty(SourceSnapshotIsolation.WORKER_PROPERTY);
        System.clearProperty(SourceSnapshotIsolation.WORKER_PROPERTY);
        try {
            WorkerRequest request = new WorkerRequest();
            request.protocolVersion = WorkerRequest.SOURCE_SNAPSHOT_PROTOCOL;
            request.jobId = "J0123456789ABCDEF";
            request.packageRoot = "/mutable/live-package";
            request.registeredPackageId = "R0123456789ABCDEF0123456789ABCDEF";
            request.sourceSnapshotArchivePath = "/not-opened/snapshot.zip";
            request.sourceSnapshotArchiveSha256 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
            request.sourceSnapshotDirectory = "/not-opened/snapshot-tree";
            request.sourceSnapshotConfigPath = "config/config.yaml";

            IOException failure = assertThrows(IOException.class, () -> WorkerSourceSnapshot.stage(request));

            assertEquals("Accepted source execution requires an OS-enforced Worker sandbox", failure.getMessage());
        } finally {
            if (prior == null) System.clearProperty(SourceSnapshotIsolation.WORKER_PROPERTY);
            else System.setProperty(SourceSnapshotIsolation.WORKER_PROPERTY, prior);
        }
    }
}
