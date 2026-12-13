package att.exec;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Builds an OS-enforced read-only boundary for a Worker using an accepted source snapshot. */
public final class SourceSnapshotIsolation {
    public static final String WORKER_PROPERTY = "att.worker.source-snapshot.isolated";
    public static final String MANAGED_WORKER_PROPERTY = "att.worker.managed-source.isolated";
    public static final String MANAGED_SOURCE_ROOT_PROPERTY = "att.worker.managed-source.root";
    public static final String MANAGED_SOURCE_MOUNT = "/att-managed-source";
    public static final String MANAGED_OUTPUT_MOUNT = "/att-output";
    private static final String PROPERTY_VALUE = "os-read-only-v1";
    private static final String[] MANAGED_ETC_ENTRIES = {"resolv.conf", "hosts", "host.conf",
            "nsswitch.conf", "passwd", "group", "localtime", "timezone", "os-release",
            "ld.so.cache", "services", "protocols", "krb5.conf", "alternatives", "ssl",
            "ca-certificates", "pki", "crypto-policies", "fonts"};

    private static final class ManagedSystemMount {
        final Path source;
        final Path destination;
        final String symlinkTarget;
        final boolean etcEntry;

        ManagedSystemMount(Path source, Path destination, String symlinkTarget, boolean etcEntry) {
            this.source=source;this.destination=destination;this.symlinkTarget=symlinkTarget;this.etcEntry=etcEntry;
        }
    }

    private SourceSnapshotIsolation() { }

    /** Wraps one cold Worker command so its descendants cannot write accepted source bytes. */
    public static List<String> wrap(List<String> workerCommand, Path snapshotDirectory,
                                    Path archive, Path outputDirectory) throws IOException {
        if (workerCommand == null || workerCommand.isEmpty()) throw new IllegalArgumentException("A Worker command is required");
        Path source = requiredDirectory(snapshotDirectory, "accepted source snapshot");
        Path acceptedPackage = requiredDirectory(source.resolve("package"), "accepted Package source");
        Path bundle = requiredFile(archive, "accepted source archive");
        Path output = requiredDirectory(outputDirectory, "Worker output directory");
        if (!acceptedPackage.startsWith(source))
            throw new IOException("The accepted Package source escapes its snapshot directory");
        if (overlaps(source, output) || overlaps(bundle, output) || overlaps(source, bundle))
            throw new IOException("Accepted source paths overlap each other or a writable Worker output path");

        List<String> command = new ArrayList<String>();
        String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
        List<String> effectiveWorkerCommand = new ArrayList<String>(workerCommand);
        if (os.contains("mac")) {
            Path sandbox = executable(Paths.get("/usr/bin/sandbox-exec"), "macOS Worker source sandbox");
            command.add(sandbox.toString());
            command.add("-p");
            command.add(macProfile(source, bundle));
            appendWorkerCommand(command, workerCommand);
        } else if (os.contains("linux")) {
            int javaIndex = effectiveWorkerCommand.indexOf(effectiveWorkerCommand.get(0));
            boolean tempConfigured = false;
            for (int index = javaIndex + 1; index < effectiveWorkerCommand.size(); index++) {
                if (effectiveWorkerCommand.get(index).startsWith("-Djava.io.tmpdir=")) {
                    effectiveWorkerCommand.set(index, "-Djava.io.tmpdir=/tmp");
                    tempConfigured = true;
                    break;
                }
            }
            if (!tempConfigured) effectiveWorkerCommand.add(javaIndex + 1, "-Djava.io.tmpdir=/tmp");
            Path bubblewrap = executableOnPath("bwrap", "Linux Worker source sandbox (bubblewrap)");
            command.add(bubblewrap.toString());
            command.add("--die-with-parent");
            command.add("--new-session");
            command.add("--unshare-user");
            command.add("--unshare-pid");
            command.add("--disable-userns");
            command.add("--cap-drop");
            command.add("ALL");
            command.add("--ro-bind");
            command.add("/");
            command.add("/");
            command.add("--dev");
            command.add("/dev");
            command.add("--proc");
            command.add("/proc");
            command.add("--tmpfs");
            command.add("/tmp");
            command.add("--bind");
            command.add(output.toString());
            command.add(output.toString());
            command.add("--ro-bind");
            command.add(source.toString());
            command.add(source.toString());
            command.add("--ro-bind");
            command.add(bundle.toString());
            command.add(bundle.toString());
            // Mount host inputs after the tmpfs overlay. Bubblewrap resolves each SRC as a host
            // path, so accepted snapshots under host /tmp are restored at their original paths,
            // while Worker temporary files still use the new tmpfs. Restore the executable and
            // only the classpath files needed by the Worker, read-only.
            appendWorkerExecutableMount(command, effectiveWorkerCommand, acceptedPackage);
            appendWorkerClasspathMounts(command, effectiveWorkerCommand, acceptedPackage);
            command.add("--chdir");
            command.add(acceptedPackage.toString());
            command.add("--");
            appendWorkerCommand(command, effectiveWorkerCommand);
        } else {
            throw new IOException("Accepted source execution requires an OS-enforced Worker sandbox; this platform is not supported");
        }
        // WorkerSourceSnapshot refuses an archive-backed request unless Server launched it through
        // this boundary. The operating-system sandbox, inherited by Tool descendants, is the
        // authority; this marker only catches accidental unwrapped launches.
        int separator = command.indexOf("--");
        int workerIndex = separator < 0 ? command.lastIndexOf(effectiveWorkerCommand.get(0)) : separator + 1;
        if (workerIndex < 0 || workerIndex >= command.size()
                || !effectiveWorkerCommand.get(0).equals(command.get(workerIndex)))
            throw new IOException("Unable to identify the Worker Java executable");
        command.add(workerIndex + 1, "-D" + WORKER_PROPERTY + "=" + PROPERTY_VALUE);
        return command;
    }

    /** Required host roots supplied by trusted Server configuration only. */
    public static final class ProtectedRoots {
        final Path data, config, home;
        final List<Path> packages;

        public ProtectedRoots(Path data, List<Path> packages, Path config, Path home) {
            this.data=data;
            this.packages=packages==null ? Collections.<Path>emptyList() : new ArrayList<Path>(packages);
            this.config=config;
            this.home=home;
        }

        List<Path> masks(Path source, Path output) throws IOException {
            if (packages.isEmpty()) throw new IOException("Missing registered Package roots");
            List<Path> all=new ArrayList<Path>(packages);
            Collections.addAll(all,data,config,home);
            List<Path> result=minimalProtectedRoots(all);
            Path storage=data.toRealPath();
            if (!source.startsWith(storage) || !output.startsWith(storage))
                throw new IOException("Managed source and output must be inside protected storage");
            return result;
        }
    }

    /**
     * Wraps one cold Worker command so it sees only the durably owned managed source tree
     * read-only at {@link #MANAGED_SOURCE_MOUNT} and its own output directory at
     * {@link #MANAGED_OUTPUT_MOUNT}. Linux only; every other platform fails closed until an
     * equivalent confidential boundary exists there. A protected root overlapping a managed
     * system mount (or its merged-usr alias) also fails closed, so the minimal system
     * runtime can never expose protected host paths. The caller must have verified durable
     * ownership of {@code managedSourceDirectory} before calling this: the sandbox enforces
     * confidentiality and read-only source, it does not authenticate which tree was mounted.
     */
    public static List<String> wrapManaged(List<String> workerCommand, Path managedSourceDirectory,
                                           Path outputDirectory, ProtectedRoots protectedRoots)
            throws IOException {
        return managedCommandPlan(workerCommand, managedSourceDirectory, outputDirectory,
                protectedRoots, System.getProperty("os.name", ""));
    }

    /** Resolves the configured Linux sandbox executable before returning a launch command. */
    static List<String> managedCommandPlan(List<String> workerCommand, Path managedSourceDirectory,
                                           Path outputDirectory, ProtectedRoots protectedRoots,
                                           String operatingSystem) throws IOException {
        String os = operatingSystem == null ? "" : operatingSystem.toLowerCase(Locale.ROOT);
        String bubblewrap = os.contains("linux")
                ? executableOnPath("bwrap", "Linux Worker source sandbox (bubblewrap)").toString() : null;
        return managedCommandPlan(workerCommand, managedSourceDirectory, outputDirectory,
                protectedRoots, operatingSystem, bubblewrap);
    }

    /** Package-private command-plan seam; the supplied sandbox executable is never executed here. */
    static List<String> managedCommandPlan(List<String> workerCommand, Path managedSourceDirectory,
                                           Path outputDirectory, ProtectedRoots protectedRoots,
                                           String operatingSystem, String bubblewrapExecutable) throws IOException {
        return managedCommandPlan(workerCommand,managedSourceDirectory,outputDirectory,protectedRoots,
                operatingSystem,bubblewrapExecutable,Paths.get("/"));
    }

    /** Test seam for filesystem layouts. Production always plans from the host root. */
    static List<String> managedCommandPlan(List<String> workerCommand, Path managedSourceDirectory,
                                           Path outputDirectory, ProtectedRoots protectedRoots,
                                           String operatingSystem, String bubblewrapExecutable,
                                           Path systemRoot) throws IOException {
        if (workerCommand == null || workerCommand.isEmpty())
            throw new IllegalArgumentException("A Worker command is required");
        Path source = requiredDirectory(managedSourceDirectory, "managed source");
        Path acceptedPackage = requiredDirectory(source.resolve("package"), "Package source");
        Path acceptedConfig = requiredDirectory(source.resolve("config"), "Config source");
        Path output = requiredDirectory(outputDirectory, "Worker output directory");
        if (!acceptedPackage.getParent().equals(source) || !acceptedConfig.getParent().equals(source))
            throw new IOException("Package and Config roots must be direct children of the managed source tree");
        if (overlaps(source, output))
            throw new IOException("Managed source paths overlap a writable Worker output path");

        String os = operatingSystem == null ? "" : operatingSystem.toLowerCase(Locale.ROOT);
        if (os.contains("mac"))
            throw new IOException("Direct managed-source isolation is unavailable on macOS until a confidential managed-store and per-Job output boundary is enforced");
        if (!os.contains("linux"))
            throw new IOException("Managed source command planning requires a supported OS sandbox and a verified Job ownership boundary");
        if (bubblewrapExecutable == null || bubblewrapExecutable.trim().isEmpty())
            throw new IOException("Linux Worker source sandbox (bubblewrap) is unavailable");

        if (protectedRoots == null) throw new IOException("Missing protected Worker roots");
        // Validates that source and output live inside protected storage and returns the minimal
        // protected roots. They are not masked with tmpfs overlays any more: the managed layout
        // below starts from an empty tmpfs root, so protected host paths are simply absent unless
        // an explicit runtime mount would expose them, which appendManagedRuntimeMounts rejects.
        List<Path> protectedPaths = protectedRoots.masks(source,output);
        List<ManagedSystemMount> systemMounts=managedSystemMounts(systemRoot);
        rejectProtectedSystemMountOverlaps(protectedPaths,systemMounts,systemRoot);
        Path mountedOutput = Paths.get(MANAGED_OUTPUT_MOUNT);
        Path mountedSource = Paths.get(MANAGED_SOURCE_MOUNT);
        if (overlaps(mountedSource, mountedOutput))
            throw new IOException("Managed source and Worker output mounts overlap");

        List<String> effectiveWorkerCommand = new ArrayList<String>(workerCommand);
        boolean tempConfigured = false;
        for (int index = 1; index < effectiveWorkerCommand.size(); index++) {
            if (effectiveWorkerCommand.get(index).startsWith("-Djava.io.tmpdir=")) {
                effectiveWorkerCommand.set(index, "-Djava.io.tmpdir=/tmp");
                tempConfigured = true;
                break;
            }
        }
        if (!tempConfigured) effectiveWorkerCommand.add(1, "-Djava.io.tmpdir=/tmp");

        List<String> command = new ArrayList<String>();
        command.add(bubblewrapExecutable);
        command.add("--die-with-parent");
        command.add("--new-session");
        command.add("--unshare-user");
        command.add("--unshare-pid");
        command.add("--disable-userns");
        command.add("--cap-drop");
        command.add("ALL");
        command.add("--clearenv");
        command.add("--unshare-ipc");
        command.add("--unshare-uts");
        // Isolated filesystem layout. Bubblewrap applies filesystem operations in order, and
        // mount destinations such as /att-managed-source do not exist on the host, so they
        // cannot be created after a read-only bind of the host root. Start instead from an
        // empty tmpfs root (mode 0555, so the Worker cannot write to / itself; bubblewrap's
        // privileged setup can still create the mount destinations inside it) and bind only
        // the explicit runtime paths the Worker needs. The host root, protected roots, live
        // sources and sibling Job outputs are therefore absent, not merely masked.
        command.add("--perms"); command.add("0555");
        command.add("--tmpfs"); command.add("/");
        appendManagedSystemMounts(command,systemMounts);
        command.add("--dev"); command.add("/dev");
        command.add("--chmod"); command.add("0555"); command.add("/dev");
        command.add("--proc"); command.add("/proc");
        command.add("--perms"); command.add("1777");
        command.add("--tmpfs"); command.add("/tmp");
        appendManagedRuntimeMounts(command, effectiveWorkerCommand, source, output, protectedPaths);
        command.add("--dir"); command.add(MANAGED_SOURCE_MOUNT);
        command.add("--ro-bind"); command.add(source.toString()); command.add(MANAGED_SOURCE_MOUNT);
        command.add("--dir"); command.add(MANAGED_OUTPUT_MOUNT);
        command.add("--bind"); command.add(output.toString()); command.add(MANAGED_OUTPUT_MOUNT);
        command.add("--chdir"); command.add(MANAGED_SOURCE_MOUNT + "/package");
        command.add("--");
        int workerIndex = command.size();
        appendWorkerCommand(command, effectiveWorkerCommand);
        command.add(workerIndex + 1, "-D" + WORKER_PROPERTY + "=" + PROPERTY_VALUE);
        command.add(workerIndex + 2, "-D" + MANAGED_WORKER_PROPERTY + "=" + PROPERTY_VALUE);
        command.add(workerIndex + 3, "-D" + MANAGED_SOURCE_ROOT_PROPERTY + "=" + MANAGED_SOURCE_MOUNT);
        return command;
    }

    /**
     * Binds the minimal host system runtime into the empty managed root: /usr plus the
     * merged-usr symlinks (or real directories on non-merged layouts) and a selected set of
     * /etc entries the JVM and its descendants need for DNS, TLS trust, time zone, fonts and
     * user/group lookup. Everything else on the host, including the rest of /etc, stays absent.
     */
    private static List<ManagedSystemMount> managedSystemMounts(Path systemRoot) throws IOException {
        if(systemRoot==null||!Files.isDirectory(systemRoot))throw new IOException("Managed system root is unavailable");
        Path root=systemRoot.toRealPath();
        List<ManagedSystemMount> mounts=new ArrayList<ManagedSystemMount>();
        Path usr=systemRootPath(root,"/usr");
        if(Files.isDirectory(usr))mounts.add(new ManagedSystemMount(usr.toRealPath(),Paths.get("/usr"),null,false));
        for(String name:new String[]{"bin","sbin","lib","lib64","lib32","libx32"}) {
            Path entry=systemRootPath(root,"/"+name);
            if(Files.isSymbolicLink(entry)) {
                // Recreate merged-usr aliases in the empty root, then check their resolved host path.
                mounts.add(new ManagedSystemMount(null,Paths.get("/"+name),
                        Files.readSymbolicLink(entry).toString(),false));
            } else if(Files.isDirectory(entry)) {
                mounts.add(new ManagedSystemMount(entry.toRealPath(),Paths.get("/"+name),null,false));
            }
        }
        for(String name:MANAGED_ETC_ENTRIES) {
            Path entry=systemRootPath(root,"/etc/"+name);
            if(Files.exists(entry))mounts.add(new ManagedSystemMount(entry.toRealPath(),
                    Paths.get("/etc",name),null,true));
        }
        return mounts;
    }

    private static Path systemRootPath(Path root,String absolutePath) {
        return root.resolve(absolutePath.substring(1)).normalize();
    }

    private static void rejectProtectedSystemMountOverlaps(List<Path> protectedPaths,
            List<ManagedSystemMount> mounts,Path systemRoot) throws IOException {
        Path root=systemRoot.toRealPath();
        for(ManagedSystemMount mount:mounts) {
            List<Path> visiblePaths=new ArrayList<Path>();
            if(mount.source!=null)visiblePaths.add(mount.source);
            Path destination=systemRootPath(root,mount.destination.toString());
            visiblePaths.add(destination);
            if(Files.exists(destination))visiblePaths.add(destination.toRealPath());
            for(Path visible:visiblePaths)for(Path protectedPath:protectedPaths)
                if(overlaps(visible,protectedPath))
                    throw new IOException("A protected Worker root overlaps a managed system mount");
        }
    }

    private static void appendManagedSystemMounts(List<String> command,List<ManagedSystemMount> mounts) {
        for(ManagedSystemMount mount:mounts)if(!mount.etcEntry)appendSystemMount(command,mount);
        command.add("--perms"); command.add("0555");
        command.add("--dir"); command.add("/etc");
        for(ManagedSystemMount mount:mounts)if(mount.etcEntry)appendSystemMount(command,mount);
    }

    private static void appendSystemMount(List<String> command,ManagedSystemMount mount) {
        if(mount.symlinkTarget!=null) {
            command.add("--symlink");command.add(mount.symlinkTarget);command.add(mount.destination.toString());
        } else {
            command.add("--ro-bind");command.add(mount.source.toString());command.add(mount.destination.toString());
        }
    }

    /**
     * Binds exactly the Worker runtime the command names, read-only at its host paths: the
     * Java home containing the executable (the JVM locates its libraries relative to the
     * executable, so binding the binary alone is not enough) and each existing classpath
     * entry, expanding wildcards to individual JARs so sibling files stay hidden. Paths
     * already covered by the system mounts need no bind. A runtime mount that would expose
     * a protected root, the managed source or the output fails closed instead.
     */
    private static void appendManagedRuntimeMounts(List<String> command, List<String> workerCommand,
                                                   Path source, Path output,
                                                   List<Path> protectedPaths) throws IOException {
        Map<Path, Path> mounts = new LinkedHashMap<Path, Path>();
        Map<Path, Path> aliases = new LinkedHashMap<Path, Path>();

        Path executable = Paths.get(workerCommand.get(0));
        if (executable.isAbsolute() && Files.exists(executable)) {
            Path realExecutable = executable.toRealPath();
            Path runtimeRoot = realExecutable;
            Path bin = realExecutable.getParent();
            if (bin != null && "bin".equals(String.valueOf(bin.getFileName()))
                    && bin.getParent() != null
                    && Files.isDirectory(bin.getParent().resolve("lib"))) {
                runtimeRoot = bin.getParent();
            }
            addManagedRuntimeMount(mounts, runtimeRoot, runtimeRoot, source, output, protectedPaths);
            Path given = executable.toAbsolutePath().normalize();
            if (!given.equals(realExecutable) && !coveredBySystemMounts(given))
                aliases.put(given, realExecutable);
        }

        String classpath = workerClasspathArgument(workerCommand);
        if (classpath != null) {
            for (String entry : classpath.split(Pattern.quote(java.io.File.pathSeparator), -1)) {
                if (entry.isEmpty()) continue;
                Path classpathPath = Paths.get(entry);
                if (!classpathPath.isAbsolute())
                    throw new IOException("Managed Worker classpath entries must be absolute; "
                            + "relative entries cannot be bound into the isolated filesystem");
                classpathPath = classpathPath.toAbsolutePath().normalize();
                if ("*".equals(String.valueOf(classpathPath.getFileName()))) {
                    Path directory = classpathPath.getParent();
                    if (directory == null || !Files.isDirectory(directory)) continue;
                    try (java.util.stream.Stream<Path> children = Files.list(directory)) {
                        Path[] jars = children.filter(Files::isRegularFile)
                                .filter(path -> path.getFileName().toString()
                                        .toLowerCase(Locale.ROOT).endsWith(".jar"))
                                .sorted().toArray(Path[]::new);
                        for (Path jar : jars)
                            addManagedRuntimeMount(mounts, jar, jar.toRealPath(),
                                    source, output, protectedPaths);
                    }
                } else if (Files.exists(classpathPath)) {
                    addManagedRuntimeMount(mounts, classpathPath, classpathPath.toRealPath(),
                            source, output, protectedPaths);
                }
                // Missing classpath entries are ignored by Java and need no mount.
            }
        }

        List<Path> destinations = new ArrayList<Path>(mounts.keySet());
        destinations.sort(java.util.Comparator.comparingInt(Path::getNameCount));
        List<Path> mounted = new ArrayList<Path>();
        List<Path> createdParents = new ArrayList<Path>();
        for (Path destination : destinations) {
            boolean covered = false;
            for (Path prior : mounted) if (destination.startsWith(prior)) { covered = true; break; }
            if (covered) continue;
            command.add("--ro-bind");
            command.add(mounts.get(destination).toString());
            command.add(destination.toString());
            mounted.add(destination);
            for (Path parent = destination.getParent(); parent != null
                    && parent.getParent() != null; parent = parent.getParent()) {
                if (!createdParents.contains(parent)) createdParents.add(parent);
            }
        }
        for (Map.Entry<Path, Path> alias : aliases.entrySet()) {
            boolean covered = false;
            for (Path prior : mounted) if (alias.getKey().startsWith(prior)) { covered = true; break; }
            if (covered) continue;
            command.add("--symlink");
            command.add(alias.getValue().toString());
            command.add(alias.getKey().toString());
            for (Path parent = alias.getKey().getParent(); parent != null
                    && parent.getParent() != null; parent = parent.getParent()) {
                if (!createdParents.contains(parent)) createdParents.add(parent);
            }
        }
        // Parent directories bubblewrap created in the tmpfs root are mode 0755 and owned by
        // the Worker's in-namespace root, so tighten them. Never chmod a mount destination
        // or anything under one: that would change permissions on the host filesystem.
        for (Path parent : createdParents) {
            if (parent.equals(Paths.get("/tmp")) || coveredBySystemMounts(parent)) continue;
            boolean underMount = false;
            for (Path prior : mounted) if (parent.startsWith(prior)) { underMount = true; break; }
            if (underMount) continue;
            command.add("--chmod"); command.add("0555"); command.add(parent.toString());
        }
    }

    private static void addManagedRuntimeMount(Map<Path, Path> mounts, Path destination, Path sourcePath,
                                               Path source, Path output,
                                               List<Path> protectedPaths) throws IOException {
        if (coveredBySystemMounts(destination)) return;
        if (destination.startsWith(Paths.get(MANAGED_SOURCE_MOUNT))
                || destination.startsWith(Paths.get(MANAGED_OUTPUT_MOUNT))
                || overlaps(sourcePath, source) || overlaps(sourcePath, output))
            throw new IOException("Managed Worker runtime path overlaps the managed source or output");
        for (Path protectedPath : protectedPaths) {
            // Binding an exact runtime file or directory that happens to live inside a
            // protected root is the intended dependency delivery and hides its siblings;
            // binding a protected root itself, or an ancestor of one, would expose the tree.
            if (protectedPath.startsWith(sourcePath))
                throw new IOException("Managed Worker runtime path would expose a protected root");
        }
        Path previous = mounts.put(destination, sourcePath);
        if (previous != null && !previous.equals(sourcePath))
            throw new IOException("Worker runtime paths resolve to conflicting paths in the source sandbox");
    }

    /** True for host paths the managed system mounts already provide inside the sandbox. */
    private static boolean coveredBySystemMounts(Path path) {
        if (path.startsWith(Paths.get("/usr")) || path.startsWith(Paths.get("/bin"))
                || path.startsWith(Paths.get("/sbin")) || path.startsWith(Paths.get("/lib"))
                || path.startsWith(Paths.get("/lib64")) || path.startsWith(Paths.get("/lib32"))
                || path.startsWith(Paths.get("/libx32")) || path.startsWith(Paths.get("/dev"))
                || path.startsWith(Paths.get("/proc")))
            return true;
        for (String name : MANAGED_ETC_ENTRIES)
            if (path.startsWith(Paths.get("/etc", name))) return true;
        return false;
    }

    private static List<Path> minimalProtectedRoots(List<Path> requested) throws IOException {
        List<Path> canonical = new ArrayList<Path>();
        if (requested != null) for (Path root : requested) {
            if (root == null || Files.isSymbolicLink(root))
                throw new IOException("A protected Worker source root is unavailable");
            Path real = root.toAbsolutePath().normalize().toRealPath();
            if (!Files.isDirectory(real, LinkOption.NOFOLLOW_LINKS) || real.getParent() == null)
                throw new IOException("A protected Worker source root is unavailable");
            if (!canonical.contains(real)) canonical.add(real);
        }
        canonical.sort(java.util.Comparator.comparingInt(Path::getNameCount));
        List<Path> minimal = new ArrayList<Path>();
        for (Path root : canonical) {
            boolean covered = false;
            for (Path prior : minimal) if (root.startsWith(prior)) { covered = true; break; }
            if (!covered) minimal.add(root);
        }
        return minimal;
    }

    public static boolean workerBoundaryDeclared() {
        return PROPERTY_VALUE.equals(System.getProperty(WORKER_PROPERTY));
    }

    /** True only when a direct managed tree and per-Job output were mounted by the Server. */
    public static boolean managedWorkerBoundaryDeclared() {
        return PROPERTY_VALUE.equals(System.getProperty(MANAGED_WORKER_PROPERTY));
    }

    /** Executes a bounded sandbox probe before the Server accepts a source-pinned Job. */
    public static void verifyAvailable(Path javaExecutable, Path snapshotDirectory,
                                       Path archive, Path outputDirectory) throws IOException {
        if (javaExecutable == null) throw new IOException("The Worker Java executable is unavailable");
        Path output = requiredDirectory(outputDirectory, "Worker output directory");
        Path log = output.resolve(".source-isolation-probe-" + UUID.randomUUID() + ".log");
        Process process = null;
        try {
            List<String> probe = new ArrayList<String>();
            probe.add(javaExecutable.toAbsolutePath().normalize().toString());
            probe.add("-version");
            List<String> command = wrap(probe, snapshotDirectory, archive, output);
            ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile());
            if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux")) {
                builder.environment().put("TMPDIR", "/tmp");
                builder.environment().put("TMP", "/tmp");
                builder.environment().put("TEMP", "/tmp");
            }
            process = builder.start();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("The OS-enforced Worker sandbox probe timed out");
            }
            if (process.exitValue() != 0)
                throw new IOException("The OS-enforced Worker sandbox probe failed");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("The OS-enforced Worker sandbox probe was interrupted", interrupted);
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            Files.deleteIfExists(log);
        }
    }

    private static void appendWorkerCommand(List<String> command, List<String> workerCommand) {
        command.addAll(workerCommand);
    }

    static void appendWorkerClasspathMounts(List<String> command, List<String> workerCommand,
                                            Path workingDirectory) throws IOException {
        String classpath = workerClasspathArgument(workerCommand);
        if (classpath == null || classpath.isEmpty()) return;
        Path temporaryRoot = Paths.get("/tmp").toAbsolutePath().normalize();
        Map<Path, Path> mounts = new LinkedHashMap<Path, Path>();
        for (String entry : classpath.split(Pattern.quote(java.io.File.pathSeparator), -1)) {
            if (entry.isEmpty()) continue;
            Path classpathPath = Paths.get(entry);
            if (!classpathPath.isAbsolute()) classpathPath = workingDirectory.resolve(classpathPath);
            classpathPath = classpathPath.toAbsolutePath().normalize();
            if (!classpathPath.startsWith(temporaryRoot)) continue;
            if ("*".equals(classpathPath.getFileName() == null ? "" : classpathPath.getFileName().toString())) {
                Path directory = classpathPath.getParent();
                if (directory == null || !Files.isDirectory(directory)) continue;
                try (java.util.stream.Stream<Path> children = Files.list(directory)) {
                    Path[] jars = children.filter(Files::isRegularFile)
                            .filter(path -> path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                            .sorted().toArray(Path[]::new);
                    for (Path jar : jars) addClasspathMount(mounts, jar);
                }
            } else {
                addClasspathMount(mounts, classpathPath);
            }
        }
        for (Map.Entry<Path, Path> mount : mounts.entrySet()) {
            command.add("--ro-bind");
            command.add(mount.getValue().toString());
            command.add(mount.getKey().toString());
        }
    }

    static void appendWorkerExecutableMount(List<String> command, List<String> workerCommand,
                                            Path workingDirectory) throws IOException {
        if (workerCommand == null || workerCommand.isEmpty()) return;
        Path temporaryRoot = Paths.get("/tmp").toAbsolutePath().normalize();
        Path executable = Paths.get(workerCommand.get(0));
        if (!executable.isAbsolute()) executable = workingDirectory.resolve(executable);
        executable = executable.toAbsolutePath().normalize();
        if (!executable.startsWith(temporaryRoot)) return;
        Map<Path, Path> mount = new LinkedHashMap<Path, Path>();
        addClasspathMount(mount, executable);
        for (Map.Entry<Path, Path> entry : mount.entrySet()) {
            command.add("--ro-bind");
            command.add(entry.getValue().toString());
            command.add(entry.getKey().toString());
        }
    }

    private static String workerClasspathArgument(List<String> workerCommand) {
        for (int index = 1; index < workerCommand.size(); index++) {
            String argument = workerCommand.get(index);
            if ("-cp".equals(argument) || "-classpath".equals(argument) || "--class-path".equals(argument))
                return index + 1 < workerCommand.size() ? workerCommand.get(index + 1) : null;
            if (argument.startsWith("--class-path=")) return argument.substring("--class-path=".length());
            if ("--".equals(argument) || !argument.startsWith("-")) return null;
        }
        return null;
    }

    private static void addClasspathMount(Map<Path, Path> mounts, Path destination) throws IOException {
        if (!Files.exists(destination)) return; // Java ignores missing classpath entries.
        Path source = destination.toRealPath();
        Path previous = mounts.put(destination, source);
        if (previous != null && !previous.equals(source))
            throw new IOException("Worker classpath entries resolve to conflicting paths in the source sandbox");
    }

    private static String macProfile(Path source, Path archive) throws IOException {
        return "(version 1) (allow default) (deny file-write* (subpath \"" + profilePath(source)
                + "\")) (deny file-write* (subpath \"" + profilePath(archive) + "\"))";
    }

    private static String profilePath(Path path) throws IOException {
        String value = path.toString();
        if (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0 || value.indexOf('\0') >= 0)
            throw new IOException("Accepted source path cannot be represented in the OS sandbox policy");
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static boolean overlaps(Path left, Path right) {
        return left.startsWith(right) || right.startsWith(left);
    }

    private static Path requiredDirectory(Path path, String label) throws IOException {
        if (path == null || Files.isSymbolicLink(path)) throw new IOException("The " + label + " is unavailable");
        Path real = path.toRealPath();
        if (!Files.isDirectory(real, LinkOption.NOFOLLOW_LINKS)) throw new IOException("The " + label + " is unavailable");
        return real;
    }

    private static Path requiredFile(Path path, String label) throws IOException {
        if (path == null || Files.isSymbolicLink(path)) throw new IOException("The " + label + " is unavailable");
        Path real = path.toRealPath();
        if (!Files.isRegularFile(real, LinkOption.NOFOLLOW_LINKS)) throw new IOException("The " + label + " is unavailable");
        return real;
    }

    private static Path executable(Path path, String label) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || !Files.isExecutable(path))
            throw new IOException("The " + label + " is unavailable");
        return path;
    }

    private static Path executableOnPath(String name, String label) throws IOException {
        String path = System.getenv("PATH");
        if (path != null) {
            for (String entry : path.split(java.io.File.pathSeparator)) {
                if (entry.isEmpty()) continue;
                Path candidate = Paths.get(entry).resolve(name);
                if (Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS) && Files.isExecutable(candidate))
                    return candidate.toAbsolutePath().normalize();
            }
        }
        throw new IOException("The " + label + " is unavailable; configure the host before accepting source-pinned Jobs");
    }
}
