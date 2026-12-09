/* Author: Jeffrey + ChatGPT */
package att.validation;

import att.config.*;
import att.core.ExecutionOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.*;
import java.nio.file.Files;
import att.template.*;
import static org.junit.jupiter.api.Assertions.*;

class PackageValidatorTest {
    @TempDir Path tempDir;

    private static void executable(Path path, boolean enabled) throws Exception {
        java.util.Set<java.nio.file.attribute.PosixFilePermission> permissions = enabled
                ? java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x")
                : java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--");
        Files.setPosixFilePermissions(path, permissions);
    }

    private FrameworkConfig toolConfig(Path root) throws Exception {
        att.TestSchemas.install(root);
        Path config = root.resolve("config/config.yaml");
        Files.createDirectories(config.getParent());
        Files.write(config, "schemaVersion: att-config/v2.13\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return new FrameworkConfigLoader().load(config, root, root, "SIT");
    }

    @Test void nonExecutableToolReportsSafePathRoleAndCorrelatedProtectedContext() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("package-with-script"));
        Path tools = Files.createDirectories(root.resolve("tools"));
        Path executable = tools.resolve("exehelper.sh");
        Files.write(executable, "#!/bin/sh\nexit 0\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Path descriptor = tools.resolve("check.yaml");
        Files.write(descriptor, ("schemaVersion: att-tool/v1\nid: check\nname: Check\n"
                + "description: Check executable access\ncommand: [./tools/exehelper.sh]\nstdoutFormat: text\n")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Path decoy = Files.createDirectories(tempDir.resolve("other-package/tools")).resolve("exehelper.sh");
        Files.write(decoy, "#!/bin/sh\nexit 0\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.getFileStore(executable).supportsFileAttributeView("posix"),
                "This regression requires POSIX execute permissions");
        executable(executable, false);
        executable(decoy, true);

        List<String> protectedLog = new ArrayList<String>();
        String revision = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        Diagnostic result;
        try (DiagnosticLogContext.Scope ignored = DiagnosticLogContext.bind("Iexec-check-1", "pkg-diagnostic", "SIT",
                "LIVE", revision, (requestId, stage, details) -> protectedLog.add(requestId + " " + stage + " " + details))) {
            PackageValidator.ValidationSummary summary = new PackageValidator(root, toolConfig(root)).validateSelectedResource("tool", "check");
            assertFalse(summary.valid());
            result = summary.diagnostics.get(0);
        }

        assertEquals(DiagnosticCodes.TOOL_EXECUTABLE_NOT_EXECUTABLE, result.code());
        assertEquals("command[0]", result.field());
        assertEquals("UNGROUPED_COMMAND", result.action());
        assertTrue(result.detail().contains("check=effective-executable"), result.detail());
        assertTrue(result.detail().contains("toolId=check"), result.detail());
        assertTrue(result.detail().contains("resolvedPath=tools/exehelper.sh"), result.detail());
        assertTrue(result.detail().contains("sourceRole=LIVE"), result.detail());
        assertTrue(result.detail().contains("posixMode=rw-r--r--"), result.detail());
        assertTrue(result.detail().contains("effectiveExecutable=false"), result.detail());
        assertFalse(result.detail().contains(root.toString()), result.detail());
        assertFalse(result.detail().contains(decoy.toString()), result.detail());
        assertEquals(1, protectedLog.size());
        assertTrue(protectedLog.get(0).contains("Iexec-check-1 validation.executable.effective-executable"), protectedLog.toString());
        assertTrue(protectedLog.get(0).contains(executable.toRealPath().toString()), protectedLog.toString());
        assertFalse(protectedLog.get(0).contains(decoy.toRealPath().toString()), protectedLog.toString());
        assertTrue(protectedLog.get(0).contains("sourceRevision=" + revision), protectedLog.toString());
    }

    @Test void groupedDispatcherAndMemberUseSeparateExecutableChecks() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("grouped-executable"));
        Path tools = Files.createDirectories(root.resolve("tools"));
        Path group = Files.createDirectories(tools.resolve("sample"));
        Path dispatcher = tools.resolve("dispatcher.sh");
        Path member = tools.resolve("member.sh");
        Files.write(dispatcher, "#!/bin/sh\nexit 0\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.write(member, "#!/bin/sh\nexit 0\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.write(group.resolve("tool-group.yaml"), ("schemaVersion: att-tool-group/v3.0\nid: sample\nname: Sample\n"
                + "description: Group\nscript: [./tools/dispatcher.sh]\ntools: [member.yaml]\n")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.write(group.resolve("member.yaml"), ("schemaVersion: att-tool/v1\nid: member\nname: Member\n"
                + "description: Member command\ncommand: [./tools/member.sh]\nstdoutFormat: text\n")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.getFileStore(dispatcher).supportsFileAttributeView("posix"),
                "This regression requires POSIX execute permissions");
        executable(dispatcher, true);
        executable(member, true);
        FrameworkConfig loaded = toolConfig(root);
        PackageValidator validator = new PackageValidator(root, loaded);
        assertTrue(validator.validateSelectedResource("tool", "sample.member").valid());

        executable(member, false);
        PackageValidator.ValidationSummary failed = validator.validateSelectedResource("tool", "sample.member");
        Diagnostic diagnostic = failed.diagnostics.stream()
                .filter(item -> DiagnosticCodes.TOOL_EXECUTABLE_NOT_EXECUTABLE.equals(item.code())
                        && "MEMBER".equals(item.action()))
                .findFirst().orElseThrow(() -> new AssertionError(failed.diagnostics.toString()));
        assertTrue(diagnostic.detail().contains("resolvedPath=tools/member.sh"), diagnostic.detail());
        assertTrue(diagnostic.detail().contains("effectiveExecutable=false"), diagnostic.detail());
        executable(member, true);
        assertTrue(validator.validateSelectedResource("tool", "sample.member").valid());
    }

    @Test void malformedDiagnosticPathDoesNotThrowDuringFormatting() throws Exception {
        FrameworkConfig config = new FrameworkConfig(tempDir, tempDir, tempDir, "SIT", 1000, tempDir,
                Collections.<String,ToolConfig>emptyMap(), null, null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        DiagnosticException malformed = new DiagnosticException(DiagnosticCodes.CONFIG_INVALID, "Invalid path",
                "Unable to format source", "bad\u0000path", null, null, null, null, null, null, null, null);
        java.lang.reflect.Method method = PackageValidator.class.getDeclaredMethod(
                "diagnostic", String.class, Exception.class, Path.class);
        method.setAccessible(true);

        Diagnostic result = (Diagnostic) method.invoke(validator, DiagnosticCodes.CONFIG_INVALID, malformed,
                tempDir.resolve("fallback.yaml"));

        assertNotNull(result);
        assertEquals(DiagnosticCodes.CONFIG_INVALID, result.code());
    }

    @Test void selectedResourceValidationRejectsAValidTemplateWithAnUnresolvedFlow() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("selected-resource"));
        Path config = Files.createDirectories(root.resolve("config")).resolve("config.yaml");
        Files.createDirectories(root.resolve("testcase"));
        Path template = Files.createDirectories(root.resolve("templates/BROKEN"));
        Files.createDirectories(root.resolve("tools"));
        att.TestSchemas.install(root);
        Files.write(config, "schemaVersion: att-config/v2.13\noutputDirectory: output\ntemplates: {root: templates}\ntestcase: {root: testcase}\n"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.write(template.resolve("template.yaml"), ("schemaVersion: att-template/v3.6\nname: BROKEN\ndescription: valid descriptor with broken closure\nactions:\n"
                + "  invokeMissingFlow:\n    type: flow\n    use: missing.flow.v1\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));

        FrameworkConfig loaded = new FrameworkConfigLoader().load(config, root, root, "SIT");
        PackageValidator.ValidationSummary result = new PackageValidator(root, loaded, config)
                .validateSelectedResource("template", "BROKEN");

        assertFalse(result.valid(), result.diagnostics.toString());
        assertTrue(result.diagnostics.stream().anyMatch(item -> item.severity() == Diagnostic.Severity.ERROR
                && item.file() != null && item.file().endsWith("templates/BROKEN/template.yaml")), result.diagnostics.toString());
    }

    @Test void groupedToolValidationRejectsMissingMemberScriptDespitePresentDispatcher() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("grouped"));
        Path tools = Files.createDirectories(root.resolve("tools"));
        Path group = Files.createDirectories(tools.resolve("sample"));
        Files.write(group.resolve("tool-group.yaml"),
                ("schemaVersion: att-tool-group/v3.0\nid: sample\nname: Sample\n"
                 + "description: Group\nscript: [./tools/dispatcher.sh]\n"
                 + "tools: [getAcDate.yaml]\n").getBytes("UTF-8"));
        Files.write(group.resolve("getAcDate.yaml"),
                ("schemaVersion: att-tool/v1\nid: getAcDate\nname: Date\n"
                 + "description: Date tool\ncommand: [./tools/missing-date.sh]\nstdoutFormat: text\n").getBytes("UTF-8"));
        Path dispatcher = tools.resolve("dispatcher.sh");
        Files.write(dispatcher, "#!/bin/sh\necho dispatch\n".getBytes("UTF-8"));
        dispatcher.toFile().setExecutable(true);
        att.TestSchemas.install(root);
        Path config = root.resolve("config/config.yaml");
        Files.createDirectories(config.getParent());
        Files.write(config, "schemaVersion: att-config/v2.13\n".getBytes("UTF-8"));
        FrameworkConfig loaded = new FrameworkConfigLoader().load(config, root, root, null);
        ToolConfig member = loaded.tool("sample.getAcDate");
        assertNotNull(member);
        PackageValidator validator = new PackageValidator(root, loaded);
        java.lang.reflect.Method method = PackageValidator.class.getDeclaredMethod(
                "validateToolExecutable", ToolConfig.class);
        method.setAccessible(true);
        java.lang.reflect.InvocationTargetException missing =
                assertThrows(java.lang.reflect.InvocationTargetException.class,
                        () -> method.invoke(validator, member));
        assertTrue(String.valueOf(missing.getCause().getMessage()).contains("missing-date.sh"),
                String.valueOf(missing.getCause()));
    }

    @Test void missingExtensionlessInterpreterMemberAndDispatcherFailValidation() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeFalse(
                System.getProperty("os.name", "").toLowerCase().contains("win"),
                "This regression uses a Unix shell interpreter");
        Path root = Files.createDirectories(tempDir.resolve("extensionless"));
        Path tools = Files.createDirectories(root.resolve("tools"));
        Path group = Files.createDirectories(tools.resolve("sample"));
        Files.write(group.resolve("tool-group.yaml"),
                ("schemaVersion: att-tool-group/v3.0\nid: sample\nname: Sample\n"
                 + "description: Group\nscript: [bash, ./tools/dispatch]\n"
                 + "tools: [task.yaml]\n").getBytes("UTF-8"));
        Files.write(group.resolve("task.yaml"),
                ("schemaVersion: att-tool/v1\nid: task\nname: Task\n"
                 + "description: Member\ncommand: [bash, ./tools/task]\n"
                 + "stdoutFormat: text\n").getBytes("UTF-8"));
        Path dispatcher = tools.resolve("dispatch");
        Files.write(dispatcher, "#!/bin/sh\necho dispatch\n".getBytes("UTF-8"));
        att.TestSchemas.install(root);
        Path config = root.resolve("config/config.yaml");
        Files.createDirectories(config.getParent());
        Files.write(config, "schemaVersion: att-config/v2.13\n".getBytes("UTF-8"));
        ToolConfig member = new FrameworkConfigLoader().load(config, root, root, null)
                .tool("sample.task");
        assertNotNull(member);
        PackageValidator validator = new PackageValidator(root,
                new FrameworkConfigLoader().load(config, root, root, null));
        java.lang.reflect.Method validate = PackageValidator.class.getDeclaredMethod(
                "validateToolExecutable", ToolConfig.class);
        validate.setAccessible(true);
        java.lang.reflect.InvocationTargetException missingMember = assertThrows(
                java.lang.reflect.InvocationTargetException.class,
                () -> validate.invoke(validator, member));
        assertTrue(String.valueOf(missingMember.getCause().getMessage()).contains("task"),
                String.valueOf(missingMember.getCause()));
        Files.write(tools.resolve("task"), "#!/bin/sh\necho task\n".getBytes("UTF-8"));
        assertDoesNotThrow(() -> validate.invoke(validator, member));
        Files.delete(dispatcher);
        java.lang.reflect.InvocationTargetException missingDispatcher = assertThrows(
                java.lang.reflect.InvocationTargetException.class,
                () -> validate.invoke(validator, member));
        assertTrue(String.valueOf(missingDispatcher.getCause().getMessage()).contains("dispatch"),
                String.valueOf(missingDispatcher.getCause()));
    }

    @Test void retryConditionUsesCompletedAttemptScopeAndRejectsForbiddenCalls() throws Exception {
        FrameworkConfig config = new FrameworkConfig(tempDir, tempDir, tempDir, "SIT", 1000, tempDir,
                Collections.<String, ToolConfig>emptyMap(), null, null);
        java.lang.reflect.Method contract = PackageValidator.class.getDeclaredMethod("validateTemplate", StageTemplate.class, FrameworkConfig.class);
        contract.setAccessible(true);
        String[] valid = {"#{false}", "#{${output.status} == 'TIMEOUT'}",
                "#{${output.evidence.mq.invocations[0].reasonCode?} != 2033}", "#{length(${output.result}) > 0}"};
        for (String expression : valid) {
            TemplateAction action = new TemplateAction("call", map("type", "tool", "call", "#{upper('ok')}",
                    "retry", map("maxAttempts", 2, "intervalMs", 0, "retryOn", Arrays.asList("TIMEOUT"), "when", expression)),
                    att.Version.TEMPLATE_SCHEMA);
            StageTemplate template = new StageTemplate("T", tempDir, Arrays.asList(action), att.Version.TEMPLATE_SCHEMA);
            assertDoesNotThrow(() -> contract.invoke(new PackageValidator(tempDir, config), template, config), expression);
        }
        String[] invalid = {"#{1}", "#{true &&}", "#{mq.payment.request(payload='x')}", "#{seq('x')}",
                "&{payload.txt}", "#{${EXEC.ACTIONS.later.output.result} == true}"};
        for (String expression : invalid) {
            TemplateAction action = new TemplateAction("call", map("type", "tool", "call", "#{upper('ok')}",
                    "retry", map("maxAttempts", 2, "intervalMs", 0, "retryOn", Arrays.asList("TIMEOUT"), "when", expression)),
                    att.Version.TEMPLATE_SCHEMA);
            StageTemplate template = new StageTemplate("T", tempDir, Arrays.asList(action), att.Version.TEMPLATE_SCHEMA);
            assertThrows(java.lang.reflect.InvocationTargetException.class,
                    () -> contract.invoke(new PackageValidator(tempDir, config), template, config), expression);
        }
    }

    @Test void projectFileContextReferencesFollowActionOrderingAndScopeRules() throws Exception {
        FrameworkConfig config = new FrameworkConfig(tempDir, tempDir, tempDir, "SIT", 1000, tempDir,
                Collections.<String, ToolConfig>emptyMap(), null, null);
        java.lang.reflect.Method contract = PackageValidator.class.getDeclaredMethod("validateTemplate", StageTemplate.class, FrameworkConfig.class);
        contract.setAccessible(true);
        String[] sources = {"${EXEC.ACTIONS.later.output.result}", "#{str.concat(a=${EXEC.ACTIONS.missing.output.result})}",
                "${output.result}", "${CASE.STAGES.invoke.result}"};
        for (int index = 0; index < sources.length; index++) {
            String file = "invalid" + index + ".txt";
            Files.write(tempDir.resolve(file), sources[index].getBytes("UTF-8"));
            StageTemplate template = new StageTemplate("T", tempDir, Arrays.asList(
                    new TemplateAction("first", map("type", "assign", "name", "first", "expression", "&{" + file + "}"), att.Version.TEMPLATE_SCHEMA),
                    new TemplateAction("later", map("type", "assign", "name", "later", "expression", "ok"), att.Version.TEMPLATE_SCHEMA)), att.Version.TEMPLATE_SCHEMA);
            java.lang.reflect.InvocationTargetException error = assertThrows(java.lang.reflect.InvocationTargetException.class,
                    () -> contract.invoke(new PackageValidator(tempDir, config), template, config));
            assertNotNull(DiagnosticException.find(error.getCause()), error.getCause().getMessage());
        }
        Files.write(tempDir.resolve("valid.txt"), "${EXEC.ACTIONS.earlier.output.result}".getBytes("UTF-8"));
        StageTemplate valid = new StageTemplate("T", tempDir, Arrays.asList(
                new TemplateAction("earlier", map("type", "assign", "name", "earlier", "expression", "ok"), att.Version.TEMPLATE_SCHEMA),
                new TemplateAction("later", map("type", "assign", "name", "later", "expression", "&{valid.txt}"), att.Version.TEMPLATE_SCHEMA)), att.Version.TEMPLATE_SCHEMA);
        assertDoesNotThrow(() -> contract.invoke(new PackageValidator(tempDir, config), valid, config));
    }

    @Test void staticallyValidatesFinalCoercedValueOfPureNestedFileExpressions() throws Exception {
        FrameworkConfig config = new FrameworkConfig(tempDir, tempDir, tempDir, "SIT", 1000, tempDir,
                Collections.<String, ToolConfig>emptyMap(), null, null);
        Path templateDirectory = tempDir.resolve("templates/T");
        Files.createDirectories(templateDirectory.resolve("params"));
        Files.write(templateDirectory.resolve("params/wait.txt"), "5000-ABC".getBytes("UTF-8"));
        PackageValidator validator = new PackageValidator(tempDir, config);
        java.lang.reflect.Method method = PackageValidator.class.getDeclaredMethod("validateReferencedCall",
                ToolCallParser.ParsedCall.class, FrameworkConfig.class);
        method.setAccessible(true);
        java.lang.reflect.Field field = PackageValidator.class.getDeclaredField("validationSourceDirectories");
        field.setAccessible(true);
        @SuppressWarnings("unchecked") ThreadLocal<Path> sourceDirectory = (ThreadLocal<Path>) field.get(validator);
        sourceDirectory.set(templateDirectory);
        try {
            assertDoesNotThrow(() -> method.invoke(validator,
                    new ToolCallParser().parse("#{mq.broker.receive(waitMs=str.substr(&{./params/wait.txt}, 0, 4))}"), config));
            assertThrows(java.lang.reflect.InvocationTargetException.class, () -> method.invoke(validator,
                    new ToolCallParser().parse("#{mq.broker.receive(waitMs=str.substr(&{./params/wait.txt}, 5, 3))}"), config));
            assertDoesNotThrow(() -> method.invoke(validator,
                    new ToolCallParser().parse("#{mq.broker.receive(waitMs=${EXEC.INPUT.waitMs})}"), config));
        } finally { sourceDirectory.remove(); }
    }

    @Test void validatesKnownReturnTypeOfDynamicPureBuiltInWithoutResolvingContext() throws Exception {
        Map<String, att.config.ToolArgumentConfig> arguments = Collections.singletonMap("value",
                new att.config.ToolArgumentConfig("value", "Value", "Value", true,
                        "", "", "once", "map", null));
        ToolConfig tool = new ToolConfig("typed", "typed", "", "Typed", "Typed",
                Arrays.asList("echo", "${input.value}"), Collections.<String>emptyList(), "text", arguments, null);
        FrameworkConfig config = new FrameworkConfig(tempDir, tempDir, tempDir, "SIT", 1000, tempDir,
                Collections.singletonMap("typed", tool), null, null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        java.lang.reflect.Method method = PackageValidator.class.getDeclaredMethod("validateReferencedCall",
                ToolCallParser.ParsedCall.class, FrameworkConfig.class);
        method.setAccessible(true);

        java.lang.reflect.InvocationTargetException incompatible = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> method.invoke(validator, new ToolCallParser().parse(
                        "#{typed(value=str.substr(${EXEC.INPUT.text}, 0, 4))}"), config));
        assertTrue(incompatible.getCause().getMessage().contains("statically known STRING"));
        assertTrue(incompatible.getCause().getMessage().contains("target contract map"));

        assertDoesNotThrow(() -> method.invoke(validator, new ToolCallParser().parse(
                "#{typed(value=${EXEC.INPUT.data})}"), config));
    }

    @Test void staticallyCoercesQuotedConfiguredToolValuesAndValidatesTheirContracts() throws Exception {
        Map<String, ToolArgumentConfig> arguments = new LinkedHashMap<String, ToolArgumentConfig>();
        arguments.put("count", new ToolArgumentConfig("count", "Count", "Count", true, "", "", "once", "integer", null));
        arguments.put("enabled", new ToolArgumentConfig("enabled", "Enabled", "Enabled", true, "", "", "once", "boolean", null));
        arguments.put("mode", new ToolArgumentConfig("mode", "Mode", "Mode", true, "", "", "once", "enum", Arrays.asList("FAST", "SAFE")));
        ToolConfig tool = new ToolConfig("typed", "typed", "", "Typed", "Typed",
                Arrays.asList("echo", "${input.count}"), Collections.<String>emptyList(), "text", arguments, null);
        FrameworkConfig config = new FrameworkConfig(tempDir, tempDir, tempDir, "SIT", 1000, tempDir,
                Collections.singletonMap("typed", tool), null, null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        java.lang.reflect.Method method = PackageValidator.class.getDeclaredMethod("validateReferencedCall",
                ToolCallParser.ParsedCall.class, FrameworkConfig.class);
        method.setAccessible(true);

        assertDoesNotThrow(() -> method.invoke(validator, new ToolCallParser().parse(
                "#{typed(count=' 12 ', enabled='TrUe', mode='SAFE') }"), config));
        for (String call : Arrays.asList("#{typed(count='abc', enabled='true', mode='SAFE')}",
                "#{typed(count='2147483648', enabled='true', mode='SAFE')}",
                "#{typed(count='12', enabled='true', mode='UNKNOWN')}")) {
            java.lang.reflect.InvocationTargetException error = assertThrows(java.lang.reflect.InvocationTargetException.class,
                    () -> method.invoke(validator, new ToolCallParser().parse(call), config), call);
            assertTrue(error.getCause().getMessage().contains("typed."), error.getCause().getMessage());
        }
    }

    @Test void mqValidationUsesSharedScalarContractsAndRejectsRuntimeUnsupportedAutoFormat() throws Exception {
        MqHelperConfig helper = new MqHelperConfig("broker", "Broker", "", "QM", "localhost", 1414,
                "CHANNEL", "", "", 1208, "MQSTR", "asQueue", 1000, "", tempDir);
        Map<String, MqHelperConfig> helpers = Collections.singletonMap("broker", helper);
        FrameworkConfig config = new FrameworkConfig(tempDir, tempDir, tempDir, "SIT", 1000, tempDir,
                tempDir, Collections.<String, ToolConfig>emptyMap(), Collections.<String, DbHelperConfig>emptyMap(), helpers,
                Collections.<String, SshHelperConfig>emptyMap(), Collections.<String, HttpHelperConfig>emptyMap(),
                null, null, Collections.<SheetGroupConfig>emptyList(), "", "", Collections.<DataColumnConfig>emptyList(),
                Collections.<StageConfig>emptyList(), 1, "ignore", "", false, ProcessOutputConfig.defaults());
        PackageValidator validator = new PackageValidator(tempDir, config);
        java.lang.reflect.Method method = PackageValidator.class.getDeclaredMethod("validateMqCall",
                ToolCallParser.ParsedCall.class, FrameworkConfig.class);
        method.setAccessible(true);
        assertDoesNotThrow(() -> method.invoke(validator, new ToolCallParser().parse(
                "#{mq.broker.receive(queue='REPLY.Q', waitMs=' 5000 ')}"), config));
        java.lang.reflect.InvocationTargetException unsupported = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> method.invoke(validator, new ToolCallParser().parse(
                        "#{mq.broker.receive(queue='REPLY.Q', responseFormat='auto')}"), config));
        assertTrue(unsupported.getCause().getMessage().contains("responseFormat"));
    }

    @Test void packageValidationFindsHistoricalTemplateDebugSidecarBeforeDebugRun() throws Exception {
        for (String directory : Arrays.asList("config", "testcase", "templates/T", "tools"))
            Files.createDirectories(tempDir.resolve(directory));
        Files.write(tempDir.resolve("config/config.yaml"), "{}\n".getBytes("UTF-8"));
        Files.write(tempDir.resolve("att.sh"), new byte[0]);
        Files.write(tempDir.resolve("att.bat"), new byte[0]);
        Files.write(tempDir.resolve("templates/T/template.yaml"),
                ("schemaVersion: att-template/v3.6\nname: T\ndescription: T\nactions:\n  show:\n    type: log\n    message: ok\n").getBytes("UTF-8"));
        Path sidecar = tempDir.resolve("templates/T/debug.yaml");
        Files.write(sidecar, "schemaVersion: att-debug/v1.0\ninputs: {}\n".getBytes("UTF-8"));
        FrameworkConfig config = new FrameworkConfig(tempDir, tempDir, tempDir,
                "SIT", 1000, tempDir.resolve("templates"), Collections.<String, ToolConfig>emptyMap(), null, null);
        assertEquals(Collections.singletonList("T"), new StageTemplateLoader(tempDir, config.templatesRoot()).paths());
        att.debug.DebugEngine debug = new att.debug.DebugEngine(tempDir, config);
        assertEquals(sidecar.toRealPath(), debug.discoverableInputPath("template", "T").toRealPath());
        att.validation.DiagnosticException debugError = assertThrows(att.validation.DiagnosticException.class,
                () -> debug.validateDiscoverableTarget("template", "T"));
        assertEquals(DiagnosticCodes.SCHEMA_VERSION_OLD, debugError.code());

        PackageValidator.ValidationSummary summary = new PackageValidator(tempDir, config)
                .validate(att.core.ExecutionOptionsTestSupport.parse(new String[]{"validate", "--package"}));
        Diagnostic historical = summary.diagnostics.stream()
                .filter(item -> DiagnosticCodes.SCHEMA_VERSION_OLD.equals(item.code())
                        && item.file() != null && item.file().endsWith("templates/T/debug.yaml"))
                .findFirst().orElse(null);
        assertNotNull(historical, summary.diagnostics.stream().map(item -> item.code() + " " + item.file() + " " + item.message())
                .collect(java.util.stream.Collectors.joining("\n")));
        assertEquals("schemaVersion", historical.field());
        assertTrue(historical.message().contains("att-debug/v1.0"));
        assertTrue(historical.suggestion().contains("att-debug/v1.2"));
    }

    @Test void packageWideValidationKeepsDebugActionDiagnosticAndWorkbookLocation() throws Exception {
        Path root=Files.createDirectories(tempDir.resolve("debug-diagnostic-package"));
        att.TestSchemas.install(root);
        Path configPath=root.resolve("config/config.yaml");
        Files.createDirectories(configPath.getParent());
        Files.write(configPath,"schemaVersion: att-config/v2.13\noutputDirectory: output\ntemplates: {root: templates}\n"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.createDirectories(root.resolve("testcase"));
        Files.createDirectories(root.resolve("templates/T"));
        Files.write(root.resolve("templates/T/template.yaml"),
                ("schemaVersion: att-template/v3.6\nname: T\ndescription: selected input diagnostic\nactions:\n"
                 +"  show:\n    type: log\n    message: '${EXEC.INPUT.required}'\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Path debugSidecar=root.resolve("templates/T/debug.yaml");
        Files.write(debugSidecar,"schemaVersion: att-debug/v1.2\ninputs: {}\n"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Path suite=root.resolve("testcase/sample.xlsx");
        try(org.apache.poi.xssf.usermodel.XSSFWorkbook workbook=new org.apache.poi.xssf.usermodel.XSSFWorkbook();
                java.io.OutputStream output=Files.newOutputStream(suite)) {
            org.apache.poi.ss.usermodel.Sheet sheet=workbook.createSheet("Cases");
            org.apache.poi.ss.usermodel.Row header=sheet.createRow(0);
            String[] columns={"ID","Tags","Name","Template"};
            for(int i=0;i<columns.length;i++)header.createCell(i).setCellValue(columns[i]);
            org.apache.poi.ss.usermodel.Row row=sheet.createRow(1);
            row.createCell(0).setCellValue("C1");row.createCell(1).setCellValue("smoke");
            row.createCell(2).setCellValue("Missing selected input");row.createCell(3).setCellValue("T");
            workbook.write(output);
        }
        Files.write(root.resolve("testcase/sample.yaml"),
                ("schemaVersion: att-sidecar/v2.2\nid: sample\nexcel:\n  sheet: Cases\n  caseId: ID\n  tags: Tags\n"
                 +"  dataColumns: caseName=Name\nstages:\n  - key: invoke\n    template: Template\n    required: true\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));

        FrameworkConfig loaded=new FrameworkConfigLoader().load(configPath,root,root,null);
        PackageValidator.ValidationSummary summary=new PackageValidator(root,loaded)
                .validate(att.core.ExecutionOptionsTestSupport.parse(new String[]{"validate","--package","--config",configPath.toString()}));

        Diagnostic debug=summary.diagnostics.stream().filter(item->DiagnosticCodes.CONTEXT_INVALID.equals(item.code())
                && item.context().casePath()!=null&&item.context().casePath().endsWith("templates/T/debug.yaml"))
                .findFirst().orElse(null);
        assertNotNull(debug,summary.diagnostics.toString());
        assertEquals("debug",debug.context().caseSheet());
        assertEquals(Integer.valueOf(1),debug.context().caseRow());
        assertTrue(debug.message().contains("required"),debug.message());
        assertFalse(summary.diagnostics.stream().anyMatch(item->"ATT-RUN-001".equals(item.code())),summary.diagnostics.toString());
        String text=DiagnosticRenderer.validation(debug);
        assertTrue(text.contains("casePath: templates/T/debug.yaml"),text);
        assertTrue(text.contains("caseSheet: debug"),text);
        assertTrue(debug.toJson().contains("\"casePath\""),debug.toJson());
        assertTrue(debug.toJson().contains("\"caseSheet\":\"debug\""),debug.toJson());

        Map<?,?> excel=debug.affectedCases().stream().filter(item->String.valueOf(item.get("casePath"))
                .endsWith("testcase/sample.xlsx")).findFirst().orElse(null);
        assertNotNull(excel,debug.toJson());
        assertEquals("Cases",excel.get("caseSheet"));
        assertEquals(2,((Number)excel.get("caseRow")).intValue());
        assertTrue(debug.toJson().contains("\"caseSheet\":\"Cases\""),debug.toJson());
        assertEquals("templates/T/debug.yaml", debug.context().physicalCaseFile().replace('\\','/'));
    }

    @Test void packageValidationFindsHistoricalDebugSidecarsForFlowsAndBothToolKinds() throws Exception {
        for (String directory : Arrays.asList("config", "config/tools", "testcase", "templates/T", "templates/flows/g/e", "tools"))
            Files.createDirectories(tempDir.resolve(directory));
        Files.write(tempDir.resolve("config/config.yaml"), "{}\n".getBytes("UTF-8"));
        Files.write(tempDir.resolve("att.sh"), new byte[0]);
        Files.write(tempDir.resolve("att.bat"), new byte[0]);
        Files.write(tempDir.resolve("templates/T/template.yaml"),
                ("schemaVersion: att-template/v3.6\nname: T\ndescription: T\nactions:\n  show:\n    type: log\n    message: ok\n").getBytes("UTF-8"));
        Files.write(tempDir.resolve("templates/flows/g/e/flow.yaml"),
                ("schemaVersion: att-flow/v3.6\nid: g.e.v1\nname: E\ndescription: E\nactions:\n  show:\n    type: log\n    message: ok\n").getBytes("UTF-8"));
        Map<String, ToolConfig> tools = new LinkedHashMap<String, ToolConfig>();
        tools.put("plain", new ToolConfig("plain", "plain", "", "Plain", "Plain",
                Arrays.asList("/bin/echo", "ok"), Collections.<String>emptyList(), "txt",
                Collections.<String, att.config.ToolArgumentConfig>emptyMap(), null));
        tools.put("g.named", new ToolConfig("g.named", "named", "g", "Named", "Grouped",
                Arrays.asList("/bin/echo", "ok"), Collections.<String>emptyList(), "txt",
                Collections.<String, att.config.ToolArgumentConfig>emptyMap(), null));
        FrameworkConfig config = new FrameworkConfig(tempDir.resolve("output"), tempDir.resolve("report"),
                tempDir.resolve("logs"), "SIT", 1000, tempDir.resolve("templates"), tools, null, null);
        String historical = "schemaVersion: att-debug/v1.1\n";
        Map<String, Path> sidecars = new LinkedHashMap<String, Path>();
        sidecars.put("template", tempDir.resolve("templates/T/debug.yaml"));
        sidecars.put("flow", tempDir.resolve("templates/flows/g/e/debug.yaml"));
        sidecars.put("plain tool", tempDir.resolve("tools/debug/plain.yaml"));
        sidecars.put("grouped tool", tempDir.resolve("tools/debug/g.named.yaml"));
        for (Path sidecar : sidecars.values()) { Files.createDirectories(sidecar.getParent()); Files.write(sidecar, historical.getBytes("UTF-8")); }

        PackageValidator.ValidationSummary summary = new PackageValidator(tempDir, config)
                .validate(att.core.ExecutionOptionsTestSupport.parse(new String[]{"validate", "--package"}));
        for (Map.Entry<String, Path> sidecar : sidecars.entrySet()) {
            Diagnostic found = summary.diagnostics.stream()
                    .filter(item -> DiagnosticCodes.SCHEMA_VERSION_OLD.equals(item.code())
                            && item.file() != null && item.file().replace('\\', '/').endsWith(
                                tempDir.relativize(sidecar.getValue()).toString().replace('\\', '/')))
                    .findFirst().orElse(null);
            assertNotNull(found, sidecar.getKey() + " sidecar was not reported: " + summary.diagnostics.stream()
                    .map(item -> item.code() + " " + item.file() + " " + item.message())
                    .collect(java.util.stream.Collectors.joining("\n")));
            assertEquals("schemaVersion", found.field(), sidecar.getKey());
            assertTrue(found.suggestion().contains("att-debug/v1.2"), sidecar.getKey());
        }

        for (Path sidecar : sidecars.values()) Files.write(sidecar,
                "schemaVersion: att-debug/v1.2\n".getBytes("UTF-8"));
        PackageValidator.ValidationSummary current = new PackageValidator(tempDir, config)
                .validate(att.core.ExecutionOptionsTestSupport.parse(new String[]{"validate", "--package"}));
        assertFalse(current.diagnostics.stream().anyMatch(item -> DiagnosticCodes.SCHEMA_VERSION_OLD.equals(item.code())
                && item.file() != null && item.file().replace('\\', '/').contains("debug.yaml")));

        Files.delete(sidecars.get("grouped tool"));
        PackageValidator.ValidationSummary optional = new PackageValidator(tempDir, config)
                .validate(att.core.ExecutionOptionsTestSupport.parse(new String[]{"validate", "--package"}));
        assertFalse(optional.diagnostics.stream().anyMatch(item -> item.code().equals(DiagnosticCodes.DEBUG_INVALID)
                && item.message().contains("tools/debug/g.named.yaml")));
    }

    @Test void projectFileCallsFollowNormalToolAndHelperValidation() throws Exception {
        FrameworkConfig config = new FrameworkConfig(tempDir, tempDir, tempDir, "SIT", 1000, tempDir,
                Collections.<String, ToolConfig>emptyMap(), null, null);
        java.lang.reflect.Method contract = PackageValidator.class.getDeclaredMethod("validateTemplate", StageTemplate.class, FrameworkConfig.class);
        contract.setAccessible(true);
        String[] sources = {"#{unknown.tool()}", "#{db.unknown.query(sql='select 1', params=[])}",
                "#{ssh.unknown.execute(command='health')}"};
        for (int index = 0; index < sources.length; index++) {
            String file = "unknown" + index + ".txt";
            Files.write(tempDir.resolve(file), sources[index].getBytes("UTF-8"));
            StageTemplate template = new StageTemplate("T", tempDir, Collections.singletonList(
                    new TemplateAction("read", map("type", "assign", "name", "read", "expression", "&{" + file + "}"), att.Version.TEMPLATE_SCHEMA)), att.Version.TEMPLATE_SCHEMA);
            assertThrows(java.lang.reflect.InvocationTargetException.class,
                    () -> contract.invoke(new PackageValidator(tempDir, config), template, config));
        }
    }

    private static Map<String,Object> map(Object... values) {
        Map<String,Object> result = new LinkedHashMap<String,Object>();
        for (int index = 0; index < values.length; index += 2) {
            result.put(String.valueOf(values[index]), values[index + 1]);
        }
        return result;
    }

    @Test void rejectsEscapingNativeSshUploadPathsAndTimeoutRetriesForTransfers() throws Exception {
        SshHelperConfig helper = new SshHelperConfig("application", "Application", "", "single", 1,
                1000, 60000, Collections.singletonMap("one", new SshConfig("one.example", "deploy", 22, "")));
        FrameworkConfig config = new FrameworkConfig(tempDir, tempDir, tempDir, "SIT", 1000, tempDir, tempDir,
                Collections.<String,ToolConfig>emptyMap(), Collections.<String,DbHelperConfig>emptyMap(),
                Collections.<String,MqHelperConfig>emptyMap(), Collections.singletonMap("application", helper),
                Collections.<String,att.config.HttpHelperConfig>emptyMap(), null, null, null, "", "", null, null,
                1, "ignore", "", false, ProcessOutputConfig.defaults());
        PackageValidator validator = new PackageValidator(tempDir, config);
        java.lang.reflect.Method contract = PackageValidator.class.getDeclaredMethod("validateTemplate", StageTemplate.class, FrameworkConfig.class);
        contract.setAccessible(true);

        TemplateAction escaping = new TemplateAction("upload", map("type", "tool",
                "call", "#{ssh.application.upload(remotePath='/srv/value', localPath='../../outside.txt')}"),
                "att-template/v3.4");
        assertThrows(java.lang.reflect.InvocationTargetException.class, () -> contract.invoke(validator,
                new StageTemplate("SSH", tempDir, Collections.singletonList(escaping), "att-template/v3.4"), config));

        TemplateAction retryingUpload = new TemplateAction("uploadRetry", map("type", "tool",
                "call", "#{ssh.application.upload(remotePath='/srv/value', payload='value')}",
                "retry", map("maxAttempts", 2, "intervalMs", 0, "retryOn", Collections.singletonList("TIMEOUT"))),
                "att-template/v3.4");
        assertThrows(java.lang.reflect.InvocationTargetException.class, () -> contract.invoke(validator,
                new StageTemplate("SSH", tempDir, Collections.singletonList(retryingUpload), "att-template/v3.4"), config));
    }

        @Test void validatesHttpPrimaryCallsBeforeNetworkExecution() throws Exception {
        att.config.HttpHelperConfig helper = new att.config.HttpHelperConfig("paymentApi",
                new java.net.URI("https://sit.example.internal"), Collections.<String,String>emptyMap(),
                5000, 30000, false, 10, 5, 1000, 30000, 60000, "none", "", "", "", null, "");
        FrameworkConfig config = new FrameworkConfig(tempDir, tempDir, tempDir, "SIT", 1000, tempDir, tempDir,
                Collections.<String,ToolConfig>emptyMap(), Collections.<String,DbHelperConfig>emptyMap(),
                Collections.<String,MqHelperConfig>emptyMap(), Collections.<String,SshHelperConfig>emptyMap(),
                Collections.singletonMap("paymentApi", helper), null, null, null, "", "", null, null, 1,
                "ignore", "", false, ProcessOutputConfig.defaults());
        PackageValidator validator = new PackageValidator(tempDir, config);
        java.lang.reflect.Method contract = PackageValidator.class.getDeclaredMethod("validateTemplate", StageTemplate.class, FrameworkConfig.class);
        contract.setAccessible(true);
        TemplateAction valid = new TemplateAction("fetch", map("type", "tool",
                "call", "#{http.paymentApi.get(path='/v1/orders', query={status:'OPEN'})}"), "att-template/v3.4");
        assertDoesNotThrow(() -> contract.invoke(validator,
                new StageTemplate("HTTP", tempDir, Collections.singletonList(valid), "att-template/v3.4"), config));
        for (String invalid : Arrays.asList(
                "#{http.paymentApi.get(path='https://other.example/')}",
                "#{http.paymentApi.get(path='/x', body='forbidden')}",
                "#{http.missing.get(path='/x')}",
                "#{http.paymentApi.request(path='/x')}",
                "#{http.paymentApi.post(path='/x', body='x', file='payload.bin')}")) {
            TemplateAction action = new TemplateAction("bad", map("type", "tool", "call", invalid), "att-template/v3.4");
            assertThrows(java.lang.reflect.InvocationTargetException.class, () -> contract.invoke(validator,
                    new StageTemplate("HTTP", tempDir, Collections.singletonList(action), "att-template/v3.4"), config), invalid);
        }
    }

    @Test void validatesFirstClassDbActionsAndExpressionSourcesWithoutConnecting() throws Exception {
        Files.createDirectories(tempDir.resolve("sql"));
        Files.write(tempDir.resolve("sql/find.sql"), "select id from orders where id = ?".getBytes("UTF-8"));
        DbHelperConfig helper = new DbHelperConfig("orders", "Orders", "Orders DB", "jdbc:never-connect",
                "", "", "", Collections.<String,String>emptyMap(), false, "driverDefault", 7,
                "case", "rollback", 10, 1024, 4096, "full", "masked", null);
        FrameworkConfig config = new FrameworkConfig(tempDir,tempDir,tempDir,"SIT",1000,tempDir,tempDir,
                Collections.<String,ToolConfig>emptyMap(), Collections.singletonMap("orders", helper), null, null,
                null,"","",null,null,1,"ignore","",false,ProcessOutputConfig.defaults());
        PackageValidator validator = new PackageValidator(tempDir, config);
        java.lang.reflect.Method contract = PackageValidator.class.getDeclaredMethod("validateTemplate", StageTemplate.class, FrameworkConfig.class);
        contract.setAccessible(true);

        TemplateAction query = new TemplateAction("query", map("type","db","db","orders",
                "query",map("sqlFile","sql/find.sql","params",Collections.singletonList("${CASE.id}"))), "att-template/v3.4");
        TemplateAction expression = new TemplateAction("check", map("type","assert",
                "assert","#{db.orders.scalar(sql='select count(*) from orders where id = ?', params=[${CASE.id}, 'OPEN'])} >= 0"),
                "att-template/v3.4");
        TemplateAction print = new TemplateAction("print", map("type", "log",
                "value", "${ACTIONS.query.output.result}", "format", "sqlplus"), "att-template/v3.4");
        assertDoesNotThrow(() -> { try { contract.invoke(validator,
                new StageTemplate("DB",tempDir,Arrays.asList(query, print, expression),"att-template/v3.4"),config); }
            catch (java.lang.reflect.InvocationTargetException e) { throw new RuntimeException(e.getCause()); }
            catch (Exception e) { throw new RuntimeException(e); } });

        TemplateAction updateAsTool = new TemplateAction("wrong", map("type","tool",
                "call","#{db.orders.query(sql='select 1')}"), "att-template/v3.4");
        assertThrows(java.lang.reflect.InvocationTargetException.class, () -> contract.invoke(validator,
                new StageTemplate("DB",tempDir,Collections.singletonList(updateAsTool),"att-template/v3.4"),config));

        TemplateAction dynamicFile = new TemplateAction("dynamic", map("type","assign","name","x",
                "expression","#{db.orders.query(sqlFile=${CASE.file}, params=[])}"), "att-template/v3.4");
        assertThrows(java.lang.reflect.InvocationTargetException.class, () -> contract.invoke(validator,
                new StageTemplate("DB",tempDir,Collections.singletonList(dynamicFile),"att-template/v3.4"),config));

    }

    @Test void currentDbExpressionsRequireFileMigrationAndValidateNamedBindings() throws Exception {
        Files.createDirectories(tempDir.resolve("sql"));
        Files.write(tempDir.resolve("sql/find.sql"), "select 1".getBytes("UTF-8"));
        Files.write(tempDir.resolve("sql/named.sql"), "select * from t where id=:id".getBytes("UTF-8"));
        DbHelperConfig helper = new DbHelperConfig("orders", "Orders", "Orders DB", "jdbc:never-connect",
                "", "", "", Collections.<String,String>emptyMap(), false, "driverDefault", 7,
                "case", "rollback", 10, 1024, 4096, "full", "masked", null);
        FrameworkConfig config = new FrameworkConfig(tempDir,tempDir,tempDir,"SIT",1000,tempDir,tempDir,
                Collections.<String,ToolConfig>emptyMap(), Collections.singletonMap("orders", helper), null, null,
                null,"","",null,null,1,"ignore","",false,ProcessOutputConfig.defaults());
        PackageValidator validator = new PackageValidator(tempDir, config);
        java.lang.reflect.Method contract = PackageValidator.class.getDeclaredMethod("validateTemplate", StageTemplate.class, FrameworkConfig.class);
        contract.setAccessible(true);

        TemplateAction fileSql = new TemplateAction("file", map("type", "assign", "name", "value",
                "expression", "#{db.orders.scalar(sql=&{sql/find.sql}, params=[])}"), "att-template/v3.6");
        assertDoesNotThrow(() -> contract.invoke(validator,
                new StageTemplate("Current", tempDir, Collections.singletonList(fileSql), "att-template/v3.6"), config));

        TemplateAction historicalSqlFile = new TemplateAction("historical", map("type", "assign", "name", "value",
                "expression", "#{db.orders.scalar(sqlFile='sql/find.sql', params=[])}"), "att-template/v3.4");
        assertDoesNotThrow(() -> contract.invoke(validator,
                new StageTemplate("Historical", tempDir, Collections.singletonList(historicalSqlFile), "att-template/v3.4"), config));

        TemplateAction currentSqlFile = new TemplateAction("migrate", map("type", "assign", "name", "value",
                "expression", "#{db.orders.scalar(sqlFile='sql/find.sql', params=[])}"), "att-template/v3.6");
        java.lang.reflect.InvocationTargetException migration = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> contract.invoke(validator,
                        new StageTemplate("Current", tempDir, Collections.singletonList(currentSqlFile), "att-template/v3.6"), config));
        assertTrue(String.valueOf(migration.getCause().getMessage()).contains("historical-only"));

        TemplateAction validRepeated = new TemplateAction("valid", map("type", "tool",
                "call", "#{db.orders.query(sql='select * from t where left_id=:id or right_id=:id', parameters={id: 'A'})}"), "att-template/v3.6");
        assertDoesNotThrow(() -> contract.invoke(validator,
                new StageTemplate("Named", tempDir, Collections.singletonList(validRepeated), "att-template/v3.6"), config));

        TemplateAction validFileNamed = new TemplateAction("validFile", map("type", "tool",
                "call", "#{db.orders.query(sql=&{sql/named.sql}, parameters={id: 'A'})}"), "att-template/v3.6");
        assertDoesNotThrow(() -> contract.invoke(validator,
                new StageTemplate("NamedFile", tempDir, Collections.singletonList(validFileNamed), "att-template/v3.6"), config));

        TemplateAction invalidFileNamed = new TemplateAction("invalidFile", map("type", "tool",
                "call", "#{db.orders.query(sql=&{sql/named.sql}, parameters={other: 'A'})}"), "att-template/v3.6");
        java.lang.reflect.InvocationTargetException fileError = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> contract.invoke(validator,
                        new StageTemplate("NamedFile", tempDir, Collections.singletonList(invalidFileNamed), "att-template/v3.6"), config));
        String fileMessage = String.valueOf(fileError.getCause().getMessage());
        assertTrue(fileMessage.contains("named SQL parameter") || fileMessage.contains("Unused named SQL parameters"), fileMessage);

        for (String parameters : Arrays.asList("{other: 'A'}", "{id: 'A', other: 'B'}")) {
            TemplateAction invalid = new TemplateAction("invalid", map("type", "tool",
                    "call", "#{db.orders.query(sql='select * from t where id=:id', parameters=" + parameters + ")}"), "att-template/v3.6");
            java.lang.reflect.InvocationTargetException error = assertThrows(java.lang.reflect.InvocationTargetException.class,
                    () -> contract.invoke(validator,
                            new StageTemplate("Named", tempDir, Collections.singletonList(invalid), "att-template/v3.6"), config));
            String message = String.valueOf(error.getCause().getMessage());
            assertTrue(message.contains("named SQL parameter") || message.contains("Unused named SQL parameters"), message);
        }
    }

    @Test void validatesCallBackedReadAndWriteToolBoundaries() throws Exception {
        DbHelperConfig helper = new DbHelperConfig("orders", "Orders", "Orders DB", "jdbc:never-connect",
                "", "", "", Collections.<String,String>emptyMap(), false, "driverDefault", 7,
                "case", "rollback", 10, 1024, 4096, "full", "masked", null);
        Map<String, ToolArgumentConfig> arguments = Collections.singletonMap("id",
                new ToolArgumentConfig("id", "ID", "Order ID", true, ""));
        ToolConfig query = new ToolConfig("orders.find", "find", "orders", "Find", "Find",
                Collections.<String>emptyList(), "#{db.orders.query(sql='select * from orders where id = ?', params=[${input.id}])}",
                "case", Collections.<String>emptyList(), "", arguments, null, null);
        ToolConfig update = new ToolConfig("orders.close", "close", "orders", "Close", "Close",
                Collections.<String>emptyList(), "#{db.orders.update(sql='update orders set status = 1 where id = ?', params=[${input.id}])}",
                "", Collections.<String>emptyList(), "", arguments, null, null);
        Map<String, ToolConfig> tools = new LinkedHashMap<String, ToolConfig>();
        tools.put(query.key(), query); tools.put(update.key(), update);
        FrameworkConfig config = new FrameworkConfig(tempDir,tempDir,tempDir,"SIT",1000,tempDir,tempDir,
                tools, Collections.singletonMap("orders", helper), null,null,null,"","",null,null,1,
                "ignore","",false,ProcessOutputConfig.defaults());
        PackageValidator validator = new PackageValidator(tempDir, config);
        java.lang.reflect.Method contract = PackageValidator.class.getDeclaredMethod("validateTemplate", StageTemplate.class, FrameworkConfig.class);
        contract.setAccessible(true);

        TemplateAction readExpression = new TemplateAction("read", map("type","assign","name","orders",
                "expression","#{orders.find(id=${CASE.id})}"), "att-template/v3.4");
        TemplateAction writeAction = new TemplateAction("write", map("type","tool",
                "call","#{orders.close(id=${CASE.id})}"), "att-template/v3.4");
        assertDoesNotThrow(() -> { try { contract.invoke(validator,
                new StageTemplate("Facade", tempDir, Arrays.asList(readExpression, writeAction), "att-template/v3.4"), config); }
            catch (java.lang.reflect.InvocationTargetException e) { throw new RuntimeException(e.getCause()); }
            catch (Exception e) { throw new RuntimeException(e); } });

        TemplateAction writeExpression = new TemplateAction("bad", map("type","assign","name","x",
                "expression","#{orders.close(id=${CASE.id})}"), "att-template/v3.4");
        assertThrows(java.lang.reflect.InvocationTargetException.class, () -> contract.invoke(validator,
                new StageTemplate("Facade", tempDir, Collections.singletonList(writeExpression), "att-template/v3.4"), config));

        TemplateAction processOptions = new TemplateAction("readWithTimeout", map("type","tool",
                "call","#{orders.find(id=${CASE.id})}", "timeoutMs", 1000), "att-template/v3.4");
        assertDoesNotThrow(() -> { try { contract.invoke(validator,
                new StageTemplate("Facade", tempDir, Collections.singletonList(processOptions), "att-template/v3.4"), config); }
            catch (java.lang.reflect.InvocationTargetException e) { throw new RuntimeException(e.getCause()); }
            catch (Exception e) { throw new RuntimeException(e); } });

        TemplateAction rawSave = new TemplateAction("bad", map("type","tool",
                "call","#{orders.find(id=${CASE.id})}", "result", map("path","out.json","format","raw")), "att-template/v3.4");
        assertThrows(java.lang.reflect.InvocationTargetException.class, () -> contract.invoke(validator,
                new StageTemplate("Facade", tempDir, Collections.singletonList(rawSave), "att-template/v3.4"), config));
        ToolConfig invalid = new ToolConfig("orders.invalid", "invalid", "orders", "Invalid", "Invalid",
                Collections.<String>emptyList(), "#{db.missing.query(sql='select 1')}", "",
                Collections.<String>emptyList(), "", Collections.<String,ToolArgumentConfig>emptyMap(), null, null);
        Map<String,ToolConfig> invalidTools = new LinkedHashMap<String,ToolConfig>(tools);
        invalidTools.put(invalid.key(), invalid);
        FrameworkConfig selectedConfig = new FrameworkConfig(tempDir,tempDir,tempDir,"SIT",1000,tempDir,tempDir,
                invalidTools, Collections.singletonMap("orders", helper), null,null,null,"","",null,null,1,
                "ignore","",false,ProcessOutputConfig.defaults());
        PackageValidator selectedValidator = new PackageValidator(tempDir, selectedConfig);
        TemplateAction invalidReference = new TemplateAction("bad", map("type","tool",
                "call","#{orders.invalid()}"), "att-template/v3.4");
        java.lang.reflect.Method referenced = PackageValidator.class.getDeclaredMethod("validateReferencedTools", StageTemplate.class, FrameworkConfig.class);
        referenced.setAccessible(true);
        assertThrows(java.lang.reflect.InvocationTargetException.class, () -> referenced.invoke(selectedValidator,
                new StageTemplate("Facade", tempDir, Collections.singletonList(invalidReference), "att-template/v3.4"), selectedConfig));
    }

    @Test void validatorUsesSharedParserForQuotedComma() throws Exception {
        Map<String,ToolArgumentConfig> args = new LinkedHashMap<String,ToolArgumentConfig>();
        args.put("message", new ToolArgumentConfig("message", "Message", "Text", true, ""));
        ToolConfig tool = new ToolConfig("send", "Send", "Send message", "echo", "txt", args);
        Map<String,ToolConfig> tools = new LinkedHashMap<String,ToolConfig>(); tools.put("send", tool);
        FrameworkConfig config = new FrameworkConfig(tempDir, tempDir, tempDir, "SIT", 10, tempDir, tools, null, null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        java.lang.reflect.Method method = PackageValidator.class.getDeclaredMethod("validateToolCall", String.class, FrameworkConfig.class);
        method.setAccessible(true);
        assertDoesNotThrow(() -> { try { method.invoke(validator, "#{send(message='hello, world')}", config); } catch (java.lang.reflect.InvocationTargetException e) { throw new RuntimeException(e.getCause()); } catch (Exception e) { throw new RuntimeException(e); } });
        assertDoesNotThrow(() -> { try { method.invoke(validator, "#{send('hello, world')}", config); } catch (java.lang.reflect.InvocationTargetException e) { throw new RuntimeException(e.getCause()); } catch (Exception e) { throw new RuntimeException(e); } });
    }

    @Test void warnsForDeclaredToolLocalShorthandAndAcceptsCanonicalInputPath() throws Exception {
        Map<String, ToolArgumentConfig> arguments = Collections.singletonMap("customerId",
                new ToolArgumentConfig("customerId", "Customer ID", "Customer identifier", true, ""));
        ToolConfig legacy = new ToolConfig("legacy", "Legacy", "Legacy", "echo ${customerId}", "txt", arguments);
        ToolConfig canonical = new ToolConfig("canonical", "Canonical", "Canonical", "echo ${input.customerId}", "txt", arguments);
        ToolConfig call = new ToolConfig("call", "call", "", "Call", "Call",
                Collections.<String>emptyList(), "#{upper(${TOOL.input.customerId})}", "",
                Collections.<String>emptyList(), "", arguments, null, null);
        Map<String, ToolConfig> tools = new LinkedHashMap<String, ToolConfig>();
        tools.put(legacy.key(), legacy); tools.put(canonical.key(), canonical); tools.put(call.key(), call);
        PackageValidator validator = new PackageValidator(tempDir,
                new FrameworkConfig(tempDir, tempDir, tempDir, "SIT", 10, tempDir, tools, null, null));
        java.lang.reflect.Method method = PackageValidator.class.getDeclaredMethod(
                "addToolInputShorthandWarnings", List.class, Map.class);
        method.setAccessible(true);
        List<Diagnostic> diagnostics = new ArrayList<Diagnostic>();
        method.invoke(validator, diagnostics, tools);
        assertEquals(2, diagnostics.size());
        boolean sawBare = false;
        boolean sawToolAlias = false;
        for (Diagnostic diagnostic : diagnostics) {
            assertEquals(DiagnosticCodes.CONTEXT_TOOL_INPUT_SHORTHAND, diagnostic.code());
            assertEquals(Diagnostic.Severity.WARNING, diagnostic.severity());
            assertTrue(diagnostic.message().contains("${input.customerId}"));
            sawBare |= diagnostic.message().contains("${customerId}");
            sawToolAlias |= diagnostic.message().contains("${TOOL.input.customerId}");
        }
        assertTrue(sawBare);
        assertTrue(sawToolAlias);
    }

    @Test void warnsForRootlessTemplateShorthandWithoutGuessingInputReplacement() throws Exception {
        PackageValidator validator = new PackageValidator(tempDir,
                new FrameworkConfig(tempDir, tempDir, tempDir, "SIT", 10, tempDir,
                        Collections.<String, ToolConfig>emptyMap(), null, null));
        TemplateAction log = new TemplateAction("show", map("type", "log", "message", "customer=${customerId}"));
        StageTemplate template = new StageTemplate("T", tempDir, Collections.singletonList(log));
        java.lang.reflect.Method method = PackageValidator.class.getDeclaredMethod(
                "addContextMigrationWarnings", List.class, StageTemplate.class);
        method.setAccessible(true);
        List<Diagnostic> diagnostics = new ArrayList<Diagnostic>();
        method.invoke(validator, diagnostics, template);
        assertEquals(1, diagnostics.size());
        assertEquals(DiagnosticCodes.CONTEXT_LEGACY_PATH, diagnostics.get(0).code());
        assertEquals(Diagnostic.Severity.WARNING, diagnostics.get(0).severity());
        assertTrue(diagnostics.get(0).message().contains("cannot prove one unique canonical replacement"));
        assertFalse(diagnostics.get(0).message().contains("${EXEC.INPUT.customerId}"));
    }

    @Test void caseBoundRootlessWarningUsesUniqueCanonicalReplacement() throws Exception {
        FrameworkConfig config = new FrameworkConfig(tempDir, tempDir, tempDir, "SIT", 10, tempDir,
                Collections.<String, ToolConfig>emptyMap(), null, null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        Map<String, Object> response = Collections.<String, Object>singletonMap("resultCode", "SUCCESS");
        Map<String, Object> data = Collections.<String, Object>singletonMap("payment",
                Collections.<String, Object>singletonMap("response", response));
        att.core.TestCase testCase = new att.core.TestCase(2, "payment", "sheet", "TC001", Collections.<String>emptyList(),
                data, Collections.singletonMap("invoke", new att.core.StageCaseData("invoke", "T", Collections.<String, Object>emptyMap())), null);
        att.core.StageCaseData stage = testCase.stages().get("invoke");
        att.core.CaseRuntimeContext context = new att.core.CaseRuntimeContext(testCase, tempDir,
                "VALIDATE", tempDir, tempDir.resolve("case.log"));
        context.beginStage(stage, "T", tempDir);
        assertEquals("EXEC.INPUT.payment.response.resultCode", context.uniqueCanonicalPath("resultCode"));
        StageTemplate template = new StageTemplate("T", tempDir,
                Collections.singletonList(new TemplateAction("show", map("type", "log", "message", "${resultCode}"))));
        java.lang.reflect.Method method = PackageValidator.class.getDeclaredMethod(
                "addCaseContextMigrationWarnings", List.class, StageTemplate.class, att.core.TestCase.class,
                att.core.StageCaseData.class, FrameworkConfig.class, Path.class, Set.class);
        method.setAccessible(true);
        List<Diagnostic> diagnostics = new ArrayList<Diagnostic>();
        method.invoke(validator, diagnostics, template, testCase, stage, config,
                tempDir.resolve("payment.xlsx"), new LinkedHashSet<String>());
        assertEquals(1, diagnostics.size());
        assertTrue(diagnostics.get(0).message().contains(
                "Canonical replacement: ${EXEC.INPUT.payment.response.resultCode}"));
        assertTrue(diagnostics.get(0).suggestion().contains(
                "${EXEC.INPUT.payment.response.resultCode}"));
    }

    @Test void validatorAcceptsMissingOptionalContextButRejectsMalformedOptionalPath() throws Exception {
        FrameworkConfig config = new FrameworkConfig(tempDir, tempDir, tempDir, "SIT", 10, tempDir,
                Collections.<String,ToolConfig>emptyMap(), null, null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        java.lang.reflect.Method method = PackageValidator.class.getDeclaredMethod("validateTemplate", StageTemplate.class, FrameworkConfig.class);
        method.setAccessible(true);

        TemplateAction optional = new TemplateAction("check", map("type", "assert",
                "assert", "#{${CASE.notPresent.deep?} is null}"), "att-template/v3.4");
        assertDoesNotThrow(() -> {
            try { method.invoke(validator, new StageTemplate("Optional", tempDir,
                    Collections.singletonList(optional), "att-template/v3.4"), config); }
            catch (java.lang.reflect.InvocationTargetException e) { throw new RuntimeException(e.getCause()); }
        });

        TemplateAction malformed = new TemplateAction("bad", map("type", "assert",
                "assert", "#{${CASE..notPresent?} is null}"), "att-template/v3.4");
        assertThrows(java.lang.reflect.InvocationTargetException.class, () -> method.invoke(validator,
                new StageTemplate("Optional", tempDir, Collections.singletonList(malformed), "att-template/v3.4"), config));
    }

    @Test void rejectsBareContextReferencesInsideCalls() throws Exception {
        FrameworkConfig config = new FrameworkConfig(tempDir, tempDir, tempDir, "SIT", 10, tempDir,
                Collections.<String,ToolConfig>emptyMap(), null, null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        java.lang.reflect.Method method = PackageValidator.class.getDeclaredMethod(
                "validateToolCall", String.class, FrameworkConfig.class);
        method.setAccessible(true);

        java.lang.reflect.InvocationTargetException error = assertThrows(
                java.lang.reflect.InvocationTargetException.class,
                () -> method.invoke(validator, "#{length(CASE.customerId)}", config));
        assertTrue(error.getCause().getMessage().contains("${CASE.customerId}"));
    }

    @Test void positionalToolArgumentsRemainInvalidForMultiArgumentTools() throws Exception {
        Map<String,ToolArgumentConfig> args = new LinkedHashMap<String,ToolArgumentConfig>();
        args.put("first", new ToolArgumentConfig("first", "First", "First", true, ""));
        args.put("second", new ToolArgumentConfig("second", "Second", "Second", true, ""));
        ToolConfig tool = new ToolConfig("send", "Send", "Send values", "echo", "txt", args);
        Map<String,ToolConfig> tools = new LinkedHashMap<String,ToolConfig>(); tools.put("send", tool);
        PackageValidator validator = new PackageValidator(tempDir, new FrameworkConfig(tempDir,tempDir,tempDir,"SIT",10,tempDir,tools,null,null));
        java.lang.reflect.Method method = PackageValidator.class.getDeclaredMethod("validateToolCall", String.class, FrameworkConfig.class);
        method.setAccessible(true);
        assertThrows(java.lang.reflect.InvocationTargetException.class, () -> method.invoke(validator, "#{send('a', 'b')}", new FrameworkConfig(tempDir,tempDir,tempDir,"SIT",10,tempDir,tools,null,null)));
    }

    @Test void windowsPathLookupUsesPathExtWithoutChangingUnixLookup() {
        assertEquals(Arrays.asList("pwsh", "pwsh.EXE", "pwsh.CMD"), PackageValidator.executableCandidates("pwsh", true, ".EXE;.CMD"));
        assertEquals(Collections.singletonList("pwsh.exe"), PackageValidator.executableCandidates("pwsh.exe", true, ".EXE;.CMD"));
        assertEquals(Collections.singletonList("pwsh"), PackageValidator.executableCandidates("pwsh", false, ".EXE;.CMD"));
    }

    @Test void windowsValidationSkipsOnlyShellExecutabilityAndEmitsOneWarning() throws Exception {
        Path toolsDir = tempDir.resolve("tools"); Files.createDirectories(toolsDir);
        Path shell = toolsDir.resolve("sample.sh"); Files.write(shell, "#!/bin/sh\n".getBytes("UTF-8"));
        shell.toFile().setExecutable(false);
        ToolConfig tool = new ToolConfig("sample", "Sample", "POSIX sample", "./tools/sample.sh", "txt",
                Collections.<String,ToolArgumentConfig>emptyMap());
        FrameworkConfig config = new FrameworkConfig(tempDir,tempDir,tempDir,"SIT",1000,tempDir,
                Collections.singletonMap("sample",tool),null,null);
        PackageValidator windowsValidator = new PackageValidator(tempDir, config, true);
        java.lang.reflect.Method executable = PackageValidator.class.getDeclaredMethod("validateToolExecutable", ToolConfig.class);
        executable.setAccessible(true);
        assertDoesNotThrow(() -> { try { executable.invoke(windowsValidator, tool); }
            catch (java.lang.reflect.InvocationTargetException e) { throw new RuntimeException(e.getCause()); }
            catch (Exception e) { throw new RuntimeException(e); } });

        java.lang.reflect.Method warning = PackageValidator.class.getDeclaredMethod("addWindowsShellExecutableWarning", List.class);
        warning.setAccessible(true);
        List<Diagnostic> diagnostics = new ArrayList<Diagnostic>(); warning.invoke(windowsValidator, diagnostics);
        assertEquals(1, diagnostics.size());
        assertEquals(Diagnostic.Severity.WARNING, diagnostics.get(0).severity());
        assertTrue(diagnostics.get(0).message().contains("sample"));
        assertTrue(diagnostics.get(0).message().contains("did not check whether POSIX .sh tools can be launched"));

        PackageValidator unixValidator = new PackageValidator(tempDir, config, false);
        assertThrows(java.lang.reflect.InvocationTargetException.class, () -> executable.invoke(unixValidator, tool));
    }

    @Test void windowsValidationStillRejectsMissingOrUnsafeShellFiles() throws Exception {
        ToolConfig missing = new ToolConfig("missing", "Missing", "Missing script", "./tools/missing.sh", "txt",
                Collections.<String,ToolArgumentConfig>emptyMap());
        PackageValidator validator = new PackageValidator(tempDir,
                new FrameworkConfig(tempDir,tempDir,tempDir,"SIT",1000,tempDir,Collections.<String,ToolConfig>emptyMap(),null,null), true);
        java.lang.reflect.Method executable = PackageValidator.class.getDeclaredMethod("validateToolExecutable", ToolConfig.class);
        executable.setAccessible(true);
        assertThrows(java.lang.reflect.InvocationTargetException.class, () -> executable.invoke(validator, missing));
    }

    @Test void packageRootDoesNotRequireInstallationLaunchers() throws Exception {
        FrameworkConfig config = new FrameworkConfig(tempDir, tempDir, tempDir, "SIT", 1000, tempDir,
                Collections.<String, ToolConfig>emptyMap(), null, null);
        assertFalse(Files.exists(tempDir.resolve("config")));
        assertFalse(Files.exists(tempDir.resolve("schemas")));
        PackageValidator validator = new PackageValidator(tempDir, config);
        java.lang.reflect.Method layout = PackageValidator.class.getDeclaredMethod("validatePackageLayout", ExecutionOptions.class, List.class);
        layout.setAccessible(true);
        List<Diagnostic> diagnostics = new ArrayList<Diagnostic>();
        ExecutionOptions options = new ExecutionOptions(null, null, null, Collections.emptySet(), Collections.emptySet(),
                Collections.emptySet(), "layout-test", false, false, false, null);

        layout.invoke(validator, options, diagnostics);

        assertFalse(diagnostics.stream().anyMatch(d -> d.message().contains("Missing required package path: att.sh")
                || d.message().contains("Missing required package path: att.bat")
                || d.message().contains("config/config.yaml")
                || d.message().contains("schemas/catalog.yaml")), diagnostics.toString());
    }

    @Test void sourceInspectionSkipsOutputWritabilityWhenExecutionWouldFailClosed() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("immutable-source"));
        // A regular file blocks the writable-ancestor walk without relying on POSIX mode bits,
        // which remain writable for privileged/root processes and are not portable.
        Path blocker = Files.write(root.resolve("blocker"),
                "not-a-directory".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Path blockedOutput = blocker.resolve("child/output");
        FrameworkConfig config = new FrameworkConfig(java.nio.file.Paths.get("output"), root.resolve("report"),
                root.resolve("logs"), "SIT", 1000, root.resolve("templates"),
                Collections.<String, ToolConfig>emptyMap(), null, null);
        PackageValidator validator = new PackageValidator(root, config);
        java.lang.reflect.Method layout = PackageValidator.class.getDeclaredMethod("validatePackageLayout",
                ExecutionOptions.class, List.class);
        layout.setAccessible(true);

        List<Diagnostic> sourceDiagnostics = new ArrayList<Diagnostic>();
        ExecutionOptions sourceOptions = new ExecutionOptions(null, null, null, Collections.emptySet(),
                Collections.emptySet(), Collections.emptySet(), "source-layout", false, false, false, blockedOutput)
                .withCheckOutputWritability(false);
        layout.invoke(validator, sourceOptions, sourceDiagnostics);
        assertFalse(sourceDiagnostics.stream().anyMatch(d -> DiagnosticCodes.PATH_INVALID.equals(d.code())
                && d.message().contains("writable ancestor")), sourceDiagnostics.toString());

        List<Diagnostic> executionDiagnostics = new ArrayList<Diagnostic>();
        ExecutionOptions executionOptions = new ExecutionOptions(null, null, null, Collections.emptySet(),
                Collections.emptySet(), Collections.emptySet(), "execution-layout", false, false, false, blockedOutput);
        layout.invoke(validator, executionOptions, executionDiagnostics);
        assertTrue(executionDiagnostics.stream().anyMatch(d -> DiagnosticCodes.PATH_INVALID.equals(d.code())
                && d.message().contains("writable ancestor")), executionDiagnostics.toString());
    }

    @Test void runtimeValueValidationResolvesDescriptorRelativeFileExpressions() throws Exception {
        Path flowDir = Files.createDirectories(tempDir.resolve("flows/CTI_HK"));
        Files.write(flowDir.resolve("Pacs008.xml"), "<Pacs008/>".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        FrameworkConfig config = new FrameworkConfig(tempDir, tempDir, tempDir, "SIT", 1000, tempDir,
                Collections.<String, ToolConfig>emptyMap(), null, null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        StageTemplate template = new StageTemplate("Invoke.CTI_HK.v1", flowDir,
                Collections.singletonList(new TemplateAction("loadPayload",
                        map("type", "assign", "name", "payload", "expression", "&{./Pacs008.xml}"),
                        att.Version.TEMPLATE_SCHEMA)),
                att.Version.TEMPLATE_SCHEMA, flowDir.resolve("flow.yaml"));
        java.lang.reflect.Method values = PackageValidator.class.getDeclaredMethod("validateTemplateValues",
                StageTemplate.class, att.core.TestCase.class, att.core.StageCaseData.class, FrameworkConfig.class);
        values.setAccessible(true);
        att.core.StageCaseData stage = new att.core.StageCaseData("invoke", "Invoke.CTI_HK.v1",
                Collections.<String, Object>singletonMap("name", "Invoke.CTI_HK.v1"));
        att.core.TestCase testCase = new att.core.TestCase(2, "cti", "sheet", "TC001", Collections.<String>emptyList(),
                Collections.<String, Object>emptyMap(), Collections.singletonMap("invoke", stage), null);
        assertDoesNotThrow(() -> values.invoke(validator, template, testCase, stage, config));

        StageTemplate missingScope = new StageTemplate("Invoke.CTI_HK.v1", tempDir,
                Collections.singletonList(new TemplateAction("loadPayload",
                        map("type", "assign", "name", "payload", "expression", "&{./Pacs008.xml}"),
                        att.Version.TEMPLATE_SCHEMA)),
                att.Version.TEMPLATE_SCHEMA, tempDir.resolve("flow.yaml"));
        java.lang.reflect.InvocationTargetException missing = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> values.invoke(validator, missingScope, testCase, stage, config));
        assertTrue(String.valueOf(missing.getCause()).contains("Package resource not found")
                || String.valueOf(missing.getCause().getMessage()).contains("Package resource not found"),
                String.valueOf(missing.getCause()));
    }

    @Test void windowsPackageValidationPublishesSkippedShellWarning() throws Exception {
        Path root = java.nio.file.Paths.get("").toAbsolutePath().normalize().resolve("packages/default");
        Path home = java.nio.file.Paths.get("").toAbsolutePath().normalize();
        FrameworkConfig config = new FrameworkConfigLoader().load(home.resolve("config/config.yaml"), home, root, "SIT");
        PackageValidator.ValidationSummary summary = new PackageValidator(root, config, true)
                .validate(att.core.ExecutionOptionsTestSupport.parse(new String[]{"validate", "--package"}));
        List<Diagnostic> warnings = new ArrayList<Diagnostic>();
        for (Diagnostic diagnostic : summary.diagnostics) if (diagnostic.severity() == Diagnostic.Severity.WARNING
                && diagnostic.message().contains("did not check whether POSIX .sh tools can be launched")) warnings.add(diagnostic);
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).message().contains("invokePaymentApi"));
        assertTrue(warnings.get(0).message().contains("sample.getSeq"));
    }
        @Test void enforcesTypeSpecificActionContracts() throws Exception {
        FrameworkConfig config = new FrameworkConfig(tempDir, tempDir, tempDir, "SIT", 10, tempDir,
                Collections.<String,ToolConfig>emptyMap(), null, null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        java.lang.reflect.Method method = PackageValidator.class.getDeclaredMethod("validateTemplate", StageTemplate.class, FrameworkConfig.class);
        method.setAccessible(true);
        Files.write(tempDir.resolve("p.txt"), new byte[]{1});
        Map<String,Object> invalidRender = map("type", "render", "payload", "p.txt",
                "templateFormat", "text", "call", "#{x()}");
        assertThrows(java.lang.reflect.InvocationTargetException.class, () -> method.invoke(validator,
                new StageTemplate("T", tempDir, Collections.singletonList(new TemplateAction("render", invalidRender))), config));
        Map<String,Object> builtInTool = map("type", "tool", "call", "#{upper(value='x')}");
        assertDoesNotThrow(() -> {
            try { method.invoke(validator, new StageTemplate("T", tempDir,
                    Collections.singletonList(new TemplateAction("tool", builtInTool))), config); }
            catch (java.lang.reflect.InvocationTargetException e) { throw new RuntimeException(e.getCause()); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
        Map<String,Object> fileLog = map("type", "log", "file", "${CASE.outputDirectory}/response.txt");
        assertThrows(java.lang.reflect.InvocationTargetException.class, () -> method.invoke(validator,
                new StageTemplate("T", tempDir, Collections.singletonList(new TemplateAction("log", fileLog))), config));
        Map<String,Object> validLog = map("type", "log", "value", "ok", "format", "text");
        assertDoesNotThrow(() -> {
            try { method.invoke(validator, new StageTemplate("T", tempDir,
                    Collections.singletonList(new TemplateAction("log", validLog))), config); }
            catch (java.lang.reflect.InvocationTargetException e) { throw new RuntimeException(e.getCause()); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
        Map<String,Object> explicitNullLog = map("type", "log", "value", null, "format", "json");
        assertDoesNotThrow(() -> {
            try { method.invoke(validator, new StageTemplate("T", tempDir,
                    Collections.singletonList(new TemplateAction("nullLog", explicitNullLog))), config); }
            catch (java.lang.reflect.InvocationTargetException e) { throw new RuntimeException(e.getCause()); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
        assertThrows(java.lang.reflect.InvocationTargetException.class, () -> method.invoke(validator,
                new StageTemplate("T", tempDir, Collections.singletonList(new TemplateAction("emptyLog",
                        Collections.<String,Object>singletonMap("type", "log"))), "att-template/v3.4"), config));
    }

        @Test void validatesRenderGlobMatchesAndStaticStructuredPayloads() throws Exception {
        FrameworkConfig config = new FrameworkConfig(tempDir, tempDir, tempDir, "SIT", 10, tempDir,
                Collections.<String,ToolConfig>emptyMap(), null, null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        java.lang.reflect.Method method = PackageValidator.class.getDeclaredMethod("validateTemplate", StageTemplate.class, FrameworkConfig.class);
        method.setAccessible(true);
        Files.createDirectories(tempDir.resolve("data"));
        Files.write(tempDir.resolve("data/valid.json"), "{\"ok\":true}".getBytes("UTF-8"));
        Map<String,Object> valid = new LinkedHashMap<String,Object>();
        valid.put("type", "render"); valid.put("payload", "data/*.json");
        assertDoesNotThrow(() -> {
            try { method.invoke(validator, new StageTemplate("T", tempDir,
                    Collections.singletonList(new TemplateAction("render", valid, "att-template/v3.4")), "att-template/v3.4"), config); }
            catch (java.lang.reflect.InvocationTargetException e) { throw new RuntimeException(e.getCause()); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
        Files.write(tempDir.resolve("data/invalid.json"), "{".getBytes("UTF-8"));
        assertDoesNotThrow(() -> {
            try { method.invoke(validator, new StageTemplate("T", tempDir,
                    Collections.singletonList(new TemplateAction("render", valid, "att-template/v3.4")), "att-template/v3.4"), config); }
            catch (java.lang.reflect.InvocationTargetException e) { throw new RuntimeException(e.getCause()); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
        valid.put("payload", "missing/*.json");
        assertThrows(java.lang.reflect.InvocationTargetException.class, () -> method.invoke(validator,
                new StageTemplate("T", tempDir, Collections.singletonList(new TemplateAction("render", valid,
                        "att-template/v3.4")), "att-template/v3.4"), config));
    }

    @Test void referencedToolExecutableCannotEscapePackage() throws Exception {
        Path project=tempDir.resolve("project"), outside=tempDir.resolve("outside.sh"); Files.createDirectories(project); Files.write(outside, "#!/bin/sh\n".getBytes("UTF-8")); outside.toFile().setExecutable(true);
        ToolConfig tool=new ToolConfig("outside","Outside","test","../outside.sh","txt",Collections.<String,ToolArgumentConfig>emptyMap());
        PackageValidator validator=new PackageValidator(project,new FrameworkConfig(project,project,project,"SIT",1000,project,Collections.<String,ToolConfig>emptyMap(),null,null));
        java.lang.reflect.Method method=PackageValidator.class.getDeclaredMethod("validateToolExecutable",ToolConfig.class); method.setAccessible(true);
        assertThrows(java.lang.reflect.InvocationTargetException.class, () -> method.invoke(validator,tool));
    }

    @Test void validateRejectsUnknownInlineToolAndStaticContextTyposBeforeRun() throws Exception {
        Path payload = tempDir.resolve("request.txt");
        Files.write(payload, "sequence=#{fpp.getSeq(name='PAYMENT')}".getBytes("UTF-8"));
        ToolConfig getSeq = new ToolConfig("getSeq", "Get sequence", "Generate sequence", "echo", "txt",
                Collections.<String,ToolArgumentConfig>emptyMap());
        Map<String,ToolConfig> configuredTools = new LinkedHashMap<String,ToolConfig>(); configuredTools.put("getSeq", getSeq);
        FrameworkConfig config = new FrameworkConfig(tempDir,tempDir,tempDir,"SIT",1000,tempDir,
                configuredTools,null,null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        Map<String,Object> render = new LinkedHashMap<String,Object>();
        render.put("type", "render"); render.put("payload", "request.txt");
        StageTemplate template = new StageTemplate("PAYMENT", tempDir,
                Collections.singletonList(new TemplateAction("request", render, "att-template/v3.4")), "att-template/v3.4");
        java.lang.reflect.Method contract = PackageValidator.class.getDeclaredMethod("validateTemplate", StageTemplate.class, FrameworkConfig.class);
        contract.setAccessible(true);
        java.lang.reflect.InvocationTargetException unknown = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> contract.invoke(validator, template, config));
        DiagnosticException toolError = DiagnosticException.find(unknown.getCause());
        assertNotNull(toolError);
        assertEquals(DiagnosticCodes.TOOL_INVALID, toolError.code());
        assertTrue(toolError.format().contains("fpp.getSeq"));
        assertTrue(toolError.suggestion().contains("getSeq"));
        assertEquals("PAYMENT", toolError.template());
        assertEquals("request", toolError.action());

        Files.write(payload, "case=${CASE.csaeId}".getBytes("UTF-8"));
        java.lang.reflect.Method values = PackageValidator.class.getDeclaredMethod("validateTemplateValues", StageTemplate.class,
                att.core.TestCase.class, att.core.StageCaseData.class, FrameworkConfig.class);
        values.setAccessible(true);
        att.core.StageCaseData stage = new att.core.StageCaseData("invoke", "PAYMENT", Collections.<String,Object>singletonMap("name", "PAYMENT"));
        att.core.TestCase testCase = new att.core.TestCase(2, "payment", "sheet", "TC001", Collections.<String>emptyList(),
                Collections.<String,Object>emptyMap(), Collections.singletonMap("invoke", stage), null);
        java.lang.reflect.InvocationTargetException typo = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> values.invoke(validator, template, testCase, stage, config));
        DiagnosticException contextError = DiagnosticException.find(typo.getCause());
        assertNotNull(contextError);
        assertEquals(DiagnosticCodes.CONTEXT_INVALID, contextError.code());
        assertTrue(contextError.format().contains("META.SOURCE.caseId"));
    }

    @Test void validateRejectsUnknownRunStageAndFutureActionContextBeforeRun() throws Exception {
        FrameworkConfig config = new FrameworkConfig(tempDir,tempDir,tempDir,"SIT",1000,tempDir,
                Collections.<String,ToolConfig>emptyMap(),null,null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        java.lang.reflect.Method values = PackageValidator.class.getDeclaredMethod("validateTemplateValues", StageTemplate.class,
                att.core.TestCase.class, att.core.StageCaseData.class, FrameworkConfig.class);
        values.setAccessible(true);
        att.core.StageCaseData stage = new att.core.StageCaseData("invoke", "PAYMENT", Collections.<String,Object>singletonMap("name", "PAYMENT"));
        att.core.TestCase testCase = new att.core.TestCase(2, "payment", "sheet", "TC001", Collections.<String>emptyList(),
                Collections.<String,Object>emptyMap(), Collections.singletonMap("invoke", stage), null);

        for (String invalid : Arrays.asList("${RUN.runID}", "${CASE.STAGES.invkoe.status}", "${ACTIONS.later.output.result}",
                "#{length(${RUN.runID})}", "#{length(${CASE.STAGES.invkoe.status})}", "#{length(${ACTIONS.later.output.result})}")) {
            Map<String,Object> log = new LinkedHashMap<String,Object>();
            log.put("type", "log"); log.put("message", invalid);
            Map<String,Object> later = new LinkedHashMap<String,Object>();
            later.put("type", "log"); later.put("message", "done");
            StageTemplate template = new StageTemplate("PAYMENT", tempDir, Arrays.asList(
                    new TemplateAction("first", log), new TemplateAction("later", later)));
            java.lang.reflect.InvocationTargetException thrown = assertThrows(java.lang.reflect.InvocationTargetException.class,
                    () -> values.invoke(validator, template, testCase, stage, config), invalid);
            DiagnosticException error = DiagnosticException.find(thrown.getCause());
            assertNotNull(error, invalid);
            assertEquals(invalid.contains("CASE.STAGES") ? DiagnosticCodes.CONTEXT_CROSS_SCOPE : DiagnosticCodes.CONTEXT_INVALID,
                    error.code(), invalid);
        }
    }

    @Test void rejectsCanonicalAndLegacyFlowEvidenceTraversalIncludingOptionalReferences() throws Exception {
        FrameworkConfig config = new FrameworkConfig(tempDir,tempDir,tempDir,"SIT",1000,tempDir,
                Collections.<String,ToolConfig>emptyMap(),null,null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        java.lang.reflect.Method contract = PackageValidator.class.getDeclaredMethod("validateTemplate", StageTemplate.class, FrameworkConfig.class);
        contract.setAccessible(true);
        java.lang.reflect.Method values = PackageValidator.class.getDeclaredMethod("validateTemplateValues", StageTemplate.class,
                att.core.TestCase.class, att.core.StageCaseData.class, FrameworkConfig.class);
        values.setAccessible(true);
        att.core.StageCaseData stage = new att.core.StageCaseData("invoke", "PAYMENT", Collections.<String,Object>emptyMap());
        att.core.TestCase testCase = new att.core.TestCase(2, "payment", "sheet", "TC001", Collections.<String>emptyList(),
                Collections.<String,Object>emptyMap(), Collections.singletonMap("invoke", stage), null);

        for (String reference : Arrays.asList(
                "${EXEC.ACTIONS.check1.flow.actions.prepare.output.result}",
                "${ACTIONS.check1.flow.actions.prepare.output.result}",
                "${EXEC.ACTIONS.check1.flow.actions.prepare?}")) {
            StageTemplate template = new StageTemplate("FLOW", tempDir, Arrays.asList(
                    new TemplateAction("check1", map("type", "log", "message", "done")),
                    new TemplateAction("read", map("type", "log", "message", reference))), "att-template/v3.4");
            java.lang.reflect.InvocationTargetException staticError = assertThrows(java.lang.reflect.InvocationTargetException.class,
                    () -> contract.invoke(validator, template, config), reference);
            DiagnosticException staticDiagnostic = DiagnosticException.find(staticError.getCause());
            assertNotNull(staticDiagnostic, reference);
            assertEquals(DiagnosticCodes.CONTEXT_CROSS_SCOPE, staticDiagnostic.code(), reference);

            java.lang.reflect.InvocationTargetException caseError = assertThrows(java.lang.reflect.InvocationTargetException.class,
                    () -> values.invoke(validator, template, testCase, stage, config), reference);
            DiagnosticException caseDiagnostic = DiagnosticException.find(caseError.getCause());
            assertNotNull(caseDiagnostic, reference);
            assertEquals(DiagnosticCodes.CONTEXT_CROSS_SCOPE, caseDiagnostic.code(), reference);
        }

        StageTemplate valid = new StageTemplate("FLOW", tempDir, Arrays.asList(
                new TemplateAction("check1", map("type", "log", "message", "done")),
                new TemplateAction("read", map("type", "log", "message", "${EXEC.ACTIONS.check1.output.status}"))), "att-template/v3.4");
        assertDoesNotThrow(() -> contract.invoke(validator, valid, config));
        assertDoesNotThrow(() -> values.invoke(validator, valid, testCase, stage, config));
    }

    @Test void staticValidationRejectsCanonicalTyposEvenForUnreferencedTemplates() throws Exception {
        FrameworkConfig config = new FrameworkConfig(tempDir,tempDir,tempDir,"SIT",1000,tempDir,
                Collections.<String,ToolConfig>emptyMap(),null,null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        java.lang.reflect.Method contract = PackageValidator.class.getDeclaredMethod("validateTemplate", StageTemplate.class, FrameworkConfig.class);
        contract.setAccessible(true);
        for (String reference : Arrays.asList("${EXEC.INPT.customerId}", "${EXEC.STAGES.PAYMENT.foo}", "${META.TARGETT.id}")) {
            StageTemplate template = new StageTemplate("UNREFERENCED", tempDir,
                    Collections.singletonList(new TemplateAction("show", map("type", "log", "message", reference))));
            java.lang.reflect.InvocationTargetException thrown = assertThrows(java.lang.reflect.InvocationTargetException.class,
                    () -> contract.invoke(validator, template, config), reference);
            DiagnosticException error = DiagnosticException.find(thrown.getCause());
            assertNotNull(error, reference);
            assertEquals(DiagnosticCodes.CONTEXT_INVALID, error.code(), reference);
        }
    }

    @Test void toolValidationUsesPrePublicationScopeForAssertEvidenceAndPostPublicationScopeForExpected() throws Exception {
        FrameworkConfig config = new FrameworkConfig(tempDir,tempDir,tempDir,"SIT",1000,tempDir,
                Collections.<String,ToolConfig>emptyMap(),null,null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        java.lang.reflect.Method contract = PackageValidator.class.getDeclaredMethod("validateTemplate", StageTemplate.class, FrameworkConfig.class);
        contract.setAccessible(true);
        java.lang.reflect.Method values = PackageValidator.class.getDeclaredMethod("validateTemplateValues", StageTemplate.class,
                att.core.TestCase.class, att.core.StageCaseData.class, FrameworkConfig.class);
        values.setAccessible(true);
        att.core.StageCaseData stage = new att.core.StageCaseData("invoke", "TOOL", Collections.<String,Object>emptyMap());
        att.core.TestCase testCase = new att.core.TestCase(2, "payment", "sheet", "TC001", Collections.<String>emptyList(),
                Collections.<String,Object>emptyMap(), Collections.singletonMap("invoke", stage), null);

        TemplateAction currentAssert = new TemplateAction("invoke", map("type", "tool", "call", "#{upper('ok')}",
                "assert", "#{${invoke.output.result?} is not null}"), "att-template/v3.4");
        StageTemplate assertTemplate = new StageTemplate("TOOL", tempDir,
                Collections.singletonList(currentAssert), "att-template/v3.4");
        java.lang.reflect.InvocationTargetException staticAssert = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> contract.invoke(validator, assertTemplate, config));
        assertEquals(DiagnosticCodes.CONTEXT_INVALID, DiagnosticException.find(staticAssert.getCause()).code());
        java.lang.reflect.InvocationTargetException caseAssert = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> values.invoke(validator, assertTemplate, testCase, stage, config));
        assertEquals(DiagnosticCodes.CONTEXT_INVALID, DiagnosticException.find(caseAssert.getCause()).code());

        TemplateAction currentEvidence = new TemplateAction("invoke", map("type", "tool", "call", "#{upper('ok')}",
                "evidence", map("check", map("call", "#{upper(${EXEC.ACTIONS.invoke.output.result})}"))), "att-template/v3.4");
        StageTemplate evidenceTemplate = new StageTemplate("TOOL", tempDir,
                Collections.singletonList(currentEvidence), "att-template/v3.4");
        java.lang.reflect.InvocationTargetException staticEvidence = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> contract.invoke(validator, evidenceTemplate, config));
        assertEquals(DiagnosticCodes.CONTEXT_INVALID, DiagnosticException.find(staticEvidence.getCause()).code());
        java.lang.reflect.InvocationTargetException caseEvidence = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> values.invoke(validator, evidenceTemplate, testCase, stage, config));
        assertEquals(DiagnosticCodes.CONTEXT_INVALID, DiagnosticException.find(caseEvidence.getCause()).code());

        TemplateAction currentExpected = new TemplateAction("invoke", map("type", "tool", "call", "#{upper('ok')}",
                "expected", "${invoke.output.result?}"), "att-template/v3.4");
        assertDoesNotThrow(() -> contract.invoke(validator, new StageTemplate("TOOL", tempDir,
                Collections.singletonList(currentExpected), "att-template/v3.4"), config));
        assertDoesNotThrow(() -> values.invoke(validator, new StageTemplate("TOOL", tempDir,
                Collections.singletonList(currentExpected), "att-template/v3.4"), testCase, stage, config));
    }

    @Test void caseBoundValidationUsesTheRuntimeUniqueSuffixResolver() throws Exception {
        FrameworkConfig config = new FrameworkConfig(tempDir,tempDir,tempDir,"SIT",1000,tempDir,
                Collections.<String,ToolConfig>emptyMap(),null,null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        java.lang.reflect.Method values = PackageValidator.class.getDeclaredMethod("validateTemplateValues", StageTemplate.class,
                att.core.TestCase.class, att.core.StageCaseData.class, FrameworkConfig.class);
        values.setAccessible(true);
        att.core.StageCaseData stage = new att.core.StageCaseData("invoke", "PAYMENT", Collections.<String,Object>singletonMap("name", "PAYMENT"));
        Map<String,Object> response = new LinkedHashMap<String,Object>(); response.put("resultCode", "SUCCESS");
        Map<String,Object> payment = new LinkedHashMap<String,Object>(); payment.put("response", response);
        Map<String,Object> data = new LinkedHashMap<String,Object>(); data.put("payment", payment);
        att.core.TestCase testCase = new att.core.TestCase(2, "payment", "sheet", "TC001", Collections.<String>emptyList(),
                data, Collections.singletonMap("invoke", stage), null);
        Map<String,Object> log = new LinkedHashMap<String,Object>(); log.put("type", "log"); log.put("message", "code=${resultCode}");
        StageTemplate template = new StageTemplate("PAYMENT", tempDir, Collections.singletonList(new TemplateAction("show", log)));
        assertDoesNotThrow(() -> { try { values.invoke(validator, template, testCase, stage, config); }
            catch (java.lang.reflect.InvocationTargetException e) { throw new RuntimeException(e.getCause()); } });

        Map<String,Object> refundResponse = new LinkedHashMap<String,Object>(); refundResponse.put("resultCode", "REFUNDED");
        Map<String,Object> ambiguousData = new LinkedHashMap<String,Object>(data);
        ambiguousData.put("refund", Collections.singletonMap("response", refundResponse));
        att.core.TestCase ambiguousCase = new att.core.TestCase(2, "payment", "sheet", "TC001", Collections.<String>emptyList(),
                ambiguousData, Collections.singletonMap("invoke", stage), null);
        java.lang.reflect.InvocationTargetException thrown = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> values.invoke(validator, template, ambiguousCase, stage, config));
        DiagnosticException error = DiagnosticException.find(thrown.getCause());
        assertNotNull(error);
        assertEquals(DiagnosticCodes.CONTEXT_AMBIGUOUS, error.code());
        assertTrue(error.format().contains("EXEC.INPUT.payment.response.resultCode"));
        assertTrue(error.format().contains("EXEC.INPUT.refund.response.resultCode"));
    }

    @Test void packageTemplateValidationChecksContextScopesWithoutAnyCaseReference() throws Exception {
        Map<String,ToolArgumentConfig> arguments = new LinkedHashMap<String,ToolArgumentConfig>();
        arguments.put("requestFile", new ToolArgumentConfig("requestFile", "Request file", "Rendered request", true, ""));
        ToolConfig invoke = new ToolConfig("fpp.invokeApi", "invokeApi", "fpp", "Invoke API", "Invoke API",
                Arrays.asList("echo", "${requestFile}"), Collections.<String>emptyList(), "txt", arguments, null);
        Map<String,ToolConfig> tools = new LinkedHashMap<String,ToolConfig>(); tools.put("fpp.invokeApi", invoke);
        FrameworkConfig config = new FrameworkConfig(tempDir,tempDir,tempDir,"SIT",1000,tempDir,tools,null,null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        java.lang.reflect.Method contract = PackageValidator.class.getDeclaredMethod("validateTemplate", StageTemplate.class, FrameworkConfig.class);
        contract.setAccessible(true);

        Map<String,Object> rendered = new LinkedHashMap<String,Object>();
        rendered.put("type", "log"); rendered.put("message", "rendered");
        Map<String,Object> invalidCall = new LinkedHashMap<String,Object>();
        invalidCall.put("type", "tool");
        invalidCall.put("call", "#{fpp.invokeApi(requestFile=${xxrenderPrecheckRequest.output.targetFiles[0]})}");
        StageTemplate invalid = new StageTemplate("UNREFERENCED", tempDir, Arrays.asList(
                new TemplateAction("renderPrecheckRequest", rendered), new TemplateAction("invokePrecheck", invalidCall)));

        java.lang.reflect.InvocationTargetException thrown = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> contract.invoke(validator, invalid, config));
        DiagnosticException error = DiagnosticException.find(thrown.getCause());
        assertNotNull(error);
        assertEquals(DiagnosticCodes.CONTEXT_INVALID, error.code());
        assertEquals("UNREFERENCED", error.template());
        assertEquals("invokePrecheck", error.action());
        assertTrue(error.suggestion().contains("${EXEC.ACTIONS.renderPrecheckRequest.output.targetFiles[0]}"));

        Map<String,Object> validCall = new LinkedHashMap<String,Object>(invalidCall);
        validCall.put("call", "#{fpp.invokeApi(requestFile=${ACTIONS.renderPrecheckRequest.output.targetFiles[0]})}");
        StageTemplate valid = new StageTemplate("UNREFERENCED", tempDir, Arrays.asList(
                new TemplateAction("renderPrecheckRequest", rendered), new TemplateAction("invokePrecheck", validCall)));
        assertDoesNotThrow(() -> { try { contract.invoke(validator, valid, config); }
            catch (java.lang.reflect.InvocationTargetException e) { throw new RuntimeException(e.getCause()); }
            catch (Exception e) { throw new RuntimeException(e); } });
    }

    @Test void caseContextFailurePointsToTemplateSourceAndIdentifiesTriggeringCase() throws Exception {
        Map<String,ToolArgumentConfig> arguments = new LinkedHashMap<String,ToolArgumentConfig>();
        arguments.put("requestId", new ToolArgumentConfig("requestId", "Request ID", "Correlation ID", true, ""));
        ToolConfig invoke = new ToolConfig("invoke", "Invoke", "Invoke", "echo", "txt", arguments);
        Map<String,ToolConfig> tools = new LinkedHashMap<String,ToolConfig>(); tools.put("invoke", invoke);
        FrameworkConfig config = new FrameworkConfig(tempDir,tempDir,tempDir,"SIT",1000,tempDir,tools,null,null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        Map<String,Object> tool = new LinkedHashMap<String,Object>();
        tool.put("type", "tool");
        tool.put("call", "#{invoke(requestId=${CASE.precheckRequestId})}");
        StageTemplate template = new StageTemplate("CTO/RTI", tempDir,
                Collections.singletonList(new TemplateAction("invokePrecheck", tool)));
        att.core.StageCaseData stage = new att.core.StageCaseData("invoke", "CTO/RTI", Collections.<String,Object>emptyMap());
        att.core.TestCase testCase = new att.core.TestCase(3, "payment2", "CT", "CT001", Collections.<String>emptyList(),
                Collections.<String,Object>emptyMap(), Collections.singletonMap("invoke", stage), null);
        Path workbook = tempDir.resolve("testcase/payment2.xlsx");
        java.lang.reflect.Method values = PackageValidator.class.getDeclaredMethod("validateTemplateValues", StageTemplate.class,
                att.core.TestCase.class, att.core.StageCaseData.class, FrameworkConfig.class, Path.class);
        values.setAccessible(true);

        java.lang.reflect.InvocationTargetException thrown = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> values.invoke(validator, template, testCase, stage, config, workbook));
        DiagnosticException error = DiagnosticException.find(thrown.getCause());
        assertNotNull(error);
        assertEquals(DiagnosticCodes.CONTEXT_INVALID, error.code());
        assertEquals(tempDir.resolve("template.yaml").toString(), error.file());
        assertEquals("actions.invokePrecheck.call", error.field());
        assertEquals("CT", error.sheet());
        assertEquals(Integer.valueOf(3), error.row());
        assertEquals("testcase/payment2.xlsx!CT:3", error.context().toMap().get("caseFile"));
        assertEquals("testcase/payment2.xlsx", error.context().toMap().get("casePath"));
        assertEquals("CT", error.context().toMap().get("caseSheet"));
        assertEquals(Integer.valueOf(3), error.context().toMap().get("caseRow"));
        assertTrue(error.format().contains("testcase/payment2.xlsx!CT:3"));
    }

    @Test void validateTracksCaseVariablesAcrossOrderedStagesAndRejectsEarlyOrDuplicateUse() throws Exception {
        FrameworkConfig config = new FrameworkConfig(tempDir,tempDir,tempDir,"SIT",1000,tempDir,
                Collections.<String,ToolConfig>emptyMap(),null,null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        Map<String,att.core.StageCaseData> stages = new LinkedHashMap<String,att.core.StageCaseData>();
        att.core.StageCaseData prepare = new att.core.StageCaseData("prepare", "PREPARE", Collections.<String,Object>emptyMap());
        att.core.StageCaseData invoke = new att.core.StageCaseData("invoke", "INVOKE", Collections.<String,Object>emptyMap());
        stages.put("prepare", prepare); stages.put("invoke", invoke);
        att.core.TestCase testCase = new att.core.TestCase(3,"payment2","CT","CT001",Collections.<String>emptyList(),
                Collections.<String,Object>emptyMap(),stages,null);
        Map<String,Object> assignMap = new LinkedHashMap<String,Object>();
        assignMap.put("type","assign"); assignMap.put("name","txnSeq");
        assignMap.put("expression","ATT#{sysdate('yyyyMMdd')}");
        StageTemplate producer = new StageTemplate("PREPARE",tempDir,
                Collections.singletonList(new TemplateAction("buildTxnSeq",assignMap)));
        Map<String,Object> logMap = new LinkedHashMap<String,Object>();
        logMap.put("type","log"); logMap.put("message","id=${CASE.VARS.txnSeq}");
        StageTemplate consumer = new StageTemplate("INVOKE",tempDir,
                Collections.singletonList(new TemplateAction("useTxnSeq",logMap)));
        java.lang.reflect.Method values = PackageValidator.class.getDeclaredMethod("validateTemplateValues", StageTemplate.class,
                att.core.TestCase.class, att.core.StageCaseData.class, FrameworkConfig.class, Path.class, Set.class);
        values.setAccessible(true);
        Set<String> assigned = new LinkedHashSet<String>();
        assertDoesNotThrow(() -> { try { values.invoke(validator,producer,testCase,prepare,config,tempDir.resolve("payment2.xlsx"),assigned); }
            catch (java.lang.reflect.InvocationTargetException e) { throw new RuntimeException(e.getCause()); }
            catch (Exception e) { throw new RuntimeException(e); } });
        assertTrue(assigned.contains("txnSeq"));
        assertDoesNotThrow(() -> { try { values.invoke(validator,consumer,testCase,invoke,config,tempDir.resolve("payment2.xlsx"),assigned); }
            catch (java.lang.reflect.InvocationTargetException e) { throw new RuntimeException(e.getCause()); }
            catch (Exception e) { throw new RuntimeException(e); } });

        Set<String> empty = new LinkedHashSet<String>();
        java.lang.reflect.InvocationTargetException early = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> values.invoke(validator,consumer,testCase,invoke,config,tempDir.resolve("payment2.xlsx"),empty));
        DiagnosticException earlyError = DiagnosticException.find(early.getCause());
        assertNotNull(earlyError);
        assertEquals(DiagnosticCodes.CONTEXT_INVALID, earlyError.code());
        assertEquals("actions.useTxnSeq.message", earlyError.field());

        java.lang.reflect.InvocationTargetException duplicate = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> values.invoke(validator,producer,testCase,prepare,config,tempDir.resolve("payment2.xlsx"),assigned));
        DiagnosticException duplicateError = DiagnosticException.find(duplicate.getCause());
        assertNotNull(duplicateError);
        assertEquals(DiagnosticCodes.CONTEXT_INVALID, duplicateError.code());
        assertEquals("actions.buildTxnSeq.name", duplicateError.field());
    }

    @Test void validateFlowReadsAssignedCaseVariableThroughOrdinaryContext() throws Exception {
        Path flowDirectory = tempDir.resolve("flows/copy");
        Files.createDirectories(flowDirectory);
        Files.write(flowDirectory.resolve("flow.yaml"), ("schemaVersion: att-flow/v3.4\n"
                + "id: common.copy.v1\nname: Copy\ndescription: Copy\n"
                + "actions:\n  note: {type: log, message: '${CASE.VARS.SrcRefNo}'}\n").getBytes("UTF-8"));
        FrameworkConfig config = new FrameworkConfig(tempDir,tempDir,tempDir,"SIT",1000,tempDir,
                Collections.<String,ToolConfig>emptyMap(),null,null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        java.lang.reflect.Field registryField = PackageValidator.class.getDeclaredField("flows");
        registryField.setAccessible(true);
        registryField.set(validator, new att.flow.FlowRegistry(tempDir, tempDir));

        TemplateAction call = new TemplateAction("copy", map("type", "flow", "use", "common.copy.v1"),
                "att-template/v3.4");
        StageTemplate template = new StageTemplate("COPY", tempDir, Collections.singletonList(call), "att-template/v3.4");
        att.core.StageCaseData stage = new att.core.StageCaseData("invoke", "COPY", Collections.<String,Object>emptyMap());
        att.core.TestCase testCase = new att.core.TestCase(2, "payment", "sheet", "TC001", Collections.<String>emptyList(),
                Collections.<String,Object>emptyMap(), Collections.singletonMap("invoke", stage), null);
        java.lang.reflect.Method values = PackageValidator.class.getDeclaredMethod("validateTemplateValues", StageTemplate.class,
                att.core.TestCase.class, att.core.StageCaseData.class, FrameworkConfig.class, Path.class, Set.class);
        values.setAccessible(true);
        Set<String> assigned = new LinkedHashSet<String>();
        assigned.add("SrcRefNo");

        assertDoesNotThrow(() -> { try {
            values.invoke(validator, template, testCase, stage, config, tempDir.resolve("payment.xlsx"), assigned);
        } catch (java.lang.reflect.InvocationTargetException e) { throw new RuntimeException(e.getCause()); }
        catch (Exception e) { throw new RuntimeException(e); } });
    }

    @Test void validateFlowRootlessActionShorthandUsesTheFlowLocalScope() throws Exception {
        Path flowDirectory = tempDir.resolve("flows/rootless");
        Files.createDirectories(flowDirectory);
        Files.write(flowDirectory.resolve("flow.yaml"), ("schemaVersion: att-flow/v3.4\n"
                + "id: common.rootless.v1\nname: Rootless\ndescription: Rootless\n"
                + "actions:\n  prepare: {type: log, message: ready}\n"
                + "  consume: {type: log, message: '${prepare.output.result}'}\n").getBytes("UTF-8"));
        FrameworkConfig config = new FrameworkConfig(tempDir,tempDir,tempDir,"SIT",1000,tempDir,
                Collections.<String,ToolConfig>emptyMap(),null,null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        java.lang.reflect.Field registryField = PackageValidator.class.getDeclaredField("flows");
        registryField.setAccessible(true);
        registryField.set(validator, new att.flow.FlowRegistry(tempDir, tempDir));

        TemplateAction call = new TemplateAction("callRootless", map("type", "flow", "use", "common.rootless.v1"),
                "att-template/v3.4");
        StageTemplate template = new StageTemplate("ROOTLESS", tempDir, Collections.singletonList(call), "att-template/v3.4");
        att.core.StageCaseData stage = new att.core.StageCaseData("invoke", "ROOTLESS", Collections.<String,Object>emptyMap());
        att.core.TestCase testCase = new att.core.TestCase(2, "payment", "sheet", "TC001", Collections.<String>emptyList(),
                Collections.<String,Object>emptyMap(), Collections.singletonMap("invoke", stage), null);
        java.lang.reflect.Method values = PackageValidator.class.getDeclaredMethod("validateTemplateValues", StageTemplate.class,
                att.core.TestCase.class, att.core.StageCaseData.class, FrameworkConfig.class, Path.class, Set.class);
        values.setAccessible(true);
        assertDoesNotThrow(() -> { try {
            values.invoke(validator, template, testCase, stage, config, tempDir.resolve("payment.xlsx"), new LinkedHashSet<String>());
        } catch (java.lang.reflect.InvocationTargetException e) { throw new RuntimeException(e.getCause()); }
        catch (Exception e) { throw new RuntimeException(e); } });
    }

    @Test void validateRootlessActionReferencesRespectPublicationTiming() throws Exception {
        FrameworkConfig config = new FrameworkConfig(tempDir,tempDir,tempDir,"SIT",1000,tempDir,
                Collections.<String,ToolConfig>emptyMap(),null,null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        att.core.StageCaseData stage = new att.core.StageCaseData("invoke", "TIMING", Collections.<String,Object>emptyMap());
        att.core.TestCase testCase = new att.core.TestCase(2, "payment", "sheet", "TC001", Collections.<String>emptyList(),
                Collections.<String,Object>emptyMap(), Collections.singletonMap("invoke", stage), null);
        java.lang.reflect.Method values = PackageValidator.class.getDeclaredMethod("validateTemplateValues", StageTemplate.class,
                att.core.TestCase.class, att.core.StageCaseData.class, FrameworkConfig.class, Path.class, Set.class);
        values.setAccessible(true);

        TemplateAction selfReference = new TemplateAction("show", map("type", "log",
                "message", "${show.output.result}"));
        java.lang.reflect.InvocationTargetException error = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> values.invoke(validator, new StageTemplate("TIMING", tempDir,
                        Collections.singletonList(selfReference)), testCase, stage, config,
                        tempDir.resolve("payment.xlsx"), new LinkedHashSet<String>()));
        DiagnosticException diagnostic = DiagnosticException.find(error.getCause());
        assertNotNull(diagnostic);
        assertEquals(DiagnosticCodes.CONTEXT_INVALID, diagnostic.code());
        assertTrue(diagnostic.detail().contains("has not completed"));

        TemplateAction previous = new TemplateAction("show", map("type", "log",
                "message", "${prepare.output.result}"));
        TemplateAction prepare = new TemplateAction("prepare", map("type", "log", "message", "ready"));
        assertDoesNotThrow(() -> { try {
            values.invoke(validator, new StageTemplate("TIMING", tempDir, Arrays.asList(prepare, previous)),
                    testCase, stage, config, tempDir.resolve("payment.xlsx"), new LinkedHashSet<String>());
        } catch (java.lang.reflect.InvocationTargetException e) { throw new RuntimeException(e.getCause()); }
        catch (Exception e) { throw new RuntimeException(e); } });

        TemplateAction postPublication = new TemplateAction("show", map("type", "log",
                "message", "ready", "description", "${show.output.result}"));
        assertDoesNotThrow(() -> { try {
            values.invoke(validator, new StageTemplate("TIMING", tempDir,
                    Collections.singletonList(postPublication)), testCase, stage, config,
                    tempDir.resolve("payment.xlsx"), new LinkedHashSet<String>());
        } catch (java.lang.reflect.InvocationTargetException e) { throw new RuntimeException(e.getCause()); }
        catch (Exception e) { throw new RuntimeException(e); } });
    }

    @Test void activeReferencesToDisabledActionsRemainUnresolved() throws Exception {
        Path directory = tempDir.resolve("templates/x-reference");
        Files.createDirectories(directory);
        Files.write(directory.resolve("template.yaml"), ("schemaVersion: att-template/v3.6\nname: Reference\ndescription: Disabled target\nactions:\n"
                + "  x-disabled: {type: log, message: hidden}\n"
                + "  read: {type: log, message: '${EXEC.ACTIONS.x-disabled.output.result}'}\n").getBytes("UTF-8"));
        StageTemplate template = new StageTemplateLoader(tempDir, java.nio.file.Paths.get("templates")).load("x-reference");
        assertEquals(Collections.singletonList("read"), Arrays.asList(template.actions().get(0).id()));

        FrameworkConfig config = new FrameworkConfig(tempDir, tempDir, tempDir, "SIT", 1000, tempDir,
                Collections.<String, ToolConfig>emptyMap(), null, null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        att.core.StageCaseData stage = new att.core.StageCaseData("invoke", "Reference", Collections.<String, Object>emptyMap());
        att.core.TestCase testCase = new att.core.TestCase(2, "suite", "sheet", "TC1", Collections.<String>emptyList(),
                Collections.<String, Object>emptyMap(), Collections.singletonMap("invoke", stage), null);
        java.lang.reflect.Method values = PackageValidator.class.getDeclaredMethod("validateTemplateValues", StageTemplate.class,
                att.core.TestCase.class, att.core.StageCaseData.class, FrameworkConfig.class, Path.class, Set.class);
        values.setAccessible(true);
        java.lang.reflect.InvocationTargetException error = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> values.invoke(validator, template, testCase, stage, config, tempDir.resolve("case.xlsx"), new LinkedHashSet<String>()));
        assertEquals(DiagnosticCodes.CONTEXT_INVALID, DiagnosticException.find(error.getCause()).code());
    }

    @Test void validateDefersNestedShapeOfEarlierAssignButStillRejectsUnknownOrRealNullParents() throws Exception {
        FrameworkConfig config = new FrameworkConfig(tempDir,tempDir,tempDir,"SIT",1000,tempDir,
                Collections.<String,ToolConfig>emptyMap(),null,null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        Map<String,Object> data = new LinkedHashMap<String,Object>();
        data.put("response", Collections.singletonMap("status", "SUCCESS"));
        data.put("actualNull", null);
        att.core.StageCaseData stage = new att.core.StageCaseData("verify", "VERIFY", Collections.<String,Object>emptyMap());
        att.core.TestCase testCase = new att.core.TestCase(2,"payment","sheet","TC001",Collections.<String>emptyList(),
                data,Collections.singletonMap("verify", stage),null);
        java.lang.reflect.Method values = PackageValidator.class.getDeclaredMethod("validateTemplateValues", StageTemplate.class,
                att.core.TestCase.class, att.core.StageCaseData.class, FrameworkConfig.class, Path.class, Set.class);
        values.setAccessible(true);

        TemplateAction assign = new TemplateAction("capture", map("type","assign","name","captured","expression","${CASE.response}"));
        TemplateAction nested = new TemplateAction("use", map("type","log","message","${CASE.VARS.captured.status}"));
        StageTemplate valid = new StageTemplate("VERIFY",tempDir,Arrays.asList(assign,nested));
        assertDoesNotThrow(() -> { try {
            values.invoke(validator,valid,testCase,stage,config,tempDir.resolve("payment.xlsx"),new LinkedHashSet<String>());
        } catch (java.lang.reflect.InvocationTargetException e) { throw new RuntimeException(e.getCause()); }
        catch (Exception e) { throw new RuntimeException(e); } });

        TemplateAction unknown = new TemplateAction("unknown", map("type","log","message","${CASE.VARS.missing.status}"));
        java.lang.reflect.InvocationTargetException unknownError = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> values.invoke(validator,new StageTemplate("VERIFY",tempDir,Arrays.asList(assign,unknown)),testCase,stage,
                        config,tempDir.resolve("payment.xlsx"),new LinkedHashSet<String>()));
        assertEquals(DiagnosticCodes.CONTEXT_INVALID, DiagnosticException.find(unknownError.getCause()).code());

        TemplateAction realNull = new TemplateAction("realNull", map("type","log","message","${CASE.actualNull.status}"));
        java.lang.reflect.InvocationTargetException nullError = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> values.invoke(validator,new StageTemplate("VERIFY",tempDir,Collections.singletonList(realNull)),testCase,stage,
                        config,tempDir.resolve("payment.xlsx"),new LinkedHashSet<String>()));
        assertEquals(DiagnosticCodes.CONTEXT_INVALID, DiagnosticException.find(nullError.getCause()).code());
    }

    @Test void validateAllowsRepeatedFlowActionIdsButRejectsSameScopeDuplicates() throws Exception {
        Path flowA = tempDir.resolve("flows/a");
        Path flowB = tempDir.resolve("flows/b");
        Files.createDirectories(flowA); Files.createDirectories(flowB);
        Files.write(flowA.resolve("flow.yaml"), ("schemaVersion: att-flow/v3.4\nid: common.a.v1\nname: A\ndescription: A\nactions:\n"
                + "  shared: {type: log, message: a}\n").getBytes("UTF-8"));
        Files.write(flowB.resolve("flow.yaml"), ("schemaVersion: att-flow/v3.4\nid: common.b.v1\nname: B\ndescription: B\nactions:\n"
                + "  shared: {type: log, message: b}\n").getBytes("UTF-8"));
        Path flowC = tempDir.resolve("flows/c"); Files.createDirectories(flowC);
        Files.write(flowC.resolve("flow.yaml"), ("schemaVersion: att-flow/v3.4\nid: common.c.v1\nname: C\ndescription: C\nactions:\n"
                + "  nestedA: {type: flow, use: common.a.v1}\n").getBytes("UTF-8"));
        FrameworkConfig config = new FrameworkConfig(tempDir,tempDir,tempDir,"SIT",1000,tempDir,
                Collections.<String,ToolConfig>emptyMap(),null,null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        java.lang.reflect.Field registryField = PackageValidator.class.getDeclaredField("flows");
        registryField.setAccessible(true);
        registryField.set(validator, new att.flow.FlowRegistry(tempDir, tempDir));
        java.lang.reflect.Method contract = PackageValidator.class.getDeclaredMethod("validateTemplate",StageTemplate.class,FrameworkConfig.class);
        contract.setAccessible(true);

        StageTemplate templateVsFlow = new StageTemplate("T", tempDir, Collections.singletonList(
                new TemplateAction("shared", map("type", "flow", "use", "common.a.v1"), "att-template/v3.4")), "att-template/v3.4");
        assertDoesNotThrow(() -> contract.invoke(validator, templateVsFlow, config));

        StageTemplate flowVsFlow = new StageTemplate("T", tempDir, Arrays.asList(
                new TemplateAction("callA", map("type", "flow", "use", "common.a.v1"), "att-template/v3.4"),
                new TemplateAction("callB", map("type", "flow", "use", "common.b.v1"), "att-template/v3.4")), "att-template/v3.4");
        assertDoesNotThrow(() -> contract.invoke(validator, flowVsFlow, config));

        StageTemplate repeated = new StageTemplate("T", tempDir, Arrays.asList(
                new TemplateAction("first", map("type", "flow", "use", "common.a.v1"), "att-template/v3.4"),
                new TemplateAction("second", map("type", "flow", "use", "common.a.v1"), "att-template/v3.4")), "att-template/v3.4");
        assertDoesNotThrow(() -> contract.invoke(validator, repeated, config));

        StageTemplate nested = new StageTemplate("T", tempDir, Arrays.asList(
                new TemplateAction("shared", map("type", "log", "message", "template"), "att-template/v3.4"),
                new TemplateAction("callC", map("type", "flow", "use", "common.c.v1"), "att-template/v3.4")), "att-template/v3.4");
        assertDoesNotThrow(() -> contract.invoke(validator, nested, config));

        StageTemplate sameScope = new StageTemplate("T", tempDir, Arrays.asList(
                new TemplateAction("shared", map("type", "log", "message", "first"), "att-template/v3.4"),
                new TemplateAction("shared", map("type", "log", "message", "second"), "att-template/v3.4")), "att-template/v3.4");
        assertExpandedCollision(contract, validator, sameScope, config);
    }

    @Test void validateRejectsCaseVariableAssignmentCollisionInsideFlow() throws Exception {
        Path flow = tempDir.resolve("flows/assignment"); Files.createDirectories(flow);
        Files.write(flow.resolve("flow.yaml"), ("schemaVersion: att-flow/v3.4\nid: common.assignment.v1\nname: Assignment\ndescription: Assignment\nactions:\n"
                + "  innerAssign: {type: assign, name: sharedVariable, expression: flow}\n").getBytes("UTF-8"));
        FrameworkConfig config = new FrameworkConfig(tempDir,tempDir,tempDir,"SIT",1000,tempDir,
                Collections.<String,ToolConfig>emptyMap(),null,null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        java.lang.reflect.Field registryField = PackageValidator.class.getDeclaredField("flows");
        registryField.setAccessible(true);
        registryField.set(validator, new att.flow.FlowRegistry(tempDir, tempDir));
        java.lang.reflect.Method contract = PackageValidator.class.getDeclaredMethod("validateTemplate",StageTemplate.class,FrameworkConfig.class);
        contract.setAccessible(true);
        StageTemplate template = new StageTemplate("T", tempDir, Arrays.asList(
                new TemplateAction("outerAssign", map("type", "assign", "name", "sharedVariable", "expression", "template"), "att-template/v3.4"),
                new TemplateAction("callAssignment", map("type", "flow", "use", "common.assignment.v1"), "att-template/v3.4")), "att-template/v3.4");

        java.lang.reflect.InvocationTargetException error = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> contract.invoke(validator, template, config));
        assertTrue(String.valueOf(error.getCause().getMessage()).contains("Duplicate EXEC.VARS assignment"));
    }

    @Test void validateSetOrderingAllowsConditionalAndCallerProvidedFlowTargets() throws Exception {
        FrameworkConfig config = new FrameworkConfig(tempDir, tempDir, tempDir, "SIT", 1000, tempDir,
                Collections.<String,ToolConfig>emptyMap(), null, null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        java.lang.reflect.Method values = PackageValidator.class.getDeclaredMethod("validateTemplateValues",
                StageTemplate.class, att.core.TestCase.class, att.core.StageCaseData.class,
                FrameworkConfig.class, Path.class, Set.class);
        values.setAccessible(true);
        att.core.StageCaseData stage = new att.core.StageCaseData("invoke", "T", Collections.<String,Object>emptyMap());
        att.core.TestCase testCase = new att.core.TestCase(2, "book", "sheet", "TC1", Collections.<String>emptyList(),
                Collections.<String,Object>emptyMap(), Collections.singletonMap("invoke", stage), null);
        Path caseFile = tempDir.resolve("cases.xlsx");

        StageTemplate missing = new StageTemplate("T", tempDir, Arrays.asList(
                new TemplateAction("tooEarly", map("type", "set", "name", "counter", "expression", "1", "onFailure", "continue"), att.Version.TEMPLATE_SCHEMA),
                new TemplateAction("assignLater", map("type", "assign", "name", "counter", "expression", "1"), att.Version.TEMPLATE_SCHEMA)),
                att.Version.TEMPLATE_SCHEMA);
        java.lang.reflect.InvocationTargetException early = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> values.invoke(validator, missing, testCase, stage, config, caseFile, new LinkedHashSet<String>()));
        DiagnosticException missingVariable = DiagnosticException.find(early.getCause());
        assertNotNull(missingVariable);
        assertEquals(DiagnosticCodes.CONTEXT_INVALID, missingVariable.code());
        assertEquals("actions.tooEarly.name", missingVariable.field());

        StageTemplate conditional = new StageTemplate("T", tempDir, Arrays.asList(
                new TemplateAction("maybe", map("type", "set", "name", "counter", "expression", "1", "runWhen", "false"), att.Version.TEMPLATE_SCHEMA),
                new TemplateAction("assignAfterSkip", map("type", "assign", "name", "counter", "expression", "1"), att.Version.TEMPLATE_SCHEMA)),
                att.Version.TEMPLATE_SCHEMA);
        assertDoesNotThrow(() -> {
            try { values.invoke(validator, conditional, testCase, stage, config, caseFile, new LinkedHashSet<String>()); }
            catch (java.lang.reflect.InvocationTargetException e) { throw new RuntimeException(e.getCause()); }
            catch (Exception e) { throw new RuntimeException(e); }
        });

        Path flowDirectory = tempDir.resolve("templates/flows/caller-counter");
        Files.createDirectories(flowDirectory);
        Files.write(flowDirectory.resolve("flow.yaml"), ("schemaVersion: att-flow/v3.6\nid: common.caller-counter.v1\n"
                + "name: Caller counter\ndescription: Update a caller value\nactions:\n"
                + "  increment: {type: set, name: counter, expression: '#{${EXEC.VARS.counter} + 1}'}\n")
                .getBytes("UTF-8"));
        java.lang.reflect.Field registryField = PackageValidator.class.getDeclaredField("flows");
        registryField.setAccessible(true);
        registryField.set(validator, new att.flow.FlowRegistry(tempDir, tempDir.resolve("templates")));
        Map<String,Object> flowCall = map("type", "flow", "use", "common.caller-counter.v1", "runWhen", "false");
        StageTemplate caller = new StageTemplate("T", tempDir, Arrays.asList(
                new TemplateAction("update", flowCall, att.Version.TEMPLATE_SCHEMA),
                new TemplateAction("assignAfterFlow", map("type", "assign", "name", "counter", "expression", "2"), att.Version.TEMPLATE_SCHEMA)), att.Version.TEMPLATE_SCHEMA);
        java.lang.reflect.Method bootstrapValues = PackageValidator.class.getDeclaredMethod("validateTemplateValues",
                StageTemplate.class, att.core.TestCase.class, att.core.StageCaseData.class,
                FrameworkConfig.class, Path.class, Set.class, String.class, Map.class, Map.class);
        bootstrapValues.setAccessible(true);
        assertDoesNotThrow(() -> {
            try { bootstrapValues.invoke(validator, caller, testCase, stage, config, caseFile,
                    new LinkedHashSet<String>(), "debug", null, Collections.<String,Object>singletonMap("counter", 0)); }
            catch (java.lang.reflect.InvocationTargetException e) { throw new RuntimeException(e.getCause()); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
    }

    @Test void validateSetConsumesBootstrapAssignAllowanceButDoesNotReplaceDuplicateAssignGuard() throws Exception {
        FrameworkConfig config = new FrameworkConfig(tempDir, tempDir, tempDir, "SIT", 1000, tempDir,
                Collections.<String,ToolConfig>emptyMap(), null, null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        java.lang.reflect.Method values = PackageValidator.class.getDeclaredMethod("validateTemplateValues",
                StageTemplate.class, att.core.TestCase.class, att.core.StageCaseData.class,
                FrameworkConfig.class, Path.class, Set.class, String.class, Map.class, Map.class);
        values.setAccessible(true);
        att.core.StageCaseData stage = new att.core.StageCaseData("invoke", "T", Collections.<String,Object>emptyMap());
        att.core.TestCase testCase = new att.core.TestCase(2, "book", "sheet", "TC1", Collections.<String>emptyList(),
                Collections.<String,Object>emptyMap(), Collections.singletonMap("invoke", stage), null);
        StageTemplate template = new StageTemplate("T", tempDir, Arrays.asList(
                new TemplateAction("setValue", map("type", "set", "name", "counter", "expression", "2"), att.Version.TEMPLATE_SCHEMA),
                new TemplateAction("assignAgain", map("type", "assign", "name", "counter", "expression", "3"), att.Version.TEMPLATE_SCHEMA)),
                att.Version.TEMPLATE_SCHEMA);
        java.lang.reflect.InvocationTargetException duplicate = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> values.invoke(validator, template, testCase, stage, config, tempDir.resolve("cases.xlsx"),
                        new LinkedHashSet<String>(), "debug", null, Collections.<String,Object>singletonMap("counter", 1)));
        DiagnosticException error = DiagnosticException.find(duplicate.getCause());
        assertNotNull(error);
        assertEquals(DiagnosticCodes.CONTEXT_INVALID, error.code());
        assertEquals("actions.assignAgain.name", error.field());
    }

    @Test void validateSetSupportsTheCommonRetryContractAndRequiresAnAssertionForAssertionRetries() throws Exception {
        FrameworkConfig config = new FrameworkConfig(tempDir, tempDir, tempDir, "SIT", 1000, tempDir,
                Collections.<String,ToolConfig>emptyMap(), null, null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        java.lang.reflect.Method contract = PackageValidator.class.getDeclaredMethod(
                "validateTemplate", StageTemplate.class, FrameworkConfig.class);
        contract.setAccessible(true);
        Map<String,Object> assignment = map("type", "assign", "name", "counter", "expression", "#{0}");
        Map<String,Object> retry = map("maxAttempts", 2, "intervalMs", 0,
                "retryOn", Collections.singletonList("ASSERTION"));
        TemplateAction setWithAssertion = new TemplateAction("retrySet", map("type", "set", "name", "counter",
                "expression", "#{10}", "assert", "${output.result} == 10", "retry", retry), att.Version.TEMPLATE_SCHEMA);
        StageTemplate valid = new StageTemplate("T", tempDir, Arrays.asList(
                new TemplateAction("initialize", assignment, att.Version.TEMPLATE_SCHEMA), setWithAssertion),
                att.Version.TEMPLATE_SCHEMA);
        assertDoesNotThrow(() -> {
            try { contract.invoke(validator, valid, config); }
            catch (java.lang.reflect.InvocationTargetException error) { throw new RuntimeException(error.getCause()); }
            catch (Exception error) { throw new RuntimeException(error); }
        });

        TemplateAction missingAssertion = new TemplateAction("retrySet", map("type", "set", "name", "counter",
                "expression", "#{10}", "retry", retry), att.Version.TEMPLATE_SCHEMA);
        StageTemplate invalid = new StageTemplate("T", tempDir, Arrays.asList(
                new TemplateAction("initialize", assignment, att.Version.TEMPLATE_SCHEMA), missingAssertion),
                att.Version.TEMPLATE_SCHEMA);
        java.lang.reflect.InvocationTargetException thrown = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> contract.invoke(validator, invalid, config));
        assertTrue(String.valueOf(thrown.getCause().getMessage()).contains("retryOn ASSERTION requires action assert"));
    }

    private void assertExpandedCollision(java.lang.reflect.Method contract, PackageValidator validator,
                                         StageTemplate template, FrameworkConfig config) throws Exception {
        java.lang.reflect.InvocationTargetException error = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> contract.invoke(validator, template, config));
        assertTrue(String.valueOf(error.getCause().getMessage()).contains("Duplicate Action ID"),
                String.valueOf(error.getCause().getMessage()));
    }

    @Test void validateAssignExpressionUsesNormalInlineCallContracts() throws Exception {
        FrameworkConfig config = new FrameworkConfig(tempDir,tempDir,tempDir,"SIT",1000,tempDir,
                Collections.<String,ToolConfig>emptyMap(),null,null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        Map<String,Object> assign = new LinkedHashMap<String,Object>();
        assign.put("type","assign"); assign.put("name","txnSeq"); assign.put("expression","#{missing.getSeq()}");
        StageTemplate template = new StageTemplate("ASSIGN",tempDir,
                Collections.singletonList(new TemplateAction("build",assign)));
        java.lang.reflect.Method contract = PackageValidator.class.getDeclaredMethod("validateTemplate",StageTemplate.class,FrameworkConfig.class);
        contract.setAccessible(true);
        java.lang.reflect.InvocationTargetException thrown = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> contract.invoke(validator,template,config));
        DiagnosticException error = DiagnosticException.find(thrown.getCause());
        assertNotNull(error);
        assertEquals(DiagnosticCodes.TOOL_INVALID,error.code());
        assertEquals("build",error.action());
    }

    @Test void validateRejectsInvalidStaticSystemDateFormatBeforeRun() throws Exception {
        Path payload = tempDir.resolve("date.txt");
        Files.write(payload, "date=#{sysdate(\"yyyy-MM-dd'\")}".getBytes("UTF-8"));
        FrameworkConfig config = new FrameworkConfig(tempDir,tempDir,tempDir,"SIT",1000,tempDir,
                Collections.<String,ToolConfig>emptyMap(),null,null);
        PackageValidator validator = new PackageValidator(tempDir, config);
        Map<String,Object> render = new LinkedHashMap<String,Object>();
        render.put("type", "render"); render.put("payload", "date.txt");
        StageTemplate template = new StageTemplate("DATES", tempDir,
                Collections.singletonList(new TemplateAction("date", render, "att-template/v3.4")), "att-template/v3.4");
        java.lang.reflect.Method contract = PackageValidator.class.getDeclaredMethod("validateTemplate", StageTemplate.class, FrameworkConfig.class);
        contract.setAccessible(true);

        java.lang.reflect.InvocationTargetException thrown = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> contract.invoke(validator, template, config));
        DiagnosticException error = DiagnosticException.find(thrown.getCause());
        assertNotNull(error);
        assertEquals(DiagnosticCodes.BUILTIN_INVALID, error.code());
        assertTrue(error.detail().contains("yyyy-MM-dd"));
    }

    @Test void sshToolValidationChecksIdentityButSkipsRemoteExecutable() throws Exception {
        Path identity = tempDir.resolve("id_ed25519"); Files.write(identity, new byte[]{1});
        ToolConfig remote = new ToolConfig("remote.query", "query", "remote", "Query", "Remote query",
                Arrays.asList("/remote/not-present", "arg"), Collections.<String>emptyList(), "txt",
                Collections.<String,ToolArgumentConfig>emptyMap(), new SshConfig("host.example", "att", 22, identity.toString()));
        PackageValidator validator = new PackageValidator(tempDir, new FrameworkConfig(tempDir,tempDir,tempDir,"SIT",1000,tempDir,Collections.<String,ToolConfig>emptyMap(),null,null));
        java.lang.reflect.Method method = PackageValidator.class.getDeclaredMethod("validateToolExecutable", ToolConfig.class); method.setAccessible(true);
        assertDoesNotThrow(() -> { try { method.invoke(validator, remote); } catch (java.lang.reflect.InvocationTargetException e) { throw new RuntimeException(e.getCause()); } catch (Exception e) { throw new RuntimeException(e); } });
        ToolConfig missingKey = new ToolConfig("remote.query", "query", "remote", "Query", "Remote query",
                Arrays.asList("/remote/not-present"), Collections.<String>emptyList(), "txt",
                Collections.<String,ToolArgumentConfig>emptyMap(), new SshConfig("host.example", "att", 22, "missing-key"));
        assertThrows(java.lang.reflect.InvocationTargetException.class, () -> method.invoke(validator, missingKey));
    }

    @Test void allSelectionUsesConfiguredRecursiveTestcaseRoot() throws Exception {
        Path cases = tempDir.resolve("custom/cases/nested");
        Files.createDirectories(cases);
        Files.write(cases.resolve("sample.xlsx"), new byte[]{0});
        FrameworkConfig config = new FrameworkConfig(tempDir,tempDir,tempDir,"SIT",1000,tempDir,
                java.nio.file.Paths.get("custom/cases"),Collections.<String,ToolConfig>emptyMap(),null,null,
                null,"","",null,null,1,"ignore","");
        PackageValidator validator = new PackageValidator(tempDir,config);
        java.lang.reflect.Method method = PackageValidator.class.getDeclaredMethod("suites",att.core.ExecutionOptions.class);
        method.setAccessible(true);
        @SuppressWarnings("unchecked") List<Path> suites = (List<Path>) method.invoke(validator,att.core.ExecutionOptionsTestSupport.parse(new String[]{"validate","--package"}));
        assertEquals(Collections.singletonList(cases.resolve("sample.xlsx")), suites);
    }

    @Test void packageValidationResolvesNativeDefinitionsAndRejectsBrokenFlowBindings() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("native-validate"));
        att.TestSchemas.install(root);
        Files.createDirectories(root.resolve("config"));
        Files.createDirectories(root.resolve("flows/demo"));
        Files.createDirectories(root.resolve("testcase/demo"));
        Files.write(root.resolve("package.yaml"),
                ("schemaVersion: att-package/v2\nresources:\n  flowRoot: flows\n  testcaseRoot: testcase\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.write(root.resolve("config/config.yaml"),
                ("schemaVersion: att-config/v2.15\nenvironment: SIT\n"
                        + "templates: {root: templates}\ntestcase: {root: testcase}\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.write(root.resolve("flows/demo/flow.yaml"),
                ("schemaVersion: att-flow/v3.6\nid: demo.v1\nname: Demo\ndescription: Valid Flow.\n"
                        + "actions:\n  note:\n    type: log\n    message: ok\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Path definition = root.resolve("testcase/demo/testcase.yaml");
        Files.write(definition,
                ("schemaVersion: att-testcase/v1\nid: demo.broken\nflow: missing.flow.v1\n"
                        + "name: Broken\ndescription: Unresolved Flow.\ninputs: {}\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertFalse(Files.exists(root.resolve("templates")));

        FrameworkConfig loaded = new FrameworkConfigLoader().load(root.resolve("config/config.yaml"), root, root, "SIT");
        PackageValidator.ValidationSummary broken = new PackageValidator(root, loaded, root.resolve("config/config.yaml"))
                .validate(att.core.ExecutionOptionsTestSupport.parse(new String[]{"validate", "--package"}));
        assertFalse(broken.valid(), broken.diagnostics.toString());
        assertTrue(broken.diagnostics.stream().anyMatch(item -> item.severity() == Diagnostic.Severity.ERROR
                        && item.file() != null && item.file().replace('\\', '/').contains("testcase/demo/testcase.yaml")),
                broken.diagnostics.toString());

        Files.write(definition,
                ("schemaVersion: att-testcase/v1\nid: demo.ok\nflow: demo.v1\n"
                        + "name: Ok\ndescription: Bound Flow.\ninputs: {}\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        PackageValidator.ValidationSummary repaired = new PackageValidator(root, loaded, root.resolve("config/config.yaml"))
                .validate(att.core.ExecutionOptionsTestSupport.parse(new String[]{"validate", "--package"}));
        assertTrue(repaired.valid(), repaired.diagnostics.toString());
        assertTrue(repaired.cases >= 1, String.valueOf(repaired.cases));
        assertTrue(repaired.selectedCaseIds.contains("demo.ok.default")
                        || repaired.selectedCaseIds.stream().anyMatch(id -> id.startsWith("demo.ok")),
                String.valueOf(repaired.selectedCaseIds));
    }

    @Test void packageValidationAcceptsMoreThanPreviewLimitWithoutTruncationWarning() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("native-preview-limit"));
        att.TestSchemas.install(root);
        Files.createDirectories(root.resolve("config"));
        Files.createDirectories(root.resolve("flows/demo"));
        Files.createDirectories(root.resolve("testcase/many"));
        Files.write(root.resolve("package.yaml"),
                ("schemaVersion: att-package/v2\nresources:\n  flowRoot: flows\n  testcaseRoot: testcase\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.write(root.resolve("config/config.yaml"),
                ("schemaVersion: att-config/v2.15\nenvironment: SIT\n"
                        + "templates: {root: templates}\ntestcase: {root: testcase}\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.write(root.resolve("flows/demo/flow.yaml"),
                ("schemaVersion: att-flow/v3.6\nid: demo.v1\nname: Demo\ndescription: Valid Flow.\n"
                        + "actions:\n  note:\n    type: log\n    message: ok\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        StringBuilder records = new StringBuilder();
        for (int index = 1; index <= 101; index++) {
            records.append("    - recordId: r").append(index).append("\n")
                    .append("      data: {caseKey: c").append(index).append("}\n");
        }
        Files.write(root.resolve("testcase/many/testcase.yaml"),
                ("schemaVersion: att-testcase/v1\nid: demo.many\nflow: demo.v1\nname: Many\n"
                        + "caseIdExpression: \"${DATA.caseKey}\"\n"
                        + "dataSource:\n  type: inline\n  records:\n" + records
                        + "inputs: {}\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));

        FrameworkConfig loaded = new FrameworkConfigLoader().load(root.resolve("config/config.yaml"), root, root, "SIT");
        PackageValidator.ValidationSummary summary = new PackageValidator(root, loaded, root.resolve("config/config.yaml"))
                .validate(att.core.ExecutionOptionsTestSupport.parse(new String[]{"validate", "--package"}));
        assertTrue(summary.valid(), summary.diagnostics.toString());
        assertEquals(101, summary.cases);
        assertFalse(summary.diagnostics.stream().anyMatch(item ->
                        item.message() != null && item.message().toLowerCase(java.util.Locale.ROOT).contains("truncated")),
                summary.diagnostics.toString());
    }

    @Test void packageValidationRejectsIdentityCollisionOutsideTestcaseRoot() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("native-outside-identity"));
        att.TestSchemas.install(root);
        Files.createDirectories(root.resolve("config"));
        Files.createDirectories(root.resolve("flows/demo"));
        Files.createDirectories(root.resolve("testcase/inside"));
        Files.createDirectories(root.resolve("testdata/shadow"));
        Files.write(root.resolve("package.yaml"),
                ("schemaVersion: att-package/v2\nresources:\n  flowRoot: flows\n  testcaseRoot: testcase\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.write(root.resolve("config/config.yaml"),
                ("schemaVersion: att-config/v2.15\nenvironment: SIT\n"
                        + "templates: {root: templates}\ntestcase: {root: testcase}\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.write(root.resolve("flows/demo/flow.yaml"),
                ("schemaVersion: att-flow/v3.6\nid: demo.v1\nname: Demo\ndescription: Valid Flow.\n"
                        + "actions:\n  note:\n    type: log\n    message: ok\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.write(root.resolve("testcase/inside/testcase.yaml"),
                ("schemaVersion: att-testcase/v1\nid: demo.shared\nflow: demo.v1\nname: Inside\ninputs: {}\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.write(root.resolve("testdata/shadow/testcase.yaml"),
                ("schemaVersion: att-testcase/v1\nid: Demo.Shared\nflow: demo.v1\nname: Outside\ninputs: {}\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));

        FrameworkConfig loaded = new FrameworkConfigLoader().load(root.resolve("config/config.yaml"), root, root, "SIT");
        PackageValidator.ValidationSummary summary = new PackageValidator(root, loaded, root.resolve("config/config.yaml"))
                .validate(att.core.ExecutionOptionsTestSupport.parse(new String[]{"validate", "--package"}));
        assertFalse(summary.valid(), summary.diagnostics.toString());
        assertTrue(summary.diagnostics.stream().anyMatch(item -> item.severity() == Diagnostic.Severity.ERROR
                        && item.message() != null && item.message().toLowerCase(java.util.Locale.ROOT).contains("collides")),
                summary.diagnostics.toString());
    }

    @Test void packageValidationStopsAfterIdentityHardLimitWithoutRescanning() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("native-hard-limit"));
        att.TestSchemas.install(root);
        Files.createDirectories(root.resolve("config"));
        Files.createDirectories(root.resolve("flows/demo"));
        Files.write(root.resolve("package.yaml"),
                ("schemaVersion: att-package/v2\nresources:\n  flowRoot: flows\n  testcaseRoot: testcase\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.write(root.resolve("config/config.yaml"),
                ("schemaVersion: att-config/v2.15\nenvironment: SIT\n"
                        + "templates: {root: templates}\ntestcase: {root: testcase}\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.write(root.resolve("flows/demo/flow.yaml"),
                ("schemaVersion: att-flow/v3.6\nid: demo.v1\nname: Demo\ndescription: Valid Flow.\n"
                        + "actions:\n  note:\n    type: log\n    message: ok\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        int overLimit = att.testcase.TestCaseDefinitionResolver.MAX_PACKAGE_TEST_CASE_DEFINITIONS + 1;
        for (int index = 1; index <= overLimit; index++) {
            Path directory = Files.createDirectories(root.resolve("testcase/d" + index));
            Files.write(directory.resolve("testcase.yaml"),
                    ("schemaVersion: att-testcase/v1\nid: demo.d" + index + "\nflow: demo.v1\ninputs: {}\n")
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        FrameworkConfig loaded = new FrameworkConfigLoader().load(root.resolve("config/config.yaml"), root, root, "SIT");
        PackageValidator.ValidationSummary summary = new PackageValidator(root, loaded, root.resolve("config/config.yaml"))
                .validate(att.core.ExecutionOptionsTestSupport.parse(new String[]{"validate", "--package"}));
        assertFalse(summary.valid(), summary.diagnostics.toString());
        assertEquals(0, summary.cases);
        long identityErrors = summary.diagnostics.stream()
                .filter(item -> item.severity() == Diagnostic.Severity.ERROR
                        && item.message() != null
                        && item.message().toLowerCase(java.util.Locale.ROOT).contains("too many"))
                .count();
        assertEquals(1L, identityErrors, summary.diagnostics.toString());
    }

    @Test void packageValidationReportsIndependentDefinitionFailures() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("native-multi-failure"));
        att.TestSchemas.install(root);
        Files.createDirectories(root.resolve("config"));
        Files.createDirectories(root.resolve("flows/demo"));
        Files.createDirectories(root.resolve("testcase/broken-yaml"));
        Files.createDirectories(root.resolve("testcase/broken-flow"));
        Files.write(root.resolve("package.yaml"),
                ("schemaVersion: att-package/v2\nresources:\n  flowRoot: flows\n  testcaseRoot: testcase\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.write(root.resolve("config/config.yaml"),
                ("schemaVersion: att-config/v2.15\nenvironment: SIT\n"
                        + "templates: {root: templates}\ntestcase: {root: testcase}\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.write(root.resolve("flows/demo/flow.yaml"),
                ("schemaVersion: att-flow/v3.6\nid: demo.v1\nname: Demo\ndescription: Valid Flow.\n"
                        + "actions:\n  note:\n    type: log\n    message: ok\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.write(root.resolve("testcase/broken-yaml/testcase.yaml"),
                ("schemaVersion: att-testcase/v1\nid: [not-a-string\nflow: demo.v1\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.write(root.resolve("testcase/broken-flow/testcase.yaml"),
                ("schemaVersion: att-testcase/v1\nid: demo.flowMiss\nflow: missing.flow.v1\n"
                        + "name: Miss\ndescription: Unresolved Flow.\ninputs: {}\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));

        FrameworkConfig loaded = new FrameworkConfigLoader().load(root.resolve("config/config.yaml"), root, root, "SIT");
        PackageValidator.ValidationSummary summary = new PackageValidator(root, loaded, root.resolve("config/config.yaml"))
                .validate(att.core.ExecutionOptionsTestSupport.parse(new String[]{"validate", "--package"}));
        assertFalse(summary.valid(), summary.diagnostics.toString());
        assertTrue(summary.diagnostics.stream().anyMatch(item -> item.severity() == Diagnostic.Severity.ERROR
                        && item.file() != null
                        && item.file().replace('\\', '/').contains("testcase/broken-yaml/testcase.yaml")),
                summary.diagnostics.toString());
        assertTrue(summary.diagnostics.stream().anyMatch(item -> item.severity() == Diagnostic.Severity.ERROR
                        && item.file() != null
                        && item.file().replace('\\', '/').contains("testcase/broken-flow/testcase.yaml")),
                summary.diagnostics.toString());
    }

}
