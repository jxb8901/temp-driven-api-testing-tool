package att.template;

import java.nio.file.Path;
import java.util.List;

/** Authored actions and their origin for validation, rendering and execution. */
public interface ActionSource {
    String name();
    Path directory();
    Path sourceFile();
    List<TemplateAction> actions();
    String templateSchemaVersion();
}
