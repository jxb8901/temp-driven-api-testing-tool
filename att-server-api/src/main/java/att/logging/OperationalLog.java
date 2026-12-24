package att.logging;

import att.security.SecretProtection;

import java.io.Closeable;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Shared, bounded operational logging policy for CLI, Server, and Worker processes. */
public final class OperationalLog {
    public static final long DEFAULT_MAX_FILE_BYTES = 10L * 1024L * 1024L;
    public static final int DEFAULT_FILE_COUNT = 3;
    public static final long DEFAULT_MAX_TOTAL_BYTES = 512L * 1024L * 1024L;
    public static final int DEFAULT_RETENTION_DAYS = 7;
    private static final int MAX_MESSAGE_CHARS = 12000;
    private static final int MAX_EXCEPTION_CHARS = 16000;
    private static final int MAX_EXCEPTION_LINES = 180;
    private static final int MAX_RECORD_CHARS = 24000;
    private static final int MAX_RECORD_BYTES = 65536;
    private static final int MAX_DIAGNOSTIC_CHARS = 4000;
    private static final int MAX_OUTPUT_CHARS = 8000;
    private static final int MAX_LOCATION_CHARS = 512;
    private static final int MAX_RELAY_LINE_CHARS = 70000;
    private static final int MAX_RELAY_FIELDS = 64;
    private static final int QUEUE_CAPACITY = 256;
    private static final long CLOSE_JOIN_MILLIS = 3000L;
    private static final long CLOSE_INTERRUPT_JOIN_MILLIS = 500L;
    // Reconciliation bounds: a sweep lists only the known namespace
    // directories and is hard-capped. Ordinary records never scan; a sweep
    // runs only when the coordinated quota ledger is unknown, periodically,
    // after a byte threshold, or under quota pressure with insufficient cached
    // evictable candidates, and attempts are throttled by a persisted
    // timestamp so short-lived sinks do not rescan per record.
    private static final long HOUSEKEEPING_INTERVAL_MILLIS = 60000L;
    private static final long HOUSEKEEPING_MIN_RESCAN_MILLIS = 1000L;
    private static final long QUOTA_LOCK_WAIT_MILLIS = 1500L;
    private static final long STALE_TEMP_MILLIS = 60000L;
    private static final int MAX_INVENTORY_ENTRIES = 20000;
    private static final int MAX_WORKER_ROLE_DIRECTORIES = 256;
    private static final int MAX_CACHED_EVICTABLE = 4096;
    private static final int MAX_PERSISTED_EVICTABLE = 512;
    // ATT-owned namespace markers (P1). Package-private names/magics so tests in
    // this package can set up an owned root; not public API.
    static final String OWNER_MARKER_NAME = ".att-operational-owner";
    static final String OWNER_MAGIC = "att-operational-log-owner/v1";
    static final String QUOTA_LOCK_NAME = ".att-operational-quota.lock";
    static final String QUOTA_LOCK_MAGIC = "att-operational-quota-lock/v1";
    static final String LEGACY_QUOTA_LOCK_NAME = ".operational-quota.lock";
    static final String EVICTABLE_NAME = ".att-operational-quota.evictable";
    static final String EVICTABLE_MAGIC = "att-operational-quota-evictable/v1";
    static final String ACTIVE_MAGIC = "att-operational-log-active/v1";
    private static final String[] SYSTEM_ROOTS = {
            "/etc", "/usr", "/var", "/var/log", "/bin", "/sbin", "/home", "/Users", "/root",
            "/private/etc", "/private/var", "/private/var/log" };
    private static final Pattern WORKER_ROLE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,31}");
    private static final Pattern LOG_FILE_NAME =
            Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,79}\\.log(?:\\.[0-9]{1,3})?");
    private static final Pattern FIRST_RECORD = Pattern.compile(
            "^timestamp=\"[^\"]+\" level=\"?(?:ERROR|WARN|WARNING|INFO|DEBUG)\"?"
            + " component=\"(cli|server|worker)\" operation=(?:\"[^\"]+\"|[A-Za-z0-9_.-]+)"
            + " instanceId=\"([^\"]+)\"(?: .*)?$");
    private static final ThreadLocal<Map<String, String>> CONTEXT = new ThreadLocal<Map<String, String>>();
    // Per-root admission state within this JVM: serialises quota admission and
    // append per root and shares the evictable-candidate cache across
    // short-lived sinks. Cross-process coordination is the quota file lock.
    private static final Map<String, FileOutput.RootState> ROOT_STATES =
            Collections.synchronizedMap(new LinkedHashMap<String, FileOutput.RootState>());

    private OperationalLog() { }

    /** INFO by default. DEBUG can be enabled without changing the secret policy. */
    public static final class Settings {
        public final java.util.logging.Level level;
        public final long maxFileBytes;
        public final int fileCount;
        public final long maxTotalBytes;
        public final int retentionDays;

        public Settings(String level, long maxFileBytes, int fileCount, long maxTotalBytes, int retentionDays) {
            this.level = parseLevel(level);
            if (maxFileBytes < 1024L || maxFileBytes > 1024L * 1024L * 1024L)
                throw new IllegalArgumentException("logging.maxFileBytes must be between 1024 and 1073741824");
            if (fileCount < 1 || fileCount > 100)
                throw new IllegalArgumentException("logging.fileCount must be between 1 and 100");
            if (maxTotalBytes < maxFileBytes || maxTotalBytes > 16L * 1024L * 1024L * 1024L)
                throw new IllegalArgumentException("logging.maxTotalBytes must be at least maxFileBytes and at most 17179869184");
            if (retentionDays < 1 || retentionDays > 3650)
                throw new IllegalArgumentException("logging.retentionDays must be between 1 and 3650");
            this.maxFileBytes = maxFileBytes;
            this.fileCount = fileCount;
            this.maxTotalBytes = maxTotalBytes;
            this.retentionDays = retentionDays;
        }

        public static Settings defaults() {
            return new Settings("INFO", DEFAULT_MAX_FILE_BYTES, DEFAULT_FILE_COUNT,
                    DEFAULT_MAX_TOTAL_BYTES, DEFAULT_RETENTION_DAYS);
        }

        public static Settings fromEnvironment(String fallbackLevel) {
            return new Settings(firstNonBlank(System.getProperty("att.log.level"), System.getenv("ATT_LOG_LEVEL"), fallbackLevel),
                    longSetting("att.log.maxFileBytes", "ATT_LOG_MAX_FILE_BYTES", DEFAULT_MAX_FILE_BYTES),
                    intSetting("att.log.fileCount", "ATT_LOG_FILE_COUNT", DEFAULT_FILE_COUNT),
                    longSetting("att.log.maxTotalBytes", "ATT_LOG_MAX_TOTAL_BYTES", DEFAULT_MAX_TOTAL_BYTES),
                    intSetting("att.log.retentionDays", "ATT_LOG_RETENTION_DAYS", DEFAULT_RETENTION_DAYS));
        }
    }

    /** Bind safe request/job context for the synchronous lifetime of one API request. */
    public static Scope context(Map<String, ?> values) {
        Map<String, String> previous = CONTEXT.get();
        Map<String, String> combined = new LinkedHashMap<String, String>();
        if (previous != null) combined.putAll(previous);
        if (values != null) for (Map.Entry<String, ?> entry : values.entrySet()) {
            String key = safeKey(entry.getKey());
            if (key != null && entry.getValue() != null) combined.put(key, safeText(String.valueOf(entry.getValue()), 200));
        }
        CONTEXT.set(combined);
        return new Scope(previous);
    }

    public static Map<String, String> currentContext() {
        Map<String, String> current = CONTEXT.get();
        return current == null ? Collections.<String, String>emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<String, String>(current));
    }

    public static String current(String key) {
        Map<String, String> current = CONTEXT.get();
        return current == null ? null : current.get(key);
    }

    public static final class Scope implements AutoCloseable {
        private final Map<String, String> previous;
        private boolean closed;
        private Scope(Map<String, String> previous) { this.previous = previous; }
        @Override public void close() {
            if (closed) return;
            closed = true;
            if (previous == null) CONTEXT.remove(); else CONTEXT.set(previous);
        }
    }


    public static Sink openFile(String component, String instanceId, Path root, Path relativeFile, Settings settings) throws IOException {
        return openFile(component,instanceId,root,relativeFile,settings,null,null,null);
    }

    /**
     * Open a file sink with process identity repeated in every record. The file
     * must be the ATT-owned stream for this component and instance
     * ({@code cli/<instanceId>.log}, {@code server/<instanceId>.log} or
     * {@code workers/<role>/<instanceId>.log}) under a dedicated log root; see
     * the FileOutput documentation for the ownership rules. Unsafe roots,
     * shared directories and foreign files fail closed with an IOException and
     * are left untouched, so callers can fall back to stderr. Opening claims
     * the stream's active marker only; the log file is created lazily on the
     * first record admitted under the coordinated aggregate quota, and a
     * record that cannot be admitted (quota full, quota unknown, or quota
     * lock foreign/contended) is dropped and counted, never written.
     */
    public static Sink openFile(String component, String instanceId, Path root, Path relativeFile, Settings settings,
                                String role,String productVersion,String gitCommit) throws IOException {
        if (root == null || relativeFile == null) throw new IllegalArgumentException("An operational log root and relative file are required");
        if (instanceId == null || relativeFile.getFileName() == null
                || !instanceId.equals(stemOf(relativeFile.getFileName().toString())))
            throw new IllegalArgumentException("Operational log file name must be <instanceId>.log for its instance");
        Settings policy = settings == null ? Settings.defaults() : settings;
        FileOutput output = new FileOutput(component, root, relativeFile, policy);
        // Bound the record to one byte less than the file limit so the appended
        // newline can never push it over maxFileBytes into a mid-quote slice.
        return new Sink(component, instanceId, policy.level, output,role,productVersion,gitCommit,
                (int) Math.min((long) MAX_RECORD_BYTES, Math.max(256L, policy.maxFileBytes - 1L)),
                QUEUE_CAPACITY, CLOSE_JOIN_MILLIS);
    }

    /** Worker output goes to stderr so the Server can capture early JVM and WorkerMain output. */
    public static Sink openStderr(String component, String instanceId, String role, String productVersion,
                                  String gitCommit, String level) {
        java.util.logging.Level threshold = parseLevel(level);
        return new Sink(component, instanceId, threshold, new StreamOutput(System.err), role, productVersion, gitCommit,
                MAX_RECORD_BYTES, QUEUE_CAPACITY, CLOSE_JOIN_MILLIS);
    }

    public static final class Sink implements AutoCloseable {
        private final QueueHandler handler;
        private final Thread writer;
        private final Output output;
        // droppedTotal is monotonic (visibility); droppedPending is the count not yet
        // carried by a record the writer has successfully written. A pending count is
        // claimed by exactly one record and is restored if that record is not accepted
        // by the queue or its write fails, so a report is never lost by claiming it.
        private final AtomicLong droppedTotal = new AtomicLong();
        private final AtomicLong droppedPending = new AtomicLong();
        private final AtomicBoolean closeStarted = new AtomicBoolean();
        private final String component;
        private final String instanceId;
        private final String processId;
        private final String role;
        private final String productVersion;
        private final String gitCommit;
        private final long closeJoinMillis;
        private final int maxRecordBytes;
        private volatile boolean closed;

        // Package-private so tests can use a deterministic blocking output, a small
        // queue and a short (but still bounded) close deadline. Not public API.
        Sink(String component, String instanceId, java.util.logging.Level threshold, Output output,
             int queueCapacity, long closeJoinMillis) {
            this(component, instanceId, threshold, output, null, null, null,
                    MAX_RECORD_BYTES, queueCapacity, closeJoinMillis);
        }

        private Sink(String component, String instanceId, java.util.logging.Level threshold, Output output,
                     String role, String productVersion, String gitCommit, int maxRecordBytes,
                     int queueCapacity, long closeJoinMillis) {
            this.maxRecordBytes = Math.max(256, maxRecordBytes);
            this.component = safeText(component, 64);
            this.instanceId = safeText(instanceId == null ? UUID.randomUUID().toString() : instanceId, 80);
            this.processId = processId();
            this.role = safeText(role, 32);
            this.productVersion = safeText(productVersion, 32);
            this.gitCommit = safeText(gitCommit, 80);
            this.output = output;
            this.closeJoinMillis = Math.max(1L, closeJoinMillis);
            this.handler = new QueueHandler(output, threshold, droppedTotal, droppedPending,
                    this.component, this.instanceId, queueCapacity);
            this.writer = new Thread(handler, "att-operational-log-" + this.component);
            this.writer.setDaemon(true);
            this.writer.setContextClassLoader(ClassLoader.getSystemClassLoader());
            this.writer.start();
        }

        public void debug(String operation, String message, Map<String, ?> fields) { log(java.util.logging.Level.FINE, operation, message, fields, null, Collections.<String>emptyList()); }
        public void info(String operation, String message, Map<String, ?> fields) { log(java.util.logging.Level.INFO, operation, message, fields, null, Collections.<String>emptyList()); }
        public void warn(String operation, String message, Map<String, ?> fields) { log(java.util.logging.Level.WARNING, operation, message, fields, null, Collections.<String>emptyList()); }
        public void error(String operation, String message, Map<String, ?> fields, Throwable failure) { log(java.util.logging.Level.SEVERE, operation, message, fields, failure, Collections.<String>emptyList()); }

        public void log(java.util.logging.Level level, String operation, String message, Map<String, ?> fields,
                        Throwable failure, Collection<String> secrets) {
            logInternal(level, operation, message, fields, failure, secrets, null, null);
        }

        /**
         * Relay one structured Worker record captured from child stderr.
         *
         * <p>The Worker writes the same bounded {@code key="value"} record format to
         * stderr; wrapping that whole line as an opaque {@code output} field would
         * re-truncate it to the generic field limit and reclassify it at INFO, so a
         * Worker ERROR (including its nested exception and correlation IDs) could be
         * filtered out by a WARN/ERROR threshold. Relay instead preserves the origin
         * level, operation, message, bounded redacted exception and correlation /
         * diagnostic fields, applying this sink's threshold to the origin level.
         * Identity fields are not trusted from the child: {@code provenance} carries
         * the Server-observed worker role, instance ID and PID, which override the
         * child's claims (a differing claim is kept as {@code reported*} for audit).
         *
         * @return {@code true} when the line is a well-formed structured Worker
         *         record (even when this sink's level threshold filters it out, so
         *         the caller must not also emit it as unstructured stderr);
         *         {@code false} when the caller should treat it as unstructured.
         */
        public boolean relay(String line, Map<String, ?> provenance) {
            Map<String, String> parsed = parseRecord(line);
            if (parsed == null) return false;
            if (!"worker".equals(parsed.get("component"))) return false;
            String operation = parsed.get("operation");
            if (operation == null || !operation.matches("[A-Z][A-Z0-9_]{0,99}")) return false;
            if (parsed.get("instanceId") == null || parsed.get("message") == null) return false;
            try { Instant.parse(parsed.get("timestamp")); }
            catch (Exception invalid) { return false; }
            java.util.logging.Level level = relayLevel(parsed.get("level"));
            if (level == null) return false;
            if (!handler.accepts(level)) return true;
            if (closed) {
                // Recognised but undeliverable: counted like any post-close record.
                droppedTotal.incrementAndGet();
                droppedPending.incrementAndGet();
                return true;
            }
            Map<String, Object> fields = new LinkedHashMap<String, Object>();
            for (Map.Entry<String, String> item : parsed.entrySet()) {
                String key = item.getKey();
                if (isRelayReserved(key)) continue;
                if ("version".equals(key)) fields.put("workerVersion", item.getValue());
                else if ("gitCommit".equals(key)) fields.put("workerGitCommit", item.getValue());
                else if ("droppedBefore".equals(key)) fields.put("workerDroppedBefore", item.getValue());
                else fields.put(key, item.getValue());
            }
            String workerRole = provenanceText(provenance, "workerRole");
            String workerInstanceId = provenanceText(provenance, "workerInstanceId");
            String workerPid = provenanceText(provenance, "workerPid");
            if (workerRole != null && !workerRole.equals(parsed.get("workerRole"))
                    && parsed.get("workerRole") != null)
                fields.put("reportedWorkerRole", parsed.get("workerRole"));
            if (workerInstanceId != null && !workerInstanceId.equals(parsed.get("instanceId")))
                fields.put("reportedInstanceId", parsed.get("instanceId"));
            if (workerRole != null) fields.put("workerRole", workerRole);
            if (workerInstanceId != null) {
                fields.put("workerInstanceId", workerInstanceId);
                fields.put("instanceId", workerInstanceId);
            }
            if (workerPid != null) {
                fields.put("workerPid", workerPid);
                fields.put("pid", workerPid);
            }
            String assignedJobId = provenanceText(provenance, "assignedJobId");
            String assignedRequestId = provenanceText(provenance, "assignedRequestId");
            boolean mismatch = (assignedJobId != null && parsed.get("jobId") != null
                    && !assignedJobId.equals(parsed.get("jobId")))
                    || (assignedRequestId != null && parsed.get("requestId") != null
                    && !assignedRequestId.equals(parsed.get("requestId")));
            if (mismatch) {
                fields.put("correlationMismatch", Boolean.TRUE);
                if (assignedJobId != null) fields.put("assignedJobId", assignedJobId);
                if (assignedRequestId != null) fields.put("assignedRequestId", assignedRequestId);
            }
            fields.put("source", "worker-stderr");
            fields.put("structured", Boolean.TRUE);
            fields.put("workerTimestamp", parsed.get("timestamp"));
            fields.put("correlationScope",
                    parsed.get("requestId") != null || parsed.get("inspectionId") != null
                            || parsed.get("jobId") != null ? "request" : "process");
            java.util.Set<String> truncatedSeed = new java.util.LinkedHashSet<String>();
            if ("true".equals(parsed.get("truncated"))) {
                String origin = parsed.get("truncatedFields");
                if (origin != null) for (String key : origin.split(","))
                    if (safeKey(key.trim()) != null) truncatedSeed.add(key.trim());
                if (truncatedSeed.isEmpty()) truncatedSeed.add("record");
            }
            logInternal(level, operation, parsed.get("message"), fields, null,
                    Collections.<String>emptyList(), parsed.get("exception"), truncatedSeed);
            return true;
        }

        private void logInternal(java.util.logging.Level level, String operation, String message,
                                 Map<String, ?> fields, Throwable failure, Collection<String> secrets,
                                 String exceptionOverride, java.util.Set<String> truncatedSeed) {
            if (level == null || !handler.accepts(level)) return;
            if (closed) {
                // Counted, never silently swallowed; the count stays visible through
                // droppedRecords()/pendingDroppedRecords() even after close.
                droppedTotal.incrementAndGet();
                droppedPending.incrementAndGet();
                return;
            }
            // Claim the pending drop count for this record only. It is restored below
            // if the queue does not accept the record, and restored by the writer if
            // the write itself fails; it is discharged only by a successful write.
            long claimedDrops = droppedPending.getAndSet(0L);
            try {
            java.util.Set<String> truncatedFields = new java.util.LinkedHashSet<String>();
            if (truncatedSeed != null) truncatedFields.addAll(truncatedSeed);
            if (fields != null && (Boolean.TRUE.equals(fields.get("truncated"))
                    || "true".equals(String.valueOf(fields.get("truncated")))))
                truncatedFields.add(fields.containsKey("output") ? "output" : "record");
            Map<String, String> values = new LinkedHashMap<String, String>();
            values.put("timestamp", Instant.now().toString());
            values.put("level", levelName(level));
            values.put("component", component);
            values.put("operation", safeText(operation, 100));
            values.put("instanceId", instanceId);
            values.put("pid", processId);
            if (role != null) values.put("workerRole", role);
            if (productVersion != null) values.put("version", productVersion);
            if (gitCommit != null) values.put("gitCommit", gitCommit);
            for (Map.Entry<String, String> item : currentContext().entrySet())
                values.put(item.getKey(), safeField(item.getKey(), item.getValue(), secrets, truncatedFields));
            if (fields != null) for (Map.Entry<String, ?> item : fields.entrySet()) {
                String key = safeKey(item.getKey());
                if (key != null && item.getValue() != null
                        && !"truncated".equals(key) && !"truncatedFields".equals(key))
                    values.put(key, safeField(key, String.valueOf(item.getValue()), secrets, truncatedFields));
            }
            String safeMessage = safeDiagnosticText(SecretProtection.text(message == null ? "" : message, secrets));
            if (safeMessage.length() > MAX_MESSAGE_CHARS) truncatedFields.add("message");
            values.put("message", safeText(safeMessage, MAX_MESSAGE_CHARS));
            String exception = null;
            if (failure != null) exception = safeField("exception", exceptionText(failure, secrets), secrets, truncatedFields);
            else if (exceptionOverride != null)
                exception = safeField("exception", exceptionOverride, secrets, truncatedFields);
            if (exception != null) {
                if (exception.contains("... stack trace truncated ...")) truncatedFields.add("exception");
                values.put("exception", exception);
            }
            if (claimedDrops > 0L) values.put("droppedBefore", String.valueOf(claimedDrops));
            applyTruncation(values, truncatedFields);
            String line = render(values);
            // Shrink the longest shrinkable field instead of cutting the rendered
            // line mid-quote, so a bounded record stays parseable and the
            // truncation is named in truncatedFields.
            for (int attempt = 0; attempt < 64
                    && (line.length() > MAX_RECORD_CHARS || utf8Length(line) > maxRecordBytes); attempt++) {
                int excess = Math.max(line.length() - MAX_RECORD_CHARS, utf8Length(line) - maxRecordBytes);
                String shrinkKey = null;
                for (String key : new String[]{"exception", "message", "output", "detail", "summary", "suggestion"}) {
                    String value = values.get(key);
                    if (value != null && value.length() > 128
                            && (shrinkKey == null || value.length() > values.get(shrinkKey).length()))
                        shrinkKey = key;
                }
                if (shrinkKey == null) {
                    // No shrinkable field remains: drop the last non-essential field.
                    String dropKey = null;
                    for (String key : values.keySet())
                        if (!isEssential(key)) dropKey = key;
                    if (dropKey == null) break;
                    values.remove(dropKey);
                    truncatedFields.add(dropKey);
                } else {
                    String value = values.get(shrinkKey);
                    int target = Math.max(128, value.length() - excess - 16);
                    if (target >= value.length()) target = Math.max(128, value.length() / 2);
                    if (target > 3 && Character.isHighSurrogate(value.charAt(target - 4))) target--;
                    values.put(shrinkKey, value.substring(0, target - 3) + "...");
                    truncatedFields.add(shrinkKey);
                }
                applyTruncation(values, truncatedFields);
                line = render(values);
            }
            if (!handler.offer(line, claimedDrops)) {
                droppedPending.addAndGet(claimedDrops + 1L);
                droppedTotal.incrementAndGet();
            }
            } catch (RuntimeException unexpected) {
                droppedPending.addAndGet(claimedDrops + 1L);
                droppedTotal.incrementAndGet();
                throw unexpected;
            }
        }

        /** Total records dropped since this sink opened; monotonic, never reset by reporting. */
        public long droppedRecords() { return droppedTotal.get(); }

        /** Dropped records not yet reported by a successfully written record. */
        public long pendingDroppedRecords() { return droppedPending.get(); }

        // Test visibility into reconciliation-sweep frequency; not public API.
        long housekeepingSlicesForTest() {
            return output instanceof FileOutput ? ((FileOutput) output).housekeepingSlices() : 0L;
        }

        /**
         * Bounded shutdown: stop accepting, let the writer drain and emit a final
         * drop report, wait at most closeJoinMillis, then interrupt and wait a short
         * bounded grace period. If the writer is still stuck (for example in an
         * uninterruptible write) close returns anyway; the writer is a daemon, the
         * pending drop count remains visible, and a warning is printed to stderr.
         * Concurrent or repeated close calls return immediately.
         */
        @Override public void close() {
            if (!closeStarted.compareAndSet(false, true)) return;
            closed = true;
            handler.finish();
            try { writer.join(closeJoinMillis); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            if (writer.isAlive()) {
                writer.interrupt();
                try { writer.join(CLOSE_INTERRUPT_JOIN_MILLIS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
            if (writer.isAlive()) {
                System.err.println("ATT operational log sink for " + component
                        + " did not stop within its shutdown bound; droppedRecords=" + droppedTotal.get()
                        + " pendingDroppedRecords=" + droppedPending.get());
            }
        }
    }

    // Package-private so tests can supply a deterministic output. Not public API.
    interface Output extends Closeable { void write(String line) throws IOException; }

    private static final class StreamOutput implements Output {
        private final PrintStream stream;
        StreamOutput(PrintStream stream) { this.stream = stream; }
        @Override public synchronized void write(String line) throws IOException {
            stream.println(line); stream.flush();
            if (stream.checkError()) throw new IOException("Operational stderr sink is unavailable");
        }
        @Override public void close() { }
    }

    private static final class QueuedRecord {
        final String line;
        final long claimedDrops;
        QueuedRecord(String line, long claimedDrops) { this.line = line; this.claimedDrops = claimedDrops; }
    }

    private static final class QueueHandler implements Runnable {
        private final ArrayBlockingQueue<QueuedRecord> queue;
        private final Output output;
        private final java.util.logging.Level threshold;
        private final AtomicLong droppedTotal;
        private final AtomicLong droppedPending;
        private final String component;
        private final String instanceId;
        private volatile boolean finishing;
        private volatile boolean warned;
        QueueHandler(Output output, java.util.logging.Level threshold, AtomicLong droppedTotal,
                     AtomicLong droppedPending, String component, String instanceId, int queueCapacity) {
            this.output = output; this.threshold = threshold;
            this.droppedTotal = droppedTotal; this.droppedPending = droppedPending;
            this.component = component; this.instanceId = instanceId;
            this.queue = new ArrayBlockingQueue<QueuedRecord>(Math.max(1, queueCapacity));
        }
        boolean accepts(java.util.logging.Level level) { return level.intValue() >= threshold.intValue(); }
        boolean offer(String line, long claimedDrops) {
            if (finishing) return false;
            return queue.offer(new QueuedRecord(line, claimedDrops));
        }
        void finish() { finishing = true; }
        @Override public void run() {
            try {
                while (!finishing || !queue.isEmpty()) {
                    QueuedRecord record;
                    try { record = queue.poll(100L, TimeUnit.MILLISECONDS); }
                    catch (InterruptedException interrupted) {
                        // Only Sink.close() interrupts, as its bounded-shutdown escalation.
                        // Keep draining so queued records and the final drop report still
                        // get their attempt; a stuck output fails fast from here.
                        finishing = true;
                        continue;
                    }
                    if (record == null) continue;
                    try { output.write(record.line); }
                    catch (IOException failure) {
                        // The record and the drop count it was reporting are both lost
                        // from the file, so both go back to pending for the next record
                        // or the final report.
                        droppedPending.addAndGet(record.claimedDrops + 1L);
                        droppedTotal.incrementAndGet();
                        warnOnce();
                    } catch (RuntimeException failure) {
                        droppedPending.addAndGet(record.claimedDrops + 1L);
                        droppedTotal.incrementAndGet();
                        warnOnce();
                    }
                }
                reportPendingDrops();
            } finally {
                try { output.close(); } catch (IOException ignored) { }
            }
        }
        private void reportPendingDrops() {
            long remaining = droppedPending.getAndSet(0L);
            if (remaining <= 0L) return;
            String line = "timestamp=" + quote(Instant.now().toString())
                    + " level=" + quote("WARN") + " component=" + quote(component)
                    + " operation=" + quote("LOG_QUEUE_DROPPED")
                    + " instanceId=" + quote(instanceId) + " pid=" + quote(processId())
                    + " message=" + quote("Operational log records were dropped")
                    + " droppedRecords=" + remaining;
            try { output.write(line); }
            catch (IOException failure) {
                droppedPending.addAndGet(remaining);
                System.err.println("ATT operational log sink unavailable for " + component
                        + "; droppedRecords=" + remaining + " could not be written to the log");
            } catch (RuntimeException failure) {
                droppedPending.addAndGet(remaining);
                System.err.println("ATT operational log sink unavailable for " + component
                        + "; droppedRecords=" + remaining + " could not be written to the log");
            }
        }
        private void warnOnce() {
            if (!warned) {
                warned = true;
                System.err.println("ATT operational log sink unavailable for " + component + "; records are being dropped safely");
            }
        }
    }

    /**
     * File sink confined to the ATT-owned namespace under a dedicated root:
     * {@code cli/<instance>.log}, {@code server/<instance>.log} and
     * {@code workers/<role>/<instance>.log} (plus {@code .log.<n>} rotations).
     * Retention and quota only ever delete files inside that namespace whose first
     * record positively identifies them as ATT records for the component and
     * instance named by the path (plus stale owned empty files, proved by a stale
     * ATT active marker naming the stream). Foreign files are never deleted,
     * moved, appended to or chmodded, wherever they sit under the root.
     * Directories and files that already exist are never chmodded; only entries
     * ATT creates get private permissions. Symlinked roots, namespace
     * directories, log files and markers are rejected or skipped, never followed.
     *
     * <p>Aggregate quota is a cross-process coordinated budget, not an estimate.
     * The quota-lock file carries a checksummed ledger of total owned log bytes.
     * Every record is admitted, reserved in the ledger and appended while holding
     * both the in-JVM per-root lock and the cross-process quota file lock, so
     * concurrent and short-lived sinks in any process serialise against the same
     * total and the total can never be pushed over {@code maxTotalBytes} by
     * cooperating writers. The reservation is persisted before the append, so a
     * crash can only over-count (conservative), never under-count. If the ledger
     * is absent, truncated or corrupt, if a reconciliation sweep cannot complete,
     * or if the quota lock is foreign or contended past a bounded wait, the
     * record is dropped and counted by the queue handler instead of being
     * written against an unknown total.
     *
     * <p>Ordinary records are O(1): one lock acquisition, one ledger read/write
     * and one append, with no directory scan. A namespace reconciliation sweep
     * (retention, stale-empty reclaim, evictable-candidate refresh, ledger
     * rebuild) runs only when the ledger is unknown, periodically, after a byte
     * threshold, or under quota pressure when cached evictable candidates are
     * insufficient; attempts are throttled by a persisted timestamp so repeated
     * short-lived sinks and quota-full records do not rescan per record. The
     * evictable candidate cache is shared per root within the JVM and
     * persisted (bounded, magic-checked, revalidated before deletion) under
     * the quota lock, so a short-lived sink or process can evict candidates
     * found by an earlier sweep without rescanning. A sweep that cannot complete (inventory cap or listing error)
     * still deletes expired logs and, when the examined subset alone proves the
     * quota is exceeded, evicts oldest inactive logs, but it never establishes a
     * total: admission stays dropped until a complete sweep or a previously
     * coordinated ledger makes the total known.
     *
     * <p>The log file itself is created lazily on the first record actually
     * admitted under quota. Opening a sink claims only the active marker (the
     * durable ownership record for the stream); a sink whose records are all
     * level-filtered or quota-dropped creates no log file at all, and closing a
     * sink whose file is still empty removes that empty file. An empty or partial file left
     * by a crash is reclaimable because its stale active marker proves ATT
     * ownership; an empty file with no such proof is foreign and left untouched.
     */
    private static final class FileOutput implements Output {
        private final Path root;
        private final Path file;
        private final String component;
        private final Path activeMarker;
        private final Settings settings;
        private final RootState rootState;
        private FileChannel activeChannel;
        private FileLock activeLock;
        private FileChannel appendChannel;
        private long currentFileBytes;
        private boolean closed;
        private boolean warnedRotation;
        private long housekeepingSlices;
        // True when the file at {@code file} is an empty file this stream owns:
        // either created by this sink, or pre-existing empty proved owned by a
        // reclaimed stale active marker. Only such an empty file may be appended
        // to without a first record, or removed on close.
        private boolean ownedEmptyFile;
        private boolean createdFile;
        private Object ownedFileKey;

        /** Per-root state shared by every sink in this JVM for one log root. */
        private static final class RootState {
            // Oldest-first evictable candidates from the last reconciliation
            // sweep, shared across short-lived sinks. Guarded by synchronizing
            // on the RootState itself, which also serialises admission+append
            // for the root within this JVM. Candidates are revalidated
            // (unchanged, inactive, still identified) before any deletion.
            final List<Candidate> evictable = new ArrayList<Candidate>();
            long cachedEvictableBytes;
            boolean cacheDirty;
        }

        private static final class Candidate {
            final Path path;
            final long size;
            final long mtimeMillis;
            final Object fileKey;
            Candidate(Path path, long size, long mtimeMillis, Object fileKey) {
                this.path = path; this.size = size; this.mtimeMillis = mtimeMillis; this.fileKey = fileKey;
            }
        }

        private static final class ScanResult {
            final boolean complete;
            final long totalBytes;
            final long deletedBytes;
            final List<Candidate> evictable;
            ScanResult(boolean complete, long totalBytes, long deletedBytes, List<Candidate> evictable) {
                this.complete = complete; this.totalBytes = totalBytes;
                this.deletedBytes = deletedBytes; this.evictable = evictable;
            }
        }

        FileOutput(String component, Path rawRoot, Path relativeFile, Settings settings) throws IOException {
            this.settings = settings;
            this.component = component;
            Path relative = validateRelativeFile(component, relativeFile);
            this.root = validateRoot(rawRoot);
            this.file = root.resolve(relative).normalize();
            String lockKey = root.toString();
            synchronized (ROOT_STATES) {
                RootState existing = ROOT_STATES.get(lockKey);
                if (existing == null) { existing = new RootState(); ROOT_STATES.put(lockKey, existing); }
                this.rootState = existing;
            }
            ensureDedicatedRoot(root);
            ensureNamespaceDirectories(root, relative.getParent());
            this.activeMarker = file.resolveSibling(file.getFileName().toString() + ".active");
            boolean reclaimedStaleMarker = acquireActiveMarker();
            try {
                // Lazy creation: opening claims the active marker only. An
                // existing file is validated but neither created nor opened
                // here, so zero-record sinks leave no log file behind.
                if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                    if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
                        throw new IOException("Operational log files must be regular non-symlink files");
                    if (isPositivelyIdentified(root, file)) {
                        this.currentFileBytes = Files.size(file);
                        this.ownedFileKey = fileKey(file);
                    } else if (Files.size(file) == 0L && reclaimedStaleMarker) {
                        // Empty file proved owned by the stale marker just
                        // reclaimed; it may be appended to or removed on close.
                        this.ownedEmptyFile = true;
                        this.currentFileBytes = 0L;
                        this.ownedFileKey = fileKey(file);
                    } else if (reclaimedStaleMarker) {
                        // Non-empty but unidentified, with a reclaimed stale
                        // marker proving ownership: a partial first record
                        // left by a crash. Remove it and start lazily rather
                        // than refusing the stream forever.
                        Files.delete(file);
                        this.currentFileBytes = 0L;
                    } else {
                        throw new IOException("Operational log file already exists and is not an ATT log for this instance; refusing to append to it");
                    }
                }
            } catch (IOException failure) {
                releaseActiveMarker(true);
                throw failure;
            }
        }

        long housekeepingSlices() { return housekeepingSlices; }

        @Override public synchronized void write(String line) throws IOException {
            if (closed) throw new IOException("Operational log sink is closed");
            byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
            if (bytes.length > settings.maxFileBytes) {
                int limit = (int) Math.max(128L, Math.min((long) MAX_RECORD_CHARS, settings.maxFileBytes / 4L));
                String shortened = line.substring(0, Math.min(line.length(), limit)) + " truncated=true";
                bytes = (shortened + "\n").getBytes(StandardCharsets.UTF_8);
                if (bytes.length > settings.maxFileBytes) throw new IOException("Operational log record exceeds file limit");
            }
            synchronized (rootState) {
                QuotaLock lock = QuotaLock.acquire(root);
                QuotaState state = null;
                try {
                    state = lock.readState();
                    writeLocked(bytes, state, lock);
                } finally {
                    if (state != null && state.dirty) {
                        try { lock.persist(state); } catch (IOException ignored) { }
                    }
                    if (rootState.cacheDirty) {
                        rootState.cacheDirty = false;
                        persistEvictableLocked();
                    }
                    lock.close();
                }
            }
        }

        /** Admission, reservation and append; quota lock and root lock held. */
        private void writeLocked(byte[] bytes, QuotaState state, QuotaLock lock) throws IOException {
            prepareExistingFileLocked();
            if (currentFileBytes > 0L && currentFileBytes + bytes.length > settings.maxFileBytes)
                rotateLocked(state);
            long now = System.currentTimeMillis();
            if (state.known && state.totalBytes + bytes.length > settings.maxTotalBytes
                    && rootState.evictable.isEmpty())
                loadPersistedEvictableLocked();
            boolean scanned = false;
            if (scanDue(state, bytes.length, now)) {
                reconcileLocked(bytes.length, state, now);
                scanned = true;
            }
            if (!state.known)
                throw new IOException("Operational log aggregate quota is unknown; record dropped");
            if (state.totalBytes + bytes.length > settings.maxTotalBytes) {
                evictCachedLocked(state, bytes.length);
                if (state.totalBytes + bytes.length > settings.maxTotalBytes && !scanned
                        && now - state.lastAttemptMillis >= HOUSEKEEPING_MIN_RESCAN_MILLIS) {
                    reconcileLocked(bytes.length, state, now);
                    if (state.known && state.totalBytes + bytes.length > settings.maxTotalBytes)
                        evictCachedLocked(state, bytes.length);
                }
            }
            if (!state.known)
                throw new IOException("Operational log aggregate quota is unknown; record dropped");
            if (state.totalBytes + bytes.length > settings.maxTotalBytes)
                throw new IOException("Operational log aggregate quota is full");
            // Reserve in the persisted ledger before appending (and before
            // creating the file), so a crash or a failed append can only
            // over-count, and a dropped record creates no empty file.
            state.totalBytes += bytes.length;
            state.bytesSinceReconcile += bytes.length;
            state.dirty = true;
            try {
                lock.persist(state);
            } catch (IOException persistFailure) {
                // Nothing was appended; do not let the finally-block retry
                // persist a reservation for a record that will not be written.
                // A partially written ledger is detected by checksum and
                // rebuilt by the next sweep.
                state.dirty = false;
                throw persistFailure;
            }
            long written = 0L;
            try {
                ensureAppendChannelLocked(bytes.length);
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) written += appendChannel.write(buffer);
            } catch (IOException failure) {
                long refund = bytes.length - written;
                if (refund > 0L) {
                    state.totalBytes = Math.max(0L, state.totalBytes - refund);
                    state.bytesSinceReconcile = Math.max(0L, state.bytesSinceReconcile - refund);
                    state.dirty = true;
                }
                resyncAfterFailedAppend(written);
                throw failure;
            }
            currentFileBytes += bytes.length;
        }

        private boolean scanDue(QuotaState state, int incomingBytes, long now) {
            if (state.lastAttemptMillis > now + HOUSEKEEPING_INTERVAL_MILLIS) return true;
            if (!state.known)
                return state.lastAttemptMillis == 0L
                        || now - state.lastAttemptMillis >= HOUSEKEEPING_MIN_RESCAN_MILLIS;
            if (now - state.lastAttemptMillis >= HOUSEKEEPING_INTERVAL_MILLIS) return true;
            if (state.bytesSinceReconcile >= housekeepingByteThreshold()
                    && now - state.lastAttemptMillis >= HOUSEKEEPING_MIN_RESCAN_MILLIS) return true;
            long needed = state.totalBytes + incomingBytes - settings.maxTotalBytes;
            return needed > 0L && rootState.cachedEvictableBytes < needed
                    && now - state.lastAttemptMillis >= HOUSEKEEPING_MIN_RESCAN_MILLIS;
        }

        private long housekeepingByteThreshold() {
            return Math.min(4L * 1024L * 1024L, Math.max(64L * 1024L, settings.maxTotalBytes / 8L));
        }

        /**
         * Open the append channel for a pre-existing file, validating it first.
         * A missing file stays missing until a record is admitted.
         */
        private void prepareExistingFileLocked() throws IOException {
            if (appendChannel != null) return;
            if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                currentFileBytes = 0L;
                ownedEmptyFile = false;
                createdFile = false;
                ownedFileKey = null;
                return;
            }
            if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Operational log files must be regular non-symlink files");
            if (isPositivelyIdentified(root, file)) {
                currentFileBytes = Files.size(file);
                ownedFileKey = fileKey(file);
            } else if (Files.size(file) == 0L && (ownedEmptyFile || createdFile)) {
                currentFileBytes = 0L;
            } else {
                throw new IOException("Operational log file is not an ATT log for this instance; refusing to append to it");
            }
            appendChannel = FileChannel.open(file, StandardOpenOption.WRITE,
                    StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS);
        }

        /** Create the log file on first admitted record, then open it for append. */
        private void ensureAppendChannelLocked(int incomingBytes) throws IOException {
            if (appendChannel != null) return;
            if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                createPrivateFile(file);
                createdFile = true;
                ownedEmptyFile = true;
                ownedFileKey = fileKey(file);
                currentFileBytes = 0L;
            } else {
                // Appeared after prepareExistingFileLocked (foreign or legacy
                // writer): only an identified or proved-owned empty file may
                // be appended to, and only if the record still fits.
                prepareExistingFileLocked();
                if (currentFileBytes > 0L
                        && currentFileBytes + incomingBytes > settings.maxFileBytes)
                    throw new IOException("Operational log file exceeds the file limit; record dropped");
                return;
            }
            appendChannel = FileChannel.open(file, StandardOpenOption.WRITE,
                    StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS);
        }

        private void resyncAfterFailedAppend(long written) {
            try {
                if (appendChannel != null && written == 0L && createdFile
                        && Files.exists(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) == 0L) {
                    // A dropped first record must not leave an empty stream.
                    try { appendChannel.close(); } catch (IOException ignored) { }
                    appendChannel = null;
                    if (Files.deleteIfExists(file)) {
                        createdFile = false;
                        ownedEmptyFile = false;
                        ownedFileKey = null;
                    }
                    currentFileBytes = 0L;
                    return;
                }
                currentFileBytes = Files.exists(file, LinkOption.NOFOLLOW_LINKS) ? Files.size(file) : 0L;
            } catch (IOException ignored) { }
        }

        // ---- rotation (own file only; quota lock already held) ----

        private void rotateLocked(QuotaState state) throws IOException {
            // Refuse to move or delete any chain entry that is not positively an
            // ATT log for this instance; a foreign file at a rotation path blocks
            // rotation (records drop, counted) instead of being destroyed.
            for (int index = 1; index < settings.fileCount; index++) {
                Path rotated = rotated(index);
                if (Files.exists(rotated, LinkOption.NOFOLLOW_LINKS)
                        && !isPositivelyIdentified(root, rotated)) {
                    warnRotationOnce();
                    throw new IOException("Operational log rotation is blocked by a non-ATT file at a rotation path");
                }
            }
            if (Files.exists(file, LinkOption.NOFOLLOW_LINKS) && currentFileBytes > 0L
                    && !isPositivelyIdentified(root, file)) {
                warnRotationOnce();
                throw new IOException("Operational log file is no longer identifiable as an ATT log; refusing to rotate it");
            }
            invalidateCachedChainLocked();
            if (appendChannel != null) {
                appendChannel.close();
                appendChannel = null;
            }
            try {
                if (settings.fileCount == 1) {
                    deleteOwnedLocked(file, currentFileBytes, state);
                } else {
                    Path oldest = rotated(settings.fileCount - 1);
                    if (Files.exists(oldest, LinkOption.NOFOLLOW_LINKS))
                        deleteOwnedLocked(oldest, Files.size(oldest), state);
                    for (int index = settings.fileCount - 2; index >= 1; index--) {
                        Path from = rotated(index);
                        if (Files.exists(from, LinkOption.NOFOLLOW_LINKS)) move(from, rotated(index + 1));
                    }
                    if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) move(file, rotated(1));
                }
            } finally {
                // Lazy reopen: rotation creates no new empty active file.
                createdFile = false;
                ownedEmptyFile = false;
                ownedFileKey = null;
                try {
                    if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)
                            && isPositivelyIdentified(root, file)) {
                        currentFileBytes = Files.size(file);
                        ownedFileKey = fileKey(file);
                    } else {
                        currentFileBytes = 0L;
                    }
                } catch (IOException ignored) {
                    currentFileBytes = 0L;
                }
            }
        }

        private void deleteOwnedLocked(Path candidate, long size, QuotaState state) throws IOException {
            if (Files.deleteIfExists(candidate) && state.known) {
                state.totalBytes = Math.max(0L, state.totalBytes - size);
                state.dirty = true;
            }
        }

        private Path rotated(int index) { return file.resolveSibling(file.getFileName().toString() + "." + index); }

        private static void move(Path from, Path to) throws IOException {
            // Create-new move within one directory: hard-link then unlink, so a
            // file appearing at the target in between is never overwritten.
            // (Files.move with ATOMIC_MOVE replaces an existing target on
            // POSIX despite the absence of REPLACE_EXISTING.)
            try {
                Files.createLink(to, from);
            } catch (UnsupportedOperationException | java.nio.file.FileSystemException linkUnsupported) {
                if (Files.exists(to, LinkOption.NOFOLLOW_LINKS))
                    throw new java.nio.file.FileAlreadyExistsException(to.toString());
                Files.move(from, to);
                return;
            }
            Files.delete(from);
        }

        private void invalidateCachedChainLocked() {
            String stem = stemOf(file.getFileName().toString());
            java.util.Iterator<Candidate> iterator = rootState.evictable.iterator();
            while (iterator.hasNext()) {
                Candidate candidate = iterator.next();
                Path parent = candidate.path.getParent();
                if (parent != null && parent.equals(file.getParent())
                        && candidate.path.getFileName().toString().startsWith(stem + ".log")) {
                    iterator.remove();
                    rootState.cacheDirty = true;
                    rootState.cachedEvictableBytes =
                            Math.max(0L, rootState.cachedEvictableBytes - candidate.size);
                }
            }
        }

        // ---- reconciliation sweep: namespace-only, throttled, quota lock held ----

        private void reconcileLocked(int incomingBytes, QuotaState state, long now) {
            housekeepingSlices++;
            state.lastAttemptMillis = now;
            state.dirty = true;
            ScanResult result = scanNamespaceLocked();
            replaceCachedEvictableLocked(result.evictable);
            long effectiveTotal;
            if (result.complete) {
                state.known = true;
                state.totalBytes = result.totalBytes;
                state.lastReconcileMillis = now;
                state.bytesSinceReconcile = 0L;
                effectiveTotal = result.totalBytes;
            } else if (state.known) {
                // A truncated retention sweep does not invalidate a total that
                // was established by a complete sweep and maintained by
                // coordinated reservations; only its deletions are applied.
                state.totalBytes = Math.max(0L, state.totalBytes - result.deletedBytes);
                effectiveTotal = state.totalBytes;
            } else {
                // Examined subset only: it can prove the quota is exceeded and
                // justify eviction, but it can never prove room for admission.
                effectiveTotal = result.totalBytes;
            }
            if (effectiveTotal + incomingBytes > settings.maxTotalBytes) {
                long reduced = evictCachedLocked(effectiveTotal, incomingBytes);
                if (result.complete || state.known) state.totalBytes = reduced;
            }
            state.dirty = true;
        }

        private void replaceCachedEvictableLocked(List<Candidate> candidates) {
            Collections.sort(candidates, new Comparator<Candidate>() {
                @Override public int compare(Candidate left, Candidate right) {
                    int byAge = Long.compare(left.mtimeMillis, right.mtimeMillis);
                    return byAge != 0 ? byAge : left.path.toString().compareTo(right.path.toString());
                }
            });
            rootState.evictable.clear();
            rootState.cachedEvictableBytes = 0L;
            rootState.cacheDirty = true;
            for (Candidate candidate : candidates) {
                if (rootState.evictable.size() >= MAX_CACHED_EVICTABLE) break;
                rootState.evictable.add(candidate);
                rootState.cachedEvictableBytes += candidate.size;
            }
        }

        private void evictCachedLocked(QuotaState state, int incomingBytes) {
            long reduced = evictCachedLocked(state.totalBytes, incomingBytes);
            if (reduced != state.totalBytes) {
                state.totalBytes = reduced;
                state.dirty = true;
            }
        }

        /**
         * Evict oldest cached candidates until {@code total} has room for the
         * incoming record. Every candidate is consumed from the cache whether
         * it is evicted, active, changed or vanished, so quota-full records do
         * not repeatedly recheck the same active files; a later sweep refreshes
         * the cache. Foreign files were never cached, so they can neither
         * trigger nor satisfy quota eviction.
         */
        private long evictCachedLocked(long total, int incomingBytes) {
            java.util.Iterator<Candidate> iterator = rootState.evictable.iterator();
            int checked = 0;
            while (iterator.hasNext() && total + incomingBytes > settings.maxTotalBytes
                    && checked < MAX_CACHED_EVICTABLE) {
                Candidate candidate = iterator.next();
                checked++;
                iterator.remove();
                rootState.cacheDirty = true;
                rootState.cachedEvictableBytes =
                        Math.max(0L, rootState.cachedEvictableBytes - candidate.size);
                if (candidate.path.equals(file)) continue;
                if (isActive(candidate.path)) continue;
                if (deleteIfUnchanged(candidate))
                    total = Math.max(0L, total - candidate.size);
            }
            return total;
        }

        /**
         * Load evictable candidates persisted by an earlier sweep in another
         * sink or process. The file is only a cache: every candidate is
         * revalidated (unchanged size/mtime, inactive, positively identified)
         * before deletion, and a foreign or corrupt cache file is ignored.
         */
        private void loadPersistedEvictableLocked() {
            Path cachePath = root.resolve(EVICTABLE_NAME);
            try {
                if (Files.isSymbolicLink(cachePath)
                        || !Files.isRegularFile(cachePath, LinkOption.NOFOLLOW_LINKS)
                        || Files.size(cachePath) > 262144L) return;
                String text = new String(Files.readAllBytes(cachePath), StandardCharsets.UTF_8);
                String[] lines = text.split("\n", -1);
                if (lines.length == 0 || !EVICTABLE_MAGIC.equals(lines[0].trim())) return;
                for (int index = 1; index < lines.length
                        && rootState.evictable.size() < MAX_PERSISTED_EVICTABLE; index++) {
                    String[] fields = lines[index].trim().split("\t", -1);
                    if (fields.length != 3) continue;
                    Path candidatePath = resolveEvictablePath(fields[0]);
                    if (candidatePath == null) continue;
                    long size;
                    long mtime;
                    try {
                        size = Long.parseLong(fields[1]);
                        mtime = Long.parseLong(fields[2]);
                    } catch (NumberFormatException corrupt) {
                        continue;
                    }
                    if (size <= 0L || mtime < 0L) continue;
                    rootState.evictable.add(new Candidate(candidatePath, size, mtime, null));
                    rootState.cachedEvictableBytes += size;
                }
            } catch (IOException ignored) { }
        }

        private Path resolveEvictablePath(String relative) {
            String[] names = relative.split("/", -1);
            boolean shape;
            if (names.length == 2) shape = "cli".equals(names[0]) || "server".equals(names[0]);
            else if (names.length == 3)
                shape = "workers".equals(names[0]) && WORKER_ROLE.matcher(names[1]).matches();
            else shape = false;
            if (!shape || !LOG_FILE_NAME.matcher(names[names.length - 1]).matches()) return null;
            Path resolved = root;
            for (String name : names) resolved = resolved.resolve(name);
            return resolved.normalize();
        }

        /**
         * Persist the bounded evictable cache under the quota lock. A foreign
         * file at the cache path is never overwritten; the cache is an
         * optimisation only and the ledger remains authoritative.
         */
        private void persistEvictableLocked() {
            Path cachePath = root.resolve(EVICTABLE_NAME);
            Path temp = null;
            try {
                if (Files.exists(cachePath, LinkOption.NOFOLLOW_LINKS)
                        && (Files.isSymbolicLink(cachePath)
                                || !Files.isRegularFile(cachePath, LinkOption.NOFOLLOW_LINKS)
                                || !hasMagic(cachePath, EVICTABLE_MAGIC)))
                    return;
                StringBuilder content = new StringBuilder(EVICTABLE_MAGIC).append('\n');
                int persisted = 0;
                for (Candidate candidate : rootState.evictable) {
                    if (persisted >= MAX_PERSISTED_EVICTABLE) break;
                    Path relative;
                    try {
                        relative = root.relativize(candidate.path.toAbsolutePath().normalize());
                    } catch (IllegalArgumentException outside) {
                        continue;
                    }
                    StringBuilder relativeText = new StringBuilder();
                    for (Path name : relative) {
                        if (relativeText.length() > 0) relativeText.append('/');
                        relativeText.append(name.toString());
                    }
                    if (resolveEvictablePath(relativeText.toString()) == null) continue;
                    content.append(relativeText).append('\t').append(candidate.size)
                            .append('\t').append(candidate.mtimeMillis).append('\n');
                    persisted++;
                }
                temp = root.resolve(EVICTABLE_NAME + "." + UUID.randomUUID().toString() + ".tmp");
                createPrivateFile(temp);
                byte[] bytes = content.toString().getBytes(StandardCharsets.UTF_8);
                try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE,
                        LinkOption.NOFOLLOW_LINKS)) {
                    ByteBuffer buffer = ByteBuffer.wrap(bytes);
                    while (buffer.hasRemaining()) channel.write(buffer);
                }
                if (!Files.exists(cachePath, LinkOption.NOFOLLOW_LINKS)) {
                    try {
                        Files.createLink(cachePath, temp);
                    } catch (UnsupportedOperationException | java.nio.file.FileSystemException linkUnsupported) {
                        if (!Files.exists(cachePath, LinkOption.NOFOLLOW_LINKS))
                            Files.move(temp, cachePath);
                    }
                } else {
                    try {
                        Files.move(temp, cachePath, StandardCopyOption.ATOMIC_MOVE,
                                StandardCopyOption.REPLACE_EXISTING);
                    } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                        Files.move(temp, cachePath, StandardCopyOption.REPLACE_EXISTING);
                    }
                    temp = null;
                }
            } catch (IOException ignored) {
            } finally {
                if (temp != null) {
                    try { Files.deleteIfExists(temp); } catch (IOException ignored) { }
                }
            }
        }

        /** List only the known namespace directories; never walk the root. */
        private ScanResult scanNamespaceLocked() {
            boolean complete = true;
            int scannedEntries = 0;
            List<Path> directories = new ArrayList<Path>();
            directories.add(root.resolve("cli"));
            directories.add(root.resolve("server"));
            Path workers = root.resolve("workers");
            if (isNamespaceDirectory(workers)) {
                int roles = 0;
                try (DirectoryStream<Path> stream = Files.newDirectoryStream(workers)) {
                    for (Path role : stream) {
                        if (++scannedEntries > MAX_INVENTORY_ENTRIES
                                || roles >= MAX_WORKER_ROLE_DIRECTORIES) { complete = false; break; }
                        if (isNamespaceDirectory(role)
                                && WORKER_ROLE.matcher(role.getFileName().toString()).matches()) {
                            directories.add(role);
                            roles++;
                        }
                    }
                } catch (java.nio.file.NoSuchFileException vanished) {
                    // Directory removed concurrently; nothing to examine there.
                } catch (IOException listingFailure) {
                    complete = false;
                }
            }
            List<Path> entries = new ArrayList<Path>();
            for (Path directory : directories) {
                if (!complete && entries.size() >= MAX_INVENTORY_ENTRIES) break;
                if (!isNamespaceDirectory(directory)) continue;
                try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
                    for (Path entry : stream) {
                        if (++scannedEntries > MAX_INVENTORY_ENTRIES) { complete = false; break; }
                        entries.add(entry);
                    }
                } catch (java.nio.file.NoSuchFileException vanished) {
                    // Directory removed concurrently; nothing to examine there.
                } catch (IOException listingFailure) {
                    complete = false;
                }
            }
            long cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(settings.retentionDays);
            long totalBytes = 0L;
            long deletedBytes = 0L;
            List<Candidate> evictable = new ArrayList<Candidate>();
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (name.endsWith(".tmp")) {
                    deleteStaleTemp(entry);
                    continue;
                }
                if (!LOG_FILE_NAME.matcher(name).matches()) continue;
                BasicFileAttributes attributes;
                try {
                    attributes = Files.readAttributes(entry,
                            BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                } catch (IOException vanishedOrUnreadable) {
                    // A log-named entry that still exists but cannot be stated
                    // might be owned bytes we cannot account for: the sweep is
                    // incomplete rather than silently under-counting it.
                    if (Files.exists(entry, LinkOption.NOFOLLOW_LINKS)) complete = false;
                    continue;
                }
                if (!attributes.isRegularFile() || Files.isSymbolicLink(entry)) continue;
                if (attributes.size() == 0L) {
                    if (!entry.equals(file)) reclaimStaleOwnedUnidentified(entry, attributes);
                    continue;
                }
                if (!isPositivelyIdentified(root, entry)) {
                    if (!entry.equals(file))
                        deletedBytes += reclaimStaleOwnedUnidentified(entry, attributes);
                    continue;
                }
                Candidate candidate = new Candidate(entry, attributes.size(),
                        attributes.lastModifiedTime().toMillis(), attributes.fileKey());
                if (candidate.mtimeMillis < cutoff && !entry.equals(file) && !isActive(entry)
                        && deleteIfUnchanged(candidate)) {
                    deletedBytes += candidate.size;
                    continue;
                }
                totalBytes += candidate.size;
                if (!entry.equals(file)) evictable.add(candidate);
            }
            cleanupRootTempsBestEffort();
            return new ScanResult(complete, totalBytes, deletedBytes, evictable);
        }

        /**
         * Reclaim an empty or partial-first-record log (or rotation) only when
         * a stale ATT active marker for its stream proves ownership and its
         * lock is free. A file with no marker, a foreign marker, or a live
         * lock is left alone. Returns the deleted size, or 0 if not reclaimed.
         */
        private long reclaimStaleOwnedUnidentified(Path entry, BasicFileAttributes examined) {
            Path base = baseLogPath(entry);
            Path marker = activeMarkerFor(base);
            if (Files.isSymbolicLink(marker) || !hasActiveMagic(marker, base)) return 0L;
            if (isActive(base)) return 0L;
            try {
                BasicFileAttributes current = Files.readAttributes(entry,
                        BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!current.isRegularFile() || Files.isSymbolicLink(entry)
                        || current.size() != examined.size()
                        || current.lastModifiedTime().toMillis()
                                != examined.lastModifiedTime().toMillis())
                    return 0L;
                if (examined.fileKey() != null && !examined.fileKey().equals(current.fileKey()))
                    return 0L;
                if (current.size() > 0L && isPositivelyIdentified(root, entry)) return 0L;
                if (!Files.deleteIfExists(entry)) return 0L;
                if (base.equals(entry) || !Files.exists(base, LinkOption.NOFOLLOW_LINKS))
                    deleteStaleActiveMarker(base);
                return current.size();
            } catch (IOException failure) {
                return 0L;
            }
        }

        private Path baseLogPath(Path entry) {
            String name = entry.getFileName().toString();
            int rotation = name.lastIndexOf(".log.");
            if (rotation > 0 && name.substring(rotation + 5).matches("[0-9]{1,3}"))
                return entry.resolveSibling(name.substring(0, rotation + 4));
            return entry;
        }

        private void deleteStaleTemp(Path entry) {
            try {
                BasicFileAttributes attributes = Files.readAttributes(entry,
                        BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!attributes.isRegularFile() || Files.isSymbolicLink(entry)) return;
                if (System.currentTimeMillis() - attributes.lastModifiedTime().toMillis()
                        < STALE_TEMP_MILLIS) return;
                if (isAttTempFile(entry)) Files.deleteIfExists(entry);
            } catch (IOException ignored) { }
        }

        private void cleanupRootTempsBestEffort() {
            int examined = 0;
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(root)) {
                for (Path entry : stream) {
                    if (++examined > 512) break;
                    if (entry.getFileName().toString().endsWith(".tmp")) deleteStaleTemp(entry);
                }
            } catch (IOException ignored) { }
        }

        /**
         * Delete only if the path still denotes the examined file: same file key
         * (when the filesystem provides one), size and mtime, still a regular
         * non-symlink file, still positively identified. A stale active marker
         * belonging to the deleted log is removed with it; a foreign marker keeps
         * the log (isActive already treated it as active).
         */
        private boolean deleteIfUnchanged(Candidate candidate) {
            try {
                BasicFileAttributes attributes = Files.readAttributes(candidate.path,
                        BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!attributes.isRegularFile() || Files.isSymbolicLink(candidate.path)) return false;
                if (attributes.size() != candidate.size
                        || attributes.lastModifiedTime().toMillis() != candidate.mtimeMillis) return false;
                if (candidate.fileKey != null && !candidate.fileKey.equals(attributes.fileKey())) return false;
                if (!isPositivelyIdentified(root, candidate.path)) return false;
                boolean deleted = Files.deleteIfExists(candidate.path);
                if (deleted) deleteStaleActiveMarker(candidate.path);
                return deleted;
            } catch (IOException failure) {
                return false;
            }
        }

        private boolean isActive(Path logFile) {
            Path marker = activeMarkerFor(logFile);
            if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) return false;
            if (Files.isSymbolicLink(marker) || !hasActiveMagic(marker, logFile)) return true;
            try (FileChannel channel = FileChannel.open(marker, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    FileLock lock = channel.tryLock();
                    if (lock == null) return true;
                    lock.release();
                    return false;
                } catch (OverlappingFileLockException activeInProcess) { return true; }
            } catch (IOException unavailable) { return true; }
        }

        private void deleteStaleActiveMarker(Path logFile) {
            Path marker = activeMarkerFor(logFile);
            try {
                if (!Files.isSymbolicLink(marker) && hasActiveMagic(marker, logFile) && !isActive(logFile))
                    Files.deleteIfExists(marker);
            } catch (IOException ignored) { }
        }

        private Path activeMarkerFor(Path logFile) {
            return logFile.resolveSibling(logFile.getFileName().toString() + ".active");
        }

        private static Object fileKey(Path path) {
            try {
                return Files.readAttributes(path, BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS).fileKey();
            } catch (IOException unavailable) {
                return null;
            }
        }

        // ---- active marker ----

        /** @return true when a stale ATT marker was reclaimed for this stream. */
        private boolean acquireActiveMarker() throws IOException {
            boolean reclaimedStale = false;
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    createPrivateMagicFile(activeMarker,
                            ACTIVE_MAGIC + " " + stemOf(file.getFileName().toString()));
                } catch (java.nio.file.FileAlreadyExistsException exists) {
                    // Only a stale marker that positively identifies itself as ours
                    // and whose lock is free may be reclaimed. Anything else at this
                    // path (including a legacy empty marker) is left untouched and
                    // opening fails closed.
                    if (Files.isSymbolicLink(activeMarker) || !hasActiveMagic(activeMarker, file)
                            || isActive(file))
                        throw new IOException("Operational log stream is already active or its lock file is not an ATT marker");
                    Files.deleteIfExists(activeMarker);
                    reclaimedStale = true;
                    continue;
                }
                FileChannel channel = FileChannel.open(activeMarker, StandardOpenOption.WRITE,
                        LinkOption.NOFOLLOW_LINKS);
                try {
                    Object keyBeforeLock = fileKey(activeMarker);
                    FileLock lock = channel.tryLock();
                    if (lock == null) throw new IOException("Operational log stream is already active");
                    Object keyAfterLock = fileKey(activeMarker);
                    if (keyBeforeLock != null && keyAfterLock != null
                            && !keyBeforeLock.equals(keyAfterLock)) {
                        // The marker was reclaimed and replaced while we were
                        // acquiring it; the lock we hold is on a stale inode.
                        try { lock.release(); } catch (IOException ignored) { }
                        throw new IOException("Operational log stream is already active");
                    }
                    this.activeChannel = channel;
                    this.activeLock = lock;
                    return reclaimedStale;
                } catch (OverlappingFileLockException overlap) {
                    channel.close();
                    throw new IOException("Operational log stream is already active", overlap);
                } catch (IOException failure) {
                    channel.close();
                    throw failure;
                }
            }
            throw new IOException("Operational log stream is already active");
        }

        private void releaseActiveMarker(boolean deleteMarker) {
            try { if (activeLock != null) activeLock.release(); } catch (IOException ignored) { }
            try { if (activeChannel != null) activeChannel.close(); } catch (IOException ignored) { }
            activeLock = null;
            activeChannel = null;
            if (!deleteMarker) return;
            try {
                if (!Files.isSymbolicLink(activeMarker) && hasActiveMagic(activeMarker, file))
                    Files.deleteIfExists(activeMarker);
            } catch (IOException ignored) { }
        }

        private void warnRotationOnce() {
            if (!warnedRotation) {
                warnedRotation = true;
                System.err.println("ATT operational log rotation is blocked for " + component
                        + " by a file that is not an ATT log; it has been left untouched");
            }
        }

        @Override public synchronized void close() throws IOException {
            if (closed) return;
            closed = true;
            IOException failure = null;
            try { if (appendChannel != null) appendChannel.close(); }
            catch (IOException closeFailure) { failure = closeFailure; }
            appendChannel = null;
            // Remove an empty or partial-first-record file this stream owns so
            // zero-record and all-dropped sinks leave no unidentifiable stream
            // behind. If it cannot be removed, keep the active marker as
            // durable ownership proof so a later sweep can reclaim it.
            boolean ownedUnidentifiedRemains = false;
            try {
                if ((createdFile || ownedEmptyFile)
                        && Files.exists(file, LinkOption.NOFOLLOW_LINKS)
                        && !Files.isSymbolicLink(file)
                        && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                        && (ownedFileKey == null || ownedFileKey.equals(fileKey(file)))
                        && (Files.size(file) == 0L || !isPositivelyIdentified(root, file))) {
                    ownedUnidentifiedRemains = !Files.deleteIfExists(file);
                }
            } catch (IOException ignored) {
                ownedUnidentifiedRemains = createdFile || ownedEmptyFile;
            }
            releaseActiveMarker(!ownedUnidentifiedRemains);
            if (failure != null) throw failure;
        }
    }

    /** Coordinated aggregate-quota ledger state, persisted in the quota-lock file. */
    private static final class QuotaState {
        boolean known;
        long totalBytes = -1L;
        long lastReconcileMillis;
        long lastAttemptMillis;
        long bytesSinceReconcile;
        boolean dirty;
    }

    private static final class QuotaUnavailable extends Exception {
        private static final long serialVersionUID = 1L;
        final boolean retryable;
        QuotaUnavailable(String message, boolean retryable) {
            super(message);
            this.retryable = retryable;
        }
        QuotaUnavailable(String message, boolean retryable, Throwable cause) {
            super(message, cause);
            this.retryable = retryable;
        }
    }

    /**
     * Cross-process quota lock and ledger inside the dedicated root. The lock
     * file is created privately by ATT and carries a magic line plus a
     * checksummed ledger line (total owned bytes, last complete reconciliation,
     * last sweep attempt, bytes reserved since reconciliation). A pre-existing
     * file without the magic is foreign: it is never chmodded, written or
     * deleted, and records drop instead of being written against an unknown
     * total. A magic file with a missing, truncated or corrupt ledger line is
     * treated as unknown and rebuilt by a complete sweep under the lock, never
     * trusted as zero. Acquisition waits a bounded time for a contended lock;
     * past that bound the record drops and is counted.
     */
    private static final class QuotaLock implements Closeable {
        private static final Pattern STATE_LINE = Pattern.compile(
                "att-operational-quota/v1 totalBytes=(-?[0-9]+) lastReconcileMillis=([0-9]+)"
                + " lastAttemptMillis=([0-9]+) bytesSinceReconcile=([0-9]+) checksum=([0-9a-f]{16})");
        private final FileChannel channel;
        private final FileLock lock;
        private QuotaLock(FileChannel channel, FileLock lock) { this.channel = channel; this.lock = lock; }

        static QuotaLock acquire(Path root) throws IOException {
            long deadline = System.currentTimeMillis() + QUOTA_LOCK_WAIT_MILLIS;
            long sleepMillis = 5L;
            while (true) {
                try {
                    return tryAcquireOnce(root);
                } catch (QuotaUnavailable unavailable) {
                    long remaining = deadline - System.currentTimeMillis();
                    if (!unavailable.retryable || remaining <= 0L)
                        throw new IOException(unavailable.getMessage(), unavailable);
                    try {
                        Thread.sleep(Math.min(sleepMillis, remaining));
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Operational log quota lock wait interrupted; record dropped",
                                interrupted);
                    }
                    sleepMillis = Math.min(50L, sleepMillis * 2L);
                }
            }
        }

        private static QuotaLock tryAcquireOnce(Path root) throws QuotaUnavailable {
            Path lockPath = root.resolve(QUOTA_LOCK_NAME);
            try {
                if (!Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS)) {
                    try {
                        createPrivateMagicFile(lockPath, QUOTA_LOCK_MAGIC);
                    } catch (java.nio.file.FileAlreadyExistsException race) {
                        // Another process created it first; judged below.
                    }
                }
                if (Files.isSymbolicLink(lockPath)
                        || !Files.isRegularFile(lockPath, LinkOption.NOFOLLOW_LINKS)
                        || !hasMagic(lockPath, QUOTA_LOCK_MAGIC))
                    throw new QuotaUnavailable(
                            "Operational log quota lock is not an ATT lock file; record dropped", false);
                FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.READ,
                        StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                try {
                    FileLock lock = channel.tryLock();
                    if (lock == null) {
                        channel.close();
                        throw new QuotaUnavailable(
                                "Operational log quota lock is contended; record dropped", true);
                    }
                    return new QuotaLock(channel, lock);
                } catch (OverlappingFileLockException activeInProcess) {
                    channel.close();
                    throw new QuotaUnavailable(
                            "Operational log quota lock is contended; record dropped", true, activeInProcess);
                }
            } catch (QuotaUnavailable unavailable) {
                throw unavailable;
            } catch (IOException unavailable) {
                throw new QuotaUnavailable(
                        "Operational log quota lock is unavailable; record dropped", false, unavailable);
            }
        }

        QuotaState readState() throws IOException {
            long size = channel.size();
            int length = (int) Math.min(size, 8192L);
            ByteBuffer buffer = ByteBuffer.allocate(length);
            channel.position(0L);
            while (buffer.hasRemaining() && channel.read(buffer) >= 0) { }
            String text = new String(buffer.array(), 0, buffer.position(), StandardCharsets.UTF_8);
            String[] lines = text.split("\n", -1);
            if (lines.length == 0 || !QUOTA_LOCK_MAGIC.equals(lines[0].trim()))
                throw new IOException("Operational log quota lock is not an ATT lock file; record dropped");
            QuotaState state = new QuotaState();
            if (lines.length < 2) return state; // legacy magic-only lock: unknown
            Matcher matcher = STATE_LINE.matcher(lines[1].trim());
            if (!matcher.matches()) return state; // truncated/corrupt: unknown
            try {
                long total = Long.parseLong(matcher.group(1));
                long lastReconcile = Long.parseLong(matcher.group(2));
                long lastAttempt = Long.parseLong(matcher.group(3));
                long bytesSince = Long.parseLong(matcher.group(4));
                if (total < -1L || total > (1L << 60) || !checksum(total, lastReconcile, lastAttempt, bytesSince)
                        .equals(matcher.group(5)))
                    return state;
                state.totalBytes = total;
                state.known = total >= 0L;
                state.lastReconcileMillis = lastReconcile;
                state.lastAttemptMillis = lastAttempt;
                state.bytesSinceReconcile = bytesSince;
                return state;
            } catch (NumberFormatException corrupt) {
                return new QuotaState();
            }
        }

        void persist(QuotaState state) throws IOException {
            long total = state.known ? state.totalBytes : -1L;
            String line = String.format(Locale.ROOT,
                    "att-operational-quota/v1 totalBytes=%020d lastReconcileMillis=%020d"
                    + " lastAttemptMillis=%020d bytesSinceReconcile=%020d checksum=%s",
                    total, state.lastReconcileMillis, state.lastAttemptMillis,
                    state.bytesSinceReconcile,
                    checksum(total, state.lastReconcileMillis, state.lastAttemptMillis,
                            state.bytesSinceReconcile));
            byte[] bytes = (QUOTA_LOCK_MAGIC + "\n" + line + "\n").getBytes(StandardCharsets.UTF_8);
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            channel.position(0L);
            while (buffer.hasRemaining()) channel.write(buffer);
            channel.truncate(bytes.length);
            state.dirty = false;
        }

        private static String checksum(long total, long lastReconcile, long lastAttempt, long bytesSince) {
            java.util.zip.CRC32 crc = new java.util.zip.CRC32();
            byte[] bytes = (QUOTA_LOCK_MAGIC + "|" + total + "|" + lastReconcile + "|"
                    + lastAttempt + "|" + bytesSince).getBytes(StandardCharsets.UTF_8);
            crc.update(bytes, 0, bytes.length);
            return String.format(Locale.ROOT, "%016x", crc.getValue());
        }

        @Override public void close() {
            try { lock.release(); } catch (IOException ignored) { }
            try { channel.close(); } catch (IOException ignored) { }
        }
    }

    // ---- ATT-owned namespace, dedicated root and positive identification ----

    /**
     * Validate a configured log root without creating or modifying anything:
     * canonicalises symlinked ancestors, rejects a symlinked or non-directory
     * root itself, filesystem roots, the user's home directory and well-known
     * system directories. Returns the canonical root. Dedicated-root ownership
     * (owner marker / legacy adoption) is enforced by {@link #openFile} when the
     * root is actually used, so configuration validation stays read-only.
     */
    public static Path validateRoot(Path rawRoot) throws IOException {
        if (rawRoot == null) throw new IllegalArgumentException("An operational log root is required");
        Path normalized = rawRoot.toAbsolutePath().normalize();
        if (Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(normalized))
                throw new IllegalArgumentException("Operational log root must not be a symlink");
            if (!Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS))
                throw new IllegalArgumentException("Operational log root must be a directory");
        }
        Path canonical = canonicalFuturePath(normalized);
        if (canonical.getParent() == null)
            throw new IllegalArgumentException("Operational log root must be a dedicated directory, not a filesystem root");
        String home = System.getProperty("user.home");
        Path homePath = null;
        if (home != null && !home.trim().isEmpty()) {
            try { homePath = canonicalFuturePath(Paths.get(home)); }
            catch (IOException | IllegalArgumentException invalidHome) { homePath = null; }
        }
        if (homePath != null && canonical.equals(homePath))
            throw new IllegalArgumentException("Operational log root must be a dedicated directory, not the home directory");
        for (String system : SYSTEM_ROOTS) {
            if (canonical.equals(Paths.get(system)))
                throw new IllegalArgumentException("Operational log root must be a dedicated directory, not a system directory");
        }
        return canonical;
    }

    private static Path canonicalFuturePath(Path path) throws IOException {
        Path current = path.toAbsolutePath().normalize();
        ArrayDeque<Path> missing = new ArrayDeque<Path>();
        while (current != null && !Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
            if (current.getFileName() != null) missing.addFirst(current.getFileName());
            current = current.getParent();
        }
        if (current == null) return path.toAbsolutePath().normalize();
        if (!Files.isDirectory(current))
            throw new IllegalArgumentException("Operational log root parent must be a directory");
        // An existing final component that is a symlink is rejected by callers
        // before this point; symlinked ancestors resolve to their real location
        // so the namespace checks below apply to the directory actually used.
        Path resolved = current.toRealPath();
        for (Path component : missing) resolved = resolved.resolve(component);
        return resolved.normalize();
    }

    /**
     * The relative file must name exactly one ATT-owned stream:
     * {@code cli/<instance>.log}, {@code server/<instance>.log} or
     * {@code workers/<role>/<instance>.log}, matching the component. Anything
     * else (root-level files, other directories, traversal, other extensions)
     * is rejected before the filesystem is touched.
     */
    private static Path validateRelativeFile(String component, Path relativeFile) {
        if (relativeFile == null || relativeFile.isAbsolute())
            throw new IllegalArgumentException("Operational log files must be relative to the dedicated log root");
        Path relative = relativeFile.normalize();
        int names = relative.getNameCount();
        String first = names > 0 ? relative.getName(0).toString() : "";
        boolean shape;
        if ("cli".equals(component)) shape = names == 2 && "cli".equals(first);
        else if ("server".equals(component)) shape = names == 2 && "server".equals(first);
        else if ("worker".equals(component))
            shape = names == 3 && "workers".equals(first)
                    && WORKER_ROLE.matcher(relative.getName(1).toString()).matches();
        else shape = false;
        if (!shape || !LOG_FILE_NAME.matcher(relative.getFileName().toString()).matches()
                || stemOf(relative.getFileName().toString()).contains(".log"))
            throw new IllegalArgumentException("Operational log file must be cli/<instance>.log, "
                    + "server/<instance>.log or workers/<role>/<instance>.log for its component");
        return relative;
    }

    /**
     * Claim or verify the dedicated root. A missing root is created (private
     * permissions on directories ATT creates only); an empty existing root is
     * claimed by writing the owner marker without chmodding it; a root carrying
     * a valid owner marker is accepted as-is. A non-empty root without a marker
     * is adopted only if every entry is recognisably ATT-owned (the legacy
     * layout written before the marker existed); otherwise opening fails closed
     * and nothing under the root is created, modified or deleted.
     */
    private static void ensureDedicatedRoot(Path root) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            createMissingDirectories(root);
            createOwnerMarker(root);
            return;
        }
        if (Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Operational log root must be a non-symlink directory");
        Path marker = root.resolve(OWNER_MARKER_NAME);
        if (Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(marker) || !Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)
                    || !hasMagic(marker, OWNER_MAGIC))
                throw new IOException("Operational log root owner marker is not an ATT marker; refusing to use the root");
            return;
        }
        if (!isAdoptableLegacyRoot(root))
            throw new IOException("Operational log root must be a dedicated ATT directory "
                    + "(missing, empty, or previously created by ATT); refusing to use a shared directory");
        createOwnerMarker(root);
    }

    private static void createOwnerMarker(Path root) throws IOException {
        Path marker = root.resolve(OWNER_MARKER_NAME);
        try {
            createPrivateMagicFile(marker, OWNER_MAGIC);
        } catch (java.nio.file.FileAlreadyExistsException race) {
            // Another ATT process may be between creating the marker and writing
            // its magic; wait briefly (bounded) before judging it foreign.
            for (int attempt = 0; attempt < 50 && !hasMagic(marker, OWNER_MAGIC); attempt++) {
                try { Thread.sleep(10L); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (Files.isSymbolicLink(marker) || !hasMagic(marker, OWNER_MAGIC))
                throw new IOException("Operational log root owner marker is not an ATT marker; refusing to use the root");
        }
    }

    /** Bounded, read-only check that a marker-less root contains only ATT-owned entries. */
    private static boolean isAdoptableLegacyRoot(Path root) throws IOException {
        int[] budget = new int[] { MAX_INVENTORY_ENTRIES };
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(root)) {
            for (Path entry : stream) {
                if (--budget[0] < 0) return false;
                String name = entry.getFileName().toString();
                if (LEGACY_QUOTA_LOCK_NAME.equals(name) || QUOTA_LOCK_NAME.equals(name)
                        || EVICTABLE_NAME.equals(name)) {
                    if (Files.isSymbolicLink(entry)
                            || !Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) return false;
                    if (QUOTA_LOCK_NAME.equals(name) && !hasMagic(entry, QUOTA_LOCK_MAGIC)) return false;
                    if (EVICTABLE_NAME.equals(name) && !hasMagic(entry, EVICTABLE_MAGIC)) return false;
                } else if (isAttTempFile(entry)) {
                    // Leftover from a crashed atomic marker creation.
                    continue;
                } else if ("cli".equals(name) || "server".equals(name)) {
                    if (!isAdoptableNamespaceDirectory(root, entry, budget)) return false;
                } else if ("workers".equals(name)) {
                    if (!isNamespaceDirectory(entry)) return false;
                    try (DirectoryStream<Path> roles = Files.newDirectoryStream(entry)) {
                        for (Path role : roles) {
                            if (--budget[0] < 0) return false;
                            if (!WORKER_ROLE.matcher(role.getFileName().toString()).matches()
                                    || !isAdoptableNamespaceDirectory(root, role, budget)) return false;
                        }
                    }
                } else {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isAdoptableNamespaceDirectory(Path root, Path directory, int[] budget)
            throws IOException {
        if (!isNamespaceDirectory(directory)) return false;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            for (Path entry : stream) {
                if (--budget[0] < 0) return false;
                String name = entry.getFileName().toString();
                if (Files.isSymbolicLink(entry)
                        || !Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) return false;
                if (LOG_FILE_NAME.matcher(name).matches()) {
                    if (isPositivelyIdentified(root, entry)) continue;
                    // An empty log is adoptable only when its stream's active
                    // marker proves ATT ownership; a bare empty file is foreign.
                    String baseName = name;
                    int rotation = name.lastIndexOf(".log.");
                    if (rotation > 0 && name.substring(rotation + 5).matches("[0-9]{1,3}"))
                        baseName = name.substring(0, rotation + 4);
                    Path marker = directory.resolve(baseName + ".active");
                    if (Files.size(entry) != 0L || Files.isSymbolicLink(marker)
                            || !hasActiveMagic(marker, directory.resolve(baseName))) return false;
                } else if (isAttTempFile(entry)) {
                    continue;
                } else if (name.endsWith(".log.active")
                        && LOG_FILE_NAME.matcher(name.substring(0, name.length() - ".active".length())).matches()) {
                    if (!hasActiveMagic(entry, directory.resolve(
                            name.substring(0, name.length() - ".active".length())))) return false;
                } else {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isNamespaceDirectory(Path directory) {
        return Files.exists(directory, LinkOption.NOFOLLOW_LINKS)
                && !Files.isSymbolicLink(directory)
                && Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS);
    }

    /**
     * Create the namespace directories for one stream. Directories ATT creates
     * get private permissions; pre-existing directories keep their permissions
     * exactly. Symlinked or non-directory components are rejected.
     */
    private static void ensureNamespaceDirectories(Path root, Path relativeParent) throws IOException {
        Path cursor = root;
        for (Path part : relativeParent) {
            cursor = cursor.resolve(part);
            if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
                if (!isNamespaceDirectory(cursor))
                    throw new IOException("Operational log namespace directories must be non-symlink directories");
            } else {
                createPrivateDirectory(cursor);
            }
        }
    }

    /** Create each missing directory on the path; existing ancestors are untouched. */
    private static void createMissingDirectories(Path directory) throws IOException {
        ArrayDeque<Path> missing = new ArrayDeque<Path>();
        Path cursor = directory;
        while (cursor != null && !Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
            missing.addFirst(cursor);
            cursor = cursor.getParent();
        }
        if (cursor != null && !Files.isDirectory(cursor))
            throw new IOException("Operational log root parent is not a directory");
        for (Path create : missing) {
            if (Files.exists(create, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(create)
                        || !Files.isDirectory(create, LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("Operational log root must be a non-symlink directory");
            } else {
                createPrivateDirectory(create);
            }
        }
    }

    private static void createPrivateDirectory(Path directory) throws IOException {
        try {
            Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(EnumSetPermissions.DIRECTORY));
        } catch (UnsupportedOperationException nonPosix) {
            try { Files.createDirectory(directory); }
            catch (java.nio.file.FileAlreadyExistsException race) {
                if (!isNamespaceDirectory(directory))
                    throw new IOException("Operational log directory must be a non-symlink directory");
                return;
            }
        } catch (java.nio.file.FileAlreadyExistsException race) {
            if (!isNamespaceDirectory(directory))
                throw new IOException("Operational log directory must be a non-symlink directory");
            return; // created by someone else; never chmod a pre-existing directory
        }
        // Only reached for a directory this call created. On POSIX the attribute
        // already applied; this also covers filesystems that ignored it.
        try { Files.setPosixFilePermissions(directory, EnumSetPermissions.DIRECTORY); }
        catch (UnsupportedOperationException ignored) { }
    }

    /** Create-new a private file. Throws FileAlreadyExistsException if present. */
    private static void createPrivateFile(Path file) throws IOException {
        try {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(EnumSetPermissions.FILE));
        } catch (UnsupportedOperationException nonPosix) {
            Files.createFile(file);
        }
        try { Files.setPosixFilePermissions(file, EnumSetPermissions.FILE); }
        catch (UnsupportedOperationException ignored) { }
    }

    /**
     * Create-new a private magic file atomically: the magic is written to a
     * private temp file in the same directory and hard-linked into place
     * without replacing anything, so a crash can never leave an empty or truncated
     * marker/lock file at the real path. A leftover temp file is recognisable
     * by name and magic ({@link #isAttTempFile}) and reclaimed when stale.
     * Throws FileAlreadyExistsException if the target is present.
     */
    private static void createPrivateMagicFile(Path file, String magic) throws IOException {
        Path parent = file.getParent();
        if (parent == null) parent = Paths.get(".");
        for (int attempt = 0; attempt < 3; attempt++) {
            Path temp = parent.resolve(file.getFileName().toString() + "."
                    + UUID.randomUUID().toString() + ".tmp");
            try {
                createPrivateFile(temp);
                byte[] bytes = (magic + "\n").getBytes(StandardCharsets.UTF_8);
                try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE,
                        LinkOption.NOFOLLOW_LINKS)) {
                    ByteBuffer buffer = ByteBuffer.wrap(bytes);
                    while (buffer.hasRemaining()) channel.write(buffer);
                }
                // Hard-link into place: atomic and create-new. Files.move
                // with ATOMIC_MOVE would replace an existing marker/lock on
                // POSIX, silently breaking stream and quota-lock ownership.
                try {
                    Files.createLink(file, temp);
                } catch (UnsupportedOperationException | java.nio.file.FileSystemException linkUnsupported) {
                    if (Files.exists(file, LinkOption.NOFOLLOW_LINKS))
                        throw new java.nio.file.FileAlreadyExistsException(file.toString());
                    Files.move(temp, file);
                    return;
                }
                try { Files.deleteIfExists(temp); } catch (IOException ignored) { }
                return;
            } catch (java.nio.file.FileAlreadyExistsException exists) {
                try { Files.deleteIfExists(temp); } catch (IOException ignored) { }
                throw exists;
            } catch (java.nio.file.NoSuchFileException tempReclaimed) {
                // A stale-temp sweep removed our temp before linking; retry
                // with a fresh temp name.
                try { Files.deleteIfExists(temp); } catch (IOException ignored) { }
                if (attempt == 2) throw tempReclaimed;
            } catch (IOException failure) {
                try { Files.deleteIfExists(temp); } catch (IOException ignored) { }
                throw failure;
            }
        }
    }

    /**
     * True only for a regular non-symlink temp file whose name and magic line
     * both identify it as an ATT atomic-creation leftover.
     */
    private static boolean isAttTempFile(Path entry) {
        String name = entry.getFileName().toString();
        if (!name.endsWith(".tmp")) return false;
        if (name.startsWith(OWNER_MARKER_NAME + ".")) return hasMagic(entry, OWNER_MAGIC);
        if (name.startsWith(QUOTA_LOCK_NAME + ".")) return hasMagic(entry, QUOTA_LOCK_MAGIC);
        if (name.startsWith(EVICTABLE_NAME + ".")) return hasMagic(entry, EVICTABLE_MAGIC);
        int active = name.indexOf(".log.active.");
        if (active > 0)
            return hasActiveMagic(entry, entry.resolveSibling(name.substring(0, active) + ".log"));
        return false;
    }

    private static boolean hasActiveMagic(Path marker, Path logFile) {
        String firstLine = readFirstLine(marker, 256);
        return firstLine != null && firstLine.equals(
                ACTIVE_MAGIC + " " + stemOf(logFile.getFileName().toString()));
    }

    /** Bounded first-line magic check; never follows symlinks. */
    private static boolean hasMagic(Path file, String magic) {
        String firstLine = readFirstLine(file, 256);
        return firstLine != null && (firstLine.equals(magic) || firstLine.startsWith(magic + " "));
    }

    private static String readFirstLine(Path file, int maxBytes) {
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
            return null;
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ,
                LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer buffer = ByteBuffer.allocate(maxBytes);
            while (buffer.hasRemaining() && channel.read(buffer) >= 0) { }
            int read = buffer.position();
            if (read <= 0) return null;
            String text = new String(buffer.array(), 0, read, StandardCharsets.UTF_8);
            int newline = text.indexOf('\n');
            String line = newline >= 0 ? text.substring(0, newline) : text;
            return line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
        } catch (IOException unreadable) {
            return null;
        }
    }

    private static String stemOf(String logFileName) {
        int logIndex = logFileName.indexOf(".log");
        return logIndex > 0 ? logFileName.substring(0, logIndex) : logFileName;
    }

    /**
     * Positive identification: the path must be inside the ATT namespace and the
     * file's first record must be an ATT operational record whose component
     * matches the namespace directory and whose instanceId matches the file name.
     * Name or location alone is never enough to delete, move or append to a file.
     */
    private static boolean isPositivelyIdentified(Path root, Path candidate) {
        Path relative;
        try { relative = root.relativize(candidate.toAbsolutePath().normalize()); }
        catch (IllegalArgumentException outside) { return false; }
        int names = relative.getNameCount();
        String first = names > 0 ? relative.getName(0).toString() : "";
        String expectedComponent;
        if (names == 2 && "cli".equals(first)) expectedComponent = "cli";
        else if (names == 2 && "server".equals(first)) expectedComponent = "server";
        else if (names == 3 && "workers".equals(first)
                && WORKER_ROLE.matcher(relative.getName(1).toString()).matches())
            expectedComponent = "worker";
        else return false;
        String name = relative.getFileName().toString();
        if (!LOG_FILE_NAME.matcher(name).matches()) return false;
        Path cursor = root;
        for (int index = 0; index < names - 1; index++) {
            cursor = cursor.resolve(relative.getName(index));
            if (!isNamespaceDirectory(cursor)) return false;
        }
        if (Files.isSymbolicLink(candidate)
                || !Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) return false;
        String firstLine = readFirstLine(candidate, 1024);
        if (firstLine == null) return false;
        Matcher matcher = FIRST_RECORD.matcher(firstLine);
        return matcher.matches()
                && expectedComponent.equals(matcher.group(1))
                && stemOf(name).equals(matcher.group(2));
    }

    private static final class EnumSetPermissions {
        static final Set<PosixFilePermission> DIRECTORY = Collections.unmodifiableSet(new java.util.HashSet<PosixFilePermission>(Arrays.asList(
                PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE)));
        static final Set<PosixFilePermission> FILE = Collections.unmodifiableSet(new java.util.HashSet<PosixFilePermission>(Arrays.asList(
                PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)));
    }

    public static Path rootFromEnvironment(Path defaultRoot) {
        String configured = firstNonBlank(System.getProperty("att.log.root"), System.getenv("ATT_LOG_ROOT"));
        return configured == null ? defaultRoot.toAbsolutePath().normalize() : Paths.get(configured).toAbsolutePath().normalize();
    }

    public static java.util.logging.Level parseLevel(String raw) {
        String value = raw == null || raw.trim().isEmpty() ? "INFO" : raw.trim().toUpperCase(Locale.ROOT);
        if ("ERROR".equals(value) || "SEVERE".equals(value)) return java.util.logging.Level.SEVERE;
        if ("WARN".equals(value) || "WARNING".equals(value)) return java.util.logging.Level.WARNING;
        if ("INFO".equals(value)) return java.util.logging.Level.INFO;
        if ("DEBUG".equals(value) || "FINE".equals(value)) return java.util.logging.Level.FINE;
        throw new IllegalArgumentException("logging.level must be ERROR, WARN, INFO, or DEBUG");
    }

    private static String levelName(java.util.logging.Level level) {
        if (level.intValue() >= java.util.logging.Level.SEVERE.intValue()) return "ERROR";
        if (level.intValue() >= java.util.logging.Level.WARNING.intValue()) return "WARN";
        if (level.intValue() >= java.util.logging.Level.INFO.intValue()) return "INFO";
        return "DEBUG";
    }

    private static String exceptionText(Throwable error, Collection<String> secrets) {
        return SafeExceptionRenderer.boundedStackTrace(error,secrets,MAX_EXCEPTION_CHARS,MAX_EXCEPTION_LINES);
    }

    private static String quote(String value) {
        StringBuilder result = new StringBuilder("\"");
        for (int index = 0; index < value.length(); index++) {
            char ch = value.charAt(index);
            if (ch == '\\' || ch == '"') result.append('\\').append(ch);
            else if (ch == '\n') result.append("\\n");
            else if (ch == '\r') result.append("\\r");
            else if (ch == '\t') result.append("\\t");
            else if (Character.isISOControl(ch)) result.append('?');
            else result.append(ch);
        }
        return result.append('"').toString();
    }

    private static String safeText(String value, int maxChars) {
        if (value == null) return null;
        StringBuilder result = new StringBuilder(Math.min(value.length(), maxChars));
        for (int index = 0; index < value.length() && result.length() < maxChars; index++) {
            char ch = value.charAt(index);
            result.append(Character.isISOControl(ch) ? ' ' : ch);
        }
        if (value.length() > maxChars && result.length() >= 3) result.replace(result.length() - 3, result.length(), "...");
        return result.toString();
    }

    private static String safeField(String key, String value, Collection<String> secrets) {
        return safeField(key, value, secrets, null);
    }

    private static String safeField(String key, String value, Collection<String> secrets,
                                    java.util.Set<String> truncatedFields) {
        if (SecretProtection.sensitiveName(key)) return SecretProtection.REDACTED;
        String safe = safeDiagnosticText(SecretProtection.text(value, secrets));
        int limit = fieldLimit(key);
        if (safe.length() > limit && truncatedFields != null) truncatedFields.add(key);
        // Keep line breaks (quote() escapes them, so the record stays one
        // physical line): flattening them would destroy relayed stack traces
        // and multi-line diagnostic detail.
        StringBuilder result = new StringBuilder(Math.min(safe.length(), limit));
        for (int index = 0; index < safe.length() && result.length() < limit; index++) {
            char ch = safe.charAt(index);
            result.append(Character.isISOControl(ch) && ch != '\n' && ch != '\t' ? ' ' : ch);
        }
        if (safe.length() > limit && result.length() >= 3)
            result.replace(result.length() - 3, result.length(), "...");
        return result.toString();
    }

    /**
     * Per-field bounds. The generic 200-char limit is right for IDs and codes, but
     * it silently destroyed diagnostic detail and relayed Worker exceptions, so
     * known long-text fields get explicit larger bounds; the whole record is
     * still capped and any cut is named in {@code truncatedFields}.
     */
    private static int fieldLimit(String key) {
        if ("exception".equals(key)) return MAX_EXCEPTION_CHARS;
        if ("message".equals(key)) return MAX_MESSAGE_CHARS;
        if ("output".equals(key)) return MAX_OUTPUT_CHARS;
        if ("detail".equals(key) || "summary".equals(key) || "suggestion".equals(key))
            return MAX_DIAGNOSTIC_CHARS;
        if ("sourceFile".equals(key) || "file".equals(key) || "field".equals(key)
                || "template".equals(key) || "action".equals(key) || "sheet".equals(key))
            return MAX_LOCATION_CHARS;
        return 200;
    }

    private static boolean isEssential(String key) {
        return "timestamp".equals(key) || "level".equals(key) || "component".equals(key)
                || "operation".equals(key) || "instanceId".equals(key) || "message".equals(key)
                || "truncated".equals(key) || "truncatedFields".equals(key);
    }

    private static void applyTruncation(Map<String, String> values, java.util.Set<String> truncatedFields) {
        if (truncatedFields.isEmpty()) {
            values.remove("truncated");
            values.remove("truncatedFields");
            return;
        }
        values.put("truncated", "true");
        StringBuilder joined = new StringBuilder();
        for (String key : truncatedFields) {
            if (joined.length() > 0) joined.append(',');
            joined.append(key);
            if (joined.length() > 200) break;
        }
        values.put("truncatedFields", safeText(joined.toString(), 200));
    }

    private static String render(Map<String, String> values) {
        StringBuilder record = new StringBuilder();
        for (Map.Entry<String, String> item : values.entrySet()) {
            if (record.length() > 0) record.append(' ');
            record.append(item.getKey()).append('=').append(quote(item.getValue()));
        }
        return record.toString();
    }

    private static int utf8Length(String value) {
        return value.getBytes(StandardCharsets.UTF_8).length;
    }

    private static boolean isRelayReserved(String key) {
        return "timestamp".equals(key) || "level".equals(key) || "component".equals(key)
                || "operation".equals(key) || "instanceId".equals(key) || "pid".equals(key)
                || "workerRole".equals(key) || "workerInstanceId".equals(key)
                || "message".equals(key) || "exception".equals(key)
                || "source".equals(key) || "structured".equals(key)
                || "correlationScope".equals(key) || "correlationMismatch".equals(key)
                || "assignedJobId".equals(key) || "assignedRequestId".equals(key)
                || "workerTimestamp".equals(key) || "workerPid".equals(key)
                || "reportedInstanceId".equals(key) || "reportedWorkerRole".equals(key)
                || "truncated".equals(key) || "truncatedFields".equals(key);
    }

    private static String provenanceText(Map<String, ?> provenance, String key) {
        if (provenance == null) return null;
        Object value = provenance.get(key);
        if (value == null) return null;
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    private static java.util.logging.Level relayLevel(String value) {
        if (value == null) return null;
        String level = value.trim().toUpperCase(Locale.ROOT);
        if ("ERROR".equals(level) || "SEVERE".equals(level)) return java.util.logging.Level.SEVERE;
        if ("WARN".equals(level) || "WARNING".equals(level)) return java.util.logging.Level.WARNING;
        if ("INFO".equals(level)) return java.util.logging.Level.INFO;
        if ("DEBUG".equals(level) || "FINE".equals(level)) return java.util.logging.Level.FINE;
        return null;
    }

    /**
     * Strict parser for the record format {@link #render} produces: space-separated
     * {@code key="quoted"} (or bare-token) pairs consuming the whole line, with no
     * duplicate keys. Anything else is unstructured stderr, never partially relayed.
     */
    private static Map<String, String> parseRecord(String line) {
        if (line == null || line.length() > MAX_RELAY_LINE_CHARS || !line.startsWith("timestamp="))
            return null;
        Map<String, String> values = new LinkedHashMap<String, String>();
        int index = 0;
        while (index < line.length()) {
            int equals = line.indexOf('=', index);
            if (equals <= index) return null;
            String key = line.substring(index, equals);
            if (safeKey(key) == null || values.containsKey(key)) return null;
            index = equals + 1;
            if (index >= line.length()) return null;
            String value;
            if (line.charAt(index) == '"') {
                index++;
                StringBuilder parsed = new StringBuilder();
                boolean closed = false;
                while (index < line.length()) {
                    char ch = line.charAt(index++);
                    if (ch == '"') { closed = true; break; }
                    if (ch == '\\') {
                        if (index >= line.length()) return null;
                        char escaped = line.charAt(index++);
                        if (escaped == '\\') parsed.append('\\');
                        else if (escaped == '"') parsed.append('"');
                        else if (escaped == 'n') parsed.append('\n');
                        else if (escaped == 'r') parsed.append('\r');
                        else if (escaped == 't') parsed.append('\t');
                        else return null;
                    } else if (Character.isISOControl(ch)) return null;
                    else parsed.append(ch);
                }
                if (!closed) return null;
                value = parsed.toString();
            } else {
                int end = line.indexOf(' ', index);
                if (end < 0) end = line.length();
                value = line.substring(index, end);
                if (value.isEmpty() || value.indexOf('"') >= 0 || value.indexOf('=') >= 0) return null;
                index = end;
            }
            values.put(key, value);
            if (values.size() > MAX_RELAY_FIELDS) return null;
            if (index < line.length()) {
                if (line.charAt(index) != ' ') return null;
                index++;
                if (index >= line.length()) return null;
            }
        }
        return values;
    }

    private static String safeDiagnosticText(String value) {
        return att.server.api.internal.DiagnosticSanitizer.redactAbsolutePaths(value);
    }

    private static String safeKey(String key) {
        return key != null && key.matches("[A-Za-z][A-Za-z0-9_.-]{0,39}") ? key : null;
    }

    private static String processId() {
        String value = java.lang.management.ManagementFactory.getRuntimeMXBean().getName();
        int at = value.indexOf('@');
        String pid = at < 0 ? value : value.substring(0, at);
        return pid.matches("[0-9]{1,20}") ? pid : "unknown";
    }

    private static String firstNonBlank(String first, String second, String third) {
        if (first != null && !first.trim().isEmpty()) return first.trim();
        if (second != null && !second.trim().isEmpty()) return second.trim();
        return third == null || third.trim().isEmpty() ? "INFO" : third.trim();
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.trim().isEmpty()) return first.trim();
        return second == null || second.trim().isEmpty() ? null : second.trim();
    }

    private static long longSetting(String property, String environment, long fallback) {
        String raw = firstNonBlank(System.getProperty(property), System.getenv(environment));
        if (raw == null) return fallback;
        try { return Long.parseLong(raw); }
        catch (NumberFormatException invalid) { throw new IllegalArgumentException(property + " must be an integer"); }
    }

    private static int intSetting(String property, String environment, int fallback) {
        String raw = firstNonBlank(System.getProperty(property), System.getenv(environment));
        if (raw == null) return fallback;
        try { return Integer.parseInt(raw); }
        catch (NumberFormatException invalid) { throw new IllegalArgumentException(property + " must be an integer"); }
    }
}
