package att.logging;

import att.security.SecretProtection;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;

/** Shared bounded stack rendering for operational and Case logs. */
public final class SafeExceptionRenderer {
    public static final int DEFAULT_MAX_CHARS=16000;
    public static final int DEFAULT_MAX_LINES=180;
    private static final int MAX_THROWABLES=16;
    private static final int MAX_MESSAGE_CHARS=4000;

    private SafeExceptionRenderer() { }

    public static String boundedStackTrace(Throwable error,Collection<String> secrets) {
        return boundedStackTrace(error,secrets,DEFAULT_MAX_CHARS,DEFAULT_MAX_LINES);
    }

    public static String boundedStackTrace(Throwable error,Collection<String> secrets,int maxChars,int maxLines) {
        if(error==null)return "";
        int characterLimit=Math.max(256,maxChars),lineLimit=Math.max(1,maxLines);
        // Render per throwable instead of printStackTrace into one capped buffer:
        // a sequential cap cuts the tail, which is exactly where "Caused by:"
        // lives after the main and suppressed stacks repeat the full frame list.
        List<Section> sections=new ArrayList<Section>();
        collect(error,"",sections,new IdentityHashMap<Throwable,Boolean>());
        int framesPerSection=Math.max(1,(lineLimit-sections.size())/Math.max(1,sections.size()));
        StringBuilder raw=new StringBuilder();
        boolean truncated=false;
        for(Section section:sections) {
            if(raw.length()>0)raw.append('\n');
            raw.append(section.header);
            int frames=Math.min(section.frames.size(),framesPerSection);
            for(int index=0;index<frames;index++)raw.append('\n').append(section.frames.get(index));
            if(frames<section.frames.size()) {
                truncated=true;
                raw.append('\n').append(section.indent).append("\t... ")
                        .append(section.frames.size()-frames).append(" more");
            }
        }
        String safe=att.server.api.internal.DiagnosticSanitizer.redactAbsolutePaths(
                SecretProtection.text(raw.toString(),secrets==null?Collections.<String>emptyList():secrets));
        // Final bound: keep every header line (exception, Suppressed, Caused by)
        // and fill remaining budget with frames in order.
        String[] lines=safe.split("\\r?\\n",-1);
        List<Integer> headers=new ArrayList<Integer>();
        for(int index=0;index<lines.length;index++)
            if(!lines[index].trim().startsWith("at "))headers.add(index);
        boolean[] keep=new boolean[lines.length];
        int kept=0,length=0;
        for(int index:headers) {
            if(kept>=lineLimit||length+lines[index].length()+1>characterLimit)break;
            keep[index]=true;kept++;length+=lines[index].length()+1;
        }
        for(int index=0;index<lines.length;index++) {
            if(keep[index])continue;
            if(kept>=lineLimit||length+lines[index].length()+1>characterLimit) { truncated=true; continue; }
            keep[index]=true;kept++;length+=lines[index].length()+1;
        }
        StringBuilder result=new StringBuilder();
        for(int index=0;index<lines.length;index++) {
            if(!keep[index])continue;
            if(result.length()>0)result.append('\n');
            result.append(lines[index]);
        }
        if(truncated)result.append("\n... stack trace truncated ...");
        return result.toString();
    }

    private static void collect(Throwable error,String prefix,List<Section> sections,
                                IdentityHashMap<Throwable,Boolean> seen) {
        if(error==null||sections.size()>=MAX_THROWABLES||seen.put(error,Boolean.TRUE)!=null)return;
        String indent=prefix.startsWith("Suppressed")?"\t":"";
        String message=error.getMessage();
        if(message!=null&&message.length()>MAX_MESSAGE_CHARS)
            message=message.substring(0,MAX_MESSAGE_CHARS)+"...";
        String header=indent+prefix+error.getClass().getName()+(message==null?"":": "+message);
        List<String> frames=new ArrayList<String>();
        for(StackTraceElement frame:error.getStackTrace())
            frames.add(indent+"\tat "+frame);
        sections.add(new Section(header,frames,indent));
        for(Throwable suppressed:error.getSuppressed())
            collect(suppressed,"Suppressed: ",sections,seen);
        collect(error.getCause(),"Caused by: ",sections,seen);
    }

    private static final class Section {
        final String header;
        final List<String> frames;
        final String indent;
        Section(String header,List<String> frames,String indent) {
            this.header=header;this.frames=frames;this.indent=indent;
        }
    }
}
