package att.server;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/** One bounded reader for a process that may move from unassigned prewarm to one Job. */
final class ProcessStderrRouter implements AutoCloseable {
    private static final int MAX_LINE_BYTES = 16 * 1024;
    private static final int STARTUP_TAIL_BYTES = 64 * 1024;

    private final InputStream input;
    private final String packageId;
    private final long pid;
    private final boolean inspector;
    private final byte[] startupTail = new byte[STARTUP_TAIL_BYTES];
    private final ByteArrayOutputStream line = new ByteArrayOutputStream(1024);
    private final Thread reader;
    private int tailStart;
    private int tailSize;
    private long startupDroppedBytes;
    private boolean droppingLongLine;
    private boolean assigned;
    private String requestId = "unavailable";
    private String jobId = "unavailable";
    private String environment = "unavailable";
    private String inspectorRequestId = "unavailable";
    private String inspectorPackageId = "unavailable";
    private String inspectorEnvironment = "unavailable";
    private boolean inspectorRequestActive;
    private BoundedProtectedProcessLog jobLog;
    private volatile IOException failure;
    private volatile boolean closed;
    private volatile boolean closeRequested;

    ProcessStderrRouter(InputStream input, String packageId, long pid) {
        this(input, packageId, pid, false);
    }

    static ProcessStderrRouter inspector(InputStream input, long pid) {
        return new ProcessStderrRouter(input, "per-line", pid, true);
    }

    private ProcessStderrRouter(InputStream input, String packageId, long pid, boolean inspector) {
        if (input == null) throw new IllegalArgumentException("Process stderr stream is required");
        this.input = input;
        this.packageId = safeCorrelation(packageId);
        this.pid = pid;
        this.inspector = inspector;
        this.reader = new Thread(this::readLoop, "att-protected-process-stderr-" + pid);
        this.reader.setDaemon(true);
        this.reader.start();
    }

    /** Flushes any pre-assignment partial line before changing ownership to this single Job. */
    synchronized void assignToJob(BoundedProtectedProcessLog sink, String requestId, String jobId, String environment) {
        if (closed || assigned) throw new IllegalStateException("Process stderr ownership has already been assigned");
        flushStartupLine();
        publishTail("prewarm.startup", false);
        this.requestId = safeCorrelation(requestId);
        this.jobId = safeCorrelation(jobId);
        this.environment = safeCorrelation(environment);
        assigned = true;
        jobLog = sink;
    }

    IOException failure() { return failure; }

    synchronized void flushInspectorTail(att.server.api.WorkerRequest request) {
        if (!inspector || closed) return;
        flushStartupLine();
        publishTail("inspector.request-window.stderr", false, request);
        inspectorRequestActive = false;
        inspectorRequestId = "unavailable";
        inspectorPackageId = "unavailable";
        inspectorEnvironment = "unavailable";
    }

    synchronized void beginInspectorRequest(att.server.api.WorkerRequest request) {
        if (!inspector || closed) return;
        inspectorRequestId = safeCorrelation(request == null ? null : request.requestId);
        inspectorPackageId = safeCorrelation(request == null ? null : request.registeredPackageId);
        inspectorEnvironment = safeCorrelation(request == null ? null : request.environment);
        inspectorRequestActive = true;
    }

    @Override public void close() {
        try { reader.join(TimeUnit.SECONDS.toMillis(1)); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        if (reader.isAlive()) {
            closeRequested = true;
            try { input.close(); } catch (IOException closeFailure) { if (failure == null) failure = closeFailure; }
            try { reader.join(TimeUnit.SECONDS.toMillis(1)); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        }
    }

    private void readLoop() {
        byte[] bytes = new byte[8192];
        try {
            int count;
            while ((count = input.read(bytes)) >= 0) {
                synchronized (this) {
                    for (int index = 0; index < count; index++) accept(bytes[index]);
                }
            }
        } catch (IOException readFailure) {
            if (!closeRequested) failure = readFailure;
        } finally {
            BoundedProtectedProcessLog sink;
            synchronized (this) {
                if (jobLog == null) {
                    flushStartupLine();
                    publishTail(assigned ? "worker.stderr-fallback" : inspector ? "inspector.exit" : "prewarm.exit", assigned, null);
                } else if (line.size() > 0 || droppingLongLine) {
                    deliverJobLine();
                }
                sink = jobLog;
                jobLog = null;
                closed = true;
            }
            if (sink != null) {
                sink.close();
                if (sink.failure() != null)
                    logFailure("worker.stderr-log", sink.failure(), true);
            }
            if (failure != null) logFailure(inspector ? "inspector.stderr-drain" : "worker.stderr-drain",
                    failure, assigned);
        }
    }

    private void accept(byte value) {
        int unsigned = value & 0xff;
        if (unsigned == '\n') {
            finishLine();
            return;
        }
        if (droppingLongLine) {
            if (jobLog == null) startupDroppedBytes++;
            return;
        }
        if (line.size() >= MAX_LINE_BYTES) {
            if (jobLog == null) startupDroppedBytes += line.size() + 1L;
            line.reset();
            droppingLongLine = true;
            return;
        }
        line.write(unsigned);
    }

    private void finishLine() {
        if (jobLog != null) {
            deliverJobLine();
            return;
        }
        if (droppingLongLine) appendStartup("[stderr line omitted: line exceeded 16384 bytes]\n"
                .getBytes(StandardCharsets.UTF_8));
        else {
            byte[] content = line.toByteArray();
            String safe = ProtectedProcessStderrRecord.protect(new String(content, StandardCharsets.UTF_8));
            if (safe == null) startupDroppedBytes += content.length + 1L;
            else appendStartup((safe + "\n").getBytes(StandardCharsets.UTF_8));
        }
        line.reset();
        droppingLongLine = false;
    }

    private void deliverJobLine() {
        byte[] record;
        if (droppingLongLine) record = "[stderr line omitted: line exceeded 16384 bytes]\n"
                .getBytes(StandardCharsets.UTF_8);
        else {
            byte[] content = line.toByteArray();
            record = new byte[content.length + 1];
            System.arraycopy(content, 0, record, 0, content.length);
            record[record.length - 1] = '\n';
        }
        jobLog.append(record, 0, record.length);
        line.reset();
        droppingLongLine = false;
    }

    private void flushStartupLine() {
        if (line.size() > 0 || droppingLongLine) finishLine();
    }

    private void appendStartup(byte[] bytes) {
        for (byte value : bytes) {
            if (tailSize < startupTail.length) {
                startupTail[(tailStart + tailSize) % startupTail.length] = value;
                tailSize++;
            } else {
                startupTail[tailStart] = value;
                tailStart = (tailStart + 1) % startupTail.length;
                startupDroppedBytes++;
            }
        }
    }

    private void publishTail(String stage, boolean jobAssigned) {
        publishTail(stage, jobAssigned, null);
    }

    private void publishTail(String stage, boolean jobAssigned, att.server.api.WorkerRequest request) {
        if (tailSize == 0 && startupDroppedBytes == 0) return;
        byte[] retained = new byte[tailSize];
        for (int index = 0; index < tailSize; index++)
            retained[index] = startupTail[(tailStart + index) % startupTail.length];
        String trace = new String(retained, StandardCharsets.UTF_8);
        if (startupDroppedBytes > 0)
            trace = "[prewarm stderr truncated; " + startupDroppedBytes + " bytes not retained]\n" + trace;
        String requestCorrelation = inspector && request != null
                ? safeCorrelation(request.requestId) : jobAssigned ? requestId : "unavailable";
        String packageCorrelation = inspector && request != null
                ? safeCorrelation(request.registeredPackageId) : packageId;
        String environment = inspector && request != null
                ? safeCorrelation(request.environment) : jobAssigned ? this.environment : "unavailable";
        Logger.getLogger(ExecutionWorkerPool.class.getName()).warning(
                "ATT protected process stderr requestId=" + requestCorrelation
                        + " jobId=" + (jobAssigned ? jobId : "unavailable") + " pid=" + pid
                        + " packageId=" + packageCorrelation + " environment=" + environment + " component="
                        + (inspector ? "inspector" : jobAssigned ? "worker" : "prewarm")
                        + " stage=" + stage + "\n" + trace);
        tailStart = 0;
        tailSize = 0;
        startupDroppedBytes = 0;
    }

    private void logFailure(String stage, IOException error, boolean jobAssigned) {
        String correlationRequest;
        String correlationJob;
        String correlationPackage;
        String correlationEnvironment;
        synchronized (this) {
            correlationRequest = inspector ? inspectorRequestActive ? inspectorRequestId : "unavailable"
                    : jobAssigned ? requestId : "unavailable";
            correlationJob = jobAssigned ? jobId : "unavailable";
            correlationPackage = inspector ? inspectorRequestActive ? inspectorPackageId : "unavailable" : packageId;
            correlationEnvironment = inspector ? inspectorRequestActive ? inspectorEnvironment : "unavailable"
                    : jobAssigned ? environment : "unavailable";
        }
        String protectedTrace = protectedThrowableChain(error);
        Logger.getLogger(ExecutionWorkerPool.class.getName()).warning(
                "ATT protected process stderr failure requestId=" + correlationRequest
                        + " jobId=" + correlationJob + " pid=" + pid
                        + " packageId=" + correlationPackage + " environment=" + correlationEnvironment
                        + " component=" + (inspector ? "inspector" : jobAssigned ? "worker" : "prewarm")
                        + " stage=" + stage + "\n" + protectedTrace);
    }

    private static String safeCorrelation(String value) {
        return value != null && value.matches("[A-Za-z0-9._-]{1,128}") ? value : "unavailable";
    }

    private static String protectedThrowableChain(Throwable failure) {
        if (failure == null) return "throwable[0] type=unavailable";
        StringBuilder result = new StringBuilder();
        java.util.IdentityHashMap<Throwable, Boolean> visited = new java.util.IdentityHashMap<>();
        appendThrowable(result, failure, "throwable", 0, visited, new int[]{0});
        return result.toString();
    }

    private static void appendThrowable(StringBuilder result, Throwable failure, String relation, int depth,
                                        java.util.IdentityHashMap<Throwable, Boolean> visited, int[] nodes) {
        if (failure == null || depth > 8 || nodes[0] >= 16) return;
        if (visited.put(failure, Boolean.TRUE) != null) return;
        int index = nodes[0]++;
        String type = failure.getClass().getName();
        if (!type.matches("[A-Za-z_$][A-Za-z0-9_$]*(?:\\.[A-Za-z_$][A-Za-z0-9_$]*){0,31}"))
            type = "unavailable";
        result.append(relation).append('[').append(index).append("] type=").append(type).append('\n');
        StackTraceElement[] frames = failure.getStackTrace();
        for (int frame = 0; frame < Math.min(frames.length, 24); frame++) {
            StackTraceElement element = frames[frame];
            String owner = element.getClassName();
            String method = element.getMethodName();
            String file = element.getFileName();
            if (owner.matches("[A-Za-z_$][A-Za-z0-9_$]*(?:\\.[A-Za-z_$][A-Za-z0-9_$]*){0,31}")
                    && method.matches("[A-Za-z_$][A-Za-z0-9_$]*")
                    && (file == null || file.matches("[A-Za-z0-9_.-]{1,128}"))) {
                result.append("  at ").append(owner).append('.').append(method).append('(')
                        .append(file == null ? "Unknown Source" : file);
                if (element.getLineNumber() >= 0) result.append(':').append(element.getLineNumber());
                result.append(")\n");
            }
        }
        for (Throwable suppressed : failure.getSuppressed())
            appendThrowable(result, suppressed, "suppressed", depth + 1, visited, nodes);
        appendThrowable(result, failure.getCause(), "cause", depth + 1, visited, nodes);
    }
}
