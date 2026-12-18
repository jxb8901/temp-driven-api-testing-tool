package att.server;

import att.metrics.InspectionMetrics;
import static att.metrics.InspectionMetrics.Stage.*;

import att.exec.JobSourceInventory;
import att.server.api.WorkerRequest;
import att.server.api.source.SourceManagementContracts.RevisionIdentity;
import att.server.api.source.SourceManagementContracts.RevisionKind;
import att.server.api.source.SourceManagementContracts.RevisionSet;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Clock;
import java.time.Instant;
import java.security.SecureRandom;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.util.Base64;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/** Owns the single-node job plane and its bounded Worker, inspector, and SSE executors. */
final class ServerRuntime implements AutoCloseable {
    static final ObjectMapper JSON=new ObjectMapper().configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,false);
    private static final ObjectMapper ARTIFACT_JSON = new ObjectMapper(com.fasterxml.jackson.core.JsonFactory.builder()
            .enable(com.fasterxml.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(com.fasterxml.jackson.core.StreamReadConstraints.builder()
                    .maxNestingDepth(64).maxStringLength(16 * 1024 * 1024).maxNumberLength(1000).build()).build())
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_INTEGER_FOR_INTS);
    static final Pattern JOB_ID=Pattern.compile("J[0-9A-F]{16}");
    static final Pattern DRAFT_ID=Pattern.compile("D[0-9A-F]{32}");
    static final Pattern QUICK_LOAD_DRAFT_ID=Pattern.compile("L[0-9A-F]{32}");
    static final Pattern ADVANCED_LOAD_DRAFT_ID=Pattern.compile("A[0-9A-F]{32}");
    static final Pattern CATALOG_LOAD_DRAFT_ID=Pattern.compile("C[0-9A-F]{32}");
    static final Pattern VALIDATION_ID=Pattern.compile("V[0-9A-F]{32}");
    private static final Pattern INLINE_LOAD_DURATION=Pattern.compile("^([0-9]+)(ms|s|m|h)$");
    private static final Pattern INLINE_LOAD_RATE=Pattern.compile("^([1-9][0-9]*(?:\\.[0-9]+)?)/(s|m)$");
    static final int MAX_ACTIVE_DRAFTS=128, MAX_DRAFTS_PER_PRINCIPAL=16;
    // Public inspection limits; keep aligned with PackageResourceInspector in the Local runtime.
    private static final int RESOURCE_DEFAULT_PAGE_SIZE=50, RESOURCE_MAX_PAGE_SIZE=100;
    private static final int TESTDATA_RECORD_MAX_PAGE_SIZE=100;
    static final int MAX_ARTIFACT_READ_SLOTS=8;
    private static final int MAX_VALIDATION_PACKAGE_ENTRIES=20000, MAX_VALIDATION_ENVIRONMENTS=100, MAX_VNEXT_VALIDATION_PACKAGES=200;
    private static final long MAX_TOTAL_VNEXT_VALIDATION_WORK_UNITS=10000000L;
    private static final long LOAD_PROGRESS_PERSISTENCE_RETRY_NANOS=TimeUnit.SECONDS.toNanos(5);
    static final long DRAFT_TTL_MILLIS=TimeUnit.MINUTES.toMillis(10);
    static final int MAX_STREAM_OBSERVERS=32;
    private static final int INSPECTION_EXPLORER_PRIORITY_BURST=3;
    private static final class ValidatedScheduledScenario {
        final Map<String,Object> scenario;final String revisionDigest,model;final boolean containsSensitiveValues,containsSensitiveAuthoredValues;
        final WorkerRequest validationRequest;final Map<String,Object> validationPreview;
        ValidatedScheduledScenario(Map<String,Object> scenario,String revisionDigest,String model,boolean containsSensitiveValues,
                boolean containsSensitiveAuthoredValues,WorkerRequest validationRequest,Map<String,Object> validationPreview){
            this.scenario=scenario;this.revisionDigest=revisionDigest;this.model=model;
            this.containsSensitiveValues=containsSensitiveValues;this.containsSensitiveAuthoredValues=containsSensitiveAuthoredValues;
            this.validationRequest=validationRequest;this.validationPreview=validationPreview;
        }
    }
    static final class ValidationPlan {
        final JsonNode input;final boolean all;final String scope,target,packageId,environment;
        ValidationPlan(JsonNode input,boolean all,String scope,String target,String packageId,String environment) {
            this.input=input;this.all=all;this.scope=scope;this.target=target;this.packageId=packageId;this.environment=environment;
        }
    }
    private static final class ValidationExecution {
        final String id,actor,requestId;final ValidationPlan plan;final long submittedNanos;
        final AtomicBoolean released=new AtomicBoolean(),inspectionSlotReserved=new AtomicBoolean(true);volatile long startedNanos;volatile ValidationTask task;
        ValidationExecution(String id,String actor,String requestId,ValidationPlan plan,long submittedNanos) {
            this.id=id;this.actor=actor;this.requestId=requestId;this.plan=plan;this.submittedNanos=submittedNanos;
        }
    }
    final ServerConfig config;
    final PackageRegistry packageRegistry;
    private final SourcePublicationBarrier sourcePublicationBarrier;
    private final SourceFileTransaction sourceFileTransaction;
    private final JobSourceClosureStore jobSourceClosures;
    private final ManagedSourcePromotionStore managedSources;
    private final String managedSourceUnavailable;
    private final SourcePublicationLifecycle sourcePublicationLifecycle;
    private final ConcurrentHashMap<String,String> observedSourceRevisionIds=new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String,ScheduleSourceOverride> scheduledSourceOverrides=new ConcurrentHashMap<>();
    final JobStore store;
    private final LoadProgressPersistence loadProgressPersistence;
    final AuthService auth;
    final SutMetricsService sutMetrics;
    final ThreadPoolExecutor workers,streams,inspectors;
    private final ThreadPoolExecutor validationExecutor;
    private final ThreadPoolExecutor eventCompactions=new ThreadPoolExecutor(2,2,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(1024),r->{Thread t=new Thread(r,"att-server-event-compactor");t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy());
    private final ThreadPoolExecutor eventNotifications=new ThreadPoolExecutor(2,2,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(4096),r->{Thread t=new Thread(r,"att-server-event-dispatch");t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy());
    private static final int TERMINAL_EVENT_CACHE_MAX_ENTRIES=16;
    private static final long TERMINAL_EVENT_CACHE_MAX_WEIGHT=128L*1024L*1024L;
    private final Object terminalEventCacheLock=new Object();
    private final Object[] terminalEventCacheStripes=eventCacheStripes();
    private final java.util.LinkedHashMap<String,JobEvents> terminalEventCache=
            new java.util.LinkedHashMap<>(16,0.75f,true);
    private long terminalEventCacheWeight;
    private static Object[] eventCacheStripes() {
        Object[] stripes=new Object[16];
        for(int i=0;i<stripes.length;i++)stripes[i]=new Object();
        return stripes;
    }
    private final ThreadPoolExecutor artifactWriters;
    private final ThreadPoolExecutor loadReportV2Writers;
    private final ArtifactPublisher artifactPublisher;
    private final Semaphore artifactReadSlots=new Semaphore(MAX_ARTIFACT_READ_SLOTS,true);
    private final Set<String> pendingArtifactJobs=ConcurrentHashMap.newKeySet();
    private final Set<String> requestedArtifactRetries=ConcurrentHashMap.newKeySet();
    private final Set<String> pendingLoadReportV2Jobs=ConcurrentHashMap.newKeySet();
    private final Set<String> requestedLoadReportV2Jobs=ConcurrentHashMap.newKeySet();
    private final Object loadReportV2ScheduleLock=new Object();
    private final java.util.concurrent.locks.ReentrantReadWriteLock artifactLifecycle=new java.util.concurrent.locks.ReentrantReadWriteLock(true);
    /** Serializes archive replacement with reads whose source-workbook decision uses the archive manifest. */
    private final java.util.concurrent.locks.ReentrantReadWriteLock artifactPublicationLock=new java.util.concurrent.locks.ReentrantReadWriteLock(true);
    final ConcurrentHashMap<String,Job> jobs=new ConcurrentHashMap<>();
    /** Pages of {@link JobStore#STORAGE_CANDIDATE_PAGE} examined in one size sweep. Tests lower this to hit the boundary. */
    int storageCandidateBatchLimit=50;
    /** Keyset resume point for a partial size sweep. Both null start at the oldest candidate. */
    String storageScanAfterFinished;
    String storageScanAfterId;
    /** True once the current pass has examined the oldest candidate. Persisted with the resume cursor. */
    boolean storageScanCoveredHead;
    /** Tests set this so a restarted runtime can restore a cursor before the startup sweep. */
    static boolean skipInitialStorageSweep;
    private boolean storageCursorRestored;
    private final ConcurrentHashMap<String,FutureTask<Void>> tasks=new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String,AdmissionLease> leases=new ConcurrentHashMap<>();
    private final AtomicLong completed=new AtomicLong();
    private final AtomicLong compactionFailuresSinceStart=new AtomicLong();
    private final AtomicLong loadCapacityRejections=new AtomicLong();
    private final AtomicLong queueCapacityRejections=new AtomicLong();
    private final AtomicLong archiveFailures=new AtomicLong();
    private final AtomicLong archiveRetries=new AtomicLong();
    private final AtomicLong sourceHistoryCleanupAttempts=new AtomicLong();
    private final AtomicLong sourceHistoryCleanupSuccesses=new AtomicLong();
    private final AtomicLong sourceHistoryCleanupFailuresSinceStart=new AtomicLong();
    private final AtomicLong sourceHistoryRevisionsRemoved=new AtomicLong();
    private final ConcurrentHashMap<String,Map<String,Object>> sourceHistoryRetentionScopes=new ConcurrentHashMap<>();
    private volatile String sourceHistoryLastSuccessAt;
    private volatile String sourceHistoryLastFailureAt;
    private final Semaphore loadSlots,admissionSlots;
    private final Semaphore inspectionTaskSlots;
    private final att.server.api.internal.WorkerInspectionArtifact.TransferBudget sourceOperationTransferBudget;
    private final Semaphore validationAdmissionSlots;
    private final ConcurrentHashMap<String,ValidationExecution> validationExecutions=new ConcurrentHashMap<>();
    private final ThreadLocal<ValidationExecution> reservedValidationInspection=new ThreadLocal<>();
    final Semaphore streamSlots=new Semaphore(MAX_STREAM_OBSERVERS,true);
    private final ScheduledExecutorService retention;
    private final ScheduledExecutorService artifactMaintenance;
    private final ScheduledExecutorService targetIndexMaintenance;
    private final java.util.concurrent.ConcurrentLinkedQueue<Job> deferredWorkerReleases=new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final Set<String> deferredWorkerReleaseIds=ConcurrentHashMap.newKeySet();
    private String artifactRecoveryCursor="";
    private String loadReportRecoveryCursor="";
    private final ScheduledExecutorService inspectionWatchdogs;
    private LoadScheduleScheduler loadScheduleScheduler;
    @FunctionalInterface interface ScheduledAdmissionHook { void beforeJobAdmission(LoadSchedule schedule) throws Exception; }
    volatile ScheduledAdmissionHook scheduledAdmissionHook = schedule -> { };
    // A capture probe always stops before isolation. It cannot enable either dispatch path.
    @FunctionalInterface interface CaseCaptureProbe { void inspect(String id,CaseOwnershipStep step) throws Exception; }
    @FunctionalInterface interface CaseOwnershipStep { WorkerRequest record() throws Exception; }
    volatile CaseCaptureProbe beforeValidatedCaseIsolation;
    @FunctionalInterface interface ManagedCaseSubmitProbe { void reached(String stage,String jobId) throws Exception; }
    volatile ManagedCaseSubmitProbe managedCaseSubmitProbe = (stage,jobId) -> { };
    private final WorkerProcessLauncher processLauncher;
    private final Clock clock;
    private final long startedAtNanos=System.nanoTime();
    private static final long MONITORING_SNAPSHOT_CACHE_NANOS=TimeUnit.SECONDS.toNanos(1);
    private final Object monitoringSnapshotLock=new Object();
    private volatile MonitoringSnapshot cachedMonitoringSnapshot;
    private volatile long cachedMonitoringSnapshotAtNanos;
    final MonitoringRequestMetrics monitoringRequests=new MonitoringRequestMetrics();
    private ConfigActivationCoordinator configActivationCoordinator;
    private volatile Map<String,Object> jobStorageReport;
    private final ConcurrentHashMap<Process,Boolean> inspectionProcesses=new ConcurrentHashMap<>();
    private final Set<Path> activeSourceCandidateRoots=ConcurrentHashMap.newKeySet();
    private final AtomicLong sharedLiveInspectionCacheEpoch=new AtomicLong();
    private final ConcurrentHashMap<String,AtomicLong> packageLiveInspectionCacheEpochs=new ConcurrentHashMap<>();
    private final Object liveInspectionCacheEpochLock=new Object();
    private volatile long liveInspectionCacheRegistryGeneration=-1;
    private final ThreadLocal<Set<String>> legacyRevisionObservationDraftExemptions=new ThreadLocal<>();
    private final Object draftLock=new Object();
    private final ConcurrentHashMap<String,DebugDraft> debugDrafts=new ConcurrentHashMap<>();
    private record RunDraft(String id,String principal,String packageId,String revision,JsonNode workerInput,
                            Map<String,Object> preview,Instant expiresAt,DebugDraft resourceDebugDraft,
                            Map<String,Object> liveSourceApproval) {
        RunDraft withLiveSourceApproval(Map<String,Object> approval) {
            return new RunDraft(id,principal,packageId,revision,workerInput,preview,expiresAt,resourceDebugDraft,approval);
        }
    }
    private final ConcurrentHashMap<String,RunDraft> runDrafts=new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String,QuickLoadDraft> quickLoadDrafts=new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String,AdvancedLoadDraftState> advancedLoadDrafts=new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String,CatalogLoadDraftState> catalogLoadDrafts=new ConcurrentHashMap<>();
    private record ScheduleExecutionReview(String scheduleId,String principal,long definitionVersion,String updatedAt,
                                           String draftId,String packageId,String executionType,String revision,Instant expiresAt,JsonNode packageEdit) { }
    private final ConcurrentHashMap<String,ScheduleExecutionReview> scheduleExecutionReviews=new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String,String> registryBoundDrafts=new ConcurrentHashMap<>();
    private final ThreadLocal<PackageSourceAuthority> packageSourceAuthority=new ThreadLocal<>();
    private final List<InspectionWorker> inspectionWorkerPool=new ArrayList<>();
    private final ScheduledExecutorService inspectionWarmup;
    private volatile boolean closing;
    private final java.util.concurrent.locks.ReentrantReadWriteLock admissionLifecycle=new java.util.concurrent.locks.ReentrantReadWriteLock(true);
    private final ConcurrentHashMap<Thread,Process> stderrDrainers=new ConcurrentHashMap<>();
    final InspectionMetrics inspectionMetrics=new InspectionMetrics();
    private final AtomicLong inspectionWorkerSelection=new AtomicLong();
    private final AtomicLong inspectionTaskSequence=new AtomicLong();
    private final java.util.concurrent.atomic.AtomicInteger inspectionExplorerPriorityCredits=
            new java.util.concurrent.atomic.AtomicInteger(INSPECTION_EXPLORER_PRIORITY_BURST);
    private final byte[] cursorKey=new byte[32];
    private final SecureRandom cursorRandom=new SecureRandom();
    private final Path workerLibs;
    private final String workerSchemaRegistryDigest;
    ExecutionWorkerPool executionWorkers;
    ServerRuntime(ServerConfig config,String workerLibs) throws Exception {
        this(config,workerLibs,ProcessBuilder::start);
    }
    ServerRuntime(ServerConfig config,String workerLibs,Boolean managedStorageSupported) throws Exception {
        this(config,workerLibs,ProcessBuilder::start,Clock.systemUTC(),defaultArtifactPublisher(config.archiveCompression),
                null,ref->System.getenv("ATT_SECRET_"+ref),managedStorageSupported);
    }
    ServerRuntime(ServerConfig config,String workerLibs,WorkerProcessLauncher processLauncher) throws Exception {
        this(config,workerLibs,processLauncher,Clock.systemUTC());
    }
    ServerRuntime(ServerConfig config,String workerLibs,WorkerProcessLauncher processLauncher,Clock clock) throws Exception {
        this(config,workerLibs,processLauncher,clock,defaultArtifactPublisher(config.archiveCompression));
    }
    ServerRuntime(ServerConfig config,String workerLibs,WorkerProcessLauncher processLauncher,Clock clock,ArtifactPublisher artifactPublisher) throws Exception {
        this(config,workerLibs,processLauncher,clock,artifactPublisher,null);
    }
    ServerRuntime(ServerConfig config,String workerLibs,WorkerProcessLauncher processLauncher,Clock clock,ArtifactPublisher artifactPublisher,
                  LoadProgressPersistence loadProgressPersistence) throws Exception {
        this(config,workerLibs,processLauncher,clock,artifactPublisher,loadProgressPersistence,
                ref->System.getenv("ATT_SECRET_"+ref));
    }
    ServerRuntime(ServerConfig config,String workerLibs,WorkerProcessLauncher processLauncher,Clock clock,ArtifactPublisher artifactPublisher,
                  LoadProgressPersistence loadProgressPersistence,Function<String,String> secretResolver) throws Exception {
        this(config,workerLibs,processLauncher,clock,artifactPublisher,loadProgressPersistence,secretResolver,null);
    }
    ServerRuntime(ServerConfig config,String workerLibs,WorkerProcessLauncher processLauncher,Clock clock,ArtifactPublisher artifactPublisher,
                  LoadProgressPersistence loadProgressPersistence,Function<String,String> secretResolver,Boolean managedStorageSupported) throws Exception {
        if(Runtime.version().feature()<17)throw new IllegalStateException("ATT Server requires Java 17 or later; detected Java "+Runtime.version().feature());
        this.config=config;this.artifactPublisher=java.util.Objects.requireNonNull(artifactPublisher);this.workerLibs=workerLibs==null?null:Paths.get(workerLibs).toAbsolutePath().normalize();this.workerSchemaRegistryDigest=WorkerRuntimeClasspath.schemaRegistryDigestIfPresent(this.workerLibs);this.processLauncher=processLauncher;this.clock=java.util.Objects.requireNonNull(clock);this.store=new JobStore(config);this.loadProgressPersistence=loadProgressPersistence==null?this.store::updateLoadProgress:loadProgressPersistence;
        this.loadSlots=new Semaphore(config.maxConcurrentLoad,true);this.admissionSlots=new Semaphore(config.maxConcurrent+config.queuedLimit,true);
        sourceOperationTransferBudget=new att.server.api.internal.WorkerInspectionArtifact.TransferBudget(
                config.inspection.maxConcurrent+config.inspection.queuedLimit,
                att.server.api.internal.WorkerInspectionArtifact.DEFAULT_MAX_IN_FLIGHT_BYTES);
        sourcePublicationBarrier=new SourcePublicationBarrier();
        sourceFileTransaction=new SourceFileTransaction(config.dataDir,sourcePublicationBarrier);
        Map<String,Path> sourceRecoveryRoots=new LinkedHashMap<String,Path>();
        for(Map.Entry<String,Path> entry:config.packages.entrySet())
            sourceRecoveryRoots.put(SourceRevisionDomains.PACKAGE_SOURCE+":"+entry.getKey(),entry.getValue().toRealPath());
        Path centralRoot=ServerConfig.runtimeConfigRoot(config.runtimeConfigPath).toRealPath();
        sourceRecoveryRoots.put(SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG+":"+SourceRevisionDomains.CENTRAL_SCOPE_ID,centralRoot);
        // registerRoot creates the initial baseline only when this source has never had a store;
        // subsequent live reads observe divergence without importing it or moving that pointer.
        sourceFileTransaction.registerRoot(SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG,
                SourceRevisionDomains.CENTRAL_SCOPE_ID,centralRoot,config.runtimeConfigPath);
        sourceFileTransaction.recover(sourceRecoveryRoots,store::persistSourcePublicationAudit,false,
                config.managedSourceDispatch.enabled?Set.copyOf(config.managedSourceDispatch.packageIds):Set.of());
        for(Map.Entry<String,Path> entry:config.packages.entrySet()) {
            // Recovery runs first. Inspect existing stores normally, including malformed
            // entries. A fresh managed Package only needs its registry and live root.
            if(config.managedSourceDispatch.allows(entry.getKey())
                    &&sourceFileTransaction.packageStoreAbsent(entry.getKey(),entry.getValue()))continue;
            sourceFileTransaction.registerRoot(SourceRevisionDomains.PACKAGE_SOURCE,entry.getKey(),entry.getValue());
            // Startup validates the retained legacy pointer without importing a live mirror edit.
            // Live inspection reads the configured root; legacy admission still pins on demand.
            Path snapshot=sourceFileTransaction.activeRevisionRoot(
                    SourceRevisionDomains.PACKAGE_SOURCE,entry.getKey(),entry.getValue());
            if(!sourceFileTransaction.configuredSourceMatchesActive(
                    SourceRevisionDomains.PACKAGE_SOURCE,entry.getKey(),entry.getValue()))
                java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning(
                        "ATT live-source migration conflict: registered Package differs from its legacy active source; "
                                +"reconcile before execution cutover (packageId="+entry.getKey()+")");
            observedSourceRevisionIds.put(sourceRevisionKey(SourceRevisionDomains.PACKAGE_SOURCE,entry.getKey()),
                    immutableSourceRevisionId(SourceRevisionDomains.PACKAGE_SOURCE,entry.getKey(),entry.getValue(),snapshot));
        }
        Path centralSnapshot=sourceFileTransaction.activeRevisionRoot(SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG,
                SourceRevisionDomains.CENTRAL_SCOPE_ID,centralRoot);
        observedSourceRevisionIds.put(sourceRevisionKey(SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG,SourceRevisionDomains.CENTRAL_SCOPE_ID),
                immutableSourceRevisionId(SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG,SourceRevisionDomains.CENTRAL_SCOPE_ID,centralRoot,centralSnapshot));
        try {
            this.sutMetrics=new SutMetricsService(config.dataDir,runtimeConfigSnapshotPath(centralRoot,centralSnapshot),
                    centralSnapshot,secretResolver,this::sutMetricsManifestPublished);
        } catch(Exception failed) { store.close();throw failed; }
        this.sutMetrics.setBusinessCallExecutor(this::openBusinessCallSession);
        try{this.auth=new AuthService(config,store);}catch(Exception failed){sutMetrics.close();store.close();throw failed;}
        jobSourceClosures=new JobSourceClosureStore(config.dataDir);
        ManagedSourcePromotionStore openedSources=null;
        String unavailableSources=null;
        if(!managedSourceStorageAllowed(config.dataDir,managedStorageSupported)) {
            unavailableSources="Managed-source storage is unavailable on this filesystem; legacy Jobs continue and managed Jobs stay undispatched.";
            java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning(unavailableSources);
        } else try {
            openedSources=new ManagedSourcePromotionStore(config.dataDir.resolve("managed-sources"));
        } catch(Exception failed) {
            unavailableSources="Managed-source storage could not be opened; legacy Jobs continue and managed Jobs stay undispatched.";
            java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).log(java.util.logging.Level.WARNING,unavailableSources,failed);
        }
        managedSources=openedSources;
        managedSourceUnavailable=unavailableSources;
        sourcePublicationLifecycle=new SourcePublicationLifecycle(this::invalidateSourceScope);
        packageRegistry=new PackageRegistry(config,clock,
                java.time.Duration.ofMillis(PackageRegistry.DEBOUNCE_MILLIS),
                java.time.Duration.ofMillis(PackageRegistry.MAX_OBSERVATION_MILLIS),
                mutation->{admissionLifecycle.writeLock().lock();try{mutation.run();}finally{admissionLifecycle.writeLock().unlock();}},
                (previous,next)->invalidateRegistryBoundState());

        configActivationCoordinator=ConfigActivationCoordinator.fileBacked(new ConfigActivationCoordinator.RuntimeGuard() {
            @Override public boolean available() {
                return packageRegistry!=null&&sourceFileTransaction!=null
                        &&Files.isDirectory(centralRoot,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        &&!Files.isSymbolicLink(centralRoot);
            }

            @Override public att.server.api.source.SourceManagementContracts.ActivationStatus status(String scopeId) {
                if(!SourceRevisionDomains.CENTRAL_SCOPE_ID.equals(scopeId)||!available())return null;
                try {
                    Path activeRoot=centralSourceRoot();
                    String activeRevision=CentralSourceRevision.calculate(activeRoot,workerSchemaRegistryDigest);
                    var activeIdentity=att.server.api.source.SourceManagementContracts.RevisionIdentity.of(
                            att.server.api.source.SourceManagementContracts.RevisionKind.CONFIG_SOURCE,scopeId,activeRevision);
                    if(!sourceFileTransaction.configuredSourceMatchesActive(
                            SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG,SourceRevisionDomains.CENTRAL_SCOPE_ID,centralRoot))
                        return new att.server.api.source.SourceManagementContracts.ActivationStatus(scopeId,activeIdentity,activeIdentity,
                                att.server.api.source.SourceManagementContracts.ActivationState.FAILED,
                                "ATT-CONFIG-EXTERNAL-SOURCE-DRIFT");
                    return new att.server.api.source.SourceManagementContracts.ActivationStatus(scopeId,activeIdentity,activeIdentity,
                            att.server.api.source.SourceManagementContracts.ActivationState.ACTIVE,null);
                } catch(Exception unavailable) { return null; }
            }
        },config.dataDir.resolve("config-activation-status.json"));
        try {
            Path activeConfigRoot=centralSourceRoot();
            String initialRevision=CentralSourceRevision.calculate(activeConfigRoot,workerSchemaRegistryDigest);
            configActivationCoordinator.seed(SourceRevisionDomains.CENTRAL_SCOPE_ID,
                    att.server.api.source.SourceManagementContracts.RevisionIdentity.of(
                            att.server.api.source.SourceManagementContracts.RevisionKind.CONFIG_SOURCE,
                            SourceRevisionDomains.CENTRAL_SCOPE_ID,initialRevision));
        } catch(Exception unavailable) {
            // Runtime Config admission remains blocked when the active source identity is unavailable.
        }
        cursorRandom.nextBytes(cursorKey);
        java.util.concurrent.BlockingQueue<Runnable> queue=config.queuedLimit==0?new SynchronousQueue<>():new ArrayBlockingQueue<>(config.queuedLimit);
        workers=new ThreadPoolExecutor(config.maxConcurrent,config.maxConcurrent,0,TimeUnit.MILLISECONDS,queue,r->{Thread t=new Thread(r,"att-server-worker");t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy());
        streams=new ThreadPoolExecutor(0,MAX_STREAM_OBSERVERS,30,TimeUnit.SECONDS,new SynchronousQueue<>(),r->{Thread t=new Thread(r,"att-server-sse");t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy());
        artifactWriters=new ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(Math.max(1,config.queuedLimit+config.maxConcurrent)),r->{Thread t=new Thread(r,"att-server-artifact-writer");t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy());
        loadReportV2Writers=new ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(Math.max(1,Math.min(32,config.maxConcurrent))),
                r->{Thread t=new Thread(r,"att-server-load-report-v2-writer");t.setDaemon(true);return t;},
                new ThreadPoolExecutor.AbortPolicy());
        for(String id:List.copyOf(requestedLoadReportV2Jobs))scheduleLoadReportV2(id);
        inspectionTaskSlots=new Semaphore(config.inspection.maxConcurrent+config.inspection.queuedLimit,true);
        java.util.concurrent.BlockingQueue<Runnable> inspectionQueue=new PriorityBlockingQueue<>();
        inspectors=new ThreadPoolExecutor(config.inspection.maxConcurrent,config.inspection.maxConcurrent,0,TimeUnit.MILLISECONDS,inspectionQueue,r->{Thread t=new Thread(r,"att-server-inspector");t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy());
        for(int i=0;i<config.inspection.maxConcurrent;i++)inspectionWorkerPool.add(new InspectionWorker());
        retention=java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"att-server-retention");t.setDaemon(true);return t;});
        artifactMaintenance=java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"att-server-artifact-maintenance");t.setDaemon(true);return t;});
        targetIndexMaintenance=java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"att-server-target-index");t.setDaemon(true);return t;});
        inspectionWatchdogs=java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"att-server-inspector-watchdog");t.setDaemon(true);return t;});
        inspectionWarmup=config.inspection.enabled&&config.inspection.warmup.enabled()
                ?java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"att-server-inspector-warmup");t.setDaemon(true);return t;}):null;
        int validationThreads=Math.min(config.inspection.maxConcurrent,config.validationRecords.maxRecords);
        int validationQueueCapacity=config.validationRecords.enabled&&config.inspection.enabled
                ?Math.min(config.inspection.queuedLimit,Math.max(0,config.validationRecords.maxRecords-validationThreads)):0;
        validationAdmissionSlots=new Semaphore(Math.max(1,validationThreads+validationQueueCapacity),true);
        java.util.concurrent.BlockingQueue<Runnable> validationQueue=validationQueueCapacity==0
                ?new SynchronousQueue<>():new ArrayBlockingQueue<>(validationQueueCapacity);
        validationExecutor=new ThreadPoolExecutor(validationThreads,validationThreads,0,TimeUnit.MILLISECONDS,validationQueue,
                r->{Thread t=new Thread(r,"att-server-validation");t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy());
        try {
        store.interruptActiveValidationRecords(clock.instant());
        recover();reconcileDeletingJobsSafely();cleanupExpiredJobsSafely();recoverArtifactArchivesSafely();recoverLoadReportV2Safely();
        cleanupSourceHistorySafely();retention.scheduleWithFixedDelay(this::cleanupExpiredJobsSafely,1,1,TimeUnit.HOURS);
        retention.scheduleWithFixedDelay(this::cleanupSourceHistorySafely,1,1,TimeUnit.HOURS);
        if(config.jobStorage.enabled){if(!skipInitialStorageSweep)cleanupJobStorageSafely();retention.scheduleWithFixedDelay(this::cleanupJobStorageSafely,config.jobStorage.cleanupIntervalMinutes,config.jobStorage.cleanupIntervalMinutes,TimeUnit.MINUTES);}
        artifactMaintenance.scheduleWithFixedDelay(this::recoverArtifactArchivesSafely,5,5,TimeUnit.MINUTES);
        artifactMaintenance.scheduleWithFixedDelay(this::reconcileManagedSourceCleanupSafely,1,5,TimeUnit.MINUTES);
        artifactMaintenance.scheduleWithFixedDelay(this::recoverLoadReportV2Safely,5,5,TimeUnit.MINUTES);
        artifactMaintenance.scheduleWithFixedDelay(this::reconcileWorkerReleases,1,1,TimeUnit.SECONDS);
        retention.scheduleWithFixedDelay(this::expireDraftsSafely,1,1,TimeUnit.MINUTES);
        retention.scheduleWithFixedDelay(this::cleanupValidationRecordsSafely,1,1,TimeUnit.HOURS);
        retention.scheduleWithFixedDelay(this::cleanupRequestedDeletionsSafely,5,5,TimeUnit.SECONDS);
        targetIndexMaintenance.scheduleWithFixedDelay(()->{
            if(closing)return;
            try {if(store.backfillSearchTargetsBatch()==0)targetIndexMaintenance.shutdown();}
            catch(InterruptedException stopped){Thread.currentThread().interrupt();}
            catch(Exception failed){if(!closing)java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).log(java.util.logging.Level.WARNING,"Historical target indexing will retry",failed);}
        },100,100,TimeUnit.MILLISECONDS);
        if(config.scheduling.enabled) {
            store.recoverScheduleExecutions();
            if(!config.authenticationRequired&&config.authorization.allowAnonymousOperations)java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning("ATT operations are enabled without authentication; anonymous clients share operational access");
            loadScheduleScheduler=new LoadScheduleScheduler(config.scheduling,store,this::submitScheduledJob,clock);
            loadScheduleScheduler.start();
        } else loadScheduleScheduler=null;
        executionWorkers=new ExecutionWorkerPool(config,id->workerBuilder(true,id),this::startWorkerProcess,
                ()->ExecutionWorkerPool.fingerprint(this.workerLibs,config.workerLibraryDirs),workerSchemaRegistryDigest,this::executionPackageRoot);
        packageRegistry.start();
        if(inspectionWarmup!=null)inspectionWarmup.scheduleWithFixedDelay(this::warmInspectionSafely,250,250,TimeUnit.MILLISECONDS);
        if(config.inspection.enabled&&!config.inspection.redactionEnabled)java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning("Inspection masking is disabled; ordinary package values are visible to authorized callers, while classified secrets remain protected");
        if(!config.security.checkCrossOrigin)java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning("server.security.checkCrossOrigin is disabled; configure trusted proxy origin handling and retain local-auth CSRF protection");
        } catch(Exception failed) {close();throw failed;}
    }
    private void recover() throws Exception {
        if(managedSources!=null)try{
            java.util.List<ManagedSourcePromotionStore.StartupRecovery> recovered=managedSources.reconcileStartup(new ManagedSourceStartupOwnership(store));
            lastManagedSourceRecovery=java.util.List.copyOf(recovered);
            for(ManagedSourcePromotionStore.StartupRecovery entry:recovered) {
                if(entry.diagnostic()!=null&&entry.diagnostic().contains("reconciled without dispatch"))continue;
                java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning(
                        "Managed-source recovery job="+(entry.jobId()==null?"unknown":entry.jobId())
                                +" handle="+entry.handle()+" state="+(entry.state()==null?"UNKNOWN":entry.state())
                                +" "+entry.diagnostic());
            }
        } catch(Exception failed){java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).log(java.util.logging.Level.WARNING,"Managed-source startup recovery did not finish; stale Jobs will still be interrupted and not rerun",failed);}
        for(Map<String,Object> stale:store.staleWorkers()) {
            try {
                long pid=((Number)stale.get("pid")).longValue();ProcessHandle.of(pid).ifPresent(handle->{
                    String expected=(String)stale.get("start");String actual=handle.info().startInstant().map(Instant::toString).orElse("");
                    String command=handle.info().commandLine().orElse("");
                    if(expected!=null&&expected.equals(actual)&&command.contains("att.worker.WorkerMain"))handle.destroyForcibly();
                });
            } catch(Exception ignored) { }
        }
        for(String id:store.staleJobIds()) {
            Map<String,Object> row=store.get(id);
            String mode=executionMode(row==null?null:String.valueOf(row.get("command")));
            store.interruptStale(id);
            Path journal=config.dataDir.resolve("jobs").resolve(id).resolve("events.jsonl");
            JobEvents events=new JobEvents(journal,config.maxEventsPerJob,config.maxEventJournalBytes,
                    config.maxEventJournalMemoryBytes,eventCompactions,eventNotifications,this::recordCompactionFailure);
            String summary="Job was interrupted by Server restart and was not rerun";
            events.append("diagnostic",Map.of("code","ATT-SERVER-INTERRUPTED","summary",summary,"console",publishConsole(att.console.ExecutionConsoleFormatter.diagnostic(mode,"ATT-SERVER-INTERRUPTED",summary))));
            events.append("result",Map.of("jobId",id,"status","ERROR","console",publishConsole(att.console.ExecutionConsoleFormatter.lifecycle(mode,id,"ERROR",null))));
        }
        for(String id:sutMetrics.pendingCollectionJobIds()) {
            Map<String,Object> row=store.get(id);
            if(row==null||!"load".equals(row.get("command"))
                    ||!Set.of("PASS","FAIL","ERROR","INVALID","CANCELLED").contains(row.get("status")))continue;
            Instant[] window=loadExecutionWindow(row);
            sutMetrics.jobFinished(id,window[0],window[1],loadExecutionPhaseWindows(row));
        }
    }
    /** Capture only validator-approved data; never serialize WorkerRequest or inspection previews. */
    private JobExecutionSpec captureExecutionSpec(String command,JsonNode input,String principal,String scheduleOccurrenceId) throws Exception {
        if(!config.inspection.enabled||!List.of("run","debug","load").contains(command))return null;
        if(input.path("dryRun").asBoolean(false))throw new IllegalArgumentException("Validation-only execution cannot be replayed as a runnable job");
        if(input.path("rerunFailed").asBoolean(false)||input.hasNonNull("overrides")&&input.path("overrides").size()>0)
            throw new IllegalArgumentException("Legacy history selectors or raw overrides require a validated draft before safe retention");
        String packageId=required(input,"packageId");Path root=executionPackageRoot(packageId);
        String environment=optionalText(input,"environment");
        ObjectNode definition=JSON.createObjectNode();definition.put("executionType",Job.executionType(command));definition.put("packageId",packageId);
        if(input.has("environment"))definition.set("environment",input.get("environment").deepCopy());
        String revision;
        if("load".equals(command)) {
            LoadSchedule source=new LoadSchedule();source.packageId=packageId;source.environment=environment;
            source.scenario=input.path("scenario").isTextual()?safeRelative(input.path("scenario").asText(),"scenario"):null;
            if(input.has("inlineLoadScenario"))source.inlineScenario=JSON.convertValue(input.get("inlineLoadScenario"),Map.class);
            if(input.has("load"))source.load=JSON.convertValue(input.get("load"),Map.class);
            ValidatedScheduledScenario validated=validateScheduleScenario(root,source);
            if(validated.containsSensitiveValues)throw new IllegalArgumentException("Sensitive execution inputs require secure re-entry");
            definition.set("scenario",JSON.valueToTree(validated.scenario));revision=validated.revisionDigest;
        } else {
            definition.put("schemaVersion",RunDefinition.VERSION);
            ObjectNode options=definition.putObject("options");options.put("debug","debug".equals(command)||input.path("diagnosticMode").asBoolean(false));
            if(input.has("target")) {
                ObjectNode debug=JSON.createObjectNode();debug.put("packageId",packageId);
                if(environment!=null)debug.put("environment",environment);
                debug.set("target",input.get("target"));
                JsonNode submitted=input.get("inlineDebugInput");
                // Prefer the original validated override, preserving omission, null and expressions.
                for(RunDraft draft:runDrafts.values())if(draft.workerInput.equals(input)&&draft.resourceDebugDraft!=null)submitted=JSON.valueToTree(draft.resourceDebugDraft.scheduleInput);
                for(DebugDraft draft:debugDrafts.values())if(draft.revisionDigest.equals(input.path("expectedRevisionDigest").asText())&&draft.resourceId.equals(input.path("draftResourceId").asText())&&draft.principal.equals(principal))submitted=JSON.valueToTree(draft.scheduleInput);
                if(submitted==null)throw new IllegalArgumentException("Source inputs were not retained");
                debug.set("input",submitted);DebugDraft validated=buildDebugDraft(debug,principal);
                if(validated.containsSensitiveValues)throw new IllegalArgumentException("Sensitive execution inputs require secure re-entry");
                definition.set("target",input.get("target").deepCopy());definition.set("input",JSON.valueToTree(validated.scheduleInput));revision=validated.revisionDigest;
            } else {
                WorkerRequest request=applyWorkerPolicy(JSON.treeToValue(input,WorkerRequest.class));
                request.protocolVersion="att-worker/v1";request.command="inspect";request.packageRoot=root.toString();request.config=workerConfigPath().toString();
                request.jobId="I"+UUID.randomUUID().toString().replace("-","");request.inspectionAction="run-input";
                ObjectNode policy=JSON.createObjectNode();applyInspectionPolicy(policy,packageId);JSON.readerForUpdating(request).readValue(policy);
                Map<String,Object> inspected=executeInspection(root,request);
                Object selected=inspected.get("selectedCaseIds");if(!(selected instanceof List<?> ids)||ids.isEmpty())throw new IllegalArgumentException("Exact case selection is unavailable");
                ObjectNode selection=definition.putObject("selection");selection.set("caseIds",JSON.valueToTree(selected));
                for(String field:List.of("suites","suiteDirectory"))if(input.has(field))selection.set(field,input.get(field).deepCopy());
                if(input.has("failFast"))options.set("failFast",input.get("failFast").deepCopy());
                revision=String.valueOf(inspected.get("revisionDigest"));
            }
        }
        if(input.hasNonNull("expectedRevisionDigest")&&!input.path("expectedRevisionDigest").asText().equals(revision))throw new StaleDraftException();
        String sourcePath=input.path("scenario").isTextual()?input.path("scenario").asText():null;
        if(sourcePath==null&&scheduleOccurrenceId!=null&&"load".equals(command)) {
            Map<String,Object> occurrence=store.scheduleExecution(scheduleOccurrenceId);
            LoadSchedule source=occurrence==null?null:store.schedule(String.valueOf(occurrence.get("scheduleId")));
            if(source!=null) {
                sourcePath=source.scenario;
                if(sourcePath==null&&source.sourceJobId!=null) {
                    Map<String,String> parent=store.executionSpec(source.sourceJobId);
                    if(parent!=null&&parent.get("spec")!=null)sourcePath=JobExecutionSpec.parse(parent.get("spec")).value.path("sourcePath").asText(null);
                }
            }
        }
        JobExecutionSpec retained=new JobExecutionSpec(definition,revision,sourcePath).withConfiguration(
                input.path("configurationProvenance").isObject()
                        ?configurationRevision(JSON.convertValue(input.get("configurationProvenance"),Map.class),revision):null);
        if(input.path("nativeSuiteRetry").isObject()) {
            Map<String,Object> retry=JSON.convertValue(input.get("nativeSuiteRetry"),Map.class);
            retained=retained.withNativeSuiteRetry(retry);
        }
        return retained;
    }

    /** Builds the retained snapshot from a server-validated draft without re-running its inspection Worker. */
    private JobExecutionSpec capturePrevalidatedExecutionSpec(String command,JsonNode input,String scheduleOccurrenceId) throws Exception {
        if(!config.inspection.enabled||!List.of("run","debug","load").contains(command))return null;
        String revision=input.path("expectedRevisionDigest").asText("");
        if(!revision.matches("[a-f0-9]{64}"))throw new IllegalArgumentException("Validated execution revision is unavailable");
        String packageId=required(input,"packageId");
        ObjectNode definition=JSON.createObjectNode();definition.put("executionType",Job.executionType(command));definition.put("packageId",packageId);
        if(input.has("environment"))definition.set("environment",input.get("environment").deepCopy());
        String sourcePath=input.path("scenario").isTextual()?safeRelative(input.path("scenario").asText(),"scenario"):null;
        if("load".equals(command)) {
            JsonNode scenario=input.get("inlineLoadScenario");
            if(scenario==null||!scenario.isObject())throw new IllegalArgumentException("Validated Load scenario is unavailable");
            definition.set("scenario",scenario.deepCopy());
        } else {
            boolean nativeCase=input.path("nativeCaseDefinitionId").isTextual();
            boolean nativeSuite=input.path("nativeSuiteDefinitionIds").isArray();
            definition.put("schemaVersion",nativeCase||nativeSuite?RunDefinition.NATIVE_CASE_VERSION:RunDefinition.VERSION);
            ObjectNode options=definition.putObject("options");options.put("debug","debug".equals(command)||input.path("diagnosticMode").asBoolean(false));
            if(nativeCase) {
                ObjectNode target=definition.putObject("target");target.put("type","nativeCase");
                target.put("definitionId",input.path("nativeCaseDefinitionId").asText());
                ObjectNode selection=target.putObject("selection");selection.set("resolvedCaseIds",input.path("nativeResolvedCaseIds").deepCopy());
                if(input.has("failFast"))options.set("failFast",input.get("failFast").deepCopy());
                if(input.has("runId"))options.set("runId",input.get("runId").deepCopy());
            } else if(nativeSuite) {
                ObjectNode target=definition.putObject("target");target.put("type","nativeSuite");
                target.set("definitionIds",input.path("nativeSuiteDefinitionIds").deepCopy());
                ObjectNode selection=target.putObject("selection");
                selection.set("qualifiedCaseIds",input.path("nativeSuiteQualifiedCaseIds").deepCopy());
                if(input.has("failFast"))options.set("failFast",input.get("failFast").deepCopy());
                if(input.has("runId"))options.set("runId",input.get("runId").deepCopy());
            } else if(input.path("target").isObject()) {
                JsonNode debugInput=input.get("inlineDebugInput");
                if(debugInput==null||!debugInput.isObject())throw new IllegalArgumentException("Validated resource input is unavailable");
                definition.set("target",input.get("target").deepCopy());definition.set("input",debugInput.deepCopy());
            } else {
                definition=frozenCaseDefinition(input,packageId,options.path("debug").asBoolean());
            }
            RunDefinition.parseRetained(definition);
        }
        if(sourcePath==null&&scheduleOccurrenceId!=null&&"load".equals(command)) {
            Map<String,Object> occurrence=store.scheduleExecution(scheduleOccurrenceId);
            LoadSchedule source=occurrence==null?null:store.schedule(String.valueOf(occurrence.get("scheduleId")));
            if(source!=null) {
                sourcePath=source.scenario;
                if(sourcePath==null&&source.sourceJobId!=null) {
                    Map<String,String> parent=store.executionSpec(source.sourceJobId);
                    if(parent!=null&&parent.get("spec")!=null)sourcePath=JobExecutionSpec.parse(parent.get("spec")).value.path("sourcePath").asText(null);
                }
            }
        }
        JobExecutionSpec retained=new JobExecutionSpec(definition,revision,sourcePath).withConfiguration(
                input.path("configurationProvenance").isObject()
                        ?configurationRevision(JSON.convertValue(input.get("configurationProvenance"),Map.class),revision):null);
        if(input.path("nativeSuiteRetry").isObject())
            retained=retained.withNativeSuiteRetry(JSON.convertValue(input.get("nativeSuiteRetry"),Map.class));
        return retained;
    }

    private void verifyStrictReplayRevision(String packageId,String environment,String revision) throws Exception {
        try {verifyPackageRevision(packageId,environment,revision);}
        catch(StaleCursorException stale){throw new JobConflictException("ATT-SERVER-REPLAY-REVISION-CONFLICT","The original Package revision is unavailable. Strict replay is blocked; review with the current Package or restore the original source separately.");}
    }

    private boolean liveReplayBuildIdentityAvailable() {
        return ServerBuildInfo.GIT_COMMIT!=null&&!ServerBuildInfo.GIT_COMMIT.isBlank()
                &&!"unknown".equalsIgnoreCase(ServerBuildInfo.GIT_COMMIT.trim())
                &&workerSchemaRegistryDigest!=null&&workerSchemaRegistryDigest.matches("[a-f0-9]{64}");
    }

    Map<String,Object> captureAcceptedSourceProvenance(String packageId,String environment,JsonNode definition,
            List<String> packagePaths,List<String> configPaths,String principal,PackageRegistry.Snapshot registry,
            JobSourceClosureStore.SourceSnapshot accepted) {
        if(!liveReplayBuildIdentityAvailable()||packageId==null||definition==null||packagePaths==null||configPaths==null
                ||packagePaths.isEmpty()||configPaths.isEmpty()||registry==null||accepted==null)return null;
        try {
            Path registeredPackage=registry.packages.get(packageId);
            if(registeredPackage==null)return null;
            ResolvedLiveSourceContext context=resolveLiveSourceContext(registry,packageId,environment);
            return LiveSourceReplayProvenance.fromAcceptedCapture(context,definition,principal,accepted,
                    packagePaths,configPaths,clock,packageRootIdentity(registeredPackage)).view();
        } catch(Exception unavailable) {
            logSubmissionFailure(null,"accepted-source.provenance",unavailable);
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String,Object> replayDraftApproval(String draftId) {
        if(draftId==null)return null;
        RunDraft run=runDrafts.get(draftId);
        if(run!=null)return run.liveSourceApproval;
        DebugDraft debug=debugDrafts.get(draftId);
        if(debug!=null)return debug.liveSourceApproval;
        QuickLoadDraft quick=quickLoadDrafts.get(draftId);
        if(quick!=null)return quick.liveSourceApproval;
        AdvancedLoadDraftState load=advancedLoadDrafts.get(draftId);
        if(load!=null)return load.liveSourceApproval;
        CatalogLoadDraftState catalog=catalogLoadDrafts.get(draftId);
        return catalog==null?null:catalog.liveSourceApproval;
    }

    @SuppressWarnings("unchecked")
    private LiveSourceIdentity.ValidatedExecutionIdentity identityFromApproval(Map<String,Object> approval) {
        if(approval==null||!"validated".equals(approval.get("status"))||!(approval.get("identity") instanceof Map<?,?> raw))
            return null;
        Map<String,Object> identity=(Map<String,Object>)raw;
        try {
            return new LiveSourceIdentity.ValidatedExecutionIdentity(
                    String.valueOf(identity.get("sourceDigest")),String.valueOf(identity.get("executionFingerprint")),
                    String.valueOf(identity.get("definitionDigest")),String.valueOf(identity.get("packageId")),
                    String.valueOf(identity.get("packageRegistryRevision")),
                    identity.get("packageRegistryGeneration") instanceof Number generation?generation.longValue():-1,
                    String.valueOf(identity.get("globalConfigPath")),String.valueOf(identity.get("environment")),
                    String.valueOf(identity.get("serverVersion")),String.valueOf(identity.get("serverCommit")),
                    String.valueOf(identity.get("workerSchemaRegistryDigest")),
                    identity.get("packageLogicalPaths") instanceof List<?> packages?(List<String>)packages:List.of(),
                    identity.get("configLogicalPaths") instanceof List<?> configs?(List<String>)configs:List.of(),
                    String.valueOf(identity.get("principal")),Instant.parse(String.valueOf(identity.get("expiresAt"))));
        } catch(RuntimeException invalid) { return null; }
    }

    private void requireReplayRegistration(LiveSourceReplayProvenance recorded,String packageId) throws Exception {
        Path configured=packageRegistry.snapshot().packages.get(packageId);
        if(configured==null||!recorded.sameRegistration(packageRootIdentity(configured)))
            throw new JobConflictException("ATT-SERVER-REPLAY-REGISTRATION-CHANGED",
                    "The original Package registration is no longer the trusted registration. Strict replay is blocked; restore the original registration or choose the current Package explicitly.");
    }

    private void enforceLiveReplayPolicy(String sourcePolicy,JobExecutionSpec spec,String draftId,String packageId,
            JsonNode definition,String principal) throws Exception {
        LiveSourceReplayProvenance recorded=spec.liveSourceProvenance();
        if(recorded==null)return;
        if("strict".equals(sourcePolicy))requireReplayRegistration(recorded,packageId);
        LiveSourceIdentity.ValidatedExecutionIdentity fresh=identityFromApproval(replayDraftApproval(draftId));
        if(fresh==null)fresh=freshRecordedPathIdentity(packageId,optionalText(definition,"environment"),definition,principal,recorded);
        else try {
            // The draft approval hashes its Worker-shaped definition. Replay equivalence uses the
            // retained execution definition, which is the same canonical document stored on the Job.
            String definitionDigest=LiveSourceIdentity.definitionDigest(definition);
            fresh=new LiveSourceIdentity.ValidatedExecutionIdentity(fresh.sourceDigest(),fresh.executionFingerprint(),
                    definitionDigest,fresh.packageId(),fresh.packageRegistryRevision(),fresh.packageRegistryGeneration(),
                    fresh.globalConfigPath(),fresh.environment(),fresh.serverVersion(),fresh.serverCommit(),
                    fresh.workerSchemaRegistryDigest(),fresh.packageLogicalPaths(),fresh.configLogicalPaths(),
                    fresh.principal(),fresh.expiresAt());
        } catch(Exception invalid) { fresh=null; }
        LiveSourceReplayPolicy.Decision decision="strict".equals(sourcePolicy)
                ?LiveSourceReplayPolicy.strictMatch(recorded.recordedIdentity(),fresh,clock.instant())
                :LiveSourceReplayPolicy.acceptExplicitLatest(fresh,clock.instant());
        if(decision==LiveSourceReplayPolicy.Decision.UNAVAILABLE)
            throw new JobConflictException("ATT-SERVER-REPLAY-IDENTITY-UNAVAILABLE",
                    "Current live-source identity is unavailable. Strict replay does not fall back to the current Package.");
        if("strict".equals(sourcePolicy)&&decision!=LiveSourceReplayPolicy.Decision.SOURCE_DEFINITION_MATCH)
            throw new JobConflictException("ATT-SERVER-REPLAY-REVISION-CONFLICT",
                    "The current live source or execution definition no longer matches the recorded identity. Strict replay is blocked; restore the original source or choose the current Package explicitly.");
        if("current".equals(sourcePolicy)&&decision!=LiveSourceReplayPolicy.Decision.LATEST_REVALIDATED)
            throw new JobConflictException("ATT-SERVER-REPLAY-DRAFT-STALE",
                    "The current Package must be validated again before an explicit current replay.");
    }

    private JsonNode scheduleExecutionDefinition(LoadSchedule schedule) {
        if(schedule.runInput!=null) {
            ObjectNode definition=JSON.valueToTree(schedule.runInput);
            if(!definition.has("executionType"))definition.put("executionType","debug".equals(schedule.effectiveJobType())?"run":schedule.effectiveJobType());
            return definition;
        }
        return loadExecutionDefinition(schedule.packageId,schedule.environment,schedule.inlineScenario);
    }

    private LiveSourceIdentity.ValidatedExecutionIdentity freshScheduleIdentity(LoadSchedule schedule,
            LiveSourceReplayProvenance recorded,String principal) throws Exception {
        return freshRecordedPathIdentity(schedule.packageId,schedule.environment,scheduleExecutionDefinition(schedule),principal,recorded);
    }

    private LiveSourceIdentity.ValidatedExecutionIdentity freshRecordedPathIdentity(String packageId,String environment,
            JsonNode definition,String principal,LiveSourceReplayProvenance recorded) {
        try {
            ResolvedLiveSourceContext context=resolveLiveSourceContext(packageId,environment);
            String digest=LiveSourceIdentity.sourceDigest(context,recorded.packageLogicalPaths,recorded.configLogicalPaths);
            return LiveSourceIdentity.bind(context,principal,definition,clock.instant().plusSeconds(60),
                    recorded.packageLogicalPaths,recorded.configLogicalPaths,digest,digest);
        } catch(Exception unavailable) { return null; }
    }

    private void enforceScheduleLivePolicy(LoadSchedule original,LoadSchedule execution,String principal,boolean latestRevalidated) throws Exception {
        LiveSourceReplayProvenance recorded=LiveSourceReplayProvenance.parse(original.liveSourceProvenance);
        if(recorded==null)return;
        if(!latestRevalidated) {
            Path configured=packageRegistry.snapshot().packages.get(original.packageId);
            if(configured==null||!recorded.sameRegistration(packageRootIdentity(configured)))
                throw new IllegalArgumentException("Schedule package registration changed; review a replacement schedule");
        }
        LiveSourceIdentity.ValidatedExecutionIdentity fresh;
        try { fresh=freshScheduleIdentity(latestRevalidated?execution:original,recorded,principal); }
        catch(Exception unavailable) {
            throw new ScheduleSourceChangedException(original.expectedRevisionDigest,original.expectedRevisionDigest,
                    effectivePackageChangePolicy(original));
        }
        LiveSourceReplayPolicy.Decision decision=latestRevalidated
                ?LiveSourceReplayPolicy.acceptExplicitLatest(fresh,clock.instant())
                :LiveSourceReplayPolicy.strictMatch(recorded.recordedIdentity(),fresh,clock.instant());
        if(decision==LiveSourceReplayPolicy.Decision.UNAVAILABLE||(!latestRevalidated&&decision!=LiveSourceReplayPolicy.Decision.SOURCE_DEFINITION_MATCH)
                ||(latestRevalidated&&decision!=LiveSourceReplayPolicy.Decision.LATEST_REVALIDATED))
            throw new ScheduleSourceChangedException(original.expectedRevisionDigest,fresh==null?original.expectedRevisionDigest:fresh.sourceDigest(),
                    effectivePackageChangePolicy(original));
    }

    private final Object replayLock=new Object();
    private final Map<String,ReplayReview> replayReviews=new java.util.concurrent.ConcurrentHashMap<>();
    private record InvalidatedReplayIntent(String source,String principal,String sourcePolicy,String code,Instant expiresAt) {}
    private final Map<String,InvalidatedReplayIntent> invalidatedReplayIntents=new java.util.concurrent.ConcurrentHashMap<>();
    private record ReplayReview(String source,String principal,String draftId,String packageId,String executionType,String sourcePolicy,
                                String originalRevision,String selectedRevision,String configurationDigest,
                                String sourcePath,ObjectNode originalDefinition,ObjectNode definition,Map<String,Object> originalConfiguration,
                                Map<String,Object> configuration,String validationCode,List<Map<String,Object>> diagnostics,
                                Instant expiresAt) {}

    private Map<String,String> ownedExecutionSpec(String id,String principal) throws Exception {
        if(principal==null||principal.isBlank()||RequestIdentity.ANONYMOUS.equals(principal))throw new NotFoundException();
        requireLocalOperator(principal);requireJobOwner(id,principal);
        Map<String,String> record=store.executionSpec(id);if(record==null)throw new NotFoundException();
        return record;
    }
    Map<String,Object> jobReplay(String id,String principal) throws Exception {
        Map<String,String> record=ownedExecutionSpec(id,principal);Map<String,Object> view=new LinkedHashMap<>();
        view.put("jobId",id);view.put("available",record.get("spec")!=null);
        if(record.get("spec")==null)view.put("reason",record.get("reason")==null?"Rerun unavailable for this historical job. Configure a new run from the current package.":record.get("reason"));
        else {
            JobExecutionSpec spec=JobExecutionSpec.parse(record.get("spec"));
            if(spec.configuration()!=null)view.put("configuration",spec.configuration());
            view.put("definition",spec.definition());view.put("revisionPolicy","reject-package-changes");view.put("revision",spec.revision());
            if(spec.value.path("sourceProvenance").isObject()) {
                Map<String,Object> source=JSON.convertValue(spec.value.get("sourceProvenance"),Map.class);
                view.put("sourceProvenance",source);
                projectSnapshotAvailability(view,JobSourceClosureStore.JOB_OWNER_PREFIX+id);
            }
            if(spec.value.has("sourcePath"))view.put("sourcePath",spec.value.get("sourcePath").asText());
        }
        if(record.get("rerunOfJobId")!=null)view.put("rerunOfJobId",record.get("rerunOfJobId"));
        if((record.get("originatingScheduleId")!=null||record.get("occurrenceId")!=null)&&config.scheduling.enabled) {
            Map<String,Object> occurrence=record.get("occurrenceId")==null?null:store.scheduleExecution(record.get("occurrenceId"));
            String scheduleId=record.get("originatingScheduleId");
            if(scheduleId==null&&occurrence!=null)scheduleId=String.valueOf(occurrence.get("scheduleId"));
            LoadSchedule schedule=scheduleId==null?null:store.schedule(scheduleId);
            if(schedule!=null&&(principal.equals(schedule.createdBy)||principal.equals(schedule.executionPrincipal)))view.put("originatingScheduleId",schedule.id);
        }
        return view;
    }
    Map<String,Object> createJobReplayDraft(String id,String principal) throws Exception {
        return createJobReplayDraft(id,principal,JSON.createObjectNode());
    }
    Map<String,Object> createJobReplayDraft(String id,String principal,JsonNode request) throws Exception {
        if(!config.inspection.enabled)throw new IllegalArgumentException("Replay requires package inspection to be enabled by the Server");
        synchronized(replayLock) {
            requireObject(request,"Replay draft options must be a JSON object");requireOnlyFields(request,"sourcePolicy","overrides");
            String sourcePolicy=request.has("sourcePolicy")?required(request,"sourcePolicy"):"strict";
            if(!Set.of("current","strict").contains(sourcePolicy))throw new IllegalArgumentException("sourcePolicy must be current or strict");
            Map<String,String> record=ownedExecutionSpec(id,principal);
            if(record.get("spec")==null)throw new ReplayInputMissingException("Rerun is unavailable because this Job has no safely retained execution definition. Re-enter the missing inputs in a new run.");
            JobExecutionSpec spec=JobExecutionSpec.parse(record.get("spec"));ObjectNode originalDefinition=spec.definition();
            requireReplayReviewCapacity(principal);
            ObjectNode definition=JobReplayOverrides.apply(originalDefinition,request.get("overrides"));
            boolean packageDefaultEnvironment=spec.configuration()!=null&&"package".equals(spec.configuration().get("environmentOrigin"));
            JsonNode environmentOverride=request.path("overrides").path("environment");
            if(packageDefaultEnvironment&&(!environmentOverride.isTextual()||environmentOverride.asText().isBlank()))definition.remove("environment");
            String packageId=required(definition,"packageId"),environment=optionalText(definition,"environment");
            PackageRegistry.Snapshot replayRegistry=packageRegistry.snapshot();
            Path replayPackageRoot=pinPackageRoot(replayRegistry,packageId);
            if("strict".equals(sourcePolicy))verifyStrictReplayRevision(packageId,environment,spec.revision());
            boolean run="run".equals(definition.path("executionType").asText());
            Map<String,Object> sourceSutSnapshot="load".equals(definition.path("executionType").asText())?sutMetrics.snapshotForJob(id):null;
            if(sourceSutSnapshot!=null)sutMetrics.authorizeSnapshot(sourceSutSnapshot,principal,sutAdminPrincipal(principal));
            Map<String,Object> draft=null;String validationCode=null;List<Map<String,Object>> diagnostics=Collections.emptyList();
            try {
                if(run)draft=createRunDraft(definition,principal,true,null,true);
                else if(spec.value.has("sourcePath")) {
                    if(replayPackageRoot==null)throw new NotFoundException();validatePackageRoot(replayPackageRoot);
                    String path=safeRelative(spec.value.path("sourcePath").asText(),"scenario");validatePackagePath(replayPackageRoot,path,"scenario");
                    LoadSchedule source=new LoadSchedule();source.packageId=packageId;source.environment=environment;
                    source.inlineScenario=JSON.convertValue(definition.get("scenario"),Map.class);
                    ValidatedScheduledScenario validated=validateScheduledScenario(replayPackageRoot,source,source.inlineScenario,false);
                    validatePackageBackedReplayLoadLimits(config.inlineLoad,validated.scenario);
                    if(validated.containsSensitiveValues)throw new ReplayInputMissingException("Sensitive LOAD inputs were not retained. Enter them again through the authorized input controls.");
                    definition.set("scenario",JSON.valueToTree(validated.scenario));
                    Map<String,Object> configuration=configurationRevision(resolveExecutionConfiguration(packageId,replayPackageRoot,environment),validated.revisionDigest);
                    CatalogLoadDraftState retained=new CatalogLoadDraftState("C"+UUID.randomUUID().toString().replace("-","").toUpperCase(),principal,packageId,environment,path,validated.revisionDigest,validated.model,validated.scenario,null,configuration,clock.instant().plusMillis(DRAFT_TTL_MILLIS));
                    retained.liveSourceApproval=liveSourceApproval(replayRegistry,replayRegistry.revision,packageId,environment,configuration,
                            principal,retained.expiresAt,loadExecutionDefinition(packageId,environment,validated.scenario),
                            catalogLoadClosureRequest(retained),liveApprovalValidation(validated.validationRequest,
                                    "normalizedScenario",JSON.valueToTree(validated.scenario),validated.validationPreview));
                    publishRegistryBoundDraft(retained.id,replayRegistry.revision,()->{
                        expireDrafts();checkDraftCapacity(principal);catalogLoadDrafts.put(retained.id,retained);
                    });
                    draft=catalogLoadDraftView(retained);
                    if(sourceSutSnapshot!=null)draft.put("sutMetrics",sutMetrics.previewSnapshot(sourceSutSnapshot));
                } else {
                    ObjectNode input=definition.deepCopy();input.remove("executionType");draft=createAdvancedLoadDraft(input,principal,null,false,sourceSutSnapshot,true);
                    JsonNode normalized=JSON.valueToTree(draft.get("scenario"));if(normalized.isObject())definition.set("scenario",normalized);
                }
            } catch(ReplayInputMissingException missing){validationCode="ATT-SERVER-REPLAY-INPUT-MISSING";diagnostics=List.of(replayDiagnostic(validationCode,"inputs",missing.getMessage()));}
              catch(InlineLoadLimitException limit){validationCode="ATT-SERVER-INLINE-LOAD-LIMIT";diagnostics=List.of(replayDiagnostic(validationCode,"scenario.load",limit.getMessage()));}
              catch(InspectionConfigurationException invalid){validationCode="ATT-SERVER-REPLAY-VALIDATION-FAILED";diagnostics=safeReplayDiagnostics(invalid.diagnostics,validationCode);}
              catch(DraftValidationException invalid){
                if(replayDiagnosticsShowMissingResource(invalid.diagnostics)){validationCode="ATT-SERVER-REPLAY-RESOURCE-MISSING";diagnostics=safeReplayDiagnostics(invalid.diagnostics,validationCode);}
                else {validationCode="ATT-SERVER-REPLAY-VALIDATION-FAILED";diagnostics=safeReplayDiagnostics(invalid.diagnostics,validationCode);}
              } catch(NotFoundException missing){validationCode="ATT-SERVER-REPLAY-RESOURCE-MISSING";diagnostics=List.of(replayDiagnostic(validationCode,"target or scenario","The retained resource is missing or no longer available in this Package. Choose an available resource, then validate again."));}
              catch(StaleCursorException stale){validationCode="ATT-SERVER-REPLAY-DRAFT-STALE";diagnostics=List.of(replayDiagnostic(validationCode,"package","The Package changed during validation. Validate these edits again."));}
              catch(IllegalArgumentException invalid){validationCode="ATT-SERVER-REPLAY-VALIDATION-FAILED";diagnostics=List.of(replayDiagnostic(validationCode,run?"target or selection":"scenario",invalid.getMessage()));}
            if(validationCode!=null)return createInvalidReplayDraft(id,principal,spec,sourcePolicy,originalDefinition,definition,packageId,run,validationCode,diagnostics);
            String draftId=String.valueOf(draft.get("draftId"));
            String selectedRevision=String.valueOf(draft.get("revisionDigest"));
            if(!selectedRevision.matches("[a-f0-9]{64}"))throw new IllegalStateException("Replay validation did not produce a current package revision");
            Map<String,Object> configuration=JSON.convertValue(draft.get("configuration"),Map.class);
            if(configuration==null||configuration.isEmpty())throw new IllegalStateException("Replay validation did not resolve current configuration");
            String effectiveEnvironment=configuration.get("environment") instanceof String?(String)configuration.get("environment"):environment;
            if(effectiveEnvironment!=null)definition.put("environment",effectiveEnvironment);
            if("strict".equals(sourcePolicy)&&!selectedRevision.equals(spec.revision())&&spec.liveSourceProvenance()==null)verifyStrictReplayRevision(packageId,effectiveEnvironment,spec.revision());
            enforceLiveReplayPolicy(sourcePolicy,spec,draftId,packageId,definition,principal);
            requireReplayReviewCapacity(principal);
            String intent=UUID.randomUUID().toString();Instant expires=clock.instant().plusMillis(DRAFT_TTL_MILLIS);
            String registryRevision=registryBoundDrafts.get(draftId);
            if(registryRevision==null)throw new StaleDraftException();
            ReplayReview review=new ReplayReview(id,principal,draftId,packageId,run?"run":"load",sourcePolicy,spec.revision(),selectedRevision,
                    replayConfigurationDigest(configuration),spec.value.path("sourcePath").asText(null),originalDefinition.deepCopy(),definition.deepCopy(),spec.configuration(),
                    att.server.api.ConfigurationSnapshot.copy(configuration),null,Collections.emptyList(),expires);
            publishRegistryBoundDraft(intent,registryRevision,()->replayReviews.put(intent,review));
            Map<String,Object> result=new LinkedHashMap<>(jobReplay(id,principal));
            Object oldConfiguration=result.remove("configuration");if(oldConfiguration!=null)result.put("originalConfiguration",oldConfiguration);
            result.put("schemaVersion","att-job-replay-draft/v1");result.put("sourceJobId",id);result.put("definition",definition);result.put("originalDefinition",originalDefinition);result.put("sourcePolicy",sourcePolicy);
            result.put("originalRevision",spec.revision());result.put("currentRevision",selectedRevision);result.put("configuration",configuration);
            result.put("missingFields",replayMissingFields(definition));
            result.put("intentId",intent);result.put("draftId",draftId);result.put("draftRef",draftId);result.put("expiresAt",expires.toString());result.put("preview",draft);return result;
        }
    }
    private Map<String,Object> createInvalidReplayDraft(String id,String principal,JobExecutionSpec spec,String sourcePolicy,
            ObjectNode originalDefinition,ObjectNode definition,String packageId,boolean run,String validationCode,
            List<Map<String,Object>> diagnostics) throws Exception {
        String registryRevision=packageRegistry.snapshot().revision;
        String environment=optionalText(definition,"environment"),selectedRevision="";Map<String,Object> configuration=Collections.emptyMap();
        try {
            Path root=packageRoot(packageId);if(root==null)throw new NotFoundException();
            WorkerRequest revisionRequest=inspectionRequest(packageId,root,environment);revisionRequest.inspectionAction="revision";
            Map<String,Object> inspected=executeInspection(root,revisionRequest);Object digest=inspected.get("revisionDigest");
            if(digest instanceof String&&((String)digest).matches("[a-f0-9]{64}"))selectedRevision=(String)digest;
        } catch(Exception ignored) { /* Keep the editor draft available when current Package inspection itself is unavailable. */ }
        try {
            Path root=packageRoot(packageId);if(root!=null)configuration=configurationRevision(resolveExecutionConfiguration(packageId,root,environment),selectedRevision.isEmpty()?null:selectedRevision);
        } catch(Exception ignored) { /* Diagnostics below explain why the retained definition still needs editing. */ }
        String effectiveEnvironment=configuration.get("environment") instanceof String?(String)configuration.get("environment"):environment;
        if(effectiveEnvironment!=null)definition.put("environment",effectiveEnvironment);
        String draftRef=(run?"R":"C")+UUID.randomUUID().toString().replace("-","").toUpperCase(java.util.Locale.ROOT);
        Instant expires=clock.instant().plusMillis(DRAFT_TTL_MILLIS);requireReplayReviewCapacity(principal);
        String intent=UUID.randomUUID().toString();ReplayReview review=new ReplayReview(id,principal,draftRef,packageId,run?"run":"load",sourcePolicy,spec.revision(),selectedRevision,
                null,spec.value.path("sourcePath").asText(null),originalDefinition.deepCopy(),definition.deepCopy(),spec.configuration(),
                configuration,validationCode,safeReplayDiagnostics(diagnostics,validationCode),expires);
        publishRegistryBoundDraft(intent,registryRevision,()->replayReviews.put(intent,review));
        Map<String,Object> result=new LinkedHashMap<>(jobReplay(id,principal));Object oldConfiguration=result.remove("configuration");
        if(oldConfiguration!=null)result.put("originalConfiguration",oldConfiguration);
        result.put("schemaVersion","att-job-replay-draft/v1");result.put("draftRef",draftRef);result.put("draftId",draftRef);result.put("sourceJobId",id);
        result.put("packageId",packageId);result.put("executionType",run?"run":"load");result.put("sourcePolicy",sourcePolicy);
        result.put("originalRevision",spec.revision());result.put("currentRevision",selectedRevision);result.put("originalDefinition",originalDefinition);result.put("definition",definition);
        result.put("sourcePath",spec.value.path("sourcePath").asText(null));result.put("configuration",configuration);result.put("expiresAt",expires.toString());
        result.put("validationState","invalid");result.put("errorCode",validationCode);result.put("diagnostics",safeReplayDiagnostics(diagnostics,validationCode));
        List<String> missing=new ArrayList<>(replayMissingFields(definition));if("ATT-SERVER-REPLAY-INPUT-MISSING".equals(validationCode)&&!missing.contains("sensitive inputs"))missing.add("sensitive inputs");
        result.put("missingFields",missing);return result;
    }
    private void requireReplayReviewCapacity(String principal) {
        Instant now=clock.instant();replayReviews.entrySet().removeIf(entry->!entry.getValue().expiresAt.isAfter(now));
        invalidatedReplayIntents.entrySet().removeIf(entry->!entry.getValue().expiresAt().isAfter(now));
        long owned=replayReviews.values().stream().filter(review->java.util.Objects.equals(principal,review.principal)).count();
        if(replayReviews.size()>=MAX_ACTIVE_DRAFTS||owned>=MAX_DRAFTS_PER_PRINCIPAL)throw new DraftCapacityException();
    }
    private static Map<String,Object> replayDiagnostic(String code,String field,String summary) {
        Map<String,Object> result=new LinkedHashMap<>();result.put("code",code);result.put("field",field);result.put("summary",summary==null?"Replay validation failed against the current Package.":summary);return result;
    }
    private static List<Map<String,Object>> safeReplayDiagnostics(List<Map<String,Object>> diagnostics,String fallbackCode) {
        List<Map<String,Object>> safe=new ArrayList<>();
        if(diagnostics!=null)for(Map<String,Object> diagnostic:diagnostics) {
            Map<String,Object> item=new LinkedHashMap<>();
            for(String field:List.of("code","field","path","resourceId","severity","summary","message","suggestion")) {
                Object value=diagnostic.get(field);if(value instanceof String) {
                    String text=(String)value;if(text.length()>512||containsControl(text)||text.startsWith("/")||text.contains("..\\"))continue;
                    item.put(field,text);
                }
            }
            if(item.get("code")==null)item.put("code",fallbackCode);if(item.get("summary")==null)item.put("summary","Replay validation failed against the current Package.");safe.add(item);
        }
        if(safe.isEmpty())safe.add(replayDiagnostic(fallbackCode,"scenario","Replay validation failed against the current Package. Review the affected fields and validate again."));
        return Collections.unmodifiableList(safe);
    }
    private static List<String> replayMissingFields(ObjectNode definition) {
        List<String> missing=new ArrayList<>();
        if("run".equals(definition.path("executionType").asText())) {
            if(!definition.path("target").isObject()&&!definition.path("selection").isObject())missing.add("target or selection");
            return missing;
        }
        JsonNode scenario=definition.path("scenario"),rootLoad=scenario.path("load"),rows=scenario.path("workloads");
        if(!hasValue(rootLoad.path("duration"))&&!hasWorkloadPhase(rows,"duration"))missing.add("scenario.load.duration");
        if(rows.isArray())for(int i=0;i<rows.size();i++) {
            JsonNode workload=rows.get(i),load=workload.path("load");String prefix="scenario.workloads["+i+"]";
            if(!hasValue(workload.path("id")))missing.add(prefix+".id");
            boolean arrival=hasValue(load.path("arrivalRate"))||hasValue(rootLoad.path("arrivalRate"));
            if(arrival) {
                if(!hasValue(load.path("arrivalRate"))&&!hasValue(rootLoad.path("arrivalRate")))missing.add(prefix+".load.arrivalRate");
                if(!hasValue(load.path("maxConcurrent"))&&!hasValue(rootLoad.path("maxConcurrent")))missing.add(prefix+".load.maxConcurrent");
                if(!hasValue(load.path("overloadPolicy"))&&!hasValue(rootLoad.path("overloadPolicy")))missing.add(prefix+".load.overloadPolicy");
            } else if(!hasValue(load.path("users"))&&!hasValue(rootLoad.path("users")))missing.add(prefix+".load.users");
        }
        return missing;
    }
    private static boolean hasWorkloadPhase(JsonNode rows,String phase) {
        if(!rows.isArray())return false;
        for(JsonNode row:rows)if(hasValue(row.path("load").path(phase)))return true;
        return false;
    }
    private static boolean hasValue(JsonNode value) {return value!=null&&!value.isMissingNode()&&!value.isNull()&&(!value.isTextual()||!value.asText().isBlank());}
    private String replayConfigurationDigest(Map<String,Object> configuration) throws Exception {
        byte[] bytes=JSON.writeValueAsBytes(att.server.api.ConfigurationSnapshot.copy(configuration));
        byte[] digest=java.security.MessageDigest.getInstance("SHA-256").digest(bytes);StringBuilder result=new StringBuilder(64);
        for(byte value:digest)result.append(String.format(java.util.Locale.ROOT,"%02x",value&255));return result.toString();
    }
    Map<String,Object> getJobReplayEditorDraft(String jobId,String draftId,String principal) throws Exception {
        synchronized(replayLock) {
            ownedExecutionSpec(jobId,principal);
            ReplayReview review=null;
            for(ReplayReview candidate:replayReviews.values())if(candidate.source.equals(jobId)&&candidate.principal.equals(principal)&&candidate.draftId.equals(draftId)){review=candidate;break;}
            if(review==null) {
                for(ReplayReview candidate:replayReviews.values())
                    if(candidate.source.equals(jobId)&&candidate.draftId.equals(draftId))throw new NotFoundException();
                throw new ReplayDraftExpiredException();
            }
            if(!review.expiresAt.isAfter(clock.instant())){replayReviews.values().remove(review);throw new ReplayDraftExpiredException();}
            Map<String,Object> view=new LinkedHashMap<>();view.put("schemaVersion","att-job-replay-draft/v1");view.put("draftRef",draftId);view.put("sourceJobId",jobId);
            view.put("packageId",review.packageId);view.put("executionType",review.executionType);view.put("sourcePolicy",review.sourcePolicy);
            view.put("originalRevision",review.originalRevision);view.put("currentRevision",review.selectedRevision);
            ObjectNode definition=review.definition.deepCopy(),originalDefinition=review.originalDefinition.deepCopy();
            if(review.sourcePath!=null){definition.put("sourcePath",review.sourcePath);originalDefinition.put("sourcePath",review.sourcePath);}
            view.put("definition",definition);view.put("originalDefinition",originalDefinition);view.put("sourcePath",review.sourcePath);
            if(review.originalConfiguration!=null)view.put("originalConfiguration",att.server.api.ConfigurationSnapshot.copy(review.originalConfiguration));
            view.put("configuration",review.configuration.isEmpty()?Collections.emptyMap():att.server.api.ConfigurationSnapshot.copy(review.configuration));view.put("expiresAt",review.expiresAt.toString());
            view.put("missingFields",replayMissingFields(review.definition));view.put("validationState",review.validationCode==null?"valid":"invalid");
            if(review.validationCode!=null){view.put("errorCode",review.validationCode);view.put("diagnostics",review.diagnostics);}
            return view;
        }
    }
    Map<String,Object> rerunJob(String id,JsonNode body,String principal) throws Exception {
        return rerunJob(id,body,principal,null);
    }
    Map<String,Object> rerunJob(String id,JsonNode body,String principal,String requestId) throws Exception {
        requireOnlyFields(body,"intentId","confirm","sourcePolicy");
        if(!body.path("confirm").isBoolean()||!body.path("confirm").booleanValue())throw new IllegalArgumentException("Positive replay confirmation is required");
        String requestedPolicy=body.has("sourcePolicy")?required(body,"sourcePolicy"):null;
        if(requestedPolicy!=null&&!Set.of("current","strict").contains(requestedPolicy))throw new IllegalArgumentException("sourcePolicy must be current or strict");
        String intent=required(body,"intentId");if(!intent.matches("[a-f0-9-]{36}"))throw new IllegalArgumentException("Invalid replay intent");
        synchronized(replayLock) {
            ownedExecutionSpec(id,principal);
            String accepted=store.replayJob(principal,intent,id);if(accepted!=null){requireJobOwner(accepted,principal);if(requestedPolicy!=null){Map<String,String> acceptedSpec=store.executionSpec(accepted);if(acceptedSpec==null||acceptedSpec.get("spec")==null||!requestedPolicy.equals(JobExecutionSpec.parse(acceptedSpec.get("spec")).value.path("replay").path("sourcePolicy").asText()))throw new JobConflictException("ATT-SERVER-REPLAY-INTENT-MISMATCH","The confirmation intent belongs to a different source policy.");}return jobRecord(accepted);}
            ReplayReview review=replayReviews.get(intent);
            if(review!=null&&(!review.source.equals(id)||!review.principal.equals(principal)))throw new NotFoundException();
            if(review==null) {
                InvalidatedReplayIntent invalidated=invalidatedReplayIntents.get(intent);
                if(invalidated!=null&&invalidated.expiresAt().isAfter(clock.instant())) {
                    if(!invalidated.source().equals(id)||!invalidated.principal().equals(principal))throw new NotFoundException();
                    if(requestedPolicy!=null&&!requestedPolicy.equals(invalidated.sourcePolicy()))
                        throw new JobConflictException("ATT-SERVER-REPLAY-INTENT-MISMATCH","The confirmation intent belongs to a different source policy.");
                    throw new JobConflictException(invalidated.code(),"The Package changed after replay validation. Validate the replay draft again.");
                }
                if(invalidated!=null)invalidatedReplayIntents.remove(intent,invalidated);
                if(requestedPolicy!=null)throw new ReplayDraftExpiredException();throw new NotFoundException();
            }
            if(!review.expiresAt.isAfter(clock.instant()))throw new ReplayDraftExpiredException();
            requireCurrentRegistryBinding(intent);
            if(review.validationCode!=null)throw new JobConflictException("ATT-SERVER-REPLAY-DRAFT-INVALID","The replay draft must pass validation before it can be accepted.");
            if(requestedPolicy!=null&&!requestedPolicy.equals(review.sourcePolicy))throw new JobConflictException("ATT-SERVER-REPLAY-INTENT-MISMATCH","The confirmation intent belongs to a different source policy.");
            Map<String,String> record=ownedExecutionSpec(id,principal);JobExecutionSpec spec=JobExecutionSpec.parse(record.get("spec"));
            if("strict".equals(review.sourcePolicy)&&spec.liveSourceProvenance()==null)verifyStrictReplayRevision(review.packageId,optionalText(review.definition,"environment"),review.originalRevision);
            else if(!"strict".equals(review.sourcePolicy)) try {verifyPackageRevision(review.packageId,optionalText(review.definition,"environment"),review.selectedRevision);}
                catch(StaleCursorException stale){throw new JobConflictException("ATT-SERVER-REPLAY-DRAFT-STALE","The Package changed after replay validation. Your edits are still available; validate them again.");}
            enforceLiveReplayPolicy(review.sourcePolicy,spec,review.draftId,review.packageId,review.definition,principal);
            if(!review.configurationDigest.equals(replayConfigurationDigest(review.configuration)))throw new JobConflictException("ATT-SERVER-REPLAY-DRAFT-STALE","The validated configuration changed. Review the draft again.");
            ObjectNode input;
            if("run".equals(review.executionType))input=runDraft(review.draftId,principal,review.packageId).workerInput.deepCopy();
            else {
                AdvancedLoadDraftState draft=advancedLoadDrafts.get(review.draftId);CatalogLoadDraftState catalog=catalogLoadDrafts.get(review.draftId);
                if(draft==null&&catalog==null)throw new NotFoundException();
                Instant expires=draft==null?catalog.expiresAt:draft.expiresAt;
                if(!expires.isAfter(clock.instant()))throw new ReplayDraftExpiredException();
                input=JSON.createObjectNode();input.put("packageId",review.packageId);
                String environment=draft==null?catalog.environment:draft.environment;
                if(environment!=null)input.put("environment",environment);
                input.set("inlineLoadScenario",JSON.valueToTree(draft==null?catalog.scenario:draft.scenario));input.put("expectedRevisionDigest",review.selectedRevision);
                if(draft==null&&catalog.resourceId!=null)input.put("scenario",catalog.resourceId);
                input.set("configurationProvenance",JSON.valueToTree(review.configuration));
                Map<String,Object> sutSnapshot=draft==null?sutMetrics.snapshotForExecution(id):draft.sutMetricsSnapshot;
                if(sutSnapshot!=null) {
                    sutMetrics.authorizeSnapshot(sutSnapshot,principal,sutAdminPrincipal(principal));
                    input.set("sutMetricsSnapshot",JSON.valueToTree(sutSnapshot));
                }
            }
            input.put("expectedRevisionDigest",review.selectedRevision);
            input.set("configurationProvenance",JSON.valueToTree(review.configuration));
            applyInspectionPolicy(input,review.packageId);
            bindRegistryDraftForAdmission(input,intent);
            JobExecutionSpec retained=capturePrevalidatedExecutionSpec(review.executionType,input,null)
                    .withReplaySource(id,review.sourcePolicy,review.originalRevision,review.selectedRevision);
            Map<String,Object> result=submit(review.executionType,input,principal,true,null,"load".equals(review.executionType)&&review.definition.has("scenario")&&spec.value.has("sourcePath"),id,intent,retained,
                    "load".equals(review.executionType)&&spec.value.has("sourcePath"),null,requestId);
            store.audit(principal,"JOB_RERUN_SOURCE",id,review.packageId,review.sourcePolicy);
            store.audit(principal,"JOB_RERUN",String.valueOf(result.get("jobId")),review.packageId,"ACCEPTED");
            runDrafts.remove(review.draftId);advancedLoadDrafts.remove(review.draftId);catalogLoadDrafts.remove(review.draftId);replayReviews.remove(intent);
            registryBoundDrafts.remove(intent);
            return result;
        }
    }
    private static boolean replayDiagnosticsShowMissingResource(List<Map<String,Object>> diagnostics) {
        for(Map<String,Object> diagnostic:diagnostics) {
            String code=String.valueOf(diagnostic.getOrDefault("code","" )).toUpperCase(java.util.Locale.ROOT);
            String summary=String.valueOf(diagnostic.getOrDefault("summary","" )).toLowerCase(java.util.Locale.ROOT);
            String detail=String.valueOf(diagnostic.getOrDefault("detail","" )).toLowerCase(java.util.Locale.ROOT);
            if(code.contains("NOT-FOUND")||code.contains("RESOURCE-MISSING")||summary.contains("not found")||summary.contains("no longer exists")||detail.contains("not found"))return true;
        }
        return false;
    }
    static final class ReplayValidationException extends RuntimeException {
        final List<Map<String,Object>> diagnostics;
        ReplayValidationException(String summary){this(List.of(Map.of("code","ATT-SERVER-REPLAY-VALIDATION-FAILED","summary",summary==null?"Replay validation failed against the current Package.":summary)));}
        ReplayValidationException(List<Map<String,Object>> diagnostics){super(diagnostics.isEmpty()?"Replay validation failed against the current Package.":String.valueOf(diagnostics.get(0).getOrDefault("summary","Replay validation failed against the current Package.")));this.diagnostics=Collections.unmodifiableList(new ArrayList<>(diagnostics));}
    }
    static final class ReplayResourceMissingException extends RuntimeException {ReplayResourceMissingException(){super("A retained Scenario or Target no longer resolves in the current Package. Edit the affected field or choose an available resource, then validate again.");}}
    static final class SubmissionFailureException extends Exception {
        final int status;
        final String code;
        final String summary;
        SubmissionFailureException(int status,String code,String summary,Throwable cause) {
            super(summary,cause);this.status=status;this.code=code;this.summary=summary;
        }
    }

    Map<String,Object> submit(String command,JsonNode input,String principal) throws Exception {
        return submit(command,input,principal,null);
    }
    Map<String,Object> submit(String command,JsonNode input,String principal,String requestId) throws Exception {
        return submit(command,input,principal,false,null,false,null,null,null,false,null,requestId);
    }
    private Map<String,Object> submit(String command,JsonNode input,String principal,boolean serverIssuedDraft) throws Exception {
        return submit(command,input,principal,serverIssuedDraft,null,false);
    }
    private Map<String,Object> submit(String command,JsonNode input,String principal,boolean serverIssuedDraft,String scheduleOccurrenceId) throws Exception {
        return submit(command,input,principal,serverIssuedDraft,scheduleOccurrenceId,false);
    }
    private Map<String,Object> submit(String command,JsonNode input,String principal,boolean serverIssuedDraft,String scheduleOccurrenceId,boolean scheduleIssued) throws Exception {
        return submit(command,input,principal,serverIssuedDraft,scheduleOccurrenceId,scheduleIssued,null,null);
    }
    private Map<String,Object> submit(String command,JsonNode input,String principal,boolean serverIssuedDraft,String scheduleOccurrenceId,boolean scheduleIssued,String rerunOfJobId,String replayIntent) throws Exception {
        return submit(command,input,principal,serverIssuedDraft,scheduleOccurrenceId,scheduleIssued,rerunOfJobId,replayIntent,null);
    }
    private Map<String,Object> submit(String command,JsonNode input,String principal,boolean serverIssuedDraft,String scheduleOccurrenceId,boolean scheduleIssued,String rerunOfJobId,String replayIntent,JobExecutionSpec prevalidatedSpec) throws Exception {
        return submit(command,input,principal,serverIssuedDraft,scheduleOccurrenceId,scheduleIssued,rerunOfJobId,replayIntent,prevalidatedSpec,false);
    }
    private Map<String,Object> submit(String command,JsonNode input,String principal,boolean serverIssuedDraft,String scheduleOccurrenceId,boolean scheduleIssued,String rerunOfJobId,String replayIntent,JobExecutionSpec prevalidatedSpec,boolean fileBackedReplay) throws Exception {
        return submit(command,input,principal,serverIssuedDraft,scheduleOccurrenceId,scheduleIssued,rerunOfJobId,replayIntent,prevalidatedSpec,fileBackedReplay,null);
    }
    private Map<String,Object> submit(String command,JsonNode input,String principal,boolean serverIssuedDraft,String scheduleOccurrenceId,boolean scheduleIssued,String rerunOfJobId,String replayIntent,JobExecutionSpec prevalidatedSpec,boolean fileBackedReplay,JobProvenance provenance) throws Exception {
        return submit(command,input,principal,serverIssuedDraft,scheduleOccurrenceId,scheduleIssued,rerunOfJobId,
                replayIntent,prevalidatedSpec,fileBackedReplay,provenance,null);
    }
    private Map<String,Object> submit(String command,JsonNode input,String principal,boolean serverIssuedDraft,
                                      String scheduleOccurrenceId,boolean scheduleIssued,String rerunOfJobId,
                                      String replayIntent,JobExecutionSpec prevalidatedSpec,boolean fileBackedReplay,
                                      JobProvenance provenance,String requestId) throws Exception {
        return submit(command,input,principal,serverIssuedDraft,scheduleOccurrenceId,scheduleIssued,rerunOfJobId,
                replayIntent,prevalidatedSpec,fileBackedReplay,provenance,requestId,null,null);
    }
    private Map<String,Object> submit(String command,JsonNode input,String principal,boolean serverIssuedDraft,
                                      String scheduleOccurrenceId,boolean scheduleIssued,String rerunOfJobId,
                                      String replayIntent,JobExecutionSpec prevalidatedSpec,boolean fileBackedReplay,
                                      JobProvenance provenance,String requestId,ManagedCaseInput validatedCase) throws Exception {
        return submit(command,input,principal,serverIssuedDraft,scheduleOccurrenceId,scheduleIssued,rerunOfJobId,
                replayIntent,prevalidatedSpec,fileBackedReplay,provenance,requestId,validatedCase,null);
    }
    private Map<String,Object> submit(String command,JsonNode input,String principal,boolean serverIssuedDraft,
                                      String scheduleOccurrenceId,boolean scheduleIssued,String rerunOfJobId,
                                      String replayIntent,JobExecutionSpec prevalidatedSpec,boolean fileBackedReplay,
                                      JobProvenance provenance,String requestId,ManagedCaseInput validatedCase,
                                      Map<String,Object> liveSourceApproval) throws Exception {
        admissionLifecycle.readLock().lock();
        sourcePublicationBarrier.readLock().lock();
        JobSourceClosureStore.SourceProvenance sourceProvenance=null;
        JobSourceClosureStore.StagedSourceTrees managedStaged=null;
        ManagedSourcePromotionStore.CaptureReservation managedCapacityReservation=null;
        boolean managedOwnershipAttempted=false;
        JobSourceSnapshotOwnership.Binding managedOwnershipBinding=null;
        String managedAdmissionIntentDigest=null;
        try {
        if(closing)throw new QueueFullException("Server is shutting down");
        ensureRuntimeConfigDispatchable();
        long requestReceivedNanos=System.nanoTime();
        if(!List.of("run","debug","load","validate").contains(command))throw new IllegalArgumentException("Unsupported job command");
        String packageId=required(input,"packageId");
        PackageRegistry.Snapshot registry=packageRegistry.snapshot();
        if(!serverIssuedDraft&&"run".equals(command)&&Set.of("nativeCase","nativeSuite").contains(input.path("target").path("type").asText()))
            throw new IllegalArgumentException("Native Case and Suite RUNs require a validated /drafts/run request");
        boolean managedCaseAdmission=validatedCase!=null&&beforeValidatedCaseIsolation==null
                &&config.managedSourceDispatch.allows(packageId)
                &&"run".equals(command)&&serverIssuedDraft&&provenance==null
                &&scheduleOccurrenceId==null&&!scheduleIssued&&rerunOfJobId==null&&!fileBackedReplay;
        boolean jobOwnedExecutionCandidate=List.of("run","debug","load").contains(command)
                &&serverIssuedDraft&&provenance==null
                &&scheduleOccurrenceId==null&&!scheduleIssued&&rerunOfJobId==null&&!fileBackedReplay
                &&replayIntent==null&&!managedCaseAdmission;
        boolean jobOwnedExecutionAdmission=jobOwnedExecutionCandidate
                &&liveSourceApproval!=null&&"validated".equals(liveSourceApproval.get("status"));
        String jobOwnedExecutionRevisionDigest=null;
        LiveSourceIdentity.ValidatedExecutionIdentity jobOwnedApproval=null;
        ResolvedLiveSourceContext jobOwnedContext=null;
        if(jobOwnedExecutionAdmission) {
            Object approvedRevision=liveSourceApproval.get("executionRevisionDigest");
            if(!(approvedRevision instanceof String)
                    ||!((String)approvedRevision).matches("[a-f0-9]{64}"))throw new StaleDraftException();
            jobOwnedExecutionRevisionDigest=(String)approvedRevision;
            jobOwnedApproval=identityFromApproval(liveSourceApproval);
            if(jobOwnedApproval==null||!LiveSourceIdentity.VERSION.equals(
                    ((Map<?,?>)liveSourceApproval.get("identity")).get("schemaVersion"))
                    ||!packageId.equals(jobOwnedApproval.packageId())
                    ||!jobOwnedApproval.executionFingerprint().equals(
                            LiveSourceIdentity.executionFingerprint(jobOwnedApproval)))
                throw new StaleDraftException();
            LiveSourceIdentity.requireNotExpired(jobOwnedApproval,clock.instant());
            jobOwnedContext=resolveLiveSourceContext(registry,packageId,jobOwnedApproval.environment());
            validateLiveSourceContext(jobOwnedContext);
            LiveSourceIdentity.verifyContextBinding(jobOwnedApproval,jobOwnedContext);
        } else if(jobOwnedExecutionCandidate&&liveSourceApproval!=null
                &&"validated".equals(liveSourceApproval.get("status"))) {
            throw new StaleDraftException();
        }
        if(managedCaseAdmission) {
            if(managedSources==null)
                throw new JobConflictException("ATT-MANAGED-SOURCE-UNAVAILABLE",
                        "The configured managed source store is unavailable; no Job was accepted.");
        }
        LoadSchedule scheduledSource=null;String scheduledSourceOwner=null;JobSourceClosureStore.SourceSnapshot scheduledSnapshot=null;
        ScheduleSourceOverride sourceOverride=scheduleOccurrenceId==null?null:scheduledSourceOverrides.remove(scheduleOccurrenceId);
        if(sourceOverride!=null) {
            scheduledSource=sourceOverride.schedule;
            scheduledSourceOwner=sourceOverride.owner;
            scheduledSnapshot=sourceOverride.snapshot;
            if(!packageId.equals(scheduledSource.packageId))throw new JobConflictException("ATT-SOURCE-REVISION-STALE","The approved Schedule source scope changed.");
        } else if(scheduleOccurrenceId!=null) {
            Map<String,Object> occurrence=store.scheduleExecution(scheduleOccurrenceId);
            scheduledSource=occurrence==null?null:store.schedule(String.valueOf(occurrence.get("scheduleId")));
            if(scheduledSource!=null&&scheduledSource.sourceProvenance!=null) {
                String approvedFingerprint=JobSourceClosureStore.validationFingerprint(scheduledSource.sourceProvenance);
                if(java.util.Objects.equals(approvedFingerprint,scheduledSource.expectedRevisionDigest)) {
                    scheduledSourceOwner=scheduleSourceOwner(scheduledSource.id,scheduledSource.snapshotVersion);
                    try {scheduledSnapshot=jobSourceClosures.snapshotForOwner(scheduledSourceOwner);}
                    catch(Exception unavailable) {throw sourceSnapshotAdmissionFailure(requestId,unavailable);}
                    if(!packageId.equals(scheduledSource.packageId))throw new JobConflictException("ATT-SOURCE-REVISION-STALE","The approved Schedule source scope changed.");
                }
            }
        }
        boolean loadAdmission="load".equals(command);
        // Reject requests that already cannot be admitted before any legacy direct-request inspection runs.
        // The final semaphore acquisition below remains authoritative when concurrent submissions race this check.
        if(loadAdmission&&loadSlots.availablePermits()==0){loadCapacityRejections.incrementAndGet();store.audit(principal,"SUBMIT",null,packageId,"REJECTED_LOAD_CAPACITY");throw new QueueFullException("Load capacity is full; retry after a Load job completes");}
        if(admissionSlots.availablePermits()==0){queueCapacityRejections.incrementAndGet();store.audit(principal,"SUBMIT",null,packageId,"REJECTED_QUEUE_FULL");throw new QueueFullException("Worker capacity is full; retry after a job completes");}
        if(!serverIssuedDraft&&(input.has("draftId")||input.has("inlineDebugInput")||input.has("inlineLoadScenario")
                ||input.has("expectedRevisionDigest")||input.has("expectedExecutionRevisionDigest")
                ||input.has("expectedSchemaRegistryDigest")||input.has("draftResourceId")
                ||input.has("configurationProvenance")||input.has("registeredPackageId")||input.has("sutMetricsSnapshot")
                ||input.has("nativeCaseDefinitionId")||input.has("nativeResolvedCaseIds")||input.has("nativeCaseSourcePath")
                ||input.has("nativeSuiteDefinitionIds")||input.has("nativeSuiteQualifiedCaseIds")
                ||input.has("nativeSuiteSourcePaths")||input.has("nativeSuiteRetry")))
            throw new IllegalArgumentException("Inline execution fields require a server-issued draft");
        Map<String,Object> submittedSutSnapshot=null;
        if(input.has("sutMetricsSnapshot")) {
            if(!serverIssuedDraft||!"load".equals(command)||!input.path("sutMetricsSnapshot").isObject())
                throw new IllegalArgumentException("SUT Metrics snapshots are server-issued Job metadata.");
            submittedSutSnapshot=JSON.convertValue(input.path("sutMetricsSnapshot"),Map.class);
            if(!SutMetricsService.SNAPSHOT_SCHEMA.equals(submittedSutSnapshot.get("schemaVersion"))
                    &&!SutMetricsService.LEGACY_SNAPSHOT_SCHEMA.equals(submittedSutSnapshot.get("schemaVersion")))
                throw new IllegalArgumentException("Unsupported SUT Metrics snapshot schema.");
        }
        if(input.has("_attRegistryRevision")) {
            if(!serverIssuedDraft||!input.path("_attRegistryRevision").isTextual()
                    ||!registry.revision.equals(input.path("_attRegistryRevision").asText()))throw new StaleDraftException();
            ObjectNode clean=((ObjectNode)input).deepCopy();clean.remove("_attRegistryRevision");input=clean;
        }
        if(serverIssuedDraft&&"load".equals(command)) {
            if(!scheduleIssued&&!fileBackedReplay)requireInlineLoadEnabled();
            JsonNode scenarioNode=input.get("inlineLoadScenario");
            if(scenarioNode==null||!scenarioNode.isObject())throw new IllegalArgumentException("A validated inline Load scenario is required");
            @SuppressWarnings("unchecked") Map<String,Object> scenario=(Map<String,Object>)JSON.convertValue(scenarioNode,Map.class);
            if(fileBackedReplay) {
                String sourcePath=optionalText(input,"scenario");
                if(sourcePath==null)throw new IllegalArgumentException("A package-file-backed replay requires its retained source path");
                validatePackagePath(packageRoot(required(input,"packageId")),safeRelative(sourcePath,"scenario"),"scenario");
                validatePackageBackedReplayLoadLimits(config.inlineLoad,scenario);
            } else if(scheduleIssued)validateScheduledLoadLimits(config.inlineLoad,scenario);else enforceInlineLoadLimits(scenario);
        }
        // Managed Case RUNs stage the exact validated source closure into their
        // durable ownership tree below. Reusing the immutable Package revision pin
        // avoids writing a second, persistent execution copy of the whole Package.
        // Other execution modes still use executionPin because their Worker reads
        // that retained tree directly.
        Path root;
        if(scheduledSnapshot!=null)root=scheduledSnapshot.packageRoot;
        else if(managedCaseAdmission) {
            validateLiveSourceContext(validatedCase.context());
            root=validatedCase.context().packageRoot();
        }
        else if(jobOwnedExecutionAdmission)root=jobOwnedContext.packageRoot();
        else root=pinExecutionPackageRoot(registry,packageId);
        if(root==null)throw new IllegalArgumentException("Unknown packageId");
        if(scheduledSnapshot==null&&!managedCaseAdmission&&!jobOwnedExecutionAdmission)validatePackageRoot(root);
        // Compatibility dispatch consumes the immutable Package tree digest. Managed and
        // Job-owned admission bind the authorized live source separately.
        String acceptedPackageTreeDigest=managedCaseAdmission||jobOwnedExecutionAdmission?null:
                SourceRevisionStore.treeDigest(SourceRevisionDomains.PACKAGE_SOURCE,root);
        Path sourceClosurePackageRoot=root;
        if(scheduledSnapshot==null&&!managedCaseAdmission&&!jobOwnedExecutionAdmission
                &&List.of("run","debug","load").contains(command)) {
            sourceClosurePackageRoot=pinPackageRoot(registry,packageId);
            if(sourceClosurePackageRoot==null||!acceptedPackageTreeDigest.equals(
                    SourceRevisionStore.treeDigest(SourceRevisionDomains.PACKAGE_SOURCE,sourceClosurePackageRoot)))
                throw new StaleDraftException();
        }
        ObjectNode pinned=((ObjectNode)input).deepCopy();
        pinned.remove("sutMetricsSnapshot");
        String requestedEnvironment=optionalText(input,"environment");
        Map<String,Object> retainedConfiguration=null;
        if(serverIssuedDraft&&input.path("configurationProvenance").isObject()) {
            retainedConfiguration=att.server.api.ConfigurationSnapshot.copy(JSON.convertValue(input.get("configurationProvenance"),Map.class));
            if(!packageId.equals(retainedConfiguration.get("packageId"))||!java.util.Objects.equals(requestedEnvironment,retainedConfiguration.get("environment")))
                throw new IllegalArgumentException("Configuration evidence differs from the approved execution");
        }
        PinnedExecutionConfiguration selectedConfiguration;
        if(scheduledSnapshot!=null) {
            Map<String,Object> approved=scheduledSource.configuration==null?null:
                    att.server.api.ConfigurationSnapshot.copy(scheduledSource.configuration);
            if(approved==null||!packageId.equals(approved.get("packageId"))
                    ||!java.util.Objects.equals(requestedEnvironment,approved.get("environment"))
                    ||(retainedConfiguration!=null&&!sameConfigurationEvidence(retainedConfiguration,approved)))
                throw new JobConflictException("ATT-SOURCE-REVISION-STALE","The approved Schedule Config snapshot is unavailable. Review and replace the Schedule snapshot.");
            selectedConfiguration=new PinnedExecutionConfiguration(approved,scheduledSnapshot.workerConfigPath,scheduledSnapshot.configRoot);
        } else {
            WorkerRequest revisionFields=JSON.treeToValue(input,WorkerRequest.class);
            revisionFields.normalizeExpectedExecutionRevisionDigest();
            String expectedExecutionRevisionDigest=revisionFields.expectedExecutionRevisionDigest;
            if(jobOwnedExecutionAdmission)
                expectedExecutionRevisionDigest=jobOwnedExecutionRevisionDigest;
            else if(expectedExecutionRevisionDigest==null&&prevalidatedSpec!=null)
                expectedExecutionRevisionDigest=prevalidatedSpec.revision();
            if(managedCaseAdmission) {
                selectedConfiguration=managedCaseConfiguration(validatedCase,requestedEnvironment,
                        retainedConfiguration,expectedExecutionRevisionDigest);
            } else if(jobOwnedExecutionAdmission) {
                selectedConfiguration=jobOwnedExecutionConfiguration(jobOwnedContext,jobOwnedApproval,
                        requestedEnvironment,retainedConfiguration,expectedExecutionRevisionDigest);
            } else selectedConfiguration=resolvePinnedExecutionConfiguration(
                    packageId,root,requestedEnvironment,retainedConfiguration,expectedExecutionRevisionDigest);
        }
        Map<String,Object> configuration=selectedConfiguration.evidence;
        pinned.put("environment",(String)configuration.get("environment"));
        pinned.set("configurationProvenance",JSON.valueToTree(configuration));
        input=pinned;
        WorkerRequest request=applyWorkerPolicy(JSON.treeToValue(input,WorkerRequest.class));
        request.managedSourceHandle=null;request.managedSourceDigest=null;request.managedFilePlansSha256=null;
        request.requestId=requestId;
        request.normalizeExpectedExecutionRevisionDigest();
        request.configurationProvenance=configuration;request.registeredPackageId=packageId;
        request.protocolVersion="att-worker/v1";request.command=command;request.packageRoot=root.toString();
        request.outputDirectory=null;request.config=selectedConfiguration.workerConfigPath.toString();request.environment=safeText(request.environment,128,"environment");
        request.expectedSchemaRegistryDigest=workerSchemaRegistryDigest;
        request.runId=safeText(request.runId,128,"runId");request.debugId=safeText(request.debugId,128,"debugId");request.suiteDirectory=safeRelative(request.suiteDirectory,"suiteDirectory");
        request.scenario=safeRelative(request.scenario,"scenario");request.debugInput=safeRelative(request.debugInput,"debugInput");
        request.nativeCaseSourcePath=safeRelative(request.nativeCaseSourcePath,"nativeCaseSourcePath");
        if(request.nativeSuiteSourcePaths!=null) {
            Map<String,String> safeSources=new LinkedHashMap<>();
            for(Map.Entry<String,String> entry:request.nativeSuiteSourcePaths.entrySet()) {
                String definitionId=safeText(entry.getKey(),126,"nativeSuiteSourcePaths.definitionId");
                String path=safeRelative(entry.getValue(),"nativeSuiteSourcePaths."+definitionId);
                validatePackagePath(root,path,"nativeSuiteSourcePaths."+definitionId);safeSources.put(definitionId,path);
            }
            request.nativeSuiteSourcePaths=safeSources;
        }
        request.unsafeFailureDetails=false;
        request.suites=safePaths(request.suites,"suites");
        validatePackagePath(root,request.suiteDirectory,"suiteDirectory");
        validatePackagePath(root,request.scenario,"scenario");validatePackagePath(root,request.debugInput,"debugInput");
        validatePackagePath(root,request.nativeCaseSourcePath,"nativeCaseSourcePath");
        if(request.suites!=null)for(String suite:request.suites)validatePackagePath(root,suite,"suites");
        if(request.nativeCaseDefinitionId!=null) {
            if(!serverIssuedDraft||!"run".equals(command)||request.nativeResolvedCaseIds==null||request.nativeResolvedCaseIds.isEmpty()
                    ||request.nativeResolvedCaseIds.size()>1000||request.nativeCaseSourcePath==null
                    ||request.caseIds!=null||request.target!=null)
                throw new IllegalArgumentException("Native Case RUN requires an exact server-validated v2 draft");
        } else if(request.nativeResolvedCaseIds!=null||request.nativeCaseSourcePath!=null) {
            throw new IllegalArgumentException("Native Case RUN fields require a server-validated v2 draft");
        }
        if(request.nativeSuiteDefinitionIds!=null) {
            if(!serverIssuedDraft||!"run".equals(command)||request.nativeSuiteQualifiedCaseIds==null
                    ||request.nativeSuiteQualifiedCaseIds.isEmpty()||request.nativeSuiteSourcePaths==null
                    ||request.nativeSuiteSourcePaths.size()!=request.nativeSuiteDefinitionIds.size()
                    ||!request.nativeSuiteSourcePaths.keySet().containsAll(request.nativeSuiteDefinitionIds)
                    ||request.nativeCaseDefinitionId!=null||request.target!=null||request.caseIds!=null)
                throw new IllegalArgumentException("Native Suite RUN requires an exact server-validated v2 draft");
            if(request.nativeSuiteRetry!=null) {
                att.api.NativeSuiteRetryLineage retry=att.api.NativeSuiteRetryLineage.fromMap(request.nativeSuiteRetry);
                String retryRevision=jobOwnedExecutionAdmission
                        ?optionalText(input,"expectedRevisionDigest"):request.expectedExecutionRevisionDigest;
                if(retry.sourceJobId()==null||!retry.sourceJobId().equals(rerunOfJobId)
                        ||!retry.sourceRevisionDigest().equals(retryRevision)
                        ||!retry.failedQualifiedCaseIds().equals(request.nativeSuiteQualifiedCaseIds))
                    throw new IllegalArgumentException("Native Suite retry lineage does not match its frozen draft and source Job");
                verifyFrozenNativeSuiteRetry(retry,principal,packageId,request.nativeSuiteDefinitionIds,
                        scheduleOccurrenceId==null);
                request.nativeSuiteRetry=JSON.convertValue(retry.toMap(),Map.class);
            } else if(rerunOfJobId!=null) {
                throw new IllegalArgumentException("Native Suite retry Jobs require frozen retry lineage");
            }
        } else if(request.nativeSuiteQualifiedCaseIds!=null||request.nativeSuiteTags!=null
                ||request.nativeSuiteExcludeTags!=null||request.nativeSuiteAll!=null||request.nativeSuiteSourcePaths!=null
                ||request.nativeSuiteRetry!=null) {
            throw new IllegalArgumentException("Native Suite RUN fields require a server-validated v2 draft");
        }
        if("debug".equals(command)||("run".equals(command)&&request.target!=null))validateTarget(request.target);
        if("load".equals(command)&&request.target!=null)validateTarget(request.target);

        String replayOwner=config.authenticationRequired?principal:RequestIdentity.ANONYMOUS,originatingScheduleId=null;
        if(scheduleOccurrenceId!=null) {
            Map<String,Object> occurrence=store.scheduleExecution(scheduleOccurrenceId);
            LoadSchedule source=occurrence==null?null:store.schedule(String.valueOf(occurrence.get("scheduleId")));
            if(source!=null){replayOwner=source.executionPrincipal==null?source.createdBy:source.executionPrincipal;originatingScheduleId=source.id;}
        }
        String executionSpec=null,replayUnavailable=null;
        try {
            if(prevalidatedSpec!=null)executionSpec=prevalidatedSpec.json();
            else if(rerunOfJobId!=null)executionSpec=ownedExecutionSpec(rerunOfJobId,principal).get("spec");
            else if(serverIssuedDraft) {
                if(prevalidatedSpec!=null)executionSpec=prevalidatedSpec.json();
                else replayUnavailable="Exact rerun is unavailable: sensitive execution inputs require secure re-entry.";
            } else {JobExecutionSpec captured=captureExecutionSpec(command,input,replayOwner,scheduleOccurrenceId);if(captured!=null)executionSpec=captured.json();}
        }
        catch(Exception unavailable) {
            logSubmissionFailure(requestId,"execution-spec.capture",unavailable);
            replayUnavailable="Exact rerun is unavailable: source validation or safe input retention failed. Configure a new run and supply missing inputs.";
        }
        if(rerunOfJobId!=null&&executionSpec==null)throw new IllegalArgumentException("Safe execution snapshot is no longer available");
        if(executionSpec!=null) {
            JobExecutionSpec captured=JobExecutionSpec.parse(executionSpec);
            if(jobOwnedExecutionAdmission) {
                Map<String,Object> approvedConfiguration=configurationRevision(configuration,
                        jobOwnedExecutionRevisionDigest);
                // JobExecutionSpec.revision remains the validated replay revision. The Worker
                // freshness fence is the live Config revision here and the captured inventory
                // digest below; those identities serve different contracts.
                captured.withConfiguration(approvedConfiguration);
                executionSpec=captured.json();
                request.setExpectedExecutionRevisionDigest(jobOwnedExecutionRevisionDigest);
            } else request.setExpectedExecutionRevisionDigest(captured.revision());
            // Legacy direct submissions also need the policy used to compute the retained revision.
            ObjectNode policy=JSON.createObjectNode();applyInspectionPolicy(policy,packageId);
            JSON.readerForUpdating(request).readValue(policy);
            JsonNode exact=captured.definition().path("selection").get("caseIds");
            if(exact!=null) {request.caseIds=JSON.convertValue(exact,List.class);request.tags=null;request.excludeTags=null;request.all=false;request.rerunFailed=false;}
            if(jobOwnedExecutionAdmission
                    &&!jobOwnedApproval.definitionDigest().equals(
                            LiveSourceIdentity.definitionDigest(captured.definition())))
                throw new StaleDraftException();
        }
        if(jobOwnedExecutionAdmission)
            request.setExpectedExecutionRevisionDigest(jobOwnedExecutionRevisionDigest);
        configuration=configurationRevision(configuration,request.expectedExecutionRevisionDigest);request.configurationProvenance=configuration;
        if(List.of("run","debug","load").contains(command)) {
            try {
                if(scheduledSnapshot!=null)sourceProvenance=jobSourceClosures.provenance(
                        JobSourceClosureStore.revisionsFromProvenance(scheduledSource.sourceProvenance),
                        JobSourceClosureStore.validationFingerprint(scheduledSource.sourceProvenance),
                        scheduledSnapshot.dependencies,scheduledSnapshot.packageLogicalPaths,
                        scheduledSnapshot.configLogicalPaths,null,null);
                else if(managedCaseAdmission)sourceProvenance=managedCaseProvenance(validatedCase,configuration,request);
                else if(jobOwnedExecutionAdmission)sourceProvenance=jobOwnedSourceProvenance(
                        jobOwnedContext,jobOwnedApproval,configuration,request);
                else sourceProvenance=jobSourceProvenance(packageId,registry,sourceClosurePackageRoot,selectedConfiguration,configuration,
                        request.expectedExecutionRevisionDigest,scheduleOccurrenceId,request);
            } catch(Exception failure) {
                logSubmissionFailure(requestId,"source-closure.capture",failure);
                throw failure;
            }
        }
        if(!managedCaseAdmission&&sourceProvenance!=null&&sourceProvenance.revisions.executionRevisionDigest!=null) {
            String acceptedRevision=sourceProvenance.revisions.executionRevisionDigest.revision;
            if(request.expectedExecutionRevisionDigest!=null
                    &&!request.expectedExecutionRevisionDigest.equals(acceptedRevision))
                throw new JobConflictException("ATT-SOURCE-REVISION-STALE",
                        "The Worker request revision does not match the accepted source snapshot.");
            Object configuredRevision=configuration.get("executionRevisionDigest");
            if(configuredRevision instanceof String&&!acceptedRevision.equals(configuredRevision))
                throw new JobConflictException("ATT-SOURCE-REVISION-STALE",
                        "The accepted source snapshot does not match the pinned execution Config.");
            // Some direct Load requests cannot retain an exact replay definition. The
            // source closure still establishes the immutable revision that the Worker
            // must verify before executing the accepted snapshot.
            request.setExpectedExecutionRevisionDigest(acceptedRevision);
            configuration=configurationRevision(configuration,acceptedRevision);
            request.configurationProvenance=configuration;
        }
        if(executionSpec==null&&replayUnavailable==null)replayUnavailable="This job type or Server capability does not support safe replay. Configure a new run.";
        if(rerunOfJobId!=null&&prevalidatedSpec!=null&&prevalidatedSpec.value.path("replay").isObject()) {
            JsonNode replay=prevalidatedSpec.value.path("replay");
            String policy=replay.path("sourcePolicy").asText("strict");
            String expected="strict".equals(policy)?replay.path("originalRevision").asText():replay.path("effectiveRevision").asText();
            try {verifyPackageRevision(packageId,request.environment,expected);}
            catch(StaleCursorException stale) {
                if("strict".equals(policy))throw new JobConflictException("ATT-SERVER-REPLAY-REVISION-CONFLICT","The original Package revision is unavailable. Strict replay is blocked; review with the current Package or restore the original source separately.");
                throw new JobConflictException("ATT-SERVER-REPLAY-DRAFT-STALE","The Package changed after replay validation. Your edits are still available; validate them again.");
            }
        }
        Map<String,Object> sutSnapshot=null;
        if(loadAdmission) {
            String observationPrincipal=principal;
            if(scheduleOccurrenceId!=null&&replayOwner!=null&&!replayOwner.isBlank())observationPrincipal=replayOwner;
            if(submittedSutSnapshot!=null) {
                sutMetrics.authorizeSnapshot(submittedSutSnapshot,observationPrincipal,sutAdminPrincipal(observationPrincipal));
                sutSnapshot=submittedSutSnapshot;
            } else {
                Map<String,Object> scenario=null;
                if(request.inlineLoadScenario!=null)scenario=JSON.convertValue(request.inlineLoadScenario,Map.class);
                else if(executionSpec!=null) {
                    JsonNode retainedScenario=JobExecutionSpec.parse(executionSpec).definition().path("scenario");
                    if(retainedScenario.isObject())scenario=JSON.convertValue(retainedScenario,Map.class);
                }
                if(scenario==null&&request.scenario!=null) {
                    LoadSchedule source=new LoadSchedule();source.packageId=packageId;source.environment=request.environment;source.scenario=request.scenario;
                    scenario=readScheduledScenario(root,source.scenario);
                }
                Object rawObservability=scenario==null?null:scenario.get("observability");
                if(rawObservability instanceof Map<?,?>) {
                    Map<String,Object> observability=JSON.convertValue(rawObservability,Map.class);
                    SutMetricsService.BusinessCallContext callContext=businessCallContext(packageId,root,request.environment,
                            request.expectedRevisionDigest,workloadSubjects(scenario),observability,scheduledSnapshot);
                    sutSnapshot=sutMetrics.resolveScenario(observability,observationPrincipal,
                            sutAdminPrincipal(observationPrincipal),callContext);
                }
                else if(rawObservability!=null)throw new IllegalArgumentException("scenario.observability must be an object.");
            }
        }
        if(loadAdmission&&!loadSlots.tryAcquire()){loadCapacityRejections.incrementAndGet();store.audit(principal,"SUBMIT",null,packageId,"REJECTED_LOAD_CAPACITY");throw new QueueFullException("Load capacity is full; retry after a Load job completes");}
        if(!admissionSlots.tryAcquire()){if(loadAdmission)loadSlots.release();queueCapacityRejections.incrementAndGet();store.audit(principal,"SUBMIT",null,packageId,"REJECTED_QUEUE_FULL");throw new QueueFullException("Worker capacity is full; retry after a job completes");}
        AdmissionLease lease=new AdmissionLease(admissionSlots,loadAdmission?loadSlots:null);
        String id=null;Path jobPath=null;boolean persisted=false,handedOff=false;Job submittedJob=null;att.server.api.source.SourceManagementContracts.SourceLease sourceLease=null;
        try {
            id="J"+UUID.randomUUID().toString().replace("-","").substring(0,16).toUpperCase();request.jobId=id;
            if(managedCaseAdmission) {
                if(sourceProvenance==null||!validatedCase.plans().equals(CasePlans.from(sourceProvenance.compiledFilePlans)))
                    throw new JobConflictException("ATT-SOURCE-REVISION-STALE","Validated Case file plans changed.");
                try {
                    var estimate=JobSourceClosureStore.estimateApprovedSource(validatedCase.approval(),
                            validatedCase.context(),sourceProvenance.compiledFilePlans,clock);
                    try {
                        managedCapacityReservation=managedSources.reserveCapture(
                                estimate.totalBytes(),estimate.fileCount());
                    } catch(ManagedSourcePromotionStore.ManagedSourceCapacityException full) {
                        try {reconcileManagedSourceCleanup();}
                        catch(Exception cleanupFailure) {full.addSuppressed(cleanupFailure);}
                        try {
                            managedCapacityReservation=managedSources.reserveCapture(
                                    estimate.totalBytes(),estimate.fileCount());
                        } catch(ManagedSourcePromotionStore.ManagedSourceCapacityException stillFull) {
                            stillFull.addSuppressed(full);
                            throw stillFull;
                        }
                    }
                    managedStaged=JobSourceClosureStore.stageApprovedSourceForVerification(validatedCase.approval(),
                            validatedCase.context(),managedSources.stagingParent(),
                            sourceProvenance.compiledFilePlans,clock,estimate.sourceBytes());
                } catch(ManagedSourcePromotionStore.ManagedSourceCapacityException capacity) {
                    throw new JobConflictException(capacity.code,capacity.getMessage(),capacity);
                } catch(LiveSourceIdentity.StaleLiveSourceException stale) {
                    throw new JobConflictException("ATT-SOURCE-REVISION-STALE","Validated Case sources changed.",stale);
                } catch(Exception unavailable) {
                    throw sourceSnapshotAdmissionFailure(requestId,unavailable);
                }
                if(executionSpec!=null)
                    executionSpec=JobExecutionSpec.parse(executionSpec).withSourceProvenance(sourceProvenance.view()).json();
            } else if(sourceProvenance!=null&&!jobOwnedExecutionAdmission) {
                JobSourceClosureStore.SourceSnapshot workerSnapshot;
                try {
                    if(scheduledSnapshot!=null) {
                        sourceLease=jobSourceClosures.retainOwner(scheduledSourceOwner,JobSourceClosureStore.JOB_OWNER_PREFIX+id);
                        if(!scheduledSnapshot.leaseId.equals(sourceLease.leaseId()))throw new java.io.IOException("Schedule source lease identity changed");
                    } else {
                        var leaseRequest=new att.server.api.source.SourceManagementContracts.SourceLeaseRequest(packageId,
                                configuration.get("environment") instanceof String?(String)configuration.get("environment"):null,
                                sourceProvenance.revisions,sourceProvenance.packageLogicalPaths,
                                sourceProvenance.configLogicalPaths,JobSourceClosureStore.JOB_OWNER_PREFIX+id);
                        sourceLease=jobSourceClosures.acquire(leaseRequest,selectedConfiguration.sourceWorkerConfigPath,
                                sourceProvenance.dependencies,sourceProvenance.compiledFilePlans);
                    }
                    workerSnapshot=jobSourceClosures.snapshotForOwner(JobSourceClosureStore.JOB_OWNER_PREFIX+id);
                    if(validatedCase!=null) {
                        if(!validatedCase.plans().equals(CasePlans.from(sourceProvenance.compiledFilePlans)))
                            throw new JobConflictException("ATT-SOURCE-REVISION-STALE","Validated Case file plans changed.");
                        if(managedSources==null)throw new JobConflictException("ATT-MANAGED-SOURCE-UNAVAILABLE",
                                "The protected Case staging directory is unavailable.");
                        try(var staged=JobSourceClosureStore.stageApprovedSourceForVerification(validatedCase.approval(),
                                validatedCase.context(),managedSources.stagingParent(),sourceProvenance.compiledFilePlans,clock)) {
                            LiveSourceIdentity.verifyLegacyProjection(validatedCase.approval(),staged,workerSnapshot);
                            CaseCaptureProbe probe=beforeValidatedCaseIsolation;
                            if(probe!=null) {
                                String candidateId=id;
                                probe.inspect(candidateId,()->recordCaseOwnership(candidateId,principal,validatedCase,staged));
                                throw new JobConflictException("ATT-SOURCE-CAPTURE-ONLY",
                                        "Case capture verification stopped before dispatch.");
                            }
                        } catch(LiveSourceIdentity.StaleLiveSourceException stale) {
                            throw new JobConflictException("ATT-SOURCE-REVISION-STALE","Validated Case sources changed.",stale);
                        }
                    }
                    request.sourceSnapshotArchivePath=workerSnapshot.archivePath.toString();
                    request.sourceSnapshotArchiveSha256=workerSnapshot.archiveSha256;
                    request.sourceSnapshotDirectory=workerSnapshot.directory.toString();
                    request.sourceSnapshotConfigPath=workerSnapshot.configRelativePath;
                    request.protocolVersion=WorkerRequest.SOURCE_SNAPSHOT_PROTOCOL;
                } catch(JobConflictException conflict) {
                    throw conflict;
                } catch(Exception failure) {
                    throw sourceSnapshotAdmissionFailure(requestId,failure);
                }
                if(executionSpec!=null) {
                    JobExecutionSpec captured=JobExecutionSpec.parse(executionSpec).withSourceProvenance(sourceProvenance.view());
                    String environment=configuration.get("environment") instanceof String?(String)configuration.get("environment"):request.environment;
                    Map<String,Object> live=captureAcceptedSourceProvenance(packageId,environment,captured.definition(),
                            sourceProvenance.packageLogicalPaths,sourceProvenance.configLogicalPaths,principal,registry,workerSnapshot);
                    if(live!=null)captured=captured.withLiveSourceProvenance(live);
                    executionSpec=captured.json();
                }
            } else if(jobOwnedExecutionAdmission) {
                if(sourceProvenance==null)
                    throw new JobConflictException("ATT-SOURCE-REVISION-STALE",
                            "The validated Package and Config source identity is unavailable.");
                request.protocolVersion=WorkerRequest.JOB_OWNED_SOURCE_PROTOCOL;
                if(executionSpec!=null)
                    executionSpec=JobExecutionSpec.parse(executionSpec)
                            .withSourceProvenance(sourceProvenance.view()).json();
            }
            jobPath=config.dataDir.resolve("jobs").resolve(id);Files.createDirectories(jobPath.resolve("output"));final Path activeJobPath=jobPath;
            request.outputDirectory=jobPath.resolve("output").toRealPath().toString();
            if(jobOwnedExecutionAdmission) {
                try (JobExecutionConfigProjection projection=JobExecutionConfigProjection.prepare(
                        selectedConfiguration.sourceRoot,selectedConfiguration.sourceWorkerConfigPath,
                        sourceClosurePackageRoot,String.valueOf(configuration.get("environment")),
                        sourceProvenance.configLogicalPaths,jobPath)) {
                    // This pass supplies only Package roots and runtime output exclusions.
                    // Selected Helper/Tool descriptors are validated against the projected
                    // accepted Config below, so unrelated malformed descriptors must not block
                    // a valid selected execution here.
                    att.config.FrameworkConfig framework=new att.config.FrameworkConfigLoader().loadDiscovery(
                            selectedConfiguration.sourceWorkerConfigPath,selectedConfiguration.sourceRoot,
                            sourceClosurePackageRoot,String.valueOf(configuration.get("environment")));
                    att.config.PackageConfig packageConfig=att.config.PackageConfig.load(sourceClosurePackageRoot);
                    JobSourceInventory.Root packageRoot=JobOwnedPackageCapture.authorizedRoot(
                            sourceClosurePackageRoot,framework,packageConfig,request);
                    List<JobSourceInventory.Root> roots=List.of(packageRoot,
                            new JobSourceInventory.Root("config",projection.configRoot(),Collections.<Path>emptyList()));
                    if(jobOwnedExecutionAdmission)try {
                        verifyJobOwnedApproval(jobOwnedContext,jobOwnedApproval);
                    } catch(StaleDraftException stale) {
                        throw new JobConflictException("ATT-SOURCE-REVISION-STALE",
                                "The approved Package or Config source changed before Job capture.",stale);
                    }
                    JobSourceInventory.Manifest approved=JobSourceInventory.inspect(roots);
                    Path jobsDirectory=config.dataDir.resolve("jobs").toAbsolutePath().normalize();
                    try (JobOwnedSourceCapacity.Reservation reservation=JobOwnedSourceCapacity.reserve(
                            jobsDirectory,jobPath,approved.totalBytes(),approved.fileCount())) {
                        JobSourceInventory.Capture captured=JobSourceInventory.capture(roots,approved.digest(),jobPath);
                        if(captured.cleanupPending()
                                &&JobSourceInventory.retryPublishedCaptureLockCleanup(jobPath))
                            throw new java.io.IOException("Published Job source capture lock cleanup remains pending");
                        if(!approved.digest().equals(captured.manifest().digest()))
                            throw new java.io.IOException("Published Job source identity differs from its approved inventory");
                        if(jobOwnedExecutionAdmission)try {
                            verifyJobOwnedApproval(jobOwnedContext,jobOwnedApproval);
                        } catch(StaleDraftException stale) {
                            throw new JobConflictException("ATT-SOURCE-REVISION-STALE",
                                    "The approved Package or Config source changed during Job capture.",stale);
                        }
                        request.sourceSnapshotDirectory=captured.sourceRoot().toString();
                        request.sourceSnapshotConfigPath=projection.configRelativePath();
                        request.expectedExecutionRevisionDigest=approved.digest();
                        request.expectedRevisionDigest=approved.digest();
                        request.protocolVersion=WorkerRequest.JOB_OWNED_SOURCE_PROTOCOL;
                    } catch(JobOwnedSourceCapacity.CapacityException capacity) {
                        throw new JobConflictException(capacity.code,capacity.getMessage(),capacity);
                    }
                } catch(JobConflictException conflict) {
                    throw conflict;
                } catch(Exception failure) {
                    throw sourceSnapshotAdmissionFailure(requestId,failure);
                }
            }
            if(sutSnapshot!=null)sutMetrics.writeSnapshot(id,sutSnapshot);
            JobEvents events=new JobEvents(jobPath.resolve("events.jsonl"),config.maxEventsPerJob,config.maxEventJournalBytes,
                    config.maxEventJournalMemoryBytes,eventCompactions,eventNotifications,this::recordCompactionFailure);
            Job job=new Job(id,command,packageId,principal,request,events);submittedJob=job;job.scheduleOccurrenceId=scheduleOccurrenceId;job.requestReceivedNanos=requestReceivedNanos;
            job.acceptedPackageTreeDigest=acceptedPackageTreeDigest;
            job.acceptedCentralSourceRoot=selectedConfiguration.centralSourceRoot;
            job.acceptedCentralTreeDigest=selectedConfiguration.centralTreeDigest;
            if(sourceProvenance!=null) {
                if(sourceLease!=null)job.sourceLeaseId=sourceLease.leaseId();
                job.sourceProvenance=sourceProvenance.view();
            }
            if(provenance==null) {
                job.submissionSource="manual";job.originatingScheduleId=originatingScheduleId;job.executionPrincipal=config.authenticationRequired?principal:null;job.submittedBy=config.authenticationRequired?principal:null;
            } else {
                job.submissionSource="scheduled";job.originatingScheduleId=provenance.scheduleId;job.scheduleOwner=config.authenticationRequired?provenance.scheduleOwner:null;
                job.executionPrincipal=config.authenticationRequired?provenance.executionPrincipal:null;job.submittedBy=config.authenticationRequired?provenance.submittedBy:null;
                job.triggeredBy=config.authenticationRequired?provenance.triggeredBy:null;
            }
            job.executionSpec=executionSpec;job.replayUnavailable=replayUnavailable;job.rerunOfJobId=rerunOfJobId;job.replayIntent=replayIntent;job.replayOwner=replayOwner;if(job.originatingScheduleId==null)job.originatingScheduleId=originatingScheduleId;
            Map<String,Object> summaryFields=new LinkedHashMap<>();summaryFields.put("command",command);summaryFields.put("packageId",packageId);
            summaryFields.put("configuration",configuration);
            if(sourceProvenance!=null)summaryFields.put("sourceProvenance",sourceProvenance.view());
            if(WorkerRequest.JOB_OWNED_SOURCE_PROTOCOL.equals(request.protocolVersion)) {
                summaryFields.put("sourceFormat","job-owned-v4");
                summaryFields.put("sourceInventoryDigest",request.expectedExecutionRevisionDigest);
            }
            Files.write(jobPath.resolve("output/configuration.json"),JSON.writeValueAsBytes(configuration));
            if(request.scenario!=null)summaryFields.put("scenario",request.scenario);
            Object resolvedEnvironment=configuration.get("environment");
            if(resolvedEnvironment instanceof String&&!((String)resolvedEnvironment).isBlank())summaryFields.put("environment",resolvedEnvironment);
            if(request.loadModel!=null)summaryFields.put("model",request.loadModel);
            JsonNode listDefinition=executionSpec==null?null:JobExecutionSpec.parse(executionSpec).definition();
            if(listDefinition==null) {
                ObjectNode fallback=JSON.createObjectNode();fallback.put("executionType","load".equals(command)?"load":"run");
                if(request.inlineLoadScenario!=null)fallback.set("scenario",JSON.valueToTree(request.inlineLoadScenario));
                if(request.target!=null)fallback.set("target",JSON.valueToTree(request.target));
                else if(request.caseIds!=null)fallback.putObject("selection").set("caseIds",JSON.valueToTree(request.caseIds));
                listDefinition=fallback;
            }
            job.targetIdentity=JobListIdentity.from(listDefinition);
            summaryFields.put("targetIdentity",job.targetIdentity);
            String summary=JSON.writeValueAsString(summaryFields);
            if(managedCaseAdmission) {
                if(managedStaged==null)throw new IllegalStateException("Managed Case capture was not staged");
                var candidate=managedSources.promoteForAdmission(id,managedStaged,validatedCase.approval(),validatedCase.context(),clock);
                try {
                    if(managedCapacityReservation!=null) {
                        managedCapacityReservation.close();
                        managedCapacityReservation=null;
                    }
                    if(!validatedCase.plans().sha256().equals(candidate.filePlansSha256())
                            ||validatedCase.plans().size()!=candidate.filePlansSize()) {
                        managedSources.quarantine(candidate);
                        throw new StaleDraftException();
                    }
                    managedOwnershipBinding=new JobSourceSnapshotOwnership.Binding(id,
                            new JobSourceSnapshotOwnership.FinalizedManagedSource(candidate.handle(),candidate.sourceDigest(),
                                    candidate.filePlansSha256(),candidate.filePlansSize()));
                    managedAdmissionIntentDigest=JobStore.prepareSourceOwnershipAdmission(job,summary).digest();
                    managedCaseSubmitProbe.reached("before-h2-ownership",id);
                    managedOwnershipAttempted=true;
                    WorkerRequest managedRequest;
                    try {
                        managedRequest=recordCaseOwnership(job,validatedCase,candidate,summary,
                                JobListIdentity.searchTargets(listDefinition));
                    } catch(Exception failedHandoff) {
                        try {
                            var ownership=store.sourceOwnershipForAdmissionIntent(id,managedAdmissionIntentDigest);
                            if(ownership.state()==JobSourceSnapshotOwnership.LookupState.JOB_ABSENT_CONFIRMED)
                                managedSources.quarantine(candidate);
                        } catch(Exception readbackFailure) { failedHandoff.addSuppressed(readbackFailure); }
                        throw failedHandoff;
                    }
                    job.request=managedRequest;
                    persisted=true;
                    managedCaseSubmitProbe.reached("before-worker-enqueue",id);
                } finally {
                    managedSources.endAdmission(candidate);
                }
            } else {
                store.insert(job,summary,JobListIdentity.searchTargets(listDefinition));persisted=true;
            }
            jobs.put(id,job);append(job,"status",Map.of("jobId",id,"status","QUEUED"));
            FutureTask<Void> task=new FutureTask<>(()->{execute(job,activeJobPath,lease);return null;});tasks.put(id,task);leases.put(id,lease);
            job.admittedNanos=System.nanoTime();
            // Saved-revision submission holds the store monitor until admission is complete.
            // Snapshot the queued response before the Worker can acquire the Job monitor and
            // then wait for that store monitor while persisting its first transition.
            Map<String,Object> acceptedView=job.view();
            try { workers.execute(task); }
            catch(java.util.concurrent.RejectedExecutionException full){throw new QueueFullException("Worker capacity is full; retry after a job completes");}
            handedOff=true;
            try{store.audit(principal,"SUBMIT",id,packageId,"ACCEPTED");}
            catch(Exception auditFailure){logSubmissionFailure(requestId,"job.acceptance.audit",auditFailure);}
            return acceptedView;
        } catch(Exception failure) {
            if(!handedOff){
                // A managed Job whose ownership was recorded but whose handoff then
                // failed (queue full, view/append failure) never dispatched, yet owns
                // its tree: terminalize it and release through the same deferred
                // never-dispatched path as a queued cancel instead of stranding
                // OWNED/BOUND until restart. The lease stays with that path.
                boolean managedOwnerConfirmed=false,managedOwnershipUncertain=false;
                if(managedOwnershipAttempted&&id!=null&&managedOwnershipBinding!=null
                        &&managedAdmissionIntentDigest!=null) {
                    try {
                        var ownership=store.sourceOwnershipForAdmissionIntent(id,managedAdmissionIntentDigest);
                        if(ownership.state()==JobSourceSnapshotOwnership.LookupState.BOUND)
                            managedOwnerConfirmed=managedOwnershipBinding.equals(ownership.binding());
                        else if(ownership.state()==JobSourceSnapshotOwnership.LookupState.RELEASED) {
                            JobStore.TerminalReleaseReceipt receipt=store.terminalRunReleaseReceipt(id);
                            managedOwnerConfirmed=receipt!=null&&managedOwnershipBinding.equals(receipt.binding());
                        }
                        managedOwnershipUncertain=!managedOwnerConfirmed
                                &&ownership.state()!=JobSourceSnapshotOwnership.LookupState.JOB_ABSENT_CONFIRMED;
                    } catch(Exception readbackFailure) {
                        managedOwnershipUncertain=true;failure.addSuppressed(readbackFailure);
                    }
                }
                boolean managedOrphan=managedOwnerConfirmed&&submittedJob!=null;
                if(id!=null){
                    FutureTask<Void> task=tasks.remove(id);
                    if(task!=null)task.cancel(false);
                    jobs.remove(id);
                    if(managedOrphan){
                        submittedJob.managedSourceOwnerRecorded=true;
                        leases.put(id,lease);
                        finishQuietly(submittedJob,"ERROR",3,"ATT-MANAGED-SUBMIT-FAILED",
                                "Managed Job admission failed after durable ownership; source cleanup was scheduled");
                        scheduleArtifactArchive(id);
                        if(!releaseStoppedWorker(submittedJob,lease))deferWorkerRelease(submittedJob);
                    } else if(managedOwnershipUncertain) {
                        leases.remove(id);
                        logSubmissionFailure(requestId,"job.admission.ownership-uncertain",failure);
                        // Keep the Job directory and managed candidate until H2 ownership can be reconciled.
                    } else {
                        leases.remove(id);
                        if(persisted&&!managedOwnershipAttempted)try{store.deleteJob(id);}catch(Exception cleanup){failure.addSuppressed(cleanup);}
                        if(jobPath!=null)try{deleteTree(jobPath);}catch(Exception cleanup){failure.addSuppressed(cleanup);}
                    }
                }
                if(sourceLease!=null)sourceLease.close();
                if(!managedOrphan)lease.release();
                if(failure instanceof QueueFullException)try{store.audit(principal,"SUBMIT",id,packageId,"REJECTED_QUEUE_FULL");}
                catch(Exception auditFailure){failure.addSuppressed(auditFailure);}
                if(failure.getSuppressed().length>0)logSubmissionFailure(requestId,"job.admission.cleanup",failure);
            }
            throw failure;
        }
        } finally {
            if(managedStaged!=null)try{managedStaged.close();}catch(Exception ignored){}
            if(managedCapacityReservation!=null)try{managedCapacityReservation.close();}catch(Exception ignored){}
            if(sourceProvenance!=null)sourceProvenance.close();
            sourcePublicationBarrier.readLock().unlock();admissionLifecycle.readLock().unlock();
        }
    }
    @FunctionalInterface interface PlatformContextOperation<T> { T run() throws java.io.IOException; }
    static <T> T withPlatformContextClassLoader(PlatformContextOperation<T> operation) throws java.io.IOException {
        // JDK 17 process reapers inherit the spawning thread's context loader.
        // They belong to the JVM and may outlive this WAR even after every child exits.
        Thread caller=Thread.currentThread();ClassLoader previous=caller.getContextClassLoader();
        caller.setContextClassLoader(ClassLoader.getPlatformClassLoader());
        try {return operation.run();}
        finally {caller.setContextClassLoader(previous);}
    }
    Process startWorkerProcess(ProcessBuilder builder) throws java.io.IOException {
        return withPlatformContextClassLoader(()->processLauncher.start(builder));
    }
    private void startStderrDrainer(Process process,String name,BoundedProtectedProcessLog protectedLog,
                                    Job job) {
        Thread thread=new Thread(()->{
            try(var input=process.getErrorStream()){
                byte[] buffer=new byte[8192];int count;
                while((count=input.read(buffer))>=0) {
                    if(protectedLog!=null)protectedLog.append(buffer,0,count);
                }
            }
            catch(Exception failure){
                if(!closing)logJobFailure(job,"worker.stderr-drain",failure);
            }
            finally {
                if(protectedLog!=null) {
                    protectedLog.close();
                    if(protectedLog.failure()!=null&&!closing)
                        logJobFailure(job,"worker.stderr-sink",protectedLog.failure());
                }
                stderrDrainers.remove(Thread.currentThread());
            }
        },name);
        thread.setDaemon(true);stderrDrainers.put(thread,process);thread.start();
    }
    private static String safeCorrelation(String value) {
        return value!=null&&value.matches("[A-Za-z0-9._-]{1,128}")?value:"unavailable";
    }
    private void execute(Job job,Path jobPath,AdmissionLease lease) {
        job.workerStartedNanos=System.nanoTime();
        ExecutionWorkerPool.Lease warm=null;
        boolean managedDispatch=ManagedWorkerSourceResolver.requested(job.request);
        try {
            if(managedDispatch&&!managedDispatchEligible(job)) {
                finishQuietly(job,"ERROR",3,"ATT-MANAGED-SOURCE-HANDOFF-UNAVAILABLE",
                        "Managed source ownership or the configured dispatch gate is unavailable.");
                return;
            }
            if(!sourceDispatchValid(job)) {
                finishQuietly(job,"ERROR",3,"ATT-SOURCE-REVISION-STALE","The approved source snapshot is unavailable; validate the execution again.");
                return;
            }
            // Inspector work must not hold the cancellation/process-publication lock.
            String warmRevision=managedDispatch?null:prewarmRevision(job);
            Path approvedRoot=managedDispatch?null:acceptedPackageRoot(job);
            Process process;
            OutputStream workerInput;
            admissionLifecycle.readLock().lock();
            try {
                synchronized(job) {
                    // Publish the process while holding the same lock used by cancel(). A
                    // cancellation that wins before launch prevents the Worker from starting;
                    // one that follows launch always sees and terminates that exact process.
                    if(job.terminal())return;
                    if(closing){finishQuietly(job,"ERROR",143,"ATT-SERVER-INTERRUPTED","Server shutdown stopped the queued Worker");return;}
                    if(!sourceDispatchValid(job)) {
                        finishQuietly(job,"ERROR",3,"ATT-SOURCE-REVISION-STALE","The approved source snapshot is unavailable; validate the execution again.");
                        return;
                    }
                    if(managedDispatch&&!managedDispatchEligible(job)) {
                        finishQuietly(job,"ERROR",3,"ATT-MANAGED-SOURCE-HANDOFF-UNAVAILABLE",
                                "Managed source ownership or the configured dispatch gate is unavailable.");
                        return;
                    }
                    transition(job,"PREPARING");
                    boolean jobOwnedDispatch=WorkerRequest.JOB_OWNED_SOURCE_PROTOCOL.equals(job.request.protocolVersion);
                    if(job.sourceLeaseId==null&&!managedDispatch&&!jobOwnedDispatch) {
                        validateAcceptedPackageRoot(approvedRoot);
                        if(job.acceptedPackageTreeDigest==null
                                ||!job.acceptedPackageTreeDigest.equals(SourceRevisionStore.treeDigest(SourceRevisionDomains.PACKAGE_SOURCE,approvedRoot)))
                            throw new java.io.IOException("Accepted Package source revision failed its integrity check");
                        verifyAcceptedCentralSource(job.acceptedCentralSourceRoot,job.acceptedCentralTreeDigest);
                    }
                    job.request.outputDirectory=jobPath.resolve("output").toRealPath().toString();
                    // Accepted source closures use a cold Worker so its request and working
                    // directory stay bound to this Job's retained source snapshot.
                    if(warmRevision!=null&&job.sourceLeaseId==null&&!managedDispatch) {
                        Path selectedRoot=executionPackageRoot(job.packageId);
                        if(selectedRoot==null||!selectedRoot.equals(approvedRoot)) {
                            warmRevision=null;job.prewarmFallbackReason="registry_changed";
                        } else {
                            long leaseStart=System.nanoTime();warm=executionWorkers.lease(job.packageId);
                            job.prewarmLeaseMs=(System.nanoTime()-leaseStart)/1_000_000.0;
                            if(warm!=null)job.request.setExpectedExecutionRevisionDigest(warmRevision);
                            else job.prewarmFallbackReason="no_ready_worker";
                        }
                    }
                    ProcessBuilder coldBuilder=null;
                    if(warm==null&&managedDispatch) {
                        if(managedSources==null||job.request.managedSourceHandle==null)
                            throw new java.io.IOException("Managed source resolver is unavailable");
                        Path output=jobPath.resolve("output").toRealPath();
                        ManagedSourcePromotionStore.DispatchIdentity identity=
                                managedSources.dispatchIdentity(job.request.managedSourceHandle);
                        var prepared=ManagedWorkerSourceResolver.prepareDispatch(managedSources,identity.handoff(),
                                identity.approval(),identity.admissionIntentDigest(),
                                new ManagedSourceStartupOwnership(store,managedSources),job.request,
                                workerCommand(false),output);
                        coldBuilder=new ProcessBuilder(prepared.command())
                                .directory(prepared.resolved().packageRoot().toFile());
                    } else if(warm==null) {
                        coldBuilder=workerBuilder(false,job.packageId,
                                job.sourceLeaseId==null&&!jobOwnedDispatch?approvedRoot:config.dataDir,
                                job.request.sourceSnapshotDirectory,job.request.sourceSnapshotArchivePath,
                                job.request.outputDirectory,job.request.protocolVersion);
                    }
                    job.workerSpawnStartedNanos=System.nanoTime();
                    process=warm==null?startWorkerProcess(coldBuilder):warm.process;
                    job.workerSpawnedNanos=System.nanoTime();job.process=process;job.processFence=warm==null?new WorkerProcessFence(process):warm.fence;
                    workerInput=process.getOutputStream();
                    if(warm!=null){job.workerDispatch="warm";job.prewarmBootstrapMs=(warm.readyNanos-warm.startedNanos)/1_000_000.0;}
                    job.workerPid=process.pid();job.workerStartTime=process.info().startInstant().orElse(Instant.now());job.startedAt=Instant.now();transition(job,"RUNNING");rememberWorkerProcesses(job,job.processFence);
                    if(warm!=null)warm.transferred();
                }
            } finally {admissionLifecycle.readLock().unlock();}
            BoundedProtectedProcessLog protectedLog=null;
            try {
                Path packageRoot=null;
                try { packageRoot=diagnosticPackageRoot(job); } catch(Exception unavailable) { /* redact host paths without Package context */ }
                String metadata="requestId="+safeCorrelation(job.request==null?null:job.request.requestId)
                        +" jobId="+safeCorrelation(job.id)+" pid="+job.workerPid
                        +" packageId="+safeCorrelation(job.packageId)
                        +" environment="+safeCorrelation(job.request==null?null:job.request.environment)+" component=worker";
                protectedLog=BoundedProtectedProcessLog.open(jobPath,"worker-"+job.workerPid,metadata,packageRoot);
            } catch(Exception unavailable) {
                logJobFailure(job,"worker.stderr-sink.open",unavailable);
            }
            if(warm!=null&&warm.stderrRouter!=null)
                warm.stderrRouter.assignToJob(protectedLog,job.request==null?null:job.request.requestId,job.id,
                        job.request==null?null:job.request.environment);
            else startStderrDrainer(process,"att-server-worker-stderr",protectedLog,job);
            workerInput.write(managedDispatch?workerRequestBytesManaged(job.request):workerRequestBytes(job.request,warm!=null));workerInput.write('\n');workerInput.flush();
            if(!"load".equals(job.command))workerInput.close();
            else synchronized(job) {job.workerControlStream=workerInput;}
            try(var reader=new java.io.BufferedInputStream(process.getInputStream())) {
                att.server.api.internal.WorkerProtocol.Frame frame;
                while((frame=att.server.api.internal.WorkerProtocol.read(reader,att.server.api.internal.WorkerProtocol.MAX_FRAME_BYTES))!=null) {
                    if(frame.oversized()){recordProtocolLimit(job,frame);continue;}
                    handleWorkerEvent(job,frame.text());
                }
            }
            int exit=process.waitFor();job.workerTerminatedNanos=System.nanoTime();job.exitCode=exit;
            if(!job.terminal()) {
                try {
                    if(managedDispatch) {
                        if(!sourceDispatchValid(job))throw new java.io.IOException("Accepted managed source ownership changed during Worker execution");
                    } else if(WorkerRequest.JOB_OWNED_SOURCE_PROTOCOL.equals(job.request.protocolVersion)) {
                        if(!JobOwnedSourceBinding.matches(config.dataDir.resolve("jobs"),job.id,job.request))
                            throw new java.io.IOException("Accepted Job-owned source changed during Worker execution");
                    } else if(job.sourceLeaseId!=null) {
                        if(!sourceDispatchValid(job))throw new java.io.IOException("Accepted source snapshot archive changed during Worker execution");
                    } else {
                        Path executedRoot=acceptedPackageRoot(job);
                        if(job.acceptedPackageTreeDigest==null
                                ||!job.acceptedPackageTreeDigest.equals(SourceRevisionStore.treeDigest(SourceRevisionDomains.PACKAGE_SOURCE,executedRoot)))
                            throw new java.io.IOException("Accepted Package execution snapshot changed during Worker reads");
                        verifyAcceptedCentralSource(job.acceptedCentralSourceRoot,job.acceptedCentralTreeDigest);
                    }
                } catch(Exception changedDuringExecution) {
                    finishQuietly(job,"ERROR",3,"ATT-SERVER-SOURCE-SNAPSHOT-CORRUPTED",
                            "An accepted source snapshot changed while its Worker was reading it");
                    return;
                }
            }
            if(!job.resultReceived&&!job.terminal()) {
                if(job.cancelRequested)finish(job,"CANCELLED",143);
                else {recordWorkerExit(job,exit);finish(job,"ERROR",exit==0?3:exit);}
            }
            else if(!job.terminal()) {String state=exit==0?"PASS":"FAIL";finish(job,state,exit);}
        } catch(InterruptedException e){Thread.currentThread().interrupt();stopWorkerTree(job);if(!job.terminal()){
              // Match clean EOF cancellation: requested cancel stays CANCELLED without a synthetic diagnostic.
              if(job.cancelRequested)finishCancelled(job);
              else finishQuietly(job,"CANCELLED",143,"ATT-SERVER-CANCELLED","Worker was cancelled");
          }}
          catch(Exception e){if(!job.cancelRequested)logJobFailure(job,"worker.transport",e);stopWorkerTree(job);if(!job.terminal()){
              // Forced-stop IOException after cancel must match clean EOF cancel event order (no ATT-SERVER-CANCELLED).
              if(job.cancelRequested)finishCancelled(job);
              else finishQuietly(job,"ERROR",3,"ATT-SERVER-WORKER-FAILED",safeMessage(e));
          }}
        finally {
            stopWorkerTree(job);
            OutputStream workerInput=job.workerControlStream;job.workerControlStream=null;
            if(workerInput!=null)try{workerInput.close();}
            catch(Exception cleanupFailure){logJobFailure(job,"worker.control-stream.close",cleanupFailure);}
            if(warm!=null&&job.processFence!=null&&job.processFence.stopped())try{warm.transferred();}
            catch(Exception cleanupFailure){logJobFailure(job,"worker.prewarm-marker.cleanup",cleanupFailure);}
            boolean stopped=job.processFence==null ? job.process==null||!job.process.isAlive() : job.processFence.stopped();
            if(stopped&&job.process!=null){
                if(job.workerTerminatedNanos==0)job.workerTerminatedNanos=System.nanoTime();
                job.process=null;
                if(!closing)try{store.update(job);}
                catch(Exception persistenceFailure){logJobFailure(job,"worker.termination.persist",persistenceFailure);}
            }
            tasks.remove(job.id);completed.incrementAndGet();
            // A terminal RESULT is not the execution cleanup fence. Publish only
            // after cleanup and admission release, never while this Job is active.
            if(!releaseStoppedWorker(job,lease))deferWorkerRelease(job);
        }
    }

    private void deferWorkerRelease(Job job) {
        if(job==null||closing||!deferredWorkerReleaseIds.add(job.id))return;
        deferredWorkerReleases.add(job);
        // Close the race where artifact publication finishes between the first
        // release attempt and insertion into this deferred queue. The attempt is
        // bounded; a still-pending publication is picked up by periodic retry.
        reconcileWorkerReleases();
    }

    private boolean sourceDispatchValid(Job job) {
        if(!JobSourceDispatchFence.mayStartWorker(store,managedSources,job.id,
                config.managedSourceDispatch,job.packageId))return false;
        if(WorkerRequest.JOB_OWNED_SOURCE_PROTOCOL.equals(job.request.protocolVersion))
            return (job.sourceLeaseId==null||jobSourceClosures.verifyJobOwnedDispatch(job.sourceLeaseId,
                    JobSourceClosureStore.JOB_OWNER_PREFIX+job.id))
                    &&JobOwnedSourceBinding.matches(config.dataDir.resolve("jobs"),job.id,job.request);
        if(job.sourceLeaseId==null)return true;
        return jobSourceClosures.verifyDispatch(job.sourceLeaseId,
                JobSourceClosureStore.JOB_OWNER_PREFIX+job.id,job.request.sourceSnapshotArchivePath,
                job.request.sourceSnapshotArchiveSha256,job.request.sourceSnapshotConfigPath);
    }

    /** Metadata receipt only. An interrupted or OWNED managed Job is still not Worker-runnable. */
    boolean managedSourceOwnershipRecorded(String jobId) {
        return JobSourceDispatchFence.ownershipRecorded(store,managedSources,jobId);
    }

    boolean managedSourceMayDispatch(String jobId) {
        return JobSourceDispatchFence.mayStartWorker(store,managedSources,jobId);
    }

    /** Narrow eligibility for managed dispatch: gate-allowlisted manual local Case
     * RUN with a re-verified durable OWNED binding. Everything else (schedule,
     * rerun/replay, DEBUG/LOAD, gate off, unlisted package) stays on the legacy
     * path or the existing fail-closed rejection. */
    boolean managedDispatchEligible(Job job) {
        return job!=null&&config.managedSourceDispatch.allows(job.packageId)
                &&"run".equals(job.command)&&"manual".equals(job.submissionSource)
                &&job.scheduleOccurrenceId==null&&job.rerunOfJobId==null
                &&managedSources!=null
                &&JobSourceDispatchFence.mayStartWorker(store,managedSources,job.id,
                        config.managedSourceDispatch,job.packageId);
    }

    JobSourceClosureStore.SourceSnapshot sourceSnapshotForOwner(String owner) throws Exception {
        return jobSourceClosures.snapshotForOwner(owner);
    }

    String managedSourceUnavailableReason() { return managedSourceUnavailable; }

    private volatile java.util.List<ManagedSourcePromotionStore.StartupRecovery> lastManagedSourceRecovery=java.util.List.of();
    java.util.List<ManagedSourcePromotionStore.StartupRecovery> lastManagedSourceRecovery() { return lastManagedSourceRecovery; }

    private static boolean managedSourceStorageAllowed(Path dataDir,Boolean override) {
        if(override!=null)return override;
        return ManagedSourcePromotionStore.storageSupported(dataDir);
    }

    private static void validatePinnedPackageRevisionRoot(Path root) throws Exception {
        if(root==null||Files.isSymbolicLink(root)||!Files.isDirectory(root,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                ||!Files.isReadable(root)||!Files.isExecutable(root)||!ServerConfig.hasReadSearchPermissionBits(root)
                ||!root.isAbsolute()||!root.equals(root.toRealPath()))
            throw new JobConflictException("ATT-SOURCE-REVISION-STALE","The approved Package source snapshot is no longer safely available.");
    }
    int reconcileWorkerReleases() {
        int budget=Math.min(64,deferredWorkerReleases.size());
        int attempted=0;
        for(int i=0;i<budget&&!closing;i++) {
            Job job=deferredWorkerReleases.poll();if(job==null)break;
            attempted++;
            AdmissionLease lease=leases.get(job.id);
            if(lease==null||releaseStoppedWorker(job,lease))deferredWorkerReleaseIds.remove(job.id);
            else deferredWorkerReleases.add(job);
        }
        return attempted;
    }
    private boolean releaseStoppedWorker(Job job,AdmissionLease lease) {
        try {if((job.processFence!=null&&!job.processFence.observedStopped())||(job.process!=null&&job.process.isAlive()))return false;}
        catch(RuntimeException unavailable){return false;}
        // A managed source tree is an execution input, so a successful terminal Worker
        // result is not enough to release it: the identity-aware process fence and the
        // H2 finalization receipt must also agree. Retry through the existing deferred
        // release queue if the durable release or filesystem cleanup is temporarily
        // unavailable. Unknown process evidence is still quarantined below and cannot
        // authorize source deletion.
        boolean managedRequested=job.managedSourceOwnerRecorded||ManagedWorkerSourceResolver.requested(job.request);
        boolean unknownManagedProcess=managedRequested&&job.terminal()
                &&((job.workerSpawnStartedNanos!=0&&job.processFence==null)
                ||(job.workerPid!=null&&(job.workerStartTime==null||job.processFence==null
                ||!job.processFence.confirmedStopped(job.workerPid,job.workerStartTime)))
                ||(job.workerPid==null&&(job.processFence!=null||job.process!=null
                ||job.resultReceived||!java.util.Set.of("ERROR","CANCELLED").contains(job.status)
                ||job.exitCode==null)));
        boolean quarantineManagedProcess=job.processFence!=null&&!job.processFence.verified()
                ||unknownManagedProcess;
        if(managedRequested&&job.terminal()) {
            if(quarantineManagedProcess) {
                // Unknown descendant evidence can never authorize source deletion.
                // Durably quarantine (tree retained for operator reconciliation) and
                // reclaim capacity below instead of pinning the lease on deferred
                // retries that can never succeed.
                try {store.quarantineWorker(job.id);}
                catch(Exception unavailable){return false;}
            } else if(managedSources==null) {
                jobs.remove(job.id,job);scheduleArtifactArchive(job.id);
                return false;
            } else {
                try {
                    if(!managedSources.releaseTerminalRun(store,job)) {
                        // Durable release requires completed result finalization, which
                        // includes artifact publication (artifact_recovery starts TRUE).
                        // Publish the archive first, then retry release through the
                        // deferred queue; scheduling it only after a successful release
                        // would deadlock finalization against source cleanup.
                        jobs.remove(job.id,job);scheduleArtifactArchive(job.id);
                        return false;
                    }
                } catch(Exception unavailable){
                    jobs.remove(job.id,job);scheduleArtifactArchive(job.id);
                    return false;
                }
            }
        }
        if(job.processFence!=null&&!job.processFence.verified()) {
            // Reclaim execution capacity only after known processes exit and a durable
            // quarantine independently prohibits publication AND retention across restart.
            try {store.quarantineWorker(job.id);}
            catch(Exception unavailable){return false;}
        }
        if(job.workerTerminatedNanos==0)job.workerTerminatedNanos=System.nanoTime();
        job.process=null;
        if(!closing)try{store.update(job);}
        catch(Exception persistenceFailure){logJobFailure(job,"worker.termination.persist",persistenceFailure);}
        leases.remove(job.id,lease);lease.release();
        if(job.terminal()){jobs.remove(job.id,job);scheduleArtifactArchive(job.id);}
        return true;
    }
    private List<String> workerClasspath() {
        return WorkerRuntimeClasspath.entries(workerLibs,config.workerLibraryDirs);
    }
    private ProcessBuilder workerBuilder(boolean prewarm,String packageId) {
        return workerBuilder(prewarm,packageId,executionPackageRoot(packageId));
    }
    private ProcessBuilder workerBuilder(boolean prewarm,String packageId,Path packageRoot) {
        return workerBuilder(prewarm,packageId,packageRoot,null,null,null,null);
    }
    private ProcessBuilder workerBuilder(boolean prewarm,String packageId,Path packageRoot,
                                         String sourceSnapshotDirectory,String sourceSnapshotArchivePath,
                                         String outputDirectory,String protocolVersion) {
        List<String> command=workerCommand(prewarm);
        if(packageRoot==null)throw new NotFoundException();
        if(sourceSnapshotDirectory!=null) {
            boolean jobOwned=WorkerRequest.JOB_OWNED_SOURCE_PROTOCOL.equals(protocolVersion);
            if(prewarm||outputDirectory==null||(jobOwned?sourceSnapshotArchivePath!=null:sourceSnapshotArchivePath==null))
                throw new IllegalStateException("An accepted source snapshot requires a cold Worker and complete request paths");
        }
        Path workerDirectory=packageRoot;
        if(sourceSnapshotDirectory!=null)workerDirectory=Path.of(sourceSnapshotDirectory).resolve("package");
        return new ProcessBuilder(command).directory(workerDirectory.toFile());
    }
    private List<String> workerCommand(boolean prewarm) {
        List<String> command=new ArrayList<>();command.add(config.javaExecutable.toString());
        if(config.workerHeapInitialMb>0)command.add("-Xms"+config.workerHeapInitialMb+"m");
        if(config.workerHeapMaxMb>0)command.add("-Xmx"+config.workerHeapMaxMb+"m");
        command.add("-cp");command.add(String.join(java.io.File.pathSeparator,workerClasspath()));command.add("att.worker.WorkerMain");
        if(prewarm)command.add("--prewarmed-one-shot");
        return command;
    }
    private boolean environmentFitsPrewarm() {
        // JVM bootstrap options cannot be applied after READY. Keep those
        // deployments on the existing cold path with their original semantics.
        for(String key:List.of("JAVA_TOOL_OPTIONS","JDK_JAVA_OPTIONS","_JAVA_OPTIONS","JAVA_FONTS","FONTCONFIG_FILE","FONTCONFIG_PATH"))
            if(System.getenv(key)!=null&&!System.getenv(key).isBlank())return false;
        long chars=0;
        if(System.getenv().size()>4096)return false;
        for(var entry:System.getenv().entrySet())chars+=entry.getKey().length()+(long)entry.getValue().length();
        return chars<=131072;
    }
    String prewarmRevision(Job job) throws InterruptedException {
        if(job.sourceLeaseId!=null||WorkerRequest.JOB_OWNED_SOURCE_PROTOCOL.equals(job.request.protocolVersion)) {
            job.prewarmFallbackReason="accepted_source_snapshot";
            return null;
        }
        if(!config.executionPool.enabled||!config.executionPool.packageIds.contains(job.packageId)
                ||!("run".equals(job.command)||"debug".equals(job.command)))return null;
        Path initialRoot=executionPackageRoot(job.packageId);
        if(initialRoot==null||!initialRoot.equals(acceptedPackageRoot(job))) {job.prewarmFallbackReason="registry_changed";return null;}
        if(!environmentFitsPrewarm()) {job.prewarmFallbackReason="startup_environment";return null;}
        if(!config.workerLibraryDirs.isEmpty()) {job.prewarmFallbackReason="addon_libraries";return null;}
        if(!config.inspection.enabled) {job.prewarmFallbackReason="inspection_disabled";return null;}
        if(!executionWorkers.hasReadyCapacity(job.packageId)) {job.prewarmFallbackReason="no_ready_worker";return null;}
        long before=System.nanoTime();
        try {
            WorkerRequest request=inspectionRequest(job.packageId,executionPackageRoot(job.packageId),job.request.environment);
            request.inspectionAction="prewarm-eligibility";
            Map<String,Object> eligibility=executeInspection(executionPackageRoot(job.packageId),request);
            if(!Boolean.TRUE.equals(eligibility.get("eligible"))) {job.prewarmFallbackReason="native_resource_environment";return null;}
            Object raw=eligibility.get("revisionDigest");
            if(!(raw instanceof String revision)||!revision.matches("[a-f0-9]{64}")) {job.prewarmFallbackReason="unverified_revision";return null;}
            if(job.request.expectedExecutionRevisionDigest!=null&&!job.request.expectedExecutionRevisionDigest.equals(revision)) {
                job.prewarmFallbackReason="revision_changed";return null;
            }
            return revision;
        } catch(InterruptedException interrupted) {throw interrupted;}
        catch(Exception unavailable) {job.prewarmFallbackReason="inspection_unavailable";return null;}
        finally {job.prewarmEligibilityMs=(System.nanoTime()-before)/1_000_000.0;}
    }
    private void stopWorkerTree(Job job) {
        Process process=job.process;
        if(process==null)return;
        WorkerProcessFence fence=job.processFence;
        if(fence==null){fence=new WorkerProcessFence(process);job.processFence=fence;}
        fence.observe();
        if(!closing)rememberWorkerProcesses(job,fence);
        try {fence.stop(config.gracefulStopMs);}
        catch(InterruptedException interrupted){fence.force();Thread.currentThread().interrupt();}
        finally {if(!closing)rememberWorkerProcesses(job,fence);}
    }
    private void rememberWorkerProcesses(Job job,WorkerProcessFence fence) {
        try {store.rememberWorkerProcesses(job.id,fence.identities());}
        catch(Exception unavailable) {
            fence.unverified(unavailable);
            if(fence.claimFailureReport())logJobFailure(job,"worker.process-fence.persist",unavailable);
            try {store.quarantineWorker(job.id);}
            catch(Exception quarantineFailure) {
                logJobFailure(job,"worker.process-fence.quarantine",quarantineFailure);
            }
            return;
        }
        if(!fence.verified()) {
            if(fence.claimFailureReport()) {
                Throwable cause=fence.incompleteCause();
                if(cause!=null)logJobFailure(job,"worker.process-fence."+fence.incompleteReason(),cause);
                else java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning(
                        "ATT protected process evidence requestId="+safeCorrelation(job.request==null?null:job.request.requestId)
                                +" jobId="+safeCorrelation(job.id)+" pid="+job.workerPid
                                +" component=worker stage=worker.process-fence reason="+fence.incompleteReason());
            }
            try {store.quarantineWorker(job.id);}
            catch(Exception quarantineFailure){logJobFailure(job,"worker.process-fence.quarantine",quarantineFailure);}
        }
    }
    void handleWorkerEvent(Job job,String line) throws Exception {
        JsonNode event=JSON.readTree(line);if(event==null||!event.isObject())return;
        String type=event.path("type").asText("").toUpperCase();
        if("PROTECTED_DIAGNOSTIC".equals(type)) {
            String stage=event.path("stage").asText("validation.unknown");
            String details=event.path("details").asText("");
            if(!details.isBlank())logProtectedWorkerFailure(job,stage,details);
            return;
        }
        Map<String,Object> data=JSON.convertValue(event,Map.class);data.remove("type");data.remove("jobId");Map<String,Object> safe=att.server.api.internal.DiagnosticSanitizer.sanitize(data);
        long eventNanos=System.nanoTime();
        if("STATUS".equals(type)&&job.workerReadyNanos==0)job.workerReadyNanos=eventNanos;
        if(("PROGRESS".equals(type)||"LOG".equals(type))&&job.executionReadyNanos==0)job.executionReadyNanos=eventNanos;
        switch(type){case "STATUS"->{String status=event.path("status").asText("");if("RUNNING".equals(status)&&"PREPARING".equals(job.status))transition(job,"RUNNING");}
            case "PROGRESS"->{Object progress=safe.get("loadProgress");if("load".equals(job.command)&&progress instanceof Map) {
                    Map<String,Object> sanitized=sanitizeLoadProgress((Map<?,?>)progress);
                    Map<String,Object> recorded=sanitized==null?null:recordLoadProgress(job,sanitized);
                    if(recorded==null)safe.remove("loadProgress");else safe.put("loadProgress",recorded);
                } else safe.remove("loadProgress");append(job,"progress",safe);}
            case "LOG"->append(job,"log",safe);case "DIAGNOSTIC"->{
                Object protectedCause=data.get("protectedCause");
                if(protectedCause instanceof String&&!((String)protectedCause).isBlank())
                    logProtectedWorkerFailure(job,"worker.execution",(String)protectedCause);
                safe.remove("protectedCause");
                String eventDiagnostic=JSON.writeValueAsString(safe);
                if(hasClassifiedCause(eventDiagnostic)) {
                    if(job.primaryDiagnosticJson==null)job.primaryDiagnosticJson=eventDiagnostic;
                    if(job.primaryDiagnosticJson.equals(eventDiagnostic))job.diagnosticJson=eventDiagnostic;
                    else addSecondaryDiagnostic(job,safe);
                } else if(job.primaryDiagnosticJson!=null||job.protocolDiagnostic!=null) addSecondaryDiagnostic(job,safe);
                else job.diagnosticJson=eventDiagnostic;
                store.update(job);append(job,"diagnostic",safe);
            }
            case "RESULT"->{
                try { verifyAcceptedExecutionSources(job); }
                catch(Exception corrupted) {
                    finishQuietly(job,"ERROR",3,"ATT-SERVER-SOURCE-SNAPSHOT-CORRUPTED",
                            "An accepted source snapshot changed while its Worker was reading it");
                    return;
                }
                if(job.processFence!=null){job.processFence.observe();rememberWorkerProcesses(job,job.processFence);}
                job.resultReceivedNanos=eventNanos;
                Object workerMetrics=safe.get("workerMetrics");
                if(workerMetrics instanceof Map<?,?>)job.workerMetrics=new LinkedHashMap<>((Map<String,Object>)workerMetrics);
                if(safe.get("loadResultTransport") instanceof Map<?,?> transport) {
                    Map<String,Object> current=job.workerMetrics==null?new LinkedHashMap<>():new LinkedHashMap<>(job.workerMetrics);
                    current.put("loadResultTransport",new LinkedHashMap<>((Map<String,Object>)transport));
                    job.workerMetrics=current;
                }
                String status=event.path("status").asText("ERROR");
                int code=event.path("exitCode").asInt(3);
                if(job.cancelRequested){status="CANCELLED";code=143;}
                Object result=safe.get("result");
                if("load".equals(job.command)) {
                    Map<String,Object> original=result instanceof Map<?,?>?(Map<String,Object>)result:new LinkedHashMap<>();
                    original=loadResultWithProtocolWarning(original,job);
                    Map<String,Object> enriched=new LinkedHashMap<>(original);
                    if(job.request.configurationProvenance!=null) {
                        Map<String,Object> summary=enriched.get("summary") instanceof Map<?,?> existing
                                ?new LinkedHashMap<>((Map<String,Object>)existing):new LinkedHashMap<>();
                        summary.put("configuration",job.request.configurationProvenance);enriched.put("summary",summary);
                        if(job.sourceProvenance!=null)summary.put("sourceProvenance",job.sourceProvenance);
                    }
                    result=att.server.api.LoadTerminalResult.projectOperationResult(enriched,status,code);
                    attachJobDiagnostics((Map<String,Object>)result,job);
                } else if(result instanceof Map<?,?> original&&job.request.configurationProvenance!=null) {
                    Map<String,Object> enriched=new LinkedHashMap<>((Map<String,Object>)original);
                    Map<String,Object> summary=enriched.get("summary") instanceof Map<?,?> existing?new LinkedHashMap<>((Map<String,Object>)existing):new LinkedHashMap<>();
                    summary.put("configuration",job.request.configurationProvenance);
                    if(job.sourceProvenance!=null)summary.put("sourceProvenance",job.sourceProvenance);
                    enriched.put("summary",summary);result=enriched;
                }
                job.resultJson=result==null?"{}":JSON.writeValueAsString(result);
                job.resultReceived=true;
                Object console=safe.get("console");
                finish(job,normalizeTerminal(status),code,console instanceof String consoleLine?consoleLine:null);
            }
            default->append(job,"log",Map.of("message","Worker emitted an unrecognized event"));}
    }
    void recordProtocolLimit(Job job,att.server.api.internal.WorkerProtocol.Frame frame) throws Exception {
        Map<String,Object> diagnostic=new LinkedHashMap<>(att.server.api.LimitDiagnostic.create(
                "ATT-SERVER-WORKER-EVENT-TOO-LARGE","Worker event exceeded the UTF-8 protocol byte limit",
                "worker.protocol.maxFrameBytes",frame.limitBytes,frame.sizeBytes,"worker.transport",
                att.server.api.LimitOutcome.DATA_TRUNCATED,"transport",
                "Reduce progress payloads or keep terminal results within the shared frame budget.",null));
        diagnostic.put("eventType",frame.eventType());diagnostic.put("sizeBytes",frame.sizeBytes);diagnostic.put("limitBytes",frame.limitBytes);
        job.protocolDiagnostic=diagnostic;
        if(!hasPrimaryForJob(job))job.diagnosticJson=JSON.writeValueAsString(diagnostic);
        store.update(job);append(job,"diagnostic",diagnostic);
    }
    void recordWorkerExit(Job job,int exit) throws Exception {
        Map<String,Object> fallback=new LinkedHashMap<>(att.server.api.LimitDiagnostic.create(
                "ATT-SERVER-WORKER-EXITED","Worker exited before delivering a terminal result",
                "worker.processTermination",null,exit,"worker.process",att.server.api.LimitOutcome.EXECUTION_ERROR,
                "execution","Review bounded worker diagnostics and heap pressure before changing process limits.",null));
        fallback.put("exitCode",exit);
        Map<String,Object> diagnostic=new LinkedHashMap<>(job.protocolDiagnostic==null?fallback:job.protocolDiagnostic);
        if(job.protocolDiagnostic!=null)diagnostic.put("workerExit",fallback);
        if(hasPrimaryForJob(job))append(job,"diagnostic",diagnostic);
        else {job.diagnosticJson=JSON.writeValueAsString(diagnostic);append(job,"diagnostic",diagnostic);}
    }
    private boolean hasPrimaryForJob(Job job) {
        return job.primaryDiagnosticJson!=null||(job.protocolDiagnostic==null&&hasPrimaryDiagnostic(job.diagnosticJson));
    }
    private void addSecondaryDiagnostic(Job job,Map<String,Object> diagnostic) {
        if(job.secondaryDiagnostics.size()>=4)return;
        Object code=diagnostic.get("code");
        if(code instanceof String)for(Map<String,Object> existing:job.secondaryDiagnostics)if(code.equals(existing.get("code")))return;
        job.secondaryDiagnostics.add(new LinkedHashMap<>(diagnostic));
    }
    private void attachJobDiagnostics(Map<String,Object> terminal,Job job) throws Exception {
        Object rawSummary=terminal.get("summary");
        if(!(rawSummary instanceof Map<?,?>))return;
        @SuppressWarnings("unchecked") Map<String,Object> summary=(Map<String,Object>)rawSummary;
        Object rawDiagnostics=summary.get("diagnostics");
        Map<String,Object> diagnostics=rawDiagnostics instanceof Map<?,?>
                ?new LinkedHashMap<>((Map<String,Object>)rawDiagnostics):new LinkedHashMap<String,Object>();
        if(job.primaryDiagnosticJson!=null)diagnostics.put("primaryError",JSON.readValue(job.primaryDiagnosticJson,Map.class));
        List<Map<String,Object>> notices=new ArrayList<>();
        Object previous=diagnostics.get("secondaryNotices");
        if(previous instanceof Iterable<?>)for(Object item:(Iterable<?>)previous)
            if(item instanceof Map<?,?>&&notices.size()<2)notices.add(new LinkedHashMap<>((Map<String,Object>)item));
        for(Map<String,Object> secondary:job.secondaryDiagnostics) {
            if(notices.size()>=2)break;
            Object code=secondary.get("code");boolean duplicate=false;
            if(code instanceof String)for(Map<String,Object> notice:notices)if(code.equals(notice.get("code")))duplicate=true;
            if(!duplicate)notices.add(new LinkedHashMap<>(secondary));
        }
        if(!notices.isEmpty())diagnostics.put("secondaryNotices",notices);
        summary.put("diagnostics",diagnostics);
    }
    private boolean hasPrimaryDiagnostic(String diagnosticJson) {
        if(diagnosticJson==null)return false;
        try {
            JsonNode value=JSON.readTree(diagnosticJson);String code=value.path("code").asText("");
            return !code.isBlank()&&!code.startsWith("ATT-SERVER-WORKER-EVENT-TOO-LARGE")
                    &&!code.startsWith("ATT-WORKER-EVENT-TRUNCATED")&&!code.startsWith("ATT-JOURNAL-EVENT-TRUNCATED");
        } catch(Exception invalid){return false;}
    }
    private boolean hasClassifiedCause(String diagnosticJson) {
        if(!hasPrimaryDiagnostic(diagnosticJson))return false;
        try {
            JsonNode value=JSON.readTree(diagnosticJson);
            String outcome=value.path("outcome").asText("");
            return att.server.api.LimitOutcome.EXECUTION_ERROR.name().equals(outcome)
                    ||att.server.api.LimitOutcome.SUBMISSION_REJECTED.name().equals(outcome);
        } catch(Exception invalid){return false;}
    }
    private Map<String,Object> loadResultWithProtocolWarning(Map<String,Object> original,Job job) throws Exception {
        if(job.protocolDiagnostic==null&&job.journalDiagnostic==null&&job.primaryDiagnosticJson==null&&job.secondaryDiagnostics.isEmpty())return original;
        Map<String,Object> result=new LinkedHashMap<String,Object>(original);
        List<Map<String,Object>> diagnostics=new ArrayList<Map<String,Object>>();
        Object existing=result.get("diagnostics");
        if(existing instanceof Iterable<?>)for(Object item:(Iterable<?>)existing)if(item instanceof Map<?,?>&&diagnostics.size()<4)
            diagnostics.add(new LinkedHashMap<String,Object>((Map<String,Object>)item));
        if(hasPrimaryForJob(job)) {
            String primary=job.primaryDiagnosticJson==null?job.diagnosticJson:job.primaryDiagnosticJson;
            Map<?,?> current=JSON.readValue(primary,Map.class);
            String code=String.valueOf(current.get("code"));
            boolean present=false;for(Map<String,Object> item:diagnostics)if(code.equals(item.get("code")))present=true;
            if(!present&&diagnostics.size()<4)diagnostics.add(new LinkedHashMap<String,Object>((Map<String,Object>)current));
        }
        for(Map<String,Object> secondary:job.secondaryDiagnostics)if(diagnostics.size()<4)diagnostics.add(new LinkedHashMap<>(secondary));
        boolean workerNotice=false;
        for(Map<String,Object> item:diagnostics)if("ATT-WORKER-EVENT-TRUNCATED".equals(item.get("code")))workerNotice=true;
        if(job.protocolDiagnostic!=null&&!workerNotice&&diagnostics.size()<4) {
            Number limit=job.protocolDiagnostic.get("limitBytes") instanceof Number?(Number)job.protocolDiagnostic.get("limitBytes"):null;
            Number observed=job.protocolDiagnostic.get("sizeBytes") instanceof Number?(Number)job.protocolDiagnostic.get("sizeBytes"):null;
            String eventType=job.protocolDiagnostic.get("eventType") instanceof String?(String)job.protocolDiagnostic.get("eventType"):"RESULT";
            Map<String,Object> notice=att.server.api.LimitDiagnostic.create("ATT-WORKER-EVENT-TRUNCATED",
                    "Large Worker event details were omitted from the protocol frame","worker.protocol.maxFrameBytes",limit,observed,
                    "worker.protocol",att.server.api.LimitOutcome.DATA_TRUNCATED,"transport",
                    "Inspect the retained report artifact for bounded details",null);
            notice.put("eventType",eventType);diagnostics.add(notice);
        }
        boolean journalNotice=false;
        for(Map<String,Object> item:diagnostics)if("ATT-JOURNAL-EVENT-TRUNCATED".equals(item.get("code")))journalNotice=true;
        if(job.journalDiagnostic!=null&&!journalNotice&&diagnostics.size()<4)
            diagnostics.add(new LinkedHashMap<String,Object>(job.journalDiagnostic));
        if(!diagnostics.isEmpty())result.put("diagnostics",diagnostics);
        return result;
    }
    private String normalizeTerminal(String s){return List.of("PASS","FAIL","ERROR","INVALID","CANCELLED").contains(s)?s:"ERROR";}
    String cancel(String id,String principal) throws Exception {
        if("local".equals(config.authMode))requireJobOwner(id,principal);
        Job j=jobs.get(id);if(j==null){Map<String,Object> stored=store.get(id);if(stored==null||!JOB_ID.matcher(id).matches())throw new NotFoundException();return String.valueOf(stored.get("status"));}
        boolean stopProcess=false;OutputStream controlStream=null;
        AdmissionLease queuedManagedLease=null;
        synchronized(j){if(j.terminal())return j.status;append(j,"status",Map.of("jobId",id,"status","CANCEL_REQUESTED"));
            Process p=j.process;if(p==null){FutureTask<Void> task=tasks.remove(id);boolean cancelled=false;if(task!=null){cancelled=task.cancel(false);workers.remove(task);if(cancelled&&!ManagedWorkerSourceResolver.requested(j.request)){AdmissionLease lease=leases.remove(id);if(lease!=null)lease.release();}}finish(j,"CANCELLED",143);jobs.remove(id,j);scheduleArtifactArchive(id);
                // A queued managed Job that never dispatched still owns its tree:
                // retain the lease and release through the same terminal path (and
                // deferred retry) as an executed Job, instead of leaking OWNED/BOUND.
                if(cancelled&&ManagedWorkerSourceResolver.requested(j.request))queuedManagedLease=leases.get(id);}
            else {j.cancelRequested=true;controlStream=j.workerControlStream;stopProcess=true;}}
        if(queuedManagedLease!=null&&!releaseStoppedWorker(j,queuedManagedLease))deferWorkerRelease(j);
        // Never hold the Job monitor while waiting for the Worker to exit. The
        // protocol reader needs that same monitor to accept the final live LOAD
        // snapshot and RESULT during graceful cancellation.
        if(stopProcess) {
            boolean workerStopped=false;
            if("load".equals(j.command)) {
                long readyDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
                while(controlStream==null&&System.nanoTime()<readyDeadline) {
                    if(j.process==null||!j.process.isAlive())break;
                    Thread.sleep(5L);controlStream=j.workerControlStream;
                }
            }
            if("load".equals(j.command)&&controlStream!=null) {
                try {controlStream.write(JSON.writeValueAsBytes(Map.of("type","CANCEL","jobId",id)));controlStream.write('\n');controlStream.flush();}
                catch(Exception unavailable) { /* Fall back to process termination below. */ }
                try {
                    WorkerProcessFence fence=j.processFence;
                    if(fence!=null)workerStopped=fence.awaitStopped(config.gracefulStopMs);
                    else {Process process=j.process;workerStopped=process==null||process.waitFor(config.gracefulStopMs,TimeUnit.MILLISECONDS);}
                } catch(InterruptedException interrupted) {Thread.currentThread().interrupt();}
            }
            if(!workerStopped)stopWorkerTree(j);
            // Let the protocol reader consume any RESULT frame already written
            // before the Worker exited. It owns terminal persistence for an
            // active process; this fallback is only for a Worker that closed
            // without a result.
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
            while(!j.terminal()&&System.nanoTime()<deadline)Thread.sleep(5L);
            synchronized(j){if(!j.terminal())finish(j,"CANCELLED",143);}
        }
        store.audit(principal,"CANCEL",id,j.packageId,"CANCELLED");return j.status;
    }
    Map<String,Object> pinJob(String id,boolean pinned,String actor) throws Exception {return pinJob(id,pinned,null,actor);}
    Map<String,Object> pinJob(String id,boolean pinned,String reason,String actor) throws Exception {
        if(id==null||!JOB_ID.matcher(id).matches())throw new NotFoundException();
        if("local".equals(config.authMode)&&!store.isActiveUser(actor))throw new NotFoundException();
        String safeReason=pinReason(pinned?reason:null);
        if(!store.setPinned(id,pinned,actor,safeReason)){
            if(!store.jobRowExists(id))throw new NotFoundException();
            store.audit(actor,"JOB_PIN",id,null,"REJECTED");
            throw new JobConflictException("ATT-SERVER-JOB-NOT-ELIGIBLE","Only terminal RUN/Debug/LOAD Jobs not being deleted can be pinned");
        }
        return jobRecord(id);
    }
    List<Map<String,Object>> pinJobs(List<String> ids,boolean pinned,String reason,String actor) throws Exception {
        if(ids==null||ids.isEmpty()||ids.size()>100)throw new IllegalArgumentException("Select 1 to 100 Job IDs");
        for(String id:ids)if(id==null||!JOB_ID.matcher(id).matches())throw new IllegalArgumentException("Invalid Job ID");
        String safeReason=pinReason(pinned?reason:null);List<Map<String,Object>> outcomes=new ArrayList<>();
        for(String id:new java.util.LinkedHashSet<>(ids)) {
            try {
                if("local".equals(config.authMode)&&!store.isActiveUser(actor))throw new NotFoundException();
                String outcome=store.setPinnedOutcome(id,pinned,actor,safeReason);
                if("NOT_ELIGIBLE".equals(outcome)&&!store.jobRowExists(id))outcome="UNAVAILABLE";
                if(List.of("NOT_ELIGIBLE","UNAVAILABLE").contains(outcome))store.audit(actor,"JOB_PIN",id,null,outcome);
                outcomes.add(Map.of("jobId",id,"outcome",outcome));
            }
            catch(NotFoundException missing){outcomes.add(Map.of("jobId",id,"outcome","UNAVAILABLE"));}
            catch(Exception failed){store.audit(actor,"JOB_PIN",id,null,"FAILED");outcomes.add(Map.of("jobId",id,"outcome","FAILED"));}
        }
        return outcomes;
    }
    private static String pinReason(String reason) {
        if(reason==null)return null;String trimmed=reason.trim();if(trimmed.isEmpty())return null;
        if(trimmed.length()>200)throw new IllegalArgumentException("pinReason must be at most 200 characters");
        for(int i=0;i<trimmed.length();i++)if(Character.isISOControl(trimmed.charAt(i)))throw new IllegalArgumentException("pinReason must not contain control characters");
        String safe=att.security.SecretProtection.text(trimmed);
        if(safe.length()>200)throw new IllegalArgumentException("pinReason must be at most 200 characters after secret redaction");
        return safe;
    }
    List<Map<String,Object>> deleteJobs(List<String> ids,String actor) throws Exception {
        if(ids==null||ids.isEmpty()||ids.size()>100)throw new IllegalArgumentException("Select 1 to 100 Job IDs");
        for(String id:ids)if(id==null||!JOB_ID.matcher(id).matches())throw new IllegalArgumentException("Invalid Job ID");
        List<Map<String,Object>> results=new ArrayList<>();
        for(String id:new java.util.LinkedHashSet<>(ids)) {
            try {results.add(deleteJob(id,actor));}
            catch(NotFoundException unavailable){results.add(deletionOutcome(id,actor,"UNAVAILABLE"));}
        }
        return results;
    }
    private Map<String,Object> deletionOutcome(String id,String actor,String outcome) throws Exception {
        store.audit(actor,"JOB_DELETE",id,null,outcome);
        return Map.of("jobId",id,"outcome",outcome);
    }
    Map<String,Object> deleteJob(String id,String actor) throws Exception {
        return setDeletionRequested(id,true,actor);
    }
    List<Map<String,Object>> setDeletionRequested(List<String> ids,boolean requested,String actor) throws Exception {
        if(ids==null||ids.isEmpty()||ids.size()>100)throw new IllegalArgumentException("Provide 1 to 100 Job IDs");
        for(String id:ids)if(id==null||!JOB_ID.matcher(id).matches())throw new IllegalArgumentException("Invalid Job ID");
        List<Map<String,Object>> outcomes=new ArrayList<>();
        for(String id:new java.util.LinkedHashSet<>(ids)) {
            try {outcomes.add(setDeletionRequested(id,requested,actor));}
            catch(NotFoundException unavailable){outcomes.add(deletionOutcome(id,actor,"UNAVAILABLE"));}
            catch(Exception failed){outcomes.add(deletionOutcome(id,actor,"FAILED"));}
        }return outcomes;
    }
    Map<String,Object> setDeletionRequested(String id,boolean requested,String actor) throws Exception {
        if(id==null||!JOB_ID.matcher(id).matches())throw new IllegalArgumentException("Invalid Job ID");
        if("local".equals(config.authMode)&&!store.isActiveUser(actor))throw new NotFoundException();
        // A fully removed Job needs no archive fence: mark/unmark cannot change retention state.
        if(!store.jobRowExists(id))return deletionMarkOutcome(id,requested,actor);
        if(!artifactLifecycle.writeLock().tryLock()) {
            // Concurrent archive readers can hold the fence while reconcile finishes removing the row.
            if(!store.jobRowExists(id))return deletionMarkOutcome(id,requested,actor);
            return deletionOutcome(id,actor,"ARCHIVE_BUSY");
        }
        try {
            if(requested&&(jobs.containsKey(id)||pendingArtifactJobs.contains(id)||store.workerMayBeAlive(id)))return deletionOutcome(id,actor,"JOB_BUSY");
            return deletionMarkOutcome(id,requested,actor);
        } finally {artifactLifecycle.writeLock().unlock();}
    }
    private Map<String,Object> deletionMarkOutcome(String id,boolean requested,String actor) throws Exception {
        String outcome=store.setDeletionRequested(id,requested,actor,System.currentTimeMillis());
        Map<String,Object> response=new LinkedHashMap<>();response.put("jobId",id);response.put("outcome",outcome);
        Map<String,Object> current=store.get(id);response.put("deletionState",current==null?null:current.get("deletionState"));
        return response;
    }
    /** Five-second bounded cadence, with at least thirty seconds to cancel a pending mark. */
    void cleanupRequestedDeletions() throws Exception {
        long before=System.currentTimeMillis()-30_000;
        for(String id:store.requestedDeletionIds(before)) {
            if(!artifactLifecycle.writeLock().tryLock())break;
            try {
                if(jobs.containsKey(id)||pendingArtifactJobs.contains(id)||store.workerMayBeAlive(id))continue;
                store.claimRequestedDeletion(id,before);
            } finally {artifactLifecycle.writeLock().unlock();}
        }
        reconcileDeletingJobs();
    }
    private void cleanupRequestedDeletionsSafely() {
        try {cleanupRequestedDeletions();}
        catch(Exception failed){java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning("Unable to clean pending deletions: "+safeMessage(failed));}
    }

    void requireJobOwner(String id,String principal) throws Exception {
        if(!JOB_ID.matcher(id).matches())throw new NotFoundException();
        if(store.get(id)==null)throw new NotFoundException();
        if("local".equals(config.authMode)&&!store.isActiveUser(principal))throw new NotFoundException();
    }
    private boolean sutAdminPrincipal(String principal) {
        if(!"local".equals(config.authMode)||principal==null)return false;
        try {Map<String,Object> user=store.authUser(principal);return user!=null&&Boolean.TRUE.equals(user.get("active"))&&"ADMIN".equals(user.get("role"));}
        catch(Exception unavailable){return false;}
    }
    Map<String,Object> sutMetricSources(String principal,boolean admin) throws Exception {
        LiveSutSourceOperation operation=liveSutSourceOperation();
        Map<String,Object> result=sutMetrics.listSources(principal,admin,operation.catalog());
        return withLiveSourceContext(result,operation.context(),operation.catalog());
    }
    Map<String,Object> sutMetricProfiles(String principal,boolean admin) throws Exception {
        LiveSutSourceOperation operation=liveSutSourceOperation();
        Map<String,Object> result=sutMetrics.listProfiles(principal,admin,operation.catalog());
        return withLiveSourceContext(result,operation.context(),operation.catalog());
    }
    Map<String,Object> sutMetricSourcesV2(String principal,boolean admin) throws Exception {
        LiveSutSourceOperation operation=liveSutSourceOperation();
        Map<String,Object> result=sutMetrics.listMetricSources(principal,admin,operation.catalog());
        return withLiveSourceContext(result,operation.context(),operation.catalog());
    }
    Map<String,Object> sutMetricGroups(String principal,boolean admin) throws Exception {
        LiveSutSourceOperation operation=liveSutSourceOperation();
        Map<String,Object> result=sutMetrics.listGroups(admin,operation.catalog());
        return withLiveSourceContext(result,operation.context(),operation.catalog());
    }
    Map<String,Object> packageSutMetricsCatalog(String packageId,String environment,String principal,boolean admin) throws Exception {
        ResolvedLiveSourceContext context=resolveLiveSourceContext(packageId,null);Path root=context.packageRoot();
        String selectedEnvironment=environment==null||environment.isBlank()?null:inspectionEnvironment(environment,"environment");
        if(selectedEnvironment==null)
            selectedEnvironment=new att.config.FrameworkConfigLoader().loadDiscovery(
                    context.globalConfigPath(),context.globalConfigRoot(),root,null).environment();
        config.packageConfiguration.authorizeEnvironment(selectedEnvironment,environment!=null&&!environment.isBlank());
        context=context.withEnvironment(selectedEnvironment);
        att.config.FrameworkConfig framework=new att.config.FrameworkConfigLoader().loadDiscovery(
                context.globalConfigPath(),context.globalConfigRoot(),root,selectedEnvironment);
        SutMetricsService.BusinessCallContext catalogContext=new SutMetricsService.BusinessCallContext(
                packageId,root,context.globalConfigPath(),context.globalConfigRoot(),selectedEnvironment,
                null,null,Set.of(),List.of(),framework);
        Map<String,Object> catalog=sutMetrics.packageCatalog(root,packageId,selectedEnvironment,principal,admin,catalogContext);
        catalog.put("canEdit",false);
        return withLiveSourceContext(catalog,context);
    }
    Map<String,Object> testSutMetricSource(String id) throws Exception {
        LiveSutSourceOperation operation=liveSutSourceOperation();
        // The Servlet authorizes the ADMIN-only connection-test route before this method.
        // Recheck the trusted registry binding and observed Config digest immediately before any probe.
        validateLiveSourceContext(operation.context());
        sutMetrics.validateLiveConfiguredCatalog(operation.catalog());
        Map<String,Object> result=sutMetrics.testSource(id,operation.catalog());
        return withLiveSourceContext(result,operation.context(),operation.catalog());
    }
    Map<String,Object> previewSutMetrics(Map<String,Object> observability,String principal,boolean admin) throws Exception {
        LiveSutSourceOperation operation=liveSutSourceOperation();
        Map<String,Object> result=sutMetrics.previewResolution(observability,principal,admin,
                operation.catalog());
        return withLiveSourceContext(result,operation.context(),operation.catalog());
    }

    private record LiveSutSourceOperation(ResolvedLiveSourceContext context,
                                          SutMetricsService.LiveConfiguredCatalog catalog) { }

    private LiveSutSourceOperation liveSutSourceOperation() throws Exception {
        ResolvedLiveSourceContext context=resolveLiveSourceContext(null,null);
        SutMetricsService.LiveConfiguredCatalog catalog=sutMetrics.loadLiveConfiguredCatalog(
                context.globalConfigPath(),context.globalConfigRoot());
        context=context.withEnvironment(catalog.environment()).withGlobalConfigSha256(catalog.configSha256());
        validateLiveSourceContext(context);
        sutMetrics.validateLiveConfiguredCatalog(catalog);
        return new LiveSutSourceOperation(context,catalog);
    }

    private Map<String,Object> withLiveSourceContext(Map<String,Object> result,ResolvedLiveSourceContext context) throws Exception {
        return withLiveSourceContext(result,context,null);
    }

    private Map<String,Object> withLiveSourceContext(Map<String,Object> result,ResolvedLiveSourceContext context,
                                                     SutMetricsService.LiveConfiguredCatalog catalog) throws Exception {
        List<Map<String,Object>> scopes=new ArrayList<>();
        scopes.add(liveSourceMigrationScope("CENTRAL_RUNTIME_CONFIG",SourceRevisionDomains.CENTRAL_SCOPE_ID,
                SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG,context.globalConfigRoot()));
        if(context.packageId()!=null)scopes.add(liveSourceMigrationScope("PACKAGE_SOURCE",context.packageId(),
                SourceRevisionDomains.PACKAGE_SOURCE,context.packageRoot()));
        boolean reconciliationRequired=scopes.stream().anyMatch(scope->!"MATCHED".equals(scope.get("state")));
        Map<String,Object> sourceContext=sutFields("sourceRole","LIVE","packageId",context.packageId(),
                "environment",context.environment(),"runtimeIdentity",sutFields("serverVersion",context.serverVersion(),
                        "serverCommit",context.serverCommit(),"workerSchemaRegistryDigest",context.workerSchemaRegistryDigest()),
                "migrationHandoff",sutFields("schemaVersion","att-live-source-migration-handoff/v1",
                        "state",reconciliationRequired?"RECONCILIATION_REQUIRED":"NO_DIVERGENCE_DETECTED",
                        "scopes",scopes,"executionCutover",sutFields("state","BLOCKED_PENDING_PHASE_3",
                                "ownerIssue","#447","liveApprovalDispatchEnabled",Boolean.FALSE)));
        if(context.globalConfigSha256()!=null)sourceContext.put("globalConfigSha256",context.globalConfigSha256());
        result.put("sourceContext",sourceContext);
        validateLiveSourceContext(context);
        if(catalog!=null)sutMetrics.validateLiveConfiguredCatalog(catalog);
        return result;
    }

    private Map<String,Object> liveSourceMigrationScope(String scope,String id,String domain,Path root) {
        try {
            boolean matches=sourceFileTransaction.configuredSourceMatchesActive(domain,id,root);
            return sutFields("scope",scope,"id",id,"state",matches?"MATCHED":"DIVERGED");
        } catch(Exception unavailable) {
            return sutFields("scope",scope,"id",id,"state","UNVERIFIED");
        }
    }
    Map<String,Object> sutMetricsJob(String id,String principal,boolean admin,String range,String step,String targetId,
                                     String profilePath,int offset,int limit,String queryId,boolean live) throws Exception {
        Map<String,Object> row=store.get(id);
        if(row==null||!"load".equals(row.get("command")))throw new NotFoundException();
        Map<String,Object> snapshot=sutMetrics.snapshotForJob(id);
        if(snapshot==null)return sutFields("schemaVersion",SutMetricsService.COLLECTION_SCHEMA,"state","DISABLED","jobId",id,"items",List.of());
        sutMetrics.authorizeSnapshot(snapshot,principal,admin);
        if(live) {
            if(terminal(id))return sutFields("schemaVersion","att-sut-metrics-live/v1","state","ENDED","jobId",id,
                    "snapshotId",snapshot.get("snapshotId"),"items",List.of(),"message","LOAD has ended; use the post-run collection.");
            Instant started=liveLoadStart(id,row);
            if(terminal(id))return sutFields("schemaVersion","att-sut-metrics-live/v1","state","ENDED","jobId",id,
                    "snapshotId",snapshot.get("snapshotId"),"items",List.of(),"message","LOAD has ended; use the post-run collection.");
            Map<String,Object> preview=sutMetrics.livePreview(id,principal,admin,started,range,step,targetId,profilePath);
            Map<String,Object> result=resultRecord(id);
            Map<String,Object> acceptance=sutPerformanceAcceptance(id,principal,admin,(JsonNode)result.get("result"));
            if(acceptance!=null)preview.put("performanceAcceptance",acceptance);
            return preview;
        }
        Map<String,Object> page=sutMetrics.readCollectionPage(id,offset,limit,queryId,targetId,profilePath);
        Map<String,Object> response=new LinkedHashMap<>();response.put("schemaVersion","att-sut-metrics-job/v1");
        response.put("state",page.get("manifest") instanceof Map<?,?> manifest?manifest.get("state"):"PENDING");
        response.put("jobId",id);response.put("snapshotId",snapshot.get("snapshotId"));
        response.put("livePreview",snapshot.get("livePreview"));response.put("collection",page.get("manifest"));
        response.put("groups",page.get("groups"));response.put("items",page.get("items"));response.put("nextOffset",page.get("nextOffset"));
        response.put("provisional",page.get("provisional"));
        response.put("thresholdEvaluation",thresholdEvaluationOrUnavailable(id,snapshot));
        Map<String,Object> result=resultRecord(id);
        Map<String,Object> acceptance=sutPerformanceAcceptance(id,principal,admin,(JsonNode)result.get("result"));
        if(acceptance!=null)response.put("performanceAcceptance",acceptance);
        return response;
    }

    Map<String,Object> sutPerformanceAcceptance(String id,String principal,boolean admin,JsonNode result) throws Exception {
        Map<String,Object> row=store.get(id);
        if(row==null)throw new NotFoundException();
        if(!"load".equals(row.get("command")))return null;
        Map<String,Object> snapshot=null;
        boolean snapshotUnavailable=false;
        try { snapshot=sutMetrics.snapshotForJob(id); }
        catch(Exception unavailable) { snapshotUnavailable=true; }
        List<Map<String,Object>> rules=snapshot==null?List.of():sutMaps(snapshot.get("thresholds"));
        if(!snapshotUnavailable) {
            if(snapshot==null||rules.isEmpty())return null;
            try { sutMetrics.authorizeSnapshot(snapshot,principal,admin); }
            catch(NotFoundException denied) { return null; }
        }

        Map<String,Object> evaluation=snapshotUnavailable
                ?sutMetrics.evaluationError(null,"UNAVAILABLE","SUT_SNAPSHOT_UNAVAILABLE",
                        "The immutable SUT Metrics Job snapshot is unavailable.",2)
                :thresholdEvaluationOrUnavailable(id,snapshot);
        String externalState=String.valueOf(evaluation.getOrDefault("state","PENDING"));
        Map<String,Object> sutThresholds=evaluation.get("sutThresholds") instanceof Map<?,?> values
                ?JSON.convertValue(values,Map.class):Map.of();
        JsonNode summary=result==null?JSON.createObjectNode():result.path("summary");
        JsonNode nativePerformance=summary.path("performance");
        JsonNode nativeThresholdNode=summary.path("thresholds");
        Map<String,Object> nativeThresholds=nativeThresholdNode.isObject()
                ?new LinkedHashMap<>(JSON.convertValue(nativeThresholdNode,Map.class)):new LinkedHashMap<>();
        boolean nativeConfigured=nativeThresholdNode.path("total").asInt(0)>0;
        Map<String,Object> workloadThresholds=new LinkedHashMap<>();
        JsonNode workloads=summary.path("workloads");
        if(workloads.isObject()) {
            var workloadFields=workloads.fields();
            while(workloadFields.hasNext()) {
                var workload=workloadFields.next();
                JsonNode thresholds=workload.getValue().path("thresholds");
                if(thresholds.path("total").asInt(0)>0) {
                    nativeConfigured=true;
                    workloadThresholds.put(workload.getKey(),JSON.convertValue(thresholds,Map.class));
                }
            }
        }
        if(!workloadThresholds.isEmpty())nativeThresholds.put("workloads",workloadThresholds);
        String nativeVerdict=nativePerformanceVerdict(summary);
        String executionStatus=summary.path("executionStatus").asText(nativePerformance.path("executionStatus").asText(
                summary.path("execution").path("status").asText(String.valueOf(row.get("status")))));
        boolean requiredRules=snapshotUnavailable||rules.stream().anyMatch(rule->!Boolean.FALSE.equals(rule.get("required")));
        boolean active=!List.of("PASS","FAIL","ERROR","INVALID","CANCELLED").contains(String.valueOf(row.get("status")));
        int externalAttempt=evaluation.get("attempt") instanceof Number attempt?attempt.intValue():0;
        String combined=combinedPerformanceVerdict(active,requiredRules,nativeConfigured,nativeVerdict,externalState,externalAttempt);
        Map<String,Object> external=new LinkedHashMap<>();
        for(String key:List.of("state","complete","attempt","collectionState","evaluatedAt","window","completeness","diagnostics"))
            if(evaluation.containsKey(key))external.put(key,evaluation.get(key));
        if("PENDING".equals(externalState)||"EVALUATING".equals(externalState))
            external.put("reason","SUT threshold evaluation is waiting for complete post-run collection evidence.");
        return sutFields("schemaVersion","att-load-performance-acceptance/v1","jobId",id,
                "executionStatus",executionStatus,"nativePerformanceVerdict",nativeVerdict,
                "nativeLoadThresholds",nativeThresholds,"externalEvaluationStatus",externalState,
                "externalEvaluation",external,"sutThresholds",sutThresholds,
                "performanceVerdict",combined);
    }

    private Map<String,Object> thresholdEvaluationOrUnavailable(String id,Map<String,Object> snapshot) {
        try { return sutMetrics.thresholdEvaluationStatus(id); }
        catch(Exception unavailable) {
            return sutMetrics.evaluationError(snapshot,"UNAVAILABLE","THRESHOLD_EVALUATION_UNAVAILABLE",
                    "The persisted SUT threshold evaluation is unavailable.",2);
        }
    }

    static String nativePerformanceVerdict(JsonNode summary) {
        JsonNode nativePerformance=summary==null?JSON.createObjectNode():summary.path("performance");
        JsonNode thresholds=summary==null?JSON.createObjectNode():summary.path("thresholds");
        return (summary==null?JSON.createObjectNode():summary).path("performanceVerdict").asText(
                nativePerformance.path("verdict").asText(thresholds.path("performanceVerdict").asText("NOT_EVALUATED")));
    }

    static String combinedPerformanceVerdict(boolean executionActive,boolean requiredSutRules,
                                             boolean nativeConfigured,String nativeVerdict,String externalState,
                                             int externalAttempt) {
        if("NOT_MET".equals(nativeVerdict)||"NOT_MET".equals(externalState))return "NOT_MET";
        if(executionActive&&(requiredSutRules||nativeConfigured))return "PENDING";
        if(requiredSutRules&&(Set.of("PENDING","EVALUATING").contains(externalState)
                ||"ERROR".equals(externalState)&&externalAttempt<2))return "PENDING";
        if(requiredSutRules&& !"MET".equals(externalState))return "NOT_EVALUATED";
        if(nativeConfigured&&"PENDING".equals(nativeVerdict))return "PENDING";
        if(nativeConfigured&& !"MET".equals(nativeVerdict))return "NOT_EVALUATED";
        if(requiredSutRules||nativeConfigured)return "MET";
        return "NOT_EVALUATED";
    }

    private static List<Map<String,Object>> sutMaps(Object value) {
        if(!(value instanceof List<?> rows))return List.of();
        List<Map<String,Object>> output=new ArrayList<>();
        for(Object row:rows)if(row instanceof Map<?,?> map)output.add(JSON.convertValue(map,Map.class));
        return output;
    }
    private Instant liveLoadStart(String id,Map<String,Object> row) {
        Job active=jobs.get(id);
        if(active!=null&&active.terminal())return null;
        if(active!=null&&active.loadProgress!=null&&active.loadProgress.get("elapsedMs") instanceof Number elapsed&&elapsed.longValue()>=0) {
            Object capturedAt=active.loadProgress.get("capturedAt");
            if(capturedAt instanceof String timestamp) {
                try { return Instant.parse(timestamp).minusMillis(elapsed.longValue()); }
                catch(RuntimeException ignored) { }
            }
            if(active.startedAt!=null)return active.startedAt;
        }
        if(active!=null&&!active.terminal())return null;
        try {
            String result=String.valueOf(row.get("resultJson"));JsonNode root=JSON.readTree(result);
            JsonNode summary=root.path("summary"),execution=summary.path("execution");
            Instant start=parseInstant(execution.path("startedAt").asText(null));
            if(start!=null)return start;
            start=parseInstant(summary.path("startedAt").asText(null));if(start!=null)return start;
        } catch(Exception ignored) { }
        if(active!=null&&active.loadProgress!=null&&active.finishedAt!=null&&active.loadProgress.get("elapsedMs") instanceof Number elapsed&&elapsed.longValue()>0)
            return active.finishedAt.minusMillis(elapsed.longValue());
        return null;
    }
    private static Instant parseInstant(String value) { try {return value==null?null:Instant.parse(value);}catch(Exception invalid){return null;} }
    private Instant[] loadExecutionWindow(Job job) {
        return loadExecutionWindow(job.resultJson,job.loadProgress,job.finishedAt);
    }
    private Instant[] loadExecutionWindow(Map<String,Object> row) {
        Map<String,Object> progress=row.get("loadProgress") instanceof Map<?,?> value?JSON.convertValue(value,Map.class):null;
        return loadExecutionWindow(row.get("resultJson") instanceof String value?value:null,progress,parseInstant(String.valueOf(row.get("finishedAt"))));
    }
    private Instant[] loadExecutionWindow(String resultJson,Map<String,Object> loadProgress,Instant finishedAt) {
        Instant start=null,end=null;
        try {
            JsonNode root=JSON.readTree(resultJson==null?"{}":resultJson),summary=root.path("summary"),execution=summary.path("execution");
            start=parseInstant(execution.path("startedAt").asText(null));end=parseInstant(execution.path("endedAt").asText(null));
            if(start==null)start=parseInstant(summary.path("startedAt").asText(null));
            if(end==null)end=parseInstant(summary.path("endedAt").asText(null));
        } catch(Exception ignored) { }
        if(start==null&&loadProgress!=null&&finishedAt!=null&&loadProgress.get("elapsedMs") instanceof Number elapsed&&elapsed.longValue()>0)
            start=finishedAt.minusMillis(elapsed.longValue());
        if(end==null)end=finishedAt;
        return new Instant[]{start,end};
    }
    private List<Map<String,Object>> loadExecutionPhaseWindows(Job job) {
        return loadExecutionPhaseWindows(job.resultJson);
    }
    private List<Map<String,Object>> loadExecutionPhaseWindows(Map<String,Object> row) {
        return loadExecutionPhaseWindows(row.get("resultJson") instanceof String value?value:null);
    }
    private List<Map<String,Object>> loadExecutionPhaseWindows(String resultJson) {
        try {
            JsonNode phases=JSON.readTree(resultJson==null?"{}":resultJson).path("summary").path("timing").path("phases");
            if(!phases.isArray()||phases.size()>8)return List.of();
            List<Map<String,Object>> result=new ArrayList<>();
            for(JsonNode phase:phases)if(phase.isObject())result.add(JSON.convertValue(phase,Map.class));
            return result;
        } catch(Exception ignored) { return List.of(); }
    }
    private static Map<String,Object> sutFields(Object... values) {
        Map<String,Object> result=new LinkedHashMap<>();
        for(int i=0;i<values.length;i+=2)result.put((String)values[i],values[i+1]);
        return result;
    }
    List<Map<String,Object>> jobsFor(String principal,String search) throws Exception {
        return jobsFor(principal,search,false);
    }
    List<Map<String,Object>> jobsFor(String principal,String search,boolean pinnedOnly) throws Exception {
        return store.list(100,search,pinnedOnly);
    }
    List<Map<String,Object>> loadJobsFor(String principal,int offset,int limit) throws Exception {
        return loadJobsFor(principal,offset,limit,null,false);
    }
    List<Map<String,Object>> loadJobsFor(String principal,int offset,int limit,String search,boolean pinnedOnly) throws Exception {
        if(principal==null||principal.isBlank())throw new IllegalArgumentException("A server-resolved request identity is required");
        if(offset<0||offset>1000000||limit<1||limit>100)throw new IllegalArgumentException("Load job pagination is invalid");
        int fetch=limit==Integer.MAX_VALUE?limit:limit+1;
        if("local".equals(config.authMode)&&!store.isActiveUser(principal))throw new NotFoundException();
        return store.listLoad(fetch,offset,search,pinnedOnly);
    }
    Job job(String id){if(!JOB_ID.matcher(id).matches())throw new NotFoundException();Job j=jobs.get(id);if(j==null)throw new NotFoundException();return j;}
    Map<String,Object> jobRecord(String id) throws Exception {
        if(!JOB_ID.matcher(id).matches())throw new NotFoundException();
        Job active=jobs.get(id);
        if(active!=null) {
            // Terminal status must not become visible before finish() has persisted
            // the result, diagnostic, and final event. All of these share the Job monitor.
            synchronized(active) {
                Map<String,Object> view=active.view();
                view.put("pinned",false);
                if(active.sourceLeaseId!=null||active.request!=null
                        &&WorkerRequest.JOB_OWNED_SOURCE_PROTOCOL.equals(active.request.protocolVersion))
                    projectSnapshotAvailability(view,JobSourceClosureStore.JOB_OWNER_PREFIX+id);
                // Only terminal jobs can be pinned. Keep active polling independent
                // of database connection/flush costs.
                if(active.terminal()) {
                    Map<String,Object> persisted=store.get(id);
                    if(persisted!=null)for(String key:List.of("pinned","pinnedAt","pinnedBy","pinReason"))view.put(key,persisted.get(key));
                }
                return view;
            }
        }
        Map<String,Object> record=store.get(id);if(record==null)throw new NotFoundException();
        if(record.containsKey("sourceProvenance"))projectSnapshotAvailability(record,JobSourceClosureStore.JOB_OWNER_PREFIX+id);
        Map<String,String> replayMetadata=store.executionSpec(id);
        if(replayMetadata!=null&&replayMetadata.get("rerunOfJobId")!=null)record.put("rerunOfJobId",replayMetadata.get("rerunOfJobId"));
        record.put("executionType",Job.executionType(String.valueOf(record.get("command"))));
        record.remove("resultJson");record.remove("diagnosticJson");
        String performance=(String)record.remove("performanceJson");
        if(performance!=null&&!performance.isBlank())record.put("performance",JSON.readValue(performance,Map.class));
        record.put("archiveMetrics",store.archiveMetrics(id));
        return record;
    }

    private static Map<String,Object> sanitizeLoadProgress(Map<?,?> raw) {
        if(!"att-load-live-progress/v1".equals(raw.get("schemaVersion")))return null;
        long elapsed=boundedLong(raw.get("elapsedMs"),0L,Long.MAX_VALUE);if(elapsed<0)return null;
        Map<String,Object> snapshot=new LinkedHashMap<>();snapshot.put("schemaVersion","att-load-live-progress/v1");
        String runId=safeProgressName(raw.get("runId"));if(!runId.isBlank())snapshot.put("runId",runId);
        String captured=raw.get("capturedAt") instanceof String?(String)raw.get("capturedAt"):null;
        if(captured==null||captured.length()>40||!validTimestamp(captured))return null;
        snapshot.put("capturedAt",captured);snapshot.put("elapsedMs",elapsed);
        String phase=raw.get("phase") instanceof String?((String)raw.get("phase")).toUpperCase(java.util.Locale.ROOT):"UNKNOWN";
        if(!Set.of("PREPARING","RAMP_UP","WARMUP","STEADY","RAMP_DOWN","DRAIN","COMPLETE","UNKNOWN","PROGRESS").contains(phase))phase="UNKNOWN";
        snapshot.put("phase",phase);
        Map<String,Object> counts=progressCounts(raw.get("counts"));if(counts==null)return null;snapshot.put("counts",counts);
        Map<String,Object> measured=progressCounts(raw.get("measuredCounts"));if(measured==null)return null;snapshot.put("measuredCounts",measured);
        Map<String,Object> rates=progressNumbers(raw.get("rates"),Set.of("completedTps","successfulTps"));if(rates==null)return null;snapshot.put("rates",rates);
        Map<String,Object> latency=progressLatency(raw.get("latency"));if(latency==null)return null;snapshot.put("latency",latency);
        if(raw.get("latestFailure") instanceof Map<?,?>) {
            Map<?,?> failure=(Map<?,?>)raw.get("latestFailure");Object status=failure.get("status"),time=failure.get("capturedAt"),code=failure.get("code");
            if(status instanceof String && Set.of("DROPPED","FAIL","ERROR","INVALID","SKIPPED").contains(status) && time instanceof String && ((String)time).length()<=40 && validTimestamp((String)time)) {
                Map<String,Object> projected=new LinkedHashMap<>();projected.put("status",status);projected.put("capturedAt",time);
                if(code instanceof String && ((String)code).matches("[A-Za-z][A-Za-z0-9_.-]{0,63}"))projected.put("code",code);
                snapshot.put("latestFailure",projected);
            }
        }
        Map<String,Object> checkpoint=progressCheckpoint(raw.get("checkpointInterval"));
        if(raw.containsKey("checkpointInterval") && checkpoint==null)checkpoint=Map.of("schemaVersion","att-load-checkpoint-interval/v1","state","DEGRADED");
        if(checkpoint!=null)snapshot.put("checkpointInterval",checkpoint);
        Map<String,Object> phases=new LinkedHashMap<>();Object rawPhases=raw.get("phases");
        if(rawPhases instanceof Map<?,?>) {
            Map<?,?> source=(Map<?,?>)rawPhases;
            for(String name:List.of("RAMP_UP","WARMUP","STEADY","RAMP_DOWN","DRAIN","COMPLETE","PREPARING","UNKNOWN")) {
                Map<String,Object> value=progressCounts(source.get(name));if(value!=null)phases.put(name,value);
            }
        }
        snapshot.put("phases",phases);
        Map<String,Object> workloads=new TreeMap<>();Object rawWorkloads=raw.get("workloads");
        if(rawWorkloads instanceof Map<?,?>)for(Map.Entry<?,?> entry:((Map<?,?>)rawWorkloads).entrySet()) {
            if(workloads.size()>=32)break;String name=safeProgressName(entry.getKey());if(name.isBlank())continue;
            Map<String,Object> value=progressCounts(entry.getValue());if(value!=null) {
                if(entry.getValue() instanceof Map<?,?>) {
                    Map<String,Object> workloadLatency=progressLatency(((Map<?,?>)entry.getValue()).get("latency"));
                    if(workloadLatency!=null)value.put("latency",workloadLatency);
                }
                workloads.put(name,value);
            }
        }
        snapshot.put("workloads",workloads);snapshot.put("workloadsTruncated",Boolean.TRUE.equals(raw.get("workloadsTruncated"))||workloads.size()<sizeOf(raw.get("workloads")));
        snapshot.put("serverReceivedAt",Instant.now().toString());
        return snapshot;
    }

    private static Map<String,Object> progressCounts(Object raw) {
        if(!(raw instanceof Map<?,?>))return null;Map<String,Object> result=new LinkedHashMap<>();Map<?,?> source=(Map<?,?>)raw;
        for(String key:List.of("scheduled","started","completed","passed","sutFailures","runtimeErrors","dropped","other","active","queued")) {
            Object value=source.get(key);if(value==null)continue;long count=boundedLong(value,0L,Long.MAX_VALUE);if(count<0)return null;result.put(key,count);
        }
        for(String key:List.of("schedulerLagMeanMs"))if(source.containsKey(key)) {
            Object value=source.get(key);if(value==null){result.put(key,null);continue;}double number=boundedDouble(value);if(!Double.isFinite(number)||number<0)return null;result.put(key,number);
        }
        return result;
    }

    private static Map<String,Object> progressCheckpoint(Object raw) {
        if(!(raw instanceof Map<?,?>))return null;Map<?,?> source=(Map<?,?>)raw;
        if(!"att-load-checkpoint-interval/v1".equals(source.get("schemaVersion")))return null;
        Object state=source.get("state");if(!(state instanceof String)||!Set.of("WAITING","DEGRADED","VERIFIED").contains(state))return null;
        Map<String,Object> value=new LinkedHashMap<>();value.put("schemaVersion","att-load-checkpoint-interval/v1");value.put("state",state);
        if(!"VERIFIED".equals(state))return value;
        long start=boundedLong(source.get("startSequence"),1L,Long.MAX_VALUE-1L),end=boundedLong(source.get("endSequence"),2L,Long.MAX_VALUE);
        long duration=boundedLong(source.get("durationMs"),1L,TimeUnit.DAYS.toMillis(11));
        if(start<1L||end!=start+1L||duration<1L||!(source.get("startAt") instanceof String)||!(source.get("endAt") instanceof String))return null;
        String startAt=(String)source.get("startAt"),endAt=(String)source.get("endAt");
        if(startAt.length()>40||endAt.length()>40||!validTimestamp(startAt)||!validTimestamp(endAt))return null;
        try {if(java.time.Duration.between(Instant.parse(startAt),Instant.parse(endAt)).toMillis()!=duration)return null;}catch(Exception invalid){return null;}
        if(!(source.get("counts") instanceof Map<?,?>))return null;Map<?,?> rawCounts=(Map<?,?>)source.get("counts");Map<String,Object> counts=new LinkedHashMap<>();
        for(String key:List.of("scheduled","started","completed","success","failure","runtimeError","otherOutcome","dropped","measuredScheduled","measuredStarted","measuredCompleted","measuredSuccess","measuredFailure","measuredRuntimeError","measuredOtherOutcome","measuredDropped")) {
            long count=boundedLong(rawCounts.get(key),0L,Long.MAX_VALUE);if(count<0L)return null;counts.put(key,count);
        }
        value.put("startSequence",start);value.put("endSequence",end);value.put("startAt",startAt);value.put("endAt",endAt);value.put("durationMs",duration);value.put("counts",counts);
        if(source.containsKey("latencySampleCount")) {
            long samples=boundedLong(source.get("latencySampleCount"),0L,Long.MAX_VALUE);if(samples<0L)return null;
            value.put("latencySampleCount",samples);
            if(samples>0L) {double mean=boundedDouble(source.get("latencyMeanMs"));if(!Double.isFinite(mean)||mean<0.0)return null;value.put("latencyMeanMs",mean);}
        }
        return value;
    }

    private static Map<String,Object> progressNumbers(Object raw,Set<String> allow) {
        if(!(raw instanceof Map<?,?>))return null;Map<String,Object> result=new LinkedHashMap<>();
        for(String key:allow) {Object value=((Map<?,?>)raw).get(key);if(value==null)continue;double number=boundedDouble(value);if(!Double.isFinite(number)||number<0)return null;result.put(key,number);}
        return result;
    }

    private static Map<String,Object> progressLatency(Object raw) {
        if(!(raw instanceof Map<?,?>))return null;Map<?,?> source=(Map<?,?>)raw;Map<String,Object> result=new LinkedHashMap<>();
        long samples=boundedLong(source.get("sampleCount"),0L,Long.MAX_VALUE);if(samples<0)return null;result.put("sampleCount",samples);
        for(String key:List.of("meanMs","p95Ms","p99Ms")) {
            Object value=source.get(key);if(value==null){result.put(key,null);continue;}
            double number=boundedDouble(value);if(!Double.isFinite(number)||number<0)return null;result.put(key,number);
        }
        result.put("percentileMethod","bounded log histogram estimate");return result;
    }

    private static String safeProgressName(Object raw) {
        if(!(raw instanceof String))return "";String value=((String)raw).trim();return value.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")?value:"";
    }
    private static int sizeOf(Object value){return value instanceof Map<?,?>?((Map<?,?>)value).size():0;}
    private static long boundedLong(Object value,long minimum,long maximum) {
        if(!(value instanceof Number))return -1L;try{long number=new java.math.BigDecimal(String.valueOf(value)).longValueExact();return number<minimum||number>maximum?-1L:number;}catch(NumberFormatException|ArithmeticException invalid){return -1L;}
    }
    private static double boundedDouble(Object value) {if(!(value instanceof Number))return Double.NaN;try{return new java.math.BigDecimal(String.valueOf(value)).doubleValue();}catch(NumberFormatException invalid){return Double.NaN;}}
    private static boolean validTimestamp(String value){try{Instant.parse(value);return true;}catch(Exception invalid){return false;}}

    private Map<String,Object> recordLoadProgress(Job job,Map<String,Object> progress) {
        synchronized(job) {
            if(job.loadProgress!=null) {
                long previous=((Number)job.loadProgress.get("elapsedMs")).longValue();
                long next=((Number)progress.get("elapsedMs")).longValue();if(next<previous)return null;
                if(!monotonicProgressCounts(job.loadProgress.get("counts"),progress.get("counts")) ||
                        !monotonicProgressCounts(job.loadProgress.get("measuredCounts"),progress.get("measuredCounts")))return null;
            }
            Map<String,Object> saved=new LinkedHashMap<>(progress);
            Object incomingCheckpoint=saved.get("checkpointInterval");
            if(incomingCheckpoint instanceof Map<?,?> && "VERIFIED".equals(((Map<?,?>)incomingCheckpoint).get("state")) && !job.loadCheckpointHistory.isEmpty()) {
                long sequence=((Number)((Map<?,?>)incomingCheckpoint).get("endSequence")).longValue();
                long previous=((Number)job.loadCheckpointHistory.get(job.loadCheckpointHistory.size()-1).get("endSequence")).longValue();
                if(sequence<previous)saved.put("checkpointInterval",Map.of("schemaVersion","att-load-checkpoint-interval/v1","state","DEGRADED"));
            }
            job.loadProgress=saved;
            Object checkpoint=saved.get("checkpointInterval");
            if(checkpoint instanceof Map<?,?> && "VERIFIED".equals(((Map<?,?>)checkpoint).get("state"))) {
                @SuppressWarnings("unchecked") Map<String,Object> interval=(Map<String,Object>)checkpoint;
                long sequence=((Number)interval.get("endSequence")).longValue();
                long previous=job.loadCheckpointHistory.isEmpty()?0L:((Number)job.loadCheckpointHistory.get(job.loadCheckpointHistory.size()-1).get("endSequence")).longValue();
                if(sequence>previous) {
                    Map<String,Object> entry=new LinkedHashMap<>(interval);
                    if((previous==0L && sequence>2L)||(previous>0L && sequence>previous+1L))entry.put("coverageGap",true);
                    saved.put("checkpointInterval",entry);
                    job.loadCheckpointHistory.add(entry);if(job.loadCheckpointHistory.size()>64)job.loadCheckpointHistory.remove(0);
                }
            }
            Map<String,Object> point=progressHistoryPoint(saved);
            job.loadProgressHistory.add(point);if(job.loadProgressHistory.size()>60)job.loadProgressHistory.remove(0);
            long elapsed=((Number)saved.get("elapsedMs")).longValue();long planned=plannedLoadDurationMs(job);
            int bucket=(int)Math.max(0L,Math.min(255L,(long)(elapsed*256.0/Math.max(1L,planned))));
            if(bucket%4==0) {
                point=new LinkedHashMap<>(point);point.put("workloads",compactWorkloadTrend(saved.get("workloads")));
            }
            if(bucket==0)job.loadProgressTrend.putIfAbsent(bucket,point);else job.loadProgressTrend.put(bucket,point);
            Map<String,Object> state=new LinkedHashMap<>();state.put("latest",saved);state.put("recent",new ArrayList<>(job.loadProgressHistory));state.put("trend",new ArrayList<>(job.loadProgressTrend.values()));state.put("checkpoints",new ArrayList<>(job.loadCheckpointHistory));
            long now=System.nanoTime();
            boolean retryDue=!job.loadProgressPersistenceDegraded||job.lastLoadProgressPersistenceAttemptNanos==0L
                    ||now-job.lastLoadProgressPersistenceAttemptNanos>=LOAD_PROGRESS_PERSISTENCE_RETRY_NANOS;
            if(retryDue) {
                job.lastLoadProgressPersistenceAttemptNanos=now;
                saved.put("telemetryPersistence",Map.of("state","HEALTHY"));
                try {
                    String candidate=JSON.writeValueAsString(state);
                    loadProgressPersistence.update(job.id,candidate);
                    job.loadProgressPersistenceDegraded=false;
                    job.loadProgressJson=candidate;
                } catch(Exception unavailable) {
                    job.loadProgressPersistenceDegraded=true;
                    saved.put("telemetryPersistence",loadProgressPersistenceHealth(job.lastLoadProgressPersistenceAttemptNanos,now));
                    job.loadProgressJson=serializeLoadProgressState(state);
                }
            } else {
                saved.put("telemetryPersistence",loadProgressPersistenceHealth(job.lastLoadProgressPersistenceAttemptNanos,now));
                job.loadProgressJson=serializeLoadProgressState(state);
            }
            return new LinkedHashMap<>(saved);
        }
    }

    private static Map<String,Object> loadProgressPersistenceHealth(long lastAttemptNanos,long nowNanos) {
        long retryAfterMs=Math.max(0L,TimeUnit.NANOSECONDS.toMillis(LOAD_PROGRESS_PERSISTENCE_RETRY_NANOS-Math.max(0L,nowNanos-lastAttemptNanos)));
        return Map.of("state","DEGRADED","diagnostic","Optional live LOAD telemetry persistence is degraded; the latest in-memory snapshot remains available and retries continue.","retryAfterMs",retryAfterMs);
    }

    private static String serializeLoadProgressState(Map<String,Object> state) {
        try {return JSON.writeValueAsString(state);}
        catch(Exception unavailable) {return null;}
    }

    private static boolean monotonicProgressCounts(Object before,Object after) {
        if(!(before instanceof Map<?,?>)||!(after instanceof Map<?,?>))return false;
        Map<?,?> old=(Map<?,?>)before,current=(Map<?,?>)after;
        for(String key:List.of("scheduled","started","completed","passed","sutFailures","runtimeErrors","dropped","other")) {
            Object left=old.get(key),right=current.get(key);
            if(left instanceof Number && (!(right instanceof Number)||((Number)right).longValue()<((Number)left).longValue()))return false;
        }
        return true;
    }

    private static Map<String,Object> progressHistoryPoint(Map<String,Object> snapshot) {
        Map<String,Object> point=new LinkedHashMap<>();
        for(String key:List.of("capturedAt","serverReceivedAt","elapsedMs","phase","counts","measuredCounts","rates","latency"))
            if(snapshot.containsKey(key))point.put(key,snapshot.get(key));
        return point;
    }

    private static Map<String,Object> compactWorkloadTrend(Object raw) {
        Map<String,Object> output=new TreeMap<>();if(!(raw instanceof Map<?,?>))return output;
        for(Map.Entry<?,?> entry:((Map<?,?>)raw).entrySet()) {
            if(!(entry.getKey() instanceof String)||!(entry.getValue() instanceof Map<?,?>))continue;
            Map<?,?> source=(Map<?,?>)entry.getValue();Map<String,Object> values=new LinkedHashMap<>();
            for(String key:List.of("completed","passed","sutFailures","runtimeErrors","dropped","latency"))if(source.containsKey(key))values.put(key,source.get(key));
            output.put((String)entry.getKey(),values);
        }
        return output;
    }

    private static long plannedLoadDurationMs(Job job) {
        long maximum=0L;Object raw=job.targetIdentity==null?null:job.targetIdentity.get("workloads");
        if(raw instanceof List<?>)for(Object item:(List<?>)raw)if(item instanceof Map<?,?>) {
            Object duration=((Map<?,?>)item).get("totalDurationMs");if(duration instanceof Number)maximum=Math.max(maximum,((Number)duration).longValue());
        }
        return maximum>0?maximum:TimeUnit.DAYS.toMillis(10);
    }
    Map<String,Object> resultRecord(String id) throws Exception {
        if(!JOB_ID.matcher(id).matches())throw new NotFoundException();
        Job active=jobs.get(id);
        if(active!=null) {
            synchronized(active) {
                // Avoid mixing an uncommitted terminal Job view with an older H2 snapshot.
                // Reading while holding the Job lock also waits for a concurrent finish().
                Map<String,Object> record=store.get(id);
                if(record==null)throw new NotFoundException();
                String resultJson=active.resultJson!=null?active.resultJson:(String)record.get("resultJson");
                String diagnosticJson=active.diagnosticJson!=null?active.diagnosticJson:(String)record.get("diagnosticJson");
                Map<String,Object> out=new LinkedHashMap<>();
                out.put("job",active.view());
                out.put("result",resultJson==null?null:publicJobResult(id,active.command,active.status,
                        active.exitCode==null?3:active.exitCode,resultJson));
                out.put("diagnostic",diagnosticJson==null?null:publicJson(id,diagnosticJson));
                return out;
            }
        }
        Map<String,Object> record=store.get(id);if(record==null)throw new NotFoundException();
        Map<String,Object> out=new LinkedHashMap<>();out.put("job",jobRecord(id));
        String resultJson=(String)record.get("resultJson"),diagnosticJson=(String)record.get("diagnosticJson");
        out.put("result",resultJson==null?null:publicJobResult(id,String.valueOf(record.get("command")),String.valueOf(record.get("status")),
                record.get("exitCode") instanceof Number?((Number)record.get("exitCode")).intValue():3,resultJson));
        out.put("diagnostic",diagnosticJson==null?null:publicJson(id,diagnosticJson));
        return out;
    }
    List<Map<String,Object>> packages(String principal) throws Exception {
        PackageRegistry.Snapshot registry=packageRegistry.snapshot();
        List<Map<String,Object>> out=new ArrayList<>();
        for(Map.Entry<String,Path> entry:registry.packages.entrySet())
            out.add(packageMetadata(entry.getKey(),principal,registry));
        return out;
    }
    Map<String,Object> packageView(String id,String principal) throws Exception {
        PackageRegistry.Snapshot registry=packageRegistry.snapshot();
        if(registry.packages.get(id)==null)throw new NotFoundException();
        return packageMetadata(id,principal,registry);
    }
    Map<String,Object> packageRegistryView() { return packageRegistry.snapshot().view(); }
    private Map<String,Object> packageMetadata(String id,String principal,PackageRegistry.Snapshot registry) throws Exception {
        Map<String,Object> item=new LinkedHashMap<>();item.put("packageId",id);item.put("name",registry.packages.get(id).getFileName().toString());
        item.put("canExecute",isOperationalPrincipal(principal));item.put("registryRevision",registry.revision);
        item.put("state",registry.packageStates.getOrDefault(id,"Registered"));
        return item;
    }

    Map<String,Object> packageScope(String packageId) throws Exception {
        return packageScope(packageId,()->{ });
    }

    // Test seam permits a deterministic in-place edit between the two Worker
    // observations without introducing timing sleeps or production-only hooks.
    Map<String,Object> packageScope(String packageId,Runnable afterRevisionObserved) throws Exception {
        PackageRegistry.Snapshot registry=packageRegistry.snapshot();
        ResolvedLiveSourceContext context=resolveLiveSourceContext(registry,packageId,null);Path root=context.packageRoot();
        packageRegistry.markWarming(packageId,registry.revision);
        try {
            WorkerRequest sourceRequest=liveInspectionRequest(context);sourceRequest.inspectionAction="revision";
            Map<String,Object> source=executeLiveInspection(context,sourceRequest);
            String packageSourceRevision=requiredDigest(source.get("packageSourceRevision"),"Package source revision");
            String executionRevision=requiredDigest(source.get("executionRevisionDigest"),"Package execution revision");
            afterRevisionObserved.run();
            Map<String,Object> configuration;
            try { configuration=resolveLiveExecutionConfiguration(context,null,executionRevision); }
            catch(StaleCursorException changed) { throw new StaleDraftException(); }
            context=context.withEnvironment((String)configuration.get("environment"));
            // Configuration is resolved by a separate Worker inspection. If package
            // source, Manifest or Central Runtime Config changed between the two,
            // never publish a mixed-time tuple as a valid /scope precondition.
            WorkerRequest verification=liveInspectionRequest(context);
            verification.inspectionAction="revision";
            verification.setExpectedExecutionRevisionDigest(executionRevision);
            Map<String,Object> rechecked;
            try { rechecked=executeLiveInspection(context,verification); }
            catch(StaleCursorException changed) { throw new StaleDraftException(); }
            if(!executionRevision.equals(rechecked.get("executionRevisionDigest"))
                    ||!packageSourceRevision.equals(rechecked.get("packageSourceRevision")))throw new StaleDraftException();
            PackageRegistry.Snapshot current=packageRegistry.snapshot();
            if(!registry.revision.equals(current.revision))throw new StaleDraftException();
            validateLiveSourceContext(context);
            String manifestRevision=requiredDigest(configuration.get("manifestDigest"),"Package Manifest revision");
            String centralConfigRevision=requiredDigest(configuration.get("globalDigest"),"Central Runtime Config revision");
            String effectiveConfigRevision=requiredDigest(configuration.get("configurationIdentity"),"Effective Config revision");
            String schemaRevision=workerSchemaRegistryDigest==null?null:requiredDigest(workerSchemaRegistryDigest,"Engine schema revision");
            packageRegistry.markReady(packageId,registry.revision);
            Map<String,Object> result=new LinkedHashMap<>();result.put("schemaVersion",PackageRegistry.SCOPE_CONTRACT);
            result.put("scopeId","package:"+packageId);result.put("packageId",packageId);result.put("status","Ready");
            result.put("registryRevision",registry.revision);result.put("registryGeneration",registry.generation);
            result.put("packageSourceRevision",packageSourceRevision);result.put("executionRevisionDigest",executionRevision);
            result.put("packageManifestRevision",manifestRevision);
            result.put("centralConfigSourceRevision",centralConfigRevision);result.put("activeEffectiveConfigRevision",effectiveConfigRevision);
            result.put("embeddedEngineSchemaRevision",schemaRevision);
            result.put("engineVersion",configuration.get("engineVersion"));result.put("engineRevision",configuration.get("engineRevision"));
            result.put("environment",configuration.get("environment"));result.put("observedAt",clock.instant().toString());
            result.put("centralConfigScopeId","central-runtime-config");result.put("engineSchemaScopeId","embedded-engine-schema");
            return result;
        } catch(Exception failure) {
            packageRegistry.markRegistered(packageId,registry.revision);
            throw failure;
        }
    }

    private static String requiredDigest(Object value,String name) {
        if(!(value instanceof String digest)||!digest.matches("[a-f0-9]{64}"))throw new IllegalStateException(name+" is unavailable");
        return digest;
    }

    private static boolean sameRevisionIdentity(
            att.server.api.source.SourceManagementContracts.RevisionIdentity expected,
            att.server.api.source.SourceManagementContracts.RevisionIdentity actual) {
        return expected == null ? actual == null : actual != null
                && expected.kind == actual.kind
                && java.util.Objects.equals(expected.scopeId,actual.scopeId)
                && java.util.Objects.equals(expected.qualifier,actual.qualifier)
                && java.util.Objects.equals(expected.revision,actual.revision);
    }

    private void invalidateRegistryBoundState() {
        synchronized(draftLock) {
            runDrafts.clear();debugDrafts.clear();quickLoadDrafts.clear();advancedLoadDrafts.clear();
            catalogLoadDrafts.clear();scheduleExecutionReviews.clear();replayReviews.clear();
            registryBoundDrafts.clear();
        }
    }

    private void publishRegistryBoundDraft(String draftId,String registryRevision,Runnable publish) {
        admissionLifecycle.readLock().lock();
        try {
            if(!packageRegistry.snapshot().revision.equals(registryRevision))throw new StaleDraftException();
            synchronized(draftLock) {
                publish.run();
                // Draft publication often expires old drafts first. Record this binding only
                // after that cleanup so it sees the newly published draft as active.
                registryBoundDrafts.put(draftId,registryRevision);
            }
        } finally {admissionLifecycle.readLock().unlock();}
    }

    private void bindRegistryDraftForAdmission(com.fasterxml.jackson.databind.node.ObjectNode input,String draftId) {
        requireCurrentRegistryBinding(draftId);
        String revision=registryBoundDrafts.get(draftId);
        input.put("_attRegistryRevision",revision);
    }
    private void requireCurrentRegistryBinding(String draftId) {
        String revision=registryBoundDrafts.get(draftId);
        if(revision==null||!revision.equals(packageRegistry.snapshot().revision))throw new StaleDraftException();
    }
    private boolean isOperationalPrincipal(String principal) throws Exception {
        if(principal==null||principal.isBlank()||RequestIdentity.ANONYMOUS.equals(principal))return config.authorization.allowAnonymousOperations&&!config.authenticationRequired;
        if("local".equals(config.authMode))return isActiveUserOperator(principal);
        return true; // The servlet layer has already verified the configured trusted USER role.
    }
    boolean isActiveUserOperator(String loginId) throws Exception {
        Map<String,Object> user=loginId==null?null:store.authUser(loginId);
        return user!=null&&Boolean.TRUE.equals(user.get("active"))&&"USER".equals(user.get("role"));
    }
    Path packageRoot(String id) {
        PackageRegistry.Snapshot registry=packageRegistry.snapshot();
        return pinPackageRoot(registry,id);
    }
    private Path pinPackageRoot(PackageRegistry.Snapshot registry,String id) {
        Path configured=registry.packages.get(id);
        if(configured==null)return null;
        try {
            if(Files.isSymbolicLink(configured)||!Files.isDirectory(configured,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    ||!configured.equals(configured.toRealPath()))
                throw new IllegalArgumentException("Configured Package root is no longer available under the original allowed root, canonical, and accessible");
        } catch(java.io.IOException unavailable) {
            throw new IllegalArgumentException("Configured Package root is no longer available under the original allowed root, canonical, and accessible",unavailable);
        }
        try {
            Path snapshot=sourceFileTransaction.pin(SourceRevisionDomains.PACKAGE_SOURCE,id,configured);
            observeSourceRevision(SourceRevisionDomains.PACKAGE_SOURCE,id,configured,snapshot);
            return snapshot;
        }
        catch(Exception unavailable) { throw new IllegalStateException("Package source revision is unavailable",unavailable); }
    }
    private Path pinExecutionPackageRoot(PackageRegistry.Snapshot registry,String id) {
        Path configured=registry.packages.get(id);
        if(configured==null)return null;
        try {
            if(Files.isSymbolicLink(configured)||!Files.isDirectory(configured,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    ||!configured.equals(configured.toRealPath()))
                throw new IllegalArgumentException("Configured Package root is no longer available under the original allowed root, canonical, and accessible");
        } catch(java.io.IOException unavailable) {
            throw new IllegalArgumentException("Configured Package root is no longer available under the original allowed root, canonical, and accessible",unavailable);
        }
        try { return sourceFileTransaction.executionPin(SourceRevisionDomains.PACKAGE_SOURCE,id,configured); }
        catch(Exception unavailable) { throw new IllegalStateException("Package execution snapshot is unavailable",unavailable); }
    }
    Path executionPackageRoot(String id) {
        return pinExecutionPackageRoot(packageRegistry.snapshot(),id);
    }
    private Map<String,Path> packageRoots() {
        Map<String,Path> result=new LinkedHashMap<>();
        for(String id:packageRegistry.snapshot().packages.keySet()) {
            Path root=packageRoot(id);if(root!=null)result.put(id,root);
        }
        return Collections.unmodifiableMap(result);
    }
    Path centralSourceRoot() {
        Path configured=ServerConfig.runtimeConfigRoot(config.runtimeConfigPath).toAbsolutePath().normalize();
        try {
            Path canonical=configured.toRealPath();
            Path snapshot=sourceFileTransaction.activeRevisionRoot(SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG,
                    SourceRevisionDomains.CENTRAL_SCOPE_ID,canonical);
            observeSourceRevision(SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG,SourceRevisionDomains.CENTRAL_SCOPE_ID,canonical,snapshot);
            return snapshot;
        }
        catch(Exception unavailable) { throw new IllegalStateException("Central source revision is unavailable",unavailable); }
    }

    private Path runtimeConfigSnapshotPath(Path configuredRoot,Path snapshotRoot) throws IOException {
        Path root=configuredRoot.toAbsolutePath().normalize().toRealPath();
        Path configured=config.runtimeConfigPath.toAbsolutePath().normalize().toRealPath();
        if(!configured.startsWith(root)||configured.equals(root))
            throw new IOException("Runtime Config path is outside its registered source root");
        Path snapshot=snapshotRoot.toAbsolutePath().normalize();
        // Central Config snapshots normalize the selected deployment file to this
        // stable Worker/runtime path, even when the configured mirror uses a custom name.
        Path selected=snapshot.resolve("config/config.yaml").normalize();
        if(!selected.startsWith(snapshot)||Files.isSymbolicLink(selected)
                ||!Files.isRegularFile(selected,java.nio.file.LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Runtime Config snapshot file is unavailable");
        return selected;
    }

    private void ensureRuntimeConfigDispatchable() throws Exception {
        att.server.api.source.SourceManagementContracts.ActivationStatus status=
                configActivationCoordinator.activationStatus(SourceRevisionDomains.CENTRAL_SCOPE_ID);
        if(status==null)throw new JobConflictException("ATT-CONFIG-ACTIVATION-STATUS-UNAVAILABLE",
                "New Jobs are paused because the active Runtime Config revision cannot be verified.");
        boolean active=status.state==att.server.api.source.SourceManagementContracts.ActivationState.ACTIVE
                &&status.publishedRevision!=null&&status.activeRevision!=null
                &&status.publishedRevision.revision.equals(status.activeRevision.revision);
        boolean verifiedLastKnownGood=status.state==att.server.api.source.SourceManagementContracts.ActivationState.FAILED
                &&"ATT-CONFIG-ACTIVATION-FAILED".equals(status.failureCode)
                &&status.publishedRevision!=null&&status.activeRevision!=null
                &&!status.publishedRevision.revision.equals(status.activeRevision.revision);
        if(!active&&!verifiedLastKnownGood)throw new JobConflictException("ATT-CONFIG-ACTIVATION-FAILED",
                "New Jobs are paused because the active Runtime Config could not be verified. Repair Config activation before retrying.");
        var lastKnownGood=status.activeRevision;
        String current=CentralSourceRevision.calculate(centralSourceRoot(),workerSchemaRegistryDigest);
        if(!lastKnownGood.revision.equals(current))
            throw new JobConflictException("ATT-CONFIG-ACTIVATION-FAILED",
                    "New Jobs are paused because the verified last-known-good Runtime Config is no longer active.");
    }
    private static boolean scopeMatchesManagedLiveCaseDraft(
            att.server.api.source.SourceManagementContracts.InvalidationScope scope,RunDraft draft) {
        return sourceScopeMatches(scope,draft.packageId,draft.workerInput.path("environment").asText(null))
                &&draft.liveSourceApproval!=null
                &&"validated".equals(draft.liveSourceApproval.get("status"))
                &&draft.resourceDebugDraft==null
                &&draft.workerInput.path("caseIds").isArray()
                &&!draft.workerInput.path("diagnosticMode").asBoolean(false);
    }

    private void observeSourceRevision(String domain,String scopeId,Path configuredRoot,Path snapshot) throws Exception {
        String key=sourceRevisionKey(domain,scopeId);
        String current=immutableSourceRevisionId(domain,scopeId,configuredRoot,snapshot);
        String previous=observedSourceRevisionIds.put(key,current);
        if(previous!=null&&!previous.equals(current)&&SourceRevisionDomains.PACKAGE_SOURCE.equals(domain)) {
            var scope=new att.server.api.source.SourceManagementContracts.InvalidationScope(scopeId,null,
                    List.of("PACKAGE_RESOURCE","RESOURCE_INDEX","LOAD_CATALOG","VALIDATION","SCHEDULE_REVIEW"));
            Set<String> preserve=new java.util.HashSet<>();
            synchronized(draftLock) {
                for(RunDraft draft:runDrafts.values()) {
                    if((beforeValidatedCaseIsolation!=null||config.managedSourceDispatch.allows(draft.packageId))
                            &&scopeMatchesManagedLiveCaseDraft(scope,draft))preserve.add(draft.id);
                }
            }
            if(preserve.isEmpty())sourcePublicationLifecycle.invalidate(scope);
            else {
                legacyRevisionObservationDraftExemptions.set(Set.copyOf(preserve));
                try { sourcePublicationLifecycle.invalidate(scope); }
                finally { legacyRevisionObservationDraftExemptions.remove(); }
            }
        }
    }

    /** Scoped refresh primitive for the central Config activation adapter. */
    void invalidateEffectiveConfiguration(String packageId,String environment) {
        sourcePublicationBarrier.writeLock().lock();
        try {
            sourcePublicationLifecycle.invalidate(new att.server.api.source.SourceManagementContracts.InvalidationScope(
                    packageId,environment,List.of("EFFECTIVE_CONFIGURATION","VALIDATION","SCHEDULE_REVIEW")));
        } finally { sourcePublicationBarrier.writeLock().unlock(); }
    }

    void retireSourceRevision(att.server.api.source.SourceManagementContracts.RevisionIdentity revision) throws java.io.IOException {
        jobSourceClosures.retire(revision);
    }



    private static String sourceRevisionKey(String domain,String scopeId) { return domain+":"+scopeId; }

    /**
     * Resolves a read-only source context from the current trusted registry and the
     * configured Global Config path. This deliberately does not consult or create
     * a SourceRevisionStore pointer; execution admission continues through the
     * legacy pinned-source path until Phase 3.
     */
    private ResolvedLiveSourceContext resolveLiveSourceContext(String packageId,String environment) throws Exception {
        return resolveLiveSourceContext(packageRegistry.snapshot(),packageId,environment);
    }

    private ResolvedLiveSourceContext resolveLiveSourceContext(PackageRegistry.Snapshot registry,
                                                               String packageId,String environment) throws Exception {
        Path packageRoot=null;
        if(packageId!=null&&!packageId.isBlank()) {
            Path configured=registry.packages.get(packageId);
            if(configured==null)throw new NotFoundException();
            packageRoot=canonicalRegisteredPackageRoot(registry,configured);
        }
        Path configuredGlobalRoot=ServerConfig.runtimeConfigRoot(config.runtimeConfigPath).toAbsolutePath().normalize();
        if(Files.isSymbolicLink(configuredGlobalRoot)
                ||!Files.isDirectory(configuredGlobalRoot,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                ||!Files.isReadable(configuredGlobalRoot)||!Files.isExecutable(configuredGlobalRoot))
            throw new IllegalArgumentException("Configured Global Config root is missing or unreadable");
        Path globalConfigRoot;
        try { globalConfigRoot=configuredGlobalRoot.toRealPath(); }
        catch(java.io.IOException unavailable) {
            throw new IllegalArgumentException("Configured Global Config root is missing or unreadable");
        }
        Path configuredGlobalConfig=config.runtimeConfigPath.toAbsolutePath().normalize();
        if(Files.isSymbolicLink(configuredGlobalConfig)
                ||!Files.isRegularFile(configuredGlobalConfig,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                ||!Files.isReadable(configuredGlobalConfig))
            throw new IllegalArgumentException("Configured Global Config is missing or unreadable");
        Path globalConfigPath=configuredGlobalConfig.toRealPath();
        if(!Files.isDirectory(globalConfigRoot,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                ||!Files.isReadable(globalConfigRoot)||!Files.isExecutable(globalConfigRoot)
                ||!globalConfigPath.startsWith(globalConfigRoot)||globalConfigPath.equals(globalConfigRoot))
            throw new IllegalArgumentException("Configured Global Config path is outside its registered source root");
        return new ResolvedLiveSourceContext(packageId,packageRoot,registry.revision,registry.generation,
                globalConfigRoot,globalConfigPath,environment,null,ServerBuildInfo.PRODUCT,ServerBuildInfo.GIT_COMMIT,
                workerSchemaRegistryDigest);
    }

    private Path canonicalRegisteredPackageRoot(PackageRegistry.Snapshot registry,Path configured) throws Exception {
        Path normalized=configured.toAbsolutePath().normalize();
        if(Files.isSymbolicLink(normalized)||!Files.isDirectory(normalized,java.nio.file.LinkOption.NOFOLLOW_LINKS))
            throw new IllegalArgumentException("Registered Package root is missing or no longer safe");
        Path canonical;
        try { canonical=normalized.toRealPath(); }
        catch(java.io.IOException unavailable) {
            throw new IllegalArgumentException("Registered Package root is missing or no longer safe");
        }
        if(Files.isSymbolicLink(normalized)||!Files.isDirectory(normalized,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                ||!canonical.equals(normalized)||!Files.isReadable(canonical)||!Files.isExecutable(canonical)
                ||!ServerConfig.hasReadSearchPermissionBits(canonical)
                ||registry.allowedRoots.stream().noneMatch(canonical::startsWith))
            throw new IllegalArgumentException("Registered Package root is missing or no longer safe");
        return canonical;
    }

    private void validateLiveSourceContext(ResolvedLiveSourceContext context) throws Exception {
        PackageRegistry.Snapshot current=packageRegistry.snapshot();
        if(!context.packageRegistryRevision().equals(current.revision)
                ||context.packageRegistryGeneration()!=current.generation)
            throw new StaleCursorException();
        if(context.packageId()!=null) {
            Path configured=current.packages.get(context.packageId());
            if(configured==null||!context.packageRoot().equals(canonicalRegisteredPackageRoot(current,configured)))
                throw new StaleCursorException();
        }
        Path latestConfigRoot,latestConfigPath;
        try {
            latestConfigRoot=ServerConfig.runtimeConfigRoot(config.runtimeConfigPath).toAbsolutePath().normalize().toRealPath();
            latestConfigPath=config.runtimeConfigPath.toAbsolutePath().normalize().toRealPath();
        } catch(java.io.IOException unavailable) {
            throw new IllegalArgumentException("Configured Global Config is missing or unreadable");
        }
        if(!context.globalConfigRoot().equals(latestConfigRoot)||!context.globalConfigPath().equals(latestConfigPath))
            throw new StaleCursorException();
    }

    private void refreshLiveSourceCache(ResolvedLiveSourceContext context) throws Exception {
        reconcileLiveInspectionCacheEpochs(packageRegistry.snapshot());
        if(context.packageId()==null||context.packageId().isBlank())sharedLiveInspectionCacheEpoch.incrementAndGet();
        else packageLiveInspectionCacheEpochs.computeIfAbsent(context.packageId(),ignored->new AtomicLong()).incrementAndGet();
    }

    private void reconcileLiveInspectionCacheEpochs(PackageRegistry.Snapshot registry) {
        if(liveInspectionCacheRegistryGeneration==registry.generation)return;
        synchronized(liveInspectionCacheEpochLock) {
            if(liveInspectionCacheRegistryGeneration==registry.generation)return;
            packageLiveInspectionCacheEpochs.keySet().retainAll(registry.packages.keySet());
            liveInspectionCacheRegistryGeneration=registry.generation;
        }
    }

    private String liveInspectionCacheEpoch(String packageId,PackageRegistry.Snapshot registry) {
        reconcileLiveInspectionCacheEpochs(registry);
        AtomicLong packageEpoch=packageId==null||packageId.isBlank()?null:packageLiveInspectionCacheEpochs.get(packageId);
        return "registry="+registry.generation+";global="+sharedLiveInspectionCacheEpoch.get()
                +";package="+(packageEpoch==null?0:packageEpoch.get());
    }

    private WorkerRequest liveInspectionRequest(ResolvedLiveSourceContext context) throws Exception {
        WorkerRequest request=inspectionRequest(context.packageId(),context.workerRoot(),context.environment(),
                context.globalConfigPath());
        request.inspectionSourceRole="LIVE";
        request.packageRegistryRevision=context.packageRegistryRevision();
        request.inspectionCacheEpoch=liveInspectionCacheEpoch(context.packageId(),packageRegistry.snapshot());
        request.expectedSchemaRegistryDigest=context.workerSchemaRegistryDigest();
        if(context.sharedConfiguration())request.inspectionSharedConfiguration=Boolean.TRUE;
        return request;
    }

    /** Gives an explicit refresh its own Worker cache identity; shared epochs advance only after success. */
    private WorkerRequest liveInspectionRequest(ResolvedLiveSourceContext context,boolean forceFresh) throws Exception {
        WorkerRequest request=liveInspectionRequest(context);
        if(forceFresh)request.inspectionCacheEpoch+=";request="+UUID.randomUUID();
        return request;
    }

    private Map<String,Object> executeLiveInspection(ResolvedLiveSourceContext context,WorkerRequest request) throws Exception {
        validateLiveSourceContext(context);
        Map<String,Object> result=executeInspection(context.workerRoot(),request);
        validateLiveSourceContext(context);
        return result;
    }

    private String immutableSourceRevisionId(String domain,String scopeId,Path configuredRoot,Path snapshot) throws Exception {
        if(snapshot==null)throw new java.io.IOException("Source revision is unavailable");
        Path candidate=snapshot.toAbsolutePath().normalize();
        Path name=candidate.getFileName();
        if(name==null||!name.toString().matches("R[A-F0-9]{32}")
                ||!sourceFileTransaction.ownsRevision(domain,scopeId,configuredRoot,candidate))
            throw new java.io.IOException("Source revision is unavailable");
        return name.toString();
    }



    private void invalidateSourceScope(att.server.api.source.SourceManagementContracts.InvalidationScope scope) {
        if(scope==null||scope.packageId==null)return;
        boolean configurationScope=scope.resourceKinds.contains("EFFECTIVE_CONFIGURATION");
        Set<String> removed=new java.util.HashSet<>();
        synchronized(draftLock) {
            Set<String> observationExemptions=legacyRevisionObservationDraftExemptions.get();
            runDrafts.entrySet().removeIf(entry->{
                RunDraft draft=entry.getValue();
                boolean match=sourceScopeMatches(scope,draft.packageId,draft.workerInput.path("environment").asText(null));
                boolean preserve=match&&!configurationScope&&observationExemptions!=null
                        &&observationExemptions.contains(entry.getKey());
                if(match&&!preserve)removed.add(entry.getKey());
                return match&&!preserve;
            });
            debugDrafts.entrySet().removeIf(entry->{boolean match=sourceScopeMatches(scope,entry.getValue().packageId,entry.getValue().environment);if(match)removed.add(entry.getKey());return match;});
            quickLoadDrafts.entrySet().removeIf(entry->{boolean match=sourceScopeMatches(scope,entry.getValue().packageId,entry.getValue().environment);if(match)removed.add(entry.getKey());return match;});
            advancedLoadDrafts.entrySet().removeIf(entry->{boolean match=sourceScopeMatches(scope,entry.getValue().packageId,entry.getValue().environment);if(match)removed.add(entry.getKey());return match;});
            catalogLoadDrafts.entrySet().removeIf(entry->{boolean match=sourceScopeMatches(scope,entry.getValue().packageId,entry.getValue().environment);if(match)removed.add(entry.getKey());return match;});
            scheduleExecutionReviews.entrySet().removeIf(entry->{boolean match=sourceScopeMatches(scope,entry.getValue().packageId(),null);if(match)removed.add(entry.getValue().draftId());return match;});
            replayReviews.entrySet().removeIf(entry->{
                ReplayReview review=entry.getValue();
                boolean match=sourceScopeMatches(scope,review.packageId,optionalText(review.definition,"environment"));
                if(match) {
                    String code="strict".equals(review.sourcePolicy)
                            ?"ATT-SERVER-REPLAY-REVISION-CONFLICT":"ATT-SERVER-REPLAY-DRAFT-STALE";
                    invalidatedReplayIntents.put(entry.getKey(),new InvalidatedReplayIntent(review.source,review.principal,
                            review.sourcePolicy,code,review.expiresAt));
                    removed.add(review.draftId);
                }
                return match;
            });
            if(invalidatedReplayIntents.size()>MAX_ACTIVE_DRAFTS) {
                invalidatedReplayIntents.entrySet().stream()
                        .min(java.util.Comparator.comparing(entry->entry.getValue().expiresAt()))
                        .ifPresent(oldest->invalidatedReplayIntents.remove(oldest.getKey(),oldest.getValue()));
            }
            for(String id:removed)registryBoundDrafts.remove(id);
        }
        try {
            if(configurationScope)store.markScheduleConfigurationChanged(scope.packageId,scope.environment,clock.instant().toString());
            else if(scope.environment==null)store.markPackageSchedulesSourceChanged(scope.packageId,
                    observedSourceRevisionIds.get(sourceRevisionKey(SourceRevisionDomains.PACKAGE_SOURCE,scope.packageId)),
                    config.scheduling.packageChangePolicy,clock.instant().toString());
            else store.markScheduleConfigurationChanged(scope.packageId,scope.environment,clock.instant().toString());
        } catch(Exception failure) {
            java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning("Unable to mark affected schedules for source review");
        }
    }

    private static boolean sourceScopeMatches(att.server.api.source.SourceManagementContracts.InvalidationScope scope,String packageId,String environment) {
        return scope.packageId.equals(packageId)&&(scope.environment==null||java.util.Objects.equals(scope.environment,environment));
    }

    private static String text(Object value) { return value instanceof String?(String)value:null; }

    att.server.api.source.SourceManagementContracts.ActivationStatus configurationActivationStatus() {
        return configActivationCoordinator.activationStatus(SourceRevisionDomains.CENTRAL_SCOPE_ID);
    }
    Path executionCentralSourceRoot() {
        Path configured=ServerConfig.runtimeConfigRoot(config.runtimeConfigPath).toAbsolutePath().normalize();
        try { return sourceFileTransaction.executionPin(SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG,
                SourceRevisionDomains.CENTRAL_SCOPE_ID,configured.toRealPath()); }
        catch(Exception unavailable) { throw new IllegalStateException("Central execution snapshot is unavailable",unavailable); }
    }
    private Path workerConfigPath() throws Exception {
        Path sourceRoot=executionCentralSourceRoot();
        return workerConfigPath(sourceRoot);
    }
    private Path workerConfigPath(Path sourceRoot) throws Exception {
        Path pinned=sourceRoot.resolve("config/config.yaml").normalize();
        if(!pinned.startsWith(sourceRoot)||!Files.isRegularFile(pinned,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                ||Files.isSymbolicLink(pinned))throw new IOException("Pinned Worker configuration is unavailable");
        return pinned;
    }
    static final class PinnedExecutionConfiguration {
        final Map<String,Object> evidence;
        final Path workerConfigPath;
        final Path sourceWorkerConfigPath;
        final Path sourceRoot;
        final Path centralSourceRoot;
        final String centralTreeDigest;
        PinnedExecutionConfiguration(Map<String,Object> evidence,Path workerConfigPath,Path sourceRoot) throws Exception {
            this(evidence,workerConfigPath,sourceRoot,workerConfigPath,sourceRoot,
                    SourceRevisionStore.treeDigest(SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG,sourceRoot));
        }
        PinnedExecutionConfiguration(Map<String,Object> evidence,Path workerConfigPath,Path sourceRoot,
                                     Path sourceWorkerConfigPath,Path centralSourceRoot,String centralTreeDigest) {
            this.evidence=att.server.api.ConfigurationSnapshot.copy(evidence);
            this.workerConfigPath=workerConfigPath;
            this.sourceWorkerConfigPath=sourceWorkerConfigPath;
            this.sourceRoot=sourceRoot;
            this.centralSourceRoot=centralSourceRoot;
            this.centralTreeDigest=centralTreeDigest;
        }
    }
    private static final class ScheduleSourceOverride {
        final String owner;
        final LoadSchedule schedule;
        final JobSourceClosureStore.SourceSnapshot snapshot;
        ScheduleSourceOverride(String owner,LoadSchedule schedule,JobSourceClosureStore.SourceSnapshot snapshot) {
            this.owner=owner;this.schedule=schedule;this.snapshot=snapshot;
        }
    }
    Map<String,Object> inspectResource(String packageId,String action,String type,String resourceId,String query,int requestedLimit,String cursor,String principal) throws Exception {
        return inspectResource(packageId,action,type,resourceId,query,requestedLimit,cursor,"name","asc",null,principal);
    }
    Map<String,Object> inspectResource(String packageId,String action,String type,String resourceId,String query,int requestedLimit,String cursor,String sourceOriginPath,String principal) throws Exception {
        return inspectResource(packageId,action,type,resourceId,query,requestedLimit,cursor,"name","asc",sourceOriginPath,principal);
    }
    Map<String,Object> inspectResource(String packageId,String action,String type,String resourceId,String query,int requestedLimit,String cursor,
                                       String sort,String direction,String sourceOriginPath,String principal) throws Exception {
        return inspectResource(packageId,action,type,resourceId,query,requestedLimit,cursor,sort,direction,sourceOriginPath,false,principal);
    }
    Map<String,Object> inspectResource(String packageId,String action,String type,String resourceId,String query,int requestedLimit,String cursor,
                                       String sort,String direction,String sourceOriginPath,boolean refresh,String principal) throws Exception {
        if(!config.inspection.enabled)throw new NotFoundException();
        if(principal==null||principal.isBlank())throw new IllegalArgumentException("A server-resolved request identity is required");
        ResolvedLiveSourceContext context=resolveLiveSourceContext(packageId,null);Path root=context.packageRoot();
        if(!List.of("list","detail","source","source-file","file-index").contains(action))throw new IllegalArgumentException("Unsupported inspection action");
        if(refresh&&(!"list".equals(action)||cursor!=null&&!cursor.isEmpty()))
            throw new IllegalArgumentException("refresh is available only for the first resource list page");
        if(type!=null&&!List.of("case","template","flow","tool").contains(type))throw new IllegalArgumentException("Unsupported resource type");
        String normalizedSort=sort==null||sort.isBlank()?"name":sort;
        String normalizedDirection=direction==null||direction.isBlank()?"asc":direction;
        if(!List.of("name","type","logicalId","state").contains(normalizedSort))throw new IllegalArgumentException("Unsupported resource sort field");
        if(!List.of("asc","desc").contains(normalizedDirection))throw new IllegalArgumentException("Resource sort direction must be asc or desc");
        if(!"list".equals(action)&&((sort!=null&& !"name".equals(sort))||(direction!=null&& !"asc".equals(direction))))
            throw new IllegalArgumentException("Resource sorting is only valid for list requests");
        if(sourceOriginPath!=null&&(sourceOriginPath.length()>1024||containsControl(sourceOriginPath)))throw new IllegalArgumentException("Source origin is invalid");
        if(sourceOriginPath!=null&& !"source-file".equals(action))throw new IllegalArgumentException("Source origin is only valid for a referenced source file");
        String normalizedQuery=query==null?"":query.trim();if(normalizedQuery.length()>200||containsControl(normalizedQuery))throw new IllegalArgumentException("query must contain at most 200 printable characters");
        int limit=requestedLimit==0?RESOURCE_DEFAULT_PAGE_SIZE:requestedLimit;
        if(limit<1||limit>RESOURCE_MAX_PAGE_SIZE)throw new IllegalArgumentException("limit must be between 1 and 100");
        String cursorType="file-index".equals(action)?"files":type;
        Cursor prior=cursor==null||cursor.isEmpty()?null:decodeCursor(cursor,packageId,cursorType,normalizedQuery,normalizedSort,normalizedDirection,principal);
        WorkerRequest request=liveInspectionRequest(context,refresh);
        request.inspectionAction=action;request.inspectionType=type;request.inspectionResourceId=resourceId;request.inspectionQuery=normalizedQuery;request.inspectionOffset=prior==null?0:prior.offset;request.inspectionLimit=limit;
        request.inspectionOrigin=sourceOriginPath;
        request.inspectionSort=normalizedSort;request.inspectionDirection=normalizedDirection;
        request.setExpectedExecutionRevisionDigest(prior==null?null:prior.revision);
        Map<String,Object> result=executeLiveInspection(context,request);
        if(refresh)refreshLiveSourceCache(context);
        Object revision=result.remove("revisionDigest");
        if(revision instanceof String)result.put("_cacheRevision",inspectionCacheToken(List.of(packageId,principal,revision,sourcePublicationLifecycle.generation(packageId,null))));
        if("list".equals(action)||"file-index".equals(action)) {
            Object next=result.remove("nextOffset");
            if(next instanceof Number&&revision instanceof String)result.put("nextCursor",encodeCursor(packageId,cursorType,normalizedQuery,normalizedSort,normalizedDirection,((Number)next).intValue(),(String)revision,principal));
            else result.put("nextCursor",null);
        }
        return result;
    }
    Map<String,Object> inspectLoadCatalog(String packageId,String query,int requestedLimit,String cursor,String principal) throws Exception {
        if(!config.inspection.enabled)throw new NotFoundException();
        if(principal==null||principal.isBlank())throw new IllegalArgumentException("A server-resolved request identity is required");
        ResolvedLiveSourceContext context=resolveLiveSourceContext(packageId,null);Path root=context.packageRoot();
        String normalizedQuery=query==null?"":query.trim();
        if(normalizedQuery.length()>200||containsControl(normalizedQuery))throw new IllegalArgumentException("query must contain at most 200 printable characters");
        int limit=requestedLimit==0?50:requestedLimit;if(limit<1||limit>100)throw new IllegalArgumentException("limit must be between 1 and 100");
        Cursor prior=cursor==null||cursor.isEmpty()?null:decodeCursor(cursor,packageId,"load",normalizedQuery,"name","asc",principal);
        WorkerRequest request=liveInspectionRequest(context);request.inspectionAction="load-catalog";
        request.inspectionQuery=normalizedQuery;request.inspectionOffset=prior==null?0:prior.offset;request.inspectionLimit=limit;
        request.setExpectedExecutionRevisionDigest(prior==null?null:prior.revision);
        Map<String,Object> result=executeLiveInspection(context,request);
        Object rawItems=result.get("items");
        if(rawItems instanceof List)for(Object rawItem:(List<?>)rawItems)if(rawItem instanceof Map) {
            @SuppressWarnings("unchecked") Map<String,Object> item=(Map<String,Object>)rawItem;
            boolean scenario="scenario".equals(item.get("kind"));
            boolean template="template".equals(item.get("kind"));
            item.put("runNow",scenario);
            item.put("schedule",scenario&&config.scheduling.enabled);
            item.put("createQuickLoad",template&&config.inlineLoad.enabled&&Boolean.TRUE.equals(item.get("createQuickLoad")));
        }
        Object revision=result.remove("revisionDigest");Object next=result.remove("nextOffset");
        if(revision instanceof String)result.put("_cacheRevision",inspectionCacheToken(List.of(packageId,principal,revision,sourcePublicationLifecycle.generation(packageId,null))));
        if(next instanceof Number&&revision instanceof String)
            result.put("nextCursor",encodeCursor(packageId,"load",normalizedQuery,"name","asc",((Number)next).intValue(),(String)revision,principal));
        else result.put("nextCursor",null);
        return result;
    }
    Map<String,Object> inspectLoadSource(String packageId,String resourceId,String principal) throws Exception {
        if(!config.inspection.enabled)throw new NotFoundException();
        if(principal==null||principal.isBlank())throw new IllegalArgumentException("A server-resolved request identity is required");
        if(resourceId==null||resourceId.isBlank()||resourceId.length()>1024)throw new IllegalArgumentException("resourceId is invalid");
        ResolvedLiveSourceContext context=resolveLiveSourceContext(packageId,null);Path root=context.packageRoot();
        WorkerRequest request=liveInspectionRequest(context);request.inspectionAction="load-source";request.inspectionPath=resourceId;
        return executeLiveInspection(context,request);
    }
    Map<String,Object> inspectLoadCatalogDetail(String packageId,String resourceId,String principal) throws Exception {
        if(!config.inspection.enabled)throw new NotFoundException();
        if(principal==null||principal.isBlank())throw new IllegalArgumentException("A server-resolved request identity is required");
        if(resourceId==null||resourceId.isBlank()||resourceId.length()>1024)throw new IllegalArgumentException("resourceId is invalid");
        ResolvedLiveSourceContext context=resolveLiveSourceContext(packageId,null);Path root=context.packageRoot();
        WorkerRequest request=liveInspectionRequest(context);request.inspectionAction="load-detail";request.inspectionPath=resourceId;
        Map<String,Object> result=executeLiveInspection(context,request);
        Object revision=result.remove("revisionDigest");
        if(revision instanceof String)result.put("_cacheRevision",inspectionCacheToken(List.of(packageId,principal,revision,sourcePublicationLifecycle.generation(packageId,null))));
        return result;
    }
    Map<String,Object> validateLoadCatalogScenario(String packageId,String resourceId,String environment,String principal) throws Exception {
        return validateLoadCatalogScenario(packageId,resourceId,environment,principal,"load-catalog-validation");
    }
    Map<String,Object> validateLoadCatalogScenario(String packageId,String resourceId,String environment,String principal,String requestId) throws Exception {
        if(!config.inspection.enabled)throw new NotFoundException();
        requireValidationRecords();
        if(principal==null||principal.isBlank()||RequestIdentity.ANONYMOUS.equals(principal))
            throw new IllegalArgumentException("An authenticated request identity is required for Server-owned validation records");
        if(resourceId==null||resourceId.isBlank()||resourceId.length()>1024)throw new IllegalArgumentException("resourceId is invalid");
        long submittedNanos=System.nanoTime();String submittedAt=clock.instant().toString();
        PackageRegistry.Snapshot registry=packageRegistry.snapshot();Path root=pinPackageRoot(registry,packageId);
        if(root==null)throw new NotFoundException();validatePackageRoot(root);
        Map<String,Object> configuration=resolveExecutionConfiguration(packageId,root,environment);
        String selected=(String)configuration.get("environment");
        WorkerRequest request=inspectionRequest(packageId,root,selected);request.inspectionAction="load-scenario";request.inspectionPath=resourceId;
        ObjectNode validationInput=JSON.createObjectNode();validationInput.put("command","validate");validationInput.put("targetKind","load");
        validationInput.put("packageId",packageId);validationInput.put("target",resourceId);if(selected!=null)validationInput.put("environment",selected);
        ValidationPlan validationPlan=validationPlan(validationInput);validateValidationSubmission(validationPlan);
        String validationId=beginLoadCatalogValidation(validationPlan,principal,requestId,submittedAt,submittedNanos);
        long validationStartedNanos=System.nanoTime();String validationStartedAt=clock.instant().toString();
        Map<String,Object> result;
        try { result=executeInspection(root,request); }
        catch(Exception failure) {
            if(failure instanceof DraftValidationException invalid) {
                Map<String,Object> report=loadCatalogValidationReport(packageId,resourceId,selected,null,requestId,false,invalid.diagnostics);
                finishLoadCatalogValidation(validationId,principal,selected,null,submittedAt,validationStartedAt,
                        submittedNanos,validationStartedNanos,report,"COMPLETED","INVALID",null,null);
                throw new LoadCatalogValidationException(400,"ATT-SERVER-INVALID-REQUEST",invalid.getMessage(),invalid.diagnostics,validationId);
            }
            if(failure instanceof InspectionValidationException invalid) {
                Map<String,Object> report=loadCatalogValidationReport(packageId,resourceId,selected,null,requestId,false,invalid.diagnostics);
                finishLoadCatalogValidation(validationId,principal,selected,null,submittedAt,validationStartedAt,
                        submittedNanos,validationStartedNanos,report,"COMPLETED","INVALID",null,null);
                throw new LoadCatalogValidationException(422,invalid.code,invalid.summary(),invalid.diagnostics,validationId);
            }
            String state="FAILED",code="ATT-SERVER-VALIDATION-FAILED",summary="LOAD Scenario validation could not be completed";
            int status=500;List<Map<String,Object>> diagnostics=List.of();
            if(failure instanceof InspectionTimeoutException) {state="TIMED_OUT";code="ATT-SERVER-INSPECTION-TIMEOUT";summary="Read-only validation exceeded the Server time limit";status=504;}
            else if(failure instanceof InspectionCapacityException) {code="ATT-SERVER-INSPECTION-CAPACITY";summary="Validation Worker capacity is full; retry shortly";status=503;}
            else if(failure instanceof InspectionResponseTooLargeException) {code="ATT-SERVER-INSPECTION-RESPONSE-TOO-LARGE";summary="Validation response exceeded the configured limit";status=413;}
            else if(failure instanceof NotFoundException) {code="ATT-SERVER-NOT-FOUND";summary="The registered Package or validation target is unavailable";status=404;}
            else if(failure instanceof PackageConfigurationPolicy.EnvironmentDeniedException) {code="ATT-PACKAGE-ENVIRONMENT-DENIED";summary="The selected Environment is no longer authorized";status=403;}
            else if(failure instanceof InspectionConfigurationException invalid) {code="ATT-CFG-001";summary=invalid.summary();status=422;diagnostics=invalid.diagnostics;}
            else if(failure instanceof IllegalArgumentException) {code="ATT-SERVER-INVALID-REQUEST";summary="The typed validation request could not be completed";status=400;}
            else if(failure instanceof StaleCursorException) {code="ATT-RESOURCE-CURSOR-STALE";summary="Package content changed during validation; validate again";status=409;}
            finishLoadCatalogValidation(validationId,principal,selected,null,submittedAt,validationStartedAt,
                    submittedNanos,validationStartedNanos,null,state,null,code,summary);
            throw new LoadCatalogValidationException(status,code,summary,diagnostics,validationId);
        }
        Object rawValidationRevision=result.remove("validationSourceRevision");
        String validationSourceRevision=rawValidationRevision instanceof String
                &&((String)rawValidationRevision).matches("[a-f0-9]{64}")?(String)rawValidationRevision:null;
        Map<String,Object> validationPreview=new LinkedHashMap<>(result);
        Object rawScenario=result.remove("normalizedScenario"),rawRevision=result.remove("revisionDigest");
        Object rawSensitive=result.remove("containsSensitiveValues"),rawModel=result.get("model");
        if(!(rawScenario instanceof Map)||!(rawRevision instanceof String)||!((String)rawRevision).matches("[a-f0-9]{64}")
                ||!(rawSensitive instanceof Boolean)||!(rawModel instanceof String)
                ||!List.of("virtualUsers","arrivalRate").contains(rawModel)) {
            String code="ATT-SERVER-VALIDATION-FAILED";
            String summary="LOAD Scenario validation Worker returned an invalid response";
            List<Map<String,Object>> diagnostics=List.of(validationDiagnostic(
                    "ATT-SERVER-VALIDATION-RESPONSE-INVALID","ERROR",resourceId,"workerResponse",summary,null));
            Map<String,Object> failedReport=loadCatalogValidationReport(packageId,resourceId,selected,
                    validationSourceRevision,requestId,false,diagnostics);
            finishLoadCatalogValidation(validationId,principal,selected,validationSourceRevision,submittedAt,
                    validationStartedAt,submittedNanos,validationStartedNanos,failedReport,"FAILED",null,code,summary);
            throw new LoadCatalogValidationException(500,code,summary,diagnostics,validationId);
        }
        configuration=configurationRevision(configuration,(String)rawRevision);result.put("configuration",configuration);
        Map<String,Object> report=loadCatalogValidationReport(packageId,resourceId,selected,validationSourceRevision,requestId,true,List.of());
        Map<String,Object> saved=finishLoadCatalogValidation(validationId,principal,selected,validationSourceRevision,submittedAt,
                validationStartedAt,submittedNanos,validationStartedNanos,report,"COMPLETED","PASS",null,null);
        Map<String,Object> recordView=publicValidationRecord(saved,true);
        boolean executionReady="COMPLETED".equals(recordView.get("status"))&&"PASS".equals(recordView.get("overallStatus"))
                &&"CURRENT".equals(recordView.get("applicability"));
        result.put("validationId",validationId);result.put("overallStatus",recordView.get("overallStatus"));
        result.put("applicability",recordView.get("applicability"));result.put("validationStatus",recordView.get("status"));
        result.put("validation",executionReady?"valid":"unverified");result.put("runNow",executionReady);
        result.put("scheduleAvailable",Boolean.FALSE);
        if(!executionReady) {
            String reason="The validation result is stale or its current source context could not be verified. Validate again before running or scheduling.";
            result.put("scheduleReason",reason);
            if("PASS".equals(recordView.get("overallStatus"))) {
                boolean stale="STALE".equals(recordView.get("applicability"));
                String code=stale?"ATT-SERVER-VALIDATION-SOURCE-STALE":"ATT-SOURCE-APPROVAL-UNAVAILABLE";
                String summary=stale
                        ?"The Package or Environment changed before current-source approval. Validate again before running or scheduling."
                        :"Current source applicability could not be confirmed. Validate again before running or scheduling.";
                markLoadCatalogReadinessUnavailable(result,stale?"STALE":"UNVERIFIED",code,summary);
            }
        } else if(!config.scheduling.enabled) result.put("scheduleReason","Scheduling is disabled by Server policy.");
        else if(((Boolean)rawSensitive).booleanValue())
            result.put("scheduleReason","This scenario contains sensitive values and cannot be persisted as an immutable Schedule snapshot. Keep those values in protected package defaults.");
        else {
            @SuppressWarnings("unchecked") Map<String,Object> scenario=(Map<String,Object>)JSON.convertValue(rawScenario,Map.class);
            CatalogLoadDraftState draft=new CatalogLoadDraftState("C"+UUID.randomUUID().toString().replace("-","").toUpperCase(),
                    principal,packageId,selected,resourceId,(String)rawRevision,(String)rawModel,scenario,
                    (String)result.get("previewYaml"),configuration,clock.instant().plusMillis(DRAFT_TTL_MILLIS));
            draft.liveSourceApproval=liveSourceApproval(registry,registry.revision,packageId,selected,configuration,
                    principal,draft.expiresAt,loadExecutionDefinition(packageId,selected,scenario),
                    catalogLoadClosureRequest(draft),liveApprovalValidation(request,"normalizedScenario",
                            JSON.valueToTree(draft.scenario),validationPreview));
            Map<String,Object> approvalView=publicLiveSourceApprovalView(draft.liveSourceApproval,true);
            if(!"validated".equals(approvalView==null?null:approvalView.get("status"))
                    ||identityFromApproval(draft.liveSourceApproval)==null) {
                String code="ATT-SOURCE-APPROVAL-UNAVAILABLE";
                Object rawDiagnostic=approvalView==null?null:approvalView.get("diagnostic");
                if(rawDiagnostic instanceof Map<?,?> diagnostic&&diagnostic.get("code") instanceof String candidate
                        &&candidate.matches("[A-Z0-9-]{1,128}"))code=candidate;
                markLoadCatalogReadinessUnavailable(result,"UNVERIFIED",code,
                        "Current live-source approval could not be confirmed. Validate again before running or scheduling.");
            } else {
                try {
                    publishRegistryBoundDraft(draft.id,registry.revision,()->{
                        expireDrafts();checkDraftCapacity(principal);catalogLoadDrafts.put(draft.id,draft);
                    });
                    result.put("scheduleAvailable",Boolean.TRUE);result.put("draftId",draft.id);result.put("expiresAt",draft.expiresAt.toString());
                    result.put("liveSourceApproval",approvalView);
                } catch(DraftCapacityException full) {
                    markLoadCatalogScheduleUnavailable(result,"ATT-SERVER-DRAFT-CAPACITY",
                            "Temporary Schedule draft capacity is full. Retry validation after an existing draft expires.",approvalView);
                } catch(StaleDraftException stale) {
                    markLoadCatalogReadinessUnavailable(result,"STALE","ATT-SERVER-DRAFT-STALE",
                            "Package registration changed during validation. Validate again before running or scheduling.");
                } catch(RuntimeException failure) {
                    synchronized(draftLock) {
                        catalogLoadDrafts.remove(draft.id);registryBoundDrafts.remove(draft.id);
                    }
                    logLiveSourceApprovalUnavailable("publishing LOAD Catalog Schedule draft",failure);
                    markLoadCatalogReadinessUnavailable(result,"UNVERIFIED","ATT-SERVER-DRAFT-PUBLISH-FAILED",
                            "Temporary Schedule draft could not be published. Validate again before running or scheduling.");
                }
            }
        }
        return result;
    }

    private static void markLoadCatalogScheduleUnavailable(Map<String,Object> result,String code,String summary,
            Map<String,Object> approvedSourceView) {
        String safeCode=code!=null&&code.matches("[A-Z0-9-]{1,128}")?code:"ATT-SERVER-DRAFT-PUBLISH-FAILED";
        String safeSummary=summary==null||summary.isBlank()||summary.length()>512
                ?"Schedule draft could not be created. Validate again before scheduling."
                :summary;
        result.put("scheduleAvailable",Boolean.FALSE);result.remove("draftId");result.remove("expiresAt");
        result.put("scheduleReason",safeSummary);result.put("diagnostic",safeSummary);
        result.put("diagnostics",List.of(Map.of("code",safeCode,"severity","WARN",
                "field","schedule","message",safeSummary)));
        if(approvedSourceView!=null)result.put("liveSourceApproval",approvedSourceView);
    }

    private static void markLoadCatalogReadinessUnavailable(Map<String,Object> result,String applicability,
            String code,String summary) {
        String state=Set.of("CURRENT","STALE","UNVERIFIED").contains(applicability)?applicability:"UNVERIFIED";
        String safeCode=code!=null&&code.matches("[A-Z0-9-]{1,128}")?code:"ATT-SOURCE-APPROVAL-UNAVAILABLE";
        String safeSummary=summary==null||summary.isBlank()||summary.length()>512
                ?"Current LOAD execution readiness could not be verified. Validate again before running or scheduling."
                :summary;
        result.put("applicability",state);result.put("validation","unverified");
        result.put("runNow",Boolean.FALSE);result.put("scheduleAvailable",Boolean.FALSE);
        result.remove("draftId");result.remove("expiresAt");
        result.put("scheduleReason",safeSummary);result.put("diagnostic",safeSummary);
        result.put("diagnostics",List.of(Map.of("code",safeCode,"severity","WARN",
                "field","liveSourceApproval","message",safeSummary)));
        result.put("liveSourceApproval",unavailableLiveSourceApproval(safeCode,safeSummary));
    }

    private String beginLoadCatalogValidation(ValidationPlan plan,String actor,String requestId,String submittedAt,long submittedNanos) throws Exception {
        if(actor==null||actor.isBlank()||RequestIdentity.ANONYMOUS.equals(actor))
            throw new IllegalArgumentException("An authenticated request identity is required for Server-owned validation records");
        String id="V"+UUID.randomUUID().toString().replace("-","").toUpperCase(java.util.Locale.ROOT);
        String planJson=JSON.writeValueAsString(plan.input);
        admissionLifecycle.readLock().lock();
        try {
            if(closing)throw new InspectionCapacityException();
            String duplicate=store.createValidationRecord(id,actor,plan.all,plan.scope,plan.packageId,plan.target,plan.environment,
                    requestId,submittedAt,planJson,config.validationRecords,clock.instant(),false);
            if(duplicate!=null)throw new IllegalStateException("A unique LOAD validation record could not be created");
            if(!store.startValidationRecord(id,clock.instant().toString(),elapsedMillis(submittedNanos,System.nanoTime())))
                throw new IllegalStateException("The LOAD validation record could not be started");
            return id;
        } finally { admissionLifecycle.readLock().unlock(); }
    }

    private Map<String,Object> finishLoadCatalogValidation(String id,String actor,String environment,String sourceRevision,
            String submittedAt,String startedAt,long submittedNanos,long startedNanos,Map<String,Object> report,
            String state,String overallStatus,String errorCode,String errorMessage) throws Exception {
        store.validationSourceContext(id,environment,sourceRevision);
        long finishedNanos=System.nanoTime();String reportJson=report==null?null:JSON.writeValueAsString(report);
        boolean finished=store.finishValidationRecord(id,state,clock.instant().toString(),
                elapsedMillis(submittedNanos,startedNanos),elapsedMillis(startedNanos,finishedNanos),
                elapsedMillis(submittedNanos,finishedNanos),reportJson,overallStatus,errorCode,errorMessage,config.validationRecords);
        if(!finished) {
            Map<String,Object> current=store.validationRecord(id,actor);
            String currentStatus=current==null?null:String.valueOf(current.get("status"));
            if("CANCELLED".equals(currentStatus))
                throw new LoadCatalogValidationException(409,"ATT-SERVER-VALIDATION-CANCELLED",
                        "Validation was cancelled before its result could be accepted",List.of(),id);
            if(currentStatus!=null&&!Set.of("QUEUED","RUNNING").contains(currentStatus))
                throw new LoadCatalogValidationException(409,"ATT-SERVER-VALIDATION-TERMINAL",
                        "The validation record already reached a terminal state and was preserved",List.of(),id);
            throw new LoadCatalogValidationException(500,"ATT-SERVER-VALIDATION-RECORD-UPDATE-FAILED",
                    "The LOAD validation result could not be persisted",List.of(),id);
        }
        Map<String,Object> current=store.validationRecord(id,actor);
        if(current==null)throw new IllegalStateException("The LOAD validation record is unavailable after completion");
        return current;
    }

    private static Map<String,Object> loadCatalogValidationReport(String packageId,String resourceId,String environment,
            String sourceRevision,String requestId,boolean valid,List<Map<String,Object>> diagnostics) {
        att.server.api.AttValidationReport report=new att.server.api.AttValidationReport("LOAD","SERVER");
        report.context("packageId",packageId);report.context("target",resourceId);report.context("environment",environment);
        report.context("sourceRevision",sourceRevision);report.context("sourceMode","loadCatalog");
        att.server.api.AttValidationReport.Section section=report.addSection("Selected LOAD Scenario",resourceId,valid?"PASS":"FAIL");
        if(!valid) {
            if(diagnostics==null||diagnostics.isEmpty()) {
                section.diagnostic(validationDiagnostic("ATT-LOAD-SCENARIO-INVALID","ERROR",resourceId,"scenario",
                        "The selected LOAD Scenario could not be validated",null));
            } else for(Map<String,Object> source:diagnostics) {
                String code=source.get("code") instanceof String?(String)source.get("code"):"ATT-LOAD-SCENARIO-INVALID";
                Object rawMessage=source.get("summary") instanceof String?source.get("summary"):source.get("message");
                String message=rawMessage instanceof String?(String)rawMessage:"The selected LOAD Scenario could not be validated";
                message=att.server.api.internal.DiagnosticSanitizer.redactAbsolutePaths(
                        att.server.api.internal.DiagnosticSanitizer.redactText(message),null);
                String field=source.get("field") instanceof String?(String)source.get("field"):"scenario";
                Map<String,Object> diagnostic=validationDiagnostic(code,"ERROR",resourceId,field,message,
                        source.get("suggestion") instanceof String?(String)source.get("suggestion"):null);
                if(source.get("line") instanceof Number)diagnostic.put("line",source.get("line"));
                if(source.get("column") instanceof Number)diagnostic.put("column",source.get("column"));
                section.diagnostic(diagnostic);
            }
        }
        Map<String,Object> out=report.toMap();out.put("requestId",requestId);return out;
    }
    Map<String,Object> inspectDebugForm(String packageId,String type,String resourceId,String environment,String principal) throws Exception {
        Map<String,Object> result=inspectDebugFormInternal(packageId,type,resourceId,environment,principal);
        result.remove("revisionDigest");
        return result;
    }
    Map<String,Object> inspectQuickLoadForm(String packageId,String type,String resourceId,String model,String environment,String principal) throws Exception {
        if(!config.inspection.enabled)throw new NotFoundException();
        requireInlineLoadEnabled();
        if(principal==null||principal.isBlank())throw new IllegalArgumentException("A server-resolved request identity is required");
        if(!"virtualUsers".equals(model)&&!"arrivalRate".equals(model))throw new IllegalArgumentException("model is invalid");
        String selected=environment==null?null:inspectionEnvironment(environment,"environment");
        ResolvedLiveSourceContext context=resolveLiveSourceContext(packageId,selected);Path root=context.packageRoot();
        if(resourceId==null||resourceId.isBlank()||resourceId.length()>512)throw new IllegalArgumentException("resourceId is invalid");
        WorkerRequest request=liveInspectionRequest(context);
        request.inspectionAction="quick-load-form";request.inspectionType=type;request.inspectionResourceId=resourceId;request.loadModel=model;
        Map<String,Object> result=executeLiveInspection(context,request);result.remove("revisionDigest");result.remove("normalizedScenario");return result;
    }
    Map<String,Object> inspectQuickLoadPolicy(String packageId,String model,String environment,String templateId,String principal) throws Exception {
        if(!config.inspection.enabled)throw new NotFoundException();
        requireInlineLoadEnabled();
        if(principal==null||principal.isBlank())throw new IllegalArgumentException("A server-resolved request identity is required");
        if(!"virtualUsers".equals(model)&&!"arrivalRate".equals(model))throw new IllegalArgumentException("model is invalid");
        String selected=environment==null?null:inspectionEnvironment(environment,"environment");
        ResolvedLiveSourceContext context=resolveLiveSourceContext(packageId,selected);Path root=context.packageRoot();
        WorkerRequest request=liveInspectionRequest(context);
        request.inspectionAction="quick-load-policy";request.loadModel=model;request.inspectionPath=templateId;
        Map<String,Object> result=executeLiveInspection(context,request);result.remove("revisionDigest");result.put("limits",inlineLoadLimitView());return result;
    }
    Map<String,Object> inspectLoadTemplates(String packageId,String query,int offset,int limit,String principal) throws Exception {
        if(!config.inspection.enabled)throw new NotFoundException();
        requireInlineLoadEnabled();
        if(principal==null||principal.isBlank())throw new IllegalArgumentException("A server-resolved request identity is required");
        ResolvedLiveSourceContext context=resolveLiveSourceContext(packageId,null);Path root=context.packageRoot();
        WorkerRequest request=liveInspectionRequest(context);
        request.inspectionAction="load-templates";request.inspectionQuery=query;request.inspectionOffset=offset;request.inspectionLimit=limit;
        Map<String,Object> result=executeLiveInspection(context,request);
        result.put("limits",inlineLoadLimitView());
        return result;
    }
    private Map<String,Object> inlineLoadLimitView() {
        return Map.of("maxWorkloads",config.inlineLoad.maxWorkloads,"maxTargets",config.inlineLoad.maxTargets,
                "maxTotalUsers",config.inlineLoad.maxTotalUsers,"maxAggregateArrivalRatePerSecond",config.inlineLoad.maxAggregateArrivalRatePerSecond,
                "maxConcurrentPerWorkload",config.inlineLoad.maxConcurrentPerWorkload,"maxTotalConcurrent",config.inlineLoad.maxTotalConcurrent,
                "maxDurationSeconds",config.inlineLoad.maxDurationSeconds);
    }
    private Map<String,Object> inspectDebugFormInternal(String packageId,String type,String resourceId,String environment,
                                                        String principal) throws Exception {
        if(!config.inspection.enabled)throw new NotFoundException();
        if(principal==null||principal.isBlank())throw new IllegalArgumentException("A server-resolved request identity is required");
        if(resourceId==null||resourceId.isBlank()||resourceId.length()>512)throw new IllegalArgumentException("resourceId is invalid");
        String selected=environment==null?null:inspectionEnvironment(environment,"environment");
        ResolvedLiveSourceContext context=resolveLiveSourceContext(packageId,selected);Path root=context.packageRoot();
        WorkerRequest request=liveInspectionRequest(context);
        request.inspectionAction="debug-form";request.inspectionType=type;request.inspectionResourceId=resourceId;
        return executeLiveInspection(context,request);
    }
    Map<String,Object> createDebugDraft(JsonNode input,String principal) throws Exception {
        DebugDraft draft=buildDebugDraft(input,principal);
        PackageRegistry.Snapshot registry=packageRegistry.snapshot();
        draft.liveSourceApproval=liveSourceApproval(registry,draft.registryRevision,draft.packageId,draft.environment,
                draft.preview.get("configuration"),principal,draft.expiresAt,
                debugExecutionDefinition(draft),debugClosureRequest(draft),debugLiveApprovalValidation(draft));
        publishRegistryBoundDraft(draft.id,draft.registryRevision,()->{
            expireDrafts();
            checkDraftCapacity(principal);
            debugDrafts.put(draft.id,draft);
        });
        return debugDraftView(draft);
    }
    private DebugDraft buildDebugDraft(JsonNode input,String principal) throws Exception {
        if(principal==null||principal.isBlank())throw new IllegalArgumentException("A server-resolved request identity is required");
        if(!config.inspection.enabled)throw new NotFoundException();
        requireObject(input,"A JSON object is required");
        requireOnlyFields(input,"packageId","environment","target","input");
        String packageId=required(input,"packageId");PackageRegistry.Snapshot registry=packageRegistry.snapshot();
        Path root=pinPackageRoot(registry,packageId);if(root==null)throw new NotFoundException();validatePackageRoot(root);
        Map<String,Object> configuration=resolveExecutionConfiguration(packageId,root,optionalText(input,"environment"));
        String environment=(String)configuration.get("environment");
        JsonNode targetNode=input.get("target");requireObject(targetNode,"target must be a JSON object");requireOnlyFields(targetNode,"type","id");
        String type=required(targetNode,"type"),logicalId=required(targetNode,"id");
        if(!List.of("template","flow","tool").contains(type)||logicalId.length()>512||containsControl(logicalId))
            throw new IllegalArgumentException("target is invalid");
        JsonNode inputNode=input.get("input");requireObject(inputNode,"input must be a JSON object");
        Map<String,Object> submitted=JSON.convertValue(inputNode,Map.class);
        if(!submitted.containsKey("schemaVersion"))submitted.put("schemaVersion","att-debug/v1.2");
        WorkerRequest request=inspectionRequest(packageId,root,environment);
        request.inspectionAction="debug-input";request.inspectionType=type;request.inspectionTargetId=logicalId;
        request.inlineDebugInput=submitted;
        Map<String,Object> inspected=executeInspection(root,request);
        Object rawNormalized=inspected.remove("normalizedInput");
        Object rawDigest=inspected.remove("revisionDigest");
        inspected.put("configuration",configurationRevision(configuration,(String)rawDigest));
        Object rawSensitive=inspected.remove("containsSensitiveValues");
        if(!(rawNormalized instanceof Map)||!(rawDigest instanceof String)||!((String)rawDigest).matches("[a-f0-9]{64}")
                ||!(rawSensitive instanceof Boolean))
            throw new IllegalStateException("Debug validation Worker returned an invalid response");
        @SuppressWarnings("unchecked") Map<String,Object> normalized=(Map<String,Object>)JSON.convertValue(rawNormalized,Map.class);
        Object rawResource=inspected.get("resource"),rawTarget=inspected.get("target");
        if(!(rawResource instanceof Map)||!(rawTarget instanceof Map))throw new IllegalStateException("Debug validation Worker returned an invalid target");
        @SuppressWarnings("unchecked") Map<String,Object> resource=(Map<String,Object>)rawResource;
        String resourceId=String.valueOf(resource.get("resourceId"));
        @SuppressWarnings("unchecked") Map<String,Object> resolvedTarget=(Map<String,Object>)rawTarget;
        String resolvedType=String.valueOf(resolvedTarget.get("type")),resolvedId=String.valueOf(resolvedTarget.get("id"));
        DebugDraft draft=new DebugDraft("D"+UUID.randomUUID().toString().replace("-","").toUpperCase(),principal,packageId,
                environment,resolvedType,resolvedId,resourceId,(String)rawDigest,normalized,submitted,((Boolean)rawSensitive).booleanValue(),inspected,
                clock.instant().plusMillis(DRAFT_TTL_MILLIS),registry.revision);
        return draft;
    }
    Map<String,Object> createQuickLoadDraft(JsonNode input,String principal) throws Exception {
        if(principal==null||principal.isBlank())throw new IllegalArgumentException("A server-resolved request identity is required");
        if(!config.inspection.enabled)throw new NotFoundException();
        requireInlineLoadEnabled();
        requireObject(input,"A JSON object is required");
        requireOnlyFields(input,"packageId","environment","target","model","input","load","execution","testdata");
        String packageId=required(input,"packageId");PackageRegistry.Snapshot registry=packageRegistry.snapshot();
        Path root=pinPackageRoot(registry,packageId);if(root==null)throw new NotFoundException();validatePackageRoot(root);
        Map<String,Object> configuration=resolveExecutionConfiguration(packageId,root,optionalText(input,"environment"));
        String environment=(String)configuration.get("environment");
        JsonNode targetNode=input.get("target");requireObject(targetNode,"target must be a JSON object");requireOnlyFields(targetNode,"type","id");
        String type=required(targetNode,"type"),logicalId=required(targetNode,"id");
        if(!List.of("template","flow","tool").contains(type)||logicalId.length()>512||containsControl(logicalId))
            throw new IllegalArgumentException("target is invalid");
        String model=required(input,"model");
        if(!List.of("virtualUsers","arrivalRate").contains(model))throw new IllegalArgumentException("model is invalid");
        JsonNode inputNode=input.get("input");requireObject(inputNode,"input must be a JSON object");
        Map<String,Object> business=JSON.convertValue(inputNode,Map.class);
        Map<String,Object> load=objectMap(input.get("load"),"load must be a JSON object");
        Map<String,Object> execution=objectMap(input.get("execution"),"execution must be a JSON object");
        List<String> testdata=quickLoadTestdata(input.get("testdata"));
        WorkerRequest request=inspectionRequest(packageId,root,environment);
        request.inspectionAction="quick-load-input";request.inspectionType=type;request.inspectionTargetId=logicalId;
        request.loadModel=model;request.inlineLoadInput=business;request.loadOverrides=load;request.workloadExecution=execution;
        request.quickLoadTestdata=testdata;
        Map<String,Object> inspected=executeInspection(root,request);
        Object rawScenario=inspected.remove("normalizedScenario");
        Object rawDigest=inspected.remove("revisionDigest");
        inspected.put("configuration",configurationRevision(configuration,(String)rawDigest));
        Object rawSensitive=inspected.remove("containsSensitiveValues");
        if(!(rawScenario instanceof Map)||!(rawDigest instanceof String)||!((String)rawDigest).matches("[a-f0-9]{64}")||!(rawSensitive instanceof Boolean))
            throw new IllegalStateException("Quick Load validation Worker returned an invalid response");
        @SuppressWarnings("unchecked") Map<String,Object> scenario=(Map<String,Object>)JSON.convertValue(rawScenario,Map.class);
        enforceInlineLoadLimits(scenario);
        Object rawResource=inspected.get("resource"),rawTarget=inspected.get("target");
        if(!(rawResource instanceof Map)||!(rawTarget instanceof Map))throw new IllegalStateException("Quick Load validation Worker returned an invalid target");
        @SuppressWarnings("unchecked") Map<String,Object> resource=(Map<String,Object>)rawResource;
        String resourceId=String.valueOf(resource.get("resourceId"));
        @SuppressWarnings("unchecked") Map<String,Object> resolvedTarget=(Map<String,Object>)rawTarget;
        String resolvedType=String.valueOf(resolvedTarget.get("type")),resolvedId=String.valueOf(resolvedTarget.get("id"));
        QuickLoadDraft draft=new QuickLoadDraft("L"+UUID.randomUUID().toString().replace("-","").toUpperCase(),
                principal,packageId,environment,resolvedType,resolvedId,resourceId,model,(String)rawDigest,
                scenario,((Boolean)rawSensitive).booleanValue(),inspected,clock.instant().plusMillis(DRAFT_TTL_MILLIS));
        draft.liveSourceApproval=liveSourceApproval(registry,registry.revision,packageId,environment,
                inspected.get("configuration"),principal,draft.expiresAt,
                quickLoadExecutionDefinition(draft),quickLoadClosureRequest(draft),
                liveApprovalValidation(request,"normalizedScenario",JSON.valueToTree(draft.scenario),draft.preview));
        publishRegistryBoundDraft(draft.id,registry.revision,()->{
            expireDrafts();
            checkDraftCapacity(principal);
            quickLoadDrafts.put(draft.id,draft);
        });
        return quickLoadDraftView(draft);
    }
    Map<String,Object> createAdvancedLoadDraft(JsonNode input,String principal) throws Exception {
        return createAdvancedLoadDraft(input,principal,null,false,null,true);
    }
    Map<String,Object> createAdvancedLoadDraft(JsonNode input,String principal,boolean administrator) throws Exception {
        return createAdvancedLoadDraft(input,principal,null,administrator,null,true);
    }
    private Map<String,Object> createAdvancedLoadDraft(JsonNode input,String principal,Map<String,Object> approvedConfiguration) throws Exception {
        return createAdvancedLoadDraft(input,principal,approvedConfiguration,false);
    }
    private Map<String,Object> createAdvancedLoadDraft(JsonNode input,String principal,Map<String,Object> approvedConfiguration,boolean administrator) throws Exception {
        return createAdvancedLoadDraft(input,principal,approvedConfiguration,administrator,null,false);
    }
    private Map<String,Object> createAdvancedLoadDraft(JsonNode input,String principal,Map<String,Object> approvedConfiguration,
                                                       boolean administrator,Map<String,Object> pinnedSutSnapshot) throws Exception {
        return createAdvancedLoadDraft(input,principal,approvedConfiguration,administrator,pinnedSutSnapshot,false);
    }
    private Map<String,Object> createAdvancedLoadDraft(JsonNode input,String principal,Map<String,Object> approvedConfiguration,
                                                       boolean administrator,Map<String,Object> pinnedSutSnapshot,
                                                       boolean includeLiveSourceApproval) throws Exception {
        if(principal==null||principal.isBlank())throw new IllegalArgumentException("A server-resolved request identity is required");
        if(!config.inspection.enabled)throw new NotFoundException();
        requireInlineLoadEnabled();
        requireObject(input,"A JSON object is required");requireOnlyFields(input,"packageId","environment","scenario","templateComposition");
        String packageId=required(input,"packageId");PackageRegistry.Snapshot registry=packageRegistry.snapshot();
        Path root=pinPackageRoot(registry,packageId);if(root==null)throw new NotFoundException();validatePackageRoot(root);
        Map<String,Object> configuration=resolveExecutionConfiguration(packageId,root,optionalText(input,"environment"));
        if(approvedConfiguration!=null)configuration=approvedConfiguration;
        String environment=(String)configuration.get("environment");
        if(input.has("scenario")&&input.has("templateComposition"))throw new IllegalArgumentException("Choose scenario or templateComposition");
        JsonNode scenarioNode=input.has("templateComposition")?input.get("templateComposition"):input.get("scenario");requireObject(scenarioNode,"scenario must be a JSON object");
        @SuppressWarnings("unchecked") Map<String,Object> scenarioInput=(Map<String,Object>)JSON.convertValue(scenarioNode,Map.class);
        WorkerRequest request=inspectionRequest(packageId,root,environment);request.inspectionAction=input.has("templateComposition")?"load-template-compose":"load-scenario";request.inlineLoadScenario=scenarioInput;
        Map<String,Object> inspected=executeInspection(root,request);
        Object rawScenario=inspected.remove("normalizedScenario"),rawDigest=inspected.remove("revisionDigest");
        inspected.put("configuration",configurationRevision(configuration,(String)rawDigest));
        Object rawSensitive=inspected.remove("containsSensitiveValues");
        Object rawAuthoredSensitive=inspected.remove("containsSensitiveAuthoredValues");
        Object rawModel=inspected.get("model");
        if(!(rawScenario instanceof Map)||!(rawDigest instanceof String)||!((String)rawDigest).matches("[a-f0-9]{64}")
                ||!(rawSensitive instanceof Boolean)||!(rawAuthoredSensitive instanceof Boolean)||!(rawModel instanceof String)||!List.of("virtualUsers","arrivalRate").contains(rawModel))
            throw new IllegalStateException("Load validation Worker returned an invalid response");
        @SuppressWarnings("unchecked") Map<String,Object> scenario=(Map<String,Object>)JSON.convertValue(rawScenario,Map.class);
        enforceInlineLoadLimits(scenario);
        Map<String,Object> sutSnapshot=null;
        Object rawObservability=scenario.get("observability");
        if(rawObservability instanceof Map<?,?>) {
            if(pinnedSutSnapshot!=null) {
                sutMetrics.authorizeSnapshot(pinnedSutSnapshot,principal,administrator||sutAdminPrincipal(principal));
                sutSnapshot=pinnedSutSnapshot;
            } else {
                Map<String,Object> observability=JSON.convertValue(rawObservability,Map.class);
                SutMetricsService.BusinessCallContext callContext=businessCallContext(packageId,root,environment,
                        (String)rawDigest,workloadSubjects(scenario),observability);
                sutSnapshot=sutMetrics.resolveScenario(observability,principal,
                        administrator||sutAdminPrincipal(principal),callContext);
            }
        }
        else if(rawObservability!=null)throw new IllegalArgumentException("scenario.observability must be an object.");
        else if(pinnedSutSnapshot!=null)throw new IllegalArgumentException("The retained SUT Metrics snapshot does not match the replayed scenario.");
        Instant expiresAt=clock.instant().plusMillis(DRAFT_TTL_MILLIS);
        AdvancedLoadDraftState draft=new AdvancedLoadDraftState("A"+UUID.randomUUID().toString().replace("-","").toUpperCase(),
                principal,packageId,environment,(String)rawModel,(String)rawDigest,scenario,((Boolean)rawSensitive).booleanValue(),inspected,
                sutSnapshot,expiresAt, scenarioInput, input.has("templateComposition"), ((Boolean)rawAuthoredSensitive).booleanValue());
        if(includeLiveSourceApproval)
            draft.liveSourceApproval=liveSourceApproval(registry,registry.revision,packageId,environment,
                    inspected.get("configuration"),principal,draft.expiresAt,
                    loadExecutionDefinition(packageId,environment,scenario),advancedLoadClosureRequest(draft),
                    liveApprovalValidation(request,"normalizedScenario",JSON.valueToTree(draft.scenario),draft.preview));
        publishRegistryBoundDraft(draft.id,registry.revision,()->{
            expireDrafts();
            checkDraftCapacity(principal);
            advancedLoadDrafts.put(draft.id,draft);
        });
        return advancedLoadDraftView(draft);
    }
    /** Saves only the server-captured authored input of a fresh, validated draft. */
    Map<String,Object> saveLoadScenario(JsonNode body,String principal) throws Exception {
        requireLocalOperator(principal);requireInlineLoadEnabled();
        requireObject(body,"A JSON object is required");requireOnlyFields(body,"draftId","name","description","tags");
        String owner=savedScenarioOwner(principal),draftId=required(body,"draftId");
        String name=required(body,"name").trim();
        String description=fieldText(body,"description","",false);if(description==null)description="";
        if(name.isEmpty()||name.length()>120||containsControl(name)||description.length()>1000||containsControl(description))
            throw new IllegalArgumentException("Invalid Saved Scenario name or description");
        JsonNode tags=body.has("tags")?body.get("tags"):JSON.createArrayNode();
        if(!tags.isArray()||tags.size()>20)throw new IllegalArgumentException("Invalid Saved Scenario tags");
        for(JsonNode tag:tags)if(!tag.isTextual()||tag.asText().isBlank()||tag.asText().length()>64||containsControl(tag.asText()))
            throw new IllegalArgumentException("Invalid Saved Scenario tag");
        AdvancedLoadDraftState draft;
        synchronized(draftLock) {
            expireDrafts();draft=advancedLoadDrafts.get(draftId);
            if(draft==null||!draft.principal.equals(principal))throw new NotFoundException();
            requireLiveDraft(draft.expiresAt);
        }
        if(draft.containsSensitiveValues||draft.containsSensitiveAuthoredValues)
            throw new IllegalArgumentException("This definition contains protected values and cannot be saved; use safe references or remove them");
        verifyPackageRevision(draft.packageId,draft.environment,draft.revisionDigest);
        SavedLoadScenario record=new SavedLoadScenario();
        record.id="LS"+UUID.randomUUID().toString().replace("-","").toUpperCase(java.util.Locale.ROOT);
        record.ownerSubject=owner;record.packageId=draft.packageId;record.name=name;record.description=description;
        record.tagsJson=JSON.writeValueAsString(tags);record.model=draft.model;record.sourceRevision=draft.revisionDigest;
        Map<String,Object> authored=new LinkedHashMap<>();authored.put("packageId",draft.packageId);
        if(draft.environment!=null)authored.put("environment",draft.environment);
        authored.put(draft.templateComposition?"templateComposition":"scenario",draft.authored);
        record.authoredJson=JSON.writeValueAsString(authored);record.revision=1;record.createdAt=clock.instant().toString();record.updatedAt=record.createdAt;
        admissionLifecycle.readLock().lock();
        try {
            requireCurrentRegistryBinding(draftId);
            synchronized(draftLock) {
                requireLiveDraft(draft.expiresAt);
                if(advancedLoadDrafts.get(draftId)!=draft)throw new StaleDraftException();
                if(draft.savedScenarioId==null)store.createSavedLoadScenario(record,100);
                else {
                    if(!owner.equals(draft.savedScenarioOwner))throw new NotFoundException();
                    store.withSavedRevision(draft.savedScenarioId,owner,draft.savedScenarioRevision,draft.packageId,()->{store.createSavedLoadScenario(record,100);return null;});
                }
            }
        } finally {admissionLifecycle.readLock().unlock();}
        store.audit(principal,"SAVED_LOAD_CREATE",null,draft.packageId,"CREATED");
        Map<String,Object> view=new LinkedHashMap<>();view.put("id",record.id);view.put("revision",record.revision);
        view.put("name",record.name);view.put("packageId",record.packageId);view.put("model",record.model);
        view.put("needsValidation",Boolean.TRUE);return view;
    }
    private String savedScenarioOwner(String principal) throws Exception {
        if(principal==null||principal.isBlank()||RequestIdentity.ANONYMOUS.equals(principal)||principal.length()>256||containsControl(principal))throw new NotFoundException();
        if("local".equals(config.authMode)) {
            String subject=store.localPreferenceSubject(principal);if(subject==null)throw new NotFoundException();return subject;
        }
        return "container:"+principal;
    }

    Map<String,Object> getSavedLoadScenario(String id,String principal) throws Exception {
        requireLocalOperator(principal);SavedLoadScenario record=store.savedLoadScenario(id,savedScenarioOwner(principal));
        if(record==null)throw new NotFoundException();
        Map<String,Object> result=new LinkedHashMap<>();result.put("id",record.id);result.put("packageId",record.packageId);
        result.put("name",record.name);result.put("description",record.description);result.put("tags",JSON.readTree(record.tagsJson));
        result.put("model",record.model);result.put("revision",record.revision);result.put("createdAt",record.createdAt);result.put("updatedAt",record.updatedAt);
        result.put("definition",JSON.readTree(record.authoredJson));result.put("needsValidation",Boolean.TRUE);return result;
    }
    List<Map<String,Object>> savedLoadScenarios(String principal,int limit,int offset) throws Exception {
        requireLocalOperator(principal);List<Map<String,Object>> result=store.savedLoadScenarioSummaries(savedScenarioOwner(principal),limit,offset);
        for(Map<String,Object> item:result)item.put("needsValidation",Boolean.TRUE);
        return result;
    }
    Map<String,Object> updateSavedLoadScenario(String id,JsonNode body,String principal) throws Exception {
        requireLocalOperator(principal);requireInlineLoadEnabled();requireObject(body,"A JSON object is required");
        requireOnlyFields(body,"draftId","expectedRevision","name","description","tags");
        long expected=savedScenarioRevision(body);String owner=savedScenarioOwner(principal);
        SavedLoadScenario record=store.savedLoadScenario(id,owner);if(record==null)throw new NotFoundException();
        if(record.revision!=expected)throw new SavedScenarioConflictException();
        String draftId=required(body,"draftId");AdvancedLoadDraftState draft;
        synchronized(draftLock) {expireDrafts();draft=advancedLoadDrafts.get(draftId);
            if(draft==null||!draft.principal.equals(principal)||!draft.packageId.equals(record.packageId))throw new NotFoundException();
            requireLiveDraft(draft.expiresAt);
            if(draft.savedScenarioId!=null&&(!id.equals(draft.savedScenarioId)||draft.savedScenarioRevision!=expected))throw new SavedScenarioConflictException();
        }
        if(draft.containsSensitiveValues||draft.containsSensitiveAuthoredValues)
            throw new IllegalArgumentException("This definition contains protected values and cannot be saved; use safe references or remove them");
        String name=required(body,"name").trim();String description=fieldText(body,"description","",false);if(description==null)description="";
        JsonNode tags=body.has("tags")?body.get("tags"):JSON.createArrayNode();
        if(name.isEmpty()||name.length()>120||containsControl(name)||description.length()>1000||containsControl(description)||!tags.isArray()||tags.size()>20)
            throw new IllegalArgumentException("Invalid Saved Scenario metadata");
        for(JsonNode tag:tags)if(!tag.isTextual()||tag.asText().isBlank()||tag.asText().length()>64||containsControl(tag.asText()))throw new IllegalArgumentException("Invalid Saved Scenario tag");
        verifyPackageRevision(draft.packageId,draft.environment,draft.revisionDigest);
        Map<String,Object> authored=new LinkedHashMap<>();authored.put("packageId",draft.packageId);
        if(draft.environment!=null)authored.put("environment",draft.environment);
        authored.put(draft.templateComposition?"templateComposition":"scenario",draft.authored);
        record.name=name;record.description=description;record.tagsJson=JSON.writeValueAsString(tags);record.authoredJson=JSON.writeValueAsString(authored);
        record.model=draft.model;record.sourceRevision=draft.revisionDigest;record.updatedAt=clock.instant().toString();record.revision=expected+1;
        admissionLifecycle.readLock().lock();
        try {
            requireCurrentRegistryBinding(draftId);
            synchronized(draftLock) {
                requireLiveDraft(draft.expiresAt);if(advancedLoadDrafts.get(draftId)!=draft)throw new StaleDraftException();
                if(!store.updateSavedLoadScenario(record,expected))throw new SavedScenarioConflictException();
            }
        } finally {admissionLifecycle.readLock().unlock();}
        store.audit(principal,"SAVED_LOAD_UPDATE",null,record.packageId,"UPDATED");return getSavedLoadScenario(id,principal);
    }
    Map<String,Object> duplicateSavedLoadScenario(String id,long expected,String principal) throws Exception {
        requireLocalOperator(principal);String owner=savedScenarioOwner(principal);
        SavedLoadScenario source=store.savedLoadScenario(id,owner);if(source==null)throw new NotFoundException();
        if(source.revision!=expected)throw new SavedScenarioConflictException();
        Path root=packageRoot(source.packageId);if(root==null)throw new NotFoundException();validatePackageRoot(root);
        SavedLoadScenario copy=new SavedLoadScenario();copy.id="LS"+UUID.randomUUID().toString().replace("-","").toUpperCase(java.util.Locale.ROOT);
        copy.ownerSubject=owner;copy.packageId=source.packageId;copy.name=source.name.length()>113?source.name.substring(0,113)+" (copy)":source.name+" (copy)";
        copy.description=source.description;copy.tagsJson=source.tagsJson;copy.authoredJson=source.authoredJson;copy.model=source.model;
        copy.sourceRevision=source.sourceRevision;copy.revision=1;copy.createdAt=clock.instant().toString();copy.updatedAt=copy.createdAt;
        store.withSavedRevision(id,owner,expected,source.packageId,()->{store.createSavedLoadScenario(copy,100);return null;});
        store.audit(principal,"SAVED_LOAD_COPY",null,copy.packageId,"CREATED");return getSavedLoadScenario(copy.id,principal);
    }
    void deleteSavedLoadScenario(String id,long expected,String principal) throws Exception {
        requireLocalOperator(principal);String owner=savedScenarioOwner(principal);SavedLoadScenario record=store.savedLoadScenario(id,owner);
        if(record==null)throw new NotFoundException();
        if(!store.deleteSavedLoadScenario(id,owner,expected))throw new SavedScenarioConflictException();
        store.audit(principal,"SAVED_LOAD_DELETE",null,record.packageId,"DELETED");
    }
    static long savedScenarioRevision(JsonNode input) {
        JsonNode revision=input.get("expectedRevision");
        if(revision==null||!revision.isIntegralNumber()||!revision.canConvertToLong()||revision.longValue()<1||revision.longValue()==Long.MAX_VALUE)
            throw new IllegalArgumentException("expectedRevision must be a positive integer");
        return revision.longValue();
    }

    Map<String,Object> validateSavedLoadScenario(String id,long expectedRevision,String principal) throws Exception {
        requireLocalOperator(principal);String owner=savedScenarioOwner(principal);
        SavedLoadScenario source=store.savedLoadScenario(id,owner);
        if(source==null)throw new NotFoundException();
        if(source.revision!=expectedRevision)throw new SavedScenarioConflictException();
        JsonNode authored=JSON.readTree(source.authoredJson);
        Map<String,Object> view=createAdvancedLoadDraft(authored,principal);
        String draftId=String.valueOf(view.get("draftId"));
        synchronized(draftLock) {
            SavedLoadScenario current=store.savedLoadScenario(id,owner);
            AdvancedLoadDraftState draft=advancedLoadDrafts.get(draftId);
            if(current==null||current.revision!=expectedRevision||draft==null) {
                advancedLoadDrafts.remove(draftId);throw new SavedScenarioConflictException();
            }
            draft.savedScenarioId=id;draft.savedScenarioRevision=expectedRevision;draft.savedScenarioOwner=owner;
        }
        view.put("savedScenarioId",id);view.put("savedScenarioRevision",expectedRevision);return view;
    }

    Map<String,Object> getDebugDraft(String id,String principal) {
        if(id==null||!DRAFT_ID.matcher(id).matches())throw new NotFoundException();
        synchronized(draftLock) {
            expireDrafts();DebugDraft draft=debugDrafts.get(id);
            if(draft==null||!draft.principal.equals(principal))throw new NotFoundException();
            return debugDraftView(draft);
        }
    }
    Map<String,Object> getQuickLoadDraft(String id,String principal) {
        requireInlineLoadEnabled();
        if(id==null||!QUICK_LOAD_DRAFT_ID.matcher(id).matches())throw new NotFoundException();
        synchronized(draftLock) {
            expireDrafts();QuickLoadDraft draft=quickLoadDrafts.get(id);
            if(draft==null||!draft.principal.equals(principal))throw new NotFoundException();
            return quickLoadDraftView(draft);
        }
    }
    Map<String,Object> getAdvancedLoadDraft(String id,String principal) {
        requireInlineLoadEnabled();
        if(id==null||!ADVANCED_LOAD_DRAFT_ID.matcher(id).matches())throw new NotFoundException();
        synchronized(draftLock) {
            expireDrafts();AdvancedLoadDraftState draft=advancedLoadDrafts.get(id);
            if(draft==null||!draft.principal.equals(principal))throw new NotFoundException();
            return advancedLoadDraftView(draft);
        }
    }
    Map<String,Object> getCatalogLoadDraft(String id,String principal) {
        synchronized(draftLock) {
            expireDrafts();CatalogLoadDraftState draft=catalogLoadDrafts.get(id);
            if(draft==null||!draft.principal.equals(principal))throw new NotFoundException();
            return catalogLoadDraftView(draft);
        }
    }
    Map<String,Object> createRunDraft(JsonNode body,String principal) throws Exception {
        return createRunDraft(body,principal,false,null,true);
    }
    private Map<String,Object> createRunDraft(JsonNode body,String principal,boolean retainedSelection) throws Exception {
        return createRunDraft(body,principal,retainedSelection,null);
    }
    private Map<String,Object> createRunDraft(JsonNode body,String principal,boolean retainedSelection,Map<String,Object> approvedConfiguration) throws Exception {
        return createRunDraft(body,principal,retainedSelection,approvedConfiguration,false);
    }
    private Map<String,Object> createRunDraft(JsonNode body,String principal,boolean retainedSelection,
                                              Map<String,Object> approvedConfiguration,
                                              boolean includeLiveSourceApproval) throws Exception {
        RunDefinition run=retainedSelection?RunDefinition.parseRetained(body):RunDefinition.parse(body);
        if(principal==null||principal.isBlank())throw new IllegalArgumentException("A server-resolved request identity is required");
        if(!config.inspection.enabled)throw new NotFoundException();
        String packageId=run.workerInput.path("packageId").asText();
        PackageRegistry.Snapshot registry=packageRegistry.snapshot();
        ObjectNode input=run.workerInput.deepCopy();
        String requested=optionalText(input,"environment");
        boolean liveCase=includeLiveSourceApproval&&config.managedSourceDispatch.allows(packageId)
                &&!run.resourceTarget&&!run.nativeCaseTarget&&!run.nativeSuiteTarget&&!input.path("diagnosticMode").asBoolean();
        ResolvedLiveSourceContext previewContext=liveCase?resolveLiveSourceContext(registry,packageId,requested):null;
        Path root=liveCase?previewContext.packageRoot():pinPackageRoot(registry,packageId);
        if(root==null)throw new NotFoundException();
        if(liveCase)validateLiveSourceContext(previewContext);else validatePackageRoot(root);
        Map<String,Object> configuration=liveCase?resolveLiveExecutionConfiguration(previewContext,requested,null)
                :resolveExecutionConfiguration(packageId,root,requested);
        if(approvedConfiguration!=null)configuration=approvedConfiguration;
        input.put("environment",(String)configuration.get("environment"));
        // The request omits config when using the Server's shared runtime configuration.
        // Persist its absolute canonical path so draft revision checks and scheduled RUNs
        // keep resolving the same file outside the package root.
        input.put("config",config.runtimeConfigPath.toString());
        if(input.path("rerunFailed").asBoolean(false))resolveFailedCases(input,principal,packageId);
        Map<String,Object> preview;DebugDraft resourceDebugDraft=null;String revision;
        if(run.resourceTarget) {
            ObjectNode debug=JSON.createObjectNode();debug.put("packageId",packageId);
            debug.set("environment",input.get("environment"));
            debug.set("target",body.get("target"));debug.set("input",body.get("input"));
            resourceDebugDraft=buildDebugDraft(debug,principal);
            preview=debugDraftView(resourceDebugDraft);preview.remove("draftId");
            input.set("inlineDebugInput",JSON.valueToTree(resourceDebugDraft.input));
            input.put("draftResourceId",resourceDebugDraft.resourceId);revision=resourceDebugDraft.revisionDigest;
        } else if(run.nativeCaseTarget) {
            input.put("nativeCaseDefinitionId",run.nativeDefinitionId);
            input.set("nativeResolvedCaseIds",JSON.valueToTree(run.resolvedCaseIds));
            WorkerRequest request=applyWorkerPolicy(JSON.treeToValue(input,WorkerRequest.class));
            request.protocolVersion="att-worker/v1";request.command="inspect";request.packageRoot=root.toString();
            request.jobId="I"+UUID.randomUUID().toString().replace("-","");request.inspectionAction="native-run-input";
            request.config=workerConfigPath().toString();request.registeredPackageId=packageId;
            request.packageRegistryRevision=registry.revision;
            request.nativeCaseDefinitionId=run.nativeDefinitionId;request.nativeResolvedCaseIds=run.resolvedCaseIds;
            ObjectNode policy=JSON.createObjectNode();applyInspectionPolicy(policy,packageId);
            JSON.readerForUpdating(request).readValue(policy);
            preview=executeInspection(root,request);revision=(String)preview.remove("revisionDigest");
            Object selected=preview.get("selectedCaseIds");
            if(!(selected instanceof List<?> ids)||ids.isEmpty()
                    ||!sameUniqueStrings(ids,run.resolvedCaseIds))
                throw new IllegalArgumentException("Native RUN validation did not preserve the exact selected Case IDs");
            // Pin the S01 Definition/source execution order returned by inspection, not request order.
            input.set("nativeResolvedCaseIds",JSON.valueToTree(selected));
            Object sourcePath=preview.remove("sourcePath");
            if(!(sourcePath instanceof String path)||path.isBlank())
                throw new IllegalArgumentException("Native RUN validation did not retain its Definition source");
            input.put("nativeCaseSourcePath",safeRelative(path,"nativeCaseSourcePath"));
        } else if(run.nativeSuiteTarget) {
            WorkerRequest request=applyWorkerPolicy(JSON.treeToValue(input,WorkerRequest.class));
            request.protocolVersion="att-worker/v1";request.command="inspect";request.packageRoot=root.toString();
            request.jobId="I"+UUID.randomUUID().toString().replace("-","");request.inspectionAction="native-suite-input";
            request.config=workerConfigPath().toString();request.registeredPackageId=packageId;
            request.packageRegistryRevision=registry.revision;
            request.nativeSuiteDefinitionIds=run.nativeDefinitionIds;
            request.nativeSuiteQualifiedCaseIds=run.nativeSuiteRerunFailed?Collections.emptyList():run.qualifiedCaseIds;
            request.nativeSuiteTags=run.nativeSuiteRerunFailed?Collections.emptyList():run.nativeSuiteTags;
            request.nativeSuiteExcludeTags=run.nativeSuiteRerunFailed?Collections.emptyList():run.nativeSuiteExcludeTags;
            request.nativeSuiteAll=run.nativeSuiteRerunFailed?Boolean.TRUE:run.nativeSuiteAll;
            ObjectNode policy=JSON.createObjectNode();applyInspectionPolicy(policy,packageId);
            JSON.readerForUpdating(request).readValue(policy);
            preview=executeInspection(root,request);revision=(String)preview.remove("revisionDigest");
            Object selected=preview.get("selectedQualifiedCaseIds");
            if(!(selected instanceof List<?> ids)||ids.isEmpty()||ids.size()>att.testcase.TestCaseSuiteResolver.MAX_SELECTED_CASES)
                throw new IllegalArgumentException("Native Suite validation did not resolve a nonempty bounded selection");
            if(run.nativeSuiteRerunFailed) {
                preview=new LinkedHashMap<>(preview);
                att.api.NativeSuiteRetryLineage retry=resolveLatestNativeSuiteRetry(principal,packageId,
                        run.nativeDefinitionIds,revision,preview);
                List<String> retryIds=retry.failedQualifiedCaseIds();
                List<Map<String,Object>> retryCases=new ArrayList<>();
                Object currentCases=preview.get("cases");
                if(!(currentCases instanceof List<?> rows))throw new IllegalArgumentException("Native Suite validation did not retain Case source identities");
                Set<String> retryIdSet=new LinkedHashSet<>(retryIds);
                for(Object value:rows)if(value instanceof Map<?,?> row&&retryIdSet.contains(row.get("qualifiedCaseId")))
                    retryCases.add(JSON.convertValue(row,Map.class));
                if(retryCases.size()!=retryIds.size())throw new IllegalArgumentException("Native Suite validation did not preserve every frozen failed Qualified Case ID");
                preview.put("selectedQualifiedCaseIds",retryIds);preview.put("selectedCount",retryIds.size());
                preview.put("cases",retryCases);preview.put("retryLineage",retry.toMap());
                preview.put("retrySourcePolicy","latest eligible completed Native Suite RUN");
                selected=retryIds;
                request.nativeSuiteQualifiedCaseIds=retryIds;request.nativeSuiteAll=Boolean.FALSE;
                request.nativeSuiteTags=Collections.emptyList();request.nativeSuiteExcludeTags=Collections.emptyList();
                request.nativeSuiteRetry=retry.toMap();
                input.set("nativeSuiteRetry",JSON.valueToTree(retry.toMap()));
            }
            input.set("nativeSuiteQualifiedCaseIds",JSON.valueToTree(selected));
            input.put("nativeSuiteAll",false);input.set("nativeSuiteTags",JSON.createArrayNode());
            input.set("nativeSuiteExcludeTags",JSON.createArrayNode());
            Object sourcePaths=preview.remove("sourcePaths");
            if(!(sourcePaths instanceof Map<?,?> paths)||paths.size()!=run.nativeDefinitionIds.size())
                throw new IllegalArgumentException("Native Suite validation did not retain every Definition source");
            Map<String,String> retainedPaths=new LinkedHashMap<>();
            for(String definitionId:run.nativeDefinitionIds) {
                Object path=paths.get(definitionId);
                if(!(path instanceof String text)||text.isBlank())
                    throw new IllegalArgumentException("Native Suite validation did not retain Definition source: "+definitionId);
                retainedPaths.put(definitionId,safeRelative(text,"nativeSuiteSourcePaths."+definitionId));
            }
            input.set("nativeSuiteSourcePaths",JSON.valueToTree(retainedPaths));
        } else {
            WorkerRequest request=applyWorkerPolicy(JSON.treeToValue(input,WorkerRequest.class));
            request.protocolVersion="att-worker/v1";request.command="inspect";request.packageRoot=root.toString();
            request.jobId="I"+UUID.randomUUID().toString().replace("-","");request.inspectionAction="run-input";
            request.config=liveCase?previewContext.globalConfigPath().toString():workerConfigPath().toString();
            request.suites=safePaths(request.suites,"suites");if(request.suites!=null)for(String suite:request.suites)validatePackagePath(root,suite,"suites");
            request.suiteDirectory=safeRelative(request.suiteDirectory,"suiteDirectory");validatePackagePath(root,request.suiteDirectory,"suiteDirectory");
            if(request.environment!=null)request.environment=inspectionEnvironment(request.environment,"environment");
            ObjectNode policy=JSON.createObjectNode();applyInspectionPolicy(policy,packageId);
            JSON.readerForUpdating(request).readValue(policy);
            if(liveCase) {
                var selected=previewContext.withEnvironment(request.environment);
                String expected=requiredLiveApprovalDigest(configuration,"executionRevisionDigest");
                preview=executeLiveInspection(selected,trustedLiveApprovalValidationRequest(selected,request,expected));
                if(!expected.equals(preview.get("revisionDigest")))throw new StaleDraftException();
            } else preview=executeInspection(root,request);
            revision=(String)preview.remove("revisionDigest");
            Object ids=preview.get("selectedCaseIds");
            if(!(ids instanceof List<?> selected)||selected.isEmpty()||selected.size()>10000)throw new IllegalArgumentException("RUN must select between 1 and 10000 cases");
            // Freeze the resolved selection; never reevaluate tags or rerun history when a schedule fires.
            input.set("caseIds",JSON.valueToTree(selected));input.remove("tags");input.remove("excludeTags");input.remove("rerunFailed");
        }
        if(revision==null||!revision.matches("[a-f0-9]{64}"))throw new IllegalStateException("RUN validation did not return a package revision");
        configuration=configurationRevision(configuration,revision);
        preview.put("configuration",configuration);input.set("configurationProvenance",JSON.valueToTree(configuration));
        input.put("expectedRevisionDigest",revision);applyInspectionPolicy(input,packageId);
        Instant expiresAt=clock.instant().plusMillis(DRAFT_TTL_MILLIS);
        RunDraft draft=new RunDraft("R"+UUID.randomUUID().toString().replace("-","").toUpperCase(),principal,packageId,revision,input,
                new LinkedHashMap<>(preview),expiresAt,resourceDebugDraft,null);
        if(includeLiveSourceApproval) {
            JobExecutionSpec approvedSpec=capturePrevalidatedExecutionSpec("run",draft.workerInput,null);
            JsonNode approvedDefinition=approvedSpec==null?runExecutionDefinition(draft):approvedSpec.definition();
            draft=draft.withLiveSourceApproval(liveSourceApproval(registry,registry.revision,packageId,
                    String.valueOf(configuration.get("environment")),configuration,principal,
                    expiresAt,approvedDefinition,runClosureRequest(draft),runLiveApprovalValidation(draft)));
        }
        RunDraft storedDraft=draft;
        publishRegistryBoundDraft(storedDraft.id,registry.revision,()->{
            expireDrafts();
            checkDraftCapacity(principal);
            runDrafts.put(storedDraft.id,storedDraft);
        });
        return runDraftView(storedDraft);
    }
    private void resolveFailedCases(ObjectNode input,String principal,String packageId) throws Exception {
        byte[] selectedManifest=null;
        for(Map<String,Object> previous:store.completedOwnedPackageRuns(principal,packageId)) {
            if(!principal.equals(previous.get("principal"))||!packageId.equals(previous.get("packageId"))||!"run".equals(previous.get("command"))||!List.of("PASS","FAIL","ERROR","INVALID").contains(previous.get("status")))continue;
            String previousJobId=String.valueOf(previous.get("jobId"));
            Path output=config.dataDir.resolve("jobs").resolve(previousJobId).resolve("output");
            if(Files.isDirectory(output)) {
                List<Path> manifests=List.of();
                try(var files=Files.walk(output,3)){manifests=files.filter(file->file.getFileName().toString().equals("run.yaml")&&Files.isRegularFile(file,java.nio.file.LinkOption.NOFOLLOW_LINKS)).toList();}
                catch(java.nio.file.NoSuchFileException archivedDuringScan) {
                    // The archive writer can remove the source after the directory check.
                }
                if(manifests.size()>1)throw new IllegalArgumentException("Previous Case RUN manifest is unavailable or exceeds the selection limit");
                if(manifests.size()==1) {
                    Path manifest=manifests.get(0);
                    try {
                        if(Files.size(manifest)>8*1024*1024)throw new IllegalArgumentException("Previous Case RUN manifest is unavailable or exceeds the selection limit");
                        selectedManifest=Files.readAllBytes(manifest);
                    } catch(java.nio.file.NoSuchFileException archivedDuringRead) {
                        // Archive cleanup can remove the source between discovery and reading; use its verified ZIP copy below.
                    }
                }
            }
            if(selectedManifest==null)selectedManifest=archivedCaseRunManifest(previousJobId);
            if(selectedManifest!=null)break;
            // A Template/Flow/Tool RUN has a specialized report, not a Case manifest.
        }
        if(selectedManifest==null)throw new IllegalArgumentException("No completed owned Case RUN is available for rerunFailed");
        Object document=new Yaml().load(new String(selectedManifest,StandardCharsets.UTF_8));
        if(!(document instanceof Map<?,?> manifest)||!(manifest.get("cases") instanceof List<?> cases))throw new IllegalArgumentException("Previous Case RUN manifest is invalid");
        List<String> failed=new ArrayList<>();
        for(Object value:cases)if(value instanceof Map<?,?> row&&List.of("FAIL","ERROR","INVALID").contains(row.get("status"))&&row.get("caseId") instanceof String id) {
            if(!input.has("caseIds")||JSON.convertValue(input.get("caseIds"),List.class).contains(id))failed.add(id);
        }
        if(failed.isEmpty())throw new IllegalArgumentException("Previous Case RUN has no failed cases matching this selection");
        input.set("caseIds",JSON.valueToTree(failed));input.remove("rerunFailed");
    }
    private att.api.NativeSuiteRetryLineage resolveLatestNativeSuiteRetry(String principal,String packageId,
            List<String> definitionIds,String currentRevision,Map<String,Object> currentPreview) throws Exception {
        List<String> expectedDefinitions=new ArrayList<>(definitionIds);expectedDefinitions.sort(String::compareTo);
        Object rawCurrentCases=currentPreview.get("cases");
        if(!(rawCurrentCases instanceof List<?> currentRows))
            throw new IllegalArgumentException("Native Suite validation did not retain Case source identities");
        Map<String,Map<?,?>> currentById=new LinkedHashMap<>();
        for(Object value:currentRows) {
            if(!(value instanceof Map<?,?> row)||!(row.get("qualifiedCaseId") instanceof String id)
                    ||currentById.put(id,row)!=null)
                throw new IllegalArgumentException("Native Suite validation returned duplicate or invalid Case source identities");
        }
        for(Map<String,Object> previous:store.completedOwnedPackageRuns(principal,packageId)) {
            if(!principal.equals(previous.get("principal"))||!packageId.equals(previous.get("packageId"))
                    ||!"run".equals(previous.get("command"))
                    ||!List.of("PASS","FAIL","ERROR","INVALID").contains(previous.get("status")))continue;
            String sourceJobId=String.valueOf(previous.get("jobId"));
            if(!sourceJobId.matches("J[A-F0-9]{16}"))continue;
            Map<String,String> sourceRecord=store.executionSpec(sourceJobId);
            if(sourceRecord==null||!principal.equals(sourceRecord.get("principal"))||sourceRecord.get("spec")==null)continue;
            JobExecutionSpec sourceSpec;
            try {sourceSpec=JobExecutionSpec.parse(sourceRecord.get("spec"));}
            catch(Exception unreadable) {continue;}
            JsonNode sourceDefinition=sourceSpec.definition();JsonNode sourceTarget=sourceDefinition.path("target");
            if(!"nativeSuite".equals(sourceTarget.path("type").asText()))continue;
            List<String> sourceDefinitions=JSON.convertValue(sourceTarget.path("definitionIds"),List.class);
            sourceDefinitions.sort(String::compareTo);
            if(!expectedDefinitions.equals(sourceDefinitions))continue;
            if(!currentRevision.equals(sourceSpec.revision()))
                throw new JobConflictException("ATT-SERVER-NATIVE-SUITE-RETRY-REVISION-STALE",
                        "The latest eligible Native Suite RUN uses a different Package revision. Validate against that source revision or run a new Suite first.");
            byte[] bytes=completedRunManifest(sourceJobId);
            if(bytes==null)throw new IllegalArgumentException("The latest eligible completed Native Suite RUN manifest is unavailable");
            if(bytes.length>8*1024*1024)throw new IllegalArgumentException("The latest Native Suite RUN manifest exceeds the retry limit");
            String manifestDigest=sha256Bytes(bytes);
            Object loaded=new Yaml().load(new String(bytes,StandardCharsets.UTF_8));
            if(!(loaded instanceof Map<?,?> manifest)||!(manifest.get("run") instanceof Map<?,?> run)
                    ||!(manifest.get("cases") instanceof List<?> cases))
                throw new IllegalArgumentException("The latest eligible Native Suite RUN manifest is invalid");
            if(!(run.get("id") instanceof String sourceRunId))
                throw new IllegalArgumentException("The latest Native Suite RUN has no source run ID");
            try {att.core.IdentifierValidator.runId(sourceRunId);}catch(IllegalArgumentException invalid){throw new IllegalArgumentException("The latest Native Suite RUN has an invalid run ID");}
            List<String> manifestDefinitions=run.get("definitionIds") instanceof List<?>
                    ?JSON.convertValue(run.get("definitionIds"),List.class):Collections.emptyList();
            if(!"COMPLETE".equals(run.get("state"))||!"nativeSuite".equals(run.get("targetType"))
                    ||!packageId.equals(run.get("packageId"))||!expectedDefinitions.equals(manifestDefinitions))
                throw new IllegalArgumentException("The latest eligible Native Suite RUN identity does not match its retained Job");
            Object rawSelectedCount=run.get("selectedCaseCount");
            int sourceSelectedCount=rawSelectedCount instanceof Number?((Number)rawSelectedCount).intValue():-1;
            Object rawSources=run.get("caseSources");
            if(sourceSelectedCount<1||!(rawSources instanceof List<?> sourceCases)
                    ||sourceCases.size()!=sourceSelectedCount||cases.size()!=sourceSelectedCount)
                throw new IllegalArgumentException("The latest Native Suite RUN does not retain complete source identity evidence");
            if(!(run.get("definitions") instanceof List<?> sourceDefinitionRows))
                throw new IllegalArgumentException("The latest Native Suite RUN does not retain Definition revisions");
            Map<String,String> currentRevisions=currentPreview.get("sourceRevisions") instanceof Map<?,?> values
                    ?JSON.convertValue(values,Map.class):Collections.emptyMap();
            Map<String,String> currentPaths=currentPreview.get("sourcePaths") instanceof Map<?,?> values
                    ?JSON.convertValue(values,Map.class):Collections.emptyMap();
            Map<String,Map<?,?>> sourceDefinitionsById=new LinkedHashMap<>();
            for(Object value:sourceDefinitionRows)if(value instanceof Map<?,?> row&&row.get("definitionId") instanceof String id)
                sourceDefinitionsById.put(id,row);
            if(sourceDefinitionsById.size()!=expectedDefinitions.size())
                throw new IllegalArgumentException("The latest Native Suite RUN has incomplete Definition revisions");
            for(String id:expectedDefinitions) {
                Map<?,?> source=sourceDefinitionsById.get(id);
                if(source==null||!java.util.Objects.equals(source.get("sourceRevision"),currentRevisions.get(id))
                        ||!java.util.Objects.equals(source.get("sourceReference"),currentPaths.get(id)))
                    throw new JobConflictException("ATT-SERVER-NATIVE-SUITE-RETRY-REVISION-STALE",
                            "Pinned Definition sources changed since the latest Native Suite RUN.");
            }
            Map<String,Map<?,?>> sourceCasesById=new LinkedHashMap<>();
            for(Object value:sourceCases) {
                if(!(value instanceof Map<?,?> row)||!(row.get("qualifiedCaseId") instanceof String id)
                        ||sourceCasesById.put(id,row)!=null)
                    throw new IllegalArgumentException("The latest Native Suite RUN contains duplicate or invalid source identities");
            }
            if(sourceCasesById.size()!=sourceSelectedCount)
                throw new IllegalArgumentException("The latest Native Suite RUN has invalid source identity records");
            for(Map.Entry<String,Map<?,?>> source:sourceCasesById.entrySet()) {
                Map<?,?> current=currentById.get(source.getKey());
                if(current==null||!sameNativeSuiteSourceIdentity(source.getValue(),current))
                    throw new JobConflictException("ATT-SERVER-NATIVE-SUITE-RETRY-REVISION-STALE",
                            "Pinned Case or Flow sources changed since the latest Native Suite RUN: " + source.getKey());
            }
            List<String> failed=failedExecutedNativeSuiteCaseIds(cases,sourceCasesById);
            if(failed.isEmpty())throw new IllegalArgumentException("The latest eligible completed Native Suite RUN has no failed executed Cases");
            if(failed.size()>att.testcase.TestCaseSuiteResolver.MAX_SELECTED_CASES)
                throw new IllegalArgumentException("The latest Native Suite RUN exceeds the retry selection limit");
            int attempt=1;JsonNode sourceRetry=sourceSpec.value.path("nativeSuiteRetry");
            if(sourceRetry.isObject())attempt=Math.addExact(sourceRetry.path("retryAttemptNumber").asInt(0),1);
            return new att.api.NativeSuiteRetryLineage(sourceJobId,sourceRunId,manifestDigest,sourceSpec.revision(),
                    sourceSelectedCount,attempt,failed);
        }
        throw new IllegalArgumentException("No latest eligible completed Native Suite RUN is available for rerun-failed");
    }
    private static boolean sameNativeSuiteSourceIdentity(Map<?,?> source,Map<?,?> current) {
        for(String key:List.of("definitionId","qualifiedCaseId","sourceReference","sourceRevision","flowId",
                "flowRevision","sourceRecordId","recordIndex","dataSourceType","dataSourceReference",
                "workbookSha256","resolvedInputDigest","dependencies"))
            if(!java.util.Objects.deepEquals(source.get(key),current.get(key)))return false;
        return true;
    }
    private static List<String> failedExecutedNativeSuiteCaseIds(List<?> cases,Map<String,Map<?,?>> sourceCasesById) {
        List<String> failed=new ArrayList<>();Set<String> seen=new LinkedHashSet<>();
        for(Object value:cases) {
            if(!(value instanceof Map<?,?> row)||!(row.get("qualifiedCaseId") instanceof String id)
                    ||!seen.add(id)||!sourceCasesById.containsKey(id)
                    ||!(row.get("executed") instanceof Boolean)||!(row.get("status") instanceof String))
                throw new IllegalArgumentException("The Native Suite RUN has invalid or incomplete Case result rows");
            if(Boolean.TRUE.equals(row.get("executed"))&&List.of("FAIL","ERROR","INVALID").contains(row.get("status")))
                failed.add(id);
        }
        if(!seen.equals(sourceCasesById.keySet()))
            throw new IllegalArgumentException("The Native Suite RUN result IDs do not match its retained source identities");
        return failed;
    }
    private byte[] completedRunManifest(String jobId) throws Exception {
        Path output=config.dataDir.resolve("jobs").resolve(jobId).resolve("output");
        if(Files.isDirectory(output,java.nio.file.LinkOption.NOFOLLOW_LINKS)&&!Files.isSymbolicLink(output)) {
            List<Path> manifests;
            try(var files=Files.walk(output,3)) {
                manifests=files.filter(file->file.getFileName().toString().equals("run.yaml")
                        &&Files.isRegularFile(file,java.nio.file.LinkOption.NOFOLLOW_LINKS)&&!Files.isSymbolicLink(file)).toList();
            } catch(java.nio.file.NoSuchFileException archivedDuringScan) {manifests=List.of();}
            if(manifests.size()>1)throw new IllegalArgumentException("The completed Native Suite RUN manifest is ambiguous");
            if(manifests.size()==1) {
                Path manifest=manifests.get(0);
                if(Files.size(manifest)>8L*1024L*1024L)throw new IllegalArgumentException("The completed Native Suite RUN manifest exceeds the retry limit");
                try{return Files.readAllBytes(manifest);}catch(java.nio.file.NoSuchFileException archivedDuringRead) { /* Read the verified archive below. */ }
            }
        }
        return archivedCaseRunManifest(jobId);
    }
    private void verifyFrozenNativeSuiteRetry(att.api.NativeSuiteRetryLineage retry,String principal,
            String packageId,List<String> definitionIds,boolean requireLatest) throws Exception {
        Map<String,Object> sourceJob=store.get(retry.sourceJobId());
        if(sourceJob==null||!principal.equals(sourceJob.get("principal"))||!packageId.equals(sourceJob.get("packageId"))
                ||!"run".equals(sourceJob.get("command"))
                ||!List.of("PASS","FAIL","ERROR","INVALID").contains(sourceJob.get("status")))
            throw new IllegalArgumentException("The frozen Native Suite retry source Job is no longer eligible or owned by this principal");
        Map<String,String> sourceRecord=store.executionSpec(retry.sourceJobId());
        if(sourceRecord==null||!principal.equals(sourceRecord.get("principal"))||sourceRecord.get("spec")==null)
            throw new IllegalArgumentException("The frozen Native Suite retry source execution snapshot is unavailable");
        JobExecutionSpec sourceSpec=JobExecutionSpec.parse(sourceRecord.get("spec"));
        JsonNode sourceDefinition=sourceSpec.definition(),sourceTarget=sourceDefinition.path("target");
        if(!"nativeSuite".equals(sourceTarget.path("type").asText())
                ||!packageId.equals(sourceDefinition.path("packageId").asText())
                ||!retry.sourceRevisionDigest().equals(sourceSpec.revision()))
            throw new JobConflictException("ATT-SERVER-NATIVE-SUITE-RETRY-REVISION-STALE",
                    "The frozen Native Suite source Package revision changed after validation.");
        List<String> expectedDefinitions=new ArrayList<>(definitionIds);expectedDefinitions.sort(String::compareTo);
        List<String> sourceDefinitions=sourceTarget.path("definitionIds").isArray()
                ?JSON.convertValue(sourceTarget.path("definitionIds"),List.class):Collections.emptyList();
        sourceDefinitions.sort(String::compareTo);
        if(!expectedDefinitions.equals(sourceDefinitions))
            throw new IllegalArgumentException("The frozen Native Suite source uses different Definition IDs");
        if(requireLatest&&!retry.sourceJobId().equals(latestEligibleNativeSuiteJobId(principal,packageId,expectedDefinitions)))
            throw new JobConflictException("ATT-SERVER-NATIVE-SUITE-RETRY-SOURCE-STALE",
                    "A newer eligible Native Suite RUN completed after this retry draft was validated. Validate the retry again to use the latest source.");
        byte[] manifestBytes=completedRunManifest(retry.sourceJobId());
        if(manifestBytes==null||manifestBytes.length>8L*1024L*1024L
                ||!retry.sourceManifestSha256().equals(sha256Bytes(manifestBytes)))
            throw new JobConflictException("ATT-SERVER-NATIVE-SUITE-RETRY-SOURCE-CHANGED",
                    "The frozen Native Suite source manifest changed or is no longer available.");
        Object loaded=new Yaml().load(new String(manifestBytes,StandardCharsets.UTF_8));
        if(!(loaded instanceof Map<?,?> manifest)||!(manifest.get("run") instanceof Map<?,?> run)
                ||!(manifest.get("cases") instanceof List<?> cases)
                ||!"COMPLETE".equals(run.get("state"))||!"nativeSuite".equals(run.get("targetType"))
                ||!packageId.equals(run.get("packageId"))||!retry.sourceRunId().equals(run.get("id")))
            throw new IllegalArgumentException("The frozen Native Suite source manifest identity is invalid");
        List<String> manifestDefinitions=run.get("definitionIds") instanceof List<?>
                ?JSON.convertValue(run.get("definitionIds"),List.class):Collections.emptyList();
        if(!expectedDefinitions.equals(manifestDefinitions)
                ||!(run.get("selectedCaseCount") instanceof Number count)
                ||count.intValue()!=retry.sourceSelectedCaseCount()||cases.size()!=retry.sourceSelectedCaseCount())
            throw new IllegalArgumentException("The frozen Native Suite source counts or Definitions changed");
        Object rawSources=run.get("caseSources");
        if(!(rawSources instanceof List<?> sourceCases)||sourceCases.size()!=retry.sourceSelectedCaseCount())
            throw new IllegalArgumentException("The frozen Native Suite source identities changed");
        Map<String,Map<?,?>> sourceCasesById=new LinkedHashMap<>();
        for(Object value:sourceCases) {
            if(!(value instanceof Map<?,?> row)||!(row.get("qualifiedCaseId") instanceof String id)
                    ||sourceCasesById.put(id,row)!=null)
                throw new IllegalArgumentException("The frozen Native Suite source has duplicate or invalid source identities");
        }
        if(sourceCasesById.size()!=retry.sourceSelectedCaseCount())
            throw new IllegalArgumentException("The frozen Native Suite source identities changed");
        List<String> failed=failedExecutedNativeSuiteCaseIds(cases,sourceCasesById);
        if(!failed.equals(retry.failedQualifiedCaseIds()))
            throw new JobConflictException("ATT-SERVER-NATIVE-SUITE-RETRY-SOURCE-CHANGED",
                    "The frozen failed Qualified Case IDs no longer match the source manifest.");
    }
    private String latestEligibleNativeSuiteJobId(String principal,String packageId,List<String> definitionIds) throws Exception {
        List<String> expected=new ArrayList<>(definitionIds);expected.sort(String::compareTo);
        for(Map<String,Object> candidate:store.completedOwnedPackageRuns(principal,packageId)) {
            String jobId=String.valueOf(candidate.get("jobId"));Map<String,String> sourceRecord=store.executionSpec(jobId);
            if(sourceRecord==null||!principal.equals(sourceRecord.get("principal"))||sourceRecord.get("spec")==null)continue;
            JobExecutionSpec sourceSpec;
            try {sourceSpec=JobExecutionSpec.parse(sourceRecord.get("spec"));}
            catch(Exception unreadable) {continue;}
            JsonNode target=sourceSpec.definition().path("target");
            if(!"nativeSuite".equals(target.path("type").asText()))continue;
            List<String> sourceDefinitions=target.path("definitionIds").isArray()
                    ?JSON.convertValue(target.path("definitionIds"),List.class):Collections.emptyList();
            sourceDefinitions.sort(String::compareTo);
            if(expected.equals(sourceDefinitions))return jobId;
        }
        return null;
    }
    private static String sha256Bytes(byte[] bytes) throws Exception {
        byte[] digest=java.security.MessageDigest.getInstance("SHA-256").digest(bytes);StringBuilder result=new StringBuilder(64);
        for(byte value:digest)result.append(String.format(java.util.Locale.ROOT,"%02x",value&255));return result.toString();
    }
    private byte[] archivedCaseRunManifest(String jobId) throws Exception {
        try(ArtifactRead archive=openArtifactArchive(jobId,false)) {
            List<Map<?,?>> manifests=new ArrayList<>();
            Object entries=archive.verified.manifest.get("entries");
            if(entries instanceof List<?> rows)for(Object value:rows)if(value instanceof Map<?,?> row
                    &&row.get("path") instanceof String path&&(path.equals("run.yaml")||path.endsWith("/run.yaml")))manifests.add(row);
            if(manifests.isEmpty())return null;
            if(manifests.size()!=1||!(manifests.get(0).get("size") instanceof Number size)||size.longValue()>8*1024*1024)
                throw new IllegalArgumentException("Previous Case RUN manifest is unavailable or exceeds the selection limit");
            return archive.verified.read(String.valueOf(manifests.get(0).get("path")));
        } catch(ArchiveUnavailableException unavailable) {
            return null;
        }
    }
    private Map<String,Object> runDraftView(RunDraft draft) {
        Map<String,Object> view=new LinkedHashMap<>(draft.preview);
        boolean nativeCase=draft.workerInput.path("nativeCaseDefinitionId").isTextual();
        boolean nativeSuite=draft.workerInput.path("nativeSuiteDefinitionIds").isArray();
        view.put("draftId",draft.id);view.put("schemaVersion",nativeCase||nativeSuite?RunDefinition.NATIVE_CASE_VERSION:RunDefinition.VERSION);view.put("executionType","run");
        view.put("packageId",draft.packageId);view.put("revisionDigest",draft.revision);view.put("expiresAt",draft.expiresAt.toString());
        if(nativeCase) {
            Map<String,Object> target=new LinkedHashMap<>();target.put("type","nativeCase");
            target.put("definitionId",draft.workerInput.path("nativeCaseDefinitionId").asText());
            view.put("target",target);
            view.put("selectedCaseIds",JSON.convertValue(draft.workerInput.path("nativeResolvedCaseIds"),List.class));
        }
        if(nativeSuite) {
            Map<String,Object> target=new LinkedHashMap<>();target.put("type","nativeSuite");
            target.put("definitionIds",JSON.convertValue(draft.workerInput.path("nativeSuiteDefinitionIds"),List.class));
            target.put("selection",Map.of("qualifiedCaseIds",JSON.convertValue(draft.workerInput.path("nativeSuiteQualifiedCaseIds"),List.class)));
            view.put("target",target);
            view.put("selectedCaseIds",JSON.convertValue(draft.workerInput.path("nativeSuiteQualifiedCaseIds"),List.class));
            if(draft.workerInput.path("nativeSuiteRetry").isObject())
                view.put("retryLineage",JSON.convertValue(draft.workerInput.path("nativeSuiteRetry"),Map.class));
        }
        Map<String,Object> options=new LinkedHashMap<>();options.put("debug",draft.workerInput.path("diagnosticMode").asBoolean());
        if(draft.workerInput.path("failFast").isBoolean())options.put("failFast",draft.workerInput.path("failFast").booleanValue());
        if(draft.workerInput.path("runId").isTextual())options.put("runId",draft.workerInput.path("runId").asText());
        view.put("options",options);
        if(draft.liveSourceApproval!=null)view.put("liveSourceApproval",publicLiveSourceApprovalView(
                draft.liveSourceApproval,Boolean.TRUE.equals(draft.preview.get("redacted"))
                        ||draft.resourceDebugDraft!=null&&draft.resourceDebugDraft.containsSensitiveValues));
        return view;
    }
    private RunDraft runDraft(String id,String principal,String packageId) {
        synchronized(draftLock) {
            expireDrafts();RunDraft draft=runDrafts.get(id);
            if(draft==null||!draft.principal.equals(principal)||!draft.packageId.equals(packageId))throw new NotFoundException();
            return draft;
        }
    }
    Map<String,Object> getRunDraft(String id,String principal) {
        RunDraft draft=runDrafts.get(id);if(draft==null)throw new NotFoundException();
        return runDraftView(runDraft(id,principal,draft.packageId));
    }
    /** Capture-only fixture. The ordinary legacy admission path never inserts this candidate. */
    private WorkerRequest recordCaseOwnership(String id,String principal,ManagedCaseInput input,
            JobSourceClosureStore.StagedSourceTrees staged) throws Exception {
        var approval=input.approval();
        if(!approval.principal().equals(principal)||!liveReplayBuildIdentityAvailable()
                ||!ServerBuildInfo.GIT_COMMIT.matches("[a-f0-9]{40}"))
            throw new JobConflictException("ATT-SOURCE-IDENTITY-UNAVAILABLE",
                    "Managed Case ownership requires a verified principal, build and Worker schema.");
        var definition=input.spec().definition();
        var fields=RunDefinition.parseRetained(definition).workerInput.deepCopy();
        fields.remove("packageId");
        var request=JSON.treeToValue(fields,WorkerRequest.class);
        request.command="run";request.jobId=id;
        Path jobOutput=config.dataDir.resolve("jobs").resolve(id).resolve("output");
        Files.createDirectories(jobOutput);
        request.outputDirectory=jobOutput.toRealPath().toString();
        Job job=new Job(id,"run",approval.packageId(),principal,request,
                new JobEvents(config.dataDir.resolve("jobs").resolve(id).resolve("events.jsonl"),config.maxEventsPerJob));
        job.executionSpec=input.spec().json();
        job.targetIdentity=JobListIdentity.from(definition);
        Set<String> requestMismatches=ApprovedExecutionRequest.mismatchedFields(job,approval);
        if(!requestMismatches.isEmpty()) {
            logSubmissionFailure(job.id,"managed-source.approved-request",
                    new IllegalArgumentException("Validated Worker request differs in fields: "+requestMismatches));
            throw new StaleDraftException();
        }
        String summary=JSON.writeValueAsString(Map.of("command","run","packageId",approval.packageId(),
                "environment",approval.environment(),"targetIdentity",job.targetIdentity));
        var candidate=managedSources.promoteForAdmission(id,staged,approval,input.context(),clock);
        try {
            if(!input.plans().sha256().equals(candidate.filePlansSha256())
                    ||input.plans().size()!=candidate.filePlansSize()) {
                managedSources.quarantine(candidate);
                throw new StaleDraftException();
            }
            return recordCaseOwnership(job,input,candidate,summary,JobListIdentity.searchTargets(definition));
        } finally {
            managedSources.endAdmission(candidate);
        }
    }

    /** Records ownership for the exact Job that will be admitted to the ordinary worker queue. */
    private WorkerRequest recordCaseOwnership(Job job,ManagedCaseInput input,
            ManagedSourcePromotionStore.FinalizedCandidate candidate,String summary,
            Set<Map<String,String>> targets) throws Exception {
        var approval=input.approval();
        if(!approval.principal().equals(job.principal)||!approval.packageId().equals(job.packageId)
                ||!"run".equals(job.command)||!"manual".equals(job.submissionSource)
                ||job.scheduleOccurrenceId!=null||job.rerunOfJobId!=null
                ||!liveReplayBuildIdentityAvailable()||!ServerBuildInfo.GIT_COMMIT.matches("[a-f0-9]{40}"))
            throw new JobConflictException("ATT-SOURCE-IDENTITY-UNAVAILABLE",
                    "Managed Case ownership requires a verified principal, build and Worker schema.");
        if(!input.plans().sha256().equals(candidate.filePlansSha256())
                ||input.plans().size()!=candidate.filePlansSize()) {
            managedSources.quarantine(candidate);
            throw new StaleDraftException();
        }
        Set<String> requestMismatches=ApprovedExecutionRequest.mismatchedFields(job,approval);
        if(!requestMismatches.isEmpty()) {
            logSubmissionFailure(job.id,"managed-source.approved-request",
                    new IllegalArgumentException("Validated Worker request differs in fields: "+requestMismatches));
            throw new StaleDraftException();
        }
        var binding=new JobSourceSnapshotOwnership.Binding(job.id,new JobSourceSnapshotOwnership.FinalizedManagedSource(
                candidate.handle(),candidate.sourceDigest(),candidate.filePlansSha256(),candidate.filePlansSize()));
        var port=new ManagedSourceOwnershipPort(managedSources,candidate,approval,input.context(),store,job,summary,clock,
                false,()->managedCaseSubmitProbe.reached("after-h2-commit-before-ack",job.id));
        var intent=JobStore.prepareSourceOwnershipAdmission(job,summary);
        var result=JobSourceOwnershipHandoffCoordinator.recordOwnership(port,store,binding,job,summary,targets);
        if(result.outcome()!=JobSourceOwnershipHandoffCoordinator.Outcome.ACKNOWLEDGED) {
            var readback=store.sourceOwnershipForAdmissionIntent(job.id,intent.digest());
            if(readback.state()==JobSourceSnapshotOwnership.LookupState.BOUND
                    &&binding.equals(readback.binding()))
                result=JobSourceOwnershipHandoffCoordinator.recordOwnership(port,store,binding,job,summary,targets);
        }
        if(result.outcome()!=JobSourceOwnershipHandoffCoordinator.Outcome.ACKNOWLEDGED)
            throw new java.io.IOException("Case source ownership was not acknowledged");
        managedCaseSubmitProbe.reached("before-worker-envelope",job.id);
        return port.ownedCaseRunRequest();
    }

    record ManagedCaseInput(ResolvedLiveSourceContext context,
                            LiveSourceIdentity.ValidatedExecutionIdentity approval,JobExecutionSpec spec,
                            CasePlans plans) { }

    record CasePlans(String sha256,int size) {
        static CasePlans from(byte[] payload) throws Exception {
            if(payload==null||payload.length==0||payload.length>ManagedSourcePromotionStore.MAX_FILE_PLANS_BYTES)
                throw new StaleDraftException();
            return new CasePlans(java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256").digest(payload)),payload.length);
        }
    }

    /** Read-only preflight. Only a server-retained Validate draft supplies the approval.
     * Staging must still verify the captured bytes, and dispatch remains fenced. */
    ManagedCaseInput managedCaseInput(String draftId,String principal,String packageId) throws Exception {
        requireReplayConfirmation(draftId,principal);
        RunDraft draft=runDraft(draftId,principal,packageId);
        synchronized(draft) {
            return verifiedCaseInput(draft,principal,packageId);
        }
    }

    private ManagedCaseInput verifiedCaseInput(RunDraft draft,String principal,String packageId) throws Exception {
        if(runDrafts.get(draft.id)!=draft || draft.resourceDebugDraft!=null
                || !draft.workerInput.path("caseIds").isArray()
                || draft.workerInput.path("diagnosticMode").asBoolean(false))
            throw new StaleDraftException();
        var approval=identityFromApproval(draft.liveSourceApproval);
        if(approval==null || !principal.equals(approval.principal())
                || !draft.expiresAt.equals(approval.expiresAt())
                || !approval.executionFingerprint().equals(LiveSourceIdentity.executionFingerprint(approval)))
            throw new StaleDraftException();
        var spec=capturePrevalidatedExecutionSpec("run",draft.workerInput,null);
        if(spec==null || !draft.revision.equals(spec.revision())
                || !approval.definitionDigest().equals(LiveSourceIdentity.definitionDigest(spec.definition())))
            throw new StaleDraftException();
        var context=resolveLiveSourceContext(packageId,approval.environment());
        validateLiveSourceContext(context);
        LiveSourceIdentity.verifyContextBinding(approval,context);
        LiveSourceIdentity.requireNotExpired(approval,clock.instant());
        if(!(draft.liveSourceApproval.get("casePlans") instanceof CasePlans plans)
                || !approval.sourceDigest().equals(LiveSourceIdentity.sourceDigest(context,
                        approval.packageLogicalPaths(),approval.configLogicalPaths())))
            throw new StaleDraftException();
        return new ManagedCaseInput(context,approval,spec,plans);
    }

    Map<String,Object> submitRunDraft(JsonNode body,String principal,String persistedPrincipal) throws Exception {
        return submitRunDraft(body,principal,persistedPrincipal,null);
    }
    Map<String,Object> submitRunDraft(JsonNode body,String principal,String persistedPrincipal,String requestId) throws Exception {
        requireOnlyFields(body,"packageId","draftId","principal");
        String draftId=required(body,"draftId");requireReplayConfirmation(draftId,principal);
        RunDraft draft=runDraft(draftId,principal,required(body,"packageId"));
        synchronized(draft) {
            if(runDrafts.get(draft.id)!=draft)throw new NotFoundException();
            // Reuse only the Server-retained approval for an explicitly allowlisted manual
            // Case RUN. The submit path stages that exact validated closure, records durable
            // H2 ownership before queueing, and still requires the supported Linux isolation
            // probe and verified terminal cleanup. All other RUNs keep their established
            // source path; request fields alone cannot authorize managed dispatch.
            ManagedCaseInput validated;
            try {
                validated=(beforeValidatedCaseIsolation!=null
                        ||config.managedSourceDispatch.allows(draft.packageId))
                        && draft.liveSourceApproval!=null
                        && "validated".equals(draft.liveSourceApproval.get("status"))
                        && draft.workerInput.path("caseIds").isArray()
                        && !draft.workerInput.path("diagnosticMode").asBoolean(false)
                        ?verifiedCaseInput(draft,principal,draft.packageId):null;
            } catch(StaleDraftException stale) {
                runDrafts.remove(draft.id,draft);
                registryBoundDrafts.remove(draft.id);
                throw stale;
            }
            JobExecutionSpec retained=validated!=null?validated.spec()
                    :draft.resourceDebugDraft!=null&&draft.resourceDebugDraft.containsSensitiveValues
                    ?null:capturePrevalidatedExecutionSpec("run",draft.workerInput,null);
            ObjectNode internal=((ObjectNode)draft.workerInput).deepCopy();internal.put("expectedRevisionDigest",draft.revision);bindRegistryDraftForAdmission(internal,draft.id);
            try {
                String retrySourceJobId=internal.path("nativeSuiteRetry").path("sourceJobId").asText(null);
                Map<String,Object> accepted=submit("run",internal,persistedPrincipal,true,null,false,retrySourceJobId,
                        null,retained,false,null,requestId,validated,draft.liveSourceApproval);
                runDrafts.remove(draft.id,draft);
                registryBoundDrafts.remove(draft.id);
                return accepted;
            } catch(StaleCursorException|NotFoundException stale) {
                runDrafts.remove(draft.id,draft);registryBoundDrafts.remove(draft.id);throw new StaleDraftException();
            }
        }
    }
    Map<String,Object> getDraft(String id,String principal) {
        if(id!=null&&id.matches("R[0-9A-F]{32}"))return getRunDraft(id,principal);
        if(DRAFT_ID.matcher(id==null?"":id).matches())return getDebugDraft(id,principal);
        if(QUICK_LOAD_DRAFT_ID.matcher(id==null?"":id).matches())return getQuickLoadDraft(id,principal);
        if(ADVANCED_LOAD_DRAFT_ID.matcher(id==null?"":id).matches())return getAdvancedLoadDraft(id,principal);
        if(CATALOG_LOAD_DRAFT_ID.matcher(id==null?"":id).matches())return getCatalogLoadDraft(id,principal);
        throw new NotFoundException();
    }
    Map<String,Object> submitDebugDraft(JsonNode body,String principal) throws Exception {
        return submitDebugDraft(body,principal,principal,null);
    }
    Map<String,Object> submitDebugDraft(JsonNode body,String principal,String persistedPrincipal) throws Exception {
        return submitDebugDraft(body,principal,persistedPrincipal,null);
    }
    Map<String,Object> submitDebugDraft(JsonNode body,String principal,String persistedPrincipal,String requestId) throws Exception {
        if(principal==null||principal.isBlank())throw new IllegalArgumentException("A server-resolved request identity is required");
        requireObject(body,"A JSON object is required");requireOnlyFields(body,"packageId","draftId","principal");
        String packageId=required(body,"packageId"),draftId=required(body,"draftId");
        DebugDraft draft;
        synchronized(draftLock) {
            expireDrafts();draft=debugDrafts.get(draftId);
            if(draft==null||!draft.principal.equals(principal)||!draft.packageId.equals(packageId))throw new NotFoundException();
            synchronized(draft){if(draft.submitting)throw new IllegalArgumentException("Draft submission is already in progress");draft.submitting=true;}
        }
        boolean submitted=false;
        try {
            requireLiveDraft(draft);
            com.fasterxml.jackson.databind.node.ObjectNode internal=JSON.createObjectNode();
            internal.set("configurationProvenance",JSON.valueToTree(retainedConfiguration(draft.preview)));
            internal.put("packageId",draft.packageId);if(draft.environment!=null)internal.put("environment",draft.environment);
            internal.set("target",JSON.valueToTree(Map.of("type",draft.targetType,"id",draft.targetId)));
            internal.set("inlineDebugInput",JSON.valueToTree(draft.input));
            internal.put("expectedRevisionDigest",draft.revisionDigest);internal.put("draftResourceId",draft.resourceId);
            applyInspectionPolicy(internal,draft.packageId);
            requireLiveDraft(draft);
            bindRegistryDraftForAdmission(internal,draft.id);
            JobExecutionSpec retained=draft.containsSensitiveValues?null:capturePrevalidatedExecutionSpec("debug",internal,null);
            Map<String,Object> accepted=submit("debug",internal,persistedPrincipal,true,null,false,null,null,
                    retained,false,null,requestId,null,draft.liveSourceApproval);
            debugDrafts.remove(draft.id,draft);registryBoundDrafts.remove(draft.id);submitted=true;return accepted;
        } catch(StaleDraftException stale) {
            debugDrafts.remove(draft.id,draft);throw stale;
        } catch(StaleCursorException|NotFoundException stale) {
            debugDrafts.remove(draft.id,draft);throw new StaleDraftException();
        } finally {
            if(!submitted)synchronized(draft){draft.submitting=false;}
        }
    }
    Map<String,Object> submitQuickLoadDraft(JsonNode body,String principal) throws Exception {
        return submitQuickLoadDraft(body,principal,principal,null);
    }
    Map<String,Object> submitQuickLoadDraft(JsonNode body,String principal,String persistedPrincipal) throws Exception {
        return submitQuickLoadDraft(body,principal,persistedPrincipal,null);
    }
    Map<String,Object> submitQuickLoadDraft(JsonNode body,String principal,String persistedPrincipal,String requestId) throws Exception {
        if(principal==null||principal.isBlank())throw new IllegalArgumentException("A server-resolved request identity is required");
        requireInlineLoadEnabled();
        requireObject(body,"A JSON object is required");requireOnlyFields(body,"packageId","draftId","principal");
        String packageId=required(body,"packageId"),draftId=required(body,"draftId");
        QuickLoadDraft draft;
        synchronized(draftLock) {
            expireDrafts();draft=quickLoadDrafts.get(draftId);
            if(draft==null||!draft.principal.equals(principal)||!draft.packageId.equals(packageId))throw new NotFoundException();
            synchronized(draft){if(draft.submitting)throw new IllegalArgumentException("Quick Load draft submission is already in progress");draft.submitting=true;}
        }
        boolean submitted=false;
        try {
            requireLiveDraft(draft.expiresAt);
            com.fasterxml.jackson.databind.node.ObjectNode internal=JSON.createObjectNode();
            internal.set("configurationProvenance",JSON.valueToTree(retainedConfiguration(draft.preview)));
            internal.put("packageId",draft.packageId);if(draft.environment!=null)internal.put("environment",draft.environment);
            internal.set("target",JSON.valueToTree(Map.of("type",draft.targetType,"id",draft.targetId)));
            internal.put("loadModel",draft.model);internal.set("inlineLoadScenario",JSON.valueToTree(draft.scenario));
            internal.put("expectedRevisionDigest",draft.revisionDigest);internal.put("draftResourceId",draft.resourceId);
            applyInspectionPolicy(internal,draft.packageId);
            requireLiveDraft(draft.expiresAt);
            bindRegistryDraftForAdmission(internal,draft.id);
            JobExecutionSpec retained=draft.containsSensitiveValues?null:capturePrevalidatedExecutionSpec("load",internal,null);
            Map<String,Object> accepted=submit("load",internal,persistedPrincipal,true,null,false,null,null,
                    retained,false,null,requestId,null,draft.liveSourceApproval);
            quickLoadDrafts.remove(draft.id,draft);registryBoundDrafts.remove(draft.id);submitted=true;return accepted;
        } catch(StaleDraftException stale) {
            quickLoadDrafts.remove(draft.id,draft);throw stale;
        } catch(StaleCursorException|NotFoundException stale) {
            quickLoadDrafts.remove(draft.id,draft);throw new StaleDraftException();
        } finally {
            if(!submitted)synchronized(draft){draft.submitting=false;}
        }
    }
    Map<String,Object> submitAdvancedLoadDraft(JsonNode body,String principal) throws Exception {
        return submitAdvancedLoadDraft(body,principal,principal,null);
    }
    Map<String,Object> submitAdvancedLoadDraft(JsonNode body,String principal,String persistedPrincipal) throws Exception {
        return submitAdvancedLoadDraft(body,principal,persistedPrincipal,null);
    }
    Map<String,Object> submitAdvancedLoadDraft(JsonNode body,String principal,String persistedPrincipal,String requestId) throws Exception {
        if(principal==null||principal.isBlank())throw new IllegalArgumentException("A server-resolved request identity is required");
        requireInlineLoadEnabled();
        requireObject(body,"A JSON object is required");requireOnlyFields(body,"packageId","draftId","principal");
        String packageId=required(body,"packageId"),draftId=required(body,"draftId");
        AdvancedLoadDraftState draft;
        synchronized(draftLock) {
            expireDrafts();draft=advancedLoadDrafts.get(draftId);
            if(draft==null||!draft.principal.equals(principal)||!draft.packageId.equals(packageId))throw new NotFoundException();
            synchronized(draft){if(draft.submitting)throw new IllegalArgumentException("Draft submission is already in progress");draft.submitting=true;}
        }
        boolean submitted=false;
        try {
            requireLiveDraft(draft.expiresAt);
            com.fasterxml.jackson.databind.node.ObjectNode internal=JSON.createObjectNode();
            internal.set("configurationProvenance",JSON.valueToTree(retainedConfiguration(draft.preview)));
            internal.put("packageId",draft.packageId);if(draft.environment!=null)internal.put("environment",draft.environment);
            internal.put("loadModel",draft.model);internal.set("inlineLoadScenario",JSON.valueToTree(draft.scenario));
            if(draft.sutMetricsSnapshot!=null)internal.set("sutMetricsSnapshot",JSON.valueToTree(draft.sutMetricsSnapshot));
            internal.put("expectedRevisionDigest",draft.revisionDigest);
            applyInspectionPolicy(internal,draft.packageId);
            requireLiveDraft(draft.expiresAt);
            bindRegistryDraftForAdmission(internal,draft.id);
            JobExecutionSpec retained=draft.containsSensitiveValues?null:capturePrevalidatedExecutionSpec("load",internal,null);
            Map<String,Object> accepted;
            if(draft.savedScenarioId==null)accepted=submit("load",internal,persistedPrincipal,true,null,false,null,null,
                    retained,false,null,requestId,null,draft.liveSourceApproval);
            else {
                requireLocalOperator(principal);
                if(!draft.savedScenarioOwner.equals(savedScenarioOwner(principal)))throw new NotFoundException();
                accepted=store.withSavedRevision(draft.savedScenarioId,draft.savedScenarioOwner,draft.savedScenarioRevision,draft.packageId,()->{
                    requireLiveDraft(draft.expiresAt);
                    return submit("load",internal,persistedPrincipal,true,null,false,null,null,retained,false,null,
                            requestId,null,draft.liveSourceApproval);
                });
            }
            advancedLoadDrafts.remove(draft.id,draft);registryBoundDrafts.remove(draft.id);submitted=true;return accepted;
        } catch(StaleDraftException stale) {
            advancedLoadDrafts.remove(draft.id,draft);throw stale;
        } catch(StaleCursorException|NotFoundException stale) {
            advancedLoadDrafts.remove(draft.id,draft);throw new StaleDraftException();
        } finally {
            if(!submitted)synchronized(draft){draft.submitting=false;}
        }
    }
    Map<String,Object> submitLoadDraft(JsonNode body,String principal) throws Exception {
        return submitLoadDraft(body,principal,principal,null);
    }
    Map<String,Object> submitLoadDraft(JsonNode body,String principal,String persistedPrincipal) throws Exception {
        return submitLoadDraft(body,principal,persistedPrincipal,null);
    }
    Map<String,Object> submitLoadDraft(JsonNode body,String principal,String persistedPrincipal,String requestId) throws Exception {
        requireObject(body,"A JSON object is required");
        String draftId=required(body,"draftId");
        requireReplayConfirmation(draftId,principal);
        if(QUICK_LOAD_DRAFT_ID.matcher(draftId).matches())return submitQuickLoadDraft(body,principal,persistedPrincipal,requestId);
        if(ADVANCED_LOAD_DRAFT_ID.matcher(draftId).matches())return submitAdvancedLoadDraft(body,principal,persistedPrincipal,requestId);
        throw new NotFoundException();
    }
    private void requireReplayConfirmation(String draftId,String principal) {
        synchronized(replayLock) {
            for(ReplayReview review:replayReviews.values())if(review.draftId.equals(draftId)&&review.principal.equals(principal))
                throw new JobConflictException("ATT-SERVER-REPLAY-CONFIRMATION-REQUIRED","Job-based editor drafts must be submitted through their source Job confirmation intent.");
        }
    }
    private void verifyPackageRevision(String packageId,String environment,String revision) throws Exception {
        Path root=packageRoot(packageId);if(root==null)throw new NotFoundException();validatePackageRoot(root);
        WorkerRequest request=inspectionRequest(packageId,root,environment);request.inspectionAction="revision";request.setExpectedExecutionRevisionDigest(revision);
        executeInspection(root,request);
    }

    private SutMetricsService.BusinessCallContext businessCallContext(String packageId,Path root,String environment,
                                                                       String packageRevision,List<SutMetricsService.WorkloadSubject> workloadSubjects,
                                                                       Map<String,Object> observability) throws Exception {
        return businessCallContext(packageId,root,environment,packageRevision,workloadSubjects,observability,null);
    }
    private SutMetricsService.BusinessCallContext businessCallContext(String packageId,Path root,String environment,
                                                                       String packageRevision,List<SutMetricsService.WorkloadSubject> workloadSubjects,
                                                                       Map<String,Object> observability,
                                                                       JobSourceClosureStore.SourceSnapshot acceptedSnapshot) throws Exception {
        if(acceptedSnapshot==null)validatePackageRoot(root);
        else validateAcceptedPackageSnapshot(packageId,root,acceptedSnapshot);
        String pinnedRevision=packageRevision;
        if(pinnedRevision==null||pinnedRevision.isBlank()) {
            WorkerRequest revisionRequest=inspectionRequest(packageId,root,environment);
            revisionRequest.inspectionAction="revision";
            Object current=executeInspection(root,revisionRequest).get("revisionDigest");
            if(!(current instanceof String digest)||!digest.matches("[a-f0-9]{64}"))
                throw new IllegalStateException("The selected Package revision could not be pinned for business metrics.");
            pinnedRevision=(String)current;
        }
        String pinnedRuntimeRevision=runtimeConfigRevision(environment);
        Path runtimeRoot=centralSourceRoot();
        Path runtimePath=runtimeRoot.resolve("config/config.yaml");
        att.config.FrameworkConfigLoader loader=new att.config.FrameworkConfigLoader();
        boolean requiresBusinessCalls=sutMetrics.scenarioRequiresBusinessCallContext(observability,root);
        att.config.FrameworkConfig frameworkConfig=requiresBusinessCalls
                ?loader.load(runtimePath,runtimeRoot,root,environment)
                :loader.loadDiscovery(runtimePath,runtimeRoot,root,environment);
        if(requiresBusinessCalls)frameworkConfig.requireExecutionConfig();
        if(!pinnedRuntimeRevision.equals(runtimeConfigRevision(environment)))
            throw new IllegalStateException("The shared Runtime Config changed while business metrics were being admitted.");
        return new SutMetricsService.BusinessCallContext(packageId,root,runtimePath,
                runtimeRoot,environment,pinnedRevision,
                pinnedRuntimeRevision,workloadSubjects==null?Set.of():workloadSubjects.stream()
                        .map(SutMetricsService.WorkloadSubject::workloadId).collect(java.util.stream.Collectors.toUnmodifiableSet()),
                workloadSubjects==null?List.of():List.copyOf(workloadSubjects),frameworkConfig);
    }

    private static void validateAcceptedPackageSnapshot(String packageId,Path root,
                                                         JobSourceClosureStore.SourceSnapshot snapshot) throws Exception {
        var revision=snapshot==null||snapshot.revisions==null?null:snapshot.revisions.packageSourceRevision;
        Path canonical=root==null?null:root.toRealPath();
        if(root==null||snapshot==null||!root.equals(snapshot.packageRoot)||!root.equals(canonical)
                ||revision==null||revision.kind!=RevisionKind.PACKAGE_SOURCE||!packageId.equals(revision.scopeId)
                ||Files.isSymbolicLink(root)||!Files.isDirectory(root,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                ||!Files.isReadable(root)||!Files.isExecutable(root)||!ServerConfig.hasReadSearchPermissionBits(root))
            throw new IllegalArgumentException("Accepted Package source snapshot is unavailable or invalid");
    }

    private String runtimeConfigRevision(String environment) throws Exception {
        Path runtimeRoot=centralSourceRoot();
        Path runtimePath=runtimeRoot.resolve("config/config.yaml");
        String source=Files.readString(runtimePath,StandardCharsets.UTF_8);
        att.config.FrameworkConfigLoader loader=new att.config.FrameworkConfigLoader();
        att.config.FrameworkConfigLoader.SutMetricsRuntimeConfiguration snapshot=loader
                .loadSutMetricsRuntimeConfiguration(runtimePath,runtimeRoot,source);
        String revision=snapshot.effectiveRevision(environment);
        if(revision==null)throw new IllegalStateException("The selected Environment is not declared by the shared Runtime Config.");
        return revision;
    }

    private SutMetricsService.BusinessCallSession openBusinessCallSession(String jobId,Map<String,Object> snapshot) throws Exception {
        Map<String,Object> execution=snapshot.get("execution") instanceof Map<?,?>?JSON.convertValue(snapshot.get("execution"),Map.class):Map.of();
        String packageId=execution.get("packageId") instanceof String?(String)execution.get("packageId"):null;
        String environment=execution.get("environment") instanceof String?(String)execution.get("environment"):null;
        String packageRevision=execution.get("packageRevision") instanceof String?(String)execution.get("packageRevision"):null;
        String runtimeRevision=execution.get("runtimeConfigRevision") instanceof String?(String)execution.get("runtimeConfigRevision"):null;
        if(packageId==null||environment==null||packageRevision==null||runtimeRevision==null)
            throw new IllegalStateException("The immutable business-metric execution snapshot is incomplete.");
        Path root=packageRoot(packageId);if(root==null)throw new IllegalStateException("The pinned Package is unavailable for business metrics.");
        validatePackageRoot(root);
        if(!runtimeRevision.equals(runtimeConfigRevision(environment)))
            throw new IllegalStateException("The shared Runtime Config changed after LOAD admission; business metrics were not executed.");
        verifyPackageRevision(packageId,environment,packageRevision);
        Path runtimeRoot=centralSourceRoot();
        Path runtimePath=runtimeRoot.resolve("config/config.yaml");
        att.config.FrameworkConfig frameworkConfig=new att.config.FrameworkConfigLoader().load(runtimePath,
                runtimeRoot,root,environment);
        frameworkConfig.requireExecutionConfig();
        if(!runtimeRevision.equals(runtimeConfigRevision(environment)))
            throw new IllegalStateException("The shared Runtime Config changed while business metric execution was being prepared.");
        att.exec.DbHelperExecutor dbHelpers=new att.exec.DbHelperExecutor(root,frameworkConfig);
        att.exec.ToolInvoker tools=new att.exec.ToolInvoker(root,frameworkConfig);
        att.template.UnifiedTemplateEngine engine=new att.template.UnifiedTemplateEngine(tools,dbHelpers);
        Path jobDirectory=config.dataDir.resolve("jobs").resolve(jobId).toAbsolutePath().normalize();
        Path outputDirectory=jobDirectory.resolve("sut-metrics");
        att.core.TestCase testCase=new att.core.TestCase(1,"","SUT_METRICS","SUT_METRICS","METRIC",List.of(),
                Map.of(),Map.of(),null);
        att.core.CaseExecutionLog log=att.core.CaseExecutionLog.discarding(outputDirectory.resolve("business-call.log"));
        log.setProjectRoot(root);
        att.core.CaseRuntimeContext context=new att.core.CaseRuntimeContext(testCase,outputDirectory,jobId,jobDirectory,
                log.path(),"load");
        context.setProject(root);
        context.setCommandWorkingDirectory(root);
        return new SutMetricsService.BusinessCallSession() {
            @Override public Object execute(Map<String,Object> query,Instant executionStartedAt,Instant executionFinishedAt,
                                            Instant steadyStart,Instant steadyEnd,Instant callStartedAt) throws Exception {
                String sampling=String.valueOf(query.get("sampling"));
                Map<String,Object> values=new LinkedHashMap<>();
                values.put("MODE",sampling);values.put("EXECUTION_STARTED_AT",executionStartedAt.toString());
                values.put("EXECUTION_FINISHED_AT",executionFinishedAt.toString());
                values.put("CALL_STARTED_AT",callStartedAt.toString());
                values.put("WORKLOAD_ID",query.containsKey("callWorkloadId")?query.get("callWorkloadId"):query.get("workloadId"));
                if("windowQuery".equals(sampling)) {
                    if(steadyStart==null||steadyEnd==null||!steadyEnd.isAfter(steadyStart))
                        throw new IllegalStateException("The actual STEADY interval is unavailable for a windowQuery business metric.");
                    values.put("WINDOW_START",steadyStart.toString());values.put("WINDOW_END",steadyEnd.toString());
                    values.put("STEADY_START",steadyStart.toString());values.put("STEADY_END",steadyEnd.toString());
                }
                context.setObservation(values);
                boolean began=false;
                try {
                    dbHelpers.beginCase();began=true;
                    att.exec.ToolInvocationResult invocation;
                    try {
                        invocation=engine.executeToolAttempt(String.valueOf(query.get("call")),context,log,
                                "SUT_METRIC_"+String.valueOf(query.get("metricId")),null,"",false,true);
                    } catch (att.exec.ToolExecutionException failure) {
                        if (businessMetricNativeTimeout(failure))
                            throw new SutMetricsService.BusinessCallNativeTimeoutException();
                        throw failure;
                    }
                    if(!businessMetricInvocationSucceeded(invocation)) {
                        if (businessMetricInvocationTimedOut(invocation))
                            throw new SutMetricsService.BusinessCallNativeTimeoutException();
                        throw new IllegalStateException("The configured Package Tool reported a failed business metric call.");
                    }
                    Object result=invocation.output();
                    List<att.core.ValidationResult> finalized=dbHelpers.finishCase(context,log);began=false;
                    if(finalized.stream().anyMatch(item->item.status()==att.core.ResultStatus.ERROR))
                        throw new IllegalStateException("DBHelper transaction finalization failed for the business metric call.");
                    return result;
                } catch(Exception failure) {
                    if(began)dbHelpers.abortCase();
                    throw failure;
                }
            }
            @Override public void close() throws Exception {
                try { dbHelpers.closeAll();dbHelpers.close(); }
                finally { log.close(); }
            }
            @Override public void cancel() throws Exception {
                dbHelpers.closeAll();
            }
        };
    }

    static boolean businessMetricInvocationSucceeded(att.exec.ToolInvocationResult result) {
        if (result == null || !result.executionSuccess()) return false;
        Map<String, Object> details = result.invocation();
        if (details == null) return true;
        Object status = details.get("status");
        if ("ERROR".equalsIgnoreCase(String.valueOf(status)) || "TIMEOUT".equalsIgnoreCase(String.valueOf(status))) return false;
        Object exitCode = details.get("exitCode");
        return !(exitCode instanceof Number) || ((Number) exitCode).intValue() == 0;
    }

    static boolean businessMetricNativeTimeout(Exception failure) {
        return failure instanceof att.exec.ToolExecutionException toolFailure
                && "TIMEOUT".equalsIgnoreCase(toolFailure.category());
    }

    static boolean businessMetricInvocationTimedOut(att.exec.ToolInvocationResult result) {
        if (result == null) return false;
        Map<String, Object> invocation = result.invocation();
        if (invocation != null) {
            if (businessMetricTimeoutCode(invocation.get("status"))) return true;
            int[] budget = {256};
            if (hasBusinessMetricTimeoutEvidence(invocation.get("DB"), 0, budget)
                    || hasBusinessMetricTimeoutEvidence(invocation.get("TOOL"), 0, budget)) return true;
        }
        Object output = result.output();
        if (output instanceof Map<?, ?> outputMap)
            return hasBusinessMetricTimeoutEvidence(outputMap.get("error"), 0, new int[]{64});
        return false;
    }

    private static boolean hasBusinessMetricTimeoutEvidence(Object value, int depth, int[] remaining) {
        if (value == null || depth > 10 || remaining[0]-- <= 0) return false;
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                Object child = entry.getValue();
                if (("type".equalsIgnoreCase(key) || "status".equalsIgnoreCase(key)
                        || "category".equalsIgnoreCase(key)) && businessMetricTimeoutCode(child)) return true;
                if (!"input".equalsIgnoreCase(key) && !"parameters".equalsIgnoreCase(key)
                        && !"sql".equalsIgnoreCase(key) && !"message".equalsIgnoreCase(key)
                        && hasBusinessMetricTimeoutEvidence(child, depth + 1, remaining)) return true;
            }
        } else if (value instanceof Iterable<?> values) {
            for (Object child : values)
                if (hasBusinessMetricTimeoutEvidence(child, depth + 1, remaining)) return true;
        }
        return false;
    }

    private static boolean businessMetricTimeoutCode(Object value) {
        if (!(value instanceof String code)) return false;
        String normalized = code.toUpperCase(java.util.Locale.ROOT);
        return "TIMEOUT".equals(normalized) || normalized.endsWith("_TIMEOUT");
    }

    private static Set<String> workloadIds(Map<String,Object> scenario) {
        Set<String> ids=new java.util.LinkedHashSet<>();
        Object raw=scenario==null?null:scenario.get("workloads");
        if(raw instanceof List<?> rows) for(Object row:rows) if(row instanceof Map<?,?> map&&map.get("id") instanceof String id)ids.add(id);
        if(ids.isEmpty())ids.add("default");
        return Set.copyOf(ids);
    }

    private static List<SutMetricsService.WorkloadSubject> workloadSubjects(Map<String,Object> scenario) {
        List<SutMetricsService.WorkloadSubject> subjects=new ArrayList<>();
        Object raw=scenario==null?null:scenario.get("workloads");
        if(raw instanceof List<?> rows) for(Object row:rows) {
            if(!(row instanceof Map<?,?> workload)||!(workload.get("id") instanceof String workloadId))continue;
            Object rawMix=workload.get("mix");
            if(rawMix instanceof List<?> mix&&!mix.isEmpty()) {
                for(Object rawEntry:mix) if(rawEntry instanceof Map<?,?> entry&&entry.get("id") instanceof String mixId) {
                    Map<?,?> target=entry.get("target") instanceof Map<?,?> map?map:Map.of();
                    subjects.add(new SutMetricsService.WorkloadSubject(workloadId,mixId,
                            target.get("type") instanceof String type?type:null,
                            target.get("id") instanceof String targetId?targetId:null,true));
                }
            } else {
                Map<?,?> target=workload.get("target") instanceof Map<?,?> map?map:Map.of();
                subjects.add(new SutMetricsService.WorkloadSubject(workloadId,null,
                        target.get("type") instanceof String type?type:null,
                        target.get("id") instanceof String targetId?targetId:null,false));
            }
        }
        if(subjects.isEmpty()) {
            Map<?,?> target=scenario!=null&&scenario.get("target") instanceof Map<?,?> map?map:Map.of();
            subjects.add(new SutMetricsService.WorkloadSubject("default",null,
                    target.get("type") instanceof String type?type:null,
                    target.get("id") instanceof String targetId?targetId:null,false));
        }
        return List.copyOf(subjects);
    }

    private void requireLiveDraft(DebugDraft draft) {
        if(!draft.expiresAt.isAfter(clock.instant()))throw new StaleDraftException();
    }
    private void requireLiveDraft(Instant expiresAt) {
        if(!expiresAt.isAfter(clock.instant()))throw new StaleDraftException();
    }
    WorkerRequest inspectionRequest(String packageId,Path root,String environment) throws Exception {
        return inspectionRequest(packageId,root,environment,workerConfigPath());
    }
    private WorkerRequest inspectionRequest(String packageId,Path root,String environment,Path pinnedWorkerConfig) throws Exception {
        WorkerRequest request=new WorkerRequest();request.protocolVersion="att-worker/v1";request.jobId="I"+UUID.randomUUID().toString().replace("-","");request.command="inspect";
        request.requestId=request.jobId;
        request.packageRoot=root.toString();request.config=pinnedWorkerConfig.toString();request.environment=environment;request.registeredPackageId=packageId;
        request.inspectionSourceRole=inspectionSourceRole(packageId,root);
        if(packageId!=null&&!packageId.isBlank())request.packageRegistryRevision=packageRegistry.snapshot().revision;
        request.maxResponseBytes=config.inspection.maxResponseBytes;request.maxSourceBytes=config.inspection.maxSourceBytes;
        request.safeTextSources=config.inspection.safeTextSources(packageId);
        request.externalTextSources=config.inspection.externalTextSources(packageId);
        request.externalSourceRoots=config.inspection.externalSourceRoots;
        request.sourceBrowsingEnabled=config.inspection.sourceBrowsingEnabled;request.sourceBrowsingPolicy=config.inspection.sourcePolicy;
        request.sourceDenyGlobs=config.inspection.sourceDenyGlobs;request.redactionEnabled=config.inspection.redactionEnabled;
        request.sensitivePaths=config.inspection.sensitivePaths;request.sensitiveFieldPatterns=config.inspection.sensitiveFieldPatterns;
        return applyWorkerPolicy(request);
    }

    private String inspectionSourceRole(String packageId,Path root) {
        if(packageId==null||packageId.isBlank()||root==null)return "unknown";
        Path normalized=root.toAbsolutePath().normalize();
        try {
            PackageRegistry.Snapshot registry=packageRegistry.snapshot();
            Path configured=registry.packages.get(packageId);
            if(configured!=null&&normalized.equals(configured.toAbsolutePath().normalize()))return "LIVE";
            if(configured!=null&&sourceFileTransaction.ownsExecutionRevision(
                    SourceRevisionDomains.PACKAGE_SOURCE,packageId,configured,root))return "EXECUTION_COPY";
            if(configured!=null&&sourceFileTransaction.ownsRevision(
                    SourceRevisionDomains.PACKAGE_SOURCE,packageId,configured,root))return "REVISION";
        } catch(Exception unavailable) {
            return "unknown";
        }
        return "unknown";
    }

    Map<String,Object> validateVNext(JsonNode input,String principal) throws Exception {
        ValidationPlan plan=validationPlan(input);
        if(plan.all)return validateAllVNext();
        String scope=plan.scope,target=plan.target,packageId=plan.packageId;
        ResolvedLiveSourceContext context=resolveLiveSourceContext(packageId,null);
        String environment=resolveLiveEnvironment(context,plan.environment);
        context=context.withEnvironment(environment);
        Path workerRoot=context.workerRoot();
        WorkerRequest request=liveInspectionRequest(context);
        request.inspectionAction="cli-validation";request.validationScope=scope;
        request.inspectionSharedConfiguration=Boolean.valueOf(context.sharedConfiguration());
        request.validationAllowedEnvironments=null;
        if("suite".equals(scope)||"load".equals(scope))request.inspectionPath=safeRelative(target,scope);
        else if("case".equals(scope))request.inspectionResourceId=safeText(target,512,"target");
        else if(List.of("template","flow","tool").contains(scope)){request.inspectionType=scope;request.inspectionResourceId=safeText(target,512,"target");}
        Map<String,Object> result=validationWorkerReport(executeLiveInspection(context,request));
        result.put("requestId",request.jobId);
        return result;
    }

    private String resolveLiveEnvironment(ResolvedLiveSourceContext context,String requested) throws Exception {
        String selected=requested==null||requested.isBlank()?null:inspectionEnvironment(requested,"environment");
        if(selected==null&&context.packageRoot()!=null) {
            try {
                selected=new att.config.FrameworkConfigLoader().loadDiscovery(context.globalConfigPath(),
                        context.globalConfigRoot(),context.packageRoot(),null).environment();
            } catch(PackageConfigurationPolicy.EnvironmentDeniedException denied) {
                throw denied;
            } catch(Exception invalid) {
                // Keep the read-only Worker report path so invalid live Config gets actionable diagnostics.
                return null;
            }
        }
        if(selected!=null&&context.packageRoot()!=null)
            config.packageConfiguration.authorizeEnvironment(selected,requested!=null&&!requested.isBlank());
        return selected;
    }

    ValidationPlan validationPlan(JsonNode input) {
        if(input==null||!input.isObject())throw new IllegalArgumentException("A JSON validation plan is required");
        Set<String> allowedFields=Set.of("command","targetKind","target","packageId","environment","all");
        java.util.Iterator<String> fields=input.fieldNames();while(fields.hasNext())if(!allowedFields.contains(fields.next()))
            throw new IllegalArgumentException("Remote validation accepts only typed targets and always uses Server-owned configuration");
        if(input.has("all")&&!input.path("all").isBoolean())throw new IllegalArgumentException("all must be a boolean");
        String command=optionalText(input,"command");
        if(!"validate".equals(command))throw new IllegalArgumentException("Only validate plans are accepted by this endpoint");
        boolean all=input.path("all").asBoolean(false);
        String targetKind=optionalText(input,"targetKind"),target=optionalText(input,"target");
        String packageId=optionalText(input,"packageId"),environment=optionalText(input,"environment");
        if(all&&(targetKind!=null||target!=null||packageId!=null||environment!=null))
            throw new IllegalArgumentException("validate --all cannot be combined with a target, Package, or Environment");
        String scope=targetKind==null?"config":targetKind;
        if(!all&&!List.of("config","package","case","suite","template","flow","tool","load").contains(scope))
            throw new IllegalArgumentException("Unsupported validation scope");
        if("config".equals(scope)&&target!=null)throw new IllegalArgumentException("validate config does not take a target");
        if(!all&& !"config".equals(scope)&&packageId==null)throw new IllegalArgumentException("Remote validation requires a registered -p/--package ID");
        if(!all&&List.of("case","suite","template","flow","tool","load").contains(scope)&&(target==null||target.isBlank()))
            throw new IllegalArgumentException("Selected validation requires a target");
        if(packageId!=null)packageId=safeText(packageId,64,"packageId");
        if(environment!=null)environment=safeText(environment,32,"environment");
        if(target!=null)target=List.of("suite","load").contains(scope)?safeRelative(target,scope):safeText(target,512,"target");
        ObjectNode normalized=JSON.createObjectNode();normalized.put("command","validate");
        if(all)normalized.put("all",true);else normalized.put("targetKind",scope);
        if(packageId!=null)normalized.put("packageId",packageId);if(environment!=null)normalized.put("environment",environment);
        if(target!=null)normalized.put("target",target);
        return new ValidationPlan(normalized,all,scope,target,packageId,environment);
    }

    Map<String,Object> submitValidation(JsonNode input,String actor,String requestId) throws Exception {
        if(!config.inspection.enabled||!config.validationRecords.enabled)throw new NotFoundException();
        if(actor==null||actor.isBlank()||RequestIdentity.ANONYMOUS.equals(actor))throw new IllegalArgumentException("An authenticated request identity is required for Server-owned validation records");
        ValidationPlan plan=validationPlan(input);
        validateValidationSubmission(plan);
        plan=captureDefaultValidationEnvironment(plan);
        Map<String,Object> active=store.activeValidationRecord(actor,plan.all,plan.scope,plan.packageId,plan.target,plan.environment);
        if(active!=null) {
            verifyValidationRecordAccess(active);
            return publicValidationRecord(active,true);
        }
        String planJson=JSON.writeValueAsString(plan.input);
        if(!validationAdmissionSlots.tryAcquire())throw new InspectionCapacityException();
        if(!inspectionTaskSlots.tryAcquire()){validationAdmissionSlots.release();throw new InspectionCapacityException();}
        String id="V"+UUID.randomUUID().toString().replace("-","").toUpperCase(java.util.Locale.ROOT);
        long submittedNanos=System.nanoTime();String submittedAt=clock.instant().toString();
        ValidationExecution execution=new ValidationExecution(id,actor,requestId,plan,submittedNanos);
        boolean persisted=false;
        try {
            admissionLifecycle.readLock().lock();
            try {
                if(closing)throw new InspectionCapacityException();
                String duplicateId=store.createValidationRecord(id,actor,plan.all,plan.scope,plan.packageId,plan.target,plan.environment,
                        requestId,submittedAt,planJson,config.validationRecords,clock.instant());
                if(duplicateId!=null) {
                    Map<String,Object> duplicate=store.validationRecord(duplicateId,actor);
                    if(duplicate==null)throw new NotFoundException();
                    verifyValidationRecordAccess(duplicate);
                    releaseValidationAdmission(execution);
                    return publicValidationRecord(duplicate,true);
                }
                persisted=true;
                ValidationTask task=new ValidationTask(execution);execution.task=task;validationExecutions.put(id,execution);
                try {validationExecutor.execute(task);}
                catch(RejectedExecutionException full) {
                    validationExecutions.remove(id,execution);store.deleteValidationRecord(id,actor);
                    throw new InspectionCapacityException();
                }
            } finally {admissionLifecycle.readLock().unlock();}
            Map<String,Object> initial=new LinkedHashMap<>();initial.put("validationId",id);initial.put("actor",actor);initial.put("all",plan.all);
            initial.put("scope",plan.scope);initial.put("packageId",plan.packageId);initial.put("target",plan.target);
            initial.put("environment",plan.environment);initial.put("status","QUEUED");initial.put("phase","QUEUED");
            initial.put("requestId",requestId);initial.put("submittedAt",submittedAt);
            return publicValidationRecord(initial,false);
        } catch(Exception failure) {
            if(persisted)try{store.deleteValidationRecord(id,actor);}catch(Exception cleanup){failure.addSuppressed(cleanup);}
            validationExecutions.remove(id);releaseValidationAdmission(execution);
            throw failure;
        }
    }

    private void validateValidationSubmission(ValidationPlan plan) throws Exception {
        if(plan.all)return;
        if(plan.packageId!=null) {
            ResolvedLiveSourceContext context=resolveLiveSourceContext(plan.packageId,plan.environment);
            validateLiveSourceContext(context);
            if(plan.environment!=null)config.packageConfiguration.authorizeEnvironment(plan.environment,true);
        }
    }

    ValidationPlan captureDefaultValidationEnvironment(ValidationPlan plan) throws Exception {
        if(plan.all||plan.packageId==null||plan.environment!=null)return plan;
        ResolvedLiveSourceContext context=resolveLiveSourceContext(plan.packageId,null);
        try {
            String environment=resolveLiveEnvironment(context,null);
            if(environment!=null&&environment.matches("[A-Za-z][A-Za-z0-9_-]{0,31}")) {
                ObjectNode normalized=plan.input.deepCopy();normalized.put("environment",environment);
                return new ValidationPlan(normalized,plan.all,plan.scope,plan.target,plan.packageId,environment);
            }
        } catch(PackageConfigurationPolicy.EnvironmentDeniedException denied) {
            throw denied;
        } catch(Exception invalid) {
            // Preserve async validation's report path when configuration cannot supply an effective Environment.
        }
        return plan;
    }

    private final class ValidationTask extends FutureTask<Void> {
        private final ValidationExecution execution;
        ValidationTask(ValidationExecution execution) {
            super(()->{runValidation(execution);return null;});this.execution=execution;
        }
        @Override public void run(){try{super.run();}finally{endValidationExecution(execution);}}
    }

    private void runValidation(ValidationExecution execution) {
        long started=System.nanoTime();long queueMs=elapsedMillis(execution.submittedNanos,started);
        reservedValidationInspection.set(execution);
        try {
            if(!store.startValidationRecord(execution.id,clock.instant().toString(),queueMs))return;
            execution.startedNanos=started;
            String state="COMPLETED",errorCode=null,errorMessage=null,overallStatus=null;String reportJson=null;
            try {
                Map<String,Object> report=validateVNext(execution.plan.input,execution.actor);
                Object reportOutcome=report.get("overallStatus");
                if(reportOutcome instanceof String outcome&&Set.of("PASS","INVALID","PARTIAL").contains(outcome))overallStatus=outcome;
                String revision=null;Object rawContext=report.get("context");
                if(rawContext instanceof Map<?,?> context) {
                    Object rawRevision=context.get("sourceRevision");
                    if(rawRevision instanceof String value&&value.matches("[a-f0-9]{64}"))revision=value;
                }
                boolean sharedConfig="config".equals(execution.plan.scope)&&execution.plan.packageId==null;
                String environment=sharedConfig?null:execution.plan.environment;
                if(!sharedConfig&&rawContext instanceof Map<?,?> context) {
                    Object env=context.get("environment");
                    if(env instanceof String value&&value.matches("[A-Za-z][A-Za-z0-9_-]{0,31}"))environment=value;
                }
                store.validationSourceContext(execution.id,environment,revision);
                reportJson=JSON.writeValueAsString(report);
            }
            catch(Exception failure) {
                logSubmissionFailure(execution.requestId,"validation.execution",failure);
                if(failure instanceof InspectionTimeoutException) {state="TIMED_OUT";errorCode="ATT-SERVER-INSPECTION-TIMEOUT";errorMessage="Read-only validation exceeded the Server time limit";}
                else if(failure instanceof InterruptedException||Thread.currentThread().isInterrupted()) {state="INTERRUPTED";errorCode="ATT-SERVER-VALIDATION-INTERRUPTED";errorMessage="Validation was interrupted before a complete report was available";}
                else if(failure instanceof InspectionCapacityException) {state="FAILED";errorCode="ATT-SERVER-INSPECTION-CAPACITY";errorMessage="Validation Worker capacity became unavailable before execution";}
                else if(failure instanceof NotFoundException) {state="FAILED";errorCode="ATT-SERVER-NOT-FOUND";errorMessage="The registered Package or selected validation target is unavailable";}
                else if(failure instanceof PackageConfigurationPolicy.EnvironmentDeniedException) {state="FAILED";errorCode="ATT-PACKAGE-ENVIRONMENT-DENIED";errorMessage="The selected Environment is no longer authorized";}
                else if(failure instanceof IllegalArgumentException) {state="FAILED";errorCode="ATT-SERVER-INVALID-REQUEST";errorMessage="The typed validation plan is no longer valid";}
                else {state="FAILED";errorCode="ATT-SERVER-VALIDATION-FAILED";errorMessage="Read-only validation could not be completed";}
            }
            long finished=System.nanoTime();long executionMs=elapsedMillis(started,finished);
            store.finishValidationRecord(execution.id,state,clock.instant().toString(),queueMs,executionMs,
                    elapsedMillis(execution.submittedNanos,finished),reportJson,overallStatus,errorCode,errorMessage,config.validationRecords);
        } catch(Exception persistenceFailure) {
            java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).log(java.util.logging.Level.WARNING,
                    "Unable to persist validation record state id="+execution.id,persistenceFailure);
        } finally {
            reservedValidationInspection.remove();
            if(execution.inspectionSlotReserved.compareAndSet(true,false))inspectionTaskSlots.release();
            if(Thread.currentThread().isInterrupted())Thread.currentThread().interrupt();
        }
    }

    private static long elapsedMillis(long startNanos,long endNanos) {
        if(startNanos<=0||endNanos<=startNanos)return 0L;return TimeUnit.NANOSECONDS.toMillis(endNanos-startNanos);
    }

    String captureValidationSourceRevision(ValidationPlan plan) {
        if(plan==null||plan.all)return null;
        try {
            ResolvedLiveSourceContext context=resolveLiveSourceContext(plan.packageId,plan.environment);
            WorkerRequest request=liveInspectionRequest(context);
            request.inspectionAction="validation-revision";
            request.inspectionSharedConfiguration=Boolean.valueOf(context.sharedConfiguration());
            Object revision=executeLiveInspection(context,request).get("sourceRevision");
            return revision instanceof String&&((String)revision).matches("[a-f0-9]{64}")?(String)revision:null;
        } catch(Exception unavailable) { return null; }
    }

    private String captureCatalogValidationSourceRevision(ValidationPlan plan) throws Exception {
        PackageRegistry.Snapshot registry=packageRegistry.snapshot();
        Path root=pinPackageRoot(registry,plan.packageId);
        if(root==null)throw new NotFoundException();
        WorkerRequest request=inspectionRequest(plan.packageId,root,plan.environment);
        request.inspectionAction="validation-revision";
        Object revision=executeInspection(root,request).get("sourceRevision");
        return revision instanceof String&&((String)revision).matches("[a-f0-9]{64}")?(String)revision:null;
    }

    private String captureCatalogValidationSourceRevisionSafely(ValidationPlan plan) {
        try { return captureCatalogValidationSourceRevision(plan); }
        catch(Exception unavailable) { return null; }
    }

    private void endValidationExecution(ValidationExecution execution) {
        validationExecutions.remove(execution.id,execution);releaseValidationAdmission(execution);
    }

    private void releaseValidationAdmission(ValidationExecution execution) {
        if(execution.inspectionSlotReserved.compareAndSet(true,false))inspectionTaskSlots.release();
        if(execution.released.compareAndSet(false,true))validationAdmissionSlots.release();
    }

    Map<String,Object> validationRecord(String id,String actor) throws Exception {
        requireValidationRecords();validateValidationId(id);
        Map<String,Object> record=store.validationRecord(id,actor);if(record==null)throw new NotFoundException();
        verifyValidationRecordAccess(record);
        return publicValidationRecord(record,true);
    }

    boolean validationRecordRequiresAdmin(String id,String actor) throws Exception {
        requireValidationRecords();validateValidationId(id);
        Map<String,Object> record=store.validationRecord(id,actor);if(record==null)throw new NotFoundException();
        verifyValidationRecordAccess(record);return Boolean.TRUE.equals(record.get("all"));
    }

    Map<String,Object> listValidationRecords(String actor,String packageId,String scope,String target,String environment,String status,
            boolean matchContext,int limit,String cursor,boolean includeAll) throws Exception {
        requireValidationRecords();
        if(packageId!=null)packageId=safeText(packageId,64,"packageId");
        if(scope!=null&&!List.of("config","package","case","suite","template","flow","tool","load").contains(scope))
            throw new IllegalArgumentException("Unsupported validation scope filter");
        if(environment!=null)environment=safeText(environment,32,"environment");
        if(status!=null&&!List.of("QUEUED","RUNNING","COMPLETED","FAILED","TIMED_OUT","CANCELLED","INTERRUPTED").contains(status))
            throw new IllegalArgumentException("Unsupported validation status filter");
        if(matchContext) {
            if(scope==null)throw new IllegalArgumentException("A scope is required for an exact validation context lookup");
            if(target!=null)target=List.of("suite","load").contains(scope)?safeRelative(target,scope):safeText(target,512,"target");
            if(environment==null&&packageId!=null)environment=resolveValidationEnvironment(packageId,null);
            if(packageId!=null&&environment!=null)config.packageConfiguration.authorizeEnvironment(environment,true);
        }
        if(limit<1||limit>100)throw new IllegalArgumentException("limit must be from 1 to 100");
        String beforeAt=null,beforeId=null;
        if(cursor!=null&&!cursor.isBlank()) {
            if(cursor.length()>512)throw new IllegalArgumentException("Invalid validation cursor");
            try {
                String decoded=new String(Base64.getUrlDecoder().decode(cursor),StandardCharsets.UTF_8);int split=decoded.indexOf('\n');
                if(split<1||split!=decoded.lastIndexOf('\n'))throw new IllegalArgumentException();
                beforeAt=Instant.parse(decoded.substring(0,split)).toString();beforeId=decoded.substring(split+1);validateValidationId(beforeId);
            } catch(Exception invalid){throw new IllegalArgumentException("Invalid validation cursor");}
        }
        List<Map<String,Object>> rows=store.validationRecords(actor,packageId,scope,target,environment,status,matchContext,
                includeAll,beforeAt,beforeId,limit+1);
        boolean hasMore=rows.size()>limit;if(hasMore)rows=rows.subList(0,limit);
        List<Map<String,Object>> items=new ArrayList<>();for(Map<String,Object> row:rows) {
            try {verifyValidationRecordAccess(row);items.add(publicValidationRecord(row,false));}
            catch(NotFoundException|PackageConfigurationPolicy.EnvironmentDeniedException inaccessible) { /* Authorization was revoked; do not return a stale record. */ }
        }
        Map<String,Object> response=new LinkedHashMap<>();response.put("items",items);
        response.put("nextCursor",hasMore&&!rows.isEmpty()?encodeValidationCursor(rows.get(rows.size()-1)):null);
        return response;
    }

    Map<String,Object> validationRecordSummary(String actor) throws Exception {
        requireValidationRecords();
        for(Map<String,Object> row:store.validationRecordSummaries(actor,16)) {
            try {
                verifyValidationRecordAccess(row);
                Map<String,Object> response=new LinkedHashMap<>();response.put("record",publicValidationRecord(row,false));return response;
            } catch(NotFoundException|PackageConfigurationPolicy.EnvironmentDeniedException inaccessible) {
                // Skip records whose Package or Environment access has been revoked.
            }
        }
        Map<String,Object> response=new LinkedHashMap<>();response.put("record",null);return response;
    }

    private String resolveValidationEnvironment(String packageId,String requestedEnvironment) throws Exception {
        if(requestedEnvironment!=null)return requestedEnvironment;
        Path root=packageId==null?centralSourceRoot():packageRoot(packageId);
        if(root==null)return null;
        try {
            Object value=resolveExecutionConfiguration(packageId,root,null).get("environment");
            if(value instanceof String environment&&environment.matches("[A-Za-z][A-Za-z0-9_-]{0,31}"))return environment;
        } catch(InspectionConfigurationException invalid) {
            // An unavailable default Environment remains unmatched rather than guessing a different context.
        }
        return null;
    }

    Map<String,Object> cancelValidation(String id,String actor) throws Exception {
        requireValidationRecords();validateValidationId(id);
        Map<String,Object> current=store.validationRecord(id,actor);if(current==null)throw new NotFoundException();verifyValidationRecordAccess(current);
        String state=String.valueOf(current.get("status"));
        if("QUEUED".equals(state)||"RUNNING".equals(state)) {
            ValidationExecution execution=validationExecutions.get(id);long now=System.nanoTime();
            long queueMs=execution==null?number(current.get("queueElapsedMs")):execution.startedNanos>0
                    ?elapsedMillis(execution.submittedNanos,execution.startedNanos):elapsedMillis(execution.submittedNanos,now);
            long executionMs=execution==null?number(current.get("executionElapsedMs")):execution.startedNanos>0
                    ?elapsedMillis(execution.startedNanos,now):0L;
            long totalMs=execution==null?number(current.get("totalElapsedMs")):elapsedMillis(execution.submittedNanos,now);
            Map<String,Object> cancelled=store.cancelValidationRecord(id,actor,clock.instant().toString(),queueMs,executionMs,totalMs);
            if(execution!=null&&execution.task!=null&&execution.task.cancel(true)&&validationExecutor.remove(execution.task))endValidationExecution(execution);
            return publicValidationRecord(cancelled,true);
        }
        return publicValidationRecord(current,true);
    }

    private static long number(Object value) {return value instanceof Number?((Number)value).longValue():0L;}
    private void requireValidationRecords() {if(!config.inspection.enabled||!config.validationRecords.enabled)throw new NotFoundException();}
    private static void validateValidationId(String id) {if(id==null||!VALIDATION_ID.matcher(id).matches())throw new NotFoundException();}
    private void verifyValidationRecordAccess(Map<String,Object> record) throws Exception {
        String packageId=(String)record.get("packageId"),environment=(String)record.get("environment");
        if(packageId!=null)validateLiveSourceContext(resolveLiveSourceContext(packageId,environment));
        if(packageId!=null&&environment!=null)config.packageConfiguration.authorizeEnvironment(environment,true);
    }

    private Map<String,Object> publicValidationRecord(Map<String,Object> record,boolean includeReport) {
        if(record==null)throw new NotFoundException();Map<String,Object> out=new LinkedHashMap<>();
        for(String key:List.of("validationId","scope","packageId","target","environment","status","phase","requestId",
                "submittedAt","startedAt","finishedAt","queueElapsedMs","executionElapsedMs","totalElapsedMs","sourceRevision","overallStatus","errorCode","error")) {
            Object value=record.get(key);if(value!=null)out.put(key,value);
        }
        if(Boolean.TRUE.equals(record.get("all")))out.put("all",true);
        String state=String.valueOf(record.get("status"));ValidationExecution execution=validationExecutions.get(String.valueOf(record.get("validationId")));
        out.put("applicability",includeReport&&"COMPLETED".equals(state)?validationApplicability(record):"UNVERIFIED");
        if(execution!=null&&("QUEUED".equals(state)||"RUNNING".equals(state))) {
            long now=System.nanoTime();long queue=execution.startedNanos>0?elapsedMillis(execution.submittedNanos,execution.startedNanos):elapsedMillis(execution.submittedNanos,now);
            long active=execution.startedNanos>0?elapsedMillis(execution.startedNanos,now):0L;
            out.put("queueElapsedMs",queue);out.put("executionElapsedMs",active);out.put("totalElapsedMs",elapsedMillis(execution.submittedNanos,now));
        }
        if(includeReport&&record.get("report") instanceof Map<?,?>)out.put("report",record.get("report"));
        if(record.get("report") instanceof Map<?,?> report&&report.get("overallStatus")!=null)out.put("overallStatus",report.get("overallStatus"));
        return out;
    }

    private String validationApplicability(Map<String,Object> record) {
        String captured=(String)record.get("sourceRevision");
        if(captured==null||!captured.matches("[a-f0-9]{64}"))return "UNVERIFIED";
        if(Boolean.TRUE.equals(record.get("all")))return "UNVERIFIED";
        String packageId=(String)record.get("packageId"),environment=(String)record.get("environment");
        ValidationPlan plan=new ValidationPlan(null,false,String.valueOf(record.get("scope")),
                (String)record.get("target"),packageId,environment);
        Map<?,?> report=record.get("report") instanceof Map<?,?> value?value:null;
        Map<?,?> context=report!=null&&report.get("context") instanceof Map<?,?> value?value:null;
        String current=context!=null&&"loadCatalog".equals(context.get("sourceMode"))
                ?captureCatalogValidationSourceRevisionSafely(plan):captureValidationSourceRevision(plan);
        return validationApplicability(captured,current);
    }

    static String validationApplicability(String captured,String current) {
        if(captured==null||current==null||!captured.matches("[a-f0-9]{64}")||!current.matches("[a-f0-9]{64}"))
            return "UNVERIFIED";
        return captured.equals(current)?"CURRENT":"STALE";
    }

    private static String encodeValidationCursor(Map<String,Object> row) {
        String raw=String.valueOf(row.get("submittedAt"))+"\n"+row.get("validationId");
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private void interruptValidationExecutions() {
        try {store.interruptActiveValidationRecords(clock.instant());}
        catch(Exception failure){java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).log(java.util.logging.Level.WARNING,"Unable to persist interrupted validations during shutdown",failure);}
        for(ValidationExecution execution:validationExecutions.values())if(execution.task!=null) {
            execution.task.cancel(true);if(validationExecutor.remove(execution.task))endValidationExecution(execution);
        }
    }

    private void cleanupValidationRecordsSafely() {
        if(closing||!config.validationRecords.enabled)return;
        try {store.deleteExpiredValidationRecords(clock.instant().minusMillis(TimeUnit.DAYS.toMillis(config.validationRecords.retentionDays)));}
        catch(Exception failure){java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning("Unable to clean expired validation records: "+safeMessage(failure));}
    }

    private Map<String,Object> validateAllVNext() throws Exception {
        ResolvedLiveSourceContext centralContext=resolveLiveSourceContext(null,null);
        Path runtimeRoot=centralContext.globalConfigRoot();
        att.server.api.AttValidationReport report=new att.server.api.AttValidationReport("ALL","SERVER");
        report.context("runtimeConfig","config/config.yaml");report.context("serverConfig","att-server.yaml");
        try {
            WorkerRequest central=liveInspectionRequest(centralContext);central.inspectionSharedConfiguration=Boolean.TRUE;
            central.inspectionAction="cli-validation";central.validationScope="config";central.all=Boolean.TRUE;
            Map<String,Object> checked=validationWorkerReport(executeLiveInspection(centralContext,central));appendValidationSections(report,checked);
        } catch(Exception unavailable) {
            report.incomplete();AttValidationReportSection(report,"Shared Runtime Config","config/config.yaml","ATT-VALIDATION-INCOMPLETE",safeMessage(unavailable));
        }
        Path serverFile=config.sourceFile;
        if(serverFile==null) {
            report.addSection("ATT Server Config","att-server.yaml","SKIP").diagnostic(validationDiagnostic("ATT-SERVER-CONFIG-SKIPPED","INFO","att-server.yaml","serverConfig","No active ATT Server Config path is configured",null));
        } else {
            att.server.api.AttValidationReport.Section server=report.addSection("ATT Server Config","att-server.yaml","PASS");
            try {ServerConfig.validateReadOnly(serverFile);}
            catch(Exception invalid) {
                server.status("FAIL");server.diagnostic(validationDiagnostic("ATT-SERVER-CONFIG-INVALID","ERROR","att-server.yaml","server",
                        att.server.api.internal.DiagnosticSanitizer.redactAbsolutePaths(att.server.api.internal.DiagnosticSanitizer.redactText(invalid.getMessage()),serverFile.getParent()),
                        "Correct the active ATT Server Config and retry read-only validation."));report.exitCode(2);
            }
        }
        List<Map.Entry<String,Path>> packages=new ArrayList<>(packageRegistry.snapshot().packages.entrySet());
        packages.sort(Map.Entry.comparingByKey());
        packages=boundValidationPackages(packages,report);
        long validationWorkUnits=0L;
        for(int packageIndex=0;packageIndex<packages.size();packageIndex++) {
            Map.Entry<String,Path> entry=packages.get(packageIndex);
            String packageId=entry.getKey();Path root=entry.getValue();
            try {
                ResolvedLiveSourceContext context=resolveLiveSourceContext(packageId,null);
                if(!root.equals(context.packageRoot()))throw new StaleCursorException();
                WorkerRequest request=liveInspectionRequest(context);request.inspectionAction="cli-validation";
                request.validationScope="package";request.all=Boolean.TRUE;
                if(!config.packageConfiguration.allowedEnvironments.isEmpty())
                    request.validationAllowedEnvironments=new ArrayList<>(config.packageConfiguration.allowedEnvironments);
                Map<String,Object> checked=validationWorkerReport(executeLiveInspection(context,request));
                validationWorkUnits=saturatedAdd(validationWorkUnits,validationWorkUnits(checked));
                String status=reportExit(checked)==0?"PASS":reportExit(checked)==2?"FAIL":"WARN";
                att.server.api.AttValidationReport.Section packageSection=report.addSection("Package "+packageId,"packages/"+packageId,status);
                appendValidationSections(packageSection,checked);
                appendValidationOutcome(report,checked);
                if(validationWorkUnits>=MAX_TOTAL_VNEXT_VALIDATION_WORK_UNITS&&packageIndex+1<packages.size()) {
                    report.incomplete();att.server.api.AttValidationReport.Section limit=report.addSection("Package Validation Work Limit",null,"WARN");
                    Map<String,Object> diagnostic=new LinkedHashMap<String,Object>();diagnostic.put("code","ATT-VALIDATION-LIMIT");
                    diagnostic.put("severity","WARNING");diagnostic.put("field","packages");
                    diagnostic.put("message","The installation-wide Package/Environment work budget was reached; remaining Packages were skipped");
                    limit.diagnostic(diagnostic);break;
                }
            } catch(Exception unavailable) {
                validationWorkUnits=saturatedAdd(validationWorkUnits,
                        (long)MAX_VALIDATION_PACKAGE_ENTRIES*(MAX_VALIDATION_ENVIRONMENTS+2L));
                report.incomplete();AttValidationReportSection(report,"Package "+packageId,"packages/"+packageId,"ATT-VALIDATION-INCOMPLETE",safeMessage(unavailable));
                if(validationWorkUnits>=MAX_TOTAL_VNEXT_VALIDATION_WORK_UNITS&&packageIndex+1<packages.size()) {
                    report.incomplete();att.server.api.AttValidationReport.Section limit=report.addSection("Package Validation Work Limit",null,"WARN");
                    Map<String,Object> diagnostic=new LinkedHashMap<String,Object>();diagnostic.put("code","ATT-VALIDATION-LIMIT");
                    diagnostic.put("severity","WARNING");diagnostic.put("field","packages");
                    diagnostic.put("message","The installation-wide Package/Environment work budget was reached; remaining Packages were skipped");
                    limit.diagnostic(diagnostic);break;
                }
            }
        }
        report.context("validationWorkUnits",validationWorkUnits);
        report.limitOutputBytes(config.inspection.maxResponseBytes);
        Map<String,Object> result=report.toMap();result.put("requestId","validation");return result;
    }

    static List<Map.Entry<String,Path>> boundValidationPackages(List<Map.Entry<String,Path>> packages,
            att.server.api.AttValidationReport report) {
        int total=packages.size();
        report.context("packages",total);
        if(total<=MAX_VNEXT_VALIDATION_PACKAGES)return packages;
        int checked=MAX_VNEXT_VALIDATION_PACKAGES;
        int skipped=total-checked;
        List<Map.Entry<String,Path>> bounded=new ArrayList<Map.Entry<String,Path>>(packages.subList(0,checked));
        report.incomplete();
        att.server.api.AttValidationReport.Section limit=report.addSection("Package Scan Limit",null,"WARN");
        Map<String,Object> diagnostic=new LinkedHashMap<String,Object>();
        diagnostic.put("code","ATT-VALIDATION-LIMIT");
        diagnostic.put("severity","WARNING");
        diagnostic.put("field","packages");
        diagnostic.put("message","Server Package scan limit of "+MAX_VNEXT_VALIDATION_PACKAGES
                +" was reached; checked "+checked+" of "+total+" registered Packages and skipped "
                +skipped+" remaining registered Packages");
        limit.diagnostic(diagnostic);
        return bounded;
    }

    private static Map<String,Object> validationWorkerReport(Map<String,Object> report) {
        if(report==null||!"att-validation/v1".equals(report.get("schemaVersion")))
            throw new IllegalStateException("Validation Worker returned no att-validation/v1 report");
        return new LinkedHashMap<String,Object>(report);
    }

    @SuppressWarnings("unchecked") static void appendValidationSections(att.server.api.AttValidationReport report,Map<String,Object> source) {
        Object raw=source.get("sections");
        if(raw instanceof List)for(Object value:(List<?>)raw)if(value instanceof Map)copyValidationSection(report,(Map<String,Object>)value);
        appendValidationOutcome(report,source);
    }
    @SuppressWarnings("unchecked") static void appendValidationSections(att.server.api.AttValidationReport.Section report,Map<String,Object> source) {
        Object raw=source.get("sections");if(!(raw instanceof List))return;
        for(Object value:(List<?>)raw)if(value instanceof Map)copyValidationSection(report,(Map<String,Object>)value);
    }
    @SuppressWarnings("unchecked") private static void copyValidationSection(att.server.api.AttValidationReport report,Map<String,Object> source) {
        att.server.api.AttValidationReport.Section section=report.addSection(String.valueOf(source.get("name")),(String)source.get("source"),String.valueOf(source.get("status")));
        copyValidationDetails(section,source);
    }
    @SuppressWarnings("unchecked") private static void copyValidationSection(att.server.api.AttValidationReport.Section report,Map<String,Object> source) {
        att.server.api.AttValidationReport.Section section=report.child(String.valueOf(source.get("name")),(String)source.get("source"),String.valueOf(source.get("status")));
        copyValidationDetails(section,source);
    }
    @SuppressWarnings("unchecked") private static void copyValidationDetails(att.server.api.AttValidationReport.Section section,Map<String,Object> source) {
        Object diagnostics=source.get("diagnostics");if(diagnostics instanceof List)for(Object item:(List<?>)diagnostics)if(item instanceof Map)section.diagnostic((Map<String,Object>)item);
        Object nested=source.get("sections");if(nested instanceof List)for(Object item:(List<?>)nested)if(item instanceof Map)copyValidationSection(section,(Map<String,Object>)item);
    }
    static void appendValidationOutcome(att.server.api.AttValidationReport report,Map<String,Object> source) {
        if(Boolean.FALSE.equals(source.get("complete")))report.incomplete();
        int exit=reportExit(source);if(exit==2)report.exitCode(2);else if(exit==3)report.incomplete();
    }
    private static int reportExit(Map<String,Object> report) {Object value=report.get("exitCode");return value instanceof Number?((Number)value).intValue():3;}
    private static void AttValidationReportSection(att.server.api.AttValidationReport report,String name,String source,String code,String message) {
        att.server.api.AttValidationReport.Section section=report.addSection(name,source,"WARN");
        section.diagnostic(validationDiagnostic(code,"ERROR",source,"validation",message,null));
    }
    private static Map<String,Object> validationDiagnostic(String code,String severity,String source,String field,String message,String suggestion) {
        Map<String,Object> out=new LinkedHashMap<>();out.put("code",code);out.put("severity",severity);out.put("source",source);out.put("field",field);out.put("message",message==null?"Validation failed":message);if(suggestion!=null)out.put("suggestion",suggestion);return out;
    }
    WorkerRequest applyWorkerPolicy(WorkerRequest request) {
        request.executionEnvironment=null;
        request.managedSourceHandle=null;request.managedSourceDigest=null;request.managedFilePlansSha256=null;
        if(!"inspect".equals(request.command))request.packageManifestSource=null;
        request.liveOutputMaxEntryChars=config.liveOutput.maxEntryChars;request.liveOutputMaxEntryLines=config.liveOutput.maxEntryLines;
        return request;
    }
    byte[] workerRequestBytes(WorkerRequest request) throws Exception {
        request.normalizeExpectedExecutionRevisionDigest();
        return JSON.writeValueAsBytes(applyWorkerPolicy(request));
    }
    /**
     * Wire bytes for a server-assembled managed v3 envelope. applyWorkerPolicy
     * still strips managed fields on every public/legacy path; this variant
     * restores only the exact server-set identity of an already-populated
     * managed request after policy sanitisation, and refuses anything that is
     * not a complete v3 envelope. Callers must have populated the request from
     * durable ownership (prepareDispatch/ownedCaseRunRequest), never from a
     * public body.
     */
    byte[] workerRequestBytesManaged(WorkerRequest request) throws Exception {
        if(request==null||!WorkerRequest.MANAGED_SOURCE_PROTOCOL.equals(request.protocolVersion)
                ||request.managedSourceHandle==null||request.managedSourceDigest==null
                ||request.managedFilePlansSha256==null)
            throw new IllegalArgumentException("A complete server-assembled managed Worker envelope is required");
        String handle=request.managedSourceHandle,digest=request.managedSourceDigest,
                plans=request.managedFilePlansSha256;
        request.normalizeExpectedExecutionRevisionDigest();
        applyWorkerPolicy(request);
        request.protocolVersion=WorkerRequest.MANAGED_SOURCE_PROTOCOL;
        request.managedSourceHandle=handle;request.managedSourceDigest=digest;
        request.managedFilePlansSha256=plans;
        return JSON.writeValueAsBytes(request);
    }
    private byte[] workerRequestBytes(WorkerRequest request,boolean warm) throws Exception {
        if(!warm)return workerRequestBytes(request);
        request.normalizeExpectedExecutionRevisionDigest();
        var value=JSON.valueToTree(applyWorkerPolicy(request));
        ((com.fasterxml.jackson.databind.node.ObjectNode)value).set("executionEnvironment",JSON.valueToTree(System.getenv()));
        return JSON.writeValueAsBytes(value);
    }
    private void applyInspectionPolicy(com.fasterxml.jackson.databind.node.ObjectNode request,String packageId) {
        request.set("safeTextSources",JSON.valueToTree(config.inspection.safeTextSources(packageId)));
        request.set("externalTextSources",JSON.valueToTree(config.inspection.externalTextSources(packageId)));
        request.set("externalSourceRoots",JSON.valueToTree(config.inspection.externalSourceRoots));
        request.put("maxSourceBytes",config.inspection.maxSourceBytes);request.put("maxResponseBytes",config.inspection.maxResponseBytes);
        request.put("sourceBrowsingEnabled",config.inspection.sourceBrowsingEnabled);request.put("sourceBrowsingPolicy",config.inspection.sourcePolicy);
        request.set("sourceDenyGlobs",JSON.valueToTree(config.inspection.sourceDenyGlobs));request.put("redactionEnabled",config.inspection.redactionEnabled);
        request.set("sensitivePaths",JSON.valueToTree(config.inspection.sensitivePaths));request.set("sensitiveFieldPatterns",JSON.valueToTree(config.inspection.sensitiveFieldPatterns));
    }
    private Map<String,Object> debugDraftView(DebugDraft draft) {
        Map<String,Object> view=new LinkedHashMap<String,Object>();view.put("draftId",draft.id);view.put("packageId",draft.packageId);
        view.put("configuration",draft.preview.get("configuration"));view.put("environment",draft.environment);view.put("target",Map.of("type",draft.targetType,"id",draft.targetId));
        view.put("preview",draft.preview.get("input"));view.put("redacted",Boolean.TRUE.equals(draft.preview.get("redacted")));
        try {DumperOptions options=new DumperOptions();options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);options.setPrettyFlow(true);options.setWidth(120);view.put("previewYaml",new Yaml(options).dump(draft.preview.get("input")));}catch(Exception ignored){view.put("previewYaml","{}");}
        view.put("diagnostics",Collections.emptyList());view.put("expiresAt",draft.expiresAt.toString());
        if(draft.liveSourceApproval!=null)view.put("liveSourceApproval",publicLiveSourceApprovalView(
                draft.liveSourceApproval,draft.containsSensitiveValues||Boolean.TRUE.equals(draft.preview.get("redacted"))));return view;
    }
    private Map<String,Object> quickLoadDraftView(QuickLoadDraft draft) {
        Map<String,Object> view=new LinkedHashMap<String,Object>();view.put("draftId",draft.id);view.put("packageId",draft.packageId);
        view.put("configuration",draft.preview.get("configuration"));view.put("environment",draft.environment);view.put("target",Map.of("type",draft.targetType,"id",draft.targetId));
        view.put("model",draft.model);view.put("preview",draft.preview.get("preview"));view.put("previewYaml",draft.preview.get("previewYaml"));
        view.put("redacted",Boolean.TRUE.equals(draft.preview.get("redacted")));view.put("diagnostics",Collections.emptyList());
        view.put("expiresAt",draft.expiresAt.toString());
        if(draft.liveSourceApproval!=null)view.put("liveSourceApproval",publicLiveSourceApprovalView(
                draft.liveSourceApproval,draft.containsSensitiveValues||Boolean.TRUE.equals(draft.preview.get("redacted"))));return view;
    }
    private Map<String,Object> advancedLoadDraftView(AdvancedLoadDraftState draft) {
        Map<String,Object> view=new LinkedHashMap<String,Object>();view.put("draftId",draft.id);view.put("packageId",draft.packageId);
        view.put("configuration",draft.preview.get("configuration"));view.put("environment",draft.environment);view.put("model",draft.model);view.put("revisionDigest",draft.revisionDigest);
        view.put("preview",draft.preview.get("preview"));view.put("previewYaml",draft.preview.get("previewYaml"));
        if(draft.sutMetricsSnapshot!=null)view.put("sutMetrics",sutMetrics.previewSnapshot(draft.sutMetricsSnapshot));
        view.put("redacted",Boolean.TRUE.equals(draft.preview.get("redacted")));view.put("diagnostics",Collections.emptyList());
        view.put("expiresAt",draft.expiresAt.toString());
        if(draft.liveSourceApproval!=null)view.put("liveSourceApproval",publicLiveSourceApprovalView(
                draft.liveSourceApproval,draft.containsSensitiveValues||draft.containsSensitiveAuthoredValues
                        ||Boolean.TRUE.equals(draft.preview.get("redacted"))));return view;
    }
    private Map<String,Object> catalogLoadDraftView(CatalogLoadDraftState draft) {
        Map<String,Object> view=new LinkedHashMap<String,Object>();view.put("draftId",draft.id);view.put("packageId",draft.packageId);
        view.put("configuration",draft.configuration);view.put("environment",draft.environment);view.put("model",draft.model);view.put("revisionDigest",draft.revisionDigest);view.put("previewYaml",draft.previewYaml);
        view.put("redacted",Boolean.TRUE);view.put("diagnostics",Collections.emptyList());view.put("expiresAt",draft.expiresAt.toString());
        if(draft.liveSourceApproval!=null)view.put("liveSourceApproval",publicLiveSourceApprovalView(draft.liveSourceApproval,true));return view;
    }
    private void checkDraftCapacity(String principal) {
        long total=debugDrafts.size()+quickLoadDrafts.size()+advancedLoadDrafts.size()+catalogLoadDrafts.size()+runDrafts.size();
        long owned=debugDrafts.values().stream().filter(d->d.principal.equals(principal)).count()
                +quickLoadDrafts.values().stream().filter(d->d.principal.equals(principal)).count()
                +advancedLoadDrafts.values().stream().filter(d->d.principal.equals(principal)).count()
                +catalogLoadDrafts.values().stream().filter(d->d.principal.equals(principal)).count()
                +runDrafts.values().stream().filter(d->d.principal.equals(principal)).count();
        if(total>=MAX_ACTIVE_DRAFTS||owned>=MAX_DRAFTS_PER_PRINCIPAL)throw new DraftCapacityException();
    }
    private void expireDrafts() {
        Instant now=clock.instant();runDrafts.entrySet().removeIf(entry->!entry.getValue().expiresAt.isAfter(now));
        debugDrafts.entrySet().removeIf(entry->!entry.getValue().expiresAt.isAfter(now));
        quickLoadDrafts.entrySet().removeIf(entry->!entry.getValue().expiresAt.isAfter(now));
        advancedLoadDrafts.entrySet().removeIf(entry->!entry.getValue().expiresAt.isAfter(now));
        catalogLoadDrafts.entrySet().removeIf(entry->!entry.getValue().expiresAt.isAfter(now));
        scheduleExecutionReviews.entrySet().removeIf(entry->!entry.getValue().expiresAt().isAfter(now));
        replayReviews.entrySet().removeIf(entry->!entry.getValue().expiresAt.isAfter(now));
        invalidatedReplayIntents.entrySet().removeIf(entry->!entry.getValue().expiresAt().isAfter(now));
        Set<String> active=new java.util.HashSet<>();active.addAll(runDrafts.keySet());active.addAll(debugDrafts.keySet());
        active.addAll(quickLoadDrafts.keySet());active.addAll(advancedLoadDrafts.keySet());active.addAll(catalogLoadDrafts.keySet());
        active.addAll(scheduleExecutionReviews.keySet());active.addAll(replayReviews.keySet());registryBoundDrafts.keySet().retainAll(active);
    }
    private void expireDraftsSafely() {
        synchronized(draftLock){expireDrafts();}
        try {store.expireReplayIntents(clock.instant().toEpochMilli());}
        catch(Exception failure){java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning("Unable to expire old replay intents");}
    }
    private void cleanupSourceHistorySafely() {
        if(closing)return;
        Map<String,Path> packages=packageRegistry.snapshot().packages;
        for(Map.Entry<String,Path> entry:packages.entrySet())
            cleanupSourceHistoryScope(SourceRevisionDomains.PACKAGE_SOURCE,entry.getKey(),entry.getValue());
        Set<String> activePackageScopes=new HashSet<>();
        for(String packageId:packages.keySet())activePackageScopes.add(SourceRevisionDomains.PACKAGE_SOURCE+":"+packageId);
        sourceHistoryRetentionScopes.keySet().removeIf(key->key.startsWith(SourceRevisionDomains.PACKAGE_SOURCE+":")
                &&!activePackageScopes.contains(key));
        try {
            Path central=ServerConfig.runtimeConfigRoot(config.runtimeConfigPath).toRealPath();
            cleanupSourceHistoryScope(SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG,
                    SourceRevisionDomains.CENTRAL_SCOPE_ID,central);
        } catch(Exception unavailable) {
            recordSourceHistoryCleanupFailure(SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG,
                    SourceRevisionDomains.CENTRAL_SCOPE_ID);
            java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning("Central source history cleanup will retry");
        }
    }
    private void cleanupSourceHistoryScope(String domain,String scopeId,Path root) {
        // Managed Jobs have no legacy lease. Absence of one is not authority to
        // prune pre-cutover revisions or audit history during startup or retention.
        // Global Config is shared by every managed Package.
        if(config.managedSourceDispatch.enabled && (SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG.equals(domain)
                || config.managedSourceDispatch.allows(scopeId))) {
            updateSourceHistoryScopeMetric(domain,scopeId,"PRESERVED",false,0,0,0,0);
            return;
        }
        sourceHistoryCleanupAttempts.incrementAndGet();
        java.util.concurrent.locks.Lock publicationLock=sourcePublicationBarrier.writeLock();
        if(!publicationLock.tryLock()) {
            updateSourceHistoryScopeMetric(domain,scopeId,"DEFERRED",false,0,0,0,0);
            return;
        }
        try(SourceRevisionStore.WriterLock ignored=sourceFileTransaction.lock(domain,scopeId,root)) {
            Set<String> retainedLeases=jobSourceClosures.retainedSourceRevisionIds(domain,scopeId);
            Set<String> retainedHistory=store.pruneSourcePublicationHistory(
                    domain,scopeId,SourcePublicationHistory.MAX_RECORDS);
            Set<String> retained=new LinkedHashSet<>(retainedHistory);
            retained.addAll(retainedLeases);
            int removed=sourceFileTransaction.pruneUnreferencedRevisions(domain,scopeId,root,retained);
            sourceHistoryCleanupSuccesses.incrementAndGet();
            sourceHistoryRevisionsRemoved.addAndGet(removed);
            sourceHistoryLastSuccessAt=clock.instant().toString();
            updateSourceHistoryScopeMetric(domain,scopeId,"OK",true,retainedHistory.size(),
                    retainedLeases.size(),retained.size(),removed);
        } catch(Exception failure) {
            recordSourceHistoryCleanupFailure(domain,scopeId,true);
            java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning("Source history cleanup will retry");
        } finally { publicationLock.unlock(); }
    }
    private void recordSourceHistoryCleanupFailure(String domain,String scopeId) {
        recordSourceHistoryCleanupFailure(domain,scopeId,false);
    }
    private void recordSourceHistoryCleanupFailure(String domain,String scopeId,boolean attemptAlreadyCounted) {
        if(!attemptAlreadyCounted)sourceHistoryCleanupAttempts.incrementAndGet();
        sourceHistoryCleanupFailuresSinceStart.incrementAndGet();
        sourceHistoryLastFailureAt=clock.instant().toString();
        updateSourceHistoryScopeMetric(domain,scopeId,"FAILED",false,0,0,0,0);
    }
    private void updateSourceHistoryScopeMetric(String domain,String scopeId,String state,boolean inventoryAvailable,
                                                int historySnapshots,int pinnedSnapshots,int retainedSnapshots,int removedSnapshots) {
        Map<String,Object> scope=new LinkedHashMap<>();
        scope.put("domain",domain);scope.put("scopeId",scopeId);scope.put("state",state);
        scope.put("inventoryAvailable",inventoryAvailable);scope.put("historySnapshots",historySnapshots);
        scope.put("pinnedJobScheduleSnapshots",pinnedSnapshots);scope.put("retainedSnapshots",retainedSnapshots);
        scope.put("removedSnapshots",removedSnapshots);scope.put("historyTransactionLimit",SourcePublicationHistory.MAX_RECORDS);
        if("FAILED".equals(state))scope.put("alertCode","ATT-SOURCE-HISTORY-CLEANUP-FAILED");
        sourceHistoryRetentionScopes.put(domain+":"+scopeId,Map.copyOf(scope));
    }
    private static void requireObject(JsonNode value,String message) {if(value==null||!value.isObject())throw new IllegalArgumentException(message);}
    private static void requireOnlyFields(JsonNode object,String... allowed) {
        java.util.Set<String> names=new java.util.HashSet<>(java.util.Arrays.asList(allowed));
        java.util.Iterator<String> fields=object.fieldNames();while(fields.hasNext())if(!names.contains(fields.next()))throw new IllegalArgumentException("Unknown request field");
    }
    private void requireInlineLoadEnabled() {
        if(!config.inlineLoad.enabled)throw new InlineLoadDisabledException();
    }
    private void enforceInlineLoadLimits(Map<String,Object> scenario) {
        validateInlineLoadLimits(config.inlineLoad,scenario);
    }
    static void validateInlineLoadLimits(ServerConfig.InlineLoad limits,Map<String,Object> scenario) {
        if(!limits.enabled)throw new InlineLoadDisabledException();
        validateScheduledLoadLimits(limits,scenario);
    }
    static void validateScheduledLoadLimits(ServerConfig.InlineLoad limits,Map<String,Object> scenario) {
        Object rawWorkloads=scenario.get("workloads");
        if(!(rawWorkloads instanceof List)||((List<?>)rawWorkloads).isEmpty())
            throw new IllegalArgumentException("Validated Load scenario must contain workloads");
        List<?> workloads=(List<?>)rawWorkloads;
        if(workloads.size()>limits.maxWorkloads)
            throw new InlineLoadLimitException("Scenario exceeds server.inlineLoad.maxWorkloads");
        long totalUsers=0L,totalTargets=0L,totalArrivalConcurrency=0L;
        double totalArrivalRate=0.0;
        long maximumEnvelopeMs=0L;
        Map<?,?> rootLoad=scenario.get("load") instanceof Map?(Map<?,?>)scenario.get("load"):Collections.emptyMap();
        for(int i=0;i<workloads.size();i++) {
            Object raw=workloads.get(i);
            if(!(raw instanceof Map))throw new IllegalArgumentException("Validated Load workload is invalid");
            Map<?,?> workload=(Map<?,?>)raw;
            Object mix=workload.get("mix");
            if(mix instanceof List)totalTargets=addWithinLimit(totalTargets,((List<?>)mix).size(),limits.maxTargets,"Scenario exceeds server.inlineLoad.maxTargets");
            else if(workload.get("target") instanceof Map)totalTargets=addWithinLimit(totalTargets,1,limits.maxTargets,"Scenario exceeds server.inlineLoad.maxTargets");
            else throw new IllegalArgumentException("Validated Load target is invalid");

            Object rawLoad=workload.get("load");
            if(rawLoad!=null&&!(rawLoad instanceof Map))throw new IllegalArgumentException("Validated Load pacing is invalid");
            Map<Object,Object> load=new LinkedHashMap<>();load.putAll(rootLoad);if(rawLoad instanceof Map)load.putAll((Map<?,?>)rawLoad);
            if(load.get("users") instanceof Number) {
                totalUsers=addWithinLimit(totalUsers,validatedCount(load.get("users"),"users"),limits.maxTotalUsers,
                        "Scenario exceeds server.inlineLoad.maxTotalUsers");
            } else {
                double arrivalRate=validatedRatePerSecond(load.get("arrivalRate"));
                if(arrivalRate>limits.maxAggregateArrivalRatePerSecond-totalArrivalRate)
                    throw new InlineLoadLimitException("Scenario exceeds server.inlineLoad.maxAggregateArrivalRatePerSecond");
                totalArrivalRate+=arrivalRate;
                long concurrent=validatedCount(load.get("maxConcurrent"),"maxConcurrent");
                if(concurrent>limits.maxConcurrentPerWorkload)
                    throw new InlineLoadLimitException("Workload exceeds server.inlineLoad.maxConcurrentPerWorkload");
                totalArrivalConcurrency=addWithinLimit(totalArrivalConcurrency,concurrent,limits.maxTotalConcurrent,
                        "Scenario exceeds server.inlineLoad.maxTotalConcurrent");
            }
            long envelope=durationEnvelopeMillis(load);
            maximumEnvelopeMs=Math.max(maximumEnvelopeMs,envelope);
        }
        if(maximumEnvelopeMs>TimeUnit.SECONDS.toMillis(limits.maxDurationSeconds))
            throw new InlineLoadLimitException("Effective LOAD envelope is "+maximumEnvelopeMs+" ms; server.inlineLoad.maxDurationSeconds permits "+TimeUnit.SECONDS.toMillis(limits.maxDurationSeconds)+" ms");
    }
    static void validatePackageBackedReplayLoadLimits(ServerConfig.InlineLoad limits,Map<String,Object> scenario) {
        validateScheduledLoadLimits(limits,scenario);
    }
    private static long addWithinLimit(long total,long value,long maximum,String message) {
        if(value<0||total>maximum-value)throw new InlineLoadLimitException(message);
        return total+value;
    }
    private static long validatedCount(Object value,String field) {
        if(!(value instanceof Number))throw new IllegalArgumentException("Validated Load "+field+" is invalid");
        try {
            long count=new java.math.BigDecimal(String.valueOf(value)).longValueExact();
            if(count<1)throw new IllegalArgumentException("Validated Load "+field+" is invalid");
            return count;
        } catch(NumberFormatException|ArithmeticException invalid) {
            throw new IllegalArgumentException("Validated Load "+field+" is invalid");
        }
    }
    private static double validatedRatePerSecond(Object value) {
        if(!(value instanceof String))throw new IllegalArgumentException("Validated Load arrivalRate is invalid");
        java.util.regex.Matcher matcher=INLINE_LOAD_RATE.matcher(((String)value).trim());
        if(!matcher.matches())throw new IllegalArgumentException("Validated Load arrivalRate is invalid");
        double rate=Double.parseDouble(matcher.group(1));
        if("m".equals(matcher.group(2)))rate/=60.0;
        if(!Double.isFinite(rate)||rate<=0.0)throw new IllegalArgumentException("Validated Load arrivalRate is invalid");
        return rate;
    }
    private static long durationMillis(Object value,String field) {
        if(value==null)return 0L;
        if(value instanceof Number) {
            try {long milliseconds=new java.math.BigDecimal(String.valueOf(value)).longValueExact();if(milliseconds<0)throw new IllegalArgumentException("Validated Load "+field+" is invalid");return milliseconds;}
            catch(NumberFormatException|ArithmeticException invalid){throw new IllegalArgumentException("Validated Load "+field+" is invalid",invalid);}
        }
        if(!(value instanceof String))throw new IllegalArgumentException("Validated Load "+field+" is invalid");
        java.util.regex.Matcher matcher=INLINE_LOAD_DURATION.matcher(((String)value).trim());
        if(!matcher.matches())throw new IllegalArgumentException("Validated Load "+field+" is invalid");
        long amount=Long.parseLong(matcher.group(1));
        long multiplier="ms".equals(matcher.group(2))?1L:"s".equals(matcher.group(2))?1000L:"m".equals(matcher.group(2))?60000L:3600000L;
        try{return Math.multiplyExact(amount,multiplier);}
        catch(ArithmeticException overflow){throw new IllegalArgumentException("Validated Load "+field+" is too large");}
    }
    private static long durationEnvelopeMillis(Map<?,?> load) {
        try {
            return Math.addExact(Math.addExact(durationMillis(load.get("warmup"),"warmup"),durationMillis(load.get("rampUp"),"rampUp")),
                    Math.addExact(durationMillis(load.get("duration"),"duration"),durationMillis(load.get("rampDown"),"rampDown")));
        } catch(ArithmeticException overflow) { return Long.MAX_VALUE; }
    }
    private static String optionalText(JsonNode object,String name) {
        JsonNode value=object.get(name);if(value==null||value.isNull())return null;
        if(!value.isTextual()||value.asText().isBlank())throw new IllegalArgumentException(name+" must be a non-empty string");
        String text=value.asText();if(text.length()>128||containsControl(text))throw new IllegalArgumentException(name+" is invalid");return text.trim();
    }
    private static Map<String,Object> objectMap(JsonNode value,String message) {
        if(value==null||value.isNull())return Collections.emptyMap();
        requireObject(value,message);
        @SuppressWarnings("unchecked") Map<String,Object> result=(Map<String,Object>)JSON.convertValue(value,Map.class);
        return result;
    }

    @SuppressWarnings("unchecked") private static long validationWorkUnits(Map<String,Object> report) {
        Object context=report.get("context");Object value=context instanceof Map?((Map<String,Object>)context).get("validationWorkUnits"):null;
        if(value instanceof Number)return Math.max(0L,((Number)value).longValue());
        return (long)MAX_VALIDATION_PACKAGE_ENTRIES*(MAX_VALIDATION_ENVIRONMENTS+2L);
    }
    private static List<String> quickLoadTestdata(JsonNode value) {
        if(value==null||value.isNull())return Collections.emptyList();
        if(!value.isArray()||value.size()>64)throw new IllegalArgumentException("testdata must be an array of at most 64 package-relative paths");
        List<String> paths=new ArrayList<>();
        for(JsonNode item:value) {
            if(!item.isTextual()||item.asText().isBlank()||item.asText().length()>512||containsControl(item.asText()))
                throw new IllegalArgumentException("testdata entries must be non-empty package-relative paths");
            paths.add(item.asText().trim());
        }
        return paths;
    }
    /** Resolve through the Engine before policy checks and persist the canonical selected profile. */
    private Map<String,Object> resolveExecutionConfiguration(String packageId,Path root,String requested) throws Exception {
        Path centralRoot=executionCentralSourceRoot();
        return resolveExecutionConfiguration(packageId,root,requested,workerConfigPath(centralRoot));
    }
    private Map<String,Object> resolveLiveExecutionConfiguration(ResolvedLiveSourceContext context,String requested,
                                                                 String expectedExecutionRevisionDigest) throws Exception {
        String selection=requested==null||requested.isBlank()?null:inspectionEnvironment(requested,"environment");
        ResolvedLiveSourceContext selectedContext=context.withEnvironment(selection);
        WorkerRequest request=liveInspectionRequest(selectedContext);
        request.inspectionType="package-configuration";request.inspectionAction="resolve";
        request.registeredPackageId=context.packageId();
        request.setExpectedExecutionRevisionDigest(expectedExecutionRevisionDigest);
        Map<String,Object> effective=executeLiveInspection(selectedContext,request);
        Map<String,Object> evidence=new LinkedHashMap<>(att.server.api.ConfigurationSnapshot.copy(effective));
        Object actualExecutionRevision=evidence.remove("executionRevisionDigest");
        Object legacyPackageRevision=evidence.remove("packageRevision");
        if(actualExecutionRevision!=null&&legacyPackageRevision!=null
                &&!java.util.Objects.equals(actualExecutionRevision,legacyPackageRevision))throw new StaleCursorException();
        if(actualExecutionRevision==null)actualExecutionRevision=legacyPackageRevision;
        if(expectedExecutionRevisionDigest!=null&&!expectedExecutionRevisionDigest.equals(actualExecutionRevision))
            throw new StaleCursorException();
        if(actualExecutionRevision instanceof String revision) {
            evidence.put("executionRevisionDigest",revision);
            evidence.put("packageRevision",revision);
        }
        String canonical=inspectionEnvironment((String)evidence.get("environment"),"environment");
        config.packageConfiguration.authorizeEnvironment(canonical,selection!=null);
        evidence.put("packageId",context.packageId());
        return deepMap(evidence);
    }
    private Map<String,Object> resolveExecutionConfiguration(String packageId,Path root,String requested,Path pinnedWorkerConfig) throws Exception {
        return resolveExecutionConfiguration(packageId,root,requested,pinnedWorkerConfig,null);
    }
    private Map<String,Object> resolveExecutionConfiguration(String packageId,Path root,String requested,
                                                             Path pinnedWorkerConfig,String expectedExecutionRevisionDigest) throws Exception {
        String selection=requested==null||requested.isBlank()?null:inspectionEnvironment(requested,"environment");
        WorkerRequest request=inspectionRequest(packageId,root,selection,pinnedWorkerConfig);
        request.inspectionType="package-configuration";request.inspectionAction="resolve";request.registeredPackageId=packageId;
        request.setExpectedExecutionRevisionDigest(expectedExecutionRevisionDigest);
        Map<String,Object> effective=executeInspection(root,request);
        Map<String,Object> evidence=new LinkedHashMap<>(att.server.api.ConfigurationSnapshot.copy(effective));
        Object actualExecutionRevision=evidence.remove("executionRevisionDigest");
        Object legacyPackageRevision=evidence.remove("packageRevision");
        if(actualExecutionRevision!=null&&legacyPackageRevision!=null
                &&!java.util.Objects.equals(actualExecutionRevision,legacyPackageRevision))throw new StaleCursorException();
        if(actualExecutionRevision==null)actualExecutionRevision=legacyPackageRevision;
        if(expectedExecutionRevisionDigest!=null&&!expectedExecutionRevisionDigest.equals(actualExecutionRevision))throw new StaleCursorException();
        if(actualExecutionRevision instanceof String revision) {
            evidence.put("executionRevisionDigest",revision);
            evidence.put("packageRevision",revision);
        }
        String canonical=inspectionEnvironment((String)evidence.get("environment"),"environment");
        config.packageConfiguration.authorizeEnvironment(canonical,selection!=null);
        evidence.put("packageId",packageId);
        return deepMap(evidence);
    }
    PinnedExecutionConfiguration resolvePinnedExecutionConfiguration(String packageId,Path root,String requested,
                                                                      Map<String,Object> retainedEvidence) throws Exception {
        return resolvePinnedExecutionConfiguration(packageId,root,requested,retainedEvidence,null);
    }
    private PinnedExecutionConfiguration resolvePinnedExecutionConfiguration(String packageId,Path root,String requested,
                                                                              Map<String,Object> retainedEvidence,
                                                                              String expectedExecutionRevisionDigest) throws Exception {
        Path pinnedCentralRoot=executionCentralSourceRoot();
        Path pinnedWorkerConfig=workerConfigPath(pinnedCentralRoot);
        String selection=requested;
        if(retainedEvidence!=null) {
            String origin=String.valueOf(retainedEvidence.get("environmentOrigin"));
            if("global".equals(origin)||"package".equals(origin)||"runtime-default".equals(origin))selection=null;
            else if(!"request".equals(origin)&&!"context".equals(origin)&&!"scenario".equals(origin))throw new StaleDraftException();
        }
        Map<String,Object> resolved=resolveExecutionConfiguration(packageId,root,selection,pinnedWorkerConfig,expectedExecutionRevisionDigest);
        if(retainedEvidence!=null&&!sameConfigurationEvidence(retainedEvidence,resolved))throw new StaleDraftException();
        String centralTreeDigest=SourceRevisionStore.treeDigest(SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG,pinnedCentralRoot);
        // Execution admission must bind the source lease to the very revision whose
        // Worker Config was inspected. Reading the *current* central pointer here
        // mixes two publication instants when another Server publishes midflight.
        // Confirm the execution pin belongs to this registered scope, then resolve
        // its retained immutable revision rather than consulting the new active tip.
        Path configuredCentralRoot=ServerConfig.runtimeConfigRoot(config.runtimeConfigPath)
                .toAbsolutePath().normalize().toRealPath();
        if(!sourceFileTransaction.ownsExecutionRevision(SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG,
                SourceRevisionDomains.CENTRAL_SCOPE_ID,configuredCentralRoot,pinnedCentralRoot))
            throw new StaleDraftException();
        String pinnedRevisionId=pinnedCentralRoot.getFileName().toString();
        Path sourceCentralRoot=sourceFileTransaction.revisionRoot(SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG,
                SourceRevisionDomains.CENTRAL_SCOPE_ID,configuredCentralRoot,pinnedRevisionId);
        if(!centralTreeDigest.equals(SourceRevisionStore.treeDigest(SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG,sourceCentralRoot)))
            throw new StaleDraftException();
        Path sourceWorkerConfig=workerConfigPath(sourceCentralRoot);
        return new PinnedExecutionConfiguration(resolved,pinnedWorkerConfig,sourceCentralRoot,
                sourceWorkerConfig,pinnedCentralRoot,centralTreeDigest);
    }
    private static boolean sameConfigurationEvidence(Map<String,Object> retained,Map<String,Object> resolved) {
        for(String key:List.of("packageId","environment","environmentOrigin","manifestDigest","globalDigest","configurationIdentity"))
            if(!retained.containsKey(key)||!java.util.Objects.equals(retained.get(key),resolved.get(key)))return false;
        return true;
    }
    static void verifyAcceptedCentralSource(Path sourceRoot,String expectedDigest) throws java.io.IOException {
        if(sourceRoot==null||expectedDigest==null)
            throw new java.io.IOException("Accepted Runtime Config source revision is unavailable");
        try {
            if(!expectedDigest.equals(SourceRevisionStore.treeDigest(
                    SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG,sourceRoot)))
                throw new java.io.IOException("Accepted Runtime Config source revision failed its integrity check");
        } catch(java.io.IOException failure) { throw failure; }
        catch(Exception unavailable) {
            throw new java.io.IOException("Accepted Runtime Config source revision is unavailable",unavailable);
        }
    }
    private void verifyAcceptedExecutionSources(Job job) throws Exception {
        // Managed v3 uses direct host paths resolved from the exact durable owner.
        // Revalidate the bound H2 row, approval, manifest, file-plan identity, and
        // owned-tree digest instead of consulting mutable live Package roots.
        if(ManagedWorkerSourceResolver.requested(job.request)) {
            if(!sourceDispatchValid(job))
                throw new java.io.IOException("Accepted managed source ownership or tree changed");
            return;
        }
        if(WorkerRequest.JOB_OWNED_SOURCE_PROTOCOL.equals(job.request.protocolVersion)) {
            if(!sourceDispatchValid(job))throw new java.io.IOException("Accepted Job-owned source tree is unavailable or changed");
            return;
        }
        if(job.sourceLeaseId!=null) {
            if(!sourceDispatchValid(job))throw new java.io.IOException("Accepted source snapshot archive is unavailable or changed");
            return;
        }
        Path packageRoot=acceptedPackageRoot(job);
        if(job.acceptedPackageTreeDigest==null
                ||!job.acceptedPackageTreeDigest.equals(SourceRevisionStore.treeDigest(
                        SourceRevisionDomains.PACKAGE_SOURCE,packageRoot)))
            throw new java.io.IOException("Accepted Package execution snapshot failed its integrity check");
        verifyAcceptedCentralSource(job.acceptedCentralSourceRoot,job.acceptedCentralTreeDigest);
    }
    private void authorizeConfiguration(Map<String,Object> configuration) {
        String origin=(String)configuration.get("environmentOrigin");
        config.packageConfiguration.authorizeEnvironment((String)configuration.get("environment"),"request".equals(origin)||"context".equals(origin));
    }
    private static Map<String,Object> configurationRevision(Map<String,Object> evidence,String revision) {
        Map<String,Object> result=new LinkedHashMap<>(evidence);
        Object executionRevision=revision;
        if(executionRevision==null)executionRevision=result.get("executionRevisionDigest");
        if(executionRevision==null)executionRevision=result.get("packageRevision");
        if(executionRevision instanceof String value&&!value.isBlank()) {
            result.put("executionRevisionDigest",value);
            result.put("packageRevision",value);
        }
        return att.server.api.ConfigurationSnapshot.copy(result);
    }

    private JobSourceClosureStore.SourceProvenance buildSourceProvenance(String packageId,PackageRegistry.Snapshot registry,
            Path packageSnapshot,PinnedExecutionConfiguration configurationSnapshot,Map<String,Object> configuration,
            String validationFingerprint,LoadSchedule schedule,WorkerRequest request) throws Exception {
        Path configuredPackageRoot=registry.packages.get(packageId);
        if(configuredPackageRoot==null)throw new JobConflictException("ATT-SOURCE-REVISION-STALE","The Package registration changed during execution acceptance.");
        String packageRevision=immutableSourceRevisionId(SourceRevisionDomains.PACKAGE_SOURCE,packageId,configuredPackageRoot,packageSnapshot);
        Path configuredCentralRoot=ServerConfig.runtimeConfigRoot(config.runtimeConfigPath).toAbsolutePath().normalize().toRealPath();
        String configRevision=immutableSourceRevisionId(SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG,
                SourceRevisionDomains.CENTRAL_SCOPE_ID,configuredCentralRoot,configurationSnapshot.sourceRoot);
        RevisionIdentity packageSource=RevisionIdentity.of(RevisionKind.PACKAGE_SOURCE,packageId,packageRevision);
        RevisionIdentity business=RevisionIdentity.of(RevisionKind.BUSINESS_SOURCE,packageId,packageRevision);
        RevisionIdentity configSource=RevisionIdentity.of(RevisionKind.CONFIG_SOURCE,SourceRevisionDomains.CENTRAL_SCOPE_ID,configRevision);
        jobSourceClosures.registerSnapshot(business,SourceRevisionDomains.PACKAGE_SOURCE,packageSnapshot);
        jobSourceClosures.registerSnapshot(configSource,SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG,configurationSnapshot.sourceRoot);

        String environment=String.valueOf(configuration.get("environment"));
        String manifestDigest=requiredDigest(configuration.get("manifestDigest"),"Package Manifest revision");
        String effectiveDigest=requiredDigest(configuration.get("configurationIdentity"),"Effective Config revision");
        String schemaDigest=requiredDigest(configuration.get("schemaRegistryDigest"),"Engine schema revision");
        RevisionIdentity registration=RevisionIdentity.of(RevisionKind.PACKAGE_REGISTRATION,packageId,registry.revision);
        RevisionIdentity manifest=RevisionIdentity.of(RevisionKind.PACKAGE_MANIFEST,packageId,manifestDigest);
        RevisionIdentity effective=RevisionIdentity.of(RevisionKind.EFFECTIVE_CONFIG,packageId+"@"+environment,effectiveDigest);
        RevisionIdentity environmentRevision=new RevisionIdentity(RevisionKind.ENVIRONMENT,environment,packageId,effectiveDigest);
        RevisionIdentity schema=RevisionIdentity.of(RevisionKind.ENGINE_SCHEMA,"embedded-engine-schema",schemaDigest);
        Object rawExecutionRevision=configuration.get("executionRevisionDigest");
        if(!(rawExecutionRevision instanceof String))rawExecutionRevision=configuration.get("packageRevision");
        RevisionIdentity executionRevision=rawExecutionRevision instanceof String revision&&!revision.isBlank()
                ?RevisionIdentity.of(RevisionKind.EXECUTION_REVISION,packageId+"@"+environment,revision):null;
        RevisionIdentity scheduleSnapshot=schedule==null?null:new RevisionIdentity(RevisionKind.SCHEDULE_SNAPSHOT,
                schedule.id,"snapshot",Long.toString(Math.max(1L,schedule.snapshotVersion)));
        RevisionSet revisions=new RevisionSet(registration,business,null,manifest,configSource,effective,
                environmentRevision,schema,scheduleSnapshot,packageSource,executionRevision);
        String selectedLoadPath=request!=null&&request.scenario!=null?request.scenario:schedule==null?null:schedule.scenario;
        Map<String,Object> selectedLoadScenario=request!=null&&request.inlineLoadScenario!=null
                ?request.inlineLoadScenario:schedule==null?null:schedule.inlineScenario;
        WorkerRequest operation=inspectionRequest(packageId,packageSnapshot,environment,
                configurationSnapshot.sourceWorkerConfigPath);
        operation.sourceOperation="execution-source-closure";
        operation.requestId=request==null?null:request.requestId;
        operation.sourceOperationPackageId=packageId;
        operation.sourceOperationEnvironment=environment;
        operation.sourceOperationRevisions=revisions;
        operation.sourceOperationValidationFingerprint=validationFingerprint;
        operation.sourceOperationExpectedExecutionRevisionDigest=executionRevision==null?null:executionRevision.revision;
        operation.sourceOperationExpectedSchemaRegistryDigest=schemaDigest;
        operation.sourceOperationExpectedManifestDigest=manifestDigest;
        operation.sourceOperationExpectedConfigurationIdentity=effectiveDigest;
        operation.sourceOperationLoadScenarioPath=selectedLoadPath;
        operation.sourceOperationInlineLoadScenario=selectedLoadScenario;
        operation.sourceExecutionSelections=sourceExecutionSelections(request,schedule);
        att.server.api.internal.WorkerInspectionArtifact.Contents captured=executeSourceOperation(packageSnapshot,operation);
        att.server.api.source.SourceManagementContracts.EffectiveResolution closure;
        byte[] compiledPlans;
        att.server.api.internal.WorkerInspectionArtifact.Lease transferLease;
        List<String> selectedSourcePaths;
        try(captured) {
            try {
                JsonNode result=JSON.readTree(captured.takeResult());
                JsonNode resolution=result!=null&&result.has("resolution")?result.get("resolution"):result;
                closure=JSON.treeToValue(resolution,att.server.api.source.SourceManagementContracts.EffectiveResolution.class);
                selectedSourcePaths=result!=null&&result.path("sourcePaths").isArray()
                        ?JSON.convertValue(result.path("sourcePaths"),List.class):List.of();
                captured.checkDeadline();
                compiledPlans=captured.takePayload();
                transferLease=captured.takeLease();
            } catch(att.server.api.internal.WorkerInspectionArtifact.ReadTimeoutException timeout) {
                throw new InspectionTimeoutException();
            } catch(Exception malformed) {
                throw new JobConflictException("ATT-SOURCE-CLOSURE-INCOMPLETE",
                        "The Worker returned an invalid selected execution closure.",malformed);
            }
        }
        boolean transferToProvenance=false;
        try {
        if(closure==null||!packageId.equals(closure.packageId)||!environment.equals(closure.environment)
                ||closure.revisions==null||closure.revisions.engineSchema==null
                ||!sameRevisionIdentity(revisions.packageRegistration,closure.revisions.packageRegistration)
                ||!sameRevisionIdentity(revisions.packageSourceRevision,closure.revisions.packageSourceRevision)
                ||!sameRevisionIdentity(revisions.businessSource,closure.revisions.businessSource)
                ||!sameRevisionIdentity(revisions.configSource,closure.revisions.configSource)
                ||!sameRevisionIdentity(revisions.scheduleSnapshot,closure.revisions.scheduleSnapshot)
                ||!sameRevisionIdentity(revisions.engineSchema,closure.revisions.engineSchema)
                ||!sameRevisionIdentity(revisions.manifest,closure.revisions.manifest)
                ||closure.effectiveFingerprint==null||closure.revisions.effectiveConfig==null
                ||!closure.effectiveFingerprint.equals(closure.revisions.effectiveConfig.revision)
                ||!sameRevisionIdentity(RevisionIdentity.of(RevisionKind.EFFECTIVE_CONFIG,
                        packageId+"@"+environment,closure.effectiveFingerprint),closure.revisions.effectiveConfig)
                ||closure.revisions.executionRevisionDigest==null
                ||executionRevision!=null&&!sameRevisionIdentity(executionRevision,closure.revisions.executionRevisionDigest))
            throw new JobConflictException("ATT-SOURCE-REVISION-STALE",
                    "The Worker returned source identities that do not match the accepted execution.");
        if(compiledPlans==null)throw new JobConflictException("ATT-SOURCE-CLOSURE-INCOMPLETE",
                "The Worker returned no compiled File Expression plan.");
        if(!closure.complete)throw new JobConflictException("ATT-SOURCE-CLOSURE-INCOMPLETE",
                "The approved Package dependency closure could not be captured completely; validate the execution again.");
        List<Map<String,Object>> dependencies=JSON.convertValue(closure.dependencies,List.class);
        SelectedExecutionSourcePaths selected=selectedExecutionSourcePaths(selectedSourcePaths,dependencies);
        LinkedHashSet<String> packageLogicalPaths=new LinkedHashSet<>(selected.packagePaths());
        LinkedHashSet<String> configLogicalPaths=new LinkedHashSet<>(selected.configPaths());
        addSutMetricsConfigPaths(configLogicalPaths,configurationSnapshot.sourceRoot,
                configurationSnapshot.sourceWorkerConfigPath,environment);
        try {
            addConfiguredGlobalConfigPath(configLogicalPaths,configurationSnapshot.sourceRoot,
                    configurationSnapshot.sourceWorkerConfigPath);
        } catch(Exception unavailable) {
            logSubmissionFailure(request == null ? null : request.requestId, "source-closure.capture", unavailable);
            throw new JobConflictException("ATT-SOURCE-REVISION-STALE",
                    "The approved Config source is unavailable.", unavailable);
        }
        if(schedule!=null) {
            addSnapshotPath(packageLogicalPaths,schedule.scenario);
            if(schedule.runInput!=null)addRequestPaths(packageLogicalPaths,JSON.convertValue(schedule.runInput,WorkerRequest.class));
        }
        addRequestPaths(packageLogicalPaths,request);
        RevisionSet acceptedRevisions=new RevisionSet(revisions.packageRegistration,revisions.businessSource,
                revisions.changeSet,revisions.manifest,revisions.configSource,closure.revisions.effectiveConfig,
                closure.revisions.environment,revisions.engineSchema,revisions.scheduleSnapshot,
                revisions.packageSourceRevision,closure.revisions.executionRevisionDigest);
        JobSourceClosureStore.SourceProvenance result=jobSourceClosures.provenance(acceptedRevisions,validationFingerprint,
                dependencies,List.copyOf(packageLogicalPaths),List.copyOf(configLogicalPaths),compiledPlans,transferLease);
        transferToProvenance=true;
        return result;
        } finally { if(!transferToProvenance&&transferLease!=null)transferLease.close(); }
    }

    private static void addSutMetricsConfigPaths(Set<String> configPaths,Path configRoot,Path configFile,
                                                  String environment) throws Exception {
        String source=Files.readString(configFile,StandardCharsets.UTF_8);
        att.config.FrameworkConfigLoader.SutMetricsRuntimeConfiguration metricsConfig=
                new att.config.FrameworkConfigLoader().loadSutMetricsRuntimeConfiguration(
                        configFile,configRoot,source);
        Map<String,String> descriptors=metricsConfig.dataSourceDescriptorDigestsByEnvironment()
                .get(environment.toLowerCase(java.util.Locale.ROOT));
        if(descriptors!=null)configPaths.addAll(descriptors.keySet());
    }

    /** Shared path-set assembly for the draft handoff and canonical admission provenance. */
    private static SelectedExecutionSourcePaths selectedExecutionSourcePaths(List<String> sourcePaths,
            List<Map<String,Object>> dependencies) {
        LinkedHashSet<String> packagePaths=new LinkedHashSet<>(),configPaths=new LinkedHashSet<>();
        if(sourcePaths!=null)packagePaths.addAll(sourcePaths);
        if(dependencies!=null)for(Map<String,Object> dependency:dependencies) {
            Object raw=dependency.get("canonicalPath"),kind=dependency.get("kind");
            if(raw instanceof String path&&!path.isBlank()) {
                if("HELPER".equals(kind)||"ENVIRONMENT_BINDING".equals(kind))configPaths.add(path);
                else packagePaths.add(path);
            }
        }
        return new SelectedExecutionSourcePaths(List.copyOf(packagePaths),List.copyOf(configPaths));
    }

    private static void addConfiguredGlobalConfigPath(Set<String> configPaths,Path configRoot,Path configFile) throws Exception {
        Path canonicalConfig=configFile.toRealPath();
        configPaths.add(configRoot.toRealPath().relativize(canonicalConfig).toString().replace(java.io.File.separatorChar,'/'));
    }

    private record SelectedExecutionSourcePaths(List<String> packagePaths,List<String> configPaths) { }

    private static final String LIVE_SOURCE_APPROVAL_SCHEMA="att-live-source-approval/v1";

    /**
     * The server retains selected logical paths in the draft handoff for the Phase 3 verifier.
     * Public draft views omit those path lists so validation does not reveal selected Testdata,
     * Debug sidecar, or other source names through the preview response.
     */
    static Map<String,Object> publicLiveSourceApprovalView(Map<String,Object> handoff,boolean sensitive) {
        if(handoff==null)return null;
        if(!LIVE_SOURCE_APPROVAL_SCHEMA.equals(handoff.get("schemaVersion"))
                ||!Boolean.FALSE.equals(handoff.get("dispatchable")))
            return unavailableLiveSourceApproval("ATT-SOURCE-APPROVAL-UNAVAILABLE",
                    "The live-source approval identity is unavailable.");
        Object rawStatus=handoff.get("status");
        if("unavailable".equals(rawStatus)) {
            Map<String,Object> view=new LinkedHashMap<>();view.put("schemaVersion",LIVE_SOURCE_APPROVAL_SCHEMA);
            view.put("status","unavailable");view.put("dispatchable",Boolean.FALSE);
            view.put("diagnostic",publicLiveApprovalDiagnostic(handoff.get("diagnostic")));
            return Collections.unmodifiableMap(view);
        }
        if(!"validated".equals(rawStatus)||!(handoff.get("identity") instanceof Map<?,?> rawIdentity))
            return unavailableLiveSourceApproval("ATT-SOURCE-APPROVAL-UNAVAILABLE",
                    "The live-source approval identity is unavailable.");
        Map<String,Object> identity=new LinkedHashMap<>();
        rawIdentity.forEach((key,value)->{if(key instanceof String name)identity.put(name,value);});
        if(!LiveSourceIdentity.VERSION.equals(identity.get("schemaVersion"))
                ||!(identity.get("sourceDigest") instanceof String sourceDigest)
                ||!sourceDigest.matches("[a-f0-9]{64}")
                ||!(identity.get("definitionDigest") instanceof String definitionDigest)
                ||!definitionDigest.matches("[a-f0-9]{64}")
                ||!(identity.get("executionFingerprint") instanceof String executionFingerprint)
                ||!executionFingerprint.matches("[a-f0-9]{64}"))
            return unavailableLiveSourceApproval("ATT-SOURCE-APPROVAL-UNAVAILABLE",
                    "The live-source approval identity is unavailable.");
        identity.remove("packageLogicalPaths");identity.remove("configLogicalPaths");
        if(sensitive) {
            identity.remove("definitionDigest");
            identity.remove("executionFingerprint");
        }
        Map<String,Object> view=new LinkedHashMap<>();view.put("schemaVersion",LIVE_SOURCE_APPROVAL_SCHEMA);
        view.put("status","validated");view.put("dispatchable",Boolean.FALSE);
        view.put("identity",Collections.unmodifiableMap(identity));
        return Collections.unmodifiableMap(view);
    }

    private static Map<String,Object> publicLiveApprovalDiagnostic(Object rawDiagnostic) {
        if(!(rawDiagnostic instanceof Map<?,?> diagnostic))
            return Map.of("code","ATT-SOURCE-APPROVAL-UNAVAILABLE",
                    "summary","Live-source approval is unavailable; retry validation.");
        Object rawCode=diagnostic.get("code"),rawSummary=diagnostic.get("summary");
        String code=rawCode instanceof String value&&value.matches("[A-Z0-9-]{1,128}")
                ?value:"ATT-SOURCE-APPROVAL-UNAVAILABLE";
        String summary=rawSummary instanceof String value&&value.length()<=512
                ?value:"Live-source approval is unavailable; retry validation.";
        return Map.of("code",code,"summary",summary);
    }

    private Map<String,Object> liveSourceApproval(PackageRegistry.Snapshot registry,String expectedRegistryRevision,
            String packageId,String environment,Object validatedConfiguration,
            String principal,Instant expiresAt,JsonNode normalizedDefinition,WorkerRequest executionRequest,
            LiveApprovalValidation validation) {
        String stage="reading trusted source context";
        try {
            String definitionDigest=LiveSourceIdentity.definitionDigest(normalizedDefinition);
            String validationInputDigest=liveApprovalRequestDigest(validation==null?null:validation.request());
            String closureInputDigest=liveApprovalRequestDigest(executionRequest);
            if(!(validatedConfiguration instanceof Map<?,?> rawConfiguration))
                throw new LiveSourceApprovalUnavailable("ATT-SOURCE-APPROVAL-UNAVAILABLE",
                        "The validated draft did not retain effective configuration identity.");
            @SuppressWarnings("unchecked") Map<String,Object> priorConfiguration=(Map<String,Object>)rawConfiguration;
            ResolvedLiveSourceContext context=resolveLiveSourceContext(registry,packageId,environment);
            if(expectedRegistryRevision==null||!expectedRegistryRevision.equals(context.packageRegistryRevision()))
                throw new LiveSourceApprovalUnavailable("ATT-SOURCE-REGISTRY-STALE",
                        "Package registry changed after the execution draft was validated.");
            stage="checking trusted source context";validateLiveSourceContext(context);
            stage="resolving the live effective configuration";
            // The legacy draft revision is a preview freshness token, not an approval
            // identity. Compare the semantic configuration inputs, then use #448's live
            // execution revision only as the Worker read-freshness fence for the closure.
            Map<String,Object> liveConfiguration=resolveLiveExecutionConfiguration(context,environment,null);
            requireSameLiveApprovalConfiguration(priorConfiguration,liveConfiguration);
            if(!java.util.Objects.equals(context.packageId(),liveConfiguration.get("packageId"))
                    ||!java.util.Objects.equals(context.environment(),liveConfiguration.get("environment")))
                throw new LiveSourceApprovalUnavailable("ATT-SOURCE-EXECUTION-REVISION-STALE",
                        "The live effective configuration does not match the trusted Package and Environment context.");
            String liveExecutionRevision=requiredLiveApprovalDigest(liveConfiguration,"executionRevisionDigest");
            String schemaDigest=requiredLiveApprovalDigest(liveConfiguration,"schemaRegistryDigest");
            if(context.workerSchemaRegistryDigest()==null||!context.workerSchemaRegistryDigest().equals(schemaDigest))
                throw new LiveSourceApprovalUnavailable("ATT-SOURCE-SCHEMA-IDENTITY-MISMATCH",
                        "The validation Worker schema does not match the trusted server context.");
            RevisionSet revisions=liveApprovalRevisions(context,liveConfiguration,liveExecutionRevision);

            // The first closure supplies the exact selected path list. Digest it, then repeat
            // semantic closure validation between observations and require the same paths.
            stage="resolving the first selected dependency closure";
            LiveSourceClosure first=resolveLiveSourceClosure(context,revisions,liveConfiguration,
                    liveExecutionRevision,executionRequest);
            stage="digesting the first selected dependency closure";
            SelectedLiveSourcePaths firstPaths=selectedLiveSourcePaths(first,context,executionRequest);
            String before=LiveSourceIdentity.sourceDigest(context,firstPaths.packagePaths(),firstPaths.configPaths());
            stage="validating the execution input against the live source";
            validateLiveApprovalInput(context,validation,executionRequest,liveExecutionRevision,
                    normalizedDefinition,definitionDigest,validationInputDigest,closureInputDigest);
            stage="resolving the repeated selected dependency closure";
            LiveSourceClosure verified=resolveLiveSourceClosure(context,revisions,liveConfiguration,
                    liveExecutionRevision,executionRequest);
            stage="checking the repeated selected dependency closure";
            SelectedLiveSourcePaths verifiedPaths=selectedLiveSourcePaths(verified,context,executionRequest);
            if(!firstPaths.equals(verifiedPaths)||!java.util.Objects.equals(first.plans(),verified.plans())
                    ||!java.util.Objects.equals(first.resolution().effectiveFingerprint,
                            verified.resolution().effectiveFingerprint)
                    ||!sameRevisionIdentity(first.resolution().revisions.environment,
                            verified.resolution().revisions.environment))
                throw new LiveSourceIdentity.StaleLiveSourceException(
                        "Selected dependency closure changed while validating the execution draft");
            String after=LiveSourceIdentity.sourceDigest(context,verifiedPaths.packagePaths(),verifiedPaths.configPaths());
            stage="binding the validated execution identity";
            if(!definitionDigest.equals(LiveSourceIdentity.definitionDigest(normalizedDefinition))
                    ||!validationInputDigest.equals(liveApprovalRequestDigest(validation.request()))
                    ||!closureInputDigest.equals(liveApprovalRequestDigest(executionRequest)))
                throw new LiveSourceApprovalUnavailable("ATT-SOURCE-EXECUTION-REVISION-STALE",
                        "The validated execution input changed during live-source review.");
            validateLiveSourceContext(context);
            LiveSourceIdentity.ValidatedExecutionIdentity identity=LiveSourceIdentity.bind(context,principal,
                    normalizedDefinition,expiresAt,verifiedPaths.packagePaths(),verifiedPaths.configPaths(),before,after);
            if(!expiresAt.isAfter(clock.instant()))
                throw new LiveSourceApprovalUnavailable("ATT-SOURCE-APPROVAL-UNAVAILABLE",
                        "The draft expired during live-source validation; validate it again.");
            Map<String,Object> handoff=new LinkedHashMap<>();
            handoff.put("schemaVersion",LIVE_SOURCE_APPROVAL_SCHEMA);handoff.put("status","validated");
            handoff.put("dispatchable",Boolean.FALSE);handoff.put("identity",identity.handoffView());
            handoff.put("executionRevisionDigest",liveExecutionRevision);
            if(verified.plans()!=null)handoff.put("casePlans",verified.plans());
            return Collections.unmodifiableMap(handoff);
        } catch(LiveSourceApprovalUnavailable unavailable) {
            logLiveSourceApprovalUnavailable(stage,unavailable);
            return unavailableLiveSourceApproval(unavailable.code,unavailable.getMessage());
        } catch(StaleCursorException stale) {
            logLiveSourceApprovalUnavailable(stage,stale);
            return unavailableLiveSourceApproval("ATT-SOURCE-EXECUTION-REVISION-STALE",
                    "Trusted Package registration or Global Config roots changed while "+stage+".");
        } catch(LiveSourceIdentity.StaleLiveSourceException stale) {
            logLiveSourceApprovalUnavailable(stage,stale);
            return unavailableLiveSourceApproval("ATT-SOURCE-EXECUTION-REVISION-STALE",
                    "Selected live source changed during validation: "+stale.getMessage());
        } catch(InspectionCapacityException unavailable) {
            return unavailableLiveSourceApproval("ATT-SOURCE-APPROVAL-UNAVAILABLE",
                    "The bounded validation Worker is at capacity; retry validation.");
        } catch(InspectionTimeoutException unavailable) {
            return unavailableLiveSourceApproval("ATT-SOURCE-APPROVAL-UNAVAILABLE",
                    "Selected dependency validation timed out; retry validation.");
        } catch(DraftValidationException rejected) {
            logLiveSourceApprovalUnavailable(stage,rejected);
            return unavailableLiveSourceApproval("ATT-SOURCE-EXECUTION-REVISION-STALE",
                    "Canonical live validation rejected the selected execution input under the current source.");
        } catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            logLiveSourceApprovalUnavailable(stage,interrupted);
            return unavailableLiveSourceApproval("ATT-SOURCE-APPROVAL-UNAVAILABLE",
                    "Live-source validation was interrupted; retry validation.");
        } catch(Exception unavailable) {
            logLiveSourceApprovalUnavailable(stage,unavailable);
            return unavailableLiveSourceApproval("ATT-SOURCE-APPROVAL-UNAVAILABLE",
                    "The live-source approval could not be validated while "+stage+".");
        }
    }

    private static void logLiveSourceApprovalUnavailable(String stage,Throwable failure) {
        java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning(
                "Live-source approval unavailable at stage="+stage+" cause="
                        +(failure==null?"unknown":failure.getClass().getSimpleName()));
    }

    private static Map<String,Object> unavailableLiveSourceApproval(String code,String summary) {
        Map<String,Object> diagnostic=Map.of("code",code,"summary",summary);
        Map<String,Object> result=new LinkedHashMap<>();result.put("schemaVersion",LIVE_SOURCE_APPROVAL_SCHEMA);
        result.put("status","unavailable");result.put("dispatchable",Boolean.FALSE);result.put("diagnostic",diagnostic);
        return Collections.unmodifiableMap(result);
    }

    private static void requireSameLiveApprovalConfiguration(Map<String,Object> validated,Map<String,Object> live)
            throws LiveSourceApprovalUnavailable {
        for(String key:List.of("packageId","environment","manifestDigest","globalDigest",
                "configurationIdentity","schemaRegistryDigest")) {
            if(!validated.containsKey(key)||!live.containsKey(key)
                    ||!java.util.Objects.equals(validated.get(key),live.get(key)))
                throw new LiveSourceApprovalUnavailable("ATT-SOURCE-EXECUTION-REVISION-STALE",
                        "Live Package or Config identity differs from the validated execution draft.");
        }
    }

    private static String requiredLiveApprovalDigest(Map<String,Object> configuration,String key)
            throws LiveSourceApprovalUnavailable {
        Object value=configuration.get(key);
        if(!(value instanceof String digest)||!digest.matches("[a-f0-9]{64}"))
            throw new LiveSourceApprovalUnavailable("ATT-SOURCE-APPROVAL-UNAVAILABLE",
                    "The live validation context is missing a required source identity.");
        return digest;
    }

    private static RevisionSet liveApprovalRevisions(ResolvedLiveSourceContext context,
            Map<String,Object> configuration,String executionRevision) throws LiveSourceApprovalUnavailable {
        String packageId=context.packageId(),environment=context.environment();
        String manifest=requiredLiveApprovalDigest(configuration,"manifestDigest");
        String global=requiredLiveApprovalDigest(configuration,"globalDigest");
        String schema=requiredLiveApprovalDigest(configuration,"schemaRegistryDigest");
        return new RevisionSet(
                RevisionIdentity.of(RevisionKind.PACKAGE_REGISTRATION,packageId,context.packageRegistryRevision()),
                null,null,
                RevisionIdentity.of(RevisionKind.PACKAGE_MANIFEST,packageId,manifest),
                RevisionIdentity.of(RevisionKind.CONFIG_SOURCE,SourceRevisionDomains.CENTRAL_SCOPE_ID,global),
                null,
                null,
                RevisionIdentity.of(RevisionKind.ENGINE_SCHEMA,"embedded-engine-schema",schema),
                null,null,
                RevisionIdentity.of(RevisionKind.EXECUTION_REVISION,packageId+"@"+environment,executionRevision));
    }

    private LiveSourceClosure resolveLiveSourceClosure(ResolvedLiveSourceContext context,RevisionSet revisions,
            Map<String,Object> configuration,String executionRevision,WorkerRequest selection) throws Exception {
        return consumeLiveClosure(context,revisions,configuration,executionRevision,selection,
                (closure,payload,contents)->closure);
    }

    @FunctionalInterface
    private interface LiveClosureConsumer<T> {
        T accept(LiveSourceClosure closure,byte[] plans,att.server.api.internal.WorkerInspectionArtifact.Contents contents) throws Exception;
    }

    PinnedExecutionConfiguration managedCaseConfiguration(ManagedCaseInput validatedCase,String requestedEnvironment,
            Map<String,Object> retainedConfiguration,String expectedExecutionRevisionDigest) throws Exception {
        var context=validatedCase.context();
        if(retainedConfiguration==null||expectedExecutionRevisionDigest==null
                ||!context.environment().equals(requestedEnvironment))throw new StaleDraftException();
        String selection=switch(String.valueOf(retainedConfiguration.get("environmentOrigin"))) {
            case "global","package","runtime-default" -> null;
            case "request","context","scenario" -> requestedEnvironment;
            default -> throw new StaleDraftException();
        };
        var evidence=resolveLiveExecutionConfiguration(context,selection,expectedExecutionRevisionDigest);
        if(!sameConfigurationEvidence(retainedConfiguration,evidence))throw new StaleDraftException();
        // Live paths are inspection inputs only. No legacy execution revision was pinned.
        return new PinnedExecutionConfiguration(evidence,context.globalConfigPath(),context.globalConfigRoot(),
                context.globalConfigPath(),null,null);
    }

    private PinnedExecutionConfiguration jobOwnedExecutionConfiguration(ResolvedLiveSourceContext context,
            LiveSourceIdentity.ValidatedExecutionIdentity approval,String requestedEnvironment,
            Map<String,Object> retainedConfiguration,String expectedExecutionRevisionDigest) throws Exception {
        if(retainedConfiguration==null||expectedExecutionRevisionDigest==null)
            throw new StaleDraftException();
        verifyJobOwnedApproval(context,approval);
        String selection=switch(String.valueOf(retainedConfiguration.get("environmentOrigin"))) {
            case "global","package","runtime-default" -> null;
            case "request","context","scenario" -> requestedEnvironment;
            default -> throw new StaleDraftException();
        };
        Map<String,Object> evidence=resolveLiveExecutionConfiguration(context,selection,
                expectedExecutionRevisionDigest);
        requireSameLiveApprovalConfiguration(retainedConfiguration,evidence);
        if(!approval.packageId().equals(evidence.get("packageId"))
                ||!approval.environment().equals(evidence.get("environment")))
            throw new StaleDraftException();
        return new PinnedExecutionConfiguration(evidence,context.globalConfigPath(),context.globalConfigRoot(),
                context.globalConfigPath(),null,null);
    }

    private void verifyJobOwnedApproval(ResolvedLiveSourceContext context,
            LiveSourceIdentity.ValidatedExecutionIdentity approval) throws Exception {
        LiveSourceIdentity.requireNotExpired(approval,clock.instant());
        LiveSourceIdentity.verifyContextBinding(approval,context);
        if(!approval.executionFingerprint().equals(LiveSourceIdentity.executionFingerprint(approval)))
            throw new StaleDraftException();
        String current=LiveSourceIdentity.sourceDigest(context,approval.packageLogicalPaths(),
                approval.configLogicalPaths());
        if(!approval.sourceDigest().equals(current))throw new StaleDraftException();
    }

    JobSourceClosureStore.SourceProvenance managedCaseProvenance(ManagedCaseInput accepted,
            Map<String,Object> configuration,WorkerRequest request) throws Exception {
        var context=accepted.context();
        String revision=request.expectedExecutionRevisionDigest;
        if(!accepted.spec().revision().equals(revision))throw new StaleDraftException();
        return consumeLiveClosure(context,liveApprovalRevisions(context,configuration,revision),configuration,revision,request,
                (closure,payload,contents)->{
                    var paths=selectedLiveSourcePaths(closure,context,request);
                    if(!paths.packagePaths().equals(accepted.approval().packageLogicalPaths())
                            ||!paths.configPaths().equals(accepted.approval().configLogicalPaths())
                            ||!accepted.plans().equals(closure.plans()))throw new StaleDraftException();
                    validateLiveSourceContext(context);
                    List<Map<String,Object>> dependencies=JSON.convertValue(closure.resolution().dependencies,List.class);
                    var lease=contents.takeLease();
                    try {
                        return jobSourceClosures.provenance(closure.resolution().revisions,revision,dependencies,
                                paths.packagePaths(),paths.configPaths(),payload,lease);
                    } catch(RuntimeException failure) {
                        if(lease!=null)lease.close();
                        throw failure;
                    }
                });
    }

    private JobSourceClosureStore.SourceProvenance jobOwnedSourceProvenance(ResolvedLiveSourceContext context,
            LiveSourceIdentity.ValidatedExecutionIdentity approval,Map<String,Object> configuration,
            WorkerRequest request) throws Exception {
        String revision=request.expectedExecutionRevisionDigest;
        if(revision==null||revision.isBlank())throw new StaleDraftException();
        verifyJobOwnedApproval(context,approval);
        RevisionSet revisions=liveApprovalRevisions(context,configuration,revision);
        return consumeLiveClosure(context,revisions,configuration,revision,request,(closure,payload,contents)->{
            SelectedLiveSourcePaths paths=selectedLiveSourcePaths(closure,context,request);
            if(!paths.packagePaths().equals(approval.packageLogicalPaths())
                    ||!paths.configPaths().equals(approval.configLogicalPaths()))
                throw new StaleDraftException();
            verifyJobOwnedApproval(context,approval);
            @SuppressWarnings("unchecked") List<Map<String,Object>> dependencies=
                    JSON.convertValue(closure.resolution().dependencies,List.class);
            return new JobSourceClosureStore.SourceProvenance(closure.resolution().revisions,revision,
                    dependencies,paths.packagePaths(),paths.configPaths(),null,null);
        });
    }

    private <T> T consumeLiveClosure(ResolvedLiveSourceContext context,RevisionSet revisions,
            Map<String,Object> configuration,String executionRevision,WorkerRequest selection,
            LiveClosureConsumer<T> consumer) throws Exception {
        WorkerRequest operation=liveInspectionRequest(context);
        operation.sourceOperation="execution-source-closure";
        operation.sourceOperationPackageId=context.packageId();operation.sourceOperationEnvironment=context.environment();
        operation.sourceOperationRevisions=revisions;
        operation.sourceOperationExpectedExecutionRevisionDigest=executionRevision;
        operation.sourceOperationExpectedSchemaRegistryDigest=context.workerSchemaRegistryDigest();
        operation.sourceOperationExpectedManifestDigest=requiredLiveApprovalDigest(configuration,"manifestDigest");
        operation.sourceOperationExpectedConfigurationIdentity=requiredLiveApprovalDigest(configuration,"configurationIdentity");
        operation.sourceOperationLoadScenarioPath=selection==null?null:selection.scenario;
        operation.sourceOperationInlineLoadScenario=selection==null?null:selection.inlineLoadScenario;
        operation.sourceExecutionSelections=sourceExecutionSelections(selection,null);
        validateLiveSourceContext(context);
        try(att.server.api.internal.WorkerInspectionArtifact.Contents contents=executeSourceOperation(context.packageRoot(),operation)) {
            JsonNode result=JSON.readTree(contents.takeResult());
            JsonNode resolution=result!=null&&result.has("resolution")?result.get("resolution"):result;
            att.server.api.source.SourceManagementContracts.EffectiveResolution closure=
                    JSON.treeToValue(resolution,att.server.api.source.SourceManagementContracts.EffectiveResolution.class);
            JsonNode rawPaths=result==null?null:result.get("sourcePaths");
            if(rawPaths==null||!rawPaths.isArray())
                throw new LiveSourceApprovalUnavailable("ATT-SOURCE-CLOSURE-INCOMPLETE",
                        "The validation Worker did not return selected Package source paths.");
            List<String> paths=new ArrayList<>();
            for(JsonNode path:rawPaths) {
                if(!path.isTextual())throw new LiveSourceApprovalUnavailable("ATT-SOURCE-CLOSURE-INCOMPLETE",
                        "The validation Worker returned an invalid selected source path list.");
                paths.add(path.asText());
            }
            contents.checkDeadline();
            verifyLiveSourceClosure(context,revisions,closure,executionRevision);
            validateLiveSourceContext(context);
            boolean caseSelection=selection!=null&&"run".equals(selection.command)
                    &&selection.caseIds!=null&&!selection.caseIds.isEmpty()
                    &&!Boolean.TRUE.equals(selection.diagnosticMode);
            byte[] payload=caseSelection?contents.takePayload():null;
            CasePlans plans=caseSelection?CasePlans.from(payload):null;
            contents.checkDeadline();
            return consumer.accept(new LiveSourceClosure(closure,List.copyOf(paths),plans),payload,contents);
        }
    }

    private static void verifyLiveSourceClosure(ResolvedLiveSourceContext context,RevisionSet expected,
            att.server.api.source.SourceManagementContracts.EffectiveResolution closure,String executionRevision)
            throws LiveSourceApprovalUnavailable {
        if(closure==null||closure.revisions==null||!closure.complete
                ||closure.effectiveFingerprint==null||!closure.effectiveFingerprint.matches("[a-f0-9]{64}"))
            throw new LiveSourceApprovalUnavailable("ATT-SOURCE-CLOSURE-INCOMPLETE",
                    "The Worker did not return a complete selected execution dependency closure.");
        if(!java.util.Objects.equals(context.packageId(),closure.packageId)
                ||!java.util.Objects.equals(context.environment(),closure.environment))
            throw new LiveSourceApprovalUnavailable("ATT-SOURCE-EXECUTION-REVISION-STALE",
                    "The selected closure resolved a different Package or Environment than the trusted context.");
        if(!sameRevisionIdentity(expected.packageRegistration,closure.revisions.packageRegistration))
            throw new LiveSourceApprovalUnavailable("ATT-SOURCE-REGISTRY-STALE",
                    "Package registration changed while resolving the selected dependency closure.");
        if(!sameRevisionIdentity(expected.configSource,closure.revisions.configSource)
                ||!sameRevisionIdentity(expected.manifest,closure.revisions.manifest))
            throw new LiveSourceApprovalUnavailable("ATT-SOURCE-EXECUTION-REVISION-STALE",
                    "Live Package or Config identity changed while resolving the selected dependency closure.");
        if(!sameRevisionIdentity(expected.engineSchema,closure.revisions.engineSchema))
            throw new LiveSourceApprovalUnavailable("ATT-SOURCE-SCHEMA-IDENTITY-MISMATCH",
                    "The selected closure used a different Worker schema identity than the trusted context.");
        if(!validLiveEnvironmentRevision(context,closure.revisions.environment))
            throw new LiveSourceApprovalUnavailable("ATT-SOURCE-CLOSURE-INCOMPLETE",
                    "The selected closure did not return a valid Environment identity.");
        if(closure.revisions.effectiveConfig==null
                ||!closure.effectiveFingerprint.equals(closure.revisions.effectiveConfig.revision))
            throw new LiveSourceApprovalUnavailable("ATT-SOURCE-CLOSURE-INCOMPLETE",
                    "The selected closure returned inconsistent effective dependency identities.");
        if(closure.revisions.executionRevisionDigest==null
                ||!executionRevision.equals(closure.revisions.executionRevisionDigest.revision))
            throw new LiveSourceApprovalUnavailable("ATT-SOURCE-EXECUTION-REVISION-STALE",
                    "Live Package source changed while resolving the selected dependency closure.");
        if(closure.dependencies==null||closure.dependencies.stream().anyMatch(dependency->dependency==null
                ||dependency.certainty==att.server.api.source.SourceManagementContracts.ReferenceCertainty.UNKNOWN))
            throw new LiveSourceApprovalUnavailable("ATT-SOURCE-CLOSURE-INCOMPLETE",
                    "The selected execution closure contains unresolved dependencies.");
    }

    private static boolean validLiveEnvironmentRevision(ResolvedLiveSourceContext context,
            att.server.api.source.SourceManagementContracts.RevisionIdentity revision) {
        return revision!=null&&revision.kind==RevisionKind.ENVIRONMENT
                &&java.util.Objects.equals(revision.scopeId,context.environment())
                &&java.util.Objects.equals(revision.qualifier,context.packageId())
                &&revision.revision!=null&&revision.revision.matches("[a-f0-9]{64}");
    }

    private SelectedLiveSourcePaths selectedLiveSourcePaths(LiveSourceClosure closure,
            ResolvedLiveSourceContext context,WorkerRequest request) throws Exception {
        @SuppressWarnings("unchecked") List<Map<String,Object>> dependencies=
                JSON.convertValue(closure.resolution().dependencies,List.class);
        SelectedExecutionSourcePaths selected=selectedExecutionSourcePaths(closure.selectedSourcePaths(),dependencies);
        LinkedHashSet<String> packagePaths=new LinkedHashSet<>(selected.packagePaths());
        LinkedHashSet<String> configPaths=new LinkedHashSet<>(selected.configPaths());
        addSutMetricsConfigPaths(configPaths,context.globalConfigRoot(),context.globalConfigPath(),context.environment());
        Path canonicalConfigRoot=context.globalConfigRoot().toRealPath();
        Path canonicalConfig=context.globalConfigPath().toRealPath();
        if(!canonicalConfig.startsWith(canonicalConfigRoot)||canonicalConfig.equals(canonicalConfigRoot))
            throw new LiveSourceApprovalUnavailable("ATT-SOURCE-CLOSURE-INCOMPLETE",
                    "The configured Global Config path is outside its trusted root.");
        addConfiguredGlobalConfigPath(configPaths,canonicalConfigRoot,canonicalConfig);
        addRequestPaths(packagePaths,request);
        if(packagePaths.isEmpty())throw new LiveSourceApprovalUnavailable("ATT-SOURCE-CLOSURE-INCOMPLETE",
                "The selected execution closure did not include any Package source paths.");
        return new SelectedLiveSourcePaths(packagePaths.stream().sorted().toList(),configPaths.stream().sorted().toList());
    }

    private record LiveSourceClosure(att.server.api.source.SourceManagementContracts.EffectiveResolution resolution,
                                     List<String> selectedSourcePaths,CasePlans plans) { }
    private record SelectedLiveSourcePaths(List<String> packagePaths,List<String> configPaths) { }
    private static final class LiveSourceApprovalUnavailable extends Exception {
        final String code;
        LiveSourceApprovalUnavailable(String code,String summary){super(summary);this.code=code;}
    }

    private record LiveApprovalValidation(WorkerRequest request,String normalizedField,JsonNode expectedNormalized,
                                          Map<String,Object> visiblePreview) {
        LiveApprovalValidation {
            request=request==null?null:JSON.convertValue(JSON.valueToTree(request),WorkerRequest.class);
            expectedNormalized=expectedNormalized==null?null:expectedNormalized.deepCopy();
            visiblePreview=visiblePreview==null?null:deepMap(visiblePreview);
        }
    }

    private static LiveApprovalValidation liveApprovalValidation(WorkerRequest request,String normalizedField,
            JsonNode expectedNormalized,Map<String,Object> visiblePreview) {
        return new LiveApprovalValidation(request,normalizedField,expectedNormalized,visiblePreview);
    }

    private static LiveApprovalValidation debugLiveApprovalValidation(DebugDraft draft) {
        WorkerRequest request=new WorkerRequest();request.command="inspect";request.inspectionAction="debug-input";
        request.inspectionType=draft.targetType;request.inspectionTargetId=draft.targetId;
        request.inlineDebugInput=new LinkedHashMap<>(draft.scheduleInput);
        return liveApprovalValidation(request,"normalizedInput",JSON.valueToTree(draft.input),draft.preview);
    }

    private static LiveApprovalValidation runLiveApprovalValidation(RunDraft draft) throws Exception {
        if(draft.resourceDebugDraft!=null)return debugLiveApprovalValidation(draft.resourceDebugDraft);
        WorkerRequest request=JSON.treeToValue(draft.workerInput,WorkerRequest.class);
        request.command="inspect";
        String normalizedField=null;
        if(draft.workerInput.path("nativeCaseDefinitionId").isTextual())request.inspectionAction="native-run-input";
        else if(draft.workerInput.path("nativeSuiteDefinitionIds").isArray())request.inspectionAction="native-suite-input";
        else request.inspectionAction="run-input";
        Map<String,Object> visiblePreview=draft.preview;
        if(draft.workerInput.path("nativeSuiteRetry").isObject()) {
            // Retry lineage is server-derived from the owned completed Job. Native Suite
            // inspection returns the selected Cases and their source identities, not this metadata.
            visiblePreview=new LinkedHashMap<>(draft.preview);
            visiblePreview.remove("retryLineage");visiblePreview.remove("retrySourcePolicy");
        }
        return liveApprovalValidation(request,normalizedField,null,visiblePreview);
    }

    private static String liveApprovalRequestDigest(WorkerRequest request) throws IOException {
        if(request==null)throw new IOException("Live validation request is unavailable");
        return LiveSourceIdentity.definitionDigest(JSON.valueToTree(request));
    }

    private WorkerRequest trustedLiveApprovalValidationRequest(ResolvedLiveSourceContext context,
            WorkerRequest source,String executionRevision) throws Exception {
        if(source==null||source.inspectionAction==null||source.inspectionAction.isBlank())
            throw new LiveSourceApprovalUnavailable("ATT-SOURCE-APPROVAL-UNAVAILABLE",
                    "The canonical live validation request is unavailable.");
        WorkerRequest request=JSON.convertValue(JSON.valueToTree(source),WorkerRequest.class);
        WorkerRequest livePolicy=liveInspectionRequest(context);
        request.protocolVersion=WorkerRequest.PROTOCOL_V1;
        request.command="inspect";
        request.jobId="I"+UUID.randomUUID().toString().replace("-","");request.requestId=request.jobId;
        request.packageRoot=livePolicy.packageRoot;request.config=livePolicy.config;
        request.environment=livePolicy.environment;request.registeredPackageId=livePolicy.registeredPackageId;
        request.packageRegistryRevision=livePolicy.packageRegistryRevision;request.inspectionSourceRole=livePolicy.inspectionSourceRole;
        request.inspectionSharedConfiguration=livePolicy.inspectionSharedConfiguration;
        request.maxResponseBytes=livePolicy.maxResponseBytes;request.maxSourceBytes=livePolicy.maxSourceBytes;
        request.safeTextSources=livePolicy.safeTextSources;request.externalTextSources=livePolicy.externalTextSources;
        request.externalSourceRoots=livePolicy.externalSourceRoots;
        request.sourceBrowsingEnabled=livePolicy.sourceBrowsingEnabled;request.sourceBrowsingPolicy=livePolicy.sourceBrowsingPolicy;
        request.sourceDenyGlobs=livePolicy.sourceDenyGlobs;request.redactionEnabled=livePolicy.redactionEnabled;
        request.sensitivePaths=livePolicy.sensitivePaths;request.sensitiveFieldPatterns=livePolicy.sensitiveFieldPatterns;
        request.inspectionSourceRevision=executionRevision;
        request.expectedSchemaRegistryDigest=livePolicy.expectedSchemaRegistryDigest;
        request.setExpectedExecutionRevisionDigest(executionRevision);
        request.configurationProvenance=null;
        request.sourceSnapshotArchivePath=null;request.sourceSnapshotArchiveSha256=null;
        request.sourceSnapshotDirectory=null;request.sourceSnapshotConfigPath=null;
        request.managedSourceHandle=null;request.managedSourceDigest=null;request.managedFilePlansSha256=null;
        request.sourceOperation=null;request.sourceOperationArtifactDirectory=null;
        request.sourceOperationPackageId=null;request.sourceOperationEnvironment=null;
        request.sourceOperationRevisions=null;request.sourceOperationValidationFingerprint=null;
        request.sourceOperationExpectedExecutionRevisionDigest=null;
        request.sourceOperationExpectedSchemaRegistryDigest=null;request.sourceOperationExpectedManifestDigest=null;
        request.sourceOperationExpectedConfigurationIdentity=null;request.sourceOperationExpectedEffectiveFingerprint=null;
        request.sourceOperationBaselineConfigPath=null;request.sourceOperationWorkbookPath=null;
        request.sourceExecutionSelections=null;request.sourceOperationLoadScenarioPath=null;
        request.sourceOperationInlineLoadScenario=null;
        return applyWorkerPolicy(request);
    }

    private Map<String,Object> validateLiveApprovalInput(ResolvedLiveSourceContext context,
            LiveApprovalValidation validation,WorkerRequest executionRequest,String executionRevision,
            JsonNode normalizedDefinition,String definitionDigest,String validationInputDigest,
            String closureInputDigest) throws Exception {
        if(validation==null||validation.request()==null)
            throw new LiveSourceApprovalUnavailable("ATT-SOURCE-APPROVAL-UNAVAILABLE",
                    "The canonical live validation input is unavailable.");
        WorkerRequest request=trustedLiveApprovalValidationRequest(context,validation.request(),executionRevision);
        String canonicalRequestDigest=liveApprovalRequestDigest(request);
        Map<String,Object> livePreview;
        try { livePreview=executeLiveInspection(context,request); }
        catch(InspectionValidationException|InspectionConfigurationException|DraftValidationException rejected) {
            throw new LiveSourceApprovalUnavailable("ATT-SOURCE-EXECUTION-REVISION-STALE",
                    "Canonical live validation rejected the execution input under the current source.");
        }
        if(!canonicalRequestDigest.equals(liveApprovalRequestDigest(request)))
            throw new LiveSourceApprovalUnavailable("ATT-SOURCE-EXECUTION-REVISION-STALE",
                    "The canonical live validation request changed while it was being inspected.");
        Object rawRevision=livePreview.get("revisionDigest");
        if(!(rawRevision instanceof String revision)||!executionRevision.equals(revision))
            throw new LiveSourceApprovalUnavailable("ATT-SOURCE-EXECUTION-REVISION-STALE",
                    "The source changed during canonical live execution-input validation.");
        if(validation.normalizedField()!=null) {
            Object rawNormalized=livePreview.get(validation.normalizedField());
            if(validation.expectedNormalized()==null||rawNormalized==null
                    ||!validation.expectedNormalized().equals(JSON.valueToTree(rawNormalized)))
                throw new LiveSourceApprovalUnavailable("ATT-SOURCE-EXECUTION-REVISION-STALE",
                        "The legacy draft normalization differs from canonical validation on the current live source.");
        }
        if(validation.visiblePreview()==null||!sameLiveApprovalPreview(validation.visiblePreview(),livePreview))
            throw new LiveSourceApprovalUnavailable("ATT-SOURCE-EXECUTION-REVISION-STALE",
                    "The visible legacy preview differs from canonical validation on the current live source.");
        if(!definitionDigest.equals(LiveSourceIdentity.definitionDigest(normalizedDefinition))
                ||!validationInputDigest.equals(liveApprovalRequestDigest(validation.request()))
                ||!closureInputDigest.equals(liveApprovalRequestDigest(executionRequest)))
            throw new LiveSourceApprovalUnavailable("ATT-SOURCE-EXECUTION-REVISION-STALE",
                    "The validated execution input changed during live-source review.");
        return livePreview;
    }

    private static boolean sameLiveApprovalPreview(Map<String,Object> legacy,Map<String,Object> live) {
        List<String> visibleFields=List.of("input","preview","previewYaml","redacted","target",
                "selectedCaseIds","selectedQualifiedCaseIds","cases","retryLineage");
        boolean compared=false;
        for(String field:visibleFields) {
            boolean hasLegacy=legacy.containsKey(field),hasLive=live.containsKey(field);
            if(!hasLegacy&&!hasLive)continue;
            if(hasLegacy!=hasLive||!JSON.valueToTree(legacy.get(field)).equals(JSON.valueToTree(live.get(field))))
                return false;
            compared=true;
        }
        return compared;
    }

    // Validate and H2 admission must hash the same resolved Case definition. The draft
    // also carries transient paths, policy fields and the original broad selectors.
    static ObjectNode frozenCaseDefinition(JsonNode input,String packageId,boolean debug) {
        ObjectNode definition=JSON.createObjectNode();
        definition.put("schemaVersion",RunDefinition.VERSION);
        definition.put("executionType","run");definition.put("packageId",packageId);
        if(input.has("environment"))definition.set("environment",input.get("environment").deepCopy());
        ObjectNode options=definition.putObject("options");options.put("debug",debug);
        JsonNode caseIds=input.get("caseIds");
        if(caseIds==null||!caseIds.isArray()||caseIds.isEmpty())throw new IllegalArgumentException("Validated exact Case selection is unavailable");
        ObjectNode selection=definition.putObject("selection");selection.set("caseIds",caseIds.deepCopy());
        for(String field:List.of("suites","suiteDirectory"))if(input.has(field))selection.set(field,input.get(field).deepCopy());
        if(input.has("failFast"))options.set("failFast",input.get("failFast").deepCopy());
        return definition;
    }

    private static JsonNode runExecutionDefinition(RunDraft draft) {
        return runExecutionDefinition(draft.workerInput,draft.packageId,draft.resourceDebugDraft==null,
                draft.workerInput.path("diagnosticMode").asBoolean(false));
    }

    private static JsonNode runExecutionDefinition(JsonNode workerInput,String packageId,
            boolean freezeCaseSelection,boolean debug) {
        if(freezeCaseSelection&&workerInput.has("caseIds")
                && !workerInput.has("nativeCaseDefinitionId") && !workerInput.has("nativeSuiteDefinitionIds"))
            return frozenCaseDefinition(workerInput,packageId,debug);
        ObjectNode definition=((ObjectNode)workerInput).deepCopy();
        for(String field:List.of("config","expectedRevisionDigest","packageRoot","registeredPackageId",
                "packageRegistryRevision","protocolVersion","command","jobId","requestId",
                "configurationProvenance","sourceOperation","sourceOperationArtifactDirectory",
                "sourceOperationRevisions","sourceOperationValidationFingerprint"))definition.remove(field);
        definition.put("executionType","run");
        return definition;
    }

    private JsonNode approvedDraftExecutionDefinition(String draftId,LoadSchedule schedule) throws Exception {
        RunDraft run=runDrafts.get(draftId);
        if(run!=null) {
            JobExecutionSpec approvedSpec=capturePrevalidatedExecutionSpec("run",run.workerInput,null);
            return approvedSpec==null?runExecutionDefinition(run):approvedSpec.definition();
        }
        DebugDraft debug=debugDrafts.get(draftId);
        if(debug!=null)return debugExecutionDefinition(debug);
        QuickLoadDraft quick=quickLoadDrafts.get(draftId);
        if(quick!=null)return quickLoadExecutionDefinition(quick);
        AdvancedLoadDraftState load=advancedLoadDrafts.get(draftId);
        if(load!=null)return loadExecutionDefinition(load.packageId,load.environment,load.scenario);
        CatalogLoadDraftState catalog=catalogLoadDrafts.get(draftId);
        if(catalog!=null)return loadExecutionDefinition(catalog.packageId,catalog.environment,catalog.scenario);
        return scheduleExecutionDefinition(schedule);
    }

    private static WorkerRequest runClosureRequest(RunDraft draft) throws Exception {
        WorkerRequest request=JSON.treeToValue(draft.workerInput,WorkerRequest.class);
        request.command="run";
        if(draft.resourceDebugDraft!=null)request.target=Map.of("type",draft.resourceDebugDraft.targetType,
                "id",draft.resourceDebugDraft.targetId);
        return request;
    }

    private static JsonNode debugExecutionDefinition(DebugDraft draft) {
        // Bind approval to the same canonical Job definition that admission retains. Debug
        // is represented as a RUN with debug=true in JobExecutionSpec.
        ObjectNode definition=JSON.createObjectNode();definition.put("executionType","run");
        definition.put("schemaVersion",RunDefinition.VERSION);
        definition.put("packageId",draft.packageId);if(draft.environment!=null)definition.put("environment",draft.environment);
        definition.putObject("options").put("debug",true);
        definition.set("target",JSON.createObjectNode().put("type",draft.targetType).put("id",draft.targetId));
        definition.set("input",JSON.valueToTree(draft.input));return definition;
    }

    private static WorkerRequest debugClosureRequest(DebugDraft draft) {
        WorkerRequest request=new WorkerRequest();request.command="debug";
        request.target=Map.of("type",draft.targetType,"id",draft.targetId);
        request.inlineDebugInput=new LinkedHashMap<>(draft.input);return request;
    }

    private static JsonNode loadExecutionDefinition(String packageId,String environment,Map<String,Object> scenario) {
        ObjectNode definition=JSON.createObjectNode();definition.put("executionType","load");definition.put("packageId",packageId);
        if(environment!=null)definition.put("environment",environment);
        definition.set("scenario",JSON.valueToTree(scenario));return definition;
    }

    private static JsonNode quickLoadExecutionDefinition(QuickLoadDraft draft) {
        // Quick Load dispatch details live in the Worker request. The retained Job
        // definition is the validated LOAD scenario, so source approval must use that
        // same canonical replay definition.
        return loadExecutionDefinition(draft.packageId,draft.environment,draft.scenario);
    }

    private static WorkerRequest quickLoadClosureRequest(QuickLoadDraft draft) {
        WorkerRequest request=new WorkerRequest();request.command="load";
        request.target=Map.of("type",draft.targetType,"id",draft.targetId);
        request.inlineLoadScenario=new LinkedHashMap<>(draft.scenario);return request;
    }

    private static WorkerRequest advancedLoadClosureRequest(AdvancedLoadDraftState draft) {
        WorkerRequest request=new WorkerRequest();request.command="load";
        request.inlineLoadScenario=new LinkedHashMap<>(draft.scenario);return request;
    }

    private static WorkerRequest catalogLoadClosureRequest(CatalogLoadDraftState draft) {
        WorkerRequest request=new WorkerRequest();request.command="load";
        request.inlineLoadScenario=new LinkedHashMap<>(draft.scenario);return request;
    }

    // Schedule capture must select the same closure the draft approval selected
    // (quick/debug target, sidecar and load-policy paths), not an empty request.
    // The per-type helpers only build a fresh WorkerRequest, so deriving one has
    // no persistence side effects. A missing draft keeps the empty request and
    // lets captureScheduleLiveSourceProvenance raise its existing stale error.
    private WorkerRequest draftClosureRequest(String approvalDraftId) throws Exception {
        if(approvalDraftId==null)return new WorkerRequest();
        RunDraft run=runDrafts.get(approvalDraftId);
        if(run!=null)return runClosureRequest(run);
        DebugDraft debug=debugDrafts.get(approvalDraftId);
        if(debug!=null)return debugClosureRequest(debug);
        QuickLoadDraft quick=quickLoadDrafts.get(approvalDraftId);
        if(quick!=null)return quickLoadClosureRequest(quick);
        AdvancedLoadDraftState load=advancedLoadDrafts.get(approvalDraftId);
        if(load!=null)return advancedLoadClosureRequest(load);
        CatalogLoadDraftState catalog=catalogLoadDrafts.get(approvalDraftId);
        if(catalog!=null)return catalogLoadClosureRequest(catalog);
        return new WorkerRequest();
    }

    private static List<WorkerRequest> sourceExecutionSelections(WorkerRequest request,LoadSchedule schedule) {
        List<WorkerRequest> selections=new ArrayList<>();
        if(request!=null)selections.add(selectionOnly(request));
        if(schedule!=null) {
            String scheduledCommand=schedule.effectiveJobType();
            if(schedule.debugTargetType!=null&&schedule.debugTargetId!=null) {
                WorkerRequest target=new WorkerRequest();
                target.command=scheduledCommand;
                target.target=Map.of("type",schedule.debugTargetType,"id",schedule.debugTargetId);
                if(schedule.inlineDebugInput!=null)target.inlineDebugInput=scheduledInlineDebugSelection(schedule);
                selections.add(target);
            }
            if(schedule.runInput!=null) {
                WorkerRequest scheduled=JSON.convertValue(schedule.runInput,WorkerRequest.class);
                if(scheduled!=null) {
                    scheduled.command=scheduledCommand;
                    if(schedule.inlineDebugInput!=null)scheduled.inlineDebugInput=scheduledInlineDebugSelection(schedule);
                }
                if(scheduled!=null)selections.add(selectionOnly(scheduled));
            }
        }
        return List.copyOf(selections);
    }

    private static WorkerRequest selectionOnly(WorkerRequest source) {
        WorkerRequest selection=new WorkerRequest();
        selection.command=source.command;
        if(source.target!=null&&source.target.get("type") instanceof String&&source.target.get("id") instanceof String)
            selection.target=Map.of("type",source.target.get("type"),"id",source.target.get("id"));
        selection.caseIds=source.caseIds==null?null:List.copyOf(source.caseIds);
        selection.suites=source.suites==null?null:List.copyOf(source.suites);
        selection.suiteDirectory=source.suiteDirectory;
        selection.nativeCaseSourcePath=source.nativeCaseSourcePath;
        selection.debugInput=source.debugInput;
        if(source.inlineDebugInput!=null)selection.inlineDebugInput=inlineDebugTestdataSelection(source.inlineDebugInput);
        selection.nativeSuiteQualifiedCaseIds=source.nativeSuiteQualifiedCaseIds==null?null:List.copyOf(source.nativeSuiteQualifiedCaseIds);
        if(source.nativeSuiteSourcePaths!=null)selection.nativeSuiteSourcePaths=Map.copyOf(source.nativeSuiteSourcePaths);
        return selection;
    }

    private static Map<String,Object> scheduledInlineDebugSelection(LoadSchedule schedule) {
        if(schedule.inlineDebugTestdataPaths!=null)
            return Map.of("testdata",List.copyOf(schedule.inlineDebugTestdataPaths));
        return legacyInlineDebugTestdataSelection(schedule.inlineDebugInput);
    }

    private static Map<String,Object> legacyInlineDebugTestdataSelection(Map<String,Object> inlineInput) {
        if(inlineInput==null||!inlineInput.containsKey("testdata"))return null;
        return inlineDebugTestdataSelection(inlineInput);
    }

    private static Map<String,Object> inlineDebugTestdataSelection(Map<String,Object> inlineInput) {
        LinkedHashSet<String> paths=new LinkedHashSet<>();
        Object raw=inlineInput==null?null:inlineInput.get("testdata");
        if(raw instanceof Iterable<?>)for(Object value:(Iterable<?>)raw)
            if(value instanceof String&&!((String)value).trim().isEmpty())paths.add((String)value);
        return Map.of("testdata",List.copyOf(paths));
    }

    private static List<String> normalizedDebugTestdataPaths(Map<String,Object> normalizedInput) {
        Object raw=normalizedInput==null?null:normalizedInput.get("testdata");
        if(!(raw instanceof Iterable<?>))return List.of();
        LinkedHashSet<String> paths=new LinkedHashSet<>();
        for(Object value:(Iterable<?>)raw)
            if(value instanceof String&&!((String)value).trim().isEmpty())paths.add((String)value);
        return List.copyOf(paths);
    }

    private JobSourceClosureStore.SourceProvenance jobSourceProvenance(String packageId,PackageRegistry.Snapshot registry,
            Path packageSnapshot,PinnedExecutionConfiguration configurationSnapshot,Map<String,Object> configuration,
            String validationFingerprint,String scheduleOccurrenceId,WorkerRequest request) throws Exception {
        LoadSchedule schedule=null;
        if(scheduleOccurrenceId!=null) {
            Map<String,Object> occurrence=store.scheduleExecution(scheduleOccurrenceId);
            schedule=occurrence==null?null:store.schedule(String.valueOf(occurrence.get("scheduleId")));
        }
        return buildSourceProvenance(packageId,registry,packageSnapshot,configurationSnapshot,
                configuration,validationFingerprint,schedule,request);
    }

    private static void addRequestPaths(Set<String> paths,WorkerRequest request) {
        if(request==null)return;
        addSnapshotPath(paths,request.scenario);addSnapshotPath(paths,request.debugInput);
        addSnapshotPath(paths,request.nativeCaseSourcePath);
        if(request.nativeSuiteSourcePaths!=null)
            for(Map.Entry<String,String> entry:request.nativeSuiteSourcePaths.entrySet())addSnapshotPath(paths,entry.getValue());
        if(request.suites!=null)for(String path:request.suites)addSnapshotPath(paths,path);
    }

    private static void addSnapshotPath(Set<String> paths,String path) {
        if(path==null||path.isBlank()||path.startsWith("/"))return;
        paths.add(path.replace('\\','/'));
    }

    private att.server.api.source.SourceManagementContracts.SourceLease captureScheduleSource(LoadSchedule schedule) throws Exception {
        return captureScheduleSource(schedule,null,null,null);
    }

    private att.server.api.source.SourceManagementContracts.SourceLease captureScheduleSource(
            LoadSchedule schedule,String requestId) throws Exception {
        return captureScheduleSource(schedule,requestId,null,null);
    }

    private att.server.api.source.SourceManagementContracts.SourceLease captureScheduleSource(
            LoadSchedule schedule,String requestId,String approvalDraftId,String approvalPrincipal) throws Exception {
        if(schedule.id==null||schedule.expectedRevisionDigest==null||!schedule.expectedRevisionDigest.matches("[a-f0-9]{64}"))
            throw new JobConflictException("ATT-SOURCE-REVISION-STALE","A Schedule needs a validated immutable source revision.");
        PackageRegistry.Snapshot registry=packageRegistry.snapshot();
        Path packageSnapshot=pinPackageRoot(registry,schedule.packageId);
        if(packageSnapshot==null)throw new JobConflictException("ATT-SOURCE-REVISION-STALE","The approved Package revision is unavailable.");
        validatePackageRoot(packageSnapshot);
        PinnedExecutionConfiguration selected=resolvePinnedExecutionConfiguration(schedule.packageId,packageSnapshot,
                schedule.environment,schedule.configuration);
        verifyPackageRevision(schedule.packageId,schedule.environment,schedule.expectedRevisionDigest);
        Map<String,Object> configuration=configurationRevision(selected.evidence,schedule.expectedRevisionDigest);
        WorkerRequest request=draftClosureRequest(approvalDraftId);request.requestId=requestId;
        JobSourceClosureStore.SourceProvenance provenance=buildSourceProvenance(schedule.packageId,registry,packageSnapshot,
                selected,configuration,schedule.expectedRevisionDigest,schedule,request);
        String owner=scheduleSourceOwner(schedule.id,schedule.snapshotVersion);
        att.server.api.source.SourceManagementContracts.SourceLease lease=null;
        try {
            lease=jobSourceClosures.acquire(new att.server.api.source.SourceManagementContracts.SourceLeaseRequest(
                    schedule.packageId,schedule.environment,provenance.revisions,provenance.packageLogicalPaths,
                    provenance.configLogicalPaths,owner),
                    selected.sourceWorkerConfigPath,
                    provenance.dependencies,provenance.compiledFilePlans);
            schedule.sourceLeaseId=lease.leaseId();schedule.sourceProvenance=provenance.view();
            schedule.configuration=configuration;schedule.packageRootIdentity=packageRootIdentity(registry.packages.get(schedule.packageId));
            JobSourceClosureStore.SourceSnapshot accepted=jobSourceClosures.snapshotForOwner(owner);
            schedule.liveSourceProvenance=captureScheduleLiveSourceProvenance(schedule,registry,accepted,provenance,
                    approvalDraftId,approvalPrincipal);
            schedule.sourceStatus=null;schedule.currentSourceRevision=null;schedule.configurationStatus=null;
            return lease;
        } catch(Exception failure) {
            if(lease!=null)lease.close();
            if(failure instanceof StaleDraftException stale)throw stale;
            throw sourceSnapshotAdmissionFailure(requestId, failure);
        }
        finally {provenance.close();}
    }

    private Map<String,Object> captureScheduleLiveSourceProvenance(LoadSchedule schedule,
            PackageRegistry.Snapshot registry,JobSourceClosureStore.SourceSnapshot accepted,
            JobSourceClosureStore.SourceProvenance source,String approvalDraftId,String approvalPrincipal) throws Exception {
        String executionPrincipal=schedule.executionPrincipal==null||schedule.executionPrincipal.isBlank()
                ?schedule.createdBy:schedule.executionPrincipal;
        String validatingPrincipal=approvalPrincipal==null||approvalPrincipal.isBlank()?executionPrincipal:approvalPrincipal;
        Map<String,Object> approvalView=replayDraftApproval(approvalDraftId);
        LiveSourceIdentity.ValidatedExecutionIdentity approval=identityFromApproval(approvalView);
        if(approvalDraftId!=null&&(approvalView==null||approval==null))throw new StaleDraftException();
        if(approval!=null)try {
            LiveSourceIdentity.requireNotExpired(approval,clock.instant());
            if(!approval.principal().equals(validatingPrincipal))throw new StaleDraftException();
        } catch(LiveSourceIdentity.StaleLiveSourceException stale) {
            throw new StaleDraftException();
        }
        // A supplied draft is an explicit approval contract even on builds that cannot
        // persist replay provenance. Do not turn a missing or expired approval into a
        // fresh identity just because this Server build lacks replay metadata.
        if(!liveReplayBuildIdentityAvailable())return null;
        Path registeredPackage=registry.packages.get(schedule.packageId);
        if(registeredPackage==null)throw new IOException("ATT-LIVE-PROVENANCE-REGISTRATION-UNAVAILABLE");
        JsonNode definition=scheduleExecutionDefinition(schedule);

        // Keep validating the exact immutable closure accepted by the source store. Its permissions
        // are intentionally made read-only; Schedule replay identity must instead retain the
        // approved live-source modes so that later mode-only changes still fail closed.
        Map<String,Object> acceptedIdentity=captureAcceptedSourceProvenance(schedule.packageId,schedule.environment,
                definition,source.packageLogicalPaths,source.configLogicalPaths,executionPrincipal,registry,accepted);
        if(acceptedIdentity==null)throw new IOException("ATT-LIVE-PROVENANCE-ACCEPTED-SNAPSHOT-UNAVAILABLE");

        ResolvedLiveSourceContext context=resolveLiveSourceContext(registry,schedule.packageId,schedule.environment);
        List<String> packagePaths=LiveSourceIdentity.validateLogicalPaths(source.packageLogicalPaths,false);
        List<String> configPaths=LiveSourceIdentity.validateLogicalPaths(source.configLogicalPaths,false);
        String before=LiveSourceIdentity.sourceDigest(context,packagePaths,configPaths);
        verifyScheduleAcceptedBytes(context,accepted,packagePaths,configPaths);
        String after=LiveSourceIdentity.sourceDigest(context,packagePaths,configPaths);
        if(!before.equals(after))throw new LiveSourceIdentity.StaleLiveSourceException(
                "Selected Schedule source changed while binding accepted bytes to live-source modes");

        LiveSourceIdentity.ValidatedExecutionIdentity identity;
        if(approval!=null) {
            JsonNode approvedDefinition=approvedDraftExecutionDefinition(approvalDraftId,schedule);
            try {
                LiveSourceIdentity.requireNotExpired(approval,clock.instant());
                LiveSourceIdentity.verifyContextBinding(approval,context);
                if(!approval.principal().equals(validatingPrincipal)
                        ||!approval.packageLogicalPaths().equals(packagePaths)
                        ||!approval.configLogicalPaths().equals(configPaths)
                        ||!approval.definitionDigest().equals(LiveSourceIdentity.definitionDigest(approvedDefinition)))
                    throw new StaleDraftException();
                LiveSourceIdentity.ValidatedExecutionIdentity approvedIdentity=LiveSourceIdentity.bind(
                        context,validatingPrincipal,approvedDefinition,approval.expiresAt(),packagePaths,configPaths,before,after);
                if(LiveSourceReplayPolicy.strictMatch(approval,approvedIdentity,clock.instant())
                        !=LiveSourceReplayPolicy.Decision.SOURCE_DEFINITION_MATCH)
                    throw new StaleDraftException();
            } catch(LiveSourceIdentity.StaleLiveSourceException stale) {
                throw new StaleDraftException();
            }
            // The Schedule is built server-side from the validated draft and has passed schedule
            // validation. Persist its exact execution projection separately from the draft identity;
            // RUN drafts can carry inline debug values in a different normalized shape.
            identity=LiveSourceIdentity.bind(context,validatingPrincipal,definition,approval.expiresAt(),
                    packagePaths,configPaths,before,after);
        } else {
            identity=LiveSourceIdentity.bind(context,validatingPrincipal,definition,clock.instant().plusSeconds(60),
                    packagePaths,configPaths,before,after);
        }
        return LiveSourceReplayProvenance.from(identity,packageRootIdentity(registeredPackage)).view();
    }

    private static void verifyScheduleAcceptedBytes(ResolvedLiveSourceContext context,
            JobSourceClosureStore.SourceSnapshot accepted,List<String> packagePaths,List<String> configPaths) throws IOException {
        if(accepted==null||accepted.packageRoot==null||accepted.configRoot==null)
            throw new IOException("ATT-LIVE-PROVENANCE-ACCEPTED-SNAPSHOT-INCOMPLETE");
        Path livePackage=LiveSourceIdentity.canonicalDirectory(context.packageRoot(),"Registered Package root");
        Path liveConfig=LiveSourceIdentity.canonicalDirectory(context.globalConfigRoot(),"Configured Global Config root");
        Path capturedPackage=LiveSourceIdentity.canonicalDirectory(accepted.packageRoot,"Accepted Package snapshot");
        Path capturedConfig=LiveSourceIdentity.canonicalDirectory(accepted.configRoot,"Accepted Config snapshot");
        for(String path:packagePaths) {
            Path live=LiveSourceIdentity.resolveSelectedFile(livePackage,path);
            Path captured=LiveSourceIdentity.resolveSelectedFile(capturedPackage,path);
            if(Files.mismatch(live,captured)!=-1)
                throw new LiveSourceIdentity.StaleLiveSourceException("Accepted Schedule Package bytes no longer match the registered source");
        }
        for(String path:configPaths) {
            Path live=LiveSourceIdentity.resolveSelectedFile(liveConfig,path);
            Path captured=LiveSourceIdentity.resolveSelectedFile(capturedConfig,path);
            if(Files.mismatch(live,captured)!=-1)
                throw new LiveSourceIdentity.StaleLiveSourceException("Accepted Schedule Config bytes no longer match the registered source");
        }
    }

    private static String scheduleSourceOwner(String scheduleId,long snapshotVersion) {
        return JobSourceClosureStore.SCHEDULE_OWNER_PREFIX+scheduleId+":"+snapshotVersion;
    }

    private void releaseScheduleSource(LoadSchedule schedule) {
        if(schedule==null||schedule.id==null)return;
        try {jobSourceClosures.releaseOwner(scheduleSourceOwner(schedule.id,schedule.snapshotVersion));}
        catch(Exception failure){jobSourceClosures.logOwnerFailure(scheduleSourceOwner(schedule.id,schedule.snapshotVersion),
                "schedule.source-lease.release",failure);}
    }
    private static Map<String,Object> retainedConfiguration(Map<String,Object> preview) {
        return att.server.api.ConfigurationSnapshot.copy((Map<?,?>)preview.get("configuration"));
    }
    private boolean isActiveArtifactUser(String loginId) throws Exception {
        if(!config.authenticationRequired||loginId==null||loginId.isBlank()
                ||RequestIdentity.ANONYMOUS.equals(loginId))return false;
        if("local".equals(config.authMode))return isActiveUserOperator(loginId);
        PackageSourceAuthority authority=packageSourceAuthority.get();
        return authority!=null&&authority.loginId.equals(loginId)
                &&authority.activeUserCheck.isActiveUser(loginId);
    }

    private static boolean hasTrustedManualSourceWorkbookOwner(Map<String,Object> storedJob) {
        if(storedJob==null)return false;
        String principal=nullableText(storedJob.get("principal"));
        String submittedBy=nullableText(storedJob.get("submittedBy"));
        String executionPrincipal=nullableText(storedJob.get("executionPrincipal"));
        return "run".equals(storedJob.get("command"))&&"manual".equals(storedJob.get("submissionSource"))
                &&principal!=null&&!principal.isBlank()&&!RequestIdentity.ANONYMOUS.equals(principal)
                &&principal.equals(submittedBy)&&principal.equals(executionPrincipal)
                &&noText(storedJob.get("originatingScheduleId"))&&noText(storedJob.get("scheduleId"))
                &&noText(storedJob.get("scheduleOwner"))&&noText(storedJob.get("triggeredBy"));
    }

    boolean canReadNativeSourceWorkbook(Map<String,Object> storedJob,String requester) throws Exception {
        return config.authenticationRequired&&hasTrustedManualSourceWorkbookOwner(storedJob)
                &&requester!=null&&requester.equals(nullableText(storedJob.get("principal")))
                &&isActiveArtifactUser(requester);
    }

    boolean canPublishNativeSourceWorkbook(Map<String,Object> storedJob) {
        // Use the accepted Job identity, never the current Package registry or retired editor ACL.
        return config.authenticationRequired&&hasTrustedManualSourceWorkbookOwner(storedJob);
    }

    private static boolean noText(Object value) {
        return value==null||value instanceof String text&&text.isBlank();
    }

    <T> T withPackageSourceAuthority(String loginId,PackageSourceActiveUserCheck activeUserCheck,
                                     PackageSourceAction<T> action) throws Exception {
        PackageSourceAuthority previous=packageSourceAuthority.get();
        admissionLifecycle.readLock().lock();
        packageSourceAuthority.set(new PackageSourceAuthority(loginId,activeUserCheck));
        try{return action.run();}
        finally {
            if(previous==null)packageSourceAuthority.remove();else packageSourceAuthority.set(previous);
            admissionLifecycle.readLock().unlock();
        }
    }

    @FunctionalInterface interface PackageSourceActiveUserCheck { boolean isActiveUser(String loginId) throws Exception; }
    @FunctionalInterface interface PackageSourceAction<T> { T run() throws Exception; }
    private record PackageSourceAuthority(String loginId,PackageSourceActiveUserCheck activeUserCheck) { }

    Map<String,Object> inspectPackageConfiguration(String packageId,String action,String environment,String principal) throws Exception {
        return inspectPackageConfiguration(packageId,action,environment,principal,false);
    }
    Map<String,Object> inspectPackageConfiguration(String packageId,String action,String environment,String principal,boolean refresh) throws Exception {
        if(!config.inspection.enabled)throw new NotFoundException();
        if(principal==null||principal.isBlank())throw new IllegalArgumentException("A server-resolved request identity is required");
        String selected=environment==null||environment.isBlank()?null:inspectionEnvironment(environment,"environment");
        ResolvedLiveSourceContext context=resolveLiveSourceContext(packageId,selected);Path root=context.packageRoot();
        if(!List.of("declared","effective","compare","source").contains(action))throw new IllegalArgumentException("Unsupported Package Configuration view");
        if("effective".equals(action)||"compare".equals(action))context=context.withEnvironment(resolveLiveEnvironment(context,environment));
        WorkerRequest request=liveInspectionRequest(context,refresh);
        request.inspectionType="package-configuration";request.inspectionAction=action;
        Map<String,Object> result=executeLiveInspection(context,request);
        if(refresh)refreshLiveSourceCache(context);
        result.put("packageId",packageId);
        result.put("canEdit",false);
        return result;
    }

    Map<String,Object> inspectConfiguration(String packageId,String action,String environment,String otherEnvironment,String principal) throws Exception {
        return inspectConfiguration(packageId,action,environment,otherEnvironment,null,0,0,principal);
    }
    Map<String,Object> inspectTestdataRecords(String packageId,String descriptorId,String environment,int offset,int limit,
                                              boolean previewGenerated,String principal) throws Exception {
        if(!config.inspection.enabled)throw new NotFoundException();
        if(principal==null||principal.isBlank())throw new IllegalArgumentException("A server-resolved request identity is required");
        if(offset<0||limit<1||limit>TESTDATA_RECORD_MAX_PAGE_SIZE)
            throw new IllegalArgumentException("Testdata pagination is invalid");
        String selected=environment==null||environment.isBlank()?null:inspectionEnvironment(environment,"environment");
        ResolvedLiveSourceContext context=resolveLiveSourceContext(packageId,selected);
        context=context.withEnvironment(resolveLiveEnvironment(context,environment));
        Path root=context.packageRoot();
        WorkerRequest request=liveInspectionRequest(context);request.inspectionType="configuration";
        request.inspectionEnvironment=selected;
        request.inspectionAction="testdata-records";request.inspectionResourceId=descriptorId;request.inspectionSection=descriptorId;
        request.inspectionOffset=offset;request.inspectionLimit=limit;
        request.inspectionQuery=previewGenerated?"preview-generated":null;
        return executeLiveInspection(context,request);
    }
    Map<String,Object> inspectConfiguration(String packageId,String action,String environment,String otherEnvironment,
                                            String section,int offset,int limit,String principal) throws Exception {
        return inspectConfiguration(packageId,action,environment,otherEnvironment,section,offset,limit,null,null,null,principal);
    }
    Map<String,Object> inspectConfiguration(String packageId,String action,String environment,String otherEnvironment,
                                            String section,int offset,int limit,String inspectionPath,String inspectionOrigin,
                                            String inspectionQuery,String principal) throws Exception {
        return inspectConfiguration(packageId,action,environment,otherEnvironment,section,offset,limit,
                inspectionPath,inspectionOrigin,inspectionQuery,false,principal);
    }
    Map<String,Object> inspectConfiguration(String packageId,String action,String environment,String otherEnvironment,
                                            String section,int offset,int limit,String inspectionPath,String inspectionOrigin,
                                            String inspectionQuery,boolean includeInherited,String principal) throws Exception {
        return inspectConfiguration(packageId,action,environment,otherEnvironment,section,offset,limit,inspectionPath,
                inspectionOrigin,inspectionQuery,includeInherited,null,principal);
    }
    Map<String,Object> inspectConfiguration(String packageId,String action,String environment,String otherEnvironment,
                                            String section,int offset,int limit,String inspectionPath,String inspectionOrigin,
                                            String inspectionQuery,boolean includeInherited,String inspectionReferenceId,String principal) throws Exception {
        return inspectConfiguration(packageId,action,environment,otherEnvironment,section,offset,limit,inspectionPath,
                inspectionOrigin,inspectionQuery,includeInherited,inspectionReferenceId,false,principal);
    }
    Map<String,Object> inspectConfiguration(String packageId,String action,String environment,String otherEnvironment,
                                            String section,int offset,int limit,String inspectionPath,String inspectionOrigin,
                                            String inspectionQuery,boolean includeInherited,String inspectionReferenceId,
                                            boolean includeAllFields,String principal) throws Exception {
        return inspectConfiguration(packageId,action,environment,otherEnvironment,section,offset,limit,inspectionPath,
                inspectionOrigin,inspectionQuery,includeInherited,inspectionReferenceId,includeAllFields,principal,false);
    }
    Map<String,Object> inspectConfiguration(String packageId,String action,String environment,String otherEnvironment,
                                            String section,int offset,int limit,String inspectionPath,String inspectionOrigin,
                                            String inspectionQuery,boolean includeInherited,String inspectionReferenceId,
                                            boolean includeAllFields,String principal,boolean refresh) throws Exception {
        if(!config.inspection.enabled)throw new NotFoundException();
        if(principal==null||principal.isBlank())throw new IllegalArgumentException("A server-resolved request identity is required");
        boolean shared=packageId==null||packageId.isEmpty();
        if(shared&&"testdata-records".equals(action))throw new NotFoundException();
        String scope=shared?"":packageId;
        if(!List.of("declared","effective","compare","testdata-records","files","source").contains(action))
            throw new IllegalArgumentException("Unsupported configuration inspection action");
        if(offset<0||limit<0||limit>100||"testdata-records".equals(action)&&limit<1)
            throw new IllegalArgumentException("Configuration pagination is invalid");
        if(inspectionPath!=null&&(inspectionPath.length()>1024||containsControl(inspectionPath)))
            throw new IllegalArgumentException("Configuration path is invalid");
        if(inspectionOrigin!=null&&(inspectionOrigin.length()>1024||containsControl(inspectionOrigin)))
            throw new IllegalArgumentException("Configuration source origin is invalid");
        if(inspectionQuery!=null&&(inspectionQuery.length()>200||containsControl(inspectionQuery)))
            throw new IllegalArgumentException("Configuration query must contain at most 200 printable characters");
        if(refresh&&(!"files".equals(action)||(inspectionPath!=null&&!inspectionPath.isBlank())
                ||(inspectionQuery!=null&&!inspectionQuery.isBlank())||offset!=0))
            throw new IllegalArgumentException("refresh is available only for the first unfiltered Configuration file listing");
        if(("source".equals(action)||"files".equals(action))&&(inspectionPath!=null&&inspectionPath.isBlank()))
            throw new IllegalArgumentException("Configuration path is invalid");
        if("source".equals(action)&&(inspectionPath==null||inspectionPath.isBlank()))
            throw new IllegalArgumentException("A package-relative source path is required");
        if("source".equals(action)) {
            if(shared&&(!Path.of(inspectionPath).normalize().startsWith(Path.of("config"))
                    ||inspectionOrigin!=null&&!Path.of(inspectionOrigin).normalize().startsWith(Path.of("config"))))throw new NotFoundException();
            if(inspectionReferenceId==null||inspectionReferenceId.isBlank()) {
                if((inspectionOrigin!=null&&!inspectionOrigin.isBlank())||!inspectionPath.startsWith("config/"))throw new NotFoundException();
            } else {
                JsonNode claim=decodeConfigurationSourceReference(inspectionReferenceId);
                if(!scope.equals(claim.path("packageId").asText())
                        ||!java.util.Objects.equals(inspectionOrigin,claim.path("origin").asText())
                        ||!java.util.Objects.equals(inspectionPath,claim.path("target").asText()))throw new NotFoundException();
            }
        }
        String selected=null,other=null;
        if(("effective".equals(action)||"testdata-records".equals(action))&&environment!=null&&!environment.isBlank())selected=inspectionEnvironment(environment,"environment");
        if("compare".equals(action)){
            selected=inspectionEnvironment(environment,"left environment");
            other=inspectionEnvironment(otherEnvironment,"right environment");
            if(selected.equalsIgnoreCase(other))throw new IllegalArgumentException("left and right environments must differ");
        }
        ResolvedLiveSourceContext context=resolveLiveSourceContext(shared?null:packageId,selected);
        if(!shared&&"compare".equals(action)) {
            config.packageConfiguration.authorizeEnvironment(selected,true);
            config.packageConfiguration.authorizeEnvironment(other,true);
        } else if(!shared&&("effective".equals(action)||"testdata-records".equals(action))) {
            context=context.withEnvironment(resolveLiveEnvironment(context,environment));
        }
        Path root=context.workerRoot();
        WorkerRequest request=liveInspectionRequest(context,refresh);
        request.inspectionSharedConfiguration=shared;
        if(shared) {
            request.safeTextSources=config.inspection.safeTextSources.values().stream().flatMap(List::stream)
                    .filter(path->path.startsWith("config/")).distinct().sorted().toList();
            request.externalTextSources=List.of();request.externalSourceRoots=List.of();
        }
        request.inspectionAction=action;request.inspectionType="configuration";request.inspectionEnvironment=selected;request.inspectionOtherEnvironment=other;
        request.inspectionSection=section;request.inspectionIncludeInherited=Boolean.valueOf(includeInherited);
        request.inspectionIncludeAllFields=Boolean.valueOf(includeAllFields);
        request.inspectionOffset=offset;request.inspectionLimit=limit;
        request.redactionEnabled=config.inspection.redactionEnabled;request.sensitivePaths=config.inspection.sensitivePaths;request.sensitiveFieldPatterns=config.inspection.sensitiveFieldPatterns;
        request.inspectionPath=inspectionPath;request.inspectionOrigin=inspectionOrigin;request.inspectionQuery=inspectionQuery;
        request.inspectionReferenceId=inspectionReferenceId;
        Map<String,Object> inspected=executeLiveInspection(context,request);
        if(refresh)refreshLiveSourceCache(context);
        if("source".equals(action))signConfigurationSourceReferences(scope,inspected);
        return inspected;
    }
    private Map<String,Object> executeInspection(Path root,WorkerRequest request) throws Exception {
        long queuedAt=System.nanoTime();
        ValidationExecution reserved=reservedValidationInspection.get();
        boolean useReserved=reserved!=null&&reserved.inspectionSlotReserved.compareAndSet(true,false);
        if(useReserved)reservedValidationInspection.remove();
        else if(!inspectionTaskSlots.tryAcquire())throw new InspectionCapacityException();
        InspectionTask task=new InspectionTask(request,inspectionTaskSequence.getAndIncrement(),queuedAt,root);
        try { inspectors.execute(task); }
        catch(RejectedExecutionException full){task.releaseSlot();throw new InspectionCapacityException();}
        Map<String,Object> envelope;
        try { envelope=task.get(config.inspection.timeoutMs,TimeUnit.MILLISECONDS); }
        catch(java.util.concurrent.TimeoutException timeout){cancelInspectionTask(task);throw new InspectionTimeoutException();}
        catch(InterruptedException interrupted){cancelInspectionTask(task);Thread.currentThread().interrupt();throw interrupted;}
        catch(ExecutionException failure){Throwable cause=failure.getCause();if(cause instanceof Exception)throw (Exception)cause;throw new IllegalStateException("Package inspection failed",cause);}
        finally {
            // FutureTask can publish completion to get() callers before run() reaches its
            // finally block. Release completed work here too, so an immediate next request
            // does not observe a stale full-capacity slot. Timed-out/cancelled work keeps its
            // slot until it is removed from the queue or its worker actually exits.
            if(!task.isCancelled())task.releaseSlot();
        }
        String workerError=(String)envelope.get("errorCode");
        if("package-configuration".equals(request.inspectionType)&&"ATT-CFG-001".equals(workerError)) {
            Object raw=envelope.get("diagnostics");
            throw new InspectionConfigurationException(safeInspectionDiagnostics(raw instanceof List?(List<?>)raw:List.of(),root));
        }
        if("ATT-RESOURCE-NOT-FOUND".equals(workerError))throw new NotFoundException();
        if("ATT-RESOURCE-CURSOR-STALE".equals(workerError))throw new StaleCursorException();
        if(List.of("load-catalog","load-detail","load-source").contains(request.inspectionAction)) {
            Object rawDiagnostics=envelope.get("diagnostics");
            List<Map<String,Object>> diagnostics=rawDiagnostics instanceof List
                    ?safeInspectionDiagnostics((List<?>)rawDiagnostics,root):List.of();
            if("ATT-CFG-001".equals(workerError)||diagnostics.stream().anyMatch(item -> "ATT-CFG-001".equals(item.get("code"))))
                throw new InspectionConfigurationException(diagnostics.isEmpty()
                        ?safeInspectionDiagnostics(List.of(),root):diagnostics);
        }
        boolean inspectorEndpoint=List.of("list","detail","source","source-file","debug-form","quick-load-form",
                "load-catalog","load-detail","load-source","load-templates","quick-load-policy").contains(request.inspectionAction);
        if(inspectorEndpoint&&("ATT-RESOURCE-ROOT-INVALID".equals(workerError)
                ||"WORKER_REQUEST_INVALID".equals(workerError))) {
            Object raw=envelope.get("diagnostics");
            List<Map<String,Object>> diagnostics=raw instanceof List
                    ?safeInspectionDiagnostics((List<?>)raw,root):new ArrayList<>();
            if(diagnostics.isEmpty()||"ATT-CFG-001".equals(diagnostics.get(0).get("code"))) {
                String code="ATT-RESOURCE-ROOT-INVALID".equals(workerError)
                        ?"ATT-RESOURCE-ROOT-INVALID":"ATT-RESOURCE-VALIDATION-FAILED";
                Object rawMessage=envelope.get("message");
                String summary=rawMessage instanceof String?(String)rawMessage:"Package inspection input or configuration is invalid.";
                summary=att.server.api.internal.DiagnosticSanitizer.redactAbsolutePaths(
                        att.server.api.internal.DiagnosticSanitizer.redactText(summary),root);
                diagnostics=List.of(Map.of("code",code,"summary",summary));
            } else if("WORKER_REQUEST_INVALID".equals(workerError)) {
                for(Map<String,Object> diagnostic:diagnostics)
                    if("WORKER_REQUEST_INVALID".equals(diagnostic.get("code")))diagnostic.put("code","ATT-RESOURCE-VALIDATION-FAILED");
            }
            String code="ATT-RESOURCE-ROOT-INVALID".equals(workerError)
                    ?"ATT-RESOURCE-ROOT-INVALID":"ATT-RESOURCE-VALIDATION-FAILED";
            java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning(
                    "ATT inspection validation rejected package="+String.valueOf(request.registeredPackageId)
                            +" action="+String.valueOf(request.inspectionAction)+" code="+code);
            throw new InspectionValidationException(code,diagnostics);
        }
        boolean draftInspection=("package-configuration".equals(request.inspectionType)&&"validate".equals(request.inspectionAction))||"run-input".equals(request.inspectionAction)||"native-run-input".equals(request.inspectionAction)||"native-suite-input".equals(request.inspectionAction)||"debug-input".equals(request.inspectionAction)||"debug-form".equals(request.inspectionAction)
                ||"quick-load-input".equals(request.inspectionAction)||"quick-load-form".equals(request.inspectionAction)
                ||"load-templates".equals(request.inspectionAction)||"load-template-compose".equals(request.inspectionAction)
                ||"quick-load-policy".equals(request.inspectionAction)||"load-scenario".equals(request.inspectionAction)
                ||"load-detail".equals(request.inspectionAction)||"native-case-preview".equals(request.inspectionAction);
        if(draftInspection&&("WORKER_REQUEST_INVALID".equals(workerError)
                ||workerError!=null&&(workerError.startsWith("ATT-DEBUG")||workerError.startsWith("ATT-LOAD"))
                ||envelope.get("diagnostics") instanceof List&&!((List<?>)envelope.get("diagnostics")).isEmpty())) {
            Object rawDiagnostics=envelope.get("diagnostics");
            List<Map<String,Object>> diagnostics=new ArrayList<Map<String,Object>>();
            if(rawDiagnostics instanceof List)for(Object raw:(List<?>)rawDiagnostics)if(raw instanceof Map) {
                @SuppressWarnings("unchecked") Map<String,Object> value=(Map<String,Object>)raw;
                Map<String,Object> safe=new LinkedHashMap<String,Object>();
                for(String key:List.of("code","summary","detail","field","file","sheet","suggestion","resourceId","sourceFile","packageId")) {
                    Object item=value.get(key);
                    if(item instanceof String) {
                        String text=att.server.api.internal.DiagnosticSanitizer.redactText((String)item);
                        text=att.server.api.internal.DiagnosticSanitizer.redactAbsolutePaths(text,root);
                        safe.put(key,text);
                    }
                }
                for(String key:List.of("line","row","column","sourceColumn"))if(value.get(key) instanceof Number)safe.put(key,value.get(key));
                if(!safe.isEmpty())diagnostics.add(safe);
            }
            if(diagnostics.isEmpty()) {
                Map<String,Object> fallback=new LinkedHashMap<>();
                fallback.put("code",workerError==null?"ATT-SERVER-DRAFT-INVALID":workerError);
                Object message=envelope.get("message");
                String summary=message instanceof String?String.valueOf(message):"Load or Debug input failed schema or target validation";
                fallback.put("summary",att.server.api.internal.DiagnosticSanitizer.redactAbsolutePaths(att.server.api.internal.DiagnosticSanitizer.redactText(summary),root));
                String resourceId=request.inspectionTargetId==null?request.inspectionResourceId:request.inspectionTargetId;
                if(resourceId!=null)fallback.put("resourceId",resourceId);
                diagnostics.add(fallback);
            }
            String packageId=request.registeredPackageId==null?configuredPackageId(root):request.registeredPackageId;
            List<Map<String,String>> targets=diagnosticTargets(request);
            for(Map<String,Object> diagnostic:diagnostics) {
                if(packageId!=null)diagnostic.putIfAbsent("packageId",packageId);
                String environment=request.inspectionEnvironment==null?request.environment:request.inspectionEnvironment;
                if(environment!=null&&!environment.isBlank())diagnostic.putIfAbsent("environment",environment);
                if(!targets.isEmpty())diagnostic.putIfAbsent("targets",targets);
            }
            throw new DraftValidationException(diagnostics);
        }
        if("ATT-RESOURCE-RESPONSE-TOO-LARGE".equals(workerError))throw new InspectionResponseTooLargeException();
        if("ATT-RESOURCE-LIMIT".equals(workerError))
            throw new InspectionLimitException(safeResourceLimitDiagnostics(envelope.get("diagnostics")));
        if(workerError!=null) {
            if("source-operation".equals(request.inspectionAction)) {
                Object raw=envelope.get("diagnostics");
                List<Map<String,Object>> diagnostics=raw instanceof List
                        ?safeInspectionDiagnostics((List<?>)raw,root):List.of();
                Object rawSummary=diagnostics.isEmpty()?null:diagnostics.get(0).get("summary");
                String summary=rawSummary instanceof String?(String)rawSummary:"Worker returned no diagnostic summary";
                if(summary.length()>240)summary=summary.substring(0,240);
                java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning(
                        "ATT source operation failed operation="+String.valueOf(request.sourceOperation)
                                +" code="+workerError+" summary="+summary);
                if("WORKER_REQUEST_INVALID".equals(workerError))
                    throw new IllegalArgumentException(summary);
                if("ATT-SOURCE-EXECUTION-ROOT-MISSING".equals(workerError)) {
                    if(diagnostics.isEmpty())diagnostics=List.of(Map.of("code",workerError,
                            "summary","A selected execution source is unavailable.",
                            "suggestion","Restore the selected source or choose a valid execution target."));
                    throw new DraftValidationException(diagnostics);
                }
                if("ATT-SOURCE-EXECUTION-REVISION-STALE".equals(workerError)
                        ||"ATT-SOURCE-SCHEMA-IDENTITY-MISMATCH".equals(workerError)
                        ||"ATT-SOURCE-CLOSURE-INCOMPLETE".equals(workerError))
                    throw new JobConflictException(workerError,
                            "Selected execution sources changed or could not be captured completely. Review the current Package and Config, then validate and retry.");
            }
            throw new IllegalStateException("Package inspection Worker failed: "+workerError);
        }
        Object raw=envelope.get("inspection");if(!(raw instanceof Map))throw new IllegalStateException("Package inspection Worker returned an invalid response");
        JsonNode safe=projectInspectionPaths(JSON.valueToTree(att.server.api.internal.DiagnosticSanitizer.sanitizeValue(raw)),root,"");
        @SuppressWarnings("unchecked") Map<String,Object> result=JSON.convertValue(safe,Map.class);
        return result;
    }
    private att.server.api.internal.WorkerInspectionArtifact.Contents executeSourceOperation(
            Path packageRoot, WorkerRequest request) throws Exception {
        att.server.api.internal.WorkerInspectionArtifact.Lease transferLease=sourceOperationTransferBudget.tryAcquireOperation();
        if(transferLease==null)throw new InspectionCapacityException();
        Path operationRoot=null;
        Path candidateWorkspace=null;
        Path operationDirectory=null;
        att.server.api.internal.WorkerInspectionArtifact.Contents contents=null;
        boolean transferred=false;
        try {
            operationRoot=packageRoot.toRealPath();
            candidateWorkspace=registerActiveSourceCandidateRoot(operationRoot,request.sourceOperation);
            Path tmpRoot = config.dataDir.resolve("tmp");
            Files.createDirectories(tmpRoot);
            if (Files.isSymbolicLink(tmpRoot) || !Files.isDirectory(tmpRoot, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Private Worker operation storage is unavailable");
            operationDirectory = Files.createTempDirectory(tmpRoot.toRealPath(), "source-operation-");
            try { Files.setPosixFilePermissions(operationDirectory, java.util.EnumSet.of(
                    java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                    java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                    java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE)); }
            catch (UnsupportedOperationException ignored) { }
            request.packageRoot = operationRoot.toString();
            if(request.config!=null)request.config=Paths.get(request.config).toRealPath().toString();
            request.sourceOperationArtifactDirectory = operationDirectory.toAbsolutePath().normalize().toString();
            request.command = "inspect";
            request.inspectionAction = "source-operation";
            long deadlineNanos=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(config.inspection.timeoutMs);
            Map<String,Object> inspection = executeInspection(operationRoot, request);
            Object raw = inspection.get("sourceOperationArtifact");
            if (!(raw instanceof Map<?,?>)) throw new IOException("Worker source operation returned no artifact");
            try {
                contents=att.server.api.internal.WorkerInspectionArtifact.read(operationDirectory,(Map<?,?>)raw,
                        transferLease,deadlineNanos);
            } catch(att.server.api.internal.WorkerInspectionArtifact.TooLargeException oversized) {
                throw new InspectionResponseTooLargeException();
            } catch(att.server.api.internal.WorkerInspectionArtifact.CapacityException full) {
                throw new InspectionCapacityException();
            } catch(att.server.api.internal.WorkerInspectionArtifact.ReadTimeoutException timeout) {
                throw new InspectionTimeoutException();
            }
            deleteSourceOperationDirectory(operationDirectory);
            operationDirectory=null;
            if(candidateWorkspace!=null)activeSourceCandidateRoots.remove(candidateWorkspace);
            candidateWorkspace=null;
            transferred=true;
            return contents;
        } finally {
            if(!transferred) {
                if(contents!=null)contents.close();
                transferLease.close();
            }
            try { deleteSourceOperationDirectory(operationDirectory); }
            finally { if(candidateWorkspace!=null)activeSourceCandidateRoots.remove(candidateWorkspace); }
        }
    }

    private static void deleteSourceOperationDirectory(Path root) throws IOException {
        if (root == null || !Files.exists(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        Files.walkFileTree(root, new java.nio.file.SimpleFileVisitor<Path>() {
            @Override public java.nio.file.FileVisitResult visitFile(Path file,
                    java.nio.file.attribute.BasicFileAttributes attributes) throws IOException {
                Files.deleteIfExists(file);
                return java.nio.file.FileVisitResult.CONTINUE;
            }
            @Override public java.nio.file.FileVisitResult postVisitDirectory(Path directory, IOException failure)
                    throws IOException {
                if (failure != null) throw failure;
                Files.deleteIfExists(directory);
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
    }

    private att.server.api.source.SourceManagementContracts.CandidateValidation executeCandidateValidation(
            String operation,Path packageRoot,Path configFile,String environment,String packageId,
            att.server.api.source.SourceManagementContracts.RevisionSet revisions,String fingerprint,
            Path baselineConfig) throws Exception {
        String registeredPackage="candidate-package".equals(operation)?packageId:null;
        WorkerRequest request=internalSourceOperation(operation,packageRoot,configFile,environment,
                registeredPackage,packageId,revisions,fingerprint);
        request.sourceOperationBaselineConfigPath=baselineConfig==null?null:baselineConfig.toAbsolutePath().normalize().toString();
        att.server.api.source.SourceManagementContracts.CandidateValidation result;
        try(att.server.api.internal.WorkerInspectionArtifact.Contents contents=executeSourceOperation(packageRoot,request)) {
            try {
                result=JSON.readValue(contents.takeResult(),att.server.api.source.SourceManagementContracts.CandidateValidation.class);
                contents.checkDeadline();
            } catch(att.server.api.internal.WorkerInspectionArtifact.ReadTimeoutException timeout) {
                throw new InspectionTimeoutException();
            }
        }
        String expectedDomain="candidate-package".equals(operation)
                ?SourceRevisionDomains.PACKAGE_SOURCE:SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG;
        if(result==null||result.domain==null||!expectedDomain.equals(result.domain.name())
                ||!packageId.equals(result.scopeId)||!fingerprint.equals(result.validationFingerprint)
                ||result.revisions==null||!sameRevisionIdentity(revisions.changeSet,result.revisions.changeSet)
                ||!sameRevisionIdentity(revisions.packageRegistration,result.revisions.packageRegistration)
                ||!sameRevisionIdentity(revisions.configSource,result.revisions.configSource)
                ||!sameRevisionIdentity(revisions.engineSchema,result.revisions.engineSchema)
                ||!sameRevisionIdentity(revisions.packageSourceRevision,result.revisions.packageSourceRevision))
            throw new IOException("Worker candidate validation returned an inconsistent source identity");
        return result;
    }

    private att.server.api.source.SourceManagementContracts.EffectiveResolution executeEffectiveResolution(
            String packageId,String environment,Path packageRoot,Path configFile,
            att.server.api.source.SourceManagementContracts.RevisionSet provenance) throws Exception {
        String fingerprint=provenance==null||provenance.changeSet==null?null:provenance.changeSet.revision;
        WorkerRequest request=internalSourceOperation("effective-resolution",packageRoot,configFile,environment,
                packageId,packageId,provenance,fingerprint);
        request.sourceOperationExpectedManifestDigest=provenance==null||provenance.manifest==null
                ?null:provenance.manifest.revision;
        request.sourceOperationExpectedSchemaRegistryDigest=provenance==null||provenance.engineSchema==null
                ?workerSchemaRegistryDigest:provenance.engineSchema.revision;
        att.server.api.source.SourceManagementContracts.EffectiveResolution result;
        try(att.server.api.internal.WorkerInspectionArtifact.Contents contents=executeSourceOperation(packageRoot,request)) {
            try {
                result=JSON.readValue(contents.takeResult(),att.server.api.source.SourceManagementContracts.EffectiveResolution.class);
                contents.checkDeadline();
            } catch(att.server.api.internal.WorkerInspectionArtifact.ReadTimeoutException timeout) {
                throw new InspectionTimeoutException();
            }
        }
        if(result==null||!packageId.equals(result.packageId)||result.revisions==null
                ||!sameRevisionIdentity(provenance==null?null:provenance.packageRegistration,
                        result.revisions.packageRegistration)
                ||!sameRevisionIdentity(provenance==null?null:provenance.packageSourceRevision,
                        result.revisions.packageSourceRevision)
                ||!sameRevisionIdentity(provenance==null?null:provenance.configSource,result.revisions.configSource)
                ||!sameRevisionIdentity(provenance==null?null:provenance.engineSchema,result.revisions.engineSchema)
                ||!sameRevisionIdentity(provenance==null?null:provenance.manifest,result.revisions.manifest))
            throw new IOException("Worker effective resolution returned an inconsistent source identity");
        return result;
    }

    private WorkerRequest internalSourceOperation(String operation,Path packageRoot,Path configFile,
            String environment,String registeredPackage,String sourcePackageId,
            att.server.api.source.SourceManagementContracts.RevisionSet revisions,String fingerprint) throws Exception {
        WorkerRequest request=inspectionRequest(registeredPackage,packageRoot,environment,configFile);
        request.sourceOperation=operation;
        request.sourceOperationPackageId=sourcePackageId;
        request.sourceOperationEnvironment=environment;
        request.sourceOperationRevisions=revisions;
        request.sourceOperationValidationFingerprint=fingerprint;
        request.sourceOperationExpectedSchemaRegistryDigest=revisions==null||revisions.engineSchema==null
                ?workerSchemaRegistryDigest:revisions.engineSchema.revision;
        request.sourceOperationExpectedManifestDigest=revisions==null||revisions.manifest==null
                ?null:revisions.manifest.revision;
        request.sourceOperationExpectedEffectiveFingerprint=revisions==null||revisions.effectiveConfig==null
                ?null:revisions.effectiveConfig.revision;
        return request;
    }

    private List<Map<String,Object>> safeResourceLimitDiagnostics(Object raw) {
        List<Map<String,Object>> result=new ArrayList<Map<String,Object>>();
        if(raw instanceof List<?>)for(Object value:(List<?>)raw)if(value instanceof Map<?,?>) {
            Map<?,?> source=(Map<?,?>)value;
            if(!"ATT-RESOURCE-LIMIT".equals(source.get("code")))continue;
            Object summary=source.get("summary");
            if(!(summary instanceof String))summary=source.get("message");
            String safeSummary=summary instanceof String
                    ?att.server.api.internal.DiagnosticSanitizer.redactText((String)summary)
                    :"Package inspection exceeded a deterministic scan limit.";
            String name=source.get("limitName") instanceof String?(String)source.get("limitName"):null;
            Number configured=source.get("configuredLimit") instanceof Number?(Number)source.get("configuredLimit"):null;
            Number observed=source.get("observed") instanceof Number?(Number)source.get("observed"):null;
            Map<String,Object> diagnostic=att.server.api.LimitDiagnostic.create("ATT-RESOURCE-LIMIT",safeSummary,
                    name,configured,observed,"package",att.server.api.LimitOutcome.SUBMISSION_REJECTED,"inspection",
                    "Reduce the package scan scope or split the package into bounded units; this is a deterministic limit and does not need a retry.",null);
            if(!diagnostic.isEmpty())result.add(diagnostic);
            if(result.size()>=2)break;
        }
        if(result.isEmpty())result.add(att.server.api.LimitDiagnostic.create("ATT-RESOURCE-LIMIT",
                "Package inspection exceeded a deterministic scan limit.","resourceInspector.scan",null,null,
                "package",att.server.api.LimitOutcome.SUBMISSION_REJECTED,"inspection",
                "Reduce the package scan scope or split the package into bounded units; this is a deterministic limit and does not need a retry.",null));
        return result;
    }
    private void cancelInspectionTask(InspectionTask task) {
        task.cancel(true);
        if(inspectors.remove(task))task.releaseSlot();
    }
    private final class InspectionTask extends FutureTask<Map<String,Object>> implements Comparable<Runnable> {
        private final int priority;
        private final long sequence;
        private final boolean explorerList;
        private final java.util.concurrent.atomic.AtomicBoolean slotReleased=new java.util.concurrent.atomic.AtomicBoolean();
        InspectionTask(WorkerRequest request,long sequence,long queuedAt,Path root) {
            super(()->{inspectionMetrics.record(QUEUE,System.nanoTime()-queuedAt);return runInspectionWorker(root,request);});
            this.sequence=sequence;
            this.explorerList="list".equals(request.inspectionAction);
            // Give at most three short, read-only listings priority before normal work has a turn.
            int credits=explorerList?inspectionExplorerPriorityCredits.getAndUpdate(value->Math.max(0,value-1)):0;
            this.priority=credits>0?0:1;
        }
        @Override public int compareTo(Runnable other) {
            if(this==other)return 0;
            InspectionTask candidate=(InspectionTask)other;
            int byPriority=Integer.compare(priority,candidate.priority);
            return byPriority!=0?byPriority:Long.compare(sequence,candidate.sequence);
        }
        @Override public void run() {
            if(!explorerList)inspectionExplorerPriorityCredits.set(INSPECTION_EXPLORER_PRIORITY_BURST);
            sourcePublicationBarrier.readLock().lock();
            try { super.run(); }
            finally { try { releaseSlot(); } finally { sourcePublicationBarrier.readLock().unlock(); } }
        }
        void releaseSlot() { if(slotReleased.compareAndSet(false,true))inspectionTaskSlots.release(); }
    }
    static List<Map<String,Object>> safeInspectionDiagnostics(List<?> rawDiagnostics,Path root) {
        List<Map<String,Object>> diagnostics=new ArrayList<>();
        for(Object raw:rawDiagnostics)if(raw instanceof Map) {
            @SuppressWarnings("unchecked") Map<String,Object> value=(Map<String,Object>)raw;
            Map<String,Object> safe=new LinkedHashMap<>();
            for(String key:List.of("code","summary","detail","field","file","sourceFile","resourceId","suggestion","packageId")) {
                Object item=value.get(key);
                if(item instanceof String) {
                    String text=att.server.api.internal.DiagnosticSanitizer.redactText((String)item);
                    safe.put(key,att.server.api.internal.DiagnosticSanitizer.redactAbsolutePaths(text,root));
                }
            }
            for(String key:List.of("line","column","sourceColumn"))
                if(value.get(key) instanceof Number)safe.put(key,value.get(key));
            if(!safe.isEmpty())diagnostics.add(safe);
        }
        if(diagnostics.isEmpty())diagnostics.add(Map.of("code","ATT-CFG-001","summary","Package configuration is invalid or incomplete."));
        return diagnostics;
    }
    private JsonNode projectInspectionPaths(JsonNode value,Path root,String field) {
        if(value.isTextual() && "$attDebugKeepDefault".equals(field))return value;
        if(value.isTextual())return JSON.getNodeFactory().textNode(semanticLocation(field)?value.asText():att.server.api.internal.DiagnosticSanitizer.redactAbsolutePaths(value.asText(),root));
        if(value.isObject()){var copy=JSON.createObjectNode();value.fields().forEachRemaining(e->copy.set(e.getKey(),projectInspectionPaths(e.getValue(),root,semanticLocation(field)?field:e.getKey())));return copy;}
        if(value.isArray()){var copy=JSON.createArrayNode();for(JsonNode item:value)copy.add(projectInspectionPaths(item,root,field));return copy;}
        return value;
    }
    private String configuredPackageId(Path root) {
        if(root==null)return null;
        Path normalized=root.toAbsolutePath().normalize();
        for(Map.Entry<String,Path> entry:packageRoots().entrySet())
            if(entry.getValue().toAbsolutePath().normalize().equals(normalized))return entry.getKey();
        return null;
    }
    private static List<Map<String,String>> diagnosticTargets(WorkerRequest request) {
        List<Map<String,String>> targets=new ArrayList<>();
        if(request.inspectionTargetId!=null) {
            Map<String,String> target=new LinkedHashMap<>();
            if(request.inspectionType!=null)target.put("type",request.inspectionType);
            target.put("id",request.inspectionTargetId);targets.add(target);return targets;
        }
        Object rawWorkloads=request.inlineLoadScenario==null?null:request.inlineLoadScenario.get("workloads");
        if(rawWorkloads instanceof List<?>)for(Object raw:(List<?>)rawWorkloads) {
            if(!(raw instanceof Map<?,?>))continue;
            Object rawTarget=((Map<?,?>)raw).get("target");if(!(rawTarget instanceof Map<?,?>))continue;
            Map<?,?> source=(Map<?,?>)rawTarget;Object type=source.get("type"),id=source.get("id");
            if(type instanceof String&&id instanceof String) {
                Map<String,String> target=new LinkedHashMap<>();target.put("type",(String)type);target.put("id",(String)id);
                if(!targets.contains(target))targets.add(target);
                if(targets.size()>=32)break;
            }
        }
        return targets;
    }
    private static String inspectionEnvironment(String value,String name) {
        if(value==null||!value.trim().matches("[A-Za-z][A-Za-z0-9_-]{0,31}"))throw new IllegalArgumentException(name+" must be a valid profile name");
        return value.trim();
    }
    private Map<String,Object> runInspectionWorker(Path root,WorkerRequest request) throws Exception {
        PackageRegistry.Snapshot registry=packageRegistry.snapshot();
        boolean privateCandidateRoot=isActiveSourceCandidateRoot(root,request);
        boolean liveRoot=validateInspectionLiveRoot(root,request);
        if(request.registeredPackageId!=null&&!request.registeredPackageId.isBlank()
                &&!privateCandidateRoot&&!liveRoot
                &&!(sourceFileTransaction.ownsRevision(SourceRevisionDomains.PACKAGE_SOURCE,request.registeredPackageId,
                        registry.packages.get(request.registeredPackageId),root)
                    ||sourceFileTransaction.ownsExecutionRevision(SourceRevisionDomains.PACKAGE_SOURCE,
                        request.registeredPackageId,registry.packages.get(request.registeredPackageId),root)))
            throw new StaleCursorException();
        if(request.registeredPackageId!=null&&!request.registeredPackageId.isBlank()
                &&!registry.revision.equals(request.packageRegistryRevision))throw new StaleCursorException();
        String affinity=inspectionAffinity(root,request);
        InspectionWorker worker=acquireInspectionWorker(affinity);
        long started=System.nanoTime();
        try {
            Map<String,Object> response=worker.request(root,request);
            PackageRegistry.Snapshot after=packageRegistry.snapshot();
            if(!registry.revision.equals(after.revision))throw new StaleCursorException();
            return response;
        }
        finally { inspectionMetrics.record(DISPATCH,System.nanoTime()-started);worker.lock.unlock(); }
    }

    private boolean validateInspectionLiveRoot(Path root,WorkerRequest request) throws Exception {
        if(request==null||!"LIVE".equals(request.inspectionSourceRole))return false;
        boolean shared=Boolean.TRUE.equals(request.inspectionSharedConfiguration);
        String packageId=shared?null:request.registeredPackageId;
        if(!shared&&(packageId==null||packageId.isBlank()))throw new StaleCursorException();
        ResolvedLiveSourceContext context=resolveLiveSourceContext(packageId,request.environment);
        Path requestedRoot=root.toAbsolutePath().normalize();
        Path requestedConfig=Path.of(request.config).toAbsolutePath().normalize().toRealPath();
        if(!context.packageRegistryRevision().equals(request.packageRegistryRevision)
                ||!context.workerRoot().equals(requestedRoot)
                ||!context.globalConfigPath().equals(requestedConfig))throw new StaleCursorException();
        validateLiveSourceContext(context);
        return true;
    }

    private static boolean candidateSourceOperation(WorkerRequest request) {
        return request!=null&&("candidate-package".equals(request.sourceOperation)
                ||"candidate-central".equals(request.sourceOperation)
                ||"testcase-snapshot".equals(request.sourceOperation)
                ||"effective-resolution".equals(request.sourceOperation));
    }

    private boolean isActiveSourceCandidateRoot(Path root,WorkerRequest request) {
        if(!candidateSourceOperation(request)||root==null)return false;
        Path normalized=root.toAbsolutePath().normalize();
        Path workspace=sourceCandidateWorkspace(normalized,request.sourceOperation);
        return workspace!=null&&activeSourceCandidateRoots.contains(workspace)
                &&isPrivateSourceCandidateRoot(normalized,request.sourceOperation);
    }

    private boolean isPrivateSourceCandidateRoot(Path normalized,String operation) {
        if(normalized==null)return false;
        Path immediateParent=normalized.getParent();
        Path workspace=sourceCandidateWorkspace(normalized,operation);
        if(workspace==null)return false;
        String workspaceName=workspace.getFileName()==null?"":workspace.getFileName().toString();
        String rootName=normalized.getFileName()==null?"":normalized.getFileName().toString();
        boolean validLayout;
        if(workspaceName.startsWith("att-source-candidate-")) {
            validLayout=("candidate-central".equals(operation)&&"runtime".equals(rootName))
                    ||(!"candidate-central".equals(operation)&&"package".equals(rootName));
        } else if(workspaceName.startsWith("att-config-impact-")) {
            boolean centralRoot=immediateParent!=null&&immediateParent.equals(workspace)
                    &&"candidate-central".equals(operation)
                    &&("base".equals(rootName)||"candidate".equals(rootName));
            boolean packageSnapshot=immediateParent!=null
                    &&immediateParent.getFileName()!=null
                    &&"packages".equals(immediateParent.getFileName().toString())
                    &&("candidate-package".equals(operation)||"effective-resolution".equals(operation))
                    &&rootName.matches("[0-9]{3}");
            validLayout=centralRoot||packageSnapshot;
        } else return false;
        if(!validLayout)return false;
        try {
            Path canonicalWorkspace=workspace.toRealPath();
            Path canonicalParent=immediateParent.toRealPath();
            Path canonicalRoot=normalized.toRealPath();
            if(!canonicalWorkspace.equals(workspace)||!canonicalRoot.equals(normalized)
                    ||!canonicalParent.equals(immediateParent)
                    ||Files.isSymbolicLink(workspace)||Files.isSymbolicLink(immediateParent)
                    ||Files.isSymbolicLink(normalized)
                    ||!Files.isDirectory(workspace,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    ||!Files.isReadable(workspace)||!Files.isExecutable(workspace)
                    ||!ServerConfig.hasReadSearchPermissionBits(workspace)
                    ||!Files.isDirectory(immediateParent,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    ||!Files.isReadable(immediateParent)||!Files.isExecutable(immediateParent)
                    ||!ServerConfig.hasReadSearchPermissionBits(immediateParent)
                    ||!Files.isDirectory(normalized,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    ||!Files.isReadable(normalized)||!Files.isExecutable(normalized)
                    ||!ServerConfig.hasReadSearchPermissionBits(normalized))return false;
            try {
                Set<java.nio.file.attribute.PosixFilePermission> permissions=
                        Files.getPosixFilePermissions(workspace,java.nio.file.LinkOption.NOFOLLOW_LINKS);
                if(permissions.stream().anyMatch(permission->permission.name().startsWith("GROUP_")
                        ||permission.name().startsWith("OTHERS_")))return false;
            } catch(UnsupportedOperationException ignored) { }
            return true;
        } catch(Exception invalid) { return false; }
    }

    private Path registerActiveSourceCandidateRoot(Path root,String operation) throws IOException {
        if(!candidateSourceOperation(operation)||root==null)return null;
        Path normalized=root.toAbsolutePath().normalize();
        if(!isPrivateSourceCandidateRoot(normalized,operation))return null;
        Path workspace=sourceCandidateWorkspace(normalized,operation);
        Path canonicalWorkspace=workspace.toRealPath();
        activeSourceCandidateRoots.add(canonicalWorkspace);
        return canonicalWorkspace;
    }

    private static Path sourceCandidateWorkspace(Path normalized,String operation) {
        if(normalized==null)return null;
        Path parent=normalized.getParent();
        if(parent==null||parent.getFileName()==null)return null;
        String parentName=parent.getFileName().toString();
        if(parentName.startsWith("att-source-candidate-")||parentName.startsWith("att-config-impact-"))
            return parent;
        Path workspace=parent.getParent();
        if("packages".equals(parentName)&&workspace!=null&&workspace.getFileName()!=null
                &&workspace.getFileName().toString().startsWith("att-config-impact-")
                &&("candidate-package".equals(operation)||"effective-resolution".equals(operation)))
            return workspace;
        return null;
    }

    private static boolean candidateSourceOperation(String operation) {
        return "candidate-package".equals(operation)||"candidate-central".equals(operation)
                ||"testcase-snapshot".equals(operation)||"effective-resolution".equals(operation);
    }
    String inspectionCacheToken(Object context) throws Exception {
        javax.crypto.Mac mac=javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(cursorKey,"HmacSHA256"));
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(JSON.writeValueAsBytes(context)));
    }
    private void warmInspectionSafely() {
        if(closing||inspectors.getActiveCount()>0||!inspectors.getQueue().isEmpty())return;
        List<ServerConfig.WarmupKey> keys=config.inspection.warmup.keys();
        for(int slot=0;slot<config.inspection.warmup.workers();slot++) {
            InspectionWorker worker=inspectionWorkerPool.get(slot);
            if(!worker.lock.tryLock())continue;
            try {
                if(closing||inspectors.getActiveCount()>0||!inspectors.getQueue().isEmpty())return;
                if(worker.process!=null&&!worker.process.isAlive())worker.discard();
                List<ServerConfig.WarmupKey> assigned=new ArrayList<>();
                for(int i=slot;i<keys.size();i+=config.inspection.warmup.workers())assigned.add(keys.get(i));
                if(assigned.isEmpty()&&!packageRoots().isEmpty())assigned.add(new ServerConfig.WarmupKey(packageRoots().keySet().iterator().next(),null));
                for(ServerConfig.WarmupKey key:assigned) {
                    PackageRegistry.Snapshot registry=packageRegistry.snapshot();
                    InspectionWorker.WarmupStateKey stateKey=new InspectionWorker.WarmupStateKey(key,registry.revision);
                    worker.warmAttempts.keySet().removeIf(previous->previous.key.equals(key)&&!previous.registryRevision.equals(registry.revision));
                    worker.warmed.removeIf(previous->previous.key.equals(key)&&!previous.registryRevision.equals(registry.revision));
                    int attempts=worker.warmAttempts.getOrDefault(stateKey,0);
                    if(worker.warmed.contains(stateKey)||System.nanoTime()<worker.warmRetryAt)continue;
                    if(attempts>=3){attempts=0;worker.warmAttempts.put(stateKey,0);}
                    worker.warmAttempts.put(stateKey,attempts+1);
                    worker.warming=true;
                    packageRegistry.markWarming(key.packageId(),registry.revision);
                    boolean ready=false;
                    try {
                        ResolvedLiveSourceContext context=resolveLiveSourceContext(registry,key.packageId(),key.environment());
                        Path root=context.workerRoot();
                        WorkerRequest request=liveInspectionRequest(context);
                        request.inspectionAction="list";request.inspectionType="template";request.inspectionLimit=1;request.inspectionOffset=0;
                        Map<String,Object> response=worker.request(root,request);
                        validateLiveSourceContext(context);
                        if(!response.containsKey("errorCode")){worker.warmed.add(stateKey);ready=true;}
                    } catch(Exception ignored) { /* No package contents or paths in background failure logs. */ }
                    finally {
                        worker.warming=false;worker.warmRetryAt=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(250L<<attempts);
                        if(ready)packageRegistry.markReady(key.packageId(),registry.revision);
                        else packageRegistry.markRegistered(key.packageId(),registry.revision);
                    }
                    return;
                }
            } finally {worker.lock.unlock();}
        }
    }
    private String inspectionAffinity(Path root,WorkerRequest request) throws Exception {
        return att.server.api.internal.InspectionRefreshIdentity.requested(root,request);
    }
    private InspectionWorker acquireInspectionWorker(String affinity) throws InterruptedException {
        int size=inspectionWorkerPool.size();
        int first=(int)Math.floorMod(inspectionWorkerSelection.getAndIncrement(),(long)size);
        for(int offset=0;offset<size;offset++) {
            InspectionWorker worker=inspectionWorkerPool.get((first+offset)%size);
            if(worker.lock.tryLock()) {
                if(worker.process!=null&&worker.process.isAlive()&&worker.holds(affinity))return worker;
                worker.lock.unlock();
            }
        }
        for(int offset=0;offset<size;offset++) {
            InspectionWorker worker=inspectionWorkerPool.get((first+offset)%size);
            if(worker.lock.tryLock())return worker;
        }
        // Interactive demand may cancel a background preload when every Worker is occupied.
        for(InspectionWorker candidate:inspectionWorkerPool)if(candidate.warming)candidate.kill();
        InspectionWorker worker=inspectionWorkerPool.get(first);
        worker.lock.lockInterruptibly();
        return worker;
    }
    private final class InspectionWorker implements AutoCloseable {
        final ReentrantLock lock=new ReentrantLock();
        private volatile boolean warming;
        private final Map<WarmupStateKey,Integer> warmAttempts=new LinkedHashMap<>();
        private final java.util.Set<WarmupStateKey> warmed=new java.util.HashSet<>();
        private long warmRetryAt;
        private final java.util.LinkedHashSet<String> retained=new java.util.LinkedHashSet<>();
        boolean holds(String key){synchronized(retained){return retained.contains(key);}}
        void retainActualKeys(Map<String,Object> metrics) {
            synchronized(retained) {
                retained.clear();
                Object keys=metrics.get("retainedAffinityKeys");
                if(keys instanceof List)for(Object key:(List<?>)keys)
                    if(key instanceof String&&((String)key).matches("[A-Za-z0-9_-]{43}")&&retained.size()<6)retained.add((String)key);
            }
        }
        private volatile Map<String,Object> metrics=Collections.emptyMap();
        private volatile Process process;
        private volatile ProcessStderrRouter stderrRouter;
        private volatile InspectionProtocolReader reader;
        private volatile OutputStream writer;
        private volatile WorkerRequest diagnosticRequest;

        private record WarmupStateKey(ServerConfig.WarmupKey key,String registryRevision) { }

        Map<String,Object> request(Path root,WorkerRequest request) throws Exception {
            request.expectedSchemaRegistryDigest=workerSchemaRegistryDigest;
            diagnosticRequest=request;
            ensureStarted(root,Boolean.TRUE.equals(request.inspectionSharedConfiguration),request);
            java.util.concurrent.atomic.AtomicBoolean timedOut=new java.util.concurrent.atomic.AtomicBoolean();
            ScheduledFuture<?> watchdog=inspectionWatchdogs.schedule(()->{
                timedOut.set(true);
                kill();
            },config.inspection.timeoutMs,TimeUnit.MILLISECONDS);
            try {
                writer.write(workerRequestBytes(request));
                writer.write('\n');
                writer.flush();
                JsonNode result=null;
                String errorCode=null;
                Map<String,Object> workerDiagnostic=null;
                long total=0;
                while(result==null) {
                    String line=reader.readLine(config.inspection.maxResponseBytes);
                    if(line==null)throw new IllegalStateException("Package inspection Worker exited before completing the request");
                    if("\u0000OVERSIZED".equals(line))throw new InspectionResponseTooLargeException();
                    total+=line.getBytes(StandardCharsets.UTF_8).length+1L;
                    if(total>config.inspection.maxResponseBytes)throw new InspectionResponseTooLargeException();
                    JsonNode event=JSON.readTree(line);
                    if(event==null||!event.isObject())continue;
                    String eventJob=event.path("jobId").asText(null);
                    if(eventJob!=null&&!eventJob.equals(request.jobId))
                        throw new IllegalStateException("Package inspection Worker returned an event for another request");
                    String kind=event.path("type").asText("");
                    if("PROTECTED_DIAGNOSTIC".equalsIgnoreCase(kind)) {
                        String details=event.path("details").asText("");
                        String stage=event.path("stage").asText("validation.unknown");
                        if(!details.isBlank())logProtectedInspectorFailure(request,
                                process==null?null:process.pid(),stage,details);
                        continue;
                    }
                    if("DIAGNOSTIC".equalsIgnoreCase(kind)) {
                        errorCode=event.path("code").asText(null);
                        workerDiagnostic=JSON.convertValue(event,Map.class);
                    }
                    if("RESULT".equalsIgnoreCase(kind))result=event;
                }
                if(timedOut.get())throw new InspectionTimeoutException();
                if(result.path("exitCode").asInt(3)!=0&&errorCode==null)
                    throw new IllegalStateException("Package inspection Worker did not complete successfully");
                Map<String,Object> response=new LinkedHashMap<>();
                if(result.path("inspectionMetrics").isObject()) {
                    Map<String,Object> reported=JSON.convertValue(result.path("inspectionMetrics"),Map.class);
                    if(result.path("inspectionMetricsDelta").asBoolean(false)) {
                        Map<String,Object> merged=new LinkedHashMap<>(metrics);merged.putAll(reported);metrics=merged;
                    } else metrics=reported;
                    retainActualKeys(metrics);
                }
                else {metrics=Collections.emptyMap();synchronized(retained){retained.clear();}}
                inspectionMetrics.add(RESPONSE_BYTES,total);
                if(errorCode!=null) {
                    response.put("errorCode",errorCode);
                    if(workerDiagnostic!=null) {
                        Object protectedCause=workerDiagnostic.get("protectedCause");
                        if(protectedCause instanceof String&&!((String)protectedCause).isBlank())
                            logProtectedInspectorFailure(request,process==null?null:process.pid(),
                                    workerDiagnostic.get("stage") instanceof String
                                            ?(String)workerDiagnostic.get("stage"):"inspection.worker",
                                    (String)protectedCause);
                        Map<String,Object> diagnostic=new LinkedHashMap<>();
                        for(String key:List.of("code","summary","detail","field","file","suggestion","resourceId","sourceFile","packageId",
                                "limitName","scope","outcome","stage","remediationHint","artifactRef")) {
                            Object value=workerDiagnostic.get(key);
                            if(value instanceof String)diagnostic.put(key,value);
                        }
                        for(String key:List.of("line","column","sourceColumn","configuredLimit","limit","observed","actual","usage"))
                            if(workerDiagnostic.get(key) instanceof Number)diagnostic.put(key,workerDiagnostic.get(key));
                        Object summary=diagnostic.get("summary");
                        if(!(summary instanceof String)||((String)summary).isBlank()) {
                            Object message=workerDiagnostic.get("message");
                            if(message instanceof String&&!((String)message).isBlank())diagnostic.put("summary",message);
                        }
                        if(!diagnostic.isEmpty())response.put("diagnostics",Collections.singletonList(diagnostic));
                    }
                    return response;
                }
                JsonNode inspection=result.path("result").path("summary").path("inspection");
                if(!inspection.isObject())throw new IllegalStateException("Package inspection Worker returned no inspection data");
                response.put("inspection",JSON.convertValue(inspection,Map.class));
                return response;
            } catch(Exception error) {
                Long failedPid=process==null?null:process.pid();
                if(!timedOut.get()&&!expectedInspectorFailure(error)) {
                    java.io.StringWriter trace=new java.io.StringWriter();
                    error.printStackTrace(new java.io.PrintWriter(trace));
                    logProtectedInspectorFailure(request,failedPid,"inspector.transport",trace.toString());
                }
                discard();
                if(timedOut.get())throw new InspectionTimeoutException();
                throw error;
            } finally {
                watchdog.cancel(false);
                ProcessStderrRouter stderr=stderrRouter;
                if(stderr!=null)stderr.flushInspectorProcessTail();
            }
        }

        private void ensureStarted(Path root,boolean shared,WorkerRequest request) throws Exception {
            if(closing)throw new InterruptedException("Server is shutting down");
            Process current=process;
            if(current!=null&&current.isAlive())return;
            discard();
            if(shared) {
                Path requestedRoot=root.toRealPath();
                Path configuredRoot="LIVE".equals(request.inspectionSourceRole)
                        ?resolveLiveSourceContext(null,request.environment).globalConfigRoot():centralSourceRoot();
                if(!requestedRoot.equals(configuredRoot))throw new NotFoundException();
            } else if(!isActiveSourceCandidateRoot(root,request)&&!validateInspectionLiveRoot(root,request))
                validatePackageRoot(root);
            List<String> classpathEntries=workerClasspath();
            String cp=String.join(java.io.File.pathSeparator,classpathEntries);
            ProcessBuilder builder=new ProcessBuilder(config.javaExecutable.toString(),"-Xmx"+config.inspection.heapMaxMb+"m",
                    "-cp",cp,"att.worker.WorkerMain","--inspection-daemon");
            builder.directory(root.toFile());
            long startupStarted=System.nanoTime();
            Process started=startWorkerProcess(builder);
            inspectionMetrics.record(STARTUP,System.nanoTime()-startupStarted);
            process=started;
            stderrRouter=ProcessStderrRouter.inspector(started.getErrorStream(),started.pid());
            inspectionProcesses.put(started,Boolean.TRUE);
            writer=started.getOutputStream();
            reader=new InspectionProtocolReader(new InputStreamReader(started.getInputStream(),StandardCharsets.UTF_8));
            if(closing){discard();throw new InterruptedException("Server is shutting down");}
        }

        private void kill() {
            Process current=process;
            if(current!=null&&current.isAlive())forceTree(current);
        }

        private void discard() {
            Process current=process;
            Long currentPid=current==null?null:current.pid();
            process=null;
            metrics=Collections.emptyMap();
            synchronized(retained){retained.clear();}
            warmed.clear();
            if(!warming){warmAttempts.clear();warmRetryAt=0;}
            InspectionProtocolReader input=reader;reader=null;
            OutputStream output=writer;writer=null;
            ProcessStderrRouter stderr=stderrRouter;stderrRouter=null;
            if(current!=null) {
                if(current.isAlive())current.destroyForcibly();
                inspectionProcesses.remove(current);
            }
            if(stderr!=null)stderr.close();
            try { if(input!=null)input.close(); }
            catch(Exception closeFailure) {
                logInspectorCleanupFailure(diagnosticRequest,currentPid,"inspector.protocol-input.close",closeFailure);
            }
            try { if(output!=null)output.close(); }
            catch(Exception closeFailure) {
                logInspectorCleanupFailure(diagnosticRequest,currentPid,"inspector.protocol-output.close",closeFailure);
            }
        }

        private void logInspectorCleanupFailure(WorkerRequest request,Long pid,String stage,Exception failure) {
            java.io.StringWriter trace=new java.io.StringWriter();
            failure.printStackTrace(new java.io.PrintWriter(trace));
            logProtectedInspectorFailure(request,pid,stage,trace.toString());
        }

        @Override public void close() {
            Process current=process;
            kill();
            try {if(!lock.tryLock(5,TimeUnit.SECONDS)){java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning("Inspection Worker cleanup lock did not quiesce");return;}}
            catch(InterruptedException interrupted){Thread.currentThread().interrupt();return;}
            try {
                discard();
                if(current!=null)try{current.waitFor(config.gracefulStopMs,TimeUnit.MILLISECONDS);}
                catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
            } finally {lock.unlock();}
        }
    }
    private String encodeCursor(String packageId,String type,String query,String sort,String direction,int offset,String revision,String principal) throws Exception {
        Map<String,Object> payload=new LinkedHashMap<>();payload.put("packageId",packageId);payload.put("type",type);payload.put("query",query);payload.put("sort",sort);payload.put("direction",direction);payload.put("offset",offset);payload.put("revision",revision);payload.put("principal",principal);
        byte[] nonce=new byte[12];cursorRandom.nextBytes(nonce);
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.ENCRYPT_MODE,new SecretKeySpec(cursorKey,"AES"),new GCMParameterSpec(128,nonce));
        byte[] ciphertext=cipher.doFinal(JSON.writeValueAsBytes(payload));byte[] token=new byte[nonce.length+ciphertext.length];
        System.arraycopy(nonce,0,token,0,nonce.length);System.arraycopy(ciphertext,0,token,nonce.length,ciphertext.length);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(token);
    }
    private void signConfigurationSourceReferences(String packageId,Map<String,Object> source) throws Exception {
        Object rawOrigin=source.get("logicalPath"),rawReferences=source.get("fileReferences");
        if(!(rawOrigin instanceof String)||!(rawReferences instanceof List))return;
        String origin=(String)rawOrigin;
        if(packageId.isEmpty()) {
            ((List<?>)rawReferences).removeIf(raw->!(raw instanceof Map)
                    ||!String.valueOf(((Map<?,?>)raw).get("logicalPath")).startsWith("config/"));
        }
        for(Object raw:(List<?>)rawReferences)if(raw instanceof Map) {
            @SuppressWarnings("unchecked") Map<String,Object> reference=(Map<String,Object>)raw;
            Object target=reference.get("logicalPath");
            if(target instanceof String)reference.put("referenceId",encodeConfigurationSourceReference(packageId,origin,(String)target));
        }
    }
    private String encodeConfigurationSourceReference(String packageId,String origin,String target) throws Exception {
        Map<String,Object> payload=new LinkedHashMap<>();payload.put("kind","configuration-source-reference");
        payload.put("packageId",packageId);payload.put("origin",origin);payload.put("target",target);
        if(packageId.isEmpty())payload.put("scope","shared-configuration");
        byte[] nonce=new byte[12];cursorRandom.nextBytes(nonce);
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.ENCRYPT_MODE,new SecretKeySpec(cursorKey,"AES"),new GCMParameterSpec(128,nonce));
        byte[] encrypted=cipher.doFinal(JSON.writeValueAsBytes(payload));byte[] token=new byte[nonce.length+encrypted.length];
        System.arraycopy(nonce,0,token,0,nonce.length);System.arraycopy(encrypted,0,token,nonce.length,encrypted.length);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(token);
    }
    private JsonNode decodeConfigurationSourceReference(String token) {
        try {
            if(token==null||token.length()>4096)throw new IllegalArgumentException();
            byte[] bytes=Base64.getUrlDecoder().decode(token);if(bytes.length<28)throw new IllegalArgumentException();
            byte[] nonce=java.util.Arrays.copyOfRange(bytes,0,12),encrypted=java.util.Arrays.copyOfRange(bytes,12,bytes.length);
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.DECRYPT_MODE,new SecretKeySpec(cursorKey,"AES"),new GCMParameterSpec(128,nonce));
            JsonNode claim=JSON.readTree(cipher.doFinal(encrypted));
            if(!"configuration-source-reference".equals(claim.path("kind").asText())
                    ||(claim.path("packageId").asText().isBlank()&&!"shared-configuration".equals(claim.path("scope").asText()))||claim.path("origin").asText().isBlank()
                    ||claim.path("target").asText().isBlank())throw new IllegalArgumentException();
            return claim;
        } catch(Exception invalid) { throw new NotFoundException(); }
    }
    private Cursor decodeCursor(String token,String packageId,String type,String query,String sort,String direction,String principal) throws Exception {
        if(token.length()>4096)throw new IllegalArgumentException("cursor is too long");byte[] bytes;
        try{bytes=Base64.getUrlDecoder().decode(token);}catch(IllegalArgumentException bad){throw new IllegalArgumentException("cursor is invalid");}
        if(bytes.length<28)throw new IllegalArgumentException("cursor is invalid");
        byte[] nonce=java.util.Arrays.copyOfRange(bytes,0,12),ciphertext=java.util.Arrays.copyOfRange(bytes,12,bytes.length),payload;
        try{Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.DECRYPT_MODE,new SecretKeySpec(cursorKey,"AES"),new GCMParameterSpec(128,nonce));payload=cipher.doFinal(ciphertext);}
        catch(Exception bad){throw new IllegalArgumentException("cursor is invalid");}
        JsonNode value;try{value=JSON.readTree(payload);}catch(Exception bad){throw new IllegalArgumentException("cursor is invalid");}
        if(!packageId.equals(value.path("packageId").asText())||!java.util.Objects.equals(type,value.path("type").isNull()?null:value.path("type").asText())||!query.equals(value.path("query").asText())||!sort.equals(value.path("sort").asText())||!direction.equals(value.path("direction").asText())||!principal.equals(value.path("principal").asText()))throw new IllegalArgumentException("cursor does not match this resource query");
        int offset=value.path("offset").asInt(-1);String revision=value.path("revision").asText("");if(offset<1||offset>20000||!revision.matches("[a-f0-9]{64}"))throw new IllegalArgumentException("cursor is invalid");return new Cursor(offset,revision);
    }
    private static boolean containsControl(String value){for(int i=0;i<value.length();i++)if(Character.isISOControl(value.charAt(i)))return true;return false;}
    List<LoadSchedule> loadSchedules() throws Exception {requireSchedulingEnabled();return store.schedules();}
    LoadSchedule loadSchedule(String id) throws Exception {requireSchedulingEnabled();LoadSchedule schedule=store.schedule(id);if(schedule==null)throw new NotFoundException();return schedule;}
    /** List responses stay summary-only; detail may add an owner-scoped editable projection. */
    Map<String,Object> loadScheduleListView(LoadSchedule schedule,String principal) {
        return loadScheduleView(schedule,principal,false);
    }
    Map<String,Object> loadScheduleView(LoadSchedule schedule,String principal) {
        return loadScheduleView(schedule,principal,true);
    }
    private Map<String,Object> loadScheduleView(LoadSchedule schedule,String principal,boolean detail) {
        Map<String,Object> view=loadScheduleView(schedule);
        if(schedule.sourceJobId!=null)try {ownedExecutionSpec(schedule.sourceJobId,principal);view.put("sourceJobId",schedule.sourceJobId);}catch(Exception unavailable){}
        if(schedule.savedScenarioId!=null)try {
            if(store.savedLoadScenario(schedule.savedScenarioId,savedScenarioOwner(principal))!=null) {
                view.put("savedScenarioId",schedule.savedScenarioId);view.put("savedScenarioRevision",schedule.savedScenarioRevision);
            }
        } catch(Exception unavailable) { /* provenance is private and optional */ }
        if(detail) {
            boolean canEditAdvanced=canEditAdvancedSettings(schedule,principal);
            view.put("canEditAdvancedSettings",Boolean.valueOf(canEditAdvanced));
            if(canEditAdvanced) putExecutionSettings(view,schedule);
        }
        return view;
    }
    private static boolean canEditAdvancedSettings(LoadSchedule schedule,String principal) {
        if(principal==null || principal.isBlank()) return false;
        if(principal.equals(schedule.createdBy)) return true;
        return schedule.executionPrincipal!=null && !schedule.executionPrincipal.isBlank() && principal.equals(schedule.executionPrincipal);
    }
    /** @deprecated use {@link #canEditAdvancedSettings}; kept as an alias for call sites that mean ownership. */
    private static boolean canDiscloseExecutionSettings(LoadSchedule schedule,String principal) {
        return canEditAdvancedSettings(schedule,principal);
    }
    private static void putExecutionSettings(Map<String,Object> view,LoadSchedule schedule) {
        Map<String,Object> settings=new LinkedHashMap<>();
        if(schedule.inlineScenario!=null) {
            for(String field:List.of("thresholds","evidence","testdata","execution","seed")) {
                Object value=schedule.inlineScenario.get(field);
                if(value!=null)settings.put(field,value);
            }
        }
        view.put("executionSettings",settings);
    }
    private static void rejectUnauthorizedAdvancedOverrides(JsonNode overrides) {
        if(overrides==null || !overrides.isObject()) return;
        for(String field:List.of("thresholds","evidence","testdata","execution","seed")) {
            if(overrides.has(field))throw new IllegalArgumentException("Advanced LOAD settings cannot be replaced without access to the retained values");
        }
        JsonNode workloads=overrides.get("workloads");
        if(workloads==null || !workloads.isArray()) return;
        for(JsonNode patch:workloads) {
            if(patch==null || !patch.isObject()) continue;
            for(String field:List.of("thresholds","evidence","testdata","execution","inputs","vars","mix")) {
                if(patch.has(field))throw new IllegalArgumentException("Advanced LOAD settings cannot be replaced without access to the retained values");
            }
        }
    }
    Map<String,Object> loadScheduleView(LoadSchedule schedule) {
        Map<String,Object> view=JSON.convertValue(schedule,Map.class);
        view.remove("sourceJobId");view.remove("savedScenarioId");view.remove("savedScenarioRevision");view.remove("runInput");view.remove("listSummary");view.put("executionType","load".equals(schedule.effectiveJobType())?"load":"run");
        view.put("revisionPolicy",schedule.expectedRevisionDigest!=null?effectivePackageChangePolicy(schedule):"validate-current-package");
        view.put("effectivePackageChangePolicy",effectivePackageChangePolicy(schedule));view.put("serverPackageChangePolicy",config.scheduling.packageChangePolicy);
        view.put("storedRevisionDigest",schedule.expectedRevisionDigest);view.remove("packageRootIdentity");
        view.remove("sourceLeaseId");view.remove("liveSourceProvenance");
        if(schedule.sourceProvenance!=null)projectSnapshotAvailability(view,scheduleSourceOwner(schedule.id,schedule.snapshotVersion));
        view.remove("inlineScenario");view.remove("inlineDebugInput");view.remove("inlineDebugTestdataPaths");view.remove("debugResourceId");view.remove("expectedRevisionDigest");view.remove("catalogSnapshot");
        view.put("jobType",schedule.effectiveJobType());
        view.put("targetIdentity",schedule.inlineScenario==null?(schedule.listSummary==null?Map.of():schedule.listSummary):JobListIdentity.load(JSON.valueToTree(schedule.inlineScenario)));
        view.put("inlineSnapshot",Boolean.valueOf(schedule.inlineScenario!=null||schedule.inlineDebugInput!=null||schedule.runInput!=null));
        if(schedule.runInput!=null) {
            Object target=schedule.runInput.get("target");
            if(target instanceof Map)view.put("debugTarget",target);
            else if(schedule.runInput.get("nativeCaseDefinitionId") instanceof String definitionId) {
                view.put("target",Map.of("type","nativeCase","definitionId",definitionId));
                view.put("selectedCaseIds",schedule.runInput.get("nativeResolvedCaseIds"));
            } else if(schedule.runInput.get("nativeSuiteDefinitionIds") instanceof List<?> definitionIds) {
                view.put("target",Map.of("type","nativeSuite","definitionIds",definitionIds,
                        "selection",Map.of("qualifiedCaseIds",schedule.runInput.get("nativeSuiteQualifiedCaseIds"))));
                view.put("selectedCaseIds",schedule.runInput.get("nativeSuiteQualifiedCaseIds"));
            }
            else view.put("selectedCaseIds",schedule.runInput.get("caseIds"));
            Map<String,Object> runOptions=new LinkedHashMap<>();
            Object options=schedule.runInput.get("options");
            if(options instanceof Map<?,?> map) {
                Object debug=map.get("debug"); if(debug instanceof Boolean)runOptions.put("debug",debug);
                Object failFast=map.get("failFast"); if(failFast instanceof Boolean)runOptions.put("failFast",failFast);
            }
            Object diagnostic=schedule.runInput.get("diagnosticMode");
            if(diagnostic instanceof Boolean && !runOptions.containsKey("debug"))runOptions.put("debug",diagnostic);
            // Case RUN WorkerRequests store failFast at the top level after RunDefinition.parse().
            Object retainedFailFast=schedule.runInput.get("failFast");
            if(retainedFailFast instanceof Boolean && !runOptions.containsKey("failFast"))runOptions.put("failFast",retainedFailFast);
            if(!runOptions.containsKey("debug"))runOptions.put("debug",Boolean.FALSE);
            if(!runOptions.containsKey("failFast"))runOptions.put("failFast",Boolean.FALSE);
            view.put("runOptions",runOptions);
        }
        if("debug".equals(schedule.effectiveJobType()))view.put("debugTarget",Map.of("type",schedule.debugTargetType,"id",schedule.debugTargetId));
        return view;
    }

    private void projectSnapshotAvailability(Map<String,Object> view,String owner) {
        boolean available=jobSourceClosures.hasOwner(owner);
        if(!available&&owner!=null&&owner.startsWith(JobSourceClosureStore.JOB_OWNER_PREFIX)) {
            String jobId=owner.substring(JobSourceClosureStore.JOB_OWNER_PREFIX.length());
            try {
                Map<String,Object> identity=store.privateJobSourceIdentity(jobId);
                if(identity!=null&&"job-owned-v4".equals(identity.get("sourceFormat"))) {
                    Object rawDigest=identity.get("sourceInventoryDigest");
                    available=rawDigest instanceof String digest
                            &&JobOwnedSourceBinding.matchesDigest(config.dataDir.resolve("jobs"),jobId,digest);
                }
            } catch(Exception unavailable) { available=false; }
        }
        view.put("sourceSnapshotAvailable",available);
        Object raw=view.get("sourceProvenance");
        if(raw instanceof Map<?,?> source) {
            Map<String,Object> projected=new LinkedHashMap<>();
            for(Map.Entry<?,?> entry:source.entrySet())if(entry.getKey() instanceof String key)projected.put(key,entry.getValue());
            projected.put("snapshotState",available?"RETAINED":"UNAVAILABLE");
            if(available)projected.remove("requiredAction");
            else projected.put("requiredAction","Review and replace this execution snapshot before running it again.");
            view.put("sourceProvenance",projected);
        }
        if(!available)view.put("requiredAction","validate-again");
    }
    List<Map<String,Object>> loadScheduleExecutions(String id,int limit) throws Exception {requireSchedulingEnabled();if(store.schedule(id)==null&&store.scheduleExecutions(id,1).isEmpty())throw new NotFoundException();return store.scheduleExecutions(id,limit);}
    LoadSchedule createLoadSchedule(JsonNode input,String principal) throws Exception {
        return createLoadSchedule(input,principal,null);
    }

    LoadSchedule createLoadSchedule(JsonNode input,String principal,String requestId) throws Exception {
        sourcePublicationBarrier.readLock().lock();
        att.server.api.source.SourceManagementContracts.SourceLease sourceLease=null;boolean persisted=false;
        try {
            requireSchedulingEnabled();requireLocalOperator(principal);
            String submittedDraftId=optionalText(input,"draftId");
            if(submittedDraftId!=null)requireCurrentRegistryBinding(submittedDraftId);
            AdvancedLoadDraftState savedDraft=null;
            if(input.hasNonNull("draftId")) synchronized(draftLock) {
                expireDrafts();AdvancedLoadDraftState candidate=advancedLoadDrafts.get(input.path("draftId").asText());
                if(candidate!=null&&candidate.principal.equals(principal)&&candidate.savedScenarioId!=null)savedDraft=candidate;
            }
            LoadSchedule schedule=buildLoadSchedule(input,null,principal);schedule.id="S"+UUID.randomUUID().toString().replace("-","").toUpperCase();schedule.createdBy=principal;schedule.executionPrincipal=principal;schedule.createdAt=clock.instant().toString();
            if(input.hasNonNull("draftId"))for(ReplayReview review:replayReviews.values())if(review.draftId.equals(input.path("draftId").asText())&&review.principal.equals(principal)) {
                ownedExecutionSpec(review.source,principal);
                if(!review.expiresAt.isAfter(clock.instant()))throw new NotFoundException();
                requireCurrentRegistryBinding(review.draftId);
                schedule.sourceJobId=review.source;
                JobExecutionSpec spec=JobExecutionSpec.parse(store.executionSpec(review.source).get("spec"));
                verifyPackageRevision(schedule.packageId,schedule.environment,spec.revision());
                schedule.expectedRevisionDigest=spec.revision();
            }
            try {sourceLease=captureScheduleSource(schedule,requestId,submittedDraftId,principal);}
            catch(Exception failure) {logSubmissionFailure(requestId,"schedule.source-capture",failure);throw failure;}
            admissionLifecycle.readLock().lock();
            try {
                if(submittedDraftId!=null)requireCurrentRegistryBinding(submittedDraftId);
                if(savedDraft==null)store.createSchedule(schedule,config.scheduling.maxSchedules);
                else synchronized(draftLock) {
                    requireLiveDraft(savedDraft.expiresAt);
                    requireCurrentRegistryBinding(savedDraft.id);
                    if(advancedLoadDrafts.get(savedDraft.id)!=savedDraft)throw new StaleDraftException();
                    schedule.savedScenarioId=savedDraft.savedScenarioId;schedule.savedScenarioRevision=savedDraft.savedScenarioRevision;
                    store.createScheduleFromSaved(schedule,savedDraft.savedScenarioOwner,savedDraft.savedScenarioRevision,config.scheduling.maxSchedules);
                }
                persisted=true;
            } finally {admissionLifecycle.readLock().unlock();}
            store.audit(principal,"SCHEDULE_CREATE",null,schedule.packageId,"CREATED");return schedule;
        } catch(Exception failure) {
            if(sourceLease!=null&&!persisted)sourceLease.close();
            throw failure;
        } finally {sourcePublicationBarrier.readLock().unlock();}
    }
    Map<String,Object> previewLoadSchedule(JsonNode input) {
        if(input==null||!input.isObject())throw new IllegalArgumentException("A JSON object is required");
        input.fieldNames().forEachRemaining(key->{if(!Set.of("timezone","cron","runAt").contains(key))throw new IllegalArgumentException("Unknown preview field: "+key);});
        if(input.hasNonNull("runAt")) {
            if(input.hasNonNull("cron"))throw new IllegalArgumentException("Provide exactly one cron or runAt trigger");
            String fire=futureRunAt(fieldText(input,"runAt",null,true));
            String zone=fieldText(input,"timezone","UTC",false);scheduleZone(zone);
            return Map.of("timezone",zone,"runAt",fire,"nextRunAt",fire,"nextOccurrences",List.of(fire));
        }
        String timezone=fieldText(input,"timezone",null,true),cronText=fieldText(input,"cron",null,true);
        java.time.ZoneId zone=scheduleZone(timezone);CronExpression cron=CronExpression.parse(cronText,config.scheduling.minimumIntervalMinutes);
        cron.validateTimezoneMinimumInterval(zone,config.scheduling.minimumIntervalMinutes,clock.instant());
        List<String> nextOccurrences=new ArrayList<>();Instant cursor=clock.instant();
        for(int i=0;i<5;i++){cursor=cron.nextAfter(cursor,zone);nextOccurrences.add(cursor.toString());}
        return Map.of("timezone",timezone,"cron",cronText,"nextRunAt",nextOccurrences.get(0),"nextOccurrences",List.copyOf(nextOccurrences));
    }
    /** Validate a proposed execution change without starting a job or changing the schedule. */
    Map<String,Object> createScheduleExecutionDraft(String id,JsonNode input,String principal) throws Exception {
        requireSchedulingEnabled();requireLocalOperator(principal);requireObject(input,"A JSON object is required");
        requireOnlyFields(input,"expectedDefinitionVersion","overrides","packageEdit");
        JsonNode expected=input.get("expectedDefinitionVersion");
        if(expected==null||!expected.isIntegralNumber()||!expected.canConvertToLong()||expected.longValue()<0)
            throw new IllegalArgumentException("expectedDefinitionVersion must be a non-negative integer");
        LoadSchedule source=store.schedule(id);if(source==null)throw new NotFoundException();
        boolean shared=!principal.equals(source.createdBy)&&!principal.equals(source.executionPrincipal);
        try { return createScheduleExecutionDraftForSource(id,input,principal,expected.longValue(),source,shared); }
        catch(ScheduleSourceChangedException conflict) { throw conflict; }
        catch(InspectionConfigurationException | InspectionValidationException invalid) {
            if(!shared)throw invalid;
            throw new IllegalArgumentException("The proposed execution settings could not be validated. Check the edited fields and package configuration.");
        }
        catch(IllegalArgumentException invalid) {
            if(!shared)throw invalid;
            throw new IllegalArgumentException("The proposed execution settings could not be validated. Check the edited fields and package configuration.");
        }
    }
    private static LoadSchedule scheduleReplacementValidationBase(LoadSchedule source) {
        LoadSchedule candidate=source.copy();
        candidate.sourceLeaseId=null;candidate.sourceProvenance=null;candidate.liveSourceProvenance=null;
        candidate.configuration=null;candidate.configurationStatus=null;
        return candidate;
    }

    private Map<String,Object> createScheduleExecutionDraftForSource(String id,JsonNode input,String principal,long expected,LoadSchedule source,boolean shared) throws Exception {
        String registryRevision=packageRegistry.snapshot().revision;
        if(source.definitionVersion!=expected)throw new ScheduleConflictException();
        if(!Set.of("run","load").contains(source.effectiveJobType()))throw new IllegalArgumentException("This legacy schedule type cannot be edited here");
        if("load".equals(source.effectiveJobType())&&source.inlineScenario==null) {
            if(input.has("overrides"))throw new IllegalArgumentException("Package-backed schedules use packageEdit, not snapshot overrides");
            JsonNode edit=input.get("packageEdit");requireObject(edit,"packageEdit must contain the package scenario settings");
            requireOnlyFields(edit,"scenario","load","environment");
            LoadSchedule candidate=buildLoadSchedule(edit,scheduleReplacementValidationBase(source),principal);
            String revision=candidate.expectedRevisionDigest;
            if(revision==null)throw new IllegalArgumentException("A legacy package-backed schedule must first establish a package revision");
            verifyPackageRevision(source.packageId,candidate.environment,revision);
            LoadSchedule latest=store.schedule(id);if(latest==null||latest.definitionVersion!=source.definitionVersion)throw new ScheduleConflictException();
            String reviewId="P"+UUID.randomUUID().toString().replace("-","").toUpperCase();Instant expires=clock.instant().plusMillis(DRAFT_TTL_MILLIS);
            ScheduleExecutionReview review=new ScheduleExecutionReview(id,principal,source.definitionVersion,source.updatedAt,reviewId,source.packageId,"load",revision,expires,edit.deepCopy());
            publishRegistryBoundDraft(reviewId,registryRevision,()->{
                synchronized(draftLock) {scheduleExecutionReviews.entrySet().removeIf(entry->!entry.getValue().expiresAt().isAfter(clock.instant()));if(scheduleExecutionReviews.size()>=MAX_ACTIVE_DRAFTS||scheduleExecutionReviews.values().stream().filter(item->item.principal().equals(principal)).count()>=MAX_DRAFTS_PER_PRINCIPAL)throw new DraftCapacityException();scheduleExecutionReviews.put(reviewId,review);}
            });
            Map<String,Object> result=new LinkedHashMap<>();result.put("draftId",reviewId);result.put("expiresAt",expires.toString());result.put("definitionVersion",source.definitionVersion);
            result.put("snapshotVersion",source.snapshotVersion);result.put("nextRunAt",source.nextRunAt);result.put("revisionDigest",revision);result.put("sourcePolicy",effectivePackageChangePolicy(source));
            result.put("originalPreview",Map.of("previewYaml",JSON.writeValueAsString(source.listSummary==null?Map.of():source.listSummary)));
            result.put("preview",Map.of("previewYaml",JSON.writeValueAsString(candidate.listSummary==null?Map.of():candidate.listSummary)));return result;
        }
        if(input.has("packageEdit"))throw new IllegalArgumentException("Snapshot schedules cannot switch to a package source");
        if(source.expectedRevisionDigest==null)throw new IllegalArgumentException("This legacy schedule has no retained revision; create a new schedule");
        JsonNode overrides=input.get("overrides");
        if("load".equals(source.effectiveJobType())&&!canEditAdvancedSettings(source,principal)) rejectUnauthorizedAdvancedOverrides(overrides);
        ObjectNode definition;
        if("run".equals(source.effectiveJobType())) {
            ObjectNode retained=JSON.valueToTree(source.runInput);retained.put("expectedRevisionDigest",source.expectedRevisionDigest);
            JobExecutionSpec spec=capturePrevalidatedExecutionSpec("run",retained,null);if(spec==null)throw new NotFoundException();definition=spec.definition();
        } else {
            definition=JSON.createObjectNode();definition.put("executionType","load");definition.put("packageId",source.packageId);
            if(source.environment!=null)definition.put("environment",source.environment);definition.set("scenario",JSON.valueToTree(source.inlineScenario));
        }
        ObjectNode proposed=JobReplayOverrides.apply(definition,overrides);
        Map<String,Object> originalPreview,validated;
        if("run".equals(source.effectiveJobType()))originalPreview=createRunDraft(definition,principal,true,null,true);
        else {ObjectNode originalInput=definition.deepCopy();originalInput.remove("executionType");originalPreview=source.catalogSnapshot?createCatalogScheduleReviewDraft(originalInput,source,principal):createAdvancedLoadDraft(originalInput,principal,null,false,null,true);}
        String originalDraftId=String.valueOf(originalPreview.remove("draftId"));
        synchronized(draftLock) {runDrafts.remove(originalDraftId);advancedLoadDrafts.remove(originalDraftId);catalogLoadDrafts.remove(originalDraftId);}
        if("run".equals(source.effectiveJobType()))validated=createRunDraft(proposed,principal,true,null,true);
        else {proposed.remove("executionType");validated=source.catalogSnapshot?createCatalogScheduleReviewDraft(proposed,source,principal):createAdvancedLoadDraft(proposed,principal,null,false,null,true);}
        String draftId=String.valueOf(validated.get("draftId"));String revision=String.valueOf(validated.get("revisionDigest"));
        if(!revision.equals(String.valueOf(originalPreview.get("revisionDigest"))))throw new StaleDraftException();
        if(!revision.matches("[a-f0-9]{64}"))throw new IllegalStateException("Schedule validation did not return a revision");
        if(!"ignore".equals(effectivePackageChangePolicy(source))&&!revision.equals(source.expectedRevisionDigest))throw new ScheduleSourceChangedException(source.expectedRevisionDigest,revision,effectivePackageChangePolicy(source));
        LoadSchedule latest=store.schedule(id);
        if(latest==null||latest.definitionVersion!=source.definitionVersion)throw new ScheduleConflictException();
        Instant expires=Instant.parse(String.valueOf(validated.get("expiresAt")));
        String reviewId="P"+UUID.randomUUID().toString().replace("-","").toUpperCase();
        ScheduleExecutionReview review=new ScheduleExecutionReview(id,principal,source.definitionVersion,source.updatedAt,draftId,source.packageId,source.effectiveJobType(),revision,expires,null);
        String draftRegistryRevision=registryBoundDrafts.get(draftId);
        if(draftRegistryRevision==null||!draftRegistryRevision.equals(registryRevision))throw new StaleDraftException();
        publishRegistryBoundDraft(reviewId,draftRegistryRevision,()->{
            synchronized(draftLock) {scheduleExecutionReviews.entrySet().removeIf(entry->!entry.getValue().expiresAt().isAfter(clock.instant()));scheduleExecutionReviews.put(reviewId,review);}
        });
        validated.remove("draftId");
        if(shared) {
            originalPreview=Map.of("previewYaml",JSON.writeValueAsString(JobListIdentity.from(definition)));
            JsonNode candidateDefinition=proposed.deepCopy();
            if("load".equals(source.effectiveJobType())) ((ObjectNode)candidateDefinition).put("executionType","load");
            validated=Map.of("previewYaml",JSON.writeValueAsString(JobListIdentity.from(candidateDefinition)));
        }
        Map<String,Object> result=new LinkedHashMap<>();result.put("draftId",reviewId);result.put("expiresAt",expires.toString());result.put("definitionVersion",source.definitionVersion);
        result.put("snapshotVersion",source.snapshotVersion);result.put("nextRunAt",source.nextRunAt);result.put("revisionDigest",revision);
        result.put("sourcePolicy",effectivePackageChangePolicy(source));result.put("originalPreview",originalPreview);result.put("preview",validated);return result;
    }

    /** Revalidates edits to an existing catalog snapshot under the package-backed replay limits. */
    private Map<String,Object> createCatalogScheduleReviewDraft(ObjectNode definition,LoadSchedule source,String principal) throws Exception {
        String packageId=required(definition,"packageId");
        if(!source.packageId.equals(packageId))throw new IllegalArgumentException("Schedule package cannot be changed here");
        JsonNode scenarioNode=definition.get("scenario");requireObject(scenarioNode,"A retained Load scenario is required");
        PackageRegistry.Snapshot registry=packageRegistry.snapshot();Path root=pinPackageRoot(registry,packageId);
        if(root==null)throw new NotFoundException();validatePackageRoot(root);
        Map<String,Object> configuration=resolveExecutionConfiguration(packageId,root,optionalText(definition,"environment"));
        String environment=(String)configuration.get("environment");
        LoadSchedule context=source.copy();context.environment=environment;
        @SuppressWarnings("unchecked") Map<String,Object> scenario=(Map<String,Object>)JSON.convertValue(scenarioNode,Map.class);
        ValidatedScheduledScenario validated=validateScheduledScenario(root,context,scenario,false);
        validatePackageBackedReplayLoadLimits(config.inlineLoad,validated.scenario);
        if(validated.containsSensitiveValues||validated.containsSensitiveAuthoredValues)throw new IllegalArgumentException("A schedule cannot store classified sensitive values");
        Map<String,Object> safeSummary=JobListIdentity.load(JSON.valueToTree(validated.scenario));
        configuration=configurationRevision(configuration,validated.revisionDigest);
        CatalogLoadDraftState draft=new CatalogLoadDraftState("C"+UUID.randomUUID().toString().replace("-","").toUpperCase(),
                principal,packageId,environment,null,validated.revisionDigest,validated.model,validated.scenario,
                JSON.writeValueAsString(safeSummary),configuration,clock.instant().plusMillis(DRAFT_TTL_MILLIS));
        draft.liveSourceApproval=liveSourceApproval(registry,registry.revision,packageId,environment,configuration,
                principal,draft.expiresAt,loadExecutionDefinition(packageId,environment,validated.scenario),
                catalogLoadClosureRequest(draft),liveApprovalValidation(validated.validationRequest,
                        "normalizedScenario",JSON.valueToTree(draft.scenario),validated.validationPreview));
        publishRegistryBoundDraft(draft.id,registry.revision,()->{expireDrafts();checkDraftCapacity(principal);catalogLoadDrafts.put(draft.id,draft);});
        return catalogLoadDraftView(draft);
    }

    LoadSchedule replaceScheduleExecution(String id,JsonNode input,String principal) throws Exception {
        requireSchedulingEnabled();requireLocalOperator(principal);requireObject(input,"A JSON object is required");
        requireOnlyFields(input,"draftId","expectedDefinitionVersion","confirm");
        if(!input.path("confirm").isBoolean()||!input.path("confirm").booleanValue())throw new IllegalArgumentException("Review confirmation is required");
        String draftId=required(input,"draftId");JsonNode expected=input.get("expectedDefinitionVersion");
        if(expected==null||!expected.isIntegralNumber()||!expected.canConvertToLong())throw new IllegalArgumentException("expectedDefinitionVersion must be an integer");
        LoadSchedule source=store.schedule(id);if(source==null)throw new NotFoundException();
        boolean shared=!principal.equals(source.createdBy)&&!principal.equals(source.executionPrincipal);
        try { return replaceScheduleExecutionReviewed(id,principal,draftId,expected.longValue()); }
        catch(ScheduleSourceChangedException conflict) { throw conflict; }
        catch(InspectionConfigurationException | InspectionValidationException invalid) {
            if(!shared)throw invalid;
            throw new IllegalArgumentException("The proposed execution settings could not be validated. Check the edited fields and package configuration.");
        }
        catch(IllegalArgumentException invalid) {
            if(!shared)throw invalid;
            throw new IllegalArgumentException("The proposed execution settings could not be validated. Check the edited fields and package configuration.");
        }
    }
    private LoadSchedule replaceScheduleExecutionReviewed(String id,String principal,String draftId,long expected) throws Exception {
        admissionLifecycle.readLock().lock();
        sourcePublicationBarrier.readLock().lock();
        try {
          requireCurrentRegistryBinding(draftId);
          synchronized(draftLock) {
            ScheduleExecutionReview review=scheduleExecutionReviews.get(draftId);
            if(review==null||!review.scheduleId().equals(id)||!review.principal().equals(principal))throw new NotFoundException();
            requireLiveDraft(review.expiresAt());
            LoadSchedule prior=store.schedule(id);if(prior==null)throw new NotFoundException();
            if(expected!=review.definitionVersion()||prior.definitionVersion!=review.definitionVersion()||!java.util.Objects.equals(prior.updatedAt,review.updatedAt()))throw new ScheduleConflictException();
            if(review.packageEdit()!=null) {
                String executionPrincipal=prior.executionPrincipal==null||prior.executionPrincipal.isBlank()?prior.createdBy:prior.executionPrincipal;
                validateScheduleOwnerAndRegistration(prior,executionPrincipal);
                LoadSchedule replacement=buildLoadSchedule(review.packageEdit(),scheduleReplacementValidationBase(prior),principal);
                if(replacement.inlineScenario!=null||!review.revision().equals(replacement.expectedRevisionDigest))throw new StaleDraftException();
                replacement.sourceLeaseId=null;replacement.sourceProvenance=null;
                replacement.liveSourceProvenance=null;replacement.configurationStatus=null;
                validateScheduleForActivation(replacement,principal);
                verifyPackageRevision(review.packageId(),replacement.environment,review.revision());
                replacement.snapshotVersion=prior.snapshotVersion+1;replacement.updatedAt=clock.instant().toString();replacement.updatedBy=principal;
                List<Map<String,Object>> history=new ArrayList<>(prior.snapshotHistory==null?List.of():prior.snapshotHistory);
                history.add(Map.of("previousVersion",prior.snapshotVersion,"version",replacement.snapshotVersion,"actor",principal,"at",replacement.updatedAt,"revisionDigest",review.revision(),"changeSummary","Package scenario settings replaced"));
                if(history.size()>20)history=new ArrayList<>(history.subList(history.size()-20,history.size()));replacement.snapshotHistory=history;
                requireLiveDraft(review.expiresAt());verifyPackageRevision(review.packageId(),replacement.environment,review.revision());
                if(replacement.executionPrincipal==null||replacement.executionPrincipal.isBlank())replacement.executionPrincipal=executionPrincipal;
                if(replacement.createdBy==null||replacement.createdBy.isBlank())replacement.createdBy=prior.createdBy;
                var sourceLease=captureScheduleSource(replacement,null,null,principal);LoadSchedule saved;
                try {saved=store.updateScheduleAuthorized(replacement,prior.updatedAt,"local".equals(config.authMode)?principal:null);if(saved==null)throw new NotFoundException();}
                catch(Exception failure){sourceLease.close();throw failure;}
                releaseScheduleSource(prior);
                scheduleExecutionReviews.remove(draftId);store.audit(principal,"SCHEDULE_EXECUTION_REPLACE",null,saved.packageId,"version="+prior.snapshotVersion+"->"+saved.snapshotVersion);return saved;
            }
            String executionDraftId=review.draftId();
            verifyPackageRevision(review.packageId(),retainedDraftEnvironment(executionDraftId,principal,review.packageId()),review.revision());
            ObjectNode build=JSON.createObjectNode();build.put("name",prior.name);build.put("packageId",prior.packageId);build.put("jobType",prior.effectiveJobType());
            build.put("draftId",executionDraftId);build.put("timezone",prior.timezone);build.put("runAt",clock.instant().plusSeconds(86400).toString());build.put("enabled",false);
            LoadSchedule execution=buildLoadSchedule(build,null,principal);
            if(!review.executionType().equals(execution.effectiveJobType())||!review.revision().equals(execution.expectedRevisionDigest))throw new StaleDraftException();
            LoadSchedule replacement=prior.copy();replacement.runInput=execution.runInput;replacement.inlineScenario=execution.inlineScenario;
            replacement.inlineDebugInput=execution.inlineDebugInput;replacement.inlineDebugTestdataPaths=execution.inlineDebugTestdataPaths;
            replacement.debugTargetType=execution.debugTargetType;replacement.debugTargetId=execution.debugTargetId;replacement.debugResourceId=execution.debugResourceId;
            replacement.catalogSnapshot=execution.catalogSnapshot;replacement.loadModel=execution.loadModel;replacement.listSummary=execution.listSummary;
            replacement.expectedRevisionDigest=execution.expectedRevisionDigest;replacement.configuration=execution.configuration;replacement.environment=execution.environment;replacement.config=execution.config;
            replacement.savedScenarioId=null;replacement.savedScenarioRevision=null;replacement.sourceJobId=null;
            String executionPrincipal=prior.executionPrincipal==null||prior.executionPrincipal.isBlank()?prior.createdBy:prior.executionPrincipal;
            validateScheduleOwnerAndRegistration(prior,executionPrincipal);
            replacement.sourceLeaseId=null;replacement.sourceProvenance=null;replacement.liveSourceProvenance=null;replacement.configurationStatus=null;
            validateScheduleForActivation(replacement,principal);
            replacement.snapshotVersion=prior.snapshotVersion+1;replacement.updatedAt=clock.instant().toString();replacement.updatedBy=principal;
            List<Map<String,Object>> history=new ArrayList<>(prior.snapshotHistory==null?List.of():prior.snapshotHistory);
            history.add(Map.of("previousVersion",prior.snapshotVersion,"version",replacement.snapshotVersion,"actor",principal,"at",replacement.updatedAt,"revisionDigest",review.revision(),"changeSummary",review.executionType().toUpperCase(java.util.Locale.ROOT)+" execution snapshot replaced"));
            if(history.size()>20)history=new ArrayList<>(history.subList(history.size()-20,history.size()));replacement.snapshotHistory=history;
            requireLiveDraft(review.expiresAt());verifyPackageRevision(review.packageId(),replacement.environment,review.revision());
            var sourceLease=captureScheduleSource(replacement,null,executionDraftId,principal);LoadSchedule saved;
            try {saved=store.updateScheduleAuthorized(replacement,prior.updatedAt,"local".equals(config.authMode)?principal:null);if(saved==null)throw new NotFoundException();}
            catch(Exception failure){sourceLease.close();throw failure;}
            releaseScheduleSource(prior);
            scheduleExecutionReviews.remove(draftId);store.audit(principal,"SCHEDULE_EXECUTION_REPLACE",null,saved.packageId,"version="+prior.snapshotVersion+"->"+saved.snapshotVersion);return saved;
          }
        } finally {sourcePublicationBarrier.readLock().unlock();admissionLifecycle.readLock().unlock();}
    }

    LoadSchedule updateLoadSchedule(String id,JsonNode input,String principal) throws Exception {
        sourcePublicationBarrier.readLock().lock();
        att.server.api.source.SourceManagementContracts.SourceLease sourceLease=null;boolean persisted=false;
        try {
            requireLocalOperator(principal);requireSchedulingEnabled();LoadSchedule prior=store.schedule(id);if(prior==null)throw new NotFoundException();
            LoadSchedule schedule=buildLoadSchedule(input,prior,principal);schedule.id=id;schedule.createdBy=prior.createdBy;schedule.createdAt=prior.createdAt;
            schedule.updatedBy=principal;schedule.updatedAt=clock.instant().toString();
            if(!sameScheduleExecutionSnapshot(prior,schedule))schedule.snapshotVersion=prior.snapshotVersion+1;
            if(schedule.snapshotVersion!=prior.snapshotVersion||prior.sourceProvenance==null) {
                if(schedule.snapshotVersion==prior.snapshotVersion)schedule.snapshotVersion++;
                List<Map<String,Object>> history=new ArrayList<>(prior.snapshotHistory==null?List.of():prior.snapshotHistory);
                Map<String,Object> event=new LinkedHashMap<>();event.put("previousVersion",prior.snapshotVersion);event.put("version",schedule.snapshotVersion);event.put("actor",principal);event.put("at",schedule.updatedAt);event.put("changeSummary","Immutable execution source snapshot refreshed");
                if(schedule.expectedRevisionDigest!=null)event.put("revisionDigest",schedule.expectedRevisionDigest);history.add(event);
                if(history.size()>20)history=new ArrayList<>(history.subList(history.size()-20,history.size()));schedule.snapshotHistory=history;
                sourceLease=captureScheduleSource(schedule,null,null,principal);
            }
            if(!prior.enabled&&schedule.enabled||!java.util.Objects.equals(prior.cron,schedule.cron)||!LoadSchedule.sameInstant(prior.runAt,schedule.runAt)||!prior.timezone.equals(schedule.timezone))
                schedule.nextRunAt=schedule.runAt==null?nextRun(schedule.cron,schedule.timezone,clock.instant()).toString():futureRunAt(schedule.runAt);
            else schedule.nextRunAt=prior.nextRunAt;
            LoadSchedule updated=store.updateSchedule(schedule,prior.updatedAt);if(updated==null)throw new NotFoundException();persisted=true;
            if(sourceLease!=null)releaseScheduleSource(prior);
            store.audit(principal,"SCHEDULE_UPDATE",null,schedule.packageId,"UPDATED");return updated;
        } catch(Exception failure) {
            if(sourceLease!=null&&!persisted)sourceLease.close();
            throw failure;
        } finally {sourcePublicationBarrier.readLock().unlock();}
    }

    private boolean sameScheduleExecutionSnapshot(LoadSchedule left,LoadSchedule right) {
        if(!java.util.Objects.equals(left.packageId,right.packageId)
                ||!java.util.Objects.equals(left.environment,right.environment)
                ||!java.util.Objects.equals(left.expectedRevisionDigest,right.expectedRevisionDigest)
                ||!java.util.Objects.equals(left.debugTargetType,right.debugTargetType)
                ||!java.util.Objects.equals(left.debugTargetId,right.debugTargetId)
                ||!java.util.Objects.equals(left.debugResourceId,right.debugResourceId))return false;
        for(String field:List.of("configurationIdentity","manifestDigest","globalDigest")) {
            Object a=left.configuration==null?null:left.configuration.get(field),b=right.configuration==null?null:right.configuration.get(field);
            if(!java.util.Objects.equals(a,b))return false;
        }
        return jsonEqual(left.runInput,right.runInput)&&jsonEqual(left.inlineScenario,right.inlineScenario)
                &&jsonEqual(left.inlineDebugInput,right.inlineDebugInput)
                &&java.util.Objects.equals(left.inlineDebugTestdataPaths,right.inlineDebugTestdataPaths)
                &&jsonEqual(left.load,right.load)
                &&java.util.Objects.equals(left.scenario,right.scenario);
    }

    private static boolean jsonEqual(Object left,Object right) {
        return java.util.Objects.equals(left==null?null:JSON.valueToTree(left),right==null?null:JSON.valueToTree(right));
    }
    LoadSchedule setLoadScheduleEnabled(String id,boolean enabled,String principal) throws Exception {
        sourcePublicationBarrier.readLock().lock();
        try {
        requireLocalOperator(principal);
        requireSchedulingEnabled();Instant now=clock.instant();LoadSchedule schedule;
        LoadSchedule current=store.schedule(id);if(current==null)throw new NotFoundException();
        if(enabled) {
            requireScheduleConfigurationReview(current);
            validateScheduleForActivation(current,principal);
        }
        String next=enabled?(current.runAt==null?nextRun(current.cron,current.timezone,now).toString():futureRunAt(current.runAt)):null;
        synchronized(store) {
            LoadSchedule latest=store.schedule(id);if(latest==null)throw new NotFoundException();
            if(!java.util.Objects.equals(current.updatedAt,latest.updatedAt)||current.definitionVersion!=latest.definitionVersion)throw new ScheduleConflictException();
            if(enabled)requireScheduleConfigurationReview(latest);
            schedule=store.setScheduleEnabled(id,enabled,principal,now.toString(),next);
        }
        if(schedule==null)throw new NotFoundException();
        store.audit(principal,enabled?"SCHEDULE_RESUME":"SCHEDULE_PAUSE",null,schedule.packageId,enabled?"ENABLED":"PAUSED");
        return schedule;
        } finally { sourcePublicationBarrier.readLock().unlock(); }
    }
    void deleteLoadSchedule(String id,String principal) throws Exception {requireSchedulingEnabled();requireLocalOperator(principal);LoadSchedule schedule=store.schedule(id);if(schedule==null)throw new NotFoundException();store.deleteSchedule(id);releaseScheduleSource(schedule);store.audit(principal,"SCHEDULE_DELETE",null,schedule.packageId,"DELETED");}
    Map<String,Object> triggerLoadSchedule(String id,String principal) throws Exception {
        // Never acquire the publication read fence before taking the Scheduler monitor.
        // Automatic occurrences take the Scheduler monitor before their admission fence;
        // reversing that order deadlocks when a publication writer queues in between.
        // submitScheduledJob() rechecks the authoritative persisted approval and obtains
        // the publication fence across preparation and actual admission for both triggers.
        requireSchedulingEnabled();requireLocalOperator(principal);
        LoadSchedule current=store.schedule(id);if(current==null)throw new NotFoundException();
        requireScheduleConfigurationReview(current);
        LoadSchedule schedule=store.authorizeManualScheduleExecution(id,principal,"local".equals(config.authMode),clock.instant().toString());
        if(schedule==null)throw new NotFoundException();
        requireScheduleConfigurationReview(schedule);
        String executionPrincipal=schedule.executionPrincipal==null||schedule.executionPrincipal.isBlank()?schedule.createdBy:schedule.executionPrincipal;
        Map<String,Object> occurrence=loadScheduleScheduler.trigger(schedule,executionPrincipal,principal);
        store.audit(principal,"SCHEDULE_TRIGGER",String.valueOf(occurrence.get("jobId")),schedule.packageId,String.valueOf(occurrence.get("status")));
        return occurrence;
    }

    private void requireLocalOperator(String principal) throws Exception {
        if("local".equals(config.authMode)&&!store.isActiveUser(principal))throw new NotFoundException();
    }

    Map<String,Object> submitScheduledJob(LoadSchedule schedule,String occurrenceId,String executionPrincipal) throws Exception {
        sourcePublicationBarrier.readLock().lock();
        try {
        LoadSchedule persisted=store.schedule(schedule.id);
        Map<String,Object> occurrence=store.scheduleExecution(occurrenceId);
        if(persisted==null||occurrence==null||!persisted.id.equals(occurrence.get("scheduleId"))
                ||!"scheduled".equals(occurrence.get("status")))throw new ScheduleConflictException();
        requireScheduleConfigurationReview(persisted);
        if(persisted.definitionVersion!=schedule.definitionVersion)
            throw new ScheduleConflictException();
        if(!persisted.enabled&&!"manual".equals(occurrence.get("triggerType")))throw new ScheduleConflictException();
        schedule=persisted;
        String triggeredBy=occurrence==null?null:(String)occurrence.get("triggeredBy");
        String actualExecutionPrincipal=executionPrincipal==null||executionPrincipal.isBlank()
                ?(schedule.executionPrincipal==null||schedule.executionPrincipal.isBlank()?schedule.createdBy:schedule.executionPrincipal)
                :executionPrincipal;
        JobProvenance provenance=new JobProvenance(schedule.id,schedule.createdBy,actualExecutionPrincipal,triggeredBy,triggeredBy);
        LoadSchedule approved=schedule.copy();
        schedule=prepareScheduledExecution(schedule,executionPrincipal);
        ScheduleSourceOverride sourceOverride=null;
        if(!java.util.Objects.equals(approved.expectedRevisionDigest,schedule.expectedRevisionDigest)) {
            sourceOverride=captureRevalidatedScheduleSource(approved,schedule,occurrenceId);
            if(scheduledSourceOverrides.putIfAbsent(occurrenceId,sourceOverride)!=null) {
                jobSourceClosures.releaseOwner(sourceOverride.owner);
                throw new ScheduleConflictException();
            }
        }
        try {
            scheduledAdmissionHook.beforeJobAdmission(schedule);
            Map<String,Object> accepted="run".equals(schedule.effectiveJobType())
                    ?submitScheduledRun(schedule,occurrenceId,actualExecutionPrincipal,provenance)
                    :"debug".equals(schedule.effectiveJobType())
                    ? submitScheduledDebug(schedule,occurrenceId,actualExecutionPrincipal,provenance)
                    : submitScheduledLoad(schedule,occurrenceId,actualExecutionPrincipal,provenance);
            store.audit(executionPrincipal,"SCHEDULE_EXECUTE",String.valueOf(accepted.get("jobId")),schedule.packageId,"ACCEPTED");
            return accepted;
        } finally {
            if(sourceOverride!=null) {
                scheduledSourceOverrides.remove(occurrenceId,sourceOverride);
                jobSourceClosures.releaseOwner(sourceOverride.owner);
            }
        }
        } finally { sourcePublicationBarrier.readLock().unlock(); }
    }

    private ScheduleSourceOverride captureRevalidatedScheduleSource(LoadSchedule approved,LoadSchedule execution,
                                                                    String occurrenceId) throws Exception {
        if(occurrenceId==null||occurrenceId.isBlank()||approved.configuration==null||approved.sourceProvenance==null)
            throw new JobConflictException("ATT-SOURCE-REVISION-STALE","The approved Schedule source snapshot is unavailable. Review and replace the Schedule snapshot.");
        sourcePublicationBarrier.readLock().lock();
        try {
        String approvedOwner=scheduleSourceOwner(approved.id,approved.snapshotVersion);
        JobSourceClosureStore.SourceSnapshot approvedSnapshot=jobSourceClosures.snapshotForOwner(approvedOwner);
        var approvedRevisions=JobSourceClosureStore.revisionsFromProvenance(approved.sourceProvenance);
        if(approvedRevisions.configSource==null)throw new JobConflictException("ATT-SOURCE-REVISION-STALE","The approved Schedule Config revision is unavailable.");
        Path configuredCentralRoot=ServerConfig.runtimeConfigRoot(config.runtimeConfigPath).toAbsolutePath().normalize().toRealPath();
        Path acceptedConfigRoot=sourceFileTransaction.revisionRoot(SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG,
                SourceRevisionDomains.CENTRAL_SCOPE_ID,configuredCentralRoot,approvedRevisions.configSource.revision);
        if(!SourceRevisionStore.treeDigest(approvedSnapshot.configRoot).equals(SourceRevisionStore.treeDigest(acceptedConfigRoot)))
            throw new JobConflictException("ATT-SOURCE-REVISION-STALE","The approved Schedule Config bytes do not match their retained revision.");
        Path acceptedWorkerConfig=acceptedConfigRoot.resolve(approvedSnapshot.configRelativePath).normalize();
        if(!acceptedWorkerConfig.startsWith(acceptedConfigRoot)||!Files.isRegularFile(acceptedWorkerConfig,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                ||Files.isSymbolicLink(acceptedWorkerConfig))
            throw new JobConflictException("ATT-SOURCE-REVISION-STALE","The approved Schedule Worker Config is unavailable.");
        PackageRegistry.Snapshot registry=packageRegistry.snapshot();
        Path packageSnapshot=pinPackageRoot(registry,execution.packageId);
        if(packageSnapshot==null)throw new JobConflictException("ATT-SOURCE-REVISION-STALE","The approved Package revision is unavailable.");
        WorkerRequest request=inspectionRequest(execution.packageId,packageSnapshot,execution.environment,acceptedWorkerConfig);
        request.inspectionAction="revision";
        String current=String.valueOf(executeInspection(packageSnapshot,request).get("revisionDigest"));
        if(!execution.expectedRevisionDigest.equals(current))
            throw new JobConflictException("ATT-SOURCE-REVISION-STALE","The Package changed again while the Schedule was being revalidated.");
        PinnedExecutionConfiguration configSnapshot=new PinnedExecutionConfiguration(approved.configuration,
                acceptedWorkerConfig,acceptedConfigRoot);
        Map<String,Object> configuration=rebindScheduleConfiguration(approved,packageSnapshot,configSnapshot,
                execution.expectedRevisionDigest);
        PinnedExecutionConfiguration selected=new PinnedExecutionConfiguration(configuration,
                acceptedWorkerConfig,acceptedConfigRoot);
        JobSourceClosureStore.SourceProvenance provenance=buildSourceProvenance(execution.packageId,registry,packageSnapshot,
                selected,configuration,execution.expectedRevisionDigest,execution,null);
        String owner=JobSourceClosureStore.SCHEDULE_OWNER_PREFIX+"execution:"+occurrenceId;
        att.server.api.source.SourceManagementContracts.SourceLease lease=null;
        try {
            lease=jobSourceClosures.acquire(new att.server.api.source.SourceManagementContracts.SourceLeaseRequest(
                    execution.packageId,execution.environment,provenance.revisions,provenance.packageLogicalPaths,
                    provenance.configLogicalPaths,owner),
                    acceptedWorkerConfig,
                    provenance.dependencies,provenance.compiledFilePlans);
            LoadSchedule source=execution.copy();
            source.configuration=configuration;
            source.sourceLeaseId=lease.leaseId();source.sourceProvenance=provenance.view();
            execution.configuration=configuration;execution.sourceLeaseId=lease.leaseId();execution.sourceProvenance=provenance.view();
            return new ScheduleSourceOverride(owner,source,jobSourceClosures.snapshotForOwner(owner));
        } catch(Exception failure) {
            if(lease!=null)lease.close();
            throw failure;
        } finally { provenance.close(); }
        } finally {sourcePublicationBarrier.readLock().unlock();}
    }

    private Map<String,Object> submitScheduledRun(LoadSchedule schedule,String occurrenceId,String executionPrincipal,JobProvenance provenance) throws Exception {
        ObjectNode input=JSON.valueToTree(schedule.runInput);input.set("configurationProvenance",JSON.valueToTree(schedule.configuration));applyInspectionPolicy(input,schedule.packageId);
        JobExecutionSpec retained=capturePrevalidatedExecutionSpec("run",input,null);
        if(retained!=null)retained.withScheduleSnapshot(schedule.id,schedule.snapshotVersion);
        String retrySourceJobId=input.path("nativeSuiteRetry").path("sourceJobId").asText(null);
        return submit("run",input,executionPrincipal,true,occurrenceId,true,retrySourceJobId,null,retained,false,provenance);
    }
    private void validateScheduledRun(LoadSchedule schedule,Path root) throws Exception {
        validateScheduledRun(schedule,root,workerConfigPath());
    }
    private void validateScheduledRun(LoadSchedule schedule,Path root,Path configPath) throws Exception {
        if(root==null)throw new NotFoundException();validatePackageRoot(root);
        if(schedule.runInput==null||schedule.expectedRevisionDigest==null)throw new IllegalArgumentException("Scheduled RUN snapshot is incomplete");
        if(schedule.inlineDebugInput!=null){validateScheduledDebugInput(root,schedule,configPath);return;}
        WorkerRequest request=JSON.convertValue(schedule.runInput,WorkerRequest.class);
        request=applyWorkerPolicy(request);request.protocolVersion="att-worker/v1";request.command="inspect";
        request.jobId="I"+UUID.randomUUID().toString().replace("-","");request.packageRoot=root.toString();
        request.config=configPath.toString();request.inspectionAction=request.nativeSuiteDefinitionIds!=null?"native-suite-input":
                request.nativeCaseDefinitionId==null?"run-input":"native-run-input";
        request.registeredPackageId=schedule.packageId;request.packageRegistryRevision=packageRegistry.snapshot().revision;
        ObjectNode policy=JSON.createObjectNode();applyInspectionPolicy(policy,schedule.packageId);JSON.readerForUpdating(request).readValue(policy);
        Map<String,Object> inspected=executeInspection(root,request);
        if(request.nativeCaseDefinitionId!=null) {
            if(!(inspected.get("selectedCaseIds") instanceof List<?> ids)
                    ||!(schedule.runInput.get("nativeResolvedCaseIds") instanceof List<?> saved)||!ids.equals(saved)
                    ||!java.util.Objects.equals(inspected.get("sourcePath"),schedule.runInput.get("nativeCaseSourcePath")))
                throw new IllegalArgumentException("Scheduled Native Case RUN selection or source changed; review a replacement schedule");
        } else if(request.nativeSuiteDefinitionIds!=null) {
            if(!(inspected.get("selectedQualifiedCaseIds") instanceof List<?> ids)
                    ||!(schedule.runInput.get("nativeSuiteQualifiedCaseIds") instanceof List<?> saved)||!ids.equals(saved)
                    ||!java.util.Objects.equals(inspected.get("sourcePaths"),schedule.runInput.get("nativeSuiteSourcePaths")))
                throw new IllegalArgumentException("Scheduled Native Suite RUN selection or source changed; review a replacement schedule");
        } else if(!(inspected.get("selectedCaseIds") instanceof List<?> ids)||!(schedule.runInput.get("caseIds") instanceof List<?> saved)
                ||!new java.util.HashSet<>(ids).equals(new java.util.HashSet<>(saved)))
            throw new IllegalArgumentException("Scheduled RUN case selection changed; review a replacement schedule");
        requireScheduleRevision(schedule,String.valueOf(inspected.get("revisionDigest")));
    }

    private String effectivePackageChangePolicy(LoadSchedule schedule){return schedule.packageChangePolicy==null?config.scheduling.packageChangePolicy:schedule.packageChangePolicy;}
    private static String packageRootIdentity(Path configuredRoot) throws Exception {
        if(configuredRoot==null)throw new IllegalArgumentException("Package registration is unavailable");
        Path root=configuredRoot.toRealPath();
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(root.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }
    private String packageRootIdentity(String packageId) throws Exception {
        Path configured=packageRegistry.snapshot().packages.get(packageId);
        if(configured==null)throw new IllegalArgumentException("Configured schedule package is no longer available");
        return packageRootIdentity(configured);
    }
    private void requireScheduleRevision(LoadSchedule schedule,String revision) {
        if(schedule.expectedRevisionDigest!=null&&!schedule.expectedRevisionDigest.equals(revision))
            throw new ScheduleSourceChangedException(schedule.expectedRevisionDigest,revision,effectivePackageChangePolicy(schedule));
    }
    private void validateScheduleForActivation(LoadSchedule schedule,String principal) throws Exception {LoadSchedule checked=prepareScheduledExecution(schedule,principal);schedule.listSummary=checked.listSummary;}

    /** Preserve the saved owner and registration checks without requiring the superseded snapshot to remain executable. */
    private Path validateScheduleOwnerAndRegistration(LoadSchedule schedule,String principal) throws Exception {
        if("local".equals(config.authMode)) {
            if(!store.isActiveUser(principal))throw new IllegalArgumentException("Schedule owner is no longer authorized");
            String automaticPrincipal=schedule.executionPrincipal==null||schedule.executionPrincipal.isBlank()?schedule.createdBy:schedule.executionPrincipal;
            if(!store.isActiveUser(automaticPrincipal))
                throw new IllegalArgumentException("Schedule owner is no longer authorized");
            if(schedule.executionIdentityMigratedFrom==null&&!store.isActiveUser(schedule.createdBy))
                throw new IllegalArgumentException("Schedule owner is no longer authorized");
        }
        Path root;
        try { root=packageRoot(schedule.packageId); }
        catch(IllegalArgumentException|IllegalStateException unavailable) {
            throw new IllegalArgumentException("Configured schedule package is no longer available",unavailable);
        }
        if(root==null||!Files.isDirectory(root,java.nio.file.LinkOption.NOFOLLOW_LINKS))throw new IllegalArgumentException("Configured schedule package is no longer available");
        validatePackageRoot(root);
        Path configuredPackageRoot=packageRegistry.snapshot().packages.get(schedule.packageId);
        if(schedule.packageRootIdentity!=null&&(configuredPackageRoot==null||!schedule.packageRootIdentity.equals(packageRootIdentity(configuredPackageRoot))))
            throw new IllegalArgumentException("Schedule package registration changed; review a replacement schedule");
        return root;
    }

    /** Returns an execution-only copy. Stored inputs and their original revision remain immutable. */
    LoadSchedule prepareScheduledExecution(LoadSchedule original,String principal) throws Exception {
        sourcePublicationBarrier.readLock().lock();
        try {
        requireScheduleConfigurationReview(original);
        Path root=validateScheduleOwnerAndRegistration(original,principal);
        Path approvedConfigPath=approvedScheduleConfigPath(original);
        LoadSchedule execution=original.copy();
        String snapshotValidationRevision=null;
        if(original.expectedRevisionDigest!=null) {
            Path activeConfigPath=workerConfigPath();
            WorkerRequest request=inspectionRequest(original.packageId,root,original.environment,activeConfigPath);
            request.inspectionAction="revision";
            String current=String.valueOf(executeInspection(root,request).get("revisionDigest"));
            if(original.expectedRevisionDigest.equals(current)) {
                // The Schedule Config snapshot can live at a different path from the active
                // immutable Config revision. Its effective identity is path-sensitive, so
                // validate the retained execution against a location-specific digest while
                // preserving the Schedule's approved digest.
                WorkerRequest snapshotRequest=inspectionRequest(original.packageId,root,original.environment,approvedConfigPath);
                snapshotRequest.inspectionAction="revision";
                String retainedConfigRevision=String.valueOf(executeInspection(root,snapshotRequest).get("revisionDigest"));
                if(retainedConfigRevision.matches("[a-f0-9]{64}")
                        &&!original.expectedRevisionDigest.equals(retainedConfigRevision))
                    snapshotValidationRevision=retainedConfigRevision;
            }
            if(!current.matches("[a-f0-9]{64}"))throw new IllegalStateException("Schedule revision validation did not return a revision");
            if(!current.equals(original.expectedRevisionDigest)) {
                String policy=effectivePackageChangePolicy(original);
                if(!"ignore".equals(policy)) {
                    // A restored tree can have a new immutable storage path. Compare full immutable
                    // Package revisions; the Job source snapshot is intentionally only the selected
                    // closure and cannot be compared as a full Package tree.
                    if(original.sourceProvenance!=null)try {
                        JobSourceClosureStore.SourceSnapshot approved=jobSourceClosures.snapshotForOwner(
                                scheduleSourceOwner(original.id,original.snapshotVersion));
                        var approvedRevisions=JobSourceClosureStore.revisionsFromProvenance(original.sourceProvenance);
                        Path configured=packageRegistry.snapshot().packages.get(original.packageId);
                        if(approvedRevisions.businessSource==null||configured==null)throw new java.io.IOException("Approved Package revision is unavailable");
                        Path retainedPackageRoot=sourceFileTransaction.revisionRoot(SourceRevisionDomains.PACKAGE_SOURCE,
                                original.packageId,configured,approvedRevisions.businessSource.revision);
                        String retainedTree=SourceRevisionStore.treeDigest(retainedPackageRoot);
                        if(retainedTree.equals(SourceRevisionStore.treeDigest(root))) {
                            root=retainedPackageRoot;
                            request=inspectionRequest(original.packageId,root,original.environment,approved.workerConfigPath);
                            request.inspectionAction="revision";
                            current=String.valueOf(executeInspection(root,request).get("revisionDigest"));
                            if(!original.expectedRevisionDigest.equals(current))snapshotValidationRevision=current;
                        }
                    } catch(Exception unavailable) { /* The normal stale-schedule result below is fail-closed. */ }
                    if(!original.expectedRevisionDigest.equals(current)&&snapshotValidationRevision==null) {
                        throw new ScheduleSourceChangedException(original.expectedRevisionDigest,current,policy);
                    }
                }
                // Legacy records lack the registration identity needed to safely opt into a different source.
                if("ignore".equals(policy)) {
                    if(original.packageRootIdentity==null)throw new IllegalArgumentException("This legacy schedule requires a reviewed replacement before revalidating a changed package");
                    execution.expectedRevisionDigest=current;
                    if(execution.runInput!=null)execution.runInput.put("expectedRevisionDigest",current);
                    ValidatedScheduledScenario validated=validateScheduleInputs(root,execution,approvedConfigPath);
                    if(validated!=null){execution.inlineScenario=deepMap(validated.scenario);execution.expectedRevisionDigest=validated.revisionDigest;execution.validatedSensitiveSource=validated.containsSensitiveValues;}
                    store.recordScheduleSourceChange(original,current,false,clock.instant().toString());
                    store.audit(principal,"SCHEDULE_SOURCE_REVALIDATED",null,original.packageId,"schedule="+original.id+";stored="+original.expectedRevisionDigest+";current="+current+";policy="+policy+";source="+(original.packageChangePolicy==null?"server":"schedule"));
                    if(execution.configuration==null)refreshScheduleConfiguration(execution,original,root);
                    enforceScheduleLivePolicy(original,execution,principal,true);
                    return execution;
                }
            }
        }
        LoadSchedule validation=execution;
        if(snapshotValidationRevision!=null) {
            // The accepted digest includes the Package root path. Revalidating the same archived
            // bytes from their retained revision directory produces a different digest, so use
            // that location-specific digest only for this validation pass.
            validation=execution.copy();validation.expectedRevisionDigest=snapshotValidationRevision;
            if(validation.runInput!=null)validation.runInput.put("expectedRevisionDigest",snapshotValidationRevision);
        }
        ValidatedScheduledScenario validated=validateScheduleInputs(root,validation,approvedConfigPath);
        if(validated!=null){execution.inlineScenario=deepMap(validated.scenario);execution.validatedSensitiveSource=validated.containsSensitiveValues;}
        execution.listSummary=validation.listSummary;execution.loadModel=validation.loadModel;
        if(snapshotValidationRevision==null&&validated!=null)execution.expectedRevisionDigest=validated.revisionDigest;
        else if(snapshotValidationRevision!=null) {
            execution.expectedRevisionDigest=original.expectedRevisionDigest;
            if(execution.runInput!=null)execution.runInput.put("expectedRevisionDigest",original.expectedRevisionDigest);
        }
        if("package-revision-changed".equals(original.sourceStatus))
            store.recordScheduleSourceRestored(original,original.expectedRevisionDigest,clock.instant().toString());
        if(execution.configuration==null)refreshScheduleConfiguration(execution,original,root);
        enforceScheduleLivePolicy(original,execution,principal,false);
        return execution;
        } finally { sourcePublicationBarrier.readLock().unlock(); }
    }

    private static void requireScheduleConfigurationReview(LoadSchedule schedule) {
        if(schedule!=null&&schedule.configurationStatus!=null)
            throw new JobConflictException("ATT-SCHEDULE-CONFIG-REVIEW-REQUIRED",
                    "The selected Environment Config changed. Review and replace the Schedule snapshot before resuming or triggering it.");
    }
    private Path approvedScheduleConfigPath(LoadSchedule schedule) throws Exception {
        if(schedule.sourceProvenance==null)return workerConfigPath();
        try {
            return jobSourceClosures.snapshotForOwner(scheduleSourceOwner(schedule.id,schedule.snapshotVersion)).workerConfigPath;
        } catch(Exception unavailable) {
            throw sourceSnapshotAdmissionFailure(null,unavailable);
        }
    }
    private void refreshScheduleConfiguration(LoadSchedule execution,LoadSchedule approved,Path root) throws Exception {
        Map<String,Object> current=new LinkedHashMap<>(resolveExecutionConfiguration(execution.packageId,root,execution.environment));
        if(approved.configuration!=null){current.put("approvedConfigurationIdentity",approved.configuration.get("configurationIdentity"));current.put("environmentOrigin",approved.configuration.get("environmentOrigin"));Map<String,Object> origins=new LinkedHashMap<>((Map<String,Object>)current.get("origins"));origins.put("environment",approved.configuration.get("environmentOrigin"));current.put("origins",origins);Map<String,Object> paths=new LinkedHashMap<>((Map<String,Object>)current.get("authoredPaths"));paths.put("environment",((Map<?,?>)approved.configuration.get("authoredPaths")).get("environment"));current.put("authoredPaths",paths);}
        execution.configuration=configurationRevision(current,execution.expectedRevisionDigest);
    }
    private Map<String,Object> rebindScheduleConfiguration(LoadSchedule approved,Path packageRoot,
                                                            PinnedExecutionConfiguration sourceConfig,
                                                            String packageRevision) throws Exception {
        Map<String,Object> accepted=approved.configuration;
        String origin=String.valueOf(accepted.get("environmentOrigin"));
        String selection=("global".equals(origin)||"package".equals(origin))?null:approved.environment;
        Map<String,Object> current=new LinkedHashMap<>(resolveExecutionConfiguration(approved.packageId,packageRoot,
                selection,sourceConfig.workerConfigPath));
        if(!java.util.Objects.equals(current.get("environment"),accepted.get("environment")))
            throw new JobConflictException("ATT-SOURCE-REVISION-STALE","The approved Schedule Environment is no longer available in the selected Package and Config snapshots.");
        current.put("approvedConfigurationIdentity",accepted.get("configurationIdentity"));
        current.put("environmentOrigin",accepted.get("environmentOrigin"));
        Map<String,Object> origins=new LinkedHashMap<>((Map<String,Object>)current.get("origins"));
        origins.put("environment",accepted.get("environmentOrigin"));current.put("origins",origins);
        Map<String,Object> paths=new LinkedHashMap<>((Map<String,Object>)current.get("authoredPaths"));
        paths.put("environment",((Map<?,?>)accepted.get("authoredPaths")).get("environment"));current.put("authoredPaths",paths);
        return configurationRevision(current,packageRevision);
    }
    private ValidatedScheduledScenario validateScheduleInputs(Path root,LoadSchedule schedule) throws Exception {
        return validateScheduleInputs(root,schedule,workerConfigPath());
    }
    private ValidatedScheduledScenario validateScheduleInputs(Path root,LoadSchedule schedule,Path configPath) throws Exception {
        if("run".equals(schedule.effectiveJobType()))validateScheduledRun(schedule,root,configPath);
        else if("debug".equals(schedule.effectiveJobType()))validateScheduledDebugInput(root,schedule,configPath);
        else return validateScheduleScenario(root,schedule,configPath);
        return null;
    }

    private Map<String,Object> submitScheduledLoad(LoadSchedule schedule,String occurrenceId,String executionPrincipal,JobProvenance provenance) throws Exception {
        Path root=packageRoot(schedule.packageId);
        if(root==null||!Files.isDirectory(root,java.nio.file.LinkOption.NOFOLLOW_LINKS))
            throw new IllegalArgumentException("Configured schedule package is no longer available");
        validatePackageRoot(root);
        Map<String,Object> scenario=schedule.inlineScenario;
        if(scenario==null||schedule.expectedRevisionDigest==null)throw new IllegalArgumentException("Validated scheduled Load snapshot is incomplete");
        com.fasterxml.jackson.databind.node.ObjectNode input=JSON.createObjectNode();input.put("packageId",schedule.packageId);
        input.set("configurationProvenance",JSON.valueToTree(schedule.configuration));
        if(schedule.config!=null)input.put("config",schedule.config);if(schedule.environment!=null)input.put("environment",schedule.environment);
        input.set("inlineLoadScenario",JSON.valueToTree(scenario));input.put("expectedRevisionDigest",schedule.expectedRevisionDigest);
        applyInspectionPolicy(input,schedule.packageId);
        JobExecutionSpec retained=schedule.validatedSensitiveSource?null:capturePrevalidatedExecutionSpec("load",input,occurrenceId);
        if(retained!=null)retained.withScheduleSnapshot(schedule.id,schedule.snapshotVersion);
        return submit("load",input,"load-schedule:"+schedule.id,true,occurrenceId,true,null,null,retained,false,provenance);
    }

    private Map<String,Object> submitScheduledDebug(LoadSchedule schedule,String occurrenceId,String executionPrincipal,JobProvenance provenance) throws Exception {
        Path root=packageRoot(schedule.packageId);
        if(root==null||!Files.isDirectory(root,java.nio.file.LinkOption.NOFOLLOW_LINKS))
            throw new IllegalArgumentException("Configured schedule package is no longer available");
        validatePackageRoot(root);
        String revisionDigest=schedule.expectedRevisionDigest;
        if(revisionDigest==null)throw new IllegalArgumentException("Validated scheduled Debug snapshot is incomplete");
        com.fasterxml.jackson.databind.node.ObjectNode input=JSON.createObjectNode();input.put("packageId",schedule.packageId);
        input.set("configurationProvenance",JSON.valueToTree(schedule.configuration));
        if(schedule.config!=null)input.put("config",schedule.config);if(schedule.environment!=null)input.put("environment",schedule.environment);
        input.set("target",JSON.valueToTree(Map.of("type",schedule.debugTargetType,"id",schedule.debugTargetId)));
        input.set("inlineDebugInput",JSON.valueToTree(schedule.inlineDebugInput));input.put("expectedRevisionDigest",revisionDigest);
        input.put("draftResourceId",schedule.debugResourceId);applyInspectionPolicy(input,schedule.packageId);
        JobExecutionSpec retained=capturePrevalidatedExecutionSpec("debug",input,null);
        return submit("debug",input,"debug-schedule:"+schedule.id,true,occurrenceId,true,null,null,retained,false,provenance);
    }

    private String validateScheduledDebugInput(Path root,LoadSchedule schedule) throws Exception {
        return validateScheduledDebugInput(root,schedule,workerConfigPath());
    }
    private String validateScheduledDebugInput(Path root,LoadSchedule schedule,Path configPath) throws Exception {
        if(!config.inspection.enabled)throw new NotFoundException();
        if(schedule.inlineDebugInput==null||!List.of("template","flow","tool").contains(schedule.debugTargetType)
                ||schedule.debugTargetId==null||schedule.debugTargetId.isBlank()
                ||schedule.debugResourceId==null||schedule.expectedRevisionDigest==null
                ||!schedule.expectedRevisionDigest.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("Scheduled Debug snapshot is incomplete");
        WorkerRequest request=inspectionRequest(schedule.packageId,root,schedule.environment);
        request.config=configPath.toString();
        request.inspectionAction="debug-input";request.inspectionType=schedule.debugTargetType;
        request.inspectionTargetId=schedule.debugTargetId;request.inlineDebugInput=deepMap(schedule.inlineDebugInput);
        Map<String,Object> inspected=executeInspection(root,request);
        Object rawDigest=inspected.get("revisionDigest"),rawSensitive=inspected.get("containsSensitiveValues");
        Object rawResource=inspected.get("resource"),rawTarget=inspected.get("target");
        if(!(rawDigest instanceof String)||!((String)rawDigest).matches("[a-f0-9]{64}")
                ||!(rawSensitive instanceof Boolean)||!(rawResource instanceof Map)||!(rawTarget instanceof Map))
            throw new IllegalStateException("Debug validation Worker returned an invalid response");
        @SuppressWarnings("unchecked") Map<String,Object> resource=(Map<String,Object>)rawResource;
        @SuppressWarnings("unchecked") Map<String,Object> target=(Map<String,Object>)rawTarget;
        if(!schedule.debugResourceId.equals(String.valueOf(resource.get("resourceId")))
                ||!schedule.debugTargetType.equals(String.valueOf(target.get("type")))
                ||!schedule.debugTargetId.equals(String.valueOf(target.get("id"))))
            throw new IllegalArgumentException("Scheduled Debug target changed; create a new schedule from a fresh preview");
        if(((Boolean)rawSensitive).booleanValue())
            throw new IllegalArgumentException("A Debug schedule cannot store submitted credentials, private values, or other classified sensitive fields. Keep classified package defaults protected or remove them from the override.");
        String digest=(String)rawDigest;
        requireScheduleRevision(schedule,digest);
        return digest;
    }

    private ValidatedScheduledScenario validateScheduleScenario(Path root,LoadSchedule schedule) throws Exception {
        return validateScheduleScenario(root,schedule,workerConfigPath());
    }
    private ValidatedScheduledScenario validateScheduleScenario(Path root,LoadSchedule schedule,Path configPath) throws Exception {
        Map<String,Object> requested=schedule.inlineScenario==null?readScheduledScenario(root,schedule.scenario):deepMap(schedule.inlineScenario);
        ValidatedScheduledScenario validated=validateScheduledScenario(root,schedule,requested,schedule.inlineScenario==null,configPath);
        if(schedule.load!=null&&!schedule.load.isEmpty()) {
            Map<String,Object> overridden=withScheduledLoadOptions(validated.scenario,schedule.load);
            validated=validateScheduledScenario(root,schedule,overridden,false,configPath);
        }
        if(schedule.inlineScenario!=null&&validated.containsSensitiveValues)
            throw new IllegalArgumentException("An inline schedule cannot store credentials, private values, or other classified sensitive fields. Remove them from the Load draft or keep them in package-managed configuration.");
        requireScheduleRevision(schedule,validated.revisionDigest);
        validateScheduledLoadLimits(config.inlineLoad,validated.scenario);schedule.loadModel=validated.model;
        schedule.listSummary=JobListIdentity.load(JSON.valueToTree(validated.scenario));return validated;
    }

    private Map<String,Object> readScheduledScenario(Path root,String relative) throws Exception {
        Path scenario=root.resolve(relative).normalize();validatePackagePath(root,relative,"scenario");
        if(!Files.isRegularFile(scenario)||!scenario.toRealPath().startsWith(root.toRealPath()))throw new IllegalArgumentException("Scheduled Load scenario must be a regular package file");
        if(Files.size(scenario)>config.maxRequestBytes)throw new IllegalArgumentException("Scheduled Load scenario exceeds server.maxRequestBytes");
        org.yaml.snakeyaml.LoaderOptions options=new org.yaml.snakeyaml.LoaderOptions();options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(20);options.setCodePointLimit(config.maxRequestBytes);
        Object raw;try(var stream=Files.newInputStream(scenario)){raw=new Yaml(new org.yaml.snakeyaml.constructor.SafeConstructor(options)).load(stream);}
        if(!(raw instanceof Map<?,?>))throw new IllegalArgumentException("Scheduled Load scenario must be a YAML mapping");
        @SuppressWarnings("unchecked") Map<String,Object> result=(Map<String,Object>)JSON.convertValue(raw,Map.class);
        return result;
    }

    private ValidatedScheduledScenario validateScheduledScenario(Path root,LoadSchedule schedule,Map<String,Object> scenario,
                                                                  boolean packageFile) throws Exception {
        return validateScheduledScenario(root,schedule,scenario,packageFile,workerConfigPath());
    }
    private ValidatedScheduledScenario validateScheduledScenario(Path root,LoadSchedule schedule,Map<String,Object> scenario,
                                                                  boolean packageFile,Path configPath) throws Exception {
        WorkerRequest request=inspectionRequest(schedule.packageId,root,schedule.environment);
        request.config=configPath.toString();
        request.inspectionAction="load-scenario";request.inlineLoadScenario=scenario;
        if(packageFile)request.inspectionPath=schedule.scenario;
        Map<String,Object> inspected=executeInspection(root,request);
        Object rawScenario=inspected.get("normalizedScenario"),rawDigest=inspected.get("revisionDigest"),rawModel=inspected.get("model"),rawSensitive=inspected.get("containsSensitiveValues"),rawAuthoredSensitive=inspected.get("containsSensitiveAuthoredValues");
        if(!(rawScenario instanceof Map)||!(rawDigest instanceof String)||!((String)rawDigest).matches("[a-f0-9]{64}")
                ||!(rawModel instanceof String)||!List.of("virtualUsers","arrivalRate").contains(rawModel)||!(rawSensitive instanceof Boolean)||(!packageFile&&!(rawAuthoredSensitive instanceof Boolean)))
            throw new IllegalStateException("Load validation Worker returned an invalid response");
        @SuppressWarnings("unchecked") Map<String,Object> normalized=(Map<String,Object>)JSON.convertValue(rawScenario,Map.class);
        return new ValidatedScheduledScenario(normalized,(String)rawDigest,(String)rawModel,
                ((Boolean)rawSensitive).booleanValue(),Boolean.TRUE.equals(rawAuthoredSensitive),request,inspected);
    }

    private static Map<String,Object> withScheduledLoadOptions(Map<String,Object> source,Map<String,String> options) {
        @SuppressWarnings("unchecked") Map<String,Object> scenario=(Map<String,Object>)JSON.convertValue(source,Map.class);
        Object raw=scenario.get("workloads");if(!(raw instanceof List<?> workloads)||workloads.isEmpty())throw new IllegalArgumentException("Scheduled Load scenario must contain workloads");
        List<Object> normalized=new ArrayList<>();
        for(Object value:workloads) {
            if(!(value instanceof Map<?,?>))throw new IllegalArgumentException("Scheduled Load workload is invalid");
            @SuppressWarnings("unchecked") Map<String,Object> workload=(Map<String,Object>)JSON.convertValue(value,Map.class);
            Object prior=workload.get("load");if(!(prior instanceof Map<?,?>))throw new IllegalArgumentException("Scheduled Load pacing is invalid");
            @SuppressWarnings("unchecked") Map<String,Object> load=(Map<String,Object>)JSON.convertValue(prior,Map.class);load.putAll(options);workload.put("load",load);normalized.add(workload);
        }
        scenario.put("workloads",normalized);return scenario;
    }

    private LoadSchedule buildLoadSchedule(JsonNode input,LoadSchedule prior,String principal) throws Exception {
        if(input==null||!input.isObject())throw new IllegalArgumentException("A JSON object is required");
        Set<String> allowed=Set.of("name","description","tags","packageId","jobType","executionType","schemaVersion","scenario","draftId","config","environment","timezone","cron","runAt","load","maxConcurrentRuns","enabled","packageChangePolicy");
        input.fieldNames().forEachRemaining(key->{if(!allowed.contains(key))throw new IllegalArgumentException("Unknown schedule field: "+key);});
        if(input.has("schemaVersion")&&!"att-schedule/v2".equals(fieldText(input,"schemaVersion",null,true)))throw new IllegalArgumentException("Unsupported schedule schemaVersion");
        LoadSchedule s=prior==null?new LoadSchedule():prior.copy();
        s.name=fieldText(input,"name",s.name,true);s.description=fieldText(input,"description",s.description,false);
        if(input.has("tags"))s.tags=scheduleTags(input.get("tags"));else if(s.tags==null)s.tags=List.of();
        s.packageId=fieldText(input,"packageId",s.packageId,true);
        if(input.has("packageChangePolicy")) {
            s.packageChangePolicy=fieldText(input,"packageChangePolicy",null,false);
            if(s.packageChangePolicy!=null&&!Set.of("strict","pause","ignore").contains(s.packageChangePolicy))throw new IllegalArgumentException("packageChangePolicy must be strict, pause, ignore or null for the server default");
        }
        boolean validateExecution=prior==null||!prior.enabled&&input.path("enabled").asBoolean(false)||prior!=null&&(
                input.has("scenario")&&!java.util.Objects.equals(input.path("scenario").asText(),prior.scenario)
                ||input.has("load")&&!input.get("load").equals(JSON.valueToTree(prior.load))
                ||!java.util.Objects.equals(s.packageId,prior.packageId)
                ||input.has("environment")&&!sameOptionalText(fieldText(input,"environment",null,false),prior.environment));
        String jobType=fieldText(input,"jobType",prior==null?"load":prior.effectiveJobType(),false);
        if(jobType==null||jobType.isBlank())jobType="load";
        if(input.has("executionType")) {
            String type=fieldText(input,"executionType",null,true);
            if(!List.of("run","load").contains(type))throw new IllegalArgumentException("executionType must be run or load");
            if(input.has("jobType")&&!type.equals(jobType))throw new IllegalArgumentException("executionType and jobType disagree");
            jobType=type;
        }
        if(!List.of("load","debug","run").contains(jobType))throw new IllegalArgumentException("jobType must be run, load or legacy debug");
        if(prior!=null&&!prior.effectiveJobType().equals(jobType))throw new IllegalArgumentException("A schedule job type is immutable; create a new schedule to change it");
        s.jobType=jobType;
        String draftId=fieldText(input,"draftId",null,false);
        if(draftId!=null) {
            if(prior!=null)throw new IllegalArgumentException("A validated draft can only create a new schedule");
            if(input.has("scenario")&&!input.get("scenario").isNull())throw new IllegalArgumentException("Provide either a validated draft or a package scenario path");
            String draftEnvironment=input.has("environment")?fieldText(input,"environment",null,false):null;
            draftEnvironment=draftEnvironment==null||draftEnvironment.isBlank()?retainedDraftEnvironment(draftId,principal,s.packageId):inspectionEnvironment(draftEnvironment,"environment");
            s.environment=draftEnvironment;
            if(runDrafts.containsKey(draftId))s.configuration=retainedConfiguration(runDrafts.get(draftId).preview);
            else if(debugDrafts.containsKey(draftId))s.configuration=retainedConfiguration(debugDrafts.get(draftId).preview);
            else if(quickLoadDrafts.containsKey(draftId))s.configuration=retainedConfiguration(quickLoadDrafts.get(draftId).preview);
            else if(advancedLoadDrafts.containsKey(draftId))s.configuration=retainedConfiguration(advancedLoadDrafts.get(draftId).preview);
            else if(catalogLoadDrafts.containsKey(draftId))s.configuration=catalogLoadDrafts.get(draftId).configuration;
            if("run".equals(jobType)) {
                RunDraft draft=runDraft(draftId,principal,s.packageId);
                if(!java.util.Objects.equals(draftEnvironment,draft.workerInput.path("environment").isTextual()?draft.workerInput.path("environment").asText():null))throw new IllegalArgumentException("Schedule environment differs from the validated RUN draft");
                s.runInput=JSON.convertValue(draft.workerInput,Map.class);s.expectedRevisionDigest=draft.revision;
                s.config=draft.workerInput.path("config").isTextual()?draft.workerInput.path("config").asText():null;
                s.scenario=null;s.inlineScenario=null;s.load=new LinkedHashMap<>();
                if(draft.resourceDebugDraft!=null) {
                    DebugDraft debug=draft.resourceDebugDraft;
                    if(debug.containsSensitiveValues)throw new IllegalArgumentException("A RUN schedule cannot persist submitted sensitive values");
                    s.inlineDebugInput=deepMap(debug.scheduleInput);s.runInput.put("inlineDebugInput",s.inlineDebugInput);
                    s.inlineDebugTestdataPaths=normalizedDebugTestdataPaths(debug.input);
                    s.debugTargetType=debug.targetType;s.debugTargetId=debug.targetId;s.debugResourceId=debug.resourceId;
                }
            } else if("debug".equals(jobType)) {
                DebugDraft debug=scheduleDraftDebug(draftId,principal,s.packageId,draftEnvironment);
                if(debug.containsSensitiveValues)throw new IllegalArgumentException("A Debug schedule cannot persist submitted credentials, private values, or other classified sensitive fields. Keep classified package defaults protected or remove them from the override.");
                s.scenario=null;s.inlineScenario=null;s.inlineDebugInput=deepMap(debug.scheduleInput);
                s.inlineDebugTestdataPaths=normalizedDebugTestdataPaths(debug.input);
                s.debugTargetType=debug.targetType;s.debugTargetId=debug.targetId;s.debugResourceId=debug.resourceId;
                s.expectedRevisionDigest=debug.revisionDigest;s.loadModel=null;s.load=new LinkedHashMap<>();
            } else {
                s.scenario=null;s.inlineDebugInput=null;s.inlineDebugTestdataPaths=null;s.debugTargetType=null;s.debugTargetId=null;s.debugResourceId=null;s.expectedRevisionDigest=null;
                CatalogLoadDraftState catalogDraft=scheduleCatalogLoadDraft(draftId,principal,s.packageId,draftEnvironment);
                if(catalogDraft!=null) {
                    s.inlineScenario=deepMap(catalogDraft.scenario);s.catalogSnapshot=true;
                    s.expectedRevisionDigest=catalogDraft.revisionDigest;s.loadModel=catalogDraft.model;
                } else {
                    s.inlineScenario=scheduleDraftScenario(draftId,principal,s.packageId,draftEnvironment);
                    s.catalogSnapshot=false;
                }
            }
        } else if("run".equals(jobType)) {
            if(s.runInput==null)throw new IllegalArgumentException("A RUN schedule requires a validated RUN draft");
            if(input.has("scenario")||input.has("load"))throw new IllegalArgumentException("RUN schedules cannot use Load fields");
        } else if("debug".equals(jobType)) {
            if(s.inlineDebugInput==null||s.inlineScenario!=null)throw new IllegalArgumentException("A Debug schedule requires a validated Debug draft snapshot");
            if(input.has("scenario")&&!input.get("scenario").isNull()&&!input.get("scenario").asText().isBlank())
                throw new IllegalArgumentException("A Debug snapshot cannot be replaced by a Load scenario path");
            if(!s.load.isEmpty())throw new IllegalArgumentException("Debug schedules cannot use Load option overrides");
            s.scenario=null;
        } else if(s.inlineScenario==null) {
            if(s.inlineDebugInput!=null)throw new IllegalArgumentException("A Debug snapshot cannot be changed to a Load schedule");
            s.scenario=fieldText(input,"scenario",s.scenario,true);
        } else {
            if(input.has("scenario")&&!input.get("scenario").isNull()&&!input.get("scenario").asText().isBlank())
                throw new IllegalArgumentException("An inline scenario snapshot cannot be replaced by a package path");
            if(input.has("draftId"))throw new IllegalArgumentException("An inline scenario snapshot cannot be replaced");
        }
        s.config=fieldText(input,"config",s.config,false);s.environment=fieldText(input,"environment",s.environment,false);
        s.timezone=fieldText(input,"timezone",s.timezone, !input.hasNonNull("runAt")&&s.runAt==null);
        if(input.hasNonNull("runAt")&&input.hasNonNull("cron"))throw new IllegalArgumentException("Provide exactly one cron or runAt trigger");
        // A schedule holds exactly one trigger, so an update that supplies a new trigger replaces the stored one instead of retaining the field the request omits.
        if(input.hasNonNull("runAt")) {s.runAt=fieldText(input,"runAt",null,true);s.cron=null;}
        else if(input.hasNonNull("cron")) {s.cron=fieldText(input,"cron",null,true);s.runAt=null;}
        else {s.runAt=fieldText(input,"runAt",s.runAt,false);s.cron=fieldText(input,"cron",s.cron,s.runAt==null);}
        // Studio serializes timestamps with milliseconds; retain the persisted canonical value when it denotes the same instant.
        if(prior!=null&&LoadSchedule.sameInstant(s.runAt,prior.runAt))s.runAt=prior.runAt;
        if(s.runAt!=null&&s.cron!=null)throw new IllegalArgumentException("Provide exactly one cron or runAt trigger");
        if(s.timezone==null)s.timezone="UTC";
        if(input.has("enabled")){if(!input.get("enabled").isBoolean())throw new IllegalArgumentException("enabled must be true or false");s.enabled=input.get("enabled").booleanValue();}
        if(input.has("maxConcurrentRuns")){
            JsonNode limit=input.get("maxConcurrentRuns");if(!limit.isIntegralNumber()||!limit.canConvertToInt())throw new IllegalArgumentException("maxConcurrentRuns must be an integer");
            int maximum=limit.intValue();if(maximum<1||maximum>config.scheduling.maxConcurrentRuns)throw new IllegalArgumentException("maxConcurrentRuns must be between 1 and server.scheduling.maxConcurrentRuns");s.maxConcurrentRuns=maximum;
        }
        if(input.has("load"))s.load=loadOptions(input.get("load"));else if(s.load==null)s.load=new LinkedHashMap<>();
        if("debug".equals(s.effectiveJobType())&&s.load!=null&&!s.load.isEmpty())throw new IllegalArgumentException("Debug schedules cannot use Load option overrides");
        if(s.name.isBlank()||s.name.length()>120||containsControl(s.name))throw new IllegalArgumentException("name must be 1 to 120 characters without control characters");
        if(s.description!=null&&(s.description.length()>500||containsControl(s.description)))throw new IllegalArgumentException("description must be at most 500 characters without control characters");
        if(packageRoot(s.packageId)==null)throw new IllegalArgumentException("Unknown packageId");
        Path root=packageRoot(s.packageId);validatePackageRoot(root);
        if(s.config!=null&&!s.config.isBlank()&&!("config/config.yaml".equals(s.config)||config.runtimeConfigPath.toString().equals(s.config)))
            throw new IllegalArgumentException("A schedule must use the shared runtime configuration");
        s.config="config/config.yaml";
        s.environment=s.environment==null||s.environment.isBlank()?null:safeText(s.environment,128,"environment");
        if("run".equals(s.effectiveJobType())) {
            JsonNode snapshot=JSON.valueToTree(s.runInput);
            String expectedEnvironment=snapshot.path("environment").isTextual()?snapshot.path("environment").asText():null;
            String expectedConfig=snapshot.path("config").isTextual()?snapshot.path("config").asText():null;
            boolean sameRuntimeConfig="config/config.yaml".equals(expectedConfig)||config.runtimeConfigPath.toString().equals(expectedConfig);
            if(!s.packageId.equals(snapshot.path("packageId").asText())||!java.util.Objects.equals(s.environment,expectedEnvironment)||!sameRuntimeConfig)
                throw new IllegalArgumentException("A RUN snapshot is immutable; create a new schedule for changed values");
            if(input.has("scenario")||s.load!=null&&!s.load.isEmpty())throw new IllegalArgumentException("RUN schedules cannot use Load fields");
            if(validateExecution&&prior==null)validateScheduledRun(s,root);
        } else if("debug".equals(s.effectiveJobType())) {
            if(s.config!=null&&!"config/config.yaml".equals(s.config))throw new IllegalArgumentException("A Debug schedule must use the configuration validated by the Debug draft");
            if(prior!=null&&debugSnapshotInputChanged(prior,s,input))throw new IllegalArgumentException("A Debug snapshot is immutable; create a new schedule for changed values");
            if(validateExecution&&prior==null)validateScheduledDebugInput(root,s);
        } else if(s.inlineScenario==null) {
            s.scenario=safeRelative(s.scenario,"scenario");if(s.scenario==null)throw new IllegalArgumentException("scenario or draftId is required");
            if(validateExecution){validatePackagePath(root,s.scenario,"scenario");Path scenarioPath=root.resolve(s.scenario).normalize();
            if(!Files.isRegularFile(scenarioPath)||!scenarioPath.toRealPath().startsWith(root.toRealPath()))throw new IllegalArgumentException("scenario must be a regular file inside the configured package");}
            if(s.inlineDebugInput!=null)throw new IllegalArgumentException("A Debug snapshot cannot be changed to a Load schedule");
        } else {
            if(!config.inlineLoad.enabled&&!s.catalogSnapshot)throw new InlineLoadDisabledException();
            if(scenarioInputChanged(prior,s,input))throw new IllegalArgumentException("An inline scenario snapshot is immutable; create a new schedule for changed values");
            if(s.load!=null&&!s.load.isEmpty())throw new IllegalArgumentException("Inline scenario snapshots cannot use separate Load overrides");
        }
        if(validateExecution) {
            if(s.configuration==null||!java.util.Objects.equals(s.environment,s.configuration.get("environment"))||!java.util.Objects.equals(s.packageId,s.configuration.get("packageId")))
                s.configuration=resolveExecutionConfiguration(s.packageId,root,s.environment);
            s.environment=(String)s.configuration.get("environment");
            authorizeConfiguration(s.configuration);
        }
        java.time.ZoneId zone=scheduleZone(s.timezone);
        if(s.runAt==null) {
            CronExpression cron=CronExpression.parse(s.cron,config.scheduling.minimumIntervalMinutes);
            cron.validateTimezoneMinimumInterval(zone,config.scheduling.minimumIntervalMinutes,clock.instant());
        } else if(prior==null||!LoadSchedule.sameInstant(s.runAt,prior.runAt)||!prior.enabled&&s.enabled)
            s.runAt=futureRunAt(s.runAt);
        if(validateExecution&&prior==null&&"load".equals(s.effectiveJobType())) {
            ValidatedScheduledScenario validated=validateScheduleScenario(root,s);
            // New file-backed schedules need the same immutable baseline as draft-backed schedules.
            // Legacy rows without a digest keep their grandfathered validate-current behavior.
            s.expectedRevisionDigest=validated.revisionDigest;
            s.listSummary=JobListIdentity.load(JSON.valueToTree(validated.scenario));
            if(s.inlineScenario!=null)s.inlineScenario=deepMap(validated.scenario);
        }
        if(s.configuration!=null)s.configuration=configurationRevision(s.configuration,s.expectedRevisionDigest);
        Path registeredPackageRoot=packageRegistry.snapshot().packages.get(s.packageId);
        if(prior==null)s.packageRootIdentity=packageRootIdentity(registeredPackageRoot);
        else if(validateExecution) {
            if("load".equals(s.effectiveJobType())&&s.inlineScenario==null&&!java.util.Objects.equals(prior.packageId,s.packageId))s.packageRootIdentity=packageRootIdentity(registeredPackageRoot);
            validateScheduleForActivation(s,principal);
        }
        s.nextRunAt=s.runAt==null?nextRun(s.cron,s.timezone,clock.instant()).toString():s.runAt;
        s.updatedBy=principal;s.updatedAt=clock.instant().toString();return s;
    }
    private String futureRunAt(String runAt) {
        Instant fire;
        try { fire=Instant.parse(runAt); } catch(java.time.format.DateTimeParseException invalid) {throw new IllegalArgumentException("runAt must be an ISO-8601 instant with UTC offset");}
        if(!fire.isAfter(clock.instant()))throw new IllegalArgumentException("runAt must be in the future");
        return fire.toString();
    }
    private String retainedDraftEnvironment(String id,String principal,String packageId) {
        if(id.startsWith("R"))return runDraft(id,principal,packageId).workerInput.path("environment").asText(null);
        DebugDraft debug=debugDrafts.get(id);
        if(debug!=null&&debug.principal.equals(principal)&&debug.packageId.equals(packageId))return debug.environment;
        QuickLoadDraft quick=quickLoadDrafts.get(id);
        if(quick!=null&&quick.principal.equals(principal)&&quick.packageId.equals(packageId))return quick.environment;
        AdvancedLoadDraftState advanced=advancedLoadDrafts.get(id);
        if(advanced!=null&&advanced.principal.equals(principal)&&advanced.packageId.equals(packageId))return advanced.environment;
        CatalogLoadDraftState catalog=catalogLoadDrafts.get(id);
        if(catalog!=null&&catalog.principal.equals(principal)&&catalog.packageId.equals(packageId))return catalog.environment;
        throw new NotFoundException();
    }
    private Map<String,Object> scheduleDraftScenario(String draftId,String principal,String packageId,String environment) {
        synchronized(draftLock) {
            expireDrafts();
            QuickLoadDraft quick=quickLoadDrafts.get(draftId);
            if(quick!=null) {
                requireLiveDraft(quick.expiresAt);
                if(!quick.principal.equals(principal)||!quick.packageId.equals(packageId)||!java.util.Objects.equals(quick.environment,environment))throw new NotFoundException();
                return deepMap(quick.scenario);
            }
            AdvancedLoadDraftState advanced=advancedLoadDrafts.get(draftId);
            if(advanced!=null) {
                requireLiveDraft(advanced.expiresAt);
                if(!advanced.principal.equals(principal)||!advanced.packageId.equals(packageId)||!java.util.Objects.equals(advanced.environment,environment))throw new NotFoundException();
                return deepMap(advanced.scenario);
            }
            throw new NotFoundException();
        }
    }
    private CatalogLoadDraftState scheduleCatalogLoadDraft(String draftId,String principal,String packageId,String environment) {
        if(!CATALOG_LOAD_DRAFT_ID.matcher(draftId==null?"":draftId).matches())return null;
        synchronized(draftLock) {
            expireDrafts();CatalogLoadDraftState draft=catalogLoadDrafts.get(draftId);
            if(draft==null)throw new NotFoundException();
            requireLiveDraft(draft.expiresAt);
            if(!draft.principal.equals(principal)||!draft.packageId.equals(packageId)
                    ||!java.util.Objects.equals(draft.environment,environment))throw new NotFoundException();
            return draft;
        }
    }
    private DebugDraft scheduleDraftDebug(String draftId,String principal,String packageId,String environment) {
        synchronized(draftLock) {
            expireDrafts();DebugDraft draft=debugDrafts.get(draftId);
            if(draft==null)throw new NotFoundException();
            requireLiveDraft(draft.expiresAt);
            if(!draft.principal.equals(principal)||!draft.packageId.equals(packageId)||!java.util.Objects.equals(draft.environment,environment))throw new NotFoundException();
            return draft;
        }
    }
    private static boolean scenarioInputChanged(LoadSchedule prior,LoadSchedule current,JsonNode input) {
        if(prior==null||prior.inlineScenario==null)return false;
        if(input.has("draftId")||input.has("inlineScenario"))return true;
        return !java.util.Objects.equals(prior.packageId,current.packageId)
                ||!sameOptionalText(prior.environment,current.environment)
                ||!sameOptionalText(prior.config,current.config);
    }
    private static boolean debugSnapshotInputChanged(LoadSchedule prior,LoadSchedule current,JsonNode input) {
        if(prior==null||prior.inlineDebugInput==null)return false;
        if(input.has("draftId")||input.has("inlineDebugInput"))return true;
        return !java.util.Objects.equals(prior.packageId,current.packageId)
                ||!sameOptionalText(prior.environment,current.environment)
                ||!sameOptionalText(prior.config,current.config);
    }
    private static boolean sameOptionalText(String left,String right) {
        String normalizedLeft=left==null||left.isBlank()?null:left.trim();
        String normalizedRight=right==null||right.isBlank()?null:right.trim();
        return java.util.Objects.equals(normalizedLeft,normalizedRight);
    }
    /** Exact string-set equality that ignores order; rejects null/blank/duplicate values. */
    private static boolean sameUniqueStrings(List<?> left,List<String> right) {
        if(left==null||right==null||left.size()!=right.size())return false;
        java.util.LinkedHashSet<String> expected=new java.util.LinkedHashSet<String>();
        for(String value:right) {
            if(value==null||value.isBlank()||!expected.add(value))return false;
        }
        if(expected.size()!=right.size())return false;
        java.util.LinkedHashSet<String> actual=new java.util.LinkedHashSet<String>();
        for(Object value:left) {
            if(!(value instanceof String text)||text.isBlank()||!actual.add(text))return false;
        }
        return actual.equals(expected);
    }
    private static java.time.ZoneId scheduleZone(String timezone) {
        try{java.time.ZoneId zone=java.time.ZoneId.of(timezone);if(!java.time.ZoneId.getAvailableZoneIds().contains(timezone))throw new IllegalArgumentException();return zone;}
        catch(Exception invalid){throw new IllegalArgumentException("timezone must be a valid IANA timezone");}
    }
    private static String fieldText(JsonNode input,String name,String prior,boolean required) {
        if(!input.has(name)) {if(required&&(prior==null||prior.isBlank()))throw new IllegalArgumentException(name+" is required");return prior;}
        JsonNode node=input.get(name);if(node==null||node.isNull()){if(required)throw new IllegalArgumentException(name+" is required");return null;}
        if(!node.isTextual())throw new IllegalArgumentException(name+" must be a string");String value=node.asText().trim();
        if(value.length()>512||containsControl(value))throw new IllegalArgumentException(name+" is invalid");return value;
    }
    private static Map<String,String> loadOptions(JsonNode value) {
        if(!value.isObject())throw new IllegalArgumentException("load must be an object of Load option strings");
        Set<String> allowed=Set.of("users","arrivalRate","warmup","rampUp","duration","rampDown","thinkTime","maxConcurrent","overloadPolicy");
        Map<String,String> result=new LinkedHashMap<>();value.fields().forEachRemaining(entry->{
            if(!allowed.contains(entry.getKey()))throw new IllegalArgumentException("Unsupported Load option: "+entry.getKey());
            if(!entry.getValue().isTextual())throw new IllegalArgumentException("Load option values must be strings");
            String option=entry.getValue().asText();if(option.length()>128||containsControl(option))throw new IllegalArgumentException("Load option is invalid");result.put(entry.getKey(),option);
        });return result;
    }
    private static List<String> scheduleTags(JsonNode value) {
        if(!value.isArray()||value.size()>20)throw new IllegalArgumentException("tags must be an array of at most 20 labels");
        java.util.LinkedHashSet<String> tags=new java.util.LinkedHashSet<>();
        for(JsonNode tag:value){if(!tag.isTextual())throw new IllegalArgumentException("schedule tags must be strings");String label=tag.asText().trim();
            if(!label.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,47}"))throw new IllegalArgumentException("each tag must be 1 to 48 letters, numbers, or . _ : - characters");tags.add(label);}
        return List.copyOf(tags);
    }
    private static Instant nextRun(String cron,String timezone,Instant after) {return CronExpression.parse(cron,1).nextAfter(after,java.time.ZoneId.of(timezone));}
    private void requireSchedulingEnabled(){if(!config.scheduling.enabled||loadScheduleScheduler==null)throw new NotFoundException();}
    Map<String,Object> inspectionStatistics() {
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("server",inspectionMetrics.snapshot());
        List<Map<String,Object>> daemons=new ArrayList<>();
        for(InspectionWorker worker:inspectionWorkerPool)daemons.add(worker.metrics);
        result.put("workers",daemons);
        return result;
    }
    Map<String,Object> executionPoolStatistics() { return executionWorkers==null?Map.of("enabled",false):executionWorkers.metrics(); }
    Map<String,Object> counts() throws Exception {
        Map<String,Object> m=new LinkedHashMap<>();
        for(String state:List.of("QUEUED","PREPARING","RUNNING","PASS","FAIL","ERROR","INVALID","CANCELLED"))
            m.put(state.toLowerCase(),store.count(state));
        m.put("inspection",inspectionStatistics());m.put("executionPool",executionPoolStatistics());
        m.put("queueDepth",workers.getQueue().size());m.put("activeWorkers",workers.getActiveCount());
        m.put("completedSinceStart",completed.get());m.put("loadSchedulingEnabled",config.scheduling.enabled);
        if(config.scheduling.enabled){m.put("loadSchedules",store.scheduleCount());m.put("activeScheduledLoads",store.activeScheduledCount(null));m.put("loadScheduleMetrics",store.scheduleMetrics());}
        m.put("jobStorage",jobStorageSnapshot());m.put("eventJournal",eventJournalStatistics());
        m.put("sourceHistoryRetention",sourceHistoryRetentionMetrics());
        return m;
    }
    private Map<String,Object> sourceHistoryRetentionMetrics() {
        Map<String,Map<String,Object>> ordered=new java.util.TreeMap<>(sourceHistoryRetentionScopes);
        List<Map<String,Object>> scopes=new ArrayList<>(ordered.values());
        boolean failed=scopes.stream().anyMatch(scope->"FAILED".equals(scope.get("state")));
        boolean deferred=scopes.stream().anyMatch(scope->"DEFERRED".equals(scope.get("state")));
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("state",scopes.isEmpty()?"UNKNOWN":failed?"DEGRADED":deferred?"DEFERRED":"OK");
        result.put("cleanupAttemptsSinceStart",sourceHistoryCleanupAttempts.get());
        result.put("cleanupSuccessesSinceStart",sourceHistoryCleanupSuccesses.get());
        result.put("cleanupFailuresSinceStart",sourceHistoryCleanupFailuresSinceStart.get());
        result.put("removedSnapshotsSinceStart",sourceHistoryRevisionsRemoved.get());
        result.put("historyTransactionLimit",SourcePublicationHistory.MAX_RECORDS);
        if(sourceHistoryLastSuccessAt!=null)result.put("lastSuccessAt",sourceHistoryLastSuccessAt);
        if(sourceHistoryLastFailureAt!=null)result.put("lastFailureAt",sourceHistoryLastFailureAt);
        if(failed)result.put("alertCode","ATT-SOURCE-HISTORY-CLEANUP-FAILED");
        result.put("scopes",scopes);
        return result;
    }
    MonitoringSnapshot monitoringSnapshot(String requestId) throws Exception {
        long now=System.nanoTime();MonitoringSnapshot cached=cachedMonitoringSnapshot;
        if(cached!=null&&now-cachedMonitoringSnapshotAtNanos<MONITORING_SNAPSHOT_CACHE_NANOS)return monitoringRequest(cached,requestId);
        synchronized(monitoringSnapshotLock) {
            now=System.nanoTime();cached=cachedMonitoringSnapshot;
            if(cached!=null&&now-cachedMonitoringSnapshotAtNanos<MONITORING_SNAPSHOT_CACHE_NANOS)return monitoringRequest(cached,requestId);
            MonitoringSnapshot fresh=captureMonitoringSnapshot(requestId);
            cachedMonitoringSnapshot=fresh;cachedMonitoringSnapshotAtNanos=System.nanoTime();return fresh;
        }
    }
    private static MonitoringSnapshot monitoringRequest(MonitoringSnapshot snapshot,String requestId) {
        return new MonitoringSnapshot(snapshot.schemaVersion(),snapshot.capturedAt(),snapshot.origin(),requestId,
                snapshot.health(),snapshot.process(),snapshot.workers(),snapshot.http(),snapshot.journal(),snapshot.storage(),
                snapshot.inspection(),snapshot.executionPool(),snapshot.scheduledLoad(),snapshot.jobs());
    }
    private MonitoringSnapshot captureMonitoringSnapshot(String requestId) throws Exception {
        Instant captured=clock.instant();
        java.lang.management.MemoryMXBean memory=java.lang.management.ManagementFactory.getMemoryMXBean();
        java.lang.management.MemoryUsage heap=memory.getHeapMemoryUsage(),nonHeap=memory.getNonHeapMemoryUsage();
        java.lang.management.ThreadMXBean threads=java.lang.management.ManagementFactory.getThreadMXBean();
        Long gcCount=0L,gcTime=0L;boolean gcCountAvailable=false,gcTimeAvailable=false;
        for(var gc:java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()) {
            if(gc.getCollectionCount()>=0L){gcCount+=gc.getCollectionCount();gcCountAvailable=true;}
            if(gc.getCollectionTime()>=0L){gcTime+=gc.getCollectionTime();gcTimeAvailable=true;}
        }
        if(!gcCountAvailable)gcCount=null;if(!gcTimeAvailable)gcTime=null;
        java.lang.management.OperatingSystemMXBean operating=java.lang.management.ManagementFactory.getOperatingSystemMXBean();
        Double cpuLoad=null;Long cpuTime=null;
        if(operating instanceof com.sun.management.OperatingSystemMXBean extended) {
            double load=extended.getProcessCpuLoad();if(Double.isFinite(load)&&load>=0d)cpuLoad=load;
            long nanos=extended.getProcessCpuTime();if(nanos>=0L)cpuTime=nanos/1_000_000L;
        }
        int processors=Math.max(1,operating.getAvailableProcessors());
        MonitoringSnapshot.Process process=new MonitoringSnapshot.Process(
                nonnegative(heap.getUsed()),nonnegative(heap.getCommitted()),nonnegativeOrNull(heap.getMax()),
                nonnegative(nonHeap.getUsed()),nonnegative(nonHeap.getCommitted()),threads.getThreadCount(),
                threads.getDaemonThreadCount(),threads.getPeakThreadCount(),gcCount,gcTime,processors,cpuLoad,cpuTime,null);

        MonitoringSnapshot.Workers workerView=new MonitoringSnapshot.Workers(workers.getActiveCount(),config.maxConcurrent,
                workers.getQueue().size(),config.queuedLimit,config.maxConcurrent+config.queuedLimit,completed.get(),
                Math.max(0,config.maxConcurrent+config.queuedLimit-admissionSlots.availablePermits()),
                Math.max(0,config.maxConcurrentLoad-loadSlots.availablePermits()),store.activeLoadCount(),config.maxConcurrentLoad,
                loadCapacityRejections.get(),queueCapacityRejections.get(),null,null,
                Math.max(0,MAX_STREAM_OBSERVERS-streamSlots.availablePermits()),MAX_STREAM_OBSERVERS,null,null);
        MonitoringSnapshot.Http http=new MonitoringSnapshot.Http(monitoringRequests.requests(),monitoringRequests.successfulRequests(),
                monitoringRequests.redirectRequests(),monitoringRequests.clientErrors(),monitoringRequests.serverErrors(),
                monitoringRequests.percentile(.50),monitoringRequests.percentile(.95));

        Map<String,Object> journalData=eventJournalStatistics();
        MonitoringSnapshot.Journal journal=new MonitoringSnapshot.Journal(
                number(journalData,"activeJobs"),number(journalData,"degradedActiveJobs"),numberLong(journalData,"activeJournalBytes"),
                numberLong(journalData,"activeRetainedEvents"),numberLong(journalData,"activeRetainedMemoryBytes"),
                numberLong(journalData,"activeMemoryOverBudgetBytes"),numberLong(journalData,"activeCompactionAttempts"),
                numberLong(journalData,"activeCompactionFailures"),numberLong(journalData,"compactionFailuresSinceStart"),
                numberLong(journalData,"activeListenerDispatchFailures"),
                numberLong(journalData,"appendBytesWritten"),numberLong(journalData,"compactionBytesWritten"),
                nullableDouble(journalData,"writeAmplification"),
                nullableLong(journalData,"oldestActiveCompactionAgeMs"),numberLong(journalData,"maxJournalBytesPerJob"),
                numberLong(journalData,"memoryBudgetBytesPerJob"),nullableLong(journalData,"storageUsableBytes"),
                bool(journalData,"storageHeadroomLow"),number(journalData,"cachedTerminalJobs"),numberLong(journalData,"cachedTerminalWeightBytes"));

        Map<String,Object> quota=jobStorageSnapshot();
        Long storeUsable=null,storeTotal=null;
        try {var fileStore=Files.getFileStore(config.dataDir);storeUsable=fileStore.getUsableSpace();storeTotal=fileStore.getTotalSpace();}
        catch(Exception unavailable) { /* unavailable storage stays null in this read model */ }
        MonitoringSnapshot.Storage storage=new MonitoringSnapshot.Storage(
                text(quota,"state","unknown"),storeUsable,storeTotal,bool(quota,"enabled"),nullableLong(quota,"maxTotalBytes"),
                nullableLong(quota,"totalBytes"),nullableBoolean(quota,"measurementComplete"),nullableInt(quota,"eligibleJobs"),
                nullableInt(quota,"protectedJobs"),nullableInt(quota,"deletedJobs"),nullableLong(quota,"reclaimedBytes"),
                nullableBoolean(quota,"quotaUnmet"),nullableLong(quota,"cleanupTargetBytes"),nullableText(quota,"lastSweepAt"),
                nullableLong(quota,"maxSingleJobBytes"),artifactWriters.getActiveCount(),artifactWriters.getQueue().size(),
                artifactWriters.getQueue().size()+artifactWriters.getQueue().remainingCapacity(),pendingArtifactJobs.size(),
                archiveFailures.get(),archiveRetries.get(),null);

        Map<String,Object> inspectionData=inspectionMetrics.snapshot();
        long inspectionNanos=stageNanos(inspectionData,"DISPATCH")+stageNanos(inspectionData,"PROCESSING");
        int busy=0,live=0;
        List<MonitoringSnapshot.InspectionWorkerSnapshot> inspectionWorkers=new ArrayList<>();
        for(int slot=0;slot<inspectionWorkerPool.size();slot++) {
            InspectionWorker worker=inspectionWorkerPool.get(slot);
            if(worker.lock.isLocked())busy++;
            Process child=worker.process;if(child!=null&&child.isAlive())live++;
            boolean alive=child!=null&&child.isAlive();
            Long workerCpuNanos=nullableLong(worker.metrics,"processCpuNanos");
            inspectionWorkers.add(new MonitoringSnapshot.InspectionWorkerSnapshot(slot,worker.lock.isLocked(),alive,
                    nullableLong(worker.metrics,"heapUsedBytes"),workerCpuNanos==null?null:workerCpuNanos/1_000_000L,
                    workerMetricCount(worker.metrics,"INDEX_HIT"),workerMetricCount(worker.metrics,"INDEX_MISS"),
                    workerMetricCount(worker.metrics,"CONFIG_HIT"),workerMetricCount(worker.metrics,"CONFIG_MISS"),
                    workerMetricCount(worker.metrics,"INSPECTOR_HIT"),workerMetricCount(worker.metrics,"INSPECTOR_MISS")));
        }
        Map<String,MonitoringSnapshot.StageMetric> inspectionStages=new LinkedHashMap<>();
        for(att.metrics.InspectionMetrics.Stage stage:att.metrics.InspectionMetrics.Stage.values()) {
            String name=stage.name();inspectionStages.put(name,new MonitoringSnapshot.StageMetric(
                    stageCount(inspectionData,name),stageNanos(inspectionData,name)/1_000_000L));
        }
        MonitoringSnapshot.Inspection inspection=new MonitoringSnapshot.Inspection(config.inspection.enabled,
                inspectionWorkerPool.size(),busy,live,config.inspection.enabled?stageCount(inspectionData,"DISPATCH"):null,
                null,config.inspection.enabled?inspectionNanos/1_000_000L:null,
                config.inspection.enabled?stageCount(inspectionData,"STARTUP"):null,
                aggregateInspectionWorkerMetric("INDEX_HIT"),aggregateInspectionWorkerMetric("INDEX_MISS"),
                aggregateInspectionWorkerMetric("CONFIG_HIT"),aggregateInspectionWorkerMetric("CONFIG_MISS"),
                aggregateInspectionWorkerMetric("INSPECTOR_HIT"),aggregateInspectionWorkerMetric("INSPECTOR_MISS"),
                Map.copyOf(inspectionStages),List.copyOf(inspectionWorkers));

        Map<String,Object> executionData=executionPoolStatistics();
        MonitoringSnapshot.ExecutionPool executionPool=new MonitoringSnapshot.ExecutionPool(
                bool(executionData,"enabled"),nullableInt(executionData,"owned"),nullableInt(executionData,"ready"),nullableInt(executionData,"maxIdle"),
                nullableLong(executionData,"starts"),nullableLong(executionData,"leases"),nullableLong(executionData,"coldFallbacks"),
                nullableLong(executionData,"startupFailures"),nullableBoolean(executionData,"recoveryUncertain"),
                multiply(nullableLong(executionData,"idleHeapCapMb"),1024L*1024L),
                nullableBoolean(executionData,"idleCpuMetricsAvailable"),nullableDouble(executionData,"idleCpuMs"));

        Integer scheduleCount=null,activeSchedules=null;String nextDue=null;Map<String,Long> occurrenceCounts=null;
        if(config.scheduling.enabled) {
            scheduleCount=store.scheduleCount();activeSchedules=store.activeScheduledCount(null);
            Map<String,Object> scheduleData=store.scheduleMetrics();nextDue=scheduleData.get("nextDueAt") instanceof String value?value:null;
            occurrenceCounts=new LinkedHashMap<>();
            if(scheduleData.get("occurrences") instanceof Map<?,?> rows)for(String key:List.of("scheduled","submitted","skipped","failed-to-submit")) {
                Object value=rows.get(key);if(value instanceof Number count)occurrenceCounts.put(key,count.longValue());
            }
        }
        MonitoringSnapshot.ScheduledLoad scheduled=new MonitoringSnapshot.ScheduledLoad(config.scheduling.enabled,
                scheduleCount,activeSchedules,config.scheduling.enabled?config.scheduling.maxConcurrentRuns:null,
                nextDue,occurrenceCounts);
        Map<String,Long> jobStates=new LinkedHashMap<>();
        for(String state:List.of("QUEUED","PREPARING","RUNNING","PASS","FAIL","ERROR","INVALID","CANCELLED"))
            jobStates.put(state,store.count(state));
        return new MonitoringSnapshot("att-monitoring/v1",captured.toString(),"server-runtime",requestId,
                new MonitoringSnapshot.Health("UP",ServerBuildInfo.PRODUCT,
                        TimeUnit.NANOSECONDS.toMillis(Math.max(0L,System.nanoTime()-startedAtNanos))),
                process,workerView,http,journal,storage,inspection,executionPool,scheduled,Map.copyOf(jobStates));
    }
    MonitoringSnapshot.JobJournal monitoringJobJournal(String id) throws Exception {
        Job active=jobs.get(id);JobEvents source=active==null?cachedTerminalEvents(id):active.events;
        if(source==null)return new MonitoringSnapshot.JobJournal(id,false,null,null,null,null,null,null,null,
                null,null,null,null,null,null,null,null,null);
        Map<String,Object> values=source.metrics();
        return new MonitoringSnapshot.JobJournal(id,true,text(values,"journalPersistence","unknown"),
                nullableLong(values,"journalBytes"),nullableLong(values,"maxJournalBytes"),nullableLong(values,"retainedEventCount"),
                nullableLong(values,"retainedBytes"),nullableLong(values,"retainedMemoryBytes"),nullableLong(values,"compactionBacklogBytes"),
                nullableBoolean(values,"historyTruncated"),nullableBoolean(values,"sequenceGapDetected"),
                nullableLong(values,"compactionAttempts"),nullableLong(values,"compactionFailures"),
                nullableLong(values,"listenerDispatchFailures"),nullableDouble(values,"journalWriteAmplification"),
                nullableText(values,"lastCompactionAt"),nullableLong(values,"lastCompactionDurationMs"),
                nullableLong(values,"lastCompactionAgeMs"));
    }
    private JobEvents cachedTerminalEvents(String id) {
        synchronized(terminalEventCacheLock){return terminalEventCache.get(id);}
    }
    void requireMonitoringJob(String id,String principal,boolean systemAdmin) throws Exception {
        if(systemAdmin) {
            if(!JOB_ID.matcher(id).matches()||store.get(id)==null)throw new NotFoundException();
        } else requireJobOwner(id,principal);
    }
    void recordApiRequest(int status,long durationNanos) { monitoringRequests.record(status,durationNanos); }
    private static long stageCount(Map<String,Object> data,String stage) {Object value=data.get(stage);return value instanceof Map<?,?> row&&row.get("count") instanceof Number n?n.longValue():0L;}
    private static long stageNanos(Map<String,Object> data,String stage) {Object value=data.get(stage);return value instanceof Map<?,?> row&&row.get("totalNanos") instanceof Number n?n.longValue():0L;}
    private static int number(Map<String,Object> values,String key) {return (int)Math.max(0L,numberLong(values,key));}
    private static long numberLong(Map<String,Object> values,String key) {Object value=values.get(key);return value instanceof Number n?Math.max(0L,n.longValue()):0L;}
    private static Long nullableLong(Map<String,Object> values,String key) {Object value=values.get(key);return value instanceof Number n&&n.longValue()>=0L?n.longValue():null;}
    private static String nullableText(Object value) {return value instanceof String s?s:null;}
    private static Double nullableDouble(Map<String,Object> values,String key) {Object value=values.get(key);return value instanceof Number n&&Double.isFinite(n.doubleValue())&&n.doubleValue()>=0d?n.doubleValue():null;}
    private static String nullableText(Map<String,Object> values,String key) {Object value=values.get(key);return value instanceof String s?s:null;}
    private static Long multiply(Long value,long factor) {return value==null||value>Long.MAX_VALUE/factor?null:value*factor;}
    private static Integer nullableInt(Map<String,Object> values,String key) {Object value=values.get(key);return value instanceof Number n&&n.longValue()>=0L?(int)Math.min(Integer.MAX_VALUE,n.longValue()):null;}
    private static Boolean nullableBoolean(Map<String,Object> values,String key) {Object value=values.get(key);return value instanceof Boolean b?b:null;}
    private static boolean bool(Map<String,Object> values,String key) {return Boolean.TRUE.equals(values.get(key));}
    private static String text(Map<String,Object> values,String key,String fallback) {Object value=values.get(key);return value instanceof String s?s:fallback;}
    private static Long nonnegative(long value) {return Math.max(0L,value);}
    private static Long nonnegativeOrNull(long value) {return value<0L?null:value;}
    private static Long workerMetricCount(Map<String,Object> values,String stage) {
        Object value=values.get(stage);
        return value instanceof Map<?,?> row&&row.get("count") instanceof Number count&&count.longValue()>=0L?count.longValue():null;
    }
    private Long aggregateInspectionWorkerMetric(String stage) {
        long total=0L;boolean observed=false;
        for(InspectionWorker worker:inspectionWorkerPool) {
            Long count=workerMetricCount(worker.metrics,stage);
            if(count!=null){observed=true;total=saturatedAdd(total,count);}
        }
        return observed?total:null;
    }
    private static Integer nodeInt(JsonNode node,String field) {JsonNode value=node.path(field);return value.isIntegralNumber()&&value.canConvertToInt()&&value.asInt()>=0?value.asInt():null;}
    Path artifact(Job job,String requested) throws Exception {
        if(requested==null||requested.isBlank())throw new IllegalArgumentException("artifact path is required");
        Path base=config.dataDir.resolve("jobs").resolve(job.id).resolve("output").toRealPath();Path relative=Paths.get(requested);
        if(relative.isAbsolute())throw new IllegalArgumentException("Artifact path must be relative to job output");
        Path candidate=base.resolve(relative).normalize();if(!candidate.startsWith(base)||!Files.exists(candidate,java.nio.file.LinkOption.NOFOLLOW_LINKS))throw new NotFoundException();
        Path walk=base;for(Path part:base.relativize(candidate)){walk=walk.resolve(part);if(Files.isSymbolicLink(walk))throw new NotFoundException();}
        Path real=candidate.toRealPath();if(!real.startsWith(base)||!Files.isRegularFile(real))throw new NotFoundException();return real;
    }
    private void transition(Job j,String next) throws Exception {synchronized(j){if(j.terminal())return;j.status=next;if("RUNNING".equals(next))j.startedAt=Instant.now();store.update(j);append(j,"status",Map.of("jobId",j.id,"status",next));}}
    // terminal() shares this monitor; SSE also waits for JobEvents' result marker before closing.
    void finish(Job j,String status,int code) throws Exception {finish(j,status,code,null);}
    void finish(Job j,String status,int code,String console) throws Exception {
        synchronized(j) {
            if(j.terminal())return;
            if("load".equals(j.command)&&j.resultJson==null) {
                List<Map<String,Object>> diagnostics=new ArrayList<>();
                if(j.diagnosticJson!=null) {
                    Object parsed=JSON.readValue(j.diagnosticJson,Object.class);
                    if(parsed instanceof Map<?,?> diagnostic)diagnostics.add((Map<String,Object>)diagnostic);
                }
                for(Map<String,Object> secondary:j.secondaryDiagnostics)if(diagnostics.size()<4)diagnostics.add(new LinkedHashMap<>(secondary));
                if(j.protocolDiagnostic!=null)diagnostics.add(new LinkedHashMap<String,Object>(j.protocolDiagnostic));
                if(j.journalDiagnostic!=null)diagnostics.add(new LinkedHashMap<String,Object>(j.journalDiagnostic));
                Map<String,Object> fallback=new LinkedHashMap<>();
                fallback.put("executionId",j.id);fallback.put("status",status);fallback.put("exitCode",code);
                fallback.put("diagnostics",diagnostics);fallback.put("summary",Map.of());
                Map<String,Object> projected=att.server.api.LoadTerminalResult.projectOperationResult(fallback,status,code);
                attachJobDiagnostics(projected,j);
                j.resultJson=JSON.writeValueAsString(projected);
            }
            j.status=status;j.exitCode=code;j.finishedAt=Instant.now();store.update(j);
            append(j,"status",Map.of("jobId",j.id,"status",status));
            enrichPersistedLoadResultWithJournalDiagnostic(j);
            Map<String,Object> result=new LinkedHashMap<>();
            result.put("jobId",j.id);result.put("status",status);result.put("exitCode",code);
            result.put("result",j.resultJson==null?null:publicJson(j.id,j.resultJson));
            if(console!=null&&!console.isBlank())result.put("console",console);
            Map<String,Object> terminalPayload=prepareEventPayload(j,"result",result);
            Map<String,Object> boundedTerminalPayload=j.events.projectPayload(terminalPayload);
            Object terminalLimit=boundedTerminalPayload.get("journalLimit");
            if(terminalLimit instanceof Map<?,?> notice&&"ATT-JOURNAL-EVENT-TRUNCATED".equals(notice.get("code"))) {
                j.journalDiagnostic=new LinkedHashMap<String,Object>((Map<String,Object>)notice);
                enrichPersistedLoadResultWithJournalDiagnostic(j);
            }
            Map<String,Object> terminalEvent=appendProjected(j,"result",boundedTerminalPayload);
            if("load".equals(j.command)) {
                Map<String,Object> worker=j.workerMetrics==null?new LinkedHashMap<>():new LinkedHashMap<>(j.workerMetrics);
                Map<String,Object> sizes=new LinkedHashMap<>();
                // Worker frame telemetry is carried outside the public result payload.
                if(worker.get("loadResultTransport") instanceof Map<?,?> transport) {
                    for(String key:new String[]{"workerFrameBytes","workerFrameLimitBytes","journalDataLimitBytes"})
                        if(transport.get(key) instanceof Number)sizes.put(key,transport.get(key));
                }
                Object eventData=terminalEvent.get("data");
                sizes.put("storedResultBytes",j.resultJson==null?0:j.resultJson.getBytes(StandardCharsets.UTF_8).length);
                sizes.put("journalDataBytes",JSON.writeValueAsBytes(eventData).length);
                sizes.put("journalEventBytes",JSON.writeValueAsBytes(terminalEvent).length);
                Object sseData=publicEventData(eventData,config.dataDir.resolve("jobs").resolve(j.id).resolve("output"),packageRootForJob(j.id));
                String ssePayload=JSON.writeValueAsString(sseData);
                String sseEvent="id: "+terminalEvent.get("id")+"\nevent: result\ndata: "+ssePayload+"\n\n";
                sizes.put("sseEventBytes",sseEvent.getBytes(StandardCharsets.UTF_8).length);
                sizes.put("sseEventLimitBytes",JobEvents.MAX_EVENT_DATA_BYTES);
                sizes.put("journalDataLimitBytes",JobEvents.MAX_EVENT_DATA_BYTES);
                sizes.put("workerFrameLimitBytes",att.server.api.internal.WorkerProtocol.MAX_FRAME_BYTES);
                worker.put("loadTerminalResult",sizes);
                j.workerMetrics=worker;
                store.update(j);
            }
        }
        if("load".equals(j.command)) {
            Instant[] window=loadExecutionWindow(j);
            sutMetrics.jobFinished(j.id,window[0],window[1],loadExecutionPhaseWindows(j));
        }
    }
    /** Requested cancel terminal state without a synthetic ATT-SERVER-CANCELLED diagnostic event. */
    private void finishCancelled(Job j){
        try{finish(j,"CANCELLED",143);}
        catch(Exception finalizationFailure){
            logJobFailure(j,"job.cancel-finalization",finalizationFailure);
            j.status="CANCELLED";j.exitCode=143;j.finishedAt=Instant.now();
        }
    }
    private void finishQuietly(Job j,String status,int code,String diagnostic,String message){
        try{
            j.diagnosticJson=JSON.writeValueAsString(Map.of("code",diagnostic,"summary",message));
            append(j,"diagnostic",JSON.readValue(j.diagnosticJson,Map.class));
            finish(j,status,code);
        } catch(Exception finalizationFailure){
            logJobFailure(j,"job.finalization",finalizationFailure);
            j.status=status;j.exitCode=code;j.finishedAt=Instant.now();
        }
    }
    private Map<String,Object> append(Job j,String type,Map<String,?> data) throws Exception {
        return recordAppendedEvent(j,type,j.events.append(type,prepareEventPayload(j,type,data)));
    }
    private Map<String,Object> appendProjected(Job j,String type,Map<String,Object> boundedPayload) throws Exception {
        return recordAppendedEvent(j,type,j.events.appendProjected(type,boundedPayload));
    }
    private Map<String,Object> prepareEventPayload(Job j,String type,Map<String,?> data) {
        Map<String,Object> payload=new LinkedHashMap<>();if(data!=null)data.forEach(payload::put);
        Object existing=payload.get("console");
        if(existing instanceof String line&&!line.isBlank()) payload.put("console",publishConsole(line));
        else {String line=lifecycleConsole(j,type,payload);if(line!=null&&!line.isBlank())payload.put("console",publishConsole(line));}
        return payload;
    }
    private Map<String,Object> recordAppendedEvent(Job j,String type,Map<String,Object> appended) {
        Object bounded=appended.get("data");
        if(bounded instanceof Map<?,?> eventData&&eventData.get("journalLimit") instanceof Map<?,?> notice
                &&"ATT-JOURNAL-EVENT-TRUNCATED".equals(notice.get("code")))
            j.journalDiagnostic=new LinkedHashMap<String,Object>((Map<String,Object>)notice);
        Map<String,Object> journalNotice=j.events.diagnostic();
        if(journalNotice!=null&&("ATT-JOURNAL-PERSISTENCE-DEGRADED".equals(journalNotice.get("code"))
                ||j.journalDiagnostic==null))
            j.journalDiagnostic=new LinkedHashMap<>(journalNotice);
        return appended;
    }
    private void enrichPersistedLoadResultWithJournalDiagnostic(Job job) {
        if(job.journalDiagnostic==null||job.resultJson==null)return;
        String originalResultJson=job.resultJson;
        try {
            Object parsed=JSON.readValue(job.resultJson,Object.class);
            if(parsed instanceof Map<?,?> priorResult) {
                Map<String,Object> enriched=loadResultWithProtocolWarning((Map<String,Object>)priorResult,job);
                job.resultJson=JSON.writeValueAsString(enriched);
                store.update(job);
            }
        } catch(Exception ignored) {
            // Preserve the original execution result if optional journal diagnostics cannot be projected.
            job.resultJson=originalResultJson;
        }
    }
    private static String lifecycleConsole(Job j,String type,Map<String,Object> payload) {
        String mode=executionMode(j==null?null:j.command);
        String jobId=payload.get("jobId") instanceof String id&&!id.isBlank()?id:j==null?"unknown":j.id;
        if("status".equals(type)) return att.console.ExecutionConsoleFormatter.lifecycle(mode,jobId,String.valueOf(payload.get("status")),null);
        if("result".equals(type)) return att.console.ExecutionConsoleFormatter.lifecycle(mode,jobId,String.valueOf(payload.get("status")),payload.get("exitCode") instanceof Number number?number.intValue():null);
        if("diagnostic".equals(type)) return att.console.ExecutionConsoleFormatter.diagnostic(mode,payload.get("code") instanceof String code?code:null,payload.get("summary") instanceof String summary?summary:null);
        return null;
    }
    private static String executionMode(String command) {
        if("debug".equals(command)) return "DEBUG";
        if("load".equals(command)) return "LOAD";
        return "RUN";
    }
    private static String publishConsole(String line) {
        return att.server.api.internal.DiagnosticSanitizer.redactAbsolutePaths(att.server.api.internal.DiagnosticSanitizer.redactText(line));
    }
    private static String required(JsonNode node,String name){JsonNode v=node.get(name);if(v==null||!v.isTextual()||v.asText().isBlank())throw new IllegalArgumentException(name+" is required");return v.asText();}
    private static String safeText(String s,int max,String name){if(s!=null&&(s.length()>max||s.contains("\n")||s.contains("\r")))throw new IllegalArgumentException("Invalid "+name);return s;}
    private static String safeRelative(String s,String name){if(s==null||s.isBlank())return null;Path p=Paths.get(s);if(p.isAbsolute()||p.normalize().startsWith("..")||s.indexOf('\0')>=0)throw new IllegalArgumentException(name+" must stay inside PACKAGE_ROOT");return p.normalize().toString();}
    private static List<String> safePaths(List<String> paths,String name){if(paths==null)return null;List<String> out=new ArrayList<>();for(String p:paths){if(p==null)throw new IllegalArgumentException(name+" entries must be non-empty paths");out.add(safeRelative(p,name));}return out;}
    private void validatePackageRoot(Path root) throws Exception {
        Path current=root.toRealPath();
        PackageRegistry.Snapshot registry=packageRegistry.snapshot();
        boolean registeredRevision=false;
        for(Map.Entry<String,Path> entry:registry.packages.entrySet()) {
            if(registry.allowedRoots.stream().anyMatch(entry.getValue()::startsWith)
                    &&(sourceFileTransaction.ownsRevision(SourceRevisionDomains.PACKAGE_SOURCE,entry.getKey(),entry.getValue(),current)
                        ||sourceFileTransaction.ownsExecutionRevision(SourceRevisionDomains.PACKAGE_SOURCE,entry.getKey(),entry.getValue(),current))) {
                registeredRevision=true;break;
            }
        }
        if(!current.equals(root)||!Files.isDirectory(current,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                ||!Files.isReadable(current)||!Files.isExecutable(current)
                ||!ServerConfig.hasReadSearchPermissionBits(current)
                ||!registeredRevision)
            throw new IllegalArgumentException("Configured Package root is no longer available under the original allowed root, canonical, and accessible");
    }
    private Path acceptedPackageRoot(Job job) {
        try {
            String retained=job.request.packageRoot;
            Path root=retained==null||retained.isBlank()?packageRoot(job.packageId):Paths.get(retained);
            if(root==null)throw new IllegalArgumentException("Accepted Package root is unavailable");
            if(!root.isAbsolute())throw new IllegalArgumentException("Accepted Package root is unavailable");
            return root.normalize();
        } catch(Exception invalid) { throw new IllegalArgumentException("Accepted Package root is unavailable"); }
    }
    private Path diagnosticPackageRoot(Job job) {
        if(job!=null&&job.request!=null
                &&WorkerRequest.JOB_OWNED_SOURCE_PROTOCOL.equals(job.request.protocolVersion)
                &&job.request.sourceSnapshotDirectory!=null) {
            try {
                Path root=Paths.get(job.request.sourceSnapshotDirectory).toAbsolutePath().normalize().resolve("package");
                if(!Files.isSymbolicLink(root)&&Files.isDirectory(root,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        &&root.toRealPath().equals(root))return root;
            } catch(Exception unavailable) { /* Use the accepted registered root as a fallback. */ }
        }
        return acceptedPackageRoot(job);
    }
    private static void validateAcceptedPackageRoot(Path root) throws Exception {
        if(Files.isSymbolicLink(root)||!Files.isDirectory(root,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                ||!Files.isReadable(root)||!Files.isExecutable(root)||!ServerConfig.hasReadSearchPermissionBits(root)
                ||!root.equals(root.toRealPath()))
            throw new IllegalArgumentException("Accepted Package source is no longer safely available");
    }
    private static void validatePackagePath(Path root,String relative,String name) throws Exception {if(relative==null)return;Path base=root.toRealPath();Path candidate=base.resolve(relative).normalize();if(!candidate.startsWith(base))throw new IllegalArgumentException(name+" escapes PACKAGE_ROOT");Path existing=candidate;while(existing!=null&&!Files.exists(existing))existing=existing.getParent();if(existing!=null&&!existing.toRealPath().startsWith(base))throw new IllegalArgumentException(name+" resolves outside PACKAGE_ROOT");}
    private static void validateTarget(Map<String,Object> target){if(target==null)throw new IllegalArgumentException("target is required");Object type=target.get("type"),id=target.get("id");if(!(type instanceof String)||!(id instanceof String))throw new IllegalArgumentException("target.type and target.id are required");}
    Path packageRootForJob(String id) throws Exception {
        Job active=jobs.get(id);
        if(active!=null)return acceptedPackageRoot(active);
        Map<String,Object> row=store.get(id);
        if(row==null)throw new NotFoundException();
        String packageId=String.valueOf(row.get("packageId"));
        JobSourceSnapshotOwnership.Lookup ownership=store.sourceOwnership(id);
        if(ownership.state()!=JobSourceSnapshotOwnership.LookupState.LEGACY_NO_BINDING) {
            // Result, event and artifact sanitization need a path prefix only. Do not
            // materialize a legacy Package revision for a managed Job after its owned
            // source tree has been released.
            return packageRegistry.snapshot().packages.get(packageId);
        }
        return packageRoot(packageId);
    }
    Path outputDirectoryForJob(String id) {
        return config.dataDir.resolve("jobs").resolve(id).resolve("output").toAbsolutePath().normalize();
    }
    Path artifactArchivePath(String id) { return config.dataDir.resolve("jobs").resolve(id).resolve("artifacts.zip"); }
    boolean acquireArtifactReadSlot() { return artifactReadSlots.tryAcquire(); }
    void releaseArtifactReadSlot() { artifactReadSlots.release(); }
    Map<String,Object> artifactIndex(String id) throws Exception { return artifactIndex(id,0,100); }
    JobArtifactOverview artifactOverview(String id) throws Exception {
        Map<String,Object> storedJob=store.get(id);if(storedJob==null)throw new NotFoundException();
        JsonNode publication=readArchiveStatus(artifactArchivePath(id).resolveSibling("archive-status.json"));
        String state=publication.path("state").asText("PENDING");
        if(store.workerQuarantined(id))state="FAILED";
        if("READY".equals(state)&&!Files.isRegularFile(artifactArchivePath(id)))state="FAILED";
        if("READY".equals(state))try {ArtifactArchive.verify(artifactArchivePath(id),false,trustedArtifactRunId(id,storedJob));}
        catch(Exception invalid){state="FAILED";}
        if(!"READY".equals(state))return new JobArtifactOverview(state,false,"UNVERIFIED",null,null,null,null,null,null,false);
        JsonNode value=publication.path("overview");
        if(publication.path("overviewVersion").asInt()!=1||!value.isObject())
            return new JobArtifactOverview(state,false,"UNVERIFIED",null,null,null,null,null,null,false);
        String report=value.path("approvedReportPath").isTextual()?value.path("approvedReportPath").asText():null;
        boolean complete=value.path("complete").asBoolean(false);
        long omitted=Math.max(0L,value.path("omittedCandidateCount").asLong(0L));
        List<JobArtifactOverview.OmissionCategory> omissions=new ArrayList<>();
        JsonNode rows=value.path("omissionCategories");
        if(rows.isArray())for(JsonNode row:rows) {
            String category=row.path("category").asText("");long count=row.path("count").asLong(-1L);
            if(count>0L&&Set.of("unsafe_path","unsafe_entry","incomplete_load_report","recovery_checkpoint","reserved_manifest","unsupported_type","duplicate_path","entry_limit","oversized","rejected_text","rejected_xlsx","reason_unavailable").contains(category))
                omissions.add(new JobArtifactOverview.OmissionCategory(count,category));
        }
        boolean reportOmitted=omissions.stream().anyMatch(omission->"incomplete_load_report".equals(omission.category()));
        String availability=report!=null?"READY":reportOmitted?"OMITTED":"NOT_PRESENT";
        return new JobArtifactOverview(state,true,availability,report,nodeInt(value,"approvedArtifactCount"),
                nodeInt(value,"approvedReportCount"),omitted,complete,List.copyOf(omissions),true);
    }
    private Path loadReportV2Root(String id) { return config.dataDir.resolve("jobs").resolve(id).resolve("load-report-publications").resolve("v2"); }
    private Path loadReportV2CurrentPath(String id) { return loadReportV2Root(id).resolve("current.json"); }
    private Map<String,Object> readLoadReportV2Pointer(String id) {
        Path pointer=loadReportV2CurrentPath(id);
        try {
            if(!Files.exists(pointer,java.nio.file.LinkOption.NOFOLLOW_LINKS))return Map.of();
            if(Files.isSymbolicLink(pointer)||!Files.isRegularFile(pointer,java.nio.file.LinkOption.NOFOLLOW_LINKS)||Files.size(pointer)>32768L)
                throw new IllegalArgumentException();
            JsonNode value=JSON.readTree(pointer.toFile());
            if(value==null||!"att-load-report-publication/v2".equals(value.path("schemaVersion").asText())
                    ||!Set.of("PENDING","BUILDING","READY","FAILED").contains(value.path("state").asText()))throw new IllegalArgumentException();
            return JSON.convertValue(value,Map.class);
        } catch(Exception invalid) { return Map.of("schemaVersion","att-load-report-publication/v2","state","FAILED","reason","invalid_metadata"); }
    }
    Map<String,Object> loadReportV2Status(String id,String principal,boolean admin) throws Exception {
        Map<String,Object> job=store.get(id);
        if(job==null)throw new NotFoundException();
        requireJobOwner(id,principal);
        if(!"load".equals(job.get("command")))return null;
        authorizeLoadReportV2(id,principal,admin);
        Map<String,Object> pointer=readLoadReportV2Pointer(id);
        Map<String,Object> snapshot=sutMetrics.snapshotForJob(id);
        if(snapshot==null)return reportV2Status("DISABLED",null,null,null,null,null);
        Map<String,Object> collection=sutMetrics.collectionStatus(id);
        if(pointer.isEmpty())return reportV2Status("PENDING",String.valueOf(collection.get("state")),null,null,null,null);
        String state=String.valueOf(pointer.getOrDefault("state","FAILED"));
        if("READY".equals(state)) {
            if(!SutMetricsOfflineReportPublisher.GROUP_METADATA_POLICY.equals(pointer.get("groupMetadataPolicy"))) {
                refreshOldPolicyLoadReportV2(id);
                state="BUILDING";
            } else {
                try {
                    String currentVerdict=SutMetricsOfflineReportPublisher.verdictRecordSha256(id,config.dataDir.resolve("jobs").resolve(id));
                    if(!java.util.Objects.equals(currentVerdict,nullableText(pointer.get("verdictRecordSha256"))))loadVerdictPublished(id);
                } catch(Exception invalidVerdict) {
                    java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).fine("Offline SUT report verdict metadata is unavailable");
                }
            }
        }
        String archiveName=nullableText(pointer.get("archiveName"));
        if("READY".equals(state)) {
            if(archiveName==null||!archiveName.matches("[a-f0-9]{64}\\.zip")
                    ||nullableText(pointer.get("archiveSha256"))==null
                    ||!nullableText(pointer.get("archiveSha256")).matches("[a-f0-9]{64}"))state="FAILED";
            else {
                Path archive=loadReportV2Root(id).resolve("snapshots").resolve(archiveName).normalize();
                if(!archive.startsWith(loadReportV2Root(id).resolve("snapshots").normalize())
                        ||Files.isSymbolicLink(archive)||!Files.isRegularFile(archive,java.nio.file.LinkOption.NOFOLLOW_LINKS))state="FAILED";
            }
        }
        Map<String,Object> result=reportV2Status(state,
                String.valueOf(pointer.getOrDefault("collectionState",collection.get("state"))),
                nullableText(pointer.get("externalEvaluationStatus")),nullableText(pointer.get("performanceVerdict")),
                nullableText(pointer.get("publicationId")),nullableText(pointer.get("updatedAt")));
        if("READY".equals(state))result.put("downloadPath","archive.zip");
        Object lastAttempt=pointer.get("lastAttemptState");if(lastAttempt!=null)result.put("lastAttemptState",lastAttempt);
        return result;
    }
    private static Map<String,Object> reportV2Status(String state,String collectionState,String evaluationState,
                                                     String performanceVerdict,String publicationId,String updatedAt) {
        Map<String,Object> result=new LinkedHashMap<>();result.put("schemaVersion","att-load-report-publication/v2");
        result.put("state",state);if(collectionState!=null)result.put("collectionState",collectionState);
        if(evaluationState!=null)result.put("externalEvaluationStatus",evaluationState);
        if(performanceVerdict!=null)result.put("performanceVerdict",performanceVerdict);
        if(publicationId!=null)result.put("publicationId",publicationId);if(updatedAt!=null)result.put("updatedAt",updatedAt);
        return result;
    }
    private void authorizeLoadReportV2(String id,String principal,boolean admin) throws Exception {
        Map<String,Object> row=store.get(id);
        if(row==null||!"load".equals(row.get("command")))throw new NotFoundException();
        requireJobOwner(id,principal);
        Map<String,Object> snapshot=sutMetrics.snapshotForJob(id);
        if(snapshot!=null)sutMetrics.authorizeSnapshot(snapshot,principal,admin);
    }
    ArtifactRead openLoadReportV2Archive(String id,String principal,boolean admin) throws Exception {
        if(!artifactReadSlots.tryAcquire())throw new ArtifactCapacityException();
        artifactLifecycle.readLock().lock();
        try {
            authorizeLoadReportV2(id,principal,admin);
            if(store.workerQuarantined(id))throw new ArchiveUnavailableException("FAILED");
            Map<String,Object> pointer=readLoadReportV2Pointer(id);
            String archiveName=nullableText(pointer.get("archiveName"));
            String expectedSha256=nullableText(pointer.get("archiveSha256"));
            if("READY".equals(pointer.get("state"))
                    &&!SutMetricsOfflineReportPublisher.GROUP_METADATA_POLICY.equals(pointer.get("groupMetadataPolicy"))) {
                refreshOldPolicyLoadReportV2(id);
                throw new ArchiveUnavailableException("BUILDING");
            }
            if(!"READY".equals(pointer.get("state"))||archiveName==null||!archiveName.matches("[a-f0-9]{64}\\.zip")
                    ||expectedSha256==null||!expectedSha256.matches("[a-f0-9]{64}"))
                throw new ArchiveUnavailableException(String.valueOf(pointer.getOrDefault("state","PENDING")));
            Path archive=loadReportV2Root(id).resolve("snapshots").resolve(archiveName).normalize();
            if(!archive.startsWith(loadReportV2Root(id).resolve("snapshots").normalize())
                    ||Files.isSymbolicLink(archive)||!Files.isRegularFile(archive,java.nio.file.LinkOption.NOFOLLOW_LINKS))
                throw new ArchiveUnavailableException("FAILED");
            ArtifactDownload download;
            try {download=ArtifactDownload.open(archive,expectedSha256);}
            catch(Exception invalid){throw new ArchiveUnavailableException("FAILED");}
            return new ArtifactRead(archive,null,download,false);
        } catch(Exception failure) { artifactLifecycle.readLock().unlock();artifactReadSlots.release();throw failure; }
    }
    /**
     * Issue #351 must call this immediately after atomically publishing a verdict manifest.
     * The bounded recovery cursor also compares unresolved verdict digests to recover missed notifications.
     */
    void loadVerdictPublished(String id) { refreshLoadReportV2(id); }

    void refreshLoadReportV2(String id) {
        if(id==null||!JOB_ID.matcher(id).matches()||closing)return;
        scheduleLoadReportV2(id);
    }

    private void refreshOldPolicyLoadReportV2(String id) {
        synchronized(loadReportV2ScheduleLock) {
            if(pendingLoadReportV2Jobs.contains(id))return;
            scheduleLoadReportV2(id);
        }
    }

    private void sutMetricsManifestPublished(Path manifestPath) {
        try {
            if(manifestPath==null||!"manifest.json".equals(manifestPath.getFileName().toString()))return;
            Path metricsDirectory=manifestPath.getParent();if(metricsDirectory==null||!"sut-metrics".equals(metricsDirectory.getFileName().toString()))return;
            Path jobDirectory=metricsDirectory.getParent();if(jobDirectory==null)return;
            String id=jobDirectory.getFileName().toString();if(!JOB_ID.matcher(id).matches())return;
            if(loadReportV2Writers==null){requestedLoadReportV2Jobs.add(id);return;}
            Map<String,Object> collection=sutMetrics.collectionStatus(id);
            if(Set.of("READY","PARTIAL","UNAVAILABLE","FAILED").contains(String.valueOf(collection.get("state"))))refreshLoadReportV2(id);
        } catch(Exception failed) { java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).fine("SUT report publication was deferred"); }
    }
    private void scheduleLoadReportV2(String id) {
        if(closing)return;
        Map<String,Object> pointer=readLoadReportV2Pointer(id);
        boolean previousAttemptFailed="FAILED".equals(pointer.get("state"))
                ||("READY".equals(pointer.get("state"))&&"FAILED".equals(pointer.get("lastAttemptState")));
        if(previousAttemptFailed&&!retryIsDue(pointer,clock.instant())) {
            synchronized(loadReportV2ScheduleLock) {
                try { store.deferLoadReportPublicationRetry(id); }
                catch(Exception ignored) { }
                requestedLoadReportV2Jobs.remove(id);
            }
            return;
        }
        synchronized(loadReportV2ScheduleLock) {
            try { store.markLoadReportPublicationPending(id); }
            catch(Exception failed) { requestedLoadReportV2Jobs.add(id);return; }
            if(loadReportV2Writers==null){requestedLoadReportV2Jobs.add(id);return;}
            if(!pendingLoadReportV2Jobs.add(id)){requestedLoadReportV2Jobs.add(id);return;}
            requestedLoadReportV2Jobs.remove(id);
        }
        try { loadReportV2Writers.execute(()->publishLoadReportV2(id)); }
        catch(RejectedExecutionException full) {
            synchronized(loadReportV2ScheduleLock) {
                pendingLoadReportV2Jobs.remove(id);requestedLoadReportV2Jobs.add(id);
            }
        }
    }
    private void publishLoadReportV2(String id) {
        artifactLifecycle.readLock().lock();
        boolean publicationFailed=false;
        try {
            Map<String,Object> job=store.get(id);
            if(job==null||!"load".equals(job.get("command"))){store.loadReportRecoveryNeeded(id,false);return;}
            if(!terminal(id)||jobs.containsKey(id))return;
            if(store.workerQuarantined(id)){store.loadReportRecoveryNeeded(id,false);return;}
            Map<String,Object> snapshot=sutMetrics.snapshotForJob(id);
            if(snapshot==null){store.loadReportRecoveryNeeded(id,false);return;}
            Map<String,Object> collection=sutMetrics.collectionStatus(id);
            if(!Set.of("READY","PARTIAL","UNAVAILABLE","FAILED").contains(String.valueOf(collection.get("state")))) {
                store.loadReportRecoveryNeeded(id,false);return;
            }
            Path nativeArchive=artifactArchivePath(id);
            if(!"READY".equals(readArchiveStatus(nativeArchive.resolveSibling("archive-status.json")).path("state").asText())
                    ||!Files.isRegularFile(nativeArchive,java.nio.file.LinkOption.NOFOLLOW_LINKS)||Files.isSymbolicLink(nativeArchive))return;
            Map<String,Object> previous=readLoadReportV2Pointer(id);
            boolean hasPrevious="READY".equals(previous.get("state"))&&previous.get("archiveName") instanceof String;
            Map<String,Object> building=hasPrevious?copyReportV2State(previous,"READY","BUILDING"):reportV2Status(
                    "BUILDING",String.valueOf(collection.get("state")),"PENDING",null,null,clock.instant().toString());
            building.put("retryCount",retryCount(previous));
            writeLoadReportV2Status(id,building);
            Path root=loadReportV2Root(id);
            SutMetricsOfflineReportPublisher.Publication publication=SutMetricsOfflineReportPublisher.publish(
                    id,job,config.dataDir.resolve("jobs").resolve(id),nativeArchive,root,sutMetrics,artifactPublisher,
                    ServerRuntime::validateApprovedArtifactBytes);
            Map<String,Object> pointer=new LinkedHashMap<>();pointer.put("schemaVersion","att-load-report-publication/v2");
            pointer.put("state","READY");pointer.put("publicationId",publication.publicationId());
            pointer.put("archiveName",publication.publicationId()+".zip");pointer.put("archiveSha256",publication.archiveSha256());
            pointer.put("archiveBytes",publication.archiveBytes());pointer.put("manifestSha256",publication.manifestSha256());
            pointer.put("nativeArchiveSha256",publication.nativeArchiveSha256());pointer.put("collectionState",publication.collectionState());
            pointer.put("externalEvaluationStatus",publication.externalEvaluationStatus());
            pointer.put("verdictRecordSha256",publication.verdictRecordSha256());
            pointer.put("groupMetadataPolicy",SutMetricsOfflineReportPublisher.GROUP_METADATA_POLICY);
            pointer.put("retryCount",0);pointer.remove("nextRetryAt");
            if(publication.performanceVerdict()!=null)pointer.put("performanceVerdict",publication.performanceVerdict());
            pointer.put("updatedAt",clock.instant().toString());
            writeLoadReportV2Status(id,pointer);
            store.completeLoadReportPublication(id,unresolvedVerdict(publication.externalEvaluationStatus()));
        } catch(Exception failure) {
            publicationFailed=true;
            try {
                Map<String,Object> prior=readLoadReportV2Pointer(id);
                int retryCount=Math.min(30,retryCount(prior)+1);
                Map<String,Object> failed;
                if("READY".equals(prior.get("state")))failed=copyReportV2State(prior,"READY","FAILED");
                else failed=reportV2Status("FAILED",null,null,null,null,clock.instant().toString());
                failed.put("retryCount",retryCount);
                failed.put("nextRetryAt",clock.instant().plusSeconds(loadReportRetryDelaySeconds(retryCount)).toString());
                writeLoadReportV2Status(id,failed);
            } catch(Exception ignored) { }
            try { store.deferLoadReportPublicationRetry(id); }
            catch(Exception ignored) { }
            java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning(
                    "Offline SUT report publication failed for Job "+id);
        } finally {
            boolean reschedule;
            synchronized(loadReportV2ScheduleLock) {
                pendingLoadReportV2Jobs.remove(id);
                boolean wasRequested=requestedLoadReportV2Jobs.remove(id);
                reschedule=wasRequested&&!publicationFailed;
                if(reschedule)try { store.markLoadReportPublicationPending(id); } catch(Exception ignored) { }
            }
            artifactLifecycle.readLock().unlock();
            pruneLoadReportV2Snapshots(id);
            if(reschedule)scheduleLoadReportV2(id);
            for(String requested:List.copyOf(requestedLoadReportV2Jobs))scheduleLoadReportV2(requested);
        }
    }
    private static Map<String,Object> copyReportV2State(Map<String,Object> previous,String state,String lastAttemptState) {
        Map<String,Object> value=new LinkedHashMap<>(previous);value.put("state",state);
        value.put("lastAttemptState",lastAttemptState);value.put("lastAttemptAt",Instant.now().toString());return value;
    }
    private void writeLoadReportV2Status(String id,Map<String,Object> value) throws Exception {
        Path target=loadReportV2CurrentPath(id);Files.createDirectories(target.getParent());
        Path temporary=Files.createTempFile(target.getParent(),".report-v2-status-",".tmp");
        try {
            byte[] bytes=JSON.writeValueAsBytes(value);if(bytes.length>32768)throw new IllegalArgumentException("Offline report pointer exceeds its size limit.");
            Files.write(temporary,bytes);
            try(var channel=java.nio.channels.FileChannel.open(temporary,java.nio.file.StandardOpenOption.WRITE)){channel.force(true);}
            Files.move(temporary,target,java.nio.file.StandardCopyOption.ATOMIC_MOVE,java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } finally {Files.deleteIfExists(temporary);}
    }
    synchronized int recoverLoadReportV2() throws Exception {
        if(closing)return 0;
        List<String> ids=store.loadReportRecoveryJobIds(loadReportRecoveryCursor,64);
        if(ids.isEmpty()){loadReportRecoveryCursor="";return 0;}
        Instant now=clock.instant();
        for(String id:ids) {
            loadReportRecoveryCursor=id;
            Map<String,Object> pointer=Map.of();
            try {
                pointer=readLoadReportV2Pointer(id);
                String state=String.valueOf(pointer.getOrDefault("state","PENDING"));
                if("READY".equals(state)) {
                    if(!SutMetricsOfflineReportPublisher.GROUP_METADATA_POLICY.equals(pointer.get("groupMetadataPolicy"))) {
                        refreshOldPolicyLoadReportV2(id);
                        continue;
                    }
                    String currentDigest=SutMetricsOfflineReportPublisher.verdictRecordSha256(id,config.dataDir.resolve("jobs").resolve(id));
                    String publishedDigest=nullableText(pointer.get("verdictRecordSha256"));
                    if(!java.util.Objects.equals(currentDigest,publishedDigest)) { refreshLoadReportV2(id); continue; }
                    if("FAILED".equals(pointer.get("lastAttemptState"))) {
                        if(retryIsDue(pointer,now))scheduleLoadReportV2(id);
                        else store.deferLoadReportPublicationRetry(id);
                    } else store.completeLoadReportPublication(id,
                            unresolvedVerdict(String.valueOf(pointer.getOrDefault("externalEvaluationStatus","NOT_PROVIDED"))));
                } else if(!retryIsDue(pointer,now)) {
                    store.deferLoadReportPublicationRetry(id);
                    continue;
                } else scheduleLoadReportV2(id);
            } catch(Exception ignored) {
                if(retryIsDue(pointer,now))scheduleLoadReportV2(id);
                else store.deferLoadReportPublicationRetry(id);
            }
        }
        return ids.size();
    }
    private void recoverLoadReportV2Safely() {
        try { recoverLoadReportV2(); }
        catch(Exception failed) { java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).fine("Offline SUT report recovery cursor will retry"); }
    }
    private static boolean unresolvedVerdict(String state) {
        return Set.of("NOT_PROVIDED","PENDING","EVALUATING").contains(state);
    }
    private static int retryCount(Map<String,Object> pointer) {
        Object value=pointer.get("retryCount");
        return value instanceof Number number?Math.max(0,Math.min(30,number.intValue())):0;
    }
    private static long loadReportRetryDelaySeconds(int retryCount) {
        int exponent=Math.max(0,Math.min(10,retryCount-1));
        return Math.min(3600L,5L*(1L<<exponent));
    }
    private static boolean retryIsDue(Map<String,Object> pointer,Instant now) {
        String next=nullableText(pointer.get("nextRetryAt"));
        if(next==null)return true;
        try{return !Instant.parse(next).isAfter(now);}catch(RuntimeException invalid){return true;}
    }
    private void pruneLoadReportV2Snapshots(String id) {
        if(!artifactLifecycle.writeLock().tryLock())return;
        try {
            Path root=loadReportV2Root(id),snapshots=root.resolve("snapshots");
            if(!Files.isDirectory(snapshots,java.nio.file.LinkOption.NOFOLLOW_LINKS)||Files.isSymbolicLink(snapshots))return;
            String current=nullableText(readLoadReportV2Pointer(id).get("archiveName"));
            List<Path> archives;
            try(var entries=Files.newDirectoryStream(snapshots,"*.zip")) {
                archives=new ArrayList<>();for(Path entry:entries)
                    if(!Files.isSymbolicLink(entry)&&Files.isRegularFile(entry,java.nio.file.LinkOption.NOFOLLOW_LINKS))archives.add(entry);
            }
            archives.sort((left,right)->{
                try {return Files.getLastModifiedTime(right).compareTo(Files.getLastModifiedTime(left));}
                catch(Exception ignored){return left.getFileName().toString().compareTo(right.getFileName().toString());}
            });
            Set<Path> keep=new java.util.HashSet<>();
            if(current!=null&&current.matches("[a-f0-9]{64}\\.zip"))keep.add(snapshots.resolve(current).normalize());
            for(Path archive:archives)if(keep.size()<2)keep.add(archive);
            for(Path archive:archives)if(!keep.contains(archive))try{Files.deleteIfExists(archive);}catch(Exception ignored){}
        } catch(Exception ignored) { }
        finally {artifactLifecycle.writeLock().unlock();}
    }
    Map<String,Object> artifactIndex(String id,int offset,int limit) throws Exception {
        return artifactIndex(id,offset,limit,null);
    }
    Map<String,Object> artifactIndex(String id,int offset,int limit,String requester) throws Exception {
        if(offset<0||offset>1_000_000||limit<1||limit>100)throw new IllegalArgumentException("Artifact listing pagination is invalid");
        if(!artifactReadSlots.tryAcquire())throw new ArtifactCapacityException();
        artifactLifecycle.readLock().lock();
        artifactPublicationLock.readLock().lock();
        try {
            Map<String,Object> storedJob=store.get(id);if(storedJob==null)throw new NotFoundException();
            String expectedNativeRunId=trustedArtifactRunId(id,storedJob);
            Path archive=artifactArchivePath(id),statusFile=archive.resolveSibling("archive-status.json");
            Map<String,Object> out=new LinkedHashMap<>();
            JsonNode publication=readArchiveStatus(statusFile);
            String state=publication.path("state").asText("FAILED");
            out.put("reason",publication.path("reason").asText(""));
            if(publication.path("diagnostic").isObject())out.put("diagnostic",JSON.convertValue(publication.path("diagnostic"),Map.class));
            boolean quarantined=store.workerQuarantined(id);
            if(quarantined){state="FAILED";out.put("reason","worker_unverified");}
            if(Files.isRegularFile(archive)&&"READY".equals(state)) {
                try {
                    Map<String,Object> data=ArtifactArchive.verify(archive,false,expectedNativeRunId);
                    long archiveSize=Files.size(archive);
                    List<?> all=(List<?>)data.get("entries");
                    boolean sourceWorkbookAllowed=requester==null||canReadNativeSourceWorkbook(storedJob,requester);
                    if(!sourceWorkbookAllowed)all=all.stream().filter(item->!(item instanceof Map<?,?> row)
                            ||!(row.get("path") instanceof String entryPath)
                            ||!isNativeSourceWorkbookEntry(entryPath,expectedNativeRunId)).toList();
                    int start=Math.min(offset,all.size()),end=Math.min(all.size(),start+limit);
                    out.put("items",all.subList(start,end));out.put("nextOffset",end<all.size()?end:null);
                    out.put("primaryReports",all.stream().filter(item->item instanceof Map<?,?> row&&Boolean.TRUE.equals(row.get("report"))).toList());
                    Map<String,Map<String,Object>> categories=new LinkedHashMap<>();
                    long itemBytes=0L;
                    for(Object item:all)if(item instanceof Map<?,?> row) {
                        String path=String.valueOf(row.get("path"));
                        long size=row.get("size") instanceof Number number?Math.max(0L,number.longValue()):0L;
                        itemBytes=size>Long.MAX_VALUE-itemBytes?Long.MAX_VALUE:itemBytes+size;
                        String category=artifactCategory(path);
                        Map<String,Object> tally=categories.computeIfAbsent(category,key->{Map<String,Object> value=new LinkedHashMap<>();value.put("count",0L);value.put("bytes",0L);return value;});
                        tally.put("count",((Number)tally.get("count")).longValue()+1L);
                        long current=((Number)tally.get("bytes")).longValue();tally.put("bytes",size>Long.MAX_VALUE-current?Long.MAX_VALUE:current+size);
                    }
                    out.put("categorySummary",categories);out.put("archiveItemsCount",all.size());out.put("archiveItemsBytes",itemBytes);
                    out.put("archiveStatus","READY");out.put("omissions",data.get("omissions"));out.put("complete",data.get("complete"));
                    if(data.get("diagnostics") instanceof List<?> notices&&!notices.isEmpty())out.put("omissionDiagnostics",notices);
                    out.put("archiveSizeBytes",archiveSize);
                } catch(Exception corrupt) { state="FAILED"; }
            }
            if(!out.containsKey("archiveStatus")) {
                out.put("items",List.of());out.put("nextOffset",null);out.put("primaryReports",List.of());out.put("archiveStatus",state);
            }
            out.put("retryable",!quarantined&&"FAILED".equals(out.get("archiveStatus"))&&Files.isDirectory(outputDirectoryForJob(id)));
            out.put("archiveMetrics",store.archiveMetrics(id));
            out.put("downloadPath","archive.zip");return out;
        } finally {artifactPublicationLock.readLock().unlock();artifactLifecycle.readLock().unlock();artifactReadSlots.release();}
    }

    private static String artifactCategory(String path) {
        String lower=path.toLowerCase(java.util.Locale.ROOT);
        if(lower.contains("/checkpoints/")||lower.startsWith("checkpoints/"))return "recoveryCheckpoints";
        String leaf=lower.substring(lower.lastIndexOf('/')+1);
        if(lower.contains("/details/")||lower.contains("/timeseries/")||leaf.startsWith("series-")||leaf.contains("metric"))return "metricsTimeSeries";
        if(leaf.contains("summary")||leaf.contains("manifest")||lower.endsWith("/report/index.html"))return "summaryManifests";
        if(lower.contains("/evidence/")||lower.contains("/samples/")||lower.contains("/events/")
                ||lower.contains("/failures/")||lower.contains("/iterations/")||lower.contains("/executions/")
                ||leaf.contains("iteration"))return "executionEvidence";
        return "other";
    }

    byte[] archiveEntry(String id,String requested) throws Exception {
        return archiveEntry(id,requested,null);
    }
    byte[] archiveEntry(String id,String requested,String requester) throws Exception {
        if(!ArtifactArchive.safePath(requested)||ArtifactArchive.MANIFEST.equalsIgnoreCase(requested))throw new IllegalArgumentException("Invalid archive entry path");
        artifactLifecycle.readLock().lock();
        artifactPublicationLock.readLock().lock();
        try {
            if(requester!=null) {
                Map<String,Object> storedJob=store.get(id);if(storedJob==null)throw new NotFoundException();
                String expectedNativeRunId=trustedArtifactRunId(id,storedJob);
                if(isNativeSourceWorkbookEntry(requested,expectedNativeRunId)
                        &&!canReadNativeSourceWorkbook(storedJob,requester))
                    throw new PrivateSourceArtifactDeniedException();
            }
            try(ArtifactRead read=openArtifactArchive(id,false)) { return read.verified.read(requested); }
            catch(java.io.FileNotFoundException missing){throw new NotFoundException();}
        } finally {
            artifactPublicationLock.readLock().unlock();artifactLifecycle.readLock().unlock();
        }
    }
    private static boolean isNativeSourceWorkbookEntry(String relative,String expectedRunId) {
        return ArtifactArchive.NATIVE_SOURCE_WORKBOOK_XLSX.equals(relative)
                ||expectedRunId!=null&&(expectedRunId+"/"+ArtifactArchive.NATIVE_SOURCE_WORKBOOK_XLSX).equals(relative);
    }
    private static boolean archiveContainsNativeSourceWorkbook(Path archive,String expectedRunId) {
        if(expectedRunId==null)return false;
        try {
            Map<String,Object> verified=ArtifactArchive.verify(archive,false,expectedRunId);
            Object entries=verified.get("entries");
            if(entries instanceof List<?> rows)for(Object value:rows)
                if(value instanceof Map<?,?> row&&isNativeSourceWorkbookEntry(String.valueOf(row.get("path")),expectedRunId))return true;
            return false;
        } catch(Exception invalid) {
            throw new ArchiveUnavailableException("FAILED");
        }
    }
    final class ArtifactRead implements AutoCloseable {
        final Path path;
        final ArtifactArchive.VerifiedRead verified;
        final ArtifactDownload download;
        final boolean publicationReadLockHeld;
        private final AtomicBoolean closed=new AtomicBoolean();
        ArtifactRead(Path path,ArtifactArchive.VerifiedRead verified,ArtifactDownload download,boolean publicationReadLockHeld){
            this.path=path;this.verified=verified;this.download=download;this.publicationReadLockHeld=publicationReadLockHeld;
        }
        long length(){return download.length;}
        void writeTo(java.io.OutputStream output) throws java.io.IOException {download.writeTo(output);}
        @Override public void close() throws java.io.IOException {
            if(!closed.compareAndSet(false,true))return;
            try {if(download!=null)download.close();else verified.close();}
            finally {
                try {if(publicationReadLockHeld)artifactPublicationLock.readLock().unlock();}
                finally {artifactLifecycle.readLock().unlock();artifactReadSlots.release();}
            }
        }
    }
    ArtifactRead openArtifactArchive(String id,boolean digests) throws Exception {
        return openArtifactArchive(id,digests,null);
    }
    ArtifactRead openArtifactArchive(String id,boolean digests,String requester) throws Exception {
        if(!artifactReadSlots.tryAcquire())throw new ArtifactCapacityException();
        artifactLifecycle.readLock().lock();
        artifactPublicationLock.readLock().lock();
        try {
            Map<String,Object> storedJob=store.get(id);if(storedJob==null)throw new NotFoundException();
            String expectedNativeRunId=trustedArtifactRunId(id,storedJob);
            if(store.workerQuarantined(id))throw new ArchiveUnavailableException("FAILED");
            Path archive=artifactArchivePath(id),status=archive.resolveSibling("archive-status.json");
            String archiveState=readArchiveStatus(status).path("state").asText("FAILED");
            if(!"READY".equals(archiveState))throw new ArchiveUnavailableException(archiveState);
            if(requester!=null&&digests&&archiveContainsNativeSourceWorkbook(archive,expectedNativeRunId)
                    &&!canReadNativeSourceWorkbook(storedJob,requester))
                throw new PrivateSourceArtifactDeniedException();
            ArtifactArchive.VerifiedRead verified=null;ArtifactDownload download=null;
            try { if(digests)download=ArtifactDownload.open(archive,null,expectedNativeRunId);else verified=ArtifactArchive.openVerified(archive,false,expectedNativeRunId); }
            catch(Exception invalid){throw new ArchiveUnavailableException("FAILED");}
            return new ArtifactRead(archive,verified,download,true);
        } catch(Exception failure){artifactPublicationLock.readLock().unlock();artifactLifecycle.readLock().unlock();artifactReadSlots.release();throw failure;}
    }
    private void archiveStatus(String id,String state,String reason) throws Exception { archiveStatus(id,state,reason,null); }
    private void archiveStatus(String id,String state,String reason,Map<String,Object> diagnostic) throws Exception {
        archiveStatus(id,state,reason,diagnostic,null);
    }
    private void archiveStatus(String id,String state,String reason,Map<String,Object> diagnostic,Map<String,Object> overview) throws Exception {
        Path target=artifactArchivePath(id).resolveSibling("archive-status.json");
        Files.createDirectories(target.getParent());
        Path temporary=Files.createTempFile(target.getParent(),".archive-status-",".tmp");
        try {
            Map<String,Object> value=new LinkedHashMap<>();value.put("state",state);value.put("reason",reason);value.put("manifestVersion",1);
            if(diagnostic!=null)value.put("diagnostic",diagnostic);
            if(overview!=null){value.put("overviewVersion",1);value.put("overview",overview);}
            Files.write(temporary,JSON.writeValueAsBytes(value));
            try(var channel=java.nio.channels.FileChannel.open(temporary,java.nio.file.StandardOpenOption.WRITE)){channel.force(true);}
            Files.move(temporary,target,java.nio.file.StandardCopyOption.ATOMIC_MOVE,java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temporary); }
    }
    private static JsonNode readArchiveStatus(Path status) {
        try {
            if(!Files.isRegularFile(status))return JSON.valueToTree(Map.of("state","PENDING"));
            if(Files.size(status)>4096)throw new IllegalArgumentException();
            JsonNode value=JSON.readTree(status.toFile());
            if(value==null||!Set.of("PENDING","ARCHIVING","READY","FAILED").contains(value.path("state").asText()))throw new IllegalArgumentException();
            return value;
        } catch(Exception invalid){return JSON.valueToTree(Map.of("state","FAILED","reason","invalid_metadata"));}
    }
    void retryArtifactArchive(String id) throws Exception {
        if(!terminal(id))throw new IllegalArgumentException("Artifacts can be published after the Job has ended");
        if(store.workerQuarantined(id))throw new IllegalArgumentException("Artifacts require independent recovery after Worker quarantine");
        if(!Files.isDirectory(outputDirectoryForJob(id)))throw new IllegalArgumentException("Private source output is unavailable for retry");
        archiveRetries.incrementAndGet();
        store.artifactRecoveryNeeded(id,true);
        requestedArtifactRetries.add(id);
        scheduleArtifactArchive(id);
    }
    private String trustedArtifactRunId(String id,Map<String,Object> storedJob) throws Exception {
        if(!"run".equals(storedJob.get("command")))return null;
        try {
            Map<String,String> retained=store.executionSpec(id);
            if(retained==null||retained.get("spec")==null)return null;
            JsonNode definition=JobExecutionSpec.parse(retained.get("spec")).definition();
            String targetType=definition.path("target").path("type").asText();
            if(!Set.of("nativeCase","nativeSuite").contains(targetType))return null;
            Object rawResult=storedJob.get("resultJson");
            if(!(rawResult instanceof String resultJson)||resultJson.length()>2*1024*1024)return null;
            JsonNode result=JSON.readTree(resultJson);
            String runId=result.path("executionId").asText(null);
            if(runId==null)return null;
            String validated=att.core.IdentifierValidator.runId(runId);
            JsonNode requested=definition.path("options").path("runId");
            if(requested.isTextual()&&!validated.equals(requested.asText()))return null;
            return validated;
        } catch(Exception invalidOrUnavailable) { return null; }
    }
    void scheduleArtifactArchive(String id) {
        if(closing||!pendingArtifactJobs.add(id))return;
        requestedArtifactRetries.remove(id);
        final long queuedAt=System.nanoTime();
        try { artifactWriters.execute(() -> {
            artifactLifecycle.readLock().lock();
            artifactPublicationLock.writeLock().lock();
            Path output=outputDirectoryForJob(id), archive=artifactArchivePath(id);
            ArtifactMetricsRecorder metrics=null;
            try {
                Map<String,Object> storedJob=store.get(id);
                if(storedJob==null||!terminal(id))return;
                Map<String,Object> privateSourceIdentity=store.privateJobSourceIdentity(id);
                String expectedNativeRunId=trustedArtifactRunId(id,storedJob);
                if(jobs.containsKey(id))return;
                var previous=store.archiveMetrics(id);
                metrics=new ArtifactMetricsRecorder(queuedAt,previous==null?1:Math.min(Long.MAX_VALUE-1,previous.attempts)+1);
                metrics.phase("worker_fence");
                ArtifactMetricsRecorder.CURRENT.set(metrics);
                store.archiveMetrics(id,metrics.value);
                store.artifactRecoveryNeeded(id,true);
                if(store.workerQuarantined(id)) {
                    metrics.fail("worker_unverified");
                    finishArtifactFailure(id,"worker_unverified","FAILED_IO");
                    return;
                }
                if(store.workerMayBeAlive(id)) {
                    metrics.fail("worker_active");
                    finishArtifactFailure(id,"worker_active","FAILED_IO");
                    return;
                }
                if(Files.isRegularFile(archive)) {
                    metrics.phase("verification_fsync");
                    try { ArtifactArchive.verify(archive,true,expectedNativeRunId); }
                    catch(Exception corrupt) {
                        // Verification failures are publication I/O, not artifact policy limits.
                        // Re-wrapping avoids IllegalArgumentException being audited as REJECTED_POLICY
                        // when the private source is already gone and the archive cannot be rebuilt.
                        if(!Files.isDirectory(output))
                            throw new java.io.IOException("Artifact archive is unreadable and private source is unavailable",corrupt);
                        Files.delete(archive);
                    }
                }
                if(!Files.isRegularFile(archive)) {
                    metrics.phase("publication");
                    archiveStatus(id,"ARCHIVING","");
                    if(!Files.isDirectory(output))throw new java.io.IOException("Worker output is unavailable");
                    cleanupArtifactStaging(archive.getParent());
                    // Preserve exact Engine/Worker report bytes. Source-workbook reports are tied to
                    // trusted manual Job identity; online Package editor configuration has been retired.
                    boolean allowNativeSourceWorkbook=expectedNativeRunId!=null
                            &&canPublishNativeSourceWorkbook(storedJob);
                    artifactPublisher.publish(output,archive,ServerRuntime::validateApprovedArtifactBytes,
                            expectedNativeRunId,allowNativeSourceWorkbook);
                }
                metrics.phase("publication");
                Map<String,Object> overview=ArtifactArchive.overviewSummary(archive,expectedNativeRunId);
                archiveStatus(id,"READY","",null,overview);
                metrics.value.zipBytes=Files.size(archive);
                metrics.value.outcome="READY";
                metrics.phase("cleanup");
                try {
                    reclaimPublishedJobOwnedSource(id,privateSourceIdentity);
                    deleteTree(output);cleanupArtifactStaging(archive.getParent());
                    store.artifactRecoveryNeeded(id,false);
                }
                catch(Exception cleanupFailure){metrics.fail("cleanup_failed");metrics.value.outcome="CLEANUP_PENDING";java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning("Artifact cleanup will be retried for Job "+id);}
                try {store.audit("SYSTEM","ARTIFACT_PUBLICATION",id,null,"READY");}
                catch(Exception auditFailure){java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning("Unable to audit artifact publication for Job "+id);}
                scheduleLoadReportV2(id);
            } catch(Exception failure) {
                boolean policy=failure instanceof IllegalArgumentException;
                if(metrics!=null&&metrics.value.failurePhase==null)metrics.fail(policy?"policy_limit":"publication_failed");
                // Persist FAILED metrics before status/audit side effects so callers that observe a
                // projected FAILED index (corrupt READY zip) are not left reading a stale READY/RUNNING
                // outcome if later persistence is delayed or interrupted.
                if(metrics!=null) {
                    try {store.archiveMetrics(id,metrics.value);}
                    catch(Exception unavailable){java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning("Unable to persist artifact metrics for Job "+id);}
                }
                finishArtifactFailure(id,policy?"policy_limit":"publication_failed",policy?"REJECTED_POLICY":"FAILED_IO",failure);
                java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning("Artifact publication failed for Job "+id);
            } finally {
                ArtifactMetricsRecorder.CURRENT.remove();
                if(metrics!=null) {
                    metrics.finish();
                    try {store.archiveMetrics(id,metrics.value);}
                    catch(Exception unavailable){java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning("Unable to persist artifact metrics for Job "+id);}
                }
                pendingArtifactJobs.remove(id);
                // Transfer an accepted retry before releasing the retention
                // fence, so expiry cannot delete its source between writers.
                try {if(requestedArtifactRetries.remove(id))scheduleArtifactArchive(id);}
                finally {artifactPublicationLock.writeLock().unlock();artifactLifecycle.readLock().unlock();}
            }
        }); } catch(RejectedExecutionException full) {
            pendingArtifactJobs.remove(id);
            // Recovery retries when writer capacity becomes available; a retry cannot replace a READY state.
            // Unrecoverable corrupt archives still need FAILED metrics when the queue rejects the writer.
            recordUnrecoverableArchiveFailure(id,queuedAt);
        }
    }
    private void reclaimPublishedJobOwnedSource(String jobId,Map<String,Object> storedJob) throws IOException {
        if(storedJob==null||!"job-owned-v4".equals(storedJob.get("sourceFormat")))return;
        Object rawDigest=storedJob.get("sourceInventoryDigest");
        if(!(rawDigest instanceof String digest)||!digest.matches("[a-f0-9]{64}"))
            throw new IOException("Stored Job-owned source identity is unavailable for cleanup");
        Path jobs=config.dataDir.resolve("jobs").toAbsolutePath().normalize();
        Path source=jobs.resolve(jobId).resolve("source");
        if(!Files.exists(source,java.nio.file.LinkOption.NOFOLLOW_LINKS))return;
        if(!JobOwnedSourceBinding.matchesDigest(jobs,jobId,digest))
            throw new IOException("Published Job-owned source no longer matches its accepted identity");
        if(!JobDirectoryUsage.deleteJobDirectory(source))
            throw new IOException("Published Job-owned source could not be reclaimed safely");
    }

    /** When a published archive is unreadable and private source is gone, record FAILED without a writer slot. */
    private void recordUnrecoverableArchiveFailure(String id,long queuedAt) {
        try {
            if(store.get(id)==null||!terminal(id)||jobs.containsKey(id))return;
            Path output=outputDirectoryForJob(id),archive=artifactArchivePath(id);
            if(!Files.isRegularFile(archive)||Files.isDirectory(output))return;
            try {ArtifactArchive.verify(archive,false);return;}
            catch(Exception corrupt) {
                if(!pendingArtifactJobs.add(id))return;
                try {
                    var previous=store.archiveMetrics(id);
                    ArtifactMetricsRecorder metrics=new ArtifactMetricsRecorder(queuedAt,previous==null?1:Math.min(Long.MAX_VALUE-1,previous.attempts)+1);
                    metrics.phase("verification_fsync");
                    metrics.fail("publication_failed");
                    metrics.finish();
                    store.archiveMetrics(id,metrics.value);
                    finishArtifactFailure(id,"publication_failed","FAILED_IO",corrupt);
                } finally {
                    pendingArtifactJobs.remove(id);
                }
            }
        } catch(Exception ignored) { }
    }
    private void finishArtifactFailure(String id,String reason,String auditOutcome) {
        finishArtifactFailure(id,reason,auditOutcome,null);
    }
    private void finishArtifactFailure(String id,String reason,String auditOutcome,Exception failure) {
        archiveFailures.incrementAndGet();
        Map<String,Object> diagnostic=null;
        if(failure instanceof ArtifactArchive.LimitFailure){
            ArtifactArchive.LimitFailure limited=(ArtifactArchive.LimitFailure)failure;
            diagnostic=att.server.api.LimitDiagnostic.create("ATT-ARCHIVE-LIMIT-EXCEEDED","Artifact archive exceeded a configured publication limit",
                    limited.limitName,limited.limit,limited.observed,"server.artifactPublication",att.server.api.LimitOutcome.ARCHIVE_FAILED,
                    "publication","Reduce eligible artifact entry count or size and retry archive publication.","archive.zip");
        }else if("policy_limit".equals(reason)){
            diagnostic=att.server.api.LimitDiagnostic.create("ATT-ARCHIVE-POLICY-LIMIT","Artifact archive could not be published within its safe policy",
                    "artifact.archivePolicy",null,null,"server.artifactPublication",att.server.api.LimitOutcome.ARCHIVE_FAILED,
                    "publication","Reduce eligible artifact entry count or size and retry archive publication.","archive.zip");
        }
        try {archiveStatus(id,"FAILED",reason,diagnostic);}catch(Exception ignored){}
        try {store.artifactRecoveryNeeded(id,false);}catch(Exception ignored){}
        try {store.audit("SYSTEM","ARTIFACT_PUBLICATION",id,null,auditOutcome);}catch(Exception ignored){}
    }
    private static void cleanupArtifactStaging(Path jobDirectory) throws Exception {
        try(var files=Files.list(jobDirectory)) {
            for(Path file:files.filter(p->{String name=p.getFileName().toString();return name.startsWith(".artifact-export-")||name.startsWith(".artifact-")&&name.endsWith(".zip.tmp")||name.startsWith(".archive-status-")&&name.endsWith(".tmp");}).toList())deleteTree(file);
        }
    }
    synchronized int recoverArtifactArchives() throws Exception {
        List<String> ids=store.artifactRecoveryJobIds(artifactRecoveryCursor,64);
        if(ids.isEmpty()){artifactRecoveryCursor="";return 0;}
        for(String id:ids){artifactRecoveryCursor=id;scheduleArtifactArchive(id);}
        return ids.size();
    }
    private void recoverArtifactArchivesSafely() {
        try {recoverArtifactArchives();}
        catch(Exception failure){java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning("Unable to recover pending artifact publications");}
    }
    private volatile String lastManagedCleanupDiagnostic="";
    /**
     * Bounded periodic retry of retained managed-source cleanup (5-minute fixed
     * delay on the artifact-maintenance executor, after archive recovery on the
     * same single thread). Each attempt re-verifies the exact manifest/H2 receipt
     * or terminal evidence; unknown, conflicting, and quarantined candidates are
     * retained and only reported. Diagnostics are de-duplicated by signature so a
     * permanent wedge logs once per state change, not once per cycle.
     */
    int reconcileManagedSourceCleanup() throws Exception {
        if(closing||managedSources==null)return 0;
        java.util.List<ManagedSourcePromotionStore.StartupRecovery> recovered=
                managedSources.reconcileRetainedCleanup(new ManagedSourceStartupOwnership(store),
                        java.util.Set.copyOf(jobs.keySet()));
        StringBuilder signature=new StringBuilder();
        int retained=0,completedHistoryMarkers=0;
        for(ManagedSourcePromotionStore.StartupRecovery entry:recovered) {
            if(entry.state()==ManagedSourcePromotionStore.State.RELEASED)continue;
            retained++;
            signature.append(entry.handle()).append(':')
                    .append(entry.state()==null?"UNKNOWN":entry.state()).append(';');
        }
        // Recover a crash after file deletion but before its H2 completion marker. A RELEASED
        // Job row remains authoritative; cleanup is complete only when both managed paths are absent.
        for(String jobId:store.managedSourceCleanupPendingIds()) {
            try {
                JobStore.TerminalReleaseReceipt receipt=store.terminalRunReleaseReceipt(jobId);
                if(receipt==null) {
                    retained++;signature.append(jobId).append(":RELEASE_RECEIPT_UNAVAILABLE;");
                    continue;
                }
                String handle=receipt.binding().source().handle();
                if(managedSources.cleanupArtifactsAbsent(handle)
                        &&store.markManagedSourceCleanupComplete(jobId,receipt))completedHistoryMarkers++;
                else {
                    retained++;signature.append(handle).append(":CLEANUP_PENDING;");
                }
            } catch(Exception unavailable) {
                retained++;signature.append(jobId).append(":CLEANUP_CHECK_UNKNOWN;");
            }
        }
        String current=signature.toString();
        if(!current.equals(lastManagedCleanupDiagnostic)) {
            lastManagedCleanupDiagnostic=current;
            if(retained>0)java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning(
                    "Managed-source cleanup retained "+retained+" candidate(s) for retry/operator reconciliation: "+current);
            else java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).info(
                    "Managed-source retained cleanup completed; no candidates retained");
        }
        return recovered.size()+completedHistoryMarkers;
    }
    private void reconcileManagedSourceCleanupSafely() {
        try {reconcileManagedSourceCleanup();}
        catch(Exception failure){if(!closing)java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).log(java.util.logging.Level.WARNING,"Managed-source cleanup retry did not finish; candidates retained for the next cycle",failure);}
    }
    Object publicEventData(Object data,Path output,Path packageRoot) throws Exception {
        JsonNode node=JSON.valueToTree(att.server.api.internal.DiagnosticSanitizer.sanitizeValue(data));
        JsonNode sanitized=sanitize(node,output,packageRoot);
        if(sanitized instanceof ObjectNode object && !object.hasNonNull("console")) {
            Map<String,Object> payload=JSON.convertValue(object,Map.class);
            String line=att.console.ExecutionConsoleFormatter.formatPayload(payload,att.console.ExecutionConsoleFormatter.Options.published());
            if(line!=null&&!line.isBlank()) object.put("console",publishConsole(line));
        }
        return sanitized;
    }
    private JsonNode publicJson(String id,String json) throws Exception {
        JsonNode node=JSON.readTree(json);Object safe=att.server.api.internal.DiagnosticSanitizer.sanitizeValue(JSON.convertValue(node,Object.class));node=JSON.valueToTree(safe);Path output=config.dataDir.resolve("jobs").resolve(id).resolve("output").toAbsolutePath().normalize();
        return sanitize(node,output,packageRootForJob(id));
    }
    private JsonNode publicJobResult(String id,String command,String status,int exitCode,String json) throws Exception {
        if(!"load".equals(command))return publicJson(id,json);
        Map<?,?> stored=JSON.readValue(json,Map.class);
        Map<String,Object> compact=att.server.api.LoadTerminalResult.projectOperationResult(stored,status,exitCode);
        JsonNode node=JSON.valueToTree(att.server.api.internal.DiagnosticSanitizer.sanitizeValue(compact));
        Path output=config.dataDir.resolve("jobs").resolve(id).resolve("output").toAbsolutePath().normalize();
        return sanitize(node,output,packageRootForJob(id));
    }
    private static boolean semanticLocation(String field) {
        return Set.of("queue","requestQueue","requestQueues","requestQueueDefault","replyQueue","replyQueueDefault",
                "channel","queueManager","replyQueueManager","remotePath","remoteDirectory","remoteFile","host","hostname","url","baseUrl").contains(field);
    }
    private JsonNode sanitize(JsonNode node,Path output,Path packageRoot) {return sanitize(node,output,packageRoot,"");}
    private JsonNode sanitize(JsonNode node,Path output,Path packageRoot,String field) {
        return sanitize(node,output,packageRoot,field,true);
    }
    private JsonNode sanitize(JsonNode node,Path output,Path packageRoot,String field,boolean protocolReferences) {
        if(node==null)return null;
        if(node.isTextual()) {
            if(protocolReferences && ("$attDebugKeepDefault".equals(field) || semanticLocation(field)))return node;
            String value=node.asText();value=replacePathPrefix(value,output.toString(),"artifact");
            if(packageRoot!=null)value=replacePathPrefix(value,packageRoot.toString(),"package");
            return JSON.getNodeFactory().textNode(semanticLocation(field)?value:att.server.api.internal.DiagnosticSanitizer.redactAbsolutePaths(value,packageRoot));
        }
        if(node.isObject()){
            com.fasterxml.jackson.databind.node.ObjectNode copy=JSON.createObjectNode();
            node.fields().forEachRemaining(e->{
                String key=e.getKey();
                if(!protocolReferences){
                    key=replacePathPrefix(key,output.toString(),"artifact");
                    if(packageRoot!=null)key=replacePathPrefix(key,packageRoot.toString(),"package");
                    key=att.server.api.internal.DiagnosticSanitizer.redactAbsolutePaths(key,packageRoot);
                    if(copy.has(key))throw new IllegalArgumentException("Export field names collide after path projection");
                }
                copy.set(key,sanitize(e.getValue(),output,packageRoot,protocolReferences && semanticLocation(field)?field:e.getKey(),protocolReferences));
            });return copy;
        }
        if(node.isArray()){com.fasterxml.jackson.databind.node.ArrayNode copy=JSON.createArrayNode();for(JsonNode item:node)copy.add(sanitize(item,output,packageRoot,field,protocolReferences));return copy;}
        return node.deepCopy();
    }
    private static String replacePathPrefix(String value,String prefix,String logical){if(value.equals(prefix))return logical+":";String separator=java.io.File.separator;value=value.replace(prefix+separator,logical+":");if("\\".equals(separator))value=value.replace(prefix+"/",logical+":");else value=value.replace(prefix+"\\",logical+":");return value;}
    static String safeMessage(Exception e){String m=att.server.api.internal.DiagnosticSanitizer.redactAbsolutePaths(att.server.api.internal.DiagnosticSanitizer.redactText(e.getMessage()));return m.isEmpty()?"ATT Worker execution failed":m.length()>500?m.substring(0,500):m;}
    JobEvents events(String id) throws Exception {
        Map<String,Object> storedJob=JOB_ID.matcher(id).matches()?store.get(id):null;
        if(storedJob==null)throw new NotFoundException();
        Job active=jobs.get(id);if(active!=null)return active.events;
        Object stripe=terminalEventCacheStripes[Math.floorMod(id.hashCode(),terminalEventCacheStripes.length)];
        synchronized(stripe) {
            synchronized(terminalEventCacheLock) {
                JobEvents cached=terminalEventCache.get(id);
                if(cached!=null)return cached;
            }
            JobEvents loaded=new JobEvents(config.dataDir.resolve("jobs").resolve(id).resolve("events.jsonl"),
                    config.maxEventsPerJob,config.maxEventJournalBytes,config.maxEventJournalMemoryBytes,
                    eventCompactions,eventNotifications,this::recordCompactionFailure);
            if(List.of("PASS","FAIL","ERROR","INVALID","CANCELLED").contains(storedJob.get("status"))) {
                Map<String,Object> recoveredResult=new LinkedHashMap<>();
                recoveredResult.put("jobId",id);
                recoveredResult.put("status",storedJob.get("status"));
                recoveredResult.put("exitCode",storedJob.get("exitCode"));
                Object projectedResult=null;
                if(storedJob.get("resultJson") instanceof String resultJson)
                    try {projectedResult=publicJson(id,resultJson);}catch(Exception invalidStoredResult) { /* keep the durable status and exit code */ }
                recoveredResult.put("result",projectedResult);
                loaded.recoverMissingTerminalResult(recoveredResult);
            }
            long weight=loaded.cacheWeightBytes();
            if(weight<=TERMINAL_EVENT_CACHE_MAX_WEIGHT) {
                synchronized(terminalEventCacheLock) {
                    JobEvents prior=terminalEventCache.put(id,loaded);
                    if(prior!=null)terminalEventCacheWeight-=prior.cacheWeightBytes();
                    terminalEventCacheWeight+=weight;
                    while(terminalEventCache.size()>TERMINAL_EVENT_CACHE_MAX_ENTRIES
                            ||terminalEventCacheWeight>TERMINAL_EVENT_CACHE_MAX_WEIGHT) {
                        Map.Entry<String,JobEvents> eldest=terminalEventCache.entrySet().iterator().next();
                        terminalEventCacheWeight-=eldest.getValue().cacheWeightBytes();
                        terminalEventCache.remove(eldest.getKey());
                    }
                }
            }
            return loaded;
        }
    }

    private Map<String,Object> eventJournalStatistics() {
        long activeBytes=0L,retainedEvents=0L,retainedMemoryBytes=0L,attempts=0L,failures=0L,lastCompactionAgeMs=0L;
        long dispatchFailures=0L,appendBytes=0L,compactionBytes=0L;
        int active=0,degraded=0;
        for(Job job:jobs.values()) {
            Map<String,Object> metrics=job.events.metrics();
            active++;
            activeBytes=saturatedAdd(activeBytes,((Number)metrics.get("journalBytes")).longValue());
            retainedEvents=saturatedAdd(retainedEvents,((Number)metrics.get("retainedEventCount")).longValue());
            retainedMemoryBytes=saturatedAdd(retainedMemoryBytes,((Number)metrics.get("retainedMemoryBytes")).longValue());
            attempts=saturatedAdd(attempts,((Number)metrics.get("compactionAttempts")).longValue());
            failures=saturatedAdd(failures,((Number)metrics.get("compactionFailures")).longValue());
            dispatchFailures=saturatedAdd(dispatchFailures,((Number)metrics.get("listenerDispatchFailures")).longValue());
            appendBytes=saturatedAdd(appendBytes,((Number)metrics.get("appendBytesWritten")).longValue());
            compactionBytes=saturatedAdd(compactionBytes,((Number)metrics.get("compactionBytesWritten")).longValue());
            if(metrics.get("lastCompactionAgeMs") instanceof Number age)
                lastCompactionAgeMs=Math.max(lastCompactionAgeMs,age.longValue());
            if("DEGRADED".equals(metrics.get("journalPersistence")))degraded++;
        }
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("activeJobs",active);result.put("degradedActiveJobs",degraded);
        result.put("activeJournalBytes",activeBytes);result.put("activeRetainedEvents",retainedEvents);
        result.put("activeRetainedMemoryBytes",retainedMemoryBytes);
        result.put("activeMemoryBudgetBytes",active*(long)config.maxEventJournalMemoryBytes);
        result.put("activeMemoryOverBudgetBytes",Math.max(0L,retainedMemoryBytes-active*(long)config.maxEventJournalMemoryBytes));
        result.put("activeCompactionAttempts",attempts);result.put("activeCompactionFailures",failures);
        result.put("compactionFailuresSinceStart",compactionFailuresSinceStart.get());
        result.put("activeListenerDispatchFailures",dispatchFailures);result.put("appendBytesWritten",appendBytes);
        result.put("compactionBytesWritten",compactionBytes);
        result.put("writeAmplification",appendBytes==0L?null:1d+((double)compactionBytes)/appendBytes);
        result.put("oldestActiveCompactionAgeMs",lastCompactionAgeMs);
        result.put("maxJournalBytesPerJob",config.maxEventJournalBytes);
        result.put("memoryBudgetBytesPerJob",config.maxEventJournalMemoryBytes);
        long usable;
        try{usable=Files.getFileStore(config.dataDir).getUsableSpace();}
        catch(Exception unavailable){usable=-1L;}
        result.put("storageUsableBytes",usable);
        result.put("storageHeadroomLow",usable>=0L&&usable<JobEvents.MIN_STORAGE_HEADROOM_BYTES);
        synchronized(terminalEventCacheLock) {
            result.put("cachedTerminalJobs",terminalEventCache.size());
            result.put("cachedTerminalWeightBytes",terminalEventCacheWeight);
        }
        return result;
    }

    void recordCompactionFailure() { compactionFailuresSinceStart.updateAndGet(value->value==Long.MAX_VALUE?value:value+1L); }
    boolean terminal(String id) throws Exception {Job active=jobs.get(id);if(active!=null)return active.terminal();Map<String,Object> row=store.get(id);if(row==null)throw new NotFoundException();return List.of("PASS","FAIL","ERROR","INVALID","CANCELLED").contains(row.get("status"));}
    /** Validate bounded text artifacts without modifying any Engine/Worker-generated byte. */
    static byte[] approvedArtifactBytes(Path file) throws Exception {
        final int limit=16*1024*1024;
        byte[] bytes;
        try(var input=Files.newInputStream(file)){bytes=input.readNBytes(limit+1);}
        validateApprovedArtifactBytes(file,bytes);
        return bytes;
    }
    /** Reject unsafe captured output while leaving accepted bytes owned by ArtifactArchive unchanged. */
    static void validateApprovedArtifactBytes(Path file,byte[] bytes) {
        final int limit=16*1024*1024;
        if(bytes.length>limit)throw new IllegalArgumentException("Artifact exceeds the safe text download limit (16 MiB)");
        String text;
        try {text=java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes)).toString();}
        catch(java.nio.charset.CharacterCodingException invalid){throw new IllegalArgumentException("Binary artifacts cannot be exported");}
        if(text.indexOf(0)>=0)throw new IllegalArgumentException("Binary artifacts cannot be exported");
        // Never alter producer bytes when creating ZIPs. Plain-text evidence is checked for
        // credentials and host-local paths; generated HTML and structured JSON/YAML have their
        // own syntax/presentation rules. Applying free-text path rewriting to structured
        // payloads incorrectly classifies legitimate remotePath values and report scripts.
        String name=file.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        boolean html=name.endsWith(".html")||name.endsWith(".htm");
        boolean structured=name.endsWith(".json")||name.endsWith(".yaml")||name.endsWith(".yml");
        // Structured snapshots are already protected by the typed exportValue check below.
        // Text heuristics are not idempotent on quoted YAML and may discard valid case.yaml.
        if(!html && !structured && !att.server.api.internal.DiagnosticSanitizer.redactText(text).equals(text))
            throw new IllegalArgumentException("Artifact contains unapproved sensitive text");
        if((name.endsWith(".log")||name.endsWith(".txt")||name.endsWith(".md"))
                && !att.server.api.internal.DiagnosticSanitizer.redactAbsolutePaths(text).equals(text))
            throw new IllegalArgumentException("Artifact contains unapproved host-local paths");
        if(name.endsWith(".json") || name.endsWith(".yaml") || name.endsWith(".yml")) {
            try {
                Object source;
                if(name.endsWith(".json")) source=ARTIFACT_JSON.readValue(text,Object.class);
                else {
                    org.yaml.snakeyaml.LoaderOptions options=new org.yaml.snakeyaml.LoaderOptions();
                    options.setAllowDuplicateKeys(false);options.setMaxAliasesForCollections(0);
                    options.setNestingDepthLimit(64);options.setCodePointLimit(limit);
                    source=new org.yaml.snakeyaml.Yaml(new ArtifactYamlConstructor(options)).load(text);
                }
                Object safe=att.security.SecretProtection.exportValue(source);
                if(!java.util.Objects.equals(source,safe))
                    throw new IllegalArgumentException("Artifact contains unapproved sensitive fields");
            } catch(IllegalArgumentException rejected) {throw rejected;}
              catch(Exception invalid) {throw new IllegalArgumentException("Invalid structured artifact cannot be exported");}
        }
    }
    /** Legacy sanitized export projection; retained only for compatibility tests and callers. */
    byte[] publicArtifact(String id, Path file) throws Exception {
        final int limit=16*1024*1024;
        byte[] bytes;
        try(var input=Files.newInputStream(file)){bytes=input.readNBytes(limit+1);}
        if(bytes.length>limit)throw new IllegalArgumentException("Artifact exceeds the safe text download limit (16 MiB)");
        String text;
        try { text=java.nio.charset.StandardCharsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString(); }
        catch(java.nio.charset.CharacterCodingException invalid){throw new IllegalArgumentException("Binary artifacts require trusted filesystem access");}
        if(text.indexOf('\0')>=0)throw new IllegalArgumentException("Binary artifacts require trusted filesystem access");
        String filename=file.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        if(filename.endsWith(".json")||filename.endsWith(".yaml")||filename.endsWith(".yml")) {
            try {
                boolean json=filename.endsWith(".json");
                Object raw;
                if(json)raw=ARTIFACT_JSON.readValue(text,Object.class);
                else {
                    org.yaml.snakeyaml.LoaderOptions options=new org.yaml.snakeyaml.LoaderOptions();
                    options.setAllowDuplicateKeys(false);options.setMaxAliasesForCollections(0);options.setNestingDepthLimit(64);options.setCodePointLimit(limit);
                    raw=new org.yaml.snakeyaml.Yaml(new ArtifactYamlConstructor(options)).load(text);
                }
                JsonNode projected=sanitize(JSON.valueToTree(att.security.SecretProtection.exportValue(raw)),outputDirectoryForJob(id),packageRootForJob(id),"",false);
                if(json)return JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(projected);
                org.yaml.snakeyaml.DumperOptions options=new org.yaml.snakeyaml.DumperOptions();options.setDefaultFlowStyle(org.yaml.snakeyaml.DumperOptions.FlowStyle.BLOCK);
                return new org.yaml.snakeyaml.Yaml(options).dump(ARTIFACT_JSON.convertValue(projected,Object.class)).getBytes(StandardCharsets.UTF_8);
            } catch(Exception invalid){throw new IllegalArgumentException("Structured artifact cannot be safely published");}
        }
        if(filename.endsWith(".html")||filename.endsWith(".htm")) {
            text=redactArtifactHtml(text,outputDirectoryForJob(id).toString(),packageRootForJob(id));
        } else {
            text=att.server.api.internal.DiagnosticSanitizer.redactText(text);
            text=replacePathPrefix(text,outputDirectoryForJob(id).toString(),"artifact");
            text=att.server.api.internal.DiagnosticSanitizer.redactAbsolutePaths(text,packageRootForJob(id));
        }
        return text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }
    private static String redactArtifactHtml(String html,String outputRoot,Path packageRoot) {
        java.util.regex.Pattern pattern=java.util.regex.Pattern.compile("(?is)<script\\b([^>]*)>(.*?)</script\\s*>");
        java.util.regex.Matcher matcher=pattern.matcher(html);StringBuffer masked=new StringBuffer();
        java.util.Map<String,String> executableScripts=new java.util.LinkedHashMap<>();int index=0;
        while(matcher.find()) {
            String attributes=matcher.group(1);
            boolean jsonData=java.util.regex.Pattern.compile("(?i)\\btype\\s*=\\s*['\\\"]?application/json\\b").matcher(attributes).find();
            if(jsonData)continue;
            String token="__ATT_SCRIPT_BLOCK_"+index+"_"+java.util.UUID.randomUUID().toString().replace("-","")+"__";
            executableScripts.put(token,matcher.group());
            matcher.appendReplacement(masked,java.util.regex.Matcher.quoteReplacement(token));index++;
        }
        matcher.appendTail(masked);
        String safe=att.server.api.internal.DiagnosticSanitizer.redactText(masked.toString());
        safe=replacePathPrefix(safe,outputRoot,"artifact");
        safe=att.server.api.internal.DiagnosticSanitizer.redactAbsolutePaths(safe,packageRoot);
        for(java.util.Map.Entry<String,String> entry:executableScripts.entrySet())safe=safe.replace(entry.getKey(),entry.getValue());
        return safe;
    }
    Path artifact(String id,String requested) throws Exception {Map<String,Object> row=store.get(id);if(row==null)throw new NotFoundException();Job j=jobs.get(id);if(j!=null)return artifact(j,requested);Path base=config.dataDir.resolve("jobs").resolve(id).resolve("output").toRealPath();Path relative=Paths.get(requested);if(relative.isAbsolute())throw new IllegalArgumentException("Artifact path must be relative to job output");Path candidate=base.resolve(relative).normalize();if(!candidate.startsWith(base)||!Files.exists(candidate,java.nio.file.LinkOption.NOFOLLOW_LINKS))throw new NotFoundException();Path walk=base;for(Path part:base.relativize(candidate)){walk=walk.resolve(part);if(Files.isSymbolicLink(walk))throw new NotFoundException();}Path real=candidate.toRealPath();if(!real.startsWith(base)||!Files.isRegularFile(real))throw new NotFoundException();return real;}
    void cleanupExpiredJobs() throws Exception {
        Instant cutoff=Instant.now().minus(java.time.Duration.ofDays(config.jobRetentionDays));
        try {reconcileDeletingJobs();}
        catch(Exception failure){java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning("Unable to reconcile deleting ATT Server jobs: "+safeMessage(failure));}
        if(!artifactLifecycle.writeLock().tryLock())return;
        try {
            for(String id:store.expiredJobIds(cutoff))if(!jobs.containsKey(id)&&!pendingArtifactJobs.contains(id)&&!store.workerMayBeAlive(id))try{
                if(store.markDeleting(id,cutoff)){deleteTree(config.dataDir.resolve("jobs").resolve(id));store.deleteJob(id);jobSourceClosures.releaseOwner(JobSourceClosureStore.JOB_OWNER_PREFIX+id);}
            }catch(Exception failure){java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning("Unable to remove expired ATT Server job "+id);}
        } finally {artifactLifecycle.writeLock().unlock();}
    }

    private void cleanupExpiredJobsSafely(){try{cleanupExpiredJobs();}catch(Exception e){java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning("Unable to clean expired ATT Server jobs: "+safeMessage(e));}}
    private static void deleteTree(Path root)throws java.io.IOException {
        if(!JobDirectoryUsage.deleteJobDirectory(root)) throw new java.io.IOException("Refusing to delete a symbolic link");
    }
    void cleanupJobStorage() throws Exception {
        if(!config.jobStorage.enabled) return;
        restoreStorageCursor();
        invalidateStorageCursorIfStale();
        if(!reconcileDeletingJobs()) { publishStorageReport("deferred",null,null,null,null,0,0L,false); return; }
        Path jobsRoot=config.dataDir.resolve("jobs");
        JobDirectoryUsage.Measurement measurement=JobDirectoryUsage.measure(jobsRoot);
        if(!measurement.complete) { publishStorageReport("measurement_failed",null,false,null,null,0,0L,false); return; }
        if(measurement.bytes<=config.jobStorage.maxTotalBytes) {
            storageScanAfterFinished=null; storageScanAfterId=null; storageScanCoveredHead=false;
            publishStorageReport("ok",measurement.bytes,true,0,0,0,0L,false); return;
        }
        if(storageScanAfterFinished==null) storageScanCoveredHead=true;
        Instant cutoff=clock.instant().minus(java.time.Duration.ofHours(config.jobStorage.minRetentionHours));
        long remaining=measurement.bytes;
        int deleted=0, eligible=0, protectedJobs=0, batches=0;
        long reclaimed=0L;
        boolean deferred=false, candidatesExhausted=false, batchLimitReached=false, tailFinished=false;
        String resumeFinished=storageScanAfterFinished, resumeId=storageScanAfterId;
        String afterFinished=resumeFinished, afterId=resumeId;
        boolean wrapped=false;
        while(remaining>config.jobStorage.cleanupTargetBytes && batches<storageCandidateBatchLimit) {
            List<Map<String,Object>> page=store.storageCandidates(afterFinished, afterId);
            if(page.isEmpty()) {
                if(!wrapped && afterFinished!=null) { wrapped=true; afterFinished=null; afterId=null; storageScanCoveredHead=true; continue; }
                candidatesExhausted=true; break;
            }
            batches++;
            int deletedAtStart=deleted;
            for(Map<String,Object> candidate:page) {
                String id=String.valueOf(candidate.get("jobId"));
                afterFinished=String.valueOf(candidate.get("finishedAt")); afterId=id;
                if(remaining<=config.jobStorage.cleanupTargetBytes) break;
                if(storageProtected(candidate, cutoff, id)) { protectedJobs++; continue; }
                eligible++;
                if(!artifactLifecycle.writeLock().tryLock()) { deferred=true; break; }
                try {
                    if(storageProtected(candidate, cutoff, id) || jobs.containsKey(id) || pendingArtifactJobs.contains(id) || store.workerMayBeAlive(id)) { protectedJobs++; eligible--; continue; }
                    Path directory=jobsRoot.resolve(id);
                    if(Files.isSymbolicLink(directory)) { protectedJobs++; eligible--; continue; }
                    Long measured=measurement.jobBytes.get(id);
                    long bytes=measured!=null?measured:JobDirectoryUsage.directoryBytes(directory);
                    if(!store.markDeleting(id, cutoff, bytes<0?null:bytes)) { protectedJobs++; eligible--; continue; }
                    if(bytes<0 || !JobDirectoryUsage.deleteJobDirectory(directory)) { java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning("Job "+id+" was marked for storage deletion and will be reconciled"); continue; }
                    store.deleteJobWithAudit(id,"system:job-retention","JOB_STORAGE_EVICT",deletedOutcome(bytes));
                    jobSourceClosures.releaseOwner(JobSourceClosureStore.JOB_OWNER_PREFIX+id);
                    deleted++; reclaimed=saturatedAdd(reclaimed, Math.max(0L, bytes)); remaining=Math.max(0L, remaining-Math.max(0L, bytes));
                } finally { artifactLifecycle.writeLock().unlock(); }
            }
            if(deferred) break;
            if(deleted==deletedAtStart && page.size()<store.storageCandidatePage) {
                if(!wrapped && resumeFinished!=null) { wrapped=true; afterFinished=null; afterId=null; storageScanCoveredHead=true; continue; }
                candidatesExhausted=true; break;
            }
        }
        if(!deferred && !candidatesExhausted && batches>=storageCandidateBatchLimit && remaining>config.jobStorage.cleanupTargetBytes) {
            tailFinished=store.storageCandidates(afterFinished, afterId).isEmpty();
            if(tailFinished && storageScanCoveredHead) candidatesExhausted=true;
            else batchLimitReached=true;
        }
        if(!deferred && remaining>config.jobStorage.cleanupTargetBytes) {
            OrphanSweep orphans=deleteEligibleOrphans(jobsRoot, measurement, remaining);
            if(orphans.deferred) deferred=true;
            deleted+=orphans.deleted; reclaimed=saturatedAdd(reclaimed, orphans.reclaimed); remaining=orphans.remaining;
        }
        boolean stillOver=!deferred && remaining>config.jobStorage.cleanupTargetBytes;
        if(deferred) { storageScanAfterFinished=resumeFinished; storageScanAfterId=resumeId; }
        else if(stillOver && batchLimitReached && !tailFinished && afterFinished!=null && afterId!=null) { storageScanAfterFinished=afterFinished; storageScanAfterId=afterId; }
        else { storageScanAfterFinished=null; storageScanAfterId=null; storageScanCoveredHead=false; }
        boolean quotaUnmet=stillOver && !batchLimitReached;
        String state=deferred?"deferred":stillOver && batchLimitReached?"partial":quotaUnmet?"quota_unmet":"ok";
        publishStorageReport(state, measurement.complete?remaining:null, measurement.complete, eligible, protectedJobs, deleted, reclaimed, quotaUnmet);
        if(quotaUnmet) store.audit("system:job-retention","JOB_STORAGE_EVICT",null,null,"QUOTA_UNMET");
        else if(stillOver && batchLimitReached) store.audit("system:job-retention","JOB_STORAGE_EVICT",null,null,"SWEEP_PARTIAL");
    }
    private void restoreStorageCursor() {
        if(storageCursorRestored) return;
        storageCursorRestored=true;
        if(storageScanAfterFinished!=null || storageScanAfterId!=null) return;
        try {
            Path status=storageStatusPath();
            if(!Files.isRegularFile(status) || Files.size(status)>65536) return;
            JsonNode node=JSON.readTree(status.toFile());
            if(node==null || !node.isObject()) return;
            String finished=node.path("candidateAfterFinishedAt").asText("");
            String id=node.path("candidateAfterJobId").asText("");
            if(finished.isBlank() || id.isBlank()) return;
            storageScanAfterFinished=finished; storageScanAfterId=id;
            storageScanCoveredHead=node.path("candidateCycleCoveredHead").asBoolean(false);
        } catch(Exception ignored) { }
    }
    private void invalidateStorageCursorIfStale() throws Exception {
        if(storageScanAfterFinished==null && storageScanAfterId==null) return;
        if(storageScanAfterFinished==null || storageScanAfterId==null || storageScanAfterFinished.isBlank() || storageScanAfterId.isBlank()) {
            storageScanAfterFinished=null; storageScanAfterId=null; return;
        }
        Map<String,Object> anchor=store.get(storageScanAfterId);
        if(anchor==null) return;
        Object finished=anchor.get("finishedAt");
        if(!(finished instanceof String text) || !text.equals(storageScanAfterFinished)) { storageScanAfterFinished=null; storageScanAfterId=null; }
    }
    private boolean storageProtected(Map<String,Object> candidate, Instant cutoff, String id) {
        if(Boolean.TRUE.equals(candidate.get("pinned")) || Boolean.TRUE.equals(candidate.get("artifactRecovery")) || Boolean.TRUE.equals(candidate.get("quarantined"))) return true;
        if(jobs.containsKey(id) || pendingArtifactJobs.contains(id)) return true;
        Object finished=candidate.get("finishedAt");
        if(!(finished instanceof String text) || text.compareTo(cutoff.toString())>0) return true;
        return false;
    }
    private OrphanSweep deleteEligibleOrphans(Path jobsRoot, JobDirectoryUsage.Measurement measurement, long remaining) throws Exception {
        OrphanSweep sweep=new OrphanSweep(remaining);
        if(!Files.isDirectory(jobsRoot, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return sweep;
        Instant staleBefore=clock.instant().minus(java.time.Duration.ofMinutes(15));
        try(var children=Files.newDirectoryStream(jobsRoot)) {
            for(Path child:children) {
                if(remaining<=config.jobStorage.cleanupTargetBytes) break;
                Path name=child.getFileName();
                if(name==null || !JOB_ID.matcher(name.toString()).matches()) continue;
                String id=name.toString();
                if(jobs.containsKey(id) || store.jobRowExists(id) || Files.isSymbolicLink(child)) continue;
                var attributes=Files.readAttributes(child, java.nio.file.attribute.BasicFileAttributes.class, java.nio.file.LinkOption.NOFOLLOW_LINKS);
                if(attributes.isSymbolicLink() || attributes.lastModifiedTime().toInstant().isAfter(staleBefore)) continue;
                long bytes=measurement.jobBytes.getOrDefault(id, -1L);
                if(bytes<0) continue;
                if(!artifactLifecycle.writeLock().tryLock()) { sweep.deferred=true; return sweep; }
                try {
                    if(jobs.containsKey(id) || pendingArtifactJobs.contains(id) || store.jobRowExists(id) || store.workerMayBeAlive(id)) continue;
                    if(!JobDirectoryUsage.deleteJobDirectory(child)) continue;
                    sweep.deleted++; sweep.reclaimed=saturatedAdd(sweep.reclaimed, bytes); sweep.remaining=Math.max(0L, sweep.remaining-bytes); remaining=sweep.remaining;
                    store.auditStorageEviction(id, deletedOutcome(bytes));
                } finally { artifactLifecycle.writeLock().unlock(); }
            }
        }
        return sweep;
    }
    boolean reconcileDeletingJobs() throws Exception {
        boolean complete=true;
        for(String id:store.deletingJobIds()) {
            if(jobs.containsKey(id) || pendingArtifactJobs.contains(id)) {complete=false;continue;}
            if(!artifactLifecycle.writeLock().tryLock()) {complete=false;continue;}
            try {
                if(jobs.containsKey(id) || pendingArtifactJobs.contains(id) || store.workerMayBeAlive(id)) {complete=false;continue;}
                Path directory=config.dataDir.resolve("jobs").resolve(id);
                Long recorded=store.retentionBytes(id);
                long bytes=recorded!=null?recorded:JobDirectoryUsage.directoryBytes(directory);
                if(!JobDirectoryUsage.deleteJobDirectory(directory)) {complete=false;continue;}
                String actor=store.deletionActor(id);
                if(actor==null)store.deleteJobWithAudit(id,"system:job-retention","JOB_STORAGE_EVICT",deletedOutcome(bytes));
                else store.deleteJobWithAudit(id,actor,"JOB_DELETE","DELETED_AFTER_RECOVERY");
                jobSourceClosures.releaseOwner(JobSourceClosureStore.JOB_OWNER_PREFIX+id);
            } catch(Exception failure) {
                complete=false;
                java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning("Unable to reconcile deleting ATT Server job "+id+": "+safeMessage(failure));
            } finally { artifactLifecycle.writeLock().unlock(); }
        }
        return complete;
    }
    private void reconcileDeletingJobsSafely(){try{reconcileDeletingJobs();}catch(Exception e){java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning("Unable to reconcile deleting ATT Server jobs: "+safeMessage(e));}}
    private void cleanupJobStorageSafely(){try{cleanupJobStorage();}catch(Exception e){java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning("Unable to apply ATT Server job storage limits: "+safeMessage(e));}}
    private void publishStorageReport(String state,Long totalBytes,Boolean complete,Integer eligible,Integer protectedJobs,int deletedJobs,long reclaimedBytes,boolean quotaUnmet) {
        Map<String,Object> report=storageSnapshot(state,totalBytes,complete,eligible,protectedJobs,clock.instant().toString(),deletedJobs,reclaimedBytes,quotaUnmet);
        jobStorageReport=report;
        try { writeStorageStatus(report); } catch(Exception failure) { java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning("Unable to persist job storage status"); }
    }
    private Map<String,Object> jobStorageSnapshot() {
        if(!config.jobStorage.enabled) return storageSnapshot("disabled",null,null,null,null,null,null,null,false);
        Map<String,Object> current=jobStorageReport;
        if(current!=null) return current;
        Map<String,Object> loaded=readStorageStatus();
        if(loaded!=null) { jobStorageReport=loaded; return loaded; }
        return storageSnapshot("unknown",null,null,null,null,null,null,null,false);
    }
    private Map<String,Object> storageSnapshot(String state,Long totalBytes,Boolean complete,Integer eligible,Integer protectedJobs,String lastSweepAt,Integer deletedJobs,Long reclaimedBytes,boolean quotaUnmet) {
        Map<String,Object> report=new LinkedHashMap<>();
        ServerConfig.JobStorage quota=config.jobStorage;
        report.put("enabled",quota.enabled);
        report.put("maxTotalBytes",quota.enabled?quota.maxTotalBytes:null);
        report.put("cleanupTargetBytes",quota.enabled?quota.cleanupTargetBytes:null);
        report.put("minRetentionHours",quota.minRetentionHours);
        report.put("cleanupIntervalMinutes",quota.cleanupIntervalMinutes);
        report.put("maxSingleJobBytes",null);
        report.put("state",state);
        report.put("totalBytes",totalBytes);
        report.put("measurementComplete",complete);
        report.put("eligibleJobs",eligible);
        report.put("protectedJobs",protectedJobs);
        report.put("lastSweepAt",lastSweepAt);
        report.put("deletedJobs",deletedJobs);
        report.put("reclaimedBytes",reclaimedBytes);
        report.put("quotaUnmet",quotaUnmet);
        return report;
    }
    private Path storageStatusPath() { return config.dataDir.resolve("job-storage-status.json"); }
    private void writeStorageStatus(Map<String,Object> report) throws Exception {
        Path target=storageStatusPath();
        Files.createDirectories(target.getParent());
        Path temporary=Files.createTempFile(target.getParent(),".job-storage-status-",".tmp");
        try {
            Map<String,Object> persisted=new LinkedHashMap<>(report);
            if(storageScanAfterFinished!=null && storageScanAfterId!=null) {
                persisted.put("candidateAfterFinishedAt",storageScanAfterFinished);
                persisted.put("candidateAfterJobId",storageScanAfterId);
                persisted.put("candidateCycleCoveredHead",storageScanCoveredHead);
            }
            Files.write(temporary,JSON.writeValueAsBytes(persisted));
            try(var channel=java.nio.channels.FileChannel.open(temporary,java.nio.file.StandardOpenOption.WRITE)){channel.force(true);}
            Files.move(temporary,target,java.nio.file.StandardCopyOption.ATOMIC_MOVE,java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temporary); }
    }
    private Map<String,Object> readStorageStatus() {
        try {
            Path status=storageStatusPath();
            if(!Files.isRegularFile(status) || Files.size(status)>65536) return null;
            JsonNode node=JSON.readTree(status.toFile());
            if(node==null || !node.isObject() || !"ok".equals(node.path("state").asText()) && !"quota_unmet".equals(node.path("state").asText()) && !"partial".equals(node.path("state").asText()) && !"measurement_failed".equals(node.path("state").asText()) && !"deferred".equals(node.path("state").asText()) && !"unknown".equals(node.path("state").asText())) return null;
            Map<String,Object> loaded=JSON.convertValue(node,Map.class);
            loaded.remove("candidateAfterFinishedAt");
            loaded.remove("candidateAfterJobId");
            loaded.remove("candidateCycleCoveredHead");
            loaded.put("enabled",true);
            loaded.put("maxTotalBytes",config.jobStorage.maxTotalBytes);
            loaded.put("cleanupTargetBytes",config.jobStorage.cleanupTargetBytes);
            loaded.put("minRetentionHours",config.jobStorage.minRetentionHours);
            loaded.put("cleanupIntervalMinutes",config.jobStorage.cleanupIntervalMinutes);
            loaded.put("maxSingleJobBytes",null);
            if(loaded.get("totalBytes") instanceof Number number && number.longValue()<0) loaded.put("totalBytes",null);
            return loaded;
        } catch(Exception invalid) { return null; }
    }
    private static long saturatedAdd(long left,long right) { return right>0 && left>Long.MAX_VALUE-right ? Long.MAX_VALUE : left+Math.max(0L,right); }
    private static String deletedOutcome(long bytes) {
        if(bytes<0) return "DELETED";
        String outcome="DELETED:"+bytes;
        return outcome.length()<=32?outcome:"DELETED";
    }
    private static final class OrphanSweep {
        int deleted; long reclaimed; long remaining; boolean deferred;
        OrphanSweep(long remaining){this.remaining=remaining;}
    }
    @Override public synchronized void close() {
        admissionLifecycle.writeLock().lock();
        try {if(closing)return;closing=true;}finally{admissionLifecycle.writeLock().unlock();}
        interruptValidationExecutions();
        packageRegistry.close();
        if(inspectionWarmup!=null)inspectionWarmup.shutdownNow();
        if(executionWorkers!=null)executionWorkers.close();
        if(loadScheduleScheduler!=null)loadScheduleScheduler.close();
        retention.shutdownNow();artifactMaintenance.shutdownNow();targetIndexMaintenance.shutdownNow();inspectionWatchdogs.shutdownNow();
        synchronized(draftLock){runDrafts.clear();debugDrafts.clear();quickLoadDrafts.clear();advancedLoadDrafts.clear();catalogLoadDrafts.clear();scheduleExecutionReviews.clear();replayReviews.clear();}
        validationExecutor.shutdownNow();inspectors.shutdownNow();workers.shutdownNow();streams.shutdownNow();
        for(InspectionWorker worker:inspectionWorkerPool)worker.close();
        java.util.List<Job> managedCloseJobs=new java.util.ArrayList<>();
        for(Job j:jobs.values())if(j.process!=null) {
            try {if(j.processFence!=null){j.processFence.observe();rememberWorkerProcesses(j,j.processFence);}stopWorkerTree(j);finishQuietly(j,"ERROR",143,"ATT-SERVER-INTERRUPTED","Server shutdown interrupted the Worker");}
            catch(Exception ignored){if(j.processFence!=null)j.processFence.force();else forceTree(j.process);}
            if(ManagedWorkerSourceResolver.requested(j.request))managedCloseJobs.add(j);
        }
        for(Process process:inspectionProcesses.keySet())if(process.isAlive())forceTree(process);
        terminateExecutor(validationExecutor,"validations");terminateExecutor(workers,"workers");terminateExecutor(inspectors,"inspectors");terminateExecutor(streams,"SSE streams");
        terminateExecutor(targetIndexMaintenance,"target indexing");terminateExecutor(retention,"retention");terminateExecutor(artifactMaintenance,"artifact maintenance");terminateExecutor(inspectionWatchdogs,"inspection watchdogs");
        if(inspectionWarmup!=null)terminateExecutor(inspectionWarmup,"inspection warmup");
        for(Job job:jobs.values())if(!job.terminal()) {
            FutureTask<Void> task=tasks.remove(job.id);if(task!=null)task.cancel(false);
            finishQuietly(job,"ERROR",143,"ATT-SERVER-INTERRUPTED","Server shutdown stopped the queued Worker");
            if(ManagedWorkerSourceResolver.requested(job.request)) {
                // Never dispatched, but owns its tree: retain the lease and release
                // inline after artifact writers drain (below), mirroring queued cancel.
                managedCloseJobs.add(job);
            } else {
                AdmissionLease lease=leases.remove(job.id);if(lease!=null)lease.release();
            }
            jobs.remove(job.id,job);scheduleArtifactArchive(job.id);
        }
        long stderrDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        for(var entry:stderrDrainers.entrySet()) {
            try {entry.getValue().getErrorStream().close();long remaining=stderrDeadline-System.nanoTime();if(remaining>0)entry.getKey().join(Math.max(1,TimeUnit.NANOSECONDS.toMillis(remaining)));}
            catch(InterruptedException interrupted){Thread.currentThread().interrupt();break;}catch(Exception ignored){}
        }
        // Worker/SSE producers are quiescent before artifact writers and journal compactions drain.
        artifactWriters.shutdown();loadReportV2Writers.shutdown();
        terminateExecutor(artifactWriters,"artifact writers");terminateExecutor(loadReportV2Writers,"LOAD report v2 writers");
        eventNotifications.shutdown();terminateExecutor(eventNotifications,"event notifications");
        eventCompactions.shutdown();terminateExecutor(eventCompactions,"event compactions");
        synchronized(terminalEventCacheLock){terminalEventCache.clear();terminalEventCacheWeight=0L;}
        sutMetrics.close();
        // Final inline managed-source cleanup before the store closes: terminal
        // managed Jobs collected above release through the verified terminal path
        // (never-dispatched evidence is only provable in this process), then one
        // retained-cleanup reconcile finishes any authorized RELEASING candidate.
        // Anything still retained is durable and resumes at next startup/periodic retry.
        for(Job job:managedCloseJobs) {
            AdmissionLease lease=leases.get(job.id);
            if(lease!=null)try{releaseStoppedWorker(job,lease);}catch(Exception ignored){}
        }
        if(managedSources!=null)try{managedSources.reconcileRetainedCleanup(new ManagedSourceStartupOwnership(store),java.util.Set.of());}
        catch(Exception failed){java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).log(java.util.logging.Level.WARNING,"Managed-source cleanup at shutdown did not finish; candidates retained for restart",failed);}
        try {store.close();}catch(Exception failed){java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).log(java.util.logging.Level.WARNING,"ATT database cleanup failed",failed);}
    }
    static void terminateExecutor(java.util.concurrent.ExecutorService executor,String name) {
        boolean interrupted=false;
        try {
            if(!executor.awaitTermination(30,TimeUnit.SECONDS)) {
                executor.shutdownNow();
                if(!executor.awaitTermination(5,TimeUnit.SECONDS))java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning("ATT executor did not terminate: "+name);
            }
        } catch(InterruptedException stopped) {
            interrupted=true;executor.shutdownNow();
            try {if(!executor.awaitTermination(5,TimeUnit.SECONDS))java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning("ATT executor still active after interruption: "+name);}
            catch(InterruptedException again){interrupted=true;}
        } finally {if(interrupted)Thread.currentThread().interrupt();}
    }

    private static void terminateTree(Process process){
        try {process.toHandle().descendants().forEach(ProcessHandle::destroy);}
        catch(RuntimeException unavailable){/* The direct Worker process still needs termination. */}
        process.destroy();
    }
    private static void forceTree(Process process){
        try {process.toHandle().descendants().forEach(ProcessHandle::destroyForcibly);}
        catch(RuntimeException unavailable){/* The direct Worker process still needs termination. */}
        process.destroyForcibly();
    }
    @FunctionalInterface interface WorkerProcessLauncher { Process start(ProcessBuilder builder) throws java.io.IOException; }
    private static ArtifactPublisher defaultArtifactPublisher(ServerConfig.ArchiveCompression compression) {
        return new ArtifactPublisher() {
            @Override public Path publish(Path output,Path archive,ArtifactArchive.EntryValidator validator) throws Exception {
                return ArtifactArchive.build(output,archive,validator,compression);
            }
            @Override public Path publish(Path output,Path archive,ArtifactArchive.EntryValidator validator,
                                          String expectedNativeRunId) throws Exception {
                return ArtifactArchive.build(output,archive,validator,compression,expectedNativeRunId);
            }
            @Override public Path publish(Path output,Path archive,ArtifactArchive.EntryValidator validator,
                                          String expectedNativeRunId,boolean allowNativeSourceWorkbook) throws Exception {
                return ArtifactArchive.build(output,archive,validator,compression,expectedNativeRunId,
                        allowNativeSourceWorkbook);
            }
        };
    }
    @FunctionalInterface interface ArtifactPublisher {
        Path publish(Path output,Path archive,ArtifactArchive.EntryValidator validator) throws Exception;
        default Path publish(Path output,Path archive,ArtifactArchive.EntryValidator validator,String expectedNativeRunId) throws Exception {
            return publish(output,archive,validator);
        }
        default Path publish(Path output,Path archive,ArtifactArchive.EntryValidator validator,
                             String expectedNativeRunId,boolean allowNativeSourceWorkbook) throws Exception {
            return publish(output,archive,validator,expectedNativeRunId);
        }
    }
    @FunctionalInterface interface LoadProgressPersistence { void update(String jobId,String progressJson) throws Exception; }
    private static final class AdmissionLease {
        private final Semaphore admission,load;private final java.util.concurrent.atomic.AtomicBoolean released=new java.util.concurrent.atomic.AtomicBoolean();
        AdmissionLease(Semaphore admission,Semaphore load){this.admission=admission;this.load=load;}
        void release(){if(released.compareAndSet(false,true)){admission.release();if(load!=null)load.release();}}
    }
    static final class QueueFullException extends RuntimeException {QueueFullException(String m){super(m);}}
    private static final class JobProvenance {
        final String scheduleId,scheduleOwner,executionPrincipal,submittedBy,triggeredBy;
        JobProvenance(String scheduleId,String scheduleOwner,String executionPrincipal,String submittedBy,String triggeredBy) {
            this.scheduleId=provenanceText(scheduleId,40);this.scheduleOwner=provenanceText(scheduleOwner,256);
            this.executionPrincipal=provenanceText(executionPrincipal,256);this.submittedBy=provenanceText(submittedBy,256);this.triggeredBy=provenanceText(triggeredBy,256);
        }
        private static String provenanceText(String value,int max) {
            if(value==null||value.isBlank()||value.length()>max||value.chars().anyMatch(Character::isISOControl))return null;
            return value;
        }
    }
    static final class JobConflictException extends RuntimeException {
        final String code;
        JobConflictException(String code,String message){this(code,message,null);}
        JobConflictException(String code,String message,Throwable cause){super(message,cause);this.code=code;}
    }

    private static void logSubmissionFailure(String requestId,String stage,Throwable failure) {
        if(failure==null)return;
        java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning(
                protectedSubmissionFailure(requestId,stage,failure));
    }

    static Exception sourceSnapshotAdmissionFailure(String requestId,Exception failure) {
        if(failure instanceof att.server.api.source.SourceManagementContracts.StaleSourceException stale) {
            logSubmissionFailure(requestId,"source-snapshot.admission",stale);
            return new JobConflictException("ATT-SOURCE-REVISION-STALE",
                    "The approved Package or Config source revision is unavailable. Validate the execution again.",stale);
        }
        if(failure instanceof JobSourceClosureStore.SnapshotSizeLimitException limited) {
            logSubmissionFailure(requestId,"source-snapshot.admission",limited);
            return new SubmissionFailureException(413,limited.code,
                    "The approved source snapshot exceeds its metadata size limit.",limited);
        }
        att.template.FileExpressionResolver.FileExpressionPlanException filePlan=
                att.template.FileExpressionResolver.FileExpressionPlanException.find(failure);
        if(filePlan!=null) {
            logSubmissionFailure(requestId,"source-snapshot.admission",filePlan);
            if("ATT-FILE-PLAN-ENGINE-INCOMPATIBLE".equals(filePlan.code))
                return new JobConflictException(filePlan.code,filePlan.publicSummary(),filePlan);
            return new SubmissionFailureException(500,filePlan.code,filePlan.publicSummary(),filePlan);
        }
        logSubmissionFailure(requestId,"source-snapshot.admission",failure);
        return new SubmissionFailureException(500,"ATT-SERVER-SOURCE-SNAPSHOT-FAILED",
                "The approved source snapshot could not be captured or restored during admission. Revalidate the selected Package sources and retry.",failure);
    }

    private void logJobFailure(Job job,String stage,Throwable failure) {
        if(job==null||failure==null)return;
        String message=protectedJobFailureText(job.request==null?null:job.request.requestId,job.id,
                job.workerPid,job.packageId,stage,failure);
        try {
            message=att.server.api.internal.DiagnosticSanitizer.redactAbsolutePaths(message,diagnosticPackageRoot(job));
        } catch(Exception unavailable) {
            message=att.server.api.internal.DiagnosticSanitizer.redactAbsolutePaths(message);
        }
        message=att.server.api.internal.DiagnosticSanitizer.redactText(message);
        java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning(message);
    }

    static String protectedJobFailureText(String requestId,String jobId,Long pid,String packageId,
                                          String stage,Throwable failure) {
        String request=requestId!=null&&requestId.matches("[A-Za-z0-9._-]{1,100}")?requestId:"unavailable";
        String job=jobId!=null&&jobId.matches("[A-Za-z0-9._-]{1,100}")?jobId:"unavailable";
        String pkg=packageId!=null&&packageId.matches("[A-Za-z0-9._-]{1,128}")?packageId:"unavailable";
        String phase=stage!=null&&stage.matches("[A-Za-z0-9_.-]{1,100}")?stage:"unknown";
        java.io.StringWriter buffer=new java.io.StringWriter();
        failure.printStackTrace(new java.io.PrintWriter(buffer));
        String trace=att.server.api.internal.DiagnosticSanitizer.redactText(
                att.security.SecretProtection.text(buffer.toString())).replace("\r\n","\n").replace('\r','\n');
        if(trace.length()>16000)trace=trace.substring(0,16000)+"\n... stack trace truncated ...";
        return "ATT protected failure requestId="+request+" jobId="+job+" pid="
                +(pid==null?"unavailable":pid)+" packageId="+pkg+" stage="+phase+"\nstackTrace:\n"+trace;
    }

    private static void logProtectedWorkerFailure(String requestId,String stage,String trace) {
        logProtectedWorkerFailure(requestId,null,stage,trace);
    }

    private static void logProtectedWorkerFailure(String requestId,String jobId,String stage,String trace) {
        java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning(
                protectedWorkerFailureText(requestId,stage,trace,jobId));
    }

    private void logProtectedWorkerFailure(Job job,String stage,String trace) {
        if(job==null)return;
        String requestId=job.request==null?null:job.request.requestId;
        String environment=job.request==null?null:job.request.environment;
        String message=protectedWorkerFailureText(requestId,stage,trace,job.id);
        String correlation=" pid="+(job.workerPid==null?"unavailable":job.workerPid)
                +" packageId="+safeCorrelation(job.packageId)
                +" environment="+safeCorrelation(environment);
        message=message.replace(" stage=",correlation+" stage=");
        try { message=att.server.api.internal.DiagnosticSanitizer.redactAbsolutePaths(
                message,diagnosticPackageRoot(job)); }
        catch(Exception unavailable) { message=att.server.api.internal.DiagnosticSanitizer.redactAbsolutePaths(message); }
        java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning(message);
    }

    private static void logProtectedInspectorFailure(WorkerRequest request,Long pid,String stage,String trace) {
        String requestId=request==null?null:request.requestId;
        String packageId=request==null?null:request.registeredPackageId;
        String environment=request==null?null:request.environment;
        String correlation=requestId!=null&&requestId.matches("[A-Za-z0-9._-]{1,100}")?requestId:"unavailable";
        String pkg=packageId!=null&&packageId.matches("[A-Za-z0-9._-]{1,128}")?packageId:"unavailable";
        String env=environment!=null&&environment.matches("[A-Za-z0-9._-]{1,128}")?environment:"unavailable";
        String phase=stage!=null&&stage.matches("[A-Za-z0-9_.-]{1,100}")?stage:"inspection.unknown";
        String protectedTrace=att.security.SecretProtection.text(
                att.server.api.internal.DiagnosticSanitizer.redactText(trace==null?"":trace));
        protectedTrace=att.server.api.internal.DiagnosticSanitizer.redactAbsolutePaths(
                att.server.api.internal.DiagnosticSanitizer.redactText(protectedTrace));
        protectedTrace=protectedTrace.replace("\r\n","\n").replace('\r','\n');
        if(protectedTrace.length()>12000)protectedTrace=protectedTrace.substring(0,12000)+"\n... inspector trace truncated ...";
        java.util.logging.Logger.getLogger(ServerRuntime.class.getName()).warning(
                "ATT protected failure requestId="+correlation+" jobId=unavailable pid="
                        +(pid==null?"unavailable":pid)+" packageId="+pkg+" environment="+env
                        +" component=inspector stage="+phase+"\nworkerStackTrace:\n"+protectedTrace);
    }

    private static boolean expectedInspectorFailure(Throwable failure) {
        return failure instanceof IllegalArgumentException
                ||failure instanceof InspectionTimeoutException
                ||failure instanceof InspectionCapacityException
                ||failure instanceof InspectionResponseTooLargeException
                ||failure instanceof InspectionConfigurationException
                ||failure instanceof InspectionLimitException
                ||failure instanceof InspectionValidationException
                ||failure instanceof NotFoundException
                ||failure instanceof StaleCursorException
                ||failure instanceof java.util.concurrent.CancellationException;
    }

    static String protectedWorkerFailureText(String requestId,String stage,String trace) {
        return protectedWorkerFailureText(requestId,stage,trace,null);
    }

    static String protectedWorkerFailureText(String requestId,String stage,String trace,String jobId) {
        String correlation=requestId!=null&&requestId.matches("[A-Za-z0-9._-]{1,100}")?requestId:"unavailable";
        String phase=stage!=null&&stage.matches("[A-Za-z0-9_.-]{1,100}")?stage:"unknown";
        String protectedTrace=att.security.SecretProtection.text(trace==null?"":trace);
        protectedTrace=protectedTrace.replace("\r\n","\n").replace('\r','\n');
        if(protectedTrace.length()>12000)protectedTrace=protectedTrace.substring(0,12000)+"\n... worker trace truncated ...";
        String job=jobId!=null&&jobId.matches("[A-Za-z0-9._-]{1,100}")?jobId:"unavailable";
        return "ATT protected failure requestId="+correlation+" jobId="+job+" stage="+phase+"\nworkerStackTrace:\n"+protectedTrace;
    }

    static String protectedSubmissionFailure(String requestId,String stage,Throwable failure) {
        if(failure==null)return "ATT protected failure requestId=unavailable stage=unknown";
        String correlation=requestId!=null&&requestId.matches("[A-Za-z0-9._-]{1,100}")?requestId:"unavailable";
        String phase=stage!=null&&stage.matches("[A-Za-z0-9_.-]{1,100}")?stage:"unknown";
        java.io.StringWriter buffer=new java.io.StringWriter();
        failure.printStackTrace(new java.io.PrintWriter(buffer));
        String stack=att.security.SecretProtection.text(
                att.server.api.internal.DiagnosticSanitizer.redactText(buffer.toString()))
                .replace("\r\n","\n").replace('\r','\n');
        if(stack.length()>16000)stack=stack.substring(0,16000)+"\n... stack trace truncated ...";
        return "ATT protected failure requestId="+correlation+" stage="+phase+"\nstackTrace:\n"+stack;
    }
    static final class NotFoundException extends RuntimeException {}
    static final class ReplayDraftExpiredException extends RuntimeException {}
    static final class ReplayInputMissingException extends IllegalArgumentException {ReplayInputMissingException(String message){super(message);}}
    static final class ScheduleSourceChangedException extends IllegalArgumentException {
        final String storedRevision,currentRevision,policy;
        ScheduleSourceChangedException(String stored,String current,String policy){super("package-revision-changed");this.storedRevision=stored;this.currentRevision=current;this.policy=policy;}
    }
    static final class ScheduleConflictException extends RuntimeException {}
    static final class SavedScenarioConflictException extends RuntimeException {}
    static final class InspectionCapacityException extends RuntimeException {}
    static final class InspectionLimitException extends RuntimeException {
        final List<Map<String,Object>> diagnostics;
        InspectionLimitException(List<Map<String,Object>> diagnostics) {
            this.diagnostics=Collections.unmodifiableList(new ArrayList<Map<String,Object>>(diagnostics));
        }
    }
    static final class InspectionConfigurationException extends RuntimeException {
        final List<Map<String,Object>> diagnostics;
        InspectionConfigurationException(List<Map<String,Object>> diagnostics){this.diagnostics=Collections.unmodifiableList(new ArrayList<>(diagnostics));}
        String summary(){Object summary=diagnostics.get(0).get("summary");return summary instanceof String?(String)summary:"Package configuration is invalid or incomplete.";}
    }
    static final class InspectionValidationException extends RuntimeException {
        final String code;
        final List<Map<String,Object>> diagnostics;
        InspectionValidationException(String code,List<Map<String,Object>> diagnostics) {
            super(diagnostics.isEmpty()?"Package inspection input or configuration is invalid.":String.valueOf(diagnostics.get(0).get("summary")));
            this.code=code;
            this.diagnostics=Collections.unmodifiableList(new ArrayList<>(diagnostics));
        }
        String summary(){return getMessage();}
    }
    static final class LoadCatalogValidationException extends RuntimeException {
        final int status;final String code;final List<Map<String,Object>> diagnostics;final String validationId;
        LoadCatalogValidationException(int status,String code,String summary,List<Map<String,Object>> diagnostics,String validationId) {
            super(summary);this.status=status;this.code=code;
            this.diagnostics=Collections.unmodifiableList(new ArrayList<>(diagnostics));this.validationId=validationId;
        }
        String summary(){return getMessage();}
    }
    static final class InspectionTimeoutException extends RuntimeException {}
    static final class InspectionResponseTooLargeException extends RuntimeException {}
    static final class PrivateSourceArtifactDeniedException extends RuntimeException {}
    static final class StaleCursorException extends RuntimeException {}
    static final class StaleDraftException extends RuntimeException {}
    static final class DraftCapacityException extends RuntimeException {}
    static final class InlineLoadDisabledException extends RuntimeException {}
    static final class ArtifactCapacityException extends RuntimeException {}
    static final class ArchiveUnavailableException extends RuntimeException {
        final String archiveState;
        ArchiveUnavailableException(String archiveState) {
            this.archiveState=Set.of("PENDING","ARCHIVING","READY","FAILED").contains(archiveState)?archiveState:"FAILED";
        }
    }
    static final class InlineLoadLimitException extends IllegalArgumentException {
        InlineLoadLimitException(String message){super(message);}
    }
    static final class DraftValidationException extends IllegalArgumentException {
        final List<Map<String,Object>> diagnostics;
        DraftValidationException(List<Map<String,Object>> diagnostics) {
            super(firstDiagnosticSummary(diagnostics));
            List<Map<String,Object>> copy=new ArrayList<Map<String,Object>>();
            for(Map<String,Object> diagnostic:diagnostics)copy.add(Collections.unmodifiableMap(new LinkedHashMap<String,Object>(diagnostic)));
            this.diagnostics=Collections.unmodifiableList(copy);
        }
        private static String firstDiagnosticSummary(List<Map<String,Object>> diagnostics) {
            Object summary=diagnostics==null||diagnostics.isEmpty()?null:diagnostics.get(0).get("summary");
            return summary instanceof String&&!((String)summary).isBlank()?(String)summary:"Load or Debug input failed schema or target validation";
        }
    }
    private static final class DebugDraft {
        final String id,principal,packageId,environment,targetType,targetId,resourceId,revisionDigest,registryRevision;
        final Map<String,Object> input,scheduleInput,preview;
        final boolean containsSensitiveValues;
        final Instant expiresAt;
        Map<String,Object> liveSourceApproval;
        boolean submitting;
        DebugDraft(String id,String principal,String packageId,String environment,String targetType,String targetId,
                   String resourceId,String revisionDigest,Map<String,Object> input,Map<String,Object> scheduleInput,
                   boolean containsSensitiveValues,Map<String,Object> preview,Instant expiresAt,String registryRevision) {
            this.id=id;this.principal=principal;this.packageId=packageId;this.environment=environment;
            this.targetType=targetType;this.targetId=targetId;this.resourceId=resourceId;this.revisionDigest=revisionDigest;
            this.registryRevision=registryRevision;
            this.input=deepMap(input);this.scheduleInput=deepMap(scheduleInput);this.containsSensitiveValues=containsSensitiveValues;
            this.preview=deepMap(preview);this.expiresAt=expiresAt;
        }
    }
    private static final class QuickLoadDraft {
        final String id,principal,packageId,environment,targetType,targetId,resourceId,model,revisionDigest;
        final Map<String,Object> scenario,preview;
        final boolean containsSensitiveValues;
        final Instant expiresAt;
        Map<String,Object> liveSourceApproval;
        boolean submitting;
        QuickLoadDraft(String id,String principal,String packageId,String environment,String targetType,String targetId,
                       String resourceId,String model,String revisionDigest,Map<String,Object> scenario,
                       boolean containsSensitiveValues,Map<String,Object> preview,Instant expiresAt) {
            this.id=id;this.principal=principal;this.packageId=packageId;this.environment=environment;
            this.targetType=targetType;this.targetId=targetId;this.resourceId=resourceId;this.model=model;
            this.revisionDigest=revisionDigest;this.scenario=deepMap(scenario);this.containsSensitiveValues=containsSensitiveValues;
            this.preview=deepMap(preview);this.expiresAt=expiresAt;
        }
    }
    private static final class AdvancedLoadDraftState {
        final String id,principal,packageId,environment,model,revisionDigest;
        final Map<String,Object> scenario,preview,sutMetricsSnapshot;
        final boolean containsSensitiveValues,containsSensitiveAuthoredValues,templateComposition;
        final Map<String,Object> authored;
        final Instant expiresAt;
        Map<String,Object> liveSourceApproval;
        boolean submitting;
        String savedScenarioId,savedScenarioOwner;
        long savedScenarioRevision;
        AdvancedLoadDraftState(String id,String principal,String packageId,String environment,String model,
                               String revisionDigest,Map<String,Object> scenario,boolean containsSensitiveValues,Map<String,Object> preview,Map<String,Object> sutMetricsSnapshot,
                               Instant expiresAt,Map<String,Object> authored,boolean templateComposition,boolean containsSensitiveAuthoredValues) {
            this.id=id;this.principal=principal;this.packageId=packageId;this.environment=environment;
            this.model=model;this.revisionDigest=revisionDigest;this.scenario=deepMap(scenario);
            this.sutMetricsSnapshot=sutMetricsSnapshot==null?null:deepMap(sutMetricsSnapshot);
            this.containsSensitiveValues=containsSensitiveValues;this.preview=deepMap(preview);this.expiresAt=expiresAt;
            this.authored=deepMap(authored);this.templateComposition=templateComposition;this.containsSensitiveAuthoredValues=containsSensitiveAuthoredValues;
        }
    }
    private static final class CatalogLoadDraftState {
        final String id,principal,packageId,environment,resourceId,revisionDigest,model,previewYaml;
        final Map<String,Object> scenario,configuration;
        final Instant expiresAt;
        Map<String,Object> liveSourceApproval;
        CatalogLoadDraftState(String id,String principal,String packageId,String environment,String resourceId,
                              String revisionDigest,String model,Map<String,Object> scenario,String previewYaml,Map<String,Object> configuration,Instant expiresAt) {
            this.id=id;this.principal=principal;this.packageId=packageId;this.environment=environment;
            this.resourceId=resourceId;this.revisionDigest=revisionDigest;this.model=model;
            this.scenario=deepMap(scenario);this.previewYaml=previewYaml;this.configuration=deepMap(configuration);this.expiresAt=expiresAt;
        }
    }
    private static Map<String,Object> deepMap(Map<String,Object> source) {
        Map<String,Object> copy=new LinkedHashMap<>();
        if(source!=null)for(Map.Entry<String,Object> entry:source.entrySet())copy.put(entry.getKey(),deepValue(entry.getValue()));
        return Collections.unmodifiableMap(copy);
    }
    private static Object deepValue(Object value) {
        if(value instanceof Map) {
            Map<String,Object> copy=new LinkedHashMap<>();
            for(Map.Entry<?,?> entry:((Map<?,?>)value).entrySet())copy.put(String.valueOf(entry.getKey()),deepValue(entry.getValue()));
            return Collections.unmodifiableMap(copy);
        }
        if(value instanceof List) {
            List<Object> copy=new ArrayList<>();for(Object item:(List<?>)value)copy.add(deepValue(item));return Collections.unmodifiableList(copy);
        }
        return value;
    }
    private static final class Cursor {final int offset;final String revision;Cursor(int offset,String revision){this.offset=offset;this.revision=revision;}}
}
