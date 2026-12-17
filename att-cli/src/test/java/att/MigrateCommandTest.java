/* Author: Jeffrey + ChatGPT */
package att;

import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.*;

class MigrateCommandTest {
    @TempDir Path temp;

    @Test void dryRunAndWriteThroughCli() throws Exception {
        Path home = temp.resolve("att-home");
        Path pkg = home.resolve("packages/cli_migrate");
        Path output = temp.resolve("migrated");
        writeFixture(home, pkg);
        TestSchemas.install(home);
        TestSchemas.install(pkg);

        String previousHome = System.getProperty("att.home");
        try {
            System.setProperty("att.home", home.toString());
            Captured dry = capture(() -> MigrateCommand.run(new String[]{
                    "--package", "cli_migrate", "--dry-run", "--format", "json"}));
            assertEquals(0, dry.exitCode, dry.stdout + dry.stderr);
            assertTrue(dry.stdout.contains("\"dryRun\":true") || dry.stdout.contains("\"dryRun\": true"), dry.stdout);
            assertTrue(Files.exists(pkg.resolve("testcase/simple.xlsx")));

            Captured write = capture(() -> MigrateCommand.run(new String[]{
                    "--package", "cli_migrate", "--output", output.toString(), "--format", "json"}));
            assertEquals(0, write.exitCode, write.stdout + write.stderr);
            assertTrue(Files.isRegularFile(output.resolve("testcase/simple/testcase.yaml")));
            assertTrue(readUtf8(output.resolve("testcase/simple/testcase.yaml")).contains("sourceWorkbook"));
        } finally {
            if (previousHome == null) System.clearProperty("att.home");
            else System.setProperty("att.home", previousHome);
        }
    }

    @Test void explicitConfigPathIsHonored() throws Exception {
        Path home = temp.resolve("att-home-config");
        Path pkg = home.resolve("packages/cli_config");
        Path output = temp.resolve("migrated-config");
        Path customConfig = temp.resolve("custom-config/config.yaml");
        writeFixture(home, pkg);
        Files.createDirectories(customConfig.getParent());
        writeUtf8(customConfig,
                "schemaVersion: att-config/v2.13\noutputDirectory: output\nenvironment: SIT\ntimeoutMs: 12345\n"
                        + "templates: {root: templates}\ntestcase: {root: testcase}\n");
        TestSchemas.install(home);
        TestSchemas.install(pkg);
        String previousHome = System.getProperty("att.home");
        try {
            System.setProperty("att.home", home.toString());
            Captured write = capture(() -> MigrateCommand.run(new String[]{
                    "--package", "cli_config", "--output", output.toString(),
                    "--config", customConfig.toString(), "--format", "json"}));
            assertEquals(0, write.exitCode, write.stdout + write.stderr);
            assertTrue(write.stdout.contains("package-validation") || write.stdout.contains("CONVERTED"), write.stdout);
            assertTrue(Files.isRegularFile(output.resolve("testcase/simple/testcase.yaml")));
        } finally {
            if (previousHome == null) System.clearProperty("att.home");
            else System.setProperty("att.home", previousHome);
        }
    }

    @Test void installedRuntimeConfigRootRemainsSeparateFromPackageRoot() throws Exception {
        Path home = temp.resolve("att-home-runtime-root");
        Path pkg = home.resolve("packages/cli_runtime_root");
        Path output = temp.resolve("migrated-runtime-root");
        writeFixture(home, pkg);
        Files.createDirectories(home.resolve("config/sshhelpers"));
        writeUtf8(home.resolve("config/config.yaml"),
                "schemaVersion: att-config/v2.13\noutputDirectory: output\nenvironment: SIT\n"
                        + "templates: {root: templates}\ntestcase: {root: testcase}\n"
                        + "sshhelpers: [config/sshhelpers/synthetic.yaml]\n");
        writeUtf8(home.resolve("config/sshhelpers/synthetic.yaml"),
                "schemaVersion: att-sshhelper/v1.0\nid: synthetic\ndefaults: {user: test-user}\n"
                        + "instances: [{id: local, host: example.invalid}]\n");
        TestSchemas.install(home);
        TestSchemas.install(pkg);
        String previousHome = System.getProperty("att.home");
        try {
            System.setProperty("att.home", home.toString());
            Captured result = capture(() -> MigrateCommand.run(new String[]{
                    "--package", "cli_runtime_root", "--output", output.toString(), "--format", "json"}));
            assertEquals(0, result.exitCode, result.stdout + result.stderr);
            assertTrue(Files.isRegularFile(output.resolve("testcase/simple/testcase.yaml")));
            assertFalse(Files.exists(pkg.resolve("config/sshhelpers/synthetic.yaml")),
                    "Shared runtime Config files belong to ATT_HOME, not inside the Package.");
        } finally {
            if (previousHome == null) System.clearProperty("att.home");
            else System.setProperty("att.home", previousHome);
        }
    }

    @Test void relativeOutputUsesOriginalInvocationDirectory() throws Exception {
        Path home = temp.resolve("att-home-invocation-dir");
        Path pkg = home.resolve("packages/cli_invocation_dir");
        Path invocation = temp.resolve("original-invocation");
        Path output = invocation.resolve("artifacts/migrated");
        writeFixture(home, pkg);
        Files.createDirectories(output.getParent());
        TestSchemas.install(home);
        TestSchemas.install(pkg);
        String previousHome = System.getProperty("att.home");
        String previousInvocation = System.getProperty("att.invocationDir");
        try {
            System.setProperty("att.home", home.toString());
            System.setProperty("att.invocationDir", invocation.toString());
            Captured result = capture(() -> MigrateCommand.run(new String[]{
                    "--package", "cli_invocation_dir", "--output", "artifacts/migrated", "--format", "json"}));
            assertEquals(0, result.exitCode, result.stdout + result.stderr);
            assertTrue(Files.isRegularFile(output.resolve("testcase/simple/testcase.yaml")));
        } finally {
            if (previousHome == null) System.clearProperty("att.home");
            else System.setProperty("att.home", previousHome);
            if (previousInvocation == null) System.clearProperty("att.invocationDir");
            else System.setProperty("att.invocationDir", previousInvocation);
        }
    }

    @Test void shellLauncherPreservesInvocationDirectoryForRelativeOutput() throws Exception {
        Path home = temp.resolve("att-home-launcher");
        Path pkg = home.resolve("packages/cli_launcher");
        Path invocation = temp.resolve("launcher invocation");
        Path output = invocation.resolve("artifacts/migrated");
        Path log = temp.resolve("launcher.log");
        writeFixture(home, pkg);
        Files.createDirectories(invocation.resolve("artifacts"));
        TestSchemas.install(home);
        TestSchemas.install(pkg);

        Path repository = findRepositoryRoot(Paths.get(System.getProperty("user.dir")));
        ProcessBuilder builder = new ProcessBuilder("sh", repository.resolve("att.sh").toString(), "migrate",
                "--package", "cli_launcher", "--output", "artifacts/migrated", "--format", "json");
        builder.directory(invocation.toFile());
        builder.redirectErrorStream(true);
        builder.redirectOutput(log.toFile());
        builder.environment().put("ATT_HOME", home.toString());
        builder.environment().put("ATT_PACKAGE_ROOT", pkg.toString());
        Process process = builder.start();
        boolean finished = process.waitFor(90, java.util.concurrent.TimeUnit.SECONDS);
        if (!finished) process.destroyForcibly().waitFor();
        assertTrue(finished, "att.sh migrate must finish promptly");
        String outputText = readUtf8(log);
        assertEquals(0, process.exitValue(), outputText);
        assertTrue(Files.isRegularFile(output.resolve("testcase/simple/testcase.yaml")), outputText);
    }

    @Test void relativeOutputMissingParentReportsResolvedInvocationPath() throws Exception {
        Path home = temp.resolve("att-home-missing-output-parent");
        Path pkg = home.resolve("packages/cli_missing_output_parent");
        Path invocation = temp.resolve("missing-output-invocation");
        writeFixture(home, pkg);
        TestSchemas.install(home);
        TestSchemas.install(pkg);
        String previousHome = System.getProperty("att.home");
        String previousInvocation = System.getProperty("att.invocationDir");
        try {
            System.setProperty("att.home", home.toString());
            System.setProperty("att.invocationDir", invocation.toString());
            Captured result = capture(() -> MigrateCommand.run(new String[]{
                    "--package", "cli_missing_output_parent", "--output", "missing/migrated", "--format", "json"}));
            assertEquals(2, result.exitCode, result.stdout + result.stderr);
            assertTrue(result.stderr.contains(invocation.resolve("missing/migrated").toString()), result.stderr);
            assertTrue(result.stderr.contains(invocation.resolve("missing").toString()), result.stderr);
        } finally {
            if (previousHome == null) System.clearProperty("att.home");
            else System.setProperty("att.home", previousHome);
            if (previousInvocation == null) System.clearProperty("att.invocationDir");
            else System.setProperty("att.invocationDir", previousInvocation);
        }
    }

    @Test void rejectsMissingPackageAndOverlappingOutput() throws Exception {
        Captured missing = capture(() -> MigrateCommand.run(new String[]{"--dry-run"}));
        assertEquals(2, missing.exitCode);
        assertTrue(missing.stderr.contains("--package"));

        Path home = temp.resolve("home-overlap");
        Path pkg = home.resolve("packages/overlap");
        writeFixture(home, pkg);
        TestSchemas.install(home);
        TestSchemas.install(pkg);
        String previousHome = System.getProperty("att.home");
        try {
            System.setProperty("att.home", home.toString());
            Captured overlap = capture(() -> MigrateCommand.run(new String[]{
                    "--package", "overlap", "--output", pkg.resolve("nested-out").toString()}));
            assertEquals(2, overlap.exitCode, overlap.stderr);
            assertTrue(overlap.stderr.toLowerCase().contains("overlap") || overlap.stderr.contains("--output"), overlap.stderr);
        } finally {
            if (previousHome == null) System.clearProperty("att.home");
            else System.setProperty("att.home", previousHome);
        }
    }

    private static void writeFixture(Path home, Path pkg) throws Exception {
        Files.createDirectories(home.resolve("config"));
        Files.createDirectories(pkg.resolve("templates/SIMPLE"));
        Files.createDirectories(pkg.resolve("testcase"));
        writeUtf8(home.resolve("config/config.yaml"),
                "schemaVersion: att-config/v2.13\noutputDirectory: output\nenvironment: SIT\n"
                        + "templates: {root: templates}\ntestcase: {root: testcase}\n");
        writeUtf8(pkg.resolve("package.yaml"),
                "schemaVersion: att-package/v1\nmetadata:\n  name: CLI Migrate\n");
        writeUtf8(pkg.resolve("templates/SIMPLE/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: SIMPLE\ndescription: CLI fixture\n"
                        + "actions:\n  show:\n    type: log\n    message: \"ok\"\n");
        try (XSSFWorkbook workbook = new XSSFWorkbook(); OutputStream out = Files.newOutputStream(pkg.resolve("testcase/simple.xlsx"))) {
            Sheet sheet = workbook.createSheet("Cases");
            Row header = sheet.createRow(0);
            header.createCell(0).setCellValue("ID");
            header.createCell(1).setCellValue("Tags");
            header.createCell(2).setCellValue("Template");
            Row row = sheet.createRow(1);
            row.createCell(0).setCellValue("C1");
            row.createCell(1).setCellValue("cli");
            row.createCell(2).setCellValue("SIMPLE");
            workbook.write(out);
        }
        writeUtf8(pkg.resolve("testcase/simple.yaml"),
                "schemaVersion: att-sidecar/v2.2\nid: simple\nexcel:\n  sheet: Cases\n  headerRows: 1\n"
                        + "  caseId: ID\n  tags: Tags\n"
                        + "stages:\n  - key: main\n    template: Template\n    required: true\n");
    }

    private static String readUtf8(Path path) throws Exception {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    private static Path findRepositoryRoot(Path start) {
        for (Path current = start.toAbsolutePath().normalize(); current != null; current = current.getParent())
            if (Files.isRegularFile(current.resolve("att.sh"))) return current;
        throw new IllegalStateException("Unable to locate the ATT shell launcher from " + start);
    }

    private static void writeUtf8(Path path, String text) throws Exception {
        Files.write(path, text.getBytes(StandardCharsets.UTF_8));
    }

    private static Captured capture(Action action) throws Exception {
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        System.setOut(new PrintStream(stdout, true, "UTF-8"));
        System.setErr(new PrintStream(stderr, true, "UTF-8"));
        try {
            int code = action.run();
            return new Captured(code, stdout.toString("UTF-8"), stderr.toString("UTF-8"));
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
        }
    }

    @FunctionalInterface
    private interface Action { int run() throws Exception; }

    private static final class Captured {
        private final int exitCode;
        private final String stdout;
        private final String stderr;
        private Captured(int exitCode, String stdout, String stderr) {
            this.exitCode = exitCode;
            this.stdout = stdout;
            this.stderr = stderr;
        }
    }
}
