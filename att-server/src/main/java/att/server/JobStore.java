package att.server;

import com.fasterxml.jackson.databind.JsonNode;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** H2-backed bounded control-plane metadata store. Evidence remains on disk under each job directory. */
final class JobStore implements AutoCloseable {
    static final Duration REPLAY_INTENT_RETENTION=Duration.ofDays(30);

    static void rollbackPreservingFailure(Connection connection, Throwable primary) {
        try { connection.rollback(); }
        catch (Exception rollbackFailure) { if (rollbackFailure != primary) primary.addSuppressed(rollbackFailure); }
    }
    private static final Object DRIVER_LIFECYCLE=new Object();
    private static final Set<String> VALIDATION_OUTCOMES=Set.of("PASS","INVALID","PARTIAL");
    private static int openStores;
    private volatile boolean closed;
    /** Keeps the embedded database open until the owning runtime closes. Query connections remain short-lived. */
    private Connection databaseAnchor;
    private final String url;
    private final int scheduleHistoryLimit;
    private static final String LOAD_SCHEDULE_PREFIX = "load-schedule:";
    private static final String DEBUG_SCHEDULE_PREFIX = "debug-schedule:";

    /** Returns the schedule id for a scheduled-job principal, or null for direct/other principals. */
    private static String scheduledScheduleId(String principal) {
        if (principal == null) return null;
        if (principal.startsWith(LOAD_SCHEDULE_PREFIX) && principal.length() > LOAD_SCHEDULE_PREFIX.length())
            return principal.substring(LOAD_SCHEDULE_PREFIX.length());
        if (principal.startsWith(DEBUG_SCHEDULE_PREFIX) && principal.length() > DEBUG_SCHEDULE_PREFIX.length())
            return principal.substring(DEBUG_SCHEDULE_PREFIX.length());
        return null;
    }

    boolean isActiveUser(String login) throws Exception {
        Map<String,Object> user = login == null ? null : authUser(login);
        return user != null && Boolean.TRUE.equals(user.get("active")) && "USER".equals(user.get("role"));
    }

    private boolean isLocalAdmin(String login) throws Exception {
        Map<String,Object> user = login == null ? null : authUser(login);
        return user != null && Boolean.TRUE.equals(user.get("active")) && "ADMIN".equals(user.get("role"));
    }

    JobStore(ServerConfig config) throws Exception {
        scheduleHistoryLimit=config.scheduling.maxExecutionsPerSchedule;
        url="jdbc:h2:file:"+config.dataDir.resolve("db/att-server").toString().replace('\\','/')+";DB_CLOSE_ON_EXIT=FALSE;AUTO_SERVER=FALSE;WRITE_DELAY=0";
        java.nio.file.Files.createDirectories(config.dataDir.resolve("db"));
        synchronized(DRIVER_LIFECYCLE){
            java.sql.Driver driver=org.h2.Driver.load();
            boolean registered=false;java.util.Enumeration<java.sql.Driver> drivers=DriverManager.getDrivers();
            while(drivers.hasMoreElements())if(drivers.nextElement()==driver)registered=true;
            if(!registered)DriverManager.registerDriver(driver);
            openStores++;
        }
        try(Connection c=connect(); Statement s=c.createStatement()) {
            databaseAnchor=connect();
            s.execute("CREATE TABLE IF NOT EXISTS jobs (job_id VARCHAR(80) PRIMARY KEY, command VARCHAR(16) NOT NULL, package_id VARCHAR(64) NOT NULL, principal VARCHAR(256) NOT NULL, status VARCHAR(24) NOT NULL, created_at VARCHAR(40) NOT NULL, started_at VARCHAR(40), finished_at VARCHAR(40), worker_pid BIGINT, worker_start_time VARCHAR(40), att_version VARCHAR(32) NOT NULL, exit_code INT, result_json CLOB, diagnostic_json CLOB, performance_json CLOB, request_summary CLOB NOT NULL)");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS worker_start_time VARCHAR(40)");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS managed_source_released BOOLEAN DEFAULT FALSE NOT NULL");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS managed_source_release_reason VARCHAR(32)");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS managed_source_release_status VARCHAR(24)");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS managed_source_release_exit_code INT");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS managed_source_released_at VARCHAR(40)");
            boolean cleanupMarkerExisted;
            try(ResultSet columns=c.getMetaData().getColumns(null,null,"JOBS","MANAGED_SOURCE_CLEANUP_COMPLETE")) {
                cleanupMarkerExisted=columns.next();
            }
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS managed_source_cleanup_complete BOOLEAN DEFAULT TRUE NOT NULL");
            s.execute("ALTER TABLE jobs ALTER COLUMN managed_source_cleanup_complete SET DEFAULT TRUE");
            if(!cleanupMarkerExisted)s.execute("UPDATE jobs SET managed_source_cleanup_complete=FALSE");
            backfillLegacyManagedSourceCleanup(c);
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS att_version VARCHAR(32) DEFAULT 'unknown' NOT NULL");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS performance_json CLOB");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS archive_metrics_json CLOB");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS worker_quarantined BOOLEAN DEFAULT FALSE NOT NULL");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS artifact_recovery BOOLEAN DEFAULT TRUE NOT NULL");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS load_report_recovery BOOLEAN DEFAULT TRUE NOT NULL");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS load_report_publication_pending BOOLEAN DEFAULT FALSE NOT NULL");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS retention_state VARCHAR(16)");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS retention_bytes BIGINT");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS pinned BOOLEAN DEFAULT FALSE NOT NULL");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS pinned_at VARCHAR(40)");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS pinned_by VARCHAR(256)");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS pin_reason VARCHAR(200)");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS retention_actor VARCHAR(256)");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS delete_requested_at BIGINT");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS target_identity CLOB");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS target_sort VARCHAR(600) DEFAULT 'Unknown target' NOT NULL");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS target_group VARCHAR(64) DEFAULT 'legacy' NOT NULL");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS load_progress_json CLOB");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS environment VARCHAR(128) DEFAULT '' NOT NULL");
            s.execute("CREATE INDEX IF NOT EXISTS jobs_target_page_idx ON jobs(target_sort,target_group,created_at,job_id)");
            s.execute("CREATE INDEX IF NOT EXISTS jobs_created_page_idx ON jobs(created_at,job_id)");
            s.execute("CREATE INDEX IF NOT EXISTS jobs_retry_source_idx ON jobs(principal,package_id,command,finished_at,job_id)");
            s.execute("CREATE INDEX IF NOT EXISTS jobs_delete_requested_idx ON jobs(retention_state,delete_requested_at,job_id)");
            s.execute("CREATE INDEX IF NOT EXISTS jobs_artifact_recovery_idx ON jobs(artifact_recovery,job_id)");
            s.execute("CREATE INDEX IF NOT EXISTS jobs_load_report_recovery_idx ON jobs(load_report_recovery,command,job_id)");
            s.execute("CREATE INDEX IF NOT EXISTS jobs_load_report_pending_idx ON jobs(load_report_publication_pending,command,finished_at,job_id)");
            s.execute("CREATE TABLE IF NOT EXISTS job_worker_processes (job_id VARCHAR(80) NOT NULL, process_pid BIGINT NOT NULL, process_start_time VARCHAR(40), PRIMARY KEY(job_id,process_pid), FOREIGN KEY(job_id) REFERENCES jobs(job_id) ON DELETE CASCADE)");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS schedule_occurrence_id VARCHAR(160)");
            s.execute("CREATE UNIQUE INDEX IF NOT EXISTS jobs_schedule_occurrence_uq ON jobs(schedule_occurrence_id)");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS execution_spec CLOB");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS target_search_version INT DEFAULT 0 NOT NULL");
            s.execute("CREATE INDEX IF NOT EXISTS jobs_target_search_version_idx ON jobs(target_search_version,job_id)");
            s.execute("CREATE TABLE IF NOT EXISTS job_targets (job_id VARCHAR(80) NOT NULL, target_type VARCHAR(16) NOT NULL, target_id VARCHAR(1024) NOT NULL, PRIMARY KEY(job_id,target_type,target_id), FOREIGN KEY(job_id) REFERENCES jobs(job_id) ON DELETE CASCADE)");
            s.execute("CREATE INDEX IF NOT EXISTS job_targets_identifier_idx ON job_targets(target_id,job_id)");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS replay_owner VARCHAR(256)");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS originating_schedule_id VARCHAR(40)");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS submission_source VARCHAR(16)");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS schedule_owner VARCHAR(256)");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS execution_principal VARCHAR(256)");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS submitted_by VARCHAR(256)");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS triggered_by VARCHAR(256)");
            s.execute("UPDATE jobs SET originating_schedule_id=CASE WHEN principal LIKE 'load-schedule:%' THEN SUBSTRING(principal,15) WHEN principal LIKE 'debug-schedule:%' THEN SUBSTRING(principal,16) ELSE originating_schedule_id END WHERE originating_schedule_id IS NULL AND (principal LIKE 'load-schedule:%' OR principal LIKE 'debug-schedule:%')");
            s.execute("UPDATE jobs SET submission_source=CASE WHEN originating_schedule_id IS NOT NULL OR principal LIKE 'load-schedule:%' OR principal LIKE 'debug-schedule:%' THEN 'scheduled' ELSE 'manual' END WHERE submission_source IS NULL");
            s.execute("UPDATE jobs SET execution_principal=principal WHERE execution_principal IS NULL AND principal NOT LIKE 'load-schedule:%' AND principal NOT LIKE 'debug-schedule:%' AND principal<>'anonymous' AND principal NOT LIKE '%(anonym)'");
            s.execute("CREATE INDEX IF NOT EXISTS jobs_provenance_source_idx ON jobs(submission_source,created_at,job_id)");
            s.execute("CREATE INDEX IF NOT EXISTS jobs_provenance_execution_idx ON jobs(execution_principal,created_at,job_id)");
            s.execute("CREATE INDEX IF NOT EXISTS jobs_provenance_owner_idx ON jobs(schedule_owner,created_at,job_id)");
            s.execute("CREATE INDEX IF NOT EXISTS jobs_provenance_trigger_idx ON jobs(triggered_by,created_at,job_id)");
            s.execute("CREATE TABLE IF NOT EXISTS job_replay_intents (principal VARCHAR(256) NOT NULL, intent_id VARCHAR(80) NOT NULL, source_job_id VARCHAR(80) NOT NULL, job_id VARCHAR(80) NOT NULL, expires_at BIGINT, PRIMARY KEY(principal,intent_id))");
            s.execute("ALTER TABLE job_replay_intents ADD COLUMN IF NOT EXISTS expires_at BIGINT");
            s.execute("UPDATE job_replay_intents SET expires_at="+(System.currentTimeMillis()+REPLAY_INTENT_RETENTION.toMillis())+" WHERE expires_at IS NULL");
            s.execute("CREATE INDEX IF NOT EXISTS job_replay_intents_expiry_idx ON job_replay_intents(expires_at)");
            s.execute("CREATE TABLE IF NOT EXISTS validation_records (validation_id VARCHAR(40) PRIMARY KEY, actor VARCHAR(256) NOT NULL, all_scope BOOLEAN DEFAULT FALSE NOT NULL, scope VARCHAR(16) NOT NULL, package_id VARCHAR(64), target VARCHAR(1024), environment VARCHAR(128), state VARCHAR(16) NOT NULL, phase VARCHAR(64), request_id VARCHAR(128) NOT NULL, submitted_at VARCHAR(40) NOT NULL, started_at VARCHAR(40), finished_at VARCHAR(40), queue_elapsed_ms BIGINT, execution_elapsed_ms BIGINT, total_elapsed_ms BIGINT, source_revision VARCHAR(128), plan_json CLOB NOT NULL, report_json CLOB, error_code VARCHAR(80), error_message VARCHAR(512), record_bytes BIGINT NOT NULL)");
            s.execute("ALTER TABLE validation_records ADD COLUMN IF NOT EXISTS overall_status VARCHAR(16)");
            backfillValidationOutcomeSummaries(c);
            s.execute("CREATE INDEX IF NOT EXISTS validation_records_owner_page_idx ON validation_records(actor,submitted_at,validation_id)");
            s.execute("CREATE INDEX IF NOT EXISTS validation_records_retention_idx ON validation_records(state,submitted_at)");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS replay_unavailable VARCHAR(240)");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS rerun_of_job_id VARCHAR(80)");
            s.execute("ALTER TABLE jobs ADD COLUMN IF NOT EXISTS replay_intent VARCHAR(80)");
            s.execute("CREATE UNIQUE INDEX IF NOT EXISTS jobs_replay_intent_uq ON jobs(principal,replay_intent)");
            s.execute("CREATE TABLE IF NOT EXISTS audit (audit_id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, principal VARCHAR(256) NOT NULL, action VARCHAR(32) NOT NULL, job_id VARCHAR(80), package_id VARCHAR(64), created_at VARCHAR(40) NOT NULL, outcome VARCHAR(32) NOT NULL)");
            s.execute("ALTER TABLE audit ALTER COLUMN outcome VARCHAR(2048)");
            s.execute("ALTER TABLE audit ADD COLUMN IF NOT EXISTS detail VARCHAR(200)");
            s.execute("CREATE TABLE IF NOT EXISTS source_publication_audit (transaction_id VARCHAR(40) PRIMARY KEY, principal VARCHAR(256) NOT NULL, action VARCHAR(32) NOT NULL, domain VARCHAR(64) NOT NULL, scope_id VARCHAR(128) NOT NULL, outcome VARCHAR(32) NOT NULL, before_revision VARCHAR(64) NOT NULL, after_revision VARCHAR(64) NOT NULL, request_id VARCHAR(128), resources_json CLOB NOT NULL, created_at VARCHAR(40) NOT NULL, before_snapshot_id VARCHAR(40), after_snapshot_id VARCHAR(40), validation_revision VARCHAR(64), activation_status VARCHAR(32) DEFAULT 'UNKNOWN' NOT NULL, restored_from_snapshot_id VARCHAR(40))");
            s.execute("ALTER TABLE source_publication_audit ADD COLUMN IF NOT EXISTS before_snapshot_id VARCHAR(40)");
            s.execute("ALTER TABLE source_publication_audit ADD COLUMN IF NOT EXISTS after_snapshot_id VARCHAR(40)");
            s.execute("ALTER TABLE source_publication_audit ADD COLUMN IF NOT EXISTS validation_revision VARCHAR(64)");
            s.execute("ALTER TABLE source_publication_audit ADD COLUMN IF NOT EXISTS activation_status VARCHAR(32) DEFAULT 'UNKNOWN' NOT NULL");
            s.execute("ALTER TABLE source_publication_audit ADD COLUMN IF NOT EXISTS restored_from_snapshot_id VARCHAR(40)");
            s.execute("CREATE TABLE IF NOT EXISTS saved_load_scenario_owners (owner_subject VARCHAR(320) PRIMARY KEY)");
            s.execute("CREATE TABLE IF NOT EXISTS saved_load_scenarios (scenario_id VARCHAR(40) PRIMARY KEY, owner_subject VARCHAR(320) NOT NULL, package_id VARCHAR(64) NOT NULL, name VARCHAR(120) NOT NULL, description VARCHAR(1000) NOT NULL, tags_json CLOB NOT NULL, authored_json CLOB NOT NULL, model VARCHAR(32) NOT NULL, source_revision VARCHAR(64), revision BIGINT NOT NULL, created_at VARCHAR(40) NOT NULL, updated_at VARCHAR(40) NOT NULL)");
            s.execute("CREATE INDEX IF NOT EXISTS saved_load_scenarios_owner_updated_idx ON saved_load_scenarios(owner_subject,updated_at,scenario_id)");
            s.execute("CREATE TABLE IF NOT EXISTS load_schedules (schedule_id VARCHAR(40) PRIMARY KEY, schedule_json CLOB NOT NULL, enabled BOOLEAN NOT NULL, next_run_at VARCHAR(40), updated_at VARCHAR(40) NOT NULL)");
            s.execute("CREATE INDEX IF NOT EXISTS load_schedules_due_idx ON load_schedules(enabled,next_run_at)");
            s.execute("CREATE TABLE IF NOT EXISTS load_schedule_executions (occurrence_id VARCHAR(160) PRIMARY KEY, schedule_id VARCHAR(40) NOT NULL, scheduled_for VARCHAR(40) NOT NULL, status VARCHAR(32) NOT NULL, reason VARCHAR(240), job_id VARCHAR(80), trigger_type VARCHAR(16) NOT NULL, created_at VARCHAR(40) NOT NULL)");
            s.execute("ALTER TABLE load_schedule_executions ADD COLUMN IF NOT EXISTS triggered_by VARCHAR(256)");
            s.execute("CREATE TABLE IF NOT EXISTS auth_users (login_id VARCHAR(120) PRIMARY KEY, display_name VARCHAR(120) NOT NULL, password_hash VARCHAR(512) NOT NULL, role VARCHAR(16) NOT NULL, active BOOLEAN NOT NULL, updated_at VARCHAR(40) NOT NULL)");
            s.execute("ALTER TABLE auth_users ADD COLUMN IF NOT EXISTS csrf_token VARCHAR(64)");
            s.execute("ALTER TABLE auth_users ADD COLUMN IF NOT EXISTS account_id VARCHAR(36)");
            s.execute("UPDATE auth_users SET account_id=RANDOM_UUID() WHERE account_id IS NULL");
            s.execute("CREATE TABLE IF NOT EXISTS auth_sessions (token_hash VARCHAR(64) PRIMARY KEY, login_id VARCHAR(120) NOT NULL, csrf_token VARCHAR(64) NOT NULL, created_at BIGINT NOT NULL, last_seen BIGINT NOT NULL, absolute_expiry BIGINT NOT NULL)");
            s.execute("CREATE TABLE IF NOT EXISTS auth_bootstrap_claim (claim_id INT PRIMARY KEY, claimed_at VARCHAR(40) NOT NULL)");
            s.execute("CREATE TABLE IF NOT EXISTS user_preferences (subject_id VARCHAR(320) PRIMARY KEY, language VARCHAR(16), theme VARCHAR(16), version BIGINT NOT NULL, updated_at VARCHAR(40) NOT NULL)");
            s.execute("CREATE INDEX IF NOT EXISTS user_preferences_updated_idx ON user_preferences(updated_at)");
            s.execute("CREATE INDEX IF NOT EXISTS load_schedule_execution_history_idx ON load_schedule_executions(schedule_id,scheduled_for)");
        } catch(Exception failed){close();throw failed;}
    }
    /** One resumable transaction; startup never reads historical private snapshots.
     * The single migration executor needs no row locks: a concurrent delete either cascades
     * indexed targets or causes this entire batch to roll back and retry without the deleted row.
     */
    int backfillSearchTargetsBatch() throws Exception {
        try(Connection c=connect()) {
            c.setAutoCommit(false);
            try {
                List<String[]> batch=new ArrayList<>();
                try(Statement statement=c.createStatement();ResultSet rows=statement.executeQuery("SELECT job_id,execution_spec,target_identity,package_id FROM jobs WHERE target_search_version=0 ORDER BY job_id LIMIT 100")) {
                    while(rows.next())batch.add(new String[]{rows.getString(1),rows.getString(2),rows.getString(3),rows.getString(4)});
                }
                for(String[] row:batch) {
                    if(Thread.currentThread().isInterrupted())throw new InterruptedException("Target indexing stopped");
                    Set<Map<String,String>> targets=Set.of();
                    boolean invalidSnapshot=false,invalidIdentity=false;
                    if(row[1]!=null) {
                        try {targets=JobListIdentity.searchTargets(JobExecutionSpec.parse(row[1]).definition());}
                        catch(com.fasterxml.jackson.core.JsonProcessingException | IllegalArgumentException invalid) {invalidSnapshot=true;}
                    }
                    if(row[2]!=null) {
                        try {
                            var identity=ServerRuntime.JSON.readTree(row[2]);
                            if(identity==null||!identity.isObject())invalidIdentity=true;
                            else if(targets.isEmpty())targets=singleSearchTarget(identity);
                        }
                        catch(com.fasterxml.jackson.core.JsonProcessingException | IllegalArgumentException invalid) {invalidIdentity=true;}
                    }
                    writeSearchTargets(c,row[0],targets);
                    // Audit in the same transaction as targets/version; never log private CLOB content.
                    // SQL/storage/interruption failures remain outside the per-Job parse catches.
                    if(invalidSnapshot||invalidIdentity)try(PreparedStatement audit=c.prepareStatement("INSERT INTO audit(principal,action,job_id,package_id,created_at,outcome,detail) VALUES('system:target-index','JOB_TARGET_INDEX',?,?,?,?,?)")) {
                        audit.setString(1,row[0]);audit.setString(2,row[3]);audit.setString(3,Instant.now().toString());
                        audit.setString(4,targets.isEmpty()?"INVALID_METADATA_EMPTY":"INVALID_METADATA_FALLBACK");
                        audit.setString(5,"invalidSnapshot="+invalidSnapshot+";invalidIdentity="+invalidIdentity);audit.executeUpdate();
                    }
                }
                c.commit();return batch.size();
            } catch(Exception failure){rollbackPreservingFailure(c,failure);throw failure;}
        }
    }

    /** Backfills the metadata-only outcome column without relying on database-specific JSON functions. */
    private static void backfillValidationOutcomeSummaries(Connection connection) throws Exception {
        try(PreparedStatement rows=connection.prepareStatement(
                    "SELECT validation_id,report_json FROM validation_records WHERE overall_status IS NULL AND report_json IS NOT NULL");
                ResultSet result=rows.executeQuery();
                PreparedStatement update=connection.prepareStatement(
                    "UPDATE validation_records SET overall_status=? WHERE validation_id=? AND overall_status IS NULL")) {
            while(result.next()) {
                String validationId=result.getString(1);
                String outcome=null;
                try(java.io.Reader reportReader=result.getCharacterStream(2)) {
                    if(reportReader==null)continue;
                    JsonNode report=ServerRuntime.JSON.readTree(reportReader);
                    JsonNode value=report==null?null:report.get("overallStatus");
                    if(value!=null&&value.isTextual()&&VALIDATION_OUTCOMES.contains(value.textValue()))
                        outcome=value.textValue();
                } catch(java.io.IOException malformedLegacyReport) {
                    // A legacy report should not prevent Server startup; it remains available from its stored record.
                    continue;
                }
                if(outcome!=null) {
                    update.setString(1,outcome);update.setString(2,validationId);update.executeUpdate();
                }
            }
        }
    }
    static final class TargetSearchPendingException extends Exception { }
    private static boolean targetSearchPending(Connection c) throws Exception {
        try(Statement s=c.createStatement();ResultSet r=s.executeQuery("SELECT 1 FROM jobs WHERE target_search_version=0 LIMIT 1")){return r.next();}
    }
    private static Set<Map<String,String>> singleSearchTarget(com.fasterxml.jackson.databind.JsonNode identity) {
        if(identity==null||!identity.isObject()||!identity.path("type").isTextual()||!identity.path("id").isTextual())return Set.of();
        String type=identity.path("type").asText(),id=identity.path("id").asText();
        return Set.of("flow","template","tool","case").contains(type)&&!id.isBlank()&&id.length()<=512?Set.of(Map.of("type",type,"id",id)):Set.of();
    }
    private static void writeSearchTargets(Connection c,String jobId,Set<Map<String,String>> targets) throws Exception {
        try(PreparedStatement p=c.prepareStatement("MERGE INTO job_targets(job_id,target_type,target_id) KEY(job_id,target_type,target_id) VALUES(?,?,?)")) {
            for(var target:targets) {p.setString(1,jobId);p.setString(2,target.get("type"));p.setString(3,target.get("id").toLowerCase(java.util.Locale.ROOT));p.addBatch();}
            p.executeBatch();
        }
        try(PreparedStatement p=c.prepareStatement("UPDATE jobs SET target_search_version=1 WHERE job_id=?")){p.setString(1,jobId);p.executeUpdate();}
    }
    synchronized void insert(Job job,String summary) throws Exception {
        Set<Map<String,String>> targets=job.executionSpec==null?singleSearchTarget(ServerRuntime.JSON.readTree(summary).path("targetIdentity")):JobListIdentity.searchTargets(JobExecutionSpec.parse(job.executionSpec).definition());
        insert(job,summary,targets);
    }
    synchronized void insert(Job job,String summary,Set<Map<String,String>> targets) throws Exception {
        normalizeScheduledProvenance(job);
        insertNormalized(job,summary,targets);
    }

    private static void normalizeScheduledProvenance(Job job) {
        if(job.originatingScheduleId==null)job.originatingScheduleId=scheduledScheduleId(job.principal);
        if(job.originatingScheduleId!=null)job.submissionSource="scheduled";
    }

    /** Normalize JobStore-owned schedule fields once, before an immutable ownership intent is made. */
    static JobSourceSnapshotOwnership.AdmissionIntent prepareSourceOwnershipAdmission(Job job,String summary)
            throws Exception {
        if(job==null)throw new IllegalArgumentException("A Job is required to prepare source ownership");
        normalizeScheduledProvenance(job);
        return JobSourceSnapshotOwnership.prepareAdmissionIntent(job,summary);
    }

    /**
     * A cleanup marker is default-closed for rows whose request summary cannot be parsed.
     * Valid legacy summaries have no managed ownership key and are safe to retain/delete by
     * the existing history policy. Managed rows keep their durable marker across restarts.
     */
    private static void backfillLegacyManagedSourceCleanup(Connection connection) throws Exception {
        String after=null;
        while(true) {
            List<String> legacyIds=new ArrayList<>();
            // An empty page terminates even when a previous page advanced the cursor.
            String nextAfter=null;
            String query="SELECT job_id,request_summary FROM jobs WHERE managed_source_cleanup_complete=FALSE"
                    +(after==null?"":" AND job_id>?")+" ORDER BY job_id LIMIT 500";
            try(PreparedStatement scan=connection.prepareStatement(query)) {
                if(after!=null)scan.setString(1,after);
                try(ResultSet rows=scan.executeQuery()) {
                    while(rows.next()) {
                        String id=rows.getString(1);
                        nextAfter=id;
                        try {
                            JsonNode summary=ServerRuntime.JSON.readTree(rows.getString(2));
                            if(summary!=null&&summary.isObject()&&!summary.has("sourceSnapshotOwnership"))
                                legacyIds.add(id);
                        } catch(Exception malformed) {
                            // Preserve the Job row until its source-ownership status is known.
                        }
                    }
                }
            }
            if(nextAfter==null)break;
            if(!legacyIds.isEmpty())try(PreparedStatement mark=connection.prepareStatement(
                    "UPDATE jobs SET managed_source_cleanup_complete=TRUE "
                            +"WHERE job_id=? AND managed_source_cleanup_complete=FALSE")) {
                for(String id:legacyIds) {mark.setString(1,id);mark.addBatch();}
                mark.executeBatch();
            }
            after=nextAfter;
        }
    }

    private void insertNormalized(Job job,String summary,Set<Map<String,String>> targets) throws Exception {
        try(Connection c=connect()) {
            c.setAutoCommit(false);
            try {
                try(PreparedStatement p=c.prepareStatement("INSERT INTO jobs(job_id,command,package_id,principal,status,created_at,att_version,request_summary,schedule_occurrence_id,execution_spec,replay_unavailable,rerun_of_job_id,replay_intent,replay_owner,originating_schedule_id,target_identity,target_sort,target_group,environment,submission_source,schedule_owner,execution_principal,submitted_by,triggered_by,load_report_recovery,load_report_publication_pending,managed_source_cleanup_complete) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
                    p.setString(1,job.id);p.setString(2,job.command);p.setString(3,job.packageId);p.setString(4,job.principal);p.setString(5,job.status);p.setString(6,job.createdAt.toString());p.setString(7,ServerBuildInfo.PRODUCT);p.setString(8,summary);p.setString(9,job.scheduleOccurrenceId);p.setString(10,job.executionSpec);p.setString(11,job.replayUnavailable);p.setString(12,job.rerunOfJobId);p.setString(13,job.replayIntent);p.setString(14,job.replayOwner);p.setString(15,job.originatingScheduleId);
                    var metadata=ServerRuntime.JSON.readTree(summary);var identity=metadata.path("targetIdentity");
                    p.setString(16,identity.isObject()?identity.toString():null);
                    p.setString(17,identity.hasNonNull("type")?identity.path("type").asText()+" · "+identity.path("id").asText():"Unknown target");
                    p.setString(18,identity.path("signature").asText("legacy"));p.setString(19,metadata.path("environment").asText(""));
                    p.setString(20,job.submissionSource);p.setString(21,job.scheduleOwner);p.setString(22,job.executionPrincipal);p.setString(23,job.submittedBy);p.setString(24,job.triggeredBy);p.setBoolean(25,false);p.setBoolean(26,false);p.setBoolean(27,!metadata.has("sourceSnapshotOwnership"));p.executeUpdate();
                }
                writeSearchTargets(c,job.id,targets);
                if(job.replayIntent!=null)try(PreparedStatement p=c.prepareStatement("INSERT INTO job_replay_intents(principal,intent_id,source_job_id,job_id,expires_at) VALUES(?,?,?,?,?)")) {
                    p.setString(1,job.principal);p.setString(2,job.replayIntent);p.setString(3,job.rerunOfJobId);p.setString(4,job.id);
                    p.setLong(5,job.createdAt.plus(REPLAY_INTENT_RETENTION).toEpochMilli());p.executeUpdate();
                }
                c.commit();
            } catch(Exception failure){rollbackPreservingFailure(c,failure);throw failure;}
        }
    }

    /**
     * Offline ownership handoff seam. It writes only opaque source metadata into the existing
     * request_summary column, in the same transaction as the QUEUED Job row. ServerRuntime does
     * not call this method: a future integration must first agree how a finalized managed handle
     * is protected by the authoritative source store across this database commit.
     */
    synchronized void insertWithSourceOwnership(Job job, String summary, Set<Map<String,String>> targets,
            JobSourceSnapshotOwnership.Binding binding) throws Exception {
        if (job == null || binding == null || !binding.jobId().equals(job.id))
            throw new IllegalArgumentException("Source ownership must identify the inserted Job");
        JobSourceSnapshotOwnership.AdmissionIntent intent = prepareSourceOwnershipAdmission(job,summary);
        insertWithSourceOwnership(job,summary,targets,binding,intent);
    }

    /** Inserts the exact normalized Job intent captured before the source-store callback began. */
    synchronized void insertWithSourceOwnership(Job job, String summary, Set<Map<String,String>> targets,
            JobSourceSnapshotOwnership.Binding binding, JobSourceSnapshotOwnership.AdmissionIntent intent)
            throws Exception {
        if (job == null || binding == null || intent == null || !binding.jobId().equals(job.id)
                || !intent.jobId().equals(job.id))
            throw new IllegalArgumentException("Source ownership must identify the inserted Job intent");
        // Use the exact normalization values captured with the digest, even if a retry's Job
        // was reconstructed from older in-memory defaults.
        job.originatingScheduleId=intent.originatingScheduleId();
        job.submissionSource=intent.submissionSource();
        String enrichedSummary = JobSourceSnapshotOwnership.addBindingToRequestSummary(
                summary, binding, intent.digest());
        insertNormalized(job, enrichedSummary, targets);
    }

    /**
     * Reads private source ownership metadata without adding it to public Job views. A missing row
     * is positive absence at this database read; SQL failures propagate and must be treated as
     * unknown by any future reconciliation caller.
     */
    synchronized JobSourceSnapshotOwnership.Lookup sourceOwnership(String jobId) throws Exception {
        return readSourceOwnership(jobId, null);
    }

    /** Returns private source cleanup metadata without exposing it through public Job records. */
    synchronized Map<String,Object> privateJobSourceIdentity(String jobId) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement(
                "SELECT request_summary FROM jobs WHERE job_id=?")) {
            p.setString(1,jobId);
            try(ResultSet r=p.executeQuery()) {
                if(!r.next())return null;
                String summary=r.getString(1);
                if(summary==null)return Map.of();
                Map<?,?> details;
                try { details=ServerRuntime.JSON.readValue(summary,Map.class); }
                catch(Exception malformed) { throw new java.io.IOException("Private Job source metadata is unreadable",malformed); }
                Map<String,Object> identity=new java.util.LinkedHashMap<>();
                for(String key:List.of("sourceFormat","sourceInventoryDigest"))
                    if(details.get(key)!=null)identity.put(key,details.get(key));
                return identity;
            }
        }
    }

    /** Returns BOUND only when the persisted private intent proof matches this exact retry. */
    synchronized JobSourceSnapshotOwnership.Lookup sourceOwnershipForAdmissionIntent(String jobId,
            String expectedAdmissionIntentDigest) throws Exception {
        if (expectedAdmissionIntentDigest == null)
            return new JobSourceSnapshotOwnership.Lookup(
                    JobSourceSnapshotOwnership.LookupState.INVALID_METADATA, null);
        return readSourceOwnership(jobId, expectedAdmissionIntentDigest);
    }

    private JobSourceSnapshotOwnership.Lookup readSourceOwnership(String jobId,
            String expectedAdmissionIntentDigest) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT request_summary,managed_source_released FROM jobs WHERE job_id=?")) {
            p.setString(1,jobId);
            try(ResultSet r=p.executeQuery()) {
                if(!r.next()) return JobSourceSnapshotOwnership.absentJob();
                if(r.getBoolean(2)) return new JobSourceSnapshotOwnership.Lookup(
                        JobSourceSnapshotOwnership.LookupState.RELEASED, null);
                String summary=r.getString(1);
                JobSourceSnapshotOwnership.Lookup lookup = expectedAdmissionIntentDigest == null
                        ? JobSourceSnapshotOwnership.fromRequestSummary(summary)
                        : JobSourceSnapshotOwnership.fromRequestSummary(summary, expectedAdmissionIntentDigest);
                if(lookup.state()==JobSourceSnapshotOwnership.LookupState.BOUND
                        && !jobId.equals(lookup.binding().jobId()))
                    return new JobSourceSnapshotOwnership.Lookup(
                            JobSourceSnapshotOwnership.LookupState.INVALID_METADATA, null);
                return lookup;
            }
        }
    }

    /** Why a terminal managed RUN may release its owned source tree. */
    enum TerminalReleaseReason { WORKER_RESULT, WORKER_TERMINATED, NEVER_DISPATCHED }

    /** Terminal evidence snapshot matched exactly against the durable Job row. */
    record TerminalReleaseEvidence(TerminalReleaseReason reason, String status, Integer exitCode,
                                   Long workerPid, Instant workerStartTime) { }

    /**
     * Returns the immutable H2 cleanup authorization written only after a terminal managed
     * RUN with verified process quiescence (or proven non-dispatch). The original source
     * binding and admission digest remain in request_summary after the Job becomes RELEASED;
     * callers must still match them against the OWNED manifest and must re-check process
     * quiescence before removing any managed files. Receipts written before the reason
     * columns existed are accepted only under the original PASS criteria.
     */
    synchronized TerminalReleaseReceipt terminalRunReleaseReceipt(String jobId) throws Exception {
        try (Connection c=connect(); PreparedStatement p=c.prepareStatement(
                "SELECT request_summary,managed_source_released,command,status,finished_at,exit_code,result_json,worker_pid,worker_start_time,worker_quarantined,artifact_recovery,managed_source_release_reason,managed_source_release_status,managed_source_release_exit_code FROM jobs WHERE job_id=?")) {
            p.setString(1,jobId);
            try (ResultSet r=p.executeQuery()) {
                if (!r.next() || !r.getBoolean(2)) return null;
                String status=r.getString(4);
                int exitValue=r.getInt(6); Integer exitCode=r.wasNull()?null:exitValue;
                long pidValue=r.getLong(8); Long workerPid=r.wasNull()?null:pidValue;
                Instant workerStartTime=null;
                if (r.getString(9)!=null) {
                    try { workerStartTime=Instant.parse(r.getString(9)); }
                    catch (RuntimeException invalid) { return null; }
                }
                if (!"run".equals(r.getString(3)) || r.getString(5)==null
                        || r.getBoolean(10) || r.getBoolean(11)) return null;
                String reasonText=r.getString(12);
                TerminalReleaseReason reason;
                if (reasonText==null) {
                    // Legacy PASS receipt: exactly the original criteria, nothing wider.
                    if (!"PASS".equals(status) || !Integer.valueOf(0).equals(exitCode)
                            || r.getString(7)==null || workerPid==null || workerPid<=0
                            || workerStartTime==null) return null;
                    reason=TerminalReleaseReason.WORKER_RESULT;
                } else {
                    try { reason=TerminalReleaseReason.valueOf(reasonText); }
                    catch (IllegalArgumentException unknown) { return null; }
                    int recordedExit=r.getInt(14); Integer recordedExitCode=r.wasNull()?null:recordedExit;
                    // The recorded terminal identity must still match the row; a mutated
                    // status/exit invalidates the receipt instead of laundering the reason.
                    if (!status.equals(r.getString(13))
                            || !java.util.Objects.equals(exitCode,recordedExitCode)) return null;
                    if (!validTerminalEvidence(reason,status,exitCode,r.getString(7)!=null,
                            workerPid,workerStartTime)) return null;
                }
                String summary=r.getString(1);
                JobSourceSnapshotOwnership.Lookup persisted=JobSourceSnapshotOwnership.fromRequestSummary(summary);
                String admissionIntentDigest=JobSourceSnapshotOwnership.admissionIntentDigest(summary);
                if (persisted.state()!=JobSourceSnapshotOwnership.LookupState.BOUND
                        || !jobId.equals(persisted.binding().jobId()) || admissionIntentDigest==null)
                    return null;
                return new TerminalReleaseReceipt(persisted.binding(),admissionIntentDigest,status,reason,exitCode);
            }
        }
    }

    /** Shared evidence matrix for the release writer and the receipt reader. */
    static boolean validTerminalEvidence(TerminalReleaseReason reason, String status, Integer exitCode,
                                         boolean resultPresent, Long workerPid, Instant workerStartTime) {
        if (reason==null || status==null) return false;
        boolean dispatched = workerPid!=null && workerPid>0 && workerStartTime!=null;
        switch (reason) {
            case WORKER_RESULT:
                return ("PASS".equals(status) || "FAIL".equals(status) || "INVALID".equals(status))
                        && exitCode!=null && (!"PASS".equals(status) || exitCode==0)
                        && resultPresent && dispatched;
            case WORKER_TERMINATED:
                return ("ERROR".equals(status) || "CANCELLED".equals(status)) && dispatched;
            case NEVER_DISPATCHED:
                return ("ERROR".equals(status) || "CANCELLED".equals(status))
                        && exitCode!=null && !resultPresent
                        && workerPid==null && workerStartTime==null;
            default:
                return false;
        }
    }

    synchronized SuccessfulRunReleaseReceipt successfulRunReleaseReceipt(String jobId) throws Exception {
        TerminalReleaseReceipt receipt=terminalRunReleaseReceipt(jobId);
        return receipt==null ? null
                : new SuccessfulRunReleaseReceipt(receipt.binding(),receipt.admissionIntentDigest());
    }

    record TerminalReleaseReceipt(JobSourceSnapshotOwnership.Binding binding,
                                  String admissionIntentDigest, String status,
                                  TerminalReleaseReason reason, Integer exitCode) {
        TerminalReleaseReceipt {
            java.util.Objects.requireNonNull(binding,"released source binding");
            java.util.Objects.requireNonNull(reason,"released terminal reason");
            if (admissionIntentDigest==null || !admissionIntentDigest.matches("[a-f0-9]{64}"))
                throw new IllegalArgumentException("Released admission intent digest is invalid");
        }
    }

    record SuccessfulRunReleaseReceipt(JobSourceSnapshotOwnership.Binding binding,
                                       String admissionIntentDigest) {
        SuccessfulRunReleaseReceipt {
            java.util.Objects.requireNonNull(binding,"released source binding");
            if (admissionIntentDigest==null || !admissionIntentDigest.matches("[a-f0-9]{64}"))
                throw new IllegalArgumentException("Released admission intent digest is invalid");
        }
    }

    /**
     * Offline evidence adapter for the existing durable artifact/report recovery gates. Missing
     * rows and SQL errors are not proof of completion; errors propagate for callers to quarantine.
     */
    synchronized JobSourceSnapshotOwnership.ResultFinalization sourceResultFinalization(String jobId) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement(
                "SELECT command,artifact_recovery,load_report_recovery,load_report_publication_pending FROM jobs WHERE job_id=?")) {
            p.setString(1,jobId);
            try(ResultSet r=p.executeQuery()) {
                if(!r.next()) return JobSourceSnapshotOwnership.ResultFinalization.UNKNOWN;
                boolean pending = r.getBoolean(2);
                if("load".equals(r.getString(1)))
                    pending |= r.getBoolean(3) || r.getBoolean(4);
                return pending ? JobSourceSnapshotOwnership.ResultFinalization.PENDING
                        : JobSourceSnapshotOwnership.ResultFinalization.COMPLETE;
            }
        }
    }

    /** Private execution metadata is never part of job list/result serialization. */
    synchronized Map<String,String> executionSpec(String id) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT execution_spec,replay_unavailable,rerun_of_job_id,schedule_occurrence_id,COALESCE(replay_owner,principal),originating_schedule_id FROM jobs WHERE job_id=? AND (retention_state IS NULL OR retention_state<>'DELETING')")) {
            p.setString(1,id);try(ResultSet r=p.executeQuery()) {
                if(!r.next())return null;
                Map<String,String> value=new LinkedHashMap<>();value.put("spec",r.getString(1));value.put("reason",r.getString(2));
                value.put("rerunOfJobId",r.getString(3));value.put("occurrenceId",r.getString(4));value.put("principal",r.getString(5));value.put("originatingScheduleId",r.getString(6));return value;
            }
        }
    }
    synchronized String replayJob(String principal,String intent,String source) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT job_id FROM job_replay_intents WHERE principal=? AND intent_id=? AND source_job_id=? AND expires_at>?")) {
            p.setString(1,principal);p.setString(2,intent);p.setString(3,source);p.setLong(4,System.currentTimeMillis());
            try(ResultSet r=p.executeQuery()){return r.next()?r.getString(1):null;}
        }
    }
    synchronized int expireReplayIntents(long nowMillis) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("DELETE FROM job_replay_intents WHERE expires_at<=?")) {
            p.setLong(1,nowMillis);return p.executeUpdate();
        }
    }

    /** Private authored definitions; callers must validate and reject sensitive values before insertion. */
    synchronized void createSavedLoadScenario(SavedLoadScenario value, int maxPerOwner) throws Exception {
        value.validate();
        if(value.revision!=1 || maxPerOwner<1)throw new IllegalArgumentException("Invalid Saved Scenario creation");
        try (Connection c=connect()) {
            c.setAutoCommit(false);
            // Serialize quota checks even when multiple JobStore instances share this database.
            try (PreparedStatement owner=c.prepareStatement("MERGE INTO saved_load_scenario_owners(owner_subject) KEY(owner_subject) VALUES(?)")) {
                owner.setString(1,value.ownerSubject);owner.executeUpdate();
            }
            try (PreparedStatement count=c.prepareStatement("SELECT COUNT(*) FROM saved_load_scenarios WHERE owner_subject=?")) {
                count.setString(1,value.ownerSubject);
                try (ResultSet rows=count.executeQuery()) {
                    rows.next();
                    if(rows.getInt(1)>=maxPerOwner) throw new IllegalArgumentException("Saved Scenario quota reached");
                }
            }
            try (PreparedStatement p=c.prepareStatement("INSERT INTO saved_load_scenarios(scenario_id,owner_subject,package_id,name,description,tags_json,authored_json,model,source_revision,revision,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)")) {
                p.setString(1,value.id);p.setString(2,value.ownerSubject);p.setString(3,value.packageId);p.setString(4,value.name);
                p.setString(5,value.description);p.setString(6,value.tagsJson);p.setString(7,value.authoredJson);p.setString(8,value.model);
                p.setString(9,value.sourceRevision);p.setLong(10,value.revision);p.setString(11,value.createdAt);p.setString(12,value.updatedAt);p.executeUpdate();
            }
            c.commit();
        }
    }
    synchronized SavedLoadScenario savedLoadScenario(String id,String ownerSubject) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT scenario_id,owner_subject,package_id,name,description,tags_json,authored_json,model,source_revision,revision,created_at,updated_at FROM saved_load_scenarios WHERE scenario_id=? AND owner_subject=?")) {
            p.setString(1,id);p.setString(2,ownerSubject);
            try(ResultSet r=p.executeQuery()){return r.next()?SavedLoadScenario.fromRow(r):null;}
        }
    }
    synchronized List<Map<String,Object>> savedLoadScenarioSummaries(String ownerSubject,int limit,int offset) throws Exception {
        if(limit<1||limit>100||offset<0||offset>10000)throw new IllegalArgumentException("Invalid Saved Scenario page");
        List<Map<String,Object>> out=new ArrayList<>();
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT scenario_id,package_id,name,description,tags_json,model,revision,created_at,updated_at,authored_json FROM saved_load_scenarios WHERE owner_subject=? ORDER BY updated_at DESC,scenario_id ASC LIMIT ? OFFSET ?")) {
            p.setString(1,ownerSubject);p.setInt(2,limit);p.setInt(3,offset);
            try(ResultSet r=p.executeQuery()) {while(r.next()) {
                Map<String,Object> item=new LinkedHashMap<>();item.put("id",r.getString(1));item.put("packageId",r.getString(2));
                item.put("name",r.getString(3));item.put("description",r.getString(4));item.put("tags",ServerRuntime.JSON.readValue(r.getString(5),List.class));
                item.put("model",r.getString(6));item.put("revision",r.getLong(7));item.put("createdAt",r.getString(8));item.put("updatedAt",r.getString(9));
                JsonNode definition=ServerRuntime.JSON.readTree(r.getString(10));JsonNode rows=definition.path("scenario").path("workloads");
                if(!rows.isArray())rows=definition.path("templateComposition").path("definition").path("workloads");
                if(rows.isArray())item.put("workloadCount",rows.size());out.add(item);
            }}
        }
        return out;
    }
    synchronized boolean updateSavedLoadScenario(SavedLoadScenario value,long expectedRevision) throws Exception {
        value.validate();
        if(value.revision!=expectedRevision+1)throw new IllegalArgumentException("Invalid Saved Scenario revision");
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("UPDATE saved_load_scenarios SET name=?,description=?,tags_json=?,authored_json=?,model=?,source_revision=?,revision=?,updated_at=? WHERE scenario_id=? AND owner_subject=? AND package_id=? AND revision=?")) {
            p.setString(1,value.name);p.setString(2,value.description);p.setString(3,value.tagsJson);p.setString(4,value.authoredJson);
            p.setString(5,value.model);p.setString(6,value.sourceRevision);p.setLong(7,value.revision);p.setString(8,value.updatedAt);
            p.setString(9,value.id);p.setString(10,value.ownerSubject);p.setString(11,value.packageId);p.setLong(12,expectedRevision);
            return p.executeUpdate()==1;
        }
    }
    synchronized boolean deleteSavedLoadScenario(String id,String ownerSubject,long expectedRevision) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("DELETE FROM saved_load_scenarios WHERE scenario_id=? AND owner_subject=? AND revision=?")) {
            p.setString(1,id);p.setString(2,ownerSubject);p.setLong(3,expectedRevision);return p.executeUpdate()==1;
        }
    }

    synchronized int scheduleCount() throws Exception {try(Connection c=connect();Statement s=c.createStatement();ResultSet r=s.executeQuery("SELECT COUNT(*) FROM load_schedules")){r.next();return r.getInt(1);}}
    synchronized LoadSchedule schedule(String id) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT schedule_json FROM load_schedules WHERE schedule_id=?")){
            p.setString(1,id);try(ResultSet r=p.executeQuery()){return r.next()?ServerRuntime.JSON.readValue(r.getString(1),LoadSchedule.class):null;}
        }
    }
    synchronized List<LoadSchedule> schedules() throws Exception {
        List<LoadSchedule> out=new ArrayList<>();
        try(Connection c=connect();Statement s=c.createStatement();ResultSet r=s.executeQuery("SELECT schedule_json FROM load_schedules ORDER BY updated_at DESC")){
            while(r.next())out.add(ServerRuntime.JSON.readValue(r.getString(1),LoadSchedule.class));
        }return out;
    }
    synchronized List<LoadSchedule> dueSchedules(Instant now) throws Exception {
        List<LoadSchedule> out=new ArrayList<>();
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT schedule_json FROM load_schedules WHERE enabled=TRUE AND next_run_at IS NOT NULL AND next_run_at<=? ORDER BY next_run_at")){
            p.setString(1,now.toString());try(ResultSet r=p.executeQuery()){while(r.next())out.add(ServerRuntime.JSON.readValue(r.getString(1),LoadSchedule.class));}
        }return out;
    }
    synchronized void saveSchedule(LoadSchedule schedule) throws Exception {
        String json=ServerRuntime.JSON.writeValueAsString(schedule);
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("MERGE INTO load_schedules(schedule_id,schedule_json,enabled,next_run_at,updated_at) KEY(schedule_id) VALUES(?,?,?,?,?)")){
            p.setString(1,schedule.id);p.setString(2,json);p.setBoolean(3,schedule.enabled);p.setString(4,schedule.nextRunAt);p.setString(5,schedule.updatedAt);p.executeUpdate();
        }
    }
    synchronized void createSchedule(LoadSchedule schedule,int maximum) throws Exception {
        if(scheduleCount()>=maximum)throw new IllegalArgumentException("The configured maximum number of Load schedules has been reached");
        saveSchedule(schedule);
    }
    @FunctionalInterface interface SavedRevisionAction<T> { T run() throws Exception; }
    /** Keep the source revision locked until a validated submission is accepted. */
    synchronized <T> T withSavedRevision(String id,String owner,long revision,String packageId,SavedRevisionAction<T> action) throws Exception {
        try(Connection c=connect()) {
            c.setAutoCommit(false);
            try(PreparedStatement p=c.prepareStatement("SELECT revision,package_id FROM saved_load_scenarios WHERE scenario_id=? AND owner_subject=? FOR UPDATE")) {
                p.setString(1,id);p.setString(2,owner);
                try(ResultSet r=p.executeQuery()) {
                    if(!r.next()||r.getLong(1)!=revision||!packageId.equals(r.getString(2)))throw new ServerRuntime.SavedScenarioConflictException();
                }
            }
            T result=action.run();c.commit();return result;
        }
    }
    /** Revision check and schedule insertion share the row lock with Saved Scenario edits. */
    synchronized void createScheduleFromSaved(LoadSchedule schedule,String ownerSubject,long expectedRevision,int maximum) throws Exception {
        try(Connection c=connect()) {
            c.setAutoCommit(false);
            try(PreparedStatement p=c.prepareStatement("SELECT revision,package_id FROM saved_load_scenarios WHERE scenario_id=? AND owner_subject=? FOR UPDATE")) {
                p.setString(1,schedule.savedScenarioId);p.setString(2,ownerSubject);
                try(ResultSet r=p.executeQuery()) {
                    if(!r.next()||r.getLong(1)!=expectedRevision||!schedule.packageId.equals(r.getString(2)))
                        throw new ServerRuntime.SavedScenarioConflictException();
                }
            }
            try(Statement statement=c.createStatement();ResultSet rows=statement.executeQuery("SELECT COUNT(*) FROM load_schedules")) {
                rows.next();if(rows.getInt(1)>=maximum)throw new IllegalArgumentException("The configured maximum number of Load schedules has been reached");
            }
            try(PreparedStatement p=c.prepareStatement("INSERT INTO load_schedules(schedule_id,schedule_json,enabled,next_run_at,updated_at) VALUES(?,?,?,?,?)")) {
                p.setString(1,schedule.id);p.setString(2,ServerRuntime.JSON.writeValueAsString(schedule));p.setBoolean(3,schedule.enabled);
                p.setString(4,schedule.nextRunAt);p.setString(5,schedule.updatedAt);p.executeUpdate();
            }
            c.commit();
        }
    }
    synchronized LoadSchedule updateSchedule(LoadSchedule schedule,String expectedUpdatedAt) throws Exception {
        return updateScheduleAuthorized(schedule,expectedUpdatedAt,null);
    }
    synchronized LoadSchedule updateScheduleAuthorized(LoadSchedule schedule,String expectedUpdatedAt,String operator) throws Exception {
        try(Connection c=connect()) {
            c.setAutoCommit(false);
            try(PreparedStatement p=c.prepareStatement("SELECT schedule_json FROM load_schedules WHERE schedule_id=? FOR UPDATE")) {
                p.setString(1,schedule.id);
                try(ResultSet r=p.executeQuery()) {
                    if(!r.next()){c.rollback();return null;}
                    LoadSchedule current=ServerRuntime.JSON.readValue(r.getString(1),LoadSchedule.class);
                    if(operator!=null) {
                        String execution=current.executionPrincipal==null||current.executionPrincipal.isBlank()?current.createdBy:current.executionPrincipal;
                        if(!activeUserForUpdate(c,operator)||!activeUserForUpdate(c,execution)||(current.executionIdentityMigratedFrom==null&&!activeUserForUpdate(c,current.createdBy))) {
                            c.rollback();throw new ServerRuntime.NotFoundException();
                        }
                    }
                    if(!java.util.Objects.equals(current.updatedAt,expectedUpdatedAt)||current.definitionVersion!=schedule.definitionVersion) {
                        c.rollback();throw new ServerRuntime.ScheduleConflictException();
                    }
                    schedule.definitionVersion=current.definitionVersion+1;
                    // The scheduler advances nextRunAt without changing the schedule definition timestamp.
                    // Preserve that newer value when this edit leaves recurrence and enabled state unchanged.
                    if(java.util.Objects.equals(current.cron,schedule.cron)
                            &&LoadSchedule.sameInstant(current.runAt,schedule.runAt)
                            &&java.util.Objects.equals(current.timezone,schedule.timezone)
                            &&current.enabled==schedule.enabled) schedule.nextRunAt=current.nextRunAt;
                    try(PreparedStatement update=c.prepareStatement("UPDATE load_schedules SET schedule_json=?,enabled=?,next_run_at=?,updated_at=? WHERE schedule_id=?")) {
                        update.setString(1,ServerRuntime.JSON.writeValueAsString(schedule));update.setBoolean(2,schedule.enabled);
                        update.setString(3,schedule.nextRunAt);update.setString(4,schedule.updatedAt);update.setString(5,schedule.id);update.executeUpdate();
                    }
                    c.commit();return schedule;
                }
            }
        }
    }

    /**
     * Resolves and persists the identity used by a manual trigger. New schedules already have
     * an executionPrincipal. For older schedules, an active USER owner is adopted as-is; an
     * active ADMIN owner may be explicitly transferred to the active USER who presses Run Now.
     * Missing or disabled owners stay fail-closed.
     */
    synchronized LoadSchedule authorizeManualScheduleExecution(String id,String principal,boolean localAuth,String now) throws Exception {
        try(Connection c=connect()) {
            c.setAutoCommit(false);
            try(PreparedStatement p=c.prepareStatement("SELECT schedule_json FROM load_schedules WHERE schedule_id=? FOR UPDATE")) {
                p.setString(1,id);
                try(ResultSet r=p.executeQuery()) {
                    if(!r.next()){c.rollback();return null;}
                    LoadSchedule schedule=ServerRuntime.JSON.readValue(r.getString(1),LoadSchedule.class);
                    boolean migrated=false,changed=false;
                    if(localAuth) {
                        if(!activeUser(c,principal))throw new IllegalArgumentException("Triggering user is no longer authorized");
                        if(schedule.executionIdentityMigratedFrom!=null) {
                            c.commit();return schedule;
                        } else if(activeUser(c,schedule.createdBy)) {
                            if(schedule.executionPrincipal==null||schedule.executionPrincipal.isBlank()) {
                                schedule.executionPrincipal=schedule.createdBy;changed=true;
                            }
                        } else if(activeAdmin(c,schedule.createdBy)) {
                            schedule.executionPrincipal=principal;
                            schedule.executionIdentityMigratedFrom=schedule.createdBy;
                            schedule.executionIdentityMigratedBy=principal;
                            schedule.executionIdentityMigratedAt=now;
                            migrated=true;changed=true;
                        } else {
                            // Preserve the occurrence history: submitScheduledJob records the
                            // authorization failure as failed-to-submit before any Worker starts.
                            c.commit();return schedule;
                        }
                    } else if(schedule.executionPrincipal==null||schedule.executionPrincipal.isBlank()) {
                        schedule.executionPrincipal=principal;changed=true;
                    }
                    if(!changed){c.commit();return schedule;}
                    schedule.updatedBy=principal;schedule.updatedAt=now;schedule.definitionVersion++;
                    String json=ServerRuntime.JSON.writeValueAsString(schedule);
                    try(PreparedStatement update=c.prepareStatement("UPDATE load_schedules SET schedule_json=?,enabled=?,next_run_at=?,updated_at=? WHERE schedule_id=?")) {
                        update.setString(1,json);update.setBoolean(2,schedule.enabled);update.setString(3,schedule.nextRunAt);
                        update.setString(4,schedule.updatedAt);update.setString(5,schedule.id);update.executeUpdate();
                    }
                    if(migrated)try(PreparedStatement audit=c.prepareStatement("INSERT INTO audit(principal,action,job_id,package_id,created_at,outcome) VALUES(?,? ,NULL,?,?,?)")) {
                        audit.setString(1,principal);audit.setString(2,"SCHEDULE_IDENTITY_MIGRATE");audit.setString(3,schedule.packageId);
                        audit.setString(4,now);audit.setString(5,"LEGACY_ADMIN_TO_USER");audit.executeUpdate();
                    }
                    c.commit();return schedule;
                }
            } catch(Exception failure){rollbackPreservingFailure(c,failure);throw failure;}
        }
    }

    private static boolean activeUserForUpdate(Connection c,String login) throws Exception {
        if(login==null||login.isBlank())return false;
        try(PreparedStatement p=c.prepareStatement("SELECT 1 FROM auth_users WHERE login_id=? AND role='USER' AND active=TRUE FOR UPDATE")) {
            p.setString(1,login);try(ResultSet r=p.executeQuery()){return r.next();}
        }
    }
    private static boolean activeUser(Connection c,String login) throws Exception {return activeRole(c,login,"USER");}
    private static boolean activeAdmin(Connection c,String login) throws Exception {return activeRole(c,login,"ADMIN");}
    private static boolean activeRole(Connection c,String login,String role) throws Exception {
        if(login==null||login.isBlank())return false;
        try(PreparedStatement p=c.prepareStatement("SELECT 1 FROM auth_users WHERE login_id=? AND role=? AND active=TRUE")) {
            p.setString(1,login);p.setString(2,role);try(ResultSet r=p.executeQuery()){return r.next();}
        }
    }
    synchronized LoadSchedule setScheduleEnabled(String id,boolean enabled,String principal,String updatedAt,String nextRunAt) throws Exception {
        try(Connection c=connect()) {
            c.setAutoCommit(false);
            try(PreparedStatement p=c.prepareStatement("SELECT schedule_json,next_run_at FROM load_schedules WHERE schedule_id=? FOR UPDATE")){
                p.setString(1,id);try(ResultSet r=p.executeQuery()){
                    if(!r.next()){c.rollback();return null;}
                    LoadSchedule schedule=ServerRuntime.JSON.readValue(r.getString(1),LoadSchedule.class);
                    schedule.enabled=enabled;schedule.updatedBy=principal;schedule.updatedAt=updatedAt;schedule.definitionVersion++;
                    if(enabled)schedule.nextRunAt=nextRunAt;else schedule.nextRunAt=r.getString(2);
                    String json=ServerRuntime.JSON.writeValueAsString(schedule);
                    try(PreparedStatement update=c.prepareStatement("UPDATE load_schedules SET schedule_json=?,enabled=?,next_run_at=?,updated_at=? WHERE schedule_id=?")){
                        update.setString(1,json);update.setBoolean(2,enabled);update.setString(3,schedule.nextRunAt);update.setString(4,schedule.updatedAt);update.setString(5,id);update.executeUpdate();
                    }
                    c.commit();return schedule;
                }
            }
        }
    }
    synchronized void recordScheduleSourceChange(LoadSchedule expected,String currentRevision,boolean pause,String at) throws Exception {
        try(Connection c=connect()) {
            c.setAutoCommit(false);
            try(PreparedStatement select=c.prepareStatement("SELECT schedule_json FROM load_schedules WHERE schedule_id=? FOR UPDATE")) {
                select.setString(1,expected.id);
                try(ResultSet rows=select.executeQuery()) {
                    if(!rows.next()){c.rollback();return;}
                    LoadSchedule current=ServerRuntime.JSON.readValue(rows.getString(1),LoadSchedule.class);
                    if(!java.util.Objects.equals(current.updatedAt,expected.updatedAt)||current.definitionVersion!=expected.definitionVersion||!java.util.Objects.equals(current.expectedRevisionDigest,expected.expectedRevisionDigest)){c.rollback();return;}
                    boolean newlyObserved=!"package-revision-changed".equals(current.sourceStatus)||!java.util.Objects.equals(current.currentRevisionDigest,currentRevision);
                    boolean autoPause=pause&&current.enabled;
                    current.sourceStatus="package-revision-changed";current.currentRevisionDigest=currentRevision;
                    if(autoPause){current.enabled=false;current.autoPauseReason="package-revision-changed";current.autoPausedAt=at;current.updatedAt=at;current.updatedBy="system:load-scheduler";current.definitionVersion++;}
                    try(PreparedStatement update=c.prepareStatement("UPDATE load_schedules SET schedule_json=?,enabled=?,updated_at=? WHERE schedule_id=?")) {
                        update.setString(1,ServerRuntime.JSON.writeValueAsString(current));update.setBoolean(2,current.enabled);update.setString(3,current.updatedAt);update.setString(4,current.id);update.executeUpdate();
                    }
                    if(newlyObserved)try(PreparedStatement audit=c.prepareStatement("INSERT INTO audit(principal,action,package_id,created_at,outcome) VALUES('system:load-scheduler','SCHEDULE_SOURCE_CHANGED',?,?,?)")) {
                        audit.setString(1,current.packageId);audit.setString(2,at);audit.setString(3,"schedule="+current.id+";stored="+current.expectedRevisionDigest+";current="+currentRevision);audit.executeUpdate();
                    }
                    if(autoPause)try(PreparedStatement audit=c.prepareStatement("INSERT INTO audit(principal,action,package_id,created_at,outcome) VALUES('system:load-scheduler','SCHEDULE_AUTO_PAUSE',?,?,?)")) {
                        audit.setString(1,current.packageId);audit.setString(2,at);audit.setString(3,"package-revision-changed;schedule="+current.id);audit.executeUpdate();
                    }
                    c.commit();
                }
            }
        }
    }

    synchronized void markPackageSchedulesSourceChanged(String packageId,String sourceRevision,String serverPolicy,String at) throws Exception {
        if(packageId==null||packageId.isBlank())return;
        for(LoadSchedule schedule:schedules())if(packageId.equals(schedule.packageId)) {
            String effectivePolicy=schedule.packageChangePolicy==null?serverPolicy:schedule.packageChangePolicy;
            markScheduleSourceChanged(schedule.id,sourceRevision,"pause".equals(effectivePolicy),at);
        }
    }

    private void markScheduleSourceChanged(String id,String sourceRevision,boolean pause,String at) throws Exception {
        try(Connection c=connect()) {
            c.setAutoCommit(false);
            try(PreparedStatement select=c.prepareStatement("SELECT schedule_json FROM load_schedules WHERE schedule_id=? FOR UPDATE")) {
                select.setString(1,id);
                try(ResultSet rows=select.executeQuery()) {
                    if(!rows.next()){c.rollback();return;}
                    LoadSchedule current=ServerRuntime.JSON.readValue(rows.getString(1),LoadSchedule.class);
                    boolean newlyObserved=!java.util.Objects.equals(current.currentSourceRevision,sourceRevision);
                    boolean autoPause=pause&&current.enabled;
                    current.sourceStatus="package-revision-changed";current.currentSourceRevision=sourceRevision;
                    if(autoPause){current.enabled=false;current.autoPauseReason="package-revision-changed";current.autoPausedAt=at;current.updatedAt=at;current.updatedBy="system:load-scheduler";current.definitionVersion++;}
                    try(PreparedStatement update=c.prepareStatement("UPDATE load_schedules SET schedule_json=?,enabled=?,next_run_at=?,updated_at=? WHERE schedule_id=?")) {
                        update.setString(1,ServerRuntime.JSON.writeValueAsString(current));update.setBoolean(2,current.enabled);
                        update.setString(3,current.nextRunAt);update.setString(4,current.updatedAt);update.setString(5,id);update.executeUpdate();
                    }
                    if(newlyObserved)try(PreparedStatement audit=c.prepareStatement("INSERT INTO audit(principal,action,package_id,created_at,outcome) VALUES('system:load-scheduler','SCHEDULE_SOURCE_CHANGED',?,?,?)")) {
                        audit.setString(1,current.packageId);audit.setString(2,at);audit.setString(3,"schedule="+current.id+";sourceRevision="+sourceRevision);audit.executeUpdate();
                    }
                    if(autoPause)try(PreparedStatement audit=c.prepareStatement("INSERT INTO audit(principal,action,package_id,created_at,outcome) VALUES('system:load-scheduler','SCHEDULE_AUTO_PAUSE',?,?,?)")) {
                        audit.setString(1,current.packageId);audit.setString(2,at);audit.setString(3,"package-revision-changed;schedule="+current.id);audit.executeUpdate();
                    }
                    c.commit();
                }
            } catch(Exception failure){rollbackPreservingFailure(c,failure);throw failure;}
        }
    }

    synchronized void markScheduleConfigurationChanged(String packageId,String environment,String at) throws Exception {
        markScheduleConfigurationChanged(schedule->java.util.Objects.equals(packageId,schedule.packageId)
                &&(environment==null||java.util.Objects.equals(environment,schedule.environment)),at);
    }

    @FunctionalInterface private interface SchedulePredicate { boolean test(LoadSchedule schedule); }
    private void markScheduleConfigurationChanged(SchedulePredicate predicate,String at) throws Exception {
        for(LoadSchedule schedule:schedules())if(predicate.test(schedule))try(Connection c=connect()) {
            c.setAutoCommit(false);
            try(PreparedStatement select=c.prepareStatement("SELECT schedule_json FROM load_schedules WHERE schedule_id=? FOR UPDATE")) {
                select.setString(1,schedule.id);
                try(ResultSet rows=select.executeQuery()) {
                    if(!rows.next()){c.rollback();continue;}
                    LoadSchedule current=ServerRuntime.JSON.readValue(rows.getString(1),LoadSchedule.class);
                    if("configuration-revision-changed".equals(current.configurationStatus)){c.rollback();continue;}
                    current.configurationStatus="configuration-revision-changed";
                    boolean autoPause=current.enabled;
                    if(autoPause) {
                        current.enabled=false;current.autoPauseReason="configuration-revision-changed";
                        current.autoPausedAt=at;current.updatedAt=at;current.updatedBy="system:load-scheduler";
                        current.definitionVersion++;
                    }
                    try(PreparedStatement update=c.prepareStatement("UPDATE load_schedules SET schedule_json=?,enabled=?,next_run_at=?,updated_at=? WHERE schedule_id=?")) {
                        update.setString(1,ServerRuntime.JSON.writeValueAsString(current));update.setBoolean(2,current.enabled);
                        update.setString(3,current.nextRunAt);update.setString(4,current.updatedAt);update.setString(5,current.id);update.executeUpdate();
                    }
                    try(PreparedStatement audit=c.prepareStatement("INSERT INTO audit(principal,action,package_id,created_at,outcome) VALUES('system:load-scheduler','SCHEDULE_CONFIG_CHANGED',?,?,?)")) {
                        audit.setString(1,current.packageId);audit.setString(2,at);audit.setString(3,"schedule="+current.id+";environment="+current.environment);audit.executeUpdate();
                    }
                    if(autoPause)try(PreparedStatement audit=c.prepareStatement("INSERT INTO audit(principal,action,package_id,created_at,outcome) VALUES('system:load-scheduler','SCHEDULE_AUTO_PAUSE',?,?,?)")) {
                        audit.setString(1,current.packageId);audit.setString(2,at);audit.setString(3,"configuration-revision-changed;schedule="+current.id);audit.executeUpdate();
                    }
                    c.commit();
                }
            } catch(Exception failure){rollbackPreservingFailure(c,failure);throw failure;}
        }
    }
    synchronized void recordScheduleSourceRestored(LoadSchedule expected,String currentRevision,String at) throws Exception {
        try(Connection c=connect()) {
            c.setAutoCommit(false);
            try(PreparedStatement select=c.prepareStatement("SELECT schedule_json FROM load_schedules WHERE schedule_id=? FOR UPDATE")) {
                select.setString(1,expected.id);
                try(ResultSet rows=select.executeQuery()) {
                    if(!rows.next()){c.rollback();return;}
                    LoadSchedule current=ServerRuntime.JSON.readValue(rows.getString(1),LoadSchedule.class);
                    if(!java.util.Objects.equals(current.updatedAt,expected.updatedAt)||current.definitionVersion!=expected.definitionVersion||!java.util.Objects.equals(current.expectedRevisionDigest,expected.expectedRevisionDigest)){c.rollback();return;}
                    boolean restored="package-revision-changed".equals(current.sourceStatus)
                            ||!java.util.Objects.equals(current.currentRevisionDigest,currentRevision);
                    if(!restored){c.rollback();return;}
                    current.sourceStatus=null;current.currentRevisionDigest=currentRevision;
                    try(PreparedStatement update=c.prepareStatement("UPDATE load_schedules SET schedule_json=? WHERE schedule_id=?")) {
                        update.setString(1,ServerRuntime.JSON.writeValueAsString(current));update.setString(2,current.id);update.executeUpdate();
                    }
                    try(PreparedStatement audit=c.prepareStatement("INSERT INTO audit(principal,action,package_id,created_at,outcome) VALUES('system:load-scheduler','SCHEDULE_SOURCE_RESTORED',?,?,?)")) {
                        audit.setString(1,current.packageId);audit.setString(2,at);audit.setString(3,"schedule="+current.id+";revision="+currentRevision);audit.executeUpdate();
                    }
                    c.commit();
                }
            } catch(Exception failure){rollbackPreservingFailure(c,failure);throw failure;}
        }
    }
    synchronized boolean advanceAndClaim(LoadSchedule expected,String occurrenceId,String nextFire) throws Exception {
        try(Connection c=connect()) {
            c.setAutoCommit(false);
            try(PreparedStatement p=c.prepareStatement("SELECT schedule_json,next_run_at,enabled FROM load_schedules WHERE schedule_id=? FOR UPDATE")){
                p.setString(1,expected.id);try(ResultSet r=p.executeQuery()) {
                    if(!r.next()||!r.getBoolean(3)||!expected.nextRunAt.equals(r.getString(2))){c.rollback();return false;}
                    LoadSchedule schedule=ServerRuntime.JSON.readValue(r.getString(1),LoadSchedule.class);schedule.nextRunAt=nextFire;
                    if(!java.util.Objects.equals(schedule.cron,expected.cron)||!java.util.Objects.equals(schedule.timezone,expected.timezone)
                            ||!java.util.Objects.equals(schedule.updatedAt,expected.updatedAt)||schedule.definitionVersion!=expected.definitionVersion){c.rollback();return false;}
                    try(PreparedStatement update=c.prepareStatement("UPDATE load_schedules SET schedule_json=?,next_run_at=?,updated_at=? WHERE schedule_id=?")){
                        update.setString(1,ServerRuntime.JSON.writeValueAsString(schedule));update.setString(2,nextFire);update.setString(3,schedule.updatedAt);update.setString(4,expected.id);update.executeUpdate();
                    }
                    try(PreparedStatement occurrence=c.prepareStatement("INSERT INTO load_schedule_executions(occurrence_id,schedule_id,scheduled_for,status,trigger_type,created_at) VALUES(?,?,?,'scheduled',?,?)")){
                        occurrence.setString(1,occurrenceId);occurrence.setString(2,expected.id);occurrence.setString(3,expected.nextRunAt);occurrence.setString(4,expected.runAt==null?"cron":"once");occurrence.setString(5,Instant.now().toString());occurrence.executeUpdate();
                    }
                }
            }
            c.commit();return true;
        }
    }
    synchronized boolean advanceAndRecordMisfire(LoadSchedule expected,String occurrenceId,Instant firstMissed,String nextFire,String reason) throws Exception {
        try(Connection c=connect()) {
            c.setAutoCommit(false);
            try(PreparedStatement p=c.prepareStatement("SELECT schedule_json,next_run_at,enabled FROM load_schedules WHERE schedule_id=? FOR UPDATE")) {
                p.setString(1,expected.id);try(ResultSet r=p.executeQuery()) {
                    if(!r.next()||!r.getBoolean(3)||!expected.nextRunAt.equals(r.getString(2))){c.rollback();return false;}
                    LoadSchedule schedule=ServerRuntime.JSON.readValue(r.getString(1),LoadSchedule.class);
                    if(!java.util.Objects.equals(schedule.cron,expected.cron)||!java.util.Objects.equals(schedule.timezone,expected.timezone)
                            ||!java.util.Objects.equals(schedule.updatedAt,expected.updatedAt)||schedule.definitionVersion!=expected.definitionVersion){c.rollback();return false;}
                    schedule.nextRunAt=nextFire;
                    try(PreparedStatement update=c.prepareStatement("UPDATE load_schedules SET schedule_json=?,next_run_at=?,updated_at=? WHERE schedule_id=?")) {
                        update.setString(1,ServerRuntime.JSON.writeValueAsString(schedule));update.setString(2,nextFire);update.setString(3,schedule.updatedAt);update.setString(4,expected.id);update.executeUpdate();
                    }
                    try(PreparedStatement occurrence=c.prepareStatement("INSERT INTO load_schedule_executions(occurrence_id,schedule_id,scheduled_for,status,reason,trigger_type,created_at) VALUES(?,?,?,'skipped',?,'cron',?)")) {
                        occurrence.setString(1,occurrenceId);occurrence.setString(2,expected.id);occurrence.setString(3,firstMissed.toString());occurrence.setString(4,reason);occurrence.setString(5,Instant.now().toString());occurrence.executeUpdate();
                    }
                }
            }
            c.commit();return true;
        }
    }
    synchronized void insertManualOccurrence(String scheduleId,String occurrenceId,Instant at) throws Exception {insertManualOccurrence(scheduleId,occurrenceId,at,null);}
    synchronized void insertManualOccurrence(String scheduleId,String occurrenceId,Instant at,String triggeredBy) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("INSERT INTO load_schedule_executions(occurrence_id,schedule_id,scheduled_for,status,trigger_type,created_at,triggered_by) VALUES(?,?,?,'scheduled','manual',?,?)")){
            p.setString(1,occurrenceId);p.setString(2,scheduleId);p.setString(3,at.toString());p.setString(4,Instant.now().toString());p.setString(5,triggeredBy);p.executeUpdate();
        }
    }
    /** Claim against the same definition that will be submitted; a concurrent edit wins or loses atomically. */
    synchronized boolean claimManualOccurrence(LoadSchedule expected,String occurrenceId,Instant at,String triggeredBy) throws Exception {
        try(Connection c=connect()) {
            c.setAutoCommit(false);
            try(PreparedStatement lock=c.prepareStatement("SELECT schedule_json FROM load_schedules WHERE schedule_id=? FOR UPDATE")) {
                lock.setString(1,expected.id);
                try(ResultSet rows=lock.executeQuery()) {
                    if(!rows.next()){c.rollback();return false;}
                    LoadSchedule current=ServerRuntime.JSON.readValue(rows.getString(1),LoadSchedule.class);
                    if(!java.util.Objects.equals(current.updatedAt,expected.updatedAt)||current.definitionVersion!=expected.definitionVersion){c.rollback();return false;}
                }
            }
            try(PreparedStatement p=c.prepareStatement("INSERT INTO load_schedule_executions(occurrence_id,schedule_id,scheduled_for,status,trigger_type,created_at,triggered_by) VALUES(?,?,?,'scheduled','manual',?,?)")) {
                p.setString(1,occurrenceId);p.setString(2,expected.id);p.setString(3,at.toString());p.setString(4,Instant.now().toString());p.setString(5,triggeredBy);p.executeUpdate();
            }
            c.commit();return true;
        }
    }
    synchronized Instant lastManualTrigger(String scheduleId) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT scheduled_for FROM load_schedule_executions WHERE schedule_id=? AND trigger_type='manual' AND NOT (status='skipped' AND reason='manual-trigger-rate-limit') ORDER BY scheduled_for DESC LIMIT 1")){
            p.setString(1,scheduleId);try(ResultSet r=p.executeQuery()){return r.next()?Instant.parse(r.getString(1)):null;}
        }
    }
    synchronized void updateOccurrence(String occurrenceId,String status,String reason,String jobId) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("UPDATE load_schedule_executions SET status=?,reason=?,job_id=? WHERE occurrence_id=?")){
            p.setString(1,status);p.setString(2,reason);p.setString(3,jobId);p.setString(4,occurrenceId);p.executeUpdate();
        }
        String scheduleId=null,packageId=null;
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT e.schedule_id,s.schedule_json FROM load_schedule_executions e LEFT JOIN load_schedules s ON s.schedule_id=e.schedule_id WHERE e.occurrence_id=?")){
            p.setString(1,occurrenceId);try(ResultSet r=p.executeQuery()){if(r.next()){scheduleId=r.getString(1);String json=r.getString(2);if(json!=null)packageId=ServerRuntime.JSON.readValue(json,LoadSchedule.class).packageId;}}
        }
        if(scheduleId!=null)try{audit("system:load-scheduler","SCHEDULE_OCCURRENCE",occurrenceId,packageId,status);}catch(Exception failure){java.util.logging.Logger.getLogger(JobStore.class.getName()).warning("Unable to persist schedule occurrence audit record");}
        if(scheduleId!=null)pruneScheduleExecutions(scheduleId);
    }
    private void pruneScheduleExecutions(String scheduleId) throws Exception {
        List<String> remove=new ArrayList<>();
        String sql="SELECT e.occurrence_id FROM load_schedule_executions e WHERE e.schedule_id=? AND e.status<>'scheduled' AND (e.job_id IS NULL OR NOT EXISTS (SELECT 1 FROM jobs j WHERE j.job_id=e.job_id AND j.status IN ('QUEUED','PREPARING','RUNNING'))) ORDER BY e.scheduled_for DESC,e.occurrence_id DESC LIMIT 100000 OFFSET ?";
        try(Connection c=connect();PreparedStatement p=c.prepareStatement(sql)){p.setString(1,scheduleId);p.setInt(2,scheduleHistoryLimit);try(ResultSet r=p.executeQuery()){while(r.next())remove.add(r.getString(1));}}
        if(!remove.isEmpty())try(Connection c=connect();PreparedStatement p=c.prepareStatement("DELETE FROM load_schedule_executions WHERE occurrence_id=?")){for(String id:remove){p.setString(1,id);p.addBatch();}p.executeBatch();}
    }
    synchronized List<Map<String,Object>> scheduleExecutions(String scheduleId,int limit) throws Exception {
        List<Map<String,Object>> out=new ArrayList<>();
        String sql="SELECT e.occurrence_id,e.schedule_id,e.scheduled_for,e.status,e.reason,e.job_id,e.trigger_type,e.created_at,j.status,e.triggered_by "
                +"FROM load_schedule_executions e LEFT JOIN jobs j ON j.job_id=e.job_id AND (j.retention_state IS NULL OR j.retention_state<>'DELETING') WHERE e.schedule_id=? ORDER BY e.scheduled_for DESC LIMIT ?";
        try(Connection c=connect();PreparedStatement p=c.prepareStatement(sql)){
            p.setString(1,scheduleId);p.setInt(2,limit);
            try(ResultSet r=p.executeQuery()){
                while(r.next()){
                    Map<String,Object> row=new LinkedHashMap<>();
                    row.put("occurrenceId",r.getString(1));row.put("scheduleId",r.getString(2));row.put("scheduledFor",r.getString(3));
                    row.put("status",r.getString(4));row.put("reason",r.getString(5));row.put("jobId",r.getString(6));
                    row.put("triggerType",r.getString(7));row.put("createdAt",r.getString(8));row.put("jobStatus",r.getString(9));row.put("triggeredBy",r.getString(10));
                    out.add(row);
                }
            }
        }return out;
    }
    synchronized Map<String,Object> scheduleExecution(String occurrenceId) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT e.occurrence_id,e.schedule_id,e.scheduled_for,e.status,e.reason,e.job_id,e.trigger_type,e.created_at,j.status,e.triggered_by FROM load_schedule_executions e LEFT JOIN jobs j ON j.job_id=e.job_id AND (j.retention_state IS NULL OR j.retention_state<>'DELETING') WHERE e.occurrence_id=?")){
            p.setString(1,occurrenceId);try(ResultSet r=p.executeQuery()){if(!r.next())return null;Map<String,Object> row=new LinkedHashMap<>();row.put("occurrenceId",r.getString(1));row.put("scheduleId",r.getString(2));row.put("scheduledFor",r.getString(3));row.put("status",r.getString(4));row.put("reason",r.getString(5));row.put("jobId",r.getString(6));row.put("triggerType",r.getString(7));row.put("createdAt",r.getString(8));row.put("jobStatus",r.getString(9));row.put("triggeredBy",r.getString(10));return row;}
        }
    }
    synchronized int activeScheduledCount(String scheduleId) throws Exception {
        String sql="SELECT COUNT(*) FROM jobs j JOIN load_schedule_executions e ON e.occurrence_id=j.schedule_occurrence_id WHERE j.status IN ('QUEUED','PREPARING','RUNNING')"+(scheduleId==null?"":" AND e.schedule_id=?");
        try(Connection c=connect();PreparedStatement p=c.prepareStatement(sql)){if(scheduleId!=null)p.setString(1,scheduleId);try(ResultSet r=p.executeQuery()){r.next();return r.getInt(1);}}
    }
    synchronized Map<String,Object> scheduleMetrics() throws Exception {
        Map<String,Object> counts=new LinkedHashMap<>();counts.put("scheduled",0L);counts.put("submitted",0L);counts.put("skipped",0L);counts.put("failed-to-submit",0L);
        try(Connection c=connect();Statement s=c.createStatement();ResultSet r=s.executeQuery("SELECT status,COUNT(*) FROM load_schedule_executions GROUP BY status")){
            while(r.next())counts.put(r.getString(1),r.getLong(2));
        }
        String nextDue=null;try(Connection c=connect();Statement s=c.createStatement();ResultSet r=s.executeQuery("SELECT MIN(next_run_at) FROM load_schedules WHERE enabled=TRUE AND next_run_at IS NOT NULL")){if(r.next())nextDue=r.getString(1);}
        Map<String,Object> metrics=new LinkedHashMap<>();metrics.put("nextDueAt",nextDue);metrics.put("occurrences",counts);return metrics;
    }
    synchronized void deleteSchedule(String id) throws Exception {try(Connection c=connect();PreparedStatement p=c.prepareStatement("DELETE FROM load_schedules WHERE schedule_id=?")){p.setString(1,id);p.executeUpdate();}}
    synchronized void recoverScheduleExecutions() throws Exception {
        List<String> pending=new ArrayList<>();
        try(Connection c=connect();Statement s=c.createStatement();ResultSet r=s.executeQuery("SELECT occurrence_id FROM load_schedule_executions WHERE status='scheduled'")){while(r.next())pending.add(r.getString(1));}
        for(String occurrence:pending){String job=null;try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT job_id FROM jobs WHERE schedule_occurrence_id=?")){p.setString(1,occurrence);try(ResultSet r=p.executeQuery()){if(r.next())job=r.getString(1);}}
            if(job==null)updateOccurrence(occurrence,"failed-to-submit","server-restarted-during-submission",null);
            else updateOccurrence(occurrence,"submitted",null,job);
        }
    }
    void update(Job j) throws Exception {
        // Read Job state before taking the store monitor: callers may hold the Job monitor while writing.
        String occurrenceId=j.scheduleOccurrenceId;boolean terminal=j.terminal();
        synchronized(this) {
            try(Connection c=connect(); PreparedStatement p=c.prepareStatement("UPDATE jobs SET status=?,started_at=?,finished_at=?,worker_pid=?,worker_start_time=?,att_version=?,exit_code=?,result_json=?,diagnostic_json=?,performance_json=? WHERE job_id=?")) {
                p.setString(1,j.status);p.setString(2,text(j.startedAt));p.setString(3,text(j.finishedAt));
                if(j.workerPid==null)p.setNull(4,java.sql.Types.BIGINT);else p.setLong(4,j.workerPid);
                p.setString(5,text(j.workerStartTime));p.setString(6,ServerBuildInfo.PRODUCT);
                if(j.exitCode==null)p.setNull(7,java.sql.Types.INTEGER);else p.setInt(7,j.exitCode);
                p.setString(8,j.resultJson);p.setString(9,j.diagnosticJson);p.setString(10,ServerRuntime.JSON.writeValueAsString(j.performance()));p.setString(11,j.id);p.executeUpdate();
            }
            if(terminal&&occurrenceId!=null) {
                String scheduleId=null;
                try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT schedule_id FROM load_schedule_executions WHERE occurrence_id=?")) {
                    p.setString(1,occurrenceId);try(ResultSet r=p.executeQuery()){if(r.next())scheduleId=r.getString(1);}
                }
                if(scheduleId!=null)pruneScheduleExecutions(scheduleId);
            }
        }
    }
    synchronized void updateLoadProgress(String jobId,String progressJson) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("UPDATE jobs SET load_progress_json=? WHERE job_id=?")) {
            p.setString(1,progressJson);p.setString(2,jobId);p.executeUpdate();
        }
    }
    synchronized List<String> auditOutcomes(String action) throws Exception {
        List<String> outcomes=new ArrayList<>();
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT outcome FROM audit WHERE action=? ORDER BY audit_id")) {
            p.setString(1,action);try(ResultSet r=p.executeQuery()){while(r.next())outcomes.add(r.getString(1));}
        }
        return outcomes;
    }
    synchronized void audit(String principal,String action,String jobId,String packageId,String outcome) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("INSERT INTO audit(principal,action,job_id,package_id,created_at,outcome) VALUES(?,?,?,?,?,?)")) {
            p.setString(1,bounded(principal,256));p.setString(2,action);p.setString(3,jobId);p.setString(4,packageId);p.setString(5,Instant.now().toString());p.setString(6,outcome);p.executeUpdate();
        }
        long latest=0;try(Connection c=connect();Statement s=c.createStatement();ResultSet r=s.executeQuery("SELECT MAX(audit_id) FROM audit")){if(r.next())latest=r.getLong(1);}
        if(latest>0&&latest%256==0)try(Connection c=connect();Statement s=c.createStatement()){s.execute("DELETE FROM audit WHERE audit_id NOT IN (SELECT audit_id FROM audit ORDER BY audit_id DESC LIMIT 100000)");}
    }
    synchronized void persistSourcePublicationAudit(SourceFileTransaction.AuditRecord record) throws Exception {
        String resources=ServerRuntime.JSON.writeValueAsString(record.resources);
        String detail=("transactionId="+record.transactionId+" before="+record.beforeRevision+" after="+record.afterRevision
                +" requestId="+String.valueOf(record.requestId)+" resources="+String.join(",",record.resources));
        if(detail.length()>200)detail=detail.substring(0,200);
        try(Connection c=connect()) {
            c.setAutoCommit(false);
            try {
                String existingOutcome=null;
                try(PreparedStatement p=c.prepareStatement("SELECT outcome FROM source_publication_audit WHERE transaction_id=?")) {
                    p.setString(1,record.transactionId);try(ResultSet r=p.executeQuery()){if(r.next())existingOutcome=r.getString(1);}
                }
                boolean shouldWriteAudit=existingOutcome==null;
                if(existingOutcome==null) {
                    insertSourcePublicationAudit(c,record,resources);
                } else if(("ROLLED_BACK".equals(record.outcome)&&!"ROLLED_BACK".equals(existingOutcome))
                        ||("FAILED".equals(record.outcome)&&"COMMITTED".equals(existingOutcome))) {
                    try(PreparedStatement p=c.prepareStatement("UPDATE source_publication_audit SET outcome=?,activation_status=? WHERE transaction_id=?")) {
                        p.setString(1,record.outcome);p.setString(2,record.activationStatus);p.setString(3,record.transactionId);
                        if(p.executeUpdate()!=1)throw new java.sql.SQLException("Source publication audit row changed during activation update");
                    }
                    shouldWriteAudit=true;
                } else {
                    // Replays of the same durable outcome are idempotent. A stale COMMITTED
                    // replay must never overwrite a later rollback or activation failure.
                    c.commit();
                    return;
                }
                if(!shouldWriteAudit)throw new java.sql.SQLException("Source publication audit outcome is inconsistent");
                try(PreparedStatement p=c.prepareStatement("INSERT INTO audit(principal,action,job_id,package_id,created_at,outcome,detail) VALUES(?,?,NULL,?,?,?,?)")) {
                    p.setString(1,bounded(record.actor,256));p.setString(2,record.action);
                    p.setString(3,SourceRevisionDomains.PACKAGE_SOURCE.equals(record.domain)?record.scopeId:null);
                    p.setString(4,Instant.now().toString());p.setString(5,record.outcome);p.setString(6,detail);p.executeUpdate();
                }
                c.commit();
            } catch(Exception failure) {
                try { c.rollback(); } catch(Exception ignored) { }
                if(sourcePublicationAuditMatches(record))return;
                throw failure;
            }
        }
    }
    private static void insertSourcePublicationAudit(Connection c,SourceFileTransaction.AuditRecord record,
                                                      String resources) throws Exception {
        try(PreparedStatement p=c.prepareStatement("INSERT INTO source_publication_audit(transaction_id,principal,action,domain,scope_id,outcome,before_revision,after_revision,request_id,resources_json,created_at,before_snapshot_id,after_snapshot_id,validation_revision,activation_status,restored_from_snapshot_id) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            p.setString(1,record.transactionId);p.setString(2,bounded(record.actor,256));p.setString(3,record.action);
            p.setString(4,record.domain);p.setString(5,record.scopeId);p.setString(6,record.outcome);
            p.setString(7,record.beforeRevision);p.setString(8,record.afterRevision);p.setString(9,record.requestId);
            p.setString(10,resources);p.setString(11,record.createdAt);p.setString(12,record.beforeSnapshotId);
            p.setString(13,record.afterSnapshotId);p.setString(14,record.validationRevision);
            p.setString(15,record.activationStatus);p.setString(16,record.restoredFromSnapshotId);p.executeUpdate();
        }
    }
    private boolean sourcePublicationAuditMatches(SourceFileTransaction.AuditRecord record) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement(
                "SELECT outcome,activation_status FROM source_publication_audit WHERE transaction_id=?")) {
            p.setString(1,record.transactionId);
            try(ResultSet r=p.executeQuery()) {
                return r.next()&&record.outcome.equals(r.getString(1))&&record.activationStatus.equals(r.getString(2));
            }
        }
    }
    synchronized SourcePublicationHistory.Batch sourcePublicationHistory(String domain,String scopeId,
                                                                          int offset,int limit) throws Exception {
        if(!Set.of(SourceRevisionDomains.PACKAGE_SOURCE,SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG).contains(domain)
                ||scopeId==null||scopeId.length()>128||offset<0||limit<1||limit>SourcePublicationHistory.MAX_PAGE_SIZE)
            throw new IllegalArgumentException("Source history query is invalid");
        long total;
        try(Connection c=connect();PreparedStatement p=c.prepareStatement(
                "SELECT COUNT(*) FROM source_publication_audit WHERE domain=? AND scope_id=? AND outcome='COMMITTED'")) {
            p.setString(1,domain);p.setString(2,scopeId);try(ResultSet r=p.executeQuery()){r.next();total=r.getLong(1);}
        }
        List<SourceFileTransaction.AuditRecord> records=new ArrayList<>();
        String sql="SELECT transaction_id,principal,action,domain,scope_id,outcome,before_revision,after_revision,request_id,resources_json,created_at,before_snapshot_id,after_snapshot_id,validation_revision,activation_status,restored_from_snapshot_id FROM source_publication_audit WHERE domain=? AND scope_id=? AND outcome='COMMITTED' ORDER BY created_at DESC,transaction_id DESC LIMIT ? OFFSET ?";
        try(Connection c=connect();PreparedStatement p=c.prepareStatement(sql)) {
            p.setString(1,domain);p.setString(2,scopeId);p.setInt(3,limit);p.setInt(4,offset);
            try(ResultSet r=p.executeQuery()) {while(r.next()) {
                List<String> resources=new ArrayList<>();
                com.fasterxml.jackson.databind.JsonNode parsed=ServerRuntime.JSON.readTree(r.getString(10));
                if(parsed==null||!parsed.isArray())throw new java.sql.SQLException("Source publication history is corrupt");
                for(com.fasterxml.jackson.databind.JsonNode path:parsed) {
                    if(!path.isTextual()||resources.size()>=64)throw new java.sql.SQLException("Source publication history is corrupt");
                    resources.add(path.asText());
                }
                records.add(new SourceFileTransaction.AuditRecord(r.getString(1),r.getString(2),r.getString(4),r.getString(5),
                        r.getString(3),r.getString(6),r.getString(7),r.getString(8),r.getString(9),resources,
                        r.getString(12),r.getString(13),r.getString(14),r.getString(15),r.getString(11),r.getString(16)));
            }}
        }
        return new SourcePublicationHistory.Batch(records,total);
    }
    synchronized Set<String> pruneSourcePublicationHistory(String domain,String scopeId,int maxRecords) throws Exception {
        if(!Set.of(SourceRevisionDomains.PACKAGE_SOURCE,SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG).contains(domain)
                ||scopeId==null||scopeId.length()>128||maxRecords<1||maxRecords>SourcePublicationHistory.MAX_RECORDS)
            throw new IllegalArgumentException("Source history retention query is invalid");
        Set<String> retainedSnapshots=new java.util.LinkedHashSet<>();
        try(Connection c=connect()) {
            c.setAutoCommit(false);
            try {
                String select="SELECT before_snapshot_id,after_snapshot_id FROM source_publication_audit WHERE domain=? AND scope_id=? AND outcome='COMMITTED' ORDER BY created_at DESC,transaction_id DESC LIMIT ?";
                try(PreparedStatement p=c.prepareStatement(select)) {
                    p.setString(1,domain);p.setString(2,scopeId);p.setInt(3,maxRecords);
                    try(ResultSet r=p.executeQuery()) {while(r.next()) {
                        String before=r.getString(1),after=r.getString(2);
                        if(before!=null&&before.matches("R[A-F0-9]{32}"))retainedSnapshots.add(before);
                        if(after!=null&&after.matches("R[A-F0-9]{32}"))retainedSnapshots.add(after);
                    }}
                }
                String delete="DELETE FROM source_publication_audit WHERE domain=? AND scope_id=? AND outcome='COMMITTED' AND transaction_id NOT IN (SELECT transaction_id FROM source_publication_audit WHERE domain=? AND scope_id=? AND outcome='COMMITTED' ORDER BY created_at DESC,transaction_id DESC LIMIT ?)";
                try(PreparedStatement p=c.prepareStatement(delete)) {
                    p.setString(1,domain);p.setString(2,scopeId);p.setString(3,domain);p.setString(4,scopeId);p.setInt(5,maxRecords);p.executeUpdate();
                }
                c.commit();
            } catch(Exception failure) {
                rollbackPreservingFailure(c,failure);
                throw failure;
            }
        }
        return java.util.Collections.unmodifiableSet(retainedSnapshots);
    }
    private boolean sourcePublicationAuditExists(String transactionId) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT transaction_id FROM source_publication_audit WHERE transaction_id=?")) {
            p.setString(1,transactionId);try(ResultSet r=p.executeQuery()){return r.next();}
        }
    }
    synchronized int authUserCount() throws Exception {try(Connection c=connect();Statement s=c.createStatement();ResultSet r=s.executeQuery("SELECT COUNT(*) FROM auth_users")){r.next();return r.getInt(1);}}
    synchronized boolean bootstrapClaimed() throws Exception {try(Connection c=connect();Statement s=c.createStatement();ResultSet r=s.executeQuery("SELECT COUNT(*) FROM auth_bootstrap_claim WHERE claim_id=1")){r.next();return r.getInt(1)>0;}}
    synchronized Map<String,Object> authUser(String login) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT login_id,display_name,password_hash,role,active,csrf_token FROM auth_users WHERE login_id=?")){p.setString(1,login);try(ResultSet r=p.executeQuery()){if(!r.next())return null;Map<String,Object> m=new LinkedHashMap<>();m.put("loginId",r.getString(1));m.put("displayName",r.getString(2));m.put("passwordHash",r.getString(3));m.put("role",r.getString(4));m.put("active",r.getBoolean(5));m.put("csrfToken",r.getString(6));return m;}}
    }
    synchronized String localPreferenceSubject(String login) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT account_id FROM auth_users WHERE login_id=? AND active=TRUE")) {
            p.setString(1,login);try(ResultSet r=p.executeQuery()){return r.next()?"local:"+r.getString(1):null;}
        }
    }
    synchronized Map<String,Object> userPreferences(String subject) throws Exception {
        validatePreferenceSubject(subject);
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT language,theme,version,updated_at FROM user_preferences WHERE subject_id=?")) {
            p.setString(1,subject);try(ResultSet r=p.executeQuery()) {
                Map<String,Object> result=new LinkedHashMap<>();result.put("available",true);
                if(!r.next()){result.put("language",null);result.put("theme",null);result.put("version",0L);result.put("updatedAt",null);return result;}
                result.put("language",r.getString(1));result.put("theme",r.getString(2));result.put("version",r.getLong(3));result.put("updatedAt",r.getString(4));return result;
            }
        }
    }
    synchronized Map<String,Object> updateUserPreferences(String subject,String language,boolean setLanguage,String theme,boolean setTheme,boolean migrateIfAbsent) throws Exception {
        validatePreferenceSubject(subject);if(!setLanguage&&!setTheme)throw new IllegalArgumentException("At least one preference is required");
        if(setLanguage&&!Set.of("browser","en","zh-Hant").contains(language))throw new IllegalArgumentException("Invalid language preference");
        if(setTheme&&!Set.of("system","light","dark").contains(theme))throw new IllegalArgumentException("Invalid theme preference");
        try(Connection c=connect()) {
            c.setAutoCommit(false);
            try {
                String oldLanguage=null,oldTheme=null;long oldVersion=0;boolean exists=false;
                try(PreparedStatement p=c.prepareStatement("SELECT language,theme,version FROM user_preferences WHERE subject_id=? FOR UPDATE")) {
                    p.setString(1,subject);try(ResultSet r=p.executeQuery()){if(r.next()){exists=true;oldLanguage=r.getString(1);oldTheme=r.getString(2);oldVersion=r.getLong(3);}}
                }
                String nextLanguage=setLanguage?language:oldLanguage,nextTheme=setTheme?theme:oldTheme;
                if(migrateIfAbsent&&exists) {
                    if(oldLanguage!=null)nextLanguage=oldLanguage;else if(!setLanguage)nextLanguage=null;
                    if(oldTheme!=null)nextTheme=oldTheme;else if(!setTheme)nextTheme=null;
                }
                boolean changed=!exists||!java.util.Objects.equals(oldLanguage,nextLanguage)||!java.util.Objects.equals(oldTheme,nextTheme);
                long nextVersion=changed?oldVersion+1:oldVersion;String updatedAt=changed?Instant.now().toString():null;
                if(!exists)try(PreparedStatement p=c.prepareStatement("INSERT INTO user_preferences(subject_id,language,theme,version,updated_at) VALUES(?,?,?,?,?)")) {
                    p.setString(1,subject);p.setString(2,nextLanguage);p.setString(3,nextTheme);p.setLong(4,nextVersion);p.setString(5,updatedAt);p.executeUpdate();
                } else if(changed)try(PreparedStatement p=c.prepareStatement("UPDATE user_preferences SET language=?,theme=?,version=?,updated_at=? WHERE subject_id=?")) {
                    p.setString(1,nextLanguage);p.setString(2,nextTheme);p.setLong(3,nextVersion);p.setString(4,updatedAt);p.setString(5,subject);p.executeUpdate();
                }
                c.commit();return userPreferences(subject);
            } catch(Exception failure){rollbackPreservingFailure(c,failure);throw failure;}
        }
    }
    private static void validatePreferenceSubject(String subject) {
        if(subject==null||subject.isBlank()||subject.length()>320||subject.chars().anyMatch(Character::isISOControl))throw new IllegalArgumentException("Authenticated user identity is unavailable");
    }
    synchronized List<Map<String,Object>> authUsers() throws Exception {
        List<Map<String,Object>> users=new ArrayList<>();try(Connection c=connect();Statement s=c.createStatement();ResultSet r=s.executeQuery("SELECT login_id,display_name,role,active,updated_at FROM auth_users ORDER BY login_id")){while(r.next()){Map<String,Object> u=new LinkedHashMap<>();u.put("loginId",r.getString(1));u.put("displayName",r.getString(2));u.put("role",r.getString(3));u.put("active",r.getBoolean(4));u.put("updatedAt",r.getString(5));users.add(u);}}return users;
    }
    synchronized long activeAdminCount() throws Exception {try(Connection c=connect();Statement s=c.createStatement();ResultSet r=s.executeQuery("SELECT COUNT(*) FROM auth_users WHERE role='ADMIN' AND active=TRUE")){r.next();return r.getLong(1);}}
    boolean ownsJob(String id,String login) throws Exception {
        if(!isActiveUser(login))return false;
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT 1 FROM jobs WHERE job_id=?")) {
            p.setString(1,id);try(ResultSet r=p.executeQuery()){return r.next();}
        }
    }
    synchronized List<Map<String,Object>> listOwned(int limit,String login) throws Exception {
        if(!isActiveUser(login))return List.of();
        return list(limit);
    }
    synchronized List<Map<String,Object>> listOwnedLoad(int limitPlusOne,int offset,String login) throws Exception {
        if(!isActiveUser(login))return List.of();
        return listLoad(limitPlusOne,offset);
    }
    synchronized List<Map<String,Object>> listLoad(int limitPlusOne,int offset) throws Exception {
        return listLoad(limitPlusOne,offset,null,false);
    }
    synchronized List<Map<String,Object>> listLoad(int limitPlusOne,int offset,String search,boolean pinnedOnly) throws Exception {
        List<Map<String,Object>> out=new ArrayList<>();
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT job_id,command,package_id,principal,status,created_at,started_at,finished_at,exit_code,request_summary,pinned,pinned_at,pinned_by,pin_reason FROM jobs WHERE command='load' AND (retention_state IS NULL OR retention_state<>'DELETING') AND LOCATE(?,LOWER(COALESCE(principal,''))) > 0"+(pinnedOnly?" AND pinned=TRUE":"")+" ORDER BY created_at DESC,job_id DESC LIMIT ? OFFSET ?")){
            p.setString(1,search==null?"":search.trim().toLowerCase(java.util.Locale.ROOT));p.setInt(2,limitPlusOne);p.setInt(3,offset);try(ResultSet r=p.executeQuery()){while(r.next())out.add(jobSummary(r));}
        }return out;
    }
    /** One snapshot for page membership, authorized totals and group aggregates. Never reads evidence or private specs. */
    Map<String,Object> queryJobs(JobQuery query) throws Exception {
        List<Object> parameters=new ArrayList<>();String where=query.where(parameters);
        try(Connection c=connect()) {
            c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);c.setAutoCommit(false);
            try {
                // Check in the same repeatable-read snapshot as totals/page/groups: never return partial search.
                if(query.search!=null&&targetSearchPending(c))throw new TargetSearchPendingException();
                long total;
                try(PreparedStatement p=c.prepareStatement("SELECT COUNT(*) FROM jobs WHERE "+where)) {
                    bind(p,parameters);try(ResultSet r=p.executeQuery()){r.next();total=r.getLong(1);}
                }
                List<Map<String,Object>> items=new ArrayList<>();
                String projection="job_id,command,package_id,principal,status,created_at,started_at,finished_at,exit_code,request_summary,pinned,pinned_at,pinned_by,pin_reason,retention_state,target_identity,target_group,environment,originating_schedule_id,submission_source,schedule_owner,execution_principal,submitted_by,triggered_by,CASE WHEN originating_schedule_id IS NOT NULL AND EXISTS (SELECT 1 FROM load_schedules s WHERE s.schedule_id=jobs.originating_schedule_id) THEN TRUE ELSE FALSE END";
                try(PreparedStatement p=c.prepareStatement("SELECT "+projection+" FROM jobs WHERE "+where+" ORDER BY "+query.order()+" LIMIT ? OFFSET ?")) {
                    bind(p,parameters);p.setInt(parameters.size()+1,query.limit);p.setInt(parameters.size()+2,query.offset);
                    try(ResultSet r=p.executeQuery()){while(r.next()) {
                        Map<String,Object> item=jobSummary(r);item.put("deletionState",r.getString(15));
                        String identity=r.getString(16);
                        if(identity!=null)try {item.put("targetIdentity",ServerRuntime.JSON.readValue(identity,Map.class));}
                        catch(com.fasterxml.jackson.core.JsonProcessingException invalid) { /* Legacy malformed display metadata: retain Job-ID fallback. */ }
                        item.put("scheduled","scheduled".equals(r.getString(20))||r.getString(19)!=null||scheduledScheduleId(r.getString(4))!=null);
                        String scheduleId=r.getString(19);
                        item.put("submissionSource",r.getString(20)==null?"manual":r.getString(20));item.put("originatingScheduleId",scheduleId);item.put("scheduleId",scheduleId);item.put("scheduleAvailable",r.getBoolean(25));
                        item.put("scheduleOwner",r.getString(21));item.put("executionPrincipal",r.getString(22));item.put("submittedBy",r.getString(23));item.put("triggeredBy",r.getString(24));
                        item.put("targetGroup",r.getString(17));item.put("environment",r.getString(18));items.add(item);
                    }}
                }
                List<Map<String,Object>> groups=new ArrayList<>();
                if(query.grouped&&!items.isEmpty()) {
                    List<Object> groupParameters=new ArrayList<>(parameters);List<String> predicates=new ArrayList<>();Set<List<String>> seen=new java.util.HashSet<>();
                    for(var item:items) {
                        List<String> key=List.of(String.valueOf(item.get("packageId")),String.valueOf(item.get("environment")),String.valueOf(item.get("targetGroup")));
                        if(seen.add(key)){predicates.add("(package_id=? AND environment=? AND target_group=?)");groupParameters.addAll(key);}
                    }
                    try(PreparedStatement p=c.prepareStatement("SELECT package_id,environment,target_group,COUNT(*),MAX(created_at),SUM(CASE WHEN status='PASS' THEN 1 ELSE 0 END),SUM(CASE WHEN status='FAIL' THEN 1 ELSE 0 END),SUM(CASE WHEN status='ERROR' THEN 1 ELSE 0 END),SUM(CASE WHEN status='CANCELLED' THEN 1 ELSE 0 END),SUM(CASE WHEN status IN ('QUEUED','PREPARING','RUNNING','CANCEL_REQUESTED') THEN 1 ELSE 0 END),SUM(CASE WHEN status='INVALID' THEN 1 ELSE 0 END) FROM jobs WHERE "+where+" AND ("+String.join(" OR ",predicates)+") GROUP BY package_id,environment,target_group")) {
                        bind(p,groupParameters);try(ResultSet r=p.executeQuery()){while(r.next()) {
                            Map<String,Object> group=new LinkedHashMap<>();group.put("packageId",r.getString(1));group.put("environment",r.getString(2));group.put("targetGroup",r.getString(3));group.put("total",r.getLong(4));group.put("lastCreatedAt",r.getString(5));
                            group.put("statuses",Map.of("PASS",r.getLong(6),"FAIL",r.getLong(7),"ERROR",r.getLong(8),"CANCELLED",r.getLong(9),"inProgress",r.getLong(10),"INVALID",r.getLong(11)));groups.add(group);
                        }}
                    }
                }
                List<String> principals=new ArrayList<>(),packages=new ArrayList<>();
                try(PreparedStatement p=c.prepareStatement("SELECT DISTINCT principal FROM jobs WHERE (retention_state IS NULL OR retention_state<>'DELETING') AND principal NOT LIKE 'load-schedule:%' AND principal NOT LIKE 'debug-schedule:%' AND originating_schedule_id IS NULL AND LOCATE(LOWER(?),LOWER(principal))>0 ORDER BY principal LIMIT 30")) {
                    p.setString(1,"text".equals(query.principalMode)&&query.principal!=null?query.principal:"");
                    try(ResultSet r=p.executeQuery()){while(r.next())principals.add(r.getString(1));}
                }
                List<String> executionPrincipals=identitySuggestions(c,"execution_principal","text".equals(query.executionPrincipalMode)?query.executionPrincipal:null);
                List<String> scheduleOwners=identitySuggestions(c,"schedule_owner","text".equals(query.scheduleOwnerMode)?query.scheduleOwner:null);
                List<String> triggerActors=identitySuggestions(c,"triggered_by","text".equals(query.triggeredByMode)?query.triggeredBy:null);
                try(PreparedStatement p=c.prepareStatement("SELECT DISTINCT package_id FROM jobs WHERE (retention_state IS NULL OR retention_state<>'DELETING') ORDER BY package_id LIMIT 100");ResultSet r=p.executeQuery()){while(r.next())packages.add(r.getString(1));}
                c.commit();Map<String,Object> response=new LinkedHashMap<>();response.put("items",items);response.put("total",total);response.put("offset",query.offset);response.put("limit",query.limit);response.put("nextOffset",query.offset+(long)items.size()<total?query.offset+items.size():null);response.put("groups",groups);response.put("principalSuggestions",principals);response.put("executionPrincipalSuggestions",executionPrincipals);response.put("scheduleOwnerSuggestions",scheduleOwners);response.put("triggeredBySuggestions",triggerActors);response.put("packageSuggestions",packages);return response;
            } catch(Exception failure){rollbackPreservingFailure(c,failure);throw failure;}
        }
    }
    private static List<String> identitySuggestions(Connection c,String column,String search) throws Exception {
        if(!Set.of("execution_principal","schedule_owner","triggered_by").contains(column))throw new IllegalArgumentException("Unsupported identity column");
        List<String> values=new ArrayList<>();String sql="SELECT DISTINCT "+column+" FROM jobs WHERE (retention_state IS NULL OR retention_state<>'DELETING') AND "+column+" IS NOT NULL"+(search==null?"":" AND LOCATE(LOWER(?),LOWER("+column+"))>0")+" ORDER BY "+column+" LIMIT 30";
        try(PreparedStatement p=c.prepareStatement(sql)){if(search!=null)p.setString(1,search);try(ResultSet r=p.executeQuery()){while(r.next())values.add(r.getString(1));}}
        return values;
    }
    private static void bind(PreparedStatement p,List<Object> parameters) throws Exception {for(int i=0;i<parameters.size();i++)p.setObject(i+1,parameters.get(i));}

    private static Map<String,Object> jobSummary(ResultSet r) throws Exception {
        Map<String,Object> m=new LinkedHashMap<>();m.put("jobId",r.getString(1));m.put("command",r.getString(2));m.put("executionType",Job.executionType(r.getString(2)));
        m.put("packageId",r.getString(3));m.put("principal",r.getString(4));m.put("status",r.getString(5));m.put("createdAt",r.getString(6));
        m.put("startedAt",r.getString(7));m.put("finishedAt",r.getString(8));m.put("exitCode",r.getObject(9));
        m.put("pinned",r.getBoolean(11));m.put("pinnedAt",r.getString(12));m.put("pinnedBy",r.getString(13));
        m.put("pinReason",r.getString(14));
        String summary=r.getString(10);
        if(summary!=null&&!summary.isBlank())try {
            @SuppressWarnings("unchecked") Map<String,Object> details=ServerRuntime.JSON.readValue(summary,Map.class);
            for(String key:List.of("scenario","environment","model","configuration"))if(details.get(key)!=null)m.put(key,details.get(key));
        } catch(Exception ignored) { /* Older or malformed summaries do not make job history unavailable. */ }
        return m;
    }
    synchronized void createAuthUser(String login,String display,String hash,String role,String csrf) throws Exception {try(Connection c=connect();PreparedStatement p=c.prepareStatement("INSERT INTO auth_users(login_id,display_name,password_hash,role,active,updated_at,csrf_token,account_id) VALUES(?,?,?,?,TRUE,?,?,?)")){p.setString(1,login);p.setString(2,display);p.setString(3,hash);p.setString(4,role);p.setString(5,Instant.now().toString());p.setString(6,csrf);p.setString(7,java.util.UUID.randomUUID().toString());p.executeUpdate();}}
    void createBootstrapAdmin(String login,String display,String hash,String csrf) throws Exception {
        try(Connection c=connect()) {
            c.setAutoCommit(false);
            try {
                try(Statement s=c.createStatement();ResultSet r=s.executeQuery("SELECT COUNT(*) FROM auth_users")){r.next();if(r.getLong(1)>0)throw new AuthService.AuthFailure(409,"ATT-AUTH-BOOTSTRAP-CLOSED");}
                try(PreparedStatement claim=c.prepareStatement("INSERT INTO auth_bootstrap_claim(claim_id,claimed_at) VALUES(1,?)")){claim.setString(1,Instant.now().toString());claim.executeUpdate();}
                try(PreparedStatement user=c.prepareStatement("INSERT INTO auth_users(login_id,display_name,password_hash,role,active,updated_at,csrf_token,account_id) VALUES(?,?,?,'ADMIN',TRUE,?,?,?)")){user.setString(1,login);user.setString(2,display);user.setString(3,hash);user.setString(4,Instant.now().toString());user.setString(5,csrf);user.setString(6,java.util.UUID.randomUUID().toString());user.executeUpdate();}
                c.commit();
            } catch(Exception failure) {
                c.rollback();
                if(failure instanceof java.sql.SQLException sql&&"23505".equals(sql.getSQLState()))throw new AuthService.AuthFailure(409,"ATT-AUTH-BOOTSTRAP-CLOSED");
                throw failure;
            }
        }
    }
    synchronized void updateAuthPassword(String login,String hash,String csrf) throws Exception {
        try(Connection c=connect()) {
            c.setAutoCommit(false);
            try(PreparedStatement update=c.prepareStatement("UPDATE auth_users SET password_hash=?,csrf_token=?,updated_at=? WHERE login_id=?")) {
                update.setString(1,hash);update.setString(2,csrf);update.setString(3,Instant.now().toString());update.setString(4,login);
                if(update.executeUpdate()==0)throw new AuthService.AuthFailure(404,"ATT-AUTH-USER-NOT-FOUND");
                try(PreparedStatement revoke=c.prepareStatement("DELETE FROM auth_sessions WHERE login_id=?")){revoke.setString(1,login);revoke.executeUpdate();}
                c.commit();
            } catch(Exception failure){rollbackPreservingFailure(c,failure);throw failure;}
        }
    }
    synchronized void recoverExistingAdmin(String login,String hash,String csrf) throws Exception {
        try(Connection c=connect()) {
            c.setAutoCommit(false);
            try {
                String role;
                try(PreparedStatement lookup=c.prepareStatement("SELECT role FROM auth_users WHERE login_id=? FOR UPDATE")) {
                    lookup.setString(1,login);try(ResultSet result=lookup.executeQuery()) {
                        if(!result.next())throw new IllegalArgumentException("The requested existing account was not found");
                        role=result.getString(1);
                    }
                }
                if(!"ADMIN".equals(role))throw new IllegalArgumentException("Recovery can update an existing ADMIN account only");
                try(PreparedStatement update=c.prepareStatement("UPDATE auth_users SET password_hash=?,csrf_token=?,active=TRUE,updated_at=? WHERE login_id=? AND role='ADMIN'")) {
                    update.setString(1,hash);update.setString(2,csrf);update.setString(3,Instant.now().toString());update.setString(4,login);update.executeUpdate();
                }
                try(PreparedStatement revoke=c.prepareStatement("DELETE FROM auth_sessions WHERE login_id=?")){revoke.setString(1,login);revoke.executeUpdate();}
                try(PreparedStatement audit=c.prepareStatement("INSERT INTO audit(principal,action,created_at,outcome) VALUES(?,?,?,?)")) {
                    audit.setString(1,"offline-admin-recovery:"+login);audit.setString(2,"ADMIN_RECOVERY");audit.setString(3,Instant.now().toString());audit.setString(4,"SUCCESS");audit.executeUpdate();
                }
                c.commit();
            } catch(Exception failure){rollbackPreservingFailure(c,failure);throw failure;}
        }
    }
    synchronized void setAuthActive(String login,boolean active) throws Exception {
        try(Connection c=connect()) {
            c.setAutoCommit(false);
            try {
                String role;boolean wasActive;
                try(PreparedStatement lookup=c.prepareStatement("SELECT role,active FROM auth_users WHERE login_id=?")) {
                    lookup.setString(1,login);try(ResultSet result=lookup.executeQuery()) {
                        if(!result.next())throw new IllegalArgumentException("Unknown user");
                        role=result.getString(1);wasActive=result.getBoolean(2);
                    }
                }
                if(!active&&wasActive&&"ADMIN".equals(role)) {
                    try(Statement lock=c.createStatement();ResultSet guard=lock.executeQuery("SELECT claim_id FROM auth_bootstrap_claim WHERE claim_id=1 FOR UPDATE")) {
                        if(!guard.next())throw new IllegalStateException("The local administrator guard is missing");
                    }
                    try(Statement count=c.createStatement();ResultSet admins=count.executeQuery("SELECT COUNT(*) FROM auth_users WHERE role='ADMIN' AND active=TRUE")) {
                        admins.next();if(admins.getLong(1)<=1)throw new AuthService.AuthFailure(409,"ATT-AUTH-LAST-ADMIN");
                    }
                }
                try(PreparedStatement update=c.prepareStatement("UPDATE auth_users SET active=?,updated_at=? WHERE login_id=?")) {
                    update.setBoolean(1,active);update.setString(2,Instant.now().toString());update.setString(3,login);update.executeUpdate();
                }
                if(!active)try(PreparedStatement revoke=c.prepareStatement("DELETE FROM auth_sessions WHERE login_id=?")){revoke.setString(1,login);revoke.executeUpdate();}
                c.commit();
            } catch(Exception failure){rollbackPreservingFailure(c,failure);throw failure;}
        }
    }
    synchronized void saveAuthSession(String tokenHash,String login,String csrf,long now,long expiry) throws Exception {try(Connection c=connect();PreparedStatement p=c.prepareStatement("INSERT INTO auth_sessions(token_hash,login_id,csrf_token,created_at,last_seen,absolute_expiry) VALUES(?,?,?,?,?,?)")){p.setString(1,tokenHash);p.setString(2,login);p.setString(3,csrf);p.setLong(4,now);p.setLong(5,now);p.setLong(6,expiry);p.executeUpdate();}}
    synchronized Map<String,String> authSession(String hash,long now,long idleMillis) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT s.login_id,s.csrf_token,s.last_seen,s.absolute_expiry,u.display_name,u.role,u.active FROM auth_sessions s JOIN auth_users u ON u.login_id=s.login_id WHERE s.token_hash=?")){p.setString(1,hash);try(ResultSet r=p.executeQuery()){if(!r.next())return null;long seen=r.getLong(3),expiry=r.getLong(4);if(!r.getBoolean(7)||now>expiry||now-seen>idleMillis){deleteAuthSession(hash);return null;}try(Connection touchConnection=connect();PreparedStatement touch=touchConnection.prepareStatement("UPDATE auth_sessions SET last_seen=? WHERE token_hash=?")){touch.setLong(1,now);touch.setString(2,hash);touch.executeUpdate();}Map<String,String> m=new LinkedHashMap<>();m.put("loginId",r.getString(1));m.put("csrfToken",r.getString(2));m.put("displayName",r.getString(5));m.put("role",r.getString(6));return m;}}
    }

    /** Insert a durable QUEUED validation record before its task is offered to the bounded executor. */
    synchronized String createValidationRecord(String id,String actor,boolean all,String scope,String packageId,String target,
            String environment,String requestId,String submittedAt,String planJson,ServerConfig.ValidationRecords limits,
            Instant now) throws Exception {
        return createValidationRecord(id,actor,all,scope,packageId,target,environment,requestId,submittedAt,planJson,limits,now,true);
    }

    synchronized String createValidationRecord(String id,String actor,boolean all,String scope,String packageId,String target,
            String environment,String requestId,String submittedAt,String planJson,ServerConfig.ValidationRecords limits,
            Instant now,boolean deduplicateActive) throws Exception {
        long bytes=validationRecordBytes(planJson,null);
        if(bytes>limits.maxRecordBytes)throw new IllegalArgumentException("Validation request exceeds the configured record size limit");
        try(Connection c=connect()) {
            c.setAutoCommit(false);
            try {
                deleteExpiredValidationRecords(c,now.minus(Duration.ofDays(limits.retentionDays)));
                if(deduplicateActive) {
                    try(PreparedStatement duplicate=c.prepareStatement("SELECT validation_id FROM validation_records WHERE actor=? AND all_scope=? AND scope=? AND ((package_id=?) OR (package_id IS NULL AND ? IS NULL)) AND ((target=?) OR (target IS NULL AND ? IS NULL)) AND ((environment=?) OR (environment IS NULL AND ? IS NULL)) AND state IN ('QUEUED','RUNNING') ORDER BY submitted_at DESC,validation_id DESC LIMIT 1")) {
                        duplicate.setString(1,actor);duplicate.setBoolean(2,all);duplicate.setString(3,scope);
                        duplicate.setString(4,packageId);duplicate.setString(5,packageId);duplicate.setString(6,target);duplicate.setString(7,target);
                        duplicate.setString(8,environment);duplicate.setString(9,environment);
                        try(ResultSet row=duplicate.executeQuery()) {
                            if(row.next()){String existing=row.getString(1);c.commit();return existing;}
                        }
                    }
                }
                while(validationRecordCountOver(c,limits.maxRecords,limits.maxTotalBytes,bytes)) {
                    String oldest=oldestTerminalValidationId(c);
                    if(oldest==null)throw new ServerRuntime.InspectionCapacityException();
                    try(PreparedStatement delete=c.prepareStatement("DELETE FROM validation_records WHERE validation_id=? AND state NOT IN ('QUEUED','RUNNING')")) {
                        delete.setString(1,oldest);if(delete.executeUpdate()==0)continue;
                    }
                }
                try(PreparedStatement p=c.prepareStatement("INSERT INTO validation_records(validation_id,actor,all_scope,scope,package_id,target,environment,state,phase,request_id,submitted_at,plan_json,record_bytes) VALUES(?,?,?,?,?,?,?,'QUEUED','QUEUED',?,?,?,?)")) {
                    p.setString(1,id);p.setString(2,actor);p.setBoolean(3,all);p.setString(4,scope);p.setString(5,packageId);
                    p.setString(6,target);p.setString(7,environment);p.setString(8,requestId);p.setString(9,submittedAt);
                    p.setString(10,planJson);p.setLong(11,bytes);p.executeUpdate();
                }
                c.commit();return null;
            } catch(Exception failure){rollbackPreservingFailure(c,failure);throw failure;}
        }
    }

    synchronized void deleteValidationRecord(String id,String actor) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("DELETE FROM validation_records WHERE validation_id=? AND actor=? AND state='QUEUED'")) {
            p.setString(1,id);p.setString(2,actor);p.executeUpdate();
        }
    }

    synchronized Map<String,Object> activeValidationRecord(String actor,boolean all,String scope,String packageId,String target,
            String environment) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT validation_id,actor,all_scope,scope,package_id,target,environment,state,phase,request_id,submitted_at,started_at,finished_at,queue_elapsed_ms,execution_elapsed_ms,total_elapsed_ms,source_revision,error_code,error_message,overall_status FROM validation_records WHERE actor=? AND all_scope=? AND scope=? AND ((package_id=?) OR (package_id IS NULL AND ? IS NULL)) AND ((target=?) OR (target IS NULL AND ? IS NULL)) AND ((environment=?) OR (environment IS NULL AND ? IS NULL)) AND state IN ('QUEUED','RUNNING') ORDER BY submitted_at DESC,validation_id DESC LIMIT 1")) {
            p.setString(1,actor);p.setBoolean(2,all);p.setString(3,scope);p.setString(4,packageId);p.setString(5,packageId);
            p.setString(6,target);p.setString(7,target);p.setString(8,environment);p.setString(9,environment);
            try(ResultSet row=p.executeQuery()){return row.next()?readValidationRecordSummary(row):null;}
        }
    }

    synchronized Map<String,Object> validationRecord(String id,String actor) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT validation_id,actor,all_scope,scope,package_id,target,environment,state,phase,request_id,submitted_at,started_at,finished_at,queue_elapsed_ms,execution_elapsed_ms,total_elapsed_ms,source_revision,report_json,error_code,error_message,plan_json,record_bytes FROM validation_records WHERE validation_id=? AND actor=?")) {
            p.setString(1,id);p.setString(2,actor);try(ResultSet r=p.executeQuery()){return r.next()?readValidationRecord(r):null;}
        }
    }

    synchronized List<Map<String,Object>> validationRecords(String actor,String packageId,String scope,boolean includeAll,
            String beforeAt,String beforeId,int limit) throws Exception {
        return validationRecords(actor,packageId,scope,null,null,false,includeAll,beforeAt,beforeId,limit);
    }

    synchronized List<Map<String,Object>> validationRecords(String actor,String packageId,String scope,String target,
            String environment,boolean matchContext,boolean includeAll,String beforeAt,String beforeId,int limit) throws Exception {
        return validationRecords(actor,packageId,scope,target,environment,null,matchContext,includeAll,beforeAt,beforeId,limit);
    }

    synchronized List<Map<String,Object>> validationRecords(String actor,String packageId,String scope,String target,
            String environment,String status,boolean matchContext,boolean includeAll,String beforeAt,String beforeId,int limit) throws Exception {
        StringBuilder sql=new StringBuilder("SELECT validation_id,actor,all_scope,scope,package_id,target,environment,state,phase,request_id,submitted_at,started_at,finished_at,queue_elapsed_ms,execution_elapsed_ms,total_elapsed_ms,source_revision,error_code,error_message,overall_status FROM validation_records WHERE actor=?");
        if(matchContext) {
            sql.append(" AND ((package_id=?) OR (package_id IS NULL AND ? IS NULL)) AND scope=? AND ((target=?) OR (target IS NULL AND ? IS NULL)) AND ((environment=?) OR (environment IS NULL AND ? IS NULL))");
        } else {
            if(packageId!=null)sql.append(" AND package_id=?");if(scope!=null)sql.append(" AND scope=?");if(environment!=null)sql.append(" AND environment=?");
        }
        if(status!=null)sql.append(" AND state=?");
        if(!includeAll)sql.append(" AND all_scope=FALSE");
        if(beforeAt!=null)sql.append(" AND (submitted_at<? OR (submitted_at=? AND validation_id<?))");
        sql.append(" ORDER BY submitted_at DESC,validation_id DESC LIMIT ?");
        List<Map<String,Object>> out=new ArrayList<>();
        try(Connection c=connect();PreparedStatement p=c.prepareStatement(sql.toString())) {
            int n=1;p.setString(n++,actor);
            if(matchContext) {
                p.setString(n++,packageId);p.setString(n++,packageId);p.setString(n++,scope);
                p.setString(n++,target);p.setString(n++,target);p.setString(n++,environment);p.setString(n++,environment);
            } else {
                if(packageId!=null)p.setString(n++,packageId);if(scope!=null)p.setString(n++,scope);if(environment!=null)p.setString(n++,environment);
            }
            if(status!=null)p.setString(n++,status);
            if(beforeAt!=null){p.setString(n++,beforeAt);p.setString(n++,beforeAt);p.setString(n++,beforeId);}p.setInt(n,limit);
            try(ResultSet r=p.executeQuery()){while(r.next())out.add(readValidationRecordSummary(r));}
        }
        return out;
    }

    synchronized List<Map<String,Object>> validationRecordSummaries(String actor,int limit) throws Exception {
        String sql="SELECT validation_id,actor,all_scope,scope,package_id,target,environment,state,phase,request_id,submitted_at,started_at,finished_at,queue_elapsed_ms,execution_elapsed_ms,total_elapsed_ms,source_revision,error_code,error_message,overall_status FROM validation_records WHERE actor=? ORDER BY CASE WHEN state IN ('QUEUED','RUNNING') THEN 0 ELSE 1 END,submitted_at DESC,validation_id DESC LIMIT ?";
        List<Map<String,Object>> out=new ArrayList<>();
        try(Connection c=connect();PreparedStatement p=c.prepareStatement(sql)) {
            p.setString(1,actor);p.setInt(2,limit);try(ResultSet r=p.executeQuery()){while(r.next())out.add(readValidationRecordSummary(r));}
        }
        return out;
    }

    synchronized boolean startValidationRecord(String id,String startedAt,long queueElapsedMs) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("UPDATE validation_records SET state='RUNNING',phase=NULL,started_at=?,queue_elapsed_ms=? WHERE validation_id=? AND state='QUEUED'")) {
            p.setString(1,startedAt);p.setLong(2,queueElapsedMs);p.setString(3,id);return p.executeUpdate()==1;
        }
    }

    synchronized void validationSourceContext(String id,String environment,String sourceRevision) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("UPDATE validation_records SET environment=COALESCE(?,environment),source_revision=? WHERE validation_id=? AND state='RUNNING'")) {
            p.setString(1,environment);p.setString(2,sourceRevision);p.setString(3,id);p.executeUpdate();
        }
    }

    synchronized boolean finishValidationRecord(String id,String state,String finishedAt,long queueElapsedMs,
            long executionElapsedMs,long totalElapsedMs,String reportJson,String errorCode,String errorMessage,
            ServerConfig.ValidationRecords limits) throws Exception {
        return finishValidationRecord(id,state,finishedAt,queueElapsedMs,executionElapsedMs,totalElapsedMs,
                reportJson,null,errorCode,errorMessage,limits);
    }

    synchronized boolean finishValidationRecord(String id,String state,String finishedAt,long queueElapsedMs,
            long executionElapsedMs,long totalElapsedMs,String reportJson,String overallStatus,String errorCode,String errorMessage,
            ServerConfig.ValidationRecords limits) throws Exception {
        if(!Set.of("COMPLETED","FAILED","TIMED_OUT","INTERRUPTED").contains(state))
            throw new IllegalArgumentException("Invalid terminal validation state");
        if(overallStatus!=null&&!Set.of("PASS","INVALID","PARTIAL").contains(overallStatus))
            throw new IllegalArgumentException("Invalid validation outcome");
        if(!"COMPLETED".equals(state)||reportJson==null)overallStatus=null;
        long bytes=validationRecordBytes(null,reportJson);
        if(bytes>limits.maxRecordBytes){
            state="FAILED";reportJson=null;overallStatus=null;errorCode="ATT-SERVER-VALIDATION-RECORD-LIMIT";
            errorMessage="The safe validation report exceeded the configured record size limit";
            bytes=validationRecordBytes(null,null);
        }
        long additionalBytes=bytes-validationRecordBytes(null,null);
        try(Connection c=connect()) {
            c.setAutoCommit(false);
            try {
                long currentBytes;
                try(PreparedStatement current=c.prepareStatement("SELECT record_bytes FROM validation_records WHERE validation_id=? AND state IN ('QUEUED','RUNNING')")) {
                    current.setString(1,id);try(ResultSet row=current.executeQuery()) {
                        if(!row.next()){c.rollback();return false;}currentBytes=row.getLong(1);
                    }
                }
                if(currentBytes+additionalBytes>limits.maxRecordBytes) {
                    state="FAILED";reportJson=null;overallStatus=null;errorCode="ATT-SERVER-VALIDATION-RECORD-LIMIT";
                    errorMessage="The safe validation report exceeded the configured record size limit";
                    additionalBytes=0;
                }
                while(additionalBytes>0&&validationRecordTotalOver(c,limits.maxTotalBytes,additionalBytes)) {
                    String oldest=oldestTerminalValidationId(c,id);
                    if(oldest==null) {
                        state="FAILED";reportJson=null;overallStatus=null;errorCode="ATT-SERVER-VALIDATION-RECORD-CAPACITY";
                        errorMessage="The safe validation report could not fit within the configured record storage limit";
                        additionalBytes=0;
                        break;
                    }
                    try(PreparedStatement delete=c.prepareStatement("DELETE FROM validation_records WHERE validation_id=? AND state NOT IN ('QUEUED','RUNNING')")) {
                        delete.setString(1,oldest);if(delete.executeUpdate()==0)continue;
                    }
                }
                try(PreparedStatement p=c.prepareStatement("UPDATE validation_records SET state=?,phase=NULL,finished_at=?,queue_elapsed_ms=?,execution_elapsed_ms=?,total_elapsed_ms=?,report_json=?,overall_status=?,error_code=?,error_message=?,record_bytes=record_bytes+? WHERE validation_id=? AND state IN ('QUEUED','RUNNING')")) {
            p.setString(1,state);p.setString(2,finishedAt);p.setLong(3,Math.max(0,queueElapsedMs));
            p.setLong(4,Math.max(0,executionElapsedMs));p.setLong(5,Math.max(0,totalElapsedMs));p.setString(6,reportJson);
                    p.setString(7,overallStatus);p.setString(8,errorCode);p.setString(9,bounded(errorMessage==null?"":errorMessage,512));p.setLong(10,additionalBytes);p.setString(11,id);
                    boolean updated=p.executeUpdate()==1;c.commit();return updated;
                }
            } catch(Exception failure){rollbackPreservingFailure(c,failure);throw failure;}
        }
    }

    synchronized Map<String,Object> cancelValidationRecord(String id,String actor,String finishedAt,long queueElapsedMs,
            long executionElapsedMs,long totalElapsedMs) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("UPDATE validation_records SET state='CANCELLED',phase=NULL,finished_at=?,queue_elapsed_ms=?,execution_elapsed_ms=?,total_elapsed_ms=?,error_code='ATT-SERVER-VALIDATION-CANCELLED',error_message='Validation was cancelled by the owner' WHERE validation_id=? AND actor=? AND state IN ('QUEUED','RUNNING')")) {
            p.setString(1,finishedAt);p.setLong(2,Math.max(0,queueElapsedMs));p.setLong(3,Math.max(0,executionElapsedMs));
            p.setLong(4,Math.max(0,totalElapsedMs));p.setString(5,id);p.setString(6,actor);p.executeUpdate();
        }
        return validationRecord(id,actor);
    }

    synchronized void interruptActiveValidationRecords(Instant now) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("UPDATE validation_records SET state='INTERRUPTED',phase=NULL,finished_at=?,error_code='ATT-SERVER-VALIDATION-INTERRUPTED',error_message='Validation was interrupted by Server restart' WHERE state IN ('QUEUED','RUNNING')")) {
            p.setString(1,now.toString());p.executeUpdate();
        }
    }

    synchronized int deleteExpiredValidationRecords(Instant before) throws Exception {
        try(Connection c=connect()) {return deleteExpiredValidationRecords(c,before);}
    }

    private static int deleteExpiredValidationRecords(Connection c,Instant before) throws Exception {
        try(PreparedStatement p=c.prepareStatement("DELETE FROM validation_records WHERE submitted_at<? AND state NOT IN ('QUEUED','RUNNING')")) {
            p.setString(1,before.toString());return p.executeUpdate();
        }
    }

    private static boolean validationRecordCountOver(Connection c,int maxRecords,long maxBytes,long additionalBytes) throws Exception {
        try(Statement s=c.createStatement();ResultSet r=s.executeQuery("SELECT COUNT(*),COALESCE(SUM(record_bytes),0) FROM validation_records")) {
            r.next();return r.getLong(1)>=maxRecords||r.getLong(2)+additionalBytes>maxBytes;
        }
    }

    private static String oldestTerminalValidationId(Connection c) throws Exception {return oldestTerminalValidationId(c,null);}

    private static String oldestTerminalValidationId(Connection c,String excludingId) throws Exception {
        String sql="SELECT validation_id FROM validation_records WHERE state NOT IN ('QUEUED','RUNNING')"+(excludingId==null?"":" AND validation_id<>?")+" ORDER BY submitted_at,validation_id LIMIT 1";
        try(PreparedStatement s=c.prepareStatement(sql)) {
            if(excludingId!=null)s.setString(1,excludingId);
            try(ResultSet r=s.executeQuery()) {
            return r.next()?r.getString(1):null;
            }
        }
    }

    private static boolean validationRecordTotalOver(Connection c,long maxBytes,long additionalBytes) throws Exception {
        try(Statement s=c.createStatement();ResultSet r=s.executeQuery("SELECT COALESCE(SUM(record_bytes),0) FROM validation_records")) {
            r.next();return r.getLong(1)+additionalBytes>maxBytes;
        }
    }

    private static long validationRecordBytes(String planJson,String reportJson) {
        return 512L+(planJson==null?0:planJson.getBytes(StandardCharsets.UTF_8).length)
                +(reportJson==null?0:reportJson.getBytes(StandardCharsets.UTF_8).length);
    }

    @SuppressWarnings("unchecked") private static Map<String,Object> readValidationRecord(ResultSet r) throws Exception {
        Map<String,Object> m=new LinkedHashMap<>();m.put("validationId",r.getString(1));m.put("actor",r.getString(2));
        m.put("all",r.getBoolean(3));m.put("scope",r.getString(4));m.put("packageId",r.getString(5));m.put("target",r.getString(6));
        m.put("environment",r.getString(7));m.put("status",r.getString(8));m.put("phase",r.getString(9));m.put("requestId",r.getString(10));
        m.put("submittedAt",r.getString(11));m.put("startedAt",r.getString(12));m.put("finishedAt",r.getString(13));
        m.put("queueElapsedMs",r.getObject(14));m.put("executionElapsedMs",r.getObject(15));m.put("totalElapsedMs",r.getObject(16));
        m.put("sourceRevision",r.getString(17));String report=r.getString(18);m.put("errorCode",r.getString(19));m.put("error",r.getString(20));
        if(report!=null)m.put("report",(Map<String,Object>)ServerRuntime.JSON.readValue(report,Map.class));
        if(r.getString(21)!=null)m.put("planJson",r.getString(21));m.put("recordBytes",r.getLong(22));return m;
    }

    private static Map<String,Object> readValidationRecordSummary(ResultSet r) throws Exception {
        Map<String,Object> m=new LinkedHashMap<>();m.put("validationId",r.getString(1));m.put("actor",r.getString(2));
        m.put("all",r.getBoolean(3));m.put("scope",r.getString(4));m.put("packageId",r.getString(5));m.put("target",r.getString(6));
        m.put("environment",r.getString(7));m.put("status",r.getString(8));m.put("phase",r.getString(9));m.put("requestId",r.getString(10));
        m.put("submittedAt",r.getString(11));m.put("startedAt",r.getString(12));m.put("finishedAt",r.getString(13));
        m.put("queueElapsedMs",r.getObject(14));m.put("executionElapsedMs",r.getObject(15));m.put("totalElapsedMs",r.getObject(16));
        m.put("sourceRevision",r.getString(17));m.put("errorCode",r.getString(18));m.put("error",r.getString(19));m.put("overallStatus",r.getString(20));return m;
    }
    synchronized void deleteAuthSession(String hash) throws Exception {try(Connection c=connect();PreparedStatement p=c.prepareStatement("DELETE FROM auth_sessions WHERE token_hash=?")){p.setString(1,hash);p.executeUpdate();}}
    synchronized void revokeAuthSessions(String login) throws Exception {try(Connection c=connect();PreparedStatement p=c.prepareStatement("DELETE FROM auth_sessions WHERE login_id=?")){p.setString(1,login);p.executeUpdate();}}
    synchronized List<String> staleJobIds() throws Exception {
        List<String> ids=new ArrayList<>();
        try(Connection c=connect();Statement s=c.createStatement();ResultSet r=s.executeQuery("SELECT job_id FROM jobs WHERE status IN ('QUEUED','PREPARING','RUNNING')")) { while(r.next())ids.add(r.getString(1)); }
        return ids;
    }
    synchronized List<String> expiredJobIds(Instant before) throws Exception {
        List<String> ids=new ArrayList<>();
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT job_id FROM jobs WHERE pinned=FALSE AND worker_quarantined=FALSE AND artifact_recovery=FALSE AND (load_report_publication_pending=FALSE OR command<>'load') AND (retention_state IS NULL OR retention_state='') AND managed_source_cleanup_complete=TRUE AND status IN ('PASS','FAIL','ERROR','INVALID','CANCELLED') AND finished_at IS NOT NULL AND finished_at < ? ORDER BY finished_at LIMIT 500")) {
            p.setString(1,before.toString());try(ResultSet r=p.executeQuery()){while(r.next())ids.add(r.getString(1));}
        }
        return ids;
    }
    synchronized att.server.api.ArtifactArchiveMetrics archiveMetrics(String id) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT archive_metrics_json FROM jobs WHERE job_id=?")) {
            p.setString(1,id);
            try(ResultSet r=p.executeQuery()) {
                if(!r.next())return null;
                String json=r.getString(1);
                return json==null?null:ServerRuntime.JSON.readValue(json,att.server.api.ArtifactArchiveMetrics.class);
            }
        }
    }
    synchronized void archiveMetrics(String id,att.server.api.ArtifactArchiveMetrics metrics) throws Exception {
        String json=ServerRuntime.JSON.writeValueAsString(metrics);
        if(json.length()>8192)throw new IllegalArgumentException("Archive metrics exceed limits");
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("UPDATE jobs SET archive_metrics_json=? WHERE job_id=?")) {
            p.setString(1,json);p.setString(2,id);p.executeUpdate();
        }
    }

    synchronized List<String> artifactRecoveryJobIds(String after,int limit) throws Exception {
        if(limit<1||limit>64)throw new IllegalArgumentException("Invalid recovery batch size");
        List<String> ids=new ArrayList<>();
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT job_id FROM jobs WHERE artifact_recovery=TRUE AND job_id>? AND status IN ('PASS','FAIL','ERROR','INVALID','CANCELLED') AND finished_at IS NOT NULL ORDER BY job_id LIMIT ?")) {
            p.setString(1,after);p.setInt(2,limit);try(ResultSet r=p.executeQuery()){while(r.next())ids.add(r.getString(1));}
        }
        return ids;
    }
    synchronized void artifactRecoveryNeeded(String id,boolean needed) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("UPDATE jobs SET artifact_recovery=? WHERE job_id=?")) {
            p.setBoolean(1,needed);p.setString(2,id);p.executeUpdate();
        }
    }
    synchronized List<String> loadReportRecoveryJobIds(String after,int limit) throws Exception {
        if(limit<1||limit>64)throw new IllegalArgumentException("Invalid LOAD report recovery batch size");
        List<String> ids=new ArrayList<>();
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT job_id FROM jobs WHERE load_report_recovery=TRUE AND command='load' AND job_id>? AND status IN ('PASS','FAIL','ERROR','INVALID','CANCELLED') AND finished_at IS NOT NULL ORDER BY job_id LIMIT ?")) {
            p.setString(1,after);p.setInt(2,limit);try(ResultSet r=p.executeQuery()){while(r.next())ids.add(r.getString(1));}
        }
        return ids;
    }
    synchronized void loadReportRecoveryNeeded(String id,boolean needed) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("UPDATE jobs SET load_report_recovery=?,load_report_publication_pending=CASE WHEN ?=FALSE THEN FALSE ELSE load_report_publication_pending END WHERE job_id=? AND command='load'")) {
            p.setBoolean(1,needed);p.setBoolean(2,needed);p.setString(3,id);p.executeUpdate();
        }
    }
    synchronized void markLoadReportPublicationPending(String id) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("UPDATE jobs SET load_report_recovery=TRUE,load_report_publication_pending=TRUE WHERE job_id=? AND command='load'")) {
            p.setString(1,id);p.executeUpdate();
        }
    }
    synchronized void deferLoadReportPublicationRetry(String id) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("UPDATE jobs SET load_report_recovery=TRUE,load_report_publication_pending=FALSE WHERE job_id=? AND command='load'")) {
            p.setString(1,id);p.executeUpdate();
        }
    }
    synchronized void completeLoadReportPublication(String id,boolean recoveryNeeded) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("UPDATE jobs SET load_report_recovery=?,load_report_publication_pending=FALSE WHERE job_id=? AND command='load'")) {
            p.setBoolean(1,recoveryNeeded);p.setString(2,id);p.executeUpdate();
        }
    }
    synchronized boolean loadReportPublicationPending(String id) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT load_report_publication_pending FROM jobs WHERE job_id=? AND command='load'")) {
            p.setString(1,id);try(ResultSet r=p.executeQuery()){return r.next()&&r.getBoolean(1);}
        }
    }
    synchronized void quarantineWorker(String id) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("UPDATE jobs SET worker_quarantined=TRUE WHERE job_id=?")) {
            p.setString(1,id);if(p.executeUpdate()!=1)throw new IllegalStateException("Job quarantine could not be persisted");
            // Do not depend on the database's delayed-write window before freeing admission.
            try(Statement checkpoint=c.createStatement()){checkpoint.execute("CHECKPOINT SYNC");}
        }
    }
    synchronized boolean workerQuarantined(String id) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT worker_quarantined FROM jobs WHERE job_id=?")) {
            p.setString(1,id);try(ResultSet r=p.executeQuery()){return r.next()&&r.getBoolean(1);}
        }
    }
    synchronized boolean markDeleting(String id, Instant finishedAtOrBefore) throws Exception {
        return markDeleting(id, finishedAtOrBefore, null);
    }
    synchronized boolean markDeleting(String id, Instant finishedAtOrBefore, Long bytes) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("UPDATE jobs SET retention_state='DELETING', retention_bytes=? WHERE job_id=? AND pinned=FALSE AND worker_quarantined=FALSE AND artifact_recovery=FALSE AND (load_report_publication_pending=FALSE OR command<>'load') AND status IN ('PASS','FAIL','ERROR','INVALID','CANCELLED') AND finished_at IS NOT NULL AND finished_at<=? AND managed_source_cleanup_complete=TRUE AND (retention_state IS NULL OR retention_state='')")) {
            if(bytes==null||bytes<0)p.setNull(1,java.sql.Types.BIGINT);else p.setLong(1,bytes);
            p.setString(2,id);p.setString(3,finishedAtOrBefore.toString());return p.executeUpdate()==1;
        }
    }
    synchronized boolean setPinned(String id,boolean pinned,String actor) throws Exception {return setPinned(id,pinned,actor,null);}
    synchronized boolean setPinned(String id,boolean pinned,String actor,String reason) throws Exception {
        return !"NOT_ELIGIBLE".equals(setPinnedOutcome(id,pinned,actor,reason));
    }
    synchronized String setPinnedOutcome(String id,boolean pinned,String actor,String reason) throws Exception {
        try(Connection c=connect()) {
            c.setAutoCommit(false);
            try {
                boolean previous;
                try(PreparedStatement p=c.prepareStatement("SELECT pinned FROM jobs WHERE job_id=? AND command IN ('run','debug','load') AND status IN ('PASS','FAIL','ERROR','INVALID','CANCELLED') AND (retention_state IS NULL OR retention_state='') FOR UPDATE")) {
                    p.setString(1,id);try(ResultSet r=p.executeQuery()){if(!r.next())return "NOT_ELIGIBLE";previous=r.getBoolean(1);}
                }
                try(PreparedStatement p=c.prepareStatement("UPDATE jobs SET pinned=?,pinned_at=?,pinned_by=?,pin_reason=? WHERE job_id=? AND command IN ('run','debug','load') AND status IN ('PASS','FAIL','ERROR','INVALID','CANCELLED') AND (retention_state IS NULL OR retention_state='')")) {
                    p.setBoolean(1,pinned);p.setString(2,pinned?Instant.now().toString():null);p.setString(3,pinned?bounded(actor,256):null);p.setString(4,pinned?reason:null);p.setString(5,id);if(p.executeUpdate()!=1){c.rollback();return "NOT_ELIGIBLE";}
                }
                try(PreparedStatement p=c.prepareStatement("INSERT INTO audit(principal,action,job_id,created_at,outcome,detail) VALUES(?,?,?,?,?,?)")) {
                    p.setString(1,bounded(actor,256));p.setString(2,"JOB_PIN");p.setString(3,id);p.setString(4,Instant.now().toString());p.setString(5,previous+"->"+pinned);p.setString(6,pinned?reason:null);p.executeUpdate();
                }
                c.commit();return previous==pinned?"ALREADY_IN_STATE":pinned?"PINNED":"UNPINNED";
            } catch(Exception error){rollbackPreservingFailure(c,error);throw error;}
        }
    }
    synchronized boolean markManualDeleting(String id,String actor) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("UPDATE jobs SET retention_state='DELETING',retention_actor=? WHERE job_id=? AND pinned=FALSE AND worker_quarantined=FALSE AND artifact_recovery=FALSE AND (load_report_publication_pending=FALSE OR command<>'load') AND status IN ('PASS','FAIL','ERROR','INVALID','CANCELLED') AND finished_at IS NOT NULL AND managed_source_cleanup_complete=TRUE AND (retention_state IS NULL OR retention_state='')")) {
            p.setString(1,bounded(actor,256));p.setString(2,id);return p.executeUpdate()==1;
        }
    }
    /** Durable reversible intent; the claim and pin transitions share the same row lock. */
    synchronized String setDeletionRequested(String id,boolean requested,String actor,long now) throws Exception {
        try(Connection c=connect()) {
            c.setAutoCommit(false);
            try {
                String outcome;
                try(PreparedStatement p=c.prepareStatement("SELECT retention_state,pinned,worker_quarantined,artifact_recovery,load_report_publication_pending,status,finished_at FROM jobs WHERE job_id=? FOR UPDATE")) {
                    p.setString(1,id);
                    try(ResultSet r=p.executeQuery()) {
                        if(!r.next())outcome="ALREADY_UNAVAILABLE";
                        else if("DELETING".equals(r.getString(1)))outcome="ALREADY_CLAIMED";
                        else if(requested=="DELETE_REQUESTED".equals(r.getString(1)))outcome="ALREADY_IN_STATE";
                        else if(requested&&r.getBoolean(2))outcome="PINNED_UNPIN_FIRST";
                        else if(requested&&(!List.of("PASS","FAIL","ERROR","INVALID","CANCELLED").contains(r.getString(6))||r.getString(7)==null))outcome="NOT_TERMINAL";
                        else if(requested&&(r.getBoolean(3)||r.getBoolean(4)||r.getBoolean(5)))outcome="NOT_ELIGIBLE";
                        else {
                            try(PreparedStatement update=c.prepareStatement("UPDATE jobs SET retention_state=?,retention_actor=?,delete_requested_at=? WHERE job_id=?")) {
                                update.setString(1,requested?"DELETE_REQUESTED":null);update.setString(2,requested?bounded(actor,256):null);
                                if(requested)update.setLong(3,now);else update.setNull(3,java.sql.Types.BIGINT);
                                update.setString(4,id);update.executeUpdate();
                            }
                            outcome=requested?"MARKED":"UNMARKED";
                        }
                    }
                }
                try(PreparedStatement audit=c.prepareStatement("INSERT INTO audit(principal,action,job_id,created_at,outcome) VALUES(?,?,?,?,?)")) {
                    audit.setString(1,bounded(actor,256));audit.setString(2,requested?"JOB_DELETE_MARK":"JOB_DELETE_UNMARK");
                    audit.setString(3,id);audit.setString(4,Instant.ofEpochMilli(now).toString());audit.setString(5,outcome);audit.executeUpdate();
                }
                c.commit();return outcome;
            } catch(Exception failed){rollbackPreservingFailure(c,failed);throw failed;}
        }
    }
    synchronized List<String> requestedDeletionIds(long before) throws Exception {
        List<String> ids=new ArrayList<>();
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT job_id FROM jobs WHERE retention_state='DELETE_REQUESTED' AND managed_source_cleanup_complete=TRUE AND delete_requested_at<=? ORDER BY delete_requested_at,job_id LIMIT 100")) {
            p.setLong(1,before);try(ResultSet r=p.executeQuery()){while(r.next())ids.add(r.getString(1));}
        }return ids;
    }
    synchronized boolean claimRequestedDeletion(String id,long before) throws Exception {
        try(Connection c=connect()) {
            c.setAutoCommit(false);
            try {
                try(PreparedStatement p=c.prepareStatement("UPDATE jobs SET retention_state='DELETING' WHERE job_id=? AND retention_state='DELETE_REQUESTED' AND delete_requested_at<=? AND pinned=FALSE AND worker_quarantined=FALSE AND artifact_recovery=FALSE AND (load_report_publication_pending=FALSE OR command<>'load') AND status IN ('PASS','FAIL','ERROR','INVALID','CANCELLED') AND finished_at IS NOT NULL AND managed_source_cleanup_complete=TRUE")) {
                    p.setString(1,id);p.setLong(2,before);if(p.executeUpdate()!=1){c.rollback();return false;}
                }
                try(PreparedStatement p=c.prepareStatement("INSERT INTO audit(principal,action,job_id,created_at,outcome) SELECT COALESCE(retention_actor,'system:job-retention'),'JOB_DELETE_CLAIM',job_id,?,'CLAIMED' FROM jobs WHERE job_id=?")) {
                    p.setString(1,Instant.now().toString());p.setString(2,id);p.executeUpdate();
                }
                c.commit();return true;
            } catch(Exception failed){rollbackPreservingFailure(c,failed);throw failed;}
        }
    }

    synchronized String deletionActor(String id) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT retention_actor FROM jobs WHERE job_id=?")) {
            p.setString(1,id);try(ResultSet r=p.executeQuery()){return r.next()?r.getString(1):null;}
        }
    }

    synchronized Long retentionBytes(String id) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT retention_bytes FROM jobs WHERE job_id=?")) {
            p.setString(1,id);try(ResultSet r=p.executeQuery()){if(!r.next()||r.getObject(1)==null)return null;return r.getLong(1);}
        }
    }
    /** Records one DELETED storage-eviction audit for a Job. A repeated call after a crash does not insert another row. */
    synchronized void auditStorageEviction(String jobId, String outcome) throws Exception {
        if(jobId==null||outcome==null||!outcome.startsWith("DELETED"))throw new IllegalArgumentException("Storage eviction audit is incomplete");
        try(Connection c=connect();PreparedStatement existing=c.prepareStatement("SELECT 1 FROM audit WHERE action='JOB_STORAGE_EVICT' AND job_id=? AND outcome LIKE 'DELETED%'")) {
            existing.setString(1,jobId);try(ResultSet r=existing.executeQuery()){if(r.next())return;}
        }
        audit("system:job-retention","JOB_STORAGE_EVICT",jobId,null,outcome);
    }
    synchronized List<String> deletingJobIds() throws Exception {
        List<String> ids=new ArrayList<>();
        try(Connection c=connect();Statement s=c.createStatement();ResultSet r=s.executeQuery("SELECT job_id FROM jobs WHERE retention_state='DELETING' AND managed_source_cleanup_complete=TRUE ORDER BY job_id LIMIT 200")) {
            while(r.next()) ids.add(r.getString(1));
        }
        return ids;
    }
    static final int STORAGE_CANDIDATE_PAGE = 200;
    /** Tests lower this with {@code ServerRuntime.storageCandidateBatchLimit} to reach the sweep budget. */
    int storageCandidatePage = STORAGE_CANDIDATE_PAGE;
    synchronized List<Map<String,Object>> storageCandidates() throws Exception { return storageCandidates(null, null); }
    synchronized List<Map<String,Object>> storageCandidates(String afterFinishedAt, String afterJobId) throws Exception {
        List<Map<String,Object>> rows=new ArrayList<>();
        boolean page=afterFinishedAt!=null&&afterJobId!=null;
        String sql="SELECT job_id,finished_at,command,status,artifact_recovery,worker_quarantined,pinned FROM jobs WHERE status IN ('PASS','FAIL','ERROR','INVALID','CANCELLED') AND finished_at IS NOT NULL AND (retention_state IS NULL OR retention_state='') AND worker_quarantined=FALSE AND artifact_recovery=FALSE AND managed_source_cleanup_complete=TRUE AND (load_report_publication_pending=FALSE OR command<>'load')"
                +(page?" AND (finished_at>? OR (finished_at=? AND job_id>?))":"")
                +" ORDER BY finished_at ASC, job_id ASC LIMIT "+storageCandidatePage;
        try(Connection c=connect();PreparedStatement p=c.prepareStatement(sql)) {
            if(page){p.setString(1,afterFinishedAt);p.setString(2,afterFinishedAt);p.setString(3,afterJobId);}
            try(ResultSet r=p.executeQuery()) {
                while(r.next()) {
                    Map<String,Object> row=new LinkedHashMap<>();
                    row.put("jobId",r.getString(1));row.put("finishedAt",r.getString(2));row.put("command",r.getString(3));row.put("status",r.getString(4));
                    row.put("pinned",r.getBoolean(7));row.put("artifactRecovery",r.getBoolean(5));row.put("quarantined",r.getBoolean(6));
                    rows.add(row);
                }
            }
        }
        return rows;
    }
    synchronized boolean managedSourceCleanupComplete(String jobId) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement(
                "SELECT managed_source_cleanup_complete FROM jobs WHERE job_id=?")) {
            p.setString(1,jobId);try(ResultSet r=p.executeQuery()){return r.next()&&r.getBoolean(1);}
        }
    }
    synchronized List<String> managedSourceCleanupPendingIds() throws Exception {
        List<String> ids=new ArrayList<>();
        try(Connection c=connect();Statement s=c.createStatement();ResultSet r=s.executeQuery(
                "SELECT job_id FROM jobs WHERE managed_source_cleanup_complete=FALSE AND managed_source_released=TRUE "
                        +"ORDER BY managed_source_released_at,job_id")) {
            while(r.next())ids.add(r.getString(1));
        }
        return ids;
    }
    /** Marks cleanup complete only after the source store confirms file removal and H2 still has the exact receipt. */
    synchronized boolean markManagedSourceCleanupComplete(String jobId,TerminalReleaseReceipt expected) throws Exception {
        if(jobId==null||expected==null||!jobId.equals(expected.binding().jobId())
                ||sourceOwnership(jobId).state()!=JobSourceSnapshotOwnership.LookupState.RELEASED
                ||!expected.equals(terminalRunReleaseReceipt(jobId)))return false;
        try(Connection c=connect();PreparedStatement p=c.prepareStatement(
                "UPDATE jobs SET managed_source_cleanup_complete=TRUE WHERE job_id=? AND managed_source_released=TRUE "
                        +"AND managed_source_cleanup_complete=FALSE")) {
            p.setString(1,jobId);
            if(p.executeUpdate()==1)return true;
        }
        try(Connection c=connect();PreparedStatement p=c.prepareStatement(
                "SELECT managed_source_cleanup_complete FROM jobs WHERE job_id=?")) {
            p.setString(1,jobId);try(ResultSet r=p.executeQuery()){return r.next()&&r.getBoolean(1);}
        }
    }

    synchronized boolean jobRowExists(String id) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT 1 FROM jobs WHERE job_id=?")) {
            p.setString(1,id);try(ResultSet r=p.executeQuery()){return r.next();}
        }
    }
    synchronized List<String> jobIds(int limit) throws Exception {
        List<String> ids=new ArrayList<>();
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT job_id FROM jobs ORDER BY job_id LIMIT ?")) {
            p.setInt(1,limit);try(ResultSet r=p.executeQuery()){while(r.next())ids.add(r.getString(1));}
        }
        return ids;
    }
    synchronized void deleteJob(String id) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("DELETE FROM jobs WHERE job_id=? AND managed_source_cleanup_complete=TRUE")) {
            p.setString(1,id);
            if(p.executeUpdate()==0&&jobRowExists(id))
                throw new IllegalStateException("Managed-source cleanup is incomplete; Job history is retained");
        }
    }
    synchronized void deleteJobWithAudit(String id,String principal,String action,String outcome) throws Exception {
        try(Connection c=connect()){c.setAutoCommit(false);try{
            try(PreparedStatement p=c.prepareStatement("DELETE FROM jobs WHERE job_id=? AND managed_source_cleanup_complete=TRUE")){p.setString(1,id);if(p.executeUpdate()!=1)throw new IllegalStateException("Job row is unavailable or managed-source cleanup is incomplete");}
            boolean alreadyAudited=false;
            if("JOB_STORAGE_EVICT".equals(action)&&outcome.startsWith("DELETED"))try(PreparedStatement p=c.prepareStatement("SELECT 1 FROM audit WHERE action='JOB_STORAGE_EVICT' AND job_id=? AND outcome LIKE 'DELETED%'")){
                p.setString(1,id);try(ResultSet r=p.executeQuery()){alreadyAudited=r.next();}
            }
            if(!alreadyAudited)try(PreparedStatement p=c.prepareStatement("INSERT INTO audit(principal,action,job_id,created_at,outcome) VALUES(?,?,?,?,?)")){p.setString(1,bounded(principal,256));p.setString(2,action);p.setString(3,id);p.setString(4,Instant.now().toString());p.setString(5,outcome);p.executeUpdate();}
            c.commit();
        }catch(Exception failure){rollbackPreservingFailure(c,failure);throw failure;}}
    }
    synchronized List<java.util.Map<String,Object>> staleWorkers() throws Exception {
        List<java.util.Map<String,Object>> rows=new ArrayList<>();
        try(Connection c=connect();Statement s=c.createStatement();ResultSet r=s.executeQuery("SELECT job_id,worker_pid,worker_start_time FROM jobs WHERE status IN ('QUEUED','PREPARING','RUNNING') AND worker_pid IS NOT NULL")) {while(r.next()){var m=new java.util.LinkedHashMap<String,Object>();m.put("jobId",r.getString(1));m.put("pid",r.getLong(2));m.put("start",r.getString(3));rows.add(m);}}
        return rows;
    }
    synchronized void rememberWorkerProcesses(String id, List<WorkerProcessFence.ProcessIdentity> identities) throws Exception {
        try(Connection c=connect()) {
            c.setAutoCommit(false);
            try(PreparedStatement p=c.prepareStatement("MERGE INTO job_worker_processes(job_id,process_pid,process_start_time) KEY(job_id,process_pid) VALUES(?,?,?)")) {
                for(var identity:identities) {
                    p.setString(1,id);p.setLong(2,identity.pid());p.setString(3,text(identity.start()));p.addBatch();
                }
                p.executeBatch();c.commit();
            } catch(Exception failure){rollbackPreservingFailure(c,failure);throw failure;}
        }
    }

    /** Called under the managed store lock after the OWNED tree and admission proof agree.
     * Preserve the original summary for history. RELEASED can never become a legacy dispatch.
     * The reason/status/exit recorded here are re-validated by every receipt read.
     */
    synchronized boolean releaseTerminalRunSource(Job job, String summary,
                                                  TerminalReleaseEvidence evidence) throws Exception {
        if (job==null || evidence==null || !job.terminal()
                || !evidence.status().equals(job.status)
                || !java.util.Objects.equals(evidence.exitCode(),job.exitCode)
                || !java.util.Objects.equals(evidence.workerPid(),job.workerPid)
                || !java.util.Objects.equals(evidence.workerStartTime(),job.workerStartTime)
                || !validTerminalEvidence(evidence.reason(),job.status,job.exitCode,
                        job.resultJson!=null,job.workerPid,job.workerStartTime))
            return false;
        if (evidence.reason()==TerminalReleaseReason.WORKER_RESULT && !job.resultReceived)
            return false;
        if (evidence.workerPid()!=null) {
            WorkerProcessFence fence = job.processFence;
            if (fence==null || !fence.confirmedStopped(job.workerPid,job.workerStartTime))
                return false;
        } else if (job.process!=null || job.processFence!=null
                || evidence.reason()==TerminalReleaseReason.NEVER_DISPATCHED
                && job.workerSpawnStartedNanos!=0) {
            // Never-dispatched evidence is only sound when no Worker was ever spawned
            // in this process; durable pid absence alone never proves it at restart.
            return false;
        }
        if (workerMayBeAlive(job.id)
                || sourceOwnership(job.id).state() != JobSourceSnapshotOwnership.LookupState.BOUND)
            return false;
        return writeTerminalRelease(job.id, summary, evidence);
    }

    /**
     * Startup initiation from durable evidence alone, for a terminal BOUND Job whose
     * release receipt was never written (crash before release, interrupted stale Job).
     * Only dispatched evidence qualifies: a persisted worker identity plus current
     * quiescence. Never-dispatched release is never inferred from pid absence here.
     */
    synchronized boolean releaseTerminalRunSourceFromRow(String jobId, String summary) throws Exception {
        try (Connection c=connect(); PreparedStatement p=c.prepareStatement(
                "SELECT command,status,finished_at,exit_code,result_json,worker_pid,worker_start_time,worker_quarantined,artifact_recovery FROM jobs WHERE job_id=?")) {
            p.setString(1,jobId);
            try (ResultSet r=p.executeQuery()) {
                if (!r.next() || !"run".equals(r.getString(1)) || r.getString(3)==null
                        || r.getBoolean(8) || r.getBoolean(9)) return false;
                String status=r.getString(2);
                int exitValue=r.getInt(4); Integer exitCode=r.wasNull()?null:exitValue;
                long pidValue=r.getLong(6); Long workerPid=r.wasNull()?null:pidValue;
                Instant workerStartTime=null;
                if (r.getString(7)!=null) {
                    try { workerStartTime=Instant.parse(r.getString(7)); }
                    catch (RuntimeException invalid) { return false; }
                }
                TerminalReleaseReason reason = ("PASS".equals(status) || "FAIL".equals(status)
                        || "INVALID".equals(status))
                        ? TerminalReleaseReason.WORKER_RESULT
                        : TerminalReleaseReason.WORKER_TERMINATED;
                var evidence=new TerminalReleaseEvidence(reason,status,exitCode,workerPid,workerStartTime);
                if (!validTerminalEvidence(reason,status,exitCode,r.getString(5)!=null,
                        workerPid,workerStartTime)) return false;
                if (workerMayBeAlive(jobId)
                        || sourceOwnership(jobId).state() != JobSourceSnapshotOwnership.LookupState.BOUND)
                    return false;
                return writeTerminalRelease(jobId, summary, evidence);
            }
        }
    }

    private boolean writeTerminalRelease(String jobId, String summary,
                                         TerminalReleaseEvidence evidence) throws Exception {
        StringBuilder sql = new StringBuilder(
                "UPDATE jobs SET managed_source_released=TRUE,managed_source_release_reason=?,"
                + "managed_source_release_status=?,managed_source_release_exit_code=?,"
                + "managed_source_released_at=? WHERE job_id=? AND request_summary=?"
                + " AND command='run' AND status=? AND finished_at IS NOT NULL"
                + " AND worker_quarantined=FALSE AND artifact_recovery=FALSE"
                + " AND managed_source_released=FALSE"
                + " AND (retention_state IS NULL OR retention_state='')");
        if (evidence.exitCode()==null) sql.append(" AND exit_code IS NULL");
        else sql.append(" AND exit_code=?");
        if (evidence.reason()==TerminalReleaseReason.WORKER_RESULT)
            sql.append(" AND result_json IS NOT NULL");
        if (evidence.workerPid()==null)
            sql.append(" AND worker_pid IS NULL AND worker_start_time IS NULL"
                    + " AND NOT EXISTS (SELECT 1 FROM job_worker_processes WHERE job_id=?)");
        else sql.append(" AND worker_pid=? AND worker_start_time=?");
        try (Connection c=connect(); PreparedStatement p=c.prepareStatement(sql.toString())) {
            int i=1;
            p.setString(i++,evidence.reason().name());
            p.setString(i++,evidence.status());
            if (evidence.exitCode()==null) p.setNull(i++,java.sql.Types.INTEGER);
            else p.setInt(i++,evidence.exitCode());
            p.setString(i++,Instant.now().toString());
            p.setString(i++,jobId);
            p.setString(i++,summary);
            p.setString(i++,evidence.status());
            if (evidence.exitCode()!=null) p.setInt(i++,evidence.exitCode());
            if (evidence.workerPid()==null) p.setString(i++,jobId);
            else { p.setLong(i++,evidence.workerPid()); p.setString(i++,text(evidence.workerStartTime())); }
            if (p.executeUpdate()!=1) return false;
            try (Statement checkpoint=c.createStatement()) { checkpoint.execute("CHECKPOINT SYNC"); }
            return sourceOwnership(jobId).state()==JobSourceSnapshotOwnership.LookupState.RELEASED;
        }
    }

    synchronized boolean releaseSuccessfulRunSource(Job job, String summary) throws Exception {
        if (job==null || !"PASS".equals(job.status)) return false;
        return releaseTerminalRunSource(job, summary, new TerminalReleaseEvidence(
                TerminalReleaseReason.WORKER_RESULT, job.status, job.exitCode,
                job.workerPid, job.workerStartTime));
    }

    /** Terminal delivery/parent exit do not prove observed descendants have exited. */
    synchronized boolean workerMayBeAlive(String id) throws Exception {
        if(workerQuarantined(id))return true;
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT worker_pid,worker_start_time FROM jobs WHERE job_id=? UNION ALL SELECT process_pid,process_start_time FROM job_worker_processes WHERE job_id=?")) {
            p.setString(1,id);p.setString(2,id);
            try(ResultSet r=p.executeQuery()) {
                while(r.next()) {
                    if(r.getObject(1)==null)continue;
                    java.util.Optional<ProcessHandle> process=ProcessHandle.of(r.getLong(1));
                    if(process.isEmpty()||!process.get().isAlive())continue;
                    String expected=r.getString(2);
                    java.util.Optional<Instant> actual=process.get().info().startInstant();
                    // Unknown process identity cannot prove the old writer has stopped.
                    if(expected==null||actual.isEmpty()||expected.equals(actual.get().toString()))return true;
                }
                return false;
            }
        }
    }
    synchronized void interruptStale(String id) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("UPDATE jobs SET status='ERROR',finished_at=?,diagnostic_json=? WHERE job_id=? AND status IN ('QUEUED','PREPARING','RUNNING')")) {
            p.setString(1,Instant.now().toString());p.setString(2,"{\"code\":\"ATT-SERVER-INTERRUPTED\",\"summary\":\"Job was interrupted by Server restart and was not rerun\"}");p.setString(3,id);p.executeUpdate();
        }
    }
    // Status-count polling owns its connection and result data; do not serialize it on the JobStore writer monitor.
    long count(String status) throws Exception { try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT COUNT(*) FROM jobs WHERE status=?")){p.setString(1,status);try(ResultSet r=p.executeQuery()){r.next();return r.getLong(1);}} }
    long activeLoadCount() throws Exception { try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT COUNT(*) FROM jobs WHERE command='load' AND status IN ('QUEUED','PREPARING','RUNNING')")){try(ResultSet r=p.executeQuery()){r.next();return r.getLong(1);}} }
    synchronized List<java.util.Map<String,Object>> list(int limit) throws Exception {
        return list(limit,null);
    }
    synchronized List<java.util.Map<String,Object>> list(int limit,String principalSearch) throws Exception {
        return list(limit,principalSearch,false);
    }
    synchronized List<java.util.Map<String,Object>> list(int limit,String principalSearch,boolean pinnedOnly) throws Exception {
        List<java.util.Map<String,Object>> out=new ArrayList<>();
        String filter=principalSearch==null||principalSearch.isEmpty()?null:principalSearch;
        String sql="SELECT job_id,command,package_id,principal,status,created_at,started_at,finished_at,exit_code,result_json,diagnostic_json,pinned,pinned_at,pinned_by,pin_reason FROM jobs WHERE (retention_state IS NULL OR retention_state<>'DELETING') "+(pinnedOnly?"AND pinned=TRUE ":"")+(filter==null?"":"AND LOCATE(LOWER(?),LOWER(principal))>0 ")+"ORDER BY created_at DESC LIMIT ?";
        try(Connection c=connect();PreparedStatement p=c.prepareStatement(sql)) {
            int index=1;if(filter!=null)p.setString(index++,filter);p.setInt(index,limit);try(ResultSet r=p.executeQuery()){while(r.next()){var m=new java.util.LinkedHashMap<String,Object>();m.put("jobId",r.getString(1));m.put("command",r.getString(2));m.put("executionType",Job.executionType(r.getString(2)));m.put("packageId",r.getString(3));m.put("principal",r.getString(4));m.put("status",r.getString(5));m.put("createdAt",r.getString(6));m.put("startedAt",r.getString(7));m.put("finishedAt",r.getString(8));m.put("exitCode",r.getObject(9));m.put("pinned",r.getBoolean(12));m.put("pinnedAt",r.getString(13));m.put("pinnedBy",r.getString(14));m.put("pinReason",r.getString(15));out.add(m);}}
        } return out;
    }
    /** Completed owner/package RUN candidates ordered by completion, independent of unrelated recent Jobs. */
    synchronized List<java.util.Map<String,Object>> completedOwnedPackageRuns(String principal,String packageId) throws Exception {
        List<java.util.Map<String,Object>> out=new ArrayList<>();
        String sql="SELECT job_id,command,package_id,principal,status,finished_at FROM jobs WHERE principal=? AND package_id=? "
                +"AND command='run' AND status IN ('PASS','FAIL','ERROR','INVALID') AND finished_at IS NOT NULL "
                +"AND (retention_state IS NULL OR retention_state<>'DELETING') ORDER BY finished_at DESC,job_id DESC";
        try(Connection c=connect();PreparedStatement p=c.prepareStatement(sql)) {
            p.setString(1,bounded(principal,256));p.setString(2,bounded(packageId,64));
            try(ResultSet r=p.executeQuery()) {
                while(r.next()) {
                    Map<String,Object> row=new LinkedHashMap<>();row.put("jobId",r.getString(1));row.put("command",r.getString(2));
                    row.put("packageId",r.getString(3));row.put("principal",r.getString(4));row.put("status",r.getString(5));
                    row.put("finishedAt",r.getString(6));out.add(row);
                }
            }
        }
        // Instant.toString() may omit zero fractional digits, so order parsed instants rather than relying on
        // lexicographic timestamp order. Job ID provides a stable tie-breaker for equal completion instants.
        out.sort(java.util.Comparator.<Map<String,Object>,Instant>comparing(
                row->Instant.parse(String.valueOf(row.get("finishedAt"))),java.util.Comparator.reverseOrder())
                .thenComparing(row->String.valueOf(row.get("jobId")),java.util.Comparator.reverseOrder()));
        return out;
    }
    // Job reads own their connection and result data; allow API polling alongside writes.
    java.util.Map<String,Object> get(String id) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT job_id,command,package_id,principal,status,created_at,started_at,finished_at,worker_pid,exit_code,result_json,diagnostic_json,att_version,performance_json,retention_state,pinned,pinned_at,pinned_by,pin_reason,request_summary,target_identity,load_progress_json,originating_schedule_id,submission_source,schedule_owner,execution_principal,submitted_by,triggered_by FROM jobs WHERE job_id=?")) {
            p.setString(1,id);try(ResultSet r=p.executeQuery()){if(!r.next()||"DELETING".equals(r.getString(15)))return null;var m=new java.util.LinkedHashMap<String,Object>();m.put("jobId",r.getString(1));m.put("command",r.getString(2));m.put("executionType",Job.executionType(r.getString(2)));m.put("packageId",r.getString(3));m.put("principal",r.getString(4));m.put("status",r.getString(5));m.put("createdAt",r.getString(6));m.put("startedAt",r.getString(7));m.put("finishedAt",r.getString(8));m.put("workerPid",r.getObject(9));m.put("exitCode",r.getObject(10));m.put("resultJson",r.getString(11));m.put("diagnosticJson",r.getString(12));m.put("attVersion",r.getString(13));m.put("performanceJson",r.getString(14));m.put("pinned",r.getBoolean(16));m.put("pinnedAt",r.getString(17));m.put("pinnedBy",r.getString(18));m.put("pinReason",r.getString(19));m.put("deletionState",r.getString(15));
                m.put("originatingScheduleId",r.getString(23));m.put("scheduleId",r.getString(23));m.put("submissionSource",r.getString(24)==null?"manual":r.getString(24));m.put("scheduleOwner",r.getString(25));m.put("executionPrincipal",r.getString(26));m.put("submittedBy",r.getString(27));m.put("triggeredBy",r.getString(28));
                String summary=r.getString(20);if(summary!=null)try{Map<?,?> details=ServerRuntime.JSON.readValue(summary,Map.class);for(String key:List.of("environment","configuration","sourceProvenance"))if(details.get(key)!=null)m.put(key,details.get(key));}catch(Exception ignored){}
                String identity=r.getString(21);if(identity!=null)try{m.put("targetIdentity",ServerRuntime.JSON.readValue(identity,Map.class));}catch(Exception ignored){}
                String progress=r.getString(22);if(progress!=null)try{Map<?,?> state=ServerRuntime.JSON.readValue(progress,Map.class);for(String key:List.of("latest","recent","trend","checkpoints"))if(state.get(key)!=null)m.put(switch(key){case "latest"->"loadProgress";case "recent"->"loadProgressHistory";case "trend"->"loadProgressTrend";default->"loadCheckpointHistory";},state.get(key));}catch(Exception ignored){}
                return m;}}
    }
    /**
     * Private ownership recovery read. A null result means the Job row is confirmed absent.
     * A present row returns the stored summary and execution spec even when public projections
     * hide private source-ownership metadata.
     */
    synchronized SourceOwnershipRow sourceOwnershipRow(String jobId) throws Exception {
        try(Connection c=connect();PreparedStatement p=c.prepareStatement(
                "SELECT request_summary,execution_spec,package_id,principal,command,environment FROM jobs WHERE job_id=?")) {
            p.setString(1,jobId);
            try(ResultSet r=p.executeQuery()) {
                if(!r.next()) return null;
                return new SourceOwnershipRow(r.getString(1), r.getString(2), r.getString(3),
                        r.getString(4), r.getString(5), r.getString(6));
            }
        }
    }
    record SourceOwnershipRow(String requestSummary, String executionSpec, String packageId,
                              String principal, String command, String environment) { }
    private Connection connect() throws Exception{if(closed)throw new IllegalStateException("Job store is closed");return DriverManager.getConnection(url,"sa","");}
    private static String text(Instant value){return value==null?null:value.toString();}
    private static String bounded(String s,int max){return s.length()<=max?s:s.substring(0,max);}
    @Override public void close() {
        synchronized(DRIVER_LIFECYCLE) {
            if(closed)return;closed=true;
            if(databaseAnchor!=null)try {databaseAnchor.close();}
                catch(java.sql.SQLException failed){java.util.logging.Logger.getLogger(JobStore.class.getName()).log(java.util.logging.Level.WARNING,"Unable to close ATT-owned database connection",failed);}
            if(--openStores!=0)return;
            // A parent/container-owned driver belongs to the container, never to this WAR.
            ClassLoader owner=JobStore.class.getClassLoader();
            java.util.Enumeration<java.sql.Driver> drivers=DriverManager.getDrivers();
            while(drivers.hasMoreElements()) {
                java.sql.Driver driver=drivers.nextElement();
                if(driver.getClass().getClassLoader()==owner&&driver.getClass().getName().equals("org.h2.Driver"))
                    try {DriverManager.deregisterDriver(driver);}
                    catch(java.sql.SQLException failed){java.util.logging.Logger.getLogger(JobStore.class.getName()).log(java.util.logging.Level.WARNING,"Unable to unregister ATT-owned H2 driver",failed);}
            }
        }
    }
}
