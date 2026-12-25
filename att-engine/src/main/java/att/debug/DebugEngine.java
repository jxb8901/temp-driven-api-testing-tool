package att.debug;

import att.Version;
import att.config.FrameworkConfig;
import att.testcase.TestCaseDefinitionResolver.Selected;
import att.api.ExecutionEvent;
import att.template.DefaultBuiltInProvider;
import att.template.SequenceService;
import att.testdata.TestdataInputResolver;
import att.testdata.TestdataRegistry;
import att.config.RuntimeConfigPath;
import att.config.SchemaSupport;
import att.config.ToolConfig;
import att.config.YamlSupport;
import att.core.CaseExecutionLog;
import att.core.CaseRuntimeContext;
import att.core.ExecutionOptions;
import att.core.IdentifierValidator;
import att.core.ResultAggregator;
import att.core.ResultStatus;
import att.core.StageCaseData;
import att.core.TestCase;
import att.core.ValidationResult;
import att.exec.DbHelperExecutor;
import att.exec.MqHelperExecutor;
import att.exec.ToolInvoker;
import att.flow.FlowDefinition;
import att.flow.FlowRegistry;
import att.template.StageTemplate;
import att.template.StageTemplateLoader;
import att.template.ActionSource;
import att.template.DirectTool;
import att.template.UnifiedTemplateEngine;
import att.validation.DiagnosticCodes;
import att.validation.DiagnosticException;
import att.validation.JsonSchemaVerifier;
import att.validation.PackageValidator;

import org.yaml.snakeyaml.Yaml;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Runs one real Template, Flow, or Tool outside the Excel testcase loop. */
public final class DebugEngine {
    private static final String KEEP_DEFAULT_MARKER = "$attDebugKeepDefault";
    private final Path projectRoot;
    private final Path runtimeConfigPath;
    private final FrameworkConfig config;
    private final att.exec.MqTransport.Factory mqTransportFactory;
    private final boolean redactionEnabled;
    private final List<String> sensitivePaths, sensitiveFieldPatterns;

    public DebugEngine(Path projectRoot, FrameworkConfig config) {
        this(projectRoot, RuntimeConfigPath.infer(projectRoot, config), config, new att.exec.IbmMqClientFactory(), true,
                java.util.Collections.<String>emptyList(), java.util.Collections.<String>emptyList());
    }

    /** Injectable transport boundary for repeatable Debug integration tests. */
    public DebugEngine(Path projectRoot, FrameworkConfig config, att.exec.MqTransport.Factory mqTransportFactory) {
        this(projectRoot, RuntimeConfigPath.infer(projectRoot, config), config, mqTransportFactory, true,
                java.util.Collections.<String>emptyList(), java.util.Collections.<String>emptyList());
    }

    public DebugEngine(Path projectRoot, FrameworkConfig config, att.exec.MqTransport.Factory mqTransportFactory,
                       boolean redactionEnabled, List<String> sensitivePaths, List<String> sensitiveFieldPatterns) {
        this(projectRoot, RuntimeConfigPath.infer(projectRoot, config), config,
                mqTransportFactory, redactionEnabled, sensitivePaths, sensitiveFieldPatterns);
    }

    public DebugEngine(Path projectRoot, Path runtimeConfigPath, FrameworkConfig config,
                       att.exec.MqTransport.Factory mqTransportFactory, boolean redactionEnabled,
                       List<String> sensitivePaths, List<String> sensitiveFieldPatterns) {
        if (mqTransportFactory == null) throw new IllegalArgumentException("MQ transport factory is required");
        this.projectRoot = projectRoot.toAbsolutePath().normalize();
        this.runtimeConfigPath = RuntimeConfigPath.resolve(runtimeConfigPath, this.projectRoot);
        this.config = config;
        this.mqTransportFactory = mqTransportFactory;
        this.redactionEnabled = redactionEnabled;
        this.sensitivePaths = sensitivePaths == null ? java.util.Collections.<String>emptyList() : new ArrayList<String>(sensitivePaths);
        this.sensitiveFieldPatterns = sensitiveFieldPatterns == null ? java.util.Collections.<String>emptyList() : new ArrayList<String>(sensitiveFieldPatterns);
    }

    /** Reads and validates a Debug sidecar for in-memory Load promotion without executing the target. */
    public Map<String, Object> loadBootstrapInputForLoad(String type, String id) throws Exception {
        return loadBootstrapInputForLoad(targetOptions("load", type, id));
    }

    public Map<String, Object> loadBootstrapInputForLoad(ExecutionOptions options) throws Exception {
        DebugInput input = loadInput(options, options.debugTargetType(), options.debugTargetId(),
                att.core.ExecutionBootstrapVariables.Scope.LOAD);
        if (!input.testdataDescriptors.isEmpty())
            throw debugError("Debug-local testdata imports cannot be promoted by load --debug",
                    "Use a Load scenario with its own top-level testdata imports.");
        Map<String, Object> promoted = new LinkedHashMap<String, Object>();
        promoted.put("source", input.path);
        promoted.put("inputs", input.inputs);
        promoted.put("vars", input.vars);
        promoted.put("arguments", input.arguments);
        return promoted;
    }

    /** Validates one discovery candidate without creating output or executing a resource call. */
    public Path validateDiscoverableTarget(String type, String id) throws Exception {
        ExecutionOptions options = targetOptions("debug", type, id);
        Path sidecar = safeAutoInput(type, id);
        DebugInput input;
        if (Files.isRegularFile(sidecar) && !Files.isSymbolicLink(sidecar)) input = loadInput(options, type, id);
        else {
            Map<String, Object> empty = new LinkedHashMap<String, Object>();
            empty.put("schemaVersion", Version.DEBUG_SCHEMA);
            input = new DebugInput(sidecar, empty, type, id, config);
        }
        validateTargetInput(type, id, input);
        return Files.isRegularFile(sidecar) && !Files.isSymbolicLink(sidecar) ? sidecar : null;
    }

    /** Returns typed, redacted defaults for the selected Template, Flow, or Tool. */
    public Map<String, Object> projectDiscoverableInput(String type, String id) throws Exception {
        ExecutionOptions options = targetOptions("debug", type, id);
        Path sidecar = safeAutoInput(type, id);
        DebugInput input;
        if (Files.isRegularFile(sidecar) && !Files.isSymbolicLink(sidecar)) input = loadInput(options, type, id);
        else {
            Map<String, Object> empty = new LinkedHashMap<String, Object>();
            empty.put("schemaVersion", Version.DEBUG_SCHEMA);
            input = new DebugInput(sidecar, empty, type, id, config);
        }
        return projectInput(input, type, id);
    }

    /** Validates and safely projects a complete inline Debug input for a fixed logical target. */
    public Map<String, Object> validateInlineInput(String type, String id, Map<String, Object> values) throws Exception {
        if (values == null) throw new IllegalArgumentException("Debug input is required");
        ExecutionOptions options = targetOptions("debug", type, id).withInlineDebugInput(values);
        DebugInput input = loadInput(options, type, id);
        validateTargetInput(type, id, input);
        return projectInput(input, type, id);
    }

    /** Projects and validates only business values supported by a Load workload. */
    public Map<String, Object> projectLoadBusinessInput(String type, String id,
                                                        Map<String, Object> values) throws Exception {
        if (!"template".equals(type) && !"flow".equals(type) && !"tool".equals(type))
            throw new IllegalArgumentException("Quick Load target must be a Template, Flow, or Tool");
        DebugInput input;
        if (values == null) {
            Path sidecar = safeAutoInput(type, id);
            if (Files.isRegularFile(sidecar) && !Files.isSymbolicLink(sidecar)) {
                input = loadInput(targetOptions("load", type, id), type, id,
                        att.core.ExecutionBootstrapVariables.Scope.LOAD);
            } else {
                Map<String, Object> empty = new LinkedHashMap<String, Object>();
                empty.put("schemaVersion", Version.DEBUG_SCHEMA);
                input = new DebugInput(sidecar, empty, type, id, config);
            }
        } else {
            Map<String, Object> submitted = objectMap(values);
            if (!submitted.containsKey("schemaVersion")) submitted.put("schemaVersion", Version.DEBUG_SCHEMA);
            input = loadInput(targetOptions("load", type, id).withInlineDebugInput(submitted), type, id,
                    att.core.ExecutionBootstrapVariables.Scope.LOAD);
        }
        Map<String, Object> business = new LinkedHashMap<String, Object>();
        business.put("inputs", input.inputs);
        if ("tool".equals(type)) business.put("arguments", input.arguments);
        else business.put("vars", input.vars);
        Map<String, Object> projection = new LinkedHashMap<String, Object>();
        boolean[] redacted = new boolean[] { false };
        projection.put("input", safeFormValue(business, null, "", redacted));
        projection.put("redacted", Boolean.valueOf(redacted[0]));
        projection.put("normalizedInput", business);
        projection.put("debugLocalTestdataOmitted", Boolean.valueOf(!input.testdataDescriptors.isEmpty()));
        return projection;
    }

    /** Returns a redacted projection for safe Load scenario previews. */
    public Map<String, Object> projectSafeValue(Object value) {
        boolean[] redacted = new boolean[] { false };
        Map<String, Object> projection = new LinkedHashMap<String, Object>();
        projection.put("value", safeFormValue(value, null, "", redacted));
        projection.put("redacted", Boolean.valueOf(redacted[0]));
        return projection;
    }

    /** Reports whether persisting this value would retain a classified secret or private value. */
    public boolean containsSensitiveValue(Object value) {
        return containsSensitiveValue(value, null, "");
    }

    private boolean containsSensitiveValue(Object value, String key, String path) {
        if (isKeepDefaultMarker(value)) return false;
        if (key != null && (sensitiveFormKey(key) || matchesConfiguredSensitivePath(path) || matchesConfiguredSensitiveField(key))
                && hasValue(value)) return true;
        if (value instanceof Map) {
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                String childKey = String.valueOf(entry.getKey());
                if (containsSensitiveValue(entry.getValue(), childKey, pointer(path, childKey))) return true;
            }
            return false;
        }
        if (value instanceof Iterable) {
            int index = 0;
            for (Object item : (Iterable<?>) value) {
                if (containsSensitiveValue(item, null, pointer(path, String.valueOf(index++)))) return true;
            }
            return false;
        }
        return value instanceof String && !scrub((String) value).equals(value);
    }

    private static boolean hasValue(Object value) {
        if (value == null) return false;
        if (value instanceof CharSequence) return ((CharSequence) value).length() > 0;
        if (value instanceof Map) {
            for (Object child : ((Map<?, ?>) value).values()) if (hasValue(child)) return true;
            return false;
        }
        if (value instanceof Iterable) {
            for (Object child : (Iterable<?>) value) if (hasValue(child)) return true;
            return false;
        }
        return true;
    }

    private static boolean isKeepDefaultMarker(Object value) {
        if (!(value instanceof Map) || ((Map<?, ?>) value).size() != 1) return false;
        return ((Map<?, ?>) value).get(KEEP_DEFAULT_MARKER) instanceof String;
    }

    private void validateTargetInput(String type, String id, DebugInput input) throws Exception {
        ResolvedTarget resolved = resolveTarget(type, id, input);
        StageCaseData stage = input.stage(resolved.source.name());
        TestCase testCase = syntheticCase(type, id, input, stage);
        if ("template".equals(type) || "flow".equals(type)) {
            UnifiedTemplateEngine bootstrapEngine = new UnifiedTemplateEngine(null, null, null, null,
                    new att.template.DefaultBuiltInProvider(new att.template.SequenceService()));
            att.core.ExecutionBootstrapVariables.validate(input.vars, bootstrapEngine, input.inputs, input.path,
                    "vars", DiagnosticCodes.DEBUG_INVALID, att.core.ExecutionBootstrapVariables.Scope.DEBUG);
        }
        new PackageValidator(projectRoot, config, runtimeConfigPath).validateDebugTarget(resolved.source, testCase, stage,
                resolved.flows, input.path, "debug", input.inputs, input.vars, input.testdataDescriptors);
    }

    private Map<String, Object> projectInput(DebugInput input, String type, String id) {
        Map<String, Object> projected = new LinkedHashMap<String, Object>(input.root);
        projected.put("schemaVersion", Version.DEBUG_SCHEMA);
        projected.put("inputs", input.inputs);
        if ("tool".equals(type)) {
            projected.remove("vars");
            projected.remove("tools");
            projected.put("arguments", input.arguments);
        } else {
            projected.remove("arguments");
            projected.remove("tools");
            projected.put("vars", input.vars);
        }
        boolean[] redacted = new boolean[] { false };
        Object safe = safeFormValue(projected, null, "", redacted);
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("input", safe);
        result.put("redacted", Boolean.valueOf(redacted[0]));
        result.put("target", targetTypeAndId(type, id));
        result.put("normalizedInput", projected);
        return result;
    }

    private Map<String, Object> targetTypeAndId(String type, String id) {
        Map<String, Object> target = new LinkedHashMap<String, Object>();
        target.put("type", type);
        target.put("id", id);
        return target;
    }

    private Object safeFormValue(Object value, String key, String path, boolean[] redacted) {
        if (key != null && (sensitiveFormKey(key) || configuredSensitivePath(path) || configuredSensitiveField(key)))
            return keepDefault(path, redacted);
        if (value instanceof Map) {
            Map<String, Object> safe = new LinkedHashMap<String, Object>();
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                String childKey = String.valueOf(entry.getKey());
                safe.put(childKey, safeFormValue(entry.getValue(), childKey, pointer(path, childKey), redacted));
            }
            return safe;
        }
        if (value instanceof Iterable) {
            List<Object> safe = new ArrayList<Object>();
            int index = 0;
            for (Object item : (Iterable<?>) value) safe.add(safeFormValue(item, null, pointer(path, String.valueOf(index++)), redacted));
            return safe;
        }
        if (value instanceof String) {
            if ("/schemaVersion".equals(path) || ((String) value).isEmpty()) return value;
            String safe = scrub((String) value);
            if (!safe.equals(value)) return keepDefault(path, redacted);
            return redactionEnabled && !isAttExpression((String) value) ? keepDefault(path, redacted) : value;
        }
        if (value != null) return redactionEnabled ? keepDefault(path, redacted) : value;
        return value;
    }

    private static boolean isAttExpression(String value) {
        return value.matches("(?:\\$\\{[^{}]+}|#\\{[^{}]+}|@\\{[^{}]+}|&\\{[^{}]+})");
    }

    private boolean configuredSensitivePath(String path) {
        return redactionEnabled && matchesConfiguredSensitivePath(path);
    }

    private boolean matchesConfiguredSensitivePath(String path) {
        String normalized = path.toLowerCase(java.util.Locale.ROOT);
        for (String configured : sensitivePaths) {
            String candidate = configured.toLowerCase(java.util.Locale.ROOT);
            if (candidate.equals(normalized)) return true;
            if (candidate.indexOf('*') >= 0) {
                String regex = java.util.regex.Pattern.quote(candidate).replace("\\Q*\\E", ".*");
                if (normalized.matches(regex)) return true;
            }
        }
        return false;
    }

    private boolean configuredSensitiveField(String key) {
        return redactionEnabled && matchesConfiguredSensitiveField(key);
    }

    private boolean matchesConfiguredSensitiveField(String key) {
        for (String expression : sensitiveFieldPatterns) {
            try { if (java.util.regex.Pattern.compile(expression, java.util.regex.Pattern.CASE_INSENSITIVE).matcher(key).matches()) return true; }
            catch (RuntimeException ignored) { /* Configuration parsing validates patterns. */ }
        }
        return false;
    }

    private String scrub(String value) {
        String result = value.replace(projectRoot.toString(), "[package]");
        result = result.replaceAll("(?i)(authorization\\s*[:=]\\s*(?:basic|bearer)\\s+)[^\\s,;]+", "$1[REDACTED]");
        result = result.replaceAll("(?i)(password|passwd|token|secret|credential|api[_-]?key|access[_-]?key)(?:\\s*[:=]\\s*|\\s+(?:is\\s+)?)(\"[^\"]*\"|'[^']*'|[^\\s,;]+)", "$1=[REDACTED]");
        result = result.replaceAll("(://)[^/@\\s:]+:[^/@\\s]+@", "$1[REDACTED]@");
        result = result.replaceAll("-----BEGIN [^-]+PRIVATE KEY-----[\\s\\S]*?-----END [^-]+PRIVATE KEY-----", "[REDACTED PRIVATE KEY]");
        return result;
    }

    private Map<String, Object> keepDefault(String path, boolean[] redacted) {
        redacted[0] = true;
        Map<String, Object> marker = new LinkedHashMap<String, Object>();
        marker.put(KEEP_DEFAULT_MARKER, path);
        return marker;
    }

    private static String pointer(String parent, String component) {
        return parent + "/" + component.replace("~", "~0").replace("/", "~1");
    }

    private static boolean sensitiveFormKey(String key) {
        String normalized = key.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]", "");
        return normalized.contains("password") || normalized.contains("passwd") || normalized.contains("token")
                || normalized.contains("secret") || normalized.contains("credential") || normalized.equals("authorization")
                || normalized.contains("apikey") || normalized.contains("accesskey") || normalized.contains("clientid")
                || normalized.contains("username") || normalized.contains("privatekey") || normalized.contains("identityfile")
                || normalized.equals("jdbcurl") || normalized.contains("cookie") || normalized.equals("headers")
                || normalized.equals("header") || normalized.equals("url") || normalized.equals("host")
                || normalized.equals("hostname") || normalized.equals("port") || normalized.equals("endpoint")
                || normalized.equals("queue") || normalized.equals("channel") || normalized.equals("address")
                || normalized.matches(".*(account(number|id|no|code)?|email|phone|mobile|ssn|nationalid|passport|dateofbirth|birthdate|taxid|creditcard|cardnumber|cvv|iban|routingnumber).*");
    }

    /** Returns the exact optional sidecar path used by Debug auto-discovery. */
    public Path discoverableInputPath(String type, String id) throws Exception {
        return autoInput(type, id);
    }

    /** Validates a sidecar using the exact Load promotion path, not standalone Debug root availability. */
    public Path validateDiscoverableTargetForLoad(String type, String id,
                                                  Map<String, Object> quickLoadPolicy) throws Exception {
        ExecutionOptions options = targetOptions("load", type, id);
        Map<String, Object> promoted = loadBootstrapInputForLoad(options);
        att.load.LoadScenario scenario = new att.load.LoadScenarioLoader(projectRoot).fromDebugInput(
                (Path) promoted.get("source"), type, id, DebugInput.map(promoted.get("inputs")),
                DebugInput.map(promoted.get("vars")), DebugInput.map(promoted.get("arguments")),
                quickLoadPolicy, options);
        att.load.LoadTarget target = new att.load.LoadTargetResolver(projectRoot, config).resolve(scenario);
        new att.load.LoadTargetValidator(projectRoot, config).validate(scenario, target);
        return (Path) promoted.get("source");
    }

    public Result run(ExecutionOptions options) throws Exception {
        return run(options, null);
    }

    public Result run(ExecutionOptions options, att.core.PerformanceProfile performanceProfile) throws Exception {
        return run(options, performanceProfile, null, null);
    }

    private TestCase nativeCase(Selected item) {
        Integer row = item.source.row();
        Integer index = item.source.recordIndex();
        return new TestCase(row != null ? row : index == null ? 1 : index + 1,
                item.definitionId, item.source.sheet() == null ? "inline" : item.source.sheet(),
                item.id.substring(item.definitionId.length() + 1), item.tags,
                item.inputs, null, "");
    }

    private DebugInput nativeInput(Selected item) {
        return new DebugInput(projectRoot.resolve(item.source.sourceReference()),
                Collections.<String,Object>singletonMap("inputs", item.inputs), "flow", item.flowId, config);
    }

    public void validateCase(Selected item) throws Exception {
        DebugInput input = nativeInput(item);
        ResolvedTarget target = resolveTarget("flow", item.flowId, input);
        new PackageValidator(projectRoot, config, runtimeConfigPath).validateDebugTarget(target.source,
                nativeCase(item), null, target.flows, input.path, "testcase", item.inputs, input.vars, input.testdataDescriptors);
    }

    /** One definition per RUN. Only counters, allocation and the enclosing identity span Cases. */
    public final class NativeRun {
        private final ExecutionOptions options;
        private final Path directory;
        private final Instant started;
        private final DefaultBuiltInProvider builtIns = new DefaultBuiltInProvider(new SequenceService());
        private final TestdataInputResolver allocator = new TestdataInputResolver(
                new TestdataRegistry(projectRoot, config.testdataDescriptors(), Collections.<Path>emptyList()));

        public NativeRun(ExecutionOptions options, Path directory, Instant started) {
            this.options = options;
            this.directory = directory;
            this.started = started;
        }

        public Result runCase(Selected item) throws Exception {
            return run(options, null, item, this);
        }
    }

    private static void caseEvent(ExecutionOptions options, Selected item, String executionId,
                                  String event, String status, Long duration, String message) {
        if (!options.hasObserver()) return;
        Map<String,Object> data = new LinkedHashMap<>();
        data.put("executionId", executionId);
        if (event != null) data.put("event", event);
        options.emitEvent(new ExecutionEvent(event == null ? ExecutionEvent.Type.CASE_LOG : ExecutionEvent.Type.PROGRESS,
                options.runId(), item.id, null, null, status, duration, message, data));
    }

    private Result run(ExecutionOptions options, att.core.PerformanceProfile performanceProfile, Selected item, NativeRun batch) throws Exception {
        config.requireExecutionConfig();
        String target = options.debugTargetType() + ":" + safeConsoleIdentity(options.debugTargetId());
        att.core.ConsoleCancellationHook cancellation = new att.core.ConsoleCancellationHook(new Runnable() {
            @Override public void run() { options.emitEvent(new att.api.ExecutionEvent(att.api.ExecutionEvent.Type.STATUS,
                    null,null,null,null,"CANCELLED",null,null,java.util.Collections.<String,Object>singletonMap("target",target))); }
        });
        try { return runInternal(options, performanceProfile, item, batch); }
        finally { cancellation.close(); }
    }

    private ExecutionOptions targetOptions(String command, String type, String id) {
        return ExecutionOptions.forApi(command, runtimeConfigPath, config.environment(),
                Collections.<Path>emptyList(), null, Collections.<String>emptySet(), Collections.<String>emptySet(),
                Collections.<String>emptySet(), null, false, false, false, false, null, "selected", type, id,
                null, false, null, null, null, null, null, null, null, null, null, null,
                Collections.<String>emptyList());
    }

    private Result runInternal(ExecutionOptions options, att.core.PerformanceProfile performanceProfile, Selected item, NativeRun batch) throws Exception {
        Instant started = Instant.now();
        String targetType = options.debugTargetType();
        String targetId = options.debugTargetId();
        if (options.unsafeFailureDetails()) options.emitEvent(new att.api.ExecutionEvent(att.api.ExecutionEvent.Type.WARNING,
                null,null,null,null,"UNSAFE_FAILURE_DETAILS",null,
                "[ATT WARNING] --unsafe-failure-details is enabled: collector diagnostics may expose local data. Configured secrets remain redacted. Use only with trusted local data.",
                java.util.Collections.<String,Object>emptyMap()));
        long outputSetupPhase = performanceProfile == null ? 0L : performanceProfile.begin();
        Path debugDirectory = item == null ? createDebugDirectory(options, targetType, targetId, started)
                : Files.createDirectory(batch.directory.resolve("case-" + java.util.UUID.randomUUID()));
        String executionId = debugDirectory.getFileName().toString();
        Path artifacts = debugDirectory.resolve("artifacts");
        Path logPath = debugDirectory.resolve("case.log");
        Path resultPath = debugDirectory.resolve("result.yaml");
        Files.createDirectories(artifacts);
        if (performanceProfile != null) performanceProfile.end("debugOutputSetupMs", outputSetupPhase);

        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("schemaVersion", Version.DEBUG_SCHEMA);
        Map<String, Object> target = new LinkedHashMap<String, Object>();
        target.put("type", targetType);
        target.put("id", targetId);
        result.put("target", target);
        result.put(item == null ? "debugId" : "executionId", debugDirectory.getFileName().toString());
        result.put("outputDirectory", att.core.PathPresentation.displayPath(debugDirectory, projectRoot));
        result.put("log", att.core.PathPresentation.displayPath(logPath, projectRoot));
        result.put("artifacts", att.core.PathPresentation.displayPath(artifacts, projectRoot));
        result.put("failureDetailMode", options.unsafeFailureDetails() ? "local-unsafe" : "safe-default");

        DebugInput input = null;
        CaseRuntimeContext context = null;
        CaseExecutionLog log = null;
        DbHelperExecutor db = null;
        att.exec.HttpHelperExecutor http = null;
        boolean caseStarted = false;
        boolean stageStarted = false;
        boolean stageFinished = false;
        ResultStatus status = ResultStatus.ERROR;
        int exitCode = 3;
        DiagnosticException diagnostic = null;
        List<ValidationResult> actionResults = new ArrayList<ValidationResult>();

        try {
            if (item != null) {
                caseEvent(options, item, executionId, "CASE_STARTED", "START", null, null);
            } else if (options.hasObserver()) {
                Map<String,Object> eventData=new LinkedHashMap<String,Object>(); eventData.put("event","DEBUG_STARTED");
                eventData.put("targetType",targetType); eventData.put("targetId",targetId);
                eventData.put("input",options.inlineDebugInput()!=null?"inline":options.debugInput()==null?"auto":logicalInputName(options.debugInput()));
                eventData.put("output",att.core.PathPresentation.displayPath(debugDirectory,projectRoot));
                options.emitEvent(new att.api.ExecutionEvent(att.api.ExecutionEvent.Type.DEBUG,debugDirectory.getFileName().toString(),null,null,null,"START",null,null,eventData));
            }
            java.util.function.Consumer<String> mirror = null;
            if (options.hasObserver()) {
                if (item == null) {
                    String identity = "debug:" + targetType + ":" + targetId;
                    mirror = new att.core.CaseLogConsoleMirror(identity,
                            text -> options.emitCaseLog(executionId, identity, text));
                } else {
                    // The Worker formatter adds the Case prefix from the structured event.
                    mirror = text -> caseEvent(options, item, executionId, null, null, null, text);
                }
            }
            log = new CaseExecutionLog(logPath, config.caseLogYamlAnchors(), mirror);
            log.setProjectRoot(projectRoot);
            long inputLoadPhase = performanceProfile == null ? 0L : performanceProfile.begin();
            try { input = item == null ? loadInput(options, targetType, targetId) : nativeInput(item); }
            finally { if (performanceProfile != null) performanceProfile.end("debugInputLoadMs", inputLoadPhase); }
            result.put("input", options.inlineDebugInput()!=null?"inline":att.core.PathPresentation.displayPath(input.path, projectRoot));
            long targetResolvePhase = performanceProfile == null ? 0L : performanceProfile.begin();
            ResolvedTarget resolved;
            try { resolved = resolveTarget(targetType, targetId, input); }
            finally { if (performanceProfile != null) performanceProfile.end("debugTargetResolveMs", targetResolvePhase); }
            StageCaseData stage = item == null ? input.stage(resolved.source.name()) : null;
            TestCase testCase = item == null ? syntheticCase(targetType, targetId, input, stage) : nativeCase(item);
            String mode = item == null ? "debug" : "testcase";
            if (item != null) {
                result.put("caseId", item.id);
                result.put("source", item.source.toMap());
            }
            if ("tool".equals(targetType))
                att.testdata.TestdataSyntax.rejectDirectReferences(input.arguments, "Debug Tool arguments");
            UnifiedTemplateEngine bootstrapEngine = new UnifiedTemplateEngine(null, null, null, null,
                    new att.template.DefaultBuiltInProvider(new att.template.SequenceService()));
            att.core.ExecutionBootstrapVariables.validate(input.vars, bootstrapEngine, input.inputs, input.path,
                    "vars", DiagnosticCodes.DEBUG_INVALID, att.core.ExecutionBootstrapVariables.Scope.DEBUG);
            if (item == null && options.hasObserver()) {
                Map<String,Object> eventData=new LinkedHashMap<String,Object>(); eventData.put("event","DEBUG_INPUT_RESOLVED");
                eventData.put("targetType",targetType); eventData.put("targetId",targetId);
                eventData.put("resolved",options.inlineDebugInput()!=null?"inline":att.core.PathPresentation.displayPath(input.path,projectRoot));
                options.emitEvent(new att.api.ExecutionEvent(att.api.ExecutionEvent.Type.DEBUG,debugDirectory.getFileName().toString(),
                        testCase.caseId(),null,null,"INPUT_RESOLVED",null,null,eventData));
            }

            long validationPhase = performanceProfile == null ? 0L : performanceProfile.begin();
            try {
                new PackageValidator(projectRoot, config, runtimeConfigPath).validateDebugTarget(resolved.source, testCase, stage,
                        resolved.flows, input.path, mode, testCase.caseData(), input.vars, input.testdataDescriptors);
            } finally { if (performanceProfile != null) performanceProfile.end("debugValidationMs", validationPhase); }

            long contextSetupPhase = performanceProfile == null ? 0L : performanceProfile.begin();
            try {
                context = new CaseRuntimeContext(testCase, artifacts, executionId,
                        batch == null ? executionId : options.runId(),
                        batch == null ? debugDirectory : batch.directory, logPath, mode,
                        started.toString(), batch == null ? started.toString() : batch.started.toString());
                context.setProject(projectRoot);
                context.setUnsafeFailureDetails(options.unsafeFailureDetails());
                context.setSourceMetadata(item == null ? "debug" : "testcase", options.inlineDebugInput() == null ? input.path : null, testCase.caseId());
                context.setTargetMetadata(targetType, targetId);
                if ("template".equals(targetType))
                    context.setTemplateMetadata(resolved.source.name(), resolved.source.directory());
                context.put("CASE.environment", config.environment());
                context.put("CASE.failureDetailMode", options.unsafeFailureDetails() ? "local-unsafe" : "safe-default");
                TestdataInputResolver testdata = batch == null
                        ? new TestdataInputResolver(new TestdataRegistry(projectRoot, config.testdataDescriptors(),
                                input.testdataDescriptors, "debug-local"))
                        : batch.allocator.forExecutionScope(item.id);
                context.replaceInputValues(testdata.resolve(testCase.caseData(), context, null, null));
                if ("template".equals(targetType) || "flow".equals(targetType))
                    att.core.ExecutionBootstrapVariables.evaluate(input.vars, context, bootstrapEngine,
                            att.core.ExecutionBootstrapVariables.Scope.DEBUG);
                if (stage != null) stage = new StageCaseData(stage.key(), stage.templateName(),
                        testdata.resolve(stage.values(), context, null, null));
                if (!testdata.selectionEvidence().isEmpty())
                    context.put("CASE.testdataSelections", testdata.selectionEvidence());
                if (item == null) context.put("CASE.debugInput", options.inlineDebugInput() == null
                        ? context.logicalPackageName(input.path) : "inline");
                Map<String, Object> debugHeader = new LinkedHashMap<String, Object>();
                debugHeader.put("target", target);
                debugHeader.put("input", options.inlineDebugInput() == null ? logicalInputName(input.path) : "inline");
                debugHeader.put("caseId", testCase.caseId());
                log.append(item == null ? "DEBUG TARGET" : "CASE", debugHeader);
                context.beginTarget(stage, resolved.source);
                stageStarted = true;
            } finally { if (performanceProfile != null) performanceProfile.end("debugContextSetupMs", contextSetupPhase); }

            long resourceSetupPhase = performanceProfile == null ? 0L : performanceProfile.begin();
            UnifiedTemplateEngine engine;
            try {
                db = new DbHelperExecutor(projectRoot, config);
                db.beginCase();
                caseStarted = true;
                ToolInvoker toolInvoker = new ToolInvoker(projectRoot, config);
                MqHelperExecutor mq = new MqHelperExecutor(projectRoot, config, mqTransportFactory);
                http = new att.exec.HttpHelperExecutor(projectRoot, config);
                engine = new UnifiedTemplateEngine(toolInvoker, db, mq, http,
                        batch == null ? new DefaultBuiltInProvider(new SequenceService()) : batch.builtIns);
            } finally { if (performanceProfile != null) performanceProfile.end("debugResourceSetupMs", resourceSetupPhase); }
            long executionPhase = performanceProfile == null ? 0L : performanceProfile.begin();
            try {
                actionResults.addAll(new att.template.StageTemplateRunner(engine, resolved.flows, performanceProfile)
                        .executeTarget(stage == null ? "CASE" : stage.key(), item == null ? "debugFlow" : "caseFlow", resolved.source, context, log));
                actionResults.addAll(db.finishCase(context, log));
            } finally { if (performanceProfile != null) performanceProfile.end("debugExecutionMs", executionPhase); }
            status = ResultAggregator.aggregate(statuses(actionResults));
            exitCode = ResultAggregator.exitCode(status);
            context.put("CASE.status", status.name());
            context.put("CASE.durationMs", Duration.between(started, Instant.now()).toMillis());
            context.finishTarget(status.name(), Duration.between(started, Instant.now()).toMillis());
            stageFinished = true;
        } catch (DiagnosticException e) {
            diagnostic = e.withDetail(executionDetail(item, options, input, targetType, targetId));
            status = ResultStatus.INVALID;
            exitCode = 2;
            if (context != null) context.put("CASE.status", status.name());
            appendError(log, diagnostic, item);
        } catch (IllegalArgumentException e) {
            DiagnosticException typed = DiagnosticException.find(e);
            diagnostic = (typed == null
                    ? new DiagnosticException(item == null ? DiagnosticCodes.DEBUG_INVALID : DiagnosticCodes.TESTCASE_INVALID,
                    item == null ? "Invalid debug target" : "Invalid Native Case", e.getMessage(),
                    null, item == null ? "debug" : "testcase", null, null, null, targetId, null,
                    "Correct the target, sidecar schema, or selected dependency input.", e)
                    : typed).withDetail(executionDetail(item, options, input, targetType, targetId));
            status = ResultStatus.INVALID;
            exitCode = 2;
            if (context != null) context.put("CASE.status", status.name());
            appendError(log, diagnostic, item);
        } catch (Exception e) {
            diagnostic = new DiagnosticException(DiagnosticCodes.RUN_FAILED, item == null ? "Debug execution failed" : "Case execution failed",
                    e.getMessage(), null, item == null ? "debug" : "testcase", null, null, null, targetId, null,
                    "Inspect case.log and artifacts; use --quiet to suppress live progress.", e)
                    .withDetail(executionDetail(item, options, input, targetType, targetId));
            status = ResultStatus.ERROR;
            exitCode = 3;
            if (context != null) context.put("CASE.status", status.name());
            appendError(log, diagnostic, item);
            if (caseStarted && db != null) db.abortCase();
        } finally {
            long finalizationPhase = performanceProfile == null ? 0L : performanceProfile.begin();
            try {
                if (context != null) {
                    context.put("CASE.durationMs", Duration.between(started, Instant.now()).toMillis());
                    if (stageStarted && !stageFinished) {
                        try { context.finishTarget(status.name(), Duration.between(started, Instant.now()).toMillis()); } catch (Exception ignored) { }
                    }
                    try { Files.write(artifacts.resolve("case.yaml"), log.protectSnapshotText(new Yaml().dump(att.security.SecretProtection.value(att.core.PathPresentation.displayStructure(context.caseTree(), projectRoot)))).getBytes(StandardCharsets.UTF_8)); }
                    catch (Exception ignored) { /* result.yaml still records the primary outcome */ }
                }
                if (log != null) try { log.close(); } catch (Exception ignored) { }
                if (db != null) db.close();
                if (http != null) http.close();
            } finally {
                if (performanceProfile != null) performanceProfile.end("debugFinalizationMs", finalizationPhase);
            }
        }

        long durationMs = Duration.between(started, Instant.now()).toMillis();
        result.put("status", status.name());
        result.put("exitCode", Integer.valueOf(exitCode));
        result.put("durationMs", Long.valueOf(durationMs));
        if (item == null) result.put("caseId", "DEBUG." + targetType + "." + safeRowId(targetId));
        result.put("actions", actionMaps(actionResults));
        if (context != null) result.put("case", att.core.PathPresentation.displayStructure(context.caseTree(), projectRoot));
        if (diagnostic != null) result.put("diagnostic", diagnostic.toDiagnostic().toMap());
        long resultPersistencePhase = performanceProfile == null ? 0L : performanceProfile.begin();
        Files.write(resultPath, new Yaml().dump(att.core.PathPresentation.displayStructure(result, projectRoot)).getBytes(StandardCharsets.UTF_8));
        if (performanceProfile != null) performanceProfile.end("debugResultWriteMs", resultPersistencePhase);
        if (item != null) caseEvent(options, item, executionId, "CASE_FINISHED", status.name(), durationMs, null);
        return new Result(status, exitCode, durationMs, debugDirectory, logPath, resultPath, diagnostic);
    }

    private ResolvedTarget resolveTarget(String type, String id, DebugInput input) throws Exception {
        if ("template".equals(type)) {
            StageTemplate template = new StageTemplateLoader(projectRoot, config.templatesRoot(), false).loadSelected(id);
            return new ResolvedTarget(template, new FlowRegistry(projectRoot, config.templatesRoot(), false));
        }
        FlowRegistry flows = new FlowRegistry(projectRoot, config.templatesRoot(), false);
        if ("flow".equals(type)) {
            FlowDefinition flow = flows.get(id);
            if (flow == null) throw debugError("Unknown Flow '" + id + "'", "Define the Flow below templates/flows and use its canonical .vN id.");
            return new ResolvedTarget(flow, flows);
        }
        ToolConfig tool = findTool(id);
        if (tool == null) throw debugError("Unknown Tool '" + id + "'", "Use the qualified group.tool key from config/config.yaml or define that Tool.");
        Path source = tool.sourceFile() == null ? runtimeConfigPath : tool.sourceFile();
        return new ResolvedTarget(new DirectTool(id, source, "debugTool", call(tool.key(), input.arguments)), flows);
    }

    private TestCase syntheticCase(String type, String id, DebugInput input, StageCaseData stage) {
        Map<String, Object> caseData = new LinkedHashMap<String, Object>();
        for (Map.Entry<String, Object> entry : input.caseValues.entrySet())
            if (!isFrameworkCaseField(entry.getKey())) caseData.put(entry.getKey(), entry.getValue());
        for (Map.Entry<String, Object> entry : input.inputs.entrySet()) if (!caseData.containsKey(entry.getKey())) caseData.put(entry.getKey(), entry.getValue());
        if (!caseData.containsKey("caseName")) caseData.put("caseName", "DEBUG " + type + " " + id);
        Map<String, StageCaseData> stages = new LinkedHashMap<String, StageCaseData>();
        stages.put(stage.key(), stage);
        return new TestCase(1, "DEBUG", type, "debug", safeRowId(id), Collections.<String>emptyList(), caseData, stages, "");
    }

    private boolean isFrameworkCaseField(String name) {
        if (name == null) return false;
        String normalized = name.toUpperCase(java.util.Locale.ROOT);
        return java.util.Arrays.asList("CASEID", "WORKBOOKID", "GROUPID", "ROWCASEID", "WORKBOOK",
                "SHEET", "ROWNUMBER", "TAGS", "STATUS", "STARTEDAT", "OUTPUTDIRECTORY",
                "DURATIONMS", "ENVIRONMENT", "DEBUGINPUT", "VARS", "DB", "STAGES").contains(normalized);
    }

    private DebugInput loadInput(ExecutionOptions options, String type, String id) throws Exception {
        return loadInput(options, type, id, att.core.ExecutionBootstrapVariables.Scope.DEBUG);
    }

    private DebugInput loadInput(ExecutionOptions options, String type, String id,
                                 att.core.ExecutionBootstrapVariables.Scope bootstrapScope) throws Exception {
        Path path = options.debugInput() == null ? safeAutoInput(type, id) : resolveInput(options.debugInput());
        boolean inline = options.inlineDebugInput() != null;
        if (!inline && (!Files.isRegularFile(path) || Files.isSymbolicLink(path)))
            throw debugError("Debug input file does not exist: " + path, "Create the sidecar file or pass --input <path>.");
        try {
            Map<String, Object> map;
            if (inline) {
                map = objectMap(options.inlineDebugInput());
                Path sidecar = safeAutoInput(type, id);
                if (Files.isRegularFile(sidecar) && !Files.isSymbolicLink(sidecar)) {
                    Object defaults = YamlSupport.load(sidecar);
                    if (defaults instanceof Map) {
                        Map<String, Object> defaultValues = objectMap((Map<?, ?>) defaults);
                        if ("tool".equals(type)) {
                            DebugInput defaultInput = new DebugInput(sidecar, defaultValues, type, id, config);
                            defaultValues.put("arguments", defaultInput.arguments);
                            defaultValues.remove("tools");
                        }
                        map = restoreRedactedDefaults(defaultValues, map);
                    }
                }
                if (!"tool".equals(type) && (!DebugInput.map(map.get("arguments")).isEmpty()
                        || !DebugInput.map(map.get("tools")).isEmpty()))
                    throw debugError("Tool arguments are supported only for Tool targets", "Use inputs and vars for Template or Flow Debug.");
            } else {
                Object loaded = YamlSupport.load(path);
                if (!(loaded instanceof Map)) throw debugError("Debug input must be a YAML map: " + path, "Use schemaVersion: " + Version.DEBUG_SCHEMA + ".");
                map = objectMap((Map<?, ?>) loaded);
            }
            Object declaredVersion = map.get("schemaVersion");
            String schemaVersion = declaredVersion == null ? "" : String.valueOf(declaredVersion);
            Path schema = att.validation.SchemaFiles.resolveVersion(projectRoot, schemaVersion);
            JsonSchemaVerifier.verify(schema, map);
            if (Version.PREVIOUS_DEBUG_SCHEMA.equals(schemaVersion) || Version.OLDER_DEBUG_SCHEMA.equals(schemaVersion)) {
                throw new DiagnosticException(DiagnosticCodes.SCHEMA_VERSION_OLD,
                        "Debug input uses a historical schemaVersion",
                        "declaredSchemaVersion=" + schemaVersion
                                + "\ncurrentSchemaVersion=" + Version.DEBUG_SCHEMA,
                        path.toString(), "schemaVersion", null, null, null, null, null,
                        "Upgrade schemaVersion to " + Version.DEBUG_SCHEMA + "; use top-level vars for initial EXEC.VARS values.", null);
            }
            SchemaSupport.requireVersion(map, Version.DEBUG_SCHEMA, "debug input");
            List<String> overrides = options.setOverrides();
            if (att.core.CliSetOverrides.hasNamespace(overrides, "arg") && !"tool".equals(type))
                throw debugError("--set arg.* is valid only for a Tool target", "Use --set input.* for EXEC.INPUT or select a Tool target for arg.* overrides.");
            if (att.core.CliSetOverrides.hasNamespace(overrides, "vars") && "tool".equals(type))
                throw debugError("--set vars.* is not supported for Tool targets", "Tool Debug uses its explicit arguments contract.");
            Map<String, Object> inputs = DebugInput.map(map.get("inputs"));
            Object rawVars = map.get("vars");
            UnifiedTemplateEngine bootstrapEngine = new UnifiedTemplateEngine(null, null, null, null,
                    new att.template.DefaultBuiltInProvider(new att.template.SequenceService()));
            if (rawVars != null && !(rawVars instanceof Map))
                validateDebugVariables(rawVars, type, path, inputs, bootstrapEngine, bootstrapScope);
            Map<String, Object> vars = DebugInput.map(rawVars);
            inputs = att.core.CliSetOverrides.apply(inputs, overrides, "input");
            vars = att.core.CliSetOverrides.apply(vars, overrides, "vars");
            vars = validateDebugVariables(vars, type, path, inputs, bootstrapEngine, bootstrapScope);
            if (map.containsKey("inputs") || att.core.CliSetOverrides.hasNamespace(overrides, "input")) map.put("inputs", inputs);
            if (map.containsKey("vars") || att.core.CliSetOverrides.hasNamespace(overrides, "vars")) map.put("vars", vars);
            Map<String, Object> effectiveToolArguments = null;
            if ("tool".equals(type)) {
                // Preserve the existing root-versus-group resolution, then carry its result
                // forward explicitly so later construction cannot re-read stale sidecar values.
                effectiveToolArguments = new LinkedHashMap<String, Object>(
                        new DebugInput(path, map, type, id, config).arguments);
                effectiveToolArguments = att.core.CliSetOverrides.apply(effectiveToolArguments, overrides, "arg");
            }
            List<Path> debugTestdata = projectRelativeDescriptors(map.get("testdata"));
            if (!debugTestdata.isEmpty())
                new att.testdata.TestdataRegistry(projectRoot, Collections.<Path>emptyList(), debugTestdata,
                        "debug-local").validateAll();
            return new DebugInput(path, map, type, id, config, debugTestdata, effectiveToolArguments);
        } catch (DiagnosticException e) {
            throw e;
        } catch (Exception e) {
            throw new DiagnosticException(DiagnosticCodes.DEBUG_INVALID, "Invalid debug input", e.getMessage(), path.toString(),
                    "debug", null, null, null, id, null,
                    "Correct the debug YAML and validate it against schemas/att-debug-v1.2.schema.json.", e);
        }
    }

    private List<Path> projectRelativeDescriptors(Object raw) {
        if (!(raw instanceof List)) return Collections.emptyList();
        List<Path> result = new ArrayList<Path>();
        Path root = projectRoot.toAbsolutePath().normalize();
        for (Object value : (List<?>) raw) {
            if (!(value instanceof String) || ((String) value).trim().isEmpty())
                throw new IllegalArgumentException("Debug testdata entries must be non-empty package-relative paths");
            Path declared = java.nio.file.Paths.get((String) value);
            if (declared.isAbsolute()) throw new IllegalArgumentException("Debug testdata paths must be package-relative");
            Path resolved = root.resolve(declared).normalize();
            if (!resolved.startsWith(root)) throw new IllegalArgumentException("Debug testdata path escapes package root");
            result.add(resolved);
        }
        return Collections.unmodifiableList(result);
    }

    private Map<String, Object> restoreRedactedDefaults(Map<String, Object> defaults,
                                                         Map<String, Object> submitted) {
        Map<String, Object> restored = new LinkedHashMap<String, Object>();
        for (Map.Entry<String, Object> entry : submitted.entrySet())
            restored.put(entry.getKey(), restoreRedactedValue(defaults.get(entry.getKey()), entry.getValue(), entry.getKey(), pointer("", entry.getKey())));
        return restored;
    }

    private Object restoreRedactedValue(Object defaultValue, Object submitted, String key, String path) {
        if (submitted instanceof Map && ((Map<?, ?>) submitted).size() == 1
                && ((Map<?, ?>) submitted).containsKey(KEEP_DEFAULT_MARKER)) {
            Object markerPath = ((Map<?, ?>) submitted).get(KEEP_DEFAULT_MARKER);
            if (!path.equals(markerPath) || !redactedByPolicy(defaultValue, key, path))
                throw new IllegalArgumentException("Debug keep-default marker is invalid");
            return defaultValue;
        }
        if (submitted instanceof Map) {
            Map<String, Object> defaultMap = defaultValue instanceof Map
                    ? objectMap((Map<?, ?>) defaultValue) : Collections.<String, Object>emptyMap();
            Map<String, Object> restored = new LinkedHashMap<String, Object>();
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) submitted).entrySet()) {
                String child = String.valueOf(entry.getKey());
                restored.put(child, restoreRedactedValue(defaultMap.get(child), entry.getValue(), child, pointer(path, child)));
            }
            return restored;
        }
        if (submitted instanceof List) {
            List<Object> defaults = defaultValue instanceof List ? (List<Object>) defaultValue : Collections.emptyList();
            List<Object> restored = new ArrayList<Object>();
            int index = 0;
            for (Object item : (List<?>) submitted) {
                Object fallback = index < defaults.size() ? defaults.get(index) : null;
                restored.add(restoreRedactedValue(fallback, item, key, pointer(path, String.valueOf(index))));
                index++;
            }
            return restored;
        }
        return submitted;
    }

    private boolean redactedByPolicy(Object value, String key, String path) {
        if (key != null && sensitiveFormKey(key)) return true;
        if (key != null && (configuredSensitivePath(path) || configuredSensitiveField(key))) return true;
        if (value == null || "/schemaVersion".equals(path)) return false;
        return !(value instanceof String && ((String) value).isEmpty());
    }

    private Path autoInput(String type, String id) throws Exception {
        if ("template".equals(type)) {
            StageTemplate template = new StageTemplateLoader(projectRoot, config.templatesRoot(), false).loadSelected(id);
            return template.directory().resolve("debug.yaml");
        }
        if ("flow".equals(type)) {
            FlowDefinition flow = new FlowRegistry(projectRoot, config.templatesRoot(), false).get(id);
            if (flow == null) throw debugError("Unknown Flow '" + id + "'", "Define the Flow before creating its debug.yaml sidecar.");
            return flow.directory().resolve("debug.yaml");
        }
        ToolConfig tool = findTool(id);
        if (tool == null) throw debugError("Unknown Tool '" + id + "'", "Define the Tool before creating its debug.yaml sidecar.");
        return projectRoot.resolve("tools/debug").resolve(tool.key() + ".yaml");
    }

    private Path safeAutoInput(String type, String id) throws Exception {
        Path candidate = autoInput(type, id).toAbsolutePath().normalize();
        if (Files.isSymbolicLink(candidate))
            throw debugError("Debug input sidecar must not be a symbolic link", "Use a regular package-local debug.yaml file.");
        try {
            return new att.resource.PackageResourceResolver(projectRoot).internalCandidate(candidate);
        } catch (IllegalArgumentException unsafe) {
            throw debugError("Debug input sidecar is outside the package root or unavailable",
                    "Keep the target sidecar inside the package and avoid external symbolic links.");
        }
    }

    private Path resolveInput(Path configured) {
        return (configured.isAbsolute() ? configured : projectRoot.resolve(configured)).toAbsolutePath().normalize();
    }

    private Path createDebugDirectory(ExecutionOptions options, String type, String id, Instant startedAt) throws Exception {
        Path root = options.outputDirectory() == null ? projectRoot.resolve(config.outputDirectory()) : resolveInput(options.outputDirectory());
        Path debugRoot = root.resolve("debug").normalize();
        boolean explicit = options.runId() != null && !options.runId().trim().isEmpty();
        boolean configured = !config.run().debugIdFormat().isEmpty();
        String safe;
        if (explicit) safe = IdentifierValidator.runId(options.runId());
        else if (configured) safe = att.core.ExecutionIdentityFormat.debugId(config.run().debugIdFormat(),
                type + "-" + id, projectRoot, type, id,
                options.inlineDebugInput() != null ? null
                        : options.debugInput() == null ? safeAutoInput(type, id) : resolveInput(options.debugInput()), startedAt);
        else safe = IdentifierValidator.runId((type + "-" + id).replaceAll("[^A-Za-z0-9_.-]", "_"));
        Path result = debugRoot.resolve(safe).normalize();
        Files.createDirectories(debugRoot);
        try {
            Files.createDirectory(result);
        } catch (java.nio.file.FileAlreadyExistsException collision) {
            if (explicit || configured) throw new IllegalArgumentException("Debug ID already exists: " + safe + " (" + result + "). Choose a different --debug-id.");
            result = debugRoot.resolve(IdentifierValidator.runId(safe + "-" + System.currentTimeMillis()));
            Files.createDirectory(result);
        }
        return result;
    }

    private String expectedInput(ExecutionOptions options, String type, String id) {
        if (options.inlineDebugInput() != null) return "inline Debug input";
        if (options.debugInput() != null) return logicalInputName(resolveInput(options.debugInput()));
        try { return logicalInputName(safeAutoInput(type, id)); }
        catch (Exception ignored) { return type + " sidecar for " + id; }
    }

    private String executionDetail(Selected item, ExecutionOptions options, DebugInput input, String type, String id) {
        return item == null ? "Debug input: " + debugInputDetail(options, input, type, id) : "Case: " + item.id;
    }

    private String debugInputDetail(ExecutionOptions options, DebugInput input, String type, String id) {
        if (options.inlineDebugInput() != null) return "inline Debug input";
        return input == null ? expectedInput(options, type, id) : String.valueOf(input.path);
    }

    private String logicalInputName(Path path) {
        if (path == null) return null;
        try {
            Path root = projectRoot.toRealPath();
            Path canonical = path.toRealPath();
            if (canonical.startsWith(root)) return root.relativize(canonical).toString().replace('\\', '/');
        } catch (Exception ignored) { }
        return att.core.PathPresentation.displayPath(path, projectRoot);
    }

    private ToolConfig findTool(String id) {
        ToolConfig direct = config.tool(id);
        if (direct != null) return direct;
        ToolConfig match = null;
        for (ToolConfig candidate : config.tools().values()) {
            if (!candidate.localKey().equals(id)) continue;
            if (match != null) return null;
            match = candidate;
        }
        return match;
    }

    private String safeRowId(String id) { return id.replaceAll("[^A-Za-z0-9_.-]", "_"); }

    private DiagnosticException debugError(String message, String suggestion) {
        return new DiagnosticException(DiagnosticCodes.DEBUG_INVALID, message, null, null, "debug", null, null, null,
                null, null, suggestion, null);
    }

    private Map<String, Object> validateDebugVariables(Object raw, String targetType, Path path,
                                                        Map<String, Object> inputs,
                                                        UnifiedTemplateEngine bootstrapEngine,
                                                        att.core.ExecutionBootstrapVariables.Scope bootstrapScope) {
        if (raw != null && !(raw instanceof Map)) {
            DiagnosticException error = new DiagnosticException(DiagnosticCodes.DEBUG_INVALID,
                    "Invalid debug.vars", "vars must be a YAML object/map", path.toString(), "vars",
                    null, null, null, null, null,
                    "Use vars: {name: value} only for standalone Template or Flow Debug.", null);
            throw YamlSupport.locate(error, path, "vars");
        }
        Map<String, Object> vars = DebugInput.map(raw);
        if ("tool".equals(targetType)) {
            if (!vars.isEmpty()) {
                DiagnosticException error = new DiagnosticException(DiagnosticCodes.DEBUG_INVALID,
                        "Debug vars are not supported for Tool targets",
                        "debug.vars is supported only for standalone Template and Flow targets",
                        path.toString(), "vars", null, null, null, null, null,
                        "Use the Tool arguments contract for standalone Tool Debug.", null);
                throw YamlSupport.locate(error, path, "vars");
            }
            return vars;
        }
        return att.core.ExecutionBootstrapVariables.validate(vars, bootstrapEngine, inputs, path,
                "vars", DiagnosticCodes.DEBUG_INVALID, bootstrapScope);
    }

    private void appendError(CaseExecutionLog log, DiagnosticException error, Selected item) {
        if (log == null) return;
        try { log.append(item == null ? "DEBUG ERROR" : "ERROR", error.toDiagnostic().toMap()); } catch (Exception ignored) { }
    }

    private static void consoleLine(java.io.PrintStream output, String line) {
        synchronized (output) {
            output.println(line);
            output.flush();
        }
    }

    private static String safeConsoleIdentity(String value) {
        return value == null ? "unknown" : value.replaceAll("[^A-Za-z0-9_.:-]", "_");
    }

    private List<ResultStatus> statuses(List<ValidationResult> values) {
        List<ResultStatus> result = new ArrayList<ResultStatus>();
        for (ValidationResult value : values) result.add(value.status());
        return result;
    }

    private List<Map<String, Object>> actionMaps(List<ValidationResult> values) {
        List<Map<String, Object>> result = new ArrayList<Map<String, Object>>();
        for (ValidationResult value : values) {
            Map<String, Object> map = new LinkedHashMap<String, Object>();
            map.put("source", value.source()); map.put("name", value.name()); map.put("status", value.status().name());
            map.put("description", value.description()); map.put("expected", value.expected()); map.put("actual", value.actual()); map.put("message", value.message());
            if (value.diagnostic() != null) map.put("diagnostic", value.diagnostic().toMap());
            result.add(map);
        }
        return result;
    }

    private String call(String tool, Map<String, Object> arguments) {
        StringBuilder result = new StringBuilder("#{").append(tool).append('(');
        int index = 0;
        for (Map.Entry<String, Object> entry : arguments.entrySet()) {
            if (index++ > 0) result.append(", ");
            result.append(entry.getKey()).append('=').append(literal(entry.getValue()));
        }
        return result.append(")}").toString();
    }

    private String literal(Object value) {
        if (value == null) return "null";
        if (value instanceof Boolean || value instanceof Number) return String.valueOf(value);
        if (value instanceof Iterable) {
            StringBuilder result = new StringBuilder("["); int index = 0;
            for (Object item : (Iterable<?>) value) { if (index++ > 0) result.append(", "); result.append(literal(item)); }
            return result.append(']').toString();
        }
        if (value instanceof Map) throw debugError("Tool debug arguments do not support map literals: " + value, "Pass a scalar or list argument, or use a normal Tool Action for structured input.");
        String text = String.valueOf(value).replace("\\", "\\\\").replace("'", "\\'").replace("\r", "\\r").replace("\n", "\\n");
        return "'" + text + "'";
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> objectMap(Map<?, ?> value) {
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        for (Map.Entry<?, ?> entry : value.entrySet()) result.put(String.valueOf(entry.getKey()), entry.getValue());
        return result;
    }

    public static final class Result {
        private final ResultStatus status; private final int exitCode; private final long durationMs;
        private final Path outputDirectory, logPath, resultPath; private final DiagnosticException diagnostic;
        private Result(ResultStatus status, int exitCode, long durationMs, Path outputDirectory, Path logPath, Path resultPath, DiagnosticException diagnostic) {
            this.status = status; this.exitCode = exitCode; this.durationMs = durationMs; this.outputDirectory = outputDirectory; this.logPath = logPath; this.resultPath = resultPath; this.diagnostic = diagnostic;
        }
        public ResultStatus status() { return status; } public int exitCode() { return exitCode; } public long durationMs() { return durationMs; }
        public Path outputDirectory() { return outputDirectory; } public Path logPath() { return logPath; } public Path resultPath() { return resultPath; }
        public DiagnosticException diagnostic() { return diagnostic; }
        public String executionId() { return outputDirectory == null ? null : outputDirectory.getFileName().toString(); }
    }

    private static final class ResolvedTarget {
        private final ActionSource source; private final FlowRegistry flows;
        private ResolvedTarget(ActionSource source, FlowRegistry flows) { this.source = source; this.flows = flows; }
    }

    private static final class DebugInput {
        private final Path path; private final Map<String, Object> root; private final Map<String, Object> caseValues; private final Map<String, Object> inputs; private final Map<String, Object> vars; private final Map<String, Object> arguments; private final Map<String, Object> stageValues; private final String stageKey; private final List<Path> testdataDescriptors;
        private DebugInput(Path path, Map<String, Object> root, String type, String id, FrameworkConfig config) {
            this(path, root, type, id, config, Collections.<Path>emptyList(), null);
        }
        private DebugInput(Path path, Map<String, Object> root, String type, String id, FrameworkConfig config,
                           List<Path> testdataDescriptors, Map<String, Object> effectiveToolArguments) {
            this.path = path;
            this.root = map(root);
            this.caseValues = map(root.get("case"));
            this.inputs = map(root.get("inputs"));
            this.vars = map(root.get("vars"));
            this.stageValues = map(map(root.get("stage")).get("values"));
            this.testdataDescriptors = testdataDescriptors;
            Object key = map(root.get("stage")).get("key");
            this.stageKey = key == null ? "DEBUG" : String.valueOf(key);
            Map<String, Object> rootArguments = map(root.get("arguments"));
            Map<String, Object> selectedArguments = effectiveToolArguments == null ? rootArguments : effectiveToolArguments;
            if ("tool".equals(type) && effectiveToolArguments == null) {
                Map<String, Object> tools = configMap(root.get("tools"));
                ToolConfig tool = findTool(config, id);
                String local = tool == null ? id : tool.localKey();
                Map<String, Object> selected = map(tools.get(local));
                if (selected.isEmpty()) selected = map(tools.get(id));
                Map<String, Object> toolArguments = map(selected.get("arguments"));
                if (!toolArguments.isEmpty()) selectedArguments = toolArguments;
            }
            this.arguments = selectedArguments;
        }
        private StageCaseData stage(String templateName) { return new StageCaseData(stageKey, templateName, stageValues); }
        private static ToolConfig findTool(FrameworkConfig config, String id) {
            ToolConfig direct = config.tool(id);
            if (direct != null) return direct;
            ToolConfig match = null;
            for (ToolConfig candidate : config.tools().values()) {
                if (!candidate.localKey().equals(id)) continue;
                if (match != null) return null;
                match = candidate;
            }
            return match;
        }
        @SuppressWarnings("unchecked") private static Map<String, Object> map(Object value) {
            return value instanceof Map ? objectMap((Map<?, ?>) value) : new LinkedHashMap<String, Object>();
        }
        private static Map<String, Object> configMap(Object value) {
            Map<String, Object> result = map(value);
            java.util.Iterator<String> keys = result.keySet().iterator();
            while (keys.hasNext()) if (SchemaSupport.isDisabledKey(keys.next())) keys.remove();
            return result;
        }
    }
}
