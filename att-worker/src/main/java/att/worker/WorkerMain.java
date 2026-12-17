package att.worker;

import att.api.*;
import att.metrics.InspectionMetrics;
import static att.metrics.InspectionMetrics.Stage.*;
import att.resource.PackageResourceInspector;
import att.resource.PackageConfigurationInspector;
import att.resource.PackageConfigurationFileInspector;
import att.config.RuntimeConfigPath;
import att.server.api.internal.DiagnosticSanitizer;
import att.server.api.internal.WorkerProtocol;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.JsonParser;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Typed Engine process adapter with a one-request job mode and a bounded inspection daemon mode. */
public final class WorkerMain {
    private static final String PROTOCOL=WorkerRequest.PROTOCOL_V1;
    private static final String SOURCE_SNAPSHOT_PROTOCOL=WorkerRequest.SOURCE_SNAPSHOT_PROTOCOL;
    private static final String MANAGED_SOURCE_PROTOCOL=WorkerRequest.MANAGED_SOURCE_PROTOCOL;
    private static final String JOB_OWNED_SOURCE_PROTOCOL=WorkerRequest.JOB_OWNED_SOURCE_PROTOCOL;
    private final ObjectMapper mapper=new ObjectMapper();
    private final WorkerResourceTelemetry resourceTelemetry=new WorkerResourceTelemetry();
    private final PrintStream protocol;
    private final LinkedHashMap<InspectorKey,PackageResourceInspector> resourceInspectors =
            new LinkedHashMap<InspectorKey,PackageResourceInspector>(8,0.75f,true);
    private final att.resource.PackageConfigurationSnapshots configurationSnapshots=new att.resource.PackageConfigurationSnapshots();
    private final LinkedHashMap<String,Map<String,Object>> inspectionAggregates=new LinkedHashMap<String,Map<String,Object>>(16,.75f,true);
    private String jobId;
    private String currentCommand;
    private WorkerRequest currentWorkerRequest;
    private boolean inspectionDaemon;
    private boolean prewarmed;
    private boolean inspectionRequest;
    private int inspectionResponseLimit=262144;
    private long inspectionResponseBytes;
    private Map<String,Object> lastInspectionMetrics;
    private Path executionOutput;
    private JsonParser controlParser;
    private att.load.LoadConsoleSampler loadSampler;
    private String loadSummaryLine;
    private volatile boolean shutdownCancellationRequested;
    private WorkerSourceSnapshot sourceSnapshot;
    private WorkerMain(PrintStream protocol) { this.protocol=protocol; }
    private PrintStream correlatedStderrView(PrintStream stderr) throws java.io.UnsupportedEncodingException {
        return new PrintStream(new CorrelatedStderrOutputStream(stderr), true, StandardCharsets.UTF_8.name());
    }
    private final class CorrelatedStderrOutputStream extends java.io.OutputStream {
        private static final int MAX_LINE_BYTES=16*1024;
        private static final int MAX_CONCURRENT_LINES=64;
        private final PrintStream stderr;
        private final java.util.concurrent.Semaphore lineSlots=new java.util.concurrent.Semaphore(MAX_CONCURRENT_LINES);
        private final ThreadLocal<java.io.ByteArrayOutputStream> pending=new ThreadLocal<>();
        private final ThreadLocal<Boolean> truncated=ThreadLocal.withInitial(()->Boolean.FALSE);
        private final ThreadLocal<Boolean> ownsSlot=ThreadLocal.withInitial(()->Boolean.FALSE);
        CorrelatedStderrOutputStream(PrintStream stderr){this.stderr=stderr;}
        @Override public void write(int value) {
            if((value&0xff)=='\n'){flushLine();return;}
            if(truncated.get())return;
            if(!ownsSlot.get()) {
                if(!lineSlots.tryAcquire()){truncated.set(Boolean.TRUE);return;}
                ownsSlot.set(Boolean.TRUE);
                pending.set(new java.io.ByteArrayOutputStream(256));
            }
            java.io.ByteArrayOutputStream line=pending.get();
            if(line.size()>=MAX_LINE_BYTES){line.reset();truncated.set(Boolean.TRUE);return;}
            line.write(value);
        }
        @Override public void write(byte[] bytes,int offset,int length) {
            if(bytes==null||offset<0||length<0||offset>bytes.length-length)throw new IndexOutOfBoundsException();
            for(int index=offset;index<offset+length;index++)write(bytes[index]);
        }
        @Override public void flush(){java.io.ByteArrayOutputStream line=pending.get();if((line!=null&&line.size()>0)||truncated.get())flushLine();stderr.flush();}
        @Override public void close(){flush();}
        private void flushLine() {
            java.io.ByteArrayOutputStream line=pending.get();
            if(line==null&&!truncated.get())return;
            String body=truncated.get()?"[worker output line truncated at 16384 bytes]"
                    :new String(line==null?new byte[0]:line.toByteArray(),StandardCharsets.UTF_8);
            String request=validCorrelation(att.validation.DiagnosticLogContext.requestId());
            String packageId=validCorrelation(att.validation.DiagnosticLogContext.packageId());
            String environment=validCorrelation(att.validation.DiagnosticLogContext.environment());
            String job=validCorrelation(WorkerMain.this.jobId);
            synchronized(stderr) {
                stderr.print("ATT worker stderr requestId="+request+" jobId="+job+" packageId="+packageId
                        +" environment="+environment+" stage=worker.stdout-redirect: ");
                stderr.print(body.replace('\r',' '));
                stderr.println();
                stderr.flush();
            }
            if(ownsSlot.get())lineSlots.release();
            if(line!=null)line.reset();
            truncated.set(Boolean.FALSE);
            pending.remove();truncated.remove();ownsSlot.remove();
        }
        private String validCorrelation(String value){return value!=null&&value.matches("[A-Za-z0-9._-]{1,128}")?value:"unavailable";}
    }
    public static void main(String[] args) throws Exception {
        // Trusted evidence retains original diagnostics. Protocol secrets are protected
        // in emit(); Server projects host paths with the package context.
        att.core.PathPresentation.configure(false, false);
        // Worker-produced logs are later zipped byte-for-byte: sanitize host paths as written.
        // Local CLI remains free to retain detailed on-disk diagnostics.
        System.setProperty("att.worker.safeOutput", "true");
        PrintStream protocol=System.out;
        WorkerMain worker=new WorkerMain(protocol);
        System.setOut(worker.correlatedStderrView(System.err));
        if(args.length==1&&"--inspection-daemon".equals(args[0])) {
            worker.executeInspectionDaemon();
            return;
        }
        if(args.length==1&&"--prewarmed-one-shot".equals(args[0])) {
            worker.prewarmed=true;
            // Initialize shared machinery without loading any Package/configuration
            // or environment secrets. stdin remains open until exactly one lease.
            Class.forName("att.api.DefaultAttService");
            Map<String,Object> ready=fields("type","READY","protocolVersion","att-prewarm/v1",
                    "productVersion",att.Version.PRODUCT,"gitCommit",att.Version.GIT_COMMIT,
                    "schemaRegistryDigest",att.validation.SchemaFiles.registryDigest(),
                    "cwd",Paths.get("").toRealPath().toString());
            WorkerProtocol.Frame frame=WorkerProtocol.encode(worker.mapper,ready,8192);
            frame.writeTo(protocol);protocol.println();protocol.flush();
            int exit=worker.execute();
            if(exit!=0)System.exit(exit);
            return;
        }
        if(args.length!=0) {
            int invalid=worker.fail("WORKER_REQUEST_INVALID","Unsupported Worker mode");
            if(invalid!=0)System.exit(invalid);
            return;
        }
        int exit=worker.execute();
        if(exit!=0&&!worker.shutdownCancellationRequested) System.exit(exit);
    }
    private int execute() throws Exception {
        JsonNode input;
        try {
            controlParser=mapper.getFactory().createParser(new BufferedReader(new InputStreamReader(System.in,StandardCharsets.UTF_8)));
            input=mapper.readTree(controlParser);
        } catch(Exception error) {
            emit(WorkerEvent.Type.STATUS,fields("status","RUNNING"));
            return fail("WORKER_REQUEST_INVALID","Unable to parse Worker request JSON");
        }
        if(input==null) { emit(WorkerEvent.Type.STATUS,fields("status","RUNNING")); return fail("WORKER_REQUEST_INVALID","A JSON request is required"); }
        if(input!=null&&input.hasNonNull("jobId")) jobId=input.get("jobId").asText();
        if(!"load".equals(input.path("command").asText())) {
            try {
                if(controlParser.nextToken()!=null) { emit(WorkerEvent.Type.STATUS,fields("status","RUNNING")); return fail("WORKER_REQUEST_INVALID","Only one JSON request is accepted per Worker process"); }
            } catch(Exception error) {
                emit(WorkerEvent.Type.STATUS,fields("status","RUNNING"));
                return fail("WORKER_REQUEST_INVALID","Unable to parse Worker request JSON");
            }
        }
        try { return executeRequest(input); }
        finally { closeSourceSnapshot(); }
    }

    private void executeInspectionDaemon() throws Exception {
        inspectionDaemon=true;
        try(BufferedReader requests=new BufferedReader(new InputStreamReader(System.in,StandardCharsets.UTF_8))) {
            String line;
            while((line=requests.readLine())!=null) {
                if(line.trim().isEmpty())continue;
                JsonNode input;
                try {
                    JsonParser parser=mapper.getFactory().createParser(line);
                    input=mapper.readTree(parser);
                    if(parser.nextToken()!=null)throw new IllegalArgumentException("Only one JSON request is accepted per line");
                } catch(Exception error) {
                    jobId=null;
                    emit(WorkerEvent.Type.STATUS,fields("status","RUNNING"));
                    fail("WORKER_REQUEST_INVALID","Unable to parse Worker request JSON");
                    continue;
                }
                try { executeRequest(input); }
                finally { closeSourceSnapshot(); }
            }
        } finally {
            closeResourceInspectors();
        }
    }

    private int executeRequest(JsonNode input) throws Exception {
        consoleOptions=att.console.ExecutionConsoleFormatter.Options.published();
        inspectionRequest=false;
        inspectionResponseBytes=0;inspectionResponseLimit=262144;
        if(input==null) { emit(WorkerEvent.Type.STATUS,fields("status","RUNNING")); return fail("WORKER_REQUEST_INVALID","A JSON request is required"); }
        if(input.hasNonNull("jobId")) jobId=input.get("jobId").asText();
        WorkerRequest request;
        emit(WorkerEvent.Type.STATUS,fields("status","RUNNING"));
        try {
            request=mapper.treeToValue(input,WorkerRequest.class);
            request.normalizeExpectedExecutionRevisionDigest();
            currentWorkerRequest=request;
            if(request.maxResponseBytes!=null)inspectionResponseLimit=request.maxResponseBytes;
        }
        catch(Exception error) { return fail("WORKER_REQUEST_INVALID","Unable to decode Worker request"); }
        boolean snapshotFields=request.sourceSnapshotArchivePath!=null||request.sourceSnapshotArchiveSha256!=null
                ||request.sourceSnapshotConfigPath!=null||request.sourceSnapshotDirectory!=null;
        boolean managedFields=request.managedSourceHandle!=null||request.managedSourceDigest!=null
                ||request.managedFilePlansSha256!=null;
        if(managedFields&&snapshotFields)
            return fail("WORKER_MANAGED_SOURCE_INVALID","Managed source requests cannot also contain legacy archive fields");
        if(!PROTOCOL.equals(request.protocolVersion)&&!SOURCE_SNAPSHOT_PROTOCOL.equals(request.protocolVersion)
                &&!MANAGED_SOURCE_PROTOCOL.equals(request.protocolVersion)
                &&!JOB_OWNED_SOURCE_PROTOCOL.equals(request.protocolVersion))
            return fail("WORKER_PROTOCOL_UNSUPPORTED","Unsupported protocolVersion; expected "+PROTOCOL+", "+SOURCE_SNAPSHOT_PROTOCOL+", "+MANAGED_SOURCE_PROTOCOL+" or "+JOB_OWNED_SOURCE_PROTOCOL);
        if(MANAGED_SOURCE_PROTOCOL.equals(request.protocolVersion)&&!managedFields)
            return fail("WORKER_MANAGED_SOURCE_INVALID",MANAGED_SOURCE_PROTOCOL+" requires a complete managed source request");
        if(managedFields&&!MANAGED_SOURCE_PROTOCOL.equals(request.protocolVersion))
            return fail("WORKER_MANAGED_SOURCE_PROTOCOL_REQUIRED","Managed source requests require protocolVersion "+MANAGED_SOURCE_PROTOCOL);
        if(SOURCE_SNAPSHOT_PROTOCOL.equals(request.protocolVersion)&&!snapshotFields)
            return fail("WORKER_SOURCE_SNAPSHOT_INVALID",SOURCE_SNAPSHOT_PROTOCOL+" requires a complete accepted source snapshot request");
        if(JOB_OWNED_SOURCE_PROTOCOL.equals(request.protocolVersion)
                &&(!snapshotFields||request.sourceSnapshotArchivePath!=null
                ||request.sourceSnapshotArchiveSha256!=null
                ||request.sourceSnapshotDirectory==null||request.sourceSnapshotConfigPath==null
                ||request.expectedExecutionRevisionDigest==null
                ||!request.expectedExecutionRevisionDigest.matches("[a-f0-9]{64}")))
            return fail("WORKER_JOB_SOURCE_INVALID",JOB_OWNED_SOURCE_PROTOCOL+" requires a complete Job-owned source request");
        if(PROTOCOL.equals(request.protocolVersion)&&snapshotFields)
            return fail("WORKER_SOURCE_SNAPSHOT_PROTOCOL_REQUIRED",
                    request.sourceSnapshotArchivePath==null&&request.sourceSnapshotArchiveSha256==null
                            ?"Job-owned source trees require protocolVersion "+JOB_OWNED_SOURCE_PROTOCOL
                            :"Accepted source snapshots require protocolVersion "+SOURCE_SNAPSHOT_PROTOCOL);
        try {
            sourceSnapshot=WorkerSourceSnapshot.stage(request);
            if(sourceSnapshot!=null) {
                request.packageRoot=sourceSnapshot.packageRoot.toAbsolutePath().normalize().toString();
                request.config=sourceSnapshot.configPath.toAbsolutePath().normalize().toString();
                sourceSnapshot.guardExecution(Thread.currentThread());
            }
        } catch(Exception invalidSnapshot) {
            att.template.FileExpressionResolver.FileExpressionPlanException filePlan=
                    att.template.FileExpressionResolver.FileExpressionPlanException.find(invalidSnapshot);
            String code=filePlan!=null?filePlan.code
                    :JOB_OWNED_SOURCE_PROTOCOL.equals(request.protocolVersion)
                    ?"WORKER_JOB_SOURCE_INVALID":"WORKER_SOURCE_SNAPSHOT_INVALID";
            String detail=filePlan!=null?filePlan.publicSummary():invalidSnapshot.getMessage();
            if(detail==null||detail.trim().isEmpty())detail=invalidSnapshot.getClass().getSimpleName();
            detail=att.server.api.internal.DiagnosticSanitizer.redactAbsolutePaths(
                    att.server.api.internal.DiagnosticSanitizer.redactText(detail));
            detail=detail.replace('\r',' ').replace('\n',' ').replace('\t',' ');
            if(detail.length()>512)detail=detail.substring(0,512)+"...";
            if(filePlan!=null)return failFilePlan(filePlan,detail,invalidSnapshot);
            return fail(code,"The accepted source snapshot is unavailable or failed integrity verification: "+detail,invalidSnapshot);
        }
        currentCommand=request.command;
        currentWorkerRequest=request;
        try { consoleOptions=att.console.ExecutionConsoleFormatter.Options.published(
                request.liveOutputMaxEntryChars==null?4000:request.liveOutputMaxEntryChars,
                request.liveOutputMaxEntryLines==null?40:request.liveOutputMaxEntryLines); }
        catch(IllegalArgumentException error) { return fail("WORKER_REQUEST_INVALID",error.getMessage()); }
        inspectionRequest="inspect".equals(request.command);
        if(inspectionDaemon&&!("inspect".equals(request.command))) return fail("WORKER_REQUEST_INVALID","Inspection Workers accept only inspect requests");
        if(prewarmed) {
            if(!("run".equals(request.command)||"debug".equals(request.command)))
                return fail("WORKER_REQUEST_INVALID","Prewarmed Workers accept only one RUN/DEBUG Job");
            if(sourceSnapshot!=null) {
                if(!java.util.Objects.equals(request.registeredPackageId,sourceSnapshot.packageId))
                    return fail("WORKER_REQUEST_INVALID","Prewarmed Worker Package affinity mismatch");
            } else if(request.packageRoot==null||!Paths.get(request.packageRoot).toRealPath().equals(Paths.get("").toRealPath()))
                return fail("WORKER_REQUEST_INVALID","Prewarmed Worker package affinity mismatch");
            if(request.expectedExecutionRevisionDigest==null)
                return fail("WORKER_REQUEST_INVALID","Prewarmed execution requires an immutable package revision");
            try { att.security.ExecutionEnvironment.assign(request.executionEnvironment); }
            catch(IllegalArgumentException|IllegalStateException invalid) {
                return fail("WORKER_REQUEST_INVALID","Invalid one-shot execution environment");
            }
        } else if(request.executionEnvironment!=null) {
            return fail("WORKER_REQUEST_INVALID","Execution environment requires the prewarm protocol");
        }
        jobId=request.jobId;
        if(jobId==null||jobId.trim().isEmpty()) return fail("WORKER_REQUEST_INVALID","jobId is required");
        if(request.expectedSchemaRegistryDigest!=null) {
            if(!request.expectedSchemaRegistryDigest.matches("[a-f0-9]{64}"))
                return fail("WORKER_SCHEMA_REGISTRY_EXPECTATION_INVALID","The Server supplied an invalid Schema Registry identity");
            String actual;
            try { actual=att.validation.SchemaFiles.registryDigest(); }
            catch(Exception unavailable) {
                return fail("WORKER_SCHEMA_REGISTRY_UNAVAILABLE","The embedded ATT Schema Registry is unavailable; reinstall the matching Local Runtime");
            }
            if(!java.security.MessageDigest.isEqual(request.expectedSchemaRegistryDigest.getBytes(StandardCharsets.US_ASCII),
                    actual.getBytes(StandardCharsets.US_ASCII)))
                return fail("WORKER_SCHEMA_REGISTRY_MISMATCH","The Worker Schema Registry does not match the Server's validated Local Runtime; install the matching Local archive");
        }
        if ("load".equals(request.command)) {
            Thread executionThread = Thread.currentThread();
            Thread control = new Thread(() -> listenForLoadCancellation(controlParser, executionThread), "att-worker-load-control");
            control.setDaemon(true);
            control.start();
        }
        final att.validation.DiagnosticLogContext.Scope diagnosticScope = att.validation.DiagnosticLogContext.bind(
                request.requestId == null ? request.jobId : request.requestId,
                request.registeredPackageId, request.environment,
                request.inspectionSourceRole == null
                        ? sourceSnapshot != null ? sourceSnapshot.sourceRole() : request.expectedExecutionRevisionDigest != null ? "REVISION" : "unknown"
                        : request.inspectionSourceRole,
                request.inspectionSourceRevision == null ? request.expectedExecutionRevisionDigest : request.inspectionSourceRevision,
                (correlation, stage, details) -> {
                    try { emit(WorkerEvent.Type.PROTECTED_DIAGNOSTIC,
                            fields("requestId", correlation == null ? "unavailable" : correlation,
                                    "stage", stage, "details", details)); }
                    catch (Exception emissionFailure) {
                        String safeRequest=correlation!=null&&correlation.matches("[A-Za-z0-9._-]{1,100}")
                                ?correlation:"unavailable";
                        String safeStage=stage!=null&&stage.matches("[A-Za-z0-9_.-]{1,100}")
                                ?stage:"validation.unknown";
                        String safeJob=request.jobId!=null&&request.jobId.matches("[A-Za-z0-9._-]{1,100}")
                                ?request.jobId:"unavailable";
                        String safePackage=request.registeredPackageId!=null
                                &&request.registeredPackageId.matches("[A-Za-z0-9._-]{1,128}")
                                ?request.registeredPackageId:"unavailable";
                        String safeEnvironment=request.environment!=null
                                &&request.environment.matches("[A-Za-z0-9._-]{1,128}")
                                ?request.environment:"unavailable";
                        String failureType=emissionFailure.getClass().getSimpleName();
                        java.io.StringWriter failureBuffer=new java.io.StringWriter();
                        emissionFailure.printStackTrace(new java.io.PrintWriter(failureBuffer));
                        String failureTrace=att.security.SecretProtection.text(
                                DiagnosticSanitizer.redactAbsolutePaths(
                                        DiagnosticSanitizer.redactText(failureBuffer.toString())));
                        if(failureTrace.length()>12000)
                            failureTrace=failureTrace.substring(0,12000)+"\n... diagnostic emission trace truncated ...";
                        System.err.println("ATT protected failure requestId="+safeRequest
                                +" jobId="+safeJob+" packageId="+safePackage
                                +" environment="+safeEnvironment+" stage=diagnostic-event.emit"
                                +" cause="+failureType+" detail="+safeStage+"\n"+failureTrace);
                    }
                });
        long processingStarted=System.nanoTime();
        long buildsBefore=InspectionMetrics.JVM.count(INDEX_BUILD),loadsBefore=InspectionMetrics.JVM.count(CONFIG_LOAD),bytesBefore=InspectionMetrics.JVM.count(READ_BYTES);
        try {
            Map<String,Object> configuration=null;
            if(!"inspect".equals(request.command)&&request.configurationProvenance!=null) {
                configuration=att.server.api.ConfigurationSnapshot.copy(request.configurationProvenance);
                if(!java.util.Objects.equals(request.registeredPackageId,configuration.get("packageId"))||!java.util.Objects.equals(request.environment,configuration.get("environment")))
                    throw new IllegalArgumentException("Approved Package configuration identity is invalid");
                Path root=Paths.get(request.packageRoot).toAbsolutePath().normalize();
                Path config=att.config.RuntimeConfigPath.resolve(path(request.config),root);
                att.config.FrameworkConfigLoader configLoader=new att.config.FrameworkConfigLoader();
                att.config.FrameworkConfig current=sourceSnapshot==null
                        ? configLoader.load(config,att.config.RuntimeConfigPath.root(config),root,request.environment)
                        : configLoader.loadAcceptedExecutionSnapshot(config,att.config.RuntimeConfigPath.root(config),root,request.environment);
                // The Server verified this identity against the full immutable source before it
                // captured the selected execution closure. A retained closure intentionally omits
                // unrelated descriptors, so recomputing the whole-config identity from that
                // reduced tree would reject valid pinned jobs.
                if(sourceSnapshot==null
                        &&!current.effectiveConfiguration().identity().equals(configuration.get("configurationIdentity")))
                    throw new PackageResourceInspector.StaleResourceCursorException();
            }
            OperationResult result=dispatch(request);
            if(sourceSnapshot!=null)sourceSnapshot.verifyUnchanged();
            Map<String,Object> serialized=result instanceof att.api.LoadResult && "load".equals(request.command)
                    ? ((att.api.LoadResult)result).toWorkerMap() : result.toMap();
            if(configuration!=null) {
                Object existingSummary=serialized.get("summary");
                Map<String,Object> summary=existingSummary instanceof Map
                        ?new LinkedHashMap<String,Object>((Map<String,Object>)existingSummary)
                        :new LinkedHashMap<String,Object>();
                summary.put("configuration",configuration);serialized.put("summary",summary);
                String artifact=result.paths().get("configuration");
                if(artifact!=null&&executionOutput!=null) {
                    Path file=Paths.get(artifact).toAbsolutePath().normalize();
                    if(!file.startsWith(executionOutput.toAbsolutePath().normalize())||!"configuration.json".equals(file.getFileName().toString()))
                        throw new IllegalStateException("Configuration artifact is outside managed output");
                    java.nio.file.Files.write(file,att.validation.JsonSupport.write(configuration).getBytes(StandardCharsets.UTF_8));
                }
            }
            if(inspectionDaemon) {
                InspectionMetrics.JVM.record(PROCESSING,System.nanoTime()-processingStarted);
                if("source".equals(request.inspectionAction)||"source-file".equals(request.inspectionAction))
                    InspectionMetrics.JVM.record(SOURCE,System.nanoTime()-processingStarted);
            }
            recordInspectionAggregate(request,processingStarted,buildsBefore,loadsBefore,bytesBefore);
            Map<String,Object> payload=new LinkedHashMap<String,Object>(); payload.put("status",result.status()); payload.put("exitCode",result.exitCode()); payload.put("durationMs",result.durationMs()); payload.put("result",serialized);
            if(sourceSnapshot!=null)sourceSnapshot.verifyUnchanged();
            emitResult(payload);
            return result.exitCode();
        } catch(Exception error) {
            if(sourceSnapshot!=null&&sourceSnapshot.changedDuringExecution())
                error=WorkerSourceSnapshot.sourceChanged(error);
            if(inspectionDaemon)InspectionMetrics.JVM.record(PROCESSING,System.nanoTime()-processingStarted);
            recordInspectionAggregate(request,processingStarted,buildsBefore,loadsBefore,bytesBefore);
            String code="WORKER_EXECUTION_FAILED", message=error.getMessage();
            int exit=3; String status="ERROR";
            if(error instanceof WorkerSourceSnapshot.SourceChangedException) {
                code="WORKER_SOURCE_SNAPSHOT_CHANGED";message=error.getMessage();
            }
            else if(error instanceof att.validation.DiagnosticException) { code=((att.validation.DiagnosticException)error).code(); message=((att.validation.DiagnosticException)error).getMessage(); }
            else if(error instanceof PackageResourceInspector.ResourceNotFoundException) { code="ATT-RESOURCE-NOT-FOUND"; message="Package resource was not found"; }
            else if(error instanceof PackageResourceInspector.ResponseTooLargeException) { code="ATT-RESOURCE-RESPONSE-TOO-LARGE"; message="Package resource response exceeded the configured limit"; }
            else if(error instanceof PackageResourceInspector.ResourceLimitException) { code="ATT-RESOURCE-LIMIT"; message="Package resource inspection exceeded a configured scan limit"; }
            else if(error instanceof PackageResourceInspector.InvalidResourceRootException) { code="ATT-RESOURCE-ROOT-INVALID"; message="A configured Package resource root is invalid or unavailable"; exit=2; status="INVALID"; }
            else if(error instanceof PackageResourceInspector.StaleResourceCursorException
                    &&("run".equals(request.command)||"debug".equals(request.command)||"load".equals(request.command))
                    &&request.expectedExecutionRevisionDigest!=null) { code="ATT-SERVER-DRAFT-STALE"; message="Package content changed after preview; rebuild the draft"; exit=2; status="INVALID"; }
            else if(error instanceof PackageResourceInspector.StaleResourceCursorException) { code="ATT-RESOURCE-CURSOR-STALE"; message="The package resources changed; refresh the Explorer"; }
            else if(error instanceof PackageConfigurationInspector.ResponseTooLargeException) { code="ATT-RESOURCE-RESPONSE-TOO-LARGE"; message="Package configuration response exceeded the configured limit"; }
            else if(error instanceof att.server.api.internal.WorkerInspectionArtifact.TooLargeException) { code="ATT-RESOURCE-RESPONSE-TOO-LARGE"; message="Worker inspection artifact exceeded the configured size limit"; }
            else if(error instanceof PackageConfigurationInspector.ConfigurationLimitException) { code="ATT-RESOURCE-LIMIT"; message="Package configuration inspection exceeded a configured limit"; }
            else if("load".equals(request.command)&&error instanceof att.load.LoadResourcePreparationException) {
                code=loadPreparationCode(error); message=error.getMessage();
            }
            else if(error instanceof IllegalArgumentException) { code="WORKER_REQUEST_INVALID"; exit=2; status="INVALID"; }
            Map<String,Object> diagnostic=fields("code",code,"message",DiagnosticSanitizer.redactAbsolutePaths(DiagnosticSanitizer.redactText(message==null?"ATT operation failed":message)),
                    "outcome","ERROR".equals(status)?att.server.api.LimitOutcome.EXECUTION_ERROR.name():att.server.api.LimitOutcome.SUBMISSION_REJECTED.name(),
                    "stage","ERROR".equals(status)?"execution":"validation");
            if(error instanceof PackageResourceInspector.ResourceLimitException) {
                PackageResourceInspector.ResourceLimitException limited=(PackageResourceInspector.ResourceLimitException)error;
                if(limited.limitName!=null)diagnostic.putAll(att.server.api.LimitDiagnostic.create("ATT-RESOURCE-LIMIT",message,
                        limited.limitName,limited.configuredLimit,limited.observed,"package",att.server.api.LimitOutcome.SUBMISSION_REJECTED,
                        "inspection","Reduce the package scan scope or split the package into bounded units before retrying.",null));
            }
            if(error instanceof PackageConfigurationInspector.ConfigurationLimitException) {
                PackageConfigurationInspector.ConfigurationLimitException limited=(PackageConfigurationInspector.ConfigurationLimitException)error;
                diagnostic.putAll(att.server.api.LimitDiagnostic.create("ATT-RESOURCE-LIMIT",message,
                        limited.limitName,limited.configuredLimit,limited.observed,"package",att.server.api.LimitOutcome.SUBMISSION_REJECTED,
                        "inspection","Reduce configuration inspection scope or split referenced configuration into bounded files before retrying.",null));
            }
            if(error instanceof PackageResourceInspector.InvalidResourceRootException) {
                PackageResourceInspector.InvalidResourceRootException invalid=(PackageResourceInspector.InvalidResourceRootException)error;
                diagnostic.put("summary","A configured Package resource root exists but is invalid or unavailable.");
                diagnostic.put("field",invalid.field());
                diagnostic.put("suggestion","Restore the configured optional directory or correct its Package path, then refresh inspection.");
            }
            if(request.registeredPackageId!=null&&request.registeredPackageId.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}"))
                diagnostic.put("packageId",request.registeredPackageId);
            boolean expectedInspectorFailure=error instanceof IllegalArgumentException
                    ||error instanceof att.validation.DiagnosticException
                    ||error instanceof PackageResourceInspector.ResourceNotFoundException
                    ||error instanceof PackageResourceInspector.ResponseTooLargeException
                    ||error instanceof PackageResourceInspector.ResourceLimitException
                    ||error instanceof PackageResourceInspector.InvalidResourceRootException
                    ||error instanceof PackageResourceInspector.StaleResourceCursorException
                    ||error instanceof PackageConfigurationInspector.ResponseTooLargeException
                    ||error instanceof PackageConfigurationInspector.ConfigurationLimitException
                    ||error instanceof att.server.api.internal.WorkerInspectionArtifact.TooLargeException;
            if(!inspectionDaemon||!expectedInspectorFailure) {
                java.io.StringWriter trace=new java.io.StringWriter();
                error.printStackTrace(new java.io.PrintWriter(trace));
                String protectedTrace=att.security.SecretProtection.text(trace.toString());
                if(protectedTrace.length()>12000)protectedTrace=protectedTrace.substring(0,12000)+"\n... worker trace truncated ...";
                diagnostic.put("protectedCause",protectedTrace);
            }
            if(inspectionDaemon&&"source-operation".equals(request.inspectionAction)) {
                java.io.StringWriter trace=new java.io.StringWriter();
                error.printStackTrace(new java.io.PrintWriter(trace));
                String protectedTrace=att.security.SecretProtection.text(trace.toString());
                if(protectedTrace.length()>12000)protectedTrace=protectedTrace.substring(0,12000)+"\n... worker trace truncated ...";
                diagnostic.put("protectedCause",protectedTrace);
            }
            boolean draftInspection="inspect".equals(request.command)&&(("package-configuration".equals(request.inspectionType)&&"validate".equals(request.inspectionAction))||"debug-input".equals(request.inspectionAction)||"debug-form".equals(request.inspectionAction)
                    ||"quick-load-input".equals(request.inspectionAction)||"quick-load-form".equals(request.inspectionAction)
                    ||"load-templates".equals(request.inspectionAction)||"load-template-compose".equals(request.inspectionAction)
                    ||"quick-load-policy".equals(request.inspectionAction)
                    ||"load-scenario".equals(request.inspectionAction)
                    ||"load-catalog".equals(request.inspectionAction)
                    ||"load-detail".equals(request.inspectionAction)
                    ||"load-source".equals(request.inspectionAction)
                    ||"run-input".equals(request.inspectionAction)
                    ||"native-run-input".equals(request.inspectionAction)
                    ||"native-case-preview".equals(request.inspectionAction)
                    ||"native-suite-input".equals(request.inspectionAction));
            if(draftInspection) {
                String safeMessage=DiagnosticSanitizer.redactText(message==null?"ATT operation failed":message);
                diagnostic.put("summary",safeMessage);
            }
            if(draftInspection&&error instanceof att.validation.DiagnosticException) {
                att.validation.DiagnosticException typed=(att.validation.DiagnosticException)error;
                diagnostic.put("summary",DiagnosticSanitizer.redactText(typed.summary()));
                if(typed.detail()!=null)diagnostic.put("detail",DiagnosticSanitizer.redactText(typed.detail()));
                if(typed.file()!=null)diagnostic.put("file",DiagnosticSanitizer.redactText(typed.file()));
                if(typed.field()!=null)diagnostic.put("field",DiagnosticSanitizer.redactText(typed.field()));
                if(typed.sheet()!=null)diagnostic.put("sheet",DiagnosticSanitizer.redactText(typed.sheet()));
                if(typed.row()!=null)diagnostic.put("row",typed.row());
                if(typed.column()!=null)diagnostic.put("column",typed.column());
                if(typed.suggestion()!=null)diagnostic.put("suggestion",DiagnosticSanitizer.redactText(typed.suggestion()));
                if(typed.source()!=null) {
                    diagnostic.put("sourceFile",DiagnosticSanitizer.redactText(typed.source().file()));
                    diagnostic.put("line",typed.source().line());
                    diagnostic.put("sourceColumn",typed.source().column());
                }
                String resourceId=request.inspectionTargetId==null?request.inspectionResourceId:request.inspectionTargetId;
                if(resourceId!=null)diagnostic.put("resourceId",DiagnosticSanitizer.redactText(resourceId));
            }
            if(loadSampler!=null&&loadSummaryLine==null) loadSummaryLine=loadSampler.finish(status);
            emit(WorkerEvent.Type.DIAGNOSTIC,diagnostic);
            Map<String,Object> failedResult=fields("executionId",null,"status",status,"exitCode",exit);
            if("load".equals(request.command)) {
                failedResult.put("diagnostics",Collections.singletonList(diagnostic));
                failedResult.put("summary",Collections.emptyMap());
                failedResult=att.server.api.LoadTerminalResult.projectOperationResult(failedResult,status,exit);
            }
            emitResult(fields("status",status,"exitCode",exit,"result",failedResult));
            return exit;
        } finally {
            System.out.flush();
            diagnosticScope.close();
        }
    }

    private void listenForLoadCancellation(JsonParser input, Thread executionThread) {
        if(input==null)return;
        try {
            while(input.nextToken()!=null) {
                JsonNode command=mapper.readTree(input);
                if("CANCEL".equals(command.path("type").asText())&&jobId!=null&&jobId.equals(command.path("jobId").asText())) {
                    shutdownCancellationRequested=true;
                    executionThread.interrupt();
                    return;
                }
            }
        } catch(Exception ignored) { /* Closing stdin ends the optional control channel. */ }
    }
    private void closeSourceSnapshot() {
        WorkerSourceSnapshot snapshot=sourceSnapshot;sourceSnapshot=null;
        if(snapshot!=null)try{snapshot.close();}
        catch(Exception cleanup) {
            java.io.StringWriter trace=new java.io.StringWriter();
            cleanup.printStackTrace(new java.io.PrintWriter(trace));
            String protectedTrace=att.security.SecretProtection.text(trace.toString());
            if(protectedTrace.length()>12000)protectedTrace=protectedTrace.substring(0,12000)+"\n... worker trace truncated ...";
            String requestId=currentWorkerRequest==null?null:currentWorkerRequest.requestId;
            if(requestId==null||!requestId.matches("[A-Za-z0-9._-]{1,100}"))requestId="unavailable";
            System.err.println("ATT protected failure requestId="
                    +requestId
                    +" stage=source-snapshot.cleanup\nworkerStackTrace:\n"+protectedTrace);
        }
    }
    private <T extends att.api.AttRequest> T workerRequest(T request) {
        if(sourceSnapshot!=null) request.markAcceptedExecutionSnapshot();
        return request;
    }
    private OperationResult dispatch(WorkerRequest r) throws Exception {
        if(r.packageRoot==null||r.packageRoot.trim().isEmpty()) throw new IllegalArgumentException("packageRoot is required");
        Path root=Paths.get(r.packageRoot).toAbsolutePath().normalize();
        Path config=path(r.config); Path output=path(r.outputDirectory);
        executionOutput=output==null?null:(output.isAbsolute()?output:root.resolve(output)).normalize();
        AttService service=new DefaultAttService();
        if("run".equals(r.command)&&r.expectedExecutionRevisionDigest!=null) verifyRevision(root,config,r);
        if("run".equals(r.command)&&r.nativeSuiteDefinitionIds!=null) {
            if(r.nativeSuiteQualifiedCaseIds==null||r.nativeSuiteQualifiedCaseIds.isEmpty()
                    ||r.nativeSuiteSourcePaths==null||r.registeredPackageId==null)
                throw new IllegalArgumentException("Native Suite RUN is missing its server-validated selection or source identity");
            Map<String,Object> pinned=resolveNativeSuiteInput(r,root,config);
            if(!r.nativeSuiteSourcePaths.equals(pinned.get("sourcePaths")))
                throw new IllegalArgumentException("Native Suite Definition sources do not match the accepted source closure");
            if(!r.nativeSuiteQualifiedCaseIds.equals(pinned.get("selectedQualifiedCaseIds")))
                throw new IllegalArgumentException("Native Suite selection changed after draft validation");
            att.api.NativeSuiteRetryLineage retryLineage=r.nativeSuiteRetry==null?null
                    :att.api.NativeSuiteRetryLineage.fromMap(r.nativeSuiteRetry);
            if(retryLineage!=null&&!r.nativeSuiteQualifiedCaseIds.equals(retryLineage.failedQualifiedCaseIds()))
                throw new IllegalArgumentException("Native Suite retry selection does not match its frozen failed Qualified Case IDs");
            NativeCaseSuiteRunRequest nativeSuiteRequest=new NativeCaseSuiteRunRequest(root,config,r.environment,output,r.runId,
                    r.registeredPackageId,r.nativeSuiteDefinitionIds,r.nativeSuiteQualifiedCaseIds,
                    Collections.<String>emptyList(),Collections.<String>emptyList(),false,false,bool(r.dryRun),bool(r.failFast),
                    retryLineage,event -> emitRunExecution(event,r.diagnosticMode));
            return service.runNativeCaseSuite(workerRequest(nativeSuiteRequest));
        }
        if("run".equals(r.command)&&r.nativeCaseDefinitionId!=null) {
            if(r.nativeResolvedCaseIds==null||r.nativeResolvedCaseIds.isEmpty()||r.nativeCaseSourcePath==null)
                throw new IllegalArgumentException("Native Case RUN is missing its server-validated selection or source identity");
            Map<String,Object> pinned=resolveNativeRunInput(r,root,config);
            if(!r.nativeCaseSourcePath.equals(pinned.get("sourcePath")))
                throw new IllegalArgumentException("Native Case RUN Definition source does not match the accepted source closure");
            NativeCaseRunRequest nativeCaseRequest=new NativeCaseRunRequest(root,config,r.environment,output,r.runId,
                    r.registeredPackageId,r.nativeCaseDefinitionId,r.nativeResolvedCaseIds,bool(r.dryRun),bool(r.failFast),
                    event -> emitRunExecution(event,r.diagnosticMode));
            return service.runNativeCases(workerRequest(nativeCaseRequest));
        }
        if("run".equals(r.command)&&r.target!=null) {
            Map<String,Object> t=requiredTarget(r);
            DebugRequest targetRunRequest=new DebugRequest(root,config,r.environment,output,r.runId,text(t,"type"),text(t,"id"),path(r.debugInput),false,event -> emitRunExecution(event,r.diagnosticMode),r.debugId,r.overrides,false,null,r.inlineDebugInput);
            return service.debug(workerRequest(targetRunRequest));
        }
        if("run".equals(r.command)) {
            RunRequest runRequest=new RunRequest(root,config,r.environment,output,r.runId,paths(r.suites),path(r.suiteDirectory),set(r.caseIds),set(r.tags),set(r.excludeTags),bool(r.all),bool(r.rerunFailed),bool(r.dryRun),bool(r.failFast),null,"reject",false,event -> emitRunExecution(event,r.diagnosticMode));
            return service.run(workerRequest(runRequest));
        }
        if("debug".equals(r.command)) { Map<String,Object> t=requiredTarget(r);
            if(r.expectedExecutionRevisionDigest!=null) verifyRevision(root,config,r);
            DebugRequest debugRequest=new DebugRequest(root,config,r.environment,output,r.runId,text(t,"type"),text(t,"id"),path(r.debugInput),bool(r.unsafeFailureDetails),event -> emitExecution(event),r.debugId,r.overrides,false,null,r.inlineDebugInput);
            return service.debug(workerRequest(debugRequest)); }
        if("load".equals(r.command)) { Map<String,Object> t=r.target==null?Collections.<String,Object>emptyMap():r.target; Map<String,String> l=r.load==null?Collections.<String,String>emptyMap():r.load;
            final CheckpointProjection checkpoints = new CheckpointProjection(executionOutput, r.runId);
            loadSampler=new att.load.LoadConsoleSampler(r.runId,5000L,1000L,null,(line,progress) -> { try { checkpoints.addTo(progress); emit(WorkerEvent.Type.PROGRESS, fields("console",line,"phase","PROGRESS","loadProgress",progress)); } catch(Exception error) { throw new IllegalStateException(error); } });
            att.load.LoadEventListener observer = new att.load.LoadEventListener() {
                @Override public void onEvent(att.load.LoadEvent event) { try {
                    checkpoints.observeRunId(event.runId());
                    String start=loadSampler.startLine(event.model(), event.runId());
                    if(start!=null) emit(WorkerEvent.Type.PROGRESS, fields("console", start, "runId", event.runId(), "phase", "START"));
                    Map<String,Object> payload=event.toMap(root);
                    String line=loadSampler.onEvent(event);
                    if(line!=null) {
                        payload.put("console", line);
                        if(line.startsWith("[LOAD] PROGRESS ")) { Map<String,Object> progress=loadSampler.snapshot(); checkpoints.addTo(progress); payload.put("loadProgress",progress); }
                    }
                    emit(WorkerEvent.Type.PROGRESS, payload);
                } catch(Exception error) { throw new IllegalStateException(error); } }
                @Override public void onPreparationEvent(Map<String,Object> event) { try {
                    String loadEvent=String.valueOf(event.get("event"));
                    if ("LOAD_START".equals(loadEvent)) {
                        checkpoints.observeRunId(String.valueOf(event.get("runId")));
                        loadSampler.observePreparedStart(String.valueOf(event.get("model")), String.valueOf(event.get("runId")), String.valueOf(event.get("phase")));
                    }
                    Map<String,Object> payload=new java.util.LinkedHashMap<String,Object>(event);
                    payload.put("loadEvent", loadEvent);
                    payload.put("phase", "PREPARATION");
                    emit(WorkerEvent.Type.PROGRESS, payload);
                } catch(Exception error) { throw new IllegalStateException(error); } }
            };
            att.api.OperationResult loadResult;
            try {
            if(r.inlineLoadScenario!=null) {
                if(r.expectedExecutionRevisionDigest!=null) verifyRevision(root,config,r);
                att.load.LoadScenario parsed=new att.load.LoadScenarioLoader(root).loadInline(r.inlineLoadScenario);
                LoadRequest inlineLoadRequest=new LoadRequest(root,config,r.environment,output,r.runId,null,null,null,
                        null,null,null,null,null,null,null,null,null,r.overrides,observer,parsed,false);
                loadResult=service.load(workerRequest(inlineLoadRequest));
            } else {
                LoadRequest loadRequest=new LoadRequest(root,config,r.environment,output,r.runId,path(r.scenario),optionalText(t,"type"),optionalText(t,"id"),l.get("users"),l.get("arrivalRate"),l.get("warmup"),l.get("rampUp"),l.get("duration"),l.get("rampDown"),l.get("thinkTime"),l.get("maxConcurrent"),l.get("overloadPolicy"),r.overrides,observer);
                loadResult=service.load(workerRequest(loadRequest));
            }
            } finally { checkpoints.close(); }
            loadSummaryLine=loadSampler.finish(loadResult.status());
            return loadResult; }
        if("validate".equals(r.command)) return service.validate(new ValidateRequest(root,config,r.environment,
                output,paths(r.suites),path(r.suiteDirectory),set(r.caseIds),set(r.tags),set(r.excludeTags),
                bool(r.all),r.validationScope));
        if("snapshot".equals(r.command)) return service.snapshot(new SnapshotRequest(root,config,r.environment,paths(r.suites),path(r.suiteDirectory),set(r.caseIds),bool(r.all)));
        if("inspect".equals(r.command)) {
            if("source-operation".equals(r.inspectionAction)) return executeSourceOperation(r,root,config);
            if("cli-validation".equals(r.inspectionAction)) return validateVNext(r,root,config);
            if("native-case-preview".equals(r.inspectionAction)) return previewNativeTestCase(r,root,config);
            if ("package-configuration".equals(r.inspectionType)) {
                att.resource.PackageManifestInspector manifest = new att.resource.PackageManifestInspector(root, config, !Boolean.FALSE.equals(r.redactionEnabled), r.sensitivePaths, r.sensitiveFieldPatterns);
                Map<String,Object> inspected = "validate".equals(r.inspectionAction)
                        ? manifest.validateCandidate(r.packageManifestSource, r.environment)
                        : "source".equals(r.inspectionAction) ? resourceInspector(root, config, r).inspectPackageFileSource("package.yaml", null)
                        : manifest.inspect(r.inspectionAction, r.environment);
                if("resolve".equals(r.inspectionAction))
                    inspected.put("packageRevision",resourceInspector(root,config,r).executionRevisionDigest());
                if("source".equals(r.inspectionAction)) {
                    Map<String,Object> metadata=manifest.inspect("declared",r.environment);
                    inspected.put("manifestDigest",metadata.get("manifestDigest"));inspected.put("present",metadata.get("present"));
                }
                return new OperationResult(null,"PASS",0,0,Collections.<att.validation.Diagnostic>emptyList(),
                        Collections.<String,String>emptyMap(),Collections.<String,Object>singletonMap("inspection",inspected));
            }
            if("configuration".equals(r.inspectionType)) {
                int maxResponseBytes = r.maxResponseBytes == null ? 262144 : r.maxResponseBytes;
                Map<String,Object> inspected;
                if ("files".equals(r.inspectionAction)) {
                    PackageConfigurationFileInspector files = new PackageConfigurationFileInspector(RuntimeConfigPath.root(config),
                            new java.util.HashSet<>(r.safeTextSources == null ? Collections.emptyList() : r.safeTextSources),
                            r.maxSourceBytes == null ? 65536 : r.maxSourceBytes, maxResponseBytes,
                            !Boolean.FALSE.equals(r.sourceBrowsingEnabled),r.sourceBrowsingPolicy,r.sourceDenyGlobs);
                    inspected = files.list(r.inspectionPath, r.inspectionQuery,
                            r.inspectionOffset == null ? 0 : r.inspectionOffset,
                            r.inspectionLimit == null ? 50 : r.inspectionLimit);
                } else if ("source".equals(r.inspectionAction)) {
                    inspected = resourceInspector(RuntimeConfigPath.root(config), config, r).inspectPackageFileSource(r.inspectionPath, r.inspectionOrigin,r.inspectionReferenceId);
                } else {
                    PackageConfigurationInspector inspector = new PackageConfigurationInspector(root, config,
                            maxResponseBytes, Boolean.TRUE.equals(r.redactionEnabled), r.sensitivePaths, r.sensitiveFieldPatterns,
                            Boolean.TRUE.equals(r.inspectionIncludeAllFields));
                    if(Boolean.TRUE.equals(r.inspectionSharedConfiguration))inspector.forSharedRuntime();
                    else if("testdata".equals(r.inspectionSection)||"testdata-records".equals(r.inspectionAction))inspector.forPackageTestdata();
                    else inspector.forSharedRuntime();
                    if(inspectionDaemon)inspector.withSnapshots(configurationSnapshots,att.server.api.internal.InspectionRefreshIdentity.context(root,r));
                    inspected = inspector.inspect(r.inspectionAction,
                            r.inspectionEnvironment, r.inspectionOtherEnvironment, r.inspectionSection,
                            r.inspectionOffset == null ? 0 : r.inspectionOffset,
                            r.inspectionLimit == null ? 0 : r.inspectionLimit,
                            Boolean.TRUE.equals(r.inspectionIncludeInherited),
                            "preview-generated".equals(r.inspectionQuery),
                            "effective".equals(r.inspectionAction) ? r.inspectionQuery : null);
                }
                return new OperationResult(null,"PASS",0,0,Collections.<att.validation.Diagnostic>emptyList(),
                        Collections.<String,String>emptyMap(),Collections.<String,Object>singletonMap("inspection",inspected));
            }
            PackageResourceInspector inspector = resourceInspector(root, config, r);
            if("run-input".equals(r.inspectionAction)) {
                String revision=inspector.executionRevisionDigest();
                OperationResult validated=service.validate(new ValidateRequest(root,config,r.environment,paths(r.suites),path(r.suiteDirectory),set(r.caseIds),set(r.tags),set(r.excludeTags),bool(r.all),"selected"));
                if(validated.exitCode()!=0) {
                    for(att.validation.Diagnostic diagnostic:validated.diagnostics()) {
                        Map<String,Object> value=diagnostic.toMap();
                        value.put("outcome",att.server.api.LimitOutcome.SUBMISSION_REJECTED.name());value.put("stage","validation");
                        emit(WorkerEvent.Type.DIAGNOSTIC,value);
                    }
                    return validated;
                }
                if(r.caseIds!=null&&!r.caseIds.isEmpty()) {
                    OperationResult identities=validated;
                    if(r.tags!=null&&!r.tags.isEmpty()||r.excludeTags!=null&&!r.excludeTags.isEmpty())
                        identities=service.validate(new ValidateRequest(root,config,r.environment,paths(r.suites),path(r.suiteDirectory),set(r.caseIds),Collections.<String>emptySet(),Collections.<String>emptySet(),bool(r.all),"selected"));
                    Object resolved=identities.summary().get("selectedCaseIds");
                    if(!(resolved instanceof List)||!new java.util.HashSet<Object>((List<?>)resolved).containsAll(r.caseIds))
                        throw new IllegalArgumentException("RUN includes Case IDs that do not exist in the selected suites");
                }
                inspector.verifyRevision(revision);
                Map<String,Object> inspected=new LinkedHashMap<String,Object>(validated.summary());
                inspected.put("revisionDigest",revision);
                return new OperationResult(null,"PASS",0,0,validated.diagnostics(),Collections.<String,String>emptyMap(),Collections.<String,Object>singletonMap("inspection",inspected));
            }
            if("native-run-input".equals(r.inspectionAction)) {
                String revision=inspector.executionRevisionDigest();
                Map<String,Object> inspected=resolveNativeRunInput(r,root,config);
                Map<?,?> firstCase=(Map<?,?>)((List<?>)inspected.get("cases")).get(0);
                String flowId=String.valueOf(firstCase.get("flowId"));
                ValidateResult flowValidation=service.validateSelectedResource(new ValidateRequest(root,config,r.environment,
                        Collections.<Path>emptyList(),null,Collections.<String>emptySet(),Collections.<String>emptySet(),
                        Collections.<String>emptySet(),false,"selected-resource"),"flow",flowId);
                inspector.verifyRevision(revision);
                if(flowValidation.exitCode()!=0) {
                    for(att.validation.Diagnostic diagnostic:flowValidation.diagnostics()) {
                        Map<String,Object> value=diagnostic.toMap();
                        value.put("outcome",att.server.api.LimitOutcome.SUBMISSION_REJECTED.name());
                        value.put("stage","validation");
                        emit(WorkerEvent.Type.DIAGNOSTIC,value);
                    }
                    return flowValidation;
                }
                inspected.put("revisionDigest",revision);
                return new OperationResult(null,"PASS",0,0,Collections.<att.validation.Diagnostic>emptyList(),
                        Collections.<String,String>emptyMap(),Collections.<String,Object>singletonMap("inspection",inspected));
            }
            if("native-suite-input".equals(r.inspectionAction)) {
                String revision=inspector.executionRevisionDigest();
                Map<String,Object> inspected=resolveNativeSuiteInput(r,root,config);
                java.util.Set<String> flowIds=new java.util.LinkedHashSet<String>();
                for(Object value:(List<?>)inspected.get("cases")) {
                    Map<?,?> item=(Map<?,?>)value;flowIds.add(String.valueOf(item.get("flowId")));
                }
                for(String flowId:flowIds) {
                    ValidateResult flowValidation=service.validateSelectedResource(new ValidateRequest(root,config,r.environment,
                            Collections.<Path>emptyList(),null,Collections.<String>emptySet(),Collections.<String>emptySet(),
                            Collections.<String>emptySet(),false,"selected-resource"),"flow",flowId);
                    if(flowValidation.exitCode()!=0) {
                        for(att.validation.Diagnostic diagnostic:flowValidation.diagnostics()) {
                            Map<String,Object> value=diagnostic.toMap();
                            value.put("outcome",att.server.api.LimitOutcome.SUBMISSION_REJECTED.name());
                            value.put("stage","validation");emit(WorkerEvent.Type.DIAGNOSTIC,value);
                        }
                        return flowValidation;
                    }
                }
                inspector.verifyRevision(revision);inspected.put("revisionDigest",revision);
                return new OperationResult(null,"PASS",0,0,Collections.<att.validation.Diagnostic>emptyList(),
                        Collections.<String,String>emptyMap(),Collections.<String,Object>singletonMap("inspection",inspected));
            }
            if("revision".equals(r.inspectionAction)) {
                Map<String,String> revisions=inspector.sourceRevisionDigests(r.expectedExecutionRevisionDigest);
                Map<String,Object> result=new LinkedHashMap<String,Object>();
                result.put("revisionDigest",revisions.get("executionRevisionDigest"));
                result.putAll(revisions);
                return new OperationResult(null,"PASS",0,0,Collections.<att.validation.Diagnostic>emptyList(),
                        Collections.<String,String>emptyMap(),Collections.<String,Object>singletonMap("inspection",result));
            }
            if("validation-revision".equals(r.inspectionAction)) {
                String revision=inspector.validationSourceRevisionDigest(r.registeredPackageId!=null);
                return new OperationResult(null,"PASS",0,0,Collections.<att.validation.Diagnostic>emptyList(),
                        Collections.<String,String>emptyMap(),Collections.<String,Object>singletonMap("inspection",Collections.<String,Object>singletonMap("sourceRevision",revision)));
            }
            if("prewarm-eligibility".equals(r.inspectionAction)) {
                return new OperationResult(null,"PASS",0,0,Collections.<att.validation.Diagnostic>emptyList(),
                        Collections.<String,String>emptyMap(),Collections.<String,Object>singletonMap("inspection",inspector.prewarmEligibility()));
            }
            if("debug-form".equals(r.inspectionAction)) {
                Map<String,Object> inspected=inspector.inspectDebugForm(r.inspectionType,r.inspectionResourceId,r.expectedExecutionRevisionDigest);
                return new OperationResult(null,"PASS",0,0,Collections.<att.validation.Diagnostic>emptyList(),
                        Collections.<String,String>emptyMap(),Collections.<String,Object>singletonMap("inspection",inspected));
            }
            if("debug-input".equals(r.inspectionAction)) {
                Map<String,Object> inspected=inspector.validateDebugInput(r.inspectionType,r.inspectionTargetId,r.inlineDebugInput);
                return new OperationResult(null,"PASS",0,0,Collections.<att.validation.Diagnostic>emptyList(),
                        Collections.<String,String>emptyMap(),Collections.<String,Object>singletonMap("inspection",inspected));
            }
            if("quick-load-form".equals(r.inspectionAction)) {
                Map<String,Object> inspected=inspector.inspectQuickLoadForm(r.inspectionType,r.inspectionResourceId,
                        r.loadModel,r.expectedExecutionRevisionDigest);
                return new OperationResult(null,"PASS",0,0,Collections.<att.validation.Diagnostic>emptyList(),
                        Collections.<String,String>emptyMap(),Collections.<String,Object>singletonMap("inspection",inspected));
            }
            if("quick-load-input".equals(r.inspectionAction)) {
                Map<String,Object> inspected=inspector.validateQuickLoadInput(r.inspectionType,r.inspectionTargetId,
                        r.loadModel,r.inlineLoadInput,r.loadOverrides,r.workloadExecution,r.quickLoadTestdata);
                return new OperationResult(null,"PASS",0,0,Collections.<att.validation.Diagnostic>emptyList(),
                        Collections.<String,String>emptyMap(),Collections.<String,Object>singletonMap("inspection",inspected));
            }
            if("quick-load-policy".equals(r.inspectionAction)) {
                Map<String,Object> inspected=inspector.inspectQuickLoadPolicy(r.loadModel,r.inspectionPath);
                return new OperationResult(null,"PASS",0,0,Collections.<att.validation.Diagnostic>emptyList(),
                        Collections.<String,String>emptyMap(),Collections.<String,Object>singletonMap("inspection",inspected));
            }
            if("load-templates".equals(r.inspectionAction) || "load-template-compose".equals(r.inspectionAction)) {
                Map<String,Object> inspected="load-templates".equals(r.inspectionAction)
                        ? inspector.inspectLoadTemplates(r.inspectionQuery, r.inspectionOffset==null?0:r.inspectionOffset,
                                r.inspectionLimit==null?50:r.inspectionLimit)
                        : inspector.composeLoadTemplate(r.inlineLoadScenario);
                return new OperationResult(null,"PASS",0,0,Collections.<att.validation.Diagnostic>emptyList(),
                        Collections.<String,String>emptyMap(),Collections.<String,Object>singletonMap("inspection",inspected));
            }
            if("load-scenario".equals(r.inspectionAction)) {
                String validationSourceRevisionBefore=null;
                if(r.inspectionPath!=null)try {
                    validationSourceRevisionBefore=inspector.validationSourceRevisionDigest(r.registeredPackageId!=null);
                } catch(Exception unavailable) { /* Validation can finish, but its source applicability must remain unverified. */ }
                Map<String,Object> inspected=r.inspectionPath==null
                        ?inspector.validateLoadScenario(r.inlineLoadScenario)
                        :inspector.validateLoadScenarioFile(r.inspectionPath);
                if(r.inspectionPath!=null&&validationSourceRevisionBefore!=null
                        &&validationSourceRevisionBefore.matches("[a-f0-9]{64}"))try {
                    String validationSourceRevisionAfter=inspector.validationSourceRevisionDigest(r.registeredPackageId!=null);
                    if(validationSourceRevisionBefore.equals(validationSourceRevisionAfter))
                        inspected.put("validationSourceRevision",validationSourceRevisionBefore);
                } catch(Exception unavailable) { /* Do not attach a currentness claim when source identity is unavailable. */ }
                return new OperationResult(null,"PASS",0,0,Collections.<att.validation.Diagnostic>emptyList(),
                        Collections.<String,String>emptyMap(),Collections.<String,Object>singletonMap("inspection",inspected));
            }
            if("load-catalog".equals(r.inspectionAction)) {
                Map<String,Object> inspected=inspector.inspectLoadCatalog(r.inspectionQuery,
                        r.inspectionOffset==null?0:r.inspectionOffset,r.inspectionLimit==null?50:r.inspectionLimit,r.expectedExecutionRevisionDigest);
                return new OperationResult(null,"PASS",0,0,Collections.<att.validation.Diagnostic>emptyList(),
                        Collections.<String,String>emptyMap(),Collections.<String,Object>singletonMap("inspection",inspected));
            }
            if("load-detail".equals(r.inspectionAction)) {
                Map<String,Object> inspected=inspector.inspectLoadCatalogDetail(r.inspectionPath,r.expectedExecutionRevisionDigest);
                return new OperationResult(null,"PASS",0,0,Collections.<att.validation.Diagnostic>emptyList(),
                        Collections.<String,String>emptyMap(),Collections.<String,Object>singletonMap("inspection",inspected));
            }
            if("load-source".equals(r.inspectionAction)) {
                Map<String,Object> inspected=inspector.inspectLoadSource(r.inspectionPath);
                return new OperationResult(null,"PASS",0,0,Collections.<att.validation.Diagnostic>emptyList(),
                        Collections.<String,String>emptyMap(),Collections.<String,Object>singletonMap("inspection",inspected));
            }
            Map<String,Object> inspected = inspector.inspect(r.inspectionAction, r.inspectionType,
                    r.inspectionResourceId, r.inspectionQuery,
                    r.inspectionOffset == null ? 0 : r.inspectionOffset,
                    r.inspectionLimit == null ? 50 : r.inspectionLimit,
                    r.expectedExecutionRevisionDigest,r.inspectionOrigin,
                    r.inspectionSort == null ? "name" : r.inspectionSort,
                    r.inspectionDirection == null ? "asc" : r.inspectionDirection);
            return new OperationResult(null,"PASS",0,0,Collections.<att.validation.Diagnostic>emptyList(),
                    Collections.<String,String>emptyMap(),Collections.<String,Object>singletonMap("inspection",inspected));
        }
        throw new IllegalArgumentException("Unsupported Worker command: "+r.command);
    }

    private OperationResult executeSourceOperation(WorkerRequest request, Path packageRoot, Path configFile)
            throws Exception {
        if (!inspectionDaemon || request == null || request.sourceOperation == null
                || request.sourceOperationArtifactDirectory == null)
            throw new IllegalArgumentException("Internal source operation is unavailable");
        Path packagePath = packageRoot.toAbsolutePath().normalize();
        Path config = configFile.toAbsolutePath().normalize();
        Path runtime = RuntimeConfigPath.root(config);
        Path artifactDirectory = Paths.get(request.sourceOperationArtifactDirectory);
        if (!artifactDirectory.isAbsolute()) throw new IllegalArgumentException("Inspection artifact directory is invalid");
        artifactDirectory = artifactDirectory.normalize();

        byte[] resultBytes;
        byte[] payload = null;
        String operation = request.sourceOperation;
        String installedSchemaDigest = att.validation.SchemaFiles.registryDigest();
        if (request.sourceOperationExpectedSchemaRegistryDigest != null
                && !request.sourceOperationExpectedSchemaRegistryDigest.equals(installedSchemaDigest))
            throw new att.validation.DiagnosticException("ATT-SOURCE-SCHEMA-IDENTITY-MISMATCH",
                    "The matching Local Engine schema identity changed.", null, null, null, null,
                    null, null, null, null, null, null);
        if ("candidate-package".equals(operation)) {
            requireCandidateValidationIdentity(request,true);
            att.server.api.source.SourceManagementContracts.CandidateValidation result =
                    new att.validation.SourceCandidateValidator().validatePackage(packagePath, config, runtime,
                            request.sourceOperationPackageId, request.sourceOperationRevisions,
                            request.sourceOperationValidationFingerprint);
            resultBytes = mapper.writeValueAsBytes(result);
        } else if ("candidate-central".equals(operation)) {
            requireCandidateValidationIdentity(request,false);
            Path baseline = request.sourceOperationBaselineConfigPath == null ? null
                    : requiredOperationPath(request.sourceOperationBaselineConfigPath,"Central Config baseline");
            att.validation.SourceCandidateValidator validator=new att.validation.SourceCandidateValidator();
            att.server.api.source.SourceManagementContracts.CandidateValidation result = baseline==null
                    ?validator.validateCentralConfig(config,runtime,request.sourceOperationRevisions,
                            request.sourceOperationValidationFingerprint)
                    :validator.validateCentralConfig(config,runtime,baseline,request.sourceOperationRevisions,
                            request.sourceOperationValidationFingerprint);
            resultBytes = mapper.writeValueAsBytes(result);
        } else if ("effective-resolution".equals(operation)) {
            requireSourceOperationIdentity(request);
            att.server.api.source.SourceManagementContracts.EffectiveResolution result =
                    new att.validation.SourceCandidateValidator().resolveEffective(
                            request.sourceOperationPackageId, request.sourceOperationEnvironment,
                            packagePath, config, runtime, request.sourceOperationRevisions);
            verifyEffectiveResolution(request, result, null, installedSchemaDigest, packagePath);
            resultBytes = mapper.writeValueAsBytes(result);
        } else if ("testcase-snapshot".equals(operation)) {
            if (request.sourceOperationWorkbookPath == null || request.sourceOperationWorkbookPath.trim().isEmpty())
                throw new IllegalArgumentException("Testcase workbook path is unavailable");
            String workbookPath = request.sourceOperationWorkbookPath;
            Path workbook = packagePath.resolve(workbookPath).normalize();
            if (!workbook.startsWith(packagePath) || !Files.isRegularFile(workbook, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    || Files.isSymbolicLink(workbook))
                throw new IllegalArgumentException("Testcase workbook is unavailable");
            payload = new att.validation.SourceCandidateValidator().generateSnapshot(
                    packagePath, config, runtime, workbookPath);
            Map<String,Object> snapshot = new LinkedHashMap<String,Object>();
            snapshot.put("schemaVersion", "att-source-snapshot/v1");
            snapshot.put("workbookPath", workbookPath);
            snapshot.put("snapshotBytes", Long.valueOf(payload.length));
            snapshot.put("snapshotSha256", sha256(payload));
            resultBytes = mapper.writeValueAsBytes(snapshot);
        } else if ("execution-source-closure".equals(operation)) {
            // Direct execution admissions may have no prior validation fingerprint.
            // The closure is pinned by the immutable revisions below, and selected-root
            // validation must still produce its specific conflict diagnostic.
            requireSourceOperationIdentity(request, false);
            if (request.sourceOperationEnvironment == null || request.sourceOperationEnvironment.trim().isEmpty())
                throw new IllegalArgumentException("Execution Environment is unavailable");
            if (request.sourceOperationExpectedExecutionRevisionDigest == null
                    || !request.sourceOperationExpectedExecutionRevisionDigest.matches("[a-f0-9]{64}"))
                throw new IllegalArgumentException("Execution source revision is unavailable");
            if (request.sourceOperationExpectedSchemaRegistryDigest == null)
                throw new att.validation.DiagnosticException("ATT-SOURCE-SCHEMA-IDENTITY-MISMATCH",
                        "The matching Local Engine schema identity changed.", null, null, null, null,
                        null, null, null, null, null, null);
            // Use the same configured inspector that produced the accepted execution
            // digest, then verify it again after closure capture. The validator's
            // policy-neutral digest is not the Server's execution revision contract.
            PackageResourceInspector inspector = resourceInspector(packagePath, config, request);
            String beforeRevision = inspector.executionRevisionDigest();
            if (!request.sourceOperationExpectedExecutionRevisionDigest.equals(beforeRevision))
                throw new att.validation.DiagnosticException("ATT-SOURCE-EXECUTION-REVISION-STALE",
                        "The approved Package source revision changed before dependency capture.", null,
                        null, null, null, null, null, null, null, null, null);
            att.validation.ExecutionSourceClosureResolver.Result closure;
            try {
                closure = new att.validation.ExecutionSourceClosureResolver().resolve(
                        request.sourceOperationPackageId, request.environment, packagePath, config,
                        runtime, request.sourceOperationRevisions,
                        request.sourceExecutionSelections == null
                                ? Collections.<att.server.api.WorkerRequest>emptyList()
                                : request.sourceExecutionSelections,
                        request.sourceOperationLoadScenarioPath,
                        request.sourceOperationInlineLoadScenario);
            } catch (att.validation.SourceCandidateValidator.UnresolvedExecutionRootException missing) {
                String detail=missing.getMessage();
                for(Throwable cause=missing.getCause();cause!=null;cause=cause.getCause()) {
                    String causeMessage=cause.getMessage();
                    if(causeMessage!=null&&causeMessage.startsWith("Package resource not found:")) {
                        String safe=att.core.PathPresentation.displayDiagnosticText(
                                att.security.SecretProtection.text(causeMessage),packagePath);
                        detail=detail+"; "+safe;
                        break;
                    }
                }
                throw new att.validation.DiagnosticException("ATT-SOURCE-EXECUTION-ROOT-MISSING",
                        "A selected execution source is unavailable.", detail, null, null, null,
                        null, null, null, null, "Restore the selected source or choose a valid execution target.", missing);
            }
            if (request.sourceOperationExpectedConfigurationIdentity == null
                    || !request.sourceOperationExpectedConfigurationIdentity.equals(closure.configurationIdentity))
                throw att.validation.DiagnosticException.of("ATT-SOURCE-EXECUTION-REVISION-STALE",
                        "The accepted effective Config identity changed before dependency capture.", null,
                        "Refresh the accepted source and retry the execution.");
            att.server.api.source.SourceManagementContracts.EffectiveResolution resolution = closure.resolution;
            verifyEffectiveResolution(request, resolution, request.sourceOperationExpectedExecutionRevisionDigest,
                    installedSchemaDigest, packagePath);
            if (!resolution.complete)
                throw att.validation.DiagnosticException.of("ATT-SOURCE-CLOSURE-INCOMPLETE",
                        "The selected execution dependency closure could not be captured completely.", null,
                        "Resolve the reported source dependencies before accepting this execution.");
            verifySourceOperationRevision(inspector, beforeRevision);
            Map<String,Object> closureResult = new LinkedHashMap<String,Object>();
            closureResult.put("resolution", resolution);
            closureResult.put("sourcePaths", closure.sourcePaths);
            resultBytes = mapper.writeValueAsBytes(closureResult);
            payload = closure.compiledPlans();
        } else {
            throw new IllegalArgumentException("Unsupported internal source operation");
        }

        Map<String,Object> artifact = att.server.api.internal.WorkerInspectionArtifact.write(
                artifactDirectory, resultBytes, payload);
        Map<String,Object> inspection = new LinkedHashMap<String,Object>();
        inspection.put("sourceOperationArtifact", artifact);
        Map<String,Object> summary = new LinkedHashMap<String,Object>();
        summary.put("inspection", inspection);
        return new OperationResult(null, "PASS", 0, 0, Collections.<att.validation.Diagnostic>emptyList(),
                Collections.<String,String>emptyMap(), summary);
    }

    private static void requireSourceOperationIdentity(WorkerRequest request) {
        requireSourceOperationIdentity(request, true);
    }

    private static void requireSourceOperationIdentity(WorkerRequest request, boolean requireFingerprint) {
        if (request.sourceOperationPackageId == null || request.sourceOperationPackageId.trim().isEmpty()
                || request.sourceOperationRevisions == null
                || requireFingerprint && request.sourceOperationValidationFingerprint == null
                || request.sourceOperationValidationFingerprint != null
                && !request.sourceOperationValidationFingerprint.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("Internal source operation identity is invalid");
    }

    private static void requireCandidateValidationIdentity(WorkerRequest request,boolean packageCandidate) {
        if (request.sourceOperationRevisions == null || request.sourceOperationValidationFingerprint == null
                || !request.sourceOperationValidationFingerprint.matches("[a-f0-9]{64}")
                || packageCandidate && (request.sourceOperationPackageId == null
                || request.sourceOperationPackageId.trim().isEmpty()))
            throw new IllegalArgumentException("Internal candidate validation identity is invalid");
    }

    private static Path requiredOperationPath(String value, String label) throws IOException {
        if (value == null || value.trim().isEmpty()) throw new IOException(label + " is unavailable");
        Path path = Paths.get(value).toAbsolutePath().normalize();
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS))
            throw new IOException(label + " is unavailable");
        return path;
    }

    private static void verifyEffectiveResolution(WorkerRequest request,
            att.server.api.source.SourceManagementContracts.EffectiveResolution resolution,
            String expectedExecutionRevision, String expectedSchemaDigest, Path packageRoot) throws Exception {
        if (resolution == null || !request.sourceOperationPackageId.equals(resolution.packageId)
                || request.sourceOperationEnvironment != null
                && !request.sourceOperationEnvironment.equals(resolution.environment)
                || resolution.revisions == null)
            throw new IOException("Worker source operation returned an inconsistent identity");
        if (request.sourceOperationExpectedManifestDigest != null) {
            String actualManifestDigest = att.config.PackageConfig.load(packageRoot).digest();
            if (!request.sourceOperationExpectedManifestDigest.equals(actualManifestDigest)
                    || resolution.revisions.manifest == null
                    || !actualManifestDigest.equals(resolution.revisions.manifest.revision))
                throw att.validation.DiagnosticException.of("ATT-SOURCE-EXECUTION-REVISION-STALE",
                        "The accepted Package Manifest identity changed before dependency capture.", null,
                        "Refresh the accepted source and retry the execution.");
        }
        if (request.sourceOperationExpectedEffectiveFingerprint != null
                && !request.sourceOperationExpectedEffectiveFingerprint.equals(resolution.effectiveFingerprint))
            throw att.validation.DiagnosticException.of("ATT-SOURCE-EXECUTION-REVISION-STALE",
                    "The accepted effective configuration fingerprint changed before dependency capture.", null,
                    "Refresh the accepted source and retry the execution.");
        if (expectedSchemaDigest != null && (resolution.revisions.engineSchema == null
                || !expectedSchemaDigest.equals(resolution.revisions.engineSchema.revision)))
            throw att.validation.DiagnosticException.of("ATT-SOURCE-SCHEMA-IDENTITY-MISMATCH",
                    "The matching Local Engine schema identity changed.", null,
                    "Install the Local runtime matching the Server before retrying.");
        if (expectedExecutionRevision != null && (resolution.revisions.executionRevisionDigest == null
                || !expectedExecutionRevision.equals(resolution.revisions.executionRevisionDigest.revision)))
            throw att.validation.DiagnosticException.of("ATT-SOURCE-EXECUTION-REVISION-STALE",
                    "The approved Package execution revision changed before dependency capture.", null,
                    "Refresh the accepted source and retry the execution.");
    }

    static void verifySourceOperationRevision(PackageResourceInspector inspector, String expectedRevision)
            throws Exception {
        try {
            inspector.verifyRevision(expectedRevision);
        } catch (PackageResourceInspector.StaleResourceCursorException stale) {
            throw att.validation.DiagnosticException.wrap("ATT-SOURCE-EXECUTION-REVISION-STALE",
                    "The approved Package source revision changed during dependency capture.", stale, null, null,
                    "Refresh the accepted source and retry the execution.");
        }
    }

    private static String sha256(byte[] bytes) throws Exception {
        byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder value = new StringBuilder(digest.length * 2);
        for (byte item : digest) value.append(String.format(java.util.Locale.ROOT, "%02x", item & 0xff));
        return value.toString();
    }

    private OperationResult previewNativeTestCase(WorkerRequest request,Path root,Path config) throws Exception {
        String source=request.nativeCasePreviewSource;
        String sourcePath=request.inspectionPath;
        if(source==null||sourcePath==null||source.length()==0)
            throw new IllegalArgumentException("Native Test Case preview requires a source path and candidate YAML");
        if(source.getBytes(StandardCharsets.UTF_8).length>att.testcase.TestCaseDefinitionResolver.MAX_SOURCE_BYTES)
            throw new IllegalArgumentException("Native Test Case Definition source exceeds its size limit");
        if(sourcePath.length()>1024||!sourcePath.equals(sourcePath.trim())||sourcePath.startsWith("/")
                ||sourcePath.indexOf('\\')>=0||sourcePath.contains("//")||sourcePath.matches("^[A-Za-z]:.*")
                ||sourcePath.contains("\u0000")||java.util.Arrays.stream(sourcePath.split("/",-1))
                        .anyMatch(part->part.isEmpty()||".".equals(part)||"..".equals(part))
                ||!sourcePath.endsWith("/testcase.yaml"))
            throw new IllegalArgumentException("Native Test Case preview path must be a safe Package-relative testcase.yaml");
        if(request.registeredPackageId==null||request.registeredPackageId.codePoints().allMatch(Character::isWhitespace))
            throw new IllegalArgumentException("Native Test Case preview requires a registered Package");

        Path selectedConfig=RuntimeConfigPath.resolve(config,root);
        att.config.FrameworkConfig effective=new att.config.FrameworkConfigLoader().loadDiscovery(selectedConfig,
                RuntimeConfigPath.root(selectedConfig),root,request.environment);
        att.resource.PackageResourceResolver resources=new att.resource.PackageResourceResolver(root);
        Path testcaseRoot=effective.testcasesRoot().isAbsolute()?effective.testcasesRoot():root.resolve(effective.testcasesRoot());
        Path safeTestcaseRoot=resources.internalCandidate(testcaseRoot);
        Path candidate=resources.internalCandidate(root.resolve(sourcePath));
        if(!candidate.startsWith(safeTestcaseRoot)||candidate.equals(safeTestcaseRoot)
                ||!"testcase.yaml".equals(candidate.getFileName().toString()))
            throw new IllegalArgumentException("Native Test Case preview path is outside the configured testcase root");
        String logicalPath=resources.packageRoot().relativize(candidate).toString().replace('\\','/');
        if(!sourcePath.equals(logicalPath))
            throw new IllegalArgumentException("Native Test Case preview path must use its canonical Package-relative spelling");

        att.testcase.TestCaseDefinitionResolver resolver=new att.testcase.TestCaseDefinitionResolver(
                att.validation.SchemaFiles.resolve(root,"att-testcase-v1.schema.json"));
        att.testcase.TestCaseDefinitionResolver.Options options=new att.testcase.TestCaseDefinitionResolver.Options(
                att.testcase.TestCaseDefinitionResolver.MAX_RECORDS,att.testcase.TestCaseDefinitionResolver.MAX_PREVIEW_CASES,
                null,()->Thread.currentThread().isInterrupted());
        try {
            att.testcase.TestCaseResolutionResult resolution=resolver.resolve(source,logicalPath,
                    request.registeredPackageId,root,effective.flowRoot(),effective.templatesRoot(),options);
            Map<String,Object> result=new LinkedHashMap<String,Object>();
            result.put("kind","NativeTestCasePreview");result.put("valid",Boolean.TRUE);
            result.put("sourceType",resolution.definition().dataSourceType()==null?"direct":resolution.definition().dataSourceType());
            result.put("sourceReference",resolution.sourceReference());result.put("definitionRevision",resolution.sourceRevision());
            result.put("resolvedCount",Integer.valueOf(resolution.resolvedCount()));
            result.put("selectedCount",Integer.valueOf(resolution.selectedCount()));
            result.put("previewCount",Integer.valueOf(resolution.previewCases().size()));
            result.put("truncated",Boolean.valueOf(resolution.truncated()));
            List<Map<String,Object>> cases=new ArrayList<Map<String,Object>>();
            att.resource.PackageConfigurationInspector projector=new att.resource.PackageConfigurationInspector(root,
                    selectedConfig,request.maxResponseBytes==null?262144:request.maxResponseBytes,
                    !Boolean.FALSE.equals(request.redactionEnabled),request.sensitivePaths,request.sensitiveFieldPatterns);
            String workbookRevision=null;
            for(att.testcase.ResolvedTestCase testCase:resolution.previewCases()) {
                boolean[] redacted=new boolean[]{false};
                Object safeInputs=projector.projectPackageValue(testCase.inputs(),
                        "testcase."+testCase.definitionId()+".cases["+cases.size()+"].inputs",redacted);
                Map<String,Object> item=new LinkedHashMap<String,Object>();
                item.put("qualifiedCaseId",testCase.qualifiedCaseId());item.put("caseId",testCase.caseId());
                item.put("definitionId",testCase.definitionId());item.put("flowId",testCase.flowId());
                item.put("tags",testCase.tags());item.put("inputs",safeInputs);item.put("redacted",Boolean.valueOf(redacted[0]));
                Map<String,Object> provenance=new LinkedHashMap<String,Object>();
                provenance.put("sourceType",testCase.sourceProvenance().sourceType());
                provenance.put("sourceReference",testCase.sourceProvenance().sourceReference());
                if(testCase.sourceRecordId()!=null)provenance.put("recordId",testCase.sourceRecordId());
                if(testCase.recordIndex()!=null)provenance.put("recordIndex",testCase.recordIndex());
                if(testCase.sourceProvenance().sheet()!=null)provenance.put("sheet",testCase.sourceProvenance().sheet());
                if(testCase.sourceProvenance().row()!=null)provenance.put("row",testCase.sourceProvenance().row());
                if(!testCase.sourceProvenance().metadata().isEmpty()) {
                    Map<String,Object> metadata=new LinkedHashMap<String,Object>(testCase.sourceProvenance().metadata());
                    Object revision=metadata.get("workbookSha256");
                    if(workbookRevision==null&&revision instanceof String)workbookRevision=(String)revision;
                    provenance.put("metadata",metadata);
                }
                item.put("provenance",provenance);cases.add(item);
            }
            result.put("cases",cases);
            if(workbookRevision!=null)result.put("workbookRevision",workbookRevision);
            result.put("diagnostics",Collections.emptyList());
            return new OperationResult(null,"PASS",0,0,Collections.<att.validation.Diagnostic>emptyList(),
                    Collections.<String,String>emptyMap(),Collections.<String,Object>singletonMap("inspection",result));
        } catch(att.validation.DiagnosticException invalid) {
            return new OperationResult(null,"PASS",0,0,Collections.<att.validation.Diagnostic>emptyList(),
                    Collections.<String,String>emptyMap(),Collections.<String,Object>singletonMap("inspection",
                    nativeCasePreviewFailure(invalid,root,sourcePath)));
        } catch(IllegalArgumentException invalid) {
            Map<String,Object> diagnostic=new LinkedHashMap<String,Object>();diagnostic.put("code","ATT-TESTCASE-INVALID");
            diagnostic.put("summary",safePreviewText(invalid.getMessage(),root));
            diagnostic.put("file",sourcePath);diagnostic.put("field","definition");
            diagnostic.put("suggestion","Correct the Test Case source and retry Preview / Resolve.");
            Map<String,Object> result=new LinkedHashMap<String,Object>();result.put("kind","NativeTestCasePreview");
            result.put("valid",Boolean.FALSE);result.put("sourceType","invalid");result.put("sourceReference",sourcePath);
            result.put("cases",Collections.emptyList());
            result.put("resolvedCount",Integer.valueOf(0));result.put("selectedCount",Integer.valueOf(0));
            result.put("previewCount",Integer.valueOf(0));result.put("truncated",Boolean.FALSE);
            result.put("diagnostics",Collections.singletonList(diagnostic));
            return new OperationResult(null,"PASS",0,0,Collections.<att.validation.Diagnostic>emptyList(),
                    Collections.<String,String>emptyMap(),Collections.<String,Object>singletonMap("inspection",result));
        }
    }

    private Map<String,Object> nativeCasePreviewFailure(att.validation.DiagnosticException failure,Path root,String fallbackPath) {
        att.validation.DiagnosticException safe=failure.forPackage(root);
        Map<String,Object> diagnostic=new LinkedHashMap<String,Object>();diagnostic.put("code",safe.code());
        diagnostic.put("summary",safePreviewText(safe.summary(),root));
        if(safe.detail()!=null)diagnostic.put("detail",safePreviewText(safe.detail(),root));
        if(safe.file()!=null)diagnostic.put("file",safePreviewText(safe.file(),root));
        if(safe.field()!=null)diagnostic.put("field",safePreviewText(safe.field(),root));
        if(safe.sheet()!=null)diagnostic.put("sheet",safePreviewText(safe.sheet(),root));
        if(safe.row()!=null)diagnostic.put("row",safe.row());
        if(safe.column()!=null)diagnostic.put("column",safe.column());
        if(safe.suggestion()!=null)diagnostic.put("suggestion",safePreviewText(safe.suggestion(),root));
        Map<String,Object> result=new LinkedHashMap<String,Object>();result.put("kind","NativeTestCasePreview");
        result.put("valid",Boolean.FALSE);result.put("sourceType","invalid");result.put("sourceReference",fallbackPath);
        result.put("cases",Collections.emptyList());
        result.put("resolvedCount",Integer.valueOf(0));result.put("selectedCount",Integer.valueOf(0));
        result.put("previewCount",Integer.valueOf(0));result.put("truncated",Boolean.FALSE);
        result.put("diagnostics",Collections.singletonList(diagnostic));return result;
    }

    private String safePreviewText(String value,Path root) {
        String text=DiagnosticSanitizer.redactText(value==null?"Test Case preview failed":value);
        return DiagnosticSanitizer.redactAbsolutePaths(text,root);
    }

    private Map<String,Object> resolveNativeRunInput(WorkerRequest request,Path root,Path config) throws Exception {
        if(request.nativeCaseDefinitionId==null||request.nativeResolvedCaseIds==null
                ||request.nativeResolvedCaseIds.isEmpty()||request.nativeResolvedCaseIds.size()>1000
                ||request.registeredPackageId==null)
            throw new IllegalArgumentException("Native RUN requires a Definition ID and between 1 and 1000 selected Case IDs");
        java.util.LinkedHashSet<String> selectedQualified=new java.util.LinkedHashSet<String>();
        java.util.LinkedHashSet<String> uniqueLocal=new java.util.LinkedHashSet<String>();
        for(String local:request.nativeResolvedCaseIds) {
            if(local==null||local.trim().isEmpty()||local.length()>128||!uniqueLocal.add(local))
                throw new IllegalArgumentException("Native RUN contains an invalid or duplicate selected Case ID");
            selectedQualified.add(request.nativeCaseDefinitionId+"."+local);
        }
        Path selectedConfig=RuntimeConfigPath.resolve(config,root);
        att.config.FrameworkConfig effective=new att.config.FrameworkConfigLoader().loadDiscovery(selectedConfig,
                RuntimeConfigPath.root(selectedConfig),root,request.environment);
        att.testcase.TestCaseDefinitionResolver resolver=new att.testcase.TestCaseDefinitionResolver(
                att.validation.SchemaFiles.resolve(root,"att-testcase-v1.schema.json"));
        att.testcase.TestCaseDefinitionResolver.Options options=new att.testcase.TestCaseDefinitionResolver.Options(
                att.testcase.TestCaseDefinitionResolver.MAX_RECORDS,request.nativeResolvedCaseIds.size(),selectedQualified,
                ()->Thread.currentThread().isInterrupted());
        att.testcase.TestCaseResolutionResult resolution=resolver.resolveByDefinitionId(root,request.registeredPackageId,
                effective.flowRoot(),effective.templatesRoot(),effective.testcasesRoot(),
                request.nativeCaseDefinitionId,options);
        // Native RUN follows S01 Definition/source order for both draft preview and execution.
        // Requested resolvedCaseIds are an unordered exact selection set; they must not reorder fail-fast.
        java.util.List<att.testcase.ResolvedTestCase> selected=resolution.selectedCases();
        if(resolution.truncated()||resolution.selectedCount()!=request.nativeResolvedCaseIds.size()
                ||selected.size()!=request.nativeResolvedCaseIds.size())
            throw new IllegalArgumentException("Native RUN selection could not be resolved completely");
        if(request.nativeCaseSourcePath!=null&&!request.nativeCaseSourcePath.equals(resolution.sourceReference()))
            throw new IllegalArgumentException("Native RUN Definition source changed after draft validation");
        List<String> orderedIds=new ArrayList<String>();
        List<String> qualifiedIds=new ArrayList<String>();List<Map<String,Object>> cases=new ArrayList<Map<String,Object>>();
        for(att.testcase.ResolvedTestCase testCase:selected) {
            if(testCase==null||!uniqueLocal.contains(testCase.caseId()))
                throw new IllegalArgumentException("Native RUN selection contains an unknown Case ID");
            orderedIds.add(testCase.caseId());
            qualifiedIds.add(testCase.qualifiedCaseId());
            Map<String,Object> item=new LinkedHashMap<String,Object>();item.put("definitionId",testCase.definitionId());
            item.put("caseId",testCase.caseId());item.put("qualifiedCaseId",testCase.qualifiedCaseId());
            item.put("flowId",testCase.flowId());item.put("flowRevision",testCase.flowRevision());
            item.put("sourceReference",testCase.sourceReference());item.put("sourceRevision",testCase.sourceRevision());
            if(testCase.sourceRecordId()!=null)item.put("sourceRecordId",testCase.sourceRecordId());
            if(testCase.recordIndex()!=null)item.put("recordIndex",testCase.recordIndex());
            item.put("tags",testCase.tags());item.put("provenance",testCase.sourceProvenance().toMap());
            List<Map<String,Object>> dependencies=new ArrayList<Map<String,Object>>();
            for(att.testcase.ResolvedTestCase.FlowDependency dependency:testCase.dependencies())dependencies.add(dependency.toMap());
            item.put("dependencies",dependencies);cases.add(item);
        }
        if(orderedIds.size()!=uniqueLocal.size())
            throw new IllegalArgumentException("Native RUN selection could not be resolved completely");
        Map<String,Object> result=new LinkedHashMap<String,Object>();result.put("definitionId",resolution.definition().id());
        result.put("sourcePath",resolution.sourceReference());result.put("sourceRevision",resolution.sourceRevision());
        result.put("selectedCaseIds",orderedIds);result.put("qualifiedCaseIds",qualifiedIds);result.put("cases",cases);
        result.put("selectedCount",cases.size());result.put("truncated",Boolean.FALSE);
        return result;
    }

    private Map<String,Object> resolveNativeSuiteInput(WorkerRequest request,Path root,Path config) throws Exception {
        if(request.nativeSuiteDefinitionIds==null||request.nativeSuiteDefinitionIds.isEmpty()
                ||request.nativeSuiteDefinitionIds.size()>att.testcase.TestCaseSuiteResolver.MAX_DEFINITIONS
                ||request.registeredPackageId==null)
            throw new IllegalArgumentException("Native Suite RUN requires between 1 and 100 Definition IDs");
        Path selectedConfig=RuntimeConfigPath.resolve(config,root);
        att.config.FrameworkConfig effective=new att.config.FrameworkConfigLoader().loadDiscovery(selectedConfig,
                RuntimeConfigPath.root(selectedConfig),root,request.environment);
        att.testcase.TestCaseSuiteResolver resolver=new att.testcase.TestCaseSuiteResolver(
                att.validation.SchemaFiles.resolve(root,"att-testcase-v1.schema.json"));
        att.testcase.TestCaseSuiteResolutionResult resolution=resolver.resolve(root,request.registeredPackageId,
                effective.flowRoot(),effective.templatesRoot(),effective.testcasesRoot(),request.nativeSuiteDefinitionIds,
                request.nativeSuiteQualifiedCaseIds,request.nativeSuiteTags,request.nativeSuiteExcludeTags,
                bool(request.nativeSuiteAll),()->Thread.currentThread().isInterrupted());
        if(resolution.truncated())throw new IllegalArgumentException("Native Suite selection is truncated; narrow the source before execution");
        if(resolution.emptySelection())throw new IllegalArgumentException("Native Suite selection is empty after applying the requested selectors");
        Map<String,String> sourcePaths=new LinkedHashMap<String,String>();
        Map<String,String> sourceRevisions=new LinkedHashMap<String,String>();
        for(att.testcase.TestCaseResolutionResult definition:resolution.definitions()) {
            sourcePaths.put(definition.definition().id(),definition.sourceReference());
            sourceRevisions.put(definition.definition().id(),definition.sourceRevision());
        }
        List<String> selectedIds=new ArrayList<String>();List<Map<String,Object>> cases=new ArrayList<Map<String,Object>>();
        for(att.testcase.ResolvedTestCase testCase:resolution.cases()) {
            selectedIds.add(testCase.qualifiedCaseId());
            Map<String,Object> item=new LinkedHashMap<String,Object>(
                    att.testcase.NativeSuiteRetryResolver.caseSourceIdentity(testCase));
            item.put("caseId",testCase.caseId());
            item.put("tags",testCase.tags());item.put("provenance",testCase.sourceProvenance().toMap());
            cases.add(item);
        }
        Map<String,Object> result=new LinkedHashMap<String,Object>();
        result.put("definitionIds",new ArrayList<String>(sourcePaths.keySet()));
        result.put("sourcePaths",sourcePaths);result.put("sourceRevisions",sourceRevisions);
        result.put("selectedQualifiedCaseIds",selectedIds);result.put("cases",cases);
        result.put("resolvedCount",resolution.resolvedCount());result.put("selectedCount",selectedIds.size());
        result.put("kind","ImplicitTestCaseSuite");return result;
    }

    private OperationResult validateVNext(WorkerRequest request,Path packageRoot,Path configPath) throws Exception {
        String scope=request.validationScope==null?"config":request.validationScope;
        String sourceRevisionBefore=Boolean.TRUE.equals(request.all)?null:validationSourceRevision(request,packageRoot,configPath);
        att.validation.DiagnosticLogContext.sourceRevision(sourceRevisionBefore);
        Path runtimeRoot=RuntimeConfigPath.root(configPath);
        boolean packageCheck=request.registeredPackageId!=null;
        att.validation.PackageValidationBudget.Result packageBudget=null;
        if(packageCheck&&Boolean.TRUE.equals(request.all)&&"package".equals(scope))
            packageBudget=att.validation.PackageValidationBudget.inspect(packageRoot);
        boolean packageBudgetExceeded=packageBudget!=null&&!packageBudget.complete();
        java.util.Set<String> permittedEnvironments=request.validationAllowedEnvironments==null?null:
                new java.util.LinkedHashSet<String>(request.validationAllowedEnvironments);
        att.server.api.AttValidationReport report=att.validation.RuntimeConfigurationValidator.validate(configPath,runtimeRoot,
                packageCheck&&!packageBudgetExceeded?packageRoot:null,request.environment,"SERVER",Boolean.TRUE.equals(request.all),
                "package".equals(scope)||Boolean.TRUE.equals(request.all),permittedEnvironments);
        if(request.registeredPackageId!=null)report.context("packageId",request.registeredPackageId);
        report.context("environment",request.environment);
        if("config".equals(scope)) return validationResult(report,request,sourceRevisionBefore,packageRoot,configPath);
        if("package".equals(scope)) {
            if(packageBudgetExceeded) {
                report.context("validationWorkUnits",packageBudget.entries());
                report.incomplete();att.server.api.AttValidationReport.Section skipped=report.addSection("Package Inventory","packages/"+request.registeredPackageId,"WARN");
                Map<String,Object> diagnostic=new LinkedHashMap<String,Object>();diagnostic.put("code","ATT-VALIDATION-LIMIT");
                diagnostic.put("severity","WARNING");diagnostic.put("source","packages/"+request.registeredPackageId);
                diagnostic.put("field","resources");diagnostic.put("message","Package inventory exceeded the bounded read-only scan budget; its full validation was skipped");
                skipped.diagnostic(diagnostic);return validationResult(report,request,sourceRevisionBefore,packageRoot,configPath);
            }
            List<String> profiles;
            try {
                profiles=Boolean.TRUE.equals(request.all)
                        ?att.validation.RuntimeConfigurationValidator.validationProfiles(configPath).profiles()
                        :Collections.singletonList(request.environment);
            } catch(Exception invalid) {
                report.incomplete();
                att.server.api.AttValidationReport.Section incomplete=report.addSection("Testcases / Templates / Flows / dependencies",null,"WARN");
                Map<String,Object> diagnostic=new LinkedHashMap<String,Object>();diagnostic.put("code","ATT-VALIDATION-INCOMPLETE");
                diagnostic.put("severity","ERROR");diagnostic.put("source","config/config.yaml");diagnostic.put("field","environments");
                diagnostic.put("message","Environment profiles could not be enumerated, so full Package inventory checks could not finish");
                incomplete.diagnostic(diagnostic);return validationResult(report,request,sourceRevisionBefore,packageRoot,configPath);
            }
            if(profiles.isEmpty())profiles=Collections.singletonList(null);
            if(packageBudget!=null)report.context("validationWorkUnits",packageBudget.entries()*(profiles.size()+2L));
            for(String profile:profiles) {
                String label=profile==null?"default":profile;
                if(Boolean.TRUE.equals(request.all)&&permittedEnvironments!=null&&!permittedEnvironments.contains(label.toLowerCase(java.util.Locale.ROOT))) {
                    att.server.api.AttValidationReport.Section skipped=report.addSection(label+" — Testcases / Templates / Flows / dependencies",null,"SKIP");
                    Map<String,Object> diagnostic=new LinkedHashMap<String,Object>();diagnostic.put("code","ATT-ENVIRONMENT-FORBIDDEN");
                    diagnostic.put("severity","INFO");diagnostic.put("source","att-server.yaml");diagnostic.put("field","environment");
                    diagnostic.put("message","Environment is excluded by the active Server Package policy");skipped.diagnostic(diagnostic);continue;
                }
                try {
                    att.api.OperationResult result=new att.api.DefaultAttService().validate(new att.api.ValidateRequest(packageRoot,configPath,
                            profile,Collections.<Path>emptyList(),null,Collections.<String>emptySet(),Collections.<String>emptySet(),
                            Collections.<String>emptySet(),false,"package",false));
                    att.server.api.AttValidationReport.Section inventory=report.addSection(label+" — Testcases / Templates / Flows / dependencies",null,result.exitCode()==0?"PASS":"FAIL");
                    addValidationDiagnostics(inventory,result.diagnostics());if(result.exitCode()!=0)report.exitCode(2);
                } catch(Exception invalid) {
                    att.server.api.AttValidationReport.Section inventory=report.addSection(label+" — Testcases / Templates / Flows / dependencies",null,"FAIL");
                    Map<String,Object> diagnostic=new LinkedHashMap<String,Object>();diagnostic.put("code","ATT-PACKAGE-INVENTORY-FAILED");
                    diagnostic.put("severity","ERROR");diagnostic.put("source","packages/"+request.registeredPackageId);
                    diagnostic.put("field","environment");diagnostic.put("message",DiagnosticSanitizer.redactAbsolutePaths(
                            DiagnosticSanitizer.redactText(invalid.getMessage()==null?"Package inventory validation failed":invalid.getMessage()),packageRoot));
                    inventory.diagnostic(diagnostic);report.exitCode(2);
                }
            }
            return validationResult(report,request,sourceRevisionBefore,packageRoot,configPath);
        }
        if("case".equals(scope)||"suite".equals(scope)||"cases".equals(scope)) {
            att.server.api.AttValidationReport.Section selected=report.addSection("Selected Cases / dependency closure",request.inspectionPath,"PASS");
            List<Path> suites=paths(request.suites);java.util.Set<String> cases=set(request.caseIds);
            if("suite".equals(scope)&&request.inspectionPath!=null)suites.add(Paths.get(request.inspectionPath));
            if("case".equals(scope)&&request.inspectionResourceId!=null)cases.add(request.inspectionResourceId);
            att.api.OperationResult result=new att.api.DefaultAttService().validate(new att.api.ValidateRequest(packageRoot,configPath,
                    request.environment,suites,path(request.suiteDirectory),cases,set(request.tags),set(request.excludeTags),false,"selected",false));
            addValidationDiagnostics(selected,result.diagnostics());if(result.exitCode()!=0)selected.status("FAIL");
            if(report.exitCode()==0&&result.exitCode()!=0)report.exitCode(2);
            return validationResult(report,request,sourceRevisionBefore,packageRoot,configPath);
        }
        att.server.api.AttValidationReport.Section selected=report.addSection("Selected Resource / dependency closure",request.inspectionPath,"PASS");
        String validationStep="resource inspection";
        try {
            att.resource.PackageResourceInspector inspector=resourceInspector(packageRoot,configPath,request);
            try {
                Map<String,Object> details;
                if("load".equals(scope)) details=inspector.validateLoadScenarioFile(request.inspectionPath);
                else details=inspector.inspect("detail",request.inspectionType,request.inspectionResourceId,null,0,1);
                Object resource=details.get("resource");
                Map<?,?> identity=resource instanceof Map?(Map<?,?>)resource:Collections.emptyMap();
                if(!"load".equals(scope)&&(!(resource instanceof Map)||!"ready".equalsIgnoreCase(String.valueOf(identity.get("state")))))
                    selected.status("FAIL");
                att.api.ValidateResult staticValidation=null;
                if(!"load".equals(scope)) {
                    validationStep="static validation";
                    String resourceId=identity.get("logicalId") instanceof String?(String)identity.get("logicalId"):request.inspectionResourceId;
                    staticValidation=new att.api.DefaultAttService().validateSelectedResource(
                            new att.api.ValidateRequest(packageRoot,configPath,request.environment,Collections.<Path>emptyList(),null,
                                    Collections.<String>emptySet(),Collections.<String>emptySet(),Collections.<String>emptySet(),false,"selected-resource",false),
                            request.inspectionType,resourceId);
                    if(staticValidation.exitCode()==2)selected.status("FAIL");
                }
                Object diagnostics=details.get("diagnostics");
                if(diagnostics instanceof List)for(Object item:(List<?>)diagnostics)if(item instanceof Map) {
                    Map<String,Object> normalized=normalizeValidationDiagnostic((Map<?,?>)item,
                            "FAIL".equals(selected.status())?"ERROR":"WARNING");
                    if(!"load".equals(scope)&&resource instanceof Map) {
                        if(identity.get("type") instanceof String)normalized.putIfAbsent("resourceType",identity.get("type"));
                        if(identity.get("resourceId") instanceof String)normalized.putIfAbsent("resourceId",identity.get("resourceId"));
                        if(identity.get("logicalId") instanceof String)normalized.putIfAbsent("logicalId",identity.get("logicalId"));
                    }
                    selected.diagnostic(normalized);
                }
                if(staticValidation!=null)for(att.validation.Diagnostic item:staticValidation.diagnostics()) {
                    Map<String,Object> normalized=new LinkedHashMap<String,Object>(item.toMap());
                    if(identity.get("type") instanceof String)normalized.put("resourceType",identity.get("type"));
                    if(identity.get("resourceId") instanceof String)normalized.put("resourceId",identity.get("resourceId"));
                    if(identity.get("logicalId") instanceof String)normalized.put("logicalId",identity.get("logicalId"));
                    selected.diagnostic(normalized);
                }
                if(!"load".equals(scope)&&"dependency-unresolved".equals(String.valueOf(identity.get("executionReadiness") instanceof Map
                        ?((Map<?,?>)identity.get("executionReadiness")).get("state"):""))) {
                    Object readiness=identity.get("executionReadiness");
                    Object readinessDiagnostics=readiness instanceof Map?((Map<?,?>)readiness).get("diagnostics"):null;
                    boolean hadReadinessDiagnostic=readinessDiagnostics instanceof List&&!((List<?>)readinessDiagnostics).isEmpty();
                    if(staticValidation!=null&&staticValidation.exitCode()==0) {
                        selected.status("WARN");report.incomplete();
                    }
                    if(readinessDiagnostics instanceof List)for(Object item:(List<?>)readinessDiagnostics)if(item instanceof Map) {
                        Map<String,Object> normalized=normalizeValidationDiagnostic((Map<?,?>)item,"WARNING");
                        if(identity.get("type") instanceof String)normalized.putIfAbsent("resourceType",identity.get("type"));
                        if(identity.get("resourceId") instanceof String)normalized.putIfAbsent("resourceId",identity.get("resourceId"));
                        if(identity.get("logicalId") instanceof String)normalized.putIfAbsent("logicalId",identity.get("logicalId"));
                        selected.diagnostic(normalized);
                    }
                    if(staticValidation!=null&&staticValidation.exitCode()==0&&!hadReadinessDiagnostic) {
                        Map<String,Object> diagnostic=new LinkedHashMap<String,Object>();diagnostic.put("code","ATT-VALIDATION-DEPENDENCY-UNVERIFIED");
                        diagnostic.put("severity","WARNING");diagnostic.put("message","Static validation passed, but part of the selected dependency graph is not execution-ready in this Environment");
                        if(identity.get("type") instanceof String)diagnostic.put("resourceType",identity.get("type"));
                        if(identity.get("resourceId") instanceof String)diagnostic.put("resourceId",identity.get("resourceId"));
                        if(identity.get("logicalId") instanceof String)diagnostic.put("logicalId",identity.get("logicalId"));
                        selected.diagnostic(diagnostic);
                    }
                }
            } finally {if(!inspectionDaemon)inspector.close();}
        } catch(Exception invalid) {
            selected.status("FAIL");
            Map<String,Object> diagnostic=new LinkedHashMap<String,Object>();diagnostic.put("code","ATT-VALIDATION-TARGET-INVALID");
            diagnostic.put("severity","ERROR");diagnostic.put("source",request.inspectionPath==null?"target":request.inspectionPath);
            String detail=invalid.getMessage()==null?invalid.getClass().getSimpleName():invalid.getMessage();
            diagnostic.put("field","target");diagnostic.put("message",DiagnosticSanitizer.redactText(
                    "Selected target validation failed during "+validationStep+": "+detail));
            selected.diagnostic(diagnostic);
        }
        if(report.exitCode()==0&&"FAIL".equals(selected.status()))report.exitCode(2);
        return validationResult(report,request,sourceRevisionBefore,packageRoot,configPath);
    }

    private String validationSourceRevision(WorkerRequest request,Path packageRoot,Path configPath) {
        try {
            PackageResourceInspector inspector=resourceInspector(packageRoot,configPath,request);
            String revision=inspector.validationSourceRevisionDigest(request.registeredPackageId!=null);
            return revision!=null&&revision.matches("[a-f0-9]{64}")?revision:null;
        } catch(Exception unavailable) { return null; }
    }

    private OperationResult validationResult(att.server.api.AttValidationReport report,WorkerRequest request,
                                             String sourceRevisionBefore,Path packageRoot,Path configPath) {
        if(sourceRevisionBefore!=null) {
            String sourceRevisionAfter=validationSourceRevision(request,packageRoot,configPath);
            if(sourceRevisionBefore.equals(sourceRevisionAfter))report.context("sourceRevision",sourceRevisionBefore);
        }
        return validationResult(report,request);
    }

    private OperationResult validationResult(att.server.api.AttValidationReport report,WorkerRequest request) {
        report.limitOutputBytes(request.maxResponseBytes==null?262144:Math.max(768,request.maxResponseBytes-256));
        Map<String,Object> summary=new LinkedHashMap<String,Object>();summary.put("inspection",report.toMap());
        return new OperationResult(null,"PASS",0,0,Collections.<att.validation.Diagnostic>emptyList(),Collections.<String,String>emptyMap(),summary);
    }

    private static void addValidationDiagnostics(att.server.api.AttValidationReport.Section section,List<att.validation.Diagnostic> diagnostics) {
        for(att.validation.Diagnostic diagnostic:diagnostics)section.diagnostic(diagnostic.toMap());
    }

    private static Map<String,Object> normalizeValidationDiagnostic(Map<?,?> source,String fallbackSeverity) {
        Map<String,Object> result=new LinkedHashMap<String,Object>();
        for(Map.Entry<?,?> entry:source.entrySet())if(entry.getKey() instanceof String)
            result.put((String)entry.getKey(),entry.getValue());
        Object code=result.get("code");
        if(!(code instanceof String)||((String)code).trim().isEmpty()) {
            code="ATT-VALIDATION-DIAGNOSTIC";result.put("code",code);
        }
        Object severity=result.get("severity");
        if(severity instanceof String) {
            String normalized=((String)severity).trim().toUpperCase(java.util.Locale.ROOT);
            if("ERROR".equals(normalized)||"WARN".equals(normalized)||"WARNING".equals(normalized)||"INFO".equals(normalized))
                result.put("severity",normalized);
            else result.put("severity",fallbackSeverity);
        } else result.put("severity",fallbackSeverity);
        Object message=result.get("message");
        if(!(message instanceof String)||((String)message).trim().isEmpty()) {
            Object summary=result.get("summary"),detail=result.get("detail");
            String value=summary instanceof String&&!((String)summary).trim().isEmpty()?(String)summary
                    :detail instanceof String&&!((String)detail).trim().isEmpty()?(String)detail:String.valueOf(code);
            result.put("message",value);
        }
        return result;
    }

    private void verifyRevision(Path root,Path config,WorkerRequest request) throws Exception {
        String policy=request.sourceBrowsingPolicy==null?"allowlist-only":request.sourceBrowsingPolicy;
        boolean sourceBrowsingEnabled=!Boolean.FALSE.equals(request.sourceBrowsingEnabled);
        boolean redactionEnabled=!Boolean.FALSE.equals(request.redactionEnabled);
        try(PackageResourceInspector inspector=new PackageResourceInspector(root,config,request.environment,
                request.safeTextSources,request.externalTextSources,request.externalSourceRoots,
                request.maxSourceBytes==null?65536:request.maxSourceBytes,
                request.maxResponseBytes==null?262144:request.maxResponseBytes,true,
                sourceBrowsingEnabled,policy,request.sourceDenyGlobs,redactionEnabled,
                request.sensitivePaths,request.sensitiveFieldPatterns)) {
            boolean archiveBound=sourceSnapshot!=null
                    &&sourceSnapshot.verifyExecutionRevision(request.expectedExecutionRevisionDigest);
            if(archiveBound) {
                if(prewarmed&&!Boolean.TRUE.equals(inspector.prewarmEligibility().get("eligible")))
                    throw new IllegalArgumentException("Package requires a cold Worker environment");
            } else if(prewarmed)inspector.verifyPrewarmRevision(request.expectedExecutionRevisionDigest);
            else inspector.verifyRevision(request.expectedExecutionRevisionDigest);
        }
    }

    private synchronized PackageResourceInspector resourceInspector(Path root,Path config,WorkerRequest request) throws Exception {
        List<String> safeSources=new ArrayList<String>();
        if(request.safeTextSources!=null)safeSources.addAll(request.safeTextSources);
        Collections.sort(safeSources);
        List<String> externalSources=new ArrayList<String>();
        if(request.externalTextSources!=null)externalSources.addAll(request.externalTextSources);
        Collections.sort(externalSources);
        List<String> externalRoots=new ArrayList<String>();
        if(request.externalSourceRoots!=null)externalRoots.addAll(request.externalSourceRoots);
        Collections.sort(externalRoots);
        InspectorKey key=new InspectorKey(root.toAbsolutePath().normalize().toString(),
                config==null?"":config.toString(),request.environment,safeSources,externalSources,externalRoots,
                request.maxSourceBytes==null?65536:request.maxSourceBytes,
                request.maxResponseBytes==null?262144:request.maxResponseBytes,
                Boolean.TRUE.equals(request.sourceBrowsingEnabled),request.sourceBrowsingPolicy,
                request.sourceDenyGlobs,Boolean.TRUE.equals(request.redactionEnabled),request.sensitivePaths,request.sensitiveFieldPatterns,
                request.inspectionCacheEpoch);
        key.affinityKey=att.server.api.internal.InspectionRefreshIdentity.resource(root,request);
        PackageResourceInspector inspector=resourceInspectors.get(key);
        if(inspector!=null){InspectionMetrics.JVM.add(INSPECTOR_HIT,1);return inspector;}
        InspectionMetrics.JVM.add(INSPECTOR_MISS,1);
        inspector=new PackageResourceInspector(root,config,request.environment,safeSources,externalSources,externalRoots,
                key.maxSourceBytes,key.maxResponseBytes,inspectionDaemon,key.sourceBrowsingEnabled,key.sourceBrowsingPolicy,
                key.sourceDenyGlobs,key.redactionEnabled,key.sensitivePaths,key.sensitiveFieldPatterns);
        resourceInspectors.put(key,inspector);
        while(resourceInspectors.size()>2) {
            Map.Entry<InspectorKey,PackageResourceInspector> eldest=resourceInspectors.entrySet().iterator().next();
            resourceInspectors.remove(eldest.getKey());
            InspectionMetrics.JVM.add(INSPECTOR_EVICTION,1);
            eldest.getValue().close();
        }
        return inspector;
    }

    private synchronized void closeResourceInspectors() {
        for(PackageResourceInspector inspector:resourceInspectors.values())inspector.close();
        resourceInspectors.clear();
        configurationSnapshots.clear();
    }

    private static final class InspectorKey {
        String affinityKey;
        final String root,config,environment,inspectionCacheEpoch;
        final List<String> safeTextSources,externalTextSources,externalSourceRoots;
        final int maxSourceBytes,maxResponseBytes;
        final boolean sourceBrowsingEnabled,redactionEnabled;
        final String sourceBrowsingPolicy;
        final List<String> sourceDenyGlobs,sensitivePaths,sensitiveFieldPatterns;
        InspectorKey(String root,String config,String environment,List<String> safeTextSources,List<String> externalTextSources,List<String> externalSourceRoots,
                     int maxSourceBytes,int maxResponseBytes,boolean sourceBrowsingEnabled,String sourceBrowsingPolicy,
                     List<String> sourceDenyGlobs,boolean redactionEnabled,List<String> sensitivePaths,List<String> sensitiveFieldPatterns,
                     String inspectionCacheEpoch) {
            this.root=root;this.config=config;this.environment=environment;
            this.inspectionCacheEpoch=inspectionCacheEpoch;
            this.safeTextSources=Collections.unmodifiableList(new ArrayList<String>(safeTextSources));
            this.externalTextSources=Collections.unmodifiableList(new ArrayList<String>(externalTextSources));
            this.externalSourceRoots=Collections.unmodifiableList(new ArrayList<String>(externalSourceRoots));
            this.maxSourceBytes=maxSourceBytes;this.maxResponseBytes=maxResponseBytes;
            this.sourceBrowsingEnabled=sourceBrowsingEnabled;this.sourceBrowsingPolicy=sourceBrowsingPolicy;this.sourceDenyGlobs=copy(sourceDenyGlobs);
            this.redactionEnabled=redactionEnabled;this.sensitivePaths=copy(sensitivePaths);this.sensitiveFieldPatterns=copy(sensitiveFieldPatterns);
        }
        private static List<String> copy(List<String> values){return Collections.unmodifiableList(new ArrayList<String>(values==null?Collections.<String>emptyList():values));}
        @Override public boolean equals(Object other) {
            if(this==other)return true;
            if(!(other instanceof InspectorKey))return false;
            InspectorKey value=(InspectorKey)other;
            return maxSourceBytes==value.maxSourceBytes&&maxResponseBytes==value.maxResponseBytes&&sourceBrowsingEnabled==value.sourceBrowsingEnabled&&redactionEnabled==value.redactionEnabled
                    &&java.util.Objects.equals(root,value.root)&&java.util.Objects.equals(config,value.config)
                    &&java.util.Objects.equals(environment,value.environment)&&java.util.Objects.equals(inspectionCacheEpoch,value.inspectionCacheEpoch)
                    &&java.util.Objects.equals(sourceBrowsingPolicy,value.sourceBrowsingPolicy)
                    &&safeTextSources.equals(value.safeTextSources)&&externalTextSources.equals(value.externalTextSources)&&externalSourceRoots.equals(value.externalSourceRoots)
                    &&sourceDenyGlobs.equals(value.sourceDenyGlobs)&&sensitivePaths.equals(value.sensitivePaths)&&sensitiveFieldPatterns.equals(value.sensitiveFieldPatterns);
        }
        @Override public int hashCode() {
            return java.util.Objects.hash(root,config,environment,inspectionCacheEpoch,safeTextSources,externalTextSources,externalSourceRoots,maxSourceBytes,maxResponseBytes,sourceBrowsingEnabled,sourceBrowsingPolicy,sourceDenyGlobs,redactionEnabled,sensitivePaths,sensitiveFieldPatterns);
        }
    }
    private Map<String,Object> requiredTarget(WorkerRequest r) { if(r.target==null)throw new IllegalArgumentException("target is required"); return r.target; }
    private void emitRunExecution(att.api.ExecutionEvent event,Boolean diagnosticMode) {
        if(Boolean.FALSE.equals(diagnosticMode)&&event.type()==att.api.ExecutionEvent.Type.DEBUG)return;
        emitExecution(event);
    }
    private void emitExecution(att.api.ExecutionEvent event) {
        Map<String,Object> data = new LinkedHashMap<String,Object>();
        if(event.runId()!=null)data.put("executionId",event.runId()); if(event.caseId()!=null)data.put("caseId",event.caseId());
        if(event.stage()!=null)data.put("stage",event.stage()); if(event.action()!=null)data.put("action",event.action());
        if(event.status()!=null)data.put("status",event.status()); if(event.durationMs()!=null)data.put("durationMs",event.durationMs());
        if(event.message()!=null)data.put("message",event.message()); data.putAll(event.data());
        data.put("executionEventType",event.type().name());
        WorkerEvent.Type type=event.type()==att.api.ExecutionEvent.Type.PROGRESS||event.type()==att.api.ExecutionEvent.Type.STATUS
                ||event.type()==att.api.ExecutionEvent.Type.DEBUG
                ? WorkerEvent.Type.PROGRESS : WorkerEvent.Type.LOG;
        try { emit(type,data); } catch(Exception error) { throw new IllegalStateException(error); }
    }
    private synchronized void emit(WorkerEvent.Type type,Map<String,Object> data) throws Exception {
        resourceTelemetry.sample();
        Map<String,Object> safe;
        if(inspectionDaemon&&type==WorkerEvent.Type.RESULT&&data.containsKey("inspectionMetrics")) {
            Map<String,Object> content=new LinkedHashMap<String,Object>(data);
            Object metrics=content.remove("inspectionMetrics");
            safe=DiagnosticSanitizer.sanitize(content);
            // These locally constructed metrics contain only fixed counters, numeric JMX
            // samples, validated environment labels and opaque hashes. Repeated secret
            // classification of every counter name adds work to every inspection read.
            // Authored results, diagnostics and Worker telemetry still pass the sanitizer.
            safe.put("inspectionMetrics",metrics);
        } else if(type==WorkerEvent.Type.PROTECTED_DIAGNOSTIC) {
            safe=new LinkedHashMap<String,Object>(data);
            Object details=safe.get("details");
            if(details instanceof String)safe.put("details",att.security.SecretProtection.text((String)details));
        } else safe=DiagnosticSanitizer.sanitize(data);
        if(!inspectionDaemon&&!inspectionRequest) {
            attachConsole(type,safe);
            WorkerProtocol.Frame frame;
            if(type==WorkerEvent.Type.RESULT&&isCompactLoadResult(safe)) {
                Map<String,Object> transport=fields("workerFrameBytes",0L,
                        "workerFrameLimitBytes",WorkerProtocol.MAX_FRAME_BYTES,
                        "journalDataLimitBytes",att.server.api.LoadTerminalResult.MAX_JOURNAL_EVENT_BYTES);
                safe.put("loadResultTransport",transport);
                long previous=-1L;
                for(int attempt=0;attempt<6;attempt++) {
                    frame=WorkerProtocol.encode(mapper,new WorkerEvent(type,jobId,safe).toMap(),WorkerProtocol.MAX_FRAME_BYTES);
                    if(frame.sizeBytes==previous)break;
                    previous=frame.sizeBytes;transport.put("workerFrameBytes",previous);
                }
                frame=WorkerProtocol.encode(mapper,new WorkerEvent(type,jobId,safe).toMap(),WorkerProtocol.MAX_FRAME_BYTES);
            } else frame=WorkerProtocol.encode(mapper,new WorkerEvent(type,jobId,safe).toMap(),WorkerProtocol.MAX_FRAME_BYTES);
            if(frame.oversized()) {
                Map<String,Object> bounded=boundedEvent(type,safe,frame.sizeBytes);
                frame=WorkerProtocol.encode(mapper,new WorkerEvent(type,boundedText(jobId,128),bounded).toMap(),WorkerProtocol.MAX_FRAME_BYTES);
            }
            frame.writeTo(protocol);protocol.write('\n');protocol.flush();
            return;
        }
        String line=mapper.writeValueAsString(new WorkerEvent(type,jobId,safe).toMap());
        long bytes=line.getBytes(StandardCharsets.UTF_8).length+1L;
        if(inspectionDaemon&&type==WorkerEvent.Type.RESULT&&safe.containsKey("inspectionMetrics")
                &&inspectionResponseBytes+bytes>inspectionResponseLimit) {
            // Optional telemetry must never make an otherwise valid bounded response fail.
            safe.remove("inspectionMetrics");safe.remove("inspectionMetricsDelta");
            lastInspectionMetrics=null;
            line=mapper.writeValueAsString(new WorkerEvent(type,jobId,safe).toMap());
            bytes=line.getBytes(StandardCharsets.UTF_8).length+1L;
        }
        protocol.println(line);protocol.flush();
        if(inspectionDaemon)inspectionResponseBytes+=bytes;
    }
    private static boolean isCompactLoadResult(Map<String,Object> event) {
        Object value=event.get("result");
        if(!(value instanceof Map))return false;
        Object summary=((Map<?,?>)value).get("summary");
        return att.server.api.LoadTerminalResult.isSummary(summary);
    }
    private static String loadPreparationCode(Throwable error) {
        return error instanceof att.load.LoadResourcePreparationException
                ? ((att.load.LoadResourcePreparationException) error).diagnosticCode() : null;
    }
    private att.console.ExecutionConsoleFormatter.Options consoleOptions=att.console.ExecutionConsoleFormatter.Options.published();
    private void attachConsole(WorkerEvent.Type type,Map<String,Object> safe) {
        Object existing=safe.get("console");
        if(existing instanceof String) {
            safe.put("console",publishConsole((String)existing));
            return;
        }
        if(safe.get("executionEventType") instanceof String) {
            String line=att.console.ExecutionConsoleFormatter.formatPayload(safe,consoleOptions);
            if(line!=null&&!line.isEmpty()) safe.put("console",publishConsole(line));
            return;
        }
        if(type==WorkerEvent.Type.RESULT&&loadSummaryLine!=null) {
            safe.put("console",publishConsole(loadSummaryLine));
            loadSummaryLine=null;
        }
    }
    private String publishConsole(String line) {
        return att.console.ExecutionConsoleFormatter.present(DiagnosticSanitizer.redactAbsolutePaths(DiagnosticSanitizer.redactText(line)),consoleOptions);
    }
    private Map<String,Object> boundedEvent(WorkerEvent.Type type,Map<String,Object> safe,long size) {
        Map<String,Object> protocolLimit=att.server.api.LimitDiagnostic.create("ATT-WORKER-EVENT-TRUNCATED",
                "Large Worker event details were omitted from the protocol frame", "worker.protocol.maxFrameBytes",
                WorkerProtocol.MAX_FRAME_BYTES, size, "worker.protocol", att.server.api.LimitOutcome.DATA_TRUNCATED,
                "transport", "Inspect the retained report artifact for bounded details", null);
        protocolLimit.put("eventType",type.name());
        Map<String,Object> bounded=fields("truncated",true,"protocolLimit",protocolLimit);
        for(String key:new String[]{"status","code","message","executionId","caseId","stage","action","executionEventType"})
            if(safe.get(key) instanceof String)bounded.put(key,boundedText(safe.get(key),512));
        if(safe.get("console") instanceof String)bounded.put("console",boundedText(safe.get("console"),512));
        for(String key:new String[]{"exitCode","durationMs"})if(safe.get(key) instanceof Number)bounded.put(key,safe.get(key));
        if(type==WorkerEvent.Type.RESULT) {
            Object value=safe.get("result");
            Map<?,?> original=value instanceof Map?(Map<?,?>)value:Collections.emptyMap();
            if("load".equals(currentCommand)) {
                String eventStatus=safe.get("status") instanceof String?(String)safe.get("status"):"ERROR";
                Map<String,Object> projected=att.server.api.LoadTerminalResult.projectOperationResult(original,
                        eventStatus,safe.get("exitCode") instanceof Number?((Number)safe.get("exitCode")).intValue():3);
                List<Map<String,Object>> diagnostics=new ArrayList<Map<String,Object>>();
                Object old=projected.get("diagnostics");
                if(old instanceof Iterable)for(Object item:(Iterable<?>)old)if(item instanceof Map&&diagnostics.size()<3)
                    diagnostics.add(new LinkedHashMap<String,Object>((Map<String,Object>)item));
                diagnostics.add(att.server.api.LimitDiagnostic.create("ATT-WORKER-EVENT-TRUNCATED",
                        "Large result details were omitted from the Worker protocol; inspect the published artifacts",
                        "worker.protocol.maxFrameBytes",WorkerProtocol.MAX_FRAME_BYTES,size,"worker.protocol",
                        att.server.api.LimitOutcome.DATA_TRUNCATED,"transport",
                        "Inspect the retained report artifact for bounded details",null));
                projected.put("diagnostics",diagnostics);
                projected.put("truncated",Boolean.TRUE);
                Map<String,Object> summary=(Map<String,Object>)projected.get("summary");
                Map<String,Object> diagnosticSummary=(Map<String,Object>)summary.get("diagnostics");
                List<Map<String,Object>> warnings=new ArrayList<Map<String,Object>>();
                Object existing=diagnosticSummary.get("transportWarnings");
                if(existing instanceof Iterable)for(Object item:(Iterable<?>)existing)if(item instanceof Map&&warnings.size()<1)
                    warnings.add(new LinkedHashMap<String,Object>((Map<String,Object>)item));
                warnings.add(att.server.api.LimitDiagnostic.create("ATT-WORKER-EVENT-TRUNCATED",
                        "Large result details were omitted from the Worker protocol", "worker.protocol.maxFrameBytes",
                        WorkerProtocol.MAX_FRAME_BYTES,size,"worker.protocol",att.server.api.LimitOutcome.DATA_TRUNCATED,
                        "transport","Inspect the retained report artifact for bounded details",null));
                diagnosticSummary.put("transportWarnings",warnings);
                bounded.put("status",projected.get("status")); bounded.put("exitCode",projected.get("exitCode"));
                bounded.put("result",projected);
                bounded.put("workerMetrics",safe.get("workerMetrics"));
                if(executionOutput!=null)try {
                    java.nio.file.Files.createDirectories(executionOutput);
                    try(java.io.OutputStream out=java.nio.file.Files.newOutputStream(executionOutput.resolve("worker-protocol-result.json"),
                            java.nio.file.StandardOpenOption.CREATE_NEW,java.nio.file.StandardOpenOption.WRITE)) { mapper.writeValue(out,safe); }
                    projected.put("detailsArtifact","worker-protocol-result.json");
                } catch(Exception unavailable) { projected.put("detailsUnavailable",true); }
                return bounded;
            }
            Map<String,Object> result=fields("status",bounded.get("status"),"exitCode",bounded.get("exitCode"),"truncated",true);
            if(original.get("executionId") instanceof String)result.put("executionId",boundedText(original.get("executionId"),256));
            if(original.get("durationMs") instanceof Number)result.put("durationMs",original.get("durationMs"));
            List<Map<String,Object>> diagnostics=new ArrayList<Map<String,Object>>();
            Object source=original.get("diagnostics");
            if(source instanceof Iterable)for(Object item:(Iterable<?>)source) {
                if(diagnostics.size()==4)break;
                if(!(item instanceof Map))continue;
                Map<String,Object> diagnostic=new LinkedHashMap<String,Object>();
                for(String key:new String[]{"code","summary","message","detail","suggestion"})
                    if(((Map<?,?>)item).get(key) instanceof String)diagnostic.put(key,boundedText(((Map<?,?>)item).get(key),512));
                if(!diagnostic.isEmpty())diagnostics.add(diagnostic);
            }
            diagnostics.add(att.server.api.LimitDiagnostic.create("ATT-WORKER-EVENT-TRUNCATED",
                    "Large result details were omitted from the Worker protocol; inspect the published artifacts",
                    "worker.protocol.maxFrameBytes",WorkerProtocol.MAX_FRAME_BYTES,size,"worker.protocol",
                    att.server.api.LimitOutcome.DATA_TRUNCATED,"transport",
                    "Inspect the retained report artifact for bounded details",null));
            result.put("diagnostics",diagnostics);
            if(executionOutput!=null)try {
                java.nio.file.Files.createDirectories(executionOutput);
                try(java.io.OutputStream out=java.nio.file.Files.newOutputStream(executionOutput.resolve("worker-protocol-result.json"),
                        java.nio.file.StandardOpenOption.CREATE_NEW,java.nio.file.StandardOpenOption.WRITE)) {
                    mapper.writeValue(out,safe);
                }
                result.put("detailsArtifact","worker-protocol-result.json");
            } catch(Exception unavailable) { result.put("detailsUnavailable",true); }
            bounded.put("result",result);
            bounded.put("workerMetrics",safe.get("workerMetrics"));
        }
        return bounded;
    }
    private static String boundedText(Object value,int limit) {
        if(value==null)return null;
        String text=String.valueOf(value);
        if(text.length()<=limit)return text;
        int end=Character.isHighSurrogate(text.charAt(limit-1))?limit-1:limit;
        return text.substring(0,end);
    }
    private void recordInspectionAggregate(WorkerRequest request,long started,long buildsBefore,long loadsBefore,long bytesBefore) {
        if(!inspectionDaemon)return;
        try {
            String context=att.server.api.internal.InspectionCacheIdentity.context(Paths.get(request.packageRoot),request);
            String environment=request.inspectionEnvironment==null?request.environment:request.inspectionEnvironment;
            String key=att.metrics.InspectionCacheKey.environment(context,environment,"aggregate");
            Map<String,Object> values=inspectionAggregates.get(key);
            if(values==null){values=new LinkedHashMap<String,Object>();inspectionAggregates.put(key,values);}
            increment(values,"requests",1);increment(values,"totalNanos",System.nanoTime()-started);
            increment(values,"indexBuilds",InspectionMetrics.JVM.count(INDEX_BUILD)-buildsBefore);
            increment(values,"configLoads",InspectionMetrics.JVM.count(CONFIG_LOAD)-loadsBefore);
            increment(values,"readBytes",InspectionMetrics.JVM.count(READ_BYTES)-bytesBefore);
            while(inspectionAggregates.size()>16)inspectionAggregates.remove(inspectionAggregates.keySet().iterator().next());
        } catch(Exception unavailable) { /* Instrumentation must not change request success or expose error details. */ }
    }
    private static void increment(Map<String,Object> values,String key,long delta) {
        Object old=values.get(key);values.put(key,(old instanceof Number?((Number)old).longValue():0L)+Math.max(0L,delta));
    }
    private void emitResult(Map<String,Object> payload) throws Exception {
            if(inspectionDaemon) {
                Map<String,Object> metrics=InspectionMetrics.JVM.snapshot();
                int directories=0;
                for(PackageResourceInspector inspector:resourceInspectors.values())directories+=inspector.watchedDirectoryCount();
                metrics.put("watchedDirectories",directories);
                metrics.put("retainedInspectors",resourceInspectors.size());
                List<Map<String,Object>> keys=new ArrayList<Map<String,Object>>();
                for(InspectorKey key:resourceInspectors.keySet()) {
                    Map<String,Object> safeKey=new LinkedHashMap<String,Object>();
                    byte[] digest=java.security.MessageDigest.getInstance("SHA-256").digest(key.root.getBytes(StandardCharsets.UTF_8));
                    safeKey.put("packageKey",java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(digest));
                    safeKey.put("environment",key.environment==null?"default":key.environment.matches("[A-Za-z][A-Za-z0-9_-]{0,31}")?key.environment:"other");
                    keys.add(safeKey);
                }
                metrics.put("retainedInspectorKeys",keys);
                List<String> affinity=new ArrayList<String>(configurationSnapshots.affinityKeys());
                for(InspectorKey key:resourceInspectors.keySet())affinity.add(key.affinityKey);
                metrics.put("retainedAffinityKeys",affinity);
                Map<String,Map<String,Object>> aggregates=new LinkedHashMap<String,Map<String,Object>>();
                for(Map.Entry<String,Map<String,Object>> entry:inspectionAggregates.entrySet())
                    aggregates.put(entry.getKey(),new LinkedHashMap<String,Object>(entry.getValue()));
                metrics.put("packageEnvironmentAggregates",aggregates);
                metrics.put("retainedConfigSnapshots",configurationSnapshots.size());
                metrics.put("retainedConfigWeightBytes",configurationSnapshots.retainedWeight());
                if(lastInspectionMetrics==null)payload.put("inspectionMetrics",metrics);
                else {
                    Map<String,Object> changed=new LinkedHashMap<String,Object>();
                    for(Map.Entry<String,Object> entry:metrics.entrySet())
                        if(!java.util.Objects.equals(entry.getValue(),lastInspectionMetrics.get(entry.getKey())))changed.put(entry.getKey(),entry.getValue());
                    payload.put("inspectionMetrics",changed);payload.put("inspectionMetricsDelta",Boolean.TRUE);
                }
                lastInspectionMetrics=metrics;
            }
        payload.put("workerMetrics",resourceTelemetry.snapshot());emit(WorkerEvent.Type.RESULT,payload);
    }
    static final class CheckpointProjection implements AutoCloseable {
        private final Path output;
        private volatile String runId;
        private volatile Map<String,Object> latest;
        private final java.util.concurrent.ScheduledExecutorService reader;
        CheckpointProjection(Path output,String runId) {
            this.output=output; this.runId=runId;
            reader=java.util.concurrent.Executors.newSingleThreadScheduledExecutor(task -> {
                Thread thread=new Thread(task,"att-load-checkpoint-projection"); thread.setDaemon(true); return thread;
            });
            reader.scheduleWithFixedDelay(() -> latest=att.load.LoadCheckpointIntervals.read(this.output,this.runId),0L,30L,java.util.concurrent.TimeUnit.SECONDS);
        }
        void observeRunId(String observed) { if((runId==null || runId.trim().isEmpty()) && observed!=null && !"null".equals(observed))runId=observed; }
        void addTo(Map<String,Object> progress) {
            Map<String,Object> value=latest;
            if(value!=null && "WAITING".equals(value.get("state")) && progress.get("elapsedMs") instanceof Number &&
                    ((Number)progress.get("elapsedMs")).longValue()>330_000L)
                value=fields("schemaVersion","att-load-checkpoint-interval/v1","state","DEGRADED");
            if(value!=null)progress.put("checkpointInterval",value);
        }
        @Override public void close() { reader.shutdownNow(); }
    }
    private int fail(String code,String message) throws Exception { return fail(code,message,null); }
    private int fail(String code,String message,Throwable error) throws Exception {
        return failDiagnostic(fields("code",code,"message",message,
                "outcome",att.server.api.LimitOutcome.SUBMISSION_REJECTED.name(),"stage","submission"),error);
    }
    private int failFilePlan(att.template.FileExpressionResolver.FileExpressionPlanException filePlan,
                             String message,Throwable error) throws Exception {
        Map<String,Object> diagnostic=fields("code",filePlan.code,"message",message,
                "outcome",att.server.api.LimitOutcome.SUBMISSION_REJECTED.name(),
                "stage",filePlan.stage==null||filePlan.stage.trim().isEmpty()?"submission":filePlan.stage);
        if(filePlan.logicalPath!=null&&!filePlan.logicalPath.trim().isEmpty())
            diagnostic.put("file",att.server.api.internal.DiagnosticSanitizer.redactAbsolutePaths(
                    att.server.api.internal.DiagnosticSanitizer.redactText(filePlan.logicalPath)));
        if(filePlan.authoredPath!=null&&!filePlan.authoredPath.trim().isEmpty())
            diagnostic.put("authoredPath",att.server.api.internal.DiagnosticSanitizer.redactText(filePlan.authoredPath));
        if(filePlan.callSite!=null&&!filePlan.callSite.trim().isEmpty())
            diagnostic.put("callSite",att.server.api.internal.DiagnosticSanitizer.redactText(filePlan.callSite));
        return failDiagnostic(diagnostic,error);
    }
    private int failDiagnostic(Map<String,Object> diagnostic,Throwable error) throws Exception {
        if(error!=null) {
            java.io.StringWriter trace=new java.io.StringWriter();
            error.printStackTrace(new java.io.PrintWriter(trace));
            String protectedTrace=att.security.SecretProtection.text(trace.toString());
            if(protectedTrace.length()>12000)protectedTrace=protectedTrace.substring(0,12000)+"\n... worker trace truncated ...";
            diagnostic.put("protectedCause",protectedTrace);
        }
        emit(WorkerEvent.Type.DIAGNOSTIC,diagnostic);
        emitResult(fields("status","INVALID","exitCode",2,"result",fields("executionId",null,"status","INVALID","exitCode",2)));
        return 2;
    }
    private static Map<String,Object> fields(Object... values) { Map<String,Object> map=new LinkedHashMap<String,Object>(); for(int i=0;i+1<values.length;i+=2)map.put(String.valueOf(values[i]),values[i+1]); return map; }
    private static boolean bool(Boolean value) { return Boolean.TRUE.equals(value); }
    private static String text(Map<String,Object> value,String key) { String found=optionalText(value,key); if(found==null||found.trim().isEmpty())throw new IllegalArgumentException("target."+key+" is required"); return found; }
    private static String optionalText(Map<String,Object> value,String key) { Object found=value.get(key); return found==null?null:String.valueOf(found); }
    private static Path path(String value) { return value==null?null:Paths.get(value); }
    private static List<Path> paths(List<String> values) { List<Path> out=new ArrayList<Path>(); if(values!=null)for(String value:values)out.add(Paths.get(value)); return out; }
    private static java.util.Set<String> set(List<String> values) { return new java.util.LinkedHashSet<String>(values==null?Collections.<String>emptyList():values); }
}
