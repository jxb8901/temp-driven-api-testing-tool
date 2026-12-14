package att.server;

import att.server.api.source.SourceManagementContracts.InvalidationScope;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** Tracks scoped inspection generations and invalidates stale read-only caches and drafts. */
final class SourcePublicationLifecycle {
    interface Invalidator { void invalidate(InvalidationScope scope); }

    private final Invalidator invalidator;
    private final Map<String, AtomicLong> generations = new ConcurrentHashMap<>();

    SourcePublicationLifecycle(Invalidator invalidator) {
        this.invalidator = java.util.Objects.requireNonNull(invalidator);
    }

    void invalidate(InvalidationScope scope) {
        if (scope == null || scope.packageId == null) return;
        generations.computeIfAbsent(key(scope.packageId, scope.environment), ignored -> new AtomicLong()).incrementAndGet();
        invalidator.invalidate(scope);
    }

    long generation(String packageId, String environment) {
        long packageGeneration = currentGeneration(packageId, null);
        if (environment == null) return packageGeneration;
        return packageGeneration + currentGeneration(packageId, environment);
    }

    private long currentGeneration(String packageId, String environment) {
        AtomicLong value = generations.get(key(packageId, environment));
        return value == null ? 0 : value.get();
    }

    private static String key(String packageId, String environment) {
        return packageId + "\n" + (environment == null ? "*" : environment);
    }
}
