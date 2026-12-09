package att.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

class PackageToolRegistryTest {
    @TempDir Path temp;

    private Path tool(Path root, String filename, String yaml) throws Exception {
        Path directory = root.resolve("tools");
        Files.createDirectories(directory);
        Path path = directory.resolve(filename);
        Files.createDirectories(path.getParent());
        Files.write(path, yaml.getBytes(StandardCharsets.UTF_8));
        return path;
    }

    private Path config() throws Exception {
        att.TestSchemas.install(temp);
        Path file = temp.resolve("config/config.yaml");
        Files.createDirectories(file.getParent());
        Files.write(file, "schemaVersion: att-config/v2.13\n".getBytes(StandardCharsets.UTF_8));
        return file;
    }

    @Test void duplicateIdsAcrossPackagesResolveIndependently() throws Exception {
        Path a = temp.resolve("packages/a"), b = temp.resolve("packages/b");
        tool(a, "first.yaml", "schemaVersion: att-tool/v1\nid: queryTransaction\nname: A\n"
                + "description: A only\ncall: \"#{upper('A')}\"\narguments: {}\n");
        tool(b, "second.yaml", "schemaVersion: att-tool/v1\nid: queryTransaction\nname: B\n"
                + "description: B only\ncall: \"#{upper('B')}\"\narguments: {}\n");
        Path central = config();
        FrameworkConfigLoader loader = new FrameworkConfigLoader();
        FrameworkConfig alpha = loader.load(central, temp, a, null);
        FrameworkConfig beta = loader.load(central, temp, b, null);
        assertEquals("A", alpha.tool("queryTransaction").name());
        assertEquals("B", beta.tool("queryTransaction").name());
        assertNotEquals(alpha.effectiveConfiguration().identity(), beta.effectiveConfiguration().identity());
        assertEquals(1, alpha.tools().size());
        assertEquals(1, beta.tools().size());
        assertNull(alpha.tool("missing"));
    }

    @Test void newDescriptorContentChangesEffectiveIdentity() throws Exception {
        Path pkg = temp.resolve("packages/revision");
        Path source = tool(pkg, "query.yaml", "schemaVersion: att-tool/v1\nid: query\nname: Query\n"
                + "description: before\ncall: \"#{upper('X')}\"\narguments: {}\n");
        Path central = config();
        FrameworkConfigLoader loader = new FrameworkConfigLoader();
        String before = loader.load(central, temp, pkg, null).effectiveConfiguration().identity();
        Files.write(source, ("# presentation-only comment\n"
                + "schemaVersion: att-tool/v1\nid: query\nname: Query\n"
                + "description: before\ncall: \"#{upper('X')}\"\narguments: {}\n")
                .getBytes(StandardCharsets.UTF_8));
        assertEquals(before, loader.load(central, temp, pkg, null).effectiveConfiguration().identity(),
                "Package Tool comments do not change the semantic execution revision");
        Files.write(source, ("schemaVersion: att-tool/v1\nid: query\nname: Query\n"
                + "description: after\ncall: \"#{upper('X')}\"\narguments: {}\n").getBytes(StandardCharsets.UTF_8));
        String after = loader.load(central, temp, pkg, null).effectiveConfiguration().identity();
        assertNotEquals(before, after);
    }

    @Test void absentToolsDirectoryIsValidWithoutGlobalFallback() throws Exception {
        Path pkg = temp.resolve("packages/empty");
        Files.createDirectories(pkg);
        FrameworkConfig actual = new FrameworkConfigLoader().load(config(), temp, pkg, null);
        assertTrue(actual.tools().isEmpty());
    }

    @Test void duplicateAndInvalidToolDescriptorsAreRejected() throws Exception {
        Path pkg = temp.resolve("packages/duplicate");
        String source = "schemaVersion: att-tool/v1\nid: once\nname: Once\n"
                + "description: duplicate\ncall: \"#{upper('X')}\"\narguments: {}\n";
        tool(pkg, "a.yaml", source);
        tool(pkg, "b.yaml", source);
        assertThrows(Exception.class, () -> PackageToolRegistry.load(pkg));
        Files.delete(pkg.resolve("tools/b.yaml"));
        Files.write(pkg.resolve("tools/a.yaml"), ("schemaVersion: att-tool/v1\nid: once\nname: Once\n"
                + "description: invalid\ncall: \"#{upper('X')}\"\ncommand: [echo, hello]\n")
                .getBytes(StandardCharsets.UTF_8));
        assertThrows(Exception.class, () -> PackageToolRegistry.load(pkg));
    }

    @Test void discoveryIgnoresMalformedUnselectedStandaloneTool() throws Exception {
        Path pkg = temp.resolve("packages/discovery");
        tool(pkg, "broken.yaml", "schemaVersion: [invalid tool definition\n");
        tool(pkg, "version.yaml", "schemaVersion: att-tool/v1\nid: version\nname: Version\n"
                + "description: Version\ncall: \"#{upper('ok')}\"\narguments: {}\n");
        Path flow = pkg.resolve("templates/flows/simple/flow.yaml");
        Files.createDirectories(flow.getParent());
        Path data = pkg.resolve("files/value.txt");
        Files.createDirectories(data.getParent());
        Files.write(data, "selected\n".getBytes(StandardCharsets.UTF_8));
        Files.write(flow, ("schemaVersion: att-flow/v3.6\nid: simple.flow.v1\nname: Simple\ndescription: Simple\nactions:\n"
                + "  show: {type: log, message: '&{../../../files/value.txt}'}\n").getBytes(StandardCharsets.UTF_8));

        assertEquals(java.util.Collections.singleton("version"), PackageToolRegistry.loadDiscovery(pkg).keySet());
        assertEquals(java.util.Collections.singleton("version"),
                new FrameworkConfigLoader().loadDiscovery(config(), temp, pkg, null).tools().keySet());
        FrameworkConfig discovery = new FrameworkConfigLoader().loadDiscovery(config(), temp, pkg, null);
        att.validation.PackageValidator.ValidationSummary selected = new att.validation.PackageValidator(pkg, discovery, config())
                .validateSelectedResource("flow", "simple.flow.v1");
        assertTrue(selected.valid(), selected.diagnostics.isEmpty() ? "" : selected.diagnostics.get(0).toMap().toString());
    }

    @Test void discoverySkipsAnInvalidUnselectedGroupMemberButStrictLoadRejectsIt() throws Exception {
        Path pkg=temp.resolve("packages/group-discovery");
        tool(pkg,"sample/tool-group.yaml","schemaVersion: att-tool-group/v3.0\nid: sample\n"
                +"name: Sample\ndescription: Group\ntools: [selected.yaml, broken.yaml]\n");
        tool(pkg,"sample/selected.yaml","schemaVersion: att-tool/v1\nid: selected\nname: Selected\n"
                +"description: Selected member\ncall: \"#{upper('ok')}\"\narguments: {}\n");
        tool(pkg,"sample/broken.yaml","schemaVersion: att-tool/v1\nid: broken\nname: Broken\n"
                +"description: Invalid unrelated member\ncall: \"#{upper('bad')}\"\ncommand: [echo, bad]\n");
        att.TestSchemas.install(temp);

        assertEquals(java.util.Collections.singleton("sample.selected"),PackageToolRegistry.loadDiscovery(pkg).keySet());
        assertThrows(Exception.class,()->PackageToolRegistry.load(pkg),
                "Full Package validation remains strict for malformed group members");
    }

    @Test void executionSnapshotSkipsMissingAndSchemaInvalidUnselectedGroupMembers() throws Exception {
        Path pkg=temp.resolve("packages/group-execution-snapshot");
        tool(pkg,"sample/tool-group.yaml","schemaVersion: att-tool-group/v3.0\nid: sample\n"
                +"name: Sample\ndescription: Group\ntools: [selected.yaml, missing.yaml, invalid.yaml]\n");
        tool(pkg,"sample/selected.yaml","schemaVersion: att-tool/v1\nid: selected\nname: Selected\n"
                +"description: Selected member\ncall: \"#{upper('ok')}\"\narguments: {}\n");
        tool(pkg,"sample/invalid.yaml","schemaVersion: att-tool/v1\nid: invalid\nname: Invalid\n"
                +"description: Invalid unrelated member\ncall: \"#{upper('bad')}\"\narguments: {}\nunsupportedField: true\n");
        att.TestSchemas.install(temp);

        assertEquals(java.util.Collections.singleton("sample.selected"),
                PackageToolRegistry.loadExecutionSnapshot(pkg).keySet());
        assertThrows(Exception.class,()->PackageToolRegistry.load(pkg),
                "Full Package validation still rejects an incomplete or invalid group");
    }

    @Test void discoverySkipsAnUnrelatedToolWhoseScriptExceedsTheExecutionLimit() throws Exception {
        Path pkg=temp.resolve("packages/oversized-discovery");
        Path script=tool(pkg,"oversized.sh","");
        try(java.io.RandomAccessFile sparse=new java.io.RandomAccessFile(script.toFile(),"rw")) {
            sparse.setLength(8L*1024L*1024L+1L);
        }
        tool(pkg,"oversized.yaml","schemaVersion: att-tool/v1\nid: oversized\nname: Oversized\n"
                +"description: Unrelated oversized script\ncommand: [./tools/oversized.sh]\nstdoutFormat: text\n");
        Path central=config();

        assertTrue(new FrameworkConfigLoader().loadDiscovery(central,temp,pkg,null).tools().isEmpty());
        assertThrows(Exception.class,()->new FrameworkConfigLoader().load(central,temp,pkg,null),
                "Strict Package validation continues rejecting the oversized selected Tool dependency");
    }

    @Test void reservedGlobalHelperCallableNamesFail() throws Exception {
        Path pkg = temp.resolve("packages/helper");
        tool(pkg, "query.yaml", "schemaVersion: att-tool/v1\nid: db.orders.query\n"
                + "name: Bad\ncall: \"#{upper('X')}\"\n");
        assertThrows(Exception.class, () -> PackageToolRegistry.load(pkg));
    }

    @Test void legacyGlobalToolsRequireExplicitMigration() throws Exception {
        Path pkg = temp.resolve("packages/test");
        Files.createDirectories(pkg);
        Path central = config();
        Files.write(central, ("schemaVersion: att-config/v2.13\n"
                + "tools:\n  global:\n    name: Legacy\n    description: No fallback\n"
                + "    call: \"#{upper('X')}\"\n").getBytes(StandardCharsets.UTF_8));
        Exception failure = assertThrows(Exception.class,
                () -> new FrameworkConfigLoader().load(central, temp, pkg, null));
        assertTrue(String.valueOf(failure.getMessage()).contains("Legacy")
                || String.valueOf(failure.getMessage()).contains("Tool"));
    }
    @Test void groupedToolKeepsQualifiedIdentityAndTracksManifestRevision() throws Exception {
        Path pkg = temp.resolve("packages/fpp");
        tool(pkg, "fpp/tool-group.yaml", "schemaVersion: att-tool-group/v3.0\nid: fpp\n"
                + "name: FPP tools\ndescription: FPP group\ntools: [invokeApi.yaml]\n");
        tool(pkg, "fpp/invokeApi.yaml", "schemaVersion: att-tool/v1\nid: invokeApi\n"
                + "name: Invoke API\ndescription: FPP integration\ncall: \"#{upper('ok')}\"\narguments: {}\n");
        Path central = config();
        FrameworkConfig loaded = new FrameworkConfigLoader().load(central, temp, pkg, null);
        ToolConfig call = loaded.tool("fpp.invokeApi");
        assertNotNull(call);
        assertEquals("fpp", call.groupId());
        assertEquals("invokeApi", call.localKey());
        assertEquals("invokeApi.yaml", call.sourceFile().getFileName().toString());
        assertNull(loaded.tool("invokeApi"));
        String before = loaded.effectiveConfiguration().identity();
        tool(pkg, "fpp/tool-group.yaml", "schemaVersion: att-tool-group/v3.0\nid: fpp\n"
                + "name: FPP tools\ndescription: Updated group\ntools: [invokeApi.yaml]\n");
        String after = new FrameworkConfigLoader().load(central, temp, pkg, null)
                .effectiveConfiguration().identity();
        assertNotEquals(before, after, "Group source changes must invalidate an accepted Tool revision");
    }

    @Test void groupedDispatcherRetainsCommandAndGlobalSshBinding() throws Exception {
        Path pkg = temp.resolve("packages/dispatch");
        tool(pkg, "sample/tool-group.yaml", "schemaVersion: att-tool-group/v3.0\nid: sample\n"
                + "name: Sample\ndescription: Dispatcher\n"
                + "script: [./tools/dispatch.sh, --read-only]\n"
                + "ssh: {helper: appserver, selection: {strategy: roundRobin}}\n"
                + "tools: [getAcDate.yaml]\n");
        tool(pkg, "sample/getAcDate.yaml", "schemaVersion: att-tool/v1\nid: getAcDate\n"
                + "name: Account date\ndescription: Get date\ncommand: [echo, ok]\n"
                + "stdoutFormat: text\n");
        att.TestSchemas.install(temp);
        ToolConfig value = PackageToolRegistry.load(pkg).get("sample.getAcDate");
        assertNotNull(value);
        assertEquals(java.util.Arrays.asList("./tools/dispatch.sh", "--read-only"), value.groupScriptArgv());
        assertEquals(java.util.Arrays.asList("echo", "ok"), value.commandArgv());
        assertEquals("appserver", value.sshHelper());
        assertEquals("roundRobin", value.sshSelectionStrategy());
    }

    @Test void changingDispatcherOrMemberScriptInvalidatesAcceptedEffectiveRevision() throws Exception {
        Path pkg = temp.resolve("packages/script-closure");
        tool(pkg, "sample/tool-group.yaml",
                "schemaVersion: att-tool-group/v3.0\nid: sample\nname: Sample\n"
                + "description: Tool Group\nscript: [./tools/dispatch.sh]\n"
                + "tools: [getAcDate.yaml]\n");
        tool(pkg, "sample/getAcDate.yaml",
                "schemaVersion: att-tool/v1\nid: getAcDate\nname: Account date\n"
                + "description: Read account date\ncommand: [./tools/date.sh]\nstdoutFormat: text\n");
        Path dispatcher = tool(pkg, "dispatch.sh", "#!/bin/sh\necho dispatch\n");
        Path member = tool(pkg, "date.sh", "#!/bin/sh\necho first\n");
        Path central = config();
        FrameworkConfigLoader loader = new FrameworkConfigLoader();
        String accepted = loader.load(central, temp, pkg, null).effectiveConfiguration().identity();
        Files.write(member, "#!/bin/sh\necho second\n".getBytes(StandardCharsets.UTF_8));
        String afterMember = loader.load(central, temp, pkg, null).effectiveConfiguration().identity();
        assertNotEquals(accepted, afterMember, "Editing only a referenced member script must make an accepted Job stale");
        Files.write(dispatcher, "#!/bin/sh\necho revised\n".getBytes(StandardCharsets.UTF_8));
        String afterDispatcher = loader.load(central, temp, pkg, null).effectiveConfiguration().identity();
        assertNotEquals(afterMember, afterDispatcher, "Editing only a dispatcher script must make an accepted Job stale");
    }

    @Test void extensionlessInterpreterScriptsChangeEffectiveRevisionForMemberAndDispatcher() throws Exception {
        Path pkg = temp.resolve("packages/extensionless");
        tool(pkg, "sample/tool-group.yaml",
                "schemaVersion: att-tool-group/v3.0\nid: sample\nname: Sample\n"
                + "description: Extensionless group\nscript: [bash, ./tools/dispatch]\n"
                + "tools: [task.yaml]\n");
        tool(pkg, "sample/task.yaml",
                "schemaVersion: att-tool/v1\nid: task\nname: Task\n"
                + "description: Extensionless member\ncommand: [bash, ./tools/task]\n"
                + "stdoutFormat: text\n");
        Path dispatcher = tool(pkg, "dispatch", "#!/bin/sh\necho dispatcher\n");
        Path member = tool(pkg, "task", "#!/bin/sh\necho first\n");
        FrameworkConfigLoader loader = new FrameworkConfigLoader();
        Path central = config();
        FrameworkConfig first = loader.load(central, temp, pkg, null);
        assertEquals(java.util.Arrays.asList(dispatcher, member),
                PackageToolScripts.referenced(pkg, first.tool("sample.task")),
                "Both extensionless scripts must enter the effective Tool closure");
        assertEquals(java.util.Collections.singletonList(member),
                PackageToolScripts.referencedArgv(pkg,
                        java.util.Arrays.asList("bash", "-e", "./tools/task")),
                "Shell -e is an option, not inline code");
        assertTrue(PackageToolScripts.referencedArgv(pkg,
                java.util.Arrays.asList("node", "-e", "./tools/task")).isEmpty(),
                "Node -e interprets an inline expression, not a script file");
        String accepted = first.effectiveConfiguration().identity();
        Files.write(member, "#!/bin/sh\necho second\n".getBytes(StandardCharsets.UTF_8));
        String afterMember = loader.load(central, temp, pkg, null).effectiveConfiguration().identity();
        assertNotEquals(accepted, afterMember, "Member script-only edit invalidates effective revision");
        Files.write(dispatcher, "#!/bin/sh\necho changed\n".getBytes(StandardCharsets.UTF_8));
        String afterDispatcher = loader.load(central, temp, pkg, null).effectiveConfiguration().identity();
        assertNotEquals(afterMember, afterDispatcher, "Dispatcher-only edit invalidates effective revision");
    }

    @Test void invalidGroupMembershipAndCollisionsFailClosed() throws Exception {
        Path pkg = temp.resolve("packages/invalid-group");
        tool(pkg, "first/tool-group.yaml", "schemaVersion: att-tool-group/v3.0\nid: payments\n"
                + "name: Payments\ndescription: Group\ntools: [missing.yaml]\n");
        att.TestSchemas.install(temp);
        assertThrows(Exception.class, () -> PackageToolRegistry.load(pkg));
        tool(pkg, "first/missing.yaml", "schemaVersion: att-tool/v1\nid: query\n"
                + "name: Query\ndescription: Query\ncall: \"#{upper('X')}\"\n");
        assertNotNull(PackageToolRegistry.load(pkg).get("payments.query"));
        tool(pkg, "second/tool-group.yaml", "schemaVersion: att-tool-group/v3.0\nid: payments\n"
                + "name: Duplicate\ndescription: Duplicate ID\ntools: [query.yaml]\n");
        tool(pkg, "second/query.yaml", "schemaVersion: att-tool/v1\nid: query\n"
                + "name: Query\ndescription: Query\ncall: \"#{upper('Y')}\"\n");
        assertThrows(Exception.class, () -> PackageToolRegistry.load(pkg));
        Files.delete(pkg.resolve("tools/second/tool-group.yaml"));
        tool(pkg, "first/tool-group.yaml", "schemaVersion: att-tool-group/v3.0\nid: payments\n"
                + "name: Payments\ndescription: Group\ntools: [missing.yaml, missing.yaml]\n");
        assertThrows(Exception.class, () -> PackageToolRegistry.load(pkg));
    }

    @Test void unlistedGroupFilesAreNotDiscoveredAndRootFilesStayStandalone() throws Exception {
        Path pkg = temp.resolve("packages/mixed");
        tool(pkg, "fpp/tool-group.yaml", "schemaVersion: att-tool-group/v3.0\nid: fpp\n"
                + "name: FPP\ndescription: Group\ntools: [invokeApi.yaml]\n");
        tool(pkg, "fpp/invokeApi.yaml", "schemaVersion: att-tool/v1\nid: invokeApi\n"
                + "name: Invoke\ndescription: Invoke\ncall: \"#{upper('A')}\"\n");
        tool(pkg, "fpp/unlisted.yaml", "schemaVersion: att-tool/v1\nid: hidden\n"
                + "name: Hidden\ndescription: Not listed\ncall: \"#{upper('B')}\"\n");
        tool(pkg, "standalone.yaml", "schemaVersion: att-tool/v1\nid: standalone\n"
                + "name: Standalone\ndescription: Standalone\ncall: \"#{upper('C')}\"\n");
        att.TestSchemas.install(temp);
        java.util.Map<String, ToolConfig> result = PackageToolRegistry.load(pkg);
        assertEquals(2, result.size());
        assertTrue(result.containsKey("fpp.invokeApi"));
        assertTrue(result.containsKey("standalone"));
        assertFalse(result.containsKey("fpp.hidden"));
    }

}
