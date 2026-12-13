package att.worker;

import att.exec.SourceSnapshotIsolation;
import att.exec.ManagedSourceDigest;
import att.resource.PackageResourceInspector;
import att.server.api.WorkerRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** Pins the managed Worker request's required protocol and Server-mounted isolation boundary. */
class WorkerManagedSourceHandoffGapTest {
    @TempDir Path temp;
    private WorkerRequest prepareWorkbook(Path tree) throws Exception {
        Path pkg=Files.createDirectory(tree.resolve("package"));
        Path config=Files.createDirectory(tree.resolve("config"));
        Files.write(config.resolve("config.yaml"),("schemaVersion: att-config/v2.12\nenvironment: SIT\n"
                +"environments: {SIT: {}}\ntemplates: {root: templates}\ntestcase: {root: testcase}\n")
                .getBytes(StandardCharsets.UTF_8));
        Files.write(Files.createDirectories(pkg.resolve("templates/SIMPLE")).resolve("template.yaml"),
                ("schemaVersion: att-template/v3.6\nname: SIMPLE\ndescription: Managed RUN fixture\n"
                +"actions:\n  show: {type: log, message: once}\n").getBytes(StandardCharsets.UTF_8));
        Path cases=Files.createDirectory(pkg.resolve("testcase"));
        Files.write(cases.resolve("cases.yaml"),("schemaVersion: att-sidecar/v2.2\nid: cases\nexcel:\n"
                +"  sheet: default=Cases\n  caseId: ID\n  tags: Tags\nstages:\n  - key: main\n"
                +"    template: Template\n    required: true\n").getBytes(StandardCharsets.UTF_8));
        Path workbook=cases.resolve("cases.xlsx");
        try(org.apache.poi.xssf.usermodel.XSSFWorkbook book=new org.apache.poi.xssf.usermodel.XSSFWorkbook();
            java.io.OutputStream out=Files.newOutputStream(workbook)) {
            org.apache.poi.ss.usermodel.Sheet sheet=book.createSheet("Cases");
            String[][] rows={{"ID","Tags","Template"},{"C1","smoke","name: SIMPLE"}};
            for(int i=0;i<rows.length;i++) {
                org.apache.poi.ss.usermodel.Row row=sheet.createRow(i);
                for(int j=0;j<rows[i].length;j++)row.createCell(j).setCellValue(rows[i][j]);
            }
            book.write(out);
        }
        new att.api.DefaultAttService().snapshot(new att.api.SnapshotRequest(pkg,config.resolve("config.yaml"),
                "SIT",Collections.singletonList(workbook),null,Collections.<String>emptySet(),false));
        byte[] plans=att.template.FileExpressionResolver.FileExpressionSnapshot.empty(pkg).encodeApprovedReferences();
        Files.write(tree.resolve("file-plans.bin"),plans);
        WorkerRequest request=new WorkerRequest();
        request.command="run";
        request.protocolVersion=WorkerRequest.MANAGED_SOURCE_PROTOCOL;
        request.registeredPackageId="fixture";
        request.jobId="J0123456789ABCDEF";
        request.runId="managed-case";
        request.environment="SIT";
        request.caseIds=Collections.singletonList("cases.default.C1");
        request.packageRoot=SourceSnapshotIsolation.MANAGED_SOURCE_MOUNT+"/package";
        request.config=SourceSnapshotIsolation.MANAGED_SOURCE_MOUNT+"/config/config.yaml";
        request.outputDirectory=SourceSnapshotIsolation.MANAGED_OUTPUT_MOUNT;
        request.managedSourceHandle="M0123456789abcdef0123456789abcdef";
        request.managedSourceDigest=sourceDigest("fixture",pkg,config,"config.yaml");
        request.setExpectedExecutionRevisionDigest(request.managedSourceDigest);
        request.expectedSchemaRegistryDigest=att.validation.SchemaFiles.registryDigest();
        request.managedFilePlansSha256=hex(MessageDigest.getInstance("SHA-256").digest(plans));
        return request;
    }

    @Test void workbookFixtureHasVerifiedSourceAndReadablePlans() throws Exception {
        Path tree=Files.createDirectory(temp.resolve("fixture"));
        WorkerRequest request=prepareWorkbook(tree);
        ManagedSourceDigest.verify("fixture",tree.resolve("package"),tree.resolve("config"),
                tree.resolve("config/config.yaml"),request.managedSourceDigest);
        assertEquals(0,att.template.FileExpressionResolver.FileExpressionSnapshot.open(
                tree.resolve("package"),Files.readAllBytes(tree.resolve("file-plans.bin"))).size());
    }

    @Test void packagedManagedWorkerRunsSelectedWorkbookAndExits() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue("1".equals(System.getenv("ATT_TEST_MANAGED_MOUNT")));
        Path data=Files.createDirectory(temp.resolve("data"));
        Path tree=Files.createDirectories(data.resolve("sources/one"));
        Path output=Files.createDirectories(data.resolve("jobs/one/output"));
        Path live=Files.createDirectory(temp.resolve("live"));
        Path global=Files.createDirectory(temp.resolve("global"));
        Path home=Files.createDirectory(temp.resolve("home"));
        Files.write(Files.createDirectories(live.resolve("templates/UNRELATED")).resolve("template.yaml"),
                "name: UNRELATED\n".getBytes(StandardCharsets.UTF_8));
        WorkerRequest request=prepareWorkbook(tree);
        Path pkg=tree.resolve("package"),config=tree.resolve("config");

        // CI packages the reactor before verify. Use the packaged Worker, excluding test/classes directories.
        Path jar=java.nio.file.Paths.get("att-worker/target/att-worker-"+att.Version.PRODUCT+".jar").toRealPath();
        List<String> jars=new ArrayList<String>();
        jars.add(jar.toString());
        for(String module:java.util.Arrays.asList("att-engine","att-server-api","att-security")) {
            Path moduleJar=java.nio.file.Paths.get(module,"target",module+"-"+att.Version.PRODUCT+".jar");
            jars.add(moduleJar.toRealPath().toString());
        }
        String cp=System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"));
        for(String entry:cp.split(java.io.File.pathSeparator)) {
            Path path=java.nio.file.Paths.get(entry);
            if(entry.endsWith(".jar")&&Files.isRegularFile(path))jars.add(path.toRealPath().toString());
        }
        List<String> worker=java.util.Arrays.asList(java.nio.file.Paths.get(System.getProperty("java.home"),"bin","java").toString(),
                "-cp",String.join(java.io.File.pathSeparator,jars),WorkerMain.class.getName());
        Path stdout=temp.resolve("events"),stderr=temp.resolve("errors");
        Process process=new ProcessBuilder(att.exec.ManagedWorkerFixture.command(worker,tree,output,data,live,global,home))
                .redirectOutput(stdout.toFile()).redirectError(stderr.toFile()).start();
        ObjectMapper mapper=new ObjectMapper();
        try {
            try(java.io.OutputStream input=process.getOutputStream()){mapper.writeValue(input,request);}
            assertTrue(process.waitFor(60,java.util.concurrent.TimeUnit.SECONDS),"Worker timeout");
            assertEquals(0,process.exitValue(),()->readLog(stderr)+readLog(stdout));
            int results=0;
            for(String line:Files.readAllLines(stdout,StandardCharsets.UTF_8)) {
                com.fasterxml.jackson.databind.JsonNode event=mapper.readTree(line);
                if(!"RESULT".equals(event.path("type").asText()))continue;
                results++;
                assertEquals(request.jobId,event.path("jobId").asText());
                assertEquals("PASS",event.path("status").asText());
                assertEquals(request.runId,event.at("/result/executionId").asText());
            }
            assertEquals(1,results);
            assertTrue(Files.size(output.resolve("latest-run.yaml"))>0);
            ManagedSourceDigest.verify("fixture",pkg,config,config.resolve("config.yaml"),request.managedSourceDigest);
            assertTrue(Files.isRegularFile(live.resolve("templates/UNRELATED/template.yaml")));
        } finally {
            if(process.isAlive())process.destroyForcibly();
            assertTrue(process.waitFor(10,java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    private static String readLog(Path file) {
        try {return new String(Files.readAllBytes(file),StandardCharsets.UTF_8);}
        catch(IOException unavailable){return unavailable.toString();}
    }


    @Test void managedExecutionRevisionUsesTheApprovedClosureWhenFullPackageHasUnrelatedResources() throws Exception {
        String packageId="fixture";
        Path fullPackage=Files.createDirectories(temp.resolve("full-package"));
        Path fullConfig=Files.createDirectories(temp.resolve("full-runtime/config")).resolve("config.yaml");
        String configText="schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments: {SIT: {}}\n"
                +"templates: {root: templates}\ntestcase: {root: testcase}\n";
        Files.write(fullConfig,configText.getBytes(StandardCharsets.UTF_8));
        Path selectedTemplate=Files.createDirectories(fullPackage.resolve("templates/SIMPLE")).resolve("template.yaml");
        Files.write(selectedTemplate,("schemaVersion: att-template/v3.6\nname: SIMPLE\n"
                +"description: selected\nactions: {show: {type: log, message: selected}}\n").getBytes(StandardCharsets.UTF_8));
        Files.createDirectories(fullPackage.resolve("templates/UNRELATED"));
        Files.write(fullPackage.resolve("templates/UNRELATED/template.yaml"),("schemaVersion: att-template/v3.6\n"
                +"name: UNRELATED\ndescription: not selected\nactions: {show: {type: log, message: extra}}\n")
                .getBytes(StandardCharsets.UTF_8));
        Files.createDirectories(fullPackage.resolve("testcase"));
        Files.write(fullPackage.resolve("testcase/cases.yaml"),"selected workbook sidecar\n".getBytes(StandardCharsets.UTF_8));

        String fullIndexRevision;
        try(PackageResourceInspector inspector=new PackageResourceInspector(fullPackage,fullConfig,"SIT",
                Collections.<String>emptyList(),65536,262144,true)) {
            fullIndexRevision=inspector.executionRevisionDigest();
        }

        Path managed=temp.resolve("mounted-tree");
        Path managedPackage=Files.createDirectories(managed.resolve("package/templates/SIMPLE")).getParent().getParent();
        Path managedConfigRoot=Files.createDirectories(managed.resolve("config"));
        Files.createDirectories(managedPackage.resolve("testcase"));
        Files.copy(selectedTemplate,managedPackage.resolve("templates/SIMPLE/template.yaml"));
        Files.copy(fullPackage.resolve("testcase/cases.yaml"),managedPackage.resolve("testcase/cases.yaml"));
        Path mountedConfig=managedConfigRoot.resolve("config.yaml");
        Files.copy(fullConfig,mountedConfig);
        String approvedSourceDigest=sourceDigest(packageId,managedPackage,managedConfigRoot,"config.yaml");
        ManagedSourceDigest.verify(packageId,managedPackage,managedConfigRoot,mountedConfig,approvedSourceDigest);

        try(PackageResourceInspector inspector=new PackageResourceInspector(managedPackage,mountedConfig,"SIT",
                Collections.<String>emptyList(),65536,262144,true)) {
            assertThrows(PackageResourceInspector.StaleResourceCursorException.class,
                    ()->inspector.verifyRevision(fullIndexRevision),
                    "The legacy index revision includes an unrelated resource omitted from the accepted closure");
        }
        assertNotEquals(fullIndexRevision,approvedSourceDigest);
        try(WorkerSourceSnapshot snapshot=new WorkerSourceSnapshot(managed,managedPackage,managedConfigRoot,mountedConfig,
                packageId,new ObjectMapper().createObjectNode().put("packageId",packageId),"tree-fingerprint",
                ()->{},true,approvedSourceDigest,repeatedHex('a'))) {
            assertTrue(snapshot.verifyExecutionRevision(approvedSourceDigest));
            assertThrows(IOException.class,()->snapshot.verifyExecutionRevision(fullIndexRevision));
            assertThrows(IOException.class,()->snapshot.verifyExecutionRevision(repeatedHex('f')));
        }
    }

    @Test void sourceTreeEnvelopeWithoutArchiveIsRejectedBeforeAnyFallback() {
        WorkerRequest request = new WorkerRequest();
        request.protocolVersion = WorkerRequest.SOURCE_SNAPSHOT_PROTOCOL;
        request.jobId = "J0123456789ABCDEF";
        request.packageRoot = "/mutable/live-package";
        request.sourceSnapshotDirectory = "/unresolved-managed-source";
        request.sourceSnapshotArchiveSha256 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        request.sourceSnapshotConfigPath = "config/config.yaml";

        IOException failure = assertThrows(IOException.class, () -> WorkerSourceSnapshot.stage(request));

        assertEquals("The accepted source snapshot request is incomplete", failure.getMessage());
    }

    @Test void serverStagedManagedTreeCannotBeTreatedAsAnOwnedWorkerSnapshot() throws Exception {
        Path staged=Files.createDirectories(temp.resolve(".att-live-source-candidate"));
        Path packageRoot=Files.createDirectories(staged.resolve("package/templates"));
        Path configRoot=Files.createDirectories(staged.resolve("config"));
        Path config=configRoot.resolve("config.yaml");
        Files.write(packageRoot.resolve("use.yaml"),"name: approved\n".getBytes(StandardCharsets.UTF_8));
        Files.write(config,"schemaVersion: att-runtime/v1\nenvironment: SIT\n".getBytes(StandardCharsets.UTF_8));
        Path resolvedPackageRoot=staged.resolve("package");

        WorkerRequest request=new WorkerRequest();
        request.protocolVersion=WorkerRequest.SOURCE_SNAPSHOT_PROTOCOL;
        request.jobId="J0123456789ABCDEF";
        request.registeredPackageId="R0123456789ABCDEF0123456789ABCDEF";
        request.packageRoot=resolvedPackageRoot.toString();
        request.config=config.toString();
        request.expectedExecutionRevisionDigest=repeatedHex('a');
        request.sourceSnapshotDirectory=staged.toString();
        // A managed-tree digest is not the archive digest required by the current v2 envelope.
        request.sourceSnapshotArchiveSha256=repeatedHex('b');
        request.sourceSnapshotConfigPath="config/config.yaml";

        IOException failure=assertThrows(IOException.class,()->WorkerSourceSnapshot.stage(request));

        assertEquals("The accepted source snapshot request is incomplete",failure.getMessage());
        assertEquals(resolvedPackageRoot.toString(),request.packageRoot,
                "A rejected managed handoff must not fall back to the supplied Package path");
        assertEquals(config.toString(),request.config,
                "A rejected managed handoff must not fall back to the supplied Config path");
        assertTrue(Files.isRegularFile(packageRoot.resolve("use.yaml")));
        assertTrue(Files.isRegularFile(config));
    }

    @Test void completeArchiveEnvelopeRequiresTheDeclaredWorkerIsolationBoundaryBeforePathReads() {
        String prior = System.getProperty(SourceSnapshotIsolation.WORKER_PROPERTY);
        System.clearProperty(SourceSnapshotIsolation.WORKER_PROPERTY);
        try {
            WorkerRequest request = new WorkerRequest();
            request.protocolVersion = WorkerRequest.SOURCE_SNAPSHOT_PROTOCOL;
            request.jobId = "J0123456789ABCDEF";
            request.packageRoot = "/mutable/live-package";
            request.registeredPackageId = "R0123456789ABCDEF0123456789ABCDEF";
            request.sourceSnapshotArchivePath = "/not-opened/snapshot.zip";
            request.sourceSnapshotArchiveSha256 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
            request.sourceSnapshotDirectory = "/not-opened/snapshot-tree";
            request.sourceSnapshotConfigPath = "config/config.yaml";

            IOException failure = assertThrows(IOException.class, () -> WorkerSourceSnapshot.stage(request));

            assertEquals("Accepted source execution requires an OS-enforced Worker sandbox", failure.getMessage());
        } finally {
            if (prior == null) System.clearProperty(SourceSnapshotIsolation.WORKER_PROPERTY);
            else System.setProperty(SourceSnapshotIsolation.WORKER_PROPERTY, prior);
        }
    }

    @Test void managedEnvelopeRequiresTheDeclaredServerIsolationBoundaryBeforePathReads() {
        String priorWorker=System.getProperty(SourceSnapshotIsolation.WORKER_PROPERTY);
        String priorManaged=System.getProperty(SourceSnapshotIsolation.MANAGED_WORKER_PROPERTY);
        String priorRoot=System.getProperty(SourceSnapshotIsolation.MANAGED_SOURCE_ROOT_PROPERTY);
        System.clearProperty(SourceSnapshotIsolation.WORKER_PROPERTY);
        System.clearProperty(SourceSnapshotIsolation.MANAGED_WORKER_PROPERTY);
        System.clearProperty(SourceSnapshotIsolation.MANAGED_SOURCE_ROOT_PROPERTY);
        try {
            WorkerRequest request=new WorkerRequest();
            request.protocolVersion=WorkerRequest.MANAGED_SOURCE_PROTOCOL;
            request.jobId="J0123456789ABCDEF";
            request.packageRoot="/mutable/live-package";
            request.registeredPackageId="R0123456789ABCDEF0123456789ABCDEF";
            request.config="/mutable/live-config/config.yaml";
            request.managedSourceHandle="M0123456789abcdef0123456789abcdef";
            request.managedSourceDigest=repeatedHex('a');
            request.managedFilePlansSha256=repeatedHex('b');
            IOException missing=assertThrows(IOException.class,()->WorkerSourceSnapshot.stage(request));
            assertEquals("Managed source execution requires an approved execution revision",missing.getMessage());
            request.expectedExecutionRevisionDigest=repeatedHex('c');

            IOException failure=assertThrows(IOException.class,()->WorkerSourceSnapshot.stage(request));

            assertEquals("Managed source execution requires a Server-mounted OS isolation boundary",failure.getMessage());
            assertEquals("/mutable/live-package",request.packageRoot,
                    "Rejected managed requests must not replace or fall back to a mutable root");
            assertEquals("/mutable/live-config/config.yaml",request.config);
        } finally {
            restoreProperty(SourceSnapshotIsolation.WORKER_PROPERTY,priorWorker);
            restoreProperty(SourceSnapshotIsolation.MANAGED_WORKER_PROPERTY,priorManaged);
            restoreProperty(SourceSnapshotIsolation.MANAGED_SOURCE_ROOT_PROPERTY,priorRoot);
        }
    }

    @Test void managedSourcesEnforcePerFileAndCombinedLimitsBeforeHashing() throws Exception {
        Path pkg=Files.createDirectory(temp.resolve("package"));
        Path config=Files.createDirectory(temp.resolve("config"));
        long limit=64L*1024*1024;
        try(java.io.RandomAccessFile file=new java.io.RandomAccessFile(config.resolve("config.yaml").toFile(),"rw")) {
            file.setLength(limit+1);
            assertThrows(IOException.class,()->att.exec.ManagedSourceDigest.checkLimits(pkg,config));
            file.setLength(limit);
        }
        for(int i=0;i<7;i++)try(java.io.RandomAccessFile file=new java.io.RandomAccessFile(pkg.resolve("input"+i).toFile(),"rw")) {
            file.setLength(limit);
        }
        att.exec.ManagedSourceDigest.checkLimits(pkg,config);
        Files.write(pkg.resolve("extra"),new byte[]{1});
        assertThrows(IOException.class,()->att.exec.ManagedSourceDigest.checkLimits(pkg,config));
    }

    private static String repeatedHex(char value) {
        char[] characters = new char[64];
        java.util.Arrays.fill(characters, value);
        return new String(characters);
    }

    private static String sourceDigest(String packageId,Path packageRoot,Path configRoot,String configPath) throws Exception {
        MessageDigest digest=MessageDigest.getInstance("SHA-256");
        ManagedSourceDigest.header(digest,packageId,configPath);
        updateSourceNamespace(digest,"package",packageRoot);
        updateSourceNamespace(digest,"config",configRoot);
        return hex(digest.digest());
    }

    private static String hex(byte[] bytes) {
        StringBuilder hex=new StringBuilder();
        for(byte value:bytes)hex.append(String.format(java.util.Locale.ROOT,"%02x",value&255));
        return hex.toString();
    }

    private static void updateSourceNamespace(MessageDigest digest,String namespace,Path root) throws Exception {
        List<Path> files=new ArrayList<Path>();
        try(Stream<Path> paths=Files.walk(root)) { paths.filter(Files::isRegularFile).forEach(files::add); }
        files.sort(Comparator.comparing(path->root.relativize(path).toString()));
        byte[] buffer=new byte[8192];
        for(Path file:files) {
            String logical=root.relativize(file).toString().replace(java.io.File.separatorChar,'/');
            long size=Files.size(file);
            ManagedSourceDigest.entry(digest,namespace,logical,size,ManagedSourceDigest.posixMode(file));
            try(java.io.InputStream input=Files.newInputStream(file)) {
                for(int count;(count=input.read(buffer))!=-1;)digest.update(buffer,0,count);
            }
            digest.update((byte)0xff);
        }
    }

    private static void restoreProperty(String name,String value) {
        if(value==null)System.clearProperty(name);else System.setProperty(name,value);
    }
}
