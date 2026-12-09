package att.server;

import att.server.api.ConfigurationInspection;
import att.server.api.DebugDraft;
import att.server.api.DebugForm;
import att.server.api.LoadDraft;
import att.server.api.LoadPolicyForm;
import att.server.api.QuickLoadForm;
import att.server.api.ResourceInspection;
import att.server.api.ServerApi;
import att.server.api.source.SourceManagementContracts.ImpactAcknowledgement;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Principal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

@WebServlet(urlPatterns="/api/v1/*",asyncSupported=true)
public final class ApiServlet extends HttpServlet {
    private ServerRuntime runtime;
    @Override public void init() throws ServletException {Object r=getServletContext().getAttribute(ServerBootstrap.RUNTIME);if(!(r instanceof ServerRuntime))throw new ServletException("ATT Server runtime did not initialize");runtime=(ServerRuntime)r;}
    @Override protected void service(HttpServletRequest req,HttpServletResponse res) throws ServletException,IOException {
        long requestStarted=System.nanoTime();
        long inspectionStarted=System.nanoTime();
        boolean inspection=resourcePath(path(req))||configurationPath(path(req))||path(req).matches("/packages/[^/]+/load-catalog(?:/(?:source|validate|detail))?")
                ||path(req).matches("/packages/[^/]+/sut-metrics/(?:catalog|resource)");
        try { serviceRequest(req,res); }
        finally {
            runtime.recordApiRequest(res.getStatus(),System.nanoTime()-requestStarted);
            if(inspection)runtime.inspectionMetrics.record(att.metrics.InspectionMetrics.Stage.HTTP,System.nanoTime()-inspectionStarted);
        }
    }
    private void serviceRequest(HttpServletRequest req,HttpServletResponse res) throws ServletException,IOException {
        if(path(req).startsWith("/auth/")){super.service(req,res);return;}
        if("PATCH".equalsIgnoreCase(req.getMethod())){
            if(savedLoadScenarioPath(path(req)))savedLoadScenarioAction(req,res,path(req),requestId(req,res),principal(req));
            else schedulePatch(req,res);
            return;
        }
        super.service(req,res);
    }
    @Override protected void doGet(HttpServletRequest req,HttpServletResponse res) throws IOException {
        String path=path(req);String requestId=requestId(req,res);
        if(path.equals("/sut-metrics/sources")||path.equals("/sut-metrics/profiles")
                ||path.equals("/sut-metrics/metric-sources")||path.equals("/sut-metrics/groups")
                ||path.matches("/packages/[^/]+/sut-metrics/(?:catalog|resource|drafts(?:/.*)?)")
                ||path.matches("/jobs/[^/]+/sut-metrics(?:/.*)?")
                ||path.matches("/jobs/[^/]+/load-report/v2/.*"))
            res.setHeader("Cache-Control","private, no-store");
        if("/configuration/authoring-source".equals(path)||path.matches("/packages/[^/]+/authoring-source")) {
            res.setHeader("Cache-Control","private, no-store");res.setHeader("X-Content-Type-Options","nosniff");
        }
        try {
            if(path.startsWith("/auth/")){authGet(req,res,path,requestId);return;}
            if("/health".equals(path)){json(res,200,Map.of("status","UP","version",ServerBuildInfo.PRODUCT,"apiVersion",ServerApi.VERSION,"requestId",requestId));return;}
            if("/version".equals(path)){Map<String,Object> version=new LinkedHashMap<>();version.put("version",ServerBuildInfo.PRODUCT);version.put("apiVersion",ServerApi.VERSION);version.put("validationApiVersion",ServerApi.VALIDATION_REPORT_VERSION);if(runtime.config.validationRecords.enabled&&runtime.config.inspection.enabled)version.put("validationRecordsApiVersion","att-validation-records/v1");version.put("buildTime",ServerBuildInfo.BUILD_TIME);version.put("gitCommit",ServerBuildInfo.GIT_COMMIT);version.put("javaMinimum",17);version.put("inlineLoadEnabled",runtime.config.inlineLoad.enabled);version.put("loadSchedulingEnabled",runtime.config.scheduling.enabled);version.put("unifiedRunVersion",RunDefinition.VERSION);version.put("unifiedRunVersions",List.of(RunDefinition.VERSION,RunDefinition.NATIVE_CASE_VERSION));version.put("authMode",runtime.config.authMode);version.put("authenticationRequired",runtime.config.authenticationRequired);version.put("requestId",requestId);json(res,200,version);return;}
            boolean resourceRequest=resourcePath(path);
            boolean loadCatalogRequest=path.matches("/packages/[^/]+/load-catalog(?:/(?:source|validate|detail))?");
            boolean configurationRequest=configurationPath(path);
            boolean loadPolicyRequest=loadPolicyPath(path);
            if(loadSchedulePath(path)){scheduleGet(req,res,path,requestId);return;}
            boolean draftRequest=path.matches("/drafts/[DLAR][0-9A-F]{32}");
            String principal=principal(req);if(principal==null){error(res,401,"ATT-SERVER-AUTHENTICATION-REQUIRED","An authenticated Servlet Principal is required",requestId);return;}
            if("/validations/summary".equals(path)) {
                if(!requireValidationIdentity(principal,res,requestId))return;
                if(!requireOperator(req,res,requestId))return;
                Map<String,Object> response=runtime.validationRecordSummary(principal);
                response.put("requestId",requestId);res.setHeader("Cache-Control","private, no-store");json(res,200,response);return;
            }
            if("/validations".equals(path)) {
                if(!requireValidationIdentity(principal,res,requestId))return;
                boolean admin=systemAdminCapability(req,principal);if(!admin&&!requireOperator(req,res,requestId))return;
                Map<String,Object> response=runtime.listValidationRecords(principal,req.getParameter("packageId"),
                        req.getParameter("scope"),req.getParameter("target"),req.getParameter("environment"),req.getParameter("status"),
                        Boolean.parseBoolean(req.getParameter("matchContext")),parseValidationLimit(req.getParameter("limit")),
                        req.getParameter("cursor"),admin);
                response.put("requestId",requestId);res.setHeader("Cache-Control","private, no-store");json(res,200,response);return;
            }
            if(path.matches("/validations/V[0-9A-F]{32}")) {
                if(!requireValidationIdentity(principal,res,requestId))return;
                String id=segment(path,2);boolean adminRecord=runtime.validationRecordRequiresAdmin(id,principal);
                if(adminRecord){if(!requireSystemAdmin(req,res,requestId))return;}
                else if(!requireOperator(req,res,requestId))return;
                Map<String,Object> response=runtime.validationRecord(id,principal);response.put("requestId",requestId);
                res.setHeader("Cache-Control","private, no-store");json(res,200,response);return;
            }
            if("/monitoring".equals(path)) {
                if(!requireMonitoringRead(req,res,requestId))return;
                res.setHeader("Cache-Control","no-store");json(res,200,runtime.monitoringSnapshot(requestId));return;
            }
            if(path.matches("/monitoring/jobs/[^/]+/journal")) {
                if(!requireMonitoringRead(req,res,requestId))return;
                String id=segment(path,3);boolean admin;
                try { admin=systemAdminCapability(req,principal); }
                catch(Exception unavailable){error(res,500,"ATT-SERVER-REQUEST-FAILED","The authorization request could not be completed",requestId);return;}
                runtime.requireMonitoringJob(id,principal,admin);
                res.setHeader("Cache-Control","no-store");json(res,200,runtime.monitoringJobJournal(id));return;
            }
            if("/metrics".equals(path)){if(!requireSystemAdmin(req,res,requestId))return;Map<String,Object> metrics=runtime.counts();metrics.put("requestId",requestId);json(res,200,metrics);return;}
            if("/sut-metrics/sources".equals(path)||"/sut-metrics/profiles".equals(path)
                    ||"/sut-metrics/metric-sources".equals(path)||"/sut-metrics/groups".equals(path)) {
                boolean admin,operator;
                try {admin=systemAdminCapability(req,principal);operator=operatorCapability(req,principal);}
                catch(Exception unavailable){error(res,500,"ATT-SERVER-REQUEST-FAILED","The authorization request could not be completed",requestId);return;}
                if(!requireSutMetricsReadAccess(req,res,requestId,principal))return;
                res.setHeader("Cache-Control","private, no-store");
                Map<String,Object> response=switch(path) {
                    case "/sut-metrics/sources" -> runtime.sutMetricSources(principal,admin);
                    case "/sut-metrics/profiles" -> runtime.sutMetricProfiles(principal,admin);
                    case "/sut-metrics/metric-sources" -> runtime.sutMetricSourcesV2(principal,admin);
                    default -> runtime.sutMetricGroups(principal,admin);
                };
                response.put("requestId",requestId);json(res,200,response);return;
            }
            if(path.matches("/packages/[^/]+/sut-metrics/catalog")) {
                boolean admin;
                try {admin=systemAdminCapability(req,principal);}
                catch(Exception unavailable){error(res,500,"ATT-SERVER-REQUEST-FAILED","The authorization request could not be completed",requestId);return;}
                if(!requireSutMetricsReadAccess(req,res,requestId,principal))return;
                String actor=principalExact(req);
                runtime.withPackageSourceAuthority(actor,
                        login->login!=null&&login.equals(principalExact(req))&&operatorCapability(req,login),()->{
                            Map<String,Object> response=runtime.packageSutMetricsCatalog(segment(path,2),req.getParameter("environment"),actor,admin);
                            response.put("requestId",requestId);res.setHeader("Cache-Control","private, no-store");json(res,200,response);return null;
                        });return;
            }
            if(path.matches("/packages/[^/]+/sut-metrics/resource")) {
                if(!requireSutMetricsReadAccess(req,res,requestId,principal))return;
                packageSutMetricsResourceGet(req,res,path,requestId,principal);return;
            }
            if(centralImpactPath(path)) {
                if(!requireSystemSettingsWrite(req,res,requestId))return;
                try {
                    var report=runtime.configurationImpactReport(principalExact(req),segment(path,3),
                            req.getParameter("cursor"));
                    res.setHeader("Cache-Control","private, no-store");json(res,200,report);return;
                } catch(ChangeSetPublisher.Denied denied) {
                    error(res,403,"ATT-SERVER-FORBIDDEN","SYSTEM_SETTINGS_WRITE is required",requestId);return;
                } catch(ChangeSetPublisher.Missing missing) {
                    error(res,404,"ATT-SERVER-NOT-FOUND","Change Set was not found",requestId);return;
                } catch(ChangeSetPublisher.Conflict stale) {
                    error(res,409,stale.code,"Source or impact revisions changed; validate and request a fresh impact report",requestId);return;
                } catch(ChangeSetPublisher.ValidationRejected invalid) {
                    error(res,422,invalid.code,"Validate the central Config draft before requesting its impact report",requestId);return;
                } catch(IllegalArgumentException invalid) {
                    error(res,400,"ATT-SERVER-INVALID-REQUEST",safeDetail(invalid),requestId);return;
                } catch(Exception failure) {
                    error(res,500,"ATT-CONFIG-IMPACT-FAILED","The Config impact report could not be completed",requestId);return;
                }
            }
            if(centralSourceHistoryPath(path)) {
                if(!requireSystemSettingsWrite(req,res,requestId))return;
                sourceHistoryGet(req,res,path,requestId,principalExact(req),true);return;
            }
            if("/configuration/activation-status".equals(path)) {
                if(!requireSystemSettingsWrite(req,res,requestId))return;
                res.setHeader("Cache-Control","private, no-store");
                json(res,200,runtime.configurationActivationStatus());return;
            }
            if("/configuration/authoring-source".equals(path)) {centralAuthoringSourceGet(req,res,requestId);return;}
            if(path.startsWith("/configuration/")||"/configuration".equals(path)) {
                if(!requireSharedConfigurationRead(req,res,requestId))return;
            } else if(!requireOperator(req,res,requestId))return;
            if(packageSourceHistoryPath(path)) {
                sourceHistoryGet(req,res,path,requestId,principalExact(req),false);return;
            }
            if(savedLoadScenarioPath(path)){savedLoadScenarioAction(req,res,path,requestId,principal);return;}
            if(path.matches("/packages/[^/]+/authoring-source")) {packageAuthoringSourceGet(req,res,path,requestId);return;}
            if(path.matches("/packages/[^/]+/load-templates")) {
                Map<String,Object> response=runtime.inspectLoadTemplates(segment(path,2),req.getParameter("query"),
                        parseOffset(req.getParameter("offset")),parseLimit(req.getParameter("limit")),principal);
                response.put("requestId",requestId);res.setHeader("Cache-Control","no-store");json(res,200,response);return;
            }
            if(resourceRequest){resourceGet(req,res,path,requestId,principal);return;}
            if(loadCatalogRequest){loadCatalogGet(req,res,path,requestId,principal);return;}
            if(path.matches("/packages/[^/]+/package-configuration(?:/(?:declared|effective|compare|source|history|drafts/[^/]+/source))?")) {
                manifestGet(req,res,path,requestId,principalExact(req));return;
            }
            if("/registry".equals(path)) {
                Map<String,Object> response=runtime.packageRegistryView();response.put("requestId",requestId);
                res.setHeader("Cache-Control","no-store");json(res,200,response);return;
            }
            if(path.matches("/packages/[^/]+/scope")) {
                Map<String,Object> response=runtime.packageScope(segment(path,2));response.put("requestId",requestId);
                res.setHeader("Cache-Control","no-store");json(res,200,response);return;
            }
            if(configurationRequest){configurationGet(req,res,path,requestId,principal);return;}
            if(loadPolicyRequest){loadPolicyGet(req,res,path,requestId,principal);return;}
            if(draftRequest){
                String draftId=segment(path,2);
                if(draftId.startsWith("R")){Map<String,Object> response=runtime.getRunDraft(draftId,principal);response.put("requestId",requestId);json(res,200,response);}
                else if(draftId.startsWith("L")){LoadDraft response=ServerRuntime.JSON.convertValue(runtime.getQuickLoadDraft(draftId,principal),LoadDraft.class);response.requestId=requestId;json(res,200,response);}
                else if(draftId.startsWith("A")){LoadDraft response=ServerRuntime.JSON.convertValue(runtime.getAdvancedLoadDraft(draftId,principal),LoadDraft.class);response.requestId=requestId;json(res,200,response);}
                else if(draftId.startsWith("C")){LoadDraft response=ServerRuntime.JSON.convertValue(runtime.getCatalogLoadDraft(draftId,principal),LoadDraft.class);response.requestId=requestId;json(res,200,response);}
                else {DebugDraft response=ServerRuntime.JSON.convertValue(runtime.getDebugDraft(draftId,principal),DebugDraft.class);response.requestId=requestId;json(res,200,response);}
                return;
            }
            if("/packages".equals(path)) {
                String actor=principalExact(req);
                runtime.withPackageSourceAuthority(actor,
                        login->login!=null&&login.equals(principalExact(req))&&operatorCapability(req,login),()->{
                            List<Map<String,Object>> items=runtime.packages(actor);
                            json(res,200,Map.of("items",items,"requestId",requestId));return null;
                        });return;
            }
            if(path.startsWith("/packages/")) {
                String id=segment(path,2),actor=principalExact(req);
                runtime.withPackageSourceAuthority(actor,
                        login->login!=null&&login.equals(principalExact(req))&&operatorCapability(req,login),()->{
                            Map<String,Object> view=runtime.packageView(id,actor);
                            view.put("requestId",requestId);json(res,200,view);return null;
                        });return;
            }
            if("/jobs".equals(path)){
                Map<String,String> parameters=new LinkedHashMap<>();
                for(String key:List.of("offset","limit","principal","principalMode","submissionSource","executionPrincipal","executionPrincipalMode","executionPrincipalExact","scheduleOwner","scheduleOwnerMode","scheduleOwnerExact","triggeredBy","triggeredByMode","triggeredByExact","packageId","environment","executionType","status","from","to","search","sort","deletion","pinnedOnly","groupBy")) {
                    String value=req.getParameter(key);if(value!=null)parameters.put(key,value);
                }
                Map<String,Object> response=runtime.store.queryJobs(JobQuery.parse(parameters,principal));response.put("requestId",requestId);
                res.setHeader("Cache-Control","no-store");json(res,200,response);return;
            }
            if(path.startsWith("/jobs/"))runtime.requireJobOwner(segment(path,2),principal);
            if(path.matches("/jobs/[^/]+/sut-metrics(?:/live|/series)?")) {
                res.setHeader("Cache-Control","private, no-store");
                if(!requireSutMetricsReadAccess(req,res,requestId,principal))return;
                String id=segment(path,2);boolean admin;
                try {admin=systemAdminCapability(req,principal);}
                catch(Exception unavailable){error(res,500,"ATT-SERVER-REQUEST-FAILED","The authorization request could not be completed",requestId);return;}
                boolean live=path.endsWith("/live"),series=path.endsWith("/series");
                try {
                Map<String,Object> response=runtime.sutMetricsJob(id,principal,admin,req.getParameter("range"),req.getParameter("step"),
                        req.getParameter("targetId"),req.getParameter("profilePath"),parseOffset(req.getParameter("offset")),parseConfigurationLimit(req.getParameter("limit")),
                        series?req.getParameter("queryId"):null,live);
                response.put("requestId",requestId);res.setHeader("Cache-Control","private, no-store");json(res,200,response);return;
            } catch(SutMetricsService.CapacityException full){error(res,503,"ATT-SUT-METRICS-CAPACITY","SUT Metrics capacity is full; retry shortly",requestId);return;
              } catch(SutMetricsService.SutMetricsTimeoutException timeout){error(res,504,"ATT-SUT-METRICS-TIMEOUT","SUT Metrics source query timed out",requestId);return;
            }
            }
            if(path.matches("/jobs/[^/]+/artifacts/status")) {
                Map<String,Object> response=ServerRuntime.JSON.convertValue(runtime.artifactOverview(segment(path,2)),Map.class);
                boolean admin;
                try {admin=systemAdminCapability(req,principal);}
                catch(Exception unavailable){error(res,500,"ATT-SERVER-REQUEST-FAILED","The authorization request could not be completed",requestId);return;}
                Map<String,Object> loadReportV2;
                try { loadReportV2=runtime.loadReportV2Status(segment(path,2),principal,admin); }
                catch(Exception optionalExtensionFailure) {
                    // SUT report metadata is optional; keep a valid native artifact status response available.
                    getServletContext().log("Offline LOAD report status is unavailable for Job "+segment(path,2),optionalExtensionFailure);
                    loadReportV2=Map.of("schemaVersion","att-load-report-publication/v2","state","FAILED");
                }
                if(loadReportV2!=null)response.put("loadReportV2",loadReportV2);
                response.put("requestId",requestId);res.setHeader("Cache-Control","private, no-store");json(res,200,response);return;
            }
            if(path.matches("/jobs/[^/]+/replay-draft/[^/]+")){
                Map<String,Object> draft=runtime.getJobReplayEditorDraft(segment(path,2),segment(path,4),principal);draft.put("requestId",requestId);
                res.setHeader("Cache-Control","private, no-store");json(res,200,draft);return;
            }
            if(path.matches("/jobs/[^/]+/replay")){Map<String,Object> replay=runtime.jobReplay(segment(path,2),principal);replay.put("requestId",requestId);res.setHeader("Cache-Control","private, no-store");json(res,200,replay);return;}
            if(path.matches("/jobs/[^/]+/events")){sse(req,res,segment(path,2));return;}
            if(path.matches("/jobs/[^/]+/artifacts/archive\\.zip")){
                String id=segment(path,2),actor=principalExact(req);
                runtime.withPackageSourceAuthority(actor,
                        login->login!=null&&login.equals(principalExact(req))&&operatorCapability(req,login),()->{
                            try(ServerRuntime.ArtifactRead read=runtime.openArtifactArchive(id,true,actor)) {
                                long size=read.length();
                                res.setContentType("application/zip");res.setHeader("X-Content-Type-Options","nosniff");res.setHeader("Cache-Control","private, no-store");
                                res.setHeader("Content-Disposition","attachment; filename=\""+id+"-artifacts.zip\"");res.setContentLengthLong(size);
                                read.writeTo(res.getOutputStream());
                            }
                            return null;
                        });
                return;
            }
            if(path.matches("/jobs/[^/]+/load-report/v2/archive\\.zip")) {
                String id=segment(path,2);boolean admin;
                try {admin=systemAdminCapability(req,principal);}
                catch(Exception unavailable){error(res,500,"ATT-SERVER-REQUEST-FAILED","The authorization request could not be completed",requestId);return;}
                try(ServerRuntime.ArtifactRead read=runtime.openLoadReportV2Archive(id,principal,admin)) {
                    res.setContentType("application/zip");res.setHeader("X-Content-Type-Options","nosniff");
                    res.setHeader("Cache-Control","private, no-store");
                    res.setHeader("Content-Disposition","attachment; filename=\""+id+"-load-report-v2.zip\"");
                    res.setContentLengthLong(read.length());read.writeTo(res.getOutputStream());
                }
                return;
            }
            if(path.startsWith("/jobs/")&&path.contains("/artifacts/view/")) {
                int boundary=path.indexOf("/artifacts/view/");
                String id=segment(path.substring(0,boundary),2),relative=path.substring(boundary+"/artifacts/view/".length()),actor=principalExact(req);
                byte[] bytes=runtime.withPackageSourceAuthority(actor,
                        login->login!=null&&login.equals(principalExact(req))&&operatorCapability(req,login),
                        ()->runtime.archiveEntry(id,relative,actor));
                String ext=relative.substring(relative.lastIndexOf('.')+1).toLowerCase(java.util.Locale.ROOT);
                boolean html="html".equals(ext)||"htm".equals(ext);
                boolean workbook="xlsx".equals(ext);
                String mime=workbook?"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                        :html?"text/html":"css".equals(ext)?"text/css":"text/plain";
                res.setHeader("X-Frame-Options","SAMEORIGIN");res.setHeader("Referrer-Policy","no-referrer");
                res.setContentType(mime+(workbook?"":"; charset=UTF-8"));res.setHeader("X-Content-Type-Options","nosniff");
                res.setHeader("Cache-Control","private, no-store");
                String workbookName=relative.endsWith(ArtifactArchive.NATIVE_SOURCE_WORKBOOK_XLSX)
                        ?"native-cases.source-workbook.xlsx":"native-cases.result.xlsx";
                res.setHeader("Content-Disposition",workbook?"attachment; filename=\""+workbookName+"\"":"inline");
                // Text destinations must remain navigable inside the report iframe, not inherit API frame denial.
                String policy=html?"sandbox allow-scripts; "+ArtifactPreviewPolicy.CONTENT_POLICY
                        :"sandbox; default-src 'none'; base-uri 'none'; form-action 'none'";
                res.setHeader("Content-Security-Policy",policy+"; frame-ancestors 'self'");
                res.setContentLengthLong(bytes.length);res.getOutputStream().write(bytes);return;
            }
            if(path.startsWith("/jobs/")&&path.contains("/artifacts/"))throw new ServerRuntime.NotFoundException();
            if(path.matches("/jobs/[^/]+/artifacts")){
                String id=segment(path,2),actor=principalExact(req);
                Map<String,Object> listing=runtime.withPackageSourceAuthority(actor,
                        login->login!=null&&login.equals(principalExact(req))&&operatorCapability(req,login),
                        ()->runtime.artifactIndex(id,parseOffset(req.getParameter("offset")),parseConfigurationLimit(req.getParameter("limit")),actor));
                listing.put("requestId",requestId);json(res,200,listing);return;
            }
            if(path.matches("/jobs/[^/]+/result")){
                String id=segment(path,2);Map<String,Object> result=runtime.resultRecord(id);
                boolean admin=systemAdminCapability(req,principal);
                Map<String,Object> acceptance=runtime.sutPerformanceAcceptance(id,principal,admin,(JsonNode)result.get("result"));
                if(acceptance!=null)result.put("performanceAcceptance",acceptance);
                result.put("requestId",requestId);json(res,200,result);return;
            }
            if(path.matches("/jobs/[^/]+")){Map<String,Object> view=runtime.jobRecord(segment(path,2));view.put("requestId",requestId);json(res,200,view);return;}
            error(res,404,"ATT-SERVER-NOT-FOUND","API resource was not found",requestId);
        } catch(JobStore.TargetSearchPendingException e){res.setHeader("Retry-After","2");error(res,503,"ATT-SERVER-TARGET-SEARCH-PENDING","Historical target search is being prepared. No partial results were returned. Use job: followed by the full Job ID for exact lookup, or retry Refresh jobs shortly.",requestId);}
          catch(ServerRuntime.ArchiveUnavailableException e){archiveUnavailable(res,e,requestId);}
          catch(ServerRuntime.AuthoringSourceDeniedException e){error(res,403,"ATT-PACKAGE-SOURCE-DENIED","Package source editing is not authorized",requestId);}
          catch(ServerRuntime.InspectionLimitException e){error(res,413,"ATT-RESOURCE-LIMIT","Package inspection exceeded a deterministic scan limit",requestId,e.diagnostics);}
          catch(ServerRuntime.ArtifactCapacityException e){error(res,503,"ATT-SERVER-ARTIFACT-CAPACITY","Artifact preview capacity is full; retry shortly",requestId);}
          catch(ServerRuntime.InlineLoadDisabledException e){error(res,403,"ATT-SERVER-INLINE-LOAD-DISABLED","Browser-submitted Load is disabled by Server configuration",requestId);}
          catch(ServerRuntime.InlineLoadLimitException e){error(res,400,"ATT-SERVER-INLINE-LOAD-LIMIT",safeDetail(e),requestId);}
          catch(ServerRuntime.DraftValidationException e){error(res,400,"ATT-SERVER-INVALID-REQUEST",e.getMessage(),requestId,e.diagnostics);}
          catch(ServerRuntime.InspectionConfigurationException e){error(res,422,"ATT-CFG-001",e.summary(),requestId,e.diagnostics);}
          catch(ServerRuntime.InspectionValidationException e){error(res,422,e.code,e.summary(),requestId,e.diagnostics);}
          catch(ServerRuntime.JobConflictException e){error(res,409,e.code,safeDetail(new IllegalArgumentException(e.getMessage())),requestId);}
          catch(ServerRuntime.ReplayDraftExpiredException e){error(res,410,"ATT-SERVER-REPLAY-DRAFT-EXPIRED","The replay draft expired or was lost after Server restart. Reopen the source Job and create a new draft.",requestId);}
          catch(ServerRuntime.NotFoundException e){error(res,404,"ATT-SERVER-NOT-FOUND","API resource was not found",requestId);}
          catch(ServerRuntime.StaleCursorException e){error(res,409,"ATT-RESOURCE-CURSOR-STALE","The package resources changed; refresh the Explorer",requestId);}
          catch(ServerRuntime.SavedScenarioConflictException e){error(res,409,"ATT-SAVED-SCENARIO-CHANGED","Saved Scenario changed; review and validate it again",requestId);}
          catch(ServerRuntime.StaleDraftException e){error(res,409,"ATT-SERVER-DRAFT-STALE","Package content changed after preview; rebuild the draft",requestId);}
          catch(ServerRuntime.InspectionCapacityException e){error(res,503,"ATT-SERVER-INSPECTION-CAPACITY","Package inspection capacity is full; retry shortly",requestId);}
          catch(ServerRuntime.DraftCapacityException e){error(res,429,"ATT-SERVER-DRAFT-CAPACITY","Draft capacity is full; retry after an existing draft expires",requestId);}
          catch(ServerRuntime.InspectionTimeoutException e){error(res,504,"ATT-SERVER-INSPECTION-TIMEOUT","Package inspection exceeded its time limit",requestId);}
          catch(ServerRuntime.InspectionResponseTooLargeException e){error(res,413,"ATT-SERVER-INSPECTION-RESPONSE-TOO-LARGE","Package inspection response exceeded the configured limit",requestId);}
          catch(PackageConfigurationPolicy.EnvironmentDeniedException e){error(res,403,"ATT-PACKAGE-ENVIRONMENT-DENIED",safeDetail(e),requestId);}
          catch(ResourcePageLimitException e){error(res,400,"ATT-RESOURCE-LIMIT","Resource page size exceeds the bounded listing limit",requestId,List.of(e.diagnostic));}
          catch(IllegalArgumentException e){error(res,400,"ATT-SERVER-INVALID-REQUEST",safeDetail(e),requestId);}
          catch(Exception e){error(res,500,"ATT-SERVER-REQUEST-FAILED","The request could not be completed",requestId);getServletContext().log("ATT Server request failed id="+requestId,e);}
    }
    @Override protected void doPost(HttpServletRequest req,HttpServletResponse res) throws IOException {
        String requestId=requestId(req,res),path=path(req);String authorizationPrincipal=principal(req);
        if(path.startsWith("/admin/sut-metrics/")||"/sut-metrics/preview".equals(path)
                ||path.matches("/packages/[^/]+/sut-metrics/drafts(?:/.*)?"))
            res.setHeader("Cache-Control","private, no-store");
        if(path.startsWith("/auth/")){authPost(req,res,path,requestId);return;}
        if(authorizationPrincipal==null){error(res,401,"ATT-SERVER-AUTHENTICATION-REQUIRED","An authenticated Servlet Principal is required",requestId);return;}
        if(path.matches("/packages/[^/]+/native-testcase-preview")) {
            packageNativeTestCasePreviewPost(req,res,path,requestId);return;
        }
        if(path.matches("/admin/sut-metrics/(?:sources|profiles|metric-sources|groups|sources/[^/]+/test|profiles/preview)")) {
            if(!requireSystemAdmin(req,res,requestId))return;
            if(!checkOrigin(req,res,requestId,false))return;
            try {
                if(path.matches("/admin/sut-metrics/sources/[^/]+/test")) {
                    Map<String,Object> tested=runtime.testSutMetricSource(segment(path,4));tested.put("requestId",requestId);json(res,200,tested);return;
                }
                JsonNode input=readSutMetricsBody(req);
                if(path.endsWith("/profiles/preview")) {
                    if(!input.path("observability").isObject())throw new IllegalArgumentException("observability must be an object.");
                    Map<String,Object> preview=runtime.previewSutMetrics(ServerRuntime.JSON.convertValue(input.path("observability"),Map.class),authorizationPrincipal,true);
                    preview.put("requestId",requestId);res.setHeader("Cache-Control","no-store");json(res,200,preview);return;
                }
                Map<String,Object> value=ServerRuntime.JSON.convertValue(input,Map.class);
                Map<String,Object> saved=switch(path) {
                    case "/admin/sut-metrics/sources" -> runtime.saveSutMetricSource(value);
                    case "/admin/sut-metrics/profiles" -> runtime.saveSutMetricProfile(value);
                    case "/admin/sut-metrics/metric-sources" -> runtime.saveSutMetricSourceV2(value);
                    case "/admin/sut-metrics/groups" -> runtime.saveSutMetricGroup(value);
                    default -> throw new IllegalArgumentException("Unsupported SUT Metrics administration route.");
                };
                saved.put("requestId",requestId);json(res,201,saved);return;
            } catch(SutMetricsService.ReadOnlyCatalogException readOnly){error(res,409,"ATT-SUT-METRICS-CONFIG-READ-ONLY","SUT Metrics definitions are read-only here; update the selected Runtime Config source through the approved configuration change process",requestId);}
              catch(SutMetricsService.CapacityException full){error(res,503,"ATT-SUT-METRICS-CAPACITY","SUT Metrics capacity is full; retry shortly",requestId);}
              catch(SutMetricsService.SutMetricsTimeoutException timeout){error(res,504,"ATT-SUT-METRICS-TIMEOUT","SUT Metrics source query timed out",requestId);}
              catch(SutMetricsRequestTooLargeException oversized){error(res,413,"ATT-SERVER-REQUEST-TOO-LARGE","SUT Metrics request exceeds the configured size limit",requestId);}
              catch(IllegalArgumentException invalid){
                  List<Map<String,Object>> fieldDiagnostics=schemaFieldDiagnostics(invalid);
                  if(fieldDiagnostics.isEmpty())error(res,400,"ATT-SERVER-INVALID-REQUEST",safeDetail(invalid),requestId);
                  else error(res,400,"ATT-SUT-METRICS-INVALID-DEFINITION","SUT Metrics definition has field validation errors",requestId,fieldDiagnostics);
              }
              catch(Exception failure){error(res,500,"ATT-SERVER-REQUEST-FAILED","SUT Metrics administration could not be completed",requestId);getServletContext().log("SUT Metrics administration failed id="+requestId,failure);}
            return;
        }
        if("/sut-metrics/preview".equals(path)) {
            if(!requireSutMetricsReadAccess(req,res,requestId,authorizationPrincipal))return;
            if(!checkOrigin(req,res,requestId,false))return;
            try {
                JsonNode input=readSutMetricsBody(req);
                if(!input.path("observability").isObject())throw new IllegalArgumentException("observability must be an object.");
                boolean admin=systemAdminCapability(req,authorizationPrincipal);
                Map<String,Object> preview=runtime.previewSutMetrics(ServerRuntime.JSON.convertValue(input.path("observability"),Map.class),authorizationPrincipal,admin);
                preview.put("requestId",requestId);res.setHeader("Cache-Control","private, no-store");json(res,200,preview);return;
            } catch(ServerRuntime.NotFoundException denied){error(res,404,"ATT-SERVER-NOT-FOUND","SUT Metrics resource was not found",requestId);}
              catch(SutMetricsService.CapacityException full){error(res,503,"ATT-SUT-METRICS-CAPACITY","SUT Metrics capacity is full; retry shortly",requestId);}
              catch(SutMetricsService.SutMetricsTimeoutException timeout){error(res,504,"ATT-SUT-METRICS-TIMEOUT","SUT Metrics source query timed out",requestId);}
              catch(SutMetricsRequestTooLargeException oversized){error(res,413,"ATT-SERVER-REQUEST-TOO-LARGE","SUT Metrics request exceeds the configured size limit",requestId);}
              catch(IllegalArgumentException invalid){error(res,400,"ATT-SERVER-INVALID-REQUEST",safeDetail(invalid),requestId);}
              catch(Exception failure){error(res,500,"ATT-SERVER-REQUEST-FAILED","SUT Metrics resolution could not be completed",requestId);}
            return;
        }
        if(loadSchedulePath(path)){schedulePost(req,res,path,requestId,authorizationPrincipal);return;}
        if("/validation".equals(path)){validationPost(req,res,requestId,authorizationPrincipal);return;}
        if("/validations".equals(path)){validationAsyncPost(req,res,requestId,authorizationPrincipal);return;}
        if(path.matches("/validations/V[0-9A-F]{32}/cancel")) {validationCancelPost(req,res,path,requestId,authorizationPrincipal);return;}
        if(centralSourceHistoryRestorePath(path)) {
            if(!requireSystemSettingsWrite(req,res,requestId))return;
            sourceHistoryPost(req,res,path,requestId,principalExact(req),true);return;
        }
        if(centralChangeSetPath(path)) {
            if(!requireSystemSettingsWrite(req,res,requestId))return;
            changeSetPost(req,res,path,requestId,principalExact(req),true);return;
        }
        if(!requireOperator(req,res,requestId))return;
        if(packageSourceHistoryRestorePath(path)) {
            sourceHistoryPost(req,res,path,requestId,principalExact(req),false);return;
        }
        if(packageConfiguredSourceImportPath(path)) {
            configuredPackageSourceImportPost(req,res,path,requestId,principalExact(req));return;
        }
        if(savedLoadScenarioPath(path)){savedLoadScenarioAction(req,res,path,requestId,authorizationPrincipal);return;}
        if(packageChangeSetPath(path)) {changeSetPost(req,res,path,requestId,principalExact(req),false);return;}
        if(path.matches("/packages/[^/]+/package-configuration/(?:drafts(?:/[^/]+/(?:validate|review|publish|discard))?|rollback)")) {
            manifestPost(req,res,path,requestId,principalExact(req));return;
        }
        if(path.matches("/packages/[^/]+/sut-metrics/drafts(?:/[^/]+/(?:validate|review|publish|discard))?")) {
            try {
                runtime.withPackageSourceAuthority(authorizationPrincipal,
                        login->login!=null&&login.equals(principalExact(req))&&operatorCapability(req,login),()->{
                            packageSutMetricsResourcePost(req,res,path,requestId,authorizationPrincipal);return null;
                        });
            } catch(Exception failure) {
                error(res,500,"ATT-PACKAGE-SUT-METRICS-FAILED","Package SUT Metrics draft could not be completed",requestId);
                getServletContext().log("ATT Package SUT Metrics draft failed id="+requestId,failure);
            }
            return;
        }
        if(path.matches("/jobs/[^/]+/artifacts/retry")){if(!checkOrigin(req,res,requestId,false))return;try{String id=segment(path,2);runtime.requireJobOwner(id,authorizationPrincipal);runtime.retryArtifactArchive(id);json(res,202,Map.of("archiveStatus","PENDING","requestId",requestId));return;}catch(ServerRuntime.NotFoundException missing){error(res,404,"ATT-SERVER-NOT-FOUND","API resource was not found",requestId);return;}catch(IllegalArgumentException invalid){error(res,409,"ATT-SERVER-ARCHIVE-NOT-READY",safeDetail(invalid),requestId);return;}catch(Exception failure){error(res,500,"ATT-SERVER-REQUEST-FAILED","The archive retry could not be scheduled",requestId);return;}}
        if("/jobs/delete".equals(path)||"/jobs/pin".equals(path)||path.matches("/jobs/[^/]+/(pin|delete)")) {
            if(!checkOrigin(req,res,requestId,false))return;
            try {
                if(!isJson(req.getContentType())){error(res,415,"ATT-SERVER-UNSUPPORTED-MEDIA-TYPE","Content-Type must be application/json",requestId);return;}
                byte[] body=req.getInputStream().readNBytes(Math.min(runtime.config.maxRequestBytes,16384)+1);
                if(body.length>Math.min(runtime.config.maxRequestBytes,16384)){error(res,413,"ATT-SERVER-REQUEST-TOO-LARGE","Job action body exceeds size limit",requestId);return;}
                JsonNode input=ServerRuntime.JSON.readTree(body);
                if(input==null||!input.isObject())throw new IllegalArgumentException("A JSON object is required");
                if(path.endsWith("/pin")) {
                    if(!input.path("pinned").isBoolean())throw new IllegalArgumentException("pinned must be a boolean");
                    String reason=input.path("pinReason").isMissingNode()||input.path("pinReason").isNull()?null:input.path("pinReason").isTextual()?input.path("pinReason").asText():null;
                    if(input.has("pinReason")&&!input.path("pinReason").isNull()&&!input.path("pinReason").isTextual())throw new IllegalArgumentException("pinReason must be a string");
                    if("/jobs/pin".equals(path)) {
                        JsonNode ids=input.get("jobIds");if(ids==null||!ids.isArray()||ids.size()<1||ids.size()>100)throw new IllegalArgumentException("Select 1 to 100 Job IDs");
                        List<String> selected=new java.util.ArrayList<>();for(JsonNode id:ids){if(!id.isTextual())throw new IllegalArgumentException("Job IDs must be strings");selected.add(id.asText());}
                        json(res,200,Map.of("items",runtime.pinJobs(selected,input.get("pinned").booleanValue(),reason,authorizationPrincipal),"requestId",requestId));
                    } else json(res,200,runtime.pinJob(segment(path,2),input.get("pinned").booleanValue(),reason,authorizationPrincipal));
                } else {
                    if(input.has("requested")?!input.path("requested").isBoolean():!input.path("confirm").isBoolean()||!input.path("confirm").booleanValue())throw new IllegalArgumentException("requested must be a boolean (legacy confirm:true is accepted)");
                    boolean requested=!input.has("requested")||input.path("requested").booleanValue();
                    if("/jobs/delete".equals(path)) {
                        JsonNode ids=input.get("jobIds");if(ids==null||!ids.isArray()||ids.size()<1||ids.size()>100)throw new IllegalArgumentException("Select 1 to 100 Job IDs");
                        List<String> selected=new java.util.ArrayList<>();
                        for(JsonNode id:ids){if(!id.isTextual())throw new IllegalArgumentException("Job IDs must be strings");selected.add(id.asText());}
                        json(res,200,Map.of("items",runtime.setDeletionRequested(selected,requested,authorizationPrincipal),"requestId",requestId));
                    } else {Map<String,Object> outcome=runtime.setDeletionRequested(segment(path,2),requested,authorizationPrincipal);String value=String.valueOf(outcome.get("outcome"));
                        int status=List.of("MARKED","UNMARKED","ALREADY_IN_STATE","ALREADY_UNAVAILABLE").contains(value)?200:409;json(res,status,outcome);}
                }
            } catch(ServerRuntime.NotFoundException missing){error(res,404,"ATT-SERVER-NOT-FOUND","Job was not found or is unavailable",requestId);}
              catch(ServerRuntime.JobConflictException conflict){error(res,409,conflict.code,safeDetail(new IllegalArgumentException(conflict.getMessage())),requestId);}
              catch(IllegalArgumentException invalid){error(res,400,"ATT-SERVER-INVALID-REQUEST",safeDetail(invalid),requestId);}
              catch(Exception failed){error(res,500,"ATT-SERVER-JOB-ACTION-FAILED","Job action could not be completed",requestId);}
            return;
        }
        boolean createReplayDraft=path.matches("/jobs/[^/]+/replay-draft"),rerunJob=path.matches("/jobs/[^/]+/rerun");
        boolean createRunDraft="/drafts/run".equals(path),createDebugDraft="/drafts/debug".equals(path),createQuickLoadDraft="/drafts/quick-load".equals(path),createAdvancedLoadDraft="/drafts/load".equals(path);
        String command=path.startsWith("/jobs/")?path.substring("/jobs/".length()):"";
        if(!createReplayDraft&&!rerunJob&&!createRunDraft&&!createDebugDraft&&!createQuickLoadDraft&&!createAdvancedLoadDraft&&!List.of("run","debug","load","validate").contains(command)){error(res,404,"ATT-SERVER-NOT-FOUND","API resource was not found",requestId);return;}
        try {
            if(!isJson(req.getContentType())){error(res,415,"ATT-SERVER-UNSUPPORTED-MEDIA-TYPE","Content-Type must be application/json",requestId);return;}
            if(!checkOrigin(req,res,requestId,false))return;
            byte[] body=req.getInputStream().readNBytes(runtime.config.maxRequestBytes+1);
            if(body.length>runtime.config.maxRequestBytes){error(res,413,"ATT-SERVER-REQUEST-TOO-LARGE","Request body exceeds the configured size limit",requestId);return;}
            JsonNode input;
            try{input=ServerRuntime.JSON.readTree(body);}catch(JsonProcessingException malformed){error(res,400,"ATT-SERVER-INVALID-REQUEST","Request body is not valid JSON",requestId);return;}
            if(input==null||!input.isObject())throw new IllegalArgumentException("A JSON object is required");
            RequestIdentity identity=RequestIdentity.resolve(runtime.config.authenticationRequired,authorizationPrincipal,input);
            if(createReplayDraft){Map<String,Object> draft=runtime.createJobReplayDraft(segment(path,2),identity.authorizationPrincipal(),input);draft.put("requestId",requestId);res.setHeader("Cache-Control","private, no-store");json(res,201,draft);return;}
            if(rerunJob){Map<String,Object> job=runtime.rerunJob(segment(path,2),input,identity.authorizationPrincipal(),requestId);job.put("requestId",requestId);res.setHeader("Location",req.getContextPath()+"/api/v1/jobs/"+job.get("jobId"));json(res,202,job);return;}
            if(createRunDraft){Map<String,Object> draft=runtime.createRunDraft(input,identity.authorizationPrincipal());draft.put("requestId",requestId);json(res,201,draft);return;}
            if(createDebugDraft){DebugDraft draft=ServerRuntime.JSON.convertValue(runtime.createDebugDraft(input,identity.authorizationPrincipal()),DebugDraft.class);draft.requestId=requestId;json(res,201,draft);return;}
            if(createQuickLoadDraft){LoadDraft draft=ServerRuntime.JSON.convertValue(runtime.createQuickLoadDraft(input,identity.authorizationPrincipal()),LoadDraft.class);draft.requestId=requestId;json(res,201,draft);return;}
            if(createAdvancedLoadDraft){boolean administrator=systemAdminCapability(req,identity.authorizationPrincipal());LoadDraft draft=ServerRuntime.JSON.convertValue(runtime.createAdvancedLoadDraft(input,identity.authorizationPrincipal(),administrator),LoadDraft.class);draft.requestId=requestId;json(res,201,draft);return;}
            JsonNode workerInput=RequestIdentity.withoutSubmittedPrincipal(input);
            if("run".equals(command)&&input.has("draftId")){
                Map<String,Object> job=runtime.submitRunDraft(input,identity.authorizationPrincipal(),identity.persistedPrincipal(),requestId);job.put("requestId",requestId);res.setHeader("Location",req.getContextPath()+"/api/v1/jobs/"+job.get("jobId"));json(res,202,job);return;
            }
            if("debug".equals(command)&&input.has("draftId")){
                Map<String,Object> job=runtime.submitDebugDraft(input,identity.authorizationPrincipal(),identity.persistedPrincipal(),requestId);job.put("requestId",requestId);res.setHeader("Location",req.getContextPath()+"/api/v1/jobs/"+job.get("jobId"));json(res,202,job);return;
            }
            if("load".equals(command)&&input.has("draftId")){
                Map<String,Object> job=runtime.submitLoadDraft(input,identity.authorizationPrincipal(),identity.persistedPrincipal(),requestId);job.put("requestId",requestId);res.setHeader("Location",req.getContextPath()+"/api/v1/jobs/"+job.get("jobId"));json(res,202,job);return;
            }
            Map<String,Object> job=runtime.submit(command,workerInput,identity.persistedPrincipal(),requestId);job.put("requestId",requestId);res.setHeader("Location",req.getContextPath()+"/api/v1/jobs/"+job.get("jobId"));json(res,202,job);
        } catch(ServerRuntime.SubmissionFailureException e){error(res,e.status,e.code,e.summary,requestId);}
          catch(ServerRuntime.JobConflictException e){error(res,409,e.code,safeDetail(new IllegalArgumentException(e.getMessage())),requestId);}
          catch(ServerRuntime.ReplayDraftExpiredException e){error(res,410,"ATT-SERVER-REPLAY-DRAFT-EXPIRED","The replay draft or confirmation expired or was lost after Server restart. Reopen the Job and create a new draft.",requestId);}
          catch(ServerRuntime.ReplayInputMissingException e){error(res,422,"ATT-SERVER-REPLAY-INPUT-MISSING",safeDetail(e),requestId);}
          catch(ServerRuntime.ReplayResourceMissingException e){error(res,422,"ATT-SERVER-REPLAY-RESOURCE-MISSING",safeDetail(new IllegalArgumentException(e.getMessage())),requestId);}
          catch(ServerRuntime.ReplayValidationException e){error(res,422,"ATT-SERVER-REPLAY-VALIDATION-FAILED",safeDetail(new IllegalArgumentException(e.getMessage())),requestId,e.diagnostics);}
          catch(ServerRuntime.InlineLoadDisabledException e){error(res,403,"ATT-SERVER-INLINE-LOAD-DISABLED","Browser-submitted Load is disabled by Server configuration",requestId);}
          catch(ServerRuntime.InlineLoadLimitException e){error(res,400,"ATT-SERVER-INLINE-LOAD-LIMIT",safeDetail(e),requestId);}
          catch(ServerRuntime.QueueFullException e){error(res,429,"ATT-SERVER-CAPACITY-EXCEEDED",e.getMessage(),requestId);}
          catch(ServerRuntime.DraftValidationException e){error(res,400,"ATT-SERVER-INVALID-REQUEST",e.getMessage(),requestId,e.diagnostics);}
          catch(ServerRuntime.NotFoundException e){error(res,404,"ATT-SERVER-NOT-FOUND","API resource was not found",requestId);}
          catch(ServerRuntime.SavedScenarioConflictException e){error(res,409,"ATT-SAVED-SCENARIO-CHANGED","Saved Scenario changed; review and validate it again",requestId);}
          catch(ServerRuntime.StaleDraftException e){error(res,409,"ATT-SERVER-DRAFT-STALE","Package content changed after preview; rebuild the draft",requestId);}
          catch(ServerRuntime.DraftCapacityException e){error(res,429,"ATT-SERVER-DRAFT-CAPACITY","Draft capacity is full; retry after an existing draft expires",requestId);}
          catch(ServerRuntime.InspectionCapacityException e){error(res,503,"ATT-SERVER-INSPECTION-CAPACITY","Package inspection capacity is full; retry shortly",requestId);}
          catch(ServerRuntime.InspectionTimeoutException e){error(res,504,"ATT-SERVER-INSPECTION-TIMEOUT","Package inspection exceeded its time limit",requestId);}
          catch(ServerRuntime.InspectionResponseTooLargeException e){error(res,413,"ATT-SERVER-INSPECTION-RESPONSE-TOO-LARGE","Package inspection response exceeded the configured limit",requestId);}
          catch(ServerRuntime.InspectionConfigurationException e){error(res,422,"ATT-CFG-001",e.summary(),requestId,e.diagnostics);}
          catch(PackageConfigurationPolicy.EnvironmentDeniedException e){error(res,403,"ATT-PACKAGE-ENVIRONMENT-DENIED",safeDetail(e),requestId);}
          catch(IllegalArgumentException e){error(res,400,"ATT-SERVER-INVALID-REQUEST",safeDetail(e),requestId);}
          catch(Exception e){error(res,500,"ATT-SERVER-REQUEST-FAILED","The request could not be completed",requestId);getServletContext().log("ATT Server submission failed id="+requestId,e);}
          catch(LinkageError e){error(res,500,"ATT-SERVER-REQUEST-FAILED","The request could not be completed",requestId);getServletContext().log("ATT Server submission linkage failure id="+requestId,e);}
    }

    private void validationPost(HttpServletRequest req,HttpServletResponse res,String requestId,String actor)throws IOException {
        JsonNode input=null;
        try {
            if(!isJson(req.getContentType())){error(res,415,"ATT-SERVER-UNSUPPORTED-MEDIA-TYPE","Content-Type must be application/json",requestId);return;}
            if(!checkOrigin(req,res,requestId,false))return;
            byte[] bytes=req.getInputStream().readNBytes(runtime.config.maxRequestBytes+1);
            if(bytes.length>runtime.config.maxRequestBytes){error(res,413,"ATT-SERVER-REQUEST-TOO-LARGE","Validation request exceeds the configured size limit",requestId);return;}
            try{input=ServerRuntime.JSON.readTree(bytes);}catch(JsonProcessingException malformed){error(res,400,"ATT-SERVER-INVALID-REQUEST","Request body is not valid JSON",requestId);return;}
            if(input==null||!input.isObject())throw new IllegalArgumentException("A JSON validation plan is required");
            if(input.path("all").asBoolean(false)) {if(!requireSystemAdmin(req,res,requestId))return;}
            else if(!requireOperator(req,res,requestId))return;
            Map<String,Object> report=runtime.validateVNext(input,actor);report.put("requestId",requestId);json(res,200,report);
        } catch(ServerRuntime.NotFoundException missing){error(res,404,"ATT-SERVER-NOT-FOUND","Registered Package or validation target was not found",requestId);}
          catch(PackageConfigurationPolicy.EnvironmentDeniedException denied){error(res,403,"ATT-PACKAGE-ENVIRONMENT-DENIED",safeDetail(denied),requestId);}
          catch(ServerRuntime.InspectionCapacityException full){error(res,503,"ATT-SERVER-INSPECTION-CAPACITY","Validation Worker capacity is full; retry shortly",requestId);}
          catch(ServerRuntime.InspectionTimeoutException timeout){error(res,504,"ATT-SERVER-INSPECTION-TIMEOUT","Read-only validation exceeded its time limit",requestId);}
          catch(ServerRuntime.InspectionResponseTooLargeException oversized){error(res,413,"ATT-SERVER-INSPECTION-RESPONSE-TOO-LARGE","Validation report exceeded the configured response limit",requestId);}
          catch(IllegalArgumentException invalid){error(res,400,"ATT-SERVER-INVALID-REQUEST",safeDetail(invalid),requestId);}
          catch(Exception failure){error(res,500,"ATT-SERVER-VALIDATION-FAILED","Read-only validation could not be completed",requestId);getServletContext().log("ATT Server validation failed id="+requestId,failure);}
    }

    private void validationAsyncPost(HttpServletRequest req,HttpServletResponse res,String requestId,String actor)throws IOException {
        try {
            if(RequestIdentity.ANONYMOUS.equals(actor)){error(res,403,"ATT-SERVER-AUTHENTICATION-REQUIRED","Server-owned validation records require an authenticated user identity",requestId);return;}
            if(!isJson(req.getContentType())){error(res,415,"ATT-SERVER-UNSUPPORTED-MEDIA-TYPE","Content-Type must be application/json",requestId);return;}
            if(!checkOrigin(req,res,requestId,false))return;
            byte[] bytes=req.getInputStream().readNBytes(runtime.config.maxRequestBytes+1);
            if(bytes.length>runtime.config.maxRequestBytes){error(res,413,"ATT-SERVER-REQUEST-TOO-LARGE","Validation request exceeds the configured size limit",requestId);return;}
            JsonNode input;try{input=ServerRuntime.JSON.readTree(bytes);}catch(JsonProcessingException malformed){error(res,400,"ATT-SERVER-INVALID-REQUEST","Request body is not valid JSON",requestId);return;}
            if(input==null||!input.isObject())throw new IllegalArgumentException("A JSON validation plan is required");
            if(input.path("all").asBoolean(false)){if(!requireSystemAdmin(req,res,requestId))return;}
            else if(!requireOperator(req,res,requestId))return;
            Map<String,Object> record=runtime.submitValidation(input,actor,requestId);
            res.setHeader("Location",req.getContextPath()+"/api/v1/validations/"+record.get("validationId"));
            res.setHeader("Cache-Control","private, no-store");json(res,202,record);
        } catch(ServerRuntime.NotFoundException missing){error(res,404,"ATT-SERVER-NOT-FOUND","Registered Package or validation target was not found",requestId);}
          catch(PackageConfigurationPolicy.EnvironmentDeniedException denied){error(res,403,"ATT-PACKAGE-ENVIRONMENT-DENIED",safeDetail(denied),requestId);}
          catch(ServerRuntime.InspectionCapacityException full){res.setHeader("Retry-After","2");error(res,503,"ATT-SERVER-INSPECTION-CAPACITY","Validation queue capacity is full; retry shortly",requestId);}
          catch(IllegalArgumentException invalid){error(res,400,"ATT-SERVER-INVALID-REQUEST",safeDetail(invalid),requestId);}
          catch(Exception failure){error(res,500,"ATT-SERVER-VALIDATION-FAILED","Read-only validation could not be admitted",requestId);getServletContext().log("ATT Server async validation admission failed id="+requestId,failure);}
    }

    private void validationCancelPost(HttpServletRequest req,HttpServletResponse res,String path,String requestId,String actor)throws IOException {
        try {
            if(!requireValidationIdentity(actor,res,requestId))return;
            if(!checkOrigin(req,res,requestId,false))return;
            String id=segment(path,2);boolean adminRecord=runtime.validationRecordRequiresAdmin(id,actor);
            if(adminRecord){if(!requireSystemAdmin(req,res,requestId))return;}
            else if(!requireOperator(req,res,requestId))return;
            Map<String,Object> record=runtime.cancelValidation(id,actor);record.put("requestId",requestId);
            res.setHeader("Cache-Control","private, no-store");json(res,200,record);
        } catch(ServerRuntime.NotFoundException missing){error(res,404,"ATT-SERVER-NOT-FOUND","Validation record was not found",requestId);}
          catch(PackageConfigurationPolicy.EnvironmentDeniedException denied){error(res,404,"ATT-SERVER-NOT-FOUND","Validation record was not found",requestId);}
          catch(Exception failure){error(res,500,"ATT-SERVER-REQUEST-FAILED","The validation could not be cancelled",requestId);getServletContext().log("ATT Server validation cancel failed id="+requestId,failure);}
    }

    private static int parseValidationLimit(String value) {
        if(value==null||value.isBlank())return 20;
        try {int parsed=Integer.parseInt(value);if(parsed<1||parsed>100)throw new NumberFormatException();return parsed;}
        catch(NumberFormatException invalid){throw new IllegalArgumentException("limit must be from 1 to 100");}
    }

    private static boolean requireValidationIdentity(String actor,HttpServletResponse res,String requestId)throws IOException {
        if(actor!=null&&!actor.isBlank()&&!RequestIdentity.ANONYMOUS.equals(actor))return true;
        error(res,401,"ATT-SERVER-AUTHENTICATION-REQUIRED","Validation records require an authenticated user identity",requestId);return false;
    }
    @Override protected void doDelete(HttpServletRequest req,HttpServletResponse res) throws IOException {
        String requestId=requestId(req,res),path=path(req),principal=principal(req);
        if(path.startsWith("/admin/sut-metrics/"))res.setHeader("Cache-Control","private, no-store");
        if(path.startsWith("/auth/")){authDelete(req,res,path,requestId);return;}
        if(principal==null){error(res,401,"ATT-SERVER-AUTHENTICATION-REQUIRED","An authenticated Servlet Principal is required",requestId);return;}
        if(path.matches("/admin/sut-metrics/(?:sources|profiles|metric-sources|groups)/[^/]+")) {
            if(!requireSystemAdmin(req,res,requestId))return;
            if(!checkOrigin(req,res,requestId,false))return;
            try {
                String id=segment(path,4);
                Map<String,Object> deleted=path.startsWith("/admin/sut-metrics/sources/")
                        ?runtime.deleteSutMetricSource(id):path.startsWith("/admin/sut-metrics/metric-sources/")
                        ?runtime.deleteSutMetricSourceV2(id):path.startsWith("/admin/sut-metrics/groups/")
                        ?runtime.deleteSutMetricGroup(id):runtime.deleteSutMetricProfile(id);
                deleted.put("requestId",requestId);json(res,200,deleted);
            } catch(SutMetricsService.ReadOnlyCatalogException readOnly){error(res,409,"ATT-SUT-METRICS-CONFIG-READ-ONLY","SUT Metrics definitions are read-only here; update the selected Runtime Config source through the approved configuration change process",requestId);}
              catch(IllegalArgumentException invalid){error(res,400,"ATT-SERVER-INVALID-REQUEST",safeDetail(invalid),requestId);}
              catch(Exception failure){error(res,500,"ATT-SERVER-REQUEST-FAILED","SUT Metrics administration could not be completed",requestId);getServletContext().log("SUT Metrics deletion failed id="+requestId,failure);}
            return;
        }
        if(loadSchedulePath(path)){scheduleDelete(req,res,path,requestId,principal);return;}
        if(!requireOperator(req,res,requestId))return;
        if(savedLoadScenarioPath(path)){savedLoadScenarioAction(req,res,path,requestId,principal);return;}
        if(!path.matches("/jobs/[^/]+")){error(res,404,"ATT-SERVER-NOT-FOUND","API resource was not found",requestId);return;}
        if(!checkOrigin(req,res,requestId,false))return;
        try{String id=segment(path,2);String status=runtime.cancel(id,principal);json(res,200,Map.of("jobId",id,"status",status,"requestId",requestId));}
        catch(ServerRuntime.NotFoundException e){error(res,404,"ATT-SERVER-NOT-FOUND","API resource was not found",requestId);}
        catch(Exception e){error(res,500,"ATT-SERVER-CANCEL-FAILED","The job could not be cancelled",requestId);}
    }
    @Override protected void doPut(HttpServletRequest req,HttpServletResponse res) throws IOException {
        String path=path(req),requestId=requestId(req,res);
        if("/auth/me/preferences".equals(path)){authPreferencesPut(req,res,requestId);return;}
        error(res,405,"ATT-SERVER-METHOD-NOT-ALLOWED","Package administration is read-only in v1",requestId);
    }

    private void authGet(HttpServletRequest req,HttpServletResponse res,String path,String requestId)throws IOException {
        try {
            if("/auth/me/preferences".equals(path)) {
                res.setHeader("Cache-Control","no-store");
                if(!runtime.config.authenticationRequired){json(res,200,Map.of("available",false,"reason","stable-user-identity-required","requestId",requestId));return;}
                String identity=principal(req);if(identity==null){error(res,401,"ATT-SERVER-AUTHENTICATION-REQUIRED","Authentication is required",requestId);return;}
                String subject=preferenceSubject(identity);if(subject==null){error(res,401,"ATT-SERVER-AUTHENTICATION-REQUIRED","Authentication is required",requestId);return;}
                Map<String,Object> preferences=runtime.store.userPreferences(subject);preferences.put("requestId",requestId);json(res,200,preferences);return;
            }
            if("/auth/capabilities".equals(path)) {
                String login=principal(req);
                if(login==null){error(res,401,"ATT-SERVER-AUTHENTICATION-REQUIRED","Authentication is required",requestId);return;}
                boolean accountManage=systemAdminCapability(req,login);
                boolean operate=operatorCapability(req,login);
                boolean configurationAdmin=systemSettingsWriteCapability(req,login);
                res.setHeader("Cache-Control","no-store");
                @SuppressWarnings("unchecked") Map<String,String> session=(Map<String,String>)req.getAttribute(AuthService.SESSION);
                String sessionKey=session==null?(req.getSession(false)==null?"container":req.getSession(false).getId()):session.getOrDefault("tokenHash","");
                String cacheContext=runtime.inspectionCacheToken(java.util.Arrays.asList(login,configurationAdmin,operate,accountManage,sessionKey,runtime.config.inspection));
                Map<String,Object> capabilities=new LinkedHashMap<>();capabilities.put("operate",operate);capabilities.put("accountManage",accountManage);capabilities.put("systemSettingsWrite",configurationAdmin);capabilities.put("configurationAdmin",configurationAdmin);
                json(res,200,Map.of("capabilities",capabilities,"configurationAdmin",configurationAdmin,"inspectionCacheContext",cacheContext,"requestId",requestId));return;
            }
            if(!runtime.auth.local(runtime.config)){error(res,404,"ATT-SERVER-NOT-FOUND","Authentication resource was not found",requestId);return;}
            if("/auth/bootstrap/status".equals(path)){json(res,200,Map.of("required",runtime.auth.bootstrapRequired(),"requestId",requestId));return;}
            if("/auth/users".equals(path)){if(!requireAdmin(req,res,requestId))return;json(res,200,Map.of("items",runtime.store.authUsers(),"requestId",requestId));return;}
            if("/auth/me".equals(path)) {String principal=principal(req);if(principal==null){error(res,401,"ATT-SERVER-AUTHENTICATION-REQUIRED","Authentication is required",requestId);return;}
                @SuppressWarnings("unchecked") Map<String,String> session=(Map<String,String>)req.getAttribute(AuthService.SESSION);
                Map<String,Object> profile=runtime.auth.safeUser(runtime.store.authUser(principal));Map<String,Object> result=new LinkedHashMap<>(profile);Object csrf=session==null?req.getAttribute(AuthService.BASIC_CSRF):session.get("csrfToken");if(csrf instanceof String)result.put("csrfToken",csrf);result.put("requestId",requestId);json(res,200,result);return;}
            error(res,404,"ATT-SERVER-NOT-FOUND","Authentication resource was not found",requestId);
        }catch(Exception failure){error(res,500,"ATT-SERVER-REQUEST-FAILED","The authentication request could not be completed",requestId);}
    }
    private void authPreferencesPut(HttpServletRequest req,HttpServletResponse res,String requestId)throws IOException {
        res.setHeader("Cache-Control","no-store");
        if(!isJson(req.getContentType())){error(res,415,"ATT-SERVER-UNSUPPORTED-MEDIA-TYPE","Content-Type must be application/json",requestId);return;}
        if(runtime.config.authenticationRequired&&!runtime.auth.local(runtime.config)&&!hasOrigin(req)){error(res,403,"ATT-SERVER-ORIGIN-MISMATCH","Preference updates require a same-origin request",requestId);return;}
        if(!checkOrigin(req,res,requestId,true))return;
        String identity=principal(req);
        if(identity==null){error(res,401,"ATT-SERVER-AUTHENTICATION-REQUIRED","Authentication is required",requestId);return;}
        if(!runtime.config.authenticationRequired){error(res,409,"ATT-PREFERENCES-NO-STABLE-IDENTITY","Browser-only deployments cannot store account preferences",requestId);return;}
        try {
            JsonNode body=authBody(req);if(body==null||!body.isObject())throw new IllegalArgumentException("A JSON object is required");
            Set<String> allowed=Set.of("language","theme","migrateIfAbsent");body.fieldNames().forEachRemaining(key->{if(!allowed.contains(key))throw new IllegalArgumentException("Unknown preference field");});
            String language=optionalPreference(body,"language",Set.of("browser","en","zh-Hant"));
            String theme=optionalPreference(body,"theme",Set.of("system","light","dark"));
            boolean migrate=false;
            if(body.has("migrateIfAbsent")){if(!body.get("migrateIfAbsent").isBoolean())throw new IllegalArgumentException("migrateIfAbsent must be a boolean");migrate=body.get("migrateIfAbsent").asBoolean();}
            boolean setLanguage=body.has("language"),setTheme=body.has("theme");
            if(!setLanguage&&!setTheme)throw new IllegalArgumentException("At least one preference is required");
            String subject=preferenceSubject(identity);if(subject==null){error(res,401,"ATT-SERVER-AUTHENTICATION-REQUIRED","Authentication is required",requestId);return;}
            Map<String,Object> result=runtime.store.updateUserPreferences(subject,language,setLanguage,theme,setTheme,migrate);result.put("requestId",requestId);json(res,200,result);
        } catch(IllegalArgumentException invalid){error(res,400,"ATT-SERVER-INVALID-REQUEST",safeDetail(invalid),requestId);}
          catch(Exception failure){error(res,500,"ATT-SERVER-REQUEST-FAILED","User preferences could not be stored",requestId);}
    }
    private String preferenceSubject(String identity)throws Exception {
        if(runtime.auth.local(runtime.config))return runtime.store.localPreferenceSubject(identity);
        if(identity==null||identity.isBlank()||identity.length()>256||identity.chars().anyMatch(Character::isISOControl))return null;
        return "container:"+identity;
    }
    private static String optionalPreference(JsonNode body,String field,Set<String> allowed) {
        if(!body.has(field))return null;JsonNode value=body.get(field);
        if(!value.isTextual()||value.asText().length()>16||!allowed.contains(value.asText()))throw new IllegalArgumentException("Invalid "+field+" preference");
        return value.asText();
    }
    private static boolean hasOrigin(HttpServletRequest request) {java.util.Enumeration<String> origins=request.getHeaders("Origin");return origins!=null&&origins.hasMoreElements()&&!hasSecond(origins);}
    private static boolean hasSecond(java.util.Enumeration<String> values){values.nextElement();return values.hasMoreElements();}
    private void authPost(HttpServletRequest req,HttpServletResponse res,String path,String requestId)throws IOException {
        try {
            if(!runtime.auth.local(runtime.config)){error(res,404,"ATT-SERVER-NOT-FOUND","Authentication resource was not found",requestId);return;}
            if(containsPasswordSubmission(path)&&!secureLocalAuthTransport(req)){error(res,403,"ATT-AUTH-HTTPS-REQUIRED","Local credentials require HTTPS outside loopback development",requestId);return;}
            if(!isJson(req.getContentType())){error(res,415,"ATT-SERVER-UNSUPPORTED-MEDIA-TYPE","Content-Type must be application/json",requestId);return;}
            if(!checkOrigin(req,res,requestId,"/auth/login".equals(path)||"/auth/bootstrap".equals(path)))return;
            JsonNode body=authBody(req);if(body==null||!body.isObject())throw new IllegalArgumentException("A JSON object is required");
            if("/auth/bootstrap".equals(path)) {Map<String,Object> user=runtime.auth.bootstrap(text(body,"token"),text(body,"loginId"),text(body,"displayName"),text(body,"password"),req.getRemoteAddr());runtime.store.audit((String)user.get("loginId"),"BOOTSTRAP",null,null,"SUCCESS");json(res,201,Map.of("user",user,"requestId",requestId));return;}
            if("/auth/login".equals(path)) {runtime.auth.logout(req);Map<String,Object> session=runtime.auth.login(text(body,"loginId"),text(body,"password"),req.getRemoteAddr());String token=(String)session.get("token");setSessionCookie(res,req,token,AuthService.ABSOLUTE_MILLIS/1000);runtime.store.audit((String)((Map<?,?>)session.get("user")).get("loginId"),"LOGIN",null,null,"SUCCESS");json(res,200,Map.of("user",session.get("user"),"requestId",requestId));return;}
            if("/auth/logout".equals(path)){String user=principal(req);runtime.auth.logout(req);expireSessionCookie(res,req);if(user!=null)runtime.store.audit(user,"LOGOUT",null,null,"SUCCESS");json(res,200,Map.of("loggedOut",true,"requestId",requestId));return;}
            if("/auth/password".equals(path)){String user=principal(req);runtime.auth.changePassword(user,text(body,"currentPassword"),text(body,"newPassword"),req.getRemoteAddr());expireSessionCookie(res,req);runtime.store.audit(user,"PASSWORD_CHANGE",null,null,"SUCCESS");json(res,200,Map.of("updated",true,"requestId",requestId));return;}
            if(path.matches("/auth/users/[^/]+/enable")){if(!requireAdmin(req,res,requestId))return;String target=path.split("/")[3];runtime.auth.enable(target);runtime.store.audit(principal(req),"USER_ENABLE",null,null,target);json(res,200,Map.of("enabled",true,"requestId",requestId));return;}
            if("/auth/users".equals(path)){if(!requireAdmin(req,res,requestId))return;String target=text(body,"loginId");runtime.auth.createUser(target,text(body,"displayName"),text(body,"password"),text(body,"role"));runtime.store.audit(principal(req),"USER_CREATE",null,null,target);json(res,201,Map.of("user",runtime.auth.safeUser(runtime.store.authUser(AuthService.normalize(target))),"requestId",requestId));return;}
            if(path.matches("/auth/users/[^/]+/password")){if(!requireAdmin(req,res,requestId))return;String target=path.split("/")[3];runtime.auth.password(target,text(body,"password"));runtime.store.audit(principal(req),"PASSWORD_RESET",null,null,target);json(res,200,Map.of("updated",true,"requestId",requestId));return;}
            error(res,404,"ATT-SERVER-NOT-FOUND","Authentication resource was not found",requestId);
        }catch(AuthService.AuthFailure failure){String action="/auth/login".equals(path)?"LOGIN":"/auth/bootstrap".equals(path)?"BOOTSTRAP":"AUTH_CHANGE";try{runtime.store.audit("anonymous",action,null,null,failure.code);}catch(Exception ignored){}error(res,failure.status,failure.code,"Authentication request could not be completed",requestId);}
         catch(IllegalArgumentException failure){error(res,400,"ATT-SERVER-INVALID-REQUEST",safeDetail(failure),requestId);}
         catch(Exception failure){error(res,500,"ATT-SERVER-REQUEST-FAILED","The authentication request could not be completed",requestId);}
    }
    private void authDelete(HttpServletRequest req,HttpServletResponse res,String path,String requestId)throws IOException {
        if(!runtime.auth.local(runtime.config)){error(res,404,"ATT-SERVER-NOT-FOUND","Authentication resource was not found",requestId);return;}
        if(!path.matches("/auth/users/[^/]+")){error(res,404,"ATT-SERVER-NOT-FOUND","Authentication resource was not found",requestId);return;}
        if(!checkOrigin(req,res,requestId,false))return;
        if(!requireAdmin(req,res,requestId))return;
        try{String target=path.substring("/auth/users/".length());runtime.auth.disable(target);runtime.store.audit(principal(req),"USER_DISABLE",null,null,target);json(res,200,Map.of("disabled",true,"requestId",requestId));}
        catch(AuthService.AuthFailure e){error(res,e.status,e.code,"Authentication request could not be completed",requestId);}
        catch(IllegalArgumentException e){error(res,404,"ATT-SERVER-NOT-FOUND","User was not found",requestId);}
        catch(Exception e){error(res,500,"ATT-SERVER-REQUEST-FAILED","The authentication request could not be completed",requestId);}
    }
    private boolean requireAdmin(HttpServletRequest req,HttpServletResponse res,String requestId)throws IOException {
        String login=principal(req);if(login==null){error(res,401,"ATT-SERVER-AUTHENTICATION-REQUIRED","Authentication is required",requestId);return false;}
        try{Map<String,Object> user=runtime.store.authUser(login);if(user==null||!Boolean.TRUE.equals(user.get("active"))||!"ADMIN".equals(user.get("role"))){error(res,403,"ATT-SERVER-FORBIDDEN","Administrator access is required",requestId);return false;}return true;}
        catch(Exception failure){error(res,500,"ATT-SERVER-REQUEST-FAILED","The authentication request could not be completed",requestId);return false;}
    }
    private boolean requireSystemAdmin(HttpServletRequest req,HttpServletResponse res,String requestId)throws IOException {
        String login=principal(req);
        if(login==null){error(res,401,"ATT-SERVER-AUTHENTICATION-REQUIRED","Authentication is required",requestId);return false;}
        try {
            if(systemAdminCapability(req,login))return true;
            error(res,403,"ATT-SERVER-FORBIDDEN","System administrator access is required",requestId);return false;
        } catch(Exception failure){error(res,500,"ATT-SERVER-REQUEST-FAILED","The authorization request could not be completed",requestId);return false;}
    }
    private boolean requireMonitoringRead(HttpServletRequest req,HttpServletResponse res,String requestId)throws IOException {
        String login=principal(req);
        if(login==null||RequestIdentity.ANONYMOUS.equals(login)){
            error(res,401,"ATT-SERVER-AUTHENTICATION-REQUIRED","Authentication is required",requestId);return false;
        }
        try {
            if(runtime.auth.local(runtime.config)) {
                Map<String,Object> user=runtime.store.authUser(login);
                if(user!=null&&Boolean.TRUE.equals(user.get("active"))&&Set.of("USER","ADMIN").contains(user.get("role")))return true;
            } else if(systemAdminCapability(req,login)||operatorCapability(req,login))return true;
            error(res,403,"ATT-SERVER-FORBIDDEN","Monitoring access is required",requestId);return false;
        } catch(Exception failure){error(res,500,"ATT-SERVER-REQUEST-FAILED","The authorization request could not be completed",requestId);return false;}
    }
    private boolean requireSutMetricsReadAccess(HttpServletRequest req,HttpServletResponse res,String requestId,String login)throws IOException {
        if(login==null||RequestIdentity.ANONYMOUS.equals(login)){
            error(res,401,"ATT-SERVER-AUTHENTICATION-REQUIRED","Authentication is required",requestId);return false;
        }
        try {
            if(systemAdminCapability(req,login)||operatorCapability(req,login))return true;
            if(runtime.auth.local(runtime.config)) {
                Map<String,Object> user=runtime.store.authUser(login);
                if(user!=null&&Boolean.TRUE.equals(user.get("active"))&&"USER".equals(user.get("role")))return true;
            }
            error(res,403,"ATT-SERVER-FORBIDDEN","SUT Metrics access is not authorized",requestId);return false;
        } catch(Exception failure){error(res,500,"ATT-SERVER-REQUEST-FAILED","The authorization request could not be completed",requestId);return false;}
    }
    private boolean requireOperator(HttpServletRequest req,HttpServletResponse res,String requestId)throws IOException {
        if(!runtime.config.scheduling.enabled&&loadSchedulePath(path(req))) {error(res,404,"ATT-SERVER-NOT-FOUND","API resource was not found",requestId);return false;}
        String login=principal(req);
        if(login==null){error(res,401,"ATT-SERVER-AUTHENTICATION-REQUIRED","Authentication is required",requestId);return false;}
        try {
            if(operatorCapability(req,login))return true;
            error(res,403,"ATT-SERVER-OPERATIONS-REQUIRED","An active USER account with operational access is required",requestId);return false;
        } catch(Exception failure){error(res,500,"ATT-SERVER-REQUEST-FAILED","The authorization request could not be completed",requestId);return false;}
    }
    private boolean requireSystemSettingsWrite(HttpServletRequest req,HttpServletResponse res,String requestId)throws IOException {
        String login=principalExact(req);
        if(login==null||RequestIdentity.ANONYMOUS.equals(login)){
            error(res,401,"ATT-SERVER-AUTHENTICATION-REQUIRED","Authentication is required",requestId);return false;
        }
        try {
            if(systemSettingsWriteCapability(req,login))return true;
            error(res,403,"ATT-SERVER-FORBIDDEN","SYSTEM_SETTINGS_WRITE is required",requestId);return false;
        } catch(Exception failure){error(res,500,"ATT-SERVER-REQUEST-FAILED","The authorization request could not be completed",requestId);return false;}
    }
    private boolean requireSharedConfigurationRead(HttpServletRequest req,HttpServletResponse res,String requestId)throws IOException {
        String login=principal(req);
        if(login==null){error(res,401,"ATT-SERVER-AUTHENTICATION-REQUIRED","Authentication is required",requestId);return false;}
        try {
            if(operatorCapability(req,login)||systemSettingsWriteCapability(req,login))return true;
            error(res,403,"ATT-SERVER-FORBIDDEN","Configuration inspection access is required",requestId);return false;
        } catch(Exception failure){error(res,500,"ATT-SERVER-REQUEST-FAILED","The authorization request could not be completed",requestId);return false;}
    }
    private boolean systemSettingsWriteCapability(HttpServletRequest req,String login)throws Exception {
        boolean admin=login!=null&&!RequestIdentity.ANONYMOUS.equals(login)&&systemAdminCapability(req,login);
        return SourceAuthorizationPolicy.canWriteSystemSettings(runtime.config.authenticationRequired,admin);
    }
    private boolean systemAdminCapability(HttpServletRequest req,String login)throws Exception {
        if(runtime.auth.local(runtime.config)) {
            Map<String,Object> user=runtime.store.authUser(login);
            return user!=null&&Boolean.TRUE.equals(user.get("active"))&&"ADMIN".equals(user.get("role"));
        }
        return !RequestIdentity.ANONYMOUS.equals(login)&&req.isUserInRole(runtime.config.authorization.adminRole);
    }
    private boolean operatorCapability(HttpServletRequest req,String login)throws Exception {
        if(runtime.auth.local(runtime.config))return runtime.isActiveUserOperator(login);
        if(RequestIdentity.ANONYMOUS.equals(login))return !runtime.config.authenticationRequired&&runtime.config.authorization.allowAnonymousOperations;
        return !req.isUserInRole(runtime.config.authorization.adminRole)&&req.isUserInRole(runtime.config.authorization.userRole);
    }
    private JsonNode authBody(HttpServletRequest req)throws IOException {byte[] bytes=req.getInputStream().readNBytes(Math.min(runtime.config.maxRequestBytes,65536)+1);if(bytes.length>Math.min(runtime.config.maxRequestBytes,65536))throw new IllegalArgumentException("Authentication request body is too large");try{return ServerRuntime.JSON.readTree(bytes);}catch(JsonProcessingException e){throw new IllegalArgumentException("Request body is not valid JSON");}}
    private JsonNode readSutMetricsBody(HttpServletRequest req)throws IOException {
        if(!isJson(req.getContentType()))throw new IllegalArgumentException("Content-Type must be application/json");
        int limit=Math.min(runtime.config.maxRequestBytes,1024*1024);
        byte[] bytes=req.getInputStream().readNBytes(limit+1);
        if(bytes.length>limit)throw new SutMetricsRequestTooLargeException();
        try {
            JsonNode body=ServerRuntime.JSON.readTree(bytes);
            if(body==null||!body.isObject())throw new IllegalArgumentException("A JSON object is required");
            return body;
        } catch(JsonProcessingException malformed){throw new IllegalArgumentException("Request body is not valid JSON");}
    }
    private static String text(JsonNode body,String name){JsonNode value=body.get(name);if(value==null||!value.isTextual())throw new IllegalArgumentException(name+" must be text");return value.asText();}
    private static boolean secureLocalAuthTransport(HttpServletRequest req){if(req.isSecure())return true;try{return java.net.InetAddress.getByName(req.getRemoteAddr()).isLoopbackAddress();}catch(Exception invalid){return false;}}
    private static boolean containsPasswordSubmission(String path) {
        return "/auth/login".equals(path) || "/auth/bootstrap".equals(path) || "/auth/password".equals(path)
                || "/auth/users".equals(path) || path.matches("/auth/users/[^/]+/password");
    }
    private static void setSessionCookie(HttpServletResponse res,HttpServletRequest req,String token,long maxAge){String path=req.getContextPath().isEmpty()?"/":req.getContextPath()+"/";res.addHeader("Set-Cookie",AuthService.COOKIE+"="+token+"; Path="+path+"; Max-Age="+maxAge+"; HttpOnly; SameSite=Lax"+(req.isSecure()?"; Secure":""));}
    private static void expireSessionCookie(HttpServletResponse res,HttpServletRequest req){String path=req.getContextPath().isEmpty()?"/":req.getContextPath()+"/";res.addHeader("Set-Cookie",AuthService.COOKIE+"=; Path="+path+"; Max-Age=0; HttpOnly; SameSite=Lax"+(req.isSecure()?"; Secure":""));}

    private void scheduleGet(HttpServletRequest req,HttpServletResponse res,String path,String requestId)throws IOException {
        String principal=principal(req);if(principal==null){error(res,401,"ATT-SERVER-AUTHENTICATION-REQUIRED","An authenticated Servlet Principal is required",requestId);return;}
        if(!requireOperator(req,res,requestId))return;
        try {
            String[] parts=path.split("/");
            if(parts.length==2){String type=req.getParameter("executionType"),packageId=req.getParameter("packageId"),environment=req.getParameter("environment"),environmentDefault=req.getParameter("environmentDefault");if(type!=null&&!List.of("run","load").contains(type))throw new IllegalArgumentException("executionType must be run or load");
                if((packageId!=null&&packageId.length()>64)||(environment!=null&&environment.length()>128))throw new IllegalArgumentException("Invalid Schedule filter");
                if(environmentDefault!=null&&!List.of("true","false").contains(environmentDefault))throw new IllegalArgumentException("Invalid Schedule environmentDefault filter");
                if("true".equals(environmentDefault)&&environment!=null&&!environment.isEmpty())throw new IllegalArgumentException("Schedule environment filters cannot be combined");
                json(res,200,Map.of("items",runtime.loadSchedules().stream().filter(schedule->type==null||type.equals("load".equals(schedule.effectiveJobType())?"load":"run"))
                    .filter(schedule->packageId==null||packageId.isEmpty()||packageId.equals(schedule.packageId))
                    .filter(schedule->environment==null||environment.isEmpty()||environment.equals(schedule.environment))
                    .filter(schedule->!"true".equals(environmentDefault)||schedule.environment==null||schedule.environment.isEmpty())
                    .map(schedule->runtime.loadScheduleListView(schedule,principal)).toList(),"requestId",requestId));return;}
            String id=parts[2];
            if(parts.length==3){LoadSchedule item=runtime.loadSchedule(id);Map<String,Object> view=runtime.loadScheduleView(item,principal);view.put("requestId",requestId);json(res,200,view);return;}
            if(parts.length==4&&"executions".equals(parts[3])){int limit=parseScheduleLimit(req.getParameter("limit"));json(res,200,Map.of("items",runtime.loadScheduleExecutions(id,limit),"scheduleId",id,"requestId",requestId));return;}
            error(res,404,"ATT-SERVER-NOT-FOUND","API resource was not found",requestId);
        } catch(ServerRuntime.NotFoundException e){error(res,404,"ATT-SERVER-NOT-FOUND","API resource was not found",requestId);}
          catch(ServerRuntime.DraftValidationException e){error(res,400,"ATT-SERVER-INVALID-REQUEST",e.getMessage(),requestId,e.diagnostics);}
          catch(ServerRuntime.SavedScenarioConflictException e){error(res,409,"ATT-SAVED-SCENARIO-CHANGED","Saved Scenario changed; review and validate it again",requestId);}
          catch(ServerRuntime.StaleDraftException e){error(res,409,"ATT-SERVER-DRAFT-STALE","The validated execution draft expired or changed; validate it again",requestId);}
          catch(ServerRuntime.InspectionCapacityException e){error(res,503,"ATT-SERVER-INSPECTION-CAPACITY","Package inspection capacity is full; retry shortly",requestId);}
          catch(ServerRuntime.InspectionTimeoutException e){error(res,504,"ATT-SERVER-INSPECTION-TIMEOUT","Package inspection exceeded its time limit",requestId);}
          catch(ServerRuntime.InspectionResponseTooLargeException e){error(res,413,"ATT-SERVER-INSPECTION-RESPONSE-TOO-LARGE","Package inspection response exceeded the configured limit",requestId);}
          catch(ServerRuntime.InspectionConfigurationException e){error(res,422,"ATT-CFG-001",e.summary(),requestId,e.diagnostics);}
          catch(PackageConfigurationPolicy.EnvironmentDeniedException e){error(res,403,"ATT-PACKAGE-ENVIRONMENT-DENIED",safeDetail(e),requestId);}
          catch(IllegalArgumentException e){error(res,400,"ATT-SERVER-INVALID-REQUEST",safeDetail(e),requestId);}
          catch(Exception e){error(res,500,"ATT-SERVER-REQUEST-FAILED","The schedule request could not be completed",requestId);getServletContext().log("ATT Server schedule read failed id="+requestId,e);}
    }

    private void schedulePost(HttpServletRequest req,HttpServletResponse res,String path,String requestId,String principal)throws IOException {
        if(!requireOperator(req,res,requestId))return;
        if(!checkOrigin(req,res,requestId,false))return;
        String[] parts=path.split("/");
        try {
            if(parts.length==2){JsonNode body=scheduleBody(req,res,requestId);if(body==null)return;LoadSchedule item=runtime.createLoadSchedule(body,principal,requestId);res.setHeader("Location",req.getContextPath()+"/api/v1/load-schedules/"+item.id);Map<String,Object> view=runtime.loadScheduleView(item,principal);view.put("requestId",requestId);json(res,201,view);return;}
            if(parts.length==3&&"preview".equals(parts[2])){JsonNode body=scheduleBody(req,res,requestId);if(body==null)return;Map<String,Object> preview=new LinkedHashMap<>(runtime.previewLoadSchedule(body));preview.put("requestId",requestId);json(res,200,preview);return;}
            if(parts.length==4&&"execution-draft".equals(parts[3])){JsonNode body=scheduleBody(req,res,requestId);if(body==null)return;Map<String,Object> review=runtime.createScheduleExecutionDraft(parts[2],body,principal);review.put("requestId",requestId);json(res,201,review);return;}
            if(parts.length==4&&"trigger".equals(parts[3])){Map<String,Object> result=runtime.triggerLoadSchedule(parts[2],principal);result.put("requestId",requestId);json(res,202,result);return;}
            if(parts.length==4&&("pause".equals(parts[3])||"resume".equals(parts[3]))) {
                LoadSchedule item=runtime.setLoadScheduleEnabled(parts[2],"resume".equals(parts[3]),principal);Map<String,Object> view=runtime.loadScheduleView(item,principal);view.put("requestId",requestId);json(res,200,view);return;
            }
            error(res,404,"ATT-SERVER-NOT-FOUND","API resource was not found",requestId);
        } catch(ServerRuntime.NotFoundException e){error(res,404,"ATT-SERVER-NOT-FOUND","API resource was not found",requestId);}
          catch(ServerRuntime.SubmissionFailureException e){error(res,e.status,e.code,e.summary,requestId);}
          catch(ServerRuntime.JobConflictException e){error(res,409,e.code,safeDetail(new IllegalArgumentException(e.getMessage())),requestId);}
          catch(ServerRuntime.ScheduleConflictException e){error(res,409,"ATT-SERVER-SCHEDULE-CHANGED","The schedule changed; reload it and retry",requestId);}
          catch(ServerRuntime.ScheduleSourceChangedException e){error(res,409,"ATT-SERVER-SCHEDULE-SOURCE-CHANGED","package-revision-changed",requestId);}
          catch(ServerRuntime.DraftValidationException e){error(res,400,"ATT-SERVER-INVALID-REQUEST",e.getMessage(),requestId,e.diagnostics);}
          catch(ServerRuntime.SavedScenarioConflictException e){error(res,409,"ATT-SAVED-SCENARIO-CHANGED","Saved Scenario changed; review and validate it again",requestId);}
          catch(ServerRuntime.StaleDraftException e){error(res,409,"ATT-SERVER-DRAFT-STALE","The validated execution draft expired or changed; validate it again",requestId);}
          catch(ServerRuntime.DraftCapacityException e){error(res,429,"ATT-SERVER-DRAFT-CAPACITY","Draft capacity is full; retry later",requestId);}
          catch(ServerRuntime.InspectionCapacityException e){error(res,503,"ATT-SERVER-INSPECTION-CAPACITY","Package inspection capacity is full; retry shortly",requestId);}
          catch(ServerRuntime.InspectionTimeoutException e){error(res,504,"ATT-SERVER-INSPECTION-TIMEOUT","Package inspection exceeded its time limit",requestId);}
          catch(ServerRuntime.InspectionResponseTooLargeException e){error(res,413,"ATT-SERVER-INSPECTION-RESPONSE-TOO-LARGE","Package inspection response exceeded the configured limit",requestId);}
          catch(ServerRuntime.InspectionConfigurationException e){error(res,422,"ATT-CFG-001",e.summary(),requestId,e.diagnostics);}
          catch(PackageConfigurationPolicy.EnvironmentDeniedException e){error(res,403,"ATT-PACKAGE-ENVIRONMENT-DENIED",safeDetail(e),requestId);}
          catch(IllegalArgumentException e){error(res,400,"ATT-SERVER-INVALID-REQUEST",safeDetail(e),requestId);}
          catch(Exception e){error(res,500,"ATT-SERVER-REQUEST-FAILED","The schedule request could not be completed",requestId);getServletContext().log("ATT Server schedule action failed id="+requestId,e);}
    }

    private void schedulePatch(HttpServletRequest req,HttpServletResponse res)throws IOException {
        String requestId=requestId(req,res),path=path(req),principal=principal(req);
        if(!loadSchedulePath(path)){error(res,404,"ATT-SERVER-NOT-FOUND","API resource was not found",requestId);return;}
        if(principal==null){error(res,401,"ATT-SERVER-AUTHENTICATION-REQUIRED","An authenticated Servlet Principal is required",requestId);return;}
        if(!requireOperator(req,res,requestId))return;
        if(!checkOrigin(req,res,requestId,false))return;
        String[] parts=path.split("/");if(parts.length!=3&&(parts.length!=4||!"execution".equals(parts[3]))){error(res,404,"ATT-SERVER-NOT-FOUND","API resource was not found",requestId);return;}
        JsonNode body=scheduleBody(req,res,requestId);if(body==null)return;
        try{LoadSchedule item=parts.length==4?runtime.replaceScheduleExecution(parts[2],body,principal):runtime.updateLoadSchedule(parts[2],body,principal);Map<String,Object> view=runtime.loadScheduleView(item,principal);view.put("requestId",requestId);json(res,200,view);}
        catch(ServerRuntime.NotFoundException e){error(res,404,"ATT-SERVER-NOT-FOUND","API resource was not found",requestId);}
        catch(ServerRuntime.SubmissionFailureException e){error(res,e.status,e.code,e.summary,requestId);}
        catch(ServerRuntime.JobConflictException e){error(res,409,e.code,safeDetail(new IllegalArgumentException(e.getMessage())),requestId);}
        catch(ServerRuntime.ScheduleSourceChangedException e){error(res,409,"ATT-SERVER-SCHEDULE-SOURCE-CHANGED","package-revision-changed",requestId);}
        catch(ServerRuntime.ScheduleConflictException e){error(res,409,"ATT-SERVER-SCHEDULE-CHANGED","The schedule changed while it was being edited; reload it and retry",requestId);}
        catch(ServerRuntime.StaleDraftException|ServerRuntime.StaleCursorException e){error(res,409,"ATT-SERVER-DRAFT-STALE","The validated draft or package changed; validate it again",requestId);}
        catch(ServerRuntime.DraftValidationException e){error(res,400,"ATT-SERVER-INVALID-REQUEST",e.getMessage(),requestId,e.diagnostics);}
        catch(ServerRuntime.InspectionCapacityException e){error(res,503,"ATT-SERVER-INSPECTION-CAPACITY","Package inspection capacity is full; retry shortly",requestId);}
        catch(ServerRuntime.InspectionTimeoutException e){error(res,504,"ATT-SERVER-INSPECTION-TIMEOUT","Package inspection exceeded its time limit",requestId);}
        catch(ServerRuntime.InspectionResponseTooLargeException e){error(res,413,"ATT-SERVER-INSPECTION-RESPONSE-TOO-LARGE","Package inspection response exceeded the configured limit",requestId);}
        catch(PackageConfigurationPolicy.EnvironmentDeniedException e){error(res,403,"ATT-PACKAGE-ENVIRONMENT-DENIED",safeDetail(e),requestId);}
          catch(IllegalArgumentException e){error(res,400,"ATT-SERVER-INVALID-REQUEST",safeDetail(e),requestId);}
        catch(Exception e){error(res,500,"ATT-SERVER-REQUEST-FAILED","The schedule could not be updated",requestId);getServletContext().log("ATT Server schedule update failed id="+requestId,e);}
    }

    private void scheduleDelete(HttpServletRequest req,HttpServletResponse res,String path,String requestId,String principal)throws IOException {
        if(!requireOperator(req,res,requestId))return;
        if(!checkOrigin(req,res,requestId,false))return;
        String[] parts=path.split("/");if(parts.length!=3){error(res,404,"ATT-SERVER-NOT-FOUND","API resource was not found",requestId);return;}
        try{runtime.deleteLoadSchedule(parts[2],principal);json(res,200,Map.of("scheduleId",parts[2],"status","DELETED","requestId",requestId));}
        catch(ServerRuntime.NotFoundException e){error(res,404,"ATT-SERVER-NOT-FOUND","API resource was not found",requestId);}
        catch(Exception e){error(res,500,"ATT-SERVER-REQUEST-FAILED","The schedule could not be deleted",requestId);getServletContext().log("ATT Server schedule delete failed id="+requestId,e);}
    }

    private JsonNode scheduleBody(HttpServletRequest req,HttpServletResponse res,String requestId)throws IOException {
        if(!isJson(req.getContentType())){error(res,415,"ATT-SERVER-UNSUPPORTED-MEDIA-TYPE","Content-Type must be application/json",requestId);return null;}
        byte[] body=req.getInputStream().readNBytes(runtime.config.maxRequestBytes+1);
        if(body.length>runtime.config.maxRequestBytes){error(res,413,"ATT-SERVER-REQUEST-TOO-LARGE","Request body exceeds the configured size limit",requestId);return null;}
        JsonNode parsed;try{parsed=ServerRuntime.JSON.readTree(body);}catch(JsonProcessingException malformed){error(res,400,"ATT-SERVER-INVALID-REQUEST","Request body is not valid JSON",requestId);return null;}
        if(parsed==null||!parsed.isObject()){error(res,400,"ATT-SERVER-INVALID-REQUEST","A JSON object is required",requestId);return null;}return parsed;
    }

    private static int parseScheduleLimit(String raw){if(raw==null||raw.isBlank())return 100;if(!raw.matches("[0-9]{1,3}"))throw new IllegalArgumentException("limit must be between 1 and 500");int limit=Integer.parseInt(raw);if(limit<1||limit>500)throw new IllegalArgumentException("limit must be between 1 and 500");return limit;}
    private static boolean savedLoadScenarioPath(String path) {
        return path.matches("/saved-load-scenarios(?:/LS[A-F0-9]{32}(?:/(?:validate|duplicate))?)?");
    }
    private void savedLoadScenarioAction(HttpServletRequest req,HttpServletResponse res,String path,String requestId,String principal) throws IOException {
        if(principal==null||RequestIdentity.ANONYMOUS.equals(principal)){error(res,401,"ATT-SERVER-AUTHENTICATION-REQUIRED","Authentication is required",requestId);return;}
        if(!requireOperator(req,res,requestId))return;
        String method=req.getMethod().toUpperCase(java.util.Locale.ROOT);String[] parts=path.split("/");
        if(!"GET".equals(method)&&!checkOrigin(req,res,requestId,false))return;
        try {
            res.setHeader("Cache-Control","private, no-store");
            if("GET".equals(method)&&parts.length==2) {
                int limit=req.getParameter("limit")==null?50:parseLimit(req.getParameter("limit")),offset=parseOffset(req.getParameter("offset"));
                List<Map<String,Object>> items=runtime.savedLoadScenarios(principal,limit,offset);
                Map<String,Object> view=new LinkedHashMap<>();view.put("items",items);view.put("offset",offset);view.put("limit",limit);
                view.put("nextOffset",items.size()==limit?offset+limit:null);view.put("requestId",requestId);json(res,200,view);return;
            }
            if("GET".equals(method)&&parts.length==3) {Map<String,Object> view=runtime.getSavedLoadScenario(parts[2],principal);view.put("requestId",requestId);json(res,200,view);return;}
            JsonNode body=scheduleBody(req,res,requestId);if(body==null)return;
            Map<String,Object> result;
            if("POST".equals(method)&&parts.length==2) {result=runtime.saveLoadScenario(body,principal);res.setHeader("Location",req.getContextPath()+"/api/v1/saved-load-scenarios/"+result.get("id"));result.put("requestId",requestId);json(res,201,result);return;}
            if("PATCH".equals(method)&&parts.length==3) {result=runtime.updateSavedLoadScenario(parts[2],body,principal);result.put("requestId",requestId);json(res,200,result);return;}
            if(parts.length==4&&"POST".equals(method)&&("validate".equals(parts[3])||"duplicate".equals(parts[3]))) {
                if(body.size()!=1||!body.has("expectedRevision"))throw new IllegalArgumentException("Only expectedRevision is permitted");
                long revision=ServerRuntime.savedScenarioRevision(body);
                result="validate".equals(parts[3])?runtime.validateSavedLoadScenario(parts[2],revision,principal):runtime.duplicateSavedLoadScenario(parts[2],revision,principal);
                result.put("requestId",requestId);json(res,201,result);return;
            }
            if("DELETE".equals(method)&&parts.length==3) {
                if(body.size()!=1||!body.has("expectedRevision"))throw new IllegalArgumentException("Only expectedRevision is permitted");
                runtime.deleteSavedLoadScenario(parts[2],ServerRuntime.savedScenarioRevision(body),principal);
                json(res,200,Map.of("id",parts[2],"status","DELETED","requestId",requestId));return;
            }
            error(res,404,"ATT-SERVER-NOT-FOUND","API resource was not found",requestId);
        } catch(ServerRuntime.NotFoundException e){error(res,404,"ATT-SERVER-NOT-FOUND","API resource was not found",requestId);}
          catch(ServerRuntime.SavedScenarioConflictException|ServerRuntime.StaleDraftException e){error(res,409,"ATT-SAVED-SCENARIO-CHANGED","Saved Scenario or draft changed; review and validate it again",requestId);}
          catch(ServerRuntime.StaleCursorException e){error(res,409,"ATT-SERVER-DRAFT-STALE","Package content changed; validate again",requestId);}
          catch(ServerRuntime.DraftValidationException e){error(res,400,"ATT-SERVER-INVALID-REQUEST",e.getMessage(),requestId,e.diagnostics);}
          catch(ServerRuntime.InlineLoadDisabledException e){error(res,403,"ATT-SERVER-INLINE-LOAD-DISABLED","Browser-submitted Load is disabled by Server configuration",requestId);}
          catch(ServerRuntime.InlineLoadLimitException e){error(res,400,"ATT-SERVER-INLINE-LOAD-LIMIT",safeDetail(e),requestId);}
          catch(ServerRuntime.DraftCapacityException e){error(res,429,"ATT-SERVER-DRAFT-CAPACITY","Draft capacity is full; retry later",requestId);}
          catch(ServerRuntime.InspectionCapacityException e){error(res,503,"ATT-SERVER-INSPECTION-CAPACITY","Package inspection capacity is full",requestId);}
          catch(ServerRuntime.InspectionTimeoutException e){error(res,504,"ATT-SERVER-INSPECTION-TIMEOUT","Package inspection exceeded its time limit",requestId);}
          catch(PackageConfigurationPolicy.EnvironmentDeniedException e){error(res,403,"ATT-PACKAGE-ENVIRONMENT-DENIED",safeDetail(e),requestId);}
          catch(ResourcePageLimitException e){error(res,400,"ATT-RESOURCE-LIMIT","Invalid page size",requestId);}
          catch(IllegalArgumentException e){error(res,400,"ATT-SERVER-INVALID-REQUEST",safeDetail(e),requestId);}
          catch(Exception e){error(res,500,"ATT-SERVER-REQUEST-FAILED","Saved Scenario request could not be completed",requestId);getServletContext().log("Saved Scenario request failed id="+requestId,e);}
    }

    private static boolean loadSchedulePath(String path){return path.matches("/(?:load-schedules|schedules)(?:/[^/]+(?:/(?:executions|trigger|pause|resume|execution-draft|execution))?)?");}

    private void sse(HttpServletRequest req,HttpServletResponse res,String jobId) throws IOException {
        String sessionHash=null;Object localSession=req.getAttribute(AuthService.SESSION);if(localSession instanceof Map<?,?> session&&session.get("tokenHash") instanceof String hash)sessionHash=hash;
        String last=req.getHeader("Last-Event-ID");long cursor=0;
        if(last!=null&&!last.isBlank())try{cursor=Long.parseLong(last);}catch(NumberFormatException e){error(res,400,"ATT-SERVER-INVALID-LAST-EVENT-ID","Last-Event-ID must be a non-negative integer",requestId(req,res));return;}
        if(cursor<0){error(res,400,"ATT-SERVER-INVALID-LAST-EVENT-ID","Last-Event-ID must be a non-negative integer",requestId(req,res));return;}
        JobEvents events;Path packageRoot;Path outputDirectory;try{events=runtime.events(jobId);packageRoot=runtime.packageRootForJob(jobId);outputDirectory=runtime.outputDirectoryForJob(jobId);}catch(ServerRuntime.NotFoundException missing){error(res,404,"ATT-SERVER-NOT-FOUND","API resource was not found",requestId(req,res));return;}catch(Exception e){error(res,500,"ATT-SERVER-REQUEST-FAILED","The event journal is unavailable",requestId(req,res));return;}
        if(!runtime.streamSlots.tryAcquire()){error(res,503,"ATT-SERVER-STREAM-CAPACITY","SSE observer capacity is full",requestId(req,res));return;}
        boolean handedOff=false;
        try {
            AsyncContext async=req.startAsync();async.setTimeout(0);final long start=cursor;
            res.setStatus(200);res.setCharacterEncoding("UTF-8");res.setContentType("text/event-stream");res.setHeader("Cache-Control","no-cache, no-transform");res.setHeader("X-Accel-Buffering","no");
            String activeSessionHash=sessionHash;runtime.streams.execute(()->{try{stream(async,jobId,events,start,outputDirectory,packageRoot,activeSessionHash);}finally{runtime.streamSlots.release();}});handedOff=true;
        } catch(RejectedExecutionException full) {
            if(!res.isCommitted()){res.resetBuffer();error(res,503,"ATT-SERVER-STREAM-CAPACITY","SSE observer capacity is full",requestId(req,res));}
            if(req.isAsyncStarted())req.getAsyncContext().complete();
        } finally {if(!handedOff)runtime.streamSlots.release();}
    }
    private void stream(AsyncContext async,String jobId,JobEvents journal,long cursor,Path outputDirectory,Path packageRoot,String sessionHash){
        long lastWrite=System.nanoTime();String lastJournalNotice=null;java.util.concurrent.ArrayBlockingQueue<Boolean> wakeup=new java.util.concurrent.ArrayBlockingQueue<>(1);
        AutoCloseable subscription=journal.listen(event->wakeup.offer(Boolean.TRUE));wakeup.offer(Boolean.TRUE);
        try(PrintWriter out=async.getResponse().getWriter()){
            while(true){
                wakeup.poll(15,TimeUnit.SECONDS);
                if(sessionHash!=null&&!runtime.auth.sessionStillValid(sessionHash))break;
                Map<String,Object> journalNotice=journal.diagnostic();
                if(journalNotice!=null) {
                    String fingerprint=journalNotice.get("code")+"|"+journalNotice.get("journalPersistence")+"|"+journalNotice.get("summary");
                    if(!fingerprint.equals(lastJournalNotice)) {
                        out.print("event: diagnostic\ndata: "+ServerRuntime.JSON.writeValueAsString(journalNotice)+"\n\n");
                        out.flush();if(out.checkError())return;lastWrite=System.nanoTime();lastJournalNotice=fingerprint;
                    }
                }
                List<Map<String,Object>> events=journal.after(cursor,100);
                for(Map<String,Object> event:events){long id=((Number)event.get("id")).longValue();Object projected=runtime.publicEventData(event.get("data"),outputDirectory,packageRoot);if(projected instanceof com.fasterxml.jackson.databind.node.ObjectNode node && journal.truncatedHistory() && id==journal.oldestId()){node.put("historyTruncated",true);node.set("historyLimit",ServerRuntime.JSON.valueToTree(att.server.api.LimitDiagnostic.create("ATT-JOURNAL-HISTORY-EVICTED","Earlier Job events are outside the retained journal window","server.maxEventsPerJob",runtime.config.maxEventsPerJob,journal.oldestId()-1,"server.eventJournal",att.server.api.LimitOutcome.HISTORY_EVICTED,"presentation","Use pagination or retained report artifacts for longer history",null)));}out.print("id: "+id+"\nevent: "+event.get("event")+"\ndata: "+ServerRuntime.JSON.writeValueAsString(projected)+"\n\n");cursor=id;}
                if(!events.isEmpty()){out.flush();if(out.checkError())return;lastWrite=System.nanoTime();}
                if(journal.hasMore(cursor)){wakeup.offer(Boolean.TRUE);continue;}
                if(runtime.terminal(jobId)&&!journal.hasMore(cursor)
                        &&(journal.resultDeliveredThrough(cursor)||journal.historyDegraded()))break;
                if(System.nanoTime()-lastWrite>TimeUnit.SECONDS.toNanos(15)){out.print(": keepalive\n\n");out.flush();if(out.checkError())return;lastWrite=System.nanoTime();}
            }
        }catch(Exception ignored){}finally{
            try{subscription.close();}catch(Exception ignored){}
            // A disconnected SSE client can make Tomcat enter COMPLETING before this worker exits.
            try{async.complete();}catch(IllegalStateException alreadyCompleting){}
        }
    }
    private void resourceGet(HttpServletRequest req,HttpServletResponse res,String path,String requestId,String principal)throws IOException {
        String[] parts=path.split("/");
        try {
            if(parts.length<4||!"packages".equals(parts[1])||parts[2].isEmpty()||!"resources".equals(parts[3]))throw new ServerRuntime.NotFoundException();
            String packageId=parts[2],action,kind=null,resourceId=null;String query=req.getParameter("query"),cursor=req.getParameter("cursor");int limit=parseLimit(req.getParameter("limit"));
            if(parts.length==4)action="list";
            else if(parts.length==5&&"files".equals(parts[4]))action="file-index";
            else if(parts.length==7&&"source".equals(parts[6])){action="source";kind=parts[4];resourceId=parts[5];}
            else if(parts.length==7&&"source-file".equals(parts[6])){action="source-file";kind=parts[4];resourceId=parts[5];query=req.getParameter("referenceId");}
            else if(parts.length==7&&"debug-form".equals(parts[6])){action="debug-form";kind=parts[4];resourceId=parts[5];}
            else if(parts.length==7&&"quick-load-form".equals(parts[6])){action="quick-load-form";kind=parts[4];resourceId=parts[5];}
            else if(parts.length==6){action="detail";kind=parts[4];resourceId=parts[5];}
            else throw new ServerRuntime.NotFoundException();
            if("list".equals(action)){kind=req.getParameter("type");resourceId=null;}
            if(resourceId!=null&&(resourceId.isEmpty()||resourceId.length()>512))throw new IllegalArgumentException("resourceId is invalid");
            String sourceOrigin="source-file".equals(action)?req.getParameter("origin"):null;
            String sort="list".equals(action)?req.getParameter("sort"):null;
            String direction="list".equals(action)?req.getParameter("direction"):null;
            Map<String,Object> result="debug-form".equals(action)
                    ?runtime.inspectDebugForm(packageId,kind,resourceId,req.getParameter("environment"),principal)
                    :"quick-load-form".equals(action)?runtime.inspectQuickLoadForm(packageId,kind,resourceId,req.getParameter("model"),req.getParameter("environment"),principal)
                    :runtime.inspectResource(packageId,action,kind,resourceId,query,limit,cursor,sort,direction,sourceOrigin,principal);
            Object cacheRevision=result.remove("_cacheRevision");
            if(cacheRevision instanceof String)res.setHeader("X-ATT-Inspection-Revision",(String)cacheRevision);
            res.setHeader("Cache-Control","no-store");
            if("file-index".equals(action)) {
                runtime.withPackageSourceAuthority(principal,
                        login->login!=null&&login.equals(principalExact(req))&&operatorCapability(req,login),()->{
                            boolean canEdit;
                            try {runtime.changeSetPublisher.requirePackageSourceEditor(packageId,principal);canEdit=true;}
                            catch(Exception deniedOrUnavailable) {canEdit=false;}
                            result.put("canEdit",Boolean.valueOf(canEdit));
                            ResourceInspection.FilePage response=ServerRuntime.JSON.convertValue(result,ResourceInspection.FilePage.class);
                            response.requestId=requestId;json(res,200,response);return null;
                        });
                return;
            }
            if("list".equals(action)) {
                ResourceInspection.Page response=ServerRuntime.JSON.convertValue(result,ResourceInspection.Page.class);
                response.requestId=requestId;json(res,200,response);
            } else if("detail".equals(action)) {
                ResourceInspection.Detail response=ServerRuntime.JSON.convertValue(result,ResourceInspection.Detail.class);
                response.requestId=requestId;json(res,200,response);
            } else if("debug-form".equals(action)) {
                DebugForm response=ServerRuntime.JSON.convertValue(result,DebugForm.class);response.requestId=requestId;json(res,200,response);
            } else if("quick-load-form".equals(action)) {
                QuickLoadForm response=ServerRuntime.JSON.convertValue(result,QuickLoadForm.class);response.requestId=requestId;json(res,200,response);
            } else {
                ResourceInspection.Source response=ServerRuntime.JSON.convertValue(result,ResourceInspection.Source.class);
                response.requestId=requestId;json(res,200,response);
            }
        } catch(ServerRuntime.NotFoundException e){throw e;}
          catch(ServerRuntime.StaleCursorException e){throw e;}
          catch(ServerRuntime.InspectionLimitException e){throw e;}
          catch(ServerRuntime.InspectionCapacityException e){throw e;}
          catch(ServerRuntime.InspectionTimeoutException e){throw e;}
          catch(ServerRuntime.InspectionResponseTooLargeException e){throw e;}
          catch(ServerRuntime.InspectionConfigurationException e){throw e;}
          catch(ServerRuntime.InspectionValidationException e){throw e;}
          catch(ServerRuntime.InlineLoadDisabledException e){throw e;}
          catch(IllegalArgumentException e){throw e;}
          catch(Exception e){throw new IOException(e);}
    }
    private void loadCatalogGet(HttpServletRequest req,HttpServletResponse res,String path,String requestId,String principal)throws IOException {
        String[] parts=path.split("/");
        try {
            if(parts.length<4||parts.length>5||!"packages".equals(parts[1])||parts[2].isEmpty()||!"load-catalog".equals(parts[3]))throw new ServerRuntime.NotFoundException();
            Map<String,Object> result;
            if(parts.length==5&&"source".equals(parts[4])) result=runtime.inspectLoadSource(parts[2],req.getParameter("resourceId"),principal);
            else if(parts.length==5&&"validate".equals(parts[4])) result=runtime.validateLoadCatalogScenario(parts[2],req.getParameter("resourceId"),req.getParameter("environment"),principal);
            else if(parts.length==5&&"detail".equals(parts[4])) result=runtime.inspectLoadCatalogDetail(parts[2],req.getParameter("resourceId"),principal);
            else if(parts.length==4) result=runtime.inspectLoadCatalog(parts[2],req.getParameter("query"),parseLimit(req.getParameter("limit")),req.getParameter("cursor"),principal);
            else throw new ServerRuntime.NotFoundException();
            Object cacheRevision=result.remove("_cacheRevision");
            if(cacheRevision instanceof String)res.setHeader("X-ATT-Inspection-Revision",(String)cacheRevision);
            res.setHeader("Cache-Control","no-store");result.put("requestId",requestId);json(res,200,result);
        } catch(ServerRuntime.NotFoundException e){throw e;}
          catch(ServerRuntime.StaleCursorException e){throw e;}
          catch(ServerRuntime.InspectionCapacityException e){throw e;}
          catch(ServerRuntime.InspectionTimeoutException e){throw e;}
          catch(ServerRuntime.InspectionResponseTooLargeException e){throw e;}
          catch(ServerRuntime.InspectionConfigurationException e){throw e;}
          catch(ServerRuntime.InspectionValidationException e){throw e;}
          catch(IllegalArgumentException e){throw e;}
          catch(Exception e){throw new IOException(e);}
    }
    private void configurationGet(HttpServletRequest req,HttpServletResponse res,String path,String requestId,String principal)throws IOException {
        boolean shared=path.equals("/configuration")||path.startsWith("/configuration/");
        // Reuse validation and response policy, never resolve a registered Package for shared views.
        String[] parts=(shared?"/packages/_/configuration"+path.substring("/configuration".length()):path).split("/");
        try {
            if(shared&&parts.length==5&&"declared".equals(parts[4]))parts=java.util.Arrays.copyOf(parts,4);
            if(shared&&parts.length>5)throw new ServerRuntime.NotFoundException();
            if(parts.length==7&&"packages".equals(parts[1])&&!parts[2].isEmpty()&&"configuration".equals(parts[3])
                    &&"testdata".equals(parts[4])&&"records".equals(parts[6])) {
                boolean previewGenerated=parseOptionalBoolean(req.getParameter("previewGenerated"),"previewGenerated");
                Map<String,Object> records=runtime.inspectTestdataRecords(parts[2],segment(path,5),req.getParameter("environment"),
                        parseOffset(req.getParameter("offset")),parseConfigurationLimit(req.getParameter("limit")),previewGenerated,principal);
                records.put("requestId",requestId);json(res,200,records);return;
            }
            if(parts.length<4||!"packages".equals(parts[1])||parts[2].isEmpty()||!"configuration".equals(parts[3]))throw new ServerRuntime.NotFoundException();
            String packageId=shared?"":parts[2],action;
            if(parts.length==4) {
                String view=req.getParameter("view");
                if(view!=null&&!"declared".equals(view))throw new IllegalArgumentException("view must be declared");
                action="declared";
            } else if(parts.length==5&&"effective".equals(parts[4])) action="effective";
            else if(parts.length==5&&"compare".equals(parts[4])) action="compare";
            else if(parts.length==7&&"testdata".equals(parts[4])&&"records".equals(parts[6])) action="testdata-records";
            else if(parts.length==5&&"files".equals(parts[4])) action="files";
            else if(parts.length==5&&"source".equals(parts[4])) action="source";
            else throw new ServerRuntime.NotFoundException();
            String environment="effective".equals(action)||"testdata-records".equals(action)?req.getParameter("environment"):"compare".equals(action)?req.getParameter("left"):null;
            String otherEnvironment="compare".equals(action)?req.getParameter("right"):null;
            String section="effective".equals(action)||"compare".equals(action)?req.getParameter("section"):
                    "testdata-records".equals(action)?parts[5]:null;
            boolean includeInherited="compare".equals(action)&&parseOptionalBoolean(req.getParameter("includeInherited"),"includeInherited");
            int offset=parseOffset(req.getParameter("offset"));
            int limit="declared".equals(action)||"source".equals(action)?0:parseConfigurationLimit(req.getParameter("limit"));
            String inspectionPath="files".equals(action)||"source".equals(action)?req.getParameter("path"):null;
            String inspectionOrigin="source".equals(action)?req.getParameter("origin"):null;
            String inspectionQuery="files".equals(action)||"effective".equals(action)?req.getParameter("query"):
                    "testdata-records".equals(action)&&parseOptionalBoolean(req.getParameter("previewGenerated"),"previewGenerated")
                            ?"preview-generated":null;
            String inspectionReferenceId="source".equals(action)?req.getParameter("referenceId"):null;
            boolean includeAllFields=parseOptionalBoolean(req.getParameter("includeAllFields"),"includeAllFields");
            if(includeAllFields) {
                if(!Set.of("effective","compare").contains(action))throw new IllegalArgumentException("includeAllFields is available only for effective or compare configuration views");
                if(!configurationAdmin(req,res,requestId))return;
                res.setHeader("Cache-Control","no-store");
                runtime.store.audit(principal,"CONFIGURATION_INCLUDE_ALL_FIELDS",null,packageId,"SUCCESS");
            }
            res.setHeader("Cache-Control","no-store");
            Map<String,Object> result=runtime.inspectConfiguration(packageId,action,environment,otherEnvironment,section,
                    offset,limit,inspectionPath,inspectionOrigin,inspectionQuery,includeInherited,inspectionReferenceId,includeAllFields,principal);
            if("declared".equals(action)||"effective".equals(action)||"compare".equals(action)) {
                ConfigurationInspection.Response response=ServerRuntime.JSON.convertValue(result,ConfigurationInspection.Response.class);
                response.requestId=requestId;json(res,200,response);
            } else {
                result.put("requestId",requestId);json(res,200,result);
            }
        } catch(ServerRuntime.NotFoundException e){throw e;}
          catch(ServerRuntime.InspectionLimitException e){throw e;}
          catch(ServerRuntime.InspectionCapacityException e){throw e;}
          catch(ServerRuntime.InspectionTimeoutException e){throw e;}
          catch(ServerRuntime.InspectionResponseTooLargeException e){throw e;}
          catch(IllegalArgumentException e){throw e;}
          catch(Exception e){throw new IOException(e);}
    }
    private void packageAuthoringSourceGet(HttpServletRequest req,HttpServletResponse res,String path,String requestId)throws IOException {
        res.setHeader("Cache-Control","private, no-store");res.setHeader("X-Content-Type-Options","nosniff");
        String login=principalExact(req);
        if(login==null){error(res,401,"ATT-SERVER-AUTHENTICATION-REQUIRED","Authentication is required",requestId);return;}
        if(req.getParameter("redacted")!=null){error(res,404,"ATT-SERVER-NOT-FOUND","API resource was not found",requestId);return;}
        String packageId=segment(path,2),kind=req.getParameter("type"),resourceType=req.getParameter("resourceType");
        String resourceId=req.getParameter("resourceId"),sourcePath=req.getParameter("path"),origin=req.getParameter("origin"),referenceId=req.getParameter("referenceId");
        String sourceSelector=req.getParameter("selector");
        if("testcase".equals(kind)&&(resourceType!=null||sourcePath!=null||origin!=null||referenceId!=null
                ||req.getParameter("environment")!=null)) {
            error(res,404,"ATT-SERVER-NOT-FOUND","API resource was not found",requestId);return;
        }
        if("native-testcase".equals(kind)&&(resourceType!=null||resourceId!=null||origin!=null||referenceId!=null
                ||req.getParameter("environment")!=null)) {
            error(res,404,"ATT-SERVER-NOT-FOUND","API resource was not found",requestId);return;
        }
        try {
            // Resolve registration first so unknown IDs stay 404; content access itself remains editor-only.
            runtime.packageView(packageId,principal(req));
            runtime.withPackageSourceAuthority(login,
                    id -> id.equals(principalExact(req))&&operatorCapability(req,id),() -> {
                        if(!runtime.canEditPackageContent(packageId,login))throw new ServerRuntime.AuthoringSourceDeniedException();
                        PackageRegistry.Snapshot admittedRegistry=runtime.packageRegistry.snapshot();
                        java.nio.file.Path admittedRoot=admittedRegistry.packages.get(packageId);
                        if(admittedRoot==null)throw new ServerRuntime.NotFoundException();
                        Map<String,Object> result=switch(kind==null?"":kind) {
                        case "manifest" -> runtime.inspectAuthoringPackageSource(packageId,"manifest",null,null,null,null,null,null,login,null);
                        case "resource" -> runtime.inspectAuthoringPackageSource(packageId,"resource",resourceType,resourceId,null,null,null,null,login,null);
                        case "file" -> runtime.inspectAuthoringPackageSource(packageId,"file",resourceType,resourceId,null,origin,referenceId,null,login,null);
                        case "load" -> runtime.inspectAuthoringPackageSource(packageId,"load",null,null,sourcePath,null,null,null,login,null);
                        case "testdata" -> runtime.inspectAuthoringPackageSource(packageId,"testdata",null,resourceId,null,null,null,req.getParameter("environment"),login,null);
                        case "testcase" -> runtime.inspectAuthoringPackageSource(packageId,"testcase",null,resourceId,null,null,null,null,login,sourceSelector);
                        case "native-testcase" -> runtime.inspectAuthoringPackageSource(packageId,"native-testcase",null,null,sourcePath,null,null,null,login,null);
                        default -> throw new ServerRuntime.NotFoundException();
                    };
                        PackageRegistry.Snapshot responseRegistry=runtime.packageRegistry.snapshot();
                        if(!admittedRegistry.revision.equals(responseRegistry.revision)
                                ||!admittedRoot.equals(responseRegistry.packages.get(packageId))
                                ||!admittedRegistry.revision.equals(result.get("registryRevision")))
                            throw new ServerRuntime.StaleDraftException();
                        Object etag=result.get("sourceEtag");if(etag instanceof String)res.setHeader("ETag",(String)etag);
                        result.put("requestId",requestId);json(res,200,result);return null;
                    });
            return;
        } catch(ServerRuntime.AuthoringSourceDeniedException e){error(res,403,"ATT-PACKAGE-SOURCE-DENIED","Package source editing is not authorized",requestId);}
          catch(ServerRuntime.NotFoundException e){error(res,404,"ATT-SERVER-NOT-FOUND","API resource was not found",requestId);}
          catch(ServerRuntime.StaleDraftException e){error(res,409,"ATT-PACKAGE-SOURCE-CONFLICT","Package source changed while it was being read",requestId);}
          catch(ServerRuntime.InspectionCapacityException e){error(res,503,"ATT-SERVER-INSPECTION-CAPACITY","Package inspection capacity is full; retry shortly",requestId);}
          catch(ServerRuntime.InspectionTimeoutException e){error(res,504,"ATT-SERVER-INSPECTION-TIMEOUT","Package inspection exceeded its time limit",requestId);}
          catch(ServerRuntime.InspectionResponseTooLargeException e){error(res,413,"ATT-SERVER-INSPECTION-RESPONSE-TOO-LARGE","Package source exceeds the configured size limit",requestId);}
          catch(IllegalArgumentException e){error(res,404,"ATT-SERVER-NOT-FOUND","API resource was not found",requestId);}
          catch(Exception e){error(res,500,"ATT-SERVER-REQUEST-FAILED","The package source request could not be completed",requestId);}
    }
    private void packageNativeTestCasePreviewPost(HttpServletRequest req,HttpServletResponse res,String path,String requestId)throws IOException {
        res.setHeader("Cache-Control","private, no-store");res.setHeader("X-Content-Type-Options","nosniff");
        String login=principalExact(req);
        if(login==null){error(res,401,"ATT-SERVER-AUTHENTICATION-REQUIRED","Authentication is required",requestId);return;}
        if(!isJson(req.getContentType())){error(res,415,"ATT-SERVER-UNSUPPORTED-MEDIA-TYPE","Content-Type must be application/json",requestId);return;}
        if(!checkOrigin(req,res,requestId,false))return;
        try {
            int limit=Math.min(runtime.config.maxRequestBytes,att.testcase.TestCaseDefinitionResolver.MAX_SOURCE_BYTES+8192);
            byte[] bytes=readBoundedBody(req.getInputStream(),limit);
            if(bytes.length>limit){error(res,413,"ATT-SERVER-REQUEST-TOO-LARGE","Native Test Case preview request exceeds its size limit",requestId);return;}
            JsonNode input;
            try{input=ServerRuntime.JSON.readTree(bytes);}catch(JsonProcessingException malformed){throw new IllegalArgumentException("Request body is not valid JSON");}
            if(input==null||!input.isObject())throw new IllegalArgumentException("A JSON object is required");
            java.util.Iterator<String> fields=input.fieldNames();while(fields.hasNext())
                if(!Set.of("path","source").contains(fields.next()))throw new IllegalArgumentException("Native Test Case preview accepts only path and source");
            String relativePath=text(input,"path"),source=text(input,"source");
            String packageId=segment(path,2);
            runtime.packageView(packageId,principal(req));
            Map<String,Object> result=runtime.withPackageSourceAuthority(login,
                    id->id.equals(principalExact(req))&&operatorCapability(req,id),
                    ()->{
                        if(!runtime.canEditPackageContent(packageId,login))throw new ServerRuntime.AuthoringSourceDeniedException();
                        return runtime.previewNativeTestCase(packageId,relativePath,source,login);
                    });
            result.put("requestId",requestId);json(res,200,result);
        } catch(ServerRuntime.AuthoringSourceDeniedException denied){error(res,403,"ATT-PACKAGE-SOURCE-DENIED","Package source editing is not authorized",requestId);}
          catch(ServerRuntime.NotFoundException missing){error(res,404,"ATT-SERVER-NOT-FOUND","Package Test Case preview was not found",requestId);}
          catch(ServerRuntime.StaleDraftException stale){error(res,409,"ATT-PACKAGE-SOURCE-CONFLICT","Package source changed while the preview was being resolved",requestId);}
          catch(ServerRuntime.InspectionCapacityException full){error(res,503,"ATT-SERVER-INSPECTION-CAPACITY","Package inspection capacity is full; retry shortly",requestId);}
          catch(ServerRuntime.InspectionTimeoutException timeout){error(res,504,"ATT-SERVER-INSPECTION-TIMEOUT","Package inspection exceeded its time limit",requestId);}
          catch(ServerRuntime.InspectionResponseTooLargeException oversized){error(res,413,"ATT-SERVER-INSPECTION-RESPONSE-TOO-LARGE","Native Test Case preview exceeded the configured response limit",requestId);}
          catch(ServerRuntime.DraftValidationException invalid){error(res,422,"ATT-TESTCASE-INVALID","Native Test Case preview failed validation",requestId,invalid.diagnostics);}
          catch(IllegalArgumentException invalid){error(res,400,"ATT-SERVER-INVALID-REQUEST",safeDetail(invalid),requestId);}
          catch(Exception failure){error(res,500,"ATT-NATIVE-TESTCASE-PREVIEW-FAILED","Native Test Case preview could not be completed",requestId);getServletContext().log("ATT Native Test Case preview failed id="+requestId,failure);}
    }
    private void centralAuthoringSourceGet(HttpServletRequest req,HttpServletResponse res,String requestId)throws IOException {
        res.setHeader("Cache-Control","private, no-store");res.setHeader("X-Content-Type-Options","nosniff");
        if(!requireSystemSettingsWrite(req,res,requestId))return;
        if(req.getParameter("redacted")!=null){error(res,404,"ATT-SERVER-NOT-FOUND","API resource was not found",requestId);return;}
        String logicalPath=req.getParameter("path");
        if(logicalPath==null||logicalPath.length()>1024){error(res,404,"ATT-SERVER-NOT-FOUND","API resource was not found",requestId);return;}
        try {
            Map<String,Object> result=runtime.inspectAuthoringCentralSource(logicalPath,principalExact(req));
            if(!requireSystemSettingsWrite(req,res,requestId))return;
            Object etag=result.get("sourceEtag");if(etag instanceof String)res.setHeader("ETag",(String)etag);
            result.put("requestId",requestId);json(res,200,result);
        } catch(ServerRuntime.NotFoundException e){error(res,404,"ATT-SERVER-NOT-FOUND","API resource was not found",requestId);}
          catch(ServerRuntime.StaleDraftException e){error(res,409,"ATT-CFG-SOURCE-CONFLICT","Central Configuration changed while it was being read",requestId);}
          catch(ServerRuntime.InspectionCapacityException e){error(res,503,"ATT-SERVER-INSPECTION-CAPACITY","Package inspection capacity is full; retry shortly",requestId);}
          catch(ServerRuntime.InspectionTimeoutException e){error(res,504,"ATT-SERVER-INSPECTION-TIMEOUT","Package inspection exceeded its time limit",requestId);}
          catch(ServerRuntime.InspectionResponseTooLargeException e){error(res,413,"ATT-SERVER-INSPECTION-RESPONSE-TOO-LARGE","Configuration source exceeds the configured size limit",requestId);}
          catch(IllegalArgumentException e){error(res,404,"ATT-SERVER-NOT-FOUND","API resource was not found",requestId);}
          catch(Exception e){error(res,500,"ATT-SERVER-REQUEST-FAILED","The configuration source request could not be completed",requestId);}
    }
    private boolean configurationAdmin(HttpServletRequest req,HttpServletResponse res,String requestId)throws IOException {
        String login=principal(req);
        if(login==null){error(res,401,"ATT-SERVER-AUTHENTICATION-REQUIRED","Authentication is required",requestId);return false;}
        try {
            if(systemSettingsWriteCapability(req,login))return true;
            error(res,403,"ATT-SERVER-FORBIDDEN","SYSTEM_SETTINGS_WRITE is required",requestId);return false;
        } catch(Exception failure){error(res,500,"ATT-SERVER-REQUEST-FAILED","The configuration request could not be completed",requestId);return false;}
    }
    private void loadPolicyGet(HttpServletRequest req,HttpServletResponse res,String path,String requestId,String principal)throws IOException {
        String[] parts=path.split("/");
        try {
            if(parts.length!=4||!"packages".equals(parts[1])||parts[2].isEmpty()||!"load-policy".equals(parts[3]))
                throw new ServerRuntime.NotFoundException();
            Map<String,Object> result=runtime.inspectQuickLoadPolicy(parts[2],req.getParameter("model"),
                    req.getParameter("environment"),req.getParameter("templateId"),principal);
            LoadPolicyForm response=ServerRuntime.JSON.convertValue(result,LoadPolicyForm.class);
            response.requestId=requestId;json(res,200,response);
        } catch(ServerRuntime.NotFoundException e){throw e;}
          catch(ServerRuntime.InspectionCapacityException e){throw e;}
          catch(ServerRuntime.InspectionTimeoutException e){throw e;}
          catch(ServerRuntime.InspectionResponseTooLargeException e){throw e;}
          catch(ServerRuntime.InlineLoadDisabledException e){throw e;}
          catch(IllegalArgumentException e){throw e;}
          catch(Exception e){throw new IOException(e);}
    }
    private static int parseLimit(String raw){if(raw==null||raw.isEmpty())return 0;if(!raw.matches("[0-9]{1,3}"))throw new IllegalArgumentException("limit must be an integer between 1 and 100");int value=Integer.parseInt(raw);if(value<1||value>100)throw new ResourcePageLimitException(value);return value;}
    private static int parseOffset(String raw){if(raw==null||raw.isEmpty())return 0;if(!raw.matches("[0-9]{1,6}"))throw new IllegalArgumentException("offset must be a non-negative integer");return Integer.parseInt(raw);}
    private static int parseConfigurationLimit(String raw){if(raw==null||raw.isEmpty())return 50;if(!raw.matches("[0-9]{1,3}"))throw new IllegalArgumentException("limit must be between 1 and 100");int value=Integer.parseInt(raw);if(value<1||value>100)throw new IllegalArgumentException("limit must be between 1 and 100");return value;}
    private static final class ResourcePageLimitException extends IllegalArgumentException {
        final Map<String,Object> diagnostic;
        ResourcePageLimitException(int observed){
            diagnostic=att.server.api.LimitDiagnostic.create("ATT-RESOURCE-LIMIT","Resource page size exceeds the bounded listing limit",
                    "resourceInspector.maxPageSize",100,observed,"one resource listing",att.server.api.LimitOutcome.SUBMISSION_REJECTED,
                    "request validation","Fetch the next bounded page.",null);
        }
    }
    private static final class SutMetricsRequestTooLargeException extends IllegalArgumentException {
        SutMetricsRequestTooLargeException(){super("SUT Metrics request exceeds the configured size limit");}
    }
    private static boolean parseOptionalBoolean(String raw,String name){if(raw==null||raw.isEmpty())return false;if("true".equalsIgnoreCase(raw))return true;if("false".equalsIgnoreCase(raw))return false;throw new IllegalArgumentException(name+" must be true or false");}
    private static String principalSearch(HttpServletRequest req){String value=req.getParameter("principal");if(value==null)return null;value=value.strip();if(value.codePointCount(0,value.length())>120)throw new IllegalArgumentException("principal search must be at most 120 characters");for(int i=0;i<value.length();i++)if(Character.isISOControl(value.charAt(i)))throw new IllegalArgumentException("principal search contains an invalid character");return value.isEmpty()?null:value;}
    private static boolean resourcePath(String path){return path.matches("/packages/[^/]+/resources(?:/.*)?");}
    private void packageSutMetricsResourceGet(HttpServletRequest req,HttpServletResponse res,String path,String requestId,String actor) throws IOException {
        try {
            runtime.withPackageSourceAuthority(actor,
                    login->login!=null&&login.equals(principalExact(req))&&operatorCapability(req,login),
                    ()->{
                        Map<String,Object> result=runtime.packageSutMetricsResource(segment(path,2),req.getParameter("kind"),req.getParameter("id"),actor);
                        result.put("requestId",requestId);res.setHeader("Cache-Control","private, no-store");json(res,200,result);return null;
                    });
        } catch(ServerRuntime.StaleCursorException stale){error(res,409,"ATT-PACKAGE-SUT-METRICS-STALE","Package SUT Metrics changed; refresh the inventory",requestId);}
          catch(ServerRuntime.NotFoundException missing){error(res,404,"ATT-SERVER-NOT-FOUND","Package SUT Metrics resource was not found",requestId);}
          catch(IllegalArgumentException invalid){error(res,400,"ATT-SERVER-INVALID-REQUEST",safeDetail(invalid),requestId);}
          catch(Exception failure){error(res,500,"ATT-PACKAGE-SUT-METRICS-FAILED","Package SUT Metrics resource could not be read",requestId);getServletContext().log("ATT Package SUT Metrics resource read failed id="+requestId,failure);}
    }
    private void packageSutMetricsResourcePost(HttpServletRequest req,HttpServletResponse res,String path,String requestId,String actor) throws IOException {
        res.setHeader("Cache-Control","private, no-store");
        if(!isJson(req.getContentType())){error(res,415,"ATT-SERVER-UNSUPPORTED-MEDIA-TYPE","Content-Type must be application/json",requestId);return;}
        if(!checkOrigin(req,res,requestId,false))return;
        try {
            JsonNode input=readSutMetricsBody(req);
            if(input==null||!input.isObject())throw new IllegalArgumentException("A JSON object is required");
            String packageId=segment(path,2);String[] parts=path.split("/");Map<String,Object> result;
            if(parts.length==5) {
                java.util.Iterator<String> fields=input.fieldNames();
                while(fields.hasNext())if(!Set.of("resourcePath","environment","source","expectedResourceDigest",
                        "candidateManifestSource","expectedManifestDigest").contains(fields.next()))
                    throw new IllegalArgumentException("Unsupported Package SUT Metrics resource draft field");
                if(!input.path("resourcePath").isTextual()||!input.path("source").isTextual()
                        ||!input.path("expectedResourceDigest").isTextual())
                    throw new IllegalArgumentException("resourcePath, source, and expectedResourceDigest are required");
                boolean hasCandidateManifest=input.has("candidateManifestSource");
                boolean hasExpectedManifestDigest=input.has("expectedManifestDigest");
                if(hasCandidateManifest!=hasExpectedManifestDigest
                        ||(hasCandidateManifest&&(!input.path("candidateManifestSource").isTextual()
                        ||!input.path("expectedManifestDigest").isTextual())))
                    throw new IllegalArgumentException("candidateManifestSource and expectedManifestDigest must be supplied together as strings");
                String environment=null;
                if(input.has("environment")&&!input.path("environment").isNull()) {
                    if(!input.path("environment").isTextual())throw new IllegalArgumentException("environment must be a string");
                    environment=input.path("environment").asText();
                }
                result=runtime.manifestPublisher.stageResource(packageId,actor,input.path("resourcePath").asText(),environment,
                        input.path("source").asText(),input.path("expectedResourceDigest").asText(),
                        hasCandidateManifest?input.path("candidateManifestSource").asText():null,
                        hasExpectedManifestDigest?input.path("expectedManifestDigest").asText():null);
            } else {
                if(input.size()!=0)throw new IllegalArgumentException("Package SUT Metrics draft actions accept an empty object");
                String id=parts[5];
                result=switch(parts[6]) {
                    case "validate" -> runtime.manifestPublisher.validateResource(packageId,actor,id);
                    case "review" -> runtime.manifestPublisher.reviewResource(packageId,actor,id);
                    case "publish" -> runtime.manifestPublisher.publishResource(packageId,actor,id);
                    case "discard" -> {runtime.manifestPublisher.discardResource(packageId,actor,id);yield new LinkedHashMap<>(Map.of("discarded",true));}
                    default -> throw new IllegalArgumentException("Unsupported Package SUT Metrics draft action");
                };
            }
            result.put("requestId",requestId);res.setHeader("Cache-Control","private, no-store");json(res,parts.length==5?201:200,result);
        } catch(SutMetricsRequestTooLargeException oversized){error(res,413,"ATT-SERVER-REQUEST-TOO-LARGE","Package SUT Metrics resource draft exceeds the request size limit",requestId);}
          catch(PackageManifestPublisher.Denied denied){error(res,403,"ATT-PACKAGE-SOURCE-DENIED","Package source editing is not authorized",requestId);}
          catch(PackageManifestPublisher.Missing missing){error(res,404,"ATT-SERVER-NOT-FOUND","Package SUT Metrics draft was not found",requestId);}
          catch(PackageManifestPublisher.Conflict conflict){error(res,409,"ATT-PACKAGE-SOURCE-CONFLICT","Package or configuration sources changed; validate a new draft",requestId);}
          catch(PackageManifestPublisher.Capacity full){error(res,429,"ATT-PACKAGE-SOURCE-CAPACITY","Package draft capacity is full",requestId);}
          catch(IllegalArgumentException invalid){error(res,400,"ATT-SERVER-INVALID-REQUEST",safeDetail(invalid),requestId);}
          catch(Exception failure){error(res,500,"ATT-PACKAGE-SUT-METRICS-FAILED","Package SUT Metrics draft could not be completed",requestId);getServletContext().log("ATT Package SUT Metrics draft failed id="+requestId,failure);}
    }
    private void changeSetPost(HttpServletRequest req,HttpServletResponse res,String path,String requestId,
                               String actor,boolean systemSettingsWrite) throws IOException {
        if(actor==null||RequestIdentity.ANONYMOUS.equals(actor)) {
            error(res,401,"ATT-SERVER-AUTHENTICATION-REQUIRED","Authentication is required",requestId);return;
        }
        if(packageChangeSetPath(path)) {
            try {
                runtime.withPackageSourceAuthority(actor,
                        login->login!=null&&login.equals(principalExact(req))&&operatorCapability(req,login),()->{
                            changeSetPostAuthorized(req,res,path,requestId,actor,false);return null;
                        });
            } catch(IOException failure){throw failure;}
              catch(Exception failure){error(res,500,"ATT-CHANGESET-FAILED","Change Set action could not be completed",requestId);}
        } else changeSetPostAuthorized(req,res,path,requestId,actor,systemSettingsWrite);
    }

    private void changeSetPostAuthorized(HttpServletRequest req,HttpServletResponse res,String path,String requestId,
                                         String actor,boolean systemSettingsWrite) throws IOException {
        if(packageSourceImportPath(path)) {
            packageSourceImportAuthorized(req,res,path,requestId,actor);
            return;
        }
        if(!isJson(req.getContentType())) {
            error(res,415,"ATT-SERVER-UNSUPPORTED-MEDIA-TYPE","Content-Type must be application/json",requestId);return;
        }
        if(!checkOrigin(req,res,requestId,false))return;
        try {
            int limit=Math.min(runtime.config.maxRequestBytes,ChangeSetPublisher.MAX_CHANGE_BYTES*2+65536);
            byte[] bytes=readBoundedBody(req.getInputStream(),limit);
            if(bytes.length>limit){error(res,413,"ATT-SERVER-REQUEST-TOO-LARGE","Change Set request exceeds its size limit",requestId);return;}
            JsonNode input=ServerRuntime.JSON.readTree(bytes);
            if(input==null||!input.isObject())throw new IllegalArgumentException("A JSON object is required");
            boolean central=centralChangeSetPath(path);
            String domain=central?ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG:ChangeSetPublisher.PACKAGE_SOURCE;
            String scopeId=central?ChangeSetPublisher.CENTRAL_SCOPE_ID:segment(path,2);
            String[] parts=path.split("/");
            Map<String,Object> result;
            int status=200;
            if((central&&parts.length==3)||(!central&&parts.length==4)) {
                Set<String> fields=new java.util.HashSet<>(java.util.Arrays.asList("baseSourceRevision","registryRevision","operations"));
                java.util.Iterator<String> names=input.fieldNames();
                while(names.hasNext())if(!fields.contains(names.next()))throw new IllegalArgumentException("Unsupported Change Set field");
                String baseRevision=requiredChangeText(input,"baseSourceRevision");
                String registryRevision=central?optionalChangeText(input,"registryRevision"):
                        requiredChangeText(input,"registryRevision");
                JsonNode raw=input.get("operations");
                if(raw==null||!raw.isArray()||raw.size()<1||raw.size()>ChangeSetPublisher.MAX_OPERATIONS)
                    throw new IllegalArgumentException("A Change Set must contain between 1 and 32 file operations");
                List<ChangeSetPublisher.OperationInput> operations=new ArrayList<>();
                for(JsonNode item:raw)operations.add(parseChangeOperation(item));
                result=runtime.changeSetPublisher.stage(domain,scopeId,actor,systemSettingsWrite,baseRevision,registryRevision,operations,requestId);
                status=201;
            } else {
                String id=central?parts[3]:parts[4];
                String action=central?parts[4]:parts[5];
                ImpactAcknowledgement impactAcknowledgement=null;
                if("publish".equals(action)) {
                    java.util.Iterator<String> names=input.fieldNames();
                    while(names.hasNext())if(!"impactAcknowledgement".equals(names.next()))
                        throw new IllegalArgumentException("Unsupported Publish field");
                    if(!central&&input.has("impactAcknowledgement"))
                        throw new IllegalArgumentException("Impact acknowledgement is only valid for central Config publication");
                    impactAcknowledgement=parseImpactAcknowledgement(input.get("impactAcknowledgement"));
                } else if(!"generate-snapshot".equals(action)&&input.size()!=0) {
                    throw new IllegalArgumentException("Change Set actions accept an empty object");
                }
                if("validate".equals(action))result=runtime.changeSetPublisher.validate(domain,scopeId,actor,systemSettingsWrite,id,requestId);
                else if("review".equals(action))result=runtime.changeSetPublisher.review(domain,scopeId,actor,systemSettingsWrite,id,requestId);
                else if("publish".equals(action)) {
                    result=central
                            ?runtime.publishConfigurationChangeSet(actor,id,requestId,impactAcknowledgement)
                            :runtime.changeSetPublisher.publish(domain,scopeId,actor,systemSettingsWrite,id,requestId,impactAcknowledgement);
                    // No-op publications must not invalidate drafts or rewrite Config activation (#448).
                    if(Boolean.TRUE.equals(result.get("published")))
                        runtime.notifySourcePublished(domain,scopeId,result,requestId);
                    if(central&&Boolean.TRUE.equals(result.get("published")))
                        addActivationResultFields(result,runtime.configurationActivationStatus());
                }
                else if("discard".equals(action))result=runtime.changeSetPublisher.discard(domain,scopeId,actor,systemSettingsWrite,id,requestId);
                else if("generate-snapshot".equals(action)) {
                    if(central)throw new IllegalArgumentException("Testcase snapshots are Package-scoped");
                    Set<String> fields=new java.util.HashSet<>(java.util.Arrays.asList(
                            "expectedSourceRevision","workbookPath","expectedWorkbookHash","expectedSidecarHash"));
                    java.util.Iterator<String> names=input.fieldNames();
                    while(names.hasNext())if(!fields.contains(names.next()))throw new IllegalArgumentException("Unsupported snapshot generation field");
                    result=runtime.changeSetPublisher.generateSnapshot(domain,scopeId,actor,systemSettingsWrite,id,
                            requiredChangeText(input,"expectedSourceRevision"),requiredChangeText(input,"workbookPath"),
                            requiredChangeText(input,"expectedWorkbookHash"),requiredChangeText(input,"expectedSidecarHash"),requestId);
                }
                else throw new IllegalArgumentException("Unsupported Change Set action");
            }
            result.put("requestId",requestId);res.setHeader("Cache-Control","private, no-store");json(res,status,result);
        } catch(ChangeSetPublisher.Denied e){error(res,403,centralChangeSetPath(path)?"ATT-SERVER-FORBIDDEN":"ATT-PACKAGE-SOURCE-DENIED",
                centralChangeSetPath(path)?"SYSTEM_SETTINGS_WRITE is required":"Package source editing is not authorized",requestId);}
          catch(ChangeSetPublisher.Missing e){error(res,404,"ATT-SERVER-NOT-FOUND","Change Set was not found",requestId);}
          catch(ChangeSetPublisher.Conflict e){error(res,409,e.code,"Source, registry or impact revisions changed; refresh, revalidate and request a fresh impact report",requestId);}
          catch(ChangeSetPublisher.Capacity e){error(res,429,"ATT-CHANGESET-CAPACITY","Change Set capacity is full",requestId);}
          catch(ChangeSetPublisher.Busy e){res.setHeader("Retry-After","2");error(res,503,"ATT-CHANGESET-PUBLISH-BUSY","A Worker is using the published source; retry after it releases the revision",requestId);}
          catch(ChangeSetPublisher.ValidationRejected e){error(res,422,e.code,"Candidate source validation or publication gate rejected the Change Set",requestId);}
          catch(IllegalArgumentException e){error(res,400,"ATT-SERVER-INVALID-REQUEST",safeDetail(e),requestId);}
          catch(Exception e){error(res,500,"ATT-CHANGESET-FAILED","Change Set action could not be completed",requestId);getServletContext().log("ATT Change Set failed id="+requestId,e);}
    }

    static void addActivationResultFields(Map<String,Object> publication,
            att.server.api.source.SourceManagementContracts.ActivationStatus status) {
        Object revision=publication.get("revision");
        publication.put("publishedRevision",revision instanceof String?revision:
                status!=null&&status.publishedRevision!=null?status.publishedRevision.revision:null);
        publication.put("activeRevision",status==null||status.activeRevision==null?null:status.activeRevision.revision);
        publication.put("activationState",status==null?"UNAVAILABLE":status.state.name());
        publication.put("activationFailureCode",status==null?"ATT-CONFIG-ACTIVATION-STATUS-UNAVAILABLE":status.failureCode);
    }

    private void configuredPackageSourceImportPost(HttpServletRequest req,HttpServletResponse res,String path,
                                                   String requestId,String actor) throws IOException {
        if(!checkOrigin(req,res,requestId,false))return;
        try {
            runtime.withPackageSourceAuthority(actor,
                    login->login!=null&&login.equals(actor)&&operatorCapability(req,login),()->{
                        Map<String,Object> result=runtime.importConfiguredPackageSource(segment(path,2),actor,requestId);
                        res.setHeader("Cache-Control","private, no-store");
                        json(res,result.get("published")==Boolean.TRUE?201:200,result);
                        return null;
                    });
        } catch(ChangeSetPublisher.Denied denied) {
            error(res,403,"ATT-PACKAGE-SOURCE-DENIED","Package source editing is not authorized",requestId);
        } catch(ServerRuntime.NotFoundException missing) {
            error(res,404,"ATT-SERVER-NOT-FOUND","API resource was not found",requestId);
        } catch(IllegalArgumentException invalid) {
            error(res,400,"ATT-SERVER-INVALID-REQUEST",safeDetail(invalid),requestId);
        } catch(IllegalStateException unavailable) {
            error(res,409,"ATT-PACKAGE-SOURCE-UNAVAILABLE",
                    safeDetail(new IllegalArgumentException(unavailable.getMessage())),requestId);
        } catch(Exception failure) {
            error(res,500,"ATT-PACKAGE-SOURCE-IMPORT-FAILED","Configured Package source could not be imported",requestId);
            getServletContext().log("ATT configured Package source import failed id="+requestId,failure);
        }
    }

    private void packageSourceImportAuthorized(HttpServletRequest req,HttpServletResponse res,String path,
                                               String requestId,String actor) throws IOException {
        if(!isPackageZip(req.getContentType())) {
            error(res,415,"ATT-SERVER-UNSUPPORTED-MEDIA-TYPE","Content-Type must be application/zip",requestId);return;
        }
        if(!checkOrigin(req,res,requestId,false))return;
        try {
            runtime.changeSetPublisher.requirePackageSourceEditor(segment(path,2),actor);
            int limit=Math.min(runtime.config.maxRequestBytes,PackageSourceArchiveImport.MAX_ARCHIVE_BYTES);
            byte[] archive=readBoundedBody(req.getInputStream(),limit);
            if(archive.length>limit) {
                error(res,413,"ATT-SERVER-REQUEST-TOO-LARGE","Package ZIP exceeds the configured request size limit",requestId);return;
            }
            Map<String,Object> result=runtime.changeSetPublisher.stagePackageArchive(segment(path,2),actor,archive,requestId);
            result.put("requestId",requestId);res.setHeader("Cache-Control","private, no-store");json(res,201,result);
        } catch(ChangeSetPublisher.Denied denied) {
            error(res,403,"ATT-PACKAGE-SOURCE-DENIED","Package source editing is not authorized",requestId);
        } catch(ChangeSetPublisher.Conflict conflict) {
            error(res,409,conflict.code,"Package or registry source changed; retry the import against the current revision",requestId);
        } catch(ChangeSetPublisher.Capacity full) {
            error(res,429,"ATT-CHANGESET-CAPACITY","Change Set capacity is full",requestId);
        } catch(IllegalArgumentException invalid) {
            error(res,400,"ATT-PACKAGE-ZIP-INVALID",safeDetail(invalid),requestId);
        } catch(Exception failure) {
            error(res,500,"ATT-CHANGESET-FAILED","Package ZIP could not be staged",requestId);
            getServletContext().log("ATT Package ZIP import failed id="+requestId,failure);
        }
    }

    private static ChangeSetPublisher.OperationInput parseChangeOperation(JsonNode value) {
        if(value==null||!value.isObject())throw new IllegalArgumentException("Each file operation must be an object");
        Set<String> fields=new java.util.HashSet<>(java.util.Arrays.asList("operation","path","targetPath","content","contentBase64"));
        java.util.Iterator<String> names=value.fieldNames();
        while(names.hasNext())if(!fields.contains(names.next()))throw new IllegalArgumentException("Unsupported file operation field");
        String operation=requiredChangeText(value,"operation");
        String path=requiredChangeText(value,"path");
        String target=optionalChangeText(value,"targetPath");
        JsonNode content=value.get("content"),base64=value.get("contentBase64");
        if(content!=null&&base64!=null)throw new IllegalArgumentException("Use only one file content encoding");
        byte[] bytes=null;
        if(content!=null) {
            if(!content.isTextual())throw new IllegalArgumentException("content must be text");
            bytes=content.asText().getBytes(StandardCharsets.UTF_8);
        } else if(base64!=null) {
            if(!base64.isTextual())throw new IllegalArgumentException("contentBase64 must be text");
            try { bytes=java.util.Base64.getDecoder().decode(base64.asText()); }
            catch(IllegalArgumentException invalid){throw new IllegalArgumentException("contentBase64 is invalid");}
        }
        return new ChangeSetPublisher.OperationInput(operation,path,target,bytes);
    }

    private static String requiredChangeText(JsonNode value,String field) {
        JsonNode item=value.get(field);
        if(item==null||!item.isTextual()||item.asText().isEmpty())throw new IllegalArgumentException(field+" is required");
        return item.asText();
    }

    private static String optionalChangeText(JsonNode value,String field) {
        JsonNode item=value.get(field);
        if(item==null||item.isNull())return null;
        if(!item.isTextual()||item.asText().isEmpty())throw new IllegalArgumentException(field+" must be a non-empty string");
        return item.asText();
    }

    private static ImpactAcknowledgement parseImpactAcknowledgement(JsonNode input) {
        if(input==null||input.isNull())return null;
        if(!input.isObject())throw new IllegalArgumentException("impactAcknowledgement must be an object");
        Set<String> allowed=Set.of("freshnessFingerprint","actor","acknowledgementDigest");
        java.util.Iterator<String> fields=input.fieldNames();
        while(fields.hasNext())if(!allowed.contains(fields.next()))
            throw new IllegalArgumentException("Unsupported impact acknowledgement field");
        String freshnessFingerprint=requiredChangeText(input,"freshnessFingerprint");
        String actor=optionalChangeText(input,"actor");
        String acknowledgementDigest=optionalChangeText(input,"acknowledgementDigest");
        return new ImpactAcknowledgement(freshnessFingerprint,actor,acknowledgementDigest);
    }

    private void sourceHistoryGet(HttpServletRequest req,HttpServletResponse res,String path,String requestId,
                                  String actor,boolean central) throws IOException {
        try {
            int offset=parseOffset(req.getParameter("offset")),limit=parseConfigurationLimit(req.getParameter("limit"));
            String domain=central?ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG:ChangeSetPublisher.PACKAGE_SOURCE;
            String scopeId=central?ChangeSetPublisher.CENTRAL_SCOPE_ID:segment(path,2);
            boolean diff=path.endsWith("/diff");
            if(central) {
                Map<String,Object> result=diff?runtime.changeSetPublisher.sourceHistoryDiff(domain,scopeId,actor,true,
                        req.getParameter("beforeSnapshotId"),req.getParameter("afterSnapshotId"),req.getParameter("path"),offset,limit)
                        :runtime.changeSetPublisher.sourceHistory(domain,scopeId,actor,true,offset,limit);
                result.put("requestId",requestId);res.setHeader("Cache-Control","private, no-store");json(res,200,result);
            } else {
                runtime.withPackageSourceAuthority(actor,
                        login->login!=null&&login.equals(principalExact(req))&&operatorCapability(req,login),()->{
                            Map<String,Object> result;
                            if(diff)try {
                                result=runtime.changeSetPublisher.sourceHistoryDiff(domain,scopeId,actor,false,
                                        req.getParameter("beforeSnapshotId"),req.getParameter("afterSnapshotId"),
                                        req.getParameter("path"),offset,limit);
                            } catch(ChangeSetPublisher.Denied notOwner) {
                                runtime.packageView(scopeId,actor);
                                result=runtime.changeSetPublisher.sourceHistoryDiffSummary(scopeId,
                                        req.getParameter("beforeSnapshotId"),req.getParameter("afterSnapshotId"));
                            }
                            else try {result=runtime.changeSetPublisher.sourceHistory(domain,scopeId,actor,false,offset,limit);}
                            catch(ChangeSetPublisher.Denied notOwner) {
                                runtime.packageView(scopeId,actor); // Do not expose summaries for unregistered IDs.
                                result=runtime.changeSetPublisher.sourceHistorySummary(scopeId,offset,limit);
                            }
                            result.put("requestId",requestId);res.setHeader("Cache-Control","private, no-store");json(res,200,result);return null;
                        });
            }
        } catch(ChangeSetPublisher.Denied denied){error(res,403,central?"ATT-SERVER-FORBIDDEN":"ATT-PACKAGE-SOURCE-DENIED",
                central?"SYSTEM_SETTINGS_WRITE is required":"Package source editing is not authorized",requestId);}
          catch(ChangeSetPublisher.Missing|ServerRuntime.NotFoundException missing){error(res,404,"ATT-SERVER-NOT-FOUND","Source history was not found",requestId);}
          catch(ChangeSetPublisher.Conflict conflict){error(res,409,conflict.code,"Source history changed or is unavailable; refresh and retry",requestId);}
          catch(IllegalArgumentException invalid){error(res,400,"ATT-SERVER-INVALID-REQUEST",safeDetail(invalid),requestId);}
          catch(Exception failure){error(res,500,"ATT-SOURCE-HISTORY-FAILED","Source history could not be read",requestId);getServletContext().log("ATT Source history failed id="+requestId,failure);}
    }

    private void sourceHistoryPost(HttpServletRequest req,HttpServletResponse res,String path,String requestId,
                                   String actor,boolean central) throws IOException {
        if(actor==null||RequestIdentity.ANONYMOUS.equals(actor)) {
            error(res,401,"ATT-SERVER-AUTHENTICATION-REQUIRED","Authentication is required",requestId);return;
        }
        if(!isJson(req.getContentType())) {
            error(res,415,"ATT-SERVER-UNSUPPORTED-MEDIA-TYPE","Content-Type must be application/json",requestId);return;
        }
        if(!checkOrigin(req,res,requestId,false))return;
        try {
            int limit=Math.min(runtime.config.maxRequestBytes,16384);
            byte[] bytes=readBoundedBody(req.getInputStream(),limit);
            if(bytes.length>limit){error(res,413,"ATT-SERVER-REQUEST-TOO-LARGE","Restore request exceeds the configured size limit",requestId);return;}
            JsonNode input=ServerRuntime.JSON.readTree(bytes);
            if(input==null||!input.isObject())throw new IllegalArgumentException("A JSON object is required");
            Set<String> fields=central?Set.of("snapshotId","expectedSourceRevision"):Set.of("snapshotId","expectedSourceRevision","registryRevision");
            java.util.Iterator<String> names=input.fieldNames();while(names.hasNext())if(!fields.contains(names.next()))
                throw new IllegalArgumentException("Unsupported source Restore field");
            String domain=central?ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG:ChangeSetPublisher.PACKAGE_SOURCE;
            String scopeId=central?ChangeSetPublisher.CENTRAL_SCOPE_ID:segment(path,2);
            String expectedRegistry=central?null:requiredChangeText(input,"registryRevision");
            Map<String,Object> result;
            if(central)result=runtime.changeSetPublisher.stageRestore(domain,scopeId,actor,true,
                    requiredChangeText(input,"snapshotId"),requiredChangeText(input,"expectedSourceRevision"),expectedRegistry,requestId);
            else result=runtime.withPackageSourceAuthority(actor,
                    login->login!=null&&login.equals(principalExact(req))&&operatorCapability(req,login),
                    ()->runtime.changeSetPublisher.stageRestore(domain,scopeId,actor,false,
                            requiredChangeText(input,"snapshotId"),requiredChangeText(input,"expectedSourceRevision"),expectedRegistry,requestId));
            result.put("requestId",requestId);res.setHeader("Cache-Control","private, no-store");json(res,201,result);
        } catch(ChangeSetPublisher.Denied denied){error(res,403,central?"ATT-SERVER-FORBIDDEN":"ATT-PACKAGE-SOURCE-DENIED",
                central?"SYSTEM_SETTINGS_WRITE is required":"Package source editing is not authorized",requestId);}
          catch(ChangeSetPublisher.Missing|ServerRuntime.NotFoundException missing){error(res,404,"ATT-SERVER-NOT-FOUND","Source history or Package was not found",requestId);}
          catch(ChangeSetPublisher.Conflict conflict){error(res,409,conflict.code,"Source or registry revision changed; refresh and retry",requestId);}
          catch(ChangeSetPublisher.ValidationRejected rejected){error(res,422,rejected.code,"The historical revision cannot be staged as a current Change Set",requestId);}
          catch(ChangeSetPublisher.Capacity full){error(res,429,"ATT-CHANGESET-CAPACITY","Change Set capacity is full",requestId);}
          catch(IllegalArgumentException invalid){error(res,400,"ATT-SERVER-INVALID-REQUEST",safeDetail(invalid),requestId);}
          catch(Exception failure){error(res,500,"ATT-CHANGESET-FAILED","Source Restore could not be staged",requestId);getServletContext().log("ATT Source Restore failed id="+requestId,failure);}
    }

    private static byte[] readBoundedBody(java.io.InputStream input,int limit) throws IOException {
        java.io.ByteArrayOutputStream output=new java.io.ByteArrayOutputStream(Math.min(limit,8192));
        byte[] buffer=new byte[8192];int count,total=0;
        while((count=input.read(buffer))!=-1) {
            int remaining=limit+1-total;
            int copied=Math.min(count,Math.max(0,remaining));
            if(copied>0)output.write(buffer,0,copied);
            total+=count;
            if(total>limit)return output.toByteArray();
        }
        return output.toByteArray();
    }

    private void manifestGet(HttpServletRequest req,HttpServletResponse res,String path,String requestId,String actor) throws IOException {
        String[] parts=path.split("/");String action=parts.length==4?"effective":parts[4];
        boolean privateDraftSource=parts.length==7&&"drafts".equals(parts[4])&&"source".equals(parts[6]);
        try {
            runtime.withPackageSourceAuthority(actor,
                    login->login!=null&&login.equals(principalExact(req))&&operatorCapability(req,login),()->{
                        Map<String,Object> result;
                        if(privateDraftSource) {
                            result=new java.util.LinkedHashMap<>(runtime.manifestPublisher.previewDraftSource(segment(path,2),actor,parts[5]));
                        } else if("history".equals(action))result=new java.util.LinkedHashMap<>(Map.of("items",
                                runtime.manifestPublisher.history(segment(path,2),actor)));
                        else result=runtime.inspectPackageConfiguration(segment(path,2),action,
                                req.getParameter("environment"),actor);
                        result.put("requestId",requestId);res.setHeader("Cache-Control",privateDraftSource?"private, no-store":"no-store");json(res,200,result);return null;
                    });
        } catch(PackageManifestPublisher.Denied e){error(res,403,"ATT-PACKAGE-SOURCE-DENIED","Package source editing is not authorized",requestId);}
          catch(PackageManifestPublisher.Missing|ServerRuntime.NotFoundException e){error(res,404,"ATT-SERVER-NOT-FOUND","Package source was not found",requestId);}
          catch(ServerRuntime.InspectionCapacityException e){error(res,503,"ATT-SERVER-INSPECTION-CAPACITY","Package inspection capacity is full",requestId);}
          catch(ServerRuntime.InspectionTimeoutException e){error(res,504,"ATT-SERVER-INSPECTION-TIMEOUT","Package inspection exceeded its time limit",requestId);}
          catch(ServerRuntime.InspectionConfigurationException e){error(res,422,"ATT-CFG-001",e.summary(),requestId,e.diagnostics);}
          catch(PackageConfigurationPolicy.EnvironmentDeniedException e){error(res,403,"ATT-PACKAGE-ENVIRONMENT-DENIED",safeDetail(e),requestId);}
          catch(IllegalArgumentException e){error(res,400,"ATT-SERVER-INVALID-REQUEST",safeDetail(e),requestId);}
          catch(Exception e){error(res,500,"ATT-PACKAGE-SOURCE-FAILED","Package configuration could not be read",requestId);getServletContext().log("ATT Package Configuration failed id="+requestId,e);}
    }
    private void manifestPost(HttpServletRequest req,HttpServletResponse res,String path,String requestId,String actor) throws IOException {
        if(actor==null){error(res,401,"ATT-SERVER-AUTHENTICATION-REQUIRED","Authentication is required",requestId);return;}
        try {
            runtime.withPackageSourceAuthority(actor,login -> login.equals(principalExact(req))&&operatorCapability(req,login),() -> {
                manifestPostAuthorized(req,res,path,requestId,actor);return null;
            });
        } catch(IOException failure){throw failure;}
          catch(Exception failure){error(res,500,"ATT-PACKAGE-SOURCE-FAILED","Manifest action could not be completed",requestId);}
    }
    private void manifestPostAuthorized(HttpServletRequest req,HttpServletResponse res,String path,String requestId,String actor) throws IOException {
        if(!isJson(req.getContentType())){error(res,415,"ATT-SERVER-UNSUPPORTED-MEDIA-TYPE","Content-Type must be application/json",requestId);return;}
        if(!checkOrigin(req,res,requestId,false))return;
        try {
            int limit=Math.min(runtime.config.maxRequestBytes,PackageManifestPublisher.MAX_SOURCE_BYTES*6+4096);
            byte[] bytes=req.getInputStream().readNBytes(limit+1);
            if(bytes.length>limit){error(res,413,"ATT-SERVER-REQUEST-TOO-LARGE","Manifest request exceeds its size limit",requestId);return;}
            JsonNode input=ServerRuntime.JSON.readTree(bytes);
            if(input==null||!input.isObject())throw new IllegalArgumentException("A JSON object is required");
            String packageId=segment(path,2);String[] parts=path.split("/");Map<String,Object> result;
            if(parts.length==5) {
                String sourceField="rollback".equals(parts[4])?"revision":"source";
                java.util.Iterator<String> fields=input.fieldNames();
                while(fields.hasNext())if(!java.util.Set.of(sourceField,"expectedManifestDigest").contains(fields.next()))throw new IllegalArgumentException("Unsupported Manifest request field");
                if(!input.path(sourceField).isTextual()||!input.path("expectedManifestDigest").isTextual())throw new IllegalArgumentException("Manifest source or revision and expectedManifestDigest are required");
                result="rollback".equals(parts[4])?runtime.manifestPublisher.rollbackDraft(packageId,actor,input.get("revision").asText(),input.get("expectedManifestDigest").asText()):
                        runtime.manifestPublisher.stage(packageId,actor,input.get("source").asText(),input.get("expectedManifestDigest").asText());
            } else {
                if(input.size()!=0)throw new IllegalArgumentException("Manifest draft actions accept an empty object");
                String id=parts[5];
                result=switch(parts[6]) {
                    case "validate" -> runtime.manifestPublisher.validate(packageId,actor,id);
                    case "review" -> runtime.manifestPublisher.review(packageId,actor,id);
                    case "publish" -> {
                        Map<String,Object> published=runtime.manifestPublisher.publish(packageId,actor,id,requestId);
                        if(Boolean.TRUE.equals(published.get("published")))
                            runtime.notifySourcePublished(ChangeSetPublisher.PACKAGE_SOURCE,packageId,published,requestId);
                        yield published;
                    }
                    case "discard" -> {runtime.manifestPublisher.discard(packageId,actor,id);yield new java.util.LinkedHashMap<>(Map.of("discarded",true));}
                    default -> throw new IllegalArgumentException("Unsupported Manifest action");
                };
            }
            result.put("requestId",requestId);res.setHeader("Cache-Control","no-store");json(res,200,result);
        } catch(PackageManifestPublisher.Denied e){error(res,403,"ATT-PACKAGE-SOURCE-DENIED","Package source editing is not authorized",requestId);}
          catch(PackageManifestPublisher.Missing e){error(res,404,"ATT-SERVER-NOT-FOUND","Manifest draft or revision was not found",requestId);}
          catch(PackageManifestPublisher.Conflict e){error(res,409,"ATT-PACKAGE-SOURCE-CONFLICT","Package or configuration sources changed; validate a new draft",requestId);}
          catch(PackageManifestPublisher.Capacity e){error(res,429,"ATT-PACKAGE-SOURCE-CAPACITY","Manifest draft capacity is full",requestId);}
          catch(SourceFileTransaction.Busy e){res.setHeader("Retry-After","2");error(res,503,"ATT-PACKAGE-SOURCE-PUBLISH-BUSY","A Worker is using the published source; retry after it releases the revision",requestId);}
          catch(ServerRuntime.DraftValidationException e){error(res,400,"ATT-PACKAGE-SOURCE-INVALID",e.getMessage(),requestId,e.diagnostics);}
          catch(ServerRuntime.InspectionConfigurationException e){error(res,422,"ATT-CFG-001",e.summary(),requestId,e.diagnostics);}
          catch(ServerRuntime.InspectionCapacityException e){error(res,503,"ATT-SERVER-INSPECTION-CAPACITY","Package inspection capacity is full",requestId);}
          catch(ServerRuntime.InspectionTimeoutException e){error(res,504,"ATT-SERVER-INSPECTION-TIMEOUT","Package inspection exceeded its time limit",requestId);}
          catch(PackageConfigurationPolicy.EnvironmentDeniedException e){error(res,403,"ATT-PACKAGE-ENVIRONMENT-DENIED",safeDetail(e),requestId);}
          catch(IllegalArgumentException e){error(res,400,"ATT-SERVER-INVALID-REQUEST",safeDetail(e),requestId);}
          catch(Exception e){error(res,500,"ATT-PACKAGE-SOURCE-FAILED","Manifest action could not be completed",requestId);getServletContext().log("ATT Manifest action failed id="+requestId,e);}
    }
    private static boolean packageChangeSetPath(String path){return path.matches("/packages/[^/]+/change-sets(?:/import|/[^/]+/(?:validate|review|publish|discard|generate-snapshot))?");}
    private static boolean packageSourceImportPath(String path){return path.matches("/packages/[^/]+/change-sets/import");}
    private static boolean packageSourceHistoryPath(String path){return path.matches("/packages/[^/]+/source-history(?:/diff)?");}
    private static boolean packageSourceHistoryRestorePath(String path){return path.matches("/packages/[^/]+/source-history/restore");}
    private static boolean packageConfiguredSourceImportPath(String path){return path.matches("/packages/[^/]+/configured-source/import");}
    private static boolean centralSourceHistoryPath(String path){return path.matches("/configuration/source-history(?:/diff)?");}
    private static boolean centralSourceHistoryRestorePath(String path){return path.matches("/configuration/source-history/restore");}
    private static boolean centralChangeSetPath(String path){return path.matches("/configuration/change-sets(?:/[^/]+/(?:validate|review|publish|discard))?");}
    private static boolean centralImpactPath(String path){return path.matches("/configuration/change-sets/[^/]+/impact");}
    private static boolean configurationPath(String path){return path.matches("/packages/[^/]+/package-configuration(?:/.*)?")||path.matches("/packages/[^/]+/configuration(?:/.*)?")||path.matches("/configuration(?:/.*)?");}
    private static boolean loadPolicyPath(String path){return path.matches("/packages/[^/]+/load-policy");}
    private static boolean isJson(String value){if(value==null)return false;String[] parts=value.split(";",2);return "application/json".equalsIgnoreCase(parts[0].trim());}
    private static boolean isPackageZip(String value){if(value==null)return false;String[] parts=value.split(";",2);String media=parts[0].trim();return "application/zip".equalsIgnoreCase(media)||"application/x-zip-compressed".equalsIgnoreCase(media);}
    private boolean checkOrigin(HttpServletRequest req,HttpServletResponse res,String requestId,boolean force)throws IOException {
        if(!force&&!runtime.config.security.checkCrossOrigin)return true;
        if(runtime.config.security.originPolicy.allows(req))return true;
        try{runtime.store.audit(principal(req),"ORIGIN_REJECT",null,null,"ATT-SERVER-ORIGIN-MISMATCH");}catch(Exception ignored){}
        error(res,403,"ATT-SERVER-ORIGIN-MISMATCH","Request Origin does not match the server origin",requestId);
        return false;
    }
    private static String path(HttpServletRequest r){String p=r.getPathInfo();return p==null||p.isEmpty()?"/":p;}
    private static String segment(String path,int index){String[] parts=path.split("/");return parts.length>index?parts[index]:"";}
    static String principal(HttpServletRequest req){Object value=req.getServletContext().getAttribute(ServerBootstrap.RUNTIME);if(value instanceof ServerRuntime runtime&&"local".equals(runtime.config.authMode)){Object identity=req.getAttribute(AuthService.IDENTITY);return identity instanceof String?(String)identity:null;}if(value instanceof ServerRuntime runtime&&!runtime.config.authenticationRequired)return RequestIdentity.ANONYMOUS;Principal p=req.getUserPrincipal();if(p==null)return null;String name=p.getName();if(name==null||name.isBlank()||name.length()>256)return null;for(int i=0;i<name.length();i++)if(Character.isISOControl(name.charAt(i)))return null;return name.trim();}
    private static String principalExact(HttpServletRequest req){
        Object value=req.getServletContext().getAttribute(ServerBootstrap.RUNTIME);
        if(value instanceof ServerRuntime runtime&&"local".equals(runtime.config.authMode)) {
            Object identity=req.getAttribute(AuthService.IDENTITY);return identity instanceof String?(String)identity:null;
        }
        if(value instanceof ServerRuntime runtime&&!runtime.config.authenticationRequired)return null;
        Principal principal=req.getUserPrincipal();if(principal==null)return null;
        String name=principal.getName();if(name==null||name.isEmpty()||name.length()>256||!name.equals(name.strip()))return null;
        for(int i=0;i<name.length();i++)if(Character.isISOControl(name.charAt(i)))return null;
        return name;
    }
    private static String requestId(HttpServletRequest req,HttpServletResponse res){String value=req.getHeader("X-Request-ID");if(value==null||!value.matches("[A-Za-z0-9._-]{1,80}"))value=UUID.randomUUID().toString();res.setHeader("X-Request-ID",value);return value;}
    private static void json(HttpServletResponse res,int status,Object body)throws IOException{res.setStatus(status);res.setCharacterEncoding("UTF-8");res.setContentType("application/json");ServerRuntime.JSON.writeValue(res.getOutputStream(),body);}
    static void error(HttpServletResponse res,int status,String code,String summary,String requestId)throws IOException{
        Map<String,Object> e=new LinkedHashMap<>();e.put("code",code);e.put("summary",summary);e.put("detail",summary);e.put("requestId",requestId);
        Map<String,Object> response=new LinkedHashMap<>();response.put("error",e);response.put("requestId",requestId);
        Map<String,Object> diagnostic=limitHttpDiagnostic(status,code,summary);
        if(diagnostic!=null){e.put("diagnostic",diagnostic);response.put("diagnostics",List.of(diagnostic));}
        json(res,status,response);
    }
    private static void archiveUnavailable(HttpServletResponse res,ServerRuntime.ArchiveUnavailableException failure,String requestId)throws IOException {
        boolean failed="FAILED".equals(failure.archiveState);
        String code=failed?"ATT-SERVER-ARCHIVE-UNAVAILABLE":"ATT-ARCHIVE-NOT-READY";
        String summary=failed?"Artifact archive publication failed; inspect archive status before retrying."
                :"Artifact archive is not ready; refresh archive status before opening it.";
        Map<String,Object> diagnostic=att.server.api.LimitDiagnostic.create(code,summary,"artifact.archiveAvailability",null,null,
                "server.artifactPublication",failed?att.server.api.LimitOutcome.ARCHIVE_FAILED:null,"publication",
                failed?"Inspect the archive failure diagnostic and retry after eligible private output is available."
                        :"Refresh archive status and open the artifact after publication reaches READY.","archive.zip");
        diagnostic.put("archiveState",failure.archiveState);
        error(res,409,code,summary,requestId,List.of(diagnostic));
    }
    private static Map<String,Object> limitHttpDiagnostic(int status,String code,String summary){
        if(status!=413&&status!=429&&status!=503&&status!=504)return null;
        String limitName,remediation;
        if(status==503){
            if("ATT-SERVER-ARTIFACT-CAPACITY".equals(code)){
                limitName="server.artifacts.readSlots";remediation="Retry after an artifact preview or download releases its read slot.";
            }else if("ATT-SERVER-INSPECTION-CAPACITY".equals(code)){
                limitName="server.inspection.capacity";remediation="Retry after active package inspections release capacity.";
            }else if("ATT-SERVER-STREAM-CAPACITY".equals(code)){
                limitName="server.sse.observers";remediation="Retry after an event-stream observer disconnects.";
            }else if("ATT-SUT-METRICS-CAPACITY".equals(code)){
                limitName="server.sutMetrics.livePreviewCapacity";remediation="Retry after active SUT Metrics preview queries release capacity.";
            }else return null;
            return att.server.api.LimitDiagnostic.create(code,summary,limitName,null,null,"server.admission",
                    att.server.api.LimitOutcome.SUBMISSION_REJECTED,"admission",remediation,null);
        }
        if(status==429&&!"ATT-SERVER-CAPACITY-EXCEEDED".equals(code)&&!"ATT-SERVER-DRAFT-CAPACITY".equals(code))return null;
        if(status==504&&!"ATT-SERVER-INSPECTION-TIMEOUT".equals(code))return null;
        if(status==413&&!"ATT-SERVER-REQUEST-TOO-LARGE".equals(code)
                &&!"ATT-SERVER-INSPECTION-RESPONSE-TOO-LARGE".equals(code)
                &&!"ATT-SOURCE-SNAPSHOT-MANIFEST-LIMIT".equals(code)
                &&!"ATT-SOURCE-LEASE-METADATA-LIMIT".equals(code))return null;
        if(code.contains("INSPECTION-RESPONSE")||code.contains("RESPONSE-TOO-LARGE")){
            limitName="server.inspection.maxResponseBytes";remediation="Request a smaller paginated or bounded inspection response.";
        }else if(code.contains("SOURCE-SNAPSHOT")||code.contains("SOURCE-LEASE")){
            limitName="server.sourceSnapshot.maxMetadataBytes";remediation="Reduce the selected source dependency metadata and retry the operation.";
        }else if(code.contains("TIMEOUT")){
            limitName="server.inspection.timeoutMs";remediation="Narrow the inspection request and reduce package scan work before reviewing its deadline.";
        }else if(status==413){
            limitName="server.maxRequestBytes";remediation="Submit a smaller request or split the operation into bounded pages.";
        }else if(status==429){
            limitName=code.contains("DRAFT")?"server.drafts.capacity":"server.admission.queue";remediation="Retry after active work completes or reduce concurrent submissions.";
        }else return null;
        return att.server.api.LimitDiagnostic.create(code,summary,limitName,null,null,"server.admission",
                att.server.api.LimitOutcome.SUBMISSION_REJECTED,"admission",remediation,null);
    }
    private static void error(HttpServletResponse res,int status,String code,String summary,String requestId,List<Map<String,Object>> diagnostics)throws IOException{
        Map<String,Object> e=new LinkedHashMap<>();e.put("code",code);e.put("summary",summary);e.put("detail",summary);e.put("requestId",requestId);
        List<Map<String,Object>> correlated=new ArrayList<>();
        if(diagnostics!=null)for(Map<String,Object> diagnostic:diagnostics){Map<String,Object> item=new LinkedHashMap<>(diagnostic);item.putIfAbsent("requestId",requestId);correlated.add(item);}
        Map<String,Object> response=new LinkedHashMap<>();response.put("error",e);response.put("diagnostics",correlated);response.put("requestId",requestId);json(res,status,response);
    }
    static String safeDetail(IllegalArgumentException e){String m=e.getMessage();if(m==null)return "Invalid request";m=att.server.api.internal.DiagnosticSanitizer.redactAbsolutePaths(att.server.api.internal.DiagnosticSanitizer.redactText(m));return m.length()>300?m.substring(0,300):m;}

    private static List<Map<String,Object>> schemaFieldDiagnostics(Throwable failure){
        att.validation.JsonSchemaVerifier.SchemaValidationException validation=
                att.validation.JsonSchemaVerifier.SchemaValidationException.find(failure);
        if(validation==null)return List.of();
        List<Map<String,Object>> diagnostics=new ArrayList<>();
        for(att.validation.JsonSchemaVerifier.SchemaViolation violation:validation.structuredViolations()){
            Map<String,Object> item=new LinkedHashMap<>();
            item.put("code","ATT-SUT-METRICS-FIELD-INVALID");item.put("severity","ERROR");
            item.put("path",violation.path());item.put("message",violation.message());item.put("keyword",violation.keyword());
            diagnostics.add(item);
            if(diagnostics.size()>=64)break;
        }
        return List.copyOf(diagnostics);
    }
}
