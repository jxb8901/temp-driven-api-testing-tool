package att.server;

import att.server.api.WorkerRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletConfig;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import static org.junit.jupiter.api.Assertions.*;

class ServerRuntimeJobReplayTest {
    @TempDir Path temp;
    private record Fixture(Path root,Path ownerRoot,Path server,Path libs) {
        ServerRuntime open() throws Exception {return new ServerRuntime(ServerConfig.load(server),libs.toString());}
        ServerRuntime open(ServerRuntimeTestSupport.MutableClock clock) throws Exception {return new ServerRuntime(ServerConfig.load(server),libs.toString(),ProcessBuilder::start,clock);}
        ServerRuntime openWithSourceOperationError(Path errorFile) throws Exception {
            return new ServerRuntime(ServerConfig.load(server),libs.toString(),
                    ServerRuntimeTestSupport.resolvingConfiguration(ProcessBuilder::start,errorFile));
        }
    }
    private Fixture fixture() throws Exception { return fixture(null); }
    private Fixture fixture(Integer maxConcurrentLoad) throws Exception {
        Path root=Files.createDirectories(temp.resolve("unified-package")).toRealPath();
        Files.createDirectories(root.resolve("testcase"));
        Files.createDirectories(root.resolve("templates/SIMPLE"));Files.createDirectories(root.resolve("templates/SNAPSHOT"));
        Files.createDirectories(root.resolve("templates/BAD"));Files.createDirectories(root.resolve("templates/flows/simple"));
        Files.createDirectories(root.resolve("files"));Files.createDirectories(root.resolve("testdata"));
        Path javaBin=Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name","").toLowerCase().contains("win")?"java.exe":"java");
        Path runtimeConfigDirectory=Files.createDirectories(temp.resolve("unified-runtime/config")).toRealPath();
        Path runtimeConfig=runtimeConfigDirectory.resolve("config.yaml");
        Files.writeString(runtimeConfig,"schemaVersion: att-config/v2.15\nenvironment: SIT\nenvironments: {SIT: {}, UAT: {}}\ntemplates: {root: templates}\ntestcase: {root: testcase}\n");

        Files.writeString(Files.createDirectories(root.resolve("tools")).resolve("version.yaml"),
                "schemaVersion: att-tool/v1\nid: version\nname: Version\ndescription: Local runtime version\n"
                +"command: ["+ServerRuntimeTestSupport.yaml(javaBin)+", '-version']\nstdoutFormat: text\narguments: {}\n");
        Files.writeString(root.resolve("templates/SIMPLE/template.yaml"),"schemaVersion: att-template/v3.6\nname: SIMPLE\ndescription: Unified RUN fixture\nactions:\n  show: {type: log, message: once}\n");
        Files.writeString(root.resolve("templates/SNAPSHOT/template.yaml"),"schemaVersion: att-template/v3.6\nname: SNAPSHOT\ndescription: Source snapshot fixture\nactions:\n  show: {type: log, message: '&{../../files/value.txt}'}\n");
        Files.writeString(root.resolve("templates/BAD/template.yaml"),"schemaVersion: att-template/v3.6\nname: BAD\ndescription: Failed Case fixture\nactions:\n  check: {type: assert, assert: '#{1 == 2}'}\n");
        Files.writeString(root.resolve("templates/flows/simple/flow.yaml"),"schemaVersion: att-flow/v3.6\nid: simple.flow.v1\nname: Simple flow\ndescription: Unified RUN flow\nactions:\n  show: {type: log, message: '&{../../../files/value.txt}'}\n");
        Files.writeString(root.resolve("files/value.txt"),"once");
        Files.writeString(root.resolve("package.yaml"),"schemaVersion: att-package/v1\ntestdata:\n  descriptors: [testdata/base.yaml]\n  environments:\n    SIT: [testdata/sit.yaml]\n");
        Files.writeString(root.resolve("testdata/base.yaml"),"schemaVersion: att-testdata/v1.0\nid: baseAccounts\nrecords: [{id: BASE}]\n");
        Files.writeString(root.resolve("testdata/sit.yaml"),"schemaVersion: att-testdata/v1.0\nid: sitAccounts\nrecords: [{id: SIT}]\n");
        Files.createDirectories(root.resolve("output"));
        Path workbook=root.resolve("testcase/cases.xlsx");
        try(var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook();var out=Files.newOutputStream(workbook)) {
            var sheet=book.createSheet("Cases");String[] columns={"ID","Tags","Template"};var header=sheet.createRow(0);
            for(int i=0;i<columns.length;i++)header.createCell(i).setCellValue(columns[i]);
            for(int i=1;i<=2;i++){var row=sheet.createRow(i);row.createCell(0).setCellValue("C"+i);row.createCell(1).setCellValue(i==1?"smoke":"slow");row.createCell(2).setCellValue("name: "+(i==1?"SIMPLE":"BAD"));}
            book.write(out);
        }
        Files.writeString(root.resolve("testcase/cases.yaml"),"schemaVersion: att-sidecar/v2.2\nid: cases\nexcel:\n  sheet: default=Cases\n  caseId: ID\n  tags: Tags\nstages:\n  - key: main\n    template: Template\n    required: true\n");
        new att.api.DefaultAttService().snapshot(new att.api.SnapshotRequest(root,runtimeConfig,"SIT",List.of(workbook),null,java.util.Set.of(),false));
        Path server=temp.resolve("unified-server.yaml");
        Path ownerRoot=temp.resolve("owner-package");
        Files.writeString(server,"server:\n  runtimeConfigPath: "+ServerRuntimeTestSupport.yaml(runtimeConfig)+"\n  dataDir: "+ServerRuntimeTestSupport.yaml(temp.resolve("unified-data"))+"\n  javaExecutable: "+ServerRuntimeTestSupport.yaml(javaBin)+"\n  auth: {mode: local}\n  inspection:\n    enabled: true\n    timeoutMs: 30000\n  inlineLoad: {enabled: true, maxDurationSeconds: 86400}\n  scheduling:\n    enabled: true\nworkers:\n  maxConcurrent: 1\n"
                +(maxConcurrentLoad==null?"":"  maxConcurrentLoad: "+maxConcurrentLoad+"\n")
                +"  queuedLimit: 2\npackages:\n  allowedRoots: ["+ServerRuntimeTestSupport.yaml(root)+", "+ServerRuntimeTestSupport.yaml(ownerRoot)+"]\n  entries:\n    p: "+ServerRuntimeTestSupport.yaml(root)+"\n    owner: "+ServerRuntimeTestSupport.yaml(ownerRoot)+"\n");
        Path libs=Files.createDirectory(temp.resolve("unified-libs"));
        for(String module:List.of("att-worker","att-engine","att-server-api","att-security"))ServerRuntimeTestSupport.addModuleJar(libs,module,Path.of(module+"/target/classes"));
        ServerRuntimeTestSupport.addWorkerClasspathJars(libs);

        Files.createDirectories(root.resolve("load"));
        Files.writeString(root.resolve("load/smoke.yaml"),"schemaVersion: att-load/v1.6\nworkloads:\n  - id: smoke\n    target: {type: template, id: SIMPLE}\n    load: {users: 1, duration: 1s}\n");
        Files.createDirectories(ownerRoot);
        try(var paths=Files.walk(root)) {
            for(Path source:(Iterable<Path>)paths::iterator) {
                if(source.equals(root))continue;
                Path target=ownerRoot.resolve(root.relativize(source));
                if(Files.isDirectory(source))Files.createDirectories(target);
                else Files.copy(source,target);
            }
        }
        return new Fixture(root,ownerRoot,server,libs);
    }
    private Path writeSutMetricsConfig(Fixture fixture,boolean withPrometheus,Map<String,Object> metricSource,
                                       Map<String,Object> profile) throws Exception {
        Path config=fixture.root.getParent().resolve("unified-runtime/config/config.yaml");
        Path runtimeRoot=config.getParent().getParent();
        Path packageSources=Files.createDirectories(fixture.ownerRoot.resolve("load/sut-metrics/sources"));
        Path packageProfiles=Files.createDirectories(fixture.ownerRoot.resolve("load/sut-metrics/profiles"));
        String sourceId=String.valueOf(metricSource.get("id")),profileId=String.valueOf(profile.get("id"));
        String sourcePath="load/sut-metrics/sources/"+sourceId+".yaml";
        String profilePath="load/sut-metrics/profiles/"+profileId+".yaml";
        Files.writeString(fixture.ownerRoot.resolve("package.yaml"),"schemaVersion: att-package/v2\n"
                +"testdata:\n  descriptors: [testdata/base.yaml]\n  environments:\n    SIT: [testdata/sit.yaml]\n"
                +"observability:\n  metricSources: ["+sourcePath+"]\n  profiles: ["+profilePath+"]\n");
        Files.writeString(packageSources.resolve(sourceId+".yaml"),ServerRuntime.JSON.writeValueAsString(metricSource)+"\n");
        Files.writeString(packageProfiles.resolve(profileId+".yaml"),ServerRuntime.JSON.writeValueAsString(profile)+"\n");
        StringBuilder text=new StringBuilder("schemaVersion: att-config/v2.15\nenvironment: SIT\nenvironments: {SIT: {}, UAT: {}}\n"
                +"templates: {root: templates}\ntestcase: {root: testcase}\n");
        if(withPrometheus) {
            Path dataSources=Files.createDirectories(runtimeRoot.resolve("config/sut-metrics"));
            Files.writeString(dataSources.resolve("prom.yaml"),ServerRuntime.JSON.writeValueAsString(simplePrometheusSource())+"\n");
            text.append("sutMetrics:\n  dataSources: [config/sut-metrics/prom.yaml]\n");
        }
        Files.writeString(config,text.toString());
        return config;
    }
    private static Map<String,Object> simplePrometheusSource() {
        return Map.of("schemaVersion","att-sut-metrics-source/v1","id","prom","name","Local Prometheus",
                "provider","PROMETHEUS","url","http://127.0.0.1:1","readers",List.of("alice"),"readRoles",List.of());
    }
    private static Map<String,Object> simplePrometheusMetricSource(String query) {
        return Map.of("schemaVersion","att-sut-metrics-metric-source/v1","id","metric-app","name","Application requests",
                "connection",Map.of("kind","DATA_SOURCE","id","prom"),
                "fetch",Map.of("id","request-range","mode","prometheus-range","query",query,"parameters",Map.of(),"sampling","range","step","30s"),
                "mapping",Map.of("labels",Map.of("retain",List.of()),"outputs",List.of(Map.of("id","requests","title","Requests",
                        "unit","count","kind","gauge","metricName","requests"))),
                "limits",Map.of("maxRows",64,"maxSeries",16,"maxSamples",1000,"maxArtifactBytes",1048576));
    }
    private static Map<String,Object> simplePackageProfile(String id,String metricSourceId) {
        return Map.of("schemaVersion","att-sut-metrics-profile/v2","id",id,"name",id,
                "metricSourceIds",List.of(metricSourceId),"groupIds",List.of(),
                "allowedBindings",Map.of("environments",List.of("SIT"),"targets",List.of(Map.of("type","template","id","SIMPLE")),
                        "tenants",List.of(),"parameters",Map.of()),
                "budgets",Map.of("maxFetches",4,"maxObservations",512,"maxArtifactBytes",1048576));
    }
    private static Map<String,Object> packageToolMetricSource() {
        return Map.of("schemaVersion","att-sut-metrics-metric-source/v1","id","business-tool","name","Business Tool",
                "connection",Map.of("kind","PACKAGE_TOOL","id","version"),
                "fetch",Map.of("id","tool-fetch","mode","package-tool","call","#{version()}","parameters",Map.of(),
                        "sampling","afterDrain","sideEffectsAcknowledged",true),
                "mapping",Map.of("labels",Map.of(),"outputs",List.of(Map.of("id","tool-version","title","Tool version",
                        "unit","count","kind","gauge","column","VALUE"))),
                "limits",Map.of("maxRows",64,"maxSeries",16,"maxSamples",1000,"maxArtifactBytes",1048576));
    }
    private static Map<String,Object> packageToolProfile() {
        return Map.of("schemaVersion","att-sut-metrics-profile/v2","id","business-tool","name","Business Tool",
                "metricSourceIds",List.of("business-tool"),"groupIds",List.of(),
                "allowedBindings",Map.of("environments",List.of("SIT"),"targets",List.of(),"tenants",List.of(),"parameters",Map.of()),
                "budgets",Map.of("maxFetches",4,"maxObservations",512,"maxArtifactBytes",1048576));
    }
    private static Map<String,Object> withQuery(Map<String,Object> source,String query) {
        Map<String,Object> changed=ServerRuntime.JSON.convertValue(source,Map.class);
        Map<String,Object> fetch=ServerRuntime.JSON.convertValue(changed.get("fetch"),Map.class);
        fetch.put("query",query);changed.put("fetch",fetch);return changed;
    }
    private static void refreshPackageMetricSource(ServerRuntime runtime,Map<String,Object> source) throws Exception {
        String sourceId=String.valueOf(source.get("id"));
        String path="load/sut-metrics/sources/"+sourceId+".yaml";
        Path configuredRoot=runtime.packageRegistry.snapshot().packages.get("owner");
        if(configuredRoot==null)throw new AssertionError("The fixture Package must remain registered.");
        Path configuredFile=configuredRoot.resolve(path);
        Files.createDirectories(configuredFile.getParent());
        Files.writeString(configuredFile,ServerRuntime.JSON.writeValueAsString(source)+"\n");
        runtime.packageRoot("owner");
    }
    private static SutMetricsService.BusinessCallContext packageCallContext(ServerRuntime runtime,String packageId,
                                                                            Path packageRoot,String environment) throws Exception {
        Path runtimeRoot=runtime.centralSourceRoot(),runtimePath=runtimeRoot.resolve("config/config.yaml");
        att.config.FrameworkConfig framework=new att.config.FrameworkConfigLoader().loadDiscovery(
                runtimePath,runtimeRoot,packageRoot,environment);
        return new SutMetricsService.BusinessCallContext(packageId,packageRoot,runtimePath,runtimeRoot,environment,
                null,null,java.util.Set.of(),List.of(),framework);
    }
    private static void users(ServerRuntime runtime) throws Exception {
        runtime.store.createAuthUser("alice","Alice","unused","USER","csrf");
        runtime.store.createAuthUser("bob","Bob","unused","USER","csrf");
        runtime.store.createAuthUser("p","Package owner","unused","USER","csrf");
        runtime.store.createAuthUser("owner","Package owner","unused","USER","csrf");
    }
    private static JsonNode submit(String draftId) {return ServerRuntime.JSON.valueToTree(Map.of("packageId","p","draftId",draftId));}
    private static long jobCount(ServerRuntime runtime,String principal) throws Exception {
        return ((Number)runtime.store.queryJobs(JobQuery.parse(Map.of(),principal)).get("total")).longValue();
    }

    private static void assertAcceptedFileClosure(Map<String,Object> job,boolean jobOwnedV4) {
        assertEquals(Boolean.TRUE,job.get("sourceSnapshotAvailable"));
        Map<?,?> provenance=(Map<?,?>)job.get("sourceProvenance");
        assertNotNull(provenance);
        Map<?,?> revisions=(Map<?,?>)provenance.get("revisions");
        assertNotNull(revisions);
        Map<?,?> packageSource=(Map<?,?>)revisions.get("packageSourceRevision");
        Map<?,?> legacyBusinessSource=(Map<?,?>)revisions.get("businessSource");
        Map<?,?> executionRevision=(Map<?,?>)revisions.get("executionRevisionDigest");
        if(jobOwnedV4) {
            assertNull(packageSource,"A job-owned capture must not claim a legacy Package source revision");
            assertNull(legacyBusinessSource,"A job-owned capture must not alias a legacy business source revision");
            assertNotNull(revisions.get("packageRegistration"));
            assertNotNull(revisions.get("configSource"));
        } else {
            assertNotNull(packageSource);assertEquals("PACKAGE_SOURCE",packageSource.get("kind"));
            assertNotNull(legacyBusinessSource);assertEquals(packageSource.get("revision"),legacyBusinessSource.get("revision"),
                    "The persisted businessSource alias remains consistent with Package source identity");
        }
        assertNotNull(executionRevision);assertEquals("EXECUTION_REVISION",executionRevision.get("kind"));
        assertTrue(String.valueOf(executionRevision.get("revision")).matches("[a-f0-9]{64}"));
        if(!jobOwnedV4)assertNotEquals(packageSource.get("revision"),executionRevision.get("revision"),
                "Package source provenance must not substitute for the execution identity");
        List<?> dependencies=(List<?>)provenance.get("dependencyClosure");assertNotNull(dependencies);
        List<? extends Map<?,?>> plans=dependencies.stream().filter(Map.class::isInstance).map(value->(Map<?,?>)value)
                .filter(value->"FILE".equals(String.valueOf(value.get("kind")))).toList();
        // Selected SNAPSHOT execution must keep its own call site and exclude the unrelated Flow caller.
        assertEquals(1,plans.size(),"Selected SNAPSHOT execution retains exactly one File Expression caller");
        assertEquals("files/value.txt",plans.get(0).get("canonicalPath"));
        assertEquals(1,plans.stream().map(value->value.get("sourceFingerprint")).distinct().count());
        String callSite=String.valueOf(plans.get(0).get("callSite"));
        assertTrue(callSite.contains("templates/SNAPSHOT/template.yaml"),callSite);
        assertTrue(callSite.contains("#actions[show]"),callSite);
        assertFalse(callSite.contains("simple.flow.v1"),callSite);
        assertFalse(callSite.contains("templates/flows/simple"),callSite);
        assertTrue(String.valueOf(plans.get(0).get("sourceFingerprint")).matches("[a-f0-9]{64}"));
        assertTrue(dependencies.stream().filter(Map.class::isInstance).map(Object::toString)
                .anyMatch(value->value.contains("MANIFEST")&&value.contains("package.yaml")));
        assertTrue(dependencies.stream().filter(Map.class::isInstance).map(Object::toString)
                .anyMatch(value->value.contains("TESTDATA")&&value.contains("testdata/base.yaml")));
        assertTrue(dependencies.stream().filter(Map.class::isInstance).map(Object::toString)
                .anyMatch(value->value.contains("TESTDATA")&&value.contains("testdata/sit.yaml")),
                "The accepted Environment overlay must be recorded with the shared base Testdata layer");
        assertFalse(provenance.toString().contains("once"));assertFalse(provenance.toString().contains("BASE"));
        assertTrue(provenance.toString().contains("SIT"),"Environment identity is allowed value-free provenance");
    }

    @Test void nestedReachableCallersRetainDistinctProvenance() throws Exception {
        Fixture fixture=fixture();
        Files.writeString(fixture.root.resolve("templates/SNAPSHOT/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: SNAPSHOT\ndescription: Nested reachable callers\nactions:\n"
                        +"  show: {type: log, message: '&{../../files/value.txt}'}\n"
                        +"  nested: {type: flow, use: simple.flow.v1}\n");
        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            var runDefinition=ServerRuntime.JSON.createObjectNode();
            runDefinition.put("schemaVersion",RunDefinition.VERSION);runDefinition.put("executionType","run");
            runDefinition.put("packageId","p");runDefinition.put("environment","SIT");
            runDefinition.putObject("options").put("debug",true);
            runDefinition.putObject("target").put("type","template").put("id","SNAPSHOT");
            runDefinition.putObject("input");
            Map<String,Object> draft=runtime.createRunDraft(runDefinition,"alice");
            String id=String.valueOf(runtime.submitRunDraft(submit(String.valueOf(draft.get("draftId"))),"alice","alice").get("jobId"));
            await(runtime,id);
            Map<?,?> provenance=(Map<?,?>)runtime.jobRecord(id).get("sourceProvenance");
            List<? extends Map<?,?>> plans=((List<?>)provenance.get("dependencyClosure")).stream()
                    .filter(Map.class::isInstance).map(value->(Map<?,?>)value)
                    .filter(value->"FILE".equals(String.valueOf(value.get("kind")))).toList();
            assertEquals(2,plans.size(),plans.toString());
            assertEquals(1,plans.stream().map(value->value.get("canonicalPath")).distinct().count());
            assertTrue(plans.stream().allMatch(value->"files/value.txt".equals(value.get("canonicalPath"))));
            assertEquals(2,plans.stream().map(value->value.get("callSite")).distinct().count(),plans.toString());
            assertTrue(plans.stream().anyMatch(value->String.valueOf(value.get("callSite")).contains("templates/SNAPSHOT/template.yaml")));
            assertTrue(plans.stream().anyMatch(value->String.valueOf(value.get("callSite")).contains("templates/flows/simple/flow.yaml")));
        }
    }

    @Test void selectedGroupedToolRunsFromSnapshotWithoutAnUnrelatedMemberScript() throws Exception {
        Fixture fixture=fixture();
        Path group=Files.createDirectories(fixture.root.resolve("tools/sample"));
        Files.writeString(group.resolve("tool-group.yaml"),"schemaVersion: att-tool-group/v3.0\nid: sample\n"
                +"name: Sample\ndescription: Selected Tool group\ntools: [selected.yaml, broken.yaml, missing.yaml, invalid.yaml]\n");
        Files.writeString(group.resolve("selected.yaml"),"schemaVersion: att-tool/v1\nid: selected\n"
                +"name: Selected\ndescription: Selected member\ncall: \"#{upper(value='ok')}\"\narguments: {}\n");
        Files.writeString(group.resolve("broken.yaml"),"schemaVersion: att-tool/v1\nid: broken\n"
                +"name: Broken\ndescription: Unselected failing member\ncommand: [./tools/unrelated-member.sh]\n"
                +"stdoutFormat: text\n");
        Files.writeString(group.resolve("invalid.yaml"),"schemaVersion: att-tool/v1\nid: invalid\n"
                +"name: Invalid\ndescription: Schema-invalid unselected member\ncall: \"#{upper('bad')}\"\n"
                +"arguments: {}\nunsupportedField: true\n");
        Files.writeString(fixture.root.resolve("tools/unrelated-member.sh"),"#!/bin/sh\nexit 9\n");
        Files.writeString(Files.createDirectories(fixture.root.resolve("load")).resolve("selected-group.yaml"),
                "schemaVersion: att-load/v1.9\nload: {warmup: 0ms, rampUp: 0ms, duration: 1s, rampDown: 0ms}\n"
                +"workloads:\n  - id: selected\n    target: {type: tool, id: sample.selected}\n    load: {users: 1}\n");

        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            String id=String.valueOf(runtime.submit("load",ServerRuntime.JSON.valueToTree(Map.of(
                    "packageId","p","environment","SIT","scenario","load/selected-group.yaml")),"alice").get("jobId"));
            await(runtime,id);
            assertExecutionRevisionAliases(runtime.jobs.get(id));
            assertEquals("PASS",runtime.jobRecord(id).get("status"),runtime.resultRecord(id).toString());
            JobSourceClosureStore.SourceSnapshot snapshot=new JobSourceClosureStore(
                    ServerConfig.load(fixture.server).dataDir).snapshotForOwner(JobSourceClosureStore.JOB_OWNER_PREFIX+id);
            try(ZipFile archive=new ZipFile(snapshot.archivePath.toFile())) {
                assertNotNull(archive.getEntry("package/tools/sample/tool-group.yaml"));
                assertNotNull(archive.getEntry("package/tools/sample/selected.yaml"));
                assertNotNull(archive.getEntry("package/tools/sample/broken.yaml"),
                        "The immutable original group manifest retains every declared member descriptor");
                assertNotNull(archive.getEntry("package/tools/sample/invalid.yaml"),
                        "The immutable original group manifest retains an invalid sibling descriptor");
                assertNull(archive.getEntry("package/tools/sample/missing.yaml"),
                        "A missing unrelated member remains absent from the immutable snapshot");
                assertNull(archive.getEntry("package/tools/unrelated-member.sh"),
                        "The selected execution does not capture the unrelated member's script");
            }
        }
    }

    @Test void selectedSymbolicTemplateAndHelperBackedAliasRunFromSnapshotWithIncompleteHelperInventory() throws Exception {
        Fixture fixture=fixture();

        Path config=fixture.root.getParent().resolve("unified-runtime/config/config.yaml");
        Files.writeString(config,"schemaVersion: att-config/v2.13\nenvironment: SIT\n"
                +"environments:\n  SIT:\n    dbhelpers: [config/dbhelpers/orders.yaml, config/dbhelpers/audit.yaml, config/dbhelpers/broken.yaml, config/dbhelpers/missing.yaml]\n"
                +"  UAT: {}\ntemplates: {root: templates}\ntestcase: {root: testcase}\n");
        Path helper=Files.createDirectories(config.getParent().resolve("dbhelpers")).resolve("orders.yaml");
        Files.writeString(helper,"schemaVersion: att-dbhelper/v2.6\nid: orders\nname: Orders\ndescription: H2 execution fixture\n"
                +"connection:\n  url: 'jdbc:h2:mem:att_snapshot_orders;DB_CLOSE_DELAY=-1'\n  username: sa\n"
                +"  driverClass: org.h2.Driver\n  readOnly: false\n  isolation: readCommitted\n  properties: {}\n"
                +"statement: {timeoutSeconds: 10}\ntransaction: {scope: case, onEnd: rollback}\n"
                +"evidence: {sql: hash, parameters: masked}\n");
        Files.writeString(config.getParent().resolve("dbhelpers/audit.yaml"),"schemaVersion: att-dbhelper/v2.6\nid: audit\nname: Audit\ndescription: Unselected valid Helper\n"
                +"connection:\n  url: 'jdbc:h2:mem:att_snapshot_audit;DB_CLOSE_DELAY=-1'\n  username: sa\n"
                +"  driverClass: org.h2.Driver\n  readOnly: false\n  isolation: readCommitted\n  properties: {}\n"
                +"statement: {timeoutSeconds: 10}\ntransaction: {scope: case, onEnd: rollback}\n"
                +"evidence: {sql: hash, parameters: masked}\n");
        Files.writeString(config.getParent().resolve("dbhelpers/broken.yaml"),"[invalid: helper descriptor\n");

        Path toolGroup=Files.createDirectories(fixture.root.resolve("tools/orders"));
        Files.writeString(toolGroup.resolve("tool-group.yaml"),"schemaVersion: att-tool-group/v3.0\nid: orders\n"
                +"name: Orders\ndescription: Helper-backed aliases\ntools: [read.yaml]\n");
        Files.writeString(toolGroup.resolve("read.yaml"),"schemaVersion: att-tool/v1\nid: read\n"
                +"name: Read orders\ndescription: Helper-backed Package Tool alias\n"
                +"call: \"#{db.orders.scalar(sql='select 1')}\"\narguments: {}\n");
        Path symbolic=Files.createDirectories(fixture.root.resolve("templates/payments/settle"));
        Files.writeString(symbolic.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: Settlement\n"
                +"description: Symbolic template whose folder differs from its name\nactions:\n"
                +"  show: {type: log, message: settlement}\n");
        Path flow=Files.createDirectories(fixture.root.resolve("templates/flows/payments"));
        Files.writeString(flow.resolve("flow.yaml"),"schemaVersion: att-flow/v3.6\nid: payments.alias.v1\nname: Alias flow\n"
                +"description: Selected Flow invoking a helper-backed alias\nactions:\n"
                +"  query: {type: tool, call: \"#{orders.read()}\"}\n");

        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            Map<String,Object> symbolicDraft=runtime.createRunDraft(ServerRuntime.JSON.valueToTree(Map.of(
                    "schemaVersion",RunDefinition.VERSION,"executionType","run","packageId","p","environment","SIT",
                    "target",Map.of("type","template","id","Settlement"),"input",Map.of())),"alice");
            Map<String,Object> symbolicAccepted=runtime.submitRunDraft(ServerRuntime.JSON.valueToTree(Map.of(
                    "packageId","p","draftId",symbolicDraft.get("draftId"))),"alice","alice");
            String symbolicId=String.valueOf(symbolicAccepted.get("jobId"));
            await(runtime,symbolicId);
            assertEquals("PASS",runtime.jobRecord(symbolicId).get("status"),runtime.resultRecord(symbolicId).toString());
            if(jobUsesOwnedV4Source(runtime,symbolicId)) {
                assertJobOwnedInventory(runtime,fixture,symbolicId);
            } else {
                JobSourceClosureStore.SourceSnapshot symbolicSnapshot=new JobSourceClosureStore(
                        ServerConfig.load(fixture.server).dataDir).snapshotForOwner(JobSourceClosureStore.JOB_OWNER_PREFIX+symbolicId);
                try(ZipFile archive=new ZipFile(symbolicSnapshot.archivePath.toFile())) {
                    assertNotNull(archive.getEntry("package/templates/payments/settle/template.yaml"),
                            "A symbolic Template name resolves to its canonical folder");
                }
            }

            Map<String,Object> aliasDraft=runtime.createRunDraft(ServerRuntime.JSON.valueToTree(Map.of(
                    "schemaVersion",RunDefinition.VERSION,"executionType","run","packageId","p","environment","SIT",
                    "target",Map.of("type","flow","id","payments.alias.v1"),"input",Map.of())),"alice");
            Map<String,Object> aliasAccepted=runtime.submitRunDraft(ServerRuntime.JSON.valueToTree(Map.of(
                    "packageId","p","draftId",aliasDraft.get("draftId"))),"alice","alice");
            String aliasId=String.valueOf(aliasAccepted.get("jobId"));
            await(runtime,aliasId);
            assertEquals("PASS",runtime.jobRecord(aliasId).get("status"),runtime.resultRecord(aliasId).toString());

            Map<String,Object> noHelperDraft=runtime.createRunDraft(ServerRuntime.JSON.valueToTree(Map.of(
                    "schemaVersion",RunDefinition.VERSION,"executionType","run","packageId","p","environment","SIT",
                    "target",Map.of("type","template","id","SIMPLE"),"input",Map.of())),"alice");
            Map<String,Object> noHelperAccepted=runtime.submitRunDraft(ServerRuntime.JSON.valueToTree(Map.of(
                    "packageId","p","draftId",noHelperDraft.get("draftId"))),"alice","alice");
            String noHelperId=String.valueOf(noHelperAccepted.get("jobId"));
            await(runtime,noHelperId);
            assertEquals("PASS",runtime.jobRecord(noHelperId).get("status"),runtime.resultRecord(noHelperId).toString());

            if(jobUsesOwnedV4Source(runtime,aliasId)) {
                assertJobOwnedInventory(runtime,fixture,aliasId);
            } else {
                JobSourceClosureStore.SourceSnapshot snapshot=new JobSourceClosureStore(
                        ServerConfig.load(fixture.server).dataDir).snapshotForOwner(JobSourceClosureStore.JOB_OWNER_PREFIX+aliasId);
                try(ZipFile archive=new ZipFile(snapshot.archivePath.toFile())) {
                    assertNotNull(archive.getEntry("package/tools/orders/tool-group.yaml"),
                            "The selected Tool Group metadata must be captured");
                    assertNotNull(archive.getEntry("package/tools/orders/read.yaml"),
                            "The selected helper-backed alias descriptor must be captured");
                    assertNotNull(archive.getEntry("config/config/dbhelpers/orders.yaml"),
                            "The selected Helper descriptor must be captured");
                    assertNull(archive.getEntry("config/config/dbhelpers/audit.yaml"),
                            "The valid but unused Helper is not captured");
                    assertNull(archive.getEntry("config/config/dbhelpers/broken.yaml"),
                            "The malformed unrelated Helper is not captured");
                    assertNull(archive.getEntry("config/config/dbhelpers/missing.yaml"),
                            "The missing unrelated Helper is not captured");
                }
            }
        }
    }

    @Test void explorerRunDraftValidatesAndExecutesGroupedPackageToolFromFlowAndStandalone() throws Exception {
        Fixture fixture=fixture();
        Path group=Files.createDirectories(fixture.root.resolve("tools/fppdb"));
        Files.writeString(group.resolve("tool-group.yaml"),"schemaVersion: att-tool-group/v3.0\nid: fppdb\n"
                +"name: Synthetic FPP database tools\ndescription: Controlled Package Tool registry fixture\ntools: [getAcDate.yaml]\n");
        Files.writeString(group.resolve("getAcDate.yaml"),"schemaVersion: att-tool/v1\nid: getAcDate\n"
                +"name: Synthetic account date\ndescription: Side-effect-free Package Tool fixture\n"
                +"call: \"#{upper(value='SYNTHETIC_DATE')}\"\narguments: {}\n");
        Path flow=Files.createDirectories(fixture.root.resolve("templates/flows/fppdb")).resolve("flow.yaml");
        Files.writeString(flow,"schemaVersion: att-flow/v3.6\nid: fppdb.normal.v1\nname: Synthetic Package Tool Flow\n"
                +"description: Explorer Run Draft dependency fixture\nactions:\n"
                +"  query:\n    type: tool\n    call: \"#{fppdb.getAcDate()}\"\n");
        Path missingFlow=Files.createDirectories(fixture.root.resolve("templates/flows/missing-tool")).resolve("flow.yaml");
        Files.writeString(missingFlow,"schemaVersion: att-flow/v3.6\nid: missing.package.tool.v1\nname: Missing Tool Flow\n"
                +"description: Negative selected dependency fixture\nactions:\n"
                +"  query:\n    type: tool\n    call: \"#{fppdb.missing()}\"\n");

        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            String flowJobId=null;
            for(String targetType:List.of("tool","flow")) {
                String targetId="tool".equals(targetType)?"fppdb.getAcDate":"fppdb.normal.v1";
                Map<String,Object> draft=runtime.createRunDraft(ServerRuntime.JSON.valueToTree(Map.of(
                        "schemaVersion",RunDefinition.VERSION,"executionType","run","packageId","p","environment","SIT",
                        "target",Map.of("type",targetType,"id",targetId),"input",Map.of(),"options",Map.of("debug",false))),"alice");
                @SuppressWarnings("unchecked") Map<String,Object> approval=(Map<String,Object>)draft.get("liveSourceApproval");
                assertNotNull(approval,"Explorer Validate must return the scoped source approval for "+targetType);
                assertEquals("validated",approval.get("status"),approval.toString());
                Map<String,Object> accepted=runtime.submitRunDraft(ServerRuntime.JSON.valueToTree(Map.of(
                        "packageId","p","draftId",draft.get("draftId"))),"alice","alice");
                String jobId=String.valueOf(accepted.get("jobId"));
                await(runtime,jobId);
                assertEquals("PASS",runtime.jobRecord(jobId).get("status"),
                        "The same validated Package Tool must execute when target="+targetType+": "+runtime.resultRecord(jobId));
                if("flow".equals(targetType)) flowJobId=jobId;
            }
            assertNotNull(flowJobId);
            if(jobUsesOwnedV4Source(runtime,flowJobId)) {
                assertJobOwnedInventory(runtime,fixture,flowJobId);
            } else {
                JobSourceClosureStore.SourceSnapshot snapshot=new JobSourceClosureStore(
                        ServerConfig.load(fixture.server).dataDir).snapshotForOwner(JobSourceClosureStore.JOB_OWNER_PREFIX+flowJobId);
                assertNotNull(snapshot,"The Flow execution must retain its accepted source closure");
                try(ZipFile archive=new ZipFile(snapshot.archivePath.toFile())) {
                    assertNotNull(archive.getEntry("package/templates/flows/fppdb/flow.yaml"));
                    assertNotNull(archive.getEntry("package/tools/fppdb/tool-group.yaml"));
                    assertNotNull(archive.getEntry("package/tools/fppdb/getAcDate.yaml"));
                }
            }
            List<String> jobsBeforeMissingTool=runtime.store.jobIds(20);
            ServerRuntime.DraftValidationException missing=assertThrows(ServerRuntime.DraftValidationException.class,
                    ()->runtime.createRunDraft(ServerRuntime.JSON.valueToTree(Map.of(
                            "schemaVersion",RunDefinition.VERSION,"executionType","run","packageId","p","environment","SIT",
                            "target",Map.of("type","flow","id","missing.package.tool.v1"),"input",Map.of(),
                            "options",Map.of("debug",false))),"alice"));
            assertTrue(missing.diagnostics.toString().contains("fppdb.missing"),missing.diagnostics.toString());
            assertEquals(jobsBeforeMissingTool,runtime.store.jobIds(20),
                    "An unresolved selected Package Tool must be rejected before Job admission");
        }
    }

    @Test void materializedFlowPackageToolScriptRunsWithExecutableModeAndAcceptedBytes() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.getFileStore(temp).supportsFileAttributeView("posix"),
                "This regression requires POSIX execute permissions");
        Fixture fixture=fixture();
        Path script=fixture.root.resolve("tools/loghelper.sh");
        Files.writeString(script,"#!/bin/sh\nprintf 'SYNTHETIC_LOGHELPER_OK\n'\n");
        Files.setPosixFilePermissions(script,java.util.Set.of(
                java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE));
        Path group=Files.createDirectories(fixture.root.resolve("tools/fpp"));
        Files.writeString(group.resolve("tool-group.yaml"),"schemaVersion: att-tool-group/v3.0\nid: fpp\n"
                +"name: Synthetic FPP tools\ndescription: Controlled materialization fixture\ntools: [loghelper.yaml]\n");
        Files.writeString(group.resolve("loghelper.yaml"),"schemaVersion: att-tool/v1\nid: loghelper\n"
                +"name: Synthetic Log Helper\ndescription: Side-effect-free executable Package Tool fixture\n"
                +"command: [./tools/loghelper.sh]\nstdoutFormat: text\narguments: {}\n");
        Path flow=Files.createDirectories(fixture.root.resolve("templates/flows/fpp" )).resolve("flow.yaml");
        Files.writeString(flow,"schemaVersion: att-flow/v3.6\nid: fpp.loghelper-flow.v1\nname: Synthetic Log Helper Flow\n"
                +"description: Calls a grouped Tool from a validated Run draft\nactions:\n"
                +"  log:\n    type: tool\n    call: \"#{fpp.loghelper()}\"\n");

        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            Map<String,Object> draft=runtime.createRunDraft(ServerRuntime.JSON.valueToTree(Map.of(
                    "schemaVersion",RunDefinition.VERSION,"executionType","run","packageId","p","environment","SIT",
                    "target",Map.of("type","flow","id","fpp.loghelper-flow.v1"),"input",Map.of(),
                    "options",Map.of("debug",false))),"alice");
            @SuppressWarnings("unchecked") Map<String,Object> approval=(Map<String,Object>)draft.get("liveSourceApproval");
            assertNotNull(approval);
            assertEquals("validated",approval.get("status"),approval.toString());
            String jobId=String.valueOf(runtime.submitRunDraft(ServerRuntime.JSON.valueToTree(Map.of(
                    "packageId","p","draftId",draft.get("draftId"))),"alice","alice").get("jobId"));
            await(runtime,jobId);
            Map<String,Object> result=runtime.resultRecord(jobId);
            assertEquals("PASS",runtime.jobRecord(jobId).get("status"),result.toString());
            String flowCaseLog=awaitCaseLogText(runtime,jobId);
            assertTrue(flowCaseLog.contains("SYNTHETIC_LOGHELPER_OK"),
                    "The retained Flow Case log must contain the synthetic Tool stdout: "+flowCaseLog);

            if(jobUsesOwnedV4Source(runtime,jobId)) {
                assertJobOwnedInventory(runtime,fixture,jobId);
                awaitArtifactReady(runtime,jobId);
                assertFalse(Files.exists(ServerConfig.load(fixture.server).dataDir.resolve("jobs")
                        .resolve(jobId).resolve("source"),java.nio.file.LinkOption.NOFOLLOW_LINKS),
                        "Published v4 artifacts reclaim the per-Job source tree");
            } else {
                JobSourceClosureStore.SourceSnapshot snapshot=new JobSourceClosureStore(
                        ServerConfig.load(fixture.server).dataDir).snapshotForOwner(JobSourceClosureStore.JOB_OWNER_PREFIX+jobId);
                assertNotNull(snapshot,"A successful Flow Job must retain its accepted materialized source");
                Path capturedScript=snapshot.packageRoot.resolve("tools/loghelper.sh");
                assertTrue(Files.isRegularFile(capturedScript,java.nio.file.LinkOption.NOFOLLOW_LINKS));
                assertTrue(Files.isExecutable(capturedScript),"Materialization must retain the executable capability required by the accepted Tool");
                assertArrayEquals(Files.readAllBytes(script),Files.readAllBytes(capturedScript),
                        "The materialized Tool script bytes must match the validated source");
                try(ZipFile archive=new ZipFile(snapshot.archivePath.toFile())) {
                    assertNotNull(archive.getEntry("package/templates/flows/fpp/flow.yaml"));
                    assertNotNull(archive.getEntry("package/tools/fpp/tool-group.yaml"));
                    assertNotNull(archive.getEntry("package/tools/fpp/loghelper.yaml"));
                    assertNotNull(archive.getEntry("package/tools/loghelper.sh"));
                }
            }
        }
    }

    @Test void ordinaryCaseRunUsesJobOwnedSourceAndRetainsPackageToolWorkspaceArtifacts() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.getFileStore(temp).supportsFileAttributeView("posix"),
                "This regression requires POSIX execute permissions");
        Fixture fixture=fixture();
        Path script=fixture.root.resolve("tools/workspace-artifacts.sh");
        Files.writeString(script,"#!/bin/sh\nset -eu\nworkspace=\"$1\"\nmkdir -p \"$workspace/generated\"\n"
                +"printf '%s\\n' 'SYNTHETIC_REQUEST' > \"$workspace/generated/request.xml\"\n"
                +"printf '%s\\n' '{\"synthetic\":\"response\"}' > \"$workspace/generated/response.json\"\n"
                +"printf '%s\\n' 'SYNTHETIC_TEMPORARY' > \"$workspace/generated/temporary.tmp\"\n"
                +"printf '%s\\n' 'WORKSPACE_OUTPUT_OK'\n");
        Files.setPosixFilePermissions(script,Set.of(
                java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE));
        Files.writeString(fixture.root.resolve("tools/writeWorkspaceArtifacts.yaml"),
                "schemaVersion: att-tool/v1\nid: writeWorkspaceArtifacts\nname: Write synthetic workspace artifacts\n"
                +"description: Writes controlled files beneath the supplied execution workspace\n"
                +"command:\n  - ./tools/workspace-artifacts.sh\n  - \"${input.outputDir}\"\n"
                +"stdoutFormat: text\narguments:\n  outputDir:\n    name: Execution workspace\n"
                +"    description: Workspace path supplied by the RUN execution context\n    required: true\n");
        Files.writeString(fixture.root.resolve("templates/SIMPLE/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: SIMPLE\ndescription: Legacy Case workspace fixture\nactions:\n"
                +"  write:\n    type: tool\n    call: \"#{writeWorkspaceArtifacts(outputDir=${EXEC.OUTPUT_DIR})}\"\n");
        String packageDigestBeforeRun=SourceRevisionStore.treeDigest(
                SourceRevisionDomains.PACKAGE_SOURCE,fixture.root);

        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            Map<String,Object> draft=runtime.createRunDraft(ServerRuntime.JSON.valueToTree(Map.of(
                    "schemaVersion",RunDefinition.VERSION,"executionType","run","packageId","p","environment","SIT",
                    "selection",Map.of("caseIds",List.of("cases.default.C1"),"suites",List.of("testcase/cases.xlsx")),
                    "options",Map.of("debug",false,"failFast",true))),"alice");
            @SuppressWarnings("unchecked") Map<String,Object> approval=(Map<String,Object>)draft.get("liveSourceApproval");
            assertNotNull(approval,"The ordinary Case Validate draft must carry its scoped source approval");
            assertEquals("validated",approval.get("status"),approval.toString());
            Path runtimeConfigRoot=ServerConfig.runtimeConfigRoot(ServerConfig.load(fixture.server).runtimeConfigPath);
            Map<String,String> legacyPinStateBeforeSubmit=legacyPinStoreState(fixture.root,runtimeConfigRoot);
            String jobId=String.valueOf(runtime.submitRunDraft(ServerRuntime.JSON.valueToTree(Map.of(
                    "packageId","p","draftId",draft.get("draftId"))),"alice","alice").get("jobId"));
            assertEquals(legacyPinStateBeforeSubmit,legacyPinStoreState(fixture.root,runtimeConfigRoot),
                    "The accepted v4 Job must use the registered roots and retained approval without creating legacy source copies");
            await(runtime,jobId);
            Map<String,Object> result=runtime.resultRecord(jobId);
            assertEquals("PASS",runtime.jobRecord(jobId).get("status"),result.toString());
            Map<String,Object> publicJob=runtime.jobRecord(jobId);
            assertFalse(publicJob.containsKey("sourceFormat"),"Job-owned source format is private persistence metadata");
            assertFalse(publicJob.containsKey("sourceInventoryDigest"),"Source inventory identity is not a public Job field");
            Map<String,Object> privateSource=runtime.store.privateJobSourceIdentity(jobId);
            assertEquals("job-owned-v4",privateSource.get("sourceFormat"));
            assertTrue(String.valueOf(privateSource.get("sourceInventoryDigest")).matches("[a-f0-9]{64}"));
            awaitArtifactReady(runtime,jobId);

            Path workspace=runtime.outputDirectoryForJob(jobId);
            assertFalse(workspace.startsWith(fixture.root),"Server RUN workspace must remain outside the Package source");
            assertFalse(Files.exists(fixture.root.resolve("output/generated/request.xml")),
                    "Package-relative output must not redirect execution artifacts into the accepted source tree");
            assertEquals(packageDigestBeforeRun,SourceRevisionStore.treeDigest(
                    SourceRevisionDomains.PACKAGE_SOURCE,fixture.root),
                    "The normal Validate → Run Now path must leave the Package source unchanged");
            Path jobDirectory=ServerConfig.load(fixture.server).dataDir.resolve("jobs").resolve(jobId);
            awaitJobSourceReclaimed(jobDirectory);
            assertFalse(Files.exists(jobDirectory.resolve("source")),
                    "After verified archive publication, the terminal Job reclaims its v4 source tree");
            try(ZipFile archive=new ZipFile(runtime.artifactArchivePath(jobId).toFile())) {
                List<? extends ZipEntry> entries=archive.stream().toList();
                String names=entries.stream().map(ZipEntry::getName).toList().toString();
                ZipEntry log=entries.stream().filter(entry->entry.getName()
                        .endsWith("/executions/cases.default.C1/case.log")).findFirst().orElse(null);
                assertNotNull(log,"The Case log remains a published output artifact: "+names);
                String caseLogPath="executions/cases.default.C1/case.log";
                String executionPrefix=log.getName().substring(0,log.getName().indexOf(caseLogPath));
                String caseLog;
                try(InputStream input=archive.getInputStream(log)) {
                    caseLog=new String(input.readAllBytes(),StandardCharsets.UTF_8);
                }
                assertNotNull(archive.getEntry(executionPrefix+"executions/cases.default.C1/generated/request.xml"),names+" caseLog="+caseLog);
                assertNotNull(archive.getEntry(executionPrefix+"executions/cases.default.C1/generated/response.json"),names+" caseLog="+caseLog);
                assertTrue(caseLog.contains("WORKSPACE_OUTPUT_OK"),"Case log must retain successful Tool output: "+caseLog);
            }
        }
    }

    @Test void scheduledDebugIgnoresUnrelatedMissingFileExpression() throws Exception {
        Fixture fixture=fixture();
        Path broken=Files.createDirectories(fixture.root.resolve("flows/broken"));
        Files.writeString(broken.resolve("flow.yaml"),"schemaVersion: att-flow/v3.6\nid: unrelated.broken.v1\nname: Broken\n"
                +"description: Unrelated missing File Expression\nactions:\n"
                +"  missing: {type: log, message: '&{./does-not-exist.xml}'}\n");
        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            var request=ServerRuntime.JSON.createObjectNode();
            request.put("packageId","p");request.put("environment","SIT");
            request.putObject("target").put("type","template").put("id","SIMPLE");
            request.putObject("input");
            Map<String,Object> draft=runtime.createDebugDraft(request,"alice");
            LoadSchedule schedule=runtime.createLoadSchedule(ServerRuntime.JSON.valueToTree(Map.of(
                    "name","Scoped Debug","packageId","p","jobType","debug","draftId",draft.get("draftId"),
                    "timezone","UTC","cron","0 2 * * *","enabled",false)),"alice");
            assertEquals("template",schedule.debugTargetType);
            assertEquals("SIMPLE",schedule.debugTargetId);
            Map<String,Object> occurrence=runtime.triggerLoadSchedule(schedule.id,"alice");
            assertEquals("submitted",occurrence.get("status"),occurrence.toString());
            String id=String.valueOf(occurrence.get("jobId"));
            await(runtime,id);
            assertEquals("PASS",runtime.jobRecord(id).get("status"),runtime.resultRecord(id).toString());
            Map<?,?> provenance=(Map<?,?>)runtime.jobRecord(id).get("sourceProvenance");
            assertTrue(((List<?>)provenance.get("dependencyClosure")).stream().filter(Map.class::isInstance)
                    .map(value->(Map<?,?>)value)
                    .noneMatch(value->"FILE".equals(String.valueOf(value.get("kind")))
                            &&String.valueOf(value.get("canonicalPath")).contains("does-not-exist")));
        }
    }

    @Test void targetExecutionSnapshotsCaptureAutoAndExplicitDebugInputsAndLoadPolicy() throws Exception {
        Fixture fixture=fixture();
        Files.writeString(fixture.root.resolve("templates/SIMPLE/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: SIMPLE\ndescription: Auto Debug sidecar fixture\nactions:\n"
                        +"  check: {type: assert, assert: '#{${EXEC.INPUT.value} == \"auto\"}'}\n");
        Files.writeString(fixture.root.resolve("templates/SIMPLE/debug.yaml"),
                "schemaVersion: att-debug/v1.2\ninputs: {value: auto}\ntestdata: [testdata/debug-local.yaml]\n");
        Files.writeString(fixture.root.resolve("testdata/debug-local.yaml"),
                "schemaVersion: att-testdata/v1.0\nid: debugLocal\nrecords: [{id: DEBUG}]\n");
        Path loadTarget=Files.createDirectories(fixture.root.resolve("templates/LOAD_ONLY"));
        Files.writeString(loadTarget.resolve("template.yaml"),
                "schemaVersion: att-template/v3.6\nname: LOAD_ONLY\ndescription: Target-only Load fixture\nactions:\n"
                        +"  show: {type: log, message: load-only}\n");
        Files.writeString(loadTarget.resolve("debug.yaml"),"schemaVersion: att-debug/v1.2\ninputs: {value: load}\n");
        Files.writeString(fixture.root.resolve("load/load.yaml"),
                "schemaVersion: att-load/v1.9\nload: {users: 1, duration: 1s}\n"
                        +"testdata: [testdata/load-policy.yaml]\n");
        Files.writeString(fixture.root.resolve("testdata/load-policy.yaml"),
                "schemaVersion: att-testdata/v1.0\nid: loadPolicy\nrecords: [{id: POLICY}]\n");
        Path explicit=fixture.root.resolve("debug/explicit.yaml");
        Files.createDirectories(explicit.getParent());
        Files.writeString(explicit,"schemaVersion: att-debug/v1.2\ninputs: {value: auto}\n");
        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            Map<String,Object> target=Map.of("type","template","id","SIMPLE");
            for(String command:List.of("debug","run")) {
                Map<String,Object> accepted=runtime.submit(command,ServerRuntime.JSON.valueToTree(Map.of(
                        "packageId","p","environment","SIT","target",target)),"alice");
                String id=String.valueOf(accepted.get("jobId"));
                Map<String,Object> result=ServerRuntimeTestSupport.awaitUnifiedJob(runtime,id);
                assertEquals("PASS",((Map<?,?>)result.get("job")).get("status"),result.toString());
                JobSourceClosureStore.SourceSnapshot snapshot=new JobSourceClosureStore(
                        ServerConfig.load(fixture.server).dataDir).snapshotForOwner(JobSourceClosureStore.JOB_OWNER_PREFIX+id);
                try(ZipFile archive=new ZipFile(snapshot.archivePath.toFile())) {
                    assertNotNull(archive.getEntry("package/templates/SIMPLE/debug.yaml"),"Auto-discovered Debug sidecar is required by Worker");
                    assertNotNull(archive.getEntry("package/testdata/debug-local.yaml"),"Debug sidecar Testdata must travel with the snapshot");
                }
            }

            Map<String,Object> explicitAccepted=runtime.submit("debug",ServerRuntime.JSON.valueToTree(Map.of(
                    "packageId","p","environment","SIT","target",target,"debugInput","debug/explicit.yaml")),"alice");
            String explicitId=String.valueOf(explicitAccepted.get("jobId"));
            Map<String,Object> explicitResult=ServerRuntimeTestSupport.awaitUnifiedJob(runtime,explicitId);
            assertEquals("PASS",((Map<?,?>)explicitResult.get("job")).get("status"),explicitResult.toString());
            JobSourceClosureStore.SourceSnapshot explicitSnapshot=new JobSourceClosureStore(
                    ServerConfig.load(fixture.server).dataDir).snapshotForOwner(JobSourceClosureStore.JOB_OWNER_PREFIX+explicitId);
            try(ZipFile archive=new ZipFile(explicitSnapshot.archivePath.toFile())) {
                assertNotNull(archive.getEntry("package/debug/explicit.yaml"),"Explicit Debug input path must be retained");
                assertNull(archive.getEntry("package/templates/SIMPLE/debug.yaml"),
                        "Without inline values, an explicit Debug input replaces auto-discovery");
            }

            Map<String,Object> loadAccepted=runtime.submit("load",ServerRuntime.JSON.valueToTree(Map.of(
                    "packageId","p","environment","SIT","target",Map.of("type","template","id","LOAD_ONLY"))),"alice");
            String loadId=String.valueOf(loadAccepted.get("jobId"));
            Map<String,Object> loadResult=ServerRuntimeTestSupport.awaitUnifiedJob(runtime,loadId);
            assertEquals("PASS",((Map<?,?>)loadResult.get("job")).get("status"),loadResult.toString());
            JobSourceClosureStore.SourceSnapshot loadSnapshot=new JobSourceClosureStore(
                    ServerConfig.load(fixture.server).dataDir).snapshotForOwner(JobSourceClosureStore.JOB_OWNER_PREFIX+loadId);
            try(ZipFile archive=new ZipFile(loadSnapshot.archivePath.toFile())) {
                assertNotNull(archive.getEntry("package/templates/LOAD_ONLY/debug.yaml"));
                assertNotNull(archive.getEntry("package/load/load.yaml"),"Target-only Load inherits this optional policy");
                assertNotNull(archive.getEntry("package/testdata/load-policy.yaml"),"Load policy Testdata must travel with the snapshot");
            }
        }
    }

    @Test void acceptedWorkerSnapshotPreservesSelectedHelperEnvironmentFailureCause() throws Exception {
        Fixture fixture=fixture();
        String variable="ATT_PR446_MISSING_"+UUID.randomUUID().toString().replace("-","").toUpperCase();
        assertNull(System.getenv(variable),"The test environment variable must be absent");
        Path config=fixture.root.getParent().resolve("unified-runtime/config/config.yaml");
        Files.writeString(config,"schemaVersion: att-config/v2.15\nenvironment: SIT\n"
                +"environments:\n  SIT:\n    dbhelpers: [config/dbhelpers/orders.yaml]\n  UAT: {}\n"
                +"templates: {root: templates}\ntestcase: {root: testcase}\n");
        Path helper=Files.createDirectories(config.getParent().resolve("dbhelpers")).resolve("orders.yaml");
        Files.writeString(helper,"schemaVersion: att-dbhelper/v2.6\nid: orders\nname: Orders\ndescription: Selected helper\n"
                +"connection:\n  url: '${ENV:"+variable+"}'\n");
        Files.writeString(fixture.root.resolve("templates/flows/simple/flow.yaml"),
                "schemaVersion: att-flow/v3.6\nid: simple.flow.v1\nname: Selected helper flow\ndescription: Uses selected helper\nactions:\n"
                        +"  query: {type: tool, call: \"#{db.orders.scalar(sql='select 1')}\"}\n");
        java.util.logging.Logger serverLog=java.util.logging.Logger.getLogger(ServerRuntime.class.getName());
        java.util.logging.Level previousLevel=serverLog.getLevel();
        List<String> protectedLogs=new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.logging.Handler capture=new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord record){protectedLogs.add(record.getMessage());}
            @Override public void flush(){}
            @Override public void close(){}
        };
        serverLog.setLevel(java.util.logging.Level.ALL);serverLog.addHandler(capture);
        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            String requestId="pr446-helper-env-"+UUID.randomUUID().toString().replace("-","");
            Map<String,Object> accepted=runtime.submit("run",ServerRuntime.JSON.valueToTree(Map.of(
                    "packageId","p","environment","SIT","target",Map.of("type","flow","id","simple.flow.v1"))),
                    "alice",requestId);
            String id=String.valueOf(accepted.get("jobId"));
            Map<String,Object> result=ServerRuntimeTestSupport.awaitUnifiedJob(runtime,id);
            assertEquals("ERROR",((Map<?,?>)result.get("job")).get("status"),result.toString());
            JobSourceClosureStore.SourceSnapshot snapshot=new JobSourceClosureStore(
                    ServerConfig.load(fixture.server).dataDir).snapshotForOwner(JobSourceClosureStore.JOB_OWNER_PREFIX+id);
            try(ZipFile archive=new ZipFile(snapshot.archivePath.toFile())) {
                assertNotNull(archive.getEntry("config/config/dbhelpers/orders.yaml"),
                        "The selected Helper that fails on environment resolution must be in the accepted snapshot");
            }
            String publicDiagnostic=String.valueOf(result.get("diagnostic"));
            assertFalse(publicDiagnostic.contains(variable),"Public diagnostics do not expose helper environment details");
            assertFalse(publicDiagnostic.contains("protectedCause"),"Protected traces stay out of public job records");
            assertTrue(protectedLogs.stream().anyMatch(line->line.contains("requestId="+requestId)
                    &&line.contains("stage=worker.execution")&&line.contains("Caused by:")
                    &&line.contains(variable)),protectedLogs.toString());
        } finally {
            serverLog.removeHandler(capture);serverLog.setLevel(previousLevel);
        }
    }

    @Test void inlineDebugTestdataSnapshotIncludesEffectiveImportsForDebugRunNowAndScheduledReplay() throws Exception {
        Fixture fixture=fixture();
        Files.createDirectories(fixture.root.resolve("templates/INLINE_ONLY"));
        Files.createDirectories(fixture.root.resolve("templates/OVERRIDE"));
        Files.writeString(fixture.root.resolve("templates/INLINE_ONLY/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: INLINE_ONLY\ndescription: Inline Testdata fixture\nactions:\n"
                        +"  show: {type: log, message: inline-only}\n");
        Files.writeString(fixture.root.resolve("templates/OVERRIDE/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: OVERRIDE\ndescription: Inline Testdata override fixture\nactions:\n"
                        +"  show: {type: log, message: override}\n");
        Files.writeString(fixture.root.resolve("templates/OVERRIDE/debug.yaml"),
                "schemaVersion: att-debug/v1.2\ntestdata: [testdata/sidecar-old.yaml]\n");
        Files.writeString(fixture.root.resolve("testdata/inline-only.yaml"),
                "schemaVersion: att-testdata/v1.0\nid: inlineOnly\nrecords: [{id: INLINE}]\n");
        Files.writeString(fixture.root.resolve("testdata/inline-override.yaml"),
                "schemaVersion: att-testdata/v1.0\nid: inlineOverride\nrecords: [{id: OVERRIDE}]\n");
        Files.writeString(fixture.root.resolve("testdata/sidecar-old.yaml"),
                "schemaVersion: att-testdata/v1.0\nid: oldSidecar\nrecords: [{id: OLD}]\n");

        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            var debugInput=ServerRuntime.JSON.createObjectNode();debugInput.put("packageId","p");debugInput.put("environment","SIT");
            debugInput.putObject("target").put("type","template").put("id","INLINE_ONLY");
            debugInput.putObject("input").putArray("testdata").add("testdata/inline-only.yaml");
            Map<String,Object> debugDraft=runtime.createDebugDraft(debugInput,"alice");
            String debugId=String.valueOf(runtime.submitDebugDraft(ServerRuntime.JSON.valueToTree(Map.of(
                    "packageId","p","draftId",debugDraft.get("draftId"))),"alice").get("jobId"));
            await(runtime,debugId);
            assertEquals("PASS",runtime.jobRecord(debugId).get("status"),runtime.resultRecord(debugId).toString());
            assertInlineDebugTestdataSnapshot(runtime,fixture,debugId,"inline-only.yaml",null);

            Map<String,Object> runDefinition=inlineDebugRunDefinition("OVERRIDE","testdata/inline-override.yaml");
            Map<String,Object> runDraft=runtime.createRunDraft(ServerRuntime.JSON.valueToTree(runDefinition),"alice");
            String runId=String.valueOf(runtime.submitRunDraft(submit(String.valueOf(runDraft.get("draftId"))),"alice","alice").get("jobId"));
            await(runtime,runId);
            assertEquals("PASS",runtime.jobRecord(runId).get("status"),runtime.resultRecord(runId).toString());
            assertInlineDebugTestdataSnapshot(runtime,fixture,runId,"inline-override.yaml","sidecar-old.yaml");

            Map<String,Object> scheduledDraft=runtime.createRunDraft(ServerRuntime.JSON.valueToTree(runDefinition),"alice");
            LoadSchedule schedule=runtime.createLoadSchedule(ServerRuntime.JSON.valueToTree(Map.of(
                    "name","Inline Testdata replay","executionType","run","packageId","p","environment","SIT",
                    "draftId",scheduledDraft.get("draftId"),"timezone","UTC","cron","0 2 * * *","enabled",false)),"alice");
            assertEquals(List.of("testdata/inline-override.yaml"),schedule.inlineDebugTestdataPaths);
            String scheduledId=String.valueOf(runtime.triggerLoadSchedule(schedule.id,"alice").get("jobId"));
            await(runtime,scheduledId);
            assertEquals("PASS",runtime.jobRecord(scheduledId).get("status"),runtime.resultRecord(scheduledId).toString());
            assertInlineDebugTestdataSnapshot(runtime,fixture,scheduledId,"inline-override.yaml","sidecar-old.yaml");
        }
    }


    @Test void numericFileExpressionSnapshotExecutesInDebugRunScheduledRunAndLoadWorkers() throws Exception {
        Fixture fixture=fixture();
        Files.writeString(fixture.root.resolve("files/numeric-request.xml"),"<request id=\"#{seq.next(6)}\"/>");
        Files.writeString(fixture.root.resolve("templates/SIMPLE/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: SIMPLE\ndescription: Numeric File-expression snapshot fixture\nactions:\n"
                        +"  show: {type: log, message: '&{../../files/numeric-request.xml}'}\n");

        Files.writeString(fixture.root.resolve("templates/SIMPLE/debug.yaml"),"schemaVersion: att-debug/v1.2\ninputs: {}\n");

        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            var debugInput=ServerRuntime.JSON.createObjectNode();debugInput.put("packageId","p");debugInput.put("environment","SIT");
            debugInput.putObject("target").put("type","template").put("id","SIMPLE");
            debugInput.putObject("input");
            Map<String,Object> debugDraft=runtime.createDebugDraft(debugInput,"alice");
            String debugId=String.valueOf(runtime.submitDebugDraft(ServerRuntime.JSON.valueToTree(Map.of(
                    "packageId","p","draftId",debugDraft.get("draftId"))),"alice").get("jobId"));
            await(runtime,debugId);
            assertEquals("PASS",runtime.jobRecord(debugId).get("status"),runtime.resultRecord(debugId).toString());

            var runDefinition=ServerRuntime.JSON.createObjectNode();runDefinition.put("schemaVersion",RunDefinition.VERSION);
            runDefinition.put("executionType","run");runDefinition.put("packageId","p");runDefinition.put("environment","SIT");
            runDefinition.putObject("target").put("type","template").put("id","SIMPLE");runDefinition.putObject("input");
            Map<String,Object> runDraft=runtime.createRunDraft(runDefinition,"alice");
            String runId=String.valueOf(runtime.submitRunDraft(submit(String.valueOf(runDraft.get("draftId"))),"alice","alice").get("jobId"));
            await(runtime,runId);
            assertEquals("PASS",runtime.jobRecord(runId).get("status"),runtime.resultRecord(runId).toString());

            Map<String,Object> scheduledDraft=runtime.createRunDraft(runDefinition,"alice");
            LoadSchedule schedule=runtime.createLoadSchedule(ServerRuntime.JSON.valueToTree(Map.of(
                    "name","Numeric File-expression replay","executionType","run","packageId","p","environment","SIT",
                    "draftId",scheduledDraft.get("draftId"),"timezone","UTC","cron","0 2 * * *","enabled",false)),"alice");
            String scheduledId=String.valueOf(runtime.triggerLoadSchedule(schedule.id,"alice").get("jobId"));
            await(runtime,scheduledId);
            assertEquals("PASS",runtime.jobRecord(scheduledId).get("status"),runtime.resultRecord(scheduledId).toString());

            String loadId=String.valueOf(runtime.submit("load",ServerRuntime.JSON.valueToTree(Map.of(
                    "packageId","p","environment","SIT","scenario","load/smoke.yaml")),"alice").get("jobId"));
            await(runtime,loadId);
            assertEquals("PASS",runtime.jobRecord(loadId).get("status"),runtime.resultRecord(loadId).toString());
        }
    }

    @Test void explicitExcelSelectionCapturesMetadataForEveryRequestedSuite() throws Exception {
        Fixture fixture=fixture();
        Path second=fixture.root.resolve("testcase/second.xlsx");
        try(var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook();var out=Files.newOutputStream(second)) {
            var sheet=book.createSheet("Cases");String[] columns={"ID","Tags","Template"};var header=sheet.createRow(0);
            for(int i=0;i<columns.length;i++)header.createCell(i).setCellValue(columns[i]);
            var row=sheet.createRow(1);row.createCell(0).setCellValue("C3");row.createCell(1).setCellValue("slow");row.createCell(2).setCellValue("name: SIMPLE");
            book.write(out);
        }
        Files.writeString(fixture.root.resolve("testcase/second.yaml"),
                "schemaVersion: att-sidecar/v2.2\nid: second\nexcel:\n  sheet: default=Cases\n  caseId: ID\n  tags: Tags\n"
                        +"stages:\n  - key: main\n    template: Template\n    required: true\n");
        Path runtimeConfig=fixture.root.getParent().resolve("unified-runtime/config/config.yaml");
        new att.api.DefaultAttService().snapshot(new att.api.SnapshotRequest(fixture.root,runtimeConfig,"SIT",
                List.of(second),null,Set.of(),false));

        ServerConfig serverConfig=ServerConfig.load(fixture.server);
        Path jobsDirectory=serverConfig.dataDir.toAbsolutePath().normalize().resolve("jobs");
        java.util.concurrent.Semaphore acceptedWorkerLaunched=new java.util.concurrent.Semaphore(0);
        java.util.concurrent.Semaphore releaseAcceptedWorker=new java.util.concurrent.Semaphore(0);
        ServerRuntime.WorkerProcessLauncher launcher=builder->{
            Path directory=builder.directory()==null?null:builder.directory().toPath().toAbsolutePath().normalize();
            if(directory!=null&&directory.startsWith(jobsDirectory)) {
                acceptedWorkerLaunched.release();
                try {
                    if(!releaseAcceptedWorker.tryAcquire(30,TimeUnit.SECONDS))
                        throw new java.io.IOException("Timed out waiting to inspect the accepted Job-owned source tree");
                } catch(InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new java.io.IOException("Interrupted before inspecting the accepted Job-owned source tree",interrupted);
                }
            }
            return builder.start();
        };
        try(ServerRuntime runtime=new ServerRuntime(serverConfig,fixture.libs.toString(),launcher);
                AutoCloseable release=()->releaseAcceptedWorker.release(2)) {
            users(runtime);
            for(Map<String,?> filter:List.of(
                    Map.of("caseIds",List.of("cases.default.C1")),
                    Map.of("tags",List.of("smoke")))) {
                var run=ServerRuntime.JSON.createObjectNode();run.put("schemaVersion",RunDefinition.VERSION);
                run.put("executionType","run");run.put("packageId","p");run.put("environment","SIT");
                var selection=run.putObject("selection");selection.putArray("suites").add("testcase/cases.xlsx").add("testcase/second.xlsx");
                filter.forEach((key,value)->selection.set(key,ServerRuntime.JSON.valueToTree(value)));
                Map<String,Object> draft=runtime.createRunDraft(run,"alice");
                String id=String.valueOf(runtime.submitRunDraft(
                        submit(String.valueOf(draft.get("draftId"))),"alice","alice").get("jobId"));
                assertTrue(acceptedWorkerLaunched.tryAcquire(30,TimeUnit.SECONDS),
                        "The accepted v4 Worker must reach the captured Package tree");
                Job job=runtime.jobs.get(id);assertNotNull(job);
                assertEquals(WorkerRequest.JOB_OWNED_SOURCE_PROTOCOL,job.request.protocolVersion);
                Path packageSnapshot=acceptedPackageRoot(job);
                assertTrue(Files.isRegularFile(packageSnapshot.resolve("testcase/second.xlsx")));
                assertTrue(Files.isRegularFile(packageSnapshot.resolve("testcase/second.yaml")),
                        "Every explicitly requested suite keeps its mandatory sidecar");
                assertTrue(Files.isRegularFile(packageSnapshot.resolve("testcase/second.xml")),
                        "Every requested suite's generated XML metadata remains available to Worker");
                assertTrue(JobOwnedSourceBinding.matches(jobsDirectory,id,job.request));
                releaseAcceptedWorker.release();
                await(runtime,id);
                assertEquals("PASS",runtime.jobRecord(id).get("status"),runtime.resultRecord(id).toString());
            }
        }
    }

    private static Map<String,Object> inlineDebugRunDefinition(String targetId,String testdataPath) {
        return Map.of("schemaVersion",RunDefinition.VERSION,"executionType","run","packageId","p","environment","SIT",
                "target",Map.of("type","template","id",targetId),"input",Map.of("testdata",List.of(testdataPath)));
    }

    private static void assertInlineDebugTestdataSnapshot(ServerRuntime runtime,Fixture fixture,String jobId,
            String included,String omitted) throws Exception {
        if(jobUsesOwnedV4Source(runtime,jobId)) {
            assertJobOwnedInventory(runtime,fixture,jobId);
            Map<String,String> retained=runtime.store.executionSpec(jobId);
            assertNotNull(retained);
            JsonNode effectiveTestdata=JobExecutionSpec.parse(retained.get("spec")).definition()
                    .path("input").path("testdata");
            assertTrue(effectiveTestdata.isArray()&&containsText(effectiveTestdata,"testdata/"+included),
                    effectiveTestdata.toString());
            if(omitted!=null)assertFalse(containsText(effectiveTestdata,"testdata/"+omitted),
                    "The superseded sidecar must not remain in the effective execution definition: "+effectiveTestdata);
            return;
        }
        JobSourceClosureStore.SourceSnapshot snapshot=new JobSourceClosureStore(
                ServerConfig.load(fixture.server).dataDir).snapshotForOwner(JobSourceClosureStore.JOB_OWNER_PREFIX+jobId);
        try(ZipFile archive=new ZipFile(snapshot.archivePath.toFile())) {
            assertNotNull(archive.getEntry("package/testdata/"+included),"Effective inline Testdata must be retained");
            if(omitted!=null)assertNull(archive.getEntry("package/testdata/"+omitted),"Superseded sidecar Testdata must not enter the snapshot");
        }
    }

    private static boolean jobUsesOwnedV4Source(ServerRuntime runtime,String jobId) throws Exception {
        Map<String,Object> identity=runtime.store.privateJobSourceIdentity(jobId);
        return identity!=null&&"job-owned-v4".equals(identity.get("sourceFormat"));
    }

    private static void assertJobOwnedInventory(ServerRuntime runtime,Fixture fixture,String jobId) throws Exception {
        Map<String,Object> identity=runtime.store.privateJobSourceIdentity(jobId);
        assertNotNull(identity);
        assertEquals("job-owned-v4",identity.get("sourceFormat"),String.valueOf(identity));
        assertTrue(String.valueOf(identity.get("sourceInventoryDigest")).matches("[a-f0-9]{64}"),
                String.valueOf(identity));
        assertFalse(new JobSourceClosureStore(ServerConfig.load(fixture.server).dataDir)
                .hasOwner(JobSourceClosureStore.JOB_OWNER_PREFIX+jobId),
                "New v4 Jobs must not retain a legacy source archive owner");
    }

    private static boolean containsText(JsonNode values,String expected) {
        if(values==null||!values.isArray())return false;
        for(JsonNode value:values)if(value.isTextual()&&expected.equals(value.asText()))return true;
        return false;
    }

    @Test void excelRunSelectionIgnoresUnrelatedMissingFileExpression() throws Exception {
        Fixture fixture=fixture();
        Path broken=Files.createDirectories(fixture.root.resolve("flows/broken"));
        Files.writeString(broken.resolve("flow.yaml"),"schemaVersion: att-flow/v3.6\nid: unrelated.broken.v1\nname: Broken\n"
                +"description: Unrelated missing File Expression\nactions:\n"
                +"  missing: {type: log, message: '&{./does-not-exist.xml}'}\n");
        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            var runDefinition=ServerRuntime.JSON.createObjectNode();
            runDefinition.put("schemaVersion",RunDefinition.VERSION);runDefinition.put("executionType","run");
            runDefinition.put("packageId","p");runDefinition.put("environment","SIT");
            runDefinition.putObject("options").put("debug",false).put("failFast",false);
            var selection=runDefinition.putObject("selection");
            selection.putArray("caseIds").add("cases.default.C1");
            selection.putArray("suites").add("testcase/cases.xlsx");
            Map<String,Object> draft=runtime.createRunDraft(runDefinition,"alice");
            String id=String.valueOf(runtime.submitRunDraft(submit(String.valueOf(draft.get("draftId"))),"alice","alice").get("jobId"));
            await(runtime,id);
            assertEquals("PASS",runtime.jobRecord(id).get("status"),runtime.resultRecord(id).toString());
        }
    }

    @Test void multiTargetLoadSnapshotContainsOnlySelectedMixDependencies() throws Exception {
        Fixture fixture=fixture();
        Path broken=Files.createDirectories(fixture.root.resolve("templates/flows/broken"));
        Files.writeString(broken.resolve("flow.yaml"),"schemaVersion: att-flow/v3.6\nid: unrelated.broken.v1\nname: Broken\n"
                +"description: Unrelated missing File Expression\nactions:\n"
                +"  missing: {type: log, message: '&{./does-not-exist.xml}'}\n");
        Files.writeString(fixture.root.resolve("files/unused.sql"),"select unrelated");
        Files.writeString(fixture.root.resolve("load/selected-mix.yaml"),"schemaVersion: att-load/v1.9\n"
                +"load: {warmup: 0ms, rampUp: 0ms, duration: 1s, rampDown: 0ms}\n"
                +"workloads:\n  - id: selected-mix\n    mix:\n"
                +"      - {id: simple, weight: 50, target: {type: template, id: SIMPLE}}\n"
                +"      - {id: flow, weight: 50, target: {type: flow, id: simple.flow.v1}}\n"
                +"    load: {users: 1}\n");
        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            String id=String.valueOf(runtime.submit("load",ServerRuntime.JSON.valueToTree(Map.of(
                    "packageId","p","environment","SIT","scenario","load/selected-mix.yaml")),"alice").get("jobId"));
            await(runtime,id);
            assertEquals("PASS",runtime.jobRecord(id).get("status"),runtime.resultRecord(id).toString());
            JobSourceClosureStore.SourceSnapshot snapshot=new JobSourceClosureStore(
                    ServerConfig.load(fixture.server).dataDir).snapshotForOwner(JobSourceClosureStore.JOB_OWNER_PREFIX+id);
            try(ZipFile archive=new ZipFile(snapshot.archivePath.toFile())) {
                assertNotNull(archive.getEntry("package/load/selected-mix.yaml"));
                assertNotNull(archive.getEntry("package/templates/SIMPLE/template.yaml"));
                assertNotNull(archive.getEntry("package/templates/flows/simple/flow.yaml"));
                assertNotNull(archive.getEntry("package/files/value.txt"),"Selected nested Flow File input is part of the closure");
                assertNull(archive.getEntry("package/templates/flows/broken/flow.yaml"));
                assertNull(archive.getEntry("package/files/unused.sql"));
            }
        }
    }

    @Test void excelSuiteDiscoveryMatchesFrameworkEngineContract() throws Exception {
        Fixture fixture=fixture();
        Path nested=Files.createDirectories(fixture.root.resolve("testcase/nested/deep"));
        Files.writeString(nested.resolve("orphan.xlsx"),"not-a-real-workbook");
        Path withSidecar=Files.createDirectories(fixture.root.resolve("testcase/extra"));
        try(var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook();
            var out=Files.newOutputStream(withSidecar.resolve("extra.xlsx"))) {
            var sheet=book.createSheet("Cases");var header=sheet.createRow(0);
            header.createCell(0).setCellValue("ID");header.createCell(1).setCellValue("Tags");header.createCell(2).setCellValue("Template");
            var row=sheet.createRow(1);row.createCell(0).setCellValue("X1");row.createCell(1).setCellValue("extra");
            row.createCell(2).setCellValue("name: SIMPLE");book.write(out);
        }
        Files.writeString(withSidecar.resolve("extra.yaml"),"schemaVersion: att-sidecar/v2.2\nid: extra\nexcel:\n"
                +"  sheet: default=Cases\n  caseId: ID\n  tags: Tags\nstages:\n  - key: main\n    template: Template\n    required: true\n");
        ServerConfig serverConfig=ServerConfig.load(fixture.server);
        att.config.FrameworkConfig framework=new att.config.FrameworkConfigLoader().loadDiscovery(
                serverConfig.runtimeConfigPath,ServerConfig.runtimeConfigRoot(serverConfig.runtimeConfigPath),
                fixture.root,"SIT");
        WorkerRequest emptySuites=new WorkerRequest();
        emptySuites.suites=List.of();
        emptySuites.caseIds=List.of("cases.default.C1");
        List<Path> discovered=att.validation.ExecutionSourceClosureResolver.excelSuiteWorkbooks(fixture.root,framework,emptySuites);
        assertTrue(discovered.stream().anyMatch(path->path.toString().replace('\\','/').endsWith("testcase/cases.xlsx")),discovered.toString());
        assertTrue(discovered.stream().anyMatch(path->path.toString().replace('\\','/').endsWith("testcase/extra/extra.xlsx")),discovered.toString());
        assertTrue(discovered.stream().noneMatch(path->path.getFileName().toString().equals("orphan.xlsx")),
                "Workbook files without sidecars are excluded like FrameworkEngine.suites()");

        WorkerRequest explicit=new WorkerRequest();
        explicit.suites=List.of("testcase/cases.xlsx");
        explicit.caseIds=List.of("cases.default.C1");
        List<Path> selected=att.validation.ExecutionSourceClosureResolver.excelSuiteWorkbooks(fixture.root,framework,explicit);
        assertEquals(1,selected.size());
        assertTrue(selected.get(0).toString().replace('\\','/').endsWith("testcase/cases.xlsx"));

        WorkerRequest unsafe=new WorkerRequest();
        unsafe.suites=List.of("../outside.xlsx");
        assertThrows(att.validation.SourceCandidateValidator.UnresolvedExecutionRootException.class,
                ()->att.validation.ExecutionSourceClosureResolver.excelSuiteWorkbooks(fixture.root,framework,unsafe));
    }

    @Test void nativeRunSelectionIgnoresUnrelatedMissingFileExpression() throws Exception {
        Fixture fixture=fixture();
        Path broken=Files.createDirectories(fixture.root.resolve("templates/flows/broken"));
        Files.writeString(broken.resolve("flow.yaml"),"schemaVersion: att-flow/v3.6\nid: unrelated.broken.v1\nname: Broken\n"
                +"description: Unrelated missing File Expression\nactions:\n"
                +"  missing: {type: log, message: '&{./does-not-exist.xml}'}\n");
        Files.writeString(fixture.root.resolve("tools/broken.yaml"),"schemaVersion: [invalid tool definition\n");
        String unrelatedName="unrelated-report-baseline.txt";
        Files.write(fixture.root.resolve(unrelatedName),new byte[2*1024*1024]);
        Path nativeCase=Files.createDirectories(fixture.root.resolve("testcase/native-simple"));
        Files.writeString(nativeCase.resolve("testcase.yaml"),
                "schemaVersion: att-testcase/v1\nid: native.simple\nname: Native simple\n"
                        +"description: Selected Native Case\nflow: simple.flow.v1\n"
                        +"dataSource:\n  type: inline\n  records: [{recordId: C1, data: {}}]\n");
        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            var runDefinition=ServerRuntime.JSON.createObjectNode();
            runDefinition.put("schemaVersion",RunDefinition.NATIVE_CASE_VERSION);runDefinition.put("executionType","run");
            runDefinition.put("packageId","p");runDefinition.put("environment","SIT");
            runDefinition.putObject("options").put("debug",false).put("failFast",false);
            var target=runDefinition.putObject("target");
            target.put("type","nativeCase");target.put("definitionId","native.simple");
            target.putObject("selection").putArray("resolvedCaseIds").add("C1");
            Map<String,Object> draft=runtime.createRunDraft(runDefinition,"alice");
            assertNotNull(draft.get("draftId"),draft.toString());
            String id=String.valueOf(runtime.submitRunDraft(submit(String.valueOf(draft.get("draftId"))),"alice","alice").get("jobId"));
            await(runtime,id);
            assertEquals("PASS",runtime.jobRecord(id).get("status"),runtime.resultRecord(id).toString());
            Map<?,?> provenance=(Map<?,?>)runtime.jobRecord(id).get("sourceProvenance");
            assertTrue(((List<?>)provenance.get("dependencyClosure")).stream().filter(Map.class::isInstance)
                    .map(value->(Map<?,?>)value)
                    .anyMatch(value->"FILE".equals(String.valueOf(value.get("kind")))
                            &&"files/value.txt".equals(String.valueOf(value.get("canonicalPath")))));
            assertTrue(((List<?>)provenance.get("dependencyClosure")).stream().filter(Map.class::isInstance)
                    .map(value->(Map<?,?>)value)
                    .noneMatch(value->"FILE".equals(String.valueOf(value.get("kind")))
                            &&String.valueOf(value.get("canonicalPath")).contains("does-not-exist")));
            if(jobUsesOwnedV4Source(runtime,id)) {
                Map<String,Object> sourceIdentity=runtime.store.privateJobSourceIdentity(id);
                assertTrue(String.valueOf(sourceIdentity.get("sourceInventoryDigest")).matches("[a-f0-9]{64}"),
                        String.valueOf(sourceIdentity));
                awaitArtifactReady(runtime,id);
                assertFalse(Files.exists(ServerConfig.load(fixture.server).dataDir.resolve("jobs")
                        .resolve(id).resolve("source"),java.nio.file.LinkOption.NOFOLLOW_LINKS),
                        "Published v4 artifacts reclaim the per-Job Package and Config source tree");
                assertTrue(Files.isRegularFile(runtime.artifactArchivePath(id)));
                assertFalse(new JobSourceClosureStore(ServerConfig.load(fixture.server).dataDir)
                        .hasOwner(JobSourceClosureStore.JOB_OWNER_PREFIX+id),
                        "New v4 Jobs must not create a duplicate legacy source archive");
            } else {
                JobSourceClosureStore.SourceSnapshot snapshot=new JobSourceClosureStore(
                        ServerConfig.load(fixture.server).dataDir).snapshotForOwner(JobSourceClosureStore.JOB_OWNER_PREFIX+id);
                try(java.util.zip.ZipFile archive=new java.util.zip.ZipFile(snapshot.archivePath.toFile())) {
                    assertNotNull(archive.getEntry("package/testcase/native-simple/testcase.yaml"));
                    assertNotNull(archive.getEntry("package/templates/flows/simple/flow.yaml"));
                    assertNull(archive.getEntry("package/templates/flows/broken/flow.yaml"));
                    assertNull(archive.getEntry("package/tools/broken.yaml"));
                    assertNull(archive.getEntry("package/"+unrelatedName));
                }
            }
        }
    }

    @Test void nativeRunUsesPackageManifestFlowRoot() throws Exception {
        Fixture fixture=fixture();
        Files.writeString(fixture.root.resolve("package.yaml"),"schemaVersion: att-package/v2\n"
                +"resources:\n  flowRoot: custom-flows\ntestdata:\n  descriptors: [testdata/base.yaml]\n"
                +"  environments:\n    SIT: [testdata/sit.yaml]\n");
        Path custom=Files.createDirectories(fixture.root.resolve("custom-flows/custom"));
        Files.writeString(custom.resolve("payload.xml"),"<custom/>\n");
        Files.writeString(custom.resolve("flow.yaml"),"schemaVersion: att-flow/v3.6\nid: custom.flow.v1\nname: Custom\n"
                +"description: Manifest Flow root fixture\nactions:\n  body: {type: log, message: '&{./payload.xml}'}\n");
        Path nativeCase=Files.createDirectories(fixture.root.resolve("testcase/native-custom"));
        Files.writeString(nativeCase.resolve("testcase.yaml"),
                "schemaVersion: att-testcase/v1\nid: native.custom\nname: Native custom root\n"
                        +"description: Uses Package Manifest flowRoot\nflow: custom.flow.v1\n"
                        +"dataSource:\n  type: inline\n  records: [{recordId: C1, data: {}}]\n");
        ServerConfig serverConfig=ServerConfig.load(fixture.server);
        att.config.FrameworkConfig framework=new att.config.FrameworkConfigLoader().loadDiscovery(
                serverConfig.runtimeConfigPath,ServerConfig.runtimeConfigRoot(serverConfig.runtimeConfigPath),
                fixture.root,"SIT");
        assertEquals(Path.of("custom-flows"),framework.flowRoot());
        Path schema=att.validation.SchemaFiles.resolve(fixture.root,"att-testcase-v1.schema.json");
        att.testcase.TestCaseDefinitionResolver resolver=new att.testcase.TestCaseDefinitionResolver(schema);
        assertThrows(Exception.class,()->resolver.resolve(nativeCase.resolve("testcase.yaml"),"p",fixture.root,
                att.flow.PackageFlowRoots.DEFAULT_FLOW_ROOT,framework.templatesRoot(),
                att.testcase.TestCaseDefinitionResolver.Options.defaults()),
                "Default flows/ must not resolve a Native Case that lives only under resources.flowRoot");
        assertEquals("custom.flow.v1",resolver.resolve(nativeCase.resolve("testcase.yaml"),"p",fixture.root,
                framework.flowRoot(),framework.templatesRoot(),
                att.testcase.TestCaseDefinitionResolver.Options.defaults()).definition().flowId());
        att.validation.SourceCandidateValidator.ExecutionFileRoot root=att.validation.ExecutionSourceClosureResolver.nativeDefinitionFlowRoot(
                "p",fixture.root,framework,"testcase/native-custom/testcase.yaml");
        assertEquals("flow",root.type);
        assertEquals("custom.flow.v1",root.id);
        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            var runDefinition=ServerRuntime.JSON.createObjectNode();
            runDefinition.put("schemaVersion",RunDefinition.NATIVE_CASE_VERSION);runDefinition.put("executionType","run");
            runDefinition.put("packageId","p");runDefinition.put("environment","SIT");
            runDefinition.putObject("options").put("debug",false).put("failFast",false);
            var target=runDefinition.putObject("target");
            target.put("type","nativeCase");target.put("definitionId","native.custom");
            target.putObject("selection").putArray("resolvedCaseIds").add("C1");
            Map<String,Object> draft=runtime.createRunDraft(runDefinition,"alice");
            assertNotNull(draft.get("draftId"),draft.toString());
            String id=String.valueOf(runtime.submitRunDraft(submit(String.valueOf(draft.get("draftId"))),"alice","alice").get("jobId"));
            await(runtime,id);
            assertEquals("PASS",runtime.jobRecord(id).get("status"),runtime.resultRecord(id).toString());
            Map<?,?> provenance=(Map<?,?>)runtime.jobRecord(id).get("sourceProvenance");
            assertTrue(((List<?>)provenance.get("dependencyClosure")).stream().filter(Map.class::isInstance)
                    .map(value->(Map<?,?>)value)
                    .anyMatch(value->"FILE".equals(String.valueOf(value.get("kind")))
                            &&"custom-flows/custom/payload.xml".equals(String.valueOf(value.get("canonicalPath")))),
                    provenance.toString());
        }
    }

    @Test void legacyRetainedExecutionSpecV1StillParses() throws Exception {
        var legacy=ServerRuntime.JSON.createObjectNode();legacy.put("schemaVersion","att-job-execution/v1");
        legacy.put("revisionPolicy","reject-package-changes");legacy.put("revision","a".repeat(64));
        var definition=legacy.putObject("definition");definition.put("executionType","load");definition.put("packageId","p");definition.putObject("scenario").put("schemaVersion","att-load/v1.9");
        JobExecutionSpec parsed=JobExecutionSpec.parse(ServerRuntime.JSON.writeValueAsString(legacy));
        assertEquals("att-job-execution/v1",parsed.value.path("schemaVersion").asText());assertEquals("p",parsed.definition().path("packageId").asText());
    }
    private static void await(ServerRuntime runtime,String id) throws Exception {
        Instant deadline=Instant.now().plusSeconds(30);
        while(Instant.now().isBefore(deadline)) {
            String status=String.valueOf(runtime.jobRecord(id).get("status"));
            if(List.of("PASS","FAIL","ERROR","INVALID","CANCELLED").contains(status)){assertNotEquals("ERROR",status,runtime.resultRecord(id).toString());return;}
            Thread.sleep(25);
        }
        fail("Job did not finish: "+id);
    }
    private static void awaitArtifactReady(ServerRuntime runtime,String id) throws Exception {
        Instant deadline=Instant.now().plusSeconds(30);
        while(Instant.now().isBefore(deadline)) {
            if("READY".equals(runtime.artifactOverview(id).archiveStatus()))return;
            Thread.sleep(25);
        }
        Path statusFile=runtime.artifactArchivePath(id).resolveSibling("archive-status.json");
        String status=Files.isRegularFile(statusFile)?Files.readString(statusFile):"missing";
        att.server.api.ArtifactArchiveMetrics metrics=runtime.store.archiveMetrics(id);
        fail("Job artifact archive did not become READY: "+id+" status="+status+" metrics="
                +(metrics==null?"missing":metrics.outcome+"/"+metrics.failurePhase+"/"+metrics.failureReason));
    }
    private static Map<String,String> legacyPinStoreState(Path... sourceRoots) throws Exception {
        java.util.TreeMap<String,String> state=new java.util.TreeMap<>();
        for(Path sourceRoot:sourceRoots) {
            Path parent=sourceRoot.getParent();
            if(parent==null||!Files.isDirectory(parent))continue;
            String prefix="."+sourceRoot.getFileName()+".att-source-revisions-";
            List<Path> stores;
            try(var siblings=Files.list(parent)) {
                stores=siblings.filter(path->path.getFileName().toString().startsWith(prefix))
                        .collect(java.util.stream.Collectors.toList());
            }
            for(Path store:stores)try(var entries=Files.walk(store)) {
                for(java.util.Iterator<Path> iterator=entries.iterator();iterator.hasNext();) {
                    Path path=iterator.next();
                    String key=store.getFileName()+"/"+store.relativize(path).toString();
                    if(Files.isSymbolicLink(path))state.put(key,"symlink");
                    else if(Files.isDirectory(path))state.put(key,"directory");
                    else state.put(key,java.util.Base64.getEncoder().encodeToString(Files.readAllBytes(path)));
                }
            }
        }
        return java.util.Collections.unmodifiableMap(state);
    }
    private static void awaitJobSourceReclaimed(Path jobDirectory) throws Exception {
        Instant deadline=Instant.now().plusSeconds(30);
        while(Instant.now().isBefore(deadline)) {
            if(!Files.exists(jobDirectory.resolve("source"),java.nio.file.LinkOption.NOFOLLOW_LINKS))return;
            Thread.sleep(25);
        }
        fail("Terminal Job source tree was not reclaimed after archive publication: "+jobDirectory.getFileName());
    }
    private static void awaitTerminal(ServerRuntime runtime,String id) throws Exception {
        Instant deadline=Instant.now().plusSeconds(30);
        while(Instant.now().isBefore(deadline)) {
            if(List.of("PASS","FAIL","ERROR","INVALID","CANCELLED").contains(String.valueOf(runtime.jobRecord(id).get("status"))))return;
            Thread.sleep(25);
        }
        fail("Job did not reach a terminal state: "+id);
    }
    private static void awaitRunning(ServerRuntime runtime,String id) throws Exception {
        Instant deadline=Instant.now().plusSeconds(30);
        while(Instant.now().isBefore(deadline)) {
            String status=String.valueOf(runtime.jobRecord(id).get("status"));
            if("RUNNING".equals(status))return;
            if(List.of("PASS","FAIL","ERROR","INVALID","CANCELLED").contains(status))
                fail("Job finished before the source edit: "+id+" status="+status);
            Thread.sleep(25);
        }
        fail("Job did not start before the source edit: "+id);
    }
    private static Map<String,Object> awaitSutMetrics(ServerRuntime runtime,String id) throws Exception {
        Instant deadline=Instant.now().plusSeconds(30);
        while(Instant.now().isBefore(deadline)) {
            Map<String,Object> manifest=runtime.sutMetrics.collectionStatus(id);
            if(List.of("READY","PARTIAL","UNAVAILABLE","FAILED","DISABLED").contains(manifest.get("state")))return manifest;
            Thread.sleep(25);
        }
        fail("SUT Metrics collection did not finish: "+id);
        return Map.of();
    }

    @Test void acceptedRunningAndQueuedJobsKeepPackagePinnedAcrossSourceRefresh() throws Exception {
        Fixture fixture=fixture();String runningId,queuedId,newId;Path packageA,configA,packageB,configB;boolean jobOwnedV4;
        Path template=fixture.root.resolve("templates/SNAPSHOT/template.yaml");
        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            JsonNode loadScenario=ServerRuntime.JSON.valueToTree(Map.of("schemaVersion","att-load/v1.6","workloads",List.of(
                    Map.of("id","hold-a","target",Map.of("type","template","id","SNAPSHOT"),"load",Map.of("users",1,"duration","8s"),
                            "execution",Map.of("thinkTime","500ms")))));
            var loadInput=ServerRuntime.JSON.createObjectNode();loadInput.put("packageId","p");loadInput.put("environment","SIT");loadInput.set("scenario",loadScenario);
            Map<String,Object> loadDraft=runtime.createAdvancedLoadDraft(loadInput,"alice");
            runningId=String.valueOf(runtime.submitAdvancedLoadDraft(submit(String.valueOf(loadDraft.get("draftId"))),"alice").get("jobId"));
            awaitRunning(runtime,runningId);
            Job running=runtime.jobs.get(runningId);assertNotNull(running);
            assertExecutionRevisionAliases(running);
            jobOwnedV4=WorkerRequest.JOB_OWNED_SOURCE_PROTOCOL.equals(running.request.protocolVersion);
            packageA=acceptedPackageRoot(running);configA=acceptedConfigPath(running);

            var runDefinition=ServerRuntime.JSON.createObjectNode();runDefinition.put("schemaVersion",RunDefinition.VERSION);runDefinition.put("executionType","run");runDefinition.put("packageId","p");runDefinition.put("environment","SIT");
            runDefinition.putObject("options").put("debug",true);runDefinition.putObject("target").put("type","template").put("id","SNAPSHOT");runDefinition.putObject("input");
            Map<String,Object> queuedDraft=runtime.createRunDraft(runDefinition,"alice");
            queuedId=String.valueOf(runtime.submitRunDraft(submit(String.valueOf(queuedDraft.get("draftId"))),"alice","alice").get("jobId"));
            Job queued=runtime.jobs.get(queuedId);assertNotNull(queued);
            assertExecutionRevisionAliases(queued);
            assertEquals("QUEUED",queued.status,"The second accepted Job waits behind the running LOAD Worker");
            Path queuedPackage=acceptedPackageRoot(queued),queuedConfig=acceptedConfigPath(queued);
            if(WorkerRequest.JOB_OWNED_SOURCE_PROTOCOL.equals(queued.request.protocolVersion)) {
                assertNotEquals(packageA,queuedPackage,"Each v4 Job owns a separate captured tree");
                assertNotEquals(configA,queuedConfig,"Each v4 Job owns a separate projected Config");
                assertEquals(Files.readString(configA),Files.readString(queuedConfig));
            } else {
                assertEquals(packageA,queuedPackage);assertEquals(configA,queuedConfig);
            }
            assertAcceptedFileClosure(runtime.jobRecord(runningId),
                    WorkerRequest.JOB_OWNED_SOURCE_PROTOCOL.equals(runtime.jobs.get(runningId).request.protocolVersion));
            assertAcceptedFileClosure(runtime.jobRecord(queuedId),
                    WorkerRequest.JOB_OWNED_SOURCE_PROTOCOL.equals(runtime.jobs.get(queuedId).request.protocolVersion));

            Files.writeString(fixture.root.resolve("files/value.txt"),"&{owner-mutated-after-acceptance}");
            Files.writeString(template,"schemaVersion: att-template/v3.6\nname: SNAPSHOT\ndescription: Package B assertion fixture\nactions:\n  show: {type: log, message: '&{../../files/value.txt}'}\n");
            Files.writeString(fixture.root.resolve("files/value.txt"),"new-B");
            runtime.packageRoot("p");
            Map<String,Object> newDraft=runtime.createRunDraft(runDefinition,"alice");
            newId=String.valueOf(runtime.submitRunDraft(submit(String.valueOf(newDraft.get("draftId"))),"alice","alice").get("jobId"));
            Job newJob=runtime.jobs.get(newId);assertNotNull(newJob);
            packageB=acceptedPackageRoot(newJob);configB=acceptedConfigPath(newJob);
            if(WorkerRequest.JOB_OWNED_SOURCE_PROTOCOL.equals(newJob.request.protocolVersion)) {
                assertNotEquals(packageA,packageB);assertNotEquals(configA,configB);
                assertEquals(Files.readString(configA),Files.readString(configB));
            } else {
                assertNotEquals(packageA,packageB);assertEquals(configA,configB);
            }
            assertTrue(Files.readString(packageA.resolve("templates/SNAPSHOT/template.yaml")).contains("files/value.txt"));
            assertEquals("once",Files.readString(packageA.resolve("files/value.txt")));
            assertTrue(Files.readString(packageB.resolve("templates/SNAPSHOT/template.yaml")).contains("type: log"));
            assertEquals("new-B",Files.readString(packageB.resolve("files/value.txt")));
            if(WorkerRequest.JOB_OWNED_SOURCE_PROTOCOL.equals(running.request.protocolVersion)) {
                assertEquals(running.request.expectedExecutionRevisionDigest,queued.request.expectedExecutionRevisionDigest);
                assertNotEquals(running.request.expectedExecutionRevisionDigest,newJob.request.expectedExecutionRevisionDigest,
                        "A new Job captures the refreshed Package bytes");
            }

            await(runtime,runningId);await(runtime,queuedId);await(runtime,newId);
            assertEquals("PASS",runtime.jobRecord(runningId).get("status"),runtime.resultRecord(runningId).toString());
            assertEquals("PASS",runtime.jobRecord(queuedId).get("status"),runtime.resultRecord(queuedId).toString());
            assertEquals("PASS",runtime.jobRecord(newId).get("status"),runtime.resultRecord(newId).toString());
            awaitArtifactReady(runtime,runningId);awaitArtifactReady(runtime,queuedId);awaitArtifactReady(runtime,newId);
            Path jobsDirectory=ServerConfig.load(fixture.server).dataDir.resolve("jobs");
            String runningEvents=Files.readString(jobsDirectory.resolve(runningId).resolve("events.jsonl"));
            String queuedEvents=Files.readString(jobsDirectory.resolve(queuedId).resolve("events.jsonl"));
            String newEvents=Files.readString(jobsDirectory.resolve(newId).resolve("events.jsonl"));
            assertTrue(runningEvents.contains("LOAD_START"),"The accepted running LOAD must execute");
            assertTrue(queuedEvents.contains("once"),queuedEvents);
            assertTrue(newEvents.contains("new-B"),newEvents);
            assertFalse(runningEvents.contains("owner-mutated-after-acceptance"),"The running LOAD must not read changed source bytes");
            assertFalse(queuedEvents.contains("owner-mutated-after-acceptance"),"The queued RUN must not read changed source bytes");
            if(WorkerRequest.JOB_OWNED_SOURCE_PROTOCOL.equals(running.request.protocolVersion)) {
                assertEquals(sourceRevision(runtime,runningId,"configSource"),sourceRevision(runtime,queuedId,"configSource"));
                assertEquals(sourceRevision(runtime,runningId,"configSource"),sourceRevision(runtime,newId,"configSource"));
            } else {
                assertEquals(sourceRevision(runtime,runningId,"businessSource"),sourceRevision(runtime,queuedId,"businessSource"));
                assertNotEquals(sourceRevision(runtime,runningId,"businessSource"),sourceRevision(runtime,newId,"businessSource"));
                assertEquals(sourceRevision(runtime,runningId,"configSource"),sourceRevision(runtime,queuedId,"configSource"));
                assertEquals(sourceRevision(runtime,runningId,"configSource"),sourceRevision(runtime,newId,"configSource"));
            }
        }
        try(ServerRuntime restarted=fixture.open()) {
            if(jobOwnedV4) {
                assertEquals(Boolean.FALSE,restarted.jobRecord(runningId).get("sourceSnapshotAvailable"),
                        "Completed v4 Jobs retain identity metadata and artifacts, then reclaim source trees");
                assertEquals(Boolean.FALSE,restarted.jobRecord(queuedId).get("sourceSnapshotAvailable"));
                assertFalse(Files.exists(ServerConfig.load(fixture.server).dataDir.resolve("jobs")
                        .resolve(runningId).resolve("source"),java.nio.file.LinkOption.NOFOLLOW_LINKS));
                assertFalse(Files.exists(ServerConfig.load(fixture.server).dataDir.resolve("jobs")
                        .resolve(queuedId).resolve("source"),java.nio.file.LinkOption.NOFOLLOW_LINKS));
                assertTrue(Files.isRegularFile(restarted.artifactArchivePath(runningId)));
                assertTrue(Files.isRegularFile(restarted.artifactArchivePath(queuedId)));
            } else {
                assertEquals(true,restarted.jobRecord(runningId).get("sourceSnapshotAvailable"));
                assertEquals(true,restarted.jobRecord(queuedId).get("sourceSnapshotAvailable"));
            }
            assertNotNull(restarted.jobReplay(runningId,"alice").get("sourceProvenance"));
            assertNotNull(restarted.jobReplay(queuedId,"alice").get("sourceProvenance"));
            assertEquals("PASS",restarted.jobRecord(runningId).get("status"));
            if(!jobOwnedV4) {
                JobSourceClosureStore closures=new JobSourceClosureStore(ServerConfig.load(fixture.server).dataDir);
                JobSourceClosureStore.SourceSnapshot accepted=closures.snapshotForOwner(
                        JobSourceClosureStore.JOB_OWNER_PREFIX+runningId);
                Files.write(accepted.archivePath,new byte[]{1,2,3});
                Map<String,Object> unavailable=restarted.jobRecord(runningId);
                assertEquals(Boolean.FALSE,unavailable.get("sourceSnapshotAvailable"));
                Map<?,?> provenance=(Map<?,?>)unavailable.get("sourceProvenance");
                assertEquals("UNAVAILABLE",provenance.get("snapshotState"));
                assertNotNull(provenance.get("requiredAction"));
            }
        }
    }

    @Test void acceptedJobsAndSchedulesStayPinnedAcrossPackageSourceRefresh() throws Exception {
        Fixture fixture=fixture();
        Path holdDirectory=Files.createDirectories(Path.of("target/shared-refresh-hold-"+UUID.randomUUID())
                .toAbsolutePath().normalize());
        Path releaseGate=holdDirectory.resolve("release.go");
        Path holdScript=holdDirectory.resolve("hold.sh");
        Files.writeString(holdScript,"#!/bin/bash\nset -eu\nrelease=\"$1\"\n"
                +"touch \"$ATT_CASE_OUTPUT_DIR/shared-refresh-ready\"\ndeadline=$((SECONDS+120))\n"
                +"while [ ! -f \"$release\" ]; do\n"
                +"  if [ \"$SECONDS\" -ge \"$deadline\" ]; then echo \"hold fence timed out\" >&2; exit 1; fi\n"
                +"  sleep 0.05\ndone\necho released\n");
        holdScript.toFile().setExecutable(true);
        Files.writeString(fixture.root.resolve("tools/hold.yaml"),
                "schemaVersion: att-tool/v1\nid: hold\nname: Hold\ndescription: Hold the LOAD Worker until the test releases it\n"
                        +"command: ["+ServerRuntimeTestSupport.yaml(holdScript)+", "
                        +ServerRuntimeTestSupport.yaml(releaseGate)+"]\n"
                        +"stdoutFormat: text\ntimeoutMs: 130000\narguments: {}\n");
        Files.writeString(Files.createDirectories(fixture.root.resolve("templates/HOLD_THEN_LOG")).resolve("template.yaml"),
                "schemaVersion: att-template/v3.6\nname: HOLD_THEN_LOG\n"
                        +"description: Hold across Package refresh then log the pinned files/value.txt\nactions:\n"
                        +"  hold:\n    type: tool\n    call: '#{hold()}'\n    timeoutMs: 130000\n"
                        +"  show: {type: log, message: '&{../../files/value.txt}'}\n");
        String runningId,queuedId,newId,scheduleId,pinnedScheduleRevision;
        Path packageA,configA,packageB,configB;boolean jobOwnedV4;
        try(ServerRuntime runtime=fixture.open()) {
            try {
                users(runtime);
                var runDefinition=ServerRuntime.JSON.createObjectNode();
                runDefinition.put("schemaVersion",RunDefinition.VERSION);
                runDefinition.put("executionType","run");
                runDefinition.put("packageId","p");
                runDefinition.put("environment","SIT");
                runDefinition.putObject("options").put("debug",true);
                runDefinition.putObject("target").put("type","template").put("id","SNAPSHOT");
                runDefinition.putObject("input");

                Map<String,Object> scheduleDraft=runtime.createRunDraft(runDefinition,"alice");
                LoadSchedule schedule=runtime.createLoadSchedule(ServerRuntime.JSON.valueToTree(Map.of(
                        "name","Package refresh schedule","executionType","run","packageId","p","environment","SIT",
                        "draftId",scheduleDraft.get("draftId"),"timezone","UTC","cron","0 2 * * *","enabled",true)),"alice");
                scheduleId=schedule.id;
                pinnedScheduleRevision=schedule.expectedRevisionDigest;
                assertNotNull(pinnedScheduleRevision);

                JsonNode loadScenario=ServerRuntime.JSON.valueToTree(Map.of(
                        "schemaVersion","att-load/v1.6",
                        "evidence",Map.of("mode","all"),
                        "workloads",List.of(Map.of("id","hold-shared","target",Map.of("type","template","id","HOLD_THEN_LOG"),
                                "load",Map.of("users",1,"duration","1s")))));
                var loadInput=ServerRuntime.JSON.createObjectNode();
                loadInput.put("packageId","p");
                loadInput.put("environment","SIT");
                loadInput.set("scenario",loadScenario);
                Map<String,Object> loadDraft=runtime.createAdvancedLoadDraft(loadInput,"alice");
                runningId=String.valueOf(runtime.submitAdvancedLoadDraft(
                        submit(String.valueOf(loadDraft.get("draftId"))),"alice").get("jobId"));
                awaitRunning(runtime,runningId);
                awaitOutputMarker(runtime.outputDirectoryForJob(runningId),"shared-refresh-ready",
                        "Hold Tool did not enter the fence before Package refresh");

                Job running=runtime.jobs.get(runningId);
                assertNotNull(running);
                jobOwnedV4=WorkerRequest.JOB_OWNED_SOURCE_PROTOCOL.equals(running.request.protocolVersion);
                packageA=acceptedPackageRoot(running);configA=acceptedConfigPath(running);
                String runningPackageRevision=jobOwnedV4?running.request.expectedExecutionRevisionDigest
                        :sourceRevision(runtime,runningId,"packageSourceRevision");
                String runningBusinessRevision=jobOwnedV4?null:sourceRevision(runtime,runningId,"businessSource");
                String runningConfigRevision=sourceRevision(runtime,runningId,"configSource");

                Map<String,Object> queuedDraft=runtime.createRunDraft(runDefinition,"alice");
                queuedId=String.valueOf(runtime.submitRunDraft(
                        submit(String.valueOf(queuedDraft.get("draftId"))),"alice","alice").get("jobId"));
                Job queued=runtime.jobs.get(queuedId);assertNotNull(queued);
                assertEquals("QUEUED",queued.status);
                Path queuedPackage=acceptedPackageRoot(queued),queuedConfig=acceptedConfigPath(queued);
                if(jobOwnedV4) {
                    assertNotEquals(packageA,queuedPackage,"Each v4 Job owns a distinct captured tree");
                    assertNotEquals(configA,queuedConfig,"Each v4 Job owns a distinct Config projection");
                    assertEquals(Files.readString(configA),Files.readString(queuedConfig));
                    assertEquals(runningPackageRevision,queued.request.expectedExecutionRevisionDigest);
                } else {
                    assertEquals(packageA,queuedPackage);assertEquals(configA,queuedConfig);
                    assertEquals(runningPackageRevision,sourceRevision(runtime,queuedId,"packageSourceRevision"));
                }

                Files.writeString(fixture.root.resolve("files/value.txt"),"package-refresh-B\n");
                runtime.packageRoot("p");
                assertEquals("package-refresh-B\n",Files.readString(fixture.root.resolve("files/value.txt")));
                assertEquals("RUNNING",runtime.jobs.get(runningId).status,
                        "Refreshing the registered Package must not wait for the held LOAD.");
                assertEquals("QUEUED",runtime.jobs.get(queuedId).status,
                        "Refreshing the Package must not admit the queued RUN early.");

                assertEquals(runningConfigRevision,sourceRevision(runtime,runningId,"configSource"));
                if(jobOwnedV4) {
                    assertEquals(packageA,acceptedPackageRoot(runtime.jobs.get(runningId)));
                    assertEquals(configA,acceptedConfigPath(runtime.jobs.get(runningId)));
                    assertEquals(queuedPackage,acceptedPackageRoot(runtime.jobs.get(queuedId)));
                    assertEquals(queuedConfig,acceptedConfigPath(runtime.jobs.get(queuedId)));
                    assertEquals(runningPackageRevision,runtime.jobs.get(runningId).request.expectedExecutionRevisionDigest);
                    assertEquals(runningPackageRevision,runtime.jobs.get(queuedId).request.expectedExecutionRevisionDigest);
                } else {
                    assertEquals(packageA,acceptedPackageRoot(runtime.jobs.get(runningId)));
                    assertEquals(configA,acceptedConfigPath(runtime.jobs.get(runningId)));
                    assertEquals(packageA,acceptedPackageRoot(runtime.jobs.get(queuedId)));
                    assertEquals(configA,acceptedConfigPath(runtime.jobs.get(queuedId)));
                    assertEquals(runningPackageRevision,sourceRevision(runtime,runningId,"packageSourceRevision"));
                    assertEquals(runningBusinessRevision,sourceRevision(runtime,runningId,"businessSource"));
                    assertEquals(runningPackageRevision,sourceRevision(runtime,queuedId,"packageSourceRevision"));
                }

                LoadSchedule afterRefresh=runtime.loadSchedule(scheduleId);
                assertEquals(pinnedScheduleRevision,afterRefresh.expectedRevisionDigest,
                        "A Package refresh must not rewrite a Schedule's pinned expected revision.");
                assertEquals("package-revision-changed",afterRefresh.sourceStatus);
                Map<String,Object> blockedSchedule=runtime.triggerLoadSchedule(scheduleId,"alice");
                assertEquals("package-revision-changed",blockedSchedule.get("reason"));
                assertNull(blockedSchedule.get("jobId"));
                assertEquals(pinnedScheduleRevision,runtime.loadSchedule(scheduleId).expectedRevisionDigest);
                assertEquals("once",Files.readString(packageA.resolve("files/value.txt")).trim(),
                        "Accepted Jobs retain their original Package bytes.");

                // Admit the refreshed-source Job while the synthetic LOAD still holds the
                // Worker slot. This keeps the per-Job v4 tree available for inspection before
                // successful artifact publication reclaims it.
                Map<String,Object> newDraft=runtime.createRunDraft(runDefinition,"alice");
                newId=String.valueOf(runtime.submitRunDraft(
                        submit(String.valueOf(newDraft.get("draftId"))),"alice","alice").get("jobId"));
                Job newJob=runtime.jobs.get(newId);
                assertNotNull(newJob);
                assertEquals("QUEUED",newJob.status);
                packageB=acceptedPackageRoot(newJob);
                assertNotEquals(packageA,packageB,"A Job admitted after refresh must use the current Package revision.");
                configB=acceptedConfigPath(newJob);
                if(jobOwnedV4) {
                    assertNotEquals(configA,configB,"Each Job owns an independent Config projection");
                    assertEquals(Files.readString(configA),Files.readString(configB),
                            "The Package refresh must not silently replace Central Config.");
                    assertNotEquals(runningPackageRevision,newJob.request.expectedExecutionRevisionDigest,
                            "A new Job must capture the refreshed Package bytes.");
                } else assertEquals(configA,configB,"The Package refresh must not silently replace Central Config.");
                assertEquals("package-refresh-B\n",Files.readString(packageB.resolve("files/value.txt")));

                Files.writeString(releaseGate,"go");
                await(runtime,runningId);
                assertEquals("PASS",runtime.jobRecord(runningId).get("status"),runtime.resultRecord(runningId).toString());
                JsonNode runningResult=(JsonNode)runtime.resultRecord(runningId).get("result");
                assertTrue(runningResult.path("summary").path("metrics").path("completed").asLong()>0,
                        "The held LOAD must complete at least one iteration after release: "+runningResult);
                String runningCaseLogText=awaitCaseLogText(runtime,runningId);
                assertTrue(runningCaseLogText.contains("once"),runningCaseLogText);
                assertFalse(runningCaseLogText.contains("package-refresh-B"),runningCaseLogText);

                await(runtime,queuedId);
                assertEquals("PASS",runtime.jobRecord(queuedId).get("status"),runtime.resultRecord(queuedId).toString());
                Path jobsDirectory=ServerConfig.load(fixture.server).dataDir.resolve("jobs");
                String queuedEvents=Files.readString(jobsDirectory.resolve(queuedId).resolve("events.jsonl"));
                assertTrue(queuedEvents.contains("once"),queuedEvents);
                assertFalse(queuedEvents.contains("package-refresh-B"),queuedEvents);

                await(runtime,newId);
                assertEquals("PASS",runtime.jobRecord(newId).get("status"),runtime.resultRecord(newId).toString());
                String newEvents=Files.readString(jobsDirectory.resolve(newId).resolve("events.jsonl"));
                assertTrue(newEvents.contains("package-refresh-B"),newEvents);
                assertEquals(pinnedScheduleRevision,runtime.loadSchedule(scheduleId).expectedRevisionDigest);
            } finally {
                Files.writeString(releaseGate,"go");
            }
        }
    }

    private static void awaitOutputMarker(Path outputDirectory,String fileName,String failureMessage) throws Exception {
        Instant deadline=Instant.now().plusSeconds(30);
        while(Instant.now().isBefore(deadline)) {
            if(Files.isDirectory(outputDirectory)) {
                try(var paths=Files.walk(outputDirectory)) {
                    if(paths.anyMatch(path->fileName.equals(path.getFileName().toString())&&Files.isRegularFile(path)))
                        return;
                }
            }
            Thread.sleep(25);
        }
        fail(failureMessage+": "+outputDirectory+"/**/"+fileName);
    }

    private static String awaitCaseLogText(ServerRuntime runtime,String jobId) throws Exception {
        Instant deadline=Instant.now().plusSeconds(30);
        while(Instant.now().isBefore(deadline)) {
            Path found=findCaseLog(runtime.outputDirectoryForJob(jobId));
            if(found!=null)return Files.readString(found);
            Path archive=runtime.artifactArchivePath(jobId);
            if(Files.isRegularFile(archive)) {
                try(ZipFile zip=new ZipFile(archive.toFile())) {
                    var entries=zip.entries();
                    while(entries.hasMoreElements()) {
                        ZipEntry entry=entries.nextElement();
                        if(entry.isDirectory())continue;
                        if(!entry.getName().endsWith("/case.log")&&!"case.log".equals(entry.getName()))continue;
                        try(InputStream in=zip.getInputStream(entry)) {
                            return new String(in.readAllBytes(),StandardCharsets.UTF_8);
                        }
                    }
                }
            }
            Thread.sleep(25);
        }
        fail("Retained LOAD sample case.log is required for RUNNING source evidence: "+jobId);
        return "";
    }

    private static Path findCaseLog(Path outputDirectory) throws Exception {
        if(!Files.isDirectory(outputDirectory))return null;
        try(var paths=Files.walk(outputDirectory)) {
            return paths.filter(path->"case.log".equals(path.getFileName().toString())&&Files.isRegularFile(path))
                    .findFirst().orElse(null);
        } catch(java.io.UncheckedIOException reclaimedDuringRead) {
            return null;
        }
    }

    @Test void acceptedLoadSurvivesPackageRepointRemovalAndSelectedScenarioTestdataDeletion() throws Exception {
        Fixture fixture=fixture(3);
        Path acceptedScenario=fixture.root.resolve("load/snapshot.yaml");
        Path selectedOverlay=fixture.root.resolve("testdata/scenario-overlay.yaml");
        Files.writeString(selectedOverlay,"schemaVersion: att-testdata/v1.0\nid: scenarioAccounts\nrecords: [{currency: PRIVATE-ACCEPTED-VALUE}]\n");
        Files.writeString(acceptedScenario,"schemaVersion: att-load/v1.6\n"
                +"testdata: [testdata/scenario-overlay.yaml]\nworkloads:\n"
                +"  - id: accepted-overlay\n    target: {type: template, id: SIMPLE}\n"
                +"    inputs: {currency: '@{scenarioAccounts.currency}'}\n    load: {users: 1, duration: 1s}\n");
        Files.writeString(fixture.root.resolve("load/hold.yaml"),"schemaVersion: att-load/v1.6\nworkloads:\n"
                +"  - id: hold-registry-change\n    target: {type: template, id: SIMPLE}\n    load: {users: 1, duration: 8s}\n");
        Path replacement=Files.createDirectories(temp.resolve("replacement-package"));
        Files.createDirectories(replacement.resolve("templates/B_ONLY"));Files.createDirectories(replacement.resolve("load"));
        Files.writeString(replacement.resolve("package.yaml"),"schemaVersion: att-package/v1\n");
        Files.writeString(replacement.resolve("templates/B_ONLY/template.yaml"),"schemaVersion: att-template/v3.6\nname: B_ONLY\n"
                +"description: Repointed Package fixture\nactions:\n  show: {type: log, message: package-B}\n");
        Files.writeString(replacement.resolve("load/smoke.yaml"),"schemaVersion: att-load/v1.6\nworkloads:\n"
                +"  - id: package-b\n    target: {type: template, id: B_ONLY}\n    load: {users: 1, duration: 1s}\n");

        String runningId,acceptedAId,acceptedBId;
        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            runningId=String.valueOf(runtime.submit("load",ServerRuntime.JSON.valueToTree(Map.of(
                    "packageId","p","environment","SIT","scenario","load/hold.yaml")),"alice").get("jobId"));
            awaitRunning(runtime,runningId);

            acceptedAId=String.valueOf(runtime.submit("load",ServerRuntime.JSON.valueToTree(Map.of(
                    "packageId","p","environment","SIT","scenario","load/snapshot.yaml")),"alice").get("jobId"));
            assertEquals("QUEUED",runtime.jobRecord(acceptedAId).get("status"));
            Map<?,?> acceptedA=(Map<?,?>)runtime.jobRecord(acceptedAId).get("sourceProvenance");
            List<?> dependencies=(List<?>)acceptedA.get("dependencyClosure");
            assertTrue(dependencies.stream().filter(Map.class::isInstance).map(value->(Map<?,?>)value)
                    .anyMatch(value->"LOAD_OVERLAY".equals(value.get("kind"))
                            &&"testdata/scenario-overlay.yaml".equals(value.get("canonicalPath"))),
                    "The accepted Load scenario's explicit overlay is pinned in the dependency closure");
            assertTrue(dependencies.stream().filter(Map.class::isInstance).map(value->(Map<?,?>)value)
                    .anyMatch(value->"TESTDATA".equals(value.get("kind"))
                            &&"scenarioAccounts".equals(value.get("logicalId"))
                            &&"testdata/scenario-overlay.yaml".equals(value.get("canonicalPath"))));
            assertFalse(acceptedA.toString().contains("PRIVATE-ACCEPTED-VALUE"),"Testdata evidence records identity without row values");

            updatePackageRegistry(fixture,runtime,List.of(fixture.root,fixture.ownerRoot,replacement),
                    Map.of("p",replacement,"owner",fixture.ownerRoot));
            acceptedBId=String.valueOf(runtime.submit("load",ServerRuntime.JSON.valueToTree(Map.of(
                    "packageId","p","environment","SIT","scenario","load/smoke.yaml")),"alice").get("jobId"));
            assertEquals("QUEUED",runtime.jobRecord(acceptedBId).get("status"));

            Files.delete(acceptedScenario);Files.delete(selectedOverlay);
            updatePackageRegistry(fixture,runtime,List.of(fixture.ownerRoot,replacement),Map.of("owner",fixture.ownerRoot));
            assertThrows(ServerRuntime.NotFoundException.class,()->runtime.createRunDraft(ServerRuntime.JSON.valueToTree(Map.of(
                    "schemaVersion",RunDefinition.VERSION,"executionType","run","packageId","p","target",Map.of("type","template","id","SIMPLE"),
                    "input",Map.of())),"alice"),"Removed registrations reject new admissions");

            await(runtime,runningId);await(runtime,acceptedAId);await(runtime,acceptedBId);
            assertEquals("PASS",runtime.jobRecord(runningId).get("status"));
            assertEquals("PASS",runtime.jobRecord(acceptedAId).get("status"),runtime.resultRecord(acceptedAId).toString());
            assertEquals("PASS",runtime.jobRecord(acceptedBId).get("status"),runtime.resultRecord(acceptedBId).toString());
            assertEquals(true,runtime.jobRecord(acceptedAId).get("sourceSnapshotAvailable"));
            assertEquals(true,runtime.jobRecord(acceptedBId).get("sourceSnapshotAvailable"));
            assertNotEquals(sourceRevision(runtime,acceptedAId,"packageSourceRevision"),
                    sourceRevision(runtime,acceptedBId,"packageSourceRevision"),"A repointed Package gets a distinct pinned source identity");
        }
    }

    @Test void unavailableLegacyV1SnapshotRequiresExplicitCurrentReplayAndCreatesV2Lease() throws Exception {
        Fixture fixture=fixture();String original;
        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            original=String.valueOf(runtime.submit("load",ServerRuntime.JSON.valueToTree(Map.of(
                    "packageId","p","environment","SIT","scenario","load/smoke.yaml")),"alice").get("jobId"));
            awaitTerminal(runtime,original);
            JobSourceClosureStore.SourceSnapshot retained=new JobSourceClosureStore(ServerConfig.load(fixture.server).dataDir).snapshotForOwner(
                    JobSourceClosureStore.JOB_OWNER_PREFIX+original);
            rewriteSnapshotAsLegacyV1(retained.archivePath,ServerConfig.load(fixture.server).dataDir,retained.leaseId);
        }
        try(ServerRuntime runtime=fixture.open()) {
            Map<String,Object> historical=runtime.jobRecord(original);
            assertEquals(Boolean.FALSE,historical.get("sourceSnapshotAvailable"));
            Map<?,?> unavailableProvenance=(Map<?,?>)historical.get("sourceProvenance");
            assertEquals("UNAVAILABLE",unavailableProvenance.get("snapshotState"));
            assertTrue(String.valueOf(unavailableProvenance.get("requiredAction")).contains("replace"));
            assertEquals("validate-again",historical.get("requiredAction"));

            Map<String,Object> review=runtime.createJobReplayDraft(original,"alice",
                    ServerRuntime.JSON.valueToTree(Map.of("sourcePolicy","current")));
            assertEquals("current",review.get("sourcePolicy"));
            String rerun=String.valueOf(runtime.rerunJob(original,replayConfirmation(review,true,"current"),"alice").get("jobId"));
            Map<String,Object> replacement=runtime.jobRecord(rerun);
            assertNotNull(replacement,"Explicit confirmation creates a separate Job");
            assertEquals(Boolean.TRUE,replacement.get("sourceSnapshotAvailable"));
            assertEquals("RETAINED",((Map<?,?>)replacement.get("sourceProvenance")).get("snapshotState"));
            JobSourceClosureStore.SourceSnapshot upgraded=new JobSourceClosureStore(ServerConfig.load(fixture.server).dataDir).snapshotForOwner(
                    JobSourceClosureStore.JOB_OWNER_PREFIX+rerun);
            try(ZipFile archive=new ZipFile(upgraded.archivePath.toFile())) {
                JsonNode manifest=ServerRuntime.JSON.readTree(archive.getInputStream(archive.getEntry("manifest.json")));
                assertEquals("att-worker-source-snapshot/v2",manifest.path("schemaVersion").asText());
            }
            assertEquals(Boolean.FALSE,runtime.jobRecord(original).get("sourceSnapshotAvailable"),
                    "Reapproval creates a new v2 Job and does not rewrite historical source evidence");
        }
    }

    private static void updatePackageRegistry(Fixture fixture,ServerRuntime runtime,List<Path> allowedRoots,
                                             Map<String,Path> entries) throws Exception {
        String current=Files.readString(fixture.server);int packages=current.indexOf("packages:\n");
        assertTrue(packages>=0,"Fixture has a Package Registry section");
        StringBuilder candidate=new StringBuilder(current.substring(0,packages)).append("packages:\n  allowedRoots:\n");
        for(Path root:allowedRoots)candidate.append("    - ").append(ServerRuntimeTestSupport.yaml(root)).append('\n');
        candidate.append("  entries:\n");
        for(Map.Entry<String,Path> entry:entries.entrySet())candidate.append("    ").append(entry.getKey()).append(": ")
                .append(ServerRuntimeTestSupport.yaml(entry.getValue())).append('\n');
        Files.writeString(fixture.server,candidate.toString());
        Map<String,Path> canonicalEntries=new java.util.LinkedHashMap<>();
        for(Map.Entry<String,Path> entry:entries.entrySet())canonicalEntries.put(entry.getKey(),entry.getValue().toRealPath());
        Instant deadline=Instant.now().plusSeconds(15);
        while(Instant.now().isBefore(deadline)) {
            runtime.packageRegistry.pollNow();
            PackageRegistry.Snapshot snapshot=runtime.packageRegistry.snapshot();boolean matches=snapshot.packages.size()==canonicalEntries.size();
            for(Map.Entry<String,Path> entry:canonicalEntries.entrySet())matches&=entry.getValue()
                    .equals(snapshot.packages.get(entry.getKey()));
            if(matches)return;
            Thread.sleep(50);
        }
        PackageRegistry.Snapshot snapshot=runtime.packageRegistry.snapshot();
        fail("Package Registry did not apply the requested change (status="+snapshot.status+", diagnostic="
                +(snapshot.diagnostic==null?"none":snapshot.diagnostic.code()+": "+snapshot.diagnostic.summary())
                +", packages="+snapshot.packages+", expected="+canonicalEntries+")");
    }

    private static void rewriteSnapshotAsLegacyV1(Path archivePath,Path dataDirectory,String leaseId) throws Exception {
        Path rewritten=archivePath.resolveSibling("legacy-v1.tmp.zip");
        try(ZipFile source=new ZipFile(archivePath.toFile());OutputStream output=Files.newOutputStream(rewritten);
            ZipOutputStream target=new ZipOutputStream(output)) {
            var entries=source.entries();
            while(entries.hasMoreElements()) {
                ZipEntry entry=entries.nextElement();if("file-plans.bin".equals(entry.getName()))continue;
                byte[] bytes;
                try(InputStream input=source.getInputStream(entry)){bytes=input.readAllBytes();}
                if("manifest.json".equals(entry.getName())) {
                    com.fasterxml.jackson.databind.node.ObjectNode manifest=(com.fasterxml.jackson.databind.node.ObjectNode)ServerRuntime.JSON.readTree(bytes);
                    manifest.put("schemaVersion","att-worker-source-snapshot/v1");
                    for(String field:List.of("executionRevisionDigest","packageExecutableFiles","configExecutableFiles",
                            "packageExecutableDigest","configExecutableDigest","compiledFilePlansSha256"))manifest.remove(field);
                    bytes=ServerRuntime.JSON.writeValueAsBytes(manifest);
                }
                ZipEntry copied=new ZipEntry(entry.getName());if(entry.getTime()>=0)copied.setTime(entry.getTime());
                target.putNextEntry(copied);target.write(bytes);target.closeEntry();
            }
        }
        Files.move(rewritten,archivePath,java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Path leasePath=dataDirectory.resolve("job-source-closures/leases").resolve(leaseId+".json");
        com.fasterxml.jackson.databind.node.ObjectNode lease=(com.fasterxml.jackson.databind.node.ObjectNode)ServerRuntime.JSON.readTree(leasePath.toFile());
        lease.remove("packageExecutableDigest");lease.remove("configExecutableDigest");lease.remove("compiledFilePlansSha256");
        lease.put("snapshotArchiveSha256",java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(archivePath))));
        Files.write(leasePath,ServerRuntime.JSON.writeValueAsBytes(lease));
    }

    private static String sourceRevision(ServerRuntime runtime,String jobId,String kind) throws Exception {
        Map<?,?> provenance=(Map<?,?>)runtime.jobRecord(jobId).get("sourceProvenance");
        Map<?,?> revisions=(Map<?,?>)provenance.get("revisions");
        return String.valueOf(((Map<?,?>)revisions.get(kind)).get("revision"));
    }

    private static Path acceptedPackageRoot(Job job) {
        if(WorkerRequest.JOB_OWNED_SOURCE_PROTOCOL.equals(job.request.protocolVersion)
                &&job.request.sourceSnapshotDirectory!=null)
            return Path.of(job.request.sourceSnapshotDirectory).resolve("package");
        return Path.of(job.request.packageRoot);
    }

    private static Path acceptedConfigPath(Job job) {
        if(WorkerRequest.JOB_OWNED_SOURCE_PROTOCOL.equals(job.request.protocolVersion)
                &&job.request.sourceSnapshotDirectory!=null&&job.request.sourceSnapshotConfigPath!=null)
            return Path.of(job.request.sourceSnapshotDirectory).resolve("config").resolve(job.request.sourceSnapshotConfigPath);
        return Path.of(job.request.config);
    }

    private static void assertExecutionRevisionAliases(Job job) {
        String executionRevision=job.request.expectedExecutionRevisionDigest;
        assertNotNull(executionRevision);
        assertEquals(executionRevision,job.request.expectedRevisionDigest,
                "The legacy Worker request alias remains bound to the selected Worker source identity");
        assertNotNull(job.request.configurationProvenance);
        Object configurationRevision=job.request.configurationProvenance.get("executionRevisionDigest");
        assertNotNull(configurationRevision);
        assertEquals(configurationRevision,job.request.configurationProvenance.get("packageRevision"),
                "The legacy configuration alias remains consistent with the live execution revision");
        if(WorkerRequest.JOB_OWNED_SOURCE_PROTOCOL.equals(job.request.protocolVersion)) {
            Path source=Path.of(job.request.sourceSnapshotDirectory);
            Path jobs=source.getParent()==null||source.getParent().getParent()==null
                    ?null:source.getParent().getParent();
            assertTrue(JobOwnedSourceBinding.matches(jobs,job.request.jobId,job.request),
                    "The Worker revision aliases must match the complete captured Job inventory");
            assertNotEquals(executionRevision,configurationRevision,
                    "The captured inventory identity and Inspector execution revision are distinct v4 fields");
        } else assertEquals(executionRevision,configurationRevision);
    }

    @Test void managedCutoverKeepsExistingScheduleAndJobSourcesReadable() throws Exception {
        Fixture fixture=fixture();
        String scheduleId,jobId;
        Path original;
        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            original=runtime.packageRoot("p");
            LoadSchedule schedule=runtime.createLoadSchedule(ServerRuntime.JSON.valueToTree(Map.of(
                    "name","Existing schedule","executionType","load","packageId","p","environment","SIT",
                    "scenario","load/smoke.yaml","timezone","UTC","cron","0 2 * * *","enabled",false)),"alice");
            scheduleId=schedule.id;
            Map<String,Object> occurrence=runtime.triggerLoadSchedule(scheduleId,"alice");
            assertEquals("submitted",occurrence.get("status"),occurrence.toString());
            jobId=String.valueOf(occurrence.get("jobId"));
            await(runtime,jobId);
            assertEquals("PASS",runtime.jobRecord(jobId).get("status"));
            Files.writeString(fixture.root.resolve("load/smoke.yaml"),"# later edit\n",java.nio.file.StandardOpenOption.APPEND);
            assertNotEquals(original,runtime.packageRoot("p"));
        }
        Files.writeString(fixture.server,Files.readString(fixture.server).replace("server:\n",
                "server:\n  managedSourceDispatch: {enabled: true, packageIds: [p]}\n"));
        try(ServerRuntime restarted=fixture.open()) {
            assertTrue(restarted.config.managedSourceDispatch.allows("p"));
            assertTrue(Files.isRegularFile(original.resolve("load/smoke.yaml")));
            assertEquals(true,restarted.loadScheduleView(restarted.loadSchedule(scheduleId),"alice").get("sourceSnapshotAvailable"));
            assertEquals(true,restarted.jobRecord(jobId).get("sourceSnapshotAvailable"));
            assertEquals("PASS",restarted.jobRecord(jobId).get("status"));
        }
    }

    @Test void schedulePoliciesPreserveSourceAndAllowStaleMetadataEditsAcrossRestart() throws Exception {
        Fixture fixture=fixture();String strictId,pauseId,ignoreId,stored;
        ServerRuntimeTestSupport.MutableClock clock=new ServerRuntimeTestSupport.MutableClock(Instant.parse("2026-10-22T00:00:00Z"));
        try(ServerRuntime runtime=fixture.open(clock)) {
            users(runtime);
            var definition=ServerRuntime.JSON.createObjectNode();definition.put("schemaVersion",RunDefinition.VERSION);definition.put("executionType","run");definition.put("packageId","p");definition.put("environment","SIT");
            definition.putObject("target").put("type","template").put("id","SIMPLE");definition.putObject("input");
            Map<String,Object> draft=runtime.createRunDraft(definition,"alice");
            var request=ServerRuntime.JSON.valueToTree(Map.of("name","Policy test","executionType","run","packageId","p","environment","SIT","draftId",draft.get("draftId"),"timezone","UTC","cron","0 2 * * *","enabled",true));
            LoadSchedule strict=runtime.createLoadSchedule(request,"alice");strictId=strict.id;stored=strict.expectedRevisionDigest;
            var pauseRequest=((com.fasterxml.jackson.databind.node.ObjectNode)request).deepCopy().put("packageChangePolicy","pause");
            LoadSchedule pause=runtime.createLoadSchedule(pauseRequest,"alice");pauseId=pause.id;
            var ignoreRequest=((com.fasterxml.jackson.databind.node.ObjectNode)request).deepCopy().put("packageChangePolicy","ignore");
            LoadSchedule ignore=runtime.createLoadSchedule(ignoreRequest,"alice");ignoreId=ignore.id;
            assertNotNull(strict.sourceProvenance);
            assertEquals(true,runtime.loadScheduleView(strict,"alice").get("sourceSnapshotAvailable"));
            Path unrelated=fixture.root.resolve("templates/BAD/template.yaml");String originalUnrelated=Files.readString(unrelated);
            Files.writeString(unrelated,originalUnrelated+"# unrelated change\n");
            Map<String,Object> blocked=runtime.triggerLoadSchedule(strictId,"alice");
            assertEquals("package-revision-changed",blocked.get("reason"));assertNull(blocked.get("jobId"));
            assertTrue(runtime.loadSchedule(strictId).enabled);
            clock.advance(Duration.ofSeconds(1));
            LoadSchedule renamed=runtime.updateLoadSchedule(strictId,ServerRuntime.JSON.valueToTree(Map.of("name","Renamed stale RUN","cron","0 3 * * *","description","metadata remains editable","tags",List.of("stale"))),"alice");
            assertEquals(stored,renamed.expectedRevisionDigest);assertEquals("package-revision-changed",renamed.sourceStatus);
            assertEquals(strict.runInput,renamed.runInput);
            assertEquals("package-revision-changed",runtime.triggerLoadSchedule(pauseId,"alice").get("reason"));
            assertFalse(runtime.loadSchedule(pauseId).enabled);assertEquals("package-revision-changed",runtime.loadSchedule(pauseId).autoPauseReason);
            assertThrows(ServerRuntime.ScheduleSourceChangedException.class,()->runtime.setLoadScheduleEnabled(pauseId,true,"alice"));
            assertNotNull(runtime.packageRoot("p"),"The configured Package root must remain registered after source refresh");
            Map<String,Object> accepted=runtime.triggerLoadSchedule(ignoreId,"alice");assertEquals("submitted",accepted.get("status"),accepted.toString());
            String acceptedId=String.valueOf(accepted.get("jobId"));
            await(runtime,acceptedId);
            assertEquals("PASS",runtime.jobRecord(acceptedId).get("status"),runtime.resultRecord(acceptedId).toString());
            assertEquals(stored,runtime.loadSchedule(ignoreId).expectedRevisionDigest);
            assertEquals(ignore.runInput,runtime.loadSchedule(ignoreId).runInput);
            assertEquals(1,runtime.store.auditOutcomes("SCHEDULE_SOURCE_REVALIDATED").size());
            assertTrue(runtime.store.auditOutcomes("SCHEDULE_SOURCE_REVALIDATED").get(0).contains("stored="+stored));
            Files.writeString(unrelated,originalUnrelated);
            clock.advance(Duration.ofMinutes(16));
            Map<String,Object> restored=runtime.triggerLoadSchedule(strictId,"alice");
            LoadSchedule afterRestore=runtime.loadSchedule(strictId);
            assertEquals("submitted",restored.get("status"),restored+" expected="+stored+" current="+afterRestore.currentRevisionDigest+" sourceStatus="+afterRestore.sourceStatus);
            await(runtime,String.valueOf(restored.get("jobId")));
            assertEquals("PASS",runtime.jobRecord(String.valueOf(restored.get("jobId"))).get("status"),runtime.resultRecord(String.valueOf(restored.get("jobId"))).toString());
            assertNull(runtime.loadSchedule(strictId).sourceStatus,"A successful execution after restoring the pinned package must clear current stale status");
            assertEquals(stored,runtime.loadSchedule(strictId).currentRevisionDigest);
            assertEquals(1,runtime.store.auditOutcomes("SCHEDULE_SOURCE_RESTORED").size());
        }
        try(ServerRuntime runtime=fixture.open(clock)) {
            assertEquals("Renamed stale RUN",runtime.loadSchedule(strictId).name);
            assertFalse(runtime.loadSchedule(pauseId).enabled);assertEquals(stored,runtime.loadSchedule(ignoreId).expectedRevisionDigest);
            assertEquals(true,runtime.loadScheduleView(runtime.loadSchedule(strictId),"alice").get("sourceSnapshotAvailable"),
                    "Schedule source leases must survive Server restart");
            Path target=fixture.root.resolve("templates/SIMPLE/template.yaml");
            Files.writeString(target,Files.readString(target).replace("&{../../files/value.txt}","compatible latest target"));
            clock.advance(Duration.ofMinutes(16));
            Map<String,Object> compatible=runtime.triggerLoadSchedule(ignoreId,"alice");assertEquals("submitted",compatible.get("status"),compatible.toString());
            await(runtime,String.valueOf(compatible.get("jobId")));
            assertEquals("PASS",runtime.jobRecord(String.valueOf(compatible.get("jobId"))).get("status"),runtime.resultRecord(String.valueOf(compatible.get("jobId"))).toString());
            assertEquals(stored,runtime.loadSchedule(ignoreId).expectedRevisionDigest);
            clock.advance(Duration.ofMinutes(16));
            Files.delete(target);
            Map<String,Object> invalid=runtime.triggerLoadSchedule(ignoreId,"alice");
            assertEquals("failed-to-submit",invalid.get("status"));assertNull(invalid.get("jobId"));
        }
    }

    @Test void effectiveRootLoadEnvelopeAcceptsTenDaysAndRejectsOneMillisecondMore() throws Exception {
        Fixture fixture=fixture();
        String configured=Files.readString(fixture.server).replace("maxDurationSeconds: 86400","maxDurationSeconds: 864000");
        assertNotEquals(Files.readString(fixture.server),configured,"Test fixture must allow the ten-day boundary");
        Files.writeString(fixture.server,configured);
        try(ServerRuntime runtime=fixture.open()) {
            Map<String,Object> exact=Map.of("load",Map.of("users",1,"duration",864000000),
                    "workloads",List.of(Map.of("id","inherited","target",Map.of("type","template","id","SIMPLE"))));
            assertDoesNotThrow(()->ServerRuntime.validateScheduledLoadLimits(runtime.config.inlineLoad,exact),"Root load settings are inherited by workloads");
            Map<String,Object> excess=Map.of("load",Map.of("users",1,"duration",864000001),
                    "workloads",List.of(Map.of("id","inherited","target",Map.of("type","template","id","SIMPLE"))));
            String message=assertThrows(ServerRuntime.InlineLoadLimitException.class,
                    ()->ServerRuntime.validatePackageBackedReplayLoadLimits(runtime.config.inlineLoad,excess)).getMessage();
            assertTrue(message.contains("864000001 ms"),message);assertTrue(message.contains("864000000 ms"),message);
        }
    }

    @Test void fileBackedLoadSchedulesPinAndEnforceTheirCreationRevision() throws Exception {
        Fixture fixture=fixture();String strictId,pauseId,strictRevision;
        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            var strictRequest=ServerRuntime.JSON.valueToTree(Map.of("name","Strict file Load","executionType","load","packageId","p","environment","SIT",
                    "scenario","load/smoke.yaml","timezone","UTC","cron","0 2 * * *","enabled",true));
            LoadSchedule strict=runtime.createLoadSchedule(strictRequest,"alice");strictId=strict.id;strictRevision=strict.expectedRevisionDigest;
            assertNotNull(strictRevision,"New file-backed schedules must pin their validated package revision");
            var pauseRequest=((com.fasterxml.jackson.databind.node.ObjectNode)strictRequest).deepCopy().put("name","Paused file Load").put("packageChangePolicy","pause");
            LoadSchedule pause=runtime.createLoadSchedule(pauseRequest,"alice");pauseId=pause.id;
            assertNotNull(pause.expectedRevisionDigest);
            Path scenario=fixture.root.resolve("load/smoke.yaml");
            Files.writeString(scenario,Files.readString(scenario).replace("duration: 1s","duration: 2s"));
            Map<String,Object> strictResult=runtime.triggerLoadSchedule(strictId,"alice");
            assertEquals("package-revision-changed",strictResult.get("reason"));assertNull(strictResult.get("jobId"));
            assertTrue(runtime.loadSchedule(strictId).enabled);
            Map<String,Object> pauseResult=runtime.triggerLoadSchedule(pauseId,"alice");
            assertEquals("package-revision-changed",pauseResult.get("reason"));assertNull(pauseResult.get("jobId"));
            assertFalse(runtime.loadSchedule(pauseId).enabled);
            assertEquals(strictRevision,runtime.loadSchedule(strictId).expectedRevisionDigest);
        }
    }

    @Test void fullAdmissionRejectsLegacySubmissionBeforeInspectionCapacityIsConsumed() throws Exception {
        Fixture fixture=fixture();
        String contents=Files.readString(fixture.server);
        String constrained=contents.replace("  inspection:\n    enabled: true\n    timeoutMs: 30000",
                "  inspection:\n    enabled: true\n    maxConcurrent: 1\n    queuedLimit: 0\n    timeoutMs: 30000");
        assertNotEquals(contents,constrained,"Test fixture must configure a single unqueued inspector");
        Files.writeString(fixture.server,constrained);
        try(ServerRuntime runtime=fixture.open()) {
            var inspectorsField=ServerRuntime.class.getDeclaredField("inspectors");inspectorsField.setAccessible(true);
            java.util.concurrent.ThreadPoolExecutor inspectors=(java.util.concurrent.ThreadPoolExecutor)inspectorsField.get(runtime);
            java.util.concurrent.CountDownLatch inspectionStarted=new java.util.concurrent.CountDownLatch(1),releaseInspection=new java.util.concurrent.CountDownLatch(1);
            inspectors.execute(()->{inspectionStarted.countDown();try{releaseInspection.await();}catch(InterruptedException stopped){Thread.currentThread().interrupt();}});
            assertTrue(inspectionStarted.await(5,java.util.concurrent.TimeUnit.SECONDS));
            var slotsField=ServerRuntime.class.getDeclaredField("admissionSlots");slotsField.setAccessible(true);
            java.util.concurrent.Semaphore slots=(java.util.concurrent.Semaphore)slotsField.get(runtime);int held=0;
            while(slots.tryAcquire())held++;
            try {
                assertTrue(held>0);
                long dispatches=runtime.inspectionMetrics.count(att.metrics.InspectionMetrics.Stage.DISPATCH);
                assertThrows(ServerRuntime.QueueFullException.class,()->runtime.submit("run",ServerRuntime.JSON.valueToTree(Map.of("packageId","p")),"alice"));
                assertEquals(dispatches,runtime.inspectionMetrics.count(att.metrics.InspectionMetrics.Stage.DISPATCH),
                        "A capacity-rejected legacy request must not dispatch an inspection Worker");
            } finally {releaseInspection.countDown();slots.release(held);}
        }
    }

    @Test void sourceClosureErrorsReturnTyped409ForSubmissionAndScheduleWithoutCreatingJobsOrLeases() throws Exception {
        Fixture fixture=fixture();
        Path errorFile=temp.resolve("source-operation-error.txt");
        java.util.logging.Logger serverLog=java.util.logging.Logger.getLogger(ServerRuntime.class.getName());
        java.util.logging.Level previousLevel=serverLog.getLevel();
        List<String> protectedLogs=new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.logging.Handler capture=new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord record){protectedLogs.add(record.getMessage());}
            @Override public void flush(){}
            @Override public void close(){}
        };
        serverLog.setLevel(java.util.logging.Level.ALL);serverLog.addHandler(capture);
        try(ServerRuntime runtime=fixture.openWithSourceOperationError(errorFile)) {
            users(runtime);
            ObjectNode definition=ServerRuntime.JSON.createObjectNode();
            definition.put("schemaVersion",RunDefinition.VERSION);definition.put("executionType","run");
            definition.put("packageId","p");definition.put("environment","SIT");
            definition.putObject("options").put("debug",false);
            definition.putObject("selection").putArray("caseIds").add("cases.default.C1");
            long jobsBefore=jobCount(runtime,"alice");
            for(String code:List.of("ATT-SOURCE-EXECUTION-REVISION-STALE",
                    "ATT-SOURCE-SCHEMA-IDENTITY-MISMATCH","ATT-SOURCE-CLOSURE-INCOMPLETE")) {
                Files.writeString(errorFile,code);
                Map<String,Object> submissionDraft;
                try { submissionDraft=runtime.createRunDraft(definition,"alice"); }
                catch(Exception failure) { throw new AssertionError("RUN draft setup failed before source-closure submission",failure); }
                String submissionDraftId=String.valueOf(submissionDraft.get("draftId"));
                String requestId="source-capture-"+code.toLowerCase(java.util.Locale.ROOT);
                Map<String,Object> response;
                try {
                    response=apiRequest(runtime,"POST","/jobs/run","alice",
                            Map.of("packageId","p","draftId",submissionDraftId),requestId);
                    assertApiError(response,409,code);
                    JsonNode error=ServerRuntime.JSON.valueToTree(response.get("body")).path("error");
                    assertEquals(requestId,error.path("requestId").asText());
                    assertFalse(String.valueOf(response.get("body")).contains("SourceClosure.capture"));
                    assertFalse(String.valueOf(response.get("body")).contains("visible-canary"));
                }
                catch(Exception failure) { throw new AssertionError("RUN submission did not preserve source conflict " + code,failure); }
                assertEquals(jobsBefore,jobCount(runtime,"alice"));

                Map<String,Object> scheduleDraft;
                try { scheduleDraft=runtime.createRunDraft(definition,"alice"); }
                catch(Exception failure) { throw new AssertionError("RUN draft setup failed before schedule source capture",failure); }
                int schedulesBefore=runtime.loadSchedules().size();
                try { assertApiError(apiRequest(runtime,"POST","/load-schedules","alice",Map.of("name","Rejected source capture",
                        "executionType","run","packageId","p","environment","SIT","draftId",String.valueOf(scheduleDraft.get("draftId")),
                        "timezone","UTC","cron","0 2 * * *","enabled",false)),409,code); }
                catch(Exception failure) { throw new AssertionError("Schedule creation did not preserve source conflict " + code,failure); }
                assertEquals(schedulesBefore,runtime.loadSchedules().size());
            }

            var budgetField=ServerRuntime.class.getDeclaredField("sourceOperationTransferBudget");
            budgetField.setAccessible(true);
            var budget=(att.server.api.internal.WorkerInspectionArtifact.TransferBudget)budgetField.get(runtime);
            assertEquals(0,budget.activeOperations());
            assertEquals(0,budget.inFlightBytes());
            var closuresField=ServerRuntime.class.getDeclaredField("jobSourceClosures");
            closuresField.setAccessible(true);
            Object closures=closuresField.get(runtime);
            var leasesField=closures.getClass().getDeclaredField("leases");
            leasesField.setAccessible(true);
            assertTrue(((Map<?,?>)leasesField.get(closures)).isEmpty(),"A rejected source capture must not persist a Job or Schedule lease");
            assertTrue(protectedLogs.stream().anyMatch(line->line.contains("requestId=source-capture-att-source-execution-revision-stale")
                    &&line.contains("stage=inspection.worker")&&line.contains("Caused by:")
                    &&line.contains("Suppressed:")&&!line.contains("visible-canary")),protectedLogs.toString());
            var processesField=ServerRuntime.class.getDeclaredField("inspectionProcesses");
            processesField.setAccessible(true);
            for(Object process:((Map<?,?>)processesField.get(runtime)).keySet()) {
                Process inspector=(Process)process;
                inspector.destroyForcibly();
                assertTrue(inspector.waitFor(5,java.util.concurrent.TimeUnit.SECONDS),
                        "The injected-error inspection fixture should stop before runtime shutdown");
            }
        } finally {
            serverLog.removeHandler(capture);serverLog.setLevel(previousLevel);
        }
    }

    @Test void runTargetsAndExactBatchSelectionsAreRevalidatedAndIndependent() throws Exception {
        Fixture fixture=fixture();
        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            for(String type:List.of("case","template","flow","tool","batch")) {
                var definition=ServerRuntime.JSON.createObjectNode();definition.put("schemaVersion",RunDefinition.VERSION);definition.put("executionType","run");definition.put("packageId","p");definition.put("environment","SIT");
                definition.putObject("options").put("debug",!"case".equals(type));
                if("batch".equals(type))definition.putObject("selection").putArray("caseIds").add("cases.default.C1");
                else {
                    String target=switch(type){case "case"->"cases.default.C1";case "template"->"SIMPLE";case "flow"->"simple.flow.v1";default->"version";};
                    definition.set("target",ServerRuntime.JSON.valueToTree(Map.of("type",type,"id",target)));
                    if(!"case".equals(type))definition.putObject("input");
                }
                Map<String,Object> draft=runtime.createRunDraft(definition,"alice");
                long inspectionsBeforeSubmit=runtime.inspectionMetrics.count(att.metrics.InspectionMetrics.Stage.DISPATCH);
                String original=String.valueOf(runtime.submitRunDraft(submit(String.valueOf(draft.get("draftId"))),"alice","alice").get("jobId"));await(runtime,original);
                assertEquals(inspectionsBeforeSubmit+2,runtime.inspectionMetrics.count(att.metrics.InspectionMetrics.Stage.DISPATCH),
                        "Draft submission should perform its freshness check and capture the selected source closure without re-inspecting the validated RUN input");
                Map<String,Object> metadata=runtime.jobReplay(original,"alice");assertEquals(true,metadata.get("available"),type+": "+metadata);
                assertFalse(metadata.toString().contains(fixture.root.toString()),"No host roots in browser replay data");
                assertEquals(true,runtime.jobReplay(original,"bob").get("available"));
                JsonNode retained=ServerRuntime.JSON.valueToTree(metadata.get("definition"));
                assertEquals(!"case".equals(type),retained.path("options").path("debug").asBoolean());
                if("batch".equals(type))assertEquals(List.of("cases.default.C1"),ServerRuntime.JSON.convertValue(retained.path("selection").path("caseIds"),List.class));
                Map<String,Object> before=runtime.jobRecord(original);String originalResult=(String)runtime.store.get(original).get("resultJson");
                Map<String,Object> review=runtime.createJobReplayDraft(original,"alice");
                assertThrows(ServerRuntime.JobConflictException.class,()->runtime.submitRunDraft(submit(String.valueOf(review.get("draftId"))),"alice","alice"),
                        "Replay editor drafts must use the source Job confirmation intent to preserve lineage and idempotency");
                assertNotNull(review.get("intentId"),"Runnable replay reviews include a confirmation intent");
                var confirmation=replayConfirmation(review,true,null);
                assertThrows(IllegalArgumentException.class,()->runtime.rerunJob(original,replayConfirmation(review,false,null),"alice"));
                assertThrows(ServerRuntime.NotFoundException.class,()->runtime.rerunJob(original,confirmation,"bob"));
                String rerun=String.valueOf(runtime.rerunJob(original,confirmation,"alice").get("jobId"));
                assertNotEquals(original,rerun);assertEquals(rerun,runtime.rerunJob(original,confirmation,"alice").get("jobId"));await(runtime,rerun);
                assertEquals(original,runtime.jobRecord(rerun).get("rerunOfJobId"));assertEquals(before.get("finishedAt"),runtime.jobRecord(original).get("finishedAt"));assertEquals(originalResult,runtime.store.get(original).get("resultJson"));
                Map<String,Object> peerReview=runtime.createJobReplayDraft(original,"bob");
                var peerConfirmation=replayConfirmation(peerReview,true,null);
                assertThrows(ServerRuntime.NotFoundException.class,()->runtime.rerunJob(original,peerConfirmation,"alice"));
                String peerRerun=String.valueOf(runtime.rerunJob(original,peerConfirmation,"bob").get("jobId"));
                await(runtime,peerRerun);
                assertEquals(original,runtime.jobRecord(peerRerun).get("rerunOfJobId"));
                assertEquals("bob",runtime.jobRecord(peerRerun).get("executionPrincipal"));
                Map<String,Object> scheduleReview=runtime.createJobReplayDraft(original,"alice");
                LoadSchedule schedule=runtime.createLoadSchedule(ServerRuntime.JSON.valueToTree(Map.of("name",type,"executionType","run","packageId","p","environment","SIT","draftId",scheduleReview.get("draftId"),"timezone","UTC","cron","0 2 * * *","enabled",false)),"alice");
                assertEquals(original,schedule.sourceJobId);
                String scheduled=String.valueOf(runtime.triggerLoadSchedule(schedule.id,"alice").get("jobId"));await(runtime,scheduled);
                assertEquals(schedule.id,runtime.jobReplay(scheduled,"alice").get("originatingScheduleId"));
            }
        }
    }
    @Test void loadSnapshotsSurviveDraftExpiryAndRestartAndRejectChanges() throws Exception {
        Fixture fixture=fixture();String original;String inlineJob;String quickJob;
        var clock=new ServerRuntimeTestSupport.MutableClock();
        try(ServerRuntime runtime=fixture.open(clock)) {
            users(runtime);
            original=String.valueOf(runtime.submit("load",ServerRuntime.JSON.valueToTree(Map.of("packageId","p","scenario","load/smoke.yaml","environment","SIT")),"alice").get("jobId"));await(runtime,original);
            JsonNode scenario=ServerRuntime.JSON.valueToTree(Map.of("schemaVersion","att-load/v1.6","workloads",List.of(Map.of("id","inline","target",Map.of("type","template","id","SIMPLE"),"load",Map.of("users",1,"duration","1s")))));
            var body=ServerRuntime.JSON.createObjectNode();body.put("packageId","p");body.put("environment","SIT");body.set("scenario",scenario);
            Map<String,Object> draft=runtime.createAdvancedLoadDraft(body,"alice");
            long inspectionsBeforeSubmit=runtime.inspectionMetrics.count(att.metrics.InspectionMetrics.Stage.DISPATCH);
            inlineJob=String.valueOf(runtime.submitAdvancedLoadDraft(submit(String.valueOf(draft.get("draftId"))),"alice").get("jobId"));await(runtime,inlineJob);
            assertEquals(inspectionsBeforeSubmit+2,runtime.inspectionMetrics.count(att.metrics.InspectionMetrics.Stage.DISPATCH),
                    "Advanced Load submission should perform its freshness check and capture the selected source closure without validating the scenario twice");
            var quick=ServerRuntime.JSON.createObjectNode();quick.put("packageId","p");quick.put("environment","SIT");quick.put("model","virtualUsers");
            quick.putObject("target").put("type","template").put("id","SIMPLE");quick.putObject("input");quick.set("load",ServerRuntime.JSON.valueToTree(Map.of("users",1,"duration","1s")));
            Map<String,Object> quickDraft=runtime.createQuickLoadDraft(quick,"alice");
            inspectionsBeforeSubmit=runtime.inspectionMetrics.count(att.metrics.InspectionMetrics.Stage.DISPATCH);
            quickJob=String.valueOf(runtime.submitQuickLoadDraft(submit(String.valueOf(quickDraft.get("draftId"))),"alice").get("jobId"));await(runtime,quickJob);
            assertEquals(inspectionsBeforeSubmit+2,runtime.inspectionMetrics.count(att.metrics.InspectionMetrics.Stage.DISPATCH),
                    "Quick Load submission should perform its freshness check and capture the selected source closure without validating the scenario twice");
            Map<String,Object> unused=runtime.createAdvancedLoadDraft(body,"alice");clock.advance(Duration.ofMinutes(11));
            assertThrows(ServerRuntime.NotFoundException.class,()->runtime.getAdvancedLoadDraft(String.valueOf(unused.get("draftId")),"alice"));
        }
        try(ServerRuntime runtime=fixture.open()) {
            for(String source:List.of(original,inlineJob,quickJob)) {
                assertEquals(true,runtime.jobReplay(source,"bob").get("available"));
                assertEquals(200,apiRequest(runtime,"GET","/jobs/"+source+"/replay","bob",Map.of()).get("status"));
                Map<String,Object> review=runtime.createJobReplayDraft(source,"bob");
                assertNotNull(runtime.getJobReplayEditorDraft(source,String.valueOf(review.get("draftRef")),"bob"));
                assertThrows(ServerRuntime.NotFoundException.class,()->runtime.getJobReplayEditorDraft(source,String.valueOf(review.get("draftRef")),"alice"));
            String id=String.valueOf(runtime.rerunJob(source,replayConfirmation(review,true,null),"bob").get("jobId"));await(runtime,id);
                assertEquals("bob",runtime.jobRecord(id).get("executionPrincipal"));assertEquals(source,runtime.jobRecord(id).get("rerunOfJobId"));
                assertEquals("load",runtime.jobRecord(id).get("executionType"));
                Map<String,Object> scheduleReview=runtime.createJobReplayDraft(source,"alice");
                LoadSchedule schedule=runtime.createLoadSchedule(ServerRuntime.JSON.valueToTree(Map.of("name","LOAD replay","executionType","load","packageId","p","environment","SIT","draftId",scheduleReview.get("draftId"),"timezone","UTC","cron","0 2 * * *","enabled",false)),"alice");
                assertEquals(source,schedule.sourceJobId);
                String scheduled=String.valueOf(runtime.triggerLoadSchedule(schedule.id,"alice").get("jobId"));await(runtime,scheduled);
                runtime.deleteLoadSchedule(schedule.id,"alice");
                assertFalse(runtime.jobReplay(scheduled,"alice").containsKey("originatingScheduleId"));
                assertEquals(true,runtime.jobReplay(scheduled,"bob").get("available"));
                assertNotNull(runtime.createJobReplayDraft(scheduled,"bob").get("draftId"));
            }
            Map<String,Object> review=runtime.createJobReplayDraft(original,"alice");
            runtime.store.setAuthActive("alice",false);
            assertThrows(ServerRuntime.NotFoundException.class,()->runtime.rerunJob(original,replayConfirmation(review,true,null),"alice"));
            runtime.store.setAuthActive("alice",true);
            Files.writeString(fixture.root.resolve("templates/SIMPLE/template.yaml"),"# changed\n",java.nio.file.StandardOpenOption.APPEND);
            ServerRuntime.JobConflictException mismatch=assertThrows(ServerRuntime.JobConflictException.class,()->runtime.createJobReplayDraft(original,"alice"));
            assertEquals("ATT-SERVER-REPLAY-REVISION-CONFLICT",mismatch.code);
            ServerRuntime.JobConflictException stale=assertThrows(ServerRuntime.JobConflictException.class,()->runtime.rerunJob(original,replayConfirmation(review,true,null),"alice"));
            assertEquals("ATT-SERVER-REPLAY-REVISION-CONFLICT",stale.code);
        }
    }

    @Test void currentPackageReplayCreatesEditableBoundDraftAndKeepsPathBackedLoadIndependent() throws Exception {
        Fixture fixture=fixture();String original;String originalResult;String originalRevision;
        Files.writeString(fixture.root.resolve("load/smoke.yaml"),"schemaVersion: att-load/v1.9\n"
                +"load: {warmup: 0ms, rampUp: 0ms, duration: 1s, rampDown: 0ms}\n"
                +"workloads:\n"
                +"  - id: smoke-a\n    target: {type: template, id: SIMPLE}\n    load: {users: 1}\n"
                +"  - id: smoke-b\n    mix: [{id: simple, weight: 100, target: {type: template, id: SIMPLE}}]\n    load: {users: 1}\n"
                +"thresholds: {minThroughput: '>= 0/s'}\nevidence: {mode: metrics, maxSamples: 10}\n");
        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            original=String.valueOf(runtime.submit("load",ServerRuntime.JSON.valueToTree(Map.of("packageId","p","scenario","load/smoke.yaml","environment","SIT")),"alice").get("jobId"));await(runtime,original);
            originalResult=(String)runtime.store.get(original).get("resultJson");originalRevision=JobExecutionSpec.parse(runtime.store.executionSpec(original).get("spec")).revision();
            Files.writeString(fixture.root.resolve("templates/SIMPLE/template.yaml"),"# compatible current package change\n",java.nio.file.StandardOpenOption.APPEND);
            ServerRuntime.JobConflictException strict=assertThrows(ServerRuntime.JobConflictException.class,()->runtime.createJobReplayDraft(original,"alice",ServerRuntime.JSON.valueToTree(Map.of("sourcePolicy","strict"))));
            assertEquals("ATT-SERVER-REPLAY-REVISION-CONFLICT",strict.code);
            Map<String,Object> edits=Map.of("load",Map.of("duration","24h"),
                    "workloads",List.of(Map.of("id","smoke-a","load",Map.of("users",2)),Map.of("id","smoke-b","load",Map.of("users",3))));
            Map<String,Object> review=runtime.createJobReplayDraft(original,"alice",ServerRuntime.JSON.valueToTree(Map.of("sourcePolicy","current","overrides",edits)));
            assertEquals("att-job-replay-draft/v1",review.get("schemaVersion"));assertNotEquals(originalRevision,review.get("currentRevision"));
            assertEquals(original,review.get("sourceJobId"));
            assertEquals(originalRevision,review.get("originalRevision"));
            assertEquals("1s",ServerRuntime.JSON.valueToTree(review.get("originalDefinition")).path("scenario").path("load").path("duration").asText());
            assertEquals("24h",ServerRuntime.JSON.valueToTree(review.get("definition")).path("scenario").path("load").path("duration").asText());
            String draftRef=String.valueOf(review.get("draftRef"));assertTrue(draftRef.matches("[RAC][0-9A-F]{32}"));
            Map<String,Object> editor=runtime.getJobReplayEditorDraft(original,draftRef,"alice");
            assertEquals("load/smoke.yaml",editor.get("sourcePath"));
            assertEquals("1s",ServerRuntime.JSON.valueToTree(editor.get("originalDefinition")).path("scenario").path("load").path("duration").asText());
            JsonNode scenario=ServerRuntime.JSON.valueToTree(editor.get("definition")).path("scenario");
            assertEquals("24h",scenario.path("load").path("duration").asText());
            assertEquals(2,scenario.path("workloads").get(0).path("load").path("users").asInt());
            assertEquals(3,scenario.path("workloads").get(1).path("load").path("users").asInt());
            assertEquals("simple",scenario.path("workloads").get(1).path("mix").get(0).path("id").asText());
            assertThrows(ServerRuntime.NotFoundException.class,()->runtime.getJobReplayEditorDraft(original,draftRef,"bob"));
            assertApiError(apiRequest(runtime,"GET","/jobs/"+original+"/replay-draft/"+draftRef,"bob",Map.of()),404,"ATT-SERVER-NOT-FOUND");
            long jobsBeforeCrossOwnerSubmit=jobCount(runtime,"alice");
            assertNotNull(review.get("intentId"),"Runnable replay reviews include a confirmation intent");
            assertThrows(ServerRuntime.NotFoundException.class,()->runtime.rerunJob(original,replayConfirmation(review,true,"current"),"bob"));
            assertApiError(apiRequest(runtime,"POST","/jobs/"+original+"/rerun","bob",
                    ServerRuntime.JSON.convertValue(replayConfirmation(review,true,"current"),
                            new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>() {})),404,"ATT-SERVER-NOT-FOUND");
            assertEquals(jobsBeforeCrossOwnerSubmit,jobCount(runtime,"alice"));
            assertThrows(IllegalArgumentException.class,()->runtime.createJobReplayDraft(original,"alice",ServerRuntime.JSON.valueToTree(Map.of("sourcePolicy","current","overrides",Map.of("workloads",List.of(Map.of("id","smoke-a","load",Map.of("arrivalRate","2/s"))))))));
            Map<String,Object> rerun=runtime.rerunJob(original,replayConfirmation(review,true,"current"),"alice");
            String rerunId=String.valueOf(rerun.get("jobId"));assertEquals(original,runtime.jobRecord(rerunId).get("rerunOfJobId"));
            assertEquals(rerunId,runtime.rerunJob(original,replayConfirmation(review,true,"current"),"alice").get("jobId"));
            JobExecutionSpec rerunSpec=JobExecutionSpec.parse(runtime.store.executionSpec(rerunId).get("spec"));
            assertEquals("current",rerunSpec.value.path("replay").path("sourcePolicy").asText());
            assertEquals(originalRevision,rerunSpec.value.path("replay").path("originalRevision").asText());
            assertEquals(review.get("currentRevision"),rerunSpec.value.path("replay").path("effectiveRevision").asText());
            assertEquals("24h",rerunSpec.definition().path("scenario").path("load").path("duration").asText());
            assertEquals(originalResult,runtime.store.get(original).get("resultJson"));
            assertEquals(originalRevision,JobExecutionSpec.parse(runtime.store.executionSpec(original).get("spec")).revision());

            Map<String,Object> staleReview=runtime.createJobReplayDraft(original,"alice",ServerRuntime.JSON.valueToTree(Map.of("sourcePolicy","current")));
            long jobsBeforeStaleSubmit=jobCount(runtime,"alice");
            Files.writeString(fixture.root.resolve("templates/SIMPLE/template.yaml"),"# changed after validation\n",java.nio.file.StandardOpenOption.APPEND);
            assertNotNull(staleReview.get("intentId"),"Runnable replay reviews include a confirmation intent");
            ServerRuntime.JobConflictException stale=assertThrows(ServerRuntime.JobConflictException.class,()->runtime.rerunJob(original,replayConfirmation(staleReview,true,"current"),"alice"));
            assertEquals("ATT-SERVER-REPLAY-DRAFT-STALE",stale.code);
            assertEquals(jobsBeforeStaleSubmit,jobCount(runtime,"alice"),"A stale validated replay must not create a Job");
            assertEquals(originalResult,runtime.store.get(original).get("resultJson"));
        }
    }

    @Test void replayStrictNeverFallsBackAndCurrentRequiresAnExplicitDraftChoice() throws Exception {
        Fixture fixture=fixture();
        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            var definition=ServerRuntime.JSON.createObjectNode();definition.put("schemaVersion",RunDefinition.VERSION);
            definition.put("executionType","run");definition.put("packageId","p");definition.put("environment","SIT");
            definition.putObject("target").put("type","template").put("id","SIMPLE");definition.putObject("input");
            Map<String,Object> validated=runtime.createRunDraft(definition,"alice");
            String recordedRevision=String.valueOf(validated.get("revisionDigest"));
            assertTrue(recordedRevision.matches("[a-f0-9]{64}"));

            // Seed a completed source Job so this test exercises review policy without Worker dispatch or capture.
            String original="J0000000000000452";
            Job source=new Job(original,"run","p","alice",new WorkerRequest(),new JobEvents(temp.resolve(original+".jsonl"),100));
            source.executionSpec=new JobExecutionSpec(definition,recordedRevision,null).json();
            source.submittedBy="alice";source.executionPrincipal="alice";source.status="PASS";
            source.finishedAt=Instant.now();source.resultJson=ServerRuntime.JSON.writeValueAsString(Map.of("status","PASS","exitCode",0));
            runtime.store.insert(source,"{}");runtime.store.update(source);
            long jobsBefore=jobCount(runtime,"alice");int schedulesBefore=runtime.loadSchedules().size();

            Map<String,Object> stable=apiRequest(runtime,"POST","/jobs/"+original+"/replay-draft","alice",Map.of());
            assertEquals(201,stable.get("status"),stable.toString());
            JsonNode stableDraft=ServerRuntime.JSON.valueToTree(stable.get("body"));
            assertEquals("strict",stableDraft.path("sourcePolicy").asText());
            assertEquals(recordedRevision,stableDraft.path("currentRevision").asText());
            assertEquals(jobsBefore,jobCount(runtime,"alice"));
            assertEquals(schedulesBefore,runtime.loadSchedules().size());

            Path changedTemplate=fixture.root.resolve("templates/SIMPLE/template.yaml");
            Files.writeString(changedTemplate,Files.readString(changedTemplate)+"# source changed after the recorded revision\n");
            Map<String,Object> omittedPolicy=apiRequest(runtime,"POST","/jobs/"+original+"/replay-draft","alice",Map.of());
            assertApiError(omittedPolicy,409,"ATT-SERVER-REPLAY-REVISION-CONFLICT");
            Map<String,Object> explicitStrict=apiRequest(runtime,"POST","/jobs/"+original+"/replay-draft","alice",Map.of("sourcePolicy","strict"));
            assertApiError(explicitStrict,409,"ATT-SERVER-REPLAY-REVISION-CONFLICT");
            assertEquals(jobsBefore,jobCount(runtime,"alice"),"A strict mismatch must not silently create a current replay or Job");
            assertEquals(schedulesBefore,runtime.loadSchedules().size());

            Map<String,Object> explicitCurrent=apiRequest(runtime,"POST","/jobs/"+original+"/replay-draft","alice",Map.of("sourcePolicy","current"));
            assertEquals(201,explicitCurrent.get("status"),explicitCurrent.toString());
            JsonNode currentDraft=ServerRuntime.JSON.valueToTree(explicitCurrent.get("body"));
            assertEquals("current",currentDraft.path("sourcePolicy").asText());
            assertEquals(recordedRevision,currentDraft.path("originalRevision").asText());
            assertNotEquals(recordedRevision,currentDraft.path("currentRevision").asText());
            assertEquals(jobsBefore,jobCount(runtime,"alice"),"Replay draft validation is non-dispatchable");
            assertEquals(schedulesBefore,runtime.loadSchedules().size(),"Replay draft validation does not create a Schedule");
        }
    }

    @Test void packageBackedReplayEnforcesScheduledLimits() throws Exception {
        Fixture fixture=fixture();
        Files.writeString(fixture.root.resolve("load/replay-limits.yaml"),"schemaVersion: att-load/v1.9\n"
                +"load: {warmup: 1s, rampUp: 2s, duration: 10s, rampDown: 1s}\nworkloads:\n"
                +"  - id: paced\n    target: {type: template, id: SIMPLE}\n    load: {users: 1}\n"
                +"  - id: paced-mix\n    mix: [{id: simple, weight: 100, target: {type: template, id: SIMPLE}}]\n    load: {users: 1}\n"
                +"thresholds: {minThroughput: '>= 0/s'}\nevidence: {mode: metrics, maxSamples: 10}\n");
        String original;
        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            original=String.valueOf(runtime.submit("load",ServerRuntime.JSON.valueToTree(Map.of("packageId","p","scenario","load/replay-limits.yaml","environment","SIT")),"alice").get("jobId"));
            await(runtime,original);
            assertNotNull(runtime.store.executionSpec(original).get("spec"),"Fixture source Job must retain a replay spec: "+runtime.store.executionSpec(original));
        }
        String server=Files.readString(fixture.server);
        String bounded=server.replace("inlineLoad: {enabled: true, maxDurationSeconds: 86400}",
                "inlineLoad: {enabled: true, maxWorkloads: 3, maxTargets: 4, maxTotalUsers: 2, maxAggregateArrivalRatePerSecond: 10, maxConcurrentPerWorkload: 10, maxTotalConcurrent: 20, maxDurationSeconds: 3600}");
        assertNotEquals(server,bounded,"Test fixture must configure scheduled LOAD limits");
        Files.writeString(fixture.server,bounded);
        try(ServerRuntime runtime=fixture.open()) {
            List<Map<String,Object>> excessive=List.of(
                    Map.of("load",Map.of("duration","2h")),
                    Map.of("workloads",List.of(Map.of("id","paced","load",Map.of("users",2)),Map.of("id","paced-mix","load",Map.of("users",1))))).stream()
                    .map(overrides->Map.of("sourcePolicy","current","overrides",overrides)).toList();
            List<String> limits=List.of("maxDurationSeconds","maxTotalUsers");
            for(int index=0;index<excessive.size();index++) {
                Map<String,Object> review=runtime.createJobReplayDraft(original,"alice",ServerRuntime.JSON.valueToTree(excessive.get(index)));
                assertEquals("invalid",review.get("validationState"),"The replay must stop before issuing an intent for an exceeded scheduled limit");
                assertEquals("ATT-SERVER-INLINE-LOAD-LIMIT",review.get("errorCode"));
                assertNull(review.get("intentId"));
                JsonNode diagnostics=ServerRuntime.JSON.valueToTree(review).path("diagnostics");
                assertTrue(diagnostics.isArray()&&diagnostics.size()>0);
                assertTrue(diagnostics.get(0).path("summary").asText().contains(limits.get(index)),diagnostics.toString());
            }
            Map<String,Object> excessArrival=Map.of("load",Map.of("duration","10s"),"workloads",List.of(Map.of("id","paced","target",Map.of("type","template","id","SIMPLE"),"load",Map.of("warmup","0ms","rampUp","0ms","duration","10s","rampDown","0ms","arrivalRate","11/s","maxConcurrent",4))));
            assertTrue(assertThrows(ServerRuntime.InlineLoadLimitException.class,()->ServerRuntime.validateScheduledLoadLimits(runtime.config.inlineLoad,excessArrival)).getMessage().contains("maxAggregateArrivalRatePerSecond"));
            Map<String,Object> excessConcurrency=Map.of("load",Map.of("duration","10s"),"workloads",List.of(Map.of("id","paced","target",Map.of("type","template","id","SIMPLE"),"load",Map.of("warmup","0ms","rampUp","0ms","duration","10s","rampDown","0ms","arrivalRate","2/s","maxConcurrent",11))));
            assertTrue(assertThrows(ServerRuntime.InlineLoadLimitException.class,()->ServerRuntime.validateScheduledLoadLimits(runtime.config.inlineLoad,excessConcurrency)).getMessage().contains("maxConcurrentPerWorkload"));
            Map<String,Object> perWorkloadTiming=Map.of("workloads",List.of(Map.of("id","paced","target",Map.of("type","template","id","SIMPLE"),"load",Map.of("warmup","0ms","rampUp","0ms","duration","100ms","rampDown","0ms","users",1))));
            assertDoesNotThrow(()->ServerRuntime.validateScheduledLoadLimits(runtime.config.inlineLoad,perWorkloadTiming));
            Map<String,Object> withinMixedDuration=Map.of("load",Map.of("duration",3599999),
                    "workloads",List.of(Map.of("id","paced","target",Map.of("type","template","id","SIMPLE"),"load",Map.of("warmup","0ms","rampUp","0ms","duration","1s","rampDown","0ms","users",1))));
            assertDoesNotThrow(()->ServerRuntime.validatePackageBackedReplayLoadLimits(runtime.config.inlineLoad,withinMixedDuration));
            Map<String,Object> overRootEnvelope=Map.of("load",Map.of("warmup",0,"rampUp","1ms","duration",3600000,"rampDown",0),
                    "workloads",List.of(Map.of("id","paced","target",Map.of("type","template","id","SIMPLE"),"load",Map.of("users",1))));
            assertTrue(assertThrows(ServerRuntime.InlineLoadLimitException.class,()->ServerRuntime.validatePackageBackedReplayLoadLimits(runtime.config.inlineLoad,overRootEnvelope)).getMessage().contains("maxDurationSeconds"));
        }
    }

    @Test void removedRunTargetIssuesAuthorizedEditableDraftWithResourceDiagnosticAndNoGuessedTarget() throws Exception {
        Fixture fixture=fixture();
        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            var definition=ServerRuntime.JSON.createObjectNode();definition.put("schemaVersion",RunDefinition.VERSION);definition.put("executionType","run");definition.put("packageId","p");definition.put("environment","SIT");
            definition.putObject("target").put("type","template").put("id","SIMPLE");definition.putObject("input");definition.putObject("options").put("debug",false);
            Map<String,Object> validated=runtime.createRunDraft(definition,"alice");
            String original=String.valueOf(runtime.submitRunDraft(submit(String.valueOf(validated.get("draftId"))),"alice","alice").get("jobId"));await(runtime,original);
            Files.delete(fixture.root.resolve("templates/SIMPLE/template.yaml"));long count=jobCount(runtime,"alice");
            Map<String,Object> invalid=runtime.createJobReplayDraft(original,"alice",ServerRuntime.JSON.valueToTree(Map.of("sourcePolicy","current")));
            assertEquals("invalid",invalid.get("validationState"));assertEquals("ATT-SERVER-REPLAY-RESOURCE-MISSING",invalid.get("errorCode"));
            assertNull(invalid.get("intentId"),"An unresolved target cannot receive a runnable confirmation intent");
            assertEquals("SIMPLE",ServerRuntime.JSON.valueToTree(invalid.get("definition")).path("target").path("id").asText());
            assertFalse(((List<?>)invalid.get("diagnostics")).isEmpty());
            Map<String,Object> editor=runtime.getJobReplayEditorDraft(original,String.valueOf(invalid.get("draftRef")),"alice");
            assertEquals("ATT-SERVER-REPLAY-RESOURCE-MISSING",editor.get("errorCode"));
            assertEquals("SIMPLE",ServerRuntime.JSON.valueToTree(editor.get("definition")).path("target").path("id").asText());
            assertEquals(count,jobCount(runtime,"alice"));
        }
    }

    @Test void invalidLoadSchemaReturnsFieldDiagnosticsAndNoConfirmationIntent() throws Exception {
        Fixture fixture=fixture();
        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);String original=String.valueOf(runtime.submit("load",ServerRuntime.JSON.valueToTree(Map.of("packageId","p","scenario","load/smoke.yaml","environment","SIT")),"alice").get("jobId"));await(runtime,original);
            Map<String,Object> invalid=runtime.createJobReplayDraft(original,"alice",ServerRuntime.JSON.valueToTree(Map.of("sourcePolicy","current","overrides",Map.of("load",Map.of("duration","not-a-duration")))));
            assertEquals("invalid",invalid.get("validationState"));assertEquals("ATT-SERVER-REPLAY-VALIDATION-FAILED",invalid.get("errorCode"));
            assertNull(invalid.get("intentId"));assertFalse(((List<?>)invalid.get("diagnostics")).isEmpty());
            assertTrue(invalid.get("diagnostics").toString().contains("duration"),invalid.get("diagnostics").toString());
        }
    }

    @Test void replayDraftCapacityIsA429BoundaryBeforePackageValidation() throws Exception {
        Fixture fixture=fixture();
        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);String original=String.valueOf(runtime.submit("load",ServerRuntime.JSON.valueToTree(Map.of("packageId","p","scenario","load/smoke.yaml")),"alice").get("jobId"));await(runtime,original);
            var field=ServerRuntime.class.getDeclaredField("replayReviews");field.setAccessible(true);
            @SuppressWarnings("unchecked") Map<String,Object> reviews=(Map<String,Object>)field.get(runtime);
            Class<?> reviewType=java.util.Arrays.stream(ServerRuntime.class.getDeclaredClasses()).filter(type->type.getSimpleName().equals("ReplayReview")).findFirst().orElseThrow();
            var constructor=reviewType.getDeclaredConstructors()[0];constructor.setAccessible(true);
            var definition=ServerRuntime.JSON.createObjectNode();definition.put("executionType","load");definition.put("packageId","p");definition.putObject("scenario").put("schemaVersion","att-load/v1.9");
            for(int i=0;i<ServerRuntime.MAX_DRAFTS_PER_PRINCIPAL;i++) {
                String ref="C"+String.format(java.util.Locale.ROOT,"%032X",i+1);
                Object review=constructor.newInstance(original,"alice",ref,"p","load","current","a".repeat(64),"a".repeat(64),"digest",null,
                        definition.deepCopy(),definition.deepCopy(),null,Map.of(),null,List.of(),Instant.MAX);
                reviews.put("test-"+i,review);
            }
            assertThrows(ServerRuntime.DraftCapacityException.class,()->runtime.createJobReplayDraft(original,"alice",ServerRuntime.JSON.valueToTree(Map.of("sourcePolicy","current"))));
            assertApiError(apiRequest(runtime,"POST","/jobs/"+original+"/replay-draft","alice",Map.of("sourcePolicy","current")),429,"ATT-SERVER-DRAFT-CAPACITY");
        }
    }

    @Test void replayOverridesPreserveArrivalRateWorkloadIdentityAndCommonPhases() {
        var source=ServerRuntime.JSON.createObjectNode();source.put("executionType","load");source.put("packageId","p");
        var scenario=source.putObject("scenario");scenario.put("schemaVersion","att-load/v1.9");
        var common=scenario.putObject("load");common.put("warmup","2s");common.put("rampUp","3s");common.put("duration","30m");common.put("rampDown","4s");
        var workloads=scenario.putArray("workloads");
        for(String id:List.of("primary","mixed")) {
            var workload=workloads.addObject();workload.put("id",id);workload.putObject("load").put("arrivalRate","2/s").put("maxConcurrent",4).put("overloadPolicy","drop").put("duration","primary".equals(id)?"30m":"1800s");
            if("mixed".equals(id))workload.putArray("mix").addObject().put("id","checkout-slot").put("weight",100).putObject("target").put("type","template").put("id","SIMPLE");
        }
        scenario.putObject("thresholds").put("p95Ms",800);scenario.putObject("evidence").put("mode","failures");
        Map<String,Object> edits=Map.of("load",Map.of("duration","24h"),"workloads",List.of(
                Map.of("id","primary","load",Map.of("arrivalRate","5/s","maxConcurrent",8,"overloadPolicy","wait")),
                Map.of("id","mixed","load",Map.of("arrivalRate","3/s","maxConcurrent",6))),
                "thresholds",Map.of("p95Ms",500),"evidence",Map.of("mode","all","maxSamples",20));
        var updated=JobReplayOverrides.apply(source,ServerRuntime.JSON.valueToTree(edits));
        var result=updated.path("scenario");assertEquals("24h",result.path("load").path("duration").asText());
        assertEquals("2s",result.path("load").path("warmup").asText());assertEquals("3s",result.path("load").path("rampUp").asText());assertEquals("4s",result.path("load").path("rampDown").asText());
        assertEquals(2,result.path("workloads").size());assertEquals("mixed",result.path("workloads").get(1).path("id").asText());
        assertEquals("checkout-slot",result.path("workloads").get(1).path("mix").get(0).path("id").asText());
        assertEquals("5/s",result.path("workloads").get(0).path("load").path("arrivalRate").asText());
        assertEquals(8,result.path("workloads").get(0).path("load").path("maxConcurrent").asInt());
        assertFalse(result.path("workloads").get(0).path("load").has("duration"),"Changed shared timing removes stale workload phase overrides");
        assertFalse(result.path("workloads").get(1).path("load").has("duration"));
        assertEquals("30m",source.path("scenario").path("workloads").get(0).path("load").path("duration").asText(),"Replay edits must not mutate the retained source definition");
        assertFalse(result.path("workloads").get(0).path("load").has("users"));
        assertEquals(500,result.path("thresholds").path("p95Ms").asInt());assertEquals("all",result.path("evidence").path("mode").asText());
        assertThrows(IllegalArgumentException.class,()->JobReplayOverrides.apply(source,ServerRuntime.JSON.valueToTree(Map.of(
                "workloads",List.of(Map.of("id","primary","load",Map.of("users",10)))))));
    }

    @Test void runOptionOnlyOverridesPreserveCompleteCaseSelection() throws Exception {
        var source=(com.fasterxml.jackson.databind.node.ObjectNode)ServerRuntime.JSON.readTree("""
                {"schemaVersion":"att-execution/v1","executionType":"run","packageId":"p","selection":{"caseIds":["cases.default.C1","cases.default.C2"],"suites":["testcase/cases.xlsx"],"tags":["smoke"]},"options":{"debug":false,"failFast":false}}
                """);
        assertDoesNotThrow(() -> RunDefinition.parseRetained(source));
        var updated=JobReplayOverrides.apply(source,ServerRuntime.JSON.readTree("{\"options\":{\"failFast\":true}}"));
        assertEquals(true,updated.path("options").path("failFast").asBoolean());
        assertEquals(false,updated.path("options").path("debug").asBoolean());
        assertEquals(List.of("cases.default.C1","cases.default.C2"),ServerRuntime.JSON.convertValue(updated.path("selection").path("caseIds"),List.class));
        assertEquals(List.of("testcase/cases.xlsx"),ServerRuntime.JSON.convertValue(updated.path("selection").path("suites"),List.class));
        assertFalse(updated.path("selection").has("suiteDirectory"));
        assertEquals(List.of("smoke"),ServerRuntime.JSON.convertValue(updated.path("selection").path("tags"),List.class));
        assertDoesNotThrow(() -> RunDefinition.parseRetained(updated));
        assertEquals(List.of("cases.default.C1","cases.default.C2"),ServerRuntime.JSON.convertValue(source.path("selection").path("caseIds"),List.class));
    }

    @Test void replayMixEditsPreserveUnchangedInputsAndClearInputsWhenTargetChanges() throws Exception {
        var source=(com.fasterxml.jackson.databind.node.ObjectNode)ServerRuntime.JSON.readTree("""
                {"executionType":"load","scenario":{"workloads":[{"id":"mixed","mix":[
                  {"id":"a","weight":40,"target":{"type":"template","id":"A"},"inputs":{"reference":"private-value"}},
                  {"id":"b","weight":60,"target":{"type":"flow","id":"B"},"vars":{"customer":"keep-value"}}
                ]}]}}
                """);
        var weights=ServerRuntime.JSON.readTree("{\"workloads\":[{\"id\":\"mixed\",\"mixEdits\":[{\"id\":\"a\",\"weight\":50}]}]}");
        var result=JobReplayOverrides.apply(source,weights).path("scenario").path("workloads").get(0).path("mix");
        assertEquals(50,result.get(0).path("weight").asInt());assertEquals("private-value",result.get(0).path("inputs").path("reference").asText());
        assertEquals("keep-value",result.get(1).path("vars").path("customer").asText());
        var target=ServerRuntime.JSON.readTree("{\"workloads\":[{\"id\":\"mixed\",\"mixEdits\":[{\"id\":\"a\",\"target\":{\"type\":\"flow\",\"id\":\"NEW\"}}]}]}");
        var changed=JobReplayOverrides.apply(source,target).path("scenario").path("workloads").get(0).path("mix");
        assertFalse(changed.get(0).has("inputs"));assertEquals("NEW",changed.get(0).path("target").path("id").asText());
        assertEquals("private-value",source.path("scenario").path("workloads").get(0).path("mix").get(0).path("inputs").path("reference").asText());
        Map<String,Object> safe=JobListIdentity.load(source.path("scenario"));assertFalse(safe.toString().contains("private-value"));assertFalse(safe.toString().contains("keep-value"));
        assertTrue(safe.toString().contains("weight=40"));assertTrue(safe.toString().contains("id=a"));
        var unknown=ServerRuntime.JSON.readTree("{\"workloads\":[{\"id\":\"mixed\",\"mixEdits\":[{\"id\":\"unknown\",\"weight\":10}]}]}");
        assertThrows(IllegalArgumentException.class,()->JobReplayOverrides.apply(source,unknown));
    }

    @Test void changingDirectWorkloadTargetDoesNotReuseOldBindings() throws Exception {
        var source=ServerRuntime.JSON.readTree("""
                {"executionType":"load","scenario":{"workloads":[{"id":"one","target":{"type":"template","id":"OLD"},"load":{"users":1},"inputs":{"account":"old-private"},"vars":{"customer":"old-value"}}]}}
                """);
        var same=ServerRuntime.JSON.readTree("{\"workloads\":[{\"id\":\"one\",\"target\":{\"type\":\"template\",\"id\":\"OLD\"}}]}");
        var retained=JobReplayOverrides.apply((com.fasterxml.jackson.databind.node.ObjectNode)source,same).path("scenario").path("workloads").get(0);
        assertEquals("old-private",retained.path("inputs").path("account").asText());
        var edit=ServerRuntime.JSON.readTree("{\"workloads\":[{\"id\":\"one\",\"target\":{\"type\":\"flow\",\"id\":\"NEW\"}}]}");
        var changed=JobReplayOverrides.apply((com.fasterxml.jackson.databind.node.ObjectNode)source,edit).path("scenario").path("workloads").get(0);
        assertFalse(changed.has("inputs"));assertFalse(changed.has("vars"));assertEquals("NEW",changed.path("target").path("id").asText());
        assertEquals("old-private",source.path("scenario").path("workloads").get(0).path("inputs").path("account").asText());
        var explicit=ServerRuntime.JSON.readTree("{\"workloads\":[{\"id\":\"one\",\"target\":{\"type\":\"flow\",\"id\":\"NEW\"},\"inputs\":{\"account\":\"new-value\"}}]}");
        assertEquals("new-value",JobReplayOverrides.apply((com.fasterxml.jackson.databind.node.ObjectNode)source,explicit).path("scenario").path("workloads").get(0).path("inputs").path("account").asText());
    }

    @Test void replayComparesEditedTimingWithEffectiveWorkloadTiming() {
        var source=ServerRuntime.JSON.createObjectNode();source.put("executionType","load");source.put("packageId","p");
        var scenario=source.putObject("scenario");scenario.putObject("load").put("duration","30m");
        var workloads=scenario.putArray("workloads");
        for(String id:List.of("one","two"))workloads.addObject().put("id",id).putObject("load").put("users",1).put("duration","60m");
        var edits=ServerRuntime.JSON.createObjectNode();edits.putObject("load").put("duration","1800s");
        var updated=JobReplayOverrides.apply(source,edits).path("scenario");
        assertEquals("1800s",updated.path("load").path("duration").asText());
        assertFalse(updated.path("workloads").get(0).path("load").has("duration"));
        assertFalse(updated.path("workloads").get(1).path("load").has("duration"));
        assertEquals("30m",source.path("scenario").path("load").path("duration").asText());
    }

    @Test void replayPreservesWorkloadOnlyPhasesWhenEditingAnotherPhase() {
        var source=ServerRuntime.JSON.createObjectNode();source.put("executionType","load");
        var scenario=source.putObject("scenario");var workloads=scenario.putArray("workloads");
        for(String id:List.of("one","two"))workloads.addObject().put("id",id).putObject("load").put("users",1).put("duration","10s").put("rampUp","2s");
        var edits=ServerRuntime.JSON.createObjectNode();edits.putObject("load").put("warmup","1s");
        var updated=JobReplayOverrides.apply(source,edits).path("scenario");
        assertEquals("10s",updated.path("load").path("duration").asText());
        assertEquals("2s",updated.path("load").path("rampUp").asText());
        assertEquals("1s",updated.path("load").path("warmup").asText());
        assertFalse(updated.path("workloads").get(0).path("load").has("duration"));
        assertEquals("10s",source.path("scenario").path("workloads").get(0).path("load").path("duration").asText());
    }

    @Test void equivalentEffectiveTimingKeepsRetainedWorkloadValues() {
        var source=ServerRuntime.JSON.createObjectNode();source.put("executionType","load");
        var scenario=source.putObject("scenario");scenario.putObject("load").put("duration","30m");
        scenario.putArray("workloads").addObject().put("id","one").putObject("load").put("users",1).put("duration","60m");
        var edits=ServerRuntime.JSON.createObjectNode();edits.putObject("load").put("duration","3600s");
        var updated=JobReplayOverrides.apply(source,edits).path("scenario");
        assertEquals("60m",updated.path("workloads").get(0).path("load").path("duration").asText());
        assertEquals("3600s",updated.path("load").path("duration").asText());
    }

    @Test void replayRejectsNonuniformRetainedWorkloadTiming() {
        var source=ServerRuntime.JSON.createObjectNode();source.put("executionType","load");
        var workloads=source.putObject("scenario").putArray("workloads");
        workloads.addObject().put("id","one").putObject("load").put("users",1).put("duration","10s");
        workloads.addObject().put("id","two").putObject("load").put("users",1).put("duration","20s");
        var edits=ServerRuntime.JSON.createObjectNode();edits.putObject("load").put("duration","1h");
        IllegalArgumentException failure=assertThrows(IllegalArgumentException.class,()->JobReplayOverrides.apply(source,edits));
        assertTrue(failure.getMessage().contains("workloads[1].load"));
    }

    @Test void replaySynchronizesEachSharedPhaseAcrossWorkloads() {
        for(String field:List.of("warmup","rampUp","duration","rampDown")) {
            var source=ServerRuntime.JSON.createObjectNode();source.put("executionType","load");
            var workloads=source.putObject("scenario").putArray("workloads");
            for(String id:List.of("one","two"))workloads.addObject().put("id",id).putObject("load").put("users",1)
                    .put("warmup","1s").put("rampUp","2s").put("duration","10s").put("rampDown","3s");
            var edits=ServerRuntime.JSON.createObjectNode();edits.putObject("load").put(field,"1h");
            var updated=JobReplayOverrides.apply(source,edits).path("scenario");
            assertEquals("1h",updated.path("load").path(field).asText());
            for(JsonNode workload:updated.path("workloads"))for(String phase:List.of("warmup","rampUp","duration","rampDown"))
                assertFalse(workload.path("load").has(phase),field+" must use the shared "+phase+" value");
            assertEquals("10s",source.path("scenario").path("workloads").get(0).path("load").path("duration").asText());
        }
    }

    @Test void replayRespectsWorkloadModelInheritedFromRootLoad() {
        var source=ServerRuntime.JSON.createObjectNode();source.put("executionType","load");
        var scenario=source.putObject("scenario");scenario.putObject("load").put("duration","10s").put("arrivalRate","5/s").put("maxConcurrent",10);
        scenario.putArray("workloads").addObject().put("id","one").putObject("target").put("type","template").put("id","SIMPLE");
        var overrides=ServerRuntime.JSON.valueToTree(Map.of("workloads",List.of(Map.of("id","one","load",Map.of("arrivalRate","6/s")))));
        var result=JobReplayOverrides.apply(source,overrides).path("scenario");
        assertEquals("6/s",result.path("workloads").get(0).path("load").path("arrivalRate").asText());
        assertEquals("5/s",source.path("scenario").path("load").path("arrivalRate").asText());
    }

    @Test void replayDraftReferenceExpiresAndIsLostOnServerRestart() throws Exception {
        Fixture fixture=fixture();String original;String draftRef;String originalResult;String originalSpec;var clock=new ServerRuntimeTestSupport.MutableClock();
        try(ServerRuntime runtime=fixture.open(clock)) {
            users(runtime);original=String.valueOf(runtime.submit("load",ServerRuntime.JSON.valueToTree(Map.of("packageId","p","scenario","load/smoke.yaml")),"alice").get("jobId"));await(runtime,original);
            Map<String,Object> draft=runtime.createJobReplayDraft(original,"alice",ServerRuntime.JSON.valueToTree(Map.of("sourcePolicy","current")));draftRef=String.valueOf(draft.get("draftRef"));
            originalResult=(String)runtime.store.get(original).get("resultJson");originalSpec=runtime.store.executionSpec(original).get("spec");
            assertThrows(ServerRuntime.ReplayDraftExpiredException.class,()->runtime.getJobReplayEditorDraft(original,"CFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF","alice"));
            assertApiError(apiRequest(runtime,"GET","/jobs/"+original+"/replay-draft/CFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF","alice",Map.of()),410,"ATT-SERVER-REPLAY-DRAFT-EXPIRED");
        }
        try(ServerRuntime runtime=fixture.open(clock)) {
            assertThrows(ServerRuntime.ReplayDraftExpiredException.class,()->runtime.getJobReplayEditorDraft(original,draftRef,"alice"));
            assertApiError(apiRequest(runtime,"GET","/jobs/"+original+"/replay-draft/"+draftRef,"alice",Map.of()),410,"ATT-SERVER-REPLAY-DRAFT-EXPIRED");
            assertEquals(originalResult,runtime.store.get(original).get("resultJson"));
            assertEquals(originalSpec,runtime.store.executionSpec(original).get("spec"));
            assertEquals(true,runtime.jobReplay(original,"alice").get("available"));
            Map<String,Object> replacement=runtime.createJobReplayDraft(original,"alice",ServerRuntime.JSON.valueToTree(Map.of("sourcePolicy","current")));
            String replacementRef=String.valueOf(replacement.get("draftRef"));clock.advance(Duration.ofMinutes(11));
            assertThrows(ServerRuntime.ReplayDraftExpiredException.class,()->runtime.getJobReplayEditorDraft(original,replacementRef,"alice"));
        }
    }
    @Test void classifiedInputsAndHistoricalJobsHaveNoPersistedReplayPayload() throws Exception {
        Fixture fixture=fixture();
        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            var definition=ServerRuntime.JSON.createObjectNode();definition.put("schemaVersion",RunDefinition.VERSION);definition.put("executionType","run");definition.put("packageId","p");
            definition.putObject("target").put("type","template").put("id","SIMPLE");
            definition.putObject("input").putObject("inputs").put("password","NEVER-RETAIN-THIS");
            Map<String,Object> draft=runtime.createRunDraft(definition,"alice");
            String id=String.valueOf(runtime.submitRunDraft(submit(String.valueOf(draft.get("draftId"))),"alice","alice").get("jobId"));await(runtime,id);
            Map<String,String> stored=runtime.store.executionSpec(id);assertNull(stored.get("spec"));assertFalse(stored.toString().contains("NEVER-RETAIN-THIS"));
            assertEquals(false,runtime.jobReplay(id,"alice").get("available"));
            ServerRuntime.ReplayInputMissingException sensitive=assertThrows(ServerRuntime.ReplayInputMissingException.class,()->runtime.createJobReplayDraft(id,"alice"));
            assertTrue(sensitive.getMessage().toLowerCase(java.util.Locale.ROOT).contains("safely retained"));
            assertFalse(sensitive.getMessage().contains("NEVER-RETAIN-THIS"));
            assertApiError(apiRequest(runtime,"POST","/jobs/"+id+"/replay-draft","alice",Map.of()),422,"ATT-SERVER-REPLAY-INPUT-MISSING");
            Job historical=new Job("J1234567890ABCDEF","load","p","alice",new att.server.api.WorkerRequest(),new JobEvents(temp.resolve("historical.jsonl"),100));
            runtime.store.insert(historical,"{\"scenario\":\"load/smoke.yaml\"}");
            assertEquals(false,runtime.jobReplay(historical.id,"alice").get("available"));
            assertThrows(ServerRuntime.ReplayInputMissingException.class,()->runtime.createJobReplayDraft(historical.id,"alice"));
            String raw=String.valueOf(runtime.submit("load",ServerRuntime.JSON.valueToTree(Map.of("packageId","p","scenario","load/smoke.yaml","overrides",List.of("inputs.password=NEVER-RETAIN-RAW-OVERRIDE"))),"alice").get("jobId"));
            assertNull(runtime.store.executionSpec(raw).get("spec"),"Raw overrides must never be silently omitted from a retained definition");
            assertFalse(runtime.store.executionSpec(raw).toString().contains("NEVER-RETAIN-RAW-OVERRIDE"));
        }
    }

    @Test void packageYamlReplayHonorsPolicyWithoutRequiringBrowserInlineLoadAndDeletedJobsFailClosed() throws Exception {
        Fixture fixture=fixture();String original;
        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);original=String.valueOf(runtime.submit("load",ServerRuntime.JSON.valueToTree(Map.of("packageId","p","scenario","load/smoke.yaml")),"alice").get("jobId"));await(runtime,original);
        }
        Files.writeString(fixture.server,Files.readString(fixture.server).replace("inlineLoad: {enabled: true}","inlineLoad: {enabled: false}"));
        try(ServerRuntime runtime=fixture.open()) {
            Map<String,Object> review=runtime.createJobReplayDraft(original,"alice");
            JsonNode confirmation=replayConfirmation(review,true,null);
            String accepted=String.valueOf(runtime.rerunJob(original,confirmation,"alice").get("jobId"));await(runtime,accepted);
            runtime.store.deleteJob(accepted);
            assertThrows(ServerRuntime.NotFoundException.class,()->runtime.rerunJob(original,confirmation,"alice"));
            runtime.store.deleteJob(original);
            assertThrows(ServerRuntime.NotFoundException.class,()->runtime.createJobReplayDraft(original,"alice"));
        }
    }
    @Test void rerunKeepsTheOriginalSutMetricsSnapshotAfterPackageMetricSourceEdits() throws Exception {
        Fixture fixture=fixture();
        String scenario="schemaVersion: att-load/v1.9\nworkloads:\n  - id: smoke\n    target: {type: template, id: SIMPLE}\n    load: {users: 1, duration: 1s}\n"
                +"observability:\n  schemaVersion: att-load-observability/v1\n  collections:\n    - profile: profile-app\n      targetIds: [SIMPLE]\n  collection: {mode: post-run, before: 1m, after: 1m, step: 30s}\n  livePreview: {enabled: false}\n";
        Files.writeString(fixture.ownerRoot.resolve("load/smoke.yaml"),scenario);
        Map<String,Object> metricSource=simplePrometheusMetricSource("up");
        Map<String,Object> profile=simplePackageProfile("profile-app","metric-app");
        writeSutMetricsConfig(fixture,true,metricSource,profile);
        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            String original=String.valueOf(runtime.submit("load",ServerRuntime.JSON.valueToTree(Map.of("packageId","owner","scenario","load/smoke.yaml")),"alice").get("jobId"));
            await(runtime,original);
            JsonNode retainedScenario=ServerRuntime.JSON.readTree(runtime.store.executionSpec(original).get("spec")).path("definition").path("scenario");
            assertTrue(retainedScenario.path("observability").isObject(),retainedScenario.toString());
            assertTrue(ServerRuntime.JSON.valueToTree(runtime.sutMetrics.snapshotForJob(original)).path("queries").get(0).path("query").isMissingNode(),
                    "The public Job snapshot must not expose the private executable query.");
            assertEquals("up",ServerRuntime.JSON.valueToTree(runtime.sutMetrics.snapshotForExecution(original)).path("queries").get(0).path("query").asText());

            Map<String,Object> review=runtime.createJobReplayDraft(original,"alice",ServerRuntime.JSON.valueToTree(Map.of("sourcePolicy","current")));
            assertTrue(ServerRuntime.JSON.valueToTree(review.get("preview")).path("sutMetrics").path("items").get(0)
                    .path("queryPreview").isNull(),"A replay preview must not expose its private executable query.");

            Map<String,Object> rerun=runtime.rerunJob(original,ServerRuntime.JSON.valueToTree(Map.of("intentId",review.get("intentId"),"confirm",true)),"alice");
            String rerunId=String.valueOf(rerun.get("jobId"));
            assertEquals("up",ServerRuntime.JSON.valueToTree(runtime.sutMetrics.snapshotForExecution(rerunId)).path("queries").get(0).path("query").asText());

            Map<String,Object> changed=withQuery(metricSource,"down");
            refreshPackageMetricSource(runtime,changed);
            String current=String.valueOf(runtime.submit("load",ServerRuntime.JSON.valueToTree(Map.of(
                    "packageId","owner","scenario","load/smoke.yaml")),"alice").get("jobId"));
            await(runtime,current);
            assertEquals("down",ServerRuntime.JSON.valueToTree(runtime.sutMetrics.snapshotForExecution(current)).path("queries").get(0).path("query").asText(),
                    "A Package Metric Source publication must apply to newly admitted Jobs.");
            assertEquals("up",ServerRuntime.JSON.valueToTree(runtime.sutMetrics.snapshotForExecution(original)).path("queries").get(0).path("query").asText(),
                    "Editing the Package Metric Source must not rewrite the original Job evidence.");
            assertEquals("up",ServerRuntime.JSON.valueToTree(runtime.sutMetrics.snapshotForExecution(rerunId)).path("queries").get(0).path("query").asText(),
                    "Editing the Package Metric Source must not rewrite the rerun's pinned Job evidence.");
        }
    }
    @Test void businessMetricCallsFailClosedWhenPinnedPackageChangesAfterAdmission() throws Exception {
        Fixture fixture=fixture();
        String scenario="schemaVersion: att-load/v1.9\nworkloads:\n  - id: smoke\n    target: {type: template, id: SIMPLE}\n    load: {users: 1, duration: 5s}\n"
                +"observability:\n  schemaVersion: att-load-observability/v1\n  collections:\n    - profile: business-tool\n      scope: job\n  collection: {mode: post-run, before: 1m, after: 1s, step: 15s}\n  livePreview: {enabled: false}\n";
        Files.writeString(fixture.ownerRoot.resolve("load/smoke.yaml"),scenario);
        writeSutMetricsConfig(fixture,false,packageToolMetricSource(),packageToolProfile());
        Path changedPackageFile=fixture.ownerRoot.resolve("templates/BAD/template.yaml");
        String originalTemplate=Files.readString(changedPackageFile);
        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            String id=String.valueOf(runtime.submit("load",ServerRuntime.JSON.valueToTree(Map.of(
                    "packageId","owner","scenario","load/smoke.yaml")),"alice").get("jobId"));
            awaitRunning(runtime,id);
            Files.writeString(changedPackageFile,originalTemplate+"# changed after LOAD admission\n");
            runtime.packageRoot("owner");
            await(runtime,id);
            Map<String,Object> manifest=awaitSutMetrics(runtime,id);
            assertTrue(((List<?>)manifest.get("diagnostics")).stream()
                    .anyMatch(item->"BUSINESS_CALL_PACKAGE_CHANGED".equals(((Map<?,?>)item).get("code"))),manifest.toString());
            Map<?,?> file=(Map<?,?>)((List<?>)manifest.get("files")).get(0);
            Map<?,?> sidecar=ServerRuntime.JSON.readValue(Files.readAllBytes(runtime.config.dataDir.resolve("jobs").resolve(id)
                    .resolve("sut-metrics").resolve(String.valueOf(file.get("path")))),Map.class);
            assertEquals("NOT_EVALUATED",sidecar.get("queryStatus"),
                    "A changed admitted Package revision must not substitute current source silently.");
            assertEquals(0,sidecar.get("callCount"));
        } finally {
            Files.writeString(changedPackageFile,originalTemplate);
        }
    }
    @Test void newScheduleOccurrencesResolveCurrentProfilesWhileRerunsKeepTheDispatchedSnapshot() throws Exception {
        Fixture fixture=fixture();
        String scenario="schemaVersion: att-load/v1.9\nworkloads:\n  - id: smoke\n    target: {type: template, id: SIMPLE}\n    load: {users: 1, duration: 1s}\n"
                +"observability:\n  schemaVersion: att-load-observability/v1\n  collections:\n    - profile: profile-app\n      targetIds: [SIMPLE]\n  collection: {mode: post-run, before: 1m, after: 1m, step: 30s}\n  livePreview: {enabled: false}\n";
        Files.writeString(fixture.ownerRoot.resolve("load/smoke.yaml"),scenario);
        Map<String,Object> metricSource=simplePrometheusMetricSource("up");
        Map<String,Object> profile=simplePackageProfile("profile-app","metric-app");
        writeSutMetricsConfig(fixture,true,metricSource,profile);
        ServerRuntimeTestSupport.MutableClock clock=new ServerRuntimeTestSupport.MutableClock(Instant.parse("2026-10-22T00:00:00Z"));
        try(ServerRuntime runtime=fixture.open(clock)) {
            users(runtime);
            LoadSchedule schedule=runtime.createLoadSchedule(ServerRuntime.JSON.valueToTree(Map.of("name","SUT snapshot schedule",
                    "executionType","load","packageId","owner","environment","SIT","scenario","load/smoke.yaml",
                    "timezone","UTC","cron","0 2 * * *","enabled",false,"packageChangePolicy","ignore")),"alice");

            Map<String,Object> firstOccurrence=runtime.triggerLoadSchedule(schedule.id,"alice");
            assertEquals("submitted",firstOccurrence.get("status"),firstOccurrence.toString());
            String firstJob=String.valueOf(firstOccurrence.get("jobId"));
            await(runtime,firstJob);
            assertEquals("up",ServerRuntime.JSON.valueToTree(runtime.sutMetrics.snapshotForExecution(firstJob)).path("queries").get(0).path("query").asText());

            refreshPackageMetricSource(runtime,withQuery(metricSource,"down"));
            clock.advance(Duration.ofMinutes(runtime.config.scheduling.minimumIntervalMinutes+1L));
            Path registeredRoot=runtime.packageRegistry.snapshot().packages.get("owner");
            assertNotNull(registeredRoot,"The Schedule's Package must remain registered after a Package Metric Source publication");
            assertFalse(Files.isSymbolicLink(registeredRoot),"The Schedule's Package root must not become a symlink");
            assertTrue(Files.isDirectory(registeredRoot,java.nio.file.LinkOption.NOFOLLOW_LINKS),
                    "The Schedule's Package root must remain an available directory: "+registeredRoot);
            assertEquals(registeredRoot.toRealPath(),registeredRoot,
                    "The Schedule's Package root must remain canonical: "+registeredRoot);
            Map<String,Object> secondOccurrence=runtime.triggerLoadSchedule(schedule.id,"alice");
            assertEquals("submitted",secondOccurrence.get("status"),secondOccurrence.toString());
            String secondJob=String.valueOf(secondOccurrence.get("jobId"));
            await(runtime,secondJob);
            assertEquals("down",ServerRuntime.JSON.valueToTree(runtime.sutMetrics.snapshotForExecution(secondJob)).path("queries").get(0).path("query").asText(),
                    "Each newly dispatched Schedule occurrence resolves the current Admin profile.");

            Map<String,Object> replayReview=runtime.createJobReplayDraft(firstJob,"alice",ServerRuntime.JSON.valueToTree(Map.of("sourcePolicy","current")));
            assertTrue(ServerRuntime.JSON.valueToTree(replayReview.get("preview")).path("sutMetrics").path("items").get(0)
                    .path("queryPreview").isNull(),"A replay preview must not expose its private executable query.");
            Map<String,Object> replay=runtime.rerunJob(firstJob,ServerRuntime.JSON.valueToTree(Map.of(
                    "intentId",replayReview.get("intentId"),"confirm",true)),"alice");
            String replayJob=String.valueOf(replay.get("jobId"));
            assertEquals("up",ServerRuntime.JSON.valueToTree(runtime.sutMetrics.snapshotForExecution(replayJob)).path("queries").get(0).path("query").asText(),
                    "A rerun of a dispatched occurrence keeps that Job's pinned SUT Metrics snapshot.");
            await(runtime,replayJob);
        }
    }
    @Test void sutMetricsCollectionLifecycleRecoversWhenTheServerRestarts() throws Exception {
        Fixture fixture=fixture();String pendingJob="J0000000000000083",collectingJob="J0000000000000084";
        writeSutMetricsConfig(fixture,true,simplePrometheusMetricSource("up"),simplePackageProfile("base","metric-app"));
        try(ServerRuntime runtime=fixture.open()) {
            Map<String,Object> scenario=Map.of("schemaVersion","att-load-observability/v1","collections",List.of(Map.of("profile","base","targetIds",List.of("SIMPLE"))),
                    "collection",Map.of("mode","post-run","step","30s","before","1m","after","1m"));
            Map<String,Object> snapshot=runtime.sutMetrics.resolveScenario(scenario,"alice",false,
                    packageCallContext(runtime,"owner",fixture.ownerRoot,"SIT"));
            for(String id:List.of(pendingJob,collectingJob)) {
                Path jobDirectory=Files.createDirectories(runtime.config.dataDir.resolve("jobs").resolve(id).resolve("output")).getParent();
                Job job=new Job(id,"load","owner","alice",new att.server.api.WorkerRequest(),new JobEvents(jobDirectory.resolve("events.jsonl"),100));
                job.status="PASS";job.finishedAt=Instant.now();runtime.store.insert(job,"{}");runtime.store.update(job);
                runtime.sutMetrics.writeSnapshot(id,snapshot);
            }
            Path collectingManifest=runtime.config.dataDir.resolve("jobs").resolve(collectingJob).resolve("sut-metrics/manifest.json");
            Map<String,Object> inProgress=runtime.sutMetrics.collectionStatus(collectingJob);
            inProgress.put("state","COLLECTING");inProgress.put("complete",Boolean.FALSE);
            runtime.sutMetrics.writeManifest(collectingManifest.getParent(),inProgress);
        }
        try(ServerRuntime restarted=fixture.open()) {
            Map<String,Object> pending=restarted.sutMetrics.collectionStatus(pendingJob);
            Map<String,Object> interrupted=restarted.sutMetrics.collectionStatus(collectingJob);
            assertEquals("UNAVAILABLE",pending.get("state"),"A terminal Job left at PENDING must receive an explicit result after restart.");
            assertEquals("FAILED",interrupted.get("state"),"A collection interrupted by restart must not remain COLLECTING forever.");
            assertEquals("SERVER_RESTART_INTERRUPTED",((List<Map<String,Object>>)interrupted.get("diagnostics")).get(0).get("code"));
        }
    }
    @Test void legacyScheduledDebugReplaysAsRunWithDebugModeAfterScheduleRemoval() throws Exception {
        Fixture fixture=fixture();
        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            var request=ServerRuntime.JSON.createObjectNode();request.put("packageId","p");request.putObject("target").put("type","template").put("id","SIMPLE");request.putObject("input");
            Map<String,Object> draft=runtime.createDebugDraft(request,"alice");
            LoadSchedule schedule=runtime.createLoadSchedule(ServerRuntime.JSON.valueToTree(Map.of("name","Legacy Debug","packageId","p","jobType","debug","draftId",draft.get("draftId"),"timezone","UTC","cron","0 2 * * *","enabled",false)),"alice");
            String original=String.valueOf(runtime.triggerLoadSchedule(schedule.id,"alice").get("jobId"));await(runtime,original);
            assertEquals(schedule.id,runtime.jobReplay(original,"alice").get("originatingScheduleId"));
            runtime.deleteLoadSchedule(schedule.id,"alice");
            Map<String,Object> review=runtime.createJobReplayDraft(original,"alice");
            assertEquals("run",ServerRuntime.JSON.valueToTree(review.get("definition")).path("executionType").asText());
            assertEquals(true,ServerRuntime.JSON.valueToTree(review.get("definition")).path("options").path("debug").asBoolean());
            assertNotNull(review.get("intentId"),"Runnable replay reviews include a confirmation intent");
            String id=String.valueOf(runtime.rerunJob(original,replayConfirmation(review,true,null),"alice").get("jobId"));await(runtime,id);
            assertEquals("run",runtime.jobRecord(id).get("command"));assertFalse(runtime.jobReplay(id,"alice").containsKey("originatingScheduleId"));
        }
    }

    @Test void liveSourceProvenanceSurvivesRestartAndRejectsStrictMismatchWithoutFallback() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(liveReplayIdentityReady(),
                "Live-source replay provenance checks require Linux and a known build identity");
        Fixture fixture=fixture();
        String original;
        Path changed=fixture.root.resolve("templates/SIMPLE/template.yaml");
        byte[] approvedBytes=Files.readAllBytes(changed);
        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            original=submitSimpleRun(runtime,"alice");
            JobExecutionSpec spec=JobExecutionSpec.parse(runtime.store.executionSpec(original).get("spec"));
            LiveSourceReplayProvenance provenance=spec.liveSourceProvenance();
            assertNotNull(provenance,"A known Server commit must persist live-source replay provenance");
            assertFalse(spec.json().contains(fixture.root.toString()));
            assertFalse(spec.json().contains("once"));
            assertFalse(provenance.view().containsKey("expiresAt"));
            assertFalse(provenance.view().containsKey("packageRegistryGeneration"));
            Map<String,Object> stable=apiRequest(runtime,"POST","/jobs/"+original+"/replay-draft","alice",Map.of());
            assertEquals(201,stable.get("status"),stable.toString());
            JobSourceClosureStore.SourceSnapshot accepted=runtime.sourceSnapshotForOwner(
                    JobSourceClosureStore.JOB_OWNER_PREFIX+original);
            String acceptedDigest=LiveSourceIdentity.sourceDigest("p",accepted.packageRoot,accepted.configRoot,
                    accepted.workerConfigPath,accepted.packageLogicalPaths,accepted.configLogicalPaths);
            assertEquals(acceptedDigest,provenance.sourceDigest,"Replay provenance must identify the accepted Worker bytes");
            Files.writeString(changed,Files.readString(changed)+"# post-acceptance live edit\n");
            Path runtimeConfig=fixture.server.getParent().resolve("unified-runtime/config/config.yaml");
            String changedLiveDigest=LiveSourceIdentity.sourceDigest("p",fixture.root,
                    ServerConfig.runtimeConfigRoot(runtimeConfig),runtimeConfig,accepted.packageLogicalPaths,
                    accepted.configLogicalPaths);
            assertNotEquals(acceptedDigest,changedLiveDigest,"Fixture must differ from its accepted source");
            Map<String,Object> rechecked=runtime.captureAcceptedSourceProvenance("p","SIT",spec.definition(),
                    accepted.packageLogicalPaths,accepted.configLogicalPaths,"alice",runtime.packageRegistry.snapshot(),accepted);
            assertNotNull(rechecked);
            assertEquals(acceptedDigest,rechecked.get("sourceDigest"),"Post-capture live edits must not retarget provenance");
            assertNotEquals(changedLiveDigest,rechecked.get("sourceDigest"));
            Files.write(changed,approvedBytes);
        }
        try(ServerRuntime runtime=fixture.open()) {
            Map<String,Object> restarted=apiRequest(runtime,"POST","/jobs/"+original+"/replay-draft","alice",Map.of());
            assertEquals(201,restarted.get("status"),restarted.toString());
            long jobsBefore=jobCount(runtime,"alice");
            Files.writeString(changed,Files.readString(changed)+"# live source changed\n");
            Map<String,Object> strict=apiRequest(runtime,"POST","/jobs/"+original+"/replay-draft","alice",Map.of("sourcePolicy","strict"));
            assertApiError(strict,409,"ATT-SERVER-REPLAY-REVISION-CONFLICT");
            assertEquals(jobsBefore,jobCount(runtime,"alice"));
            Map<String,Object> current=apiRequest(runtime,"POST","/jobs/"+original+"/replay-draft","alice",Map.of("sourcePolicy","current"));
            assertEquals(201,current.get("status"),current.toString());
            Files.write(changed,approvedBytes);
            Map<String,Object> restored=apiRequest(runtime,"POST","/jobs/"+original+"/replay-draft","alice",
                    Map.of("sourcePolicy","strict"));
            assertEquals(201,restored.get("status"),restored.toString());
            assertEquals(jobsBefore,jobCount(runtime,"alice"));
        }
    }

    @Test void strictReplayKeepsRegistrationBindingAcrossUnrelatedRegistryChangeRestoreAndRepoint() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(liveReplayIdentityReady(),
                "Live-source replay provenance checks require Linux and a known build identity");
        Fixture fixture=fixture();
        String original;
        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            original=submitSimpleRun(runtime,"alice");
        }
        Path extraRoot=Files.createDirectories(temp.resolve("extra-package")).toRealPath();
        Files.writeString(extraRoot.resolve("package.yaml"),"schemaVersion: att-package/v1\n");
        String yaml=Files.readString(fixture.server);
        String extra=yaml.replace("allowedRoots: [","allowedRoots: ["+ServerRuntimeTestSupport.yaml(extraRoot)+", ")
                .replace("    owner: ","    extra: "+ServerRuntimeTestSupport.yaml(extraRoot)+"\n    owner: ");
        assertNotEquals(yaml,extra,"Registry fixture must accept an unrelated Package registration");
        Files.writeString(fixture.server,extra);
        try(ServerRuntime runtime=fixture.open()) {
            assertNotNull(runtime.packageRoot("extra"));
            Map<String,Object> unrelated=apiRequest(runtime,"POST","/jobs/"+original+"/replay-draft","alice",Map.of("sourcePolicy","strict"));
            assertEquals(201,unrelated.get("status"),unrelated.toString());
        }

        Path repointRoot=Files.createDirectories(temp.resolve("repoint-package")).toRealPath();
        try(var paths=Files.walk(fixture.root)) {
            for(Path source:(Iterable<Path>)paths::iterator) {
                Path target=repointRoot.resolve(fixture.root.relativize(source));
                if(Files.isDirectory(source))Files.createDirectories(target);
                else Files.copy(source,target);
            }
        }
        String repointedYaml=Files.readString(fixture.server)
                .replace("allowedRoots: [","allowedRoots: ["+ServerRuntimeTestSupport.yaml(repointRoot)+", ")
                .replace("    p: "+ServerRuntimeTestSupport.yaml(fixture.root),"    p: "+ServerRuntimeTestSupport.yaml(repointRoot));
        Files.writeString(fixture.server,repointedYaml);
        try(ServerRuntime runtime=fixture.open()) {
            assertNotNull(runtime.packageRoot("p"));
            Map<String,Object> repointed=apiRequest(runtime,"POST","/jobs/"+original+"/replay-draft","alice",Map.of("sourcePolicy","strict"));
            assertApiError(repointed,409,"ATT-SERVER-REPLAY-REGISTRATION-CHANGED");
        }

        Files.writeString(fixture.server,Files.readString(fixture.server).replace("    p: "+ServerRuntimeTestSupport.yaml(repointRoot),"    p: "+ServerRuntimeTestSupport.yaml(fixture.root)));
        try(ServerRuntime runtime=fixture.open()) {
            assertNotNull(runtime.packageRoot("p"));
            Map<String,Object> restored=apiRequest(runtime,"POST","/jobs/"+original+"/replay-draft","alice",Map.of("sourcePolicy","strict"));
            assertEquals(201,restored.get("status"),restored.toString());
        }

        Files.writeString(fixture.server,Files.readString(fixture.server).replace("    p: "+ServerRuntimeTestSupport.yaml(fixture.root)+"\n",""));
        try(ServerRuntime runtime=fixture.open()) {
            try { assertNull(runtime.packageRoot("p")); }
            catch(RuntimeException missing) { assertNotNull(missing); }
            Map<String,Object> revoked=apiRequest(runtime,"POST","/jobs/"+original+"/replay-draft","alice",Map.of("sourcePolicy","strict"));
            assertTrue(((Number)revoked.get("status")).intValue()>=400,revoked.toString());
            assertNotEquals(201,revoked.get("status"));
        }
    }

    @Test void syntheticRunAndRerunPersistAcceptedSourceProvenance() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(ServerBuildInfo.GIT_COMMIT.matches("[a-f0-9]{40}"),
                "Accepted source provenance requires a known test build identity");
        Fixture fixture=fixture();
        java.util.logging.Logger serverLog=java.util.logging.Logger.getLogger(ServerRuntime.class.getName());
        java.util.logging.Level previousLevel=serverLog.getLevel();
        List<String> protectedLogs=new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.logging.Handler capture=new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord record){protectedLogs.add(record.getMessage());}
            @Override public void flush(){}
            @Override public void close(){}
        };
        serverLog.setLevel(java.util.logging.Level.ALL);serverLog.addHandler(capture);
        String original;
        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            original=submitSimpleRun(runtime,"alice");
            assertEquals("PASS",runtime.jobRecord(original).get("status"),runtime.resultRecord(original).toString());
            JobExecutionSpec originalSpec=JobExecutionSpec.parse(runtime.store.executionSpec(original).get("spec"));
            assertNotNull(originalSpec.liveSourceProvenance(),"The accepted synthetic RUN must persist provenance");
        }
        try(ServerRuntime runtime=fixture.open()) {
            assertEquals("PASS",runtime.jobRecord(original).get("status"),runtime.resultRecord(original).toString());
            JobExecutionSpec originalSpec=JobExecutionSpec.parse(runtime.store.executionSpec(original).get("spec"));
            assertNotNull(originalSpec.liveSourceProvenance(),"The accepted provenance must survive restart");
            Map<String,Object> review=runtime.createJobReplayDraft(original,"alice");
            String rerun=String.valueOf(runtime.rerunJob(original,replayConfirmation(review,true,"strict"),"alice").get("jobId"));
            await(runtime,rerun);
            assertEquals("PASS",runtime.jobRecord(rerun).get("status"),runtime.resultRecord(rerun).toString());
            JobExecutionSpec rerunSpec=JobExecutionSpec.parse(runtime.store.executionSpec(rerun).get("spec"));
            assertNotNull(rerunSpec.liveSourceProvenance(),"The synthetic Rerun must persist provenance");
            assertEquals(originalSpec.liveSourceProvenance().sourceDigest,rerunSpec.liveSourceProvenance().sourceDigest,
                    "The synthetic Rerun must retain the accepted source identity");
            assertEquals(originalSpec.liveSourceProvenance().definitionDigest,rerunSpec.liveSourceProvenance().definitionDigest,
                    "The synthetic Rerun must retain the accepted definition identity");
            assertFalse(protectedLogs.stream().anyMatch(line->line.contains("stage=accepted-source.provenance")),
                    protectedLogs.toString());
        } finally {
            serverLog.removeHandler(capture);serverLog.setLevel(previousLevel);
        }
    }

    @Test void scheduleOccurrenceUsesRecordedLiveSourceAndMetadataEditKeepsIt() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(liveReplayIdentityReady(),
                "Live-source replay provenance checks require Linux and a known build identity");
        Fixture fixture=fixture();
        try(ServerRuntime runtime=fixture.open()) {
            users(runtime);
            String original=submitSimpleRun(runtime,"alice");
            Map<String,Object> review=runtime.createJobReplayDraft(original,"alice");
            LoadSchedule schedule=runtime.createLoadSchedule(ServerRuntime.JSON.valueToTree(Map.of(
                    "name","live provenance","executionType","run","packageId","p","environment","SIT",
                    "draftId",review.get("draftId"),"timezone","UTC","cron","0 2 * * *","enabled",false,"packageChangePolicy","strict")),"alice");
            LoadSchedule stored=runtime.store.schedule(schedule.id);
            assertNotNull(stored.liveSourceProvenance);
            JobSourceClosureStore.SourceSnapshot accepted=runtime.sourceSnapshotForOwner(
                    JobSourceClosureStore.SCHEDULE_OWNER_PREFIX+stored.id+":"+stored.snapshotVersion);
            Path runtimeConfig=fixture.server.getParent().resolve("unified-runtime/config/config.yaml");
            String approvedLiveDigest=LiveSourceIdentity.sourceDigest("p",fixture.root,
                    ServerConfig.runtimeConfigRoot(runtimeConfig),runtimeConfig,
                    accepted.packageLogicalPaths,accepted.configLogicalPaths);
            assertEquals(approvedLiveDigest,stored.liveSourceProvenance.get("sourceDigest"),
                    "Schedule replay provenance must preserve approved live modes after accepted bytes are captured");
            Map<String,Object> publicView=runtime.loadScheduleView(stored);
            assertFalse(publicView.containsKey("liveSourceProvenance"));
            assertFalse(publicView.containsKey("packageRootIdentity"));
            runtime.updateLoadSchedule(schedule.id,ServerRuntime.JSON.valueToTree(Map.of("name","renamed live provenance")),"alice");
            assertEquals(stored.liveSourceProvenance,runtime.store.schedule(schedule.id).liveSourceProvenance);
            String scheduled=String.valueOf(runtime.triggerLoadSchedule(schedule.id,"alice").get("jobId"));
            await(runtime,scheduled);
            Path changed=fixture.root.resolve("templates/SIMPLE/template.yaml");
            Files.writeString(changed,Files.readString(changed)+"# schedule source changed\n");
            Map<String,Object> rejected=runtime.triggerLoadSchedule(schedule.id,"alice");
            assertNotEquals("submitted",String.valueOf(rejected.get("status")),rejected.toString());
        }
    }

    private static boolean liveReplayIdentityReady() {
        return System.getProperty("os.name","").toLowerCase(java.util.Locale.ROOT).contains("linux")
                &&ServerBuildInfo.GIT_COMMIT!=null&&!"unknown".equalsIgnoreCase(ServerBuildInfo.GIT_COMMIT);
    }

    private static String submitSimpleRun(ServerRuntime runtime,String principal) throws Exception {
        var definition=ServerRuntime.JSON.createObjectNode();
        definition.put("schemaVersion",RunDefinition.VERSION);definition.put("executionType","run");
        definition.put("packageId","p");definition.put("environment","SIT");
        definition.putObject("target").put("type","template").put("id","SIMPLE");definition.putObject("input");
        Map<String,Object> draft=runtime.createRunDraft(definition,principal);
        String id=String.valueOf(runtime.submitRunDraft(submit(String.valueOf(draft.get("draftId"))),principal,principal).get("jobId"));
        await(runtime,id);
        return id;
    }

    private static void assertApiError(Map<String,Object> response,int status,String code) {
        assertEquals(status,response.get("status"),response.toString());
        assertEquals(code,ServerRuntime.JSON.valueToTree(response.get("body")).path("error").path("code").asText(),response.toString());
    }

    private static Map<String,Object> apiRequest(ServerRuntime runtime,String method,String path,String principal,Map<String,Object> body) throws Exception {
        return apiRequest(runtime,method,path,principal,body,null);
    }

    private static Map<String,Object> apiRequest(ServerRuntime runtime,String method,String path,String principal,
                                                  Map<String,Object> body,String requestId) throws Exception {
        ServletContext context=servletProxy(ServletContext.class,(self,called,args)->"getAttribute".equals(called.getName())&&ServerBootstrap.RUNTIME.equals(args[0])?runtime:null);
        ApiServlet servlet=new ApiServlet();
        servlet.init(servletProxy(ServletConfig.class,(self,called,args)->"getServletContext".equals(called.getName())?context:null));
        byte[] requestBytes=ServerRuntime.JSON.writeValueAsBytes(body);ByteArrayInputStream requestBytesIn=new ByteArrayInputStream(requestBytes);
        ServletInputStream requestStream=new ServletInputStream() {
            @Override public boolean isFinished(){return requestBytesIn.available()==0;}
            @Override public boolean isReady(){return true;}
            @Override public void setReadListener(ReadListener listener){}
            @Override public int read(){return requestBytesIn.read();}
        };
        HttpServletRequest request=servletProxy(HttpServletRequest.class,(self,called,args)->{
            switch(called.getName()) {
                case "getPathInfo":return path;
                case "getServletContext":return context;
                case "getAttribute":return AuthService.IDENTITY.equals(args[0])?principal:null;
                case "getContentType":return "application/json";
                case "getInputStream":return requestStream;
                case "getHeader":return "X-Request-ID".equals(args[0])?requestId:null;
                case "getContextPath":return "";
                case "getRemoteAddr":return "127.0.0.1";
                case "getMethod":return method;
                default:return null;
            }
        });
        ByteArrayOutputStream responseBytes=new ByteArrayOutputStream();
        ServletOutputStream responseStream=new ServletOutputStream() {
            @Override public boolean isReady(){return true;}
            @Override public void setWriteListener(WriteListener listener){}
            @Override public void write(int value){responseBytes.write(value);}
        };
        Map<String,Object> response=new java.util.LinkedHashMap<>();response.put("status",200);
        HttpServletResponse responseProxy=servletProxy(HttpServletResponse.class,(self,called,args)->{
            if("setStatus".equals(called.getName()))response.put("status",args[0]);
            if("getOutputStream".equals(called.getName()))return responseStream;
            return null;
        });
        if("POST".equals(method))servlet.doPost(request,responseProxy);else servlet.doGet(request,responseProxy);
        response.put("body",ServerRuntime.JSON.readTree(responseBytes.toByteArray()));return response;
    }

    private static JsonNode replayConfirmation(Map<String,Object> review,boolean confirm,String sourcePolicy) {
        var body=ServerRuntime.JSON.createObjectNode();body.put("confirm",confirm);
        Object intent=review.get("intentId");if(intent!=null)body.put("intentId",String.valueOf(intent));
        if(sourcePolicy!=null)body.put("sourcePolicy",sourcePolicy);
        return body;
    }

    private static <T>T servletProxy(Class<T> type,InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},handler));
    }
}
