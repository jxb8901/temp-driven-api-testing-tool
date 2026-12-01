package att.server.api.internal;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;

/** Bounded private file handoff for inspection results too large for JSON-lines framing. */
public final class WorkerInspectionArtifact {
    public static final String SCHEMA_VERSION = "att-worker-inspection-artifact/v1";
    public static final long MAX_RESULT_BYTES = 32L * 1024L * 1024L;
    public static final long MAX_PAYLOAD_BYTES = 128L * 1024L * 1024L;
    public static final long MAX_TOTAL_BYTES = 160L * 1024L * 1024L;
    public static final int DEFAULT_MAX_IN_FLIGHT_OPERATIONS = 2;
    public static final long DEFAULT_MAX_IN_FLIGHT_BYTES = 256L * 1024L * 1024L;
    private static final String RESULT_FILE = "result.json";
    private static final String PAYLOAD_FILE = "payload.bin";
    private static final OpenOption[] WRITE_NEW = new OpenOption[] {
            StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS
    };

    private WorkerInspectionArtifact() { }

    public static Map<String, Object> write(Path directory, byte[] result, byte[] payload) throws IOException {
        Path root = privateDirectory(directory);
        long resultBytes = result == null ? 0 : result.length;
        long payloadBytes = payload == null ? 0 : payload.length;
        if (resultBytes == 0 || resultBytes > MAX_RESULT_BYTES)
            throw new TooLargeException("Inspection artifact result exceeds its size limit");
        if (payloadBytes > MAX_PAYLOAD_BYTES || resultBytes + payloadBytes > MAX_TOTAL_BYTES)
            throw new TooLargeException("Inspection artifact exceeds its combined size limit");
        Path resultPath = root.resolve(RESULT_FILE);
        Files.write(resultPath, result, WRITE_NEW);
        if (payloadBytes > 0) Files.write(root.resolve(PAYLOAD_FILE), payload, WRITE_NEW);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("schemaVersion", SCHEMA_VERSION);
        summary.put("resultBytes", resultBytes);
        summary.put("resultSha256", digest(result));
        summary.put("payloadBytes", payloadBytes);
        summary.put("payloadSha256", payloadBytes > 0 ? digest(payload) : null);
        return Collections.unmodifiableMap(summary);
    }

    public static Contents read(Path directory, Map<?, ?> summary, Lease lease, long deadlineNanos)
            throws IOException {
        if (lease == null) throw new IllegalArgumentException("A source operation lease is required");
        try {
            checkDeadline(deadlineNanos);
            Path root = privateDirectory(directory);
            if (summary == null || !SCHEMA_VERSION.equals(summary.get("schemaVersion")))
                throw new IOException("Inspection artifact identity is invalid");
            long resultBytes = number(summary.get("resultBytes"));
            long payloadBytes = number(summary.get("payloadBytes"));
            String resultDigest = digestField(summary.get("resultSha256"), resultBytes > 0);
            String payloadDigest = digestField(summary.get("payloadSha256"), payloadBytes > 0);
            if (resultBytes < 1 || resultBytes > MAX_RESULT_BYTES || payloadBytes < 0
                    || payloadBytes > MAX_PAYLOAD_BYTES || resultBytes + payloadBytes > MAX_TOTAL_BYTES
                    || (payloadBytes == 0) != (payloadDigest == null))
                throw new TooLargeException("Inspection artifact size metadata is invalid or exceeds its limits");
            long accountedBytes = Math.addExact(Math.multiplyExact(resultBytes, 3L), payloadBytes);
            if (!lease.reserve(accountedBytes))
                throw new CapacityException("Inspection artifact transfer capacity is full");
            List<String> expected = new ArrayList<>();
            expected.add(RESULT_FILE);
            if (payloadBytes > 0) expected.add(PAYLOAD_FILE);
            Collections.sort(expected);
            try (java.util.stream.Stream<Path> entries = Files.list(root)) {
                List<String> actual = entries.map(path -> path.getFileName().toString()).sorted()
                        .collect(java.util.stream.Collectors.toList());
                if (!actual.equals(expected)) throw new IOException("Inspection artifact contains unexpected files");
            }
            byte[] result = readVerified(root.resolve(RESULT_FILE), resultBytes, resultDigest,
                    MAX_RESULT_BYTES, deadlineNanos);
            byte[] payload = payloadBytes == 0 ? null : readVerified(root.resolve(PAYLOAD_FILE), payloadBytes,
                    payloadDigest, MAX_PAYLOAD_BYTES, deadlineNanos);
            checkDeadline(deadlineNanos);
            return new Contents(result, payload, lease, deadlineNanos);
        } catch (IOException | RuntimeException failure) {
            lease.close();
            throw failure;
        }
    }

    private static Path privateDirectory(Path directory) throws IOException {
        if (directory == null) throw new IOException("Inspection artifact directory is unavailable");
        Path root = directory.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Inspection artifact directory is unsafe");
        return root.toRealPath(LinkOption.NOFOLLOW_LINKS);
    }

    private static byte[] readVerified(Path file, long expectedBytes, String expectedDigest, long limit,
            long deadlineNanos) throws IOException {
        checkDeadline(deadlineNanos);
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Inspection artifact file is unsafe");
        long size = Files.size(file);
        if (size != expectedBytes || size > limit) throw new TooLargeException("Inspection artifact size does not match");
        byte[] bytes = new byte[Math.toIntExact(expectedBytes)];
        try (InputStream input = Files.newInputStream(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            int offset = 0;
            while (offset < bytes.length) {
                checkDeadline(deadlineNanos);
                int count = input.read(bytes, offset, bytes.length - offset);
                if (count < 0) throw new IOException("Inspection artifact is truncated");
                offset += count;
            }
            if (input.read() != -1) throw new IOException("Inspection artifact size does not match");
        }
        checkDeadline(deadlineNanos);
        if (bytes.length != expectedBytes || !expectedDigest.equals(digest(bytes)))
            throw new IOException("Inspection artifact digest does not match");
        return bytes;
    }

    private static void checkDeadline(long deadlineNanos) throws ReadTimeoutException {
        if (deadlineNanos > 0 && System.nanoTime() - deadlineNanos >= 0)
            throw new ReadTimeoutException("Inspection artifact transfer exceeded its time limit");
    }

    private static long number(Object value) throws IOException {
        if (!(value instanceof Number)) throw new IOException("Inspection artifact size metadata is invalid");
        Number number = (Number) value;
        long converted = number.longValue();
        if (number.doubleValue() != converted || converted < 0)
            throw new IOException("Inspection artifact size metadata is invalid");
        return converted;
    }

    private static String digestField(Object value, boolean required) throws IOException {
        if (value == null && !required) return null;
        if (!(value instanceof String) || !((String) value).matches("[a-f0-9]{64}"))
            throw new IOException("Inspection artifact digest metadata is invalid");
        return (String) value;
    }

    private static String digest(byte[] bytes) throws IOException {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder result = new StringBuilder(hash.length * 2);
            final char[] hex = "0123456789abcdef".toCharArray();
            for (byte value : hash) {
                int unsigned=value & 0xff;
                result.append(hex[unsigned >>> 4]).append(hex[unsigned & 0x0f]);
            }
            return result.toString();
        } catch (Exception unavailable) {
            throw new IOException("SHA-256 is unavailable", unavailable);
        }
    }

    public static final class TransferBudget {
        private final Semaphore operationSlots;
        private final int maxOperations;
        private final long maxBytes;
        private long inFlightBytes;

        public TransferBudget(int maxOperations, long maxBytes) {
            if (maxOperations < 1 || maxBytes < 1) throw new IllegalArgumentException("Transfer limits must be positive");
            this.maxOperations = maxOperations;
            this.operationSlots = new Semaphore(maxOperations, true);
            this.maxBytes = maxBytes;
        }

        public Lease tryAcquireOperation() {
            return operationSlots.tryAcquire() ? new Lease(this) : null;
        }

        private synchronized boolean tryReserve(long bytes) {
            if (bytes < 1 || bytes > maxBytes - inFlightBytes) return false;
            inFlightBytes += bytes;
            return true;
        }

        private synchronized void releaseBytes(long bytes) { inFlightBytes -= bytes; }

        public synchronized long inFlightBytes() { return inFlightBytes; }
        public int activeOperations() { return maxOperations-operationSlots.availablePermits(); }
    }

    public static final class Lease implements AutoCloseable {
        private final TransferBudget budget;
        private long reservedBytes;
        private boolean closed;

        private Lease(TransferBudget budget) { this.budget = budget; }

        private synchronized boolean reserve(long bytes) {
            if (closed || !budget.tryReserve(bytes)) return false;
            reservedBytes += bytes;
            return true;
        }

        @Override public void close() {
            long release;
            synchronized (this) {
                if (closed) return;
                closed = true;
                release = reservedBytes;
                reservedBytes = 0;
            }
            if (release > 0) budget.releaseBytes(release);
            budget.operationSlots.release();
        }
    }

    public static final class Contents implements AutoCloseable {
        private byte[] result;
        private byte[] payload;
        private Lease lease;
        private final long deadlineNanos;

        private Contents(byte[] result, byte[] payload, Lease lease, long deadlineNanos) {
            this.result = result;
            this.payload = payload;
            this.lease = lease;
            this.deadlineNanos = deadlineNanos;
        }

        public byte[] takeResult() throws IOException { WorkerInspectionArtifact.checkDeadline(deadlineNanos); byte[] value=result; result=null; return value; }
        public byte[] takePayload() throws IOException { WorkerInspectionArtifact.checkDeadline(deadlineNanos); byte[] value=payload; payload=null; return value; }
        public Lease takeLease() throws IOException { WorkerInspectionArtifact.checkDeadline(deadlineNanos); Lease value=lease; lease=null; return value; }
        public void checkDeadline() throws IOException { WorkerInspectionArtifact.checkDeadline(deadlineNanos); }

        @Override public void close() {
            result=null;
            payload=null;
            if (lease!=null) lease.close();
            lease=null;
        }
    }

    public static class TooLargeException extends IOException {
        public TooLargeException(String message) { super(message); }
    }
    public static class CapacityException extends IOException {
        public CapacityException(String message) { super(message); }
    }
    public static class ReadTimeoutException extends IOException {
        public ReadTimeoutException(String message) { super(message); }
    }
}
