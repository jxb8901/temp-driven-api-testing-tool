package att.server;

import att.exec.SourceSnapshotIsolation;
import att.server.api.WorkerRequest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * Resolves canonical Package and Config roots only from a durable {@code OWNED} managed source
 * and prepares the isolated Worker dispatch for it. This component does not enqueue Jobs or
 * start a Worker; {@code ServerRuntime} owns the default-off, package-allowlisted manual Case
 * RUN route and the surrounding admission, queue, process-fence and terminal cleanup lifecycle.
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

    /** A verified managed dispatch: the isolated command plus the resolution it was built from. */
    record PreparedManagedDispatch(List<String> command, ResolvedManagedWorkerSource resolved) { }

    /**
     * Prepares one managed Worker launch from durable ownership: resolves and re-verifies the
     * owned tree (including the durable file-plan identity), builds the OS-isolated command
     * mounting that tree read-only at {@code /att-managed-source} and the Job output at
     * {@code /att-output}, and only then populates {@code request} as a v3 managed envelope
     * from the durable identity — never from a checksum recomputed over the payload.
     *
     * <p>Fail-closed boundaries: recorded-absent file plans are rejected because the Worker
     * managed stage requires the approved {@code file-plans.bin}; output overlapping the store
     * is rejected; non-Linux platforms and a missing bubblewrap are rejected by the isolation
     * layer. For managed v3 the execution revision is the approved mounted source digest, so
     * a request already carrying a different revision (for example the legacy Package index
     * revision, in either revision field) is rejected rather than overwritten, and an absent
     * revision is populated from the durable source digest. {@code expectedSchemaRegistryDigest}
     * is left untouched for the caller, as in {@code ownedCaseRunRequest}. On any failure
     * {@code request} is left unpopulated. This prepares a launch; it does not start the
     * Worker, and callers must still fence queue admission and own terminal cleanup.
     */
    static PreparedManagedDispatch prepareDispatch(ManagedSourcePromotionStore store,
            ManagedWorkerSourceHandoff handoff, LiveSourceIdentity.ValidatedExecutionIdentity approval,
            String admissionIntentDigest, ManagedSourcePromotionStore.DurableOwnershipPort h2,
            WorkerRequest request, List<String> workerCommand, Path outputDirectory,
            SourceSnapshotIsolation.ProtectedRoots protectedRoots) throws IOException {
        Objects.requireNonNull(request, "Worker request");
        Objects.requireNonNull(protectedRoots, "protected Worker roots");
        ResolvedManagedWorkerSource resolved = resolve(store, handoff, approval, admissionIntentDigest, h2);
        if (workerCommand == null || workerCommand.isEmpty())
            throw new IllegalArgumentException("A Worker command is required");
        if (!handoff.jobId().equals(request.jobId))
            throw new IOException("Managed Worker handoff does not belong to this Job");
        if (resolved.filePlansSha256() == null || resolved.filePlansPath() == null)
            throw new IOException("Managed Worker dispatch requires approved compiled file plans");
        // A request already assembled from durable ownership (e.g. ownedCaseRunRequest)
        // must carry that exact identity; a substituted handle/digest/checksum is
        // rejected rather than silently overwritten with the durable values. The same
        // holds for the execution revision: for managed v3 it is the approved mounted
        // source digest, not the legacy Package index revision, in either revision field.
        if ((request.managedSourceHandle != null
                    && !request.managedSourceHandle.equals(handoff.handle()))
                || (request.managedSourceDigest != null
                    && !request.managedSourceDigest.equals(handoff.sourceDigest()))
                || (request.managedFilePlansSha256 != null
                    && !request.managedFilePlansSha256.equals(resolved.filePlansSha256()))
                || (request.expectedExecutionRevisionDigest != null
                    && !request.expectedExecutionRevisionDigest.equals(handoff.sourceDigest()))
                || (request.expectedRevisionDigest != null
                    && !request.expectedRevisionDigest.equals(handoff.sourceDigest())))
            throw new IOException("Managed Worker request identity does not match durable ownership");
        Path output = requiredDirectory(outputDirectory, "Worker output directory");
        if (overlaps(resolved.storeRoot(), output) || overlaps(resolved.managedTree(), output))
            throw new IOException("Worker output overlaps the managed store or owned source tree");

        List<String> command = SourceSnapshotIsolation.wrapManaged(
                workerCommand, resolved.managedTree(), output, protectedRoots);

        Path relativeConfig = resolved.configRoot().relativize(resolved.configPath());
        request.protocolVersion = WorkerRequest.MANAGED_SOURCE_PROTOCOL;
        request.managedSourceHandle = handoff.handle();
        request.managedSourceDigest = handoff.sourceDigest();
        request.managedFilePlansSha256 = resolved.filePlansSha256();
        // v3 Workers verify the selected mounted closure digest. The legacy Package index
        // revision can include unrelated resources that were intentionally not captured.
        request.setExpectedExecutionRevisionDigest(handoff.sourceDigest());
        request.packageRoot = SourceSnapshotIsolation.MANAGED_SOURCE_MOUNT + "/package";
        request.config = SourceSnapshotIsolation.MANAGED_SOURCE_MOUNT + "/config/"
                + relativeConfig.toString().replace('\\', '/');
        request.outputDirectory = SourceSnapshotIsolation.MANAGED_OUTPUT_MOUNT;
        request.registeredPackageId = approval.packageId();
        request.environment = approval.environment();
        request.sourceSnapshotArchivePath = null;
        request.sourceSnapshotArchiveSha256 = null;
        request.sourceSnapshotDirectory = null;
        request.sourceSnapshotConfigPath = null;
        return new PreparedManagedDispatch(command, resolved);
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
