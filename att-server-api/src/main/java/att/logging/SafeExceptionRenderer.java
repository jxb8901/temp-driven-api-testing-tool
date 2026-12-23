package att.logging;

import att.security.SecretProtection;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.Writer;
import java.util.Collection;
import java.util.Collections;

/** Shared bounded stack rendering for operational and Case logs. */
public final class SafeExceptionRenderer {
    public static final int DEFAULT_MAX_CHARS=16000;
    public static final int DEFAULT_MAX_LINES=180;

    private SafeExceptionRenderer() { }

    public static String boundedStackTrace(Throwable error,Collection<String> secrets) {
        return boundedStackTrace(error,secrets,DEFAULT_MAX_CHARS,DEFAULT_MAX_LINES);
    }

    public static String boundedStackTrace(Throwable error,Collection<String> secrets,int maxChars,int maxLines) {
        if(error==null)return "";
        int characterLimit=Math.max(256,maxChars),lineLimit=Math.max(1,maxLines);
        LimitedWriter buffer=new LimitedWriter(characterLimit+1);
        error.printStackTrace(new PrintWriter(buffer));
        String safe=att.server.api.internal.DiagnosticSanitizer.redactAbsolutePaths(
                SecretProtection.text(buffer.text(),secrets==null?Collections.<String>emptyList():secrets));
        String[] lines=safe.split("\\r?\\n",-1);
        StringBuilder result=new StringBuilder();
        int count=Math.min(lines.length,lineLimit);
        for(int index=0;index<count;index++) {
            if(result.length()+lines[index].length()+1>characterLimit)break;
            if(result.length()>0)result.append("\\n");
            result.append(lines[index]);
        }
        if(buffer.truncated()||count<lines.length||result.length()<safe.length())result.append("\\n... stack trace truncated ...");
        return result.toString();
    }

    /** Limits the first rendering pass as well as the final text so a large exception cannot allocate an unbounded buffer. */
    private static final class LimitedWriter extends Writer {
        private final int limit;
        private final StringBuilder value=new StringBuilder();
        private boolean truncated;
        LimitedWriter(int limit){this.limit=limit;}
        @Override public void write(char[] chars,int offset,int length) {
            int remaining=limit-value.length();
            int accepted=Math.max(0,Math.min(remaining,length));
            if(accepted>0)value.append(chars,offset,accepted);
            if(accepted<length)truncated=true;
        }
        @Override public void write(String text,int offset,int length) {
            int remaining=limit-value.length();
            int accepted=Math.max(0,Math.min(remaining,length));
            if(accepted>0)value.append(text,offset,offset+accepted);
            if(accepted<length)truncated=true;
        }
        @Override public void write(int character) {
            if(value.length()<limit)value.append((char)character);else truncated=true;
        }
        @Override public void flush() { }
        @Override public void close() throws IOException { }
        String text(){return value.toString();}
        boolean truncated(){return truncated;}
    }
}
