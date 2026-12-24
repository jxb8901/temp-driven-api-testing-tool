package att.template;

import att.Version;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A direct Tool uses the same call action as a Tool invoked inside a Flow. */
public final class DirectTool implements ActionSource {
    private final String id;
    private final Path source;
    private final List<TemplateAction> actions;

    public DirectTool(String id, Path source, String actionId, String call) {
        this.id = id;
        this.source = source;
        Map<String, Object> fields = new LinkedHashMap<String, Object>();
        fields.put("type", "tool");
        fields.put("call", call);
        actions = Collections.singletonList(new TemplateAction(actionId, fields, Version.TEMPLATE_SCHEMA));
    }

    public String name() { return id; }
    public Path directory() { return source.getParent(); }
    public Path sourceFile() { return source; }
    public List<TemplateAction> actions() { return actions; }
    public String templateSchemaVersion() { return Version.TEMPLATE_SCHEMA; }
}
