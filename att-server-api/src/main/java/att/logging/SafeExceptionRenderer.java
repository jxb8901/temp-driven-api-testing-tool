package att.logging;

import att.security.SecretProtection;

import java.util.ArrayDeque;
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
    private static final int MAX_FRAME_CHARS=1024;
    private static final int MAX_CIRCULAR_MARKERS=4;
    private static final int MAX_CIRCULAR_MESSAGE_CHARS=128;
    // Bounds the graph walk used to select/count throwables, so counting the
    // omitted tail of a huge suppressed/cause graph is itself bounded work.
    // Beyond it the omission marker reports an "at least" count.
    private static final int MAX_TRAVERSAL_NODES=512;
    private static final String TRUNCATION_MARKER="... stack trace truncated ...";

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
        Selection selection=select(error);
        int sectionCount=selection.sections.size();
        int markerCount=selection.items.size()-sectionCount;
        // Only frames that can appear in the bounded output are ever turned
        // into Strings. Retained element references per section are likewise
        // capped by the line/character budgets, however deep the real stack is.
        int retainPerSection=Math.max(0,Math.min(lineLimit,characterLimit/16+1));
        long totalFrames=0L;
        boolean longMessage=false;
        for(Section section:selection.sections) {
            loadFrames(section,retainPerSection);
            totalFrames+=section.totalFrames;
            section.message=section.error.getMessage();
            if(section.message!=null&&section.message.length()>MAX_MESSAGE_CHARS)longMessage=true;
        }
        int baseMustLines=sectionCount+markerCount;
        boolean needsMarker=selection.truncated||longMessage
                ||totalFrames>Math.max(0,lineLimit-baseMustLines);
        int frameBudget=Math.max(0,Math.min(retainPerSection,
                lineLimit-baseMustLines-(needsMarker?1:0)));
        allocateFrames(selection.sections,frameBudget);
        if(needsMarker)makeRoomForMoreLines(selection.sections,baseMustLines,lineLimit);
        // Stringify only the allocated frames, then size the header budget
        // from what the frames actually need: headers keep at least half the
        // character budget, and use more of it when the frames are short.
        boolean truncated=selection.truncated;
        long frameChars=0L;
        for(Section section:selection.sections) {
            section.frameLines=new ArrayList<String>(section.allocatedFrames);
            for(int index=0;index<section.allocatedFrames;index++) {
                String line=frameLine(section,section.retained.get(index));
                if(section.frameTruncated)truncated=true;
                section.frameLines.add(line);
                frameChars+=line.length()+1L;
            }
            if(section.allocatedFrames<section.totalFrames)truncated=true;
        }
        long markerReserve=(long)markerCount*192L+TRUNCATION_MARKER.length()+1L;
        long headerBudget=Math.max(characterLimit/2L,
                Math.min((long)characterLimit-markerReserve,
                        characterLimit-markerReserve-frameChars));
        int headerCap=sectionCount==0?MAX_MESSAGE_CHARS
                :(int)Math.max(16L,headerBudget/sectionCount);
        StringBuilder raw=new StringBuilder();
        for(DisplayItem item:selection.items) {
            if(raw.length()>0)raw.append('\n');
            if(item.section==null) {
                raw.append(item.marker);
                continue;
            }
            Section section=item.section;
            raw.append(header(section,headerCap));
            if(section.headerTruncated)truncated=true;
            for(String line:section.frameLines)raw.append('\n').append(line);
            if(section.allocatedFrames<section.totalFrames)
                raw.append('\n').append(section.indent).append("\t... ")
                        .append(section.totalFrames-section.allocatedFrames).append(" more");
        }
        String safe=att.server.api.internal.DiagnosticSanitizer.redactAbsolutePaths(
                SecretProtection.text(raw.toString(),secrets==null?Collections.<String>emptyList():secrets));
        return applyFinalBound(safe,characterLimit,lineLimit,truncated);
    }

    /**
     * Choose which throwables get a section. The primary cause chain is
     * reserved first, so any number of suppressed failures can never push the
     * "Caused by:" chain out of the {@link #MAX_THROWABLES} slots; remaining
     * slots fill in conventional display order (a throwable, its suppressed
     * subtree, then its cause). Throwables that do not fit, and repeated or
     * circular references, are reported with explicit markers instead of
     * being silently dropped. Display order stays conventional even though
     * selection priority does not.
     */
    private static Selection select(Throwable error) {
        IdentityHashMap<Throwable,Section> selected=new IdentityHashMap<Throwable,Section>();
        List<Section> causeChain=new ArrayList<Section>();
        IdentityHashMap<Throwable,Boolean> unreservedCauses=new IdentityHashMap<Throwable,Boolean>();
        IdentityHashMap<Throwable,Boolean> chainSeen=new IdentityHashMap<Throwable,Boolean>();
        Throwable circularCause=null;
        boolean causeWalkCapped=false;
        IdentityHashMap<Throwable,Throwable> causeCache=new IdentityHashMap<Throwable,Throwable>();
        Throwable current=error;
        String prefix="";
        for(int step=0;current!=null;step++) {
            if(chainSeen.containsKey(current)) { circularCause=current; break; }
            if(step>=MAX_TRAVERSAL_NODES) { causeWalkCapped=true; break; }
            chainSeen.put(current,Boolean.TRUE);
            if(selected.size()<MAX_THROWABLES) {
                Section section=new Section(current,prefix,"",true);
                selected.put(current,section);
                causeChain.add(section);
            } else {
                unreservedCauses.put(current,Boolean.TRUE);
            }
            Throwable next=current.getCause();
            causeCache.put(current,next);
            current=next;
            prefix="Caused by: ";
        }

        List<DisplayItem> items=new ArrayList<DisplayItem>();
        List<Section> displaySections=new ArrayList<Section>();
        IdentityHashMap<Throwable,Boolean> visited=new IdentityHashMap<Throwable,Boolean>();
        IdentityHashMap<Throwable,Boolean> circularEncountered=new IdentityHashMap<Throwable,Boolean>();
        int omitted=0,circular=0,circularMarkers=0;
        boolean omittedAtLeast=causeWalkCapped;
        ArrayDeque<Frame> stack=new ArrayDeque<Frame>();
        stack.push(new Frame(error,"",""));
        int pops=0;
        while(!stack.isEmpty()) {
            if(pops>=MAX_TRAVERSAL_NODES) {
                // Count what is left on the stack (distinct identities only);
                // their subtrees are uncounted, hence "at least".
                IdentityHashMap<Throwable,Boolean> counted=new IdentityHashMap<Throwable,Boolean>();
                for(Frame frame:stack) {
                    if(frame.error==null||counted.containsKey(frame.error))continue;
                    counted.put(frame.error,Boolean.TRUE);
                    if(visited.containsKey(frame.error))circular++;
                    else if(!selected.containsKey(frame.error))omitted++;
                }
                omittedAtLeast=true;
                break;
            }
            Frame frame=stack.pop();
            pops++;
            Throwable node=frame.error;
            if(node==null)continue;
            if(visited.containsKey(node)) {
                circular++;
                circularEncountered.put(node,Boolean.TRUE);
                if(circularMarkers<MAX_CIRCULAR_MARKERS) {
                    items.add(new DisplayItem(circularText(frame,node)));
                    circularMarkers++;
                }
                continue;
            }
            visited.put(node,Boolean.TRUE);
            Section section=selected.get(node);
            if(section==null) {
                if(selected.size()<MAX_THROWABLES) {
                    section=new Section(node,frame.prefix,frame.indent,false);
                    selected.put(node,section);
                } else {
                    omitted++;
                }
            }
            if(section!=null) {
                items.add(new DisplayItem(section));
                displaySections.add(section);
            }
            // Expand even an omitted throwable so the omission count covers
            // its subtree, but never touch its stack trace or message. The
            // cause is pushed first so suppressed subtrees pop before it,
            // matching printStackTrace order.
            Throwable cause=causeCache.containsKey(node)?causeCache.get(node):node.getCause();
            if(cause!=null)stack.push(new Frame(cause,"Caused by: ",""));
            Throwable[] suppressed=node.getSuppressed();
            if(suppressed!=null&&suppressed.length>0) {
                int budget=MAX_TRAVERSAL_NODES-pops-stack.size();
                int pushCount=Math.min(suppressed.length,Math.max(0,budget));
                if(pushCount<suppressed.length) {
                    omitted+=suppressed.length-pushCount;
                    omittedAtLeast=true;
                }
                for(int index=pushCount-1;index>=0;index--)
                    if(suppressed[index]!=null)
                        stack.push(new Frame(suppressed[index],"Suppressed: ","\t"));
            }
        }
        // Reserved cause sections the bounded walk never reached (for example
        // behind a huge suppressed subtree) are still displayed, in chain
        // order, after the sections the walk did reach.
        for(Section section:causeChain) {
            if(!visited.containsKey(section.error)) {
                visited.put(section.error,Boolean.TRUE);
                items.add(new DisplayItem(section));
                displaySections.add(section);
            }
        }
        if(circularCause!=null&&!circularEncountered.containsKey(circularCause)) {
            circular++;
            if(circularMarkers<MAX_CIRCULAR_MARKERS) {
                items.add(new DisplayItem("\tCaused by: [CIRCULAR REFERENCE omitted: "
                        +shortClassName(circularCause)+"]"));
                circularMarkers++;
            }
        }
        for(Throwable unreserved:unreservedCauses.keySet())
            if(!visited.containsKey(unreserved))omitted++;
        int excessCircular=circular-circularMarkers;
        if(omitted>0||excessCircular>0) {
            StringBuilder marker=new StringBuilder("... ");
            if(omitted>0) {
                if(omittedAtLeast)marker.append("at least ");
                marker.append(omitted).append(" throwable(s) omitted (limit ")
                        .append(MAX_THROWABLES).append(" throwables; cause chain reserved)");
            }
            if(excessCircular>0) {
                if(omitted>0)marker.append("; ");
                marker.append(excessCircular).append(" circular reference(s) omitted");
            }
            items.add(new DisplayItem(marker.append(" ...").toString()));
        }
        return new Selection(items,displaySections,omitted>0||circular>0);
    }

    private static String circularText(Frame frame,Throwable node) {
        StringBuilder text=new StringBuilder();
        text.append(frame.indent).append(frame.prefix)
                .append("[CIRCULAR REFERENCE omitted: ").append(shortClassName(node));
        String message=node.getMessage();
        if(message!=null) {
            text.append(": ");
            appendFlattened(text,message,MAX_CIRCULAR_MESSAGE_CHARS);
            if(message.length()>MAX_CIRCULAR_MESSAGE_CHARS)text.append("...");
        }
        return text.append(']').toString();
    }

    private static String shortClassName(Throwable node) {
        String name=node.getClass().getName();
        return name.length()<=256?name:name.substring(0,253)+"...";
    }

    /**
     * Record the frame count and retain only the element references that
     * could be displayed. getStackTrace() clones the reference array, but no
     * frame String is materialised here, and the clone is released as soon as
     * the bounded prefix has been copied out.
     */
    private static void loadFrames(Section section,int retain) {
        StackTraceElement[] trace=section.error.getStackTrace();
        if(trace==null) {
            section.totalFrames=0;
            section.retained=Collections.<StackTraceElement>emptyList();
            return;
        }
        section.totalFrames=trace.length;
        int keep=Math.min(trace.length,Math.max(0,retain));
        List<StackTraceElement> retained=new ArrayList<StackTraceElement>(keep);
        for(int index=0;index<keep;index++)retained.add(trace[index]);
        section.retained=retained;
    }

    /** Fair-share frame allocation; root and cause sections win remainders. */
    private static void allocateFrames(List<Section> sections,int budget) {
        List<Section> order=new ArrayList<Section>(sections.size());
        if(!sections.isEmpty())order.add(sections.get(0));
        for(Section section:sections)
            if(section.causeChain&&!order.contains(section))order.add(section);
        for(Section section:sections)
            if(!order.contains(section))order.add(section);
        int remaining=budget;
        while(remaining>0) {
            int active=0;
            for(Section section:order)
                if(section.allocatedFrames<section.totalFrames)active++;
            if(active==0)break;
            int share=Math.max(1,remaining/active);
            boolean progressed=false;
            for(Section section:order) {
                if(remaining<=0)break;
                int give=Math.min(share,Math.min(remaining,
                        section.totalFrames-section.allocatedFrames));
                if(give>0) {
                    section.allocatedFrames+=give;
                    remaining-=give;
                    progressed=true;
                }
            }
            if(!progressed)break;
        }
    }

    /**
     * Each truncated section also emits a "... N more" line; give frame lines
     * back until headers, markers, frames, "more" lines and the truncation
     * marker fit the line budget. Suppressed sections give way before cause
     * sections. The final bound pass still guarantees the limit if even the
     * "more" lines alone cannot fit.
     */
    private static void makeRoomForMoreLines(List<Section> sections,int baseMustLines,int lineLimit) {
        while(true) {
            int allocated=0,moreLines=0;
            for(Section section:sections) {
                allocated+=section.allocatedFrames;
                if(section.allocatedFrames<section.totalFrames)moreLines++;
            }
            if(baseMustLines+1+allocated+moreLines<=lineLimit)return;
            Section victim=null;
            for(Section section:sections) {
                if(section.allocatedFrames<=0||section.allocatedFrames>=section.totalFrames)continue;
                if(victim==null||section.allocatedFrames>victim.allocatedFrames
                        ||(section.allocatedFrames==victim.allocatedFrames
                                &&victim.causeChain&&!section.causeChain))
                    victim=section;
            }
            if(victim==null)return;
            victim.allocatedFrames--;
        }
    }

    private static String header(Section section,int cap) {
        StringBuilder text=new StringBuilder();
        text.append(section.indent).append(section.prefix);
        int remaining=Math.max(0,cap-text.length());
        String className=section.error.getClass().getName();
        if(className.length()>remaining) {
            section.headerTruncated=true;
            if(remaining>3)text.append(className.substring(0,remaining-3)).append("...");
            else text.append(className.substring(0,remaining));
            return text.toString();
        }
        text.append(className);
        remaining-=className.length();
        String message=section.message;
        if(message!=null) {
            int allowance=Math.min(MAX_MESSAGE_CHARS,Math.max(0,remaining-2));
            if(allowance<=0) {
                section.headerTruncated=true;
                if(remaining>=3)text.append("...");
            } else {
                text.append(": ");
                appendFlattened(text,message,allowance);
                if(message.length()>allowance) {
                    section.headerTruncated=true;
                    if(text.length()+3<=cap)text.append("...");
                    else if(text.length()>=3)
                        text.replace(text.length()-3,text.length(),"...");
                }
            }
        }
        return text.toString();
    }

    /** Append at most {@code limit} chars of {@code value}, one line only. */
    private static void appendFlattened(StringBuilder text,String value,int limit) {
        int count=Math.min(value.length(),Math.max(0,limit));
        for(int index=0;index<count;index++) {
            char character=value.charAt(index);
            text.append(character=='\n'||character=='\r'?' ':character);
        }
    }

    private static String frameLine(Section section,StackTraceElement frame) {
        if(frame==null)return section.indent+"\tat <unknown>";
        String className=frame.getClassName(),methodName=frame.getMethodName(),
                fileName=frame.getFileName();
        long approximate=32L+length(className)+length(methodName)+length(fileName);
        String text;
        if(approximate<=MAX_FRAME_CHARS) {
            text=section.indent+"\tat "+frame;
        } else {
            // A crafted element with huge component names must not materialise
            // an unbounded String through toString(); rebuild it capped.
            section.frameTruncated=true;
            StringBuilder rebuilt=new StringBuilder();
            rebuilt.append(section.indent).append("\tat ");
            appendCapped(rebuilt,className,600);
            rebuilt.append('.');
            appendCapped(rebuilt,methodName,200);
            rebuilt.append('(');
            if(frame.isNativeMethod())rebuilt.append("Native Method");
            else if(fileName!=null) {
                appendCapped(rebuilt,fileName,150);
                if(frame.getLineNumber()>=0)rebuilt.append(':').append(frame.getLineNumber());
            } else rebuilt.append("Unknown Source");
            text=rebuilt.append(")...").toString();
        }
        if(text.indexOf('\n')>=0||text.indexOf('\r')>=0)
            text=text.replace('\n',' ').replace('\r',' ');
        if(text.length()>MAX_FRAME_CHARS) {
            section.frameTruncated=true;
            text=text.substring(0,MAX_FRAME_CHARS-3)+"...";
        }
        return text;
    }

    private static int length(String value) { return value==null?0:value.length(); }

    private static void appendCapped(StringBuilder text,String value,int cap) {
        if(value==null) { text.append("null"); return; }
        if(value.length()<=cap)text.append(value);
        else text.append(value.substring(0,cap-3)).append("...");
    }

    /**
     * Hard final bound, applied after sanitisation (which can change lengths).
     * Header and marker lines are kept first -- root, then "Caused by:", then
     * omission/circular markers, then suppressed headers, then "... N more"
     * lines -- truncating their text rather than dropping them when the
     * character budget is tight; frame lines fill what remains. The
     * truncation marker is counted inside both budgets, on its own line in
     * the normal case and as a suffix when the line budget is too small to
     * spare a line for it.
     */
    private static String applyFinalBound(String safe,int characterLimit,int lineLimit,
                                          boolean truncated) {
        String[] lines=safe.split("\\r?\\n",-1);
        if(!truncated&&lines.length<=lineLimit&&safe.length()<=characterLimit)return safe;
        int mustCount=0;
        for(String line:lines)if(!isFrame(line))mustCount++;
        boolean separateMarker=lineLimit>=2&&mustCount<lineLimit;
        int availableLines=Math.max(1,lineLimit-(separateMarker?1:0));
        int availableChars=Math.max(16,characterLimit-TRUNCATION_MARKER.length()-1);
        List<Integer> must=new ArrayList<Integer>();
        for(int index=0;index<lines.length;index++)
            if(!isFrame(lines[index]))must.add(index);
        Collections.sort(must,new java.util.Comparator<Integer>() {
            @Override public int compare(Integer left,Integer right) {
                int byPriority=Integer.compare(priority(lines,left),priority(lines,right));
                return byPriority!=0?byPriority:Integer.compare(left,right);
            }
        });
        boolean[] keep=new boolean[lines.length];
        int keptLines=0;
        for(int index:must) {
            if(keptLines>=availableLines)break;
            keep[index]=true;
            keptLines++;
        }
        String[] output=lines.clone();
        int mustChars=0;
        for(int index=0;index<lines.length;index++)
            if(keep[index])mustChars+=output[index].length();
        int mustBudget=availableChars-Math.max(0,keptLines-1);
        if(mustChars>mustBudget) {
            int cap=waterFillCap(output,keep,mustBudget);
            mustChars=0;
            for(int index=0;index<lines.length;index++) {
                if(!keep[index])continue;
                if(output[index].length()>cap)output[index]=truncateLine(output[index],cap);
                mustChars+=output[index].length();
            }
        }
        int keptChars=mustChars+Math.max(0,keptLines-1);
        for(int index=0;index<lines.length;index++) {
            if(keep[index]||keptLines>=availableLines)continue;
            int cost=output[index].length()+(keptLines>0?1:0);
            if(keptChars+cost>availableChars)continue;
            keep[index]=true;
            keptLines++;
            keptChars+=cost;
        }
        StringBuilder result=new StringBuilder();
        for(int index=0;index<lines.length;index++) {
            if(!keep[index])continue;
            if(result.length()>0)result.append('\n');
            result.append(output[index]);
        }
        if(separateMarker) {
            if(result.length()>0)result.append('\n');
            result.append(TRUNCATION_MARKER);
        } else if(result.length()>0) {
            result.append(' ').append(TRUNCATION_MARKER);
        } else {
            result.append(TRUNCATION_MARKER);
        }
        if(result.length()>characterLimit) {
            int keepChars=Math.max(0,characterLimit-TRUNCATION_MARKER.length()-4);
            String cut=result.substring(0,Math.min(keepChars,result.length()));
            result=new StringBuilder(cut).append("... ").append(TRUNCATION_MARKER);
        }
        return result.toString();
    }

    private static boolean isFrame(String line) { return line.trim().startsWith("at "); }

    private static int priority(String[] lines,int index) {
        if(index==0)return 0;
        String trimmed=lines[index].trim();
        if(trimmed.startsWith("Caused by:"))return 1;
        if(trimmed.contains("throwable(s) omitted")
                ||trimmed.contains("circular reference(s) omitted"))return 2;
        if(trimmed.contains("[CIRCULAR REFERENCE"))return 3;
        if(trimmed.startsWith("... ")&&trimmed.endsWith(" more"))return 5;
        return 4;
    }

    /** Largest per-line cap whose capped total fits {@code budget}. */
    private static int waterFillCap(String[] lines,boolean[] keep,int budget) {
        int longest=0;
        for(int index=0;index<lines.length;index++)
            if(keep[index])longest=Math.max(longest,lines[index].length());
        int low=0,high=longest;
        while(low<high) {
            int middle=(low+high+1)/2;
            long total=0L;
            for(int index=0;index<lines.length;index++)
                if(keep[index])total+=Math.min(lines[index].length(),middle);
            if(total<=budget)low=middle;
            else high=middle-1;
        }
        return low;
    }

    private static String truncateLine(String line,int cap) {
        if(line.length()<=cap)return line;
        if(cap<=3)return line.substring(0,Math.max(0,cap));
        return line.substring(0,cap-3)+"...";
    }

    private static final class Frame {
        final Throwable error;
        final String prefix;
        final String indent;
        Frame(Throwable error,String prefix,String indent) {
            this.error=error;this.prefix=prefix;this.indent=indent;
        }
    }

    private static final class DisplayItem {
        final Section section;
        final String marker;
        DisplayItem(Section section) { this.section=section;this.marker=null; }
        DisplayItem(String marker) { this.section=null;this.marker=marker; }
    }

    private static final class Selection {
        final List<DisplayItem> items;
        final List<Section> sections;
        final boolean truncated;
        Selection(List<DisplayItem> items,List<Section> sections,boolean truncated) {
            this.items=items;this.sections=sections;this.truncated=truncated;
        }
    }

    private static final class Section {
        final Throwable error;
        final String prefix;
        final String indent;
        final boolean causeChain;
        int totalFrames;
        int allocatedFrames;
        List<StackTraceElement> retained;
        List<String> frameLines;
        String message;
        boolean headerTruncated;
        boolean frameTruncated;
        Section(Throwable error,String prefix,String indent,boolean causeChain) {
            this.error=error;this.prefix=prefix;this.indent=indent;this.causeChain=causeChain;
        }
    }
}
