/* Author: Jeffrey + ChatGPT */
package att.migrate;

import att.config.DataColumnConfig;
import att.config.FrameworkConfig;
import att.config.FrameworkConfigLoader;
import att.config.RuntimeConfigPath;
import att.config.StageConfig;
import att.config.SuiteConfigResolver;
import att.config.YamlSupport;
import att.core.StageCaseData;
import att.core.TestCase;
import att.excel.ExcelTestSuiteLoader;
import att.flow.FlowRegistry;
import att.template.StageTemplate;
import att.template.StageTemplateLoader;
import att.template.TemplateAction;
import att.testcase.TestCaseDefinitionResolver;
import att.validation.JsonSchemaVerifier;
import att.validation.SchemaFiles;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Offline Package migration: single-stage Legacy Testcases + Templates → Native Flow +
 * att-testcase/v1 Definitions with sourceWorkbook Excel reports.
 */
public final class PackageMigrator {
    private static final Set<String> SUPPORTED_REPORT_KEYS = supportedReportKeys();
    private static final Pattern TEMPLATE_REF = Pattern.compile("&\\{(templates/[^}]+)\\}");
    private static final Pattern LOAD_TEMPLATE = Pattern.compile("(?s)type\\s*:\\s*template\\b.*?\\bid\\s*:\\s*([^\\s#]+)");

    private final Path packageRoot;
    private final FrameworkConfig global;
    private final boolean dryRun;
    private final Path outputRoot;

    public PackageMigrator(Path packageRoot, FrameworkConfig global, boolean dryRun, Path outputRoot) {
        this.packageRoot = packageRoot.toAbsolutePath().normalize();
        this.global = global;
        this.dryRun = dryRun;
        this.outputRoot = outputRoot == null ? null : outputRoot.toAbsolutePath().normalize();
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
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(destination))
                throw new IllegalArgumentException("--output must not be a symbolic link");
            if (!Files.isDirectory(destination, LinkOption.NOFOLLOW_LINKS))
                throw new IllegalArgumentException("--output must be a directory");
            try (java.util.stream.Stream<Path> stream = Files.list(destination)) {
                if (stream.findAny().isPresent())
                    throw new IllegalArgumentException("--output must be empty when it already exists");
            }
        }
        Path destinationParent = destination.getParent();
        if (destinationParent == null || !Files.isDirectory(destinationParent))
            throw new IllegalArgumentException("--output parent directory must exist");
        Path canonicalParent = destinationParent.toRealPath();
        Path resolvedDestination = canonicalParent.resolve(destination.getFileName()).normalize();
        if (resolvedDestination.startsWith(source) || source.startsWith(resolvedDestination))
            throw new IllegalArgumentException("--output must not overlap the source Package root");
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
                evaluateSuite(workbook, suiteResolver, templates, plannedFlowIds, plannedTemplates, plannedSuites,
                        loadTemplateRefs, reports, caseIdMappings);
            }
        }

        boolean hasEligible = false;
        for (PlannedSuite suite : plannedSuites.values()) {
            if (!suite.blocked) { hasEligible = true; break; }
        }
        boolean hasBlocked = hasBlockedAttempt(reports, plannedSuites);

        if (!dryRun) {
            rejectUnsafeOutput(packageRoot, outputRoot);
            if (!hasEligible) {
                reports.add(resource("package", MigrationStatus.BLOCKED, packageRelative(packageRoot), null,
                        null, null, "No eligible single-stage suites were found to migrate", null));
            } else {
                writePackage(plannedTemplates, plannedSuites, reports, caseIdMappings);
                if (hasBlocked) {
                    reports.add(resource("package", MigrationStatus.BLOCKED, packageRelative(packageRoot),
                            packageRelative(outputRoot), null, null,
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

    private void evaluateSuite(Path workbook, SuiteConfigResolver suiteResolver, StageTemplateLoader templates,
                               Map<String, String> plannedFlowIds, Map<String, PlannedTemplate> plannedTemplates,
                               Map<String, PlannedSuite> plannedSuites, Set<String> loadTemplateRefs,
                               List<MigrationResourceReport> reports, Map<String, String> caseIdMappings) throws Exception {
        String workbookRel = packageRelative(workbook);
        Path sidecar = sidecarPath(workbook);
        String sidecarRel = packageRelative(sidecar);
        Map<String, Object> details = new LinkedHashMap<String, Object>();
        details.put("workbook", workbookRel);
        details.put("sidecar", sidecarRel);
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

        String canonicalTemplate = null;
        String templateSelector = null;
        for (TestCase testCase : cases) {
            StageCaseData stageData = testCase.stage(stage.key());
            if (stageData == null) {
                details.put("caseId", testCase.caseId());
                details.put("row", Integer.valueOf(testCase.rowNumber()));
                details.put("sheet", testCase.sheetName());
                reports.add(resource("suite", MigrationStatus.BLOCKED, workbookRel, null, resolved.workbookId(), null,
                        "Required stage selector is missing for Case " + testCase.caseId(), details));
                plannedSuites.put(workbookRel, PlannedSuite.blocked(workbook, sidecar, resolved));
                return;
            }
            String selector = stageData.templateName();
            String path;
            try {
                path = templates.canonicalPath(selector);
            } catch (Exception e) {
                details.put("caseId", testCase.caseId());
                details.put("row", Integer.valueOf(testCase.rowNumber()));
                details.put("sheet", testCase.sheetName());
                details.put("column", stage.template());
                details.put("selector", selector);
                reports.add(resource("suite", MigrationStatus.BLOCKED, workbookRel, null, resolved.workbookId(), null,
                        "Unresolved Template selector '" + selector + "' for Case " + testCase.caseId(), details));
                plannedSuites.put(workbookRel, PlannedSuite.blocked(workbook, sidecar, resolved));
                return;
            }
            if (canonicalTemplate == null) {
                canonicalTemplate = path;
                templateSelector = selector;
            } else if (!canonicalTemplate.equals(path)) {
                details.put("caseId", testCase.caseId());
                details.put("row", Integer.valueOf(testCase.rowNumber()));
                details.put("sheet", testCase.sheetName());
                details.put("column", stage.template());
                details.put("expectedTemplate", canonicalTemplate);
                details.put("foundTemplate", path);
                reports.add(resource("suite", MigrationStatus.BLOCKED, workbookRel, null, resolved.workbookId(), null,
                        "Mixed Template selection within one Definition is out of MVP scope", details));
                plannedSuites.put(workbookRel, PlannedSuite.blocked(workbook, sidecar, resolved));
                return;
            }
            for (String key : stageData.values().keySet()) {
                if ("name".equals(key)) continue;
                boolean fromStageColumns = false;
                for (DataColumnConfig column : stage.dataColumns()) {
                    if (column.key().equals(key)) { fromStageColumns = true; break; }
                }
                if (!fromStageColumns) {
                    details.put("caseId", testCase.caseId());
                    details.put("row", Integer.valueOf(testCase.rowNumber()));
                    details.put("sheet", testCase.sheetName());
                    details.put("column", stage.template());
                    details.put("yamlField", key);
                    reports.add(resource("suite", MigrationStatus.BLOCKED, workbookRel, null, resolved.workbookId(), null,
                            "Stage selector YAML overlay key '" + key + "' cannot be expressed in Native Excel dataColumns without mutating the workbook", details));
                    plannedSuites.put(workbookRel, PlannedSuite.blocked(workbook, sidecar, resolved));
                    return;
                }
            }
            if (!MigrateIds.isNativeLocalCaseId(testCase.rowCaseId())) {
                details.put("caseId", testCase.caseId());
                details.put("row", Integer.valueOf(testCase.rowNumber()));
                details.put("sheet", testCase.sheetName());
                details.put("rowCaseId", testCase.rowCaseId());
                reports.add(resource("suite", MigrationStatus.BLOCKED, workbookRel, null, resolved.workbookId(), null,
                        "Legacy row Case ID is incompatible with Native local Case ID grammar; refusing silent rename", details));
                plannedSuites.put(workbookRel, PlannedSuite.blocked(workbook, sidecar, resolved));
                return;
            }
        }

        PlannedTemplate plannedTemplate = plannedTemplates.get(canonicalTemplate);
        if (plannedTemplate == null) {
            details.put("templatePath", canonicalTemplate);
            reports.add(resource("suite", MigrationStatus.BLOCKED, workbookRel, null, resolved.workbookId(), null,
                    "Selected Template is not eligible for Flow conversion", details));
            plannedSuites.put(workbookRel, PlannedSuite.blocked(workbook, sidecar, resolved));
            return;
        }
        if (loadTemplateRefs.contains(plannedTemplate.displayName) || loadTemplateRefs.contains(canonicalTemplate)) {
            details.put("excludedConsumer", "LOAD");
            reports.add(resource("suite", MigrationStatus.OUT_OF_SCOPE, workbookRel, null, resolved.workbookId(), null,
                    "Suite Template is also a LOAD target; suite can migrate but Template removal is unsafe", details));
        }

        String dataColumnsSpec;
        try {
            dataColumnsSpec = mergeDataColumns(resolved.dataColumns(), stage.dataColumns());
        } catch (IllegalArgumentException conflict) {
            details.put("field", "dataColumns");
            reports.add(resource("suite", MigrationStatus.BLOCKED, workbookRel, null, resolved.workbookId(), null,
                    conflict.getMessage(), details));
            plannedSuites.put(workbookRel, PlannedSuite.blocked(workbook, sidecar, resolved));
            return;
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
                    "Source-workbook report supports at most 1000 selected Cases; migrated Definition exceeds that static limit", details));
        }

        String definitionId = MigrateIds.definitionIdFromWorkbookId(resolved.workbookId());
        String definitionDir = MigrateIds.definitionDirectory(definitionId);
        String definitionPath = definitionDir + "/testcase.yaml";
        String dataPath = MigrateIds.workbookDataPath(workbook.getFileName().toString());
        details.put("flowId", plannedTemplate.flowId);
        details.put("templatePath", "templates/" + canonicalTemplate);
        details.put("templateSelector", templateSelector);
        details.put("caseCount", Integer.valueOf(cases.size()));

        Map<String, String> suiteMappings = new LinkedHashMap<String, String>();
        Set<String> qualified = new LinkedHashSet<String>();
        for (TestCase testCase : cases) {
            String nativeQualified = definitionId + "." + testCase.rowCaseId();
            if (!qualified.add(nativeQualified)) {
                details.put("caseId", testCase.caseId());
                reports.add(resource("suite", MigrationStatus.BLOCKED, workbookRel, null, resolved.workbookId(), null,
                        "Duplicate Native qualified Case ID would be produced for " + nativeQualified, details));
                plannedSuites.put(workbookRel, PlannedSuite.blocked(workbook, sidecar, resolved));
                return;
            }
            if (caseIdMappings.containsKey(testCase.caseId()) && !nativeQualified.equals(caseIdMappings.get(testCase.caseId()))) {
                details.put("caseId", testCase.caseId());
                reports.add(resource("suite", MigrationStatus.BLOCKED, workbookRel, null, resolved.workbookId(), null,
                        "Legacy Case ID maps to conflicting Native IDs", details));
                plannedSuites.put(workbookRel, PlannedSuite.blocked(workbook, sidecar, resolved));
                return;
            }
            suiteMappings.put(testCase.caseId(), nativeQualified);
        }

        PlannedSuite planned = PlannedSuite.ready(workbook, sidecar, resolved, plannedTemplate, definitionId,
                definitionPath, dataPath, dataColumnsSpec, suiteMappings, cases);
        plannedSuites.put(workbookRel, planned);
        caseIdMappings.putAll(suiteMappings);
        reports.add(resource("suite", MigrationStatus.READY, workbookRel, definitionPath, resolved.workbookId(), definitionId,
                "Eligible for Excel+sidecar → Native Definition conversion with sourceWorkbook report", details));
    }

    private void writePackage(Map<String, PlannedTemplate> plannedTemplates, Map<String, PlannedSuite> plannedSuites,
                              List<MigrationResourceReport> reports, Map<String, String> caseIdMappings) throws Exception {
        Files.createDirectories(outputRoot);
        copyPackageTree(packageRoot, outputRoot);

        Set<String> templatesToConvert = new LinkedHashSet<String>();
        for (PlannedSuite suite : plannedSuites.values()) {
            if (suite.blocked) continue;
            templatesToConvert.add(suite.template.path);
        }

        for (String templatePath : templatesToConvert) {
            PlannedTemplate template = plannedTemplates.get(templatePath);
            convertTemplate(template, reports);
        }

        for (PlannedSuite suite : plannedSuites.values()) {
            if (suite.blocked) continue;
            convertSuite(suite, reports);
        }

        for (String templatePath : templatesToConvert) {
            PlannedTemplate template = plannedTemplates.get(templatePath);
            boolean retain = shouldRetainTemplate(template, plannedSuites, reports);
            if (!retain) removeTemplateFromOutput(template, reports);
            else {
                Map<String, Object> details = new LinkedHashMap<String, Object>();
                details.put("templatePath", "templates/" + template.path);
                reports.add(resource("template", MigrationStatus.OUT_OF_SCOPE, "templates/" + template.path, null,
                        template.displayName, template.flowId,
                        "Converted Flow was written but original Template was retained for excluded consumers", details));
            }
        }

        validateOutput(plannedSuites, templatesToConvert, plannedTemplates, reports);
    }

    private void convertTemplate(PlannedTemplate template, List<MigrationResourceReport> reports) throws Exception {
        Path flowYaml = outputRoot.resolve(template.flowDir).resolve("flow.yaml");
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
                    if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) copyPackageTree(child, target);
                    else Files.copy(child, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }

        Path schema = SchemaFiles.resolve(outputRoot, "att-flow-v3.6.schema.json");
        Object loaded = YamlSupport.load(flowYaml);
        JsonSchemaVerifier.verify(schema, loaded);
        markConverted(reports, "template", "templates/" + template.path, template.flowDir + "/flow.yaml",
                template.displayName, template.flowId, "Converted Template to Flow");
    }

    private void convertSuite(PlannedSuite suite, List<MigrationResourceReport> reports) throws Exception {
        Path workbookTarget = outputRoot.resolve(suite.dataPath);
        Files.createDirectories(workbookTarget.getParent());
        Files.copy(suite.workbook, workbookTarget, StandardCopyOption.REPLACE_EXISTING);

        Map<String, Object> dataSource = new LinkedHashMap<String, Object>();
        dataSource.put("type", "excel");
        dataSource.put("path", suite.dataPath);
        dataSource.put("sheet", suite.resolved.sheetGroups().get(0).sheetName());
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

        Path definitionFile = outputRoot.resolve(suite.definitionPath);
        MigrateYaml.write(definitionFile, document);

        Path schema = SchemaFiles.resolve(outputRoot, "att-testcase-v1.schema.json");
        JsonSchemaVerifier.verify(schema, YamlSupport.load(definitionFile));

        // Remove obsolete Legacy suite artifacts from the output Package only.
        deleteIfExists(outputRoot.resolve(packageRelative(suite.workbook)));
        deleteIfExists(outputRoot.resolve(packageRelative(suite.sidecar)));
        Path xml = suite.workbook.resolveSibling(fileStem(suite.workbook.getFileName().toString()) + ".xml");
        if (Files.exists(xml)) deleteIfExists(outputRoot.resolve(packageRelative(xml)));

        markConverted(reports, "suite", packageRelative(suite.workbook), suite.definitionPath,
                suite.workbookId, suite.definitionId, "Converted Excel+sidecar to Native Definition with sourceWorkbook report");
    }

    private void validateOutput(Map<String, PlannedSuite> plannedSuites, Set<String> templatesToConvert,
                                Map<String, PlannedTemplate> plannedTemplates,
                                List<MigrationResourceReport> reports) throws Exception {
        FrameworkConfig outputConfig = new FrameworkConfigLoader().load(
                RuntimeConfigPath.resolve(null, outputRoot), outputRoot, outputRoot, null);
        FlowRegistry outputFlows = new FlowRegistry(outputRoot, outputConfig, true);
        TestCaseDefinitionResolver resolver = new TestCaseDefinitionResolver(
                SchemaFiles.resolveVersion(outputRoot, "att-testcase/v1"));
        for (PlannedSuite suite : plannedSuites.values()) {
            if (suite.blocked) continue;
            if (!outputFlows.ids().contains(suite.template.flowId))
                throw new IllegalStateException("Migrated Flow is missing from output registry: " + suite.template.flowId);
            resolver.resolve(outputRoot.resolve(suite.definitionPath), outputRoot.getFileName().toString(), outputRoot,
                    outputConfig.templatesRoot(),
                    new TestCaseDefinitionResolver.Options(TestCaseDefinitionResolver.MAX_RECORDS,
                            TestCaseDefinitionResolver.MAX_PREVIEW_CASES, null, () -> false));
        }
        for (String templatePath : templatesToConvert) {
            PlannedTemplate template = plannedTemplates.get(templatePath);
            if (!outputFlows.ids().contains(template.flowId))
                throw new IllegalStateException("Migrated Flow ID missing after write: " + template.flowId);
        }
    }

    private boolean shouldRetainTemplate(PlannedTemplate template, Map<String, PlannedSuite> plannedSuites,
                                         List<MigrationResourceReport> reports) {
        for (MigrationResourceReport report : reports) {
            if (report.status() != MigrationStatus.OUT_OF_SCOPE) continue;
            if (("templates/" + template.path).equals(report.sourcePath())
                    || (report.sourcePath() != null && report.sourcePath().startsWith("templates/" + template.path + "/"))
                    || template.displayName.equals(report.sourceId()))
                return true;
        }
        for (PlannedSuite suite : plannedSuites.values()) {
            if (suite.blocked) return true; // keep templates while blocked Legacy suites remain in the output tree
        }
        return false;
    }

    private static Path sidecarPath(Path workbook) {
        String file = workbook.getFileName().toString();
        String yaml = file.replaceFirst("(?i)\\.xlsx$", ".yaml");
        return workbook.resolveSibling(yaml);
    }

    private void removeTemplateFromOutput(PlannedTemplate template, List<MigrationResourceReport> reports) throws IOException {
        Path dir = outputRoot.resolve("templates").resolve(template.path);
        if (!Files.exists(dir)) return;
        deleteRecursively(dir);
        // Clean empty parents under templates/
        Path cursor = dir.getParent();
        Path templatesRoot = outputRoot.resolve("templates");
        while (cursor != null && cursor.startsWith(templatesRoot) && !cursor.equals(templatesRoot)) {
            try (java.util.stream.Stream<Path> stream = Files.list(cursor)) {
                if (stream.findAny().isPresent()) break;
            }
            Files.deleteIfExists(cursor);
            cursor = cursor.getParent();
        }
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
                Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private Set<String> discoverLoadTemplateRefs() throws IOException {
        Set<String> refs = new LinkedHashSet<String>();
        Path loadRoot = packageRoot.resolve("load");
        if (!Files.isDirectory(loadRoot)) return refs;
        try (java.util.stream.Stream<Path> walk = Files.walk(loadRoot)) {
            for (Path file : walk.filter(path -> Files.isRegularFile(path) && path.getFileName().toString().endsWith(".yaml"))
                    .collect(java.util.stream.Collectors.toList())) {
                String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
                Matcher matcher = LOAD_TEMPLATE.matcher(text);
                while (matcher.find()) refs.add(matcher.group(1).trim().replace("\"", "").replace("'", ""));
            }
        }
        return refs;
    }

    private Set<String> discoverDebugTemplates(StageTemplateLoader templates) throws IOException {
        Set<String> refs = new LinkedHashSet<String>();
        for (String path : templates.paths()) {
            if (Files.isRegularFile(packageRoot.resolve("templates").resolve(path).resolve("debug.yaml")))
                refs.add(path);
        }
        return refs;
    }

    private static String mergeDataColumns(List<DataColumnConfig> caseColumns, List<DataColumnConfig> stageColumns) {
        Map<String, DataColumnConfig> merged = new LinkedHashMap<String, DataColumnConfig>();
        for (DataColumnConfig column : caseColumns) merged.put(column.key(), column);
        for (DataColumnConfig column : stageColumns) {
            DataColumnConfig previous = merged.get(column.key());
            if (previous != null && (!previous.columnName().equals(column.columnName()) || previous.yaml() != column.yaml()))
                throw new IllegalArgumentException("Case and stage dataColumns collide on key '" + column.key()
                        + "' with different column mappings");
            merged.put(column.key(), column);
        }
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
        private final PlannedTemplate template;
        private final String workbookId;
        private final String definitionId;
        private final String definitionPath;
        private final String dataPath;
        private final String dataColumnsSpec;
        private final Map<String, String> caseMappings;
        private final List<TestCase> cases;
        private final boolean blocked;

        private PlannedSuite(Path workbook, Path sidecar, FrameworkConfig resolved, PlannedTemplate template,
                             String definitionId, String definitionPath, String dataPath, String dataColumnsSpec,
                             Map<String, String> caseMappings, List<TestCase> cases, boolean blocked) {
            this.workbook = workbook;
            this.sidecar = sidecar;
            this.resolved = resolved;
            this.template = template;
            this.workbookId = resolved == null ? null : resolved.workbookId();
            this.definitionId = definitionId;
            this.definitionPath = definitionPath;
            this.dataPath = dataPath;
            this.dataColumnsSpec = dataColumnsSpec;
            this.caseMappings = caseMappings == null ? Collections.<String, String>emptyMap() : caseMappings;
            this.cases = cases == null ? Collections.<TestCase>emptyList() : cases;
            this.blocked = blocked;
        }

        private static PlannedSuite blocked(Path workbook, Path sidecar, FrameworkConfig resolved) {
            return new PlannedSuite(workbook, sidecar, resolved, null, null, null, null, null, null, null, true);
        }

        private static PlannedSuite ready(Path workbook, Path sidecar, FrameworkConfig resolved, PlannedTemplate template,
                                          String definitionId, String definitionPath, String dataPath, String dataColumnsSpec,
                                          Map<String, String> caseMappings, List<TestCase> cases) {
            return new PlannedSuite(workbook, sidecar, resolved, template, definitionId, definitionPath, dataPath,
                    dataColumnsSpec, caseMappings, cases, false);
        }
    }
}
