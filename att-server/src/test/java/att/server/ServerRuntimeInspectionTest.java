package att.server;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

/** Bounded inspector-worker cases. A separate class so Surefire can run them on their own JVM. */
class ServerRuntimeInspectionTest {
    @TempDir Path temp;

    @Test void listsPackageResourcesThroughTheBoundedInspectorWorkerAndSignsPaginationCursors() throws Exception {
        Path allowed=Files.createDirectories(temp.resolve("inspection-packages"));
        Path packageRoot=Files.createDirectories(allowed.resolve("p"));
        Files.createDirectories(packageRoot.resolve("testcase"));
        writeMinimalTemplate(packageRoot,"alpha","Alpha");
        writeMinimalTemplate(packageRoot,"beta","Beta");
        Files.writeString(packageRoot.resolve("package.yaml"),
                "schemaVersion: att-package/v1\nmetadata:\n  name: Pagination fixture\n");
        Path javaBin=Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name","").toLowerCase().contains("win")?"java.exe":"java");
        Path configFile=temp.resolve("inspection-runtime-server.yaml");
        Files.writeString(configFile,"server:\n  dataDir: "+ServerRuntimeTestSupport.yaml(temp.resolve("inspection-runtime-data"))+"\n  javaExecutable: "+ServerRuntimeTestSupport.yaml(javaBin)+"\n  inspection:\n    maxConcurrent: 1\n    queuedLimit: 2\n    timeoutMs: 30000\n    heapMaxMb: 256\nworkers: {}\npackages:\n  allowedRoots:\n    - "+ServerRuntimeTestSupport.yaml(allowed)+"\n  entries:\n    p: "+ServerRuntimeTestSupport.yaml(packageRoot)+"\n");
        ServerConfig config=ServerConfig.load(configFile);Path libs=Files.createDirectory(temp.resolve("inspection-WEB-INF-lib"));
        ServerRuntimeTestSupport.addModuleJar(libs,"att-worker",Path.of("att-worker/target/classes"));ServerRuntimeTestSupport.addModuleJar(libs,"att-engine",Path.of("att-engine/target/classes"));
        ServerRuntimeTestSupport.addModuleJar(libs,"att-server-api",Path.of("att-server-api/target/classes"));ServerRuntimeTestSupport.addModuleJar(libs,"att-security",Path.of("att-security/target/classes"));
        String classpath=System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"));
        for(String element:classpath.split(java.util.regex.Pattern.quote(System.getProperty("path.separator")))) {
            Path candidate=Path.of(element);if(Files.isRegularFile(candidate)&&candidate.toString().endsWith(".jar")&&!candidate.getFileName().toString().startsWith("att-worker-")&&!candidate.getFileName().toString().startsWith("att-engine-")) {
                Path target=libs.resolve(candidate.getFileName());try{Files.createSymbolicLink(target,candidate);}catch(Exception unsupported){Files.copy(candidate,target);}
            }
        }
        AtomicInteger inspectorStarts=new AtomicInteger();
        ServerRuntime runtime=new ServerRuntime(config,libs.toString(),builder->{
            inspectorStarts.incrementAndGet();
            builder.environment().put("ORDERS_DB_USERNAME","inspection-test");builder.environment().put("ORDERS_DB_PASSWORD","inspection-test");
            builder.environment().put("PAYMENT_MQ_USERNAME","inspection-test");builder.environment().put("PAYMENT_MQ_PASSWORD","inspection-test");
            return builder.start();
        });
        try {
            Map<String,Object> first=runtime.inspectResource("p","list","template",null,null,1,null,"name","asc",null,"alice");
            @SuppressWarnings("unchecked") List<Map<String,Object>> firstItems=(List<Map<String,Object>>)first.get("items");
            assertEquals(1,firstItems.size());assertNotNull(first.get("nextCursor"));
            Map<String,Object> second=runtime.inspectResource("p","list","template",null,null,1,String.valueOf(first.get("nextCursor")),"name","asc",null,"alice");
            @SuppressWarnings("unchecked") List<Map<String,Object>> secondItems=(List<Map<String,Object>>)second.get("items");
            assertEquals(1,secondItems.size());assertNotEquals(firstItems.get(0).get("resourceId"),secondItems.get(0).get("resourceId"));
            String resourceId=String.valueOf(firstItems.get(0).get("resourceId"));
            runtime.inspectResource("p","detail","template",resourceId,null,1,null,"alice");
            runtime.inspectResource("p","source","template",resourceId,null,1,null,"alice");
            assertThrows(IllegalArgumentException.class,()->runtime.inspectResource("p","list","template",null,null,1,String.valueOf(first.get("nextCursor"))+"x","alice"));
            assertThrows(IllegalArgumentException.class,()->runtime.inspectResource("p","list","template",null,null,1,String.valueOf(first.get("nextCursor")),"bob"));
            assertThrows(IllegalArgumentException.class,()->runtime.inspectResource("p","list","template",null,null,1,String.valueOf(first.get("nextCursor")),"name","desc",null,"alice"));
            Map<String,Object> refreshed=runtime.inspectResource("p","list","template",null,null,1,null,"name","asc",null,true,"alice");
            assertNotNull(refreshed.get("items"),"an explicit scoped refresh should return a fresh bounded page");
            assertThrows(IllegalArgumentException.class,()->runtime.inspectResource("p","list","template",null,null,1,
                    String.valueOf(first.get("nextCursor")),"name","asc",null,true,"alice"),
                    "refresh must start from page one and cannot reuse a pre-refresh cursor");
            assertEquals(1,inspectorStarts.get(),"pagination, detail, and source requests should reuse the bounded inspection Worker process");
        } finally {runtime.close();}
    }

    @Test void pagesTestdataRecordsThroughTheBoundedInspectorWorker() throws Exception {
        Path allowed=Files.createDirectories(temp.resolve("testdata-inspection-packages"));
        Path packageRoot=Files.createDirectories(allowed.resolve("p"));
        Path descriptor=Files.createDirectories(packageRoot.resolve("testdata")).resolve("accounts.yaml");
        Files.writeString(descriptor,"schemaVersion: att-testdata/v1.0\nid: accounts\nselection: {strategy: sequential}\nrecords:\n"
                +"  - {accountId: A-1001, status: ACTIVE}\n  - {accountId: A-1002, status: CLOSED}\n");
        Path runtimeConfig=Files.createDirectories(temp.resolve("testdata-inspection-runtime/config")).resolve("config.yaml");
        Files.createDirectories(packageRoot.resolve("templates"));
        Files.createDirectories(packageRoot.resolve("testcase"));
        Files.writeString(packageRoot.resolve("package.yaml"),"schemaVersion: att-package/v1\ntestdata: {descriptors: [testdata/accounts.yaml]}\n");
        Files.writeString(runtimeConfig,"schemaVersion: att-config/v2.12\nenvironment: SIT\n"
                +"environments:\n  SIT: {}\n"
                +"testcase: {root: testcase}\ntemplates: {root: templates}\n");
        Path javaBin=Path.of(System.getProperty("java.home"),"bin",
                System.getProperty("os.name","").toLowerCase().contains("win")?"java.exe":"java");
        Path configFile=temp.resolve("testdata-inspection-server.yaml");
        Files.writeString(configFile,"server:\n  runtimeConfigPath: "+ServerRuntimeTestSupport.yaml(runtimeConfig)
                +"\n  dataDir: "+ServerRuntimeTestSupport.yaml(temp.resolve("testdata-inspection-data"))
                +"\n  javaExecutable: "+ServerRuntimeTestSupport.yaml(javaBin)
                +"\n  inspection:\n    maxConcurrent: 1\n    queuedLimit: 2\n    timeoutMs: 30000\n    heapMaxMb: 256\nworkers: {}\npackages:\n  allowedRoots:\n    - "+ServerRuntimeTestSupport.yaml(allowed)
                +"\n  entries:\n    p: "+ServerRuntimeTestSupport.yaml(packageRoot)+"\n");
        Path libs=Files.createDirectory(temp.resolve("testdata-inspection-WEB-INF-lib"));
        ServerRuntimeTestSupport.addModuleJar(libs,"att-worker",Path.of("att-worker/target/classes"));
        ServerRuntimeTestSupport.addModuleJar(libs,"att-engine",Path.of("att-engine/target/classes"));
        ServerRuntimeTestSupport.addModuleJar(libs,"att-server-api",Path.of("att-server-api/target/classes"));
        ServerRuntimeTestSupport.addModuleJar(libs,"att-security",Path.of("att-security/target/classes"));
        ServerRuntimeTestSupport.addWorkerClasspathJars(libs);
        AtomicInteger inspectorStarts=new AtomicInteger();
        ServerRuntime runtime=new ServerRuntime(ServerConfig.load(configFile),libs.toString(),builder->{
            inspectorStarts.incrementAndGet();return builder.start();
        });
        try {
            Map<String,Object> first=runtime.inspectTestdataRecords("p","accounts","SIT",0,1,false,"alice");
            assertEquals(2,((Number)first.get("total")).intValue());assertEquals(1,first.get("nextOffset"));
            @SuppressWarnings("unchecked") List<Map<String,Object>> firstRecords=(List<Map<String,Object>>)first.get("records");
            @SuppressWarnings("unchecked") Map<String,Object> firstValue=(Map<String,Object>)firstRecords.get(0).get("value");
            assertEquals("A-1001",firstValue.get("accountId"));
            Map<String,Object> second=runtime.inspectTestdataRecords("p","accounts","SIT",1,1,false,"alice");
            @SuppressWarnings("unchecked") List<Map<String,Object>> secondRecords=(List<Map<String,Object>>)second.get("records");
            @SuppressWarnings("unchecked") Map<String,Object> secondValue=(Map<String,Object>)secondRecords.get(0).get("value");
            assertEquals("A-1002",secondValue.get("accountId"));
            assertEquals(1,inspectorStarts.get(),"Testdata pages should reuse the bounded inspection Worker process");
            assertFalse(first.toString().contains(packageRoot.toString()));
        } finally {runtime.close();}
    }

    @Test void returnsDeclaredEffectiveAndComparisonConfigurationThroughTheBoundedInspectorWorker() throws Exception {
        Path packageRoot=Path.of("").toRealPath().resolve("packages/default");
        Path javaBin=Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name"," ").toLowerCase().contains("win")?"java.exe":"java");
        Path configFile=temp.resolve("configuration-inspection-server.yaml");
        Path sourceConfig=Path.of("config").toRealPath();
        Path isolatedRuntime=Files.createDirectories(temp.resolve("configuration-inspection-runtime"));
        Path isolatedConfig=isolatedRuntime.resolve("config");
        try(var paths=Files.walk(sourceConfig)) {
            for(Path source:(Iterable<Path>)paths::iterator) {
                Path destination=isolatedConfig.resolve(sourceConfig.relativize(source));
                if(Files.isDirectory(source))Files.createDirectories(destination);
                else {Files.createDirectories(destination.getParent());Files.copy(source,destination);}
            }
        }
        Path sharedRuntimeConfig=isolatedConfig.resolve("config.yaml");
        Files.writeString(configFile,"server:\n  runtimeConfigPath: "+ServerRuntimeTestSupport.yaml(sharedRuntimeConfig)+"\n  dataDir: "+ServerRuntimeTestSupport.yaml(temp.resolve("configuration-inspection-data"))+"\n  javaExecutable: "+ServerRuntimeTestSupport.yaml(javaBin)+"\n  inspection:\n    maxConcurrent: 1\n    queuedLimit: 2\n    timeoutMs: 30000\n    heapMaxMb: 256\nworkers: {}\npackages:\n  allowedRoots:\n    - "+ServerRuntimeTestSupport.yaml(packageRoot)+"\n  entries:\n    p: "+ServerRuntimeTestSupport.yaml(packageRoot)+"\n");
        ServerConfig config=ServerConfig.load(configFile);Path libs=Files.createDirectory(temp.resolve("configuration-inspection-WEB-INF-lib"));
        ServerRuntimeTestSupport.addModuleJar(libs,"att-worker",Path.of("att-worker/target/classes"));ServerRuntimeTestSupport.addModuleJar(libs,"att-engine",Path.of("att-engine/target/classes"));
        ServerRuntimeTestSupport.addModuleJar(libs,"att-server-api",Path.of("att-server-api/target/classes"));ServerRuntimeTestSupport.addModuleJar(libs,"att-security",Path.of("att-security/target/classes"));
        String classpath=System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"));
        for(String element:classpath.split(java.util.regex.Pattern.quote(System.getProperty("path.separator")))) {
            Path candidate=Path.of(element);if(Files.isRegularFile(candidate)&&candidate.toString().endsWith(".jar")&&!candidate.getFileName().toString().startsWith("att-worker-")&&!candidate.getFileName().toString().startsWith("att-engine-")) {
                Path target=libs.resolve(candidate.getFileName());try{Files.createSymbolicLink(target,candidate);}catch(Exception unsupported){Files.copy(candidate,target);}
            }
        }
        ServerRuntime runtime=new ServerRuntime(config,libs.toString(),builder->{
            builder.environment().put("ORDERS_DB_USERNAME","inspection-test-user");builder.environment().put("ORDERS_DB_PASSWORD","inspection-test-password");
            builder.environment().put("PAYMENT_MQ_USERNAME","inspection-test-user");builder.environment().put("PAYMENT_MQ_PASSWORD","inspection-test-password");
            return builder.start();
        });
        try {
            Map<String,Object> sharedDeclared=runtime.inspectConfiguration("","declared",null,null,"alice");
            assertEquals("declared",sharedDeclared.get("state"));
            assertEquals(runtime.inspectConfiguration("p","declared",null,null,"alice"),sharedDeclared);
            Map<String,Object> sharedSit=runtime.inspectConfiguration("","effective","SIT",null,"alice");
            assertNotEquals("invalid",sharedSit.get("state"));
            assertFalse(sharedSit.toString().contains("Testdata descriptors"));
            Map<String,Object> sharedCompare=runtime.inspectConfiguration("","compare","SIT","UAT","dbhelpers",0,50,"alice");
            assertEquals("degraded",sharedCompare.get("state"));
            assertThrows(ServerRuntime.NotFoundException.class,()->runtime.inspectConfiguration("","testdata-records","SIT",null,"accounts",0,50,"alice"));
            Map<String,Object> declared=runtime.inspectConfiguration("p","declared",null,null,"alice");
            assertEquals("declared",declared.get("state"));
            assertTrue(declared.toString().contains("SIT"));assertTrue(declared.toString().contains("UAT"));
            Map<String,Object> effective=runtime.inspectConfiguration("p","effective","SIT",null,"alice");
            assertEquals("degraded",effective.get("state"),effective.toString());assertEquals("SIT",effective.get("environment"));
            assertEquals("not-validated",effective.get("executionReadiness"));
            assertTrue(effective.toString().contains("ORDERS_DB_PASSWORD"));
            assertTrue(effective.toString().contains("config/dbhelpers/sit/orders.yaml"),effective.toString());
            Map<String,Object> defaultEffective=runtime.inspectConfiguration("p","effective",null,null,"globals",0,50,"alice");
            assertEquals("degraded",defaultEffective.get("state"),defaultEffective.toString());assertEquals("SIT",defaultEffective.get("environment"));
            Map<String,Object> comparison=runtime.inspectConfiguration("p","compare","SIT","UAT","dbhelpers",0,50,"alice");
            assertEquals("degraded",comparison.get("state"));
            assertEquals("not-validated",comparison.get("executionReadiness"));
            @SuppressWarnings("unchecked") List<Map<String,Object>> fields=(List<Map<String,Object>>)comparison.get("fields");
            Map<String,Object> visibleUrl=fields.stream().filter(item->"dbhelpers.orders.url".equals(item.get("path"))).findFirst().orElseThrow(AssertionError::new);
            assertEquals("changed",visibleUrl.get("change"));
            Map<String,Object> comparisonPage=runtime.inspectConfiguration("p","compare","SIT","UAT","dbhelpers",0,1,"alice");
            @SuppressWarnings("unchecked") List<Map<String,Object>> firstComparisonPage=(List<Map<String,Object>>)comparisonPage.get("fields");
            assertEquals(1,firstComparisonPage.size());assertTrue(((Number)comparisonPage.get("total")).intValue()>1);
            String publicData=declared+" "+effective+" "+comparison;
            assertTrue(publicData.contains("jdbc:postgresql://sit-db.example.internal:5432/orders"));
            assertTrue(publicData.contains("jdbc:postgresql://uat-db.example.internal:5432/orders"));
            assertFalse(publicData.contains("inspection-test-password"));assertFalse(publicData.contains("inspection-test-user"));
            assertFalse(publicData.contains(packageRoot.toString()));
            assertFalse(publicData.contains(sharedRuntimeConfig.toString()));
        } finally {runtime.close();}
    }

    @Test void validatesDebugDraftsWithoutDisclosingDefaultsAndRejectsStalePrincipalBoundSubmissions() throws Exception {
        Path allowed=Files.createDirectory(temp.resolve("debug-draft-packages"));Path packageRoot=Files.createDirectory(allowed.resolve("p"));
        Path templates=Files.createDirectories(packageRoot.resolve("templates/FORM"));Files.createDirectories(packageRoot.resolve("testcase"));
        Path runtimeConfig=temp.resolve("debug-draft-runtime/config/config.yaml");Files.createDirectories(runtimeConfig.getParent());
        Files.writeString(runtimeConfig,"schemaVersion: att-config/v2.12\nenvironment: SIT\n"
                +"environments:\n  SIT: {}\ntestcase:\n  root: testcase\ntemplates:\n  root: templates\n");
        Files.writeString(templates.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: FORM\ndescription: debug form test\nactions:\n"
                +"  log:\n    type: log\n    message: '${EXEC.INPUT.value}'\n");
        Path debugSidecar=templates.resolve("debug.yaml");Files.writeString(debugSidecar,"schemaVersion: att-debug/v1.2\ninputs:\n"
                +"  value: safe\n  payload:\n    account: 'customer account 123456789'\n    message: 'temporary credential violet-123'\n");
        byte[] originalSidecar=Files.readAllBytes(debugSidecar);
        Path javaBin=Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name","").toLowerCase().contains("win")?"java.exe":"java");
        Path configFile=temp.resolve("debug-draft-server.yaml");Files.writeString(configFile,"server:\n  runtimeConfigPath: "+ServerRuntimeTestSupport.yaml(runtimeConfig)+"\n  dataDir: "+ServerRuntimeTestSupport.yaml(temp.resolve("debug-draft-data"))+"\n  javaExecutable: "+ServerRuntimeTestSupport.yaml(javaBin)
                +"\n  inspection:\n    maxConcurrent: 1\n    queuedLimit: 2\n    timeoutMs: 30000\n    heapMaxMb: 256\nworkers:\n  maxConcurrent: 1\n  queuedLimit: 2\npackages:\n  allowedRoots:\n    - "+ServerRuntimeTestSupport.yaml(allowed)+"\n  entries:\n    p: "+ServerRuntimeTestSupport.yaml(packageRoot)+"\n");
        Path libs=Files.createDirectory(temp.resolve("debug-draft-WEB-INF-lib"));
        ServerRuntimeTestSupport.addModuleJar(libs,"att-worker",Path.of("att-worker/target/classes"));ServerRuntimeTestSupport.addModuleJar(libs,"att-engine",Path.of("att-engine/target/classes"));
        ServerRuntimeTestSupport.addModuleJar(libs,"att-server-api",Path.of("att-server-api/target/classes"));ServerRuntimeTestSupport.addModuleJar(libs,"att-security",Path.of("att-security/target/classes"));
        ServerRuntimeTestSupport.addWorkerClasspathJars(libs);
        String classpath=System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"));
        for(String element:classpath.split(java.util.regex.Pattern.quote(System.getProperty("path.separator")))) {
            Path candidate=Path.of(element);if(Files.isRegularFile(candidate)&&candidate.toString().endsWith(".jar")
                    &&!candidate.getFileName().toString().startsWith("att-worker-")&&!candidate.getFileName().toString().startsWith("att-engine-")) {
                Path target=libs.resolve(candidate.getFileName());if(!Files.exists(target))try{Files.createSymbolicLink(target,candidate);}catch(Exception unsupported){Files.copy(candidate,target);}
            }
        }
        ServerRuntime runtime=new ServerRuntime(ServerConfig.load(configFile),libs.toString());
        try {
            Map<String,Object> liveEffective=runtime.inspectPackageConfiguration("p","effective","SIT","alice");
            assertEquals(WorkerRuntimeClasspath.schemaRegistryDigestIfPresent(libs),liveEffective.get("schemaRegistryDigest"),
                    "The trusted runtime Schema Registry identity must match the live Worker resolution");
            Map<String,Object> page=runtime.inspectResource("p","list","template",null,null,10,null,"alice");
            @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)page.get("items");
            String resourceId=String.valueOf(items.get(0).get("resourceId"));
            Map<String,Object> form=runtime.inspectDebugForm("p","template",resourceId,null,"alice");
            assertFalse(form.toString().contains("123456789"));assertFalse(form.toString().contains("violet-123"));
            assertFalse(form.containsKey("normalizedInput"));
            com.fasterxml.jackson.databind.node.ObjectNode body=ServerRuntime.JSON.createObjectNode();body.put("packageId","p");
            body.set("target",ServerRuntime.JSON.valueToTree(Map.of("type","template","id","FORM")));
            body.set("input",ServerRuntime.JSON.valueToTree(form.get("input")));
            Map<String,Object> draft=runtime.createDebugDraft(body,"alice");String draftId=String.valueOf(draft.get("draftId"));
            assertFalse(draft.toString().contains("123456789"));assertFalse(draft.toString().contains("violet-123"));
            assertEquals(Boolean.TRUE,draft.get("redacted"),"The fixture must exercise the redacted-draft response path");
            @SuppressWarnings("unchecked") Map<String,Object> approval=(Map<String,Object>)draft.get("liveSourceApproval");
            assertNotNull(approval);assertEquals("att-live-source-approval/v1",approval.get("schemaVersion"));
            assertEquals("validated",approval.get("status"),approval.toString());assertEquals(Boolean.FALSE,approval.get("dispatchable"));
            @SuppressWarnings("unchecked") Map<String,Object> identity=(Map<String,Object>)approval.get("identity");
            assertNotNull(identity,approval.toString());
            assertTrue(String.valueOf(identity.get("sourceDigest")).matches("[a-f0-9]{64}"));
            assertFalse(identity.containsKey("definitionDigest"),"Sensitive normalized input must not expose an offline guessing digest");
            assertFalse(identity.containsKey("executionFingerprint"),"Sensitive execution identity must not expose a definition-derived fingerprint");
            assertFalse(approval.toString().contains(packageRoot.toString()),"The handoff does not expose trusted absolute roots");
            assertFalse(approval.containsKey("draftId"));assertFalse(approval.containsKey("jobId"));
            assertTrue(runtime.store.jobIds(10).isEmpty(),"Approval validation does not create a Job");
            assertTrue(runtime.store.schedules().isEmpty(),"Approval validation does not create a schedule");
            com.fasterxml.jackson.databind.node.ObjectNode approvalOnly=ServerRuntime.JSON.createObjectNode();
            approvalOnly.put("packageId","p");approvalOnly.set("liveSourceApproval",ServerRuntime.JSON.valueToTree(approval));
            assertThrows(IllegalArgumentException.class,()->runtime.submitDebugDraft(approvalOnly,"alice"),
                    "Legacy Debug admission must reject the non-dispatchable approval object");
            assertTrue(runtime.store.jobIds(10).isEmpty());assertTrue(runtime.store.schedules().isEmpty());
            assertThrows(ServerRuntime.NotFoundException.class,()->runtime.getDebugDraft(draftId,"bob"));
            assertArrayEquals(originalSidecar,Files.readAllBytes(debugSidecar),"Draft creation must not modify the package sidecar");

            Files.writeString(debugSidecar,"schemaVersion: att-debug/v1.2\ninputs:\n  value: changed\n");
            assertThrows(ServerRuntime.StaleDraftException.class,()->runtime.submitDebugDraft(
                    ServerRuntime.JSON.readTree("{\"packageId\":\"p\",\"draftId\":\""+draftId+"\"}"),"alice"));
            assertThrows(ServerRuntime.NotFoundException.class,()->runtime.getDebugDraft(draftId,"alice"));
            assertTrue(Files.exists(debugSidecar));
        } finally {runtime.close();}
    }

    @Test void reportsExecutableFailureFromTheInspectionWorkerWithSafeApiDetailsAndCorrelatedProtectedLog() throws Exception {
        Path allowed=Files.createDirectories(temp.resolve("tool-validation-packages"));
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.getFileStore(allowed).supportsFileAttributeView("posix"),
                "This regression requires POSIX execute permissions");
        Path executableRoot=createExecutableToolPackage(allowed,"executable",true,true);
        Path nonExecutableRoot=createExecutableToolPackage(allowed,"non-executable-member",false,true);
        Path nonExecutableDispatcherRoot=createExecutableToolPackage(allowed,"non-executable-dispatcher",true,false);
        Path ungroupedRoot=createUngroupedExecutableToolPackage(allowed,"ungrouped",false);
        Path executable=executableRoot.resolve("tools/exehelper.sh");
        Path nonExecutable=nonExecutableRoot.resolve("tools/exehelper.sh");
        Path nonExecutableDispatcher=nonExecutableDispatcherRoot.resolve("tools/dispatcher.sh");
        Path ungroupedScript=ungroupedRoot.resolve("tools/loghelper.sh");
        Path decoy=Files.createDirectories(temp.resolve("other-package/tools")).resolve("exehelper.sh");
        Files.writeString(decoy,"#!/bin/sh\nexit 0\n");
        java.util.Set<java.nio.file.attribute.PosixFilePermission> executablePermissions=
                java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x");
        java.util.Set<java.nio.file.attribute.PosixFilePermission> nonExecutablePermissions=
                java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--");
        Files.setPosixFilePermissions(decoy,executablePermissions);

        Path runtimeConfig=Files.createDirectories(temp.resolve("tool-validation-runtime/config")).resolve("config.yaml");
        Files.writeString(runtimeConfig,"schemaVersion: att-config/v2.12\nenvironment: SIT\n"
                +"environments:\n  SIT: {}\ntestcase: {root: testcase}\ntemplates: {root: templates}\n");
        Path javaBin=Path.of(System.getProperty("java.home"),"bin",
                System.getProperty("os.name","").toLowerCase().contains("win")?"java.exe":"java");
        Path dataDir=temp.resolve("tool-validation-data");
        Path serverConfig=temp.resolve("tool-validation-server.yaml");
        Files.writeString(serverConfig,"server:\n  runtimeConfigPath: "+ServerRuntimeTestSupport.yaml(runtimeConfig)
                +"\n  dataDir: "+ServerRuntimeTestSupport.yaml(dataDir)
                +"\n  javaExecutable: "+ServerRuntimeTestSupport.yaml(javaBin)
                +"\n  inspection:\n    maxConcurrent: 1\n    queuedLimit: 2\n    timeoutMs: 30000\n    heapMaxMb: 256\nworkers: {}\npackages:\n  allowedRoots:\n    - "+ServerRuntimeTestSupport.yaml(allowed)
                +"\n  entries:\n    p: "+ServerRuntimeTestSupport.yaml(executableRoot)
                +"\n    n: "+ServerRuntimeTestSupport.yaml(nonExecutableRoot)
                +"\n    g: "+ServerRuntimeTestSupport.yaml(nonExecutableDispatcherRoot)
                +"\n    u: "+ServerRuntimeTestSupport.yaml(ungroupedRoot)+"\n");
        Path libs=Files.createDirectory(temp.resolve("tool-validation-WEB-INF-lib"));
        ServerRuntimeTestSupport.addModuleJar(libs,"att-worker",Path.of("att-worker/target/classes"));
        ServerRuntimeTestSupport.addModuleJar(libs,"att-engine",Path.of("att-engine/target/classes"));
        ServerRuntimeTestSupport.addModuleJar(libs,"att-server-api",Path.of("att-server-api/target/classes"));
        ServerRuntimeTestSupport.addModuleJar(libs,"att-security",Path.of("att-security/target/classes"));
        ServerRuntimeTestSupport.addWorkerClasspathJars(libs);

        java.util.List<String> protectedLogs=new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.logging.Logger logger=java.util.logging.Logger.getLogger(ServerRuntime.class.getName());
        java.util.logging.Handler capture=new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord record) {
                if(record!=null&&record.getMessage()!=null)protectedLogs.add(record.getMessage());
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        ServerRuntime runtime=new ServerRuntime(ServerConfig.load(serverConfig),libs.toString());
        logger.addHandler(capture);
        try {
            String executableTarget=toolResourceId(runtime,"p");
            String nonExecutableTarget=toolResourceId(runtime,"n");
            String nonExecutableDispatcherTarget=toolResourceId(runtime,"g");
            String ungroupedTarget=toolResourceId(runtime,"u","fpp.loghelper");
            com.fasterxml.jackson.databind.JsonNode executablePlan=toolValidationPlan("p",executableTarget);
            com.fasterxml.jackson.databind.JsonNode nonExecutablePlan=toolValidationPlan("n",nonExecutableTarget);
            com.fasterxml.jackson.databind.JsonNode nonExecutableDispatcherPlan=toolValidationPlan("g",nonExecutableDispatcherTarget);
            com.fasterxml.jackson.databind.JsonNode ungroupedPlan=toolValidationPlan("u",ungroupedTarget);
            Path executableRevision=runtime.packageRoot("p");
            Path nonExecutableRevision=runtime.packageRoot("n");
            Path nonExecutableDispatcherRevision=runtime.packageRoot("g");
            Path ungroupedRevision=runtime.packageRoot("u");
            assertTrue(Files.isExecutable(executableRevision.resolve("tools/exehelper.sh")));
            assertFalse(Files.isExecutable(nonExecutableRevision.resolve("tools/exehelper.sh")));
            assertFalse(Files.isExecutable(nonExecutableDispatcherRevision.resolve("tools/dispatcher.sh")));
            assertFalse(Files.isExecutable(ungroupedRevision.resolve("tools/loghelper.sh")));

            Map<String,Object> valid=runtime.validateVNext(executablePlan,"alice");
            assertEquals("PASS",valid.get("overallStatus"),valid.toString());

            Map<String,Object> invalid=runtime.validateVNext(nonExecutablePlan,"alice");
            String requestId=String.valueOf(invalid.get("requestId"));
            String sourceRevision=String.valueOf(((Map<?,?>)invalid.get("context")).get("sourceRevision"));
            String publicReport=ServerRuntime.JSON.writeValueAsString(invalid);
            assertEquals("INVALID",invalid.get("overallStatus"),publicReport);
            assertTrue(publicReport.contains("ATT-TOOL-EXEC-005"),publicReport);
            assertTrue(publicReport.contains("check=effective-executable"),publicReport);
            assertTrue(publicReport.contains("commandRole=MEMBER"),publicReport);
            assertTrue(publicReport.contains("resolvedPath=tools/exehelper.sh"),publicReport);
            assertTrue(publicReport.contains("sourceRole=LIVE"),publicReport);
            assertTrue(publicReport.contains("posixMode=rw-r--r--"),publicReport);
            assertTrue(publicReport.contains("effectiveExecutable=false"),publicReport);
            assertTrue(publicReport.contains(requestId),publicReport);
            assertFalse(publicReport.contains(executableRoot.toRealPath().toString()),publicReport);
            assertFalse(publicReport.contains(nonExecutableRoot.toRealPath().toString()),publicReport);
            assertFalse(publicReport.contains(decoy.toRealPath().toString()),publicReport);

            String protectedLog=protectedLogs.stream().filter(value->value.contains("requestId="+requestId))
                    .findFirst().orElseThrow(()->new AssertionError("No protected log correlated to "+requestId+": "+protectedLogs));
            assertTrue(protectedLog.contains("stage=validation.executable.effective-executable"),protectedLog);
            assertTrue(protectedLog.contains("packageRoot=$EXTERNAL/"+nonExecutableRoot.getFileName()),protectedLog);
            assertTrue(protectedLog.contains("resolvedExecutable=$EXTERNAL/"+nonExecutable.getFileName()),protectedLog);
            assertFalse(protectedLog.contains(nonExecutableRoot.toRealPath().toString()),protectedLog);
            assertFalse(protectedLog.contains(nonExecutable.toRealPath().toString()),protectedLog);
            assertFalse(protectedLog.contains(decoy.toRealPath().toString()),protectedLog);
            assertTrue(protectedLog.contains("commandRole=MEMBER"),protectedLog);
            assertTrue(protectedLog.contains("workerIdentity="),protectedLog);
            assertTrue(protectedLog.contains("ownerGroup="),protectedLog);
            assertTrue(protectedLog.contains("acl=unknown mountNoExec=unknown"),protectedLog);
            assertTrue(protectedLog.contains("sourceRevision="+sourceRevision),protectedLog);
            assertFalse(protectedLog.contains("originalCauseAndStack"),protectedLog);

            Map<String,Object> dispatcherFailure=runtime.validateVNext(nonExecutableDispatcherPlan,"alice");
            String dispatcherRequestId=String.valueOf(dispatcherFailure.get("requestId"));
            String dispatcherReport=ServerRuntime.JSON.writeValueAsString(dispatcherFailure);
            assertEquals("INVALID",dispatcherFailure.get("overallStatus"),dispatcherReport);
            assertTrue(dispatcherReport.contains("commandRole=GROUP_DISPATCHER"),dispatcherReport);
            assertTrue(dispatcherReport.contains("field\":\"script[0]"),dispatcherReport);
            assertTrue(dispatcherReport.contains("resolvedPath=tools/dispatcher.sh"),dispatcherReport);
            String dispatcherExecutablePath="$EXTERNAL/"+nonExecutableDispatcher.getFileName();
            assertTrue(protectedLogs.stream().anyMatch(value->value.contains("requestId="+dispatcherRequestId)
                    &&value.contains("commandRole=GROUP_DISPATCHER")
                    &&value.contains("resolvedExecutable="+dispatcherExecutablePath)));

            Path ungroupedRevisionScript=ungroupedRevision.resolve("tools/loghelper.sh");
            byte[] ungroupedBytes=Files.readAllBytes(ungroupedScript);
            byte[] ungroupedRevisionBytes=Files.readAllBytes(ungroupedRevisionScript);
            Map<String,Object> ungroupedFailure=runtime.validateVNext(ungroupedPlan,"alice");
            String ungroupedRequestId=String.valueOf(ungroupedFailure.get("requestId"));
            String ungroupedSourceRevision=String.valueOf(((Map<?,?>)ungroupedFailure.get("context")).get("sourceRevision"));
            String ungroupedFailureReport=ServerRuntime.JSON.writeValueAsString(ungroupedFailure);
            assertEquals("INVALID",ungroupedFailure.get("overallStatus"),ungroupedFailureReport);
            assertTrue(ungroupedFailureReport.contains("ATT-TOOL-EXEC-005"),ungroupedFailureReport);
            assertTrue(ungroupedFailureReport.contains("commandRole=UNGROUPED_COMMAND"),ungroupedFailureReport);
            assertTrue(ungroupedFailureReport.contains("resolvedPath=tools/loghelper.sh"),ungroupedFailureReport);
            assertTrue(ungroupedFailureReport.contains("sourceRole=LIVE"),ungroupedFailureReport);
            assertTrue(ungroupedFailureReport.contains("effectiveExecutable=false"),ungroupedFailureReport);
            assertFalse(ungroupedFailureReport.contains(ungroupedRoot.toRealPath().toString()),ungroupedFailureReport);
            String ungroupedProtectedLog=protectedLogs.stream().filter(value->value.contains("requestId="+ungroupedRequestId))
                    .findFirst().orElseThrow(()->new AssertionError("No protected log correlated to request "+ungroupedRequestId));
            assertTrue(ungroupedProtectedLog.contains("stage=validation.executable.effective-executable"),ungroupedProtectedLog);
            assertTrue(ungroupedProtectedLog.contains("sourceRole=LIVE"),ungroupedProtectedLog);
            assertTrue(ungroupedProtectedLog.contains("packageRoot=$EXTERNAL/"+ungroupedRoot.getFileName()),ungroupedProtectedLog);
            assertTrue(ungroupedProtectedLog.contains("resolvedExecutable=$EXTERNAL/"+ungroupedScript.getFileName()),ungroupedProtectedLog);
            assertFalse(ungroupedProtectedLog.contains(ungroupedRoot.toRealPath().toString()),ungroupedProtectedLog);
            assertFalse(ungroupedProtectedLog.contains(ungroupedScript.toRealPath().toString()),ungroupedProtectedLog);
            assertTrue(ungroupedProtectedLog.contains("commandRole=UNGROUPED_COMMAND"),ungroupedProtectedLog);
            Files.setPosixFilePermissions(ungroupedScript,executablePermissions);
            assertArrayEquals(ungroupedBytes,Files.readAllBytes(ungroupedScript),
                    "chmod must change executable metadata without changing the synthetic script bytes");
            assertArrayEquals(ungroupedRevisionBytes,Files.readAllBytes(ungroupedRevisionScript));
            assertTrue(Files.isExecutable(ungroupedScript));
            assertFalse(Files.isExecutable(ungroupedRevisionScript),
                    "The retained legacy snapshot must remain unchanged after live chmod");
            Map<String,Object> ungroupedAfterChmod=runtime.validateVNext(ungroupedPlan,"alice");
            String ungroupedAfterChmodReport=ServerRuntime.JSON.writeValueAsString(ungroupedAfterChmod);
            assertEquals("PASS",ungroupedAfterChmod.get("overallStatus"),ungroupedAfterChmodReport);
            assertEquals(ungroupedSourceRevision,
                    String.valueOf(((Map<?,?>)ungroupedAfterChmod.get("context")).get("sourceRevision")));

            Files.setPosixFilePermissions(ungroupedScript,nonExecutablePermissions);
            assertArrayEquals(ungroupedBytes,Files.readAllBytes(ungroupedScript),
                    "Removing the execute bit must not change the synthetic script bytes");
            assertFalse(Files.isExecutable(ungroupedScript));
            assertArrayEquals(ungroupedRevisionBytes,Files.readAllBytes(ungroupedRevisionScript));
            assertFalse(Files.isExecutable(ungroupedRevisionScript),
                    "The retained legacy snapshot must remain unchanged after live chmod");
            Map<String,Object> ungroupedAfterRemoval=runtime.validateVNext(ungroupedPlan,"alice");
            String ungroupedAfterRemovalRequestId=String.valueOf(ungroupedAfterRemoval.get("requestId"));
            String ungroupedAfterRemovalReport=ServerRuntime.JSON.writeValueAsString(ungroupedAfterRemoval);
            assertEquals("INVALID",ungroupedAfterRemoval.get("overallStatus"),ungroupedAfterRemovalReport);
            assertTrue(ungroupedAfterRemovalReport.contains("ATT-TOOL-EXEC-005"),ungroupedAfterRemovalReport);
            assertTrue(ungroupedAfterRemovalReport.contains("commandRole=UNGROUPED_COMMAND"),ungroupedAfterRemovalReport);
            assertTrue(ungroupedAfterRemovalReport.contains("resolvedPath=tools/loghelper.sh"),ungroupedAfterRemovalReport);
            assertTrue(ungroupedAfterRemovalReport.contains("sourceRole=LIVE"),ungroupedAfterRemovalReport);
            assertTrue(ungroupedAfterRemovalReport.contains("effectiveExecutable=false"),ungroupedAfterRemovalReport);
            assertFalse(ungroupedAfterRemovalReport.contains(ungroupedRoot.toRealPath().toString()),ungroupedAfterRemovalReport);
            String ungroupedAfterRemovalProtectedLog=protectedLogs.stream()
                    .filter(value->value.contains("requestId="+ungroupedAfterRemovalRequestId))
                    .findFirst().orElseThrow(()->new AssertionError(
                            "No protected log correlated to request "+ungroupedAfterRemovalRequestId));
            assertTrue(ungroupedAfterRemovalProtectedLog.contains("stage=validation.executable.effective-executable"),
                    ungroupedAfterRemovalProtectedLog);
            assertTrue(ungroupedAfterRemovalProtectedLog.contains("sourceRole=LIVE"),
                    ungroupedAfterRemovalProtectedLog);
            assertTrue(ungroupedAfterRemovalProtectedLog.contains("packageRoot=$EXTERNAL/"+ungroupedRoot.getFileName()),
                    ungroupedAfterRemovalProtectedLog);
            assertTrue(ungroupedAfterRemovalProtectedLog.contains("resolvedExecutable=$EXTERNAL/"+ungroupedScript.getFileName()),
                    ungroupedAfterRemovalProtectedLog);
            assertFalse(ungroupedAfterRemovalProtectedLog.contains(ungroupedRoot.toRealPath().toString()),
                    ungroupedAfterRemovalProtectedLog);
            assertFalse(ungroupedAfterRemovalProtectedLog.contains(ungroupedScript.toRealPath().toString()),
                    ungroupedAfterRemovalProtectedLog);
            assertTrue(ungroupedAfterRemovalProtectedLog.contains("commandRole=UNGROUPED_COMMAND"),
                    ungroupedAfterRemovalProtectedLog);
            assertEquals(ungroupedSourceRevision,
                    String.valueOf(((Map<?,?>)ungroupedAfterRemoval.get("context")).get("sourceRevision")));

            // Standalone Validate reads effective live permissions, while the retained legacy snapshot stays isolated.
            Files.setPosixFilePermissions(executable,nonExecutablePermissions);
            assertFalse(Files.isExecutable(executable));
            assertTrue(Files.isExecutable(executableRevision.resolve("tools/exehelper.sh")));
            Map<String,Object> liveNonExecutable=runtime.validateVNext(executablePlan,"alice");
            assertEquals("INVALID",liveNonExecutable.get("overallStatus"),liveNonExecutable.toString());
            assertTrue(ServerRuntime.JSON.writeValueAsString(liveNonExecutable).contains("sourceRole=LIVE"));

            Files.setPosixFilePermissions(nonExecutable,executablePermissions);
            assertTrue(Files.isExecutable(nonExecutable));
            assertTrue(Files.isExecutable(executableRevision.resolve("tools/exehelper.sh")));
            assertFalse(Files.isExecutable(nonExecutableRevision.resolve("tools/exehelper.sh")));
            runtime.close();
            runtime=new ServerRuntime(ServerConfig.load(serverConfig),libs.toString());
            Map<String,Object> liveExecutable=runtime.validateVNext(nonExecutablePlan,"alice");
            String restartedRequestId=String.valueOf(liveExecutable.get("requestId"));
            assertEquals("PASS",liveExecutable.get("overallStatus"),liveExecutable.toString());
            assertEquals(sourceRevision,String.valueOf(((Map<?,?>)liveExecutable.get("context")).get("sourceRevision")));
            assertFalse(protectedLogs.stream().anyMatch(value->value.contains("requestId="+restartedRequestId)),
                    "A passing validation should not emit a protected failure log");
        } finally {
            logger.removeHandler(capture);
            runtime.close();
        }
    }

    private Path createExecutableToolPackage(Path allowed,String id,boolean memberExecutable,boolean dispatcherExecutable) throws Exception {
        Path packageRoot=Files.createDirectories(allowed.resolve(id));
        Path tools=Files.createDirectories(packageRoot.resolve("tools"));
        Path group=Files.createDirectories(tools.resolve("sample"));
        Files.writeString(packageRoot.resolve("package.yaml"),"schemaVersion: att-package/v1\nmetadata:\n  name: Executable validation "+id+"\n");
        Files.writeString(tools.resolve("dispatcher.sh"),"#!/bin/sh\nexit 0\n");
        Files.writeString(tools.resolve("exehelper.sh"),"#!/bin/sh\nexit 0\n");
        Files.writeString(group.resolve("tool-group.yaml"),"schemaVersion: att-tool-group/v3.0\nid: sample\nname: Sample\n"
                +"description: Executable validation group\nscript: [./tools/dispatcher.sh]\ntools: [member.yaml]\n");
        Files.writeString(group.resolve("member.yaml"),"schemaVersion: att-tool/v1\nid: member\nname: Member\n"
                +"description: Executable validation Tool\ncommand: [./tools/exehelper.sh]\nstdoutFormat: text\n");
        Files.setPosixFilePermissions(tools.resolve("dispatcher.sh"),java.nio.file.attribute.PosixFilePermissions.fromString(
                dispatcherExecutable?"rwxr-xr-x":"rw-r--r--"));
        Files.setPosixFilePermissions(tools.resolve("exehelper.sh"),java.nio.file.attribute.PosixFilePermissions.fromString(
                memberExecutable?"rwxr-xr-x":"rw-r--r--"));
        ServerRuntimeTestSupport.copySchemas(packageRoot);
        return packageRoot;
    }

    private Path createUngroupedExecutableToolPackage(Path allowed,String id,boolean executable) throws Exception {
        Path packageRoot=Files.createDirectories(allowed.resolve(id));
        Path tools=Files.createDirectories(packageRoot.resolve("tools"));
        Files.writeString(packageRoot.resolve("package.yaml"),"schemaVersion: att-package/v1\nmetadata:\n  name: Ungrouped executable validation "+id+"\n");
        Files.writeString(tools.resolve("loghelper.sh"),"#!/bin/sh\nexit 0\n");
        Files.writeString(tools.resolve("loghelper.yaml"),"schemaVersion: att-tool/v1\nid: fpp.loghelper\nname: Log helper\n"
                +"description: Synthetic ungrouped executable Tool\ncommand: [./tools/loghelper.sh]\nstdoutFormat: text\n");
        Files.setPosixFilePermissions(tools.resolve("loghelper.sh"),java.nio.file.attribute.PosixFilePermissions.fromString(
                executable?"rwxr-xr-x":"rw-r--r--"));
        ServerRuntimeTestSupport.copySchemas(packageRoot);
        return packageRoot;
    }

    private static String toolResourceId(ServerRuntime runtime,String packageId) throws Exception {
        return toolResourceId(runtime,packageId,"sample.member");
    }

    private static String toolResourceId(ServerRuntime runtime,String packageId,String expectedLogicalId) throws Exception {
        Map<String,Object> page=runtime.inspectResource(packageId,"list","tool",null,null,25,null,"name","asc",null,"alice");
        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)page.get("items");
        assertEquals(1,items.size(),items.toString());
        assertEquals(expectedLogicalId,items.get(0).get("logicalId"),items.toString());
        return String.valueOf(items.get(0).get("resourceId"));
    }

    private static com.fasterxml.jackson.databind.JsonNode toolValidationPlan(String packageId,String target) {
        return ServerRuntime.JSON.valueToTree(Map.of("command","validate","targetKind","tool",
                "packageId",packageId,"target",target,"environment","SIT"));
    }

    private static void writeMinimalTemplate(Path packageRoot,String id,String label) throws Exception {
        Path directory=Files.createDirectories(packageRoot.resolve("templates").resolve(id));
        Files.writeString(directory.resolve("template.yaml"),
                "schemaVersion: att-template/v3.6\nname: "+label+"\n"
                +"description: Pagination fixture "+id+".\n"
                +"actions:\n  note:\n    type: log\n    message: "+label+"\n");
    }
}
