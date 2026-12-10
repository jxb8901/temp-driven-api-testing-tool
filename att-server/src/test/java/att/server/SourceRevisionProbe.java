package att.server;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Child JVM used to verify active-revision pinning across process boundaries. */
public final class SourceRevisionProbe {
    private SourceRevisionProbe() { }

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].startsWith("--")) {
            runMode(args);
            return;
        }
        Path data = Path.of(args[0]);
        Path source = Path.of(args[1]);
        Path done = Path.of(args[2]);
        Path result = Path.of(args[3]);
        Files.writeString(result, "running", StandardCharsets.UTF_8);
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier());
        transaction.registerRoot(ChangeSetPublisher.PACKAGE_SOURCE, "owner", source);
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(15);
        while (!Files.exists(done) && System.nanoTime() < deadline) {
            Path pinned = transaction.pin(ChangeSetPublisher.PACKAGE_SOURCE, "owner", source);
            String a = Files.readString(pinned.resolve("templates/a.yaml"), StandardCharsets.UTF_8);
            String b = Files.readString(pinned.resolve("templates/b.yaml"), StandardCharsets.UTF_8);
            if (!coherent(a, b)) {
                Files.writeString(result, "mixed:" + a + "/" + b, StandardCharsets.UTF_8);
                System.exit(3);
            }
            Thread.yield();
        }
        if (!Files.exists(done)) {
            Files.writeString(result, "timed-out", StandardCharsets.UTF_8);
            System.exit(4);
        }
        Files.writeString(result, "coherent", StandardCharsets.UTF_8);
    }

    private static void runMode(String[] args) throws Exception {
        switch (args[0]) {
            case "--publish-paused" -> publishPaused(args);
            case "--recover" -> recover(args);
            case "--collect" -> collect(args);
            case "--temporary-owner" -> temporaryOwner(args);
            default -> throw new IllegalArgumentException("Unknown source revision probe mode");
        }
    }

    private static void temporaryOwner(String[] args) throws Exception {
        Path data=Path.of(args[1]), packageRoot=Path.of(args[2]), configRoot=Path.of(args[3]), ready=Path.of(args[4]);
        var pkg=att.server.api.source.SourceManagementContracts.RevisionIdentity.of(
                att.server.api.source.SourceManagementContracts.RevisionKind.PACKAGE_SOURCE,"p",packageRoot.getFileName().toString());
        var config=att.server.api.source.SourceManagementContracts.RevisionIdentity.of(
                att.server.api.source.SourceManagementContracts.RevisionKind.CONFIG_SOURCE,"central-runtime-config",configRoot.getFileName().toString());
        var revisions=new att.server.api.source.SourceManagementContracts.RevisionSet(null,null,null,null,config,null,null,null,null,pkg,null);
        JobSourceClosureStore store=new JobSourceClosureStore(data);
        store.startTemporarySession();
        var draft=store.acquireRevisionPair(pkg,packageRoot,config,configRoot,store.temporaryOwner("draft"));
        store.markDraftQuiescent(draft.leaseId());
        Path busyRoot=Path.of(args[5]);
        var busyPackage=att.server.api.source.SourceManagementContracts.RevisionIdentity.of(
                att.server.api.source.SourceManagementContracts.RevisionKind.PACKAGE_SOURCE,"p",busyRoot.getFileName().toString());
        var busy=store.acquireRevisionPair(busyPackage,busyRoot,config,configRoot,store.temporaryOwner("draft"));
        store.markDraftQuiescent(busy.leaseId());
        busy.retain(store.temporaryOwner("admission"));
        store.registerSnapshot(pkg,ChangeSetPublisher.PACKAGE_SOURCE,packageRoot);
        store.registerSnapshot(config,ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,configRoot);
        var job=store.acquire(new att.server.api.source.SourceManagementContracts.SourceLeaseRequest("p","SIT",revisions,
                java.util.List.of("templates/use.yaml","config.yaml"),"job:J0000000000000099"));
        store.bindWorkerConfiguration(job.leaseId(),configRoot.resolve("config.yaml"));
        Files.writeString(ready,draft.leaseId()+"\n"+busy.leaseId());
        Thread.sleep(TimeUnit.MINUTES.toMillis(2));
    }

    private static void collect(String[] args) throws Exception {
        Path data=Path.of(args[1]), source=Path.of(args[2]), ready=Path.of(args[3]),
                proceed=Path.of(args[4]), result=Path.of(args[5]);
        SourceFileTransaction transaction=new SourceFileTransaction(data,new SourcePublicationBarrier());
        transaction.registerRoot(ChangeSetPublisher.PACKAGE_SOURCE,"owner",source);
        JobSourceClosureStore closures=new JobSourceClosureStore(data);
        Files.writeString(ready,"ready");
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
        while(!Files.exists(proceed)&&System.nanoTime()<deadline)Thread.sleep(10);
        if(!Files.exists(proceed))throw new java.io.IOException("Collector timed out");
        try(SourceRevisionStore.WriterLock ignored=transaction.lock(ChangeSetPublisher.PACKAGE_SOURCE,"owner",source)) {
            var retained=closures.retainedSourceRevisionIds(ChangeSetPublisher.PACKAGE_SOURCE,"owner");
            transaction.pruneUnreferencedRevisions(ChangeSetPublisher.PACKAGE_SOURCE,"owner",source,retained);
            Files.writeString(result,String.join(",",retained));
        }
    }

    private static void publishPaused(String[] args) throws Exception {
        Path data = Path.of(args[1]);
        Path source = Path.of(args[2]);
        Path ready = Path.of(args[3]);
        Path release = Path.of(args[4]);
        Path result = Path.of(args[5]);
        String pauseAt = args[6];
        SourceFileTransaction.FaultInjector injector = new SourceFileTransaction.FaultInjector() {
            private void pause() throws java.io.IOException {
                Files.writeString(ready, "ready", StandardCharsets.UTF_8);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                while (!Files.exists(release) && System.nanoTime() < deadline) {
                    try { Thread.sleep(10); }
                    catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new java.io.IOException("Paused publisher was interrupted", interrupted);
                    }
                }
                if (!Files.exists(release)) throw new java.io.IOException("Paused publisher timed out");
            }
            @Override public void beforeJournal() throws java.io.IOException {
                if ("pre-journal".equals(pauseAt)) pause();
            }
            @Override public void afterApply(int appliedCount) throws java.io.IOException {
                if ("candidate-delete".equals(pauseAt) && appliedCount == 1) pause();
            }
        };
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier(), injector);
        transaction.registerRoot(ChangeSetPublisher.PACKAGE_SOURCE, "owner", source);
        Path active = transaction.pin(ChangeSetPublisher.PACKAGE_SOURCE, "owner", source);
        Map<String, SourceFileTransaction.Write> writes = new LinkedHashMap<>();
        writes.put("templates/a.yaml", new SourceFileTransaction.Write("templates/a.yaml", bytes("new-a"), digest(bytes("old-a"))));
        writes.put("templates/b.yaml", new SourceFileTransaction.Write("templates/b.yaml", bytes("new-b"), digest(bytes("old-b"))));
        transaction.commit(ChangeSetPublisher.PACKAGE_SOURCE, "owner", active, "publisher",
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", writes, () -> { });
        Files.writeString(result, "published", StandardCharsets.UTF_8);
    }

    private static void recover(String[] args) throws Exception {
        Path data = Path.of(args[1]);
        Path source = Path.of(args[2]);
        Path started = Path.of(args[3]);
        Path proceed = Path.of(args[4]);
        Path result = Path.of(args[5]);
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier());
        // Prime this process's registration to cover recovery after normal server initialization.
        transaction.registerRoot(ChangeSetPublisher.PACKAGE_SOURCE, "owner", source);
        transaction.pin(ChangeSetPublisher.PACKAGE_SOURCE, "owner", source);
        Files.writeString(started, "started", StandardCharsets.UTF_8);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (!Files.exists(proceed) && System.nanoTime() < deadline) Thread.sleep(10);
        if (!Files.exists(proceed)) throw new java.io.IOException("Recovery probe timed out before reconciliation");
        int count = transaction.recover(Map.of(ChangeSetPublisher.PACKAGE_SOURCE + ":owner", source), ignored -> { });
        Files.writeString(result, "recovered:" + count, StandardCharsets.UTF_8);
    }

    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }
    private static String digest(byte[] value) throws Exception {
        return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
    }

    private static boolean coherent(String a, String b) {
        if (a.equals(b)) return true;
        return "old-a".equals(a) && "old-b".equals(b)
                || "new-a".equals(a) && "new-b".equals(b);
    }
}
