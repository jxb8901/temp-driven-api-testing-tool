package att.server;

import att.config.FrameworkConfig;
import att.config.FrameworkConfigLoader;
import att.exec.JobSourceInventory;
import att.validation.JsonSupport;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Builds a private Config root for one accepted Job. The caller must already have authorized the
 * registered Package and immutable central Config roots and must supply the dependency paths
 * returned by Server admission; filesystem readability alone does not authorize capture.
 */
final class JobExecutionConfigProjection implements AutoCloseable {
    private final Path temporaryDirectory;
    private final Path configRoot;
    private final Path configPath;
    private final String configRelativePath;
    private boolean closed;

    private JobExecutionConfigProjection(Path temporaryDirectory, Path configRoot, Path configPath,
                                         String configRelativePath) {
        this.temporaryDirectory = temporaryDirectory;
        this.configRoot = configRoot;
        this.configPath = configPath;
        this.configRelativePath = configRelativePath;
    }

    static JobExecutionConfigProjection prepare(Path authorizedConfigRoot, Path authorizedConfigPath,
                                                Path registeredPackageRoot, String environment,
                                                List<String> approvedConfigLogicalPaths,
                                                Path jobDirectory) throws Exception {
        if (authorizedConfigRoot == null || authorizedConfigPath == null || registeredPackageRoot == null
                || environment == null || environment.trim().isEmpty() || jobDirectory == null)
            throw new IOException("An approved Config projection input is incomplete");
        Path sourceRoot = authorizedConfigRoot.toRealPath();
        Path sourceConfig = authorizedConfigPath.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(sourceConfig) || !Files.isRegularFile(sourceConfig, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("The approved Runtime Config file is unavailable");
        sourceConfig = sourceConfig.toRealPath();
        if (!sourceConfig.startsWith(sourceRoot))
            throw new IOException("The approved Runtime Config file is outside its registered root");
        String configLogicalPath = sourceRoot.relativize(sourceConfig).toString()
                .replace(java.io.File.separatorChar, '/');
        if (approvedConfigLogicalPaths == null || approvedConfigLogicalPaths.isEmpty())
            throw new IOException("The approved Config dependency set is unavailable");
        LinkedHashSet<String> selectedPaths = new LinkedHashSet<String>(approvedConfigLogicalPaths);
        if (selectedPaths.size() != approvedConfigLogicalPaths.size() || !selectedPaths.contains(configLogicalPath))
            throw new IOException("The approved Config dependency set does not contain its Runtime Config file");

        Path jobRoot = jobDirectory.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(jobRoot) || !Files.isDirectory(jobRoot, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Job directory is unavailable for Config projection");
        jobRoot = jobRoot.toRealPath();
        Path jobsRoot = jobRoot.getParent();
        if (jobsRoot == null || Files.isSymbolicLink(jobsRoot)
                || !Files.isDirectory(jobsRoot, LinkOption.NOFOLLOW_LINKS)
                || !jobsRoot.toRealPath().equals(jobsRoot))
            throw new IOException("Jobs directory is unavailable for Config projection");
        JobSourceInventory.Root selectedConfigRoot = new JobSourceInventory.Root("config", sourceRoot,
                Collections.<Path>emptyList(), new ArrayList<String>(selectedPaths));
        JobSourceInventory.Manifest approved = JobSourceInventory.inspect(Collections.singletonList(selectedConfigRoot));

        // Keep private staging outside the destination Job directory. The final inventory
        // capture rejects a source root contained by its destination; capacity accounting still
        // sees this staging tree beneath the Jobs root.
        Path temporary = Files.createTempDirectory(jobsRoot, ".config-projection-");
        setPrivateDirectoryPermissions(temporary);
        boolean retained = false;
        Exception primaryFailure = null;
        try {
            JobSourceInventory.Capture selected = JobSourceInventory.capture(
                    Collections.singletonList(selectedConfigRoot), approved.digest(), temporary);
            if (selected.cleanupPending()
                    && JobSourceInventory.retryPublishedCaptureLockCleanup(temporary))
                throw new IOException("Config projection staging cleanup remains pending");

            Path projectedRoot = selected.sourceRoot().resolve("config");
            Path projectedConfig = resolveSelected(projectedRoot, configLogicalPath);
            FrameworkConfigLoader loader = new FrameworkConfigLoader();
            Map<String, Object> projection = loader.effectiveExecutionProjection(
                    sourceConfig, sourceRoot, registeredPackageRoot, environment);
            verifySelectedEnvironmentProjection(projection);
            byte[] projectedBytes = JsonSupport.mapper().writeValueAsBytes(projection);
            if (projectedBytes.length > JobSourceInventory.MAX_FILE_BYTES)
                throw new IOException("Effective Runtime Config projection exceeds its file limit");
            replacePrivateFile(projectedConfig, projectedBytes);

            FrameworkConfig validated = loader.loadAcceptedExecutionSnapshot(projectedConfig, projectedRoot,
                    registeredPackageRoot, environment);
            if (!String.valueOf(projection.get("environment")).equals(validated.environment()))
                throw new IOException("Effective Runtime Config projection changed the selected Environment");
            JobSourceInventory.inspect(Collections.singletonList(new JobSourceInventory.Root("config",
                    projectedRoot, Collections.<Path>emptyList(), new ArrayList<String>(selectedPaths))));

            retained = true;
            return new JobExecutionConfigProjection(temporary, projectedRoot, projectedConfig, configLogicalPath);
        } catch (Exception failure) {
            primaryFailure = failure;
            throw failure;
        } finally {
            if (!retained) {
                try {
                    if (!JobDirectoryUsage.deleteJobDirectory(temporary))
                        throw new IOException("Unable to remove incomplete Config projection staging");
                } catch (IOException cleanupFailure) {
                    if (primaryFailure != null) primaryFailure.addSuppressed(cleanupFailure);
                    else throw cleanupFailure;
                }
            }
        }
    }

    Path configRoot() { return configRoot; }
    Path configPath() { return configPath; }
    String configRelativePath() { return configRelativePath; }

    @Override public void close() throws IOException {
        if (closed) return;
        closed = true;
        if (!JobDirectoryUsage.deleteJobDirectory(temporaryDirectory))
            throw new IOException("Unable to remove Config projection staging");
    }

    private static Path resolveSelected(Path root, String logicalPath) throws IOException {
        Path relative;
        try { relative = Paths.get(logicalPath); }
        catch (RuntimeException invalid) { throw new IOException("The approved Runtime Config path is invalid", invalid); }
        if (relative.isAbsolute() || !relative.normalize().equals(relative)
                || !relative.toString().replace('\\', '/').equals(logicalPath))
            throw new IOException("The approved Runtime Config path is invalid");
        Path path = root.resolve(relative).normalize();
        if (!path.startsWith(root) || Files.isSymbolicLink(path)
                || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("The approved Runtime Config file was not materialized");
        return path;
    }

    private static void verifySelectedEnvironmentProjection(Map<String, Object> projection) throws IOException {
        Object selected = projection.get("environment");
        Object profilesValue = projection.get("environments");
        if (!(selected instanceof String) || !(profilesValue instanceof Map))
            throw new IOException("Effective Runtime Config projection has no selected Environment declaration");
        Map<?, ?> profiles = (Map<?, ?>) profilesValue;
        if (profiles.size() != 1 || !profiles.containsKey(selected) || !(profiles.get(selected) instanceof Map)
                || !((Map<?, ?>) profiles.get(selected)).isEmpty())
            throw new IOException("Effective Runtime Config projection retained unselected Environment settings");
    }

    private static void replacePrivateFile(Path path, byte[] bytes) throws IOException {
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("The private Runtime Config staging file is unavailable");
        PosixFileAttributeView view = Files.getFileAttributeView(path, PosixFileAttributeView.class,
                LinkOption.NOFOLLOW_LINKS);
        Set<PosixFilePermission> original = null;
        if (view != null) {
            original = EnumSet.noneOf(PosixFilePermission.class);
            original.addAll(view.readAttributes().permissions());
            Set<PosixFilePermission> writable = EnumSet.noneOf(PosixFilePermission.class);
            writable.addAll(original);
            writable.add(PosixFilePermission.OWNER_WRITE);
            Files.setPosixFilePermissions(path, writable);
        }
        IOException writeFailure = null;
        try {
            Files.write(path, bytes, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
        } catch (IOException failure) {
            writeFailure = failure;
            throw failure;
        } finally {
            if (original != null) {
                try { Files.setPosixFilePermissions(path, original); }
                catch (IOException restoreFailure) {
                    if (writeFailure != null) writeFailure.addSuppressed(restoreFailure);
                    else throw restoreFailure;
                }
            }
        }
    }

    private static void setPrivateDirectoryPermissions(Path directory) throws IOException {
        try {
            Files.setPosixFilePermissions(directory, EnumSet.of(PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE));
        } catch (UnsupportedOperationException unsupported) {
            // Non-POSIX platforms use the Job directory's inherited service-account ACL.
        }
    }
}
