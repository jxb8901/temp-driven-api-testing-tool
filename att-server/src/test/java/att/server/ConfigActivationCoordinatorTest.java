package att.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import att.server.api.source.SourceManagementContracts.ActivationState;
import att.server.api.source.SourceManagementContracts.ActivationStatus;
import att.server.api.source.SourceManagementContracts.RevisionIdentity;
import att.server.api.source.SourceManagementContracts.RevisionKind;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConfigActivationCoordinatorTest {
    private static final String SCOPE = SourceRevisionDomains.CENTRAL_SCOPE_ID;
    @TempDir Path temp;

    @Test void unavailableGuardKeepsSeededCentralRevisionAndDoesNotClaimActive() {
        ConfigActivationCoordinator coordinator = ConfigActivationCoordinator.unavailable();
        RevisionIdentity initial = revision("a");
        coordinator.seed(SCOPE, initial);

        ActivationStatus status = coordinator.activationStatus(SCOPE);
        assertEquals(ActivationState.UNAVAILABLE, status.state);
        assertEquals(initial.revision, status.publishedRevision.revision);
        assertNull(status.activeRevision);
        assertEquals("ATT-CONFIG-ACTIVATION-STATUS-UNAVAILABLE", status.failureCode);
    }

    @Test void externalMirrorDriftIsVisibleAndClearsAfterTheMirrorMatchesTheAcceptedSource() {
        AtomicBoolean mirrorMatches = new AtomicBoolean(true);
        RevisionIdentity accepted = revision("a");
        ConfigActivationCoordinator coordinator = new ConfigActivationCoordinator(guard(accepted, mirrorMatches));
        coordinator.seed(SCOPE, accepted);
        assertEquals(ActivationState.ACTIVE, coordinator.activationStatus(SCOPE).state);

        mirrorMatches.set(false);
        ActivationStatus drifted = coordinator.activationStatus(SCOPE);
        assertEquals(ActivationState.FAILED, drifted.state);
        assertEquals("ATT-CONFIG-EXTERNAL-SOURCE-DRIFT", drifted.failureCode);

        mirrorMatches.set(true);
        ActivationStatus recovered = coordinator.activationStatus(SCOPE);
        assertEquals(ActivationState.ACTIVE, recovered.state);
        assertEquals(accepted.revision, recovered.activeRevision.revision);
    }

    @Test void persistedDriftRemainsVisibleAfterRestart() {
        AtomicBoolean mirrorMatches = new AtomicBoolean(true);
        RevisionIdentity accepted = revision("a");
        Path statusFile = temp.resolve("config-activation-status.json");
        ConfigActivationCoordinator first = ConfigActivationCoordinator.fileBacked(guard(accepted, mirrorMatches), statusFile);
        first.seed(SCOPE, accepted);
        mirrorMatches.set(false);
        assertEquals("ATT-CONFIG-EXTERNAL-SOURCE-DRIFT", first.activationStatus(SCOPE).failureCode);

        ConfigActivationCoordinator restarted = ConfigActivationCoordinator.fileBacked(guard(accepted, mirrorMatches), statusFile);
        restarted.seed(SCOPE, accepted);
        ActivationStatus status = restarted.activationStatus(SCOPE);
        assertEquals(ActivationState.FAILED, status.state);
        assertEquals("ATT-CONFIG-EXTERNAL-SOURCE-DRIFT", status.failureCode);
        assertEquals(accepted.revision, status.activeRevision.revision);
    }

    @Test void persistedUnverifiedCandidateIsNotPromotedByAnActiveLookingReadback() {
        RevisionIdentity lastKnownGood = revision("a");
        RevisionIdentity candidate = revision("b");
        ActivationStatus legacyFailure = new ActivationStatus(SCOPE, candidate, lastKnownGood,
                ActivationState.FAILED, "ATT-CONFIG-ACTIVATION-FAILED");
        ConfigActivationCoordinator.StatusStore store = new ConfigActivationCoordinator.StatusStore() {
            private ActivationStatus value = legacyFailure;
            @Override public ActivationStatus load(String scopeId) { return value; }
            @Override public void save(ActivationStatus status) { value = status; }
        };
        ConfigActivationCoordinator coordinator = new ConfigActivationCoordinator(
                guard(lastKnownGood, new AtomicBoolean(true)), store);
        coordinator.seed(SCOPE, lastKnownGood);

        ActivationStatus status = coordinator.activationStatus(SCOPE);
        assertEquals(ActivationState.FAILED, status.state);
        assertEquals(candidate.revision, status.publishedRevision.revision);
        assertEquals(lastKnownGood.revision, status.activeRevision.revision);
        assertEquals("ATT-CONFIG-ACTIVATION-FAILED", status.failureCode);
    }

    private static ConfigActivationCoordinator.RuntimeGuard guard(
            RevisionIdentity accepted, AtomicBoolean mirrorMatches) {
        return new ConfigActivationCoordinator.RuntimeGuard() {
            @Override public boolean available() { return true; }

            @Override public ActivationStatus status(String scopeId) {
                if (!SCOPE.equals(scopeId)) return null;
                if (!mirrorMatches.get())
                    return new ActivationStatus(scopeId, accepted, accepted, ActivationState.FAILED,
                            "ATT-CONFIG-EXTERNAL-SOURCE-DRIFT");
                return new ActivationStatus(scopeId, accepted, accepted, ActivationState.ACTIVE, null);
            }
        };
    }

    private static RevisionIdentity revision(String suffix) {
        return RevisionIdentity.of(RevisionKind.CONFIG_SOURCE, SCOPE, suffix.repeat(64));
    }
}
