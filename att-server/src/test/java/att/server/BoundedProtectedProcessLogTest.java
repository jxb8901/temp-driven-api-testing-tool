package att.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclFileAttributeView;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BoundedProtectedProcessLogTest {
    @TempDir Path temp;

    @Test void processStderrIsProtectedCorrelatedAndStoredOutsidePublicOutput() throws Exception {
        Path job = Files.createDirectories(temp.resolve("jobs/J-SYNTHETIC"));
        Path output = Files.createDirectories(job.resolve("output"));
        Path packageRoot = Files.createDirectories(temp.resolve("package"));
        BoundedProtectedProcessLog log = BoundedProtectedProcessLog.open(job, "worker-123",
                "requestId=req-synthetic jobId=J-SYNTHETIC pid=123 packageId=synthetic environment=SIT component=worker",
                packageRoot, 4096L, 3, 16);
        String input = "ATT-WORKER-DIAG/1 type=protected-failure requestId=req-other jobId=J-OTHER"
                + " packageId=other environment=UAT stage=synthetic.untrusted.stage cause=sample.synthetic.SourceMarker bytes=0\n"
                + "ordinary worker startup diagnostic token=visible-canary\n"
                + "opaqueJobSyntheticMarker\n"
                + "java.lang.IllegalStateException: token=visible-canary\n"
                + "\tat att.worker.Runner.run(Runner.java:42)\n"
                + "Caused by: java.io.IOException: source path /private/tmp/private-package/config/config.yaml\n";
        log.append(input
                .getBytes(StandardCharsets.UTF_8), 0,
                input.getBytes(StandardCharsets.UTF_8).length);
        log.close();

        Path stored = job.resolve("logs/worker-123.0.log");
        assertTrue(Files.isRegularFile(stored));
        assertFalse(stored.startsWith(output));
        assertPrivateDirectory(job.resolve("logs"));
        String content = new String(Files.readAllBytes(stored), StandardCharsets.UTF_8);
        assertTrue(content.contains("requestId=req-synthetic jobId=J-SYNTHETIC pid=123 packageId=synthetic environment=SIT"), content);
        assertTrue(content.contains("ATT-WORKER-DIAG/1 type=protected-failure stage=process.stderr-record"
                + " cause=omitted bytes=0"), content);
        assertFalse(content.contains("synthetic.untrusted.stage"), content);
        assertFalse(content.contains("sample.synthetic.SourceMarker"), content);
        assertFalse(content.contains("J-OTHER"), "Worker supplied correlation fields cannot change the owning Job");
        assertFalse(content.contains("exception type=java.lang.IllegalStateException"), content);
        assertFalse(content.contains("stack at att.worker.Runner.run(Runner.java:42)"), content);
        assertFalse(content.contains("exception type=java.io.IOException"), content);
        assertFalse(content.contains("opaqueJobSyntheticMarker"), content);
        assertFalse(content.contains("visible-canary"), content);
        assertFalse(content.contains("/private/tmp/private-package"), content);
        assertTrue(log.droppedBytes() > 0, "Unclassifiable input is counted and omitted rather than persisted");
        assertFalse(stored.startsWith(job.resolve("source")), "Protected logs stay outside captured source namespaces");
        long logBytes=Files.size(stored);
        assertTrue(JobDirectoryUsage.directoryBytes(job)>=logBytes,
                "Job storage retention accounting includes protected logs");
        JobDirectoryUsage.Measurement jobsUsage=JobDirectoryUsage.measure(job.getParent());
        assertTrue(jobsUsage.complete);
        assertTrue(jobsUsage.jobBytes.get(job.getFileName().toString())>=logBytes,
                "Aggregate Job storage accounting includes protected logs");
        try {
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(stored);
            assertTrue(permissions.contains(PosixFilePermission.OWNER_READ));
            assertTrue(permissions.contains(PosixFilePermission.OWNER_WRITE));
            assertFalse(permissions.contains(PosixFilePermission.GROUP_READ));
            assertFalse(permissions.contains(PosixFilePermission.OTHERS_READ));
        } catch (UnsupportedOperationException unsupported) {
            AclFileAttributeView acl = Files.getFileAttributeView(stored, AclFileAttributeView.class);
            assertTrue(acl != null, "A private ACL must be available when POSIX modes are unavailable");
            List<AclEntry> entries = acl.getAcl();
            assertTrue(entries.size() == 1, "The protected file ACL must contain only its owner: " + entries);
            assertTrue(entries.get(0).permissions().contains(AclEntryPermission.READ_DATA));
            assertTrue(entries.get(0).permissions().contains(AclEntryPermission.WRITE_DATA));
        }
    }

    @Test void processLogRotationKeepsConfiguredFileAndByteBounds() throws Exception {
        Path job = Files.createDirectories(temp.resolve("jobs/J-ROTATE"));
        BoundedProtectedProcessLog log = BoundedProtectedProcessLog.open(job, "inspector-456",
                "requestId=REQ-SYNTHETIC jobId=unavailable pid=456 packageId=PKG-SYNTHETIC environment=SIT component=inspector",
                null, 256L, 2, 256);
        byte[] line = ("ATT-WORKER-DIAG/1 type=stdout-redirect requestId=req jobId=J-ROTATE"
                + " packageId=synthetic environment=SIT stage=synthetic.untrusted.stage cause=sample.synthetic.SourceMarker bytes=12\n")
                .getBytes(StandardCharsets.UTF_8);
        for (int index = 0; index < 100; index++) log.append(line, 0, line.length);
        log.close();

        Path directory = job.resolve("logs");
        List<Path> files = new ArrayList<>();
        try (java.util.stream.Stream<Path> paths = Files.list(directory)) {
            paths.forEach(files::add);
        }
        assertTrue(files.size() <= 2, files.toString());
        long bytes = 0;
        for (Path file : files) {
            long size = Files.size(file);
            assertTrue(size <= 256L, file + " size=" + size);
            bytes += size;
        }
        assertTrue(bytes <= 512L, "bounded rotated bytes=" + bytes);
    }

    @Test void privateLogHeaderAndLinesRespectTheSmallestConfiguredFileLimit() throws Exception {
        Path job = Files.createDirectories(temp.resolve("jobs/J-SMALL"));
        BoundedProtectedProcessLog log = BoundedProtectedProcessLog.open(job, "worker-small",
                "x".repeat(512), null, 128L, 1, 8);
        byte[] line = ("ATT-WORKER-DIAG/1 type=stdout-redirect requestId=req jobId=J-SMALL"
                + " packageId=synthetic environment=SIT stage=synthetic.untrusted.stage cause=sample.synthetic.SourceMarker bytes=12\n")
                .getBytes(StandardCharsets.UTF_8);
        log.append(line, 0, line.length);
        log.close();

        Path stored = job.resolve("logs/worker-small.0.log");
        assertTrue(Files.isRegularFile(stored));
        assertTrue(Files.size(stored) <= 128L, "bounded file size=" + Files.size(stored));
        String content = new String(Files.readAllBytes(stored), StandardCharsets.UTF_8);
        assertFalse(content.contains("token="), content);
    }

    private static void assertPrivateDirectory(Path directory) throws Exception {
        try {
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(directory);
            assertTrue(permissions.contains(PosixFilePermission.OWNER_READ));
            assertTrue(permissions.contains(PosixFilePermission.OWNER_WRITE));
            assertTrue(permissions.contains(PosixFilePermission.OWNER_EXECUTE));
            assertFalse(permissions.contains(PosixFilePermission.GROUP_READ));
            assertFalse(permissions.contains(PosixFilePermission.OTHERS_READ));
        } catch (UnsupportedOperationException unsupported) {
            AclFileAttributeView acl = Files.getFileAttributeView(directory, AclFileAttributeView.class);
            assertTrue(acl != null, "A private ACL must be available when POSIX modes are unavailable");
            List<AclEntry> entries = acl.getAcl();
            assertTrue(entries.size() == 1, "The protected directory ACL must contain only its owner: " + entries);
            assertTrue(entries.get(0).flags().contains(AclEntryFlag.DIRECTORY_INHERIT));
            assertTrue(entries.get(0).flags().contains(AclEntryFlag.FILE_INHERIT));
        }
    }
}
