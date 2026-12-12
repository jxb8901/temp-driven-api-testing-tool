package att.server;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class LiveSourceReplayPolicyTest {
    private static final Instant NOW = Instant.parse("2026-12-12T12:00:00Z");

    @Test void sourceAndCanonicalDefinitionMatchAcrossExpiryFingerprintAndRegistryLifecycleChanges() throws Exception {
        String definition = definitionDigest("smoke", "fixture-user-1", false);
        String reorderedDefinition = definitionDigest("smoke", "fixture-user-1", true);
        assertEquals(definition, reorderedDefinition, "Object key order must not change canonical definition identity");

        var recorded = identity("1", "SIT", "registry-before", 7, "a", NOW.minusSeconds(60),
                definition, hex("2"), "original-owner");
        var fresh = identity("1", "SIT", "registry-after-unrelated-change", 1, "a", NOW.plusSeconds(60),
                reorderedDefinition, hex("3"), "authorized-admin");

        assertEquals(LiveSourceReplayPolicy.Decision.SOURCE_DEFINITION_MATCH,
                LiveSourceReplayPolicy.strictMatch(recorded, fresh, NOW));
    }

    @Test void strictComparisonRejectsSameSourceWithDifferentTargetOrInput() throws Exception {
        String originalDefinition = definitionDigest("smoke", "fixture-user-1", false);
        var recorded = identity("1", "SIT", "registry-r1", 7, "a", NOW.minusSeconds(60),
                originalDefinition, hex("2"), "operator");
        String differentTarget = definitionDigest("payments", "fixture-user-1", false);
        String differentInput = definitionDigest("smoke", "fixture-user-2", false);
        assertNotEquals(originalDefinition, differentTarget);
        assertNotEquals(originalDefinition, differentInput);

        assertEquals(LiveSourceReplayPolicy.Decision.SOURCE_OR_CONTEXT_MISMATCH,
                LiveSourceReplayPolicy.strictMatch(recorded,
                        identity("1", "SIT", "registry-r1", 7, "a", NOW.plusSeconds(60),
                                differentTarget, hex("3"), "operator"), NOW));
        assertEquals(LiveSourceReplayPolicy.Decision.SOURCE_OR_CONTEXT_MISMATCH,
                LiveSourceReplayPolicy.strictMatch(recorded,
                        identity("1", "SIT", "registry-r1", 7, "a", NOW.plusSeconds(60),
                                differentInput, hex("4"), "operator"), NOW));
    }

    @Test void strictComparisonRejectsChangedSourceOrExecutionContextWithoutFallingBackToLatest() throws Exception {
        String definition = definitionDigest("smoke", "fixture-user-1", false);
        var recorded = identity("1", "SIT", "registry-r1", 7, "a", NOW.minusSeconds(60),
                definition, hex("2"), "operator");
        var changedSource = identity("6", "SIT", "registry-r1", 7, "a", NOW.plusSeconds(60),
                definition, hex("3"), "operator");
        var changedContext = identity("1", "UAT", "registry-r1", 7, "b", NOW.plusSeconds(60),
                definition, hex("2"), "operator");

        assertEquals(LiveSourceReplayPolicy.Decision.SOURCE_OR_CONTEXT_MISMATCH,
                LiveSourceReplayPolicy.strictMatch(recorded, changedSource, NOW));
        assertEquals(LiveSourceReplayPolicy.Decision.SOURCE_OR_CONTEXT_MISMATCH,
                LiveSourceReplayPolicy.strictMatch(recorded, changedContext, NOW));
        assertEquals(LiveSourceReplayPolicy.Decision.LATEST_REVALIDATED,
                LiveSourceReplayPolicy.acceptExplicitLatest(changedSource, NOW));
    }

    @Test void sourceComparisonDoesNotGrantOwnerOrAdministratorAuthorization() throws Exception {
        String definition = definitionDigest("smoke", "fixture-user-1", false);
        var originalOwnerObservation = identity("1", "SIT", "registry-r1", 7, "a", NOW.minusSeconds(60),
                definition, hex("2"), "job-owner");
        var currentAdminObservation = identity("1", "SIT", "registry-r2", 8, "a", NOW.plusSeconds(60),
                definition, hex("3"), "administrator");

        assertEquals(LiveSourceReplayPolicy.Decision.SOURCE_DEFINITION_MATCH,
                LiveSourceReplayPolicy.strictMatch(originalOwnerObservation, currentAdminObservation, NOW),
                "A source/definition comparison is not the permission decision for a replay");
    }

    @Test void strictFailsClosedForMissingBuildOrSchemaIdentityOrExpiredCurrentValidation() throws Exception {
        String definition = definitionDigest("smoke", "fixture-user-1", false);
        var recorded = identity("1", "SIT", "registry-r1", 7, "a", NOW.minusSeconds(60),
                definition, hex("2"), "operator");
        var missingSchema = new LiveSourceIdentity.ValidatedExecutionIdentity(
                recorded.sourceDigest(), recorded.executionFingerprint(), recorded.definitionDigest(),
                recorded.packageId(), recorded.packageRegistryRevision(), recorded.packageRegistryGeneration(),
                recorded.globalConfigPath(), recorded.environment(), recorded.serverVersion(), recorded.serverCommit(),
                null, recorded.packageLogicalPaths(), recorded.configLogicalPaths(), recorded.principal(), NOW.plusSeconds(60));
        var missingCommit = new LiveSourceIdentity.ValidatedExecutionIdentity(
                recorded.sourceDigest(), recorded.executionFingerprint(), recorded.definitionDigest(),
                recorded.packageId(), recorded.packageRegistryRevision(), recorded.packageRegistryGeneration(),
                recorded.globalConfigPath(), recorded.environment(), recorded.serverVersion(), "unknown",
                recorded.workerSchemaRegistryDigest(), recorded.packageLogicalPaths(), recorded.configLogicalPaths(),
                recorded.principal(), NOW.plusSeconds(60));
        var expired = identity("1", "SIT", "registry-r1", 7, "a", NOW,
                definition, hex("3"), "operator");

        assertEquals(LiveSourceReplayPolicy.Decision.UNAVAILABLE,
                LiveSourceReplayPolicy.strictMatch(recorded, missingSchema, NOW));
        assertEquals(LiveSourceReplayPolicy.Decision.UNAVAILABLE,
                LiveSourceReplayPolicy.strictMatch(recorded, missingCommit, NOW));
        assertEquals(LiveSourceReplayPolicy.Decision.UNAVAILABLE,
                LiveSourceReplayPolicy.strictMatch(recorded, expired, NOW));
        assertEquals(LiveSourceReplayPolicy.Decision.UNAVAILABLE,
                LiveSourceReplayPolicy.acceptExplicitLatest(expired, NOW));
    }

    private static LiveSourceIdentity.ValidatedExecutionIdentity identity(String sourceDigest,
            String environment, String registryRevision, long registryGeneration, String schemaDigest,
            Instant expiresAt, String definitionDigest, String fingerprint, String validationPrincipal) {
        return new LiveSourceIdentity.ValidatedExecutionIdentity(
                hex(sourceDigest), fingerprint, definitionDigest, "pkg", registryRevision,
                registryGeneration, "global/config.yaml", environment, "4.7.0", "commit-a",
                hex(schemaDigest), List.of("templates/run.yaml"), List.of("global/config.yaml"),
                validationPrincipal, expiresAt);
    }

    private static String definitionDigest(String target, String input, boolean reverseFieldOrder) throws Exception {
        ObjectNode definition = ServerRuntime.JSON.createObjectNode();
        ObjectNode targetNode = ServerRuntime.JSON.createObjectNode().put("type", "case").put("id", target);
        ObjectNode inputNode = ServerRuntime.JSON.createObjectNode().put("user", input);
        if (reverseFieldOrder) {
            definition.set("inputs", inputNode);
            definition.set("target", targetNode);
            definition.put("executionType", "run");
        } else {
            definition.put("executionType", "run");
            definition.set("target", targetNode);
            definition.set("inputs", inputNode);
        }
        return LiveSourceIdentity.definitionDigest(definition);
    }

    private static String hex(String prefix) { return prefix.repeat(64); }
}
