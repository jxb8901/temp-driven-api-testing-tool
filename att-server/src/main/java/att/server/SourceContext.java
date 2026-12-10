package att.server;

import att.server.api.source.SourceManagementContracts.RevisionIdentity;
import att.server.api.source.SourceManagementContracts.RevisionKind;

/** Server-resolved source identities for one validated execution. */
record SourceContext(String packageId, String registryRevision, String packageRevision,
                     String configRevision, String environment, String schemaRevision,
                     String engineVersion, String engineRevision) {
    RevisionIdentity packageSource() {
        return RevisionIdentity.of(RevisionKind.PACKAGE_SOURCE, packageId, packageRevision);
    }

    RevisionIdentity configSource() {
        return RevisionIdentity.of(RevisionKind.CONFIG_SOURCE, ChangeSetPublisher.CENTRAL_SCOPE_ID, configRevision);
    }
}
