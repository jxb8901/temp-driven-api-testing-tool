package att.server;

import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Emits an in-process thread dump when an isolated restart probe stalls. */
final class RestartProbeThreadDump implements AutoCloseable {
    private static final long DUMP_AFTER_SECONDS = 10;

    private final Thread watchdog;
    private volatile boolean closed;

    private RestartProbeThreadDump(String label) {
        watchdog = new Thread(() -> {
            try {
                TimeUnit.SECONDS.sleep(DUMP_AFTER_SECONDS);
                if (!closed) dump(label);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }, "restart-probe-thread-dump");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    static RestartProbeThreadDump after(String label) {
        return new RestartProbeThreadDump(label);
    }

    private static void dump(String label) {
        System.err.println("[restart-probe-thread-dump] " + label + " begin");
        Thread.getAllStackTraces().entrySet().stream()
                .sorted(Map.Entry.comparingByKey((left, right) -> left.getName().compareTo(right.getName())))
                .forEach(entry -> {
                    Thread thread = entry.getKey();
                    System.err.println("--- \"" + thread.getName() + "\" " + thread.getState() + " ---");
                    for (StackTraceElement frame : entry.getValue()) {
                        System.err.println("    at " + frame);
                    }
                });
        System.err.println("[restart-probe-thread-dump] " + label + " end");
        System.err.flush();
    }

    @Override
    public void close() {
        closed = true;
        watchdog.interrupt();
    }
}
