package att.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.catalina.core.StandardHost;
import org.apache.catalina.realm.MemoryRealm;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarInputStream;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class ServerWarUiIT {
    @TempDir Path temp;

    private record PackagedExecutionCapture(String dispatch, String status, String resultStatus,
                                            List<String> artifactPaths, List<String> primaryReports,
                                            boolean loggedParityMarker) { }
    private record PackagedWarModeCapture(PackagedExecutionCapture run, PackagedExecutionCapture debug,
                                          PackagedExecutionCapture failedRun, PackagedExecutionCapture failedDebug,
                                          PackagedExecutionCapture cancelledRun, PackagedExecutionCapture cancelledDebug,
                                          PackagedExecutionCapture timedOutRun, PackagedExecutionCapture timedOutDebug) { }
    private record ManagedRunRow(String status, Integer exitCode, Long workerPid,
                                 String workerStartTime, boolean released,
                                 String releaseReason, JsonNode requestSummary) { }

    @Test void repeatedRedeployReleasesCompactorsAndJdbcWhilePreservingSchedulesAndJournals() throws Exception {
        Path war=Path.of(System.getProperty("att.server.war"));assertTrue(Files.isRegularFile(war));
        Path home=createScheduledLocalRuntime(),packages=Files.createDirectories(temp.resolve("redeploy-packages")),pkg=Files.createDirectory(packages.resolve("payments"));
        writeScheduledPackage(pkg,home);copySchemas(pkg);
        Path scenario=pkg.resolve("load/scenario.yaml");Files.writeString(scenario,Files.readString(scenario).replace("duration: 30s","duration: 1s"));
        Path config=Files.writeString(temp.resolve("redeploy-server.yaml"),"server:\n  runtimeConfigPath: "+yaml(home.resolve("config/config.yaml"))+"\n  dataDir: "+yaml(temp.resolve("redeploy-data"))+"\n  authenticationRequired: true\n  maxEventsPerJob: 100\n  inspection: {enabled: true}\n  scheduling: {enabled: true}\nworkers:\n  maxConcurrent: 1\n  queuedLimit: 1\n  heapMaxMb: 128\n  executionPool: {enabled: true, minIdle: 1, maxIdle: 1, heapBudgetMb: 128, packageIds: [payments]}\npackages:\n  allowedRoots: ["+yaml(packages)+"]\n  entries: {payments: "+yaml(pkg)+"}\n");
        Path users=Files.writeString(temp.resolve("redeploy-users.xml"),"<tomcat-users><role rolename=\"ATT_USER\"/><user username=\"att\" password=\"secret\" roles=\"ATT_USER\"/></tomcat-users>");
        String oldConfig=System.getProperty("att.server.config"),oldHome=System.getProperty("att.home");
        System.setProperty("att.server.config",config.toString());System.setProperty("att.home",home.toString());
        java.util.List<String> warnings=new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.logging.Logger logger=java.util.logging.Logger.getLogger("org.apache.catalina.loader.WebappClassLoaderBase");
        java.util.logging.Handler capture=new java.util.logging.Handler(){public void publish(java.util.logging.LogRecord r){warnings.add(r.getMessage()+" "+java.util.Arrays.toString(r.getParameters()));}public void flush(){}public void close(){}};
        logger.addHandler(capture);
        Tomcat tomcat=new Tomcat();tomcat.setBaseDir(temp.resolve("redeploy-tomcat").toString());tomcat.setPort(0);tomcat.getConnector();
        MemoryRealm realm=new MemoryRealm();realm.setPathname(users.toString());tomcat.getEngine().setRealm(realm);((StandardHost)tomcat.getHost()).setUnpackWARs(false);
        String jobId=null,scheduleId=null;
        try {
            tomcat.start();int port=tomcat.getConnector().getLocalPort();String api="/tools/att/api/v1",auth=basic("att"),origin="http://127.0.0.1:"+port;
            for(int cycle=0;cycle<3;cycle++) {
                org.apache.catalina.Context context=tomcat.addWebapp("/tools/att",war.toString());
                assertTrue(context.getState().isAvailable(),"Redeployed context must start in the same Tomcat JVM");
                Object runtime=context.getServletContext().getAttribute("att.server.runtime");
                List<Long> prewarmPids=awaitPrewarmedPids(runtime);
                assertEquals(1,prewarmPids.size(),"Each deployed WAR must own one READY prewarm Worker");
                if(jobId!=null) {
                    assertEquals("PASS",getJson(port,api+"/jobs/"+jobId,auth).path("status").asText());
                    assertEquals(scheduleId,getJson(port,api+"/schedules/"+scheduleId,auth).path("id").asText());
                    assertTrue(sseDataUntil(port,api+"/jobs/"+jobId+"/events",auth,"REDEPLOY_JOURNAL").contains("REDEPLOY_JOURNAL"));
                } else {
                    scheduleId=apiJsonResponse(port,"POST",api+"/schedules",auth,origin,Map.of("name","Redeploy schedule","packageId","payments","scenario","load/scenario.yaml","timezone","UTC","cron","0 2 * * *","enabled",false),201).path("id").asText();
                }
                jobId=apiJsonResponse(port,"POST",api+"/jobs/load",auth,origin,Map.of("packageId","payments","scenario","load/scenario.yaml"),202).path("jobId").asText();
                awaitArchive(port,api,jobId,auth);
                Class<?> runtimeClass=runtime.getClass();
                var eventsMethod=runtimeClass.getDeclaredMethod("events",String.class);eventsMethod.setAccessible(true);Object events=eventsMethod.invoke(runtime,jobId);
                var append=events.getClass().getDeclaredMethod("append",String.class,Map.class);append.setAccessible(true);
                var poolField=runtimeClass.getDeclaredField("eventCompactions");poolField.setAccessible(true);var pool=(java.util.concurrent.ThreadPoolExecutor)poolField.get(runtime);
                for(int event=0;event<256;event++)append.invoke(events,"log",Map.of("console","REDEPLOY_JOURNAL "+event));
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
                while(pool.getCompletedTaskCount()==0&&System.nanoTime()<deadline)Thread.sleep(10);
                assertTrue(pool.getCompletedTaskCount()>0,"Exercise the WAR-owned compactor before undeploy");
                ClassLoader oldLoader=context.getLoader().getClassLoader();
                tomcat.getHost().removeChild(context);
                assertTrue(pool.isTerminated(),"Compaction queue must drain before context destruction returns");
                long processDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
                while(prewarmPids.stream().anyMatch(pid->ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false))
                        &&System.nanoTime()<processDeadline)Thread.sleep(20);
                assertTrue(prewarmPids.stream().noneMatch(pid->ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)),
                        "Every prewarmed Worker must exit on WAR undeploy: "+prewarmPids);
                // Executor termination can precede the final thread exit by a scheduling turn.
                long threadDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
                java.util.List<String> surviving;
                do {
                    surviving=Thread.getAllStackTraces().entrySet().stream()
                            .filter(entry->entry.getKey().isAlive()&&(entry.getKey().getContextClassLoader()==oldLoader||entry.getKey().getName().equals("att-server-event-compactor")))
                            .map(entry->entry.getKey().getName()+" "+java.util.Arrays.toString(entry.getValue())).toList();
                    if(surviving.isEmpty())break;
                    Thread.sleep(20);
                }while(System.nanoTime()<threadDeadline);
                assertTrue(surviving.isEmpty(),"Old WAR threads survived undeploy: "+surviving);
            }
            assertFalse(warnings.stream().anyMatch(message->message.contains("att-server-event-compactor")||message.contains("org.h2.Driver")),warnings.toString());
        } finally {
            try{tomcat.stop();tomcat.destroy();}finally{logger.removeHandler(capture);if(oldConfig==null)System.clearProperty("att.server.config");else System.setProperty("att.server.config",oldConfig);if(oldHome==null)System.clearProperty("att.home");else System.setProperty("att.home",oldHome);}
        }
    }

    @Test void packagedWarRunAndDebugKeepColdEquivalentResultsWhenLeasingOneShotWorkers() throws Exception {
        Path war=Path.of(System.getProperty("att.server.war"));assertTrue(Files.isRegularFile(war));
        Path home=createScheduledLocalRuntime();
        Files.createDirectories(home.resolve("config"));
        Files.writeString(home.resolve("config/config.yaml"),"schemaVersion: att-config/v2.12\nenvironment: SIT\n"
                +"environments: {SIT: {}}\ntestcase: {root: testcase}\ntemplates: {root: templates}\n");
        Path allowed=Files.createDirectories(temp.resolve("parity-allowed"));
        Path pkg=Files.createDirectories(allowed.resolve("parity"));
        Path template=Files.createDirectories(pkg.resolve("templates/PARITY"));
        Files.writeString(template.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: PARITY\n"
                +"description: Packaged WAR cold and warm execution parity\nactions:\n"
                +"  message: {type: log, message: packaged-war-parity}\n");
        Files.writeString(template.resolve("debug.yaml"),"schemaVersion: att-debug/v1.2\ninputs: {}\n");
        Path failingTemplate=Files.createDirectories(pkg.resolve("templates/PARITY_FAIL"));
        Files.writeString(failingTemplate.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: PARITY_FAIL\n"
                +"description: Packaged WAR cold and warm failure parity\nactions:\n"
                +"  message: {type: log, message: packaged-war-parity}\n"
                +"  fail: {type: assert, assert: '#{1 == 2}'}\n");
        Files.writeString(failingTemplate.resolve("debug.yaml"),"schemaVersion: att-debug/v1.2\ninputs: {}\n");
        for(String target:List.of("HOLD","TIMEOUT")) {
            Path targetTemplate=Files.createDirectories(pkg.resolve("templates").resolve(target));
            // Let a cold Worker launch the Tool before exercising its action timeout.
            String timeout=target.equals("TIMEOUT")?", timeoutMs: 5000":"";
            Files.writeString(targetTemplate.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: "+target+"\n"
                    +"description: Packaged WAR "+target.toLowerCase(java.util.Locale.ROOT)+" parity\nactions:\n"
                    +"  hold: {type: tool, call: '#{hold()}'"+timeout+"}\n");
            Files.writeString(targetTemplate.resolve("debug.yaml"),"schemaVersion: att-debug/v1.2\ninputs: {}\n");
        }
        Path loadDirectory=Files.createDirectories(pkg.resolve("load"));
        Files.writeString(loadDirectory.resolve("smoke.yaml"),"schemaVersion: att-load/v1.6\nworkloads:\n"
                +"  - id: one-shot-control\n    target: {type: template, id: PARITY}\n"
                +"    load: {users: 1, duration: 1s}\n");
        Path holdScript=Files.createDirectories(pkg.resolve("tools")).resolve("hold.sh");
        Files.writeString(holdScript,"#!/bin/sh\nprintf '0\\n' > \"$ATT_CASE_OUTPUT_DIR/heartbeat\"\n"
                +"touch \"$ATT_CASE_OUTPUT_DIR/started\"\n"
                +"count=0\nwhile :; do count=$((count+1)); printf '%s\\n' \"$count\" > \"$ATT_CASE_OUTPUT_DIR/heartbeat\"; sleep 0.02; done\n");
        holdScript.toFile().setExecutable(true);
        Files.createDirectories(pkg.resolve("testcase"));
        try(var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook();var out=Files.newOutputStream(pkg.resolve("testcase/parity.xlsx"))) {
            var sheet=book.createSheet("Cases");var header=sheet.createRow(0);header.createCell(0).setCellValue("ID");
            header.createCell(1).setCellValue("Tags");header.createCell(2).setCellValue("Template");
            var row=sheet.createRow(1);row.createCell(0).setCellValue("C1");row.createCell(1).setCellValue("smoke");
            row.createCell(2).setCellValue("name: PARITY");book.write(out);
        }
        Files.writeString(pkg.resolve("testcase/parity.yaml"),"schemaVersion: att-sidecar/v2.2\nid: parity\nexcel:\n"
                +"  sheet: default=Cases\n  caseId: ID\n  tags: Tags\nstages:\n  - key: main\n    template: Template\n    required: true\n");
        Files.writeString(home.resolve("config/config.yaml"),"schemaVersion: att-config/v2.12\nenvironment: SIT\n"
                +"environments: {SIT: {}}\ntestcase: {root: testcase}\ntemplates: {root: templates}\n");
        Files.writeString(Files.createDirectories(pkg.resolve("tools")).resolve("hold.yaml"),
                "schemaVersion: att-tool/v1\nid: hold\nname: Hold\ndescription: Packaged WAR lifecycle parity fixture\n"
                +"command: [./tools/hold.sh]\nstdoutFormat: text\narguments: {}\n");
        copySchemas(pkg);
        new att.api.DefaultAttService().snapshot(new att.api.SnapshotRequest(pkg,home.resolve("config/config.yaml"),
                "SIT",List.of(Path.of("testcase/parity.xlsx")),null,Set.of(),false));
        Path users=Files.writeString(temp.resolve("parity-tomcat-users.xml"),
                "<tomcat-users><role rolename=\"ATT_USER\"/><user username=\"att\" password=\"secret\" roles=\"ATT_USER\"/></tomcat-users>");
        String oldConfig=System.getProperty("att.server.config"),oldHome=System.getProperty("att.home");
        try {
            PackagedWarModeCapture cold=exercisePackagedWarMode(war,home,allowed,pkg,users,false);
            PackagedWarModeCapture warm=exercisePackagedWarMode(war,home,allowed,pkg,users,true);
            assertPackagedParity(cold.run(),warm.run(),"RUN","PASS");
            assertPackagedParity(cold.debug(),warm.debug(),"DEBUG","PASS");
            assertPackagedParity(cold.failedRun(),warm.failedRun(),"failed RUN","FAIL");
            assertPackagedParity(cold.failedDebug(),warm.failedDebug(),"failed DEBUG","FAIL");
            assertPackagedParity(cold.cancelledRun(),warm.cancelledRun(),"cancelled RUN","CANCELLED",false);
            assertPackagedParity(cold.cancelledDebug(),warm.cancelledDebug(),"cancelled DEBUG","CANCELLED",false);
            assertPackagedParity(cold.timedOutRun(),warm.timedOutRun(),"timed-out RUN",null,false);
            assertPackagedParity(cold.timedOutDebug(),warm.timedOutDebug(),"timed-out DEBUG",null,false);
            assertPackagedTimeout(cold.timedOutRun(),"cold RUN");
            assertPackagedTimeout(warm.timedOutRun(),"warm RUN");
            assertPackagedTimeout(cold.timedOutDebug(),"cold DEBUG");
            assertPackagedTimeout(warm.timedOutDebug(),"warm DEBUG");
            assertEquals("cold",cold.run().dispatch());assertEquals("cold",cold.debug().dispatch());
            assertEquals("cold",warm.run().dispatch(),"Source-pinned RUN must use the cold Worker");assertEquals("cold",warm.debug().dispatch(),"Source-pinned DEBUG must use the cold Worker");
        } finally {
            if(oldConfig==null)System.clearProperty("att.server.config");else System.setProperty("att.server.config",oldConfig);
            if(oldHome==null)System.clearProperty("att.home");else System.setProperty("att.home",oldHome);
        }
    }

    @Test void packagedWarSelectedClosureAndLocatorPinSurviveDraftAdmission() throws Exception {
        Path war=Path.of(System.getProperty("att.server.war"));assertTrue(Files.isRegularFile(war));
        Path home=createScheduledLocalRuntime();
        Files.createDirectories(home.resolve("config"));
        Files.writeString(home.resolve("config/config.yaml"),"schemaVersion: att-config/v2.12\nenvironment: SIT\n"
                +"environments: {SIT: {}}\ntestcase: {root: testcase}\ntemplates: {root: templates}\n");
        Path allowed=Files.createDirectories(temp.resolve("closure-allowed"));
        Path pkg=Files.createDirectories(allowed.resolve("closure"));
        Path nested=Files.createDirectories(pkg.resolve("templates/flows/nested"));
        Files.writeString(nested.resolve("Pacs008.xml"),"<nested>alpha-payload</nested>\n");
        Files.writeString(nested.resolve("flow.yaml"),"schemaVersion: att-flow/v3.6\nid: nested.closure.v1\nname: Nested\n"
                +"description: Nested Flow sibling File Expression\nactions:\n"
                +"  body: {type: log, message: '&{./Pacs008.xml}'}\n");
        Files.writeString(nested.resolve("debug.yaml"),"schemaVersion: att-debug/v1.2\ninputs: {}\n");
        Path quoted=Files.createDirectories(pkg.resolve("templates/flows/quoted"));
        Files.writeString(quoted.resolve("Pacs008.xml"),"<quoted>flow-payload</quoted>\n");
        Files.writeString(quoted.resolve("flow.yaml"),"schemaVersion: att-flow/v3.6\nid: quoted.closure.v1\nname: Quoted\n"
                +"description: Flow Functional Execution File Expression Tool argument\nactions:\n"
                +"  tool: {type: tool, call: \"#{echo(payload='&{./Pacs008.xml}')}\"}\n");
        Files.writeString(quoted.resolve("debug.yaml"),"schemaVersion: att-debug/v1.2\ninputs: {}\n");
        Path toolDir=Files.createDirectories(pkg.resolve("tools"));
        Files.writeString(toolDir.resolve("echo.yaml"),
                "schemaVersion: att-tool/v1\nid: echo\nname: Echo\ndescription: Harmless quoted File Expression echo\n"
                +"command: [/usr/bin/printf, '%s', '${payload}']\nstdoutFormat: text\narguments:\n"
                +"  payload: {name: Payload, description: Resolved file content, type: string, required: true}\n");
        Path template=Files.createDirectories(pkg.resolve("templates/CLOSURE"));
        Files.writeString(template.resolve("Pacs008.xml"),"<template>alpha-payload</template>\n");
        Files.writeString(template.resolve("Pacs008-b.xml"),"<template>beta-payload</template>\n");
        Files.writeString(template.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: CLOSURE\n"
                +"description: Packaged selected File Expression closure\nactions:\n"
                +"  nested: {type: flow, use: nested.closure.v1}\n"
                +"  tool: {type: tool, call: \"#{echo(payload='&{./Pacs008.xml}')}\"}\n");
        Files.writeString(template.resolve("debug.yaml"),"schemaVersion: att-debug/v1.2\ninputs: {}\n");
        Files.createDirectories(pkg.resolve("testcase"));
        try(var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook();
            var out=Files.newOutputStream(pkg.resolve("testcase/closure.xlsx"))) {
            var sheet=book.createSheet("Cases");var header=sheet.createRow(0);
            header.createCell(0).setCellValue("ID");header.createCell(1).setCellValue("Tags");header.createCell(2).setCellValue("Template");
            var row=sheet.createRow(1);row.createCell(0).setCellValue("C1");row.createCell(1).setCellValue("smoke");
            row.createCell(2).setCellValue("name: CLOSURE");book.write(out);
        }
        Files.writeString(pkg.resolve("testcase/closure.yaml"),"schemaVersion: att-sidecar/v2.2\nid: closure\nexcel:\n"
                +"  sheet: default=Cases\n  caseId: ID\n  tags: Tags\nstages:\n  - key: main\n    template: Template\n    required: true\n");
        Files.writeString(pkg.resolve("package.yaml"),"schemaVersion: att-package/v1\n");
        copySchemas(pkg);
        new att.api.DefaultAttService().snapshot(new att.api.SnapshotRequest(pkg,home.resolve("config/config.yaml"),
                "SIT",List.of(Path.of("testcase/closure.xlsx")),null,Set.of(),false));
        Path users=Files.writeString(temp.resolve("closure-users.xml"),
                "<tomcat-users><role rolename=\"ATT_USER\"/><user username=\"att\" password=\"secret\" roles=\"ATT_USER\"/></tomcat-users>");
        Path config=Files.writeString(temp.resolve("closure-server.yaml"),"server:\n  runtimeConfigPath: "+yaml(home.resolve("config/config.yaml"))
                +"\n  dataDir: "+yaml(temp.resolve("closure-data"))+"\n  javaExecutable: "+yaml(Path.of(System.getProperty("java.home"),"bin",
                System.getProperty("os.name","").toLowerCase().contains("win")?"java.exe":"java"))
                +"\n  authenticationRequired: true\nworkers:\n  maxConcurrent: 1\n  queuedLimit: 1\npackages:\n  allowedRoots: ["
                +yaml(allowed)+"]\n  entries: {closure: "+yaml(pkg)+"}\n");
        String oldConfig=System.getProperty("att.server.config"),oldHome=System.getProperty("att.home");
        System.setProperty("att.server.config",config.toString());System.setProperty("att.home",home.toString());
        Tomcat tomcat=new Tomcat();tomcat.setBaseDir(temp.resolve("closure-tomcat").toString());tomcat.setPort(0);tomcat.getConnector();
        MemoryRealm realm=new MemoryRealm();realm.setPathname(users.toString());tomcat.getEngine().setRealm(realm);
        ((StandardHost)tomcat.getHost()).setUnpackWARs(false);tomcat.addWebapp("/att",war.toString());
        try {
            tomcat.start();int port=tomcat.getConnector().getLocalPort();String origin="http://127.0.0.1:"+port,api="/att/api/v1",auth=basic("att");
            JsonNode validateAccepted=apiJsonResponse(port,"POST",api+"/jobs/validate",auth,origin,
                    Map.of("packageId","closure","validationScope","package"),202);
            JsonNode validateJob=awaitTerminalJobStatus(port,api+"/jobs/"+validateAccepted.path("jobId").asText(),auth);
            assertEquals("PASS",validateJob.path("status").asText(),
                    getJson(port,api+"/jobs/"+validateAccepted.path("jobId").asText()+"/result",auth).toString());
            assertFalse(validateJob.toString().contains("ATT-PATH-001"),validateJob.toString());
            assertFalse(getJson(port,api+"/jobs/"+validateAccepted.path("jobId").asText()+"/result",auth).toString()
                    .contains("ATT-PATH-001"));

            Map<String,Object> flowDefinition=Map.of("schemaVersion","att-execution/v1","executionType","run","packageId","closure",
                    "environment","SIT","target",Map.of("type","flow","id","quoted.closure.v1"),"input",Map.of(),
                    "options",Map.of("debug",false));
            JsonNode flowDraft=apiJsonResponse(port,"POST",api+"/drafts/run",auth,origin,flowDefinition,201);
            JsonNode flowAccepted=apiJsonResponse(port,"POST",api+"/jobs/run",auth,origin,
                    Map.of("packageId","closure","draftId",flowDraft.path("draftId").asText()),202);
            String flowId=flowAccepted.path("jobId").asText();
            JsonNode flowJob=awaitJobStatus(port,api+"/jobs/"+flowId,auth,"PASS");
            assertFileCallSite(flowJob.path("sourceProvenance"),"templates/flows/quoted/Pacs008.xml",
                    "templates/flows/quoted/flow.yaml");
            awaitArchive(port,api,flowId,auth);
            awaitSourceSnapshotUnavailable(port,api,flowId,auth);
            String flowLog=readArchiveEntryText(port,api+"/jobs/"+flowId+"/artifacts/archive.zip",auth,"case.log");
            assertNotNull(flowLog,"Flow Functional Execution must publish a Case log");
            assertTrue(flowLog.contains("<quoted>flow-payload</quoted>"),
                    "Quoted Tool File Expression must echo sibling payload content: "+flowLog);

            Map<String,Object> excelDefinition=Map.of("schemaVersion","att-execution/v1","executionType","run","packageId","closure",
                    "environment","SIT","selection",Map.of("caseIds",List.of("closure.default.C1"),"suites",List.of("testcase/closure.xlsx")),
                    "options",Map.of("debug",false,"failFast",false));
            JsonNode draft=apiJsonResponse(port,"POST",api+"/drafts/run",auth,origin,excelDefinition,201);
            JsonNode accepted=apiJsonResponse(port,"POST",api+"/jobs/run",auth,origin,
                    Map.of("packageId","closure","draftId",draft.path("draftId").asText()),202);
            String firstId=accepted.path("jobId").asText();
            JsonNode firstJob=awaitJobStatus(port,api+"/jobs/"+firstId,auth,"PASS");
            JsonNode firstProvenance=firstJob.path("sourceProvenance");
            assertFileCallSite(firstProvenance,"templates/CLOSURE/Pacs008.xml","templates/CLOSURE/template.yaml");
            assertFileCallSite(firstProvenance,"templates/flows/nested/Pacs008.xml","templates/flows/nested/flow.yaml");
            assertFalse(firstProvenance.toString().contains("Pacs008-b.xml"),firstProvenance.toString());
            String firstRevision=firstProvenance.path("revisions").path("executionRevisionDigest").path("revision").asText();
            assertTrue(firstRevision.matches("[a-f0-9]{64}"),firstProvenance.toString());
            awaitArchive(port,api,firstId,auth);
            awaitSourceSnapshotUnavailable(port,api,firstId,auth);
            String firstArchive=api+"/jobs/"+firstId+"/artifacts/archive.zip";
            assertNotNull(readArchiveEntryText(port,firstArchive,auth,"configuration.json"),
                    "Accepted Job output must publish its pinned configuration");
            String firstLog=readArchiveEntryText(port,firstArchive,auth,"case.log");
            assertNotNull(firstLog);assertTrue(firstLog.contains("<template>alpha-payload</template>"),firstLog);
            assertTrue(firstLog.contains("<nested>alpha-payload</nested>"),firstLog);

            Files.writeString(template.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: CLOSURE\n"
                    +"description: Locator B after publication\nactions:\n"
                    +"  nested: {type: flow, use: nested.closure.v1}\n"
                    +"  tool: {type: tool, call: \"#{echo(payload='&{./Pacs008-b.xml}')}\"}\n");
            JsonNode revalidated=apiJsonResponse(port,"POST",api+"/drafts/run",auth,origin,excelDefinition,201);
            JsonNode second=apiJsonResponse(port,"POST",api+"/jobs/run",auth,origin,
                    Map.of("packageId","closure","draftId",revalidated.path("draftId").asText()),202);
            String secondId=second.path("jobId").asText();
            JsonNode secondJob=awaitJobStatus(port,api+"/jobs/"+secondId,auth,"PASS");
            JsonNode secondProvenance=secondJob.path("sourceProvenance");
            assertFileCallSite(secondProvenance,"templates/CLOSURE/Pacs008-b.xml","templates/CLOSURE/template.yaml");
            assertFileCallSite(secondProvenance,"templates/flows/nested/Pacs008.xml","templates/flows/nested/flow.yaml");
            assertFalse(fileCallSites(secondProvenance,"templates/CLOSURE/Pacs008.xml").stream()
                    .anyMatch(site->site.contains("templates/CLOSURE/template.yaml")),
                    "Changed template caller must drop locator A: "+secondProvenance);
            String secondRevision=secondProvenance.path("revisions").path("executionRevisionDigest").path("revision").asText();
            assertNotEquals(firstRevision,secondRevision,"Locator A→B must change the execution revision digest");
            JsonNode retained=getJson(port,api+"/jobs/"+firstId,auth).path("sourceProvenance");
            // Job-owned v4 source is reclaimed after archive publication
            // (awaited above), so availability flips to UNAVAILABLE; the
            // locator pins/digests themselves must survive unchanged.
            assertEquals("UNAVAILABLE",retained.path("snapshotState").asText(),retained.toString());
            ObjectNode retainedPins=((ObjectNode)retained.deepCopy());
            retainedPins.remove("snapshotState");retainedPins.remove("unavailableReason");
            retainedPins.remove("requiredAction");
            ObjectNode firstPins=((ObjectNode)firstProvenance.deepCopy());
            firstPins.remove("snapshotState");firstPins.remove("unavailableReason");
            firstPins.remove("requiredAction");
            assertEquals(firstPins,retainedPins,
                    "Accepted Job keeps locator A provenance after the authored descriptor moves to locator B");
            assertEquals(firstRevision,retained.path("revisions").path("executionRevisionDigest").path("revision").asText());
            assertFileCallSite(retained,"templates/CLOSURE/Pacs008.xml","templates/CLOSURE/template.yaml");
            awaitArchive(port,api,secondId,auth);
            String secondLog=readArchiveEntryText(port,api+"/jobs/"+secondId+"/artifacts/archive.zip",auth,"case.log");
            assertNotNull(secondLog);assertTrue(secondLog.contains("<template>beta-payload</template>"),secondLog);
            assertTrue(secondLog.contains("<nested>alpha-payload</nested>"),secondLog);
        } finally {
            try {tomcat.stop();tomcat.destroy();} catch(Exception ignored) {}
            if(oldConfig==null)System.clearProperty("att.server.config");else System.setProperty("att.server.config",oldConfig);
            if(oldHome==null)System.clearProperty("att.home");else System.setProperty("att.home",oldHome);
        }
    }

    @Test void packagedWarQuickLoadRejectsChangedDraftAndUsesJobOwnedSource() throws Exception {
        Path war=Path.of(System.getProperty("att.server.war"));assertTrue(Files.isRegularFile(war));
        Path home=createScheduledLocalRuntime();
        Files.createDirectories(home.resolve("config"));
        Path runtimeConfig=Files.writeString(home.resolve("config/config.yaml"),
                "schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments: {SIT: {}}\n"
                        +"testcase: {root: testcase}\ntemplates: {root: templates}\n");
        Path allowed=Files.createDirectories(temp.resolve("quick-load-source-allowed"));
        Path pkg=Files.createDirectories(allowed.resolve("quick"));
        Path template=Files.createDirectories(pkg.resolve("templates/QUICK_SOURCE")).resolve("template.yaml");
        Files.createDirectories(pkg.resolve("testcase"));
        String templateAText="schemaVersion: att-template/v3.6\nname: QUICK_SOURCE\n"
                +"description: Disposable packaged Quick Load source pin\nactions:\n"
                +"  identify: {type: log, message: quick-load-source-A}\n"
                +"  hold: {type: tool, call: '#{pause()}'}\n"
                +"  verify: {type: assert, assert: '#{1 == 2}'}\n";
        String templateBText=templateAText.replace("quick-load-source-A","quick-load-source-B")
                .replace("#{1 == 2}","#{1 == 1}");
        String templateCText=templateBText.replace("quick-load-source-B","quick-load-source-C")
                .replace("#{1 == 1}","#{1 == 2}");
        assertTrue(templateAText.contains("assert: '#{1 == 2}'"));
        assertTrue(templateBText.contains("assert: '#{1 == 1}'"));
        assertTrue(templateCText.contains("assert: '#{1 == 2}'"));
        Files.writeString(template,templateAText);
        Path tools=Files.createDirectories(pkg.resolve("tools"));
        Files.writeString(tools.resolve("pause.yaml"),
                "schemaVersion: att-tool/v1\nid: pause\nname: Pause\n"
                        +"description: Short local Quick Load lifecycle hold\n"
                        +"command: "+lifecycleToolCommand(5)+"\n"
                        +"stdoutFormat: text\narguments: {}\n");
        copySchemas(pkg);

        Path data=temp.resolve("quick-load-source-data");
        Path serverConfig=Files.writeString(temp.resolve("quick-load-source-server.yaml"),
                "server:\n  runtimeConfigPath: "+yaml(runtimeConfig)+"\n  dataDir: "+yaml(data)
                        +"\n  authenticationRequired: true\n"
                        +"  inlineLoad: {enabled: true}\n"
                        +"  inspection: {enabled: true, maxConcurrent: 1, queuedLimit: 2, timeoutMs: 30000}\n"
                        +"workers: {maxConcurrent: 1, queuedLimit: 1, maxConcurrentLoad: 1, heapMaxMb: 128}\n"
                        +"packages:\n  allowedRoots: ["+yaml(allowed)+"]\n"
                        +"  entries: {quick: "+yaml(pkg)+"}\n");
        Path users=Files.writeString(temp.resolve("quick-load-source-users.xml"),
                "<tomcat-users><role rolename=\"ATT_USER\"/><user username=\"att\" password=\"secret\" roles=\"ATT_USER\"/></tomcat-users>");
        String oldConfig=System.getProperty("att.server.config"),oldHome=System.getProperty("att.home");
        System.setProperty("att.server.config",serverConfig.toString());System.setProperty("att.home",home.toString());
        Tomcat tomcat=null;
        try {
            tomcat=startManagedWar(war,users);
            int port=tomcat.getConnector().getLocalPort();
            String api="/tools/att/api/v1",auth=basic("att"),origin="http://127.0.0.1:"+port;
            Path snapshots=data.resolve("job-source-closures/snapshots");
            Path leases=data.resolve("job-source-closures/leases");
            long baselineArchives=countMatchingFiles(snapshots,"*.zip");
            long baselineLeases=countMatchingFiles(leases,"*.json");
            Map<String,Object> definition=Map.of("packageId","quick",
                    "target",Map.of("type","template","id","QUICK_SOURCE"),"model","virtualUsers",
                    "input",Map.of("inputs",Map.of("value","fixture")),
                    "load",Map.of("users",1,"duration","1s"));

            JsonNode staleDraft=apiJsonResponse(port,"POST",api+"/drafts/quick-load",auth,origin,definition,201);
            assertEquals("validated",staleDraft.path("liveSourceApproval").path("status").asText(),staleDraft.toString());
            assertEquals(Boolean.FALSE,staleDraft.path("liveSourceApproval").path("dispatchable").asBoolean(true),
                    "Quick Load source approval remains review-only before job-owned admission");
            Files.writeString(template,templateBText);
            JsonNode rejected=apiJsonResponse(port,"POST",api+"/jobs/load",auth,origin,
                    Map.of("packageId","quick","draftId",staleDraft.path("draftId").asText()),409);
            assertEquals("ATT-SERVER-DRAFT-STALE",rejected.path("error").path("code").asText(),rejected.toString());
            assertEquals(baselineArchives,countMatchingFiles(snapshots,"*.zip"),
                    "A stale Quick Load draft must not create an execution snapshot");
            assertEquals(baselineLeases,countMatchingFiles(leases,"*.json"),
                    "A stale Quick Load draft must not retain a Job source owner");

            JsonNode freshDraft=apiJsonResponse(port,"POST",api+"/drafts/quick-load",auth,origin,definition,201);
            assertEquals("validated",freshDraft.path("liveSourceApproval").path("status").asText(),freshDraft.toString());
            assertEquals(Boolean.FALSE,freshDraft.path("liveSourceApproval").path("dispatchable").asBoolean(true),
                    "Quick Load source approval remains review-only before job-owned admission");
            JsonNode accepted=apiJsonResponse(port,"POST",api+"/jobs/load",auth,origin,
                    Map.of("packageId","quick","draftId",freshDraft.path("draftId").asText()),202);
            String jobId=accepted.path("jobId").asText();
            assertTrue(jobId.matches("J[A-F0-9]{16}"),accepted.toString());

            ManagedRunRow active=null;
            long activeDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(20);
            do {
                ManagedRunRow row=managedRunRow(tomcat,jobId);
                if(row!=null&&"RUNNING".equals(row.status())&&row.workerPid()!=null&&row.workerPid()>0) {
                    active=row;break;
                }
                Thread.sleep(20);
            } while(System.nanoTime()<activeDeadline);
            assertNotNull(active,"The accepted Quick Load must start its packaged Worker");
            assertFalse(active.requestSummary().path("sourceSnapshotOwnership").isObject(),
                    "Quick Load uses the Job-owned source contract, not managed H2 ownership");
            JsonNode activeView=getJson(port,api+"/jobs/"+jobId,auth);
            assertEquals(Boolean.TRUE,activeView.path("sourceSnapshotAvailable").asBoolean(false),activeView.toString());
            assertEquals(baselineArchives,countMatchingFiles(snapshots,"*.zip"),
                    "The Job-owned contract does not create a legacy source archive");
            assertEquals(baselineLeases,countMatchingFiles(leases,"*.json"),
                    "New v4 Jobs must not retain a legacy source archive owner");
            Path jobOwnedTemplate=data.resolve("jobs").resolve(jobId)
                    .resolve("source/package/templates/QUICK_SOURCE/template.yaml");
            assertEquals(templateBText,Files.readString(jobOwnedTemplate),
                    "The active Job-owned tree must hold the validated B source");

            Files.writeString(template,templateCText);
            JsonNode terminal=awaitTerminalJobStatus(port,api+"/jobs/"+jobId,auth);
            assertEquals("PASS",terminal.path("status").asText(),terminal.toString());
            JsonNode result=getJson(port,api+"/jobs/"+jobId+"/result",auth);
            assertEquals("PASS",result.path("job").path("status").asText(),result.toString());
            JsonNode archive=awaitArchive(port,api,jobId,auth);
            List<String> artifactPaths=java.util.stream.StreamSupport.stream(archive.path("items").spliterator(),false)
                    .map(item->item.path("path").asText()).toList();
            long reclaimDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
            while(Files.exists(jobOwnedTemplate,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    &&System.nanoTime()<reclaimDeadline)Thread.sleep(30);
            assertFalse(Files.exists(jobOwnedTemplate,java.nio.file.LinkOption.NOFOLLOW_LINKS),
                    "Published v4 artifacts reclaim the per-Job source tree");

            String workloadSummaryPath=artifactPaths.stream()
                    .filter(path->path.matches(".*details/v1/workloads/workload-\\d{4}/summary\\.json"))
                    .findFirst().orElse(null);
            assertNotNull(workloadSummaryPath,
                    "The LOAD artifact index must publish its versioned workload summary: "+artifactPaths);
            String workloadSummaryText=readArchiveEntryText(port,
                    api+"/jobs/"+jobId+"/artifacts/archive.zip",auth,workloadSummaryPath);
            assertNotNull(workloadSummaryText,workloadSummaryPath);
            JsonNode workloadSummary=ServerRuntime.JSON.readTree(workloadSummaryText);
            JsonNode metrics=workloadSummary.path("workload").path("metrics");
            assertTrue(metrics.path("success").isNumber()&&metrics.path("success").asLong()>0,
                    "The accepted B source must produce at least one successful LOAD sample: "+workloadSummary);
            assertTrue(metrics.path("failure").isNumber(),
                    "The accepted workload summary must report failures: "+workloadSummary);
            assertEquals(0,metrics.path("failure").asLong(),
                    "A/C carry the same-schema failing assertion; only the accepted B source passes: "+workloadSummary);
            long workerPid=active.workerPid();
            long exitDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
            while(ProcessHandle.of(workerPid).map(ProcessHandle::isAlive).orElse(false)
                    &&System.nanoTime()<exitDeadline)Thread.sleep(20);
            assertFalse(ProcessHandle.of(workerPid).map(ProcessHandle::isAlive).orElse(false),
                    "Terminal Quick Load must not leave its Worker process running");
            awaitSourceSnapshotUnavailable(port,api,jobId,auth);
            assertEquals(baselineArchives,countMatchingFiles(snapshots,"*.zip"),
                    "The Job-owned contract does not create a legacy source archive");
            assertEquals(baselineLeases,countMatchingFiles(leases,"*.json"),
                    "New v4 Jobs must not retain a legacy source archive owner");
            assertEquals(0,countMatchingFiles(data.resolve("managed-sources/managed"),"*"),
                    "Quick Load must not create a managed source tree");
            assertEquals(0,countMatchingFiles(data.resolve("managed-sources/metadata"),"*.json"),
                    "Quick Load must not create managed ownership metadata");

            JsonNode replay = getJson(port, api + "/jobs/" + jobId + "/replay", auth);
            assertTrue(replay.path("available").asBoolean(), replay.toString());
            JsonNode strictReplay = apiJsonResponse(port, "POST", api + "/jobs/" + jobId + "/replay-draft",
                    auth, origin, Map.of(), 409);
            assertEquals("ATT-SERVER-REPLAY-REVISION-CONFLICT",
                    strictReplay.path("error").path("code").asText(), strictReplay.toString());
            // Explicit-current replay uses a known passing synthetic revision after strict correctly rejects staleness.
            Files.writeString(template, templateBText);
            JsonNode replayDraft = apiJsonResponse(port, "POST", api + "/jobs/" + jobId + "/replay-draft",
                    auth, origin, Map.of("sourcePolicy", "current"), 201);
            assertEquals("att-job-replay-draft/v1", replayDraft.path("schemaVersion").asText(), replayDraft.toString());
            String replayJobId = apiJsonResponse(port, "POST", api + "/jobs/" + jobId + "/rerun", auth, origin,
                    Map.of("intentId", replayDraft.path("intentId").asText(), "confirm", true,
                            "sourcePolicy", "current"), 202)
                    .path("jobId").asText();
            JsonNode replayTerminal = awaitTerminalJobStatus(port, api + "/jobs/" + replayJobId, auth);
            assertEquals("PASS", replayTerminal.path("status").asText(), replayTerminal.toString());
        } finally {
            if(tomcat!=null)try{tomcat.stop();}finally{tomcat.destroy();}
            if(oldConfig==null)System.clearProperty("att.server.config");else System.setProperty("att.server.config",oldConfig);
            if(oldHome==null)System.clearProperty("att.home");else System.setProperty("att.home",oldHome);
        }
    }

    @Test void packagedWarDebugRejectsChangedDraftAndUsesJobOwnedSourceThroughWorkerExit() throws Exception {
        Path war=Path.of(System.getProperty("att.server.war"));assertTrue(Files.isRegularFile(war));
        Path home=createScheduledLocalRuntime();
        Files.createDirectories(home.resolve("config"));
        Path runtimeConfig=Files.writeString(home.resolve("config/config.yaml"),
                "schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments: {SIT: {}}\n"
                        +"testcase: {root: testcase}\ntemplates: {root: templates}\n");
        Path allowed=Files.createDirectories(temp.resolve("debug-source-allowed"));
        Path pkg=Files.createDirectories(allowed.resolve("managed"));
        Path template=Files.createDirectories(pkg.resolve("templates/DEBUG_SOURCE")).resolve("template.yaml");
        String templateText="schemaVersion: att-template/v3.6\nname: DEBUG_SOURCE\n"
                +"description: Disposable packaged DEBUG source pin\nactions:\n"
                +"  hold: {type: tool, call: '#{pause()}'}\n"
                +"  report: {type: log, message: debug-source-A}\n";
        Files.writeString(template,templateText);
        Files.writeString(template.getParent().resolve("debug.yaml"),
                "schemaVersion: att-debug/v1.2\ninputs: {}\n");
        Path tools=Files.createDirectories(pkg.resolve("tools"));
        Files.writeString(tools.resolve("pause.yaml"),
                "schemaVersion: att-tool/v1\nid: pause\nname: Pause\n"
                        +"description: Short local DEBUG source-pin hold\ncommand: "+lifecycleToolCommand(5)+"\n"
                        +"stdoutFormat: text\narguments: {}\n");
        copySchemas(pkg);

        Path data=temp.resolve("debug-source-data");
        Path serverConfig=Files.writeString(temp.resolve("debug-source-server.yaml"),
                "server:\n  runtimeConfigPath: "+yaml(runtimeConfig)+"\n  dataDir: "+yaml(data)
                        +"\n  authenticationRequired: true\n"
                        +"  inspection: {enabled: true, maxConcurrent: 1, queuedLimit: 2, timeoutMs: 30000}\n"
                        +"  managedSourceDispatch: {enabled: true, packageIds: [managed]}\n"
                        +"workers: {maxConcurrent: 1, queuedLimit: 1, heapMaxMb: 128}\n"
                        +"packages:\n  allowedRoots: ["+yaml(allowed)+"]\n"
                        +"  entries: {managed: "+yaml(pkg)+"}\n");
        Path users=Files.writeString(temp.resolve("debug-source-users.xml"),
                "<tomcat-users><role rolename=\"ATT_USER\"/><user username=\"att\" password=\"secret\" roles=\"ATT_USER\"/></tomcat-users>");
        String oldConfig=System.getProperty("att.server.config"),oldHome=System.getProperty("att.home");
        System.setProperty("att.server.config",serverConfig.toString());System.setProperty("att.home",home.toString());
        Tomcat tomcat=null;
        try {
            tomcat=startManagedWar(war,users);
            int port=tomcat.getConnector().getLocalPort();
            String api="/tools/att/api/v1",auth=basic("att"),origin="http://127.0.0.1:"+port;
            Path snapshots=data.resolve("job-source-closures/snapshots");
            Path leases=data.resolve("job-source-closures/leases");
            long baselineArchives=countMatchingFiles(snapshots,"*.zip");
            long baselineLeases=countMatchingFiles(leases,"*.json");
            Map<String,Object> definition=Map.of("packageId","managed",
                    "target",Map.of("type","template","id","DEBUG_SOURCE"),"input",Map.of());

            JsonNode staleDraft=apiJsonResponse(port,"POST",api+"/drafts/debug",auth,origin,definition,201);
            assertEquals("validated",staleDraft.path("liveSourceApproval").path("status").asText(),staleDraft.toString());
            assertEquals(Boolean.FALSE,staleDraft.path("liveSourceApproval").path("dispatchable").asBoolean(true),
                    "A DEBUG approval is validated for review before job-owned admission");
            Files.writeString(template,templateText.replace("debug-source-A","debug-source-B"));
            JsonNode rejected=apiJsonResponse(port,"POST",api+"/jobs/debug",auth,origin,
                    Map.of("packageId","managed","draftId",staleDraft.path("draftId").asText()),409);
            assertEquals("ATT-SERVER-DRAFT-STALE",rejected.path("error").path("code").asText(),rejected.toString());
            assertEquals(baselineArchives,countMatchingFiles(snapshots,"*.zip"),
                    "A stale draft must be rejected before creating a durable execution snapshot");
            assertEquals(baselineLeases,countMatchingFiles(leases,"*.json"),
                    "A stale draft must not leave a source owner behind");

            JsonNode freshDraft=apiJsonResponse(port,"POST",api+"/drafts/debug",auth,origin,definition,201);
            assertEquals("validated",freshDraft.path("liveSourceApproval").path("status").asText(),freshDraft.toString());
            assertEquals(Boolean.FALSE,freshDraft.path("liveSourceApproval").path("dispatchable").asBoolean(true),
                    "A DEBUG approval is validated for review before job-owned admission");
            JsonNode accepted=apiJsonResponse(port,"POST",api+"/jobs/debug",auth,origin,
                    Map.of("packageId","managed","draftId",freshDraft.path("draftId").asText()),202);
            String jobId=accepted.path("jobId").asText();
            assertTrue(jobId.matches("J[A-F0-9]{16}"),accepted.toString());

            ManagedRunRow active=null;
            long activeDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(20);
            do {
                ManagedRunRow row=managedRunRow(tomcat,jobId);
                if(row!=null&&"RUNNING".equals(row.status())&&row.workerPid()!=null&&row.workerPid()>0) {
                    active=row;break;
                }
                Thread.sleep(20);
            } while(System.nanoTime()<activeDeadline);
            assertNotNull(active,"The accepted DEBUG must start a real packaged Worker");
            assertFalse(active.requestSummary().path("sourceSnapshotOwnership").isObject(),
                    "DEBUG uses the Job-owned source contract, not managed H2 ownership");
            JsonNode activeView=getJson(port,api+"/jobs/"+jobId,auth);
            assertEquals(Boolean.TRUE,activeView.path("sourceSnapshotAvailable").asBoolean(false),activeView.toString());
            assertEquals(baselineArchives,countMatchingFiles(snapshots,"*.zip"),
                    "The Job-owned contract does not create a legacy source archive");
            assertEquals(baselineLeases,countMatchingFiles(leases,"*.json"),
                    "New v4 Jobs must not retain a legacy source archive owner");
            Path jobOwnedTemplate=data.resolve("jobs").resolve(jobId)
                    .resolve("source/package/templates/DEBUG_SOURCE/template.yaml");
            assertEquals(templateText.replace("debug-source-A","debug-source-B"),
                    Files.readString(jobOwnedTemplate),
                    "The active Job-owned tree must hold the freshly accepted B source");

            Files.writeString(template,templateText.replace("debug-source-A","debug-source-C"));
            JsonNode terminal=awaitTerminalJobStatus(port,api+"/jobs/"+jobId,auth);
            assertEquals("PASS",terminal.path("status").asText(),terminal.toString());
            JsonNode result=getJson(port,api+"/jobs/"+jobId+"/result",auth);
            assertEquals("PASS",result.path("job").path("status").asText(),result.toString());
            awaitArchive(port,api,jobId,auth);
            String output=readArchiveEntryText(port,api+"/jobs/"+jobId+"/artifacts/archive.zip",auth,"case.log");
            assertNotNull(output,"The terminal DEBUG must publish its Case output");
            assertTrue(output.contains("debug-source-B"),"The Worker must use the freshly accepted source: "+output);
            assertFalse(output.contains("debug-source-A"),output);
            assertFalse(output.contains("debug-source-C"),"Post-admission live edits must not change accepted output: "+output);
            long workerPid=active.workerPid();
            long exitDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
            while(ProcessHandle.of(workerPid).map(ProcessHandle::isAlive).orElse(false)
                    &&System.nanoTime()<exitDeadline)Thread.sleep(20);
            assertFalse(ProcessHandle.of(workerPid).map(ProcessHandle::isAlive).orElse(false),
                    "Terminal DEBUG must not leave its Worker process running");
            long reclaimDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
            while(Files.exists(jobOwnedTemplate,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    &&System.nanoTime()<reclaimDeadline)Thread.sleep(30);
            assertFalse(Files.exists(jobOwnedTemplate,java.nio.file.LinkOption.NOFOLLOW_LINKS),
                    "Published v4 artifacts reclaim the per-Job source tree");
            awaitSourceSnapshotUnavailable(port,api,jobId,auth);
            assertEquals(baselineArchives,countMatchingFiles(snapshots,"*.zip"),
                    "The Job-owned contract does not create a legacy source archive");
            assertEquals(baselineLeases,countMatchingFiles(leases,"*.json"),
                    "New v4 Jobs must not retain a legacy source archive owner");
            assertEquals(0,countMatchingFiles(data.resolve("managed-sources/managed"),"*"),
                    "DEBUG must not create a managed source tree");
            assertEquals(0,countMatchingFiles(data.resolve("managed-sources/metadata"),"*.json"),
                    "DEBUG must not create managed ownership metadata");
        } finally {
            if(tomcat!=null)try{tomcat.stop();}finally{tomcat.destroy();}
            if(oldConfig==null)System.clearProperty("att.server.config");else System.setProperty("att.server.config",oldConfig);
            if(oldHome==null)System.clearProperty("att.home");else System.setProperty("att.home",oldHome);
        }
    }

    @Test void packagedWarUpgradesSyntheticV462HistoryAndKeepsItReadable() throws Exception {
        Path war = Path.of(System.getProperty("att.server.war"));
        assertTrue(Files.isRegularFile(war), "Packaged 4.7.0 Server WAR must exist: " + war);
        Path localHome = createScheduledLocalRuntime();
        Path runtimeConfig = Files.writeString(Files.createDirectories(localHome.resolve("config"))
                        .resolve("config.yaml"),
                "schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments: {SIT: {}}\n"
                        + "testcase: {root: testcase}\ntemplates: {root: templates}\n");
        Path data = temp.resolve("v462-history-data");
        Path allowed = Files.createDirectories(temp.resolve("v462-history-packages"));
        Path packageRoot = Files.createDirectories(allowed.resolve("payments"));
        Path javaBin = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")
                        ? "java.exe" : "java");
        Path serverConfig = Files.writeString(temp.resolve("v462-history-server.yaml"),
                "server:\n  runtimeConfigPath: " + yaml(runtimeConfig) + "\n  dataDir: " + yaml(data)
                        + "\n  javaExecutable: " + yaml(javaBin) + "\n  authenticationRequired: true\n"
                        + "workers: {maxConcurrent: 1, queuedLimit: 1}\npackages:\n  allowedRoots: ["
                        + yaml(allowed) + "]\n  entries: {payments: " + yaml(packageRoot) + "}\n");
        Path users = Files.writeString(temp.resolve("v462-history-users.xml"),
                "<tomcat-users><role rolename=\"ATT_USER\"/><user username=\"att\" password=\"secret\" roles=\"ATT_USER\"/></tomcat-users>");

        // Seed synthetic v4.6.2 history and output under the historical Job directory layout.
        Files.createDirectories(data.resolve("db"));
        String databaseUrl = "jdbc:h2:file:" + data.resolve("db/att-server").toString().replace('\\', '/')
                + ";DB_CLOSE_ON_EXIT=FALSE;AUTO_SERVER=FALSE;WRITE_DELAY=0";
        java.sql.Driver driver = org.h2.Driver.load();
        java.util.Properties credentials = new java.util.Properties();
        credentials.setProperty("user", "sa");
        credentials.setProperty("password", "");
        String jobId = "J0000000000000462";
        Path historicalOutput = Files.createDirectories(data.resolve("jobs").resolve(jobId).resolve("output"));
        Files.writeString(historicalOutput.resolve("case.log"), "synthetic 4.6.2 historical output\n");
        try (java.sql.Connection connection = driver.connect(databaseUrl, credentials);
             java.sql.Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE jobs (job_id VARCHAR(80) PRIMARY KEY, command VARCHAR(16) NOT NULL, "
                    + "package_id VARCHAR(64) NOT NULL, principal VARCHAR(256) NOT NULL, status VARCHAR(24) NOT NULL, "
                    + "created_at VARCHAR(40) NOT NULL, started_at VARCHAR(40), finished_at VARCHAR(40), worker_pid BIGINT, "
                    + "worker_start_time VARCHAR(40), att_version VARCHAR(32) NOT NULL, exit_code INT, result_json CLOB, "
                    + "diagnostic_json CLOB, performance_json CLOB, request_summary CLOB NOT NULL)");
            try (java.sql.PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO jobs(job_id,command,package_id,principal,status,created_at,started_at,finished_at,"
                            + "worker_pid,worker_start_time,att_version,exit_code,result_json,diagnostic_json,performance_json,request_summary) "
                            + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
                insert.setString(1, jobId);
                insert.setString(2, "run");
                insert.setString(3, "payments");
                insert.setString(4, "att");
                insert.setString(5, "PASS");
                insert.setString(6, "2026-11-14T10:00:00Z");
                insert.setString(7, "2026-11-14T10:00:01Z");
                insert.setString(8, "2026-11-14T10:00:02Z");
                insert.setNull(9, java.sql.Types.BIGINT);
                insert.setNull(10, java.sql.Types.VARCHAR);
                insert.setString(11, "4.6.2");
                insert.setInt(12, 0);
                insert.setString(13, "{\"status\":\"PASS\",\"exitCode\":0,\"message\":\"synthetic 4.6.2 history\"}");
                insert.setString(14, "[]");
                insert.setString(15, "{}");
                insert.setString(16, "{\"command\":\"run\",\"target\":\"synthetic-462\"}");
                assertEquals(1, insert.executeUpdate());
            }
        }

        String oldConfig = System.getProperty("att.server.config");
        String oldHome = System.getProperty("att.home");
        System.setProperty("att.server.config", serverConfig.toString());
        System.setProperty("att.home", localHome.toString());
        Tomcat tomcat = null;
        try {
            tomcat = startManagedWar(war, users);
            int port = tomcat.getConnector().getLocalPort();
            String api = "/tools/att/api/v1";
            JsonNode historical = getJson(port, api + "/jobs/" + jobId, basic("att"));
            assertEquals(jobId, historical.path("jobId").asText(), historical.toString());
            assertEquals("4.6.2", historical.path("attVersion").asText(), historical.toString());
            assertEquals("PASS", historical.path("status").asText(), historical.toString());
            JsonNode result = getJson(port, api + "/jobs/" + jobId + "/result", basic("att"));
            assertEquals("PASS", result.path("job").path("status").asText(), result.toString());
            assertEquals("synthetic 4.6.2 history", result.path("result").path("message").asText(), result.toString());
        } finally {
            if (tomcat != null) try { tomcat.stop(); } finally { tomcat.destroy(); }
            if (oldConfig == null) System.clearProperty("att.server.config");
            else System.setProperty("att.server.config", oldConfig);
            if (oldHome == null) System.clearProperty("att.home");
            else System.setProperty("att.home", oldHome);
        }
    }

    @Test void newLocalRunOwnsOneTreeAndCleansTerminalSource() throws Exception {
        Path war=Path.of(System.getProperty("att.server.war"));assertTrue(Files.isRegularFile(war));
        Path home=createScheduledLocalRuntime();
        Files.createDirectories(home.resolve("config"));
        Path runtimeConfig=Files.writeString(home.resolve("config/config.yaml"),
                "schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments: {SIT: {}}\n"
                +"templates: {root: templates}\ntestcase: {root: testcase}\n");
        Path allowed=Files.createDirectories(temp.resolve("managed-war-allowed"));
        Path pkg=Files.createDirectories(allowed.resolve("managed"));
        Path simple=Files.createDirectories(pkg.resolve("templates/SIMPLE"));
        Path simpleTemplate=simple.resolve("template.yaml");
        String initialSimpleTemplate="schemaVersion: att-template/v3.6\nname: SIMPLE\n"
                +"description: Disposable packaged managed RUN\nactions:\n"
                +"  wait: {type: tool, call: '#{wait()}'}\n"
                +"  report: {type: log, message: packaged-managed-run-ok}\n";
        Files.writeString(simpleTemplate,initialSimpleTemplate);
        Path cancel=Files.createDirectories(pkg.resolve("templates/CANCEL"));
        Files.writeString(cancel.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: CANCEL\n"
                +"description: Disposable packaged managed RUN cancelled while its Worker is active\nactions:\n"
                +"  hold: {type: tool, call: '#{hold()}'}\n"
                +"  report: {type: log, message: packaged-managed-cancel-run-ok}\n");
        Path failed=Files.createDirectories(pkg.resolve("templates/FAIL"));
        Files.writeString(failed.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: FAIL\n"
                +"description: Disposable packaged managed RUN that returns a normal assertion failure\nactions:\n"
                +"  report: {type: log, message: packaged-managed-fail-run-started}\n"
                +"  fail: {type: assert, assert: '#{1 == 2}'}\n");
        Path tools=Files.createDirectories(pkg.resolve("tools"));
        Files.writeString(tools.resolve("wait.yaml"),"schemaVersion: att-tool/v1\nid: wait\nname: Wait\n"
                +"description: Short local Worker lifecycle hold\ncommand: "+lifecycleToolCommand(5)+"\n"
                +"stdoutFormat: text\narguments: {}\n");
        Files.writeString(tools.resolve("hold.yaml"),"schemaVersion: att-tool/v1\nid: hold\nname: Hold\n"
                +"description: Long-enough local Worker lifecycle hold for cancellation\ncommand: "+lifecycleToolCommand(20)+"\n"
                +"stdoutFormat: text\narguments: {}\n");
        Files.createDirectories(pkg.resolve("testcase"));
        Path workbook=pkg.resolve("testcase/cases.xlsx");
        try(var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook();var out=Files.newOutputStream(workbook)) {
            var sheet=book.createSheet("Cases");var header=sheet.createRow(0);
            header.createCell(0).setCellValue("ID");header.createCell(1).setCellValue("Tags");header.createCell(2).setCellValue("Template");
            var row=sheet.createRow(1);row.createCell(0).setCellValue("C1");row.createCell(1).setCellValue("smoke");
            row.createCell(2).setCellValue("name: SIMPLE");
            var cancelRow=sheet.createRow(2);cancelRow.createCell(0).setCellValue("C2");
            cancelRow.createCell(1).setCellValue("smoke");cancelRow.createCell(2).setCellValue("name: CANCEL");
            var failedRow=sheet.createRow(3);failedRow.createCell(0).setCellValue("C3");
            failedRow.createCell(1).setCellValue("smoke");failedRow.createCell(2).setCellValue("name: FAIL");book.write(out);
        }
        Files.writeString(pkg.resolve("testcase/cases.yaml"),"schemaVersion: att-sidecar/v2.2\nid: cases\nexcel:\n"
                +"  sheet: default=Cases\n  caseId: ID\n  tags: Tags\nstages:\n  - key: main\n"
                +"    template: Template\n    required: true\n");
        copySchemas(pkg);
        new att.api.DefaultAttService().snapshot(new att.api.SnapshotRequest(pkg,runtimeConfig,"SIT",
                List.of(workbook),null,Set.of(),false));

        Path data=temp.resolve("managed-war-data");
        Path config=Files.writeString(temp.resolve("managed-war-server.yaml"),
                "server:\n  runtimeConfigPath: "+yaml(runtimeConfig)+"\n  dataDir: "+yaml(data)
                +"\n  authenticationRequired: true\n  inspection: {enabled: true, maxConcurrent: 1, queuedLimit: 4, timeoutMs: 30000}\n"
                +"  managedSourceDispatch: {enabled: true, packageIds: [managed]}\nworkers:\n"
                +"  maxConcurrent: 1\n  queuedLimit: 1\n  heapMaxMb: 128\npackages:\n  allowedRoots: ["
                +yaml(allowed)+"]\n  entries: {managed: "+yaml(pkg)+"}\n");
        Path users=Files.writeString(temp.resolve("managed-war-users.xml"),
                "<tomcat-users><role rolename=\"ATT_USER\"/><role rolename=\"ATT_OPERATOR\"/>"
                        +"<user username=\"att\" password=\"secret\" roles=\"ATT_USER,ATT_OPERATOR\"/></tomcat-users>");
        String oldConfig=System.getProperty("att.server.config"),oldHome=System.getProperty("att.home");
        System.setProperty("att.server.config",config.toString());System.setProperty("att.home",home.toString());
        Tomcat tomcat=null;
        try {
            tomcat=startManagedWar(war,users);
            try(var stores=Files.newDirectoryStream(allowed,".managed.att-source-revisions-*")) {
                assertFalse(stores.iterator().hasNext(),"Fresh managed startup must not create a Package revision store");
            }
            int port=tomcat.getConnector().getLocalPort();String origin="http://127.0.0.1:"+port;
            String api="/tools/att/api/v1",auth=basic("att");
            JsonNode definition=ServerRuntime.JSON.readTree("""
                    {"schemaVersion":"att-execution/v1","executionType":"run","packageId":"managed",
                     "environment":"SIT","selection":{"caseIds":["cases.default.C1"]},"options":{"debug":false}}
                    """);
            Path snapshots=data.resolve("job-source-closures/snapshots"),leases=data.resolve("job-source-closures/leases");
            long oldZipCount=countMatchingFiles(snapshots,"*.zip"),oldLeaseCount=countMatchingFiles(leases,"*.json");
            Map<String,String> oldStorageBefore=sourceState(List.of(allowed,home.resolve("config"),
                    data.resolve("source-transactions"),data.resolve("job-source-closures"),
                    data.resolve("package-source-history")));
            JsonNode draft=apiJsonResponse(port,"POST",api+"/drafts/run",auth,origin,definition,201);
            assertEquals("validated",draft.path("liveSourceApproval").path("status").asText(),draft.toString());
            assertSourceStateEquals(oldStorageBefore,sourceState(List.of(allowed,home.resolve("config"),
                    data.resolve("source-transactions"),data.resolve("job-source-closures"),
                    data.resolve("package-source-history"))),
                    "Initial managed Validate must not change legacy storage");
            JsonNode accepted=apiJsonResponse(port,"POST",api+"/jobs/run",auth,origin,
                    Map.of("packageId","managed","draftId",draft.path("draftId").asText()),202);
            String jobId=accepted.path("jobId").asText();assertTrue(jobId.matches("J[A-F0-9]{16}"),accepted.toString());

            ManagedRunRow active=null;JsonNode summary=null;
            long activeDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
            do {
                ManagedRunRow row=managedRunRow(tomcat,jobId);
                if(row!=null&&"RUNNING".equals(row.status())&&row.workerPid()!=null
                        &&row.workerPid()>0&&!row.released()) {
                    active=row;summary=row.requestSummary();break;
                }
                Thread.sleep(10);
            } while(System.nanoTime()<activeDeadline);
            assertNotNull(active,"The accepted synthetic Job must expose an active H2 row before terminal cleanup");
            JsonNode binding=summary.path("sourceSnapshotOwnership");
            String handle=binding.path("handle").asText(),sourceDigest=binding.path("sourceDigest").asText();
            assertTrue(handle.matches("M[a-f0-9]{32}"),summary.toString());
            assertTrue(sourceDigest.matches("[a-f0-9]{64}"),summary.toString());
            assertTrue(binding.path("filePlansSize").asLong()>0,binding.toString());
            Path managedRoot=data.resolve("managed-sources/managed"),metadataRoot=data.resolve("managed-sources/metadata");
            Path ownedTree=managedRoot.resolve(handle),manifestPath=metadataRoot.resolve(handle+".json");
            assertTrue(Files.isDirectory(ownedTree,java.nio.file.LinkOption.NOFOLLOW_LINKS));
            long activeTreeBytes=regularFileBytes(ownedTree);
            assertTrue(activeTreeBytes>0,"The active managed source tree must contain the accepted fixture bytes");
            assertEquals(1,countMatchingFiles(managedRoot,"*"),"Only the accepted Job's managed tree may exist");
            assertEquals(1,countMatchingFiles(metadataRoot,"*.json"),"Only the accepted Job's ownership manifest may exist");
            JsonNode manifest=ServerRuntime.JSON.readTree(Files.readAllBytes(manifestPath));
            assertEquals("OWNED",manifest.path("state").asText(),manifest.toString());
            assertEquals(sourceDigest,manifest.path("sourceDigest").asText(),"H2 binding and manifest digest must match");
            assertEquals(binding.path("filePlansSha256").asText(),manifest.path("filePlansSha256").asText());
            assertEquals(binding.path("filePlansSize").asLong(),manifest.path("filePlansSize").asLong());
            Thread.sleep(100);
            assertEquals(activeTreeBytes,regularFileBytes(ownedTree),
                    "The protected Worker must read, not mutate, the accepted source tree");
            assertTrue(active.workerPid()!=null&&active.workerPid()>0,
                    "The running packaged Job must carry the real Worker process identity: "+active);
            assertNotNull(active.workerStartTime(),"The active Worker PID must be bound to a persisted process start time");
            assertEquals(oldZipCount,countMatchingFiles(snapshots,"*.zip"),"Managed RUN must not create an old source ZIP");
            assertEquals(oldLeaseCount,countMatchingFiles(leases,"*.json"),"Managed RUN must not create an old source lease");
            assertSourceStateEquals(oldStorageBefore,sourceState(List.of(allowed,home.resolve("config"),
                    data.resolve("source-transactions"),data.resolve("job-source-closures"),
                    data.resolve("package-source-history"))),
                    "Managed admission must not create legacy source stores before Worker completion");
            assertTrue(ProcessHandle.of(active.workerPid()).map(ProcessHandle::isAlive).orElse(false),
                    "The Worker must still be alive while the live Package is edited");
            Path stagedSimpleTemplate=ownedTree.resolve("package/templates/SIMPLE/template.yaml");
            assertEquals(initialSimpleTemplate,Files.readString(stagedSimpleTemplate));
            String updatedMessage="packaged-managed-run-after-live-edit";
            String updatedSimpleTemplate=initialSimpleTemplate.replace("packaged-managed-run-ok",updatedMessage);
            assertNotEquals(initialSimpleTemplate,updatedSimpleTemplate);
            Files.writeString(simpleTemplate,updatedSimpleTemplate);
            assertTrue(ProcessHandle.of(active.workerPid()).map(ProcessHandle::isAlive).orElse(false),
                    "The accepted Worker must remain alive across the live Package edit");
            assertEquals(initialSimpleTemplate,Files.readString(stagedSimpleTemplate),
                    "A live Package edit after admission must not alter the active Job's protected source");
            Map<String,String> storageAfterLiveEdit=sourceState(List.of(allowed,home.resolve("config"),
                    data.resolve("source-transactions"),data.resolve("job-source-closures"),
                    data.resolve("package-source-history")));
            String liveTemplateKey=allowed.toAbsolutePath().normalize()+"/managed/templates/SIMPLE/template.yaml";
            assertTrue(oldStorageBefore.containsKey(liveTemplateKey),"The live fixture must be present in the source-state baseline");
            assertNotNull(storageAfterLiveEdit.get(liveTemplateKey),"The edited live template must remain registered in the source inventory");
            Map<String,String> expectedStorageAfterLiveEdit=new java.util.TreeMap<>(oldStorageBefore);
            expectedStorageAfterLiveEdit.put(liveTemplateKey,storageAfterLiveEdit.get(liveTemplateKey));
            assertSourceStateEquals(expectedStorageAfterLiveEdit,storageAfterLiveEdit,
                    "The intentional live template edit must be the only change in the source/storage inventory");

            JsonNode terminal=awaitTerminalJobStatus(port,api+"/jobs/"+jobId,auth);
            assertEquals("PASS",terminal.path("status").asText(),getJson(port,api+"/jobs/"+jobId+"/result",auth).toString());
            JsonNode archive=awaitArchive(port,api,jobId,auth);
            assertTrue(archive.path("archiveStatus").asText().equals("READY"),archive.toString());
            String output=readArchiveEntryText(port,api+"/jobs/"+jobId+"/artifacts/archive.zip",auth,"case.log");
            assertNotNull(output);assertTrue(output.contains("packaged-managed-run-ok"),output);

            ManagedRunRow released=null;long releaseDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
            do {
                released=managedRunRow(tomcat,jobId);
                if(released!=null&&released.released()&&"WORKER_RESULT".equals(released.releaseReason())
                        &&!Files.exists(ownedTree,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        &&!Files.exists(manifestPath,java.nio.file.LinkOption.NOFOLLOW_LINKS))break;
                Thread.sleep(20);
            } while(System.nanoTime()<releaseDeadline);
            assertNotNull(released);assertTrue(released.released(),"H2 must retain the durable release receipt: "+released);
            assertEquals("PASS",released.status());assertEquals(0,released.exitCode());
            assertEquals("WORKER_RESULT",released.releaseReason());
            assertEquals(active.workerPid(),released.workerPid(),"The durable release must retain the Worker PID identity");
            assertEquals(active.workerStartTime(),released.workerStartTime(),"The durable release must retain the Worker start identity");
            assertFalse(Files.exists(ownedTree,java.nio.file.LinkOption.NOFOLLOW_LINKS));
            assertFalse(Files.exists(manifestPath,java.nio.file.LinkOption.NOFOLLOW_LINKS));
            assertEquals(0,countMatchingFiles(data.resolve("managed-sources/staging"),"*"));
            assertEquals(0,countMatchingFiles(managedRoot,"*"));assertEquals(0,countMatchingFiles(metadataRoot,"*.json"));
            assertEquals(oldZipCount,countMatchingFiles(snapshots,"*.zip"));
            assertEquals(oldLeaseCount,countMatchingFiles(leases,"*.json"));
            assertSourceStateEquals(expectedStorageAfterLiveEdit,sourceState(List.of(allowed,home.resolve("config"),
                    data.resolve("source-transactions"),data.resolve("job-source-closures"),
                    data.resolve("package-source-history"))),
                    "A new managed RUN must not write old Package/Config revisions, source archives, leases, or history");

            JsonNode refreshedDraft=apiJsonResponse(port,"POST",api+"/drafts/run",auth,origin,definition,201);
            assertEquals("validated",refreshedDraft.path("liveSourceApproval").path("status").asText(),refreshedDraft.toString());
            assertSourceStateEquals(expectedStorageAfterLiveEdit,sourceState(List.of(allowed,home.resolve("config"),
                    data.resolve("source-transactions"),data.resolve("job-source-closures"),
                    data.resolve("package-source-history"))),
                    "Managed Validate must not publish the live edit into legacy source storage");
            JsonNode refreshedAccepted=apiJsonResponse(port,"POST",api+"/jobs/run",auth,origin,
                    Map.of("packageId","managed","draftId",refreshedDraft.path("draftId").asText()),202);
            String refreshedJobId=refreshedAccepted.path("jobId").asText();
            ManagedRunRow refreshedActive=null;long refreshedActiveDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
            do {
                ManagedRunRow row=managedRunRow(tomcat,refreshedJobId);
                if(row!=null&&"RUNNING".equals(row.status())&&row.workerPid()!=null
                        &&row.workerPid()>0&&!row.released()) {refreshedActive=row;break;}
                Thread.sleep(10);
            } while(System.nanoTime()<refreshedActiveDeadline);
            assertNotNull(refreshedActive,"A fresh Validate after the live edit must admit a new managed RUN");
            JsonNode refreshedBinding=refreshedActive.requestSummary().path("sourceSnapshotOwnership");
            assertNotEquals(sourceDigest,refreshedBinding.path("sourceDigest").asText(),
                    "A new Job must bind to the updated live source digest");
            String refreshedHandle=refreshedBinding.path("handle").asText();
            Path refreshedTree=managedRoot.resolve(refreshedHandle),refreshedManifest=metadataRoot.resolve(refreshedHandle+".json");
            assertEquals(updatedSimpleTemplate,Files.readString(refreshedTree.resolve("package/templates/SIMPLE/template.yaml")));
            assertEquals(1,countMatchingFiles(managedRoot,"*"));assertEquals(1,countMatchingFiles(metadataRoot,"*.json"));
            JsonNode refreshedTerminal=awaitTerminalJobStatus(port,api+"/jobs/"+refreshedJobId,auth);
            assertEquals("PASS",refreshedTerminal.path("status").asText(),refreshedTerminal.toString());
            awaitArchive(port,api,refreshedJobId,auth);
            String refreshedOutput=readArchiveEntryText(port,api+"/jobs/"+refreshedJobId+"/artifacts/archive.zip",auth,"case.log");
            assertNotNull(refreshedOutput);assertTrue(refreshedOutput.contains(updatedMessage),refreshedOutput);
            ManagedRunRow refreshedReleased=null;long refreshedReleaseDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
            do {
                refreshedReleased=managedRunRow(tomcat,refreshedJobId);
                if(refreshedReleased!=null&&refreshedReleased.released()
                        &&"WORKER_RESULT".equals(refreshedReleased.releaseReason())
                        &&!Files.exists(refreshedTree,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        &&!Files.exists(refreshedManifest,java.nio.file.LinkOption.NOFOLLOW_LINKS))break;
                Thread.sleep(20);
            } while(System.nanoTime()<refreshedReleaseDeadline);
            assertNotNull(refreshedReleased);assertEquals("PASS",refreshedReleased.status());
            assertEquals("WORKER_RESULT",refreshedReleased.releaseReason());
            assertFalse(Files.exists(refreshedTree,java.nio.file.LinkOption.NOFOLLOW_LINKS));
            assertFalse(Files.exists(refreshedManifest,java.nio.file.LinkOption.NOFOLLOW_LINKS));
            assertSourceStateEquals(expectedStorageAfterLiveEdit,sourceState(List.of(allowed,home.resolve("config"),
                    data.resolve("source-transactions"),data.resolve("job-source-closures"),
                    data.resolve("package-source-history"))),
                    "The second managed RUN must not add legacy source-store writes after Validate");

            JsonNode cancelDefinition=ServerRuntime.JSON.readTree("""
                    {"schemaVersion":"att-execution/v1","executionType":"run","packageId":"managed",
                     "environment":"SIT","selection":{"caseIds":["cases.default.C2"]},"options":{"debug":false}}
                    """);
            JsonNode cancelDraft=apiJsonResponse(port,"POST",api+"/drafts/run",auth,origin,cancelDefinition,201);
            assertEquals("validated",cancelDraft.path("liveSourceApproval").path("status").asText(),cancelDraft.toString());
            JsonNode cancelAccepted=apiJsonResponse(port,"POST",api+"/jobs/run",auth,origin,
                    Map.of("packageId","managed","draftId",cancelDraft.path("draftId").asText()),202);
            String cancelledJobId=cancelAccepted.path("jobId").asText();
            assertTrue(cancelledJobId.matches("J[A-F0-9]{16}"),cancelAccepted.toString());
            ManagedRunRow cancelActive=null;
            long cancelActiveDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
            do {
                ManagedRunRow row=managedRunRow(tomcat,cancelledJobId);
                if(row!=null&&"RUNNING".equals(row.status())&&row.workerPid()!=null
                        &&row.workerPid()>0&&!row.released()) {cancelActive=row;break;}
                Thread.sleep(10);
            } while(System.nanoTime()<cancelActiveDeadline);
            assertNotNull(cancelActive,"The cancellable managed RUN must own its source while the Worker is active");
            JsonNode cancelBinding=cancelActive.requestSummary().path("sourceSnapshotOwnership");
            String cancelHandle=cancelBinding.path("handle").asText();
            Path cancelledTree=managedRoot.resolve(cancelHandle),cancelManifest=metadataRoot.resolve(cancelHandle+".json");
            assertTrue(Files.isDirectory(cancelledTree,java.nio.file.LinkOption.NOFOLLOW_LINKS));
            assertEquals(1,countMatchingFiles(managedRoot,"*"));
            assertEquals(1,countMatchingFiles(metadataRoot,"*.json"));
            JsonNode cancelManifestJson=ServerRuntime.JSON.readTree(Files.readAllBytes(cancelManifest));
            assertEquals("OWNED",cancelManifestJson.path("state").asText(),cancelManifestJson.toString());
            assertEquals(cancelBinding.path("sourceDigest").asText(),cancelManifestJson.path("sourceDigest").asText());
            assertEquals(cancelBinding.path("filePlansSha256").asText(),cancelManifestJson.path("filePlansSha256").asText());
            assertEquals(cancelBinding.path("filePlansSize").asLong(),cancelManifestJson.path("filePlansSize").asLong());
            ProcessHandle toolDescendant=awaitManagedToolDescendant(cancelActive.workerPid(),
                    WorkerLifecycleToolFixture.class.getName(),
                    System.nanoTime()+TimeUnit.SECONDS.toNanos(5));
            assertNotNull(toolDescendant,
                    "The running packaged Worker must expose its synthetic tool process descendant");
            long toolDescendantPid=toolDescendant.pid();
            var toolDescendantStart=toolDescendant.info().startInstant().orElseThrow(
                    ()->new AssertionError("The synthetic tool process must have a verifiable start identity"));
            JsonNode cancellation=apiJsonResponse(port,"DELETE",api+"/jobs/"+cancelledJobId,auth,origin,null,200);
            assertEquals("CANCELLED",cancellation.path("status").asText(),cancellation.toString());
            JsonNode cancelledTerminal=awaitTerminalJobStatus(port,api+"/jobs/"+cancelledJobId,auth);
            assertEquals("CANCELLED",cancelledTerminal.path("status").asText(),cancelledTerminal.toString());
            assertEquals("CANCELLED",getJson(port,api+"/jobs/"+cancelledJobId+"/result",auth)
                    .path("job").path("status").asText());
            awaitArchive(port,api,cancelledJobId,auth);
            ManagedRunRow cancelReleased=null;long cancelReleaseDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
            do {
                cancelReleased=managedRunRow(tomcat,cancelledJobId);
                if(cancelReleased!=null&&cancelReleased.released()
                        &&"WORKER_TERMINATED".equals(cancelReleased.releaseReason())
                        &&!Files.exists(cancelledTree,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        &&!Files.exists(cancelManifest,java.nio.file.LinkOption.NOFOLLOW_LINKS))break;
                Thread.sleep(20);
            } while(System.nanoTime()<cancelReleaseDeadline);
            assertNotNull(cancelReleased,"A running cancellation must retain its exact durable release receipt");
            assertEquals("CANCELLED",cancelReleased.status());
            assertEquals("WORKER_TERMINATED",cancelReleased.releaseReason());
            assertEquals(cancelActive.workerPid(),cancelReleased.workerPid());
            assertEquals(cancelActive.workerStartTime(),cancelReleased.workerStartTime());
            assertFalse(ProcessHandle.of(cancelActive.workerPid()).map(ProcessHandle::isAlive).orElse(false),
                    "The cancelled Worker process must have exited before source release");
            assertFalse(sameLiveProcess(toolDescendantPid,toolDescendantStart),
                    "The observed synthetic tool descendant must exit before source ownership is released");
            assertFalse(Files.exists(cancelledTree,java.nio.file.LinkOption.NOFOLLOW_LINKS));
            assertFalse(Files.exists(cancelManifest,java.nio.file.LinkOption.NOFOLLOW_LINKS));
            assertEquals(0,countMatchingFiles(data.resolve("managed-sources/staging"),"*"));
            assertEquals(0,countMatchingFiles(managedRoot,"*"));assertEquals(0,countMatchingFiles(metadataRoot,"*.json"));
            assertEquals(oldZipCount,countMatchingFiles(snapshots,"*.zip"));
            assertEquals(oldLeaseCount,countMatchingFiles(leases,"*.json"));
            assertSourceStateEquals(expectedStorageAfterLiveEdit,sourceState(List.of(allowed,home.resolve("config"),
                    data.resolve("source-transactions"),data.resolve("job-source-closures"),
                    data.resolve("package-source-history"))),
                    "A cancelled managed RUN must not write old Package/Config revisions, source archives, leases, or history");

            JsonNode failDefinition=ServerRuntime.JSON.readTree("""
                    {"schemaVersion":"att-execution/v1","executionType":"run","packageId":"managed",
                     "environment":"SIT","selection":{"caseIds":["cases.default.C3"]},"options":{"debug":false}}
                    """);
            JsonNode failDraft=apiJsonResponse(port,"POST",api+"/drafts/run",auth,origin,failDefinition,201);
            assertEquals("validated",failDraft.path("liveSourceApproval").path("status").asText(),failDraft.toString());
            assertSourceStateEquals(expectedStorageAfterLiveEdit,sourceState(List.of(allowed,home.resolve("config"),
                    data.resolve("source-transactions"),data.resolve("job-source-closures"),
                    data.resolve("package-source-history"))),
                    "FAIL Validate must not create legacy Package/Config storage");
            JsonNode failAccepted=apiJsonResponse(port,"POST",api+"/jobs/run",auth,origin,
                    Map.of("packageId","managed","draftId",failDraft.path("draftId").asText()),202);
            String failedJobId=failAccepted.path("jobId").asText();
            assertSourceStateEquals(expectedStorageAfterLiveEdit,sourceState(List.of(allowed,home.resolve("config"),
                    data.resolve("source-transactions"),data.resolve("job-source-closures"),
                    data.resolve("package-source-history"))),
                    "Managed FAIL admission must not create legacy Package/Config storage");
            JsonNode failedTerminal=awaitTerminalJobStatus(port,api+"/jobs/"+failedJobId,auth);
            assertEquals("FAIL",failedTerminal.path("status").asText(),failedTerminal.toString());
            assertSourceStateEquals(expectedStorageAfterLiveEdit,sourceState(List.of(allowed,home.resolve("config"),
                    data.resolve("source-transactions"),data.resolve("job-source-closures"),
                    data.resolve("package-source-history"))),
                    "The terminal FAIL status lookup must not create legacy Package/Config storage");
            JsonNode failedResult=getJson(port,api+"/jobs/"+failedJobId+"/result",auth);
            assertEquals("FAIL",failedResult.path("job").path("status").asText(),failedResult.toString());
            assertSourceStateEquals(expectedStorageAfterLiveEdit,sourceState(List.of(allowed,home.resolve("config"),
                    data.resolve("source-transactions"),data.resolve("job-source-closures"),
                    data.resolve("package-source-history"))),
                    "Reading a terminal managed FAIL result must not create legacy Package/Config storage");
            awaitArchive(port,api,failedJobId,auth);
            assertSourceStateEquals(expectedStorageAfterLiveEdit,sourceState(List.of(allowed,home.resolve("config"),
                    data.resolve("source-transactions"),data.resolve("job-source-closures"),
                    data.resolve("package-source-history"))),
                    "Reading a terminal managed FAIL archive must not create legacy Package/Config storage");
            JsonNode failRequestSummary=null;ManagedRunRow failedReleased=null;
            Path failedTree=null,failedManifest=null;
            long failReleaseDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
            do {
                failedReleased=managedRunRow(tomcat,failedJobId);
                if(failedReleased!=null&&failedReleased.released()
                        &&"WORKER_RESULT".equals(failedReleased.releaseReason())) {
                    failRequestSummary=failedReleased.requestSummary();
                    String failedHandle=failRequestSummary.path("sourceSnapshotOwnership").path("handle").asText();
                    failedTree=managedRoot.resolve(failedHandle);failedManifest=metadataRoot.resolve(failedHandle+".json");
                    if(!Files.exists(failedTree,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                            &&!Files.exists(failedManifest,java.nio.file.LinkOption.NOFOLLOW_LINKS))break;
                }
                Thread.sleep(20);
            } while(System.nanoTime()<failReleaseDeadline);
            assertNotNull(failRequestSummary,"A failed managed RUN must have a durable terminal release receipt");
            assertEquals("FAIL",failedReleased.status());assertEquals("WORKER_RESULT",failedReleased.releaseReason());
            assertNotNull(failedReleased.exitCode());assertNotEquals(0,failedReleased.exitCode());
            assertFalse(Files.exists(failedTree,java.nio.file.LinkOption.NOFOLLOW_LINKS),
                    "The durable failure receipt must be followed by terminal source cleanup");
            assertFalse(Files.exists(failedManifest,java.nio.file.LinkOption.NOFOLLOW_LINKS),
                    "The durable failure receipt must be followed by ownership metadata cleanup");
            assertEquals(0,countMatchingFiles(managedRoot,"*"));assertEquals(0,countMatchingFiles(metadataRoot,"*.json"));
            assertEquals(oldZipCount,countMatchingFiles(snapshots,"*.zip"));
            assertEquals(oldLeaseCount,countMatchingFiles(leases,"*.json"));
            assertSourceStateEquals(expectedStorageAfterLiveEdit,sourceState(List.of(allowed,home.resolve("config"),
                    data.resolve("source-transactions"),data.resolve("job-source-closures"),
                    data.resolve("package-source-history"))),
                    "A failed managed RUN must not write old Package/Config revisions, source archives, leases, or history");

            tomcat.stop();tomcat.destroy();tomcat=null;
            Tomcat restarted=startManagedWar(war,users);
            try {
                int restartedPort=restarted.getConnector().getLocalPort();String restartedApi="/tools/att/api/v1";
                assertEquals("PASS",getJson(restartedPort,restartedApi+"/jobs/"+jobId,auth).path("status").asText());
                assertEquals("PASS",getJson(restartedPort,restartedApi+"/jobs/"+refreshedJobId,auth).path("status").asText());
                ManagedRunRow afterRestart=managedRunRow(restarted,jobId);
                assertNotNull(afterRestart);assertTrue(afterRestart.released());
                assertEquals("WORKER_RESULT",afterRestart.releaseReason());
                assertEquals(active.workerPid(),afterRestart.workerPid());
                assertEquals(active.workerStartTime(),afterRestart.workerStartTime());
                ManagedRunRow refreshedAfterRestart=managedRunRow(restarted,refreshedJobId);
                assertNotNull(refreshedAfterRestart);assertTrue(refreshedAfterRestart.released());
                assertEquals("PASS",refreshedAfterRestart.status());
                assertEquals("WORKER_RESULT",refreshedAfterRestart.releaseReason());
                assertEquals(refreshedActive.workerPid(),refreshedAfterRestart.workerPid());
                assertEquals(refreshedActive.workerStartTime(),refreshedAfterRestart.workerStartTime());
                assertEquals("CANCELLED",getJson(restartedPort,restartedApi+"/jobs/"+cancelledJobId,auth)
                        .path("status").asText());
                ManagedRunRow cancelledAfterRestart=managedRunRow(restarted,cancelledJobId);
                assertNotNull(cancelledAfterRestart);assertTrue(cancelledAfterRestart.released());
                assertEquals("WORKER_TERMINATED",cancelledAfterRestart.releaseReason());
                assertEquals(cancelActive.workerPid(),cancelledAfterRestart.workerPid());
                assertEquals(cancelActive.workerStartTime(),cancelledAfterRestart.workerStartTime());
                assertFalse(Files.exists(cancelledTree,java.nio.file.LinkOption.NOFOLLOW_LINKS));
                assertFalse(Files.exists(cancelManifest,java.nio.file.LinkOption.NOFOLLOW_LINKS));
                assertEquals("FAIL",getJson(restartedPort,restartedApi+"/jobs/"+failedJobId,auth).path("status").asText());
                ManagedRunRow failedAfterRestart=managedRunRow(restarted,failedJobId);
                assertNotNull(failedAfterRestart);assertTrue(failedAfterRestart.released());
                assertEquals("FAIL",failedAfterRestart.status());assertEquals("WORKER_RESULT",failedAfterRestart.releaseReason());
                assertEquals(failedReleased.workerPid(),failedAfterRestart.workerPid());
                assertEquals(failedReleased.workerStartTime(),failedAfterRestart.workerStartTime());
                assertFalse(Files.exists(failedTree,java.nio.file.LinkOption.NOFOLLOW_LINKS));
                assertFalse(Files.exists(failedManifest,java.nio.file.LinkOption.NOFOLLOW_LINKS));
                assertFalse(Files.exists(ownedTree,java.nio.file.LinkOption.NOFOLLOW_LINKS));
                assertFalse(Files.exists(manifestPath,java.nio.file.LinkOption.NOFOLLOW_LINKS));
                assertSourceStateEquals(expectedStorageAfterLiveEdit,sourceState(List.of(allowed,home.resolve("config"),
                        data.resolve("source-transactions"),data.resolve("job-source-closures"),
                        data.resolve("package-source-history"))),
                        "Terminal managed Job restart must not alter legacy source storage");
            } finally {restarted.stop();restarted.destroy();}
        } finally {
            if(tomcat!=null)try{tomcat.stop();}finally{tomcat.destroy();}
            if(oldConfig==null)System.clearProperty("att.server.config");else System.setProperty("att.server.config",oldConfig);
            if(oldHome==null)System.clearProperty("att.home");else System.setProperty("att.home",oldHome);
        }
    }

    private static ManagedRunRow managedRunRow(Tomcat tomcat,String jobId) throws Exception {
        // Observe the WAR's own JobStore connection/driver. Opening the same file through
        // Failsafe's parent classloader creates a second H2 engine and collides on MVStore's lock.
        org.apache.catalina.Container child=tomcat.getHost().findChild("/tools/att");
        if(!(child instanceof org.apache.catalina.Context context))
            throw new IllegalStateException("Packaged ATT context is unavailable for the H2 observer");
        Object runtime=context.getServletContext().getAttribute(ServerBootstrap.RUNTIME);
        if(runtime==null)throw new IllegalStateException("Packaged ATT runtime is unavailable for the H2 observer");
        var storeField=runtime.getClass().getDeclaredField("store");storeField.setAccessible(true);
        Object store=storeField.get(runtime);
        var connect=store.getClass().getDeclaredMethod("connect");connect.setAccessible(true);
        try(var connection=(java.sql.Connection)connect.invoke(store);
            var query=connection.prepareStatement("SELECT status,exit_code,worker_pid,worker_start_time,managed_source_released,managed_source_release_reason,request_summary FROM jobs WHERE job_id=?")) {
            query.setString(1,jobId);
            try(var rows=query.executeQuery()) {
                if(!rows.next())return null;
                int exit=rows.getInt(2);Integer exitCode=rows.wasNull()?null:exit;
                long pid=rows.getLong(3);Long workerPid=rows.wasNull()?null:pid;
                return new ManagedRunRow(rows.getString(1),exitCode,workerPid,rows.getString(4),
                        rows.getBoolean(5),rows.getString(6),ServerRuntime.JSON.readTree(rows.getString(7)));
            }
        }
    }

    @Test void packagedWarH2ObserverUsesRuntimeOwnedConnection() throws Exception {
        Path war=Path.of(System.getProperty("att.server.war"));assertTrue(Files.isRegularFile(war));
        Path home=createScheduledLocalRuntime();Files.createDirectories(home.resolve("config"));
        Path runtimeConfig=Files.writeString(home.resolve("config/config.yaml"),
                "schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments: {SIT: {}}\n"
                        +"templates: {root: templates}\ntestcase: {root: testcase}\n");
        Path data=Files.createDirectories(temp.resolve("h2-observer-data"));
        Path packages=Files.createDirectories(temp.resolve("h2-observer-packages"));
        Path config=Files.writeString(temp.resolve("h2-observer-server.yaml"),
                "server:\n  runtimeConfigPath: "+yaml(runtimeConfig)+"\n  dataDir: "+yaml(data)
                        +"\n  authenticationRequired: true\nworkers: {maxConcurrent: 1, queuedLimit: 1, heapMaxMb: 128}\n"
                        +"packages:\n  allowedRoots: ["+yaml(packages)+"]\n  entries: {}\n");
        Path users=Files.writeString(temp.resolve("h2-observer-users.xml"),
                "<tomcat-users><role rolename=\"ATT_USER\"/><user username=\"att\" password=\"secret\" roles=\"ATT_USER\"/></tomcat-users>");
        String oldConfig=System.getProperty("att.server.config"),oldHome=System.getProperty("att.home");
        System.setProperty("att.server.config",config.toString());System.setProperty("att.home",home.toString());
        Tomcat tomcat=null;
        try {
            tomcat=startManagedWar(war,users);
            var context=(org.apache.catalina.Context)tomcat.getHost().findChild("/tools/att");
            assertNotNull(context);assertTrue(context.getState().isAvailable());
            assertNull(managedRunRow(tomcat,"J0000000000000000"),
                    "The observer must query the live WAR H2 engine without opening a competing MVStore file owner");
        } finally {
            if(tomcat!=null)try{tomcat.stop();}finally{tomcat.destroy();}
            if(oldConfig==null)System.clearProperty("att.server.config");else System.setProperty("att.server.config",oldConfig);
            if(oldHome==null)System.clearProperty("att.home");else System.setProperty("att.home",oldHome);
        }
    }

    private static Map<String,String> sourceState(List<Path> roots) throws Exception {
        Map<String,String> state=new java.util.TreeMap<>();
        for(Path root:roots) {
            String label=root.toAbsolutePath().normalize().toString();
            if(!Files.exists(root,java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                state.put(label,"MISSING");continue;
            }
            try(var paths=Files.walk(root)) {
                for(Path path:(Iterable<Path>)paths.sorted()::iterator) {
                    var attrs=Files.readAttributes(path,java.nio.file.attribute.BasicFileAttributes.class,
                            java.nio.file.LinkOption.NOFOLLOW_LINKS);
                    String relative=root.equals(path)?".":root.relativize(path).toString().replace('\\','/');
                    String mode;
                    try {mode=java.nio.file.attribute.PosixFilePermissions.toString(
                            Files.getPosixFilePermissions(path,java.nio.file.LinkOption.NOFOLLOW_LINKS));}
                    catch(UnsupportedOperationException unsupported){mode="unsupported";}
                    String value=attrs.isSymbolicLink()?"LINK|"+mode+"|"+Files.readSymbolicLink(path)
                            :attrs.isDirectory()?"DIR|"+mode
                            :attrs.isRegularFile()?"FILE|"+mode+"|"+attrs.size()+"|"+sha256(Files.readAllBytes(path))
                            :"OTHER|"+mode;
                    state.put(label+"/"+relative,value);
                }
            }
        }
        return state;
    }

    private static void assertSourceStateEquals(Map<String,String> expected,Map<String,String> actual,String message) {
        Set<String> paths=new java.util.TreeSet<>();paths.addAll(expected.keySet());paths.addAll(actual.keySet());
        List<String> changes=paths.stream().filter(path->!java.util.Objects.equals(expected.get(path),actual.get(path)))
                .map(path->path+": "+expected.get(path)+" -> "+actual.get(path)).toList();
        assertTrue(changes.isEmpty(),()->message+"; changed entries: "+changes);
    }

    private static String sha256(byte[] bytes) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static long countMatchingFiles(Path directory,String glob) throws Exception {
        if(!Files.isDirectory(directory))return 0;
        try(var entries=Files.newDirectoryStream(directory,glob)) {
            long count=0;for(Path ignored:entries)count++;
            return count;
        }
    }

    private static long regularFileBytes(Path root) throws Exception {
        long total=0;
        try(var paths=Files.walk(root)) {
            for(Path path:(Iterable<Path>)paths::iterator) {
                var attrs=Files.readAttributes(path,java.nio.file.attribute.BasicFileAttributes.class,
                        java.nio.file.LinkOption.NOFOLLOW_LINKS);
                if(attrs.isRegularFile())total=Math.addExact(total,attrs.size());
            }
        }
        return total;
    }

    private static ProcessHandle awaitManagedToolDescendant(long workerPid,String commandLineMarker,long deadlineNanos)
            throws Exception {
        do {
            ProcessHandle worker=ProcessHandle.of(workerPid).orElse(null);
            if(worker!=null)try(var descendants=worker.descendants()) {
                ProcessHandle tool=descendants.filter(ProcessHandle::isAlive)
                        .filter(handle->handle.info().commandLine().map(command->command.contains(commandLineMarker)).orElse(false))
                        .findFirst().orElse(null);
                if(tool!=null)return tool;
            }
            Thread.sleep(10);
        } while(System.nanoTime()<deadlineNanos);
        return null;
    }

    private static boolean sameLiveProcess(long pid,java.time.Instant start) {
        ProcessHandle process=ProcessHandle.of(pid).orElse(null);
        if(process==null||!process.isAlive())return false;
        java.time.Instant currentStart=process.info().startInstant().orElse(null);
        return currentStart==null||start.equals(currentStart);
    }

    private Tomcat startManagedWar(Path war,Path users) throws Exception {
        Tomcat tomcat=new Tomcat();tomcat.setBaseDir(temp.resolve("managed-war-tomcat-"+System.nanoTime()).toString());
        tomcat.setPort(0);tomcat.getConnector().setProperty("address","127.0.0.1");
        MemoryRealm realm=new MemoryRealm();realm.setPathname(users.toString());tomcat.getEngine().setRealm(realm);
        ((StandardHost)tomcat.getHost()).setUnpackWARs(false);tomcat.addWebapp("/tools/att",war.toString());tomcat.start();
        return tomcat;
    }

    private static void assertFileCallSite(JsonNode provenance,String canonicalPath,String callerPath) {
        List<String> sites=fileCallSites(provenance,canonicalPath);
        assertFalse(sites.isEmpty(),"Missing FILE dependency "+canonicalPath+": "+provenance);
        assertTrue(sites.stream().anyMatch(site->site.contains(callerPath)),
                "Expected caller "+callerPath+" for "+canonicalPath+": "+sites);
    }

    private static List<String> fileCallSites(JsonNode provenance,String canonicalPath) {
        List<String> sites=new java.util.ArrayList<>();
        for(JsonNode dependency:provenance.path("dependencyClosure")) {
            if(!"FILE".equals(dependency.path("kind").asText()))continue;
            if(!canonicalPath.equals(dependency.path("canonicalPath").asText()))continue;
            sites.add(dependency.path("callSite").asText());
        }
        return sites;
    }

    private PackagedWarModeCapture exercisePackagedWarMode(Path war,Path home,Path allowed,Path pkg,Path users,
                                                           boolean prewarm) throws Exception {
        Path config=Files.writeString(temp.resolve("parity-server-"+prewarm+".yaml"),"server:\n  runtimeConfigPath: "+yaml(home.resolve("config/config.yaml"))
                +"\n  dataDir: "+yaml(temp.resolve("parity-data-"+prewarm))+"\n  javaExecutable: "+yaml(Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name","").toLowerCase().contains("win")?"java.exe":"java"))
                +"\n  authenticationRequired: true\n  inspection: {enabled: true, maxConcurrent: 1, queuedLimit: 4, timeoutMs: 30000, heapMaxMb: 256}\n"
                +"workers:\n  maxConcurrent: 1\n  queuedLimit: 1\n  heapMaxMb: 128\n"
                +(prewarm?"  executionPool: {enabled: true, minIdle: 1, maxIdle: 1, heapBudgetMb: 128, packageIds: [parity]}\n":"")
                +"packages:\n  allowedRoots: ["+yaml(allowed)+"]\n  entries: {parity: "+yaml(pkg)+"}\n");
        System.setProperty("att.server.config",config.toString());System.setProperty("att.home",home.toString());
        Tomcat tomcat=new Tomcat();tomcat.setBaseDir(temp.resolve("parity-tomcat-"+prewarm).toString());tomcat.setPort(0);tomcat.getConnector();
        MemoryRealm realm=new MemoryRealm();realm.setPathname(users.toString());tomcat.getEngine().setRealm(realm);
        ((StandardHost)tomcat.getHost()).setUnpackWARs(false);
        org.apache.catalina.Context context=tomcat.addWebapp("/tools/att",war.toString());
        try {
            tomcat.start();assertTrue(context.getState().isAvailable());
            int port=tomcat.getConnector().getLocalPort();String api="/tools/att/api/v1",auth=basic("att"),origin="http://127.0.0.1:"+port;
            Object runtime=context.getServletContext().getAttribute("att.server.runtime");
            long runLease=prewarm?awaitPrewarmedPids(runtime).get(0):0L;
            PackagedExecutionCapture run=executePackagedDraft(port,api,auth,origin,"run","PARITY","PASS",prewarm);
            long debugLease=prewarm?awaitPrewarmedPids(runtime).get(0):0L;
            if(prewarm)assertEquals(runLease,debugLease,"A source-pinned packaged RUN must leave the idle Worker untouched before DEBUG");
            PackagedExecutionCapture debug=executePackagedDraft(port,api,auth,origin,"debug","PARITY","PASS",prewarm);
            long failedRunLease=prewarm?awaitPrewarmedPids(runtime).get(0):0L;
            if(prewarm)assertEquals(debugLease,failedRunLease,"A source-pinned packaged DEBUG must leave the idle Worker untouched before a failing RUN");
            PackagedExecutionCapture failedRun=executePackagedDraft(port,api,auth,origin,"run","PARITY_FAIL","FAIL",prewarm);
            long failedDebugLease=prewarm?awaitPrewarmedPids(runtime).get(0):0L;
            if(prewarm)assertEquals(failedRunLease,failedDebugLease,"A source-pinned failed RUN must leave the idle Worker untouched before DEBUG");
            PackagedExecutionCapture failedDebug=executePackagedDraft(port,api,auth,origin,"debug","PARITY_FAIL","FAIL",prewarm);
            if(prewarm)assertEquals(failedDebugLease,awaitPrewarmedPids(runtime).get(0),
                    "A source-pinned failed DEBUG must leave the idle Worker untouched");
            PackagedExecutionCapture cancelledRun=executePackagedInterruptedDraft(port,api,auth,origin,pkg,runtime,
                    "run","HOLD",true,prewarm);
            PackagedExecutionCapture cancelledDebug=executePackagedInterruptedDraft(port,api,auth,origin,pkg,runtime,
                    "debug","HOLD",true,prewarm);
            PackagedExecutionCapture timedOutRun=executePackagedInterruptedDraft(port,api,auth,origin,pkg,runtime,
                    "run","TIMEOUT",false,prewarm);
            PackagedExecutionCapture timedOutDebug=executePackagedInterruptedDraft(port,api,auth,origin,pkg,runtime,
                    "debug","TIMEOUT",false,prewarm);
            long loadLease=prewarm?awaitPrewarmedPids(runtime).get(0):0L;
            String loadDispatch=executePackagedOneShotControlJob(port,api,auth,origin,"load",
                    Map.of("packageId","parity","scenario","load/smoke.yaml","environment","SIT"),"PASS");
            assertEquals("cold",loadDispatch,"LOAD must stay on its cold one-shot path when prewarm is enabled");
            if(prewarm)assertEquals(loadLease,awaitPrewarmedPids(runtime).get(0),"LOAD must leave the READY RUN/DEBUG Worker untouched");
            long validateLease=prewarm?awaitPrewarmedPids(runtime).get(0):0L;
            Files.deleteIfExists(pkg.resolve("tools/started"));
            String validateDispatch=executePackagedOneShotControlJob(port,api,auth,origin,"validate",
                    Map.of("packageId","parity","validationScope","package"),"PASS");
            assertEquals("cold",validateDispatch,"Public Validate must retain its durable cold one-shot semantics");
            assertFalse(Files.exists(pkg.resolve("tools/started")),"Public Validate must not invoke package Tools");
            if(prewarm)assertEquals(validateLease,awaitPrewarmedPids(runtime).get(0),"Validate must leave the READY RUN/DEBUG Worker untouched");
            assertEquals("att-validation-records/v1",getJson(port,api+"/version",auth).path("validationRecordsApiVersion").asText());
            JsonNode templateCatalog=getJson(port,api+"/packages/parity/resources?type=template&limit=100",auth);
            JsonNode parityTemplate=null;
            for(JsonNode item:templateCatalog.path("items"))if("PARITY".equals(item.path("logicalId").asText()))parityTemplate=item;
            assertNotNull(parityTemplate,templateCatalog.toString());
            JsonNode asyncAccepted=apiJsonResponse(port,"POST",api+"/validations",auth,origin,
                    Map.of("command","validate","targetKind","template","packageId","parity",
                            "target",parityTemplate.path("resourceId").asText()),202);
            String validationId=asyncAccepted.path("validationId").asText();
            long validationDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(20);JsonNode validationRecord;
            do {
                validationRecord=getJson(port,api+"/validations/"+validationId,auth);
                if(!List.of("QUEUED","RUNNING").contains(validationRecord.path("status").asText()))break;
                Thread.sleep(25);
            } while(System.nanoTime()<validationDeadline);
            assertEquals("COMPLETED",validationRecord.path("status").asText(),validationRecord.toString());
            assertEquals("PASS",validationRecord.path("overallStatus").asText(),validationRecord.toString());
            assertEquals("att-validation/v1",validationRecord.path("report").path("schemaVersion").asText());
            JsonNode validationList=getJson(port,api+"/validations?limit=100",auth);
            assertTrue(java.util.stream.StreamSupport.stream(validationList.path("items").spliterator(),false)
                    .anyMatch(item->validationId.equals(item.path("validationId").asText())));
            assertFalse(java.util.stream.StreamSupport.stream(validationList.path("items").spliterator(),false)
                    .anyMatch(item->item.has("report")),
                    "List responses must leave potentially large reports on the record endpoint");
            if(prewarm)assertEquals(validateLease,awaitPrewarmedPids(runtime).get(0),"Validation records must leave the READY RUN/DEBUG Worker untouched");
            return new PackagedWarModeCapture(run,debug,failedRun,failedDebug,cancelledRun,cancelledDebug,timedOutRun,timedOutDebug);
        } finally {try{tomcat.stop();}finally{tomcat.destroy();}}
    }

    private String executePackagedOneShotControlJob(int port,String api,String auth,String origin,String command,
                                                    Map<String,Object> request,String expectedStatus) throws Exception {
        JsonNode accepted=apiJsonResponse(port,"POST",api+"/jobs/"+command,auth,origin,request,202);
        String id=accepted.path("jobId").asText();
        JsonNode job=awaitTerminalJobStatus(port,api+"/jobs/"+id,auth);
        assertEquals(expectedStatus,job.path("status").asText(),command+" terminal result: "+getJson(port,api+"/jobs/"+id+"/result",auth));
        return job.path("performance").path("workerDispatch").asText();
    }

    private PackagedExecutionCapture executePackagedDraft(int port,String api,String auth,String origin,
                                                          String type,String template,String expectedStatus,
                                                          boolean prewarm) throws Exception {
        Map<String,Object> definition=type.equals("run")
                ?Map.of("schemaVersion","att-execution/v1","executionType","run","packageId","parity","environment","SIT",
                        "target",Map.of("type","template","id",template),"input",Map.of(),"options",Map.of("debug",false))
                :Map.of("packageId","parity","target",Map.of("type","template","id",template),"input",Map.of());
        JsonNode draft=apiJsonResponse(port,"POST",api+(type.equals("run")?"/drafts/run":"/drafts/debug"),auth,origin,definition,201);
        JsonNode accepted=apiJsonResponse(port,"POST",api+"/jobs/"+type,auth,origin,
                Map.of("packageId","parity","draftId",draft.path("draftId").asText()),202);
        String id=accepted.path("jobId").asText(),jobPath=api+"/jobs/"+id;
        JsonNode job=awaitJobStatus(port,jobPath,auth,expectedStatus);
        String dispatch=job.path("performance").path("workerDispatch").asText();
        assertEquals("cold",dispatch,type+" source-pinned Job must use the isolated cold Worker");
        String logData=sseDataUntil(port,jobPath+"/events",auth,"packaged-war-parity");
        assertTrue(logData.contains("packaged-war-parity"),type+" must preserve the packaged Worker log event");
        JsonNode result=getJson(port,jobPath+"/result",auth);
        assertEquals(expectedStatus,result.path("job").path("status").asText(),result.toString());
        JsonNode archive=awaitArchive(port,api,id,auth);
        List<String> artifactPaths=java.util.stream.StreamSupport.stream(archive.path("items").spliterator(),false)
                .map(item->item.path("path").asText()).sorted().toList();
        List<String> primaryReports=java.util.stream.StreamSupport.stream(archive.path("primaryReports").spliterator(),false)
                .map(item->item.path("path").asText()).sorted().toList();
        assertFalse(artifactPaths.isEmpty(),"A completed packaged Job must publish its verified artifact archive");
        return new PackagedExecutionCapture(dispatch,job.path("status").asText(),result.path("job").path("status").asText(),
                artifactPaths,primaryReports,true);
    }

    private PackagedExecutionCapture executePackagedInterruptedDraft(int port,String api,String auth,String origin,
                                                                     Path pkg,Object runtime,String type,String template,
                                                                     boolean cancel,boolean prewarm) throws Exception {
        long previousLease=prewarm?awaitPrewarmedPids(runtime).get(0):0L;
        Map<String,Object> definition=type.equals("run")
                ?Map.of("schemaVersion","att-execution/v1","executionType","run","packageId","parity","environment","SIT",
                        "target",Map.of("type","template","id",template),"input",Map.of(),"options",Map.of("debug",false))
                :Map.of("packageId","parity","target",Map.of("type","template","id",template),"input",Map.of());
        JsonNode draft=apiJsonResponse(port,"POST",api+(type.equals("run")?"/drafts/run":"/drafts/debug"),auth,origin,definition,201);
        JsonNode accepted=apiJsonResponse(port,"POST",api+"/jobs/"+type,auth,origin,
                Map.of("packageId","parity","draftId",draft.path("draftId").asText()),202);
        String id=accepted.path("jobId").asText(),jobPath=api+"/jobs/"+id;
        Path output=jobOutputDirectory(runtime,id);
        long startDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(20);
        while((!outputHas(output,"started")||!outputHas(output,"heartbeat"))&&System.nanoTime()<startDeadline)Thread.sleep(10);
        assertTrue(outputHas(output,"started")&&outputHas(output,"heartbeat"),type+" "+template+" Tool must start before cancellation/timeout evidence");
        if(cancel) {
            JsonNode cancelled=apiJsonResponse(port,"DELETE",api+"/jobs/"+id,auth,origin,null,200);
            assertEquals("CANCELLED",cancelled.path("status").asText());
        }
        JsonNode job=awaitTerminalJobStatus(port,jobPath,auth);
        String dispatch=job.path("performance").path("workerDispatch").asText();
        assertEquals("cold",dispatch,type+" "+template+" source-pinned Job must use the isolated cold Worker");
        JsonNode result=getJson(port,jobPath+"/result",auth);
        assertEquals(job.path("status").asText(),result.path("job").path("status").asText(),result.toString());
        JsonNode archive=awaitArchive(port,api,id,auth);
        if("TIMEOUT".equals(template)) {
            String caseLog=readArchiveEntryText(port,api+"/jobs/"+id+"/artifacts/archive.zip",auth,"case.log");
            assertNotNull(caseLog,type+" archived Case log must preserve Tool timeout evidence");
            assertTrue(caseLog.contains("status: TIMEOUT")&&caseLog.contains("timeoutMs: 5000"),
                    type+" archived Case log must identify the action timeout: "+caseLog);
        }
        List<String> artifactPaths=java.util.stream.StreamSupport.stream(archive.path("items").spliterator(),false)
                .map(item->item.path("path").asText()).sorted().toList();
        List<String> primaryReports=java.util.stream.StreamSupport.stream(archive.path("primaryReports").spliterator(),false)
                .map(item->item.path("path").asText()).sorted().toList();
        assertHeartbeatStopped(output,type+" "+template+" Tool must stop writing after cleanup");
        if(prewarm)assertEquals(previousLease,awaitPrewarmedPids(runtime).get(0),
                "A source-pinned "+type+" must leave the idle prewarmed Worker untouched");
        return new PackagedExecutionCapture(dispatch,job.path("status").asText(),result.path("job").path("status").asText(),
                artifactPaths,primaryReports,false);
    }

    private static void assertPackagedParity(PackagedExecutionCapture cold,PackagedExecutionCapture warm,
                                             String type,String expectedStatus) {
        assertPackagedParity(cold,warm,type,expectedStatus,true);
    }

    private static void assertPackagedTimeout(PackagedExecutionCapture capture,String label) {
        assertNotEquals("PASS",capture.status(),label+" Tool timeout must be a terminal failure");
    }

    private static void assertPackagedParity(PackagedExecutionCapture cold,PackagedExecutionCapture warm,
                                             String type,String expectedStatus,boolean requireLogMarker) {
        if(expectedStatus!=null) {
            assertEquals(expectedStatus,cold.status(),type+" cold Job status");
            assertEquals(expectedStatus,warm.status(),type+" warm Job status");
        }
        assertEquals(cold.status(),warm.status(),type+" terminal status");
        assertEquals(cold.resultStatus(),warm.resultStatus(),type+" result status");
        assertEquals(cold.artifactPaths(),warm.artifactPaths(),type+" artifact inventory");
        assertEquals(cold.primaryReports(),warm.primaryReports(),type+" primary report inventory");
        if(requireLogMarker)assertTrue(cold.loggedParityMarker()&&warm.loggedParityMarker(),type+" logs must remain visible across dispatch modes");
    }

    private static List<Long> awaitPrewarmedPids(Object runtime) throws Exception {
        var stats=runtime.getClass().getDeclaredMethod("executionPoolStatistics");stats.setAccessible(true);
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(20);
        while(System.nanoTime()<deadline) {
            Map<?,?> values=(Map<?,?>)stats.invoke(runtime);
            Number ready=(Number)values.get("ready");
            if(ready!=null&&ready.intValue()>0) {
                var poolField=runtime.getClass().getDeclaredField("executionWorkers");poolField.setAccessible(true);
                Object pool=poolField.get(runtime);var ownedField=pool.getClass().getDeclaredField("owned");ownedField.setAccessible(true);
                List<Long> pids=new java.util.ArrayList<>();
                synchronized(pool) {
                    var owned=(List<?>)ownedField.get(pool);
                    for(Object idle:owned) {
                        var processField=idle.getClass().getDeclaredField("process");processField.setAccessible(true);
                        Process process=(Process)processField.get(idle);
                        if(process!=null&&process.isAlive())pids.add(process.pid());
                    }
                }
                if(!pids.isEmpty())return List.copyOf(pids);
            }
            Thread.sleep(25);
        }
        fail("The deployed WAR did not become ready with a prewarmed Worker");return List.of();
    }

    private static Path jobOutputDirectory(Object runtime,String jobId) throws Exception {
        var output=runtime.getClass().getDeclaredMethod("outputDirectoryForJob",String.class);output.setAccessible(true);
        return (Path)output.invoke(runtime,jobId);
    }

    private static boolean outputHas(Path root,String name) { return outputFile(root,name)!=null; }
    private static Path outputFile(Path root,String name) {
        if(root==null||!Files.isDirectory(root))return null;
        try(var paths=Files.walk(root)) {
            return paths.filter(path->path.getFileName()!=null&&name.equals(path.getFileName().toString())).findFirst().orElse(null);
        } catch(Exception unavailable) { return null; }
    }

    private static void assertHeartbeatStopped(Path output,String message) throws Exception {
        Path heartbeat=outputFile(output,"heartbeat");
        if(heartbeat==null) {
            Thread.sleep(250);
            assertNull(outputFile(output,"heartbeat"),message+" (heartbeat reappeared after output cleanup)");
            return;
        }
        String stoppedValue=readHeartbeatIfPresent(heartbeat);
        Thread.sleep(250);
        String laterValue=readHeartbeatIfPresent(heartbeat);
        if(stoppedValue==null||laterValue==null) {
            Thread.sleep(250);
            assertNull(outputFile(output,"heartbeat"),message+" (heartbeat reappeared after output cleanup)");
            return;
        }
        assertEquals(stoppedValue,laterValue,message);
    }

    private static String readHeartbeatIfPresent(Path heartbeat) throws Exception {
        try { return Files.readString(heartbeat); }
        catch(java.nio.file.NoSuchFileException cleanedUp) { return null; }
    }

    @Test
    void issue512SyntheticFixtureRunsThroughPackagedWar() throws Exception {
        Path war=Path.of(System.getProperty("att.server.war"));
        assertTrue(Files.isRegularFile(war));
        Path fixture=Path.of("att-server/src/test/resources/issue-512/phase4-5").toAbsolutePath().normalize();
        Path fixturePackage=fixture.resolve("packages/payments");
        Path home=createScheduledLocalRuntime();
        Path runtimeConfig=home.resolve("config/config.yaml");
        Files.createDirectories(runtimeConfig.getParent());
        Files.copy(fixture.resolve("runtime/config/config.yaml"),runtimeConfig,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Path packages=Files.createDirectories(temp.resolve("issue512-packages"));
        Path pkg=packages.resolve("payments");
        try(var entries=Files.walk(fixturePackage)) {
            for(Path source:(Iterable<Path>)entries::iterator) {
                Path target=pkg.resolve(fixturePackage.relativize(source));
                if(Files.isDirectory(source))Files.createDirectories(target);
                else {Files.createDirectories(target.getParent());Files.copy(source,target);}
            }
        }
        copySchemas(pkg);
        Path config=Files.writeString(temp.resolve("issue512-server.yaml"),
                "server:\n  runtimeConfigPath: "+yaml(runtimeConfig)+"\n  dataDir: "+yaml(temp.resolve("issue512-data"))
                        +"\n  authenticationRequired: true\n  inlineLoad: {enabled: true}\n"
                        +"  inspection:\n    enabled: true\n    redaction:\n      enabled: true\n"
                        +"  security:\n    checkCrossOrigin: true\n"
                        +"workers:\n  maxConcurrent: 1\n  queuedLimit: 1\n"
                        +"packages:\n  allowedRoots: ["+yaml(packages)+"]\n  entries: {payments: "+yaml(pkg)+"}\n");
        Path users=Files.writeString(temp.resolve("issue512-users.xml"),
                "<tomcat-users><role rolename=\"ATT_USER\"/><user username=\"att\" password=\"secret\" roles=\"ATT_USER\"/></tomcat-users>");
        String oldConfig=System.getProperty("att.server.config"),oldHome=System.getProperty("att.home");
        System.setProperty("att.server.config",config.toString());
        System.setProperty("att.home",home.toString());
        Tomcat tomcat=null;
        try {
            tomcat=startManagedWar(war,users);
            int port=tomcat.getConnector().getLocalPort();
            String api="/tools/att/api/v1",auth=basic("att"),origin="http://127.0.0.1:"+port;

            JsonNode validation=apiJsonResponse(port,"POST",api+"/jobs/validate",auth,origin,
                    Map.of("packageId","payments","validationScope","package"),202);
            JsonNode validated=awaitTerminalJobStatus(port,api+"/jobs/"+validation.path("jobId").asText(),auth);
            assertEquals("PASS",validated.path("status").asText(),validated.toString());

            Object scenarioValue;
            try(InputStream input=Files.newInputStream(pkg.resolve("load/phase4-positive.yaml"))) {
                scenarioValue=new org.yaml.snakeyaml.Yaml(new org.yaml.snakeyaml.constructor.SafeConstructor(
                        new org.yaml.snakeyaml.LoaderOptions())).load(input);
            }
            JsonNode draft=apiJsonResponse(port,"POST",api+"/drafts/load",auth,origin,
                    Map.of("packageId","payments","scenario",ServerRuntime.JSON.valueToTree(scenarioValue)),201);
            String draftId=draft.path("draftId").asText();
            assertTrue(draftId.matches("A[A-F0-9]{32}"),draft.toString());
            String sourceDigest=draft.path("liveSourceApproval").path("identity").path("sourceDigest").asText();
            assertTrue(sourceDigest.matches("[a-f0-9]{64}"),draft.toString());
            String previewYaml=draft.path("previewYaml").asText();
            assertTrue(draft.path("redacted").asBoolean(),draft.toString());
            assertTrue(previewYaml.contains("$EXTERNAL/message"),previewYaml);
            assertFalse(previewYaml.contains("PHASE4_SYNTHETIC_PASS"),
                    "The authenticated LOAD draft preview must keep synthetic input values redacted.");
            JsonNode reviewedDraft=getJson(port,api+"/drafts/"+draftId,auth);
            assertEquals(sourceDigest,reviewedDraft.path("liveSourceApproval").path("identity").path("sourceDigest").asText());

            JsonNode accepted=apiJsonResponse(port,"POST",api+"/jobs/load",auth,origin,
                    Map.of("packageId","payments","draftId",draftId),202);
            String jobId=accepted.path("jobId").asText();
            JsonNode terminal=awaitTerminalJobStatus(port,api+"/jobs/"+jobId,auth);
            assertEquals("PASS",terminal.path("status").asText(),getJson(port,api+"/jobs/"+jobId+"/result",auth).toString());
            JsonNode result=getJson(port,api+"/jobs/"+jobId+"/result",auth).path("result");
            JsonNode metrics=result.path("summary").path("metrics");
            assertTrue(metrics.path("completed").asLong()>0,result.toString());
            assertTrue(metrics.path("success").asLong()>0,result.toString());
            assertEquals(0,metrics.path("runtimeError").asLong(),result.toString());
            JsonNode archive=awaitArchive(port,api,jobId,auth);
            assertEquals("READY",archive.path("archiveStatus").asText(),archive.toString());
            JsonNode reportStatus=getJson(port,api+"/jobs/"+jobId+"/artifacts/status",auth);
            assertEquals("READY",reportStatus.path("archiveStatus").asText(),reportStatus.toString());
            assertTrue(reportStatus.path("reportPath").isTextual(),reportStatus.toString());
            assertTrue(archive.path("primaryReports").findValuesAsText("path").contains(reportStatus.path("reportPath").asText()),
                    reportStatus.toString());
            assertTrue(archive.path("primaryReports").size()>0,archive.toString());
        } finally {
            try {if(tomcat!=null){try{tomcat.stop();}finally{tomcat.destroy();}}}
            finally {
                if(oldConfig==null)System.clearProperty("att.server.config");else System.setProperty("att.server.config",oldConfig);
                if(oldHome==null)System.clearProperty("att.home");else System.setProperty("att.home",oldHome);
            }
        }
    }

    @Test
    void packagedWarPublishesRunAndMultiWorkloadLoadArchives() throws Exception {
        Path war=Path.of(System.getProperty("att.server.war"));
        assertTrue(Files.isRegularFile(war));
        Path home=createScheduledLocalRuntime();
        Path packages=Files.createDirectories(temp.resolve("packages"));
        Path pkg=Files.createDirectory(packages.resolve("payments"));
        writeScheduledPackage(pkg,home);
        copySchemas(pkg);
        String expandedMessage="EXPANDED_ENTRY_BEGIN "+"x".repeat(8000)+" EXPANDED_ENTRY_END";
        Path expandedTemplate=pkg.resolve("templates/SCHEDULED/template.yaml");
        Files.writeString(expandedTemplate,Files.readString(expandedTemplate).replace("scheduled Load integration",expandedMessage));
        Files.writeString(pkg.resolve("templates/SCHEDULED/debug.yaml"),"schemaVersion: att-debug/v1.2\ninputs: {}\n");
        try(var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook();var out=Files.newOutputStream(pkg.resolve("testcase/archive.xlsx"))) {
            var sheet=book.createSheet("Cases");var header=sheet.createRow(0);header.createCell(0).setCellValue("ID");header.createCell(1).setCellValue("Template");header.createCell(2).setCellValue("Tags");
            var row=sheet.createRow(1);row.createCell(0).setCellValue("C1");row.createCell(1).setCellValue("name: SCHEDULED");row.createCell(2).setCellValue("smoke");book.write(out);
        }
        Files.writeString(pkg.resolve("testcase/archive.yaml"),"schemaVersion: att-sidecar/v2.2\nid: archive\nexcel:\n  sheet: default=Cases\n  caseId: ID\n  tags: Tags\nstages:\n  - key: main\n    template: Template\n    required: true\n");
        new att.api.DefaultAttService().snapshot(new att.api.SnapshotRequest(pkg,home.resolve("config/config.yaml"),"SIT",List.of(pkg.resolve("testcase/archive.xlsx")),null,Set.of(),false));
        Files.writeString(pkg.resolve("load/archive.yaml"),
                "schemaVersion: att-load/v1.6\nevidence:\n  mode: all\nworkloads:\n"
                +"  - id: first\n    target: {type: template, id: SCHEDULED}\n    load: {users: 2, warmup: 0ms, rampUp: 10s, duration: 10s, rampDown: 10s}\n    execution: {thinkTime: 1s}\n"
                +"  - id: second\n    target: {type: template, id: SCHEDULED}\n    load: {users: 2, warmup: 0ms, rampUp: 10s, duration: 10s, rampDown: 10s}\n    execution: {thinkTime: 1s}\n");
        Path config=Files.writeString(temp.resolve("server.yaml"),
                "server:\n  runtimeConfigPath: "+yaml(home.resolve("config/config.yaml"))+"\n  dataDir: "+yaml(temp.resolve("data"))+"\n  authenticationRequired: true\n"
                +"  liveOutput: {maxEntryChars: 16000, maxEntryLines: 100}\n"
                +"workers:\n  maxConcurrent: 1\n  queuedLimit: 1\npackages:\n  allowedRoots:\n    - "+yaml(packages)+"\n  entries:\n    payments: "+yaml(pkg)+"\n");
        Path users=Files.writeString(temp.resolve("users.xml"),"<tomcat-users><role rolename=\"ATT_USER\"/><role rolename=\"ATT_ADMIN\"/>"
                +"<user username=\"att\" password=\"secret\" roles=\"ATT_USER\"/><user username=\"colleague\" password=\"secret\" roles=\"ATT_USER\"/>"
                +"<user username=\"admin\" password=\"secret\" roles=\"ATT_ADMIN\"/></tomcat-users>");
        String oldConfig=System.getProperty("att.server.config"),oldHome=System.getProperty("att.home");
        System.setProperty("att.server.config",config.toString());System.setProperty("att.home",home.toString());
        Tomcat tomcat=new Tomcat();tomcat.setBaseDir(temp.resolve("tomcat").toString());tomcat.setPort(0);tomcat.getConnector();
        MemoryRealm realm=new MemoryRealm();realm.setPathname(users.toString());tomcat.getEngine().setRealm(realm);
        ((StandardHost)tomcat.getHost()).setUnpackWARs(false);org.apache.catalina.Context deployedContext=tomcat.addWebapp("/tools/att",war.toString());
        try {
            tomcat.start();int port=tomcat.getConnector().getLocalPort();String origin="http://127.0.0.1:"+port,api="/tools/att/api/v1";
            String auth=basic("att"),peer=basic("colleague"),admin=basic("admin");
            JsonNode monitoring=getJson(port,api+"/monitoring",auth);
            assertEquals("att-monitoring/v1",monitoring.path("schemaVersion").asText(),monitoring.toString());
            assertTrue(monitoring.path("capturedAt").isTextual());assertTrue(monitoring.path("process").isObject());
            assertTrue(monitoring.path("journal").isObject());assertTrue(monitoring.path("storage").isObject());
            assertFalse(monitoring.toString().contains(temp.resolve("data").toString()),"Monitoring must not expose Server data paths");
            assertEquals(200,get(port,api+"/monitoring",admin),"Container ADMIN can read the safe Monitoring projection");
            assertEquals(401,get(port,api+"/monitoring",null));
            assertEquals(403,get(port,api+"/metrics",auth),"The raw metrics endpoint remains system-admin-only");
            assertEquals(200,get(port,api+"/metrics",admin));
            var fixtures=new java.util.ArrayList<Map<String,Object>>();
            for(String command:List.of("run","load")) {
                Object input="run".equals(command)?Map.of("packageId","payments","suites",List.of("testcase/archive.xlsx"),"liveOutputMaxEntryChars",1,"liveOutputMaxEntryLines",1)
                        :Map.of("packageId","payments","scenario","load/archive.yaml");
                String id=apiJsonResponse(port,"POST",api+"/jobs/"+command,auth,origin,input,202).path("jobId").asText();
                JsonNode index=awaitArchive(port,api,id,peer);
                JsonNode overview=getJson(port,api+"/jobs/"+id+"/artifacts/status",peer);
                assertEquals("READY",overview.path("archiveStatus").asText(),overview.toString());
                assertTrue(overview.path("summaryVerified").asBoolean(),overview.toString());
                if("load".equals(command)) {
                    assertTrue(overview.path("reportPath").isTextual(),overview.toString());
                    assertTrue(index.path("primaryReports").findValuesAsText("path").contains(overview.path("reportPath").asText()),overview.toString());
                } else {
                    assertTrue(overview.path("reportPath").isNull(),overview.toString());
                    assertFalse(overview.has("loadReportV2"),"Non-LOAD Jobs must not expose LOAD report status");
                }
                JsonNode journal=getJson(port,api+"/monitoring/jobs/"+id+"/journal",peer);
                assertEquals(id,journal.path("jobId").asText());assertTrue(journal.path("metricsAvailable").isBoolean());
                if(journal.path("metricsAvailable").asBoolean())assertTrue(journal.path("journalBytes").isIntegralNumber(),journal.toString());
                else assertTrue(journal.path("journalBytes").isNull(),journal.toString());
                if("run".equals(command)) {
                    String replay=sseDataUntil(port,api+"/jobs/"+id+"/events",peer,"EXPANDED_ENTRY_END");
                    assertTrue(replay.contains(expandedMessage),"Configured console preview must survive Worker, journal and SSE replay: "+replay);
                }
                assertEquals("PASS",getJson(port,api+"/jobs/"+id,peer).path("status").asText(),getJson(port,api+"/jobs/"+id+"/result",peer).toString());
                assertTrue(index.path("primaryReports").size()>0,index.toString());
                String archiveRoute=api+"/jobs/"+id+"/artifacts/archive.zip";
                HttpURLConnection download=open(port,archiveRoute,peer);byte[] bytes;
                try {
                    assertEquals(200,download.getResponseCode());assertEquals("application/zip",download.getContentType());
                    assertTrue(download.getHeaderField("Content-Disposition").contains("attachment"));
                    try(var in=download.getInputStream()){bytes=in.readAllBytes();}
                } finally {download.disconnect();}
                Path zip=Files.write(temp.resolve(id+".zip"),bytes);JsonNode manifest=ServerRuntime.JSON.valueToTree(ArtifactArchive.verify(zip,true));
                assertEquals(bytes.length,index.path("archiveSizeBytes").asLong());
                long metricsDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
                JsonNode archiveMetrics;
                do {
                    archiveMetrics=getJson(port,api+"/jobs/"+id,peer).path("archiveMetrics");
                    if("READY".equals(archiveMetrics.path("outcome").asText()))break;
                    Thread.sleep(20);
                }while(System.nanoTime()<metricsDeadline);
                assertEquals("READY",archiveMetrics.path("outcome").asText(),archiveMetrics.toString());
                assertEquals(bytes.length,archiveMetrics.path("zipBytes").asLong());
                assertTrue(archiveMetrics.path("includedEntries").asLong()>0);
                assertFalse(archiveMetrics.toString().contains(pkg.toString()));
                Path extracted=Files.createDirectory(temp.resolve(id+"-offline"));
                Set<String> previewPaths=new java.util.LinkedHashSet<>();
                Set<String> previewExtensions=new java.util.HashSet<>();
                for(JsonNode entry:manifest.path("entries")) {
                    String logical=entry.path("path").asText();
                    String extension=logical.substring(logical.lastIndexOf('.')+1).toLowerCase(java.util.Locale.ROOT);
                    if(entry.path("preview").asBoolean()&&(previewExtensions.add(extension)||entry.path("report").asBoolean()))previewPaths.add(logical);
                }
                try(var archive=new java.util.zip.ZipFile(zip.toFile())) {
                    for(JsonNode entry:manifest.path("entries")) {
                        String logical=entry.path("path").asText();String extension=logical.substring(logical.lastIndexOf('.')+1).toLowerCase(java.util.Locale.ROOT);byte[] published;
                        try(var in=archive.getInputStream(archive.getEntry(logical))){published=in.readAllBytes();}
                        if(previewPaths.contains(logical)) {
                            HttpURLConnection preview=open(port,api+"/jobs/"+id+"/artifacts/view/"+encodeEntry(logical),peer);
                            try {
                                assertEquals(200,preview.getResponseCode(),logical);assertTrue(preview.getHeaderField("Cache-Control").contains("no-store"));
                                assertFalse(preview.getHeaderField("Content-Disposition").contains("attachment"));
                                byte[] viewed;
                                try(var in=preview.getInputStream()){viewed=in.readAllBytes();}
                                Set<String> projectedTextExtensions=Set.of(
                                        "txt","log","json","yaml","yml","xml","html","htm","css","csv","md");
                                if(projectedTextExtensions.contains(extension)) {
                                    String previewText=new String(viewed,java.nio.charset.StandardCharsets.UTF_8);
                                    assertFalse(previewText.contains(pkg.toString()),logical+" exposed the Package root");
                                } else assertArrayEquals(published,viewed,logical);
                                if(entry.path("report").asBoolean())assertTrue(preview.getHeaderField("Content-Security-Policy").contains("sandbox allow-scripts"));
                                else assertTrue(preview.getHeaderField("Content-Security-Policy").contains("sandbox; default-src 'none'"));
                                assertTrue(preview.getHeaderField("Content-Security-Policy").contains("frame-ancestors 'self'"));
                            } finally {preview.disconnect();}
                        }
                        Path target=extracted.resolve(logical).normalize();assertTrue(target.startsWith(extracted));
                        Files.createDirectories(target.getParent());Files.write(target,published);
                    }
                }
                HttpURLConnection archiveAfterPreview=open(port,archiveRoute,peer);
                try {
                    assertEquals(200,archiveAfterPreview.getResponseCode());
                    try(var in=archiveAfterPreview.getInputStream()) {
                        assertArrayEquals(bytes,in.readAllBytes(),"Viewing projected entries must not rewrite the verified archive");
                    }
                } finally {archiveAfterPreview.disconnect();}
                for(JsonNode report:index.path("primaryReports")) {
                    Path html=extracted.resolve(report.path("path").asText());
                    for(var link:org.jsoup.Jsoup.parse(Files.readString(html)).select("a[href]")) {
                        java.net.URI href=new java.net.URI(link.attr("href"));assertFalse(href.isAbsolute());
                        Path destination=href.getPath().isEmpty()?html:html.getParent().resolve(href.getPath()).normalize();
                        assertTrue(Files.isRegularFile(destination),link.outerHtml());
                    }
                }
                for(String route:List.of(api+"/jobs/"+id+"/artifacts",archiveRoute,
                        api+"/jobs/"+id+"/artifacts/view/"+encodeEntry(index.path("primaryReports").get(0).path("path").asText()))) {
                    assertEquals(401,get(port,route,null));assertEquals(403,get(port,route,admin));assertEquals(200,get(port,route,auth));
                }
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
                Path output=temp.resolve("data/jobs").resolve(id).resolve("output");
                while(Files.exists(output)&&System.nanoTime()<deadline)Thread.sleep(10);
                assertFalse(Files.exists(output),"Verified publication must remove loose output");
                assertEquals(404,get(port,api+"/jobs/"+id+"/artifacts/"+encodeEntry(index.path("primaryReports").get(0).path("path").asText()),peer));
                fixtures.add(Map.of("jobId",id,"executionType",command,"archivePath",zip.toString(),"offlineRoot",extracted.toString(),"reports",index.path("primaryReports"),"entries",manifest.path("entries")));
            }
            if("1".equals(System.getenv("ATT_UI_SERVER_PLAYWRIGHT"))) {
                Path fixture=Files.write(temp.resolve("archive-browser.json"),ServerRuntime.JSON.writeValueAsBytes(fixtures));
                Path log=temp.resolve("archive-browser.log");
                Process browser=new ProcessBuilder("node","artifact-archive-smoke.cjs",origin,fixture.toString())
                        .directory(Path.of("tools/ui-acceptance").toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
                if(!browser.waitFor(120,TimeUnit.SECONDS)){browser.destroyForcibly();fail("Archive browser timeout: "+Files.readString(log));}
                assertEquals(0,browser.exitValue(),Files.readString(log));
            }
            for(Map<String,Object> fixture:fixtures) {
                String id=String.valueOf(fixture.get("jobId"));
                apiJsonResponse(port,"POST",api+"/jobs/"+id+"/pin",peer,origin,Map.of("pinned",true),200);
            }
            tomcat.stop();tomcat.start();port=tomcat.getConnector().getLocalPort();origin="http://127.0.0.1:"+port;
            JsonNode pinnedJobs=getJson(port,api+"/jobs?pinnedOnly=true",peer).path("items");
            assertEquals(2,pinnedJobs.size());
            for(JsonNode pinnedJob:pinnedJobs)assertTrue(pinnedJob.path("pinned").asBoolean());
            String selectedId=String.valueOf(fixtures.get(0).get("jobId"));
            String secondId=String.valueOf(fixtures.get(1).get("jobId"));
            apiJsonResponse(port,"POST",api+"/jobs/pin",peer,origin,Map.of("pinned",false,"jobIds",List.of(selectedId,"../bad")),400);
            assertTrue(getJson(port,api+"/jobs/"+selectedId,peer).path("pinned").asBoolean(),"Bulk validation must finish before changing any Job");
            JsonNode bulkUnpin=apiJsonResponse(port,"POST",api+"/jobs/pin",peer,origin,Map.of("pinned",false,"jobIds",List.of(selectedId,secondId,selectedId)),200).path("items");
            assertEquals(2,bulkUnpin.size());assertTrue(java.util.stream.StreamSupport.stream(bulkUnpin.spliterator(),false).allMatch(item->"UNPINNED".equals(item.path("outcome").asText())));
            JsonNode bulkPin=apiJsonResponse(port,"POST",api+"/jobs/pin",peer,origin,Map.of("pinned",true,"pinReason"," password=bulk-pin-secret ","jobIds",List.of(selectedId,secondId)),200).path("items");
            assertEquals(2,bulkPin.size());assertTrue(java.util.stream.StreamSupport.stream(bulkPin.spliterator(),false).allMatch(item->"PINNED".equals(item.path("outcome").asText())));
            assertEquals("password=[REDACTED_SECRET]",getJson(port,api+"/jobs/"+selectedId,peer).path("pinReason").asText());
            apiJsonResponse(port,"POST",api+"/jobs/delete",peer,origin,Map.of("requested","invalid","jobIds",List.of(selectedId)),400);
            apiJsonResponse(port,"POST",api+"/jobs/delete",peer,origin,Map.of("confirm",true,"jobIds",java.util.Collections.nCopies(101,selectedId)),400);
            for(Map<String,Object> fixture:fixtures) {
                String id=String.valueOf(fixture.get("jobId"));
                assertTrue(getJson(port,api+"/jobs/"+id,auth).path("pinned").asBoolean(),"Pin must survive Tomcat restart");
                assertEquals(200,get(port,api+"/jobs/"+id+"/artifacts/archive.zip",auth));

                JsonNode pinned=apiJsonResponse(port,"POST",api+"/jobs/"+id+"/pin",peer,origin,Map.of("pinned",true),200);
                assertTrue(pinned.path("pinned").asBoolean());
                assertEquals("PINNED_UNPIN_FIRST",apiJsonResponse(port,"POST",api+"/jobs/"+id+"/delete",auth,origin,Map.of("confirm",true),409).path("outcome").asText());
                apiJsonResponse(port,"POST",api+"/jobs/"+id+"/pin",admin,origin,Map.of("pinned",false),403);
                apiJsonResponse(port,"POST",api+"/jobs/"+id+"/pin",auth,origin,Map.of("pinned",false),200);
                assertEquals("MARKED",apiJsonResponse(port,"POST",api+"/jobs/"+id+"/delete",peer,origin,Map.of("requested",true),200).path("outcome").asText());
                assertEquals("DELETE_REQUESTED",getJson(port,api+"/jobs/"+id,peer).path("deletionState").asText());
                assertEquals("UNMARKED",apiJsonResponse(port,"POST",api+"/jobs/"+id+"/delete",peer,origin,Map.of("requested",false),200).path("outcome").asText());
                assertEquals("MARKED",apiJsonResponse(port,"POST",api+"/jobs/"+id+"/delete",peer,origin,Map.of("requested",true),200).path("outcome").asText());
                assertTrue(Files.exists(temp.resolve("data/jobs").resolve(id)),"HTTP marking must not remove files");
                Object deployedRuntime=deployedContext.getServletContext().getAttribute("att.server.runtime");
                var storeField=deployedRuntime.getClass().getDeclaredField("store");storeField.setAccessible(true);Object deployedStore=storeField.get(deployedRuntime);
                var claim=deployedStore.getClass().getDeclaredMethod("claimRequestedDeletion",String.class,long.class);claim.setAccessible(true);assertEquals(true,claim.invoke(deployedStore,id,Long.MAX_VALUE));
                assertEquals("ALREADY_CLAIMED",apiJsonResponse(port,"POST",api+"/jobs/"+id+"/delete",peer,origin,Map.of("requested",false),409).path("outcome").asText());
                var reconcile=deployedRuntime.getClass().getDeclaredMethod("reconcileDeletingJobs");reconcile.setAccessible(true);
                long reconcileDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);boolean reconciled=false;
                do {
                    reconciled=Boolean.TRUE.equals(reconcile.invoke(deployedRuntime));
                    if(reconciled)break;
                    Thread.sleep(20);
                } while(System.nanoTime()<reconcileDeadline);
                assertTrue(reconciled,"Claimed deletion must finish after transient archive/worker fences clear; directoryExists="
                        +Files.exists(temp.resolve("data/jobs").resolve(id)));
                assertEquals("ALREADY_UNAVAILABLE",apiJsonResponse(port,"POST",api+"/jobs/"+id+"/delete",peer,origin,Map.of("confirm",true),200).path("outcome").asText());
                for(String suffix:List.of("","/result","/events","/artifacts","/artifacts/archive.zip"))assertEquals(404,get(port,api+"/jobs/"+id+suffix,auth));
                assertFalse(Files.exists(temp.resolve("data/jobs").resolve(id)));
            }
        } finally {
            try{tomcat.stop();}finally{tomcat.destroy();}
            if(oldConfig==null)System.clearProperty("att.server.config");else System.setProperty("att.server.config",oldConfig);
            if(oldHome==null)System.clearProperty("att.home");else System.setProperty("att.home",oldHome);
        }
    }

    private static String basic(String username) {return "Basic "+Base64.getEncoder().encodeToString((username+":secret").getBytes(java.nio.charset.StandardCharsets.UTF_8));}
    private static String encodeEntry(String path) {return java.util.Arrays.stream(path.split("/")).map(p->java.net.URLEncoder.encode(p,java.nio.charset.StandardCharsets.UTF_8).replace("+","%20")).collect(java.util.stream.Collectors.joining("/"));}
    private static JsonNode awaitArchive(int port,String api,String id,String auth) throws Exception {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(45);JsonNode index;
        do {index=getJson(port,api+"/jobs/"+id+"/artifacts",auth);if("READY".equals(index.path("archiveStatus").asText()))return index;
            assertNotEquals("FAILED",index.path("archiveStatus").asText(),index.toString());Thread.sleep(30);
        }while(System.nanoTime()<deadline);
        fail("Archive did not become READY: "+index);return index;
    }


    private static JsonNode awaitSourceSnapshotUnavailable(int port,String api,String id,String auth) throws Exception {
        // Archive READY is published before job-owned source reclaim runs, and
        // reclaim re-hashes the tree first; poll instead of asserting at READY.
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);JsonNode job;
        do {job=getJson(port,api+"/jobs/"+id,auth);
            if(!job.path("sourceSnapshotAvailable").asBoolean(true))return job;
            Thread.sleep(30);
        }while(System.nanoTime()<deadline);
        fail("Job-owned source was not reclaimed after archive publication: "+job);return job;
    }

    private static String readArchiveEntryText(int port,String route,String authorization,String suffix) throws Exception {
        HttpURLConnection connection=open(port,route,authorization);byte[] bytes;
        try {
            assertEquals(200,connection.getResponseCode(),"GET "+route);
            try(var input=connection.getInputStream()){bytes=input.readAllBytes();}
        } finally {connection.disconnect();}
        try(var archive=new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(bytes))) {
            java.util.zip.ZipEntry entry;
            while((entry=archive.getNextEntry())!=null) {
                if(entry.getName().endsWith(suffix))
                    return new String(archive.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
                archive.closeEntry();
            }
        }
        return null;
    }

    private static void assertStudioAssets(int port, String auth) throws Exception {
        String index = getText(port, "/tools/att/ui/index.html", auth);
        assertTrue(index.contains("id=\"root\""), "The active page must mount the React application.");
        assertFalse(index.contains("app.js"), "The active page must not load the legacy DOM-mutating script.");
        assertFalse(index.contains("legacy.html"), "The rollback page must not be part of the active entry.");
        String script = findAsset(index, "src");
        String scriptBody = getText(port, "/tools/att/ui/" + script.replaceFirst("^\\./", ""), auth);
        boolean contextRelativeApi = scriptBody.contains("../api/v1/");
        for (var module : org.jsoup.Jsoup.parse(index).select("link[rel=modulepreload][href$=.js]")) {
            String modulePath = module.attr("href").replaceFirst("^\\./", "");
            contextRelativeApi |= getText(port, "/tools/att/ui/" + modulePath, auth).contains("../api/v1/");
        }
        assertTrue(contextRelativeApi, "The active entry or its preloaded module must resolve API URLs below the non-root context path.");
        assertTrue(scriptBody.contains("Server managed") && scriptBody.contains("not exposed by API"),
                "The shell must not imply a principal that the API does not expose.");
        var stylesheets = org.jsoup.Jsoup.parse(index).select("link[rel=stylesheet][href$=.css]");
        assertFalse(stylesheets.isEmpty(), "The active Vite entry must reference a generated stylesheet.");
        boolean sharedTokens = false;
        for (var stylesheet : stylesheets) {
            String stylePath = stylesheet.attr("href").replaceFirst("^\\./", "");
            String styleBody = getText(port, "/tools/att/ui/" + stylePath, auth);
            sharedTokens |= styleBody.contains("--att-color-primary") && styleBody.contains("--att-focus-ring");
        }
        assertTrue(sharedTokens,
                "The generated stylesheet must include the shared design tokens.");
    }

    @Test
    void packagedWarReadOnlyStudioAssets() throws Exception {
        verifyPackagedStudio(true);
    }

    @Test
    void packagedWarServesAuthenticatedUiAssetsUnderNonRootContext() throws Exception {
        verifyPackagedStudio(false);
    }

    private void verifyPackagedStudio(boolean assetsOnly) throws Exception {
        Path war = Path.of(System.getProperty("att.server.war"));
        assertTrue(Files.isRegularFile(war), "Packaged server WAR must exist: " + war);
        Path localHome = createScheduledLocalRuntime();

        assertServerApplicationJar(war,localHome);

        Path users = Files.writeString(temp.resolve("tomcat-users.xml"),
                "<tomcat-users><role rolename=\"ATT_USER\"/><role rolename=\"ATT_ADMIN\"/>"
                        + "<user username=\"att\" password=\"secret\" roles=\"ATT_USER\"/>"
                        + "<user username=\"schedule-admin\" password=\"secret\" roles=\"ATT_USER\"/>"
                        + "<user username=\"system-admin\" password=\"secret\" roles=\"ATT_ADMIN\"/></tomcat-users>");
        Path packages = Files.createDirectories(temp.resolve("packages"));
        Path packageRoot = Files.createDirectories(packages.resolve("payments"));
        writeScheduledPackage(packageRoot, localHome);
        Path invalidTemplate = Files.createDirectories(packageRoot.resolve("templates/STUDIO_INVALID"));
        Files.writeString(invalidTemplate.resolve("template.yaml"),
                "schemaVersion: att-template/v3.6\nname: STUDIO_INVALID\nactions: []\n");
        Path brokenClosureTemplate = Files.createDirectories(packageRoot.resolve("templates/STUDIO_BROKEN_CLOSURE"));
        Files.writeString(brokenClosureTemplate.resolve("template.yaml"),
                "schemaVersion: att-template/v3.6\nname: STUDIO_BROKEN_CLOSURE\ndescription: valid descriptor with an unresolved Flow\nactions:\n"
                        + "  invokeMissingFlow:\n    type: flow\n    use: missing.flow.v1\n");
        Files.writeString(packageRoot.resolve("templates/SCHEDULED/debug.yaml"), "schemaVersion: att-debug/v1.2\ninputs: {}\n");
        // Keep Flow-link inspection in this isolated browser fixture, away from the scheduler capacity fixture.
        writeReferenceFlowSource(packageRoot);
        Path emptyPackage=Files.createDirectory(packages.resolve("lilyzhou"));
        // Three package catalogs and environment discovery share this inspection queue.
        // Keep one worker, but admit the browser's normal parallel discovery burst.
        Path config = Files.writeString(temp.resolve("server.yaml"),
                "server:\n  runtimeConfigPath: " + yaml(localHome.resolve("config/config.yaml")) + "\n  dataDir: " + yaml(temp.resolve("data")) + "\n  authenticationRequired: true\n  security:\n    checkCrossOrigin: true\n"
                        + "  inlineLoad:\n    enabled: true\n  inspection:\n    enabled: true\n    maxConcurrent: 1\n    queuedLimit: 8\n    timeoutMs: 30000\n    heapMaxMb: 256"
                        + "\n    sourceBrowsing:\n      denyGlobs:\n        - templates/SCHEDULED/payload/unlisted-request.xml\n"
                        + "    safeTextSources:\n      payments:\n        - config/tools/att-helper.sh\n"
                        + "  scheduling:\n    enabled: true\n    adminRole: ATT_SCHEDULE_ADMIN\n"
                        + "workers:\n  maxConcurrent: 1\n  queuedLimit: 1\n  maxConcurrentLoad: 2\n"
                        + "packages:\n  allowedRoots:\n    - " + yaml(packages) + "\n  entries:\n    payments: " + yaml(packageRoot) + "\n    default: "+yaml(Files.createDirectory(packages.resolve("default")))+"\n    jeffreyjiang: "+yaml(Files.createDirectory(packages.resolve("jeffreyjiang")))+"\n    lilyzhou: "+yaml(emptyPackage)+"\n");
        String oldConfig = System.getProperty("att.server.config");
        String oldHome = System.getProperty("att.home");
        System.setProperty("att.server.config", config.toString());
        System.setProperty("att.home", localHome.toString());

        Tomcat tomcat = new Tomcat();
        tomcat.setBaseDir(temp.resolve("tomcat").toString());
        tomcat.setPort(0);
        tomcat.getConnector();
        MemoryRealm realm = new MemoryRealm();
        realm.setPathname(users.toString());
        tomcat.getEngine().setRealm(realm);
        ((StandardHost) tomcat.getHost()).setUnpackWARs(false);
        tomcat.addWebapp("/tools/att", war.toString());
        try {
            tomcat.start();
            int port = tomcat.getConnector().getLocalPort();
            String origin = "http://127.0.0.1:" + port;
            assertContextRootRedirect(port, "/tools/att", "/tools/att/");
            assertContextRootRedirect(port, "/tools/att/", "/tools/att/ui/");
            assertEquals(401, get(port, "/tools/att/ui/index.html", null));
            String auth = "Basic " + Base64.getEncoder().encodeToString(
                    "att:secret".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            if (assetsOnly) {
                assertJobDeepLink(port, auth);
                assertStudioAssets(port, auth);
                return;
            }
            assertSharedConfiguration(port,"/tools/att/api/v1",auth);
            String scheduleAdminAuth = "Basic " + Base64.getEncoder().encodeToString(
                    "schedule-admin:secret".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            String systemAdminAuth = "Basic " + Base64.getEncoder().encodeToString(
                    "system-admin:secret".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            assertEquals(401, get(port, "/tools/att/api/v1/load-schedules", null));
            assertEquals(200, get(port, "/tools/att/api/v1/load-schedules", auth),
                    "Every active USER may manage shared schedules");
            assertEquals(200, get(port, "/tools/att/api/v1/load-schedules", scheduleAdminAuth),
                    "another active USER may list the same schedules");
            String previewPath = "/tools/att/api/v1/load-schedules/preview";
            String previewBody = "{\"timezone\":\"UTC\",\"cron\":\"0 2 * * *\"}";
            assertEquals(403, postJson(port, previewPath, scheduleAdminAuth, "https://attacker.example", previewBody),
                    "cross-origin schedule mutations must be rejected");
            assertEquals(403, postJson(port, previewPath, scheduleAdminAuth, "null", previewBody),
                    "opaque Origins must be rejected");
            assertEquals(200, postJson(port, previewPath, scheduleAdminAuth, "http://127.0.0.1:" + port, previewBody),
                    "same-origin schedule preview may proceed");
            String api = "/tools/att/api/v1";
            JsonNode brokenClosureCatalog = getJson(port, api + "/packages/payments/resources?type=template&query=STUDIO_BROKEN_CLOSURE&limit=100", auth);
            JsonNode brokenClosureResource = null;
            for (JsonNode item : brokenClosureCatalog.path("items"))
                if ("STUDIO_BROKEN_CLOSURE".equals(item.path("name").asText())) brokenClosureResource = item;
            assertNotNull(brokenClosureResource, brokenClosureCatalog.toString());
            assertEquals("ready", brokenClosureResource.path("state").asText(), brokenClosureResource.toString());
            assertEquals("dependency-unresolved", brokenClosureResource.path("executionReadiness").path("state").asText(), brokenClosureResource.toString());
            JsonNode brokenClosureReport = apiJson(port, "POST", api + "/validation", auth, origin,
                    Map.of("command", "validate", "targetKind", "template", "packageId", "payments",
                            "target", brokenClosureResource.path("resourceId").asText(), "environment", "SIT"), 200);
            assertEquals("INVALID", brokenClosureReport.path("overallStatus").asText(), brokenClosureReport.toString());
            assertEquals(2, brokenClosureReport.path("exitCode").asInt(), brokenClosureReport.toString());
            JsonNode unresolvedFlow = null;
            for (JsonNode item : brokenClosureReport.path("diagnostics"))
                if ("ATT-RESOURCE-REFERENCE-UNRESOLVED".equals(item.path("code").asText())) unresolvedFlow = item;
            assertNotNull(unresolvedFlow, brokenClosureReport.toString());
            assertEquals("ERROR", unresolvedFlow.path("severity").asText(), brokenClosureReport.toString());
            assertTrue(brokenClosureReport.path("sections").toString().contains("FAIL"), brokenClosureReport.toString());
            HttpURLConnection emptyCatalogResponse=open(port,api+"/packages/lilyzhou/load-catalog?limit=100",auth);
            JsonNode emptyCatalog;
            try(var input=emptyCatalogResponse.getInputStream()) { emptyCatalog=ServerRuntime.JSON.readTree(input.readAllBytes()); }
            assertEquals(200,emptyCatalogResponse.getResponseCode(),emptyCatalog.toString());
            assertEquals(0,emptyCatalog.path("items").size(),emptyCatalog.toString());
            assertEquals(0,emptyCatalog.path("total").asInt(),emptyCatalog.toString());
            assertTrue(emptyCatalog.path("nextCursor").isNull()||emptyCatalog.path("nextCursor").isMissingNode(),emptyCatalog.toString());
            assertTrue(emptyCatalogResponse.getHeaderField("X-ATT-Inspection-Revision").matches("[A-Za-z0-9_-]{43}"),emptyCatalogResponse.getHeaderFields().toString());
            emptyCatalogResponse.disconnect();
            JsonNode emptyExplorer=getJson(port,api+"/packages/lilyzhou/resources?type=template",auth);
            assertEquals(0,emptyExplorer.path("items").size(),emptyExplorer.toString());
            assertFalse(Files.exists(emptyPackage.resolve("templates"))||Files.exists(emptyPackage.resolve("testcase"))||Files.exists(emptyPackage.resolve("load")),
                    "Inspection must not create missing optional directories.");
            assertTrue(getJson(port,api+"/packages/payments/resources?type=flow",auth).path("items").size()>0,
                    "The authenticated Worker must continue serving another Package.");
            assertEquals(403,postJson(port,"/tools/att/api/v1/drafts/run",scheduleAdminAuth,"https://attacker.example","{}"),
                    "Canonical RUN drafts retain the configured same-origin boundary.");
            assertEquals(403, delete(port, "/tools/att/api/v1/load-schedules/unknown", scheduleAdminAuth, "https://attacker.example"),
                    "cross-origin deletes must be rejected before schedule lookup");
            assertJobDeepLink(port, auth);

            assertStudioAssets(port, auth);
            for (String asset : new String[]{"legacy.html", "app.js", "app-shell.js", "app.css"}) {
                HttpURLConnection connection = open(port, "/tools/att/ui/" + asset, auth);
                try {
                    assertEquals(200, connection.getResponseCode(), asset + " rollback asset");
                    assertEquals("nosniff", connection.getHeaderField("X-Content-Type-Options"));
                    assertNotNull(connection.getHeaderField("Content-Security-Policy"));
                } finally {
                    connection.disconnect();
                }
            }
            assertCliAndTomcatDiagnosticFidelity(port, api, auth, origin, packageRoot, localHome);
            // The intentionally unresolved Debug-only Flow exercised above must
            // not affect unrelated Schedule source-closure validation later.
            Path diagnosticFlow=packageRoot.resolve("templates/flows/diagnostic");
            Files.delete(diagnosticFlow.resolve("flow.yaml"));
            Files.delete(diagnosticFlow.resolve("debug.yaml"));
            Files.delete(diagnosticFlow);
            JsonNode cacheCapabilities=getJson(port,api+"/auth/capabilities",auth);
            String cacheContext=cacheCapabilities.path("inspectionCacheContext").asText();
            assertTrue(cacheContext.matches("[A-Za-z0-9_-]{43}"));
            assertEquals(cacheContext,getJson(port,api+"/auth/capabilities",auth).path("inspectionCacheContext").asText());
            assertNotEquals(cacheContext,getJson(port,api+"/auth/capabilities",scheduleAdminAuth).path("inspectionCacheContext").asText());
            HttpURLConnection cachedPage=open(port,api+"/packages/payments/resources?type=flow",auth);
            assertEquals(200,cachedPage.getResponseCode());
            assertEquals("no-store",cachedPage.getHeaderField("Cache-Control"));
            assertTrue(cachedPage.getHeaderField("X-ATT-Inspection-Revision").matches("[A-Za-z0-9_-]{43}"));
            try(var input=cachedPage.getInputStream()){String body=new String(input.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);assertFalse(body.contains("revisionDigest"));assertFalse(body.contains("_cacheRevision"));}
            cachedPage.disconnect();
            assertEquals(403,get(port,api+"/metrics",auth),"System metrics are restricted to ADMIN accounts.");
            JsonNode inspectionMetrics=getJson(port,api+"/metrics",systemAdminAuth).path("inspection");
            assertTrue(inspectionMetrics.path("server").path("HTTP").path("count").asLong()>0);
            assertTrue(inspectionMetrics.path("workers").isArray());
            assertFalse(inspectionMetrics.toString().contains(packageRoot.toString()));
            JsonNode flowResources = getJson(port, api + "/packages/payments/resources?type=flow", scheduleAdminAuth);
            JsonNode referenceFlow = null;
            for (JsonNode item : flowResources.path("items")) {
                if ("reference.flow.v1".equals(item.path("logicalId").asText())) referenceFlow = item;
            }
            assertNotNull(referenceFlow, flowResources.toString());
            JsonNode referenceFlowSource = getJson(port, api + "/packages/payments/resources/flow/"
                    + referenceFlow.path("resourceId").asText() + "/source", scheduleAdminAuth);
            assertTrue(referenceFlowSource.path("available").asBoolean(), referenceFlowSource.toString());
            assertEquals("original", referenceFlowSource.path("projectionKind").asText(), referenceFlowSource.toString());
            assertEquals("templates/flows/reference/flow.yaml", referenceFlowSource.path("logicalPath").asText());
            assertEquals(Files.readString(packageRoot.resolve("templates/flows/reference/flow.yaml")),
                    referenceFlowSource.path("text").asText(), "The authenticated Server route returns authored YAML text unchanged.");
            assertTrue(referenceFlowSource.path("text").asText().contains("&{../../SCHEDULED/payload/request.xml}"),
                    referenceFlowSource.toString());
            assertTrue(referenceFlowSource.path("text").asText().contains("&{../../SCHEDULED/payload/unlisted-request.xml}"),
                    "The safe source view retains the policy-blocked literal locator.");
            assertEquals("templates/SCHEDULED/payload/request.xml",
                    referenceFlowSource.path("fileReferences").get(0).path("logicalPath").asText(), referenceFlowSource.toString());
            assertEquals(1, referenceFlowSource.path("fileReferences").size(), referenceFlowSource.toString());
            assertTrue(referenceFlowSource.path("fileReferencesUnavailable").asBoolean(),
                    "A policy-blocked Flow locator should have a safe unavailable signal alongside the navigable reference.");
            assertFalse(referenceFlowSource.toString().contains("policy-blocked payload"),
                    "The unavailable referenced file contents must not enter the source response.");
            JsonNode flowDependencies = referenceFlowSource.path("resource").path("references");
            JsonNode requestDependency = null;
            JsonNode blockedDependency = null;
            for (JsonNode dependency : flowDependencies) {
                if (!"file".equals(dependency.path("type").asText())) continue;
                if ("templates/SCHEDULED/payload/request.xml".equals(dependency.path("logicalId").asText())) requestDependency = dependency;
                if ("templates/SCHEDULED/payload/unlisted-request.xml".equals(dependency.path("logicalId").asText())) blockedDependency = dependency;
            }
            assertNotNull(requestDependency, flowDependencies.toString());
            assertEquals("resolved", requestDependency.path("resolution").asText());
            assertTrue(requestDependency.path("available").asBoolean());
            assertEquals("templates/flows/reference/flow.yaml", requestDependency.path("originPath").asText());
            assertTrue(requestDependency.path("referenceId").asText().matches("[0-9a-f]{64}"));
            assertEquals("inspectPayload", requestDependency.path("callSites").get(0).path("actionId").asText());
            assertNotNull(blockedDependency, flowDependencies.toString());
            assertEquals("blocked", blockedDependency.path("resolution").asText());
            assertFalse(blockedDependency.path("available").asBoolean());
            assertEquals("forbidden", blockedDependency.path("reason").asText());
            assertFalse(flowDependencies.toString().contains(packageRoot.toString()));
            JsonNode toolResources = getJson(port, api + "/packages/payments/resources?type=tool", auth);
            JsonNode checkQueue = null;
            for (JsonNode item : toolResources.path("items"))
                if ("checkQueue".equals(item.path("logicalId").asText())) checkQueue = item;
            assertNotNull(checkQueue, toolResources.toString());
            assertTrue(checkQueue.path("sourceAvailable").asBoolean(),
                    "A package-local nested script is browsable under the default policy without safeTextSources.");
            String toolSourcePath = api + "/packages/payments/resources/tool/" + checkQueue.path("resourceId").asText() + "/source";
            assertEquals(401, get(port, toolSourcePath, null), "Tool source retains the Tomcat authentication boundary.");
            JsonNode toolSource = getJson(port, toolSourcePath, auth);
            assertTrue(toolSource.path("available").asBoolean(), toolSource.toString());
            assertEquals("tools/checkQueue.yaml", toolSource.path("logicalPath").asText());
            assertTrue(toolSource.path("text").asText().contains("att-tool/v1"));
            assertFalse(toolSource.toString().contains(packageRoot.toString()), "Package filesystem paths remain private.");
            apiJson(port, "POST", api + "/load-schedules", scheduleAdminAuth, origin,
                    scheduleRequest("Packaged UI schedule", "load/scenario.yaml"), 201);
            if ("1".equals(System.getenv("ATT_UI_SERVER_PLAYWRIGHT"))) runServerUiPlaywright(origin);
        } finally {
            try { tomcat.stop(); } finally { tomcat.destroy(); }
            if (oldConfig == null) System.clearProperty("att.server.config");
            else System.setProperty("att.server.config", oldConfig);
            if (oldHome == null) System.clearProperty("att.home");
            else System.setProperty("att.home", oldHome);
        }
    }


    @Test
    void packagedWarReadsLiveConfigAcrossUnpublishedHelperMirrorEditsAndKeepsLegacyPointers() throws Exception {
        Path war = Path.of(System.getProperty("att.server.war"));
        assertTrue(Files.isRegularFile(war), "Packaged server WAR must exist: " + war);
        Path localHome = createScheduledLocalRuntime();
        Path packages = Files.createDirectories(temp.resolve("degraded-helper-packages"));
        Path packageRoot = Files.createDirectory(packages.resolve("payments"));
        writeScheduledPackage(packageRoot, localHome);
        Path users = Files.writeString(temp.resolve("degraded-helper-users.xml"),
                "<tomcat-users><role rolename=\"ATT_USER\"/><user username=\"att\" password=\"secret\" roles=\"ATT_USER\"/></tomcat-users>");
        Path config = Files.writeString(temp.resolve("degraded-helper-server.yaml"),
                "server:\n  runtimeConfigPath: " + yaml(localHome.resolve("config/config.yaml")) + "\n  dataDir: " + yaml(temp.resolve("degraded-helper-data"))
                        + "\n  authenticationRequired: true\n  inspection:\n    enabled: true\n"
                        + "workers:\n  maxConcurrent: 1\n  queuedLimit: 1\n"
                        + "packages:\n  allowedRoots:\n    - " + yaml(packages) + "\n  entries:\n    payments: " + yaml(packageRoot) + "\n");
        String oldConfig = System.getProperty("att.server.config");
        String oldHome = System.getProperty("att.home");
        System.setProperty("att.server.config", config.toString());
        System.setProperty("att.home", localHome.toString());

        Tomcat tomcat = null;
        String api = "/tools/att/api/v1";
        String auth = basic("att");
        try {
            tomcat = startScheduledWar(war, users);
            int port = tomcat.getConnector().getLocalPort();
            String resourceRoute = api + "/packages/payments/resources?type=template&query=DEGRADED";
            // The first resource request can overlap lazy ServerRuntime startup and cold
            // inspection Worker startup in the packaged WAR. Keep its wait bounded while
            // allowing initialization to finish on slower release runners.
            HttpURLConnection baselineResponse = open(port, resourceRoute, auth, 30_000);
            String baselineRevision;
            JsonNode baseline;
            try (var input = baselineResponse.getInputStream()) {
                assertEquals(200, baselineResponse.getResponseCode(), resourceRoute);
                baselineRevision = baselineResponse.getHeaderField("X-ATT-Inspection-Revision");
                baseline = ServerRuntime.JSON.readTree(input.readAllBytes());
            } finally {
                baselineResponse.disconnect();
            }
            assertEquals(0, baseline.path("items").size(), baseline.toString());
            assertNotNull(baselineRevision);
            assertEquals(401, get(port, resourceRoute, null), "The Resource Catalog remains authenticated during reload.");

            JsonNode approvedSource = getJson(port, api + "/configuration/source?path=config/config.yaml", auth);
            assertTrue(approvedSource.path("available").asBoolean(), approvedSource.toString());
            String approvedConfig = approvedSource.path("text").asText();
            JsonNode approvedEffective = getJson(port,
                    api + "/packages/payments/configuration/effective?environment=SIT&section=dbhelpers&limit=50", auth);
            String packageRevisionState = sourceRevisionState(packageRoot);
            String globalConfigRevisionState = sourceRevisionState(localHome);

            assertLiveConfigAppearsAcrossUnpublishedHelperMirrorEdits(
                    port, api, auth, packageRoot, localHome, baselineRevision, approvedConfig, approvedEffective,
                    packageRevisionState, globalConfigRevisionState);
            assertEquals(packageRevisionState, sourceRevisionState(packageRoot),
                    "Live Package inspection must not persist a Package revision");
            assertEquals(globalConfigRevisionState, sourceRevisionState(localHome),
                    "Live Global Config inspection must not persist a Config revision");

            String packagePointerBeforeRestart = sourceRevisionPointer(packageRoot);
            String globalConfigPointerBeforeRestart = sourceRevisionPointer(localHome);
            tomcat.stop();
            tomcat.destroy();
            tomcat = null;
            tomcat = startScheduledWar(war, users);
            int restartedPort = tomcat.getConnector().getLocalPort();
            assertEquals(packagePointerBeforeRestart, sourceRevisionPointer(packageRoot),
                    "Restart must not import the externally edited Package into a new revision");
            assertEquals(globalConfigPointerBeforeRestart, sourceRevisionPointer(localHome),
                    "Restart must not switch the legacy Global Config pointer");

            String packageRevisionStateAfterRestart = sourceRevisionState(packageRoot);
            String globalConfigRevisionStateAfterRestart = sourceRevisionState(localHome);
            JsonNode restartedResources = getJson(restartedPort, resourceRoute, auth);
            assertEquals(1, restartedResources.path("items").size(), restartedResources.toString());
            assertTrue(restartedResources.toString().contains("ATT-RESOURCE-HELPER-UNAVAILABLE"),
                    restartedResources.toString());
            assertTrue(restartedResources.toString().contains("ATT-RESOURCE-HELPER-INVALID"),
                    restartedResources.toString());
            JsonNode restartedConfig = getJson(restartedPort,
                    api + "/configuration/source?path=config/config.yaml", auth);
            assertTrue(restartedConfig.path("text").asText().contains("config/db-discovery.yaml"),
                    restartedConfig.toString());
            JsonNode restartedEffective = getJson(restartedPort,
                    api + "/packages/payments/configuration/effective?environment=SIT&section=dbhelpers&limit=50", auth);
            assertTrue(restartedEffective.toString().contains("ATT-RESOURCE-HELPER-UNAVAILABLE"),
                    restartedEffective.toString());
            assertTrue(restartedEffective.toString().contains("ATT-RESOURCE-HELPER-INVALID"),
                    restartedEffective.toString());
            assertEquals(packageRevisionStateAfterRestart, sourceRevisionState(packageRoot),
                    "Post-restart live Package reads must not persist a Package revision");
            assertEquals(globalConfigRevisionStateAfterRestart, sourceRevisionState(localHome),
                    "Post-restart live Global Config reads must not persist a Config revision");
        } finally {
            if (tomcat != null) {
                try { tomcat.stop(); } finally { tomcat.destroy(); }
            }
            if (oldConfig == null) System.clearProperty("att.server.config");
            else System.setProperty("att.server.config", oldConfig);
            if (oldHome == null) System.clearProperty("att.home");
            else System.setProperty("att.home", oldHome);
        }
    }


    @Test
    void packagedWarSelectedValidationReportsPartialForMissingEnvironmentSecret() throws Exception {
        Path war = Path.of(System.getProperty("att.server.war"));
        assertTrue(Files.isRegularFile(war), "Packaged server WAR must exist: " + war);
        Path localHome = createScheduledLocalRuntime();
        Path packages = Files.createDirectories(temp.resolve("env-validation-packages"));
        Path packageRoot = Files.createDirectory(packages.resolve("payments"));
        writeScheduledPackage(packageRoot, localHome);

        String variable = "ATT_244_WAR_ABSENT_71F29BE6";
        assertNull(System.getenv(variable), "The fixture variable must be absent from the process environment.");
        Path degraded = Files.createDirectories(packageRoot.resolve("templates/DEGRADED"));
        Files.writeString(degraded.resolve("template.yaml"),
                "schemaVersion: att-template/v3.6\nname: DEGRADED\ndescription: Browse without credentials\nactions:\n"
                        + "  query:\n    type: tool\n    call: \"#{db.orders.query(sql='select 1')}\"\n");
        Path discoveryHelper = localHome.resolve("config/db-discovery.yaml");
        Files.writeString(discoveryHelper,
                "schemaVersion: att-dbhelper/v2.6\nid: orders\nname: Orders\ndescription: Discovery fixture\n"
                        + "connection: {url: 'jdbc:unused', password: '${ENV:" + variable + "}'}\n");
        Path runtimeConfig = localHome.resolve("config/config.yaml");
        Files.writeString(runtimeConfig, Files.readString(runtimeConfig) + "\ndbhelpers: [config/db-discovery.yaml]\n");

        Path users = Files.writeString(temp.resolve("env-validation-users.xml"),
                "<tomcat-users><role rolename=\"ATT_USER\"/><user username=\"att\" password=\"secret\" roles=\"ATT_USER\"/></tomcat-users>");
        Path config = Files.writeString(temp.resolve("env-validation-server.yaml"),
                "server:\n  runtimeConfigPath: " + yaml(runtimeConfig) + "\n  dataDir: " + yaml(temp.resolve("env-validation-data"))
                        + "\n  authenticationRequired: true\n  security:\n    checkCrossOrigin: true\n  inspection:\n    enabled: true\n"
                        + "workers:\n  maxConcurrent: 1\n  queuedLimit: 1\n"
                        + "packages:\n  allowedRoots:\n    - " + yaml(packages) + "\n  entries:\n    payments: " + yaml(packageRoot) + "\n");
        String oldConfig = System.getProperty("att.server.config");
        String oldHome = System.getProperty("att.home");
        System.setProperty("att.server.config", config.toString());
        System.setProperty("att.home", localHome.toString());

        Tomcat tomcat = null;
        String api = "/tools/att/api/v1";
        String auth = basic("att");
        try {
            tomcat = startScheduledWar(war, users);
            int port = tomcat.getConnector().getLocalPort();
            String origin = "http://127.0.0.1:" + port;
            JsonNode resources = getJson(port, api + "/packages/payments/resources?type=template&query=DEGRADED", auth);
            assertEquals(1, resources.path("items").size(), resources.toString());
            JsonNode resource = resources.path("items").get(0);
            assertEquals("available", resource.path("metadataState").asText(), resource.toString());
            assertEquals("dependency-unresolved", resource.path("executionReadiness").path("state").asText(), resource.toString());
            assertTrue(resource.path("executionReadiness").toString().contains(variable), resource.toString());

            JsonNode report = apiJson(port, "POST", api + "/validation", auth, origin,
                    Map.of("command", "validate", "targetKind", "template", "packageId", "payments",
                            "target", resource.path("resourceId").asText(), "environment", "SIT"), 200);
            assertEquals("PARTIAL", report.path("overallStatus").asText(), report.toString());
            assertEquals(3, report.path("exitCode").asInt(), report.toString());
            JsonNode selectedSection = null;
            JsonNode environmentRequirement = null;
            for (JsonNode section : report.path("sections"))
                if (section.path("name").asText().startsWith("Selected Resource")) selectedSection = section;
            for (JsonNode diagnostic : report.path("diagnostics"))
                if ("ATT-RESOURCE-ENV-REQUIRED".equals(diagnostic.path("code").asText())) environmentRequirement = diagnostic;
            assertNotNull(selectedSection, report.toString());
            assertEquals("WARN", selectedSection.path("status").asText(), report.toString());
            assertNotNull(environmentRequirement, report.toString());
            assertEquals("WARNING", environmentRequirement.path("severity").asText(), report.toString());
            assertFalse(report.toString().contains(localHome.toString()), report.toString());
            assertFalse(report.toString().contains(packageRoot.toString()), report.toString());
        } finally {
            if (tomcat != null) {
                try { tomcat.stop(); } finally { tomcat.destroy(); }
            }
            if (oldConfig == null) System.clearProperty("att.server.config");
            else System.setProperty("att.server.config", oldConfig);
            if (oldHome == null) System.clearProperty("att.home");
            else System.setProperty("att.home", oldHome);
        }
    }


    private static void assertServerApplicationJar(Path war,Path localHome) throws Exception {
        try (JarFile archive = new JarFile(war.toFile())) {
            JarEntry application = archive.getJarEntry("WEB-INF/lib/att-server-"+ServerBuildInfo.PRODUCT+".jar");
            assertNotNull(application, "WAR must contain the combined ATT Server application jar");
            assertNull(archive.getJarEntry("WEB-INF/classes/att/server/ApiServlet.class"),
                    "ATT application classes must not be duplicated in WEB-INF/classes");
            assertFalse(archive.stream().map(JarEntry::getName).anyMatch(name ->
                    name.matches("WEB-INF/lib/att-(engine|security|server-api|web)-[^/]+\\.jar")),
                    "ATT Engine, Security, Server API, and Web jars must be combined into the versioned att-server jar (no standalone module JAR copy in WEB-INF/lib)");
            assertFalse(archive.stream().map(JarEntry::getName).anyMatch(name ->
                    name.matches("WEB-INF/lib/att-worker-[^/]+\\.jar")),
                    "Worker jars must be absent from WEB-INF/lib; Workers load the matching Local runtime instead");
            assertFalse(archive.stream().map(JarEntry::getName).anyMatch(name ->
                            name.matches("WEB-INF/lib/poi(?:-[^/]+)?(?:-[0-9][^/]*)?\\.jar")),
                    "Apache POI belongs to the matching Local Worker runtime, not the Server WAR");
            Path localPoiCore;
            try(var localLibs=Files.list(localHome.resolve("lib"))) {
                localPoiCore=localLibs.filter(path->path.getFileName().toString().matches("poi-[0-9][^/]*\\.jar"))
                        .findFirst().orElse(null);
            }
            assertNotNull(localPoiCore,"Matching Local runtime must retain Apache POI for Excel/Native execution");
            try(JarFile poi=new JarFile(localPoiCore.toFile())) {
                assertNotNull(poi.getJarEntry("org/apache/poi/ss/usermodel/DataFormatter.class"),
                        "Local runtime POI core must contain DataFormatter");
            }
            Path extracted=Files.createTempDirectory("att-war-isolated-libs");
            try {
                List<URL> warLibs=new java.util.ArrayList<>();
                Path libDir=Files.createDirectories(extracted.resolve("WEB-INF/lib"));
                for(JarEntry entry:java.util.Collections.list(archive.entries())) {
                    if(!entry.getName().startsWith("WEB-INF/lib/")||!entry.getName().endsWith(".jar"))continue;
                    Path target=libDir.resolve(Path.of(entry.getName()).getFileName().toString());
                    try(InputStream in=archive.getInputStream(entry)) {Files.copy(in,target);}
                    warLibs.add(target.toUri().toURL());
                }
                try(URLClassLoader loader=new URLClassLoader(warLibs.toArray(URL[]::new),ClassLoader.getPlatformClassLoader())) {
                    assertThrows(ClassNotFoundException.class,()->Class.forName(
                            "org.apache.poi.ss.usermodel.DataFormatter",true,loader),
                            "Isolated WAR WEB-INF/lib classloader must not contain POI");
                    assertPackagedSshFallback(loader, extracted.resolve("isolated-ssh-home"));
                }
            } finally {
                try(var walk=Files.walk(extracted)) {
                    walk.sorted(java.util.Comparator.reverseOrder()).forEach(path->{try{Files.deleteIfExists(path);}catch(Exception ignored){}});
                }
            }
            Set<String> entries = new HashSet<>();
            try (JarInputStream app = new JarInputStream(archive.getInputStream(application))) {
                JarEntry entry;
                while ((entry = app.getNextJarEntry()) != null) entries.add(entry.getName());
            }
            assertTrue(entries.contains("att/server/ApiServlet.class"));
            assertTrue(entries.contains("att/server/api/ServerApi.class"));
            assertTrue(entries.contains("att/validation/SourceCandidateValidator.class"),
                    "Whole-candidate validation must remain available in the combined Server application jar");
            assertTrue(entries.contains("att/metrics/InspectionMetrics.class"),
                    "The combined Server jar must bundle the Inspector metrics classes the webapp instantiates");
            assertTrue(entries.contains("att/metrics/InspectionMetrics$Stage.class"));
            assertTrue(entries.contains("att/metrics/InspectionCacheKey.class"));
            assertTrue(entries.contains("att/security/SecretProtection.class"));
            assertTrue(entries.contains("att/load/LoadScenarioLoader.class"),
                    "The combined Server application jar carries the Engine and Load validation runtime");
            assertTrue(entries.contains("META-INF/resources/ui/index.html"));
            assertTrue(entries.stream().anyMatch(name -> name.matches("META-INF/resources/ui/assets/index-[^/]+\\.js")),
                    "The active Vite bundle must be packaged under Servlet static resources.");
            assertTrue(entries.stream().anyMatch(name -> name.matches("META-INF/resources/ui/assets/index-[^/]+\\.css")),
                    "The generated stylesheet must be packaged under Servlet static resources.");
            assertTrue(entries.contains("META-INF/resources/ui/legacy.html"));
            assertTrue(entries.contains("att-build.properties"));
            assertFalse(entries.contains("att/worker/WorkerMain.class"),
                    "Worker classes belong only in the Local runtime jar");
        }
    }

    private static void assertPackagedSshFallback(URLClassLoader loader, Path isolatedHome) throws Exception {
        assertNotNull(Class.forName("com.jcraft.jsch.JSch", true, loader),
                "The isolated Server WAR classloader must contain JSch for Server-side SSH Package Tools");
        Files.createDirectories(isolatedHome.resolve(".ssh"));
        Path knownHosts = isolatedHome.resolve(".ssh/known_hosts");
        Files.writeString(knownHosts, "");
        Class<?> executionEnvironment = Class.forName("att.security.ExecutionEnvironment", true, loader);
        executionEnvironment.getMethod("assign", Map.class).invoke(null, Map.of("PATH", ""));
        Class<?> runnerClass = Class.forName("att.exec.SshCommandRunner", true, loader);
        Class<?> commandRunnerClass = Class.forName("att.exec.CommandRunner", true, loader);
        Class<?> javaClientClass = Class.forName("att.exec.SshCommandRunner$JavaClient", true, loader);
        Class<?> sshConfigClass = Class.forName("att.config.SshConfig", true, loader);
        Class<?> jschClientClass = Class.forName("att.exec.JschSshClient", true, loader);
        var jschConstructor = jschClientClass.getDeclaredConstructor(Path.class);
        jschConstructor.setAccessible(true);
        Object jschClient = jschConstructor.newInstance(knownHosts);
        var localSshAvailable = runnerClass.getMethod("localSshAvailable");
        java.util.function.BooleanSupplier localSshUnavailable = () -> {
            try {
                return (Boolean) localSshAvailable.invoke(null);
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException("Could not inspect packaged OpenSSH availability", failure);
            }
        };
        java.io.ByteArrayOutputStream warningBytes = new java.io.ByteArrayOutputStream();
        var runnerConstructor = runnerClass.getDeclaredConstructor(commandRunnerClass,
                java.util.function.BooleanSupplier.class, javaClientClass, java.io.PrintStream.class);
        runnerConstructor.setAccessible(true);
        Object runner = runnerConstructor.newInstance(null, localSshUnavailable, jschClient,
                new java.io.PrintStream(warningBytes, true, java.nio.charset.StandardCharsets.UTF_8));
        var transportName = runnerClass.getDeclaredMethod("transportName");
        transportName.setAccessible(true);
        assertEquals("mwiede/jsch", transportName.invoke(runner),
                "An empty Worker environment must select the packaged Java SSH fallback");
        int closedPort;
        try (java.net.ServerSocket portProbe = new java.net.ServerSocket(0)) {
            closedPort = portProbe.getLocalPort();
        }
        var sshConfig = sshConfigClass.getConstructor(String.class, String.class, int.class, String.class)
                .newInstance("127.0.0.1", "att", closedPort, "");
        var runRaw = runnerClass.getDeclaredMethod("runRaw", sshConfigClass, java.time.Duration.class,
                java.time.Duration.class, String.class, Path.class);
        runRaw.setAccessible(true);
        var failure = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> runRaw.invoke(runner, sshConfig, java.time.Duration.ofSeconds(1),
                        java.time.Duration.ofSeconds(2), "true", isolatedHome));
        assertInstanceOf(java.io.IOException.class, failure.getCause());
        assertTrue(failure.getCause().getMessage().contains("Java SSH execution failed"),
                String.valueOf(failure.getCause()));
        assertFalse(failure.getCause() instanceof NoClassDefFoundError,
                "The packaged fallback must reach the real JSch client before the expected local connection refusal");
        assertTrue(warningBytes.toString(java.nio.charset.StandardCharsets.UTF_8)
                        .contains("local ssh command not found"),
                "The packaged Runner must report selecting Java SSH when PATH has no OpenSSH");
    }

    @Test
    void packagedWarExecutesScheduledLoadLifecycleAcrossRestartUnderNonRootContext() throws Exception {
        Path war = Path.of(System.getProperty("att.server.war"));
        assertTrue(Files.isRegularFile(war), "Packaged server WAR must exist: " + war);
        Path localHome = createScheduledLocalRuntime();
        Files.createDirectories(localHome.resolve("lib"));
        Path packages = Files.createDirectories(temp.resolve("scheduled-packages"));
        Path packageRoot = Files.createDirectories(packages.resolve("payments"));
        writeScheduledPackage(packageRoot, localHome);
        Path users = Files.writeString(temp.resolve("scheduled-tomcat-users.xml"),
                "<tomcat-users><role rolename=\"ATT_USER\"/><role rolename=\"ATT_ADMIN\"/>"
                        + "<user username=\"att\" password=\"secret\" roles=\"ATT_USER\"/>"
                        + "<user username=\"schedule-admin\" password=\"secret\" roles=\"ATT_USER\"/>"
                        + "<user username=\"system-admin\" password=\"secret\" roles=\"ATT_ADMIN\"/></tomcat-users>");
        Path javaBin = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java");
        Path config = Files.writeString(temp.resolve("scheduled-war-server.yaml"),
                "server:\n  runtimeConfigPath: " + yaml(localHome.resolve("config/config.yaml")) + "\n  dataDir: " + yaml(temp.resolve("scheduled-war-data")) + "\n  javaExecutable: " + yaml(javaBin)
                        + "\n  authenticationRequired: true\n  inlineLoad:\n    enabled: true\n  inspection:\n    enabled: true\n    maxConcurrent: 1\n    queuedLimit: 2\n    timeoutMs: 30000\n    heapMaxMb: 256"
                        + "\n    safeTextSources:\n      payments:\n        - config/tools/att-helper.sh"
                        + "\n  scheduling:\n    enabled: true\n    minimumIntervalMinutes: 1\n    pollIntervalSeconds: 5\n    maxConcurrentRuns: 1"
                        + "\nworkers:\n  maxConcurrent: 1\n  queuedLimit: 1\n  maxConcurrentLoad: 1\npackages:\n  allowedRoots:\n    - " + yaml(packages)
                        + "\n  entries:\n    payments: " + yaml(packageRoot) + "\n");
        String oldConfig = System.getProperty("att.server.config");
        String oldHome = System.getProperty("att.home");
        System.setProperty("att.server.config", config.toString());
        System.setProperty("att.home", localHome.toString());
        Tomcat tomcat = null;
        String admin = "Basic " + Base64.getEncoder().encodeToString("schedule-admin:secret".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String ordinary = "Basic " + Base64.getEncoder().encodeToString("att:secret".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String systemAdmin = "Basic " + Base64.getEncoder().encodeToString("system-admin:secret".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String api = "/tools/att/api/v1";
        String firstScheduleId;
        String secondScheduleId;
        String inlineScheduleId;
        String jobId;
        try {
            tomcat = startScheduledWar(war, users);
            int port = tomcat.getConnector().getLocalPort();
            String origin = "http://127.0.0.1:" + port;
            assertEquals(401, get(port, api + "/load-schedules", null));
            assertEquals(200, get(port, api + "/load-schedules", ordinary), "Every active USER can read shared schedules");
            assertEquals(200, get(port, api + "/load-schedules", admin));
            String configurationFilesPath = api + "/packages/payments/configuration/files?path=config&limit=100";
            assertEquals(401, get(port, configurationFilesPath, null), "Configuration file listings retain the Tomcat authentication boundary.");
            JsonNode configurationFiles = getJson(port, configurationFilesPath, ordinary);
            assertEquals("ready", configurationFiles.path("state").asText());
            JsonNode listedConfigSource = null;
            JsonNode safeHelperFiles = getJson(port, api + "/packages/payments/configuration/files?path=config/tools&limit=100", ordinary);
            assertEquals("ready", safeHelperFiles.path("state").asText());
            JsonNode listedSafeHelper = null;
            for (JsonNode item : configurationFiles.path("items")) {
                if ("config/config.yaml".equals(item.path("path").asText())) listedConfigSource = item;
            }
            for (JsonNode item : safeHelperFiles.path("items")) {
                if ("config/tools/att-helper.sh".equals(item.path("path").asText())) listedSafeHelper = item;
            }
            assertNotNull(listedConfigSource);
            assertTrue(listedConfigSource.path("sourceAvailable").asBoolean(),
                    "The default safe-package-files policy permits bounded, sanitized package-local text.");
            assertNotNull(listedSafeHelper);
            assertTrue(listedSafeHelper.path("sourceAvailable").asBoolean());
            String configurationSourcePath = api + "/packages/payments/configuration/source?path="
                    + java.net.URLEncoder.encode("config/tools/att-helper.sh", java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(401, get(port, configurationSourcePath, null), "Configuration source retains the Tomcat authentication boundary.");
            JsonNode configurationSource = getJson(port, configurationSourcePath, ordinary);
            assertTrue(configurationSource.path("available").asBoolean());
            assertEquals("config/tools/att-helper.sh", configurationSource.path("logicalPath").asText());
            assertTrue(configurationSource.path("text").asText().contains("# Safe configuration helper source"));
            JsonNode safeConfigSource = getJson(port, api + "/packages/payments/configuration/source?path="
                    + java.net.URLEncoder.encode("config/config.yaml", java.nio.charset.StandardCharsets.UTF_8), ordinary);
            assertTrue(safeConfigSource.path("available").asBoolean());
            assertTrue(safeConfigSource.path("text").asText().contains("testcase:"));
            assertSharedConfiguration(port,api,ordinary);
            String recordsPath = api + "/packages/payments/configuration/testdata/generatedAccounts/records?environment=SIT&limit=5";
            assertEquals(401, get(port, recordsPath, null), "Testdata records remain behind the Tomcat authentication boundary.");
            JsonNode generatedMetadata = getJson(port, recordsPath, ordinary);
            assertEquals("preview-required", generatedMetadata.path("state").asText());
            assertEquals(121, generatedMetadata.path("recordCount").asInt());
            assertEquals(0, generatedMetadata.path("records").size(), "Generated rows must stay unloaded until explicitly requested.");
            JsonNode generatedPreview = getJson(port, recordsPath + "&previewGenerated=true", ordinary);
            assertEquals("ready", generatedPreview.path("state").asText());
            assertEquals(5, generatedPreview.path("records").size());
            assertEquals(1000, generatedPreview.path("records").get(0).path("sequence").asInt());

            JsonNode configurationOrigin = getJson(port, api + "/packages/payments/configuration/source?path="
                    + java.net.URLEncoder.encode("config/source-references.yaml", java.nio.charset.StandardCharsets.UTF_8), ordinary);
            assertTrue(configurationOrigin.path("available").asBoolean(), configurationOrigin.toString());
            JsonNode configurationReference = null;
            for (JsonNode item : configurationOrigin.path("fileReferences"))
                if ("config/tools/att-helper.sh".equals(item.path("logicalPath").asText())) configurationReference = item;
            assertNotNull(configurationReference, configurationOrigin.toString());
            String referenceId = configurationReference.path("referenceId").asText();
            assertTrue(referenceId.matches("[A-Za-z0-9_-]{20,4096}"), "The public reference is an opaque Server token.");
            String referencedSourcePath = api + "/packages/payments/configuration/source?path="
                    + java.net.URLEncoder.encode("config/tools/att-helper.sh", java.nio.charset.StandardCharsets.UTF_8)
                    + "&origin=" + java.net.URLEncoder.encode("config/source-references.yaml", java.nio.charset.StandardCharsets.UTF_8)
                    + "&referenceId=" + java.net.URLEncoder.encode(referenceId, java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(401, get(port, referencedSourcePath, null), "Referenced package files retain the Server authentication boundary.");
            JsonNode referencedSource = getJson(port, referencedSourcePath, ordinary);
            assertTrue(referencedSource.path("available").asBoolean());
            assertEquals("config/tools/att-helper.sh", referencedSource.path("logicalPath").asText());
            assertEquals("shell", referencedSource.path("format").asText());
            assertTrue(referencedSource.path("text").asText().contains("Safe configuration helper source"));
            assertFalse(referencedSource.path("text").asText().contains("helper-secret"),
                    "Safe source projection must scrub classified-looking password values before the UI receives them.");
            assertTrue(referencedSource.path("redacted").asBoolean());
            String unverifiedReferencePath = referencedSourcePath.substring(0, referencedSourcePath.indexOf("&referenceId="));
            assertEquals(404, get(port, unverifiedReferencePath, ordinary),
                    "Origin and path alone cannot authorize navigation to a referenced package file.");
            String deniedSourcePath = api + "/packages/payments/configuration/source?path="
                    + java.net.URLEncoder.encode("templates/SCHEDULED/template.yaml", java.nio.charset.StandardCharsets.UTF_8)
                    + "&origin=" + java.net.URLEncoder.encode("templates/SCHEDULED/template.yaml", java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(404, get(port, deniedSourcePath, ordinary),
                    "A caller-supplied origin does not authorize configuration navigation to arbitrary package files.");

            Map<String,Object> runDefinition=Map.of("schemaVersion","att-execution/v1","executionType","run",
                    "packageId","payments","environment","SIT","target",Map.of("type","template","id","SCHEDULED"),
                    "input",Map.of(),"options",Map.of("debug",false));
            assertEquals(401,apiStatus(port,"POST",api+"/drafts/run",null,origin,runDefinition));
            JsonNode runDraft=apiJson(port,"POST",api+"/drafts/run",admin,origin,runDefinition,201);
            String runDraftId=runDraft.path("draftId").asText();
            assertEquals("run",runDraft.path("executionType").asText());
            assertEquals(404,get(port,api+"/drafts/"+runDraftId,ordinary));
            Map<String,Object> runScheduleInput=Map.of("name","One-time functional RUN","packageId","payments",
                    "environment","SIT","executionType","run","draftId",runDraftId,"enabled",false,
                    "runAt",java.time.Instant.now().plusSeconds(3600).toString());
            assertEquals(404,apiStatus(port,"POST",api+"/schedules",ordinary,origin,runScheduleInput),
                    "A USER has schedule access, while validated drafts remain scoped to their creator");
            JsonNode runSchedule=apiJson(port,"POST",api+"/schedules",admin,origin,runScheduleInput,201);
            assertEquals("att-schedule/v2",runSchedule.path("schemaVersion").asText());
            assertFalse(runSchedule.has("runInput"));
            JsonNode runSchedules=getJson(port,api+"/schedules?executionType=run",admin);
            assertEquals(1,runSchedules.path("items").size(),runSchedules.toString());
            assertEquals(400,get(port,api+"/schedules?executionType=debug",admin));
            JsonNode acceptedRun=apiJson(port,"POST",api+"/jobs/run",admin,origin,
                    Map.of("packageId","payments","draftId",runDraftId),202);
            assertEquals("run",acceptedRun.path("executionType").asText());
            String runJobPath=api+"/jobs/"+acceptedRun.path("jobId").asText();
            awaitJobStatus(port,runJobPath,admin,"PASS");
            assertEquals("PASS",getJson(port,runJobPath+"/result",admin).path("job").path("status").asText());
            assertTrue(firstSseEventId(port,runJobPath+"/events",admin)>0);
            assertTrue(sseDataUntil(port,runJobPath+"/events",admin,"[RUN]").contains("[RUN]"),"RUN live output must include a shared console line");
            assertEquals(403,get(port,api+"/metrics",admin),"System metrics stay restricted to the system administrator role.");
            JsonNode metrics=getJson(port,api+"/metrics",systemAdmin);
            assertFalse(metrics.path("jobStorage").path("enabled").asBoolean());
            assertEquals("disabled",metrics.path("jobStorage").path("state").asText());
            assertTrue(metrics.path("jobStorage").path("totalBytes").isNull()||metrics.path("jobStorage").path("totalBytes").isMissingNode());
            assertEquals(404,apiStatus(port,"POST",api+"/jobs/run",admin,origin,Map.of("packageId","payments","draftId",runDraftId)));
            assertEquals(200,apiStatus(port,"DELETE",api+"/schedules/"+runSchedule.path("id").asText(),admin,origin,null));

            Map<String, Object> inlineScenario = Map.of(
                    "schemaVersion", "att-load/v1.6",
                    "workloads", List.of(Map.of("id", "scheduled-snapshot", "target", Map.of("type", "template", "id", "SCHEDULED"),
                            "load", Map.of("users", 1, "duration", "1s"))));
            JsonNode inlineDraft = apiJson(port, "POST", api + "/drafts/load", admin, origin,
                    Map.of("packageId", "payments", "environment", "SIT", "scenario", inlineScenario), 201);
            Map<String, Object> inlineScheduleInput = new java.util.LinkedHashMap<>();
            inlineScheduleInput.put("name", "Validated UI snapshot");inlineScheduleInput.put("packageId", "payments");
            inlineScheduleInput.put("draftId", inlineDraft.path("draftId").asText());inlineScheduleInput.put("environment", "SIT");
            inlineScheduleInput.put("timezone", "UTC");inlineScheduleInput.put("cron", "0 2 * * *");
            inlineScheduleInput.put("maxConcurrentRuns", 1);inlineScheduleInput.put("enabled", false);
            JsonNode inlineSchedule = apiJson(port, "POST", api + "/load-schedules", admin, origin, inlineScheduleInput, 201);
            inlineScheduleId = inlineSchedule.path("id").asText();
            assertTrue(inlineSchedule.path("inlineSnapshot").asBoolean());
            assertFalse(inlineSchedule.has("inlineScenario"), "Validated scenario contents must not be returned in schedule API views.");
            assertTrue(inlineSchedule.path("scenario").isNull());

            JsonNode preview = apiJson(port, "POST", api + "/load-schedules/preview", admin, origin,
                    Map.of("timezone", "UTC", "cron", "0 2 * * *"), 200);
            assertEquals("UTC", preview.path("timezone").asText());
            assertTrue(preview.path("nextRunAt").isTextual(), "The real Server preview must return its next occurrence.");

            Map<String, Object> invalid = new java.util.LinkedHashMap<>(scheduleRequest("Invalid scenario", "load/invalid.yaml"));
            invalid.put("environment", "SIT");
            assertEquals(401, apiStatus(port, "POST", api + "/load-schedules", null, origin, invalid));
            assertEquals(400, apiStatus(port, "POST", api + "/load-schedules", ordinary, origin, invalid),
                    "A USER reaches schedule validation instead of being denied by role");
            JsonNode invalidSchedule = apiJsonResponse(port, "POST", api + "/load-schedules", admin, origin, invalid, 400);
            JsonNode invalidDiagnostic = invalidSchedule.path("diagnostics").path(0);
            assertEquals("ATT-LOAD-001", invalidDiagnostic.path("code").asText());
            assertTrue(invalidDiagnostic.path("summary").asText().length() > 0);
            assertNotEquals("Load or Debug input failed schema or target validation",
                    invalidDiagnostic.path("summary").asText());
            assertEquals("load/invalid.yaml", invalidDiagnostic.path("file").asText());
            assertEquals("load/invalid.yaml", invalidDiagnostic.path("sourceFile").asText());
            assertTrue(invalidDiagnostic.path("line").asInt() > 0, invalidDiagnostic.toString());
            assertTrue(invalidDiagnostic.path("sourceColumn").asInt() > 0, invalidDiagnostic.toString());
            assertFalse(invalidDiagnostic.toString().contains(packageRoot.toString()), invalidDiagnostic.toString());
            assertFalse(invalidDiagnostic.toString().contains("$EXTERNAL"), invalidDiagnostic.toString());
            assertEquals("payments", invalidDiagnostic.path("packageId").asText());
            assertEquals("SIT", invalidDiagnostic.path("environment").asText());
            assertEquals("SCHEDULED", invalidDiagnostic.path("targets").path(0).path("id").asText());
            assertTrue(invalidSchedule.path("requestId").isTextual());
            assertEquals(invalidSchedule.path("requestId").asText(),
                    invalidDiagnostic.path("requestId").asText());

            JsonNode first = apiJson(port, "POST", api + "/load-schedules", admin, origin,
                    scheduleRequest("Nightly payments", "load/scenario.yaml"), 201);
            firstScheduleId = first.path("id").asText();
            assertFalse(first.path("enabled").asBoolean(), "New schedules must default to paused.");
            JsonNode second = apiJson(port, "POST", api + "/load-schedules", admin, origin,
                    scheduleRequest("Secondary payments", "load/scenario.yaml"), 201);
            secondScheduleId = second.path("id").asText();

            assertEquals(401, apiStatus(port, "POST", api + "/load-schedules/" + firstScheduleId + "/trigger", null, origin, null));
            assertEquals(200, get(port, api + "/load-schedules/" + firstScheduleId, ordinary),
                    "Schedules created by another USER remain visible");
            assertEquals(200, apiStatus(port, "POST", api + "/load-schedules/" + firstScheduleId + "/pause", admin, origin, null));
            assertFalse(getJson(port, api + "/load-schedules/" + firstScheduleId, admin).path("enabled").asBoolean());
            assertEquals(200, apiStatus(port, "POST", api + "/load-schedules/" + firstScheduleId + "/resume", admin, origin, null));
            assertTrue(getJson(port, api + "/load-schedules/" + firstScheduleId, admin).path("enabled").asBoolean());

            JsonNode trigger = apiJson(port, "POST", api + "/load-schedules/" + firstScheduleId + "/trigger", admin, origin, null, 202);
            assertEquals("submitted", trigger.path("status").asText());
            jobId = trigger.path("jobId").asText();
            assertTrue(jobId.matches("J[0-9A-F]{16}"));
            JsonNode activeJob = getJson(port, api + "/jobs/" + jobId, admin);
            JsonNode jobResult = getJson(port, api + "/jobs/" + jobId + "/result", admin);
            assertTrue(List.of("QUEUED", "PREPARING", "RUNNING").contains(activeJob.path("status").asText()),
                    "The real scheduled Load should remain active long enough to exercise capacity handling: "
                            + activeJob + " result=" + jobResult);

            JsonNode rejected = apiJson(port, "POST", api + "/load-schedules/" + secondScheduleId + "/trigger", admin, origin, null, 202);
            JsonNode firstJobResult = getJson(port, api + "/jobs/" + jobId + "/result", admin);
            assertEquals("skipped", rejected.path("status").asText(),
                    "A concurrent scheduled run must occupy global capacity; occurrence=" + rejected
                            + " job=" + getJson(port, api + "/jobs/" + jobId, admin)
                            + " result=" + firstJobResult);
            assertEquals("global-scheduled-load-capacity", rejected.path("reason").asText());
            JsonNode secondHistory = getJson(port, api + "/load-schedules/" + secondScheduleId + "/executions", admin);
            assertEquals("global-scheduled-load-capacity", secondHistory.path("items").get(0).path("reason").asText());

            long eventCursor = firstSseEventId(port, api + "/jobs/" + jobId + "/events", admin);
            assertTrue(sseDataUntil(port, api + "/jobs/" + jobId + "/events", admin, "[LOAD]").contains("[LOAD]"),
                    "LOAD live output must include a bounded console line");
            assertEquals(200, apiStatus(port, "DELETE", api + "/jobs/" + jobId, admin, origin, null));
            awaitJobStatus(port, api + "/jobs/" + jobId, admin, "CANCELLED");
            assertLastEventIdResume(port, api + "/jobs/" + jobId + "/events", admin, eventCursor);
            JsonNode firstHistory = getJson(port, api + "/load-schedules/" + firstScheduleId + "/executions", admin);
            assertEquals(jobId, firstHistory.path("items").get(0).path("jobId").asText());
            assertJobDeepLink(port, admin, jobId);

            tomcat.stop();
            tomcat.destroy();
            tomcat = null;

            tomcat = startScheduledWar(war, users);
            port = tomcat.getConnector().getLocalPort();
            origin = "http://127.0.0.1:" + port;
            JsonNode restored = getJson(port, api + "/load-schedules", admin);
            assertEquals(3, restored.path("items").size(), "Path-based schedules and the validated snapshot must persist across a Tomcat restart.");
            JsonNode restoredInlineSchedule = getJson(port, api + "/load-schedules/" + inlineScheduleId, admin);
            assertTrue(restoredInlineSchedule.path("inlineSnapshot").asBoolean());
            assertTrue(restoredInlineSchedule.path("scenario").isNull());
            assertFalse(restoredInlineSchedule.has("inlineScenario"));
            assertTrue(getJson(port, api + "/load-schedules/" + firstScheduleId, admin).path("enabled").asBoolean(),
                    "The resumed schedule state must persist across restart.");
            assertEquals(jobId, getJson(port, api + "/load-schedules/" + firstScheduleId + "/executions", admin)
                    .path("items").get(0).path("jobId").asText(), "Occurrence history and job links must persist across restart.");
            assertEquals("CANCELLED", getJson(port, api + "/jobs/" + jobId, admin).path("status").asText());

            assertEquals(200, apiStatus(port, "DELETE", api + "/load-schedules/" + secondScheduleId, admin, origin, null));
            assertEquals("global-scheduled-load-capacity", getJson(port, api + "/load-schedules/" + secondScheduleId + "/executions", admin)
                    .path("items").get(0).path("reason").asText(), "Deleting a schedule must retain its occurrence history.");
            assertEquals(200, apiStatus(port, "DELETE", api + "/load-schedules/" + firstScheduleId, admin, origin, null));
            assertEquals(404, get(port, api + "/load-schedules/" + firstScheduleId, admin));
            assertEquals(200, apiStatus(port, "DELETE", api + "/load-schedules/" + inlineScheduleId, admin, origin, null));
        } finally {
            if (tomcat != null) {
                try { tomcat.stop(); } finally { tomcat.destroy(); }
            }
            if (oldConfig == null) System.clearProperty("att.server.config");
            else System.setProperty("att.server.config", oldConfig);
            if (oldHome == null) System.clearProperty("att.home");
            else System.setProperty("att.home", oldHome);
        }
    }

    private Path createScheduledLocalRuntime() throws Exception {
        Path home = Files.createDirectory(temp.resolve("scheduled-local-runtime"));
        Path lib = Files.createDirectories(home.resolve("lib"));
        Set<String> added = new HashSet<>();
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(lib.resolve("att-local-" + ServerBuildInfo.PRODUCT + ".jar")))) {
            for (String module : List.of("att-security", "att-cli", "att-engine", "att-remote", "att-server-api", "att-worker")) {
                Path classes = Path.of(module, "target/classes");
                try (var paths = Files.walk(classes)) {
                    for (Path source : (Iterable<Path>) paths.filter(Files::isRegularFile)::iterator) {
                        String name = classes.relativize(source).toString().replace(java.io.File.separatorChar, '/');
                        if (!added.add(name)) continue;
                        jar.putNextEntry(new JarEntry(name));
                        Files.copy(source, jar);
                        jar.closeEntry();
                    }
                }
            }
        }
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        for (String element : classpath.split(java.util.regex.Pattern.quote(System.getProperty("path.separator")))) {
            Path dependency = Path.of(element);
            if (!Files.isRegularFile(dependency) || !dependency.getFileName().toString().endsWith(".jar")) continue;
            String name = dependency.getFileName().toString();
            if (name.startsWith("att-") || name.startsWith("tomcat-") || name.contains("servlet-api")) continue;
            Path target = lib.resolve(name);
            if (!Files.exists(target)) Files.copy(dependency, target);
        }
        return home;
    }

    private static void writeScheduledPackage(Path packageRoot, Path localHome) throws Exception {
        Path templates = Files.createDirectories(packageRoot.resolve("templates/SCHEDULED"));
        Path loads = Files.createDirectories(packageRoot.resolve("load"));
        Files.createDirectories(packageRoot.resolve("testcase"));
        Path nestedTool = Files.createDirectories(packageRoot.resolve("tools/mq")).resolve("check-queue.sh");
        Path fppTools = Files.createDirectories(packageRoot.resolve("tools/fpp"));
        Path configRoot = Files.createDirectories(localHome.resolve("config"));
        Files.writeString(configRoot.resolve("config.yaml"),
                "schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments:\n  SIT: {}\n  UAT: {}\n"
                        + "testcase:\n  root: testcase\ntemplates:\n  root: templates\n");
        Files.writeString(configRoot.resolve("source-references.yaml"), "payload: '&{config/tools/att-helper.sh}'\n");
        Path tools = Files.createDirectories(configRoot.resolve("tools"));
        Files.writeString(tools.resolve("att-helper.sh"), "#!/bin/sh\n# Safe configuration helper source\necho password=helper-secret\n");
        Files.writeString(packageRoot.resolve("tools/checkQueue.yaml"),
                "schemaVersion: att-tool/v1\nid: checkQueue\nname: Check queue\n"
                +"description: Nested Tool script default source\ncommand: [bash, tools/mq/check-queue.sh]\n"
                +"stdoutFormat: text\narguments: {}\n");
        Files.writeString(fppTools.resolve("tool-group.yaml"),
                "schemaVersion: att-tool-group/v3.0\nid: fpp\nname: FPP reference tools\n"
                +"description: Grouped Package Tool source navigation fixture\ntools: [inspectFiles.yaml]\n");
        Files.writeString(fppTools.resolve("inspectFiles.yaml"),
                "schemaVersion: att-tool/v1\nid: inspectFiles\nname: Inspect files\n"
                +"description: Read-only source navigation fixture\ncommand: [bash, tools/mq/check-queue.sh]\n"
                +"stdoutFormat: text\narguments: {}\n");
        Files.writeString(nestedTool, "#!/bin/sh\n# package-local script source\necho safe\n");
        Files.writeString(packageRoot.resolve("package.yaml"),"schemaVersion: att-package/v1\ntestdata: {descriptors: [testdata/generated.yaml]}\n");
        Path testdata = Files.createDirectories(packageRoot.resolve("testdata"));
        Files.writeString(testdata.resolve("generated.yaml"),
                "schemaVersion: att-testdata/v1.0\nid: generatedAccounts\nrecords:\n  generate:\n    seq:\n      from: 1000\n      to: 1120\n      format: '%06d'\n  record:\n    id: 'A-%{seq}'\n"
                        + "selection:\n  strategy: sequential\n  exhaustion: stop\n");
        Files.writeString(templates.resolve("template.yaml"),
                "schemaVersion: att-template/v3.6\nname: SCHEDULED\ndescription: stock Tomcat scheduler test\nactions:\n"
                        + "  message:\n    type: log\n    message: scheduled Load integration\n");
        Path payload = Files.createDirectories(templates.resolve("payload"));
        Files.writeString(payload.resolve("request.txt"), "request: payload\npassword: template-secret\n");
        Files.writeString(loads.resolve("scenario.yaml"),
                "schemaVersion: att-load/v1.6\nworkloads:\n  - id: scheduled-long-run\n    target:\n      type: template\n      id: SCHEDULED\n"
                        + "    load:\n      users: 1\n      duration: 30s\n    execution:\n      thinkTime: 1s\n");
        Files.writeString(loads.resolve("invalid.yaml"), "schemaVersion: att-load/invalid\nworkloads:\n"
                + "  - id: invalid-snapshot\n    target:\n      type: template\n      id: SCHEDULED\n"
                + "    load:\n      users: 1\n      duration: 1s\n");
    }

    private void assertCliAndTomcatDiagnosticFidelity(int port, String api, String auth, String origin,
                                                     Path packageRoot, Path localHome) throws Exception {
        String expression="&{./Pacs008.xml}";
        ProcessBuilder builder=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-Datt.home="+localHome,"-cp",localHome.resolve("lib").toString()+"/*","att.FrameworkRunner",
                "debug","flow","diagnostic.fidelity.v1","--config",localHome.resolve("config/config.yaml").toString(),
                "--output-dir",temp.resolve("cli-diagnostic-output").toString(),"--format","json");
        builder.directory(packageRoot.toFile());
        builder.environment().put("ATT_PACKAGE_ROOT",packageRoot.toString());
        Path cliOutput=temp.resolve("cli-diagnostic.txt");builder.redirectErrorStream(true).redirectOutput(cliOutput.toFile());
        Process cli=builder.start();assertTrue(cli.waitFor(30,TimeUnit.SECONDS));
        assertNotEquals(0,cli.exitValue());String cliText=Files.readString(cliOutput);
        assertTrue(cliText.contains(expression),cliText);assertFalse(cliText.contains("&{.$EXTERNAL"),cliText);
        // #254 snapshots require a complete, resolvable File-expression closure.
        // A nonexistent source must fail closed at admission instead of starting a
        // Worker with untracked input or publishing a misleading partial archive.
        JsonNode rejected=apiJsonResponse(port,"POST",api+"/jobs/debug",auth,origin,
                Map.of("packageId","payments","target",Map.of("type","flow","id","diagnostic.fidelity.v1")),400);
        String publicText=rejected.toString();
        assertEquals("ATT-SERVER-INVALID-REQUEST",rejected.path("error").path("code").asText());
        assertTrue(publicText.contains("Pacs008.xml"),publicText);
        assertFalse(publicText.contains("&{.$EXTERNAL"),publicText);
        assertFalse(publicText.contains(packageRoot.toString()),publicText);
        assertFalse(publicText.contains(localHome.toString()),publicText);
    }

    private static void writeReferenceFlowSource(Path packageRoot) throws Exception {
        Path payload = Files.createDirectories(packageRoot.resolve("templates/SCHEDULED/payload"));
        Path referenceFlow = Files.createDirectories(packageRoot.resolve("templates/flows/reference"));
        Path diagnosticFlow=Files.createDirectories(packageRoot.resolve("templates/flows/diagnostic"));
        Files.writeString(diagnosticFlow.resolve("debug.yaml"), "schemaVersion: att-debug/v1.2\ninputs: {}\n");
        Files.writeString(diagnosticFlow.resolve("flow.yaml"),
                "schemaVersion: att-flow/v3.6\nid: diagnostic.fidelity.v1\nname: Diagnostic fidelity\ndescription: Missing payload regression\nactions:\n"
                +"  payload:\n    type: log\n    message: \"&{./Pacs008.xml}\"\n");
        Files.writeString(payload.resolve("request.xml"), "<request>safe payload</request>\n");
        Files.writeString(payload.resolve("unlisted-request.xml"), "<request>policy-blocked payload</request>\n");
        Files.writeString(referenceFlow.resolve("flow.yaml"),
                "schemaVersion: att-flow/v3.6\r\n# Source formatting survives the authorized Server view.\r\n\r\n"
                        + "id: reference.flow.v1\r\nname: Reference Flow\r\n"
                        + "description: Exercises safe package file links in a Flow source.\r\nactions:\r\n"
                        + "  inspectPayload:\r\n    type: log\r\n    message: \"Request &{../../SCHEDULED/payload/request.xml}\"\r\n"
                        + "  policyBlockedPayload:\r\n    type: log\r\n    message: \"Request &{../../SCHEDULED/payload/unlisted-request.xml}\"\r\n"
                        + "  inspectAgain:\r\n    type: log\r\n    message: \"Replay &{../../SCHEDULED/payload/request.xml}\"\r\n");
    }

    private void runServerUiPlaywright(String origin) throws Exception {
        Path output = temp.resolve("server-ui-playwright.log");
        runServerUiPlaywrightScript(origin, "server-api-smoke.cjs", output);
        if ("1".equals(System.getenv("ATT_UI_EXPLORER_ONLY"))) return;
        runServerUiPlaywrightScript(origin, "validation-server-smoke.cjs", temp.resolve("validation-server-playwright.log"));
        runServerUiPlaywrightScript(origin, "saved-scenario-server.cjs", temp.resolve("saved-scenario-playwright.log"));
    }

    private void runServerUiPlaywrightScript(String origin, String script, Path output) throws Exception {
        Path harness = Path.of("tools", "ui-acceptance").toAbsolutePath();
        ProcessBuilder builder = new ProcessBuilder("node", script)
                .directory(harness.toFile()).redirectErrorStream(true).redirectOutput(output.toFile());
        builder.environment().put("ATT_UI_SERVER_ORIGIN", origin);
        builder.environment().put("ATT_UI_SERVER_USERNAME", "schedule-admin");
        builder.environment().put("ATT_UI_SERVER_PASSWORD", "secret");
        Process process = builder.start();
        if (!process.waitFor(120, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("Playwright did not finish " + script + " within 120 seconds. "
                    + (Files.exists(output) ? Files.readString(output) : ""));
        }
        String log = Files.exists(output) ? Files.readString(output) : "";
        assertEquals(0, process.exitValue(), "Playwright against the authenticated non-root Tomcat WAR failed:\n" + log);
    }

    private static void copySchemas(Path packageRoot) throws Exception {
        Path source = Path.of("schemas").toRealPath();
        Path destination = packageRoot.resolve("schemas");
        try (var paths = Files.walk(source)) {
            for (Path path : (Iterable<Path>) paths::iterator) {
                Path target = destination.resolve(source.relativize(path));
                if (Files.isDirectory(path)) Files.createDirectories(target);
                else {
                    Files.createDirectories(target.getParent());
                    Files.copy(path, target);
                }
            }
        }
    }

    private static Map<String, Object> scheduleRequest(String name, String scenario) {
        return Map.of("name", name, "packageId", "payments", "scenario", scenario,
                "timezone", "UTC", "cron", "0 2 * * *", "maxConcurrentRuns", 1, "enabled", false);
    }

    private static JsonNode apiJson(int port, String method, String path, String authorization, String origin,
                                    Object body, int expectedStatus) throws Exception {
        HttpURLConnection connection = open(port, path, authorization);
        connection.setConnectTimeout(5000);
        // Source-closure acceptance may be slower under heavily shared CI runners.
        connection.setReadTimeout(120000);
        connection.setRequestMethod(method);
        if (origin != null) connection.setRequestProperty("Origin", origin);
        if (body != null) {
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json");
            try (var output = connection.getOutputStream()) {
                output.write(ServerRuntime.JSON.writeValueAsBytes(body));
            }
        }
        try {
            int status = connection.getResponseCode();
            JsonNode response;
            try(var stream=status >= 400 ? connection.getErrorStream() : connection.getInputStream()) {
                assertNotNull(stream, "Expected a JSON response body");
                response=ServerRuntime.JSON.readTree(stream);
            }
            assertEquals(expectedStatus, status, method + " " + path + apiStatusDiagnostic(response, status));
            return response;
        } finally {
            connection.disconnect();
        }
    }

    private static JsonNode apiJsonResponse(int port, String method, String path, String authorization, String origin,
                                            Object body, int expectedStatus) throws Exception {
        HttpURLConnection connection = open(port, path, authorization);
        connection.setConnectTimeout(5000);
        // Source-closure acceptance may be slower under heavily shared CI runners.
        connection.setReadTimeout(120000);
        connection.setRequestMethod(method);
        if (origin != null) connection.setRequestProperty("Origin", origin);
        if (body != null) {
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json");
            try (var output = connection.getOutputStream()) {
                output.write(ServerRuntime.JSON.writeValueAsBytes(body));
            }
        }
        try {
            int status = connection.getResponseCode();
            // An HttpURLConnection error stream is single-consumption. Parse once
            // before producing diagnostics; a second getErrorStream() read may fail
            // with "stream is closed", masking a valid expected 4xx response.
            JsonNode response;
            try (var stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream()) {
                assertNotNull(stream, "Expected a JSON response body");
                response = ServerRuntime.JSON.readTree(stream);
            }
            assertEquals(expectedStatus, status, method + " " + path + apiStatusDiagnostic(response,status));
            return response;
        } finally { connection.disconnect(); }
    }

    private static String apiStatusDiagnostic(JsonNode response,int status) {
        if(status<400)return "";
        JsonNode body=response==null?ServerRuntime.JSON.getNodeFactory().nullNode():response;
        JsonNode error=body.path("error");
        String outcome=body.path("outcome").asText("");
        return " (code="+error.path("code").asText("unknown")
                +", summary="+error.path("summary").asText("unavailable")
                +(outcome.isEmpty()?"":", outcome="+outcome)+")";
    }

    private static int apiStatus(int port, String method, String path, String authorization, String origin, Object body) throws Exception {
        HttpURLConnection connection = open(port, path, authorization);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(30000);
        connection.setRequestMethod(method);
        if (origin != null) connection.setRequestProperty("Origin", origin);
        if (body != null) {
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json");
            try (var output = connection.getOutputStream()) {
                output.write(ServerRuntime.JSON.writeValueAsBytes(body));
            }
        }
        try { return connection.getResponseCode(); }
        finally { connection.disconnect(); }
    }

    private static JsonNode getJson(int port, String path, String authorization) throws Exception {
        HttpURLConnection connection = open(port, path, authorization);
        connection.setReadTimeout(30000);
        try {
            assertEquals(200, connection.getResponseCode(), "GET " + path);
            return ServerRuntime.JSON.readTree(connection.getInputStream());
        } finally { connection.disconnect(); }
    }

    private static JsonNode awaitJobStatus(int port, String path, String authorization, String expected) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
        JsonNode job;
        do {
            job = getJson(port, path, authorization);
            if (expected.equals(job.path("status").asText())) return job;
            Thread.sleep(50);
        } while (System.nanoTime() < deadline);
        assertEquals(expected, job.path("status").asText(), "Job did not reach its expected terminal state.");
        return job;
    }

    private static JsonNode awaitTerminalJobStatus(int port,String path,String authorization) throws Exception {
        Set<String> terminal=Set.of("PASS","FAIL","ERROR","INVALID","CANCELLED","TIMEOUT","TIMED_OUT");
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
        JsonNode job;
        do {
            job=getJson(port,path,authorization);
            if(terminal.contains(job.path("status").asText()))return job;
            Thread.sleep(50);
        } while(System.nanoTime()<deadline);
        fail("Job did not reach a terminal state: "+job);
        return job;
    }

    private static String sseDataUntil(int port, String path, String authorization, String needle) throws Exception {
        HttpURLConnection connection = open(port, path, authorization);
        connection.setReadTimeout(5000);
        StringBuilder data = new StringBuilder();
        try {
            assertEquals(200, connection.getResponseCode(), "GET " + path);
            try (var reader = new java.io.BufferedReader(new java.io.InputStreamReader(connection.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.startsWith("data: ")) data.append(line.substring(6));
                    if (data.indexOf(needle) >= 0) return data.toString();
                }
            }
        } finally { connection.disconnect(); }
        return data.toString();
    }

    private static long firstSseEventId(int port, String path, String authorization) throws Exception {
        HttpURLConnection connection = open(port, path, authorization);
        connection.setReadTimeout(5000);
        try {
            assertEquals(200, connection.getResponseCode(), "GET " + path);
            assertTrue(connection.getHeaderField("Content-Type").startsWith("text/event-stream"));
            try (var reader = new java.io.BufferedReader(new java.io.InputStreamReader(connection.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.startsWith("id: ")) return Long.parseLong(line.substring(4));
                }
            }
        } finally { connection.disconnect(); }
        throw new AssertionError("The Server did not replay a retained SSE event.");
    }

    private static void assertLastEventIdResume(int port, String path, String authorization, long cursor) throws Exception {
        HttpURLConnection connection = open(port, path, authorization);
        connection.setReadTimeout(10000);
        connection.setRequestProperty("Last-Event-ID", Long.toString(cursor));
        try {
            assertEquals(200, connection.getResponseCode(), "The Tomcat event endpoint must accept Last-Event-ID.");
            long previous = cursor;
            boolean receivedNewEvent = false;
            boolean receivedCancellation = false;
            try (var reader = new java.io.BufferedReader(new java.io.InputStreamReader(connection.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.startsWith("id: ")) {
                        long eventId = Long.parseLong(line.substring(4));
                        assertTrue(eventId > previous, "A resumed stream must not replay events at or before Last-Event-ID.");
                        previous = eventId;
                        receivedNewEvent = true;
                    } else if (line.startsWith("data: ")) {
                        JsonNode data = ServerRuntime.JSON.readTree(line.substring(6));
                        if ("CANCELLED".equals(data.path("status").asText())) receivedCancellation = true;
                    }
                }
            }
            assertTrue(receivedNewEvent, "A resumed stream must deliver events newer than Last-Event-ID.");
            assertTrue(receivedCancellation, "The resumed Tomcat stream must include the terminal CANCELLED status.");
        } finally { connection.disconnect(); }
    }

    private Tomcat startScheduledWar(Path war, Path users) throws Exception {
        Tomcat tomcat = new Tomcat();
        tomcat.setBaseDir(temp.resolve("scheduled-tomcat-" + System.nanoTime()).toString());
        tomcat.setPort(0);
        tomcat.getConnector();
        MemoryRealm realm = new MemoryRealm();
        realm.setPathname(users.toString());
        tomcat.getEngine().setRealm(realm);
        ((StandardHost) tomcat.getHost()).setUnpackWARs(false);
        tomcat.addWebapp("/tools/att", war.toString());
        tomcat.start();
        return tomcat;
    }

    private static void assertJobDeepLink(int port, String authorization) throws Exception {
        for (int attempt = 0; attempt < 2; attempt++) {
            assertEquals(401, get(port, "/tools/att/ui/jobs/J10045", null),
                    "Deep links must use the same container authentication as the UI");
            HttpURLConnection route = open(port, "/tools/att/ui/jobs/J10045", authorization);
            route.setInstanceFollowRedirects(false);
            try {
                assertEquals(302, route.getResponseCode());
                assertEquals("/tools/att/ui/index.html#/jobs/J10045", route.getHeaderField("Location"));
            } finally {
                route.disconnect();
            }
            assertEquals(200, get(port, "/tools/att/ui/index.html", authorization),
                    "Reopening the canonical job route must load the UI shell");
        }
    }

    private static void assertJobDeepLink(int port, String authorization, String jobId) throws Exception {
        HttpURLConnection route = open(port, "/tools/att/ui/jobs/" + jobId, authorization);
        route.setInstanceFollowRedirects(false);
        try {
            assertEquals(302, route.getResponseCode());
            assertEquals("/tools/att/ui/index.html#/jobs/" + jobId, route.getHeaderField("Location"));
        } finally {
            route.disconnect();
        }
        assertEquals(200, get(port, "/tools/att/ui/index.html", authorization),
                "The job deep link must land in the UI below the non-root context path");
    }

    private static int get(int port, String path, String authorization) throws Exception {
        HttpURLConnection connection = open(port, path, authorization);
        try { return connection.getResponseCode(); }
        finally { connection.disconnect(); }
    }

    private static void assertContextRootRedirect(int port, String path, String expectedLocation) throws Exception {
        HttpURLConnection connection = open(port, path, null);
        connection.setInstanceFollowRedirects(false);
        try {
            assertEquals(302, connection.getResponseCode(), path);
            assertEquals(expectedLocation, connection.getHeaderField("Location"), path);
        } finally {
            connection.disconnect();
        }
    }

    private static String getText(int port, String path, String authorization) throws Exception {
        HttpURLConnection connection = open(port, path, authorization);
        try {
            assertEquals(200, connection.getResponseCode(), path);
            assertEquals("nosniff", connection.getHeaderField("X-Content-Type-Options"));
            assertNotNull(connection.getHeaderField("Content-Security-Policy"));
            return new String(connection.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } finally {
            connection.disconnect();
        }
    }

    private static String findAsset(String html, String attribute) {
        String selector = "src".equals(attribute) ? "script[src$=.js]" : "link[rel=stylesheet][href$=.css]";
        org.jsoup.nodes.Element asset = org.jsoup.Jsoup.parse(html).selectFirst(selector);
        assertNotNull(asset, "The active Vite index must reference a generated " + attribute + " asset.");
        return asset.attr(attribute);
    }

    private static void assertLiveConfigAppearsAcrossUnpublishedHelperMirrorEdits(
            int port, String api, String auth, Path packageRoot, Path localHome, String baselineRevision,
            String approvedConfig, JsonNode approvedEffective, String packageRevisionState,
            String globalConfigRevisionState) throws Exception {
        String variable = "ATT_244_WAR_ABSENT_71F29BE6";
        assertNull(System.getenv(variable), "The fixture Environment variable must be absent from the process.");
        Files.writeString(localHome.resolve("config/db-discovery.yaml"),
                "schemaVersion: att-dbhelper/v2.6\nid: orders\nname: Orders\ndescription: Discovery fixture\n"
                        + "connection: {url: 'jdbc:unused', password: '${ENV:" + variable + "}'}\n");
        Files.writeString(localHome.resolve("config/db-invalid.yaml"), "[invalid: PRIVATE_HELPER_SOURCE_CANARY\n");
        Files.writeString(localHome.resolve("config/config.yaml"),
                "\ndbhelpers: [config/db-discovery.yaml, config/db-absent.yaml, config/db-invalid.yaml]\n",
                java.nio.file.StandardOpenOption.APPEND);
        Path target = Files.createDirectories(packageRoot.resolve("templates/DEGRADED"));
        Files.writeString(target.resolve("template.yaml"),
                "schemaVersion: att-template/v3.6\nname: DEGRADED\ndescription: Browse without credentials\nactions:\n"
                        + "  query:\n    type: tool\n    call: \"#{db.orders.query(sql='select 1')}\"\n");

        String resourceRoute = api + "/packages/payments/resources?type=template&query=DEGRADED";
        JsonNode resources = null;
        String refreshedRevision = null;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        do {
            HttpURLConnection response = open(port, resourceRoute, auth);
            try {
                assertEquals(200, response.getResponseCode(), resourceRoute);
                refreshedRevision = response.getHeaderField("X-ATT-Inspection-Revision");
                try (var input = response.getInputStream()) {
                    resources = ServerRuntime.JSON.readTree(input.readAllBytes());
                }
            } finally {
                response.disconnect();
            }
            if (!resources.path("items").isEmpty()) break;
            Thread.sleep(50);
        } while (System.nanoTime() < deadline);

        assertEquals(1, resources.path("items").size(), resources.toString());
        JsonNode item = resources.path("items").get(0);
        assertEquals("available", item.path("metadataState").asText(), item.toString());
        assertEquals("dependency-unresolved", item.path("executionReadiness").path("state").asText(), item.toString());
        assertTrue(resources.path("diagnostics").toString().contains("ATT-RESOURCE-HELPER-UNAVAILABLE"), resources.toString());
        assertTrue(resources.path("diagnostics").toString().contains("ATT-RESOURCE-HELPER-INVALID"), resources.toString());
        assertTrue(resources.toString().contains("ATT-RESOURCE-ENV-REQUIRED"), resources.toString());
        assertNotEquals(baselineRevision, refreshedRevision,
                "The Package resource catalog must refresh after the Package template is created.");
        assertFalse(resources.toString().contains("PRIVATE_HELPER_SOURCE_CANARY"));
        assertTrue(resources.toString().contains(variable),
                "The live diagnostic may identify the missing Environment variable without exposing its value");
        assertFalse(resources.toString().contains(localHome.toString()));
        assertFalse(resources.toString().contains(packageRoot.toString()));
        assertEquals(401, get(port, resourceRoute, null), "The refreshed Resource Catalog remains authenticated.");
        assertEquals(packageRevisionState, sourceRevisionState(packageRoot),
                "A live Package resource inspection must not persist the Package mirror edit");
        assertEquals(globalConfigRevisionState, sourceRevisionState(localHome),
                "A live Package resource inspection must not persist the Global Config mirror edit");

        JsonNode currentSource = getJson(port, api + "/configuration/source?path=config/config.yaml", auth);
        assertTrue(currentSource.path("available").asBoolean(), currentSource.toString());
        assertNotEquals(approvedConfig, currentSource.path("text").asText(),
                "The configured Global Config source view must read current mirror content");
        assertTrue(currentSource.path("text").asText().contains("config/db-discovery.yaml"), currentSource.toString());
        assertTrue(currentSource.path("text").asText().contains("config/db-absent.yaml"), currentSource.toString());
        assertFalse(currentSource.toString().contains("PRIVATE_HELPER_SOURCE_CANARY"));
        assertFalse(currentSource.toString().contains(localHome.toString()));
        assertEquals(packageRevisionState, sourceRevisionState(packageRoot),
                "A live Global Config source read must not persist a Package revision");
        assertEquals(globalConfigRevisionState, sourceRevisionState(localHome),
                "A live Global Config source read must not persist the Global Config mirror edit");

        String effectiveRoute = api + "/packages/payments/configuration/effective?environment=SIT&section=dbhelpers&limit=50";
        JsonNode effective = getJson(port, effectiveRoute, auth);
        JsonNode approvedEffectiveWithoutRequestId = approvedEffective.deepCopy();
        ((ObjectNode) approvedEffectiveWithoutRequestId).remove("requestId");
        JsonNode effectiveWithoutRequestId = effective.deepCopy();
        ((ObjectNode) effectiveWithoutRequestId).remove("requestId");
        assertNotEquals(approvedEffectiveWithoutRequestId, effectiveWithoutRequestId,
                "Package effective Config must reflect the current configured Global Config source");
        assertTrue(effective.toString().contains(variable), effective.toString());
        assertTrue(effective.toString().contains("ATT-RESOURCE-HELPER-UNAVAILABLE"), effective.toString());
        assertTrue(effective.toString().contains("ATT-RESOURCE-HELPER-INVALID"), effective.toString());
        assertFalse(effective.toString().contains("PRIVATE_HELPER_SOURCE_CANARY"));
        assertFalse(effective.toString().contains(localHome.toString()));
        assertFalse(effective.toString().contains(packageRoot.toString()));
        assertEquals(401, get(port, effectiveRoute, null), "The effective Configuration API remains authenticated.");
        assertEquals(packageRevisionState, sourceRevisionState(packageRoot),
                "A live effective Config read must not persist a Package revision");
        assertEquals(globalConfigRevisionState, sourceRevisionState(localHome),
                "A live effective Config read must not persist a Global Config revision");
    }

    private static Path sourceRevisionStore(Path sourceRoot) throws Exception {
        Path canonical = sourceRoot.toRealPath();
        String prefix = "." + canonical.getFileName() + ".att-source-revisions-";
        List<Path> stores;
        try (var entries = Files.list(canonical.getParent())) {
            stores = entries.filter(path -> path.getFileName().toString().startsWith(prefix)).toList();
        }
        assertEquals(1, stores.size(), "Expected one SourceRevisionStore for " + canonical.getFileName());
        return stores.get(0);
    }

    private static String sourceRevisionPointer(Path sourceRoot) throws Exception {
        return Files.readString(sourceRevisionStore(sourceRoot).resolve("active"));
    }

    private static String sourceRevisionState(Path sourceRoot) throws Exception {
        Path store = sourceRevisionStore(sourceRoot);
        List<String> revisionIds;
        try (var revisions = Files.list(store.resolve("revisions"))) {
            revisionIds = revisions.map(path -> path.getFileName().toString()).sorted().toList();
        }
        return Files.readString(store.resolve("active")) + "\n" + String.join("\n", revisionIds);
    }

    private static void assertSharedConfiguration(int port,String api,String ordinary) throws Exception {
        assertEquals(401,get(port,api+"/configuration/declared",null));
        JsonNode globalDeclared=getJson(port,api+"/configuration/declared",ordinary);
        assertEquals("declared",globalDeclared.path("state").asText());
        assertEquals("ready",getJson(port,api+"/configuration/files?limit=100",ordinary).path("state").asText());
        JsonNode globalSource=getJson(port,api+"/configuration/source?path=config/config.yaml",ordinary);
        assertEquals(getJson(port,api+"/packages/payments/configuration/source?path=config/config.yaml",ordinary).path("text"),globalSource.path("text"));
        assertTrue(globalSource.path("available").asBoolean());
        assertFalse(globalSource.toString().contains("helper-secret"));
        assertNotEquals("invalid",getJson(port,api+"/configuration/effective?environment=SIT",ordinary).path("state").asText());
        assertEquals("ready",getJson(port,api+"/configuration/compare?left=SIT&right=UAT&section=dbhelpers",ordinary).path("state").asText());
        assertEquals(403,get(port,api+"/configuration/effective?includeAllFields=true",ordinary));
        assertEquals(404,get(port,api+"/configuration/testdata/generatedAccounts/records",ordinary));
        JsonNode origin=getJson(port,api+"/configuration/source?path=config/source-references.yaml",ordinary);
        JsonNode reference=null;
        for(JsonNode item:origin.path("fileReferences"))
            if("config/tools/att-helper.sh".equals(item.path("logicalPath").asText()))reference=item;
        assertNotNull(reference,origin.toString());
        String linked="/configuration/source?path=config/tools/att-helper.sh&origin=config/source-references.yaml&referenceId="+reference.path("referenceId").asText();
        assertTrue(getJson(port,api+linked,ordinary).path("available").asBoolean());
        assertEquals(404,get(port,api+"/packages/payments"+linked,ordinary),"Shared references cannot cross into Package-scoped routes");
        assertEquals(404,get(port,api+"/configuration/source?path=packages/default/private.yaml",ordinary));
        assertEquals(404,get(port,api+"/configuration/source?path=config/../packages/default/private.yaml",ordinary));

    }

    private static int postJson(int port, String path, String authorization, String origin, String body) throws Exception {
        return stateChange(port, path, authorization, origin, "POST", body);
    }

    private static int delete(int port, String path, String authorization, String origin) throws Exception {
        return stateChange(port, path, authorization, origin, "DELETE", null);
    }

    private static int stateChange(int port, String path, String authorization, String origin, String method, String body) throws Exception {
        byte[] payload = body == null ? new byte[0] : body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        try (java.net.Socket socket = new java.net.Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5000);
            StringBuilder request = new StringBuilder(method).append(' ').append(path)
                    .append(" HTTP/1.1\r\nHost: 127.0.0.1:").append(port).append("\r\nConnection: close\r\n");
            if (authorization != null) request.append("Authorization: ").append(authorization).append("\r\n");
            if (origin != null) request.append("Origin: ").append(origin).append("\r\n");
            if (body != null) request.append("Content-Type: application/json\r\nContent-Length: ").append(payload.length).append("\r\n");
            request.append("\r\n");
            var output = socket.getOutputStream();
            output.write(request.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            output.write(payload);
            output.flush();
            String status = new java.io.BufferedReader(new java.io.InputStreamReader(socket.getInputStream(), java.nio.charset.StandardCharsets.UTF_8)).readLine();
            if (status == null) throw new java.io.IOException("Tomcat closed the state-change response without a status line");
            return Integer.parseInt(status.split(" ")[1]);
        }
    }

    private static HttpURLConnection open(int port, String path, String authorization) throws Exception {
        return open(port, path, authorization, 3_000);
    }

    private static HttpURLConnection open(int port, String path, String authorization, int readTimeoutMillis) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
        connection.setConnectTimeout(3000);
        connection.setReadTimeout(readTimeoutMillis);
        if (authorization != null) connection.setRequestProperty("Authorization", authorization);
        return connection;
    }

    private static String yaml(Path path) {
        return "'" + path.toAbsolutePath().toString().replace("'", "''") + "'";
    }

    private static String lifecycleToolCommand(int durationSeconds) throws Exception {
        String javaName=System.getProperty("os.name","").toLowerCase(java.util.Locale.ROOT).contains("win")
                ?"java.exe":"java";
        Path javaExecutable=Path.of(System.getProperty("java.home"),"bin",javaName).toRealPath();
        Path testClasses=Path.of(WorkerLifecycleToolFixture.class.getProtectionDomain().getCodeSource()
                .getLocation().toURI()).toRealPath();
        return "["+yaml(javaExecutable)+", '-cp', "+yaml(testClasses)+", '"
                +WorkerLifecycleToolFixture.class.getName()+"', '"+durationSeconds+"']";
    }
}
