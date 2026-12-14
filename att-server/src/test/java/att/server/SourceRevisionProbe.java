package att.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/** Child process used to verify read-only source refresh across process boundaries. */
public final class SourceRevisionProbe {
    private SourceRevisionProbe() { }

    public static void main(String[] args) throws Exception {
        Path data = Path.of(args[0]);
        Path source = Path.of(args[1]);
        Path done = Path.of(args[2]);
        Path result = Path.of(args[3]);
        Files.writeString(result, "running", StandardCharsets.UTF_8);
        SourceFileTransaction transaction = new SourceFileTransaction(data, new SourcePublicationBarrier());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (!Files.exists(done) && System.nanoTime() < deadline) {
            try {
                Path pinned = transaction.pin(SourceRevisionDomains.PACKAGE_SOURCE, "owner", source);
                String contents = Files.readString(pinned.resolve("templates/revision.yaml"));
                if (!coherent(contents)) {
                    Files.writeString(result, "partial-source-revision", StandardCharsets.UTF_8);
                    System.exit(3);
                }
            } catch (IOException concurrentRefresh) {
                if (concurrentRefresh.getMessage() == null
                        || !concurrentRefresh.getMessage().contains("changed while its revision was being imported"))
                    throw concurrentRefresh;
            }
            Thread.yield();
        }
        if (!Files.exists(done)) {
            Files.writeString(result, "timed-out", StandardCharsets.UTF_8);
            System.exit(4);
        }
        Files.writeString(result, "coherent", StandardCharsets.UTF_8);
    }

    private static boolean coherent(String contents) {
        String[] lines = contents.strip().split("\\R", -1);
        if (lines.length != 2) return false;
        return "old-a".equals(lines[0]) && "old-b".equals(lines[1])
                || lines[0].matches("pair-[0-9]+") && lines[0].equals(lines[1]);
    }
}
