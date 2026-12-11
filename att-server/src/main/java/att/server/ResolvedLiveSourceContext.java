package att.server;

import java.nio.file.Path;
import java.util.Objects;

/**
 * Immutable binding between a trusted Package registration and the configured
 * Global Config used by read-only live-source operations.
 *
 * The context carries authority and runtime inputs only. It does not represent
 * a source revision, approval, or execution snapshot; #449 owns logical source
 * identity and approval semantics.
 */
record ResolvedLiveSourceContext(
        String packageId,
        Path packageRoot,
        String packageRegistryRevision,
        long packageRegistryGeneration,
        Path globalConfigRoot,
        Path globalConfigPath,
        String environment,
        String serverVersion,
        String serverCommit,
        String workerSchemaRegistryDigest) {

    ResolvedLiveSourceContext {
        Objects.requireNonNull(packageRegistryRevision, "packageRegistryRevision");
        Objects.requireNonNull(globalConfigRoot, "globalConfigRoot");
        Objects.requireNonNull(globalConfigPath, "globalConfigPath");
        if ((packageId == null) != (packageRoot == null)) {
            throw new IllegalArgumentException("Package identity and root must be present together");
        }
        if (packageRoot != null) packageRoot = packageRoot.toAbsolutePath().normalize();
        globalConfigRoot = globalConfigRoot.toAbsolutePath().normalize();
        globalConfigPath = globalConfigPath.toAbsolutePath().normalize();
    }

    boolean sharedConfiguration() {
        return packageId == null;
    }

    Path workerRoot() {
        return sharedConfiguration() ? globalConfigRoot : packageRoot;
    }

    ResolvedLiveSourceContext withEnvironment(String selectedEnvironment) {
        return new ResolvedLiveSourceContext(packageId, packageRoot, packageRegistryRevision,
                packageRegistryGeneration, globalConfigRoot, globalConfigPath, selectedEnvironment,
                serverVersion, serverCommit, workerSchemaRegistryDigest);
    }
}
