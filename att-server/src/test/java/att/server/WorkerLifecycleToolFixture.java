package att.server;

/** Synthetic external Worker Tool used by packaged execution lifecycle tests. */
public final class WorkerLifecycleToolFixture {
    private WorkerLifecycleToolFixture() { }

    public static void main(String[] args) throws InterruptedException {
        if (args.length != 1) throw new IllegalArgumentException("Expected a duration in seconds");
        long durationSeconds = Long.parseLong(args[0]);
        if (durationSeconds < 0 || durationSeconds > 60) {
            throw new IllegalArgumentException("Fixture duration is outside the supported test range");
        }
        System.out.println("worker-lifecycle-fixture-started");
        System.out.flush();
        Thread.sleep(durationSeconds * 1000L);
    }
}
