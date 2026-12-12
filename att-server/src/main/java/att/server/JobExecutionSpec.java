package att.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Safe runnable definition, separate from Worker transport, logs and redacted previews. */
final class JobExecutionSpec {
    static final String VERSION="att-job-execution/v2";
    private static final String LEGACY_VERSION="att-job-execution/v1";
    static final int MAX_BYTES=262144;
    final ObjectNode value;

    JobExecutionSpec(ObjectNode definition,String revision,String sourcePath) {
        value=ServerRuntime.JSON.createObjectNode();value.put("schemaVersion",VERSION);
        value.put("revisionPolicy","reject-package-changes");value.put("revision",revision);
        value.set("definition",definition.deepCopy());
        if(sourcePath!=null)value.put("sourcePath",sourcePath);
        validate();
    }
    private JobExecutionSpec(ObjectNode value){this.value=value;validate();}
    static JobExecutionSpec parse(String json) throws Exception {
        if(json==null||json.getBytes(StandardCharsets.UTF_8).length>MAX_BYTES)throw new IllegalArgumentException("Execution snapshot is unavailable");
        JsonNode node=ServerRuntime.JSON.readTree(json);
        if(!(node instanceof ObjectNode object))throw new IllegalArgumentException("Invalid execution snapshot");
        return new JobExecutionSpec(object);
    }
    String json() throws Exception {
        String result=ServerRuntime.JSON.writeValueAsString(value);
        if(result.getBytes(StandardCharsets.UTF_8).length>MAX_BYTES)throw new IllegalArgumentException("Execution snapshot exceeds the retention limit");
        return result;
    }
    ObjectNode definition(){return ((ObjectNode)value.get("definition")).deepCopy();}
    java.util.Map<String,Object> configuration(){return value.path("configuration").isObject()?att.server.api.ConfigurationSnapshot.copy(ServerRuntime.JSON.convertValue(value.get("configuration"),java.util.Map.class)):null;}
    JobExecutionSpec withConfiguration(java.util.Map<String,Object> configuration) {
        if(configuration!=null)value.set("configuration",ServerRuntime.JSON.valueToTree(att.server.api.ConfigurationSnapshot.copy(configuration)));
        return this;
    }
    JobExecutionSpec withSourceProvenance(Map<String,Object> provenance) {
        if (provenance != null) {
            value.set("sourceProvenance", ServerRuntime.JSON.valueToTree(provenance));
            validate();
        }
        return this;
    }
    JobExecutionSpec withLiveSourceProvenance(Map<String,Object> provenance) {
        if (provenance != null) {
            value.set("liveSourceProvenance", ServerRuntime.JSON.valueToTree(provenance));
            validate();
        }
        return this;
    }
    LiveSourceReplayProvenance liveSourceProvenance() {
        return value.has("liveSourceProvenance") ? LiveSourceReplayProvenance.parse(value.get("liveSourceProvenance")) : null;
    }
    String revision(){return value.path("revision").asText();}
    private void validate() {
        String version=value.path("schemaVersion").asText();
        boolean currentVersion=VERSION.equals(version),legacyVersion=LEGACY_VERSION.equals(version);
        if((!currentVersion&&!legacyVersion)||!"reject-package-changes".equals(value.path("revisionPolicy").asText())
                ||!value.path("revision").asText().matches("[a-f0-9]{64}")||!value.path("definition").isObject())
            throw new IllegalArgumentException("Unsupported execution snapshot");
        value.fieldNames().forEachRemaining(field->{if(!Set.of("schemaVersion","revisionPolicy","revision","definition","sourcePath","configuration","replay","scheduleSnapshot","sourceProvenance","liveSourceProvenance","nativeSuiteRetry").contains(field))throw new IllegalArgumentException("Unknown execution snapshot field");});
        if(value.has("configuration"))configuration();
        if(value.has("sourceProvenance"))validateSourceProvenance(value.path("sourceProvenance"));
        if(value.has("liveSourceProvenance"))LiveSourceReplayProvenance.parse(value.get("liveSourceProvenance"));
        if(value.has("replay"))validateReplay(value.path("replay"),currentVersion);
        if(value.has("nativeSuiteRetry"))validateNativeSuiteRetry(value.path("nativeSuiteRetry"),value.path("definition"));
        if(value.has("scheduleSnapshot")) {
            JsonNode snapshot=value.path("scheduleSnapshot");
            if(!snapshot.isObject()||!snapshot.path("scheduleId").asText("").matches("S[A-Za-z0-9_-]{1,79}")||!snapshot.path("version").isIntegralNumber()||snapshot.path("version").longValue()<1)
                throw new IllegalArgumentException("Invalid schedule snapshot provenance");
            snapshot.fieldNames().forEachRemaining(field->{if(!Set.of("scheduleId","version").contains(field))throw new IllegalArgumentException("Unknown schedule snapshot provenance field");});
        }
        JsonNode definition=value.get("definition");
        if(!Set.of("run","load").contains(definition.path("executionType").asText())||definition.path("packageId").asText().isBlank())
            throw new IllegalArgumentException("Invalid execution identity");
        if("run".equals(definition.path("executionType").asText()))RunDefinition.parseRetained(definition);
        else {
            definition.fieldNames().forEachRemaining(field->{if(!Set.of("executionType","packageId","environment","scenario").contains(field))throw new IllegalArgumentException("Unknown Load snapshot field");});
            if(!definition.path("scenario").isObject())throw new IllegalArgumentException("Load snapshot requires a validated scenario");
        }
        String path=value.path("sourcePath").asText("");
        if(path.length()>1024||path.chars().anyMatch(Character::isISOControl)||path.contains(":")||path.startsWith("/")||path.contains("\\")||java.util.Arrays.asList(path.split("/")).contains(".."))
            throw new IllegalArgumentException("Execution source must be package-relative");
    }
    JobExecutionSpec withScheduleSnapshot(String id,long version) {
        ObjectNode snapshot=value.putObject("scheduleSnapshot");snapshot.put("scheduleId",id);snapshot.put("version",version);validate();return this;
    }
    JobExecutionSpec withReplaySource(String sourceJobId,String sourcePolicy,String originalRevision,String effectiveRevision) {
        if(!"current".equals(sourcePolicy)&&!"strict".equals(sourcePolicy))throw new IllegalArgumentException("Unsupported replay source policy");
        ObjectNode replay=value.putObject("replay");replay.put("sourceJobId",sourceJobId);replay.put("sourcePolicy",sourcePolicy);
        replay.put("originalRevision",originalRevision);replay.put("effectiveRevision",effectiveRevision);
        return this;
    }
    JobExecutionSpec withNativeSuiteRetry(Map<String,Object> retry) {
        att.api.NativeSuiteRetryLineage lineage=att.api.NativeSuiteRetryLineage.fromMap(retry);
        if(lineage.sourceJobId()==null)throw new IllegalArgumentException("Server Native Suite retry source Job ID is required");
        value.set("nativeSuiteRetry",ServerRuntime.JSON.valueToTree(lineage.toMap()));validate();return this;
    }
    private void validateNativeSuiteRetry(JsonNode retry,JsonNode definition) {
        Map<?,?> fields=ServerRuntime.JSON.convertValue(retry,Map.class);
        att.api.NativeSuiteRetryLineage lineage=att.api.NativeSuiteRetryLineage.fromMap(fields);
        if(lineage.sourceJobId()==null||!lineage.sourceRevisionDigest().equals(value.path("revision").asText())
                ||!"nativeSuite".equals(definition.path("target").path("type").asText()))
            throw new IllegalArgumentException("Invalid Native Suite retry source identity");
        JsonNode ids=definition.path("target").path("selection").path("qualifiedCaseIds");
        if(!ids.isArray()||!ServerRuntime.JSON.convertValue(ids,List.class).equals(lineage.failedQualifiedCaseIds()))
            throw new IllegalArgumentException("Native Suite retry IDs do not match the retained execution selection");
    }
    private static void validateReplay(JsonNode replay,boolean required) {
        if(!replay.isObject()||!replay.path("sourceJobId").asText("").matches("J[A-F0-9]{16}")
                ||!Set.of("current","strict").contains(replay.path("sourcePolicy").asText())
                ||!replay.path("originalRevision").asText("").matches("[a-f0-9]{64}")
                ||!replay.path("effectiveRevision").asText("").matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("Invalid replay provenance");
        replay.fieldNames().forEachRemaining(field->{if(!Set.of("sourceJobId","sourcePolicy","originalRevision","effectiveRevision").contains(field))throw new IllegalArgumentException("Unknown replay provenance field");});
    }

    private static void validateSourceProvenance(JsonNode provenance) {
        if (!provenance.isObject() || !"att-job-source-provenance/v1".equals(provenance.path("schemaVersion").asText())
                || !provenance.path("revisions").isObject()
                || !Set.of("RETAINED", "UNAVAILABLE").contains(provenance.path("snapshotState").asText()))
            throw new IllegalArgumentException("Invalid source provenance");
        provenance.fieldNames().forEachRemaining(field -> {
            if (!Set.of("schemaVersion", "revisions", "validationFingerprint", "dependencyClosure", "snapshotState", "requiredAction").contains(field))
                throw new IllegalArgumentException("Unknown source provenance field");
        });
        String fingerprint = provenance.path("validationFingerprint").asText(null);
        if (fingerprint != null && !fingerprint.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("Invalid source validation fingerprint");
        JsonNode dependencies = provenance.path("dependencyClosure");
        if (!dependencies.isArray()) throw new IllegalArgumentException("Invalid source dependency closure");
        dependencies.forEach(dependency -> {
            if (!dependency.isObject() || !"att-source-dependency/v1".equals(dependency.path("schemaVersion").asText())
                    || !dependency.path("kind").isTextual() || !dependency.path("certainty").isTextual()
                    || (!dependency.path("canonicalPath").isTextual()&&!dependency.path("canonicalPath").isNull()))
                throw new IllegalArgumentException("Invalid source dependency");
            dependency.fieldNames().forEachRemaining(field -> {
                if (!Set.of("schemaVersion", "kind", "packageId", "environment", "logicalId", "canonicalPath",
                        "sourceFingerprint", "relationship", "callSite", "certainty").contains(field))
                    throw new IllegalArgumentException("Unknown source dependency field");
            });
            try {
                att.server.api.source.SourceManagementContracts.DependencyKind.valueOf(dependency.path("kind").asText());
                att.server.api.source.SourceManagementContracts.ReferenceCertainty.valueOf(dependency.path("certainty").asText());
            } catch (RuntimeException invalid) { throw new IllegalArgumentException("Invalid source dependency kind or certainty"); }
            String path=dependency.path("canonicalPath").asText(null);
            if(path!=null&&(path.isBlank()||path.length()>1024||path.startsWith("/")||path.contains("\\")||path.contains(":")
                    ||path.indexOf('\0')>=0||java.util.Arrays.asList(path.split("/")).contains("..")))
                throw new IllegalArgumentException("Invalid source dependency path");
            String logicalId=dependency.path("logicalId").asText(null);
            if(path==null&&(logicalId==null||logicalId.isBlank()))throw new IllegalArgumentException("Source dependency has no canonical locator");
            String sourceFingerprint=dependency.path("sourceFingerprint").asText(null);
            if(sourceFingerprint!=null&&!sourceFingerprint.matches("[a-f0-9]{64}"))
                throw new IllegalArgumentException("Invalid source dependency fingerprint");
        });
        String requiredAction=provenance.path("requiredAction").asText(null);
        if(requiredAction!=null&&(requiredAction.isBlank()||requiredAction.length()>512
                ||requiredAction.chars().anyMatch(Character::isISOControl)))
            throw new IllegalArgumentException("Invalid source snapshot action");
        JsonNode revisions = provenance.path("revisions");
        if (!"att-source-revision-set/v1".equals(revisions.path("schemaVersion").asText()))
            throw new IllegalArgumentException("Invalid source revision set");
        revisions.fieldNames().forEachRemaining(field -> {
            if (!Set.of("schemaVersion", "packageRegistration", "packageSourceRevision", "businessSource",
                    "executionRevisionDigest", "changeSet", "manifest", "configSource", "effectiveConfig",
                    "environment", "engineSchema", "scheduleSnapshot").contains(field))
                throw new IllegalArgumentException("Unknown source revision kind");
        });
        for (String field : Set.of("packageRegistration", "packageSourceRevision", "businessSource",
                "executionRevisionDigest", "changeSet", "manifest", "configSource", "effectiveConfig",
                "environment", "engineSchema", "scheduleSnapshot")) {
            JsonNode identity = revisions.get(field);
            if (identity == null || identity.isNull()) continue;
            if (!identity.isObject() || !"att-source-revision/v1".equals(identity.path("schemaVersion").asText())
                    || !identity.path("kind").isTextual() || !identity.path("scopeId").isTextual()
                    || !identity.path("revision").isTextual())
                throw new IllegalArgumentException("Invalid source revision identity");
            identity.fieldNames().forEachRemaining(name -> {
                if (!Set.of("schemaVersion", "kind", "scopeId", "qualifier", "revision").contains(name))
                    throw new IllegalArgumentException("Unknown source revision identity field");
            });
            try {
                att.server.api.source.SourceManagementContracts.RevisionKind kind =
                        att.server.api.source.SourceManagementContracts.RevisionKind.valueOf(identity.path("kind").asText());
                new att.server.api.source.SourceManagementContracts.RevisionIdentity(kind,
                        identity.path("scopeId").asText(), identity.path("qualifier").asText(null), identity.path("revision").asText());
            } catch (RuntimeException invalid) { throw new IllegalArgumentException("Invalid source revision identity"); }
        }
    }
}
