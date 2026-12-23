package att.server.api.internal;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Secret-safe projection for diagnostic text crossing the Worker protocol. */
public final class DiagnosticSanitizer {
    private static final Pattern URL=Pattern.compile("(?i)\\b[a-z][a-z0-9+.-]*://[^\\s<>\\\"]+");
    private static final Pattern QUOTED_ABSOLUTE_PATH=Pattern.compile("(['\\\"])((?:/[^\\r\\n'\\\"]+)|(?:[A-Za-z]:[\\\\/][^\\r\\n'\\\"]+)|(?:\\\\\\\\[^\\r\\n'\\\"]+))\\1");
    private static final Pattern ABSOLUTE_PATH_TOKEN=Pattern.compile("(?<![A-Za-z0-9_/:.$<\\\\])(?:[A-Za-z]:[\\\\/]|\\\\\\\\|/)[^\\s'\\\"<>|,;]+");

    private DiagnosticSanitizer() { }

    @SuppressWarnings("unchecked")
    public static Map<String,Object> sanitize(Map<?,?> source) {
        Object safe = att.security.SecretProtection.value(source);
        return safe instanceof Map ? (Map<String,Object>)safe : java.util.Collections.<String,Object>singletonMap("value", safe);
    }

    /** Secret-safe diagnostic projection that also replaces host-local paths in nested fields. */
    @SuppressWarnings("unchecked")
    public static Map<String,Object> safeDiagnostic(Map<?,?> source,Path packageRoot) {
        Object safe = att.security.SecretProtection.value(source);
        Object projected = projectDiagnosticValue(safe, packageRoot);
        return projected instanceof Map ? (Map<String,Object>)projected
                : java.util.Collections.<String,Object>singletonMap("value", projected);
    }

    private static Object projectDiagnosticValue(Object value,Path packageRoot) {
        if(value instanceof String) return redactAbsolutePaths((String)value,packageRoot);
        if(value instanceof Map<?,?>) {
            java.util.Map<String,Object> result=new java.util.LinkedHashMap<String,Object>();
            for(java.util.Map.Entry<?,?> entry:((Map<?,?>)value).entrySet())
                if(entry.getKey() instanceof String)result.put((String)entry.getKey(),projectDiagnosticValue(entry.getValue(),packageRoot));
            return result;
        }
        if(value instanceof Iterable<?>) {
            java.util.List<Object> result=new java.util.ArrayList<Object>();
            for(Object item:(Iterable<?>)value)result.add(projectDiagnosticValue(item,packageRoot));
            return result;
        }
        return value;
    }

    public static String redactText(String value) { return att.security.SecretProtection.text(value); }

    /** Hides host-local absolute paths while preserving URLs and the useful final path segment. */
    public static String redactAbsolutePaths(String value) {
        return redactAbsolutePaths(value, null);
    }

    /** Keeps package-relative locations actionable while hiding absolute host paths. */
    public static String redactAbsolutePaths(String value, Path packageRoot) {
        if(value==null||value.isEmpty())return value;
        Path safeRoot=canonicalRoot(packageRoot);
        // A complete location value can contain spaces; do not split it into free-text tokens.
        if(value.indexOf('\n')<0 && value.indexOf('\r')<0 && value.equals(value.trim())
                && (value.startsWith("/") || value.startsWith("\\\\") || value.matches("^[A-Za-z]:[\\\\/].*")))
            return safePathLabel(value,safeRoot);
        List<String> urls=new ArrayList<>();Matcher urlMatcher=URL.matcher(value);StringBuffer protectedValue=new StringBuffer();
        while(urlMatcher.find()) {
            String token="\u0001ATT_URL_"+urls.size()+"\u0002";urls.add(urlMatcher.group());
            urlMatcher.appendReplacement(protectedValue,Matcher.quoteReplacement(token));
        }
        urlMatcher.appendTail(protectedValue);
        String redacted=replacePaths(protectedValue.toString(),QUOTED_ABSOLUTE_PATH,true,safeRoot);
        redacted=replaceTextPathTokens(redacted,safeRoot);
        for(int i=0;i<urls.size();i++)redacted=redacted.replace("\u0001ATT_URL_"+i+"\u0002",urls.get(i));
        return redacted;
    }

    private static String replacePaths(String value,Pattern pattern,boolean quoted,Path packageRoot) {
        Matcher matcher=pattern.matcher(value);StringBuffer result=new StringBuffer();
        while(matcher.find()) {
            String path=quoted?matcher.group(2):matcher.group();
            String replacement=(quoted?matcher.group(1):"")+safePathLabel(path,packageRoot)+(quoted?matcher.group(1):"");
            matcher.appendReplacement(result,Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(result);return result.toString();
    }

    private static String replaceTextPathTokens(String value,Path packageRoot) {
        Matcher matcher=ABSOLUTE_PATH_TOKEN.matcher(value);StringBuffer result=new StringBuffer();
        while(matcher.find()) {
            String token=matcher.group();
            if(!looksLikePathToken(token,value,matcher.start())) {
                matcher.appendReplacement(result,Matcher.quoteReplacement(token));
                continue;
            }
            matcher.appendReplacement(result,Matcher.quoteReplacement(safePathLabel(token,packageRoot)));
        }
        matcher.appendTail(result);return result.toString();
    }

    private static boolean looksLikePathToken(String token,String text,int start) {
        // A slash by itself and single-segment units such as "rate /s" are ordinary prose.
        // Real inline paths usually have a second separator or filename suffix. Keep
        // single-segment paths when their surrounding text names a path operation.
        if(token.indexOf('/',1)>=0||token.indexOf('\\',1)>=0||token.matches("(?i).+\\.[a-z0-9]{1,12}"))return true;
        String prefix=text.substring(Math.max(0,start-64),start).toLowerCase(java.util.Locale.ROOT).trim();
        return prefix.matches("(?s).*(?:\\bpath|\\bfile|\\bdirectory|\\bfolder|\\bsource|\\bdestination|\\broot|\\bworking directory|\\bread|\\bopen|\\bwrite|\\bcreate|\\bresolve|\\bat|\\bfrom|\\bunder)\\s*(?:is\\s*)?[:=]?\\s*");
    }

    private static String safePathLabel(String value,Path packageRoot) {
        if(packageRoot==null)return externalBasename(value);
        try {
            Path candidate=Paths.get(value);
            if(!candidate.isAbsolute())return externalBasename(value);
            Path root=packageRoot;
            if(root==null)return externalBasename(value);
            Path absolute=candidate.toAbsolutePath().normalize();
            List<Path> suffix=new ArrayList<>();
            Path existing=absolute;
            while(existing!=null&&!Files.exists(existing)) {
                Path name=existing.getFileName();
                if(name!=null)suffix.add(0,name);
                existing=existing.getParent();
            }
            if(existing==null)return externalBasename(value);
            Path resolved=existing.toRealPath();
            for(Path part:suffix)resolved=resolved.resolve(part);
            resolved=resolved.normalize();
            if(!resolved.startsWith(root))return externalBasename(value);
            Path relative=root.relativize(resolved);
            return relative.toString().isEmpty()?"$ATT_PACKAGE_ROOT":relative.toString().replace('\\','/');
        } catch(IOException|IllegalArgumentException failure) {
            return externalBasename(value);
        }
    }

    private static Path canonicalRoot(Path root) {
        if(root==null)return null;
        try { return root.toRealPath(); }
        catch(IOException failure) { return root.toAbsolutePath().normalize(); }
    }

    private static String externalBasename(String value) {
        if(value==null||value.isEmpty())return "$EXTERNAL";
        int end=value.length();while(end>0&&(value.charAt(end-1)=='/'||value.charAt(end-1)=='\\'))end--;
        int separator=Math.max(value.lastIndexOf('/',end-1),value.lastIndexOf('\\',end-1));
        String name=value.substring(separator+1,end);
        return name.isEmpty()?"$EXTERNAL":"$EXTERNAL/"+name;
    }

    public static Object sanitizeValue(Object value) { return att.security.SecretProtection.value(value); }
}
