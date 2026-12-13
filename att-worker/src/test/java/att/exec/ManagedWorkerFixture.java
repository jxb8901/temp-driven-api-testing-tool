package att.exec;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

/** Test-only access to the same OS and sandbox discovery as the managed command planner. */
public final class ManagedWorkerFixture {
    private ManagedWorkerFixture() {}

    public static List<String> command(List<String> worker, Path tree, Path output,
                                       Path data, Path live, Path config, Path home) throws IOException {
        return SourceSnapshotIsolation.managedCommandPlan(worker, tree, output,
                new SourceSnapshotIsolation.ProtectedRoots(data, Collections.singletonList(live), config, home),
                System.getProperty("os.name"));
    }
}
