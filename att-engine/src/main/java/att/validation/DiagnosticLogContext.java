package att.validation;

import java.util.concurrent.atomic.AtomicInteger;

/** Request-scoped bridge for bounded, protected diagnostics produced by Engine validation. */
public final class DiagnosticLogContext {
    public interface Sink {
        void write(String requestId, String stage, String details);
    }

    public interface Scope extends AutoCloseable {
        @Override void close();
    }

    private static final ThreadLocal<Context> CURRENT = new ThreadLocal<Context>();

    private DiagnosticLogContext() { }

    public static Scope bind(String requestId, String packageId, String environment,
                             String sourceRole, String sourceRevision, Sink sink) {
        final Context previous = CURRENT.get();
        CURRENT.set(new Context(valid(requestId), valid(packageId), valid(environment),
                valid(sourceRole), valid(sourceRevision), sink));
        return new Scope() {
            @Override public void close() {
                if (previous == null) CURRENT.remove(); else CURRENT.set(previous);
            }
        };
    }

    public static void sourceRevision(String value) {
        Context context = CURRENT.get();
        if (context != null && value != null && value.matches("[a-fA-F0-9]{64}")) context.sourceRevision = value;
    }

    public static String requestId() { Context value = CURRENT.get(); return value == null ? null : value.requestId; }
    public static String packageId() { Context value = CURRENT.get(); return value == null ? null : value.packageId; }
    public static String environment() { Context value = CURRENT.get(); return value == null ? null : value.environment; }
    public static String sourceRole() { Context value = CURRENT.get(); return value == null ? "unknown" : value.sourceRole; }
    public static String sourceRevision() { Context value = CURRENT.get(); return value == null || value.sourceRevision == null ? "unavailable" : value.sourceRevision; }

    public static void protectedFailure(String stage, String details) {
        Context context = CURRENT.get();
        if (context == null || context.sink == null || context.logged.incrementAndGet() > 8) return;
        String phase = stage != null && stage.matches("[A-Za-z0-9_.-]{1,100}") ? stage : "validation.unknown";
        StringBuilder output = new StringBuilder();
        output.append("packageId=").append(context.packageId == null ? "unknown" : context.packageId)
                .append(" environment=").append(context.environment == null ? "unknown" : context.environment)
                .append(" sourceRole=").append(context.sourceRole == null ? "unknown" : context.sourceRole)
                .append(" sourceRevision=").append(context.sourceRevision == null ? "unavailable" : context.sourceRevision)
                .append('\n').append(details == null ? "details=unavailable" : details);
        String safe = att.security.SecretProtection.text(output.toString());
        if (safe.length() > 3500) safe = safe.substring(0, 3500) + "\n... protected diagnostic truncated ...";
        try { context.sink.write(context.requestId, phase, safe); }
        catch (RuntimeException ignored) { /* Diagnostic collection must never mask validation. */ }
    }

    private static String valid(String value) { return value == null || value.trim().isEmpty() ? null : value; }

    private static final class Context {
        final String requestId, packageId, environment, sourceRole;
        volatile String sourceRevision;
        final Sink sink;
        final AtomicInteger logged = new AtomicInteger();
        Context(String requestId, String packageId, String environment, String sourceRole, String sourceRevision, Sink sink) {
            this.requestId = requestId; this.packageId = packageId; this.environment = environment;
            this.sourceRole = sourceRole == null ? "unknown" : sourceRole; this.sourceRevision = sourceRevision; this.sink = sink;
        }
    }
}
