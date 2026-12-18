/* Author: Jeffrey + ChatGPT */
package att.config;

import att.Version;
import att.resource.PackageResourceResolver;

import java.io.IOException;
import java.io.Reader;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.CharacterCodingException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Locale;

/** Loads V2 global configuration. Excel and stages are intentionally rejected here. */
public final class FrameworkConfigLoader {
    private static final int MAX_SUT_METRICS_DATA_SOURCES = 64;
    private static final long MAX_SUT_METRICS_DESCRIPTOR_BYTES = 3_000_000L;
    private static final long MAX_SUT_METRICS_TOTAL_DESCRIPTOR_BYTES = 16_777_216L;

    public static final class SutMetricsRuntimeConfiguration {
        private final Map<String, Object> definitions;
        private final Map<String, FrameworkConfig> environments;
        private final Map<String, List<Map<String, Object>>> dataSourcesByEnvironment;
        private final Map<String, Map<String, String>> dataSourceDescriptorDigestsByEnvironment;
        private final Map<String, String> effectiveRevisionsByEnvironment;
        private final String configSha256;
        private final String overallRevision;

        private SutMetricsRuntimeConfiguration(Map<String, Object> definitions,
                                               Map<String, FrameworkConfig> environments,
                                               Map<String, List<Map<String, Object>>> dataSourcesByEnvironment,
                                               Map<String, Map<String, String>> dataSourceDescriptorDigestsByEnvironment,
                                               Map<String, String> effectiveRevisionsByEnvironment,
                                               String configSha256,
                                               String overallRevision) {
            this.definitions = definitions;
            this.environments = environments;
            this.dataSourcesByEnvironment = dataSourcesByEnvironment;
            this.dataSourceDescriptorDigestsByEnvironment = dataSourceDescriptorDigestsByEnvironment;
            this.effectiveRevisionsByEnvironment = effectiveRevisionsByEnvironment;
            this.configSha256 = configSha256;
            this.overallRevision = overallRevision;
        }

        public Map<String, Object> definitions() { return definitions; }
        public Map<String, FrameworkConfig> environments() { return environments; }
        public Map<String, List<Map<String, Object>>> dataSourcesByEnvironment() { return dataSourcesByEnvironment; }
        public Map<String, Map<String, String>> dataSourceDescriptorDigestsByEnvironment() { return dataSourceDescriptorDigestsByEnvironment; }
        public Map<String, String> effectiveRevisionsByEnvironment() { return effectiveRevisionsByEnvironment; }
        public String configSha256() { return configSha256; }
        public String overallRevision() { return overallRevision; }
        public String effectiveRevision(String environment) {
            if (environment == null) return null;
            return effectiveRevisionsByEnvironment.get(environment.toLowerCase(Locale.ROOT));
        }
    }

    public FrameworkConfig load(Path path) throws IOException {
        return load(path, projectRoot(path));
    }

    public FrameworkConfig load(Path path, Path projectRoot) throws IOException {
        return load(path, projectRoot, null);
    }

    /**
     * Loads one effective configuration.  A non-null environment selector is
     * resolved only by the v2.6 profile mechanism; legacy complete-config
     * files remain unchanged and do not silently reinterpret --env.
     */
    public FrameworkConfig load(Path path, Path projectRoot, String selectedEnvironment) throws IOException {
        return load(path, projectRoot, projectRoot, selectedEnvironment);
    }

    /** Future CLI/registry hook: request > selected Context > Package > Global. */
    public FrameworkConfig loadContext(Path path, Path runtimeConfigRoot, PackageContext context,
                                       String requestedEnvironment) throws IOException {
        if (context == null) throw new IllegalArgumentException("Package context is required");
        String selected = requestedEnvironment == null ? context.environment() : requestedEnvironment;
        FrameworkConfig resolved = load(path, runtimeConfigRoot, context.root(), selected);
        String origin = requestedEnvironment != null ? "request" : context.environment() != null
                ? "context" : resolved.effectiveConfiguration().environmentOrigin();
        return resolved.withEffectiveConfiguration(resolved.effectiveConfiguration().withContext(origin, context.registeredPackageId()));
    }

    /** Loads central runtime configuration while keeping package Testdata paths package-local. */
    public FrameworkConfig load(Path path, Path runtimeConfigRoot, Path packageRoot,
                                String selectedEnvironment) throws IOException {
        return loadInternal(path,runtimeConfigRoot,packageRoot,selectedEnvironment,null,false,EnvironmentReferences.execution());
    }

    /**
     * Returns a defensive, effective Runtime Config projection after validating it with the same
     * loader used for execution. The caller remains responsible for authorizing both roots and
     * for retaining the referenced descriptors needed by the selected Environment.
     */
    public Map<String, Object> effectiveExecutionProjection(Path path, Path runtimeConfigRoot,
                                                             Path packageRoot, String selectedEnvironment)
            throws IOException {
        // Resolve the Config shape and selected Environment without loading every listed
        // Helper descriptor. Admission materializes only the approved Config closure below;
        // loadAcceptedExecutionSnapshot then validates those included descriptors strictly.
        FrameworkConfig effective = loadDiscovery(path, runtimeConfigRoot, packageRoot, selectedEnvironment);
        Object parsed = YamlSupport.load(path);
        if (!(parsed instanceof Map)) throw new IllegalArgumentException("Config must be a YAML map: " + path);
        Map<String, Object> selected = resolveEnvironment((Map<?, ?>) parsed, true, true, true,
                effective.environment(), true);
        Map<String, Object> projection = new LinkedHashMap<String, Object>(selected);
        // Keep only the selected name in the environment declaration map. Package
        // Testdata validation uses declared global Environment names, while all
        // effective values and resource bindings have already been materialized
        // into this projection. Unselected profiles and their references stay out.
        projection.put("environments", Collections.singletonMap(effective.environment(), Collections.emptyMap()));
        projection.put("environment", effective.environment());
        @SuppressWarnings("unchecked")
        Map<String, Object> immutable = (Map<String, Object>) immutableProjectionValue(projection);
        return immutable;
    }

    private static Object immutableProjectionValue(Object value) {
        if (value instanceof Map) {
            Map<?, ?> source = (Map<?, ?>) value;
            Map<Object, Object> copy = new LinkedHashMap<Object, Object>();
            for (Map.Entry<?, ?> entry : source.entrySet())
                copy.put(immutableProjectionValue(entry.getKey()), immutableProjectionValue(entry.getValue()));
            return Collections.unmodifiableMap(copy);
        }
        if (value instanceof List) {
            List<?> source = (List<?>) value;
            List<Object> copy = new ArrayList<Object>(source.size());
            for (Object item : source) copy.add(immutableProjectionValue(item));
            return Collections.unmodifiableList(copy);
        }
        return value;
    }

    /**
     * Loads runnable configuration from an accepted execution snapshot. The Server has already
     * validated the selected dependency closure; unrelated descriptors may be absent or invalid
     * because immutable Config and Tool Group manifests are retained verbatim.
     */
    public FrameworkConfig loadExecutionSnapshot(Path path, Path runtimeConfigRoot, Path packageRoot,
                                                 String selectedEnvironment) throws IOException {
        return loadInternal(path, runtimeConfigRoot, packageRoot, selectedEnvironment, null, false,
                EnvironmentReferences.executionSnapshot());
    }

    /** Loads an accepted Worker snapshot and preserves failures from included helper descriptors. */
    public FrameworkConfig loadAcceptedExecutionSnapshot(Path path, Path runtimeConfigRoot, Path packageRoot,
                                                         String selectedEnvironment) throws IOException {
        return loadInternal(path, runtimeConfigRoot, packageRoot, selectedEnvironment, null, false,
                EnvironmentReferences.acceptedExecutionSnapshot());
    }

    /** Trusted parsed root for inspection snapshots; all schema and profile validation is unchanged. */
    public FrameworkConfig loadParsed(Path path, Path projectRoot, String selectedEnvironment, Object loaded) throws IOException {
        return loadInternal(path,projectRoot,projectRoot,selectedEnvironment,loaded,true,EnvironmentReferences.execution());
    }

    /** Parses descriptors and environment requirements without reading any process secret. */
    public FrameworkConfig loadDiscovery(Path path, Path runtimeConfigRoot, Path packageRoot,
                                         String selectedEnvironment) throws IOException {
        EnvironmentReferences references = EnvironmentReferences.discovery();
        return loadInternal(path, runtimeConfigRoot, packageRoot, selectedEnvironment, null, false, references)
                .forDiscovery(references.requirements(), references.helperFailures());
    }

    /** Trusted parsed metadata snapshot; never resolves process environment values. */
    public FrameworkConfig loadDiscoveryParsed(Path path, Path projectRoot, String selectedEnvironment,
                                               Object loaded) throws IOException {
        EnvironmentReferences references = EnvironmentReferences.discovery();
        return loadInternal(path, projectRoot, projectRoot, selectedEnvironment, loaded, true, references, false)
                .forDiscovery(references.requirements(), references.helperFailures());
    }

    /** Shared infrastructure inspection does not select or interpret any Package Manifest. */
    public FrameworkConfig loadGlobalDiscovery(Path path, Path runtimeConfigRoot, String selectedEnvironment) throws IOException {
        EnvironmentReferences references = EnvironmentReferences.discovery();
        return loadInternal(path, runtimeConfigRoot, runtimeConfigRoot, selectedEnvironment, null, false, references, false)
                .forDiscovery(references.requirements(), references.helperFailures());
    }

    /** Loads and validates one bounded Runtime Config source and returns its declared SUT Metrics catalog. */
    @SuppressWarnings("unchecked")
    public Map<String, Object> loadSutMetricsConfiguration(Path path, Path runtimeConfigRoot, String source) throws IOException {
        return loadSutMetricsRuntimeConfiguration(path, runtimeConfigRoot, source).definitions();
    }

    /** Validates the exact Runtime Config text and loads each declared Environment without resolving secrets. */
    @SuppressWarnings("unchecked")
    public SutMetricsRuntimeConfiguration loadSutMetricsRuntimeConfiguration(Path path, Path runtimeConfigRoot,
                                                                            String source) throws IOException {
        if (source == null) throw new IllegalArgumentException("Runtime Config source is required");
        Object loaded = YamlSupport.parse(source);
        if (!(loaded instanceof Map)) throw new IllegalArgumentException("Config must be a YAML map: " + path);
        Map<?, ?> raw = (Map<?, ?>) loaded;
        String schemaVersion = String.valueOf(raw.get("schemaVersion"));
        boolean packageLocalMetricsConfig = Version.CONFIG_SCHEMA.equals(schemaVersion);
        Object catalog = raw.get("sutMetrics");
        Map<String, Object> definitions;
        if (catalog == null) definitions = Collections.emptyMap();
        else if (!(catalog instanceof Map)) throw new IllegalArgumentException("config.sutMetrics must be a mapping");
        else {
            definitions = new LinkedHashMap<>((Map<String, Object>) catalog);
            if (packageLocalMetricsConfig) definitions.remove("dataSources");
        }

        Map<String, FrameworkConfig> environments = new LinkedHashMap<>();
        Map<String, List<Map<String, Object>>> dataSourcesByEnvironment = new LinkedHashMap<>();
        Map<String, Map<String, String>> descriptorDigestsByEnvironment = new LinkedHashMap<>();
        Map<String, String> revisionsByEnvironment = new LinkedHashMap<>();
        String configSha256 = sha256(source.getBytes(StandardCharsets.UTF_8));
        List<String> selectors = environmentSelectors(raw, packageLocalMetricsConfig);
        for (String selector : selectors) {
            FrameworkConfig framework = loadInternal(path, runtimeConfigRoot, runtimeConfigRoot, selector,
                    loaded, true, EnvironmentReferences.discovery(), false, null, false);
            String environment = framework.environment().toLowerCase(Locale.ROOT);
            Map<String, Object> effective = resolveEnvironment(raw, true, true, true, selector,
                    packageLocalMetricsConfig);
            Object effectiveCatalog = effective.get("sutMetrics");
            DataSourceSnapshot snapshot = packageLocalMetricsConfig
                    ? loadDataSourceDescriptors(effectiveCatalog, runtimeConfigRoot)
                    : inlineDataSources(effectiveCatalog);
            if (environments.put(environment, framework) != null)
                throw new IllegalArgumentException("Duplicate effective Runtime Config environment: " + environment);
            dataSourcesByEnvironment.put(environment, snapshot.dataSources);
            descriptorDigestsByEnvironment.put(environment, snapshot.descriptorDigests);
            revisionsByEnvironment.put(environment,
                    effectiveRevision(configSha256, environment, snapshot.descriptorDigests));
        }
        return new SutMetricsRuntimeConfiguration(
                Collections.unmodifiableMap(definitions),
                Collections.unmodifiableMap(environments),
                immutableDataSourcesByEnvironment(dataSourcesByEnvironment),
                immutableDigestsByEnvironment(descriptorDigestsByEnvironment),
                Collections.unmodifiableMap(revisionsByEnvironment),
                configSha256,
                overallRevision(configSha256, descriptorDigestsByEnvironment));
    }

    private static List<String> environmentSelectors(Map<?, ?> raw, boolean includeBaseEnvironment) {
        Object configured = raw.get("environments");
        if (!(configured instanceof Map)) return Collections.<String>singletonList(null);
        Map<?, ?> profiles = (Map<?, ?>) configured;
        List<String> selectors = new ArrayList<>();
        Set<String> selected = new LinkedHashSet<>();
        boolean hasActiveProfile = false;
        for (Object key : profiles.keySet()) {
            if (SchemaSupport.isDisabledKey(key)) continue;
            if (!(key instanceof String)) throw new IllegalArgumentException("config.environments keys must be strings");
            hasActiveProfile = true;
        }
        if (!hasActiveProfile) return Collections.<String>singletonList(null);

        Object defaultEnvironment = raw.get("environment");
        if (includeBaseEnvironment && defaultEnvironment instanceof String && !((String) defaultEnvironment).trim().isEmpty())
            addEnvironmentSelector(selectors, selected, (String) defaultEnvironment);
        for (Object key : profiles.keySet()) {
            if (SchemaSupport.isDisabledKey(key)) continue;
            addEnvironmentSelector(selectors, selected, (String) key);
        }
        return selectors;
    }

    private static void addEnvironmentSelector(List<String> selectors, Set<String> selected, String value) {
        String name = value.trim();
        String key = name.toLowerCase(Locale.ROOT);
        if (selected.add(key)) selectors.add(name);
    }

    private static DataSourceSnapshot inlineDataSources(Object catalog) {
        if (catalog == null) return DataSourceSnapshot.empty();
        if (!(catalog instanceof Map)) throw new IllegalArgumentException("config.sutMetrics must be a mapping");
        Object configured = ((Map<?, ?>) catalog).get("dataSources");
        if (configured == null) return DataSourceSnapshot.empty();
        if (!(configured instanceof List)) throw new IllegalArgumentException("config.sutMetrics.dataSources must be a list");
        List<?> entries = (List<?>) configured;
        if (entries.size() > MAX_SUT_METRICS_DATA_SOURCES)
            throw new IllegalArgumentException("config.sutMetrics.dataSources exceeds the descriptor limit");
        List<Map<String, Object>> sources = new ArrayList<>();
        Set<String> ids = new LinkedHashSet<>();
        for (Object entry : entries) {
            if (!(entry instanceof Map)) throw new IllegalArgumentException("config.sutMetrics.dataSources entries must be maps");
            Map<String, Object> source = immutableStringMap((Map<?, ?>) entry, "SUT Metrics Data Source");
            Object id = source.get("id");
            if (!(id instanceof String) || !ids.add(((String) id).toLowerCase(Locale.ROOT)))
                throw new IllegalArgumentException("Duplicate or invalid inline SUT Metrics Data Source ID");
            sources.add(source);
        }
        return new DataSourceSnapshot(Collections.unmodifiableList(sources), Collections.<String, String>emptyMap());
    }

    private static DataSourceSnapshot loadDataSourceDescriptors(Object catalog, Path runtimeConfigRoot) throws IOException {
        if (catalog == null) return DataSourceSnapshot.empty();
        if (!(catalog instanceof Map)) throw new IllegalArgumentException("config.sutMetrics must be a mapping");
        Object configured = ((Map<?, ?>) catalog).get("dataSources");
        if (configured == null) return DataSourceSnapshot.empty();
        if (!(configured instanceof List)) throw new IllegalArgumentException("config.sutMetrics.dataSources must be a list of descriptor paths");
        List<?> descriptors = (List<?>) configured;
        if (descriptors.size() > MAX_SUT_METRICS_DATA_SOURCES)
            throw new IllegalArgumentException("config.sutMetrics.dataSources exceeds the descriptor limit");
        if (descriptors.isEmpty()) return DataSourceSnapshot.empty();

        Path projectRoot = runtimeConfigRoot.toAbsolutePath().normalize().toRealPath();
        Path metricsRoot = projectRoot.resolve("config/sut-metrics").normalize();
        rejectSymbolicAncestors(metricsRoot, projectRoot, "SUT Metrics descriptor directory");
        if (!Files.isDirectory(metricsRoot, LinkOption.NOFOLLOW_LINKS))
            throw new IllegalArgumentException("Missing config/sut-metrics directory for declared Data Source descriptors");
        Path canonicalMetricsRoot = metricsRoot.toRealPath();
        if (!canonicalMetricsRoot.startsWith(projectRoot))
            throw new IllegalArgumentException("SUT Metrics descriptor directory escapes the Runtime Config root");

        Path descriptorSchema = att.validation.SchemaFiles.resolveVersion(projectRoot, Version.SUT_METRICS_DATA_SOURCE_SCHEMA);
        try { att.validation.JsonSchemaVerifier.compile(descriptorSchema); }
        catch (Exception unavailable) { throw new IllegalStateException("SUT Metrics Data Source schema is unavailable", unavailable); }
        List<Map<String, Object>> sources = new ArrayList<>();
        Map<String, String> digests = new LinkedHashMap<>();
        Set<Path> canonicalFiles = new LinkedHashSet<>();
        Set<String> ids = new LinkedHashSet<>();
        long totalBytes = 0;
        for (Object descriptor : descriptors) {
            if (!(descriptor instanceof String))
                throw new IllegalArgumentException("config.sutMetrics.dataSources paths must be strings");
            String authoredPath = (String) descriptor;
            if (authoredPath.length() > 512 || !authoredPath.matches("config/sut-metrics/.+\\.ya?ml"))
                throw new IllegalArgumentException("SUT Metrics Data Source paths must point to YAML files under config/sut-metrics/");
            Path relative = att.core.IdentifierValidator.relativePath(authoredPath, "config.sutMetrics.dataSources path");
            Path expectedPrefix = Paths.get("config", "sut-metrics");
            if (!relative.startsWith(expectedPrefix) || relative.getNameCount() < 3)
                throw new IllegalArgumentException("SUT Metrics Data Source path must remain inside config/sut-metrics/");
            Path logical = projectRoot.resolve(relative).normalize();
            if (!logical.startsWith(metricsRoot))
                throw new IllegalArgumentException("SUT Metrics Data Source path escapes config/sut-metrics/");
            rejectSymbolicAncestors(logical, projectRoot, "SUT Metrics Data Source descriptor");
            if (!Files.isRegularFile(logical, LinkOption.NOFOLLOW_LINKS) || !Files.isReadable(logical))
                throw new IllegalArgumentException("Missing, unreadable or unsafe SUT Metrics Data Source descriptor: " + authoredPath);
            Path canonical = logical.toRealPath();
            if (!canonical.startsWith(canonicalMetricsRoot) || !canonicalFiles.add(canonical))
                throw new IllegalArgumentException("Duplicate or out-of-directory SUT Metrics Data Source descriptor: " + authoredPath);
            BasicFileAttributes attributes = Files.readAttributes(canonical, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isRegularFile() || attributes.size() > MAX_SUT_METRICS_DESCRIPTOR_BYTES)
                throw new IllegalArgumentException("SUT Metrics Data Source descriptor exceeds the per-file size limit: " + authoredPath);
            totalBytes += attributes.size();
            if (totalBytes > MAX_SUT_METRICS_TOTAL_DESCRIPTOR_BYTES)
                throw new IllegalArgumentException("SUT Metrics Data Source descriptors exceed the total size limit");

            byte[] bytes = readStableDescriptor(canonical, authoredPath);
            String digest = sha256(bytes);
            String relativeName = relative.toString().replace('\\', '/');
            Object parsed;
            try {
                String descriptorSource = StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes)).toString();
                parsed = YamlSupport.parse(descriptorSource);
                if (!(parsed instanceof Map)) throw new IllegalArgumentException("descriptor must contain one YAML map");
                att.validation.JsonSchemaVerifier.verify(descriptorSchema, parsed);
            } catch (CharacterCodingException malformedUtf8) {
                throw new IllegalArgumentException("Invalid SUT Metrics Data Source descriptor " + relativeName + " at UTF-8", malformedUtf8);
            } catch (Exception invalid) {
                att.validation.JsonSchemaVerifier.SchemaValidationException schemaError =
                        att.validation.JsonSchemaVerifier.SchemaValidationException.find(invalid);
                String field = schemaError == null ? "YAML" : schemaError.field();
                throw new IllegalArgumentException("Invalid SUT Metrics Data Source descriptor " + relativeName + " at " + field, invalid);
            }
            Map<String, Object> source = immutableStringMap((Map<?, ?>) parsed, relativeName);
            Object id = source.get("id");
            if (!(id instanceof String) || ((String) id).trim().isEmpty()
                    || !ids.add(((String) id).toLowerCase(Locale.ROOT)))
                throw new IllegalArgumentException("Duplicate or invalid SUT Metrics Data Source ID in " + relativeName);
            sources.add(source);
            digests.put(relativeName, digest);

            if (!canonical.equals(logical.toRealPath()))
                throw new IllegalArgumentException("SUT Metrics Data Source descriptor changed while it was being loaded: " + relativeName);
        }
        return new DataSourceSnapshot(Collections.unmodifiableList(sources), Collections.unmodifiableMap(digests));
    }

    private static void rejectSymbolicAncestors(Path path, Path root, String owner) {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path normalized = path.toAbsolutePath().normalize();
        if (!normalized.startsWith(normalizedRoot)) throw new IllegalArgumentException(owner + " escapes the Runtime Config root");
        for (Path current = normalized; current != null && current.startsWith(normalizedRoot); current = current.getParent()) {
            if (Files.isSymbolicLink(current)) throw new IllegalArgumentException("Unsafe symbolic link in " + owner + ": " + normalizedRoot.relativize(current));
            if (current.equals(normalizedRoot)) break;
        }
    }

    private static byte[] readStableDescriptor(Path file, String displayPath) throws IOException {
        byte[] first = readDescriptorOnce(file, displayPath);
        byte[] second = readDescriptorOnce(file, displayPath);
        if (!Arrays.equals(first, second))
            throw new IllegalArgumentException("SUT Metrics Data Source descriptor changed while it was being read: " + displayPath);
        return first;
    }

    private static byte[] readDescriptorOnce(Path file, String displayPath) throws IOException {
        BasicFileAttributes before = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!before.isRegularFile() || before.size() > MAX_SUT_METRICS_DESCRIPTOR_BYTES)
            throw new IllegalArgumentException("Invalid or oversized SUT Metrics Data Source descriptor: " + displayPath);
        ByteArrayOutputStream output = new ByteArrayOutputStream((int) before.size());
        Set<OpenOption> options = new HashSet<>();
        options.add(StandardOpenOption.READ);
        options.add(LinkOption.NOFOLLOW_LINKS);
        try (SeekableByteChannel channel = Files.newByteChannel(file, options)) {
            if (channel.size() != before.size())
                throw new IllegalArgumentException("SUT Metrics Data Source descriptor changed while it was opened: " + displayPath);
            ByteBuffer buffer = ByteBuffer.allocate(8192);
            int read;
            long total = 0;
            while ((read = channel.read(buffer)) >= 0) {
                if (read == 0) continue;
                total += read;
                if (total > MAX_SUT_METRICS_DESCRIPTOR_BYTES)
                    throw new IllegalArgumentException("SUT Metrics Data Source descriptor exceeds the per-file size limit: " + displayPath);
                output.write(buffer.array(), 0, read);
                buffer.clear();
            }
            if (channel.size() != before.size() || total != before.size())
                throw new IllegalArgumentException("SUT Metrics Data Source descriptor changed while it was read: " + displayPath);
        }
        BasicFileAttributes after = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!after.isRegularFile() || after.size() != before.size()
                || !after.lastModifiedTime().equals(before.lastModifiedTime())
                || (before.fileKey() != null && after.fileKey() != null && !before.fileKey().equals(after.fileKey())))
            throw new IllegalArgumentException("SUT Metrics Data Source descriptor changed while it was read: " + displayPath);
        return output.toByteArray();
    }

    private static Map<String, Object> immutableStringMap(Map<?, ?> value, String owner) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : value.entrySet()) {
            if (!(entry.getKey() instanceof String)) throw new IllegalArgumentException(owner + " keys must be strings");
            copy.put((String) entry.getKey(), immutableValue(entry.getValue(), owner));
        }
        return Collections.unmodifiableMap(copy);
    }

    private static Object immutableValue(Object value, String owner) {
        if (value instanceof Map) return immutableStringMap((Map<?, ?>) value, owner);
        if (value instanceof List) {
            List<Object> copy = new ArrayList<>();
            for (Object item : (List<?>) value) copy.add(immutableValue(item, owner));
            return Collections.unmodifiableList(copy);
        }
        return value;
    }

    private static Map<String, List<Map<String, Object>>> immutableDataSourcesByEnvironment(
            Map<String, List<Map<String, Object>>> values) {
        Map<String, List<Map<String, Object>>> copy = new LinkedHashMap<>();
        for (Map.Entry<String, List<Map<String, Object>>> entry : values.entrySet()) {
            List<Map<String, Object>> sources = new ArrayList<>();
            for (Map<String, Object> source : entry.getValue()) sources.add(immutableStringMap(source, "SUT Metrics Data Source"));
            copy.put(entry.getKey().toLowerCase(Locale.ROOT), Collections.unmodifiableList(sources));
        }
        return Collections.unmodifiableMap(copy);
    }

    private static Map<String, Map<String, String>> immutableDigestsByEnvironment(Map<String, Map<String, String>> values) {
        Map<String, Map<String, String>> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, String>> entry : values.entrySet())
            copy.put(entry.getKey().toLowerCase(Locale.ROOT), Collections.unmodifiableMap(new LinkedHashMap<>(entry.getValue())));
        return Collections.unmodifiableMap(copy);
    }

    private static String effectiveRevision(String configSha256, String environment, Map<String, String> descriptorDigests) {
        MessageDigest digest = sha256Digest();
        digestField(digest, "att-effective-runtime-config/v1");
        digestField(digest, configSha256);
        digestField(digest, environment.toLowerCase(Locale.ROOT));
        List<String> paths = new ArrayList<>(descriptorDigests.keySet());
        Collections.sort(paths);
        for (String path : paths) {
            digestField(digest, path);
            digestField(digest, descriptorDigests.get(path));
        }
        return toHex(digest.digest());
    }

    private static String overallRevision(String configSha256, Map<String, Map<String, String>> descriptorDigestsByEnvironment) {
        MessageDigest digest = sha256Digest();
        digestField(digest, "att-runtime-config-overall/v1");
        digestField(digest, configSha256);
        List<String> environments = new ArrayList<>(descriptorDigestsByEnvironment.keySet());
        Collections.sort(environments);
        for (String environment : environments) {
            digestField(digest, environment.toLowerCase(Locale.ROOT));
            Map<String, String> descriptors = descriptorDigestsByEnvironment.get(environment);
            List<String> paths = new ArrayList<>(descriptors.keySet());
            Collections.sort(paths);
            for (String path : paths) {
                digestField(digest, path);
                digestField(digest, descriptors.get(path));
            }
        }
        return toHex(digest.digest());
    }

    private static void digestField(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
        digest.update(bytes);
    }

    private static String sha256(byte[] bytes) {
        return toHex(sha256Digest().digest(bytes));
    }

    private static MessageDigest sha256Digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 is unavailable", impossible); }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder value = new StringBuilder(bytes.length * 2);
        for (byte item : bytes) value.append(String.format(Locale.ROOT, "%02x", item & 0xff));
        return value.toString();
    }

    private static final class DataSourceSnapshot {
        private final List<Map<String, Object>> dataSources;
        private final Map<String, String> descriptorDigests;
        private DataSourceSnapshot(List<Map<String, Object>> dataSources, Map<String, String> descriptorDigests) {
            this.dataSources = dataSources;
            this.descriptorDigests = descriptorDigests;
        }
        private static DataSourceSnapshot empty() {
            return new DataSourceSnapshot(Collections.<Map<String, Object>>emptyList(), Collections.<String, String>emptyMap());
        }
    }

    private FrameworkConfig loadInternal(Path path, Path runtimeConfigRoot, Path packageRoot,
                                         String selectedEnvironment, Object parsed, boolean supplied, EnvironmentReferences references) throws IOException {
        return loadInternal(path, runtimeConfigRoot, packageRoot, selectedEnvironment, parsed, supplied, references, true);
    }

    /** Validates a typed Manifest candidate against trusted central profiles without publishing any file. */
    public FrameworkConfig loadPackageCandidateDiscovery(Path path, Path runtimeConfigRoot, Path packageRoot,
                                                         String selectedEnvironment, String source) throws IOException {
        PackageConfig candidate = PackageConfig.parse(packageRoot, source);
        EnvironmentReferences references = EnvironmentReferences.discovery();
        return loadInternal(path, runtimeConfigRoot, packageRoot, selectedEnvironment, null, false, references, true, candidate)
                .forDiscovery(references.requirements(), references.helperFailures());
    }

    private FrameworkConfig loadInternal(Path path, Path runtimeConfigRoot, Path packageRoot,
                                         String selectedEnvironment, Object parsed, boolean supplied, EnvironmentReferences references,
                                         boolean packageAware) throws IOException {
        return loadInternal(path, runtimeConfigRoot, packageRoot, selectedEnvironment, parsed, supplied, references, packageAware, null);
    }

    private FrameworkConfig loadInternal(Path path, Path runtimeConfigRoot, Path packageRoot,
                                         String selectedEnvironment, Object parsed, boolean supplied, EnvironmentReferences references,
                                         boolean packageAware, PackageConfig candidate) throws IOException {
        return loadInternal(path, runtimeConfigRoot, packageRoot, selectedEnvironment, parsed, supplied,
                references, packageAware, candidate, true);
    }

    private FrameworkConfig loadInternal(Path path, Path runtimeConfigRoot, Path packageRoot,
                                         String selectedEnvironment, Object parsed, boolean supplied, EnvironmentReferences references,
                                         boolean packageAware, PackageConfig candidate, boolean validateSutMetrics) throws IOException {
        long inspectionStarted=System.nanoTime();
        try {
            Object loaded=supplied?parsed:YamlSupport.load(path);
            if (!(loaded instanceof Map)) throw new IllegalArgumentException("Config must be a YAML map: " + path);
            Map<?, ?> rawMap = (Map<?, ?>) loaded;
            String schemaVersion = String.valueOf(rawMap.get("schemaVersion"));
            boolean currentConfig = Version.CONFIG_SCHEMA.equals(schemaVersion);
            boolean v210 = currentConfig
                    || Version.PREVIOUS_CONFIG_SCHEMA.equals(schemaVersion)
                    || "att-config/v2.13".equals(schemaVersion)
                    || "att-config/v2.12".equals(schemaVersion) || "att-config/v2.11".equals(schemaVersion);
            if (!v210) {
                runtimeConfigRoot = runtimeConfigRoot.toAbsolutePath().normalize();
                Path declaredSchema = att.validation.SchemaFiles.resolveVersion(runtimeConfigRoot, schemaVersion);
                Path currentSchema = schema(runtimeConfigRoot, "att-config-v2.15.schema.json");
                att.validation.SchemaMigrationGuidance.verify(declaredSchema, currentSchema, rawMap,
                        schemaVersion, Version.CONFIG_SCHEMA);
                throw new IllegalArgumentException("Unsupported config schemaVersion '" + schemaVersion
                        + "'; supported current config versions are " + Version.CONFIG_SCHEMA + " and " + Version.PREVIOUS_CONFIG_SCHEMA
                        + ". Migrate command Tool result.format to stdoutFormat and update referenced descriptors. See docs/reference/appendices/migrations.md.");
            }
            boolean v29 = v210;
            boolean v28 = false;
            boolean v27 = false;
            boolean v26 = false;
            boolean v25 = false;
            boolean v22 = false;
            runtimeConfigRoot = runtimeConfigRoot.toAbsolutePath().normalize();
            packageRoot = packageRoot.toAbsolutePath().normalize();
            String schemaName = v210 ? null : v29 ? "att-config-v2.9.schema.json" : v28 ? "att-config-v2.8.schema.json" : v27 ? "att-config-v2.7.schema.json" : v26 ? "att-config-v2.6.schema.json" : v25 ? "att-config-v2.5.schema.json" : v22 ? "att-config-v2.2.schema.json" : "att-config-v2.1.schema.json";
            Path schema = v210 ? (Version.CONFIG_SCHEMA.equals(schemaVersion)
                    ? schema(runtimeConfigRoot, "att-config-v2.15.schema.json")
                    : att.validation.SchemaFiles.resolveVersion(runtimeConfigRoot, schemaVersion))
                    : schema(runtimeConfigRoot, schemaName);
            rejectLegacyGlobalTools(rawMap);
            att.validation.SchemaMigrationGuidance.verify(schema,
                    schema(runtimeConfigRoot, "att-config-v2.15.schema.json"), rawMap, schemaVersion, Version.CONFIG_SCHEMA);
            SchemaSupport.rejectUnknown(rawMap, "config", v28
                    ? new String[]{"schemaVersion", "outputDirectory", "environment", "timeoutMs", "templates", "testcase", "run", "execution", "report", "caseLog", "xml", "toolGroups", "dbhelpers", "mqhelpers", "sshhelpers", "httphelpers", "testdata", "ssh", "tools", "environments", "packagePolicy"}
                    : v29
                    ? new String[]{"schemaVersion", "outputDirectory", "environment", "timeoutMs", "templates", "testcase", "run", "execution", "report", "caseLog", "xml", "toolGroups", "dbhelpers", "mqhelpers", "sshhelpers", "httphelpers", "testdata", "ssh", "tools", "environments", "packagePolicy", "sutMetrics"}
                    : v27
                    ? new String[]{"schemaVersion", "outputDirectory", "environment", "timeoutMs", "templates", "testcase", "run", "execution", "report", "caseLog", "xml", "toolGroups", "dbhelpers", "mqhelpers", "sshhelpers", "ssh", "tools", "environments", "packagePolicy"}
                    : v26
                    ? new String[]{"schemaVersion", "outputDirectory", "environment", "timeoutMs", "templates", "testcase", "run", "execution", "report", "caseLog", "xml", "toolGroups", "dbhelpers", "mqhelpers", "ssh", "tools", "environments", "packagePolicy"}
                    : v25
                    ? new String[]{"schemaVersion", "outputDirectory", "environment", "timeoutMs", "templates", "testcase", "run", "execution", "report", "caseLog", "xml", "toolGroups", "dbhelpers", "ssh", "tools"}
                    : v22
                    ? new String[]{"schemaVersion", "outputDirectory", "environment", "timeoutMs", "templates", "testcase", "run", "execution", "report", "caseLog", "xml", "toolGroups", "ssh", "tools"}
                    : new String[]{"schemaVersion", "outputDirectory", "environment", "timeoutMs", "templates", "testcase", "run", "report", "caseLog", "xml", "tools"});
            PackageConfig packageConfig = candidate != null ? candidate : packageAware ? PackageConfig.load(packageRoot) : PackageConfig.parse(packageRoot, "schemaVersion: att-package/v1\n");
            Set<String> declaredEnvironments = new LinkedHashSet<String>();
            if (rawMap.get("environments") instanceof Map) for (Object key : ((Map<?, ?>) rawMap.get("environments")).keySet())
                if (!SchemaSupport.isDisabledKey(key)) declaredEnvironments.add(String.valueOf(key));
            packageConfig.validateEnvironments(declaredEnvironments);
            String selector = selectedEnvironment == null ? packageConfig.defaultEnvironment() : selectedEnvironment;
            String environmentOrigin = selectedEnvironment != null ? "request" : packageConfig.defaultEnvironment() != null ? "package" : rawMap.get("environment") != null ? "global" : "runtime-default";
            Map<String, Object> map = resolveEnvironment(rawMap, v29 || v28 || v27 || v26, v29 || v28 || v27,
                    v29 || v28, selector, currentConfig);
            att.validation.SchemaMigrationGuidance.verify(schema,
                    schema(runtimeConfigRoot, "att-config-v2.15.schema.json"), map, schemaVersion, Version.CONFIG_SCHEMA);
            if (validateSutMetrics && currentConfig) loadDataSourceDescriptors(map.get("sutMetrics"), runtimeConfigRoot);
            rejectLegacyGlobalTools(map);
            validateGlobalMappings(map);
            Map<String, ToolConfig> tools = packageAware ? (references.isDiscovery()
                    ? PackageToolRegistry.loadDiscovery(packageRoot)
                    : references.tolerateInvalidDescriptors()
                            ? PackageToolRegistry.loadExecutionSnapshot(packageRoot)
                            : PackageToolRegistry.load(packageRoot))
                    : Collections.<String, ToolConfig>emptyMap();
            Map<String, SshHelperConfig> sshHelpers = (v29 || v28 || v27)
                    ? HelperDiscoveryLoader.load("ssh", map.get("sshhelpers"), runtimeConfigRoot, references,
                            new SshHelperConfigLoader(references)::load)
                    : Collections.<String, SshHelperConfig>emptyMap();
            Map<String, HttpHelperConfig> httpHelpers = (v29 || v28)
                    ? HelperDiscoveryLoader.load("http", map.get("httphelpers"), runtimeConfigRoot, references,
                            new HttpHelperConfigLoader(references)::load)
                    : Collections.<String, HttpHelperConfig>emptyMap();
            // Package Tool definitions are discovered solely from selected Package standalone files and grouped tool-group.yaml manifests.
            // Global DB/MQ/HTTP/SSH Helpers remain centrally configured.
            Map<String, DbHelperConfig> dbHelpers = (v29 || v28 || v27 || v26 || v25)
                    ? HelperDiscoveryLoader.load("db", map.get("dbhelpers"), runtimeConfigRoot, references,
                            new DbHelperConfigLoader(references)::load)
                    : Collections.<String, DbHelperConfig>emptyMap();
            Map<String, MqHelperConfig> mqHelpers = (v29 || v28 || v27 || v26)
                    ? HelperDiscoveryLoader.load("mq", map.get("mqhelpers"), runtimeConfigRoot, references,
                            new MqHelperConfigLoader(references)::load)
                    : Collections.<String, MqHelperConfig>emptyMap();
            if (!references.tolerateInvalidDescriptors()) for (ToolConfig tool : tools.values()) {
                if (tool.sshHelper().isEmpty()) continue;
                boolean known = false;
                for (String id : sshHelpers.keySet()) if (id.equalsIgnoreCase(tool.sshHelper())) known = true;
                if (!known) throw new att.validation.DiagnosticException(
                        att.validation.DiagnosticCodes.TOOL_INVALID,
                        "Package Tool references an unknown global SSH Helper",
                        "Tool '" + tool.key() + "' requires SSH Helper '" + tool.sshHelper()
                                + "' in the selected Environment.",
                        tool.sourceFile() == null ? null : tool.sourceFile().toString(),
                        "ssh.helper", null, null, null, null, null,
                        "Configure the Helper in global sshhelpers for this Environment, or fix the Tool ssh.helper reference.", null);
            }
            FrameworkConfig global = new FrameworkConfig(relativePath(map.get("outputDirectory"), "output", "outputDirectory"),
                    Paths.get("report"), Paths.get("logs"),
                    map.get("environment") == null ? "SIT" : SchemaSupport.string(map.get("environment"), "environment", true), positiveInteger(map.get("timeoutMs"), 10000, "timeoutMs"),
                    templatesRoot(map), testcasesRoot(map), tools, dbHelpers, mqHelpers, sshHelpers, httpHelpers, report(map), run(map), null, "", "", null, null, 1, xmlNamespaceMode(map), "", caseLogYamlAnchors(map), processOutput(map),
                    descriptorPaths((!packageAware || legacyTestdata(rawMap)) && (!packageAware || !packageConfig.present()) ? map.get("testdata") : null, packageRoot, "config.environments." + String.valueOf(map.get("environment")) + ".testdata"));
            if (!packageAware) return global;
            Map<?, ?> policy = rawMap.get("packagePolicy") instanceof Map ? (Map<?, ?>) rawMap.get("packagePolicy") : Collections.emptyMap();
            int timeoutCeiling = positiveInteger(policy.get("maxTimeoutMs"), 300000, "packagePolicy.maxTimeoutMs");
            return EffectiveConfigurationResolver.resolve(global, packageConfig, packageRoot, environmentOrigin,
                    PackageConfig.sha256(att.validation.JsonSupport.mapper().writeValueAsBytes(rawMap)), timeoutCeiling, legacyTestdata(rawMap), packageDiagnostics(rawMap, packageConfig), map);
        } catch (att.validation.DiagnosticException e) {
            throw YamlSupport.locate(e, path, e.field()).forPackage(packageRoot);
        } catch (Exception e) {
            att.validation.JsonSchemaVerifier.SchemaValidationException schema = att.validation.JsonSchemaVerifier.SchemaValidationException.find(e);
            String field = schema == null ? "config" : schema.field();
            boolean toolField = field != null && (field.contains("tools") || field.contains("toolGroups") || field.contains("ssh"));
            att.validation.DiagnosticException diagnostic = new att.validation.DiagnosticException(toolField ? att.validation.DiagnosticCodes.TOOL_INVALID : att.validation.DiagnosticCodes.CONFIG_INVALID,
                    toolField ? "Invalid tool configuration" : "Invalid global configuration",
                    e.getMessage(), path.toString(), field, null, null, null, null, null,
                    toolField
                            ? "Check the qualified tool/group name, descriptor fields, argument declarations, and command argv contract."
                    : "Compare the reported field with the strict config schema and correct its name, type, or value.", e);
            throw (schema == null ? YamlSupport.locate(diagnostic, path, field)
                    : YamlSupport.locateSchema(diagnostic, path, schema.structuredViolations())).forPackage(packageRoot);
        } finally {
            att.metrics.InspectionMetrics.JVM.record(att.metrics.InspectionMetrics.Stage.CONFIG_LOAD,System.nanoTime()-inspectionStarted);
        }
    }

    private static List<String> packageDiagnostics(Map<?, ?> raw, PackageConfig pkg) {
        List<String> diagnostics = new ArrayList<String>();
        boolean sharedInventory = raw.containsKey("testdata");
        if (raw.get("environments") instanceof Map) for (Object profile : ((Map<?, ?>) raw.get("environments")).values())
            if (profile instanceof Map && ((Map<?, ?>) profile).containsKey("testdata")) sharedInventory = true;
        if (sharedInventory) diagnostics.add(legacyTestdata(raw) && !pkg.present()
                ? "Deprecated shared Testdata compatibility is active; migrate this Package's owned imports to package.yaml."
                : "Deprecated shared Testdata inventory is ignored; only this Package's package.yaml declares its base Testdata registry.");
        for (String family : new String[]{"templates", "testcase"}) {
            Object section = raw.get(family);
            if (section instanceof Map && ((Map<?, ?>) section).containsKey("root") && !family.equals(((Map<?, ?>) section).get("root")))
                diagnostics.add("Shared " + family + ".root is ignored; declare a safe Package resource root in package.yaml.");
        }
        return diagnostics;
    }

    private static boolean legacyTestdata(Map<?, ?> map) {
        Object policy = map.get("packagePolicy");
        return policy instanceof Map && Boolean.TRUE.equals(((Map<?, ?>) policy).get("legacyTestdata"));
    }

    static Map<String, Object> resolveEnvironment(Map<?, ?> raw, boolean profileSupported, boolean sshSupported,
                                                   boolean httpSupported, String requested, boolean sutMetricsSupported) {
        Object configured = raw.get("environments");
        if (configured == null) {
            String canonical = raw.get("environment") instanceof String ? (String)raw.get("environment") : "SIT";
            if (requested != null && !canonical.equalsIgnoreCase(requested))
                throw new IllegalArgumentException("Selected environment is not declared in the Global configuration");
            Map<String, Object> copy = new LinkedHashMap<String, Object>();
            for (Map.Entry<?, ?> entry : raw.entrySet()) copy.put(String.valueOf(entry.getKey()), entry.getValue());
            return copy;
        }
        if (!profileSupported) throw new IllegalArgumentException("environments profiles require att-config/v2.6 or later");
        if (!(configured instanceof Map) || ((Map<?, ?>) configured).isEmpty()) throw new IllegalArgumentException("config.environments must be a non-empty map");

        Map<?, ?> profiles = (Map<?, ?>) configured;
        Map<String, String> names = new LinkedHashMap<String, String>();
        for (Map.Entry<?, ?> entry : profiles.entrySet()) {
            if (SchemaSupport.isDisabledKey(entry.getKey())) continue;
            if (!(entry.getKey() instanceof String)) throw new IllegalArgumentException("config.environments keys must be strings");
            String name = ((String) entry.getKey()).trim();
            if (!name.matches("[A-Za-z][A-Za-z0-9_-]*")) throw new IllegalArgumentException("Environment name must match [A-Za-z][A-Za-z0-9_-]*: " + name);
            String canonical = name.toLowerCase(Locale.ROOT);
            if (names.containsKey(canonical)) throw new IllegalArgumentException("Duplicate environment name ignoring case: " + name);
            names.put(canonical, name);
            if (!(entry.getValue() instanceof Map)) throw new IllegalArgumentException("Environment profile must be a map: " + name);
            Map<?, ?> profile = (Map<?, ?>) entry.getValue();
            if (sutMetricsSupported) SchemaSupport.rejectUnknown(profile, "config.environments." + name,
                    "dbhelpers", "mqhelpers", "sshhelpers", "httphelpers", "testdata", "sutMetrics");
            else if (httpSupported) SchemaSupport.rejectUnknown(profile, "config.environments." + name, "dbhelpers", "mqhelpers", "sshhelpers", "httphelpers", "testdata");
            else if (sshSupported) SchemaSupport.rejectUnknown(profile, "config.environments." + name, "dbhelpers", "mqhelpers", "sshhelpers");
            else SchemaSupport.rejectUnknown(profile, "config.environments." + name, "dbhelpers", "mqhelpers");
            if (profile.containsKey("dbhelpers")) validateProfileList(profile.get("dbhelpers"), "config.environments." + name + ".dbhelpers");
            if (profile.containsKey("mqhelpers")) validateProfileList(profile.get("mqhelpers"), "config.environments." + name + ".mqhelpers");
            if (profile.containsKey("sshhelpers")) validateProfileList(profile.get("sshhelpers"), "config.environments." + name + ".sshhelpers");
            if (profile.containsKey("httphelpers")) validateProfileList(profile.get("httphelpers"), "config.environments." + name + ".httphelpers");
            if (profile.containsKey("testdata")) validateProfileList(profile.get("testdata"), "config.environments." + name + ".testdata");
            if (profile.containsKey("sutMetrics")) validateSutMetricsPathList(profile.get("sutMetrics"), "config.environments." + name + ".sutMetrics");
        }

        if (names.isEmpty()) {
            if (requested != null) {
                if (sutMetricsSupported && raw.get("environment") instanceof String
                        && ((String) raw.get("environment")).equalsIgnoreCase(requested))
                    return baseEnvironment(raw, requested);
                throw new IllegalArgumentException("--env requires a profile config with an active environments map");
            }
            Map<String, Object> copy = new LinkedHashMap<String, Object>();
            for (Map.Entry<?, ?> entry : raw.entrySet()) copy.put(String.valueOf(entry.getKey()), entry.getValue());
            return copy;
        }

        String requestedName = requested;
        if (requestedName == null) {
            Object declared = raw.get("environment");
            if (!(declared instanceof String) || ((String) declared).trim().isEmpty()) {
                throw new IllegalArgumentException("Profile config requires --env or a root environment default");
            }
            requestedName = (String) declared;
        }
        String canonical = names.get(requestedName.trim().toLowerCase(Locale.ROOT));
        if (canonical == null) {
            if (sutMetricsSupported && raw.get("environment") instanceof String
                    && ((String) raw.get("environment")).equalsIgnoreCase(requestedName))
                return baseEnvironment(raw, requestedName);
            throw new IllegalArgumentException("Unknown environment '" + requestedName + "'; available environments: " + names.values());
        }
        Map<?, ?> profile = (Map<?, ?>) profiles.get(canonical);
        Map<String, Object> effective = new LinkedHashMap<String, Object>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (!("environments".equals(entry.getKey()))) effective.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        if (profile.containsKey("dbhelpers")) effective.put("dbhelpers", profile.get("dbhelpers"));
        if (profile.containsKey("mqhelpers")) effective.put("mqhelpers", profile.get("mqhelpers"));
        if (profile.containsKey("sshhelpers")) effective.put("sshhelpers", profile.get("sshhelpers"));
        if (profile.containsKey("httphelpers")) effective.put("httphelpers", profile.get("httphelpers"));
        if (profile.containsKey("testdata")) effective.put("testdata", profile.get("testdata"));
        if (profile.containsKey("sutMetrics")) effective.put("sutMetrics", profile.get("sutMetrics"));
        effective.put("environment", canonical);
        return effective;
    }

    private static Map<String, Object> baseEnvironment(Map<?, ?> raw, String environment) {
        Map<String, Object> effective = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet())
            if (!"environments".equals(entry.getKey())) effective.put(String.valueOf(entry.getKey()), entry.getValue());
        effective.put("environment", environment);
        return effective;
    }

    private static void validateSutMetricsPathList(Object value, String owner) {
        if (!(value instanceof Map)) throw new IllegalArgumentException(owner + " must be a mapping");
        Map<?, ?> sutMetrics = (Map<?, ?>) value;
        SchemaSupport.rejectUnknown(sutMetrics, owner, "dataSources");
        Object dataSources = sutMetrics.get("dataSources");
        if (!(dataSources instanceof List)) throw new IllegalArgumentException(owner + ".dataSources must be a list of descriptor paths");
        List<?> paths = (List<?>) dataSources;
        if (paths.size() > MAX_SUT_METRICS_DATA_SOURCES)
            throw new IllegalArgumentException(owner + ".dataSources exceeds the descriptor limit");
        Set<String> unique = new LinkedHashSet<>();
        for (Object path : paths) {
            if (!(path instanceof String)) throw new IllegalArgumentException(owner + ".dataSources paths must be strings");
            String text = (String) path;
            Path relative = att.core.IdentifierValidator.relativePath(text, owner + ".dataSources path");
            if (!text.matches("config/sut-metrics/.+\\.ya?ml")
                    || !relative.startsWith(Paths.get("config", "sut-metrics")) || relative.getNameCount() < 3)
                throw new IllegalArgumentException(owner + ".dataSources paths must remain inside config/sut-metrics/");
            if (!unique.add(text)) throw new IllegalArgumentException(owner + ".dataSources contains a duplicate path");
        }
    }

    private static void validateProfileList(Object value, String owner) {
        if (value == null) throw new IllegalArgumentException(owner + " must be a list of package-relative YAML paths");
        if (!(value instanceof Iterable)) throw new IllegalArgumentException(owner + " must be a list of package-relative YAML paths");
        for (Object item : (Iterable<?>) value) {
            if (!(item instanceof String) || ((String) item).trim().isEmpty()) throw new IllegalArgumentException(owner + " paths must be non-blank strings");
        }
    }

    private static List<Path> descriptorPaths(Object value, Path projectRoot, String owner) {
        if (value == null) return Collections.emptyList();
        validateProfileList(value, owner);
        List<Path> paths = new ArrayList<Path>();
        Set<Path> unique = new LinkedHashSet<Path>();
        for (Object item : (Iterable<?>) value) {
            String name = ((String) item).trim();
            Path relative = Paths.get(name);
            if (relative.isAbsolute() || !name.matches("[^\\\\]+\\.ya?ml"))
                throw new IllegalArgumentException(owner + " paths must be package-relative YAML files");
            Path resolved = projectRoot.resolve(relative).normalize();
            if (!resolved.startsWith(projectRoot) || !unique.add(resolved))
                throw new IllegalArgumentException(owner + " paths must remain inside the package and be unique");
            paths.add(resolved);
        }
        return Collections.unmodifiableList(paths);
    }

    private static Path projectRoot(Path config) {
        Path absolute = config.toAbsolutePath().normalize();
        Path parent = absolute.getParent();
        if (parent != null && parent.getFileName() != null && "config".equals(parent.getFileName().toString()) && parent.getParent() != null) return parent.getParent();
        return parent == null ? Paths.get("").toAbsolutePath().normalize() : parent;
    }

    private static Path schema(Path projectRoot, String name) {
        return att.validation.SchemaFiles.resolve(projectRoot, name);
    }

    private static String xmlNamespaceMode(Map<?, ?> map) {
        Object xml = map.get("xml");
        return xml instanceof Map ? text(((Map<?, ?>) xml).get("namespaceMode"), "ignore") : "ignore";
    }

    private static boolean caseLogYamlAnchors(Map<?, ?> map) {
        Object caseLog = map.get("caseLog");
        return caseLog instanceof Map && booleanValue(((Map<?, ?>) caseLog).get("yamlAnchors"), false, "caseLog.yamlAnchors");
    }

    private static void validateGlobalMappings(Map<?, ?> map) {
        if (map.get("templates") != null) SchemaSupport.rejectUnknown(SchemaSupport.map(map.get("templates"), "config.templates"), "config.templates", "root");
        if (map.get("testcase") != null) SchemaSupport.rejectUnknown(SchemaSupport.map(map.get("testcase"), "config.testcase"), "config.testcase", "root");
        if (map.get("caseLog") != null) SchemaSupport.rejectUnknown(SchemaSupport.map(map.get("caseLog"), "config.caseLog"), "config.caseLog", "yamlAnchors");
        if (map.get("execution") != null) {
            Map<?, ?> execution = SchemaSupport.map(map.get("execution"), "config.execution");
            SchemaSupport.rejectUnknown(execution, "config.execution", "runIdFormat", "debugIdFormat", "processOutput");
            if (execution.get("processOutput") != null) SchemaSupport.rejectUnknown(SchemaSupport.map(execution.get("processOutput"), "config.execution.processOutput"), "config.execution.processOutput", "memoryLimitBytes", "artifactLimitBytes");
        }
        if (map.get("ssh") != null) validateSshMap(SchemaSupport.map(map.get("ssh"), "config.ssh"), "config.ssh");
        if (map.get("run") != null) {
            Map<?, ?> run = SchemaSupport.map(map.get("run"), "config.run");
            SchemaSupport.rejectUnknown(run, "config.run", "id");
            if (run.get("id") != null) {
                Map<?, ?> id = SchemaSupport.map(run.get("id"), "config.run.id"); SchemaSupport.rejectUnknown(id, "config.run.id", "default", "timestampFormat");
                if (id.get("default") != null && !"timestamp".equals(SchemaSupport.string(id.get("default"), "run.id.default", true))) throw new IllegalArgumentException("run.id.default must be timestamp");
                if (id.get("timestampFormat") != null) try { java.time.format.DateTimeFormatter.ofPattern(SchemaSupport.string(id.get("timestampFormat"), "run.id.timestampFormat", true)); } catch (IllegalArgumentException e) { throw new IllegalArgumentException("Invalid run.id.timestampFormat: " + e.getMessage()); }
            }
        }
        if (map.get("report") != null) {
            Map<?, ?> report = SchemaSupport.map(map.get("report"), "config.report");
            SchemaSupport.rejectUnknown(report, "config.report", "mode", "fileNamePattern", "columns", "junit", "html");
            if (report.get("junit") != null) SchemaSupport.rejectUnknown(SchemaSupport.map(report.get("junit"), "config.report.junit"), "config.report.junit", "caseLogEmbedThresholdBytes");
            if (report.get("html") != null) SchemaSupport.rejectUnknown(SchemaSupport.map(report.get("html"), "config.report.html"), "config.report.html", "caseLogInlineLimitBytes");
        }
        if (map.get("xml") != null) { Map<?, ?> xml = SchemaSupport.map(map.get("xml"), "config.xml"); SchemaSupport.rejectUnknown(xml, "config.xml", "namespaceMode"); if (xml.get("namespaceMode") != null) { String mode = SchemaSupport.string(xml.get("namespaceMode"), "xml.namespaceMode", true); if (!("ignore".equals(mode) || "preserve".equals(mode))) throw new IllegalArgumentException("xml.namespaceMode must be ignore or preserve"); } }
    }

    private static Path templatesRoot(Map<?, ?> map) {
        Object value = map.get("templates");
        return value instanceof Map ? relativePath(((Map<?, ?>) value).get("root"), "templates", "templates.root") : Paths.get("templates");
    }
    private static Path testcasesRoot(Map<?, ?> map) {
        Object value = map.get("testcase");
        return value instanceof Map ? relativePath(((Map<?, ?>) value).get("root"), "testcase", "testcase.root") : Paths.get("testcase");
    }

    private static void rejectLegacyGlobalTools(Map<?, ?> raw) {
        if (raw.containsKey("tools") || raw.containsKey("toolGroups"))
            throw new IllegalArgumentException("Legacy global tools/toolGroups are unsupported in ATT 4.2.10. "
                    + "Migrate Tools into the selected Package: standalone tools/*.yaml (att-tool/v1) or grouped tools/<folder>/tool-group.yaml (att-tool-group/v3.0) plus member att-tool/v1 files; "
                    + "remove tools and toolGroups from config/config.yaml. No global Tool fallback is provided.");
        Object profiles = raw.get("environments");
        if (profiles instanceof Map) for (Map.Entry<?, ?> entry : ((Map<?, ?>) profiles).entrySet()) {
            // x-* Environment keys are disabled metadata, not deployable profiles.
            // Match resolveEnvironment() and the Package Tool migration preflight.
            if (SchemaSupport.isDisabledKey(entry.getKey())) continue;
            Object value = entry.getValue();
            if (value instanceof Map && (((Map<?, ?>) value).containsKey("tools")
                    || ((Map<?, ?>) value).containsKey("toolGroups")))
                throw new IllegalArgumentException("Legacy Environment tools/toolGroups are unsupported; "
                        + "migrate Tool definitions into Package standalone tools/*.yaml or Group folder tool-group.yaml plus individual Tool YAML.");
        }
    }

    static void addTools(Object configured, Map<String, ToolConfig> result, String groupId,
                                 List<String> script, SshConfig ssh, String sshHelper, String sshStrategy, String owner, Path sourceFile,
                                 boolean allowCall, boolean allowLegacyDelimit, boolean currentResultContract, boolean typedResultContract) {
        if (!(configured instanceof Map)) return;
        for (Map.Entry<?, ?> entry : ((Map<?, ?>) configured).entrySet()) {
            if (SchemaSupport.isDisabledKey(entry.getKey())) continue;
            String localKey = String.valueOf(entry.getKey());
            String sourceField = "tools." + localKey;
            try {
            if (!(entry.getKey() instanceof String)) throw new IllegalArgumentException("Tool keys must be strings");
            if (!(entry.getValue() instanceof Map)) throw new IllegalArgumentException("Tool must be a map: " + entry.getKey());
            if (!localKey.matches("[A-Za-z_][A-Za-z0-9_-]*")) throw new IllegalArgumentException("Tool key must match [A-Za-z_][A-Za-z0-9_-]*: " + localKey);
            String key = groupId.isEmpty() ? localKey : groupId + "." + localKey;
            att.template.DefaultBuiltInProvider builtIns = new att.template.DefaultBuiltInProvider();
            if (builtIns.names().contains(key.toLowerCase(java.util.Locale.ROOT))
                    || reservedBuiltInPackage(builtIns, groupId.isEmpty() ? localKey : groupId)) {
                throw new IllegalArgumentException("Tool name is reserved for built-in function: " + key);
            }
            Map<?, ?> tool = (Map<?, ?>) entry.getValue();
            att.testdata.TestdataSyntax.rejectDirectReferences(tool, "Tool definition " + key);
            SchemaSupport.rejectUnknown(tool, owner + "." + localKey, typedResultContract
                    ? new String[]{"name", "description", "command", "call", "cache", "stdoutFormat", "arguments", "timeoutMs"}
                    : currentResultContract
                    ? new String[]{"name", "description", "command", "call", "cache", "result", "arguments", "timeoutMs"}
                    : new String[]{"name", "description", "command", "call", "cache", "output", "arguments", "timeoutMs"});
            boolean hasCommand = tool.get("command") != null;
            boolean hasCall = tool.get("call") != null;
            if (hasCommand == hasCall) throw new IllegalArgumentException("Tool requires exactly one of command or call: " + key);
            if (hasCall && !allowCall) throw new IllegalArgumentException("Tool call requires att-config/v2.6 or att-tool-group/v2.6: " + key);
            String cache = "";
            if (tool.get("cache") != null) {
                sourceField = "tools." + localKey + ".cache";
                if (!hasCall) throw new IllegalArgumentException("Tool cache is supported only on call-backed Tools: " + key);
                Map<?, ?> cacheMap = SchemaSupport.map(tool.get("cache"), owner + "." + localKey + ".cache");
                SchemaSupport.rejectUnknown(cacheMap, owner + "." + localKey + ".cache", "scope");
                cache = required(cacheMap, "scope", owner + "." + localKey + ".cache");
                if (!("case".equals(cache) || "db".equals(cache))) {
                    throw new IllegalArgumentException("Tool cache.scope must be case or db: " + key);
                }
            }
            sourceField = "tools." + localKey + (typedResultContract ? ".stdoutFormat" : currentResultContract ? ".result" : ".output");
            String resultFormat;
            if (typedResultContract) {
                resultFormat = hasCommand ? SchemaSupport.string(tool.get("stdoutFormat"), owner + "." + localKey + ".stdoutFormat", true) : "";
                if (hasCall && tool.containsKey("stdoutFormat")) throw new IllegalArgumentException("stdoutFormat is command-only: " + key);
                if (hasCommand && !java.util.Arrays.asList("text", "json", "yaml", "xml").contains(resultFormat))
                    throw new IllegalArgumentException("stdoutFormat must be text, json, yaml, or xml: " + key);
            } else if (currentResultContract) {
                resultFormat = "";
                if (tool.get("result") != null) {
                    Map<?, ?> resultConfig = SchemaSupport.map(tool.get("result"), owner + "." + localKey + ".result");
                    SchemaSupport.rejectUnknown(resultConfig, owner + "." + localKey + ".result", "format");
                    resultFormat = SchemaSupport.string(resultConfig.get("format"), owner + "." + localKey + ".result.format", true).toLowerCase(java.util.Locale.ROOT);
                }
                if (hasCommand && resultFormat.isEmpty()) throw new IllegalArgumentException("Command-backed Tool '" + key + "' must declare result.format; supported formats: text, json, yaml, xml");
                if (!resultFormat.isEmpty() && !("text".equals(resultFormat) || "json".equals(resultFormat) || "yaml".equals(resultFormat) || "xml".equals(resultFormat))) {
                    throw new IllegalArgumentException("Tool result.format must be text, json, yaml, or xml: " + key);
                }
            } else {
                String output = tool.get("output") == null ? "" : SchemaSupport.string(tool.get("output"), owner + "." + localKey + ".output", true);
                resultFormat = "txt".equalsIgnoreCase(output) ? "text" : output.toLowerCase(java.util.Locale.ROOT);
                if (hasCommand && resultFormat.isEmpty()) resultFormat = "text";
                if (hasCall && !resultFormat.isEmpty()) throw new IllegalArgumentException("call-backed Tool does not support legacy process-only output: " + key);
                if (hasCommand && !("text".equals(resultFormat) || "yaml".equals(resultFormat) || "json".equals(resultFormat) || "xml".equals(resultFormat))) {
                    throw new IllegalArgumentException("Tool output must be txt, text, yaml, json, or xml: " + key);
                }
            }
            sourceField = "tools." + localKey + ".timeoutMs";
            Long timeoutMs = tool.get("timeoutMs") == null ? null : Long.valueOf(boundedInteger(tool.get("timeoutMs"), 10000, 1, 3600000, owner + "." + localKey + ".timeoutMs"));
            sourceField = "tools." + localKey + (currentResultContract ? ".result.format" : ".output");
            sourceField = "tools." + localKey + ".arguments";
            Map<String, ToolArgumentConfig> arguments = arguments(key, tool.get("arguments"), allowLegacyDelimit || typedResultContract);
            sourceField = "tools." + localKey + (hasCommand ? ".command" : ".call");
            List<String> command = hasCommand ? command(tool.get("command"), "tool " + key + ".command") : Collections.<String>emptyList();
            String call = hasCall ? SchemaSupport.string(tool.get("call"), "tool " + key + ".call", true) : "";
            if (hasCommand) validateCommandArguments(key, command, arguments, script.isEmpty());
            else {
                if (!sshHelper.isEmpty()) throw new IllegalArgumentException("call-backed Tool cannot use SSH helper: " + key);
                validateCallDefinition(key, call, cache, arguments, script, ssh);
            }
            sourceField = "tools." + localKey + ".name";
            String name = required(tool, "name", "tool " + key);
            sourceField = "tools." + localKey + ".description";
            String description = required(tool, "description", "tool " + key);
            ToolConfig configuredTool = new ToolConfig(key, localKey, groupId, name, description,
                    command, call, cache, hasCommand ? script : Collections.<String>emptyList(), resultFormat, arguments,
                    hasCommand ? ssh : null, sourceFile, timeoutMs,
                    hasCommand ? sshHelper : "", hasCommand ? sshStrategy : "");
            ToolConfig previous = result.put(key, configuredTool);
            sourceField = "tools." + localKey;
            if (previous != null) throw new IllegalArgumentException("Duplicate qualified tool name: " + key);
            } catch (Exception error) {
                throw YamlSupport.locate(att.validation.DiagnosticException.wrap(att.validation.DiagnosticCodes.TOOL_INVALID,
                        "Invalid tool configuration for '" + localKey + "'", error, sourceFile.toString(), sourceField,
                        "Correct the indicated Tool field. For call strings, check argument separators and matching quotes."), sourceFile, sourceField);
            }
        }
    }

    private static boolean reservedBuiltInPackage(att.template.DefaultBuiltInProvider builtIns, String candidate) {
        String normalized = candidate.toLowerCase(java.util.Locale.ROOT);
        if (builtIns.names().contains(normalized)) return true;
        String prefix = normalized + ".";
        for (String name : builtIns.names()) if (name.startsWith(prefix)) return true;
        return false;
    }

    private static void validateCallDefinition(String tool, String expression, String cache,
                                               Map<String, ToolArgumentConfig> arguments,
                                               List<String> script, SshConfig ssh) {
        if (!script.isEmpty() || ssh != null) {
            throw new IllegalArgumentException("call-backed Tool cannot use process-only script or ssh: " + tool);
        }
        String value = expression == null ? "" : expression.trim();
        att.template.UnifiedTemplateEngine engine = new att.template.UnifiedTemplateEngine(null);
        java.util.List<att.template.ToolCallParser.ParsedCall> calls = engine.parseCalls(value);
        if (calls.isEmpty() || !(value.startsWith("#{") && value.endsWith("}")) || calls.size() < 1) {
            throw new IllegalArgumentException("Tool call must be one exact #{...} expression: " + tool);
        }
        att.template.ToolCallParser.ParsedCall primary = new att.template.ToolCallParser().parse(value);
        String name = primary.name();
        boolean database = name.matches("db\\.[A-Za-z_][A-Za-z0-9_-]*\\.(query|scalar|update)");
        boolean mq = name.matches("mq\\.[A-Za-z_][A-Za-z0-9_-]*\\.(send|receive|request)");
        boolean http = name.matches("http\\.[A-Za-z_][A-Za-z0-9_-]*\\.(request|get|post|put|patch|delete|head|options)");
        boolean builtIn = engine.isBuiltIn(name);
        if (!(database || mq || http || builtIn)) {
            throw new IllegalArgumentException("call-backed Tool must target a framework-native DB, MQ, HTTP, or built-in call: " + tool);
        }
        if (builtIn) engine.validateBuiltInCall(primary);
        else if (database) validateDbCallShape(tool, primary);
        else if (mq && !primary.name().matches("mq\\.[A-Za-z_][A-Za-z0-9_-]*\\.(send|receive|request)")) throw new IllegalArgumentException("Invalid MQ call target: " + name);
        else if (http && !primary.name().matches("http\\.[A-Za-z_][A-Za-z0-9_-]*\\.(request|get|post|put|patch|delete|head|options)")) throw new IllegalArgumentException("Invalid HTTP call target: " + name);
        if (!cache.isEmpty() && (mq || http)) {
            throw new IllegalArgumentException("MQ/HTTP call-backed Tools cannot be cached because they perform external I/O: " + tool);
        }
        if (!cache.isEmpty() && name.endsWith(".update")) {
            throw new IllegalArgumentException("DB update call-backed Tool cannot be cached: " + tool);
        }
        if ("db".equals(cache) && !database) {
            throw new IllegalArgumentException("cache.scope db requires a DB query/scalar call-backed Tool: " + tool);
        }
        for (int index = 1; index < calls.size(); index++) {
            att.template.ToolCallParser.ParsedCall call = calls.get(index);
            if (!engine.isBuiltIn(call.name())) {
                throw new IllegalArgumentException("Nested call-backed Tool expressions may use built-ins only: " + tool + " -> " + call.name());
            }
        }
        java.util.regex.Pattern placeholder = java.util.regex.Pattern.compile("\\$\\{([^}]+)}");
        for (att.template.ToolCallParser.ParsedCall parsedCall : calls) for (att.template.ToolCallParser.Argument callArgument : parsedCall.arguments()) {
            rejectBareCallReference(callArgument.expression(), engine, arguments.keySet(), "Tool definition");
            java.util.List<String> fragments = new java.util.ArrayList<String>();
            fragments.add(callArgument.expression());
            if (callArgument.expression().trim().startsWith("[") && callArgument.expression().trim().endsWith("]")) {
                fragments.addAll(new att.template.ToolCallParser().listItems(callArgument.expression().trim()));
            }
            for (String fragment : fragments) {
                engine.validateValueSyntax(fragment);
                java.util.regex.Matcher matcher = placeholder.matcher(fragment);
                while (matcher.find()) validateCallInputReference(tool, matcher.group(1), arguments);
            }
        }
        for (ToolArgumentConfig argument : arguments.values()) {
            if (argument.multiValue() || argument.namedArgv() || !"once".equals(argument.argNameMode())) {
                throw new IllegalArgumentException("call-backed Tool arguments do not support process-only delimit/argName/argNameMode: " + tool + "." + argument.key());
            }
        }
    }

    private static void validateDbCallShape(String tool, att.template.ToolCallParser.ParsedCall call) {
        java.util.Set<String> supplied = new java.util.LinkedHashSet<String>();
        for (att.template.ToolCallParser.Argument argument : call.arguments()) {
            if (argument.positional()) throw new IllegalArgumentException(call.name() + " requires named arguments: " + tool);
            if (!("sql".equals(argument.key()) || "params".equals(argument.key()) || "parameters".equals(argument.key()))) {
                throw new IllegalArgumentException("Unknown DB call argument in Tool " + tool + ": " + argument.key());
            }
            if (!supplied.add(argument.key())) throw new IllegalArgumentException("Duplicate DB call argument in Tool " + tool + ": " + argument.key());
            if ("params".equals(argument.key())) {
                String value = argument.expression().trim();
                boolean list = value.startsWith("[") && value.endsWith("]");
                boolean input = value.startsWith("${input.") || value.startsWith("${TOOL.input.");
                if (!(list || input)) throw new IllegalArgumentException(call.name() + ".params must be an inline list or typed input List: " + tool);
            }
            if ("parameters".equals(argument.key())) {
                String value = argument.expression().trim();
                boolean map = value.startsWith("{") && value.endsWith("}");
                boolean input = value.startsWith("${input.") || value.startsWith("${TOOL.input.");
                if (!(map || input)) throw new IllegalArgumentException(call.name() + ".parameters must be an inline map or typed input Map: " + tool);
            }
        }
        if (!supplied.contains("sql")) {
            throw new IllegalArgumentException(call.name() + " requires sql: " + tool);
        }
        if (supplied.contains("params") && supplied.contains("parameters")) {
            throw new IllegalArgumentException(call.name() + " accepts either params or parameters, not both: " + tool);
        }
    }

    private static void validateCallInputReference(String tool, String path,
                                                   Map<String, ToolArgumentConfig> arguments) {
        boolean explicitInput = path.startsWith("TOOL.input.") || path.startsWith("input.");
        String value = path.startsWith("TOOL.input.") ? path.substring(11)
                : path.startsWith("input.") ? path.substring(6) : path;
        if (value.isEmpty() || (!explicitInput && !value.matches("[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)*"))) {
            throw new IllegalArgumentException("Tool definition call placeholders must reference a declared Tool argument: " + tool + "." + path);
        }
        String root = value.split("\\.", 2)[0];
        if (!arguments.containsKey(root)) {
            throw new IllegalArgumentException("Tool definition call references undeclared argument: " + tool + "." + path);
        }
    }

    private static void rejectBareCallReference(String value, att.template.UnifiedTemplateEngine engine,
                                                java.util.Set<String> scopedNames, String location) {
        String expression = value == null ? "" : value.trim();
        if (expression.startsWith("[") && expression.endsWith("]")) {
            for (String item : new att.template.ToolCallParser().listItems(expression)) {
                rejectBareCallReference(item, engine, scopedNames, location);
            }
            return;
        }
        if (scopedNames.contains(expression) || expression.startsWith("input.")
                || expression.startsWith("TOOL.input.") || engine.isExplicitContextPath(expression)) {
            throw new IllegalArgumentException(location + " Context references must use ${...}: ${" + expression + "}");
        }
    }

    private static void validateCommandArguments(String tool, List<String> tokens, Map<String, ToolArgumentConfig> arguments, boolean commandOwnsExecutable) {
            if (tokens.isEmpty()) throw new IllegalArgumentException("Tool command is blank: " + tool);
            if (tokens.get(0).trim().isEmpty()) throw new IllegalArgumentException("Tool command first argv item must be non-blank: " + tool);
            if (commandOwnsExecutable && (tokens.get(0).contains("${") || tokens.get(0).contains("#{"))) throw new IllegalArgumentException("Tool executable must be static and non-blank: " + tool);
            att.template.UnifiedTemplateEngine expressionEngine = new att.template.UnifiedTemplateEngine(null);
            for (String token : tokens) {
                expressionEngine.validateValueSyntax(token);
                for (att.template.ToolCallParser.ParsedCall call : expressionEngine.parseCalls(token)) expressionEngine.validateBuiltInCall(call);
                for (att.template.ToolCallParser.ParsedCall call : expressionEngine.parseCalls(token)) {
                    for (att.template.ToolCallParser.Argument callArgument : call.arguments()) {
                        rejectBareCallReference(callArgument.expression(), expressionEngine,
                                arguments.keySet(), "Tool command");
                    }
                }
                java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("\\$\\{([^}]+)}").matcher(token);
                while (matcher.find()) {
                    String expression = matcher.group(1);
                    String argument = expression.startsWith("TOOL.input.") ? expression.substring(11) : expression.startsWith("input.") ? expression.substring(6) : expression;
                    boolean argumentForm = expression.startsWith("TOOL.input.") || expression.startsWith("input.") || expression.matches("[A-Za-z_][A-Za-z0-9_]*");
                    if (!argumentForm || !arguments.containsKey(argument)) throw new IllegalArgumentException("Tool command placeholders must reference a declared argument: " + tool + "." + expression);
                }
            }
            for (ToolArgumentConfig argument : arguments.values()) {
                String direct = "${" + argument.key() + "}";
                String input = "${input." + argument.key() + "}";
                String legacy = "${TOOL.input." + argument.key() + "}";
                int references = 0;
                int exactReferences = 0;
                for (String token : tokens) {
                    java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("\\$\\{([^}]+)}").matcher(token);
                    while (matcher.find()) {
                        String expression = matcher.group(1);
                        String key = expression.startsWith("TOOL.input.") ? expression.substring(11) : expression.startsWith("input.") ? expression.substring(6) : expression;
                        if (argument.key().equals(key)) references++;
                    }
                    boolean exact = token.equals(direct) || token.equals(input) || token.equals(legacy);
                    if (exact) exactReferences++;
                    if (argument.multiValue() && (token.contains(direct) || token.contains(input) || token.contains(legacy)) && !exact) {
                        throw new IllegalArgumentException("Delimited argument placeholder must occupy one complete argv token: " + tool + "." + argument.key());
                    }
                }
                if (argument.namedArgv() && (references != 1 || exactReferences != 1)) {
                    throw new IllegalArgumentException("argName argument placeholder must occupy exactly one complete argv token: " + tool + "." + argument.key());
                }
            }
    }

    private static void addToolGroups(Object configured, Path projectRoot, Map<String, ToolConfig> tools,
                                      Map<String, SshHelperConfig> sshHelpers, boolean discovery) throws IOException {
        if (configured == null) return;
        if (!(configured instanceof Iterable)) throw new IllegalArgumentException("toolGroups must be a list");
        Set<Path> paths = new LinkedHashSet<Path>();
        Set<String> ids = new LinkedHashSet<String>();
        PackageResourceResolver resources = new PackageResourceResolver(projectRoot);
        Path root = resources.packageRoot();
        for (Object value : (Iterable<?>) configured) {
            if (value == null) throw new IllegalArgumentException("toolGroups paths must be non-blank strings");
            Path relative = relativePath(value, null, "toolGroups path");
            Path logical = root.resolve(relative).normalize();
            if (!logical.startsWith(root.resolve("config")))
                throw new IllegalArgumentException("tool group files must remain inside shared config/");
            if (Files.isSymbolicLink(logical)) throw new IllegalArgumentException("Unsafe tool group file: " + value);
            Path file = resources.resolvePackageRelative(relative.toString().replace('\\', '/'), PackageResourceResolver.Kind.FILE).canonicalPath();
            if (!Files.isRegularFile(file)) throw new IllegalArgumentException("Missing/unsafe tool group file: " + value);
            if (!paths.add(file)) throw new IllegalArgumentException("Duplicate tool group path: " + value);
            loadToolGroup(file, projectRoot, tools, ids, sshHelpers, discovery);
        }
    }

    private static void loadToolGroup(Path file, Path projectRoot, Map<String, ToolConfig> tools, Set<String> ids,
                                      Map<String, SshHelperConfig> sshHelpers, boolean discovery) {
        try {
            Map<?, ?> group = yaml(file, "Tool group");
            att.testdata.TestdataSyntax.rejectDirectReferences(group, "Tool group " + file.getFileName());
            String version = String.valueOf(group.get("schemaVersion"));
            boolean v29 = Version.LEGACY_TOOL_GROUP_V29_SCHEMA.equals(version);
            boolean v28 = v29;
            boolean v27 = false;
            boolean v26 = false;
            if (!v29) throw new IllegalArgumentException("Unsupported tool group schemaVersion '" + version
                    + "'; ATT 4.1.0 supports only " + Version.LEGACY_TOOL_GROUP_V29_SCHEMA
                    + ". Migrate command Tool parsing to stdoutFormat and see docs/reference/appendices/migrations.md.");
            Path schema = schema(projectRoot, "att-tool-group-v2.9.schema.json");
            att.validation.SchemaMigrationGuidance.verify(schema, schema, group, version, Version.TOOL_GROUP_SCHEMA);
            SchemaSupport.rejectUnknown(group, "tool group", "schemaVersion", "id", "name", "description", "script", "ssh", "tools");
            String id = required(group, "id", "tool group");
            if (!id.matches("[A-Za-z_][A-Za-z0-9_-]*")) throw new IllegalArgumentException("Tool group id must match [A-Za-z_][A-Za-z0-9_-]*: " + id);
            if (!ids.add(id)) throw new IllegalArgumentException("Duplicate tool group id: " + id);
            required(group, "name", "tool group " + id);
            required(group, "description", "tool group " + id);
            List<String> script = group.get("script") == null ? Collections.<String>emptyList() : command(group.get("script"), "tool group " + id + ".script");
            if (!script.isEmpty()) {
                if (script.get(0).trim().isEmpty() || script.get(0).contains("${") || script.get(0).contains("#{")) throw new IllegalArgumentException("Tool group script executable must be static and non-blank: " + id);
                for (String token : script) if (token.contains("${") || token.contains("#{")) throw new IllegalArgumentException("Tool group script cannot contain expressions: " + id);
            }
            String sshHelper = "";
            String sshStrategy = "";
            SshConfig ssh = null;
            if (group.get("ssh") instanceof Map && ((Map<?, ?>) group.get("ssh")).containsKey("helper")) {
                if (!(v28 || v27)) throw new IllegalArgumentException("SSH helper binding requires att-tool-group/v2.7 or newer");
                Map<?, ?> binding = SchemaSupport.map(group.get("ssh"), "tool group " + id + ".ssh");
                SchemaSupport.rejectUnknown(binding, "tool group " + id + ".ssh", "helper", "selection");
                sshHelper = required(binding, "helper", "tool group " + id + ".ssh");
                if (binding.get("selection") != null) {
                    Map<?, ?> selection = SchemaSupport.map(binding.get("selection"), "tool group " + id + ".ssh.selection");
                    SchemaSupport.rejectUnknown(selection, "tool group " + id + ".ssh.selection", "strategy");
                    sshStrategy = required(selection, "strategy", "tool group " + id + ".ssh.selection");
                    if (!sshStrategy.matches("random|roundRobin|all")) throw new IllegalArgumentException("Invalid SSH strategy: " + sshStrategy);
                }
                boolean found = false;
                for (String helperId : sshHelpers.keySet()) if (helperId.equalsIgnoreCase(sshHelper)) { sshHelper = helperId; found = true; break; }
                // Keep the authored binding for readiness diagnostics; strict loads still reject it.
                if (!found && !discovery) throw new IllegalArgumentException("Unknown SSH helper '" + sshHelper + "' in tool group " + id);
            } else ssh = ssh(group.get("ssh"), "tool group " + id + ".ssh");
            if (!(group.get("tools") instanceof Map) || ((Map<?, ?>) group.get("tools")).isEmpty()) throw new IllegalArgumentException("Tool group tools must be a non-empty map: " + id);
            int toolCountBefore = tools.size();
            addTools(group.get("tools"), tools, id, script, ssh, sshHelper, sshStrategy,
                    "tool group " + id + ".tools", file, v28 || v27 || v26, !(v28 || v27 || v26), v28, v29);
            if (tools.size() == toolCountBefore) throw new IllegalArgumentException("Tool group must contain at least one active Tool: " + id);
        } catch (att.validation.DiagnosticException e) {
            throw YamlSupport.locate(e, file, e.field());
        } catch (Exception e) {
            att.validation.JsonSchemaVerifier.SchemaValidationException schema = att.validation.JsonSchemaVerifier.SchemaValidationException.find(e);
            att.validation.DiagnosticException diagnostic = new att.validation.DiagnosticException(att.validation.DiagnosticCodes.TOOL_INVALID,
                    "Invalid tool group configuration", e.getMessage(), file.toString(),
                    schema == null ? "toolGroup" : schema.field(), null, null, null, null, null,
                    "Correct the reported group metadata, script/SSH settings, tool descriptor, arguments, or command argv.", e);
            throw schema == null ? YamlSupport.locate(diagnostic, file, "toolGroup")
                    : YamlSupport.locateSchema(diagnostic, file, schema.structuredViolations());
        }
    }

    private static Map<?, ?> yaml(Path file, String owner) throws IOException {
        {
            Object loaded = YamlSupport.load(file);
            if (!(loaded instanceof Map)) throw new IllegalArgumentException(owner + " must be a YAML map: " + file);
            return (Map<?, ?>) loaded;
        }
    }

    private static List<String> command(Object value, String owner) {
        if (value instanceof String) {
            try {
                List<String> parsed = att.exec.CommandRunner.parseCommand((String) value);
                if (parsed.isEmpty()) throw new IllegalArgumentException(owner + " must not be blank");
                return parsed;
            } catch (IOException e) { throw new IllegalArgumentException("Invalid " + owner + ": " + e.getMessage(), e); }
        }
        if (value instanceof Iterable) {
            List<String> result = new ArrayList<String>();
            for (Object item : (Iterable<?>) value) {
                if (!(item instanceof String)) throw new IllegalArgumentException(owner + " argv items must be strings");
                result.add((String) item);
            }
            if (result.isEmpty()) throw new IllegalArgumentException(owner + " must contain at least one argv item");
            return result;
        }
        throw new IllegalArgumentException(owner + " must be a string or argv list");
    }

    private static SshConfig ssh(Object value, String owner) {
        if (value == null) return null;
        Map<?, ?> map = SchemaSupport.map(value, owner);
        validateSshMap(map, owner);
        String host = required(map, "host", owner);
        String user = required(map, "user", owner);
        if (invalidSshText(host) || invalidSshText(user)) throw new IllegalArgumentException(owner + " host/user must not contain whitespace or control characters");
        int port = boundedInteger(map.get("port"), 22, 1, 65535, owner + ".port");
        String identity = map.get("identityFile") == null ? "" : SchemaSupport.string(map.get("identityFile"), owner + ".identityFile", true);
        return new SshConfig(host, user, port, identity);
    }

    private static void validateSshMap(Map<?, ?> map, String owner) {
        SchemaSupport.rejectUnknown(map, owner, "host", "user", "port", "identityFile");
    }

    private static boolean invalidSshText(String value) { return value.matches(".*[\\s\\p{Cntrl}].*"); }

    private static Map<String, ToolArgumentConfig> arguments(String toolKey, Object value, boolean allowLegacyDelimit) {
        Map<String, ToolArgumentConfig> result = new LinkedHashMap<String, ToolArgumentConfig>();
        if (value == null) return result;
        if (!(value instanceof Map)) throw new IllegalArgumentException("arguments must be a map for tool: " + toolKey);
        for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
            if (SchemaSupport.isDisabledKey(entry.getKey())) continue;
            if (!(entry.getKey() instanceof String)) throw new IllegalArgumentException("Tool argument keys must be strings: " + toolKey);
            String key = String.valueOf(entry.getKey());
            if (!key.matches("[A-Za-z_][A-Za-z0-9_]*")) throw new IllegalArgumentException("Tool argument name must match [A-Za-z_][A-Za-z0-9_]*: " + toolKey + "." + key);
            if (!(entry.getValue() instanceof Map)) throw new IllegalArgumentException("Argument descriptor must be a map: " + toolKey + "." + key);
            Map<?, ?> descriptor = (Map<?, ?>) entry.getValue();
            if (allowLegacyDelimit) {
                SchemaSupport.rejectUnknown(descriptor, "tools." + toolKey + ".arguments." + key,
                        "name", "description", "required", "delimit", "argName", "argNameMode", "type", "enumValues");
            } else {
                SchemaSupport.rejectUnknown(descriptor, "tools." + toolKey + ".arguments." + key,
                        "name", "description", "required", "argName", "argNameMode", "type", "enumValues");
            }
            if (!descriptor.containsKey("required")) throw new IllegalArgumentException("required is mandatory for argument: " + toolKey + "." + key);
            String delimit = descriptor.get("delimit") == null ? "" : SchemaSupport.string(descriptor.get("delimit"), "tools." + toolKey + ".arguments." + key + ".delimit", true);
            Object argNameValue = descriptor.get("argName");
            if (argNameValue != null && !(argNameValue instanceof String)) throw new IllegalArgumentException("argName must be a string: " + toolKey + "." + key);
            String argName = argNameValue == null ? "" : (String) argNameValue;
            if (!argName.isEmpty() && argName.matches(".*[\\s\\p{Cntrl}].*")) throw new IllegalArgumentException("argName must be one non-blank argv token: " + toolKey + "." + key);
            String argNameMode = descriptor.get("argNameMode") == null ? "once" : SchemaSupport.string(descriptor.get("argNameMode"), "tools." + toolKey + ".arguments." + key + ".argNameMode", true);
            if (!("once".equals(argNameMode) || "repeat".equals(argNameMode))) throw new IllegalArgumentException("argNameMode must be once or repeat: " + toolKey + "." + key);
            String type = descriptor.get("type") == null ? "any" : SchemaSupport.string(descriptor.get("type"), "tools." + toolKey + ".arguments." + key + ".type", true).toLowerCase(java.util.Locale.ROOT);
            if (!java.util.Arrays.asList("any", "string", "integer", "long", "decimal", "boolean", "enum", "bytes", "map", "list").contains(type))
                throw new IllegalArgumentException("Unsupported Tool argument type '" + type + "': " + toolKey + "." + key);
            List<String> enumValues = new ArrayList<String>();
            Object rawEnumValues = descriptor.get("enumValues");
            if (rawEnumValues != null) {
                if (!(rawEnumValues instanceof List)) throw new IllegalArgumentException("enumValues must be a list: " + toolKey + "." + key);
                for (Object item : (List<?>) rawEnumValues) {
                    if (!(item instanceof String) || ((String) item).isEmpty()) throw new IllegalArgumentException("enumValues must contain non-empty strings: " + toolKey + "." + key);
                    if (enumValues.contains(item)) throw new IllegalArgumentException("enumValues must be unique: " + toolKey + "." + key);
                    enumValues.add((String) item);
                }
            }
            if ("enum".equals(type) != !enumValues.isEmpty())
                throw new IllegalArgumentException("type: enum requires non-empty enumValues, and enumValues is valid only with type: enum: " + toolKey + "." + key);
            result.put(key, new ToolArgumentConfig(key, required(descriptor, "name", "argument " + key),
                    required(descriptor, "description", "argument " + key), booleanValue(descriptor.get("required"), false,
                    "required for argument " + toolKey + "." + key), delimit, argName, argNameMode, type, enumValues));
        }
        return result;
    }

    static ReportConfig report(Map<?, ?> map) {
        Object value = map.get("report");
        if (!(value instanceof Map)) return null;
        Map<?, ?> report = (Map<?, ?>) value;
        String mode = report.get("mode") == null ? "append-to-copy" : SchemaSupport.string(report.get("mode"), "report.mode", true); if (!("append-to-copy".equals(mode) || "none".equals(mode))) throw new IllegalArgumentException("report.mode must be append-to-copy or none");
        String pattern = report.get("fileNamePattern") == null ? "${suiteName}.result.xlsx" : SchemaSupport.string(report.get("fileNamePattern"), "report.fileNamePattern", true);
        att.template.UnifiedTemplateEngine reportExpressions = new att.template.UnifiedTemplateEngine(null);
        if (!pattern.contains("${suiteName}")) throw new IllegalArgumentException("report.fileNamePattern must reference ${suiteName}");
        reportExpressions.validateValueSyntax(pattern);
        for (att.template.ToolCallParser.ParsedCall call : reportExpressions.parseCalls(pattern)) {
            reportExpressions.validateBuiltInCall(call);
            for (att.template.ToolCallParser.Argument argument : call.arguments()) {
                rejectBareCallReference(argument.expression(), reportExpressions,
                        java.util.Collections.<String>singleton("suiteName"), "report.fileNamePattern");
            }
        }
        for (String path : reportExpressions.parseValuePaths(pattern)) if (!"suiteName".equals(path)) throw new IllegalArgumentException("report.fileNamePattern only supports ${suiteName}: ${" + path + "}");
        Object junitValue = report.get("junit");
        Map<?, ?> junit = junitValue instanceof Map ? (Map<?, ?>) junitValue : java.util.Collections.emptyMap();
        Object htmlValue = report.get("html");
        Map<?, ?> html = htmlValue instanceof Map ? (Map<?, ?>) htmlValue : java.util.Collections.emptyMap();
        return new ReportConfig(mode, pattern, reportColumns(report.get("columns")), boundedInteger(junit.get("caseLogEmbedThresholdBytes"), 10240, 0, 1048576, "report.junit.caseLogEmbedThresholdBytes"), boundedInteger(html.get("caseLogInlineLimitBytes"), 32768, 0, 1048576, "report.html.caseLogInlineLimitBytes"));
    }

    private static ProcessOutputConfig processOutput(Map<?, ?> map) {
        Object executionValue = map.get("execution");
        Map<?, ?> execution = executionValue instanceof Map ? (Map<?, ?>) executionValue : java.util.Collections.emptyMap();
        Object outputValue = execution.get("processOutput");
        Map<?, ?> output = outputValue instanceof Map ? (Map<?, ?>) outputValue : java.util.Collections.emptyMap();
        int memory = boundedInteger(output.get("memoryLimitBytes"), 65536, 1024, 1048576, "execution.processOutput.memoryLimitBytes");
        int artifact = boundedInteger(output.get("artifactLimitBytes"), 104857600, memory, 1073741824, "execution.processOutput.artifactLimitBytes");
        return new ProcessOutputConfig(memory, artifact);
    }

    private static RunConfig run(Map<?, ?> map) {
        Object value = map.get("run");
        Object executionValue = map.get("execution");
        Map<?, ?> execution = executionValue instanceof Map ? (Map<?, ?>) executionValue : java.util.Collections.emptyMap();
        if (value instanceof Map && ((Map<?, ?>) value).get("id") instanceof Map) {
            Map<?, ?> id = (Map<?, ?>) ((Map<?, ?>) value).get("id");
            return new RunConfig(text(id.get("default"), "timestamp"), text(id.get("timestampFormat"), "yyyyMMdd-HHmmss"),
                    text(execution.get("runIdFormat"), ""), text(execution.get("debugIdFormat"), ""));
        }
        return new RunConfig("timestamp", "yyyyMMdd-HHmmss", text(execution.get("runIdFormat"), ""),
                text(execution.get("debugIdFormat"), ""));
    }

    private static Map<String, String> reportColumns(Object value) {
        Map<String, String> result = new LinkedHashMap<String, String>();
        if (value != null && !(value instanceof Map)) throw new IllegalArgumentException("Expected a string mapping");
        if (value instanceof Map) for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
            if (SchemaSupport.isDisabledKey(entry.getKey())) continue;
            if (!(entry.getKey() instanceof String)) throw new IllegalArgumentException("Mapping key must be a string: " + entry.getKey());
            if (!(entry.getValue() instanceof String)) throw new IllegalArgumentException("Mapping value must be a string: " + entry.getKey());
            result.put((String) entry.getKey(), (String) entry.getValue());
        }
        java.util.Set<String> allowed = new java.util.LinkedHashSet<String>(java.util.Arrays.asList("result", "durationMs", "expectedResult", "actualResult", "caseLog", "reportLink", "runTime", "execId"));
        for (Map.Entry<String, String> entry : result.entrySet()) {
            if (!allowed.contains(entry.getKey())) throw new IllegalArgumentException("Unknown report column key: " + entry.getKey());
            if (entry.getValue().trim().isEmpty()) throw new IllegalArgumentException("Report column header must not be blank: " + entry.getKey());
        }
        return result;
    }
    private static String required(Map<?, ?> map, String key, String owner) {
        return SchemaSupport.string(map.get(key), owner + "." + key, true);
    }
    private static String text(Object value, String fallback) { return value == null ? fallback : String.valueOf(value); }
    private static int positiveInteger(Object value, int fallback, String owner) {
        if (value != null && !(value instanceof Number)) throw new IllegalArgumentException(owner + " must be an integer");
        int result = value == null ? fallback : ((Number) value).intValue();
        if (result < 1 || result > 3600000) throw new IllegalArgumentException(owner + " must be between 1 and 3600000");
        return result;
    }
    private static Path relativePath(Object value, String fallback, String owner) {
        String text = value == null ? fallback : SchemaSupport.string(value, owner, true);
        Path path = Paths.get(text);
        if (path.isAbsolute() || path.normalize().startsWith("..") || ".".equals(path.normalize().toString())) throw new IllegalArgumentException(owner + " must be a safe relative package path");
        return path.normalize();
    }
    private static boolean booleanValue(Object value, boolean fallback, String owner) {
        if (value == null) return fallback;
        if (value instanceof Boolean) return ((Boolean) value).booleanValue();
        throw new IllegalArgumentException(owner + " must be true or false");
    }
    private static int boundedInteger(Object value, int fallback, int minimum, int maximum, String owner) {
        if (value == null) return fallback;
        if (!(value instanceof Number)) throw new IllegalArgumentException(owner + " must be an integer");
        int result = ((Number) value).intValue();
        if (result < minimum || result > maximum) throw new IllegalArgumentException(owner + " must be between " + minimum + " and " + maximum);
        return result;
    }
}
