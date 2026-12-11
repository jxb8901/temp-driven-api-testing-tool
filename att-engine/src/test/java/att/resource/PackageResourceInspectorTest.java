package att.resource;

import att.config.FrameworkConfigLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class PackageResourceInspectorTest {
    @TempDir Path temp;

    @org.junit.jupiter.api.BeforeEach void enableServerPathPresentation() { att.core.PathPresentation.configure(true, true); }
    @org.junit.jupiter.api.AfterEach void restoreDefaultPathPresentation() { att.core.PathPresentation.configure(false, false); }

    private PackageResourceInspector inspector() throws Exception {
        Path home=Paths.get("").toRealPath();
        return inspector(home.resolve("packages/default"));
    }

    private PackageResourceInspector inspector(Path root) throws Exception {
        Path home=Paths.get("").toRealPath();
        Path config=home.resolve("config/config.yaml");
        assertTrue(Files.isRegularFile(config),"Tests run from the repository root");
        return new PackageResourceInspector(root,config,"SIT",Collections.<String>emptyList(),65536,262144);
    }

    @Test void dependencyInventoryBuildsOneFreshIndexPerVisit() throws Exception {
        Path root = packageWithTemplate("dependency-inventory", "PURE", "description: Source inventory fixture");
        try (PackageResourceInspector inspector = new PackageResourceInspector(root, root.resolve("config/config.yaml"),
                "SIT", Collections.<String>emptyList(), 65536, 262144)) {
            List<Map<String, Object>> inventory = new java.util.ArrayList<>();
            inspector.visitDependencyResources(inventory::add);
            assertEquals(1, inspector.indexBuildCount());
            assertTrue(inventory.stream().anyMatch(item -> "PURE".equals(item.get("logicalId"))));

            List<Object> expected = new java.util.ArrayList<>();
            for (String type : Arrays.asList("case", "template", "flow", "tool"))
                expected.addAll((List<?>) inspector.inspect("list", type, null, null, 0, 100).get("items"));
            assertEquals(expected, inventory);

            long builds = inspector.indexBuildCount();
            List<Map<String, Object>> refreshed = new java.util.ArrayList<>();
            inspector.visitDependencyResources(refreshed::add);
            assertEquals(builds + 1, inspector.indexBuildCount());
            assertEquals(inventory, refreshed);
        }
    }

    @Test void prewarmCapabilityUsesEnvironmentSnapshotAndRechecksSourcesBeforeExecution() throws Exception {
        Path root=packageWithTemplate("prewarm-policy","PURE","description: Process-only package");
        Path config=root.resolve("config/config.yaml");
        String original=new String(Files.readAllBytes(config),StandardCharsets.UTF_8);
        try(PackageResourceInspector inspector=new PackageResourceInspector(root,config,"SIT",Collections.<String>emptyList(),65536,262144,true)) {
            Map<String,Object> first=inspector.prewarmEligibility();
            assertEquals(true,first.get("eligible"));
            assertEquals(1,inspector.indexBuildCount());
            assertEquals(first,inspector.prewarmEligibility());assertEquals(2,inspector.indexBuildCount());
            String revision=(String)first.get("revisionDigest");inspector.verifyPrewarmRevision(revision);
            writeUtf8(root.resolve("config/db.yaml"),"schemaVersion: att-dbhelper/v2.6\nid: db\nname: DB\ndescription: Native client\nconnection: {url: 'jdbc:unavailable:no-connection'}\n");
            String profiles="environments:\n  SIT: {}\n  UAT: {dbhelpers: [config/db.yaml]}\n";
            writeUtf8(config,original.replace("environments:\n  SIT: {}\n",profiles));
            assertThrows(PackageResourceInspector.StaleResourceCursorException.class,()->inspector.verifyPrewarmRevision(revision));
            String fresh=inspector.executionRevisionDigest();inspector.verifyPrewarmRevision(fresh);
            try(PackageResourceInspector other=new PackageResourceInspector(root,config,"UAT",Collections.<String>emptyList(),65536,262144,true)) {
                Map<String,Object> nativeClient=other.prewarmEligibility();assertEquals(false,nativeClient.get("eligible"));
                assertThrows(IllegalArgumentException.class,()->other.verifyPrewarmRevision((String)nativeClient.get("revisionDigest")));
            }
        }
    }

    @Test void acceptedJobRevisionBecomesStaleOnGroupedMemberOrDispatcherScriptEdit() throws Exception {
        Path root = packageWithTemplate("group-script-admission", "PURE",
                "description: Group script revision admission");
        Files.createDirectories(root.resolve("tools/sample"));
        writeUtf8(root.resolve("tools/sample/tool-group.yaml"),
                "schemaVersion: att-tool-group/v3.0\nid: sample\nname: Sample\n"
                + "description: Script Group\nscript: [bash, ./tools/dispatch]\n"
                + "tools: [getAcDate.yaml]\n");
        writeUtf8(root.resolve("tools/sample/getAcDate.yaml"),
                "schemaVersion: att-tool/v1\nid: getAcDate\nname: Account date\n"
                + "description: Date tool\ncommand: [bash, ./tools/date]\nstdoutFormat: text\n");
        Path dispatcher = writeUtf8(root.resolve("tools/dispatch"), "#!/bin/sh\necho dispatcher\n");
        Path member = writeUtf8(root.resolve("tools/date"), "#!/bin/sh\necho first\n");
        Path config = root.resolve("config/config.yaml");
        try (PackageResourceInspector inspector = new PackageResourceInspector(root, config, "SIT",
                Collections.<String>emptyList(), 65536, 262144, true)) {
            String acceptedRevision = inspector.executionRevisionDigest();
            inspector.verifyRevision(acceptedRevision);
            writeUtf8(member, "#!/bin/sh\necho second\n");
            assertThrows(PackageResourceInspector.StaleResourceCursorException.class,
                    () -> inspector.verifyRevision(acceptedRevision),
                    "An accepted Job cannot silently execute a modified Group member script");
            String updatedRevision = inspector.executionRevisionDigest();
            assertNotEquals(acceptedRevision, updatedRevision);
            inspector.verifyRevision(updatedRevision);
            writeUtf8(dispatcher, "#!/bin/sh\necho updated\n");
            assertThrows(PackageResourceInspector.StaleResourceCursorException.class,
                    () -> inspector.verifyRevision(updatedRevision),
                    "A dispatcher edit must invalidate a previously accepted Job revision");
        }
    }

    @Test void validationSourceRevisionReusesItsWatchedIndexAndTracksOnlyRelevantInputs() throws Exception {
        Path root=packageWithTemplate("validation-revision-cache","REVISION","description: validation cache");
        Path descriptor=Files.createDirectories(root.resolve("testdata")).resolve("base.yaml");
        writeUtf8(descriptor,"schemaVersion: att-testdata/v1\nid: base\nrecords: []\n");
        writeUtf8(root.resolve("package.yaml"),"schemaVersion: att-package/v1\ntestdata:\n  descriptors: [testdata/base.yaml]\n");
        Path unrelated=Files.createDirectories(root.resolve("target/classes")).resolve("generated.txt");
        writeUtf8(unrelated,"generated artifact one\n");
        try(PackageResourceInspector inspector=new PackageResourceInspector(root,root.resolve("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),65536,262144,true)) {
            inspector.inspect("list",null,null,null,0,20);
            assertEquals(0,inspector.validationSourceRevisionBuildCount(),
                    "Ordinary Explorer inspection must not hash validation-only Testdata descriptors");
            assertTrue(inspector.validationSourceRevisionDigest(false).matches("[a-f0-9]{64}"));
            assertEquals(0,inspector.validationSourceRevisionBuildCount(),
                    "Shared Config applicability does not need the Package Testdata fingerprint");
            String first=inspector.validationSourceRevisionDigest(true);
            assertTrue(first.matches("[a-f0-9]{64}"));
            assertEquals(1,inspector.validationSourceRevisionBuildCount(),
                    "The Package Testdata fingerprint is built only after Package validation asks for it");
            long builds=inspector.indexBuildCount();
            assertEquals(first,inspector.validationSourceRevisionDigest(true));
            assertEquals(builds,inspector.indexBuildCount(),"Repeated validation detail reads reuse the unchanged watched index");

            writeUtf8(unrelated,"generated artifact two\n");
            assertEquals(first,inspector.validationSourceRevisionDigest(true),"Unrelated build output does not make a validation stale");
            assertEquals(builds,inspector.indexBuildCount(),"Unrelated build output does not rebuild the validation source index");

            writeUtf8(descriptor,"schemaVersion: att-testdata/v1\nid: base\nrecords: [{id: changed}]\n");
            String changed=first;long changeDeadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
            while(first.equals(changed)&&System.nanoTime()<changeDeadline) {
                Thread.sleep(10);changed=inspector.validationSourceRevisionDigest(true);
            }
            assertNotEquals(first,changed,"Declared testdata changes invalidate validation applicability");
            assertTrue(inspector.indexBuildCount()>builds);

            writeUtf8(root.resolve("package.yaml"),"schemaVersion: att-package/v1\nmetadata: {description: updated}\ntestdata:\n  descriptors: [testdata/base.yaml]\n");
            String manifestRevision=inspector.validationSourceRevisionDigest(true);
            assertTrue(manifestRevision==null||!changed.equals(manifestRevision),
                    "A manifest edit is unverified until refresh or yields a new fingerprint if the watcher already rebuilt the index");
        }
    }

    @Test void externalSharedConfigChildChangesInvalidateSharedAndPackageValidationRevisions() throws Exception {
        Path root=packageWithTemplate("validation-external-config","EXTERNAL","description: shared config watcher");
        Path runtimeRoot=Files.createDirectories(temp.resolve("validation-external-runtime/config"));
        Path config=runtimeRoot.resolve("config.yaml");
        Path helper=Files.createDirectories(runtimeRoot.resolve("dbhelpers/sit")).resolve("orders.yaml");
        writeUtf8(config,"schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments:\n  SIT:\n"
                +"    dbhelpers: [config/dbhelpers/sit/orders.yaml]\ntestcase: {root: testcase}\ntemplates: {root: templates}\n");
        writeUtf8(helper,"schemaVersion: att-dbhelper/v2.6\nid: orders\nname: Orders\ndescription: first revision\n"
                +"connection: {url: 'jdbc:postgresql://localhost/orders'}\n");
        try(PackageResourceInspector inspector=new PackageResourceInspector(root,config,"SIT",
                Collections.<String>emptyList(),65536,262144,true)) {
            String sharedFirst=inspector.validationSourceRevisionDigest(false);
            String packageFirst=inspector.validationSourceRevisionDigest(true);
            assertTrue(sharedFirst.matches("[a-f0-9]{64}"));
            assertTrue(packageFirst.matches("[a-f0-9]{64}"));
            long builds=inspector.indexBuildCount();

            writeUtf8(helper,"schemaVersion: att-dbhelper/v2.6\nid: orders\nname: Orders\ndescription: revised child helper\n"
                    +"connection: {url: 'jdbc:postgresql://changed-host/orders'}\n");
            String sharedChanged=sharedFirst,packageChanged=packageFirst;
            long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(3);
            while((sharedFirst.equals(sharedChanged)||packageFirst.equals(packageChanged))&&System.nanoTime()<deadline) {
                Thread.sleep(10);
                sharedChanged=inspector.validationSourceRevisionDigest(false);
                packageChanged=inspector.validationSourceRevisionDigest(true);
            }
            assertNotEquals(sharedFirst,sharedChanged,
                    "A helper edit under an external Runtime Config root must invalidate Shared Config applicability");
            assertNotEquals(packageFirst,packageChanged,
                    "A helper edit under an external Runtime Config root must invalidate Package applicability");
            assertTrue(inspector.indexBuildCount()>builds,"The external Config watcher must rebuild its indexed revision");
        }
    }

    @Test void listsConfiguredPackageResourcesWithLogicalIdsAndReferences() throws Exception {
        Path legacyPackage=Paths.get("").toRealPath().resolve("packages/legacy");
        Map<String,Object> page=inspector(legacyPackage).inspect("list",null,null,null,0,100);
        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)page.get("items");
        assertFalse(items.isEmpty());
        List<String> types=items.stream().map(item->String.valueOf(item.get("type"))).distinct().collect(Collectors.toList());
        assertTrue(types.contains("template"));
        assertTrue(types.contains("flow"));
        assertTrue(types.contains("tool"));
        assertTrue(types.contains("case"));
        Map<String,Object> testCase=items.stream().filter(item->"case".equals(item.get("type"))).findFirst().get();
        @SuppressWarnings("unchecked") Map<String,Object> provenance=(Map<String,Object>)testCase.get("provenance");
        assertNotNull(provenance.get("suite"));assertNotNull(provenance.get("groupId"));
        assertNotNull(provenance.get("sheet"));assertTrue(provenance.get("rowNumber") instanceof Number);
        @SuppressWarnings("unchecked") List<Map<String,Object>> references=(List<Map<String,Object>>)testCase.get("references");
        assertFalse(references.isEmpty(),"Case stages should resolve to their referenced Templates");
        for(Map<String,Object> item:items) {
            assertTrue(String.valueOf(item.get("resourceId")).matches("[A-Za-z0-9._-]+"));
            assertFalse(item.toString().contains(Paths.get("").toAbsolutePath().toString()));
        }
    }

    @Test void authoringTestcaseSidecarRequiresAReadyIndexedCaseAndFixedSelector() throws Exception {
        Path root=packageWithCaseWorkbook("authoring-testcase-sidecar",1);
        String expected=new String(Files.readAllBytes(root.resolve("testcase/cases.yaml")),StandardCharsets.UTF_8);
        PackageResourceInspector inspector=new PackageResourceInspector(root,root.resolve("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),65536,262144,false,true,"safe-package-files",
                Collections.<String>emptyList(),false,Collections.<String>emptyList(),Collections.<String>emptyList());
        @SuppressWarnings("unchecked") Map<String,Object> page=inspector.inspect("list","case",null,null,0,100);
        @SuppressWarnings("unchecked") List<Map<String,Object>> cases=(List<Map<String,Object>>)page.get("items");
        Map<String,Object> testCase=cases.stream().filter(item->"ready".equals(item.get("state"))).findFirst()
                .orElseThrow(()->new AssertionError(page.toString()));
        String resourceId=String.valueOf(testCase.get("resourceId"));
        Map<String,Object> source=inspector.inspectAuthoringTestcaseSource(resourceId,"sidecar");
        assertEquals("testcase/cases.yaml",source.get("logicalPath"));
        assertEquals("testcase-sidecar",source.get("sourceType"));
        assertEquals(expected,source.get("text"));
        assertThrows(PackageResourceInspector.ResourceNotFoundException.class,
                ()->inspector.inspectAuthoringTestcaseSource(resourceId,"workbook"));
        assertThrows(PackageResourceInspector.ResourceNotFoundException.class,
                ()->inspector.inspectAuthoringTestcaseSource("case.not-indexed","sidecar"));
    }

    @Test void returnsSafeTemplateProjectionAndEnforcesRevisionBoundPagination() throws Exception {
        Path root=packageWithTemplate("safe-source", "TEST", "description: harmless");
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.singletonList("templates/TEST/template.yaml"),65536,262144);
        @SuppressWarnings("unchecked") Map<String,Object> page=inspector.inspect("list","template",null,null,0,1);
        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)page.get("items");
        assertEquals(1,items.size());
        String resourceId=String.valueOf(items.get(0).get("resourceId"));
        Map<String,Object> detail=inspector.inspect("detail","template",resourceId,null,0,1);
        assertTrue(detail.containsKey("definition"));
        Map<String,Object> source=inspector.inspect("source","template",resourceId,null,0,1);
        assertEquals(Boolean.TRUE,source.get("available"));
        assertFalse(String.valueOf(source.get("text")).contains(Paths.get("").toAbsolutePath().toString()));
        assertThrows(PackageResourceInspector.StaleResourceCursorException.class,
                ()->inspector.inspect("list","template",null,null,1,1,"stale-revision"));
    }

    @Test void invalidTemplateDescriptorsRemainInTheAuthorizedSourceCatalogAndCanBeSearchedByPath() throws Exception {
        Path root=packageWithTemplate("invalid-template-source-search","VALID","description: harmless");
        Path invalid=Files.createDirectories(root.resolve("templates/STUDIO_INVALID")).resolve("template.yaml");
        writeUtf8(invalid,"schemaVersion: att-template/v3.6\nname: STUDIO_INVALID\nactions: []\n");
        try(PackageResourceInspector inspector=new PackageResourceInspector(root,root.resolve("config/config.yaml"),"SIT",
                Collections.singletonList("templates/STUDIO_INVALID/template.yaml"),65536,262144)) {
            @SuppressWarnings("unchecked") Map<String,Object> page=inspector.inspect("list",null,null,
                    "templates/STUDIO_INVALID/template.yaml",0,100);
            @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)page.get("items");
            assertEquals(1,items.size(),page.toString());
            assertEquals("STUDIO_INVALID",items.get(0).get("logicalId"));
            assertEquals("invalid",items.get(0).get("state"));
            assertEquals("templates/STUDIO_INVALID/template.yaml",items.get(0).get("sourcePath"));
            assertEquals(Boolean.TRUE,items.get(0).get("sourceAvailable"));
            @SuppressWarnings("unchecked") Map<String,Object> byId=inspector.inspect("list","template",null,
                    String.valueOf(items.get(0).get("resourceId")),0,100);
            @SuppressWarnings("unchecked") List<Map<String,Object>> idMatches=(List<Map<String,Object>>)byId.get("items");
            assertEquals(1,idMatches.size(),byId.toString());
            assertEquals(items.get(0).get("resourceId"),idMatches.get(0).get("resourceId"));
        }
        try(PackageResourceInspector denied=new PackageResourceInspector(root,root.resolve("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),65536,262144,false,true,"allowlist-only",
                Collections.singletonList("templates/STUDIO_INVALID/template.yaml"),true,
                Collections.<String>emptyList(),Collections.<String>emptyList())) {
            @SuppressWarnings("unchecked") Map<String,Object> page=denied.inspect("list",null,null,
                    "templates/STUDIO_INVALID/template.yaml",0,100);
            assertEquals(0,page.get("total"),page.toString());
        }
    }

    @Test void preservesAuthorizedYamlSourceBytesAndPublishesDeduplicatedActionFileDependencies() throws Exception {
        Path root=packageWithTemplate("lossless-source-and-action-files","FORMAT","description: harmless");
        Path descriptor=root.resolve("templates/FORMAT/template.yaml");
        String authored="schemaVersion: att-template/v3.6\r\n"
                +"# Keep this comment and the blank line below.\r\n"
                +"name: FORMAT\r\n\r\n"
                +"description: \"quoted: value\"\r\n"
                +"actions:\r\n"
                +"  sendCT001Confirm:\r\n"
                +"    type: tool\r\n"
                +"    call: >-\r\n"
                +"      #{upper(value='&{./CT001_Confirm.xml}')}\r\n"
                +"    evidence:\r\n"
                +"      capture:\r\n"
                +"        note: 'literal \\n stays two characters'\r\n"
                +"        details: |-\r\n"
                +"          café\r\n"
                +"          ${EXEC.INPUT.value} #{helper.read()}\r\n"
                +"  retryConfirm:\r\n"
                +"    type: log\r\n"
                +"    message: '&{./CT001_Confirm.xml}'\r\n";
        writeUtf8(descriptor,authored);
        Path referenced=writeUtf8(root.resolve("templates/FORMAT/CT001_Confirm.xml"),"<confirm>safe</confirm>\n");
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),65536,262144,false,true,"safe-package-files",
                Collections.<String>emptyList(),false,Collections.<String>emptyList(),Collections.<String>emptyList());

        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)inspector.inspect("list","template",null,null,0,10).get("items");
        String resourceId=String.valueOf(items.get(0).get("resourceId"));
        Map<String,Object> source=inspector.inspect("source","template",resourceId,null,0,1);
        assertEquals(Boolean.TRUE,source.get("available"),source.toString());
        assertEquals("original",source.get("projectionKind"));
        assertEquals(authored,source.get("text"),"Authorized unredacted Source keeps CRLF, comments, scalar style, blank lines, and literal slash-n bytes.");

        Map<String,Object> detail=inspector.inspect("detail","template",resourceId,null,0,1);
        @SuppressWarnings("unchecked") Map<String,Object> resource=(Map<String,Object>)detail.get("resource");
        @SuppressWarnings("unchecked") List<Map<String,Object>> dependencies=(List<Map<String,Object>>)resource.get("references");
        List<Map<String,Object>> fileDependencies=dependencies.stream().filter(value->"file".equals(value.get("type"))).collect(Collectors.toList());
        assertEquals(1,fileDependencies.size(),"The canonical file is deduplicated even when two Actions reference it.");
        Map<String,Object> file=fileDependencies.get(0);
        assertEquals("templates/FORMAT/CT001_Confirm.xml",file.get("logicalId"));
        assertEquals(Boolean.TRUE,file.get("available"));assertEquals("resolved",file.get("resolution"));
        assertTrue(String.valueOf(file.get("referenceId")).matches("[0-9a-f]{64}"));
        @SuppressWarnings("unchecked") List<Map<String,Object>> callSites=(List<Map<String,Object>>)file.get("callSites");
        assertEquals(Arrays.asList("sendCT001Confirm","retryConfirm"),callSites.stream().map(site->String.valueOf(site.get("actionId"))).collect(Collectors.toList()));
        String revision=String.valueOf(detail.get("revisionDigest"));
        @SuppressWarnings("unchecked") Map<String,Object> filePage=inspector.inspect("file-index",null,null,"CT001",0,25,revision);
        assertEquals(revision,filePage.get("packageRevision"));
        assertEquals(1,filePage.get("total"));
        assertEquals("COMPLETE",((Map<?,?>)filePage.get("coverage")).get("state"),filePage.toString());
        @SuppressWarnings("unchecked") Map<String,Object> indexedFile=((List<Map<String,Object>>)filePage.get("items")).get(0);
        assertEquals("templates/FORMAT/CT001_Confirm.xml",indexedFile.get("path"));
        @SuppressWarnings("unchecked") Map<String,Object> indexedUse=((List<Map<String,Object>>)indexedFile.get("uses")).get(0);
        assertEquals(resourceId,indexedUse.get("resourceId"));
        assertEquals(Arrays.asList("sendCT001Confirm","retryConfirm"),
                ((List<Map<String,Object>>)indexedUse.get("callSites")).stream()
                        .map(site->String.valueOf(site.get("actionId"))).collect(Collectors.toList()));
        assertThrows(PackageResourceInspector.StaleResourceCursorException.class,
                ()->inspector.inspect("file-index",null,null,null,0,25,"stale-revision"));
        Map<String,Object> opened=inspector.inspect("source-file","template",resourceId,String.valueOf(file.get("referenceId")),0,1,null,
                String.valueOf(file.get("originPath")));
        assertEquals(referenced.getFileName().toString(),Paths.get(String.valueOf(opened.get("logicalPath"))).getFileName().toString());
        assertTrue(String.valueOf(opened.get("text")).contains("<confirm>safe</confirm>"));
    }

    @Test void redactionDropsAllYamlCommentsAndSuppressesLinksOnlyPresentInMaskedActionFields() throws Exception {
        Path root=packageWithTemplate("redacted-comments-and-action-metadata", "MASKED", "description: harmless");
        Path descriptor=root.resolve("templates/MASKED/template.yaml");
        writeUtf8(root.resolve("templates/MASKED/request.xml"), "<request>safe</request>\n");
        String authored="schemaVersion: att-template/v3.6\n"
                +"# Safe public documentation note.\n"
                +"# Private mapping: internal-lane-kappa-velvet (not a recognizable secret pattern).\n"
                +"name: MASKED\ndescription: harmless\nactions:\n"
                +"  send:\n    type: tool\n    call: \"#{upper(value='&{./request.xml}')}\"\n"
                +"    evidence:\n      capture:\n        payload: '&{./request.xml}'\n";
        writeUtf8(descriptor, authored);
        PackageResourceInspector unredacted=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),65536,262144,false,true,"safe-package-files",
                Collections.<String>emptyList(),false,Collections.<String>emptyList(),Collections.<String>emptyList());
        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)unredacted.inspect("list","template",null,null,0,10).get("items");
        String resourceId=String.valueOf(items.get(0).get("resourceId"));
        Map<String,Object> raw=unredacted.inspect("source","template",resourceId,null,0,1);
        assertEquals(Boolean.TRUE,raw.get("available"),raw.toString());
        assertEquals("original",raw.get("projectionKind"));
        assertEquals(authored,raw.get("text"));
        @SuppressWarnings("unchecked") Map<String,Object> rawResource=(Map<String,Object>)unredacted.inspect("detail","template",resourceId,null,0,1).get("resource");
        @SuppressWarnings("unchecked") List<Map<String,Object>> rawReferences=(List<Map<String,Object>>)rawResource.get("references");
        Map<String,Object> rawFile=rawReferences.stream().filter(value->"file".equals(value.get("type")))
                .findFirst().orElseThrow(AssertionError::new);
        assertEquals(Boolean.TRUE,rawFile.get("available"));

        PackageResourceInspector redacted=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),65536,262144,false,true,"safe-package-files",
                Collections.<String>emptyList(),true,Collections.<String>emptyList(),Collections.<String>emptyList());
        Map<String,Object> source=redacted.inspect("source","template",resourceId,null,0,1);
        assertEquals("sanitized",source.get("projectionKind"));
        assertEquals(Boolean.TRUE,source.get("redacted"));
        assertFalse(String.valueOf(source.get("text")).contains("internal-lane-kappa-velvet"));
        assertFalse(String.valueOf(source.get("text")).contains("Safe public documentation note"));
        assertFalse(String.valueOf(source.get("text")).contains("request.xml"));
        assertFalse(String.valueOf(source.get("fileReferences")).contains("request.xml"));

        @SuppressWarnings("unchecked") Map<String,Object> resource=(Map<String,Object>)redacted.inspect("detail","template",resourceId,null,0,1).get("resource");
        @SuppressWarnings("unchecked") List<Map<String,Object>> references=(List<Map<String,Object>>)resource.get("references");
        assertTrue(references.stream().noneMatch(value->"file".equals(value.get("type"))),
                "Redacted call/payload values cannot advertise Action file names or opaque links");
        assertFalse(resource.toString().contains("request.xml"));
        assertThrows(PackageResourceInspector.ResourceNotFoundException.class,
                ()->redacted.inspect("source-file","template",resourceId,String.valueOf(rawFile.get("referenceId")),
                        0,1,null,String.valueOf(rawFile.get("originPath"))));
    }

    @Test void maskedTemplateSourceIsLabeledAsSanitizedAndActionFileDependenciesFailClosed() throws Exception {
        Path root=packageWithTemplate("sanitized-source-and-blocked-action-files","SAFE","description: harmless");
        Path templateDir=root.resolve("templates/SAFE");
        Path descriptor=templateDir.resolve("template.yaml");
        Files.createDirectories(root.resolve("templates/shared"));
        Path shared=writeUtf8(root.resolve("templates/shared/parent.xml"),"<parent>safe</parent>\n");
        Path blocked=writeUtf8(templateDir.resolve("blocked.xml"),"<blocked>must not open</blocked>\n");
        Path binary=templateDir.resolve("binary.xml");
        Files.write(binary,new byte[]{'<','x','>',0,'x','<','/','x','>'});
        Path large=writeUtf8(templateDir.resolve("large.xml"),repeat('L',4097));
        Path outside=writeUtf8(temp.resolve("outside.xml"),"<outside>private</outside>\n");
        try { Files.createSymbolicLink(templateDir.resolve("escape.xml"),outside); }
        catch(UnsupportedOperationException|java.io.IOException|SecurityException unavailable) { }
        writeUtf8(descriptor,"schemaVersion: att-template/v3.6\nname: SAFE\ndescription: 'password=masked-source-secret'\nactions:\n"
                +"  direct:\n    type: tool\n    call: \"#{upper(value='&{./blocked.xml}')}\"\n"
                +"    evidence: {capture: {payload: '&{../shared/parent.xml}'}}\n"
                +"  nested:\n    type: log\n    message: '&{../shared/parent.xml}'\n"
                +"  missing:\n    type: log\n    message: '&{./missing.xml}'\n"
                +"  binary:\n    type: log\n    message: '&{./binary.xml}'\n"
                +"  large:\n    type: log\n    message: '&{./large.xml}'\n"
                +"  escape:\n    type: log\n    message: '&{./escape.xml}'\n"
                +"  crossPackage:\n    type: log\n    message: '&{../../../outside.xml}'\n");
        assertDoesNotThrow(()->new att.template.StageTemplateLoader(root,root.resolve("templates"),false).load("SAFE"));
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),4096,262144,false,true,"safe-package-files",
                Collections.singletonList("**/blocked.xml"),false,Collections.<String>emptyList(),Collections.<String>emptyList());
        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)inspector.inspect("list","template",null,null,0,10).get("items");
        String resourceId=String.valueOf(items.get(0).get("resourceId"));

        Map<String,Object> source=inspector.inspect("source","template",resourceId,null,0,1);
        assertEquals("sanitized",source.get("projectionKind"));
        assertTrue(Boolean.TRUE.equals(source.get("redacted")));
        assertFalse(String.valueOf(source.get("text")).contains("masked-source-secret"));
        assertTrue(String.valueOf(source.get("text")).contains("[REDACTED]"));

        Map<String,Object> detail=inspector.inspect("detail","template",resourceId,null,0,1);
        @SuppressWarnings("unchecked") Map<String,Object> resource=(Map<String,Object>)detail.get("resource");
        @SuppressWarnings("unchecked") List<Map<String,Object>> dependencies=(List<Map<String,Object>>)resource.get("references");
        Map<String,Object> parent=dependencies.stream().filter(value->"templates/shared/parent.xml".equals(value.get("logicalId"))).findFirst().orElseThrow(()->new AssertionError(dependencies.toString()));
        assertEquals(Boolean.TRUE,parent.get("available"));assertEquals("resolved",parent.get("resolution"));
        Map<String,Object> blockedRef=dependencies.stream().filter(value->"file".equals(value.get("type"))
                &&"templates/SAFE/blocked.xml".equals(value.get("logicalId"))).findFirst().orElseThrow(AssertionError::new);
        assertEquals(Boolean.FALSE,blockedRef.get("available"));assertEquals("blocked",blockedRef.get("resolution"));
        assertEquals("forbidden",blockedRef.get("reason"));assertEquals("templates/SAFE/blocked.xml",blockedRef.get("logicalId"));
        Map<String,Object> missingRef=dependencies.stream().filter(value->"missing".equals(value.get("reason"))).findFirst().orElseThrow(AssertionError::new);
        assertEquals("templates/SAFE/missing.xml",missingRef.get("logicalId"));assertEquals("missing",missingRef.get("resolution"));
        assertFalse(missingRef.containsKey("referenceId"));assertEquals(Boolean.FALSE,missingRef.get("available"));
        assertTrue(dependencies.stream().anyMatch(value->"binary-file".equals(value.get("reason"))));
        assertTrue(dependencies.stream().anyMatch(value->"size-limit".equals(value.get("reason"))));
        assertTrue(dependencies.stream().anyMatch(value->"invalid".equals(value.get("resolution"))));
        assertFalse(detail.toString().contains(outside.toString()));
        assertFalse(dependencies.toString().contains("outside.xml"),
                "The file-dependency projection must not reveal an out-of-Package candidate.");
        assertThrows(PackageResourceInspector.ResourceNotFoundException.class,
                ()->inspector.inspect("source-file","template",resourceId,String.valueOf(blockedRef.get("referenceId")),0,1,null,
                        String.valueOf(blockedRef.get("originPath"))));
        assertTrue(Files.exists(shared));assertTrue(Files.exists(large));
    }

    @Test void ownerAuthoringSourcePreservesExactTemplateBytesAndUsesContentEtag() throws Exception {
        Path root=packageWithTemplate("lossless-authoring-source","SOURCE","description: authored source");
        String authored="# keep this comment and key order\nschemaVersion: att-template/v3.6\nname: SOURCE\n"
                +"description: authored source\nactions:\n  note: {type: log, message: safe}\n";
        writeUtf8(root.resolve("templates/SOURCE/template.yaml"),authored);
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.singletonList("templates/SOURCE/template.yaml"),65536,262144);
        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)inspector.inspect("list","template",null,null,0,10).get("items");
        String resourceId=String.valueOf(items.get(0).get("resourceId"));
        Map<String,Object> raw=inspector.inspectAuthoringResourceSource("template",resourceId);
        byte[] digestBytes=java.security.MessageDigest.getInstance("SHA-256").digest(authored.getBytes(StandardCharsets.UTF_8));
        StringBuilder digestHex=new StringBuilder(digestBytes.length*2);
        for(byte value:digestBytes)digestHex.append(String.format(Locale.ROOT,"%02x",value&0xff));
        String digest=digestHex.toString();
        assertEquals(authored,raw.get("text"));assertEquals(digest,raw.get("revision"));
        assertEquals("\"sha256:"+digest+"\"",raw.get("sourceEtag"));
        assertEquals("templates/SOURCE/template.yaml",raw.get("logicalPath"));
    }

    @Test void detailProjectionCarriesAuthoredActionOrderWhenJsonWouldReorderNumericKeys() throws Exception {
        Path root=packageWithTemplate("numeric-action-order","ORDERED","description: authored order");
        writeUtf8(root.resolve("templates/ORDERED/template.yaml"),"schemaVersion: att-template/v3.6\nname: ORDERED\n"
                +"description: authored order\nactions:\n  \"10\": {type: log, message: ten}\n"
                +"  \"2\": {type: log, message: two}\n  x-disabled: {type: unsupported, note: preserved}\n");
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),65536,262144);
        @SuppressWarnings("unchecked") Map<String,Object> page=inspector.inspect("list","template",null,null,0,1);
        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)page.get("items");
        String resourceId=String.valueOf(items.get(0).get("resourceId"));
        Map<String,Object> detail=inspector.inspect("detail","template",resourceId,null,0,1);
        assertEquals(Arrays.asList("10","2","x-disabled"),detail.get("actionOrder"));
        @SuppressWarnings("unchecked") Map<String,Object> definition=(Map<String,Object>)detail.get("definition");
        @SuppressWarnings("unchecked") Map<String,Object> actions=(Map<String,Object>)definition.get("actions");
        assertEquals(Arrays.asList("10","2","x-disabled"),new java.util.ArrayList<String>(actions.keySet()));
    }

    @Test void resourceSortingIsAppliedBeforeStableServerPagination() throws Exception {
        Path root=packageWithTemplate("server-sorted-resources","MID","description: middle");
        for(String name:java.util.Arrays.asList("AAA","ZZZ")) {
            Path template=Files.createDirectories(root.resolve("templates").resolve(name)).resolve("template.yaml");
            writeUtf8(template,templateYaml(name,"description: sorted"));
        }
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),65536,262144);
        Map<String,Object> first=inspector.inspect("list","template",null,null,0,2,null,null,"name","asc");
        @SuppressWarnings("unchecked") List<Map<String,Object>> firstItems=(List<Map<String,Object>>)first.get("items");
        assertEquals(java.util.Arrays.asList("AAA","MID"),firstItems.stream().map(item->String.valueOf(item.get("name"))).collect(Collectors.toList()));
        Map<String,Object> next=inspector.inspect("list","template",null,null,2,2,null,null,"name","asc");
        @SuppressWarnings("unchecked") List<Map<String,Object>> nextItems=(List<Map<String,Object>>)next.get("items");
        assertEquals(Collections.singletonList("ZZZ"),nextItems.stream().map(item->String.valueOf(item.get("name"))).collect(Collectors.toList()));
        Map<String,Object> descending=inspector.inspect("list","template",null,null,0,3,null,null,"name","desc");
        @SuppressWarnings("unchecked") List<Map<String,Object>> descendingItems=(List<Map<String,Object>>)descending.get("items");
        assertEquals(java.util.Arrays.asList("ZZZ","MID","AAA"),descendingItems.stream().map(item->String.valueOf(item.get("name"))).collect(Collectors.toList()));
        assertThrows(IllegalArgumentException.class,()->inspector.inspect("list","template",null,null,0,3,null,null,"unknown","asc"));
    }

    @Test void executionRevisionIncludesEngineRegistrySharedConfigAndEnvironmentIdentity() throws Exception {
        Path root=packageWithTemplate("revision-context", "PAYMENT", "description: revision context");
        Path sharedConfig=Files.createDirectories(temp.resolve("shared-runtime/config")).resolve("config.yaml");
        writeUtf8(sharedConfig,"schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments:\n  SIT: {}\n  UAT: {}\n"
                +"testcase: {root: testcase}\ntemplates: {root: templates}\n");
        String sit=new PackageResourceInspector(root,sharedConfig,"SIT",Collections.<String>emptyList(),65536,262144)
                .executionRevisionDigest();
        String uat=new PackageResourceInspector(root,sharedConfig,"UAT",Collections.<String>emptyList(),65536,262144)
                .executionRevisionDigest();
        assertTrue(sit.matches("[a-f0-9]{64}"));
        assertNotEquals(sit,uat,"An effective environment change must invalidate validated revisions");
        assertTrue(att.validation.SchemaFiles.registryDigest().matches("[a-f0-9]{64}"),
                "Revision identity includes the bundled registry fingerprint");
    }

    @Test void engineAndPublisherSourceIdentityIncludesScriptsAndBinaryRuntimeFilesButNotManifestOrOutput() throws Exception {
        Path root=packageWithTemplate("shared-revision-contract","PAYMENT","description: source identity");
        Path executable=writeUtf8(root.resolve("templates/PAYMENT/execute.sh"),"echo before\n");
        Path binaries=Files.createDirectories(root.resolve("files")).resolve("request.bin");
        Files.write(binaries,new byte[]{0,1,2,3});
        Path output=Files.createDirectories(root.resolve("output")).resolve("output.yaml");
        writeUtf8(output,"generated: before\n");
        String initial;
        try(PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),
                "SIT",Collections.<String>emptyList(),65536,262144)) {
            initial=inspector.packageSourceRevisionDigest();
        }
        assertEquals(att.server.api.source.PackageSourceRevision.digest(root),initial);
        writeUtf8(root.resolve("package.yaml"),"schemaVersion: att-package/v1\n");
        writeUtf8(output,"generated: changed\n");
        assertEquals(initial,att.server.api.source.PackageSourceRevision.digest(root),
                "Manifest and generated output must not enter the Package source domain");
        writeUtf8(executable,"echo after\n");
        String scriptRevision=att.server.api.source.PackageSourceRevision.digest(root);
        assertNotEquals(initial,scriptRevision,"A script Tool dependency must be in the source closure");
        Files.write(binaries,new byte[]{0,1,2,4});
        String binaryRevision=att.server.api.source.PackageSourceRevision.digest(root);
        assertNotEquals(scriptRevision,binaryRevision,"A referenced binary payload must be in the source closure");
        try(PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),
                "SIT",Collections.<String>emptyList(),65536,262144)) {
            assertEquals(binaryRevision,inspector.packageSourceRevisionDigest());
        }
    }

    @Test void incidentalLargeAndNumerousFilesDoNotAffectPackageSourceOrResourceInspection() throws Exception {
        Path root=packageWithTemplate("incidental-source-files","PAYMENT","description: scoped authoring inputs");
        Path artifacts=Files.createDirectories(root.resolve("artifacts"));
        Path archive=artifacts.resolve("unreferenced-archive.bin");
        // Sparse file: test the 256 MiB regression without allocating/writing 300 MiB.
        try(java.io.RandomAccessFile output=new java.io.RandomAccessFile(archive.toFile(),"rw")) {
            output.setLength(300L*1024L*1024L);
        }
        Path objects=Files.createDirectories(root.resolve(".git/objects"));
        for(int i=0;i<20001;i++)Files.createFile(objects.resolve("object-"+i));
        try(PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),
                "SIT",Collections.<String>emptyList(),65536,262144)) {
            @SuppressWarnings("unchecked") Map<String,Object> list=inspector.inspect("list","template",null,null,0,10);
            assertEquals(1,((List<?>)list.get("items")).size(),"Incidental files must not disrupt Explorer");
            assertEquals(inspector.executionRevisionDigest(),list.get("revisionDigest"));
            String sourceBefore=inspector.sourceRevisionDigests(null).get("packageSourceRevision");
            Files.write(archive,new byte[]{1},java.nio.file.StandardOpenOption.WRITE);
            Files.createFile(objects.resolve("another-unrelated-object"));
            assertEquals(sourceBefore,inspector.sourceRevisionDigests(null).get("packageSourceRevision"),
                    "Unindexed binary data and VCS object churn cannot alter authoring identity");
            writeUtf8(root.resolve("templates/PAYMENT/template.yaml"),
                    templateYaml("PAYMENT","description: modified indexed source"));
            assertNotEquals(sourceBefore,inspector.sourceRevisionDigests(null).get("packageSourceRevision"),
                    "An actual indexed template edit must invalidate Package authoring identity");
        }
    }

    @Test void declaredTestdataLayersChangePackageSourceRevisionIndependentlyOfSelectedEnvironment() throws Exception {
        Path root=packageWithTemplate("package-testdata-source-identity","PAYMENT","description: testdata revision");
        Path shared=Files.createDirectories(temp.resolve("testdata-identity-shared/config")).resolve("config.yaml");
        writeUtf8(shared,"schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments:\n  SIT: {}\n  UAT: {}\n");
        Files.createDirectories(root.resolve("testdata"));
        writeUtf8(root.resolve("package.yaml"),"schemaVersion: att-package/v1\ntestdata:\n"
                +"  descriptors: [testdata/default.yaml]\n"
                +"  environments:\n    UAT: [testdata/uat.yaml]\n");
        writeUtf8(root.resolve("testdata/default.yaml"),"schemaVersion: att-testdata/v1.0\nid: customer\nrecords: [{id: default}]\n");
        Path uat=root.resolve("testdata/uat.yaml");
        writeUtf8(uat,"schemaVersion: att-testdata/v1.0\nid: customer\nrecords: [{id: uat-1}]\n");
        String originalSit,originalUat;
        try(PackageResourceInspector inspector=new PackageResourceInspector(root,shared,"SIT",Collections.<String>emptyList(),65536,262144)) {
            originalSit=inspector.packageSourceRevisionDigest();
        }
        try(PackageResourceInspector inspector=new PackageResourceInspector(root,shared,"UAT",Collections.<String>emptyList(),65536,262144)) {
            originalUat=inspector.packageSourceRevisionDigest();
        }
        assertEquals(originalSit,originalUat,"The Package source domain includes all declared Testdata layers, not the selected Environment");
        writeUtf8(uat,"schemaVersion: att-testdata/v1.0\nid: customer\nrecords: [{id: uat-2}]\n");
        String changed;
        try(PackageResourceInspector inspector=new PackageResourceInspector(root,shared,"SIT",Collections.<String>emptyList(),65536,262144)) {
            changed=inspector.packageSourceRevisionDigest();
        }
        assertNotEquals(originalSit,changed,"An inactive Environment's declared Testdata source must still invalidate Package authoring identity");
    }

    @Test void packageSourceRevisionIgnoresSharedConfigAndEngineOnlyChanges() throws Exception {
        Path root=packageWithTemplate("package-source-revision", "PAYMENT", "description: revision context");
        Path sharedConfig=Files.createDirectories(temp.resolve("source-revision-shared/config")).resolve("config.yaml");
        writeUtf8(sharedConfig,"schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments:\n  SIT: {}\n"
                +"testcase: {root: testcase}\ntemplates: {root: templates}\n");
        Map<String,String> initial;
        try(PackageResourceInspector inspector=new PackageResourceInspector(root,sharedConfig,"SIT",Collections.<String>emptyList(),65536,262144)) {
            initial=inspector.sourceRevisionDigests(null);
        }

        String absentManifestDigest=att.config.PackageConfig.load(root).digest();
        writeUtf8(root.resolve(att.config.PackageConfig.FILE_NAME),"schemaVersion: att-package/v1\n");
        Map<String,String> manifestChanged;
        try(PackageResourceInspector inspector=new PackageResourceInspector(root,sharedConfig,"SIT",Collections.<String>emptyList(),65536,262144)) {
            manifestChanged=inspector.sourceRevisionDigests(null);
        }
        assertNotEquals(absentManifestDigest,att.config.PackageConfig.load(root).digest());
        assertEquals(initial.get("packageSourceRevision"),manifestChanged.get("packageSourceRevision"),
                "Manifest-only changes belong to the separate Package Manifest revision domain");
        assertNotEquals(initial.get("executionRevisionDigest"),manifestChanged.get("executionRevisionDigest"),
                "Execution still invalidates when Package Manifest changes");

        writeUtf8(sharedConfig,new String(Files.readAllBytes(sharedConfig),StandardCharsets.UTF_8)+"# shared configuration only\n");
        Map<String,String> configChanged;
        try(PackageResourceInspector inspector=new PackageResourceInspector(root,sharedConfig,"SIT",Collections.<String>emptyList(),65536,262144)) {
            configChanged=inspector.sourceRevisionDigests(null);
        }
        assertEquals(initial.get("packageSourceRevision"),configChanged.get("packageSourceRevision"));
        assertNotEquals(manifestChanged.get("executionRevisionDigest"),configChanged.get("executionRevisionDigest"),
                "The execution revision remains bound to shared Runtime Config bytes");

        Map<String,String> engineA=revisionProbe(root,sharedConfig,"engine-build-a");
        Map<String,String> engineB=revisionProbe(root,sharedConfig,"engine-build-b");
        assertEquals(configChanged.get("packageSourceRevision"),engineA.get("packageSourceRevision"));
        assertEquals(engineA.get("packageSourceRevision"),engineB.get("packageSourceRevision"));
        assertNotEquals(engineA.get("executionRevisionDigest"),engineB.get("executionRevisionDigest"),
                "Engine build identity remains bound to the composite execution revision");
    }

    @Test void nativeDefinitionContentChangesExecutionRevisionWithoutAddingWorkbookCaseResources() throws Exception {
        Path root = packageWithTemplate("native-definition-execution-revision", "NATIVE", "description: revision fixture");
        Path definition = root.resolve("testcase/fpp/transfer/testcase.yaml");
        Files.createDirectories(definition.getParent());
        writeUtf8(definition, "schemaVersion: att-testcase/v1\nid: fpp.transfer\nflow: payment.transfer.v1\ninputs: {amount: 7}\n");
        String initial;
        try (PackageResourceInspector inspector = new PackageResourceInspector(root,
                root.resolve("config/config.yaml"), "SIT", Collections.<String>emptyList(), 65536, 262144)) {
            initial = inspector.executionRevisionDigest();
            @SuppressWarnings("unchecked")
            List<Map<String,Object>> caseResources = (List<Map<String,Object>>) inspector.inspect(
                    "list", "case", null, null, 0, 50).get("items");
            assertTrue(caseResources.isEmpty(), "Native definitions stay out of legacy Workbook Case indexing");
        }

        writeUtf8(definition, "schemaVersion: att-testcase/v1\nid: fpp.transfer\nflow: payment.transfer.v1\ninputs: {amount: 13}\n");
        try (PackageResourceInspector inspector = new PackageResourceInspector(root,
                root.resolve("config/config.yaml"), "SIT", Collections.<String>emptyList(), 65536, 262144)) {
            assertNotEquals(initial, inspector.executionRevisionDigest(),
                    "Accepted native RUN Jobs become stale when Definition source changes");
        }
    }

    @Test void nativeExcelWorkbookBytesChangeExecutionRevisionWithoutAddingWorkbookCaseResources() throws Exception {
        Path root = packageWithTemplate("native-excel-execution-revision", "NATIVE", "description: revision fixture");
        Path definition = root.resolve("testcase/fpp/transfer/testcase.yaml");
        Files.createDirectories(definition.getParent());
        writeUtf8(definition, "schemaVersion: att-testcase/v1\nid: fpp.transfer\nflow: payment.transfer.v1\n"
                + "dataSource:\n  type: excel\n  path: testdata/cases.xlsx\n  sheet: Cases\n  caseId: Case ID\n");
        Path workbookPath = root.resolve("testdata/cases.xlsx");
        writeNativeExcelRevisionWorkbook(workbookPath, 7);
        String initial;
        try (PackageResourceInspector inspector = new PackageResourceInspector(root,
                root.resolve("config/config.yaml"), "SIT", Collections.<String>emptyList(), 65536, 262144)) {
            initial = inspector.executionRevisionDigest();
            @SuppressWarnings("unchecked")
            List<Map<String,Object>> caseResources = (List<Map<String,Object>>) inspector.inspect(
                    "list", "case", null, null, 0, 50).get("items");
            assertTrue(caseResources.isEmpty(), "Native Excel Definitions stay out of legacy Workbook Case indexing");
        }

        writeNativeExcelRevisionWorkbook(workbookPath, 13);
        try (PackageResourceInspector inspector = new PackageResourceInspector(root,
                root.resolve("config/config.yaml"), "SIT", Collections.<String>emptyList(), 65536, 262144)) {
            assertNotEquals(initial, inspector.executionRevisionDigest(),
                    "Accepted native RUN Jobs become stale when the referenced Excel source changes");
        }
    }

    private void writeNativeExcelRevisionWorkbook(Path path, int amount) throws Exception {
        Files.createDirectories(path.getParent());
        try (Workbook workbook = new XSSFWorkbook(); OutputStream output = Files.newOutputStream(path)) {
            Sheet sheet = workbook.createSheet("Cases");
            Row header = sheet.createRow(0);
            header.createCell(0).setCellValue("Case ID");
            header.createCell(1).setCellValue("Amount");
            Row row = sheet.createRow(1);
            row.createCell(0).setCellValue("case-1");
            row.createCell(1).setCellValue(amount);
            workbook.write(output);
        }
    }

    private Map<String,String> revisionProbe(Path root,Path config,String engineCommit) throws Exception {
        String javaExecutable=Paths.get(System.getProperty("java.home"),"bin","java").toString();
        Path buildInfo=Files.createDirectories(temp.resolve("build-info-"+engineCommit));
        writeUtf8(buildInfo.resolve("att-build.properties"),"att.version=4.3.0\natt.gitCommit="+engineCommit+"\natt.buildTime=test\n");
        String classpath=buildInfo.toString()+java.io.File.pathSeparator
                +System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"));
        Process process=new ProcessBuilder(javaExecutable,"-cp",classpath,
                RevisionProbe.class.getName(),root.toString(),config.toString()).redirectErrorStream(true).start();
        byte[] output;
        try(java.io.InputStream input=process.getInputStream();ByteArrayOutputStream captured=new ByteArrayOutputStream()) {
            byte[] buffer=new byte[4096];int count;
            while((count=input.read(buffer))!=-1)captured.write(buffer,0,count);
            output=captured.toByteArray();
        }
        int exit=process.waitFor();
        assertEquals(0,exit,"Revision probe failed: "+new String(output,StandardCharsets.UTF_8));
        String[] values=new String(output,StandardCharsets.UTF_8).trim().split(" ");
        assertEquals(2,values.length);
        Map<String,String> revisions=new LinkedHashMap<>();
        revisions.put("executionRevisionDigest",values[0]);
        revisions.put("packageSourceRevision",values[1]);
        return revisions;
    }

    public static class RevisionProbe {
        public static void main(String[] args) throws Exception {
            try(PackageResourceInspector inspector=new PackageResourceInspector(Paths.get(args[0]),Paths.get(args[1]),"SIT",
                    Collections.<String>emptyList(),65536,262144)) {
                Map<String,String> revisions=inspector.sourceRevisionDigests(null);
                System.out.print(revisions.get("executionRevisionDigest")+" "+revisions.get("packageSourceRevision"));
            }
        }
    }

    @Test void loadCatalogDistinguishesPolicyTemplatesAndInvalidYamlAndRestrictsSourcePaths() throws Exception {
        Path root=packageWithTemplate("load-catalog", "PAYMENT", "description: catalog test");
        Path load=Files.createDirectories(root.resolve("load/nested"));
        writeUtf8(load.resolve("policy.yaml"),"schemaVersion: att-load/v1.6\nload: {users: 2, duration: 10s}\n");
        writeUtf8(load.resolve("broken.yaml"),"schemaVersion: [not-valid\n");
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),65536,262144);
        @SuppressWarnings("unchecked") Map<String,Object> page=inspector.inspectLoadCatalog("",0,100,null);
        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)page.get("items");
        Map<String,Object> policy=items.stream().filter(item->"load/nested/policy.yaml".equals(item.get("path"))).findFirst().orElse(null);
        Map<String,Object> broken=items.stream().filter(item->"load/nested/broken.yaml".equals(item.get("path"))).findFirst().orElse(null);
        assertNotNull(policy);assertNotNull(broken);
        assertEquals("template",policy.get("kind"));assertEquals("valid",policy.get("validation"));
        assertEquals(Boolean.TRUE,policy.get("createQuickLoad"));assertEquals(Boolean.FALSE,policy.get("runNow"));
        assertEquals("invalid",broken.get("kind"));assertEquals(Boolean.FALSE,broken.get("schedule"));
        assertThrows(PackageResourceInspector.ResourceNotFoundException.class,()->inspector.inspectLoadSource("templates/PAYMENT/template.yaml"));
    }

    @Test void loadCatalogDetailReturnsStructuredRedactedMetadataWithoutTestdataPathsOrTargetResolution() throws Exception {
        Path root=packageWithTemplate("load-detail-safe", "PAYMENT", "description: detail test");
        Path load=Files.createDirectories(root.resolve("load"));
        writeUtf8(load.resolve("scenario.yaml"), "schemaVersion: att-load/v1.7\nworkloads:\n"
                +"  - id: unresolved-target\n    target: {type: template, id: MISSING}\n"
                +"    inputs: {password: never-return-this-secret, note: safe-value}\n"
                +"    testdata: {generated: {scope: iteration}}\n"
                +"    load: {users: 2, duration: 10s}\n");
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),65536,262144,false,false,"visibility-policy",Collections.<String>emptyList(),
                true,Collections.<String>emptyList(),Collections.<String>emptyList());

        Map<String,Object> detail=inspector.inspectLoadCatalogDetail("load/scenario.yaml",null);
        assertEquals("scenario",detail.get("kind"));
        assertEquals("unverified",detail.get("validation"),"View must not depend on resolving execution targets");
        assertEquals(Boolean.FALSE,detail.get("sourceAvailable"),"Structured metadata remains available when source is hidden");
        assertEquals("att-load/v1.9",detail.get("schemaVersion"));
        @SuppressWarnings("unchecked") Map<String,Object> definition=(Map<String,Object>)detail.get("definition");
        @SuppressWarnings("unchecked") List<Map<String,Object>> workloads=(List<Map<String,Object>>)definition.get("workloads");
        assertEquals("MISSING",((Map<?,?>)workloads.get(0).get("target")).get("id"));
        assertFalse(definition.containsKey("testdata"));
        assertFalse(workloads.get(0).containsKey("testdata"));
        assertFalse(detail.toString().contains("never-return-this-secret"));
        assertFalse(detail.toString().contains("private/runtime"));
        assertThrows(PackageResourceInspector.ResourceNotFoundException.class,
                ()->inspector.inspectLoadCatalogDetail("templates/PAYMENT/template.yaml",null));
    }

    @Test void neverReadsToolSourceWithoutAnExplicitServerAllowlist() throws Exception {
        PackageResourceInspector inspector=inspector();
        @SuppressWarnings("unchecked") Map<String,Object> page=inspector.inspect("list","tool",null,null,0,100);
        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)page.get("items");
        assertFalse(items.isEmpty());
        for(Map<String,Object> item:items)assertEquals(Boolean.FALSE,item.get("sourceAvailable"));
    }

    @Test void explainsCallBackedAndBuiltInToolsWithoutInventingStandaloneSource() throws Exception {
        Path root=packageWithTemplate("tool-source-provenance","FORM","description: safe");
        writeUtf8(root.resolve("config/mqhelper.yaml"),"schemaVersion: att-mqhelper/v1.2\nid: sit\nname: SIT broker\n"
                +"description: test broker\ndefaults:\n  connection: {queueManager: QM1, host: localhost, port: 1414, channel: DEV}\n"
                +"instances: [{id: primary}]\n");
        writeUtf8(root.resolve("config/config.yaml"),"schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments:\n  SIT: {}\n"
                +"mqhelpers: [config/mqhelper.yaml]\ntestcase: {root: testcase}\ntemplates: {root: templates}\ntools:\n"
                +"  lookup:\n    name: Billing Lookup\n    description: Configured call-backed lookup\n"
                +"    call: \"#{mq.sit.request(payload='safe')}\"\n    arguments: {}\n"
                +"  normalize:\n    name: Normalize\n    description: Built-in-backed virtual Tool\n"
                +"    call: \"#{upper(value='safe')}\"\n    arguments: {}\n");
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),65536,262144,false,true,"safe-package-files",
                Collections.<String>emptyList(),false,Collections.<String>emptyList(),Collections.<String>emptyList());
        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)inspector.inspect("list","tool",null,null,0,10).get("items");
        Map<String,Object> callBacked=items.stream().filter(value->"lookup".equals(value.get("logicalId"))).findFirst().orElseThrow(AssertionError::new);
        Map<String,Object> builtIn=items.stream().filter(value->"normalize".equals(value.get("logicalId"))).findFirst().orElseThrow(AssertionError::new);
        assertEquals(Boolean.TRUE,callBacked.get("sourceAvailable"));
        assertEquals("package-tool-descriptor",callBacked.get("sourceKind"));
        assertEquals("package-tool-descriptor",builtIn.get("sourceKind"));
        @SuppressWarnings("unchecked") Map<String,Object> provenance=(Map<String,Object>)callBacked.get("provenance");
        assertEquals("Default",provenance.get("toolGroupId"));assertEquals("Billing Lookup",provenance.get("toolName"));
        assertEquals("tools/lookup.yaml",provenance.get("toolConfigLocation"));
        Map<String,Object> source=inspector.inspect("source","tool",String.valueOf(callBacked.get("resourceId")),null,0,1);
        assertEquals(Boolean.TRUE,source.get("available"));
        assertEquals("tools/lookup.yaml",source.get("logicalPath"));
        assertTrue(String.valueOf(source.get("text")).contains("att-tool/v1"));
        Map<String,Object> detail=inspector.inspect("detail","tool",String.valueOf(callBacked.get("resourceId")),null,0,1);
        @SuppressWarnings("unchecked") Map<String,Object> definition=(Map<String,Object>)detail.get("definition");
        assertEquals("call",definition.get("executionKind"));assertEquals("Default",definition.get("groupId"));
        assertFalse(definition.containsKey("call"),"Safe Tool metadata never exposes provider call internals.");
    }

    @Test void groupedPackageToolShowsSourceAndGroupManifestProvenance() throws Exception {
        Path root = packageWithTemplate("grouped-tool-source", "FORM", "description: safe");
        Path folder = Files.createDirectories(root.resolve("tools/fpp"));
        writeUtf8(folder.resolve("tool-group.yaml"),
                "schemaVersion: att-tool-group/v3.0\nid: fpp\nname: FPP tools\n"
                + "description: FPP group\ntools: [invokeApi.yaml]\n");
        writeUtf8(folder.resolve("invokeApi.yaml"),
                "schemaVersion: att-tool/v1\nid: invokeApi\nname: Invoke API\n"
                + "description: Grouped package call\ncall: \"#{upper('valid')}\"\narguments: {}\n");
        try (PackageResourceInspector inspector = new PackageResourceInspector(root,
                Paths.get("config/config.yaml"), "SIT", Collections.<String>emptyList(),
                65536, 262144, false, true, "safe-package-files",
                Collections.<String>emptyList(), false, Collections.<String>emptyList(),
                Collections.<String>emptyList())) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> items = (List<Map<String, Object>>)
                    inspector.inspect("list", "tool", null, null, 0, 20).get("items");
            Map<String, Object> member = items.stream()
                    .filter(value -> "fpp.invokeApi".equals(value.get("logicalId")))
                    .findFirst().orElseThrow(AssertionError::new);
            assertEquals(Boolean.TRUE, member.get("sourceAvailable"), member.toString());
            @SuppressWarnings("unchecked")
            Map<String, Object> provenance = (Map<String, Object>) member.get("provenance");
            assertEquals("fpp", provenance.get("toolGroupId"));
            assertEquals("tools/fpp/invokeApi.yaml", provenance.get("toolConfigLocation"));
            assertEquals("tools/fpp/tool-group.yaml", provenance.get("toolGroupManifest"));
            Map<String, Object> source = inspector.inspect("source", "tool",
                    String.valueOf(member.get("resourceId")), null, 0, 1);
            assertEquals(Boolean.TRUE, source.get("available"), source.toString());
            assertEquals("tools/fpp/invokeApi.yaml", source.get("logicalPath"));
            assertTrue(String.valueOf(source.get("text")).contains("schemaVersion: att-tool/v1"));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> sourceReferences = (List<Map<String, Object>>) source.get("fileReferences");
            Map<String, Object> manifestReference = sourceReferences.stream()
                    .filter(value -> "tools/fpp/tool-group.yaml".equals(value.get("logicalPath")))
                    .findFirst().orElseThrow(AssertionError::new);
            assertEquals(Boolean.TRUE, manifestReference.get("available"));
            Map<String, Object> manifestSource = inspector.inspect("source-file", "tool",
                    String.valueOf(member.get("resourceId")), String.valueOf(manifestReference.get("referenceId")),
                    0, 1, null, "tools/fpp/invokeApi.yaml");
            assertEquals(Boolean.TRUE, manifestSource.get("available"), manifestSource.toString());
            assertEquals("tools/fpp/tool-group.yaml", manifestSource.get("logicalPath"));
            assertTrue(String.valueOf(manifestSource.get("text")).contains("tools: [invokeApi.yaml]"));
        }
    }

    @Test void groupedPackageToolManifestReferenceHonorsPackageSourceAllowlist() throws Exception {
        Path root = packageWithTemplate("grouped-tool-source-policy", "FORM", "description: safe");
        Path folder = Files.createDirectories(root.resolve("tools/fpp"));
        writeUtf8(folder.resolve("tool-group.yaml"),
                "schemaVersion: att-tool-group/v3.0\nid: fpp\nname: FPP tools\n"
                + "description: FPP group\ntools: [invokeApi.yaml]\n");
        writeUtf8(folder.resolve("invokeApi.yaml"),
                "schemaVersion: att-tool/v1\nid: invokeApi\nname: Invoke API\n"
                + "description: Grouped package call\ncall: \"#{upper('valid')}\"\narguments: {}\n");
        try (PackageResourceInspector inspector = new PackageResourceInspector(root,
                Paths.get("config/config.yaml"), "SIT", Collections.singletonList("tools/fpp/invokeApi.yaml"),
                65536, 262144, false, true, "allowlist-only", Collections.<String>emptyList(), false,
                Collections.<String>emptyList(), Collections.<String>emptyList())) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> items = (List<Map<String, Object>>) inspector.inspect("list", "tool", null, null, 0, 20).get("items");
            Map<String, Object> member = items.stream()
                    .filter(value -> "fpp.invokeApi".equals(value.get("logicalId")))
                    .findFirst().orElseThrow(AssertionError::new);
            Map<String, Object> source = inspector.inspect("source", "tool",
                    String.valueOf(member.get("resourceId")), null, 0, 1);
            assertEquals(Boolean.TRUE, source.get("available"), source.toString());
            assertEquals(Boolean.TRUE, source.get("fileReferencesUnavailable"));
            @SuppressWarnings("unchecked") List<Map<String, Object>> references = (List<Map<String, Object>>) source.get("fileReferences");
            assertTrue(references.isEmpty(), "A denied Group manifest must not be exposed as a navigable reference.");
            byte[] seed = (String.valueOf(member.get("resourceId")) + "\u0000tools/fpp/tool-group.yaml")
                    .getBytes(StandardCharsets.UTF_8);
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(seed);
            StringBuilder forged = new StringBuilder();
            for (byte value : digest) forged.append(String.format("%02x", value & 255));
            String forgedReference = forged.toString();
            assertThrows(PackageResourceInspector.ResourceNotFoundException.class,
                    () -> inspector.inspect("source-file", "tool", String.valueOf(member.get("resourceId")),
                            forgedReference, 0, 1, null, "tools/fpp/invokeApi.yaml"));
        }
    }

    @Test void readsToolScriptOnlyWhenItsPackageRelativePathIsAllowlisted() throws Exception {
        Path root=Paths.get("").toRealPath().resolve("packages/default");
        Path config=Paths.get("").toRealPath().resolve("config/config.yaml");
        PackageResourceInspector inspector=new PackageResourceInspector(root,config,"SIT",
                Collections.singletonList("tools/tool_group_dispatch.sh"),65536,262144,false,true,
                "safe-package-files",Collections.<String>emptyList(),false,
                Collections.<String>emptyList(),Collections.<String>emptyList());
        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)inspector.inspect("list","tool",null,null,0,100).get("items");
        Map<String,Object> permitted=items.stream().filter(item->Boolean.TRUE.equals(item.get("sourceAvailable"))).findFirst().get();
        Map<String,Object> source=inspector.inspect("source","tool",String.valueOf(permitted.get("resourceId")),null,0,1);
        assertEquals(Boolean.TRUE,source.get("available"));assertEquals("yaml",source.get("format"));
        assertTrue(String.valueOf(source.get("logicalPath")).matches("tools/(?:[^/]+\\.yaml|[^/]+/[^/]+\\.yaml)"));
        assertFalse(String.valueOf(source.get("text")).contains(root.toString()));
    }

    @Test void opensNestedPackageToolScriptsByDefaultForRelativeAndAbsoluteCommands() throws Exception {
        Path root=packageWithTemplate("default-tool-source","FORM","description: safe");
        Path script=Files.createDirectories(root.resolve("tools/mq")).resolve("檢查佇列.sh");
        writeUtf8(script,"#!/bin/sh\n# café\necho safe\n");
        String config="schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments:\n  SIT: {}\n"
                +"testcase:\n  root: testcase\ntemplates:\n  root: templates\ntools:\n"
                +"  relative:\n    name: Relative script\n    description: Relative test script\n    command: [bash, 'tools/mq/檢查佇列.sh']\n    stdoutFormat: text\n    arguments: {}\n"
                +"  absolute:\n    name: Absolute script\n    description: Absolute test script\n    command: [bash, '"+script.toString()+"']\n    stdoutFormat: text\n    arguments: {}\n";
        writeUtf8(root.resolve("config/config.yaml"),config);
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),Collections.<String>emptyList(),Collections.<String>emptyList(),
                65536,262144,false,true,"safe-package-files",Collections.<String>emptyList(),false,
                Collections.<String>emptyList(),Collections.<String>emptyList());
        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)inspector.inspect("list","tool",null,null,0,10).get("items");
        assertEquals(2,items.size());
        for(Map<String,Object> item:items) {
            assertEquals(Boolean.TRUE,item.get("sourceAvailable"),item.toString());
            Map<String,Object> source=inspector.inspect("source","tool",String.valueOf(item.get("resourceId")),null,0,1);
            assertEquals(Boolean.TRUE,source.get("available"),source.toString());
            assertTrue(String.valueOf(source.get("logicalPath")).matches("tools/(relative|absolute)\\.yaml"));
            assertEquals("yaml",source.get("format"));
            assertTrue(String.valueOf(source.get("text")).contains("att-tool/v1"));
            assertFalse(source.toString().contains(root.toString()));
        }
    }

    @Test void requiresAnExactExternalScriptAllowlistAndNeverReturnsItsFilesystemPath() throws Exception {
        Path root=packageWithTemplate("external-tool-source","FORM","description: safe");
        Path externalRoot=Files.createDirectories(temp.resolve("external-tool-root"));
        Path script=Files.createDirectories(externalRoot.resolve("mq")).resolve("check-queue.sh");writeUtf8(script,"#!/bin/sh\necho external\n");
        writeUtf8(root.resolve("config/config.yaml"),"schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments:\n  SIT: {}\n"
                +"testcase:\n  root: testcase\ntemplates:\n  root: templates\ntools:\n  queue:\n    name: External queue script\n"
                +"    description: External queue test script\n    command: [bash, '"+script.toString()+"']\n    stdoutFormat: text\n    arguments: {}\n");
        PackageResourceInspector denied=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),Collections.<String>emptyList(),Collections.singletonList(externalRoot.toString()),
                65536,262144,false,true,"safe-package-files",Collections.<String>emptyList(),false,
                Collections.<String>emptyList(),Collections.<String>emptyList());
        @SuppressWarnings("unchecked") Map<String,Object> deniedItem=((List<Map<String,Object>>)denied.inspect("list","tool",null,null,0,10).get("items")).get(0);
        assertEquals(Boolean.TRUE,deniedItem.get("sourceAvailable"));
        assertEquals("package-tool-descriptor",deniedItem.get("sourceKind"));
        Map<String,Object> deniedSource=denied.inspect("source","tool",String.valueOf(deniedItem.get("resourceId")),null,0,1);
        assertEquals(Boolean.TRUE,deniedSource.get("available"));
        assertEquals("tools/queue.yaml",deniedSource.get("logicalPath"));
        assertFalse(deniedItem.toString().contains(script.toString()));
        PackageResourceInspector allowed=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),Collections.singletonList(script.toRealPath().toString()),Collections.singletonList(externalRoot.toRealPath().toString()),
                65536,262144,false,true,"safe-package-files",Collections.<String>emptyList(),false,
                Collections.<String>emptyList(),Collections.<String>emptyList());
        @SuppressWarnings("unchecked") Map<String,Object> allowedItem=((List<Map<String,Object>>)allowed.inspect("list","tool",null,null,0,10).get("items")).get(0);
        assertEquals(Boolean.TRUE,allowedItem.get("sourceAvailable"));
        Map<String,Object> source=allowed.inspect("source","tool",String.valueOf(allowedItem.get("resourceId")),null,0,1);
        assertEquals(Boolean.TRUE,source.get("available"));assertEquals("yaml",source.get("format"));
        assertEquals("tools/queue.yaml",source.get("logicalPath"));
        assertFalse(source.toString().contains("echo external"),"External script contents are not returned with Tool descriptor source.");
        Files.delete(script);
        Map<String,Object> missing=allowed.inspect("source","tool",String.valueOf(allowedItem.get("resourceId")),null,0,1);
        assertEquals(Boolean.TRUE,missing.get("available"));
        assertEquals("tools/queue.yaml",missing.get("logicalPath"));
    }

    @Test void appliesDenyGlobsToCanonicalExternalRootRelativePathsBeforeAliasing() throws Exception {
        Path root=packageWithTemplate("external-source-deny-globs","FORM","description: safe");
        Path externalRoot=Files.createDirectories(temp.resolve("external-source-deny-root"));
        Path privateScript=Files.createDirectories(externalRoot.resolve("private")).resolve("check.sh");
        Path allowedScript=Files.createDirectories(externalRoot.resolve("mq")).resolve("check-queue.sh");
        writeUtf8(privateScript,"#!/bin/sh\necho private\n");
        writeUtf8(allowedScript,"#!/bin/sh\necho allowed\n");
        writeUtf8(root.resolve("config/config.yaml"),"schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments:\n  SIT: {}\n"
                +"testcase:\n  root: testcase\ntemplates:\n  root: templates\ntools:\n"
                +"  privateCheck:\n    name: Private external script\n    description: Deny glob regression\n    command: [bash, '"+privateScript.toString()+"']\n    stdoutFormat: text\n    arguments: {}\n"
                +"  mqCheck:\n    name: Allowed external script\n    description: Deny glob regression\n    command: [bash, '"+allowedScript.toString()+"']\n    stdoutFormat: text\n    arguments: {}\n");
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),java.util.Arrays.asList(privateScript.toRealPath().toString(),allowedScript.toRealPath().toString()),
                Collections.singletonList(externalRoot.toRealPath().toString()),65536,262144,false,true,"safe-package-files",
                Collections.singletonList("**/private/**"),false,Collections.<String>emptyList(),Collections.<String>emptyList());
        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)inspector.inspect("list","tool",null,null,0,10).get("items");
        Map<String,Object> denied=items.stream().filter(item->"Private external script".equals(item.get("name"))).findFirst().get();
        assertEquals(Boolean.TRUE,denied.get("sourceAvailable"),denied.toString());
        assertEquals("package-tool-descriptor",denied.get("sourceKind"),denied.toString());
        Map<String,Object> deniedSource=inspector.inspect("source","tool",String.valueOf(denied.get("resourceId")),null,0,1);
        assertEquals(Boolean.TRUE,deniedSource.get("available"),deniedSource.toString());
        assertEquals("tools/privateCheck.yaml",deniedSource.get("logicalPath"));
        assertFalse(denied.toString().contains(externalRoot.toString()));
        assertFalse(deniedSource.toString().contains(externalRoot.toString()));

        Map<String,Object> allowed=items.stream().filter(item->"Allowed external script".equals(item.get("name"))).findFirst().get();
        assertEquals(Boolean.TRUE,allowed.get("sourceAvailable"),allowed.toString());
        Map<String,Object> allowedSource=inspector.inspect("source","tool",String.valueOf(allowed.get("resourceId")),null,0,1);
        assertEquals(Boolean.TRUE,allowedSource.get("available"),allowedSource.toString());
        assertEquals("tools/mqCheck.yaml",allowedSource.get("logicalPath"));
        assertFalse(String.valueOf(allowedSource.get("text")).contains("echo allowed"));
        assertFalse(allowedSource.toString().contains(externalRoot.toString()));
    }

    @Test void rejectsPackageAndExternalSymlinkEscapesForToolSource() throws Exception {
        Path root=packageWithTemplate("tool-source-symlink-escape","FORM","description: safe");
        Path external=Files.createDirectories(temp.resolve("symlink-external"));Path secret=writeUtf8(external.resolve("private.sh"),"echo private\n");
        Path packageLink=root.resolve("tools-link.sh");Path approvedRoot=Files.createDirectories(temp.resolve("symlink-approved-root"));
        Path externalLink=approvedRoot.resolve("alias.sh");
        try {Files.createSymbolicLink(packageLink,secret);Files.createSymbolicLink(externalLink,secret);}
        catch(UnsupportedOperationException|java.io.IOException|SecurityException unavailable){org.junit.jupiter.api.Assumptions.abort("Symbolic links are unavailable in this test environment");}
        writeUtf8(root.resolve("config/config.yaml"),"schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments:\n  SIT: {}\n"
                +"testcase:\n  root: testcase\ntemplates:\n  root: templates\ntools:\n  packageEscape:\n    name: Package symlink\n    description: Package symlink escape\n    command: [bash, '"+packageLink.toString()+"']\n    stdoutFormat: text\n    arguments: {}\n"
                +"  externalEscape:\n    name: External symlink\n    description: External symlink escape\n    command: [bash, '"+externalLink.toString()+"']\n    stdoutFormat: text\n    arguments: {}\n");
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),Collections.singletonList(secret.toRealPath().toString()),Collections.singletonList(approvedRoot.toRealPath().toString()),
                65536,262144,false,true,"safe-package-files",Collections.<String>emptyList(),false,
                Collections.<String>emptyList(),Collections.<String>emptyList());
        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)inspector.inspect("list","tool",null,null,0,10).get("items");
        assertEquals(2,items.size());
        for(Map<String,Object> item:items){
            assertEquals(Boolean.TRUE,item.get("sourceAvailable"));
            assertEquals("package-tool-descriptor",item.get("sourceKind"));
        }
        assertFalse(items.toString().contains(secret.toString()));
    }

    @Test void navigatesNestedPackageLocalFileReferencesWithoutPerFileAllowlistEntries() throws Exception {
        Path root=packageWithTemplate("default-reference-source","SOURCE","description: nested source reference");
        Path payload=Files.createDirectories(root.resolve("templates/SOURCE/payload"));
        writeUtf8(payload.resolve("request.xml"),"<request>&{./nested.sql}</request>\n");
        writeUtf8(payload.resolve("nested.sql"),"select 'café';\n");
        writeUtf8(root.resolve("templates/SOURCE/template.yaml"),"schemaVersion: att-template/v3.6\nname: SOURCE\ndescription: nested source reference\n"
                +"actions:\n  note:\n    type: log\n    message: '&{./payload/request.xml}'\n");
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),Collections.<String>emptyList(),Collections.<String>emptyList(),
                65536,262144,false,true,"safe-package-files",Collections.<String>emptyList(),false,
                Collections.<String>emptyList(),Collections.<String>emptyList());
        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)inspector.inspect("list","template",null,null,0,10).get("items");
        Map<String,Object> template=items.get(0);String resourceId=String.valueOf(template.get("resourceId"));
        Map<String,Object> source=inspector.inspect("source","template",resourceId,null,0,1);
        assertEquals(Boolean.TRUE,source.get("available"),source.toString());
        @SuppressWarnings("unchecked") List<Map<String,Object>> firstReferences=(List<Map<String,Object>>)source.get("fileReferences");
        assertTrue(firstReferences.stream().anyMatch(ref->"templates/SOURCE/payload/request.xml".equals(ref.get("logicalPath"))),source.toString());
        String firstId=String.valueOf(firstReferences.stream().filter(ref->"templates/SOURCE/payload/request.xml".equals(ref.get("logicalPath"))).findFirst().get().get("referenceId"));
        Map<String,Object> firstFile=inspector.inspect("source-file","template",resourceId,firstId,0,1,null,null);
        assertEquals(Boolean.TRUE,firstFile.get("available"));assertEquals("text",firstFile.get("format"));
        @SuppressWarnings("unchecked") List<Map<String,Object>> nested=(List<Map<String,Object>>)firstFile.get("fileReferences");
        assertTrue(nested.stream().anyMatch(ref->"templates/SOURCE/payload/nested.sql".equals(ref.get("logicalPath"))));
        String nestedId=String.valueOf(nested.stream().filter(ref->"templates/SOURCE/payload/nested.sql".equals(ref.get("logicalPath"))).findFirst().get().get("referenceId"));
        Map<String,Object> nestedFile=inspector.inspect("source-file","template",resourceId,nestedId,0,1,null,"templates/SOURCE/payload/request.xml");
        assertEquals(Boolean.TRUE,nestedFile.get("available"));assertEquals("text",nestedFile.get("format"));
        assertTrue(String.valueOf(nestedFile.get("text")).contains("café"));
        assertThrows(PackageResourceInspector.ResourceNotFoundException.class,
                ()->inspector.inspectAuthoringSourceFile("template",resourceId,nestedId,"templates/SOURCE/payload/request.xml"),
                "Linked file text cannot create another owner authoring-source grant");
        Map<String,Object> rawFile=inspector.inspectAuthoringSourceFile("template",resourceId,firstId,null);
        assertEquals("<request>&{./nested.sql}</request>\n",rawFile.get("text"),"Owner source must preserve exact referenced-file bytes");
    }

    @Test void authoringFileSourcesFollowTypedValuesAndEvidenceCallsButNotMetadataOrLinkedFiles() throws Exception {
        Path root=packageWithTemplate("authoring-action-reference-origin","FORM","description: source origin test");
        Path shared=Files.createDirectories(root.resolve("templates/shared"));
        writeUtf8(shared.resolve("allowed.txt"),"direct Action source");
        writeUtf8(shared.resolve("description-only.txt"),"description source\n");
        writeUtf8(shared.resolve("nested-map.txt"),"nested Action map value source\n");
        writeUtf8(shared.resolve("nested-list.txt"),"nested Action list value source\n");
        writeUtf8(shared.resolve("collector-call.txt"),"evidence collector call source\n");
        writeUtf8(shared.resolve("unrelated-metadata.txt"),"unrelated metadata source\n");
        writeUtf8(shared.resolve("collector-metadata.txt"),"collector metadata source\n");
        writeUtf8(shared.resolve("collector-extension-metadata.txt"),"collector extension metadata source\n");
        writeUtf8(shared.resolve("linked-only.txt"),"nested linked-file source\n");
        Path template=root.resolve("templates/FORM/template.yaml");
        writeUtf8(template,"schemaVersion: att-template/v3.6\nname: FORM\n"
                +"description: '&{../shared/description-only.txt}'\n"
                +"actions:\n  direct:\n    type: log\n    message: '&{../shared/allowed.txt}'\n"
                +"    value:\n      nested: '&{../shared/nested-map.txt}'\n"
                +"      list:\n        - '&{../shared/nested-list.txt}'\n"
                +"    x-note:\n      nested: '&{../shared/unrelated-metadata.txt}'\n"
                +"  callPayment:\n    type: tool\n    call: '#{echo()}'\n    evidence:\n      appLog:\n"
                +"        call: '&{../shared/collector-call.txt}'\n        x-note: '&{../shared/collector-metadata.txt}'\n"
                +"      x-audit:\n        call: '&{../shared/collector-extension-metadata.txt}'\n"
                +"  linked:\n    type: assign\n    name: linked\n    expression: '&{../shared/linked.txt}'\n");
        writeUtf8(shared.resolve("linked.txt"),"&{./linked-only.txt}\n");
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),Collections.<String>emptyList(),Collections.<String>emptyList(),
                65536,262144,false,true,"safe-package-files",Collections.<String>emptyList(),false,
                Collections.<String>emptyList(),Collections.<String>emptyList());
        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)inspector.inspect("list","template",null,null,0,10).get("items");
        String resourceId=String.valueOf(items.get(0).get("resourceId"));
        Map<String,Object> source=inspector.inspect("source","template",resourceId,null,0,1);
        @SuppressWarnings("unchecked") List<Map<String,Object>> references=(List<Map<String,Object>>)source.get("fileReferences");
        Map<String,Object> allowed=references.stream().filter(item->"templates/shared/allowed.txt".equals(item.get("logicalPath")))
                .findFirst().orElseThrow(()->new AssertionError(source.toString()));
        assertEquals("direct Action source",inspector.inspectAuthoringSourceFile("template",resourceId,
                String.valueOf(allowed.get("referenceId")),null).get("text"));
        for(String allowedPath:Arrays.asList("templates/shared/nested-map.txt","templates/shared/nested-list.txt",
                "templates/shared/collector-call.txt")) {
            Map<String,Object> nestedAllowed=references.stream().filter(item->allowedPath.equals(item.get("logicalPath")))
                    .findFirst().orElseThrow(()->new AssertionError(source.toString()));
            assertTrue(String.valueOf(inspector.inspectAuthoringSourceFile("template",resourceId,
                    String.valueOf(nestedAllowed.get("referenceId")),null).get("text")).contains("source"),allowedPath);
        }
        for(String deniedPath:Arrays.asList("templates/shared/description-only.txt","templates/shared/unrelated-metadata.txt",
                "templates/shared/collector-metadata.txt","templates/shared/collector-extension-metadata.txt")) {
            Map<String,Object> denied=references.stream().filter(item->deniedPath.equals(item.get("logicalPath")))
                    .findFirst().orElseThrow(()->new AssertionError(source.toString()));
            assertThrows(PackageResourceInspector.ResourceNotFoundException.class,
                    ()->inspector.inspectAuthoringSourceFile("template",resourceId,String.valueOf(denied.get("referenceId")),null),deniedPath);
        }

        Map<String,Object> linked=references.stream().filter(item->"templates/shared/linked.txt".equals(item.get("logicalPath")))
                .findFirst().orElseThrow(()->new AssertionError(source.toString()));
        Map<String,Object> linkedView=inspector.inspect("source-file","template",resourceId,
                String.valueOf(linked.get("referenceId")),0,1,null,null);
        @SuppressWarnings("unchecked") List<Map<String,Object>> linkedReferences=(List<Map<String,Object>>)linkedView.get("fileReferences");
        Map<String,Object> nested=linkedReferences.stream().filter(item->"templates/shared/linked-only.txt".equals(item.get("logicalPath")))
                .findFirst().orElseThrow(()->new AssertionError(linkedView.toString()));
        assertThrows(PackageResourceInspector.ResourceNotFoundException.class,
                ()->inspector.inspectAuthoringSourceFile("template",resourceId,String.valueOf(nested.get("referenceId")),
                        "templates/shared/linked.txt"));
    }

    @Test void ownerAuthoringSourceFailsClosedForClassifiedAndConfiguredPackageFields() throws Exception {
        Path root=packageWithTemplate("authoring-source-secret-gate","FORM","description: source secret gate");
        Path template=root.resolve("templates/FORM/template.yaml");
        writeUtf8(template,"schemaVersion: att-template/v3.6\nname: FORM\ndescription: source secret gate\nactions:\n"
                +"  note:\n    type: log\n    message: custom-template-canary\n");
        Path flow=Files.createDirectories(root.resolve("templates/flows/private-flow")).resolve("flow.yaml");
        writeUtf8(flow,"schemaVersion: att-flow/v3.6\nid: private-flow.v1\nname: Private flow\ndescription: private flow\nactions:\n"
                +"  note:\n    type: log\n    message: custom-flow-canary\n");
        Files.createDirectories(root.resolve("load"));
        writeUtf8(root.resolve("load/private.yaml"),"schemaVersion: att-load/v1.6\ncustomPayload: custom-load-canary\n");
        writeUtf8(root.resolve("package.yaml"),"schemaVersion: att-package/v1\n");
        Files.createDirectories(root.resolve("templates/shared"));
        writeUtf8(root.resolve("templates/shared/private.txt"),"classification: secret\nvalue: classified-file-canary\n");
        writeUtf8(root.resolve("templates/FORM/template.yaml"),"schemaVersion: att-template/v3.6\nname: FORM\ndescription: source secret gate\nactions:\n"
                +"  note:\n    type: log\n    message: '&{../shared/private.txt}'\n");
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),65536,262144,false,true,"safe-package-files",Collections.<String>emptyList(),
                false,Arrays.asList("actions.note.message","schemaVersion"),Collections.singletonList("^customPayload$"));
        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)inspector.inspect("list","template",null,null,0,10).get("items");
        assertThrows(PackageResourceInspector.ResourceNotFoundException.class,
                ()->inspector.inspectAuthoringResourceSource("template",String.valueOf(items.get(0).get("resourceId"))));
        @SuppressWarnings("unchecked") List<Map<String,Object>> flows=(List<Map<String,Object>>)inspector.inspect("list","flow",null,null,0,10).get("items");
        assertEquals(1,flows.size());
        assertThrows(PackageResourceInspector.ResourceNotFoundException.class,
                ()->inspector.inspectAuthoringResourceSource("flow",String.valueOf(flows.get(0).get("resourceId"))));
        assertThrows(PackageResourceInspector.ResourceNotFoundException.class,
                ()->inspector.inspectAuthoringLoadSource("load/private.yaml"));
        assertThrows(PackageResourceInspector.ResourceNotFoundException.class,inspector::inspectAuthoringManifestSource);

        PackageResourceInspector classifiedFileInspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),65536,262144,false,true,"safe-package-files",Collections.<String>emptyList(),
                false,Collections.singletonList("schemaVersion"),Collections.<String>emptyList());
        @SuppressWarnings("unchecked") List<Map<String,Object>> fileItems=(List<Map<String,Object>>)classifiedFileInspector
                .inspect("list","template",null,null,0,10).get("items");
        String fileResourceId=String.valueOf(fileItems.get(0).get("resourceId"));
        Map<String,Object> source=classifiedFileInspector.inspect("source","template",fileResourceId,null,0,1);
        assertEquals(Boolean.TRUE,source.get("available"),source.toString());
        @SuppressWarnings("unchecked") List<Map<String,Object>> references=(List<Map<String,Object>>)source.get("fileReferences");
        Map<String,Object> file=references.stream().filter(item->"templates/shared/private.txt".equals(item.get("logicalPath")))
                .findFirst().orElseThrow(()->new AssertionError(source.toString()));
        assertThrows(PackageResourceInspector.ResourceNotFoundException.class,
                ()->classifiedFileInspector.inspectAuthoringSourceFile("template",fileResourceId,
                        String.valueOf(file.get("referenceId")),null));
    }

    @Test void discoversActionFileReferencesFromTemplateAndFlowOriginsWithoutEvaluatingExpressions() throws Exception {
        Path root=packageWithTemplate("source-expression-origins","FORM","description: safe source reference test");
        Path templateDir=root.resolve("templates/FORM");
        writeUtf8(templateDir.resolve("request.xml"),"<request>${EXEC.INPUT.account} #{notEvaluated()}</request>\n");
        writeUtf8(templateDir.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: FORM\ndescription: safe\nactions:\n"
                +"  inspect:\n    type: log\n    message: '&{./request.xml}'\n");
        Path flowDir=Files.createDirectories(root.resolve("templates/flows/payment"));
        Path retryDir=Files.createDirectories(root.resolve("templates/flows/retry"));
        Path shared=Files.createDirectories(root.resolve("templates/flows/shared"));
        writeUtf8(shared.resolve("AFT19222.xml"),"<request>shared safe source</request>\n");
        writeUtf8(flowDir.resolve("flow.yaml"),"schemaVersion: att-flow/v3.6\nid: checkout-flow.v1\nname: Checkout\ndescription: Checkout source references\nactions:\n"
                +"  inspect:\n    type: log\n    message: '#{call(&{../shared/AFT19222.xml})}'\n");
        writeUtf8(retryDir.resolve("flow.yaml"),"schemaVersion: att-flow/v3.6\nid: retry-flow.v1\nname: Retry\ndescription: Retry source references\nactions:\n"
                +"  inspect:\n    type: log\n    message: '&{../shared/AFT19222.xml}'\n");
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),65536,262144,false,true,"safe-package-files",
                Collections.<String>emptyList(),false,Collections.<String>emptyList(),Collections.<String>emptyList());

        @SuppressWarnings("unchecked") List<Map<String,Object>> templates=(List<Map<String,Object>>)inspector.inspect("list","template",null,null,0,20).get("items");
        String templateId=String.valueOf(templates.get(0).get("resourceId"));
        Map<String,Object> templateSource=inspector.inspect("source","template",templateId,null,0,1);
        @SuppressWarnings("unchecked") List<Map<String,Object>> templateReferences=(List<Map<String,Object>>)templateSource.get("fileReferences");
        Map<String,Object> templateReference=templateReferences.stream().filter(item->"templates/FORM/request.xml".equals(item.get("logicalPath")))
                .findFirst().orElseThrow(AssertionError::new);
        Map<String,Object> templateFile=inspector.inspect("source-file","template",templateId,String.valueOf(templateReference.get("referenceId")),0,1);
        assertEquals("templates/FORM/request.xml",templateFile.get("logicalPath"));
        assertTrue(String.valueOf(templateFile.get("text")).contains("${EXEC.INPUT.account} #{notEvaluated()}")
                ,"safe inspection must return literal file text without evaluating expressions");

        @SuppressWarnings("unchecked") List<Map<String,Object>> flows=(List<Map<String,Object>>)inspector.inspect("list","flow",null,null,0,20).get("items");
        assertEquals(2,flows.size());
        List<String> referenceIds=new java.util.ArrayList<String>();
        for(Map<String,Object> flow:flows) {
            Map<String,Object> flowSource=inspector.inspect("source","flow",String.valueOf(flow.get("resourceId")),null,0,1);
            @SuppressWarnings("unchecked") List<Map<String,Object>> flowReferences=(List<Map<String,Object>>)flowSource.get("fileReferences");
            Map<String,Object> flowReference=flowReferences.stream().filter(item->"templates/flows/shared/AFT19222.xml".equals(item.get("logicalPath")))
                    .findFirst().orElseThrow(()->new AssertionError(flowSource.toString()));
            referenceIds.add(String.valueOf(flowReference.get("referenceId")));
            Map<String,Object> flowFile=inspector.inspect("source-file","flow",String.valueOf(flow.get("resourceId")),String.valueOf(flowReference.get("referenceId")),0,1);
            assertTrue(String.valueOf(flowFile.get("text")).contains("shared safe source"));
        }
        assertNotEquals(referenceIds.get(0),referenceIds.get(1),"Each Flow receives a distinct opaque token for its own reachable reference");
    }

    @Test void reportsAllowlistBlockedActionFileReferencesWithoutExposingThemAsLinks() throws Exception {
        Path root=packageWithTemplate("source-reference-allowlist-policy","POLICY","description: safe source policy test");
        Path templateDir=root.resolve("templates/POLICY");
        writeUtf8(templateDir.resolve("allowed.txt"),"allowed source payload\n");
        writeUtf8(templateDir.resolve("blocked.txt"),"must not be loaded by source inspection\n");
        writeUtf8(templateDir.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: POLICY\ndescription: safe\nactions:\n"
                +"  inspectAllowed:\n    type: log\n    message: '&{./allowed.txt}'\n"
                +"  inspectBlocked:\n    type: log\n    message: '&{./blocked.txt}'\n");
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Arrays.asList("templates/POLICY/template.yaml","templates/POLICY/allowed.txt"),65536,262144,
                false,true,"allowlist-only",Collections.<String>emptyList(),false,
                Collections.<String>emptyList(),Collections.<String>emptyList());
        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)inspector.inspect("list","template",null,null,0,10).get("items");
        Map<String,Object> source=inspector.inspect("source","template",String.valueOf(items.get(0).get("resourceId")),null,0,1);
        assertEquals(Boolean.TRUE,source.get("available"),source.toString());
        assertEquals(Boolean.TRUE,source.get("fileReferencesUnavailable"),source.toString());
        @SuppressWarnings("unchecked") List<Map<String,Object>> references=(List<Map<String,Object>>)source.get("fileReferences");
        assertEquals(1,references.size(),source.toString());
        assertEquals("templates/POLICY/allowed.txt",references.get(0).get("logicalPath"));
        assertTrue(String.valueOf(source.get("text")).contains("&{./blocked.txt}"),"The safe source projection keeps the authored locator literal.");
        assertFalse(source.toString().contains("must not be loaded"),"Blocked file contents must not enter the source response.");
        Map<String,Object> opened=inspector.inspect("source-file","template",String.valueOf(items.get(0).get("resourceId")),
                String.valueOf(references.get(0).get("referenceId")),0,1);
        assertEquals("templates/POLICY/allowed.txt",opened.get("logicalPath"));
        assertTrue(String.valueOf(opened.get("text")).contains("allowed source payload"));
    }

    @Test void marksAllowlistedBinaryToolSourceUnavailableWithAStableReason() throws Exception {
        Path root=packageWithTemplate("binary-tool-source","FORM","description: safe");
        Path script=Files.createDirectories(root.resolve("tools")).resolve("binary.sh");
        byte[] prefix="#!/bin/sh\necho safe\n# ".getBytes(StandardCharsets.UTF_8);
        byte[] binary=java.util.Arrays.copyOf(prefix,prefix.length+1);binary[prefix.length]=(byte)0xff;Files.write(script,binary);
        writeUtf8(root.resolve("config/config.yaml"),"schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments:\n  SIT: {}\n"
                +"testcase:\n  root: testcase\ntemplates:\n  root: templates\ntools:\n  binary:\n    name: Binary script\n    description: Binary source test\n"
                +"    command: [tools/binary.sh]\n    stdoutFormat: text\n    arguments: {}\n");
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.singletonList("tools/binary.sh"),65536,262144,false,true,"safe-package-files",
                Collections.<String>emptyList(),false,Collections.<String>emptyList(),Collections.<String>emptyList());
        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)inspector.inspect("list","tool",null,null,0,10).get("items");
        Map<String,Object> item=items.stream().filter(value->"binary".equals(value.get("logicalId"))).findFirst()
                .orElseThrow(()->new AssertionError("binary Tool should be indexed"));
        assertEquals(Boolean.TRUE,item.get("sourceAvailable"));
        assertEquals("package-tool-descriptor",item.get("sourceKind"));
        Map<String,Object> source=inspector.inspect("source","tool",String.valueOf(item.get("resourceId")),null,0,1);
        assertEquals(Boolean.TRUE,source.get("available"));
        assertEquals("tools/binary.yaml",source.get("logicalPath"));
        assertFalse(source.toString().contains("0xff"));
    }

    @Test void manifestSourceUsesExistingVisibilityAndStructuredRedactionWithoutExposingOtherUnlinkedFiles() throws Exception {
        Path root=packageWithTemplate("manifest-source","SOURCE","description: harmless");
        writeUtf8(root.resolve("package.yaml"),"schemaVersion: att-package/v1\nmetadata: {name: Visible, description: private-description}\n");
        writeUtf8(root.resolve("notes.yaml"),"message: private-note\n");
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                java.util.Arrays.asList("package.yaml","notes.yaml"),65536,262144,false,true,"allowlist-only",
                Collections.<String>emptyList(),true,Collections.singletonList("metadata.description"),Collections.<String>emptyList());
        Map<String,Object> source=inspector.inspectPackageFileSource("package.yaml",null);
        assertEquals(Boolean.TRUE,source.get("available"),source.toString());
        assertEquals(Boolean.TRUE,source.get("redacted"),source.toString());
        assertFalse(source.toString().contains("private-description"));assertTrue(source.toString().contains("Visible"));
        assertEquals("forbidden",inspector.inspectPackageFileSource("notes.yaml",null).get("reason"));
        PackageResourceInspector disabled=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.singletonList("package.yaml"),65536,262144,false,false,"allowlist-only",Collections.<String>emptyList(),true,
                Collections.<String>emptyList(),Collections.<String>emptyList());
        assertFalse(Boolean.TRUE.equals(disabled.inspectPackageFileSource("package.yaml",null).get("available")));
    }

    @Test void resolvesDescriptorRelativeConfigurationSourcesAndEnforcesVisibilityLimits() throws Exception {
        Path root=packageWithTemplate("configuration-file-source", "SOURCE", "description: harmless");
        Path source=Files.createDirectories(root.resolve("config/queries")).resolve("lookup.sql");
        writeUtf8(source, "select '${vars.account}' as account; -- cafe\u00e9 &{./result.json}\npassword=top-secret Bearer abc123\n");
        writeUtf8(root.resolve("config/queries/result.json"), "{\"status\":\"${EXEC.RESULT.status}\"}");
        Path large=source.resolveSibling("large.yaml");
        writeUtf8(large, "0123456789abcdef-more-than-limit\n");
        String origin="templates/SOURCE/template.yaml";
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                java.util.Arrays.asList(origin,"config/queries/lookup.sql","config/queries/result.json","config/queries/large.yaml"),65536,262144);

        Map<String,Object> result=inspector.inspectPackageFileSource("config/queries/lookup.sql",null);
        assertEquals(Boolean.TRUE,result.get("available"),result.toString());
        assertEquals("config/queries/lookup.sql",result.get("logicalPath"));
        assertEquals("sql",result.get("format"));
        assertTrue(String.valueOf(result.get("text")).contains("${vars.account}"));
        assertTrue(String.valueOf(result.get("text")).contains("cafe\u00e9"));
        assertFalse(String.valueOf(result.get("text")).contains("top-secret"));
        assertFalse(String.valueOf(result.get("text")).contains("abc123"));
        assertEquals(Boolean.TRUE,result.get("redacted"));
        @SuppressWarnings("unchecked") List<Map<String,Object>> fileReferences=(List<Map<String,Object>>)result.get("fileReferences");
        assertTrue(fileReferences.stream().anyMatch(item->"config/queries/result.json".equals(item.get("logicalPath"))),result.toString());
        assertTrue(String.valueOf(fileReferences.get(0).get("referenceId")).matches("[0-9a-f]{64}"));
        Map<String,Object> referenced=inspector.inspectPackageFileSource("./result.json","config/queries/lookup.sql","server-verified");
        assertEquals(Boolean.TRUE,referenced.get("available"));
        assertTrue(String.valueOf(referenced.get("text")).contains("${EXEC.RESULT.status}"));

        Map<String,Object> oversized=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                java.util.Arrays.asList(origin,"config/queries/lookup.sql","config/queries/result.json","config/queries/large.yaml"),16,262144)
                .inspectPackageFileSource("config/queries/large.yaml",null);
        assertEquals(Boolean.FALSE,oversized.get("available"));
        assertEquals("size-limit",oversized.get("reason"));
        Map<String,Object> denied=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),65536,262144).inspectPackageFileSource("config/queries/lookup.sql",null);
        assertEquals(Boolean.FALSE,denied.get("available"));
        assertEquals("not-allowlisted",denied.get("reason"));
        Map<String,Object> denylisted=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                java.util.Arrays.asList(origin,"config/queries/lookup.sql","config/queries/result.json"),65536,262144,
                false,true,"safe-package-files",Collections.singletonList("**/result.json"),false,
                Collections.<String>emptyList(),Collections.<String>emptyList()).inspectPackageFileSource("config/queries/result.json",null);
        assertEquals(Boolean.FALSE,denylisted.get("available"));assertEquals("forbidden",denylisted.get("reason"));
        assertThrows(PackageResourceInspector.ResourceNotFoundException.class,
                ()->inspector.inspectPackageFileSource("../../../outside.yaml",origin));
    }

    @Test void configSourceKeepsHelperConnectionAndEvidenceValuesProtectedWhenDisplayMaskingIsOff() throws Exception {
        Path root = Files.createDirectories(temp.resolve("protected-config-source"));
        Files.createDirectories(root.resolve("config"));
        String yaml = "schemaVersion: att-config/v2.12\nenvironment: SIT\n"
                + "mqhelpers:\n  broker:\n    evidencePayload: 'Authorization: Bearer mq-secret'\n    username: mq-user\n"
                + "sshhelpers:\n  backup:\n    instances:\n      primary:\n        host: worker.internal\n        user: att-user\n        port: 2222\n        identityFile: /home/att/.ssh/id_rsa\n"
                + "httphelpers:\n  api:\n    headers:\n      Authorization: 'Bearer http-secret'\n      Content-Type: application/json\n";
        writeUtf8(root.resolve("config/config.yaml"), yaml);
        PackageResourceInspector inspector = new PackageResourceInspector(root, Paths.get("config/config.yaml"), "SIT",
                Collections.singletonList("config/config.yaml"), 65536, 262144, false, true,
                "safe-package-files", Collections.<String>emptyList(), false,
                Collections.<String>emptyList(), Collections.<String>emptyList());

        Map<String,Object> source = inspector.inspectPackageFileSource("config/config.yaml", null);
        assertEquals(Boolean.TRUE, source.get("available"), source.toString());
        assertEquals(Boolean.TRUE, source.get("redacted"), source.toString());
        String text = String.valueOf(source.get("text"));
        for (String protectedValue : java.util.Arrays.asList("mq-secret",
                "/home/att/.ssh/id_rsa", "http-secret")) assertFalse(text.contains(protectedValue), text);
        assertTrue(text.contains("[REDACTED]"), text);
        for (String visible : java.util.Arrays.asList("mq-user", "worker.internal", "att-user", "2222", "application/json")) assertTrue(text.contains(visible), text);
    }

    @Test void redactsSecretsAndExternalPathsFromProjectedTemplateSource() throws Exception {
        Path root=Files.createDirectories(temp.resolve("package"));
        Files.createDirectories(root.resolve("config"));Files.createDirectories(root.resolve("templates/SECRET"));Files.createDirectories(root.resolve("testcase"));
        writeUtf8(root.resolve("config/config.yaml"),"schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments:\n  SIT: {}\ntestcase:\n  root: testcase\ntemplates:\n  root: templates\n");
        writeUtf8(root.resolve("templates/SECRET/template.yaml"),"schemaVersion: att-template/v3.6\nname: SECRET\n"
                +"description: 'password=top-secret; Bearer abc123; https://user:pass@example.com; /outside/private; account 123456789'\n"
                +"x-business:\n  payload: 'customer account 123456789'\n  details:\n    message: 'temporary credential is violet-123'\n"
                +"actions:\n  note:\n    type: log\n    description: 'temporary credential is violet-123'\n"
                +"    message: |\n      benign looking text\n      account 123456789\n");
        att.TestSchemas.install(root);
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.singletonList("templates/SECRET/template.yaml"),65536,262144);
        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)inspector.inspect("list","template",null,null,0,10).get("items");
        assertEquals(1,items.size());
        Map<String,Object> source=inspector.inspect("source","template",String.valueOf(items.get(0).get("resourceId")),null,0,1);
        assertEquals(Boolean.TRUE,source.get("available"),source.toString());assertEquals(Boolean.TRUE,source.get("redacted"),source.toString());
        String text=String.valueOf(source.get("text"));
        assertFalse(text.contains("top-secret"));assertFalse(text.contains("abc123"));assertFalse(text.contains("user:pass"));
        assertFalse(text.contains("/outside/private"));assertFalse(text.contains(root.toString()));
        assertFalse(text.contains("123456789"));assertFalse(text.contains("violet-123"));
        Map<String,Object> detail=inspector.inspect("detail","template",String.valueOf(items.get(0).get("resourceId")),null,0,1);
        assertTrue(String.valueOf(items.get(0).get("description")).contains("Bearer [REDACTED]"));
        assertFalse(String.valueOf(items.get(0).get("description")).contains("top-secret"));
        assertFalse(detail.toString().contains("123456789"));assertFalse(detail.toString().contains("violet-123"));
    }

    @Test void doesNotExposeYamlSourceWithoutAnExplicitServerVisibilityPolicy() throws Exception {
        Path root=packageWithTemplate("source-policy", "POLICY", "description: package authored text");
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),65536,262144);
        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)inspector.inspect("list","template",null,null,0,10).get("items");
        assertEquals(Boolean.FALSE,items.get(0).get("sourceAvailable"));
        assertEquals("not-allowlisted",items.get(0).get("sourceReason"));
        Map<String,Object> source=inspector.inspect("source","template",String.valueOf(items.get(0).get("resourceId")),null,0,1);
        assertEquals(Boolean.FALSE,source.get("available"));assertEquals("not-allowlisted",source.get("reason"));
    }

    @Test void exposesSafePackageYamlByDefaultWhileKeepingClassifiedSecretsHidden() throws Exception {
        Path root=packageWithTemplate("safe-package-yaml", "SAFE", "description: ordinary business description");
        writeUtf8(root.resolve("templates/SAFE/template.yaml"),"schemaVersion: att-template/v3.6\nname: SAFE\n"
                +"description: ordinary business description\nactions:\n  note:\n    type: log\n"
                +"    message: 'customer account 123456789; password=never-show-this'\n");
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),65536,262144,false,true,"safe-package-files",
                Collections.<String>emptyList(),false,Collections.<String>emptyList(),Collections.<String>emptyList());
        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)inspector.inspect("list","template",null,null,0,10).get("items");
        Map<String,Object> source=inspector.inspect("source","template",String.valueOf(items.get(0).get("resourceId")),null,0,1);
        assertEquals(Boolean.TRUE,source.get("available"),source.toString());
        String text=String.valueOf(source.get("text"));
        assertTrue(text.contains("ordinary business description"));
        assertTrue(text.contains("customer account 123456789"));
        assertFalse(text.contains("never-show-this"));
        assertEquals(Boolean.TRUE,items.get(0).get("sourceAvailable"));
    }

    @Test void resolvesBoundedReferencedSourcesThroughOpaqueCanonicalTargets() throws Exception {
        Path root=packageWithTemplate("referenced-source", "REFS", "description: safe");
        Path payload=Files.createDirectories(root.resolve("payloads")).resolve("request.xml");
        writeUtf8(payload,"<request><accountId>A-1001</accountId><email>private@example.test</email>"
                +"<address>12 Main Street</address><password>payload-secret</password><child>&{nested/child.json}</child></request>");
        Files.createDirectories(root.resolve("nested"));
        writeUtf8(root.resolve("nested/child.json"),"{\"value\":\"${EXEC.INPUT.account}\",\"leaf\":\"&{nested/leaf.xml}\"}");
        writeUtf8(root.resolve("nested/leaf.xml"),"<leaf>safe nested content</leaf>");
        writeUtf8(root.resolve("payloads/請求.json"),"{\"reference\":\"交易-一\",\"phone\":\"555-0100\"}");
        writeUtf8(root.resolve("payloads/customers.csv"),"accountId,email,address\nA-1001,private@example.test,12 Main Street\n");
        writeUtf8(root.resolve("payloads/oversized.txt"),String.join("",Collections.nCopies(65537,"x")));
        Path outside=writeUtf8(temp.resolve("outside-request.xml"),"<request>outside</request>");
        try { Files.createSymbolicLink(root.resolve("payloads/escape.xml"),outside); }
        catch (UnsupportedOperationException | java.io.IOException | SecurityException unsupported) { }
        writeUtf8(root.resolve("templates/REFS/template.yaml"),"schemaVersion: att-template/v3.6\nname: REFS\ndescription: safe\n"
                +"actions:\n  send:\n    type: log\n    message: '&{payloads/request.xml}'\n"
                +"  unicode:\n    type: log\n    message: '&{payloads/請求.json}'\n"
                +"  csv:\n    type: log\n    message: '&{payloads/customers.csv}'\n"
                +"  oversized:\n    type: log\n    message: '&{payloads/oversized.txt}'\n"
                +"  missing:\n    type: log\n    message: '&{payloads/missing.txt}'\n"
                +"  escaped:\n    type: log\n    message: '&{payloads/escape.xml}'\n");
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),65536,262144,false,true,"safe-package-files",
                Collections.<String>emptyList(),false,Collections.<String>emptyList(),Collections.<String>emptyList());
        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)inspector.inspect("list","template",null,null,0,10).get("items");
        String resourceId=String.valueOf(items.get(0).get("resourceId"));
        Map<String,Object> source=inspector.inspect("source","template",resourceId,null,0,1);
        @SuppressWarnings("unchecked") List<Map<String,Object>> files=(List<Map<String,Object>>)source.get("fileReferences");
        assertEquals(3,files.size());assertEquals("payloads/request.xml",files.get(0).get("logicalPath"));
        assertEquals(Boolean.TRUE,source.get("fileReferencesUnavailable"),
                "Missing, escaped, and oversized locators should be explained without exposing their authored paths or contents");
        Map<String,Object> unicodeFile=files.stream().filter(file->"payloads/請求.json".equals(file.get("logicalPath"))).findFirst().orElseThrow(AssertionError::new);
        Map<String,Object> csvFile=files.stream().filter(file->"payloads/customers.csv".equals(file.get("logicalPath"))).findFirst().orElseThrow(AssertionError::new);
        String referenceId=String.valueOf(files.get(0).get("referenceId"));
        assertTrue(referenceId.matches("[0-9a-f]{64}"));
        Map<String,Object> referenced=inspector.inspect("source-file","template",resourceId,referenceId,0,1);
        assertEquals(Boolean.TRUE,referenced.get("available"));
        assertEquals("payloads/request.xml",referenced.get("logicalPath"));
        assertTrue(String.valueOf(referenced.get("text")).contains("A-1001"));
        assertFalse(String.valueOf(referenced.get("text")).contains("payload-secret"));
        assertTrue(String.valueOf(referenced.get("text")).contains("private@example.test"),String.valueOf(referenced.get("text")));
        assertTrue(String.valueOf(referenced.get("text")).contains("12 Main Street"));
        @SuppressWarnings("unchecked") List<Map<String,Object>> nestedReferences=(List<Map<String,Object>>)referenced.get("fileReferences");
        Map<String,Object> childReference=nestedReferences.stream().filter(file->"nested/child.json".equals(file.get("logicalPath"))).findFirst().orElseThrow(AssertionError::new);
        Map<String,Object> child=inspector.inspect("source-file","template",resourceId,String.valueOf(childReference.get("referenceId")),0,1,null,"payloads/request.xml");
        assertEquals("nested/child.json",child.get("logicalPath"));
        @SuppressWarnings("unchecked") List<Map<String,Object>> leafReferences=(List<Map<String,Object>>)child.get("fileReferences");
        Map<String,Object> leafReference=leafReferences.stream().filter(file->"nested/leaf.xml".equals(file.get("logicalPath"))).findFirst().orElseThrow(AssertionError::new);
        Map<String,Object> leaf=inspector.inspect("source-file","template",resourceId,String.valueOf(leafReference.get("referenceId")),0,1,null,"nested/child.json");
        assertEquals("nested/leaf.xml",leaf.get("logicalPath"));
        assertTrue(String.valueOf(leaf.get("text")).contains("safe nested content"));
        assertThrows(PackageResourceInspector.ResourceNotFoundException.class,
                ()->inspector.inspect("source-file","template",resourceId,String.valueOf(leafReference.get("referenceId")),0,1,null,"config/config.yaml"));
        Map<String,Object> unicodeReference=inspector.inspect("source-file","template",resourceId,String.valueOf(unicodeFile.get("referenceId")),0,1);
        assertTrue(String.valueOf(unicodeReference.get("text")).contains("交易-一"));
        assertTrue(String.valueOf(unicodeReference.get("text")).contains("555-0100"));
        Map<String,Object> csvReference=inspector.inspect("source-file","template",resourceId,String.valueOf(csvFile.get("referenceId")),0,1);
        assertTrue(String.valueOf(csvReference.get("text")).contains("A-1001"));
        assertTrue(String.valueOf(csvReference.get("text")).contains("private@example.test"));
        assertTrue(String.valueOf(csvReference.get("text")).contains("12 Main Street"));
        assertThrows(PackageResourceInspector.ResourceNotFoundException.class,
                ()->inspector.inspect("source-file","template",resourceId,String.join("",Collections.nCopies(64,"0")),0,1));
        String revision=String.valueOf(source.get("revisionDigest"));
        writeUtf8(payload,"<request>changed</request>");
        assertThrows(PackageResourceInspector.StaleResourceCursorException.class,()->inspector.verifyRevision(revision));
    }

    @Test void resolvesOnlyConfiguredHelperOperationsWithoutCreatingToolTargets() throws Exception {
        Path root=packageWithTemplate("helper-inspection", "HELPERS", "description: safe");
        Files.createDirectories(root.resolve("config/tools"));
        writeUtf8(root.resolve("config/mqhelper.yaml"),"schemaVersion: att-mqhelper/v1.2\nid: fromeaimqhk\nname: EAI broker\n"
                +"description: test broker\ndefaults:\n  connection: {queueManager: QM1, host: localhost, port: 1414, channel: DEV}\n"
                +"instances: [{id: primary}]\n");
        writeUtf8(root.resolve("config/dbhelper.yaml"),"schemaVersion: att-dbhelper/v2.6\nid: fppdb\nname: FPP database\n"
                +"description: test database\nconnection: {url: 'jdbc:postgresql://localhost/fpp'}\n");
        writeUtf8(root.resolve("config/tools/fppdb.yaml"),"schemaVersion: att-tool-group/v2.9\nid: fppdb\nname: FPP helpers\n"
                +"description: Configured helper aliases\ntools:\n  findCtTxnBySrcRefNo:\n    name: Find transaction\n"
                +"    description: Resolve a transaction by source reference\n"
                +"    call: \"#{db.fppdb.query(sql='select 1 as TRANSACTION_ID')}\"\n"
                +"    arguments:\n      sourceRefNo: {name: Source reference, description: Source reference number, required: true}\n");
        writeUtf8(root.resolve("config/config.yaml"),"schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments:\n  SIT: {}\n"
                +"dbhelpers: [config/dbhelper.yaml]\nmqhelpers: [config/mqhelper.yaml]\ntoolGroups: [config/tools/fppdb.yaml]\n"
                +"testcase:\n  root: testcase\ntemplates:\n  root: templates\n");
        writeUtf8(root.resolve("templates/HELPERS/template.yaml"),"schemaVersion: att-template/v3.6\nname: HELPERS\ndescription: helper calls\nactions:\n"
                +"  valid:\n    type: tool\n    call: \"#{mq.fromeaimqhk.request(payload='x')}\"\n"
                +"  validAgain:\n    type: tool\n    call: \"#{mq.fromeaimqhk.send(queue='Q', payload='y')}\"\n"
                +"  validConfiguredAlias:\n    type: tool\n    call: \"#{fppdb.findCtTxnBySrcRefNo(sourceRefNo='X')}\"\n"
                +"  invalidMethod:\n    type: tool\n    call: \"#{mq.fromeaimqhk.destroy(payload='x')}\"\n"
                +"  unknownHelper:\n    type: tool\n    call: \"#{mq.unknown.request(payload='x')}\"\n"
                +"  similarAlias:\n    type: tool\n    call: \"#{fppdb.findCtTxnBySrcRefNoExtra(sourceRefNo='X')}\"\n");
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",Collections.<String>emptyList(),65536,262144);
        att.config.FrameworkConfig config=new att.config.FrameworkConfigLoader().load(root.resolve("config/config.yaml"),root,"SIT");
        assertTrue(PackageResourceInspector.configuredHelperCall("mq.fromeaimqhk.request",config));
        assertFalse(PackageResourceInspector.configuredHelperCall("fppdb.findCtTxnBySrcRefNo",config));
        assertTrue(PackageResourceInspector.configuredPackageToolAlias("fppdb.findCtTxnBySrcRefNo",config));
        assertFalse(PackageResourceInspector.configuredHelperCall("fppdb.findCtTxnBySrcRefNoExtra",config));
        assertFalse(PackageResourceInspector.configuredHelperCall("mq.fromeaimqhk.destroy",config));
        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)inspector.inspect("list","template",null,null,0,10).get("items");
        Map<String,Object> detail=inspector.inspect("detail","template",String.valueOf(items.get(0).get("resourceId")),null,0,1);
        @SuppressWarnings("unchecked") List<Map<String,Object>> refs=(List<Map<String,Object>>)((Map<?,?>)detail.get("resource")).get("references");
        Map<String,Object> valid=refs.stream().filter(ref->"mq.fromeaimqhk.request".equals(ref.get("logicalId"))).findFirst().orElseThrow(AssertionError::new);
        assertEquals("resolved",valid.get("resolution"));assertEquals("helper",valid.get("targetKind"));assertNull(valid.get("resourceId"));
        @SuppressWarnings("unchecked") Map<String,Object> callSite=(Map<String,Object>)valid.get("callSite");
        assertEquals("valid",callSite.get("actionId"));
        assertEquals(2L,refs.stream().filter(ref->"mq.fromeaimqhk.request".equals(ref.get("logicalId"))||"mq.fromeaimqhk.send".equals(ref.get("logicalId"))).count());
        Map<String,Object> alias=refs.stream().filter(ref->"fppdb.findCtTxnBySrcRefNo".equals(ref.get("logicalId"))).findFirst().orElseThrow(AssertionError::new);
        assertEquals("resolved",alias.get("resolution"));assertNotNull(alias.get("resourceId"));
        assertEquals(3L,refs.stream().filter(ref->"unresolved".equals(ref.get("resolution"))).count());
        assertTrue(detail.toString().contains("ATT-RESOURCE-REFERENCE-UNRESOLVED"));
    }

    @Test void debugFormHidesAuthoredDefaultsAndDoesNotReturnTheNormalizedSidecar() throws Exception {
        Path root=packageWithTemplate("debug-form-policy", "FORM", "description: safe");
        writeUtf8(root.resolve("templates/FORM/debug.yaml"), "schemaVersion: att-debug/v1.2\ninputs:\n"
                + "  payload: {account: 'customer account 123456789', message: 'temporary credential violet-123'}\n"
                + "  values: ['nested business value']\n");
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),65536,262144);
        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)inspector.inspect("list","template",null,null,0,10).get("items");
        Map<String,Object> form=inspector.inspectDebugForm("template",String.valueOf(items.get(0).get("resourceId")),null);
        assertFalse(form.containsKey("normalizedInput"));
        assertFalse(form.toString().contains("123456789"));
        assertFalse(form.toString().contains("violet-123"));
        assertFalse(form.toString().contains("nested business value"));
        @SuppressWarnings("unchecked") Map<String,Object> input=(Map<String,Object>)form.get("input");
        @SuppressWarnings("unchecked") Map<String,Object> inputs=(Map<String,Object>)input.get("inputs");
        @SuppressWarnings("unchecked") Map<String,Object> payload=(Map<String,Object>)inputs.get("payload");
        assertEquals("/inputs/payload/account",((Map<?,?>)payload.get("account")).get("$attDebugKeepDefault"));
    }

    @Test void quickLoadOmitsDebugLocalTestdataAndAcceptsSeparateLoadImports() throws Exception {
        Path root=packageWithTemplate("quick-load-testdata", "FORM", "description: safe");
        Path debugData=Files.createDirectories(root.resolve("debug-data")).resolve("debug.yaml");
        writeUtf8(debugData,"schemaVersion: att-testdata/v1.0\nid: debugAccounts\nrecords: [{id: 17}]\n");
        Path loadData=Files.createDirectories(root.resolve("testdata")).resolve("load.yaml");
        writeUtf8(loadData,"schemaVersion: att-testdata/v1.0\nid: loadAccounts\nrecords: [{id: 42}]\n");
        Path sidecar=root.resolve("templates/FORM/debug.yaml");
        writeUtf8(sidecar,"schemaVersion: att-debug/v1.2\ntestdata: [debug-data/debug.yaml]\ninputs: {amount: 7}\nvars: {reference: REF001}\n");
        byte[] original=Files.readAllBytes(sidecar);
        Files.createDirectories(root.resolve("load"));
        writeUtf8(root.resolve("load/load.visualuser.yaml"),"schemaVersion: att-load/v1.6\nload: {users: 2, duration: 5s}\n");
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",Collections.<String>emptyList(),65536,262144);
        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)inspector.inspect("list","template",null,null,0,10).get("items");
        String resourceId=String.valueOf(items.get(0).get("resourceId"));
        Map<String,Object> form=inspector.inspectQuickLoadForm("template",resourceId,"virtualUsers",null);
        assertEquals(Boolean.TRUE,form.get("debugLocalTestdataOmitted"));
        assertFalse(form.toString().contains("debug-data/debug.yaml"));
        assertFalse(form.toString().contains("debugAccounts"));

        Map<String,Object> draft=inspector.validateQuickLoadInput("template","FORM","virtualUsers",
                mapOf("inputs",mapOf("amount",7),"vars",mapOf("reference","REF001")),
                mapOf("users",3),mapOf(),Collections.singletonList("testdata/load.yaml"));
        assertEquals(Boolean.FALSE,draft.get("debugLocalTestdataOmitted"),"Submitted Load input contains no Debug-local imports");
        assertEquals(Collections.singletonList("testdata/load.yaml"),draft.get("loadTestdata"));
        assertEquals(Collections.singletonList("testdata/load.yaml"),((Map<?,?>)draft.get("normalizedScenario")).get("testdata"));
        assertTrue(String.valueOf(draft.get("previewYaml")).contains("users: 3"));
        assertArrayEquals(original,Files.readAllBytes(sidecar),"Quick Load must not modify the Debug sidecar");
    }

    @Test void quickLoadPolicyProjectionIncludesSafePackageAndBundledTemplateCatalog() throws Exception {
        Path root=packageWithTemplate("quick-load-template-catalog","FORM","description: catalog target");
        Files.createDirectories(root.resolve("load"));
        writeUtf8(root.resolve("load/custom-arrival.yaml"),"schemaVersion: att-load/v1.6\nload: {arrivalRate: '4/s', maxConcurrent: 6, overloadPolicy: drop, duration: 25s}\n");
        writeUtf8(root.resolve("load/custom-users.yml"),"schemaVersion: att-load/v1.6\nload: {users: 3, duration: 35s}\nexecution: {thinkTime: 90ms}\n");
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),65536,262144,false,true,"safe-package-files",
                Collections.<String>emptyList(),false,Collections.<String>emptyList(),Collections.<String>emptyList());
        Map<String,Object> response=inspector.inspectQuickLoadPolicy("arrivalRate","load/custom-arrival.yaml");
        @SuppressWarnings("unchecked") Map<String,Object> policy=(Map<String,Object>)response.get("policy");
        @SuppressWarnings("unchecked") Map<String,Object> load=(Map<String,Object>)policy.get("load");
        assertEquals("4/s",load.get("arrivalRate"));
        assertEquals("25s",load.get("duration"));
        @SuppressWarnings("unchecked") List<Map<String,Object>> templates=(List<Map<String,Object>>)response.get("templates");
        assertTrue(templates.stream().anyMatch(item->"load/custom-arrival.yaml".equals(item.get("id"))&&"arrivalRate".equals(item.get("model"))));
        assertTrue(templates.stream().anyMatch(item->"load/custom-users.yml".equals(item.get("id"))&&"virtualUsers".equals(item.get("model"))));
        assertTrue(templates.stream().anyMatch(item->"bundled:quick-smoke".equals(item.get("id"))&&Boolean.TRUE.equals(item.get("bundled"))));
        assertEquals(Boolean.FALSE,response.get("templateCatalogTruncated"));
        assertThrows(Exception.class,()->inspector.inspectQuickLoadPolicy("arrivalRate","load/custom-users.yml"));
        assertThrows(IllegalArgumentException.class,()->inspector.inspectQuickLoadPolicy("arrivalRate","../outside.yaml"));
    }

    @Test void quickLoadTargetDiscoveryDoesNotDependOnLoadPolicyOrScenarioValidation() throws Exception {
        Path root=packageWithQuickLoadTargets("quick-load-discovery-isolated");
        Path policy=Files.createDirectories(root.resolve("load")).resolve("load.visualuser.yaml");
        writeUtf8(policy,"schemaVersion: [not, a, valid, policy\n");
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),65536,262144);
        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)inspector.inspect("list","flow",null,null,0,20).get("items");
        Map<String,Object> flow=items.stream().filter(item->"FLOW.v1".equals(item.get("logicalId"))).findFirst().orElseThrow(AssertionError::new);
        Map<String,Object> form=inspector.inspectQuickLoadForm("flow",String.valueOf(flow.get("resourceId")),"virtualUsers",null);
        Map<String,Object> expectedTarget=new LinkedHashMap<String,Object>();
        expectedTarget.put("type","flow");expectedTarget.put("id","FLOW.v1");
        assertEquals(expectedTarget,form.get("target"));
        assertEquals(Boolean.FALSE,form.get("debugLocalTestdataOmitted"));
        assertFalse(form.containsKey("preview"),"Target discovery must not build or validate a Load scenario");
        assertThrows(Exception.class,()->inspector.inspectQuickLoadPolicy("virtualUsers"),"The malformed policy remains a separate Load policy error");
    }

    @Test void quickLoadFormsSupportEveryTargetWithAndWithoutDebugSidecars() throws Exception {
        Path root=packageWithQuickLoadTargets("quick-load-targets");
        for(String type:java.util.Arrays.asList("template","flow","tool")) {
            PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",Collections.<String>emptyList(),65536,262144);
            @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)inspector.inspect("list",type,null,null,0,20).get("items");
            String logicalId="tool".equals(type)?"echo":"template".equals(type)?"FORM":"FLOW.v1";
            String resourceId=String.valueOf(items.stream().filter(item->logicalId.equals(item.get("logicalId"))).findFirst().orElseThrow(()->new AssertionError(type+": "+items)).get("resourceId"));
            Map<String,Object> empty=inspector.inspectQuickLoadForm(type,resourceId,"virtualUsers",null);
            @SuppressWarnings("unchecked") Map<String,Object> emptyInput=(Map<String,Object>)empty.get("input");
            assertEquals(Boolean.FALSE,empty.get("debugLocalTestdataOmitted"));
            assertEquals(Collections.emptyMap(),emptyInput.get("inputs"));
            if("tool".equals(type))assertEquals(Collections.emptyMap(),emptyInput.get("arguments"));
            else assertEquals(Collections.emptyMap(),emptyInput.get("vars"));
        }

        writeUtf8(root.resolve("templates/FORM/debug.yaml"),"schemaVersion: att-debug/v1.2\ninputs: {amount: 7}\nvars: {reference: REF001}\n");
        writeUtf8(root.resolve("templates/flows/demo/flow.yaml").getParent().resolve("debug.yaml"),
                "schemaVersion: att-debug/v1.2\ninputs: {flowValue: 9}\nvars: {flowRef: FLOW01}\n");
        writeUtf8(Files.createDirectories(root.resolve("tools/debug")).resolve("echo.yaml"),"schemaVersion: att-debug/v1.2\ninputs: {toolInput: 11}\narguments: {value: typed-argument}\n");
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",Collections.<String>emptyList(),65536,262144);
        for(String type:java.util.Arrays.asList("template","flow","tool")) {
            @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)inspector.inspect("list",type,null,null,0,20).get("items");
            String logicalId="tool".equals(type)?"echo":"template".equals(type)?"FORM":"FLOW.v1";
            String resourceId=String.valueOf(items.stream().filter(item->logicalId.equals(item.get("logicalId"))).findFirst().orElseThrow(AssertionError::new).get("resourceId"));
            Map<String,Object> form=inspector.inspectQuickLoadForm(type,resourceId,"virtualUsers",null);
            @SuppressWarnings("unchecked") Map<String,Object> safeInput=(Map<String,Object>)form.get("input");
            assertTrue(safeInput.toString().contains("$attDebugKeepDefault"),safeInput.toString());
            if("tool".equals(type))assertTrue(safeInput.containsKey("arguments"));
            else assertTrue(safeInput.containsKey("vars"));
        }
    }

    @Test void advancedLoadRestoresTypedToolInputsAndArgumentsFromTheRedactedSidecar() throws Exception {
        Path root=packageWithQuickLoadTargets("advanced-load-tool-values");
        writeUtf8(Files.createDirectories(root.resolve("tools/debug")).resolve("echo.yaml"),"schemaVersion: att-debug/v1.2\ninputs: {correlationId: CORR-DEFAULT}\narguments: {value: ARG-DEFAULT}\n");
        Map<String,Object> keepInput=mapOf("$attDebugKeepDefault","/inputs/correlationId");
        Map<String,Object> keepArgument=mapOf("$attDebugKeepDefault","/arguments/value");
        Map<String,Object> request=mapOf("schemaVersion","att-load/v1.6","load",mapOf("users",2,"duration","5s"),
                "workloads",java.util.Arrays.asList(mapOf("id","tool","load",mapOf("users",2),
                        "target",mapOf("type","tool","id","echo","arguments",mapOf("value",keepArgument)),
                        "inputs",mapOf("correlationId",keepInput))));

        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",Collections.<String>emptyList(),65536,262144);
        Map<String,Object> result=inspector.validateLoadScenario(request);
        assertEquals(Boolean.FALSE,result.get("containsSensitiveAuthoredValues"));
        Map<String,Object> sensitiveRequest=mapOf("schemaVersion","att-load/v1.6","load",mapOf("users",2,"duration","5s"),
                "workloads",java.util.Arrays.asList(mapOf("id","tool","load",mapOf("users",2),
                        "target",mapOf("type","tool","id","echo","arguments",mapOf("value","safe")),
                        "inputs",mapOf("password","private-value"))));
        assertEquals(Boolean.TRUE,inspector.validateLoadScenario(sensitiveRequest).get("containsSensitiveAuthoredValues"));
        @SuppressWarnings("unchecked") Map<String,Object> normalized=(Map<String,Object>)result.get("normalizedScenario");
        @SuppressWarnings("unchecked") List<Map<String,Object>> workloads=(List<Map<String,Object>>)normalized.get("workloads");
        Map<String,Object> workload=workloads.get(0);
        @SuppressWarnings("unchecked") Map<String,Object> inputs=(Map<String,Object>)workload.get("inputs");
        @SuppressWarnings("unchecked") Map<String,Object> target=(Map<String,Object>)workload.get("target");
        @SuppressWarnings("unchecked") Map<String,Object> arguments=(Map<String,Object>)target.get("arguments");
        assertEquals("CORR-DEFAULT",inputs.get("correlationId"));
        assertEquals("ARG-DEFAULT",arguments.get("value"));
        assertTrue(result.toString().contains("$attDebugKeepDefault"),"The browser preview keeps a path-bound marker instead of exposing the restored values");
        assertFalse(String.valueOf(result.get("preview")).contains("CORR-DEFAULT"));
        assertFalse(String.valueOf(result.get("preview")).contains("ARG-DEFAULT"));
    }

    @Test void hidesWorkbookBusinessValuesAndBoundsHighFanInSummaries() throws Exception {
        Path root=packageWithCaseWorkbook("case-data", 125);
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),65536,262144);
        @SuppressWarnings("unchecked") List<Map<String,Object>> cases=(List<Map<String,Object>>)inspector.inspect("list","case",null,null,0,1).get("items");
        Map<String,Object> detail=inspector.inspect("detail","case",String.valueOf(cases.get(0).get("resourceId")),null,0,1);
        assertFalse(detail.toString().contains("customer account 123456789"));
        assertFalse(detail.toString().contains("temporary credential violet-123"));
        @SuppressWarnings("unchecked") Map<String,Object> definition=(Map<String,Object>)detail.get("definition");
        assertEquals("hidden",definition.get("caseDataState"));
        @SuppressWarnings("unchecked") List<Map<String,Object>> stages=(List<Map<String,Object>>)definition.get("stages");
        assertEquals("hidden",stages.get(0).get("valuesState"));

        @SuppressWarnings("unchecked") List<Map<String,Object>> templates=(List<Map<String,Object>>)inspector.inspect("list","template",null,null,0,10).get("items");
        Map<String,Object> target=templates.get(0);
        @SuppressWarnings("unchecked") List<Map<String,Object>> referencedBy=(List<Map<String,Object>>)target.get("referencedBy");
        assertEquals(100,referencedBy.size());
        assertEquals(125,target.get("referencedByCount"));
        assertEquals(Boolean.TRUE,target.get("referencedByHasMore"));
    }

    @Test void rejectsTraversalAndDoesNotReadAnExternalSymlinkedTemplate() throws Exception {
        Path root=packageWithTemplate("contained", "SAFE", "description: safe");
        Path outside=writeUtf8(temp.resolve("outside-template.yaml"),
                "schemaVersion: att-template/v3.6\nname: EXTERNAL\ndescription: outside-secret\nactions:\n  note:\n    type: log\n    message: hidden\n");
        Path linked=Files.createDirectories(root.resolve("templates/ESCAPE")).resolve("template.yaml");
        try { Files.createSymbolicLink(linked, outside); }
        catch (UnsupportedOperationException | java.io.IOException | SecurityException unavailable) {
            org.junit.jupiter.api.Assumptions.abort("Symbolic links are unavailable in this test environment");
        }
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",Collections.<String>emptyList(),65536,262144);
        Map<String,Object> page=inspector.inspect("list","template",null,null,0,100);
        assertFalse(page.toString().contains("outside-secret"));
        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)page.get("items");
        assertEquals(1,items.size(),"The external symlink must not become a package Template");
        assertThrows(PackageResourceInspector.ResourceNotFoundException.class,
                ()->inspector.inspect("source","template","../../outside-template.yaml",null,0,1));
    }

    @Test void reportsOversizedSourceAsUnavailableWithoutReturningPartialContent() throws Exception {
        Path root=packageWithTemplate("oversized", "LARGE", "description: '"+repeat('x',1024)+"'");
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.singletonList("templates/LARGE/template.yaml"),256,4096);
        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)inspector.inspect("list","template",null,null,0,10).get("items");
        assertEquals(1,items.size());
        Map<String,Object> source=inspector.inspect("source","template",String.valueOf(items.get(0).get("resourceId")),null,0,1);
        assertEquals(Boolean.FALSE,source.get("available"));assertEquals("size-limit",source.get("reason"));
        assertFalse(source.containsKey("text"),"Oversized YAML must not be returned partially");
    }

    @Test void rejectsPaginationAfterAResourceDescriptorChanges() throws Exception {
        Path root=packageWithTemplate("stale", "PAYMENT", "description: first");
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",Collections.<String>emptyList(),65536,262144);
        Map<String,Object> page=inspector.inspect("list","template",null,null,0,1);
        String revision=String.valueOf(page.get("revisionDigest"));
        writeUtf8(root.resolve("templates/PAYMENT/template.yaml"),templateYaml("PAYMENT", "description: changed"));
        assertThrows(PackageResourceInspector.StaleResourceCursorException.class,
                ()->inspector.inspect("list","template",null,null,1,1,revision));
    }

    @Test void cachedCursorRevalidatesKnownFilesAndDirectoriesWithoutAWatcherVersionChange() throws Exception {
        Path root=packageWithTemplate("cached-cursor-freshness", "PAYMENT", "description: first");
        try (PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),65536,262144,true)) {
            Map<String,Object> first=inspector.inspect("list","template",null,null,0,1);
            String firstRevision=String.valueOf(first.get("revisionDigest"));
            long initialBuilds=inspector.indexBuildCount();
            assertTrue(cachedSnapshotIsFresh(inspector));

            writeUtf8(root.resolve("templates/PAYMENT/template.yaml"),templateYaml("PAYMENT","description: changed"));
            alignCachedIndexVersionWithWatcher(inspector);
            assertFalse(cachedSnapshotIsFresh(inspector),"A content edit must invalidate a cache hit even if the watcher version matches");
            assertThrows(PackageResourceInspector.StaleResourceCursorException.class,
                    ()->inspector.inspect("list","template",null,null,1,1,firstRevision));
            assertTrue(inspector.indexBuildCount()>initialBuilds);

            Map<String,Object> refreshed=inspector.inspect("list","template",null,null,0,1);
            String refreshedRevision=String.valueOf(refreshed.get("revisionDigest"));
            Path added=Files.createDirectories(root.resolve("templates/OTHER")).resolve("template.yaml");
            writeUtf8(added,templateYaml("OTHER","description: new inventory entry"));
            alignCachedIndexVersionWithWatcher(inspector);
            assertFalse(cachedSnapshotIsFresh(inspector),"A directory change must invalidate cached inventory even if the watcher version matches");
            assertThrows(PackageResourceInspector.StaleResourceCursorException.class,
                    ()->inspector.inspect("list","template",null,null,1,1,refreshedRevision));
        }
    }

    @Test void watcherOverflowForcesACompleteAtomicRebuild() throws Exception {
        Path root=packageWithTemplate("overflow-index","PAYMENT","description: first");
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",Collections.<String>emptyList(),65536,262144,true);
        try {
            Map<String,Object> first=inspector.inspect("list","template",null,null,0,1);
            long builds=inspector.indexBuildCount();
            java.lang.reflect.Field field=PackageResourceInspector.class.getDeclaredField("packageWatch");field.setAccessible(true);
            Object watch=field.get(inspector);
            java.nio.file.WatchKey overflow=new java.nio.file.WatchKey() {
                public boolean isValid(){return true;}
                public java.nio.file.Watchable watchable(){return root;}
                public void cancel(){}
                public boolean reset(){return true;}
                public List<java.nio.file.WatchEvent<?>> pollEvents(){return Collections.<java.nio.file.WatchEvent<?>>singletonList(new java.nio.file.WatchEvent<Object>() {
                    public java.nio.file.WatchEvent.Kind<Object> kind(){return java.nio.file.StandardWatchEventKinds.OVERFLOW;}
                    public int count(){return 1;}
                    public Object context(){return null;}
                });}
            };
            java.lang.reflect.Field directories=watch.getClass().getDeclaredField("directories");directories.setAccessible(true);
            java.lang.reflect.Method process=watch.getClass().getDeclaredMethod("process",java.nio.file.WatchKey.class);process.setAccessible(true);
            synchronized(watch){((Map<java.nio.file.WatchKey,Path>)directories.get(watch)).put(overflow,root);process.invoke(watch,overflow);}
            Map<String,Object> rebuilt=inspector.inspect("list","template",null,null,0,1);
            assertEquals(builds+1,inspector.indexBuildCount());
            assertEquals(first.get("revisionDigest"),rebuilt.get("revisionDigest"));
            assertEquals(first.get("items").toString(),rebuilt.get("items").toString());
        } finally {inspector.close();}
    }

    @Test void reusesTheBoundedIndexAndInvalidatesItWhenPackageFilesChange() throws Exception {
        Path root=packageWithTemplate("cached-index", "PAYMENT", "description: first");
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),65536,262144,true);
        try {
            Map<String,Object> first=inspector.inspect("list","template",null,null,0,1);
            String revision=String.valueOf(first.get("revisionDigest"));
            String resourceId=String.valueOf(((List<Map<String,Object>>)first.get("items")).get(0).get("resourceId"));
            inspector.inspect("detail","template",resourceId,null,0,1);
            inspector.inspect("source","template",resourceId,null,0,1);
            Map<String,Object> debugForm=inspector.inspectDebugForm("template",resourceId,revision);
            @SuppressWarnings("unchecked") Map<String,Object> debugInput=(Map<String,Object>)debugForm.get("input");
            inspector.validateDebugInput("template","PAYMENT",debugInput);
            assertEquals(3,inspector.indexBuildCount(),
                    "Read-only projections share one index; draft creation checks fresh revisions before and after validation");

            long version=inspector.packageChangeVersion();
            writeUtf8(root.resolve("templates/PAYMENT/template.yaml"),templateYaml("PAYMENT","description: changed"));
            assertThrows(PackageResourceInspector.StaleResourceCursorException.class,
                    ()->inspector.verifyRevision(revision));
            assertTrue(inspector.indexBuildCount()>=2,
                    "authoritative revision checks must rebuild content even when the cached snapshot appears current");
            // macOS polling WatchService can deliver changes after several seconds.
            long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
            while(inspector.packageChangeVersion()==version&&System.nanoTime()<deadline)Thread.sleep(20);
            assertNotEquals(version,inspector.packageChangeVersion(),"package file changes should invalidate the watched snapshot");
            assertThrows(PackageResourceInspector.StaleResourceCursorException.class,
                    ()->inspector.inspect("list","template",null,null,1,1,revision));
            assertTrue(inspector.indexBuildCount()>=2,
                    "the cached package index must have been rebuilt before rejecting the stale cursor");
        } finally { inspector.close(); }
    }

    @Test void selectedDebugInputSkipsUnselectedMissingAndInvalidHelpersButStrictLoadRejectsThem() throws Exception {
        Path root=packageWithTemplate("selected-debug-config", "DEPENDENT", "description: selected Helper target");
        Path runtimeConfig=Files.createDirectories(temp.resolve("selected-debug-runtime/config"));
        Path helpers=Files.createDirectories(runtimeConfig.resolve("dbhelpers"));
        writeUtf8(helpers.resolve("orders.yaml"),"schemaVersion: att-dbhelper/v2.6\nid: orders\nname: Orders\ndescription: H2 execution fixture\n"
                +"connection:\n  url: 'jdbc:h2:mem:att_snapshot_orders;DB_CLOSE_DELAY=-1'\n  username: sa\n"
                +"  driverClass: org.h2.Driver\n  readOnly: false\n  isolation: readCommitted\n  properties: {}\n"
                +"statement: {timeoutSeconds: 10}\ntransaction: {scope: case, onEnd: rollback}\n"
                +"evidence: {sql: hash, parameters: masked}\n");
        writeUtf8(helpers.resolve("audit.yaml"),"schemaVersion: att-dbhelper/v2.6\nid: audit\nname: Audit\ndescription: Unselected valid Helper\n"
                +"connection:\n  url: 'jdbc:h2:mem:att_snapshot_audit;DB_CLOSE_DELAY=-1'\n  username: sa\n"
                +"  driverClass: org.h2.Driver\n  readOnly: false\n  isolation: readCommitted\n  properties: {}\n"
                +"statement: {timeoutSeconds: 10}\ntransaction: {scope: case, onEnd: rollback}\n"
                +"evidence: {sql: hash, parameters: masked}\n");
        writeUtf8(helpers.resolve("broken.yaml"),"[invalid: helper descriptor\n");
        Path config=runtimeConfig.resolve("config.yaml");
        writeUtf8(config,"schemaVersion: att-config/v2.13\nenvironment: SIT\n"
                +"environments:\n  SIT:\n    dbhelpers: [config/dbhelpers/orders.yaml, config/dbhelpers/audit.yaml, config/dbhelpers/broken.yaml, config/dbhelpers/missing.yaml]\n"
                +"testcase: {root: testcase}\ntemplates: {root: templates}\n");
        writeUtf8(root.resolve("templates/DEPENDENT/template.yaml"),"schemaVersion: att-template/v3.6\nname: DEPENDENT\n"
                +"description: Selected Helper target\nactions:\n"
                +"  query: {type: tool, call: \"#{db.orders.scalar(sql='select 1')}\"}\n");
        Path group=Files.createDirectories(root.resolve("tools/orders"));
        writeUtf8(group.resolve("tool-group.yaml"),"schemaVersion: att-tool-group/v3.0\nid: orders\n"
                +"name: Orders\ndescription: Helper-backed aliases\ntools: [read.yaml]\n");
        writeUtf8(group.resolve("read.yaml"),"schemaVersion: att-tool/v1\nid: read\nname: Read orders\n"
                +"description: Helper-backed Package Tool alias\ncall: \"#{db.orders.scalar(sql='select 1')}\"\narguments: {}\n");
        Path flow=Files.createDirectories(root.resolve("templates/flows/payments"));
        writeUtf8(flow.resolve("flow.yaml"),"schemaVersion: att-flow/v3.6\nid: payments.alias.v1\nname: Alias flow\n"
                +"description: Selected Flow invoking a helper-backed alias\nactions:\n"
                +"  query: {type: tool, call: \"#{orders.read()}\"}\n");
        att.config.FrameworkConfig selectedConfig=new FrameworkConfigLoader().loadExecutionSnapshot(config,
                att.config.RuntimeConfigPath.root(config),root,"SIT");
        assertNotNull(selectedConfig.dbHelper("orders"));
        assertNotNull(selectedConfig.dbHelper("audit"));
        assertNotNull(selectedConfig.tool("orders.read"));

        try(PackageResourceInspector inspector=new PackageResourceInspector(root,config,"SIT",Collections.<String>emptyList(),65536,262144)) {
            Map<String,Object> validated=inspector.validateDebugInput("template","DEPENDENT",
                    Collections.<String,Object>singletonMap("schemaVersion","att-debug/v1.2"));
            assertEquals("DEPENDENT",((Map<?,?>)validated.get("target")).get("id"));
            Map<String,Object> alias=inspector.validateDebugInput("flow","payments.alias.v1",
                    Collections.<String,Object>singletonMap("schemaVersion","att-debug/v1.2"));
            assertEquals("payments.alias.v1",((Map<?,?>)alias.get("target")).get("id"));
        }
        assertThrows(IllegalArgumentException.class,
                ()->new FrameworkConfigLoader().load(config,att.config.RuntimeConfigPath.root(config),root,"SIT"),
                "Full execution configuration loading must remain strict");
    }

    @Test void reusesOneIndexAcrossPagedAndSelectedLookupsForALargePackage() throws Exception {
        Path root=packageWithCaseWorkbook("large-cached-index",500);
        for(int i=1;i<200;i++) {
            String name=String.format(java.util.Locale.ROOT,"TEMPLATE_%03d",i);
            Path descriptor=Files.createDirectories(root.resolve("templates").resolve(name)).resolve("template.yaml");
            writeUtf8(descriptor,templateYaml(name,"description: representative large package"));
        }
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",
                Collections.<String>emptyList(),65536,262144,true);
        try {
            @SuppressWarnings("unchecked") Map<String,Object> first=inspector.inspect("list","template",null,null,0,50);
            @SuppressWarnings("unchecked") Map<String,Object> pageN=inspector.inspect("list","template",null,null,50,50);
            @SuppressWarnings("unchecked") List<Map<String,Object>> templates=(List<Map<String,Object>>)first.get("items");
            String resourceId=String.valueOf(templates.get(0).get("resourceId"));
            inspector.inspect("detail","template",resourceId,null,0,1);
            inspector.inspect("source","template",resourceId,null,0,1);
            @SuppressWarnings("unchecked") Map<String,Object> cases=inspector.inspect("list","case",null,null,450,50);
            assertEquals(200,first.get("total"));
            assertEquals(200,pageN.get("total"));
            assertEquals(500,cases.get("total"));
            assertEquals(50,((List<?>)pageN.get("items")).size());
            assertEquals(50,((List<?>)cases.get("items")).size());
            assertEquals(1,inspector.indexBuildCount(),
                    "first page, page N, detail, source, and case pagination should reuse one large package index");
        } finally { inspector.close(); }
    }

    @Test void enforcesTheSerializedPageResponseLimit() throws Exception {
        Path root=packageWithTemplate("bounded-response", "ITEM0", "description: item");
        for(int i=1;i<16;i++) {
            Path directory=Files.createDirectories(root.resolve("templates/ITEM"+i));
            writeUtf8(directory.resolve("template.yaml"),templateYaml("ITEM"+i,"description: item"));
        }
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",Collections.<String>emptyList(),256,1024);
        assertThrows(PackageResourceInspector.ResponseTooLargeException.class,
                ()->inspector.inspect("list","template",null,null,0,100));
    }

    @Test void missingOptionalTestcaseRootIsAnEmptyInventory() throws Exception {
        Path root=packageWithTemplate("missing-case-root", "PAYMENT", "description: item");
        Files.delete(root.resolve("testcase"));
        PackageResourceInspector inspector=new PackageResourceInspector(root,Paths.get("config/config.yaml"),"SIT",Collections.<String>emptyList(),65536,262144);
        Map<String,Object> page=inspector.inspect("list","case",null,null,0,10);
        assertTrue(((List<?>)page.get("items")).isEmpty());
        assertFalse(page.toString().contains("ATT-RESOURCE-CASE-ROOT-UNAVAILABLE"));
        assertFalse(page.toString().contains(root.toString()));
    }

    @Test void emptyPackageAndManifestOnlyPackageDiscoverSafelyWithoutCreatingOptionalRoots() throws Exception {
        Path sharedConfig=Paths.get("config/config.yaml").toAbsolutePath();
        assertTrue(Files.isRegularFile(sharedConfig));
        for(String name:Arrays.asList("empty-package","manifest-only-package")) {
            Path root=Files.createDirectory(temp.resolve(name));
            if(name.startsWith("manifest"))writeUtf8(root.resolve("package.yaml"),"schemaVersion: att-package/v1\n");
            PackageResourceInspector inspector=new PackageResourceInspector(root,sharedConfig,"SIT",Collections.emptyList(),65536,262144);
            @SuppressWarnings("unchecked") Map<String,Object> catalog=inspector.inspectLoadCatalog(null,0,100,null);
            assertTrue(((List<?>)catalog.get("items")).isEmpty(),catalog.toString());
            assertEquals(0,catalog.get("total"));
            assertNull(catalog.get("nextOffset"));
            assertTrue(String.valueOf(catalog.get("revisionDigest")).matches("[a-f0-9]{64}"));
            @SuppressWarnings("unchecked") Map<String,Object> resources=inspector.inspect("list",null,null,null,0,100);
            @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)resources.get("items");
            assertFalse(items.stream().anyMatch(item->"template".equals(item.get("type"))||"case".equals(item.get("type"))));
            try(java.util.stream.Stream<Path> children=Files.list(root)){assertEquals(name.startsWith("manifest")?Collections.singletonList("package.yaml"):Collections.<String>emptyList(),children.map(p->p.getFileName().toString()).sorted().collect(Collectors.toList()));}
        }
    }

    @Test void eachOptionalInventoryRootCanBePresentIndependentlyButInvalidRootsFailClosed() throws Exception {
        Path sharedConfig=Paths.get("config/config.yaml").toAbsolutePath();
        for(String rootName:Arrays.asList("templates","testcase","load")) {
            Path root=Files.createDirectory(temp.resolve("only-"+rootName));Files.createDirectory(root.resolve(rootName));
            PackageResourceInspector inspector=new PackageResourceInspector(root,sharedConfig,"SIT",Collections.emptyList(),65536,262144);
            if("load".equals(rootName))assertEquals(0,inspector.inspectLoadCatalog(null,0,100,null).get("total"));
            else assertNotNull(inspector.inspect("list",null,null,null,0,100));
        }
        for(String rootName:Arrays.asList("templates","testcase","load")) {
            Path root=Files.createDirectory(temp.resolve("invalid-"+rootName));writeUtf8(root.resolve(rootName),"not a directory");
            PackageResourceInspector inspector=new PackageResourceInspector(root,sharedConfig,"SIT",Collections.emptyList(),65536,262144);
            PackageResourceInspector.InvalidResourceRootException invalid=rootName.equals("load")
                    ?assertThrows(PackageResourceInspector.InvalidResourceRootException.class,()->inspector.inspectLoadCatalog(null,0,100,null))
                    :assertThrows(PackageResourceInspector.InvalidResourceRootException.class,()->inspector.inspect("list",null,null,null,0,100));
            assertFalse(invalid.getMessage().contains(root.toString()));
            assertTrue(invalid.field().contains(rootName.equals("templates")?"templatesRoot":rootName.equals("testcase")?"testcaseRoot":"load"));
        }
    }

    @Test void inaccessibleOptionalRootAncestorIsNotTreatedAsMissing() throws Exception {
        Path root=Files.createDirectories(temp.resolve("inaccessible-optional-root"));
        Path restricted=Files.createDirectory(root.resolve("restricted"));
        Path templates=Files.createDirectory(restricted.resolve("templates"));
        writeUtf8(templates.resolve("sentinel.yaml"),templateYaml("SENTINEL","description: inaccessible"));
        Files.createDirectory(root.resolve("testcase"));
        writeUtf8(root.resolve("package.yaml"),"schemaVersion: att-package/v1\nresources:\n  templatesRoot: restricted/templates\n");
        Path sharedConfig=Files.createDirectories(temp.resolve("runtime/config")).resolve("config.yaml");
        writeUtf8(sharedConfig,"schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments:\n  SIT: {}\n"
                +"testcase:\n  root: testcase\ntemplates:\n  root: templates\n");
        PackageResourceInspector inspector=new PackageResourceInspector(root,sharedConfig,"SIT",Collections.emptyList(),65536,262144);
        PackageResourceResolver resolver=new PackageResourceResolver(root);
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.getFileStore(root).supportsFileAttributeView("posix"),
                "This regression requires POSIX directory permissions");
        Set<PosixFilePermission> originalPermissions=Files.getPosixFilePermissions(restricted);
        try {
            Files.setPosixFilePermissions(restricted,EnumSet.of(PosixFilePermission.OWNER_READ,PosixFilePermission.OWNER_WRITE));
            boolean traversalDenied=false;
            try { Files.readAttributes(templates,BasicFileAttributes.class,java.nio.file.LinkOption.NOFOLLOW_LINKS); }
            catch(AccessDeniedException expected) { traversalDenied=true; }
            org.junit.jupiter.api.Assumptions.assumeTrue(traversalDenied,
                    "This regression requires a non-root account that cannot traverse the restricted directory");
            assertThrows(IllegalArgumentException.class,()->resolver.internalCandidate(templates));
            assertThrows(PackageResourceInspector.InvalidResourceRootException.class,
                    ()->inspector.inspect("list","template",null,null,0,10));
        } finally {
            Files.setPosixFilePermissions(restricted,originalPermissions);
        }
    }

    @Test void templateCatalogRevisionIsStableAcrossEnvironmentAndSourcesAreNotLegacyScenarios() throws Exception {
        Path root=packageWithQuickLoadTargets("new-template-catalog");
        Path source=Files.createDirectories(root.resolve("load/templates")).resolve("vu.yaml");
        writeUtf8(source,new org.yaml.snakeyaml.Yaml().dump(att.load.LoadTemplateCatalog.builtin("multi-vu")));
        PackageResourceInspector discovery=new PackageResourceInspector(root,root.resolve("config/config.yaml"),null,Collections.<String>emptyList(),65536,262144);
        PackageResourceInspector selected=new PackageResourceInspector(root,root.resolve("config/config.yaml"),"SIT",Collections.<String>emptyList(),65536,262144);
        assertEquals(discovery.inspectLoadTemplates(null,0,100).get("revisionDigest"),selected.inspectLoadTemplates(null,0,100).get("revisionDigest"));
        assertEquals(0,((List<?>)selected.inspectLoadCatalog(null,0,100,null).get("items")).size());
        Map<String,Object> policy=selected.inspectQuickLoadPolicy("virtualUsers","catalog:builtin:single-vu");
        assertEquals("att-load/v1.9",((Map<?,?>)policy.get("policy")).get("schemaVersion"));
        assertThrows(IllegalArgumentException.class,()->selected.inspectQuickLoadPolicy("arrivalRate","catalog:builtin:single-vu"));
    }

    private Path packageWithTemplate(String directory,String name,String extraField) throws Exception {
        Path root=Files.createDirectories(temp.resolve(directory));
        Files.createDirectories(root.resolve("config"));Files.createDirectories(root.resolve("templates"));Files.createDirectories(root.resolve("testcase"));
        writeUtf8(root.resolve("config/config.yaml"),"schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments:\n  SIT: {}\ntestcase:\n  root: testcase\ntemplates:\n  root: templates\n");
        Path template=Files.createDirectories(root.resolve("templates").resolve(name)).resolve("template.yaml");
        writeUtf8(template,templateYaml(name,extraField));
        att.TestSchemas.install(root);
        return root;
    }

    private boolean cachedSnapshotIsFresh(PackageResourceInspector inspector) throws Exception {
        java.lang.reflect.Field cachedField=PackageResourceInspector.class.getDeclaredField("cachedIndex");cachedField.setAccessible(true);
        Object cached=cachedField.get(inspector);
        java.lang.reflect.Field watchField=PackageResourceInspector.class.getDeclaredField("packageWatch");watchField.setAccessible(true);
        Object watch=watchField.get(inspector);
        java.lang.reflect.Method method=PackageResourceInspector.class.getDeclaredMethod("cachedSnapshotIsFresh",cached.getClass(),watch.getClass());
        method.setAccessible(true);
        return (Boolean)method.invoke(inspector,cached,watch);
    }

    private void alignCachedIndexVersionWithWatcher(PackageResourceInspector inspector) throws Exception {
        long version=inspector.packageChangeVersion();
        java.lang.reflect.Field field=PackageResourceInspector.class.getDeclaredField("cachedIndexVersion");field.setAccessible(true);
        field.setLong(inspector,version);
    }

    private Path packageWithQuickLoadTargets(String directory) throws Exception {
        Path root=packageWithTemplate(directory,"FORM","description: Quick Load targets");
        writeUtf8(root.resolve("config/config.yaml"),"schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments:\n  SIT: {}\n"
                +"testcase:\n  root: testcase\ntemplates:\n  root: templates\ntools:\n  echo:\n    name: Echo\n    description: Quick Load Tool target\n"
                +"    command: [echo, \"${input.value}\"]\n    stdoutFormat: text\n    arguments:\n      value:\n        name: Value\n        description: Value\n        required: false\n");
        Path flow=Files.createDirectories(root.resolve("templates/flows/demo")).resolve("flow.yaml");
        writeUtf8(flow,"schemaVersion: att-flow/v3.6\nid: FLOW.v1\nname: Flow target\ndescription: Quick Load Flow target\nactions:\n  log:\n"
                +"    type: log\n    message: load-flow-smoke\n");
        Files.createDirectories(root.resolve("config/tools"));
        return root;
    }

    private Path packageWithCaseWorkbook(String directory, int rows) throws Exception {
        Path root=packageWithTemplate(directory,"TARGET","description: harmless");
        Path suite=Files.createDirectories(root.resolve("testcase")).resolve("cases.xlsx");
        writeUtf8(root.resolve("testcase/cases.yaml"),"schemaVersion: att-sidecar/v2.2\nid: cases\nexcel:\n  sheet: Cases\n  caseId: Case ID\n  tags: Tags\n  dataColumns: payload=Payload\nstages:\n  - key: invoke\n    template: Template\n    dataColumns: request=Request\n");
        try (Workbook workbook=new XSSFWorkbook(); OutputStream output=Files.newOutputStream(suite)) {
            Sheet sheet=workbook.createSheet("Cases");
            Row header=sheet.createRow(0);
            String[] columns={"Case ID","Tags","Payload","Template","Request"};
            for(int i=0;i<columns.length;i++)header.createCell(i).setCellValue(columns[i]);
            for(int i=0;i<rows;i++) {
                Row row=sheet.createRow(i+1);
                row.createCell(0).setCellValue("CASE_"+i);row.createCell(1).setCellValue("smoke");
                row.createCell(2).setCellValue("customer account 123456789");row.createCell(3).setCellValue("TARGET");
                row.createCell(4).setCellValue("temporary credential violet-123");
            }
            workbook.write(output);
        }
        return root;
    }

    private static Map<String,Object> mapOf(Object... entries) {
        Map<String,Object> values=new LinkedHashMap<>();
        for(int i=0;i<entries.length;i+=2) values.put((String)entries[i],entries[i+1]);
        return values;
    }

    private static String templateYaml(String name,String extraField) {
        return "schemaVersion: att-template/v3.6\nname: "+name+"\n"+extraField+"\nactions:\n  note:\n    type: log\n    message: safe\n";
    }

    private static Path writeUtf8(Path path,String text) throws Exception {
        Path written=Files.write(path,text.getBytes(StandardCharsets.UTF_8));
        if ("config.yaml".equals(path.getFileName().toString())
                && (text.contains("\ntools:") || text.contains("\ntoolGroups:")))
            att.TestPackageTools.migrate(path,path.toAbsolutePath().getParent().getParent());
        return written;
    }

    private static String repeat(char value,int count) {
        StringBuilder result=new StringBuilder(count);
        for(int i=0;i<count;i++)result.append(value);
        return result.toString();
    }
}
