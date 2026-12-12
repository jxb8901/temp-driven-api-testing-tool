package att.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Server-owned Prometheus catalog, immutable LOAD snapshots and companion evidence. */
final class SutMetricsService implements AutoCloseable {
    private enum PostRunPhase { ALL, BUSINESS, PROMETHEUS }
    record WorkloadSubject(String workloadId, String mixId, String targetType, String targetId,
                           boolean mixedWorkload) {
        String scope() { return mixId == null ? "workload" : "mix"; }
        String key() { return String.valueOf(workloadId) + "\u0000" + String.valueOf(mixId); }
    }
    record BusinessCallContext(String packageId, Path packageRoot, Path runtimeConfigPath,
                              Path runtimeConfigRoot, String environment, String packageRevision,
                              String runtimeConfigRevision, Set<String> workloadIds,
                              List<WorkloadSubject> workloadSubjects,
                              att.config.FrameworkConfig frameworkConfig) { }
    private record RuntimeConfigSource(Path configPath, Path root) {
        RuntimeConfigSource {
            if ((configPath == null) != (root == null))
                throw new IllegalArgumentException("Runtime Config path and root must be supplied together.");
            if (configPath != null) {
                configPath = configPath.toAbsolutePath().normalize();
                root = root.toAbsolutePath().normalize();
            }
        }
    }
    private record BusinessCallResult(Object value, Instant observedAt, long durationMs, Exception failure,
                                      boolean submitted, boolean started) { }
    private record BusinessMappedRow(Map<String, Object> row, Map<String, String> labels) { }
    private record BusinessMappedRows(Map<String, List<BusinessMappedRow>> rowsBySubject,
                                      Set<String> duplicateSubjects, Set<String> ambiguousSubjects,
                                      Set<String> invalidSubjects, int unmatchedRowCount,
                                      String status, String failureCode) { }
    private record BusinessMetricValue(Double value, String mappingStatus, int unmatchedRowCount,
                                       Map<String, String> labels, String state,
                                       String diagnosticCode, String diagnosticMessage) { }
    private static final class PrometheusOutputRoutingException extends Exception {
        private final String code;
        PrometheusOutputRoutingException(String code, String message) { super(message); this.code = code; }
        String code() { return code; }
    }
    private static final class BusinessMetricOutputException extends Exception {
        private final String code, mappingStatus;
        private final int unmatchedRows;
        BusinessMetricOutputException(String code, String mappingStatus, int unmatchedRows, String message) {
            super(message); this.code = code; this.mappingStatus = mappingStatus; this.unmatchedRows = unmatchedRows;
        }
        String code() { return code; }
        String mappingStatus() { return mappingStatus; }
        int unmatchedRows() { return unmatchedRows; }
    }
    interface BusinessCallSession extends AutoCloseable {
        Object execute(Map<String, Object> query, Instant executionStartedAt, Instant executionFinishedAt,
                       Instant steadyStart, Instant steadyEnd, Instant observedAt) throws Exception;
        default void cancel() throws Exception { close(); }
        @Override void close() throws Exception;
    }
    interface BusinessCallExecutor {
        BusinessCallSession open(String jobId, Map<String, Object> snapshot) throws Exception;
    }

    static final class BusinessCallNativeTimeoutException extends Exception {
        BusinessCallNativeTimeoutException() { super("The configured business metric call timed out."); }
    }
    static final class BusinessCallBudgetTimeoutException extends TimeoutException {
        BusinessCallBudgetTimeoutException() { super("The business metric collector budget expired."); }
    }
    static final String OBSERVABILITY_SCHEMA = "att-load-observability/v1";
    static final String SNAPSHOT_SCHEMA = "att-sut-metrics-snapshot/v2";
    static final String LEGACY_SNAPSHOT_SCHEMA = "att-sut-metrics-snapshot/v1";
    static final String COLLECTION_SCHEMA = "att-sut-metrics-manifest/v1";
    static final String SERIES_SCHEMA = "att-sut-metrics-series/v1";
    static final String OBSERVATION_SCHEMA = "att-sut-metrics-observation/v1";
    static final String OBSERVATION_V2_SCHEMA = "att-sut-metrics-observation/v2";
    static final String OFFLINE_OBSERVATION_SCHEMA = "att-load-offline-observation/v1";
    static final String MANIFEST_INTEGRITY_SCHEMA = "att-sut-metrics-manifest-integrity/v1";
    static final String THRESHOLD_EVALUATION_SCHEMA = "att-sut-threshold-evaluation/v1";
    private static final String MANIFEST_INTEGRITY_FIELD = "_integrity";
    private static final long MAX_RUNTIME_CONFIG_BYTES = 8L * 1024 * 1024;
    static final int MAX_SOURCES = 64, MAX_PROFILES = 256;
    static final int MAX_SCHEDULED_COLLECTIONS = 128, MAX_MANIFEST_TRANSITIONS = 16;
    static final long MAX_MANIFEST_BYTES = 8L * 1024 * 1024;
    static final int MAX_EXPANDED_METRICS = 64, MAX_EXPANDED_TARGETS = 64, MAX_EXPANDED_QUERIES = 256;
    static final int MAX_PROFILE_OBSERVATIONS = 4096;
    static final int MAX_BUSINESS_RESULT_ROWS = 4096;
    static final int MAX_LABELLED_VALUES = 512;
    static final int MAX_THRESHOLD_RULES = 64, MAX_THRESHOLD_SUBJECTS = 256;
    static final long MAX_COLLECTION_WINDOW_SECONDS = 26L * 60 * 60;
    static final long MAX_THRESHOLD_EVALUATION_MILLIS = 30_000L;
    static final long MAX_BUSINESS_CALL_MILLIS = 60_000L;
    static final int MAX_BUSINESS_CALLS_PER_JOB = 16;
    static final long MAX_BUSINESS_CALL_TOTAL_MILLIS = 120_000L;
    static final long MAX_BUSINESS_AFTER_DRAIN_FRESHNESS_DELAY_MILLIS = 120_000L;
    private static final String BUSINESS_CALL_PAYLOAD_SCHEMA = "att-sut-business-call-payload/v1";
    private static final int BUSINESS_CALL_PENDING = 0, BUSINESS_CALL_EXECUTING = 1, BUSINESS_CALL_CANCELLED = 2;
    private static final long MAX_BUSINESS_CALL_PAYLOAD_BYTES = 2L * 1024 * 1024;
    private static final long MAX_EXECUTION_PAYLOAD_BYTES = 4L * 1024 * 1024;
    static final long MAX_SEGMENT_SECONDS = 6L * 60 * 60;
    static final long MAX_JOB_COLLECTION_BYTES = 64L * 1024 * 1024;
    static final long MAX_JOB_SAMPLES = 1_500_000L;
    static final long MAX_LIVE_PREVIEW_SAMPLES = 100_000L;
    static final int MAX_SERIES_FILE_BYTES = 2 * 1024 * 1024;
    static final int MAX_REPORT_PREVIEW_SERIES = 16;
    static final int MAX_REPORT_PREVIEW_POINTS = 96;
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,79}");
    private static final Pattern JOB_ID = Pattern.compile("J[0-9A-F]{16}");
    private static final Pattern PARAM = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,63}");
    private static final Pattern SECRET_REF = Pattern.compile("[A-Z][A-Z0-9_]{0,63}");
    private static final Pattern DURATION = Pattern.compile("([1-9][0-9]*)(ms|s|m|h|d|w|y)");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{([A-Za-z][A-Za-z0-9_]*)}}" );
    private static final Pattern SAFE_NUMBER = Pattern.compile("-?(?:[0-9]+(?:\\.[0-9]+)?|\\.[0-9]+)");
    private static final Pattern GRAFANA_UID = Pattern.compile("[A-Za-z0-9_-]{1,80}");
    private static final Pattern GRAFANA_ORG_ID = Pattern.compile("[1-9][0-9]{0,9}");
    private static final Set<String> SENSITIVE_METRIC_LABEL_PARTS = Set.of(
            "token", "secret", "password", "credential", "authorization", "apikey");
    private final ObjectMapper json = ServerRuntime.JSON;
    private final Path dataDir, jobsRoot, catalogPath;
    private volatile RuntimeConfigSource runtimeConfigSource;
    private final Object runtimeConfigSwitchLock = new Object();
    private final Set<String> allowedPrometheusHosts;
    private final Function<String, String> secretResolver;
    private final Consumer<Path> afterManifestPublication;
    private final Consumer<String> beforeThresholdEvidenceRead;
    private final Consumer<String> beforeRuntimeConfigActivation;
    private volatile BusinessCallExecutor businessCallExecutor;
    private volatile BusinessCallLimits businessCallLimits = new BusinessCallLimits(MAX_BUSINESS_CALLS_PER_JOB,
            MAX_BUSINESS_CALL_TOTAL_MILLIS, MAX_BUSINESS_CALL_MILLIS);
    private final Object catalogLock = new Object();
    private volatile String activeRuntimeConfigRevision;
    private volatile String rejectedRuntimeConfigRevision;
    private volatile String runtimeConfigDiagnosticCode;
    private volatile String runtimeConfigDiagnosticField;
    private volatile boolean activeSutMetricsConfigured;
    private final ConcurrentHashMap<String, ManifestWriteLock> manifestWriteLocks = new ConcurrentHashMap<>();
    private Map<String, Map<String, Object>> sources = new LinkedHashMap<>();
    private Map<String, Map<String, Object>> metricSources = new LinkedHashMap<>();
    private Map<String, Map<String, Object>> metricGroups = new LinkedHashMap<>();
    private Map<String, Map<String, Object>> profiles = new LinkedHashMap<>();
    private final ExecutorService collectors = boundedExecutor(2, 64, "att-sut-metrics-collector");
    private final ExecutorService evaluators = boundedExecutor(2, 32, "att-sut-threshold-evaluator");
    private final ExecutorService businessCallWorkers = boundedExecutor(2, 16, "att-sut-business-call");
    private final ScheduledThreadPoolExecutor collectionScheduler = scheduledExecutor("att-sut-metrics-scheduler");
    private final Set<String> scheduledCollections = ConcurrentHashMap.newKeySet();
    private final Set<String> evaluatingJobs = ConcurrentHashMap.newKeySet();
    private final ExecutorService previews = boundedExecutor(4, 16, "att-sut-metrics-preview");
    private final ExecutorService bodyReaders = boundedExecutor(4, 16, "att-sut-metrics-response");
    private final ConcurrentHashMap<String, CompletableFuture<Map<String, Object>>> previewFlights = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CacheEntry> previewCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, HttpClient> clients = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, GrafanaHealth> grafanaHealth = new ConcurrentHashMap<>();

    SutMetricsService(Path dataDir) throws Exception {
        this(dataDir, configuredAllowedPrometheusHosts());
    }

    SutMetricsService(Path dataDir, Function<String, String> secretResolver) throws Exception {
        this(dataDir, configuredAllowedPrometheusHosts(), secretResolver);
    }

    SutMetricsService(Path dataDir, Function<String, String> secretResolver,
                      Consumer<Path> afterManifestPublication) throws Exception {
        this(dataDir, configuredAllowedPrometheusHosts(), secretResolver, afterManifestPublication);
    }

    SutMetricsService(Path dataDir, Set<String> allowedPrometheusHosts) throws Exception {
        this(dataDir, allowedPrometheusHosts, ref -> System.getenv("ATT_SECRET_" + ref));
    }

    SutMetricsService(Path dataDir, Set<String> allowedPrometheusHosts, Function<String, String> secretResolver) throws Exception {
        this(dataDir, allowedPrometheusHosts, secretResolver, ignored -> { });
    }

    SutMetricsService(Path dataDir, Set<String> allowedPrometheusHosts, Function<String, String> secretResolver,
                      Consumer<Path> afterManifestPublication) throws Exception {
        this(dataDir, allowedPrometheusHosts, secretResolver, afterManifestPublication, ignored -> { });
    }

    SutMetricsService(Path dataDir, Set<String> allowedPrometheusHosts, Function<String, String> secretResolver,
                      Consumer<Path> afterManifestPublication, Consumer<String> beforeThresholdEvidenceRead) throws Exception {
        this(dataDir, allowedPrometheusHosts, secretResolver, afterManifestPublication, beforeThresholdEvidenceRead, null, null);
    }

    SutMetricsService(Path dataDir, Path runtimeConfigPath, Path runtimeConfigRoot,
                      Function<String, String> secretResolver, Consumer<Path> afterManifestPublication) throws Exception {
        this(dataDir, configuredAllowedPrometheusHosts(), secretResolver, afterManifestPublication, ignored -> { },
                runtimeConfigPath, runtimeConfigRoot);
    }

    SutMetricsService(Path dataDir, Set<String> allowedPrometheusHosts, Function<String, String> secretResolver,
                      Consumer<Path> afterManifestPublication, Consumer<String> beforeThresholdEvidenceRead,
                      Path runtimeConfigPath, Path runtimeConfigRoot) throws Exception {
        this(dataDir, allowedPrometheusHosts, secretResolver, afterManifestPublication, beforeThresholdEvidenceRead,
                runtimeConfigPath, runtimeConfigRoot, ignored -> { });
    }

    SutMetricsService(Path dataDir, Set<String> allowedPrometheusHosts, Function<String, String> secretResolver,
                      Consumer<Path> afterManifestPublication, Consumer<String> beforeThresholdEvidenceRead,
                      Path runtimeConfigPath, Path runtimeConfigRoot,
                      Consumer<String> beforeRuntimeConfigActivation) throws Exception {
        this.dataDir = dataDir.toAbsolutePath().normalize();
        this.jobsRoot = this.dataDir.resolve("jobs");
        this.catalogPath = this.dataDir.resolve("sut-metrics-catalog.json");
        this.runtimeConfigSource = new RuntimeConfigSource(runtimeConfigPath, runtimeConfigRoot);
        this.allowedPrometheusHosts = normalizeAllowedHosts(allowedPrometheusHosts);
        this.secretResolver = java.util.Objects.requireNonNull(secretResolver, "secretResolver");
        this.afterManifestPublication = java.util.Objects.requireNonNull(afterManifestPublication, "afterManifestPublication");
        this.beforeThresholdEvidenceRead = java.util.Objects.requireNonNull(beforeThresholdEvidenceRead, "beforeThresholdEvidenceRead");
        this.beforeRuntimeConfigActivation = java.util.Objects.requireNonNull(beforeRuntimeConfigActivation, "beforeRuntimeConfigActivation");
        if (this.runtimeConfigSource == null || this.runtimeConfigSource.configPath == null) loadCatalog();
        else refreshConfiguredCatalog(true);
        recoverInterruptedCollections();
        recoverThresholdEvaluations();
    }

    private void refreshConfiguredCatalog(boolean startup) {
        RuntimeConfigSource source = runtimeConfigSource;
        if (source == null || source.configPath == null) return;
        while (true) {
            if (runtimeConfigSource != source) {
                source = runtimeConfigSource;
                if (source == null || source.configPath == null) return;
                continue;
            }
            String attemptedRevision = null;
            String attemptedConfigDigest = null;
            try {
                byte[] bytes = readRuntimeConfigBytes(source.configPath);
                attemptedConfigDigest = sha256(bytes);
                att.config.FrameworkConfigLoader.SutMetricsRuntimeConfiguration loaded =
                        new att.config.FrameworkConfigLoader().loadSutMetricsRuntimeConfiguration(source.configPath,
                                source.root, new String(bytes, StandardCharsets.UTF_8));
                attemptedRevision = loaded.overallRevision();
                String revision = attemptedRevision;
                synchronized (catalogLock) {
                    if (runtimeConfigSource != source) continue;
                    if (revision.equals(activeRuntimeConfigRevision)) {
                        rejectedRuntimeConfigRevision = null;
                        runtimeConfigDiagnosticCode = null;
                        runtimeConfigDiagnosticField = null;
                        return;
                    }
                    if (revision.equals(rejectedRuntimeConfigRevision)) return;
                }
                beforeRuntimeConfigActivation.accept(revision);
                ConfiguredCatalog candidate = buildConfiguredCatalog(loaded);
                synchronized (catalogLock) {
                    if (runtimeConfigSource != source) continue;
                    // Candidate construction, including resolving server secrets and checking all
                    // cross-catalog references, happens before the serialized publish step. Fence
                    // that complete result against the on-disk revision immediately before swap.
                    byte[] currentBytes;
                    try { currentBytes = readRuntimeConfigBytes(source.configPath); }
                    catch (Exception unavailable) {
                        if (activeRuntimeConfigRevision == null || startup)
                            throw new IllegalStateException("The selected Runtime Config is unavailable.", unavailable);
                        runtimeConfigDiagnosticCode = "SUT_METRICS_CONFIG_REJECTED";
                        runtimeConfigDiagnosticField = safeConfigDiagnosticField(unavailable);
                        rejectedRuntimeConfigRevision = null;
                        return;
                    }
                    String currentRevision = loadRuntimeConfig(currentBytes, source).overallRevision();
                    if (!revision.equals(currentRevision)) continue;
                    if (revision.equals(activeRuntimeConfigRevision)) {
                        rejectedRuntimeConfigRevision = null;
                        runtimeConfigDiagnosticCode = null;
                        runtimeConfigDiagnosticField = null;
                        return;
                    }
                    publishConfiguredCatalog(candidate);
                    activeRuntimeConfigRevision = revision;
                    rejectedRuntimeConfigRevision = null;
                    runtimeConfigDiagnosticCode = null;
                    runtimeConfigDiagnosticField = null;
                }
                return;
            } catch (Exception invalid) {
                synchronized (catalogLock) {
                    if (runtimeConfigSource != source) continue;
                    // Fence failure diagnostics too: an old rejected candidate must not overwrite
                    // the status or retry marker for a newer file revision that is already active.
                    if (attemptedRevision != null) {
                        byte[] currentBytes;
                        try {
                            currentBytes = readRuntimeConfigBytes(source.configPath);
                        } catch (Exception unavailable) {
                            if (activeRuntimeConfigRevision == null || startup)
                                throw new IllegalStateException("The selected Runtime Config is unavailable.", unavailable);
                            runtimeConfigDiagnosticCode = "SUT_METRICS_CONFIG_REJECTED";
                            runtimeConfigDiagnosticField = safeConfigDiagnosticField(unavailable);
                            rejectedRuntimeConfigRevision = null;
                            return;
                        }
                        try {
                            if (!attemptedRevision.equals(loadRuntimeConfig(currentBytes, source).overallRevision())) continue;
                        } catch (Exception currentInvalid) {
                            if (attemptedConfigDigest != null && !attemptedConfigDigest.equals(sha256(currentBytes))) continue;
                        }
                    } else if (attemptedConfigDigest != null) {
                        byte[] currentBytes;
                        try {
                            currentBytes = readRuntimeConfigBytes(source.configPath);
                        } catch (Exception unavailable) {
                            if (activeRuntimeConfigRevision == null || startup)
                                throw new IllegalStateException("The selected Runtime Config is unavailable.", unavailable);
                            runtimeConfigDiagnosticCode = "SUT_METRICS_CONFIG_REJECTED";
                            runtimeConfigDiagnosticField = safeConfigDiagnosticField(unavailable);
                            rejectedRuntimeConfigRevision = null;
                            return;
                        }
                        if (!attemptedConfigDigest.equals(sha256(currentBytes))) continue;
                        // A descriptor may change while a load fails even when config.yaml stays
                        // byte-for-byte identical. Retry once the current complete configuration
                        // becomes readable instead of fencing only on the manifest bytes.
                        try {
                            loadRuntimeConfig(currentBytes, source);
                            continue;
                        } catch (Exception stillInvalid) { /* reject this exact current candidate */ }
                    }
                    if (attemptedRevision != null && attemptedRevision.equals(activeRuntimeConfigRevision)) {
                        rejectedRuntimeConfigRevision = null;
                        runtimeConfigDiagnosticCode = null;
                        runtimeConfigDiagnosticField = null;
                        return;
                    }
                    if (activeRuntimeConfigRevision == null || startup)
                        throw new IllegalStateException("The selected Runtime Config did not produce a valid SUT Metrics catalog.", invalid);
                    runtimeConfigDiagnosticCode = "SUT_METRICS_CONFIG_REJECTED";
                    runtimeConfigDiagnosticField = safeConfigDiagnosticField(invalid);
                    rejectedRuntimeConfigRevision = attemptedRevision;
                }
                return;
            }
        }
    }

    private att.config.FrameworkConfigLoader.SutMetricsRuntimeConfiguration loadRuntimeConfig(byte[] bytes,
                                                                                              RuntimeConfigSource source)
            throws java.io.IOException {
        return new att.config.FrameworkConfigLoader().loadSutMetricsRuntimeConfiguration(source.configPath,
                source.root, new String(bytes, StandardCharsets.UTF_8));
    }

    private static String safeConfigDiagnosticField(Throwable failure) {
        SutMetricsConfigValidationException semantic = SutMetricsConfigValidationException.find(failure);
        if (semantic != null) return semantic.field;
        att.validation.JsonSchemaVerifier.SchemaValidationException schema =
                att.validation.JsonSchemaVerifier.SchemaValidationException.find(failure);
        if (schema != null && schema.field() != null) {
            String field = schema.field();
            if (field.startsWith("$")) field = "config" + field.substring(1);
            if (field.matches("[A-Za-z0-9_.$\\[\\]-]{1,256}")) return field;
        }
        return "config.sutMetrics";
    }

    private static final class SutMetricsConfigValidationException extends IllegalArgumentException {
        private final String field;
        private SutMetricsConfigValidationException(String field, String message) {
            super(message);
            this.field = field;
        }
        private static SutMetricsConfigValidationException find(Throwable failure) {
            for (Throwable current = failure; current != null; current = current.getCause())
                if (current instanceof SutMetricsConfigValidationException typed) return typed;
            return null;
        }
    }

    private byte[] readRuntimeConfigBytes() throws Exception {
        RuntimeConfigSource source = runtimeConfigSource;
        return readRuntimeConfigBytes(source == null ? null : source.configPath);
    }

    /** Switches all live Runtime Config catalog reads to one immutable activated revision. */
    void activateRuntimeConfigSnapshot(Path configPath, Path runtimeRoot) throws Exception {
        RuntimeConfigSource next = new RuntimeConfigSource(configPath, runtimeRoot);
        if (next.configPath == null) throw new IllegalArgumentException("Runtime Config snapshot is unavailable.");
        synchronized (runtimeConfigSwitchLock) {
            RuntimeConfigSource previous = runtimeConfigSource;
            String expectedRevision = loadRuntimeConfig(readRuntimeConfigBytes(next.configPath), next).overallRevision();
            runtimeConfigSource = next;
            try {
                refreshConfiguredCatalog(true);
                if (!expectedRevision.equals(activeRuntimeConfigRevision))
                    throw new IllegalStateException("The activated Runtime Config did not become the live SUT Metrics catalog.");
            } catch (Exception failure) {
                runtimeConfigSource = previous;
                try { refreshConfiguredCatalog(true); }
                catch (Exception restoreFailure) { failure.addSuppressed(restoreFailure); }
                throw failure;
            }
        }
    }

    private byte[] readRuntimeConfigBytes(Path path) throws Exception {
        if (path == null || !Files.isRegularFile(path) || !Files.isReadable(path))
            throw new IllegalArgumentException("The selected Runtime Config is unavailable.");
        long size = Files.size(path);
        if (size < 1 || size > MAX_RUNTIME_CONFIG_BYTES)
            throw new IllegalArgumentException("The selected Runtime Config exceeds the configured source limit.");
        byte[] bytes = Files.readAllBytes(path);
        if (bytes.length > MAX_RUNTIME_CONFIG_BYTES)
            throw new IllegalArgumentException("The selected Runtime Config exceeds the configured source limit.");
        return bytes;
    }

    private ConfiguredCatalog buildConfiguredCatalog(
            att.config.FrameworkConfigLoader.SutMetricsRuntimeConfiguration loaded) {
        Map<String, Object> definitions = loaded.definitions();
        String configRevision = loaded.configSha256();
        Map<String, att.config.FrameworkConfig> environments = loaded.environments();
        Map<String, Map<String, Object>> nextSources = new LinkedHashMap<>();
        Map<String, Map<String, Object>> nextMetricSources = new LinkedHashMap<>();
        Map<String, Map<String, Object>> nextGroups = new LinkedHashMap<>();
        Map<String, Map<String, Object>> nextProfiles = new LinkedHashMap<>();

        boolean firstEnvironment = true;
        boolean hasConfiguredSources = false;
        for (Map.Entry<String, List<Map<String, Object>>> environment : loaded.dataSourcesByEnvironment().entrySet()) {
            Map<String, Map<String, Object>> environmentSources = new LinkedHashMap<>();
            for (Map<String, Object> raw : environment.getValue()) {
                Map<String, Object> normalized = validateConfiguredSource(raw);
                normalized.remove("createdAt");
                normalized.put("revision", sha256Json(normalized));
                putUnique(environmentSources, normalized, "Data Source");
            }
            if (!environmentSources.isEmpty()) hasConfiguredSources = true;
            // The historical process-wide catalog view remains tied to the first effective
            // Environment. Each Environment is validated independently so a shared logical ID
            // may legitimately name different host/credential descriptors across environments.
            if (firstEnvironment) {
                nextSources.putAll(environmentSources);
                firstEnvironment = false;
            }
        }

        for (Map<String, Object> raw : listOfMaps(definitions.get("metricSources"))) {
            Map<String, Object> candidate = json.convertValue(raw, Map.class);
            Map<String, Object> connection = object(candidate.get("connection"), "Metric Source connection");
            String kind = String.valueOf(connection.get("kind"));
            if ("DATA_SOURCE".equals(kind)) {
                String dataSourceId = requiredText(connection, "id");
                Map<String, Object> dataSource = nextSources.get(dataSourceId);
                if (dataSource == null) throw new IllegalArgumentException("Metric Source references an unknown Data Source: " + dataSourceId + ".");
                deriveConnectionRevision(connection, "revision", dataSourceRevision(dataSource), "Data Source");
            } else if ("DBHELPER".equals(kind)) {
                deriveConnectionRevision(connection, "runtimeConfigRevision", configRevision, "Runtime Config");
            }
            candidate.put("connection", connection);
            Map<String, Object> normalized = validateMetricSource(candidate, nextSources);
            putUnique(nextMetricSources, normalized, "Metric Source");
        }

        for (Map<String, Object> raw : listOfMaps(definitions.get("groups")))
            putUnique(nextGroups, validateGroup(raw), "Metric Group");

        List<Map<String, Object>> configuredProfiles = listOfMaps(definitions.get("profiles"));
        // Composite v1 profiles refer to base profiles by ID. Validate all base/flat profiles
        // first so the order of entries in hand-authored YAML does not affect resolution.
        for (Map<String, Object> raw : configuredProfiles) {
            if (!isCompositeProfile(raw))
                putUnique(nextProfiles, validateProfile(raw, nextSources, nextProfiles), "Metrics Profile");
        }
        for (Map<String, Object> raw : configuredProfiles) {
            if (isCompositeProfile(raw))
                putUnique(nextProfiles, validateProfile(raw, nextSources, nextProfiles), "Metrics Profile");
        }
        // Keep API presentation order aligned with the source YAML after order-independent validation.
        Map<String, Map<String, Object>> orderedProfiles = new LinkedHashMap<>();
        for (Map<String, Object> raw : configuredProfiles) {
            String id = String.valueOf(raw.get("id"));
            Map<String, Object> validated = nextProfiles.get(id);
            if (validated != null) orderedProfiles.put(id, validated);
        }

        validateProfileGraph(orderedProfiles);
        validateProfileReferences(nextMetricSources, nextGroups, orderedProfiles);
        validateConfiguredCatalogReferences(nextSources, nextMetricSources, nextGroups, orderedProfiles);
        validateConfiguredEnvironmentReferences(environments, nextMetricSources, orderedProfiles);
        return new ConfiguredCatalog(nextSources, nextMetricSources, nextGroups, orderedProfiles,
                !definitions.isEmpty() || hasConfiguredSources);
    }

    private void publishConfiguredCatalog(ConfiguredCatalog candidate) {
        sources = candidate.sources;
        metricSources = candidate.metricSources;
        metricGroups = candidate.groups;
        profiles = candidate.profiles;
        activeSutMetricsConfigured = candidate.configured;
    }

    private static final class ConfiguredCatalog {
        private final Map<String, Map<String, Object>> sources, metricSources, groups, profiles;
        private final boolean configured;
        private ConfiguredCatalog(Map<String, Map<String, Object>> sources,
                                  Map<String, Map<String, Object>> metricSources,
                                  Map<String, Map<String, Object>> groups,
                                  Map<String, Map<String, Object>> profiles,
                                  boolean configured) {
            this.sources = sources;
            this.metricSources = metricSources;
            this.groups = groups;
            this.profiles = profiles;
            this.configured = configured;
        }
    }

    private static final class CatalogView {
        private final Map<String, Map<String, Object>> sources, metricSources, groups, profiles;
        private CatalogView(Map<String, Map<String, Object>> sources,
                            Map<String, Map<String, Object>> metricSources,
                            Map<String, Map<String, Object>> groups,
                            Map<String, Map<String, Object>> profiles) {
            this.sources = sources;
            this.metricSources = metricSources;
            this.groups = groups;
            this.profiles = profiles;
        }
    }

    /** One bounded parse of the trusted live Global Config used by a read-side operation. */
    static final class LiveConfiguredCatalog {
        private final CatalogView catalog;
        private final Path configPath;
        private final Path runtimeRoot;
        private final String environment;
        private final String configSha256;

        private LiveConfiguredCatalog(CatalogView catalog, Path configPath, Path runtimeRoot,
                                      String environment, String configSha256) {
            this.catalog = catalog;
            this.configPath = configPath;
            this.runtimeRoot = runtimeRoot;
            this.environment = environment;
            this.configSha256 = configSha256;
        }

        String environment() { return environment; }
        String configSha256() { return configSha256; }
    }

    private static final class PackageCatalog {
        private final CatalogView view;
        private final String packageId, environment, manifestDigest, packageRevision, runtimeConfigRevision,
                runtimeConfigOverallRevision;
        private final boolean packageOwned;
        private final List<Map<String, Object>> resourceProvenance;
        private final List<Map<String, Object>> visibleDataSources;
        private PackageCatalog(CatalogView view, String packageId, String environment, String manifestDigest,
                               String packageRevision, String runtimeConfigRevision,
                               String runtimeConfigOverallRevision,
                               boolean packageOwned,
                               List<Map<String, Object>> resourceProvenance,
                               List<Map<String, Object>> visibleDataSources) {
            this.view = view;
            this.packageId = packageId;
            this.environment = environment;
            this.manifestDigest = manifestDigest;
            this.packageRevision = packageRevision;
            this.runtimeConfigRevision = runtimeConfigRevision;
            this.runtimeConfigOverallRevision = runtimeConfigOverallRevision;
            this.packageOwned = packageOwned;
            this.resourceProvenance = resourceProvenance;
            this.visibleDataSources = visibleDataSources;
        }
    }

    /** Resolves only the selected Package's explicit metric inventories and safe metadata. */
    Map<String, Object> packageCatalog(Path packageRoot, String packageId, String environment,
                                       String principal, boolean admin) {
        return packageCatalog(packageRoot, packageId, environment, principal, admin, null);
    }

    /** Read-only Package catalog using the exact live Package and Global Config context. */
    Map<String, Object> packageCatalog(Path packageRoot, String packageId, String environment,
                                       String principal, boolean admin, BusinessCallContext liveContext) {
        if (liveContext == null) refreshConfiguredCatalog(false);
        PackageCatalog catalog = buildPackageCatalog(packageRoot, packageId, environment, principal, admin, liveContext);
        List<Map<String, Object>> metricSources = new ArrayList<>();
        for (Map<String, Object> source : catalog.view.metricSources.values()) {
            Map<String, Object> connection = objectOrEmpty(source.get("connection"));
            Map<String, Object> fetch = objectOrEmpty(source.get("fetch"));
            List<Map<String, Object>> outputs = new ArrayList<>();
            for (Map<String, Object> output : listOfMaps(objectOrEmpty(source.get("mapping")).get("outputs")))
                outputs.add(fields("id", output.get("id"), "title", output.get("title"),
                        "unit", output.get("unit"), "kind", output.get("kind")));
            metricSources.add(fields("id", source.get("id"), "name", source.get("name"),
                    "revision", source.get("revision"),
                    "connection", fields("kind", connection.get("kind"), "id", connection.get("id")),
                    "fetch", fields("id", fetch.get("id"), "mode", fetch.get("mode"),
                            "sampling", fetch.get("sampling"), "step", fetch.get("step")),
                    "outputs", outputs, "limits", source.get("limits")));
        }
        List<Map<String, Object>> groups = new ArrayList<>();
        for (Map<String, Object> group : catalog.view.groups.values())
            groups.add(fields("id", group.get("id"), "title", group.get("title"),
                    "order", group.get("order"), "groupBy", group.get("groupBy"), "display", group.get("display")));
        List<Map<String, Object>> profiles = new ArrayList<>();
        for (Map<String, Object> profile : catalog.view.profiles.values()) {
            Map<String, Object> projection;
            if ("att-sut-metrics-profile/v2".equals(profile.get("schemaVersion"))) {
                projection = fields("schemaVersion", profile.get("schemaVersion"), "id", profile.get("id"), "name", profile.get("name"),
                        "description", profile.get("description"), "metricSourceIds", profile.get("metricSourceIds"),
                        "groupIds", profile.get("groupIds"), "allowedBindings", profile.get("allowedBindings"),
                        "budgets", profile.get("budgets"));
            } else {
                // Preserve only the legacy Profile metadata needed to edit thresholds for an
                // existing manually-authored binding. Query text and parameter values stay private.
                projection = profileView(profile, false);
            }
            projection.put("packageOwned", catalog.packageOwned);
            profiles.add(projection);
        }
        return fields("schemaVersion", "att-package-sut-metrics-catalog/v1",
                "packageId", catalog.packageId, "environment", catalog.environment,
                "manifestDigest", catalog.manifestDigest, "packageRevision", catalog.packageRevision,
                "runtimeConfigRevision", catalog.runtimeConfigRevision,
                "runtimeConfigOverallRevision", catalog.runtimeConfigOverallRevision,
                "dataSources", catalog.visibleDataSources, "metricSources", metricSources,
                "groups", groups, "profiles", profiles, "resourceProvenance", catalog.resourceProvenance);
    }

    /** Validates an explicitly inventoried Package Metric resource overlay without writing or executing it. */
    Map<String, Object> validatePackageMetricResource(Path packageRoot, String packageId, String actor,
                                                       String relativePath, String environment, String source) {
        return validatePackageMetricResource(packageRoot, packageId, actor, relativePath, environment,
                source, null, null);
    }

    Map<String, Object> validatePackageMetricResource(Path packageRoot, String packageId, String actor,
                                                       String relativePath, String environment, String source,
                                                       String candidateManifestSource, String expectedManifestDigest) {
        RuntimeConfigSource runtimeSource = runtimeConfigSource;
        if (runtimeSource == null || runtimeSource.configPath == null)
            throw new IllegalArgumentException("The selected Runtime Config is unavailable.");
        try {
            boolean manifestAddition = candidateManifestSource != null || expectedManifestDigest != null;
            if (manifestAddition && (candidateManifestSource == null || expectedManifestDigest == null))
                throw new IllegalArgumentException("A candidate Package Manifest and its expected digest must be supplied together.");
            att.config.PackageConfig candidate = manifestAddition
                    ? att.config.PackageConfig.loadWithCandidateManifestAndMetricResourceOverride(packageRoot,
                            candidateManifestSource, relativePath, source, expectedManifestDigest)
                    : att.config.PackageConfig.loadWithMetricResourceOverride(packageRoot, relativePath, source);
            String selectedEnvironment = environment == null || environment.isBlank()
                    ? candidate.defaultEnvironment() : environment.trim();
            if (selectedEnvironment == null || selectedEnvironment.isBlank()) {
                byte[] configBytes = readRuntimeConfigBytes(runtimeSource.configPath);
                att.config.FrameworkConfigLoader.SutMetricsRuntimeConfiguration runtime =
                        new att.config.FrameworkConfigLoader().loadSutMetricsRuntimeConfiguration(
                                runtimeSource.configPath, runtimeSource.root, new String(configBytes, StandardCharsets.UTF_8));
                if (runtime.environments().isEmpty())
                    throw new IllegalArgumentException("The selected Runtime Config has no Environment.");
                selectedEnvironment = runtime.environments().keySet().iterator().next();
            }
            selectedEnvironment = selectedEnvironment.trim().toLowerCase(Locale.ROOT);

            // Build twice around the dependency fingerprint. This fences catalog validation against
            // concurrent package, Runtime Config, DBHelper, or Package Tool definition edits.
            PackageCatalog first = buildPackageCatalog(packageRoot, packageId, selectedEnvironment,
                    actor, false, null, candidate, relativePath, expectedManifestDigest);
            String firstDependencies = packageMetricDependencyRevision(packageRoot, runtimeSource.configPath,
                    runtimeSource.root, selectedEnvironment, candidate);
            PackageCatalog second = buildPackageCatalog(packageRoot, packageId, selectedEnvironment,
                    actor, false, null, candidate, relativePath, expectedManifestDigest);
            String secondDependencies = packageMetricDependencyRevision(packageRoot, runtimeSource.configPath,
                    runtimeSource.root, selectedEnvironment, candidate);
            String firstRevision = packageMetricValidationRevision(packageId, candidate, first, firstDependencies,
                    expectedManifestDigest);
            String secondRevision = packageMetricValidationRevision(packageId, candidate, second, secondDependencies,
                    expectedManifestDigest);
            if (!firstRevision.equals(secondRevision) || runtimeConfigSource != runtimeSource)
                throw new IllegalArgumentException("The Package or Runtime definitions changed during resource validation.");

            String resourceDigest = packageMetricResourceDigest(candidate, relativePath);
            Map<String, Object> identity = fields("packageId", packageId,
                    "manifestDigest", candidate.digest(), "environment", selectedEnvironment,
                    "runtimeConfigRevision", second.runtimeConfigRevision,
                    "runtimeConfigOverallRevision", second.runtimeConfigOverallRevision,
                    "resourcePath", relativePath, "resourceDigest", resourceDigest);
            Map<String, Object> result = fields("valid", true, "resourceDigest", resourceDigest,
                    "validationRevision", secondRevision, "environment", selectedEnvironment,
                    "configurationIdentity", identity);
            if (manifestAddition) {
                result.put("candidateManifestDigest", candidate.digest());
                identity.put("expectedManifestDigest", expectedManifestDigest);
                identity.put("candidateManifestDigest", candidate.digest());
            }
            return result;
        } catch (ServerRuntime.NotFoundException hidden) {
            throw hidden;
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Exception invalid) {
            throw new IllegalArgumentException("The Package SUT Metrics resource could not be validated.");
        }
    }

    private String packageMetricValidationRevision(String packageId, att.config.PackageConfig packageConfig,
                                                   PackageCatalog catalog, String dependencyRevision,
                                                   String expectedManifestDigest) {
        Map<String, Object> catalogDefinitions = fields("metricSources", catalog.view.metricSources,
                "groups", catalog.view.groups, "profiles", catalog.view.profiles);
        return sha256Json(fields("schemaVersion", "att-package-sut-metrics-validation/v1",
                "packageId", packageId, "environment", catalog.environment,
                "manifestDigest", packageConfig.digest(),
                "expectedManifestDigest", expectedManifestDigest,
                "inventoryDigest", packageInventoryDigest(packageConfig),
                "resourceProvenance", catalog.resourceProvenance,
                "runtimeConfigRevision", catalog.runtimeConfigRevision,
                "runtimeConfigOverallRevision", catalog.runtimeConfigOverallRevision,
                "packageMetricDependencies", dependencyRevision,
                "catalogDigest", sha256Json(catalogDefinitions)));
    }

    private static String packageMetricResourceDigest(att.config.PackageConfig packageConfig, String relativePath) {
        for (Map<String, att.config.PackageConfig.PackageMetricResource> resources : java.util.Arrays.asList(
                packageConfig.metricSourceResources(), packageConfig.metricGroupResources(),
                packageConfig.metricProfileResources())) {
            for (att.config.PackageConfig.PackageMetricResource resource : resources.values())
                if (relativePath.equals(resource.relativePath())) return resource.digest();
        }
        throw new IllegalArgumentException("The Package resource is not explicitly inventoried.");
    }

    private String packageMetricDependencyRevision(Path packageRoot, Path runtimePath, Path runtimeRoot,
                                                   String environment, att.config.PackageConfig packageConfig) throws Exception {
        Path packageBase = packageRoot.toAbsolutePath().normalize().toRealPath();
        Path runtimeBase = runtimeRoot.toAbsolutePath().normalize().toRealPath();
        att.config.FrameworkConfig framework = new att.config.FrameworkConfigLoader()
                .loadDiscovery(runtimePath, runtimeRoot, packageBase, environment);
        List<String> dependencies = new ArrayList<>();
        for (att.config.PackageConfig.PackageMetricResource resource : packageConfig.metricSourceResources().values()) {
            Map<String, Object> definition = resource.definition();
            Map<String, Object> connection = objectOrEmpty(definition.get("connection"));
            String kind = String.valueOf(connection.get("kind"));
            String id = requiredText(connection, "id");
            if ("DBHELPER".equals(kind)) {
                att.config.DbHelperConfig helper = framework.dbHelper(id);
                if (helper == null) throw new IllegalArgumentException("Metric Source references an unknown DBHelper in the selected Environment.");
                dependencies.add("DBHELPER\u0000" + id + "\u0000"
                        + dependencyFileRevision(runtimeBase, helper.sourceFile()));
            } else if ("PACKAGE_TOOL".equals(kind)) {
                att.config.ToolConfig tool = framework.tool(id);
                if (tool == null) throw new IllegalArgumentException("Metric Source references an unknown Package Tool in the selected Package.");
                dependencies.add("PACKAGE_TOOL\u0000" + id + "\u0000"
                        + dependencyFileRevision(packageBase, tool.sourceFile()));
                if (tool.grouped()) {
                    Path groupManifest = packageBase.resolve("tools").resolve(tool.groupId())
                            .resolve("tool-group.yaml").normalize();
                    if (!groupManifest.startsWith(packageBase))
                        throw new IllegalArgumentException("A referenced Package Tool group escapes its Package root.");
                    if (Files.exists(groupManifest, LinkOption.NOFOLLOW_LINKS))
                        dependencies.add("PACKAGE_TOOL_GROUP\u0000" + tool.groupId() + "\u0000"
                                + dependencyFileRevision(packageBase, groupManifest));
                }
                for (Path script : att.config.PackageToolScripts.referenced(packageBase, tool))
                    dependencies.add("PACKAGE_TOOL_SCRIPT\u0000" + id + "\u0000"
                            + dependencyFileRevision(packageBase, script));
            }
        }
        Collections.sort(dependencies);
        return sha256(String.join("\n", dependencies).getBytes(StandardCharsets.UTF_8));
    }

    private static String dependencyFileRevision(Path allowedRoot, Path sourceFile) throws Exception {
        if (sourceFile == null) return "inline-definition";
        Path root = allowedRoot.toRealPath();
        Path file = sourceFile.isAbsolute() ? sourceFile : root.resolve(sourceFile);
        Path canonicalFile = file.toRealPath();
        if (!canonicalFile.startsWith(root) || !Files.isRegularFile(canonicalFile, LinkOption.NOFOLLOW_LINKS)
                || Files.size(canonicalFile) > 8L * 1024L * 1024L)
            throw new IllegalArgumentException("A referenced Package or Runtime definition is unavailable.");
        return root.relativize(canonicalFile).toString().replace('\\', '/') + "\u0000" + sha256(canonicalFile);
    }

    private CatalogView globalCatalogView() {
        synchronized (catalogLock) { return new CatalogView(sources, metricSources, metricGroups, profiles); }
    }

    private PackageCatalog buildPackageCatalog(Path packageRoot, String packageId, String environment,
                                               String principal, boolean admin, BusinessCallContext callContext) {
        return buildPackageCatalog(packageRoot, packageId, environment, principal, admin, callContext,
                null, null, null);
    }

    private PackageCatalog buildPackageCatalog(Path packageRoot, String packageId, String environment,
                                               String principal, boolean admin, BusinessCallContext callContext,
                                               att.config.PackageConfig packageConfigOverride,
                                               String metricResourceOverridePath,
                                               String expectedCurrentManifestDigest) {
        if (packageRoot == null || packageId == null || !packageId.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}"))
            throw new IllegalArgumentException("A valid selected Package is required.");
        if (environment == null || environment.isBlank() || environment.length() > 128)
            throw new IllegalArgumentException("A selected Runtime Config Environment is required.");
        Path root = packageRoot.toAbsolutePath().normalize();
        try {
            if (Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS))
                throw new IllegalArgumentException("The selected Package is unavailable.");
            root = root.toRealPath();
        } catch (java.io.IOException unavailable) {
            throw new IllegalArgumentException("The selected Package is unavailable.");
        }
        if (callContext != null) {
            Path contextRoot = callContext.packageRoot();
            try { if (contextRoot != null) contextRoot = contextRoot.toRealPath(); }
            catch (java.io.IOException unavailable) { contextRoot = null; }
            if (!packageId.equals(callContext.packageId()) || contextRoot == null || !root.equals(contextRoot))
                throw new IllegalArgumentException("The Package context does not match the selected Package.");
        }
        String selectedEnvironment = environment.trim().toLowerCase(Locale.ROOT);
        if (callContext != null && (callContext.environment() == null
                || !selectedEnvironment.equals(callContext.environment().trim().toLowerCase(Locale.ROOT))))
            throw new IllegalArgumentException("The Package context does not match the selected Environment.");
        RuntimeConfigSource selectedRuntimeSource = callContext != null
                && callContext.runtimeConfigPath() != null && callContext.runtimeConfigRoot() != null
                ? new RuntimeConfigSource(callContext.runtimeConfigPath(), callContext.runtimeConfigRoot())
                : runtimeConfigSource;
        Path selectedRuntimePath = selectedRuntimeSource == null ? null : selectedRuntimeSource.configPath;
        Path selectedRuntimeRoot = selectedRuntimeSource == null ? null : selectedRuntimeSource.root;
        if (selectedRuntimePath == null || selectedRuntimeRoot == null)
            throw new IllegalArgumentException("The selected Runtime Config is unavailable.");
        try {
            att.config.PackageConfig packageConfig = packageConfigOverride == null
                    ? att.config.PackageConfig.load(root) : packageConfigOverride;
            byte[] runtimeBytes = readRuntimeConfigBytes(selectedRuntimePath);
            att.config.FrameworkConfigLoader loader = new att.config.FrameworkConfigLoader();
            att.config.FrameworkConfigLoader.SutMetricsRuntimeConfiguration runtime = loader
                    .loadSutMetricsRuntimeConfiguration(selectedRuntimePath, selectedRuntimeRoot,
                            new String(runtimeBytes, StandardCharsets.UTF_8));
            String effectiveRevision = runtime.effectiveRevision(selectedEnvironment);
            if (effectiveRevision == null)
                throw new IllegalArgumentException("The selected Environment is not declared by the Runtime Config.");
            if (callContext != null && callContext.runtimeConfigRevision() != null
                    && !effectiveRevision.equals(callContext.runtimeConfigRevision()))
                throw new IllegalArgumentException("The selected Runtime Config changed before SUT Metrics resolution.");
            att.config.FrameworkConfig framework = callContext == null ? loader.loadDiscovery(selectedRuntimePath,
                    selectedRuntimeRoot, root, environment.trim()) : callContext.frameworkConfig();
            if (framework == null || !selectedEnvironment.equals(framework.environment().toLowerCase(Locale.ROOT)))
                throw new IllegalArgumentException("The selected Package Environment is unavailable.");

            Map<String, Map<String, Object>> selectedSources = new LinkedHashMap<>();
            List<Map<String, Object>> rawSources = runtime.dataSourcesByEnvironment().get(selectedEnvironment);
            if (rawSources == null) throw new IllegalArgumentException("The selected Environment has no SUT Metrics Data Sources.");
            for (Map<String, Object> raw : rawSources) {
                Map<String, Object> normalized = validateSource(raw, false);
                enforceAllowedPrometheusUri(URI.create(String.valueOf(normalized.get("url"))));
                normalized.remove("createdAt");
                normalized.put("revision", sha256Json(normalized));
                putUnique(selectedSources, normalized, "Data Source");
            }
            List<Map<String, Object>> visibleDataSources = new ArrayList<>();
            for (Map<String, Object> source : selectedSources.values()) {
                if (!admin && !sourceAllowed(source, principal, false)) continue;
                visibleDataSources.add(fields("id", source.get("id"), "name", source.get("name"),
                        "provider", source.get("provider"), "revision", dataSourceRevision(source),
                        "allowedTenants", source.get("allowedTenants"), "defaultTenant", source.get("defaultTenant"),
                        "limits", source.get("limits")));
            }

            Map<String, Map<String, Object>> selectedMetricSources = new LinkedHashMap<>();
            Map<String, Map<String, Object>> selectedGroups = new LinkedHashMap<>();
            Map<String, Map<String, Object>> selectedProfiles = new LinkedHashMap<>();
            List<Map<String, Object>> resourceProvenance = new ArrayList<>();
            appendPackageResourceProvenance(resourceProvenance, "metricSource", packageConfig.metricSourceResources());
            appendPackageResourceProvenance(resourceProvenance, "group", packageConfig.metricGroupResources());
            appendPackageResourceProvenance(resourceProvenance, "profile", packageConfig.metricProfileResources());
            if (!att.Version.PACKAGE_SCHEMA.equals(packageConfig.schemaVersion())) {
                // Pre-v2 Packages keep the historical global SUT Metrics registry. A v2
                // Package, including an explicit-empty or omitted inventory, never falls back.
                CatalogView legacy = globalCatalogView();
                for (Map.Entry<String, Map<String, Object>> entry : legacy.metricSources.entrySet())
                    if (admin || metricSourceReadable(entry.getValue(), principal, selectedSources))
                        selectedMetricSources.put(entry.getKey(), entry.getValue());
                selectedGroups.putAll(legacy.groups);
                for (Map.Entry<String, Map<String, Object>> entry : legacy.profiles.entrySet())
                    if (admin || profileReadable(entry.getValue(), principal, selectedMetricSources, selectedSources))
                        selectedProfiles.put(entry.getKey(), entry.getValue());
            } else if (packageConfig.hasMetricInventory()) {
                for (att.config.PackageConfig.PackageMetricResource resource : packageConfig.metricSourceResources().values()) {
                    Map<String, Object> raw = json.convertValue(resource.definition(), Map.class);
                    Map<String, Object> connection = object(raw.get("connection"), "Metric Source connection");
                    String kind = String.valueOf(connection.get("kind"));
                    String id = requiredText(connection, "id");
                    if ("DATA_SOURCE".equals(kind)) {
                        Map<String, Object> dataSource = selectedSources.get(id);
                        if (dataSource == null) throw new IllegalArgumentException("Metric Source references an unknown Data Source: " + id + ".");
                        if (!sourceAllowed(dataSource, principal, admin)) throw new ServerRuntime.NotFoundException();
                    } else if ("DBHELPER".equals(kind)) {
                        if (framework.dbHelper(id) == null)
                            throw new IllegalArgumentException("Metric Source references an unknown DBHelper in the selected Environment: " + id + ".");
                    } else if ("PACKAGE_TOOL".equals(kind)) {
                        if (framework.tool(id) == null)
                            throw new IllegalArgumentException("Metric Source references an unknown Package Tool in the selected Package: " + id + ".");
                    }
                    Map<String, Object> normalized = validateMetricSource(raw, selectedSources, false);
                    Map<String, Object> normalizedConnection = objectOrEmpty(normalized.get("connection"));
                    if ("DATA_SOURCE".equals(kind)) {
                        deriveConnectionRevision(normalizedConnection, "revision",
                                dataSourceRevision(selectedSources.get(id)), "Data Source");
                    } else {
                        deriveConnectionRevision(normalizedConnection, "runtimeConfigRevision", effectiveRevision,
                                "Runtime Config");
                        if ("PACKAGE_TOOL".equals(kind) && callContext != null)
                            deriveConnectionRevision(normalizedConnection, "packageRevision", callContext.packageRevision(), "Package");
                    }
                    normalized.put("connection", normalizedConnection);
                    putUnique(selectedMetricSources, normalized, "Metric Source");
                }
                for (att.config.PackageConfig.PackageMetricResource resource : packageConfig.metricGroupResources().values())
                    putUnique(selectedGroups, validateGroup(json.convertValue(resource.definition(), Map.class)), "Metric Group");
                for (att.config.PackageConfig.PackageMetricResource resource : packageConfig.metricProfileResources().values())
                    putUnique(selectedProfiles, validateProfile(json.convertValue(resource.definition(), Map.class),
                            selectedSources, selectedProfiles), "Metrics Profile");
                validateProfileGraph(selectedProfiles);
                validateProfileReferences(selectedMetricSources, selectedGroups, selectedProfiles);
                validateConfiguredCatalogReferences(selectedSources, selectedMetricSources, selectedGroups, selectedProfiles);
                validateConfiguredEnvironmentReferences(runtime.environments(), selectedMetricSources, selectedProfiles);
            }
            String packageDigest = packageConfig.digest();
            boolean packageOwned = att.Version.PACKAGE_SCHEMA.equals(packageConfig.schemaVersion());
            att.config.PackageConfig packageCheck = att.config.PackageConfig.load(root);
            String expectedManifest = expectedCurrentManifestDigest == null
                    ? packageDigest : expectedCurrentManifestDigest;
            if (!expectedManifest.equals(packageCheck.digest())
                    || !packageInventoryDigest(packageConfig, metricResourceOverridePath)
                    .equals(packageInventoryDigest(packageCheck, metricResourceOverridePath)))
                throw new IllegalArgumentException("The selected Package changed during SUT Metrics resolution.");
            byte[] currentRuntimeBytes = readRuntimeConfigBytes(selectedRuntimePath);
            att.config.FrameworkConfigLoader.SutMetricsRuntimeConfiguration currentRuntime = loader
                    .loadSutMetricsRuntimeConfiguration(selectedRuntimePath, selectedRuntimeRoot,
                            new String(currentRuntimeBytes, StandardCharsets.UTF_8));
            if (!effectiveRevision.equals(currentRuntime.effectiveRevision(selectedEnvironment)))
                throw new IllegalArgumentException("The selected Runtime Config changed during SUT Metrics resolution.");
            if (callContext == null && runtimeConfigSource != selectedRuntimeSource)
                throw new IllegalArgumentException("The selected Runtime Config changed during SUT Metrics resolution.");
            String packageRevision = callContext == null ? null : callContext.packageRevision();
            resourceProvenance.add(0, fields("kind", "package-catalog", "id", packageId,
                    "path", "package.yaml", "sha256", packageDigest,
                    "packageRevision", packageRevision, "runtimeConfigRevision", effectiveRevision,
                    "environment", selectedEnvironment));
            return new PackageCatalog(new CatalogView(selectedSources, selectedMetricSources, selectedGroups, selectedProfiles),
                    packageId, selectedEnvironment, packageDigest, packageRevision, effectiveRevision,
                    runtime.overallRevision(), packageOwned,
                    List.copyOf(resourceProvenance), List.copyOf(visibleDataSources));
        } catch (ServerRuntime.NotFoundException hidden) {
            throw hidden;
        } catch (Exception invalid) {
            if (invalid instanceof IllegalArgumentException argument) throw argument;
            throw new IllegalArgumentException("The selected Package SUT Metrics catalog could not be resolved.");
        }
    }

    private static void appendPackageResourceProvenance(List<Map<String, Object>> output, String kind,
            Map<String, att.config.PackageConfig.PackageMetricResource> resources) {
        for (att.config.PackageConfig.PackageMetricResource resource : resources.values())
            output.add(fields("kind", kind, "id", resource.id(), "path", resource.relativePath(),
                    "sha256", resource.digest()));
    }

    private static String packageInventoryDigest(att.config.PackageConfig config) {
        return packageInventoryDigest(config, null);
    }

    private static String packageInventoryDigest(att.config.PackageConfig config, String ignoredPath) {
        List<String> entries = new ArrayList<>();
        for (Map.Entry<String, att.config.PackageConfig.PackageMetricResource> entry : config.metricSourceResources().entrySet())
            if (!entry.getValue().relativePath().equals(ignoredPath))
                entries.add("source\u0000" + entry.getKey() + "\u0000" + entry.getValue().relativePath() + "\u0000" + entry.getValue().digest());
        for (Map.Entry<String, att.config.PackageConfig.PackageMetricResource> entry : config.metricGroupResources().entrySet())
            if (!entry.getValue().relativePath().equals(ignoredPath))
                entries.add("group\u0000" + entry.getKey() + "\u0000" + entry.getValue().relativePath() + "\u0000" + entry.getValue().digest());
        for (Map.Entry<String, att.config.PackageConfig.PackageMetricResource> entry : config.metricProfileResources().entrySet())
            if (!entry.getValue().relativePath().equals(ignoredPath))
                entries.add("profile\u0000" + entry.getKey() + "\u0000" + entry.getValue().relativePath() + "\u0000" + entry.getValue().digest());
        Collections.sort(entries);
        return sha256(String.join("\n", entries).getBytes(StandardCharsets.UTF_8));
    }

    private Map<String, Object> validateConfiguredSource(Map<String, Object> raw) {
        Map<String, Object> normalized = validateSource(raw, false);
        try {
            enforceAllowedPrometheusUri(URI.create(String.valueOf(normalized.get("url"))));
        } catch (IllegalArgumentException forbidden) {
            throw new SutMetricsConfigValidationException("config.sutMetrics.dataSources[].url",
                    "Data Source host is not permitted by the Server egress policy.");
        }
        Map<String, Object> tls = objectOrEmpty(normalized.get("tls"));
        requireConfiguredSecret(nullableText(tls.get("caSecretRef")),
                "config.sutMetrics.dataSources[].tls.caSecretRef");
        Map<String, Object> auth = objectOrEmpty(normalized.get("auth"));
        requireConfiguredSecret(nullableText(auth.get("secretRef")),
                "config.sutMetrics.dataSources[].auth.secretRef");
        return normalized;
    }

    private void requireConfiguredSecret(String reference, String field) {
        if (reference == null) return;
        String resolved;
        try { resolved = secretResolver.apply(reference); }
        catch (RuntimeException unavailable) {
            throw new SutMetricsConfigValidationException(field,
                    "The server secret reference is unavailable.");
        }
        if (resolved == null || resolved.isBlank())
            throw new SutMetricsConfigValidationException(field,
                    "The server secret reference is unavailable.");
    }

    private void validateConfiguredEnvironmentReferences(Map<String, att.config.FrameworkConfig> environments,
                                                         Map<String, Map<String, Object>> configuredMetricSources,
                                                         Map<String, Map<String, Object>> configuredProfiles) {
        Map<String, Set<String>> restrictedMetricSourceEnvironments = new LinkedHashMap<>();
        Set<String> unrestrictedMetricSources = new LinkedHashSet<>();
        for (Map<String, Object> profile : configuredProfiles.values()) {
            if (!"att-sut-metrics-profile/v2".equals(profile.get("schemaVersion"))) continue;
            Map<String, Object> allowed = objectOrEmpty(profile.get("allowedBindings"));
            List<String> declaredEnvironments = listOfStrings(allowed.get("environments"));
            Set<String> normalizedEnvironments = new LinkedHashSet<>();
            for (String environment : declaredEnvironments) {
                String normalized = environment.toLowerCase(Locale.ROOT);
                if (!environments.containsKey(normalized))
                    throw new SutMetricsConfigValidationException("config.sutMetrics.profiles[].allowedBindings.environments",
                            "Flat Profile references an unknown Runtime Config Environment.");
                normalizedEnvironments.add(normalized);
            }
            for (String sourceId : listOfStrings(profile.get("metricSourceIds"))) {
                if (declaredEnvironments.isEmpty()) unrestrictedMetricSources.add(sourceId);
                else restrictedMetricSourceEnvironments.computeIfAbsent(sourceId, ignored -> new LinkedHashSet<>())
                        .addAll(normalizedEnvironments);
            }
        }

        for (Map<String, Object> metricSource : configuredMetricSources.values()) {
            Map<String, Object> connection = objectOrEmpty(metricSource.get("connection"));
            if (!"DBHELPER".equals(connection.get("kind"))) continue;
            String id = String.valueOf(connection.get("id"));
            Set<String> requiredEnvironments = new LinkedHashSet<>(restrictedMetricSourceEnvironments.getOrDefault(idForMetricSource(metricSource), Set.of()));
            if (unrestrictedMetricSources.contains(idForMetricSource(metricSource))) requiredEnvironments.addAll(environments.keySet());
            if (requiredEnvironments.isEmpty()) {
                boolean configured = environments.values().stream().anyMatch(config -> config.dbHelper(id) != null);
                if (!configured) throw new SutMetricsConfigValidationException("config.sutMetrics.metricSources[].connection.id",
                        "Metric Source references an unknown DBHelper in every Runtime Config Environment.");
                continue;
            }
            for (String environment : requiredEnvironments) {
                att.config.FrameworkConfig config = environments.get(environment);
                if (config == null || config.dbHelper(id) == null)
                    throw new SutMetricsConfigValidationException("config.sutMetrics.metricSources[].connection.id",
                            "Metric Source DBHelper is not configured in an Environment allowed by its Flat Profile.");
            }
        }
    }

    private static String idForMetricSource(Map<String, Object> metricSource) {
        return String.valueOf(metricSource.get("id"));
    }

    private static boolean isCompositeProfile(Map<String, Object> raw) {
        return !"att-sut-metrics-profile/v2".equals(raw.get("schemaVersion"))
                && "composite".equals(String.valueOf(raw.getOrDefault("kind", "base")).toLowerCase(Locale.ROOT));
    }

    private static void deriveConnectionRevision(Map<String, Object> connection, String field,
                                                 String derived, String dependency) {
        Object supplied = connection.get(field);
        if (supplied != null && !derived.equals(supplied))
            throw new IllegalArgumentException("Metric Source " + dependency + " revision is stale; remove hand-entered revisions and reload the catalog.");
        connection.put(field, derived);
    }

    private static void putUnique(Map<String, Map<String, Object>> target, Map<String, Object> definition, String kind) {
        String id = String.valueOf(definition.get("id"));
        if (target.putIfAbsent(id, definition) != null)
            throw new IllegalArgumentException("SUT Metrics configuration contains a duplicate " + kind + " id.");
    }

    private void validateConfiguredCatalogReferences(Map<String, Map<String, Object>> configuredSources,
                                                     Map<String, Map<String, Object>> configuredMetricSources,
                                                     Map<String, Map<String, Object>> configuredGroups,
                                                     Map<String, Map<String, Object>> configuredProfiles) {
        Set<String> validSourceIds = new HashSet<>(configuredSources.keySet());
        Set<String> validMetricIds = new HashSet<>();
        for (Map<String, Object> source : configuredMetricSources.values()) {
            Map<String, Object> connection = objectOrEmpty(source.get("connection"));
            String kind = String.valueOf(connection.get("kind"));
            String id = String.valueOf(connection.get("id"));
            validSourceIds.add(switch (kind) {
                case "DATA_SOURCE" -> id;
                case "DBHELPER" -> "dbhelper:" + id;
                case "PACKAGE_TOOL" -> "package-tool:" + id;
                default -> "";
            });
            for (Map<String, Object> output : listOfMaps(objectOrEmpty(source.get("mapping")).get("outputs")))
                validMetricIds.add(String.valueOf(output.get("id")));
        }
        for (Map<String, Object> profile : configuredProfiles.values()) {
            if ("att-sut-metrics-profile/v2".equals(profile.get("schemaVersion"))) continue;
            for (Map<String, Object> metric : listOfMaps(profile.get("metrics")))
                validMetricIds.add(String.valueOf(metric.get("id")));
            for (Map<String, Object> include : listOfMaps(profile.get("includes"))) {
                String sourceId = nullableText(include.get("source"));
                if (sourceId != null && !configuredSources.containsKey(sourceId))
                    throw new IllegalArgumentException("Metrics Profile references an unknown Data Source: " + sourceId + ".");
            }
        }
        for (Map<String, Object> group : configuredGroups.values()) {
            Map<String, Object> match = objectOrEmpty(group.get("match"));
            for (String sourceId : listOfStrings(match.get("sourceIds")))
                if (!validSourceIds.contains(sourceId)) throw new IllegalArgumentException("Metric Group references an unknown source id: " + sourceId + ".");
            for (String metricId : listOfStrings(match.get("metricIds")))
                if (!validMetricIds.contains(metricId)) throw new IllegalArgumentException("Metric Group references an unknown metric id: " + metricId + ".");
        }
    }

    private String dataSourceRevision(Map<String, Object> source) {
        Object revision = source.get("revision");
        return revision instanceof String value ? value : sha256Json(source);
    }

    private Map<String, Object> catalogResponse(String schemaVersion, List<Map<String, Object>> items) {
        Map<String, Object> response = fields("schemaVersion", schemaVersion, "items", items);
        if (runtimeConfigSource != null && runtimeConfigSource.configPath != null)
            response.put("configuration", runtimeConfigStatus());
        return response;
    }

    private Map<String, Object> liveCatalogResponse(String schemaVersion,List<Map<String,Object>> items,
                                                     CatalogView liveCatalog) {
        Map<String,Object> response=fields("schemaVersion",schemaVersion,"items",items);
        boolean configured=!liveCatalog.sources.isEmpty()||!liveCatalog.metricSources.isEmpty()
                ||!liveCatalog.groups.isEmpty()||!liveCatalog.profiles.isEmpty();
        response.put("configuration",fields("origin","server.runtimeConfigPath","state","LIVE",
                "configured",configured));
        return response;
    }

    LiveConfiguredCatalog loadLiveConfiguredCatalog(Path configPath,Path runtimeRoot) throws Exception {
        RuntimeConfigSource source=checkedLiveConfigSource(configPath,runtimeRoot);
        byte[] bytes=readRuntimeConfigBytes(source.configPath);
        att.config.FrameworkConfigLoader.SutMetricsRuntimeConfiguration loaded=
                new att.config.FrameworkConfigLoader().loadSutMetricsRuntimeConfiguration(source.configPath,
                        source.root,new String(bytes,StandardCharsets.UTF_8));
        if (loaded.environments().isEmpty())
            throw new IllegalArgumentException("The configured Global Config has no Environment.");
        String environment=loaded.environments().values().iterator().next().environment();
        ConfiguredCatalog catalog=buildConfiguredCatalog(loaded);
        CatalogView view=new CatalogView(catalog.sources,catalog.metricSources,catalog.groups,catalog.profiles);
        return new LiveConfiguredCatalog(view,source.configPath,source.root,environment,loaded.configSha256());
    }

    void validateLiveConfiguredCatalog(LiveConfiguredCatalog observed) throws Exception {
        if (observed == null) throw new IllegalArgumentException("A live SUT Metrics catalog observation is required.");
        RuntimeConfigSource current=checkedLiveConfigSource(observed.configPath,observed.runtimeRoot);
        byte[] bytes=readRuntimeConfigBytes(current.configPath);
        if(!observed.configSha256.equals(sha256(bytes)))throw new LiveSourceChangedException();
    }

    private RuntimeConfigSource checkedLiveConfigSource(Path configPath,Path runtimeRoot) throws Exception {
        RuntimeConfigSource source=new RuntimeConfigSource(configPath,runtimeRoot);
        if(source.configPath==null||source.root==null||Files.isSymbolicLink(source.root)
                ||!Files.isDirectory(source.root,LinkOption.NOFOLLOW_LINKS)||!Files.isReadable(source.root)
                ||!Files.isExecutable(source.root)||Files.isSymbolicLink(source.configPath)
                ||!Files.isRegularFile(source.configPath,LinkOption.NOFOLLOW_LINKS)
                ||!Files.isReadable(source.configPath)||!source.configPath.startsWith(source.root)
                ||source.configPath.equals(source.root))
            throw new IllegalArgumentException("The configured Global Config is unavailable or outside its trusted root.");
        return source;
    }

    private Map<String, Object> runtimeConfigStatus() {
        Map<String, Object> status = fields("origin", "server.runtimeConfigPath",
                "state", runtimeConfigDiagnosticCode == null ? "ACTIVE" : "LAST_KNOWN_GOOD",
                "configured", activeSutMetricsConfigured,
                "revision", activeRuntimeConfigRevision);
        if (runtimeConfigDiagnosticCode != null) {
            status.put("diagnosticCode", runtimeConfigDiagnosticCode);
            String field = runtimeConfigDiagnosticField == null ? "config.sutMetrics" : runtimeConfigDiagnosticField;
            status.put("field", field);
            status.put("message", "The latest Runtime Config revision was rejected at " + field
                    + "; correct the field and validate again. The last validated SUT Metrics catalog remains active.");
        }
        return status;
    }

    private void requireCatalogWritable() {
        if (runtimeConfigSource != null && runtimeConfigSource.configPath != null) throw new ReadOnlyCatalogException();
    }

    static final class ReadOnlyCatalogException extends IllegalStateException {
        ReadOnlyCatalogException() { super("SUT Metrics definitions are read-only through this API and come from the selected Runtime Config source."); }
    }

    static final class LiveSourceChangedException extends RuntimeException {
        LiveSourceChangedException() { super("The configured Global Config changed during the live SUT Metrics operation."); }
    }

    Map<String, Object> listSources(String principal, boolean admin) {
        refreshConfiguredCatalog(false);
        synchronized (catalogLock) {
            return listSources(principal,admin,globalCatalogView(),false);
        }
    }

    Map<String,Object> listSources(String principal,boolean admin,Path configPath,Path runtimeRoot) throws Exception {
        return listSources(principal,admin,loadLiveConfiguredCatalog(configPath,runtimeRoot));
    }

    Map<String,Object> listSources(String principal,boolean admin,LiveConfiguredCatalog liveCatalog) {
        return listSources(principal,admin,liveCatalog.catalog,true);
    }

    private Map<String,Object> listSources(String principal,boolean admin,CatalogView catalog,boolean live) {
        List<Map<String,Object>> result=new ArrayList<>();
        for(Map<String,Object> source:catalog.sources.values())if(admin||sourceAllowed(source,principal))result.add(sourceView(source,admin));
        result.sort(Comparator.comparing(value->String.valueOf(value.get("id"))));
        return live?liveCatalogResponse("att-sut-metrics-sources/v1",result,catalog)
                :catalogResponse("att-sut-metrics-sources/v1",result);
    }

    Map<String, Object> listProfiles(String principal, boolean admin) {
        refreshConfiguredCatalog(false);
        synchronized (catalogLock) {
            return listProfiles(principal,admin,globalCatalogView(),false);
        }
    }

    Map<String,Object> listProfiles(String principal,boolean admin,Path configPath,Path runtimeRoot) throws Exception {
        return listProfiles(principal,admin,loadLiveConfiguredCatalog(configPath,runtimeRoot));
    }

    Map<String,Object> listProfiles(String principal,boolean admin,LiveConfiguredCatalog liveCatalog) {
        return listProfiles(principal,admin,liveCatalog.catalog,true);
    }

    private Map<String,Object> listProfiles(String principal,boolean admin,CatalogView catalog,boolean live) {
        List<Map<String,Object>> result=new ArrayList<>();
        for(Map<String,Object> profile:catalog.profiles.values())
            if(admin||profileReadable(profile,principal))result.add(profileView(profile,admin));
        result.sort(Comparator.comparing(value->String.valueOf(value.get("id"))));
        return live?liveCatalogResponse("att-sut-metrics-profiles/v1",result,catalog)
                :catalogResponse("att-sut-metrics-profiles/v1",result);
    }

    Map<String, Object> listMetricSources(String principal, boolean admin) {
        refreshConfiguredCatalog(false);
        synchronized (catalogLock) {
            return listMetricSources(principal,admin,globalCatalogView(),false);
        }
    }

    Map<String,Object> listMetricSources(String principal,boolean admin,Path configPath,Path runtimeRoot) throws Exception {
        return listMetricSources(principal,admin,loadLiveConfiguredCatalog(configPath,runtimeRoot));
    }

    Map<String,Object> listMetricSources(String principal,boolean admin,LiveConfiguredCatalog liveCatalog) {
        return listMetricSources(principal,admin,liveCatalog.catalog,true);
    }

    private Map<String,Object> listMetricSources(String principal,boolean admin,CatalogView catalog,boolean live) {
        List<Map<String,Object>> result=new ArrayList<>();
        for(Map<String,Object> source:catalog.metricSources.values())
            if(admin||metricSourceReadable(source,principal))result.add(metricSourceView(source,admin));
        result.sort(Comparator.comparing(value->String.valueOf(value.get("id"))));
        return live?liveCatalogResponse("att-sut-metrics-metric-sources/v1",result,catalog)
                :catalogResponse("att-sut-metrics-metric-sources/v1",result);
    }

    Map<String, Object> listGroups(String principal, boolean admin) {
        refreshConfiguredCatalog(false);
        synchronized (catalogLock) {
            return listGroups(admin,globalCatalogView(),false);
        }
    }

    Map<String,Object> listGroups(boolean admin,Path configPath,Path runtimeRoot) throws Exception {
        return listGroups(admin,loadLiveConfiguredCatalog(configPath,runtimeRoot));
    }

    Map<String,Object> listGroups(boolean admin,LiveConfiguredCatalog liveCatalog) {
        return listGroups(admin,liveCatalog.catalog,true);
    }

    private Map<String,Object> listGroups(boolean admin,CatalogView catalog,boolean live) {
        List<Map<String,Object>> result=new ArrayList<>();
        for(Map<String,Object> group:catalog.groups.values())result.add(groupView(group,admin));
        result.sort(Comparator.comparingInt((Map<String,Object> value)->((Number)value.get("order")).intValue())
                .thenComparing(value->String.valueOf(value.get("id"))));
        return live?liveCatalogResponse("att-sut-metrics-groups/v1",result,catalog)
                :catalogResponse("att-sut-metrics-groups/v1",result);
    }

    static List<Map<String, Object>> safeGroupMetadata(List<Map<String, Object>> groups) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> group : groups) result.add(groupView(group, false));
        result.sort(Comparator.comparingInt((Map<String, Object> value) -> ((Number) value.get("order")).intValue())
                .thenComparing(value -> String.valueOf(value.get("id"))));
        return result;
    }

    private static Map<String, Object> groupView(Map<String, Object> group, boolean admin) {
        if (admin) return new LinkedHashMap<>(group);
        return fields("schemaVersion", group.get("schemaVersion"), "id", group.get("id"),
                "title", group.get("title"), "order", group.get("order"),
                "groupBy", group.get("groupBy"), "display", group.get("display"));
    }

    Map<String, Object> upsertSource(Map<String, Object> submitted) throws Exception {
        requireCatalogWritable();
        Map<String, Object> source = validateSource(submitted, true);
        synchronized (catalogLock) {
            Map<String, Map<String, Object>> prior = sources;
            Map<String, Map<String, Object>> updated = deepMap(prior);
            if (!updated.containsKey(String.valueOf(source.get("id"))) && updated.size() >= MAX_SOURCES)
                throw new IllegalArgumentException("Data Source catalog exceeds 64 sources.");
            updated.put(String.valueOf(source.get("id")), source);
            sources = updated;
            try { saveCatalog(); clients.keySet().removeIf(key -> key.startsWith(source.get("id") + ":")); }
            catch (Exception failure) { sources = prior; throw failure; }
        }
        return sourceView(source, true);
    }

    Map<String, Object> upsertMetricSource(Map<String, Object> submitted) throws Exception {
        requireCatalogWritable();
        synchronized (catalogLock) {
            Map<String, Object> source = validateMetricSource(submitted);
            Map<String, Map<String, Object>> prior = metricSources;
            Map<String, Map<String, Object>> updated = deepMap(prior);
            if (!updated.containsKey(String.valueOf(source.get("id"))) && updated.size() >= MAX_SOURCES)
                throw new IllegalArgumentException("Metric Source catalog exceeds 64 entries.");
            updated.put(String.valueOf(source.get("id")), source);
            metricSources = updated;
            try { validateProfileReferences(); saveCatalog(); }
            catch (Exception failure) { metricSources = prior; throw failure; }
            return new LinkedHashMap<>(source);
        }
    }

    Map<String, Object> upsertGroup(Map<String, Object> submitted) throws Exception {
        requireCatalogWritable();
        synchronized (catalogLock) {
            Map<String, Object> group = validateGroup(submitted);
            Map<String, Map<String, Object>> prior = metricGroups;
            Map<String, Map<String, Object>> updated = deepMap(prior);
            if (!updated.containsKey(String.valueOf(group.get("id"))) && updated.size() >= MAX_PROFILES)
                throw new IllegalArgumentException("Metric Group catalog exceeds 256 entries.");
            updated.put(String.valueOf(group.get("id")), group);
            metricGroups = updated;
            try { validateProfileReferences(); saveCatalog(); }
            catch (Exception failure) { metricGroups = prior; throw failure; }
            return new LinkedHashMap<>(group);
        }
    }

    Map<String, Object> upsertProfile(Map<String, Object> submitted) throws Exception {
        requireCatalogWritable();
        synchronized (catalogLock) {
            Map<String, Object> profile = validateProfile(submitted);
            Map<String, Map<String, Object>> prior = profiles;
            Map<String, Map<String, Object>> updated = deepMap(prior);
            updated.put(String.valueOf(profile.get("id")), profile);
            profiles = updated;
            try { validateProfileGraph(); validateProfileReferences(); saveCatalog(); }
            catch (Exception failure) { profiles = prior; throw failure; }
            return profileView(profile, true);
        }
    }

    Map<String, Object> deleteSource(String id) throws Exception {
        requireCatalogWritable();
        synchronized (catalogLock) {
            if (!sources.containsKey(id)) throw new IllegalArgumentException("Data Source was not found.");
            for (Map<String, Object> profile : profiles.values()) if (profileReferencesSource(profile, id))
                throw new IllegalArgumentException("A Metrics Profile still references this Data Source.");
            for (Map<String, Object> source : metricSources.values()) {
                Map<String, Object> connection = objectOrEmpty(source.get("connection"));
                if ("DATA_SOURCE".equals(connection.get("kind")) && id.equals(connection.get("id")))
                    throw new IllegalArgumentException("A Metric Source still references this Data Source.");
            }
            Map<String, Map<String, Object>> prior = sources;
            Map<String, Map<String, Object>> updated = deepMap(prior); updated.remove(id); sources = updated;
            try { saveCatalog(); } catch (Exception failure) { sources = prior; throw failure; }
            clients.keySet().removeIf(key -> key.startsWith(id + ":"));
            return fields("deleted", Boolean.TRUE, "id", id);
        }
    }

    Map<String, Object> deleteMetricSource(String id) throws Exception {
        requireCatalogWritable();
        synchronized (catalogLock) {
            if (!metricSources.containsKey(id)) throw new IllegalArgumentException("Metric Source was not found.");
            for (Map<String, Object> profile : profiles.values())
                if (listOfStrings(profile.get("metricSourceIds")).contains(id))
                    throw new IllegalArgumentException("A Metrics Profile still references this Metric Source.");
            Map<String, Map<String, Object>> prior = metricSources;
            Map<String, Map<String, Object>> updated = deepMap(prior); updated.remove(id); metricSources = updated;
            try { saveCatalog(); } catch (Exception failure) { metricSources = prior; throw failure; }
            return fields("deleted", Boolean.TRUE, "id", id);
        }
    }

    Map<String, Object> deleteGroup(String id) throws Exception {
        requireCatalogWritable();
        synchronized (catalogLock) {
            if (!metricGroups.containsKey(id)) throw new IllegalArgumentException("Metric Group was not found.");
            for (Map<String, Object> profile : profiles.values())
                if (listOfStrings(profile.get("groupIds")).contains(id))
                    throw new IllegalArgumentException("A Metrics Profile still references this Metric Group.");
            Map<String, Map<String, Object>> prior = metricGroups;
            Map<String, Map<String, Object>> updated = deepMap(prior); updated.remove(id); metricGroups = updated;
            try { saveCatalog(); } catch (Exception failure) { metricGroups = prior; throw failure; }
            return fields("deleted", Boolean.TRUE, "id", id);
        }
    }

    Map<String, Object> deleteProfile(String id) throws Exception {
        requireCatalogWritable();
        synchronized (catalogLock) {
            if (!profiles.containsKey(id)) throw new IllegalArgumentException("Metrics Profile was not found.");
            for (Map<String, Object> profile : profiles.values()) if (!id.equals(profile.get("id")) && profileReferencesProfile(profile, id))
                throw new IllegalArgumentException("Another Metrics Profile still references this profile.");
            Map<String, Map<String, Object>> prior = profiles;
            Map<String, Map<String, Object>> updated = deepMap(prior); updated.remove(id); profiles = updated;
            try { saveCatalog(); } catch (Exception failure) { profiles = prior; throw failure; }
            return fields("deleted", Boolean.TRUE, "id", id);
        }
    }

    Map<String, Object> testSource(String id) throws Exception {
        return testSource(id, source(id));
    }

    Map<String, Object> testSource(String id, Path configPath, Path runtimeRoot) throws Exception {
        return testSource(id, loadLiveConfiguredCatalog(configPath, runtimeRoot));
    }

    Map<String, Object> testSource(String id, LiveConfiguredCatalog liveCatalog) throws Exception {
        validateLiveConfiguredCatalog(liveCatalog);
        return testSource(id, liveCatalog.catalog);
    }

    private Map<String, Object> testSource(String id, CatalogView catalog) throws Exception {
        return testSource(id,catalog.sources.get(id));
    }

    private Map<String, Object> testSource(String id, Map<String,Object> source) throws Exception {
        if (source == null) throw new IllegalArgumentException("Data Source not found: " + id + ".");
        Instant end = Instant.now(), start = end.minusSeconds(60);
        long began = System.nanoTime();
        String provider = String.valueOf(source.getOrDefault("provider", "PROMETHEUS"));
        String grafanaVersion = "";
        if ("GRAFANA".equals(provider)) grafanaVersion = verifyGrafanaVersion(source, false);
        queryRange(source, "up", start, end, Duration.ofSeconds(30), nullableText(source.get("defaultTenant")));
        return fields("ok", Boolean.TRUE, "sourceId", id, "testedAt", end.toString(),
                "latencyMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began),
                "provider", provider, "grafanaVersion", grafanaVersion,
                "message", "GRAFANA".equals(provider) ? "The configured Grafana data source query succeeded." : "Prometheus query_range responded successfully.");
    }

    Map<String, Object> resolveScenario(Map<String, Object> observability, String principal) {
        return resolveScenario(observability, principal, false);
    }

    Map<String, Object> resolveScenario(Map<String, Object> observability, String principal, boolean admin) {
        return resolveScenario(observability, principal, admin, null);
    }

    boolean scenarioRequiresBusinessCallContext(Map<String, Object> observability) {
        refreshConfiguredCatalog(false);
        Object rawCollections = observability == null ? null : observability.get("collections");
        if (!(rawCollections instanceof List<?> collectionList)) return false;
        synchronized (catalogLock) {
            for (Object rawBinding : collectionList) {
                if (!(rawBinding instanceof Map<?, ?> binding) || !(binding.get("profile") instanceof String profileId)) continue;
                if (profileRequiresBusinessCallContext(profiles.get(profileId))) return true;
            }
        }
        return false;
    }

    boolean scenarioRequiresBusinessCallContext(Map<String, Object> observability, Path packageRoot) {
        if (packageRoot == null) return scenarioRequiresBusinessCallContext(observability);
        try {
            att.config.PackageConfig packageConfig = att.config.PackageConfig.load(packageRoot);
            if (!packageConfig.present() || att.Version.PACKAGE_SCHEMA_V1.equals(packageConfig.schemaVersion()))
                return scenarioRequiresBusinessCallContext(observability);
            Object rawCollections = observability == null ? null : observability.get("collections");
            if (!(rawCollections instanceof List<?> collectionList)) return false;
            for (Object rawBinding : collectionList) {
                if (!(rawBinding instanceof Map<?, ?> binding) || !(binding.get("profile") instanceof String profileId)) continue;
                att.config.PackageConfig.PackageMetricResource profileResource = packageConfig.metricProfileResources().get(profileId);
                if (profileResource == null) continue;
                Map<String, Object> profile = profileResource.definition();
                for (String sourceId : listOfStrings(profile.get("metricSourceIds"))) {
                    att.config.PackageConfig.PackageMetricResource sourceResource = packageConfig.metricSourceResources().get(sourceId);
                    if (sourceResource == null) continue;
                    String kind = String.valueOf(objectOrEmpty(sourceResource.definition().get("connection")).get("kind"));
                    if (Set.of("DBHELPER", "PACKAGE_TOOL").contains(kind)) return true;
                }
            }
            return false;
        } catch (java.io.IOException invalidPackage) {
            throw new IllegalArgumentException("The selected Package SUT Metrics inventory is invalid.");
        }
    }

    private boolean profileRequiresBusinessCallContext(Map<String, Object> profile) {
        if (profile == null) return false;
        if ("att-sut-metrics-profile/v2".equals(profile.get("schemaVersion")))
            return listOfStrings(profile.get("metricSourceIds")).stream().map(metricSources::get)
                    .filter(java.util.Objects::nonNull).map(source -> objectOrEmpty(source.get("connection")))
                    .anyMatch(connection -> Set.of("DBHELPER", "PACKAGE_TOOL").contains(connection.get("kind")));
        if ("base".equals(profile.get("kind")))
            return listOfMaps(profile.get("metrics")).stream().anyMatch(metric -> metric.containsKey("call"));
        for (Map<String, Object> include : listOfMaps(profile.get("includes")))
            if (profileRequiresBusinessCallContext(profiles.get(String.valueOf(include.get("profile"))))) return true;
        return false;
    }

    Map<String, Object> resolveScenario(Map<String, Object> observability, String principal, boolean admin,
                                        BusinessCallContext callContext) {
        refreshConfiguredCatalog(false);
        CatalogView activeCatalog = globalCatalogView();
        PackageCatalog packageCatalog = null;
        if (callContext != null && callContext.packageRoot() != null) {
            try {
                att.config.PackageConfig packageConfig = att.config.PackageConfig.load(callContext.packageRoot());
                boolean legacyPackage = !packageConfig.present()
                        || att.Version.PACKAGE_SCHEMA_V1.equals(packageConfig.schemaVersion());
                if (!legacyPackage) {
                    packageCatalog = buildPackageCatalog(callContext.packageRoot(), callContext.packageId(),
                            callContext.environment(), principal, admin, callContext);
                    activeCatalog = packageCatalog.view;
                }
            } catch (java.io.IOException invalidPackage) {
                throw new IllegalArgumentException("The selected Package SUT Metrics inventory is invalid.");
            }
        }
        return resolveScenarioWithCatalog(observability, principal, admin, callContext, activeCatalog, packageCatalog);
    }

    private Map<String, Object> resolveScenarioWithCatalog(Map<String, Object> observability, String principal,
            boolean admin, BusinessCallContext callContext, CatalogView activeCatalog, PackageCatalog packageCatalog) {
        if (observability == null) return null;
        if (!OBSERVABILITY_SCHEMA.equals(observability.get("schemaVersion")))
            throw new IllegalArgumentException("observability.schemaVersion must be " + OBSERVABILITY_SCHEMA + ".");
        rejectUnknown(observability, Set.of("schemaVersion", "collections", "collection", "livePreview", "thresholds"), "observability");
        Object rawCollections = observability.get("collections");
        if (!(rawCollections instanceof List<?> collectionList) || collectionList.isEmpty() || collectionList.size() > 16)
            throw new IllegalArgumentException("observability.collections must contain 1 to 16 profile bindings.");
        Map<String, Object> collection = object(observability.get("collection"), "observability.collection");
        Map<String, Object> live = objectOrEmpty(observability.get("livePreview"));
        validateCollectionOptions(collection);
        validateLiveOptions(live);
        List<Map<String, Object>> expanded = new ArrayList<>();
        List<Map<String, Object>> provenance = new ArrayList<>();
        Map<String, Map<String, Object>> pinnedSources = new LinkedHashMap<>();
        Set<String> duplicateTargetMetric = new HashSet<>();
        Set<String> targets = new LinkedHashSet<>();
        Set<String> metricIds = new LinkedHashSet<>();
        Map<String, Set<String>> sourceTargets = new LinkedHashMap<>();
        Map<String, Set<String>> sourceMetrics = new LinkedHashMap<>();
        int bindingIndex = 0;
        Set<String> bindingIds = new HashSet<>(), explicitBindingIds = new HashSet<>();
        boolean hasBusinessCalls = false;
        List<Map<String, Object>> resolvedFlatProfiles = new ArrayList<>();
        Map<String, Map<String, Object>> resolvedMetricSources = new LinkedHashMap<>();
        Map<String, Map<String, Object>> resolvedGroups = new LinkedHashMap<>();
        Boolean resolvingFlatProfiles = null;
        synchronized (catalogLock) {
            for (Object rawBinding : collectionList) {
                Map<String, Object> binding = object(rawBinding, "observability.collections[" + bindingIndex + "]");
                rejectUnknown(binding, Set.of("id", "profile", "source", "tenant", "targets", "parameters", "targetIds", "scope", "workloadId"), "profile binding");
                String profileId = requiredText(binding, "profile");
                String bindingId = binding.containsKey("id") ? requiredText(binding, "id") : profileId;
                boolean explicitBindingId = binding.containsKey("id");
                if (!ID.matcher(bindingId).matches()) throw new IllegalArgumentException("Profile binding id is invalid.");
                if (!bindingIds.add(bindingId) && (explicitBindingId || explicitBindingIds.contains(bindingId)))
                    throw new IllegalArgumentException("Profile binding ids must be unique when explicitly supplied.");
                if (explicitBindingId) explicitBindingIds.add(bindingId);
                Set<String> selected = stringSet(binding.get("targetIds"), "targetIds");
                Map<String, Object> selectedProfile = activeCatalog.profiles.get(profileId);
                boolean flatProfile = selectedProfile != null
                        && "att-sut-metrics-profile/v2".equals(selectedProfile.get("schemaVersion"));
                if (resolvingFlatProfiles != null && resolvingFlatProfiles.booleanValue() != flatProfile)
                    throw new IllegalArgumentException("A LOAD observability snapshot cannot mix flat v2 and legacy v1 Profiles.");
                resolvingFlatProfiles = flatProfile;
                if (flatProfile) {
                    resolvedFlatProfiles.add(selectedProfile);
                    for (String sourceId : listOfStrings(selectedProfile.get("metricSourceIds")))
                        resolvedMetricSources.put(sourceId, activeCatalog.metricSources.get(sourceId));
                    for (String groupId : listOfStrings(selectedProfile.get("groupIds")))
                        resolvedGroups.put(groupId, activeCatalog.groups.get(groupId));
                }
                int before = expanded.size();
                expand(profileId, binding, bindingId, profileId, expanded, provenance, principal, admin, selected,
                        callContext, activeCatalog);
                if (expanded.size() == before) throw new IllegalArgumentException("Profile binding " + profileId + " resolved to no metrics or targets.");
                bindingIndex++;
            }
            for (Map<String, Object> query : expanded) {
                String sourceId = String.valueOf(query.get("sourceId"));
                if ("business-call".equals(query.get("observationType"))) {
                    hasBusinessCalls = true;
                } else {
                    Map<String, Object> source = activeCatalog.sources.get(sourceId);
                    if (source == null) throw new IllegalArgumentException("Data Source not found: " + sourceId + ".");
                    pinnedSources.putIfAbsent(sourceId, ServerRuntime.JSON.convertValue(source, Map.class));
                }
            }
        }
        for (Map<String, Object> query : expanded) {
            String sourceId = String.valueOf(query.get("sourceId"));
            String profilePath = String.valueOf(query.get("profilePath"));
            String targetId = String.valueOf(query.get("targetId"));
            String subjectKey = String.valueOf(query.getOrDefault("subjectKey", targetId));
            String targetKey = sourceId + "\u0000" + subjectKey;
            String metricId = String.valueOf(query.get("metricId"));
            if (!duplicateTargetMetric.add(targetKey + "\u0000" + metricId))
                throw new IllegalArgumentException("Duplicate metric id " + metricId + " resolves within target " + targetId + ".");
            targets.add(sourceId + "\u0000" + subjectKey);
            metricIds.add(sourceId + "\u0000" + profilePath + "\u0000" + metricId);
            if ("business-call".equals(query.get("observationType"))) continue;
            sourceTargets.computeIfAbsent(sourceId, ignored -> new LinkedHashSet<>()).add(targetId);
            sourceMetrics.computeIfAbsent(sourceId, ignored -> new LinkedHashSet<>()).add(profilePath + "\u0000" + metricId);
        }
        if (expanded.size() > MAX_EXPANDED_QUERIES || targets.size() > MAX_EXPANDED_TARGETS || metricIds.size() > MAX_EXPANDED_METRICS)
            throw new IllegalArgumentException("Resolved Metrics Profile exceeds the 64 metrics, 64 targets, or 256 query budget.");
        long businessCallCount = expanded.stream().filter(query -> "business-call".equals(query.get("observationType")))
                .map(query -> String.valueOf(query.getOrDefault("callGroupId", query.get("id"))))
                .distinct().count();
        if (businessCallCount > MAX_BUSINESS_CALLS_PER_JOB)
            throw new IllegalArgumentException("Resolved Metrics Profile exceeds the " + MAX_BUSINESS_CALLS_PER_JOB
                    + " business-call per-Job limit.");
        for (String sourceId : pinnedSources.keySet()) {
            Map<String, Object> source = pinnedSources.get(sourceId);
            if (sourceTargets.getOrDefault(sourceId, Set.of()).size() > sourceInt(source, "maxTargets"))
                throw new IllegalArgumentException("Resolved profile exceeds the Data Source target limit.");
            if (sourceMetrics.getOrDefault(sourceId, Set.of()).size() > sourceInt(source, "maxMetrics"))
                throw new IllegalArgumentException("Resolved profile exceeds the Data Source metric limit.");
        }
        long before = durationSeconds(String.valueOf(collection.containsKey("before") ? collection.get("before") : "5m"), "observability.collection.before");
        long after = durationSeconds(String.valueOf(collection.containsKey("after") ? collection.get("after") : "2m"), "observability.collection.after");
        Set<String> metricSteps = expanded.stream().map(query -> nullableText(query.get("step")))
                .filter(java.util.Objects::nonNull).collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        if (metricSteps.size() > 1) throw new IllegalArgumentException("A flat Profile may resolve only one Prometheus step per LOAD snapshot.");
        String requiredStep = metricSteps.isEmpty() ? null : metricSteps.iterator().next();
        String step = String.valueOf(collection.getOrDefault("step", requiredStep == null ? "30s" : requiredStep));
        if (requiredStep != null && !step.equals(requiredStep))
            throw new IllegalArgumentException("observability.collection.step must match the step pinned by each flat Metric Source.");
        long stepSeconds = durationSeconds(step, "observability.collection.step");
        if (stepSeconds < 15 || stepSeconds > 300) throw new IllegalArgumentException("observability.collection.step must be between 15s and 5m.");
        Map<String, Object> safeCollection = fields("mode", "post-run", "step", step, "before", before + "s", "after", after + "s");
        Map<String, Object> safeLive = fields("enabled", live.getOrDefault("enabled", Boolean.TRUE),
                "refreshInterval", String.valueOf(live.getOrDefault("refreshInterval", "30s")),
                "defaultRange", String.valueOf(live.getOrDefault("defaultRange", "15m")));
        List<Map<String, Object>> thresholdRules = normalizeThresholdRules(observability.get("thresholds"), expanded);
        String snapshotDigest;
        Map<String, Object> execution = packageCatalog != null
                ? fields("packageId", packageCatalog.packageId, "environment", packageCatalog.environment,
                        "packageRevision", packageCatalog.packageRevision,
                        "runtimeConfigRevision", packageCatalog.runtimeConfigRevision,
                        "manifestDigest", packageCatalog.manifestDigest)
                : hasBusinessCalls && callContext != null
                ? fields("packageId", callContext.packageId(), "environment", callContext.environment(),
                        "packageRevision", callContext.packageRevision(), "runtimeConfigRevision", callContext.runtimeConfigRevision())
                : Map.of();
        Map<String, Object> nativeProfile = resolvedFlatProfiles.isEmpty() ? Map.of() : nativeProfileSummary(resolvedFlatProfiles);
        List<Map<String, Object>> nativeGroups = resolvedGroups.values().stream().filter(java.util.Objects::nonNull).toList();
        List<Map<String, Object>> nativeSources = resolvedMetricSources.values().stream().filter(java.util.Objects::nonNull).toList();
        Map<String, Object> snapshotBudgets = fields("metrics", expanded.size(),
                "targets", targets.size(), "maxWindowSeconds", MAX_COLLECTION_WINDOW_SECONDS,
                "maxBusinessCalls", MAX_BUSINESS_CALLS_PER_JOB,
                "maxBusinessCallTotalMillis", MAX_BUSINESS_CALL_TOTAL_MILLIS,
                "maxBusinessCallMillis", MAX_BUSINESS_CALL_MILLIS);
        if (!resolvedFlatProfiles.isEmpty()) {
            Map<String, Object> flatBudgets = effectiveFlatProfileBudgets(resolvedFlatProfiles);
            long fetchCount = logicalFetchCount(expanded, safeCollection);
            long maxFetches = ((Number) flatBudgets.get("maxFetches")).longValue();
            long maxObservations = ((Number) flatBudgets.get("maxObservations")).longValue();
            if (fetchCount > maxFetches)
                throw new IllegalArgumentException("Resolved Metrics Profile exceeds its " + maxFetches + " logical-fetch budget.");
            if (expanded.size() > maxObservations)
                throw new IllegalArgumentException("Resolved Metrics Profile exceeds its " + maxObservations + " observation budget.");
            snapshotBudgets.putAll(flatBudgets);
        }
        if (packageCatalog != null) provenance.addAll(packageCatalog.resourceProvenance);
        try { snapshotDigest = sha256(json.writeValueAsBytes(fields("queries", expanded, "sources", pinnedSources,
                "execution", execution, "collection", safeCollection, "livePreview", safeLive, "thresholds", thresholdRules,
                "nativeProfile", nativeProfile, "nativeMetricSources", nativeSources, "groups", nativeGroups,
                "budgets", snapshotBudgets))); }
        catch (Exception impossible) { throw new IllegalStateException("Could not canonicalize SUT Metrics snapshot.", impossible); }
        Map<String, Object> legacySnapshot = fields("schemaVersion", LEGACY_SNAPSHOT_SCHEMA, "snapshotId", snapshotDigest,
                "createdAt", Instant.now().toString(), "collection", safeCollection, "livePreview", safeLive,
                "provenance", provenance, "queries", expanded, "sources", pinnedSources, "execution", execution, "thresholds", thresholdRules,
                "budgets", snapshotBudgets,
                "nativeProfile", nativeProfile, "nativeMetricSources", nativeSources, "groups", nativeGroups);
        return SutMetricsContractMigration.upgradeSnapshot(legacySnapshot);
    }

    private static Map<String, Object> effectiveFlatProfileBudgets(List<Map<String, Object>> profiles) {
        long maxFetches = MAX_EXPANDED_QUERIES;
        long maxObservations = MAX_PROFILE_OBSERVATIONS;
        long maxArtifactBytes = MAX_JOB_COLLECTION_BYTES;
        for (Map<String, Object> profile : profiles) {
            Map<String, Object> limits = objectOrEmpty(profile.get("budgets"));
            maxFetches = minimumProfileLimit(limits, "maxFetches", maxFetches, MAX_EXPANDED_QUERIES);
            maxObservations = minimumProfileLimit(limits, "maxObservations", maxObservations, MAX_PROFILE_OBSERVATIONS);
            maxArtifactBytes = minimumProfileLimit(limits, "maxArtifactBytes", maxArtifactBytes, MAX_JOB_COLLECTION_BYTES);
        }
        return fields("maxFetches", maxFetches, "maxObservations", maxObservations, "maxArtifactBytes", maxArtifactBytes);
    }

    private static long minimumProfileLimit(Map<String, Object> limits, String field, long current, long hardMaximum) {
        Object raw = limits.get(field);
        if (raw == null) return current;
        if (!(raw instanceof Number number) || number.longValue() < 1)
            throw new IllegalArgumentException("Metrics Profile budget " + field + " must be a positive integer.");
        return Math.min(current, Math.min(number.longValue(), hardMaximum));
    }

    private static long logicalFetchCount(List<Map<String, Object>> queries, Map<String, Object> collection) {
        Set<String> fetches = new LinkedHashSet<>();
        for (Map<String, Object> query : queries) {
            String fetchId = nullableText(query.get("fetchId"));
            if (fetchId == null) fetchId = SutMetricsContractMigration.effectiveFetchId(query, collection);
            fetches.add(fetchId);
        }
        return fetches.size();
    }

    private static long profileBudget(Map<String, Object> snapshot, String field, long fallback) {
        Object configured = objectOrEmpty(snapshot.get("budgets")).get(field);
        if (!(configured instanceof Number number) || number.longValue() < 1) return fallback;
        long hardMaximum = switch (field) {
            case "maxFetches" -> MAX_EXPANDED_QUERIES;
            case "maxObservations" -> MAX_PROFILE_OBSERVATIONS;
            case "maxArtifactBytes" -> MAX_JOB_COLLECTION_BYTES;
            default -> fallback;
        };
        return Math.min(number.longValue(), hardMaximum);
    }

    private static long artifactByteBudget(Map<String, Object> snapshot) {
        return profileBudget(snapshot, "maxArtifactBytes", MAX_JOB_COLLECTION_BYTES);
    }

    private static long metricSourceLimit(Map<String, Object> snapshot, Map<String, Object> query,
                                          String field, long fallback) {
        String metricSourceId = nullableText(query.get("metricSourceId"));
        if (metricSourceId == null) return fallback;
        Map<String, Object> source = listOfMaps(snapshot.get("metricSources")).stream()
                .filter(candidate -> metricSourceId.equals(candidate.get("id"))).findFirst().orElse(Map.of());
        Object configured = objectOrEmpty(source.get("limits")).get(field);
        if (!(configured instanceof Number number) || number.longValue() < 1) return fallback;
        long hardMaximum = switch (field) {
            case "maxRows" -> MAX_BUSINESS_RESULT_ROWS;
            case "maxSeries" -> MAX_LABELLED_VALUES;
            case "maxSamples" -> MAX_JOB_SAMPLES;
            case "maxArtifactBytes" -> MAX_JOB_COLLECTION_BYTES;
            default -> fallback;
        };
        return Math.min(number.longValue(), hardMaximum);
    }

    private static void ensureMetricSourceArtifactBudget(Map<String, Object> snapshot,
                                                         Map<String, Object> query,
                                                         long existingBytes, long additionalBytes) {
        long maximum = metricSourceLimit(snapshot, query, "maxArtifactBytes", MAX_JOB_COLLECTION_BYTES);
        if (additionalBytes > maximum || existingBytes > maximum - additionalBytes)
            throw new CollectionBudgetExceededException("The pinned Metric Source artifact budget was exceeded.");
    }

    private static void ensureMetricSourceSampleBudget(Map<String, Object> snapshot,
                                                       Map<String, Object> query,
                                                       long existingSamples, long additionalSamples) {
        long maximum = metricSourceLimit(snapshot, query, "maxSamples", MAX_JOB_SAMPLES);
        if (additionalSamples > maximum || existingSamples > maximum - additionalSamples)
            throw new CollectionBudgetExceededException("The pinned Metric Source sample budget was exceeded.");
    }

    private static void ensureMetricSourceSeriesBudget(Map<String, Object> snapshot,
                                                       Map<String, Object> query,
                                                       long existingSeries, long additionalSeries) {
        long maximum = metricSourceLimit(snapshot, query, "maxSeries", MAX_LABELLED_VALUES);
        if (additionalSeries > maximum || existingSeries > maximum - additionalSeries)
            throw new CollectionBudgetExceededException("The pinned Metric Source series budget was exceeded.");
    }

    private static String metricSourceId(Map<String, Object> query) {
        return nullableText(query.get("metricSourceId"));
    }

    private static long fileEntryMetricSamples(Map<String, Object> entry) {
        if (entry.get("valueCount") instanceof Number valueCount) return Math.max(0, valueCount.longValue());
        if (entry.get("sampleCount") instanceof Number sampleCount) return Math.max(0, sampleCount.longValue());
        return 0;
    }

    private static long fileEntryMetricSeries(Map<String, Object> entry) {
        if (entry.get("seriesCount") instanceof Number seriesCount && seriesCount.longValue() > 0)
            return seriesCount.longValue();
        if (entry.get("valueCount") instanceof Number valueCount) return Math.max(0, valueCount.longValue());
        return 0;
    }

    private static long nonNegativeLong(Object value) {
        return value instanceof Number number ? Math.max(0, number.longValue()) : 0L;
    }

    private static long sidecarObservationCount(Map<String, Object> sidecar) {
        return Math.max(1, listOfMaps(sidecar.get("normalizedObservationsV2")).size());
    }

    private static void ensureObservationBudget(Map<String, Object> snapshot, long existing, long additional) {
        long maximum = profileBudget(snapshot, "maxObservations", Long.MAX_VALUE);
        if (additional < 0 || existing > maximum - additional)
            throw new CollectionBudgetExceededException("The pinned Profile observation budget was exceeded.");
    }

    private static long manifestObservationCount(List<Map<String, Object>> files) {
        long count = 0;
        for (Map<String, Object> file : files) {
            Object configured = file.get("observationCount");
            if (configured instanceof Number number && number.longValue() >= 0) {
                count += number.longValue();
            } else {
                long observations = file.get("valueCount") instanceof Number values ? values.longValue()
                        : file.get("seriesCount") instanceof Number series ? series.longValue() : 0L;
                count += Math.max(1L, observations);
            }
        }
        return count;
    }

    private List<Map<String, Object>> normalizeThresholdRules(Object raw, List<Map<String, Object>> queries) {
        if (raw == null) return List.of();
        if (!(raw instanceof List<?> rules) || rules.isEmpty() || rules.size() > MAX_THRESHOLD_RULES)
            throw new IllegalArgumentException("observability.thresholds must contain 1 to " + MAX_THRESHOLD_RULES + " rules.");
        List<Map<String, Object>> normalized = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        int subjects = 0;
        for (int index = 0; index < rules.size(); index++) {
            Map<String, Object> rule = object(rules.get(index), "observability.thresholds[" + index + "]");
            rejectUnknown(rule, Set.of("id", "profile", "metric", "max", "reduction", "operator", "value", "unit",
                    "window", "targets", "subjects", "minimumCoverage", "onInsufficientData", "required"), "SUT threshold rule");
            String id = requiredText(rule, "id");
            if (!ID.matcher(id).matches() || !ids.add(id)) throw new IllegalArgumentException("SUT threshold ids must be valid and unique.");
            String metricId = requiredText(rule, "metric");
            String selectedProfile = nullableText(rule.get("profile"));
            boolean selectedBindingAlias = selectedProfile != null && queries.stream()
                    .anyMatch(query -> selectedProfile.equals(query.get("bindingId")));
            List<Map<String, Object>> matches = new ArrayList<>();
            for (Map<String, Object> query : queries) {
                if (!metricId.equals(query.get("metricId"))) continue;
                if (selectedProfile != null && (selectedBindingAlias
                        ? !selectedProfile.equals(query.get("bindingId"))
                        : !selectedProfile.equals(query.get("profilePath"))
                        && !selectedProfile.equals(query.get("profile")))) continue;
                matches.add(query);
            }
            if (matches.isEmpty()) throw new IllegalArgumentException("SUT threshold " + id + " refers to an unknown profile or metric.");
            Object rawTargets = rule.getOrDefault("targets", "all");
            if (!(rawTargets instanceof String targetMode) || !"all".equals(targetMode))
                throw new IllegalArgumentException("SUT threshold targets accepts all; use subjects for explicit business Workload selection.");
            boolean allBusinessCalls = matches.stream().allMatch(query -> "business-call".equals(query.get("observationType")));
            List<Map<String, Object>> selectedSubjects = normalizeThresholdSubjects(rule.get("subjects"));
            if (rule.containsKey("subjects") && !allBusinessCalls)
                throw new IllegalArgumentException("SUT threshold subjects can select Job/Workload/mix identities for business metrics only.");
            if (selectedSubjects != null) {
                for (Map<String, Object> selector : selectedSubjects) {
                    long resolved = matches.stream().filter(query -> thresholdSubjectMatches(selector, query)).count();
                    if (resolved != 1L)
                        throw new IllegalArgumentException("SUT threshold subject does not resolve to exactly one immutable Job/Workload/mix identity.");
                }
                matches = matches.stream().filter(query -> selectedSubjects.stream()
                        .anyMatch(selector -> thresholdSubjectMatches(selector, query))).toList();
            }
            Set<String> profilePaths = new LinkedHashSet<>(), kinds = new LinkedHashSet<>(), units = new LinkedHashSet<>();
            Set<String> observationTypes = new LinkedHashSet<>(), samplings = new LinkedHashSet<>();
            Set<String> bindingAliases = new LinkedHashSet<>();
            List<String> queryIds = new ArrayList<>();
            for (Map<String, Object> query : matches) {
                profilePaths.add(String.valueOf(query.get("profilePath")));
                kinds.add(String.valueOf(query.get("kind")));
                units.add(String.valueOf(query.get("unit")));
                observationTypes.add(String.valueOf(query.getOrDefault("observationType", "prometheus")));
                if (query.get("sampling") != null) samplings.add(String.valueOf(query.get("sampling")));
                bindingAliases.add(String.valueOf(query.get("bindingId")));
                queryIds.add(String.valueOf(query.get("id")));
            }
            if (profilePaths.size() > 1 || bindingAliases.size() > 1 && !selectedBindingAlias)
                throw new IllegalArgumentException("SUT threshold " + id + " is ambiguous; select an effective profile binding or profile path.");
            if (observationTypes.size() != 1 || samplings.size() > 1)
                throw new IllegalArgumentException("SUT threshold " + id + " must select one observation type and sampling mode.");
            boolean businessCall = observationTypes.contains("business-call");
            Set<String> allowedKinds = businessCall ? Set.of("gauge", "rate", "counter") : Set.of("gauge", "rate");
            if (kinds.size() != 1 || !allowedKinds.contains(kinds.iterator().next()))
                throw new IllegalArgumentException("SUT threshold " + id + " supports numeric gauge/rate series and numeric business counters.");
            if (units.size() != 1) throw new IllegalArgumentException("SUT threshold " + id + " resolves to metrics with different units.");
            String metricUnit = units.iterator().next();
            if (rule.containsKey("unit") && !metricUnit.equals(requiredText(rule, "unit")))
                throw new IllegalArgumentException("SUT threshold " + id + " unit must match the selected metric unit.");
            boolean shorthand = rule.containsKey("max");
            boolean explicit = rule.containsKey("reduction") || rule.containsKey("operator") || rule.containsKey("value");
            if (shorthand == explicit) throw new IllegalArgumentException("SUT threshold " + id + " must use max shorthand or one canonical reduction/operator/value rule.");
            if (shorthand && rule.keySet().stream().anyMatch(key -> Set.of("reduction", "operator", "value").contains(key)))
                throw new IllegalArgumentException("SUT threshold " + id + " cannot mix max shorthand with canonical rule fields.");
            String reduction = shorthand ? "max" : String.valueOf(rule.get("reduction"));
            String operator = shorthand ? "<=" : String.valueOf(rule.get("operator"));
            Object rawValue = shorthand ? rule.get("max") : rule.get("value");
            if (!"max".equals(reduction) || !"<=".equals(operator))
                throw new IllegalArgumentException("SUT threshold " + id + " supports only reduction max with operator <=.");
            if (!(rawValue instanceof Number number) || !Double.isFinite(number.doubleValue()))
                throw new IllegalArgumentException("SUT threshold " + id + " value must be a finite number.");
            String expectedWindow = businessCall && samplings.contains("afterDrain") ? "afterDrain" : "steady";
            Object rawWindow = rule.getOrDefault("window", expectedWindow);
            if (!(rawWindow instanceof String window) || !Set.of("steady", "afterDrain").contains(window)
                    || !window.equals(expectedWindow))
                throw new IllegalArgumentException("SUT threshold " + id + " window must match the selected observation mode.");
            String targets = selectedSubjects == null ? "all" : "selected";
            Object rawCoverage = rule.getOrDefault("minimumCoverage", 0.95d);
            Number coverage = rawCoverage instanceof Number coverageNumber ? coverageNumber : null;
            if (businessCall && rule.containsKey("minimumCoverage"))
                throw new IllegalArgumentException("SUT business-call thresholds do not use series minimumCoverage.");
            if (!businessCall && (coverage == null || !Double.isFinite(coverage.doubleValue())
                    || coverage.doubleValue() <= 0.0d || coverage.doubleValue() > 1.0d))
                throw new IllegalArgumentException("SUT threshold " + id + " minimumCoverage must be greater than 0 and at most 1.");
            Object rawInsufficient = rule.getOrDefault("onInsufficientData", "NOT_EVALUATED");
            if (!(rawInsufficient instanceof String insufficient) || !"NOT_EVALUATED".equals(insufficient))
                throw new IllegalArgumentException("SUT threshold " + id + " onInsufficientData must be NOT_EVALUATED.");
            Object rawRequired = rule.getOrDefault("required", Boolean.TRUE);
            if (!(rawRequired instanceof Boolean required))
                throw new IllegalArgumentException("SUT threshold " + id + " required must be a boolean.");
            subjects += queryIds.size();
            if (subjects > MAX_THRESHOLD_SUBJECTS)
                throw new IllegalArgumentException("SUT threshold target expansion exceeds the " + MAX_THRESHOLD_SUBJECTS + " subject budget.");
            String profilePath = profilePaths.iterator().next();
            Map<String, Object> normalizedRule = fields("id", id, "profile", selectedProfile == null ? profilePath : selectedProfile,
                    "bindingId", bindingAliases.size() == 1 ? bindingAliases.iterator().next() : null,
                    "profilePath", profilePath, "metricId", metricId, "metricName", matches.get(0).get("title"),
                    "unit", metricUnit, "kind", kinds.iterator().next(), "reduction", reduction,
                    "operator", operator, "value", number.doubleValue(), "window", window, "targets", targets,
                    "onInsufficientData", insufficient, "required", required, "queryIds", queryIds);
            if (selectedSubjects != null) normalizedRule.put("subjects", selectedSubjects);
            if (!businessCall) normalizedRule.put("minimumCoverage", coverage.doubleValue());
            if (businessCall) normalizedRule.put("sampling", samplings.iterator().next());
            normalized.add(normalizedRule);
        }
        return normalized;
    }

    private static List<Map<String, Object>> normalizeThresholdSubjects(Object raw) {
        if (raw == null || "all".equals(raw)) return null;
        if (!(raw instanceof List<?> values) || values.isEmpty() || values.size() > MAX_THRESHOLD_SUBJECTS)
            throw new IllegalArgumentException("SUT threshold subjects must be all or contain 1 to " + MAX_THRESHOLD_SUBJECTS + " explicit identities.");
        List<Map<String, Object>> normalized = new ArrayList<>();
        Set<String> unique = new LinkedHashSet<>();
        for (Object value : values) {
            Map<String, Object> subject = object(value, "SUT threshold subject");
            rejectUnknown(subject, Set.of("scope", "workloadId", "mixId"), "SUT threshold subject");
            String scope = requiredText(subject, "scope");
            String workloadId = nullableText(subject.get("workloadId"));
            String mixId = nullableText(subject.get("mixId"));
            if ("job".equals(scope)) {
                if (workloadId != null || mixId != null) throw new IllegalArgumentException("Job threshold subjects do not accept Workload or mix IDs.");
            } else if ("workload".equals(scope)) {
                if (workloadId == null || !ID.matcher(workloadId).matches() || mixId != null)
                    throw new IllegalArgumentException("Workload threshold subjects require one valid workloadId and no mixId.");
            } else if ("mix".equals(scope)) {
                if (workloadId == null || mixId == null || !ID.matcher(workloadId).matches() || !ID.matcher(mixId).matches())
                    throw new IllegalArgumentException("Mix threshold subjects require valid workloadId and mixId values.");
            } else throw new IllegalArgumentException("SUT threshold subject scope must be job, workload, or mix.");
            String key = scope + "\u0000" + String.valueOf(workloadId) + "\u0000" + String.valueOf(mixId);
            if (!unique.add(key)) throw new IllegalArgumentException("SUT threshold subjects may not be duplicated.");
            normalized.add(fields("scope", scope, "workloadId", workloadId, "mixId", mixId));
        }
        return List.copyOf(normalized);
    }

    private static boolean thresholdSubjectMatches(Map<String, Object> selector, Map<String, Object> query) {
        return selector.get("scope").equals(query.get("scope"))
                && java.util.Objects.equals(selector.get("workloadId"), query.get("workloadId"))
                && java.util.Objects.equals(selector.get("mixId"), query.get("mixId"));
    }

    Map<String, Object> previewResolution(Map<String, Object> observability, String principal, boolean admin) {
        Map<String, Object> snapshot = resolveScenario(observability, principal, admin);
        if (snapshot == null) return fields("configured", Boolean.FALSE, "items", List.of());
        return previewSnapshot(snapshot);
    }

    Map<String, Object> previewResolution(Map<String, Object> observability, String principal, boolean admin,
                                          Path configPath, Path runtimeRoot) throws Exception {
        return previewResolution(observability,principal,admin,loadLiveConfiguredCatalog(configPath,runtimeRoot));
    }

    Map<String, Object> previewResolution(Map<String, Object> observability, String principal, boolean admin,
                                          LiveConfiguredCatalog observed) throws Exception {
        validateLiveConfiguredCatalog(observed);
        CatalogView liveCatalog=observed.catalog;
        Map<String, Object> snapshot = resolveScenarioWithCatalog(observability, principal, admin,
                null, liveCatalog, null);
        if (snapshot == null) return fields("configured", Boolean.FALSE, "items", List.of());
        return previewSnapshot(snapshot);
    }

    Map<String, Object> previewSnapshot(Map<String, Object> snapshot) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> query : listOfMaps(snapshot.get("queries"))) {
            Map<String, Object> row = fields("id", query.get("id"), "profile", query.get("profile"), "profilePath", query.get("profilePath"),
                    "sourceId", query.get("sourceId"), "sourceName", query.get("sourceName"), "targetId", query.get("targetId"),
                    "targetType", query.get("targetType"), "metricId", query.get("metricId"), "title", query.get("title"),
                    "category", query.get("category"), "unit", query.get("unit"), "parameters", query.get("parameters"),
                    "queryPreview", query.get("query"));
            if ("business-call".equals(query.get("observationType"))) {
                row.remove("queryPreview");
                row.put("observationType", query.get("observationType"));
                row.put("sampling", query.get("sampling"));
                row.put("scope", query.get("scope"));
                row.put("workloadId", query.get("workloadId"));
                row.put("mixId", query.get("mixId"));
                row.put("callGroupId", query.get("callGroupId"));
                row.put("mapping", query.get("mapping"));
                row.put("column", query.get("column"));
            }
            if (query.get("bindingId") != null) row.put("bindingId", query.get("bindingId"));
            rows.add(row);
        }
        return fields("configured", Boolean.TRUE, "schemaVersion", snapshot.getOrDefault("schemaVersion", SNAPSHOT_SCHEMA),
                "snapshotId", snapshot.get("snapshotId"), "collection", snapshot.get("collection"),
                "thresholds", snapshot.get("thresholds"), "items", rows);
    }

    void writeSnapshot(String jobId, Map<String, Object> snapshot) throws Exception {
        withManifestWriteLock(jobId, () -> {
            writeSnapshotLocked(jobId, snapshot);
            return null;
        });
    }

    private void writeSnapshotLocked(String jobId, Map<String, Object> snapshot) throws Exception {
        Path directory = jobMetricsDirectory(jobId);
        Files.createDirectories(directory);
        boolean version2 = SNAPSHOT_SCHEMA.equals(snapshot.get("schemaVersion"));
        Map<String, Object> safeSnapshot;
        String executionPayloadSha256 = null;
        if (version2) {
            Map<String, Object> payload = SutMetricsContractMigration.privateExecutionPayload(snapshot, jobId);
            att.validation.JsonSchemaVerifier.verify(att.validation.SchemaFiles.resolveVersion(dataDir,
                    "att-sut-metrics-execution-payload/v2"), payload);
            byte[] payloadBytes = json.writeValueAsBytes(payload);
            if (payloadBytes.length > MAX_EXECUTION_PAYLOAD_BYTES)
                throw new IllegalArgumentException("The private SUT Metrics execution payload exceeds its storage limit.");
            executionPayloadSha256 = sha256(payloadBytes);
            atomicBytes(directory.resolve("execution-payload.json"), json.writerWithDefaultPrettyPrinter().writeValueAsBytes(payload));
            Files.deleteIfExists(directory.resolve("business-calls.json"));
            safeSnapshot = SutMetricsContractMigration.redactSnapshotForStorage(snapshot);
            safeSnapshot.put("executionPayloadSha256", executionPayloadSha256);
            safeSnapshot.remove("snapshotId");
            safeSnapshot.put("snapshotId", sha256(json.writeValueAsBytes(safeSnapshot)));
            att.validation.JsonSchemaVerifier.verify(att.validation.SchemaFiles.resolveVersion(dataDir, SNAPSHOT_SCHEMA), safeSnapshot);
        } else {
            Map<String, String> businessCalls = businessCallsByQueryId(snapshot);
            safeSnapshot = redactBusinessCalls(snapshot);
            Path executionPayload = directory.resolve("business-calls.json");
            if (!businessCalls.isEmpty()) {
                List<Map<String, Object>> calls = new ArrayList<>();
                businessCalls.forEach((callGroupId, call) -> calls.add(fields("callGroupId", callGroupId, "call", call)));
                byte[] payloadBytes = json.writerWithDefaultPrettyPrinter().writeValueAsBytes(fields(
                        "schemaVersion", BUSINESS_CALL_PAYLOAD_SCHEMA, "jobId", jobId,
                        "snapshotId", snapshot.get("snapshotId"), "calls", calls));
                if (payloadBytes.length > MAX_BUSINESS_CALL_PAYLOAD_BYTES)
                    throw new IllegalArgumentException("The private business-call execution payload exceeds its storage limit.");
                atomicBytes(executionPayload, payloadBytes);
                executionPayloadSha256 = sha256(payloadBytes);
            } else {
                Files.deleteIfExists(executionPayload);
            }
            Files.deleteIfExists(directory.resolve("execution-payload.json"));
        }
        Map<String, Object> initialManifest = fields("schemaVersion", COLLECTION_SCHEMA, "state", "PENDING", "complete", Boolean.FALSE,
                "jobId", jobId, "snapshotId", safeSnapshot.get("snapshotId"), "createdAt", Instant.now().toString(), "updatedAt", Instant.now().toString(),
                "queries", queryMetadata(safeSnapshot), "files", List.of(), "diagnostics", List.of());
        byte[] initialManifestBytes = json.writerWithDefaultPrettyPrinter().writeValueAsBytes(initialManifest);
        Map<String, Object> content = fields("schemaVersion", String.valueOf(safeSnapshot.get("schemaVersion")), "snapshot", safeSnapshot,
                "snapshotSha256", sha256(json.writeValueAsBytes(safeSnapshot)), "executionPayloadSha256", executionPayloadSha256,
                "jobId", jobId, "initialManifestSha256", sha256(initialManifestBytes));
        atomicJson(directory.resolve("snapshot.json"), content);
        writeManifest(directory, initialManifest);
        if (!listOfMaps(safeSnapshot.get("thresholds")).isEmpty()) {
            Instant now = Instant.now();
            writeThresholdEvaluation(jobId, safeSnapshot, fields("state", "PENDING", "complete", Boolean.FALSE,
                    "attempt", 0, "createdAt", now.toString(), "updatedAt", now.toString(),
                    "collectionState", "PENDING", "effectiveRules", safeSnapshot.get("thresholds"),
                    "diagnostics", List.of()));
        }
    }

    void setBusinessCallExecutor(BusinessCallExecutor executor) {
        businessCallExecutor = executor;
    }

    void setBusinessCallLimitsForTesting(int maxCalls, long totalMillis, long callMillis) {
        if (maxCalls < 1 || totalMillis < 1 || callMillis < 1) throw new IllegalArgumentException("Business-call test limits must be positive.");
        businessCallLimits = new BusinessCallLimits(maxCalls, totalMillis, callMillis);
    }

    Map<String, Object> snapshotForJob(String jobId) throws Exception {
        SnapshotEnvelope envelope = snapshotEnvelope(jobId);
        return envelope == null ? null : envelope.snapshot();
    }

    Map<String, Object> snapshotForExecution(String jobId) throws Exception {
        SnapshotEnvelope envelope = snapshotEnvelope(jobId);
        if (envelope == null) return null;
        Map<String, Object> snapshot = json.convertValue(envelope.snapshot(), Map.class);
        List<Map<String, Object>> queries = mutableQueryMaps(snapshot.get("queries"));
        if (SNAPSHOT_SCHEMA.equals(snapshot.get("schemaVersion"))) {
            for (Map<String, Object> query : queries) {
                String fetchId = nullableText(query.get("fetchId"));
                Map<String, Object> payload = envelope.executionFetches().get(fetchId);
                if (payload == null) {
                    if (query.containsKey("observationType") || query.containsKey("fetchFingerprint"))
                        throw new IllegalStateException("The private SUT Metrics execution payload is incomplete.");
                    continue;
                }
                if (payload.get("query") instanceof String text) query.put("query", text);
                if (payload.get("call") instanceof String text) query.put("call", text);
                if (payload.get("parameters") instanceof Map<?, ?> parameters) query.put("parameters", parameters);
            }
            snapshot.put("sources", envelope.executionSources());
        } else {
            for (Map<String, Object> query : queries) {
                if (!"business-call".equals(query.get("observationType"))) continue;
                String callGroupId = String.valueOf(query.getOrDefault("callGroupId", query.get("id")));
                String call = envelope.businessCalls().get(callGroupId);
                if (call == null) throw new IllegalStateException("The private business-metric execution payload is incomplete.");
                query.put("call", call);
            }
        }
        return snapshot;
    }

    private SnapshotEnvelope snapshotEnvelope(String jobId) throws Exception {
        return withManifestWriteLock(jobId, () -> snapshotEnvelopeLocked(jobId));
    }

    private SnapshotEnvelope snapshotEnvelopeLocked(String jobId) throws Exception {
        Path file = jobMetricsDirectory(jobId).resolve("snapshot.json");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(file)) return null;
        if (Files.size(file) > MAX_MANIFEST_BYTES) throw new IllegalStateException("The immutable SUT Metrics Job snapshot exceeds its read limit.");
        JsonNode wrapper = json.readTree(file.toFile());
        JsonNode snapshot = wrapper.path("snapshot");
        String digest = wrapper.path("snapshotSha256").asText();
        String snapshotVersion = snapshot.path("schemaVersion").asText();
        if (!(SNAPSHOT_SCHEMA.equals(snapshotVersion) || LEGACY_SNAPSHOT_SCHEMA.equals(snapshotVersion))
                || !snapshotVersion.equals(wrapper.path("schemaVersion").asText())
                || !digest.equals(sha256(json.writeValueAsBytes(snapshot)))
                || wrapper.hasNonNull("jobId") && !jobId.equals(wrapper.path("jobId").asText()))
            throw new IllegalStateException("The immutable SUT Metrics Job snapshot failed integrity verification.");
        if (SNAPSHOT_SCHEMA.equals(snapshotVersion))
            att.validation.JsonSchemaVerifier.verify(att.validation.SchemaFiles.resolveVersion(dataDir, SNAPSHOT_SCHEMA), snapshot);
        Map<String, Object> persistedSnapshot = json.convertValue(snapshot, Map.class);
        String payloadDigest = wrapper.path("executionPayloadSha256").asText(null);
        Map<String, Object> safeSnapshot = redactBusinessCalls(persistedSnapshot);
        if (SNAPSHOT_SCHEMA.equals(snapshotVersion)) {
            String expectedPayloadDigest = nullableText(persistedSnapshot.get("executionPayloadSha256"));
            if (expectedPayloadDigest == null || !expectedPayloadDigest.equals(payloadDigest))
                throw new IllegalStateException("The private SUT Metrics execution payload reference does not match its immutable snapshot.");
            ExecutionPayload execution = readExecutionPayload(jobId, expectedPayloadDigest);
            return new SnapshotEnvelope(safeSnapshot, digest, wrapper.path("initialManifestSha256").asText(null),
                    Map.of(), execution.fetches(), execution.sources());
        }
        Map<String, String> businessCalls = payloadDigest == null
                ? businessCallsByQueryId(persistedSnapshot) : readBusinessCallPayload(jobId, persistedSnapshot, payloadDigest);
        return new SnapshotEnvelope(safeSnapshot, digest, wrapper.path("initialManifestSha256").asText(null),
                businessCalls, Map.of(), Map.of());
    }

    private Map<String, String> readBusinessCallPayload(String jobId, Map<String, Object> snapshot, String expectedDigest) throws Exception {
        Path file = jobMetricsDirectory(jobId).resolve("business-calls.json");
        if (!expectedDigest.matches("[a-f0-9]{64}") || Files.isSymbolicLink(file)
                || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_BUSINESS_CALL_PAYLOAD_BYTES
                || !expectedDigest.equals(sha256(file)))
            throw new IllegalStateException("The private business-metric execution payload failed integrity verification.");
        JsonNode payload = json.readTree(file.toFile());
        if (!BUSINESS_CALL_PAYLOAD_SCHEMA.equals(payload.path("schemaVersion").asText())
                || !jobId.equals(payload.path("jobId").asText())
                || !String.valueOf(snapshot.get("snapshotId")).equals(payload.path("snapshotId").asText()))
            throw new IllegalStateException("The private business-metric execution payload does not match its Job snapshot.");
        Map<String, String> calls = new LinkedHashMap<>();
        JsonNode rows = payload.path("calls");
        if (!rows.isArray() || rows.size() > MAX_EXPANDED_QUERIES)
            throw new IllegalStateException("The private business-metric execution payload exceeds its call limit.");
        for (JsonNode row : rows) {
            String callGroupId = row.path("callGroupId").asText(row.path("queryId").asText(null));
            String call = row.path("call").asText(null);
            if (callGroupId == null || call == null || call.isBlank() || call.length() > 4096
                    || calls.putIfAbsent(callGroupId, call) != null)
                throw new IllegalStateException("The private business-metric execution payload contains an invalid call.");
        }
        Set<String> expectedIds = new LinkedHashSet<>();
        for (Map<String, Object> query : listOfMaps(snapshot.get("queries")))
            if ("business-call".equals(query.get("observationType")))
                expectedIds.add(String.valueOf(query.getOrDefault("callGroupId", query.get("id"))));
        if (!expectedIds.equals(calls.keySet()))
            throw new IllegalStateException("The private business-metric execution payload does not match its Job queries.");
        return calls;
    }

    private ExecutionPayload readExecutionPayload(String jobId, String expectedDigest) throws Exception {
        Path file = jobMetricsDirectory(jobId).resolve("execution-payload.json");
        if (expectedDigest == null || !expectedDigest.matches("[a-f0-9]{64}")
                || Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                || Files.size(file) > MAX_EXECUTION_PAYLOAD_BYTES)
            throw new IllegalStateException("The private SUT Metrics execution payload is missing or exceeds its read limit.");
        Map<String, Object> payload;
        try (InputStream input = Files.newInputStream(file)) { payload = json.readValue(input, Map.class); }
        att.validation.JsonSchemaVerifier.verify(att.validation.SchemaFiles.resolveVersion(dataDir,
                "att-sut-metrics-execution-payload/v2"), payload);
        if (!"att-sut-metrics-execution-payload/v2".equals(payload.get("schemaVersion"))
                || !jobId.equals(payload.get("jobId"))
                || !expectedDigest.equals(sha256(json.writeValueAsBytes(payload))))
            throw new IllegalStateException("The private SUT Metrics execution payload failed integrity verification.");
        List<Map<String, Object>> rows = listOfMaps(payload.get("fetches"));
        if (rows.size() > MAX_EXPANDED_QUERIES)
            throw new IllegalStateException("The private SUT Metrics execution payload exceeds its fetch limit.");
        Map<String, Map<String, Object>> fetches = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            String id = nullableText(row.get("id"));
            String query = nullableText(row.get("query"));
            String call = nullableText(row.get("call"));
            if (id == null || id.length() > 120 || (query == null) == (call == null)
                    || query != null && (query.length() > 4096 || query.isBlank())
                    || call != null && (call.length() > 4096 || call.isBlank())
                    || fetches.putIfAbsent(id, row) != null)
                throw new IllegalStateException("The private SUT Metrics execution payload contains an invalid fetch.");
            if (row.get("parameters") instanceof Map<?, ?> parameters && parameters.size() > 32)
                throw new IllegalStateException("The private SUT Metrics execution payload exceeds its parameter limit.");
        }
        Map<String, Object> sources = objectOrEmpty(payload.get("sources"));
        if (sources.size() > MAX_SOURCES)
            throw new IllegalStateException("The private SUT Metrics execution payload exceeds its source limit.");
        return new ExecutionPayload(fetches, sources);
    }

    private Map<String, Object> redactBusinessCalls(Map<String, Object> snapshot) {
        Map<String, Object> safe = json.convertValue(snapshot, Map.class);
        List<Map<String, Object>> queries = mutableQueryMaps(safe.get("queries"));
        for (Map<String, Object> query : queries) if ("business-call".equals(query.get("observationType"))) {
            query.remove("call");
            query.remove("query");
            query.remove("parameters");
            query.remove("arguments");
        }
        return safe;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> mutableQueryMaps(Object value) {
        if (!(value instanceof List<?> rows)) return new ArrayList<>();
        List<Map<String, Object>> result = new ArrayList<>(rows.size());
        for (Object row : rows) if (row instanceof Map<?, ?> map) result.add((Map<String, Object>) map);
        return result;
    }

    private static Map<String, String> businessCallsByQueryId(Map<String, Object> snapshot) {
        Map<String, String> calls = new LinkedHashMap<>();
        for (Map<String, Object> query : listOfMaps(snapshot.get("queries"))) {
            if (!"business-call".equals(query.get("observationType"))) continue;
            Object call = query.get("call"), id = query.getOrDefault("callGroupId", query.get("id"));
            if (id instanceof String callGroupId && call instanceof String text && !text.isBlank() && text.length() <= 4096) {
                String previous = calls.putIfAbsent(callGroupId, text);
                if (previous != null && !previous.equals(text))
                    throw new IllegalStateException("A mapped business call group has conflicting execution payloads.");
            }
        }
        return calls;
    }

    Map<String, Object> collectionStatus(String jobId) throws Exception {
        SnapshotEnvelope envelope = snapshotEnvelope(jobId);
        if (envelope == null) return fields("schemaVersion", COLLECTION_SCHEMA, "state", "DISABLED", "complete", Boolean.TRUE,
                "jobId", jobId, "queries", List.of(), "files", List.of());
        Path directory = jobMetricsDirectory(jobId);
        Path manifest = directory.resolve("manifest.json");
        Path history = directory.resolve("manifest-integrity.json");
        if (!Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(manifest)) {
            if (Files.exists(history, LinkOption.NOFOLLOW_LINKS) || envelope.initialManifestSha256() != null)
                throw new IllegalStateException("The SUT Metrics companion manifest is missing from its integrity record.");
            return fields("schemaVersion", COLLECTION_SCHEMA, "state", "PENDING", "complete", Boolean.FALSE,
                    "jobId", jobId, "snapshotId", envelope.snapshot().get("snapshotId"), "queries", queryMetadata(envelope.snapshot()), "files", List.of());
        }
        if (!Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS) || Files.size(manifest) > MAX_MANIFEST_BYTES)
            throw new IllegalStateException("The SUT Metrics companion manifest exceeds its read limit.");
        byte[] bytes = Files.readAllBytes(manifest);
        Map<String, Object> value = json.readValue(bytes, Map.class);
        verifyManifestIntegrity(directory, bytes, value, envelope, true);
        validateManifest(value, jobId, envelope.snapshot());
        return value;
    }

    Map<String, Object> thresholdEvaluationStatus(String jobId) throws Exception {
        SnapshotEnvelope envelope = snapshotEnvelope(jobId);
        if (envelope == null || listOfMaps(envelope.snapshot().get("thresholds")).isEmpty())
            return fields("schemaVersion", THRESHOLD_EVALUATION_SCHEMA, "state", "DISABLED", "complete", Boolean.TRUE,
                    "jobId", jobId, "items", List.of(), "targets", List.of());
        Map<String, Object> record = readThresholdEvaluation(jobId, envelope);
        if (record != null) return record;
        return fields("schemaVersion", THRESHOLD_EVALUATION_SCHEMA, "state", "PENDING", "complete", Boolean.FALSE,
                "jobId", jobId, "snapshotId", envelope.snapshot().get("snapshotId"), "attempt", 0,
                "effectiveRules", envelope.snapshot().get("thresholds"), "collectionState", collectionStatus(jobId).get("state"),
                "items", List.of(), "targets", List.of());
    }

    private Map<String, Object> readThresholdEvaluation(String jobId, SnapshotEnvelope envelope) throws Exception {
        Path file = jobMetricsDirectory(jobId).resolve("threshold-evaluation.json");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(file)) return null;
        if (Files.size(file) > 1024L * 1024L) throw new IllegalStateException("The durable SUT threshold evaluation exceeds its read limit.");
        Map<String, Object> record = json.readValue(file.toFile(), Map.class);
        validateThresholdEvaluation(record, jobId, envelope);
        return record;
    }

    void writeThresholdEvaluation(String jobId, Map<String, Object> snapshot, Map<String, Object> update) throws Exception {
        SnapshotEnvelope envelope = snapshotEnvelope(jobId);
        if (envelope == null || !String.valueOf(snapshot.get("snapshotId")).equals(envelope.snapshot().get("snapshotId")))
            throw new IllegalStateException("The SUT threshold evaluation does not match its immutable Job snapshot.");
        Map<String, Object> record = new LinkedHashMap<>(update);
        record.put("schemaVersion", THRESHOLD_EVALUATION_SCHEMA);
        record.put("jobId", jobId);
        record.put("snapshotId", envelope.snapshot().get("snapshotId"));
        record.put("snapshotSha256", envelope.snapshotSha256());
        record.put("effectiveRules", snapshot.get("thresholds"));
        record.putIfAbsent("createdAt", Instant.now().toString());
        record.put("updatedAt", Instant.now().toString());
        if (record.get("sutThresholds") == null) record.remove("sutThresholds");
        validateThresholdEvaluation(record, jobId, envelope);
        Path directory = jobMetricsDirectory(jobId);
        Files.createDirectories(directory);
        byte[] bytes = json.writerWithDefaultPrettyPrinter().writeValueAsBytes(record);
        if (bytes.length > 1024L * 1024L) throw new IllegalStateException("The durable SUT threshold evaluation exceeds its write limit.");
        atomicBytes(directory.resolve("threshold-evaluation.json"), bytes);
    }

    private void validateThresholdEvaluation(Map<String, Object> record, String jobId, SnapshotEnvelope envelope) {
        if (!THRESHOLD_EVALUATION_SCHEMA.equals(record.get("schemaVersion")) || !jobId.equals(record.get("jobId"))
                || !String.valueOf(envelope.snapshot().get("snapshotId")).equals(record.get("snapshotId"))
                || !envelope.snapshotSha256().equals(record.get("snapshotSha256")))
            throw new IllegalStateException("The SUT threshold evaluation identity does not match its immutable Job snapshot.");
        Object stateValue = record.get("state"), completeValue = record.get("complete"), attemptValue = record.get("attempt");
        if (!(stateValue instanceof String state) || !Set.of("PENDING", "EVALUATING", "MET", "NOT_MET", "NOT_EVALUATED", "ERROR").contains(state)
                || !(completeValue instanceof Boolean complete) || complete != Set.of("MET", "NOT_MET", "NOT_EVALUATED", "ERROR").contains(state)
                || !(attemptValue instanceof Number attempt) || attempt.intValue() < 0 || attempt.intValue() > 2
                || !(record.get("effectiveRules") instanceof List<?> rules) || rules.size() > MAX_THRESHOLD_RULES
                || !(record.get("diagnostics") instanceof List<?> diagnostics) || diagnostics.size() > 4)
            throw new IllegalStateException("The durable SUT threshold evaluation structure is invalid.");
        try {
            byte[] expected = json.writeValueAsBytes(envelope.snapshot().get("thresholds"));
            byte[] actual = json.writeValueAsBytes(record.get("effectiveRules"));
            if (!java.util.Arrays.equals(expected, actual)) throw new IllegalStateException("The SUT threshold evaluation rules do not match the immutable Job snapshot.");
            Object results = record.get("sutThresholds");
            if (results instanceof Map<?, ?> values) {
                if (listOfMaps(values.get("targets")).size() > MAX_THRESHOLD_SUBJECTS
                        || listOfMaps(values.get("items")).size() > MAX_THRESHOLD_RULES)
                    throw new IllegalStateException("The durable SUT threshold evaluation exceeds its result limit.");
            } else if (Set.of("MET", "NOT_MET", "NOT_EVALUATED").contains(state)) {
                throw new IllegalStateException("The final SUT threshold evaluation is missing its result.");
            }
        } catch (Exception invalid) {
            if (invalid instanceof IllegalStateException invalidState) throw invalidState;
            throw new IllegalStateException("The durable SUT threshold evaluation could not be verified.", invalid);
        }
    }

    private void recoverThresholdEvaluations() throws Exception {
        if (!Files.isDirectory(jobsRoot, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(jobsRoot)) return;
        try (var jobDirectories = Files.newDirectoryStream(jobsRoot)) {
            for (Path jobDirectory : jobDirectories) {
                String jobId = jobDirectory.getFileName().toString();
                if (!JOB_ID.matcher(jobId).matches() || !Files.isDirectory(jobDirectory, LinkOption.NOFOLLOW_LINKS)
                        || Files.isSymbolicLink(jobDirectory)) continue;
                try {
                    SnapshotEnvelope envelope = snapshotEnvelope(jobId);
                    if (envelope == null || listOfMaps(envelope.snapshot().get("thresholds")).isEmpty()) continue;
                    String collectionState = String.valueOf(collectionStatus(jobId).get("state"));
                    if (!Set.of("READY", "PARTIAL", "UNAVAILABLE", "FAILED").contains(collectionState)) continue;
                    Map<String, Object> record = readThresholdEvaluation(jobId, envelope);
                    String state = record == null ? "PENDING" : String.valueOf(record.get("state"));
                    int attempts = record != null && record.get("attempt") instanceof Number number ? number.intValue() : 0;
                    if (Set.of("PENDING", "EVALUATING").contains(state) || "ERROR".equals(state) && attempts < 2)
                        scheduleThresholdEvaluation(jobId);
                } catch (Exception invalid) { /* Retain corrupt data for the authorized integrity-error path. */ }
            }
        }
    }

    private void scheduleThresholdEvaluation(String jobId) {
        if (!evaluatingJobs.add(jobId)) return;
        Map<String, Object> snapshot = null;
        Map<String, Object> record;
        int attempt = 0;
        String collectionState = "UNKNOWN";
        boolean submitted = false;
        boolean recordReadCompleted = false;
        try {
            snapshot = snapshotForJob(jobId);
            if (snapshot == null || listOfMaps(snapshot.get("thresholds")).isEmpty()) return;
            Map<String, Object> collection = collectionStatus(jobId);
            collectionState = String.valueOf(collection.get("state"));
            if (!Set.of("READY", "PARTIAL", "UNAVAILABLE", "FAILED").contains(collectionState)) return;
            SnapshotEnvelope envelope = snapshotEnvelope(jobId);
            record = readThresholdEvaluation(jobId, envelope);
            recordReadCompleted = true;
            String priorState = record == null ? "PENDING" : String.valueOf(record.get("state"));
            int priorAttempt = record != null && record.get("attempt") instanceof Number number ? number.intValue() : 0;
            if (Set.of("MET", "NOT_MET", "NOT_EVALUATED").contains(priorState) || "ERROR".equals(priorState) && priorAttempt >= 2) return;
            attempt = priorAttempt + 1;
            Map<String, Object> evaluating = record == null ? new LinkedHashMap<>() : new LinkedHashMap<>(record);
            evaluating.putAll(fields("state", "EVALUATING", "complete", Boolean.FALSE, "attempt", attempt,
                    "collectionState", collectionState, "diagnostics", List.of()));
            writeThresholdEvaluation(jobId, snapshot, evaluating);
            Map<String, Object> evaluationSnapshot = snapshot;
            Map<String, Object> collectionSnapshot = collection;
            int evaluationAttempt = attempt;
            evaluators.execute(() -> runThresholdEvaluation(jobId, evaluationSnapshot, collectionSnapshot, evaluationAttempt));
            submitted = true;
        } catch (java.util.concurrent.RejectedExecutionException full) {
            if (snapshot != null) try {
                int recordedAttempt = attempt >= 2 ? 2 : Math.max(0, attempt - 1);
                writeThresholdEvaluation(jobId, snapshot, evaluationError(snapshot, collectionState,
                        "EVALUATION_CAPACITY", "SUT threshold evaluation capacity is full.", recordedAttempt));
                if (attempt < 2) collectionScheduler.schedule(() -> scheduleThresholdEvaluation(jobId), 1, TimeUnit.SECONDS);
            } catch (Exception ignored) { }
        } catch (Exception failure) {
            if (snapshot != null && recordReadCompleted) {
                try { writeThresholdEvaluation(jobId, snapshot, evaluationError(snapshot, collectionState,
                        "EVALUATION_FAILED", "The durable SUT threshold evaluation could not start.", Math.min(2, attempt))); }
                catch (Exception ignored) { }
            }
        } finally {
            if (!submitted) evaluatingJobs.remove(jobId);
        }
    }

    private void runThresholdEvaluation(String jobId, Map<String, Object> snapshot,
                                        Map<String, Object> collection, int attempt) {
        boolean retry = false;
        try {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(MAX_THRESHOLD_EVALUATION_MILLIS);
            List<Map<String, Object>> queries = listOfMaps(snapshot.get("queries"));
            Set<String> thresholdQueryIds = new LinkedHashSet<>();
            for (Map<String, Object> rule : listOfMaps(snapshot.get("thresholds")))
                thresholdQueryIds.addAll(listOfStrings(rule.get("queryIds")));
            Map<String, Map<String, Object>> observations = new LinkedHashMap<>();
            List<Map<String, Object>> phaseWindows = listOfMaps(collection.get("phaseWindows"));
            Map<String, Object> steadyPhase = phaseWindows.stream()
                    .filter(phase -> "STEADY".equals(phase.get("phase"))).findFirst().orElse(null);
            long step = durationSeconds(String.valueOf(collection.get("step")), "step");
            long selectedBytes = 0L;
            for (Map<String, Object> entry : listOfMaps(collection.get("files"))) {
                String queryId = String.valueOf(entry.get("queryId"));
                if (!thresholdQueryIds.contains(queryId)) continue;
                SutThresholdEvaluator.checkDeadline(deadline);
                long fileBytes = entry.get("lengthBytes") instanceof Number length ? length.longValue() : -1L;
                if (fileBytes < 0 || fileBytes > MAX_JOB_COLLECTION_BYTES - selectedBytes) continue;
                selectedBytes += fileBytes;
                try {
                    beforeThresholdEvidenceRead.accept(queryId);
                    Map<String, Object> observation = readSeriesFile(jobId, entry, deadline);
                    observations.put(queryId, observation);
                    if (SutThresholdEvaluator.hasProvenViolation(listOfMaps(snapshot.get("thresholds")), queryId,
                            observation, steadyPhase, deadline)) {
                        persistThresholdEvaluationResult(jobId, snapshot, collection, attempt, queries,
                                observations, phaseWindows, step, deadline);
                        return;
                    }
                } catch (SutThresholdEvaluator.EvaluationTimeoutException timeout) {
                    throw timeout;
                } catch (Exception unavailable) {
                    // Missing or corrupt evidence makes this subject unevaluable; other valid subjects still count.
                }
            }
            persistThresholdEvaluationResult(jobId, snapshot, collection, attempt, queries,
                    observations, phaseWindows, step, deadline);
        } catch (SutThresholdEvaluator.EvaluationTimeoutException timeout) {
            retry = attempt < 2;
            writeEvaluationFailure(jobId, snapshot, collection, attempt, "EVALUATION_TIMEOUT", timeout.getMessage());
        } catch (Exception failure) {
            retry = attempt < 2;
            writeEvaluationFailure(jobId, snapshot, collection, attempt, "EVALUATION_FAILED", safeFailureMessage(failure));
        } finally {
            evaluatingJobs.remove(jobId);
        }
        if (retry) {
            try { collectionScheduler.schedule(() -> scheduleThresholdEvaluation(jobId), 1, TimeUnit.SECONDS); }
            catch (java.util.concurrent.RejectedExecutionException ignored) { }
        }
    }

    private void persistThresholdEvaluationResult(String jobId, Map<String, Object> snapshot,
                                                 Map<String, Object> collection, int attempt,
                                                 List<Map<String, Object>> queries,
                                                 Map<String, Map<String, Object>> observations,
                                                 List<Map<String, Object>> phaseWindows,
                                                 long step, long deadline) throws Exception {
        Map<String, Object> result = SutThresholdEvaluator.evaluate(listOfMaps(snapshot.get("thresholds")), queries,
                observations, phaseWindows, step, deadline);
        String state = String.valueOf(result.get("status"));
        Map<String, Object> completeness = fields("complete", Boolean.TRUE,
                "ruleCount", listOfMaps(snapshot.get("thresholds")).size(),
                "requiredRuleCount", result.get("requiredThresholdCount"),
                "targetCount", listOfMaps(result.get("targets")).size(),
                "notEvaluatedTargetCount", listOfMaps(result.get("targets")).stream()
                        .filter(target -> "NOT_EVALUATED".equals(target.get("status"))).count());
        Map<String, Object> finalRecord = fields("state", state, "complete", Boolean.TRUE,
                "attempt", attempt, "collectionState", collection.get("state"), "collectionUpdatedAt", collection.get("updatedAt"),
                "evaluatedAt", Instant.now().toString(), "window", fields("phase", "steady", "phaseWindows", collection.get("phaseWindows"), "step", collection.get("step")),
                "completeness", completeness, "sutThresholds", result, "diagnostics", List.of());
        writeThresholdEvaluation(jobId, snapshot, finalRecord);
    }

    private void writeEvaluationFailure(String jobId, Map<String, Object> snapshot, Map<String, Object> collection,
                                        int attempt, String code, String message) {
        try {
            writeThresholdEvaluation(jobId, snapshot, evaluationError(snapshot, String.valueOf(collection.get("state")), code, message, attempt));
        } catch (Exception ignored) { }
    }

    Map<String, Object> evaluationError(Map<String, Object> snapshot, String collectionState,
                                        String code, String message, int attempt) {
        boolean finalAttempt = attempt >= 2;
        return fields("state", finalAttempt ? "ERROR" : "PENDING", "complete", finalAttempt, "attempt", Math.min(2, attempt),
                "collectionState", collectionState, "evaluatedAt", Instant.now().toString(),
                "diagnostics", List.of(fields("code", code, "message", message == null ? "Evaluation failed." : message.substring(0, Math.min(240, message.length())))));
    }

    List<String> pendingCollectionJobIds() throws Exception {
        if (!Files.isDirectory(jobsRoot, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(jobsRoot)) return List.of();
        List<String> pending = new ArrayList<>();
        try (var jobDirectories = Files.newDirectoryStream(jobsRoot)) {
            for (Path jobDirectory : jobDirectories) {
                String jobId = jobDirectory.getFileName().toString();
                if (!JOB_ID.matcher(jobId).matches() || !Files.isDirectory(jobDirectory, LinkOption.NOFOLLOW_LINKS)
                        || Files.isSymbolicLink(jobDirectory)) continue;
                Path metricsDirectory = jobDirectory.resolve("sut-metrics");
                if (!Files.isDirectory(metricsDirectory, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(metricsDirectory)) continue;
                Path snapshot = metricsDirectory.resolve("snapshot.json");
                if (!Files.isRegularFile(snapshot, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(snapshot)) continue;
                try {
                    if ("PENDING".equals(collectionStatus(jobId).get("state"))) pending.add(jobId);
                } catch (Exception malformed) { /* Preserve the corrupt manifest for the normal integrity error path. */ }
            }
        }
        pending.sort(String::compareTo);
        return pending;
    }

    private void recoverInterruptedCollections() throws Exception {
        if (!Files.isDirectory(jobsRoot, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(jobsRoot)) return;
        try (var jobDirectories = Files.newDirectoryStream(jobsRoot)) {
            for (Path jobDirectory : jobDirectories) {
                if (!JOB_ID.matcher(jobDirectory.getFileName().toString()).matches()
                        || !Files.isDirectory(jobDirectory, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(jobDirectory)) continue;
                Path directory = jobDirectory.resolve("sut-metrics");
                if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(directory)) continue;
                Map<String, Object> manifest;
                try { manifest = collectionStatus(jobDirectory.getFileName().toString()); }
                catch (Exception malformedOrTampered) { continue; }
                if (!"COLLECTING".equals(manifest.get("state"))) continue;
                List<Map<String, Object>> diagnostics = new ArrayList<>(listOfMaps(manifest.get("diagnostics")));
                diagnostics.add(fields("code", "SERVER_RESTART_INTERRUPTED",
                        "message", "The Server restarted before SUT Metrics collection completed."));
                List<Map<String, Object>> published = listOfMaps(manifest.get("files"));
                Set<String> publishedPaths = new HashSet<>();
                for (Map<String, Object> item : published) if (item.get("path") instanceof String path) publishedPaths.add(path);
                manifest.put("state", published.isEmpty() ? "FAILED" : "PARTIAL");
                manifest.put("complete", Boolean.FALSE);
                manifest.put("diagnostics", diagnostics);
                writeManifest(directory, manifest);

                try (var seriesFiles = Files.newDirectoryStream(directory, "series-*.json")) {
                    for (Path seriesFile : seriesFiles) {
                        if (!publishedPaths.contains(seriesFile.getFileName().toString())
                                && seriesFile.getFileName().toString().matches("series-[0-9]{4}\\.json")
                                && Files.isRegularFile(seriesFile, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(seriesFile))
                            Files.deleteIfExists(seriesFile);
                    }
                }
            }
        }
    }

    Map<String, Object> readCollectionPage(String jobId, int offset, int limit, String queryId,
                                          String targetId, String profilePath) throws Exception {
        Map<String, Object> manifest = collectionStatus(jobId);
        Map<String, Set<String>> groupIdsByQuery = new LinkedHashMap<>();
        for (Map<String, Object> file : listOfMaps(manifest.get("files"))) {
            String fileQueryId = nullableText(file.get("queryId"));
            if (fileQueryId != null)
                groupIdsByQuery.computeIfAbsent(fileQueryId, ignored -> new LinkedHashSet<>())
                        .addAll(listOfStrings(file.get("groupIds")));
        }
        List<Map<String, Object>> queryMetadata = new ArrayList<>();
        for (Map<String, Object> query : listOfMaps(manifest.get("queries"))) {
            Map<String, Object> enriched = new LinkedHashMap<>(query);
            enriched.put("metricGroupIds", groupIdsByQuery.getOrDefault(String.valueOf(query.get("id")), Set.of())
                    .stream().sorted().toList());
            queryMetadata.add(enriched);
        }
        manifest.put("queries", queryMetadata);
        Map<String, Object> snapshot = snapshotForJob(jobId);
        List<Map<String, Object>> pinnedGroups = listOfMaps(snapshot == null ? null : snapshot.get("groups"));
        List<Map<String, Object>> safeGroups = safeGroupMetadata(pinnedGroups);
        String state = String.valueOf(manifest.get("state"));
        Map<String, Object> progress = objectOrEmpty(manifest.get("collectionProgress"));
        boolean provisional = Set.of("PENDING", "COLLECTING").contains(state)
                && "COMPLETE".equals(progress.get("business"))
                && "PENDING".equals(progress.get("prometheus"));
        if (!Set.of("READY", "PARTIAL", "UNAVAILABLE", "FAILED").contains(state) && !provisional)
            return fields("manifest", manifest, "groups", safeGroups, "items", List.of(),
                    "nextOffset", null, "provisional", false);
        List<Map<String, Object>> all = listOfMaps(manifest.get("files"));
        if (provisional) {
            Set<String> completedBusinessQueries = new HashSet<>();
            for (Map<String, Object> query : listOfMaps(manifest.get("queries")))
                if ("business-call".equals(query.get("observationType")) && query.get("id") instanceof String id)
                    completedBusinessQueries.add(id);
            all.removeIf(item -> !completedBusinessQueries.contains(item.get("queryId")));
        }
        if (queryId != null && !queryId.isBlank()) all.removeIf(item -> !queryId.equals(item.get("queryId")));
        if (targetId != null && !targetId.isBlank()) all.removeIf(item -> !targetId.equals(item.get("targetId")));
        if (profilePath != null && !profilePath.isBlank()) all.removeIf(item -> !profilePath.equals(item.get("profilePath")));
        int from = Math.max(0, Math.min(offset, all.size())), to = Math.min(all.size(), from + Math.max(1, Math.min(limit, 16)));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> fileEntry : all.subList(from, to)) {
            Map<String, Object> item = readSeriesFile(jobId, fileEntry);
            if (!listOfMaps(snapshot == null ? null : snapshot.get("groups")).isEmpty())
                item.put("groupView", groupView(item, listOfMaps(snapshot.get("groups"))));
            rows.add(item);
        }
        return fields("manifest", manifest, "groups", safeGroups,
                "items", rows, "nextOffset", to < all.size() ? to : null,
                "provisional", provisional);
    }

    private Map<String, Object> groupView(Map<String, Object> sidecar, List<Map<String, Object>> groups) {
        List<Map<String, Object>> orderedGroups = new ArrayList<>(groups);
        orderedGroups.sort(Comparator.comparingInt((Map<String, Object> group) -> ((Number) group.get("order")).intValue())
                .thenComparing(group -> String.valueOf(group.get("id"))));
        List<Map<String, Object>> assignments = new ArrayList<>(), unassigned = new ArrayList<>(), diagnostics = new ArrayList<>();
        for (Map<String, Object> observation : listOfMaps(sidecar.get("normalizedObservationsV2"))) {
            String observationId = String.valueOf(observation.get("observationId"));
            Map<String, Object> identity = objectOrEmpty(observation.get("identity"));
            Map<String, Object> binding = objectOrEmpty(identity.get("binding"));
            Map<String, String> labels = stringMap(identity.get("labels"));
            String metricId = String.valueOf(identity.get("metricId"));
            String sourceId = String.valueOf(binding.get("sourceId"));
            List<Map<String, Object>> matches = orderedGroups.stream()
                    .filter(group -> groupMatches(group, metricId, sourceId, labels)).toList();
            if (matches.isEmpty()) {
                unassigned.add(fields("observationId", observationId, "metricId", metricId, "sourceId", sourceId,
                        "labels", labels));
                diagnostics.add(fields("code", "METRIC_GROUP_UNASSIGNED", "observationId", observationId,
                        "message", "No logical Metric Group matched this observation."));
            } else if (matches.size() > 1) {
                List<String> ids = matches.stream().map(group -> String.valueOf(group.get("id"))).toList();
                unassigned.add(fields("observationId", observationId, "metricId", metricId, "sourceId", sourceId,
                        "labels", labels, "reason", "AMBIGUOUS"));
                diagnostics.add(fields("code", "METRIC_GROUP_AMBIGUOUS", "observationId", observationId,
                        "groupIds", ids, "message", "More than one logical Metric Group matched this observation."));
            } else {
                Map<String, Object> group = matches.get(0);
                Map<String, Object> groupedBy = new LinkedHashMap<>();
                boolean groupByComplete = true;
                for (String key : listOfStrings(group.get("groupBy"))) {
                    if (labels.containsKey(key)) groupedBy.put(key, labels.get(key));
                    else {
                        groupByComplete = false;
                        diagnostics.add(fields("code", "METRIC_GROUP_BY_LABEL_MISSING", "observationId", observationId,
                                "groupId", group.get("id"), "label", key,
                                "message", "The observation does not contain a label required by this group's groupBy rule."));
                    }
                }
                if (groupByComplete) {
                    Map<String, Object> data = objectOrEmpty(observation.get("data"));
                    Map<String, Object> execution = objectOrEmpty(objectOrEmpty(observation.get("acquisition")).get("execution"));
                    Map<String, Object> assignment = fields("observationId", observationId, "groupId", group.get("id"),
                            "title", group.get("title"), "order", group.get("order"), "display", group.get("display"),
                            "labels", labels, "groupBy", groupedBy, "status", data.get("state"),
                            "freshness", data.get("freshness"), "observedAt", execution.get("completedAt"));
                    if (data.containsKey("value")) assignment.put("value", data.get("value"));
                    assignments.add(assignment);
                } else unassigned.add(fields("observationId", observationId, "metricId", metricId, "sourceId", sourceId,
                        "labels", labels, "reason", "GROUP_BY_LABEL_MISSING"));
            }
        }
        return fields("schemaVersion", "att-sut-metrics-group-view/v1", "assignments", assignments,
                "unassigned", unassigned, "diagnostics", diagnostics);
    }

    private List<String> metricGroupIds(Map<String, Object> sidecar, Map<String, Object> snapshot) {
        return listOfMaps(groupView(sidecar, listOfMaps(snapshot.get("groups"))).get("assignments")).stream()
                .map(assignment -> String.valueOf(assignment.get("groupId")))
                .distinct().sorted().toList();
    }

    private static boolean groupMatches(Map<String, Object> group, String metricId, String sourceId,
                                        Map<String, String> labels) {
        Map<String, Object> match = objectOrEmpty(group.get("match"));
        List<String> metricIds = listOfStrings(match.get("metricIds"));
        if (!metricIds.isEmpty() && !metricIds.contains(metricId)) return false;
        List<String> sourceIds = listOfStrings(match.get("sourceIds"));
        if (!sourceIds.isEmpty() && !sourceIds.contains(sourceId)) return false;
        for (Map.Entry<String, Object> entry : objectOrEmpty(match.get("labels")).entrySet())
            if (!String.valueOf(entry.getValue()).equals(labels.get(entry.getKey()))) return false;
        return true;
    }

    private static boolean groupsMayOverlap(Map<String, Object> left, Map<String, Object> right) {
        Map<String, Object> leftMatch = objectOrEmpty(left.get("match"));
        Map<String, Object> rightMatch = objectOrEmpty(right.get("match"));
        if (!criteriaMayOverlap(leftMatch.get("metricIds"), rightMatch.get("metricIds"))) return false;
        if (!criteriaMayOverlap(leftMatch.get("sourceIds"), rightMatch.get("sourceIds"))) return false;
        Map<String, Object> leftLabels = objectOrEmpty(leftMatch.get("labels"));
        Map<String, Object> rightLabels = objectOrEmpty(rightMatch.get("labels"));
        for (Map.Entry<String, Object> entry : leftLabels.entrySet())
            if (rightLabels.containsKey(entry.getKey()) && !java.util.Objects.equals(entry.getValue(), rightLabels.get(entry.getKey())))
                return false;
        return true;
    }

    private static boolean criteriaMayOverlap(Object left, Object right) {
        List<String> leftValues = listOfStrings(left), rightValues = listOfStrings(right);
        return leftValues.isEmpty() || rightValues.isEmpty()
                || leftValues.stream().anyMatch(rightValues::contains);
    }

    private static void validateGroupSelection(List<Map<String, Object>> groups) {
        for (int i = 0; i < groups.size(); i++) for (int j = i + 1; j < groups.size(); j++)
            if (groupsMayOverlap(groups.get(i), groups.get(j)))
                throw new IllegalArgumentException("Selected Metric Groups may overlap: " + groups.get(i).get("id")
                        + " and " + groups.get(j).get("id") + ". Refine their exact metric, source, or label matches.");
    }

    private static Map<String, String> stringMap(Object raw) {
        Map<String, String> result = new LinkedHashMap<>();
        objectOrEmpty(raw).forEach((key, value) -> { if (value instanceof String text) result.put(key, text); });
        return result;
    }

    Map<String, Object> writeOfflineReportEvidence(String jobId, Path reportRoot) throws Exception {
        Map<String, Object> collection = collectionStatus(jobId);
        String state = String.valueOf(collection.getOrDefault("state", "UNAVAILABLE"));
        Map<String, Object> snapshot = snapshotForJob(jobId);
        Path observationsRoot = reportRoot.resolve("report/v2/sut-metrics/observations").normalize();
        if (!observationsRoot.startsWith(reportRoot.normalize())) throw new IllegalArgumentException("Invalid offline report path.");
        Files.createDirectories(observationsRoot);
        List<Map<String, Object>> observations = new ArrayList<>();
        long totalBytes = 0L;
        if (snapshot != null && Set.of("READY", "PARTIAL", "UNAVAILABLE", "FAILED").contains(state)) {
            List<Map<String, Object>> files = listOfMaps(collection.get("files"));
            if (files.size() > MAX_EXPANDED_QUERIES) throw new IllegalStateException("The SUT report exceeds its file count limit.");
            int index = 0;
            for (Map<String, Object> file : files) {
                byte[] sourceBytes = readSeriesBytes(jobId, file);
                Map<String, Object> sourceSeries = json.readValue(sourceBytes, Map.class);
                Map<String, Object> safeSeries = redactSeriesLabels(sourceSeries);
                byte[] reportBytes = json.writeValueAsBytes(safeSeries);
                if (reportBytes.length > MAX_SERIES_FILE_BYTES || totalBytes > artifactByteBudget(snapshot) - reportBytes.length)
                    throw new IllegalStateException("The SUT report exceeds its bounded observation budget.");
                totalBytes += reportBytes.length;
                String name = String.format(Locale.ROOT, "observation-%04d.json", index++);
                Path output = observationsRoot.resolve(name).normalize();
                if (!output.startsWith(observationsRoot)) throw new IllegalArgumentException("Invalid SUT report observation path.");
                Files.write(output, reportBytes);
                Map<String, Object> query = queryMetadataById(snapshot, String.valueOf(file.get("queryId")));
                List<Map<String, Object>> series = listOfMaps(safeSeries.get("series"));
                List<Map<String, Object>> preview = chartPreview(series, MAX_REPORT_PREVIEW_POINTS, String.valueOf(collection.get("step")));
                boolean businessCall = "business-call".equals(query.get("observationType"));
                int businessValueCount = safeSeries.get("value") instanceof Number value
                        && Double.isFinite(value.doubleValue()) ? 1
                        : (int) listOfMaps(safeSeries.get("labeledValues")).stream()
                                .filter(row -> row.get("value") instanceof Number value
                                        && Double.isFinite(value.doubleValue())).count();
                Map<String, Object> normalizedObservation = objectOrEmpty(safeSeries.get("observation"));
                Map<String, Object> normalizedWindow = objectOrEmpty(normalizedObservation.get("window"));
                Map<String, Object> normalizedAvailability = objectOrEmpty(normalizedObservation.get("availability"));
                Map<String, Object> reportWindow = businessCall
                        ? fields("startAt", normalizedWindow.getOrDefault("queryStart", normalizedWindow.get("executionFinishedAt")),
                                "endAt", normalizedWindow.getOrDefault("queryEnd", normalizedWindow.get("observedAt")),
                                "phaseWindows", List.of(), "observedAt", normalizedWindow.get("observedAt"),
                                "completedAt", normalizedWindow.get("completedAt"))
                        : fields("startAt", collection.get("windowStart"), "endAt", collection.get("windowEnd"),
                                "phaseWindows", listOfMaps(collection.get("phaseWindows")));
                Map<String, Object> quality = businessCall
                        ? fields("status", file.get("queryStatus"), "observationKind", normalizedObservation.get("kind"),
                                "sampling", query.get("sampling"), "quality", normalizedAvailability.get("quality"),
                                "collectionDurationMs", normalizedAvailability.get("collectionDurationMs"),
                                "mappingStatus", normalizedAvailability.get("mappingStatus"),
                                "unmatchedRowCount", normalizedAvailability.get("unmatchedRowCount"),
                                "callCount", normalizedAvailability.get("callCount"))
                        : fields("status", file.get("queryStatus"), "gapCount", objectOrEmpty(file.get("coverage")).get("gapCount"));
                Map<String, Object> offlineObservation = fields("schemaVersion", OFFLINE_OBSERVATION_SCHEMA,
                        "kind", businessCall ? "business-value" : "timeseries",
                        "source", fields("id", file.get("sourceId"), "name", query.get("sourceName")),
                        "metric", fields("id", file.get("metricId"), "name", file.get("title"),
                                "category", file.get("category"), "unit", file.get("unit")),
                        "profile", fields("id", file.get("profile"), "path", file.get("profilePath")),
                        "target", fields("id", file.get("targetId"), "type", file.get("targetType")),
                        "window", reportWindow,
                        "sampleResolution", businessCall ? null : collection.get("step"),
                        "coverage", businessCall ? fields("valueCount", businessValueCount) : file.get("coverage"),
                        "quality", quality,
                        "path", "report/v2/sut-metrics/observations/" + name,
                        "sourceSha256", file.get("sha256"), "sha256", sha256(reportBytes), "lengthBytes", reportBytes.length,
                        "seriesCount", file.get("seriesCount"), "sampleCount", file.get("sampleCount"),
                        "previewOmittedSeriesCount", Math.max(0, series.size() - preview.size()), "preview", preview);
                if (businessCall) {
                    offlineObservation.put("value", safeSeries.get("value"));
                    if (safeSeries.get("labeledValues") instanceof List<?> labeledValues)
                        offlineObservation.put("labeledValues", labeledValues);
                    offlineObservation.put("scope", query.get("scope"));
                    offlineObservation.put("workloadId", query.get("workloadId"));
                    offlineObservation.put("mixId", query.get("mixId"));
                    offlineObservation.put("callGroupId", query.getOrDefault("callGroupId", query.get("id")));
                    if (normalizedAvailability.get("callCount") instanceof Number)
                        offlineObservation.put("callCount", normalizedAvailability.get("callCount"));
                    if (normalizedAvailability.get("mappingStatus") instanceof String)
                        offlineObservation.put("mappingStatus", normalizedAvailability.get("mappingStatus"));
                    if (normalizedAvailability.get("unmatchedRowCount") instanceof Number)
                        offlineObservation.put("unmatchedRowCount", normalizedAvailability.get("unmatchedRowCount"));
                }
                List<Map<String, Object>> pinnedGroups = listOfMaps(snapshot.get("groups"));
                if (!pinnedGroups.isEmpty()) offlineObservation.put("groupView", groupView(safeSeries, pinnedGroups));
                observations.add(offlineObservation);
            }
        }
        byte[] sourceManifest = manifestBytes(jobId);
        String sourceManifestSha256 = sourceManifest == null ? null : sha256(sourceManifest);
        Map<String, Object> result = fields("schemaVersion", "att-load-offline-observations/v1", "jobId", jobId,
                "snapshotId", snapshot == null ? null : snapshot.get("snapshotId"), "state", state,
                "complete", Boolean.TRUE.equals(collection.get("complete")),
                "window", fields("startAt", collection.get("windowStart"), "endAt", collection.get("windowEnd"),
                        "phaseWindows", listOfMaps(collection.get("phaseWindows"))),
                "sampleResolution", collection.get("step"), "coverage", collection.get("coverage"),
                "queries", snapshot == null ? List.of() : queryMetadata(snapshot),
                "groups", snapshot == null ? List.of() : safeGroupMetadata(listOfMaps(snapshot.get("groups"))), "observations", observations,
                "diagnostics", safeReportDiagnostics(collection.get("diagnostics")),
                "sourceManifestSha256", sourceManifestSha256,
                "extensions", fields("thresholdVerdict", fields("schemaVersion", "att-load-verdict/v1",
                                "state", "NOT_PROVIDED", "reference", "load-verdict/v1/manifest.json"),
                        "correlation", fields("schemaVersion", "att-load-correlation/v1", "state", "NOT_INCLUDED"),
                        "futureObservationTypes", List.of("windowAggregate", "dimensionSeries")));
        byte[] manifestBytes = json.writerWithDefaultPrettyPrinter().writeValueAsBytes(result);
        if (manifestBytes.length > MAX_MANIFEST_BYTES) throw new IllegalStateException("The offline SUT report manifest exceeds its limit.");
        Path manifestPath = reportRoot.resolve("report/v2/sut-metrics/manifest.json");
        Files.createDirectories(manifestPath.getParent());
        Files.write(manifestPath, manifestBytes);
        return result;
    }

    private byte[] manifestBytes(String jobId) throws Exception {
        Path manifest = jobMetricsDirectory(jobId).resolve("manifest.json");
        if (!Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(manifest)
                || Files.size(manifest) > MAX_MANIFEST_BYTES) return null;
        return Files.readAllBytes(manifest);
    }

    private byte[] readSeriesBytes(String jobId, Map<String, Object> entry) throws Exception {
        String relative = String.valueOf(entry.get("path"));
        if (!relative.matches("series-[0-9]{4}\\.json")) throw new IllegalArgumentException("Unsafe SUT Metrics sidecar path.");
        Path root = jobMetricsDirectory(jobId).toRealPath(), file = root.resolve(relative).normalize();
        if (!file.startsWith(root) || Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                || Files.size(file) != ((Number) entry.get("lengthBytes")).longValue()
                || Files.size(file) > MAX_SERIES_FILE_BYTES || !sha256(file).equals(entry.get("sha256")))
            throw new IllegalStateException("SUT Metrics companion sidecar failed integrity verification.");
        byte[] bytes = Files.readAllBytes(file);
        if (!sha256(bytes).equals(entry.get("sha256"))) throw new IllegalStateException("SUT Metrics companion sidecar changed during report publication.");
        return bytes;
    }

    private static Map<String, Object> queryMetadataById(Map<String, Object> snapshot, String id) {
        for (Map<String, Object> query : queryMetadata(snapshot)) if (id.equals(query.get("id"))) return query;
        return Map.of();
    }

    private static Map<String, Object> redactSeriesLabels(Map<String, Object> original) {
        Map<String, Object> safe = new LinkedHashMap<>(original);
        if (original.containsKey("series")) {
            List<Map<String, Object>> series = new ArrayList<>();
            for (Map<String, Object> row : listOfMaps(original.get("series"))) {
                Map<String, Object> copy = new LinkedHashMap<>(row), labels = new LinkedHashMap<>();
                objectOrEmpty(row.get("labels")).forEach((key, value) -> {
                    String label = String.valueOf(key);
                    if (label.matches("(?i).*(token|secret|password|credential|authorization|api[_-]?key).*")) labels.put(label, "[REDACTED]");
                    else if (value instanceof String text && text.length() <= 256 && !hasControl(text)) labels.put(label, text);
                });
                copy.put("labels", labels);
                series.add(copy);
            }
            safe.put("series", series);
        }
        if (original.containsKey("labeledValues")) {
            List<Map<String, Object>> values = new ArrayList<>();
            for (Map<String, Object> row : listOfMaps(original.get("labeledValues"))) {
                Map<String, Object> labels = new LinkedHashMap<>();
                objectOrEmpty(row.get("labels")).forEach((key, value) -> {
                    String label = String.valueOf(key);
                    if (label.matches("(?i).*(token|secret|password|credential|authorization|api[_-]?key).*")) labels.put(label, "[REDACTED]");
                    else if (value instanceof String text && text.length() <= 512 && !hasControl(text)) labels.put(label, text);
                });
                Map<String, Object> safeValue = fields("labels", labels, "value", row.get("value"));
                String state = nullableText(row.get("state"));
                if (state != null && Set.of("AVAILABLE", "PARTIAL", "NO_DATA", "UNAVAILABLE", "NOT_EVALUATED").contains(state))
                    safeValue.put("state", state);
                List<Map<String, Object>> diagnostics = listOfMaps(row.get("diagnostics")).stream()
                        .filter(diagnostic -> diagnostic.get("code") instanceof String code
                                && code.matches("[A-Z][A-Z0-9_]{0,79}")
                                && diagnostic.get("message") instanceof String message
                                && message.length() <= 240 && !hasControl(message))
                        .limit(8).map(diagnostic -> fields("code", diagnostic.get("code"), "message", diagnostic.get("message")))
                        .toList();
                if (!diagnostics.isEmpty()) safeValue.put("diagnostics", diagnostics);
                values.add(safeValue);
            }
            safe.put("labeledValues", values);
        }
        return safe;
    }

    private static List<Map<String, Object>> applyMetricSourceLabelMapping(
            List<Map<String, Object>> series, Map<String, Object> snapshot, Map<String, Object> query)
            throws PrometheusOutputRoutingException {
        String sourceId = metricSourceId(query);
        if (sourceId == null) return series;
        Map<String, Object> source = listOfMaps(snapshot.get("metricSources")).stream()
                .filter(candidate -> sourceId.equals(candidate.get("id"))).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("The pinned Metric Source was not found while applying its label mapping."));
        if (!(source.get("mapping") instanceof Map<?, ?>)) return series;
        Map<String, Object> mapping = objectOrEmpty(source.get("mapping"));
        Map<String, Object> labelMapping = objectOrEmpty(mapping.get("labels"));
        List<String> retainedLabels = mapping.get("labels") instanceof Map<?, ?>
                ? listOfStrings(labelMapping.get("retain"))
                : listOfStrings(mapping.get("allowedLabels"));
        List<Map<String, Object>> filtered = new ArrayList<>(series.size());
        Map<String, String> originalByProjectedIdentity = new LinkedHashMap<>();
        for (Map<String, Object> row : series) {
            Map<String, Object> copy = new LinkedHashMap<>(row);
            Map<String, Object> labels = new LinkedHashMap<>();
            Map<String, Object> original = objectOrEmpty(row.get("labels"));
            for (String label : retainedLabels) {
                Object raw = original.get(label);
                if (raw == null) continue;
                if (!(raw instanceof String value) || value.isEmpty() || value.length() > 512 || hasControl(value))
                    throw new PrometheusOutputRoutingException("METRIC_LABEL_VALUE_INVALID",
                            "A retained Prometheus label has an empty, non-text, overlong, or invalid value.");
                labels.put(label, value);
            }
            String projected = canonicalLabels(stringMap(labels));
            String originalIdentity = canonicalLabels(stringMap(original));
            String prior = originalByProjectedIdentity.putIfAbsent(projected, originalIdentity);
            if (prior != null && !prior.equals(originalIdentity))
                throw new PrometheusOutputRoutingException("METRIC_LABEL_RETENTION_COLLISION",
                        "The configured label retention merges distinct Prometheus series. Retain another discriminator label.");
            if (prior != null)
                throw new PrometheusOutputRoutingException("METRIC_LABEL_DUPLICATE_SERIES",
                        "Prometheus returned duplicate series with the same retained label identity.");
            copy.put("labels", labels);
            filtered.add(copy);
        }
        return filtered;
    }

    private static List<Map<String, Object>> chartPreview(List<Map<String, Object>> series, int maximum, String sampleResolution) {
        if (series.isEmpty() || maximum < 1) return List.of();
        int shownSeries = Math.min(series.size(), Math.min(MAX_REPORT_PREVIEW_SERIES, maximum));
        int pointsPerSeries = Math.max(1, maximum / shownSeries);
        long expectedStepMillis;
        try { expectedStepMillis = Math.multiplyExact(durationSeconds(sampleResolution, "sampleResolution"), 1000L); }
        catch (RuntimeException invalid) { expectedStepMillis = 0L; }
        List<Map<String, Object>> result = new ArrayList<>(shownSeries);
        for (int seriesIndex = 0; seriesIndex < shownSeries; seriesIndex++) {
            Map<String, Object> source = series.get(seriesIndex);
            List<Map<String, Object>> samples = listOfMaps(source.get("samples"));
            if (samples.isEmpty()) {
                result.add(fields("labels", objectOrEmpty(source.get("labels")), "samples", List.of()));
                continue;
            }
            int count = Math.min(samples.size(), pointsPerSeries);
            List<Integer> selected = new ArrayList<>(count);
            for (int point = 0; point < count; point++) {
                int index = count == 1 ? 0 : (int) Math.round(point * (samples.size() - 1.0) / (count - 1.0));
                if (selected.isEmpty() || selected.get(selected.size() - 1) != index) selected.add(index);
            }
            List<Map<String, Object>> previewSamples = new ArrayList<>(selected.size());
            int previousIndex = -1;
            for (int index : selected) {
                Map<String, Object> sample = samples.get(index);
                Map<String, Object> point = new LinkedHashMap<>();
                if (sample.get("timestamp") instanceof String timestamp) point.put("timestamp", timestamp);
                if (sample.get("timestampEpochMs") instanceof Number epoch) point.put("timestampEpochMs", epoch.longValue());
                if (sample.get("value") instanceof Number value && Double.isFinite(value.doubleValue())) point.put("value", value.doubleValue());
                point.put("gapBefore", previousIndex >= 0 && hasSampleGap(samples, previousIndex, index, expectedStepMillis));
                previewSamples.add(point);
                previousIndex = index;
            }
            result.add(fields("labels", objectOrEmpty(source.get("labels")), "samples", previewSamples));
        }
        return result;
    }

    private static boolean hasSampleGap(List<Map<String, Object>> samples, int previousSelected, int currentSelected,
                                        long expectedStepMillis) {
        if (expectedStepMillis < 1) return false;
        long gapThreshold = expectedStepMillis + expectedStepMillis / 2;
        for (int index = previousSelected + 1; index <= currentSelected; index++) {
            Object previous = samples.get(index - 1).get("timestampEpochMs");
            Object current = samples.get(index).get("timestampEpochMs");
            if (previous instanceof Number before && current instanceof Number after
                    && after.longValue() - before.longValue() > gapThreshold) return true;
        }
        return false;
    }

    private static List<Map<String, Object>> safeReportDiagnostics(Object value) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> item : listOfMaps(value)) {
            String code = String.valueOf(item.getOrDefault("code", "SUT_METRICS"));
            String message = String.valueOf(item.getOrDefault("message", "SUT Metrics data is incomplete."));
            if (code.length() > 80 || hasControl(code)) code = "SUT_METRICS";
            if (message.length() > 512 || message.contains("http://") || message.contains("https://") || hasControl(message))
                message = "SUT Metrics collection reported incomplete external evidence.";
            result.add(fields("code", code, "message", message));
        }
        return result;
    }

    Map<String, Object> livePreview(String jobId, String principal, boolean admin, Instant startedAt,
                                    String range, String step, String targetId, String profilePath) throws Exception {
        Map<String, Object> snapshot = snapshotForExecution(jobId);
        if (snapshot == null) return fields("schemaVersion", "att-sut-metrics-live/v1", "state", "DISABLED", "items", List.of());
        authorizeSnapshot(snapshot, principal, admin);
        List<Map<String, Object>> all = listOfMaps(snapshot.get("queries"));
        Instant now = Instant.now();
        if (startedAt == null) return fields("schemaVersion", "att-sut-metrics-live/v1", "state", "PENDING",
                "snapshotId", snapshot.get("snapshotId"), "queries", queryMetadata(snapshot), "items", List.of(), "message", "Live metrics begin when LOAD execution starts.");
        if (!Boolean.TRUE.equals(objectOrEmpty(snapshot.get("livePreview")).get("enabled")))
            return fields("schemaVersion", "att-sut-metrics-live/v1", "state", "DISABLED", "snapshotId", snapshot.get("snapshotId"), "items", List.of());
        long rangeSeconds = durationSeconds(range == null ? "15m" : range, "range");
        long stepSeconds = durationSeconds(step == null ? "30s" : step, "step");
        if (rangeSeconds < 60 || rangeSeconds > 4L * 60 * 60 || stepSeconds < 15 || stepSeconds > 300)
            throw new IllegalArgumentException("Live range must be 1m to 4h and step must be 15s to 5m.");
        if (targetId != null && !targetId.isBlank() && all.stream().noneMatch(query -> targetId.equals(query.get("targetId"))))
            throw new IllegalArgumentException("The selected SUT target is not part of this Job snapshot.");
        if (profilePath != null && !profilePath.isBlank() && all.stream().noneMatch(query -> profilePath.equals(query.get("profilePath"))))
            throw new IllegalArgumentException("The selected Metrics Profile is not part of this Job snapshot.");
        if (targetId != null && !targetId.isBlank()) all.removeIf(query -> !targetId.equals(query.get("targetId")));
        if (profilePath != null && !profilePath.isBlank()) all.removeIf(query -> !profilePath.equals(query.get("profilePath")));
        long roundedEnd = (now.getEpochSecond() / stepSeconds) * stepSeconds;
        Instant end = Instant.ofEpochSecond(roundedEnd);
        if (!startedAt.isBefore(end)) return fields("schemaVersion", "att-sut-metrics-live/v1", "state", "NO_DATA",
                "snapshotId", snapshot.get("snapshotId"), "queries", queryMetadata(snapshot), "items", List.of(),
                "windowStart", startedAt.toString(), "windowEnd", now.toString(), "stepSeconds", stepSeconds);
        Instant bucketStart = end.minusSeconds(rangeSeconds);
        Instant requestedStart = startedAt.isAfter(bucketStart) ? startedAt : bucketStart;
        long queryStartEpochSecond = ceilEpochSecond(requestedStart);
        if (!requestedStart.isBefore(end) || queryStartEpochSecond >= end.getEpochSecond()) return fields("schemaVersion", "att-sut-metrics-live/v1", "state", "NO_DATA",
                "snapshotId", snapshot.get("snapshotId"), "queries", queryMetadata(snapshot), "items", List.of(),
                "windowStart", requestedStart.toString(), "windowEnd", end.toString(), "stepSeconds", stepSeconds);
        // Use the exact second sent to query_range as the window/cache boundary so sub-second
        // progress timestamp jitter cannot split otherwise identical viewer requests.
        Instant start = Instant.ofEpochSecond(queryStartEpochSecond);
        if (all.isEmpty()) return fields("schemaVersion", "att-sut-metrics-live/v1", "state", "NO_DATA",
                "snapshotId", snapshot.get("snapshotId"), "queries", queryMetadata(snapshot), "items", List.of(),
                "windowStart", start.toString(), "windowEnd", end.toString(), "stepSeconds", stepSeconds);
        if (all.size() > 64) throw new IllegalArgumentException("Live preview exceeds the 64-query request budget.");
        queryRequestBudgets(snapshot, all, Duration.between(start, end).getSeconds());
        String key = String.valueOf(snapshot.get("snapshotId")) + ":" + start + ":" + end + ":" + stepSeconds + ":"
                + (targetId == null ? "*" : targetId) + ":" + (profilePath == null ? "*" : profilePath);
        Map<String, Object> cached = cachedPreview(key);
        if (cached != null) return cached;
        CompletableFuture<Map<String, Object>> flight;
        try {
            flight = previewFlights.computeIfAbsent(key, ignored -> CompletableFuture.supplyAsync(() -> {
                try { return collectPreview(snapshot, all, start, end, stepSeconds); }
                catch (Exception failure) { throw new java.util.concurrent.CompletionException(failure); }
            }, previews).thenApply(result -> {
                previewCache.put(key, new CacheEntry(System.nanoTime() + TimeUnit.SECONDS.toNanos(5), result));
                trimPreviewCache();
                return result;
            }));
        } catch (java.util.concurrent.RejectedExecutionException full) {
            throw new CapacityException("Live SUT Metrics capacity is full; retry shortly.");
        }
        flight.whenComplete((value, failure) -> previewFlights.remove(key, flight));
        try {
            return flight.get(35, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException failure) {
            Throwable cause = failure.getCause() == null ? failure : failure.getCause();
            if (cause instanceof Exception exception) throw exception;
            throw new IllegalStateException("Live SUT Metrics query failed.", cause);
        } catch (java.util.concurrent.TimeoutException timeout) {
            throw new SutMetricsTimeoutException("Live SUT Metrics query exceeded its time limit.");
        } finally { if (flight.isDone()) previewFlights.remove(key, flight); }
    }

    void jobFinished(String jobId, Instant startedAt, Instant finishedAt) {
        jobFinished(jobId, startedAt, finishedAt, List.of());
    }

    void jobFinished(String jobId, Instant startedAt, Instant finishedAt, List<Map<String, Object>> phaseWindows) {
        try {
            Map<String, Object> snapshot = snapshotForExecution(jobId);
            if (snapshot == null) return;
            if (startedAt == null || finishedAt == null || !finishedAt.isAfter(startedAt)) {
                updateState(jobId, "UNAVAILABLE", "A trustworthy LOAD execution window was not available.", List.of());
                return;
            }
            List<Map<String, Object>> snapshotQueries = listOfMaps(snapshot.get("queries"));
            boolean hasBusinessQueries = snapshotQueries.stream()
                    .anyMatch(query -> "business-call".equals(query.get("observationType")));
            boolean hasPrometheusQueries = snapshotQueries.stream()
                    .anyMatch(query -> !"business-call".equals(query.get("observationType")));
            boolean mixedQueries = hasBusinessQueries && hasPrometheusQueries;
            Instant start = hasPrometheusQueries
                    ? startedAt.minusSeconds(durationSeconds(String.valueOf(objectOrEmpty(snapshot.get("collection")).get("before")), "before"))
                    : startedAt;
            Instant end = hasPrometheusQueries
                    ? finishedAt.plusSeconds(durationSeconds(String.valueOf(objectOrEmpty(snapshot.get("collection")).get("after")), "after"))
                    : finishedAt;
            if (Duration.between(start, end).getSeconds() > MAX_COLLECTION_WINDOW_SECONDS) {
                updateState(jobId, "FAILED", "The requested collection window exceeds the 26-hour Job budget.", List.of()); return;
            }
            Map<String, Object> prior = collectionStatus(jobId);
            if (!"PENDING".equals(prior.get("state"))) return;
            if (!scheduledCollections.add(jobId)) return;
            if (scheduledCollections.size() > MAX_SCHEDULED_COLLECTIONS) {
                scheduledCollections.remove(jobId);
                updateState(jobId, "FAILED", "Post-run collection scheduling capacity is full.", List.of());
                return;
            }
            long stepSeconds = durationSeconds(String.valueOf(objectOrEmpty(snapshot.get("collection")).get("step")), "step");
            Instant eligibleAt = hasPrometheusQueries ? end.plusSeconds(stepSeconds) : finishedAt;
            List<Map<String, Object>> safePhases = normalizePhaseWindows(phaseWindows, startedAt, finishedAt);
            boolean alreadyScheduled = startedAt.toString().equals(prior.get("startedAt"))
                    && finishedAt.toString().equals(prior.get("finishedAt"))
                    && end.toString().equals(prior.get("windowEnd"))
                    && eligibleAt.toString().equals(prior.get("eligibleAt"));
            if (!alreadyScheduled || !prior.containsKey("collectionProgress")) {
                Map<String, Object> pending = new LinkedHashMap<>(prior);
                pending.putAll(fields("state", "PENDING", "complete", Boolean.FALSE, "startedAt", startedAt.toString(),
                        "finishedAt", finishedAt.toString(), "windowStart", start.toString(), "windowEnd", end.toString(),
                        "eligibleAt", eligibleAt.toString(), "step", objectOrEmpty(snapshot.get("collection")).get("step"),
                        "phaseWindows", safePhases,
                        "collectionProgress", fields(
                                "business", hasBusinessQueries && !"COMPLETE".equals(objectOrEmpty(prior.get("collectionProgress")).get("business")) ? "PENDING" : "COMPLETE",
                                "prometheus", hasPrometheusQueries && !"COMPLETE".equals(objectOrEmpty(prior.get("collectionProgress")).get("prometheus")) ? "PENDING" : "COMPLETE"),
                        "updatedAt", Instant.now().toString()));
                writeManifest(jobMetricsDirectory(jobId), pending);
            }
            Map<String, Object> progress = objectOrEmpty(collectionStatus(jobId).get("collectionProgress"));
            PostRunPhase phase = mixedQueries
                    ? ("COMPLETE".equals(progress.get("business")) ? PostRunPhase.PROMETHEUS : PostRunPhase.BUSINESS)
                    : PostRunPhase.ALL;
            Instant phaseEligibleAt = mixedQueries && phase == PostRunPhase.BUSINESS ? finishedAt : eligibleAt;
            long delayMillis = Math.max(0L, Duration.between(Instant.now(), phaseEligibleAt).toMillis());
            schedulePostRunPhase(jobId, snapshot, startedAt, finishedAt, start, end, eligibleAt,
                    safePhases, phase, mixedQueries, delayMillis);
        } catch (java.util.concurrent.RejectedExecutionException full) {
            scheduledCollections.remove(jobId);
            try { updateState(jobId, "FAILED", "Post-run collection scheduling capacity is full.", List.of()); }
            catch (Exception ignored) { }
        } catch (Exception failure) {
            scheduledCollections.remove(jobId);
            try { updateState(jobId, "FAILED", "Post-run SUT Metrics could not be scheduled.", List.of()); }
            catch (Exception ignored) { }
        }
    }

    private void schedulePostRunPhase(String jobId, Map<String, Object> snapshot, Instant startedAt,
                                     Instant finishedAt, Instant start, Instant end, Instant eligibleAt,
                                     List<Map<String, Object>> phaseWindows, PostRunPhase phase,
                                     boolean mixedQueries, long delayMillis) {
        try {
            collectionScheduler.schedule(() -> {
                try {
                    Map<String, Object> current = collectionStatus(jobId);
                    if (!"PENDING".equals(current.get("state"))) {
                        scheduledCollections.remove(jobId);
                        return;
                    }
                    current.put("state", "COLLECTING");
                    current.put("complete", Boolean.FALSE);
                    current.put("updatedAt", Instant.now().toString());
                    writeManifest(jobMetricsDirectory(jobId), current);
                    collectors.execute(() -> {
                        try {
                            collectPostRun(jobId, snapshot, startedAt, finishedAt, start, end,
                                    eligibleAt, phaseWindows, phase);
                            Map<String, Object> completed = collectionStatus(jobId);
                            if (mixedQueries && phase == PostRunPhase.BUSINESS
                                    && "PENDING".equals(completed.get("state"))
                                    && "COMPLETE".equals(objectOrEmpty(completed.get("collectionProgress")).get("business"))) {
                                long remainingDelay = Math.max(0L, Duration.between(Instant.now(), eligibleAt).toMillis());
                                schedulePostRunPhase(jobId, snapshot, startedAt, finishedAt, start, end,
                                        eligibleAt, phaseWindows, PostRunPhase.PROMETHEUS, true, remainingDelay);
                            } else {
                                scheduledCollections.remove(jobId);
                            }
                        } catch (Exception failure) {
                            try { updateState(jobId, "FAILED", "Post-run SUT Metrics collection could not be completed.", List.of()); }
                            catch (Exception ignored) { }
                            scheduledCollections.remove(jobId);
                        }
                    });
                } catch (java.util.concurrent.RejectedExecutionException full) {
                    try { updateState(jobId, "FAILED", "Post-run collection capacity is full; no collection worker was available.", List.of()); }
                    catch (Exception ignored) { }
                    scheduledCollections.remove(jobId);
                } catch (Exception failure) {
                    try { updateState(jobId, "FAILED", "Post-run SUT Metrics could not be scheduled.", List.of()); }
                    catch (Exception ignored) { }
                    scheduledCollections.remove(jobId);
                }
            }, delayMillis, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.RejectedExecutionException full) {
            try { updateState(jobId, "FAILED", "Post-run collection scheduling capacity is full.", List.of()); }
            catch (Exception ignored) { }
            scheduledCollections.remove(jobId);
        }
    }

    void authorizeSnapshot(Map<String, Object> snapshot, String principal, boolean admin) {
        if (admin) return;
        for (Map<String, Object> query : listOfMaps(snapshot.get("queries"))) {
            if ("business-call".equals(query.get("observationType"))) continue;
            Map<String, Object> source = source(String.valueOf(query.get("sourceId")));
            if (!sourceAllowed(source, principal)) throw new ServerRuntime.NotFoundException();
        }
    }

    private static List<Map<String, Object>> normalizePhaseWindows(List<Map<String, Object>> phases,
                                                                   Instant executionStart, Instant executionEnd) {
        if (phases == null || phases.isEmpty()) return List.of();
        List<Map<String, Object>> result = new ArrayList<>();
        Set<String> names = Set.of("RAMP_UP", "WARMUP", "STEADY", "RAMP_DOWN", "DRAIN");
        for (Map<String, Object> raw : phases) {
            if (result.size() >= 8) break;
            String name = nullableText(raw.get("phase"));
            Instant start = parseInstant(nullableText(raw.get("startAt")));
            Instant end = parseInstant(nullableText(raw.get("endAt")));
            if (!names.contains(name) || start == null || end == null || !end.isAfter(start)) continue;
            if (executionStart != null && start.isBefore(executionStart)) start = executionStart;
            if (executionEnd != null && end.isAfter(executionEnd)) end = executionEnd;
            if (!end.isAfter(start)) continue;
            boolean measured = raw.get("measured") instanceof Boolean value ? value
                    : Set.of("STEADY", "RAMP_DOWN").contains(name);
            result.add(fields("phase", name, "startAt", start.toString(), "endAt", end.toString(),
                    "durationMs", Duration.between(start, end).toMillis(), "measured", measured));
        }
        result.sort(Comparator.comparing(value -> String.valueOf(value.get("startAt"))));
        return result;
    }

    private static String observationFreshness(String lastSampleAt, Instant queryEnd, long stepSeconds) {
        if (lastSampleAt == null) return "UNKNOWN";
        try {
            return Instant.parse(lastSampleAt).isBefore(queryEnd.minusSeconds(Math.max(stepSeconds * 2, 30))) ? "STALE" : "FRESH";
        } catch (RuntimeException invalid) { return "UNKNOWN"; }
    }

    private static boolean coversPostRunBuffer(String lastSampleAt, Instant executionFinishedAt,
                                               Instant queryEnd, long stepSeconds) {
        if (lastSampleAt == null) return false;
        try {
            Instant latest = Instant.parse(lastSampleAt);
            return latest.isAfter(executionFinishedAt)
                    && !latest.isBefore(queryEnd.minusSeconds(Math.max(stepSeconds * 2, 30)));
        } catch (RuntimeException invalid) { return false; }
    }

    private void collectPostRun(String jobId, Map<String, Object> snapshot, Instant executionStartedAt,
                                Instant executionFinishedAt, Instant start, Instant end, Instant eligibleAt,
                                List<Map<String, Object>> phaseWindows, PostRunPhase phase) {
        List<Map<String, Object>> fileEntries = new ArrayList<>();
        List<Map<String, Object>> diagnostics = new ArrayList<>();
        long totalBytes = 0, totalSamples = 0, totalObservations = 0;
        long queriesSucceeded = 0, queriesFailed = 0, queriesEmpty = 0, queriesPartial = 0;
        long businessCallSubmitted = 0, businessCallStarted = 0, businessCallSucceeded = 0;
        long businessCallFailed = 0, businessCallTimedOut = 0, businessCallNativeTimedOut = 0;
        long businessCallBudgetTimedOut = 0, businessCallSkipped = 0, businessCallDurationMs = 0L;
        BusinessCallLimits callLimits = businessCallLimits;
        long stepSeconds = durationSeconds(String.valueOf(objectOrEmpty(snapshot.get("collection")).get("step")), "step");
        long afterSeconds = durationSeconds(String.valueOf(objectOrEmpty(snapshot.get("collection")).get("after")), "after");
        Map<String, Long> sourceSampleCounts = new HashMap<>();
        Path directory;
        try {
            directory = jobMetricsDirectory(jobId); Files.createDirectories(directory);
            List<Map<String, Object>> queries = listOfMaps(snapshot.get("queries"));
            queryRequestBudgets(snapshot, queries, Duration.between(start, end).getSeconds());
            Map<String, Object> previousManifest = collectionStatus(jobId);
            Map<String, Object> previousCoverage = objectOrEmpty(previousManifest.get("coverage"));
            fileEntries.addAll(listOfMaps(previousManifest.get("files")));
            diagnostics.addAll(listOfMaps(previousManifest.get("diagnostics")));
            Map<String, Map<String, Object>> queryById = new HashMap<>();
            for (Map<String, Object> query : queries) queryById.put(String.valueOf(query.get("id")), query);
            Map<String, Long> metricSourceArtifactBytes = new HashMap<>();
            Map<String, Long> metricSourceSampleCounts = new HashMap<>();
            Map<String, Long> metricSourceSeriesCounts = new HashMap<>();
            for (Map<String, Object> entry : fileEntries) {
                String metricSource = nullableText(entry.get("metricSourceId"));
                if (metricSource == null) {
                    Map<String, Object> query = queryById.get(String.valueOf(entry.get("queryId")));
                    if (query != null) metricSource = metricSourceId(query);
                }
                if (metricSource == null) continue;
                metricSourceArtifactBytes.merge(metricSource, nonNegativeLong(entry.get("lengthBytes")), Long::sum);
                metricSourceSampleCounts.merge(metricSource, fileEntryMetricSamples(entry), Long::sum);
                metricSourceSeriesCounts.merge(metricSource, fileEntryMetricSeries(entry), Long::sum);
            }
            totalBytes = previousCoverage.get("artifactBytes") instanceof Number value ? value.longValue() : 0L;
            totalSamples = previousCoverage.get("sampleCount") instanceof Number value ? value.longValue() : 0L;
            totalObservations = previousCoverage.get("observationCount") instanceof Number value
                    ? value.longValue() : manifestObservationCount(fileEntries);
            long maxObservations = profileBudget(snapshot, "maxObservations", Long.MAX_VALUE);
            long maxFetches = profileBudget(snapshot, "maxFetches", Long.MAX_VALUE);
            if (logicalFetchCount(queries, objectOrEmpty(snapshot.get("collection"))) > maxFetches)
                throw new CollectionBudgetExceededException("The pinned logical-fetch budget was exceeded.");
            if (queries.size() > maxObservations)
                throw new CollectionBudgetExceededException("The pinned observation budget was exceeded.");
            queriesSucceeded = previousCoverage.get("successfulQueries") instanceof Number value ? value.longValue() : 0L;
            queriesFailed = previousCoverage.get("failedQueries") instanceof Number value ? value.longValue() : 0L;
            queriesEmpty = previousCoverage.get("emptyQueries") instanceof Number value ? value.longValue() : 0L;
            queriesPartial = previousCoverage.get("partialQueries") instanceof Number value ? value.longValue() : 0L;
            businessCallSubmitted = previousCoverage.get("businessCallSubmitted") instanceof Number value ? value.longValue() : 0L;
            businessCallStarted = previousCoverage.get("businessCallStarted") instanceof Number value ? value.longValue() : 0L;
            businessCallSucceeded = previousCoverage.get("businessCallSucceeded") instanceof Number value ? value.longValue() : 0L;
            businessCallFailed = previousCoverage.get("businessCallFailed") instanceof Number value ? value.longValue() : 0L;
            businessCallTimedOut = previousCoverage.get("businessCallTimedOut") instanceof Number value ? value.longValue() : 0L;
            businessCallNativeTimedOut = previousCoverage.get("businessCallNativeTimedOut") instanceof Number value ? value.longValue() : 0L;
            businessCallBudgetTimedOut = previousCoverage.get("businessCallBudgetTimedOut") instanceof Number value ? value.longValue() : 0L;
            businessCallSkipped = previousCoverage.get("businessCallSkipped") instanceof Number value ? value.longValue() : 0L;
            businessCallDurationMs = previousCoverage.get("businessCallDurationMs") instanceof Number value ? value.longValue() : 0L;
            boolean hasPrometheusQueries = queries.stream()
                    .anyMatch(query -> !"business-call".equals(query.get("observationType")));
            boolean hasBusinessQueries = queries.stream()
                    .anyMatch(query -> "business-call".equals(query.get("observationType")));
            long businessAfterDrainFreshnessLimitMillis = MAX_BUSINESS_AFTER_DRAIN_FRESHNESS_DELAY_MILLIS;
            boolean businessCallStopped = false;
            long firstBusinessCallNanos = 0L;
            Map<String, BusinessCallResult> businessCallResults = new LinkedHashMap<>();
            Map<String, BusinessMappedRows> businessMappedRows = new LinkedHashMap<>();
            Map<String, Map<String, Object>> prometheusFetchResults = new LinkedHashMap<>();
            Map<String, Exception> prometheusFetchFailures = new LinkedHashMap<>();
            Set<String> skippedBusinessCallGroups = new HashSet<>();
            for (int index = 0; index < queries.size(); index++) {
                Map<String, Object> query = queries.get(index);
                boolean businessCall = "business-call".equals(query.get("observationType"));
                if (phase == PostRunPhase.BUSINESS && !businessCall
                        || phase == PostRunPhase.PROMETHEUS && businessCall) continue;
                if (totalObservations >= maxObservations) {
                    for (int skipped = index; skipped < queries.size(); skipped++) {
                        Map<String, Object> skippedQuery = queries.get(skipped);
                        boolean skippedBusinessCall = "business-call".equals(skippedQuery.get("observationType"));
                        if (phase == PostRunPhase.BUSINESS && !skippedBusinessCall
                                || phase == PostRunPhase.PROMETHEUS && skippedBusinessCall) continue;
                        queriesFailed++;
                        diagnostics.add(fields("queryId", skippedQuery.get("id"),
                                "code", skipped == index ? "OBSERVATION_BUDGET_EXCEEDED" : "QUERY_NOT_COLLECTED",
                                "message", skipped == index
                                        ? "The pinned Profile observation budget was reached."
                                        : "Collection stopped after the Profile observation budget was reached."));
                    }
                    break;
                }
                boolean businessCallSubmittedThisQuery = false;
                boolean businessCallSucceededThisQuery = false;
                boolean businessCallInvocationThisQuery = false;
                AtomicBoolean executionStarted = new AtomicBoolean();
                AtomicInteger callExecutionState = new AtomicInteger(BUSINESS_CALL_PENDING);
                AtomicReference<BusinessCallSession> activeSession = new AtomicReference<>();
                long callAttemptNanos = 0L;
                String callGroupId = businessCall
                        ? String.valueOf(query.getOrDefault("callGroupId", query.get("id"))) : null;
                try {
                    if (businessCall) {
                        BusinessCallResult callResult = businessCallResults.get(callGroupId);
                        Object rawValue;
                        if (callResult == null) {
                            long nowNanos = System.nanoTime();
                            if (firstBusinessCallNanos == 0L) firstBusinessCallNanos = nowNanos;
                            long elapsedBusinessMillis = TimeUnit.NANOSECONDS.toMillis(nowNanos - firstBusinessCallNanos);
                            if (businessCallStopped || businessCallSubmitted >= callLimits.maxCalls()
                                    || elapsedBusinessMillis >= callLimits.totalMillis()) {
                                boolean budgetExceeded = businessCallSubmitted >= callLimits.maxCalls()
                                        || elapsedBusinessMillis >= callLimits.totalMillis();
                                if (skippedBusinessCallGroups.add(callGroupId)) businessCallSkipped++;
                                businessCallStopped = true;
                                BusinessMetricOutputException skipped = new BusinessMetricOutputException(
                                        budgetExceeded ? "BUSINESS_CALL_BUDGET_EXCEEDED" : "BUSINESS_CALL_NOT_EXECUTED",
                                        "UNAVAILABLE", 0, "The configured business call was not executed.");
                                queriesFailed++;
                                diagnostics.add(fields("queryId", query.get("id"), "code", skipped.code(),
                                        "message", budgetExceeded
                                                ? "The per-Job business-call count or wall-clock budget was reached; remaining calls were skipped."
                                                : "This call was skipped after business-call collection was stopped."));
                                String metricSource = metricSourceId(query);
                                Map<String, Object> unavailable = writeUnavailableBusinessMetric(directory, index, query,
                                        snapshot, jobId, executionStartedAt, executionFinishedAt, phaseWindows, null, skipped, totalBytes,
                                        totalObservations, metricSource == null ? 0L : metricSourceArtifactBytes.getOrDefault(metricSource, 0L));
                                fileEntries.add(unavailable); totalBytes += ((Number) unavailable.get("lengthBytes")).longValue();
                                totalObservations += ((Number) unavailable.get("observationCount")).longValue();
                                if (metricSource != null) metricSourceArtifactBytes.merge(metricSource, nonNegativeLong(unavailable.get("lengthBytes")), Long::sum);
                                continue;
                            }
                            BusinessCallExecutor executor = businessCallExecutor;
                            businessCallInvocationThisQuery = true;
                            if (executor == null) throw new IllegalStateException("Server-owned business-call execution is unavailable.");
                            Map<String, Object> steady = phaseWindows.stream()
                                    .filter(window -> "STEADY".equals(window.get("phase"))).findFirst().orElse(null);
                            Instant steadyStart = steady == null ? null : parseInstant(nullableText(steady.get("startAt")));
                            Instant steadyEnd = steady == null ? null : parseInstant(nullableText(steady.get("endAt")));
                            callAttemptNanos = System.nanoTime();
                            long remainingMillis = callLimits.totalMillis()
                                    - TimeUnit.NANOSECONDS.toMillis(callAttemptNanos - firstBusinessCallNanos);
                            long callTimeoutMillis = Math.min(callLimits.callMillis(), remainingMillis);
                            if (callTimeoutMillis <= 0L) {
                                businessCallInvocationThisQuery = false;
                                if (skippedBusinessCallGroups.add(callGroupId)) businessCallSkipped++;
                                businessCallStopped = true;
                                BusinessMetricOutputException skipped = new BusinessMetricOutputException(
                                        "BUSINESS_CALL_BUDGET_EXCEEDED", "UNAVAILABLE", 0,
                                        "The collector wall-clock budget was reached.");
                                queriesFailed++;
                                diagnostics.add(fields("queryId", query.get("id"), "code", skipped.code(),
                                        "message", "The per-Job business-call wall-clock budget was reached; remaining calls were skipped."));
                                String metricSource = metricSourceId(query);
                                Map<String, Object> unavailable = writeUnavailableBusinessMetric(directory, index, query,
                                        snapshot, jobId, executionStartedAt, executionFinishedAt, phaseWindows, null, skipped, totalBytes,
                                        totalObservations, metricSource == null ? 0L : metricSourceArtifactBytes.getOrDefault(metricSource, 0L));
                                fileEntries.add(unavailable); totalBytes += ((Number) unavailable.get("lengthBytes")).longValue();
                                totalObservations += ((Number) unavailable.get("observationCount")).longValue();
                                if (metricSource != null) metricSourceArtifactBytes.merge(metricSource, nonNegativeLong(unavailable.get("lengthBytes")), Long::sum);
                                continue;
                            }
                            Future<Object> call = businessCallWorkers.submit(() -> {
                                BusinessCallSession metricSession = executor.open(jobId, snapshot);
                                activeSession.set(metricSession);
                                try (BusinessCallSession closeableSession = metricSession) {
                                    if (Thread.currentThread().isInterrupted()
                                            || !callExecutionState.compareAndSet(BUSINESS_CALL_PENDING, BUSINESS_CALL_EXECUTING)) {
                                        callExecutionState.set(BUSINESS_CALL_CANCELLED);
                                        throw new BusinessCallNotExecutedException();
                                    }
                                    Instant callStartedAt = Instant.now();
                                    executionStarted.set(true);
                                    return closeableSession.execute(query, executionStartedAt, executionFinishedAt,
                                            steadyStart, steadyEnd, callStartedAt);
                                }
                            });
                            businessCallSubmitted++; businessCallSubmittedThisQuery = true;
                            try { rawValue = call.get(callTimeoutMillis, TimeUnit.MILLISECONDS); }
                            catch (TimeoutException timeout) {
                                int previousState = callExecutionState.getAndSet(BUSINESS_CALL_CANCELLED);
                                call.cancel(true);
                                if (previousState == BUSINESS_CALL_EXECUTING)
                                    cancelBusinessCallSession(activeSession.get());
                                businessCallStopped = true;
                                throw new BusinessCallBudgetTimeoutException();
                            } catch (InterruptedException interrupted) {
                                int previousState = callExecutionState.getAndSet(BUSINESS_CALL_CANCELLED);
                                call.cancel(true);
                                if (previousState == BUSINESS_CALL_EXECUTING)
                                    cancelBusinessCallSession(activeSession.get());
                                businessCallStopped = true;
                                Thread.currentThread().interrupt();
                                throw interrupted;
                            } catch (java.util.concurrent.ExecutionException failed) {
                                Throwable cause = failed.getCause() == null ? failed : failed.getCause();
                                if (cause instanceof Exception exception) throw exception;
                                throw new IllegalStateException("Business metric call failed.", cause);
                            }
                            Instant observedAt = Instant.now();
                            long callDurationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - callAttemptNanos);
                            callResult = new BusinessCallResult(rawValue, observedAt, callDurationMs, null,
                                    businessCallSubmittedThisQuery, executionStarted.get());
                            businessCallResults.put(callGroupId, callResult);
                            businessCallSucceededThisQuery = true;
                        } else {
                            if (callResult.failure() != null) throw callResult.failure();
                            rawValue = callResult.value();
                        }
                        BusinessMappedRows mappedRows = null;
                        if (Boolean.TRUE.equals(query.get("multiOutput"))) {
                            mappedRows = businessMappedRows.get(callGroupId);
                            if (mappedRows == null) {
                                mappedRows = mapBusinessRows(rawValue, queries.stream()
                                        .filter(candidate -> callGroupId.equals(candidate.getOrDefault("callGroupId", candidate.get("id"))))
                                        .toList(), snapshot);
                                businessMappedRows.put(callGroupId, mappedRows);
                            }
                        }
                        List<BusinessMetricValue> metricValues = Boolean.TRUE.equals(query.get("multiOutput"))
                                ? mappedBusinessMetricValues(query, mappedRows)
                                : List.of(new BusinessMetricValue(numericMetricValue(rawValue, nullableText(query.get("valuePath"))),
                                        "job".equals(query.get("scope")) ? "JOB_SHARED" : "USER_ATTRIBUTED", 0, Map.of(),
                                        "AVAILABLE", null, null));
                        String metricSource = metricSourceId(query);
                        long sourceSamples = metricSource == null ? 0L : metricSourceSampleCounts.getOrDefault(metricSource, 0L);
                        long sourceSeries = metricSource == null ? 0L : metricSourceSeriesCounts.getOrDefault(metricSource, 0L);
                        ensureMetricSourceSampleBudget(snapshot, query, sourceSamples, metricValues.size());
                        ensureMetricSourceSeriesBudget(snapshot, query, sourceSeries, metricValues.size());
                        long sourceBytes = metricSource == null ? 0L : metricSourceArtifactBytes.getOrDefault(metricSource, 0L);
                        Map<String, Object> fileEntry = writeBusinessMetricObservation(directory, index, query,
                                snapshot, jobId, executionStartedAt, executionFinishedAt, phaseWindows, rawValue,
                                callResult == null ? null : callResult.observedAt(),
                                callResult == null ? 0L : callResult.durationMs(),
                                businessAfterDrainFreshnessLimitMillis, metricValues, mappedRows, totalBytes,
                                totalObservations, sourceBytes);
                        totalBytes += ((Number) fileEntry.get("lengthBytes")).longValue();
                        totalObservations += ((Number) fileEntry.get("observationCount")).longValue();
                        if (metricSource != null) {
                            metricSourceSampleCounts.merge(metricSource, (long) metricValues.size(), Long::sum);
                            metricSourceSeriesCounts.merge(metricSource, (long) metricValues.size(), Long::sum);
                            metricSourceArtifactBytes.merge(metricSource, nonNegativeLong(fileEntry.get("lengthBytes")), Long::sum);
                        }
                        queriesSucceeded++;
                        if (Set.of("PARTIAL", "STALE").contains(fileEntry.get("queryStatus"))) queriesPartial++;
                        fileEntries.add(fileEntry);
                        continue;
                    }
                    Map<String, Object> source = snapshotSource(snapshot, String.valueOf(query.get("sourceId")));
                    String fetchId = String.valueOf(query.getOrDefault("fetchId", query.get("id")));
                    List<Map<String, Object>> fetchMembers = queries.stream()
                            .filter(candidate -> fetchId.equals(String.valueOf(candidate.getOrDefault("fetchId", candidate.get("id")))))
                            .toList();
                    validatePrometheusOutputRouting(fetchMembers);
                    Exception priorFetchFailure = prometheusFetchFailures.get(fetchId);
                    if (priorFetchFailure != null) throw priorFetchFailure;
                    Map<String, Object> fetched = prometheusFetchResults.get(fetchId);
                    if (fetched == null) {
                        try {
                            fetched = collectQuery(source, query, start, end, stepSeconds);
                            prometheusFetchResults.put(fetchId, fetched);
                        } catch (Exception fetchFailure) {
                            prometheusFetchFailures.put(fetchId, fetchFailure);
                            throw fetchFailure;
                        }
                    }
                    Map<String, Object> value = routePrometheusOutput(fetched, query, fetchMembers, start, end, stepSeconds);
                List<Map<String, Object>> series = applyMetricSourceLabelMapping(
                            listOfMaps(value.get("series")), snapshot, query);
                    int sampleCount = ((Number) value.get("sampleCount")).intValue();
                    Map<String, Object> coverage = object(value.get("coverage"), "coverage");
                    String metricSource = metricSourceId(query);
                    long sourceSamples = metricSource == null ? 0L : metricSourceSampleCounts.getOrDefault(metricSource, 0L);
                    long sourceSeries = metricSource == null ? 0L : metricSourceSeriesCounts.getOrDefault(metricSource, 0L);
                    ensureMetricSourceSampleBudget(snapshot, query, sourceSamples, sampleCount);
                    ensureMetricSourceSeriesBudget(snapshot, query, sourceSeries, series.size());
                    long sourceBytes = metricSource == null ? 0L : metricSourceArtifactBytes.getOrDefault(metricSource, 0L);
                    String lastSampleAt = nullableText(coverage.get("lastSampleAt"));
                    boolean afterObserved = afterSeconds == 0
                            || coversPostRunBuffer(lastSampleAt, executionFinishedAt, end, stepSeconds);
                    boolean queryPartial = sampleCount > 0 && !afterObserved;
                    String sourceId = String.valueOf(query.get("sourceId"));
                    long sourceTotalSamples = sourceSampleCounts.getOrDefault(sourceId, 0L) + sampleCount;
                    long jobSamples = totalSamples + sampleCount;
                    if (sourceTotalSamples > sourceInt(source, "maxSamplesPerJob")) throw new CollectionBudgetExceededException("The Data Source per-Job sample budget was exceeded.");
                    if (jobSamples > MAX_JOB_SAMPLES) throw new CollectionBudgetExceededException("The per-Job sample budget was exceeded.");
                    String queryStatus = series.isEmpty() ? "NO_DATA" : queryPartial ? "PARTIAL" : "READY";
                    List<Map<String, Object>> queryDiagnostics = queryPartial
                            ? List.of(fields("code", "POST_BUFFER_NOT_OBSERVED",
                                    "message", "The latest usable sample does not cover the configured post-run buffer within a two-step or 30-second freshness tolerance."))
                            : List.of();
                    if (!listOfMaps(value.get("routingDiagnostics")).isEmpty()) {
                        List<Map<String, Object>> combinedDiagnostics = new ArrayList<>(queryDiagnostics);
                        combinedDiagnostics.addAll(listOfMaps(value.get("routingDiagnostics")));
                        queryDiagnostics = combinedDiagnostics;
                    }
                    Map<String, Object> observation = fields("schemaVersion", OBSERVATION_SCHEMA,
                            "kind", "sampled-time-series", "effectiveBindingId", query.get("id"),
                            "source", fields("id", query.get("sourceId"), "name", query.get("sourceName"), "revision", query.get("sourceRevision")),
                            "profile", fields("id", query.get("profile"), "path", query.get("profilePath"), "revision", query.get("profileRevision")),
                            "target", fields("id", query.get("targetId"), "type", query.get("targetType"), "revision", query.get("targetRevision")),
                            "metric", fields("id", query.get("metricId"), "name", query.get("title"), "category", query.get("category"),
                                    "unit", query.get("unit"), "kind", query.get("kind")),
                            "window", fields("executionStartedAt", executionStartedAt.toString(), "executionFinishedAt", executionFinishedAt.toString(),
                                    "queryStart", start.toString(), "queryEnd", end.toString(), "step", stepSeconds + "s", "phaseWindows", phaseWindows),
                            "availability", fields("state", sampleCount == 0 ? "NO_DATA" : queryPartial ? "PARTIAL" : "AVAILABLE",
                                    "freshness", observationFreshness(lastSampleAt, end, stepSeconds), "coverage", coverage,
                                    "diagnostics", queryDiagnostics),
                            "provenance", fields("provider", "prometheus", "jobId", jobId,
                                    "snapshotId", snapshot.get("snapshotId"), "queryId", query.get("id")));
                    Map<String, Object> sidecar = fields("schemaVersion", OBSERVATION_SCHEMA, "queryId", query.get("id"),
                            "profile", query.get("profile"), "profilePath", query.get("profilePath"),
                            "sourceId", query.get("sourceId"), "sourceName", query.get("sourceName"),
                            "metricId", query.get("metricId"), "title", query.get("title"),
                            "category", query.get("category"), "kind", query.get("kind"), "targetId", query.get("targetId"),
                            "targetType", query.get("targetType"), "unit", query.get("unit"), "observation", observation,
                            "series", series);
                    Long requestCount = value.get("requestCount") instanceof Number count ? count.longValue() : null;
                    Map<String, Object> sidecarV2 = withNormalizedObservationsV2(sidecar, snapshot, jobId, requestCount);
                    long observationCount = sidecarObservationCount(sidecarV2);
                    ensureObservationBudget(snapshot, totalObservations, observationCount);
                    byte[] bytes = json.writeValueAsBytes(sidecarV2);
                    if (bytes.length > MAX_SERIES_FILE_BYTES || totalBytes > artifactByteBudget(snapshot) - bytes.length)
                        throw new CollectionBudgetExceededException("The per-Job SUT Metrics artifact budget was exceeded.");
                    ensureMetricSourceArtifactBudget(snapshot, query, sourceBytes, bytes.length);
                    String name = String.format(Locale.ROOT, "series-%04d.json", index);
                    Path path = directory.resolve(name); atomicBytes(path, bytes); totalBytes += bytes.length;
                    totalObservations += observationCount;
                    if (metricSource != null) {
                        metricSourceSampleCounts.merge(metricSource, (long) sampleCount, Long::sum);
                        metricSourceSeriesCounts.merge(metricSource, (long) series.size(), Long::sum);
                        metricSourceArtifactBytes.merge(metricSource, (long) bytes.length, Long::sum);
                    }
                    totalSamples = jobSamples; sourceSampleCounts.put(sourceId, sourceTotalSamples);
                    if (series.isEmpty()) queriesEmpty++;
                    else queriesSucceeded++;
                    if (queryPartial) queriesPartial++;
                    fileEntries.add(fields("queryId", query.get("id"), "metricSourceId", query.get("metricSourceId"),
                            "metricId", query.get("metricId"), "title", query.get("title"),
                            "profile", query.get("profile"), "profilePath", query.get("profilePath"), "category", query.get("category"),
                            "targetId", query.get("targetId"), "targetType", query.get("targetType"),
                            "sourceId", query.get("sourceId"), "unit", query.get("unit"), "path", name,
                            "lengthBytes", bytes.length, "sha256", sha256(bytes), "sampleCount", sampleCount,
                            "seriesCount", series.size(), "observationCount", observationCount,
                            "coverage", coverage, "queryStatus", queryStatus,
                            "groupIds", metricGroupIds(sidecarV2, snapshot)));
                    diagnostics.addAll(queryDiagnostics.stream().map(diagnostic -> fields("queryId", query.get("id"),
                            "code", diagnostic.get("code"), "message", diagnostic.get("message"))).toList());
                } catch (CollectionBudgetExceededException budget) {
                    queriesFailed++;
                    diagnostics.add(fields("queryId", query.get("id"), "code", "QUERY_BUDGET_EXCEEDED", "message", safeFailureMessage(budget)));
                    for (int skipped = index + 1; skipped < queries.size(); skipped++) {
                        queriesFailed++;
                        diagnostics.add(fields("queryId", queries.get(skipped).get("id"), "code", "QUERY_NOT_COLLECTED",
                                "message", "Collection stopped after a configured Job budget was reached."));
                    }
                    break;
                } catch (Exception failure) {
                    queriesFailed++;
                    if (businessCall && businessCallInvocationThisQuery && !businessCallResults.containsKey(callGroupId))
                        businessCallResults.put(callGroupId, new BusinessCallResult(null, Instant.now(),
                                callAttemptNanos == 0L ? 0L : TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - callAttemptNanos),
                                failure, businessCallSubmittedThisQuery, executionStarted.get()));
                    if (businessCall && businessCallInvocationThisQuery && (failure instanceof TimeoutException
                            || failure instanceof BusinessCallNativeTimeoutException)) {
                        businessCallTimedOut++;
                        if (failure instanceof BusinessCallBudgetTimeoutException) businessCallBudgetTimedOut++;
                        else businessCallNativeTimedOut++;
                        businessCallStopped = true;
                    }
                    if (businessCall && businessCallInvocationThisQuery && failure instanceof InterruptedException) businessCallStopped = true;
                    diagnostics.add(fields("queryId", query.get("id"),
                            "code", businessCall ? safeBusinessCallFailureCode(failure) : safeFailureCode(failure),
                            "message", businessCall ? safeBusinessCallFailureMessage(failure) : safeFailureMessage(failure)));
                    String metricSource = metricSourceId(query);
                    long sourceBytes = metricSource == null ? 0L : metricSourceArtifactBytes.getOrDefault(metricSource, 0L);
                    if (businessCall) {
                        try {
                            BusinessCallResult callResult = businessCallResults.get(callGroupId);
                            Map<String, Object> unavailable = writeUnavailableBusinessMetric(directory, index, query,
                                    snapshot, jobId, executionStartedAt, executionFinishedAt, phaseWindows, callResult, failure,
                                    totalBytes, totalObservations, sourceBytes);
                            fileEntries.add(unavailable);
                            totalBytes += ((Number) unavailable.get("lengthBytes")).longValue();
                            totalObservations += ((Number) unavailable.get("observationCount")).longValue();
                            if (metricSource != null) metricSourceArtifactBytes.merge(metricSource, nonNegativeLong(unavailable.get("lengthBytes")), Long::sum);
                        } catch (Exception artifactFailure) {
                            diagnostics.add(fields("queryId", query.get("id"), "code", "BUSINESS_METRIC_ARTIFACT_FAILED",
                                    "message", "The unavailable business metric result could not be stored within the artifact budget."));
                        }
                    } else {
                        try {
                            Map<String, Object> unavailable = writeUnavailablePrometheusMetric(directory, index, query,
                                    snapshot, jobId, executionStartedAt, executionFinishedAt, start, end, stepSeconds,
                                    failure, totalBytes, totalObservations, sourceBytes);
                            fileEntries.add(unavailable);
                            totalBytes += ((Number) unavailable.get("lengthBytes")).longValue();
                            totalObservations += ((Number) unavailable.get("observationCount")).longValue();
                            if (metricSource != null) metricSourceArtifactBytes.merge(metricSource, nonNegativeLong(unavailable.get("lengthBytes")), Long::sum);
                        } catch (Exception artifactFailure) {
                            diagnostics.add(fields("queryId", query.get("id"), "code", "PROMETHEUS_ARTIFACT_FAILED",
                                    "message", "The unavailable metric observation could not be stored within the artifact budget."));
                        }
                    }
                } finally {
                    if (businessCall && businessCallInvocationThisQuery) {
                        if (businessCallSucceededThisQuery) businessCallSucceeded++;
                        else businessCallFailed++;
                        if (businessCallSubmittedThisQuery) {
                            if (executionStarted.get()) businessCallStarted++;
                            BusinessCallResult result = businessCallResults.get(callGroupId);
                            businessCallDurationMs += result == null
                                    ? TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - callAttemptNanos)
                                    : result.durationMs();
                        }
                    }
                }
            }
            Map<String, Object> progress = new LinkedHashMap<>(objectOrEmpty(previousManifest.get("collectionProgress")));
            if (phase == PostRunPhase.ALL) {
                progress.put("business", "COMPLETE");
                progress.put("prometheus", "COMPLETE");
            } else if (phase == PostRunPhase.BUSINESS) progress.put("business", "COMPLETE");
            else progress.put("prometheus", "COMPLETE");
            boolean waitingForPrometheusBuffer = phase == PostRunPhase.BUSINESS && hasBusinessQueries && hasPrometheusQueries;
            String state = waitingForPrometheusBuffer ? "PENDING"
                    : queriesFailed > 0 ? (queriesSucceeded == 0 ? "FAILED" : "PARTIAL")
                    : queriesSucceeded == 0 ? "UNAVAILABLE" : queriesEmpty > 0 || queriesPartial > 0 ? "PARTIAL" : "READY";
            Map<String, Object> manifest = fields("schemaVersion", COLLECTION_SCHEMA, "state", state,
                    "complete", "READY".equals(state), "jobId", jobId, "snapshotId", snapshot.get("snapshotId"),
                    "startedAt", executionStartedAt.toString(), "finishedAt", executionFinishedAt.toString(), "windowStart", start.toString(),
                    "windowEnd", end.toString(), "eligibleAt", eligibleAt.toString(), "step", objectOrEmpty(snapshot.get("collection")).get("step"),
                    "phaseWindows", phaseWindows, "collectionProgress", progress,
                    "coverage", fields("queryCount", queries.size(), "successfulQueries", queriesSucceeded,
                            "emptyQueries", queriesEmpty, "partialQueries", queriesPartial, "failedQueries", queriesFailed, "sampleCount", totalSamples,
                            "businessCallCount", businessCallStarted, "businessCallSubmitted", businessCallSubmitted,
                            "businessCallStarted", businessCallStarted, "businessCallSucceeded", businessCallSucceeded,
                            "businessCallFailed", businessCallFailed, "businessCallTimedOut", businessCallTimedOut,
                            "businessCallNativeTimedOut", businessCallNativeTimedOut,
                            "businessCallBudgetTimedOut", businessCallBudgetTimedOut,
                            "businessCallSkipped", businessCallSkipped, "businessCallDurationMs", businessCallDurationMs,
                            "artifactBytes", totalBytes, "observationCount", totalObservations), "queries", queryMetadata(snapshot), "files", fileEntries,
                    "diagnostics", diagnostics);
            writeManifest(directory, manifest);
        } catch (Exception failure) {
            try { updateState(jobId, "FAILED", safeFailureMessage(failure), diagnostics); }
            catch (Exception ignored) { }
        }
    }

    static double numericMetricValue(Object raw, String valuePath) {
        Object value = valuePath == null ? raw : pathValue(raw, valuePath, true);
        if (valuePath == null && (raw instanceof Map<?, ?> || raw instanceof List<?>))
            throw new IllegalArgumentException("Business metric results with multiple fields or rows require an explicit valuePath.");
        if (!(value instanceof Number number) || !Double.isFinite(number.doubleValue()))
            throw new IllegalArgumentException("Business metric result must be one finite numeric scalar.");
        return number.doubleValue();
    }

    private static Object pathValue(Object raw, String path, boolean caseInsensitive) {
        Object value = raw instanceof List<?> ? fields("rows", raw) : raw;
        Matcher matcher = Pattern.compile("\\.?([A-Za-z_][A-Za-z0-9_]*)|\\[([0-9]{1,6})\\]").matcher(path);
        int position = 0;
        while (matcher.find()) {
            if (matcher.start() != position || matcher.start() == 0 && path.charAt(0) == '.')
                throw new IllegalArgumentException("Business metric value path is invalid.");
            if (matcher.group(1) != null) {
                if (!(value instanceof Map<?, ?> map)) throw new IllegalArgumentException("Business metric value path did not resolve through an object.");
                String wanted = matcher.group(1);
                Object next = map.get(wanted);
                if (next == null && caseInsensitive) for (Map.Entry<?, ?> entry : map.entrySet())
                    if (entry.getKey() instanceof String key && key.equalsIgnoreCase(wanted)) { next = entry.getValue(); break; }
                value = next;
                if (value == null) throw new IllegalArgumentException("Business metric value path did not resolve to a value.");
            } else {
                if (!(value instanceof List<?> list)) throw new IllegalArgumentException("Business metric value path did not resolve through a list.");
                int index = Integer.parseInt(matcher.group(2));
                if (index >= list.size()) throw new IllegalArgumentException("Business metric value path list index is out of range.");
                value = list.get(index);
            }
            position = matcher.end();
        }
        if (position != path.length()) throw new IllegalArgumentException("Business metric value path is invalid.");
        return value;
    }

    private static BusinessMappedRows mapBusinessRows(Object raw, List<Map<String, Object>> groupQueries,
                                                       Map<String, Object> snapshot) {
        Map<String, Object> mapping = objectOrEmpty(groupQueries.isEmpty() ? null : groupQueries.get(0).get("mapping"));
        Object rawRows;
        String rowsPath = String.valueOf(mapping.getOrDefault("rows", "rows"));
        String workloadColumn = nullableText(mapping.get("workloadColumn"));
        String mixColumn = nullableText(mapping.get("mixColumn"));
        boolean canonicalLabelMapping = mapping.get("labels") instanceof Map<?, ?>;
        Map<String, Object> labelColumns = canonicalLabelMapping
                ? objectOrEmpty(mapping.get("labels")) : objectOrEmpty(mapping.get("labelColumns"));
        Set<String> legacyAllowedLabels = new HashSet<>(listOfStrings(mapping.get("allowedLabels")));
        if (!canonicalLabelMapping && !labelColumns.isEmpty() && legacyAllowedLabels.isEmpty())
            return new BusinessMappedRows(Map.of(), Set.of(), Set.of(), Set.of(), 0,
                    "INVALID", "BUSINESS_MAPPING_INVALID");
        try {
            if (raw instanceof Map<?, ?> rawMap && !rawMap.containsKey("rows")
                    && "rows".equals(rowsPath) && workloadColumn == null && mixColumn == null
                    && labelColumns.isEmpty())
                rawRows = Collections.singletonList(rawMap);
            else rawRows = pathValue(raw, rowsPath, false);
        }
        catch (RuntimeException invalid) {
            return new BusinessMappedRows(Map.of(), Set.of(), Set.of(), Set.of(), 0, "INVALID", "BUSINESS_MAPPING_INVALID");
        }
        int rowCount = rawRows instanceof List<?> listValue ? listValue.size() : 0;
        Map<String, Object> sourceQuery = groupQueries.isEmpty() ? Map.of() : groupQueries.get(0);
        int rowLimit = (int) metricSourceLimit(snapshot, sourceQuery, "maxRows", MAX_BUSINESS_RESULT_ROWS);
        if (!(rawRows instanceof List<?> rows) || rows.size() > rowLimit) {
            boolean overLimit = rawRows instanceof List<?> && rowCount > rowLimit;
            return new BusinessMappedRows(Map.of(), Set.of(), Set.of(), Set.of(),
                    Math.min(rowCount, rowLimit), "INVALID",
                    overLimit ? "BUSINESS_MAPPING_ROW_LIMIT_EXCEEDED" : "BUSINESS_MAPPING_INVALID");
        }
        long sourceSeriesLimit = metricSourceLimit(snapshot, sourceQuery, "maxSeries", MAX_LABELLED_VALUES);
        long outputCount = groupQueries.stream().map(query -> String.valueOf(query.get("metricId"))).distinct().count();
        long plannedSeries = (long) rowCount * Math.max(1, outputCount);
        if (plannedSeries > sourceSeriesLimit) {
            return new BusinessMappedRows(Map.of(), Set.of(), Set.of(), Set.of(), rowCount,
                    "INVALID", "BUSINESS_MAPPING_SERIES_LIMIT_EXCEEDED");
        }
        Map<String, Map<String, Object>> expected = new LinkedHashMap<>();
        for (Map<String, Object> query : groupQueries)
            expected.putIfAbsent(String.valueOf(query.get("subjectKey")), query);
        Map<String, List<BusinessMappedRow>> mapped = new LinkedHashMap<>();
        Set<String> duplicates = new LinkedHashSet<>(), ambiguous = new LinkedHashSet<>(), invalid = new LinkedHashSet<>();
        int unmatched = 0;
        if (workloadColumn == null) {
            if (expected.size() != 1 || labelColumns.isEmpty() && rows.size() != 1)
                return new BusinessMappedRows(Map.of(), Set.of(), new LinkedHashSet<>(expected.keySet()), Set.of(), rows.size(),
                        "AMBIGUOUS", "BUSINESS_MAPPING_AMBIGUOUS");
            String subjectKey = expected.keySet().iterator().next();
            Set<String> labelIdentities = new HashSet<>();
            for (Object rawRow : rows) {
                if (!(rawRow instanceof Map<?, ?> rawMap)) { unmatched++; continue; }
                Map<String, Object> row;
                try { row = object(rawMap, "business metric row"); }
                catch (RuntimeException invalidRow) { unmatched++; continue; }
                if (!canonicalLabelMapping && !legacyAllowedLabels.isEmpty()
                        && !legacyAllowedLabels.containsAll(labelColumns.keySet())) { unmatched++; continue; }
                Map<String, String> labels = businessLabels(row, labelColumns);
                if (labels == null) { unmatched++; continue; }
                if (!labels.isEmpty() && !labelIdentities.add(canonicalLabels(labels))) {
                    duplicates.add(subjectKey);
                    continue;
                }
                mapped.computeIfAbsent(subjectKey, ignored -> new ArrayList<>())
                        .add(new BusinessMappedRow(row, labels));
            }
            Map<String, List<BusinessMappedRow>> frozen = freezeBusinessRows(mapped);
            String mappingStatus = unmatched > 0 ? "PARTIAL" : labelColumns.isEmpty()
                    ? "job".equals(expected.values().iterator().next().get("scope")) ? "JOB_SHARED" : "USER_ATTRIBUTED"
                    : "MAPPED";
            return new BusinessMappedRows(frozen, Set.copyOf(duplicates), Set.of(), Set.of(), unmatched,
                    mappingStatus, null);
        }
        for (Object rawRow : rows) {
            if (!(rawRow instanceof Map<?, ?> rawMap)) { unmatched++; continue; }
            Map<String, Object> row;
            try { row = object(rawMap, "business metric row"); }
            catch (RuntimeException invalidRow) { unmatched++; continue; }
            Object rawWorkload = row.get(workloadColumn);
            if (!(rawWorkload instanceof String workload) || workload.isEmpty()) { unmatched++; continue; }
            List<Map<String, Object>> workloadSubjects = expected.values().stream()
                    .filter(query -> workload.equals(query.get("workloadId"))).toList();
            if (workloadSubjects.isEmpty()) { unmatched++; continue; }
            List<Map<String, Object>> candidates;
            if (mixColumn == null) {
                candidates = workloadSubjects.stream().filter(query -> "workload".equals(query.get("scope"))).toList();
            } else {
                Object rawMix = row.get(mixColumn);
                String mix = rawMix instanceof String text && !text.isEmpty() ? text : null;
                if (mix == null) {
                    candidates = workloadSubjects.stream().filter(query -> "workload".equals(query.get("scope"))).toList();
                    if (candidates.isEmpty()) { unmatched++; continue; }
                } else candidates = workloadSubjects.stream().filter(query -> "mix".equals(query.get("scope"))
                        && mix.equals(query.get("mixId"))).toList();
            }
            if (candidates.size() != 1) {
                unmatched++;
                if (candidates.size() > 1)
                    for (Map<String, Object> query : candidates) ambiguous.add(String.valueOf(query.get("subjectKey")));
                continue;
            }
            String key = String.valueOf(candidates.get(0).get("subjectKey"));
            if (!canonicalLabelMapping && !legacyAllowedLabels.isEmpty()
                    && !legacyAllowedLabels.containsAll(labelColumns.keySet())) { unmatched++; continue; }
            Map<String, String> labels = businessLabels(row, labelColumns);
            if (labels == null) { unmatched++; continue; }
            if (mapped.putIfAbsent(key, new ArrayList<>(List.of(new BusinessMappedRow(row, labels)))) != null) {
                duplicates.add(key); mapped.remove(key); unmatched++;
            }
            else if (duplicates.contains(key)) unmatched++;
        }
        Set<String> invalidSubjects = new LinkedHashSet<>(); invalidSubjects.addAll(duplicates); invalidSubjects.addAll(ambiguous);
        String status = unmatched == 0 && invalidSubjects.isEmpty() ? "MAPPED" : "PARTIAL";
        return new BusinessMappedRows(freezeBusinessRows(mapped), Set.copyOf(duplicates), Set.copyOf(ambiguous),
                Set.copyOf(invalidSubjects), unmatched, status, null);
    }

    private static Map<String, List<BusinessMappedRow>> freezeBusinessRows(Map<String, List<BusinessMappedRow>> rows) {
        Map<String, List<BusinessMappedRow>> frozen = new LinkedHashMap<>();
        rows.forEach((key, value) -> frozen.put(key, List.copyOf(value)));
        return Map.copyOf(frozen);
    }

    private static Map<String, String> businessLabels(Map<String, Object> row, Map<String, Object> labelColumns) {
        if (labelColumns.isEmpty()) return Map.of();
        Map<String, String> labels = new java.util.TreeMap<>();
        for (Map.Entry<String, Object> entry : labelColumns.entrySet()) {
            Object raw = row.get(String.valueOf(entry.getValue()));
            if (!(raw instanceof String) && !(raw instanceof Number)) return null;
            String value = String.valueOf(raw);
            if (value.isEmpty() || value.length() > 512 || hasControl(value)) return null;
            labels.put(entry.getKey(), value);
        }
        return Map.copyOf(labels);
    }

    private static String canonicalLabels(Map<String, String> labels) {
        try { return ServerRuntime.JSON.writeValueAsString(new java.util.TreeMap<>(labels)); }
        catch (Exception impossible) { throw new IllegalStateException("Could not canonicalize bounded metric labels.", impossible); }
    }

    private static boolean targetBindingAllowsSubject(List<Map<String, Object>> bindings,
                                                      WorkloadSubject subject) {
        for (Map<String, Object> binding : bindings) {
            String type = String.valueOf(binding.get("type"));
            String id = String.valueOf(binding.get("id"));
            if ("workload".equals(type) && id.equals(subject.workloadId())) return true;
            if (subject.targetId() != null && id.equals(subject.targetId())
                    && ("target".equals(type) || type.equals(subject.targetType()))) return true;
        }
        return false;
    }

    private static List<BusinessMetricValue> mappedBusinessMetricValues(Map<String, Object> query,
                                                                          BusinessMappedRows mappedRows) throws BusinessMetricOutputException {
        String subjectKey = String.valueOf(query.get("subjectKey"));
        int unmatched = mappedRows.unmatchedRowCount();
        if (mappedRows.failureCode() != null)
            throw new BusinessMetricOutputException(mappedRows.failureCode(), mappedRows.status(), unmatched,
                    Set.of("BUSINESS_MAPPING_ROW_LIMIT_EXCEEDED", "BUSINESS_MAPPING_SERIES_LIMIT_EXCEEDED").contains(mappedRows.failureCode())
                            ? "The business metric result exceeds a configured Metric Source row, series, or sample limit."
                            : "The configured business metric row mapping is invalid.");
        if (mappedRows.duplicateSubjects().contains(subjectKey))
            throw new BusinessMetricOutputException("BUSINESS_MAPPING_DUPLICATE", "DUPLICATE", unmatched,
                    "More than one result row maps to this metric and Workload/mix subject.");
        if (mappedRows.ambiguousSubjects().contains(subjectKey))
            throw new BusinessMetricOutputException("BUSINESS_MAPPING_AMBIGUOUS", "AMBIGUOUS", unmatched,
                    "The result row does not identify one immutable Workload/mix subject.");
        List<BusinessMappedRow> rows = mappedRows.rowsBySubject().get(subjectKey);
        if (rows == null || rows.isEmpty())
            throw new BusinessMetricOutputException("BUSINESS_MAPPING_SUBJECT_MISSING", "MISSING", unmatched,
                    "No result row maps to this expected metric, label set, and Workload/mix subject.");
        String column = String.valueOf(query.get("column"));
        if (rows.stream().noneMatch(mapped -> mapped.row().containsKey(column)))
            throw new BusinessMetricOutputException("BUSINESS_METRIC_VALUE_INVALID", "NOT_EVALUATED", unmatched,
                    "The mapped output column is missing from every result row for this metric and subject.");
        String mappingStatus = nullableText(objectOrEmpty(query.get("mapping")).get("workloadColumn")) == null
                ? mappedRows.status() : "MAPPED";
        List<BusinessMetricValue> values = new ArrayList<>();
        for (BusinessMappedRow mapped : rows) {
            Object rawValue = mapped.row().get(column);
            if (rawValue instanceof Number number && Double.isFinite(number.doubleValue())) {
                values.add(new BusinessMetricValue(number.doubleValue(), mappingStatus, unmatched, mapped.labels(),
                        "AVAILABLE", null, null));
            } else {
                if (mapped.labels().isEmpty())
                    throw new BusinessMetricOutputException("BUSINESS_METRIC_VALUE_INVALID", "NOT_EVALUATED", unmatched,
                            "The mapped output value is null, nonnumeric, or nonfinite.");
                values.add(new BusinessMetricValue(null, "PARTIAL", unmatched, mapped.labels(), "PARTIAL",
                        "BUSINESS_METRIC_VALUE_INVALID",
                        "This labelled row has a null, nonnumeric, or nonfinite mapped output value."));
            }
        }
        return List.copyOf(values);
    }

    private Map<String, Object> writeBusinessMetricObservation(Path directory, int index,
                                                               Map<String, Object> query, Map<String, Object> snapshot,
                                                               String jobId,
                                                               Instant executionStartedAt, Instant executionFinishedAt,
                                                               List<Map<String, Object>> phaseWindows, Object rawValue,
                                                               Instant observedAt, long callDurationMs, long freshnessLimitMs,
                                                               List<BusinessMetricValue> metricValues,
                                                               BusinessMappedRows mappedRows, long totalBytes,
                                                               long totalObservations, long sourceArtifactBytes) throws Exception {
        BusinessMetricValue metricValue = metricValues.get(0);
        String sampling = String.valueOf(query.get("sampling"));
        Instant collectedAt = observedAt == null ? Instant.now() : observedAt;
        long delayFromExecutionEndMs = Math.max(0L, Duration.between(executionFinishedAt, collectedAt).toMillis());
        boolean staleAfterDrain = "afterDrain".equals(sampling) && delayFromExecutionEndMs > freshnessLimitMs;
        Map<String, Object> observationWindow;
        if ("afterDrain".equals(sampling)) {
            observationWindow = fields("kind", "after-drain", "executionStartedAt", executionStartedAt.toString(),
                    "executionFinishedAt", executionFinishedAt.toString(), "observedAt", collectedAt.toString(),
                    "delayFromExecutionEndMs", delayFromExecutionEndMs);
        } else {
            Map<String, Object> steady = phaseWindows.stream().filter(phase -> "STEADY".equals(phase.get("phase")))
                    .findFirst().orElse(null);
            Instant steadyStart = steady == null ? null : parseInstant(nullableText(steady.get("startAt")));
            Instant steadyEnd = steady == null ? null : parseInstant(nullableText(steady.get("endAt")));
            if (steadyStart == null || steadyEnd == null || !steadyEnd.isAfter(steadyStart))
                throw new BusinessMetricOutputException("BUSINESS_CALL_WINDOW_UNAVAILABLE", "NOT_EVALUATED",
                        metricValue.unmatchedRowCount(), "The actual STEADY interval is unavailable for this business metric.");
            observationWindow = fields("kind", "steady-window-query", "executionStartedAt", executionStartedAt.toString(),
                    "executionFinishedAt", executionFinishedAt.toString(), "queryStart", steadyStart.toString(),
                    "queryEnd", steadyEnd.toString(), "completedAt", collectedAt.toString(),
                    "semantics", "author-defined query; completion does not prove exhaustive interval coverage");
        }
        int invalidValueCount = (int) metricValues.stream().filter(value -> "PARTIAL".equals(value.state())).count();
        int unmatchedRowCount = metricValues.stream().mapToInt(BusinessMetricValue::unmatchedRowCount).max().orElse(0);
        String mappingStatus = invalidValueCount > 0 ? "PARTIAL" : metricValue.mappingStatus();
        String quality = "afterDrain".equals(sampling)
                ? metricValues.size() > 1 || !metricValue.labels().isEmpty() ? "LABELED_SNAPSHOT" : "SINGLE_VALUE"
                : "AUTHOR_DEFINED_WINDOW_QUERY";
        List<Map<String, Object>> qualityDiagnostics = new ArrayList<>();
        if (staleAfterDrain) qualityDiagnostics.add(fields("code", "BUSINESS_CALL_STALE_AFTER_DRAIN",
                "message", "The afterDrain business snapshot exceeded the configured freshness limit of "
                        + freshnessLimitMs + " ms and is marked stale."));
        if (invalidValueCount > 0) qualityDiagnostics.add(fields("code", "BUSINESS_METRIC_VALUE_INVALID",
                "message", invalidValueCount + " mapped row(s) had an invalid output value; valid sibling rows remain available."));
        if (unmatchedRowCount > 0) qualityDiagnostics.add(fields("code", "BUSINESS_MAPPING_UNMATCHED_ROWS",
                "message", "One or more returned rows could not be mapped to the declared labels or immutable LOAD subjects."));
        String callGroupId = String.valueOf(query.getOrDefault("callGroupId", query.get("id")));
        int callCount = 1;
        String queryStatus = staleAfterDrain ? "STALE" : invalidValueCount > 0 || unmatchedRowCount > 0 ? "PARTIAL" : "READY";
        Map<String, Object> observation = fields("schemaVersion", OBSERVATION_SCHEMA,
                "kind", query.get("observationKind"), "effectiveBindingId", query.get("id"),
                "source", fields("id", query.get("sourceId"), "name", query.get("sourceName"), "revision", query.get("sourceRevision")),
                "profile", fields("id", query.get("profile"), "path", query.get("profilePath"), "revision", query.get("profileRevision")),
                "target", fields("id", query.get("targetId"), "type", query.get("targetType"), "revision", query.get("targetRevision")),
                "metric", fields("id", query.get("metricId"), "name", query.get("title"), "category", query.get("category"),
                        "unit", query.get("unit"), "kind", query.get("kind")),
                "window", observationWindow,
                "availability", fields("state", invalidValueCount > 0 ? "PARTIAL" : "AVAILABLE",
                        "freshness", staleAfterDrain ? "STALE" : "FRESH",
                        "quality", quality, "mappingStatus", mappingStatus,
                        "unmatchedRowCount", unmatchedRowCount, "callCount", callCount,
                        "collectionDurationMs", callDurationMs, "diagnostics", qualityDiagnostics),
                "provenance", fields("provider", "att-call", "sourceType", query.get("sourceType"),
                        "sourceName", query.get("callName"), "jobId", jobId,
                        "snapshotId", snapshot.get("snapshotId"), "queryId", query.get("id"),
                        "callGroupId", callGroupId, "scope", query.get("scope"),
                        "workloadId", query.get("workloadId"), "mixId", query.get("mixId"),
                        "association", Boolean.TRUE.equals(query.get("multiOutput"))
                                && query.get("workloadId") != null ? "user-authored-mapping" : "explicit-binding",
                        "packageRevision", objectOrEmpty(snapshot.get("execution")).get("packageRevision"),
                        "runtimeConfigRevision", objectOrEmpty(snapshot.get("execution")).get("runtimeConfigRevision")));
        Map<String, Object> sidecar = fields("schemaVersion", OBSERVATION_SCHEMA,
                "queryId", query.get("id"), "callGroupId", callGroupId,
                "queryStatus", queryStatus,
                "profile", query.get("profile"), "profilePath", query.get("profilePath"),
                "sourceId", query.get("sourceId"), "sourceName", query.get("sourceName"),
                "metricId", query.get("metricId"), "title", query.get("title"), "category", query.get("category"),
                "kind", query.get("kind"), "targetId", query.get("targetId"), "targetType", query.get("targetType"),
                "scope", query.get("scope"), "workloadId", query.get("workloadId"), "mixId", query.get("mixId"),
                "unit", query.get("unit"), "callCount", callCount, "mappingStatus", mappingStatus,
                "unmatchedRowCount", unmatchedRowCount, "observation", observation);
        if (metricValues.stream().anyMatch(value -> !value.labels().isEmpty())) {
            sidecar.put("labeledValues", metricValues.stream()
                    .map(value -> fields("labels", value.labels(), "value", value.value(), "state", value.state(),
                            "diagnostics", value.diagnosticCode() == null ? List.of()
                                    : List.of(fields("code", value.diagnosticCode(), "message", value.diagnosticMessage())))).toList());
        } else {
            sidecar.put("value", metricValue.value());
        }
        Map<String, Object> sidecarV2 = withNormalizedObservationsV2(sidecar, snapshot, jobId, (long) callCount);
        long observationCount = sidecarObservationCount(sidecarV2);
        ensureObservationBudget(snapshot, totalObservations, observationCount);
        byte[] bytes = json.writeValueAsBytes(sidecarV2);
        if (bytes.length > MAX_SERIES_FILE_BYTES || totalBytes > artifactByteBudget(snapshot) - bytes.length)
            throw new CollectionBudgetExceededException("The per-Job SUT Metrics artifact budget was exceeded.");
        ensureMetricSourceArtifactBudget(snapshot, query, sourceArtifactBytes, bytes.length);
        String name = String.format(Locale.ROOT, "series-%04d.json", index);
        atomicBytes(directory.resolve(name), bytes);
        return fields("queryId", query.get("id"), "metricSourceId", query.get("metricSourceId"),
                "metricId", query.get("metricId"), "title", query.get("title"),
                "profile", query.get("profile"), "profilePath", query.get("profilePath"), "category", query.get("category"),
                "targetId", query.get("targetId"), "targetType", query.get("targetType"),
                "scope", query.get("scope"), "workloadId", query.get("workloadId"), "mixId", query.get("mixId"),
                "callGroupId", callGroupId, "callCount", callCount, "mappingStatus", mappingStatus,
                "unmatchedRowCount", unmatchedRowCount,
                "sourceId", query.get("sourceId"), "unit", query.get("unit"), "path", name,
                "lengthBytes", bytes.length, "sha256", sha256(bytes), "sampleCount", 0, "seriesCount", metricValues.size(),
                "observationCount", observationCount,
                "valueCount", metricValues.size(), "observationKind", query.get("observationKind"),
                "collectionDurationMs", callDurationMs, "queryStatus", queryStatus,
                "groupIds", metricGroupIds(sidecarV2, snapshot));
    }

    private Map<String, Object> withNormalizedObservationsV2(Map<String, Object> sidecar,
                                                              Map<String, Object> snapshot,
                                                              String jobId) {
        return withNormalizedObservationsV2(sidecar, snapshot, jobId, null);
    }

    private Map<String, Object> withNormalizedObservationsV2(Map<String, Object> sidecar,
                                                              Map<String, Object> snapshot,
                                                              String jobId,
                                                              Long requestCountOverride) {
        Map<String, Object> safe = redactSeriesLabels(sidecar);
        safe.put("normalizedObservationsV2",
                SutMetricsContractMigration.normalizeObservationV1(safe, snapshot, jobId, requestCountOverride));
        return safe;
    }

    private Map<String, Object> writeUnavailableBusinessMetric(Path directory, int index,
                                                               Map<String, Object> query, Map<String, Object> snapshot,
                                                               String jobId,
                                                               Instant executionStartedAt, Instant executionFinishedAt,
                                                               List<Map<String, Object>> phaseWindows,
                                                               BusinessCallResult callResult, Exception failure,
                                                               long totalBytes, long totalObservations,
                                                               long sourceArtifactBytes) throws Exception {
        String code = failure instanceof BusinessMetricOutputException output
                ? output.code() : safeBusinessCallFailureCode(failure);
        String mappingStatus = failure instanceof BusinessMetricOutputException output
                ? output.mappingStatus() : Set.of("BUSINESS_CALL_CONFIG_CHANGED", "BUSINESS_CALL_PACKAGE_CHANGED").contains(code)
                        ? "NOT_EVALUATED" : "UNAVAILABLE";
        boolean notEvaluated = failure instanceof BusinessMetricOutputException
                || Set.of("BUSINESS_CALL_CONFIG_CHANGED", "BUSINESS_CALL_PACKAGE_CHANGED").contains(code);
        int unmatchedRows = failure instanceof BusinessMetricOutputException output ? output.unmatchedRows() : 0;
        long durationMs = callResult == null ? 0L : callResult.durationMs();
        Instant observedAt = callResult == null || callResult.observedAt() == null ? Instant.now() : callResult.observedAt();
        String sampling = String.valueOf(query.get("sampling"));
        Map<String, Object> window;
        if ("afterDrain".equals(sampling)) window = fields("kind", "after-drain",
                "executionStartedAt", executionStartedAt.toString(), "executionFinishedAt", executionFinishedAt.toString(),
                "observedAt", observedAt.toString(),
                "delayFromExecutionEndMs", Math.max(0L, Duration.between(executionFinishedAt, observedAt).toMillis()));
        else {
            Map<String, Object> steady = phaseWindows.stream().filter(phase -> "STEADY".equals(phase.get("phase")))
                    .findFirst().orElse(null);
            window = fields("kind", "steady-window-query", "executionStartedAt", executionStartedAt.toString(),
                    "executionFinishedAt", executionFinishedAt.toString(), "queryStart", steady == null ? null : steady.get("startAt"),
                    "queryEnd", steady == null ? null : steady.get("endAt"), "completedAt", observedAt.toString());
        }
        String callGroupId = String.valueOf(query.getOrDefault("callGroupId", query.get("id")));
        int callCount = callResult != null && callResult.started() ? 1 : 0;
        int callSubmitted = callResult != null && callResult.submitted() ? 1 : 0;
        String message = failure instanceof BusinessMetricOutputException output
                ? output.getMessage() : safeBusinessCallFailureMessage(failure);
        Map<String, Object> diagnostic = fields("code", code, "message", message);
        Map<String, Object> observation = fields("schemaVersion", OBSERVATION_SCHEMA, "kind", query.get("observationKind"),
                "effectiveBindingId", query.get("id"),
                "source", fields("id", query.get("sourceId"), "name", query.get("sourceName"), "revision", query.get("sourceRevision")),
                "profile", fields("id", query.get("profile"), "path", query.get("profilePath"), "revision", query.get("profileRevision")),
                "target", fields("id", query.get("targetId"), "type", query.get("targetType"), "revision", query.get("targetRevision")),
                "metric", fields("id", query.get("metricId"), "name", query.get("title"), "category", query.get("category"),
                        "unit", query.get("unit"), "kind", query.get("kind")),
                "window", window,
                "availability", fields("state", notEvaluated ? "NOT_EVALUATED" : "UNAVAILABLE",
                        "freshness", "UNKNOWN", "quality", mappingStatus, "mappingStatus", mappingStatus,
                        "unmatchedRowCount", unmatchedRows, "callCount", callCount, "callSubmitted", callSubmitted,
                        "collectionDurationMs", durationMs, "diagnostics", List.of(diagnostic)),
                "provenance", fields("provider", "att-call", "sourceType", query.get("sourceType"),
                        "sourceName", query.get("callName"), "jobId", jobId,
                        "snapshotId", snapshot.get("snapshotId"), "queryId", query.get("id"), "callGroupId", callGroupId,
                        "scope", query.get("scope"), "workloadId", query.get("workloadId"), "mixId", query.get("mixId"),
                        "packageRevision", objectOrEmpty(snapshot.get("execution")).get("packageRevision"),
                        "runtimeConfigRevision", objectOrEmpty(snapshot.get("execution")).get("runtimeConfigRevision")));
        Map<String, Object> sidecar = fields("schemaVersion", OBSERVATION_SCHEMA,
                "queryId", query.get("id"), "callGroupId", callGroupId,
                "queryStatus", notEvaluated ? "NOT_EVALUATED" : "UNAVAILABLE",
                "profile", query.get("profile"),
                "profilePath", query.get("profilePath"), "sourceId", query.get("sourceId"), "sourceName", query.get("sourceName"),
                "metricId", query.get("metricId"), "title", query.get("title"), "category", query.get("category"),
                "kind", query.get("kind"), "targetId", query.get("targetId"), "targetType", query.get("targetType"),
                "scope", query.get("scope"), "workloadId", query.get("workloadId"), "mixId", query.get("mixId"),
                "unit", query.get("unit"), "callCount", callCount, "mappingStatus", mappingStatus,
                "unmatchedRowCount", unmatchedRows, "observation", observation, "value", null);
        Map<String, Object> sidecarV2 = withNormalizedObservationsV2(sidecar, snapshot, jobId, (long) callCount);
        long observationCount = sidecarObservationCount(sidecarV2);
        ensureObservationBudget(snapshot, totalObservations, observationCount);
        byte[] bytes = json.writeValueAsBytes(sidecarV2);
        if (bytes.length > MAX_SERIES_FILE_BYTES || totalBytes > artifactByteBudget(snapshot) - bytes.length)
            throw new CollectionBudgetExceededException("The per-Job SUT Metrics artifact budget was exceeded.");
        ensureMetricSourceArtifactBudget(snapshot, query, sourceArtifactBytes, bytes.length);
        String name = String.format(Locale.ROOT, "series-%04d.json", index);
        atomicBytes(directory.resolve(name), bytes);
        return fields("queryId", query.get("id"), "metricSourceId", query.get("metricSourceId"),
                "metricId", query.get("metricId"), "title", query.get("title"),
                "profile", query.get("profile"), "profilePath", query.get("profilePath"), "category", query.get("category"),
                "targetId", query.get("targetId"), "targetType", query.get("targetType"), "scope", query.get("scope"),
                "workloadId", query.get("workloadId"), "mixId", query.get("mixId"), "callGroupId", callGroupId,
                "callCount", callCount, "mappingStatus", mappingStatus, "unmatchedRowCount", unmatchedRows,
                "sourceId", query.get("sourceId"), "unit", query.get("unit"), "path", name,
                "lengthBytes", bytes.length, "sha256", sha256(bytes), "sampleCount", 0, "seriesCount", 0,
                "observationCount", observationCount,
                "valueCount", 0, "observationKind", query.get("observationKind"),
                "collectionDurationMs", durationMs,
                "queryStatus", failure instanceof BusinessMetricOutputException ? "NOT_EVALUATED" : "UNAVAILABLE",
                "groupIds", metricGroupIds(sidecarV2, snapshot));
    }

    private Map<String, Object> writeUnavailablePrometheusMetric(Path directory, int index,
                                                                 Map<String, Object> query, Map<String, Object> snapshot,
                                                                 String jobId, Instant executionStartedAt,
                                                                 Instant executionFinishedAt, Instant start, Instant end,
                                                                 long stepSeconds, Exception failure,
                                                                 long totalBytes, long totalObservations,
                                                                 long sourceArtifactBytes) throws Exception {
        Map<String, Object> diagnostic = fields("code", safeFailureCode(failure), "message", safeFailureMessage(failure));
        Map<String, Object> coverage = fields("sampleCount", 0, "seriesCount", 0, "gapCount", 0,
                "firstSampleAt", null, "lastSampleAt", null, "windowStart", start.toString(), "windowEnd", end.toString());
        Map<String, Object> observation = fields("schemaVersion", OBSERVATION_SCHEMA,
                "kind", "sampled-time-series", "effectiveBindingId", query.get("id"),
                "source", fields("id", query.get("sourceId"), "name", query.get("sourceName"), "revision", query.get("sourceRevision")),
                "profile", fields("id", query.get("profile"), "path", query.get("profilePath"), "revision", query.get("profileRevision")),
                "target", fields("id", query.get("targetId"), "type", query.get("targetType"), "revision", query.get("targetRevision")),
                "metric", fields("id", query.get("metricId"), "name", query.get("title"), "category", query.get("category"),
                        "unit", query.get("unit"), "kind", query.get("kind")),
                "window", fields("executionStartedAt", executionStartedAt.toString(), "executionFinishedAt", executionFinishedAt.toString(),
                        "queryStart", start.toString(), "queryEnd", end.toString(), "step", stepSeconds + "s"),
                "availability", fields("state", "UNAVAILABLE", "freshness", "UNKNOWN", "coverage", coverage,
                        "diagnostics", List.of(diagnostic)),
                "provenance", fields("provider", "prometheus", "jobId", jobId,
                        "snapshotId", snapshot.get("snapshotId"), "queryId", query.get("id")));
        Map<String, Object> sidecar = fields("schemaVersion", OBSERVATION_SCHEMA, "queryId", query.get("id"),
                "profile", query.get("profile"), "profilePath", query.get("profilePath"),
                "sourceId", query.get("sourceId"), "sourceName", query.get("sourceName"),
                "metricId", query.get("metricId"), "title", query.get("title"), "category", query.get("category"),
                "kind", query.get("kind"), "targetId", query.get("targetId"), "targetType", query.get("targetType"),
                "unit", query.get("unit"), "queryStatus", "UNAVAILABLE", "observation", observation, "series", List.of());
        Map<String, Object> sidecarV2 = withNormalizedObservationsV2(sidecar, snapshot, jobId, 0L);
        long observationCount = sidecarObservationCount(sidecarV2);
        ensureObservationBudget(snapshot, totalObservations, observationCount);
        byte[] bytes = json.writeValueAsBytes(sidecarV2);
        if (bytes.length > MAX_SERIES_FILE_BYTES || totalBytes > artifactByteBudget(snapshot) - bytes.length)
            throw new CollectionBudgetExceededException("The per-Job SUT Metrics artifact budget was exceeded.");
        ensureMetricSourceArtifactBudget(snapshot, query, sourceArtifactBytes, bytes.length);
        String name = String.format(Locale.ROOT, "series-%04d.json", index);
        atomicBytes(directory.resolve(name), bytes);
        return fields("queryId", query.get("id"), "metricSourceId", query.get("metricSourceId"),
                "metricId", query.get("metricId"), "title", query.get("title"),
                "profile", query.get("profile"), "profilePath", query.get("profilePath"), "category", query.get("category"),
                "targetId", query.get("targetId"), "targetType", query.get("targetType"),
                "sourceId", query.get("sourceId"), "unit", query.get("unit"), "path", name,
                "lengthBytes", bytes.length, "sha256", sha256(bytes), "sampleCount", 0, "seriesCount", 0,
                "observationCount", observationCount,
                "coverage", coverage, "queryStatus", "UNAVAILABLE",
                "groupIds", metricGroupIds(sidecarV2, snapshot));
    }

    private Map<String, Object> collectPreview(Map<String, Object> snapshot, List<Map<String, Object>> queries,
                                               Instant start, Instant end, long stepSeconds) throws Exception {
        List<Map<String, Object>> items = new ArrayList<>(); int failures = 0, noData = 0; long samples = 0;
        Map<String, Map<String, Object>> fetchResults = new LinkedHashMap<>();
        Map<String, Exception> fetchFailures = new LinkedHashMap<>();
        for (int index = 0; index < queries.size(); index++) {
            Map<String, Object> query = queries.get(index);
            if ("business-call".equals(query.get("observationType"))) {
                items.add(fields("id", query.get("id"), "metricId", query.get("metricId"), "title", query.get("title"),
                        "profile", query.get("profile"), "profilePath", query.get("profilePath"),
                        "category", query.get("category"), "targetId", query.get("targetId"), "targetType", query.get("targetType"),
                        "sourceId", query.get("sourceId"), "sourceName", query.get("sourceName"), "unit", query.get("unit"),
                        "observationType", "business-call", "sampling", query.get("sampling"),
                        "queryStatus", "NOT_COLLECTED_LIVE", "message", "Business calls run once after LOAD drain."));
                continue;
            }
            try {
                String fetchId = String.valueOf(query.getOrDefault("fetchId", query.get("id")));
                List<Map<String, Object>> members = queries.stream()
                        .filter(candidate -> fetchId.equals(String.valueOf(candidate.getOrDefault("fetchId", candidate.get("id")))))
                        .toList();
                validatePrometheusOutputRouting(members);
                if (fetchFailures.containsKey(fetchId)) throw fetchFailures.get(fetchId);
                Map<String, Object> collected = fetchResults.get(fetchId);
                if (collected == null) {
                    Map<String, Object> source = snapshotSource(snapshot, String.valueOf(query.get("sourceId")));
                    try {
                        collected = collectQuery(source, query, start, end, stepSeconds);
                        fetchResults.put(fetchId, collected);
                    } catch (Exception failure) {
                        fetchFailures.put(fetchId, failure);
                        throw failure;
                    }
                }
                collected = routePrometheusOutput(collected, query, members, start, end, stepSeconds);
                List<Map<String, Object>> series = applyMetricSourceLabelMapping(
                        listOfMaps(collected.get("series")), snapshot, query);
                long querySamples = ((Number) collected.get("sampleCount")).longValue();
                if (samples + querySamples > MAX_LIVE_PREVIEW_SAMPLES) throw new CollectionBudgetExceededException("The live preview sample budget was exceeded.");
                samples += querySamples;
                if (querySamples == 0) noData++;
                String queryStatus = querySamples == 0 ? "NO_DATA" : isStale(collected, Instant.now(), stepSeconds) ? "STALE" : "READY";
                items.add(fields("id", query.get("id"), "metricId", query.get("metricId"), "title", query.get("title"),
                        "profile", query.get("profile"), "profilePath", query.get("profilePath"),
                        "category", query.get("category"), "targetId", query.get("targetId"), "targetType", query.get("targetType"),
                        "sourceId", query.get("sourceId"), "sourceName", query.get("sourceName"), "unit", query.get("unit"),
                        "series", series, "coverage", collected.get("coverage"), "queryStatus", queryStatus));
            } catch (CollectionBudgetExceededException budget) {
                failures++;
                items.add(fields("id", query.get("id"), "metricId", query.get("metricId"), "title", query.get("title"),
                        "profile", query.get("profile"), "profilePath", query.get("profilePath"), "targetId", query.get("targetId"),
                        "unit", query.get("unit"), "series", List.of(), "queryStatus", "UNAVAILABLE", "error", safeFailureMessage(budget)));
                for (int skipped = index + 1; skipped < queries.size(); skipped++) {
                    Map<String, Object> remaining = queries.get(skipped); failures++;
                    items.add(fields("id", remaining.get("id"), "metricId", remaining.get("metricId"), "title", remaining.get("title"),
                            "profile", remaining.get("profile"), "profilePath", remaining.get("profilePath"), "targetId", remaining.get("targetId"),
                            "unit", remaining.get("unit"), "series", List.of(), "queryStatus", "UNAVAILABLE",
                            "error", "Live preview stopped after its sample budget was reached."));
                }
                break;
            } catch (CapacityException full) {
                throw full;
            } catch (Exception failure) {
                failures++;
                items.add(fields("id", query.get("id"), "metricId", query.get("metricId"), "title", query.get("title"),
                        "profile", query.get("profile"), "profilePath", query.get("profilePath"), "targetId", query.get("targetId"),
                        "unit", query.get("unit"), "series", List.of(),
                        "queryStatus", "UNAVAILABLE", "error", safeFailureMessage(failure)));
            }
        }
        String state = failures == 0 && samples == 0 ? "NO_DATA"
                : failures == queries.size() ? "UNAVAILABLE"
                : failures > 0 || noData > 0 ? "PARTIAL" : "READY";
        return fields("schemaVersion", "att-sut-metrics-live/v1", "state", state,
                "snapshotId", snapshot.get("snapshotId"), "windowStart", start.toString(), "windowEnd", end.toString(),
                "stepSeconds", stepSeconds, "sampleCount", samples, "sourceQueryTime", Instant.now().toString(),
                "queries", queryMetadata(snapshot), "items", items);
    }

    private static boolean isStale(Map<String, Object> collected, Instant now, long stepSeconds) {
        String latest = nullableText(objectOrEmpty(collected.get("coverage")).get("lastSampleAt"));
        if (latest == null) return false;
        try { return Instant.parse(latest).isBefore(now.minusSeconds(Math.max(90, stepSeconds * 2))); }
        catch (RuntimeException invalid) { return false; }
    }

    private static void validatePrometheusOutputRouting(List<Map<String, Object>> members) throws PrometheusOutputRoutingException {
        if (members.size() < 2) return;
        for (Map<String, Object> member : members) {
            if (nullableText(member.get("metricName")) == null && objectOrEmpty(member.get("discriminator")).isEmpty())
                throw new PrometheusOutputRoutingException("PROMETHEUS_OUTPUT_ROUTING_AMBIGUOUS",
                        "A shared Prometheus fetch requires an explicit metricName or discriminator for every output.");
        }
    }

    private Map<String, Object> routePrometheusOutput(Map<String, Object> fetched, Map<String, Object> query,
                                                       List<Map<String, Object>> members,
                                                       Instant start, Instant end, long stepSeconds) throws Exception {
        List<Map<String, Object>> input = listOfMaps(fetched.get("series"));
        List<Map<String, Object>> selected = new ArrayList<>();
        int unassigned = 0;
        for (Map<String, Object> series : input) {
            List<Map<String, Object>> matches = members.stream()
                    .filter(member -> matchesPrometheusOutput(series, member, members.size() == 1)).toList();
            if (matches.size() > 1 && matches.stream().anyMatch(member -> query.get("id").equals(member.get("id"))))
                throw new PrometheusOutputRoutingException("PROMETHEUS_OUTPUT_ROUTING_AMBIGUOUS",
                        "A returned Prometheus label set matches multiple declared metric outputs.");
            if (matches.isEmpty()) unassigned++;
            else if (query.get("id").equals(matches.get(0).get("id"))) selected.add(series);
        }
        long samples = 0L, gaps = 0L;
        Long first = null, last = null;
        for (Map<String, Object> series : selected) {
            Object gapCount = objectOrEmpty(series.get("coverage")).get("gapCount");
            if (gapCount instanceof Number number) gaps += number.longValue();
            for (Map<String, Object> point : listOfMaps(series.get("samples"))) {
                long timestamp = ((Number) point.get("timestampEpochMs")).longValue();
                samples++;
                first = first == null ? timestamp : Math.min(first, timestamp);
                last = last == null ? timestamp : Math.max(last, timestamp);
            }
        }
        Map<String, Object> coverage = fields("sampleCount", samples, "seriesCount", selected.size(), "gapCount", gaps,
                "firstSampleAt", first == null ? null : Instant.ofEpochMilli(first).toString(),
                "lastSampleAt", last == null ? null : Instant.ofEpochMilli(last).toString(),
                "windowStart", start.toString(), "windowEnd", end.toString());
        List<Map<String, Object>> diagnostics = unassigned == 0 ? List.of()
                : List.of(fields("code", "PROMETHEUS_SERIES_UNASSIGNED",
                        "message", unassigned + " returned series did not match a declared metric output."));
        return fields("series", selected, "sampleCount", samples,
                "requestCount", fetched.get("requestCount"), "coverage", coverage,
                "routingDiagnostics", diagnostics);
    }

    private static boolean matchesPrometheusOutput(Map<String, Object> series, Map<String, Object> output,
                                                    boolean allowUnroutedSingleOutput) {
        Map<String, Object> labels = objectOrEmpty(series.get("labels"));
        String metricName = nullableText(output.get("metricName"));
        Map<String, Object> discriminator = objectOrEmpty(output.get("discriminator"));
        if (metricName == null && discriminator.isEmpty()) return allowUnroutedSingleOutput;
        if (metricName != null && labels.containsKey("__name__")
                && !metricName.equals(String.valueOf(labels.get("__name__")))) return false;
        if (metricName != null && !labels.containsKey("__name__") && discriminator.isEmpty()) return false;
        for (Map.Entry<String, Object> entry : discriminator.entrySet())
            if (!entry.getValue().equals(labels.get(entry.getKey()))) return false;
        return metricName == null || labels.containsKey("__name__") || !discriminator.isEmpty();
    }

    private Map<String, Object> collectQuery(Map<String, Object> source, Map<String, Object> query, Instant start, Instant end, long stepSeconds) throws Exception {
        long window = Duration.between(start, end).getSeconds();
        enforceSourceQueryBudget(source, 1, window);
        TreeMap<String, TreeMap<Long, Double>> byLabels = new TreeMap<>();
        long segmentStart = ceilEpochSecond(start);
        int segmentCount = 0;
        while (segmentStart < end.getEpochSecond()) {
            long segmentEnd = Math.min(end.getEpochSecond(), segmentStart + MAX_SEGMENT_SECONDS);
            List<Map<String, Object>> rows = queryRange(source, String.valueOf(query.get("query")), Instant.ofEpochSecond(segmentStart),
                    Instant.ofEpochSecond(segmentEnd), Duration.ofSeconds(stepSeconds), nullableText(query.get("tenant")));
            Set<String> segmentSeries = new HashSet<>();
            for (Map<String, Object> row : rows) {
                String key = json.writeValueAsString(row.get("labels"));
                if (!segmentSeries.add(key))
                    throw new IllegalArgumentException("Prometheus returned duplicate metric identity labels in one segment.");
                TreeMap<Long, Double> values = byLabels.computeIfAbsent(key, ignored -> new TreeMap<>());
                for (Map<String, Object> point : listOfMaps(row.get("samples"))) {
                    long timestamp = ((Number) point.get("timestampEpochMs")).longValue();
                    double value = ((Number) point.get("value")).doubleValue();
                    Double prior = values.putIfAbsent(timestamp, value);
                    if (prior != null && Double.compare(prior.doubleValue(), value) != 0)
                        throw new IllegalArgumentException("Prometheus returned conflicting values for one metric identity and timestamp.");
                }
                if (byLabels.size() > sourceInt(source, "maxSeriesPerJob")) throw new IllegalArgumentException("Prometheus returned too many series.");
            }
            segmentStart = segmentEnd; segmentCount++;
            if (segmentCount > 32) throw new IllegalArgumentException("The segmented query budget was exceeded.");
        }
        List<Map<String, Object>> series = new ArrayList<>(); long samples = 0;
        Long firstSampleEpochMs = null, lastSampleEpochMs = null;
        long totalGapCount = 0;
        for (Map.Entry<String, TreeMap<Long, Double>> row : byLabels.entrySet()) {
            List<Map<String, Object>> points = new ArrayList<>();
            long seriesGapCount = 0;
            Long previousEpochMs = null;
            for (Map.Entry<Long, Double> point : row.getValue().entrySet()) {
                if (previousEpochMs != null && point.getKey() - previousEpochMs > stepSeconds * 1500L) seriesGapCount++;
                previousEpochMs = point.getKey();
                points.add(fields("timestamp", Instant.ofEpochMilli(point.getKey()).toString(), "timestampEpochMs", point.getKey(), "value", point.getValue()));
                firstSampleEpochMs = firstSampleEpochMs == null ? point.getKey() : Math.min(firstSampleEpochMs, point.getKey());
                lastSampleEpochMs = lastSampleEpochMs == null ? point.getKey() : Math.max(lastSampleEpochMs, point.getKey());
                samples++;
            }
            Instant first = points.isEmpty() ? null : Instant.parse(String.valueOf(points.get(0).get("timestamp")));
            Instant last = points.isEmpty() ? null : Instant.parse(String.valueOf(points.get(points.size() - 1).get("timestamp")));
            series.add(fields("labels", json.readValue(row.getKey(), Map.class), "samples", points,
                    "coverage", fields("sampleCount", points.size(), "seriesCount", 1, "gapCount", seriesGapCount,
                            "firstSampleAt", first == null ? null : first.toString(),
                            "lastSampleAt", last == null ? null : last.toString(), "windowStart", start.toString(), "windowEnd", end.toString())));
            totalGapCount += seriesGapCount;
        }
        if (samples > sourceInt(source, "maxSamplesPerQuery")) throw new IllegalArgumentException("The Data Source per-query sample budget was exceeded.");
        return fields("series", series, "sampleCount", samples, "requestCount", segmentCount,
                "coverage", fields("sampleCount", samples, "seriesCount", series.size(), "gapCount", totalGapCount,
                        "firstSampleAt", firstSampleEpochMs == null ? null : Instant.ofEpochMilli(firstSampleEpochMs).toString(),
                        "lastSampleAt", lastSampleEpochMs == null ? null : Instant.ofEpochMilli(lastSampleEpochMs).toString(),
                        "windowStart", start.toString(), "windowEnd", end.toString()));
    }

    private Map<String, Integer> queryRequestBudgets(Map<String, Object> snapshot, List<Map<String, Object>> queries, long windowSeconds) {
        Map<String, Integer> requestsBySource = new LinkedHashMap<>();
        if (queries.stream().allMatch(query -> "business-call".equals(query.get("observationType")))) return requestsBySource;
        int segments = segmentCount(windowSeconds);
        Set<String> plannedFetches = new HashSet<>();
        for (Map<String, Object> query : queries) {
            if ("business-call".equals(query.get("observationType"))) continue;
            String sourceId = String.valueOf(query.get("sourceId"));
            String fetchId = String.valueOf(query.getOrDefault("fetchId", query.get("id")));
            if (!plannedFetches.add(sourceId + "\u0000" + fetchId)) continue;
            Map<String, Object> source = snapshotSource(snapshot, sourceId);
            enforceSourceQueryBudget(source, 1, windowSeconds);
            int total = requestsBySource.merge(sourceId, segments, Integer::sum);
            if (total > sourceInt(source, "maxQueriesPerJob"))
                throw new IllegalArgumentException("The per-Job Prometheus query budget was exceeded for Data Source " + sourceId + ".");
        }
        return requestsBySource;
    }

    private static Map<String, Object> snapshotSource(Map<String, Object> snapshot, String sourceId) {
        Object value = objectOrEmpty(snapshot.get("sources")).get(sourceId);
        if (!(value instanceof Map<?, ?>)) throw new IllegalStateException("The immutable SUT Metrics snapshot is missing Data Source " + sourceId + ".");
        return object(value, "snapshot data source");
    }

    private static int segmentCount(long windowSeconds) {
        if (windowSeconds <= 0) throw new IllegalArgumentException("The collection range must be positive.");
        return Math.toIntExact((windowSeconds + MAX_SEGMENT_SECONDS - 1) / MAX_SEGMENT_SECONDS);
    }

    private static long ceilEpochSecond(Instant instant) {
        return instant.getEpochSecond() + (instant.getNano() == 0 ? 0 : 1);
    }

    private static Instant parseInstant(String value) {
        try { return value == null ? null : Instant.parse(value); }
        catch (RuntimeException invalid) { return null; }
    }

    private List<Map<String, Object>> queryRange(Map<String, Object> source, String query, Instant start, Instant end, Duration step, String tenant) throws Exception {
        if (query == null || query.isBlank() || query.length() > 4096 || query.contains(";")) throw new IllegalArgumentException("PromQL expression is invalid or exceeds its limit.");
        if ("GRAFANA".equals(String.valueOf(source.getOrDefault("provider", "PROMETHEUS"))))
            return queryGrafanaRange(source, query, start, end, step, tenant);
        URI endpoint = endpoint(source, query, start, end, step);
        HttpRequest.Builder builder = HttpRequest.newBuilder(endpoint).timeout(Duration.ofMillis(sourceInt(source, "requestTimeoutMs")))
                .header("Accept", "application/json").GET();
        addAuthentication(builder, source);
        if (tenant != null && !tenant.isBlank()) {
            if (!listOfStrings(source.get("allowedTenants")).contains(tenant)) throw new IllegalArgumentException("The requested Prometheus tenant is not allowed.");
            builder.header("X-Scope-OrgID", tenant);
        }
        HttpResponse<InputStream> response = client(source).send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        byte[] body;
        InputStream responseBody = response.body();
        Future<byte[]> bodyRead;
        try { bodyRead = bodyReaders.submit(() -> readBounded(responseBody, sourceInt(source, "maxResponseBytes"))); }
        catch (java.util.concurrent.RejectedExecutionException full) {
            try { responseBody.close(); } catch (Exception ignored) { }
            throw new CapacityException("Prometheus response-read capacity is full; retry shortly.");
        }
        try { body = bodyRead.get(sourceInt(source, "requestTimeoutMs"), TimeUnit.MILLISECONDS); }
        catch (TimeoutException timeout) {
            bodyRead.cancel(true);
            try { responseBody.close(); } catch (Exception ignored) { }
            throw new java.net.http.HttpTimeoutException("Prometheus response body timed out.");
        } catch (java.util.concurrent.ExecutionException failed) {
            Throwable cause = failed.getCause() == null ? failed : failed.getCause();
            if (cause instanceof Exception exception) throw exception;
            throw new IllegalStateException("Prometheus response could not be read.", cause);
        } finally { try { responseBody.close(); } catch (Exception ignored) { } }
        if (response.statusCode() < 200 || response.statusCode() >= 300) throw new IllegalArgumentException("Prometheus returned HTTP " + response.statusCode() + ".");
        JsonNode root = json.readTree(body);
        if (!"success".equals(root.path("status").asText())) throw new IllegalArgumentException("Prometheus query was not successful.");
        JsonNode result = root.path("data").path("result");
        if (!result.isArray()) throw new IllegalArgumentException("Prometheus returned an unsupported query_range result.");
        int maxSeries = sourceInt(source, "maxSeriesPerJob");
        if (result.size() > maxSeries) throw new IllegalArgumentException("Prometheus returned too many series.");
        List<Map<String, Object>> rows = new ArrayList<>();
        for (JsonNode series : result) {
            JsonNode metric = series.path("metric"), values = series.path("values");
            if (!metric.isObject() || !values.isArray()) continue;
            Map<String, Object> labels = json.convertValue(metric, Map.class);
            List<Map<String, Object>> points = new ArrayList<>();
            for (JsonNode point : values) {
                if (!point.isArray() || point.size() < 2 || !point.get(0).isNumber()) continue;
                double timestamp = point.get(0).asDouble();
                double value;
                try { value = Double.parseDouble(point.get(1).asText()); } catch (NumberFormatException invalid) { continue; }
                if (!Double.isFinite(timestamp) || !Double.isFinite(value)) continue;
                long epochMs = Math.round(timestamp * 1000.0);
                points.add(fields("timestamp", Instant.ofEpochMilli(epochMs).toString(), "timestampEpochMs", epochMs, "value", value));
                if (points.size() > sourceInt(source, "maxSamplesPerQuery")) throw new IllegalArgumentException("Prometheus returned too many samples.");
            }
            rows.add(fields("labels", labels, "samples", points));
        }
        return rows;
    }

    private List<Map<String, Object>> queryGrafanaRange(Map<String, Object> source, String query, Instant start,
                                                        Instant end, Duration step, String tenant) throws Exception {
        verifyGrafanaVersion(source, true);
        String datasourceUid = String.valueOf(source.get("grafanaDatasourceUid"));
        String orgId = tenant == null || tenant.isBlank() ? null : tenant;
        if (orgId != null && (!GRAFANA_ORG_ID.matcher(orgId).matches()
                || !listOfStrings(source.get("allowedTenants")).contains(orgId)))
            throw new IllegalArgumentException("The requested Grafana organization is not allowed.");
        long stepMillis = Math.max(1000L, step.toMillis());
        long durationMillis = Math.max(stepMillis, Duration.between(start, end).toMillis());
        long maxDataPoints = Math.min(sourceInt(source, "maxSamplesPerQuery"),
                Math.max(1L, durationMillis / stepMillis + 1L));
        Map<String, Object> model = fields("refId", "A", "datasource", fields("uid", datasourceUid, "type", "prometheus"),
                "expr", query, "queryType", "range", "range", Boolean.TRUE, "instant", Boolean.FALSE,
                "format", "time_series", "intervalMs", stepMillis, "maxDataPoints", maxDataPoints,
                "legendFormat", "__auto");
        byte[] requestBytes = json.writeValueAsBytes(fields("from", Long.toString(start.toEpochMilli()),
                "to", Long.toString(end.toEpochMilli()), "queries", List.of(model)));
        HttpRequest.Builder request = HttpRequest.newBuilder(grafanaEndpoint(source, "/api/ds/query"))
                .timeout(Duration.ofMillis(sourceInt(source, "requestTimeoutMs")))
                .header("Accept", "application/json").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(requestBytes));
        addAuthentication(request, source);
        if (orgId != null) request.header("X-Grafana-Org-Id", orgId);
        BoundedHttpResponse response = sendBounded(source, request.build());
        if (response.statusCode() < 200 || response.statusCode() >= 300)
            throw new IllegalArgumentException("Grafana data source query returned HTTP " + response.statusCode() + ".");
        JsonNode root = json.readTree(response.body());
        JsonNode result = root.path("results").path("A");
        if (!root.path("results").isObject() || !result.isObject())
            throw new IllegalArgumentException("Grafana returned an unsupported data source query result.");
        if (result.hasNonNull("error")) throw new IllegalArgumentException("Grafana data source query failed.");
        JsonNode frames = result.path("frames");
        if (!frames.isArray()) throw new IllegalArgumentException("Grafana returned an unsupported data frame result.");
        int maxSeries = sourceInt(source, "maxSeriesPerJob");
        List<Map<String, Object>> rows = new ArrayList<>();
        long sampleCount = 0L;
        for (JsonNode frame : frames) {
            JsonNode fields = frame.path("schema").path("fields"), values = frame.path("data").path("values");
            if (!fields.isArray() || !values.isArray() || fields.size() != values.size())
                throw new IllegalArgumentException("Grafana returned a malformed data frame.");
            int timeColumn = -1;
            for (int index = 0; index < fields.size(); index++) {
                JsonNode field = fields.get(index);
                if ("time".equalsIgnoreCase(field.path("type").asText())
                        || "time".equalsIgnoreCase(field.path("name").asText())) { timeColumn = index; break; }
            }
            if (timeColumn < 0) throw new IllegalArgumentException("Grafana data frame has no time field.");
            JsonNode timestamps = values.get(timeColumn);
            if (!timestamps.isArray()) throw new IllegalArgumentException("Grafana data frame timestamps are invalid.");
            for (int column = 0; column < fields.size(); column++) {
                if (column == timeColumn) continue;
                JsonNode field = fields.get(column), samples = values.get(column);
                if (!samples.isArray()) continue;
                Map<String, Object> labels = new LinkedHashMap<>();
                JsonNode labelsNode = field.path("labels");
                if (labelsNode.isObject()) labels.putAll(json.convertValue(labelsNode, Map.class));
                String fieldName = field.path("name").asText("");
                if (!fieldName.isBlank() && !"Value".equalsIgnoreCase(fieldName)) labels.putIfAbsent("__name__", fieldName);
                List<Map<String, Object>> points = new ArrayList<>();
                int count = Math.min(timestamps.size(), samples.size());
                for (int index = 0; index < count; index++) {
                    JsonNode timestampNode = timestamps.get(index), sample = samples.get(index);
                    if (timestampNode == null || sample == null || sample.isNull()) continue;
                    double rawTimestamp;
                    if (timestampNode.isNumber()) rawTimestamp = timestampNode.asDouble();
                    else if (timestampNode.isTextual()) {
                        Instant instant = parseInstant(timestampNode.asText());
                        if (instant == null) continue;
                        rawTimestamp = instant.toEpochMilli();
                    } else continue;
                    double value;
                    try { value = sample.isNumber() ? sample.asDouble() : Double.parseDouble(sample.asText()); }
                    catch (NumberFormatException invalid) { continue; }
                    if (!Double.isFinite(rawTimestamp) || !Double.isFinite(value)) continue;
                    long epochMs = Math.round(rawTimestamp);
                    if (epochMs < start.toEpochMilli() - stepMillis || epochMs > end.toEpochMilli() + stepMillis) continue;
                    points.add(fields("timestamp", Instant.ofEpochMilli(epochMs).toString(), "timestampEpochMs", epochMs, "value", value));
                    sampleCount++;
                    if (sampleCount > sourceInt(source, "maxSamplesPerQuery"))
                        throw new IllegalArgumentException("Grafana returned too many samples.");
                }
                if (!points.isEmpty()) rows.add(fields("labels", labels, "samples", points));
                if (rows.size() > maxSeries) throw new IllegalArgumentException("Grafana returned too many series.");
            }
        }
        return rows;
    }

    private BoundedHttpResponse sendBounded(Map<String, Object> source, HttpRequest request) throws Exception {
        HttpResponse<InputStream> response = client(source).send(request, HttpResponse.BodyHandlers.ofInputStream());
        InputStream responseBody = response.body();
        Future<byte[]> bodyRead;
        try { bodyRead = bodyReaders.submit(() -> readBounded(responseBody, sourceInt(source, "maxResponseBytes"))); }
        catch (java.util.concurrent.RejectedExecutionException full) {
            try { responseBody.close(); } catch (Exception ignored) { }
            throw new CapacityException("Metrics response-read capacity is full; retry shortly.");
        }
        byte[] body;
        try { body = bodyRead.get(sourceInt(source, "requestTimeoutMs"), TimeUnit.MILLISECONDS); }
        catch (TimeoutException timeout) {
            bodyRead.cancel(true); try { responseBody.close(); } catch (Exception ignored) { }
            throw new SutMetricsTimeoutException("Metrics response body timed out.");
        } catch (java.util.concurrent.ExecutionException failed) {
            Throwable cause = failed.getCause() == null ? failed : failed.getCause();
            if (cause instanceof Exception exception) throw exception;
            throw new IllegalStateException("Metrics response could not be read.", cause);
        } finally { try { responseBody.close(); } catch (Exception ignored) { } }
        return new BoundedHttpResponse(response.statusCode(), body);
    }

    private String verifyGrafanaVersion(Map<String, Object> source, boolean cached) throws Exception {
        String key = String.valueOf(source.get("id")) + ":" + String.valueOf(source.get("url"));
        long now = System.nanoTime();
        GrafanaHealth known = grafanaHealth.get(key);
        if (cached && known != null && known.expiresAtNanos() > now) return known.version();
        HttpRequest.Builder request = HttpRequest.newBuilder(grafanaEndpoint(source, "/api/health"))
                .timeout(Duration.ofMillis(sourceInt(source, "requestTimeoutMs"))).header("Accept", "application/json").GET();
        addAuthentication(request, source);
        BoundedHttpResponse response = sendBounded(source, request.build());
        if (response.statusCode() < 200 || response.statusCode() >= 300)
            throw new IllegalArgumentException("Grafana health check returned HTTP " + response.statusCode() + ".");
        JsonNode health = json.readTree(response.body());
        String version = health.path("version").asText("");
        Matcher matcher = Pattern.compile("^(\\d+)(?:\\.\\d+){1,2}(?:[-+].*)?$").matcher(version);
        if (!matcher.matches()) throw new IllegalArgumentException("Grafana health response did not report a supported version.");
        int major;
        try { major = Integer.parseInt(matcher.group(1)); }
        catch (NumberFormatException invalid) { throw new IllegalArgumentException("Grafana version is unsupported."); }
        if (major < 9 || major > 13)
            throw new IllegalArgumentException("Grafana version is outside the supported 9.x through 13.x adapter range.");
        grafanaHealth.put(key, new GrafanaHealth(version, now + TimeUnit.MINUTES.toNanos(5)));
        return version;
    }

    private static URI grafanaEndpoint(Map<String, Object> source, String endpoint) {
        String base = String.valueOf(source.get("url"));
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        return URI.create(base + endpoint);
    }

    private record BoundedHttpResponse(int statusCode, byte[] body) { }
    private record GrafanaHealth(String version, long expiresAtNanos) { }

    private URI endpoint(Map<String, Object> source, String query, Instant start, Instant end, Duration step) {
        String base = String.valueOf(source.get("url"));
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        String path = String.valueOf(source.get("apiPath"));
        String queryString = "query=" + enc(query) + "&start=" + enc(start.toString()) + "&end=" + enc(end.toString()) + "&step=" + enc(step.toSeconds() + "s");
        return URI.create(base + path + "?" + queryString);
    }

    private HttpClient client(Map<String, Object> source) throws Exception {
        enforceAllowedPrometheusUri(URI.create(String.valueOf(source.get("url"))));
        String key = String.valueOf(source.get("id")) + ":" + String.valueOf(source.get("url")) + ":" + String.valueOf(objectOrEmpty(source.get("tls")).get("caSecretRef"));
        HttpClient cached = clients.get(key); if (cached != null) return cached;
        HttpClient.Builder builder = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(sourceInt(source, "connectTimeoutMs")))
                .followRedirects(HttpClient.Redirect.NEVER).proxy(new ProxySelector() {
                    @Override public List<Proxy> select(URI uri) { return List.of(Proxy.NO_PROXY); }
                    @Override public void connectFailed(URI uri, SocketAddress address, java.io.IOException failure) { }
                });
        Map<String, Object> tls = objectOrEmpty(source.get("tls"));
        String caRef = nullableText(tls.get("caSecretRef"));
        if (caRef != null) builder.sslContext(trustContext(caRef));
        HttpClient built = builder.build(); HttpClient prior = clients.putIfAbsent(key, built); return prior == null ? built : prior;
    }

    private SSLContext trustContext(String secretRef) throws Exception {
        String pem = secret(secretRef);
        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        java.util.Collection<? extends Certificate> additions = factory.generateCertificates(new ByteArrayInputStream(pem.getBytes(StandardCharsets.UTF_8)));
        if (additions.isEmpty()) throw new IllegalArgumentException("TLS CA secret reference did not contain an X.509 certificate.");
        KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType()); trust.load(null, null);
        TrustManagerFactory defaults = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()); defaults.init((KeyStore) null);
        int index = 0;
        for (var manager : defaults.getTrustManagers()) if (manager instanceof javax.net.ssl.X509TrustManager x509)
            for (Certificate certificate : x509.getAcceptedIssuers()) trust.setCertificateEntry("system-" + index++, certificate);
        for (Certificate certificate : additions) trust.setCertificateEntry("custom-" + index++, certificate);
        TrustManagerFactory factoryTrust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()); factoryTrust.init(trust);
        SSLContext context = SSLContext.getInstance("TLS"); context.init(null, factoryTrust.getTrustManagers(), new SecureRandom()); return context;
    }

    private void addAuthentication(HttpRequest.Builder builder, Map<String, Object> source) {
        Map<String, Object> auth = objectOrEmpty(source.get("auth")); String mode = String.valueOf(auth.getOrDefault("mode", "NONE"));
        if ("BEARER".equals(mode)) builder.header("Authorization", "Bearer " + secret(String.valueOf(auth.get("secretRef"))));
        else if ("BASIC".equals(mode)) builder.header("Authorization", "Basic " + Base64.getEncoder().encodeToString(secret(String.valueOf(auth.get("secretRef"))).getBytes(StandardCharsets.UTF_8)));
    }

    private void enforceSourceQueryBudget(Map<String, Object> source, int queryCount, long windowSeconds) {
        if (windowSeconds <= 0 || windowSeconds > sourceInt(source, "maxRangeSeconds")) throw new IllegalArgumentException("The collection range exceeds the Data Source limit.");
        if (queryCount > sourceInt(source, "maxQueriesPerJob")) throw new IllegalArgumentException("The per-Job Prometheus query budget was exceeded.");
    }

    private void expand(String profileId, Map<String, Object> binding, String bindingId, String profilePath,
                        List<Map<String, Object>> queries, List<Map<String, Object>> provenance,
                        String principal, boolean admin, Set<String> selectedTargets,
                        BusinessCallContext callContext, CatalogView activeCatalog) {
        Map<String, Object> profile = activeCatalog.profiles.get(profileId);
        if (profile == null) throw new IllegalArgumentException("Metrics Profile reference not found: " + profileId + ".");
        if ("att-sut-metrics-profile/v2".equals(profile.get("schemaVersion"))) {
            expandFlatProfile(profile, binding, bindingId, profilePath, queries, provenance, principal, admin,
                    selectedTargets, callContext, activeCatalog);
            return;
        }
        Set<String> bindingTargets = stringSet(binding.get("targetIds"), "targetIds");
        Set<String> effectiveTargets = selectedTargets;
        if (!bindingTargets.isEmpty()) {
            if (selectedTargets.isEmpty()) effectiveTargets = bindingTargets;
            else {
                effectiveTargets = new LinkedHashSet<>(selectedTargets);
                effectiveTargets.retainAll(bindingTargets);
            }
        }
        String kind = String.valueOf(profile.get("kind"));
        if ("composite".equals(kind)) {
            if (binding.keySet().stream().anyMatch(key -> !Set.of("id", "profile", "targetIds").contains(key)))
                throw new IllegalArgumentException("Composite profile bindings may select targetIds only; source and targets come from includes.");
            for (Map<String, Object> include : listOfMaps(profile.get("includes"))) {
                String child = String.valueOf(include.get("profile"));
                String alias = String.valueOf(include.getOrDefault("alias", child));
                String childPath = profilePath + "/" + alias;
                Map<String, Object> childBinding = new LinkedHashMap<>(include);
                childBinding.remove("profile"); childBinding.remove("alias");
                Map<String, Object> childProfile = activeCatalog.profiles.get(child);
                if (childProfile == null || !"base".equals(childProfile.get("kind")))
                    throw new IllegalArgumentException("Composite profiles may include base profiles only.");
                bindBase(childProfile, childBinding, bindingId, childPath, queries, provenance, principal, admin,
                        effectiveTargets, callContext, activeCatalog);
            }
        } else {
            bindBase(profile, binding, bindingId, profilePath, queries, provenance, principal, admin,
                    effectiveTargets, callContext, activeCatalog);
        }
        if (queries.size() > MAX_EXPANDED_QUERIES) throw new IllegalArgumentException("Resolved Metrics Profile exceeds the 256 query budget.");
    }

    private void expandFlatProfile(Map<String, Object> profile, Map<String, Object> binding, String bindingId,
                                   String profilePath, List<Map<String, Object>> queries,
                                   List<Map<String, Object>> provenance, String principal, boolean admin,
                                   Set<String> selectedTargets, BusinessCallContext callContext,
                                   CatalogView activeCatalog) {
        rejectUnknown(binding, Set.of("id", "profile", "targetIds", "tenant", "parameters", "scope", "workloadId"),
                "flat Profile binding");
        Map<String, Object> allowed = objectOrEmpty(profile.get("allowedBindings"));
        List<String> environments = listOfStrings(allowed.get("environments"));
        if (!environments.isEmpty() && (callContext == null || environments.stream()
                .noneMatch(environment -> environment.equalsIgnoreCase(callContext.environment()))))
            throw new IllegalArgumentException("Flat Profile is not allowed in the resolved LOAD environment.");

        Map<String, Object> rawDefinitions = objectOrEmpty(allowed.get("parameters"));
        Map<String, Object> overrides = objectOrEmpty(binding.get("parameters"));
        for (Map.Entry<String, Object> entry : overrides.entrySet()) {
            Map<String, Object> definition = objectOrEmpty(rawDefinitions.get(entry.getKey()));
            if (definition.isEmpty()) throw new IllegalArgumentException("Scenario override is not allowed for flat Profile parameter " + entry.getKey() + ".");
            validateParameter(entry.getKey(), definition, entry.getValue());
        }
        List<Map<String, Object>> profileTargets = listOfMaps(allowed.get("targets"));
        Set<String> allowedTargetIds = profileTargets.stream()
                .map(target -> String.valueOf(target.get("id"))).collect(java.util.stream.Collectors.toSet());
        if (!selectedTargets.isEmpty() && selectedTargets.stream().anyMatch(target -> !allowedTargetIds.contains(target)))
            throw new IllegalArgumentException("Flat Profile targetIds must select targets listed in allowedBindings.targets.");
        List<String> profileTenants = listOfStrings(allowed.get("tenants"));
        String requestedTenant = nullableText(binding.get("tenant"));
        if (requestedTenant != null && !profileTenants.isEmpty() && !profileTenants.contains(requestedTenant))
            throw new IllegalArgumentException("The selected tenant is outside flat Profile allowedBindings.tenants.");
        String scope = String.valueOf(binding.getOrDefault("scope", "job"));
        if (!Set.of("job", "workload").contains(scope)) throw new IllegalArgumentException("Flat Profile business-call scope must be job or workload.");
        String workloadId = nullableText(binding.get("workloadId"));

        for (String sourceId : listOfStrings(profile.get("metricSourceIds"))) {
            Map<String, Object> metricSource = activeCatalog.metricSources.get(sourceId);
            if (metricSource == null) throw new IllegalArgumentException("Metric Source reference not found: " + sourceId + ".");
            Map<String, Object> connection = objectOrEmpty(metricSource.get("connection"));
            Map<String, Object> fetch = objectOrEmpty(metricSource.get("fetch"));
            Map<String, Object> mapping = objectOrEmpty(metricSource.get("mapping"));
            String mode = String.valueOf(fetch.get("mode"));
            boolean businessCall = "dbhelper-query".equals(mode) || "package-tool".equals(mode);
            Map<String, Object> runtimeSource = null;
            BusinessCallContext sourceCallContext = callContext;
            String effectiveTenant = requestedTenant;
            List<Map<String, Object>> targets = new ArrayList<>();
            String runtimeSourceId;
            if ("DATA_SOURCE".equals(connection.get("kind"))) {
                runtimeSourceId = String.valueOf(connection.get("id"));
                runtimeSource = activeCatalog.sources.get(runtimeSourceId);
                if (runtimeSource == null) throw new IllegalArgumentException("Metric Source Data Source is no longer registered: " + runtimeSourceId + ".");
                if (!sourceAllowed(runtimeSource, principal, admin)) throw new ServerRuntime.NotFoundException();
                if (!dataSourceRevision(runtimeSource).equals(connection.get("revision")))
                    throw new IllegalArgumentException("Metric Source Data Source revision is stale; update the Metric Source before resolving the Profile.");
                if (effectiveTenant == null) {
                    if (profileTenants.size() == 1) effectiveTenant = profileTenants.get(0);
                    else effectiveTenant = nullableText(runtimeSource.get("defaultTenant"));
                }
                if (effectiveTenant != null && !listOfStrings(runtimeSource.get("allowedTenants")).contains(effectiveTenant))
                    throw new IllegalArgumentException("The selected tenant is not allowed by the registered Data Source.");
                if (!profileTenants.isEmpty() && (effectiveTenant == null || !profileTenants.contains(effectiveTenant)))
                    throw new IllegalArgumentException("The selected tenant is outside flat Profile allowedBindings.tenants.");
                for (Map<String, Object> target : profileTargets) {
                    String targetId = String.valueOf(target.get("id"));
                    if (!selectedTargets.isEmpty() && !selectedTargets.contains(targetId)
                            && !selectedTargets.contains(profilePath + "/" + targetId)) continue;
                    if (targetId.length() > 80) throw new IllegalArgumentException("Flat Profile target ids may contain at most 80 characters.");
                    targets.add(new LinkedHashMap<>(target));
                }
                if (targets.isEmpty()) throw new IllegalArgumentException("Flat Profile requires at least one permitted target for a Data Source Metric Source.");
            } else {
                String expectedRuntimeId = "DBHELPER".equals(connection.get("kind"))
                        ? "dbhelper:" + connection.get("id") : "package-tool:" + connection.get("id");
                runtimeSourceId = expectedRuntimeId;
                if (callContext == null) throw new IllegalArgumentException("Business Metric Sources require a validated LOAD package and Environment context.");
                if (connection.get("runtimeConfigRevision") instanceof String revision
                        && !revision.equals(callContext.runtimeConfigRevision()))
                    throw new IllegalArgumentException("Metric Source runtime configuration revision is stale for the selected Environment.");
                if (connection.get("packageRevision") instanceof String revision
                        && !revision.equals(callContext.packageRevision()))
                    throw new IllegalArgumentException("Metric Source package revision is stale for the selected LOAD package.");
            }

            List<Map<String, Object>> definitions = new ArrayList<>();
            Map<String, Object> paramDefinitions = new LinkedHashMap<>();
            Map<String, Object> paramDefaults = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : rawDefinitions.entrySet()) {
                Map<String, Object> definition = new LinkedHashMap<>(object(entry.getValue(), "flat Profile parameter"));
                if ("enum".equals(definition.get("type"))
                        && (!(definition.get("allowedValues") instanceof List<?> allowedValues) || allowedValues.isEmpty()))
                    throw new IllegalArgumentException("Flat Profile enum parameters require allowedValues.");
                paramDefinitions.put(entry.getKey(), definition);
            }
            Map<String, Object> fetchParameters = objectOrEmpty(fetch.get("parameters"));
            for (Map.Entry<String, Object> entry : fetchParameters.entrySet()) {
                if (!paramDefinitions.containsKey(entry.getKey())) {
                    Object rawValue = entry.getValue();
                    String type = rawValue instanceof Number ? "number" : "text";
                    paramDefinitions.put(entry.getKey(), fields("type", type, "required", Boolean.FALSE));
                    paramDefaults.put(entry.getKey(), rawValue instanceof Boolean ? String.valueOf(rawValue) : rawValue);
                } else paramDefaults.put(entry.getKey(), entry.getValue() instanceof Boolean
                        ? String.valueOf(entry.getValue()) : entry.getValue());
            }
            for (Map.Entry<String, Object> entry : paramDefinitions.entrySet()) {
                Map<String, Object> definition = new LinkedHashMap<>(object(entry.getValue(), "flat Profile parameter"));
                if (paramDefaults.containsKey(entry.getKey())) definition.put("default", paramDefaults.get(entry.getKey()));
                definitions.add(fields("name", entry.getKey(), "definition", definition));
            }
            Map<String, Object> normalizedDefinitions = new LinkedHashMap<>();
            for (Map<String, Object> entry : definitions)
                normalizedDefinitions.put(String.valueOf(entry.get("name")), entry.get("definition"));

            Object rawOutputs = mapping.get("outputs");
            if (!(rawOutputs instanceof List<?> outputs) || outputs.isEmpty())
                throw new IllegalArgumentException("Metric Source requires at least one mapped output.");
            List<Map<String, Object>> metrics = new ArrayList<>();
            if (businessCall) {
                if (nullableText(fetch.get("call")) == null || fetch.get("call").toString().contains("{{"))
                    throw new IllegalArgumentException("Business Metric Source calls must be fully resolved and cannot interpolate caller-supplied parameters.");
                String sampling = "steadyWindow".equals(fetch.get("sampling")) ? "windowQuery" : String.valueOf(fetch.get("sampling"));
                Map<String, Object> legacyMapping = fields("labels", mapping.get("labels"));
                List<Map<String, Object>> legacyOutputs = new ArrayList<>();
                for (Object rawOutput : outputs) {
                    Map<String, Object> output = object(rawOutput, "Metric Source output");
                    legacyOutputs.add(fields("id", output.get("id"), "title", output.get("title"),
                            "column", output.get("column"), "unit", output.get("unit"),
                            "kind", output.get("kind"), "category", "custom"));
                }
                metrics.add(fields("id", fetch.get("id"), "call", fetch.get("call"),
                        "sampling", sampling, "window", "windowQuery".equals(sampling) ? "steady" : null,
                        "mapping", legacyMapping, "outputs", legacyOutputs,
                        "sideEffectsAcknowledged", Boolean.TRUE.equals(fetch.get("sideEffectsAcknowledged"))));
            } else {
                String query = requiredText(fetch, "query");
                for (Object rawOutput : outputs) {
                    Map<String, Object> output = object(rawOutput, "Metric Source output");
                    Map<String, Object> metric = fields("id", output.get("id"), "title", output.get("title"),
                            "unit", output.get("unit"), "kind", output.get("kind"), "category", "custom",
                            "query", query, "metricName", output.get("metricName"),
                            "discriminator", output.get("discriminator"));
                    metrics.add(metric);
                }
            }
            List<Map<String, Object>> normalizedMetrics = validateMetrics(metrics, "custom");
            Map<String, Object> ephemeral = fields("schemaVersion", "att-sut-metrics-profile/v1",
                    "id", profile.get("id"), "name", profile.get("name"), "kind", "base", "category", "custom",
                    "params", normalizedDefinitions, "parameters", paramDefaults,
                    "overridableParams", new ArrayList<>(rawDefinitions.keySet()), "metrics", normalizedMetrics);
            Map<String, Object> childBinding = new LinkedHashMap<>();
            if (businessCall) {
                if ("DBHELPER".equals(connection.get("kind"))) {
                    att.template.ToolCallParser.ParsedCall parsed = new att.template.ToolCallParser().parse(String.valueOf(fetch.get("call")));
                    if (!parsed.name().equals("db." + connection.get("id") + ".query"))
                        throw new IllegalArgumentException("DBHELPER Metric Source call must match its declared connection id and use query mode.");
                } else {
                    att.template.ToolCallParser.ParsedCall parsed = new att.template.ToolCallParser().parse(String.valueOf(fetch.get("call")));
                    if (!parsed.name().equals(connection.get("id")))
                        throw new IllegalArgumentException("PACKAGE_TOOL Metric Source call must match its declared Package Tool connection id.");
                }
                if (requestedTenant != null) throw new IllegalArgumentException("Business Metric Sources do not accept tenant bindings.");
                boolean rowMappedWorkloads = nullableText(mapping.get("workloadColumn")) != null;
                boolean explicitWorkload = "workload".equals(scope);
                boolean workloadTargetAllowlist = profileTargets.stream()
                        .anyMatch(target -> "workload".equals(target.get("type")));
                if (workloadTargetAllowlist && "job".equals(scope) && !rowMappedWorkloads)
                    throw new IllegalArgumentException("A workload-limited Flat Profile requires row-mapped workload identities or a workload-scoped binding.");
                if (rowMappedWorkloads || explicitWorkload) {
                    List<WorkloadSubject> subjects = callContext.workloadSubjects().stream()
                            .filter(subject -> profileTargets.isEmpty() || targetBindingAllowsSubject(profileTargets, subject))
                            .filter(subject -> selectedTargets.isEmpty() || selectedTargets.contains(subject.workloadId())
                                    || subject.targetId() != null && selectedTargets.contains(subject.targetId()))
                            .filter(subject -> !explicitWorkload || workloadId.equals(subject.workloadId()))
                            .toList();
                    Set<String> permittedWorkloads = subjects.stream().map(WorkloadSubject::workloadId)
                            .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
                    if (explicitWorkload && workloadTargetAllowlist && !permittedWorkloads.contains(workloadId))
                        throw new IllegalArgumentException("Flat Profile does not allow the selected business workload.");
                    if (subjects.isEmpty())
                        throw new IllegalArgumentException("Business Metric Source has no workload subjects allowed by the Flat Profile binding.");
                    sourceCallContext = new BusinessCallContext(callContext.packageId(), callContext.packageRoot(),
                            callContext.runtimeConfigPath(), callContext.runtimeConfigRoot(), callContext.environment(),
                            callContext.packageRevision(), callContext.runtimeConfigRevision(), permittedWorkloads,
                            subjects, callContext.frameworkConfig());
                }
                childBinding.put("scope", scope);
                if (workloadId != null) childBinding.put("workloadId", workloadId);
            } else {
                childBinding.put("source", runtimeSourceId);
                childBinding.put("targets", targets);
                if (effectiveTenant != null) childBinding.put("tenant", effectiveTenant);
                childBinding.put("parameters", overrides);
            }
            int firstQuery = queries.size();
            bindBase(ephemeral, childBinding, bindingId, profilePath, queries, provenance, principal, admin,
                    selectedTargets, sourceCallContext, activeCatalog);
            for (int index = firstQuery; index < queries.size(); index++) {
                Map<String, Object> query = queries.get(index);
                query.put("metricSourceId", sourceId);
                query.put("profileRevision", profile.get("revision"));
                if (effectiveTenant != null && !businessCall) query.put("tenant", effectiveTenant);
                if ("prometheus-range".equals(mode)) {
                    String step = requiredText(fetch, "step");
                    long stepSeconds = durationSeconds(step, "Metric Source fetch.step");
                    if (stepSeconds < 15 || stepSeconds > 300) throw new IllegalArgumentException("Metric Source fetch.step must be between 15s and 5m.");
                    query.put("step", step);
                    query.put("query", interpolate(String.valueOf(query.get("query")), normalizedDefinitions,
                            mergedParameters(fetchParameters, overrides)));
                    Map<String, Object> parameters = new LinkedHashMap<>(fetchParameters);
                    parameters.putAll(objectOrEmpty(query.get("parameters")));
                    query.put("parameters", parameters);
                }
            }
        }
    }

    private Map<String, Object> nativeProfileSummary(List<Map<String, Object>> resolvedProfiles) {
        Map<String, Map<String, Object>> unique = new LinkedHashMap<>();
        for (Map<String, Object> profile : resolvedProfiles) unique.put(String.valueOf(profile.get("id")), profile);
        List<String> ids = unique.keySet().stream().sorted().toList();
        List<String> revisions = unique.values().stream().map(profile -> String.valueOf(profile.get("revision"))).sorted().toList();
        return fields("id", ids.size() == 1 ? ids.get(0) : null,
                "revision", ids.size() == 1 ? revisions.get(0) : sha256Json(fields("ids", ids, "revisions", revisions)));
    }

    private static Map<String, Object> mergedParameters(Map<String, Object> defaults, Map<String, Object> overrides) {
        Map<String, Object> values = new LinkedHashMap<>(defaults);
        values.putAll(overrides);
        return values;
    }

    private void bindBase(Map<String, Object> profile, Map<String, Object> binding, String bindingId, String profilePath,
                          List<Map<String, Object>> queries, List<Map<String, Object>> provenance,
                          String principal, boolean admin, Set<String> selectedTargets,
                          BusinessCallContext callContext, CatalogView activeCatalog) {
        String profileId = String.valueOf(profile.get("id"));
        List<Map<String, Object>> metricDefinitions = listOfMaps(profile.get("metrics"));
        boolean containsCalls = metricDefinitions.stream().anyMatch(metric -> metric.containsKey("call"));
        if (containsCalls) {
            if (metricDefinitions.stream().anyMatch(metric -> !metric.containsKey("call")))
                throw new IllegalArgumentException("A Metrics Profile cannot mix Prometheus queries and business calls.");
            if (binding.containsKey("source") || binding.containsKey("tenant") || binding.containsKey("targets")
                    || binding.containsKey("targetIds") || binding.containsKey("parameters"))
                throw new IllegalArgumentException("Business-call profile bindings use scope and workloadId only.");
            String scope = String.valueOf(binding.getOrDefault("scope", "job"));
            if (!Set.of("job", "workload").contains(scope))
                throw new IllegalArgumentException("Business-call scope must be job or workload.");
            String workloadId = nullableText(binding.get("workloadId"));
            if ("job".equals(scope) && workloadId != null)
                throw new IllegalArgumentException("workloadId is only valid when scope is workload.");
            if ("workload".equals(scope)) {
                if (workloadId == null || !ID.matcher(workloadId).matches())
                    throw new IllegalArgumentException("A workload-scoped business metric requires one valid workloadId.");
                if (callContext != null && !callContext.workloadIds().contains(workloadId))
                    throw new IllegalArgumentException("Business metric workloadId must match exactly one validated LOAD workload.");
            }
            for (Map<String, Object> metric : metricDefinitions) {
                boolean multiOutput = Boolean.TRUE.equals(metric.get("multiOutput"));
                Map<String, Object> mapping = objectOrEmpty(metric.get("mapping"));
                if (multiOutput && nullableText(mapping.get("workloadColumn")) != null
                        && ("workload".equals(scope) || workloadId != null))
                    throw new IllegalArgumentException("Row-mapped business metrics use the immutable LOAD Workload identity columns; do not bind one workloadId.");
                String call = requiredText(metric, "call").trim();
                att.template.ToolCallParser.ParsedCall parsed;
                try { parsed = new att.template.ToolCallParser().parse(call); }
                catch (RuntimeException invalid) { throw new IllegalArgumentException("Business metric call is invalid."); }
                String callName = parsed.name();
                String callType, sourceId, sourceName;
                if (callName.startsWith("db.")) {
                    String[] parts = callName.split("\\.", -1);
                    if (parts.length != 3 || parts[1].isBlank() || !Set.of("scalar", "query").contains(parts[2]))
                        throw new IllegalArgumentException("Business DBHelper calls must use db.<id>.scalar or db.<id>.query.");
                    if (callContext != null && callContext.frameworkConfig().dbHelper(parts[1]) == null)
                        throw new IllegalArgumentException("Business metric references an unknown DBHelper in the selected Environment.");
                    callType = "DBHELPER"; sourceId = "dbhelper:" + parts[1]; sourceName = "DBHelper " + parts[1];
                } else {
                    if (!ID.matcher(callName).matches()) throw new IllegalArgumentException("Business metric Package Tool id is invalid.");
                    att.config.ToolConfig tool = callContext == null ? null : callContext.frameworkConfig().tool(callName);
                    if (callContext != null && tool == null)
                        throw new IllegalArgumentException("Business metric references an unknown Package Tool in the selected Environment.");
                    if (tool != null && tool.sshHelper() != null && !tool.sshHelper().isBlank()) {
                        att.config.SshHelperConfig helper = callContext.frameworkConfig().sshHelper(tool.sshHelper());
                        String strategy = tool.sshSelectionStrategy() == null || tool.sshSelectionStrategy().isBlank()
                                ? helper == null ? "" : helper.strategy() : tool.sshSelectionStrategy();
                        if ("all".equalsIgnoreCase(strategy))
                            throw new IllegalArgumentException("Business metric Package Tools cannot use an SSH helper strategy that fans out to all hosts.");
                    }
                    if (!Boolean.TRUE.equals(metric.get("sideEffectsAcknowledged")))
                        throw new IllegalArgumentException("Package Tool business metrics require sideEffectsAcknowledged: true.");
                    callType = "PACKAGE_TOOL"; sourceId = "package-tool:" + callName; sourceName = "Package Tool " + callName;
                }
                String sampling = String.valueOf(metric.get("sampling"));
                String observationKind = "afterDrain".equals(sampling) ? "timed-snapshot" : "window-aggregate";
                List<WorkloadSubject> subjects = businessCallSubjects(metric, scope, workloadId, callContext);
                for (WorkloadSubject subject : subjects) {
                    String subjectScope = subject == null ? scope : subject.scope();
                    String resolvedWorkloadId = subject == null ? workloadId : subject.workloadId();
                    String resolvedMixId = subject == null ? null : subject.mixId();
                    String targetId = subject == null ? ("workload".equals(scope) ? workloadId : "job")
                            : subject.targetId() == null ? subject.workloadId() : subject.targetId();
                    String targetType = subject == null ? scope
                            : subject.targetType() == null ? subject.scope() : subject.targetType();
                    String subjectKey = subject == null ? ("workload".equals(scope) ? workloadId : "job") : subject.key();
                    String stableId = "att-call/" + profilePath + "/" + subjectKey.replace('\u0000', '/') + "/" + metric.get("id");
                    String callGroupId = multiOutput
                            ? "att-call/" + profilePath + "/" + bindingId + "/" + metric.get("callGroupId")
                            : stableId;
                    Map<String, Object> row = fields("id", stableId, "bindingId", bindingId, "profile", profileId,
                            "profilePath", profilePath, "sourceId", sourceId, "sourceName", sourceName,
                            "sourceType", callType, "targetId", targetId, "targetType", targetType,
                            "metricId", metric.get("id"), "title", metric.get("title"),
                            "category", metric.getOrDefault("category", profile.getOrDefault("category", "app")),
                            "unit", metric.get("unit"), "kind", metric.getOrDefault("kind", "gauge"),
                            "observationType", "business-call", "observationKind", observationKind,
                            "sampling", sampling, "window", metric.get("window"), "call", call,
                            "callGroupId", callGroupId,
                            "callType", callType, "callName", callType.equals("DBHELPER") ? callName.split("\\.", -1)[1] : callName,
                            "valuePath", metric.get("valuePath"), "column", metric.get("column"),
                            "mapping", multiOutput ? mapping : null, "multiOutput", multiOutput,
                            "sideEffectsAcknowledged", Boolean.TRUE.equals(metric.get("sideEffectsAcknowledged")),
                            "scope", subjectScope, "subjectKey", subjectKey,
                            "workloadId", resolvedWorkloadId, "mixId", resolvedMixId,
                            "callWorkloadId", multiOutput && nullableText(mapping.get("workloadColumn")) != null
                                    ? null : resolvedWorkloadId,
                            "profileRevision", sha256Json(profile), "sourceRevision", callContext == null ? null : callContext.runtimeConfigRevision(),
                            "targetRevision", callContext == null ? null : callContext.packageRevision());
                    queries.add(row);
                    provenance.add(fields("profile", profileId, "profilePath", profilePath, "sourceId", sourceId,
                            "sourceName", sourceName, "targetId", targetId, "targetType", targetType,
                            "metricId", metric.get("id"), "profileRevision", sha256Json(profile),
                            "sourceRevision", callContext == null ? null : callContext.runtimeConfigRevision(),
                            "targetRevision", callContext == null ? null : callContext.packageRevision(),
                            "scope", subjectScope, "workloadId", resolvedWorkloadId, "mixId", resolvedMixId));
                }
            }
            return;
        }
        String sourceId = nullableText(binding.get("source"));
        if (sourceId == null) throw new IllegalArgumentException("A registered Data Source is required for profile " + profileId + ".");
        Map<String, Object> source = activeCatalog.sources.get(sourceId);
        if (source == null) throw new IllegalArgumentException("Registered Data Source not found: " + sourceId + ".");
        if (!sourceAllowed(source, principal, admin)) throw new ServerRuntime.NotFoundException();
        String tenant = nullableText(binding.get("tenant"));
        if (tenant == null) tenant = nullableText(source.get("defaultTenant"));
        if (tenant != null && !listOfStrings(source.get("allowedTenants")).contains(tenant)) throw new IllegalArgumentException("The selected Prometheus tenant is not allowed by the Data Source.");
        List<Map<String, Object>> targetBindings = listOfMaps(binding.get("targets"));
        if (targetBindings.isEmpty()) throw new IllegalArgumentException("Profile " + profileId + " has no target bindings.");
        if (targetBindings.size() > sourceInt(source, "maxTargets")) throw new IllegalArgumentException("Profile exceeds the Data Source target limit.");
        Map<String, Object> definitions = objectOrEmpty(profile.get("params"));
        Map<String, Object> defaults = objectOrEmpty(profile.get("parameters"));
        Map<String, Object> overrides = objectOrEmpty(binding.get("parameters"));
        Set<String> overridable = stringSet(profile.get("overridableParams"), "overridableParams");
        for (String name : overrides.keySet()) if (!overridable.contains(name))
            throw new IllegalArgumentException("Scenario override is not allowed for parameter " + name + " on " + profileId + ".");
        for (Map<String, Object> target : targetBindings) {
            String targetId = targetId(target);
            if (!selectedTargets.isEmpty() && !selectedTargets.contains(targetId) && !selectedTargets.contains(profilePath + "/" + targetId)) continue;
            Map<String, Object> targetParams = targetParameters(target);
            Map<String, Object> parameters = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : definitions.entrySet()) {
                Map<String, Object> definition = object(entry.getValue(), "parameter " + entry.getKey());
                Object value = definition.get("default");
                if (defaults.containsKey(entry.getKey())) value = defaults.get(entry.getKey());
                if (targetParams.containsKey(entry.getKey())) value = targetParams.get(entry.getKey());
                if (overrides.containsKey(entry.getKey())) value = overrides.get(entry.getKey());
                if (value == null && bool(definition.get("required"))) throw new IllegalArgumentException("Required profile parameter " + entry.getKey() + " is missing for target " + targetId + ".");
                if (value != null) parameters.put(entry.getKey(), validateParameter(entry.getKey(), definition, value));
            }
            for (String name : targetParams.keySet()) if (!definitions.containsKey(name)) throw new IllegalArgumentException("Unknown profile parameter " + name + " on target " + targetId + ".");
            for (String name : defaults.keySet()) if (!definitions.containsKey(name)) throw new IllegalArgumentException("Unknown default profile parameter " + name + ".");
            for (String name : overrides.keySet()) if (!definitions.containsKey(name)) throw new IllegalArgumentException("Unknown scenario profile parameter " + name + ".");
            if (parameters.size() != definitions.size() && definitions.values().stream().anyMatch(value -> bool(objectOrEmpty(value).get("required")) && !parameters.containsKey(definitionName(definitions, value))))
                throw new IllegalArgumentException("One or more required profile parameters are missing.");
            for (Map<String, Object> metric : metricDefinitions) {
                String query = interpolate(String.valueOf(metric.get("query")), definitions, parameters);
                String stableId = sourceId + "/" + profilePath + "/" + targetId + "/" + metric.get("id");
                Map<String, Object> row = fields("id", stableId, "bindingId", bindingId, "profile", profileId, "profilePath", profilePath,
                        "sourceId", sourceId, "sourceName", source.get("name"), "tenant", tenant,
                        "targetId", targetId, "targetType", target.getOrDefault("type", profile.getOrDefault("category", "")),
                        "metricId", metric.get("id"), "title", metric.get("title"), "category", metric.getOrDefault("category", profile.getOrDefault("category", "app")),
                        "unit", metric.get("unit"), "kind", metric.get("kind"), "parameters", parameters,
                        "sourceRevision", dataSourceRevision(source), "profileRevision", sha256Json(profile),
                        "targetRevision", sha256Json(target),
                        "query", query, "metricName", metric.get("metricName"),
                        "discriminator", metric.get("discriminator"));
                queries.add(row);
            }
            provenance.add(fields("profile", profileId, "profilePath", profilePath, "sourceId", sourceId,
                    "sourceName", source.get("name"), "tenant", tenant, "targetId", targetId,
                    "targetType", target.getOrDefault("type", ""), "sourceRevision", dataSourceRevision(source),
                    "profileRevision", sha256Json(profile), "targetRevision", sha256Json(target), "parameters", parameters));
        }
    }

    private Map<String, Object> validateSource(Map<String, Object> input, boolean enforceEgressAllowlist) {
        rejectUnknown(input, Set.of("schemaVersion", "id", "name", "provider", "grafanaDatasourceUid", "url", "apiPath", "tls", "auth", "readers", "readRoles", "allowedTenants", "defaultTenant", "limits"), "Data Source");
        if (input.containsKey("schemaVersion") && !"att-sut-metrics-source/v1".equals(input.get("schemaVersion")))
            throw new IllegalArgumentException("Data Source schemaVersion must be att-sut-metrics-source/v1.");
        String id = requiredText(input, "id"), name = requiredText(input, "name"), url = requiredText(input, "url");
        if (!ID.matcher(id).matches() || name.length() > 120 || hasControl(name)) throw new IllegalArgumentException("Data Source id or name is invalid.");
        String provider = String.valueOf(input.getOrDefault("provider", "PROMETHEUS")).toUpperCase(Locale.ROOT);
        if (!Set.of("PROMETHEUS", "GRAFANA").contains(provider))
            throw new IllegalArgumentException("Data Source provider must be PROMETHEUS or GRAFANA.");
        URI uri;
        try { uri = URI.create(url); } catch (RuntimeException malformed) { throw new IllegalArgumentException("Data Source URL is invalid."); }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!("https".equals(scheme) || ("http".equals(scheme) && isLoopbackHost(uri.getHost()))) || uri.getHost() == null
                || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null || uri.getPort() > 65535
                || uri.getPath() != null && List.of(uri.getPath().split("/")).contains(".."))
            throw new IllegalArgumentException("Data Source URL must be HTTPS (or loopback HTTP for local Prometheus) without user info, query, fragment, or parent path.");
        if (enforceEgressAllowlist) enforceAllowedPrometheusUri(uri);
        String apiPath = String.valueOf(input.getOrDefault("apiPath", "/api/v1/query_range"));
        if (!apiPath.startsWith("/") || apiPath.contains("..") || apiPath.contains("?") || apiPath.contains("#") || apiPath.length() > 256)
            throw new IllegalArgumentException("Data Source apiPath must be a fixed safe absolute path.");
        String datasourceUid = nullableText(input.get("grafanaDatasourceUid"));
        if ("GRAFANA".equals(provider)) {
            if (datasourceUid == null || !GRAFANA_UID.matcher(datasourceUid).matches())
                throw new IllegalArgumentException("Grafana sources require one approved datasource UID.");
            if (!"/api/ds/query".equals(apiPath) && input.containsKey("apiPath"))
                throw new IllegalArgumentException("Grafana uses the fixed /api/ds/query endpoint.");
            apiPath = "/api/ds/query";
        } else if (datasourceUid != null) {
            throw new IllegalArgumentException("grafanaDatasourceUid is accepted only for Grafana sources.");
        }
        Map<String, Object> tls = objectOrEmpty(input.get("tls")); rejectUnknown(tls, Set.of("verify", "caSecretRef"), "tls");
        boolean verifyTls = !tls.containsKey("verify") || bool(tls.get("verify"));
        String caRef = nullableText(tls.get("caSecretRef")); if (caRef != null) validateSecretRef(caRef);
        if ("https".equals(scheme) && !verifyTls) throw new IllegalArgumentException("Prometheus TLS certificate verification must remain enabled.");
        Map<String, Object> auth = objectOrEmpty(input.get("auth")); rejectUnknown(auth, Set.of("mode", "secretRef"), "auth");
        String authMode = String.valueOf(auth.getOrDefault("mode", "NONE")).toUpperCase(Locale.ROOT);
        if (!Set.of("NONE", "BEARER", "BASIC").contains(authMode)) throw new IllegalArgumentException("auth.mode must be NONE, BEARER, or BASIC.");
        String secretRef = nullableText(auth.get("secretRef"));
        if (!"NONE".equals(authMode)) { if (secretRef == null) throw new IllegalArgumentException("A server secret reference is required for authenticated sources."); validateSecretRef(secretRef); }
        else if (secretRef != null) throw new IllegalArgumentException("secretRef is not accepted when auth.mode is NONE.");
        if ("GRAFANA".equals(provider) && !"BEARER".equals(authMode))
            throw new IllegalArgumentException("Grafana sources require a server-side service-account BEARER secret.");
        List<String> allowedTenants = checkedStrings(input.get("allowedTenants"), 32, 128, "allowedTenants");
        if ("GRAFANA".equals(provider) && allowedTenants.stream().anyMatch(value -> !GRAFANA_ORG_ID.matcher(value).matches()))
            throw new IllegalArgumentException("Grafana allowedTenants must contain numeric organization IDs.");
        String defaultTenant = nullableText(input.get("defaultTenant"));
        if ("GRAFANA".equals(provider) && (allowedTenants.isEmpty() || defaultTenant == null))
            throw new IllegalArgumentException("Grafana sources require an explicit default organization ID and permitted organization list.");
        if (defaultTenant != null && !allowedTenants.contains(defaultTenant)) throw new IllegalArgumentException("defaultTenant must be listed in allowedTenants.");
        List<String> readers = checkedStrings(input.get("readers"), 256, 120, "readers");
        List<String> readRoles = checkedRoles(input.get("readRoles"));
        Map<String, Object> limits = normalizeLimits(objectOrEmpty(input.get("limits")));
        return fields("schemaVersion", "att-sut-metrics-source/v1", "id", id, "name", name,
                "provider", provider, "grafanaDatasourceUid", datasourceUid, "url", uri.toString(),
                "apiPath", apiPath, "tls", fields("verify", verifyTls, "caSecretRef", caRef),
                "auth", fields("mode", authMode, "secretRef", secretRef), "readers", readers, "readRoles", readRoles,
                "allowedTenants", allowedTenants, "defaultTenant", defaultTenant, "limits", limits,
                "createdAt", Instant.now().toString());
    }

    private Map<String, Object> validateProfile(Map<String, Object> input) {
        return validateProfile(input, sources, profiles);
    }

    private Map<String, Object> validateProfile(Map<String, Object> input,
                                                Map<String, Map<String, Object>> configuredSources,
                                                Map<String, Map<String, Object>> configuredProfiles) {
        if ("att-sut-metrics-profile/v2".equals(input.get("schemaVersion"))) return validateProfileV2(input);
        rejectUnknown(input, Set.of("schemaVersion", "id", "name", "description", "kind", "category", "params", "parameters",
                "overridableParams", "metrics", "includes"), "Metrics Profile");
        if (input.containsKey("schemaVersion") && !"att-sut-metrics-profile/v1".equals(input.get("schemaVersion")))
            throw new IllegalArgumentException("Metrics Profile schemaVersion must be att-sut-metrics-profile/v1.");
        String id = requiredText(input, "id"), name = String.valueOf(input.getOrDefault("name", id));
        if (!ID.matcher(id).matches() || name.length() > 120 || hasControl(name)) throw new IllegalArgumentException("Metrics Profile id or name is invalid.");
        String kind = String.valueOf(input.getOrDefault("kind", "base")).toLowerCase(Locale.ROOT);
        if (!Set.of("base", "composite").contains(kind)) throw new IllegalArgumentException("Metrics Profile kind must be base or composite.");
        String category = String.valueOf(input.getOrDefault("category", "app")).toLowerCase(Locale.ROOT);
        if (!Set.of("os", "jvm", "app", "db", "mq", "custom").contains(category)) throw new IllegalArgumentException("Metrics Profile category is invalid.");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("schemaVersion", "att-sut-metrics-profile/v1"); result.put("id", id); result.put("name", name);
        result.put("description", boundedText(input.get("description"), 512)); result.put("kind", kind); result.put("category", category);
        List<String> overridable = checkedParamNames(input.get("overridableParams"), "overridableParams"); result.put("overridableParams", overridable);
        if ("base".equals(kind)) {
            if (input.containsKey("includes")) throw new IllegalArgumentException("Base profiles cannot include other profiles.");
            Map<String, Object> definitions = validateParamDefinitions(objectOrEmpty(input.get("params")));
            Map<String, Object> parameterDefaults = validateParameterDefaults(objectOrEmpty(input.get("parameters")), definitions);
            List<Map<String, Object>> metrics = validateMetrics(input.get("metrics"), category);
            if (metrics.isEmpty()) throw new IllegalArgumentException("Base profile requires at least one metric definition.");
            for (String param : overridable) if (!definitions.containsKey(param)) throw new IllegalArgumentException("overridableParams contains an undefined parameter: " + param + ".");
            result.put("params", definitions); result.put("parameters", parameterDefaults); result.put("metrics", metrics);
        } else {
            if (input.containsKey("metrics") || input.containsKey("params") || input.containsKey("parameters"))
                throw new IllegalArgumentException("Composite profiles contain base-profile bindings only; source and targets belong on each include.");
            List<Map<String, Object>> includes = validateIncludes(input.get("includes"), configuredSources, configuredProfiles);
            if (includes.isEmpty()) throw new IllegalArgumentException("Composite profiles require at least one include binding.");
            result.put("includes", includes);
        }
        return result;
    }

    private Map<String, Object> validateProfileV2(Map<String, Object> input) {
        verifyContractSchema("att-sut-metrics-profile/v2", input);
        Map<String, Object> result = new LinkedHashMap<>(input);
        String requestedRevision = nullableText(result.remove("revision"));
        String revision = sha256Json(result);
        if (requestedRevision != null && !requestedRevision.equals(revision))
            throw new IllegalArgumentException("Metrics Profile v2 revision does not match its flat definition.");
        result.put("revision", revision);
        Set<String> targetIds = new HashSet<>();
        Map<String, Object> allowed = objectOrEmpty(result.get("allowedBindings"));
        for (Map<String, Object> target : listOfMaps(allowed.get("targets"))) {
            String key = String.valueOf(target.get("type")) + "\u0000" + String.valueOf(target.get("id"));
            if (!targetIds.add(key)) throw new IllegalArgumentException("Flat Profile allowedBindings.targets contains a duplicate target.");
        }
        return result;
    }

    private Map<String, Object> validateMetricSource(Map<String, Object> input) {
        return validateMetricSource(input, sources);
    }

    private Map<String, Object> validateMetricSource(Map<String, Object> input,
                                                    Map<String, Map<String, Object>> configuredSources) {
        return validateMetricSource(input, configuredSources, true);
    }

    private Map<String, Object> validateMetricSource(Map<String, Object> input,
                                                    Map<String, Map<String, Object>> configuredSources,
                                                    boolean requirePinnedConnectionRevision) {
        verifyContractSchema("att-sut-metrics-metric-source/v1", input);
        Map<String, Object> result = new LinkedHashMap<>(input);
        String requestedRevision = nullableText(result.remove("revision"));
        String submittedRevision = sha256Json(result);
        if (requestedRevision != null && !requestedRevision.equals(submittedRevision))
            throw new IllegalArgumentException("Metric Source revision does not match its acquisition and mapping definition.");
        Map<String, Object> submittedMapping = object(result.get("mapping"), "Metric Source mapping");
        String mode = String.valueOf(object(result.get("fetch"), "Metric Source fetch").get("mode"));
        Map<String, Object> canonicalMapping = new LinkedHashMap<>(submittedMapping);
        canonicalMapping.remove("allowedLabels");
        canonicalMapping.remove("labelColumns");
        Object rawLabels = submittedMapping.get("labels");
        if ("prometheus-range".equals(mode)) {
            List<String> retain = rawLabels instanceof Map<?, ?> labelMap
                    ? checkedStrings(object(labelMap, "Metric Source labels").get("retain"), 40, 64, "mapping.labels.retain")
                    : checkedStrings(submittedMapping.get("allowedLabels"), 40, 64, "mapping.allowedLabels");
            for (String label : retain) validateMetricLabelName(label, "mapping.labels.retain");
            canonicalMapping.put("labels", fields("retain", retain));
        } else {
            Map<String, Object> projection = rawLabels instanceof Map<?, ?>
                    ? object(rawLabels, "Metric Source label projection")
                    : objectOrEmpty(submittedMapping.get("labelColumns"));
            List<String> legacyAllowed = checkedStrings(submittedMapping.get("allowedLabels"), 40, 64, "mapping.allowedLabels");
            Map<String, Object> normalizedProjection = new java.util.TreeMap<>();
            if (projection.size() > 40) throw new IllegalArgumentException("Metric Source label mappings may contain at most 40 labels.");
            for (Map.Entry<String, Object> entry : projection.entrySet()) {
                String label = entry.getKey();
                String column = requiredText(fields("column", entry.getValue()), "column");
                validateMetricLabelName(label, "mapping.labels key");
                if (!rawLabelsPresent(rawLabels) && !legacyAllowed.isEmpty() && !legacyAllowed.contains(label))
                    throw new IllegalArgumentException("Legacy mapping.labelColumns entries must be in mapping.allowedLabels.");
                if (!column.matches("[A-Za-z_][A-Za-z0-9_]{0,127}") || isSensitiveMetricLabel(column))
                    throw new IllegalArgumentException("Metric Source label columns must be explicit, bounded, and nonsensitive.");
                normalizedProjection.put(label, column);
            }
            canonicalMapping.put("labels", new LinkedHashMap<>(normalizedProjection));
        }
        result.put("mapping", canonicalMapping);
        String revision = sha256Json(result);
        result.put("revision", revision);
        String id = requiredText(result, "id");
        Map<String, Object> connection = object(result.get("connection"), "Metric Source connection");
        if ("DATA_SOURCE".equals(connection.get("kind"))) {
            String dataSourceId = requiredText(connection, "id");
            Map<String, Object> dataSource = configuredSources.get(dataSourceId);
            if (dataSource == null) throw new IllegalArgumentException("Metric Source references an unknown Data Source: " + dataSourceId + ".");
            if (requirePinnedConnectionRevision && !dataSourceRevision(dataSource).equals(connection.get("revision")))
                throw new IllegalArgumentException("Metric Source connection revision is stale; reload the registered Data Source.");
        }
        return result;
    }

    private static boolean rawLabelsPresent(Object labels) {
        return labels instanceof Map<?, ?>;
    }

    private static void validateMetricLabelName(String label, String field) {
        if (!label.matches("[A-Za-z_][A-Za-z0-9_]{0,63}") || label.startsWith("__") || isSensitiveMetricLabel(label))
            throw new IllegalArgumentException(field + " must use a bounded, nonreserved, nonsensitive label name.");
    }

    private Map<String, Object> validateGroup(Map<String, Object> input) {
        verifyContractSchema("att-sut-metrics-group/v1", input);
        for (String label : objectOrEmpty(objectOrEmpty(input.get("match")).get("labels")).keySet())
            if (isSensitiveMetricLabel(label))
                throw new IllegalArgumentException("Metric Group matches cannot include sensitive label names.");
        return new LinkedHashMap<>(input);
    }

    private static boolean isSensitiveMetricLabel(String label) {
        String normalized = label.toLowerCase(Locale.ROOT).replaceAll("[^a-z]", "");
        return SENSITIVE_METRIC_LABEL_PARTS.stream().anyMatch(normalized::contains);
    }

    private void verifyContractSchema(String schemaName, Map<String, Object> input) {
        try { att.validation.JsonSchemaVerifier.verify(att.validation.SchemaFiles.resolveVersion(dataDir, schemaName), input); }
        catch (Exception invalid) { throw new IllegalArgumentException("SUT Metrics definition does not match " + schemaName + ".", invalid); }
    }

    private void validateProfileReferences() {
        validateProfileReferences(metricSources, metricGroups, profiles);
    }

    private void validateProfileReferences(Map<String, Map<String, Object>> configuredMetricSources,
                                           Map<String, Map<String, Object>> configuredGroups,
                                           Map<String, Map<String, Object>> configuredProfiles) {
        for (Map<String, Object> profile : configuredProfiles.values()) {
            if (!"att-sut-metrics-profile/v2".equals(profile.get("schemaVersion"))) continue;
            for (String id : listOfStrings(profile.get("metricSourceIds")))
                if (!configuredMetricSources.containsKey(id)) throw new IllegalArgumentException("Flat Profile references an unknown Metric Source: " + id + ".");
            List<Map<String, Object>> selectedGroups = new ArrayList<>();
            for (String id : listOfStrings(profile.get("groupIds"))) {
                if (!configuredGroups.containsKey(id)) throw new IllegalArgumentException("Flat Profile references an unknown Metric Group: " + id + ".");
                selectedGroups.add(configuredGroups.get(id));
            }
            validateGroupSelection(selectedGroups);
        }
    }

    private Map<String, Object> validateParamDefinitions(Map<String, Object> raw) {
        if (raw.size() > 32) throw new IllegalArgumentException("A base profile may define at most 32 parameters.");
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            if (!PARAM.matcher(entry.getKey()).matches()) throw new IllegalArgumentException("Profile parameter name is invalid: " + entry.getKey() + ".");
            Map<String, Object> definition = object(entry.getValue(), "parameter " + entry.getKey());
            rejectUnknown(definition, Set.of("type", "required", "default", "allowedValues"), "parameter definition");
            String type = String.valueOf(definition.getOrDefault("type", "promLabelValue"));
            if (!Set.of("promLabelValue", "promLabelRegex", "text", "enum", "number", "duration").contains(type)) throw new IllegalArgumentException("Unsupported profile parameter type " + type + ".");
            List<Object> allowed = new ArrayList<>(); Object rawAllowed = definition.get("allowedValues");
            if (rawAllowed != null) {
                if (!(rawAllowed instanceof List<?> values) || values.isEmpty() || values.size() > 64) throw new IllegalArgumentException("allowedValues must contain 1 to 64 values.");
                for (Object value : values) allowed.add(validateTyped(type, value));
            }
            if ("enum".equals(type) && allowed.isEmpty()) throw new IllegalArgumentException("enum profile parameters require allowedValues.");
            Object defaultValue = definition.get("default"); if (defaultValue != null) defaultValue = validateTyped(type, defaultValue);
            if (defaultValue != null && !allowed.isEmpty() && !allowed.contains(defaultValue)) throw new IllegalArgumentException("Parameter default is outside allowedValues.");
            Map<String, Object> normalized = fields("type", type, "required", bool(definition.get("required")), "default", defaultValue);
            if (!allowed.isEmpty()) normalized.put("allowedValues", allowed);
            out.put(entry.getKey(), normalized);
        }
        return out;
    }

    private Map<String, Object> validateParameterDefaults(Map<String, Object> submitted, Map<String, Object> definitions) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : submitted.entrySet()) {
            Map<String, Object> definition = objectOrEmpty(definitions.get(entry.getKey()));
            if (definition.isEmpty()) throw new IllegalArgumentException("Profile default references an undefined parameter: " + entry.getKey() + ".");
            out.put(entry.getKey(), validateParameter(entry.getKey(), definition, entry.getValue()));
        }
        return out;
    }

    private List<Map<String, Object>> validateMetrics(Object raw, String category) {
        if (!(raw instanceof List<?> list) || list.size() > 64) throw new IllegalArgumentException("Base profile metrics must be an array of at most 64 definitions.");
        Set<String> ids = new HashSet<>(), groupedInputIds = new HashSet<>(), normalizedGroupIds = new HashSet<>();
        Map<String, Map<String, Object>> multiOutputGroups = new LinkedHashMap<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object value : list) {
            if (out.size() >= MAX_EXPANDED_METRICS)
                throw new IllegalArgumentException("Base profile exceeds the 64 declared metric limit.");
            Map<String, Object> metric = object(value, "metric definition");
            rejectUnknown(metric, Set.of("id", "title", "unit", "kind", "category", "query", "metricName", "discriminator", "call",
                    "sampling", "window", "valuePath", "sideEffectsAcknowledged", "outputs", "mapping",
                    "callGroupId", "column", "multiOutput"), "metric definition");
            if (metric.containsKey("outputs")) {
                String groupId = requiredText(metric, "id");
                if (!ID.matcher(groupId).matches() || !groupedInputIds.add(groupId)
                        || normalizedGroupIds.contains(groupId))
                    throw new IllegalArgumentException("Business call group id is invalid or duplicated.");
                if (metric.containsKey("query") || metric.containsKey("title") || metric.containsKey("unit")
                        || metric.containsKey("kind") || metric.containsKey("category") || metric.containsKey("valuePath"))
                    throw new IllegalArgumentException("A multi-output business call defines metric metadata inside outputs only.");
                String call = requiredText(metric, "call").trim();
                validateBusinessCall(call);
                att.template.ToolCallParser.ParsedCall parsed = new att.template.ToolCallParser().parse(call);
                if (parsed.name().startsWith("db.") && !parsed.name().matches("db\\.[A-Za-z0-9._-]+\\.query"))
                    throw new IllegalArgumentException("Multi-output DBHelper calls must use db.<id>.query.");
                String sampling = String.valueOf(metric.getOrDefault("sampling", "afterDrain"));
                String window = nullableText(metric.get("window"));
                validateBusinessSampling(sampling, window);
                if (metric.containsKey("sideEffectsAcknowledged") && !(metric.get("sideEffectsAcknowledged") instanceof Boolean))
                    throw new IllegalArgumentException("sideEffectsAcknowledged must be a boolean.");
                Map<String, Object> mapping = validateBusinessMapping(metric.get("mapping"));
                Map<String, Object> groupConfig = fields("call", call, "sampling", sampling, "window", window,
                        "sideEffectsAcknowledged", Boolean.TRUE.equals(metric.get("sideEffectsAcknowledged")), "mapping", mapping);
                registerMultiOutputGroup(multiOutputGroups, groupId, groupConfig);
                Object rawOutputs = metric.get("outputs");
                if (!(rawOutputs instanceof List<?> outputs) || outputs.isEmpty() || outputs.size() > 64)
                    throw new IllegalArgumentException("Business call outputs must contain 1 to 64 declared metrics.");
                for (Object rawOutput : outputs) {
                    if (out.size() >= MAX_EXPANDED_METRICS)
                        throw new IllegalArgumentException("Base profile exceeds the 64 declared metric limit.");
                    Map<String, Object> output = object(rawOutput, "business metric output");
                    rejectUnknown(output, Set.of("id", "title", "column", "unit", "kind", "category"), "business metric output");
                    Map<String, Object> normalized = validateBusinessOutput(output, category, ids);
                    normalized.putAll(fields("call", call, "sampling", sampling, "window", window,
                            "sideEffectsAcknowledged", Boolean.TRUE.equals(metric.get("sideEffectsAcknowledged")),
                            "callGroupId", groupId, "mapping", mapping, "multiOutput", Boolean.TRUE));
                    out.add(normalized);
                }
                continue;
            }
            boolean normalizedMultiOutput = metric.containsKey("multiOutput") || metric.containsKey("callGroupId")
                    || metric.containsKey("column");
            if (normalizedMultiOutput) {
                if (!Boolean.TRUE.equals(metric.get("multiOutput")) || !metric.containsKey("callGroupId")
                        || !metric.containsKey("column") || metric.containsKey("query")
                        || metric.containsKey("outputs") || metric.containsKey("valuePath"))
                    throw new IllegalArgumentException("Normalized multi-output metrics require callGroupId, column, and multiOutput: true.");
                String groupId = requiredText(metric, "callGroupId");
                if (!ID.matcher(groupId).matches() || groupedInputIds.contains(groupId))
                    throw new IllegalArgumentException("Business call group id is invalid or mixed with grouped definitions.");
                normalizedGroupIds.add(groupId);
                String call = requiredText(metric, "call").trim();
                validateBusinessCall(call);
                att.template.ToolCallParser.ParsedCall parsed = new att.template.ToolCallParser().parse(call);
                if (parsed.name().startsWith("db.") && !parsed.name().matches("db\\.[A-Za-z0-9._-]+\\.query"))
                    throw new IllegalArgumentException("Multi-output DBHelper calls must use db.<id>.query.");
                String sampling = String.valueOf(metric.getOrDefault("sampling", "afterDrain"));
                String window = nullableText(metric.get("window"));
                validateBusinessSampling(sampling, window);
                if (metric.containsKey("sideEffectsAcknowledged") && !(metric.get("sideEffectsAcknowledged") instanceof Boolean))
                    throw new IllegalArgumentException("sideEffectsAcknowledged must be a boolean.");
                Map<String, Object> mapping = validateBusinessMapping(metric.get("mapping"));
                Map<String, Object> groupConfig = fields("call", call, "sampling", sampling, "window", window,
                        "sideEffectsAcknowledged", Boolean.TRUE.equals(metric.get("sideEffectsAcknowledged")), "mapping", mapping);
                registerMultiOutputGroup(multiOutputGroups, groupId, groupConfig);
                Map<String, Object> normalized = validateBusinessOutput(metric, category, ids);
                normalized.putAll(fields("call", call, "sampling", sampling, "window", window,
                        "sideEffectsAcknowledged", Boolean.TRUE.equals(metric.get("sideEffectsAcknowledged")),
                        "callGroupId", groupId, "mapping", mapping, "multiOutput", Boolean.TRUE));
                out.add(normalized);
                continue;
            }
            if (metric.containsKey("mapping"))
                throw new IllegalArgumentException("Business metric mapping is only valid with multi-output calls.");
            String id = requiredText(metric, "id"), title = requiredText(metric, "title"), unit = requiredText(metric, "unit"), kind = String.valueOf(metric.getOrDefault("kind", "gauge"));
            boolean queryMetric = metric.containsKey("query"), callMetric = metric.containsKey("call");
            if (queryMetric == callMetric) throw new IllegalArgumentException("Each metric definition requires exactly one of query or call.");
            String query = queryMetric ? requiredText(metric, "query").trim() : null;
            if (!ID.matcher(id).matches() || !ids.add(id) || title.length() > 120
                    || queryMetric && (query.length() > 4096 || query.contains(";") || query.contains("http://")
                    || query.contains("https://") || query.isBlank())) throw new IllegalArgumentException("Metric id or PromQL expression is invalid.");
            if (!Set.of("percent", "bytes", "bytes_per_second", "seconds", "milliseconds", "count", "transactions", "ratio", "cores", "custom").contains(unit)) throw new IllegalArgumentException("Unsupported metric unit " + unit + ".");
            if (!Set.of("gauge", "rate", "counter", "histogram").contains(kind)) throw new IllegalArgumentException("Unsupported metric kind " + kind + ".");
            String metricCategory = String.valueOf(metric.getOrDefault("category", category)).toLowerCase(Locale.ROOT);
            if (!Set.of("os", "jvm", "app", "db", "mq", "custom").contains(metricCategory)) throw new IllegalArgumentException("Metric category is invalid.");
            if (queryMetric) {
                String metricName = nullableText(metric.get("metricName"));
                if (metricName != null && (!metricName.matches("[A-Za-z_:][A-Za-z0-9_:]{0,127}")))
                    throw new IllegalArgumentException("Prometheus metricName is invalid.");
                Map<String, Object> discriminator = objectOrEmpty(metric.get("discriminator"));
                if (discriminator.size() > 40) throw new IllegalArgumentException("A Prometheus discriminator may contain at most 40 labels.");
                Map<String, Object> normalizedDiscriminator = new LinkedHashMap<>();
                for (Map.Entry<String, Object> entry : discriminator.entrySet()) {
                    if (!entry.getKey().matches("[A-Za-z_][A-Za-z0-9_]{0,63}")
                            || !(entry.getValue() instanceof String text) || text.length() > 512 || hasControl(text))
                        throw new IllegalArgumentException("Prometheus discriminator labels must have safe names and bounded string values.");
                    normalizedDiscriminator.put(entry.getKey(), entry.getValue());
                }
                out.add(fields("id", id, "title", title, "unit", unit, "kind", kind, "category", metricCategory,
                        "query", query, "metricName", metricName,
                        "discriminator", normalizedDiscriminator.isEmpty() ? null : normalizedDiscriminator));
            } else {
                if (metric.containsKey("metricName") || metric.containsKey("discriminator"))
                    throw new IllegalArgumentException("Prometheus output routing fields are valid only on query metrics.");
                String call = requiredText(metric, "call").trim();
                if (call.length() > 4096 || hasControl(call)) throw new IllegalArgumentException("Business metric call exceeds its safe length.");
                try { new att.template.ToolCallParser().parse(call); }
                catch (RuntimeException invalid) { throw new IllegalArgumentException("Business metric call is invalid."); }
                String sampling = String.valueOf(metric.getOrDefault("sampling", "afterDrain"));
                String window = nullableText(metric.get("window"));
                validateBusinessSampling(sampling, window);
                String valuePath = nullableText(metric.get("valuePath"));
                if (valuePath != null && (valuePath.length() > 256 || hasControl(valuePath)
                        || !valuePath.matches("[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*|\\[[0-9]{1,6}\\]){0,16}")))
                    throw new IllegalArgumentException("Business metric valuePath must be a bounded object/list path.");
                if (metric.containsKey("sideEffectsAcknowledged") && !(metric.get("sideEffectsAcknowledged") instanceof Boolean))
                    throw new IllegalArgumentException("sideEffectsAcknowledged must be a boolean.");
                out.add(fields("id", id, "title", title, "unit", unit, "kind", kind, "category", metricCategory,
                        "call", call, "sampling", sampling, "window", window, "valuePath", valuePath,
                        "sideEffectsAcknowledged", Boolean.TRUE.equals(metric.get("sideEffectsAcknowledged"))));
            }
        }
        Set<String> callGroupIds = new HashSet<>(groupedInputIds);
        callGroupIds.addAll(normalizedGroupIds);
        if (callGroupIds.stream().anyMatch(ids::contains))
            throw new IllegalArgumentException("Business call group ids must be distinct from metric ids.");
        return out;
    }

    private static Map<String, Object> validateBusinessOutput(Map<String, Object> output, String defaultCategory,
                                                               Set<String> ids) {
        String id = requiredText(output, "id"), title = requiredText(output, "title");
        String column = requiredText(output, "column"), unit = requiredText(output, "unit");
        String kind = String.valueOf(output.getOrDefault("kind", "gauge"));
        if (!ID.matcher(id).matches() || !ids.add(id) || title.length() > 120 || hasControl(title))
            throw new IllegalArgumentException("Business metric output id or title is invalid or duplicated.");
        if (!column.matches("[A-Za-z_][A-Za-z0-9_]{0,127}"))
            throw new IllegalArgumentException("Business metric output column must be an explicit bounded column name.");
        if (!Set.of("percent", "bytes", "bytes_per_second", "seconds", "milliseconds", "count", "transactions", "ratio", "cores", "custom").contains(unit))
            throw new IllegalArgumentException("Unsupported metric unit " + unit + ".");
        if (!Set.of("gauge", "rate", "counter", "histogram").contains(kind))
            throw new IllegalArgumentException("Unsupported metric kind " + kind + ".");
        String metricCategory = String.valueOf(output.getOrDefault("category", defaultCategory)).toLowerCase(Locale.ROOT);
        if (!Set.of("os", "jvm", "app", "db", "mq", "custom").contains(metricCategory))
            throw new IllegalArgumentException("Metric category is invalid.");
        return fields("id", id, "title", title, "unit", unit, "kind", kind, "category", metricCategory, "column", column);
    }

    private static void registerMultiOutputGroup(Map<String, Map<String, Object>> groups, String groupId,
                                                 Map<String, Object> configuration) {
        Map<String, Object> prior = groups.putIfAbsent(groupId, configuration);
        if (prior != null && !prior.equals(configuration))
            throw new IllegalArgumentException("Metrics sharing a business call group must use the same call, sampling, and row mapping.");
    }

    private static void validateBusinessCall(String call) {
        if (call.length() > 4096 || hasControl(call)) throw new IllegalArgumentException("Business metric call exceeds its safe length.");
        try { new att.template.ToolCallParser().parse(call); }
        catch (RuntimeException invalid) { throw new IllegalArgumentException("Business metric call is invalid."); }
    }

    private static void validateBusinessSampling(String sampling, String window) {
        if (!Set.of("afterDrain", "windowQuery").contains(sampling))
            throw new IllegalArgumentException("Business metric sampling must be afterDrain or windowQuery.");
        if ("windowQuery".equals(sampling) && !"steady".equals(window))
            throw new IllegalArgumentException("windowQuery business metrics require window: steady.");
        if ("afterDrain".equals(sampling) && window != null)
            throw new IllegalArgumentException("afterDrain business metrics do not accept a query window.");
    }

    private static Map<String, Object> validateBusinessMapping(Object raw) {
        if (raw != null && !(raw instanceof Map<?, ?>))
            throw new IllegalArgumentException("Business metric mapping must be an object.");
        Map<String, Object> input = objectOrEmpty(raw);
        rejectUnknown(input, Set.of("rows", "workloadColumn", "mixColumn", "labels", "allowedLabels", "labelColumns"), "business metric mapping");
        String rows = String.valueOf(input.getOrDefault("rows", "rows"));
        if (rows.length() > 256 || hasControl(rows)
                || !rows.matches("[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*|\\[[0-9]{1,6}\\]){0,16}"))
            throw new IllegalArgumentException("Business metric mapping.rows must be a bounded object/list path.");
        String workloadColumn = nullableText(input.get("workloadColumn"));
        String mixColumn = nullableText(input.get("mixColumn"));
        List<String> legacyAllowedLabels = checkedStrings(input.get("allowedLabels"), 40, 64, "mapping.allowedLabels");
        boolean canonicalLabels = input.get("labels") instanceof Map<?, ?>;
        Map<String, Object> rawLabelColumns = canonicalLabels
                ? object(input.get("labels"), "business metric labels") : objectOrEmpty(input.get("labelColumns"));
        if (rawLabelColumns.size() > 40) throw new IllegalArgumentException("Business metric labels may contain at most 40 mappings.");
        Map<String, Object> labelColumns = new java.util.TreeMap<>();
        for (Map.Entry<String, Object> entry : rawLabelColumns.entrySet()) {
            String label = entry.getKey(), column = requiredText(fields("column", entry.getValue()), "column");
            validateMetricLabelName(label, "mapping.labels key");
            if (!canonicalLabels && !legacyAllowedLabels.isEmpty() && !legacyAllowedLabels.contains(label))
                throw new IllegalArgumentException("Legacy mapping.labelColumns entries must be in mapping.allowedLabels.");
            if (!column.matches("[A-Za-z_][A-Za-z0-9_]{0,127}") || isSensitiveMetricLabel(column))
                throw new IllegalArgumentException("mapping.labels must map labels to explicit bounded nonsensitive columns.");
            labelColumns.put(label, column);
        }
        if (!canonicalLabels && !labelColumns.isEmpty() && legacyAllowedLabels.isEmpty())
            throw new IllegalArgumentException("Legacy mapping.labelColumns requires a nonempty mapping.allowedLabels list.");
        for (String column : List.of(workloadColumn == null ? "" : workloadColumn, mixColumn == null ? "" : mixColumn))
            if (!column.isEmpty() && !column.matches("[A-Za-z_][A-Za-z0-9_]{0,127}"))
                throw new IllegalArgumentException("Business metric mapping columns must be explicit bounded column names.");
        if (mixColumn != null && workloadColumn == null)
            throw new IllegalArgumentException("mapping.mixColumn requires mapping.workloadColumn.");
        Map<String, Object> normalized = fields("rows", rows, "workloadColumn", workloadColumn, "mixColumn", mixColumn,
                "labels", new LinkedHashMap<>(labelColumns));
        return normalized;
    }

    private static List<WorkloadSubject> businessCallSubjects(Map<String, Object> metric, String scope,
                                                               String workloadId, BusinessCallContext callContext) {
        Map<String, Object> mapping = objectOrEmpty(metric.get("mapping"));
        String workloadColumn = nullableText(mapping.get("workloadColumn"));
        String mixColumn = nullableText(mapping.get("mixColumn"));
        if (Boolean.TRUE.equals(metric.get("multiOutput")) && workloadColumn != null) {
            if (callContext == null || callContext.workloadSubjects().isEmpty())
                throw new IllegalArgumentException("Row-mapped business metrics require the validated immutable LOAD Workload and mix identities.");
            if (mixColumn != null) return callContext.workloadSubjects();
            // Without a mix column, each result row is explicitly Workload-scoped, including mixed Workloads.
            Map<String, WorkloadSubject> byWorkload = new LinkedHashMap<>();
            for (WorkloadSubject subject : callContext.workloadSubjects()) {
                WorkloadSubject expected = subject.mixedWorkload()
                        ? new WorkloadSubject(subject.workloadId(), null, null, null, true) : subject;
                byWorkload.putIfAbsent(subject.workloadId(), expected);
            }
            return List.copyOf(byWorkload.values());
        }
        if ("workload".equals(scope)) {
            boolean mixed = callContext != null && callContext.workloadSubjects().stream()
                    .anyMatch(subject -> workloadId.equals(subject.workloadId()) && subject.mixedWorkload());
            return Collections.singletonList(new WorkloadSubject(workloadId, null, "workload", workloadId, mixed));
        }
        return Collections.singletonList(null);
    }

    private List<Map<String, Object>> validateTargets(Object raw, String field) {
        if (!(raw instanceof List<?> list) || list.isEmpty() || list.size() > MAX_EXPANDED_TARGETS) throw new IllegalArgumentException(field + " must contain 1 to 64 targets.");
        List<Map<String, Object>> targets = new ArrayList<>(); Set<String> ids = new HashSet<>();
        for (Object value : list) {
            Map<String, Object> target = object(value, field + " target");
            if (target.size() > 40) throw new IllegalArgumentException("Target has too many parameters.");
            String id = nullableText(target.get("id")); if (id == null) id = nullableText(target.get("alias"));
            if (id != null && (!ID.matcher(id).matches() || !ids.add(id))) throw new IllegalArgumentException("Target id or alias is invalid or duplicated.");
            String type = nullableText(target.get("type")); if (type != null && (type.length() > 64 || hasControl(type))) throw new IllegalArgumentException("Target type is invalid.");
            Object params = target.get("parameters"); if (params != null) object(params, "target parameters");
            for (String key : target.keySet()) if (!Set.of("id", "alias", "type", "tenant", "parameters").contains(key) && !PARAM.matcher(key).matches())
                throw new IllegalArgumentException("Target parameter name is invalid: " + key + ".");
            Map<String, Object> copied = new LinkedHashMap<>(target);
            targets.add(copied);
        }
        return targets;
    }

    private List<Map<String, Object>> validateIncludes(Object raw) {
        return validateIncludes(raw, sources, profiles);
    }

    private List<Map<String, Object>> validateIncludes(Object raw,
                                                       Map<String, Map<String, Object>> configuredSources,
                                                       Map<String, Map<String, Object>> configuredProfiles) {
        if (!(raw instanceof List<?> list) || list.size() > 16) throw new IllegalArgumentException("Composite includes must contain at most 16 bindings.");
        List<Map<String, Object>> out = new ArrayList<>(); Set<String> aliases = new HashSet<>();
        for (int i = 0; i < list.size(); i++) {
            Map<String, Object> include = object(list.get(i), "includes[" + i + "]");
            rejectUnknown(include, Set.of("profile", "alias", "source", "tenant", "targets", "parameters", "scope", "workloadId"), "include binding");
            String child = requiredText(include, "profile");
            String alias = nullableText(include.get("alias"));
            if (alias == null) alias = child;
            Map<String, Object> childProfile = configuredProfiles.get(child);
            if (childProfile == null || !"base".equals(childProfile.get("kind")))
                throw new IllegalArgumentException("Composite profiles may include existing base profiles only.");
            if (!ID.matcher(alias).matches() || !aliases.add(alias)) throw new IllegalArgumentException("Composite profile include has a duplicate or invalid alias; repeated base profiles require distinct explicit aliases.");
            Map<String, Object> binding = new LinkedHashMap<>(include); binding.put("profile", child); binding.put("alias", alias);
            boolean businessCall = listOfMaps(childProfile.get("metrics")).stream().allMatch(metric -> metric.containsKey("call"));
            if (businessCall) {
                if (include.containsKey("source") || include.containsKey("tenant") || include.containsKey("targets")
                        || include.containsKey("parameters"))
                    throw new IllegalArgumentException("Business-call composite includes use scope and workloadId only.");
            } else {
                if (include.containsKey("scope") || include.containsKey("workloadId"))
                    throw new IllegalArgumentException("Prometheus composite includes use source and targets.");
                String source = requiredText(include, "source"); if (!configuredSources.containsKey(source)) throw new IllegalArgumentException("Composite profile source does not exist: " + source + ".");
                binding.put("targets", validateTargets(include.get("targets"), "includes.targets"));
                if (include.containsKey("parameters")) object(include.get("parameters"), "includes.parameters");
            }
            out.add(binding);
        }
        return out;
    }

    private Map<String, Object> normalizeLimits(Map<String, Object> input) {
        rejectUnknown(input, Set.of("connectTimeoutMs", "requestTimeoutMs", "maxRangeSeconds", "maxResponseBytes", "maxQueriesPerJob", "maxSamplesPerQuery", "maxSamplesPerJob", "maxSeriesPerJob", "maxTargets", "maxMetrics"), "Data Source limits");
        return fields("connectTimeoutMs", boundedInt(input.get("connectTimeoutMs"), 5000, 250, 30000),
                "requestTimeoutMs", boundedInt(input.get("requestTimeoutMs"), 10000, 250, 60000),
                "maxRangeSeconds", boundedInt(input.get("maxRangeSeconds"), (int) MAX_COLLECTION_WINDOW_SECONDS, 60, (int) MAX_COLLECTION_WINDOW_SECONDS),
                "maxResponseBytes", boundedInt(input.get("maxResponseBytes"), 4 * 1024 * 1024, 1024, 8 * 1024 * 1024),
                "maxQueriesPerJob", boundedInt(input.get("maxQueriesPerJob"), 256, 1, 2048),
                "maxSamplesPerQuery", boundedInt(input.get("maxSamplesPerQuery"), 100000, 1, 250000),
                "maxSamplesPerJob", boundedInt(input.get("maxSamplesPerJob"), 1500000, 1, 1500000),
                "maxSeriesPerJob", boundedInt(input.get("maxSeriesPerJob"), 64, 1, 512),
                "maxTargets", boundedInt(input.get("maxTargets"), 64, 1, 64),
                "maxMetrics", boundedInt(input.get("maxMetrics"), 64, 1, 64));
    }

    private void validateProfileGraph() {
        validateProfileGraph(profiles);
    }

    private void validateProfileGraph(Map<String, Map<String, Object>> configuredProfiles) {
        if (configuredProfiles.size() > MAX_PROFILES) throw new IllegalArgumentException("Metrics Profile catalog exceeds 256 profiles.");
        for (Map<String, Object> profile : configuredProfiles.values()) {
            if ("att-sut-metrics-profile/v2".equals(profile.get("schemaVersion"))) continue;
            if (!Set.of("base", "composite").contains(profile.get("kind")))
                throw new IllegalArgumentException("Metrics Profile kind must be base or composite.");
            if ("composite".equals(profile.get("kind"))) for (Map<String, Object> include : listOfMaps(profile.get("includes"))) {
                Map<String, Object> child = configuredProfiles.get(String.valueOf(include.get("profile")));
                if (child == null || !"base".equals(child.get("kind")))
                    throw new IllegalArgumentException("Composite profiles may include existing base profiles only.");
            }
        }
    }

    private boolean profileReadable(Map<String, Object> profile, String principal) {
        if ("att-sut-metrics-profile/v2".equals(profile.get("schemaVersion"))) {
            for (String id : listOfStrings(profile.get("metricSourceIds")))
                if (!metricSourceReadable(metricSources.get(id), principal)) return false;
            return true;
        }
        for (Map<String, Object> include : listOfMaps(profile.get("includes"))) {
            String source = nullableText(include.get("source")); if (source != null && !sourceAllowed(sources.get(source), principal)) return false;
        }
        return true;
    }

    private boolean profileReadable(Map<String, Object> profile, String principal,
                                    Map<String, Map<String, Object>> visibleMetricSources,
                                    Map<String, Map<String, Object>> visibleDataSources) {
        if ("att-sut-metrics-profile/v2".equals(profile.get("schemaVersion"))) {
            for (String id : listOfStrings(profile.get("metricSourceIds")))
                if (!metricSourceReadable(visibleMetricSources.get(id), principal, visibleDataSources)) return false;
            return true;
        }
        for (Map<String, Object> include : listOfMaps(profile.get("includes"))) {
            String source = nullableText(include.get("source"));
            if (source != null && !sourceAllowed(visibleDataSources.get(source), principal)) return false;
        }
        return true;
    }

    private Map<String, Object> source(String id) {
        refreshConfiguredCatalog(false);
        synchronized (catalogLock) { Map<String, Object> value = sources.get(id); if (value == null) throw new IllegalArgumentException("Data Source not found: " + id + "."); return value; }
    }

    private boolean sourceAllowed(Map<String, Object> source, String principal) { return sourceAllowed(source, principal, false); }

    private boolean sourceAllowed(Map<String, Object> source, String principal, boolean admin) {
        if (admin) return source != null;
        if (source == null || principal == null || principal.isBlank()) return false;
        List<String> readers = listOfStrings(source.get("readers"));
        List<String> roles = listOfStrings(source.get("readRoles"));
        return readers.contains("*") || readers.contains(principal) || roles.contains("USER");
    }

    private Map<String, Object> sourceView(Map<String, Object> source, boolean admin) {
        Map<String, Object> result = fields("id", source.get("id"), "name", source.get("name"),
                "revision", dataSourceRevision(source),
                "provider", source.getOrDefault("provider", "PROMETHEUS"), "authConfigured",
                !"NONE".equals(objectOrEmpty(source.get("auth")).get("mode")), "tlsVerify", objectOrEmpty(source.get("tls")).get("verify"),
                "allowedTenants", source.get("allowedTenants"), "defaultTenant", source.get("defaultTenant"), "limits", source.get("limits"));
        if (admin) { result.put("url", source.get("url")); result.put("apiPath", source.get("apiPath"));
            if ("GRAFANA".equals(source.get("provider"))) result.put("grafanaDatasourceUid", source.get("grafanaDatasourceUid"));
            result.put("readers", source.get("readers"));
            result.put("readRoles", source.get("readRoles")); result.put("tls", fields("verify", objectOrEmpty(source.get("tls")).get("verify"),
                    "caSecretConfigured", objectOrEmpty(source.get("tls")).get("caSecretRef") != null,
                    "caSecretRef", objectOrEmpty(source.get("tls")).get("caSecretRef")));
            result.put("auth", fields("mode", objectOrEmpty(source.get("auth")).get("mode"),
                    "secretConfigured", objectOrEmpty(source.get("auth")).get("secretRef") != null,
                    "secretRef", objectOrEmpty(source.get("auth")).get("secretRef"))); }
        return result;
    }

    private Map<String, Object> profileView(Map<String, Object> profile, boolean admin) {
        if ("att-sut-metrics-profile/v2".equals(profile.get("schemaVersion"))) return new LinkedHashMap<>(profile);
        Map<String, Object> result = new LinkedHashMap<>(profile);
        if (!admin) {
            List<Map<String, Object>> metricSummary = new ArrayList<>();
            for (Map<String, Object> metric : listOfMaps(profile.get("metrics")))
                metricSummary.add(fields("id", metric.get("id"), "title", metric.get("title"), "unit", metric.get("unit"),
                        "kind", metric.get("kind"), "category", metric.get("category")));
            result.remove("metrics"); result.put("metricCount", metricSummary.size()); result.put("metricCatalog", metricSummary);
            Map<String, Object> parameterSchema = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : objectOrEmpty(profile.get("params")).entrySet()) {
                Map<String, Object> definition = objectOrEmpty(entry.getValue());
                parameterSchema.put(entry.getKey(), fields("type", definition.get("type"), "required", definition.get("required"),
                        "allowedValues", definition.get("allowedValues")));
            }
            result.remove("params"); result.put("parameterSchema", parameterSchema);
            result.remove("parameters"); result.remove("targets"); result.put("overridableParams", profile.get("overridableParams"));
            if (profile.get("includes") instanceof List<?>) {
                List<Map<String, Object>> includes = new ArrayList<>();
                for (Map<String, Object> include : listOfMaps(profile.get("includes")))
                    includes.add(fields("profile", include.get("profile"), "alias", include.get("alias")));
                result.put("includes", includes);
            }
        }
        return result;
    }

    private Map<String, Object> metricSourceView(Map<String, Object> source, boolean admin) {
        if (admin) return new LinkedHashMap<>(source);
        List<Map<String, Object>> outputs = new ArrayList<>();
        for (Map<String, Object> output : listOfMaps(objectOrEmpty(source.get("mapping")).get("outputs")))
            outputs.add(fields("id", output.get("id"), "title", output.get("title"),
                    "unit", output.get("unit"), "kind", output.get("kind")));
        return fields("schemaVersion", source.get("schemaVersion"), "id", source.get("id"),
                "name", source.get("name"), "revision", source.get("revision"),
                "connection", fields("kind", objectOrEmpty(source.get("connection")).get("kind")),
                "mapping", fields("outputs", outputs), "limits", source.get("limits"));
    }

    private boolean profileReferencesSource(Map<String, Object> profile, String id) {
        if ("att-sut-metrics-profile/v2".equals(profile.get("schemaVersion")))
            for (String metricSourceId : listOfStrings(profile.get("metricSourceIds"))) {
                Map<String, Object> metricSource = metricSources.get(metricSourceId);
                Map<String, Object> connection = objectOrEmpty(metricSource == null ? null : metricSource.get("connection"));
                if ("DATA_SOURCE".equals(connection.get("kind")) && id.equals(connection.get("id"))) return true;
            }
        for (Map<String, Object> include : listOfMaps(profile.get("includes"))) if (id.equals(include.get("source"))) return true;
        return false;
    }

    private boolean metricSourceReadable(Map<String, Object> source, String principal) {
        if (source == null) return false;
        Map<String, Object> connection = objectOrEmpty(source.get("connection"));
        return !"DATA_SOURCE".equals(connection.get("kind"))
                || sourceAllowed(sources.get(String.valueOf(connection.get("id"))), principal);
    }

    private boolean metricSourceReadable(Map<String, Object> source, String principal,
                                         Map<String, Map<String, Object>> visibleDataSources) {
        if (source == null) return false;
        Map<String, Object> connection = objectOrEmpty(source.get("connection"));
        return !"DATA_SOURCE".equals(connection.get("kind"))
                || sourceAllowed(visibleDataSources.get(String.valueOf(connection.get("id"))), principal);
    }

    private boolean profileReferencesProfile(Map<String, Object> profile, String id) {
        for (Map<String, Object> include : listOfMaps(profile.get("includes"))) if (id.equals(include.get("profile"))) return true;
        return false;
    }

    private static void normalizeStoredEmptyAllowedValues(Map<String, Object> profile) {
        if ("att-sut-metrics-profile/v2".equals(profile.get("schemaVersion"))) return;
        Map<String, Object> definitions = objectOrEmpty(profile.get("params"));
        for (Map.Entry<String, Object> entry : definitions.entrySet()) {
            if (!(entry.getValue() instanceof Map<?, ?> rawDefinition)) continue;
            Map<String, Object> definition = new LinkedHashMap<>();
            for (Map.Entry<?, ?> field : rawDefinition.entrySet())
                if (field.getKey() instanceof String name) definition.put(name, field.getValue());
            if (definition.get("allowedValues") instanceof List<?> values && values.isEmpty())
                definition.remove("allowedValues");
            definitions.put(entry.getKey(), definition);
        }
        profile.put("params", definitions);
    }

    private void loadCatalog() throws Exception {
        synchronized (catalogLock) {
            if (!Files.exists(catalogPath, LinkOption.NOFOLLOW_LINKS)) return;
            if (Files.isSymbolicLink(catalogPath) || !Files.isRegularFile(catalogPath, LinkOption.NOFOLLOW_LINKS) || Files.size(catalogPath) > 8 * 1024 * 1024)
                throw new IllegalArgumentException("SUT Metrics catalog is not a bounded regular file.");
            JsonNode root = json.readTree(catalogPath.toFile());
            if (!"att-sut-metrics-catalog/v1".equals(root.path("schemaVersion").asText())) throw new IllegalArgumentException("Unsupported SUT Metrics catalog schema.");
            Map<String, Map<String, Object>> loadedSources = new LinkedHashMap<>(), loadedProfiles = new LinkedHashMap<>();
            Map<String, Map<String, Object>> loadedMetricSources = new LinkedHashMap<>(), loadedGroups = new LinkedHashMap<>();
            if (!root.path("sources").isArray() || root.path("sources").size() > MAX_SOURCES
                    || !root.path("profiles").isArray() || root.path("profiles").size() > MAX_PROFILES)
                throw new IllegalArgumentException("SUT Metrics catalog exceeds its source or profile limits.");
            if (root.has("metricSources") && (!root.path("metricSources").isArray() || root.path("metricSources").size() > MAX_SOURCES)
                    || root.has("groups") && (!root.path("groups").isArray() || root.path("groups").size() > MAX_PROFILES))
                throw new IllegalArgumentException("SUT Metrics catalog exceeds its Metric Source or Group limit.");
            for (JsonNode item : root.path("sources")) {
                Map<String, Object> raw = json.convertValue(item, Map.class);
                Object createdAt = raw.remove("createdAt");
                Map<String, Object> value = validateSource(raw, false);
                if (loadedSources.putIfAbsent(String.valueOf(value.get("id")), value) != null)
                    throw new IllegalArgumentException("SUT Metrics catalog contains a duplicate Data Source id.");
                if (createdAt instanceof String) value.put("createdAt", createdAt);
            }
            sources = loadedSources;
            for (JsonNode item : root.path("metricSources")) {
                Map<String, Object> raw = json.convertValue(item, Map.class);
                Map<String, Object> value = validateMetricSource(raw);
                if (loadedMetricSources.putIfAbsent(String.valueOf(value.get("id")), value) != null)
                    throw new IllegalArgumentException("SUT Metrics catalog contains a duplicate Metric Source id.");
            }
            metricSources = loadedMetricSources;
            for (JsonNode item : root.path("groups")) {
                Map<String, Object> value = validateGroup(json.convertValue(item, Map.class));
                if (loadedGroups.putIfAbsent(String.valueOf(value.get("id")), value) != null)
                    throw new IllegalArgumentException("SUT Metrics catalog contains a duplicate Metric Group id.");
            }
            metricGroups = loadedGroups;
            for (JsonNode item : root.path("profiles")) {
                Map<String, Object> value = json.convertValue(item, Map.class);
                normalizeStoredEmptyAllowedValues(value);
                if (loadedProfiles.putIfAbsent(String.valueOf(value.get("id")), value) != null)
                    throw new IllegalArgumentException("SUT Metrics catalog contains a duplicate Metrics Profile id.");
            }
            profiles = loadedProfiles;
            Map<String, Map<String, Object>> validatedProfiles = new LinkedHashMap<>();
            for (Map<String, Object> value : profiles.values()) {
                Map<String, Object> validated = validateProfile(value);
                validatedProfiles.put(String.valueOf(validated.get("id")), validated);
            }
            profiles = validatedProfiles; validateProfileGraph(); validateProfileReferences();
        }
    }

    private void saveCatalog() throws Exception {
        requireCatalogWritable();
        List<Map<String, Object>> sourceRows = new ArrayList<>(sources.values()), profileRows = new ArrayList<>(profiles.values());
        Map<String, Object> catalog = fields("schemaVersion", "att-sut-metrics-catalog/v1", "updatedAt", Instant.now().toString(),
                "sources", sourceRows, "metricSources", new ArrayList<>(metricSources.values()),
                "groups", new ArrayList<>(metricGroups.values()), "profiles", profileRows);
        atomicJson(catalogPath, catalog);
    }

    void writeManifest(Path directory, Map<String, Object> manifest) throws Exception {
        String jobId = directory.getParent().getFileName().toString();
        boolean published = withManifestWriteLock(jobId, () -> {
            writeManifestLocked(directory, manifest);
            return true;
        });
        if (published && Set.of("READY", "PARTIAL", "UNAVAILABLE", "FAILED").contains(manifest.get("state")))
            scheduleThresholdEvaluation(jobId);
    }

    private <T> T withManifestWriteLock(String jobId, LockedOperation<T> operation) throws Exception {
        ManifestWriteLock lock = manifestWriteLocks.compute(jobId, (key, existing) -> {
            ManifestWriteLock selected = existing == null ? new ManifestWriteLock() : existing;
            selected.users++;
            return selected;
        });
        lock.lock.lock();
        try {
            return operation.run();
        } finally {
            lock.lock.unlock();
            manifestWriteLocks.compute(jobId, (key, current) -> {
                if (current != lock) return current;
                return --lock.users == 0 ? null : lock;
            });
        }
    }

    private void writeManifestLocked(Path directory, Map<String, Object> manifest) throws Exception {
        String jobId = directory.getParent().getFileName().toString();
        SnapshotEnvelope envelope = snapshotEnvelope(jobId);
        if (envelope == null) throw new IllegalStateException("The SUT Metrics Job snapshot is missing for manifest publication.");
        Map<String, Object> next = new LinkedHashMap<>(manifest);
        next.put("schemaVersion", COLLECTION_SCHEMA);
        next.put("jobId", jobId);
        next.put("snapshotId", envelope.snapshot().get("snapshotId"));
        next.put("updatedAt", next.getOrDefault("updatedAt", Instant.now().toString()));
        validateManifest(next, jobId, envelope.snapshot());
        next.remove(MANIFEST_INTEGRITY_FIELD);
        byte[] nextBytes = json.writerWithDefaultPrettyPrinter().writeValueAsBytes(next);
        Path manifestPath = directory.resolve("manifest.json"), integrityPath = directory.resolve("manifest-integrity.json");
        List<Map<String, Object>> entries = new ArrayList<>();
        if (Files.exists(manifestPath, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(manifestPath) || !Files.isRegularFile(manifestPath, LinkOption.NOFOLLOW_LINKS)
                    || Files.size(manifestPath) > MAX_MANIFEST_BYTES)
                throw new IllegalStateException("The current SUT Metrics manifest is not a bounded regular file.");
            byte[] currentBytes = Files.readAllBytes(manifestPath);
            Map<String, Object> current = json.readValue(currentBytes, Map.class);
            validateManifest(current, jobId, envelope.snapshot());
            entries = verifyManifestIntegrity(directory, currentBytes, current, envelope, true);
        } else if (Files.exists(integrityPath, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("The SUT Metrics manifest is missing from its integrity record.");
        }
        if (entries.isEmpty()) {
            String initialDigest = envelope.initialManifestSha256();
            if (initialDigest != null && !initialDigest.equals(sha256(nextBytes)))
                throw new IllegalStateException("The initial SUT Metrics manifest does not match its immutable snapshot anchor.");
        }
        if (entries.size() >= MAX_MANIFEST_TRANSITIONS)
            throw new IllegalStateException("The SUT Metrics manifest transition limit was exceeded.");
        Map<String, Object> entry = manifestIntegrityEntry(entries.size() + 1, entries.isEmpty()
                ? manifestIntegrityRoot(jobId, envelope.snapshotSha256())
                : String.valueOf(entries.get(entries.size() - 1).get("entrySha256")),
                sha256(nextBytes), next, jobId, String.valueOf(envelope.snapshot().get("snapshotId")));
        entries.add(entry);
        Map<String, Object> integrity = fields("schemaVersion", MANIFEST_INTEGRITY_SCHEMA, "jobId", jobId,
                "snapshotId", envelope.snapshot().get("snapshotId"), "snapshotSha256", envelope.snapshotSha256(), "entries", entries);
        Map<String, Object> publication = new LinkedHashMap<>(next);
        publication.put(MANIFEST_INTEGRITY_FIELD, integrity);
        byte[] publicationBytes = json.writerWithDefaultPrettyPrinter().writeValueAsBytes(publication);
        if (publicationBytes.length > MAX_MANIFEST_BYTES)
            throw new IllegalStateException("The SUT Metrics companion manifest exceeds its publication limit.");
        atomicBytes(manifestPath, publicationBytes);
        afterManifestPublication.accept(manifestPath);
        Files.deleteIfExists(integrityPath);
    }

    private void validateManifest(Map<String, Object> manifest, String jobId, Map<String, Object> snapshot) {
        if (!COLLECTION_SCHEMA.equals(manifest.get("schemaVersion")) || !jobId.equals(manifest.get("jobId"))
                || !String.valueOf(snapshot.get("snapshotId")).equals(manifest.get("snapshotId")))
            throw new IllegalStateException("The SUT Metrics manifest identity does not match its Job snapshot.");
        Set<String> states = Set.of("PENDING", "COLLECTING", "READY", "PARTIAL", "UNAVAILABLE", "FAILED");
        String state = String.valueOf(manifest.get("state"));
        if (!states.contains(state) || !(manifest.get("complete") instanceof Boolean complete)
                || complete != "READY".equals(state))
            throw new IllegalStateException("The SUT Metrics manifest state is invalid.");
        Object queryValue = manifest.get("queries"), fileValue = manifest.get("files"), diagnosticValue = manifest.get("diagnostics");
        if (!(queryValue instanceof List<?> queries) || queries.size() > MAX_EXPANDED_QUERIES
                || !(fileValue instanceof List<?> files) || files.size() > MAX_EXPANDED_QUERIES
                || !(diagnosticValue instanceof List<?> diagnostics) || diagnostics.size() > MAX_EXPANDED_QUERIES * 2)
            throw new IllegalStateException("The SUT Metrics manifest exceeds its structure limits.");
        List<Map<String, Object>> expectedQueries = queryMetadata(snapshot);
        List<Map<String, Object>> actualQueries = new ArrayList<>();
        Set<String> queryIds = new HashSet<>();
        for (Object value : queries) {
            Map<String, Object> query = object(value, "manifest query");
            String id = nullableText(query.get("id"));
            if (id == null || !queryIds.add(id)) throw new IllegalStateException("The SUT Metrics manifest has duplicate query identities.");
            actualQueries.add(query);
        }
        if (!expectedQueries.equals(actualQueries)) throw new IllegalStateException("The SUT Metrics manifest query list does not match its immutable snapshot.");
        Set<String> filePaths = new HashSet<>(), fileQueryIds = new HashSet<>();
        Set<String> expectedQueryIds = new HashSet<>();
        for (Map<String, Object> query : expectedQueries) expectedQueryIds.add(String.valueOf(query.get("id")));
        for (Object value : files) {
            Map<String, Object> file = object(value, "manifest file");
            String path = nullableText(file.get("path")), queryId = nullableText(file.get("queryId"));
            Object length = file.get("lengthBytes");
            if (path == null || !path.matches("series-[0-9]{4}\\.json") || !filePaths.add(path)
                    || queryId == null || !expectedQueryIds.contains(queryId) || !fileQueryIds.add(queryId)
                    || !(length instanceof Number number) || number.longValue() < 1 || number.longValue() > MAX_SERIES_FILE_BYTES
                    || !(file.get("sha256") instanceof String digest) || !digest.matches("[a-f0-9]{64}")
                    || !(file.get("sampleCount") instanceof Number sampleCount) || sampleCount.longValue() < 0
                    || !(file.get("seriesCount") instanceof Number seriesCount) || seriesCount.longValue() < 0
                    || !(file.get("queryStatus") instanceof String queryStatus)
                    || !Set.of("READY", "PARTIAL", "NO_DATA", "STALE", "UNAVAILABLE", "NOT_EVALUATED").contains(queryStatus))
                throw new IllegalStateException("The SUT Metrics manifest contains an invalid sidecar entry.");
        }
        Object phases = manifest.get("phaseWindows");
        if (phases != null && (!(phases instanceof List<?> phaseList) || phaseList.size() > 8))
            throw new IllegalStateException("The SUT Metrics manifest phase windows exceed their limit.");
    }

    private List<Map<String, Object>> verifyManifestIntegrity(Path directory, byte[] manifestBytes,
                                                               Map<String, Object> manifest, SnapshotEnvelope envelope,
                                                               boolean allowBootstrap) throws Exception {
        String jobId = String.valueOf(manifest.get("jobId"));
        String snapshotId = String.valueOf(envelope.snapshot().get("snapshotId"));
        if (manifest.containsKey(MANIFEST_INTEGRITY_FIELD)) {
            Object rawIntegrity = manifest.remove(MANIFEST_INTEGRITY_FIELD);
            Map<String, Object> integrity = object(rawIntegrity, "manifest integrity record");
            if (!MANIFEST_INTEGRITY_SCHEMA.equals(integrity.get("schemaVersion"))
                    || !jobId.equals(integrity.get("jobId")) || !snapshotId.equals(integrity.get("snapshotId"))
                    || !envelope.snapshotSha256().equals(integrity.get("snapshotSha256")))
                throw new IllegalStateException("The SUT Metrics manifest integrity record identity is invalid.");
            Object rawEntries = integrity.get("entries");
            if (!(rawEntries instanceof List<?> list))
                throw new IllegalStateException("The SUT Metrics manifest integrity history is missing.");
            byte[] manifestPayload = json.writerWithDefaultPrettyPrinter().writeValueAsBytes(manifest);
            return verifyManifestIntegrityEntries(list, sha256(manifestPayload), manifest, jobId, snapshotId, envelope.snapshotSha256());
        }

        Path historyPath = directory.resolve("manifest-integrity.json");
        if (Files.exists(historyPath, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(historyPath) || !Files.isRegularFile(historyPath, LinkOption.NOFOLLOW_LINKS)
                    || Files.size(historyPath) > 128 * 1024)
                throw new IllegalStateException("The legacy SUT Metrics manifest integrity record is not a bounded regular file.");
            Map<String, Object> history = json.readValue(historyPath.toFile(), Map.class);
            if (!MANIFEST_INTEGRITY_SCHEMA.equals(history.get("schemaVersion"))
                    || !jobId.equals(history.get("jobId")) || !snapshotId.equals(history.get("snapshotId"))
                    || !envelope.snapshotSha256().equals(history.get("snapshotSha256"))
                    || !(history.get("entries") instanceof List<?> entries))
                throw new IllegalStateException("The legacy SUT Metrics manifest integrity record identity or size is invalid.");
            return verifyManifestIntegrityEntries(entries, sha256(manifestBytes), manifest, jobId, snapshotId, envelope.snapshotSha256());
        }

        String manifestDigest = sha256(manifestBytes);
        if (envelope.initialManifestSha256() != null && !envelope.initialManifestSha256().equals(manifestDigest))
            throw new IllegalStateException("The SUT Metrics manifest does not match its immutable integrity anchor.");
        if (!allowBootstrap) throw new IllegalStateException("The SUT Metrics manifest integrity record is missing.");
        return List.of(manifestIntegrityEntry(1, manifestIntegrityRoot(jobId, envelope.snapshotSha256()),
                manifestDigest, manifest, jobId, snapshotId));
    }

    private List<Map<String, Object>> verifyManifestIntegrityEntries(List<?> rawEntries, String manifestDigest,
                                                                      Map<String, Object> manifest, String jobId,
                                                                      String snapshotId, String snapshotSha256) throws Exception {
        if (rawEntries.isEmpty() || rawEntries.size() > MAX_MANIFEST_TRANSITIONS)
            throw new IllegalStateException("The SUT Metrics manifest integrity history exceeds its size limit.");
        List<Map<String, Object>> entries = new ArrayList<>();
        String previous = manifestIntegrityRoot(jobId, snapshotSha256);
        for (int index = 0; index < rawEntries.size(); index++) {
            Map<String, Object> entry = object(rawEntries.get(index), "manifest integrity entry");
            Object sequence = entry.get("sequence");
            if (!(sequence instanceof Number number) || number.intValue() != index + 1
                    || !previous.equals(entry.get("previousSha256")) || !jobId.equals(entry.get("jobId"))
                    || !snapshotId.equals(entry.get("snapshotId")) || !Set.of("PENDING", "COLLECTING", "READY", "PARTIAL", "UNAVAILABLE", "FAILED").contains(entry.get("state"))
                    || !(entry.get("manifestSha256") instanceof String digest) || !digest.matches("[a-f0-9]{64}"))
                throw new IllegalStateException("The SUT Metrics manifest integrity chain is invalid.");
            Map<String, Object> core = fields("sequence", index + 1, "previousSha256", previous,
                    "manifestSha256", digest, "state", entry.get("state"), "jobId", jobId, "snapshotId", snapshotId);
            String entrySha = sha256(json.writeValueAsBytes(core));
            if (!entrySha.equals(entry.get("entrySha256"))) throw new IllegalStateException("The SUT Metrics manifest integrity chain failed verification.");
            previous = entrySha;
            entries.add(entry);
        }
        Map<String, Object> last = entries.get(entries.size() - 1);
        if (!manifestDigest.equals(last.get("manifestSha256")) || !manifest.get("state").equals(last.get("state")))
            throw new IllegalStateException("The SUT Metrics manifest does not match its durable integrity record.");
        return entries;
    }

    private Map<String, Object> manifestIntegrityEntry(int sequence, String previous, String manifestDigest,
                                                        Map<String, Object> manifest, String jobId, String snapshotId) throws Exception {
        Map<String, Object> core = fields("sequence", sequence, "previousSha256", previous, "manifestSha256", manifestDigest,
                "state", manifest.get("state"), "jobId", jobId, "snapshotId", snapshotId);
        Map<String, Object> entry = new LinkedHashMap<>(core);
        entry.put("entrySha256", sha256(json.writeValueAsBytes(core)));
        return entry;
    }

    private static String manifestIntegrityRoot(String jobId, String snapshotSha256) {
        return sha256((MANIFEST_INTEGRITY_SCHEMA + "\u0000" + jobId + "\u0000" + snapshotSha256).getBytes(StandardCharsets.UTF_8));
    }

    private void updateState(String jobId, String state, String message, List<Map<String, Object>> diagnostics) throws Exception {
        Path directory = jobMetricsDirectory(jobId); Files.createDirectories(directory);
        Map<String, Object> current;
        Path manifest = directory.resolve("manifest.json");
        if (Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS)) current = json.convertValue(json.readTree(manifest.toFile()), Map.class);
        else current = fields("schemaVersion", COLLECTION_SCHEMA, "jobId", jobId, "files", List.of(), "queries", List.of());
        current.put("state", state); current.put("complete", "READY".equals(state)); current.put("updatedAt", Instant.now().toString());
        if (message != null) current.put("diagnostics", diagnostics.isEmpty() ? List.of(fields("code", state, "message", message)) : diagnostics);
        writeManifest(directory, current);
    }

    private Map<String, Object> readSeriesFile(String jobId, Map<String, Object> entry) throws Exception {
        return readSeriesFile(jobId, entry, Long.MAX_VALUE);
    }

    private Map<String, Object> readSeriesFile(String jobId, Map<String, Object> entry, long deadline) throws Exception {
        SutThresholdEvaluator.checkDeadline(deadline);
        String relative = String.valueOf(entry.get("path"));
        if (!relative.matches("series-[0-9]{4}\\.json")) throw new IllegalArgumentException("Unsafe SUT Metrics sidecar path.");
        Path root = jobMetricsDirectory(jobId).toRealPath(), file = root.resolve(relative).normalize();
        if (!file.startsWith(root) || Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                || Files.size(file) != ((Number) entry.get("lengthBytes")).longValue())
            throw new IllegalStateException("SUT Metrics companion sidecar failed integrity verification.");
        if (Files.size(file) > MAX_SERIES_FILE_BYTES) throw new IllegalStateException("SUT Metrics companion sidecar exceeds its read limit.");
        if (!sha256(file, deadline).equals(entry.get("sha256")))
            throw new IllegalStateException("SUT Metrics companion sidecar failed integrity verification.");
        Map<String, Object> sidecar;
        try (InputStream input = new DeadlineInputStream(Files.newInputStream(file), deadline)) {
            sidecar = json.readValue(input, Map.class);
        }
        if (OBSERVATION_SCHEMA.equals(sidecar.get("schemaVersion"))
                && !sidecar.containsKey("normalizedObservationsV2")) {
            try {
                sidecar = withNormalizedObservationsV2(sidecar, snapshotForJob(jobId), jobId);
                sidecar.put("normalizationStatus", "MIGRATED");
            } catch (RuntimeException unsupported) {
                sidecar.put("normalizationStatus", "UNSUPPORTED");
                sidecar.put("normalizationDiagnostic", fields("code", "V1_OBSERVATION_MIGRATION_UNSUPPORTED",
                        "message", "This historical v1 observation remains readable but cannot be normalized to v2."));
            }
        }
        return sidecar;
    }

    private Path jobMetricsDirectory(String jobId) {
        if (jobId == null || !jobId.matches("J[A-F0-9]{16}")) throw new IllegalArgumentException("Invalid Job id.");
        Path job = jobsRoot.resolve(jobId).normalize(); if (!job.startsWith(jobsRoot)) throw new IllegalArgumentException("Invalid Job path.");
        return job.resolve("sut-metrics");
    }

    private static List<Map<String, Object>> queryMetadata(Map<String, Object> snapshot) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> query : listOfMaps(snapshot.get("queries"))) {
            Map<String, Object> row = fields("id", query.get("id"), "profile", query.get("profile"),
                    "profilePath", query.get("profilePath"), "sourceId", query.get("sourceId"), "sourceName", query.get("sourceName"),
                    "targetId", query.get("targetId"), "targetType", query.get("targetType"), "metricId", query.get("metricId"),
                    "title", query.get("title"), "category", query.get("category"), "unit", query.get("unit"), "kind", query.get("kind"),
                    "sourceRevision", query.get("sourceRevision"), "profileRevision", query.get("profileRevision"),
                    "targetRevision", query.get("targetRevision"));
            if ("business-call".equals(query.get("observationType"))) {
                row.put("observationType", query.get("observationType"));
                row.put("observationKind", query.get("observationKind"));
                row.put("sampling", query.get("sampling"));
                row.put("scope", query.get("scope"));
                row.put("workloadId", query.get("workloadId"));
                row.put("mixId", query.get("mixId"));
                row.put("callGroupId", query.getOrDefault("callGroupId", query.get("id")));
                row.put("callColumn", query.get("column"));
                row.put("mapping", query.get("mapping"));
                row.put("sourceType", query.get("sourceType"));
            }
            if (query.get("bindingId") != null) row.put("bindingId", query.get("bindingId"));
            rows.add(row);
        }
        return rows;
    }

    private static String interpolate(String raw, Map<String, Object> definitions, Map<String, Object> parameters) {
        Matcher matcher = PLACEHOLDER.matcher(raw); StringBuffer out = new StringBuffer();
        while (matcher.find()) {
            String name = matcher.group(1); Map<String, Object> definition = objectOrEmpty(definitions.get(name)); Object value = parameters.get(name);
            if (value == null) throw new IllegalArgumentException("Unresolved profile query placeholder " + name + ".");
            String replacement = String.valueOf(value); String type = String.valueOf(definition.get("type"));
            int start = matcher.start(), end = matcher.end();
            int beforeQuote = raw.lastIndexOf('"', start), afterQuote = raw.indexOf('"', end);
            if (beforeQuote >= 0 && afterQuote >= 0) {
                String prefix = raw.substring(0, beforeQuote);
                Matcher selector = Pattern.compile("([A-Za-z_][A-Za-z0-9_]*\\s*(?:=|=~)\\s*)$").matcher(prefix);
                if (!selector.find() || raw.substring(beforeQuote + 1, start).contains("{{") || raw.substring(end, afterQuote).contains("{{"))
                    throw new IllegalArgumentException("Profile parameters may only be substituted as complete Prometheus label-selector values.");
                String operator = selector.group(1).contains("=~") ? "=~" : "=";
                replacement = escapePromLabel(replacement, "=~".equals(operator) || "promLabelRegex".equals(type));
            } else if ("duration".equals(type)) {
                String prefix = raw.substring(0, start), suffix = raw.substring(end);
                if (!prefix.matches("(?s).*\\[\\s*") || !suffix.matches("(?s)\\s*].*")) throw new IllegalArgumentException("Duration parameters may only be used as a complete Prometheus range selector value.");
                replacement = String.valueOf(durationSeconds(replacement, name)) + "s";
            } else if ("number".equals(type) && SAFE_NUMBER.matcher(replacement).matches()) {
                // Numeric parameters are validated as finite scalar literals before interpolation.
            } else throw new IllegalArgumentException("Profile parameters may not inject PromQL fragments.");
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);
        if (out.indexOf("{{") >= 0 || out.indexOf("}}") >= 0) throw new IllegalArgumentException("PromQL contains an unresolved profile placeholder.");
        return out.toString();
    }

    private static String escapePromLabel(String value, boolean regex) {
        StringBuilder out = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\' || c == '"' || (regex && ".^$|?*+()[]{}".indexOf(c) >= 0)) out.append('\\');
            out.append(c);
        }
        return out.toString();
    }

    private static Object validateParameter(String name, Map<String, Object> definition, Object value) {
        String type = String.valueOf(definition.get("type")); Object checked = validateTyped(type, value);
        List<?> allowed = definition.get("allowedValues") instanceof List<?> list ? list : List.of();
        if (!allowed.isEmpty() && !allowed.contains(checked)) throw new IllegalArgumentException("Parameter " + name + " is outside its allowedValues.");
        return checked;
    }

    private static Object validateTyped(String type, Object value) {
        if ("number".equals(type)) {
            if (!(value instanceof Number number) || !Double.isFinite(number.doubleValue())) throw new IllegalArgumentException("number parameters require a finite JSON number.");
            return number;
        }
        if (!(value instanceof String text) || text.length() > 255 || hasControl(text)) throw new IllegalArgumentException(type + " parameters require a bounded string.");
        if ("duration".equals(type)) { durationSeconds(text, "duration parameter"); return text; }
        if (text.isBlank()) throw new IllegalArgumentException(type + " parameters cannot be blank.");
        return text;
    }

    private static Map<String, Object> targetParameters(Map<String, Object> target) {
        Map<String, Object> result = new LinkedHashMap<>(objectOrEmpty(target.get("parameters")));
        for (Map.Entry<String, Object> entry : target.entrySet()) if (!Set.of("id", "alias", "type", "tenant", "parameters").contains(entry.getKey())) result.put(entry.getKey(), entry.getValue());
        return result;
    }

    private static String targetId(Map<String, Object> target) {
        String id = nullableText(target.get("id")); if (id == null) id = nullableText(target.get("alias"));
        if (id == null) id = nullableText(targetParameters(target).get("instance"));
        if (id == null) {
            try { id = "target-" + sha256(ServerRuntime.JSON.writeValueAsBytes(target)).substring(0, 12); }
            catch (Exception impossible) { throw new IllegalStateException("Could not identify target binding.", impossible); }
        }
        return id.length() > 120 ? id.substring(0, 120) : id;
    }

    private static String definitionName(Map<String, Object> definitions, Object value) {
        for (Map.Entry<String, Object> entry : definitions.entrySet()) if (entry.getValue() == value) return entry.getKey();
        return "";
    }

    private static long durationSeconds(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required.");
        Matcher matcher = DURATION.matcher(value);
        if (!matcher.matches()) throw new IllegalArgumentException(field + " must be a duration such as 30s or 5m.");
        long number; try { number = Long.parseLong(matcher.group(1)); } catch (NumberFormatException invalid) { throw new IllegalArgumentException(field + " is outside its supported range."); }
        long multiplier = switch (matcher.group(2)) { case "ms" -> 0; case "s" -> 1; case "m" -> 60; case "h" -> 3600; case "d" -> 86400; case "w" -> 604800; case "y" -> 31536000; default -> 0; };
        if (multiplier == 0) { if ("ms".equals(matcher.group(2)) && number >= 1000) return number / 1000; throw new IllegalArgumentException(field + " must be at least one second."); }
        if (number > Long.MAX_VALUE / multiplier) throw new IllegalArgumentException(field + " is outside its supported range.");
        return number * multiplier;
    }

    private static void validateCollectionOptions(Map<String, Object> options) {
        rejectUnknown(options, Set.of("mode", "step", "before", "after"), "observability.collection");
        if (options.containsKey("mode") && !"post-run".equals(options.get("mode"))) throw new IllegalArgumentException("Only post-run collection is supported in Phase 1.");
        long before = durationSeconds(String.valueOf(options.getOrDefault("before", "5m")), "before");
        long after = durationSeconds(String.valueOf(options.getOrDefault("after", "2m")), "after");
        if (before > 3600 || after > 3600) throw new IllegalArgumentException("Pre/post collection buffers are limited to one hour each.");
        String step = String.valueOf(options.getOrDefault("step", "30s")); long seconds = durationSeconds(step, "step");
        if (seconds < 15 || seconds > 300) throw new IllegalArgumentException("Collection step must be between 15s and 5m.");
    }

    private static void validateLiveOptions(Map<String, Object> options) {
        rejectUnknown(options, Set.of("enabled", "refreshInterval", "defaultRange"), "observability.livePreview");
        String refresh = String.valueOf(options.getOrDefault("refreshInterval", "30s"));
        if (durationSeconds(refresh, "livePreview.refreshInterval") != 30) throw new IllegalArgumentException("Live preview refreshInterval is fixed at 30s in Phase 1.");
        String range = String.valueOf(options.getOrDefault("defaultRange", "15m"));
        if (durationSeconds(range, "livePreview.defaultRange") != 15 * 60) throw new IllegalArgumentException("Live preview defaultRange is fixed at 15m in Phase 1.");
        if (options.containsKey("enabled") && !(options.get("enabled") instanceof Boolean)) throw new IllegalArgumentException("livePreview.enabled must be a boolean.");
    }

    private static Map<String, Object> object(Object value, String name) {
        if (!(value instanceof Map<?, ?> map)) throw new IllegalArgumentException(name + " must be an object.");
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) { if (!(entry.getKey() instanceof String)) throw new IllegalArgumentException(name + " has an invalid key."); result.put((String) entry.getKey(), entry.getValue()); }
        return result;
    }

    private static Map<String, Object> objectOrEmpty(Object value) { return value instanceof Map<?, ?> ? object(value, "object") : new LinkedHashMap<>(); }
    private static List<Map<String, Object>> listOfMaps(Object value) {
        List<Map<String, Object>> result = new ArrayList<>(); if (!(value instanceof List<?> list)) return result;
        for (Object item : list) if (item instanceof Map<?, ?>) result.add(object(item, "object item")); return result;
    }
    private static List<String> listOfStrings(Object value) { return value instanceof List<?> list ? list.stream().filter(String.class::isInstance).map(String.class::cast).toList() : List.of(); }
    private static Set<String> stringSet(Object value, String field) {
        if (value == null) return Set.of(); if (!(value instanceof List<?> list)) throw new IllegalArgumentException(field + " must be an array of strings.");
        Set<String> result = new LinkedHashSet<>(); for (Object item : list) { if (!(item instanceof String text) || text.isBlank() || text.length() > 120 || !result.add(text)) throw new IllegalArgumentException(field + " contains an invalid or duplicate value."); }
        return result;
    }
    private static List<String> checkedStrings(Object value, int maxCount, int maxLength, String field) {
        if (value == null) return List.of(); if (!(value instanceof List<?> list) || list.size() > maxCount) throw new IllegalArgumentException(field + " exceeds its entry limit.");
        List<String> out = new ArrayList<>(); Set<String> seen = new HashSet<>();
        for (Object item : list) { if (!(item instanceof String text) || text.isBlank() || text.length() > maxLength || hasControl(text) || !seen.add(text)) throw new IllegalArgumentException(field + " contains an invalid or duplicate value."); out.add(text); }
        return out;
    }
    private static List<String> checkedRoles(Object value) {
        List<String> roles = checkedStrings(value, 8, 32, "readRoles");
        for (String role : roles) if (!Set.of("USER", "ADMIN").contains(role)) throw new IllegalArgumentException("readRoles may contain USER and ADMIN only.");
        return roles;
    }
    private static List<String> checkedParamNames(Object value, String field) {
        if (value == null) return List.of(); if (!(value instanceof List<?> list) || list.size() > 32) throw new IllegalArgumentException(field + " must be a bounded array.");
        List<String> result = new ArrayList<>(); Set<String> seen = new HashSet<>();
        for (Object item : list) { if (!(item instanceof String text) || !PARAM.matcher(text).matches() || !seen.add(text)) throw new IllegalArgumentException(field + " contains an invalid or duplicate parameter name."); result.add(text); }
        return result;
    }
    private static void rejectUnknown(Map<String, ?> value, Set<String> allowed, String name) { for (String key : value.keySet()) if (!allowed.contains(key)) throw new IllegalArgumentException("Unknown " + name + " field: " + key + "."); }
    private static String requiredText(Map<String, ?> value, String name) { Object item = value.get(name); if (!(item instanceof String text) || text.isBlank() || text.length() > 4096 || hasControl(text)) throw new IllegalArgumentException(name + " must be a bounded non-empty string."); return text; }
    private static String nullableText(Object value) { return value instanceof String text && !text.isBlank() ? text : null; }
    private static String boundedText(Object value, int maximum) { if (value == null) return ""; if (!(value instanceof String text) || text.length() > maximum || hasControl(text)) throw new IllegalArgumentException("Text field exceeds its limit."); return text; }
    private static boolean bool(Object value) { return Boolean.TRUE.equals(value); }
    private static boolean hasControl(String value) { return value != null && value.codePoints().anyMatch(Character::isISOControl); }
    private static int boundedInt(Object raw, int defaultValue, int minimum, int maximum) { if (raw == null) return defaultValue; if (!(raw instanceof Number number)) throw new IllegalArgumentException("Limit values must be integers."); int value = number.intValue(); if (number.doubleValue() != value || value < minimum || value > maximum) throw new IllegalArgumentException("Limit value is outside its supported range."); return value; }
    private static int sourceInt(Map<String, Object> source, String name) { return ((Number) objectOrEmpty(source.get("limits")).get(name)).intValue(); }
    private static boolean isLoopbackHost(String host) { return host != null && Set.of("localhost", "127.0.0.1", "::1", "[::1]").contains(host.toLowerCase(Locale.ROOT)); }
    private void enforceAllowedPrometheusUri(URI uri) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if ("http".equals(scheme) && isLoopbackHost(uri.getHost())) return;
        if ("https".equals(scheme) && allowedPrometheusHosts.contains(normalizeHost(uri.getHost()))) return;
        throw new IllegalArgumentException("Prometheus host is not in the Server ATT_SUT_METRICS_ALLOWED_HOSTS exact-host allowlist.");
    }
    private static Set<String> configuredAllowedPrometheusHosts() {
        String raw = System.getenv("ATT_SUT_METRICS_ALLOWED_HOSTS");
        if (raw == null || raw.isBlank()) return Set.of();
        Set<String> hosts = new LinkedHashSet<>();
        for (String part : raw.split(",")) {
            String host = part.trim();
            if (host.isEmpty() || host.contains("*") || host.contains("/") || host.contains("@") || host.contains("?"))
                throw new IllegalArgumentException("ATT_SUT_METRICS_ALLOWED_HOSTS must contain exact host names or IP addresses separated by commas.");
            hosts.add(normalizeHost(host));
        }
        return Set.copyOf(hosts);
    }
    private static Set<String> normalizeAllowedHosts(Set<String> hosts) {
        if (hosts == null || hosts.isEmpty()) return Set.of();
        Set<String> normalized = new LinkedHashSet<>();
        for (String host : hosts) {
            if (host == null || host.isBlank() || host.contains("*") || host.contains("/") || host.contains("@") || host.contains("?"))
                throw new IllegalArgumentException("Prometheus host allowlist entries must be exact host names or IP addresses.");
            normalized.add(normalizeHost(host));
        }
        return Set.copyOf(normalized);
    }
    private static String normalizeHost(String host) {
        if (host == null) return "";
        String value = host.trim().toLowerCase(Locale.ROOT);
        if (value.startsWith("[") && value.endsWith("]")) value = value.substring(1, value.length() - 1);
        while (value.endsWith(".")) value = value.substring(0, value.length() - 1);
        return value;
    }
    private static void validateSecretRef(String ref) { if (!SECRET_REF.matcher(ref).matches()) throw new IllegalArgumentException("Secret references must be uppercase environment variable names."); }
    private String secret(String ref) { validateSecretRef(ref); String value = secretResolver.apply(ref); if (value == null || value.isBlank()) throw new IllegalArgumentException("A configured Server secret reference is unavailable."); return value; }
    private static String enc(String value) { return URLEncoder.encode(value, StandardCharsets.UTF_8); }
    private static byte[] readBounded(InputStream input, int maximum) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream(Math.min(maximum, 8192)); byte[] buffer = new byte[8192]; int count, total = 0;
        while ((count = input.read(buffer)) >= 0) { if (count == 0) continue; if (total > maximum - count) throw new IllegalArgumentException("Prometheus response exceeds its configured byte limit."); output.write(buffer, 0, count); total += count; }
        return output.toByteArray();
    }
    private static String safeFailureCode(Exception failure) {
        if (failure instanceof PrometheusOutputRoutingException routing) return routing.code();
        String message = failure.getMessage() == null ? "" : failure.getMessage().toLowerCase(Locale.ROOT);
        if (message.contains("timeout") || failure instanceof java.net.http.HttpTimeoutException) return "PROMETHEUS_TIMEOUT";
        if (message.contains("response exceeds its configured byte limit")) return "PROMETHEUS_RESPONSE_TOO_LARGE";
        if (message.contains("too many") || message.contains("budget") || message.contains("limit")) return "QUERY_BUDGET_EXCEEDED";
        if (message.contains("http ")) return "PROMETHEUS_HTTP_ERROR";
        return "PROMETHEUS_UNAVAILABLE";
    }
    private static String safeFailureMessage(Exception failure) {
        if (failure instanceof java.net.http.HttpTimeoutException)
            return "Prometheus query timed out.";
        String message = failure.getMessage(); if (message == null || message.isBlank()) return "Prometheus query failed.";
        // Never reflect an endpoint or authentication header into public diagnostics.
        if (message.contains("http://") || message.contains("https://") || message.toLowerCase(Locale.ROOT).contains("authorization")) return "Prometheus query failed; endpoint details are withheld.";
        return message.length() > 240 ? message.substring(0, 240) : message;
    }
    private static String safeBusinessCallFailureCode(Exception failure) {
        if (failure instanceof BusinessMetricOutputException output) return output.code();
        if (failure instanceof BusinessCallNotExecutedException) return "BUSINESS_CALL_NOT_EXECUTED";
        if (failure instanceof BusinessCallBudgetTimeoutException) return "BUSINESS_CALL_BUDGET_TIMEOUT";
        if (failure instanceof BusinessCallNativeTimeoutException) return "BUSINESS_CALL_TIMEOUT";
        if (failure instanceof TimeoutException) return "BUSINESS_CALL_TIMEOUT";
        if (failure instanceof ServerRuntime.StaleCursorException) return "BUSINESS_CALL_PACKAGE_CHANGED";
        String message = failure.getMessage() == null ? "" : failure.getMessage().toLowerCase(Locale.ROOT);
        if (message.contains("runtime config changed")) return "BUSINESS_CALL_CONFIG_CHANGED";
        if (message.contains("package revision") || message.contains("pinned package")) return "BUSINESS_CALL_PACKAGE_CHANGED";
        if (message.contains("workloadid") || message.contains("steady interval")) return "BUSINESS_CALL_WINDOW_UNAVAILABLE";
        if (failure instanceof RejectedExecutionException) return "BUSINESS_CALL_CAPACITY_EXCEEDED";
        return "BUSINESS_CALL_FAILED";
    }
    private static void cancelBusinessCallSession(BusinessCallSession session) {
        if (session == null) return;
        try { session.cancel(); } catch (Exception ignored) { }
    }
    private static String safeBusinessCallFailureMessage(Exception failure) {
        return switch (safeBusinessCallFailureCode(failure)) {
            case "BUSINESS_MAPPING_INVALID" -> "The configured result rows path is invalid or exceeded the row limit.";
            case "BUSINESS_MAPPING_AMBIGUOUS" -> "The result labels do not identify one immutable LOAD Workload/mix subject.";
            case "BUSINESS_MAPPING_DUPLICATE" -> "More than one result row maps to this metric and Workload/mix subject.";
            case "BUSINESS_MAPPING_SUBJECT_MISSING" -> "No result row maps to this expected metric and Workload/mix subject.";
            case "BUSINESS_METRIC_VALUE_INVALID" -> "The mapped output column is null, nonnumeric, or nonfinite.";
            case "BUSINESS_CALL_NOT_EXECUTED" -> "This call was skipped after an earlier business metric call timed out.";
            case "BUSINESS_CALL_TIMEOUT" -> "Business metric call exceeded its execution limit; call details are withheld.";
            case "BUSINESS_CALL_BUDGET_TIMEOUT" -> "The collector's per-call or per-Job time budget expired; call details are withheld.";
            case "BUSINESS_CALL_CONFIG_CHANGED" -> "The pinned Runtime Config changed before collection; the business metric was not executed.";
            case "BUSINESS_CALL_PACKAGE_CHANGED" -> "The pinned Package revision changed or is unavailable; the business metric was not executed.";
            case "BUSINESS_CALL_WINDOW_UNAVAILABLE" -> "The selected workload or actual STEADY interval is unavailable for this business metric.";
            case "BUSINESS_CALL_CAPACITY_EXCEEDED" -> "The bounded Server business-metric execution capacity is full.";
            default -> "Business metric call failed; SQL, arguments, and package details are withheld.";
        };
    }
    private static Map<String, Map<String, Object>> deepMap(Map<String, Map<String, Object>> input) {
        Map<String, Map<String, Object>> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Object>> entry : input.entrySet()) copy.put(entry.getKey(), ServerRuntime.JSON.convertValue(entry.getValue(), Map.class));
        return copy;
    }
    private static Map<String, Object> fields(Object... values) { Map<String, Object> result = new LinkedHashMap<>(); for (int i = 0; i < values.length; i += 2) result.put((String) values[i], values[i + 1]); return result; }
    private static ExecutorService boundedExecutor(int threads, int queued, String name) {
        return new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(queued), task -> {
            Thread thread = new Thread(task, name); thread.setDaemon(true); return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
    }
    private static ScheduledThreadPoolExecutor scheduledExecutor(String name) {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, task -> {
            Thread thread = new Thread(task, name); thread.setDaemon(true); return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }
    private void atomicJson(Path path, Object value) throws Exception { atomicBytes(path, json.writerWithDefaultPrettyPrinter().writeValueAsBytes(value)); }
    private void atomicBytes(Path path, byte[] bytes) throws Exception {
        Files.createDirectories(path.getParent()); Path temporary = Files.createTempFile(path.getParent(), ".sut-metrics-", ".tmp");
        try {
            try { Files.setPosixFilePermissions(temporary, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")); } catch (UnsupportedOperationException ignored) { }
            Files.write(temporary, bytes);
            try { Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (java.nio.file.AtomicMoveNotSupportedException unsupported) { Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temporary); }
    }
    private static String sha256(Path path) throws Exception { try (InputStream input = Files.newInputStream(path)) { MessageDigest digest = MessageDigest.getInstance("SHA-256"); byte[] buffer = new byte[8192]; int read; while ((read = input.read(buffer)) >= 0) if (read > 0) digest.update(buffer, 0, read); return hex(digest.digest()); } }
    private static String sha256(Path path, long deadline) throws Exception { try (InputStream input = new DeadlineInputStream(Files.newInputStream(path), deadline)) { MessageDigest digest = MessageDigest.getInstance("SHA-256"); byte[] buffer = new byte[8192]; int read; while ((read = input.read(buffer)) >= 0) if (read > 0) digest.update(buffer, 0, read); return hex(digest.digest()); } }
    private static String sha256(byte[] bytes) { try { return hex(MessageDigest.getInstance("SHA-256").digest(bytes)); } catch (Exception impossible) { throw new IllegalStateException(impossible); } }
    private String sha256Json(Object value) {
        try { return sha256(json.writeValueAsBytes(value)); }
        catch (Exception impossible) { throw new IllegalStateException("Could not calculate a safe SUT Metrics revision.", impossible); }
    }
    private static String hex(byte[] bytes) { StringBuilder out = new StringBuilder(bytes.length * 2); for (byte value : bytes) out.append(String.format(Locale.ROOT, "%02x", value & 0xff)); return out.toString(); }
    private Map<String, Object> cachedPreview(String key) { CacheEntry entry = previewCache.get(key); if (entry == null) return null; if (System.nanoTime() >= entry.expiresAtNanos) { previewCache.remove(key, entry); return null; } return entry.value; }
    private void trimPreviewCache() { if (previewCache.size() > 128) previewCache.entrySet().removeIf(entry -> System.nanoTime() >= entry.getValue().expiresAtNanos); if (previewCache.size() > 128) previewCache.clear(); }

    @Override public void close() {
        List<ExecutorService> workers = List.of(collectionScheduler, collectors, evaluators, previews, bodyReaders, businessCallWorkers);
        workers.forEach(ExecutorService::shutdownNow);
        boolean interrupted = false;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        for (ExecutorService worker : workers) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0L) break;
            try {
                worker.awaitTermination(remaining, TimeUnit.NANOSECONDS);
            } catch (InterruptedException shutdownInterrupted) {
                interrupted = true;
                break;
            }
        }
        scheduledCollections.clear();
        evaluatingJobs.clear();
        previewFlights.clear();
        previewCache.clear();
        clients.clear();
        if (interrupted) Thread.currentThread().interrupt();
    }
    static final class CapacityException extends RuntimeException { CapacityException(String message) { super(message); } }
    static final class SutMetricsTimeoutException extends RuntimeException { SutMetricsTimeoutException(String message) { super(message); } }
    private static final class BusinessCallNotExecutedException extends Exception { }
    private static final class DeadlineInputStream extends FilterInputStream {
        private final long deadlineNanos;
        DeadlineInputStream(InputStream input, long deadlineNanos) { super(input); this.deadlineNanos = deadlineNanos; }
        @Override public int read() throws java.io.IOException {
            SutThresholdEvaluator.checkDeadline(deadlineNanos);
            return super.read();
        }
        @Override public int read(byte[] buffer, int offset, int length) throws java.io.IOException {
            SutThresholdEvaluator.checkDeadline(deadlineNanos);
            return super.read(buffer, offset, length);
        }
    }
    private static final class ManifestWriteLock {
        final ReentrantLock lock = new ReentrantLock();
        int users;
    }
    @FunctionalInterface private interface LockedOperation<T> { T run() throws Exception; }
    private static final class CollectionBudgetExceededException extends IllegalArgumentException {
        CollectionBudgetExceededException(String message) { super(message); }
    }
    private record CacheEntry(long expiresAtNanos, Map<String, Object> value) { }
    private record BusinessCallLimits(int maxCalls, long totalMillis, long callMillis) { }
    private record ExecutionPayload(Map<String, Map<String, Object>> fetches, Map<String, Object> sources) { }
    private record SnapshotEnvelope(Map<String, Object> snapshot, String snapshotSha256, String initialManifestSha256,
                                   Map<String, String> businessCalls,
                                   Map<String, Map<String, Object>> executionFetches,
                                   Map<String, Object> executionSources) { }
}
