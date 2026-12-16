/* Author: Jeffrey + ChatGPT */
package att.migrate;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** One inventory or conversion diagnostic for a Package resource. */
public final class MigrationResourceReport {
    private final String kind;
    private final MigrationStatus status;
    private final String sourcePath;
    private final String destinationPath;
    private final String sourceId;
    private final String destinationId;
    private final String reason;
    private final Map<String, Object> details;

    public MigrationResourceReport(String kind, MigrationStatus status, String sourcePath, String destinationPath,
                                   String sourceId, String destinationId, String reason, Map<String, Object> details) {
        this.kind = kind;
        this.status = status;
        this.sourcePath = sourcePath;
        this.destinationPath = destinationPath;
        this.sourceId = sourceId;
        this.destinationId = destinationId;
        this.reason = reason;
        this.details = details == null ? Collections.<String, Object>emptyMap() : new LinkedHashMap<String, Object>(details);
    }

    public String kind() { return kind; }
    public MigrationStatus status() { return status; }
    public String sourcePath() { return sourcePath; }
    public String destinationPath() { return destinationPath; }
    public String sourceId() { return sourceId; }
    public String destinationId() { return destinationId; }
    public String reason() { return reason; }
    public Map<String, Object> details() { return Collections.unmodifiableMap(details); }

    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        map.put("kind", kind);
        map.put("status", status.name());
        if (sourcePath != null) map.put("sourcePath", sourcePath);
        if (destinationPath != null) map.put("destinationPath", destinationPath);
        if (sourceId != null) map.put("sourceId", sourceId);
        if (destinationId != null) map.put("destinationId", destinationId);
        if (reason != null) map.put("reason", reason);
        if (!details.isEmpty()) map.put("details", details);
        return map;
    }
}
