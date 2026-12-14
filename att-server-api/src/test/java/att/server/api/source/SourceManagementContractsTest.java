package att.server.api.source;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import att.server.api.WorkerRequest;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;

import static att.server.api.source.SourceManagementContracts.*;
import static org.junit.jupiter.api.Assertions.*;

class SourceManagementContractsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String REV_1 = repeat('a');
    private static final String REV_2 = repeat('b');
    private static final String DIGEST_1 = repeat('c');
    private static final String DIGEST_2 = repeat('d');

    @Test void revisionSerializationKeepsIndependentIdentitiesAndNeverContainsSourceValues() throws Exception {
        RevisionIdentity registration = RevisionIdentity.of(RevisionKind.PACKAGE_REGISTRATION, "registry", DIGEST_1);
        RevisionIdentity source = RevisionIdentity.of(RevisionKind.BUSINESS_SOURCE, "pay", DIGEST_2);
        RevisionIdentity manifest = RevisionIdentity.of(RevisionKind.PACKAGE_MANIFEST, "pay", REV_1);
        RevisionIdentity config = RevisionIdentity.of(RevisionKind.CONFIG_SOURCE, "central-runtime-config", REV_2);
        RevisionIdentity schedule = RevisionIdentity.of(RevisionKind.SCHEDULE_SNAPSHOT, "schedule-4", DIGEST_1);
        RevisionSet set = new RevisionSet(registration, source, null, manifest, config, null, null,
                RevisionIdentity.of(RevisionKind.ENGINE_SCHEMA, "installed-engine", DIGEST_2), schedule);
        JsonNode json = JSON.valueToTree(set);
        assertEquals(RevisionKind.BUSINESS_SOURCE.name(), json.path("businessSource").path("kind").asText());
        assertEquals(RevisionKind.CONFIG_SOURCE.name(), json.path("configSource").path("kind").asText());
        assertEquals(RevisionKind.PACKAGE_MANIFEST.name(), json.path("manifest").path("kind").asText());
        assertFalse(json.toString().contains("password"));
        assertFalse(json.toString().contains("top-secret"));
        assertThrows(IllegalArgumentException.class, () -> new RevisionSet(registration, source, null,
                config, manifest, null, null, null, null));
    }

    @Test void legacyBusinessSourceAndCanonicalPackageAndExecutionRevisionsRemainDistinct() {
        RevisionIdentity legacy = RevisionIdentity.of(RevisionKind.BUSINESS_SOURCE, "pay", DIGEST_1);
        RevisionSet oldClient = new RevisionSet(null, legacy, null, null, null, null, null, null, null);
        assertEquals(DIGEST_1, oldClient.packageSourceRevision.revision);
        assertEquals(RevisionKind.PACKAGE_SOURCE, oldClient.packageSourceRevision.kind);
        assertEquals(RevisionKind.BUSINESS_SOURCE, oldClient.businessSource.kind);

        RevisionIdentity packageSource = RevisionIdentity.of(RevisionKind.PACKAGE_SOURCE, "pay", DIGEST_1);
        RevisionIdentity execution = RevisionIdentity.of(RevisionKind.EXECUTION_REVISION, "pay@SIT", DIGEST_2);
        RevisionSet current = new RevisionSet(null, null, null, null, null, null, null, null, null,
                packageSource, execution);
        assertEquals(DIGEST_1, current.businessSource.revision);
        assertNotEquals(current.packageSourceRevision.revision, current.executionRevisionDigest.revision);
        assertEquals(1L, current.present().stream().filter(value -> value.kind == RevisionKind.PACKAGE_SOURCE).count());
        assertEquals(1L, current.present().stream().filter(value -> value.kind == RevisionKind.BUSINESS_SOURCE).count());
        assertThrows(IllegalArgumentException.class, () -> new RevisionSet(null, legacy, null, null, null,
                null, null, null, null,
                RevisionIdentity.of(RevisionKind.PACKAGE_SOURCE, "pay", DIGEST_2), execution));
    }

    @Test void workerExecutionRevisionFieldAcceptsLegacyAliasAndRejectsAmbiguousRequests() throws Exception {
        WorkerRequest legacy = JSON.readValue("{\"expectedRevisionDigest\":\"" + DIGEST_1 + "\"}", WorkerRequest.class);
        legacy.normalizeExpectedExecutionRevisionDigest();
        assertEquals(DIGEST_1, legacy.expectedExecutionRevisionDigest);
        assertEquals(DIGEST_1, legacy.expectedRevisionDigest);

        WorkerRequest current = new WorkerRequest();
        current.expectedExecutionRevisionDigest = DIGEST_2;
        current.normalizeExpectedExecutionRevisionDigest();
        assertEquals(DIGEST_2, current.expectedRevisionDigest);
        assertTrue(JSON.writeValueAsString(current).contains("expectedExecutionRevisionDigest"));

        WorkerRequest ambiguous = new WorkerRequest();
        ambiguous.expectedExecutionRevisionDigest = DIGEST_1;
        ambiguous.expectedRevisionDigest = DIGEST_2;
        assertThrows(IllegalArgumentException.class, ambiguous::normalizeExpectedExecutionRevisionDigest);
    }

    @Test void sourceRuntimeSchemaContainsOnlyActiveValidationAndResolutionContracts() throws Exception {
        JsonNode schemaNode;
        try(java.io.InputStream stream=getClass().getResourceAsStream("/schemas/att-source-management-v1.schema.json")) {
            assertNotNull(stream);
            schemaNode=JSON.readTree(stream);
        }
        com.networknt.schema.JsonSchema validator=com.networknt.schema.JsonSchemaFactory
                .getInstance(com.networknt.schema.SpecVersion.VersionFlag.V202012).getSchema(schemaNode);
        assertEquals("ATT Source Runtime Contracts v1", schemaNode.path("title").asText());
        assertEquals("https://att.example/schemas/att-source-management/v1", schemaNode.path("$id").asText());
        assertEquals(7, schemaNode.path("$defs").size(), "the schema should keep only the active runtime dependency graph");
        assertEquals(2, schemaNode.path("oneOf").size(), "retired authoring wire variants must not remain published");
        assertEquals("#/$defs/CandidateValidation", schemaNode.path("oneOf").get(0).path("$ref").asText());
        assertEquals("#/$defs/EffectiveResolution", schemaNode.path("oneOf").get(1).path("$ref").asText());
        assertFalse(schemaNode.path("$defs").has("ChangeSetView"));
        assertFalse(schemaNode.path("$defs").has("ImpactReport"));
        assertFalse(schemaNode.path("$defs").has("AuthorityContext"));
        assertFalse(schemaNode.path("$defs").has("ApiFailure"));
        assertFalse(schemaNode.path("$defs").has("Page"));
        CandidateValidation candidate=validConfigCandidate();
        assertTrue(validator.validate(JSON.valueToTree(candidate)).isEmpty());

        EffectiveResolution resolution=new EffectiveResolution("pay","SIT",DIGEST_1,true,RevisionSet.empty(),
                Collections.singletonMap("timeoutMs",ResolutionOrigin.GLOBAL_CONFIG),
                Collections.singletonMap("timeoutMs",DIGEST_2),Collections.<DependencyReference>emptyList(),
                Collections.<DependencyReference>emptyList(),Collections.<ValidationDiagnostic>emptyList());
        JsonNode serialized=JSON.valueToTree(resolution);
        assertTrue(validator.validate(serialized).isEmpty());
        assertEquals(DIGEST_2,serialized.path("semanticFingerprints").path("timeoutMs").asText());
        assertTrue(serialized.path("revisions").path("packageRegistration").isNull());
    }

    private static CandidateValidation validConfigCandidate() {
        return new CandidateValidation(Domain.CENTRAL_RUNTIME_CONFIG, "central-runtime-config", ValidationState.VALID,
                true, DIGEST_1, RevisionSet.empty(), Collections.<DependencyReference>emptyList(),
                Collections.<ValidationDiagnostic>emptyList());
    }


    private static String repeat(char value) {
        char[] result = new char[64]; Arrays.fill(result, value); return new String(result);
    }

}
