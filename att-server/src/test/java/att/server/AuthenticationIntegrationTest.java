package att.server;

import att.config.FrameworkConfig;
import att.config.FrameworkConfigLoader;
import att.config.SuiteConfigResolver;
import att.excel.ExcelTestSuiteLoader;
import att.snapshot.TestcaseSnapshotService;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.catalina.realm.MemoryRealm;
import org.apache.catalina.startup.Tomcat;
import org.apache.catalina.Context;
import org.apache.catalina.valves.RemoteIpValve;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import java.net.HttpURLConnection;
import java.net.URL;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.io.OutputStream;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Future;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.URI;
import static org.junit.jupiter.api.Assertions.*;

class AuthenticationIntegrationTest {
    @TempDir Path temp;
    private String previousAttHome;
    private String previousServerConfig;

    @BeforeEach void captureServerConfig() {previousServerConfig=System.getProperty("att.server.config");}
    @AfterEach void restoreAttHome() {
        if (previousAttHome == null) System.clearProperty("att.home");
        else System.setProperty("att.home", previousAttHome);
        restore(previousServerConfig);
    }

    @Test void trustedPackageRegistryHotReloadsWhileTomcatServesAndRetainsLastKnownGood() throws Exception {
        previousAttHome=System.getProperty("att.home");Path home=createLocalRuntime();System.setProperty("att.home",home.toString());
        Path packages=Files.createDirectories(temp.resolve("registry-packages"));
        Path first=Files.createDirectory(packages.resolve("first"));
        Path second=Files.createDirectory(packages.resolve("second"));
        Path repointed=Files.createDirectory(packages.resolve("repointed"));
        Files.createDirectory(packages.resolve("unregistered"));
        Path config=Files.writeString(temp.resolve("registry-server.yaml"),registryServerYaml(temp.resolve("registry-data"),packages,Map.of("alpha",first)));
        System.setProperty("att.server.config",config.toString());
        Path users=Files.writeString(temp.resolve("registry-users.xml"),"<tomcat-users></tomcat-users>");
        Tomcat tomcat=start(users,appDirectory("registry-hot-reload"),true);
        try {
            int port=tomcat.getConnector().getLocalPort();
            JsonNode initial=waitForRegistry(port,node->node.path("status").asText().equals("Ready")&&node.path("packages").size()==1);
            long initialGeneration=initial.path("generation").asLong();String initialRevision=initial.path("revision").asText();
            assertEquals(List.of("alpha"),registryIds(initial));
            assertTrue(getJson(port,"/att/api/v1/packages",null).toString().contains("alpha"));

            Files.writeString(config,registryServerYaml(temp.resolve("registry-data"),packages,Map.of("alpha",first,"beta",second)));
            JsonNode added=waitForRegistry(port,node->node.path("status").asText().equals("Ready")&&registryIds(node).equals(List.of("alpha","beta")));
            assertEquals(initialGeneration+1,added.path("generation").asLong());
            assertNotEquals(initialRevision,added.path("revision").asText());
            assertEquals(200,get(port,"/att/api/v1/health",null),"Tomcat continues serving throughout registry reload");
            assertEquals(404,get(port,"/att/api/v1/packages/unregistered",null),"An unregistered directory remains invisible");

            Path candidate=temp.resolve("registry-server.next.yaml");
            Files.writeString(candidate,registryServerYaml(temp.resolve("registry-data"),packages,Map.of("alpha",repointed)));
            Files.move(candidate,config,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            JsonNode changed=waitForRegistry(port,node->node.path("status").asText().equals("Ready")&&registryIds(node).equals(List.of("alpha"))
                    &&node.path("generation").asLong()==initialGeneration+2);
            assertNotEquals(added.path("revision").asText(),changed.path("revision").asText());

            String lastKnownGood=changed.path("revision").asText();
            Files.writeString(config,"server: [partial");
            JsonNode invalid=waitForRegistry(port,node->node.path("status").asText().equals("Invalid"));
            assertEquals(lastKnownGood,invalid.path("revision").asText());
            assertEquals(List.of("alpha"),registryIds(invalid));
            assertFalse(invalid.toString().contains(temp.toString()),"Registry status must not leak server paths");
            assertEquals(200,get(port,"/att/api/v1/health",null));
        } finally {tomcat.stop();tomcat.destroy();restore(previousServerConfig);}
    }

    @Test void packageManifestHttpPublicationEnforcesCsrfOwnerRevocationAndConflict() throws Exception {
        previousAttHome=System.getProperty("att.home");Path home=createLocalRuntime();System.setProperty("att.home",home.toString());
        Path packages=Files.createDirectories(temp.resolve("manifest-packages"));Path pkg=Files.createDirectories(packages.resolve("business-folder"));
        Path adminPackage=Files.createDirectories(packages.resolve("admin-business"));
        Files.createDirectories(pkg.resolve("templates/TARGET"));Files.createDirectories(pkg.resolve("testcase"));
        Files.createDirectories(adminPackage.resolve("templates"));Files.createDirectories(adminPackage.resolve("testcase"));
        Files.writeString(pkg.resolve("templates/TARGET/template.yaml"),"schemaVersion: att-template/v3.6\nname: TARGET\n"
                +"description: owner Testcase source fixture\nactions: {note: {type: log, message: safe}}\n");
        String sidecar="schemaVersion: att-sidecar/v2.2\nid: cases\nexcel:\n  sheet: Cases\n  caseId: Case ID\n  tags: Tags\n  dataColumns: payload=Payload\n"
                +"stages:\n  - key: invoke\n    template: Template\n    dataColumns: request=Request\n";
        Files.writeString(pkg.resolve("testcase/cases.yaml"),sidecar);
        try(Workbook workbook=new XSSFWorkbook();OutputStream output=Files.newOutputStream(pkg.resolve("testcase/cases.xlsx"))) {
            Sheet sheet=workbook.createSheet("Cases");Row header=sheet.createRow(0);
            String[] columns={"Case ID","Tags","Payload","Template","Request"};
            for(int index=0;index<columns.length;index++)header.createCell(index).setCellValue(columns[index]);
            Row row=sheet.createRow(1);row.createCell(0).setCellValue("CASE_1");row.createCell(1).setCellValue("smoke");
            row.createCell(2).setCellValue("safe");row.createCell(3).setCellValue("TARGET");row.createCell(4).setCellValue("safe");
            workbook.write(output);
        }
        Path workbookPath=pkg.resolve("testcase/cases.xlsx");
        FrameworkConfig globalConfig=new FrameworkConfigLoader().load(home.resolve("config/config.yaml"),home,pkg,"SIT");
        FrameworkConfig suiteConfig=new SuiteConfigResolver(pkg,globalConfig).resolve(workbookPath);
        new TestcaseSnapshotService().write(workbookPath,suiteConfig,new ExcelTestSuiteLoader(suiteConfig).load(workbookPath));
        String original="# keep this comment and authored ordering\nschemaVersion: att-package/v1\ndefaultEnvironment: SIT\n";
        Files.writeString(pkg.resolve("package.yaml"),original);
        Files.writeString(adminPackage.resolve("package.yaml"),original);
        Path data=temp.resolve("manifest-data");Path config=Files.writeString(temp.resolve("manifest-server.yaml"),
                "server:\n  dataDir: "+yaml(data)+"\n  auth: {mode: local}\n  centralConfigurationEditingEnabled: true\n  security: {checkCrossOrigin: true}\n"
                +"  packageConfiguration: {sourceEditingEnabled: true}\n  inspection: {redaction: {sensitiveFieldPatterns: [\"^opaqueConfigValue$\"]}}\n"
                +"workers: {}\npackages:\n  allowedRoots: ["+yaml(packages)+"]\n  entries:\n"
                +"    owner:\n      path: "+yaml(pkg)+"\n      editors: [editor, admin]\n"
                +"    admin: "+yaml(adminPackage)+"\n");
        System.setProperty("att.server.config",config.toString());
        Path users=Files.writeString(temp.resolve("manifest-users.xml"),"<tomcat-users></tomcat-users>");
        Tomcat tomcat=start(users,appDirectory("manifest-http"));
        try {
            int port=tomcat.getConnector().getLocalPort();String origin="http://localhost:"+port;HttpClient client=HttpClient.newHttpClient();
            String password="manifest publication secure password";
            String bootstrap=ServerRuntime.JSON.writeValueAsString(Map.of("token",Files.readString(data.resolve("bootstrap-admin.token")).strip(),"loginId","admin","displayName","Admin","password",password));
            assertEquals(201,send(client,port,"POST","/att/api/v1/auth/bootstrap",origin,null,bootstrap).statusCode());
            ManifestSession admin=manifestLogin(client,port,"admin",password);
            for(String login:List.of("owner","editor","other")) {
                String body=ServerRuntime.JSON.writeValueAsString(Map.of("loginId",login,"displayName",login,"password",password,"role","USER"));
                assertEquals(201,sendWithCookie(client,port,"POST","/att/api/v1/auth/users",admin.cookie,origin,admin.csrf,body).statusCode());
            }
            ManifestSession owner=manifestLogin(client,port,"owner",password),editor=manifestLogin(client,port,"editor",password),
                    other=manifestLogin(client,port,"other",password);
            String base="/att/api/v1/packages/owner/package-configuration";
            assertEquals(401,send(client,port,"GET",base+"/source",null,null,null).statusCode());
            HttpResponse<String> source=sendWithCookie(client,port,"GET",base+"/source",owner.cookie,null,null,null);
            assertEquals(200,source.statusCode(),source.body());
            String digest=ServerRuntime.JSON.readTree(source.body()).path("manifestDigest").asText();assertTrue(digest.matches("[a-f0-9]{64}"));
            String rawPath="/att/api/v1/packages/owner/authoring-source?type=manifest";
            HttpResponse<String> raw=sendWithCookie(client,port,"GET",rawPath,owner.cookie,null,null,null);
            assertEquals(200,raw.statusCode(),raw.body());assertEquals(original,ServerRuntime.JSON.readTree(raw.body()).path("text").asText());
            assertEquals(ServerRuntime.JSON.readTree(raw.body()).path("sourceEtag").asText(),raw.headers().firstValue("ETag").orElseThrow());
            assertEquals("private, no-store",raw.headers().firstValue("Cache-Control").orElseThrow());
            HttpResponse<String> caseList=sendWithCookie(client,port,"GET","/att/api/v1/packages/owner/resources?type=case",owner.cookie,null,null,null);
            assertEquals(200,caseList.statusCode(),caseList.body());
            JsonNode caseItems=ServerRuntime.JSON.readTree(caseList.body()).path("items");String caseResourceId=null;
            for(JsonNode item:caseItems)if("ready".equals(item.path("state").asText()))caseResourceId=item.path("resourceId").asText();
            assertNotNull(caseResourceId,caseList.body());
            String testcaseSourcePath="/att/api/v1/packages/owner/authoring-source?type=testcase&resourceId="
                    +caseResourceId+"&selector=sidecar";
            HttpResponse<String> testcaseSource=sendWithCookie(client,port,"GET",testcaseSourcePath,owner.cookie,null,null,null);
            assertEquals(200,testcaseSource.statusCode(),testcaseSource.body());
            assertEquals(sidecar,ServerRuntime.JSON.readTree(testcaseSource.body()).path("text").asText());
            assertEquals(ServerRuntime.JSON.readTree(testcaseSource.body()).path("sourceEtag").asText(),
                    testcaseSource.headers().firstValue("ETag").orElseThrow());
            assertEquals(404,sendWithCookie(client,port,"GET",testcaseSourcePath+"&path=testcase%2Fother.yaml",
                    owner.cookie,null,null,null).statusCode(),"The Testcase selector does not accept caller-supplied paths");
            assertEquals(403,sendWithCookie(client,port,"GET",rawPath,other.cookie,null,null,null).statusCode());
            assertEquals(403,sendWithCookie(client,port,"GET",rawPath,admin.cookie,null,null,null).statusCode(),"ADMIN does not receive Package USER or owner access");
            assertEquals(403,sendWithCookie(client,port,"GET","/att/api/v1/packages/admin/authoring-source?type=manifest",admin.cookie,null,null,null).statusCode(),
                    "A matching ADMIN login remains outside Package USER owner permissions");
            assertEquals(403,sendWithCookie(client,port,"POST","/att/api/v1/jobs/run",admin.cookie,origin,admin.csrf,"{}").statusCode(),
                    "A local ADMIN does not acquire RUN permission from being active");
            assertEquals(403,sendWithCookie(client,port,"POST","/att/api/v1/jobs/load",admin.cookie,origin,admin.csrf,"{}").statusCode(),
                    "A local ADMIN does not acquire LOAD permission from being active");
            assertEquals(202,sendWithCookie(client,port,"POST","/att/api/v1/jobs/run",other.cookie,origin,other.csrf,
                    "{\"packageId\":\"owner\",\"all\":true}").statusCode(),
                    "Another active USER retains operational RUN rights for the registered Package");
            assertEquals(401,send(client,port,"GET",rawPath,null,null,null).statusCode());
            assertEquals(404,sendWithCookie(client,port,"GET",rawPath+"&redacted=false",owner.cookie,null,null,null).statusCode());
            assertEquals(200,sendWithCookie(client,port,"GET","/att/api/v1/configuration/declared",admin.cookie,null,null,null).statusCode(),
                    "ADMIN may inspect the safe Central Runtime Config projection");
            assertEquals(403,sendWithCookie(client,port,"GET","/att/api/v1/configuration/authoring-source?path=config%2Fconfig.yaml",owner.cookie,null,null,null).statusCode(),
                    "Package owners do not receive Central Runtime Config authoring access");
            String centralPath="/att/api/v1/configuration/authoring-source?path=config%2Fconfig.yaml";
            Path centralSource=home.resolve("config/config.yaml");String centralText=Files.readString(centralSource);
            HttpResponse<String> central=sendWithCookie(client,port,"GET",centralPath,admin.cookie,null,null,null);
            assertEquals(200,central.statusCode(),central.body());
            assertEquals(centralText,ServerRuntime.JSON.readTree(central.body()).path("text").asText());
            assertEquals("private, no-store",central.headers().firstValue("Cache-Control").orElseThrow());
            assertEquals(200,sendWithCookie(client,port,"GET","/att/api/v1/configuration/source-history",admin.cookie,null,null,null).statusCode());
            assertEquals(403,sendWithCookie(client,port,"GET","/att/api/v1/configuration/source-history",owner.cookie,null,null,null).statusCode());
            List<String> embeddedProtectedRecords=List.of(
                    "schemaVersion: att-package/v1\npayload: |\n  classification: secret\n  value: route-block-canary\n",
                    "schemaVersion: att-package/v1\npayload: >\n  classification: secret\n  value: route-folded-canary\n",
                    "schemaVersion: att-package/v1\npayload: |\n  <payload>{&quot;classification&quot;:&quot;secret&quot;,&quot;value&quot;:&quot;route-xml-text-canary&quot;}</payload>\n",
                    "schemaVersion: att-package/v1\npayload: |\n  <payload value=\"{&quot;classification&quot;:&quot;secret&quot;,&quot;value&quot;:&quot;route-xml-attribute-canary&quot;}\"/>\n",
                    "schemaVersion: att-package/v1\npayload: |\n  <payload><![CDATA[{\"classification\":\"secret\",\"value\":\"route-xml-cdata-canary\"}]]></payload>\n",
                    "schemaVersion: att-package/v1\npayload: |\n  records:\n    opaqueConfigValue: route-configured-canary\n",
                    "schemaVersion: att-package/v1\npayload: \"{\\\"classification\\\":\\\"secret\\\",\\\"value\\\":\\\"route-escaped-canary\\\"}\"\n");
            boolean firstEmbedded=true;
            for(String embedded:embeddedProtectedRecords) {
                Files.writeString(pkg.resolve("package.yaml"),embedded);
                HttpResponse<String> unchanged=sendWithCookie(client,port,"GET",rawPath,owner.cookie,null,null,null);
                if(firstEmbedded) {
                    assertEquals(200,unchanged.statusCode(),unchanged.body());
                    assertEquals(original,ServerRuntime.JSON.readTree(unchanged.body()).path("text").asText());
                    firstEmbedded=false;
                } else {
                    assertEquals(404,unchanged.statusCode(),unchanged.body());
                }
                HttpResponse<String> imported=sendWithCookie(client,port,"POST",
                        "/att/api/v1/packages/owner/configured-source/import",owner.cookie,origin,owner.csrf,"{}");
                assertEquals(201,imported.statusCode(),imported.body());
                assertEquals(404,sendWithCookie(client,port,"GET",rawPath,owner.cookie,null,null,null).statusCode(),
                        "The owner-only Package source route must withhold protected embedded scalar content");
                Files.writeString(centralSource,embedded);
                HttpResponse<String> centralMirrorEdit=sendWithCookie(client,port,"GET",centralPath,admin.cookie,null,null,null);
                assertEquals(200,centralMirrorEdit.statusCode(),centralMirrorEdit.body());
                assertEquals(centralText,ServerRuntime.JSON.readTree(centralMirrorEdit.body()).path("text").asText(),
                        "Central authoring reads only the active approved revision, not direct deployment-mirror edits");
            }
            Files.writeString(pkg.resolve("package.yaml"),original);Files.writeString(centralSource,centralText);
            HttpResponse<String> restoredMirror=sendWithCookie(client,port,"POST",
                    "/att/api/v1/packages/owner/configured-source/import",owner.cookie,origin,owner.csrf,"{}");
            assertEquals(201,restoredMirror.statusCode(),restoredMirror.body());
            String candidate="schemaVersion: att-package/v1\ndefaultEnvironment: SIT\ndefaults: {timeoutMs: 12000}\n";
            String body=ServerRuntime.JSON.writeValueAsString(Map.of("source",candidate,"expectedManifestDigest",digest));
            assertEquals(403,sendWithCookie(client,port,"POST",base+"/drafts",owner.cookie,origin,null,body).statusCode());
            assertEquals(403,sendWithCookie(client,port,"POST",base+"/drafts",owner.cookie,"https://attacker.example",owner.csrf,body).statusCode());
            assertEquals(403,sendWithCookie(client,port,"POST",base+"/drafts",other.cookie,origin,other.csrf,body).statusCode());
            assertEquals(403,sendWithCookie(client,port,"POST",base+"/drafts",admin.cookie,origin,admin.csrf,body).statusCode());
            HttpResponse<String> staged=sendWithCookie(client,port,"POST",base+"/drafts",owner.cookie,origin,owner.csrf,body);
            assertEquals(200,staged.statusCode(),staged.body());String id=ServerRuntime.JSON.readTree(staged.body()).path("draftId").asText();
            assertEquals(original,Files.readString(pkg.resolve("package.yaml")));
            for(String action:List.of("validate","review")) {
                HttpResponse<String> response=sendWithCookie(client,port,"POST",base+"/drafts/"+id+"/"+action,owner.cookie,origin,owner.csrf,"{}");
                assertEquals(200,response.statusCode(),response.body());assertEquals(original,Files.readString(pkg.resolve("package.yaml")));
            }
            HttpResponse<String> published=sendWithCookie(client,port,"POST",base+"/drafts/"+id+"/publish",owner.cookie,origin,owner.csrf,"{}");
            assertEquals(200,published.statusCode(),published.body());assertEquals(candidate,Files.readString(pkg.resolve("package.yaml")));
            assertEquals(200,sendWithCookie(client,port,"GET",base+"/history",owner.cookie,null,null,null).statusCode());
            String currentManifestDigest=PackageManifestPublisher.digest(candidate.getBytes(StandardCharsets.UTF_8));
            String rollbackBody=ServerRuntime.JSON.writeValueAsString(Map.of("revision",digest,"expectedManifestDigest",currentManifestDigest));
            HttpResponse<String> rollback=sendWithCookie(client,port,"POST",base+"/rollback",owner.cookie,origin,owner.csrf,rollbackBody);
            assertEquals(200,rollback.statusCode(),rollback.body());String rollbackId=ServerRuntime.JSON.readTree(rollback.body()).path("draftId").asText();
            String rollbackSourcePath=base+"/drafts/"+rollbackId+"/source";
            assertEquals(403,sendWithCookie(client,port,"GET",rollbackSourcePath,other.cookie,null,null,null).statusCode());
            assertEquals(403,sendWithCookie(client,port,"GET",rollbackSourcePath,admin.cookie,null,null,null).statusCode());
            HttpResponse<String> rollbackSource=sendWithCookie(client,port,"GET",rollbackSourcePath,owner.cookie,null,null,null);
            assertEquals(200,rollbackSource.statusCode(),rollbackSource.body());
            assertEquals("private, no-store",rollbackSource.headers().firstValue("Cache-Control").orElseThrow());
            JsonNode rollbackSourceBody=ServerRuntime.JSON.readTree(rollbackSource.body());
            assertEquals(rollbackId,rollbackSourceBody.path("draftId").asText());
            assertEquals(original,rollbackSourceBody.path("source").asText());
            assertEquals(digest,rollbackSourceBody.path("sourceDigest").asText());
            assertEquals(currentManifestDigest,rollbackSourceBody.path("expectedManifestDigest").asText());
            HttpResponse<String> discardedRollback=sendWithCookie(client,port,"POST",base+"/drafts/"+rollbackId+"/discard",owner.cookie,origin,owner.csrf,"{}");
            assertEquals(200,discardedRollback.statusCode(),discardedRollback.body());
            String sourceHistoryPath="/att/api/v1/packages/owner/source-history";
            HttpResponse<String> sourceHistory=sendWithCookie(client,port,"GET",sourceHistoryPath,owner.cookie,null,null,null);
            assertEquals(200,sourceHistory.statusCode(),sourceHistory.body());
            assertEquals("private, no-store",sourceHistory.headers().firstValue("Cache-Control").orElseThrow());
            JsonNode sourceHistoryBody=ServerRuntime.JSON.readTree(sourceHistory.body());
            assertTrue(sourceHistoryBody.path("currentSourceRevision").isTextual());
            assertTrue(sourceHistoryBody.path("registryRevision").isTextual());
            assertEquals(ChangeSetPublisher.MAX_HISTORY_RECORDS,sourceHistoryBody.path("retention").path("transactionLimit").asInt());
            assertEquals("within_limit",sourceHistoryBody.path("retention").path("state").asText());
            JsonNode publication=sourceHistoryBody.path("items").get(0);
            String beforeSnapshot=publication.path("beforeSnapshotId").asText();
            String afterSnapshot=publication.path("afterSnapshotId").asText();
            assertTrue(publication.path("changedResources").toString().contains("package.yaml"));
            String diffPath=sourceHistoryPath+"/diff?beforeSnapshotId="+beforeSnapshot+"&afterSnapshotId="+afterSnapshot+"&path=package.yaml";
            HttpResponse<String> sourceDiff=sendWithCookie(client,port,"GET",diffPath,owner.cookie,null,null,null);
            assertEquals(200,sourceDiff.statusCode(),sourceDiff.body());
            assertEquals(original,ServerRuntime.JSON.readTree(sourceDiff.body()).path("items").get(0).path("beforeContent").asText());
            assertEquals(candidate,ServerRuntime.JSON.readTree(sourceDiff.body()).path("items").get(0).path("afterContent").asText());
            HttpResponse<String> safeHistory=sendWithCookie(client,port,"GET",sourceHistoryPath,other.cookie,null,null,null);
            assertEquals(200,safeHistory.statusCode(),safeHistory.body());
            assertFalse(safeHistory.body().contains("package.yaml"));assertFalse(safeHistory.body().contains("defaultEnvironment"));
            assertTrue(ServerRuntime.JSON.readTree(safeHistory.body()).path("items").get(0).path("changedResourceCount").asInt()>0);
            HttpResponse<String> safeDiff=sendWithCookie(client,port,"GET",diffPath,other.cookie,null,null,null);
            assertEquals(200,safeDiff.statusCode(),safeDiff.body());
            assertEquals(Boolean.FALSE,ServerRuntime.JSON.readTree(safeDiff.body()).path("items").get(0).path("contentAvailable").asBoolean());

            String restoreBody=ServerRuntime.JSON.writeValueAsString(Map.of("snapshotId",beforeSnapshot,
                    "expectedSourceRevision",sourceHistoryBody.path("currentSourceRevision").asText(),
                    "registryRevision",sourceHistoryBody.path("registryRevision").asText()));
            HttpResponse<String> restore=sendWithCookie(client,port,"POST",sourceHistoryPath+"/restore",owner.cookie,origin,owner.csrf,restoreBody);
            assertEquals(201,restore.statusCode(),restore.body());
            String restoreId=ServerRuntime.JSON.readTree(restore.body()).path("changeSetId").asText();
            for(String action:List.of("validate","review")) {
                HttpResponse<String> response=sendWithCookie(client,port,"POST","/att/api/v1/packages/owner/change-sets/"+restoreId+"/"+action,
                        owner.cookie,origin,owner.csrf,"{}");
                assertEquals(200,response.statusCode(),response.body());
            }
            HttpResponse<String> restored=sendWithCookie(client,port,"POST","/att/api/v1/packages/owner/change-sets/"+restoreId+"/publish",
                    owner.cookie,origin,owner.csrf,"{}");
            assertEquals(200,restored.statusCode(),restored.body());assertEquals(original,Files.readString(pkg.resolve("package.yaml")));
            JsonNode restoreHistory=ServerRuntime.JSON.readTree(sendWithCookie(client,port,"GET",sourceHistoryPath,owner.cookie,null,null,null).body());
            assertEquals("SOURCE_RESTORE_PUBLISH",restoreHistory.path("items").get(0).path("action").asText());
            assertEquals(beforeSnapshot,restoreHistory.path("items").get(0).path("restoredFromSnapshotId").asText());
            HttpResponse<String> firstHistoryPage=sendWithCookie(client,port,"GET",sourceHistoryPath+"?offset=0&limit=1",owner.cookie,null,null,null);
            assertEquals(200,firstHistoryPage.statusCode(),firstHistoryPage.body());
            JsonNode firstHistoryPageBody=ServerRuntime.JSON.readTree(firstHistoryPage.body());
            assertEquals(1,firstHistoryPageBody.path("items").size());assertEquals(10,firstHistoryPageBody.path("total").asInt());
            assertTrue(firstHistoryPageBody.path("hasMore").asBoolean(),"The first history page reports another retained transaction");
            HttpResponse<String> secondHistoryPage=sendWithCookie(client,port,"GET",sourceHistoryPath+"?offset=1&limit=1",owner.cookie,null,null,null);
            assertEquals(200,secondHistoryPage.statusCode(),secondHistoryPage.body());
            JsonNode secondHistoryPageBody=ServerRuntime.JSON.readTree(secondHistoryPage.body());
            assertEquals(1,secondHistoryPageBody.path("items").size());assertTrue(secondHistoryPageBody.path("hasMore").asBoolean());
            assertEquals(publication.path("transactionId").asText(),secondHistoryPageBody.path("items").get(0).path("transactionId").asText());

            HttpResponse<String> editorPackages=sendWithCookie(client,port,"GET","/att/api/v1/packages",editor.cookie,null,null,null);
            assertEquals(200,editorPackages.statusCode(),editorPackages.body());
            JsonNode editorPackage=null;
            for(JsonNode item:ServerRuntime.JSON.readTree(editorPackages.body()).path("items"))
                if("owner".equals(item.path("packageId").asText()))editorPackage=item;
            assertNotNull(editorPackage,editorPackages.body());
            assertTrue(editorPackage.path("canEditPackageContent").asBoolean(),
                    "An active USER explicitly assigned to a Package receives the edit capability");

            HttpResponse<String> editorManifestSource=sendWithCookie(client,port,"GET",base+"/source",editor.cookie,null,null,null);
            assertEquals(200,editorManifestSource.statusCode(),editorManifestSource.body());
            String editorOriginalDigest=ServerRuntime.JSON.readTree(editorManifestSource.body()).path("manifestDigest").asText();
            assertEquals(PackageManifestPublisher.digest(original.getBytes(StandardCharsets.UTF_8)),editorOriginalDigest);
            String editorCandidate=original+"# published by assigned editor\n";
            String editorDraftBody=ServerRuntime.JSON.writeValueAsString(Map.of("source",editorCandidate,
                    "expectedManifestDigest",editorOriginalDigest));
            assertEquals(403,sendWithCookie(client,port,"POST",base+"/drafts",other.cookie,origin,other.csrf,editorDraftBody).statusCode(),
                    "An unassigned USER cannot stage Manifest edits");
            assertEquals(403,sendWithCookie(client,port,"POST",base+"/drafts",admin.cookie,origin,admin.csrf,editorDraftBody).statusCode(),
                    "An ADMIN listed as an editor does not receive Package USER edit authority");
            HttpResponse<String> editorStaged=sendWithCookie(client,port,"POST",base+"/drafts",editor.cookie,origin,editor.csrf,editorDraftBody);
            assertEquals(200,editorStaged.statusCode(),editorStaged.body());
            String editorDraftId=ServerRuntime.JSON.readTree(editorStaged.body()).path("draftId").asText();
            for(String action:List.of("validate","review")) {
                HttpResponse<String> response=sendWithCookie(client,port,"POST",base+"/drafts/"+editorDraftId+"/"+action,
                        editor.cookie,origin,editor.csrf,"{}");
                assertEquals(200,response.statusCode(),response.body());
            }
            HttpResponse<String> editorPublished=sendWithCookie(client,port,"POST",base+"/drafts/"+editorDraftId+"/publish",
                    editor.cookie,origin,editor.csrf,"{}");
            assertEquals(200,editorPublished.statusCode(),editorPublished.body());
            assertEquals(editorCandidate,Files.readString(pkg.resolve("package.yaml")));
            JsonNode editorManifestHistory=ServerRuntime.JSON.readTree(sendWithCookie(client,port,"GET",base+"/history",
                    editor.cookie,null,null,null).body()).path("items");
            assertTrue(java.util.stream.StreamSupport.stream(editorManifestHistory.spliterator(),false)
                    .anyMatch(item->editorOriginalDigest.equals(item.path("manifestDigest").asText())),
                    "The assigned editor can inspect shared Manifest revision history");
            String editorCandidateDigest=PackageManifestPublisher.digest(editorCandidate.getBytes(StandardCharsets.UTF_8));
            String editorRollbackBody=ServerRuntime.JSON.writeValueAsString(Map.of("revision",editorOriginalDigest,
                    "expectedManifestDigest",editorCandidateDigest));
            HttpResponse<String> editorRollback=sendWithCookie(client,port,"POST",base+"/rollback",editor.cookie,
                    origin,editor.csrf,editorRollbackBody);
            assertEquals(200,editorRollback.statusCode(),editorRollback.body());
            String editorRollbackId=ServerRuntime.JSON.readTree(editorRollback.body()).path("draftId").asText();
            for(String action:List.of("validate","review"))
                assertEquals(200,sendWithCookie(client,port,"POST",base+"/drafts/"+editorRollbackId+"/"+action,
                        editor.cookie,origin,editor.csrf,"{}").statusCode());
            HttpResponse<String> editorRestored=sendWithCookie(client,port,"POST",base+"/drafts/"+editorRollbackId+"/publish",
                    editor.cookie,origin,editor.csrf,"{}");
            assertEquals(200,editorRestored.statusCode(),editorRestored.body());
            assertEquals(original,Files.readString(pkg.resolve("package.yaml")),
                    "The assigned editor can publish a rollback from shared Manifest history");

            HttpResponse<String> editorCaseList=sendWithCookie(client,port,"GET","/att/api/v1/packages/owner/resources?type=case",
                    editor.cookie,null,null,null);
            assertEquals(200,editorCaseList.statusCode(),editorCaseList.body());
            String editorCaseResourceId=null;
            for(JsonNode item:ServerRuntime.JSON.readTree(editorCaseList.body()).path("items"))
                if("ready".equals(item.path("state").asText()))editorCaseResourceId=item.path("resourceId").asText();
            assertNotNull(editorCaseResourceId,editorCaseList.body());
            String editorTestcaseSourcePath="/att/api/v1/packages/owner/authoring-source?type=testcase&resourceId="
                    +editorCaseResourceId+"&selector=sidecar";
            HttpResponse<String> editorTestcaseSource=sendWithCookie(client,port,"GET",editorTestcaseSourcePath,
                    editor.cookie,null,null,null);
            assertEquals(200,editorTestcaseSource.statusCode(),editorTestcaseSource.body());
            JsonNode editorTestcaseSourceBody=ServerRuntime.JSON.readTree(editorTestcaseSource.body());
            assertEquals(sidecar,editorTestcaseSourceBody.path("text").asText());
            assertEquals(403,sendWithCookie(client,port,"GET",editorTestcaseSourcePath,other.cookie,null,null,null).statusCode(),
                    "An unassigned USER cannot read raw Testcase sidecars");
            assertEquals(403,sendWithCookie(client,port,"GET",editorTestcaseSourcePath,admin.cookie,null,null,null).statusCode(),
                    "An ADMIN listed as an editor cannot read raw Testcase sidecars");

            byte[] candidateWorkbookBytes;
            try(Workbook candidateWorkbook=new XSSFWorkbook(new ByteArrayInputStream(Files.readAllBytes(workbookPath)));
                ByteArrayOutputStream output=new ByteArrayOutputStream()) {
                candidateWorkbook.getSheet("Cases").getRow(1).getCell(2).setCellValue("published by shared editor");
                candidateWorkbook.write(output);candidateWorkbookBytes=output.toByteArray();
            }
            String editorChangeSetPath="/att/api/v1/packages/owner/change-sets";
            Map<String,Object> workbookOperation=Map.of("operation","replace","path","testcase/cases.xlsx",
                    "contentBase64",Base64.getEncoder().encodeToString(candidateWorkbookBytes));
            Map<String,Object> editorChangeSetBody=Map.of("baseSourceRevision",editorTestcaseSourceBody.path("baseSourceRevision").asText(),
                    "registryRevision",editorTestcaseSourceBody.path("registryRevision").asText(),"operations",List.of(workbookOperation));
            String editorChangeSetJson=ServerRuntime.JSON.writeValueAsString(editorChangeSetBody);
            assertEquals(403,sendWithCookie(client,port,"POST",editorChangeSetPath,other.cookie,origin,other.csrf,
                    editorChangeSetJson).statusCode(),"An unassigned USER cannot stage Testcase workbook changes");
            assertEquals(403,sendWithCookie(client,port,"POST",editorChangeSetPath,admin.cookie,origin,admin.csrf,
                    editorChangeSetJson).statusCode(),"An ADMIN cannot stage Testcase workbook changes");
            HttpResponse<String> editorChangeSet=sendWithCookie(client,port,"POST",editorChangeSetPath,editor.cookie,
                    origin,editor.csrf,editorChangeSetJson);
            assertEquals(201,editorChangeSet.statusCode(),editorChangeSet.body());
            String editorChangeSetId=ServerRuntime.JSON.readTree(editorChangeSet.body()).path("changeSetId").asText();
            String snapshotBody=ServerRuntime.JSON.writeValueAsString(Map.of(
                    "expectedSourceRevision",editorTestcaseSourceBody.path("baseSourceRevision").asText(),
                    "workbookPath","testcase/cases.xlsx",
                    "expectedWorkbookHash",sha256Bytes(candidateWorkbookBytes),
                    "expectedSidecarHash",sha256Bytes(sidecar.getBytes(StandardCharsets.UTF_8))));
            HttpResponse<String> generatedSnapshot=sendWithCookie(client,port,"POST",editorChangeSetPath+"/"+editorChangeSetId+"/generate-snapshot",
                    editor.cookie,origin,editor.csrf,snapshotBody);
            assertEquals(200,generatedSnapshot.statusCode(),generatedSnapshot.body());
            assertEquals("testcase/cases.xml",ServerRuntime.JSON.readTree(generatedSnapshot.body()).path("snapshotPath").asText());
            for(String action:List.of("validate","review")) {
                HttpResponse<String> response=sendWithCookie(client,port,"POST",editorChangeSetPath+"/"+editorChangeSetId+"/"+action,
                        editor.cookie,origin,editor.csrf,"{}");
                assertEquals(200,response.statusCode(),response.body());
            }
            HttpResponse<String> testcasePublished=sendWithCookie(client,port,"POST",editorChangeSetPath+"/"+editorChangeSetId+"/publish",
                    editor.cookie,origin,editor.csrf,"{}");
            assertEquals(200,testcasePublished.statusCode(),testcasePublished.body());
            assertArrayEquals(candidateWorkbookBytes,Files.readAllBytes(workbookPath));
            String publishedSnapshot=Files.readString(pkg.resolve("testcase/cases.xml"));
            assertTrue(publishedSnapshot.contains("published by shared editor"),publishedSnapshot);

            assertEquals(200,sendWithCookie(client,port,"DELETE","/att/api/v1/auth/users/editor",admin.cookie,
                    origin,admin.csrf,"{}").statusCode(),"Disabling a granted editor invalidates the active account");
            assertEquals(401,sendWithCookie(client,port,"GET","/att/api/v1/auth/me",editor.cookie,null,null,null).statusCode());
            assertEquals(401,sendWithCookie(client,port,"GET",base+"/source",editor.cookie,null,null,null).statusCode(),
                    "A disabled editor cannot retain privileged Package source access");

            for(boolean revoke:List.of(false,true)) {
                source=sendWithCookie(client,port,"GET",base+"/source",owner.cookie,null,null,null);
                digest=ServerRuntime.JSON.readTree(source.body()).path("manifestDigest").asText();
                body=ServerRuntime.JSON.writeValueAsString(Map.of("source",candidate+"# reviewed candidate\n","expectedManifestDigest",digest));
                staged=sendWithCookie(client,port,"POST",base+"/drafts",owner.cookie,origin,owner.csrf,body);assertEquals(200,staged.statusCode(),staged.body());
                id=ServerRuntime.JSON.readTree(staged.body()).path("draftId").asText();
                for(String action:List.of("validate","review"))assertEquals(200,sendWithCookie(client,port,"POST",base+"/drafts/"+id+"/"+action,owner.cookie,origin,owner.csrf,"{}").statusCode());
                if(revoke)assertEquals(200,sendWithCookie(client,port,"DELETE","/att/api/v1/auth/users/owner",admin.cookie,origin,admin.csrf,"{}").statusCode());
                else {
                    Files.writeString(pkg.resolve("package.yaml"),candidate+"# external publication\n");
                    HttpResponse<String> imported=sendWithCookie(client,port,"POST",
                            "/att/api/v1/packages/owner/configured-source/import",owner.cookie,origin,owner.csrf,"{}");
                    assertEquals(201,imported.statusCode(),imported.body());
                }
                String before=Files.readString(pkg.resolve("package.yaml"));
                published=sendWithCookie(client,port,"POST",base+"/drafts/"+id+"/publish",owner.cookie,origin,owner.csrf,"{}");
                assertEquals(revoke?401:409,published.statusCode(),published.body());assertEquals(before,Files.readString(pkg.resolve("package.yaml")));
            }
        } finally {try{tomcat.stop();}finally{tomcat.destroy();}}
    }

    @Test void packageSutMetricsResourceDraftApiRequiresOwnerAndAcceptsManifestActivationPair() throws Exception {
        previousAttHome=System.getProperty("att.home");Path home=createLocalRuntime();System.setProperty("att.home",home.toString());
        Path packages=Files.createDirectories(temp.resolve("package-sut-metrics-packages"));Path pkg=Files.createDirectories(packages.resolve("owner"));
        Files.createDirectories(pkg.resolve("templates"));Files.createDirectories(pkg.resolve("testcase"));
        String original="schemaVersion: att-package/v2\nmetadata: {name: Owner Package}\ndefaultEnvironment: SIT\n"
                +"observability: {metricSources: [], groups: [], profiles: []}\n";
        Files.writeString(pkg.resolve("package.yaml"),original);
        Path runtimeConfig=Files.createDirectories(temp.resolve("package-sut-metrics-runtime/config")).resolve("config.yaml");
        Files.createDirectories(temp.resolve("package-sut-metrics-runtime/config/sut-metrics"));
        Files.writeString(temp.resolve("package-sut-metrics-runtime/config/sut-metrics/prom.yaml"),
                "schemaVersion: att-sut-metrics-source/v1\nid: prom-main\nname: Local Prometheus\n"
                        +"url: http://localhost:9090\nreaders: [owner]\nreadRoles: [USER, ADMIN]\n");
        Files.writeString(runtimeConfig,"schemaVersion: att-config/v2.15\nenvironment: SIT\nenvironments:\n  SIT: {}\n"
                +"sutMetrics:\n  dataSources: [config/sut-metrics/prom.yaml]\n");
        Path data=temp.resolve("package-sut-metrics-data");Path config=Files.writeString(temp.resolve("package-sut-metrics-server.yaml"),
                "server:\n  dataDir: "+yaml(data)+"\n  auth: {mode: local}\n  security: {checkCrossOrigin: true}\n"
                +"  runtimeConfigPath: "+yaml(runtimeConfig)+"\n  inspection: {enabled: true}\n"
                +"  packageConfiguration: {sourceEditingEnabled: true}\nworkers: {}\npackages:\n  allowedRoots: ["+yaml(packages)+"]\n  entries: {owner: "+yaml(pkg)+"}\n");
        System.setProperty("att.server.config",config.toString());
        Path users=Files.writeString(temp.resolve("package-sut-metrics-users.xml"),"<tomcat-users></tomcat-users>");
        Tomcat tomcat=start(users,appDirectory("package-sut-metrics-http"));
        try {
            int port=tomcat.getConnector().getLocalPort();String origin="http://localhost:"+port;HttpClient client=HttpClient.newHttpClient();
            String password="package metrics owner secure password";
            String bootstrap=ServerRuntime.JSON.writeValueAsString(Map.of("token",Files.readString(data.resolve("bootstrap-admin.token")).strip(),"loginId","admin","displayName","Admin","password",password));
            assertEquals(201,send(client,port,"POST","/att/api/v1/auth/bootstrap",origin,null,bootstrap).statusCode());
            ManifestSession admin=manifestLogin(client,port,"admin",password);
            for(String login:List.of("owner","other")) {
                String body=ServerRuntime.JSON.writeValueAsString(Map.of("loginId",login,"displayName",login,"password",password,"role","USER"));
                assertEquals(201,sendWithCookie(client,port,"POST","/att/api/v1/auth/users",admin.cookie,origin,admin.csrf,body).statusCode());
            }
            ManifestSession owner=manifestLogin(client,port,"owner",password),other=manifestLogin(client,port,"other",password);
            String base="/att/api/v1/packages/owner/sut-metrics";
            HttpResponse<String> catalog=sendWithCookie(client,port,"GET",base+"/catalog",owner.cookie,null,null,null);
            assertEquals(200,catalog.statusCode(),catalog.body());
            JsonNode packageCatalog=ServerRuntime.JSON.readTree(catalog.body());
            assertEquals("owner",packageCatalog.path("packageId").asText());
            assertEquals(1,packageCatalog.path("resourceProvenance").size());
            assertEquals("package-catalog",packageCatalog.path("resourceProvenance").path(0).path("kind").asText());
            HttpResponse<String> source=sendWithCookie(client,port,"GET","/att/api/v1/packages/owner/package-configuration/source",owner.cookie,null,null,null);
            assertEquals(200,source.statusCode(),source.body());
            String manifestDigest=ServerRuntime.JSON.readTree(source.body()).path("manifestDigest").asText();
            assertTrue(manifestDigest.matches("[a-f0-9]{64}"));
            String candidate="schemaVersion: att-package/v2\nmetadata: {name: Owner Package}\ndefaultEnvironment: SIT\n"
                    +"observability:\n  metricSources:\n    - load/sut-metrics/sources/cpu.yaml\n  groups: []\n  profiles: []\n";
            String resource="schemaVersion: att-sut-metrics-metric-source/v1\nid: cpu\nname: CPU\n"
                    +"connection: {kind: DATA_SOURCE, id: prom-main}\n"
                    +"fetch: {id: cpu-range, mode: prometheus-range, query: up, parameters: {}, sampling: range, step: 30s}\n"
                    +"mapping:\n  labels: {retain: [instance]}\n  outputs:\n    - {id: up, title: Up, unit: count, kind: gauge, metricName: up}\n"
                    +"limits: {maxRows: 1024, maxSeries: 128, maxSamples: 10000, maxArtifactBytes: 1048576}\n";
            String body=ServerRuntime.JSON.writeValueAsString(Map.of("resourcePath","load/sut-metrics/sources/cpu.yaml",
                    "source",resource,"environment","SIT","expectedResourceDigest",sha256(""),
                    "candidateManifestSource",candidate,"expectedManifestDigest",manifestDigest));
            HttpResponse<String> denied=sendWithCookie(client,port,"POST",base+"/drafts",other.cookie,origin,other.csrf,body);
            assertEquals(403,denied.statusCode(),"A different active USER may read safe catalog metadata but cannot stage raw Package source changes.");
            assertEquals("private, no-store",denied.headers().firstValue("Cache-Control").orElse(""));
            HttpResponse<String> unpaired=sendWithCookie(client,port,"POST",base+"/drafts",owner.cookie,origin,owner.csrf,
                    ServerRuntime.JSON.writeValueAsString(Map.of("resourcePath","load/sut-metrics/sources/cpu.yaml","source",resource,
                            "expectedResourceDigest",sha256(""),"candidateManifestSource",candidate)));
            assertEquals(400,unpaired.statusCode(),unpaired.body());
            HttpResponse<String> staged=sendWithCookie(client,port,"POST",base+"/drafts",owner.cookie,origin,owner.csrf,body);
            assertEquals(201,staged.statusCode(),staged.body());
            assertEquals("private, no-store",staged.headers().firstValue("Cache-Control").orElse(""));
            JsonNode draft=ServerRuntime.JSON.readTree(staged.body());
            assertTrue(draft.path("draftId").asText().startsWith("R"));
            assertEquals("resource-then-manifest",draft.path("activationMode").asText());
            assertEquals(manifestDigest,draft.path("expectedManifestDigest").asText());
            assertTrue(draft.path("candidateManifestDigest").asText().matches("[a-f0-9]{64}"));
            assertEquals(original,Files.readString(pkg.resolve("package.yaml")),"Staging must not activate the candidate inventory.");
            assertFalse(Files.exists(pkg.resolve("load/sut-metrics/sources/cpu.yaml")),"Staging must not write candidate resource content.");
            String draftId=draft.path("draftId").asText();
            HttpResponse<String> validated=sendWithCookie(client,port,"POST",base+"/drafts/"+draftId+"/validate",owner.cookie,origin,owner.csrf,"{}");
            assertEquals(200,validated.statusCode(),validated.body());
            HttpResponse<String> reviewed=sendWithCookie(client,port,"POST",base+"/drafts/"+draftId+"/review",owner.cookie,origin,owner.csrf,"{}");
            assertEquals(200,reviewed.statusCode(),reviewed.body());
            HttpResponse<String> published=sendWithCookie(client,port,"POST",base+"/drafts/"+draftId+"/publish",owner.cookie,origin,owner.csrf,"{}");
            assertEquals(200,published.statusCode(),published.body());
            assertEquals("resource-then-manifest",ServerRuntime.JSON.readTree(published.body()).path("activationMode").asText());
            assertEquals(candidate,Files.readString(pkg.resolve("package.yaml")));
            assertEquals(resource,Files.readString(pkg.resolve("load/sut-metrics/sources/cpu.yaml")));
            HttpResponse<String> activeCatalog=sendWithCookie(client,port,"GET",base+"/catalog?environment=SIT",owner.cookie,null,null,null);
            assertEquals(200,activeCatalog.statusCode(),activeCatalog.body());
            assertEquals("cpu",ServerRuntime.JSON.readTree(activeCatalog.body()).path("metricSources").path(0).path("id").asText());
            HttpResponse<String> peerCatalog=sendWithCookie(client,port,"GET",base+"/catalog?environment=SIT",other.cookie,null,null,null);
            assertEquals(200,peerCatalog.statusCode(),peerCatalog.body());
            assertFalse(ServerRuntime.JSON.readTree(peerCatalog.body()).path("canEdit").asBoolean(),
                    "A non-owner may read the safe catalog but must not receive source-edit access.");
            HttpResponse<String> rawSource=sendWithCookie(client,port,"GET",base+"/resource?kind=source&id=cpu",owner.cookie,null,null,null);
            assertEquals(200,rawSource.statusCode(),rawSource.body());
            assertEquals(resource,ServerRuntime.JSON.readTree(rawSource.body()).path("source").asText());
            assertEquals("private, no-store",rawSource.headers().firstValue("Cache-Control").orElse(""));
            HttpResponse<String> peerRawSource=sendWithCookie(client,port,"GET",base+"/resource?kind=source&id=cpu",other.cookie,null,null,null);
            assertEquals(404,peerRawSource.statusCode(),"Raw Package YAML is only visible to its registered Package owner.");
        } finally {try{tomcat.stop();}finally{tomcat.destroy();}}
    }

    private static String sha256(String value) throws Exception {
        byte[] digest=java.security.MessageDigest.getInstance("SHA-256").digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return java.util.HexFormat.of().formatHex(digest);
    }
    private static String sha256Bytes(byte[] value) throws Exception {
        byte[] digest=java.security.MessageDigest.getInstance("SHA-256").digest(value);
        return java.util.HexFormat.of().formatHex(digest);
    }
    private record ManifestSession(String cookie,String csrf) { }
    private static ManifestSession manifestLogin(HttpClient client,int port,String login,String password) throws Exception {
        HttpResponse<String> response=send(client,port,"POST","/att/api/v1/auth/login","http://localhost:"+port,null,
                ServerRuntime.JSON.writeValueAsString(Map.of("loginId",login,"password",password)));
        assertEquals(200,response.statusCode(),response.body());String cookie=response.headers().firstValue("Set-Cookie").orElseThrow().split(";",2)[0];
        String csrf=sendWithCookie(client,port,"GET","/att/api/v1/auth/me",cookie,null,null,null).headers().firstValue("X-ATT-CSRF").orElseThrow();
        return new ManifestSession(cookie,csrf);
    }

    @Test void trustedGatewayOriginsPreserveLocalAuthenticationAndCsrfForBothOriginModes() throws Exception {
        previousAttHome=System.getProperty("att.home");
        System.setProperty("att.home",createLocalRuntime().toString());
        for(boolean strict:List.of(false,true)) {
            Path base=Files.createDirectories(temp.resolve("trusted-origin-"+strict));
            Path packages=Files.createDirectories(base.resolve("packages"));Path pkg=Files.createDirectory(packages.resolve("p"));
            Path data=base.resolve("data");
            Path config=Files.writeString(base.resolve("server.yaml"),"server:\n  dataDir: "+data
                    +"\n  auth:\n    mode: local\n  security:\n    checkCrossOrigin: "+strict
                    +"\n    trustedOrigins: ['https://gateway.example:443/']\nworkers: {}\npackages:\n  allowedRoots: ["+packages+"]\n  entries:\n    p: "+pkg+"\n");
            System.setProperty("att.server.config",config.toString());
            Path users=Files.writeString(base.resolve("users.xml"),"<tomcat-users></tomcat-users>");
            Tomcat tomcat=start(users,appDirectory("trusted-origin-app-"+strict),true);
            try {
                int port=tomcat.getConnector().getLocalPort();HttpClient client=HttpClient.newHttpClient();
                String gateway="https://gateway.example";
                String password="origin policy secure password";
                String credentials="{\"loginId\":\"owner\",\"password\":\""+password+"\"}";
                String bootstrap="{\"token\":\""+Files.readString(data.resolve("bootstrap-admin.token")).strip()
                        +"\",\"loginId\":\"owner\",\"displayName\":\"Owner\",\"password\":\""+password+"\"}";
                assertEquals(403,sendViaTrustedProxy(client,port,"POST","/att/api/v1/auth/bootstrap","https://gateway.example.evil.test",bootstrap).statusCode());
                assertEquals(201,sendViaTrustedProxy(client,port,"POST","/att/api/v1/auth/bootstrap",gateway,bootstrap).statusCode());
                for(String origin:List.of("null","https://gateway.example.evil.test","https://gateway.example:8443"))
                    assertEquals(403,sendViaTrustedProxy(client,port,"POST","/att/api/v1/auth/login",origin,credentials).statusCode(),origin);
                HttpResponse<String> login=sendViaTrustedProxy(client,port,"POST","/att/api/v1/auth/login",gateway,credentials);
                assertEquals(200,login.statusCode(),login.body());
                String setCookie=login.headers().firstValue("Set-Cookie").orElseThrow();
                assertTrue(setCookie.contains("; Secure"));assertTrue(setCookie.contains("Path=/att/"));assertTrue(setCookie.contains("SameSite=Lax"));
                String cookie=setCookie.split(";",2)[0];
                String csrf=sendWithCookie(client,port,"GET","/att/api/v1/auth/me",cookie,null,null,null).headers().firstValue("X-ATT-CSRF").orElseThrow();
                for(String token:List.of("","invalid"))
                    assertEquals(403,sendWithCookie(client,port,"POST","/att/api/v1/auth/logout",cookie,gateway,token,"{}").statusCode());
                assertEquals(403,sendWithCookie(client,port,"POST","/att/api/v1/drafts/run",cookie,gateway,null,"{}").statusCode(),
                        "RUN drafts require CSRF even when origin checking is disabled.");
                if(strict)assertEquals(403,sendWithCookie(client,port,"POST","/att/api/v1/auth/logout",cookie,"https://attacker.example",csrf,"{}").statusCode());
                String basic="Basic "+Base64.getEncoder().encodeToString(("owner:"+password).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                String basicCsrf=sendBasicViaTrustedProxy(client,port,"GET","/att/api/v1/auth/me",gateway,null,basic,null).headers().firstValue("X-ATT-CSRF").orElseThrow();
                String newUser="{\"loginId\":\"viewer\",\"displayName\":\"Viewer\",\"password\":\"viewer secure password\",\"role\":\"USER\"}";
                assertEquals(403,sendBasicViaTrustedProxy(client,port,"POST","/att/api/v1/auth/users",gateway,newUser,basic,null).statusCode());
                assertEquals(403,sendBasicViaTrustedProxy(client,port,"POST","/att/api/v1/auth/users",gateway,newUser,basic,"invalid").statusCode());
                if(strict)assertEquals(403,sendBasicViaTrustedProxy(client,port,"POST","/att/api/v1/auth/users","https://attacker.example",newUser,basic,basicCsrf).statusCode());
                assertEquals(201,sendBasicViaTrustedProxy(client,port,"POST","/att/api/v1/auth/users",gateway,newUser,basic,basicCsrf).statusCode());
                assertEquals(401,send(client,port,"GET","/att/api/v1/packages",gateway,null,null).statusCode());
                HttpRequest insecure=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/att/api/v1/auth/login"))
                        .header("Origin",gateway).header("X-Forwarded-For","203.0.113.9").header("X-Forwarded-Proto","http")
                        .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(credentials)).build();
                assertHttpsRequired(client.send(insecure,HttpResponse.BodyHandlers.ofString()));
                assertEquals(200,sendWithCookie(client,port,"POST","/att/api/v1/auth/logout",cookie,gateway,csrf,"{}").statusCode());
            } finally {try{tomcat.stop();}finally{tomcat.destroy();}}
        }
    }

    @Test void localAuthenticationBootstrapsLogsInEnforcesCsrfAndSupportsAdminUserManagement() throws Exception {
        previousAttHome=System.getProperty("att.home");Path localHome=createLocalRuntime();System.setProperty("att.home",localHome.toString());
        Path packages=Files.createDirectory(temp.resolve("local-auth-packages"));Path pkg=Files.createDirectory(packages.resolve("p"));
        Path data=temp.resolve("local-auth-data");Path config=Files.writeString(temp.resolve("local-auth.yaml"),"server:\n  dataDir: "+data+"\n  auth:\n    mode: local\n  security:\n    checkCrossOrigin: false\nworkers: {}\npackages:\n  allowedRoots:\n    - "+packages+"\n  entries:\n    p: "+pkg+"\n");
        String oldConfig=System.getProperty("att.server.config");System.setProperty("att.server.config",config.toString());
        Path users=Files.writeString(temp.resolve("local-auth-users.xml"),"<tomcat-users></tomcat-users>");Tomcat tomcat=start(users,appDirectory("local-auth"),true,true);
        try {
            int port=tomcat.getConnector().getLocalPort();String origin="http://localhost:"+port;HttpClient client=HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
            assertEquals(401,send(client,port,"GET","/att/api/v1/packages",null,null,null).statusCode());
            HttpResponse<String> ui=send(client,port,"GET","/att/ui/",null,null,null);assertEquals(200,ui.statusCode());assertTrue(ui.body().contains("id=\"root\""));String uiCsp=ui.headers().firstValue("Content-Security-Policy").orElseThrow();java.util.regex.Matcher uiNonce=java.util.regex.Pattern.compile("style-src 'self' 'nonce-([^']+)'").matcher(uiCsp);assertTrue(uiCsp.contains("style-src-attr 'unsafe-inline'"),uiCsp);assertFalse(uiCsp.contains("script-src 'self' 'unsafe-inline'"),uiCsp);assertTrue(uiNonce.find(),uiCsp);assertTrue(ui.body().contains("nonce=\""+uiNonce.group(1)+"\""),"Studio HTML must carry the matching CodeMirror CSP nonce");
            assertEquals(200,send(client,port,"GET","/att/ui/login.html",null,null,null).statusCode());
            assertEquals(200,send(client,port,"GET","/att/api/v1/auth/bootstrap/status",null,null,null).statusCode());
            String token=Files.readString(data.resolve("bootstrap-admin.token")).strip();
            HttpResponse<String> crossOriginBootstrap=send(client,port,"POST","/att/api/v1/auth/bootstrap","https://attacker.example",null,"{\"token\":\""+token+"\",\"loginId\":\"owner\",\"displayName\":\"ATT Owner\",\"password\":\"correct horse battery staple\"}");
            assertEquals(403,crossOriginBootstrap.statusCode());
            assertEquals("ATT-SERVER-ORIGIN-MISMATCH",ServerRuntime.JSON.readTree(crossOriginBootstrap.body()).path("error").path("code").asText());
            assertEquals(403,sendViaTrustedProxyScheme(client,port,"POST","/att/api/v1/auth/bootstrap","http","{\"token\":\""+token+"\",\"loginId\":\"owner\",\"displayName\":\"ATT Owner\",\"password\":\"correct horse battery staple\"}").statusCode(),"Bootstrap credentials must not be accepted over non-loopback HTTP");
            assertEquals(403,sendViaTrustedProxyScheme(client,port,"POST","/att/api/v1/auth/login","http","{\"loginId\":\"owner\",\"password\":\"correct horse battery staple\"}").statusCode(),"Login credentials must not be accepted over non-loopback HTTP");
            HttpResponse<String> setup=send(client,port,"POST","/att/api/v1/auth/bootstrap",origin,null,"{\"token\":\""+token+"\",\"loginId\":\"owner\",\"displayName\":\"ATT Owner\",\"password\":\"correct horse battery staple\"}");assertEquals(201,setup.statusCode(),setup.body());
            assertFalse(setup.body().contains("passwordHash"));assertFalse(Files.exists(data.resolve("bootstrap-admin.token")));
            HttpResponse<String> proxyLogin=sendViaTrustedProxy(client,port,"POST","/att/api/v1/auth/login","https://att.example.test","{\"loginId\":\"owner\",\"password\":\"correct horse battery staple\"}");
            assertEquals(200,proxyLogin.statusCode(),proxyLogin.body());String proxyCookie=proxyLogin.headers().firstValue("Set-Cookie").orElseThrow();assertTrue(proxyCookie.contains("; Secure"));assertTrue(proxyCookie.contains("Path=/att/"));assertTrue(proxyCookie.contains("HttpOnly"));assertTrue(proxyCookie.contains("SameSite=Lax"));
            String basic="Basic "+Base64.getEncoder().encodeToString("owner:correct horse battery staple".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            HttpResponse<String> basicMe=sendBasicViaTrustedProxy(client,port,"GET","/att/api/v1/auth/me","https://att.example.test",null,basic,null);assertEquals(200,basicMe.statusCode());assertTrue(basicMe.body().contains("owner"));String basicCsrf=basicMe.headers().firstValue("X-ATT-CSRF").orElseThrow();
            assertEquals(500,sendBasicViaTrustedProxy(client,port,"GET","/att/api/v1/test-failure","https://att.example.test",null,basic,null).statusCode(),"A downstream servlet failure must remain a server error after Basic authentication succeeds");
            assertEquals(403,sendBasicViaTrustedProxy(client,port,"POST","/att/api/v1/auth/users","https://att.example.test","{}",basic,null).statusCode(),"Browser-originated Basic-auth mutations require the returned CSRF token");
            String secondUser="{\"loginId\":\"basic-user\",\"displayName\":\"Basic User\",\"password\":\"basic user secure password\",\"role\":\"USER\"}";
            String crossOriginBasicUser="{\"loginId\":\"cross-origin-basic-user\",\"displayName\":\"Cross-Origin Basic User\",\"password\":\"cross origin basic secure password\",\"role\":\"USER\"}";
            assertEquals(201,sendBasicViaTrustedProxy(client,port,"POST","/att/api/v1/auth/users","https://attacker.example",crossOriginBasicUser,basic,basicCsrf).statusCode(),"checkCrossOrigin=false permits a verified cross-origin Basic mutation after the CSRF token is supplied");
            assertEquals(201,sendBasicViaTrustedProxy(client,port,"POST","/att/api/v1/auth/users","https://att.example.test",secondUser,basic,basicCsrf).statusCode());
            HttpResponse<String> localLogin=send(client,port,"POST","/att/api/v1/auth/login",origin,null,"{\"loginId\":\"owner\",\"password\":\"correct horse battery staple\"}");assertEquals(200,localLogin.statusCode());String ownerCookie=localLogin.headers().firstValue("Set-Cookie").orElseThrow().split(";",2)[0];
            HttpResponse<String> me=sendWithCookie(client,port,"GET","/att/api/v1/auth/me",ownerCookie,null,null,null);assertEquals(200,me.statusCode(),me.body());assertFalse(me.body().contains("passwordHash"));String csrf=me.headers().firstValue("X-ATT-CSRF").orElseThrow();
            assertFalse(me.body().contains("accountId"),"Stable account IDs remain private to Server persistence");
            HttpResponse<String> emptyPreferences=sendWithCookie(client,port,"GET","/att/api/v1/auth/me/preferences",ownerCookie,null,null,null);
            assertEquals(200,emptyPreferences.statusCode());assertTrue(ServerRuntime.JSON.readTree(emptyPreferences.body()).path("available").asBoolean());
            assertTrue(ServerRuntime.JSON.readTree(emptyPreferences.body()).path("language").isNull());assertTrue(ServerRuntime.JSON.readTree(emptyPreferences.body()).path("theme").isNull());
            assertEquals(403,sendWithCookie(client,port,"PUT","/att/api/v1/auth/me/preferences",ownerCookie,origin,null,"{\"language\":\"zh-Hant\"}").statusCode(),"Local-auth preference updates require CSRF");
            HttpResponse<String> crossOriginPreferences=sendWithCookie(client,port,"PUT","/att/api/v1/auth/me/preferences",ownerCookie,"https://attacker.example",csrf,"{\"language\":\"zh-Hant\"}");
            assertEquals(403,crossOriginPreferences.statusCode(),"Preference writes enforce same-origin even when general cross-origin checks are disabled");
            HttpResponse<String> savedPreferences=sendWithCookie(client,port,"PUT","/att/api/v1/auth/me/preferences",ownerCookie,origin,csrf,"{\"language\":\"zh-Hant\",\"theme\":\"dark\"}");
            assertEquals(200,savedPreferences.statusCode(),savedPreferences.body());assertEquals("zh-Hant",ServerRuntime.JSON.readTree(savedPreferences.body()).path("language").asText());
            assertEquals(1,ServerRuntime.JSON.readTree(savedPreferences.body()).path("version").asInt());
            HttpResponse<String> ignoredMigration=sendWithCookie(client,port,"PUT","/att/api/v1/auth/me/preferences",ownerCookie,origin,csrf,"{\"language\":\"en\",\"theme\":\"light\",\"migrateIfAbsent\":true}");
            assertEquals(200,ignoredMigration.statusCode());assertEquals("zh-Hant",ServerRuntime.JSON.readTree(ignoredMigration.body()).path("language").asText());assertEquals("dark",ServerRuntime.JSON.readTree(ignoredMigration.body()).path("theme").asText());
            HttpResponse<String> persistedPreferences=sendWithCookie(client,port,"GET","/att/api/v1/auth/me/preferences",ownerCookie,null,null,null);
            assertEquals("dark",ServerRuntime.JSON.readTree(persistedPreferences.body()).path("theme").asText());
            JsonNode ownerCapabilities=ServerRuntime.JSON.readTree(sendWithCookie(client,port,"GET","/att/api/v1/auth/capabilities",ownerCookie,null,null,null).body());
            assertTrue(ownerCapabilities.path("configurationAdmin").asBoolean());
            HttpResponse<String> adminConfiguration=sendWithCookie(client,port,"GET","/att/api/v1/packages/p/configuration/effective?includeAllFields=true",ownerCookie,null,null,null);
            assertEquals(403,adminConfiguration.statusCode(),"ADMIN accounts manage the system and accounts but do not receive Package operations");
            assertEquals(403,sendWithCookie(client,port,"GET","/att/api/v1/packages",ownerCookie,null,null,null).statusCode());
            HttpResponse<String> failedPasswordChange=sendWithCookie(client,port,"POST","/att/api/v1/auth/password",ownerCookie,origin,csrf,
                    "{\"currentPassword\":\"incorrect current password\",\"newPassword\":\"replacement secure password\"}");
            assertEquals(401,failedPasswordChange.statusCode());
            assertEquals(200,sendWithCookie(client,port,"GET","/att/api/v1/auth/me",ownerCookie,null,null,null).statusCode(),
                    "A failed current-password check must preserve the existing session");
            assertHttpsRequired(sendWithCookieViaTrustedProxyScheme(client,port,"/att/api/v1/auth/password",ownerCookie,"http",csrf,
                    "{\"currentPassword\":\"correct horse battery staple\",\"newPassword\":\"replacement secure password\"}"));
            assertHttpsRequired(sendWithCookieViaTrustedProxyScheme(client,port,"/att/api/v1/auth/users",ownerCookie,"http",csrf,
                    "{\"loginId\":\"plaintext-user\",\"displayName\":\"Plaintext User\",\"password\":\"plaintext secure password\",\"role\":\"USER\"}"));
            assertEquals(403,sendWithCookie(client,port,"POST","/att/api/v1/auth/logout",ownerCookie,origin,null,"{}").statusCode());
            String viewerBody="{\"loginId\":\"viewer\",\"displayName\":\"Read Only\",\"password\":\"viewer secure password\",\"role\":\"USER\"}";
            HttpResponse<String> crossOriginWithoutCsrf=sendWithCookie(client,port,"POST","/att/api/v1/auth/users",ownerCookie,"http://attacker.example",null,viewerBody);
            assertEquals(403,crossOriginWithoutCsrf.statusCode());
            assertEquals("ATT-AUTH-CSRF-INVALID",ServerRuntime.JSON.readTree(crossOriginWithoutCsrf.body()).path("error").path("code").asText());
            assertEquals(201,sendWithCookie(client,port,"POST","/att/api/v1/auth/users",ownerCookie,"http://attacker.example",csrf,viewerBody).statusCode(),
                    "checkCrossOrigin=false relaxes origin equality while retaining local cookie CSRF protection");
            HttpResponse<String> viewerLogin=send(client,port,"POST","/att/api/v1/auth/login",origin,null,"{\"loginId\":\"viewer\",\"password\":\"viewer secure password\"}");assertEquals(200,viewerLogin.statusCode());String viewerCookie=viewerLogin.headers().firstValue("Set-Cookie").orElseThrow().split(";",2)[0];
            assertHttpsRequired(sendWithCookieViaTrustedProxyScheme(client,port,"/att/api/v1/auth/users/viewer/password",ownerCookie,"http",csrf,
                    "{\"password\":\"plaintext reset password\"}"));
            assertEquals(200,sendWithCookie(client,port,"POST","/att/api/v1/auth/users/viewer/password",ownerCookie,origin,csrf,"{\"password\":\"viewer reset secure password\"}").statusCode());
            assertEquals(401,sendWithCookie(client,port,"GET","/att/api/v1/auth/me",viewerCookie,null,null,null).statusCode(),"Admin password reset must revoke existing sessions");
            assertEquals(401,send(client,port,"POST","/att/api/v1/auth/login",origin,null,"{\"loginId\":\"viewer\",\"password\":\"viewer secure password\"}").statusCode());
            viewerLogin=send(client,port,"POST","/att/api/v1/auth/login",origin,null,"{\"loginId\":\"viewer\",\"password\":\"viewer reset secure password\"}");assertEquals(200,viewerLogin.statusCode());viewerCookie=viewerLogin.headers().firstValue("Set-Cookie").orElseThrow().split(";",2)[0];
            JsonNode viewerCapabilities=ServerRuntime.JSON.readTree(sendWithCookie(client,port,"GET","/att/api/v1/auth/capabilities",viewerCookie,null,null,null).body());
            assertFalse(viewerCapabilities.path("configurationAdmin").asBoolean());
            assertEquals(403,sendWithCookie(client,port,"GET","/att/api/v1/packages/p/configuration/effective?includeAllFields=true",viewerCookie,null,null,null).statusCode());
            assertTrue(viewerCapabilities.path("capabilities").path("operate").asBoolean());
            HttpResponse<String> userMonitoring=sendWithCookie(client,port,"GET","/att/api/v1/monitoring",viewerCookie,null,null,null);
            assertEquals(200,userMonitoring.statusCode(),userMonitoring.body());
            JsonNode monitoring=ServerRuntime.JSON.readTree(userMonitoring.body());
            assertEquals("att-monitoring/v1",monitoring.path("schemaVersion").asText());
            assertEquals("4.6.2",monitoring.path("health").path("version").asText());
            assertTrue(monitoring.path("workers").path("maxConcurrent").isIntegralNumber());
            assertTrue(monitoring.path("workers").path("activeLoadJobs").isIntegralNumber());
            assertTrue(monitoring.path("http").path("successfulRequests").isIntegralNumber());
            assertTrue(monitoring.path("journal").path("activeMemoryOverBudgetBytes").isIntegralNumber());
            assertTrue(monitoring.path("inspection").path("serverStages").isObject());
            assertFalse(userMonitoring.body().contains(data.toString()),"The read projection must not expose server paths");
            assertEquals("no-store",userMonitoring.headers().firstValue("Cache-Control").orElseThrow());
            assertEquals(403,sendWithCookie(client,port,"GET","/att/api/v1/metrics",viewerCookie,null,null,null).statusCode(),"The raw metrics endpoint remains admin-only");
            assertEquals(200,sendWithCookie(client,port,"GET","/att/api/v1/monitoring",ownerCookie,null,null,null).statusCode(),"Local ADMIN can read the safe Monitoring projection");
            assertEquals(200,sendWithCookie(client,port,"GET","/att/api/v1/metrics",ownerCookie,null,null,null).statusCode());
            assertEquals(200,sendWithCookie(client,port,"GET","/att/api/v1/packages/p/configuration/effective",viewerCookie,null,null,null).statusCode(),"USER accounts can read safe Package configuration");
            HttpResponse<String> viewerMe=sendWithCookie(client,port,"GET","/att/api/v1/auth/me",viewerCookie,null,null,null);
            String viewerCsrf=viewerMe.headers().firstValue("X-ATT-CSRF").orElseThrow();
            HttpResponse<String> submitted=sendWithCookie(client,port,"POST","/att/api/v1/jobs/run",viewerCookie,origin,viewerCsrf,"{\"packageId\":\"p\",\"all\":true}");assertEquals(202,submitted.statusCode(),submitted.body());
            String ownedJobId=ServerRuntime.JSON.readTree(submitted.body()).path("jobId").asText();assertTrue(ownedJobId.matches("J[0-9A-F]{16}"));
            HttpResponse<String> jobJournal=sendWithCookie(client,port,"GET","/att/api/v1/monitoring/jobs/"+ownedJobId+"/journal",viewerCookie,null,null,null);
            assertEquals(200,jobJournal.statusCode(),jobJournal.body());
            assertEquals(ownedJobId,ServerRuntime.JSON.readTree(jobJournal.body()).path("jobId").asText());
            String colleagueBasic="Basic "+Base64.getEncoder().encodeToString("basic-user:basic user secure password".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            assertEquals(200,sendBasicViaTrustedProxy(client,port,"GET","/att/api/v1/jobs/"+ownedJobId,"https://att.example.test",null,colleagueBasic,null).statusCode(),"Active USERs share Jobs across accounts");
            assertEquals(403,sendWithCookie(client,port,"GET","/att/api/v1/jobs/"+ownedJobId,ownerCookie,null,null,null).statusCode(),"ADMIN accounts do not receive Job operations");
            assertAuthorizedLiveLoadProjection(tomcat,client,port,viewerCookie,ownerCookie,colleagueBasic);
            String archiveJobId=ownedJobId;
            String artifactBase="/att/api/v1/jobs/"+archiveJobId+"/artifacts";
            long archiveDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
            JsonNode archiveIndex;
            do {
                archiveIndex=ServerRuntime.JSON.readTree(sendWithCookie(client,port,"GET",artifactBase,viewerCookie,null,null,null).body());
                if("READY".equals(archiveIndex.path("archiveStatus").asText())&&!Files.exists(data.resolve("jobs").resolve(archiveJobId).resolve("output")))break;
                Thread.sleep(20);
            } while(System.nanoTime()<archiveDeadline);
            assertEquals("READY",archiveIndex.path("archiveStatus").asText());
            Path archiveOutput=Files.createDirectory(temp.resolve("approved-archive-fixture"));
            Files.writeString(archiveOutput.resolve("case.log"),"password=[REDACTED_SECRET]\nbusiness=preserved\n");
            String reportHtml="<html><a href=\"case.log\">Case log</a><script>fetch('/api/v1/jobs')</script></html>";
            Files.writeString(archiveOutput.resolve("report.html"),reportHtml);
            ArtifactArchive.build(archiveOutput,data.resolve("jobs").resolve(archiveJobId).resolve("artifacts.zip"));
            for(String route:List.of(artifactBase,artifactBase+"/archive.zip",artifactBase+"/view/case.log",artifactBase+"/view/report.html")) {
                assertEquals(200,sendWithCookie(client,port,"GET",route,viewerCookie,null,null,null).statusCode(),route);
                assertEquals(200,sendBasicViaTrustedProxy(client,port,"GET",route,"https://att.example.test",null,colleagueBasic,null).statusCode(),"Every USER may read another USER's approved archive: "+route);
                assertEquals(403,sendWithCookie(client,port,"GET",route,ownerCookie,null,null,null).statusCode(),"ADMIN-only access denied: "+route);
                assertEquals(401,send(client,port,"GET",route,null,null,null).statusCode(),"Anonymous access denied: "+route);
            }
            HttpResponse<String> archivedLog=sendWithCookie(client,port,"GET",artifactBase+"/view/case.log",viewerCookie,null,null,null);
            assertEquals("sandbox; default-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'self'",archivedLog.headers().firstValue("Content-Security-Policy").orElseThrow());
            assertEquals("password=[REDACTED_SECRET]\nbusiness=preserved\n",archivedLog.body());
            assertTrue(archivedLog.headers().firstValue("Content-Type").orElseThrow().startsWith("text/plain"));
            HttpResponse<String> archivedHtml=sendWithCookie(client,port,"GET",artifactBase+"/view/report.html",viewerCookie,null,null,null);
            assertEquals(reportHtml,archivedHtml.body(),"The preview serves the original report bytes and applies sandbox policy through response headers");
            assertTrue(archivedHtml.headers().firstValue("Content-Security-Policy").orElseThrow().contains("sandbox allow-scripts; default-src 'none'"));
            assertEquals("SAMEORIGIN",archivedHtml.headers().firstValue("X-Frame-Options").orElseThrow());
            assertEquals("private, no-store",archivedHtml.headers().firstValue("Cache-Control").orElseThrow());
            assertEquals(404,sendWithCookie(client,port,"GET",artifactBase+"/case.log",viewerCookie,null,null,null).statusCode(),"Loose file routes stay closed");
            assertEquals(200,sendWithCookie(client,port,"POST","/att/api/v1/auth/logout",ownerCookie,origin,csrf,"{}").statusCode());
            assertEquals(401,sendWithCookie(client,port,"GET","/att/api/v1/packages",ownerCookie,null,null,null).statusCode());
            assertEquals(403,sendWithCookie(client,port,"GET","/att/api/v1/auth/users",viewerCookie,null,null,null).statusCode());
            assertEquals(200,sendWithCookie(client,port,"GET","/att/api/v1/packages",viewerCookie,null,null,null).statusCode());
            assertEquals(200,sendWithCookie(client,port,"GET","/att/api/v1/jobs/"+ownedJobId,viewerCookie,null,null,null).statusCode(),"The submitting USER can read the job");
            assertEquals(200,sendWithCookie(client,port,"GET","/att/api/v1/jobs",viewerCookie,null,null,null).statusCode(),"USER job history is shared across accounts");
        } finally {try{tomcat.stop();}finally{tomcat.destroy();if(oldConfig==null)System.clearProperty("att.server.config");else System.setProperty("att.server.config",oldConfig);}}
    }

    private static HttpResponse<String> savedRequest(HttpClient client,int port,String method,String path,String authorization,String body) throws Exception {
        HttpRequest request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).header("Authorization",authorization)
                .header("Content-Type","application/json").method(method,HttpRequest.BodyPublishers.ofString(body)).build();
        return client.send(request,HttpResponse.BodyHandlers.ofString());
    }
    private static HttpResponse<String> send(HttpClient client,int port,String method,String path,String origin,String csrf,String body)throws Exception {
        URI uri=URI.create("http://localhost:"+port+path);HttpRequest.Builder request=HttpRequest.newBuilder(uri);
        if(origin!=null)request.header("Origin",origin);if(csrf!=null)request.header("X-ATT-CSRF",csrf);
        if("GET".equals(method))request.GET();else request.header("Content-Type","application/json").method(method,HttpRequest.BodyPublishers.ofString(body==null?"{}":body));
        return client.send(request.build(),HttpResponse.BodyHandlers.ofString());
    }
    private static HttpResponse<String> sendWithCookie(HttpClient client,int port,String method,String path,String cookie,String origin,String csrf,String body)throws Exception {
        URI uri=URI.create("http://localhost:"+port+path);HttpRequest.Builder request=HttpRequest.newBuilder(uri).header("Cookie",cookie);
        if(origin!=null)request.header("Origin",origin);if(csrf!=null)request.header("X-ATT-CSRF",csrf);
        if("GET".equals(method))request.GET();else request.header("Content-Type","application/json").method(method,HttpRequest.BodyPublishers.ofString(body==null?"{}":body));
        return client.send(request.build(),HttpResponse.BodyHandlers.ofString());
    }
    private static HttpResponse<String> sendViaTrustedProxy(HttpClient client,int port,String method,String path,String origin,String body)throws Exception {
        HttpRequest request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).header("Origin",origin).header("X-Forwarded-For","203.0.113.9").header("X-Forwarded-Proto","https").header("X-Forwarded-Host","att.example.test").header("X-Forwarded-Port","443").header("Content-Type","application/json").method(method,HttpRequest.BodyPublishers.ofString(body)).build();
        return client.send(request,HttpResponse.BodyHandlers.ofString());
    }
    private static HttpResponse<String> sendViaTrustedProxyScheme(HttpClient client,int port,String method,String path,String scheme,String body)throws Exception {
        int forwardedPort="https".equals(scheme)?443:80;
        HttpRequest request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).header("Origin",scheme+"://att.example.test").header("X-Forwarded-For","203.0.113.9").header("X-Forwarded-Proto",scheme).header("X-Forwarded-Host","att.example.test").header("X-Forwarded-Port",Integer.toString(forwardedPort)).header("Content-Type","application/json").method(method,HttpRequest.BodyPublishers.ofString(body)).build();
        return client.send(request,HttpResponse.BodyHandlers.ofString());
    }
    private static HttpResponse<String> sendWithCookieViaTrustedProxyScheme(HttpClient client,int port,String path,String cookie,String scheme,String csrf,String body)throws Exception {
        int forwardedPort="https".equals(scheme)?443:80;
        HttpRequest request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).header("Origin",scheme+"://att.example.test")
                .header("Cookie",cookie).header("X-ATT-CSRF",csrf).header("X-Forwarded-For","203.0.113.9")
                .header("X-Forwarded-Proto",scheme).header("X-Forwarded-Host","att.example.test").header("X-Forwarded-Port",Integer.toString(forwardedPort))
                .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return client.send(request,HttpResponse.BodyHandlers.ofString());
    }
    private static void assertHttpsRequired(HttpResponse<String> response)throws Exception {
        assertEquals(403,response.statusCode(),response.body());
        assertEquals("ATT-AUTH-HTTPS-REQUIRED",ServerRuntime.JSON.readTree(response.body()).path("error").path("code").asText());
    }
    private static HttpResponse<String> sendBasicViaTrustedProxy(HttpClient client,int port,String method,String path,String origin,String body,String authorization,String csrf)throws Exception {
        HttpRequest.Builder request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).header("Origin",origin).header("X-Forwarded-For","203.0.113.10").header("X-Forwarded-Proto","https").header("X-Forwarded-Host","att.example.test").header("X-Forwarded-Port","443").header("Authorization",authorization);
        if(csrf!=null)request.header("X-ATT-CSRF",csrf);
        if("GET".equals(method))request.GET();else request.header("Content-Type","application/json").method(method,HttpRequest.BodyPublishers.ofString(body==null?"{}":body));
        return client.send(request.build(),HttpResponse.BodyHandlers.ofString());
    }

    @Test void tomcatBasicRealmProtectsServerApiAndSupportsConfiguredAnonymousMode() throws Exception {
        previousAttHome=System.getProperty("att.home");
        Path localHome=createLocalRuntime();
        System.setProperty("att.home",localHome.toString());
        Path packages=Files.createDirectory(temp.resolve("packages"));Files.createDirectory(packages.resolve("p"));
        Path sharedPackage=Files.createDirectory(packages.resolve("fpp-common"));
        Path adminPackage=Files.createDirectory(packages.resolve("admin"));
        Path dualRolePackage=Files.createDirectory(packages.resolve("both"));
        for(Path packageRoot:List.of(sharedPackage,adminPackage,dualRolePackage))
            Files.writeString(packageRoot.resolve("package.yaml"),"schemaVersion: att-package/v1\n");
        Path debugPackage=Files.createDirectory(packages.resolve("debug"));Path template=Files.createDirectories(debugPackage.resolve("templates/FORM"));
        Files.createDirectories(debugPackage.resolve("testcase"));
        Path runtimeConfig=Files.createDirectories(localHome.resolve("config")).resolve("config.yaml");
        Files.writeString(debugPackage.resolve("package.yaml"),"schemaVersion: att-package/v1\ndefaultEnvironment: UAT\n");
        Files.writeString(runtimeConfig,"schemaVersion: att-config/v2.12\nenvironment: SIT\n"
                +"environments:\n  SIT: {}\n  UAT: {}\ntestcase:\n  root: testcase\ntemplates:\n  root: templates\n");
        Files.writeString(template.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: FORM\ndescription: authenticated debug form\nactions:\n"
                +"  log:\n    type: log\n    message: '${EXEC.INPUT.value}'\n");
        Path loadDirectory=Files.createDirectories(debugPackage.resolve("load"));
        Files.writeString(loadDirectory.resolve("path-based.yaml"),"schemaVersion: att-load/v1.6\nworkloads:\n- id: path-based\n  target:\n    type: template\n    id: FORM\n  load:\n    users: 1\n    duration: 1s\n");
        Files.writeString(template.resolve("debug.yaml"),"schemaVersion: att-debug/v1.2\ninputs:\n  value: safe\n"
                +"  payload: {account: 'customer account 123456789', secret: 'temporary credential violet-123'}\n");
        Path users=Files.writeString(temp.resolve("tomcat-users.xml"),"<tomcat-users><role rolename=\"ATT_USER\"/><role rolename=\"ATT_ADMIN\"/><role rolename=\"OTHER\"/><user username=\"att\" password=\"secret\" roles=\"ATT_USER\"/><user username=\"peer\" password=\"secret\" roles=\"ATT_USER\"/><user username=\"admin\" password=\"secret\" roles=\"ATT_ADMIN\"/><user username=\"both\" password=\"secret\" roles=\"ATT_ADMIN,ATT_USER\"/><user username=\"other\" password=\"secret\" roles=\"OTHER\"/></tomcat-users>");
        Path config=Files.writeString(temp.resolve("server.yaml"),"server:\n  dataDir: "+yaml(temp.resolve("data"))+"\n  authenticationRequired: true\n"
                +"  authorization: {userRole: ATT_USER, adminRole: ATT_ADMIN}\n  security:\n    checkCrossOrigin: true\n"
                +"  packageConfiguration: {sourceEditingEnabled: true}\n  inlineLoad:\n    enabled: true\n    maxWorkloads: 1\n"
                +"workers:\n  maxConcurrent: 2\n  queuedLimit: 2\n  maxConcurrentLoad: 2\npackages:\n  allowedRoots:\n    - "+yaml(packages)+"\n  entries:\n"
                +"    p: "+yaml(packages.resolve("p"))+"\n    debug: "+yaml(debugPackage)+"\n"
                +"    fpp-common:\n      path: "+yaml(sharedPackage)+"\n      editors: [att]\n"
                +"    admin: "+yaml(adminPackage)+"\n"
                +"    both:\n      path: "+yaml(dualRolePackage)+"\n      editors: [both]\n");
        String old=System.getProperty("att.server.config");System.setProperty("att.server.config",config.toString());
        Tomcat tomcat=start(users,appDirectory("authenticated"),true);
        try {
            int port=tomcat.getConnector().getLocalPort();
            assertEquals(401,request(port,null));
            assertEquals(401,get(port,"/att/ui/index.html",null));
            String basic="Basic "+Base64.getEncoder().encodeToString("att:secret".getBytes(java.nio.charset.StandardCharsets.UTF_8));assertEquals(200,request(port,basic));
            String other="Basic "+Base64.getEncoder().encodeToString("other:secret".getBytes(java.nio.charset.StandardCharsets.UTF_8));assertEquals(403,request(port,other),"Only principals in the configured USER role receive operational API access");
            String peerUser="Basic "+Base64.getEncoder().encodeToString("peer:secret".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            String adminBasic="Basic "+Base64.getEncoder().encodeToString("admin:secret".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            String both="Basic "+Base64.getEncoder().encodeToString("both:secret".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            JsonNode packageItems=getJson(port,"/att/api/v1/packages",basic).path("items");
            boolean editorCanEdit=false;
            for(JsonNode item:packageItems)if("fpp-common".equals(item.path("packageId").asText()))
                editorCanEdit=item.path("canEditPackageContent").asBoolean();
            assertTrue(editorCanEdit,"A trusted active USER editor sees the Package source capability");
            assertEquals(200,get(port,"/att/api/v1/packages/fpp-common/authoring-source?type=manifest",basic));
            assertEquals(403,get(port,"/att/api/v1/packages/fpp-common/authoring-source?type=manifest",peerUser),
                    "An authenticated USER without a registry grant cannot read the source");
            assertEquals(403,get(port,"/att/api/v1/packages/admin/authoring-source?type=manifest",adminBasic),
                    "An ADMIN whose login matches the Package ID still cannot read Package source");
            assertEquals(403,get(port,"/att/api/v1/packages/both/authoring-source?type=manifest",both),
                    "A principal with both ADMIN and USER roles remains ADMIN-only for Package editing");
            assertEquals(200,get(port,"/att/ui/index.html",basic));
            assertEquals(200,get(port,"/att/ui/app.js",basic));
            JsonNode resources=getJson(port,"/att/api/v1/packages/debug/resources?type=template",basic);
            String resourceId=resources.path("items").get(0).path("resourceId").asText();
            String formPath="/att/api/v1/packages/debug/resources/template/"+resourceId+"/debug-form";
            assertEquals(401,get(port,formPath,null),"Debug defaults must remain behind container authentication");
            assertEquals(401,postStatus(port,null,"/att/api/v1/drafts/debug",Map.of("packageId","debug")),"Draft creation must remain behind container authentication");
            assertEquals(401,postStatus(port,null,"/att/api/v1/validation",Map.of("command","validate","targetKind","config")),"Validation API must remain behind container authentication");
            JsonNode jobsBeforeValidation=getJson(port,"/att/api/v1/jobs",basic).path("items");
            JsonNode validation=postJson(port,"/att/api/v1/validation",basic,
                    ServerRuntime.JSON.valueToTree(Map.of("command","validate","targetKind","config")),200);
            assertEquals("att-validation/v1",validation.path("schemaVersion").asText());
            assertEquals("SERVER",validation.path("backend").asText());
            assertTrue(validation.path("requestId").isTextual()&&!validation.path("requestId").asText().isBlank());
            assertFalse(validation.has("draftId"),"Read-only validation must not create a draft");
            JsonNode packageDefaultValidation=postJson(port,"/att/api/v1/validation",basic,
                    ServerRuntime.JSON.valueToTree(Map.of("command","validate","targetKind","config","packageId","debug")),200);
            assertEquals("UAT",packageDefaultValidation.path("context").path("environment").asText());
            assertEquals("PASS",packageDefaultValidation.path("overallStatus").asText());
            assertTrue(packageDefaultValidation.toString().contains("UAT — Tool Groups and DB/MQ/HTTP/SSH Helpers"));
            assertEquals(jobsBeforeValidation.size(),getJson(port,"/att/api/v1/jobs",basic).path("items").size(),
                    "Read-only Config validation must not create a persisted Job");
            assertEquals(400,postStatus(port,basic,"/att/api/v1/validation",Map.of("command","validate","unexpected","field")));
            assertEquals(403,postStatus(port,basic,"/att/api/v1/validation",Map.of("command","validate","all",true)),
                    "Installation-wide validation requires system-administrator access");

            JsonNode form=getJson(port,formPath,basic);
            assertFalse(form.toString().contains("123456789"));assertFalse(form.toString().contains("violet-123"));
            JsonNode draftBody=ServerRuntime.JSON.valueToTree(Map.of("packageId","debug","target",Map.of("type","template","id","FORM"),"input",form.path("input")));
            JsonNode draft=postJson(port,"/att/api/v1/drafts/debug",basic,draftBody);
            assertFalse(draft.toString().contains("123456789"));assertFalse(draft.toString().contains("violet-123"));
            String draftId=draft.path("draftId").asText();
            assertEquals(200,get(port,"/att/api/v1/drafts/"+draftId,basic));
            assertEquals(403,get(port,"/att/api/v1/drafts/"+draftId,other),"Non-USER container principals cannot access operational API resources");
            JsonNode loadPolicy=getJson(port,"/att/api/v1/packages/debug/load-policy?model=virtualUsers",basic);
            assertEquals("virtualUsers",loadPolicy.path("model").asText());
            JsonNode version=getJson(port,"/att/api/v1/version",basic);
            assertTrue(version.path("inlineLoadEnabled").asBoolean(false));
            assertEquals("att-validation/v1",version.path("validationApiVersion").asText(),
                    "Studio uses the advertised validation report version as its capability gate");
            JsonNode advancedScenario=ServerRuntime.JSON.valueToTree(Map.of("schemaVersion","att-load/v1.6",
                    "load",Map.of("users",1,"duration","1s"),"workloads",List.of(Map.of("id","auth-load",
                            "load",Map.of("users",1),"target",Map.of("type","template","id","FORM"),
                            "inputs",Map.of("value","from-advanced-load")))));
            JsonNode advancedDraft=postJson(port,"/att/api/v1/drafts/load",basic,
                    ServerRuntime.JSON.valueToTree(Map.of("packageId","debug","scenario",advancedScenario)));
            String advancedDraftId=advancedDraft.path("draftId").asText();assertTrue(advancedDraftId.startsWith("A"));
            assertEquals(200,get(port,"/att/api/v1/drafts/"+advancedDraftId,basic));
            assertEquals(403,get(port,"/att/api/v1/drafts/"+advancedDraftId,other),"Non-USER container principals cannot access operational API resources");
            String savedRoute="/att/api/v1/saved-load-scenarios";
            JsonNode saved=postJson(port,savedRoute,basic,ServerRuntime.JSON.valueToTree(Map.of("draftId",advancedDraftId,"name","Saved API test")));
            String savedId=saved.path("id").asText();assertTrue(savedId.matches("LS[A-F0-9]{32}"));
            String peer="Basic "+Base64.getEncoder().encodeToString("peer:secret".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            assertEquals(401,get(port,savedRoute+"/"+savedId,null));
            assertEquals(404,get(port,savedRoute+"/"+savedId,peer));
            assertEquals(0,getJson(port,savedRoute,peer).path("items").size());
            assertEquals(1,getJson(port,savedRoute,basic).path("items").size());
            assertFalse(getJson(port,savedRoute,basic).toString().contains("from-advanced-load"));
            assertTrue(getJson(port,savedRoute+"/"+savedId,basic).path("definition").toString().contains("from-advanced-load"));
            JsonNode validatedSaved=postJson(port,savedRoute+"/"+savedId+"/validate",basic,ServerRuntime.JSON.valueToTree(Map.of("expectedRevision",1)));
            HttpClient apiClient=HttpClient.newHttpClient();
            String patch=ServerRuntime.JSON.writeValueAsString(Map.of("draftId",validatedSaved.path("draftId").asText(),"expectedRevision",1,"name","Updated"));
            HttpResponse<String> updated=savedRequest(apiClient,port,"PATCH",savedRoute+"/"+savedId,basic,patch);
            assertEquals(200,updated.statusCode(),updated.body());assertEquals(2,ServerRuntime.JSON.readTree(updated.body()).path("revision").asInt());
            assertEquals(409,savedRequest(apiClient,port,"PATCH",savedRoute+"/"+savedId,basic,patch).statusCode());
            assertEquals(404,savedRequest(apiClient,port,"DELETE",savedRoute+"/"+savedId,peer,"{\"expectedRevision\":2}").statusCode());
            JsonNode copied=postJson(port,savedRoute+"/"+savedId+"/duplicate",basic,ServerRuntime.JSON.valueToTree(Map.of("expectedRevision",2)));
            assertEquals(1,copied.path("revision").asInt());
            assertEquals(200,savedRequest(apiClient,port,"DELETE",savedRoute+"/"+savedId,basic,"{\"expectedRevision\":2}").statusCode());
            Map<String,Object> firstWorkload=Map.of("id","auth-load-one","load",Map.of("users",1),
                    "target",Map.of("type","template","id","FORM"),"inputs",Map.of("value","within-limit"));
            Map<String,Object> secondWorkload=Map.of("id","auth-load-two","load",Map.of("users",1),
                    "target",Map.of("type","template","id","FORM"),"inputs",Map.of("value","over-limit"));
            JsonNode overLimitScenario=ServerRuntime.JSON.valueToTree(Map.of("schemaVersion","att-load/v1.6",
                    "load",Map.of("users",1,"duration","1s"),"workloads",List.of(firstWorkload,secondWorkload)));
            JsonNode limitError=postErrorJson(port,"/att/api/v1/drafts/load",basic,
                    ServerRuntime.JSON.valueToTree(Map.of("packageId","debug","scenario",overLimitScenario)),400);
            assertEquals("ATT-SERVER-INLINE-LOAD-LIMIT",limitError.path("error").path("code").asText());
            assertTrue(limitError.path("error").path("summary").asText().contains("maxWorkloads"));
            JsonNode acceptedLoad=postJson(port,"/att/api/v1/jobs/load",basic,
                    ServerRuntime.JSON.valueToTree(Map.of("packageId","debug","draftId",advancedDraftId,"principal","Spoofed(anonym)")),202);
            String loadJobId=acceptedLoad.path("jobId").asText();long loadDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
            JsonNode loadJob=getJson(port,"/att/api/v1/jobs/"+loadJobId,basic);
            while(!List.of("PASS","FAIL","ERROR","INVALID","CANCELLED").contains(loadJob.path("status").asText())&&System.nanoTime()<loadDeadline) {
                Thread.sleep(20);loadJob=getJson(port,"/att/api/v1/jobs/"+loadJobId,basic);
            }
            assertEquals("PASS",loadJob.path("status").asText(),"The authenticated Advanced Load REST route must validate and submit its immutable Worker scenario");
            assertEquals("att",loadJob.path("principal").asText(),"Authenticated requests must ignore caller-supplied attribution labels");
            assertFalse(loadJob.has("attributionPrincipal"),"Attribution reuses the existing principal property");
            boolean verifyPeriodicCheckpoint=Boolean.getBoolean("att.test.liveCheckpoint");
            JsonNode longScenario=ServerRuntime.JSON.valueToTree(Map.of("schemaVersion","att-load/v1.6",
                    "load",Map.of("users",1,"duration",verifyPeriodicCheckpoint?"7m":"30s"),"workloads",List.of(Map.of("id","cancel-resume",
                            "load",Map.of("users",1),"execution",Map.of("thinkTime","500ms"),
                            "target",Map.of("type","template","id","FORM"),"inputs",Map.of("value","cancel-resume")))));
            JsonNode longDraft=postJson(port,"/att/api/v1/drafts/load",basic,
                    ServerRuntime.JSON.valueToTree(Map.of("packageId","debug","scenario",longScenario)));
            JsonNode cancellable=postJson(port,"/att/api/v1/jobs/load",basic,
                    ServerRuntime.JSON.valueToTree(Map.of("packageId","debug","draftId",longDraft.path("draftId").asText())),202);
            String cancellableJobId=cancellable.path("jobId").asText();
            assertTrue(cancellableJobId.matches("J[0-9A-F]{16}"));
            long resumeAfter=assertRetainedSseEvent(port,basic,cancellableJobId);
            long liveDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(20);JsonNode runningLoad;
            do {
                runningLoad=getJson(port,"/att/api/v1/jobs/"+cancellableJobId,basic);
                if(runningLoad.path("loadProgress").path("counts").path("completed").asLong()>0)break;
                Thread.sleep(100);
            } while(System.nanoTime()<liveDeadline);
            assertEquals("RUNNING",runningLoad.path("status").asText(),runningLoad.toString());
            assertEquals("att-load-live-progress/v1",runningLoad.path("loadProgress").path("schemaVersion").asText());
            assertTrue(runningLoad.path("loadProgress").path("counts").path("completed").asLong()>0,"The actual Worker must publish live counters through the Job API");
            assertTrue(runningLoad.path("loadProgress").path("elapsedMs").asLong()>0);
            assertLiveProgressInSse(port,basic,cancellableJobId);
            if(verifyPeriodicCheckpoint) {
                long checkpointDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(390);
                do {
                    runningLoad=getJson(port,"/att/api/v1/jobs/"+cancellableJobId,basic);
                    if(runningLoad.path("loadCheckpointHistory").size()>0)break;
                    assertEquals("RUNNING",runningLoad.path("status").asText(),"Worker must remain active while waiting for the periodic checkpoint");
                    Thread.sleep(1000);
                } while(System.nanoTime()<checkpointDeadline);
                JsonNode interval=runningLoad.path("loadCheckpointHistory").path(0);
                assertEquals("VERIFIED",interval.path("state").asText(),runningLoad.toString());
                assertEquals(1L,interval.path("startSequence").asLong());assertEquals(2L,interval.path("endSequence").asLong());
                assertTrue(interval.path("counts").path("completed").asLong()>0,"The validated interval contains actual Worker measurements");
                assertFalse(interval.toString().contains("/checkpoints/"),"Worker filesystem paths are not exposed");
                System.out.println("LOAD_LIVE_CHECKPOINT_INTEGRATION durationMs="+interval.path("durationMs").asLong()+" completed="+interval.path("counts").path("completed").asLong());
            }
            assertEquals(200,cancelJob(port,basic,cancellableJobId),"The real Tomcat API must accept cancellation of an active Load job");
            long cancelDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
            JsonNode cancelledJob=getJson(port,"/att/api/v1/jobs/"+cancellableJobId,basic);
            while(!"CANCELLED".equals(cancelledJob.path("status").asText())&&System.nanoTime()<cancelDeadline) {
                Thread.sleep(20);cancelledJob=getJson(port,"/att/api/v1/jobs/"+cancellableJobId,basic);
            }
            JsonNode cancellationResult=getJson(port,"/att/api/v1/jobs/"+cancellableJobId+"/result",basic);
            assertEquals("CANCELLED",cancelledJob.path("status").asText(),"The running Load job must reach a terminal cancellation state: "+cancelledJob+" result="+cancellationResult);
            assertTrue(cancelledJob.path("loadProgress").path("counts").path("completed").asLong()>0,"The last real Worker sample survives cancellation");
            String resultRoute="/att/api/v1/jobs/"+cancellableJobId+"/result";
            long resultDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);JsonNode canonicalResponse;
            do {
                canonicalResponse=getJson(port,resultRoute,basic);
                if("att-load-terminal-result/v1".equals(canonicalResponse.path("result").path("summary").path("schemaVersion").asText()))break;
                Thread.sleep(50);
            } while(System.nanoTime()<resultDeadline);
            JsonNode canonicalResult=canonicalResponse.path("result");
            JsonNode canonicalSummary=canonicalResult.path("summary");
            assertEquals("att-load-terminal-result/v1",canonicalSummary.path("schemaVersion").asText(),"Cancellation must publish the canonical compact result");
            assertEquals("CANCELLED",canonicalSummary.path("execution").path("status").asText());
            String summaryPath=canonicalSummary.path("archive").path("paths").path("loadSummaryJson").asText();
            assertTrue(summaryPath.endsWith("/load-summary.json"),"terminal result="+cancellationResult+" summary="+canonicalSummary);
            String artifactRoute="/att/api/v1/jobs/"+cancellableJobId+"/artifacts";
            long archiveDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);JsonNode finalArchive;
            do {
                finalArchive=getJson(port,artifactRoute,basic);
                if("READY".equals(finalArchive.path("archiveStatus").asText())&&finalArchive.toString().contains(summaryPath))break;
                assertNotEquals("FAILED",finalArchive.path("archiveStatus").asText(),finalArchive.toString());
                Thread.sleep(100);
            } while(System.nanoTime()<archiveDeadline);
            assertEquals("READY",finalArchive.path("archiveStatus").asText(),"The LOAD summary must become available from the terminal archive");
            assertTrue(finalArchive.toString().contains(summaryPath),finalArchive.toString());
            JsonNode archivedSummary=getJson(port,artifactRoute+"/view/"+summaryPath,basic);
            assertEquals("att-load-summary/v1.3",archivedSummary.path("schemaVersion").asText());
            assertEquals("CANCELLED",archivedSummary.path("status").asText());
            assertEquals(canonicalSummary.path("metrics").path("completed").asLong(),archivedSummary.path("metrics").path("completed").asLong(),
                    "The archived final report and canonical result must reconcile completed counts");
            assertLastEventIdResume(port,basic,cancellableJobId,resumeAfter);
            // Exercise the real public API behind the authenticated browser console.
            String jobId=submitJob(port,basic);
            assertEquals(200,get(port,"/att/api/v1/jobs/"+jobId,basic));
            assertEquals(200,get(port,"/att/api/v1/jobs/"+jobId+"/artifacts",basic));
            assertRetainedSseEvent(port,basic,jobId);
            assertEquals(200,cancelJob(port,basic,jobId));
            assertEquals(200,get(port,"/att/api/v1/jobs/"+jobId+"/result",basic));
            assertEquals(415,post(port,basic,"application/x-www-form-urlencoded",null));
            assertEquals(403,post(port,basic,"application/json","https://attacker.example"));
            HttpResponse<String> unauthenticatedOrigin=send(HttpClient.newHttpClient(),port,"POST","/att/api/v1/jobs/run","https://attacker.example",null,"{}");
            assertEquals(401,unauthenticatedOrigin.statusCode(),"Container authentication rejects the request before the API origin policy can return a JSON error");
            assertEquals(400,post(port,basic,"application/json","https://att.example.test",java.util.Map.of(
                    "X-Forwarded-For","203.0.113.10","X-Forwarded-Proto","https",
                    "X-Forwarded-Host","att.example.test","X-Forwarded-Port","443")),
                    "Trusted HTTPS proxy headers must make the external Origin match the Servlet request");
            assertEquals(400,postBody(port,basic,"application/json",null,"{not-json"));
            assertFiveSseObserversReceiveLiveEvents(tomcat,port,basic);
        } finally {tomcat.stop();tomcat.destroy();restore(old);}

        Path disabledConfig=Files.writeString(temp.resolve("inline-load-disabled.yaml"),"server:\n  dataDir: "+yaml(temp.resolve("inline-load-disabled-data"))+"\n  authenticationRequired: true\n  inspection:\n    enabled: true\nworkers:\n  maxConcurrent: 1\n  queuedLimit: 1\n  maxConcurrentLoad: 1\npackages:\n  allowedRoots:\n    - "+yaml(packages)+"\n  entries:\n    debug: "+yaml(debugPackage)+"\n");
        System.setProperty("att.server.config",disabledConfig.toString());
        Tomcat inlineLoadDisabled=start(users,appDirectory("inline-load-disabled"));
        try {
            int port=inlineLoadDisabled.getConnector().getLocalPort();
            String basic="Basic "+Base64.getEncoder().encodeToString("att:secret".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            assertFalse(getJson(port,"/att/api/v1/version",basic).path("inlineLoadEnabled").asBoolean(true));
            assertEquals(403,get(port,"/att/api/v1/packages/debug/load-policy?model=virtualUsers",basic));
            assertEquals(403,get(port,"/att/api/v1/packages/debug/resources/template/not-real/quick-load-form?model=virtualUsers",basic));
            assertEquals(403,get(port,"/att/api/v1/drafts/L"+"0".repeat(32),basic));
            assertEquals(403,get(port,"/att/api/v1/drafts/A"+"0".repeat(32),basic));
            assertEquals(403,postStatus(port,basic,"/att/api/v1/drafts/quick-load",Map.of()));
            assertEquals(403,postStatus(port,basic,"/att/api/v1/drafts/load",Map.of()));
            assertEquals(403,postStatus(port,basic,"/att/api/v1/jobs/load",Map.of("packageId","debug","draftId","A"+"0".repeat(32))));
            JsonNode pathBased=postJson(port,"/att/api/v1/jobs/load",basic,
                    ServerRuntime.JSON.valueToTree(Map.of("packageId","debug","scenario","load/path-based.yaml")),202);
            JsonNode pathBasedStatus=getJson(port,"/att/api/v1/jobs/"+pathBased.path("jobId").asText(),basic);
            assertEquals("load",pathBasedStatus.path("command").asText(),"Disabling browser drafts must still admit the existing path-based Load API");
        } finally {inlineLoadDisabled.stop();inlineLoadDisabled.destroy();restore(old);}

        Path openConfig=Files.writeString(temp.resolve("open-server.yaml"),"server:\n  dataDir: "+yaml(temp.resolve("open-data"))+"\n  authenticationRequired: false\n  authorization:\n    allowAnonymousOperations: true\n  inlineLoad:\n    enabled: true\n    maxWorkloads: 1\n  inspection:\n    enabled: true\nworkers:\n  maxConcurrent: 1\n  queuedLimit: 2\n  maxConcurrentLoad: 3\npackages:\n  allowedRoots:\n    - "+yaml(packages)+"\n  entries:\n    p: "+yaml(packages.resolve("p"))+"\n    debug: "+yaml(debugPackage)+"\n");System.setProperty("att.server.config",openConfig.toString());
        Tomcat open=start(users,appDirectory("anonymous"),true);
        String anonymousDraftToInvalidate=null;
        try {
            int port=open.getConnector().getLocalPort();
            assertEquals(200,request(port,null));assertEquals(200,get(port,"/att/ui/index.html",null));
            assertEquals(200,get(port,"/att/ui/app.js",null));
            assertEquals(200,get(port,"/att/api/v1/health",null));
            assertEquals("4.6.2",getJson(port,"/att/api/v1/version",null).path("version").asText());
            JsonNode registry=getJson(port,"/att/api/v1/registry",null);
            assertEquals("att-package-registry/v1",registry.path("schemaVersion").asText());
            assertEquals("Ready",registry.path("status").asText());
            assertTrue(registry.path("generation").asLong()>0);
            assertFalse(registry.toString().contains(temp.toString()),"Registry responses expose logical IDs only");
            JsonNode scope=getJson(port,"/att/api/v1/packages/debug/scope",null);
            assertEquals("att-source-scope/v1",scope.path("schemaVersion").asText());
            for(String revision:List.of("registryRevision","packageSourceRevision","packageManifestRevision","centralConfigSourceRevision",
                    "activeEffectiveConfigRevision","embeddedEngineSchemaRevision"))assertTrue(scope.path(revision).asText().matches("[a-f0-9]{64}"),revision);
            assertFalse(scope.toString().contains(temp.toString()),"Source scope responses must not reveal paths");
            assertEquals("debug",getJson(port,"/att/api/v1/packages/debug",null).path("packageId").asText());
            JsonNode resources=getJson(port,"/att/api/v1/packages/debug/resources?type=template",null);
            String resourceId=resources.path("items").get(0).path("resourceId").asText();
            String resourcePath="/att/api/v1/packages/debug/resources/template/"+resourceId;
            JsonNode form=getJson(port,resourcePath+"/debug-form",null);
            assertEquals("FORM",form.path("target").path("id").asText());
            assertEquals("declared",getJson(port,"/att/api/v1/packages/debug/configuration?view=declared",null).path("view").asText());
            JsonNode configFiles=getJson(port,"/att/api/v1/packages/debug/configuration/files?limit=100",null);
            assertEquals("ready",configFiles.path("state").asText());
            assertTrue(configFiles.path("items").isArray());
            JsonNode configSource=getJson(port,"/att/api/v1/packages/debug/configuration/source?path=config/config.yaml",null);
            assertTrue(configSource.has("available"));
            assertEquals("virtualUsers",getJson(port,"/att/api/v1/packages/debug/load-policy?model=virtualUsers",null).path("model").asText());

            // Browser requests pass through the reverse-proxy context path and retain same-origin checks.
            JsonNode debugDraft=postJsonViaTrustedProxy(port,"/att/api/v1/drafts/debug",null,
                    ServerRuntime.JSON.valueToTree(Map.of("packageId","debug","target",Map.of("type","template","id","FORM"),"input",form.path("input"))),201);
            String debugDraftId=debugDraft.path("draftId").asText();
            assertTrue(debugDraftId.startsWith("D"));
            assertEquals(200,get(port,"/att/api/v1/drafts/"+debugDraftId,null),"Anonymous callers share one draft identity");
            JsonNode debugAccepted=postJsonViaTrustedProxy(port,"/att/api/v1/jobs/debug",null,
                    ServerRuntime.JSON.valueToTree(Map.of("packageId","debug","draftId",debugDraftId,"principal","Debug User")),202);
            JsonNode debugJob=waitForTerminalJob(port,debugAccepted.path("jobId").asText());
            assertEquals("Debug User(anonym)",debugJob.path("principal").asText());
            assertEquals("PASS",debugJob.path("status").asText());

            JsonNode quickForm=getJson(port,resourcePath+"/quick-load-form?model=virtualUsers",null);
            JsonNode quickDraft=postJsonViaTrustedProxy(port,"/att/api/v1/drafts/quick-load",null,
                    ServerRuntime.JSON.valueToTree(Map.of("packageId","debug","target",Map.of("type","template","id","FORM"),"model","virtualUsers",
                            "input",quickForm.path("input"),"load",Map.of("users",1,"duration","1s"),"execution",Map.of(),"testdata",List.of())),201);
            String quickDraftId=quickDraft.path("draftId").asText();
            assertTrue(quickDraftId.startsWith("L"));
            assertEquals(200,get(port,"/att/api/v1/drafts/"+quickDraftId,null));
            JsonNode draftSources=sourceLeaseRevisions(temp.resolve("open-data"),"draft:");
            assertTrue(draftSources.path("packageSourceRevision").path("revision").asText().matches("R[A-F0-9]{32}"));
            assertTrue(draftSources.path("configSource").path("revision").asText().matches("R[A-F0-9]{32}"));
            JsonNode quickAccepted=postJsonViaTrustedProxy(port,"/att/api/v1/jobs/load",null,
                    ServerRuntime.JSON.valueToTree(Map.of("packageId","debug","draftId",quickDraftId,"principal","Quick User")),202);
            JsonNode acceptedSources=sourceLeaseRevisions(temp.resolve("open-data"),"job:"+quickAccepted.path("jobId").asText());
            assertEquals(draftSources.path("packageSourceRevision"),acceptedSources.path("packageSourceRevision"));
            assertEquals(draftSources.path("configSource"),acceptedSources.path("configSource"));
            JsonNode quickJob=waitForTerminalJob(port,quickAccepted.path("jobId").asText());
            assertEquals("Quick User(anonym)",quickJob.path("principal").asText());
            assertEquals("PASS",quickJob.path("status").asText());

            JsonNode advancedScenario=ServerRuntime.JSON.valueToTree(Map.of("schemaVersion","att-load/v1.6",
                    "load",Map.of("users",1,"duration","1s"),"workloads",List.of(Map.of("id","anonymous-load",
                            "load",Map.of("users",1),"target",Map.of("type","template","id","FORM"),"inputs",Map.of("value","anonymous")))));
            JsonNode advancedDraft=postJsonViaTrustedProxy(port,"/att/api/v1/drafts/load",null,
                    ServerRuntime.JSON.valueToTree(Map.of("packageId","debug","scenario",advancedScenario)),201);
            String advancedDraftId=advancedDraft.path("draftId").asText();
            assertTrue(advancedDraftId.startsWith("A"));
            assertEquals(200,get(port,"/att/api/v1/drafts/"+advancedDraftId,null));
            JsonNode advancedAccepted=postJsonViaTrustedProxy(port,"/att/api/v1/jobs/load",null,
                    ServerRuntime.JSON.valueToTree(Map.of("packageId","debug","draftId",advancedDraftId,"principal","Advanced User")),202);
            JsonNode advancedJob=waitForTerminalJob(port,advancedAccepted.path("jobId").asText());
            assertEquals("Advanced User(anonym)",advancedJob.path("principal").asText());
            assertEquals("PASS",advancedJob.path("status").asText());

            // ATT Remote's no-auth request flow uses the same Server identity for each legacy operation.
            JsonNode invalidName=postErrorJson(port,"/att/api/v1/jobs/run",null,
                    ServerRuntime.JSON.valueToTree(Map.of("packageId","p","all",true,"principal","Bob(anonym)")),400);
            assertEquals("ATT-SERVER-INVALID-REQUEST",invalidName.path("error").path("code").asText(),"Callers cannot supply or double the reserved anonymous suffix");
            JsonNode remoteAccepted=postJson(port,"/att/api/v1/jobs/run",null,
                    ServerRuntime.JSON.valueToTree(Map.of("packageId","p","all",true,"principal","Bob")),202);
            String remoteJobId=remoteAccepted.path("jobId").asText();
            JsonNode remoteJob=waitForTerminalJob(port,remoteJobId);
            assertEquals("Bob(anonym)",remoteJob.path("principal").asText());
            assertTrue(remoteJob.has("submittedBy"));assertTrue(remoteJob.path("submittedBy").isNull(),"Unverified anonymous display labels are not authenticated submitters");
            assertTrue(remoteJob.path("executionPrincipal").isNull(),"Unverified anonymous display labels are not execution identities");
            JsonNode validateAccepted=postJson(port,"/att/api/v1/jobs/validate",null,
                    ServerRuntime.JSON.valueToTree(Map.of("packageId","debug","validationScope","package","principal","Alice")),202);
            assertEquals("Alice(anonym)",waitForTerminalJob(port,validateAccepted.path("jobId").asText()).path("principal").asText());
            JsonNode remoteDebugAccepted=postJson(port,"/att/api/v1/jobs/debug",null,
                    ServerRuntime.JSON.valueToTree(Map.of("packageId","debug","target",Map.of("type","template","id","FORM"),"principal","Carol")),202);
            assertEquals("Carol(anonym)",waitForTerminalJob(port,remoteDebugAccepted.path("jobId").asText()).path("principal").asText());
            JsonNode remoteLoadAccepted=postJson(port,"/att/api/v1/jobs/load",null,
                    ServerRuntime.JSON.valueToTree(Map.of("packageId","debug","scenario","load/path-based.yaml","principal","Dan")),202);
            assertEquals("Dan(anonym)",waitForTerminalJob(port,remoteLoadAccepted.path("jobId").asText()).path("principal").asText());
            assertEquals(200,get(port,"/att/api/v1/jobs",null));
            JsonNode namedJobs=getJson(port,"/att/api/v1/jobs?principal=Bob%28anonym%29",null).path("items");
            assertEquals(1,namedJobs.size(),"Principal search filters on the existing persisted principal column");
            assertEquals("Bob(anonym)",namedJobs.get(0).path("principal").asText());
            assertEquals(200,get(port,"/att/api/v1/jobs/"+remoteJobId+"/artifacts",null));
            assertRetainedSseEvent(port,null,remoteJobId);
            assertEquals(200,cancelJob(port,null,remoteJobId));
            assertEquals(200,get(port,"/att/api/v1/jobs/"+remoteJobId+"/result",null));
            assertEquals(400,post(port,null,"application/json","https://attacker.example",Map.of(
                    "X-Forwarded-For","203.0.113.10","X-Forwarded-Proto","https",
                    "X-Forwarded-Host","att.example.test","X-Forwarded-Port","443")),
                    "Anonymous mode defaults to origin-check relaxation; request validation still applies");
            JsonNode unlabelledAccepted=postJson(port,"/att/api/v1/jobs/run",null,
                    ServerRuntime.JSON.valueToTree(Map.of("packageId","p","all",true)),202);
            JsonNode unlabelledJob=waitForTerminalJob(port,unlabelledAccepted.path("jobId").asText());
            assertEquals("anonymous",unlabelledJob.path("principal").asText(),"Omitting the label keeps the shared default identity");
            JsonNode blankLabelAccepted=postJson(port,"/att/api/v1/jobs/run",null,
                    ServerRuntime.JSON.valueToTree(Map.of("packageId","p","all",true,"principal"," \t ")),202);
            JsonNode blankLabelJob=waitForTerminalJob(port,blankLabelAccepted.path("jobId").asText());
            assertEquals("anonymous",blankLabelJob.path("principal").asText(),"A blank label uses the same stable default as an omitted label");
            assertRemoteNoAuthCommands(port);
            JsonNode pendingDraft=postJsonViaTrustedProxy(port,"/att/api/v1/drafts/debug",null,
                    ServerRuntime.JSON.valueToTree(Map.of("packageId","debug","target",Map.of("type","template","id","FORM"),"input",form.path("input"))),201);
            anonymousDraftToInvalidate=pendingDraft.path("draftId").asText();
        }
        finally {open.stop();open.destroy();restore(old);}

        assertTrue(auditCount(temp.resolve("open-data"),"anonymous")>0,"Unlabelled anonymous jobs keep the shared default identity in audit records");
        assertTrue(auditCount(temp.resolve("open-data"),"Bob(anonym)")>0,"Named anonymous job submissions use their server-formatted principal in audit records");

        Files.writeString(openConfig,Files.readString(openConfig)
                .replace("authenticationRequired: false","authenticationRequired: true")
                .replace("allowAnonymousOperations: true","allowAnonymousOperations: false"));
        System.setProperty("att.server.config",openConfig.toString());
        Tomcat restarted=start(users,appDirectory("anonymous-restart-authenticated"));
        try {
            int port=restarted.getConnector().getLocalPort();String path="/att/api/v1/drafts/"+anonymousDraftToInvalidate;
            String basic="Basic "+Base64.getEncoder().encodeToString("att:secret".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            assertEquals(401,get(port,path,null),"Enabling authentication on restart must protect the former anonymous draft");
            assertEquals(404,get(port,path,basic),"Anonymous drafts are discarded on restart and never transferred to authenticated users");
        } finally {restarted.stop();restarted.destroy();restore(old);}
    }

    private static JsonNode sourceLeaseRevisions(Path data,String ownerPrefix) throws Exception {
        try(var files=Files.list(data.resolve("job-source-closures/leases"))) {
            for(Path file:files.toList()) {
                JsonNode lease=ServerRuntime.JSON.readTree(file.toFile());
                for(JsonNode owner:lease.path("owners"))
                    if(owner.asText().startsWith(ownerPrefix))return lease.path("revisions");
            }
        }
        throw new AssertionError("No durable source lease for "+ownerPrefix);
    }

    @Test void inspectorDisclosureAndAnonymousSchedulePoliciesWorkThroughTomcat() throws Exception {
        previousAttHome=System.getProperty("att.home");Path localHome=createLocalRuntime();System.setProperty("att.home",localHome.toString());
        String oldConfig=System.getProperty("att.server.config");
        Path packages=Files.createDirectory(temp.resolve("inspection-packages"));Path packageRoot=Files.createDirectory(packages.resolve("debug"));
        Path template=Files.createDirectories(packageRoot.resolve("templates/FORM"));
        Files.createDirectories(packageRoot.resolve("testcase"));
        Files.createDirectories(packageRoot.resolve("load"));Files.createDirectories(packageRoot.resolve("testdata"));Files.createDirectories(packageRoot.resolve("payloads"));
        Path runtimeConfig=Files.createDirectories(localHome.resolve("config")).resolve("config.yaml");
        Files.writeString(packageRoot.resolve("package.yaml"),"schemaVersion: att-package/v1\ntestdata: {descriptors: [testdata/customers.yaml]}\n");
        Files.writeString(runtimeConfig,"schemaVersion: att-config/v2.12\nenvironment: SIT\n"
                +"environments:\n  SIT: {}\n  UAT: {}\ntestcase:\n  root: testcase\ntemplates:\n  root: templates\n");
        Files.writeString(packageRoot.resolve("testdata/customers.yaml"),"schemaVersion: att-testdata/v1.0\nid: customers\nrecords:\n"
                +"  - accountId: A-1001\n    status: ACTIVE\n    email: customer@example.test\n  - accountId: A-1002\n    status: CLOSED\n    email: other@example.test\nselection:\n  strategy: sequential\n");
        Files.writeString(packageRoot.resolve("payloads/request.xml"),"<request><accountId>A-1001</accountId><email>private@example.test</email>"
                +"<address>12 Main Street</address><password>payload-secret</password></request>");
        Files.writeString(template.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: FORM\ndescription: ordinary template description\nactions:\n"
                +"  log:\n    type: log\n    message: '&{payloads/request.xml}'\n");
        Files.writeString(packageRoot.resolve("load/scenario.yaml"),"schemaVersion: att-load/v1.6\nworkloads:\n"
                +"  - id: smoke\n    target: {type: template, id: FORM}\n    load: {users: 1, duration: 1s}\n");
        Path users=Files.writeString(temp.resolve("inspection-users.xml"),"<tomcat-users><role rolename=\"ATT_USER\"/><user username=\"att\" password=\"secret\" roles=\"ATT_USER\"/></tomcat-users>");
        Path authenticatedConfig=Files.writeString(temp.resolve("inspection-authenticated.yaml"),"server:\n  dataDir: "+yaml(temp.resolve("inspection-authenticated-data"))
                +"\n  authenticationRequired: true\n  inspection:\n    enabled: true\nworkers:\n  maxConcurrent: 1\n  queuedLimit: 2\n  maxConcurrentLoad: 1\npackages:\n  allowedRoots:\n    - "+yaml(packages)+"\n  entries:\n    debug: "+yaml(packageRoot)+"\n");
        Tomcat authenticated=null,anonymous=null;
        try {
            System.setProperty("att.server.config",authenticatedConfig.toString());
            authenticated=start(users,appDirectory("inspection-authenticated"),true);
            int port=authenticated.getConnector().getLocalPort();
            String basic="Basic "+Base64.getEncoder().encodeToString("att:secret".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            JsonNode resources=getJson(port,"/att/api/v1/packages/debug/resources?type=template",basic);
            String resourceId=resources.path("items").get(0).path("resourceId").asText();
            String resourcePath="/att/api/v1/packages/debug/resources/template/"+resourceId;
            assertEquals(401,get(port,resourcePath+"/source",null));
            assertEquals(401,get(port,"/att/api/v1/packages/debug/configuration/testdata/customers/records?environment=SIT",null));
            JsonNode source=getJson(port,resourcePath+"/source",basic);
            assertTrue(source.path("available").asBoolean(),source.toString());
            assertTrue(source.path("resource").path("sourceAvailable").asBoolean());
            assertFalse(source.path("resource").path("redactionEnabled").asBoolean(true));
            assertTrue(source.path("text").asText().contains("ordinary template description"));
            assertEquals(1,source.path("fileReferences").size());
            String referenceId=source.path("fileReferences").get(0).path("referenceId").asText();
            assertEquals("payloads/request.xml",source.path("fileReferences").get(0).path("logicalPath").asText());
            assertEquals(401,get(port,resourcePath+"/source-file?referenceId="+referenceId,null));
            JsonNode referenced=getJson(port,resourcePath+"/source-file?referenceId="+referenceId,basic);
            assertTrue(referenced.path("available").asBoolean(),referenced.toString());
            assertTrue(referenced.path("text").asText().contains("A-1001"));
            assertTrue(referenced.path("text").asText().contains("private@example.test"));
            assertTrue(referenced.path("text").asText().contains("12 Main Street"));
            assertFalse(referenced.path("text").asText().contains("payload-secret"));
            JsonNode records=getJson(port,"/att/api/v1/packages/debug/configuration/testdata/customers/records?environment=SIT&offset=0&limit=1",basic);
            assertFalse(records.path("redactionEnabled").asBoolean(true));assertEquals(2,records.path("total").asInt());
            assertEquals(1,records.path("nextOffset").asInt());
            assertEquals("A-1001",records.path("records").get(0).path("value").path("accountId").asText());
            assertEquals("customer@example.test",records.path("records").get(0).path("value").path("email").asText());
            assertTrue(records.toString().contains("customer@example.test"));
            JsonNode compare=getJson(port,"/att/api/v1/packages/debug/configuration/compare?left=SIT&right=UAT&section=globals&offset=0&limit=50",basic);
            assertEquals("globals",compare.path("section").asText());
            assertTrue(compare.path("fields").size()>0);
            for(JsonNode field:compare.path("fields"))assertTrue(field.path("path").asText().startsWith("globals."));
            assertEquals(404,get(port,"/att/api/v1/load-schedules",basic),"The scheduling feature gate remains independent of authentication");
        } finally {if(authenticated!=null){authenticated.stop();authenticated.destroy();}}

        Path anonymousConfig=Files.writeString(temp.resolve("inspection-anonymous.yaml"),"server:\n  dataDir: "+yaml(temp.resolve("inspection-anonymous-data"))
                +"\n  authenticationRequired: false\n  authorization:\n    allowAnonymousOperations: true\n  inspection:\n    enabled: true\n  scheduling:\n    enabled: true\nworkers:\n  maxConcurrent: 1\n  queuedLimit: 2\n  maxConcurrentLoad: 1\npackages:\n  allowedRoots:\n    - "+yaml(packages)+"\n  entries:\n    debug: "+yaml(packageRoot)+"\n");
        try {
            System.setProperty("att.server.config",anonymousConfig.toString());
            anonymous=start(users,appDirectory("inspection-anonymous"),true);
            int port=anonymous.getConnector().getLocalPort();
            JsonNode resources=getJson(port,"/att/api/v1/packages/debug/resources?type=template",null);
            String resourceId=resources.path("items").get(0).path("resourceId").asText();
            JsonNode source=getJson(port,"/att/api/v1/packages/debug/resources/template/"+resourceId+"/source",null);
            assertTrue(source.path("available").asBoolean(),source.toString());
            String referenceId=source.path("fileReferences").get(0).path("referenceId").asText();
            JsonNode referenced=getJson(port,"/att/api/v1/packages/debug/resources/template/"+resourceId+"/source-file?referenceId="+referenceId,null);
            assertTrue(referenced.path("available").asBoolean(),referenced.toString());
            assertTrue(referenced.path("text").asText().contains("private@example.test"));
            assertTrue(referenced.path("text").asText().contains("12 Main Street"));
            assertFalse(referenced.path("text").asText().contains("payload-secret"));
            JsonNode records=getJson(port,"/att/api/v1/packages/debug/configuration/testdata/customers/records?environment=SIT&offset=0&limit=1",null);
            assertEquals("A-1001",records.path("records").get(0).path("value").path("accountId").asText());
            assertEquals("customer@example.test",records.path("records").get(0).path("value").path("email").asText());
            HttpClient client=HttpClient.newHttpClient();
            HttpResponse<String> relaxedOrigin=send(client,port,"POST","/att/api/v1/load-schedules/preview","https://attacker.example",null,
                    "{\"timezone\":\"UTC\",\"cron\":\"0 2 * * *\"}");
            assertEquals(200,relaxedOrigin.statusCode(),relaxedOrigin.body());
            JsonNode schedule=postJsonViaTrustedProxy(port,"/att/api/v1/load-schedules",null,
                    ServerRuntime.JSON.valueToTree(Map.of("name","Anonymous SIT","packageId","debug","scenario","load/scenario.yaml",
                            "environment","SIT","timezone","UTC","cron","0 2 * * *","enabled",false)),201);
            String scheduleId=schedule.path("id").asText();assertFalse(scheduleId.isBlank());
            assertEquals(scheduleId,getJson(port,"/att/api/v1/load-schedules",null).path("items").get(0).path("id").asText());
            assertEquals(0,getJson(port,"/att/api/v1/load-schedules?packageId=debug&environmentDefault=true",null).path("items").size());
            assertEquals(scheduleId,getJson(port,"/att/api/v1/load-schedules?packageId=debug&environment=SIT",null).path("items").get(0).path("id").asText());
            assertEquals(scheduleId,getJson(port,"/att/api/v1/load-schedules/"+scheduleId,null).path("id").asText());
            assertEquals(200,send(client,port,"DELETE","/att/api/v1/load-schedules/"+scheduleId,"https://att.example.test",null,"{}").statusCode());
        } finally {
            if(anonymous!=null){anonymous.stop();anonymous.destroy();}
            restore(oldConfig);
        }
    }

    private Path createLocalRuntime() throws Exception {
        Path home=Files.createDirectory(temp.resolve("local-runtime"));
        Path lib=Files.createDirectories(home.resolve("lib"));
        Path runtimeConfig=Files.createDirectories(home.resolve("config")).resolve("config.yaml");
        Files.writeString(runtimeConfig,"schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments:\n  SIT: {}\n"
                +"testcase: {root: testcase}\ntemplates: {root: templates}\n");
        Set<String> added=new HashSet<>();
        try(JarOutputStream jar=new JarOutputStream(Files.newOutputStream(lib.resolve("att-local-"+ServerBuildInfo.PRODUCT+".jar")))) {
            for(String module:List.of("att-security","att-cli","att-engine","att-remote","att-server-api","att-worker")) {
                Path classes=Path.of(module,"target/classes");
                try(var paths=Files.walk(classes)) {
                    for(Path source:(Iterable<Path>)paths.filter(Files::isRegularFile)::iterator) {
                        String name=classes.relativize(source).toString().replace(java.io.File.separatorChar,'/');
                        if(!added.add(name))continue;
                        jar.putNextEntry(new JarEntry(name));Files.copy(source,jar);jar.closeEntry();
                    }
                }
            }
        }
        String classpath=System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"));
        for(String element:classpath.split(java.util.regex.Pattern.quote(System.getProperty("path.separator")))) {
            Path dependency=Path.of(element);
            if(!Files.isRegularFile(dependency)||!dependency.getFileName().toString().endsWith(".jar"))continue;
            String name=dependency.getFileName().toString();
            if(name.startsWith("att-")||name.startsWith("tomcat-")||name.contains("servlet-api"))continue;
            Path target=lib.resolve(name);
            if(!Files.exists(target))Files.copy(dependency,target);
        }
        return home;
    }

    private Tomcat start(Path users,Path app) throws Exception {return start(users,app,false);}
    private Tomcat start(Path users,Path app,boolean trustedProxy) throws Exception {return start(users,app,trustedProxy,false);}
    private Tomcat start(Path users,Path app,boolean trustedProxy,boolean failAfterAuthentication) throws Exception {
        Tomcat tomcat=new Tomcat();tomcat.setBaseDir(temp.resolve("tomcat-"+System.nanoTime()).toString());tomcat.setPort(0);tomcat.getConnector();MemoryRealm realm=new MemoryRealm();realm.setPathname(users.toString());tomcat.getEngine().setRealm(realm);
        if(trustedProxy){RemoteIpValve valve=new RemoteIpValve();valve.setInternalProxies("127\\.0\\.0\\.1");valve.setRemoteIpHeader("X-Forwarded-For");valve.setProtocolHeader("X-Forwarded-Proto");valve.setHostHeader("X-Forwarded-Host");valve.setPortHeader("X-Forwarded-Port");tomcat.getEngine().getPipeline().addValve(valve);}
        Context context=tomcat.addWebapp("/att",app.toString());
        if(failAfterAuthentication){Tomcat.addServlet(context,"testFailure",new jakarta.servlet.http.HttpServlet(){@Override protected void doGet(jakarta.servlet.http.HttpServletRequest request,jakarta.servlet.http.HttpServletResponse response)throws java.io.IOException, jakarta.servlet.ServletException {throw new jakarta.servlet.ServletException("deliberate downstream failure");}});context.addServletMappingDecoded("/api/v1/test-failure","testFailure");}
        tomcat.start();return tomcat;
    }
    private Path appDirectory(String name)throws Exception {
        Path app=Files.createDirectory(temp.resolve(name));Path webInf=Files.createDirectories(app.resolve("WEB-INF"));Path classes=Files.createDirectories(webInf.resolve("classes"));Files.createDirectories(webInf.resolve("lib"));
        String classpath=System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"));int index=0;
        for(String element:classpath.split(java.util.regex.Pattern.quote(System.getProperty("path.separator")))){Path entry=Path.of(element);if(Files.isDirectory(entry)){try(var paths=Files.walk(entry)){for(Path source:(Iterable<Path>)paths.filter(Files::isRegularFile)::iterator){Path target=classes.resolve(entry.relativize(source).toString());Files.createDirectories(target.getParent());if(!Files.exists(target))Files.copy(source,target);}}}else if(Files.isRegularFile(entry)&&entry.toString().endsWith(".jar")&&!entry.getFileName().toString().startsWith("tomcat-embed-")&&!entry.getFileName().toString().contains("servlet-api")){Path target=webInf.resolve("lib").resolve(entry.getFileName());Files.copy(entry,target,StandardCopyOption.REPLACE_EXISTING);}index++;}
        Path descriptor=Path.of("src/main/webapp/WEB-INF/web.xml");
        if(!Files.isRegularFile(descriptor))descriptor=Path.of("att-server/src/main/webapp/WEB-INF/web.xml");
        try(var input=Files.newInputStream(descriptor)){Files.copy(input,webInf.resolve("web.xml"));}
        Path ui=Files.createDirectories(app.resolve("ui"));
        for(String asset:java.util.List.of("index.html","app.js","app.css","login.html","login.js","login.css")) {
            try(var stream=Thread.currentThread().getContextClassLoader().getResourceAsStream("META-INF/resources/ui/"+asset)) {
                assertNotNull(stream,"ATT Web UI asset must exist on test classpath: "+asset);
                Files.copy(stream,ui.resolve(asset));
            }
        }
        addModuleJar(webInf.resolve("lib"),"att-worker",Path.of("att-worker/target/classes"));
        addModuleJar(webInf.resolve("lib"),"att-engine",Path.of("att-engine/target/classes"));
        addModuleJar(webInf.resolve("lib"),"att-server-api",Path.of("att-server-api/target/classes"));
        return app;
    }

    private static String submitJob(int port,String authorization)throws Exception {
        HttpURLConnection c=(HttpURLConnection)new URL("http://127.0.0.1:"+port+"/att/api/v1/jobs/run").openConnection();
        c.setConnectTimeout(3000);c.setReadTimeout(5000);
        c.setRequestMethod("POST");c.setDoOutput(true);
        c.setRequestProperty("Authorization",authorization);
        c.setRequestProperty("Content-Type","application/json");
        try(var out=c.getOutputStream()) {out.write("{\"packageId\":\"p\",\"all\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8));}
        assertEquals(202,c.getResponseCode());
        String json=new String(c.getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
        c.disconnect();
        String id=ServerRuntime.JSON.readTree(json).path("jobId").asText();
        assertTrue(id.matches("J[0-9A-F]{16}"));
        return id;
    }
    private static long assertRetainedSseEvent(int port,String authorization,String id)throws Exception {
        HttpURLConnection c=(HttpURLConnection)new URL("http://127.0.0.1:"+port+"/att/api/v1/jobs/"+id+"/events").openConnection();
        c.setReadTimeout(5000);if(authorization!=null)c.setRequestProperty("Authorization",authorization);
        assertEquals(200,c.getResponseCode());assertTrue(c.getHeaderField("Content-Type").startsWith("text/event-stream"));
        try(var reader=new java.io.BufferedReader(new java.io.InputStreamReader(c.getInputStream(),java.nio.charset.StandardCharsets.UTF_8))) {
            String line=reader.readLine();assertNotNull(line,"SSE must replay retained job events");assertTrue(line.startsWith("id: "),"SSE must replay retained job events");
            return Long.parseLong(line.substring(4));
        } finally {c.disconnect();}
    }
    private static void assertLiveProgressInSse(int port,String authorization,String id)throws Exception {
        HttpURLConnection c=(HttpURLConnection)new URL("http://127.0.0.1:"+port+"/att/api/v1/jobs/"+id+"/events").openConnection();
        c.setReadTimeout(10000);c.setRequestProperty("Authorization",authorization);assertEquals(200,c.getResponseCode());
        try(var reader=new java.io.BufferedReader(new java.io.InputStreamReader(c.getInputStream(),java.nio.charset.StandardCharsets.UTF_8))) {
            String line;boolean found=false;while((line=reader.readLine())!=null)if(line.startsWith("data: ")) {
                JsonNode progress=ServerRuntime.JSON.readTree(line.substring(6)).path("loadProgress");
                if(progress.path("counts").path("completed").asLong()>0){assertEquals("att-load-live-progress/v1",progress.path("schemaVersion").asText());found=true;break;}
            }
            assertTrue(found,"The real Worker progress must be replayed through the authorized SSE journal");
        } finally {c.disconnect();}
    }
    private static void assertLastEventIdResume(int port,String authorization,String id,long cursor)throws Exception {
        HttpURLConnection c=(HttpURLConnection)new URL("http://127.0.0.1:"+port+"/att/api/v1/jobs/"+id+"/events").openConnection();
        c.setReadTimeout(10000);if(authorization!=null)c.setRequestProperty("Authorization",authorization);
        c.setRequestProperty("Last-Event-ID",Long.toString(cursor));
        assertEquals(200,c.getResponseCode(),"The real Tomcat event endpoint must accept a Last-Event-ID resume request");
        long previous=cursor;boolean sawEvent=false,sawCancelled=false;
        try(var reader=new java.io.BufferedReader(new java.io.InputStreamReader(c.getInputStream(),java.nio.charset.StandardCharsets.UTF_8))) {
            String line;
            while((line=reader.readLine())!=null) {
                if(line.startsWith("id: ")) {
                    long eventId=Long.parseLong(line.substring(4));assertTrue(eventId>previous,"Resumed SSE must not replay events at or before Last-Event-ID");previous=eventId;sawEvent=true;
                } else if(line.startsWith("data: ")) {
                    JsonNode data=ServerRuntime.JSON.readTree(line.substring(6));
                    if("CANCELLED".equals(data.path("status").asText()))sawCancelled=true;
                }
            }
        } finally {c.disconnect();}
        assertTrue(sawEvent,"A resumed stream must deliver events newer than Last-Event-ID");
        assertTrue(sawCancelled,"The resumed stream must include the terminal CANCELLED status");
    }
    private static int cancelJob(int port,String authorization,String id)throws Exception {
        HttpURLConnection c=(HttpURLConnection)new URL("http://127.0.0.1:"+port+"/att/api/v1/jobs/"+id).openConnection();
        c.setRequestMethod("DELETE");if(authorization!=null)c.setRequestProperty("Authorization",authorization);c.setReadTimeout(5000);
        try{return c.getResponseCode();}finally{c.disconnect();}
    }
    private static int post(int port,String authorization,String contentType,String origin)throws Exception {return post(port,authorization,contentType,origin,java.util.Map.of());}
    private static int post(int port,String authorization,String contentType,String origin,java.util.Map<String,String> extraHeaders)throws Exception {
        try(java.net.Socket socket=new java.net.Socket("127.0.0.1",port)) {socket.setSoTimeout(3000);java.io.OutputStream out=socket.getOutputStream();String body="{}";StringBuilder request=new StringBuilder("POST /att/api/v1/jobs/run HTTP/1.1\r\nHost: 127.0.0.1:").append(port).append("\r\nConnection: close\r\n");if(authorization!=null)request.append("Authorization: ").append(authorization).append("\r\n");request.append("Content-Type: ").append(contentType).append("\r\nContent-Length: ").append(body.length()).append("\r\n");if(origin!=null)request.append("Origin: ").append(origin).append("\r\n");extraHeaders.forEach((name,value)->request.append(name).append(": ").append(value).append("\r\n"));request.append("\r\n").append(body);out.write(request.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));out.flush();String status=new java.io.BufferedReader(new java.io.InputStreamReader(socket.getInputStream(),java.nio.charset.StandardCharsets.UTF_8)).readLine();return Integer.parseInt(status.split(" ")[1]);}
    }
    private static int request(int port,String authorization)throws Exception {return get(port,"/att/api/v1/packages",authorization);}
    private static int get(int port,String uri,String authorization)throws Exception {HttpURLConnection connection=(HttpURLConnection)new URL("http://127.0.0.1:"+port+uri).openConnection();connection.setConnectTimeout(3000);connection.setReadTimeout(3000);if(authorization!=null)connection.setRequestProperty("Authorization",authorization);int code=connection.getResponseCode();if(code==401)assertTrue(connection.getHeaderField("WWW-Authenticate").startsWith("Basic"));
        if(code==200&&uri.startsWith("/att/ui/")) {assertEquals("nosniff",connection.getHeaderField("X-Content-Type-Options"));assertNotNull(connection.getHeaderField("Content-Security-Policy"));}
        connection.disconnect();return code;}
    private static JsonNode getJson(int port,String uri,String authorization)throws Exception {
        HttpURLConnection connection=(HttpURLConnection)new URL("http://127.0.0.1:"+port+uri).openConnection();connection.setConnectTimeout(5000);connection.setReadTimeout(30000);
        if(authorization!=null)connection.setRequestProperty("Authorization",authorization);
        assertEquals(200,connection.getResponseCode());try{return ServerRuntime.JSON.readTree(connection.getInputStream());}finally{connection.disconnect();}
    }
    private String registryServerYaml(Path data,Path allowedRoot,Map<String,Path> entries) {
        StringBuilder yaml=new StringBuilder("server:\n  dataDir: ").append(yaml(data)).append("\n  authenticationRequired: false\n")
                .append("  authorization:\n    allowAnonymousOperations: true\nworkers: {}\npackages:\n  allowedRoots:\n    - ")
                .append(yaml(allowedRoot)).append("\n  entries:\n");
        new java.util.TreeMap<>(entries).forEach((id,path)->yaml.append("    ").append(id).append(": ").append(yaml(path)).append('\n'));
        return yaml.toString();
    }
    private static List<String> registryIds(JsonNode registry) {
        List<String> result=new ArrayList<>();for(JsonNode item:registry.path("packages"))result.add(item.path("packageId").asText());return result;
    }
    private static JsonNode waitForRegistry(int port,java.util.function.Predicate<JsonNode> condition)throws Exception {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);JsonNode registry=getJson(port,"/att/api/v1/registry",null);
        while(!condition.test(registry)&&System.nanoTime()<deadline) {Thread.sleep(100);registry=getJson(port,"/att/api/v1/registry",null);}
        assertTrue(condition.test(registry),"Registry did not converge before timeout: "+registry);
        return registry;
    }
    private static JsonNode postJson(int port,String uri,String authorization,JsonNode body)throws Exception {
        return postJson(port,uri,authorization,body,201);
    }
    private static JsonNode postJson(int port,String uri,String authorization,JsonNode body,int expectedStatus)throws Exception {
        HttpURLConnection connection=(HttpURLConnection)new URL("http://127.0.0.1:"+port+uri).openConnection();connection.setConnectTimeout(5000);connection.setReadTimeout(30000);
        connection.setRequestMethod("POST");connection.setDoOutput(true);if(authorization!=null)connection.setRequestProperty("Authorization",authorization);connection.setRequestProperty("Content-Type","application/json");
        try(var output=connection.getOutputStream()){output.write(ServerRuntime.JSON.writeValueAsBytes(body));}
        int actualStatus=connection.getResponseCode();if(actualStatus!=expectedStatus){java.io.InputStream error=connection.getErrorStream();String detail=error==null?"":new String(error.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);assertEquals(expectedStatus,actualStatus,detail);}try{return ServerRuntime.JSON.readTree(connection.getInputStream());}finally{connection.disconnect();}
    }
    private static JsonNode postJsonViaTrustedProxy(int port,String uri,String authorization,JsonNode body,int expectedStatus)throws Exception {
        HttpURLConnection connection=(HttpURLConnection)new URL("http://127.0.0.1:"+port+uri).openConnection();connection.setConnectTimeout(5000);connection.setReadTimeout(30000);
        connection.setRequestMethod("POST");connection.setDoOutput(true);if(authorization!=null)connection.setRequestProperty("Authorization",authorization);
        connection.setRequestProperty("Content-Type","application/json");connection.setRequestProperty("Origin","https://att.example.test");
        connection.setRequestProperty("X-Forwarded-For","203.0.113.10");connection.setRequestProperty("X-Forwarded-Proto","https");
        connection.setRequestProperty("X-Forwarded-Host","att.example.test");connection.setRequestProperty("X-Forwarded-Port","443");
        try(var output=connection.getOutputStream()){output.write(ServerRuntime.JSON.writeValueAsBytes(body));}
        int actualStatus=connection.getResponseCode();if(actualStatus!=expectedStatus){java.io.InputStream error=connection.getErrorStream();String detail=error==null?"":new String(error.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);assertEquals(expectedStatus,actualStatus,detail);}try{return ServerRuntime.JSON.readTree(connection.getInputStream());}finally{connection.disconnect();}
    }
    private static JsonNode waitForTerminalJob(int port,String id)throws Exception {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);JsonNode job=getJson(port,"/att/api/v1/jobs/"+id,null);
        while(!List.of("PASS","FAIL","ERROR","INVALID","CANCELLED").contains(job.path("status").asText())&&System.nanoTime()<deadline) {
            Thread.sleep(20);job=getJson(port,"/att/api/v1/jobs/"+id,null);
        }
        assertTrue(List.of("PASS","FAIL","ERROR","INVALID","CANCELLED").contains(job.path("status").asText()),"Job did not reach a terminal state: "+id);
        return job;
    }
    private static JsonNode postErrorJson(int port,String uri,String authorization,JsonNode body,int expectedStatus)throws Exception {
        HttpURLConnection connection=(HttpURLConnection)new URL("http://127.0.0.1:"+port+uri).openConnection();connection.setConnectTimeout(5000);connection.setReadTimeout(30000);
        connection.setRequestMethod("POST");connection.setDoOutput(true);if(authorization!=null)connection.setRequestProperty("Authorization",authorization);connection.setRequestProperty("Content-Type","application/json");
        try(var output=connection.getOutputStream()){output.write(ServerRuntime.JSON.writeValueAsBytes(body));}
        assertEquals(expectedStatus,connection.getResponseCode());try{return ServerRuntime.JSON.readTree(connection.getErrorStream());}finally{connection.disconnect();}
    }
    private static int postStatus(int port,String authorization,String uri,Map<String,Object> body)throws Exception {
        HttpURLConnection connection=(HttpURLConnection)new URL("http://127.0.0.1:"+port+uri).openConnection();connection.setConnectTimeout(5000);connection.setReadTimeout(30000);
        connection.setRequestMethod("POST");connection.setDoOutput(true);if(authorization!=null)connection.setRequestProperty("Authorization",authorization);connection.setRequestProperty("Content-Type","application/json");
        try(var output=connection.getOutputStream()){output.write(ServerRuntime.JSON.writeValueAsBytes(body));}
        try{return connection.getResponseCode();}finally{connection.disconnect();}
    }
    private static int auditCount(Path dataDir,String principal)throws Exception {
        Class.forName("org.h2.Driver");
        String url="jdbc:h2:file:"+dataDir.resolve("db/att-server").toAbsolutePath().toString().replace('\\','/');
        try(var connection=java.sql.DriverManager.getConnection(url,"sa","");var query=connection.prepareStatement("SELECT COUNT(*) FROM audit WHERE principal=?")) {
            query.setString(1,principal);try(var rows=query.executeQuery()){rows.next();return rows.getInt(1);}
        }
    }
    private void assertRemoteNoAuthCommands(int port)throws Exception {
        Path home=Files.createDirectories(temp.resolve("remote-home/.att"));
        Files.writeString(home.resolve("servers.yaml"),"default: anonymous\nservers:\n  anonymous:\n    url: http://127.0.0.1:"+port+"/att\n    auth:\n      type: basic\n      username: configured-user\n      passwordEnv: ATT_TEST_PASSWORD\n");
        String previousHome=System.getProperty("user.home");java.io.PrintStream previousOut=System.out;
        java.io.ByteArrayOutputStream output=new java.io.ByteArrayOutputStream();
        System.setProperty("user.home",temp.resolve("remote-home").toString());
        try {
            System.setOut(new java.io.PrintStream(output,true,java.nio.charset.StandardCharsets.UTF_8));
            for(String[] command:List.of(
                    new String[]{"--server","anonymous","--no-auth","ping"},
                    new String[]{"--server","anonymous","--no-auth","packages"},
                    new String[]{"--server","anonymous","--no-auth","run","p","--all","--principal","Remote Run","--detach"},
                    new String[]{"--server","anonymous","--no-auth","validate","debug","--package","--principal","Remote Validate","--detach"},
                    new String[]{"--server","anonymous","--no-auth","debug","debug","template","FORM","--principal","Remote Debug","--detach"},
                    new String[]{"--server","anonymous","--no-auth","load","debug","load/path-based.yaml","--users","1","--duration","1s","--principal","Remote Load","--detach"})) {
                assertEquals(0,att.remote.RemoteCommand.run(command),"ATT Remote --no-auth command should succeed: "+String.join(" ",command));
                if(command.length>4) {
                    JsonNode jobs=getJson(port,"/att/api/v1/jobs",null).path("items");
                    waitForTerminalJob(port,jobs.get(0).path("jobId").asText());
                    int principalOption=java.util.Arrays.asList(command).indexOf("--principal");
                    if(principalOption>=0) {
                        String expected=command[principalOption+1]+"(anonym)";
                        JsonNode named=getJson(port,"/att/api/v1/jobs?principal="+java.net.URLEncoder.encode(expected,java.nio.charset.StandardCharsets.UTF_8).replace("+","%20"),null).path("items");
                        assertEquals(1,named.size(),"Remote --principal must be sent raw and formatted once by the Server");
                        assertEquals(expected,named.get(0).path("principal").asText());
                    }
                }
            }
            assertEquals(0,att.remote.RemoteCommand.run(new String[]{"--server","anonymous","--no-auth","jobs","--principal","Remote Run(anonym)"}),"Remote job search should filter the existing principal field");
        } finally {
            System.setOut(previousOut);
            if(previousHome==null)System.clearProperty("user.home");else System.setProperty("user.home",previousHome);
        }
        assertFalse(output.toString(java.nio.charset.StandardCharsets.UTF_8).contains("rejected authentication"));
        assertTrue(output.toString(java.nio.charset.StandardCharsets.UTF_8).contains("Remote Run(anonym)"),"Remote job output displays the Server-formatted principal");
    }
    private static void restore(String old){if(old==null)System.clearProperty("att.server.config");else System.setProperty("att.server.config",old);}
    private static void assertAuthorizedLiveLoadProjection(Tomcat tomcat,HttpClient client,int port,String userCookie,String adminCookie,String colleagueBasic)throws Exception {
        Context context=(Context)tomcat.getHost().findChild("/att");Object runtime=context.getServletContext().getAttribute(ServerBootstrap.RUNTIME);ClassLoader loader=runtime.getClass().getClassLoader();
        Object config=field(runtime,"config");Path dataDir=(Path)field(config,"dataDir");int maxEvents=(Integer)field(config,"maxEventsPerJob");
        String id="J"+java.util.UUID.randomUUID().toString().replace("-","").substring(0,16).toUpperCase();Path directory=Files.createDirectories(dataDir.resolve("jobs").resolve(id));
        Class<?> journalType=Class.forName("att.server.JobEvents",true,loader);var journalConstructor=journalType.getDeclaredConstructor(Path.class,int.class);journalConstructor.setAccessible(true);Object journal=journalConstructor.newInstance(directory.resolve("events.jsonl"),maxEvents);
        Class<?> requestType=Class.forName("att.server.api.WorkerRequest",true,loader);Object request=requestType.getConstructor().newInstance();
        Class<?> jobType=Class.forName("att.server.Job",true,loader);var constructor=jobType.getDeclaredConstructor(String.class,String.class,String.class,String.class,requestType,journalType);constructor.setAccessible(true);Object job=constructor.newInstance(id,"load","p","viewer",request,journal);
        Object store=field(runtime,"store");var insert=store.getClass().getDeclaredMethod("insert",jobType,String.class);insert.setAccessible(true);insert.invoke(store,job,"{}");
        @SuppressWarnings("unchecked") Map<String,Object> jobs=(Map<String,Object>)field(runtime,"jobs");jobs.put(id,job);
        Map<String,Object> intervalCounts=new java.util.LinkedHashMap<>();for(String key:List.of("scheduled","started","completed","success","failure","runtimeError","otherOutcome","dropped","measuredScheduled","measuredStarted","measuredCompleted","measuredSuccess","measuredFailure","measuredRuntimeError","measuredOtherOutcome","measuredDropped"))intervalCounts.put(key,1L);
        Map<String,Object> interval=Map.of("schemaVersion","att-load-checkpoint-interval/v1","state","VERIFIED","startSequence",1L,"endSequence",2L,"startAt","2026-10-27T00:00:00Z","endAt","2026-10-27T00:05:00Z","durationMs",300000L,"counts",intervalCounts,"path","/private/worker/secret");
        Map<String,Object> sample=new java.util.LinkedHashMap<>(Map.of("schemaVersion","att-load-live-progress/v1","capturedAt","2026-10-27T00:05:00Z","elapsedMs",300000L,"phase","STEADY","counts",Map.of("completed",7L,"passed",6L),"checkpointInterval",interval,"password","secret-value"));
        sample.put("measuredCounts",Map.of("completed",7L,"passed",6L));sample.put("rates",Map.of("completedTps",0.02));sample.put("latency",Map.of("sampleCount",0L));
        var event=runtime.getClass().getDeclaredMethod("handleWorkerEvent",jobType,String.class);event.setAccessible(true);event.invoke(runtime,job,ServerRuntime.JSON.writeValueAsString(Map.of("type","PROGRESS","loadProgress",sample)));
        String route="/att/api/v1/jobs/"+id;HttpResponse<String> authorized=sendWithCookie(client,port,"GET",route,userCookie,null,null,null);
        assertEquals(200,authorized.statusCode(),authorized.body());JsonNode payload=ServerRuntime.JSON.readTree(authorized.body());
        assertEquals(7,payload.path("loadProgress").path("counts").path("completed").asInt());assertEquals(2,payload.path("loadCheckpointHistory").get(0).path("endSequence").asInt());
        assertFalse(authorized.body().contains("secret-value"));assertFalse(authorized.body().contains("/private/worker"));
        assertEquals(200,sendBasicViaTrustedProxy(client,port,"GET",route,"https://att.example.test",null,colleagueBasic,null).statusCode(),"Active users can read shared Job telemetry");
        for(String path:List.of(route,route+"/events")) {
            assertEquals(403,sendWithCookie(client,port,"GET",path,adminCookie,null,null,null).statusCode(),"ADMIN-only access is denied: "+path);
            assertEquals(401,send(client,port,"GET",path,null,null,null).statusCode(),"Anonymous access is denied: "+path);
        }
        HttpURLConnection stream=(HttpURLConnection)new URL("http://127.0.0.1:"+port+route+"/events").openConnection();stream.setConnectTimeout(3000);stream.setReadTimeout(5000);stream.setRequestProperty("Cookie",userCookie);
        try {assertEquals(200,stream.getResponseCode());try(var reader=new java.io.BufferedReader(new java.io.InputStreamReader(stream.getInputStream(),java.nio.charset.StandardCharsets.UTF_8))) {
            String line;boolean found=false;while((line=reader.readLine())!=null){if(line.startsWith("data: ")&&line.contains("loadProgress")){assertTrue(line.contains("checkpointInterval"));assertFalse(line.contains("secret-value"));assertFalse(line.contains("/private/worker"));found=true;break;}}assertTrue(found,"Authorized SSE replays the sanitized live snapshot");
        }} finally {stream.disconnect();jobs.remove(id);}
    }
    private static int postBody(int port,String authorization,String contentType,String origin,String body)throws Exception {
        try(java.net.Socket socket=new java.net.Socket("127.0.0.1",port)) {socket.setSoTimeout(3000);java.io.OutputStream out=socket.getOutputStream();StringBuilder request=new StringBuilder("POST /att/api/v1/jobs/run HTTP/1.1\r\nHost: 127.0.0.1:").append(port).append("\r\nConnection: close\r\nAuthorization: ").append(authorization).append("\r\nContent-Type: ").append(contentType).append("\r\nContent-Length: ").append(body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length).append("\r\n");if(origin!=null)request.append("Origin: ").append(origin).append("\r\n");request.append("\r\n").append(body);out.write(request.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));out.flush();String status=new java.io.BufferedReader(new java.io.InputStreamReader(socket.getInputStream(),java.nio.charset.StandardCharsets.UTF_8)).readLine();return Integer.parseInt(status.split(" ")[1]);}
    }
    private static void assertFiveSseObserversReceiveLiveEvents(Tomcat tomcat,int port,String authorization)throws Exception {
        Context context=(Context)tomcat.getHost().findChild("/att");Object runtime=context.getServletContext().getAttribute(ServerBootstrap.RUNTIME);ClassLoader appLoader=runtime.getClass().getClassLoader();
        Object config=field(runtime,"config");Path dataDir=(Path)field(config,"dataDir");int maxEvents=(Integer)field(config,"maxEventsPerJob");
        String id="J"+java.util.UUID.randomUUID().toString().replace("-","").substring(0,16).toUpperCase();Path directory=Files.createDirectories(dataDir.resolve("jobs").resolve(id));
        Class<?> journalType=Class.forName("att.server.JobEvents",true,appLoader);var journalConstructor=journalType.getDeclaredConstructor(Path.class,int.class);journalConstructor.setAccessible(true);Object journal=journalConstructor.newInstance(directory.resolve("events.jsonl"),maxEvents);
        Class<?> requestType=Class.forName("att.server.api.WorkerRequest",true,appLoader);Object workerRequest=requestType.getConstructor().newInstance();
        Class<?> jobType=Class.forName("att.server.Job",true,appLoader);var jobConstructor=jobType.getDeclaredConstructor(String.class,String.class,String.class,String.class,requestType,journalType);jobConstructor.setAccessible(true);Object job=jobConstructor.newInstance(id,"run","p","observer-test",workerRequest,journal);
        Object store=field(runtime,"store");var insert=store.getClass().getDeclaredMethod("insert",jobType,String.class);insert.setAccessible(true);insert.invoke(store,job,"{}");
        @SuppressWarnings("unchecked") Map<String,Object> jobs=(Map<String,Object>)field(runtime,"jobs");jobs.put(id,job);
        var append=journalType.getDeclaredMethod("append",String.class,Map.class);append.setAccessible(true);append.invoke(journal,"status",Map.of("jobId",id,"status","RUNNING"));
        List<HttpURLConnection> connections=new ArrayList<>();
        List<Future<Boolean>> eventReaders=new ArrayList<>();
        var liveEvents=new java.util.concurrent.CountDownLatch(5);
        var readerPool=Executors.newFixedThreadPool(5);
        try {
            for(int i=0;i<5;i++) {
                HttpURLConnection connection=(HttpURLConnection)new java.net.URL("http://127.0.0.1:"+port+"/att/api/v1/jobs/"+id+"/events").openConnection();
                connection.setConnectTimeout(3000);connection.setReadTimeout(30000);connection.setRequestProperty("Authorization",authorization);
                connections.add(connection);
                assertEquals(200,connection.getResponseCode());
                eventReaders.add(readerPool.submit(()->{
                    try(var reader=new java.io.BufferedReader(new java.io.InputStreamReader(connection.getInputStream(),java.nio.charset.StandardCharsets.UTF_8))) {
                        String line;while((line=reader.readLine())!=null) {
                            if(line.contains("live observer event")){liveEvents.countDown();return true;}
                        }
                        return false;
                    }
                }));
                // HTTP 200 can arrive before the asynchronous stream task subscribes.
                // Start draining immediately so each established stream remains active while the next connects.
                awaitSseListeners(journal,connections.size());
            }
            append.invoke(journal,"progress",Map.of("message","live observer event"));
            assertTrue(liveEvents.await(10,TimeUnit.SECONDS),"Each concurrent observer should receive the live event");
            for(Future<Boolean> eventReader:eventReaders)assertTrue(eventReader.get(),"Each concurrent observer should receive the live event");
        } finally {
            readerPool.shutdownNow();
            var finish=runtime.getClass().getDeclaredMethod("finish",jobType,String.class,int.class);finish.setAccessible(true);finish.invoke(runtime,job,"PASS",0);for(HttpURLConnection c:connections)c.disconnect();
        }
    }
    private static void awaitSseListeners(Object journal,int expected)throws Exception {
        var listeners=journal.getClass().getDeclaredField("listeners");listeners.setAccessible(true);
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
        int count=0;
        do {
            count=((java.util.Collection<?>)listeners.get(journal)).size();
            if(count==expected)return;
            Thread.sleep(10);
        } while(System.nanoTime()<deadline);
        assertEquals(expected,count,"All concurrent SSE streams should subscribe before the live event is appended");
    }
    private static Object field(Object target,String name)throws Exception {var field=target.getClass().getDeclaredField(name);field.setAccessible(true);return field.get(target);}
    private static void copySchemas(Path packageRoot)throws Exception {
        Path source=Path.of("schemas").toRealPath(),destination=packageRoot.resolve("schemas");
        try(var paths=Files.walk(source)) {for(Path path:(Iterable<Path>)paths::iterator){Path target=destination.resolve(source.relativize(path));if(Files.isDirectory(path))Files.createDirectories(target);else{Files.createDirectories(target.getParent());Files.copy(path,target);}}}
    }
    private static void addModuleJar(Path lib,String name,Path classes)throws Exception {
        Path target=lib.resolve(name+".jar");try(OutputStream file=Files.newOutputStream(target);JarOutputStream jar=new JarOutputStream(file);var paths=Files.walk(classes)) {
            paths.filter(Files::isRegularFile).forEach(path->{try{jar.putNextEntry(new JarEntry(classes.relativize(path).toString().replace('\\','/')));Files.copy(path,jar);jar.closeEntry();}catch(Exception error){throw new IllegalStateException(error);}});
        }
    }
    private static String yaml(Path path){return "'"+path.toAbsolutePath().toString().replace("'","''")+"'";}

}
