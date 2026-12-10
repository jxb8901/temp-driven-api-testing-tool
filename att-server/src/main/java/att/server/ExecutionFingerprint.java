package att.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/** Logical identity for an eligible execution within its owner-bound draft. */
final class ExecutionFingerprint {
    private ExecutionFingerprint() { }

    static String selectedDependencies(List<Map<String,Object>> dependencies) throws IOException {
        List<String> rows=new ArrayList<>(dependencies.size());
        for(Map<String,Object> dependency:dependencies) {
            rows.add(ServerRuntime.JSON.writeValueAsString(canonical(ServerRuntime.JSON.valueToTree(dependency))));
        }
        Collections.sort(rows);
        return digest(ServerRuntime.JSON.writeValueAsBytes(rows));
    }

    // Callers supply only a spec whose inputs passed the sensitive-input retention check.
    // Host roots, opaque revision IDs and registration bindings are validated independently.
    static String approved(String command,JobExecutionSpec spec,SourceContext context,
                           String packageContent,String configContent,String selectedDependencies) throws IOException {
        ObjectNode input=ServerRuntime.JSON.createObjectNode();
        input.put("schema","att-approved-execution-fingerprint/v1");
        input.put("command",command);
        input.put("packageContent",packageContent);
        input.put("configContent",configContent);
        input.put("environment",context.environment());
        input.put("engineVersion",context.engineVersion());
        input.put("engineRevision",context.engineRevision());
        input.put("schemaRevision",context.schemaRevision());
        input.put("selectedDependencies",selectedDependencies);
        input.set("definition",spec.definition());
        if(spec.has("sourcePath"))input.set("sourcePath",spec.path("sourcePath"));
        return digest(ServerRuntime.JSON.writeValueAsBytes(canonical(input)));
    }

    private static JsonNode canonical(JsonNode value) {
        if(value.isObject()) {
            ObjectNode sorted=ServerRuntime.JSON.createObjectNode();
            List<String> names=new ArrayList<>();
            value.fieldNames().forEachRemaining(names::add);
            Collections.sort(names);
            for(String name:names)sorted.set(name,canonical(value.get(name)));
            return sorted;
        }
        if(value.isArray()) {
            var ordered=ServerRuntime.JSON.createArrayNode();
            for(JsonNode item:value)ordered.add(canonical(item));
            return ordered;
        }
        return value;
    }

    private static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch(NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable",unavailable);
        }
    }
}
