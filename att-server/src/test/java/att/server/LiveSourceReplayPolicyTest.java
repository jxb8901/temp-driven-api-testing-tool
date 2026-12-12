package att.server;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LiveSourceReplayPolicyTest {
    private static final Instant NOW = Instant.parse("2026-12-12T12:00:00Z");

    @Test void strictMatchesLogicalSourceAcrossApprovalExpiryAndDefinitionChanges() {
        var recorded = identity("1", "SIT", 7, "a", NOW.minusSeconds(60), "2", "3");
        var fresh = identity("1", "SIT", 7, "a", NOW.plusSeconds(60), "4", "5");

        assertEquals(LiveSourceReplayPolicy.Decision.STRICT_MATCH,
                LiveSourceReplayPolicy.strictMatch(recorded, fresh, NOW));
    }

    @Test void strictRejectsChangedSourceOrExecutionContextWithoutSelectingLatest() {
        var recorded = identity("1", "SIT", 7, "a", NOW.minusSeconds(60), "2", "3");
        var changedSource = identity("6", "SIT", 7, "a", NOW.plusSeconds(60), "2", "3");
        var changedContext = identity("1", "UAT", 8, "b", NOW.plusSeconds(60), "2", "3");

        assertEquals(LiveSourceReplayPolicy.Decision.STRICT_MISMATCH,
                LiveSourceReplayPolicy.strictMatch(recorded, changedSource, NOW));
        assertEquals(LiveSourceReplayPolicy.Decision.STRICT_MISMATCH,
                LiveSourceReplayPolicy.strictMatch(recorded, changedContext, NOW));
        assertEquals(LiveSourceReplayPolicy.Decision.LATEST_REVALIDATED,
                LiveSourceReplayPolicy.acceptExplicitLatest(changedSource, NOW));
    }

    @Test void strictFailsClosedForMissingContextOrExpiredCurrentValidation() {
        var recorded = identity("1", "SIT", 7, "a", NOW.minusSeconds(60), "2", "3");
        var missingSchema = new LiveSourceIdentity.ValidatedExecutionIdentity(
                recorded.sourceDigest(), recorded.executionFingerprint(), recorded.definitionDigest(),
                recorded.packageId(), recorded.packageRegistryRevision(), recorded.packageRegistryGeneration(),
                recorded.globalConfigPath(), recorded.environment(), recorded.serverVersion(), recorded.serverCommit(),
                null, recorded.packageLogicalPaths(), recorded.configLogicalPaths(), recorded.principal(), NOW.plusSeconds(60));
        var expired = identity("1", "SIT", 7, "a", NOW, "2", "3");

        assertEquals(LiveSourceReplayPolicy.Decision.UNAVAILABLE,
                LiveSourceReplayPolicy.strictMatch(recorded, missingSchema, NOW));
        assertEquals(LiveSourceReplayPolicy.Decision.UNAVAILABLE,
                LiveSourceReplayPolicy.strictMatch(recorded, expired, NOW));
        assertEquals(LiveSourceReplayPolicy.Decision.UNAVAILABLE,
                LiveSourceReplayPolicy.acceptExplicitLatest(expired, NOW));
    }

    private static LiveSourceIdentity.ValidatedExecutionIdentity identity(String sourceDigest,
            String environment, long registryGeneration, String schemaDigest,
            Instant expiresAt, String definitionDigest, String fingerprint) {
        return new LiveSourceIdentity.ValidatedExecutionIdentity(
                hex(sourceDigest), hex(fingerprint), hex(definitionDigest), "pkg", "registry-r1",
                registryGeneration, "global/config.yaml", environment, "4.7.0", "commit-a",
                hex(schemaDigest), List.of("templates/run.yaml"), List.of("global/config.yaml"),
                "operator", expiresAt);
    }

    private static String hex(String prefix) { return prefix.repeat(64); }
}
