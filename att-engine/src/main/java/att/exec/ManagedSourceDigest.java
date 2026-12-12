package att.exec;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.util.*;

/** Canonical v2 closure encoding shared by live selection and protected, exact-tree verification. */
public final class ManagedSourceDigest {
    public static final int MAX_FILES = 20_000;
    public static final long MAX_FILE_BYTES = 64L << 20;
    public static final long MAX_TOTAL_BYTES = 512L << 20;

    private ManagedSourceDigest() {}

    public static void header(MessageDigest digest, String packageId, String configPath) {
        text(digest, "att-live-source-closure/v2");
        text(digest, packageId == null ? "shared-configuration" : packageId);
        text(digest, configPath);
    }

    public static void entry(MessageDigest digest, String namespace, String path, long size, long mode) {
        text(digest, namespace);
        text(digest, path);
        digest.update((byte)'F');
        digest.update(ByteBuffer.allocate(8).putLong(size).array());
        digest.update((byte)'M');
        digest.update(ByteBuffer.allocate(8).putLong(mode).array());
    }

    private static void text(MessageDigest digest, String value) {
        digest.update(value.getBytes(StandardCharsets.UTF_8));
        digest.update((byte)0);
    }

    public static long posixMode(Path file) throws IOException {
        Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS);
        long bits = 0x100L;
        for (PosixFilePermission permission : permissions) bits |= 1L << permission.ordinal();
        return bits;
    }

    /** Only for a protected POSIX mount. Every file, including any extra file, contributes. */
    public static void verify(String packageId, Path pkg, Path config, Path configFile, String approved)
            throws IOException {
        if (packageId == null || packageId.trim().isEmpty() || !configFile.startsWith(config)
                || !Files.isRegularFile(configFile, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Managed source identity is incomplete");
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IOException(e); }
        header(digest, packageId, logical(config, configFile));
        Closure closure = new Closure();
        SortedMap<String,Path> packageFiles = closure.collect(pkg);
        SortedMap<String,Path> configFiles = closure.collect(config);
        hash(digest, "package", packageFiles);
        hash(digest, "config", configFiles);
        StringBuilder actual = new StringBuilder();
        for (byte b : digest.digest()) actual.append(String.format(Locale.ROOT, "%02x", b & 255));
        if (!actual.toString().equals(approved)) throw new IOException("Mounted source differs from approved source");
    }

    private static String logical(Path root, Path file) {
        return root.relativize(file).toString().replace(java.io.File.separatorChar, '/');
    }

    public static void checkLimits(Path pkg, Path config) throws IOException {
        Closure closure = new Closure();
        closure.collect(pkg);
        closure.collect(config);
    }

    private static final class Closure {
        int files, directories;
        long bytes;

        SortedMap<String,Path> collect(final Path root) throws IOException {
            final SortedMap<String,Path> paths = new TreeMap<>();
            Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
                @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                    if (++directories > 40002 || root.relativize(dir).getNameCount() > 63)
                        throw new IOException("Managed source exceeds directory limits");
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    String name = logical(root, file);
                    if (!attrs.isRegularFile() || name.isEmpty() || name.length() > 1024 || name.indexOf('\\') >= 0
                            || name.indexOf(':') >= 0 || name.chars().anyMatch(Character::isISOControl)
                            || ++files > MAX_FILES || attrs.size() > MAX_FILE_BYTES
                            || (bytes += attrs.size()) > MAX_TOTAL_BYTES || paths.put(name, file) != null)
                        throw new IOException("Managed source contains an unsupported file or exceeds its limits");
                    return FileVisitResult.CONTINUE;
                }
            });
            return paths;
        }
    }

    private static void hash(MessageDigest digest, String domain, SortedMap<String,Path> paths) throws IOException {
        byte[] buffer = new byte[8192];
        for (Map.Entry<String,Path> item : paths.entrySet()) {
            Path file = item.getValue();
            long remaining = Files.size(file);
            if (remaining > MAX_FILE_BYTES) throw new IOException("Managed source file exceeds its limit");
            entry(digest, domain, item.getKey(), remaining, posixMode(file));
            try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                for (int n; (n = in.read(buffer)) != -1;) {
                    if ((remaining -= n) < 0) throw new IOException("Managed source grew during verification");
                    digest.update(buffer, 0, n);
                }
            }
            if (remaining != 0) throw new IOException("Managed source shrank during verification");
            digest.update((byte)0xff);
        }
    }
}
