package att.server;

import att.exec.JobSourceInventory;
import att.server.api.WorkerRequest;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JobOwnedSourceBindingTest {
    @TempDir Path temp;

    @Test void requestMustBindThePublishedJobSourceConfigAndOutputToItsInventoryDigest() throws Exception {
        Path jobs = Files.createDirectories(temp.resolve("jobs"));
        Path job = Files.createDirectories(jobs.resolve("J0123456789ABCDEF"));
        Path packageRoot = Files.createDirectories(job.resolve("source/package"));
        Path configRoot = Files.createDirectories(job.resolve("source/config"));
        Path output = Files.createDirectories(job.resolve("output"));
        Files.createDirectories(configRoot.resolve("config"));
        Files.write(packageRoot.resolve("package.yaml"), "synthetic package\n".getBytes(StandardCharsets.UTF_8));
        Files.write(configRoot.resolve("config/config.json"), "{}\n".getBytes(StandardCharsets.UTF_8));
        jobs = jobs.toRealPath();
        job = job.toRealPath();
        packageRoot = packageRoot.toRealPath();
        configRoot = configRoot.toRealPath();
        output = output.toRealPath();

        WorkerRequest request = request(job, output, "config/config.json");
        request.expectedExecutionRevisionDigest = inventory(packageRoot, configRoot);
        assertTrue(JobOwnedSourceBinding.matches(jobs, request.jobId, request));

        request.expectedExecutionRevisionDigest = "0".repeat(64);
        assertFalse(JobOwnedSourceBinding.matches(jobs, request.jobId, request));
    }

    @Test void bindingRejectsAlternateOutputTreesAndUnboundSourceNamespaces() throws Exception {
        Path jobs = Files.createDirectories(temp.resolve("jobs-invalid"));
        Path job = Files.createDirectories(jobs.resolve("J1123456789ABCDEF"));
        Path source = Files.createDirectories(job.resolve("source"));
        Path packageRoot = Files.createDirectories(source.resolve("package"));
        Path configRoot = Files.createDirectories(source.resolve("config"));
        Path output = Files.createDirectories(job.resolve("output"));
        Files.createDirectories(configRoot.resolve("config"));
        Files.write(configRoot.resolve("config/config.json"), "{}\n".getBytes(StandardCharsets.UTF_8));
        jobs = jobs.toRealPath();
        job = job.toRealPath();
        output = output.toRealPath();
        WorkerRequest request = request(job, output, "config/config.json");
        request.expectedExecutionRevisionDigest = inventory(packageRoot, configRoot);

        request.outputDirectory = Files.createDirectories(temp.resolve("other-output")).toString();
        assertFalse(JobOwnedSourceBinding.matches(jobs, request.jobId, request));
        request.outputDirectory = output.toString();
        Files.createDirectory(source.resolve("unbound"));
        assertFalse(JobOwnedSourceBinding.matches(jobs, request.jobId, request));
    }

    @Test void bindingRejectsSymbolicLinksAndNonCanonicalConfigPaths() throws Exception {
        Path jobs = Files.createDirectories(temp.resolve("jobs-symlink"));
        Path job = Files.createDirectories(jobs.resolve("J2123456789ABCDEF"));
        Path source = Files.createDirectories(job.resolve("source"));
        Path packageRoot = Files.createDirectories(source.resolve("package"));
        Path configRoot = Files.createDirectories(source.resolve("config"));
        Path output = Files.createDirectories(job.resolve("output"));
        Files.createDirectories(configRoot.resolve("config"));
        Files.write(configRoot.resolve("config/config.json"), "{}\n".getBytes(StandardCharsets.UTF_8));
        WorkerRequest request = request(job, output, "config/config.json");
        request.expectedExecutionRevisionDigest = inventory(packageRoot, configRoot);

        request.sourceSnapshotConfigPath = "config/../config/config.json";
        assertFalse(JobOwnedSourceBinding.matches(jobs, request.jobId, request));
        request.sourceSnapshotConfigPath = "config/config.json";
        try { Files.createSymbolicLink(packageRoot.resolve("linked"), temp); }
        catch (UnsupportedOperationException | java.io.IOException | SecurityException unsupported) {
            Assumptions.assumeTrue(false, "Symbolic links are unavailable on this test filesystem");
        }
        assertFalse(JobOwnedSourceBinding.matches(jobs, request.jobId, request));
    }

    private static WorkerRequest request(Path job, Path output, String configPath) throws java.io.IOException {
        WorkerRequest request = new WorkerRequest();
        request.jobId = job.getFileName().toString();
        request.sourceSnapshotDirectory = job.resolve("source").toRealPath().toString();
        request.sourceSnapshotConfigPath = configPath;
        request.outputDirectory = output.toString();
        request.protocolVersion = WorkerRequest.JOB_OWNED_SOURCE_PROTOCOL;
        request.registeredPackageId = "synthetic";
        return request;
    }

    private static String inventory(Path packageRoot, Path configRoot) throws Exception {
        return JobSourceInventory.inspect(List.of(
                new JobSourceInventory.Root("package", packageRoot, Collections.<Path>emptyList()),
                new JobSourceInventory.Root("config", configRoot, Collections.<Path>emptyList())))
                .digest();
    }
}
