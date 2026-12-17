package att.server;

import att.exec.JobSourceInventory;
import att.server.api.WorkerRequest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/** Verifies that a v4 Worker request names exactly the immutable source and output owned by its Job. */
final class JobOwnedSourceBinding {
    private JobOwnedSourceBinding() { }

    static boolean matches(Path jobsDirectory, String jobId, WorkerRequest request) {
        try {
            if (jobsDirectory == null || jobId == null || !ServerRuntime.JOB_ID.matcher(jobId).matches()
                    || request == null || !WorkerRequest.JOB_OWNED_SOURCE_PROTOCOL.equals(request.protocolVersion)
                    || !jobId.equals(request.jobId)
                    || request.expectedExecutionRevisionDigest == null
                    || !request.expectedExecutionRevisionDigest.matches("[a-f0-9]{64}")
                    || request.expectedRevisionDigest != null
                    && !request.expectedExecutionRevisionDigest.equals(request.expectedRevisionDigest)
                    || request.sourceSnapshotDirectory == null || request.sourceSnapshotConfigPath == null
                    || request.outputDirectory == null || request.sourceSnapshotArchivePath != null
                    || request.sourceSnapshotArchiveSha256 != null)
                return false;

            Path jobs = jobsDirectory.toAbsolutePath().normalize();
            if (Files.isSymbolicLink(jobs) || !Files.isDirectory(jobs, LinkOption.NOFOLLOW_LINKS)
                    || !jobs.toRealPath().equals(jobs)) return false;
            Path job = jobs.resolve(jobId);
            Path source = job.resolve("source");
            Path output = job.resolve("output");
            if (!isCanonicalDirectory(job) || !isCanonicalDirectory(source) || !isCanonicalDirectory(output))
                return false;
            if (!source.equals(Paths.get(request.sourceSnapshotDirectory).toAbsolutePath().normalize())
                    || !output.equals(Paths.get(request.outputDirectory).toAbsolutePath().normalize()))
                return false;

            Set<String> namespaces;
            try (var children = Files.list(source)) {
                namespaces = children.map(path -> path.getFileName().toString()).collect(Collectors.toSet());
            }
            if (!namespaces.equals(Set.of("package", "config"))) return false;

            Path packageRoot = source.resolve("package");
            Path configRoot = source.resolve("config");
            Path relative = Paths.get(request.sourceSnapshotConfigPath);
            if (relative.isAbsolute() || !relative.normalize().equals(relative)
                    || request.sourceSnapshotConfigPath.indexOf('\\') >= 0
                    || !relative.toString().replace(java.io.File.separatorChar, '/')
                    .equals(request.sourceSnapshotConfigPath)) return false;
            Path configFile = configRoot.resolve(relative).normalize();
            if (!configFile.startsWith(configRoot) || Files.isSymbolicLink(configFile)
                    || !Files.isRegularFile(configFile, LinkOption.NOFOLLOW_LINKS)
                    || !configFile.toRealPath().equals(configFile)) return false;

            String actual = JobSourceInventory.inspect(List.of(
                    new JobSourceInventory.Root("package", packageRoot, Collections.<Path>emptyList()),
                    new JobSourceInventory.Root("config", configRoot, Collections.<Path>emptyList())))
                    .digest();
            return request.expectedExecutionRevisionDigest.equals(actual);
        } catch (Exception unavailable) {
            return false;
        }
    }

    static boolean matchesDigest(Path jobsDirectory, String jobId, String expectedDigest) {
        try {
            if (jobsDirectory == null || jobId == null || !ServerRuntime.JOB_ID.matcher(jobId).matches()
                    || expectedDigest == null || !expectedDigest.matches("[a-f0-9]{64}")) return false;
            Path jobs = jobsDirectory.toAbsolutePath().normalize();
            if (!isCanonicalDirectory(jobs)) return false;
            Path job = jobs.resolve(jobId);
            Path source = job.resolve("source");
            if (!isCanonicalDirectory(job) || !isCanonicalDirectory(source)) return false;
            Set<String> namespaces;
            try (var children = Files.list(source)) {
                namespaces = children.map(path -> path.getFileName().toString()).collect(Collectors.toSet());
            }
            if (!namespaces.equals(Set.of("package", "config"))) return false;
            String actual = JobSourceInventory.inspect(List.of(
                    new JobSourceInventory.Root("package", source.resolve("package"), Collections.<Path>emptyList()),
                    new JobSourceInventory.Root("config", source.resolve("config"), Collections.<Path>emptyList())))
                    .digest();
            return expectedDigest.equals(actual);
        } catch (Exception unavailable) {
            return false;
        }
    }

    private static boolean isCanonicalDirectory(Path path) throws IOException {
        return !Files.isSymbolicLink(path) && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                && path.toRealPath().equals(path);
    }
}
