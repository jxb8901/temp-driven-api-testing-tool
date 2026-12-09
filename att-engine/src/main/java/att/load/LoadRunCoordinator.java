package att.load;

import att.config.FrameworkConfig;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/** Coordinates independent workload schedulers under one load-run lifecycle. */
public final class LoadRunCoordinator implements AutoCloseable {
    private final Path projectRoot;
    private final FrameworkConfig config;
    private final LoadScenario scenario;
    private final Map<String, LoadTarget> targets;
    private final LoadRunResources resources;
    private final Path outputRoot;
    private final String runId;
    private final LoadEvidenceStore evidenceStore;
    private final Instant runStartedAt;
    private final Map<String, LoadScheduler> schedulers = new LinkedHashMap<String, LoadScheduler>();
    private final Map<String, LoadMetrics> mixCollectors = new java.util.concurrent.ConcurrentHashMap<String, LoadMetrics>();
    private final Map<String, java.util.concurrent.atomic.AtomicLong> mixSelections = new java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>();
    private volatile ExecutorService coordinatorWorkers;
    private volatile ThreadPoolExecutor sharedIterationWorkers;

    /** Resolves and validates every workload target before any scheduler is started. */
    public static LoadRunResult runFrom(LoadScenario scenario, IterationExecutor seedExecutor, String runId,
                                 LoadEvidenceStore evidenceStore, Path outputRoot) throws Exception {
        Path root = seedExecutor.projectRoot();
        FrameworkConfig config = seedExecutor.config();
        return runFrom(root, config, scenario, seedExecutor.resources(), runId, evidenceStore,
                outputRoot == null ? seedExecutor.outputRoot() : outputRoot, null);
    }

    /** Resolves every workload target before scheduling without requiring a synthetic seed target. */
    public static LoadRunResult runFrom(Path projectRoot, FrameworkConfig config, LoadScenario scenario,
                                        LoadRunResources resources, String runId,
                                        LoadEvidenceStore evidenceStore, Path outputRoot) throws Exception {
        return runFrom(projectRoot, config, scenario, resources, runId, evidenceStore, outputRoot, null);
    }

    public static LoadRunResult runFrom(Path projectRoot, FrameworkConfig config, LoadScenario scenario,
                                        LoadRunResources resources, String runId,
                                        LoadEvidenceStore evidenceStore, Path outputRoot, Instant runStartedAt) throws Exception {
        Path root = projectRoot.toAbsolutePath().normalize();
        Map<String, LoadTarget> targets = resolveAndValidateTargets(root, config, scenario);
        try (LoadRunCoordinator coordinator = new LoadRunCoordinator(root, config, scenario, targets,
                resources, outputRoot == null ? root.resolve(config.outputDirectory()) : outputRoot,
                runId, evidenceStore, runStartedAt)) {
            return coordinator.run();
        }
    }

    /** Resolves and validates every single or mixed target without starting Load execution. */
    public static Map<String, LoadTarget> resolveAndValidateTargets(Path projectRoot, FrameworkConfig config,
                                                                    LoadScenario scenario) throws Exception {
        Path root = projectRoot.toAbsolutePath().normalize();
        Map<String, LoadTarget> targets = new LinkedHashMap<String, LoadTarget>();
        LoadTargetResolver resolver = new LoadTargetResolver(root, config);
        LoadTargetValidator validator = new LoadTargetValidator(root, config);
        for (LoadWorkload workload : scenario.workloads()) {
            if (workload.mixed()) {
                for (LoadMixEntry entry : workload.mix()) {
                    LoadScenario child = scenario.forMixEntry(workload, entry);
                    LoadTarget target = resolver.resolve(child);
                    validator.validate(child, target);
                    targets.put(targetKey(workload.id(), entry.id()), target);
                }
            } else {
                LoadScenario child = scenario.forWorkload(workload);
                LoadTarget target = resolver.resolve(child);
                validator.validate(child, target);
                targets.put(workload.id(), target);
            }
        }
        return Collections.unmodifiableMap(targets);
    }

    public LoadRunCoordinator(Path projectRoot, FrameworkConfig config, LoadScenario scenario,
                              Map<String, LoadTarget> targets, LoadRunResources resources,
                              Path outputRoot, String runId, LoadEvidenceStore evidenceStore) {
        this(projectRoot, config, scenario, targets, resources, outputRoot, runId, evidenceStore, null);
    }

    public LoadRunCoordinator(Path projectRoot, FrameworkConfig config, LoadScenario scenario,
                              Map<String, LoadTarget> targets, LoadRunResources resources,
                              Path outputRoot, String runId, LoadEvidenceStore evidenceStore, Instant runStartedAt) {
        this.projectRoot = projectRoot.toAbsolutePath().normalize();
        this.config = config;
        this.scenario = scenario;
        this.targets = Collections.unmodifiableMap(new LinkedHashMap<String, LoadTarget>(targets));
        this.resources = resources;
        this.outputRoot = outputRoot.toAbsolutePath().normalize();
        this.runId = runId;
        this.evidenceStore = evidenceStore;
        this.runStartedAt = runStartedAt;
        int expectedTargets = 0; for (LoadWorkload workload : scenario.workloads()) expectedTargets += workload.mixed() ? workload.mix().size() : 1;
        if (targets.size() != expectedTargets)
            throw new IllegalArgumentException("Every workload must have exactly one validated target before scheduling");
    }

    public LoadRunResult run() throws Exception {
        resources.initializeExecutionNamespace(outputRoot.resolve("load").resolve(runId));
        if (evidenceStore != null) {
            for (LoadWorkload workload : scenario.workloads())
                evidenceStore.registerWorkload(workload.id(), workload.targetId());
        }
        final LoadSchedulerTiming timing = LoadSchedulerTiming.system();
        final long rateWindow = LoadPhase.totalMs(scenario);
        final LoadMetrics[] aggregateHolder = new LoadMetrics[1];
        final Consumer<LoadEvent> aggregateListener = new Consumer<LoadEvent>() {
            @Override public void accept(LoadEvent event) {
                LoadMetrics aggregate = aggregateHolder[0];
                if (aggregate == null) throw new IllegalStateException("Workload emitted before coordinated start release");
                aggregate.onEvent(event);
                if (event.mixId() != null) {
                    String key = targetKey(event.workloadId(), event.mixId());
                    LoadMetrics mixMetrics = mixCollectors.get(key);
                    if (mixMetrics != null) mixMetrics.onEvent(event);
                    if (event.started()) mixSelections.get(key).incrementAndGet();
                }
                if (evidenceStore != null) evidenceStore.onEvent(event);
            }
        };
        final LoadSchedulerStartGate startGate = new LoadSchedulerStartGate(scenario.workloads().size());
        sharedIterationWorkers = createSharedIterationWorkers();
        final att.testdata.TestdataRegistry testdataRegistry = new att.testdata.TestdataRegistry(
                projectRoot, config.testdataDescriptors(), scenario.testdataDescriptors());
        final Map<String, att.testdata.TestdataInputResolver> testdataResolvers =
                new LinkedHashMap<String, att.testdata.TestdataInputResolver>();
        coordinatorWorkers = Executors.newFixedThreadPool(scenario.workloads().size(), new NamedFactory("att-load-workload"));
        Map<String, Future<LoadRunResult>> futures = new LinkedHashMap<String, Future<LoadRunResult>>();
        try {
            for (LoadWorkload workload : scenario.workloads()) {
                LoadScenario child = scenario.forWorkload(workload);
                LoadIterationRunner iterations;
                if (workload.mixed()) {
                    Map<String, IterationExecutor> dispatch = new LinkedHashMap<String, IterationExecutor>();
                    att.testdata.TestdataInputResolver sharedSelections = null;
                    for (LoadMixEntry entry : workload.mix()) {
                        String key = targetKey(workload.id(), entry.id());
                        LoadTarget target = targets.get(key);
                        if (target == null) throw new IllegalArgumentException("Missing validated target for mix entry '" + entry.id() + "'");
                        att.testdata.TestdataInputResolver resolver;
                        if (sharedSelections == null) {
                            resolver = new att.testdata.TestdataInputResolver(testdataRegistry, workload.testdata(), workload.id(),
                                    workload.model().wireName(), scenario.seed(), Math.max(1, workload.users()), true,
                                    target.compiledTestdataMapping());
                            sharedSelections = resolver;
                        } else resolver = sharedSelections.forLoadMapping(workload.testdata(), target.compiledTestdataMapping());
                        testdataResolvers.put(key, resolver);
                        dispatch.put(entry.id(), new IterationExecutor(projectRoot, config, target, resources, outputRoot, resolver, runStartedAt));
                    }
                    iterations = new MixIterationRunner(dispatch);
                } else {
                    LoadTarget target = targets.get(workload.id());
                    if (target == null) throw new IllegalArgumentException("Missing validated target for workload '" + workload.id() + "'");
                    att.testdata.TestdataInputResolver testdataResolver = new att.testdata.TestdataInputResolver(
                            testdataRegistry, workload.testdata(), workload.id(), workload.model().wireName(),
                            scenario.seed(), Math.max(1, workload.users()), true, target.compiledTestdataMapping());
                    testdataResolvers.put(workload.id(), testdataResolver);
                    iterations = new IterationExecutor(projectRoot, config, target, resources, outputRoot, testdataResolver, runStartedAt);
                }
                LoadScheduler scheduler = child.model() == LoadScenario.Model.CLOSED
                        ? new ClosedVuScheduler(child, iterations, runId, aggregateListener, timing, evidenceStore, outputRoot, startGate)
                        : new FixedArrivalRateScheduler(child, iterations, runId, aggregateListener, timing, null,
                                evidenceStore, outputRoot, startGate);
                if (scheduler instanceof ClosedVuScheduler)
                    ((ClosedVuScheduler) scheduler).useSharedWorkers(sharedIterationWorkers);
                else ((FixedArrivalRateScheduler) scheduler).useSharedWorkers(sharedIterationWorkers);
                schedulers.put(workload.id(), scheduler);
            }
            // IterationExecutor construction compiles each validated target and
            // freezes its Render payloads; only now is the complete dependency
            // inventory available for this shared run.
            try {
                resources.prepareResources(runId);
            } catch (LoadResourcePreparationException failure) {
                cancelAll(failure);
                logProtectedFailure("load.resource-preparation",failure);
                long failedAt = timing.now();
                LoadMetrics failedMetrics = LoadMetrics.forScenario(scenario, failedAt, rateWindow);
                failedMetrics.finish(failedAt);
                return new LoadRunResult(runId, scenario, LoadSchedulerSupport.instant(failedAt),
                        LoadSchedulerSupport.instant(failedAt), failedMetrics.snapshot(), LoadThresholdSummary.empty(),
                        Collections.<String, Object>emptyMap(), resources.metrics());
            }
            for (Map.Entry<String, LoadScheduler> entry : schedulers.entrySet()) {
                final String workloadId = entry.getKey();
                final LoadScheduler scheduler = entry.getValue();
                futures.put(workloadId, coordinatorWorkers.submit(scheduler::run));
            }

            startGate.awaitReady();
            resources.markSchedulerStart(runId, LoadPhase.at(scenario, 0L).name(), scenario.model().wireName());
            final long startedAt = timing.now();
            final Instant startInstant = LoadSchedulerSupport.instant(startedAt);
            final LoadMetrics aggregate = LoadMetrics.forScenario(scenario, startedAt, rateWindow);
            aggregate.enableCheckpoints(outputRoot.resolve("load").resolve(runId).resolve("checkpoints").resolve("aggregate"),
                    runId, "aggregate");
            aggregateHolder[0] = aggregate;
            for (LoadScheduler scheduler : schedulers.values()) {
                if (scheduler instanceof ClosedVuScheduler)
                    ((ClosedVuScheduler) scheduler).forwardSchedulerMetricsTo(aggregate);
                else if (scheduler instanceof FixedArrivalRateScheduler)
                    ((FixedArrivalRateScheduler) scheduler).forwardSchedulerMetricsTo(aggregate);
            }
            for (LoadWorkload workload : scenario.workloads()) for (LoadMixEntry entry : workload.mix()) {
                String key = targetKey(workload.id(), entry.id());
                LoadScenario mixScenario = scenario.forMixEntry(workload, entry);
                mixCollectors.put(key, LoadMetrics.forScenario(mixScenario, startedAt, rateWindow));
                mixSelections.put(key, new java.util.concurrent.atomic.AtomicLong());
            }
            startGate.release(startedAt);

            Map<String, LoadRunResult> workloadResults = new LinkedHashMap<String, LoadRunResult>();
            LoadThresholdEvaluator evaluator = new LoadThresholdEvaluator();
            boolean cancelledRun = false;
            for (LoadWorkload workload : scenario.workloads()) {
                LoadRunResult childResult;
                while (true) {
                    try { childResult = futures.get(workload.id()).get(); break; }
                    catch (InterruptedException interrupted) {
                        cancelledRun = true;
                        cancelAll();
                        Thread.interrupted();
                    }
                }
                LoadScenario child = scenario.forWorkload(workload);
                if (cancelledRun || childResult.cancelled()) childResult = childResult.withCancelled();
                else childResult = childResult.withThresholds(evaluator.evaluate(child, childResult.metrics()));
                if (workload.mixed()) {
                    Map<String, Object> mixSummary = new LinkedHashMap<String, Object>();
                    long workloadSelected = 0L;
                    for (LoadMixEntry entry : workload.mix()) workloadSelected += mixSelections.get(targetKey(workload.id(), entry.id())).get();
                    for (LoadMixEntry entry : workload.mix()) {
                        String key = targetKey(workload.id(), entry.id());
                        LoadMetrics mix = mixCollectors.get(key); mix.finish(timing.now());
                        Map<String, Object> item = new LinkedHashMap<String, Object>();
                        item.put("configuredWeight", entry.weight());
                        long selected = mixSelections.get(key).get();
                        item.put("selectedCount", selected);
                        item.put("selectedPercent", workloadSelected == 0L ? 0.0 : 100.0 * selected / workloadSelected);
                        item.put("metrics", mix.snapshot().toMap());
                        item.put("target", mapOf("type", entry.targetType(), "id", entry.targetId()));
                        mixSummary.put(entry.id(), item);
                    }
                    childResult = childResult.withResources(Collections.<String, Object>singletonMap("mix", mixSummary));
                }
                workloadResults.put(workload.id(), childResult);
            }
            long endedAt = timing.now();
            aggregate.finish(endedAt);
            LoadRunResult result = new LoadRunResult(runId, scenario, startInstant, LoadSchedulerSupport.instant(endedAt), aggregate.snapshot(),
                    LoadThresholdSummary.empty(), Collections.<String, Object>emptyMap(),
                    resources.metrics(), workloadResults);
            if (cancelledRun) result = result.withCancelled();
            Map<String, Object> testdata = new LinkedHashMap<String, Object>();
            Map<String, Object> perWorkload = new LinkedHashMap<String, Object>();
            long mappings = 0L, requests = 0L, evaluations = 0L, cacheHits = 0L;
            Map<String, Long> sizes = new LinkedHashMap<String, Long>();
            java.util.Set<String> cacheSizeWorkloads = new java.util.HashSet<String>();
            for (Map.Entry<String, att.testdata.TestdataInputResolver> entry : testdataResolvers.entrySet()) {
                Map<String, Object> snapshot = entry.getValue().telemetry();
                perWorkload.put(entry.getKey(), snapshot);
                mappings += ((Number) snapshot.get("mappingEvaluations")).longValue();
                requests += ((Number) snapshot.get("selectionRequests")).longValue();
                evaluations += ((Number) snapshot.get("selectionEvaluations")).longValue();
                cacheHits += ((Number) snapshot.get("selectionCacheHits")).longValue();
                String workloadKey = entry.getKey().contains("::") ? entry.getKey().substring(0, entry.getKey().indexOf("::")) : entry.getKey();
                if (cacheSizeWorkloads.add(workloadKey)) {
                    @SuppressWarnings("unchecked") Map<String, Object> scopeSizes = (Map<String, Object>) snapshot.get("selectionCacheSizesByScope");
                    for (Map.Entry<String, Object> size : scopeSizes.entrySet())
                        sizes.put(size.getKey(), sizes.getOrDefault(size.getKey(), 0L) + ((Number) size.getValue()).longValue());
                }
            }
            testdata.put("mappingEvaluations", mappings); testdata.put("selectionRequests", requests);
            testdata.put("selectionEvaluations", evaluations); testdata.put("selectionCacheHits", cacheHits);
            testdata.put("selectionCacheSizesByScope", sizes); testdata.put("workloads", perWorkload);
            Map<String, Object> generator = new LinkedHashMap<String, Object>();
            generator.put("testdata", testdata);
            Map<String, Object> resourceSnapshot = new LinkedHashMap<String, Object>();
            resourceSnapshot.put("generator", generator);
            return result.withResources(resourceSnapshot);
        } catch (Exception failure) {
            cancelAll(failure);
            logProtectedFailure("load.coordinator",failure);
            throw failure;
        } finally {
            shutdownCoordinator();
        }
    }

    private static String targetKey(String workloadId, String mixId) { return workloadId + "::" + mixId; }
    private static Map<String, Object> mapOf(String key, Object value, String key2, Object value2) {
        Map<String, Object> map = new LinkedHashMap<String, Object>(); map.put(key, value); map.put(key2, value2); return map;
    }

    private void cancelAll() { cancelAll(null); }

    private void cancelAll(Throwable primaryFailure) {
        for (LoadScheduler scheduler : schedulers.values()) {
            try { scheduler.cancel(); }
            catch (Exception cleanupFailure) {
                if(primaryFailure!=null) {
                    primaryFailure.addSuppressed(cleanupFailure);
                    logProtectedFailure("load.scheduler-cancel",primaryFailure);
                } else logProtectedFailure("load.scheduler-cancel",cleanupFailure);
            }
        }
    }

    @Override public void close() {
        cancelAll();
        for (LoadScheduler scheduler : schedulers.values()) {
            try { scheduler.close(); }
            catch (Exception cleanupFailure) { logProtectedFailure("load.scheduler-close",cleanupFailure); }
        }
        shutdownCoordinator();
    }

    private void logProtectedFailure(String stage,Throwable failure) {
        if(failure==null)return;
        String correlation=runId!=null&&runId.matches("[A-Za-z0-9._:-]{1,100}")?runId:"unavailable";
        java.io.StringWriter buffer=new java.io.StringWriter();
        failure.printStackTrace(new java.io.PrintWriter(buffer));
        String trace=att.security.SecretProtection.text(buffer.toString());
        trace=att.core.PathPresentation.displayDiagnosticText(trace,projectRoot)
                .replace("\r\n","\n").replace('\r','\n');
        if(trace.length()>12000)trace=trace.substring(0,12000)+"\n... LOAD trace truncated ...";
        java.util.logging.Logger.getLogger(LoadRunCoordinator.class.getName()).warning(
                "ATT protected failure runId="+correlation+" stage="
                        +(stage!=null&&stage.matches("[A-Za-z0-9_.-]{1,100}")?stage:"unknown")
                        +"\nstackTrace:\n"+trace);
    }

    private void shutdownCoordinator() {
        ExecutorService workers = coordinatorWorkers;
        if (workers != null) {
            workers.shutdownNow();
            try { workers.awaitTermination(1L, TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            finally { coordinatorWorkers = null; }
        }
        ThreadPoolExecutor iterations = sharedIterationWorkers;
        if (iterations != null) {
            iterations.shutdownNow();
            try { iterations.awaitTermination(1L, TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            finally { sharedIterationWorkers = null; }
        }
    }

    private ThreadPoolExecutor createSharedIterationWorkers() {
        long slots = 0L;
        for (LoadWorkload workload : scenario.workloads())
            slots += workload.model() == LoadScenario.Model.CLOSED ? workload.users() : workload.maxConcurrent();
        int capacity = (int) Math.min(Integer.MAX_VALUE, Math.max(1L, slots));
        // IterationExecutor is synchronous and may block on target I/O. Grow
        // workers on demand to the configured aggregate concurrency ceiling.
        return LoadWorkerPool.create(LoadWorkerPool.coreSize(capacity), capacity,
                new NamedFactory("att-load-worker"));
    }

    private static final class NamedFactory implements ThreadFactory {
        private final String prefix; private final AtomicLong index = new AtomicLong();
        NamedFactory(String prefix) { this.prefix = prefix; }
        @Override public Thread newThread(Runnable task) {
            Thread thread = new Thread(task, prefix + "-" + index.incrementAndGet());
            thread.setDaemon(true); return thread;
        }
    }
}
