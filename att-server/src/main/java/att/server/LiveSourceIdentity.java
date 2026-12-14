package att.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import att.server.api.source.SourceManagementContracts.RevisionIdentity;

import java.io.IOException;
import att.exec.ManagedSourceDigest;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.DosFileAttributeView;
import java.nio.file.attribute.DosFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.SimpleFileVisitor;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Phase 2B's selected logical-source digest and non-dispatchable validation identity.
 * This is an in-memory handoff contract only; it does not create a revision, Job, or archive.
 */
final class LiveSourceIdentity {
    static final String VERSION = "att-live-execution-identity/v1";
    static final int MAX_FILES = ManagedSourceDigest.MAX_FILES;
    private static final int MAX_DEFINITION_BYTES = 256 * 1024;
    static final long MAX_FILE_BYTES = ManagedSourceDigest.MAX_FILE_BYTES;
    static final long MAX_TOTAL_BYTES = ManagedSourceDigest.MAX_TOTAL_BYTES;

    private LiveSourceIdentity() { }

    /**
     * Hash exactly the selected Package and Config paths from validation's source closure.
     * Paths are logical and slash-separated; absolute roots are used only to resolve trusted
     * live/captured trees and are never included in the digest.
     */
    static String sourceDigest(ResolvedLiveSourceContext context, Collection<String> packageLogicalPaths,
                              Collection<String> configLogicalPaths) throws IOException {
        Objects.requireNonNull(context, "context");
        return sourceDigest(context.packageId(), context.packageRoot(), context.globalConfigRoot(),
                context.globalConfigPath(), packageLogicalPaths, configLogicalPaths);
    }

    static String sourceDigest(String packageId, Path packageRoot, Path globalConfigRoot,
                               Path globalConfigPath, Collection<String> packageLogicalPaths,
                               Collection<String> configLogicalPaths) throws IOException {
        if ((packageId == null) != (packageRoot == null))
            throw new IOException("Package identity and root must be present together");
        if (packageId != null && (packageId.isBlank() || packageId.chars().anyMatch(Character::isISOControl)))
            throw new IOException("Trusted Package identity is invalid");
        Path pkg = packageRoot == null ? null : canonicalDirectory(packageRoot, "Registered Package root");
        Path configRoot = canonicalDirectory(globalConfigRoot, "Configured Global Config root");
        Path configPath = canonicalFile(globalConfigPath, "Configured Global Config file");
        if (!configPath.startsWith(configRoot) || configPath.equals(configRoot))
            throw new IOException("Configured Global Config path is outside its trusted root");
        String logicalConfigPath = logical(configRoot.relativize(configPath));
        List<String> packagePaths = validateLogicalPaths(packageLogicalPaths, packageId == null);
        List<String> configPaths = validateLogicalPaths(configLogicalPaths, false);
        if (packageId == null && !packagePaths.isEmpty())
            throw new IOException("Shared Config identity cannot include Package paths");
        if (!configPaths.contains(logicalConfigPath))
            throw new IOException("The configured Global Config file is missing from the selected source closure");

        MessageDigest digest = sha256();
        ManagedSourceDigest.header(digest,packageId,logicalConfigPath);
        long[] totalBytes = {0};
        int[] fileCount = {0};
        if (pkg != null) updateEntries(digest, "package", pkg, packagePaths, totalBytes, fileCount);
        updateEntries(digest, "config", configRoot, configPaths, totalBytes, fileCount);
        return HexFormat.of().formatHex(digest.digest());
    }

    /**
     * Binds a normalized execution definition to two matching source observations. The caller
     * hashes the same selected paths before and after canonical validation; this method compares
     * those observations, then performs one final read to ensure no selected file changed between
     * the caller's last observation and the identity bind.
     */
    static ValidatedExecutionIdentity bind(ResolvedLiveSourceContext context, String principal,
                                           JsonNode normalizedDefinition, Instant expiresAt,
                                           Collection<String> packageLogicalPaths,
                                           Collection<String> configLogicalPaths,
                                           String beforeDigest, String afterDigest) throws IOException {
        Objects.requireNonNull(context, "context");
        if (context.packageId() == null || context.packageRoot() == null)
            throw new IOException("Execution approval requires a trusted Package registration");
        if (principal == null || principal.isBlank() || principal.chars().anyMatch(Character::isISOControl))
            throw new IOException("A server-resolved execution owner is required");
        if (expiresAt == null) throw new IOException("Execution approval expiry is required");
        requireDigest(beforeDigest, "Initial source digest");
        requireDigest(afterDigest, "Verified source digest");
        if (!MessageDigest.isEqual(HexFormat.of().parseHex(beforeDigest), HexFormat.of().parseHex(afterDigest)))
            throw new StaleLiveSourceException("Live source changed during validation");

        List<String> packagePaths = validateLogicalPaths(packageLogicalPaths, false);
        List<String> configPaths = validateLogicalPaths(configLogicalPaths, false);
        String configPath = logicalConfigPath(context.globalConfigRoot(), context.globalConfigPath());
        if (!configPaths.contains(configPath))
            throw new IOException("The configured Global Config file is missing from the selected source closure");
        String confirmedDigest = sourceDigest(context, packagePaths, configPaths);
        if (!MessageDigest.isEqual(HexFormat.of().parseHex(afterDigest), HexFormat.of().parseHex(confirmedDigest)))
            throw new StaleLiveSourceException("Live source no longer matches the verified observation");
        String definitionDigest = definitionDigest(normalizedDefinition);
        String environment = normalizeEnvironment(context.environment());

        ObjectNode identity = ServerRuntime.JSON.createObjectNode();
        identity.put("schemaVersion", VERSION);
        identity.put("sourceDigest", afterDigest);
        identity.put("packageId", context.packageId());
        identity.put("packageRegistryRevision", context.packageRegistryRevision());
        identity.put("packageRegistryGeneration", context.packageRegistryGeneration());
        identity.put("globalConfigPath", configPath);
        identity.put("environment", environment);
        identity.put("serverVersion", context.serverVersion());
        nullable(identity, "serverCommit", context.serverCommit());
        nullable(identity, "workerSchemaRegistryDigest", context.workerSchemaRegistryDigest());
        identity.set("packageLogicalPaths", ServerRuntime.JSON.valueToTree(packagePaths));
        identity.set("configLogicalPaths", ServerRuntime.JSON.valueToTree(configPaths));
        identity.put("definitionDigest", definitionDigest);
        identity.put("principal", principal);
        identity.put("expiresAt", expiresAt.toString());
        String fingerprint = executionFingerprint(new ValidatedExecutionIdentity(afterDigest, "0".repeat(64),
                definitionDigest, context.packageId(), context.packageRegistryRevision(),
                context.packageRegistryGeneration(), configPath, environment, context.serverVersion(),
                context.serverCommit(), context.workerSchemaRegistryDigest(), packagePaths, configPaths,
                principal, expiresAt));
        return new ValidatedExecutionIdentity(afterDigest, fingerprint, definitionDigest, context.packageId(),
                context.packageRegistryRevision(), context.packageRegistryGeneration(), configPath,
                environment, context.serverVersion(), context.serverCommit(), context.workerSchemaRegistryDigest(),
                packagePaths, configPaths, principal, expiresAt);
    }

    /**
     * Low-level selected-file verifier for a Phase 3 captured tree. It verifies expiry, exact
     * namespace, selected bytes, and file mode metadata only. Phase 3 must separately reauthorize
     * the principal and recheck current registry, runtime/schema, Environment, definition, and
     * closure identity before any admission; this method does not authorize or dispatch work.
     */
    static void verifyCaptured(ValidatedExecutionIdentity approval, Path capturedPackageRoot,
                              Path capturedGlobalConfigRoot, Instant now) throws IOException {
        Objects.requireNonNull(approval, "approval");
        requireNotExpired(approval, now);
        verifyCapturedIntegrity(approval, capturedPackageRoot, capturedGlobalConfigRoot);
    }

    /**
     * Verifies captured bytes and modes after the managed-source store has proved durable
     * ownership is proven. The proof is minted only while the store lock is held, after an exact
     * PENDING_DB recovery or OWNED manifest and durable H2 BOUND readback match the Job, handle,
     * source, admission intent, execution fingerprint, and definition digest. This is not an
     * admission or dispatch API.
     */
    static void verifyOwnedCaptured(ValidatedExecutionIdentity approval, Path capturedPackageRoot,
                                    Path capturedGlobalConfigRoot,
                                    ManagedSourcePromotionStore.VerifiedOwnedCapture proof)
            throws IOException {
        Objects.requireNonNull(approval, "approval");
        if (proof == null || !proof.matches(approval))
            throw new StaleLiveSourceException("Managed source ownership proof does not match the approval");
        verifyCapturedIntegrity(approval, capturedPackageRoot, capturedGlobalConfigRoot);
    }

    private static void verifyCapturedIntegrity(ValidatedExecutionIdentity approval,
                                                Path capturedPackageRoot,
                                                Path capturedGlobalConfigRoot) throws IOException {
        List<String> packagePaths = validateLogicalPaths(approval.packageLogicalPaths(), false);
        List<String> configPaths = validateLogicalPaths(approval.configLogicalPaths(), false);
        Path packageRoot = canonicalDirectory(capturedPackageRoot, "Captured Package root");
        Path configRoot = canonicalDirectory(capturedGlobalConfigRoot, "Captured Global Config root");
        Path configPath = configRoot.resolve(approval.globalConfigPath()).normalize();
        if (!configPath.startsWith(configRoot))
            throw new StaleLiveSourceException("Captured Global Config path is invalid");
        verifyExactCaptureNamespace(packageRoot, packagePaths, "Package");
        verifyExactCaptureNamespace(configRoot, configPaths, "Global Config");
        String captured = sourceDigest(approval.packageId(), packageRoot, configRoot, configPath,
                packagePaths, configPaths);
        verifyExactCaptureNamespace(packageRoot, packagePaths, "Package");
        verifyExactCaptureNamespace(configRoot, configPaths, "Global Config");
        if (!MessageDigest.isEqual(HexFormat.of().parseHex(approval.sourceDigest()), HexFormat.of().parseHex(captured)))
            throw new StaleLiveSourceException("Captured source does not match the validated approval");
    }

    static void verifyContextBinding(ValidatedExecutionIdentity approval,
                                     ResolvedLiveSourceContext context) throws IOException {
        Objects.requireNonNull(approval, "approval");
        Objects.requireNonNull(context, "source context");
        String configPath = logicalConfigPath(context.globalConfigRoot(), context.globalConfigPath());
        if (context.packageId() == null || context.packageRoot() == null
                || !approval.packageId().equals(context.packageId())
                || !approval.packageRegistryRevision().equals(context.packageRegistryRevision())
                || approval.packageRegistryGeneration() != context.packageRegistryGeneration()
                || !approval.globalConfigPath().equals(configPath)
                || !approval.environment().equals(normalizeEnvironment(context.environment()))
                || !approval.serverVersion().equals(context.serverVersion())
                || !Objects.equals(approval.serverCommit(), context.serverCommit())
                || !Objects.equals(approval.workerSchemaRegistryDigest(), context.workerSchemaRegistryDigest()))
            throw new StaleLiveSourceException("Source context does not match the validated approval");
    }

    static void requireNotExpired(ValidatedExecutionIdentity approval, Instant now) throws IOException {
        if (approval == null || now == null || !approval.expiresAt().isAfter(now))
            throw new StaleLiveSourceException("Execution approval has expired");
    }

    /**
     * Verifies an already materialized store snapshot against a Phase 2B validated execution
     * identity. The snapshot must have been obtained from the managed-source store; this
     * adapter neither looks up an owner nor materializes, restores, or changes ownership. It
     * binds the stored Package/Config namespace to the approval before using the same byte,
     * mode, and expiry verifier as direct captured roots. Admission must still reauthorize the
     * principal and recheck current registry generation, runtime/schema, Environment, and
     * execution definition; this method is not an admission or dispatch decision.
     */
    static void verifyCaptured(ValidatedExecutionIdentity approval,
                              JobSourceClosureStore.SourceSnapshot captured, Instant now) throws IOException {
        verifySnapshotNamespace(approval,captured);
        verifyCaptured(approval, captured.packageRoot, captured.configRoot, now);
    }

    /** The retained ZIP preserves executable flags but not all POSIX permissions.
     * Only a separately verified managed capture can establish the full approval digest. */
    static void verifyLegacyProjection(ValidatedExecutionIdentity approval,
            JobSourceClosureStore.StagedSourceTrees staged, JobSourceClosureStore.SourceSnapshot snapshot)
            throws IOException {
        verifySnapshotNamespace(approval,snapshot);
        verifyProjectedFiles(staged.packageRoot,snapshot.packageRoot,approval.packageLogicalPaths());
        verifyProjectedFiles(staged.configRoot,snapshot.configRoot,approval.configLogicalPaths());
    }

    private static void verifyProjectedFiles(Path staged,Path projected,List<String> paths) throws IOException {
        verifyExactCaptureNamespace(projected,paths,"Legacy snapshot");
        for(String path:paths) {
            Path source=resolveSelectedFile(staged,path);
            Path target=resolveSelectedFile(projected,path);
            if(Files.isExecutable(source)!=Files.isExecutable(target)||Files.mismatch(source,target)!=-1)
                throw new StaleLiveSourceException("Legacy snapshot differs from approved Case input");
        }
    }

    private static void verifySnapshotNamespace(ValidatedExecutionIdentity approval,
            JobSourceClosureStore.SourceSnapshot captured) throws IOException {
        Objects.requireNonNull(approval, "approval");
        Objects.requireNonNull(captured, "captured snapshot");
        if (captured.directory == null || captured.packageRoot == null || captured.configRoot == null
                || captured.revisions == null
                || !captured.packageRoot.equals(captured.directory.resolve("package"))
                || !captured.configRoot.equals(captured.directory.resolve("config")))
            throw new StaleLiveSourceException("Managed source snapshot layout is unavailable");

        RevisionIdentity registration = captured.revisions.packageRegistration;
        RevisionIdentity packageSource = captured.revisions.packageSourceRevision;
        RevisionIdentity configSource = captured.revisions.configSource;
        RevisionIdentity environment = captured.revisions.environment;
        if (registration == null || packageSource == null || configSource == null || environment == null
                || !approval.packageId().equals(registration.scopeId)
                || !approval.packageId().equals(packageSource.scopeId)
                || !approval.packageRegistryRevision().equals(registration.revision)
                || !SourceRevisionDomains.CENTRAL_SCOPE_ID.equals(configSource.scopeId)
                || !approval.globalConfigPath().equals(captured.configRelativePath)
                || !approval.packageId().equals(environment.qualifier)
                || !approval.environment().equals(normalizeEnvironment(environment.scopeId))
                || !sameLogicalPaths(approval.packageLogicalPaths(), captured.packageLogicalPaths)
                || !sameLogicalPaths(approval.configLogicalPaths(), captured.configLogicalPaths))
            throw new StaleLiveSourceException("Managed source snapshot namespace does not match the validated approval");

    }

    private static boolean sameLogicalPaths(List<String> approved, List<String> captured) {
        if (approved == null || captured == null || approved.size() != captured.size()) return false;
        TreeSet<String> approvedSet = new TreeSet<>(approved);
        TreeSet<String> capturedSet = new TreeSet<>(captured);
        return approvedSet.size() == approved.size() && capturedSet.size() == captured.size()
                && approvedSet.equals(capturedSet);
    }

    private static void verifyExactCaptureNamespace(Path root, List<String> expectedFiles,
                                                    String description) throws IOException {
        TreeSet<String> files = new TreeSet<>(expectedFiles);
        TreeSet<String> directories = new TreeSet<>();
        for (String file : files) {
            String parent = file;
            int separator;
            while ((separator = parent.lastIndexOf('/')) >= 0) {
                parent = parent.substring(0, separator);
                directories.add(parent);
            }
        }
        TreeSet<String> observedFiles = new TreeSet<>();
        int entryLimit = files.size() + directories.size();
        int[] entries = {0};
        Files.walkFileTree(root, EnumSet.noneOf(FileVisitOption.class), 65, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs) throws IOException {
                if (directory.equals(root)) return FileVisitResult.CONTINUE;
                String logical = logical(root.relativize(directory));
                if (++entries[0] > entryLimit || attrs.isSymbolicLink() || !directories.contains(logical))
                    throw new IOException("Captured " + description + " namespace contains an unexpected directory");
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                String logical = logical(root.relativize(file));
                if (++entries[0] > entryLimit || attrs.isSymbolicLink() || !attrs.isRegularFile()
                        || !files.contains(logical) || !observedFiles.add(logical))
                    throw new IOException("Captured " + description + " namespace contains an unexpected file");
                return FileVisitResult.CONTINUE;
            }
        });
        if (!observedFiles.equals(files))
            throw new StaleLiveSourceException("Captured " + description + " namespace is missing a selected file");
    }

    private static void updateEntries(MessageDigest digest, String namespace, Path root, List<String> paths,
                                      long[] totalBytes, int[] fileCount) throws IOException {
        for (String logicalPath : paths) {
            if (++fileCount[0] > MAX_FILES) throw new IOException("Selected source closure exceeds its file limit");
            Path file = resolveSelectedFile(root, logicalPath);
            BasicFileAttributes before = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (before.isSymbolicLink() || !before.isRegularFile())
                throw new IOException("Selected source dependency is not a regular file");
            if (before.size() > MAX_FILE_BYTES || (totalBytes[0] += before.size()) > MAX_TOTAL_BYTES)
                throw new IOException("Selected source closure exceeds its byte limit");
            long modeBefore = modeFingerprint(file);
            ManagedSourceDigest.entry(digest,namespace,logicalPath,before.size(),modeBefore);
            long readBytes = 0;
            try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    readBytes += count;
                    if (readBytes > MAX_FILE_BYTES || readBytes + totalBytes[0] - before.size() > MAX_TOTAL_BYTES)
                        throw new IOException("Selected source closure exceeds its byte limit");
                    digest.update(buffer, 0, count);
                }
            }
            BasicFileAttributes after = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            Path afterRead = resolveSelectedFile(root, logicalPath);
            if (readBytes != before.size() || after.isSymbolicLink() || !after.isRegularFile()
                    || !file.equals(afterRead) || Files.isSymbolicLink(file) || after.size() != before.size()
                    || !after.lastModifiedTime().equals(before.lastModifiedTime())
                    || before.fileKey() != null && after.fileKey() != null && !before.fileKey().equals(after.fileKey())
                    || modeBefore != modeFingerprint(file))
                throw new StaleLiveSourceException("Selected source changed while computing its logical digest");
            digest.update((byte) 0xff);
            totalBytes[0] += readBytes - before.size();
        }
    }

    static long modeFingerprint(Path file) throws IOException {
        try {
            return ManagedSourceDigest.posixMode(file);
        } catch (UnsupportedOperationException unsupportedPosix) {
            DosFileAttributeView view = Files.getFileAttributeView(file, DosFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            if (view == null) throw new IOException("Reliable selected-file mode metadata is unavailable", unsupportedPosix);
            var attrs = view.readAttributes();
            // DOS attributes are the portable metadata available on Windows. They do not expose
            // POSIX permission bits or ACL identity; never mix them with process-specific access
            // checks, which would make the fingerprint depend on the verifying account.
            long bits = 0x200L;
            if (attrs.isReadOnly()) bits |= 1L;
            if (attrs.isHidden()) bits |= 1L << 1;
            if (attrs.isSystem()) bits |= 1L << 2;
            if (attrs.isArchive()) bits |= 1L << 3;
            return bits;
        }
    }

    static void copyMode(Path source, Path destination, long expectedFingerprint) throws IOException {
        if (Files.isSymbolicLink(source) || Files.isSymbolicLink(destination)
                || !Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS)
                || modeFingerprint(source) != expectedFingerprint)
            throw new StaleLiveSourceException("Selected source mode changed during capture");
        try {
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(source, LinkOption.NOFOLLOW_LINKS);
            Files.setPosixFilePermissions(destination, permissions);
        } catch (UnsupportedOperationException unsupportedPosix) {
            DosFileAttributeView sourceView = Files.getFileAttributeView(source, DosFileAttributeView.class,
                    LinkOption.NOFOLLOW_LINKS);
            DosFileAttributeView destinationView = Files.getFileAttributeView(destination, DosFileAttributeView.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (sourceView == null || destinationView == null)
                throw new IOException("Reliable selected-file mode copying is unavailable", unsupportedPosix);
            DosFileAttributes attributes = sourceView.readAttributes();
            destinationView.setReadOnly(attributes.isReadOnly());
            destinationView.setHidden(attributes.isHidden());
            destinationView.setSystem(attributes.isSystem());
            destinationView.setArchive(attributes.isArchive());
        }
        if (modeFingerprint(source) != expectedFingerprint || modeFingerprint(destination) != expectedFingerprint)
            throw new StaleLiveSourceException("Selected source mode could not be preserved");
    }

    /** Resolve every component without following links, including parent directories. */
    static Path resolveSelectedFile(Path root, String logicalPath) throws IOException {
        Path current = root;
        String[] segments = logicalPath.split("/");
        for (int index = 0; index < segments.length; index++) {
            current = current.resolve(segments[index]);
            if (Files.isSymbolicLink(current))
                throw new IOException("Selected source contains an unsafe symbolic link");
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS))
                throw new StaleLiveSourceException("Selected source dependency is missing");
            boolean finalSegment = index == segments.length - 1;
            if (finalSegment ? !Files.isRegularFile(current, LinkOption.NOFOLLOW_LINKS)
                    : !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS))
                throw new IOException(finalSegment ? "Selected source dependency is not a regular file"
                        : "Selected source parent is not a directory");
        }
        Path real = current.toRealPath();
        if (!real.startsWith(root) || !real.equals(current))
            throw new IOException("Selected source path is outside its trusted root");
        return current;
    }

    static List<String> validateLogicalPaths(Collection<String> paths, boolean allowEmpty) throws IOException {
        if (paths == null || (!allowEmpty && paths.isEmpty()) || paths.size() > MAX_FILES)
            throw new IOException("Selected source path list is unavailable or exceeds its limit");
        TreeSet<String> sorted = new TreeSet<>();
        for (String path : paths) {
            if (path == null || path.isBlank() || path.length() > 1024 || path.startsWith("/")
                    || path.indexOf('\\') >= 0 || path.indexOf(':') >= 0
                    || path.chars().anyMatch(Character::isISOControl))
                throw new IOException("Selected source path is invalid");
            String[] segments = path.split("/", -1);
            if (segments.length > 64) throw new IOException("Selected source path is too deep");
            for (String segment : segments)
                if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment))
                    throw new IOException("Selected source path is invalid");
            if (!sorted.add(path)) throw new IOException("Selected source path list contains a duplicate");
        }
        return List.copyOf(sorted);
    }

    /** Recomputes the #449 execution fingerprint from durable approval fields. */
    static String executionFingerprint(ValidatedExecutionIdentity approval) throws IOException {
        Objects.requireNonNull(approval, "approval");
        ObjectNode identity = ServerRuntime.JSON.createObjectNode();
        identity.put("schemaVersion", VERSION);
        identity.put("sourceDigest", approval.sourceDigest());
        identity.put("packageId", approval.packageId());
        identity.put("packageRegistryRevision", approval.packageRegistryRevision());
        identity.put("packageRegistryGeneration", approval.packageRegistryGeneration());
        identity.put("globalConfigPath", approval.globalConfigPath());
        identity.put("environment", approval.environment());
        identity.put("serverVersion", approval.serverVersion());
        nullable(identity, "serverCommit", approval.serverCommit());
        nullable(identity, "workerSchemaRegistryDigest", approval.workerSchemaRegistryDigest());
        identity.set("packageLogicalPaths", ServerRuntime.JSON.valueToTree(approval.packageLogicalPaths()));
        identity.set("configLogicalPaths", ServerRuntime.JSON.valueToTree(approval.configLogicalPaths()));
        identity.put("definitionDigest", approval.definitionDigest());
        identity.put("principal", approval.principal());
        identity.put("expiresAt", approval.expiresAt().toString());
        return sha256Hex(canonicalJson(identity));
    }

    static String definitionDigest(JsonNode definition) throws IOException {
        if (definition == null || !definition.isObject())
            throw new IOException("Validated execution definition must be a JSON object");
        byte[] canonical = canonicalJson(definition);
        if (canonical.length > MAX_DEFINITION_BYTES)
            throw new IOException("Validated execution definition exceeds its identity limit");
        return sha256Hex(canonical);
    }

    private static byte[] canonicalJson(JsonNode value) throws IOException {
        try { return ServerRuntime.JSON.writeValueAsBytes(canonicalize(value)); }
        catch (Exception invalid) { throw new IOException("Validated execution identity is unavailable", invalid); }
    }

    private static JsonNode canonicalize(JsonNode value) {
        if (value.isObject()) {
            ObjectNode sorted = ServerRuntime.JSON.createObjectNode();
            TreeMap<String, JsonNode> fields = new TreeMap<>();
            value.fields().forEachRemaining(entry -> fields.put(entry.getKey(), entry.getValue()));
            fields.forEach((name, child) -> sorted.set(name, canonicalize(child)));
            return sorted;
        }
        if (value.isArray()) {
            ArrayNode array = ServerRuntime.JSON.createArrayNode();
            value.forEach(child -> array.add(canonicalize(child)));
            return array;
        }
        return value.deepCopy();
    }

    static String logicalConfigPath(Path root, Path config) throws IOException {
        Path canonicalRoot = canonicalDirectory(root, "Configured Global Config root");
        Path canonicalConfig = canonicalFile(config, "Configured Global Config file");
        if (!canonicalConfig.startsWith(canonicalRoot) || canonicalConfig.equals(canonicalRoot))
            throw new IOException("Configured Global Config path is outside its trusted root");
        return logical(canonicalRoot.relativize(canonicalConfig));
    }

    static Path canonicalDirectory(Path path, String name) throws IOException {
        if (path == null) throw new IOException(name + " is unavailable");
        Path requested = path.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(requested) || !Files.isDirectory(requested, LinkOption.NOFOLLOW_LINKS))
            throw new IOException(name + " is unsafe or unavailable");
        Path canonical = requested.toRealPath();
        if (!Files.isDirectory(canonical, LinkOption.NOFOLLOW_LINKS)) throw new IOException(name + " is unavailable");
        return canonical;
    }

    private static Path canonicalFile(Path path, String name) throws IOException {
        if (path == null) throw new IOException(name + " is unavailable");
        Path requested = path.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(requested) || !Files.isRegularFile(requested, LinkOption.NOFOLLOW_LINKS))
            throw new IOException(name + " is unsafe or unavailable");
        return requested.toRealPath();
    }

    static String normalizeEnvironment(String environment) {
        return environment == null || environment.isBlank() ? "default" : environment.trim();
    }

    private static void requireDigest(String digest, String name) throws IOException {
        if (digest == null || !digest.matches("[a-f0-9]{64}")) throw new IOException(name + " is invalid");
    }

    private static void nullable(ObjectNode node, String name, String value) {
        if (value == null) node.putNull(name); else node.put(name, value);
    }

    private static MessageDigest sha256() throws IOException {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException unavailable) { throw new IOException("SHA-256 is unavailable", unavailable); }
    }

    private static String sha256Hex(byte[] bytes) throws IOException {
        MessageDigest digest = sha256();
        return HexFormat.of().formatHex(digest.digest(bytes));
    }

    private static String logical(Path path) {
        return path.toString().replace(path.getFileSystem().getSeparator(), "/");
    }

    record ValidatedExecutionIdentity(String sourceDigest, String executionFingerprint, String definitionDigest,
                                      String packageId, String packageRegistryRevision,
                                      long packageRegistryGeneration, String globalConfigPath,
                                      String environment, String serverVersion, String serverCommit,
                                      String workerSchemaRegistryDigest, List<String> packageLogicalPaths,
                                      List<String> configLogicalPaths, String principal, Instant expiresAt) {
        ValidatedExecutionIdentity {
            Objects.requireNonNull(sourceDigest);
            Objects.requireNonNull(executionFingerprint);
            Objects.requireNonNull(definitionDigest);
            Objects.requireNonNull(packageId);
            Objects.requireNonNull(packageRegistryRevision);
            Objects.requireNonNull(globalConfigPath);
            Objects.requireNonNull(environment);
            Objects.requireNonNull(serverVersion);
            packageLogicalPaths = List.copyOf(packageLogicalPaths);
            configLogicalPaths = List.copyOf(configLogicalPaths);
            Objects.requireNonNull(principal);
            Objects.requireNonNull(expiresAt);
        }

        /** Phase 2 approvals cannot be sent through the legacy admission contract. */
        boolean dispatchable() { return false; }

        /** Server-side verifier metadata; draft response views strip these logical path lists. */
        Map<String, Object> handoffView() {
            return Map.ofEntries(
                    Map.entry("schemaVersion", VERSION),
                    Map.entry("sourceDigest", sourceDigest),
                    Map.entry("executionFingerprint", executionFingerprint),
                    Map.entry("definitionDigest", definitionDigest),
                    Map.entry("packageId", packageId),
                    Map.entry("packageRegistryRevision", packageRegistryRevision),
                    Map.entry("packageRegistryGeneration", packageRegistryGeneration),
                    Map.entry("globalConfigPath", globalConfigPath),
                    Map.entry("packageLogicalPaths", packageLogicalPaths),
                    Map.entry("configLogicalPaths", configLogicalPaths),
                    Map.entry("environment", environment),
                    Map.entry("serverVersion", serverVersion),
                    Map.entry("serverCommit", serverCommit == null ? "" : serverCommit),
                    Map.entry("workerSchemaRegistryDigest", workerSchemaRegistryDigest == null ? "" : workerSchemaRegistryDigest),
                    Map.entry("principal", principal),
                    Map.entry("expiresAt", expiresAt.toString()),
                    Map.entry("dispatchable", false));
        }
    }

    static final class StaleLiveSourceException extends IOException {
        StaleLiveSourceException(String message) { super(message); }
    }
}
