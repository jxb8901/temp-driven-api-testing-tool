package att.server;

import att.server.api.WorkerRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * Compares a Job's Worker request with the request produced by the approved execution definition.
 * Server-owned runtime fields are ignored. Missing or additional semantic inputs are rejected.
 */
final class ApprovedExecutionRequest {
    private static final Set<String> SERVER_OWNED = Set.of(
            "jobId", "requestId", "protocolVersion", "packageRoot", "config", "command",
            "sourceSnapshotArchivePath", "sourceSnapshotArchiveSha256", "sourceSnapshotDirectory",
            "sourceSnapshotConfigPath", "inspectionSourceRevision", "packageRegistryRevision",
            "expectedExecutionRevisionDigest", "expectedRevisionDigest", "expectedSchemaRegistryDigest",
            "sourceOperationValidationFingerprint", "sourceOperationExpectedExecutionRevisionDigest",
            "sourceOperationExpectedSchemaRegistryDigest", "sourceOperationExpectedManifestDigest",
            "sourceOperationExpectedConfigurationIdentity", "sourceOperationExpectedEffectiveFingerprint",
            "executionEnvironment", "liveOutputMaxEntryChars", "liveOutputMaxEntryLines",
            "inspectionSourceRole", "inspectionCacheEpoch", "outputDirectory", "registeredPackageId",
            "configurationProvenance", "packageId", "environment");

    private ApprovedExecutionRequest() { }

    static boolean matches(Job job, LiveSourceIdentity.ValidatedExecutionIdentity approval) {
        if (job == null || job.request == null || job.executionSpec == null || approval == null) return false;
        try {
            JsonNode definition = JobExecutionSpec.parse(job.executionSpec).definition();
            String executionType = definition.path("executionType").asText();
            if (!executionType.equals(Job.executionType(job.command))) return false;
            if (job.request.command != null && !job.request.command.isBlank()
                    && !job.command.equalsIgnoreCase(job.request.command))
                return false;
            if (job.request.environment == null || job.request.environment.isBlank()
                    || !approval.environment().equals(job.request.environment))
                return false;
            if (!approval.packageId().equals(definition.path("packageId").asText())
                    || (definition.hasNonNull("environment")
                        && !approval.environment().equals(definition.get("environment").asText()))) return false;
            ObjectNode approved = approvedWorker(definition);
            ObjectNode actual = (ObjectNode) ServerRuntime.JSON.valueToTree(job.request);
            if (!sameSemanticFields(approved, actual)) return false;
            return extraSemanticFieldsAbsent(approved, actual);
        } catch (Exception unavailable) {
            return false;
        }
    }

    private static ObjectNode approvedWorker(JsonNode definition) {
        String executionType = definition.path("executionType").asText();
        if ("run".equals(executionType))
            return RunDefinition.parseRetained(definition).workerInput.deepCopy();
        ObjectNode worker = ServerRuntime.JSON.createObjectNode();
        worker.put("packageId", definition.path("packageId").asText());
        if (definition.has("environment")) worker.set("environment", definition.get("environment").deepCopy());
        if (definition.has("scenario")) worker.set("inlineLoadScenario", definition.get("scenario").deepCopy());
        return worker;
    }

    private static boolean sameSemanticFields(ObjectNode approved, ObjectNode actual) {
        Iterator<Map.Entry<String, JsonNode>> fields = approved.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            if (SERVER_OWNED.contains(field.getKey())) continue;
            JsonNode value = actual.get(field.getKey());
            if ((value == null || absent(value)) && absent(field.getValue())) continue;
            if (value == null || !field.getValue().equals(value)) return false;
        }
        return true;
    }

    private static boolean extraSemanticFieldsAbsent(ObjectNode approved, ObjectNode actual) {
        Iterator<Map.Entry<String, JsonNode>> fields = actual.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            if (SERVER_OWNED.contains(field.getKey()) || approved.has(field.getKey())) continue;
            if (!absent(field.getValue())) return false;
        }
        return true;
    }

    private static boolean absent(JsonNode value) {
        return value == null || value.isNull() || value.isMissingNode()
                || (value.isBoolean() && !value.booleanValue())
                || (value.isArray() && value.isEmpty())
                || (value.isObject() && value.isEmpty())
                || (value.isTextual() && value.asText().isBlank());
    }
}
