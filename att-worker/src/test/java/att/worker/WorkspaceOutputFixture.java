package att.worker;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** Creates ordinary synthetic Case artifacts in the Worker-provided output workspace. */
public final class WorkspaceOutputFixture {
    private WorkspaceOutputFixture() {}

    public static void main(String[] args) throws Exception {
        Path output = Paths.get(args[0]).toAbsolutePath().normalize();
        Files.createDirectories(output);
        Files.write(output.resolve("request.xml"), "<request>synthetic</request>\n".getBytes(StandardCharsets.UTF_8));
        Files.write(output.resolve("response.json"), "{\"status\":\"ok\"}\n".getBytes(StandardCharsets.UTF_8));
        Files.write(output.resolve("tool-output.log"), "synthetic-tool-complete\n".getBytes(StandardCharsets.UTF_8));
        Path temporary = Files.createTempFile(output, "synthetic-case-", ".tmp");
        Files.write(temporary, "temporary workspace data\n".getBytes(StandardCharsets.UTF_8));
    }
}
