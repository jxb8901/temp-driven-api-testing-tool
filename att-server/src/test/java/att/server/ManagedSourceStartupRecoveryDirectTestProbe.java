package att.server;

import java.nio.file.Path;

/** Runs selected long startup recovery tests in a killable, isolated JVM. */
public final class ManagedSourceStartupRecoveryDirectTestProbe {
    private ManagedSourceStartupRecoveryDirectTestProbe() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("Expected temporary directory and test scenario");
        ManagedSourceStartupRecoveryTest test = new ManagedSourceStartupRecoveryTest();
        test.temp = Path.of(args[0]);
        System.out.println("[restart-probe] direct test start " + args[1]);
        System.out.flush();
        try (RestartProbeThreadDump ignored = RestartProbeThreadDump.after("direct " + args[1])) {
            switch (args[1]) {
                case "cleanup-retry" ->
                        test.interruptedReleaseRetriesAfterPartialTreeAndManifestDeletionFailureBody();
                case "startup-terminal" -> test.startupInitiatesTerminalReleaseButNeverInfersNonDispatchBody();
                default -> throw new IllegalArgumentException("Unknown test scenario: " + args[1]);
            }
        }
        System.out.println("[restart-probe] direct test complete " + args[1]);
        System.out.flush();
    }
}
