package att.logging;

import att.security.SecretProtection;

import java.io.Closeable;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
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
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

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
    private static final int QUEUE_CAPACITY = 256;
    private static final ThreadLocal<Map<String, String>> CONTEXT = new ThreadLocal<Map<String, String>>();
    private static final Map<String, Object> ROOT_LOCKS = Collections.synchronizedMap(new LinkedHashMap<String, Object>());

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

    /** Open a file sink with process identity repeated in every record. */
    public static Sink openFile(String component, String instanceId, Path root, Path relativeFile, Settings settings,
                                String role,String productVersion,String gitCommit) throws IOException {
        if (root == null || relativeFile == null) throw new IllegalArgumentException("An operational log root and relative file are required");
        Settings policy = settings == null ? Settings.defaults() : settings;
        FileOutput output = new FileOutput(root, relativeFile, policy);
        return new Sink(component, instanceId, policy.level, output,role,productVersion,gitCommit);
    }

    /** Worker output goes to stderr so the Server can capture early JVM and WorkerMain output. */
    public static Sink openStderr(String component, String instanceId, String role, String productVersion,
                                  String gitCommit, String level) {
        java.util.logging.Level threshold = parseLevel(level);
        return new Sink(component, instanceId, threshold, new StreamOutput(System.err), role, productVersion, gitCommit);
    }

    public static final class Sink implements AutoCloseable {
        private final Logger logger;
        private final QueueHandler handler;
        private final Thread writer;
        private final AtomicLong dropped = new AtomicLong();
        private final String component;
        private final String instanceId;
        private final String processId;
        private final String role;
        private final String productVersion;
        private final String gitCommit;
        private volatile boolean closed;

        private Sink(String component, String instanceId, java.util.logging.Level threshold, Output output) {
            this(component, instanceId, threshold, output, null, null, null);
        }

        private Sink(String component, String instanceId, java.util.logging.Level threshold, Output output,
                     String role, String productVersion, String gitCommit) {
            this.component = safeText(component, 64);
            this.instanceId = safeText(instanceId == null ? UUID.randomUUID().toString() : instanceId, 80);
            this.processId = processId();
            this.role = safeText(role, 32);
            this.productVersion = safeText(productVersion, 32);
            this.gitCommit = safeText(gitCommit, 80);
            this.logger = Logger.getLogger("att.operational." + this.component + "." + UUID.randomUUID().toString());
            this.logger.setUseParentHandlers(false);
            this.logger.setLevel(java.util.logging.Level.ALL);
            this.handler = new QueueHandler(output, threshold, dropped, this.component);
            this.handler.setLevel(java.util.logging.Level.ALL);
            this.logger.addHandler(handler);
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
            if (closed || level == null || !handler.accepts(level)) return;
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
                values.put(item.getKey(), safeField(item.getKey(), item.getValue(), secrets));
            if (fields != null) for (Map.Entry<String, ?> item : fields.entrySet()) {
                String key = safeKey(item.getKey());
                if (key != null && item.getValue() != null) values.put(key, safeField(key, String.valueOf(item.getValue()), secrets));
            }
            String safeMessage = safeDiagnosticText(SecretProtection.text(message == null ? "" : message, secrets));
            values.put("message", safeText(safeMessage, MAX_MESSAGE_CHARS));
            if (failure != null) values.put("exception", safeText(exceptionText(failure, secrets), MAX_EXCEPTION_CHARS));
            long previousDrops = dropped.getAndSet(0L);
            if (previousDrops > 0L) values.put("droppedBefore", String.valueOf(previousDrops));
            StringBuilder record = new StringBuilder();
            for (Map.Entry<String, String> item : values.entrySet()) {
                if (record.length() > 0) record.append(' ');
                record.append(item.getKey()).append('=').append(quote(item.getValue()));
            }
            String line = record.toString();
            if (line.length() > MAX_RECORD_CHARS) line = line.substring(0, MAX_RECORD_CHARS - 32) + " truncated=true";
            logger.log(level, line);
        }

        public long droppedRecords() { return dropped.get(); }

        @Override public void close() {
            if (closed) return;
            closed = true;
            long remaining = dropped.getAndSet(0L);
            if (remaining > 0L) handler.enqueue("timestamp=" + quote(Instant.now().toString())
                    + " level=WARNING component=" + quote(component) + " operation=LOG_QUEUE_DROPPED"
                    + " instanceId=" + quote(instanceId) + " droppedRecords=" + remaining);
            logger.removeHandler(handler);
            handler.finish();
            try { writer.join(3000L); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        }
    }

    private interface Output extends Closeable { void write(String line) throws IOException; }

    private static final class StreamOutput implements Output {
        private final PrintStream stream;
        StreamOutput(PrintStream stream) { this.stream = stream; }
        @Override public synchronized void write(String line) throws IOException {
            stream.println(line); stream.flush();
            if (stream.checkError()) throw new IOException("Operational stderr sink is unavailable");
        }
        @Override public void close() { }
    }

    private static final class QueueHandler extends Handler implements Runnable {
        private final ArrayBlockingQueue<String> queue = new ArrayBlockingQueue<String>(QUEUE_CAPACITY);
        private final Output output;
        private final java.util.logging.Level threshold;
        private final AtomicLong dropped;
        private final String component;
        private volatile boolean finishing;
        private volatile boolean warned;
        QueueHandler(Output output, java.util.logging.Level threshold, AtomicLong dropped, String component) {
            this.output = output; this.threshold = threshold; this.dropped = dropped; this.component = component;
        }
        boolean accepts(java.util.logging.Level level) { return level.intValue() >= threshold.intValue(); }
        @Override public void publish(LogRecord record) {
            if (record == null || !isLoggable(record) || finishing) return;
            if (!queue.offer(record.getMessage())) dropped.incrementAndGet();
        }
        void enqueue(String line) { if (!queue.offer(line)) dropped.incrementAndGet(); }
        @Override public void flush() { }
        @Override public void close() { finish(); }
        void finish() { finishing = true; }
        @Override public void run() {
            try {
                while (!finishing || !queue.isEmpty()) {
                    String line = queue.poll(100L, TimeUnit.MILLISECONDS);
                    if (line == null) continue;
                    try { output.write(line); }
                    catch (IOException failure) {
                        dropped.incrementAndGet();
                        if (!warned) {
                            warned = true;
                            System.err.println("ATT operational log sink unavailable for " + component + "; records are being dropped safely");
                        }
                    }
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                try { output.close(); } catch (IOException ignored) { }
            }
        }
    }

    private static final class FileOutput implements Output {
        private final Path root;
        private final Path file;
        private final Path activeMarker;
        private final Settings settings;
        private final FileChannel activeChannel;
        private final FileLock activeLock;
        private final Object rootLock;
        private boolean closed;

        FileOutput(Path rawRoot, Path relativeFile, Settings settings) throws IOException {
            this.settings = settings;
            this.root = rawRoot.toAbsolutePath().normalize();
            if (relativeFile.isAbsolute()) throw new IllegalArgumentException("Operational log files must be relative to the protected log root");
            this.file = root.resolve(relativeFile).normalize();
            if (!file.startsWith(root) || file.equals(root)) throw new IllegalArgumentException("Operational log file escapes its log root");
            createPrivateDirectories(root);
            rejectSymlinks(root, file.getParent());
            createPrivateDirectories(file.getParent());
            if (Files.exists(file, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(file))
                throw new IOException("Operational log files must not be symlinks");
            this.activeMarker = file.resolveSibling(file.getFileName().toString() + ".active");
            if (Files.exists(activeMarker, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(activeMarker))
                throw new IOException("Operational log lock files must not be symlinks");
            FileChannel openedChannel = FileChannel.open(activeMarker, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            FileLock openedLock;
            try {
                privateFile(activeMarker);
                openedLock = openedChannel.tryLock();
                if (openedLock == null) throw new IOException("Operational log stream is already active");
            } catch (OverlappingFileLockException overlap) {
                openedChannel.close();
                throw new IOException("Operational log stream is already active", overlap);
            } catch (IOException failure) {
                openedChannel.close();
                throw failure;
            }
            this.activeChannel = openedChannel;
            this.activeLock = openedLock;
            String lockKey = root.toString();
            synchronized (ROOT_LOCKS) {
                Object existing = ROOT_LOCKS.get(lockKey);
                if (existing == null) { existing = new Object(); ROOT_LOCKS.put(lockKey, existing); }
                this.rootLock = existing;
            }
        }

        @Override public void write(String line) throws IOException {
            if (closed) return;
            byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
            if (bytes.length > settings.maxFileBytes) {
                int limit = (int) Math.max(128L, Math.min((long) MAX_RECORD_CHARS, settings.maxFileBytes / 4L));
                String shortened = line.substring(0, Math.min(line.length(), limit)) + " truncated=true";
                bytes = (shortened + "\n").getBytes(StandardCharsets.UTF_8);
                if (bytes.length > settings.maxFileBytes) throw new IOException("Operational log record exceeds file limit");
            }
            synchronized (rootLock) {
                Path lockPath = root.resolve(".operational-quota.lock");
                try (FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                        LinkOption.NOFOLLOW_LINKS)) {
                    privateFile(lockPath);
                    try (FileLock ignored = channel.lock()) {
                        cleanupExpired();
                        rotateIfNeeded(bytes.length);
                        ensureAggregateCapacity(bytes.length);
                        try (FileChannel target = FileChannel.open(file, StandardOpenOption.CREATE,
                                StandardOpenOption.WRITE, StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS)) {
                            privateFile(file);
                            java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(bytes);
                            while (buffer.hasRemaining()) target.write(buffer);
                        }
                    }
                }
            }
        }

        private void rotateIfNeeded(int incomingBytes) throws IOException {
            long current = Files.exists(file, LinkOption.NOFOLLOW_LINKS) ? Files.size(file) : 0L;
            if (current + incomingBytes <= settings.maxFileBytes) return;
            for (int index = settings.fileCount - 1; index >= 1; index--) {
                Path from = index == 1 ? file : rotated(index - 1);
                Path to = rotated(index);
                Files.deleteIfExists(to);
                if (Files.exists(from, LinkOption.NOFOLLOW_LINKS)) move(from, to);
            }
            Files.deleteIfExists(file);
        }

        private void cleanupExpired() throws IOException {
            long cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(settings.retentionDays);
            for (Path candidate : inventory()) {
                if (Files.getLastModifiedTime(candidate, LinkOption.NOFOLLOW_LINKS).toMillis() < cutoff
                        && !isActive(candidate)) Files.deleteIfExists(candidate);
            }
        }

        private void ensureAggregateCapacity(long incomingBytes) throws IOException {
            List<Path> files = inventory();
            long total = 0L;
            for (Path candidate : files) {
                long size = Files.size(candidate);
                total = size > Long.MAX_VALUE - total ? Long.MAX_VALUE : total + size;
            }
            if (total + incomingBytes <= settings.maxTotalBytes) return;
            List<Path> old = new ArrayList<Path>(files);
            Collections.sort(old, new Comparator<Path>() {
                @Override public int compare(Path left, Path right) {
                    try { return Long.compare(Files.getLastModifiedTime(left, LinkOption.NOFOLLOW_LINKS).toMillis(),
                            Files.getLastModifiedTime(right, LinkOption.NOFOLLOW_LINKS).toMillis()); }
                    catch (IOException failure) { return left.toString().compareTo(right.toString()); }
                }
            });
            for (Path candidate : old) {
                if (candidate.equals(file) || isActive(candidate)) continue;
                long size = Files.size(candidate);
                Files.deleteIfExists(candidate);
                total -= size;
                if (total + incomingBytes <= settings.maxTotalBytes) return;
            }
            throw new IOException("Operational log aggregate quota is full");
        }

        private List<Path> inventory() throws IOException {
            final List<Path> result = new ArrayList<Path>();
            try (java.util.stream.Stream<Path> stream = Files.walk(root)) {
                stream.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                        .filter(path -> isLogFile(path.getFileName().toString()))
                        .limit(20001L).forEach(result::add);
            }
            if (result.size() > 20000) throw new IOException("Operational log inventory exceeds its bound");
            return result;
        }

        private boolean isActive(Path logFile) {
            Path marker = activeMarkerFor(logFile);
            if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) return false;
            try (FileChannel channel = FileChannel.open(marker, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    FileLock lock = channel.tryLock();
                    if (lock == null) return true;
                    lock.release();
                    Files.deleteIfExists(marker);
                    return false;
                } catch (OverlappingFileLockException activeInProcess) { return true; }
            } catch (IOException unavailable) { return true; }
        }

        private Path activeMarkerFor(Path logFile) {
            return logFile.resolveSibling(logFile.getFileName().toString() + ".active");
        }

        private static boolean isLogFile(String name) { return name.endsWith(".log") || name.matches(".*\\.log\\.[0-9]+"); }
        private Path rotated(int index) { return file.resolveSibling(file.getFileName().toString() + "." + index); }
        private static void move(Path from, Path to) throws IOException {
            try { Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (java.nio.file.AtomicMoveNotSupportedException unsupported) { Files.move(from, to, StandardCopyOption.REPLACE_EXISTING); }
        }

        @Override public void close() throws IOException {
            if (closed) return;
            closed = true;
            try { activeLock.release(); } finally {
                activeChannel.close();
                Files.deleteIfExists(activeMarker);
            }
        }
    }

    private static void rejectSymlinks(Path root, Path parent) throws IOException {
        Path cursor = root;
        if (Files.isSymbolicLink(cursor)) throw new IOException("Operational log root must not be a symlink");
        Path relative = root.relativize(parent);
        for (Path part : relative) {
            cursor = cursor.resolve(part);
            if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(cursor))
                throw new IOException("Operational log directories must not contain symlinks");
        }
    }

    private static void createPrivateDirectories(Path directory) throws IOException {
        if (directory == null) throw new IOException("Operational log directory is unavailable");
        Files.createDirectories(directory);
        if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Operational log directory must be a non-symlink directory");
        try { Files.setPosixFilePermissions(directory, EnumSetPermissions.DIRECTORY); }
        catch (UnsupportedOperationException ignored) { }
    }

    private static void privateFile(Path file) throws IOException {
        try { Files.setPosixFilePermissions(file, EnumSetPermissions.FILE); }
        catch (UnsupportedOperationException ignored) { }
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
        if (SecretProtection.sensitiveName(key)) return SecretProtection.REDACTED;
        return safeText(safeDiagnosticText(SecretProtection.text(value, secrets)), 200);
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
