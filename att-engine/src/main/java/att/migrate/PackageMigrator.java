/* Author: Jeffrey + ChatGPT */
package att.migrate;

import att.config.ColumnSpecParser;
import att.config.DataColumnConfig;
import att.config.FrameworkConfig;
import att.config.FrameworkConfigLoader;
import att.config.RuntimeConfigPath;
import att.config.StageConfig;
import att.config.SheetGroupConfig;
import att.config.SuiteConfigResolver;
import att.config.YamlSupport;
import att.core.IdentifierValidator;
import att.core.StageCaseData;
import att.core.TestCase;
import att.core.ValueNormalizer;
import att.excel.ExcelHeaderResolver;
import att.excel.ExcelTestSuiteLoader;
import att.flow.FlowRegistry;
import att.security.SecretProtection;
import att.template.StageTemplate;
import att.template.StageTemplateLoader;
import att.template.TemplateAction;
import att.testcase.ResolvedTestCase;
import att.testcase.TestCaseDefinitionResolver;
import att.testcase.TestCaseResolutionResult;
import att.validation.JsonSchemaVerifier;
import att.validation.SchemaFiles;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.ss.util.CellRangeAddress;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Offline Package migration: single-stage Legacy Testcases + Templates → Native Flow +
 * att-testcase/v1 Definitions with sourceWorkbook Excel reports.
 */
public final class PackageMigrator {
    private static final Set<String> SUPPORTED_REPORT_KEYS = supportedReportKeys();
    /** Keys expressible in package.yaml defaults.report.columns (att-package schema). */
    private static final Set<String> PACKAGE_REPORT_KEYS = packageReportKeys();
    private static final Pattern TEMPLATE_REF = Pattern.compile("&\\{(templates/[^}]+)\\}");
    private static final Pattern LEGACY_INPUT_NAME = Pattern.compile(
            "EXEC\\.INPUT(?:\\.name|\\[\\s*['\"]name['\"]\\s*\\])");
    private static final Pattern LEGACY_INPUT_WORKBOOK = Pattern.compile(
            "EXEC\\.INPUT(?:\\.workbook|\\[\\s*['\"]workbook['\"]\\s*\\])");
    private static final Pattern NATIVE_CASE_ID = Pattern.compile("^[A-Za-z0-9_-]{1,128}$");
    private static final Pattern NATIVE_INPUT_NAME = Pattern.compile("^[A-Za-z_][A-Za-z0-9_-]{0,127}$");
    private static final String DYNAMIC_INPUT_PARITY_REASON =
            "Dynamic Legacy input references cannot be proven equivalent to Native Excel inputs; refusing to migrate this Case";
    private static final int EXCEL_MAX_CELL_TEXT_LENGTH = 32767;

    private final Path packageRoot;
    private final FrameworkConfig global;
    private final boolean dryRun;
    private final Path outputRoot;
    private final Path configPath;
    private final Path runtimeConfigRoot;
    private final Map<String, String> preservedReportColumns = new LinkedHashMap<String, String>();
    private boolean reportColumnsRequirePackageOverride;

    public PackageMigrator(Path packageRoot, FrameworkConfig global, boolean dryRun, Path outputRoot) {
        this(packageRoot, global, dryRun, outputRoot, null);
    }

    public PackageMigrator(Path packageRoot, FrameworkConfig global, boolean dryRun, Path outputRoot, Path configPath) {
        this.packageRoot = packageRoot.toAbsolutePath().normalize();
        this.global = global;
        this.dryRun = dryRun;
        this.outputRoot = outputRoot == null ? null : outputRoot.toAbsolutePath().normalize();
        this.configPath = configPath == null ? null : configPath.toAbsolutePath().normalize();
        Path effectiveConfig = this.configPath == null ? RuntimeConfigPath.infer(this.packageRoot, global) : this.configPath;
        this.runtimeConfigRoot = RuntimeConfigPath.root(effectiveConfig).toAbsolutePath().normalize();
    }

    public static Path resolvePackageRoot(String packageId) throws Exception {
        if (packageId == null || packageId.trim().isEmpty())
            throw new IllegalArgumentException("--package <id> is required");
        String id = packageId.trim();
        String home = System.getProperty("att.home");
        if (home == null || home.trim().isEmpty()) home = System.getenv("ATT_HOME");
        if (home == null || home.trim().isEmpty())
            throw new IllegalArgumentException("--package requires ATT_HOME so the logical Package ID can be resolved safely");
        Path packages = java.nio.file.Paths.get(home).toAbsolutePath().normalize().resolve("packages");
        Path root = packages.resolve(id).normalize();
        if (!root.getParent().equals(packages) || Files.isSymbolicLink(packages) || Files.isSymbolicLink(root)
                || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) || !Files.isReadable(root))
            throw new IllegalArgumentException("Package ID is not a readable immediate Package directory under ATT_HOME/packages: " + id);
        Path canonicalPackages = packages.toRealPath();
        Path canonicalRoot = root.toRealPath();
        if (!canonicalRoot.getParent().equals(canonicalPackages))
            throw new IllegalArgumentException("Package root escapes ATT_HOME/packages");
        return canonicalRoot;
    }

    public static void rejectUnsafeOutput(Path sourceRoot, Path output) throws IOException {
        if (output == null) throw new IllegalArgumentException("--output is required unless --dry-run is set");
        Path source = sourceRoot.toRealPath();
        Path destination = output.toAbsolutePath().normalize();
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS))
            throw new IllegalArgumentException("--output destination must not already exist (resolved destination: "
                    + destination + "; source Package root: " + source + "); refusing to overwrite");
        Path destinationParent = destination.getParent();
        if (destinationParent == null || !Files.isDirectory(destinationParent))
            throw new IllegalArgumentException("--output parent directory must already exist (resolved parent: "
                    + destinationParent + "; resolved destination: " + destination
                    + "; source Package root: " + source + ")");
        Path canonicalParent = destinationParent.toRealPath();
        Path resolvedDestination = canonicalParent.resolve(destination.getFileName()).normalize();
        if (resolvedDestination.startsWith(source) || source.startsWith(resolvedDestination))
            throw new IllegalArgumentException("--output destination " + resolvedDestination
                    + " must not overlap source Package root " + source);
    }

    public MigrationResult migrate() throws Exception {
        List<MigrationResourceReport> reports = new ArrayList<MigrationResourceReport>();
        Map<String, String> caseIdMappings = new LinkedHashMap<String, String>();
        StageTemplateLoader templates = new StageTemplateLoader(packageRoot, global.templatesRoot());
        FlowRegistry flows = new FlowRegistry(packageRoot, global, true);
        Set<String> existingFlowIds = new LinkedHashSet<String>(flows.ids());
        Map<String, String> plannedFlowIds = new LinkedHashMap<String, String>();
        Map<String, PlannedSuite> plannedSuites = new LinkedHashMap<String, PlannedSuite>();
        Map<String, PlannedTemplate> plannedTemplates = new LinkedHashMap<String, PlannedTemplate>();

        Set<String> loadTemplateRefs = discoverLoadTemplateRefs();
        Set<String> debugTemplates = discoverDebugTemplates(templates);

        for (String path : templates.paths()) {
            StageTemplate template = templates.load(path);
            String displayName = template.name();
            String description = templateDescription(template);
            String flowId = MigrateIds.flowIdFromTemplatePath(path);
            String flowDir = MigrateIds.flowDirectoryFromId(flowId);
            Map<String, Object> details = new LinkedHashMap<String, Object>();
            details.put("templatePath", "templates/" + path);
            details.put("displayName", displayName);
            if (existingFlowIds.contains(flowId) || plannedFlowIds.containsValue(flowId)) {
                reports.add(resource("template", MigrationStatus.BLOCKED, "templates/" + path, flowDir + "/flow.yaml",
                        displayName, flowId, "Generated Flow ID collides with an existing or planned Flow; refusing ambiguous remap", details));
                continue;
            }
            if (loadTemplateRefs.contains(displayName) || loadTemplateRefs.contains(path)) {
                details.put("excludedConsumer", "LOAD");
                reports.add(resource("template", MigrationStatus.OUT_OF_SCOPE, "templates/" + path, null,
                        displayName, null, "Template is referenced by a Package LOAD scenario; LOAD migration is out of scope", details));
            }
            if (debugTemplates.contains(path)) {
                details.put("excludedConsumer", "template-debug");
                reports.add(resource("template-debug", MigrationStatus.OUT_OF_SCOPE, "templates/" + path + "/debug.yaml", null,
                        displayName, null, "Template Debug sidecar migration is out of scope", new LinkedHashMap<String, Object>(details)));
            }
            plannedFlowIds.put(path, flowId);
            plannedTemplates.put(path, new PlannedTemplate(path, displayName, description, flowId, flowDir, template));
            reports.add(resource("template", MigrationStatus.READY, "templates/" + path, flowDir + "/flow.yaml",
                    displayName, flowId, "Eligible for Template→Flow conversion", details));
        }

        SuiteConfigResolver suiteResolver = new SuiteConfigResolver(packageRoot, global);
        Path testcasesRoot = global.testcasesRoot().isAbsolute() ? global.testcasesRoot() : packageRoot.resolve(global.testcasesRoot());
        if (Files.isDirectory(testcasesRoot)) {
            List<Path> workbooks = new ArrayList<Path>();
            try (java.util.stream.Stream<Path> walk = Files.walk(testcasesRoot)) {
                walk.filter(path -> Files.isRegularFile(path) && path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".xlsx"))
                        .sorted().forEach(workbooks::add);
            }
            for (Path workbook : workbooks) {
                evaluateSuite(workbook, suiteResolver, templates, flows, plannedFlowIds, plannedTemplates, plannedSuites,
                        loadTemplateRefs, reports, caseIdMappings);
            }
        }

        boolean hasEligible = false;
        for (PlannedSuite suite : plannedSuites.values()) {
            if (!suite.blocked) { hasEligible = true; break; }
        }
        boolean collisionBlocked = false;
        try {
            preflightCollisions(plannedTemplates, plannedSuites);
        } catch (IllegalArgumentException collision) {
            reports.add(resource("package", MigrationStatus.BLOCKED, packageRelative(packageRoot), null,
                    null, null, collision.getMessage(), null));
            collisionBlocked = true;
        }
        boolean reportPlanBlocked = false;
        try {
            planReportColumns(plannedSuites, reports);
        } catch (IllegalArgumentException reportConflict) {
            reports.add(resource("package", MigrationStatus.BLOCKED, packageRelative(packageRoot), null,
                    null, null, reportConflict.getMessage(), null));
            reportPlanBlocked = true;
        }
        boolean hasBlocked = hasBlockedAttempt(reports, plannedSuites);
        boolean dynamicInputParityBlocked = hasDynamicInputParityBlock(reports);

        if (!dryRun) {
            rejectUnsafeOutput(packageRoot, outputRoot);
            if (!hasEligible) {
                reports.add(resource("package", MigrationStatus.BLOCKED, packageRelative(packageRoot), null,
                        null, null, "No eligible single-stage suites were found to migrate", null));
            } else if (collisionBlocked || reportPlanBlocked) {
                reports.add(resource("package", MigrationStatus.BLOCKED, packageRelative(packageRoot), null,
                        null, null, "Refusing to write because the migration plan is blocked", null));
            } else if (dynamicInputParityBlocked) {
                reports.add(resource("package", MigrationStatus.BLOCKED, packageRelative(packageRoot), null,
                        null, null,
                        "Refusing partial output because a blocked Legacy dynamic-input suite cannot be retained with proven Package validation",
                        null));
            } else {
                writePackageStaged(plannedTemplates, plannedSuites, reports, caseIdMappings);
                if (hasBlocked) {
                    reports.add(resource("package", MigrationStatus.BLOCKED, packageRelative(packageRoot),
                            outputRoot.toString(), null, null,
                            "Output Package was written for eligible resources only; blocked resources remain unmigrated", null));
                }
            }
        } else {
            for (PlannedSuite suite : plannedSuites.values()) {
                if (suite.blocked) continue;
                markConvertedPreview(reports, "suite", packageRelative(suite.workbook), suite.definitionPath,
                        suite.workbookId, suite.definitionId, "Dry-run: would convert Excel+sidecar to Native Definition");
            }
            for (PlannedTemplate template : plannedTemplates.values()) {
                if (!isTemplateNeeded(template.path, plannedSuites)) continue;
                markConvertedPreview(reports, "template", "templates/" + template.path, template.flowDir + "/flow.yaml",
                        template.displayName, template.flowId, "Dry-run: would convert Template to Flow");
            }
            if (hasEligible && !collisionBlocked && !reportPlanBlocked && !dynamicInputParityBlocked) {
                try {
                    validatePlanInDisposableStaging(plannedTemplates, plannedSuites, reports);
                } catch (Exception validationFailure) {
                    reports.add(resource("package", MigrationStatus.BLOCKED, packageRelative(packageRoot), null,
                            null, null, "Dry-run staging validation failed: " + safe(validationFailure), null));
                }
            }
        }

        // Success requires eligible work and no blocked attempted conversions.
        boolean success = hasEligible && !hasBlockedAttempt(reports, plannedSuites);
        return new MigrationResult(packageRoot, outputRoot, dryRun, success, reports, caseIdMappings);
    }

    private static boolean hasBlockedAttempt(List<MigrationResourceReport> reports, Map<String, PlannedSuite> plannedSuites) {
        for (MigrationResourceReport report : reports) {
            if (report.status() == MigrationStatus.BLOCKED
                    && ("suite".equals(report.kind()) || "template".equals(report.kind()) || "package".equals(report.kind())))
                return true;
        }
        for (PlannedSuite suite : plannedSuites.values()) if (suite.blocked) return true;
        return false;
    }

    private static boolean hasDynamicInputParityBlock(List<MigrationResourceReport> reports) {
        for (MigrationResourceReport report : reports)
            if (DYNAMIC_INPUT_PARITY_REASON.equals(report.reason())) return true;
        return false;
    }

    private void evaluateSuite(Path workbook, SuiteConfigResolver suiteResolver, StageTemplateLoader templates,
                               FlowRegistry flows, Map<String, String> plannedFlowIds,
                               Map<String, PlannedTemplate> plannedTemplates,
                               Map<String, PlannedSuite> plannedSuites, Set<String> loadTemplateRefs,
                               List<MigrationResourceReport> reports, Map<String, String> caseIdMappings) throws Exception {
        String workbookRel = packageRelative(workbook);
        Path sidecar = sidecarPath(workbook);
        String sidecarRel = packageRelative(sidecar);
        Map<String, Object> details = new LinkedHashMap<String, Object>();
        details.put("workbook", workbookRel);
        details.put("sidecar", sidecarRel);
        if (Files.isSymbolicLink(workbook)) {
            reports.add(resource("suite", MigrationStatus.BLOCKED, workbookRel, null, null, null,
                    "Workbook source is a symbolic link; refusing migration", details));
            return;
        }
        if (!Files.isRegularFile(sidecar)) {
            reports.add(resource("suite", MigrationStatus.OUT_OF_SCOPE, workbookRel, null, null, null,
                    "Workbook has no att-sidecar companion; not a Legacy Excel Testcase", details));
            return;
        }
        FrameworkConfig resolved;
        try {
            resolved = suiteResolver.resolve(workbook);
        } catch (Exception e) {
            details.put("field", "sidecar");
            reports.add(resource("suite", MigrationStatus.BLOCKED, workbookRel, null, null, null,
                    "Unable to resolve sidecar: " + safe(e), details));
            return;
        }
        List<StageConfig> stages = resolved.stages();
        details.put("stageCount", Integer.valueOf(stages.size()));
        if (stages.size() != 1) {
            details.put("stages", stageKeys(stages));
            reports.add(resource("suite", MigrationStatus.BLOCKED, workbookRel, null, resolved.workbookId(), null,
                    "MVP migrate requires exactly one Stage; found " + stages.size(), details));
            PlannedSuite blocked = PlannedSuite.blocked(workbook, sidecar, resolved);
            plannedSuites.put(workbookRel, blocked);
            return;
        }
        StageConfig stage = stages.get(0);
        details.put("stageKey", stage.key());
        details.put("templateColumn", stage.template());
        if (!"stop".equals(stage.onFailure()) || !"normal".equals(stage.runWhen())) {
            details.put("onFailure", stage.onFailure());
            details.put("runWhen", stage.runWhen());
            reports.add(resource("suite", MigrationStatus.BLOCKED, workbookRel, null, resolved.workbookId(), null,
                    "Unsupported stage controls onFailure/runWhen for MVP migrate", details));
            plannedSuites.put(workbookRel, PlannedSuite.blocked(workbook, sidecar, resolved));
            return;
        }

        List<TestCase> cases;
        try {
            cases = new ExcelTestSuiteLoader(resolved).load(workbook);
        } catch (Exception e) {
            details.put("field", "excel");
            reports.add(resource("suite", MigrationStatus.BLOCKED, workbookRel, null, resolved.workbookId(), null,
                    "Unable to load Excel cases: " + safe(e), details));
            plannedSuites.put(workbookRel, PlannedSuite.blocked(workbook, sidecar, resolved));
            return;
        }
        if (cases.isEmpty()) {
            reports.add(resource("suite", MigrationStatus.BLOCKED, workbookRel, null, resolved.workbookId(), null,
                    "Workbook contains no Cases to migrate", details));
            plannedSuites.put(workbookRel, PlannedSuite.blocked(workbook, sidecar, resolved));
            return;
        }

        Map<String, List<TestCase>> casesByGroup = new LinkedHashMap<String, List<TestCase>>();
        for (att.config.SheetGroupConfig group : resolved.sheetGroups())
            casesByGroup.put(group.id(), new ArrayList<TestCase>());
        for (TestCase testCase : cases) {
            List<TestCase> groupCases = casesByGroup.get(testCase.groupId());
            if (groupCases == null) {
                details.put("groupId", testCase.groupId());
                reports.add(resource("suite", MigrationStatus.BLOCKED, workbookRel, null, resolved.workbookId(), null,
                        "Workbook loader returned a Case for an undeclared sheet group; refusing to omit it", details));
                plannedSuites.put(workbookRel, PlannedSuite.blocked(workbook, sidecar, resolved));
                return;
            }
            groupCases.add(testCase);
        }
        Map<String, PlannedSuite> workbookSuites = new LinkedHashMap<String, PlannedSuite>();
        Map<String, String> workbookMappings = new LinkedHashMap<String, String>();
        List<MigrationResourceReport> workbookReports = new ArrayList<MigrationResourceReport>();
        for (att.config.SheetGroupConfig group : resolved.sheetGroups()) {
            List<TestCase> groupCases = casesByGroup.get(group.id());
            if (groupCases.isEmpty()) {
                details.put("groupId", group.id());
                details.put("sheet", group.sheetName());
                reports.add(resource("suite", MigrationStatus.BLOCKED, workbookRel, null, resolved.workbookId(), null,
                        "Configured sheet group '" + group.id() + "' has no Cases; refusing to omit the group", details));
                plannedSuites.put(workbookRel, PlannedSuite.blocked(workbook, sidecar, resolved));
                return;
            }
            if (!planSheetGroup(workbook, sidecar, workbookRel, sidecarRel, resolved, group, stage, groupCases,
                    templates, flows, plannedTemplates, workbookSuites, loadTemplateRefs, workbookReports, workbookMappings,
                    resolved.sheetGroups().size() > 1, cases.size())) {
                for (int index = workbookReports.size() - 1; index >= 0; index--) {
                    MigrationResourceReport report = workbookReports.get(index);
                    if (report.status() == MigrationStatus.BLOCKED && "suite".equals(report.kind())) {
                        reports.add(report);
                        break;
                    }
                }
                plannedSuites.put(workbookRel, PlannedSuite.blocked(workbook, sidecar, resolved));
                return;
            }
        }
        plannedSuites.putAll(workbookSuites);
        caseIdMappings.putAll(workbookMappings);
        reports.addAll(workbookReports);
    }

    private boolean planSheetGroup(Path workbook, Path sidecar, String workbookRel, String sidecarRel,
                                   FrameworkConfig resolved, SheetGroupConfig group, StageConfig stage,
                                   List<TestCase> cases, StageTemplateLoader templates, FlowRegistry flows,
                                   Map<String, PlannedTemplate> plannedTemplates,
                                   Map<String, PlannedSuite> plannedSuites, Set<String> loadTemplateRefs,
                                   List<MigrationResourceReport> reports, Map<String, String> existingCaseMappings,
                                   boolean multipleGroups, int workbookCaseCount) throws Exception {
        Map<String, Object> details = new LinkedHashMap<String, Object>();
        details.put("workbook", workbookRel);
        details.put("sidecar", sidecarRel);
        details.put("groupId", group.id());
        details.put("sheet", group.sheetName());
        details.put("stageKey", stage.key());

        String canonicalTemplate = null;
        String templateSelector = null;
        Set<String> overlayKeys = new java.util.TreeSet<String>();
        Set<String> stageColumnKeys = new LinkedHashSet<String>();
        for (DataColumnConfig column : stage.dataColumns()) stageColumnKeys.add(column.key());
        for (TestCase testCase : cases) {
            StageCaseData stageData = testCase.stage(stage.key());
            if (stageData == null) {
                details.put("caseId", testCase.caseId());
                details.put("row", Integer.valueOf(testCase.rowNumber()));
                reports.add(resource("suite", MigrationStatus.BLOCKED, workbookRel, null, resolved.workbookId(), null,
                        "Required stage selector is missing for Case " + testCase.caseId(), details));
                return false;
            }
            String selector = stageData.templateName();
            String path;
            try {
                path = templates.canonicalPath(selector);
            } catch (Exception e) {
                details.put("caseId", testCase.caseId());
                details.put("row", Integer.valueOf(testCase.rowNumber()));
                details.put("column", stage.template());
                details.put("selector", selector);
                reports.add(resource("suite", MigrationStatus.BLOCKED, workbookRel, null, resolved.workbookId(), null,
                        "Unresolved Template selector '" + selector + "' for Case " + testCase.caseId(), details));
                return false;
            }
            if (canonicalTemplate == null) {
                canonicalTemplate = path;
                templateSelector = selector;
            } else if (!canonicalTemplate.equals(path)) {
                details.put("caseId", testCase.caseId());
                details.put("row", Integer.valueOf(testCase.rowNumber()));
                details.put("column", stage.template());
                details.put("expectedTemplate", canonicalTemplate);
                details.put("foundTemplate", path);
                reports.add(resource("suite", MigrationStatus.BLOCKED, workbookRel, null, resolved.workbookId(), null,
                        "Mixed Template selection within one sheet group is out of MVP scope", details));
                return false;
            }
            for (String key : stageData.values().keySet()) {
                if ("name".equals(key) || stageColumnKeys.contains(key)) continue;
                if (!NATIVE_INPUT_NAME.matcher(key).matches()) {
                    details.put("caseId", testCase.caseId());
                    details.put("row", Integer.valueOf(testCase.rowNumber()));
                    details.put("yamlField", key);
                    reports.add(resource("suite", MigrationStatus.BLOCKED, workbookRel, null, resolved.workbookId(), null,
                            "Stage selector overlay key '" + key
                                    + "' is not a valid Native Excel input key; refusing an unfaithful migration", details));
                    return false;
                }
                overlayKeys.add(key);
            }
            if (!MigrateIds.isNativeLocalCaseId(testCase.rowCaseId())) {
                details.put("caseId", testCase.caseId());
                details.put("row", Integer.valueOf(testCase.rowNumber()));
                details.put("rowCaseId", testCase.rowCaseId());
                reports.add(resource("suite", MigrationStatus.BLOCKED, workbookRel, null, resolved.workbookId(), null,
                        "Legacy row Case ID is incompatible with Native local Case ID grammar; refusing silent rename", details));
                return false;
            }
        }

        PlannedTemplate plannedTemplate = plannedTemplates.get(canonicalTemplate);
        if (plannedTemplate == null) {
            details.put("templatePath", canonicalTemplate);
            reports.add(resource("suite", MigrationStatus.BLOCKED, workbookRel, null, resolved.workbookId(), null,
                    "Selected Template is not eligible for Flow conversion", details));
            return false;
        }
        if (loadTemplateRefs.contains(plannedTemplate.displayName) || loadTemplateRefs.contains(canonicalTemplate)) {
            details.put("excludedConsumer", "LOAD");
            reports.add(resource("suite", MigrationStatus.OUT_OF_SCOPE, workbookRel, null, resolved.workbookId(), null,
                    "Suite Template is also a LOAD target; suite can migrate but Template removal is unsafe", details));
        }

        Map<String, String> overlayColumns = new LinkedHashMap<String, String>();
        for (String key : overlayKeys) overlayColumns.put(key, overlayColumnName(group.id(), key));
        String dataColumnsSpec;
        try {
            dataColumnsSpec = mergeDataColumns(resolved.dataColumns(), stage.dataColumns(), overlayColumns);
            for (TestCase testCase : cases) {
                // Legacy resolves the Case map before it applies the Stage map. Scan both source
                // maps independently: a static Stage override does not make an unresolved Case
                // reference safe to discard.
                String dynamicInputKey = firstDynamicInputKey(testCase.caseData(), "workbook");
                if (dynamicInputKey == null) {
                    StageCaseData rawStage = testCase.stage(stage.key());
                    if (rawStage != null) dynamicInputKey = firstDynamicInputKey(rawStage.values(), "name");
                }
                if (dynamicInputKey != null) {
                    details.put("caseId", testCase.caseId());
                    details.put("row", Integer.valueOf(testCase.rowNumber()));
                    details.put("inputKey", dynamicInputKey);
                    throw new IllegalArgumentException(DYNAMIC_INPUT_PARITY_REASON);
                }
                Map<String, Object> effectiveInputs = expectedNativeInputs(testCase, stage);
                for (String key : overlayKeys) {
                    if (!effectiveInputs.containsKey(key)) {
                        details.put("caseId", testCase.caseId());
                        details.put("row", Integer.valueOf(testCase.rowNumber()));
                        details.put("yamlField", key);
                        throw new IllegalArgumentException("Stage selector overlay key '" + key
                                + "' is absent for this Case and has no equivalent Native Excel value; refusing to collapse absent and empty inputs");
                    }
                    yamlCellText(effectiveInputs.get(key));
                }
            }
        } catch (IllegalArgumentException incompatible) {
            details.put("field", "dataColumns");
            reports.add(resource("suite", MigrationStatus.BLOCKED, workbookRel, null, resolved.workbookId(), null,
                    incompatible.getMessage(), details));
            return false;
        }

        List<String> reportWarnings = diagnoseReportColumns(resolved.report().columns());
        for (String warning : reportWarnings) {
            Map<String, Object> reportDetails = new LinkedHashMap<String, Object>(details);
            reportDetails.put("field", "report.columns");
            reports.add(resource("suite-report", MigrationStatus.OUT_OF_SCOPE, sidecarRel, null, resolved.workbookId(), null,
                    warning, reportDetails));
        }
        if (cases.size() > 1000) {
            details.put("caseCount", Integer.valueOf(cases.size()));
            reports.add(resource("suite-report", MigrationStatus.OUT_OF_SCOPE, workbookRel, null, resolved.workbookId(), null,
                    "Source-workbook report supports at most 1000 selected Cases per sheet group; this group has more than 1000. "
                            + "Select <=1000 Cases per report run", details));
        }

        String legacyOnly = legacyOnlyInputReferences(plannedTemplate.template, flows);
        if (legacyOnly != null) {
            details.put("field", "actions");
            details.put("reference", legacyOnly);
            reports.add(resource("suite", MigrationStatus.BLOCKED, workbookRel, null, resolved.workbookId(), null,
                    "Template or reachable Flow references " + legacyOnly
                            + " which Native Excel Definitions do not publish in EXEC.INPUT; refusing silent semantics change",
                    details));
            return false;
        }

        String definitionId = multipleGroups
                ? MigrateIds.definitionIdFromWorkbookIdAndGroup(resolved.workbookId(), group.id())
                : MigrateIds.definitionIdFromWorkbookId(resolved.workbookId());
        String definitionDir = MigrateIds.definitionDirectory(definitionId);
        String definitionPath = definitionDir + "/testcase.yaml";
        String dataPath = MigrateIds.workbookDataPath(workbook.getFileName().toString());
        details.put("flowId", plannedTemplate.flowId);
        details.put("templatePath", "templates/" + canonicalTemplate);
        details.put("templateSelector", templateSelector);
        details.put("caseCount", Integer.valueOf(cases.size()));
        details.put("workbookCaseCount", Integer.valueOf(workbookCaseCount));

        Map<String, String> suiteMappings = new LinkedHashMap<String, String>();
        Set<String> qualified = new LinkedHashSet<String>();
        for (TestCase testCase : cases) {
            String nativeQualified = definitionId + "." + testCase.rowCaseId();
            if (!qualified.add(nativeQualified)) {
                details.put("caseId", testCase.caseId());
                reports.add(resource("suite", MigrationStatus.BLOCKED, workbookRel, null, resolved.workbookId(), null,
                        "Duplicate Native qualified Case ID would be produced for " + nativeQualified, details));
                return false;
            }
            if (existingCaseMappings.containsKey(testCase.caseId())
                    && !nativeQualified.equals(existingCaseMappings.get(testCase.caseId()))) {
                details.put("caseId", testCase.caseId());
                reports.add(resource("suite", MigrationStatus.BLOCKED, workbookRel, null, resolved.workbookId(), null,
                        "Legacy Case ID maps to conflicting Native IDs", details));
                return false;
            }
            suiteMappings.put(testCase.caseId(), nativeQualified);
        }

        try {
            assertNativeExcelCompatibility(workbook, resolved, group, details);
            assertSourceWorkbookReportCompatibility(workbook, resolved, group, dataColumnsSpec, details);
            assertOverlayHeadersAvailable(workbook, resolved, group, overlayColumns);
        } catch (IllegalArgumentException incompatible) {
            reports.add(resource("suite", MigrationStatus.BLOCKED, workbookRel, null, resolved.workbookId(), null,
                    incompatible.getMessage(), details));
            return false;
        }

        PlannedSuite planned = PlannedSuite.ready(workbook, sidecar, resolved, group, plannedTemplate, definitionId,
                definitionPath, dataPath, dataColumnsSpec, overlayColumns, suiteMappings, cases,
                resolved.report().columns());
        plannedSuites.put(workbookRel + "#" + group.id(), planned);
        existingCaseMappings.putAll(suiteMappings);
        reports.add(resource("suite", MigrationStatus.READY, workbookRel, definitionPath, resolved.workbookId(), definitionId,
                "Eligible for Excel+sidecar sheet group → Native Definition conversion with sourceWorkbook report", details));
        return true;
    }

    private void writePackageStaged(Map<String, PlannedTemplate> plannedTemplates, Map<String, PlannedSuite> plannedSuites,
                                    List<MigrationResourceReport> reports, Map<String, String> caseIdMappings) throws Exception {
        Path stagingParent = outputRoot.getParent();
        if (stagingParent == null || !Files.isDirectory(stagingParent, LinkOption.NOFOLLOW_LINKS))
            throw new IllegalArgumentException("--output parent directory must exist");
        if (Files.exists(outputRoot, LinkOption.NOFOLLOW_LINKS))
            throw new FileAlreadyExistsException("--output must not already exist: " + outputRoot);
        Path staging = Files.createTempDirectory(stagingParent, "att-migrate-stage-");
        boolean published = false;
        try {
            writePackageInto(staging, plannedTemplates, plannedSuites, reports);
            validateOutput(staging, plannedSuites, plannedTemplates, reports, outputRoot, false);
            publishStagedPackage(staging, outputRoot);
            published = true;
        } finally {
            if (!published) {
                try { deleteRecursively(staging); } catch (IOException ignored) { }
            }
        }
    }

    private void validatePlanInDisposableStaging(Map<String, PlannedTemplate> plannedTemplates,
                                                 Map<String, PlannedSuite> plannedSuites,
                                                 List<MigrationResourceReport> reports) throws Exception {
        Path stagingParent = packageRoot.getParent() == null
                ? java.nio.file.Paths.get(System.getProperty("java.io.tmpdir"))
                : packageRoot.getParent();
        Path staging = Files.createTempDirectory(stagingParent, "att-migrate-dryrun-");
        try {
            List<MigrationResourceReport> throwaway = new ArrayList<MigrationResourceReport>();
            writePackageInto(staging, plannedTemplates, plannedSuites, throwaway);
            validateOutput(staging, plannedSuites, plannedTemplates, reports, null, true);
        } finally {
            deleteRecursively(staging);
        }
    }

    private void writePackageInto(Path destination, Map<String, PlannedTemplate> plannedTemplates,
                                  Map<String, PlannedSuite> plannedSuites,
                                  List<MigrationResourceReport> reports) throws Exception {
        Files.createDirectories(destination);
        copyPackageTree(packageRoot, destination);

        Set<String> templatesToConvert = new LinkedHashSet<String>();
        for (PlannedSuite suite : plannedSuites.values()) {
            if (suite.blocked) continue;
            templatesToConvert.add(suite.template.path);
        }

        for (String templatePath : templatesToConvert) {
            PlannedTemplate template = plannedTemplates.get(templatePath);
            convertTemplate(destination, template, reports);
            Map<String, Object> details = new LinkedHashMap<String, Object>();
            details.put("templatePath", "templates/" + template.path);
            reports.add(resource("template", MigrationStatus.OUT_OF_SCOPE, "templates/" + template.path, null,
                    template.displayName, template.flowId,
                    "Converted Flow was written; original Template retained conservatively (LOAD/Debug/shared consumers not migrated)",
                    details));
        }

        prepareMigratedWorkbooks(destination, plannedSuites);

        for (PlannedSuite suite : plannedSuites.values()) {
            if (suite.blocked) continue;
            convertSuite(destination, suite, reports);
        }

        preserveReportColumnsInPackageManifest(destination, reports);
    }

    private void prepareMigratedWorkbooks(Path destination, Map<String, PlannedSuite> plannedSuites) throws Exception {
        Map<String, Path> sourceByDataPath = new LinkedHashMap<String, Path>();
        for (PlannedSuite suite : plannedSuites.values()) {
            if (suite.blocked) continue;
            Path source = suite.workbook.toRealPath();
            Path previous = sourceByDataPath.get(suite.dataPath);
            if (previous != null) {
                if (!previous.equals(source))
                    throw new IllegalArgumentException("Migrated workbook destination '" + suite.dataPath
                            + "' is claimed by different source workbooks: " + previous + " and " + source);
                continue;
            }
            sourceByDataPath.put(suite.dataPath, source);
            Path target = destination.resolve(suite.dataPath);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS))
                throw new FileAlreadyExistsException("Migrated workbook destination already exists: " + suite.dataPath);
            Files.createDirectories(target.getParent());
            Files.copy(source, target, LinkOption.NOFOLLOW_LINKS);
        }
        for (PlannedSuite suite : plannedSuites.values()) {
            if (suite.blocked || suite.overlayColumns.isEmpty()) continue;
            materializeOverlayColumns(destination.resolve(suite.dataPath), suite);
        }
    }

    private void materializeOverlayColumns(Path workbookPath, PlannedSuite suite) throws Exception {
        Workbook opened;
        try (InputStream input = Files.newInputStream(workbookPath)) {
            opened = WorkbookFactory.create(input);
        }
        try (Workbook workbook = opened) {
            Sheet sheet = workbook.getSheet(suite.group.sheetName());
            if (sheet == null) throw new IllegalArgumentException("Migrated workbook is missing sheet group '"
                    + suite.group.id() + "' mapped to sheet '" + suite.group.sheetName() + "'");
            Row header = sheet.getRow(suite.resolved.headerRows() - 1);
            if (header == null) header = sheet.createRow(suite.resolved.headerRows() - 1);
            int firstColumn = 0;
            for (Row row : sheet) if (row.getLastCellNum() > firstColumn) firstColumn = row.getLastCellNum();
            if (firstColumn < 0) firstColumn = 0;
            if (firstColumn + suite.overlayColumns.size() > org.apache.poi.ss.SpreadsheetVersion.EXCEL2007.getMaxColumns())
                throw new IllegalArgumentException("Cannot materialize Stage selector overlays: appending columns would exceed the XLSX column limit");
            for (int index = 0; index < suite.overlayColumns.size(); index++) {
                int column = firstColumn + index;
                Cell headerCell = header.createCell(column, CellType.STRING);
                headerCell.setCellValue(new ArrayList<String>(suite.overlayColumns.values()).get(index));
            }
            for (TestCase testCase : suite.cases) {
                int rowIndex = testCase.rowNumber() - 1;
                Row row = sheet.getRow(rowIndex);
                if (row == null) row = sheet.createRow(rowIndex);
                Map<String, Object> inputs = expectedNativeInputs(testCase, suite.resolved.stages().get(0));
                int index = 0;
                for (String key : suite.overlayColumns.keySet()) {
                    if (!inputs.containsKey(key))
                        throw new IllegalStateException("Overlay key lost its preflight value for Case " + testCase.caseId());
                    Cell cell = row.createCell(firstColumn + index++, CellType.STRING);
                    cell.setCellValue(yamlCellText(inputs.get(key)));
                }
            }
            try (java.io.OutputStream output = Files.newOutputStream(workbookPath)) {
                workbook.write(output);
            }
        }
    }

    private static void publishStagedPackage(Path staging, Path destination) throws IOException {
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS))
            throw new FileAlreadyExistsException("--output must not already exist: " + destination);
        Path stagingParent = staging.getParent();
        Path destinationParent = destination.getParent();
        if (stagingParent == null || destinationParent == null
                || !Files.isSameFile(stagingParent, destinationParent))
            throw new IllegalStateException("Staged Package and --output must share the same parent for atomic publication");
        try {
            Files.move(staging, destination, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(staging, destination);
        }
    }

    private void convertTemplate(Path destination, PlannedTemplate template, List<MigrationResourceReport> reports)
            throws Exception {
        Path flowYaml = destination.resolve(template.flowDir).resolve("flow.yaml");
        if (Files.exists(flowYaml, LinkOption.NOFOLLOW_LINKS))
            throw new FileAlreadyExistsException(flowYaml.toString());
        Files.createDirectories(flowYaml.getParent());
        Map<String, Object> document = new LinkedHashMap<String, Object>();
        document.put("schemaVersion", att.Version.FLOW_SCHEMA);
        document.put("id", template.flowId);
        document.put("name", template.displayName);
        if (template.description != null && !template.description.isEmpty())
            document.put("description", template.description);
        Map<String, Object> actions = new LinkedHashMap<String, Object>();
        String oldPrefix = "templates/" + template.path;
        String newPrefix = template.flowDir;
        for (TemplateAction action : template.template.actions()) {
            Map<String, Object> raw = new LinkedHashMap<String, Object>(action.raw());
            rewriteTemplateRefs(raw, oldPrefix, newPrefix);
            actions.put(action.key(), raw);
        }
        document.put("actions", actions);
        MigrateYaml.write(flowYaml, document);

        Path sourceDir = packageRoot.resolve("templates").resolve(template.path);
        if (Files.isDirectory(sourceDir)) {
            try (java.util.stream.Stream<Path> stream = Files.list(sourceDir)) {
                for (Path child : stream.collect(java.util.stream.Collectors.toList())) {
                    String name = child.getFileName().toString();
                    if ("template.yaml".equals(name) || "debug.yaml".equals(name)) continue;
                    if (Files.isSymbolicLink(child)) continue;
                    Path target = flowYaml.getParent().resolve(name);
                    if (Files.exists(target, LinkOption.NOFOLLOW_LINKS))
                        throw new FileAlreadyExistsException("Flow dependency already exists at " + target);
                    if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) copyPackageTree(child, target);
                    else Files.copy(child, target);
                }
            }
        }

        Path schema = SchemaFiles.resolve(destination, "att-flow-v3.6.schema.json");
        Object loaded = YamlSupport.load(flowYaml);
        JsonSchemaVerifier.verify(schema, loaded);
        markConverted(reports, "template", "templates/" + template.path, template.flowDir + "/flow.yaml",
                template.displayName, template.flowId, "Converted Template to Flow");
    }

    private void convertSuite(Path destination, PlannedSuite suite, List<MigrationResourceReport> reports)
            throws Exception {
        Path workbookTarget = destination.resolve(suite.dataPath);
        if (!Files.isRegularFile(workbookTarget, LinkOption.NOFOLLOW_LINKS))
            throw new IllegalStateException("Prepared migrated workbook is missing: " + suite.dataPath);

        Map<String, Object> dataSource = new LinkedHashMap<String, Object>();
        dataSource.put("type", "excel");
        dataSource.put("path", suite.dataPath);
        dataSource.put("sheet", suite.group.sheetName());
        dataSource.put("headerRows", Integer.valueOf(suite.resolved.headerRows()));
        dataSource.put("caseId", suite.resolved.caseIdColumn());
        dataSource.put("tags", suite.resolved.tagsColumn());
        if (suite.dataColumnsSpec != null && !suite.dataColumnsSpec.isEmpty())
            dataSource.put("dataColumns", suite.dataColumnsSpec);

        Map<String, Object> report = new LinkedHashMap<String, Object>();
        report.put("format", "xlsx");
        report.put("template", "sourceWorkbook");

        Map<String, Object> document = new LinkedHashMap<String, Object>();
        document.put("schemaVersion", "att-testcase/v1");
        document.put("id", suite.definitionId);
        document.put("name", suite.resolved.workbookId());
        document.put("flow", suite.template.flowId);
        document.put("dataSource", dataSource);
        document.put("report", report);

        Path definitionFile = destination.resolve(suite.definitionPath);
        if (Files.exists(definitionFile, LinkOption.NOFOLLOW_LINKS))
            throw new FileAlreadyExistsException("Migrated Definition already exists: " + suite.definitionPath);
        MigrateYaml.write(definitionFile, document);

        Path schema = SchemaFiles.resolve(destination, "att-testcase-v1.schema.json");
        JsonSchemaVerifier.verify(schema, YamlSupport.load(definitionFile));

        // Remove obsolete Legacy suite artifacts from the output Package only.
        deleteIfExists(destination.resolve(packageRelative(suite.workbook)));
        deleteIfExists(destination.resolve(packageRelative(suite.sidecar)));
        Path xml = suite.workbook.resolveSibling(fileStem(suite.workbook.getFileName().toString()) + ".xml");
        if (Files.exists(xml)) deleteIfExists(destination.resolve(packageRelative(xml)));

        markConverted(reports, "suite", packageRelative(suite.workbook), suite.definitionPath,
                suite.workbookId, suite.definitionId, "Converted Excel+sidecar to Native Definition with sourceWorkbook report");
    }

    private void validateOutput(Path destination, Map<String, PlannedSuite> plannedSuites,
                                Map<String, PlannedTemplate> plannedTemplates,
                                List<MigrationResourceReport> reports,
                                Path reportedDestination,
                                boolean disposableValidation) throws Exception {
        Path effectiveConfig = configPath != null ? configPath : RuntimeConfigPath.resolve(null, packageRoot);
        FrameworkConfig outputConfig = new FrameworkConfigLoader().load(effectiveConfig, runtimeConfigRoot, destination, null);
        assertReportColumnsPreserved(outputConfig);
        FlowRegistry outputFlows = new FlowRegistry(destination, outputConfig, true);
        TestCaseDefinitionResolver resolver = new TestCaseDefinitionResolver(
                SchemaFiles.resolveVersion(destination, "att-testcase/v1"));
        Set<String> templatesToConvert = new LinkedHashSet<String>();
        for (PlannedSuite suite : plannedSuites.values()) {
            if (suite.blocked) continue;
            templatesToConvert.add(suite.template.path);
            if (!outputFlows.ids().contains(suite.template.flowId))
                throw new IllegalStateException("Migrated Flow is missing from output registry: " + suite.template.flowId);
            TestCaseResolutionResult resolution = resolver.resolve(destination.resolve(suite.definitionPath),
                    destination.getFileName().toString(), destination, outputConfig.templatesRoot(),
                    new TestCaseDefinitionResolver.Options(TestCaseDefinitionResolver.MAX_RECORDS,
                            TestCaseDefinitionResolver.MAX_PREVIEW_CASES, null, () -> false));
            assertCaseParity(suite, resolution);
        }
        for (String templatePath : templatesToConvert) {
            PlannedTemplate template = plannedTemplates.get(templatePath);
            if (!outputFlows.ids().contains(template.flowId))
                throw new IllegalStateException("Migrated Flow ID missing after write: " + template.flowId);
        }
        att.core.ExecutionOptions validationOptions = att.core.ExecutionOptions.forApi(
                "validate", effectiveConfig, null,
                Collections.<Path>emptyList(), null,
                Collections.<String>emptySet(), Collections.<String>emptySet(), Collections.<String>emptySet(),
                "", false, false, true, false, null, "package",
                null, null, null, false, null,
                null, null, null, null, null, null, null, null, null,
                Collections.<String>emptyList());
        att.validation.PackageValidator.ValidationSummary summary =
                new att.validation.PackageValidator(destination, outputConfig, effectiveConfig)
                        .validate(validationOptions);
        if (!summary.valid()) {
            String firstError = null;
            for (att.validation.Diagnostic diagnostic : summary.diagnostics) {
                if (diagnostic.severity() == att.validation.Diagnostic.Severity.ERROR) {
                    firstError = diagnostic.code() + ": " + diagnostic.message();
                    break;
                }
            }
            throw new IllegalStateException("Migrated Package failed PackageValidator --package"
                    + (firstError == null ? "" : " (" + firstError + ")"));
        }
        Map<String, Object> details = new LinkedHashMap<String, Object>();
        details.put("errors", Long.valueOf(summary.errors()));
        details.put("warnings", Long.valueOf(summary.warnings()));
        details.put("configPath", effectiveConfig.toString());
        if (disposableValidation) {
            details.put("disposableStaging", Boolean.TRUE);
            reports.add(resource("package-validation", MigrationStatus.CONVERTED, packageRelative(packageRoot),
                    null, null, null,
                    "PackageValidator --package passed disposable dry-run staging validation (temporary path deleted; not an output location)",
                    details));
        } else {
            String reported = reportedDestination == null ? destination.toString() : reportedDestination.toString();
            reports.add(resource("package-validation", MigrationStatus.CONVERTED, packageRelative(packageRoot),
                    reported, null, null, "PackageValidator --package passed for migrated Package output", details));
        }
    }

    /**
     * Statically detect Native Excel Data Source restrictions that Legacy loaders accept
     * (numeric Case ID cells, case-folded collisions, non-path-safe IDs).
     */
    private static void assertNativeExcelCompatibility(Path workbook, FrameworkConfig resolved, SheetGroupConfig group,
                                                       Map<String, Object> details) throws IOException {
        String sheetName = group.sheetName();
        int headerRows = resolved.headerRows();
        String caseIdHeader = resolved.caseIdColumn();
        try (InputStream stream = Files.newInputStream(workbook);
             Workbook book = WorkbookFactory.create(stream)) {
            Sheet sheet = book.getSheet(sheetName);
            if (sheet == null)
                throw new IllegalArgumentException("Configured Excel sheet does not exist: " + sheetName);
            DataFormatter formatter = new DataFormatter(Locale.ROOT);
            Map<String, Integer> columns;
            try {
                columns = ExcelHeaderResolver.columns(sheet, headerRows, formatter);
            } catch (IllegalArgumentException headers) {
                throw new IllegalArgumentException("Excel headers are invalid for Native Data Source: " + headers.getMessage(),
                        headers);
            }
            Integer caseColumn = columns.get(caseIdHeader);
            if (caseColumn == null)
                throw new IllegalArgumentException("Configured Case ID header '" + caseIdHeader
                        + "' is missing from workbook sheet '" + sheetName + "'");
            Integer tagsColumn = resolved.tagsColumn() == null ? null : columns.get(resolved.tagsColumn());
            Set<Integer> configured = new LinkedHashSet<Integer>();
            configured.add(caseColumn);
            if (tagsColumn != null) configured.add(tagsColumn);
            for (DataColumnConfig column : resolved.dataColumns()) {
                Integer index = columns.get(column.columnName());
                if (index != null) configured.add(index);
            }
            Set<String> foldedIds = new LinkedHashSet<String>();
            for (int rowIndex = headerRows; rowIndex <= sheet.getLastRowNum(); rowIndex++) {
                Row row = sheet.getRow(rowIndex);
                if (row == null || blankConfiguredRow(row, configured, formatter)) continue;
                Cell cell = row.getCell(caseColumn.intValue());
                int displayRow = rowIndex + 1;
                int displayColumn = caseColumn.intValue() + 1;
                details.put("workbook", details.get("workbook"));
                details.put("sheet", sheetName);
                details.put("row", Integer.valueOf(displayRow));
                details.put("column", Integer.valueOf(displayColumn));
                details.put("caseIdHeader", caseIdHeader);
                if (cell == null || cell.getCellType() == CellType.BLANK)
                    throw new IllegalArgumentException("Excel Case ID cell is blank at sheet '" + sheetName
                            + "' row " + displayRow + " column " + displayColumn);
                if (cell.getCellType() != CellType.STRING)
                    throw new IllegalArgumentException("Excel Case ID must be a literal string cell (Native Excel Data Source); found "
                            + cell.getCellType() + " at sheet '" + sheetName + "' row " + displayRow
                            + " column " + displayColumn + " (header '" + caseIdHeader + "')");
                String value = cell.getStringCellValue();
                if (ValueNormalizer.normalize(value).isEmpty())
                    throw new IllegalArgumentException("Excel Case ID cell is blank after blank-marker normalization at sheet '"
                            + sheetName + "' row " + displayRow + " column " + displayColumn);
                if (!value.equals(value.trim()) || !NATIVE_CASE_ID.matcher(value).matches())
                    throw new IllegalArgumentException("Excel Case ID must match [A-Za-z0-9_-]{1,128} without surrounding whitespace at sheet '"
                            + sheetName + "' row " + displayRow + " column " + displayColumn);
                try {
                    IdentifierValidator.caseId("excel", value);
                } catch (RuntimeException failure) {
                    throw new IllegalArgumentException("Excel Case ID is not a path-safe identifier at sheet '"
                            + sheetName + "' row " + displayRow + " column " + displayColumn
                            + ": " + failure.getMessage(), failure);
                }
                String folded = asciiFold(value);
                if (!foldedIds.add(folded))
                    throw new IllegalArgumentException("Excel Case IDs collide under ASCII case folding at sheet '"
                            + sheetName + "' row " + displayRow + " column " + displayColumn
                            + " (value '" + value + "')");
            }
        }
    }

    /**
     * Mirror ExcelReportWriter sourceWorkbook reserved-header and formula-column guards before publication.
     * Reserved data headers come from the merged Native dataColumnsSpec (Case + Stage), matching convertSuite.
     */
    private static void assertSourceWorkbookReportCompatibility(Path workbook, FrameworkConfig resolved,
                                                                SheetGroupConfig group, String dataColumnsSpec,
                                                                Map<String, Object> details) throws IOException {
        Map<String, String> reportColumns = resolved.report() == null ? Collections.<String, String>emptyMap()
                : resolved.report().columns();
        if (reportColumns == null || reportColumns.isEmpty()) return;
        String sheetName = group.sheetName();
        int headerRows = resolved.headerRows();
        String caseIdHeader = resolved.caseIdColumn();
        List<DataColumnConfig> nativeDataColumns;
        try {
            nativeDataColumns = ColumnSpecParser.dataColumns(
                    dataColumnsSpec == null || dataColumnsSpec.isEmpty() ? null : dataColumnsSpec);
        } catch (RuntimeException failure) {
            throw new IllegalArgumentException("Merged Native dataColumns are invalid for sourceWorkbook report preflight: "
                    + failure.getMessage(), failure);
        }
        try (InputStream stream = Files.newInputStream(workbook);
             Workbook book = WorkbookFactory.create(stream)) {
            Sheet sheet = book.getSheet(sheetName);
            if (sheet == null)
                throw new IllegalArgumentException("Configured Excel sheet does not exist: " + sheetName);
            DataFormatter formatter = new DataFormatter(Locale.ROOT);
            Map<String, Integer> sourceColumns;
            try {
                sourceColumns = ExcelHeaderResolver.columns(sheet, headerRows, formatter);
            } catch (IllegalArgumentException headers) {
                throw new IllegalArgumentException("Excel headers are invalid for Native sourceWorkbook report: "
                        + headers.getMessage(), headers);
            }
            Set<String> reservedHeaders = new LinkedHashSet<String>();
            reservedHeaders.add(headerMatchKey(caseIdHeader));
            if (resolved.tagsColumn() != null && !resolved.tagsColumn().trim().isEmpty())
                reservedHeaders.add(headerMatchKey(resolved.tagsColumn()));
            for (DataColumnConfig column : nativeDataColumns) {
                if (column.columnName() != null && !column.columnName().trim().isEmpty())
                    reservedHeaders.add(headerMatchKey(column.columnName()));
                if (SecretProtection.sensitiveName(column.key()) || SecretProtection.sensitiveName(column.columnName()))
                    reservedHeaders.add(headerMatchKey(column.columnName()));
            }
            for (String sourceHeader : sourceColumns.keySet()) {
                if (SecretProtection.sensitiveName(sourceHeader))
                    reservedHeaders.add(headerMatchKey(sourceHeader));
            }
            details.put("workbook", details.get("workbook"));
            details.put("dataColumnsSpec", dataColumnsSpec == null ? "" : dataColumnsSpec);
            Row headerRow = sheet.getRow(headerRows - 1);
            for (Map.Entry<String, String> mapping : reportColumns.entrySet()) {
                String resultHeader = mapping.getValue();
                if (resultHeader == null || resultHeader.trim().isEmpty()) continue;
                details.put("sheet", sheetName);
                details.put("reportKey", mapping.getKey());
                details.put("reportHeader", resultHeader);
                if (reservedHeaders.contains(headerMatchKey(resultHeader)))
                    throw new IllegalArgumentException("Configured result header '" + resultHeader
                            + "' would overwrite Case ID/data/tags/sensitive source columns on sheet '"
                            + sheetName + "' (header '" + resultHeader
                            + "'); Native sourceWorkbook report rejects this layout");
                Integer resultColumn = sourceColumns.get(resultHeader);
                if (resultColumn == null) continue;
                int displayColumn = resultColumn.intValue() + 1;
                details.put("column", Integer.valueOf(displayColumn));
                Cell headerCell = headerRow == null ? null : headerRow.getCell(resultColumn.intValue());
                if (headerCell != null && headerCell.getCellType() == CellType.FORMULA) {
                    details.put("row", Integer.valueOf(headerRows));
                    throw new IllegalArgumentException("Configured result header '" + resultHeader
                            + "' is a formula cell at sheet '" + sheetName + "' row " + headerRows
                            + " column " + displayColumn
                            + "; Native sourceWorkbook report cannot overwrite a formula header");
                }
                for (int rowIndex = headerRows; rowIndex <= sheet.getLastRowNum(); rowIndex++) {
                    Row row = sheet.getRow(rowIndex);
                    if (row == null) continue;
                    Cell existing = row.getCell(resultColumn.intValue());
                    if (existing != null && existing.getCellType() == CellType.FORMULA) {
                        details.put("row", Integer.valueOf(rowIndex + 1));
                        throw new IllegalArgumentException("Configured result header '" + resultHeader
                                + "' has a formula at sheet '" + sheetName + "' row " + (rowIndex + 1)
                                + " column " + displayColumn
                                + "; Native sourceWorkbook report cannot overwrite a formula result column");
                    }
                }
            }
        }
    }

    private static boolean blankConfiguredRow(Row row, Set<Integer> columns, DataFormatter formatter) {
        for (Integer column : columns) {
            Cell cell = row.getCell(column.intValue());
            String text = ValueNormalizer.normalize(cell == null ? "" : formatter.formatCellValue(cell));
            if (!text.isEmpty()) return false;
        }
        return true;
    }

    private static void assertOverlayHeadersAvailable(Path workbookPath, FrameworkConfig resolved, SheetGroupConfig group,
                                                      Map<String, String> overlayColumns) throws IOException {
        if (overlayColumns.isEmpty()) return;
        try (InputStream input = Files.newInputStream(workbookPath);
             Workbook workbook = WorkbookFactory.create(input)) {
            Sheet sheet = workbook.getSheet(group.sheetName());
            if (sheet == null) throw new IllegalArgumentException("Configured Excel sheet does not exist: " + group.sheetName());
            Map<String, Integer> headers = ExcelHeaderResolver.columns(sheet, resolved.headerRows(), new DataFormatter(Locale.ROOT));
            for (String header : overlayColumns.values()) {
                if (headers.containsKey(header))
                    throw new IllegalArgumentException("Cannot materialize selector overlay column '" + header
                            + "' on sheet '" + group.sheetName() + "': that header already exists");
            }
            int firstColumn = 0;
            for (Row row : sheet) if (row.getLastCellNum() > firstColumn) firstColumn = row.getLastCellNum();
            int endColumn = firstColumn + overlayColumns.size();
            if (endColumn > org.apache.poi.ss.SpreadsheetVersion.EXCEL2007.getMaxColumns())
                throw new IllegalArgumentException("Cannot materialize selector overlays on sheet '" + group.sheetName()
                        + "': appended columns would exceed the XLSX column limit");
            for (int index = 0; index < sheet.getNumMergedRegions(); index++) {
                CellRangeAddress region = sheet.getMergedRegion(index);
                boolean intersectsColumns = region.getFirstColumn() < endColumn && region.getLastColumn() >= firstColumn;
                if (intersectsColumns && region.getLastRow() >= resolved.headerRows() - 1) {
                    throw new IllegalArgumentException("Cannot append selector overlay columns to sheet '" + group.sheetName()
                            + "': merged region " + region.formatAsString() + " crosses the appended data columns");
                }
            }
        }
    }

    private static String overlayColumnName(String groupId, String key) {
        String group = MigrateIds.sanitizeSegment(groupId);
        String safeKey = MigrateIds.sanitizeSegment(key);
        if (group.length() > 20) group = group.substring(0, 20);
        if (safeKey.length() > 24) safeKey = safeKey.substring(0, 24);
        if (group.isEmpty()) group = "group";
        if (safeKey.isEmpty()) safeKey = "value";
        return "ATT_MIGRATED_OVERLAY_" + group + "_" + safeKey + "_"
                + MigrateIds.shortHash(String.valueOf(groupId) + "\n" + key);
    }

    private static String yamlCellText(Object value) {
        normalizeNativeYamlValue(value, "$", 0, new int[]{0}, new IdentityHashMap<Object, Boolean>());
        String serialized;
        try {
            // Literal "null" is a Legacy blank marker before Native YAML parsing; "~" keeps
            // the same explicit null value while surviving that shared normalization step.
            serialized = value == null ? "~" : new Yaml().dump(value).trim();
        } catch (RuntimeException failure) {
            throw new IllegalArgumentException("Stage selector overlay contains a value that cannot be materialized safely", failure);
        }
        if (serialized.length() > EXCEL_MAX_CELL_TEXT_LENGTH)
            throw new IllegalArgumentException("Stage selector overlay exceeds the XLSX cell text limit after YAML materialization");
        Object reparsed;
        try {
            reparsed = YamlSupport.parse(serialized);
        } catch (RuntimeException failure) {
            throw new IllegalArgumentException("Stage selector overlay could not be safely round-tripped into an XLSX cell", failure);
        }
        Object normalized = normalizeNativeYamlValue(reparsed, "$", 0, new int[]{0}, new IdentityHashMap<Object, Boolean>());
        Object expected = normalizeNativeYamlValue(value, "$", 0, new int[]{0}, new IdentityHashMap<Object, Boolean>());
        if (!Objects.equals(expected, normalized))
            throw new IllegalArgumentException("Stage selector overlay YAML materialization would change an input value or type");
        return serialized;
    }

    private static Object normalizeNativeYamlValue(Object value, String path, int depth, int[] nodes,
                                                   IdentityHashMap<Object, Boolean> active) {
        if (depth > 64 || ++nodes[0] > 100000)
            throw new IllegalArgumentException("Stage selector overlay exceeds the Native YAML value depth or node limit");
        if (value == null || value instanceof Boolean || value instanceof Byte || value instanceof Short
                || value instanceof Integer || value instanceof Long || value instanceof java.math.BigInteger
                || value instanceof java.math.BigDecimal) return value;
        if (value instanceof Float) {
            float number = ((Float) value).floatValue();
            if (Float.isInfinite(number) || Float.isNaN(number))
                throw new IllegalArgumentException("Stage selector overlay contains a non-finite number at " + path);
            return value;
        }
        if (value instanceof Double) {
            double number = ((Double) value).doubleValue();
            if (Double.isInfinite(number) || Double.isNaN(number))
                throw new IllegalArgumentException("Stage selector overlay contains a non-finite number at " + path);
            return value;
        }
        if (value instanceof String) return ValueNormalizer.normalize((String) value);
        if (active.put(value, Boolean.TRUE) != null)
            throw new IllegalArgumentException("Stage selector overlay contains a recursive YAML alias at " + path);
        try {
            if (value instanceof Map<?, ?>) {
                Map<String, Object> normalized = new LinkedHashMap<String, Object>();
                for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                    if (!(entry.getKey() instanceof String))
                        throw new IllegalArgumentException("Stage selector overlay YAML mapping keys must be strings at " + path);
                    String key = (String) entry.getKey();
                    normalized.put(key, normalizeNativeYamlValue(entry.getValue(), path + "." + key,
                            depth + 1, nodes, active));
                }
                return normalized;
            }
            if (value instanceof Iterable<?>) {
                List<Object> normalized = new ArrayList<Object>();
                int index = 0;
                for (Object item : (Iterable<?>) value)
                    normalized.add(normalizeNativeYamlValue(item, path + "[" + index++ + "]", depth + 1, nodes, active));
                return normalized;
            }
        } finally {
            active.remove(value);
        }
        throw new IllegalArgumentException("Stage selector overlay contains an unsupported YAML value type at " + path);
    }

    /** Match ExcelHeaderResolver.matchKey without relying on its package-private visibility. */
    private static String headerMatchKey(String value) {
        String normalized = ValueNormalizer.normalize(value);
        StringBuilder key = new StringBuilder(normalized.length());
        for (int index = 0; index < normalized.length(); index++) {
            char character = normalized.charAt(index);
            if (!Character.isWhitespace(character) && !Character.isSpaceChar(character)) key.append(character);
        }
        return key.toString();
    }

    private static String asciiFold(String value) {
        StringBuilder folded = new StringBuilder(value.length());
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            folded.append(current >= 'A' && current <= 'Z' ? (char) (current + ('a' - 'A')) : current);
        }
        return folded.toString();
    }

    private static Path sidecarPath(Path workbook) {
        String file = workbook.getFileName().toString();
        String yaml = file.replaceFirst("(?i)\\.xlsx$", ".yaml");
        return workbook.resolveSibling(yaml);
    }

    private static void copyPackageTree(Path source, Path destination) throws IOException {
        Files.walkFileTree(source, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (Files.isSymbolicLink(dir)) return FileVisitResult.SKIP_SUBTREE;
                String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
                if (dir.equals(source)) {
                    Files.createDirectories(destination);
                    return FileVisitResult.CONTINUE;
                }
                if ("output".equals(name) || ".git".equals(name)) return FileVisitResult.SKIP_SUBTREE;
                Path relative = source.relativize(dir);
                Files.createDirectories(destination.resolve(relative));
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (Files.isSymbolicLink(file)) return FileVisitResult.CONTINUE;
                Path relative = source.relativize(file);
                Path target = destination.resolve(relative);
                Files.createDirectories(target.getParent());
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS))
                    throw new FileAlreadyExistsException("Package copy destination already exists: " + relative);
                Files.copy(file, target);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private void preflightCollisions(Map<String, PlannedTemplate> plannedTemplates, Map<String, PlannedSuite> plannedSuites)
            throws IOException {
        Set<String> claimed = new LinkedHashSet<String>();
        Set<String> claimedFolded = new LinkedHashSet<String>();
        Set<String> claimedDefinitionIds = new LinkedHashSet<String>();
        Set<String> claimedFlowIds = new LinkedHashSet<String>();
        Map<String, String> existingFolded = indexExistingRelativePaths();
        Map<String, String> workbookSourcesByDestination = new LinkedHashMap<String, String>();
        for (PlannedSuite suite : plannedSuites.values()) {
            if (suite.blocked) continue;
            String sourceIdentity = suite.workbook.toRealPath().toString();
            String priorWorkbook = workbookSourcesByDestination.get(suite.dataPath);
            if (priorWorkbook == null) {
                claimPath(claimed, claimedFolded, suite.dataPath, "Migrated workbook destination");
                workbookSourcesByDestination.put(suite.dataPath, sourceIdentity);
            } else if (!priorWorkbook.equals(sourceIdentity)) {
                throw new IllegalArgumentException("Migrated workbook destination '" + suite.dataPath
                        + "' collides across different source workbooks");
            }
            claimPath(claimed, claimedFolded, suite.definitionPath, "Migrated Definition destination");
            if (!claimedDefinitionIds.add(suite.definitionId.toLowerCase(Locale.ROOT)))
                throw new IllegalArgumentException("Migrated Definition ID collides with another planned Definition: "
                        + suite.definitionId);
            rejectExistingAlias(existingFolded, suite.dataPath, "Migrated workbook destination");
            rejectExistingAlias(existingFolded, suite.definitionPath, "Migrated Definition destination");
        }
        Set<String> uniqueTemplates = new LinkedHashSet<String>();
        for (PlannedSuite suite : plannedSuites.values()) {
            if (suite.blocked || suite.template == null) continue;
            uniqueTemplates.add(suite.template.path);
        }
        for (String templatePath : uniqueTemplates) {
            PlannedTemplate template = plannedTemplates.get(templatePath);
            if (template == null) continue;
            String flowPath = template.flowDir + "/flow.yaml";
            claimPath(claimed, claimedFolded, flowPath, "Migrated Flow destination");
            if (!claimedFlowIds.add(template.flowId.toLowerCase(Locale.ROOT)))
                throw new IllegalArgumentException("Migrated Flow ID collides with another planned Flow: "
                        + template.flowId);
            rejectExistingAlias(existingFolded, flowPath, "Migrated Flow destination");
        }
    }

    private Map<String, String> indexExistingRelativePaths() throws IOException {
        Map<String, String> folded = new LinkedHashMap<String, String>();
        try (java.util.stream.Stream<Path> walk = Files.walk(packageRoot)) {
            for (Path path : walk.filter(candidate -> !Files.isSymbolicLink(candidate))
                    .collect(java.util.stream.Collectors.toList())) {
                if (path.equals(packageRoot)) continue;
                String relative = packageRoot.relativize(path).toString().replace('\\', '/');
                String name = path.getFileName() == null ? "" : path.getFileName().toString();
                if ("output".equals(name) || ".git".equals(name)) continue;
                if (relative.startsWith("output/") || relative.startsWith(".git/")) continue;
                folded.putIfAbsent(relative.toLowerCase(Locale.ROOT), relative);
            }
        }
        return folded;
    }

    private static void rejectExistingAlias(Map<String, String> existingFolded, String relative, String owner) {
        String normalized = relative.replace('\\', '/');
        String existing = existingFolded.get(normalized.toLowerCase(Locale.ROOT));
        if (existing != null)
            throw new IllegalArgumentException(owner + " collides with existing Package path '"
                    + existing + "' (planned: " + normalized + ")");
    }

    private static void claimPath(Set<String> claimed, Set<String> claimedFolded, String relative, String owner) {
        String normalized = relative.replace('\\', '/');
        String folded = normalized.toLowerCase(Locale.ROOT);
        if (!claimed.add(normalized) || !claimedFolded.add(folded))
            throw new IllegalArgumentException(owner + " collides with another planned migration path: " + relative);
    }

    private void planReportColumns(Map<String, PlannedSuite> plannedSuites, List<MigrationResourceReport> reports)
            throws Exception {
        preservedReportColumns.clear();
        reportColumnsRequirePackageOverride = false;
        Map<String, String> globalColumns = global.report().columns();
        for (PlannedSuite suite : plannedSuites.values()) {
            if (suite.blocked || suite.reportColumns == null) continue;
            String sidecarRel = packageRelative(suite.sidecar);
            for (Map.Entry<String, String> entry : suite.reportColumns.entrySet()) {
                String key = entry.getKey();
                String header = entry.getValue();
                if (!SUPPORTED_REPORT_KEYS.contains(key)) continue;
                if (!PACKAGE_REPORT_KEYS.contains(key)) {
                    String globalHeader = globalColumns.get(key);
                    if (globalHeader == null || !globalHeader.equals(header))
                        throw new IllegalArgumentException("Legacy report column '" + key
                                + "' cannot be expressed in package.yaml defaults.report.columns (including "
                                + sidecarRel + "); refusing silent mapping loss");
                    continue;
                }
                String previous = preservedReportColumns.get(key);
                if (previous != null && !previous.equals(header))
                    throw new IllegalArgumentException("Conflicting Legacy report column mapping for key '"
                            + key + "' across eligible sidecars (including " + sidecarRel + ")");
                preservedReportColumns.put(key, header);
                String globalHeader = globalColumns.get(key);
                if (globalHeader == null || !globalHeader.equals(header))
                    reportColumnsRequirePackageOverride = true;
            }
            for (String key : PACKAGE_REPORT_KEYS) {
                if (!suite.reportColumns.containsKey(key)) continue;
                if (!preservedReportColumns.containsKey(key))
                    preservedReportColumns.put(key, suite.reportColumns.get(key));
            }
        }
        if (!reportColumnsRequirePackageOverride) return;
        List<String> retained = retainedReportConsumers(plannedSuites);
        if (!retained.isEmpty())
            throw new IllegalArgumentException("Package-wide report.columns override would change retained consumers: "
                    + retained + "; refusing silent report mapping change");
        Map<String, String> existingManifest = existingPackageReportColumns();
        for (String key : PACKAGE_REPORT_KEYS) {
            String planned = preservedReportColumns.get(key);
            if (planned == null) continue;
            String existing = existingManifest.get(key);
            if (existing != null && !existing.equals(planned))
                throw new IllegalArgumentException("package.yaml defaults.report.columns." + key
                        + " already declares '" + existing + "' which conflicts with migrated mapping '"
                        + planned + "'");
        }
        Map<String, Object> details = new LinkedHashMap<String, Object>();
        details.put("columns", new LinkedHashMap<String, String>(preservedReportColumns));
        reports.add(resource("package-report", MigrationStatus.READY, "package.yaml", "package.yaml",
                null, null, "Eligible suites require package.yaml defaults.report.columns override", details));
    }

    private List<String> retainedReportConsumers(Map<String, PlannedSuite> plannedSuites) throws IOException {
        List<String> retained = new ArrayList<String>();
        for (PlannedSuite suite : plannedSuites.values()) {
            if (suite.blocked)
                retained.add(packageRelative(suite.workbook));
        }
        Path testcaseRoot = global.testcasesRoot().isAbsolute() ? global.testcasesRoot()
                : packageRoot.resolve(global.testcasesRoot());
        if (Files.isDirectory(testcaseRoot)) {
            try (java.util.stream.Stream<Path> walk = Files.walk(testcaseRoot)) {
                for (Path path : walk.filter(candidate -> Files.isRegularFile(candidate)
                        && "testcase.yaml".equals(candidate.getFileName().toString()))
                        .collect(java.util.stream.Collectors.toList())) {
                    retained.add(packageRelative(path));
                }
            }
        }
        return retained;
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> existingPackageReportColumns() throws Exception {
        Path manifest = packageRoot.resolve("package.yaml");
        Map<String, String> columns = new LinkedHashMap<String, String>();
        if (!Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS)) return columns;
        Object loaded = YamlSupport.load(manifest);
        if (!(loaded instanceof Map)) return columns;
        Object defaults = ((Map<?, ?>) loaded).get("defaults");
        if (!(defaults instanceof Map)) return columns;
        Object report = ((Map<?, ?>) defaults).get("report");
        if (!(report instanceof Map)) return columns;
        Object configured = ((Map<?, ?>) report).get("columns");
        if (!(configured instanceof Map)) return columns;
        for (Map.Entry<?, ?> entry : ((Map<?, ?>) configured).entrySet())
            columns.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
        return columns;
    }

    @SuppressWarnings("unchecked")
    private void preserveReportColumnsInPackageManifest(Path destination, List<MigrationResourceReport> reports)
            throws Exception {
        if (!reportColumnsRequirePackageOverride || preservedReportColumns.isEmpty()) return;
        Path manifest = destination.resolve("package.yaml");
        Map<String, Object> document;
        if (Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS)) {
            Object loaded = YamlSupport.load(manifest);
            if (!(loaded instanceof Map)) throw new IllegalStateException("package.yaml must be a YAML map");
            document = new LinkedHashMap<String, Object>((Map<String, Object>) loaded);
        } else {
            document = new LinkedHashMap<String, Object>();
            document.put("schemaVersion", "att-package/v1");
        }
        Map<String, Object> defaults = mapChild(document, "defaults");
        Map<String, Object> report = mapChild(defaults, "report");
        Map<String, Object> columns = mapChild(report, "columns");
        for (String key : PACKAGE_REPORT_KEYS) {
            String header = preservedReportColumns.get(key);
            if (header == null) continue;
            Object existing = columns.get(key);
            if (existing != null && !String.valueOf(existing).equals(header))
                throw new IllegalStateException("package.yaml defaults.report.columns." + key
                        + " conflicts with migrated Sidecar mapping");
            columns.put(key, header);
        }
        MigrateYaml.write(manifest, document);
        Map<String, Object> details = new LinkedHashMap<String, Object>();
        details.put("columns", new LinkedHashMap<String, String>(preservedReportColumns));
        reports.add(resource("package-report", MigrationStatus.CONVERTED, "package.yaml", "package.yaml",
                null, null, "Preserved supported Legacy report.columns into package.yaml defaults.report.columns", details));
    }

    private void assertReportColumnsPreserved(FrameworkConfig outputConfig) {
        if (!reportColumnsRequirePackageOverride) return;
        Map<String, String> effective = outputConfig.report().columns();
        for (String key : PACKAGE_REPORT_KEYS) {
            String expected = preservedReportColumns.get(key);
            if (expected == null) continue;
            if (!expected.equals(effective.get(key)))
                throw new IllegalStateException("Migrated Package report column '" + key
                        + "' was not preserved in effective FrameworkConfig.report().columns()");
        }
    }

    private static String legacyOnlyInputReferences(StageTemplate template, FlowRegistry flows) {
        for (TemplateAction action : template.actions()) {
            String hit = scanLegacyInput(action.raw());
            if (hit != null) return hit;
        }
        return scanReachableFlows(template.actions(), flows, new LinkedHashSet<String>());
    }

    private static String scanReachableFlows(List<TemplateAction> actions, FlowRegistry flows, Set<String> visited) {
        for (TemplateAction action : actions) {
            if (!"flow".equalsIgnoreCase(action.type())) continue;
            String use = action.use();
            if (use == null || use.trim().isEmpty())
                return "unresolved nested Flow invocation";
            if (!visited.add(use)) continue;
            att.flow.FlowDefinition flow = flows.get(use);
            if (flow == null) return "unresolved nested Flow '" + use + "'";
            for (TemplateAction nested : flow.actions()) {
                String hit = scanLegacyInput(nested.raw());
                if (hit != null) return hit + " via Flow " + use;
            }
            String deeper = scanReachableFlows(flow.actions(), flows, visited);
            if (deeper != null) return deeper;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static String scanLegacyInput(Object node) {
        if (node instanceof String) {
            String text = (String) node;
            if (LEGACY_INPUT_NAME.matcher(text).find()) return "EXEC.INPUT.name";
            if (LEGACY_INPUT_WORKBOOK.matcher(text).find()) return "EXEC.INPUT.workbook";
            return null;
        }
        if (node instanceof Map) {
            for (Object value : ((Map<?, ?>) node).values()) {
                String hit = scanLegacyInput(value);
                if (hit != null) return hit;
            }
        } else if (node instanceof List) {
            for (Object value : (List<?>) node) {
                String hit = scanLegacyInput(value);
                if (hit != null) return hit;
            }
        }
        return null;
    }

    private static void assertCaseParity(PlannedSuite suite, TestCaseResolutionResult resolution) {
        List<ResolvedTestCase> nativeCases = resolution.selectedCases();
        if (nativeCases.size() != suite.cases.size())
            throw new IllegalStateException("Migrated Case count mismatch for " + suite.definitionId
                    + ": legacy=" + suite.cases.size() + " native=" + nativeCases.size());
        for (int i = 0; i < suite.cases.size(); i++) {
            TestCase legacy = suite.cases.get(i);
            ResolvedTestCase nativeCase = nativeCases.get(i);
            if (!legacy.rowCaseId().equals(nativeCase.caseId()))
                throw new IllegalStateException("Migrated Case order/ID mismatch at index " + i
                        + ": legacy rowCaseId=" + legacy.rowCaseId() + " native=" + nativeCase.caseId());
            String expectedQualified = suite.definitionId + "." + legacy.rowCaseId();
            if (!expectedQualified.equals(nativeCase.qualifiedCaseId()))
                throw new IllegalStateException("Migrated qualified Case ID mismatch: expected "
                        + expectedQualified + " found " + nativeCase.qualifiedCaseId());
            if (!legacy.tags().equals(nativeCase.tags()))
                throw new IllegalStateException("Migrated tags mismatch for " + expectedQualified);
            if (nativeCase.sourceProvenance().row() == null
                    || nativeCase.sourceProvenance().row().intValue() != legacy.rowNumber())
                throw new IllegalStateException("Migrated physical row mismatch for " + expectedQualified);
            Map<String, Object> expectedInputs = expectedNativeInputs(legacy, suite.resolved.stages().get(0));
            if (!inputKeysEqual(expectedInputs, nativeCase.inputs()))
                throw new IllegalStateException("Migrated effective inputs mismatch for " + expectedQualified
                        + ": expected key/types=" + inputTypeSummary(expectedInputs)
                        + ", native key/types=" + inputTypeSummary(nativeCase.inputs()) + " (values omitted)");
        }
    }

    private static Map<String, String> inputTypeSummary(Map<String, Object> values) {
        Map<String, String> result = new LinkedHashMap<String, String>();
        for (Map.Entry<String, Object> entry : values.entrySet())
            result.put(entry.getKey(), entry.getValue() == null ? "null" : entry.getValue().getClass().getSimpleName());
        return result;
    }

    private static boolean inputKeysEqual(Map<String, Object> expected, Map<String, Object> actual) {
        if (expected.size() != actual.size()) return false;
        if (!expected.keySet().equals(actual.keySet())) return false;
        for (Map.Entry<String, Object> entry : expected.entrySet()) {
            if (!Objects.equals(entry.getValue(), actual.get(entry.getKey()))) return false;
        }
        return true;
    }

    private static Map<String, Object> expectedNativeInputs(TestCase legacy, StageConfig stage) {
        Map<String, Object> expected = new LinkedHashMap<String, Object>();
        for (Map.Entry<String, Object> entry : legacy.caseData().entrySet()) {
            if ("workbook".equals(entry.getKey())) continue;
            expected.put(entry.getKey(), entry.getValue());
        }
        StageCaseData stageData = legacy.stage(stage.key());
        if (stageData != null) {
            for (Map.Entry<String, Object> entry : stageData.values().entrySet()) {
                if ("name".equals(entry.getKey())) continue;
                expected.put(entry.getKey(), entry.getValue());
            }
        }
        return expected;
    }

    /**
     * Legacy Run resolves ${Context} and @{testdata} expressions in the Case map, then resolves
     * Stage values against that Context before publishing the Stage input. Native Excel Definitions
     * currently publish the cell values directly. Do not migrate either raw map containing a marker
     * unless both paths have a demonstrably equivalent resolver; callers expose only the top-level
     * input key in diagnostics.
     */
    private static String firstDynamicInputKey(Map<String, Object> inputs, String excludedKey) {
        for (Map.Entry<String, Object> entry : inputs.entrySet())
            if (!Objects.equals(excludedKey, entry.getKey())
                    && containsLegacyInputReference(entry.getValue())) return entry.getKey();
        return null;
    }

    private static boolean containsLegacyInputReference(Object value) {
        if (value instanceof String) {
            String text = (String) value;
            return text.contains("${") || text.contains("@{");
        }
        if (value instanceof Map) {
            for (Object nested : ((Map<?, ?>) value).values())
                if (containsLegacyInputReference(nested)) return true;
        } else if (value instanceof Iterable) {
            for (Object nested : (Iterable<?>) value)
                if (containsLegacyInputReference(nested)) return true;
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private Set<String> discoverLoadTemplateRefs() throws IOException {
        Set<String> refs = new LinkedHashSet<String>();
        Path loadRoot = packageRoot.resolve("load");
        if (!Files.isDirectory(loadRoot)) return refs;
        try (java.util.stream.Stream<Path> walk = Files.walk(loadRoot)) {
            for (Path file : walk.filter(path -> Files.isRegularFile(path) && path.getFileName().toString().endsWith(".yaml"))
                    .collect(java.util.stream.Collectors.toList())) {
                Object loaded;
                try {
                    loaded = YamlSupport.load(file);
                } catch (Exception ignored) {
                    continue;
                }
                collectLoadTemplateRefs(loaded, refs);
            }
        }
        return refs;
    }

    @SuppressWarnings("unchecked")
    private static void collectLoadTemplateRefs(Object node, Set<String> refs) {
        if (node instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) node;
            Object type = map.get("type");
            Object id = map.get("id");
            if (type != null && id != null && "template".equals(String.valueOf(type).trim()))
                refs.add(String.valueOf(id).trim());
            Object target = map.get("target");
            if (target instanceof Map) {
                Map<?, ?> targetMap = (Map<?, ?>) target;
                if ("template".equals(String.valueOf(targetMap.get("type")).trim()) && targetMap.get("id") != null)
                    refs.add(String.valueOf(targetMap.get("id")).trim());
            }
            for (Object value : map.values()) collectLoadTemplateRefs(value, refs);
        } else if (node instanceof List) {
            for (Object value : (List<?>) node) collectLoadTemplateRefs(value, refs);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapChild(Map<String, Object> parent, String key) {
        Object existing = parent.get(key);
        if (existing instanceof Map) {
            Map<String, Object> copy = new LinkedHashMap<String, Object>();
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) existing).entrySet())
                copy.put(String.valueOf(entry.getKey()), entry.getValue());
            parent.put(key, copy);
            return copy;
        }
        Map<String, Object> created = new LinkedHashMap<String, Object>();
        parent.put(key, created);
        return created;
    }

    private Set<String> discoverDebugTemplates(StageTemplateLoader templates) throws IOException {
        Set<String> refs = new LinkedHashSet<String>();
        for (String path : templates.paths()) {
            if (Files.isRegularFile(packageRoot.resolve("templates").resolve(path).resolve("debug.yaml")))
                refs.add(path);
        }
        return refs;
    }

    private static String mergeDataColumns(List<DataColumnConfig> caseColumns, List<DataColumnConfig> stageColumns,
                                          Map<String, String> overlayColumns) {
        Map<String, DataColumnConfig> merged = new LinkedHashMap<String, DataColumnConfig>();
        for (DataColumnConfig column : caseColumns) merged.put(column.key(), column);
        for (DataColumnConfig column : stageColumns) {
            DataColumnConfig previous = merged.get(column.key());
            if (previous != null && (!previous.columnName().equals(column.columnName()) || previous.yaml() != column.yaml()))
                throw new IllegalArgumentException("Case and stage dataColumns collide on key '" + column.key()
                        + "' with different column mappings");
            merged.put(column.key(), column);
        }
        for (Map.Entry<String, String> overlay : overlayColumns.entrySet())
            merged.put(overlay.getKey(), new DataColumnConfig(overlay.getKey(), overlay.getValue(), true));
        if (merged.isEmpty()) return "";
        StringBuilder spec = new StringBuilder();
        for (DataColumnConfig column : merged.values()) {
            if (spec.length() > 0) spec.append(", ");
            String key = needsQuote(column.key()) ? quote(column.key()) : column.key();
            String name = needsQuote(column.columnName()) ? quote(column.columnName()) : column.columnName();
            spec.append(key).append('=').append(name);
            if (column.yaml()) spec.append("(yaml)");
        }
        return spec.toString();
    }

    private static List<String> diagnoseReportColumns(Map<String, String> columns) {
        List<String> warnings = new ArrayList<String>();
        if (columns == null || columns.isEmpty()) return warnings;
        for (String key : columns.keySet()) {
            if (!SUPPORTED_REPORT_KEYS.contains(key))
                warnings.add("Unsupported Legacy report column key '" + key + "' for Native sourceWorkbook reporting");
        }
        return warnings;
    }

    private static Set<String> supportedReportKeys() {
        Set<String> keys = new LinkedHashSet<String>();
        keys.add("result");
        keys.add("durationMs");
        keys.add("expectedResult");
        keys.add("actualResult");
        keys.add("caseLog");
        keys.add("reportLink");
        keys.add("runTime");
        keys.add("execId");
        return Collections.unmodifiableSet(keys);
    }

    private static Set<String> packageReportKeys() {
        Set<String> keys = new LinkedHashSet<String>();
        keys.add("result");
        keys.add("durationMs");
        keys.add("expectedResult");
        keys.add("actualResult");
        keys.add("caseLog");
        return Collections.unmodifiableSet(keys);
    }

    private static String templateDescription(StageTemplate template) throws Exception {
        Object loaded = YamlSupport.load(template.sourceFile());
        if (!(loaded instanceof Map)) return "";
        Object description = ((Map<?, ?>) loaded).get("description");
        return description == null ? "" : String.valueOf(description);
    }

    @SuppressWarnings("unchecked")
    private static void rewriteTemplateRefs(Object node, String oldPrefix, String newPrefix) {
        if (node instanceof Map) {
            Map<String, Object> map = (Map<String, Object>) node;
            for (Map.Entry<String, Object> entry : map.entrySet()) {
                Object value = entry.getValue();
                if (value instanceof String) entry.setValue(rewriteText((String) value, oldPrefix, newPrefix));
                else rewriteTemplateRefs(value, oldPrefix, newPrefix);
            }
        } else if (node instanceof List) {
            List<Object> list = (List<Object>) node;
            for (int i = 0; i < list.size(); i++) {
                Object value = list.get(i);
                if (value instanceof String) list.set(i, rewriteText((String) value, oldPrefix, newPrefix));
                else rewriteTemplateRefs(value, oldPrefix, newPrefix);
            }
        }
    }

    private static String rewriteText(String text, String oldPrefix, String newPrefix) {
        Matcher matcher = TEMPLATE_REF.matcher(text);
        StringBuffer buffer = new StringBuffer();
        while (matcher.find()) {
            String path = matcher.group(1);
            String replacement = path.startsWith(oldPrefix + "/") || path.equals(oldPrefix)
                    ? "&{" + newPrefix + path.substring(oldPrefix.length()) + "}"
                    : matcher.group();
            matcher.appendReplacement(buffer, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(buffer);
        return buffer.toString();
    }

    private static boolean isTemplateNeeded(String templatePath, Map<String, PlannedSuite> plannedSuites) {
        for (PlannedSuite suite : plannedSuites.values()) {
            if (!suite.blocked && suite.template != null && templatePath.equals(suite.template.path)) return true;
        }
        return false;
    }

    private static void markConvertedPreview(List<MigrationResourceReport> reports, String kind, String source,
                                             String destination, String sourceId, String destinationId, String reason) {
        for (int i = 0; i < reports.size(); i++) {
            MigrationResourceReport report = reports.get(i);
            if (kind.equals(report.kind()) && source.equals(report.sourcePath()) && report.status() == MigrationStatus.READY) {
                reports.set(i, resource(kind, MigrationStatus.READY, source, destination, sourceId, destinationId, reason, report.details()));
                return;
            }
        }
    }

    private static void markConverted(List<MigrationResourceReport> reports, String kind, String source,
                                      String destination, String sourceId, String destinationId, String reason) {
        for (int i = 0; i < reports.size(); i++) {
            MigrationResourceReport report = reports.get(i);
            if (kind.equals(report.kind()) && source.equals(report.sourcePath())
                    && (report.status() == MigrationStatus.READY || report.status() == MigrationStatus.CONVERTED)) {
                reports.set(i, resource(kind, MigrationStatus.CONVERTED, source, destination, sourceId, destinationId, reason, report.details()));
                return;
            }
        }
        reports.add(resource(kind, MigrationStatus.CONVERTED, source, destination, sourceId, destinationId, reason, null));
    }

    private static boolean hasStatus(List<MigrationResourceReport> reports, MigrationStatus status) {
        for (MigrationResourceReport report : reports) if (report.status() == status) return true;
        return false;
    }

    private static MigrationResourceReport resource(String kind, MigrationStatus status, String source, String destination,
                                                    String sourceId, String destinationId, String reason,
                                                    Map<String, Object> details) {
        return new MigrationResourceReport(kind, status, source, destination, sourceId, destinationId, reason, details);
    }

    private String packageRelative(Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        if (absolute.startsWith(packageRoot)) return packageRoot.relativize(absolute).toString().replace('\\', '/');
        return absolute.toString().replace('\\', '/');
    }

    private static List<String> stageKeys(List<StageConfig> stages) {
        List<String> keys = new ArrayList<String>();
        for (StageConfig stage : stages) keys.add(stage.key());
        return keys;
    }

    private static boolean needsQuote(String value) {
        return value.indexOf(',') >= 0 || value.indexOf('=') >= 0 || value.indexOf('"') >= 0 || value.indexOf(' ') >= 0;
    }

    private static String quote(String value) {
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }

    private static String fileStem(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? name : name.substring(0, dot);
    }

    private static void deleteIfExists(Path path) throws IOException {
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) deleteRecursively(path);
        else Files.deleteIfExists(path);
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) return;
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                Files.deleteIfExists(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static String safe(Exception e) {
        String message = e.getMessage();
        return message == null || message.isEmpty() ? e.getClass().getSimpleName() : message;
    }

    private static final class PlannedTemplate {
        private final String path;
        private final String displayName;
        private final String description;
        private final String flowId;
        private final String flowDir;
        private final StageTemplate template;

        private PlannedTemplate(String path, String displayName, String description, String flowId, String flowDir,
                                StageTemplate template) {
            this.path = path;
            this.displayName = displayName;
            this.description = description;
            this.flowId = flowId;
            this.flowDir = flowDir;
            this.template = template;
        }
    }

    private static final class PlannedSuite {
        private final Path workbook;
        private final Path sidecar;
        private final FrameworkConfig resolved;
        private final SheetGroupConfig group;
        private final PlannedTemplate template;
        private final String workbookId;
        private final String definitionId;
        private final String definitionPath;
        private final String dataPath;
        private final String dataColumnsSpec;
        private final Map<String, String> overlayColumns;
        private final Map<String, String> caseMappings;
        private final List<TestCase> cases;
        private final Map<String, String> reportColumns;
        private final boolean blocked;

        private PlannedSuite(Path workbook, Path sidecar, FrameworkConfig resolved, SheetGroupConfig group,
                             PlannedTemplate template,
                             String definitionId, String definitionPath, String dataPath, String dataColumnsSpec,
                             Map<String, String> overlayColumns, Map<String, String> caseMappings, List<TestCase> cases,
                             Map<String, String> reportColumns, boolean blocked) {
            this.workbook = workbook;
            this.sidecar = sidecar;
            this.resolved = resolved;
            this.group = group;
            this.template = template;
            this.workbookId = resolved == null ? null : resolved.workbookId();
            this.definitionId = definitionId;
            this.definitionPath = definitionPath;
            this.dataPath = dataPath;
            this.dataColumnsSpec = dataColumnsSpec;
            this.overlayColumns = overlayColumns == null ? Collections.<String, String>emptyMap()
                    : new LinkedHashMap<String, String>(overlayColumns);
            this.caseMappings = caseMappings == null ? Collections.<String, String>emptyMap() : caseMappings;
            this.cases = cases == null ? Collections.<TestCase>emptyList() : cases;
            this.reportColumns = reportColumns == null ? null : new LinkedHashMap<String, String>(reportColumns);
            this.blocked = blocked;
        }

        private static PlannedSuite blocked(Path workbook, Path sidecar, FrameworkConfig resolved) {
            return new PlannedSuite(workbook, sidecar, resolved, null, null, null, null, null, null,
                    null, null, null, null, true);
        }

        private static PlannedSuite ready(Path workbook, Path sidecar, FrameworkConfig resolved, SheetGroupConfig group,
                                          PlannedTemplate template,
                                          String definitionId, String definitionPath, String dataPath, String dataColumnsSpec,
                                          Map<String, String> overlayColumns, Map<String, String> caseMappings, List<TestCase> cases,
                                          Map<String, String> reportColumns) {
            return new PlannedSuite(workbook, sidecar, resolved, group, template, definitionId, definitionPath, dataPath,
                    dataColumnsSpec, overlayColumns, caseMappings, cases, reportColumns, false);
        }
    }
}
