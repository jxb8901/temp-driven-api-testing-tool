package att.validation;

import att.config.FrameworkConfig;
import att.config.FrameworkConfigLoader;
import att.config.PackageConfig;
import att.config.SuiteConfigResolver;
import att.config.ToolConfig;
import att.core.StageCaseData;
import att.core.TestCase;
import att.excel.ExcelTestSuiteLoader;
import att.flow.FlowDefinition;
import att.flow.FlowRegistry;
import att.load.LoadMixEntry;
import att.load.LoadScenario;
import att.load.LoadScenarioLoader;
import att.load.LoadWorkload;
import att.resource.PackageResourceResolver;
import att.resource.PackageResourceInspector;
import att.server.api.WorkerRequest;
import att.server.api.source.SourceManagementContracts.EffectiveResolution;
import att.server.api.source.SourceManagementContracts.RevisionSet;
import att.template.StageTemplate;
import att.template.StageTemplateLoader;
import att.testcase.TestCaseDefinitionResolver;
import att.testcase.TestCaseResolutionResult;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Resolves the exact source closure and compiled File Expression plans for an accepted execution. */
public final class ExecutionSourceClosureResolver {
    private final SourceCandidateValidator candidates;

    public ExecutionSourceClosureResolver() { this(new SourceCandidateValidator()); }

    ExecutionSourceClosureResolver(SourceCandidateValidator candidates) {
        this.candidates = java.util.Objects.requireNonNull(candidates);
    }

    public Result resolve(String packageId, String environment, Path packageRoot, Path configFile, Path runtimeRoot,
                          RevisionSet revisions, List<WorkerRequest> selections, String loadScenarioPath,
                          Map<String, Object> inlineLoadScenario) throws Exception {
        FrameworkConfigLoader loader = new FrameworkConfigLoader();
        FrameworkConfig execution = loader.loadDiscovery(configFile, runtimeRoot, packageRoot, environment);
        List<PackageResourceInspector.ExecutionResourceRoot> resourceRoots = new ArrayList<>();
        LinkedHashSet<String> selectedPaths = new LinkedHashSet<>();
        Collection<SourceCandidateValidator.ExecutionFileRoot> roots = executionRoots(packageId, packageRoot,
                execution, selections, loadScenarioPath, inlineLoadScenario, resourceRoots, selectedPaths);
        // Effective resolution treats the explicit default alias as an implicit selection.
        FrameworkConfig effective = !isBlank(environment) && "default".equalsIgnoreCase(environment.trim())
                ? loader.loadDiscovery(configFile, runtimeRoot, packageRoot, null) : execution;
        return candidates.captureExecution(packageId, packageRoot, configFile, runtimeRoot, revisions,
                loadScenarioPath, inlineLoadScenario, effective, roots, resourceRoots, selectedPaths,
                execution.effectiveConfiguration().identity());
    }

    private static Collection<SourceCandidateValidator.ExecutionFileRoot> executionRoots(
            String packageId, Path packageRoot, FrameworkConfig framework, List<WorkerRequest> selections,
            String loadScenarioPath, Map<String, Object> inlineLoadScenario,
            List<PackageResourceInspector.ExecutionResourceRoot> resourceRoots,
            Set<String> selectedPaths) throws Exception {
        LinkedHashSet<SourceCandidateValidator.ExecutionFileRoot> roots = new LinkedHashSet<>();
        addManifestInventoryPaths(packageRoot, selectedPaths);
        if (selections != null) for (WorkerRequest selection : selections) {
            if (selection == null) continue;
            addExecutionTarget(roots, resourceRoots, selection.target);
            addInlineDebugSidecar(packageRoot, framework, selection, selectedPaths);
            addRunSelectionRoots(roots, resourceRoots, selectedPaths, packageId, packageRoot, framework, selection);
        }
        if (!isBlank(loadScenarioPath)) {
            PackageResourceResolver.PackageResource source = new PackageResourceResolver(packageRoot)
                    .resolvePackageRelative(loadScenarioPath, PackageResourceResolver.Kind.FILE);
            selectedPaths.add(source.logicalName());
            addLoadScenarioRoots(roots, resourceRoots, new LoadScenarioLoader(packageRoot).load(source.canonicalPath()));
        }
        if (inlineLoadScenario != null) {
            Map<String, Object> copy = att.load.LoadIsolation.deepCopyMap(inlineLoadScenario);
            addLoadScenarioRoots(roots, resourceRoots, new LoadScenarioLoader(packageRoot).loadInline(copy));
        }
        return roots.isEmpty() ? null : roots;
    }

    private static void addManifestInventoryPaths(Path packageRoot, Set<String> selectedPaths) throws Exception {
        PackageConfig manifest = PackageConfig.load(packageRoot);
        Object observabilityValue = manifest.declared(packageRoot).get("observability");
        if (!(observabilityValue instanceof Map<?, ?>)) return;
        PackageResourceResolver resolver = new PackageResourceResolver(packageRoot);
        Map<?, ?> observability = (Map<?, ?>) observabilityValue;
        for (String inventory : Arrays.asList("metricSources", "groups", "profiles")) {
            Object pathsValue = observability.get(inventory);
            if (!(pathsValue instanceof List<?>)) continue;
            for (Object pathValue : (List<?>) pathsValue) {
                if (!(pathValue instanceof String))
                    throw new IllegalArgumentException("Package observability inventory paths must be strings");
                PackageResourceResolver.PackageResource resource = resolver.resolvePackageRelative(
                        (String) pathValue, PackageResourceResolver.Kind.FILE);
                selectedPaths.add(resource.logicalName());
            }
        }
    }

    private static void addInlineDebugSidecar(Path packageRoot, FrameworkConfig framework,
            WorkerRequest selection, Set<String> selectedPaths) throws Exception {
        if (!("debug".equals(selection.command) || "run".equals(selection.command)
                || "load".equals(selection.command)) || selection.target == null
                || !(selection.target.get("type") instanceof String)
                || !(selection.target.get("id") instanceof String)) return;
        PackageResourceResolver resources = new PackageResourceResolver(packageRoot);
        boolean inline = selection.inlineDebugInput != null;
        if (!isBlank(selection.debugInput)) {
            PackageResourceResolver.PackageResource explicit = resources.resolvePackageRelative(
                    selection.debugInput, PackageResourceResolver.Kind.FILE);
            selectedPaths.add(explicit.logicalName());
            if (!inline) addDebugTestdataPaths(packageRoot, explicit.canonicalPath(), selectedPaths);
        }
        // Auto-discovered input is mandatory without inline input. Inline values also
        // inherit redacted defaults from the target sidecar.
        if (selection.debugInput != null && !inline) {
            addDefaultLoadPolicy(packageRoot, selection, selectedPaths);
            return;
        }
        String type = ((String) selection.target.get("type")).trim().toLowerCase(Locale.ROOT);
        String id = ((String) selection.target.get("id")).trim();
        if (id.isEmpty() || !Arrays.asList("template", "flow", "tool").contains(type)) return;
        Path sidecar;
        try {
            if ("template".equals(type)) {
                StageTemplate template = new StageTemplateLoader(packageRoot, framework.templatesRoot(), false)
                        .loadSelected(id);
                sidecar = template.directory().resolve("debug.yaml");
            } else if ("flow".equals(type)) {
                FlowDefinition flow = new FlowRegistry(packageRoot, framework, false).get(id);
                if (flow == null) throw new IllegalArgumentException("Selected Flow is unavailable");
                sidecar = flow.directory().resolve("debug.yaml");
            } else {
                ToolConfig tool = framework.tool(id);
                if (tool == null) {
                    for (ToolConfig candidate : framework.tools().values()) {
                        if (!candidate.localKey().equals(id)) continue;
                        if (tool != null) throw new IllegalArgumentException("Selected Tool ID is ambiguous");
                        tool = candidate;
                    }
                }
                if (tool == null) throw new IllegalArgumentException("Selected Tool is unavailable");
                sidecar = packageRoot.resolve("tools/debug").resolve(tool.key() + ".yaml");
            }
        } catch (Exception unavailable) {
            throw new SourceCandidateValidator.UnresolvedExecutionRootException(type, id,
                    "Selected " + type + " Debug input could not be resolved", unavailable);
        }
        if (!Files.exists(sidecar, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            if (inline) addInlineDebugTestdataPaths(packageRoot, selection.inlineDebugInput, selectedPaths);
            addDefaultLoadPolicy(packageRoot, selection, selectedPaths);
            return;
        }
        try {
            Path boundary = packageRoot.toRealPath();
            if (Files.isSymbolicLink(sidecar)) throw new IllegalArgumentException("Debug input sidecar is a symbolic link");
            Path canonical = sidecar.toRealPath();
            if (!canonical.startsWith(boundary) || !Files.isRegularFile(canonical))
                throw new IllegalArgumentException("Debug input sidecar is outside the Package or not a regular file");
            String relative = boundary.relativize(canonical).toString().replace('\\', '/');
            PackageResourceResolver.PackageResource resource = resources
                    .resolvePackageRelative(relative, PackageResourceResolver.Kind.FILE);
            selectedPaths.add(resource.logicalName());
            if (inline) addInlineDebugTestdataPaths(packageRoot, selection.inlineDebugInput, selectedPaths);
            else addDebugTestdataPaths(packageRoot, canonical, selectedPaths);
            addDefaultLoadPolicy(packageRoot, selection, selectedPaths);
        } catch (Exception unavailable) {
            throw new SourceCandidateValidator.UnresolvedExecutionRootException(type, id,
                    "Selected " + type + " Debug input is unavailable", unavailable);
        }
    }

    private static void addDefaultLoadPolicy(Path packageRoot, WorkerRequest selection,
            Set<String> selectedPaths) throws Exception {
        if (!"load".equals(selection.command) || !isBlank(selection.scenario)
                || selection.inlineLoadScenario != null || selection.target == null) return;
        PackageResourceResolver resources = new PackageResourceResolver(packageRoot);
        Path policyPath = packageRoot.resolve("load/load.yaml");
        if (!Files.exists(policyPath, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        PackageResourceResolver.PackageResource policy = resources.resolvePackageRelative(
                "load/load.yaml", PackageResourceResolver.Kind.FILE);
        selectedPaths.add(policy.logicalName());
        addDebugTestdataPaths(packageRoot, policy.canonicalPath(), selectedPaths);
    }

    private static void addDebugTestdataPaths(Path packageRoot, Path inputFile,
            Set<String> selectedPaths) throws Exception {
        Object loaded = att.config.YamlSupport.load(inputFile);
        if (!(loaded instanceof Map<?, ?>)) return;
        Object raw = ((Map<?, ?>) loaded).get("testdata");
        if (!(raw instanceof List<?>)) return;
        PackageResourceResolver resources = new PackageResourceResolver(packageRoot);
        for (Object value : (List<?>) raw) {
            if (!(value instanceof String) || ((String) value).trim().isEmpty()) continue;
            PackageResourceResolver.PackageResource descriptor = resources.resolvePackageRelative(
                    (String) value, PackageResourceResolver.Kind.FILE);
            selectedPaths.add(descriptor.logicalName());
        }
    }

    private static void addInlineDebugTestdataPaths(Path packageRoot, Map<String,Object> input,
            Set<String> selectedPaths) throws Exception {
        Object raw = input == null ? null : input.get("testdata");
        if (!(raw instanceof List<?>)) return;
        PackageResourceResolver resources = new PackageResourceResolver(packageRoot);
        for (Object value : (List<?>) raw) {
            if (!(value instanceof String) || ((String) value).trim().isEmpty()) continue;
            PackageResourceResolver.PackageResource descriptor = resources.resolvePackageRelative(
                    (String) value, PackageResourceResolver.Kind.FILE);
            selectedPaths.add(descriptor.logicalName());
        }
    }

    private static void addRunSelectionRoots(Set<SourceCandidateValidator.ExecutionFileRoot> roots,
            List<PackageResourceInspector.ExecutionResourceRoot> resourceRoots, Set<String> selectedPaths,
            String packageId, Path packageRoot, FrameworkConfig framework, WorkerRequest request) throws Exception {
        if (!isBlank(request.nativeCaseSourcePath))
            addNativeDefinitionFlowRoot(roots, resourceRoots, selectedPaths, packageId, packageRoot, framework,
                    request.nativeCaseSourcePath);
        if (request.nativeSuiteSourcePaths != null && !request.nativeSuiteSourcePaths.isEmpty()) {
            for (Map.Entry<String, String> entry : request.nativeSuiteSourcePaths.entrySet()) {
                if (entry.getKey() == null || isBlank(entry.getValue())) continue;
                addNativeDefinitionFlowRoot(roots, resourceRoots, selectedPaths, packageId, packageRoot, framework,
                        entry.getValue());
            }
        }
        boolean explicitSuiteScope = request.suites != null && !request.suites.isEmpty()
                || request.suiteDirectory != null;
        boolean defaultRun = "run".equals(request.command) && request.target == null
                && isBlank(request.nativeCaseSourcePath)
                && (request.nativeSuiteSourcePaths == null || request.nativeSuiteSourcePaths.isEmpty());
        boolean explicitCaseSelection = request.caseIds != null && !request.caseIds.isEmpty() || explicitSuiteScope;
        if (explicitCaseSelection)
            addExcelCaseTemplateRoots(roots, resourceRoots, selectedPaths, packageRoot, framework, request, false);
        else if (defaultRun && defaultTestcaseRootExists(packageRoot, framework))
            addExcelCaseTemplateRoots(roots, resourceRoots, selectedPaths, packageRoot, framework, request, true);
    }

    public static SourceCandidateValidator.ExecutionFileRoot nativeDefinitionFlowRoot(
            String packageId, Path packageRoot, FrameworkConfig framework, String relativePath) throws Exception {
        LinkedHashSet<SourceCandidateValidator.ExecutionFileRoot> roots = new LinkedHashSet<>();
        addNativeDefinitionFlowRoot(roots, new ArrayList<>(), new LinkedHashSet<>(), packageId, packageRoot,
                framework, relativePath);
        if (roots.size() != 1) throw new IllegalStateException("Native Case must resolve exactly one Flow root");
        return roots.iterator().next();
    }

    private static void addNativeDefinitionFlowRoot(Set<SourceCandidateValidator.ExecutionFileRoot> roots,
            List<PackageResourceInspector.ExecutionResourceRoot> resourceRoots, Set<String> selectedPaths,
            String packageId, Path packageRoot, FrameworkConfig framework, String relativePath) throws Exception {
        try {
            PackageResourceResolver resources = new PackageResourceResolver(packageRoot);
            PackageResourceResolver.PackageResource source = resources.resolvePackageRelative(
                    relativePath, PackageResourceResolver.Kind.FILE);
            Path schema = SchemaFiles.resolve(resources.packageRoot(), "att-testcase-v1.schema.json");
            TestCaseResolutionResult resolved = new TestCaseDefinitionResolver(schema).resolve(
                    source.canonicalPath(), packageId, resources.packageRoot(), framework.flowRoot(),
                    framework.templatesRoot(), TestCaseDefinitionResolver.Options.defaults());
            String flowId = resolved.definition().flowId();
            if (isBlank(flowId))
                throw new SourceCandidateValidator.UnresolvedExecutionRootException("flow", relativePath,
                        "Native Case source '" + relativePath + "' does not declare a Flow");
            addExecutionRoot(roots, "flow", flowId);
            resourceRoots.add(new PackageResourceInspector.ExecutionResourceRoot("flow", flowId));
            selectedPaths.add(source.logicalName());
            if ("excel".equals(resolved.definition().dataSourceType())) {
                Object rawPath = resolved.definition().dataSourceFields().get("path");
                if (!(rawPath instanceof String))
                    throw new SourceCandidateValidator.UnresolvedExecutionRootException("case", relativePath,
                            "Native Case Excel Data Source does not declare a workbook path");
                selectedPaths.add(resources.resolvePackageRelative((String) rawPath,
                        PackageResourceResolver.Kind.FILE).logicalName());
            }
        } catch (SourceCandidateValidator.UnresolvedExecutionRootException unresolved) {
            throw unresolved;
        } catch (Exception failure) {
            throw new SourceCandidateValidator.UnresolvedExecutionRootException("flow", relativePath,
                    "Native Case source '" + relativePath + "' is unavailable", failure);
        }
    }

    private static void addExcelCaseTemplateRoots(Set<SourceCandidateValidator.ExecutionFileRoot> roots,
            List<PackageResourceInspector.ExecutionResourceRoot> resourceRoots, Set<String> selectedPaths,
            Path packageRoot, FrameworkConfig framework, WorkerRequest request, boolean allowEmptyDefaultSuite) throws Exception {
        LinkedHashSet<String> selected = new LinkedHashSet<>();
        if (request.caseIds != null)
            for (String caseId : request.caseIds) if (!isBlank(caseId)) selected.add(caseId.trim());
        boolean allCases = selected.isEmpty();
        List<Path> workbooks = excelSuiteWorkbooks(packageRoot, framework, request);
        if (workbooks.isEmpty() && !allowEmptyDefaultSuite)
            throw new SourceCandidateValidator.UnresolvedExecutionRootException("template", String.join(",", selected),
                    "Selected Excel Cases have no suite workbook");
        if (workbooks.isEmpty()) return;
        SuiteConfigResolver resolver = new SuiteConfigResolver(packageRoot, framework);
        LinkedHashSet<String> matched = new LinkedHashSet<>();
        for (Path workbook : workbooks) {
            FrameworkConfig suiteConfig = resolver.resolve(workbook);
            PackageResourceResolver.PackageResource workbookSource = new PackageResourceResolver(packageRoot)
                    .fromInternalPath(workbook, PackageResourceResolver.Kind.FILE);
            selectedPaths.add(workbookSource.logicalName());
            Path snapshot = new att.snapshot.TestcaseSnapshotService().snapshotPath(workbook);
            if (Files.exists(snapshot, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                selectedPaths.add(new PackageResourceResolver(packageRoot)
                        .fromInternalPath(snapshot, PackageResourceResolver.Kind.FILE).logicalName());
            Path sidecar = workbook.resolveSibling(workbook.getFileName().toString().replaceFirst("(?i)\\.xlsx$", ".yaml"));
            selectedPaths.add(new PackageResourceResolver(packageRoot)
                    .fromInternalPath(sidecar, PackageResourceResolver.Kind.FILE).logicalName());
            for (TestCase testCase : new ExcelTestSuiteLoader(suiteConfig).load(workbook)) {
                if (!allCases && !selected.contains(testCase.caseId())) continue;
                matched.add(testCase.caseId());
                resourceRoots.add(new PackageResourceInspector.ExecutionResourceRoot("case", testCase.caseId(),
                        workbookSource.logicalName()));
                for (StageCaseData stage : testCase.stages().values()) {
                    addExecutionRoot(roots, "template", stage.templateName());
                    resourceRoots.add(new PackageResourceInspector.ExecutionResourceRoot("template", stage.templateName()));
                }
            }
        }
        if (!allCases && !matched.containsAll(selected)) {
            LinkedHashSet<String> missing = new LinkedHashSet<>(selected);
            missing.removeAll(matched);
            throw new SourceCandidateValidator.UnresolvedExecutionRootException("template", String.join(",", missing),
                    "Selected Excel Case '" + missing.iterator().next() + "' is unavailable");
        }
    }

    private static boolean defaultTestcaseRootExists(Path packageRoot, FrameworkConfig framework) {
        Path configured = framework.testcasesRoot();
        Path boundary = packageRoot.toAbsolutePath().normalize();
        Path candidate = (configured.isAbsolute() ? configured : boundary.resolve(configured))
                .toAbsolutePath().normalize();
        return candidate.startsWith(boundary)
                && Files.exists(candidate, java.nio.file.LinkOption.NOFOLLOW_LINKS);
    }

    /** Mirrors FrameworkEngine suite discovery for the selected RUN. */
    public static List<Path> excelSuiteWorkbooks(Path packageRoot, FrameworkConfig framework,
                                                  WorkerRequest request) throws Exception {
        PackageResourceResolver resources = new PackageResourceResolver(packageRoot);
        List<Path> suites = new ArrayList<>();
        boolean walkDirectory = request.suiteDirectory != null || request.suites == null || request.suites.isEmpty();
        if (walkDirectory) {
            Path configured = !isBlank(request.suiteDirectory)
                    ? Paths.get(request.suiteDirectory) : framework.testcasesRoot();
            PackageResourceResolver.PackageResource directory = configured.isAbsolute()
                    ? resources.fromInternalPath(configured, PackageResourceResolver.Kind.DIRECTORY)
                    : resources.resolvePackageRelative(configured.toString().replace('\\', '/'),
                            PackageResourceResolver.Kind.DIRECTORY);
            try (java.util.stream.Stream<Path> paths = Files.walk(directory.canonicalPath())) {
                paths.filter(Files::isRegularFile)
                        .filter(path -> path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".xlsx"))
                        .filter(path -> Files.isRegularFile(path.resolveSibling(
                                path.getFileName().toString().replaceFirst("(?i)\\.xlsx$", ".yaml"))))
                        .sorted().forEach(suites::add);
            }
        } else {
            for (String suite : request.suites) {
                if (isBlank(suite)) continue;
                try {
                    suites.add(resources.resolvePackageRelative(suite, PackageResourceResolver.Kind.FILE).canonicalPath());
                } catch (Exception unavailable) {
                    throw new SourceCandidateValidator.UnresolvedExecutionRootException("template", suite,
                            "Excel suite '" + suite + "' is unavailable", unavailable);
                }
            }
        }
        return suites;
    }

    private static void addLoadScenarioRoots(Set<SourceCandidateValidator.ExecutionFileRoot> roots,
            List<PackageResourceInspector.ExecutionResourceRoot> resourceRoots, LoadScenario scenario) {
        if (scenario == null) return;
        for (LoadWorkload workload : scenario.workloads()) {
            if (workload.mixed()) for (LoadMixEntry entry : workload.mix())
                addExecutionTarget(roots, resourceRoots, executionTarget(entry.targetType(), entry.targetId()));
            else addExecutionTarget(roots, resourceRoots, executionTarget(workload.targetType(), workload.targetId()));
        }
    }

    private static Map<String, Object> executionTarget(String type, String id) {
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("type", type);
        target.put("id", id);
        return target;
    }

    private static void addExecutionTarget(Set<SourceCandidateValidator.ExecutionFileRoot> roots,
            List<PackageResourceInspector.ExecutionResourceRoot> resourceRoots, Map<String, Object> target) {
        if (target == null || !(target.get("type") instanceof String) || !(target.get("id") instanceof String)) return;
        String type = ((String) target.get("type")).trim().toLowerCase(Locale.ROOT);
        String id = ((String) target.get("id")).trim();
        addExecutionRoot(roots, type, id);
        if ("template".equals(type) || "flow".equals(type) || "tool".equals(type))
            resourceRoots.add(new PackageResourceInspector.ExecutionResourceRoot(type, id));
    }

    private static void addExecutionRoot(Set<SourceCandidateValidator.ExecutionFileRoot> roots,
                                         String type, String id) {
        if (isBlank(type) || isBlank(id)) return;
        String normalized = type.trim().toLowerCase(Locale.ROOT);
        if ("template".equals(normalized) || "flow".equals(normalized) || "tool".equals(normalized))
            roots.add(new SourceCandidateValidator.ExecutionFileRoot(normalized, id.trim()));
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    public static final class Result {
        public final EffectiveResolution resolution;
        private final byte[] compiledPlans;
        public final String configurationIdentity;
        public final List<String> sourcePaths;
        Result(EffectiveResolution resolution, byte[] compiledPlans, String configurationIdentity,
               Collection<String> sourcePaths) {
            this.resolution = java.util.Objects.requireNonNull(resolution);
            this.compiledPlans = compiledPlans == null ? null : compiledPlans.clone();
            this.configurationIdentity = java.util.Objects.requireNonNull(configurationIdentity);
            this.sourcePaths = Collections.unmodifiableList(new ArrayList<String>(
                    sourcePaths == null ? Collections.<String>emptyList() : sourcePaths));
        }
        public byte[] compiledPlans() { return compiledPlans == null ? null : compiledPlans.clone(); }
    }
}
