package att.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

/**
 * Computes the stable Central Config identity used by runtime admission and history.
 * The old Change Set editor used this same bounded content-only revision for its cursor;
 * permission bits remain outside the durable execution identity.
 */
final class CentralSourceRevision {
    private static final int MAX_FILES = CentralSourceSnapshotPolicy.MAX_REVISION_FILES;
    private static final long MAX_BYTES = CentralSourceSnapshotPolicy.MAX_REVISION_BYTES;
    private static final long MAX_FILE_BYTES = CentralSourceSnapshotPolicy.MAX_REVISION_FILE_BYTES;

    private CentralSourceRevision() { }

    static String calculate(Path root, String schemaRevision) throws Exception {
        Path canonical = canonicalRoot(root);
        ScanIndex index = scan(canonical);
        String centralTree = digestIndex(index.hashes);
        String schema = schemaRevision == null ? "unavailable" : schemaRevision;
        if (!"unavailable".equals(schema) && !schema.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("A valid source revision is required");
        // Preserve the established revision format: source domain, scope, package tree,
        // Config tree, registry, manifest, Config identity, and installed schema identity.
        return hash(String.join("\n",
                SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG,
                SourceRevisionDomains.CENTRAL_SCOPE_ID,
                null,
                centralTree,
                null,
                null,
                centralTree,
                schema));
    }

    private static ScanIndex scan(Path canonical) throws Exception {
        ScanIndex index = new ScanIndex();
        int[] visited = {0};
        Files.walkFileTree(canonical, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs) throws IOException {
                if (++visited[0] > MAX_FILES * 3) throw new IOException("Source tree exceeds its entry limit");
                if (Files.isSymbolicLink(directory) || attrs.isSymbolicLink()) {
                    if (directory.equals(canonical)) throw new IOException("Source root contains an unsafe symlink");
                    String name = logical(canonical.relativize(directory));
                    if (managedPath(name)) throw new IOException("Source tree contains an unsafe symlink");
                    return FileVisitResult.SKIP_SUBTREE;
                }
                String name = directory.equals(canonical) ? "" : logical(canonical.relativize(directory));
                if (!name.isEmpty() && CentralSourceSnapshotPolicy.excludedDirectory(name))
                    return FileVisitResult.SKIP_SUBTREE;
                if (!name.isEmpty()) recordCaseName(index, name);
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (++visited[0] > MAX_FILES * 3) throw new IOException("Source tree exceeds its entry limit");
                String name = logical(canonical.relativize(file));
                if (!managedPath(name)) return FileVisitResult.CONTINUE;
                if (Files.isSymbolicLink(file) || attrs.isSymbolicLink() || !attrs.isRegularFile())
                    throw new IOException("Source tree contains an unsafe file");
                if (!authorableCentralPath(name) && !CentralSourceSnapshotPolicy.centralSnapshotReferenceFile(name))
                    return FileVisitResult.CONTINUE;
                if (index.hashes.size() >= MAX_FILES) throw new IOException("Source tree exceeds its file limit");
                long size = attrs.size();
                if (size > MAX_FILE_BYTES || index.bytes + size > MAX_BYTES)
                    throw new IOException("Source tree exceeds its byte limit");
                recordCaseName(index, name);
                index.hashes.put(name, hashFile(file));
                index.bytes += size;
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
                throw failure;
            }
        });
        return index;
    }

    private static boolean managedPath(String path) {
        String normalized = path.toLowerCase(Locale.ROOT);
        return normalized.equals("config") || normalized.startsWith("config/");
    }

    private static boolean authorableCentralPath(String path) {
        String normalized = path.toLowerCase(Locale.ROOT);
        if (!CentralSourceSnapshotPolicy.centralPath(normalized)) return false;
        int dot = normalized.lastIndexOf('.');
        return dot >= 0 && dot < normalized.length() - 1
                && CentralSourceSnapshotPolicy.TEXT_EXTENSIONS.contains(normalized.substring(dot + 1));
    }

    private static void recordCaseName(ScanIndex index, String name) throws IOException {
        String key = name.toLowerCase(Locale.ROOT);
        String prior = index.caseNames.put(key, name);
        if (prior != null && !prior.equals(name)) throw new IOException("Source tree contains a case collision");
    }

    private static Path canonicalRoot(Path root) throws IOException {
        if (root == null) throw new IOException("Source root is unavailable");
        Path absolute = root.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(absolute) || !Files.isDirectory(absolute, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Source root is unavailable");
        Path canonical = absolute.toRealPath();
        if (!absolute.equals(canonical)) throw new IOException("Source root is unsafe");
        return canonical;
    }

    private static String digestIndex(Map<String, String> hashes) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        for (String path : new TreeSet<>(hashes.keySet())) {
            digest.update(path.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(hashes.get(path).getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
        }
        return hex(digest.digest());
    }

    private static String hashFile(Path path) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (java.io.InputStream input = Files.newInputStream(path)) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) >= 0) digest.update(buffer, 0, count);
            }
            return hex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String hash(String value) throws NoSuchAlgorithmException {
        return hex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static String hex(byte[] value) {
        StringBuilder result = new StringBuilder(value.length * 2);
        for (byte item : value) {
            int unsigned = item & 0xff;
            if (unsigned < 16) result.append('0');
            result.append(Integer.toHexString(unsigned));
        }
        return result.toString();
    }

    private static String logical(Path path) {
        return path.toString().replace('\\', '/');
    }

    private static final class ScanIndex {
        final Map<String, String> hashes = new HashMap<>();
        final Map<String, String> caseNames = new HashMap<>();
        long bytes;
    }
}
