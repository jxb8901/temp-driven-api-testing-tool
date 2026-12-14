package att.server;

import java.nio.file.Path;

/** Runs the slow filesystem cleanup-retry test in a killable, isolated JVM. */
public final class ManagedSourceStartupRecoveryDirectTestProbe {
    private ManagedSourceStartupRecoveryDirectTestProbe() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Expected the JUnit temporary directory");
        ManagedSourceStartupRecoveryTest test = new ManagedSourceStartupRecoveryTest();
        test.temp = Path.of(args[0]);
        System.out.println("[restart-probe] direct cleanup test start");
        System.out.flush();
        test.interruptedReleaseRetriesAfterPartialTreeAndManifestDeletionFailureBody();
        System.out.println("[restart-probe] direct cleanup test complete");
        System.out.flush();
    }
}
