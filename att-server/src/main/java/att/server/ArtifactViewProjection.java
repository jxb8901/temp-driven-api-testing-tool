package att.server;

import att.security.SecretProtection;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Projects a verified archive member for the single-entry UI view. The stored ZIP stays unchanged. */
final class ArtifactViewProjection {
    private static final int TEXT_LIMIT=16*1024*1024;
    private static final Set<String> TEXT_EXTENSIONS=Set.of(
            "txt","log","json","yaml","yml","xml","html","htm","css","csv","md");

    private ArtifactViewProjection() {}

    static byte[] project(ServerRuntime runtime,String id,String requested,String requester) throws Exception {
        byte[] verified=runtime.archiveEntry(id,requested,requester);
        String lower=requested.toLowerCase(Locale.ROOT);
        String extension=lower.substring(lower.lastIndexOf('.')+1);
        if("xlsx".equals(extension)||!TEXT_EXTENSIONS.contains(extension))return verified;
        if(verified.length>TEXT_LIMIT)
            throw new IllegalArgumentException("Artifact exceeds the safe text view limit (16 MiB)");
        String text;
        try {
            text=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(verified)).toString();
        } catch(CharacterCodingException invalid) {
            throw new IllegalArgumentException("Binary artifacts require the verified archive download");
        }
        if(text.indexOf('\0')>=0)
            throw new IllegalArgumentException("Binary artifacts require the verified archive download");

        Path outputRoot=runtime.outputDirectoryForJob(id);
        Path packageRoot=runtime.packageRootForJob(id);
        if("json".equals(extension)) {
            Object source=ServerRuntime.JSON.readValue(text,Object.class);
            JsonNode projected=ServerRuntime.JSON.valueToTree(SecretProtection.exportValue(source));
            projectNode(projected,outputRoot,packageRoot);
            return ServerRuntime.JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(projected);
        }
        if("yaml".equals(extension)||"yml".equals(extension)) {
            LoaderOptions loaderOptions=new LoaderOptions();
            loaderOptions.setAllowDuplicateKeys(false);
            loaderOptions.setMaxAliasesForCollections(0);
            loaderOptions.setNestingDepthLimit(64);
            loaderOptions.setCodePointLimit(TEXT_LIMIT);
            Object source=new Yaml(new SafeConstructor(loaderOptions)).load(text);
            JsonNode projected=ServerRuntime.JSON.valueToTree(SecretProtection.exportValue(source));
            projectNode(projected,outputRoot,packageRoot);
            DumperOptions dumperOptions=new DumperOptions();
            dumperOptions.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
            return new Yaml(dumperOptions).dump(ServerRuntime.JSON.convertValue(projected,Object.class))
                    .getBytes(StandardCharsets.UTF_8);
        }
        if("html".equals(extension)||"htm".equals(extension))
            text=redactHtml(text,outputRoot,packageRoot);
        else text=redactText(text,outputRoot,packageRoot);
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static void projectNode(JsonNode node,Path outputRoot,Path packageRoot) {
        if(node==null)return;
        if(node.isObject()) {
            ObjectNode object=(ObjectNode)node;
            List<String> names=new ArrayList<>();
            Iterator<String> fields=object.fieldNames();
            while(fields.hasNext())names.add(fields.next());
            for(String name:names) {
                JsonNode child=object.get(name);
                if(child!=null&&child.isTextual())object.set(name,TextNode.valueOf(redactText(
                        child.asText(),outputRoot,packageRoot)));
                else projectNode(child,outputRoot,packageRoot);
            }
        } else if(node.isArray()) {
            ArrayNode array=(ArrayNode)node;
            for(int i=0;i<array.size();i++) {
                JsonNode child=array.get(i);
                if(child.isTextual())array.set(i,TextNode.valueOf(redactText(child.asText(),outputRoot,packageRoot)));
                else projectNode(child,outputRoot,packageRoot);
            }
        }
    }

    private static String redactText(String value,Path outputRoot,Path packageRoot) {
        String safe=att.server.api.internal.DiagnosticSanitizer.redactText(value);
        safe=replacePathPrefix(safe,outputRoot,"artifact");
        return att.server.api.internal.DiagnosticSanitizer.redactAbsolutePaths(safe,packageRoot);
    }

    private static String replacePathPrefix(String value,Path root,String replacement) {
        if(value==null||value.isEmpty()||root==null)return value;
        String absolute=root.toAbsolutePath().normalize().toString();
        String[] prefixes={absolute,absolute.replace('\\','/'),absolute.replace('/','\\')};
        String safe=value;
        for(String prefix:prefixes) {
            safe=safe.replace(prefix+"/",replacement+"/");
            safe=safe.replace(prefix+"\\",replacement+"/");
            if(safe.equals(prefix))safe=replacement;
        }
        return safe;
    }

    private static String redactHtml(String html,Path outputRoot,Path packageRoot) throws Exception {
        Pattern pattern=Pattern.compile("(?is)<script\\b([^>]*)>(.*?)</script\\s*>");
        Matcher matcher=pattern.matcher(html);
        StringBuffer masked=new StringBuffer();
        java.util.LinkedHashMap<String,String> scripts=new java.util.LinkedHashMap<>();
        int index=0;
        while(matcher.find()) {
            String attributes=matcher.group(1);
            if(attributes.toLowerCase(Locale.ROOT).contains("application/json")) {
                Object source=ServerRuntime.JSON.readValue(matcher.group(2),Object.class);
                JsonNode projected=ServerRuntime.JSON.valueToTree(SecretProtection.exportValue(source));
                projectNode(projected,outputRoot,packageRoot);
                String json=ServerRuntime.JSON.writeValueAsString(projected);
                String replacement="<script"+attributes+">"+json+"</script>";
                matcher.appendReplacement(masked,Matcher.quoteReplacement(replacement));
                continue;
            }
            String token="__ATT_SCRIPT_BLOCK_"+index+"_"+UUID.randomUUID().toString().replace("-","")+"__";
            scripts.put(token,matcher.group());
            matcher.appendReplacement(masked,Matcher.quoteReplacement(token));
            index++;
        }
        matcher.appendTail(masked);
        String safe=redactText(masked.toString(),outputRoot,packageRoot);
        for(Map.Entry<String,String> script:scripts.entrySet())safe=safe.replace(script.getKey(),script.getValue());
        return safe;
    }
}
