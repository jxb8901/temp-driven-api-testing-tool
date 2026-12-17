package att.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Collections;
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
        log.append(("ordinary worker startup diagnostic\n"
                + "token: visible-canary\n"
                + "source path /private/tmp/private-package/config/config.yaml\n")
                .getBytes(StandardCharsets.UTF_8), 0,
                ("ordinary worker startup diagnostic\n"
                        + "token: visible-canary\n"
                        + "source path /private/tmp/private-package/config/config.yaml\n")
                        .getBytes(StandardCharsets.UTF_8).length);
        log.close();

        Path stored = job.resolve("logs/worker-123.0.log");
        assertTrue(Files.isRegularFile(stored));
        assertFalse(stored.startsWith(output));
        String content = new String(Files.readAllBytes(stored), StandardCharsets.UTF_8);
        assertTrue(content.contains("requestId=req-synthetic jobId=J-SYNTHETIC pid=123 packageId=synthetic environment=SIT"), content);
        assertTrue(content.contains("ordinary worker startup diagnostic"), content);
        assertFalse(content.contains("visible-canary"), content);
        assertFalse(content.contains("/private/tmp/private-package"), content);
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
            // The file inherits the private Job ACL on non-POSIX filesystems.
        }
    }

    @Test void processLogRotationKeepsConfiguredFileAndByteBounds() throws Exception {
        Path job = Files.createDirectories(temp.resolve("jobs/J-ROTATE"));
        BoundedProtectedProcessLog log = BoundedProtectedProcessLog.open(job, "inspector-456",
                "requestId=per-line pid=456 component=inspector", null, 256L, 2, 256);
        byte[] line = ("synthetic bounded stderr line with repeated content\n").getBytes(StandardCharsets.UTF_8);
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
        byte[] line = "synthetic bounded diagnostic\n".getBytes(StandardCharsets.UTF_8);
        log.append(line, 0, line.length);
        log.close();

        Path stored = job.resolve("logs/worker-small.0.log");
        assertTrue(Files.isRegularFile(stored));
        assertTrue(Files.size(stored) <= 128L, "bounded file size=" + Files.size(stored));
        String content = new String(Files.readAllBytes(stored), StandardCharsets.UTF_8);
        assertTrue(content.contains("synthetic bounded diagnostic"), content);
    }
}
