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
            "configurationProvenance", "packageId", "environment",
            // applyInspectionPolicy overlays these from the Server's trusted configuration;
            // they are Worker policy, not semantic inputs approved by a RUN definition.
            "safeTextSources", "externalTextSources", "externalSourceRoots", "maxSourceBytes",
            "maxResponseBytes", "sourceBrowsingEnabled", "sourceBrowsingPolicy", "sourceDenyGlobs",
            "redactionEnabled", "sensitivePaths", "sensitiveFieldPatterns");

    private ApprovedExecutionRequest() { }

    static boolean matches(Job job, LiveSourceIdentity.ValidatedExecutionIdentity approval) {
        return mismatchedFields(job, approval).isEmpty();
    }

    /** Safe diagnostic for stale validated requests: names mismatched fields, never their values. */
    static Set<String> mismatchedFields(Job job, LiveSourceIdentity.ValidatedExecutionIdentity approval) {
        java.util.TreeSet<String> mismatches = new java.util.TreeSet<>();
        if (job == null || job.request == null || job.executionSpec == null || approval == null)
            return Set.of("job-or-approval");
        try {
            JsonNode definition = JobExecutionSpec.parse(job.executionSpec).definition();
            String executionType = definition.path("executionType").asText();
            if (!executionType.equals(Job.executionType(job.command))) mismatches.add("executionType");
            if (job.request.command != null && !job.request.command.isBlank()
                    && !job.command.equalsIgnoreCase(job.request.command))
                mismatches.add("command");
            if (job.request.environment == null || job.request.environment.isBlank()
                    || !approval.environment().equals(job.request.environment))
                mismatches.add("environment");
            if (!approval.packageId().equals(definition.path("packageId").asText())
                    || (definition.hasNonNull("environment")
                        && !approval.environment().equals(definition.get("environment").asText())))
                mismatches.add("approved-definition-identity");
            ObjectNode approved = approvedWorker(definition);
            ObjectNode actual = (ObjectNode) ServerRuntime.JSON.valueToTree(job.request);
            Iterator<Map.Entry<String, JsonNode>> fields = approved.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (SERVER_OWNED.contains(field.getKey())) continue;
                JsonNode value = actual.get(field.getKey());
                if ((value == null || absent(value)) && absent(field.getValue())) continue;
                if (value == null || !field.getValue().equals(value)) mismatches.add(field.getKey());
            }
            fields = actual.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (SERVER_OWNED.contains(field.getKey()) || approved.has(field.getKey())) continue;
                if (!absent(field.getValue())) mismatches.add("unexpected:" + field.getKey());
            }
        } catch (Exception unavailable) {
            mismatches.add("execution-snapshot");
        }
        return java.util.Collections.unmodifiableSet(mismatches);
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

    private static boolean absent(JsonNode value) {
        return value == null || value.isNull() || value.isMissingNode()
                || (value.isBoolean() && !value.booleanValue())
                || (value.isArray() && value.isEmpty())
                || (value.isObject() && value.isEmpty())
                || (value.isTextual() && value.asText().isBlank());
    }
}
