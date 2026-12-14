package att.server;

import att.server.api.WorkerRequest;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Collections;
import java.io.OutputStream;

final class Job {
    final String id,command,packageId,principal;
    String scheduleOccurrenceId, originatingScheduleId;
    String submissionSource="manual",scheduleOwner,executionPrincipal,submittedBy,triggeredBy;
    String executionSpec, replayUnavailable, rerunOfJobId, replayIntent, replayOwner;
    String sourceLeaseId;
    Map<String,Object> sourceProvenance;
    volatile String acceptedPackageTreeDigest;
    volatile java.nio.file.Path acceptedCentralSourceRoot;
    volatile String acceptedCentralTreeDigest;
    final Instant createdAt=Instant.now();
    volatile long requestReceivedNanos=System.nanoTime();
    volatile long admittedNanos,workerStartedNanos,workerSpawnStartedNanos,workerSpawnedNanos;
    volatile long workerReadyNanos,executionReadyNanos,resultReceivedNanos,workerTerminatedNanos;
    volatile WorkerRequest request;
    /** In-memory cleanup routing hint set only after an exact durable H2 owner readback. */
    volatile boolean managedSourceOwnerRecorded;
    volatile String status="QUEUED";
    volatile Instant startedAt,finishedAt;
    volatile Long workerPid;
    volatile Instant workerStartTime;
    volatile Integer exitCode;
    volatile String resultJson,diagnosticJson;
    volatile Map<String,Object> workerMetrics;
    volatile Map<String,Object> protocolDiagnostic;
    volatile Map<String,Object> journalDiagnostic;
    volatile Map<String,Object> targetIdentity;
    volatile Map<String,Object> loadProgress;
    volatile String loadProgressJson;
    volatile boolean loadProgressPersistenceDegraded;
    volatile long lastLoadProgressPersistenceAttemptNanos;
    final List<Map<String,Object>> loadProgressHistory=new ArrayList<>();
    final List<Map<String,Object>> loadCheckpointHistory=new ArrayList<>();
    final Map<Integer,Map<String,Object>> loadProgressTrend=new LinkedHashMap<>();
    volatile String primaryDiagnosticJson;
    final List<Map<String,Object>> secondaryDiagnostics=new ArrayList<>();
    volatile boolean resultReceived;
    volatile boolean cancelRequested;
    volatile OutputStream workerControlStream;
    volatile String workerDispatch="cold";
    volatile String prewarmFallbackReason;
    volatile Double prewarmEligibilityMs;
    volatile Double prewarmLeaseMs,prewarmBootstrapMs;
    volatile Process process;
    volatile WorkerProcessFence processFence;
    final JobEvents events;
    Job(String id,String command,String packageId,String principal,WorkerRequest request,JobEvents events){this.id=id;this.command=command;this.packageId=packageId;this.principal=principal;this.request=request;this.events=events;}
    Map<String,Object> performance(){
        Map<String,Object> timings=new LinkedHashMap<>();
        addDuration(timings,"admissionMs",requestReceivedNanos,admittedNanos);
        addDuration(timings,"queueWaitMs",admittedNanos,workerStartedNanos);
        addDuration(timings,"workerPreparationMs",workerStartedNanos,workerSpawnStartedNanos);
        addDuration(timings,"workerSpawnMs",workerSpawnStartedNanos,workerSpawnedNanos);
        addDuration(timings,"workerReadyMs",workerSpawnedNanos,workerReadyNanos);
        addDuration(timings,"executionReadyMs",workerReadyNanos,executionReadyNanos);
        addDuration(timings,"workerLifetimeMs",workerSpawnedNanos,workerTerminatedNanos);
        addDuration(timings,"resultToTerminationMs",resultReceivedNanos,workerTerminatedNanos);
        Map<String,Object> performance=new LinkedHashMap<>();
        performance.put("workerDispatch",workerDispatch);
        if(prewarmFallbackReason!=null)performance.put("prewarmFallbackReason",prewarmFallbackReason);
        if(prewarmEligibilityMs!=null)timings.put("prewarmEligibilityMs",prewarmEligibilityMs);
        if(prewarmLeaseMs!=null)timings.put("prewarmLeaseMs",prewarmLeaseMs);
        if(prewarmBootstrapMs!=null)timings.put("prewarmBootstrapMs",prewarmBootstrapMs);
        addDuration(timings,"firstMeaningfulEventMs",requestReceivedNanos,executionReadyNanos);
        if(!timings.isEmpty())performance.put("timings",timings);
        if(workerMetrics!=null&&!workerMetrics.isEmpty())performance.put("worker",new LinkedHashMap<>(workerMetrics));
        return performance;
    }
    private static void addDuration(Map<String,Object> target,String name,long start,long end){
        if(start>0&&end>=start)target.put(name,(end-start)/1_000_000.0);
    }
    synchronized Map<String,Object> view(){Map<String,Object> m=new LinkedHashMap<>();m.put("jobId",id);if(rerunOfJobId!=null)m.put("rerunOfJobId",rerunOfJobId);m.put("command",command);m.put("executionType",executionType(command));m.put("packageId",packageId);m.put("principal",principal);m.put("submissionSource",submissionSource);m.put("originatingScheduleId",originatingScheduleId);m.put("scheduleId",originatingScheduleId);m.put("scheduleOwner",scheduleOwner);m.put("executionPrincipal",executionPrincipal);m.put("submittedBy",submittedBy);m.put("triggeredBy",triggeredBy);m.put("status",status);if(targetIdentity!=null)m.put("targetIdentity",targetIdentity);if(sourceProvenance!=null)m.put("sourceProvenance",sourceProvenance);if(loadProgress!=null){m.put("loadProgress",loadProgress);m.put("loadProgressHistory",List.copyOf(loadProgressHistory));m.put("loadProgressTrend",List.copyOf(loadProgressTrend.values()));m.put("loadCheckpointHistory",List.copyOf(loadCheckpointHistory));}if(request.configurationProvenance!=null)m.put("configuration",request.configurationProvenance);if(request.configurationProvenance!=null&&request.configurationProvenance.get("environment") instanceof String)m.put("environment",request.configurationProvenance.get("environment"));m.put("createdAt",createdAt.toString());m.put("startedAt",startedAt==null?null:startedAt.toString());m.put("finishedAt",finishedAt==null?null:finishedAt.toString());m.put("exitCode",exitCode);Map<String,Object> performance=performance();if(!performance.isEmpty())m.put("performance",performance);return m;}
    static String executionType(String command){return "debug".equals(command)?"run":command;}
    synchronized boolean terminal(){return "PASS".equals(status)||"FAIL".equals(status)||"ERROR".equals(status)||"INVALID".equals(status)||"CANCELLED".equals(status);}
}
