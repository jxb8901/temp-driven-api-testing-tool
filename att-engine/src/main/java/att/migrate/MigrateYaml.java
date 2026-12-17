/* Author: Jeffrey + ChatGPT */
package att.migrate;

import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** Writes migration artifacts as UTF-8 YAML maps. */
public final class MigrateYaml {
    private MigrateYaml() { }

    public static void write(Path file, Map<String, Object> document) throws IOException {
        Files.createDirectories(file.getParent());
        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        options.setPrettyFlow(true);
        options.setIndent(2);
        options.setIndicatorIndent(1);
        options.setDefaultScalarStyle(DumperOptions.ScalarStyle.PLAIN);
        String text = new Yaml(options).dump(document);
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
    }
}
