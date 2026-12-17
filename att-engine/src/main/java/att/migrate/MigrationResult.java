/* Author: Jeffrey + ChatGPT */
package att.migrate;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Aggregate offline migrate outcome. */
public final class MigrationResult {
    private final Path packageRoot;
    private final Path outputRoot;
    private final boolean dryRun;
    private final boolean success;
    private final List<MigrationResourceReport> resources;
    private final Map<String, String> caseIdMappings;
    private final Map<String, Integer> counts;

    public MigrationResult(Path packageRoot, Path outputRoot, boolean dryRun, boolean success,
                           List<MigrationResourceReport> resources, Map<String, String> caseIdMappings) {
        this.packageRoot = packageRoot;
        this.outputRoot = outputRoot;
        this.dryRun = dryRun;
        this.success = success;
        this.resources = resources == null ? Collections.<MigrationResourceReport>emptyList()
                : Collections.unmodifiableList(new ArrayList<MigrationResourceReport>(resources));
        this.caseIdMappings = caseIdMappings == null ? Collections.<String, String>emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<String, String>(caseIdMappings));
        this.counts = tally(this.resources);
    }

    public Path packageRoot() { return packageRoot; }
    public Path outputRoot() { return outputRoot; }
    public boolean dryRun() { return dryRun; }
    public boolean success() { return success; }
    public List<MigrationResourceReport> resources() { return resources; }
    public Map<String, String> caseIdMappings() { return caseIdMappings; }
    public Map<String, Integer> counts() { return counts; }

    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        map.put("command", "migrate");
        map.put("dryRun", Boolean.valueOf(dryRun));
        map.put("success", Boolean.valueOf(success));
        map.put("packageRoot", packageRoot == null ? null : packageRoot.toString());
        if (outputRoot != null) map.put("outputRoot", outputRoot.toString());
        map.put("counts", counts);
        map.put("caseIdMappings", caseIdMappings);
        List<Map<String, Object>> items = new ArrayList<Map<String, Object>>();
        for (MigrationResourceReport report : resources) items.add(report.toMap());
        map.put("resources", items);
        return map;
    }

    private static Map<String, Integer> tally(List<MigrationResourceReport> resources) {
        Map<String, Integer> counts = new LinkedHashMap<String, Integer>();
        for (MigrationStatus status : MigrationStatus.values()) counts.put(status.name(), Integer.valueOf(0));
        for (MigrationResourceReport report : resources) {
            String key = report.status().name();
            counts.put(key, Integer.valueOf(counts.get(key).intValue() + 1));
        }
        counts.put("TOTAL", Integer.valueOf(resources.size()));
        return counts;
    }
}
