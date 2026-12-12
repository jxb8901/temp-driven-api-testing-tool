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

/** Pins the managed Worker request's required protocol and Server-mounted isolation boundary. */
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

    @Test void managedEnvelopeRequiresTheDeclaredServerIsolationBoundaryBeforePathReads() {
        String priorWorker=System.getProperty(SourceSnapshotIsolation.WORKER_PROPERTY);
        String priorManaged=System.getProperty(SourceSnapshotIsolation.MANAGED_WORKER_PROPERTY);
        String priorRoot=System.getProperty(SourceSnapshotIsolation.MANAGED_SOURCE_ROOT_PROPERTY);
        System.clearProperty(SourceSnapshotIsolation.WORKER_PROPERTY);
        System.clearProperty(SourceSnapshotIsolation.MANAGED_WORKER_PROPERTY);
        System.clearProperty(SourceSnapshotIsolation.MANAGED_SOURCE_ROOT_PROPERTY);
        try {
            WorkerRequest request=new WorkerRequest();
            request.protocolVersion=WorkerRequest.MANAGED_SOURCE_PROTOCOL;
            request.jobId="J0123456789ABCDEF";
            request.packageRoot="/mutable/live-package";
            request.registeredPackageId="R0123456789ABCDEF0123456789ABCDEF";
            request.config="/mutable/live-config/config.yaml";
            request.managedSourceHandle="M0123456789abcdef0123456789abcdef";
            request.managedSourceDigest=repeatedHex('a');
            request.managedFilePlansSha256=repeatedHex('b');
            IOException missing=assertThrows(IOException.class,()->WorkerSourceSnapshot.stage(request));
            assertEquals("Managed source execution requires an approved execution revision",missing.getMessage());
            request.expectedExecutionRevisionDigest=repeatedHex('c');

            IOException failure=assertThrows(IOException.class,()->WorkerSourceSnapshot.stage(request));

            assertEquals("Managed source execution requires a Server-mounted OS isolation boundary",failure.getMessage());
            assertEquals("/mutable/live-package",request.packageRoot,
                    "Rejected managed requests must not replace or fall back to a mutable root");
            assertEquals("/mutable/live-config/config.yaml",request.config);
        } finally {
            restoreProperty(SourceSnapshotIsolation.WORKER_PROPERTY,priorWorker);
            restoreProperty(SourceSnapshotIsolation.MANAGED_WORKER_PROPERTY,priorManaged);
            restoreProperty(SourceSnapshotIsolation.MANAGED_SOURCE_ROOT_PROPERTY,priorRoot);
        }
    }

    @Test void managedSourcesEnforcePerFileAndCombinedLimitsBeforeHashing() throws Exception {
        Path pkg=Files.createDirectory(temp.resolve("package"));
        Path config=Files.createDirectory(temp.resolve("config"));
        long limit=64L*1024*1024;
        try(java.io.RandomAccessFile file=new java.io.RandomAccessFile(config.resolve("config.yaml").toFile(),"rw")) {
            file.setLength(limit+1);
            assertThrows(IOException.class,()->att.exec.ManagedSourceDigest.checkLimits(pkg,config));
            file.setLength(limit);
        }
        for(int i=0;i<7;i++)try(java.io.RandomAccessFile file=new java.io.RandomAccessFile(pkg.resolve("input"+i).toFile(),"rw")) {
            file.setLength(limit);
        }
        att.exec.ManagedSourceDigest.checkLimits(pkg,config);
        Files.write(pkg.resolve("extra"),new byte[]{1});
        assertThrows(IOException.class,()->att.exec.ManagedSourceDigest.checkLimits(pkg,config));
    }

    private static String repeatedHex(char value) {
        char[] characters = new char[64];
        java.util.Arrays.fill(characters, value);
        return new String(characters);
    }

    private static void restoreProperty(String name,String value) {
        if(value==null)System.clearProperty(name);else System.setProperty(name,value);
    }
}
