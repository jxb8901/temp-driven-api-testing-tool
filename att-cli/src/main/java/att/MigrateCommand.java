/* Author: Jeffrey + ChatGPT */
package att;

import att.config.FrameworkConfig;
import att.config.FrameworkConfigLoader;
import att.config.RuntimeConfigPath;
import att.migrate.MigrationResourceReport;
import att.migrate.MigrationResult;
import att.migrate.PackageMigrator;
import att.validation.JsonSupport;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;

/** Thin offline Package migrate CLI adapter. */
public final class MigrateCommand {
    private MigrateCommand() { }

    public static int run(String[] args) {
        Options options = null;
        try {
            options = Options.parse(args);
            if (options.help) {
                help();
                return 0;
            }
            Path packageRoot = PackageMigrator.resolvePackageRoot(options.packageId);
            Path configPath = RuntimeConfigPath.resolve(options.configPath, packageRoot);
            Path runtimeConfigRoot = RuntimeConfigPath.root(configPath);
            FrameworkConfig config = new FrameworkConfigLoader().load(configPath, runtimeConfigRoot, packageRoot, null);
            Path output = options.output == null ? null : resolveInvocationPath(options.output);
            if (!options.dryRun) PackageMigrator.rejectUnsafeOutput(packageRoot, output);
            MigrationResult result = new PackageMigrator(packageRoot, config, options.dryRun, output, configPath)
                    .migrate();
            print(result, options);
            return result.success() ? 0 : 1;
        } catch (IllegalArgumentException invalid) {
            return fail(options, "ATT-CLI-INVALID", invalid.getMessage(), 2);
        } catch (Exception failure) {
            String message = failure.getMessage();
            if (message == null || message.isEmpty()) message = failure.getClass().getSimpleName();
            return fail(options, "ATT-CLI-FAILED", message, 3);
        }
    }

    private static Path resolveInvocationPath(Path path) {
        if (path.isAbsolute()) return path.toAbsolutePath().normalize();
        String originalDirectory = System.getProperty("att.invocationDir");
        if (originalDirectory == null || originalDirectory.trim().isEmpty())
            originalDirectory = System.getProperty("user.dir", ".");
        return Paths.get(originalDirectory).toAbsolutePath().normalize().resolve(path).normalize();
    }

    private static void print(MigrationResult result, Options options) {
        if ("json".equals(options.format)) {
            System.out.println(JsonSupport.write(result.toMap()));
            return;
        }
        if (options.quiet && result.success()) {
            System.out.println(result.dryRun() ? "migrate dry-run OK" : "migrate OK");
            return;
        }
        System.out.println((result.dryRun() ? "Migrate dry-run" : "Migrate") + (result.success() ? " completed" : " finished with blockers"));
        System.out.println("Package: " + result.packageRoot());
        if (result.outputRoot() != null) System.out.println("Output: " + result.outputRoot());
        System.out.println("Counts: " + result.counts());
        if (!result.caseIdMappings().isEmpty()) {
            System.out.println("Case ID mappings:");
            for (Map.Entry<String, String> entry : result.caseIdMappings().entrySet())
                System.out.println("  " + entry.getKey() + " -> " + entry.getValue());
        }
        if (!options.quiet) {
            for (MigrationResourceReport report : result.resources()) {
                if (!options.verbose && report.status() == att.migrate.MigrationStatus.READY
                        && result.resources().stream().anyMatch(item ->
                        report.kind().equals(item.kind()) && report.sourcePath() != null
                                && report.sourcePath().equals(item.sourcePath())
                                && item.status() == att.migrate.MigrationStatus.CONVERTED))
                    continue;
                System.out.println("- [" + report.status() + "] " + report.kind()
                        + (report.sourcePath() == null ? "" : " " + report.sourcePath())
                        + (report.destinationPath() == null ? "" : " -> " + report.destinationPath())
                        + (report.reason() == null ? "" : ": " + report.reason()));
            }
        }
    }

    private static int fail(Options options, String code, String message, int exit) {
        String format = options == null ? "human" : options.format;
        if ("json".equals(format)) {
            Map<String, Object> payload = new LinkedHashMap<String, Object>();
            payload.put("command", "migrate");
            payload.put("success", Boolean.FALSE);
            payload.put("code", code);
            payload.put("message", message);
            System.err.println(JsonSupport.write(payload));
        } else {
            System.err.println(code + ": " + message);
        }
        return exit;
    }

    private static void help() {
        System.out.println("Usage: ./att.sh migrate --package <id> (--dry-run | --output <dir>) [options]");
        System.out.println();
        System.out.println("Convert eligible single-stage Legacy Excel Testcases and Templates into Native");
        System.out.println("Flow + att-testcase/v1 Definitions while preserving Excel data and sourceWorkbook reports.");
        System.out.println();
        System.out.println("Required:");
        System.out.println("  --package <id>          Logical Package ID under ATT_HOME/packages");
        System.out.println("  --dry-run               Inventory and plan only; never writes");
        System.out.println("  --output <dir>          Nonexistent destination Package root (required unless --dry-run)");
        System.out.println();
        System.out.println("Optional:");
        System.out.println("  --config <file>         Runtime config path");
        System.out.println("  --format human|json     Output format (default human)");
        System.out.println("  --quiet                 Concise summary");
        System.out.println("  --verbose               Include READY inventory rows after conversion");
        System.out.println("  --help                  Show this help");
    }

    private static final class Options {
        private String packageId;
        private boolean dryRun;
        private Path output;
        private Path configPath;
        private String format = "human";
        private boolean quiet;
        private boolean verbose;
        private boolean help;

        private static Options parse(String[] args) {
            Options options = new Options();
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                if ("--help".equals(arg) || "-h".equals(arg)) { options.help = true; continue; }
                if ("--package".equals(arg) || "-p".equals(arg)) {
                    if (options.packageId != null) throw new IllegalArgumentException("--package may be specified only once");
                    options.packageId = value(args, ++i, arg);
                    continue;
                }
                if ("--dry-run".equals(arg)) { options.dryRun = true; continue; }
                if ("--output".equals(arg)) {
                    if (options.output != null) throw new IllegalArgumentException("--output may be specified only once");
                    options.output = Paths.get(value(args, ++i, arg));
                    continue;
                }
                if ("--config".equals(arg)) {
                    if (options.configPath != null) throw new IllegalArgumentException("--config may be specified only once");
                    options.configPath = Paths.get(value(args, ++i, arg));
                    continue;
                }
                if ("--format".equals(arg)) {
                    options.format = value(args, ++i, arg);
                    continue;
                }
                if ("--quiet".equals(arg)) { options.quiet = true; continue; }
                if ("--verbose".equals(arg)) { options.verbose = true; continue; }
                throw new IllegalArgumentException("Unknown migrate option: " + arg);
            }
            if (options.help) return options;
            if (options.packageId == null || options.packageId.trim().isEmpty())
                throw new IllegalArgumentException("--package <id> is required");
            if (!"human".equals(options.format) && !"json".equals(options.format))
                throw new IllegalArgumentException("--format must be human or json");
            if (options.quiet && options.verbose)
                throw new IllegalArgumentException("--quiet and --verbose cannot be used together");
            if (options.dryRun && options.output != null)
                throw new IllegalArgumentException("--dry-run cannot be combined with --output");
            if (!options.dryRun && options.output == null)
                throw new IllegalArgumentException("--output <dir> is required unless --dry-run is set");
            return options;
        }

        private static String value(String[] args, int index, String option) {
            if (index >= args.length) throw new IllegalArgumentException(option + " requires a value");
            return args[index];
        }
    }
}
