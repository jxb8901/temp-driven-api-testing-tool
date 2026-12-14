package att.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Durable live-source replay provenance. Approval expiry, execution fingerprint, registry
 * revision/generation, and the validating principal are admission observations and are not stored.
 */
final class LiveSourceReplayProvenance {
    static final String VERSION = "att-live-source-provenance/v1";

    final String sourceDigest;
    final String definitionDigest;
    final String packageId;
    final String packageRootIdentity;
    final String globalConfigPath;
    final String environment;
    final String serverVersion;
    final String serverCommit;
    final String workerSchemaRegistryDigest;
    final List<String> packageLogicalPaths;
    final List<String> configLogicalPaths;

    private LiveSourceReplayProvenance(String sourceDigest, String definitionDigest, String packageId,
                                       String packageRootIdentity, String globalConfigPath, String environment,
                                       String serverVersion, String serverCommit, String workerSchemaRegistryDigest,
                                       List<String> packageLogicalPaths, List<String> configLogicalPaths) {
        this.sourceDigest = sourceDigest;
        this.definitionDigest = definitionDigest;
        this.packageId = packageId;
        this.packageRootIdentity = packageRootIdentity;
        this.globalConfigPath = globalConfigPath;
        this.environment = environment;
        this.serverVersion = serverVersion;
        this.serverCommit = serverCommit;
        this.workerSchemaRegistryDigest = workerSchemaRegistryDigest;
        this.packageLogicalPaths = List.copyOf(packageLogicalPaths);
        this.configLogicalPaths = List.copyOf(configLogicalPaths);
    }

    static LiveSourceReplayProvenance from(LiveSourceIdentity.ValidatedExecutionIdentity identity,
                                           String packageRootIdentity) {
        if (identity == null || packageRootIdentity == null || !packageRootIdentity.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("Live-source replay provenance is incomplete");
        LiveSourceReplayProvenance provenance = new LiveSourceReplayProvenance(
                identity.sourceDigest(), identity.definitionDigest(), identity.packageId(), packageRootIdentity,
                identity.globalConfigPath(), identity.environment(), identity.serverVersion(), identity.serverCommit(),
                identity.workerSchemaRegistryDigest(), identity.packageLogicalPaths(), identity.configLogicalPaths());
        provenance.recordedIdentity();
        return provenance;
    }

    /**
     * Bind replay identity to the source tree already accepted for this operation. The current
     * registry context contributes trusted registration/build metadata and the configured
     * Global Config path; its live Package/Config bytes are never hashed here.
     */
    static LiveSourceReplayProvenance fromAcceptedCapture(ResolvedLiveSourceContext registryContext,
            JsonNode normalizedDefinition, String principal, JobSourceClosureStore.SourceSnapshot accepted,
            List<String> requestedPackagePaths, List<String> requestedConfigPaths,
            Clock clock, String packageRootIdentity) throws java.io.IOException {
        if (registryContext == null || registryContext.packageId() == null || accepted == null || clock == null)
            throw new java.io.IOException("Accepted source replay context is unavailable");
        if (accepted.revisions == null || accepted.revisions.packageRegistration == null)
            throw new java.io.IOException("Accepted source registration identity is unavailable");
        List<String> requestedPackages = LiveSourceIdentity.validateLogicalPaths(requestedPackagePaths, false);
        List<String> requestedConfigs = LiveSourceIdentity.validateLogicalPaths(requestedConfigPaths, false);
        List<String> packagePaths = LiveSourceIdentity.validateLogicalPaths(accepted.packageLogicalPaths, false);
        List<String> configPaths = LiveSourceIdentity.validateLogicalPaths(accepted.configLogicalPaths, false);
        if (!requestedPackages.equals(packagePaths) || !requestedConfigs.equals(configPaths)
                || accepted.packageRoot == null || accepted.configRoot == null || accepted.workerConfigPath == null
                || accepted.configRelativePath == null || !packagePaths.equals(accepted.packageLogicalPaths)
                || !configPaths.equals(accepted.configLogicalPaths)
                || !registryContext.packageId().equals(accepted.revisions.packageRegistration.scopeId)
                || !registryContext.packageRegistryRevision().equals(accepted.revisions.packageRegistration.revision)
                || !LiveSourceIdentity.logicalConfigPath(registryContext.globalConfigRoot(),
                        registryContext.globalConfigPath()).equals(accepted.configRelativePath))
            throw new java.io.IOException("Accepted source does not match the trusted Package/Config context");

        ResolvedLiveSourceContext acceptedContext = new ResolvedLiveSourceContext(registryContext.packageId(),
                accepted.packageRoot, registryContext.packageRegistryRevision(), registryContext.packageRegistryGeneration(),
                accepted.configRoot, accepted.workerConfigPath, registryContext.environment(), null,
                registryContext.serverVersion(), registryContext.serverCommit(),
                registryContext.workerSchemaRegistryDigest());
        String digest = LiveSourceIdentity.sourceDigest(acceptedContext, packagePaths, configPaths);
        LiveSourceIdentity.ValidatedExecutionIdentity identity = LiveSourceIdentity.bind(acceptedContext, principal,
                normalizedDefinition, clock.instant().plusSeconds(60), packagePaths, configPaths, digest, digest);
        LiveSourceIdentity.verifyCaptured(identity, accepted, clock.instant());
        return from(identity, packageRootIdentity);
    }

    static LiveSourceReplayProvenance parse(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) return null;
        if (!node.isObject() || !VERSION.equals(node.path("schemaVersion").asText()))
            throw new IllegalArgumentException("Unsupported live-source replay provenance");
        node.fieldNames().forEachRemaining(field -> {
            if (!List.of("schemaVersion", "sourceDigest", "definitionDigest", "packageId", "packageRootIdentity",
                    "globalConfigPath", "environment", "serverVersion", "serverCommit", "workerSchemaRegistryDigest",
                    "packageLogicalPaths", "configLogicalPaths").contains(field))
                throw new IllegalArgumentException("Unknown live-source replay provenance field");
        });
        LiveSourceReplayProvenance provenance = new LiveSourceReplayProvenance(
                text(node, "sourceDigest"), text(node, "definitionDigest"), text(node, "packageId"),
                text(node, "packageRootIdentity"), text(node, "globalConfigPath"), text(node, "environment"),
                text(node, "serverVersion"), text(node, "serverCommit"), text(node, "workerSchemaRegistryDigest"),
                paths(node.get("packageLogicalPaths")), paths(node.get("configLogicalPaths")));
        provenance.recordedIdentity();
        return provenance;
    }

    static LiveSourceReplayProvenance parse(Map<String, Object> value) {
        if (value == null) return null;
        return parse((JsonNode) ServerRuntime.JSON.valueToTree(value));
    }

    Map<String, Object> view() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("schemaVersion", VERSION);
        view.put("sourceDigest", sourceDigest);
        view.put("definitionDigest", definitionDigest);
        view.put("packageId", packageId);
        view.put("packageRootIdentity", packageRootIdentity);
        view.put("globalConfigPath", globalConfigPath);
        view.put("environment", environment);
        view.put("serverVersion", serverVersion);
        view.put("serverCommit", serverCommit);
        view.put("workerSchemaRegistryDigest", workerSchemaRegistryDigest);
        view.put("packageLogicalPaths", packageLogicalPaths);
        view.put("configLogicalPaths", configLogicalPaths);
        return view;
    }

    ObjectNode json() {
        return (ObjectNode) ServerRuntime.JSON.valueToTree(view());
    }

    /**
     * Rebuild a comparison identity. Expiry and fingerprint are placeholders: recorded expiry is
     * not source provenance, and the fingerprint is checked only for shape.
     */
    LiveSourceIdentity.ValidatedExecutionIdentity recordedIdentity() {
        return new LiveSourceIdentity.ValidatedExecutionIdentity(
                sourceDigest, "0".repeat(64), definitionDigest, packageId, "recorded", 0,
                globalConfigPath, environment, serverVersion, serverCommit, workerSchemaRegistryDigest,
                packageLogicalPaths, configLogicalPaths, "recorded-provenance", Instant.EPOCH);
    }

    boolean sameRegistration(String currentPackageRootIdentity) {
        return packageRootIdentity.equals(currentPackageRootIdentity);
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank())
            throw new IllegalArgumentException("Live-source replay provenance is incomplete");
        return value.asText();
    }

    private static List<String> paths(JsonNode node) {
        if (node == null || !node.isArray() || node.isEmpty())
            throw new IllegalArgumentException("Live-source replay provenance is incomplete");
        List<String> paths = new ArrayList<>();
        node.forEach(item -> {
            if (!item.isTextual()) throw new IllegalArgumentException("Live-source replay provenance path is invalid");
            paths.add(item.asText());
        });
        return paths;
    }
}
