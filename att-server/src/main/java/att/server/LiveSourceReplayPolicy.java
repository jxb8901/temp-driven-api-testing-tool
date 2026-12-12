package att.server;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Source-side policy seam for replay of new-format Jobs. This helper does not validate a
 * definition, authorize a caller, read source files, persist provenance, capture source, or
 * dispatch work. Callers must supply the recorded identity and the result of a fresh canonical
 * live-source validation for the explicit replay request.
 */
/** Package-private source/definition comparison seam; no decision here authorizes replay. */
final class LiveSourceReplayPolicy {
    enum Decision { SOURCE_DEFINITION_MATCH, SOURCE_OR_CONTEXT_MISMATCH, UNAVAILABLE, LATEST_REVALIDATED }

    private LiveSourceReplayPolicy() { }

    /**
     * Compare selected source and canonical definition identity with a current validation result.
     * This is not replay authorization: the caller must freshly resolve the trusted current
     * registration, enforce the persisted strict replay intent, and authorize the current caller
     * against the original Job owner separately. The recorded approval may have expired; its
     * expiry is not source provenance. The current validation must still be unexpired at comparison
     * time.
     */
    static Decision strictMatch(LiveSourceIdentity.ValidatedExecutionIdentity recorded,
                                LiveSourceIdentity.ValidatedExecutionIdentity fresh,
                                Instant now) {
        if (now == null || !complete(recorded) || !complete(fresh) || !fresh.expiresAt().isAfter(now))
            return Decision.UNAVAILABLE;
        return sameSourceAndDefinition(recorded, fresh)
                ? Decision.SOURCE_DEFINITION_MATCH : Decision.SOURCE_OR_CONTEXT_MISMATCH;
    }

    /**
     * Accept an explicitly requested latest-source review after canonical validation. This is
     * a separate entry point: a strict mismatch never calls it or falls back to it.
     */
    static Decision acceptExplicitLatest(LiveSourceIdentity.ValidatedExecutionIdentity fresh,
                                         Instant now) {
        if (now == null || !complete(fresh) || !fresh.expiresAt().isAfter(now))
            return Decision.UNAVAILABLE;
        return Decision.LATEST_REVALIDATED;
    }

    /**
     * Admission revision/generation describe a whole-registry observation, and principal names
     * the validator. None is a durable source/definition equality key or an authorization check.
     */
    private static boolean sameSourceAndDefinition(LiveSourceIdentity.ValidatedExecutionIdentity left,
                                                  LiveSourceIdentity.ValidatedExecutionIdentity right) {
        return left.sourceDigest().equals(right.sourceDigest())
                && left.definitionDigest().equals(right.definitionDigest())
                && left.packageId().equals(right.packageId())
                && left.globalConfigPath().equals(right.globalConfigPath())
                && left.environment().equals(right.environment())
                && left.serverVersion().equals(right.serverVersion())
                && left.serverCommit().equals(right.serverCommit())
                && left.workerSchemaRegistryDigest().equals(right.workerSchemaRegistryDigest())
                && left.packageLogicalPaths().equals(right.packageLogicalPaths())
                && left.configLogicalPaths().equals(right.configLogicalPaths());
    }

    private static boolean complete(LiveSourceIdentity.ValidatedExecutionIdentity identity) {
        return identity != null
                && digest(identity.sourceDigest())
                && digest(identity.executionFingerprint())
                && digest(identity.definitionDigest())
                && token(identity.packageId())
                && token(identity.packageRegistryRevision())
                && identity.packageRegistryGeneration() >= 0
                && logicalPath(identity.globalConfigPath())
                && token(identity.environment())
                && token(identity.serverVersion())
                && token(identity.serverCommit())
                && !"unknown".equalsIgnoreCase(identity.serverCommit().trim())
                && digest(identity.workerSchemaRegistryDigest())
                && logicalPaths(identity.packageLogicalPaths())
                && logicalPaths(identity.configLogicalPaths())
                && identity.configLogicalPaths().contains(identity.globalConfigPath())
                && token(identity.principal())
                && identity.expiresAt() != null;
    }

    private static boolean logicalPaths(List<String> paths) {
        if (paths == null || paths.isEmpty() || paths.size() > 20_000) return false;
        Set<String> unique = new HashSet<>();
        String previous = null;
        for (String path : paths) {
            if (!logicalPath(path) || !unique.add(path) || previous != null && previous.compareTo(path) >= 0)
                return false;
            previous = path;
        }
        return true;
    }

    private static boolean logicalPath(String value) {
        if (value == null || value.isBlank() || value.length() > 1024 || value.startsWith("/")
                || value.indexOf('\\') >= 0 || value.indexOf(':') >= 0
                || value.chars().anyMatch(Character::isISOControl)) return false;
        String[] segments = value.split("/", -1);
        if (segments.length > 64) return false;
        for (String segment : segments)
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) return false;
        return true;
    }

    private static boolean token(String value) {
        return value != null && !value.isBlank() && value.chars().noneMatch(Character::isISOControl);
    }

    private static boolean digest(String value) {
        return value != null && value.matches("[a-f0-9]{64}");
    }
}
