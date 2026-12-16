package att.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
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
            throw new java.io.IOException("ATT-LIVE-PROVENANCE-CONTEXT-UNAVAILABLE");
        if (accepted.revisions == null || accepted.revisions.packageRegistration == null)
            throw new java.io.IOException("ATT-LIVE-PROVENANCE-REGISTRATION-UNAVAILABLE");
        List<String> requestedPackages = canonicalPaths(requestedPackagePaths, "REQUESTED-PACKAGE");
        List<String> requestedConfigs = canonicalPaths(requestedConfigPaths, "REQUESTED-CONFIG");
        List<String> packagePaths = canonicalPaths(accepted.packageLogicalPaths, "ACCEPTED-PACKAGE");
        List<String> configPaths = canonicalPaths(accepted.configLogicalPaths, "ACCEPTED-CONFIG");
        // Worker discovery order is not part of source identity; compare the validated canonical sets.
        if (!requestedPackages.equals(packagePaths))
            throw mismatch("ATT-LIVE-PROVENANCE-PACKAGE-PATHS-MISMATCH",
                    pathSetIdentity(requestedPackages), pathSetIdentity(packagePaths));
        if (!requestedConfigs.equals(configPaths))
            throw mismatch("ATT-LIVE-PROVENANCE-CONFIG-PATHS-MISMATCH",
                    pathSetIdentity(requestedConfigs), pathSetIdentity(configPaths));
        if (accepted.packageRoot == null || accepted.configRoot == null || accepted.workerConfigPath == null
                || accepted.configRelativePath == null)
            throw new java.io.IOException("ATT-LIVE-PROVENANCE-ACCEPTED-SNAPSHOT-INCOMPLETE");
        if (!registryContext.packageId().equals(accepted.revisions.packageRegistration.scopeId))
            throw mismatch("ATT-LIVE-PROVENANCE-PACKAGE-SCOPE-MISMATCH", registryContext.packageId(),
                    accepted.revisions.packageRegistration.scopeId);
        if (!registryContext.packageRegistryRevision().equals(accepted.revisions.packageRegistration.revision))
            throw mismatch("ATT-LIVE-PROVENANCE-REGISTRY-REVISION-MISMATCH",
                    registryContext.packageRegistryRevision(), accepted.revisions.packageRegistration.revision);
        String configuredConfigPath = LiveSourceIdentity.logicalConfigPath(registryContext.globalConfigRoot(),
                registryContext.globalConfigPath());
        if (!configuredConfigPath.equals(accepted.configRelativePath))
            throw mismatch("ATT-LIVE-PROVENANCE-GLOBAL-CONFIG-PATH-MISMATCH",
                    configuredConfigPath, accepted.configRelativePath);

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

    private static List<String> canonicalPaths(List<String> paths, String role) throws java.io.IOException {
        try { return LiveSourceIdentity.validateLogicalPaths(paths, false); }
        catch (java.io.IOException invalid) {
            throw new java.io.IOException("ATT-LIVE-PROVENANCE-" + role + "-PATHS-INVALID");
        }
    }

    private static java.io.IOException mismatch(String code, String expected, String actual) {
        return new java.io.IOException(code + " expected=" + safeIdentity(expected) + " actual=" + safeIdentity(actual));
    }

    private static String safeIdentity(String value) {
        if (value == null) return "missing";
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return "length=" + bytes.length + ",sha256=" + HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException unavailable) {
            return "length=" + bytes.length + ",sha256=unavailable";
        }
    }

    private static String pathSetIdentity(List<String> paths) throws java.io.IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String path : paths) {
                digest.update(path.getBytes(StandardCharsets.UTF_8));
                digest.update((byte) '\n');
            }
            return "count=" + paths.size() + ",sha256=" + HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException unavailable) {
            throw new java.io.IOException("ATT-LIVE-PROVENANCE-DIGEST-UNAVAILABLE");
        }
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
