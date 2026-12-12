package att.server;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Persisted definition and public view of one package-backed scheduled job. */
final class LoadSchedule {
    public String schemaVersion="att-schedule/v2";
    public Map<String,Object> runInput;
    public String id;
    public String name;
    public String sourceJobId;
    /** Informational provenance only; execution always uses this schedule's own snapshot. */
    public String savedScenarioId;
    public Long savedScenarioRevision;
    public String description;
    public List<String> tags=List.of();
    public String packageId;
    /** Missing legacy values deserialize as Load to preserve existing stored schedules. */
    public String jobType="load";
    public String scenario;
    public Map<String,Object> listSummary;
    /** Server-validated immutable scenario snapshot for schedules created from a UI draft. */
    public Map<String,Object> inlineScenario;
    /** Marks a Server-validated package-file snapshot; this does not depend on browser Inline Load policy. */
    public boolean catalogSnapshot;
    /** Server-validated immutable Debug input snapshot; secret defaults use path-bound keep markers. */
    public Map<String,Object> inlineDebugInput;
    /** Effective, validated Testdata imports retained without the other inline Debug values. */
    public List<String> inlineDebugTestdataPaths;
    public String debugTargetType;
    public String debugTargetId;
    public String debugResourceId;
    public String expectedRevisionDigest;
    /** Null inherits the server default, including for migrated records. */
    public String packageChangePolicy;
    /** Server-private identity pin; never expose a host filesystem path. */
    public String packageRootIdentity;
    public String sourceStatus;
    public String currentRevisionDigest;
    /** Published immutable Package source token observed after this snapshot was approved. */
    public String currentSourceRevision;
    /** Central Config refresh state; execution keeps the approved Config snapshot until reviewed. */
    public String configurationStatus;
    /** Typed, value-free source provenance for this immutable execution snapshot. */
    public Map<String,Object> sourceProvenance;
    /** Durable live-source replay identity. It stores no source bytes and no approval expiry. */
    public Map<String,Object> liveSourceProvenance;
    /** Internal lease identity; never exposed in the Schedule API. */
    public String sourceLeaseId;
    public String autoPauseReason;
    public String autoPausedAt;
    public String loadModel;
    public String config;
    public String environment;
    public Map<String,Object> configuration;
    public String timezone;
    public String cron;
    /** ISO-8601 instant for a single firing; mutually exclusive with cron. */
    public String runAt;
    public Map<String,String> load=new LinkedHashMap<>();
    public int maxConcurrentRuns=1;
    public boolean enabled;
    public String createdBy;
    /** User identity used for automatic occurrences; old records without it are migrated on manual trigger. */
    public String executionPrincipal;
    /** Non-null when an active USER explicitly adopted a legacy ADMIN-created schedule. */
    public String executionIdentityMigratedFrom;
    public String executionIdentityMigratedBy;
    public String executionIdentityMigratedAt;
    public String createdAt;
    public String updatedBy;
    public String updatedAt;
    /** Monotonic definition revision, including legacy records whose initial value is zero. */
    public long definitionVersion;
    /** Current immutable execution snapshot revision; legacy rows start at one. */
    public long snapshotVersion=1;
    public List<Map<String,Object>> snapshotHistory=List.of();
    public String nextRunAt;
    /** Execution-only result from the latest inspection; never persisted with the schedule definition. */
    transient boolean validatedSensitiveSource;

    LoadSchedule copy() {
        LoadSchedule copy=new LoadSchedule();
        copy.schemaVersion=schemaVersion;copy.runInput=runInput==null?null:ServerRuntime.JSON.convertValue(runInput,Map.class);
        copy.listSummary=listSummary==null?null:new LinkedHashMap<>(listSummary);
        copy.sourceJobId=sourceJobId;copy.savedScenarioId=savedScenarioId;copy.savedScenarioRevision=savedScenarioRevision;copy.id=id;copy.name=name;copy.description=description;copy.packageId=packageId;copy.jobType=jobType==null?"load":jobType;copy.scenario=scenario;
        copy.inlineScenario=inlineScenario==null?null:ServerRuntime.JSON.convertValue(inlineScenario,Map.class);copy.catalogSnapshot=catalogSnapshot;copy.loadModel=loadModel;
        copy.inlineDebugInput=inlineDebugInput==null?null:new LinkedHashMap<>(inlineDebugInput);
        copy.inlineDebugTestdataPaths=inlineDebugTestdataPaths==null?null:List.copyOf(inlineDebugTestdataPaths);
        copy.debugTargetType=debugTargetType;copy.debugTargetId=debugTargetId;copy.debugResourceId=debugResourceId;
        copy.expectedRevisionDigest=expectedRevisionDigest;copy.packageChangePolicy=packageChangePolicy;copy.packageRootIdentity=packageRootIdentity;
        copy.sourceStatus=sourceStatus;copy.currentRevisionDigest=currentRevisionDigest;copy.autoPauseReason=autoPauseReason;copy.autoPausedAt=autoPausedAt;
        copy.currentSourceRevision=currentSourceRevision;copy.configurationStatus=configurationStatus;
        copy.sourceProvenance=sourceProvenance==null?null:ServerRuntime.JSON.convertValue(sourceProvenance,Map.class);
        copy.liveSourceProvenance=liveSourceProvenance==null?null:ServerRuntime.JSON.convertValue(liveSourceProvenance,Map.class);
        copy.sourceLeaseId=sourceLeaseId;
        copy.tags=tags==null?List.of():List.copyOf(tags);
        copy.configuration=configuration==null?null:att.server.api.ConfigurationSnapshot.copy(configuration);
        copy.config=config;copy.environment=environment;copy.timezone=timezone;copy.cron=cron;copy.runAt=runAt;
        copy.load=load==null?new LinkedHashMap<>():new LinkedHashMap<>(load);copy.maxConcurrentRuns=maxConcurrentRuns;copy.enabled=enabled;
        copy.createdBy=createdBy;copy.executionPrincipal=executionPrincipal;
        copy.executionIdentityMigratedFrom=executionIdentityMigratedFrom;copy.executionIdentityMigratedBy=executionIdentityMigratedBy;
        copy.executionIdentityMigratedAt=executionIdentityMigratedAt;
        copy.createdAt=createdAt;copy.updatedBy=updatedBy;copy.updatedAt=updatedAt;copy.definitionVersion=definitionVersion;copy.snapshotVersion=snapshotVersion;copy.snapshotHistory=snapshotHistory==null?List.of():ServerRuntime.JSON.convertValue(snapshotHistory,List.class);copy.nextRunAt=nextRunAt;
        copy.validatedSensitiveSource=validatedSensitiveSource;
        return copy;
    }

    Instant nextRunInstant(){return nextRunAt==null?null:Instant.parse(nextRunAt);}
    static boolean sameInstant(String left,String right) {
        if(left==null||right==null)return left==null&&right==null;
        try{return Instant.parse(left).equals(Instant.parse(right));}
        catch(DateTimeParseException invalid){return left.equals(right);}
    }
    String effectiveJobType(){
        if(schemaVersion!=null&&!"att-schedule/v2".equals(schemaVersion))throw new IllegalArgumentException("Unsupported schedule schemaVersion");
        if(jobType==null||"load".equals(jobType))return "load";
        if("run".equals(jobType)||"debug".equals(jobType))return jobType;
        throw new IllegalArgumentException("Unsupported scheduled execution type");
    }
}
