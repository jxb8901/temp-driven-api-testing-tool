package att.server;

import att.config.FrameworkConfig;
import att.config.PackageConfig;
import att.exec.JobSourceInventory;
import att.server.api.WorkerRequest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Binds full Package inventory to a registered root and the effective runtime-output exclusion. */
final class JobOwnedPackageCapture {
    private JobOwnedPackageCapture() { }

    static JobSourceInventory.Root authorizedRoot(Path registeredPackageRoot, FrameworkConfig config,
                                                  PackageConfig packageConfig, WorkerRequest request)
            throws IOException {
        if (registeredPackageRoot == null || config == null || packageConfig == null)
            throw new IOException("The registered Package execution scope is unavailable");
        Path root = registeredPackageRoot.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("The registered Package execution root is unavailable");
        root = root.toRealPath();

        Path output = resolvePackagePath(root, config.outputDirectory(), "Runtime output root");
        rejectSymlinkComponents(root, output);
        List<Path> declaredSources = new ArrayList<Path>();
        declaredSources.add(resolvePackagePath(root, packageConfig.templatesRoot(), "Package Templates root"));
        declaredSources.add(resolvePackagePath(root, packageConfig.flowRoot(), "Package Flow root"));
        declaredSources.add(resolvePackagePath(root, packageConfig.testcaseRoot(), "Package Test Case root"));
        for (Path descriptor : packageConfig.descriptors(config.environment()))
            declaredSources.add(resolveTrustedPackageFile(root, descriptor, "Package Testdata descriptor"));
        for (Path descriptor : config.testdataDescriptors())
            addPackageOnlyFile(declaredSources, root, descriptor, "Runtime Config Testdata descriptor");
        addMetricSources(declaredSources, root, packageConfig.metricSourceResources());
        addMetricSources(declaredSources, root, packageConfig.metricGroupResources());
        addMetricSources(declaredSources, root, packageConfig.metricProfileResources());
        for (att.config.ToolConfig tool : config.tools().values()) {
            if (tool.sourceFile() != null)
                addPackageOnlyFile(declaredSources, root, tool.sourceFile(), "Package Tool descriptor");
        }
        if (request != null) {
            addRequestSource(declaredSources, root, request.scenario, "Scenario source");
            addRequestSource(declaredSources, root, request.suiteDirectory, "Suite source");
            addRequestSource(declaredSources, root, request.debugInput, "Debug input source");
            addRequestSource(declaredSources, root, request.nativeCaseSourcePath, "Native Case source");
            if (request.suites != null) for (String path : request.suites)
                addRequestSource(declaredSources, root, path, "Suite selector source");
            if (request.nativeSuiteSourcePaths != null)
                for (String path : request.nativeSuiteSourcePaths.values())
                    addRequestSource(declaredSources, root, path, "Native Suite source");
        }
        for (Path source : declaredSources) if (overlaps(output, source))
            throw new IOException("The configured Runtime output root overlaps a declared Package source root or selected input");

        return new JobSourceInventory.Root("package", root, Collections.singletonList(output));
    }

    private static void addMetricSources(List<Path> paths, Path root,
                                         java.util.Map<String,PackageConfig.PackageMetricResource> resources)
            throws IOException {
        for (PackageConfig.PackageMetricResource resource : resources.values())
            paths.add(resolveTrustedPackageFile(root, resource.canonicalPath(), "Package metric descriptor"));
    }

    private static void addRequestSource(List<Path> paths, Path root, String value, String label) throws IOException {
        if (value == null || value.trim().isEmpty()) return;
        Path relative;
        try { relative = Paths.get(value); }
        catch (RuntimeException invalid) { throw new IOException(label + " path is invalid", invalid); }
        paths.add(resolvePackagePath(root, relative, label));
    }

    private static Path resolveTrustedPackageFile(Path root, Path path, String label) throws IOException {
        if (path == null) throw new IOException(label + " is unavailable");
        Path absolute = path.toAbsolutePath().normalize();
        if (!absolute.startsWith(root)) throw new IOException(label + " is outside the registered Package root");
        Path relative = root.relativize(absolute);
        return resolvePackagePath(root, relative, label);
    }

    private static void addPackageOnlyFile(List<Path> paths, Path root, Path path, String label) throws IOException {
        if (path == null) return;
        Path absolute = path.toAbsolutePath().normalize();
        // Runtime Config descriptors may live in the separately authorized Config namespace.
        // Their containment and inclusion are checked by the Config projection, not Package capture.
        if (absolute.startsWith(root)) paths.add(resolveTrustedPackageFile(root, absolute, label));
    }

    private static Path resolvePackagePath(Path root, Path relative, String label) throws IOException {
        if (relative == null || relative.isAbsolute() || !relative.normalize().equals(relative)
                || relative.toString().isEmpty() || relative.toString().startsWith(".."))
            throw new IOException(label + " must be a safe relative Package path");
        Path resolved = root.resolve(relative).normalize();
        if (!resolved.startsWith(root) || resolved.equals(root))
            throw new IOException(label + " is outside the registered Package root");
        return resolved;
    }

    private static void rejectSymlinkComponents(Path root, Path path) throws IOException {
        Path cursor = root;
        for (Path part : root.relativize(path)) {
            cursor = cursor.resolve(part);
            if (Files.isSymbolicLink(cursor)) throw new IOException("The configured Runtime output root crosses a symbolic link");
        }
    }

    private static boolean overlaps(Path left, Path right) {
        return left.startsWith(right) || right.startsWith(left);
    }
}
