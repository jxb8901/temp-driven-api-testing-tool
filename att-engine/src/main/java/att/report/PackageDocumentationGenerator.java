/* Author: Jeffrey + ChatGPT */
package att.report;

import att.Version;
import att.config.FrameworkConfig;
import att.config.DbHelperConfig;
import att.config.SuiteConfigResolver;
import att.config.ToolArgumentConfig;
import att.config.ToolConfig;
import att.core.CaseRuntimeContext;
import att.core.StageCaseData;
import att.core.TestCase;
import att.template.TemplateAction;
import att.template.UnifiedTemplateEngine;
import org.yaml.snakeyaml.Yaml;

import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.LinkedHashSet;
import java.util.stream.Stream;

/** Generates offline JavaDoc-like testcase/template/tool reference pages. */
public final class PackageDocumentationGenerator {
    /** Generates the one self-contained, searchable package reference. */
    public Path generate(Path projectRoot, FrameworkConfig config) throws Exception {
        Path output = projectRoot.resolve("build/docs");
        GeneratedOutputCleaner.deleteDirectory(output);
        Files.createDirectories(output);
        String controls = "<nav><a href='#flows'>Flows</a><a href='#tools'>Tools</a><a href='#dbhelpers'>DB helpers</a><a href='#builtins'>Built-ins</a><input id='search' type='search' placeholder='Search'></nav>";
        String single = page("ATT V" + Version.PRODUCT + " Single-page Reference", "<header><h1>ATT V" + Version.PRODUCT + " Package Reference</h1><p>Flows · Tools · DB helpers · Built-ins</p></header>" + controls
                + section("flows", flowPage(projectRoot, config))
                + section("tools", toolPage(config, new ArrayList<String>()))
                + section("dbhelpers", dbHelperPage(config))
                + section("builtins", builtInPage())
                + "<script>document.querySelector('#search').oninput=function(){for(const item of document.querySelectorAll('.doc-item'))item.hidden=!item.innerText.toLowerCase().includes(this.value.toLowerCase())}</script>");
        Path index = output.resolve("index.html");
        write(index, single);
        return index;
    }

    private String flowPage(Path root, FrameworkConfig config) throws Exception {
        StringBuilder body = new StringBuilder("<h1>Flows</h1><p>Static reusable Template Action groups using the calling Template Context.</p>");
        att.flow.FlowRegistry registry = new att.flow.FlowRegistry(root, config.templatesRoot());
        for (att.flow.FlowDefinition flow : registry.all()) {
            body.append("<section class=\"doc-item\" data-search=\"").append(escape((flow.id()+" "+flow.name()+" "+flow.description()).toLowerCase(java.util.Locale.ROOT))).append("\" id=\"").append(anchor(flow.id())).append("\"><h2>").append(escape(flow.id())).append("</h2><p>").append(escape(flow.description())).append("</p>");
            body.append("<h3>Actions</h3><table><tr><th>Action</th><th>Type</th><th>Target</th></tr>");
            for (TemplateAction action : flow.actions()) body.append("<tr><td>").append(escape(action.id())).append("</td><td>").append(escape(action.type())).append("</td><td>").append(escape("flow".equalsIgnoreCase(action.type()) ? action.use() : action.call())).append("</td></tr>");
            body.append("</table></section>");
        }
        return page("Flows", body.toString());
    }

    private String toolPage(FrameworkConfig config, List<String> search) {
        StringBuilder body = new StringBuilder("<h1>Tools</h1><p><a href=\"../index.html\">Home</a></p><div class=\"index\"><strong>Index:</strong> ");
        for (ToolConfig tool : config.tools().values()) body.append("<a href=\"#").append(anchor(tool.key())).append("\">").append(escape(tool.key())).append("</a> ");
        body.append("</div>");
        String activeGroup = null;
        for (ToolConfig tool : config.tools().values()) {
            String group = tool.grouped() ? tool.groupId() : "";
            if (!group.equals(activeGroup)) {
                body.append("<h2 class=\"tool-group\">").append(group.isEmpty() ? "Global tools" : "Tool package: " + escape(group)).append("</h2>");
                activeGroup = group;
            }
            body.append("<section class=\"doc-item\" data-search=\"").append(escape((tool.key()+" "+tool.name()+" "+tool.description()).toLowerCase(java.util.Locale.ROOT))).append("\" data-tool=\"").append(escape(tool.key())).append("\" id=\"").append(anchor(tool.key())).append("\"><h3>").append(escape(tool.name())).append(" <code>").append(escape(tool.key())).append("</code></h3><p>").append(escape(tool.description())).append("</p><p>");
            if (tool.callBacked()) {
                body.append("call: <code>").append(escape(tool.call())).append("</code>");
                if (!tool.cache().isEmpty()) body.append("; cache.scope=").append(escape(tool.cache()));
            } else {
                body.append("command argv: <code>[\"").append(escape(joinEscaped(tool.commandArgv()))).append("\"]</code>");
                body.append("; output=").append(escape(tool.output()));
            }
            body.append("</p>");
            if (!tool.groupScriptArgv().isEmpty()) body.append("<p>group script argv: <code>[\"").append(escape(joinEscaped(tool.groupScriptArgv()))).append("\"]</code></p>");
            if (tool.ssh() != null) body.append("<p>SSH: <code>").append(escape(tool.ssh().destination())).append(":").append(tool.ssh().port()).append("</code></p>");
            if (!tool.sshHelper().isEmpty()) body.append("<p>SSH helper: <code>").append(escape(tool.sshHelper())).append("</code>; selection: <code>").append(escape(tool.sshSelectionStrategy().isEmpty() ? config.sshHelper(tool.sshHelper()).strategy() : tool.sshSelectionStrategy())).append("</code></p>");
            body.append("<table><tr><th>Key</th><th>Name</th><th>Description</th><th>Required</th><th>argName</th><th>argNameMode</th></tr>");
            for (ToolArgumentConfig arg : tool.arguments().values()) body.append("<tr><td>").append(escape(arg.key())).append("</td><td>").append(escape(arg.name())).append("</td><td>").append(escape(arg.description())).append("</td><td>").append(arg.required()).append("</td><td>").append(escape(arg.argName())).append("</td><td>").append(escape(arg.namedArgv() ? arg.argNameMode() : "")).append("</td></tr>");
            body.append("</table></section>"); search.add(tool.key()); search.add(tool.name()); search.add(tool.description());
        }
        return page("Tools", body.toString());
    }

    private String dbHelperPage(FrameworkConfig config) {
        StringBuilder body = new StringBuilder("<h1>DB helpers</h1><p>Connection credentials and properties are intentionally omitted.</p><div class=\"index\"><strong>Index:</strong> ");
        for (DbHelperConfig helper : config.dbHelpers().values()) {
            body.append("<a href=\"#dbhelper-").append(anchor(helper.id())).append("\">db.")
                    .append(escape(helper.id())).append("</a> ");
        }
        body.append("</div>");
        for (DbHelperConfig helper : config.dbHelpers().values()) {
            String searchable = (helper.id() + " " + helper.name() + " " + helper.description()).toLowerCase(java.util.Locale.ROOT);
            body.append("<section class=\"doc-item\" data-search=\"").append(escape(searchable))
                    .append("\" data-tool=\"db.").append(escape(helper.id())).append("\" id=\"dbhelper-")
                    .append(anchor(helper.id())).append("\"><h2>").append(escape(helper.name()))
                    .append(" <code>db.").append(escape(helper.id())).append("</code></h2><p>")
                    .append(escape(helper.description())).append("</p><table><tr><th>Read only</th><th>Driver class</th><th>Statement timeout</th><th>Transaction</th><th>Result limits</th></tr><tr><td>")
                    .append(helper.readOnly()).append("</td><td>").append(escape(helper.driverClass().isEmpty() ? "JDBC discovery" : helper.driverClass()))
                    .append("</td><td>").append(helper.timeoutSeconds()).append(" seconds</td><td>")
                    .append(escape(helper.transactionScope())).append(" / ").append(escape(helper.transactionOnEnd()))
                    .append("</td><td>rows=").append(helper.maxRows()).append(", cellBytes=").append(helper.maxCellBytes())
                    .append(", bytes=").append(helper.maxBytes()).append("</td></tr></table></section>");
        }
        return page("DB helpers", body.toString());
    }

    private String builtInPage() {
        String[][] functions = {{"str.upper","str.upper(value)","Convert text to upper case"},{"str.lower","str.lower(value)","Convert text to lower case"},{"str.trim","str.trim(value)","Trim surrounding whitespace"},{"str.ltrim","str.ltrim(value)","Trim leading whitespace"},{"str.rtrim","str.rtrim(value)","Trim trailing whitespace"},{"str.length","str.length(value)","Return text length"},{"str.concat","str.concat(first, ...)","Concatenate values"},{"str.substr","str.substr(value, start[, length])","Extract text using a zero-based index"},{"str.indexOf","str.indexOf(value, search[, fromIndex])","Return a zero-based text index"},{"str.contains","str.contains(value, search)","Test whether text contains a value"},{"str.startsWith","str.startsWith(value, prefix)","Test a text prefix"},{"str.endsWith","str.endsWith(value, suffix)","Test a text suffix"},{"str.replace","str.replace(value, target, replacement)","Replace literal text"},{"str.lpad","str.lpad(value, length[, pad])","Pad the left side of text"},{"str.rpad","str.rpad(value, length[, pad])","Pad the right side of text"},{"str.repeat","str.repeat(count, value)","Repeat a value count times"},{"date.sysdate","date.sysdate([format])","Return the optionally formatted system date"},{"date.systimestamp","date.systimestamp([format])","Return the optionally formatted system timestamp"},{"date.format","date.format(value, pattern[, zoneId])","Format an ISO-8601 date or timestamp"},{"date.add","date.add(value, amount, unit)","Add an amount to an ISO-8601 value"},{"misc.string","misc.string(value)","Convert a value to text"},{"misc.number","misc.number(value)","Normalize a number"},{"misc.boolean","misc.boolean(value)","Normalize a boolean"},{"misc.coalesce","misc.coalesce(first, ...)","Return the first non-blank value"},{"misc.nvl","misc.nvl(value, defaultValue)","Return the default for null or empty text"},{"misc.iif","misc.iif(condition, trueValue, falseValue)","Return one branch for a boolean condition"},{"misc.randomChoice","misc.randomChoice(first, ...)","Randomly return one of 1 to 1000 input values"},};
        StringBuilder body = new StringBuilder("<h1>Built-in functions</h1><p>Package-qualified names are canonical. Legacy flat names remain callable for compatibility.</p><div class=\"index\"><strong>Index:</strong> ");
        for (String[] fn : functions) body.append("<a href=\"#builtin-").append(anchor(fn[0])).append("\">").append(fn[0]).append("</a> ");
        body.append("</div>");
        for (String[] fn : functions) body.append("<section class=\"doc-item\" data-search=\"").append((fn[0]+" "+fn[2]).toLowerCase(java.util.Locale.ROOT)).append("\" data-tool=\"").append(fn[0]).append("\" id=\"builtin-").append(anchor(fn[0])).append("\"><h2>").append(fn[0]).append("</h2><p>").append(fn[2]).append("</p><p><code>#{").append(fn[1]).append("}</code></p></section>");
        return page("Built-in functions", body.toString());
    }

    private String select(String id, String label, Set<String> values) {
        StringBuilder html = new StringBuilder("<select id=\"").append(id).append("\"><option value=\"\">").append(label).append("</option>");
        for (String value : values) html.append("<option value=\"").append(escape(value)).append("\">").append(escape(value)).append("</option>");
        return html.append("</select>").toString();
    }

    private Map<String, Object> yaml(Path file) throws Exception {
        try (Reader reader = Files.newBufferedReader(file)) {
            Object value = att.config.YamlSupport.parser().load(reader); Map<String, Object> result = new LinkedHashMap<String, Object>();
            if (value instanceof Map) for (Map.Entry<?, ?> e : ((Map<?, ?>) value).entrySet()) result.put(String.valueOf(e.getKey()), e.getValue());
            return result;
        }
    }
    private List<Path> files(Path root, String suffix) throws Exception { if (!Files.isDirectory(root)) return Collections.emptyList(); List<Path> result = new ArrayList<Path>(); try (Stream<Path> s = Files.walk(root)) { s.filter(Files::isRegularFile).filter(p -> p.getFileName().toString().endsWith(suffix)).sorted().forEach(result::add); } return result; }
    private String section(String id, String document) {
        int marker = document.indexOf("<body>");
        String content = marker >= 0 ? document.substring(marker + 6, document.lastIndexOf("</body>")) : document;
        content = content.replace("../templates/index.html#", "#").replace("../tools/index.html#", "#").replace("../index.html", "#");
        return "<main><section id=\"" + id + "\"><article>" + content + "</article></section></main>";
    }
    private String page(String title, String body) { return "<!doctype html><html><head><meta charset=\"UTF-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>" + escape(title) + "</title><style>*{box-sizing:border-box}body{margin:0;padding:32px;max-width:1280px;margin:auto;background:radial-gradient(circle at top left,#172554,#070a12 42%);color:#e5e7eb;font:14px/1.55 Inter,-apple-system,BlinkMacSystemFont,'Segoe UI',sans-serif;min-height:100vh}h1{font-size:30px}h2{margin-top:32px;color:#bfdbfe}h3{color:#c7d2fe}a{color:#60a5fa}nav{position:sticky;top:0;z-index:20;display:flex;flex-direction:column;gap:10px;background:#080b16f5;border:1px solid #334155;border-radius:12px;padding:12px;box-shadow:0 12px 30px #0008}.index-links,.filters{display:flex;flex-wrap:wrap;gap:10px;align-items:center}input,select{padding:11px 14px;border-radius:10px;border:1px solid #334155;background:#0f172a;color:white;box-shadow:0 8px 24px #0005}input{width:min(520px,100%)}table{border-collapse:collapse;width:100%;background:#0f172acc;border:1px solid #334155;border-radius:12px;overflow:hidden}th,td{border-bottom:1px solid #26334a;padding:10px;text-align:left;vertical-align:top}th{color:#93c5fd;background:#111c31}.multiline{white-space:pre-wrap}section{margin-bottom:2rem}code{color:#a7f3d0}.index{padding:12px;background:#0f172a;border:1px solid #334155;border-radius:10px}.index a{margin-right:10px}@media(max-width:700px){body{padding:18px}table{font-size:12px}}</style></head><body>" + body + "</body></html>"; }
    private void write(Path path, String value) throws Exception { Files.write(path, value.getBytes(StandardCharsets.UTF_8)); }
    private String anchor(String value) { return HtmlSupport.id(value); }
    private String escape(String value) { return HtmlSupport.escape(value); }
    private String joinEscaped(List<String> values) { StringBuilder out = new StringBuilder(); for (String v : values) { if (out.length() > 0) out.append("\",\""); out.append(v.replace("\\", "\\\\").replace("\"", "\\\"")); } return out.toString(); }
}
