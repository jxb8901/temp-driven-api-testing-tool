package att.server;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.UserPrincipal;
import java.util.EnumSet;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Bounded, private sink for one process stderr stream. The caller remains responsible for draining it. */
final class BoundedProtectedProcessLog implements AutoCloseable {
    static final long DEFAULT_FILE_LIMIT = 10L * 1024L * 1024L;
    static final int DEFAULT_RETAINED_FILES = 3;
    private static final int MAX_LINE_BYTES = 16 * 1024;
    private static final int QUEUED_LINES = 64;
    private static final long CLOSE_WAIT_MILLIS = 1000L;

    private final Path directory;
    private final String filePrefix;
    private final String metadata;
    private final long fileLimit;
    private final int retainedFiles;
    private final ArrayBlockingQueue<String> queue;
    private final ByteArrayOutputStream line = new ByteArrayOutputStream(1024);
    private final AtomicLong droppedBytes = new AtomicLong();
    private final Thread writer;
    private volatile IOException failure;
    private volatile boolean closed;
    private boolean droppingLongLine;

    static BoundedProtectedProcessLog open(Path jobDirectory, String filePrefix, String metadata,
                                           Path packageRoot) throws IOException {
        return open(jobDirectory, filePrefix, metadata, packageRoot, DEFAULT_FILE_LIMIT,
                DEFAULT_RETAINED_FILES, QUEUED_LINES);
    }

    static BoundedProtectedProcessLog open(Path jobDirectory, String filePrefix, String metadata,
                                           Path packageRoot, long fileLimit, int retainedFiles,
                                           int queuedLines) throws IOException {
        if (jobDirectory == null || filePrefix == null || !filePrefix.matches("[A-Za-z0-9._-]{1,64}")
                || metadata == null || fileLimit < 128 || retainedFiles < 1 || queuedLines < 1)
            throw new IOException("Protected process log configuration is invalid");
        Path job = jobDirectory.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(job) || !Files.isDirectory(job, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Protected process log requires an existing Job directory");
        job = job.toRealPath();
        Path logs = job.resolve("logs");
        if (Files.exists(logs, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(logs) || !Files.isDirectory(logs, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Protected process log directory is not a safe directory");
        } else Files.createDirectory(logs);
        setPrivateDirectory(logs);
        for (int index = 0; index < retainedFiles; index++) {
            Path existing = logs.resolve(filePrefix + "." + index + ".log");
            if (Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(existing) || !Files.isRegularFile(existing, LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("Existing protected process log is not a regular file");
                setPrivateFile(existing);
            }
        }
        return new BoundedProtectedProcessLog(logs, filePrefix, metadata, packageRoot,
                fileLimit, retainedFiles, queuedLines);
    }

    private BoundedProtectedProcessLog(Path directory, String filePrefix, String metadata,
                                      Path packageRoot, long fileLimit, int retainedFiles,
                                      int queuedLines) {
        this.directory = directory;
        this.filePrefix = filePrefix;
        this.metadata = safeMetadata(metadata, fileLimit);
        this.fileLimit = fileLimit;
        this.retainedFiles = retainedFiles;
        this.queue = new ArrayBlockingQueue<String>(queuedLines);
        this.writer = new Thread(this::writeLoop, "att-protected-process-log-" + filePrefix);
        this.writer.setDaemon(true);
        this.writer.start();
    }

    /** Never blocks the stderr reader; saturated queues drop diagnostic lines and count their bytes. */
    synchronized void append(byte[] bytes, int offset, int length) {
        if (closed || bytes == null || offset < 0 || length < 0 || offset + length > (bytes == null ? 0 : bytes.length))
            return;
        for (int index = offset; index < offset + length; index++) {
            int value = bytes[index] & 0xff;
            if (value == '\n') {
                finishLine();
                continue;
            }
            if (droppingLongLine) {
                droppedBytes.incrementAndGet();
                continue;
            }
            if (line.size() >= MAX_LINE_BYTES) {
                droppedBytes.addAndGet(line.size() + 1L);
                line.reset();
                droppingLongLine = true;
                continue;
            }
            line.write(value);
        }
    }

    IOException failure() { return failure; }
    long droppedBytes() { return droppedBytes.get(); }

    @Override public void close() {
        synchronized (this) {
            if (closed) return;
            if (line.size() > 0 || droppingLongLine) finishLine();
            closed = true;
        }
        try { writer.join(CLOSE_WAIT_MILLIS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }

    private void finishLine() {
        if (droppingLongLine) offer("[stderr line omitted: line exceeded 16384 bytes]\n", 0L);
        else {
            byte[] bytes = line.toByteArray();
            String text = new String(bytes, StandardCharsets.UTF_8);
            String safe = ProtectedProcessStderrRecord.protect(text);
            if (safe == null) droppedBytes.addAndGet(bytes.length + 1L);
            else offer(safe + "\n", bytes.length);
        }
        line.reset();
        droppingLongLine = false;
    }

    private void offer(String value, long sourceBytes) {
        if (!queue.offer(value)) droppedBytes.addAndGet(Math.max(sourceBytes, value.getBytes(StandardCharsets.UTF_8).length));
    }

    private void writeLoop() {
        java.io.OutputStream output = null;
        int fileIndex = 0;
        long fileBytes = 0;
        try {
            while (!closed || !queue.isEmpty()) {
                String next = queue.poll(100, TimeUnit.MILLISECONDS);
                if (next == null) continue;
                byte[] bytes = next.getBytes(StandardCharsets.UTF_8);
                if (output == null) {
                    fileBytes = 0;
                    output = openFile(fileIndex);
                    byte[] header = header().getBytes(StandardCharsets.UTF_8);
                    output.write(header);
                    fileBytes += header.length;
                }
                if (fileBytes + bytes.length > fileLimit) {
                    output.close();
                    output = null;
                    fileIndex = rotate();
                    fileBytes = 0;
                    output = openFile(fileIndex);
                    byte[] header = header().getBytes(StandardCharsets.UTF_8);
                    output.write(header);
                    fileBytes += header.length;
                    if (fileBytes + bytes.length > fileLimit)
                        bytes = boundedRecord("[stderr record omitted]\n", fileLimit - fileBytes);
                }
                output.write(bytes);
                fileBytes += bytes.length;
            }
            long dropped = droppedBytes.get();
            if (dropped > 0) {
                if (output == null) {
                    fileBytes = 0;
                    output = openFile(fileIndex);
                    byte[] header = header().getBytes(StandardCharsets.UTF_8);
                    output.write(header);
                    fileBytes += header.length;
                }
                byte[] notice = ("[stderr truncated: " + dropped + " bytes were not retained]\n")
                        .getBytes(StandardCharsets.UTF_8);
                if (fileBytes + notice.length > fileLimit) {
                    output.close();
                    output = null;
                    fileIndex = rotate();
                    output = openFile(fileIndex);
                    byte[] header = header().getBytes(StandardCharsets.UTF_8);
                    output.write(header);
                    fileBytes = header.length;
                }
                notice = boundedRecord(new String(notice, StandardCharsets.UTF_8), fileLimit - fileBytes);
                output.write(notice);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            failure = new IOException("Protected process log writer was interrupted", interrupted);
        } catch (IOException writeFailure) {
            failure = writeFailure;
        } finally {
            if (output != null) try { output.close(); }
            catch (IOException closeFailure) {
                if (failure == null) failure = closeFailure;
                else failure.addSuppressed(closeFailure);
            }
            if (failure != null) queue.clear();
        }
    }

    private String header() { return "ATT protected process stderr v1 " + metadata + "\n"; }

    private java.io.OutputStream openFile(int index) throws IOException {
        Path file = file(index);
        try {
            Set<PosixFilePermission> permissions = EnumSet.of(PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE);
            Files.createFile(file, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(permissions));
        } catch (UnsupportedOperationException unsupported) {
            Files.createFile(file);
        }
        try { setPrivateFile(file); }
        catch (IOException protectionFailure) {
            try { Files.deleteIfExists(file); } catch (IOException cleanupFailure) {
                protectionFailure.addSuppressed(cleanupFailure);
            }
            throw protectionFailure;
        }
        return Files.newOutputStream(file, StandardOpenOption.WRITE);
    }

    private int rotate() throws IOException {
        for (int index = retainedFiles - 1; index > 0; index--) {
            Path older = file(index - 1);
            Path newer = file(index);
            if (Files.exists(newer, LinkOption.NOFOLLOW_LINKS)) Files.delete(newer);
            if (Files.exists(older, LinkOption.NOFOLLOW_LINKS))
                Files.move(older, newer, StandardCopyOption.REPLACE_EXISTING);
        }
        Path newest = file(0);
        if (Files.exists(newest, LinkOption.NOFOLLOW_LINKS)) Files.delete(newest);
        return 0;
    }

    private Path file(int index) { return directory.resolve(filePrefix + "." + index + ".log"); }

    private static byte[] boundedRecord(String value, long availableBytes) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= availableBytes) return bytes;
        int boundedLength = (int) Math.max(0L, Math.min((long) bytes.length, availableBytes));
        byte[] bounded = new byte[boundedLength];
        System.arraycopy(bytes, 0, bounded, 0, boundedLength);
        return bounded;
    }

    private static String safeMetadata(String metadata, long fileLimit) {
        String safe = metadata.matches("requestId=(?:[A-Za-z0-9._-]{1,128}|unavailable)"
                + " jobId=(?:[A-Za-z0-9._-]{1,128}|unavailable) pid=[0-9]{1,20}"
                + " packageId=(?:[A-Za-z0-9._-]{1,128}|unavailable)"
                + " environment=(?:[A-Za-z0-9._-]{1,128}|unavailable) component=(?:worker|inspector)")
                ? metadata : "requestId=unavailable jobId=unavailable pid=0 packageId=unavailable"
                + " environment=unavailable component=worker";
        String prefix = "ATT protected process stderr v1 ";
        int remaining = (int) Math.max(0L, fileLimit - prefix.length() - 1L - 32L);
        int limit = Math.min(512, remaining);
        return safe.length() > limit ? safe.substring(0, limit) : safe;
    }

    private static void setPrivateDirectory(Path directory) throws IOException {
        try {
            Files.setPosixFilePermissions(directory, EnumSet.of(PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE));
        } catch (UnsupportedOperationException unsupported) {
            AclFileAttributeView view = Files.getFileAttributeView(directory, AclFileAttributeView.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (view == null) throw new IOException("Private process-log ACLs are unavailable", unsupported);
            UserPrincipal owner = Files.getOwner(directory, LinkOption.NOFOLLOW_LINKS);
            AclEntry ownerEntry = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                    .setFlags(AclEntryFlag.DIRECTORY_INHERIT, AclEntryFlag.FILE_INHERIT).build();
            view.setAcl(java.util.Collections.singletonList(ownerEntry));
            if (!view.getAcl().equals(java.util.Collections.singletonList(ownerEntry)))
                throw new IOException("Private process-log ACL verification failed");
        }
    }

    private static void setPrivateFile(Path file) throws IOException {
        try {
            Files.setPosixFilePermissions(file, EnumSet.of(PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE));
        } catch (UnsupportedOperationException unsupported) {
            AclFileAttributeView view = Files.getFileAttributeView(file, AclFileAttributeView.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (view == null) throw new IOException("Private process-log file ACLs are unavailable", unsupported);
            UserPrincipal owner = Files.getOwner(file, LinkOption.NOFOLLOW_LINKS);
            AclEntry ownerEntry = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build();
            view.setAcl(java.util.Collections.singletonList(ownerEntry));
            if (!view.getAcl().equals(java.util.Collections.singletonList(ownerEntry)))
                throw new IOException("Private process-log file ACL verification failed");
        }
    }
}
