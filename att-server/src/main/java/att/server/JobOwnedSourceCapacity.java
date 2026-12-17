package att.server;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** Transient admission reservation over physical Job-owned source and capture staging trees. */
final class JobOwnedSourceCapacity {
    static final long MAX_AGGREGATE_BYTES = 32L << 30;
    static final int MAX_AGGREGATE_FILES = 250_000;
    static final long MIN_FREE_BYTES = 1L << 30;

    private JobOwnedSourceCapacity() { }

    static Reservation reserve(Path jobsDirectory, Path jobDirectory, long incomingBytes, int incomingFiles)
            throws IOException {
        return reserve(jobsDirectory, jobDirectory, incomingBytes, incomingFiles,
                MAX_AGGREGATE_BYTES, MAX_AGGREGATE_FILES, MIN_FREE_BYTES,
                () -> usableSpace(jobDirectory));
    }

    static Reservation reserve(Path jobsDirectory, Path jobDirectory, long incomingBytes, int incomingFiles,
                               long maximumBytes, int maximumFiles, long freeHeadroom,
                               LongSupplier usableSpace) throws IOException {
        if (incomingBytes < 0 || incomingFiles < 0 || maximumBytes < 0 || maximumFiles < 0
                || freeHeadroom < 0 || usableSpace == null)
            throw new IllegalArgumentException("Job source capacity inputs are invalid");
        Path jobs = canonicalDirectory(jobsDirectory, "Jobs directory");
        Path job = canonicalDirectory(jobDirectory, "Job directory");
        if (!job.startsWith(jobs) || job.equals(jobs))
            throw new IOException("Job source capacity scope is outside the registered Jobs root");

        Path lockPath = jobs.resolve(".source-capacity.lock");
        if (Files.isSymbolicLink(lockPath)) throw new IOException("Job source capacity lock is not a regular file");
        FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS);
        FileLock lock = null;
        boolean retained = false;
        try {
            try { Files.setPosixFilePermissions(lockPath, EnumSet.of(PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE)); }
            catch (UnsupportedOperationException unsupported) { /* Existing Jobs root ACL applies on non-POSIX systems. */ }
            lock = channel.lock();
            Measurement current = measure(jobs);
            if (!current.complete)
                throw new CapacityException("ATT-JOB-SOURCE-CAPACITY-UNCERTAIN",
                        "Existing Job source storage could not be measured safely; new source admission is paused.");
            if (saturatedAdd(current.bytes, incomingBytes) > maximumBytes
                    || incomingFiles > maximumFiles - current.files)
                throw new CapacityException("ATT-JOB-SOURCE-CAPACITY",
                        "Job source storage is at its configured aggregate capacity; reclaim retained Jobs and retry.");
            long requiredFree = saturatedAdd(incomingBytes, freeHeadroom);
            if (usableSpace.getAsLong() < requiredFree)
                throw new CapacityException("ATT-JOB-SOURCE-DISK-HEADROOM",
                        "The Jobs volume does not have the required free space for this source capture.");
            retained = true;
            return new Reservation(channel, lock);
        } finally {
            if (!retained) {
                if (lock != null) try { lock.release(); } catch (IOException ignored) { }
                try { channel.close(); } catch (IOException ignored) { }
            }
        }
    }

    private static Measurement measure(Path jobs) throws IOException {
        Measurement result = new Measurement();
        try (java.nio.file.DirectoryStream<Path> children = Files.newDirectoryStream(jobs)) {
            for (Path child : children) {
                String name = child.getFileName().toString();
                if (".source-capacity.lock".equals(name)) continue;
                if (Files.isSymbolicLink(child)) { result.complete = false; continue; }
                BasicFileAttributes attributes = Files.readAttributes(child, BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
                if (!attributes.isDirectory() || attributes.isOther()) { result.complete = false; continue; }
                measureJob(child, result);
            }
        } catch (IOException unavailable) {
            result.complete = false;
        }
        return result;
    }

    private static void measureJob(Path job, Measurement result) {
        Path source = job.resolve("source");
        if (Files.exists(source, LinkOption.NOFOLLOW_LINKS)) measureSourceTree(source, result);
        try (java.nio.file.DirectoryStream<Path> children = Files.newDirectoryStream(job)) {
            for (Path child : children) {
                String name = child.getFileName().toString();
                if (!name.startsWith(".source-stage-") && !name.startsWith(".config-projection-")) continue;
                measureSourceTree(child, result);
            }
            Path captureLock = job.resolve(".source-capture.lock");
            if (Files.exists(captureLock, LinkOption.NOFOLLOW_LINKS)
                    && !Files.exists(source, LinkOption.NOFOLLOW_LINKS)
                    && !hasCaptureStage(job)) result.complete = false;
        } catch (IOException unavailable) {
            result.complete = false;
        }
    }

    private static boolean hasCaptureStage(Path job) throws IOException {
        try (java.nio.file.DirectoryStream<Path> children = Files.newDirectoryStream(job)) {
            for (Path child : children)
                if (child.getFileName().toString().startsWith(".source-stage-")) return true;
            return false;
        }
    }

    private static void measureSourceTree(Path root, Measurement result) {
        if (Files.isSymbolicLink(root)) { result.complete = false; return; }
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
                @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
                    if (attributes.isSymbolicLink() || attributes.isOther()) result.complete = false;
                    return result.complete ? FileVisitResult.CONTINUE : FileVisitResult.TERMINATE;
                }
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                    if (attributes.isSymbolicLink() || attributes.isOther() || !attributes.isRegularFile()) {
                        result.complete = false;
                        return FileVisitResult.TERMINATE;
                    }
                    result.bytes = saturatedAdd(result.bytes, attributes.size());
                    result.files = saturatedAdd(result.files, 1);
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFileFailed(Path file, IOException failure) {
                    result.complete = false;
                    return FileVisitResult.TERMINATE;
                }
                @Override public FileVisitResult postVisitDirectory(Path directory, IOException failure) {
                    if (failure != null) result.complete = false;
                    return result.complete ? FileVisitResult.CONTINUE : FileVisitResult.TERMINATE;
                }
            });
        } catch (IOException unavailable) {
            result.complete = false;
        }
    }

    private static Path canonicalDirectory(Path path, String label) throws IOException {
        if (path == null) throw new IOException(label + " is unavailable");
        Path normalized = path.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(normalized) || !Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS))
            throw new IOException(label + " is unavailable");
        return normalized.toRealPath();
    }

    private static long usableSpace(Path jobDirectory) {
        try { return Files.getFileStore(jobDirectory).getUsableSpace(); }
        catch (IOException unavailable) { return 0L; }
    }

    private static long saturatedAdd(long left, long right) {
        return right > 0 && left > Long.MAX_VALUE - right ? Long.MAX_VALUE : left + Math.max(0L, right);
    }

    static final class CapacityException extends IOException {
        final String code;
        CapacityException(String code, String message) { super(message); this.code = code; }
    }

    static final class Reservation implements AutoCloseable {
        private final FileChannel channel;
        private final FileLock lock;
        private boolean closed;
        Reservation(FileChannel channel, FileLock lock) { this.channel=channel; this.lock=lock; }
        @Override public synchronized void close() throws IOException {
            if (closed) return;
            closed = true;
            IOException failure = null;
            try { lock.release(); } catch (IOException closeFailure) { failure=closeFailure; }
            try { channel.close(); } catch (IOException closeFailure) {
                if (failure == null) failure=closeFailure; else failure.addSuppressed(closeFailure);
            }
            if (failure != null) throw failure;
        }
    }

    private static final class Measurement {
        long bytes;
        long files;
        boolean complete = true;
    }
}
