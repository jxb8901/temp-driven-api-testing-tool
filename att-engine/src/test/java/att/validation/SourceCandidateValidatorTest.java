package att.validation;

import att.server.api.source.SourceManagementContracts.CandidateValidation;
import att.server.api.source.SourceManagementContracts.DependencyKind;
import att.server.api.source.SourceManagementContracts.DependencyReference;
import att.server.api.source.SourceManagementContracts.Domain;
import att.server.api.source.SourceManagementContracts.EffectiveResolution;
import att.server.api.source.SourceManagementContracts.RevisionIdentity;
import att.server.api.source.SourceManagementContracts.RevisionKind;
import att.server.api.source.SourceManagementContracts.RevisionSet;
import att.server.api.source.SourceManagementContracts.ValidationState;
import att.server.api.WorkerRequest;
import att.resource.PackageResourceInspector;
import att.config.SuiteConfigResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SourceCandidateValidatorTest {
    private static final String FINGERPRINT = repeat('a');
    @TempDir Path temp;
    private Path runtimeRoot;
    private Path configFile;
    private Path firstPackage;
    private SourceCandidateValidator validator;

    @BeforeEach void setUp() throws Exception {
        runtimeRoot = Files.createDirectories(temp.resolve("runtime"));
        Files.createDirectories(runtimeRoot.resolve("config"));
        att.TestSchemas.install(runtimeRoot);
        configFile = runtimeRoot.resolve("config/config.yaml");
        write(configFile, "schemaVersion: att-config/v2.13\nenvironment: SIT\nenvironments:\n  SIT: {}\n");
        firstPackage = Files.createDirectories(temp.resolve("packages/first"));
        att.TestSchemas.install(firstPackage);
        Files.createDirectories(firstPackage.resolve("templates"));
        Files.createDirectories(firstPackage.resolve("flows"));
        Files.createDirectories(firstPackage.resolve("testcase"));
        write(firstPackage.resolve("package.yaml"), "schemaVersion: att-package/v1\ndefaultEnvironment: SIT\ntestdata: {descriptors: [testdata/customers.yaml]}\n");
        write(firstPackage.resolve("testdata/customers.yaml"),
                "schemaVersion: att-testdata/v1.0\nid: customers\nrecords: [{id: first-package}]\n");
        validator = new SourceCandidateValidator();
    }

    @Test void missingOptionalTemplateRootDoesNotBlockUnrelatedSourceClosure() throws Exception {
        Files.delete(firstPackage.resolve("templates"));
        EffectiveResolution resolution=validator.resolveEffective("first","SIT",firstPackage,
                configFile,runtimeRoot,revisions("first"));
        assertTrue(resolution.complete,resolution.diagnostics.toString());
        byte[] plans=validator.compileFileExpressionSnapshot(firstPackage,configFile,runtimeRoot,"SIT");
        assertTrue(plans.length>0,"An empty catalog still produces a valid compiled plan snapshot");

        // An existing unsafe root must not be silently interpreted as absent.
        Files.createSymbolicLink(firstPackage.resolve("templates"),firstPackage.resolve("flows"));
        assertThrows(Exception.class,()->validator.resolveEffective("first","SIT",firstPackage,
                configFile,runtimeRoot,revisions("first")));
    }

    @Test void defaultRunWithoutAnExcelSuiteDoesNotRequireATestcaseDirectory() throws Exception {
        Files.delete(firstPackage.resolve("testcase"));
        WorkerRequest selection=new WorkerRequest();selection.command="run";

        ExecutionSourceClosureResolver.Result captured=new ExecutionSourceClosureResolver().resolve("first","SIT",
                firstPackage,configFile,runtimeRoot,revisions("first"),Collections.singletonList(selection),null,null);

        assertTrue(captured.resolution.complete,captured.resolution.diagnostics.toString());
    }

    @Test void packageManifestMetricInventoriesAreIncludedInTheSourceClosure() throws Exception {
        String[] paths={"load/sut-metrics/sources/prom.yaml","load/sut-metrics/groups/app.yaml",
                "load/sut-metrics/profiles/smoke.yaml"};
        for(String path:paths)write(firstPackage.resolve(path),"schemaVersion: fixture/v1\nid: fixture\n");
        write(firstPackage.resolve("package.yaml"),"schemaVersion: att-package/v2\ndefaultEnvironment: SIT\n"
                +"observability:\n  metricSources: [load/sut-metrics/sources/prom.yaml]\n"
                +"  groups: [load/sut-metrics/groups/app.yaml]\n"
                +"  profiles: [load/sut-metrics/profiles/smoke.yaml]\n");

        EffectiveResolution resolution=validator.resolveEffective("first","SIT",firstPackage,
                configFile,runtimeRoot,revisions("first"));

        for(String path:paths)assertTrue(resolution.dependencies.stream().anyMatch(dependency->
                dependency.kind==DependencyKind.PACKAGE_RESOURCE&&path.equals(dependency.canonicalPath)),
                "Missing Package manifest dependency " + path);
    }

    @Test void validatesWholePackageAndKeepsSameNamedTestdataReferencesPackageScoped() throws Exception {
        Path secondPackage = Files.createDirectories(temp.resolve("packages/second"));
        att.TestSchemas.install(secondPackage);
        Files.createDirectories(secondPackage.resolve("templates"));
        Files.createDirectories(secondPackage.resolve("flows"));
        Files.createDirectories(secondPackage.resolve("testcase"));
        write(secondPackage.resolve("package.yaml"), "schemaVersion: att-package/v1\ndefaultEnvironment: SIT\ntestdata: {descriptors: [testdata/customers.yaml]}\n");
        write(secondPackage.resolve("testdata/customers.yaml"),
                "schemaVersion: att-testdata/v1.0\nid: customers\nrecords: [{id: second-package}]\n");

        CandidateValidation first = validator.validatePackage(firstPackage, configFile, runtimeRoot,
                "first", revisions("first"), FINGERPRINT);
        CandidateValidation second = validator.validatePackage(secondPackage, configFile, runtimeRoot,
                "second", revisions("second"), FINGERPRINT);
        assertEquals(Domain.PACKAGE_SOURCE, first.domain);
        assertEquals(ValidationState.VALID, first.state, describe(first));
        assertEquals(ValidationState.VALID, second.state, describe(second));
        assertEquals(RevisionKind.PACKAGE_SOURCE, first.revisions.packageSourceRevision.kind);
        assertEquals("first", first.revisions.packageSourceRevision.scopeId);
        assertNull(first.revisions.executionRevisionDigest,
                "Package validation covers multiple environments and must not publish one execution digest as universal");
        assertNotEquals(first.revisions.packageSourceRevision.revision, second.revisions.packageSourceRevision.revision);
        assertTrue(first.dependencies.stream().anyMatch(ref -> ref.kind == DependencyKind.TESTDATA
                && "first".equals(ref.packageId) && "customers".equals(ref.logicalId)));
        assertTrue(second.dependencies.stream().anyMatch(ref -> ref.kind == DependencyKind.TESTDATA
                && "second".equals(ref.packageId) && "customers".equals(ref.logicalId)));

        EffectiveResolution resolution = validator.resolveEffective("first", "SIT", firstPackage,
                configFile, runtimeRoot, revisions("first"));
        assertTrue(resolution.complete, resolution.diagnostics.toString());
        assertEquals(RevisionKind.PACKAGE_SOURCE, resolution.revisions.packageSourceRevision.kind);
        assertEquals(RevisionKind.EXECUTION_REVISION, resolution.revisions.executionRevisionDigest.kind);
        assertEquals("first@SIT", resolution.revisions.executionRevisionDigest.scopeId);
        assertNotEquals(resolution.revisions.packageSourceRevision.revision,
                resolution.revisions.executionRevisionDigest.revision);
        assertTrue(resolution.dependencies.stream().anyMatch(ref -> ref.kind == DependencyKind.MANIFEST
                && "first".equals(ref.packageId) && "package.yaml".equals(ref.logicalId)));
        assertTrue(resolution.dependencies.stream().allMatch(ref -> ref.packageId == null || "first".equals(ref.packageId)));
    }

    @Test void rejectsCentralConfigOutsideOnlineHotActivationAllowlist() throws Exception {
        write(configFile, "schemaVersion: att-config/v2.13\nenvironment: SIT\noutputDirectory: /srv/worker-output\nenvironments:\n  SIT: {}\n");
        CandidateValidation result = validator.validateCentralConfig(configFile, runtimeRoot,
                revisions("central"), FINGERPRINT);
        assertEquals(Domain.CENTRAL_RUNTIME_CONFIG, result.domain);
        assertEquals(ValidationState.INVALID, result.state);
        assertTrue(result.diagnostics.stream().anyMatch(item -> "ATT-CONFIG-ONLINE-UNSUPPORTED".equals(item.code)
                && "outputDirectory".equals(item.field)));
    }

    @Test void allowsUnchangedDeploymentOutputDirectoryWhenOtherConfigFieldsChange() throws Exception {
        Path baseline = temp.resolve("baseline/config.yaml");
        write(baseline, "schemaVersion: att-config/v2.15\nenvironment: SIT\nenvironments:\n  SIT: {}\noutputDirectory: output\n");
        write(configFile, "schemaVersion: att-config/v2.15\nenvironment: SIT\nenvironments:\n  SIT: {}\noutputDirectory: output\ntimeoutMs: 2400\n");
        CandidateValidation result = validator.validateCentralConfig(configFile, runtimeRoot, baseline,
                revisions("central"), FINGERPRINT);
        assertEquals(ValidationState.VALID, result.state, describe(result));

        for (String candidate : Arrays.asList(
                "schemaVersion: att-config/v2.15\nenvironment: SIT\nenvironments:\n  SIT: {}\noutputDirectory: reports\n",
                "schemaVersion: att-config/v2.15\nenvironment: SIT\nenvironments:\n  SIT: {}\n")) {
            write(configFile, candidate);
            CandidateValidation changed = validator.validateCentralConfig(configFile, runtimeRoot, baseline,
                    revisions("central"), FINGERPRINT);
            assertEquals(ValidationState.INVALID, changed.state, describe(changed));
            assertTrue(changed.diagnostics.stream().anyMatch(item -> "ATT-CONFIG-ONLINE-UNSUPPORTED".equals(item.code)
                    && "outputDirectory".equals(item.field)), describe(changed));
        }

        write(baseline, "schemaVersion: att-config/v2.15\nenvironment: SIT\nenvironments:\n  SIT: {}\n");
        write(configFile, "schemaVersion: att-config/v2.15\nenvironment: SIT\nenvironments:\n  SIT: {}\noutputDirectory: output\n");
        CandidateValidation added = validator.validateCentralConfig(configFile, runtimeRoot, baseline,
                revisions("central"), FINGERPRINT);
        assertEquals(ValidationState.INVALID, added.state, describe(added));
    }

    @Test void secretReferenceChangesHaveDistinctSafeSemanticFingerprints() throws Exception {
        Path helperDirectory = Files.createDirectories(runtimeRoot.resolve("config/httphelpers"));
        write(configFile, "schemaVersion: att-config/v2.13\nenvironment: SIT\nenvironments:\n  SIT: {}\n"
                + "httphelpers: [config/httphelpers/payments.yaml]\n");
        Path helper = helperDirectory.resolve("payments.yaml");
        write(helper, "schemaVersion: att-httphelper/v1.1\nid: payments\nbaseUrl: https://api.example.test\n"
                + "auth: {type: bearer, token: secret-ref-primary}\n");
        EffectiveResolution first = validator.resolveEffective("first", "SIT", firstPackage,
                configFile, runtimeRoot, revisions("first"));
        write(helper, "schemaVersion: att-httphelper/v1.1\nid: payments\nbaseUrl: https://api.example.test\n"
                + "auth: {type: bearer, token: secret-ref-secondary}\n");
        EffectiveResolution second = validator.resolveEffective("first", "SIT", firstPackage,
                configFile, runtimeRoot, revisions("first"));
        assertNotEquals(first.effectiveFingerprint, second.effectiveFingerprint);
        String safeProjection = first.semanticFingerprints.toString() + first.dependencies.toString();
        assertFalse(safeProjection.contains("secret-ref-primary"), safeProjection);
        assertTrue(first.complete, first.diagnostics.toString());
    }

    @Test void effectiveIdentityIncludesSameIdHelperSemanticsAndWorkbookParsingRules() throws Exception {
        Path helperDirectory = Files.createDirectories(runtimeRoot.resolve("config/httphelpers"));
        write(configFile, "schemaVersion: att-config/v2.13\nenvironment: SIT\nenvironments:\n  SIT: {}\n"
                + "httphelpers: [config/httphelpers/payments.yaml]\n");
        Path helper = helperDirectory.resolve("payments.yaml");
        write(helper, "schemaVersion: att-httphelper/v1.1\nid: payments\nbaseUrl: https://one.example.test\n"
                + "auth: {type: none}\n");
        String helperIdentity = new att.config.FrameworkConfigLoader()
                .loadDiscovery(configFile, runtimeRoot, firstPackage, null).effectiveConfiguration().identity();
        write(helper, "# display-only comment\nschemaVersion: att-httphelper/v1.1\nid: payments\n"
                + "baseUrl: https://one.example.test\nauth: {type: none}\n");
        String commentIdentity = new att.config.FrameworkConfigLoader()
                .loadDiscovery(configFile, runtimeRoot, firstPackage, null).effectiveConfiguration().identity();
        assertEquals(helperIdentity, commentIdentity);
        write(helper, "schemaVersion: att-httphelper/v1.1\nid: payments\nbaseUrl: https://two.example.test\n"
                + "auth: {type: none}\n");
        String endpointIdentity = new att.config.FrameworkConfigLoader()
                .loadDiscovery(configFile, runtimeRoot, firstPackage, null).effectiveConfiguration().identity();
        assertNotEquals(helperIdentity, endpointIdentity);

        Path workbook = firstPackage.resolve("testcase/orders.xlsx");
        Path sidecar = firstPackage.resolve("testcase/orders.yaml");
        write(sidecar, "schemaVersion: att-sidecar/v2.2\nid: orders\n"
                + "excel: {sheet: Cases, caseId: Case ID, tags: Tags, headerRows: 1}\n"
                + "stages: [{key: invoke, template: Payment}]\n");
        att.config.FrameworkConfig global = new att.config.FrameworkConfigLoader()
                .loadDiscovery(configFile, runtimeRoot, firstPackage, null);
        String workbookIdentity = new SuiteConfigResolver(firstPackage, global).resolve(workbook)
                .effectiveConfiguration().identity();
        write(sidecar, "schemaVersion: att-sidecar/v2.2\nid: orders\n"
                + "excel: {sheet: Cases, caseId: External ID, tags: Tags, headerRows: 2}\n"
                + "stages: [{key: invoke, template: Payment}]\n");
        String changedWorkbookIdentity = new SuiteConfigResolver(firstPackage, global).resolve(workbook)
                .effectiveConfiguration().identity();
        assertNotEquals(workbookIdentity, changedWorkbookIdentity);
    }

    @Test void packageToolDescriptorsAndReferencedScriptsEnterAcceptedExecutionClosure() throws Exception {
        Path group = Files.createDirectories(firstPackage.resolve("tools/sample"));
        write(group.resolve("tool-group.yaml"), "schemaVersion: att-tool-group/v3.0\nid: sample\n"
                + "name: Sample Tools\ndescription: Group\nscript: [./tools/dispatcher.sh]\ntools: [request.yaml]\n");
        write(group.resolve("request.yaml"), "schemaVersion: att-tool/v1\nid: request\nname: Request\n"
                + "description: Request Tool\ncommand: [bash, ./tools/member.sh]\nstdoutFormat: text\n");
        write(firstPackage.resolve("tools/dispatcher.sh"), "#!/bin/sh\necho dispatch\n");
        write(firstPackage.resolve("tools/member.sh"), "#!/bin/sh\necho member\n");

        EffectiveResolution resolution = validator.resolveEffective("first", "SIT", firstPackage,
                configFile, runtimeRoot, revisions("first"));
        assertTrue(resolution.complete, resolution.diagnostics.toString());
        java.util.Set<String> toolPaths = resolution.dependencies.stream()
                .filter(item -> item.kind == DependencyKind.TOOL)
                .map(item -> item.canonicalPath)
                .collect(java.util.stream.Collectors.toSet());
        assertTrue(toolPaths.contains("tools/sample/tool-group.yaml"), toolPaths.toString());
        assertTrue(toolPaths.contains("tools/sample/request.yaml"), toolPaths.toString());
        assertTrue(toolPaths.contains("tools/dispatcher.sh"), toolPaths.toString());
        assertTrue(toolPaths.contains("tools/member.sh"), toolPaths.toString());
    }

    @Test void unchangedTemplateInboundFileReferenceIsValidatedAgainstWholeCandidate() throws Exception {
        Path templateDirectory = Files.createDirectories(firstPackage.resolve("templates/lookup"));
        write(templateDirectory.resolve("template.yaml"), "schemaVersion: att-template/v3.6\nname: Lookup\ndescription: Lookup\nactions:\n"
                + "  read: {type: assign, name: payload, expression: '&{./missing.txt}'}\n");
        CandidateValidation result = validator.validatePackage(firstPackage, configFile, runtimeRoot,
                "first", revisions("first"), FINGERPRINT);
        assertEquals(ValidationState.INVALID, result.state, result.diagnostics.toString());
        assertTrue(result.diagnostics.stream().anyMatch(item -> "ATT-FILE-REFERENCE-INVALID".equals(item.code)
                || "ATT-FILE-REFERENCE-MISSING".equals(item.code)
                || (item.logicalPath != null && item.logicalPath.contains("template.yaml"))), describe(result));
    }

    @Test void effectiveResolutionRetainsEveryCallerForOneCanonicalFile() throws Exception {
        Path shared=firstPackage.resolve("files/shared.txt");write(shared,"one immutable File value\n");
        for(String templateId:Arrays.asList("one","two")) {
            Path directory=Files.createDirectories(firstPackage.resolve("templates").resolve(templateId));
            write(directory.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: "+templateId
                    +"\ndescription: Shared File caller\nactions:\n  read: {type: log, message: '&{../../files/shared.txt}'}\n");
        }
        Path flowDirectory=Files.createDirectories(firstPackage.resolve("templates/flows/shared"));
        write(flowDirectory.resolve("flow.yaml"),"schemaVersion: att-flow/v3.6\nid: common.shared.v1\nname: Shared\n"
                +"description: Two Flow action callers\nactions:\n"
                +"  first: {type: log, message: '&{../../../files/shared.txt}'}\n"
                +"  second: {type: log, message: '&{../../../files/shared.txt}'}\n");
        Path flowCaller=Files.createDirectories(firstPackage.resolve("templates/flow-caller"));
        write(flowCaller.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: FlowCaller\ndescription: Flow caller\n"
                +"actions:\n  invoke: {type: flow, use: common.shared.v1}\n");
        EffectiveResolution resolution=validator.resolveEffective("first","SIT",firstPackage,
                configFile,runtimeRoot,revisions("first"));
        assertTrue(resolution.complete,resolution.diagnostics.toString());
        java.util.List<DependencyReference> callers=resolution.dependencies.stream().filter(ref->ref.kind==DependencyKind.FILE
                &&"files/shared.txt".equals(ref.canonicalPath)).collect(java.util.stream.Collectors.toList());
        assertEquals(6,callers.size(),callers.stream().map(ref->ref.canonicalPath+"|"+ref.callSite)
                .collect(java.util.stream.Collectors.toList()).toString());
        assertEquals(1,callers.stream().map(ref->ref.sourceFingerprint).distinct().count());
        assertEquals(6,callers.stream().map(ref->ref.callSite).distinct().count());
        assertTrue(callers.stream().anyMatch(ref->ref.callSite.contains("templates/one")));
        assertTrue(callers.stream().anyMatch(ref->ref.callSite.contains("templates/two")));
        assertTrue(callers.stream().anyMatch(ref->ref.callSite.contains("templates/flow-caller")));
        assertTrue(callers.stream().anyMatch(ref->ref.callSite.contains("flow.yaml#actions[first]")));
        assertTrue(callers.stream().anyMatch(ref->ref.callSite.contains("flow.yaml#actions[second]")));

        byte[] compiled=validator.compileFileExpressionSnapshot(firstPackage,configFile,runtimeRoot,"SIT");
        att.template.FileExpressionResolver.FileExpressionSnapshot restored=
                att.template.FileExpressionResolver.FileExpressionSnapshot.restore(firstPackage,compiled);
        java.util.List<att.template.FileExpressionResolver.CompiledFileDependency> plans=restored.dependencies();
        assertEquals(3,plans.size(),plans.toString());
        assertEquals(3,plans.stream().map(att.template.FileExpressionResolver.CompiledFileDependency::sourceDirectory)
                .distinct().count());
    }

    @Test void unrelatedInvalidTemplateDoesNotBlockFileSnapshotForValidResources() throws Exception {
        write(firstPackage.resolve("files/selected.txt"),"selected source bytes\n");
        Path selected=Files.createDirectories(firstPackage.resolve("templates/selected"));
        write(selected.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: Selected\n"
                +"description: Valid execution target\nactions:\n  read: {type: log, message: '&{../../files/selected.txt}'}\n");
        Path unrelated=Files.createDirectories(firstPackage.resolve("templates/unrelated"));
        write(unrelated.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: Unrelated\nactions: []\n");

        EffectiveResolution resolution=validator.resolveEffective("first","SIT",firstPackage,
                configFile,runtimeRoot,revisions("first"));
        assertTrue(resolution.complete,resolution.diagnostics.toString());
        assertTrue(resolution.dependencies.stream().anyMatch(ref->ref.kind==DependencyKind.FILE
                &&"files/selected.txt".equals(ref.canonicalPath)));

        byte[] compiled=validator.compileFileExpressionSnapshot(firstPackage,configFile,runtimeRoot,"SIT");
        att.template.FileExpressionResolver.FileExpressionSnapshot restored=
                att.template.FileExpressionResolver.FileExpressionSnapshot.restore(firstPackage,compiled);
        assertEquals(1,restored.dependencies().size(),restored.dependencies().toString());
        assertEquals("files/selected.txt",restored.dependencies().get(0).logicalPath());
    }

    @Test void compiledPlansPinAuthoredLocatorAcrossDescriptorEdit() throws Exception {
        write(firstPackage.resolve("files/alpha.txt"),"alpha\n");
        write(firstPackage.resolve("files/beta.txt"),"beta\n");
        Path selected=Files.createDirectories(firstPackage.resolve("templates/locator"));
        write(selected.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: Locator\n"
                +"description: Locator A\nactions:\n  read: {type: log, message: '&{../../files/alpha.txt}'}\n");
        SourceCandidateValidator.ExecutionFileRoot root=
                new SourceCandidateValidator.ExecutionFileRoot("template","Locator");
        byte[] accepted=validator.compileFileExpressionSnapshot(firstPackage,configFile,runtimeRoot,"SIT",
                Collections.singletonList(root));
        att.template.FileExpressionResolver.FileExpressionSnapshot pinned=
                att.template.FileExpressionResolver.FileExpressionSnapshot.restore(firstPackage,accepted);
        assertEquals(1,pinned.dependencies().size());
        assertEquals("files/alpha.txt",pinned.dependencies().get(0).logicalPath());

        write(selected.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: Locator\n"
                +"description: Locator B\nactions:\n  read: {type: log, message: '&{../../files/beta.txt}'}\n");
        byte[] revalidated=validator.compileFileExpressionSnapshot(firstPackage,configFile,runtimeRoot,"SIT",
                Collections.singletonList(root));
        att.template.FileExpressionResolver.FileExpressionSnapshot current=
                att.template.FileExpressionResolver.FileExpressionSnapshot.restore(firstPackage,revalidated);
        assertEquals("files/beta.txt",current.dependencies().get(0).logicalPath());

        att.template.FileExpressionResolver.FileExpressionSnapshot stillPinned=
                att.template.FileExpressionResolver.FileExpressionSnapshot.restore(firstPackage,accepted);
        assertEquals("files/alpha.txt",stillPinned.dependencies().get(0).logicalPath(),
                "Accepted compiled plans keep locator A after the authored descriptor moves to locator B");
    }

    @Test void missingSelectedRootFailsClosedAndDiffersFromZeroFileExpressions() throws Exception {
        Path empty=Files.createDirectories(firstPackage.resolve("templates/empty"));
        write(empty.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: Empty\n"
                +"description: Resolved root with no File Expressions\nactions:\n  show: {type: log, message: ok}\n");
        SourceCandidateValidator.ExecutionFileRoot emptyRoot=
                new SourceCandidateValidator.ExecutionFileRoot("template","Empty");
        byte[] emptyPlans=validator.compileFileExpressionSnapshot(firstPackage,configFile,runtimeRoot,"SIT",
                Collections.singletonList(emptyRoot));
        assertEquals(0,att.template.FileExpressionResolver.FileExpressionSnapshot.restore(firstPackage,emptyPlans)
                .dependencies().size());

        SourceCandidateValidator.ExecutionFileRoot missing=
                new SourceCandidateValidator.ExecutionFileRoot("template","DoesNotExist");
        SourceCandidateValidator.UnresolvedExecutionRootException unresolved=assertThrows(
                SourceCandidateValidator.UnresolvedExecutionRootException.class,
                ()->validator.compileFileExpressionSnapshot(firstPackage,configFile,runtimeRoot,"SIT",
                        Collections.singletonList(missing)));
        assertEquals("template",unresolved.rootType);
        assertEquals("DoesNotExist",unresolved.rootId);

        SourceCandidateValidator.ExecutionFileRoot byPath=
                new SourceCandidateValidator.ExecutionFileRoot("template","empty");
        byte[] aliasPlans=validator.compileFileExpressionSnapshot(firstPackage,configFile,runtimeRoot,"SIT",
                Collections.singletonList(byPath));
        assertEquals(0,att.template.FileExpressionResolver.FileExpressionSnapshot.restore(firstPackage,aliasPlans)
                .dependencies().size(),"Canonical path and symbolic name resolve the same Template root");

        Path nestedMissing=Files.createDirectories(firstPackage.resolve("flows/nested-missing"));
        write(nestedMissing.resolve("flow.yaml"),"schemaVersion: att-flow/v3.6\nid: nested.missing.v1\nname: NestedMissing\n"
                +"description: Nested required Flow that is incomplete\nactions:\n"
                +"  missing: {type: log, message: '&{./gone.xml}'}\n");
        write(empty.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: Empty\n"
                +"description: Calls a nested Flow with a missing File Expression\nactions:\n"
                +"  nested: {type: flow, use: nested.missing.v1}\n");
        assertThrows(Exception.class,()->validator.compileFileExpressionSnapshot(firstPackage,configFile,runtimeRoot,"SIT",
                Collections.singletonList(emptyRoot)),
                "Nested required Flow File Expression failures fail closed for the selected root");
    }

    @Test void selectedExecutionIgnoresUnrelatedMissingFileExpression() throws Exception {
        write(firstPackage.resolve("files/selected.txt"),"selected source bytes\n");
        Path selected=Files.createDirectories(firstPackage.resolve("templates/selected"));
        write(selected.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: Selected\n"
                +"description: Valid execution target\nactions:\n  read: {type: log, message: '&{../../files/selected.txt}'}\n");
        Path nested=Files.createDirectories(firstPackage.resolve("flows/nested"));
        write(nested.resolve("payload.xml"),"<ok/>\n");
        write(nested.resolve("flow.yaml"),"schemaVersion: att-flow/v3.6\nid: selected.nested.v1\nname: Nested\n"
                +"description: Reachable nested Flow\nactions:\n  body: {type: log, message: '&{./payload.xml}'}\n");
        write(selected.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: Selected\n"
                +"description: Valid execution target\nactions:\n"
                +"  read: {type: log, message: '&{../../files/selected.txt}'}\n"
                +"  nested: {type: flow, use: selected.nested.v1}\n");
        Path broken=Files.createDirectories(firstPackage.resolve("flows/broken"));
        write(broken.resolve("flow.yaml"),"schemaVersion: att-flow/v3.6\nid: unrelated.broken.v1\nname: Broken\n"
                +"description: Unrelated missing File Expression\nactions:\n"
                +"  missing: {type: log, message: '&{./does-not-exist.xml}'}\n");

        SourceCandidateValidator.ExecutionFileRoot root=
                new SourceCandidateValidator.ExecutionFileRoot("template","Selected");
        EffectiveResolution selectedResolution=validator.resolveEffective("first","SIT",firstPackage,
                configFile,runtimeRoot,revisions("first"),null,null,Collections.singletonList(root));
        assertTrue(selectedResolution.complete,selectedResolution.diagnostics.toString());
        assertTrue(selectedResolution.dependencies.stream().anyMatch(ref->ref.kind==DependencyKind.FILE
                &&"files/selected.txt".equals(ref.canonicalPath)));
        assertTrue(selectedResolution.dependencies.stream().anyMatch(ref->ref.kind==DependencyKind.FILE
                &&"flows/nested/payload.xml".equals(ref.canonicalPath)));
        assertTrue(selectedResolution.dependencies.stream().noneMatch(ref->ref.kind==DependencyKind.FILE
                &&(String.valueOf(ref.logicalId).contains("does-not-exist")
                ||String.valueOf(ref.canonicalPath).contains("does-not-exist"))),
                selectedResolution.dependencies.toString());

        byte[] compiled=validator.compileFileExpressionSnapshot(firstPackage,configFile,runtimeRoot,"SIT",
                Collections.singletonList(root));
        att.template.FileExpressionResolver.FileExpressionSnapshot restored=
                att.template.FileExpressionResolver.FileExpressionSnapshot.restore(firstPackage,compiled);
        assertTrue(restored.dependencies().stream().anyMatch(dep->"files/selected.txt".equals(dep.logicalPath())));
        assertTrue(restored.dependencies().stream().anyMatch(dep->"flows/nested/payload.xml".equals(dep.logicalPath())));
        assertTrue(restored.dependencies().stream().noneMatch(dep->dep.logicalPath()!=null
                &&dep.logicalPath().contains("does-not-exist")));

        assertThrows(Exception.class,()->validator.compileFileExpressionSnapshot(firstPackage,configFile,runtimeRoot,"SIT"),
                "Whole-catalog capture must still fail closed on the unrelated missing File Expression");
        CandidateValidation whole=validator.validatePackage(firstPackage,configFile,runtimeRoot,
                "first",revisions("first"),FINGERPRINT);
        assertNotEquals(ValidationState.VALID,whole.state,describe(whole));
    }

    @Test void selectedHelperCallRemainsAHelperDependencyAndDoesNotEnterToolLookup() throws Exception {
        Path helper=runtimeRoot.resolve("config/dbhelpers/orders.yaml");
        write(helper,
                "schemaVersion: att-dbhelper/v2.6\nid: orders\nname: Orders\ndescription: Orders\n"
                +"connection: {url: 'jdbc:att-test:unused', username: unused, password: unused, driverClass: org.postgresql.Driver, readOnly: true, isolation: readCommitted, properties: {}}\n"
                +"statement: {timeoutSeconds: 30}\ntransaction: {scope: case, onEnd: rollback}\n"
                +"evidence: {sql: hash, parameters: masked}\n");
        write(configFile,"schemaVersion: att-config/v2.13\nenvironment: SIT\nenvironments:\n  SIT:\n    dbhelpers: [config/dbhelpers/orders.yaml]\n");
        Path selected=Files.createDirectories(firstPackage.resolve("templates/Selected"));
        write(selected.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: Selected\n"
                +"description: Configured helper dependency\nactions:\n"
                +"  query: {type: tool, call: \"#{db.orders.scalar(sql='select 1')}\"}\n");
        write(firstPackage.resolve("tools/unrelated.yaml"),"schemaVersion: att-tool/v1\nid: unrelated\n"
                +"name: Unrelated\ndescription: Invalid unrelated Tool\ncall: \"#{upper('bad')}\"\ncommand: [echo, bad]\n");

        WorkerRequest selection=new WorkerRequest();
        selection.target=selectionTarget("template","Selected");
        EffectiveResolution selectedResolution=new ExecutionSourceClosureResolver().resolve("first","SIT",
                firstPackage,configFile,runtimeRoot,revisions("first"),Collections.singletonList(selection),null,null)
                .resolution;

        assertTrue(selectedResolution.complete,selectedResolution.diagnostics.toString());
        assertTrue(selectedResolution.bindings.stream().anyMatch(binding->binding.kind==DependencyKind.HELPER
                &&"orders".equals(binding.logicalId)),selectedResolution.bindings.toString());
        assertFalse(selectedResolution.bindings.stream().anyMatch(binding->binding.kind==DependencyKind.TOOL
                &&"db.orders.scalar".equals(binding.logicalId)),selectedResolution.bindings.stream()
                        .map(binding->binding.kind+":"+binding.logicalId+":"+binding.relationship)
                        .collect(java.util.stream.Collectors.toList()).toString());
        assertTrue(selectedResolution.bindings.stream().anyMatch(binding->binding.kind==DependencyKind.HELPER
                &&"config/dbhelpers/orders.yaml".equals(binding.canonicalPath)),selectedResolution.bindings.toString());
        assertThrows(Exception.class,()->new att.config.FrameworkConfigLoader().load(
                configFile,runtimeRoot,firstPackage,"SIT"),
                "Strict effective configuration still rejects an unrelated schema-invalid Tool");
    }

    @Test void selectedHelperBackedPackageToolAliasRetainsToolAndHelperDependencies() throws Exception {
        Path helper=runtimeRoot.resolve("config/dbhelpers/orders.yaml");
        write(helper,"schemaVersion: att-dbhelper/v2.6\nid: orders\nname: Orders\ndescription: Orders\n"
                +"connection: {url: 'jdbc:att-test:unused', username: unused, password: unused, driverClass: org.postgresql.Driver, readOnly: true, isolation: readCommitted, properties: {}}\n"
                +"statement: {timeoutSeconds: 30}\ntransaction: {scope: case, onEnd: rollback}\n"
                +"evidence: {sql: hash, parameters: masked}\n");
        write(configFile,"schemaVersion: att-config/v2.13\nenvironment: SIT\nenvironments:\n  SIT:\n"
                +"    dbhelpers: [config/dbhelpers/orders.yaml]\n");
        Path toolGroup=firstPackage.resolve("tools/orders");
        write(toolGroup.resolve("tool-group.yaml"),"schemaVersion: att-tool-group/v3.0\nid: orders\n"
                +"name: Orders\ndescription: Helper-backed aliases\ntools: [read.yaml]\n");
        write(toolGroup.resolve("read.yaml"),"schemaVersion: att-tool/v1\nid: read\n"
                +"name: Read orders\ndescription: Helper-backed alias\ncall: \"#{db.orders.scalar(sql='select 1')}\"\narguments: {}\n");
        Path selected=Files.createDirectories(firstPackage.resolve("templates/flows/selected"));
        write(selected.resolve("flow.yaml"),"schemaVersion: att-flow/v3.6\nid: selected.alias.v1\nname: Selected alias\n"
                +"description: Flow using a helper-backed Package Tool\nactions:\n"
                +"  query: {type: tool, call: \"#{orders.read()}\"}\n");

        WorkerRequest selection=new WorkerRequest();
        selection.target=selectionTarget("flow","selected.alias.v1");
        EffectiveResolution resolution=new ExecutionSourceClosureResolver().resolve("first","SIT",
                firstPackage,configFile,runtimeRoot,revisions("first"),Collections.singletonList(selection),null,null)
                .resolution;

        assertTrue(resolution.complete,resolution.diagnostics.toString());
        assertTrue(resolution.bindings.stream().anyMatch(binding->binding.kind==DependencyKind.TOOL
                &&"tools/orders/read.yaml".equals(binding.canonicalPath)),resolution.bindings.toString());
        assertTrue(resolution.bindings.stream().anyMatch(binding->binding.kind==DependencyKind.HELPER
                &&"config/dbhelpers/orders.yaml".equals(binding.canonicalPath)),resolution.bindings.toString());
        assertFalse(resolution.bindings.stream().anyMatch(binding->binding.kind==DependencyKind.TOOL
                &&"db.orders.scalar".equals(binding.logicalId)),resolution.bindings.toString());
    }

    @Test void selectedSymbolicTemplateNameResolvesToItsCanonicalDirectory() throws Exception {
        Path selected=Files.createDirectories(firstPackage.resolve("templates/payments/settle"));
        write(selected.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: Settlement\n"
                +"description: Folder differs from its symbolic name\nactions:\n  show: {type: log, message: ok}\n");
        WorkerRequest selection=new WorkerRequest();
        selection.target=selectionTarget("template","Settlement");

        ExecutionSourceClosureResolver.Result result=new ExecutionSourceClosureResolver().resolve("first","SIT",
                firstPackage,configFile,runtimeRoot,revisions("first"),Collections.singletonList(selection),null,null);

        assertTrue(result.resolution.complete,result.resolution.diagnostics.toString());
        assertTrue(result.sourcePaths.contains("templates/payments/settle/template.yaml"),result.sourcePaths.toString());
    }

    @Test void selectedResourceClosureIgnoresUnrelatedWorkbookLimit() throws Exception {
        Path selected=Files.createDirectories(firstPackage.resolve("templates/Selected"));
        write(selected.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: Selected\n"
                +"description: Scoped execution target\nactions:\n  show: {type: log, message: selected}\n");
        for(int i=0;i<501;i++) write(firstPackage.resolve("testcase/unrelated-"+i+".xlsx"),"");

        PackageResourceInspector.ExecutionResourceRoot root=
                new PackageResourceInspector.ExecutionResourceRoot("template","Selected");
        try(PackageResourceInspector inspector=new PackageResourceInspector(firstPackage,configFile,"SIT",
                Collections.<String>emptyList(),65536,262144)) {
            List<java.util.Map<String,Object>> selectedResources=inspector.executionDependencyResources(Collections.singletonList(root));
            assertEquals(Collections.singletonList("Selected"),selectedResources.stream()
                    .map(item->String.valueOf(item.get("logicalId")))
                    .collect(java.util.stream.Collectors.toList()));
            PackageResourceInspector.ResourceLimitException fullInventory=assertThrows(
                    PackageResourceInspector.ResourceLimitException.class,
                    ()->inspector.visitDependencyResources(item->{}));
            assertEquals("resourceInspector.maxWorkbooks",fullInventory.limitName,
                    "Full inspection continues enforcing the whole-package workbook limit");
        }
    }

    @Test void selectedGroupedToolCapturesOriginalManifestAndMemberDescriptorsOnly() throws Exception {
        Path group=firstPackage.resolve("tools/sample");
        write(group.resolve("tool-group.yaml"),"schemaVersion: att-tool-group/v3.0\nid: sample\n"
                +"name: Sample\ndescription: Group closure\ntools: [selected.yaml, unrelated.yaml]\n");
        write(group.resolve("selected.yaml"),"schemaVersion: att-tool/v1\nid: selected\nname: Selected\n"
                +"description: Selected member\ncall: \"#{upper('ok')}\"\narguments: {}\n");
        write(group.resolve("unrelated.yaml"),"schemaVersion: att-tool/v1\nid: unrelated\nname: Unrelated\n"
                +"description: Unselected member\ncommand: [./tools/unrelated-member.sh]\nstdoutFormat: text\n");
        write(firstPackage.resolve("tools/unrelated-member.sh"),"#!/bin/sh\nexit 9\n");
        WorkerRequest selection=new WorkerRequest();
        selection.target=selectionTarget("tool","sample.selected");

        ExecutionSourceClosureResolver.Result closure=new ExecutionSourceClosureResolver().resolve("first","SIT",
                firstPackage,configFile,runtimeRoot,revisions("first"),Collections.singletonList(selection),null,null);

        assertTrue(closure.resolution.complete,closure.resolution.diagnostics.toString());
        assertTrue(closure.sourcePaths.contains("tools/sample/tool-group.yaml"),closure.sourcePaths.toString());
        assertTrue(closure.sourcePaths.contains("tools/sample/selected.yaml"),closure.sourcePaths.toString());
        assertTrue(closure.sourcePaths.contains("tools/sample/unrelated.yaml"),
                "The immutable original manifest still has every declared member descriptor");
        assertFalse(closure.sourcePaths.contains("tools/unrelated-member.sh"),closure.sourcePaths.toString());
    }

    @Test void selectedGroupedToolCanSkipAMissingUnrelatedMemberDescriptor() throws Exception {
        Path group=firstPackage.resolve("tools/sample");
        write(group.resolve("tool-group.yaml"),"schemaVersion: att-tool-group/v3.0\nid: sample\n"
                +"name: Sample\ndescription: Group closure\ntools: [selected.yaml, missing.yaml]\n");
        write(group.resolve("selected.yaml"),"schemaVersion: att-tool/v1\nid: selected\nname: Selected\n"
                +"description: Selected member\ncall: \"#{upper('ok')}\"\narguments: {}\n");
        WorkerRequest selection=new WorkerRequest();
        selection.target=selectionTarget("tool","sample.selected");

        ExecutionSourceClosureResolver.Result closure=new ExecutionSourceClosureResolver().resolve("first","SIT",
                firstPackage,configFile,runtimeRoot,revisions("first"),Collections.singletonList(selection),null,null);

        assertTrue(closure.resolution.complete,closure.resolution.diagnostics.toString());
        assertTrue(closure.sourcePaths.contains("tools/sample/tool-group.yaml"),closure.sourcePaths.toString());
        assertTrue(closure.sourcePaths.contains("tools/sample/selected.yaml"),closure.sourcePaths.toString());
        assertFalse(closure.sourcePaths.contains("tools/sample/missing.yaml"),closure.sourcePaths.toString());
    }

    @Test void selectedResourceClosureIgnoresUnrelatedRevisionByteLimit() throws Exception {
        Path selected=Files.createDirectories(firstPackage.resolve("templates/Selected"));
        write(selected.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: Selected\n"
                +"description: Scoped execution target\nactions:\n  show: {type: log, message: selected}\n");
        Files.createDirectories(firstPackage.resolve("tools"));
        for(int i=0;i<33;i++) {
            String name=String.format(java.util.Locale.ROOT,"unrelated-%02d",i);
            Path script=firstPackage.resolve("tools/"+name+".sh");
            try(java.io.RandomAccessFile sparse=new java.io.RandomAccessFile(script.toFile(),"rw")) {
                sparse.setLength(8L*1024L*1024L);
            }
            write(firstPackage.resolve("tools/"+name+".yaml"),"schemaVersion: att-tool/v1\nid: "+name+"\n"
                    +"name: Unrelated\ndescription: Large unrelated script\ncommand: [./tools/"+name+".sh]\nstdoutFormat: text\n");
        }
        PackageResourceInspector.ExecutionResourceRoot root=
                new PackageResourceInspector.ExecutionResourceRoot("template","Selected");

        try(PackageResourceInspector inspector=new PackageResourceInspector(firstPackage,configFile,"SIT",
                Collections.<String>emptyList(),65536,262144)) {
            List<java.util.Map<String,Object>> selectedResources=inspector.executionDependencyResources(Collections.singletonList(root));
            assertEquals(Collections.singletonList("Selected"),selectedResources.stream()
                    .map(item->String.valueOf(item.get("logicalId")))
                    .collect(java.util.stream.Collectors.toList()));
            PackageResourceInspector.ResourceLimitException fullInventory=assertThrows(
                    PackageResourceInspector.ResourceLimitException.class,
                    ()->inspector.visitDependencyResources(item->{}));
            assertEquals("resourceInspector.maxRevisionBytes",fullInventory.limitName,
                    "Full inspection continues enforcing the whole-package revision byte limit");
        }
    }

    @Test void acceptedExecutionClosureContainsOnlySelectedReachableResourcesAndFiles() throws Exception {
        write(firstPackage.resolve("files/selected.txt"),"selected source bytes\n");
        write(firstPackage.resolve("unrelated-report:baseline.txt"),"unrelated source bytes\n");
        Path selected=Files.createDirectories(firstPackage.resolve("templates/Selected"));
        write(selected.resolve("template.yaml"),"schemaVersion: att-template/v3.6\nname: Selected\n"
                +"description: Selected execution\nactions:\n"
                +"  read: {type: log, message: '&{../../files/selected.txt}'}\n"
                +"  nested: {type: flow, use: selected.nested.v1}\n");
        write(selected.resolve("debug.yaml"),"schemaVersion: att-debug/v1.2\ntestdata: [testdata/customers.yaml]\n");
        Path nested=Files.createDirectories(firstPackage.resolve("flows/nested"));
        write(nested.resolve("payload.xml"),"<selected/>\n");
        write(nested.resolve("flow.yaml"),"schemaVersion: att-flow/v3.6\nid: selected.nested.v1\nname: Nested\n"
                +"description: Reachable Flow\nactions:\n  body: {type: log, message: '&{./payload.xml}'}\n");
        Path broken=Files.createDirectories(firstPackage.resolve("flows/broken"));
        write(broken.resolve("flow.yaml"),"schemaVersion: att-flow/v3.6\nid: unrelated.broken.v1\nname: Broken\n"
                +"description: Unselected broken Flow\nactions:\n"
                +"  missing: {type: log, message: '&{./does-not-exist.xml}'}\n");
        write(firstPackage.resolve("tools/broken.yaml"),"schemaVersion: att-tool/v1\nid: unrelated\nname: Unrelated\n"
                +"description: Unselected Tool with a missing local script\ncommand: [./tools/missing-unrelated.sh]\nstdoutFormat: text\n");

        WorkerRequest selection=new WorkerRequest();
        java.util.Map<String,Object> target=new java.util.LinkedHashMap<String,Object>();
        target.put("type","template");target.put("id","Selected");selection.target=target;
        ExecutionSourceClosureResolver.Result captured=new ExecutionSourceClosureResolver().resolve("first","SIT",
                firstPackage,configFile,runtimeRoot,revisions("first"),Collections.singletonList(selection),null,null);

        assertTrue(captured.resolution.complete,captured.resolution.diagnostics.toString());
        assertTrue(captured.sourcePaths.contains("templates/Selected/template.yaml"),
                "paths="+captured.sourcePaths+" dependencies="+captured.resolution.dependencies
                        +" bindings="+captured.resolution.bindings+" json="
                        +att.validation.JsonSupport.write(captured.resolution.dependencies));
        assertTrue(captured.sourcePaths.contains("flows/nested/flow.yaml"),captured.sourcePaths.toString());
        assertTrue(captured.sourcePaths.contains("flows/nested/payload.xml"),captured.sourcePaths.toString());
        assertTrue(captured.sourcePaths.contains("files/selected.txt"),captured.sourcePaths.toString());
        assertFalse(captured.sourcePaths.contains("templates/Selected/debug.yaml"),
                "A normal RUN does not capture an unused Debug sidecar");
        assertFalse(captured.sourcePaths.stream().anyMatch(path->path.contains("flows/broken")
                ||path.contains("does-not-exist")||path.contains("tools/broken")||path.contains("unrelated-report")),
                captured.sourcePaths.toString());

        WorkerRequest brokenSelection=new WorkerRequest();
        java.util.Map<String,Object> brokenTarget=new java.util.LinkedHashMap<String,Object>();
        brokenTarget.put("type","flow");brokenTarget.put("id","unrelated.broken.v1");brokenSelection.target=brokenTarget;
        assertThrows(SourceCandidateValidator.UnresolvedExecutionRootException.class,
                ()->new ExecutionSourceClosureResolver().resolve("first","SIT",firstPackage,configFile,runtimeRoot,
                        revisions("first"),Collections.singletonList(brokenSelection),null,null));

        WorkerRequest debugSelection=new WorkerRequest();debugSelection.command="debug";debugSelection.target=target;
        debugSelection.inlineDebugInput=Collections.emptyMap();
        ExecutionSourceClosureResolver.Result debugCaptured=new ExecutionSourceClosureResolver().resolve("first","SIT",
                firstPackage,configFile,runtimeRoot,revisions("first"),Collections.singletonList(debugSelection),null,null);
        assertTrue(debugCaptured.sourcePaths.contains("templates/Selected/debug.yaml"),debugCaptured.sourcePaths.toString());
    }

    @Test void acceptedToolClosureContainsItsScriptAndRejectsAMissingSelectedScript() throws Exception {
        Path tools=Files.createDirectories(firstPackage.resolve("tools"));
        Path script=firstPackage.resolve("tools/selected.sh");
        write(script,"#!/bin/sh\necho selected\n");
        write(tools.resolve("selected.yaml"),"schemaVersion: att-tool/v1\nid: selected\nname: Selected script\n"
                +"description: Selected Tool fixture\ncommand: [bash, ./tools/selected.sh]\nstdoutFormat: text\n");
        WorkerRequest selection=new WorkerRequest();
        java.util.Map<String,Object> target=new java.util.LinkedHashMap<String,Object>();
        target.put("type","tool");target.put("id","selected");selection.target=target;

        ExecutionSourceClosureResolver.Result captured=new ExecutionSourceClosureResolver().resolve("first","SIT",
                firstPackage,configFile,runtimeRoot,revisions("first"),Collections.singletonList(selection),null,null);

        assertTrue(captured.resolution.complete,captured.resolution.diagnostics.toString());
        assertTrue(captured.sourcePaths.contains("tools/selected.sh"),captured.sourcePaths.toString());
        Files.delete(script);
        assertThrows(SourceCandidateValidator.UnresolvedExecutionRootException.class,
                ()->new ExecutionSourceClosureResolver().resolve("first","SIT",firstPackage,configFile,runtimeRoot,
                        revisions("first"),Collections.singletonList(selection),null,null));
    }

    @Test void effectiveResolutionCapturesSelectedLoadTestdataOverlayAndDescriptorIdentity() throws Exception {
        Files.createDirectories(firstPackage.resolve("load"));
        write(firstPackage.resolve("testdata/scenario.yaml"),
                "schemaVersion: att-testdata/v1.0\nid: scenarioAccounts\nrecords: [{id: selected-overlay}]\n");
        write(firstPackage.resolve("load/scenario.yaml"),
                "schemaVersion: att-load/v1.9\ntestdata: [testdata/scenario.yaml]\nworkloads:\n"
                + "  - id: selected-overlay\n    target: {type: template, id: Lookup}\n"
                + "    inputs: {accountId: '@{scenarioAccounts.id}'}\n    load: {users: 1, duration: 1s}\n");

        EffectiveResolution resolution=validator.resolveEffective("first","SIT",firstPackage,
                configFile,runtimeRoot,revisions("first"),"load/scenario.yaml",null);

        assertTrue(resolution.complete,resolution.diagnostics.toString());
        assertTrue(resolution.dependencies.stream().anyMatch(ref->ref.kind==DependencyKind.LOAD_OVERLAY
                &&"testdata/scenario.yaml".equals(ref.canonicalPath)
                &&ref.sourceFingerprint!=null&&ref.sourceFingerprint.matches("[a-f0-9]{64}")));
        assertTrue(resolution.dependencies.stream().anyMatch(ref->ref.kind==DependencyKind.TESTDATA
                &&"scenarioAccounts".equals(ref.logicalId)
                &&"testdata/scenario.yaml".equals(ref.canonicalPath)
                &&ref.sourceFingerprint!=null&&ref.sourceFingerprint.matches("[a-f0-9]{64}")));
    }

    @Test void effectiveResolutionUsesResolvedManifestAndGlobalDefaultsAndExplicitSelection() throws Exception {
        write(configFile, "schemaVersion: att-config/v2.13\nenvironment: UAT\nenvironments:\n  SIT: {}\n  UAT: {}\n");
        write(firstPackage.resolve("package.yaml"), "schemaVersion: att-package/v1\ndefaultEnvironment: SIT\n"
                + "testdata: {descriptors: [testdata/customers.yaml]}\n");
        EffectiveResolution manifestDefault = validator.resolveEffective("first", null, firstPackage,
                configFile, runtimeRoot, revisions("first"));
        EffectiveResolution explicit = validator.resolveEffective("first", "UAT", firstPackage,
                configFile, runtimeRoot, revisions("first"));
        assertEquals("SIT", manifestDefault.environment);
        assertEquals("SIT", manifestDefault.revisions.environment.scopeId);
        assertTrue(manifestDefault.bindings.stream().allMatch(binding -> binding.environment == null
                || "SIT".equals(binding.environment)));
        assertEquals("UAT", explicit.environment);
        assertEquals("UAT", explicit.revisions.environment.scopeId);

        write(firstPackage.resolve("package.yaml"), "schemaVersion: att-package/v1\n"
                + "testdata: {descriptors: [testdata/customers.yaml]}\n");
        EffectiveResolution globalDefault = validator.resolveEffective("first", null, firstPackage,
                configFile, runtimeRoot, revisions("first"));
        assertEquals("UAT", globalDefault.environment);
        assertEquals("UAT", globalDefault.revisions.environment.scopeId);
    }

    @Test void semanticEffectiveFingerprintsIgnoreCommentsAndOverriddenChangesAcrossPackageRoots() throws Exception {
        write(configFile, "schemaVersion: att-config/v2.13\nenvironment: SIT\ntimeoutMs: 2000\nenvironments:\n  SIT: {}\n");
        write(firstPackage.resolve("package.yaml"), "schemaVersion: att-package/v1\ndefaultEnvironment: SIT\n"
                + "testdata: {descriptors: [testdata/customers.yaml]}\ndefaults: {timeoutMs: 9000}\n");
        EffectiveResolution original = validator.resolveEffective("first", null, firstPackage,
                configFile, runtimeRoot, revisions("first"));

        write(configFile, "schemaVersion: att-config/v2.13\nenvironment: SIT\ntimeoutMs: 2500\n"
                + "environments:\n  SIT: {}\n# comment only\n");
        EffectiveResolution overridden = validator.resolveEffective("first", null, firstPackage,
                configFile, runtimeRoot, revisions("first"));
        assertEquals(original.effectiveFingerprint, overridden.effectiveFingerprint);
        assertEquals(original.semanticFingerprints.get("timeoutMs"), overridden.semanticFingerprints.get("timeoutMs"));

        Path secondPackage = temp.resolve("packages/copied-package");
        copyTree(firstPackage, secondPackage);
        EffectiveResolution otherRoot = validator.resolveEffective("first", null, secondPackage,
                configFile, runtimeRoot, revisions("first"));
        assertEquals(original.effectiveFingerprint, otherRoot.effectiveFingerprint,
                "temporary candidate roots do not become effective semantics");

        write(secondPackage.resolve("package.yaml"), "schemaVersion: att-package/v1\ndefaultEnvironment: SIT\n"
                + "testdata: {descriptors: [testdata/customers.yaml]}\ndefaults: {timeoutMs: 9001}\n");
        EffectiveResolution changed = validator.resolveEffective("first", null, secondPackage,
                configFile, runtimeRoot, revisions("first"));
        assertNotEquals(otherRoot.semanticFingerprints.get("timeoutMs"), changed.semanticFingerprints.get("timeoutMs"));
        assertNotEquals(otherRoot.effectiveFingerprint, changed.effectiveFingerprint);
    }

    @Test void sharedFileDependenciesKeepEveryFlowClosureCallSite() throws Exception {
        Path shared = Files.createDirectories(firstPackage.resolve("templates/shared"));
        write(shared.resolve("request.xml"), "<request>${CASE.caseId}</request>\n");
        Path template = Files.createDirectories(firstPackage.resolve("templates/payment"));
        write(template.resolve("template.yaml"), "schemaVersion: att-template/v3.6\nname: Payment\ndescription: Payment\nactions:\n"
                + "  first: {type: flow, use: payment.first.v1}\n  second: {type: flow, use: payment.first.v1}\n");
        Path firstFlow = Files.createDirectories(firstPackage.resolve("templates/flows/first"));
        write(firstFlow.resolve("flow.yaml"), "schemaVersion: att-flow/v3.6\nid: payment.first.v1\nname: First\ndescription: First\nactions:\n"
                + "  read: {type: log, message: '&{../../shared/request.xml}'}\n"
                + "  repeat: {type: log, message: '&{../../shared/request.xml}'}\n");

        EffectiveResolution result = validator.resolveEffective("first", "SIT", firstPackage,
                configFile, runtimeRoot, revisions("first"));
        java.util.List<DependencyReference> fileRefs = result.dependencies.stream()
                .filter(item -> item.kind == DependencyKind.FILE && "templates/shared/request.xml".equals(item.canonicalPath))
                .collect(java.util.stream.Collectors.toList());
        assertTrue(fileRefs.size() >= 4, fileRefs.stream().map(item -> item.callSite + " -> " + item.canonicalPath)
                .collect(java.util.stream.Collectors.toList()).toString());
        assertTrue(fileRefs.stream().anyMatch(item -> item.callSite != null && item.callSite.contains("flows/first")
                && item.callSite.contains("actions[first]")));
        assertTrue(fileRefs.stream().anyMatch(item -> item.callSite != null && item.callSite.contains("flows/first")
                && item.callSite.contains("actions[second]")));
        assertTrue(fileRefs.stream().map(item -> item.callSite).distinct().count() >= 4,
                fileRefs.stream().map(item -> item.callSite).collect(java.util.stream.Collectors.toList()).toString());
    }

    @Test void loadInventoryLimitsAreInvalidAndMarkCoverageIncomplete() throws Exception {
        Path scenarios = Files.createDirectories(firstPackage.resolve("load/scenarios"));
        for (int index = 0; index <= SourceCandidateValidator.MAX_LOAD_DESCRIPTORS; index++)
            write(scenarios.resolve(String.format("scenario-%04d.yaml", index)), "schemaVersion: att-load/v1\n");
        CandidateValidation loadLimited = validator.validatePackage(firstPackage, configFile, runtimeRoot,
                "first", revisions("first"), FINGERPRINT);
        assertEquals(ValidationState.INVALID, loadLimited.state, describe(loadLimited));
        assertFalse(loadLimited.executionEligible);
        assertFalse(loadLimited.coverageComplete);
        assertTrue(loadLimited.diagnostics.stream().anyMatch(item -> "ATT-LOAD-CANDIDATE-LIMIT".equals(item.code)));

        for (Path path : Files.walk(scenarios).sorted(java.util.Comparator.reverseOrder()).collect(java.util.stream.Collectors.toList()))
            Files.deleteIfExists(path);
        Path templates = Files.createDirectories(firstPackage.resolve("load/templates"));
        for (int index = 0; index <= SourceCandidateValidator.MAX_LOAD_TEMPLATE_DESCRIPTORS; index++)
            write(templates.resolve(String.format("template-%04d.yaml", index)), "schemaVersion: att-load-template/v1\n");
        CandidateValidation templateLimited = validator.validatePackage(firstPackage, configFile, runtimeRoot,
                "first", revisions("first"), FINGERPRINT);
        assertEquals(ValidationState.INVALID, templateLimited.state, describe(templateLimited));
        assertFalse(templateLimited.executionEligible);
        assertFalse(templateLimited.coverageComplete);
        assertTrue(templateLimited.diagnostics.stream().anyMatch(item -> "ATT-LOAD-TEMPLATE-LIMIT".equals(item.code)));
    }

    private static RevisionSet revisions(String packageId) {
        return new RevisionSet(RevisionIdentity.of(RevisionKind.PACKAGE_REGISTRATION, "registry", repeat('b')),
                RevisionIdentity.of(RevisionKind.BUSINESS_SOURCE, packageId, repeat('c')),
                RevisionIdentity.of(RevisionKind.CHANGE_SET, packageId, repeat('d')), null,
                RevisionIdentity.of(RevisionKind.CONFIG_SOURCE, "central-runtime-config", repeat('e')),
                null, null, RevisionIdentity.of(RevisionKind.ENGINE_SCHEMA, "installed-engine", repeat('f')), null);
    }

    private static void write(Path path, String source) throws Exception {
        Files.createDirectories(path.getParent());
        Files.write(path, source.getBytes(StandardCharsets.UTF_8));
    }

    private static void copyTree(Path source, Path destination) throws Exception {
        try (java.util.stream.Stream<Path> paths = Files.walk(source)) {
            for (Path path : (Iterable<Path>) paths::iterator) {
                Path target = destination.resolve(source.relativize(path));
                if (Files.isDirectory(path)) Files.createDirectories(target);
                else Files.copy(path, target);
            }
        }
    }

    private static String describe(CandidateValidation result) {
        StringBuilder text = new StringBuilder(String.valueOf(result.state));
        for (att.server.api.source.SourceManagementContracts.ValidationDiagnostic diagnostic : result.diagnostics)
            text.append("\n").append(diagnostic.code).append(" ").append(diagnostic.logicalPath)
                    .append(" ").append(diagnostic.field).append(" ").append(diagnostic.message);
        return text.toString();
    }

    private static java.util.Map<String, Object> selectionTarget(String type, String id) {
        java.util.Map<String, Object> target = new java.util.LinkedHashMap<String, Object>();
        target.put("type", type);
        target.put("id", id);
        return target;
    }

    private static String repeat(char value) {
        char[] result = new char[64]; Arrays.fill(result, value); return new String(result);
    }
}
