package att.resource;

import att.config.FrameworkConfig;
import att.config.FrameworkConfigLoader;
import att.config.EnvironmentRequirement;
import att.config.RuntimeConfigPath;
import att.config.SuiteConfigResolver;
import att.config.ToolArgumentConfig;
import att.config.ToolConfig;
import att.core.StageCaseData;
import att.core.TestCase;
import att.excel.ExcelTestSuiteLoader;
import att.excel.ExcelDataSourceAdapter;
import att.flow.FlowDefinition;
import att.flow.FlowRegistry;
import att.template.StageTemplate;
import att.template.StageTemplateLoader;
import att.template.TemplateAction;
import att.template.HelperCallOperations;
import att.template.FileExpressionResolver;
import att.debug.DebugEngine;
import att.load.LoadScenario;
import att.load.LoadScenarioLoader;
import att.config.YamlSupport;
import att.metrics.InspectionMetrics;
import static att.metrics.InspectionMetrics.Stage.*;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import att.server.api.LimitDiagnostic;
import att.server.api.LimitOutcome;

/**
 * Read-only logical package index used by the authenticated Server inspector Worker.
 * It only opens resources reachable through the package configuration and never executes Tools.
 */
public final class PackageResourceInspector implements AutoCloseable {
    public static final int MAX_PAGE_SIZE = 100;
    public static final int DEFAULT_PAGE_SIZE = 50;

    /** A root in one accepted execution's package resource graph. */
    public static final class ExecutionResourceRoot {
        public final String type;
        public final String logicalId;
        public final String sourcePath;

        public ExecutionResourceRoot(String type, String logicalId) { this(type, logicalId, null); }
        public ExecutionResourceRoot(String type, String logicalId, String sourcePath) {
            if (type == null || type.trim().isEmpty() || logicalId == null || logicalId.trim().isEmpty())
                throw new IllegalArgumentException("Execution resource roots require a type and logical ID");
            this.type = type.trim().toLowerCase(Locale.ROOT);
            this.logicalId = logicalId.trim();
            this.sourcePath = sourcePath == null || sourcePath.trim().isEmpty() ? null : sourcePath;
        }
    }

    /** A selected resource or one of its transitive dependencies is invalid or unresolved. */
    public static final class UnresolvedExecutionDependencyException extends IllegalArgumentException {
        public final String type;
        public final String logicalId;
        public UnresolvedExecutionDependencyException(String type, String logicalId, String detail) {
            super(detail);
            this.type = type;
            this.logicalId = logicalId;
        }
    }
    private static final int MAX_INLINE_BACK_REFERENCES = 100;
    private static final int MAX_SOURCE_REFERENCES = 100;
    private static final int MAX_PACKAGE_FILE_INDEX_ENTRIES = 20000;
    private static final int MAX_NESTED_SOURCE_DEPTH = 8;
    private static final int MAX_NESTED_SOURCE_FILES = 256;
    private static final int MAX_RESOURCES = 20000;
    private static final int MAX_VALIDATION_SOURCE_FILES = 1000;
    private static final int MAX_WORKBOOKS = 500;
    private static final long MAX_TOTAL_WORKBOOK_BYTES = 128L * 1024L * 1024L;
    private static final int MAX_CONFIG_BYTES = 1024 * 1024;
    private static final long MAX_WORKBOOK_BYTES = 32L * 1024L * 1024L;
    private static final int MAX_NATIVE_DEFINITION_SCAN_ENTRIES = 50000;
    private static final int MAX_NATIVE_DEFINITIONS = 2000;
    private static final long MAX_NATIVE_DEFINITION_BYTES = 1024L * 1024L;
    private static final long MAX_NATIVE_DEFINITION_TOTAL_BYTES = 32L * 1024L * 1024L;
    private static final long MAX_REVISION_BYTES = 256L * 1024L * 1024L;
    private static final int MAX_PACKAGE_SOURCE_FILES = 20000;
    private static final int MAX_YAML_CANDIDATES = 20000;
    private static final int MAX_CONFIG_TREE_ENTRIES = 5000;
    private static final long MAX_CONFIG_TREE_BYTES = 256L * 1024L * 1024L;
    private static final Set<String> BUILTIN_CALLS = new att.template.DefaultBuiltInProvider().names();
    private static final Set<String> AUTHORING_ACTION_REFERENCE_FIELDS = new HashSet<String>(Arrays.asList(
            "assert", "actual", "call", "expected", "expression", "message", "payload", "query", "sql", "update", "value"));
    private static final Pattern TOOL_CALL = Pattern.compile("#\\{\\s*([A-Za-z_][A-Za-z0-9_.-]*)\\s*\\(");
    private static final Pattern KEY_VALUE_SECRET = Pattern.compile(
            "(?i)([\"']?(?:password|passwd|passphrase|token|secret|authorization|credential|api[_-]?key|access[_-]?key|private[_-]?key|client[_-]?secret|refresh[_-]?token)[\"']?\\s*(?::|=|\\bis\\b)\\s*[\"']?)([^\\s,'\";}<>]+)");
    private static final Pattern AUTH_SCHEME = Pattern.compile("(?i)\\b(Bearer|Basic)\\s+[A-Za-z0-9+/=_-]+");
    private static final Pattern URL_CREDENTIALS = Pattern.compile("(?i)(\\b(?:jdbc:)?[a-z][a-z0-9+.-]*://)[^/@\\s:]+:[^/@\\s]+@");
    private static final Pattern XML_SECRET = Pattern.compile(
            "(?is)(<(password|passwd|passphrase|token|secret|authorization|credential|api[_-]?key|access[_-]?key|private[_-]?key|client[_-]?secret)(?:\\s+[^>]*)?>)[^<]*(</\\2\\s*>)");
    private static final Pattern SOURCE_PII_VALUE = Pattern.compile(
            "(?i)([\\\"']?(?:e-?mail|phone(?:number)?|mobile(?:number)?|address|account(?:number|id)?|ssn|socialsecuritynumber|nationalid|passport|dateofbirth|birthdate|taxid|creditcard|cardnumber|cvv|iban|routingnumber)[\\\"']?\\s*(?::|=)\\s*)(?:\\\"[^\\\"]*\\\"|'[^']*'|[^,\\r\\n}]+)");
    private static final Pattern ACCOUNT_IDENTIFIER = Pattern.compile("(?i)(\\baccount(?:\\s+(?:number|id))?\\s+)([A-Za-z0-9][A-Za-z0-9-]{5,})");
    private static final Pattern XML_CLOSE_TAG = Pattern.compile("</[A-Za-z][A-Za-z0-9:_.-]*\\s*>");
    private static final Pattern XML_PII = Pattern.compile(
            "(?is)(<(email|e-?mail|phone(?:number)?|mobile(?:number)?|address|ssn|socialsecuritynumber|nationalid|passport|dateofbirth|birthdate|taxid|creditcard|cardnumber|cvv|iban|routingnumber)(?:\\s+[^>]*)?>)[^<]*(</\\2\\s*>)");
    private static final Pattern PRIVATE_KEY = Pattern.compile(
            "(?s)-----BEGIN [^-]*PRIVATE KEY-----.*?-----END [^-]*PRIVATE KEY-----");

    private final Path packageRoot;
    private final Path packageInputRoot;
    private final PackageResourceResolver resources;
    private final Path runtimeConfigRoot;
    private final PackageResourceResolver configResources;
    private final Path configPath;
    private final String environment;
    private final Set<String> safeTextSources;
    private final int maxSourceBytes;
    private final int maxResponseBytes;
    private final boolean sourceBrowsingEnabled,redactionEnabled;
    private final String sourceBrowsingPolicy;
    private final List<String> sourceDenyGlobs,sensitivePaths,sensitiveFieldPatterns;
    private final Set<String> externalTextSources;
    private final List<Path> externalSourceRoots;
    private final boolean cacheEnabled;
    private volatile Index cachedIndex;
    private volatile long cachedIndexVersion = Long.MIN_VALUE;
    private volatile PackageWatch packageWatch;
    private volatile boolean cacheUnavailable;
    private volatile long indexBuildCount;
    private volatile long validationSourceRevisionBuildCount;

    public PackageResourceInspector(Path packageRoot, Path configPath, String environment,
                                    Collection<String> safeTextSources,
                                    int maxSourceBytes, int maxResponseBytes) {
        this(packageRoot,configPath,environment,safeTextSources,maxSourceBytes,maxResponseBytes,false);
    }

    public PackageResourceInspector(Path packageRoot, Path configPath, String environment,
                                    Collection<String> safeTextSources,
                                    int maxSourceBytes, int maxResponseBytes, boolean cacheEnabled) {
        this(packageRoot,configPath,environment,safeTextSources,maxSourceBytes,maxResponseBytes,cacheEnabled,
                true,"allowlist-only",Collections.<String>emptyList(),true,
                Collections.<String>emptyList(),Collections.<String>emptyList());
    }

    public PackageResourceInspector(Path packageRoot, Path configPath, String environment,
                                    Collection<String> safeTextSources,int maxSourceBytes,int maxResponseBytes,
                                    boolean cacheEnabled,boolean sourceBrowsingEnabled,String sourceBrowsingPolicy,
                                    Collection<String> sourceDenyGlobs,boolean redactionEnabled,
                                    Collection<String> sensitivePaths,Collection<String> sensitiveFieldPatterns) {
        this(packageRoot,configPath,environment,safeTextSources,Collections.<String>emptyList(),Collections.<String>emptyList(),
                maxSourceBytes,maxResponseBytes,cacheEnabled,sourceBrowsingEnabled,sourceBrowsingPolicy,sourceDenyGlobs,
                redactionEnabled,sensitivePaths,sensitiveFieldPatterns);
    }

    public PackageResourceInspector(Path packageRoot, Path configPath, String environment,
                                    Collection<String> safeTextSources,Collection<String> externalTextSources,
                                    Collection<String> externalSourceRoots,int maxSourceBytes,int maxResponseBytes,
                                    boolean cacheEnabled,boolean sourceBrowsingEnabled,String sourceBrowsingPolicy,
                                    Collection<String> sourceDenyGlobs,boolean redactionEnabled,
                                    Collection<String> sensitivePaths,Collection<String> sensitiveFieldPatterns) {
        this.resources = new PackageResourceResolver(packageRoot);
        this.packageRoot = resources.packageRoot();
        this.packageInputRoot = packageRoot.toAbsolutePath().normalize();
        this.configPath = configPath == null ? Paths.get("config/config.yaml") : configPath;
        Path selectedConfig = RuntimeConfigPath.resolve(this.configPath, this.packageRoot);
        Path runtimeConfigInputRoot = RuntimeConfigPath.root(selectedConfig);
        this.configResources = new PackageResourceResolver(runtimeConfigInputRoot);
        this.runtimeConfigRoot = this.configResources.packageRoot();
        this.environment = environment;
        this.safeTextSources = new HashSet<String>(
                safeTextSources == null ? Collections.<String>emptySet() : safeTextSources);
        this.externalTextSources = new HashSet<String>(externalTextSources == null ? Collections.<String>emptySet() : externalTextSources);
        List<Path> roots=new ArrayList<Path>();
        if(externalSourceRoots!=null)for(String root:externalSourceRoots)try {
            Path path=Paths.get(root).toRealPath();
            roots.add(path);
        } catch(Exception ignored) { /* Invalid Worker-supplied roots fail closed at access time. */ }
        this.externalSourceRoots=Collections.unmodifiableList(roots);
        this.maxSourceBytes = positive(maxSourceBytes, 65536, "maxSourceBytes");
        this.maxResponseBytes = positive(maxResponseBytes, 262144, "maxResponseBytes");
        this.cacheEnabled = cacheEnabled;
        this.sourceBrowsingEnabled=sourceBrowsingEnabled;
        this.sourceBrowsingPolicy=sourceBrowsingPolicy==null?"safe-package-files":sourceBrowsingPolicy;
        this.sourceDenyGlobs=sourceDenyGlobs==null?Collections.<String>emptyList():new ArrayList<String>(sourceDenyGlobs);
        this.redactionEnabled=redactionEnabled;
        this.sensitivePaths=sensitivePaths==null?Collections.<String>emptyList():new ArrayList<String>(sensitivePaths);
        this.sensitiveFieldPatterns=sensitiveFieldPatterns==null?Collections.<String>emptyList():new ArrayList<String>(sensitiveFieldPatterns);
    }


    /** Projects a config-tree file or a file referenced by a previously authorized source projection. */
    public Map<String,Object> inspectPackageFileSource(String locator, String originPath) throws Exception {
        return inspectPackageFileSource(locator,originPath,null);
    }

    public Map<String,Object> inspectPackageFileSource(String locator, String originPath, String referenceId) throws Exception {
        if (locator == null || locator.length() > 1024) throw new IllegalArgumentException("Package file locator is invalid");
        try {
            boolean linked=originPath!=null&&!originPath.codePoints().allMatch(Character::isWhitespace);
            if(linked!=(referenceId!=null&&!referenceId.trim().isEmpty()))throw new ResourceNotFoundException();
            PackageResourceResolver.ResourceOrigin origin=resources.origin(packageRoot);
            PackageResourceResolver.PackageResource sourceFile=null;
            if(linked) {
                sourceFile=resources.resolvePackageRelative(originPath,PackageResourceResolver.Kind.FILE);
                if(!packageSourceAllowed(sourceFile.logicalName(),sourceFile.canonicalPath()))throw new ResourceNotFoundException();
                origin=resources.origin(sourceFile.canonicalPath().getParent());
            }
            PackageResourceResolver.PackageResource file = resources.resolve(
                    new PackageResourceResolver.ResourceLocator(locator), origin, PackageResourceResolver.Kind.FILE);
            String logicalPath = file.logicalName();
            Map<String,Object> result = new LinkedHashMap<>();
            result.put("available", Boolean.FALSE);
            if (protectedRuntimeConfigPath(logicalPath)) {
                result.put("reason", "forbidden");
                return bounded(result);
            }
            if (!linked&&!logicalPath.startsWith("config/")&&!"package.yaml".equals(logicalPath)) {
                result.put("reason","forbidden");
                return bounded(result);
            }
            if (!textExtension(logicalPath)) {
                result.put("reason", "unsupported-file-type");
                return bounded(result);
            }
            if (!packageSourceAllowed(logicalPath,file.canonicalPath())) {
                result.put("reason", sourceDisabledOrDenied(logicalPath));
                return bounded(result);
            }
            if(linked&&!directlyReferenced(sourceFile.canonicalPath(),file.canonicalPath()))throw new ResourceNotFoundException();
            if (Files.size(file.canonicalPath()) > maxSourceBytes) {
                result.put("reason", "size-limit");
                return bounded(result);
            }
            String text = decodeUtf8(readBounded(file.canonicalPath(), maxSourceBytes));
            if (text.indexOf('\0') >= 0) {
                result.put("reason", "binary-file");
                return bounded(result);
            }
            boolean yamlConfiguration = (logicalPath.startsWith("config/") || "package.yaml".equals(logicalPath))
                    && (logicalPath.toLowerCase(Locale.ROOT).endsWith(".yaml") || logicalPath.toLowerCase(Locale.ROOT).endsWith(".yml"));
            String safe;
            boolean redacted;
            if (yamlConfiguration) {
                Object authored = loadYaml(file.canonicalPath(), maxSourceBytes);
                Object projected = sourceYamlProjection(authored, "", logicalPath);
                safe = dumpYaml(projected);
                redacted = !deepEquals(authored, projected);
            } else {
                safe = scrubSourceText(text, logicalPath);
                redacted = !safe.equals(text);
            }
            if (utf8(safe).length > maxSourceBytes) {
                result.put("reason", "size-limit");
                return bounded(result);
            }
            result.put("available", Boolean.TRUE);
            result.put("logicalPath", logicalPath);
            result.put("format", sourceFormat(logicalPath));
            result.put("text", safe);
            result.put("redacted", Boolean.valueOf(redacted));
            SourceFileReferences references = packageFileSourceReferences(file.canonicalPath(), logicalPath, safe);
            result.put("fileReferences", references.items);
            result.put("fileReferencesTruncated", Boolean.valueOf(references.truncated));
            return bounded(result);
        } catch (ResourceNotFoundException error) {
            throw error;
        } catch (ResponseTooLargeException error) {
            Map<String,Object> result = new LinkedHashMap<>();
            result.put("available", Boolean.FALSE);
            result.put("reason", "size-limit");
            return bounded(result);
        } catch (IllegalArgumentException error) {
            throw new ResourceNotFoundException();
        }
    }

    /** Returns complete Template or Flow YAML for the separately authorized owner source route. */
    public Map<String,Object> inspectAuthoringResourceSource(String type,String resourceId) throws Exception {
        if(!"template".equals(type)&&!"flow".equals(type))throw new ResourceNotFoundException();
        if(resourceId==null||resourceId.length()>512)throw new ResourceNotFoundException();
        Index index=refreshedIndexForVerification();
        Resource resource=index.byId.get(resourceId);
        if(resource==null||!type.equals(resource.type)||!"ready".equals(resource.state)||resource.yamlSource==null||!sourceAllowed(resource))
            throw new ResourceNotFoundException();
        Path authored=resource.yamlSourceAuthoredPath==null?resource.yamlSource:resource.yamlSourceAuthoredPath;
        PackageResourceResolver.PackageResource resolved=resources.fromInternalPath(authored,PackageResourceResolver.Kind.FILE);
        String logical=resolved.logicalName();
        if(!authoringYamlPath(logical)||!logical.equals(resources.fromInternalPath(resource.yamlSource,PackageResourceResolver.Kind.FILE).logicalName()))
            throw new ResourceNotFoundException();
        Map<String,Object> result=AuthoringSourceSupport.read(packageRoot,authored,logical,maxSourceBytes,
                sensitivePaths,sensitiveFieldPatterns);
        result.put("resourceId",resource.resourceId);result.put("revisionDigest",index.revisionDigest);
        return result;
    }

    /** Returns the YAML sidecar of a ready indexed Case; callers cannot choose a package path. */
    public Map<String,Object> inspectAuthoringTestcaseSource(String resourceId,String selector) throws Exception {
        if(!"sidecar".equals(selector)||resourceId==null||resourceId.length()>512)
            throw new ResourceNotFoundException();
        Index index=refreshedIndexForVerification();
        Resource resource=index.byId.get(resourceId);
        if(resource==null||!"case".equals(resource.type)||!"ready".equals(resource.state)||resource.workbookSource==null)
            throw new ResourceNotFoundException();
        PackageResourceResolver.PackageResource workbook=resources.fromInternalPath(resource.workbookSource,PackageResourceResolver.Kind.FILE);
        String workbookLogical=workbook.logicalName();
        if(!workbookLogical.toLowerCase(Locale.ROOT).endsWith(".xlsx")
                ||!workbook.canonicalPath().equals(resource.workbookSource))throw new ResourceNotFoundException();
        Path authored=sidecar(workbook.canonicalPath());
        PackageResourceResolver.PackageResource resolved=resources.fromInternalPath(authored,PackageResourceResolver.Kind.FILE);
        String logical=resolved.logicalName();
        if(!authoringYamlPath(logical)||!authoringTextPath(logical))throw new ResourceNotFoundException();
        Map<String,Object> result=AuthoringSourceSupport.read(packageRoot,authored,logical,maxSourceBytes,
                sensitivePaths,sensitiveFieldPatterns);
        result.put("resourceId",resource.resourceId);result.put("sourceType","testcase-sidecar");
        result.put("revisionDigest",index.revisionDigest);
        return result;
    }

    /** Returns the exact grammar-validated native Excel dataColumns scalar for narrow transport redaction. */
    public static String nativeExcelDataColumnsMappingSource(String logicalPath,String sourceText) {
        return AuthoringSourceSupport.nativeExcelDataColumnsSource(logicalPath,sourceText);
    }

    /** Replaces only a grammar-validated native Excel dataColumns scalar before generic text sanitization. */
    public static String replaceNativeExcelDataColumnsMappingSource(String logicalPath,String sourceText,String replacement) {
        return AuthoringSourceSupport.replaceNativeExcelDataColumns(logicalPath,sourceText,replacement);
    }

    /** Reads one bounded Package-relative native Definition for its owner-authorized Studio editor. */
    public Map<String,Object> inspectAuthoringNativeTestcaseSource(String relativePath) throws Exception {
        if(relativePath==null||relativePath.length()>1024||!relativePath.equals(relativePath.trim())
                ||relativePath.startsWith("/")||relativePath.indexOf('\\')>=0||relativePath.contains("//")
                ||relativePath.matches("^[A-Za-z]:.*")||!relativePath.endsWith("/testcase.yaml"))
            throw new ResourceNotFoundException();
        for(String segment:relativePath.split("/",-1))
            if(segment.isEmpty()||".".equals(segment)||"..".equals(segment))throw new ResourceNotFoundException();
        FrameworkConfig effective=frameworkConfig();
        Path configured=effective.testcasesRoot().isAbsolute()?effective.testcasesRoot():packageRoot.resolve(effective.testcasesRoot());
        Path safeRoot=resources.internalCandidate(configured);
        Path candidate=resources.internalCandidate(packageRoot.resolve(relativePath));
        if(candidate.equals(safeRoot)||!candidate.startsWith(safeRoot)||!"testcase.yaml".equals(candidate.getFileName().toString()))
            throw new ResourceNotFoundException();
        String logical=resources.packageRoot().relativize(candidate).toString().replace('\\','/');
        if(!logical.equals(relativePath))throw new ResourceNotFoundException();
        if(!Files.exists(candidate,LinkOption.NOFOLLOW_LINKS))return AuthoringSourceSupport.absent(logical);
        PackageResourceResolver.PackageResource selected=resources.fromInternalPath(candidate,PackageResourceResolver.Kind.FILE);
        return AuthoringSourceSupport.read(packageRoot,selected.canonicalPath(),selected.logicalName(),maxSourceBytes,
                sensitivePaths,sensitiveFieldPatterns);
    }

    /** Returns a complete allowed UTF-8 file only when it is statically referenced by the selected Template/Flow. */
    public Map<String,Object> inspectAuthoringSourceFile(String type,String resourceId,String referenceId,
                                                          String sourceOriginPath) throws Exception {
        if(!"template".equals(type)&&!"flow".equals(type))throw new ResourceNotFoundException();
        if(referenceId==null||!referenceId.matches("[0-9a-f]{64}")||resourceId==null||resourceId.length()>512
                ||sourceOriginPath!=null&&(sourceOriginPath.length()>1024||containsControl(sourceOriginPath)))
            throw new ResourceNotFoundException();
        Index index=refreshedIndexForVerification();Resource resource=index.byId.get(resourceId);
        if(resource==null||!type.equals(resource.type)||!"ready".equals(resource.state)||resource.yamlSource==null||!sourceAllowed(resource))
            throw new ResourceNotFoundException();
        try {
            Path originPath=resource.yamlSource;String originLogical=resources.fromInternalPath(originPath,PackageResourceResolver.Kind.FILE).logicalName();
            if(sourceOriginPath!=null&&!sourceOriginPath.trim().isEmpty()&&!originLogical.equals(sourceOriginPath))
                throw new ResourceNotFoundException();
            Map<String,SourceFileReference> references=resolveAuthoringActionFileReferences(resource,originPath);
            SourceFileReference selected=null;
            for(SourceFileReference candidate:references.values())if(referenceId.equals(candidate.id)){selected=candidate;break;}
            if(selected==null||!authoringTextPath(selected.logicalPath))throw new ResourceNotFoundException();
            Path target=selected.authoredPath==null?selected.path:selected.authoredPath;
            Map<String,Object> result=AuthoringSourceSupport.read(packageRoot,target,selected.logicalPath,maxSourceBytes,
                    sensitivePaths,sensitiveFieldPatterns);
            result.put("resourceId",resource.resourceId);result.put("revisionDigest",index.revisionDigest);
            return result;
        } catch(ResourceNotFoundException|ResponseTooLargeException failure) {throw failure;}
          catch(Exception unavailable) {throw new ResourceNotFoundException();}
    }

    /** LOAD YAML is selected by catalog path and remains separate from resource/file-reference browsing. */
    public Map<String,Object> inspectAuthoringLoadSource(String relativePath) throws Exception {
        if(relativePath==null||relativePath.length()>1024||relativePath.indexOf('\\')>=0||relativePath.startsWith("/")
                ||relativePath.contains("//")||!relativePath.equals(relativePath.trim()))throw new ResourceNotFoundException();
        Path authored=packageRoot.resolve(relativePath).normalize();
        if(!authored.startsWith(packageRoot)||!relativePath.startsWith("load/")
                ||relativePath.startsWith("load/bindings/")||!authoringYamlPath(relativePath))throw new ResourceNotFoundException();
        PackageResourceResolver.PackageResource resolved=resources.resolvePackageRelative(relativePath,PackageResourceResolver.Kind.FILE);
        if(!resolved.logicalName().equals(relativePath)||!loadSourceAllowed(resolved.canonicalPath(),resolved.logicalName()))throw new ResourceNotFoundException();
        return AuthoringSourceSupport.read(packageRoot,authored,resolved.logicalName(),maxSourceBytes,
                sensitivePaths,sensitiveFieldPatterns);
    }

    /** Fixed package Manifest source; an absent file is represented by its exact empty byte sequence. */
    public Map<String,Object> inspectAuthoringManifestSource() throws Exception {
        Path authored=packageRoot.resolve("package.yaml");
        if(!Files.exists(authored,LinkOption.NOFOLLOW_LINKS))return AuthoringSourceSupport.absent("package.yaml");
        PackageResourceResolver.PackageResource resolved=resources.resolvePackageRelative("package.yaml",PackageResourceResolver.Kind.FILE);
        Map<String,Object> result=AuthoringSourceSupport.read(packageRoot,authored,resolved.logicalName(),maxSourceBytes,
                sensitivePaths,sensitiveFieldPatterns);
        return result;
    }

    private static boolean authoringYamlPath(String logical) {
        String lower=logical.toLowerCase(Locale.ROOT);
        return lower.endsWith(".yaml")||lower.endsWith(".yml");
    }

    private boolean authoringTextPath(String logical) {
        String lower=logical.toLowerCase(Locale.ROOT);
        if(sensitiveSourcePath(logical)||deniedSourcePath(logical)||sourceGlobDenied(logical)||!packageSourceAllowed(logical,packageRoot.resolve(logical)))return false;
        return authoringYamlPath(logical)||lower.endsWith(".json")||lower.endsWith(".xml")||lower.endsWith(".sql")
                ||lower.endsWith(".txt")||lower.endsWith(".csv")||lower.endsWith(".properties")
                ||lower.endsWith(".xsd")||lower.endsWith(".wsdl")||lower.endsWith(".html")
                ||lower.endsWith(".graphql")||lower.endsWith(".gql");
    }

    private boolean directlyReferenced(Path sourcePath,Path targetPath) {
        try {
            String source=decodeUtf8(readBounded(sourcePath,maxSourceBytes));
            FileExpressionResolver resolver=new FileExpressionResolver(packageRoot);
            for(String authored:resolver.extractReferences(source)) {
                try {
                    Path resolved=resolver.resolve(authored,sourcePath.getParent());
                    if(resources.fromInternalPath(resolved,PackageResourceResolver.Kind.FILE).canonicalPath().equals(targetPath))return true;
                }
                catch(Exception ignored) { }
            }
            return false;
        } catch(Exception invalid) { return false; }
    }

    private static String sourceFormat(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".yaml") || lower.endsWith(".yml")) return "yaml";
        if (lower.endsWith(".json")) return "json";
        if (lower.endsWith(".xml")) return "xml";
        if (lower.endsWith(".sql")) return "sql";
        if (lower.endsWith(".sh") || lower.endsWith(".bash")) return "shell";
        return "text";
    }

    public Map<String, Object> inspect(String action, String type, String resourceId,
                                       String query, int offset, int limit) throws Exception {
        return inspect(action,type,resourceId,query,offset,limit,null);
    }

    public Map<String, Object> inspect(String action, String type, String resourceId,
                                       String query, int offset, int limit, String expectedRevisionDigest) throws Exception {
        return inspect(action, type, resourceId, query, offset, limit, expectedRevisionDigest, null, "name", "asc");
    }

    /** Resolves nested package-file references only when their origin is reachable from the safe resource source. */
    public Map<String, Object> inspect(String action, String type, String resourceId,
                                       String query, int offset, int limit, String expectedRevisionDigest,
                                       String sourceOriginPath) throws Exception {
        return inspect(action, type, resourceId, query, offset, limit, expectedRevisionDigest, sourceOriginPath, "name", "asc");
    }

    /** Applies stable sorting before pagination so every page shares one server-defined order. */
    public Map<String, Object> inspect(String action, String type, String resourceId,
                                       String query, int offset, int limit, String expectedRevisionDigest,
                                       String sourceOriginPath, String sort, String direction) throws Exception {
        if (!("list".equals(action) || "detail".equals(action) || "source".equals(action)
                || "source-file".equals(action) || "file-index".equals(action)))
            throw new IllegalArgumentException("Unsupported inspection action");
        if (offset < 0) throw new IllegalArgumentException("offset must be non-negative");
        if (limit < 1 || limit > MAX_PAGE_SIZE) throw new IllegalArgumentException("limit must be between 1 and 100");
        if (query != null && query.length() > 200) throw new IllegalArgumentException("query is too long");
        if (type != null && !supportedType(type)) throw new IllegalArgumentException("Unsupported resource type");
        if (!java.util.Arrays.asList("name", "type", "logicalId", "state").contains(sort)) throw new IllegalArgumentException("Unsupported resource sort field");
        if (!"asc".equals(direction) && !"desc".equals(direction)) throw new IllegalArgumentException("Resource sort direction must be asc or desc");
        Index index = index();
        if (expectedRevisionDigest != null && !expectedRevisionDigest.equals(index.revisionDigest))
            throw new StaleResourceCursorException();
        if ("list".equals(action)) return page(index, type, query, offset, limit, sort, direction);
        if ("file-index".equals(action)) return fileIndex(index, query, offset, limit);
        if (resourceId == null || resourceId.length() > 512) throw new IllegalArgumentException("resourceId is invalid");
        Resource resource = index.byId.get(resourceId);
        if (resource == null || type != null && !type.equals(resource.type)) throw new ResourceNotFoundException();
        if ("source".equals(action)) return source(index, resource);
        if ("source-file".equals(action)) return sourceFile(index, resource, query, sourceOriginPath);
        return detail(index, resource);
    }

    /** Visits the bounded dependency catalog using one fresh index for all resource types and pages. */
    public void visitDependencyResources(java.util.function.Consumer<Map<String, Object>> visitor) throws Exception {
        Index snapshot = buildIndex();
        for (String type : Arrays.asList("case", "template", "flow", "tool")) {
            int offset = 0;
            while (true) {
                Map<String, Object> response = page(snapshot, type, null, offset, MAX_PAGE_SIZE, "name", "asc");
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> items = (List<Map<String, Object>>) response.get("items");
                for (Map<String, Object> item : items) visitor.accept(item);
                if (items.size() < MAX_PAGE_SIZE) break;
                offset += items.size();
                if (offset > 20000)
                    throw new IllegalArgumentException("Package dependency inventory exceeds its limit");
            }
        }
    }

    /**
     * Returns only resources reachable from the selected execution roots. The index remains the
     * same safe index used by the Studio inspector, while invalid unrelated resources are not
     * promoted into this execution's dependency closure.
     */
    public List<Map<String, Object>> executionDependencyResources(Collection<ExecutionResourceRoot> roots) throws Exception {
        if (roots == null) return Collections.emptyList();
        Index snapshot = buildExecutionIndex(roots);
        ArrayDeque<Resource> pending = new ArrayDeque<Resource>();
        for (ExecutionResourceRoot root : roots) {
            if (root == null) continue;
            Resource resource = null;
            if ("case".equals(root.type)) {
                Path workbook = root.sourcePath == null ? null
                        : resources.resolvePackageRelative(root.sourcePath, PackageResourceResolver.Kind.FILE).canonicalPath();
                for (Resource candidate : snapshot.ordered) {
                    if ("case".equals(candidate.type) && root.logicalId.equals(candidate.logicalId)
                            && workbook != null && workbook.equals(candidate.workbookSource)) {
                        resource = candidate;
                        break;
                    }
                }
            } else resource = snapshot.resolve(root.type, root.logicalId);
            if (resource == null)
                throw new UnresolvedExecutionDependencyException(root.type, root.logicalId,
                        "Selected " + root.type + " '" + root.logicalId + "' is unavailable");
            pending.add(resource);
        }

        List<Map<String, Object>> result = new ArrayList<Map<String, Object>>();
        Set<String> visited = new LinkedHashSet<String>();
        while (!pending.isEmpty()) {
            Resource current = pending.removeFirst();
            if (!visited.add(current.resourceId)) continue;
            if (!"ready".equals(current.state))
                throw new UnresolvedExecutionDependencyException(current.type, current.logicalId,
                        "Selected " + current.type + " '" + current.logicalId + "' is invalid");
            if (visited.size() > 1024)
                throw new UnresolvedExecutionDependencyException(current.type, current.logicalId,
                        "Selected execution dependency closure exceeds its resource limit");
            for (Map<String, Object> file : current.fileDependencies) {
                if (!Boolean.TRUE.equals(file.get("available")) || !"resolved".equals(file.get("resolution")))
                    throw new UnresolvedExecutionDependencyException(current.type, current.logicalId,
                            "A selected " + current.type + " file dependency is unavailable");
            }
            Map<String,Object> selectedSummary=summary(current,snapshot);
            // Execution capture needs the exact descriptor bytes even when Studio source browsing
            // policy hides the corresponding path from public inspection projections.
            Path executionSource=current.yamlSource!=null?current.yamlSource:current.textSource;
            if(executionSource!=null)
                selectedSummary.put("sourcePath",resources.fromInternalPath(executionSource,
                        PackageResourceResolver.Kind.FILE).logicalName());
            result.add(selectedSummary);
            for (Map<String, Object> reference : current.references) {
                Object targetId = reference.get("resourceId");
                if (targetId instanceof String) {
                    Resource target = snapshot.byId.get(targetId);
                    if (target == null)
                        throw new UnresolvedExecutionDependencyException(current.type, current.logicalId,
                                "A selected " + current.type + " dependency is unavailable");
                    pending.addLast(target);
                } else if (!"helper".equals(reference.get("targetKind"))
                        && "unresolved".equals(reference.get("resolution"))) {
                    throw new UnresolvedExecutionDependencyException(current.type, current.logicalId,
                            "Selected " + current.type + " dependency '" + reference.get("logicalId") + "' is unresolved");
                }
            }
        }
        return Collections.unmodifiableList(result);
    }

    /** Builds a Package-wide, revision-fenced index from the same safe references used by source inspection. */
    private Map<String, Object> fileIndex(Index index, String query, int offset, int limit) {
        final String needle = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        FileIndexSnapshot snapshot = fileIndexSnapshot(index);
        List<Map<String, Object>> matches = new ArrayList<Map<String, Object>>();
        for (Map<String, Object> file : snapshot.items)
            if (needle.isEmpty() || fileIndexMatches(file, needle)) matches.add(file);
        int start = Math.min(offset, matches.size());
        int end = Math.min(start + limit, matches.size());
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("items", new ArrayList<Map<String, Object>>(matches.subList(start, end)));
        result.put("total", Integer.valueOf(matches.size()));
        result.put("nextOffset", end < matches.size() ? Integer.valueOf(end) : null);
        result.put("packageRevision", index.revisionDigest);
        result.put("coverage", new LinkedHashMap<String, Object>(snapshot.coverage));
        result.put("revisionDigest", index.revisionDigest);
        return result;
    }

    private FileIndexSnapshot fileIndexSnapshot(Index index) {
        FileIndexSnapshot snapshot = index.packageFileIndex;
        if (snapshot != null) return snapshot;
        synchronized (index) {
            snapshot = index.packageFileIndex;
            if (snapshot == null) index.packageFileIndex = snapshot = buildFileIndexSnapshot(index);
        }
        return snapshot;
    }

    private FileIndexSnapshot buildFileIndexSnapshot(Index index) {
        Map<String, PackageFileIndexEntry> entries = new TreeMap<String, PackageFileIndexEntry>();
        Set<String> incompleteResources = new HashSet<String>();
        int resourcesScanned = 0;
        int truncatedReferenceSets = 0;
        boolean filesTruncated = false;
        for (Resource resource : index.ordered) {
            if (!("template".equals(resource.type) || "flow".equals(resource.type))) continue;
            resourcesScanned++;
            if (!"ready".equals(resource.state) || resource.yamlSource == null || !sourceAllowed(resource)) {
                incompleteResources.add(resource.resourceId);
                continue;
            }
            Map<String, Object> projection = source(index, resource);
            if (!Boolean.TRUE.equals(projection.get("available"))) {
                incompleteResources.add(resource.resourceId);
                continue;
            }
            if (Boolean.TRUE.equals(projection.get("fileReferencesUnavailable"))) incompleteResources.add(resource.resourceId);
            if (Boolean.TRUE.equals(projection.get("fileReferencesTruncated")) || resource.fileDependenciesTruncated) {
                incompleteResources.add(resource.resourceId);
                truncatedReferenceSets++;
            }
            String originPath = projection.get("logicalPath") instanceof String ? (String) projection.get("logicalPath") : null;
            Map<String, Object> safeResource = projection.get("resource") instanceof Map
                    ? castMap(projection.get("resource")) : Collections.<String, Object>emptyMap();
            String label = stringValue(safeResource.get("logicalId"));
            if (label == null || label.isEmpty()) label = stringValue(safeResource.get("name"));
            if (label == null || label.isEmpty()) label = resource.resourceId;

            Object rawReferences = projection.get("fileReferences");
            if (rawReferences instanceof List) for (Object rawReference : (List<?>) rawReferences) {
                if (!(rawReference instanceof Map)) { incompleteResources.add(resource.resourceId); continue; }
                Map<String, Object> reference = castMap(rawReference);
                String path = stringValue(reference.get("logicalPath"));
                String referenceId = stringValue(reference.get("referenceId"));
                if (!safeFileIndexPath(path) || referenceId == null || !referenceId.matches("[0-9a-f]{64}")) {
                    incompleteResources.add(resource.resourceId);
                    continue;
                }
                PackageFileIndexEntry entry = entries.get(path);
                if (entry == null) {
                    if (entries.size() >= MAX_PACKAGE_FILE_INDEX_ENTRIES) { filesTruncated = true; continue; }
                    entry = new PackageFileIndexEntry(path); entries.put(path, entry);
                }
                PackageFileIndexUse use = entry.use(resource, label, referenceId, originPath, true, null, "resolved");
            }

            for (Map<String, Object> dependency : resource.fileDependencies) {
                String path = stringValue(dependency.get("logicalId"));
                if (!safeFileIndexPath(path)) {
                    incompleteResources.add(resource.resourceId);
                    continue;
                }
                PackageFileIndexEntry entry = entries.get(path);
                if (entry == null) {
                    if (entries.size() >= MAX_PACKAGE_FILE_INDEX_ENTRIES) { filesTruncated = true; continue; }
                    entry = new PackageFileIndexEntry(path); entries.put(path, entry);
                }
                String referenceId = stringValue(dependency.get("referenceId"));
                boolean available = Boolean.TRUE.equals(dependency.get("available"))
                        && referenceId != null && referenceId.matches("[0-9a-f]{64}");
                PackageFileIndexUse use = entry.use(resource, label, available ? referenceId : null,
                        stringValue(dependency.get("originPath")), available,
                        stringValue(dependency.get("reason")), stringValue(dependency.get("resolution")));
                Object rawCallSites = dependency.get("callSites");
                if (rawCallSites instanceof List) for (Object callSite : (List<?>) rawCallSites)
                    if (callSite instanceof Map) use.addCallSite(castMap(callSite));
            }
        }

        List<Map<String, Object>> items = new ArrayList<Map<String, Object>>();
        for (PackageFileIndexEntry entry : entries.values()) {
            items.add(entry.toMap());
        }
        Map<String, Object> coverage = new LinkedHashMap<String, Object>();
        boolean complete = incompleteResources.isEmpty() && !filesTruncated;
        coverage.put("state", complete ? "COMPLETE" : "PARTIAL");
        coverage.put("complete", Boolean.valueOf(complete));
        coverage.put("resourcesScanned", Integer.valueOf(resourcesScanned));
        coverage.put("resourcesIncomplete", Integer.valueOf(incompleteResources.size()));
        coverage.put("referenceSetsTruncated", Integer.valueOf(truncatedReferenceSets));
        coverage.put("filesTruncated", Boolean.valueOf(filesTruncated));
        return new FileIndexSnapshot(items, coverage);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object value) { return (Map<String, Object>) value; }

    private static boolean safeFileIndexPath(String path) {
        if (path == null || path.isEmpty() || path.length() > 512 || path.startsWith("/")
                || path.indexOf('\\') >= 0 || containsControl(path)) return false;
        String[] parts = path.split("/", -1);
        for (String part : parts) if (part.isEmpty() || ".".equals(part) || "..".equals(part)) return false;
        return true;
    }

    private static boolean fileIndexMatches(Map<String, Object> file, String needle) {
        StringBuilder searchable = new StringBuilder(String.valueOf(file.get("path"))).append(' ');
        Object rawUses = file.get("uses");
        if (rawUses instanceof List) for (Object rawUse : (List<?>) rawUses) if (rawUse instanceof Map) {
            Map<?, ?> use = (Map<?, ?>) rawUse;
            searchable.append(use.get("label")).append(' ').append(use.get("type")).append(' ')
                    .append(use.get("resourceId")).append(' ').append(use.get("reason")).append(' ');
            Object rawCallSites = use.get("callSites");
            if (rawCallSites instanceof List) for (Object rawCallSite : (List<?>) rawCallSites)
                if (rawCallSite instanceof Map) searchable.append(((Map<?, ?>) rawCallSite).get("actionId")).append(' ');
        }
        return searchable.toString().toLowerCase(Locale.ROOT).contains(needle);
    }

    private static final class PackageFileIndexEntry {
        final String path;
        final Map<String, PackageFileIndexUse> uses = new LinkedHashMap<String, PackageFileIndexUse>();
        PackageFileIndexEntry(String path) { this.path = path; }
        PackageFileIndexUse use(Resource resource, String label, String referenceId, String originPath,
                                boolean available, String reason, String resolution) {
            String key = resource.type + ":" + resource.resourceId;
            PackageFileIndexUse use = uses.get(key);
            if (use == null) {
                use = new PackageFileIndexUse(resource.type, resource.resourceId, label, referenceId,
                        originPath, available, reason, resolution);
                uses.put(key, use);
            } else use.merge(referenceId, originPath, available, reason, resolution);
            return use;
        }
        Map<String, Object> toMap() {
            Map<String, Object> value = new LinkedHashMap<String, Object>();
            value.put("path", path);
            List<Map<String, Object>> projectedUses = new ArrayList<Map<String, Object>>();
            boolean available = false;
            String reason = null;
            for (PackageFileIndexUse use : uses.values()) {
                projectedUses.add(use.toMap());
                available |= use.available;
                if (reason == null && use.reason != null) reason = use.reason;
            }
            value.put("uses", projectedUses);
            value.put("available", Boolean.valueOf(available));
            if (!available && reason != null) value.put("reason", reason);
            return value;
        }
    }

    private static final class FileIndexSnapshot {
        final List<Map<String, Object>> items;
        final Map<String, Object> coverage;
        FileIndexSnapshot(List<Map<String, Object>> items, Map<String, Object> coverage) {
            this.items = Collections.unmodifiableList(new ArrayList<Map<String, Object>>(items));
            this.coverage = Collections.unmodifiableMap(new LinkedHashMap<String, Object>(coverage));
        }
    }

    private static final class PackageFileIndexUse {
        final String type, resourceId, label;
        String referenceId, originPath, reason, resolution;
        boolean available;
        final Map<String, Map<String, Object>> callSites = new LinkedHashMap<String, Map<String, Object>>();
        PackageFileIndexUse(String type, String resourceId, String label, String referenceId, String originPath,
                            boolean available, String reason, String resolution) {
            this.type = type; this.resourceId = resourceId; this.label = label; this.referenceId = referenceId;
            this.originPath = originPath; this.available = available; this.reason = reason; this.resolution = resolution;
        }
        void merge(String nextReferenceId, String nextOriginPath, boolean nextAvailable, String nextReason, String nextResolution) {
            if (referenceId == null) referenceId = nextReferenceId;
            if (originPath == null) originPath = nextOriginPath;
            if (nextAvailable) { available = true; reason = null; }
            else if (!available && reason == null) reason = nextReason;
            if (resolution == null) resolution = nextResolution;
        }
        void addCallSite(Map<String, Object> callSite) {
            Object rawActionId = callSite.get("actionId");
            String key = rawActionId == null ? callSite.toString() : String.valueOf(rawActionId);
            callSites.put(key, new LinkedHashMap<String, Object>(callSite));
        }
        Map<String, Object> toMap() {
            Map<String, Object> value = new LinkedHashMap<String, Object>();
            value.put("type", type); value.put("resourceId", resourceId); value.put("label", label);
            if (referenceId != null) value.put("referenceId", referenceId);
            if (originPath != null) value.put("originPath", originPath);
            value.put("available", Boolean.valueOf(available));
            if (reason != null) value.put("reason", reason);
            if (resolution != null) value.put("resolution", resolution);
            value.put("callSites", new ArrayList<Map<String, Object>>(callSites.values()));
            return value;
        }
    }

    private Map<String, Object> page(Index index, String type, String query, int offset, int limit, String sort, String direction) {
        String needle = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<Resource> matches = new ArrayList<Resource>();
        for (Resource resource : index.ordered) {
            if (type != null && !type.equals(resource.type)) continue;
            if (!needle.isEmpty() && !resource.matches(needle) && !matchesSourcePath(resource, needle)) continue;
            matches.add(resource);
        }
        final boolean reverse = "desc".equals(direction);
        Collections.sort(matches, new Comparator<Resource>() {
            @Override public int compare(Resource left, Resource right) {
                String leftValue = sortValue(left, sort), rightValue = sortValue(right, sort);
                int compared = compareResourceText(leftValue, rightValue);
                if (compared == 0) compared = compareResourceText(left.type, right.type);
                if (compared == 0) compared = compareResourceText(left.resourceId, right.resourceId);
                return reverse ? -compared : compared;
            }
        });
        if (offset > matches.size()) throw new IllegalArgumentException("offset exceeds the current resource list");
        int end = Math.min(matches.size(), offset + limit);
        List<Map<String, Object>> items = new ArrayList<Map<String, Object>>();
        for (int i = offset; i < end; i++) items.add(summary(matches.get(i), index));
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("items", items);
        result.put("total", matches.size());
        result.put("nextOffset", end < matches.size() ? Integer.valueOf(end) : null);
        result.put("diagnostics", index.diagnostics);
        result.put("revisionDigest", index.revisionDigest);
        return bounded(result);
    }

    /** Source-path search only includes descriptors the current catalog policy allows the caller to open. */
    private boolean matchesSourcePath(Resource resource, String query) {
        if (resource == null || resource.yamlSource == null || !sourceAllowed(resource)) return false;
        try {
            String path = resources.fromInternalPath(resource.yamlSource, PackageResourceResolver.Kind.FILE).logicalName();
            return path.toLowerCase(Locale.ROOT).contains(query);
        } catch (Exception denied) { return false; }
    }

    private static String sortValue(Resource resource, String sort) {
        if ("type".equals(sort)) return resource.type;
        if ("logicalId".equals(sort)) return resource.logicalId;
        if ("state".equals(sort)) return resource.state;
        return resource.name == null || resource.name.isEmpty()
                ? (resource.logicalId == null || resource.logicalId.isEmpty() ? resource.resourceId : resource.logicalId)
                : resource.name;
    }

    private static int compareResourceText(String left, String right) {
        String a = left == null ? "" : left;
        String b = right == null ? "" : right;
        int compared = String.CASE_INSENSITIVE_ORDER.compare(a, b);
        return compared == 0 ? a.compareTo(b) : compared;
    }

    private Map<String, Object> detail(Index index, Resource resource) {
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("resource", summary(resource, index));
        result.put("definition", resource.definition);
        List<String> actionOrder = explicitActionOrder(resource.definition);
        if (actionOrder != null) result.put("actionOrder", actionOrder);
        result.put("diagnostics", resource.diagnostics);
        result.put("revisionDigest", index.revisionDigest);
        return bounded(result);
    }

    /**
     * JavaScript sorts integer-like object keys ahead of other keys when parsing
     * JSON. Include the YAML authored order only when that behavior could change
     * an actions map's order; ordinary action maps retain their JSON insertion order.
     */
    private static List<String> explicitActionOrder(Map<String, Object> definition) {
        Object rawActions = definition == null ? null : definition.get("actions");
        if (!(rawActions instanceof Map)) return null;
        Map<?, ?> actions = (Map<?, ?>) rawActions;
        boolean hasArrayIndex = false;
        for (Object key : actions.keySet()) {
            if (javascriptArrayIndex(String.valueOf(key))) { hasArrayIndex = true; break; }
        }
        if (!hasArrayIndex) return null;
        List<String> order = new ArrayList<String>();
        for (Object key : actions.keySet()) order.add(String.valueOf(key));
        return order;
    }

    private static boolean javascriptArrayIndex(String key) {
        if ("0".equals(key)) return true;
        if (key == null || key.isEmpty() || key.charAt(0) < '1' || key.charAt(0) > '9') return false;
        for (int i = 1; i < key.length(); i++) if (key.charAt(i) < '0' || key.charAt(i) > '9') return false;
        try { return Long.parseLong(key) < 4294967295L; }
        catch (NumberFormatException tooLarge) { return false; }
    }

    private Map<String, Object> source(Index index, Resource resource) {
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("resource", summary(resource, index));
        result.put("revisionDigest", index.revisionDigest);
        if (resource.yamlSource != null) {
            if (!sourceAllowed(resource)) {
                result.put("available", Boolean.FALSE);
                result.put("reason", sourceUnavailableReason(resource));
                return bounded(result);
            }
            try {
                String logicalPath = resources.fromInternalPath(resource.yamlSource, PackageResourceResolver.Kind.FILE).logicalName();
                String original = decodeUtf8(readBounded(resource.yamlSource, maxSourceBytes));
                Object authored = parseYaml(original);
                Object safe = sourceYamlProjection(yamlMapping(authored),"",logicalPath);
                String safeOriginal = scrubSourceText(original, logicalPath);
                // YAML comments are invisible to parsed-value redaction. Never expose
                // the authored document under a redaction policy, even when its
                // parsed fields look harmless: private comments would bypass masking.
                // Byte-exact display is allowed only when redaction is disabled and
                // both the parsed and text-level safety checks leave it unchanged.
                boolean redacted = redactionEnabled || !deepEquals(authored, safe) || !original.equals(safeOriginal);
                String text = redacted ? dumpYaml(safe) : original;
                if (utf8(text).length > maxSourceBytes) {
                    result.put("available", Boolean.FALSE);
                    result.put("reason", "size-limit");
                    return bounded(result);
                }
                result.put("available", Boolean.TRUE);
                result.put("logicalPath", logicalPath);
                result.put("format", "yaml");
                result.put("text", text);
                result.put("redacted", Boolean.valueOf(redacted));
                result.put("projectionKind", redacted ? "sanitized" : "original");
                SourceFileReferences references = sourceFileReferences(resource, safe);
                result.put("fileReferences", references.items);
                result.put("fileReferencesTruncated", Boolean.valueOf(references.truncated));
                result.put("fileReferencesUnavailable", Boolean.valueOf(references.unavailable));
                return bounded(result);
            } catch (ResponseTooLargeException oversized) {
                result.put("available", Boolean.FALSE);
                result.put("reason", "size-limit");
                return bounded(result);
            } catch (CharacterCodingException binary) {
                result.put("available", Boolean.FALSE);
                result.put("reason", "binary");
                return bounded(result);
            } catch (Exception ignored) {
                result.put("available", Boolean.FALSE);
                result.put("reason", sourceUnavailableReason(resource));
                return bounded(result);
            }
        }
        if (resource.textSource != null) {
            try {
                String logicalPath = resource.textSourceLogicalPath == null
                        ? resources.fromInternalPath(resource.textSource, PackageResourceResolver.Kind.FILE).logicalName()
                        : resource.textSourceLogicalPath;
                String reason=textSourceReason(resource,resource.textSource);
                if (reason != null) {
                    result.put("available", Boolean.FALSE);
                    result.put("reason", reason);
                    return bounded(result);
                }
                String text = decodeUtf8(readBounded(resource.textSource, maxSourceBytes));
                result.put("available", Boolean.TRUE);
                result.put("format", sourceFormat(logicalPath));
                result.put("logicalPath", logicalPath);
                String projected = scrubSourceText(text, logicalPath);
                result.put("text", projected);
                result.put("redacted", Boolean.valueOf(!text.equals(projected)));
                result.put("projectionKind", text.equals(projected) ? "original" : "sanitized");
                SourceFileReferences references = resource.textSourceExternal
                        ? sourceFileReferences(Collections.<String,SourceFileReference>emptyMap())
                        : packageFileSourceReferences(resource.textSource, logicalPath, projected);
                result.put("fileReferences", references.items);
                result.put("fileReferencesTruncated", Boolean.valueOf(references.truncated));
                result.put("fileReferencesUnavailable", Boolean.valueOf(references.unavailable));
                return bounded(result);
            } catch (ResponseTooLargeException oversized) {
                result.put("available", Boolean.FALSE);
                result.put("reason", "size-limit");
                return bounded(result);
            } catch (CharacterCodingException binary) {
                result.put("available", Boolean.FALSE);
                result.put("reason", "binary");
                return bounded(result);
            } catch (Exception ignored) {
                result.put("available", Boolean.FALSE);
                result.put("reason", sourceUnavailableReason(resource));
                return bounded(result);
            }
        }
        if (resource.textSourceCandidate != null) {
            String reason = textSourceUnavailableReason(resource);
            result.put("available", Boolean.FALSE);
            result.put("reason", reason);
            return bounded(result);
        }
        result.put("available", Boolean.FALSE);
        result.put("reason", sourceUnavailableReason(resource));
        return bounded(result);
    }

    private Map<String, Object> sourceFile(Index index, Resource resource, String referenceId, String sourceOriginPath) {
        if (referenceId == null || !referenceId.matches("[0-9a-f]{64}")
                || resource.yamlSource == null || !sourceAllowed(resource)) throw new ResourceNotFoundException();
        try {
            Object authored = loadYaml(resource.yamlSource, maxSourceBytes);
            String parentLogicalPath=resources.fromInternalPath(resource.yamlSource,PackageResourceResolver.Kind.FILE).logicalName();
            Object safe = sourceYamlProjection(yamlMapping(authored), "",parentLogicalPath);
            SourceFileReference selected = null;
            Map<String, SourceFileReference> references;
            if (sourceOriginPath == null || whitespaceOnly(sourceOriginPath)
                    || resources.fromInternalPath(resource.yamlSource, PackageResourceResolver.Kind.FILE).logicalName().equals(sourceOriginPath)) {
                references = resolveSourceFileReferences(resource, safe);
            } else {
                PackageResourceResolver.PackageResource origin = resources.resolvePackageRelative(sourceOriginPath, PackageResourceResolver.Kind.FILE);
                if (!isReachableSourceFile(resource, origin.canonicalPath())) throw new ResourceNotFoundException();
                if (!referencedTextPathAllowed(origin.logicalName()) || deniedSourcePath(origin.logicalName())) throw new ResourceNotFoundException();
                String originText = decodeUtf8(readBounded(origin.canonicalPath(), maxSourceBytes));
                references = resolveSourceFileReferences(resource, origin.canonicalPath(), scrubSourceText(originText, origin.logicalName()));
            }
            for (SourceFileReference candidate : references.values()) {
                if (referenceId.equals(candidate.id)) { selected = candidate; break; }
            }
            if (selected == null) throw new ResourceNotFoundException();
            String text = decodeUtf8(readBounded(selected.path, maxSourceBytes));
            String projected = scrubSourceText(text, selected.logicalPath);
            Map<String, Object> result = new LinkedHashMap<String, Object>();
            result.put("resource", summary(resource, index));
            result.put("available", Boolean.TRUE);
            result.put("format", "text");
            result.put("logicalPath", selected.logicalPath);
            result.put("text", projected);
            result.put("redacted", Boolean.valueOf(!text.equals(projected)));
            result.put("projectionKind", text.equals(projected) ? "original" : "sanitized");
            SourceFileReferences nested = sourceFileReferences(resource, selected.path, projected);
            result.put("fileReferences", nested.items);
            result.put("fileReferencesTruncated", Boolean.valueOf(nested.truncated));
            result.put("fileReferencesUnavailable", Boolean.valueOf(nested.unavailable));
            result.put("revisionDigest", index.revisionDigest);
            return bounded(result);
        } catch (ResourceNotFoundException missing) {
            throw missing;
        } catch (ResponseTooLargeException oversized) {
            Map<String, Object> result = new LinkedHashMap<String, Object>();
            result.put("resource", summary(resource, index));
            result.put("available", Boolean.FALSE);
            result.put("reason", "size-limit");
            result.put("revisionDigest", index.revisionDigest);
            return bounded(result);
        } catch (CharacterCodingException binary) {
            Map<String, Object> result = new LinkedHashMap<String, Object>();
            result.put("resource", summary(resource, index));
            result.put("available", Boolean.FALSE);
            result.put("reason", "binary");
            result.put("revisionDigest", index.revisionDigest);
            return bounded(result);
        } catch (Exception unavailable) {
            throw new ResourceNotFoundException();
        }
    }

    private SourceFileReferences sourceFileReferences(Resource parent, Object projectedYaml) {
        SourceReferenceDiscovery discovery = discoverSourceFileReferences(parent, projectedYaml);
        return sourceFileReferences(discovery);
    }

    private SourceFileReferences sourceFileReferences(Resource parent, Path sourcePath, String projectedText) {
        SourceReferenceDiscovery discovery = discoverSourceFileReferences(parent, sourcePath, projectedText);
        return sourceFileReferences(discovery);
    }

    private SourceFileReferences sourceFileReferences(Map<String, SourceFileReference> resolved) {
        return sourceFileReferences(resolved, false);
    }

    private SourceFileReferences sourceFileReferences(Map<String, SourceFileReference> resolved, boolean unavailable) {
        List<Map<String, Object>> items = new ArrayList<Map<String, Object>>();
        int count = 0;
        for (SourceFileReference reference : resolved.values()) {
            if (count++ >= MAX_SOURCE_REFERENCES) break;
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("referenceId", reference.id);
            item.put("logicalPath", reference.logicalPath);
            item.put("available", Boolean.TRUE);
            items.add(item);
        }
        return new SourceFileReferences(items, resolved.size() > MAX_SOURCE_REFERENCES, unavailable);
    }

    private SourceFileReferences sourceFileReferences(SourceReferenceDiscovery discovery) {
        return sourceFileReferences(discovery.references, discovery.unavailable);
    }

    /** Resolves authored Action values while publishing only canonical, policy-checked Package metadata. */
    private void indexActionFileDependencies(Resource resource) {
        if (resource == null || resource.yamlSource == null
                || !("template".equals(resource.type) || "flow".equals(resource.type))) return;
        if (!sourceAllowed(resource)) return;
        Map<String, Object> authored;
        try { authored = yamlMapping(loadYaml(resource.yamlSource, maxSourceBytes)); }
        catch (Exception unavailable) { return; }
        String originPath;
        try { originPath = resources.fromInternalPath(resource.yamlSource, PackageResourceResolver.Kind.FILE).logicalName(); }
        catch (Exception unavailable) { return; }
        // Publish only references surviving the exact projection used by source()
        // and sourceFile(). Otherwise redacted call/payload strings would reveal
        // private filenames and produce reference IDs the file viewer rejects.
        Object safeActions = yamlMapping(sourceYamlProjection(authored, "", originPath)).get("actions");
        if (!(safeActions instanceof Map)) return;

        Map<String, MutableActionFileDependency> resolved = new LinkedHashMap<String, MutableActionFileDependency>();
        ActionFileDependencyDiscovery discovery = new ActionFileDependencyDiscovery();
        FileExpressionResolver resolver = new FileExpressionResolver(packageRoot);
        for (Map.Entry<?, ?> action : ((Map<?, ?>) safeActions).entrySet()) {
            String actionId = scrub(String.valueOf(action.getKey()));
            collectActionFileDependencies(resource, action.getValue(), actionId, originPath, resolver, discovery, resolved);
            if (discovery.truncated) break;
        }

        for (MutableActionFileDependency dependency : resolved.values()) {
            Map<String, Object> value = new LinkedHashMap<String, Object>();
            value.put("type", "file");
            value.put("targetKind", "package-file");
            if (dependency.logicalPath != null) value.put("logicalId", dependency.logicalPath);
            value.put("resourceId", null);
            value.put("resolution", dependency.resolution);
            value.put("available", Boolean.valueOf(dependency.available));
            if (dependency.reason != null) value.put("reason", dependency.reason);
            if (dependency.referenceId != null) value.put("referenceId", dependency.referenceId);
            if (dependency.originPath != null) value.put("originPath", dependency.originPath);
            List<Map<String, Object>> callSites = new ArrayList<Map<String, Object>>();
            for (String referringAction : dependency.actionIds) {
                Map<String, Object> callSite = new LinkedHashMap<String, Object>();
                callSite.put("kind", "action");
                callSite.put("resourceId", resource.resourceId);
                callSite.put("actionId", referringAction);
                callSites.add(callSite);
            }
            value.put("callSites", callSites);
            resource.fileDependencies.add(value);
        }
        resource.fileDependenciesTruncated = discovery.truncated;
    }

    private void collectActionFileDependencies(Resource resource, Object value, String actionId, String originPath,
                                               FileExpressionResolver resolver, ActionFileDependencyDiscovery discovery,
                                               Map<String, MutableActionFileDependency> resolved) {
        if (discovery.truncated) return;
        if (value instanceof Map) {
            for (Object child : ((Map<?, ?>) value).values())
                collectActionFileDependencies(resource, child, actionId, originPath, resolver, discovery, resolved);
            return;
        }
        if (value instanceof Iterable) {
            for (Object child : (Iterable<?>) value)
                collectActionFileDependencies(resource, child, actionId, originPath, resolver, discovery, resolved);
            return;
        }
        if (!(value instanceof String)) return;

        List<String> authoredPaths;
        try { authoredPaths = resolver.extractReferences((String) value); }
        catch (Exception invalidExpression) {
            addUnavailableActionFileDependency(resolved, "invalid", "invalid-reference", actionId);
            return;
        }
        for (String authoredPath : authoredPaths) {
            if (discovery.count++ >= MAX_SOURCE_REFERENCES) {
                discovery.truncated = true;
                return;
            }
            if (!sourceAllowed(resource)) {
                addUnavailableActionFileDependency(resolved, "blocked", sourceUnavailableReason(resource), actionId);
                continue;
            }
            try {
                Path canonical = resolver.resolve(authoredPath, resource.yamlSource.getParent());
                PackageResourceResolver.PackageResource target = resources.fromInternalPath(canonical, PackageResourceResolver.Kind.FILE);
                String logical = target.logicalName();
                String reason = actionFileUnavailableReason(logical, target.canonicalPath());
                String key = "path:" + logical;
                MutableActionFileDependency dependency = resolved.get(key);
                if (dependency == null) {
                    dependency = new MutableActionFileDependency(logical, sourceReferenceId(resource.resourceId, logical), originPath,
                            reason == null ? "resolved" : "blocked", reason == null, reason);
                    resolved.put(key, dependency);
                }
                dependency.actionIds.add(actionId);
            } catch (Exception failure) {
                String reason = fileExpressionFailureReason(failure);
                if ("missing".equals(reason)) {
                    try {
                        Path candidate = resources.internalCandidate(resource.yamlSource.getParent().resolve(authoredPath));
                        String logical = resources.packageRoot().relativize(candidate).toString().replace('\\', '/');
                        if (!deniedSourcePath(logical) && referencedTextPathAllowed(logical)) {
                            String key = "path:" + logical;
                            MutableActionFileDependency dependency = resolved.get(key);
                            if (dependency == null) {
                                dependency = new MutableActionFileDependency(logical, null, originPath, "missing", false, "missing");
                                resolved.put(key, dependency);
                            }
                            dependency.actionIds.add(actionId);
                            continue;
                        }
                    } catch (Exception outsideOrUncanonicalizable) { /* Missing paths need an in-Package canonical candidate. */ }
                }
                addUnavailableActionFileDependency(resolved, reason, reason, actionId);
            }
        }
    }

    private String actionFileUnavailableReason(String logicalPath, Path canonicalPath) {
        if (!referencedTextPathAllowed(logicalPath)) return "unsupported-file-type";
        if (deniedSourcePath(logicalPath)) return sourceGlobDenied(logicalPath) ? "forbidden" : "sensitive-path";
        String policy = packageSourceReason(logicalPath, canonicalPath);
        if (policy != null) return policy;
        if (!Files.isRegularFile(canonicalPath, LinkOption.NOFOLLOW_LINKS)) return "forbidden";
        try {
            if (Files.size(canonicalPath) > maxSourceBytes) return "size-limit";
            if (!isUtf8Text(canonicalPath)) return "binary-file";
        } catch (Exception unavailable) { return "unavailable"; }
        return null;
    }

    private static String fileExpressionFailureReason(Exception failure) {
        String message = failure == null ? "" : String.valueOf(failure.getMessage()).toLowerCase(Locale.ROOT);
        if (message.contains("not found") || message.contains("no such file")) return "missing";
        if (message.contains("escapes") || message.contains("invalid") || message.contains("must be")) return "invalid";
        return "unavailable";
    }

    private static void addUnavailableActionFileDependency(Map<String, MutableActionFileDependency> dependencies,
                                                            String resolution, String reason, String actionId) {
        String key = "unavailable:" + resolution + ":" + reason + ":" + actionId;
        MutableActionFileDependency dependency = dependencies.get(key);
        if (dependency == null) {
            dependency = new MutableActionFileDependency(null, null, null, resolution, false, reason);
            dependencies.put(key, dependency);
        }
        dependency.actionIds.add(actionId);
    }

    private static final class ActionFileDependencyDiscovery {
        int count;
        boolean truncated;
    }

    private static final class MutableActionFileDependency {
        final String logicalPath, referenceId, originPath, resolution, reason;
        final boolean available;
        final Set<String> actionIds = new LinkedHashSet<String>();
        MutableActionFileDependency(String logicalPath, String referenceId, String originPath,
                                    String resolution, boolean available, String reason) {
            this.logicalPath = logicalPath; this.referenceId = referenceId; this.originPath = originPath;
            this.resolution = resolution; this.available = available; this.reason = reason;
        }
    }

    private SourceFileReferences packageFileSourceReferences(Path sourcePath, String sourceLogicalPath, String projectedText) {
        SourceReferenceDiscovery discovery = new SourceReferenceDiscovery();
        FileExpressionResolver resolver = new FileExpressionResolver(packageRoot);
        List<String> authoredPaths;
        try { authoredPaths = resolver.extractReferences(projectedText); }
        catch (Exception invalidExpression) { discovery.unavailable = true; return sourceFileReferences(discovery); }
        for (String authoredPath : authoredPaths) {
            if (discovery.references.size() >= MAX_SOURCE_REFERENCES + 1) break;
            try {
                Path canonical = resolver.resolve(authoredPath, sourcePath.getParent());
                Path authoredTarget=authoredTargetPath(authoredPath,sourcePath.getParent());
                PackageResourceResolver.PackageResource target = resources.fromInternalPath(canonical, PackageResourceResolver.Kind.FILE);
                String logical = target.logicalName();
                if (!packageSourceAllowed(logical,target.canonicalPath()) || !referencedTextPathAllowed(logical) || sourceGlobDenied(logical)
                        || Files.size(target.canonicalPath()) > maxSourceBytes || !isUtf8Text(target.canonicalPath())) {
                    discovery.unavailable = true;
                    continue;
                }
                String id = sourceReferenceId(sourceLogicalPath, logical);
                if (!discovery.references.containsKey(id)) discovery.references.put(id, new SourceFileReference(id, logical, target.canonicalPath(),authoredTarget));
            } catch (Exception unavailable) { discovery.unavailable = true; }
        }
        return sourceFileReferences(discovery);
    }

    private Map<String, SourceFileReference> resolveSourceFileReferences(Resource parent, Object projectedYaml) {
        return discoverSourceFileReferences(parent, projectedYaml).references;
    }

    /** Authoring source grants only executable Action values and evidence collector calls. */
    private Map<String,SourceFileReference> resolveAuthoringActionFileReferences(Resource parent,Path descriptorPath) throws Exception {
        if(parent==null||descriptorPath==null||!sourceAllowed(parent))return Collections.emptyMap();
        Map<?,?> descriptor=yamlMapping(loadYaml(descriptorPath,maxSourceBytes));
        Object rawActions=descriptor.get("actions");
        if(!(rawActions instanceof Map<?,?>))return Collections.emptyMap();
        SourceReferenceDiscovery discovery=new SourceReferenceDiscovery();
        FileExpressionResolver resolver=new FileExpressionResolver(packageRoot);
        for(Object actionValue:((Map<?,?>)rawActions).values()) {
            if(!(actionValue instanceof Map<?,?>))continue;
            for(Map.Entry<?,?> field:((Map<?,?>)actionValue).entrySet()) {
                Object key=field.getKey();Object fieldValue=field.getValue();
                if(!(key instanceof String))continue;
                String fieldName=((String)key).toLowerCase(Locale.ROOT);
                if("value".equals(fieldName)) {
                    collectAuthoringTypedValueReferences(parent,fieldValue,descriptorPath.getParent(),resolver,discovery,0);
                } else if(AUTHORING_ACTION_REFERENCE_FIELDS.contains(fieldName)&&fieldValue instanceof String) {
                    collectSourceFileReferences(parent,(String)fieldValue,descriptorPath.getParent(),resolver,discovery);
                } else if("evidence".equals(fieldName)&&fieldValue instanceof Map<?,?>) {
                    collectAuthoringEvidenceCalls(parent,(Map<?,?>)fieldValue,descriptorPath.getParent(),resolver,discovery);
                }
            }
        }
        return discovery.references;
    }

    private void collectAuthoringTypedValueReferences(Resource parent,Object value,Path originDirectory,
                                                     FileExpressionResolver resolver,SourceReferenceDiscovery discovery,int depth) {
        if(depth>MAX_NESTED_SOURCE_DEPTH){discovery.unavailable=true;return;}
        if(value instanceof Map<?,?>) {
            for(Object child:((Map<?,?>)value).values())
                collectAuthoringTypedValueReferences(parent,child,originDirectory,resolver,discovery,depth+1);
        } else if(value instanceof Iterable<?>) {
            for(Object child:(Iterable<?>)value)
                collectAuthoringTypedValueReferences(parent,child,originDirectory,resolver,discovery,depth+1);
        } else if(value instanceof String) {
            collectSourceFileReferences(parent,(String)value,originDirectory,resolver,discovery);
        }
    }

    private void collectAuthoringEvidenceCalls(Resource parent,Map<?,?> evidence,Path originDirectory,
                                               FileExpressionResolver resolver,SourceReferenceDiscovery discovery) {
        for(Map.Entry<?,?> entry:evidence.entrySet()) {
            if(entry.getKey() instanceof String&&((String)entry.getKey()).startsWith("x-"))continue;
            Object collectorValue=entry.getValue();
            if(!(collectorValue instanceof Map<?,?>))continue;
            Object call=((Map<?,?>)collectorValue).get("call");
            if(call instanceof String)
                collectSourceFileReferences(parent,(String)call,originDirectory,resolver,discovery);
        }
    }

    private SourceReferenceDiscovery discoverSourceFileReferences(Resource parent, Object projectedYaml) {
        SourceReferenceDiscovery discovery = new SourceReferenceDiscovery();
        if (parent == null || parent.yamlSource == null) return discovery;
        if ("tool".equals(parent.type)) {
            if (!sourceAllowed(parent)) return discovery;
            Object manifestPath = parent.provenance.get("toolGroupManifest");
            if (!(manifestPath instanceof String) || ((String) manifestPath).trim().isEmpty()) return discovery;
            try {
                PackageResourceResolver.PackageResource target = resources.resolvePackageRelative(
                        (String) manifestPath, PackageResourceResolver.Kind.FILE);
                String logical = target.logicalName();
                if (!packageSourceAllowed(logical, target.canonicalPath()) || deniedSourcePath(logical)
                        || !referencedTextPathAllowed(logical) || Files.size(target.canonicalPath()) > maxSourceBytes
                        || !isUtf8Text(target.canonicalPath())) {
                    discovery.unavailable = true;
                    return discovery;
                }
                String id = sourceReferenceId(parent.resourceId, logical);
                Path authoredTarget=authoredTargetPath((String)manifestPath,packageRoot);
                discovery.references.put(id, new SourceFileReference(id, logical, target.canonicalPath(),authoredTarget));
            } catch (Exception unavailable) { discovery.unavailable = true; }
            return discovery;
        }
        if (!("template".equals(parent.type) || "flow".equals(parent.type))) return discovery;
        FileExpressionResolver resolver = new FileExpressionResolver(packageRoot);
        collectSourceFileReferences(parent, projectedYaml, resolver, discovery);
        return discovery;
    }

    private Map<String, SourceFileReference> resolveSourceFileReferences(Resource parent, Path sourcePath, String projectedText) {
        return discoverSourceFileReferences(parent, sourcePath, projectedText).references;
    }

    private SourceReferenceDiscovery discoverSourceFileReferences(Resource parent, Path sourcePath, String projectedText) {
        SourceReferenceDiscovery discovery = new SourceReferenceDiscovery();
        if (parent == null || sourcePath == null || !sourceAllowed(parent)) return discovery;
        FileExpressionResolver resolver = new FileExpressionResolver(packageRoot);
        collectSourceFileReferences(parent, projectedText, sourcePath.getParent(), resolver, discovery);
        return discovery;
    }

    private void collectSourceFileReferences(Resource parent, Object value, FileExpressionResolver resolver,
                                             SourceReferenceDiscovery discovery) {
        if (discovery.references.size() >= MAX_SOURCE_REFERENCES + 1) return;
        if (value instanceof Map) {
            for (Object child : ((Map<?, ?>) value).values()) collectSourceFileReferences(parent, child, resolver, discovery);
            return;
        }
        if (value instanceof Iterable) {
            for (Object child : (Iterable<?>) value) collectSourceFileReferences(parent, child, resolver, discovery);
            return;
        }
        if (!(value instanceof String)) return;
        collectSourceFileReferences(parent, (String) value, parent.yamlSource.getParent(), resolver, discovery);
    }

    private void collectSourceFileReferences(Resource parent, String text, Path originDirectory,
                                             FileExpressionResolver resolver, SourceReferenceDiscovery discovery) {
        if (discovery.references.size() >= MAX_SOURCE_REFERENCES + 1) return;
        List<String> paths;
        try { paths = resolver.extractReferences(text); }
        catch (Exception invalidExpression) { discovery.unavailable = true; return; }
        for (String authoredPath : paths) {
            if (discovery.references.size() >= MAX_SOURCE_REFERENCES + 1) return;
            try {
                Path canonical = resolver.resolve(authoredPath, originDirectory);
                Path authoredTarget=authoredTargetPath(authoredPath,originDirectory);
                PackageResourceResolver.PackageResource target = resources.fromInternalPath(canonical, PackageResourceResolver.Kind.FILE);
                String logical = target.logicalName();
                if (!packageSourceAllowed(logical, target.canonicalPath())
                        || !referencedTextPathAllowed(logical) || deniedSourcePath(logical)
                        || Files.size(target.canonicalPath()) > maxSourceBytes
                        || !isUtf8Text(target.canonicalPath())) {
                    discovery.unavailable = true;
                    continue;
                }
                String id = sourceReferenceId(parent.resourceId, logical);
                if (!discovery.references.containsKey(id)) discovery.references.put(id, new SourceFileReference(id, logical, target.canonicalPath(),authoredTarget));
            } catch (Exception unavailable) { discovery.unavailable = true; }
        }
    }

    private Path authoredTargetPath(String authoredPath,Path originDirectory) {
        Path parsed=Paths.get(authoredPath.replace('/',File.separatorChar));
        boolean relativeToOrigin=authoredPath.startsWith("./")||authoredPath.startsWith("../");
        Path base=relativeToOrigin&&originDirectory!=null?originDirectory:packageRoot;
        Path candidate=base.resolve(parsed).normalize();
        if(!candidate.startsWith(packageRoot))throw new ResourceNotFoundException();
        return candidate;
    }

    private static boolean containsControl(String value) {
        for(int i=0;i<value.length();i++)if(Character.isISOControl(value.charAt(i)))return true;
        return false;
    }

    private boolean isReachableSourceFile(Resource resource, Path requested) throws Exception {
        Path target = resources.fromInternalPath(requested, PackageResourceResolver.Kind.FILE).canonicalPath();
        if (target.equals(resources.fromInternalPath(resource.yamlSource, PackageResourceResolver.Kind.FILE).canonicalPath())) return true;
        Map<String, SourceFileReference> direct = resolveSourceFileReferences(resource, resource.definition);
        java.util.ArrayDeque<Path> pending = new java.util.ArrayDeque<Path>();
        Map<Path, Integer> depth = new HashMap<Path, Integer>();
        for (SourceFileReference reference : direct.values()) {
            Path canonical = reference.path.toRealPath();
            if (!depth.containsKey(canonical)) { pending.add(canonical); depth.put(canonical, Integer.valueOf(1)); }
        }
        int visited = 0;
        while (!pending.isEmpty() && visited++ < MAX_NESTED_SOURCE_FILES) {
            Path current = pending.remove();
            if (current.equals(target)) return true;
            int currentDepth = depth.get(current).intValue();
            if (currentDepth >= MAX_NESTED_SOURCE_DEPTH) continue;
            try {
                String logical = resources.fromInternalPath(current, PackageResourceResolver.Kind.FILE).logicalName();
                String content = scrubSourceText(decodeUtf8(readBounded(current, maxSourceBytes)), logical);
                for (SourceFileReference nested : resolveSourceFileReferences(resource, current, content).values()) {
                    Path canonical = nested.path.toRealPath();
                    if (!depth.containsKey(canonical)) { pending.add(canonical); depth.put(canonical, Integer.valueOf(currentDepth + 1)); }
                }
            } catch (Exception unavailable) { /* Invalid or unreadable nested sources cannot authorize further navigation. */ }
        }
        return false;
    }

    private void indexReferencedSources(Index index, Resource resource) {
        indexActionFileDependencies(resource);
        if (!sourceAllowed(resource)) return;
        for (SourceFileReference reference : resolveSourceFileReferences(resource, resource.definition).values())
            index.files.add(reference.path);
    }

    private boolean referencedTextPathAllowed(String logicalPath) {
        return textExtension(logicalPath);
    }

    private Set<String> safeFileExpressionTokens(String text, String sourceLogicalPath) {
        Set<String> preserved = new LinkedHashSet<String>();
        if (text == null || sourceLogicalPath == null || sourceLogicalPath.isEmpty()) return preserved;
        try {
            Path source = resources.resolvePackageRelative(sourceLogicalPath, PackageResourceResolver.Kind.FILE).canonicalPath();
            FileExpressionResolver resolver = new FileExpressionResolver(packageRoot);
            for (String authoredPath : resolver.extractReferences(text)) {
                try {
                    Path canonical = resolver.resolve(authoredPath, source.getParent());
                    PackageResourceResolver.PackageResource target = resources.fromInternalPath(canonical, PackageResourceResolver.Kind.FILE);
                    String logical = target.logicalName();
                    boolean configurationSource = sourceLogicalPath.startsWith("config/");
                    boolean allowed = configurationSource
                            ? packageSourceAllowed(logical,target.canonicalPath()) && !sourceGlobDenied(logical) && !sensitiveSourcePath(logical)
                            : packageSourceAllowed(logical,target.canonicalPath()) && !deniedSourcePath(logical);
                    if (!allowed || !referencedTextPathAllowed(logical)
                            || Files.size(target.canonicalPath()) > maxSourceBytes || !isUtf8Text(target.canonicalPath())) continue;
                    preserved.add("&{" + authoredPath + "}");
                } catch (Exception unavailable) { /* Unsafe and unavailable expressions are still scrubbed as ordinary text. */ }
            }
        } catch (Exception unavailable) { /* Sources without a canonical package origin have no preserved file tokens. */ }
        return preserved;
    }

    private String sourceReferenceId(String resourceId, String logicalPath) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(utf8(resourceId));
            digest.update((byte) 0);
            digest.update(utf8(logicalPath));
            return hex(digest.digest());
        } catch (Exception unavailable) { throw new IllegalStateException("SHA-256 is unavailable", unavailable); }
    }

    private Map<String, Object> bounded(Map<String, Object> value) {
        int bytes = utf8(new Yaml().dump(value)).length;
        if (bytes > maxResponseBytes) throw new ResponseTooLargeException();
        return value;
    }

    private Index index() throws Exception {
        if (!cacheEnabled || cacheUnavailable) return buildIndex();
        PackageWatch watch;
        try { watch = packageWatch(); }
        catch (Exception unavailable) { cacheUnavailable = true; return buildIndex(); }
        for (int attempt = 0; attempt < 3; attempt++) {
            long version = watch.version();
            Index cached = cachedIndex;
            if (cached != null && cachedIndexVersion == version && cachedSnapshotIsFresh(cached, watch)) {
                InspectionMetrics.JVM.add(INDEX_HIT, 1); return cached;
            }
            InspectionMetrics.JVM.add(INDEX_MISS, 1);
            Map<Path,FileStamp> directoriesBefore = watch.directoryStamps();
            if (directoriesBefore == null) { cacheUnavailable = true; close(); return buildIndex(); }
            Index built = buildIndex();
            if (!built.cacheSnapshotSupported) { cacheUnavailable = true; close(); return built; }
            if (!built.cacheSnapshotStable) continue;
            try {
                watch.registerFileParents(built.files);
                watch.registerFileParents(built.validationSourceFiles);
            }
            catch (Exception unavailable) {
                cacheUnavailable = true;
                close();
                return built;
            }
            long after = watch.version();
            Map<Path,FileStamp> directoriesAfter = watch.directoryStamps();
            if (after == version && sameStampMaps(directoriesBefore, directoriesAfter)) {
                built.watchedDirectoryStamps = directoriesAfter;
                cachedIndex = built;
                cachedIndexVersion = after;
                return built;
            }
        }
        throw new ResourceLimitException();
    }

    private boolean cachedSnapshotIsFresh(Index index, PackageWatch watch) {
        if (!index.cacheSnapshotSupported || !index.cacheSnapshotStable
                || !sameFileStamps(index.sourceFileStamps)) return false;
        return sameStampMaps(index.watchedDirectoryStamps, watch.directoryStamps());
    }

    private static boolean sameStampMaps(Map<Path,FileStamp> expected, Map<Path,FileStamp> actual) {
        return expected != null && actual != null && expected.equals(actual);
    }

    private Index buildIndex() throws Exception {
        indexBuildCount++;
        long buildStarted = System.nanoTime();
        try { return buildIndexContents(); }
        finally { InspectionMetrics.JVM.record(INDEX_BUILD,System.nanoTime()-buildStarted); }
    }

    private Index buildExecutionIndex(Collection<ExecutionResourceRoot> roots) throws Exception {
        indexBuildCount++;
        long buildStarted = System.nanoTime();
        try { return buildIndexContents(roots); }
        finally { InspectionMetrics.JVM.record(INDEX_BUILD,System.nanoTime()-buildStarted); }
    }

    private Index buildIndexContents() throws Exception {
        return buildIndexContents(null);
    }

    private Index buildIndexContents(Collection<ExecutionResourceRoot> executionRoots) throws Exception {
        boolean executionScoped = executionRoots != null;
        Index index = new Index();
        FileStamp configStampBefore=validationConfigStamp();
        Path configFile = resolveConfigFile();
        long configBytes = Files.size(configFile);
        if (configBytes > MAX_CONFIG_BYTES) throw new ResourceLimitException("resourceInspector.maxConfigBytes", MAX_CONFIG_BYTES, configBytes);
        index.files.add(configFile);
        FrameworkConfig config = new FrameworkConfigLoader().loadDiscovery(configFile, runtimeConfigRoot, packageRoot, environment);
        // In-JVM resource libraries may read native getenv(), which cannot be
        // replaced by the one-shot framework environment overlay after READY.
        index.prewarmCompatible=config.helperDiscoveryFailures().isEmpty()
                &&config.dbHelpers().isEmpty()&&config.mqHelpers().isEmpty()
                &&config.sshHelpers().isEmpty()&&config.httpHelpers().isEmpty();
        Path templatesCandidate = config.templatesRoot().isAbsolute()
                ? config.templatesRoot() : packageRoot.resolve(config.templatesRoot());
        Path templatesRoot = optionalPackageDirectory(templatesCandidate, "resources.templatesRoot");
        if (executionScoped) {
            indexExecutionClosure(index, config, templatesRoot, executionRoots);
        } else {
            if (templatesRoot != null) indexTemplates(index, config, templatesRoot, null);
            indexFlows(index, config, null);
            indexTools(index, config, null);
            indexRuntimeConfigFiles(index);
            indexCases(index, config, null, null);
            indexDebugSidecars(index, config);
            indexQuickLoadPolicies(index);
        }
        resolveReferences(index, config);
        resolveReadiness(index, config);
        if (!executionScoped) {
            att.config.PackageConfig manifest=att.config.PackageConfig.load(packageRoot);
            index.packageManifestDigest=manifest.digest();
            Map<Path,FileStamp> sharedConfigStamps=sharedConfigFileStamps(index.sharedConfigFiles);
            Map<Path,FileStamp> sourceStampsBefore = cacheEnabled ? indexedFileStamps(index, manifest) : Collections.<Path,FileStamp>emptyMap();
            index.revisionDigest = digestFiles(index.files, index.debugSidecars, index.quickLoadPolicies,manifest);
            Map<Path,FileStamp> sourceStampsAfter = cacheEnabled ? indexedFileStamps(index, manifest) : Collections.<Path,FileStamp>emptyMap();
            boolean manifestStable = !cacheEnabled || manifest.digest().equals(att.config.PackageConfig.load(packageRoot).digest());
            index.cacheSnapshotSupported = !cacheEnabled || sourceStampsBefore != null && sourceStampsAfter != null;
            index.cacheSnapshotStable = !cacheEnabled || index.cacheSnapshotSupported && manifestStable
                    && sourceStampsBefore.equals(sourceStampsAfter);
            if (index.cacheSnapshotSupported) index.sourceFileStamps = sourceStampsAfter;
            index.sharedConfigStamps=sharedConfigStamps;
            index.sharedConfigStable=sharedConfigStamps!=null&&sameFileStamps(sharedConfigStamps);
        }
        FileStamp configStampAfter=validationConfigStamp();
        index.configStamp=configStampAfter;
        index.validationConfigStable=configStampBefore.equals(configStampAfter);
        if(cacheEnabled&&!index.validationConfigStable)index.cacheSnapshotStable=false;
        Collections.sort(index.ordered, new Comparator<Resource>() {
            @Override public int compare(Resource left, Resource right) {
                return left.resourceId.compareTo(right.resourceId);
            }
        });
        return index;
    }

    private Map<Path,FileStamp> indexedFileStamps(Index index, att.config.PackageConfig manifest) {
        try {
            Set<Path> files = new TreeSet<Path>(index.files);
            if (manifest.present())
                files.add(resources.resolvePackageRelative(att.config.PackageConfig.FILE_NAME, PackageResourceResolver.Kind.FILE).canonicalPath());
            if (files.size() > MAX_PACKAGE_SOURCE_FILES) return null;
            Map<Path,FileStamp> stamps = new LinkedHashMap<Path,FileStamp>();
            for (Path file : files) stamps.put(file, fileStamp(file));
            return Collections.unmodifiableMap(stamps);
        } catch (Exception unavailableOrChanged) { return null; }
    }

    private void indexExecutionClosure(Index index, FrameworkConfig config, Path templatesRoot,
                                       Collection<ExecutionResourceRoot> roots) throws Exception {
        Set<String> templates = new LinkedHashSet<String>();
        Set<String> flows = new LinkedHashSet<String>();
        Set<String> tools = new LinkedHashSet<String>();
        Map<Path, Set<String>> cases = new LinkedHashMap<Path, Set<String>>();
        for (ExecutionResourceRoot root : roots) {
            if (root == null) continue;
            if ("template".equals(root.type)) templates.add(root.logicalId);
            else if ("flow".equals(root.type)) flows.add(root.logicalId);
            else if ("tool".equals(root.type)) tools.add(root.logicalId);
            else if ("case".equals(root.type) && root.sourcePath != null) {
                Path workbook=resources.resolvePackageRelative(root.sourcePath,PackageResourceResolver.Kind.FILE).canonicalPath();
                cases.computeIfAbsent(workbook, ignored -> new LinkedHashSet<String>()).add(root.logicalId);
            }
        }
        int previousSize = -1;
        while (previousSize != index.ordered.size()) {
            previousSize = index.ordered.size();
            if (templatesRoot != null) indexTemplates(index, config, templatesRoot, templates);
            indexFlows(index, config, flows);
            indexTools(index, config, tools);
            for (Map.Entry<Path, Set<String>> selected : cases.entrySet())
                indexCases(index, config, Collections.singleton(selected.getKey()), selected.getValue());
            for (Resource resource : index.ordered) for (Relation relation : resource.relations) {
                if ("tool".equals(relation.type) && configuredHelperCall(relation.logicalId, config)) continue;
                if ("template".equals(relation.type)) templates.add(relation.logicalId);
                else if ("flow".equals(relation.type)) flows.add(relation.logicalId);
                else if ("tool".equals(relation.type)) tools.add(relation.logicalId);
            }
            if (index.ordered.size() > 1024)
                throw new UnresolvedExecutionDependencyException("execution", "selected-closure",
                        "Selected execution dependency closure exceeds its resource limit");
        }
    }

    /** Returns a safe, fixed-target Debug form projection and its private package revision. */
    public Map<String, Object> inspectDebugForm(String type, String resourceId, String expectedRevisionDigest) throws Exception {
        Index index = index();
        requireExpectedRevision(index, expectedRevisionDigest);
        Resource resource = index.byId.get(resourceId);
        if (resource == null || !debuggable(resource.type) || !resource.type.equals(type) || !"ready".equals(resource.state))
            throw new ResourceNotFoundException();
        DebugEngine engine = debugEngine(discoveryConfig());
        Map<String, Object> projection = engine.projectDiscoverableInput(resource.type, resource.logicalId);
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("resource", summary(resource, index));
        result.put("target", target(resource));
        result.put("input", projection.get("input"));
        result.put("redacted", projection.get("redacted"));
        result.put("revisionDigest", index.revisionDigest);
        result.put("redactionEnabled", Boolean.valueOf(redactionEnabled));
        return bounded(result);
    }

    /** Returns safe target identity and business defaults without validating Load policy or workload. */
    public Map<String, Object> inspectQuickLoadForm(String type, String resourceId, String model,
                                                    String expectedRevisionDigest) throws Exception {
        Index index = index();
        requireExpectedRevision(index, expectedRevisionDigest);
        Resource resource = index.byId.get(resourceId);
        if (resource == null || !debuggable(resource.type) || !resource.type.equals(type) || !"ready".equals(resource.state))
            throw new ResourceNotFoundException();
        if (!"virtualUsers".equals(model) && !"arrivalRate".equals(model))
            throw new IllegalArgumentException("Quick Load model is invalid");
        Map<String, Object> projectedInput = debugEngine(discoveryConfig())
                .projectLoadBusinessInput(resource.type, resource.logicalId, null);
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("resource", summary(resource, index));
        result.put("target", target(resource));
        result.put("model", model);
        result.put("input", projectedInput.get("input"));
        result.put("debugLocalTestdataOmitted", projectedInput.get("debugLocalTestdataOmitted"));
        result.put("redacted", projectedInput.get("redacted"));
        result.put("revisionDigest", index.revisionDigest);
        result.put("redactionEnabled", Boolean.valueOf(redactionEnabled));
        return bounded(result);
    }

    /** Validates business defaults and policy overrides, returning a private typed scenario for draft creation. */
    public Map<String, Object> validateQuickLoadInput(String type, String logicalId, String model,
                                                      Map<String, Object> businessInput,
                                                      Map<String, Object> loadOverrides,
                                                      Map<String, Object> workloadExecution) throws Exception {
        return validateQuickLoadInput(type, logicalId, model, businessInput, loadOverrides, workloadExecution,
                Collections.<String>emptyList());
    }

    /** Validates business inputs, pacing, and explicit Load-level Testdata descriptor paths. */
    public Map<String, Object> validateQuickLoadInput(String type, String logicalId, String model,
                                                      Map<String, Object> businessInput,
                                                      Map<String, Object> loadOverrides,
                                                      Map<String, Object> workloadExecution,
                                                      List<String> testdata) throws Exception {
        if (!debuggable(type) || logicalId == null || logicalId.trim().isEmpty() || logicalId.length() > 512)
            throw new ResourceNotFoundException();
        Index index = index();
        Resource resource = index.resolve(type, logicalId);
        if (resource == null || !"ready".equals(resource.state)) throw new ResourceNotFoundException();
        return quickLoadProjection(index, resource, model, businessInput, loadOverrides, workloadExecution, testdata);
    }

    private Map<String, Object> quickLoadProjection(Index index, Resource resource, String model,
                                                    Map<String, Object> businessInput,
                                                    Map<String, Object> loadOverrides,
                                                    Map<String, Object> workloadExecution) throws Exception {
        return quickLoadProjection(index, resource, model, businessInput, loadOverrides, workloadExecution,
                Collections.<String>emptyList());
    }

    private Map<String, Object> quickLoadProjection(Index index, Resource resource, String model,
                                                    Map<String, Object> businessInput,
                                                    Map<String, Object> loadOverrides,
                                                    Map<String, Object> workloadExecution,
                                                    List<String> testdata) throws Exception {
        FrameworkConfig config = executionSnapshotConfig();
        DebugEngine engine = debugEngine(config);
        Map<String, Object> projectedInput = engine.projectLoadBusinessInput(resource.type, resource.logicalId, businessInput);
        @SuppressWarnings("unchecked") Map<String, Object> normalizedInput =
                (Map<String, Object>) projectedInput.get("normalizedInput");
        att.load.LoadScenarioLoader loader = new att.load.LoadScenarioLoader(packageRoot);
        Map<String, Object> policy = loader.loadQuickLoadPolicy(model);
        att.load.LoadScenario scenario = new att.load.LoadScenarioBuilder(loader).buildQuickLoad(model,
                resource.type, resource.logicalId, normalizedInput, policy, loadOverrides, workloadExecution, testdata);
        att.load.LoadTarget target = new att.load.LoadTargetResolver(packageRoot, config).resolve(scenario);
        new att.load.LoadTargetValidator(packageRoot, config).validate(scenario, target);
        Map<String, Object> scenarioMap = scenario.toMap();
        Map<String, Object> normalizedScenario = new LinkedHashMap<String, Object>(scenarioMap);
        List<Object> scenarioTestdata = new ArrayList<Object>();
        Object policyTestdata = policy.get("testdata");
        if (policyTestdata instanceof List) scenarioTestdata.addAll((List<?>) policyTestdata);
        else if (policyTestdata != null) scenarioTestdata.add(policyTestdata);
        if (testdata != null) scenarioTestdata.addAll(testdata);
        if (!scenarioTestdata.isEmpty()) normalizedScenario.put("testdata", scenarioTestdata);
        Map<String, Object> safeScenarioProjection = projectSafeLoadScenario(scenarioMap, engine);
        @SuppressWarnings("unchecked") Map<String, Object> safeScenario =
                (Map<String, Object>) safeScenarioProjection.get("value");
        boolean redacted = Boolean.TRUE.equals(projectedInput.get("redacted"))
                || Boolean.TRUE.equals(safeScenarioProjection.get("redacted"));
        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        options.setPrettyFlow(true);
        options.setWidth(120);
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("resource", summary(resource, index));
        result.put("target", target(resource));
        result.put("model", model);
        result.put("input", projectedInput.get("input"));
        result.put("debugLocalTestdataOmitted", projectedInput.get("debugLocalTestdataOmitted"));
        result.put("loadTestdata", testdata == null ? Collections.emptyList() : new ArrayList<String>(testdata));
        result.put("redacted", Boolean.valueOf(redacted));
        result.put("preview", safeScenario);
        result.put("previewYaml", new Yaml(options).dump(safeScenario));
        result.put("normalizedScenario", normalizedScenario);
        result.put("containsSensitiveValues", Boolean.valueOf(engine.containsSensitiveValue(scenarioMap)));
        result.put("revisionDigest", index.revisionDigest);
        return bounded(result);
    }

    /** Returns the safe model-specific policy defaults used to initialize Advanced Load. */
    public Map<String, Object> inspectQuickLoadPolicy(String model) throws Exception {
        return inspectQuickLoadPolicy(model, null);
    }

    /** Returns one selected safe policy and the bounded compatible package/bundled template catalog. */
    public Map<String, Object> inspectQuickLoadPolicy(String model, String templateId) throws Exception {
        Index index = index();
        att.load.LoadScenarioLoader loader = new att.load.LoadScenarioLoader(packageRoot);
        if (templateId != null && templateId.length() > 1024) throw new IllegalArgumentException("Load template id is invalid");
        Map<String, Object> policy;
        if (templateId != null && templateId.startsWith("catalog:")) {
            Map<String,Object> definition = new att.load.LoadTemplateCatalog(packageRoot).load(templateId.substring(8));
            String mode = String.valueOf(definition.get("mode"));
            if (!("single-vu".equals(mode) || "single-tps".equals(mode))
                    || "single-tps".equals(mode) != "arrivalRate".equals(model))
                throw new IllegalArgumentException("The selected new-catalog template is incompatible with this Quick Load model");
            @SuppressWarnings("unchecked") Map<String,Object> defaults = (Map<String,Object>)definition.get("policy");
            policy = att.load.LoadIsolation.deepCopyMap(defaults);
            @SuppressWarnings("unchecked") Map<String,Object> workload = ((List<Map<String,Object>>)definition.get("workloads")).get(0);
            for (String key : java.util.Arrays.asList("load", "execution", "thresholds", "evidence")) {
                @SuppressWarnings("unchecked") Map<String,Object> rootValues = (Map<String,Object>)policy.get(key);
                @SuppressWarnings("unchecked") Map<String,Object> local = (Map<String,Object>)workload.get(key);
                Map<String,Object> merged = att.load.LoadIsolation.deepCopyMap(rootValues);
                if (local != null) merged.putAll(local);
                if (!merged.isEmpty()) policy.put(key, merged);
            }
            policy.put("schemaVersion", att.Version.LOAD_SCHEMA_CURRENT);
        } else policy = loader.loadQuickLoadPolicy(model, templateId);
        Map<String, Object> projection = debugEngine(discoveryConfig()).projectSafeValue(policy);
        @SuppressWarnings("unchecked") Map<String, Object> safePolicy = (Map<String, Object>) projection.get("value");
        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        options.setPrettyFlow(true);
        options.setWidth(120);
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("model", model);
        result.put("policy", safePolicy);
        result.put("previewYaml", new Yaml(options).dump(safePolicy));
        result.put("redacted", Boolean.valueOf(Boolean.TRUE.equals(projection.get("redacted"))));
        att.load.LoadScenarioLoader.QuickLoadTemplateCatalog catalog = loader.quickLoadTemplates();
        result.put("templates", catalog.toMaps());
        result.put("templateCatalogTruncated", Boolean.valueOf(catalog.truncated));
        result.put("revisionDigest", index.revisionDigest);
        return bounded(result);
    }

    /** New templates are read without an Environment or a target and never start execution. */
    public Map<String,Object> inspectLoadTemplates(String query, int offset, int limit) throws Exception {
        Map<String,Object> result = new att.load.LoadTemplateCatalog(packageRoot).list(query, offset, limit, maxResponseBytes - 1024);
        result.put("revisionDigest", new att.load.LoadTemplateCatalog(packageRoot).sourceRevision());
        return bounded(result);
    }

    public Map<String,Object> composeLoadTemplate(Map<String,Object> input) throws Exception {
        if (!new att.load.LoadTemplateCatalog(packageRoot).sourceRevision().equals(input.get("revision"))) throw new StaleResourceCursorException();
        for (String field : input.keySet())
            if (!java.util.Arrays.asList("templateId", "revision", "definition", "bindings").contains(field))
                throw new IllegalArgumentException("Unknown Load Template composition field: " + field);
        att.load.LoadTemplateCatalog catalog = new att.load.LoadTemplateCatalog(packageRoot);
        Map<String,Object> original = catalog.load(String.valueOf(input.get("templateId")));
        @SuppressWarnings("unchecked") Map<String,Object> definition = input.containsKey("definition")
                ? (Map<String,Object>)input.get("definition") : original;
        if (!original.get("mode").equals(definition.get("mode"))) throw new IllegalArgumentException("Template mode changed; reselect the template");
        @SuppressWarnings("unchecked") Map<String,Object> bindings = (Map<String,Object>)input.get("bindings");
        DebugEngine engine = debugEngine(executionSnapshotConfig());
        att.load.LoadScenario scenario = catalog.compose(definition, bindings,
                (type,id) -> engine.loadBootstrapInputForLoad(type,id));
        Map<String,Object> result = validateLoadScenario(scenario.toMap());
        result.put("containsSensitiveAuthoredValues", Boolean.valueOf(engine.containsSensitiveValue(input)));
        return result;
    }

    /** Validates a full inline Load scenario and every target closure without scheduling traffic. */
    public Map<String, Object> validateLoadScenario(Map<String, Object> requested) throws Exception {
        if (requested == null) throw new IllegalArgumentException("Load scenario is required");
        Index index = index();
        Map<String, Object> normalizedRequest = att.load.LoadIsolation.deepCopyMap(requested);
        FrameworkConfig config = executionSnapshotConfig();
        DebugEngine engine = debugEngine(config);
        restoreAdvancedBusinessDefaults(normalizedRequest, engine);
        Map<String, Object> policy = new LinkedHashMap<String, Object>(normalizedRequest);
        Object rawWorkloads = policy.remove("workloads");
        if (!(rawWorkloads instanceof List)) throw new IllegalArgumentException("workloads must be an array");
        List<Map<String, Object>> workloads = new ArrayList<Map<String, Object>>();
        for (Object raw : (List<?>) rawWorkloads) {
            if (!(raw instanceof Map)) throw new IllegalArgumentException("Every workload must be an object");
            @SuppressWarnings("unchecked") Map<String, Object> workload = (Map<String, Object>) raw;
            workloads.add(workload);
        }
        Map<String, Object> composed = new att.load.LoadScenarioBuilder(new att.load.LoadScenarioLoader(packageRoot))
                .composeScenario(policy, workloads);
        att.load.LoadScenario scenario = new att.load.LoadScenarioLoader(packageRoot).loadInline(composed);
        Map<String,Object> result = validatedLoadScenario(index, config, engine, scenario);
        result.put("containsSensitiveAuthoredValues", Boolean.valueOf(engine.containsSensitiveValue(requested)));
        return result;
    }

    /** Validates a package-backed Load scenario while retaining source locations from its YAML file. */
    public Map<String, Object> validateLoadScenarioFile(String relativePath) throws Exception {
        if (relativePath == null || relativePath.trim().isEmpty()) throw new IllegalArgumentException("Load scenario path is required");
        Index index = index();
        FrameworkConfig config = executionSnapshotConfig();
        DebugEngine engine = debugEngine(config);
        PackageResourceResolver.PackageResource source = resources.resolvePackageRelative(relativePath, PackageResourceResolver.Kind.FILE);
        att.load.LoadScenario scenario = new att.load.LoadScenarioLoader(packageRoot).load(source.canonicalPath());
        return validatedLoadScenario(index, config, engine, scenario);
    }

    /** Lists bounded, validated YAML descriptors under load/ without exposing their authored contents. */
    public Map<String, Object> inspectLoadCatalog(String query, int offset, int limit,
                                                   String expectedRevisionDigest) throws Exception {
        if (offset < 0 || limit < 1 || limit > MAX_PAGE_SIZE)
            throw new IllegalArgumentException("Load catalog pagination is invalid");
        String needle = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (needle.length() > 200) throw new IllegalArgumentException("Load catalog query is too long");
        Index index = index();
        if (expectedRevisionDigest != null && !expectedRevisionDigest.equals(index.revisionDigest))
            throw new StaleResourceCursorException();
        Path loadRoot = optionalPackageDirectory(packageRoot.resolve("load").normalize(), "load");
        List<Path> candidates = new ArrayList<Path>();
        if (loadRoot != null) {
            try (Stream<Path> paths = Files.walk(loadRoot, 32)) {
                paths.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(path))
                        .filter(path -> {
                            String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
                            return name.endsWith(".yaml") || name.endsWith(".yml");
                        }).limit(MAX_YAML_CANDIDATES + 1L).forEach(candidates::add);
            } catch (Exception unreadable) {
                throw invalidResourceRoot("load");
            }
        }
        candidates.sort(Comparator.comparing(path -> path.toString().toLowerCase(Locale.ROOT)));
        if (candidates.size() > MAX_YAML_CANDIDATES)
            throw new ResourceLimitException("resourceInspector.maxYamlCandidates", MAX_YAML_CANDIDATES, candidates.size());
        List<Path> matches = new ArrayList<Path>();
        for (Path candidate : candidates) {
            String logical = packageRoot.relativize(candidate).toString().replace('\\', '/');
            if (logical.startsWith("load/templates/") || logical.startsWith("load/bindings/")) continue;
            if (needle.isEmpty() || logical.toLowerCase(Locale.ROOT).contains(needle)) matches.add(candidate);
        }
        if (offset > matches.size()) throw new IllegalArgumentException("Load catalog cursor is stale");
        int end = Math.min(matches.size(), offset + limit);
        List<Map<String,Object>> pageItems = new ArrayList<Map<String,Object>>();
        LoadScenarioLoader loader = new LoadScenarioLoader(packageRoot);
        for (Path candidate : matches.subList(offset, end)) {
            PackageResourceResolver.PackageResource source;
            try { source = resources.fromInternalPath(candidate, PackageResourceResolver.Kind.FILE); }
            catch (Exception unsafe) { continue; }
            String relative = source.logicalName();
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("resourceId", relative);
            item.put("path", relative);
            item.put("workloadCount", 0);
            item.put("sourceAvailable", loadSourceAllowed(source.canonicalPath(), relative));
            try {
                if (Files.size(source.canonicalPath()) > maxSourceBytes) throw new IllegalArgumentException("size-limit");
                LoadScenario scenario = loader.load(source.canonicalPath());
                boolean template = scenario.policyOnly() || !scenario.hasWorkloads();
                String model = scenario.hasWorkloads()
                        ? (scenario.model() == att.load.LoadScenario.Model.CLOSED ? "virtualUsers" : "arrivalRate")
                        : policyModel(scenario.toMap());
                item.put("kind", template ? "template" : "scenario");
                // Target resolution depends on the selected environment and is performed by Validate/Run/Schedule.
                item.put("validation", template ? "valid" : "unverified");
                item.put("model", model);
                item.put("workloadCount", scenario.workloads().size());
                item.put("runNow", !template);
                item.put("schedule", !template);
                item.put("createQuickLoad", template && model != null);
            } catch (Exception invalid) {
                item.put("kind", "invalid");
                item.put("validation", "invalid");
                item.put("runNow", false); item.put("schedule", false); item.put("createQuickLoad", false);
                item.put("diagnostic", safeLoadCatalogDiagnostic(invalid));
            }
            pageItems.add(item);
        }
        Map<String, Object> response = new LinkedHashMap<String, Object>();
        response.put("items", pageItems);
        response.put("total", matches.size());
        response.put("nextOffset", end < matches.size() ? end : null);
        response.put("revisionDigest", index.revisionDigest);
        return bounded(response);
    }

    /** Returns bounded structured Load metadata with business values projected through the active redaction policy. */
    public Map<String, Object> inspectLoadCatalogDetail(String relativePath, String expectedRevisionDigest) throws Exception {
        if (relativePath == null || relativePath.trim().isEmpty() || relativePath.length() > 1024)
            throw new IllegalArgumentException("Load resource ID is invalid");
        Index index = index();
        if (expectedRevisionDigest != null && !expectedRevisionDigest.equals(index.revisionDigest))
            throw new StaleResourceCursorException();
        PackageResourceResolver.PackageResource source = resources.resolvePackageRelative(relativePath, PackageResourceResolver.Kind.FILE);
        if (!source.logicalName().startsWith("load/")) throw new ResourceNotFoundException();
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("resourceId", source.logicalName());
        result.put("path", source.logicalName());
        result.put("sourceAvailable", Boolean.valueOf(loadSourceAllowed(source.canonicalPath(), source.logicalName())));
        result.put("revisionDigest", index.revisionDigest);
        try {
            if (Files.size(source.canonicalPath()) > maxSourceBytes) throw new IllegalArgumentException("Load YAML exceeds the configured size limit");
            LoadScenario scenario = new LoadScenarioLoader(packageRoot).load(source.canonicalPath());
            Map<String, Object> definition = scenario.toMap();
            Map<String, Object> projected = projectSafeLoadScenario(definition, debugEngine(discoveryConfig()));
            @SuppressWarnings("unchecked") Map<String, Object> safeDefinition = (Map<String, Object>) projected.get("value");
            boolean template = scenario.policyOnly() || !scenario.hasWorkloads();
            result.put("kind", template ? "template" : "scenario");
            result.put("validation", template ? "valid" : "unverified");
            result.put("model", scenario.hasWorkloads()
                    ? (scenario.model() == att.load.LoadScenario.Model.CLOSED ? "virtualUsers" : "arrivalRate")
                    : policyModel(safeDefinition));
            result.put("schemaVersion", scenario.schemaVersion());
            result.put("workloadCount", Integer.valueOf(scenario.workloads().size()));
            result.put("definition", safeDefinition);
            result.put("redacted", projected.get("redacted"));
        } catch (Exception invalid) {
            Map<String, Object> diagnostic = safeLoadCatalogDiagnosticProjection(invalid);
            result.put("kind", "invalid");
            result.put("validation", "invalid");
            result.put("workloadCount", Integer.valueOf(0));
            result.put("diagnostic", diagnostic.get("summary"));
            result.put("diagnostics", Collections.singletonList(diagnostic));
        }
        return bounded(result);
    }

    /** Returns a policy-redacted read-only YAML projection for an authorized catalog entry. */
    public Map<String, Object> inspectLoadSource(String relativePath) throws Exception {
        PackageResourceResolver.PackageResource source = resources.resolvePackageRelative(relativePath, PackageResourceResolver.Kind.FILE);
        if (!source.logicalName().startsWith("load/")) throw new ResourceNotFoundException();
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("logicalPath", source.logicalName());
        if (!loadSourceAllowed(source.canonicalPath(), source.logicalName())) {
            result.put("available", Boolean.FALSE); result.put("reason", sourceBrowsingEnabled ? "visibility-policy" : "source-disabled");
            return bounded(result);
        }
        try {
            Object authored = loadYaml(source.canonicalPath(), maxSourceBytes);
            Object safe = sourceYamlProjection(authored, "", source.logicalName());
            result.put("available", Boolean.TRUE); result.put("format", "yaml");
            result.put("text", dumpYaml(safe)); result.put("redacted", Boolean.valueOf(!deepEquals(authored, safe)));
        } catch (Exception unavailable) {
            result.put("available", Boolean.FALSE); result.put("reason", "unavailable");
        }
        return bounded(result);
    }

    private boolean loadSourceAllowed(Path path, String logicalPath) {
        try { return sourceBrowsingEnabled && packageSourceAllowed(logicalPath, path) && !deniedSourcePath(logicalPath)
                    && Files.size(path) <= maxSourceBytes && isUtf8Text(path); }
        catch (Exception unavailable) { return false; }
    }

    private String safeLoadCatalogDiagnostic(Exception failure) {
        String message = failure.getMessage();
        if (message == null || message.trim().isEmpty()) return "Load YAML is invalid or unavailable.";
        return scrubSensitiveValues(message).replaceAll("(?i)(password|token|secret|credential)(\\s*[:=]\\s*)[^\\s,}]+", "$1$2[REDACTED]")
                .replaceAll("(?:[A-Za-z]:)?[/\\\\][^\\s:]+", "[package path]");
    }

    private Map<String, Object> safeLoadCatalogDiagnosticProjection(Exception failure) {
        Map<String, Object> diagnostic = new LinkedHashMap<String, Object>();
        if (failure instanceof att.validation.DiagnosticException) {
            att.validation.DiagnosticException typed = (att.validation.DiagnosticException) failure;
            diagnostic.put("code", typed.code());
            diagnostic.put("summary", safeLoadCatalogDiagnostic(new IllegalArgumentException(typed.summary())));
            if (typed.field() != null) diagnostic.put("field", safeLoadCatalogDiagnostic(new IllegalArgumentException(typed.field())));
            if (typed.suggestion() != null) diagnostic.put("suggestion", safeLoadCatalogDiagnostic(new IllegalArgumentException(typed.suggestion())));
            if (typed.source() != null) {
                diagnostic.put("line", typed.source().line());
                diagnostic.put("column", typed.source().column());
            }
        }
        if (!diagnostic.containsKey("summary")) {
            diagnostic.put("code", "LOAD_CATALOG_INVALID");
            diagnostic.put("summary", safeLoadCatalogDiagnostic(failure));
        }
        return diagnostic;
    }

    private String policyModel(Map<String, Object> scenario) {
        Object raw = scenario.get("load");
        if (!(raw instanceof Map)) return null;
        Map<?, ?> load = (Map<?, ?>) raw;
        boolean users = load.containsKey("users"), arrival = load.containsKey("arrivalRate");
        return users == arrival ? null : users ? "virtualUsers" : "arrivalRate";
    }

    private Map<String, Object> validatedLoadScenario(Index index, FrameworkConfig config, DebugEngine engine,
                                                       att.load.LoadScenario scenario) throws Exception {
        att.load.LoadRunCoordinator.resolveAndValidateTargets(packageRoot, config, scenario);
        Map<String, Object> scenarioMap = scenario.toMap();
        if(!scenario.testdataDescriptors().isEmpty()) {
            List<String> selectedOverlays=new ArrayList<String>();
            for(Path overlay:scenario.testdataDescriptors())
                selectedOverlays.add(resources.fromInternalPath(overlay,PackageResourceResolver.Kind.FILE).logicalName());
            scenarioMap.put("testdata",selectedOverlays);
        }
        Map<String, Object> projection = projectSafeLoadScenario(scenarioMap, engine);
        @SuppressWarnings("unchecked") Map<String, Object> safeScenario = (Map<String, Object>) projection.get("value");
        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        options.setPrettyFlow(true);
        options.setWidth(120);
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("model", scenario.model() == att.load.LoadScenario.Model.CLOSED ? "virtualUsers" : "arrivalRate");
        result.put("preview", safeScenario);
        result.put("previewYaml", new Yaml(options).dump(safeScenario));
        result.put("redacted", Boolean.valueOf(Boolean.TRUE.equals(projection.get("redacted"))));
        result.put("containsSensitiveValues", Boolean.valueOf(engine.containsSensitiveValue(scenarioMap)));
        result.put("normalizedScenario", scenarioMap);
        result.put("revisionDigest", index.revisionDigest);
        return bounded(result);
    }

    /** Restores only redacted sidecar defaults while keeping user-entered Load values intact. */
    private void restoreAdvancedBusinessDefaults(Map<String, Object> scenario, DebugEngine engine) throws Exception {
        Object rawWorkloads = scenario.get("workloads");
        if (!(rawWorkloads instanceof List)) return;
        for (Object rawWorkload : (List<?>) rawWorkloads) {
            if (!(rawWorkload instanceof Map)) continue;
            @SuppressWarnings("unchecked") Map<String, Object> workload = (Map<String, Object>) rawWorkload;
            Object rawMix = workload.get("mix");
            if (rawMix instanceof List) {
                for (Object rawEntry : (List<?>) rawMix) {
                    if (!(rawEntry instanceof Map)) continue;
                    @SuppressWarnings("unchecked") Map<String, Object> entry = (Map<String, Object>) rawEntry;
                    if (entry.get("target") instanceof Map) {
                        @SuppressWarnings("unchecked") Map<String, Object> target = (Map<String, Object>) entry.get("target");
                        restoreTargetBusinessDefaults(engine, target, entry);
                    }
                }
            } else if (workload.get("target") instanceof Map) {
                @SuppressWarnings("unchecked") Map<String, Object> target = (Map<String, Object>) workload.get("target");
                restoreTargetBusinessDefaults(engine, target, workload);
            }
        }
    }

    private void restoreTargetBusinessDefaults(DebugEngine engine, Map<String, Object> target,
                                               Map<String, Object> businessOwner) throws Exception {
        Object rawType = target.get("type"), rawId = target.get("id");
        if (!(rawType instanceof String) || !(rawId instanceof String)) return;
        String type = (String) rawType, id = (String) rawId;
        Map<String, Object> submitted = new LinkedHashMap<String, Object>();
        submitted.put("schemaVersion", att.Version.DEBUG_SCHEMA);
        submitted.put("inputs", mapValue(businessOwner.get("inputs")));
        if ("tool".equals(type)) submitted.put("arguments", mapValue(target.get("arguments")));
        else submitted.put("vars", mapValue(businessOwner.get("vars")));
        Map<String, Object> projection = engine.projectLoadBusinessInput(type, id, submitted);
        Object rawNormalized = projection.get("normalizedInput");
        if (!(rawNormalized instanceof Map)) throw new IllegalStateException("Load sidecar projection returned invalid business values");
        @SuppressWarnings("unchecked") Map<String, Object> normalized = (Map<String, Object>) rawNormalized;
        Object inputs = normalized.get("inputs");
        if (inputs instanceof Map && (!((Map<?, ?>) inputs).isEmpty() || businessOwner.containsKey("inputs")))
            businessOwner.put("inputs", inputs);
        if ("tool".equals(type)) {
            Object arguments = normalized.get("arguments");
            if (arguments instanceof Map && (!((Map<?, ?>) arguments).isEmpty() || target.containsKey("arguments")))
                target.put("arguments", arguments);
        } else {
            Object vars = normalized.get("vars");
            if (vars instanceof Map && (!((Map<?, ?>) vars).isEmpty() || businessOwner.containsKey("vars")))
                businessOwner.put("vars", vars);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapValue(Object value) {
        return value instanceof Map ? new LinkedHashMap<String, Object>((Map<String, Object>) value)
                : new LinkedHashMap<String, Object>();
    }

    private Map<String, Object> projectSafeLoadScenario(Map<String, Object> scenario, DebugEngine engine) {
        Map<String, Object> safe = new LinkedHashMap<String, Object>(scenario);
        // Testdata can contain package-local filenames and generated data descriptors. Keep it out of
        // the descriptive projection; resource details show workload configuration without paths.
        safe.remove("testdata");
        List<Object> workloads = new ArrayList<Object>();
        boolean[] redacted = new boolean[] { false };
        // Legacy single-workload documents store business values at the root.
        Object rawLegacyTarget = safe.get("target");
        if (safe.containsKey("inputs") || rawLegacyTarget instanceof Map) {
            Map<String, Object> legacyBusiness = new LinkedHashMap<String, Object>();
            if (safe.containsKey("inputs")) legacyBusiness.put("inputs", safe.get("inputs"));
            Map<String, Object> legacyTarget = null;
            if (rawLegacyTarget instanceof Map) {
                @SuppressWarnings("unchecked") Map<String, Object> target = new LinkedHashMap<String, Object>((Map<String, Object>) rawLegacyTarget);
                legacyTarget = target;
                if (target.containsKey("arguments")) legacyBusiness.put("arguments", target.get("arguments"));
            }
            Map<String, Object> legacyProjection = engine.projectSafeValue(legacyBusiness);
            @SuppressWarnings("unchecked") Map<String, Object> safeLegacyBusiness = (Map<String, Object>) legacyProjection.get("value");
            redacted[0] |= Boolean.TRUE.equals(legacyProjection.get("redacted"));
            if (safeLegacyBusiness.containsKey("inputs")) safe.put("inputs", safeLegacyBusiness.get("inputs"));
            if (legacyTarget != null) {
                if (safeLegacyBusiness.containsKey("arguments")) legacyTarget.put("arguments", safeLegacyBusiness.get("arguments"));
                safe.put("target", legacyTarget);
            }
        }
        Object rawWorkloads = scenario.get("workloads");
        if (rawWorkloads instanceof List) for (Object rawWorkload : (List<?>) rawWorkloads) {
            if (!(rawWorkload instanceof Map)) { workloads.add(rawWorkload); continue; }
            @SuppressWarnings("unchecked") Map<String, Object> workload = new LinkedHashMap<String, Object>((Map<String, Object>) rawWorkload);
            workload.remove("testdata");
            Map<String, Object> business = new LinkedHashMap<String, Object>();
            if (workload.containsKey("inputs")) business.put("inputs", workload.get("inputs"));
            if (workload.containsKey("vars")) business.put("vars", workload.get("vars"));
            Object rawTarget = workload.get("target");
            Map<String, Object> target = null;
            if (rawTarget instanceof Map) {
                @SuppressWarnings("unchecked") Map<String, Object> copiedTarget = new LinkedHashMap<String, Object>((Map<String, Object>) rawTarget);
                target = copiedTarget;
                if (target.containsKey("arguments")) business.put("arguments", target.get("arguments"));
            }
            Map<String, Object> projected = engine.projectSafeValue(business);
            @SuppressWarnings("unchecked") Map<String, Object> safeBusiness = (Map<String, Object>) projected.get("value");
            redacted[0] |= Boolean.TRUE.equals(projected.get("redacted"));
            if (safeBusiness.containsKey("inputs")) workload.put("inputs", safeBusiness.get("inputs"));
            if (safeBusiness.containsKey("vars")) workload.put("vars", safeBusiness.get("vars"));
            if (target != null) {
                if (safeBusiness.containsKey("arguments")) target.put("arguments", safeBusiness.get("arguments"));
                workload.put("target", target);
            }
            Object rawMix = workload.get("mix");
            if (rawMix instanceof List) {
                List<Object> mix = new ArrayList<Object>();
                for (Object rawEntry : (List<?>) rawMix) {
                    if (!(rawEntry instanceof Map)) { mix.add(rawEntry); continue; }
                    @SuppressWarnings("unchecked") Map<String, Object> entry = new LinkedHashMap<String, Object>((Map<String, Object>) rawEntry);
                    Map<String, Object> entryBusiness = new LinkedHashMap<String, Object>();
                    if (entry.containsKey("inputs")) entryBusiness.put("inputs", entry.get("inputs"));
                    if (entry.containsKey("vars")) entryBusiness.put("vars", entry.get("vars"));
                    Object entryTarget = entry.get("target");
                    Map<String, Object> copiedEntryTarget = null;
                    if (entryTarget instanceof Map) {
                        @SuppressWarnings("unchecked") Map<String, Object> copied = new LinkedHashMap<String, Object>((Map<String, Object>) entryTarget);
                        copiedEntryTarget = copied;
                        if (copied.containsKey("arguments")) entryBusiness.put("arguments", copied.get("arguments"));
                    }
                    Map<String, Object> entryProjection = engine.projectSafeValue(entryBusiness);
                    @SuppressWarnings("unchecked") Map<String, Object> safeEntryBusiness = (Map<String, Object>) entryProjection.get("value");
                    redacted[0] |= Boolean.TRUE.equals(entryProjection.get("redacted"));
                    if (safeEntryBusiness.containsKey("inputs")) entry.put("inputs", safeEntryBusiness.get("inputs"));
                    if (safeEntryBusiness.containsKey("vars")) entry.put("vars", safeEntryBusiness.get("vars"));
                    if (copiedEntryTarget != null) {
                        if (safeEntryBusiness.containsKey("arguments")) copiedEntryTarget.put("arguments", safeEntryBusiness.get("arguments"));
                        entry.put("target", copiedEntryTarget);
                    }
                    mix.add(entry);
                }
                workload.put("mix", mix);
            }
            workloads.add(workload);
        }
        if (rawWorkloads instanceof List) safe.put("workloads", workloads);
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("value", safe); result.put("redacted", Boolean.valueOf(redacted[0]));
        return result;
    }

    /** Validates typed inline Debug values against a resolvable logical target. */
    public Map<String, Object> validateDebugInput(String type, String logicalId,
                                                  Map<String, Object> input) throws Exception {
        if (!debuggable(type) || logicalId == null || logicalId.trim().isEmpty() || logicalId.length() > 512)
            throw new ResourceNotFoundException();
        Index index = refreshedIndexForVerification();
        Resource resource = index.resolve(type, logicalId);
        if (resource == null || !"ready".equals(resource.state)) throw new ResourceNotFoundException();
        DebugEngine engine = debugEngine(executionSnapshotConfig());
        Map<String, Object> projection = engine.validateInlineInput(type, resource.logicalId, input);
        verifyRevision(index.revisionDigest);
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("resource", summary(resource, index));
        result.put("target", target(resource));
        result.put("input", projection.get("input"));
        result.put("redacted", projection.get("redacted"));
        result.put("normalizedInput", projection.get("normalizedInput"));
        result.put("containsSensitiveValues", Boolean.valueOf(engine.containsSensitiveValue(input)));
        result.put("revisionDigest", index.revisionDigest);
        return bounded(result);
    }

    /** Revision used to bind a validated functional selection to package content. */
    public String executionRevisionDigest() throws Exception { return refreshedIndexForVerification().revisionDigest; }

    /** Reuses the bounded, watched inventory for read-only validation source applicability. */
    public String validationSourceRevisionDigest(boolean packageValidation) throws Exception {
        Index index=index();
        FileStamp currentConfigStamp;
        try { currentConfigStamp=validationConfigStamp(); }
        catch(Exception unavailable) { return null; }
        if(!index.validationConfigStable||!index.sharedConfigStable
                ||!index.configStamp.equals(currentConfigStamp)||!sharedConfigSourcesUnchanged(index)) {
            cachedIndex=null;cachedIndexVersion=Long.MIN_VALUE;
            index=index();
            try {
                if(!index.validationConfigStable||!index.sharedConfigStable
                        ||!index.configStamp.equals(validationConfigStamp())||!sharedConfigSourcesUnchanged(index))return null;
            } catch(Exception unavailable) { return null; }
        }
        if(!packageValidation)return index.revisionDigest;
        try {
            att.config.PackageConfig current=att.config.PackageConfig.load(packageRoot);
            if(!index.packageManifestDigest.equals(current.digest())||!validationSourceFilesUnchanged(index)) {
                cachedIndex=null;cachedIndexVersion=Long.MIN_VALUE;
                index=index();
                if(!index.validationConfigStable||!index.sharedConfigStable
                        ||!sharedConfigSourcesUnchanged(index)
                        ||!index.packageManifestDigest.equals(att.config.PackageConfig.load(packageRoot).digest()))return null;
                current=att.config.PackageConfig.load(packageRoot);
            }
            synchronized(index) {
                if(!index.validationSourceRevisionComputed) {
                    index.validationSourceRevisionComputed=true;
                    validationSourceRevisionBuildCount++;
                    index.validationSourceRevisionDigest=validationSourceRevision(index,current);
                    try { registerValidationSourceDirectories(index); }
                    catch(Exception unavailable) { /* bounded file stamps still guard these descriptors */ }
                }
                if(index.validationSourceRevisionDigest==null
                        ||!index.packageManifestDigest.equals(att.config.PackageConfig.load(packageRoot).digest())
                        ||!sharedConfigSourcesUnchanged(index)||!validationSourceFilesUnchanged(index))return null;
                return index.validationSourceRevisionDigest;
            }
        } catch(Exception changedOrUnavailable) { return null; }
    }

    private void registerValidationSourceDirectories(Index index) throws Exception {
        PackageWatch watch=packageWatch();
        Map<Path,FileStamp> previous=index.watchedDirectoryStamps;
        watch.registerFileParents(index.validationSourceFiles);
        Map<Path,FileStamp> current=watch.directoryStamps();
        boolean previousDirectoriesUnchanged=previous!=null&&current!=null;
        if(previousDirectoriesUnchanged)for(Map.Entry<Path,FileStamp> directory:previous.entrySet())
            if(!directory.getValue().equals(current.get(directory.getKey()))) {previousDirectoriesUnchanged=false;break;}
        if(previousDirectoriesUnchanged&&sameFileStamps(index.sourceFileStamps)
                &&validationSourceFilesUnchanged(index)) {
            index.watchedDirectoryStamps=current;
        } else {
            cachedIndex=null;
            cachedIndexVersion=Long.MIN_VALUE;
        }
    }

    private boolean sharedConfigSourcesUnchanged(Index index) {
        return index.sharedConfigStable&&sameFileStamps(index.sharedConfigStamps);
    }

    private boolean validationSourceFilesUnchanged(Index index) {
        return sameFileStamps(index.validationSourceStamps);
    }

    private Map<Path,FileStamp> sharedConfigFileStamps(Set<Path> files) {
        try {
            Map<Path,FileStamp> stamps=new LinkedHashMap<Path,FileStamp>();
            for(Path file:files)stamps.put(file,fileStamp(file));
            return Collections.unmodifiableMap(stamps);
        } catch(Exception unavailable) { return null; }
    }

    private boolean sameFileStamps(Map<Path,FileStamp> expected) {
        if(expected==null)return false;
        try {
            for(Map.Entry<Path,FileStamp> source:expected.entrySet())
                if(!source.getValue().equals(fileStamp(source.getKey())))return false;
            return true;
        } catch(Exception changedOrUnavailable) { return false; }
    }

    private static Map<Path,FileStamp> directoryStamps(Collection<Path> directories) {
        if (directories == null || directories.size() > PackageWatch.MAX_WATCHED_DIRECTORIES + 1) return null;
        try {
            Map<Path,FileStamp> stamps = new LinkedHashMap<Path,FileStamp>();
            for (Path directory : directories) stamps.put(directory, directoryStamp(directory));
            return Collections.unmodifiableMap(stamps);
        } catch (Exception changedOrUnavailable) { return null; }
    }

    private static FileStamp directoryStamp(Path directory) throws Exception {
        if (Files.isSymbolicLink(directory)) throw new IllegalArgumentException("Watched directory is a symbolic link");
        BasicFileAttributes attributes = Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory()) throw new IllegalArgumentException("Watched path is not a directory");
        return new FileStamp(attributes.size(), attributes.lastModifiedTime(), attributes.fileKey());
    }

    private FileStamp validationConfigStamp() throws Exception {
        Path authored=RuntimeConfigPath.resolve(configPath,packageRoot).toAbsolutePath().normalize();
        return fileStamp(authored);
    }

    private static FileStamp fileStamp(Path file) throws Exception {
        if(Files.isSymbolicLink(file))throw new IllegalArgumentException("Validation source is a symbolic link");
        BasicFileAttributes attributes=Files.readAttributes(file,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
        if(!attributes.isRegularFile())throw new IllegalArgumentException("Validation source is not a regular file");
        return new FileStamp(attributes.size(),attributes.lastModifiedTime(),attributes.fileKey());
    }

    /** Revision of the indexed content rooted in this Package, without Engine or shared configuration identity. */
    public String packageSourceRevisionDigest() throws Exception {
        Index index = refreshedIndexForVerification();
        return digestPackageFiles(index);
    }

    /** Returns both authoring and execution revisions from one fresh inspection snapshot. */
    public Map<String, String> sourceRevisionDigests(String expectedExecutionRevisionDigest) throws Exception {
        Index index = refreshedIndexForVerification();
        requireExpectedRevision(index, expectedExecutionRevisionDigest);
        Map<String, String> result = new LinkedHashMap<String, String>();
        result.put("executionRevisionDigest", index.revisionDigest);
        result.put("packageSourceRevision", digestPackageFiles(index));
        return result;
    }

    /** Internal capability uses the same fresh revision boundary as draft admission. */
    public Map<String,Object> prewarmEligibility() throws Exception {
        Index index=refreshedIndexForVerification();
        Map<String,Object> result=new LinkedHashMap<String,Object>();
        result.put("eligible",Boolean.valueOf(index.prewarmCompatible));
        result.put("revisionDigest",index.revisionDigest);
        return result;
    }

    /** Rebuilds from source at the execution boundary, never trusts cached eligibility. */
    public void verifyPrewarmRevision(String expectedRevisionDigest) throws Exception {
        Index index=refreshedIndexForVerification();
        if(expectedRevisionDigest==null)throw new IllegalArgumentException("Prewarmed execution requires an immutable package revision");
        requireExpectedRevision(index,expectedRevisionDigest);
        if(!index.prewarmCompatible)throw new IllegalArgumentException("Package requires a cold Worker environment");
    }

    /** Checks a Server-issued draft revision without returning the digest to the caller. */
    public void verifyRevision(String expectedRevisionDigest) throws Exception {
        requireExpectedRevision(refreshedIndexForVerification(), expectedRevisionDigest);
    }

    private Index refreshedIndexForVerification() throws Exception {
        if (!cacheEnabled || cacheUnavailable) return buildIndex();
        PackageWatch watch;
        try { watch = packageWatch(); }
        catch (Exception unavailable) { cacheUnavailable = true; return buildIndex(); }
        for (int attempt = 0; attempt < 3; attempt++) {
            long version = watch.version();
            Index fresh = buildIndex();
            try { watch.registerFileParents(fresh.files); }
            catch (Exception unavailable) {
                cacheUnavailable = true;
                close();
                return fresh;
            }
            long after = watch.version();
            if (after == version) {
                cachedIndex = fresh;
                cachedIndexVersion = after;
                return fresh;
            }
        }
        throw new ResourceLimitException();
    }

    private void requireExpectedRevision(Index index, String expectedRevisionDigest) {
        if (expectedRevisionDigest != null && !expectedRevisionDigest.equals(index.revisionDigest))
            throw new StaleResourceCursorException();
    }

    private FrameworkConfig discoveryConfig() throws Exception {
        return new FrameworkConfigLoader().loadDiscovery(resolveConfigFile(), runtimeConfigRoot, packageRoot, environment);
    }

    /** Runtime config for one selected dependency closure; unrelated descriptors stay optional. */
    private FrameworkConfig executionSnapshotConfig() throws Exception {
        return new FrameworkConfigLoader().loadExecutionSnapshot(resolveConfigFile(), runtimeConfigRoot, packageRoot, environment);
    }

    private FrameworkConfig frameworkConfig() throws Exception {
        Path file = resolveConfigFile();
        return new FrameworkConfigLoader().load(file, runtimeConfigRoot, packageRoot, environment);
    }

    private DebugEngine debugEngine(FrameworkConfig config) {
        return new DebugEngine(packageRoot, resolveConfigFileUnchecked(), config, new att.exec.IbmMqClientFactory(),
                redactionEnabled, sensitivePaths, sensitiveFieldPatterns);
    }

    private Path resolveConfigFileUnchecked() {
        try { return resolveConfigFile(); }
        catch (Exception unavailable) { return RuntimeConfigPath.resolve(configPath, packageRoot); }
    }

    private static boolean debuggable(String type) {
        return "template".equals(type) || "flow".equals(type) || "tool".equals(type);
    }

    private Map<String, Object> target(Resource resource) {
        Map<String, Object> target = new LinkedHashMap<String, Object>();
        target.put("type", resource.type);
        target.put("id", scrub(resource.logicalId));
        return target;
    }

    private void indexDebugSidecars(Index index, FrameworkConfig config) {
        for (Resource resource : index.ordered) {
            if ("template".equals(resource.type) || "flow".equals(resource.type)) {
                if (resource.yamlSource != null) indexDebugSidecar(index, resource.yamlSource.getParent().resolve("debug.yaml"));
            } else if ("tool".equals(resource.type)) {
                ToolConfig tool = config.tools().get(resource.logicalId);
                if (tool == null) continue;
                indexDebugSidecar(index, packageRoot.resolve("tools/debug").resolve(tool.key() + ".yaml"));
            }
        }
    }

    private void indexDebugSidecar(Index index, Path file) {
        Path candidate = file.toAbsolutePath().normalize();
        if (!candidate.startsWith(packageRoot) && !candidate.startsWith(runtimeConfigRoot)) return;
        String logicalName = candidate.startsWith(packageRoot)
                ? packageRoot.relativize(candidate).toString().replace('\\', '/')
                : runtimeConfigRoot.relativize(candidate).toString().replace('\\', '/');
        try {
            PackageResourceResolver.PackageResource resource = resolveInternal(file, PackageResourceResolver.Kind.FILE);
            index.files.add(resource.canonicalPath());
            logicalName = resource.logicalName();
            index.debugSidecars.put(logicalName, resource.canonicalPath());
        } catch (Exception ignored) {
            index.debugSidecars.put(logicalName, null);
        }
    }

    long indexBuildCount() { return indexBuildCount; }
    long validationSourceRevisionBuildCount() { return validationSourceRevisionBuildCount; }

    public int watchedDirectoryCount() {
        PackageWatch watch = packageWatch;
        if (watch == null) return 0;
        synchronized (watch) { return watch.watchedDirectories.size(); }
    }
    long packageChangeVersion() throws Exception { return packageWatch().version(); }

    private PackageWatch packageWatch() throws Exception {
        PackageWatch current = packageWatch;
        if (current != null) return current;
        synchronized (this) {
            current = packageWatch;
            if (current == null) packageWatch = current = new PackageWatch(packageRoot, packageWatchRoots());
        }
        return current;
    }

    private WatchRoots packageWatchRoots() throws Exception {
        WatchRoots roots = new WatchRoots();
        Path configFile = resolveConfigFile();
        Path configDirectory = runtimeConfigRoot.resolve("config");
        if (!Files.isSymbolicLink(configDirectory) && Files.isDirectory(configDirectory, LinkOption.NOFOLLOW_LINKS))
            roots.recursive.add(configDirectory.toRealPath());
        Path loadDirectory = packageRoot.resolve("load").normalize();
        if (Files.isDirectory(loadDirectory, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(loadDirectory))
            addWatchRoot(loadDirectory, roots);
        else roots.direct.add(packageRoot);
        FrameworkConfig config = new FrameworkConfigLoader().loadDiscovery(configFile, runtimeConfigRoot, packageRoot, environment);
        Path templatesRoot = config.templatesRoot().isAbsolute()
                ? config.templatesRoot() : packageRoot.resolve(config.templatesRoot());
        Path flowRoot = config.flowRoot().isAbsolute()
                ? config.flowRoot() : packageRoot.resolve(config.flowRoot());
        Path casesRoot = config.testcasesRoot().isAbsolute()
                ? config.testcasesRoot() : packageRoot.resolve(config.testcasesRoot());
        addWatchRoot(templatesRoot, roots);
        addWatchRoot(flowRoot, roots);
        addWatchRoot(casesRoot, roots);
        Path toolDirectory = packageRoot.resolve("tools");
        if (Files.isDirectory(toolDirectory, LinkOption.NOFOLLOW_LINKS)) addWatchRoot(toolDirectory, roots);
        else roots.direct.add(packageRoot);
        for (ToolConfig tool : config.tools().values()) {
            if (tool.sourceFile() == null) continue;
            try {
                Path source = tool.sourceFile().isAbsolute() ? tool.sourceFile() : packageRoot.resolve(tool.sourceFile());
                Path canonical = resolveInternal(source, PackageResourceResolver.Kind.FILE).canonicalPath();
                if (canonical.getParent() != null) roots.direct.add(canonical.getParent());
            } catch (Exception ignored) { /* invalid or external Tool descriptors are not watchable */ }
        }
        return roots;
    }

    private void addWatchRoot(Path candidate, WatchRoots roots) {
        try {
            roots.recursive.add(resolveInternal(candidate, PackageResourceResolver.Kind.DIRECTORY).canonicalPath());
        } catch (Exception unavailable) {
            Path absolute = candidate.toAbsolutePath().normalize();
            Path parent = absolute.getParent();
            if (parent != null && parent.startsWith(packageRoot) && Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS))
                roots.direct.add(parent);
        }
    }

    @Override public void close() {
        PackageWatch watch = packageWatch;
        packageWatch = null;
        cachedIndex = null;
        if (watch != null) watch.close();
    }

    private void indexTemplates(Index index, FrameworkConfig config, Path templatesRoot, Set<String> selectedIds) {
        try {
            StageTemplateLoader loader = new StageTemplateLoader(packageRoot, templatesRoot, false);
            Set<String> selectedPaths = null;
            if (selectedIds != null) {
                selectedPaths = new LinkedHashSet<String>();
                for (String selectedId : selectedIds) {
                    try {
                        String canonical = loader.canonicalPath(selectedId);
                        // Load by the caller's symbolic name/path as well, so the same public
                        // resolution contract used by execution is checked before indexing.
                        loader.loadSelected(selectedId);
                        selectedPaths.add(canonical);
                    } catch (Exception invalidSelected) {
                        // Keep indexing other selected targets; a missing or invalid selection is
                        // reported by the resulting incomplete/invalid resource closure.
                    }
                }
            }
            for (String relative : loader.paths()) {
                if (selectedPaths != null && !selectedPaths.contains(relative)) continue;
                if (index.byId.containsKey(resourceId("template", relative))) continue;
                if (index.ordered.size() >= MAX_RESOURCES) throw new ResourceLimitException("resourceInspector.maxResources", MAX_RESOURCES, index.ordered.size() + 1L);
                Path descriptor = templatesRoot.resolve(relative).resolve("template.yaml");
                Path authoredDescriptor=descriptor;
                StageTemplate template;
                Resource resource = new Resource("template", resourceId("template", relative), relative);
                index.templateAliases.put(alias("template", relative), resource);
                try {
                    descriptor = resources.fromInternalPath(descriptor, PackageResourceResolver.Kind.FILE).canonicalPath();
                    resource.yamlSource = descriptor;
                    indexFile(index, descriptor);
                    template = loader.load(relative);
                    resource.name = template.name();
                    Map<String,Object> authored=yamlMap(descriptor);
                    resource.description = stringValue(authored.get("description"));
                    resource.state = "ready";
                    resource.yamlSource = descriptor;
                    resource.yamlSourceAuthoredPath=authoredDescriptor;
                    resource.definition = sourceYamlMap(authored,resources.fromInternalPath(descriptor,PackageResourceResolver.Kind.FILE).logicalName());
                    indexReferencedSources(index, resource);
                    index.templateAliases.put(alias("template", relative), resource);
                    index.templateAliases.put(alias("template", template.name()), resource);
                    index.templateAliases.put(alias("template", resource.name), resource);
                    addActions(index, resource, template.actions());
                } catch (Exception error) {
                    resource.state = "invalid";
                    resource.diagnostics.add(diagnostic("ATT-RESOURCE-TEMPLATE-INVALID", "Template definition is invalid"));
                    if (Files.isRegularFile(descriptor)) {
                        try { indexFile(index, descriptor); } catch (Exception ignored) { }
                    }
                }
                index.add(resource);
            }
        } catch (ResourceLimitException error) {
            throw error;
        } catch (Exception error) {
            throw invalidResourceRoot("resources.templatesRoot");
        }
    }

    private void indexFlows(Index index, FrameworkConfig config, Set<String> selectedIds) {
        try {
            FlowRegistry registry = new FlowRegistry(packageRoot, config, false);
            for (String id : registry.ids()) {
                if (selectedIds != null && !selectedIds.contains(id)) continue;
                if (index.byId.containsKey(resourceId("flow", id))) continue;
                if (index.ordered.size() >= MAX_RESOURCES) throw new ResourceLimitException("resourceInspector.maxResources", MAX_RESOURCES, index.ordered.size() + 1L);
                Resource resource = new Resource("flow", resourceId("flow", id), id);
                index.flowAliases.put(alias("flow", id), resource);
                try {
                    Path indexedDescriptor = registry.descriptorPath(id);
                    if (indexedDescriptor != null) {
                        resource.yamlSource = resources.fromInternalPath(indexedDescriptor, PackageResourceResolver.Kind.FILE).canonicalPath();
                        indexFile(index, resource.yamlSource);
                    }
                    FlowDefinition flow = registry.get(id);
                    Path authoredDescriptor=flow.directory().resolve("flow.yaml");
                    Path descriptor = resources.fromInternalPath(authoredDescriptor, PackageResourceResolver.Kind.FILE).canonicalPath();
                    indexFile(index, descriptor);
                    resource.name = flow.name();
                    resource.description = flow.description();
                    resource.state = "ready";
                    resource.yamlSource = descriptor;
                    resource.yamlSourceAuthoredPath=authoredDescriptor;
                    resource.definition = sourceYamlMap(yamlMap(descriptor),resources.fromInternalPath(descriptor,PackageResourceResolver.Kind.FILE).logicalName());
                    indexReferencedSources(index, resource);
                    index.flowAliases.put(alias("flow", flow.name()), resource);
                    addActions(index, resource, flow.actions());
                } catch (Exception error) {
                    resource.state = "invalid";
                    resource.diagnostics.add(diagnostic("ATT-RESOURCE-FLOW-INVALID", "Flow definition is invalid"));
                }
                index.add(resource);
            }
        } catch (ResourceLimitException error) {
            throw error;
        } catch (Exception error) {
            throw invalidResourceRoot("resources.flowRoot");
        }
    }

    private void indexTools(Index index, FrameworkConfig config, Set<String> selectedIds) {
        List<String> keys = new ArrayList<String>(config.tools().keySet());
        Collections.sort(keys);
        for (String key : keys) {
            if (selectedIds != null && !selectedIds.contains(key)) continue;
            if (index.byId.containsKey(resourceId("tool", key))) continue;
            if (index.ordered.size() >= MAX_RESOURCES) throw new ResourceLimitException("resourceInspector.maxResources", MAX_RESOURCES, index.ordered.size() + 1L);
            ToolConfig tool = config.tools().get(key);
            Resource resource = new Resource("tool", resourceId("tool", key), key);
            resource.name = tool.name();
            resource.description = scrub(tool.description());
            resource.state = "ready";
            resource.definition = toolDefinition(tool);
            resource.yamlSource = tool.sourceFile();
            resource.provenance.put("toolGroupId", scrub(tool.groupId().isEmpty() ? "Default" : tool.groupId()));
            resource.provenance.put("toolName", scrub(tool.name()));
            String toolConfigLocation = toolConfigLocation(tool);
            if (toolConfigLocation != null) resource.provenance.put("toolConfigLocation", toolConfigLocation);
            String groupManifest = toolGroupManifestLocation(tool);
            if (groupManifest != null) {
                resource.provenance.put("toolGroupManifest", groupManifest);
                indexFileIfPackage(index, packageRoot.resolve(groupManifest));
            }
            Set<String> builtIns = new att.template.DefaultBuiltInProvider().names();
            List<String> callTargets = tool.callBacked() ? toolCalls(tool.call()) : Collections.<String>emptyList();
            boolean builtInCall = !callTargets.isEmpty();
            for (String callTarget : callTargets) if (!builtIns.contains(callTarget)) builtInCall = false;
            if (!tool.sshHelper().isEmpty())
                resource.relations.add(new Relation("tool", "ssh." + tool.sshHelper() + ".execute", null));
            if (tool.callBacked()) {
                for (String call : callTargets) {
                    if (!builtIns.contains(call)) resource.relations.add(new Relation("tool", call, null));
                }
            }
            Path script = permittedScript(resource, tool);
            resource.sourceKind = resource.yamlSource != null ? "package-tool-descriptor"
                    : script != null || resource.textSourceCandidate != null ? "script-backed"
                    : builtInCall ? "built-in-virtual" : tool.callBacked() ? "call-backed" : "configured-command";
            resource.provenance.put("toolSourceKind", resource.sourceKind);
            if (script != null) {
                resource.textSource = script;
                indexFileIfPackage(index, script);
            }
            if (tool.sourceFile() != null) indexFileIfPackage(index, tool.sourceFile());
            // Both the dispatcher and the member script must participate in the
            // Inspector's watched-file closure (rather than only the first source).
            try {
                for (Path dependency : att.config.PackageToolScripts.referenced(packageRoot, tool))
                    indexFileIfPackage(index, dependency);
            } catch (java.io.IOException unsafe) {
                resource.diagnostics.add(diagnostic("ATT-RESOURCE-TOOL-SCRIPT-INVALID",
                        "Package Tool has an invalid local script dependency"));
                resource.state = "invalid";
            }
            index.toolAliases.put(alias("tool", key), resource);
            index.add(resource);
        }
    }

    private void indexCases(Index index, FrameworkConfig config, Set<Path> selectedWorkbooks, Set<String> selectedCaseIds) {
        Path testcasesRoot = config.testcasesRoot().isAbsolute()
                ? config.testcasesRoot() : packageRoot.resolve(config.testcasesRoot());
        testcasesRoot = optionalPackageDirectory(testcasesRoot, "resources.testcaseRoot");
        if (testcasesRoot == null) return;
        if (selectedWorkbooks == null) indexNativeCaseSources(index, testcasesRoot);
        List<Path> workbooks = new ArrayList<Path>();
        try (Stream<Path> paths = Files.walk(testcasesRoot)) {
            paths.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(path -> path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".xlsx"))
                    .filter(path -> selectedWorkbooks == null || selectedWorkbooks.contains(path.toAbsolutePath().normalize()))
                    .forEach(path -> {
                        if (workbooks.size() >= MAX_WORKBOOKS)
                            throw new ResourceLimitException("resourceInspector.maxWorkbooks", MAX_WORKBOOKS, workbooks.size() + 1L);
                        workbooks.add(path);
                    });
        } catch (ResourceLimitException limit) {
            throw limit;
        } catch (Exception error) {
            throw invalidResourceRoot("resources.testcaseRoot");
        }
        Collections.sort(workbooks);
        long totalWorkbookBytes = 0;
        for (Path workbook : workbooks) {
            if (index.ordered.size() >= MAX_RESOURCES) throw new ResourceLimitException("resourceInspector.maxResources", MAX_RESOURCES, index.ordered.size() + 1L);
            try {
                Path canonical = resources.fromInternalPath(workbook, PackageResourceResolver.Kind.FILE).canonicalPath();
                String suite = resources.fromInternalPath(canonical, PackageResourceResolver.Kind.FILE).logicalName();
                long workbookBytes=Files.size(canonical);totalWorkbookBytes+=workbookBytes;
                if (workbookBytes > MAX_WORKBOOK_BYTES) {
                    index.add(invalidSuite(suite, "Workbook exceeds the inspection size limit", "resourceInspector.maxWorkbookBytes", MAX_WORKBOOK_BYTES, workbookBytes));
                    continue;
                }
                if (totalWorkbookBytes > MAX_TOTAL_WORKBOOK_BYTES) {
                    index.add(invalidSuite(suite, "Workbook inventory exceeds the inspection size limit", "resourceInspector.maxTotalWorkbookBytes", MAX_TOTAL_WORKBOOK_BYTES, totalWorkbookBytes));
                    continue;
                }
                indexFile(index, canonical);
                FrameworkConfig suiteConfig = new SuiteConfigResolver(packageRoot, config).resolve(canonical);
                Path sidecar = sidecar(canonical);
                indexFile(index, resources.fromInternalPath(sidecar, PackageResourceResolver.Kind.FILE).canonicalPath());
                long workbookStarted = System.nanoTime();
                List<TestCase> cases = new ExcelTestSuiteLoader(suiteConfig).load(canonical);
                InspectionMetrics.JVM.record(WORKBOOK_PARSE, System.nanoTime() - workbookStarted);
                for (TestCase testCase : cases) {
                    if (selectedCaseIds != null && !selectedCaseIds.contains(testCase.caseId())) continue;
                    if (index.ordered.size() >= MAX_RESOURCES) throw new ResourceLimitException("resourceInspector.maxResources", MAX_RESOURCES, index.ordered.size() + 1L);
                    Resource resource = new Resource("case",
                            resourceId("case", suite + "\n" + testCase.caseId()), testCase.caseId());
                    if (index.byId.containsKey(resource.resourceId)) continue;
                    resource.workbookSource = canonical;
                    resource.name = testCase.caseName();
                    resource.state = "ready";
                    for (String tag : testCase.tags()) resource.tags.add(scrub(tag));
                    resource.provenance.put("suite", suite);
                    resource.provenance.put("workbookId", testCase.workbookId());
                    resource.provenance.put("groupId", testCase.groupId());
                    resource.provenance.put("sheet", testCase.sheetName());
                    resource.provenance.put("rowNumber", Integer.valueOf(testCase.rowNumber()));
                    resource.definition.put("caseDataState", "hidden");
                    resource.definition.put("caseId", testCase.caseId());
                    resource.definition.put("tags", new ArrayList<String>(resource.tags));
                    List<Map<String, Object>> stages = new ArrayList<Map<String, Object>>();
                    for (Map.Entry<String, StageCaseData> stageEntry : testCase.stages().entrySet()) {
                        StageCaseData stage = stageEntry.getValue();
                        Map<String, Object> value = new LinkedHashMap<String, Object>();
                        value.put("key", stage.key());
                        value.put("template", scrub(stage.templateName()));
                        value.put("valuesState", "hidden");
                        stages.add(value);
                        Map<String,Object> stageSite = new LinkedHashMap<String,Object>();
                        stageSite.put("kind", "stage"); stageSite.put("resourceId", resource.resourceId);
                        stageSite.put("stageKey", scrub(stage.key()));
                        resource.relations.add(new Relation("template", stage.templateName(), stageSite));
                    }
                    resource.definition.put("stages", stages);
                    index.add(resource);
                }
            } catch (ResourceLimitException error) {
                throw error;
            } catch (Exception error) {
                String logical;
                try { logical = resources.fromInternalPath(workbook, PackageResourceResolver.Kind.FILE).logicalName(); }
                catch (Exception ignored) { continue; }
                index.add(invalidSuite(logical, "Workbook or sidecar could not be inspected"));
            }
        }
    }

    /** Pins native Definition YAML in the execution revision without adding Workbook Case resources. */
    private void indexNativeCaseSources(Index index, Path testcasesRoot) {
        int entries = 0;
        int definitions = 0;
        long totalBytes = 0L;
        try (Stream<Path> paths = Files.walk(testcasesRoot)) {
            java.util.Iterator<Path> iterator = paths.iterator();
            while (iterator.hasNext()) {
                Path path = iterator.next();
                if (++entries > MAX_NATIVE_DEFINITION_SCAN_ENTRIES)
                    throw new ResourceLimitException("resourceInspector.maxNativeDefinitionScanEntries",
                            MAX_NATIVE_DEFINITION_SCAN_ENTRIES, entries);
                if (!"testcase.yaml".equals(path.getFileName().toString())) continue;
                if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    throw invalidResourceRoot("resources.testcaseRoot");
                PackageResourceResolver.PackageResource resource = resources.fromInternalPath(path, PackageResourceResolver.Kind.FILE);
                long size = Files.size(resource.canonicalPath());
                if (size > MAX_NATIVE_DEFINITION_BYTES)
                    throw new ResourceLimitException("resourceInspector.maxNativeDefinitionBytes",
                            MAX_NATIVE_DEFINITION_BYTES, size);
                if (++definitions > MAX_NATIVE_DEFINITIONS)
                    throw new ResourceLimitException("resourceInspector.maxNativeDefinitions",
                            MAX_NATIVE_DEFINITIONS, definitions);
                totalBytes += size;
                if (totalBytes > MAX_NATIVE_DEFINITION_TOTAL_BYTES)
                    throw new ResourceLimitException("resourceInspector.maxNativeDefinitionTotalBytes",
                            MAX_NATIVE_DEFINITION_TOTAL_BYTES, totalBytes);
                indexFile(index, resource.canonicalPath());
                indexNativeExcelWorkbook(index, resource);
            }
        } catch (ResourceLimitException limit) {
            throw limit;
        } catch (InvalidResourceRootException invalid) {
            throw invalid;
        } catch (Exception error) {
            throw invalidResourceRoot("resources.testcaseRoot");
        }
    }

    /** Adds native Excel source bytes to the package execution revision without loading legacy Sidecars. */
    private void indexNativeExcelWorkbook(Index index, PackageResourceResolver.PackageResource definition) {
        try {
            Object parsed = YamlSupport.parse(new String(Files.readAllBytes(definition.canonicalPath()), StandardCharsets.UTF_8));
            if (!(parsed instanceof Map<?,?>)) return;
            Object rawSource = ((Map<?,?>) parsed).get("dataSource");
            if (!(rawSource instanceof Map<?,?>)) return;
            Map<?,?> source = (Map<?,?>) rawSource;
            if (!"excel".equals(source.get("type")) || !(source.get("path") instanceof String)) return;
            Path workbook = ExcelDataSourceAdapter.resolveWorkbookPath(resources, definition.logicalName(),
                    (String) source.get("path"));
            long size = Files.size(workbook);
            if (size <= MAX_WORKBOOK_BYTES) indexFile(index, workbook);
        } catch (Exception invalidOrUnavailableSource) {
            // The native resolver owns user diagnostics for malformed or unsafe Excel mappings.
            // A source that cannot be resolved here cannot be executed and is not revision input.
        }
    }

    private Resource invalidSuite(String logicalSuite, String message) {
        Resource resource = new Resource("case", resourceId("case-suite", logicalSuite), logicalSuite);
        resource.name = Paths.get(logicalSuite).getFileName().toString();
        resource.state = "invalid";
        resource.provenance.put("suite", logicalSuite);
        resource.diagnostics.add(diagnostic("ATT-RESOURCE-CASE-INVALID", message));
        return resource;
    }

    private Resource invalidSuite(String logicalSuite, String message, String limitName, long limit, long observed) {
        Resource resource = new Resource("case", resourceId("case-suite", logicalSuite), logicalSuite);
        resource.name = Paths.get(logicalSuite).getFileName().toString();
        resource.state = "invalid";
        resource.provenance.put("suite", logicalSuite);
        resource.diagnostics.add(LimitDiagnostic.create("ATT-RESOURCE-CASE-INVALID", message, limitName, limit, observed,
                "package", LimitOutcome.DATA_TRUNCATED, "inspection",
                "Reduce workbook size or split the workbook inventory; this suite remains listed as invalid.", null));
        return resource;
    }

    private void addActions(Index index, Resource resource, List<TemplateAction> actions) {
        for (TemplateAction action : actions) {
            if ("flow".equalsIgnoreCase(action.type()) && action.use() != null && !action.use().isEmpty()) {
                Map<String,Object> callSite = new LinkedHashMap<String,Object>();
                callSite.put("kind", "action"); callSite.put("resourceId", resource.resourceId);
                callSite.put("actionId", scrub(action.id()));
                resource.relations.add(new Relation("flow", action.use(), callSite));
            }
            List<String> calledTools = toolCalls(action.call());
            for (int callIndex = 0; callIndex < calledTools.size(); callIndex++) {
                Map<String,Object> callSite = new LinkedHashMap<String,Object>();
                callSite.put("kind", "action"); callSite.put("resourceId", resource.resourceId);
                callSite.put("actionId", scrub(action.id())); callSite.put("callIndex", Integer.valueOf(callIndex));
                resource.relations.add(new Relation("tool", calledTools.get(callIndex), callSite));
            }
        }
    }

    private void resolveReferences(Index index, FrameworkConfig config) {
        for (Resource resource : index.ordered) {
            List<Map<String, Object>> resolved = new ArrayList<Map<String, Object>>();
            for (Relation relation : resource.relations) {
                Resource target = index.resolve(relation.type, relation.logicalId);
                boolean helper = target == null && "tool".equals(relation.type)
                        && configuredHelperCall(relation.logicalId, config);
                Map<String, Object> value = new LinkedHashMap<String, Object>();
                value.put("type", relation.type);
                value.put("logicalId", relation.logicalId);
                value.put("resourceId", target == null ? null : target.resourceId);
                if (relation.callSite != null) value.put("callSite", relation.callSite);
                if (helper) value.put("targetKind", "helper");
                value.put("resolution", target != null || helper ? "resolved" : "unresolved");
                resolved.add(value);
                if (target == null && !helper) {
                    resource.diagnostics.add(diagnostic("ATT-RESOURCE-REFERENCE-UNRESOLVED",
                            "Reference to " + relation.type + " '" + scrub(relation.logicalId) + "' is unresolved"));
                } else if (target != null) {
                    target.backReferenceCount++;
                    if (target.backReferences.size() < MAX_INLINE_BACK_REFERENCES)
                        target.backReferences.add(referenceOf(resource));
                }
            }
            resource.references = resolved;
        }
    }

    static boolean configuredHelperCall(String expression, FrameworkConfig config) {
        return !configuredPackageToolAlias(expression, config)
                && configuredHelperBindingId(expression, config) != null;
    }

    public static boolean configuredPackageToolAlias(String expression, FrameworkConfig config) {
        return expression != null && config != null && config.tool(expression) != null;
    }

    public static String configuredHelperBindingId(String expression, FrameworkConfig config) {
        if (expression == null || config == null) return null;
        String[] parts = expression.split("\\.", -1);
        if (parts.length == 2) {
            ToolConfig alias = config.tool(expression);
            if (alias == null || !alias.callBacked()) return null;
            try {
                expression = new att.template.ToolCallParser().parse(alias.call()).name();
                parts = expression.split("\\.", -1);
            } catch (RuntimeException invalidAlias) { return null; }
        }
        return configuredNamespacedHelperBindingId(parts, config);
    }

    private static String configuredNamespacedHelperBindingId(String[] parts, FrameworkConfig config) {
        if (parts.length != 3 || parts[1].isEmpty()) return null;
        String namespace = parts[0], id = parts[1], method = parts[2];
        if (!HelperCallOperations.supports(namespace, method)) return null;
        if ("db".equals(namespace) && config.dbHelper(id) != null) return namespace + "." + id;
        if ("mq".equals(namespace) && config.mqHelper(id) != null) return namespace + "." + id;
        if ("ssh".equals(namespace) && config.sshHelper(id) != null) return namespace + "." + id;
        if ("http".equals(namespace) && config.httpHelper(id) != null) return namespace + "." + id;
        return null;
    }

    private void resolveReadiness(Index index, FrameworkConfig config) {
        index.environment = config.environment();
        List<att.config.HelperDiscoveryFailure> failures = config.helperDiscoveryFailures();
        for (int i = 0; i < Math.min(4, failures.size()); i++)
            index.diagnostics.add(failures.get(i).diagnostic(index.environment));
        if (failures.size() > 4)
            index.diagnostics.add(diagnostic("ATT-RESOURCE-HELPER-DIAGNOSTICS-TRUNCATED",
                    "Additional invalid or unavailable Helper descriptors: " + (failures.size() - 4)));
        for (EnvironmentRequirement requirement : config.environmentRequirements()) {
            String key = (requirement.helperType() + "." + requirement.helperId()).toLowerCase(Locale.ROOT);
            List<EnvironmentRequirement> requirements = index.helperRequirements.get(key);
            if (requirements == null) {
                requirements = new ArrayList<EnvironmentRequirement>();
                index.helperRequirements.put(key, requirements);
            }
            requirements.add(requirement);
        }
    }

    /** Resolve only the requested page's graph, with explicit limits and no secret lookup or execution. */
    private Map<String, Object> executionReadiness(Resource resource, Index index) {
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        List<Map<String, Object>> diagnostics = new ArrayList<Map<String, Object>>();
        Set<String> visited = new HashSet<String>();
        Set<String> requirementKeys = new HashSet<String>();
        List<Resource> pending = new ArrayList<Resource>();
        pending.add(resource);
        boolean unresolved = false;
        for (int cursor = 0; cursor < pending.size(); cursor++) {
            Resource current = pending.get(cursor);
            if (!visited.add(current.resourceId)) continue;
            if (visited.size() > 256) {
                unresolved = true;
                diagnostics.add(diagnostic("ATT-RESOURCE-DEPENDENCY-LIMIT", "Validate a smaller selected dependency graph"));
                break;
            }
            if (!"ready".equals(current.state)) unresolved = true;
            for (Map<String, Object> reference : current.references) {
                String id = (String) reference.get("resourceId");
                if (id != null) {
                    if (pending.size() >= 1024) { unresolved = true; continue; }
                    pending.add(index.byId.get(id));
                } else if ("helper".equals(reference.get("targetKind"))) {
                    String[] parts = String.valueOf(reference.get("logicalId")).split("\\.", -1);
                    if (parts.length != 3) continue;
                    List<EnvironmentRequirement> requirements = index.helperRequirements.get((parts[0] + "." + parts[1]).toLowerCase(Locale.ROOT));
                    if (requirements == null) continue;
                    for (EnvironmentRequirement requirement : requirements) {
                        unresolved = true;
                        String key = requirement.helperType() + "." + requirement.helperId() + ":" + requirement.field() + ":" + requirement.variable();
                        if (requirementKeys.add(key) && diagnostics.size() < 4) diagnostics.add(requirement.diagnostic(index.environment));
                    }
                } else unresolved = true;
            }
        }
        result.put("state", !"ready".equals(resource.state) ? "invalid" : unresolved ? "dependency-unresolved" : "not-validated");
        result.put("environment", index.environment);
        result.put("diagnostics", diagnostics);
        result.put("diagnosticsTruncated", requirementKeys.size() > diagnostics.size());
        return result;
    }

    private Map<String, Object> summary(Resource resource, Index index) {
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("resourceId", resource.resourceId);
        result.put("type", resource.type);
        result.put("logicalId", scrub(resource.logicalId));
        result.put("name", scrub(resource.name));
        result.put("description", resource.description == null ? "" : scrubDescription(resource.description));
        result.put("tags", new ArrayList<String>(resource.tags));
        result.put("state", resource.state);
        result.put("metadataState", "ready".equals(resource.state) ? "available" : "invalid");
        result.put("executionReadiness", executionReadiness(resource, index));
        result.put("sourceAvailable", Boolean.valueOf(sourceAvailable(resource)));
        result.put("sourceReason", sourceAvailable(resource) ? null : sourceUnavailableReason(resource));
        if (resource.sourceKind != null) result.put("sourceKind", resource.sourceKind);
        result.put("redactionEnabled", Boolean.valueOf(redactionEnabled));
        try {
            Path sourcePath = resource.yamlSource != null ? resource.yamlSource : resource.textSource;
            if (sourcePath != null && sourceAvailable(resource)) result.put("sourcePath", resource.yamlSource == null && resource.textSourceLogicalPath != null
                    ? resource.textSourceLogicalPath : resources.fromInternalPath(sourcePath, PackageResourceResolver.Kind.FILE).logicalName());
        } catch (Exception ignored) { }
        result.put("provenance", sanitize(resource.provenance, null));
        List<Map<String, Object>> outgoing = new ArrayList<Map<String, Object>>(resource.references);
        outgoing.addAll(resource.fileDependencies);
        result.put("references", outgoing);
        if (resource.fileDependenciesTruncated) result.put("fileDependenciesTruncated", Boolean.TRUE);
        result.put("referencedBy", resource.backReferences);
        result.put("referencedByCount", Integer.valueOf(resource.backReferenceCount));
        result.put("referencedByHasMore", Boolean.valueOf(resource.backReferenceCount > resource.backReferences.size()));
        result.put("diagnostics", resource.diagnostics);
        return result;
    }

    private Map<String, Object> toolDefinition(ToolConfig tool) {
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("schemaVersion", att.Version.TOOL_SCHEMA);
        result.put("toolId", tool.key());
        result.put("groupId", tool.groupId().isEmpty() ? "Default" : tool.groupId());
        String groupManifest = toolGroupManifestLocation(tool);
        if (groupManifest != null) result.put("toolGroupManifest", groupManifest);
        result.put("name", tool.name());
        result.put("description", scrubDescription(tool.description()));
        result.put("executionKind", tool.commandBacked() ? "command" : "call");
        result.put("timeoutMs", tool.timeoutMs());
        Map<String, Object> arguments = new LinkedHashMap<String, Object>();
        for (Map.Entry<String, ToolArgumentConfig> entry : tool.arguments().entrySet()) {
            ToolArgumentConfig argument = entry.getValue();
            Map<String, Object> field = new LinkedHashMap<String, Object>();
            field.put("name", argument.name());
            field.put("description", scrubDescription(argument.description()));
            field.put("required", Boolean.valueOf(argument.required()));
            field.put("type", argument.type());
            field.put("enum", argument.enumValues());
            field.put("multiValue", Boolean.valueOf(argument.multiValue()));
            arguments.put(entry.getKey(), field);
        }
        result.put("arguments", arguments);
        return safeMap(result);
    }

    private String toolGroupManifestLocation(ToolConfig tool) {
        if (!tool.grouped() || tool.sourceFile() == null) return null;
        try {
            Path manifest = tool.sourceFile().getParent().resolve("tool-group.yaml");
            if (!Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS)
                    || Files.isSymbolicLink(manifest)) return null;
            String logical = resources.fromInternalPath(manifest, PackageResourceResolver.Kind.FILE).logicalName();
            return sensitiveSourcePath(logical) || sourceGlobDenied(logical) ? null : logical;
        } catch (Exception unavailable) { return null; }
    }

    private String toolConfigLocation(ToolConfig tool) {
        try {
            Path source = tool.sourceFile();
            if (source == null) return null;
            String logical = resources.fromInternalPath(source, PackageResourceResolver.Kind.FILE).logicalName();
            return sensitiveSourcePath(logical) || sourceGlobDenied(logical) ? null : logical;
        } catch (Exception unavailable) { return null; }
    }

    private Path permittedScript(Resource resource, ToolConfig tool) {
        List<String> argv = new ArrayList<String>();
        argv.addAll(tool.groupScriptArgv());
        argv.addAll(tool.commandArgv());
        for (String token : argv) {
            if (token == null || token.isEmpty() || token.contains("$" + "{") || token.contains("#" + "{")
                    || token.contains("&" + "{")) continue;
            try {
                Path candidate = Paths.get(token);
                if (!candidate.isAbsolute()) candidate = packageRoot.resolve(candidate);
                candidate=candidate.toAbsolutePath().normalize();
                String filename=candidate.getFileName()==null?candidate.toString():candidate.getFileName().toString();
                if(!textExtension(filename))continue;
                boolean packageCandidate=candidate.startsWith(packageInputRoot)||candidate.startsWith(packageRoot);
                if(!packageCandidate&&Files.exists(candidate,LinkOption.NOFOLLOW_LINKS))try {
                    packageCandidate=candidate.toRealPath().startsWith(packageRoot);
                } catch(Exception ignored) { }
                if(packageCandidate) {
                    String logical=packageRoot.relativize(candidate).toString().replace('\\','/');
                    resource.textSourceCandidate=candidate;resource.textSourceCandidateLogicalPath=logical;
                    resource.textSourceCandidateExternal=false;
                    resource.textSourceCandidateReason=packageSourceReason(logical,candidate);
                    if(!Files.exists(candidate,LinkOption.NOFOLLOW_LINKS))resource.textSourceCandidateReason="missing";
                    else try {
                        PackageResourceResolver.PackageResource resolved=resources.fromInternalPath(candidate,PackageResourceResolver.Kind.FILE);
                        String canonicalLogical=resolved.logicalName();
                        resource.textSourceCandidate=resolved.canonicalPath();resource.textSourceCandidateLogicalPath=canonicalLogical;
                        resource.textSourceCandidateReason=packageSourceReason(canonicalLogical,resolved.canonicalPath());
                        if(resource.textSourceCandidateReason==null&&Files.isRegularFile(resolved.canonicalPath(),LinkOption.NOFOLLOW_LINKS)) {
                            if(Files.size(resolved.canonicalPath())>maxSourceBytes)resource.textSourceCandidateReason="size-limit";
                            else if(!isUtf8Text(resolved.canonicalPath()))resource.textSourceCandidateReason="binary-file";
                            else {resource.textSourceLogicalPath=canonicalLogical;resource.textSourceExternal=false;return resolved.canonicalPath();}
                        }
                    } catch(Exception denied) { resource.textSourceCandidateReason="out-of-root"; }
                } else {
                    ExternalSourceCheck check=externalSourceCheck(candidate);
                    resource.textSourceCandidate=check.canonicalPath==null?candidate:check.canonicalPath;
                    resource.textSourceCandidateLogicalPath=externalAlias(resource.textSourceCandidate);
                    resource.textSourceCandidateExternal=true;resource.textSourceCandidateReason=check.reason;
                    if(check.allowed) {
                        resource.textSourceLogicalPath=externalAlias(check.canonicalPath);resource.textSourceExternal=true;
                        return check.canonicalPath;
                    }
                }
            } catch (Exception ignored) { }
        }
        return null;
    }

    private ExternalSourceCheck externalSourceCheck(Path authoredPath) {
        Path normalized=authoredPath.toAbsolutePath().normalize();
        boolean exists=Files.exists(normalized,LinkOption.NOFOLLOW_LINKS);
        Path canonical;
        try { canonical=exists?normalized.toRealPath():canonicalMissingCandidate(normalized); }
        catch(Exception invalid) { return new ExternalSourceCheck(null,false,"forbidden"); }
        boolean inside=false;
        for(Path root:externalSourceRoots) if(canonical.startsWith(root)) {inside=true;break;}
        if(!inside)return new ExternalSourceCheck(canonical,false,"out-of-root");
        if(!externalTextSources.contains(canonical.toString()))return new ExternalSourceCheck(canonical,false,"not-allowlisted");
        if(!exists)return new ExternalSourceCheck(canonical,false,"missing");
        if(!Files.isRegularFile(canonical,LinkOption.NOFOLLOW_LINKS)||!Files.isReadable(canonical))
            return new ExternalSourceCheck(canonical,false,"forbidden");
        if(sensitiveSourcePath(canonical.toString()))return new ExternalSourceCheck(canonical,false,"sensitive-path");
        String denyPath=externalSourceDenyPath(canonical);
        if(denyPath==null||sourceGlobDenied(denyPath))return new ExternalSourceCheck(canonical,false,"forbidden");
        try {
            if(Files.size(canonical)>maxSourceBytes)return new ExternalSourceCheck(canonical,false,"size-limit");
            if(!isUtf8Text(canonical))return new ExternalSourceCheck(canonical,false,"binary-file");
        } catch(Exception ignored) { return new ExternalSourceCheck(canonical,false,"missing"); }
        return new ExternalSourceCheck(canonical,true,null);
    }

    private String externalSourceDenyPath(Path canonical) {
        Path matchingRoot=null;
        for(Path root:externalSourceRoots) {
            if(canonical.startsWith(root)&&(matchingRoot==null||root.getNameCount()>matchingRoot.getNameCount()))
                matchingRoot=root;
        }
        return matchingRoot==null?null:matchingRoot.relativize(canonical).toString().replace('\\','/');
    }

    private static Path canonicalMissingCandidate(Path normalized) throws Exception {
        Path ancestor=normalized;
        while(ancestor!=null&&!Files.exists(ancestor,LinkOption.NOFOLLOW_LINKS))ancestor=ancestor.getParent();
        if(ancestor==null)throw new IllegalArgumentException("External source has no existing ancestor");
        Path canonicalAncestor=ancestor.toRealPath();
        return canonicalAncestor.resolve(ancestor.relativize(normalized)).normalize();
    }

    private static boolean canonicalPathStartsWith(Path path,Path root) {
        try { return path.toRealPath().startsWith(root.toRealPath()); }
        catch(Exception ignored) { return false; }
    }

    private String externalAlias(Path path) {
        String filename=path.getFileName()==null?"":path.getFileName().toString();
        int dot=filename.lastIndexOf('.');String extension=dot<0?"":filename.substring(dot).toLowerCase(Locale.ROOT);
        try { return "external/"+hex(MessageDigest.getInstance("SHA-256").digest(utf8(path.toAbsolutePath().normalize().toString())))+extension; }
        catch(Exception unavailable) { return "external/source"+extension; }
    }

    private String packageSourceReason(String logical,Path path) {
        if(!sourceBrowsingEnabled)return "source-disabled";
        if(sensitiveSourcePath(logical))return "sensitive-path";
        if(sourceGlobDenied(logical))return "forbidden";
        if(!textExtension(logical))return "unsupported-file-type";
        if("allowlist-only".equals(sourceBrowsingPolicy)&&!safeTextSources.contains(logical))return "not-allowlisted";
        if(!"safe-package-files".equals(sourceBrowsingPolicy)&&!"allowlist-only".equals(sourceBrowsingPolicy))return "forbidden";
        return null;
    }

    private boolean packageSourceAllowed(String logical,Path path) { return packageSourceReason(logical,path)==null; }

    private static boolean protectedRuntimeConfigPath(String logical) {
        if (logical == null) return false;
        for (String segment : logical.split("/"))
            if (segment.toLowerCase(Locale.ROOT).startsWith("att-server")) return true;
        return false;
    }

    private String sourceDisabledOrDenied(String logical) {
        if(!sourceBrowsingEnabled)return "source-disabled";
        if(sensitiveSourcePath(logical))return "sensitive-path";
        if(sourceGlobDenied(logical))return "forbidden";
        if("allowlist-only".equals(sourceBrowsingPolicy)&&!safeTextSources.contains(logical))return "not-allowlisted";
        return "forbidden";
    }

    private String textSourceReason(Resource resource,Path path) {
        if(!sourceBrowsingEnabled)return "source-disabled";
        if(resource.textSourceExternal) {
            ExternalSourceCheck check=externalSourceCheck(path);
            return check.allowed?null:check.reason;
        }
        try {
            String logical=resource.textSourceLogicalPath==null?resources.fromInternalPath(path,PackageResourceResolver.Kind.FILE).logicalName():resource.textSourceLogicalPath;
            String reason=packageSourceReason(logical,path);
            if(reason!=null)return reason;
            if(!Files.exists(path,LinkOption.NOFOLLOW_LINKS))return "missing";
            if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))return "forbidden";
            if(Files.size(path)>maxSourceBytes)return "size-limit";
            if(!isUtf8Text(path))return "binary-file";
            return null;
        } catch(Exception denied) { return "out-of-root"; }
    }

    private static final class ExternalSourceCheck {
        final Path canonicalPath;final boolean allowed;final String reason;
        ExternalSourceCheck(Path canonicalPath,boolean allowed,String reason){this.canonicalPath=canonicalPath;this.allowed=allowed;this.reason=reason;}
    }

    private static boolean textExtension(String path) {
        String value = path.toLowerCase(Locale.ROOT);
        return value.endsWith(".sh") || value.endsWith(".bash") || value.endsWith(".py")
                || value.endsWith(".js") || value.endsWith(".ts") || value.endsWith(".sql")
                || value.endsWith(".yaml") || value.endsWith(".yml") || value.endsWith(".json") || value.endsWith(".xml")
                || value.endsWith(".groovy") || value.endsWith(".rb") || value.endsWith(".pl")
                || value.endsWith(".ps1") || value.endsWith(".bat") || value.endsWith(".cmd")
                || value.endsWith(".txt") || value.endsWith(".csv") || value.endsWith(".properties")
                || value.endsWith(".xsd") || value.endsWith(".wsdl") || value.endsWith(".html")
                || value.endsWith(".graphql") || value.endsWith(".gql");
    }

    private Map<String, Object> referenceOf(Resource resource) {
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("type", resource.type);
        result.put("resourceId", resource.resourceId);
        result.put("logicalId", scrub(resource.logicalId));
        result.put("name", scrub(resource.name));
        return result;
    }

    private Map<String, Object> safeMap(Map<?, ?> source) {
        Set<String> allowed = new HashSet<String>(java.util.Arrays.asList(
                "schemaVersion", "id", "name", "description", "actions", "parameters", "params", "inputs",
                "outputs", "variables", "environment", "timeoutMs", "timeoutSec", "retry", "retryOn", "assert",
                "assertions", "expected", "expect", "flow", "tool", "type", "use", "call", "when", "condition",
                "if", "foreach", "report", "config", "caseId", "groupId", "workbookId", "tags", "template",
                "stage", "stages", "executionKind", "toolId", "logicalId", "arguments", "required", "enum",
                "multiValue", "value", "default", "format", "properties", "items", "schema", "additionalProperties",
                "title", "version"));
        Object value = safeProjection(source, null, allowed);
        if (value instanceof Map) {
            @SuppressWarnings("unchecked") Map<String, Object> result = (Map<String, Object>) value;
            return result;
        }
        return new LinkedHashMap<String, Object>();
    }

    /** Recursively keep descriptor structure while excluding arbitrary authored scalar payloads. */
    private Object safeProjection(Object value, String key, Set<String> allowed) {
        if (key != null && (sensitiveKey(key) || redactionEnabled && personalField(key) || configuredSensitiveField(key))) return "[REDACTED]";
        if (key != null && redactionEnabled && freeFormKey(key)) return "[HIDDEN]";
        if (value instanceof Map) {
            Map<String, Object> result = new LinkedHashMap<String, Object>();
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                String name = String.valueOf(entry.getKey());
                Object child = entry.getValue();
                if (allowed.contains(name) || sensitiveKey(name) || freeFormKey(name)) {
                    result.put(name, safeProjection(child, name, allowed));
                } else if (child instanceof Map || child instanceof Iterable) {
                    Object projected = safeProjection(child, name, allowed);
                    if (projected instanceof Map && !((Map<?, ?>) projected).isEmpty()) result.put(name, projected);
                    else if (projected instanceof Iterable && ((Iterable<?>) projected).iterator().hasNext()) result.put(name, projected);
                }
            }
            return result;
        }
        if (value instanceof Iterable) {
            List<Object> result = new ArrayList<Object>();
            for (Object item : (Iterable<?>) value) {
                Object projected = safeProjection(item, null, allowed);
                if (projected instanceof Map && ((Map<?, ?>) projected).isEmpty()) continue;
                if (projected != null) result.add(projected);
            }
            return result;
        }
        if (value instanceof String) return key != null && allowed.contains(key) ? scrub((String) value) : null;
        return key != null && allowed.contains(key) ? value : null;
    }

    private static boolean freeFormKey(String key) {
        String normalized = key.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        return normalized.equals("description") || normalized.equals("message") || normalized.equals("note")
                || normalized.equals("text") || normalized.equals("body") || normalized.equals("payload")
                || normalized.equals("command") || normalized.equals("script") || normalized.equals("value")
                || normalized.equals("default") || normalized.equals("expected") || normalized.equals("expect")
                || normalized.equals("values") || normalized.equals("casedata") || normalized.equals("outputs")
                || normalized.equals("call") || normalized.equals("expression") || normalized.equals("assert")
                || normalized.equals("actual") || normalized.equals("when") || normalized.equals("condition")
                || normalized.equals("if") || normalized.equals("runwhen");
    }

    private boolean sourceAllowed(Resource resource) {
        try {
            if (!sourceBrowsingEnabled || resource == null || resource.yamlSource == null) return false;
            if (!("template".equals(resource.type) || "flow".equals(resource.type) || "tool".equals(resource.type))) return false;
            PackageResourceResolver.PackageResource resolved = resources.fromInternalPath(resource.yamlSource, PackageResourceResolver.Kind.FILE);
            String logical = resolved.logicalName();
            String lower = logical.toLowerCase(Locale.ROOT);
            boolean packageTool = "tool".equals(resource.type) && (lower.matches("tools/[^/]+\\.yaml")
                    || lower.matches("tools/[^/]+/[^/]+\\.yaml"));
            if (!packageTool && !(lower.endsWith("/template.yaml") || lower.endsWith("/flow.yaml"))) return false;
            if (deniedSourcePath(logical)) return false;
            if (!packageSourceAllowed(logical,resolved.canonicalPath())) return false;
            long size = Files.size(resolved.canonicalPath());
            return size <= maxSourceBytes && size > 0 && Files.isRegularFile(resolved.canonicalPath(), LinkOption.NOFOLLOW_LINKS)
                    && isUtf8Text(resolved.canonicalPath());
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean sourceAvailable(Resource resource) {
        if (resource == null) return false;
        if (resource.yamlSource != null) return sourceAllowed(resource);
        return resource.textSource != null && textSourceReason(resource,resource.textSource)==null;
    }

    private String sourceUnavailableReason(Resource resource) {
        if (resource != null && "tool".equals(resource.type) && resource.yamlSource == null
                && resource.textSource == null && resource.textSourceCandidate == null) return "no-standalone-source";
        if (!sourceBrowsingEnabled) return "source-disabled";
        if (resource != null && resource.textSource != null) return textSourceReason(resource,resource.textSource);
        if (resource != null && resource.textSourceCandidate != null) return textSourceUnavailableReason(resource);
        if (resource == null || resource.yamlSource == null)
            return resource != null && "case".equals(resource.type) ? "visibility-policy" : "source-unavailable";
        try {
            if (!Files.exists(resource.yamlSource, LinkOption.NOFOLLOW_LINKS)) return "missing";
            String logical = resources.fromInternalPath(resource.yamlSource, PackageResourceResolver.Kind.FILE).logicalName();
            if (sensitiveSourcePath(logical)) return "sensitive-path";
            if (!("template".equals(resource.type) || "flow".equals(resource.type) || "tool".equals(resource.type))) return "visibility-policy";
            if (!packageSourceAllowed(logical,resource.yamlSource)) return sourceDisabledOrDenied(logical);
            if (Files.size(resource.yamlSource) > maxSourceBytes) return "size-limit";
            if (!Files.isRegularFile(resource.yamlSource, LinkOption.NOFOLLOW_LINKS)) return "forbidden";
            if (!isUtf8Text(resource.yamlSource)) return "binary-file";
            if (!sourceAllowed(resource)) return "source-unavailable";
        } catch (Exception ignored) { return "path-denied"; }
        return "source-unavailable";
    }

    private String textSourceUnavailableReason(Resource resource) {
        if (!sourceBrowsingEnabled) return "source-disabled";
        if(resource.textSourceCandidateExternal)return externalSourceCheck(resource.textSourceCandidate).reason;
        if(resource.textSourceCandidateReason!=null)return resource.textSourceCandidateReason;
        try {
            if (!Files.exists(resource.textSourceCandidate, LinkOption.NOFOLLOW_LINKS)) return "missing";
            String logical = resource.textSourceCandidateLogicalPath==null
                    ? resources.fromInternalPath(resource.textSourceCandidate, PackageResourceResolver.Kind.FILE).logicalName()
                    : resource.textSourceCandidateLogicalPath;
            String policy=packageSourceReason(logical,resource.textSourceCandidate);if(policy!=null)return policy;
            if (Files.size(resource.textSourceCandidate) > maxSourceBytes) return "size-limit";
            if (!Files.isRegularFile(resource.textSourceCandidate, LinkOption.NOFOLLOW_LINKS)) return "forbidden";
            if (!isUtf8Text(resource.textSourceCandidate)) return "binary-file";
            return "forbidden";
        } catch (Exception ignored) { return "out-of-root"; }
    }

    private boolean deniedSourcePath(String logical) {
        return sensitiveSourcePath(logical)||sourceGlobDenied(logical);
    }

    private boolean sensitiveSourcePath(String logical) {
        String lower = logical.toLowerCase(Locale.ROOT);
        String base = lower.substring(lower.lastIndexOf('/') + 1);
        return base.startsWith(".env") || base.contains("secret")
                || base.contains("credential") || base.contains("password") || base.contains("token")
                || base.endsWith(".pem") || base.endsWith(".key") || base.endsWith(".p12")
                || base.endsWith(".pfx") || base.endsWith(".jks") || base.endsWith(".keystore");
    }

    private boolean sourceGlobDenied(String logical) {
        String lower = logical.toLowerCase(Locale.ROOT);
        for (String glob : sourceDenyGlobs) if (matchesPathGlob(glob, lower)) return true;
        return false;
    }

    private static boolean matchesPathGlob(String glob, String path) {
        StringBuilder regex = new StringBuilder("^");
        for (int i = 0; i < glob.length(); i++) {
            char c = Character.toLowerCase(glob.charAt(i));
            if (c == '*') {
                boolean recursive = i + 1 < glob.length() && glob.charAt(i + 1) == '*';
                if (recursive) {
                    i++;
                    if (i + 1 < glob.length() && glob.charAt(i + 1) == '/') { regex.append("(?:.*/)?"); i++; }
                    else regex.append(".*");
                }
                else regex.append("[^/]*");
            } else if (c == '?') regex.append("[^/]");
            else {
                if (".(){}+$^|[]\\".indexOf(c) >= 0) regex.append('\\');
                regex.append(c);
            }
        }
        return path.matches(regex.append('$').toString());
    }

    private Object sourceYamlProjection(Object value, String path) {
        return sourceYamlProjection(value,path,null);
    }

    private Object sourceYamlProjection(Object value, String path, String sourceLogicalPath) {
        if (value instanceof Map) {
            Map<String, Object> result = new LinkedHashMap<String, Object>();
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                String key = String.valueOf(entry.getKey());
                String childPath = path.isEmpty() ? key : path + "." + key;
                if (sensitiveKey(key) || redactionEnabled && (personalField(key) || protectedSshConnectionField(childPath)) || configuredSensitivePath(childPath) || configuredSensitiveField(key)
                        || redactionEnabled && (freeFormKey(key) || isSensitivePath(childPath))) result.put(key, "[REDACTED]");
                else result.put(key, sourceYamlProjection(entry.getValue(), childPath,sourceLogicalPath));
            }
            return result;
        }
        if (value instanceof Iterable) {
            List<Object> result = new ArrayList<Object>(); int i = 0;
            for (Object item : (Iterable<?>) value) result.add(sourceYamlProjection(item, path + "[" + i++ + "]",sourceLogicalPath));
            return result;
        }
        if (value instanceof String) return sourceLogicalPath==null?scrub((String)value):scrubSourceText((String)value,sourceLogicalPath);
        return value;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> sourceYamlMap(Map<?, ?> source) {
        return (Map<String, Object>) sourceYamlProjection(source, "");
    }

    @SuppressWarnings("unchecked")
    private Map<String,Object> sourceYamlMap(Map<?,?> source,String sourceLogicalPath) {
        return (Map<String,Object>)sourceYamlProjection(source,"",sourceLogicalPath);
    }

    private boolean configuredSensitivePath(String path) {
        if (!redactionEnabled) return false;
        String lower = path.toLowerCase(Locale.ROOT);
        for (String configured : sensitivePaths) {
            String candidate = configured.toLowerCase(Locale.ROOT);
            if (candidate.equals(lower) || candidate.indexOf('*') >= 0 && matchesPathGlob(candidate, lower)) return true;
        }
        return false;
    }

    private boolean configuredSensitiveField(String key) {
        if (!redactionEnabled) return false;
        for (String expression : sensitiveFieldPatterns) {
            try { if (java.util.regex.Pattern.compile(expression, java.util.regex.Pattern.CASE_INSENSITIVE).matcher(key).matches()) return true; }
            catch (RuntimeException ignored) { /* configuration validation rejects invalid expressions */ }
        }
        return false;
    }

    private Object sanitize(Object value, String key) {
        if (key != null && (sensitiveKey(key) || redactionEnabled && personalField(key))) return "[REDACTED]";
        if (value instanceof Map) {
            Map<String, Object> result = new LinkedHashMap<String, Object>();
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                String name = String.valueOf(entry.getKey());
                result.put(name, sanitize(entry.getValue(), name));
            }
            return result;
        }
        if (value instanceof Iterable) {
            List<Object> result = new ArrayList<Object>();
            for (Object item : (Iterable<?>) value) result.add(sanitize(item, null));
            return result;
        }
        if (value instanceof String) return scrub((String) value);
        return value;
    }

    private static boolean sensitiveKey(String key) {
        return att.security.SecretProtection.sensitiveName(key);
    }

    private static boolean personalField(String key) {
        return key.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "").matches("username|email|phone|address|ssn|nationalid|passport|dateofbirth|birthdate|creditcard|cardnumber|cvv|iban|routingnumber");
    }

    private static boolean protectedSshConnectionField(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        int section = lower.lastIndexOf("sshhelpers.");
        if (section < 0) return false;
        String[] parts = lower.substring(section + "sshhelpers.".length()).split("\\.");
        if (parts.length < 2) return false;
        String field = parts[parts.length - 1];
        return "host".equals(field) || "hostname".equals(field) || "port".equals(field) || "user".equals(field);
    }

    private static boolean isSensitivePath(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".url") || lower.endsWith(".baseurl") || lower.endsWith(".headers")
                || lower.endsWith(".host") || lower.endsWith(".hostname") || lower.endsWith(".port")
                || lower.endsWith(".endpoint") || lower.endsWith(".queuemanager") || lower.endsWith(".channel")
                || lower.endsWith(".requestqueue") || lower.endsWith(".replyqueue");
    }

    private String scrub(String value) {
        if (value == null) return null;
        return att.core.PathPresentation.displayDiagnosticText(scrubSensitiveValues(value), packageRoot);
    }

    private String scrubDescription(String value) {
        if (value == null) return null;
        String result = scrub(value);
        if (redactionEnabled) result = SOURCE_PII_VALUE.matcher(result).replaceAll("$1[REDACTED]");
        if (redactionEnabled) result = XML_PII.matcher(result).replaceAll("$1[REDACTED]$3");
        return redactionEnabled ? ACCOUNT_IDENTIFIER.matcher(result).replaceAll("$1[REDACTED]") : result;
    }

    private String scrubSensitiveValues(String value) {
        String result = value.replace(packageRoot.toString(), "[package]");
        result = att.security.SecretProtection.text(result).replace(att.security.SecretProtection.REDACTED, "[REDACTED]");
        return result;
    }

    private String scrubSourceText(String value, String logicalPath) {
        if (value == null) return null;
        String nativeExcelColumns=AuthoringSourceSupport.nativeExcelDataColumnsSource(logicalPath,value);
        String marker="ATT_NATIVE_EXCEL_DATA_COLUMNS_REDACTION_MARKER";
        while(value.contains(marker))marker+="_";
        String redactionInput=nativeExcelColumns==null?value
                :AuthoringSourceSupport.replaceNativeExcelDataColumns(logicalPath,value,marker);
        String result = sourcePathSafe(scrubSensitiveValues(redactionInput), safeFileExpressionTokens(value, logicalPath));
        if (redactionEnabled) result = SOURCE_PII_VALUE.matcher(result).replaceAll("$1[REDACTED]");
        if (redactionEnabled) result = XML_PII.matcher(result).replaceAll("$1[REDACTED]$3");
        if (logicalPath != null && logicalPath.toLowerCase(Locale.ROOT).endsWith(".csv")) result = scrubCsvPersonalData(result);
        if(nativeExcelColumns!=null) {
            nativeExcelColumns=sourcePathSafe(nativeExcelColumns,safeFileExpressionTokens(value,logicalPath));
            result=result.replace(marker,nativeExcelColumns);
        }
        return result;
    }

    private String scrubCsvPersonalData(String text) {
        List<List<int[]>> rows = new ArrayList<List<int[]>>();
        List<int[]> row = new ArrayList<int[]>();
        int start = 0; boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char value = text.charAt(i);
            if (value == '"') {
                if (quoted && i + 1 < text.length() && text.charAt(i + 1) == '"') { i++; continue; }
                quoted = !quoted;
            } else if (!quoted && (value == ',' || value == '\n' || value == '\r')) {
                row.add(new int[]{start, i});
                if (value != ',') {
                    rows.add(row); row = new ArrayList<int[]>();
                    if (value == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') i++;
                }
                start = i + 1;
            }
        }
        if (start < text.length() || !row.isEmpty()) { row.add(new int[]{start, text.length()}); rows.add(row); }
        if (rows.size() < 2 || rows.get(0).isEmpty()) return text;
        Set<Integer> protectedColumns = new LinkedHashSet<Integer>();
        List<int[]> header = rows.get(0);
        for (int column = 0; column < header.size(); column++)
            if (sensitiveKey(csvCell(text, header.get(column))) || redactionEnabled && personalField(csvCell(text, header.get(column)))) protectedColumns.add(Integer.valueOf(column));
        if (protectedColumns.isEmpty()) return text;
        StringBuilder safe = new StringBuilder(text);
        for (int record = rows.size() - 1; record >= 1; record--) {
            List<int[]> fields = rows.get(record);
            for (int column = header.size() - 1; column >= 0; column--) if (protectedColumns.contains(Integer.valueOf(column)) && column < fields.size()) {
                int[] span = fields.get(column);
                safe.replace(span[0], span[1], "\"[REDACTED]\"");
            }
        }
        return safe.toString();
    }

    private static String csvCell(String text, int[] span) {
        String value = text.substring(span[0], span[1]).trim();
        if (value.length() >= 2 && value.charAt(0) == '"' && value.charAt(value.length() - 1) == '"')
            value = value.substring(1, value.length() - 1).replace("\"\"", "\"");
        return value;
    }

    private String sourcePathSafe(String value) {
        return sourcePathSafe(value, Collections.<String>emptySet());
    }

    private String sourcePathSafe(String value, Set<String> preservedFileTokens) {
        String masked = value;
        List<String> restore = new ArrayList<String>();
        List<String> ordered = new ArrayList<String>(preservedFileTokens);
        Collections.sort(ordered, new Comparator<String>() {
            @Override public int compare(String left, String right) { return Integer.compare(right.length(), left.length()); }
        });
        for (String token : ordered) {
            if (token == null || token.isEmpty() || !masked.contains(token)) continue;
            String placeholder = "\u0001ATT_SAFE_FILE_TOKEN_" + restore.size() + "\u0002";
            masked = masked.replace(token, placeholder);
            restore.add(token);
        }
        Matcher matcher = XML_CLOSE_TAG.matcher(masked);
        StringBuffer xmlMasked = new StringBuffer();
        List<String> tags = new ArrayList<String>();
        while (matcher.find()) {
            String token = "\u0001ATT_XML_CLOSE_" + tags.size() + "\u0002";
            tags.add(matcher.group());
            matcher.appendReplacement(xmlMasked, Matcher.quoteReplacement(token));
        }
        matcher.appendTail(xmlMasked);
        String result = att.core.PathPresentation.displayDiagnosticText(xmlMasked.toString(), packageRoot);
        for (int i = 0; i < tags.size(); i++) result = result.replace("\u0001ATT_XML_CLOSE_" + i + "\u0002", tags.get(i));
        for (int i = 0; i < restore.size(); i++) result = result.replace("\u0001ATT_SAFE_FILE_TOKEN_" + i + "\u0002", restore.get(i));
        return result;
    }

    private static String dumpYaml(Object value) {
        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        options.setPrettyFlow(true);
        options.setWidth(120);
        return new Yaml(options).dump(value);
    }

    private static Map<String, Object> yamlMap(Path file) throws Exception {
        Object loaded = loadYaml(file, 1024 * 1024);
        return yamlMapping(loaded);
    }

    private static Map<String,Object> yamlMapping(Object loaded) {
        if (!(loaded instanceof Map)) throw new IllegalArgumentException("Resource YAML must be a mapping");
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        for (Map.Entry<?, ?> entry : ((Map<?, ?>) loaded).entrySet())
            result.put(String.valueOf(entry.getKey()), entry.getValue());
        return result;
    }

    private static Object loadYaml(Path file,int byteLimit) throws Exception {
        byte[] bytes=readBounded(file,byteLimit);
        return parseYaml(decodeUtf8(bytes));
    }

    private static Object parseYaml(String source) throws Exception {
        long started = System.nanoTime();
        try { return YamlSupport.parser().load(new StringReader(source)); }
        finally { InspectionMetrics.JVM.record(YAML_PARSE, System.nanoTime() - started); }
    }

    private static byte[] readBounded(Path file,int byteLimit) throws Exception {
        ByteArrayOutputStream output=new ByteArrayOutputStream(Math.min(byteLimit,8192));
        try(InputStream input=Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer=new byte[8192];int count,total=0;
            while((count=input.read(buffer))!=-1) {
                InspectionMetrics.JVM.add(READ_BYTES,count);
                total+=count;if(total>byteLimit)throw new ResponseTooLargeException();
                output.write(buffer,0,count);
            }
        }
        return output.toByteArray();
    }

    private boolean isUtf8Text(Path file) {
        try { return decodeUtf8(readBounded(file,maxSourceBytes)).indexOf('\0') < 0; }
        catch (Exception invalidOrOversized) { return false; }
    }

    private Path sidecar(Path workbook) {
        String name = workbook.getFileName().toString().replaceFirst("(?i)\\.xlsx$", ".yaml");
        return workbook.resolveSibling(name);
    }

    private String digestFiles(Set<Path> files, Map<String, Path> debugSidecars,
                               Map<String, Path> quickLoadPolicies,att.config.PackageConfig manifest) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        digest.update(utf8("ATT_ENGINE=" + att.Version.PRODUCT + ":" + att.Version.GIT_COMMIT));
        digest.update((byte) 0);
        digest.update(utf8("ATT_SCHEMA_REGISTRY=" + att.validation.SchemaFiles.registryDigest()));
        digest.update((byte) 0);
        digest.update(utf8("ATT_PACKAGE_MANIFEST=" + manifest.present() + ":" + manifest.digest()));
        digest.update((byte) 0);
        FrameworkConfig effectiveConfig = new FrameworkConfigLoader().loadDiscovery(resolveConfigFile(), runtimeConfigRoot, packageRoot, environment);
        digest.update(utf8("ATT_EFFECTIVE_CONFIG=" + effectiveConfig.effectiveConfiguration().identity()));
        digest.update((byte) 0);
        digest.update(utf8("ATT_ENVIRONMENT=" + effectiveConfig.environment()));
        digest.update((byte) 0);
        List<Path> ordered = new ArrayList<Path>(files);
        Collections.sort(ordered);
        long total = 0;
        byte[] buffer = new byte[8192];
        for (Path file : ordered) {
            PackageResourceResolver.PackageResource resource = resolveInternal(file, PackageResourceResolver.Kind.FILE);
            byte[] name = utf8(resource.logicalName());
            digest.update(name);
            digest.update((byte) 0);
            try (InputStream input = Files.newInputStream(resource.canonicalPath())) {
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    InspectionMetrics.JVM.add(READ_BYTES,read);
                    total += read;
                    if (total > MAX_REVISION_BYTES) throw new ResourceLimitException("resourceInspector.maxRevisionBytes", MAX_REVISION_BYTES, total);
                    digest.update(buffer, 0, read);
                }
            }
            digest.update((byte) 0xff);
        }
        for (Map.Entry<String, Path> sidecar : debugSidecars.entrySet()) {
            digest.update(utf8("debug-sidecar"));
            digest.update((byte) 0);
            digest.update(utf8(sidecar.getKey()));
            digest.update((byte) 0);
            digest.update((byte) (sidecar.getValue() == null ? 0 : 1));
            digest.update((byte) 0xff);
        }
        for (Map.Entry<String, Path> policy : quickLoadPolicies.entrySet()) {
            digest.update(utf8("quick-load-policy"));
            digest.update((byte) 0);
            digest.update(utf8(policy.getKey()));
            digest.update((byte) 0);
            digest.update((byte) (policy.getValue() == null ? 0 : 1));
            digest.update((byte) 0xff);
        }
        return hex(digest.digest());
    }

    private String validationSourceRevision(Index index,att.config.PackageConfig manifest) {
        try {
            Set<Path> sources=new TreeSet<Path>();
            Set<String> logicalPaths=new TreeSet<String>();
            for(List<Path> layer:manifest.descriptorLayers())for(Path authored:layer) {
                String logical=packageRoot.relativize(authored.toAbsolutePath().normalize()).toString().replace('\\','/');
                if(!logicalPaths.add(logical))continue;
                if(logicalPaths.size()>MAX_VALIDATION_SOURCE_FILES)return null;
                Path candidate=resources.internalCandidate(authored);
                rejectSymlinkComponents(candidate);
                if(!Files.isRegularFile(candidate,LinkOption.NOFOLLOW_LINKS))return null;
                Path canonical=candidate.toRealPath();
                if(!canonical.startsWith(packageRoot))return null;
                sources.add(canonical);
            }
            MessageDigest digest=MessageDigest.getInstance("SHA-256");
            digest.update(utf8("ATT_VALIDATION_INDEX="+index.revisionDigest));digest.update((byte)0);
            digest.update(utf8("ATT_VALIDATION_MANIFEST="+manifest.digest()));digest.update((byte)0);
            long total=0;byte[] buffer=new byte[8192];Map<Path,FileStamp> stamps=new LinkedHashMap<Path,FileStamp>();
            for(Path source:sources) {
                String logical=packageRoot.relativize(source).toString().replace('\\','/');
                digest.update(utf8(logical));digest.update((byte)0);
                FileStamp before=fileStamp(source);
                try(InputStream input=Files.newInputStream(source,LinkOption.NOFOLLOW_LINKS)) {
                    int read;
                    while((read=input.read(buffer))!=-1) {
                        total+=read;if(total>MAX_REVISION_BYTES)return null;
                        digest.update(buffer,0,read);
                    }
                }
                FileStamp after=fileStamp(source);if(!before.equals(after))return null;stamps.put(source,after);
                digest.update((byte)0xff);
            }
            index.validationSourceFiles=Collections.unmodifiableSet(sources);
            index.validationSourceStamps=Collections.unmodifiableMap(stamps);
            return hex(digest.digest());
        } catch(Exception unavailable) {
            index.validationSourceFiles=Collections.emptySet();
            return null;
        }
    }

    private void rejectSymlinkComponents(Path path) throws Exception {
        Path canonicalRoot=packageRoot.toAbsolutePath().normalize();
        Path normalized=path.toAbsolutePath().normalize();
        if(!normalized.startsWith(canonicalRoot))throw new IllegalArgumentException("Validation source is outside the Package");
        Path cursor=canonicalRoot;
        for(Path part:canonicalRoot.relativize(normalized)) {
            cursor=cursor.resolve(part);
            if(Files.isSymbolicLink(cursor))throw new IllegalArgumentException("Validation source contains a symbolic link");
        }
    }

    /**
     * Authoring identity is calculated on explicit revision inspection. It uses the
     * canonical Package source closure shared with Change Set staging and publication,
     * including package-owned SUT Metrics YAML under load. package.yaml, central
     * Config and execution identity remain separate revision domains.
     */
    private String digestPackageFiles(Index index) throws Exception {
        // Shared with ChangeSet staging, candidate validation and publication.
        // The Environment-independent Package source domain is separate from the
        // Manifest, central Config and execution revision.
        return att.server.api.source.PackageSourceRevision.digest(packageRoot);
    }

    private void indexQuickLoadPolicies(Index index) {
        try {
            Path loadRoot=optionalPackageDirectory(packageRoot.resolve("load").normalize(), "load");
            if(loadRoot!=null) {
                try(Stream<Path> paths=Files.walk(loadRoot,32)) {
                    paths.filter(path->Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)&&!Files.isSymbolicLink(path))
                            .filter(path->{String name=path.getFileName().toString().toLowerCase(Locale.ROOT);return name.endsWith(".yaml")||name.endsWith(".yml");})
                            .limit(20001).forEach(path->{
                                try {index.files.add(resources.fromInternalPath(path,PackageResourceResolver.Kind.FILE).canonicalPath());}
                                catch(Exception ignored) { }
                            });
                }
            }
            att.load.LoadScenarioLoader.QuickLoadTemplateCatalog catalog = new att.load.LoadScenarioLoader(packageRoot).quickLoadTemplates();
            for (att.load.LoadScenarioLoader.QuickLoadTemplate template : catalog.items) {
                if (template.bundled) continue;
                PackageResourceResolver.PackageResource resource = resources.resolvePackageRelative(template.id, PackageResourceResolver.Kind.FILE);
                index.files.add(resource.canonicalPath());
                index.quickLoadPolicies.put(resource.logicalName(), resource.canonicalPath());
            }
        } catch (InvalidResourceRootException invalid) {
            throw invalid;
        } catch (Exception unavailable) {
            throw invalidResourceRoot("load");
        }
        for (String filename : new String[]{"load.visualuser.yaml", "load.arrivalrate.yaml"}) {
            String logicalName = "load/" + filename;
            if (!index.quickLoadPolicies.containsKey(logicalName)) index.quickLoadPolicies.put(logicalName, null);
        }
    }

    private void indexFile(Index index, Path file) throws Exception {
        PackageResourceResolver.PackageResource resource = resolveInternal(file, PackageResourceResolver.Kind.FILE);
        index.files.add(resource.canonicalPath());
    }

    private Path resolveConfigFile() throws Exception {
        Path selected = RuntimeConfigPath.resolve(configPath, packageRoot);
        return configResources.fromInternalPath(selected, PackageResourceResolver.Kind.FILE).canonicalPath();
    }

    /**
     * Resolves an optional Package inventory root without weakening containment checks.
     * A missing root is an empty inventory. Existing but unreadable, non-directory, or
     * escaping roots are configuration errors and must not look like a successful empty scan.
     */
    private Path optionalPackageDirectory(Path candidate, String field) {
        try {
            Path safe = resources.internalCandidate(candidate);
            if (PackageResourceResolver.readAttributesIfPresent(safe) == null) return null;
            PackageResourceResolver.PackageResource directory = resources.fromInternalPath(safe, PackageResourceResolver.Kind.DIRECTORY);
            if (!Files.isReadable(directory.canonicalPath())) throw invalidResourceRoot(field);
            return directory.canonicalPath();
        } catch (InvalidResourceRootException invalid) {
            throw invalid;
        } catch (Exception invalid) {
            throw invalidResourceRoot(field);
        }
    }

    private static InvalidResourceRootException invalidResourceRoot(String field) {
        return new InvalidResourceRootException(field);
    }

    private PackageResourceResolver.PackageResource resolveInternal(Path path, PackageResourceResolver.Kind kind) {
        Path absolute = path.toAbsolutePath().normalize();
        if (absolute.startsWith(packageRoot)) return resources.fromInternalPath(absolute, kind);
        if (absolute.startsWith(runtimeConfigRoot.resolve("config"))) return configResources.fromInternalPath(absolute, kind);
        throw new IllegalArgumentException("ATT resource is outside the selected Package and shared config roots");
    }

    private void indexRuntimeConfigFiles(Index index) throws Exception {
        Path configDirectory = runtimeConfigRoot.resolve("config");
        if (Files.isSymbolicLink(configDirectory) || !Files.isDirectory(configDirectory, LinkOption.NOFOLLOW_LINKS))
            throw new IllegalArgumentException("Shared runtime config directory is unavailable");
        int count = 0;
        long bytes = 0;
        try (java.util.stream.Stream<Path> paths = Files.walk(configDirectory, 12)) {
            for (Path candidate : (Iterable<Path>) paths::iterator) {
                if (candidate.equals(configDirectory) || Files.isSymbolicLink(candidate) || protectedRuntimeConfigPath(
                        runtimeConfigRoot.relativize(candidate).toString().replace('\\', '/'))) continue;
                if (++count > MAX_CONFIG_TREE_ENTRIES) throw new ResourceLimitException("resourceInspector.maxConfigTreeEntries", MAX_CONFIG_TREE_ENTRIES, count);
                if (!Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) continue;
                bytes += Files.size(candidate);
                if (bytes > MAX_CONFIG_TREE_BYTES) throw new ResourceLimitException("resourceInspector.maxConfigTreeBytes", MAX_CONFIG_TREE_BYTES, bytes);
                Path canonical=configResources.fromInternalPath(candidate, PackageResourceResolver.Kind.FILE).canonicalPath();
                index.files.add(canonical);
                index.sharedConfigFiles.add(canonical);
            }
        }
    }

    private void indexFileIfPackage(Index index, Path file) {
        try { indexFile(index, file); } catch (Exception ignored) { }
    }

    private List<String> toolCalls(String call) {
        if (call == null) return Collections.emptyList();
        Matcher matcher = TOOL_CALL.matcher(call);
        List<String> result = new ArrayList<String>();
        while (matcher.find()) {
            String name = matcher.group(1);
            if (!BUILTIN_CALLS.contains(name)) result.add(name);
        }
        return result;
    }

    private Map<String, Object> diagnostic(String code, String message) {
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("code", code);
        result.put("summary", scrub(message));
        return result;
    }

    private String resourceId(String type, String logicalId) {
        String key = type + "\n" + logicalId;
        return type + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(utf8(key));
    }

    private static String alias(String type, String logicalId) {
        return type + "|" + (logicalId == null ? "" : logicalId.trim());
    }

    private static boolean supportedType(String value) {
        return "case".equals(value) || "template".equals(value) || "flow".equals(value) || "tool".equals(value);
    }

    private static String stringValue(Object value) { return value == null ? "" : String.valueOf(value); }
    private static int positive(int value, int fallback, String field) {
        if (value == 0) return fallback;
        if (value < 0) throw new IllegalArgumentException(field + " must be positive");
        return value;
    }
    private static byte[] utf8(String value) { return value.getBytes(StandardCharsets.UTF_8); }
    private static String decodeUtf8(byte[] bytes) throws CharacterCodingException {
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString();
    }
    private static boolean whitespaceOnly(String value) {
        for (int offset = 0; offset < value.length();) {
            int codePoint = value.codePointAt(offset);
            if (!Character.isWhitespace(codePoint)) return false;
            offset += Character.charCount(codePoint);
        }
        return true;
    }
    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) result.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        return result.toString();
    }
    private static boolean deepEquals(Object left, Object right) { return left == null ? right == null : left.equals(right); }

    /**
     * Watches package metadata so a long-lived inspection Worker can reuse its parsed index.
     * Any create, edit, deletion, or watcher overflow invalidates the snapshot conservatively.
     */
    private static final class PackageWatch implements AutoCloseable {
        private static final int MAX_WATCHED_DIRECTORIES = 20000;
        private final Path root;
        private final Set<Path> allowedRoots = new TreeSet<Path>();
        private final WatchService service;
        private final Map<WatchKey, Path> directories = new HashMap<WatchKey, Path>();
        private final Set<Path> watchedDirectories = new HashSet<Path>();
        private final AtomicLong version = new AtomicLong();
        private final Thread thread;
        private volatile boolean closed;

        PackageWatch(Path root, WatchRoots roots) throws Exception {
            this.root = root.toRealPath();
            allowedRoots.add(this.root);
            this.service = FileSystems.getDefault().newWatchService();
            try {
                for (Path candidate : roots.recursive) {
                    if (candidate == null || Files.isSymbolicLink(candidate)) continue;
                    Path canonical=candidate.toRealPath();
                    if (Files.isDirectory(canonical, LinkOption.NOFOLLOW_LINKS)) {
                        allowedRoots.add(canonical);
                        registerTree(canonical);
                    } else if (canonical.getParent() != null && isAllowed(canonical.getParent())) {
                        registerTree(canonical.getParent());
                    }
                }
                for (Path candidate : roots.direct) registerDirectory(candidate);
            } catch (Exception failure) {
                try { service.close(); } catch (Exception ignored) { }
                throw failure;
            }
            this.thread = new Thread(new Runnable() {
                @Override public void run() { watchLoop(); }
            }, "att-package-inspection-watch");
            this.thread.setDaemon(true);
            this.thread.start();
        }

        synchronized long version() {
            drainPendingEvents();
            return version.get();
        }

        private void invalidate(boolean overflow) {
            version.incrementAndGet();
            InspectionMetrics.JVM.add(overflow ? WATCH_OVERFLOW : INVALIDATION, 1);
        }

        private void watchLoop() {
            while (!closed) {
                try {
                    WatchKey key = service.take();
                    synchronized (this) { process(key); }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Exception ignored) {
                    invalidate(false);
                }
            }
        }

        private void drainPendingEvents() {
            WatchKey key;
            while ((key = service.poll()) != null) process(key);
        }

        private void process(WatchKey key) {
            Path directory = directories.get(key);
            if (directory == null) {
                key.cancel();
                invalidate(false);
                return;
            }
            for (WatchEvent<?> event : key.pollEvents()) {
                if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                    invalidate(true);
                    continue;
                }
                Object context = event.context();
                if (context instanceof Path && event.kind() == StandardWatchEventKinds.ENTRY_CREATE) {
                    Path child = directory.resolve((Path) context);
                    if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS) && isAllowed(child)) {
                        try { registerTree(child); }
                        catch (Exception ignored) { /* the create event still invalidates the old snapshot */ }
                    }
                }
                invalidate(false);
            }
            if (!key.reset()) {
                directories.remove(key);
                if (directory != null) watchedDirectories.remove(directory);
                invalidate(false);
            }
        }

        private synchronized void registerTree(Path start) throws Exception {
            if (!isAllowed(start) || Files.isSymbolicLink(start)) return;
            Files.walkFileTree(start, new SimpleFileVisitor<Path>() {
                @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes)
                        throws java.io.IOException {
                    if (Files.isSymbolicLink(directory) || watchedDirectories.contains(directory)) return FileVisitResult.SKIP_SUBTREE;
                    if (directories.size() >= MAX_WATCHED_DIRECTORIES) throw new java.io.IOException("Package has too many directories to watch");
                    WatchKey key = directory.register(service,
                            StandardWatchEventKinds.ENTRY_CREATE,
                            StandardWatchEventKinds.ENTRY_MODIFY,
                            StandardWatchEventKinds.ENTRY_DELETE);
                    directories.put(key, directory);
                    watchedDirectories.add(directory);
                    return FileVisitResult.CONTINUE;
                }
            });
        }

        synchronized void registerFileParents(Collection<Path> files) throws Exception {
            for (Path file : files) {
                Path parent = file.getParent();
                if (parent == null || !isAllowed(parent)) continue;
                while(parent!=null&&!Files.isDirectory(parent,LinkOption.NOFOLLOW_LINKS))parent=parent.getParent();
                if(parent==null||!isAllowed(parent)||Files.isSymbolicLink(parent))continue;
                registerDirectory(parent);
            }
        }

        synchronized Map<Path,FileStamp> directoryStamps() {
            Set<Path> snapshot = new TreeSet<Path>(watchedDirectories);
            // The package root may not otherwise be watched, but its metadata detects
            // package.yaml changes and new top-level inventory roots without walking it.
            snapshot.add(root);
            return PackageResourceInspector.directoryStamps(snapshot);
        }

        private void registerDirectory(Path directory) throws Exception {
            if (!isAllowed(directory) || Files.isSymbolicLink(directory)
                    || watchedDirectories.contains(directory) || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return;
            if (directories.size() >= MAX_WATCHED_DIRECTORIES) throw new java.io.IOException("Package has too many directories to watch");
            WatchKey key = directory.register(service,
                    StandardWatchEventKinds.ENTRY_CREATE,
                    StandardWatchEventKinds.ENTRY_MODIFY,
                    StandardWatchEventKinds.ENTRY_DELETE);
            directories.put(key, directory);
            watchedDirectories.add(directory);
        }

        private boolean isAllowed(Path path) {
            for(Path allowed:allowedRoots)if(path.startsWith(allowed))return true;
            return false;
        }

        @Override public void close() {
            closed = true;
            try { service.close(); } catch (Exception ignored) { }
            thread.interrupt();
            synchronized (this) { directories.clear(); watchedDirectories.clear(); }
        }
    }

    private static final class WatchRoots {
        final Set<Path> recursive = new TreeSet<Path>();
        final Set<Path> direct = new TreeSet<Path>();
    }

    private static final class Index {
        final Map<String, List<EnvironmentRequirement>> helperRequirements = new HashMap<String, List<EnvironmentRequirement>>();
        String environment;
        final Map<String, Resource> byId = new LinkedHashMap<String, Resource>();
        final Map<String, Resource> templateAliases = new HashMap<String, Resource>();
        final Map<String, Resource> flowAliases = new HashMap<String, Resource>();
        final Map<String, Resource> toolAliases = new HashMap<String, Resource>();
        final List<Resource> ordered = new ArrayList<Resource>();
        final List<Map<String, Object>> diagnostics = new ArrayList<Map<String, Object>>();
        final Set<Path> files = new TreeSet<Path>();
        final Set<Path> sharedConfigFiles=new TreeSet<Path>();
        Map<Path,FileStamp> sharedConfigStamps=Collections.emptyMap();
        boolean sharedConfigStable;
        boolean validationConfigStable;
        boolean validationSourceRevisionComputed;
        Set<Path> validationSourceFiles=Collections.emptySet();
        Map<Path,FileStamp> validationSourceStamps=Collections.emptyMap();
        final Map<String, Path> debugSidecars = new TreeMap<String, Path>();
        final Map<String, Path> quickLoadPolicies = new TreeMap<String, Path>();
        String revisionDigest,validationSourceRevisionDigest,packageManifestDigest;
        FileStamp configStamp;
        Map<Path,FileStamp> sourceFileStamps = Collections.emptyMap();
        Map<Path,FileStamp> watchedDirectoryStamps = Collections.emptyMap();
        boolean cacheSnapshotSupported = true;
        boolean cacheSnapshotStable = true;
        boolean prewarmCompatible;
        volatile FileIndexSnapshot packageFileIndex;

        void add(Resource resource) {
            Resource prior = byId.put(resource.resourceId, resource);
            if (prior != null) throw new IllegalArgumentException("Duplicate logical resource identity");
            ordered.add(resource);
        }

        Resource resolve(String type, String logicalId) {
            String key = alias(type, logicalId);
            if ("template".equals(type)) return templateAliases.get(key);
            if ("flow".equals(type)) return flowAliases.get(key);
            if ("tool".equals(type)) return toolAliases.get(key);
            return null;
        }
    }

    private static final class FileStamp {
        final long size;
        final FileTime modified;
        final Object fileKey;
        FileStamp(long size,FileTime modified,Object fileKey) { this.size=size;this.modified=modified;this.fileKey=fileKey; }
        @Override public boolean equals(Object value) {
            if(!(value instanceof FileStamp))return false;
            FileStamp other=(FileStamp)value;
            return size==other.size&&modified.equals(other.modified)&&java.util.Objects.equals(fileKey,other.fileKey);
        }
        @Override public int hashCode() { return java.util.Objects.hash(size,modified,fileKey); }
    }

    private static final class Resource {
        final String type;
        final String resourceId;
        final String logicalId;
        String name = "";
        String description = "";
        String state = "ready";
        String sourceKind;
        Path yamlSource;
        Path yamlSourceAuthoredPath;
        Path textSource;
        Path textSourceCandidate;
        String textSourceLogicalPath;
        String textSourceCandidateLogicalPath;
        String textSourceCandidateReason;
        boolean textSourceExternal;
        boolean textSourceCandidateExternal;
        Path workbookSource;
        Map<String, Object> definition = new LinkedHashMap<String, Object>();
        final Map<String, Object> provenance = new LinkedHashMap<String, Object>();
        final List<String> tags = new ArrayList<String>();
        final List<Relation> relations = new ArrayList<Relation>();
        List<Map<String, Object>> references = new ArrayList<Map<String, Object>>();
        final List<Map<String, Object>> backReferences = new ArrayList<Map<String, Object>>();
        int backReferenceCount;
        final List<Map<String, Object>> diagnostics = new ArrayList<Map<String, Object>>();
        final List<Map<String, Object>> fileDependencies = new ArrayList<Map<String, Object>>();
        boolean fileDependenciesTruncated;

        Resource(String type, String resourceId, String logicalId) {
            this.type = type; this.resourceId = resourceId; this.logicalId = logicalId;
        }

        boolean matches(String query) {
            if (contains(resourceId, query) || contains(logicalId, query) || contains(name, query) || contains(description, query)) return true;
            for (String tag : tags) if (contains(tag, query)) return true;
            return false;
        }

        private static boolean contains(String value, String query) {
            return value != null && value.toLowerCase(Locale.ROOT).contains(query);
        }
    }

    private static final class SourceFileReference {
        final String id, logicalPath;
        final Path path,authoredPath;
        SourceFileReference(String id, String logicalPath, Path path,Path authoredPath) {
            this.id = id; this.logicalPath = logicalPath; this.path = path;this.authoredPath=authoredPath;
        }
    }

    private static final class SourceFileReferences {
        final List<Map<String, Object>> items;
        final boolean truncated, unavailable;
        SourceFileReferences(List<Map<String, Object>> items, boolean truncated, boolean unavailable) {
            this.items = items; this.truncated = truncated; this.unavailable = unavailable;
        }
    }

    private static final class SourceReferenceDiscovery {
        final Map<String, SourceFileReference> references = new LinkedHashMap<String, SourceFileReference>();
        boolean unavailable;
    }

    private static final class Relation {
        final String type;
        final String logicalId;
        final Map<String,Object> callSite;
        Relation(String type, String logicalId) { this(type,logicalId,null); }
        Relation(String type, String logicalId, Map<String,Object> callSite) { this.type = type; this.logicalId = logicalId; this.callSite=callSite; }
    }

    public static final class ResourceNotFoundException extends RuntimeException { }

    /** Safe, typed failure for an optional root that exists but cannot be inspected securely. */
    public static final class InvalidResourceRootException extends IllegalArgumentException {
        private final String field;
        private InvalidResourceRootException(String field) {
            super("A configured Package resource root is invalid or unavailable");
            this.field = field;
        }
        public String field() { return field; }
    }
    public static final class ResourceLimitException extends RuntimeException {
        public final String limitName;
        public final Long configuredLimit;
        public final Long observed;
        public ResourceLimitException() { this(null, null, null); }
        public ResourceLimitException(String limitName, long configuredLimit, long observed) {
            this(limitName, Long.valueOf(configuredLimit), Long.valueOf(observed));
        }
        private ResourceLimitException(String limitName, Long configuredLimit, Long observed) {
            this.limitName = limitName; this.configuredLimit = configuredLimit; this.observed = observed;
        }
    }
    public static final class ResponseTooLargeException extends RuntimeException { }
    public static final class StaleResourceCursorException extends RuntimeException { }
}

