/* Author: Jeffrey + ChatGPT */
package att.template;

import att.Version;
import att.config.SchemaSupport;

import org.yaml.snakeyaml.Yaml;
import att.config.YamlSupport;
import att.resource.PackageResourceResolver;

import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/** Recursively indexes V2 template directories by full path and symbolic name. */
public final class StageTemplateLoader {
    private static void rejectLogLevel(Map<String, Object> document) {
        Object configured = document.get("actions");
        if (!(configured instanceof Map)) return;
        for (Map.Entry<?, ?> entry : ((Map<?, ?>) configured).entrySet()) {
            if (SchemaSupport.isDisabledKey(entry.getKey())) continue;
            Object action = entry.getValue();
            if (action instanceof Map && "log".equals(((Map<?, ?>) action).get("type"))
                    && ((Map<?, ?>) action).containsKey("level"))
                throw new IllegalArgumentException("Log.level was removed; delete level and use message or value + format. Log entries have no severity semantics.");
        }
    }

    private static final Map<DescriptorKey, Map<String, Object>> DESCRIPTORS = new LinkedHashMap<DescriptorKey, Map<String, Object>>();
    private static final Map<DescriptorKey, StageTemplate> TEMPLATES = new LinkedHashMap<DescriptorKey, StageTemplate>();
    private static final AtomicLong LOADS = new AtomicLong();
    private static final AtomicLong HITS = new AtomicLong();
    private final Path root;
    private final Path projectRoot;
    private final Map<String, Path> byPath = new LinkedHashMap<String, Path>();
    private final Map<String, Path> byName = new LinkedHashMap<String, Path>();

    public StageTemplateLoader(Path projectRoot, Path templatesRoot) throws Exception {
        this(projectRoot, templatesRoot, true);
    }

    /**
     * Creates a loader that can index only static descriptors.  Debugging uses
     * this mode so an unrelated broken template cannot prevent a selected
     * target from being inspected and executed.
     */
    public StageTemplateLoader(Path projectRoot, Path templatesRoot, boolean validateAll) throws Exception {
        this.projectRoot = projectRoot;
        PackageResourceResolver resources = new PackageResourceResolver(projectRoot);
        Path configured = templatesRoot.isAbsolute() ? templatesRoot : projectRoot.resolve(templatesRoot);
        Path candidate = resources.internalCandidate(configured);
        // Native Packages may omit templates/ entirely; treat an absent root as an empty catalog.
        if (!Files.exists(candidate, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            this.root = candidate;
            return;
        }
        this.root = resources.fromInternalPath(candidate, PackageResourceResolver.Kind.DIRECTORY).canonicalPath();
        index(validateAll);
    }

    public StageTemplate load(String reference) throws Exception {
        Path directory = byName.get(reference);
        try {
            if (directory == null) {
                att.core.IdentifierValidator.relativePath(reference, "Template path");
                directory = byPath.get(reference);
            }
            if (directory == null) throw new IllegalArgumentException("No template has this symbolic name or templates-root-relative path. Available template names: " + String.join(", ", byName.keySet()));
            return loadDirectory(reference, directory);
        } catch (att.validation.DiagnosticException e) {
            throw e;
        } catch (Exception e) {
            att.validation.JsonSchemaVerifier.SchemaValidationException schema = att.validation.JsonSchemaVerifier.SchemaValidationException.find(e);
            att.validation.DiagnosticException error = new att.validation.DiagnosticException(att.validation.DiagnosticCodes.TEMPLATE_INVALID,
                    "Invalid template '" + reference + "'", e.getMessage(),
                    directory == null ? root.toString() : directory.resolve("template.yaml").toString(),
                    schema == null ? "template" : schema.field(), null, null, null, reference, null,
                    "Correct the template name/path, descriptor field, action contract, payload, or referenced call.", e);
            if (directory == null) throw error;
            if (schema == null) throw YamlSupport.locate(error, directory.resolve("template.yaml"), error.field());
            throw YamlSupport.locateSchema(error, directory.resolve("template.yaml"), schema.structuredViolations());
        }
    }

    public StageTemplate loadSelected(String reference) throws Exception {
        return load(reference);
    }

    /** Resolves a symbolic name or root-relative path to its canonical templates-root-relative path. */
    public String canonicalPath(String reference) throws Exception {
        Path directory = byName.get(reference);
        if (directory == null) {
            att.core.IdentifierValidator.relativePath(reference, "Template path");
            directory = byPath.get(reference);
        }
        if (directory == null)
            throw new IllegalArgumentException("No template has the requested symbolic name or path");
        return root.relativize(directory).toString().replace('\\', '/');
    }

    public List<StageTemplate> all() throws Exception {
        List<String> paths = new ArrayList<String>(byPath.keySet());
        java.util.Collections.sort(paths);
        List<StageTemplate> templates = new ArrayList<StageTemplate>();
        // Route through the public loader so schema/YAML failures retain the
        // descriptor path and structured violation details.
        for (String path : paths) templates.add(load(path));
        return templates;
    }
    public List<String> paths() {
        List<String> paths = new ArrayList<String>(byPath.keySet());
        java.util.Collections.sort(paths);
        return java.util.Collections.unmodifiableList(paths);
    }

    private void index(boolean validateAll) throws Exception {
        if (!Files.isDirectory(root)) throw new IllegalArgumentException("Templates root does not exist: " + root);
        try (Stream<Path> paths = Files.walk(root)) {
            java.util.Iterator<Path> iterator = paths.filter(Files::isDirectory).iterator();
            while (iterator.hasNext()) {
                Path directory = iterator.next();
                Path descriptor = directory.resolve("template.yaml");
                if (!Files.isRegularFile(descriptor) || Files.isSymbolicLink(descriptor)) continue;
                String relative = root.relativize(directory).toString().replace('\\', '/');
                byPath.put(relative, directory);
                if (!validateAll) {
                    String symbolic = staticName(descriptor);
                    if (!symbolic.isEmpty()) {
                        Path previous = byName.put(symbolic, directory);
                        if (previous != null) throw new IllegalArgumentException("Duplicate template name '" + symbolic + "': " + previous + ", " + directory);
                    }
                    continue;
                }
                Map<String, Object> yaml;
                try {
                    yaml = yaml(descriptor);
                } catch (Exception error) {
                    att.validation.JsonSchemaVerifier.SchemaValidationException schema = att.validation.JsonSchemaVerifier.SchemaValidationException.find(error);
                    att.validation.DiagnosticException diagnostic = new att.validation.DiagnosticException(
                            att.validation.DiagnosticCodes.TEMPLATE_INVALID,
                            "Invalid template descriptor",
                            error.getMessage(), descriptor.toString(), schema == null ? "template" : schema.field(),
                            null, null, null, null, null,
                            "Correct the YAML syntax and template descriptor fields at the reported location.", error);
                    if (schema == null) throw YamlSupport.locate(diagnostic, descriptor, diagnostic.field());
                    throw YamlSupport.locateSchema(diagnostic, descriptor, schema.structuredViolations());
                }
                Object name = yaml.get("name");
                if (name != null && !String.valueOf(name).trim().isEmpty()) {
                    String symbolic = String.valueOf(name).trim();
                    Path previous = byName.put(symbolic, directory);
                    if (previous != null) throw new IllegalArgumentException("Duplicate template name '" + symbolic + "': " + previous + ", " + directory);
                }
            }
        }
    }

    private String staticName(Path descriptor) throws Exception {
        String text = new String(Files.readAllBytes(descriptor), java.nio.charset.StandardCharsets.UTF_8);
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("(?m)^name:[ \\t]*(?:[\\\"']([^\\\"']+)[\\\"']|([^#\\r\\n]+?))[ \\t]*(?:#.*)?$").matcher(text);
        if (!matcher.find()) return "";
        String value = matcher.group(1) == null ? matcher.group(2) : matcher.group(1);
        return value == null ? "" : value.trim();
    }

    private StageTemplate loadDirectory(String reference, Path directory) throws Exception {
        if (!directory.normalize().startsWith(root)) throw new IllegalArgumentException("Template escapes root: " + reference);
        Path descriptor = directory.resolve("template.yaml");
        DescriptorKey key = DescriptorKey.of(descriptor);
        synchronized (TEMPLATES) {
            StageTemplate cached = TEMPLATES.get(key);
            if (cached != null) { HITS.incrementAndGet(); return cached; }
        }
        Map<String, Object> map = yaml(descriptor);
        rejectLegacyResultFields(map, descriptor);
        String schemaVersion = String.valueOf(map.get("schemaVersion"));
        boolean current = Version.TEMPLATE_SCHEMA.equals(schemaVersion);
        if (current) rejectLogLevel(map);
        boolean historicalV35 = Version.HISTORICAL_TEMPLATE_SCHEMA_V3_5.equals(schemaVersion);
        boolean historicalV34 = Version.HISTORICAL_TEMPLATE_SCHEMA_V3_4.equals(schemaVersion);
        boolean historical = historicalV35 || historicalV34;
        if (!current && !historical) {
            Path declaredSchema = att.validation.SchemaFiles.resolveVersion(projectRoot, schemaVersion);
            Path currentSchema = att.validation.SchemaFiles.resolve(projectRoot, "att-template-v3.6.schema.json");
            att.validation.SchemaMigrationGuidance.verify(declaredSchema, currentSchema, map,
                    schemaVersion, Version.TEMPLATE_SCHEMA);
            throw new IllegalArgumentException("Unsupported template schemaVersion '" + schemaVersion
                    + "'; ATT 4.1.0 supports only " + Version.TEMPLATE_SCHEMA
                    + ". Render now returns String, command Tool parsing uses stdoutFormat, and Log file/fields migrate to value. See docs/reference/appendices/migrations.md.");
        }
        Path schema = att.validation.SchemaFiles.resolve(projectRoot,
                current ? "att-template-v3.6.schema.json" : historicalV35 ? "att-template-v3.5.schema.json" : "att-template-v3.4.schema.json");
        if (current) att.validation.SchemaMigrationGuidance.verify(schema, schema, map, schemaVersion, Version.TEMPLATE_SCHEMA);
        else att.validation.JsonSchemaVerifier.verify(schema, map);
        SchemaSupport.requireVersion(map, schemaVersion, "template");
        SchemaSupport.rejectUnknown(map, "template", "schemaVersion", "name", "description", "actions");
        SchemaSupport.string(map.get("description"), "template.description", true);
        List<TemplateAction> actions = new ArrayList<TemplateAction>();
        Object configured = map.get("actions");
        if (!(configured instanceof Map)) throw new IllegalArgumentException("Template actions must be an ordered map: " + directory);
        for (Map.Entry<?, ?> entry : ((Map<?, ?>) configured).entrySet()) {
            if (SchemaSupport.isDisabledKey(entry.getKey())) continue;
            if (!(entry.getValue() instanceof Map)) throw new IllegalArgumentException("Action must be a map: " + entry.getKey());
            String actionKey = String.valueOf(entry.getKey());
            if (actionKey.trim().isEmpty() || actionKey.contains(".")) throw new IllegalArgumentException("Action key must be non-blank and dot-free: " + actionKey);
            Map<?, ?> actionMap = (Map<?, ?>) entry.getValue();
            att.testdata.TestdataSyntax.rejectDirectReferences(actionMap, "Template action " + actionKey);
            if (current) rejectRemovedActionContract(actionMap, actionKey, descriptor);
            SchemaSupport.rejectUnknown(actionMap, "actions." + actionKey,
                    current || historical
                            ? new String[]{"type", "onFailure", "retry", "evidence", "description", "name", "expression", "payload", "value", "format", "call", "assert", "expected", "actual", "message", "level", "timeoutMs", "db", "query", "update", "use", "runWhen"}

                            : new String[]{"type", "onFailure", "retry", "description", "name", "expression", "payload", "renderAs", "saveAs", "overwrite", "call", "assert", "expected", "actual", "message", "file", "level", "fields", "timeoutMs"});
            SchemaSupport.string(actionMap.get("type"), "actions." + actionKey + ".type", true);
            if (actionMap.get("description") != null) SchemaSupport.string(actionMap.get("description"), "actions." + actionKey + ".description", true);
            if (!(current || historical) && actionMap.get("overwrite") != null && !(actionMap.get("overwrite") instanceof Boolean)) throw new IllegalArgumentException("actions." + actionKey + ".overwrite must be a boolean");
            for (String mapping : current || historical ? new String[]{"retry", "evidence", "query", "update"}
                    : new String[]{"retry", "fields"}) {
                if (actionMap.get(mapping) != null && !(actionMap.get(mapping) instanceof Map)) throw new IllegalArgumentException("actions." + actionKey + "." + mapping + " must be a map");
            }
            if ((current || historical) && "flow".equals(String.valueOf(actionMap.get("type")))
                    && !att.flow.FlowRegistry.isCanonicalId(String.valueOf(actionMap.get("use")))) {
                throw new IllegalArgumentException("actions." + actionKey + ".use must be one static canonical Flow ID ending in .vN");
            }
            actions.add(new TemplateAction(actionKey, objectMap(actionMap), schemaVersion));
        }
        if (actions.isEmpty()) throw new IllegalArgumentException("Template must contain at least one action: " + directory);
        // Keep the descriptor path on the loaded model. Runtime/validation failures
        // must point at the physical template.yaml that declared the action.
        StageTemplate loaded = new StageTemplate(text(map.get("name"), reference), directory, actions, schemaVersion, descriptor);
        synchronized (TEMPLATES) {
            removeOlder(TEMPLATES, key.path);
            StageTemplate previous = TEMPLATES.put(key, loaded);
            if (previous == null) LOADS.incrementAndGet(); else return previous;
        }
        return loaded;
    }

    private void rejectRemovedActionContract(Map<?, ?> action, String actionId, Path descriptor) {
        for (String field : new String[]{"result", "render", "file", "fields"}) if (action.containsKey(field)) {
            String replacement = "result".equals(field)
                    ? "Remove the common Action result block. Keep the typed value in output.result; configure optional helper output with helper evidence.output. Render returns String; Log uses value and format."
                    : "Field '" + field + "' is no longer part of the Action contract. Render returns String and Log uses message, value, and format.";
            throw new att.validation.DiagnosticException(att.validation.DiagnosticCodes.TEMPLATE_INVALID,
                    "Removed common Action result field '" + field + "'", "Action " + actionId + " uses a field removed by " + Version.TEMPLATE_SCHEMA,
                    descriptor.toString(), "actions." + actionId + "." + field, null, null, null, null, actionId, replacement, null);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> yaml(Path file) throws Exception {
        DescriptorKey key = DescriptorKey.of(file);
        synchronized (DESCRIPTORS) {
            Map<String, Object> cached = DESCRIPTORS.get(key);
            if (cached != null) return cached;
        }
        {
            Object loaded = YamlSupport.load(file);
            if (!(loaded instanceof Map)) throw new IllegalArgumentException("Template must be a YAML map: " + file);
            Map<String, Object> result = new LinkedHashMap<String, Object>();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) loaded).entrySet()) result.put(String.valueOf(e.getKey()), e.getValue());
            synchronized (DESCRIPTORS) { removeOlder(DESCRIPTORS, key.path); DESCRIPTORS.put(key, result); }
            return result;
        }
    }

    public static Stats stats() { return new Stats(LOADS.get(), HITS.get()); }
    static void clearForTests() { synchronized (DESCRIPTORS) { DESCRIPTORS.clear(); } synchronized (TEMPLATES) { TEMPLATES.clear(); } LOADS.set(0); HITS.set(0); }
    private static <T> void removeOlder(Map<DescriptorKey, T> cache, Path path) { java.util.Iterator<DescriptorKey> keys = cache.keySet().iterator(); while (keys.hasNext()) if (keys.next().path.equals(path)) keys.remove(); }

    public static final class Stats {
        private final long loads; private final long hits;
        private Stats(long loads, long hits) { this.loads = loads; this.hits = hits; }
        public long loads() { return loads; }
        public long hits() { return hits; }
    }

    private static final class DescriptorKey {
        private final Path path; private final long size; private final long modified;
        private DescriptorKey(Path path, long size, long modified) { this.path = path; this.size = size; this.modified = modified; }
        private static DescriptorKey of(Path file) throws Exception { Path canonical = file.toRealPath(); return new DescriptorKey(canonical, Files.size(canonical), Files.getLastModifiedTime(canonical).toMillis()); }
        @Override public boolean equals(Object value) { if (!(value instanceof DescriptorKey)) return false; DescriptorKey other = (DescriptorKey) value; return size == other.size && modified == other.modified && path.equals(other.path); }
        @Override public int hashCode() { int result = path.hashCode(); result = 31 * result + Long.valueOf(size).hashCode(); return 31 * result + Long.valueOf(modified).hashCode(); }
    }

    private Map<String, Object> objectMap(Map<?, ?> value) {
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        for (Map.Entry<?, ?> e : value.entrySet()) result.put(String.valueOf(e.getKey()), e.getValue());
        return result;
    }
    private void rejectLegacyResultFields(Map<String, Object> template, Path descriptor) {
        Object configured = template.get("actions");
        if (!(configured instanceof Map)) return;
        for (Map.Entry<?, ?> entry : ((Map<?, ?>) configured).entrySet()) {
            if (SchemaSupport.isDisabledKey(entry.getKey())) continue;
            if (!(entry.getValue() instanceof Map)) continue;
            Map<?, ?> action = (Map<?, ?>) entry.getValue();
            String actionId = String.valueOf(entry.getKey());
            String type = String.valueOf(action.get("type"));
            if (action.containsKey("renderAs")) {
                String format = String.valueOf(action.get("renderAs"));
                String suggestion = "Legacy field 'renderAs' is no longer supported. Render returns the exact rendered String and does not create a file. The old format hint has no replacement.";
                throw new att.validation.DiagnosticException(att.validation.DiagnosticCodes.TEMPLATE_INVALID,
                        "Legacy Action field 'renderAs' is not supported", "Action " + actionId + " uses renderAs under schemaVersion " + template.get("schemaVersion"),
                        descriptor.toString(), "actions." + actionId + ".renderAs", null, null, null, null, actionId, suggestion, null);
            }
            if (action.containsKey("saveAs")) {
                Object old = action.get("saveAs");
                Map<?, ?> save = old instanceof Map ? (Map<?, ?>) old : java.util.Collections.emptyMap();
                String format = save.get("format") == null ? null : String.valueOf(save.get("format"));
                String path = save.get("path") == null ? (old instanceof String ? String.valueOf(old) : null) : String.valueOf(save.get("path"));
                StringBuilder suggestion = new StringBuilder("Action saveAs file persistence was removed in ATT 3.6.2. Render now returns String; Tool/DB Actions keep their typed output.result. There is no implicit file replacement.");
                throw new att.validation.DiagnosticException(att.validation.DiagnosticCodes.TEMPLATE_INVALID,
                        "Legacy Action field 'saveAs' is not supported", "Action " + actionId + " uses saveAs under schemaVersion " + template.get("schemaVersion"),
                        descriptor.toString(), "actions." + actionId + ".saveAs", null, null, null, null, actionId, suggestion.toString(), null);
            }
        }
    }
    private String text(Object value, String fallback) { return value == null ? fallback : String.valueOf(value); }
}
