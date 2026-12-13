package att.resource;

import att.config.ColumnSpecParser;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.Tag;

import java.io.StringReader;
import java.util.Locale;

/** Locates a validated Native Excel column-mapping scalar for safe source-text redaction. */
final class NativeExcelDataColumnsSupport {
    private NativeExcelDataColumnsSupport() { }

    static String source(String logicalPath,String text) {
        int[] range=range(logicalPath,text);
        return range==null?null:text.substring(range[0],range[1]);
    }

    static String replace(String logicalPath,String text,String replacement) {
        int[] range=range(logicalPath,text);
        if(range==null||replacement==null)return text;
        return text.substring(0,range[0])+replacement+text.substring(range[1]);
    }

    private static int[] range(String logicalPath,String text) {
        String normalizedPath=logicalPath==null?"":logicalPath.replace('\\','/').toLowerCase(Locale.ROOT);
        if(!(normalizedPath.equals("testcase.yaml")||normalizedPath.endsWith("/testcase.yaml"))||text==null)return null;
        try {
            LoaderOptions options=new LoaderOptions();
            options.setAllowDuplicateKeys(false);
            org.yaml.snakeyaml.nodes.Node root=new Yaml(new SafeConstructor(options)).compose(new StringReader(text));
            org.yaml.snakeyaml.nodes.Node schemaVersion=mappingValue(root,"schemaVersion");
            org.yaml.snakeyaml.nodes.Node dataSource=mappingValue(root,"dataSource");
            org.yaml.snakeyaml.nodes.Node type=mappingValue(dataSource,"type");
            if(!"att-testcase/v1".equals(scalarValue(schemaVersion))||!"excel".equalsIgnoreCase(scalarValue(type)))return null;
            org.yaml.snakeyaml.nodes.Node columns=mappingValue(dataSource,"dataColumns");
            if(!(columns instanceof ScalarNode)||!Tag.STR.equals(columns.getTag()))return null;
            String mapping=((ScalarNode)columns).getValue();
            try {ColumnSpecParser.dataColumns(mapping);} catch(IllegalArgumentException malformed) {return null;}
            int start=codePointIndexToUtf16(columns.getStartMark().getIndex(),text);
            int end=codePointIndexToUtf16(columns.getEndMark().getIndex(),text);
            return start<0||end<start?null:new int[]{start,end};
        } catch(Exception malformed) {return null;}
    }

    private static org.yaml.snakeyaml.nodes.Node mappingValue(org.yaml.snakeyaml.nodes.Node value,String key) {
        if(!(value instanceof MappingNode))return null;
        for(NodeTuple entry:((MappingNode)value).getValue()) {
            if(entry.getKeyNode() instanceof ScalarNode&&key.equals(((ScalarNode)entry.getKeyNode()).getValue()))
                return entry.getValueNode();
        }
        return null;
    }

    private static String scalarValue(org.yaml.snakeyaml.nodes.Node value) {
        return value instanceof ScalarNode?((ScalarNode)value).getValue():null;
    }

    /** SnakeYAML marks count Unicode code points; Java String offsets count UTF-16 code units. */
    private static int codePointIndexToUtf16(int codePointIndex,String text) {
        if(codePointIndex<0)return -1;
        int codePointCount=text.codePointCount(0,text.length());
        return codePointIndex>codePointCount?-1:text.offsetByCodePoints(0,codePointIndex);
    }
}
