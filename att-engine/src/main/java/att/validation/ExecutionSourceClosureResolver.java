package att.validation;

import att.config.FrameworkConfig;
import att.config.FrameworkConfigLoader;
import att.config.SuiteConfigResolver;
import att.core.StageCaseData;
import att.core.TestCase;
import att.excel.ExcelTestSuiteLoader;
import att.load.LoadMixEntry;
import att.load.LoadScenario;
import att.load.LoadScenarioLoader;
import att.load.LoadWorkload;
import att.resource.PackageResourceResolver;
import att.server.api.WorkerRequest;
import att.server.api.source.SourceManagementContracts.EffectiveResolution;
import att.server.api.source.SourceManagementContracts.RevisionSet;
import att.testcase.TestCaseDefinitionResolver;
import att.testcase.TestCaseResolutionResult;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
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
        Collection<SourceCandidateValidator.ExecutionFileRoot> roots = executionRoots(packageId, packageRoot,
                execution, selections, loadScenarioPath, inlineLoadScenario);
        // Effective resolution treats the explicit default alias as an implicit selection.
        FrameworkConfig effective = !isBlank(environment) && "default".equalsIgnoreCase(environment.trim())
                ? loader.loadDiscovery(configFile, runtimeRoot, packageRoot, null) : execution;
        return candidates.captureExecution(packageId, packageRoot, configFile, runtimeRoot, revisions,
                loadScenarioPath, inlineLoadScenario, effective, roots, execution.effectiveConfiguration().identity());
    }

    private static Collection<SourceCandidateValidator.ExecutionFileRoot> executionRoots(
            String packageId, Path packageRoot, FrameworkConfig framework, List<WorkerRequest> selections,
            String loadScenarioPath, Map<String, Object> inlineLoadScenario) throws Exception {
        LinkedHashSet<SourceCandidateValidator.ExecutionFileRoot> roots = new LinkedHashSet<>();
        if (selections != null) for (WorkerRequest selection : selections) {
            if (selection == null) continue;
            addExecutionTarget(roots, selection.target);
            addRunSelectionRoots(roots, packageId, packageRoot, framework, selection);
        }
        if (!isBlank(loadScenarioPath)) {
            PackageResourceResolver.PackageResource source = new PackageResourceResolver(packageRoot)
                    .resolvePackageRelative(loadScenarioPath, PackageResourceResolver.Kind.FILE);
            addLoadScenarioRoots(roots, new LoadScenarioLoader(packageRoot).load(source.canonicalPath()));
        }
        if (inlineLoadScenario != null) {
            Map<String, Object> copy = att.load.LoadIsolation.deepCopyMap(inlineLoadScenario);
            addLoadScenarioRoots(roots, new LoadScenarioLoader(packageRoot).loadInline(copy));
        }
        return roots.isEmpty() ? null : roots;
    }

    private static void addRunSelectionRoots(Set<SourceCandidateValidator.ExecutionFileRoot> roots,
                                            String packageId, Path packageRoot, FrameworkConfig framework,
                                            WorkerRequest request) throws Exception {
        if (!isBlank(request.nativeCaseSourcePath))
            addNativeDefinitionFlowRoot(roots, packageId, packageRoot, framework, request.nativeCaseSourcePath);
        if (request.nativeSuiteSourcePaths != null && !request.nativeSuiteSourcePaths.isEmpty()) {
            LinkedHashSet<String> selectedDefinitions = selectedNativeSuiteDefinitions(request);
            for (Map.Entry<String, String> entry : request.nativeSuiteSourcePaths.entrySet()) {
                if (entry.getKey() == null || isBlank(entry.getValue())) continue;
                if (!selectedDefinitions.isEmpty() && !selectedDefinitions.contains(entry.getKey())) continue;
                addNativeDefinitionFlowRoot(roots, packageId, packageRoot, framework, entry.getValue());
            }
        }
        if (request.caseIds != null && !request.caseIds.isEmpty())
            addExcelCaseTemplateRoots(roots, packageRoot, framework, request);
    }

    public static LinkedHashSet<String> selectedNativeSuiteDefinitions(WorkerRequest request) {
        LinkedHashSet<String> selected = new LinkedHashSet<>();
        if (request.nativeSuiteQualifiedCaseIds != null) for (String qualified : request.nativeSuiteQualifiedCaseIds) {
            if (isBlank(qualified)) continue;
            int separator = qualified.lastIndexOf('.');
            if (separator > 0 && separator < qualified.length() - 1) selected.add(qualified.substring(0, separator));
        }
        return selected;
    }

    public static SourceCandidateValidator.ExecutionFileRoot nativeDefinitionFlowRoot(
            String packageId, Path packageRoot, FrameworkConfig framework, String relativePath) throws Exception {
        LinkedHashSet<SourceCandidateValidator.ExecutionFileRoot> roots = new LinkedHashSet<>();
        addNativeDefinitionFlowRoot(roots, packageId, packageRoot, framework, relativePath);
        if (roots.size() != 1) throw new IllegalStateException("Native Case must resolve exactly one Flow root");
        return roots.iterator().next();
    }

    private static void addNativeDefinitionFlowRoot(Set<SourceCandidateValidator.ExecutionFileRoot> roots,
                                                    String packageId, Path packageRoot, FrameworkConfig framework,
                                                    String relativePath) throws Exception {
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
        } catch (SourceCandidateValidator.UnresolvedExecutionRootException unresolved) {
            throw unresolved;
        } catch (Exception failure) {
            throw new SourceCandidateValidator.UnresolvedExecutionRootException("flow", relativePath,
                    "Native Case source '" + relativePath + "' is unavailable");
        }
    }

    private static void addExcelCaseTemplateRoots(Set<SourceCandidateValidator.ExecutionFileRoot> roots,
                                                 Path packageRoot, FrameworkConfig framework,
                                                 WorkerRequest request) throws Exception {
        LinkedHashSet<String> selected = new LinkedHashSet<>();
        for (String caseId : request.caseIds) if (!isBlank(caseId)) selected.add(caseId.trim());
        if (selected.isEmpty()) return;
        List<Path> workbooks = excelSuiteWorkbooks(packageRoot, framework, request);
        if (workbooks.isEmpty())
            throw new SourceCandidateValidator.UnresolvedExecutionRootException("template", String.join(",", selected),
                    "Selected Excel Cases have no suite workbook");
        SuiteConfigResolver resolver = new SuiteConfigResolver(packageRoot, framework);
        LinkedHashSet<String> matched = new LinkedHashSet<>();
        for (Path workbook : workbooks) {
            FrameworkConfig suiteConfig = resolver.resolve(workbook);
            for (TestCase testCase : new ExcelTestSuiteLoader(suiteConfig).load(workbook)) {
                if (!selected.contains(testCase.caseId())) continue;
                matched.add(testCase.caseId());
                for (StageCaseData stage : testCase.stages().values()) addExecutionRoot(roots, "template", stage.templateName());
            }
        }
        if (!matched.containsAll(selected)) {
            LinkedHashSet<String> missing = new LinkedHashSet<>(selected);
            missing.removeAll(matched);
            throw new SourceCandidateValidator.UnresolvedExecutionRootException("template", String.join(",", missing),
                    "Selected Excel Case '" + missing.iterator().next() + "' is unavailable");
        }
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
                            "Excel suite '" + suite + "' is unavailable");
                }
            }
        }
        return suites;
    }

    private static void addLoadScenarioRoots(Set<SourceCandidateValidator.ExecutionFileRoot> roots,
                                             LoadScenario scenario) {
        if (scenario == null) return;
        for (LoadWorkload workload : scenario.workloads()) {
            if (workload.mixed()) for (LoadMixEntry entry : workload.mix())
                addExecutionRoot(roots, entry.targetType(), entry.targetId());
            else addExecutionRoot(roots, workload.targetType(), workload.targetId());
        }
    }

    private static void addExecutionTarget(Set<SourceCandidateValidator.ExecutionFileRoot> roots,
                                           Map<String, Object> target) {
        if (target == null || !(target.get("type") instanceof String) || !(target.get("id") instanceof String)) return;
        addExecutionRoot(roots, (String) target.get("type"), (String) target.get("id"));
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
        Result(EffectiveResolution resolution, byte[] compiledPlans, String configurationIdentity) {
            this.resolution = java.util.Objects.requireNonNull(resolution);
            this.compiledPlans = compiledPlans == null ? null : compiledPlans.clone();
            this.configurationIdentity = java.util.Objects.requireNonNull(configurationIdentity);
        }
        public byte[] compiledPlans() { return compiledPlans == null ? null : compiledPlans.clone(); }
    }
}
