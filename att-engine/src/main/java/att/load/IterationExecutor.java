package att.load;

import att.config.FrameworkConfig;
import att.core.CaseExecutionLog;
import att.core.CaseRuntimeContext;
import att.core.ResultAggregator;
import att.core.ResultStatus;
import att.core.ValidationResult;
import att.exec.DbHelperExecutor;
import att.exec.MqHelperExecutor;
import att.exec.ToolInvoker;
import att.flow.FlowRegistry;
import att.template.StageTemplateRunner;
import att.template.UnifiedTemplateEngine;
import att.template.DefaultBuiltInProvider;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Workload-agnostic execution layer; one instance binds one fixed target and shared run resources. */
public final class IterationExecutor implements LoadIterationRunner {
    private static final int FAILURE_LOG_BUFFER_CHARACTERS = 64 * 1024;
    private final Path projectRoot;
    private final FrameworkConfig config;
    private final LoadTarget target;
    private final LoadRunResources resources;
    private final Path outputRoot;
    private final FlowRegistry flows;
    private final att.template.CompiledExecutionPlan executionPlan;
    private final ToolInvoker tools;
    private final UnifiedTemplateEngine identityEngine;
    private final UnifiedTemplateEngine executionEngine;
    private final boolean ownsResources;
    private final att.testdata.TestdataInputResolver testdataResolver;
    private final Instant runStartedAt;
    private volatile Path initializedRunOutput;

    public IterationExecutor(Path projectRoot, FrameworkConfig config, LoadTarget target) {
        this(projectRoot, config, target, new LoadRunResources(projectRoot, config), true,
                projectRoot.resolve(config.outputDirectory()), null, null);
    }
    public IterationExecutor(Path projectRoot, FrameworkConfig config, LoadTarget target, LoadRunResources resources) {
        this(projectRoot, config, target, resources, false, projectRoot.resolve(config.outputDirectory()), null, null);
    }
    public IterationExecutor(Path projectRoot, FrameworkConfig config, LoadTarget target,
                             LoadRunResources resources, Path outputRoot) {
        this(projectRoot, config, target, resources, false, outputRoot, null, null);
    }
    public IterationExecutor(Path projectRoot, FrameworkConfig config, LoadTarget target,
                             LoadRunResources resources, Path outputRoot,
                             att.testdata.TestdataInputResolver testdataResolver) {
        this(projectRoot, config, target, resources, false, outputRoot, testdataResolver, null);
    }
    public IterationExecutor(Path projectRoot, FrameworkConfig config, LoadTarget target,
                             LoadRunResources resources, Path outputRoot,
                             att.testdata.TestdataInputResolver testdataResolver, Instant runStartedAt) {
        this(projectRoot, config, target, resources, false, outputRoot, testdataResolver, runStartedAt);
    }
    private IterationExecutor(Path projectRoot, FrameworkConfig config, LoadTarget target,
                              LoadRunResources resources, boolean ownsResources, Path outputRoot,
                              att.testdata.TestdataInputResolver testdataResolver, Instant runStartedAt) {
        this.projectRoot = projectRoot.toAbsolutePath().normalize(); this.config = config; this.target = target;
        this.resources = resources == null ? new LoadRunResources(projectRoot, config) : resources;
        this.outputRoot = (outputRoot == null ? this.projectRoot.resolve(config.outputDirectory()) : outputRoot)
                .toAbsolutePath().normalize();
        this.flows = target.flows().freezeFor(target.template());
        this.executionPlan = att.template.CompiledExecutionPlan.compile(target.template(), this.flows, config);
        this.resources.registerExecutionPlan(this.executionPlan);
        this.tools = new ToolInvoker(this.projectRoot, config);
        this.identityEngine = new UnifiedTemplateEngine(null, null, null, null,
                new DefaultBuiltInProvider(this.resources.sequences()));
        this.executionEngine = UnifiedTemplateEngine.withFileSnapshot(tools, this.resources.db(), this.resources.mq(),
                this.resources.http(), new DefaultBuiltInProvider(this.resources.sequences()), target.fileSnapshot());
        this.ownsResources = resources == null || ownsResources;
        this.testdataResolver = testdataResolver;
        this.runStartedAt = runStartedAt;
        try { this.resources.prepareRenderPlans(target); }
        catch (Exception error) { throw new IllegalArgumentException("Unable to freeze Load Render plans", error); }
    }

    @Override public IterationResult execute(IterationRequest request) {
        resources.ensureOpen();
        String executionId = resources.nextExecutionId(request.runId());
        Path runOutput = outputRoot.resolve("load").resolve(safe(request.runId())).toAbsolutePath().normalize();
        if (!runOutput.equals(initializedRunOutput)) {
            try { initializeOutputNamespace(runOutput); }
            catch (IOException error) { throw new IllegalStateException("Unable to isolate Load output namespace", error); }
        }
        resources.sampleResourceMetrics();
        Instant started = Instant.now();
        Path executionWorkspace = null;
        Path transientWorkspace = null;
        Path evidenceDirectory = null;
        CaseRuntimeContext context = null;
        List<ValidationResult> results = new ArrayList<ValidationResult>();
        CaseExecutionLog log = null;
        boolean finalized = false;
        ResultStatus status = ResultStatus.ERROR;
        att.validation.Diagnostic diagnostic = null;
        Throwable primaryFailure = null;
        try {
            Path pending = outputRoot.resolve("load").resolve(safe(request.runId())).resolve("executions")
                    .resolve(".pending-" + LoadIsolation.shortHash(request.iterationId()));
            LoadExecutionContextAdapter.Prepared prepared = new LoadExecutionContextAdapter(projectRoot, config, target)
                    .prepare(runStartedAt == null ? request : request.withRunStartedAt(runStartedAt),
                            request.iterationId(), pending, pending.resolve("case.log"));
            context = prepared.context();
            context.setResourceOutputEnabled(target.resourceOutputEnabled());
            context.setTemplateMetadata(target.template().name(), target.template().directory());
            context.beginExecutionIdInitialization();
            try {
                if (testdataResolver != null)
                    context.replaceInputValuesFromFrozenSnapshot(testdataResolver.resolveFrozenLoadInput(request.inputs(), context,
                            request.userId(), request.iterationId(), request.testdataOrdinal(),
                            request.testdataWaitAllowed()));
            } catch (Exception invalidId) {
                executionWorkspace = executionWorkspace(request, executionId);
                context.finishExecutionIdInitialization(executionId, executionWorkspace, executionWorkspace.resolve("case.log"));
                log = executionLog(executionWorkspace.resolve("case.log"), request);
                throw invalidId;
            }
            executionWorkspace = executionWorkspace(request, executionId);
            context.finishExecutionIdInitialization(executionId, executionWorkspace, executionWorkspace.resolve("case.log"));
            // EXEC.OUTPUT_DIR is a logical/planned path in Load. A local
            // command-backed Tool creates it on demand when it needs a cwd;
            // metrics-only/helper iterations therefore do not pay per-iteration
            // mkdir and temporary-workspace cleanup I/O.
            context.setCommandWorkingDirectory(executionWorkspace);
            log = executionLog(executionWorkspace.resolve("case.log"), request);
            att.core.ExecutionBootstrapVariables.evaluate(context.bootstrapVariables(), context, identityEngine,
                    att.core.ExecutionBootstrapVariables.Scope.LOAD);
            if (testdataResolver != null && !testdataResolver.selectionEvidence().isEmpty())
                context.put("CASE.testdataSelections", testdataResolver.selectionEvidence());
            context.beginStage(prepared.stage(), target.template().name(), target.template().directory());
            DbHelperExecutor db = resources.db();
            db.beginCase();
            MqHelperExecutor mq = resources.mq();
            results.addAll(new StageTemplateRunner(executionEngine, flows, resources.renderPlans(), executionPlan)
                    .execute("LOAD", target.template(), context, log));
            if (Thread.currentThread().isInterrupted()) resources.db().abortCase();
            else results.addAll(db.finishCase(context, log));
            finalized = true;
            status = aggregate(results);
            context.put("CASE.status", status.name());
            context.put("CASE.durationMs", Duration.between(started, Instant.now()).toMillis());
            context.finishStage(status.name(), Duration.between(started, Instant.now()).toMillis());
            diagnostic = firstDiagnostic(results);
        } catch (att.testdata.TestdataSelectionDeferredException deferred) {
            status = ResultStatus.SKIPPED;
            if (context != null) {
                context.put("CASE.testdataSelectionDeferred", Boolean.TRUE);
                context.put("CASE.status", status.name());
            }
            if (!finalized) try { resources.db().abortCase(); }
            catch (Exception cleanupFailure) { recordCleanupFailure(request, deferred, cleanupFailure, projectRoot); }
        } catch (att.testdata.TestdataStopException stop) {
            status = ResultStatus.SKIPPED;
            if (context != null) {
                context.put("CASE.testdataStop", Boolean.TRUE);
                context.put("CASE.testdataStopReason", message(stop));
                context.put("CASE.status", status.name());
            }
            if (!finalized) try { resources.db().abortCase(); }
            catch (Exception cleanupFailure) { recordCleanupFailure(request, stop, cleanupFailure, projectRoot); }
        } catch (Exception error) {
            att.validation.DiagnosticException typed = att.validation.DiagnosticException.find(error);
            boolean unexpected = typed == null || att.validation.DiagnosticCodes.RUN_FAILED.equals(typed.code());
            if (typed == null) typed = failureDiagnostic(error);
            diagnostic = typed.toDiagnostic();
            primaryFailure = error;
            status = ResultStatus.ERROR;
            if (context != null) {
                context.put("CASE.status", status.name());
                context.put("CASE.error", LoadFailureDiagnostic.safe(typed.format()));
                context.put("CASE.errorDiagnostic", typed.toDiagnostic().toMap());
            }
            if (log != null) try { log.append("LOAD ERROR", typed.toDiagnostic().toMap()); }
            catch (Exception persistenceFailure) { error.addSuppressed(persistenceFailure); }
            if (!finalized) try { resources.db().abortCase(); }
            catch (Exception cleanupFailure) { error.addSuppressed(cleanupFailure); }
            if (unexpected) logProtectedFailure(request, error, projectRoot);
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
        } finally {
            if (context != null) context.put("CASE.durationMs", Duration.between(started, Instant.now()).toMillis());
            if (log != null && status != ResultStatus.PASS) {
                Map<String, Object> outcome = new LinkedHashMap<String, Object>();
                outcome.put("status", status.name());
                if (diagnostic != null) {
                    if (diagnostic.code() != null) outcome.put("code", diagnostic.code());
                    if (diagnostic.summary() != null) outcome.put("summary", diagnostic.summary());
                }
                try { log.append("LOAD OUTCOME", outcome); }
                catch (Exception cleanupFailure) { recordCleanupFailure(request, primaryFailure, cleanupFailure, projectRoot); }
            }
            if (log != null) try { log.close(); }
            catch (Exception cleanupFailure) { recordCleanupFailure(request, primaryFailure, cleanupFailure, projectRoot); }
        }
        Duration duration = Duration.between(started, Instant.now());
        boolean retainEvidence = status == ResultStatus.PASS
                ? request.retainSuccessEvidence() : request.retainFailureEvidence();
        evidenceDirectory = evidenceDirectory(request, executionId, status == ResultStatus.PASS);
        if (retainEvidence && log != null) {
            try {
                Files.createDirectories(evidenceDirectory);
                mergeWorkspace(transientWorkspace, evidenceDirectory);
                // Files explicitly written through EXEC.OUTPUT_DIR remain at
                // their public executions/<EXEC.ID> location and are also
                // included in retained sample/failure evidence.
                mergeWorkspace(executionWorkspace, evidenceDirectory);
                if (executionWorkspace != null) Files.createDirectories(executionWorkspace);
                Path evidenceLogPath = evidenceDirectory.resolve("case.log");
                log.materialize(evidenceLogPath);
                linkOrCopy(evidenceLogPath, executionWorkspace.resolve("case.log"));
            }
            catch (Exception cleanupFailure) { recordCleanupFailure(request, primaryFailure, cleanupFailure, projectRoot); }
        }
        if (context != null && evidenceDirectory != null && retainEvidence) {
            try {
                Files.createDirectories(evidenceDirectory);
                if (executionWorkspace != null) Files.createDirectories(executionWorkspace);
                context.materializeResourceOutputs(executionWorkspace);
                Path resourceOutput = executionWorkspace.resolve("resource-output.yaml");
                if (Files.isRegularFile(resourceOutput)) linkOrCopy(resourceOutput, evidenceDirectory.resolve("resource-output.yaml"));
                byte[] caseYaml = log.protectSnapshotText(new org.yaml.snakeyaml.Yaml().dump(att.security.SecretProtection.value(att.core.PathPresentation.displayStructure(context.caseTree(), projectRoot)))).getBytes(StandardCharsets.UTF_8);
                Path evidenceCase = evidenceDirectory.resolve("case.yaml");
                Files.write(evidenceCase, caseYaml);
                linkOrCopy(evidenceCase, executionWorkspace.resolve("case.yaml"));
            } catch (Exception cleanupFailure) { recordCleanupFailure(request, primaryFailure, cleanupFailure, projectRoot); }
        }
        boolean evidenceAvailable = retainEvidence && evidenceDirectory != null
                && Files.isDirectory(evidenceDirectory)
                && Files.isRegularFile(evidenceDirectory.resolve("case.log"));
        if (evidenceAvailable) {
            IOException cleanupFailure=deleteWorkspace(transientWorkspace);
            if(cleanupFailure!=null)recordCleanupFailure(request,primaryFailure,cleanupFailure,projectRoot);
            transientWorkspace = null;
        } else {
            IOException cleanupFailure=deleteEmptyWorkspace(executionWorkspace);
            if(cleanupFailure!=null)recordCleanupFailure(request,primaryFailure,cleanupFailure,projectRoot);
        }
        CaseExecutionLog deferredFailureLog = !evidenceAvailable && status != ResultStatus.PASS
                && (request.captureFailureLog() || request.retainSuccessEvidence()) ? log : null;
        return new IterationResult(request.iterationId(), executionId, status, duration, context, results,
                executionWorkspace, evidenceDirectory, diagnostic, evidenceAvailable,
                deferredFailureLog, transientWorkspace);
    }

    private CaseExecutionLog executionLog(Path logicalPath, IterationRequest request) throws IOException {
        CaseExecutionLog log;
        if (request.retainSuccessEvidence()) log = CaseExecutionLog.lightweight(logicalPath, config.caseLogYamlAnchors());
        else if (request.captureFailureLog()) log = CaseExecutionLog.bounded(logicalPath, config.caseLogYamlAnchors(), FAILURE_LOG_BUFFER_CHARACTERS);
        else log = CaseExecutionLog.discarding(logicalPath);
        log.setProjectRoot(projectRoot);
        return log;
    }

    static att.validation.DiagnosticException failureDiagnostic(Exception failure) {
        return new att.validation.DiagnosticException(att.validation.DiagnosticCodes.RUN_FAILED,
                "LOAD iteration failed", LoadFailureDiagnostic.safe(failure.getMessage() == null
                        ? failure.getClass().getSimpleName() : failure.getMessage()), null, null,
                null, null, null, null, null,
                "Review the protected LOAD diagnostic trace and correct the failing dependency.", failure);
    }

    static String protectedFailureTrace(String runId, String iterationId, Throwable failure, Path packageRoot) {
        String correlation=safeCorrelation(runId),execution=safeCorrelation(iterationId);
        java.io.StringWriter buffer=new java.io.StringWriter();
        if(failure!=null)failure.printStackTrace(new java.io.PrintWriter(buffer));
        String trace=att.security.SecretProtection.text(buffer.toString());
        trace=att.core.PathPresentation.displayDiagnosticText(trace,packageRoot)
                .replace("\r\n","\n").replace('\r','\n');
        if(trace.length()>12000)trace=trace.substring(0,12000)+"\n... LOAD trace truncated ...";
        return "ATT protected failure runId="+correlation+" iterationId="+execution
                +" stage=load.iteration\nstackTrace:\n"+trace;
    }

    private static void logProtectedFailure(IterationRequest request, Throwable failure, Path packageRoot) {
        java.util.logging.Logger.getLogger(IterationExecutor.class.getName()).warning(
                protectedFailureTrace(request.runId(),request.iterationId(),failure,packageRoot));
    }

    private static void recordCleanupFailure(IterationRequest request, Throwable primaryFailure,
                                             Exception cleanupFailure, Path packageRoot) {
        if(primaryFailure!=null) {
            primaryFailure.addSuppressed(cleanupFailure);
            logProtectedFailure(request,primaryFailure,packageRoot);
        } else logProtectedFailure(request,cleanupFailure,packageRoot);
    }

    private static String safeCorrelation(String value) {
        return value!=null&&value.matches("[A-Za-z0-9._:-]{1,100}")?value:"unavailable";
    }

    private IOException deleteEmptyWorkspace(Path directory) {
        Path boundary = outputRoot.resolve("load").toAbsolutePath().normalize();
        Path current = directory == null ? null : directory.toAbsolutePath().normalize();
        while (current != null && current.startsWith(boundary) && !current.equals(boundary)) {
            if (!Files.isDirectory(current)) return null;
            try (java.nio.file.DirectoryStream<Path> contents = Files.newDirectoryStream(current)) {
                if (contents.iterator().hasNext()) return null;
                Files.deleteIfExists(current);
            } catch (IOException failure) { return failure; }
            current = current.getParent();
        }
        return null;
    }

    private IOException deleteWorkspace(Path directory) {
        if (directory == null || !Files.exists(directory)) return null;
        final IOException[] failure={null};
        try (java.util.stream.Stream<Path> paths = Files.walk(directory)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try { Files.deleteIfExists(path); }
                catch (IOException cleanup) {
                    if(failure[0]==null)failure[0]=cleanup;
                    else failure[0].addSuppressed(cleanup);
                }
            });
        } catch (IOException cleanup) {
            if(failure[0]==null)failure[0]=cleanup;
            else failure[0].addSuppressed(cleanup);
        }
        return failure[0];
    }

    private Path executionWorkspace(IterationRequest request, String executionId) {
        return outputRoot.resolve("load").resolve(safe(request.runId())).resolve("executions").resolve(executionId).normalize();
    }

    private Path evidenceDirectory(IterationRequest request, String executionId, boolean success) {
        return outputRoot.resolve("load").resolve(safe(request.runId()))
                .resolve(success ? "samples" : "failures").resolve(executionId).normalize();
    }

    private void mergeWorkspace(Path source, Path destination) throws IOException {
        if (source == null || !Files.isDirectory(source)) return;
        Files.createDirectories(destination);
        try (java.util.stream.Stream<Path> paths = Files.walk(source)) {
            java.util.Iterator<Path> iterator = paths.iterator();
            while (iterator.hasNext()) {
                Path current = iterator.next();
                if (current.equals(source) || Files.isSymbolicLink(current)) continue;
                Path targetPath = destination.resolve(source.relativize(current)).normalize();
                if (!targetPath.startsWith(destination.toAbsolutePath().normalize()))
                    throw new IOException("Load evidence path escapes its workspace");
                if (Files.isDirectory(current, java.nio.file.LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(targetPath);
                else if (Files.isRegularFile(current, java.nio.file.LinkOption.NOFOLLOW_LINKS)) linkOrCopy(current, targetPath);
            }
        }
    }

    /** Keep both public artifact paths while avoiding duplicate payload writes on filesystems with hard links. */
    private void linkOrCopy(Path source, Path destination) throws IOException {
        Files.createDirectories(destination.getParent());
        Files.deleteIfExists(destination);
        try { Files.createLink(destination, source); }
        catch (IOException | UnsupportedOperationException unavailable) {
            Files.copy(source, destination, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private ResultStatus aggregate(List<ValidationResult> values) {
        if (values.isEmpty()) return ResultStatus.PASS;
        List<ResultStatus> statuses = new ArrayList<ResultStatus>();
        for (ValidationResult value : values) statuses.add(value.status());
        return ResultAggregator.aggregate(statuses);
    }
    private att.validation.Diagnostic firstDiagnostic(List<ValidationResult> values) {
        for (ValidationResult value : values) if (value.diagnostic() != null) return value.diagnostic();
        return null;
    }
    private String safe(String value) { return value.replaceAll("[^A-Za-z0-9_.-]", "_"); }
    private String message(Exception error) { return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage(); }

    Path projectRoot() { return projectRoot; }
    FrameworkConfig config() { return config; }
    LoadRunResources resources() { return resources; }
    void prepareResources(String runId) throws Exception { resources.prepareResources(runId); }
    void markSchedulerStart(String runId, String phase, String model) { resources.markSchedulerStart(runId, phase, model); }
    Path outputRoot() { return outputRoot; }
    void initializeOutputNamespace(String runId) throws IOException {
        initializeOutputNamespace(outputRoot.resolve("load").resolve(safe(runId)).toAbsolutePath().normalize());
    }
    private void initializeOutputNamespace(Path runOutput) throws IOException {
        resources.initializeExecutionNamespace(runOutput);
        initializedRunOutput = runOutput;
    }

    public void close() { if (ownsResources) resources.close(); }
}
