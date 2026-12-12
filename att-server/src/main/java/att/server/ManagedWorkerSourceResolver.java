package att.server;

import att.server.api.WorkerRequest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * Resolves canonical Package and Config roots only from a durable {@code OWNED} managed source.
 * This component does not enqueue Jobs, start a Worker, or enable managed-direct isolation.
 */
final class ManagedWorkerSourceResolver {
    /**
     * {@code filePlansSha256}/{@code filePlansSize} are the durable ownership identity
     * verified against the owned tree during resolution; {@code filePlansPath} is null
     * only when no plans were approved. Prelaunch must compare any Worker-request
     * checksum against this identity, not recompute trust from the payload.
     */
    record ResolvedManagedWorkerSource(ManagedWorkerSourceHandoff handoff, Path storeRoot,
                                       Path managedTree, Path packageRoot, Path configRoot,
                                       Path configPath, Path filePlansPath,
                                       String filePlansSha256, long filePlansSize) { }

    private ManagedWorkerSourceResolver() { }

    static boolean requested(WorkerRequest request) {
        return request != null && (request.managedSourceHandle != null || request.managedSourceDigest != null);
    }

    static ResolvedManagedWorkerSource resolve(ManagedSourcePromotionStore store,
            ManagedWorkerSourceHandoff handoff, LiveSourceIdentity.ValidatedExecutionIdentity approval,
            String admissionIntentDigest, ManagedSourcePromotionStore.DurableOwnershipPort h2)
            throws IOException {
        Objects.requireNonNull(store, "managed-source store");
        Objects.requireNonNull(handoff, "managed Worker handoff");
        Objects.requireNonNull(approval, "validated approval");
        Objects.requireNonNull(h2, "durable H2 ownership port");
        if (!handoff.sourceDigest().equals(approval.sourceDigest()))
            throw new IOException("Managed Worker source digest does not match the approved identity");

        ManagedSourcePromotionStore.FinalizedCandidate candidate =
                new ManagedSourcePromotionStore.FinalizedCandidate(
                        handoff.jobId(), handoff.handle(), handoff.sourceDigest(),
                        handoff.filePlansSha256(), handoff.filePlansSize());
        store.verifyOwnedCapture(candidate, approval, admissionIntentDigest, h2);

        Path storeRoot = store.storeRoot();
        Path managedTree = store.ownedManagedTree(handoff.handle());
        if (!managedTree.startsWith(storeRoot))
            throw new IOException("Owned managed-source tree escaped the managed store");
        Path packageRoot = requiredChildDirectory(managedTree.resolve("package"), managedTree, "Package");
        Path configRoot = requiredChildDirectory(managedTree.resolve("config"), managedTree, "Config");
        Path configPath = configRoot.resolve(approval.globalConfigPath()).normalize();
        if (!configPath.startsWith(configRoot) || Files.isSymbolicLink(configPath)
                || !Files.isRegularFile(configPath, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Owned managed Config file is unavailable");
        Path filePlansPath = null;
        if (handoff.filePlansSha256() != null) {
            Path plans = managedTree.resolve(ManagedSourcePromotionStore.FILE_PLANS_NAME);
            if (Files.isSymbolicLink(plans) || !Files.isRegularFile(plans, LinkOption.NOFOLLOW_LINKS)
                    || !plans.toRealPath().getParent().equals(managedTree))
                throw new IOException("Owned managed file plans are unavailable");
            filePlansPath = plans.toRealPath();
        }
        return new ResolvedManagedWorkerSource(handoff, storeRoot, managedTree, packageRoot,
                configRoot, configPath.toRealPath(), filePlansPath,
                handoff.filePlansSha256(), handoff.filePlansSize());
    }

    /**
     * Validates trusted resolution and output separation, then refuses managed-direct launch.
     * Isolation remains unproven, so this method never returns a Worker command.
     */
    static List<String> prepareDispatch(ManagedSourcePromotionStore store,
            ManagedWorkerSourceHandoff handoff, LiveSourceIdentity.ValidatedExecutionIdentity approval,
            String admissionIntentDigest, ManagedSourcePromotionStore.DurableOwnershipPort h2,
            List<String> workerCommand, Path outputDirectory) throws IOException {
        ResolvedManagedWorkerSource resolved = resolve(store, handoff, approval, admissionIntentDigest, h2);
        if (workerCommand == null || workerCommand.isEmpty())
            throw new IllegalArgumentException("A Worker command is required");
        Path output = requiredDirectory(outputDirectory, "Worker output directory");
        if (overlaps(resolved.storeRoot(), output) || overlaps(resolved.managedTree(), output))
            throw new IOException("Worker output overlaps the managed store or owned source tree");
        throw new IOException("Managed-direct Worker dispatch is unavailable until trusted Job ownership, full managed-store confidentiality, and per-Job output boundaries are enforced");
    }

    private static Path requiredChildDirectory(Path child, Path parent, String label) throws IOException {
        Path directory = requiredDirectory(child, "owned managed " + label + " root");
        if (!directory.getParent().equals(parent))
            throw new IOException("Owned managed " + label + " root is not a direct child of the owned tree");
        return directory;
    }

    private static Path requiredDirectory(Path path, String label) throws IOException {
        if (path == null || Files.isSymbolicLink(path))
            throw new IOException("The " + label + " is unavailable");
        Path real = path.toRealPath();
        if (!Files.isDirectory(real, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("The " + label + " is unavailable");
        return real;
    }

    private static boolean overlaps(Path left, Path right) {
        return left.startsWith(right) || right.startsWith(left);
    }
}
