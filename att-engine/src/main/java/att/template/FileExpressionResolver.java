package att.template;

import att.Version;
import att.core.CaseRuntimeContext;
import att.flow.FlowDefinition;
import att.flow.FlowRegistry;
import att.resource.PackageResourceResolver;
import att.validation.JsonSchemaVerifier;
import att.validation.SchemaFiles;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.CodeSource;
import java.security.MessageDigest;
import java.security.ProtectionDomain;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InvalidClassException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.ObjectStreamClass;
import java.net.URI;
import java.net.URL;
import java.net.URLConnection;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Resolves and evaluates the v1 one-file/one-String {@code &{...}} value
 * source.  File plans are immutable after compilation; only dynamic nodes are
 * evaluated for each call.
 */
public final class FileExpressionResolver {
    private static final int MAX_PORTABLE_SNAPSHOT_BYTES = 128 * 1024 * 1024;
    /** Versioned approved File Expression reference metadata (no Java AST bytes). */
    public static final String APPROVED_REFS_SCHEMA = "att-approved-file-expression-refs/v1";
    public static final String APPROVED_REFS_FORMAT = "approved-refs/v1";
    public static final String LEGACY_AST_FORMAT = "legacy-java-ast/v1";
    public static final String UNKNOWN_PAYLOAD_FORMAT = "unknown";
    private static final ObjectMapper APPROVED_REFS_JSON = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, false)
            .configure(JsonParser.Feature.STRICT_DUPLICATE_DETECTION, true)
            .configure(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, true);
    private static final ThreadLocal<String> APPROVED_REFS_ENGINE_PRODUCT = new ThreadLocal<String>();
    private static final ThreadLocal<String> APPROVED_REFS_ENGINE_GIT_COMMIT = new ThreadLocal<String>();
    private static final Map<Path, FileExpressionSnapshot> APPROVED_SNAPSHOTS = new ConcurrentHashMap<Path, FileExpressionSnapshot>();
    private final Path projectRoot;
    private final PackageResourceResolver packageResources;
    private final FileExpressionSnapshot snapshot;
    private final Map<PlanKey, CompiledFilePlan> plans = new LinkedHashMap<PlanKey, CompiledFilePlan>();
    private final AtomicLong compiled = new AtomicLong();
    private final AtomicLong hits = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();
    private final AtomicLong staticHits = new AtomicLong();
    private final AtomicLong evaluations = new AtomicLong();
    private final AtomicLong sourceBytes = new AtomicLong();
    private final AtomicLong renderedChars = new AtomicLong();

    public FileExpressionResolver(Path projectRoot) {
        this(projectRoot, null, false);
    }

    public FileExpressionResolver(Path projectRoot, FileExpressionSnapshot snapshot) {
        this(projectRoot, snapshot, false);
    }

    /** Live compiler that never binds a registered approved snapshot (used for reconstruction). */
    static FileExpressionResolver forReconstruction(Path projectRoot) {
        return new FileExpressionResolver(projectRoot, null, true);
    }

    private FileExpressionResolver(Path projectRoot, FileExpressionSnapshot snapshot, boolean ignoreApprovedRegistration) {
        if (projectRoot == null) throw new IllegalArgumentException("ATT package root is required for &{...}");
        try { this.projectRoot = projectRoot.toRealPath(); }
        catch (Exception error) { throw new IllegalArgumentException("ATT package root is unavailable", error); }
        this.packageResources = new PackageResourceResolver(this.projectRoot);
        if (ignoreApprovedRegistration) this.snapshot = null;
        else this.snapshot = snapshot == null ? APPROVED_SNAPSHOTS.get(this.projectRoot) : snapshot;
    }

    /** Installs a Server-approved immutable plan snapshot for this private Worker Package root. */
    public static AutoCloseable registerApprovedSnapshot(Path packageRoot, FileExpressionSnapshot snapshot) throws Exception {
        if (packageRoot == null || snapshot == null) throw new IllegalArgumentException("Approved File-expression snapshot is required");
        Path root = packageRoot.toRealPath().normalize();
        if (!root.equals(snapshot.projectRoot().toRealPath().normalize()))
            throw new IllegalArgumentException("Approved File-expression snapshot belongs to another Package root");
        FileExpressionSnapshot existing = APPROVED_SNAPSHOTS.putIfAbsent(root, snapshot);
        if (existing != null && existing != snapshot) throw new IllegalStateException("An approved File-expression snapshot is already registered for this Package root");
        return () -> APPROVED_SNAPSHOTS.remove(root, snapshot);
    }

    /** Runtime bridge used by immutable file plans. */
    public interface Runtime {
        Object context(String path, boolean optional) throws Exception;
        Object call(String name, Map<String, Object> arguments) throws Exception;
        String interpolate(String value) throws Exception;
        boolean hasContext(String path);
        String file(String authoredPath) throws Exception;
    }

    public String evaluate(String authoredPath, Path sourceDirectory, Runtime runtime) throws Exception {
        if (runtime == null) throw new IllegalArgumentException("File-expression runtime is required");
        CompiledFilePlan plan = compile(authoredPath, sourceDirectory);
        evaluations.incrementAndGet();
        if (plan.isStatic()) staticHits.incrementAndGet();
        String result = plan.evaluate(runtime);
        renderedChars.addAndGet(result.length());
        return result;
    }

    public CompiledFilePlan compile(String authoredPath, Path sourceDirectory) throws Exception {
        String path = validateAuthoredPath(authoredPath);
        Path base = sourceDirectory == null ? projectRoot : safeSourceDirectory(sourceDirectory);
        if (snapshot != null) {
            CompiledFilePlan frozen = snapshot.lookup(path, base);
            if (frozen != null) { hits.incrementAndGet(); return frozen; }
            throw new IllegalArgumentException("File content was not captured in the active Load snapshot: " + path);
        }

        ResolvedFile resolved = resolveFile(path, base);
        // The same bytes can be reached from multiple authored locations. Preserve each
        // caller's locator context so dependency projections do not collapse inbound refs.
        PlanKey key = PlanKey.of(resolved.canonical, path, base);
        synchronized (plans) {
            CompiledFilePlan cached = plans.get(key);
            if (cached != null) { hits.incrementAndGet(); return cached; }
            misses.incrementAndGet();
        }
        String source = readUtf8(resolved.canonical, path);
        CompiledFilePlan loaded = compilePlan(path, base, resolved.canonical, source);
        synchronized (plans) {
            // A writer may have won the race while this thread decoded the
            // source.  Reusing that plan keeps stats and identity deterministic.
            CompiledFilePlan existing = plans.get(key);
            if (existing != null) { hits.incrementAndGet(); return existing; }
            removeOlder(resolved.canonical);
            plans.put(key, loaded);
            compiled.incrementAndGet();
            sourceBytes.addAndGet(loaded.sourceBytes());
            return loaded;
        }
    }

    public Stats stats() {
        return new Stats(compiled.get(), hits.get(), misses.get(), staticHits.get(),
                evaluations.get(), sourceBytes.get(), renderedChars.get());
    }

    /** Validates a standalone {@code &{...}} locator without reading it. */
    public Path resolve(String authoredPath, Path sourceDirectory) throws Exception {
        String path = validateAuthoredPath(authoredPath);
        Path base = sourceDirectory == null ? projectRoot : safeSourceDirectory(sourceDirectory);
        return resolveFile(path, base).canonical;
    }

    /** Finds file locators in action text for dependency discovery. */
    public List<String> extractReferences(String text) {
        if (text == null || text.isEmpty()) return Collections.emptyList();
        List<String> result = new ArrayList<String>();
        int cursor = 0;
        while (cursor < text.length()) {
            int start = text.indexOf("&{", cursor);
            if (start < 0) break;
            int end = matchingBrace(text, start + 2);
            if (end < 0) throw new ExpressionSyntaxException(start, text.length(), "'}' to close file-content expression", "end of text");
            result.add(validateAuthoredPath(text.substring(start + 2, end)));
            cursor = end + 1;
        }
        return Collections.unmodifiableList(result);
    }

    /**
     * Captures all file plans in a selected Template/Flow dependency closure.
     * The returned snapshot is safe to share across concurrent Load iterations.
     */
    public FileExpressionSnapshot snapshotFor(StageTemplate template, FlowRegistry flows) throws Exception {
        return captureSnapshot(template, flows, null);
    }

    /** Captures a synthetic direct-Flow Load wrapper and the actual Flow as distinct sources. */
    public FileExpressionSnapshot snapshotForLoadFlow(StageTemplate wrapper, FlowRegistry flows, String flowId) throws Exception {
        if (flowId == null || flowId.trim().isEmpty()) throw new IllegalArgumentException("Load Flow id is required");
        return captureSnapshot(wrapper, flows, "synthetic-load-flow:" + flowId);
    }

    private FileExpressionSnapshot captureSnapshot(StageTemplate template, FlowRegistry flows,
                                                    String rootSourceOverride) throws Exception {
        Map<ReferenceKey, CompiledFilePlan> captured = new LinkedHashMap<ReferenceKey, CompiledFilePlan>();
        List<CompiledFileReference> references = new ArrayList<CompiledFileReference>();
        Deque<Reference> pending = new ArrayDeque<Reference>();
        enqueueActions(template, pending, flows, rootSourceOverride, "", new LinkedHashSet<String>());
        Set<ReferenceKey> visited = new LinkedHashSet<ReferenceKey>();
        while (!pending.isEmpty()) {
            Reference reference = pending.removeFirst();
            Path sourceDirectory = safeSourceDirectory(reference.sourceDirectory);
            ReferenceKey key = ReferenceKey.of(reference.authoredPath, sourceDirectory);
            CompiledFilePlan plan = compile(reference.authoredPath, sourceDirectory);
            if (visited.add(key)) {
                captured.put(key, plan);
                for (String nested : plan.filePaths())
                    pending.addLast(new Reference(nested, plan.file().getParent(), reference.callSite + " -> nested:" + nested));
            }
            references.add(new CompiledFileReference(projectRoot, plan, reference.callSite));
        }
        return new FileExpressionSnapshot(projectRoot, captured, references);
    }

    private void enqueueActions(StageTemplate template, Deque<Reference> pending, FlowRegistry flows,
                                String sourceOverride, String invocation, Set<String> ancestry) throws Exception {
        if (template == null) return;
        String identity = sourceOverride == null ? sourceIdentity(template) : sourceOverride;
        if (ancestry.contains(identity)) return;
        Set<String> nestedAncestry = new LinkedHashSet<String>(ancestry);
        nestedAncestry.add(identity);
        for (TemplateAction action : template.actions()) {
            String actionSite = descriptorPath(template) + "#actions[" + action.key() + "]";
            if (!invocation.isEmpty()) actionSite = invocation + " -> " + actionSite;
            collectStrings(action.raw(), template.directory(), pending, actionSite, "");
            if ("flow".equalsIgnoreCase(action.type()) && flows != null) {
                FlowDefinition flow = flows.get(action.use());
                if (flow != null) {
                    enqueueActions(new StageTemplate(flow.name(), flow.directory(), flow.actions(),
                            flow.templateSchemaVersion(), flow.directory().resolve("flow.yaml")), pending,
                            flows, null, actionSite + "[flow=" + action.use() + "]", nestedAncestry);
                }
            }
        }
    }

    private String descriptorPath(StageTemplate template) {
        Path source = template.sourceFile();
        if (source != null) {
            Path normalized = source.toAbsolutePath().normalize();
            if (normalized.startsWith(projectRoot))
                return projectRoot.relativize(normalized).toString().replace('\\', '/');
        }
        return "descriptor:" + template.name();
    }

    private String sourceIdentity(StageTemplate template) throws Exception {
        Path source = template.sourceFile();
        if (source != null) {
            Path canonical = source.toAbsolutePath().normalize();
            if (Files.exists(canonical)) canonical = canonical.toRealPath();
            return "descriptor:" + canonical;
        }
        return "synthetic-object:" + System.identityHashCode(template);
    }

    @SuppressWarnings("unchecked")
    private void collectStrings(Object value, Path sourceDirectory, Deque<Reference> pending,
                                String callSite, String fieldPath) {
        if (value instanceof String) {
            List<String> paths = extractReferences((String) value);
            for (int index = 0; index < paths.size(); index++)
                pending.addLast(new Reference(paths.get(index), sourceDirectory,
                        callSite + fieldPath + "#file[" + index + "]"));
        } else if (value instanceof Map) {
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet())
                collectStrings(entry.getValue(), sourceDirectory, pending,
                        callSite, fieldPath + "." + String.valueOf(entry.getKey()));
        } else if (value instanceof Iterable) {
            int index = 0;
            for (Object child : (Iterable<?>) value)
                collectStrings(child, sourceDirectory, pending, callSite, fieldPath + "[" + index++ + "]");
        } else if (value != null && value.getClass().isArray()) {
            int length = java.lang.reflect.Array.getLength(value);
            for (int index = 0; index < length; index++)
                collectStrings(java.lang.reflect.Array.get(value, index), sourceDirectory, pending,
                        callSite, fieldPath + "[" + index + "]");
        }
    }

    private CompiledFilePlan compilePlan(String authoredPath, Path sourceDirectory, Path canonical, String source) {
        if (source.contains("&{"))
            throw new IllegalArgumentException("Nested file-content expressions are not supported in v1: " + authoredPath);
        List<Segment> segments = new ArrayList<Segment>();
        int cursor = 0;
        while (cursor < source.length()) {
            int context = source.indexOf("${", cursor);
            int call = source.indexOf("#{", cursor);
            int start = first(context, call);
            if (start < 0) { segments.add(new LiteralSegment(source.substring(cursor))); break; }
            if (start > cursor) segments.add(new LiteralSegment(source.substring(cursor, start)));
            if (start == context) {
                int end = matchingBrace(source, start + 2);
                if (end < 0) throw new ExpressionSyntaxException(start, source.length(), "'}' to close Context expression", "end of text");
                String raw = source.substring(start + 2, end);
                if (raw.trim().isEmpty() || !raw.equals(raw.trim()))
                    throw new ExpressionSyntaxException(start, end + 1, "a non-blank Context path", "invalid Context path");
                boolean optional = raw.endsWith("?");
                String path = optional ? raw.substring(0, raw.length() - 1) : raw;
                CaseRuntimeContext.validateReferencePath(path);
                segments.add(new ContextSegment(path, optional));
                cursor = end + 1;
            } else {
                int end = matchingBrace(source, start + 2);
                if (end < 0) throw new ExpressionSyntaxException(start, source.length(), "'}' to close expression block", "end of text");
                String expression = source.substring(start, end + 1);
                segments.add(new CallSegment(new ExpressionBlockEvaluator().compile(expression)));
                cursor = end + 1;
            }
        }
        if (source.isEmpty()) segments.add(new LiteralSegment(""));
        boolean dynamic = false;
        for (Segment segment : segments) {
            if (!(segment instanceof LiteralSegment)) dynamic = true;
        }
        return new CompiledFilePlan(authoredPath, sourceDirectory, canonical, source,
                segments, !dynamic, Collections.<String>emptyList());
    }

    private ResolvedFile resolveFile(String authoredPath, Path sourceDirectory) throws Exception {
        PackageResourceResolver.PackageResource resource = packageResources.resolve(
                new PackageResourceResolver.ResourceLocator(authoredPath), packageResources.origin(sourceDirectory),
                PackageResourceResolver.Kind.FILE);
        return new ResolvedFile(resource.canonicalPath());
    }

    private Path safeSourceDirectory(Path sourceDirectory) throws Exception {
        Path normalized;
        try { normalized = sourceDirectory.toRealPath().normalize(); }
        catch (java.io.IOException error) { throw new IllegalArgumentException("Project source directory is unavailable: " + sourceDirectory, error); }
        if (!normalized.startsWith(projectRoot)) throw unsafe("<descriptor-origin>", normalized, projectRoot);
        return normalized;
    }

    private String validateAuthoredPath(String authoredPath) {
        if (authoredPath == null || authoredPath.trim().isEmpty() || !authoredPath.equals(authoredPath.trim()))
            throw new IllegalArgumentException("File locator must be non-blank and must not have surrounding whitespace: " + authoredPath);
        Path path;
        try { path = Paths.get(authoredPath.replace('/', java.io.File.separatorChar)); }
        catch (RuntimeException error) { throw new IllegalArgumentException("Invalid file locator: " + authoredPath, error); }
        if (path.isAbsolute() || authoredPath.matches("^[A-Za-z]:.*") || authoredPath.startsWith("\\\\") || authoredPath.startsWith("\\"))
            throw new IllegalArgumentException("File locator must be package-relative: " + authoredPath);
        for (char token : new char[]{'*', '?', '[', ']', '{', '}'}) {
            if (authoredPath.indexOf(token) >= 0)
                throw new IllegalArgumentException("Glob syntax is not supported in &{...}: " + authoredPath);
        }
        if (authoredPath.contains("${") || authoredPath.contains("#{") || authoredPath.contains("&{"))
            throw new IllegalArgumentException("File-content expression locator must be static: " + authoredPath);
        return authoredPath;
    }

    private IllegalArgumentException unsafe(String authored, Path resolved, Path root) {
        return new IllegalArgumentException("Package resource escapes the package root: " + authored);
    }

    private String readUtf8(Path file, String logicalName) throws Exception {
        byte[] bytes;
        try { bytes = Files.readAllBytes(file); }
        catch (java.io.IOException error) {
            throw new IllegalArgumentException("Unable to read package resource: " + logicalName, error);
        }
        try {
            CharBuffer decoded = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes));
            return decoded.toString();
        } catch (CharacterCodingException error) {
            throw new IllegalArgumentException("File-content target is not valid UTF-8: " + logicalName, error);
        }
    }

    private void removeOlder(Path canonical) {
        java.util.Iterator<PlanKey> keys = plans.keySet().iterator();
        while (keys.hasNext()) if (keys.next().path.equals(canonical)) keys.remove();
    }

    private int first(int... values) {
        int result = -1;
        for (int value : values) if (value >= 0 && (result < 0 || value < result)) result = value;
        return result;
    }

    private static int matchingBrace(String text, int bodyStart) {
        int depth = 1;
        char quote = 0;
        for (int index = bodyStart; index < text.length(); index++) {
            char value = text.charAt(index);
            if (quote != 0) {
                if (value == quote && (index == 0 || text.charAt(index - 1) != '\\')) quote = 0;
                continue;
            }
            if (value == '\'' || value == '"') { quote = value; continue; }
            if (value == '{') depth++;
            else if (value == '}' && --depth == 0) return index;
        }
        return -1;
    }

    private interface Segment extends java.io.Serializable { Object evaluate(Runtime runtime) throws Exception; }
    private static final class LiteralSegment implements Segment {
        private final String value; private LiteralSegment(String value) { this.value = value; }
        @Override public Object evaluate(Runtime runtime) { return value; }
    }
    private static final class ContextSegment implements Segment {
        private final String path; private final boolean optional;
        private ContextSegment(String path, boolean optional) { this.path = path; this.optional = optional; }
        @Override public Object evaluate(Runtime runtime) throws Exception { return runtime.context(path, optional); }
    }
    private static final class CallSegment implements Segment {
        private final ExpressionBlockEvaluator.CompiledExpression expression;
        private CallSegment(ExpressionBlockEvaluator.CompiledExpression expression) { this.expression = expression; }
        @Override public Object evaluate(final Runtime runtime) throws Exception {
            return expression.evaluate(new ExpressionBlockEvaluator.Resolver() {
                @Override public Object context(String path) throws Exception { return runtime.context(path, false); }
                @Override public Object contextOptional(String path) throws Exception { return runtime.context(path, true); }
                @Override public Object call(String name, Map<String, Object> arguments) throws Exception { return runtime.call(name, arguments); }
                @Override public String interpolate(String value) throws Exception { return runtime.interpolate(value); }
                @Override public boolean hasContext(String path) { return runtime.hasContext(path); }
                @Override public String file(String path) throws Exception { return runtime.file(path); }
            });
        }
    }
    public static final class CompiledFilePlan {
        private final String authoredPath;
        private final Path sourceDirectory;
        private final Path file;
        private final String source;
        private final List<Segment> segments;
        private final boolean staticConstant;
        private final List<String> filePaths;
        private CompiledFilePlan(String authoredPath, Path sourceDirectory, Path file, String source,
                                 List<Segment> segments, boolean staticConstant, List<String> filePaths) {
            this.authoredPath = authoredPath;
            this.sourceDirectory = sourceDirectory;
            this.file = file;
            this.source = source;
            this.segments = Collections.unmodifiableList(new ArrayList<Segment>(segments));
            this.staticConstant = staticConstant;
            this.filePaths = Collections.unmodifiableList(new ArrayList<String>(filePaths));
        }
        public String authoredPath() { return authoredPath; }
        public Path sourceDirectory() { return sourceDirectory; }
        public Path file() { return file; }
        /** Authored source for normal Context scope/order and call-contract validation. */
        public String source() { return source; }
        public long sourceBytes() { return source.getBytes(StandardCharsets.UTF_8).length; }
        public boolean isStatic() { return staticConstant; }
        public List<String> filePaths() { return filePaths; }
        public String evaluate(Runtime runtime) throws Exception {
            if (staticConstant) return source;
            StringBuilder result = new StringBuilder(source.length());
            for (Segment segment : segments) {
                Object value = segment.evaluate(runtime);
                if (value instanceof Map) throw new IllegalArgumentException("A typed Map cannot be interpolated into a file-content String");
                result.append(value == null ? "" : String.valueOf(value));
            }
            return result.toString();
        }
    }

    public static final class FileExpressionSnapshot {
        private final Path projectRoot;
        private final Map<ReferenceKey, CompiledFilePlan> plans;
        private final List<CompiledFileReference> references;
        private FileExpressionSnapshot(Path projectRoot, Map<ReferenceKey, CompiledFilePlan> plans,
                                       List<CompiledFileReference> references) {
            this.projectRoot = projectRoot;
            this.plans = Collections.unmodifiableMap(new LinkedHashMap<ReferenceKey, CompiledFilePlan>(plans));
            this.references = Collections.unmodifiableList(new ArrayList<CompiledFileReference>(references));
        }
        public Path projectRoot() { return projectRoot; }
        public int size() { return plans.size(); }
        /** Returns value-free compiled dependency metadata without exposing authored file contents. */
        public List<CompiledFileDependency> dependencies() throws Exception {
            List<CompiledFileDependency> result = new ArrayList<CompiledFileDependency>();
            Path root = projectRoot.toRealPath();
            for (CompiledFilePlan plan : plans.values()) {
                Path file = plan.file().toRealPath();
                Path sourceDirectory = plan.sourceDirectory().toRealPath();
                if (!file.startsWith(root) || !sourceDirectory.startsWith(root))
                    throw new IllegalArgumentException("Compiled File-expression dependency escapes its Package");
                byte[] hash = MessageDigest.getInstance("SHA-256").digest(plan.source().getBytes(StandardCharsets.UTF_8));
                result.add(new CompiledFileDependency(plan.authoredPath(),
                        root.relativize(sourceDirectory).toString().replace('\\', '/'),
                        root.relativize(file).toString().replace('\\', '/'), hex(hash)));
            }
            return Collections.unmodifiableList(result);
        }
        /** Each authored inbound edge, including repeated Actions and transitive Flow callers. */
        public List<CompiledFileReference> references() {
            return references;
        }
        private CompiledFilePlan lookup(String authoredPath, Path sourceDirectory) {
            return plans.get(ReferenceKey.of(authoredPath, sourceDirectory));
        }

        public static FileExpressionSnapshot empty(Path projectRoot) throws Exception {
            if (projectRoot == null) throw new IllegalArgumentException("Package root is required");
            return new FileExpressionSnapshot(projectRoot.toRealPath(), Collections.<ReferenceKey, CompiledFilePlan>emptyMap(),
                    Collections.<CompiledFileReference>emptyList());
        }

        /** Combines immutable plans while retaining each canonical action source directory. */
        public static FileExpressionSnapshot merge(Path projectRoot, Iterable<FileExpressionSnapshot> snapshots) throws Exception {
            if (projectRoot == null) throw new IllegalArgumentException("Package root is required");
            Path root = projectRoot.toRealPath().normalize();
            Map<ReferenceKey, CompiledFilePlan> merged = new LinkedHashMap<ReferenceKey, CompiledFilePlan>();
            List<CompiledFileReference> mergedReferences = new ArrayList<CompiledFileReference>();
            Set<String> seenReferenceEdges = new LinkedHashSet<String>();
            if (snapshots != null) for (FileExpressionSnapshot snapshot : snapshots) {
                if (snapshot == null) continue;
                if (!root.equals(snapshot.projectRoot.toRealPath().normalize()))
                    throw new IllegalArgumentException("Compiled File-expression snapshots belong to different Packages");
                for (CompiledFileReference reference : snapshot.references) {
                    if (seenReferenceEdges.add(referenceEdgeKey(reference)))
                        mergedReferences.add(reference);
                }
                for (Map.Entry<ReferenceKey, CompiledFilePlan> entry : snapshot.plans.entrySet()) {
                    CompiledFilePlan previous = merged.putIfAbsent(entry.getKey(), entry.getValue());
                    if (previous != null && (!previous.source().equals(entry.getValue().source())
                            || !previous.file().equals(entry.getValue().file())))
                        throw new IllegalArgumentException("Compiled File-expression plan identity is ambiguous");
                }
            }
            return new FileExpressionSnapshot(root, merged, mergedReferences);
        }

        /**
         * Encodes value-free approved File Expression reference metadata for cross-process transport.
         * The payload contains no Java serialized ASTs and no duplicate source bodies.
         */
        public byte[] encodeApprovedReferences() throws Exception {
            try {
                Path root = projectRoot.toRealPath().normalize();
                String engineProduct = approvedRefsEngineProduct();
                String engineGitCommit = approvedRefsEngineGitCommit();
                if (untrustedEngineIdentity(engineProduct) || untrustedEngineIdentity(engineGitCommit))
                    throw FileExpressionPlanException.io("ATT-FILE-PLAN-ENGINE-INCOMPATIBLE", null, null, null,
                            "FILE_PLAN_ENCODE",
                            "Approved File-expression references require a trustworthy Engine product/build identity");
                Map<String, Object> document = new LinkedHashMap<String, Object>();
                document.put("schemaVersion", APPROVED_REFS_SCHEMA);
                document.put("format", APPROVED_REFS_FORMAT);
                document.put("engineProduct", engineProduct);
                document.put("engineGitCommit", engineGitCommit);
                List<Map<String, Object>> planEntries = new ArrayList<Map<String, Object>>();
                for (CompiledFileDependency dependency : dependencies()) {
                    Map<String, Object> entry = new LinkedHashMap<String, Object>();
                    entry.put("authoredPath", dependency.authoredPath());
                    entry.put("sourceDirectory", dependency.sourceDirectory());
                    entry.put("logicalPath", dependency.logicalPath());
                    entry.put("sourceFingerprint", dependency.sourceFingerprint());
                    planEntries.add(entry);
                }
                document.put("plans", planEntries);
                List<Map<String, Object>> referenceEntries = new ArrayList<Map<String, Object>>();
                Set<String> seenReferenceEdges = new LinkedHashSet<String>();
                for (CompiledFileReference reference : references) {
                    if (!seenReferenceEdges.add(referenceEdgeKey(reference))) continue;
                    Map<String, Object> entry = new LinkedHashMap<String, Object>();
                    entry.put("authoredPath", reference.authoredPath());
                    entry.put("sourceDirectory", reference.sourceDirectory());
                    entry.put("logicalPath", reference.logicalPath());
                    entry.put("sourceFingerprint", reference.sourceFingerprint());
                    entry.put("callSite", reference.callSite());
                    referenceEntries.add(entry);
                }
                document.put("references", referenceEntries);
                validateApprovedRefsDocument(root, APPROVED_REFS_JSON.valueToTree(document), "FILE_PLAN_ENCODE");
                byte[] bytes = APPROVED_REFS_JSON.writeValueAsBytes(document);
                if (bytes.length == 0 || bytes.length > MAX_PORTABLE_SNAPSHOT_BYTES)
                    throw FileExpressionPlanException.io("ATT-FILE-PLAN-RESOURCE-LIMIT", null, null, null,
                            "FILE_PLAN_ENCODE", "Approved File-expression reference metadata exceeds the source snapshot limit");
                return bytes;
            } catch (FileExpressionPlanException failure) {
                throw failure;
            } catch (Exception failure) {
                throw FileExpressionPlanException.wrap("ATT-FILE-PLAN-INTERNAL", null, null, null,
                        "FILE_PLAN_ENCODE", "Unable to encode approved File-expression references", failure);
            }
        }

        /**
         * Opens an approved File Expression payload. New-format approved reference metadata is
         * reconstructed from the verified Package tree; legacy Java AST payloads remain readable.
         */
        public static FileExpressionSnapshot open(Path packageRoot, byte[] bytes) throws Exception {
            if (packageRoot == null || bytes == null || bytes.length == 0 || bytes.length > MAX_PORTABLE_SNAPSHOT_BYTES)
                throw FileExpressionPlanException.io("ATT-FILE-PLAN-MISSING", null, null, null,
                        "FILE_PLAN_OPEN", "Compiled File-expression snapshot is unavailable or oversized");
            String format = payloadFormat(bytes);
            if (APPROVED_REFS_FORMAT.equals(format))
                return rebuildFromApprovedReferences(packageRoot, bytes);
            if (LEGACY_AST_FORMAT.equals(format)) {
                try {
                    return restoreLegacyAst(packageRoot, bytes);
                } catch (InvalidClassException unsupported) {
                    throw FileExpressionPlanException.wrap("ATT-FILE-PLAN-LEGACY-UNSUPPORTED", null, null, null,
                            "FILE_PLAN_LEGACY_RESTORE",
                            "Legacy compiled File-expression plans could not be restored", unsupported);
                } catch (FileExpressionPlanException failure) {
                    throw failure;
                } catch (Exception failure) {
                    throw FileExpressionPlanException.wrap("ATT-FILE-PLAN-LEGACY-UNSUPPORTED", null, null, null,
                            "FILE_PLAN_LEGACY_RESTORE",
                            "Legacy compiled File-expression plans could not be restored", failure);
                }
            }
            throw FileExpressionPlanException.io("ATT-FILE-PLAN-METADATA-INVALID", null, null, null,
                    "FILE_PLAN_OPEN", "Unsupported compiled File-expression payload format");
        }

        /** True when {@code bytes} are versioned approved reference metadata rather than Java AST bytes. */
        public static boolean looksLikeApprovedReferences(byte[] bytes) {
            if (bytes == null || bytes.length == 0) return false;
            int index = 0;
            while (index < bytes.length) {
                byte value = bytes[index];
                if (value == ' ' || value == '\n' || value == '\r' || value == '\t') { index++; continue; }
                return value == '{';
            }
            return false;
        }

        /** True when {@code bytes} begin with the Java serialization stream header {@code AC ED 00 05}. */
        public static boolean looksLikeLegacyAst(byte[] bytes) {
            return bytes != null && bytes.length >= 4
                    && (bytes[0] & 0xff) == 0xac
                    && (bytes[1] & 0xff) == 0xed
                    && bytes[2] == 0x00
                    && bytes[3] == 0x05;
        }

        public static String payloadFormat(byte[] bytes) {
            if (looksLikeApprovedReferences(bytes)) return APPROVED_REFS_FORMAT;
            if (looksLikeLegacyAst(bytes)) return LEGACY_AST_FORMAT;
            return UNKNOWN_PAYLOAD_FORMAT;
        }

        /**
         * Reconstructs an immutable snapshot from approved reference metadata and the verified Package tree.
         * Compiles each unique approved reference once; never falls back to mutable/latest source outside the tree.
         */
        public static FileExpressionSnapshot rebuildFromApprovedReferences(Path packageRoot, byte[] metadata) throws Exception {
            if (packageRoot == null || metadata == null || metadata.length == 0 || metadata.length > MAX_PORTABLE_SNAPSHOT_BYTES)
                throw FileExpressionPlanException.io("ATT-FILE-PLAN-MISSING", null, null, null,
                        "FILE_PLAN_REBUILD", "Approved File-expression reference metadata is unavailable or oversized");
            Path root;
            try { root = packageRoot.toRealPath().normalize(); }
            catch (Exception unavailable) {
                throw FileExpressionPlanException.wrap("ATT-FILE-PLAN-IO", null, null, null,
                        "FILE_PLAN_REBUILD", "Approved Package root is unavailable for File-expression rebuild", unavailable);
            }
            JsonNode document;
            try { document = APPROVED_REFS_JSON.readTree(metadata); }
            catch (Exception invalid) {
                throw FileExpressionPlanException.wrap("ATT-FILE-PLAN-METADATA-INVALID", null, null, null,
                        "FILE_PLAN_REBUILD", "Approved File-expression reference metadata is invalid", invalid);
            }
            if (document == null || !document.isObject())
                throw FileExpressionPlanException.io("ATT-FILE-PLAN-METADATA-INVALID", null, null, null,
                        "FILE_PLAN_REBUILD", "Approved File-expression reference metadata is invalid");
            validateApprovedRefsDocument(root, document, "FILE_PLAN_REBUILD");
            requireCompatibleEngineIdentity(requiredText(document, "engineProduct"),
                    requiredText(document, "engineGitCommit"));

            JsonNode planNodes = document.get("plans");
            JsonNode referenceNodes = document.get("references");
            if (planNodes == null || !planNodes.isArray() || referenceNodes == null || !referenceNodes.isArray())
                throw FileExpressionPlanException.io("ATT-FILE-PLAN-METADATA-INVALID", null, null, null,
                        "FILE_PLAN_REBUILD", "Approved File-expression reference metadata is incomplete");
            if (planNodes.size() > 0 && referenceNodes.size() == 0)
                throw FileExpressionPlanException.io("ATT-FILE-PLAN-METADATA-INVALID", null, null, null,
                        "FILE_PLAN_REBUILD", "Approved File-expression plans require at least one call-site reference");

            Map<String, String> inboundCallSites = new LinkedHashMap<String, String>();
            for (JsonNode referenceNode : referenceNodes) {
                if (referenceNode == null || !referenceNode.isObject())
                    throw FileExpressionPlanException.io("ATT-FILE-PLAN-METADATA-INVALID", null, null, null,
                            "FILE_PLAN_REBUILD", "Approved File-expression reference entry is invalid");
                String authored = requiredText(referenceNode, "authoredPath");
                String sourceDirectoryRelative = requiredPathText(referenceNode, "sourceDirectory");
                String callSite = requiredText(referenceNode, "callSite");
                String planIdentity = authored + "\0" + sourceDirectoryRelative;
                if (!inboundCallSites.containsKey(planIdentity)) inboundCallSites.put(planIdentity, callSite);
            }

            FileExpressionResolver compiler = FileExpressionResolver.forReconstruction(root);
            Map<ReferenceKey, CompiledFilePlan> rebuilt = new LinkedHashMap<ReferenceKey, CompiledFilePlan>();
            for (JsonNode planNode : planNodes) {
                if (planNode == null || !planNode.isObject())
                    throw FileExpressionPlanException.io("ATT-FILE-PLAN-METADATA-INVALID", null, null, null,
                            "FILE_PLAN_REBUILD", "Approved File-expression plan entry is invalid");
                String authored = requiredText(planNode, "authoredPath");
                String sourceDirectoryRelative = requiredPathText(planNode, "sourceDirectory");
                String logicalPath = requiredText(planNode, "logicalPath");
                String fingerprint = requiredText(planNode, "sourceFingerprint");
                String callSite = inboundCallSites.get(authored + "\0" + sourceDirectoryRelative);
                if (!fingerprint.matches("[a-f0-9]{64}"))
                    throw FileExpressionPlanException.io("ATT-FILE-PLAN-METADATA-INVALID", logicalPath, authored, callSite,
                            "FILE_PLAN_REBUILD", "Approved File-expression fingerprint is invalid");
                Path sourceDirectory = resolveApprovedCallerDirectory(root, sourceDirectoryRelative,
                        logicalPath, authored, callSite);
                CompiledFilePlan compiled;
                try {
                    compiled = compiler.compile(authored, sourceDirectory);
                } catch (Exception failure) {
                    throw classifyRebuildCompileFailure(failure, logicalPath, authored, callSite);
                }
                String actualLogical = relative(root, compiled.file().toRealPath().normalize());
                if (!logicalPath.equals(actualLogical))
                    throw FileExpressionPlanException.io("ATT-FILE-PLAN-PATH-SCOPE", logicalPath, authored, callSite,
                            "FILE_PLAN_REBUILD",
                            "Approved File-expression resolved path does not match metadata for " + authored);
                String actualFingerprint = hex(MessageDigest.getInstance("SHA-256")
                        .digest(compiled.source().getBytes(StandardCharsets.UTF_8)));
                if (!fingerprint.equals(actualFingerprint))
                    throw FileExpressionPlanException.io("ATT-FILE-PLAN-SOURCE-INTEGRITY", logicalPath, authored, callSite,
                            "FILE_PLAN_REBUILD",
                            "Approved File-expression source fingerprint does not match for " + logicalPath);
                ReferenceKey key = ReferenceKey.of(authored, sourceDirectory);
                if (rebuilt.put(key, compiled) != null)
                    throw FileExpressionPlanException.io("ATT-FILE-PLAN-METADATA-INVALID", logicalPath, authored, callSite,
                            "FILE_PLAN_REBUILD", "Approved File-expression metadata contains a duplicate plan identity");
            }

            for (CompiledFilePlan plan : rebuilt.values()) {
                for (String nested : plan.filePaths()) {
                    Path nestedDirectory = plan.file().getParent();
                    ReferenceKey nestedKey = ReferenceKey.of(nested, nestedDirectory);
                    if (!rebuilt.containsKey(nestedKey))
                        throw FileExpressionPlanException.io("ATT-FILE-PLAN-UNAPPROVED-REFERENCE",
                                relative(root, plan.file()), plan.authoredPath(),
                                inboundCallSites.get(plan.authoredPath() + "\0" + relative(root, plan.sourceDirectory())),
                                "FILE_PLAN_REBUILD",
                                "Nested File-expression reference was not included in approved metadata: " + nested);
                }
            }

            List<CompiledFileReference> rebuiltReferences = new ArrayList<CompiledFileReference>();
            Set<String> seenReferenceKeys = new LinkedHashSet<String>();
            Set<ReferenceKey> referencedPlans = new LinkedHashSet<ReferenceKey>();
            for (JsonNode referenceNode : referenceNodes) {
                String authored = requiredText(referenceNode, "authoredPath");
                String sourceDirectoryRelative = requiredPathText(referenceNode, "sourceDirectory");
                String logicalPath = requiredText(referenceNode, "logicalPath");
                String fingerprint = requiredText(referenceNode, "sourceFingerprint");
                String callSite = requiredText(referenceNode, "callSite");
                Path sourceDirectory = resolveApprovedCallerDirectory(root, sourceDirectoryRelative,
                        logicalPath, authored, callSite);
                CompiledFilePlan plan = rebuilt.get(ReferenceKey.of(authored, sourceDirectory));
                if (plan == null)
                    throw FileExpressionPlanException.io("ATT-FILE-PLAN-UNAPPROVED-REFERENCE", logicalPath, authored, callSite,
                            "FILE_PLAN_REBUILD",
                            "Approved File-expression call site references an unknown plan: " + authored);
                String actualLogical = relative(root, plan.file());
                String actualFingerprint = hex(MessageDigest.getInstance("SHA-256")
                        .digest(plan.source().getBytes(StandardCharsets.UTF_8)));
                if (!logicalPath.equals(actualLogical) || !fingerprint.equals(actualFingerprint))
                    throw FileExpressionPlanException.io("ATT-FILE-PLAN-SOURCE-INTEGRITY", logicalPath, authored, callSite,
                            "FILE_PLAN_REBUILD",
                            "Approved File-expression reference identity does not match rebuilt plan for " + authored);
                String identity = authored + "\0" + sourceDirectory + "\0" + callSite;
                if (!seenReferenceKeys.add(identity))
                    throw FileExpressionPlanException.io("ATT-FILE-PLAN-METADATA-INVALID", logicalPath, authored, callSite,
                            "FILE_PLAN_REBUILD", "Approved File-expression metadata contains a duplicate call-site edge");
                referencedPlans.add(ReferenceKey.of(authored, sourceDirectory));
                rebuiltReferences.add(new CompiledFileReference(root, plan, callSite));
            }
            if (rebuilt.isEmpty() && !referenceNodes.isEmpty())
                throw FileExpressionPlanException.io("ATT-FILE-PLAN-METADATA-INVALID", null, null, null,
                        "FILE_PLAN_REBUILD", "Approved File-expression references require matching plan entries");
            for (Map.Entry<ReferenceKey, CompiledFilePlan> entry : rebuilt.entrySet()) {
                if (!referencedPlans.contains(entry.getKey()))
                    throw FileExpressionPlanException.io("ATT-FILE-PLAN-METADATA-INVALID",
                            relative(root, entry.getValue().file()), entry.getValue().authoredPath(), null,
                            "FILE_PLAN_REBUILD",
                            "Approved File-expression plan has no matching call-site reference: "
                                    + entry.getValue().authoredPath());
            }
            return new FileExpressionSnapshot(root, rebuilt, rebuiltReferences);
        }

        /** Legacy Java AST encoding retained only for dual-read of historical archives. */
        public byte[] serialize() throws Exception {
            Path root = projectRoot.toRealPath().normalize();
            List<PortablePlan> portable = new ArrayList<PortablePlan>();
            for (CompiledFilePlan plan : plans.values()) {
                Path sourceDirectory = plan.sourceDirectory().toRealPath().normalize();
                Path file = plan.file().toRealPath().normalize();
                if (!sourceDirectory.startsWith(root) || !file.startsWith(root))
                    throw new IllegalArgumentException("Compiled File-expression plan escapes its Package");
                portable.add(new PortablePlan(plan.authoredPath(), relative(root, sourceDirectory),
                        relative(root, file), plan.source(), new ArrayList<Segment>(plan.segments),
                        plan.staticConstant, new ArrayList<String>(plan.filePaths())));
            }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ObjectOutputStream output = new ObjectOutputStream(bytes)) { output.writeObject(portable); }
            if (bytes.size() > MAX_PORTABLE_SNAPSHOT_BYTES)
                throw new IOException("Compiled File-expression plans exceed the source snapshot limit");
            return bytes.toByteArray();
        }

        /** @deprecated Prefer {@link #open(Path, byte[])}; retained for legacy archive dual-read. */
        public static FileExpressionSnapshot restore(Path packageRoot, byte[] bytes) throws Exception {
            return open(packageRoot, bytes);
        }

        private static FileExpressionSnapshot restoreLegacyAst(Path packageRoot, byte[] bytes) throws Exception {
            Path root = packageRoot.toRealPath().normalize();
            Object decoded;
            try (ObjectInputStream input = new ObjectInputStream(new ByteArrayInputStream(bytes)) {
                @Override protected Class<?> resolveClass(ObjectStreamClass descriptor) throws IOException, ClassNotFoundException {
                    String name = descriptor.getName();
                    if (!portableClass(name)) throw new InvalidClassException("Unsupported compiled plan class", name);
                    return super.resolveClass(descriptor);
                }
            }) { decoded = input.readObject(); }
            if (!(decoded instanceof List<?>)) throw new IOException("Compiled File-expression snapshot has an invalid format");
            FileExpressionResolver validator = new FileExpressionResolver(root);
            Map<ReferenceKey, CompiledFilePlan> restored = new LinkedHashMap<ReferenceKey, CompiledFilePlan>();
            for (Object value : (List<?>) decoded) {
                if (!(value instanceof PortablePlan)) throw new IOException("Compiled File-expression snapshot has an invalid plan");
                PortablePlan plan = (PortablePlan) value;
                String authored = validator.validateAuthoredPath(plan.authoredPath);
                Path sourceDirectory = root.resolve(resolvePortablePath(plan.sourceDirectory, true)).normalize();
                Path file = root.resolve(resolvePortablePath(plan.file, false)).normalize();
                if (!sourceDirectory.startsWith(root) || !file.startsWith(root)
                        || !Files.isDirectory(sourceDirectory, LinkOption.NOFOLLOW_LINKS)
                        || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("Compiled File-expression plan source is unavailable");
                sourceDirectory = sourceDirectory.toRealPath().normalize();
                file = file.toRealPath().normalize();
                if (!sourceDirectory.startsWith(root) || !file.startsWith(root)
                        || plan.source == null || !validator.readUtf8(file, authored).equals(plan.source))
                    throw new IOException("Compiled File-expression plan does not match the accepted source bytes");
                if (plan.segments == null || plan.filePaths == null)
                    throw new IOException("Compiled File-expression plan is incomplete");
                CompiledFilePlan compiled = new CompiledFilePlan(authored, sourceDirectory, file,
                        plan.source, plan.segments, plan.staticConstant, plan.filePaths);
                if (restored.put(ReferenceKey.of(authored, sourceDirectory), compiled) != null)
                    throw new IOException("Compiled File-expression snapshot contains a duplicate plan");
            }
            return new FileExpressionSnapshot(root, restored, Collections.<CompiledFileReference>emptyList());
        }

        private static String text(JsonNode node, String field) {
            JsonNode value = node.get(field);
            if (value == null || value.isNull() || !value.isTextual()) return null;
            String text = value.asText();
            return text == null || text.isEmpty() ? null : text;
        }

        private static String requiredText(JsonNode node, String field) throws FileExpressionPlanException {
            JsonNode value = node.get(field);
            if (value == null || value.isNull() || !value.isTextual())
                throw FileExpressionPlanException.io("ATT-FILE-PLAN-METADATA-INVALID", null, null, null,
                        "FILE_PLAN_REBUILD", "Approved File-expression metadata field is missing: " + field);
            String text = value.asText();
            if (text == null || text.isEmpty())
                throw FileExpressionPlanException.io("ATT-FILE-PLAN-METADATA-INVALID", null, null, null,
                        "FILE_PLAN_REBUILD", "Approved File-expression metadata field is missing: " + field);
            return text;
        }

        /** Like {@link #requiredText} but preserves empty strings used for Package-root relative paths. */
        private static String requiredPathText(JsonNode node, String field) throws FileExpressionPlanException {
            JsonNode value = node.get(field);
            if (value == null || value.isNull() || !value.isTextual())
                throw FileExpressionPlanException.io("ATT-FILE-PLAN-METADATA-INVALID", null, null, null,
                        "FILE_PLAN_REBUILD", "Approved File-expression metadata field is missing: " + field);
            return value.asText();
        }

        private static String relative(Path root, Path path) {
            return root.relativize(path).toString().replace('\\', '/');
        }

        private static void validateApprovedRefsDocument(Path packageRoot, JsonNode document, String stage)
                throws FileExpressionPlanException {
            try {
                Path schema = SchemaFiles.resolveVersion(packageRoot, APPROVED_REFS_SCHEMA);
                JsonSchemaVerifier.verify(schema, document);
            } catch (FileExpressionPlanException failure) {
                throw failure;
            } catch (JsonSchemaVerifier.SchemaValidationException invalid) {
                throw FileExpressionPlanException.wrap("ATT-FILE-PLAN-METADATA-INVALID", null, null, null,
                        stage, "Approved File-expression reference metadata failed schema validation", invalid);
            } catch (Exception failure) {
                throw FileExpressionPlanException.wrap("ATT-FILE-PLAN-METADATA-INVALID", null, null, null,
                        stage, "Approved File-expression reference metadata schema is unavailable", failure);
            }
        }

        private static String referenceEdgeKey(CompiledFileReference reference) {
            return reference.authoredPath() + "\0" + reference.sourceDirectory() + "\0" + reference.callSite();
        }

        private static Path resolveApprovedCallerDirectory(Path root, String sourceDirectoryRelative,
                                                           String logicalPath, String authored, String callSite)
                throws FileExpressionPlanException {
            try {
                Path sourceDirectory = root.resolve(resolvePortablePath(sourceDirectoryRelative, true)).normalize();
                if (!sourceDirectory.startsWith(root))
                    throw FileExpressionPlanException.io("ATT-FILE-PLAN-PATH-SCOPE", logicalPath, authored, callSite,
                            "FILE_PLAN_REBUILD", "Approved File-expression caller directory escapes its Package");
                if (!Files.isDirectory(sourceDirectory, LinkOption.NOFOLLOW_LINKS))
                    throw FileExpressionPlanException.io("ATT-FILE-PLAN-PATH-SCOPE", logicalPath, authored, callSite,
                            "FILE_PLAN_REBUILD", "Approved File-expression caller directory is unavailable");
                sourceDirectory = sourceDirectory.toRealPath().normalize();
                if (!sourceDirectory.startsWith(root))
                    throw FileExpressionPlanException.io("ATT-FILE-PLAN-PATH-SCOPE", logicalPath, authored, callSite,
                            "FILE_PLAN_REBUILD", "Approved File-expression caller directory escapes its Package");
                return sourceDirectory;
            } catch (FileExpressionPlanException failure) {
                throw failure;
            } catch (Exception failure) {
                throw FileExpressionPlanException.wrap("ATT-FILE-PLAN-PATH-SCOPE", logicalPath, authored, callSite,
                        "FILE_PLAN_REBUILD", "Approved File-expression caller directory is unavailable", failure);
            }
        }

        private static FileExpressionPlanException classifyRebuildCompileFailure(Exception failure,
                                                                                 String logicalPath,
                                                                                 String authored,
                                                                                 String callSite) {
            if (failure instanceof FileExpressionPlanException) return (FileExpressionPlanException) failure;
            if (failure instanceof ExpressionSyntaxException) {
                ExpressionSyntaxException invalid = (ExpressionSyntaxException) failure;
                return FileExpressionPlanException.wrap("ATT-FILE-PLAN-INVALID-EXPRESSION", logicalPath, authored, callSite,
                        "FILE_PLAN_REBUILD",
                        "Unable to compile approved file reference " + logicalPath
                                + " (expression offset " + invalid.offset() + ")", invalid);
            }
            String detail = failure.getMessage() == null ? "" : failure.getMessage();
            Throwable root = failure;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            if (detail.contains("escapes the package root")
                    || detail.contains("must be package-relative")
                    || detail.contains("Package resource is not a directory")
                    || detail.contains("source directory is unavailable"))
                return FileExpressionPlanException.wrap("ATT-FILE-PLAN-PATH-SCOPE", logicalPath, authored, callSite,
                        "FILE_PLAN_REBUILD", "Approved File-expression path is out of scope for " + logicalPath, failure);
            if (root instanceof java.nio.file.NoSuchFileException
                    || detail.contains("Package resource not found")
                    || detail.contains("Package resource is not a regular file")
                    || detail.contains("Unable to read package resource")
                    || detail.contains("not valid UTF-8")
                    || root instanceof java.io.IOException)
                return FileExpressionPlanException.wrap("ATT-FILE-PLAN-IO", logicalPath, authored, callSite,
                        "FILE_PLAN_REBUILD", "Unable to read approved file reference " + logicalPath, failure);
            if (detail.contains("not captured in the active Load snapshot"))
                return FileExpressionPlanException.wrap("ATT-FILE-PLAN-UNAPPROVED-REFERENCE", logicalPath, authored, callSite,
                        "FILE_PLAN_REBUILD", "Approved File-expression reference was not captured for " + logicalPath, failure);
            if (detail.contains("Nested file-content")
                    || detail.contains("Glob syntax")
                    || detail.contains("must be static")
                    || detail.contains("must be non-blank")
                    || detail.contains("Invalid file locator"))
                return FileExpressionPlanException.wrap("ATT-FILE-PLAN-INVALID-EXPRESSION", logicalPath, authored, callSite,
                        "FILE_PLAN_REBUILD", "Unable to compile approved file reference " + logicalPath, failure);
            return FileExpressionPlanException.wrap("ATT-FILE-PLAN-INTERNAL", logicalPath, authored, callSite,
                    "FILE_PLAN_REBUILD", "Unable to rebuild approved file reference " + logicalPath, failure);
        }

        private static Path resolvePortablePath(String value, boolean allowEmpty) throws IOException {
            if (value == null || (!allowEmpty && value.isEmpty()) || value.startsWith("/")
                    || value.indexOf('\\') >= 0 || value.indexOf(':') >= 0 || value.indexOf('\0') >= 0)
                throw new IOException("Compiled File-expression snapshot contains an invalid path");
            if (value.isEmpty()) return Paths.get("");
            Path relative;
            try { relative = Paths.get(value).normalize(); }
            catch (RuntimeException invalid) { throw new IOException("Compiled File-expression snapshot contains an invalid path", invalid); }
            if (relative.isAbsolute() || relative.startsWith("..")
                    || !relative.toString().replace('\\', '/').equals(value))
                throw new IOException("Compiled File-expression snapshot contains an unsafe path");
            return relative;
        }

        private static boolean portableClass(String name) {
            return name.equals(PortablePlan.class.getName())
                    || name.startsWith("att.template.FileExpressionResolver$")
                    || name.startsWith("att.template.ExpressionBlockEvaluator$")
                    || name.equals("java.lang.String") || name.equals("java.lang.Boolean")
                    || name.equals("java.lang.Integer") || name.equals("java.lang.Long")
                    || name.equals("java.lang.Number") || name.equals("java.util.ArrayList")
                    || name.equals("java.util.LinkedHashMap") || name.equals("java.util.HashMap")
                    || name.equals("java.math.BigDecimal") || name.equals("java.math.BigInteger")
                    || name.equals(byte[].class.getName())
                    || name.startsWith("[Latt.template.ExpressionBlockEvaluator$")
                    || name.equals("[Ljava.lang.Object;");
        }
    }

    private static final class PortablePlan implements java.io.Serializable {
        private static final long serialVersionUID = 1L;
        private final String authoredPath;
        private final String sourceDirectory;
        private final String file;
        private final String source;
        private final List<Segment> segments;
        private final boolean staticConstant;
        private final List<String> filePaths;
        private PortablePlan(String authoredPath, String sourceDirectory, String file, String source,
                             List<Segment> segments, boolean staticConstant, List<String> filePaths) {
            this.authoredPath = authoredPath; this.sourceDirectory = sourceDirectory; this.file = file;
            this.source = source; this.segments = segments; this.staticConstant = staticConstant; this.filePaths = filePaths;
        }
    }

    /**
     * Temporarily overrides Engine identity used when encoding/rebuilding approved File Expression refs.
     * Intended for tests that assert distinct build identities without repackaging {@code att-build.properties}.
     */
    public static AutoCloseable withApprovedRefsEngineIdentity(String product, String gitCommit) {
        final String previousProduct = APPROVED_REFS_ENGINE_PRODUCT.get();
        final String previousCommit = APPROVED_REFS_ENGINE_GIT_COMMIT.get();
        APPROVED_REFS_ENGINE_PRODUCT.set(product);
        APPROVED_REFS_ENGINE_GIT_COMMIT.set(gitCommit);
        return () -> {
            if (previousProduct == null) APPROVED_REFS_ENGINE_PRODUCT.remove();
            else APPROVED_REFS_ENGINE_PRODUCT.set(previousProduct);
            if (previousCommit == null) APPROVED_REFS_ENGINE_GIT_COMMIT.remove();
            else APPROVED_REFS_ENGINE_GIT_COMMIT.set(previousCommit);
        };
    }

    private static volatile String cachedCompilerCompatibilityDigest;

    static String approvedRefsEngineProduct() {
        String override = APPROVED_REFS_ENGINE_PRODUCT.get();
        if (override != null) return override;
        String property = System.getProperty("att.approvedRefs.engineProduct");
        if (property != null && !property.trim().isEmpty()) return property.trim();
        return Version.PRODUCT;
    }

    /**
     * Prefer a real {@code att.gitCommit} from packaged builds. When that value is a placeholder,
     * bind approved-refs metadata to a deterministic digest of this Engine CodeSource artifact
     * instead of emitting or accepting {@code unknown}.
     */
    static String approvedRefsEngineGitCommit() {
        String override = APPROVED_REFS_ENGINE_GIT_COMMIT.get();
        if (override != null) return override;
        String property = System.getProperty("att.approvedRefs.engineGitCommit");
        if (property != null && !property.trim().isEmpty()) return property.trim();
        String commit = Version.GIT_COMMIT;
        if (!untrustedEngineIdentity(commit)) return commit;
        return compilerCompatibilityIdentity();
    }

    static String compilerCompatibilityIdentity() {
        return "digest:" + compilerCompatibilityDigest();
    }

    static boolean untrustedEngineIdentity(String value) {
        if (value == null) return true;
        String trimmed = value.trim();
        return trimmed.isEmpty() || "unknown".equalsIgnoreCase(trimmed) || trimmed.startsWith("${");
    }

    /**
     * Fingerprints Engine compiler-relevant bytes by sorted entry name so a packed Engine jar,
     * an exploded Engine classes tree, a multi-module fat/local jar, and Tomcat {@code war:}
     * nested Engine libraries share one digest when {@code att.gitCommit} is a placeholder.
     * Absolute paths are excluded. Only Engine-owned packages/resources are hashed so Worker
     * fat jars and Server WEB-INF class trees do not pull in sibling ATT modules. Nested Tomcat
     * {@code war:}/{@code jar:} CodeSource URLs are opened without a {@code war} FileSystem
     * provider. Fails closed when unavailable.
     */
    private static String compilerCompatibilityDigest() {
        String cached = cachedCompilerCompatibilityDigest;
        if (cached != null) return cached;
        synchronized (FileExpressionResolver.class) {
            if (cachedCompilerCompatibilityDigest != null) return cachedCompilerCompatibilityDigest;
            try {
                URL location = engineCodeSourceLocation();
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                digest.update(APPROVED_REFS_SCHEMA.getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                digest.update(Version.PRODUCT.getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                updateDigestFromCodeSourceLocation(digest, location);
                cachedCompilerCompatibilityDigest = hex(digest.digest());
                return cachedCompilerCompatibilityDigest;
            } catch (RuntimeException failure) {
                throw failure;
            } catch (Exception failure) {
                throw new IllegalStateException("Unable to derive File Expression compiler compatibility digest", failure);
            }
        }
    }

    private static URL engineCodeSourceLocation() throws Exception {
        ProtectionDomain domain = FileExpressionResolver.class.getProtectionDomain();
        if (domain == null)
            throw new IllegalStateException("Engine ProtectionDomain is unavailable for approved-refs identity");
        CodeSource codeSource = domain.getCodeSource();
        if (codeSource == null)
            throw new IllegalStateException("Engine CodeSource is unavailable for approved-refs identity");
        URL location = codeSource.getLocation();
        if (location == null)
            throw new IllegalStateException("Engine CodeSource location is unavailable for approved-refs identity");
        return location;
    }

    /**
     * Digests Engine CodeSource bytes without requiring a {@code war} NIO provider. Tomcat
     * nested-jar {@code war:} locations ({@code *} or {@code ^} separators) are opened via the
     * outer WAR zip entry.
     */
    static void updateDigestFromCodeSourceLocation(MessageDigest digest, URL location) throws Exception {
        if (location == null)
            throw new IllegalStateException("Engine CodeSource location is unavailable for approved-refs identity");
        String protocol = location.getProtocol();
        if ("file".equalsIgnoreCase(protocol)) {
            Path path = Paths.get(location.toURI()).toRealPath(LinkOption.NOFOLLOW_LINKS);
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS))
                throw new IllegalStateException("Engine CodeSource path does not exist: " + path);
            updateDigestFromEngineArtifact(digest, path);
            return;
        }
        if ("jar".equalsIgnoreCase(protocol)) {
            updateDigestFromJarUrl(digest, location);
            return;
        }
        if (!"war".equalsIgnoreCase(protocol))
            throw new IllegalStateException("Unsupported Engine CodeSource protocol: " + protocol);
        updateDigestFromWarLocation(digest, location.toExternalForm());
    }

    private static void updateDigestFromWarLocation(MessageDigest digest, String external) throws Exception {
        NestedEngineArtifact nested = resolveNestedEngineArtifact(external);
        if (nested.directoryPrefix != null) {
            updateDigestFromNestedWarDirectory(digest, nested.container, nested.directoryPrefix);
            return;
        }
        updateDigestFromJarBytes(digest, nested.jarBytes);
    }

    private static final class NestedEngineArtifact {
        final Path container;
        final byte[] jarBytes;
        final String directoryPrefix;
        NestedEngineArtifact(Path container, byte[] jarBytes, String directoryPrefix) {
            this.container = container;
            this.jarBytes = jarBytes;
            this.directoryPrefix = directoryPrefix;
        }
    }

    private static NestedEngineArtifact resolveNestedEngineArtifact(String external) throws Exception {
        String remainder = external.substring(4);
        int separator = indexOfNestedArchiveSeparator(remainder);
        if (separator < 0)
            throw new IllegalStateException("Engine CodeSource nested location is missing an archive separator: " + external);
        String containerSpec = remainder.substring(0, separator);
        String entry = remainder.substring(separator + 2);
        while (entry.startsWith("/")) entry = entry.substring(1);
        if (!containerSpec.regionMatches(true, 0, "file:", 0, 5))
            throw new IllegalStateException("Engine CodeSource container must be a file URL: " + external);
        Path container = Paths.get(URI.create(containerSpec)).toRealPath(LinkOption.NOFOLLOW_LINKS);
        if (!Files.isRegularFile(container, LinkOption.NOFOLLOW_LINKS))
            throw new IllegalStateException("Engine CodeSource container is not a regular file: " + container);
        if (entry.isEmpty() || entry.endsWith("/"))
            return new NestedEngineArtifact(container, null, entry);
        if (!entry.endsWith(".jar"))
            throw new IllegalStateException("Engine CodeSource nested entry must be a jar or classes directory: " + entry);
        ZipFile zip = new ZipFile(container.toFile());
        try {
            ZipEntry zipEntry = zip.getEntry(entry);
            if (zipEntry == null || zipEntry.isDirectory())
                throw new IllegalStateException("Engine CodeSource nested jar is missing: " + entry);
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            InputStream input = zip.getInputStream(zipEntry);
            try {
                byte[] chunk = new byte[8192];
                int read;
                long total = 0;
                while ((read = input.read(chunk)) >= 0) {
                    total += read;
                    if (total > 128L * 1024L * 1024L)
                        throw new IOException("Engine CodeSource nested jar exceeds size limit");
                    buffer.write(chunk, 0, read);
                }
            } finally {
                input.close();
            }
            return new NestedEngineArtifact(container, buffer.toByteArray(), null);
        } finally {
            zip.close();
        }
    }

    private static int indexOfNestedArchiveSeparator(String remainder) {
        int star = remainder.indexOf("*/");
        int caret = remainder.indexOf("^/");
        int bang = remainder.indexOf("!/");
        int chosen = -1;
        if (star >= 0) chosen = star;
        if (caret >= 0 && (chosen < 0 || caret < chosen)) chosen = caret;
        if (bang >= 0 && (chosen < 0 || bang < chosen)) chosen = bang;
        return chosen;
    }

    /** Package-private for tests that assert jar and exploded trees with identical entries match. */
    static void updateDigestFromEngineArtifact(MessageDigest digest, Path artifact) throws IOException {
        if (Files.isRegularFile(artifact, LinkOption.NOFOLLOW_LINKS)) {
            updateDigestFromJarEntries(digest, artifact);
        } else if (Files.isDirectory(artifact, LinkOption.NOFOLLOW_LINKS)) {
            updateDigestFromClassTree(digest, artifact);
        } else {
            throw new IllegalStateException("Engine CodeSource is neither a jar nor a classes directory: " + artifact);
        }
    }

    private static void updateDigestFromJarBytes(MessageDigest digest, byte[] jarBytes) throws IOException {
        if (jarBytes == null || jarBytes.length == 0)
            throw new IllegalStateException("Engine CodeSource nested jar bytes are unavailable");
        Path temporary = Files.createTempFile("att-engine-codesource-", ".jar");
        try {
            Files.write(temporary, jarBytes);
            updateDigestFromJarEntries(digest, temporary);
        } finally {
            try { Files.deleteIfExists(temporary); } catch (IOException ignored) { }
        }
    }

    private static void updateDigestFromNestedWarDirectory(MessageDigest digest, Path war, String directoryPrefix)
            throws IOException {
        String prefix = directoryPrefix == null ? "" : directoryPrefix;
        while (prefix.startsWith("/")) prefix = prefix.substring(1);
        if (!prefix.isEmpty() && !prefix.endsWith("/")) prefix = prefix + "/";
        final List<String> names = new ArrayList<String>();
        final Map<String, byte[]> payloads = new LinkedHashMap<String, byte[]>();
        ZipFile zip = new ZipFile(war.toFile());
        try {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                String name = entry.getName().replace('\\', '/');
                if (name.startsWith("/")) name = name.substring(1);
                if (!prefix.isEmpty() && !name.startsWith(prefix)) continue;
                String relative = prefix.isEmpty() ? name : name.substring(prefix.length());
                if (!digestableEngineArtifactName(relative)) continue;
                names.add(relative);
                ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                InputStream input = zip.getInputStream(entry);
                try {
                    byte[] chunk = new byte[8192];
                    int read;
                    while ((read = input.read(chunk)) >= 0) buffer.write(chunk, 0, read);
                } finally {
                    input.close();
                }
                payloads.put(relative, buffer.toByteArray());
            }
        } finally {
            zip.close();
        }
        Collections.sort(names);
        if (names.isEmpty())
            throw new IllegalStateException("Engine CodeSource nested classes tree has no digestable artifacts: " + war);
        for (String name : names) {
            updateDigestFromNamedEntry(digest, name, new ByteArrayInputStream(payloads.get(name)));
        }
    }

    private static void updateDigestFromJarUrl(MessageDigest digest, URL location) throws Exception {
        URLConnection connection = location.openConnection();
        if (connection instanceof java.net.JarURLConnection) {
            java.net.JarURLConnection jarConnection = (java.net.JarURLConnection) connection;
            JarFile archive = jarConnection.getJarFile();
            updateDigestFromOpenJarFile(digest, archive);
            return;
        }
        String external = location.toExternalForm();
        int bang = external.indexOf("!/");
        if (bang > 0 && external.startsWith("jar:")) {
            String nested = external.substring(4, bang);
            if (nested.startsWith("file:")) {
                Path jar = Paths.get(URI.create(nested)).toRealPath(LinkOption.NOFOLLOW_LINKS);
                updateDigestFromJarEntries(digest, jar);
                return;
            }
            if (nested.startsWith("war:")) {
                updateDigestFromWarLocation(digest, nested);
                return;
            }
        }
        try (InputStream input = location.openStream(); JarInputStream jar = new JarInputStream(input)) {
            updateDigestFromJarInputStream(digest, jar);
        }
    }

    private static void updateDigestFromOpenJarFile(MessageDigest digest, JarFile archive) throws IOException {
        List<String> names = new ArrayList<String>();
        Enumeration<JarEntry> entries = archive.entries();
        while (entries.hasMoreElements()) {
            JarEntry entry = entries.nextElement();
            if (entry.isDirectory()) continue;
            String name = entry.getName().replace('\\', '/');
            if (digestableArtifactName(name)) names.add(name);
        }
        Collections.sort(names);
        if (names.isEmpty())
            throw new IllegalStateException("Engine CodeSource jar has no digestable artifacts");
        for (String name : names) {
            JarEntry entry = archive.getJarEntry(name);
            if (entry == null)
                throw new IOException("Engine CodeSource jar entry disappeared during digest: " + name);
            try (InputStream input = archive.getInputStream(entry)) {
                updateDigestFromNamedEntry(digest, name, input);
            }
        }
    }

    private static void updateDigestFromJarInputStream(MessageDigest digest, JarInputStream jar) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<String, byte[]>();
        for (JarEntry entry; (entry = jar.getNextJarEntry()) != null; ) {
            if (entry.isDirectory()) continue;
            String name = entry.getName().replace('\\', '/');
            if (!digestableArtifactName(name)) continue;
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = jar.read(buffer)) >= 0) bytes.write(buffer, 0, read);
            entries.put(name, bytes.toByteArray());
        }
        if (entries.isEmpty())
            throw new IllegalStateException("Engine CodeSource jar stream has no digestable artifacts");
        List<String> names = new ArrayList<String>(entries.keySet());
        Collections.sort(names);
        for (String name : names) {
            updateDigestFromNamedEntry(digest, name, new ByteArrayInputStream(entries.get(name)));
        }
    }

    private static boolean digestableArtifactName(String name) {
        return digestableEngineArtifactName(name);
    }

    /**
     * Engine-owned compiler inputs only. Sibling ATT modules that share a fat jar or
     * {@code WEB-INF/classes} tree ({@code att.worker}, {@code att.server}, CLI, …) are excluded
     * so Worker encode and Server/Tomcat rebuild agree. {@code att-build.properties} is omitted
     * because module resource filtering can stamp different buildTimes into the same logical
     * fat jar; product identity is already mixed into the digest prefix via {@link Version#PRODUCT}.
     */
    private static boolean digestableEngineArtifactName(String name) {
        if (name == null || name.isEmpty() || name.endsWith("/")) return false;
        String normalized = name.replace('\\', '/');
        while (normalized.startsWith("./")) normalized = normalized.substring(2);
        String fileName = normalized.substring(normalized.lastIndexOf('/') + 1);
        if (normalized.equals("att-schemas/catalog.yaml") || normalized.endsWith("/att-schemas/catalog.yaml")
                || (normalized.startsWith("att-schemas/") && fileName.endsWith(".schema.json"))
                || (normalized.contains("/att-schemas/") && fileName.endsWith(".schema.json")))
            return true;
        if (!fileName.endsWith(".class")) return false;
        if (normalized.equals("att/Version.class")) return true;
        return normalized.startsWith("att/api/")
                || normalized.startsWith("att/config/")
                || normalized.startsWith("att/core/")
                || normalized.startsWith("att/debug/")
                || normalized.startsWith("att/excel/")
                || normalized.startsWith("att/exec/")
                || normalized.startsWith("att/flow/")
                || normalized.startsWith("att/load/")
                || normalized.startsWith("att/logging/")
                || normalized.startsWith("att/report/")
                || normalized.startsWith("att/resource/")
                || normalized.startsWith("att/snapshot/")
                || normalized.startsWith("att/template/")
                || normalized.startsWith("att/testcase/")
                || normalized.startsWith("att/testdata/")
                || normalized.startsWith("att/validation/");
    }

    private static void updateDigestFromStream(MessageDigest digest, InputStream input) throws IOException {
        byte[] buffer = new byte[8192];
        int read;
        while ((read = input.read(buffer)) >= 0) digest.update(buffer, 0, read);
    }

    private static void updateDigestFromFile(MessageDigest digest, Path file) throws IOException {
        try (InputStream input = Files.newInputStream(file)) {
            updateDigestFromStream(digest, input);
        }
    }

    private static void updateDigestFromNamedEntry(MessageDigest digest, String relative, InputStream input)
            throws IOException {
        digest.update(relative.replace('\\', '/').getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
        updateDigestFromStream(digest, input);
        digest.update((byte) 0);
    }

    private static void updateDigestFromJarEntries(MessageDigest digest, Path jar) throws IOException {
        try (JarFile archive = new JarFile(jar.toFile())) {
            updateDigestFromOpenJarFile(digest, archive);
        }
    }

    private static void updateDigestFromClassTree(MessageDigest digest, Path root) throws IOException {
        final List<Path> entries = new ArrayList<Path>();
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                if (attributes.isSymbolicLink() || Files.isSymbolicLink(file))
                    throw new IOException("Engine CodeSource tree contains a symbolic link: " + file);
                if (!attributes.isRegularFile())
                    throw new IOException("Engine CodeSource tree contains an unsupported entry: " + file);
                String relative = root.relativize(file).toString().replace('\\', '/');
                if (digestableArtifactName(relative)) entries.add(file);
                return FileVisitResult.CONTINUE;
            }
        });
        Collections.sort(entries, new Comparator<Path>() {
            @Override public int compare(Path left, Path right) {
                return root.relativize(left).toString().replace('\\', '/')
                        .compareTo(root.relativize(right).toString().replace('\\', '/'));
            }
        });
        if (entries.isEmpty())
            throw new IllegalStateException("Engine CodeSource classes tree has no digestable artifacts: " + root);
        for (Path entry : entries) {
            String relative = root.relativize(entry).toString().replace('\\', '/');
            try (InputStream input = Files.newInputStream(entry)) {
                updateDigestFromNamedEntry(digest, relative, input);
            }
        }
    }

    private static void requireCompatibleEngineIdentity(String engineProduct, String engineGitCommit)
            throws FileExpressionPlanException {
        String runtimeProduct = approvedRefsEngineProduct();
        String runtimeCommit = approvedRefsEngineGitCommit();
        if (untrustedEngineIdentity(engineProduct) || untrustedEngineIdentity(engineGitCommit)
                || untrustedEngineIdentity(runtimeProduct) || untrustedEngineIdentity(runtimeCommit))
            throw FileExpressionPlanException.io("ATT-FILE-PLAN-ENGINE-INCOMPATIBLE", null, null, null,
                    "FILE_PLAN_REBUILD",
                    "Approved File-expression references require a trustworthy Engine product/build identity");
        if (!engineProduct.equals(runtimeProduct) || !engineGitCommit.equals(runtimeCommit))
            throw FileExpressionPlanException.io("ATT-FILE-PLAN-ENGINE-INCOMPATIBLE", null, null, null,
                    "FILE_PLAN_REBUILD",
                    "Approved File-expression references require Engine " + engineProduct + "/" + engineGitCommit
                            + " but this runtime is " + runtimeProduct + "/" + runtimeCommit);
    }

    /**
     * Typed File Expression plan failure for admission, archive verification, and Worker rebuild.
     * Public summaries stay safe; the causal chain remains available for protected logs.
     */
    public static final class FileExpressionPlanException extends IOException {
        public final String code;
        public final String logicalPath;
        public final String authoredPath;
        public final String callSite;
        public final String stage;

        private FileExpressionPlanException(String code, String logicalPath, String authoredPath, String callSite,
                                            String stage, String message, Throwable cause) {
            super(safeMessage(message, logicalPath, authoredPath, callSite, stage), cause);
            this.code = code == null ? "ATT-FILE-PLAN-INTERNAL" : code;
            this.logicalPath = logicalPath;
            this.authoredPath = authoredPath;
            this.callSite = callSite;
            this.stage = stage == null ? "FILE_PLAN" : stage;
        }

        public static FileExpressionPlanException io(String code, String logicalPath, String authoredPath,
                                                     String callSite, String stage, String message) {
            return new FileExpressionPlanException(code, logicalPath, authoredPath, callSite, stage, message, null);
        }

        public static FileExpressionPlanException wrap(String code, String logicalPath, String authoredPath,
                                                       String callSite, String stage, String message, Throwable cause) {
            return new FileExpressionPlanException(code, logicalPath, authoredPath, callSite, stage, message, cause);
        }

        public String publicSummary() {
            StringBuilder summary = new StringBuilder(getMessage());
            if (callSite != null && !callSite.isEmpty()) summary.append(" (call site ").append(bounded(callSite, 180)).append(')');
            return summary.toString();
        }

        public static FileExpressionPlanException find(Throwable value) {
            Set<Throwable> seen = Collections.newSetFromMap(new java.util.IdentityHashMap<Throwable, Boolean>());
            for (Throwable current = value; current != null && seen.add(current); current = current.getCause()) {
                if (current instanceof FileExpressionPlanException) return (FileExpressionPlanException) current;
            }
            return null;
        }

        private static String safeMessage(String message, String logicalPath, String authoredPath,
                                          String callSite, String stage) {
            StringBuilder text = new StringBuilder();
            if (message != null && !message.isEmpty()) text.append(message);
            else text.append("Approved File-expression plan handling failed");
            if (logicalPath != null && !logicalPath.isEmpty())
                text.append("; file=").append(bounded(logicalPath, 240));
            else if (authoredPath != null && !authoredPath.isEmpty())
                text.append("; authored=").append(bounded(authoredPath, 240));
            if (stage != null && !stage.isEmpty()) text.append("; stage=").append(stage);
            return text.toString();
        }

        private static String bounded(String value, int max) {
            if (value == null) return "";
            String sanitized = value.replace('\r', ' ').replace('\n', ' ');
            return sanitized.length() <= max ? sanitized : sanitized.substring(0, max);
        }
    }

    /** Value-free Action call site pointing at a deduplicated compiled plan. */
    public static final class CompiledFileReference {
        private final Path projectRoot;
        private final CompiledFilePlan plan;
        private final String callSite;
        private CompiledFileReference(Path projectRoot, CompiledFilePlan plan, String callSite) {
            this.projectRoot = projectRoot; this.plan = plan; this.callSite = callSite;
        }
        public String authoredPath() { return plan.authoredPath(); }
        public String sourceDirectory() {
            return projectRoot.relativize(plan.sourceDirectory()).toString().replace('\\', '/');
        }
        public String logicalPath() {
            return projectRoot.relativize(plan.file()).toString().replace('\\', '/');
        }
        public String sourceFingerprint() {
            try { return hex(MessageDigest.getInstance("SHA-256").digest(plan.source().getBytes(StandardCharsets.UTF_8))); }
            catch (Exception unavailable) { throw new IllegalStateException("Unable to fingerprint compiled File reference", unavailable); }
        }
        public String callSite() { return callSite; }
    }

    /** Value-free closure entry for dependency and freshness projections. */
    public static final class CompiledFileDependency {
        private final String authoredPath, sourceDirectory, logicalPath, sourceFingerprint;
        private CompiledFileDependency(String authoredPath, String sourceDirectory,
                                       String logicalPath, String sourceFingerprint) {
            this.authoredPath = authoredPath; this.sourceDirectory = sourceDirectory;
            this.logicalPath = logicalPath; this.sourceFingerprint = sourceFingerprint;
        }
        public String authoredPath() { return authoredPath; }
        public String sourceDirectory() { return sourceDirectory; }
        public String logicalPath() { return logicalPath; }
        public String sourceFingerprint() { return sourceFingerprint; }
    }

    public static final class Stats {
        private final long compiled, hits, misses, staticHits, evaluations, sourceBytes, renderedChars;
        public Stats(long compiled, long hits, long misses, long staticHits, long evaluations, long sourceBytes, long renderedChars) {
            this.compiled = compiled; this.hits = hits; this.misses = misses; this.staticHits = staticHits;
            this.evaluations = evaluations; this.sourceBytes = sourceBytes; this.renderedChars = renderedChars;
        }
        public long compiled() { return compiled; }
        public long hits() { return hits; }
        public long misses() { return misses; }
        public long staticHits() { return staticHits; }
        public long evaluations() { return evaluations; }
        public long sourceBytes() { return sourceBytes; }
        public long renderedChars() { return renderedChars; }
    }

    private static String hex(byte[] value) {
        StringBuilder result = new StringBuilder(value.length * 2);
        for (byte item : value) result.append(String.format("%02x", item & 255));
        return result.toString();
    }

    private static final class ResolvedFile { private final Path canonical; private ResolvedFile(Path canonical) { this.canonical = canonical; } }
    private static final class Reference {
        private final String authoredPath; private final Path sourceDirectory; private final String callSite;
        private Reference(String authoredPath, Path sourceDirectory, String callSite) {
            this.authoredPath = authoredPath; this.sourceDirectory = sourceDirectory; this.callSite = callSite;
        }
    }
    private static final class ReferenceKey {
        private final String authoredPath; private final Path sourceDirectory;
        private ReferenceKey(String authoredPath, Path sourceDirectory) { this.authoredPath = authoredPath; this.sourceDirectory = sourceDirectory.toAbsolutePath().normalize(); }
        private static ReferenceKey of(String authoredPath, Path sourceDirectory) { return new ReferenceKey(authoredPath, sourceDirectory); }
        @Override public boolean equals(Object value) { if (!(value instanceof ReferenceKey)) return false; ReferenceKey other = (ReferenceKey) value; return authoredPath.equals(other.authoredPath) && sourceDirectory.equals(other.sourceDirectory); }
        @Override public int hashCode() { return 31 * authoredPath.hashCode() + sourceDirectory.hashCode(); }
    }
    private static final class PlanKey {
        private final Path path; private final long size; private final long modified;
        private final String authoredPath; private final Path sourceDirectory;
        private PlanKey(Path path, long size, long modified, String authoredPath, Path sourceDirectory) {
            this.path = path; this.size = size; this.modified = modified;
            this.authoredPath = authoredPath; this.sourceDirectory = sourceDirectory;
        }
        private static PlanKey of(Path path, String authoredPath, Path sourceDirectory) throws Exception {
            return new PlanKey(path, Files.size(path), Files.getLastModifiedTime(path).toMillis(), authoredPath, sourceDirectory);
        }
        @Override public boolean equals(Object value) {
            if (!(value instanceof PlanKey)) return false;
            PlanKey other = (PlanKey) value;
            return size == other.size && modified == other.modified && path.equals(other.path)
                    && authoredPath.equals(other.authoredPath) && sourceDirectory.equals(other.sourceDirectory);
        }
        @Override public int hashCode() {
            int result = path.hashCode(); result = 31 * result + Long.valueOf(size).hashCode();
            result = 31 * result + Long.valueOf(modified).hashCode(); result = 31 * result + authoredPath.hashCode();
            return 31 * result + sourceDirectory.hashCode();
        }
    }
}
