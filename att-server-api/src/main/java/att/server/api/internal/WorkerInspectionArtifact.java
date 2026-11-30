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

/** Bounded private file handoff for inspection results too large for JSON-lines framing. */
public final class WorkerInspectionArtifact {
    public static final String SCHEMA_VERSION = "att-worker-inspection-artifact/v1";
    public static final long MAX_RESULT_BYTES = 128L * 1024L * 1024L;
    public static final long MAX_PAYLOAD_BYTES = 128L * 1024L * 1024L;
    private static final String RESULT_FILE = "result.json";
    private static final String PAYLOAD_FILE = "payload.bin";
    private static final OpenOption[] WRITE_NEW = new OpenOption[] {
            StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS
    };

    private WorkerInspectionArtifact() { }

    public static Map<String, Object> write(Path directory, byte[] result, byte[] payload) throws IOException {
        Path root = privateDirectory(directory);
        if (result == null || result.length == 0 || result.length > MAX_RESULT_BYTES)
            throw new IOException("Inspection artifact result exceeds its size limit");
        if (payload != null && payload.length > MAX_PAYLOAD_BYTES)
            throw new IOException("Inspection artifact payload exceeds its size limit");
        Path resultPath = root.resolve(RESULT_FILE);
        Files.write(resultPath, result, WRITE_NEW);
        if (payload != null && payload.length > 0) Files.write(root.resolve(PAYLOAD_FILE), payload, WRITE_NEW);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("schemaVersion", SCHEMA_VERSION);
        summary.put("resultBytes", (long) result.length);
        summary.put("resultSha256", digest(result));
        boolean hasPayload = payload != null && payload.length > 0;
        summary.put("payloadBytes", hasPayload ? (long) payload.length : 0L);
        summary.put("payloadSha256", hasPayload ? digest(payload) : null);
        return Collections.unmodifiableMap(summary);
    }

    public static Contents read(Path directory, Map<?, ?> summary) throws IOException {
        Path root = privateDirectory(directory);
        if (summary == null || !SCHEMA_VERSION.equals(summary.get("schemaVersion")))
            throw new IOException("Inspection artifact identity is invalid");
        long resultBytes = number(summary.get("resultBytes"));
        long payloadBytes = number(summary.get("payloadBytes"));
        String resultDigest = digestField(summary.get("resultSha256"), resultBytes > 0);
        String payloadDigest = digestField(summary.get("payloadSha256"), payloadBytes > 0);
        if (resultBytes < 1 || resultBytes > MAX_RESULT_BYTES || payloadBytes < 0 || payloadBytes > MAX_PAYLOAD_BYTES
                || (payloadBytes == 0) != (payloadDigest == null))
            throw new IOException("Inspection artifact size metadata is invalid");
        List<String> expected = new ArrayList<>();
        expected.add(RESULT_FILE);
        if (payloadBytes > 0) expected.add(PAYLOAD_FILE);
        Collections.sort(expected);
        try (java.util.stream.Stream<Path> entries = Files.list(root)) {
            List<String> actual = entries.map(path -> path.getFileName().toString()).sorted()
                    .collect(java.util.stream.Collectors.toList());
            if (!actual.equals(expected)) throw new IOException("Inspection artifact contains unexpected files");
        }
        byte[] result = readVerified(root.resolve(RESULT_FILE), resultBytes, resultDigest, MAX_RESULT_BYTES);
        byte[] payload = payloadBytes == 0 ? null
                : readVerified(root.resolve(PAYLOAD_FILE), payloadBytes, payloadDigest, MAX_PAYLOAD_BYTES);
        return new Contents(result, payload);
    }

    private static Path privateDirectory(Path directory) throws IOException {
        if (directory == null) throw new IOException("Inspection artifact directory is unavailable");
        Path root = directory.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Inspection artifact directory is unsafe");
        return root.toRealPath(LinkOption.NOFOLLOW_LINKS);
    }

    private static byte[] readVerified(Path file, long expectedBytes, String expectedDigest, long limit)
            throws IOException {
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Inspection artifact file is unsafe");
        long size = Files.size(file);
        if (size != expectedBytes || size > limit) throw new IOException("Inspection artifact size does not match");
        byte[] bytes = new byte[Math.toIntExact(expectedBytes)];
        try (InputStream input = Files.newInputStream(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            int offset = 0;
            while (offset < bytes.length) {
                int count = input.read(bytes, offset, bytes.length - offset);
                if (count < 0) throw new IOException("Inspection artifact is truncated");
                offset += count;
            }
            if (input.read() != -1) throw new IOException("Inspection artifact size does not match");
        }
        if (bytes.length != expectedBytes || !expectedDigest.equals(digest(bytes)))
            throw new IOException("Inspection artifact digest does not match");
        return bytes;
    }

    private static long number(Object value) throws IOException {
        if (!(value instanceof Number)) throw new IOException("Inspection artifact size metadata is invalid");
        Number number = (Number) value;
        long converted = number.longValue();
        if (number.doubleValue() != converted)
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

    public static final class Contents {
        private final byte[] result;
        private final byte[] payload;
        private Contents(byte[] result, byte[] payload) {
            this.result = result.clone();
            this.payload = payload == null ? null : payload.clone();
        }
        public byte[] result() { return result.clone(); }
        public byte[] payload() { return payload == null ? null : payload.clone(); }
    }
}
