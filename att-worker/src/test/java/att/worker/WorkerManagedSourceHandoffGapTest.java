package att.worker;

import att.exec.SourceSnapshotIsolation;
import att.server.api.WorkerRequest;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Pins the current fail-closed Worker boundary while #473/#450 coordinate a shared managed-handle
 * resolver. These tests deliberately do not introduce a second Worker request or handle protocol.
 */
class WorkerManagedSourceHandoffGapTest {
    @TempDir Path temp;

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

    @Test void serverStagedManagedTreeCannotBeTreatedAsAnOwnedWorkerSnapshot() throws Exception {
        Path staged=Files.createDirectories(temp.resolve(".att-live-source-candidate"));
        Path packageRoot=Files.createDirectories(staged.resolve("package/templates"));
        Path configRoot=Files.createDirectories(staged.resolve("config"));
        Path config=configRoot.resolve("config.yaml");
        Files.write(packageRoot.resolve("use.yaml"),"name: approved\n".getBytes(StandardCharsets.UTF_8));
        Files.write(config,"schemaVersion: att-runtime/v1\nenvironment: SIT\n".getBytes(StandardCharsets.UTF_8));
        Path resolvedPackageRoot=staged.resolve("package");

        WorkerRequest request=new WorkerRequest();
        request.protocolVersion=WorkerRequest.SOURCE_SNAPSHOT_PROTOCOL;
        request.jobId="J0123456789ABCDEF";
        request.registeredPackageId="R0123456789ABCDEF0123456789ABCDEF";
        request.packageRoot=resolvedPackageRoot.toString();
        request.config=config.toString();
        request.expectedExecutionRevisionDigest=repeatedHex('a');
        request.sourceSnapshotDirectory=staged.toString();
        // A managed-tree digest is not the archive digest required by the current v2 envelope.
        request.sourceSnapshotArchiveSha256=repeatedHex('b');
        request.sourceSnapshotConfigPath="config/config.yaml";

        IOException failure=assertThrows(IOException.class,()->WorkerSourceSnapshot.stage(request));

        assertEquals("The accepted source snapshot request is incomplete",failure.getMessage());
        assertEquals(resolvedPackageRoot.toString(),request.packageRoot,
                "A rejected managed handoff must not fall back to the supplied Package path");
        assertEquals(config.toString(),request.config,
                "A rejected managed handoff must not fall back to the supplied Config path");
        assertTrue(Files.isRegularFile(packageRoot.resolve("use.yaml")));
        assertTrue(Files.isRegularFile(config));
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

    private static String repeatedHex(char value) {
        char[] characters = new char[64];
        java.util.Arrays.fill(characters, value);
        return new String(characters);
    }
}
