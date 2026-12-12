package att.server;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class LiveSourceIdentityTest {
    @TempDir Path temp;
    private static final List<String> PACKAGE_PATHS = List.of("package.yaml", "templates/run.yaml",
            "testdata/users.csv", "files/payload.bin", "tools/scripts/runner.sh");
    private static final List<String> CONFIG_PATHS = List.of("config/config.yaml", "config/dbhelpers/query.sql");

    @Test void logicalDigestAndVerifierAreStableAcrossRelocationAndTimestampChanges() throws Exception {
        Fixture live = fixture(temp.resolve("live"));
        Fixture captured = fixture(temp.resolve("captured"));
        String before = digest(context(live));
        Files.setLastModifiedTime(captured.packageRoot.resolve("templates/run.yaml"),
                FileTime.fromMillis(System.currentTimeMillis() + 60_000));
        String relocated = digest(context(captured));

        assertEquals(before, relocated);
        LiveSourceIdentity.ValidatedExecutionIdentity approval = approval(context(live), definition(), before, before);
        assertFalse(approval.dispatchable());
        assertEquals(before, approval.handoffView().get("sourceDigest"));
        assertEquals(Boolean.FALSE, approval.handoffView().get("dispatchable"));
        assertFalse(approval.handoffView().containsKey("definition"));
        assertEquals(PACKAGE_PATHS.stream().sorted().toList(), approval.handoffView().get("packageLogicalPaths"));
        assertEquals(CONFIG_PATHS.stream().sorted().toList(), approval.handoffView().get("configLogicalPaths"));
        LiveSourceIdentity.verifyCaptured(approval, captured.packageRoot, captured.globalConfigRoot,
                Instant.parse("2026-12-11T00:00:00Z"));
    }

    @Test void contentExecutableModeManifestAndConfiguredConfigChangesAffectLogicalDigest() throws Exception {
        Fixture source = fixture(temp.resolve("source"));
        String initial = digest(context(source));

        Files.writeString(source.packageRoot.resolve("templates/run.yaml"), "name: changed\n",
                StandardCharsets.UTF_8);
        assertNotEquals(initial, digest(context(source)));

        Fixture mode = fixture(temp.resolve("mode"));
        Path script = mode.packageRoot.resolve("tools/scripts/runner.sh");
        assumeTrue(script.toFile().setExecutable(false, false), "fixture must support executable-mode changes");
        String nonExecutable = digest(context(mode));
        assumeTrue(script.toFile().setExecutable(true, false), "fixture must support executable-mode changes");
        assertNotEquals(nonExecutable, digest(context(mode)));

        Fixture permissions = fixture(temp.resolve("permissions"));
        Path permissionOnly = permissions.packageRoot.resolve("files/payload.bin");
        Set<PosixFilePermission> originalPermissions;
        try { originalPermissions=Files.getPosixFilePermissions(permissionOnly); }
        catch(UnsupportedOperationException unsupported) {
            assumeTrue(false,"fixture filesystem must expose stable POSIX mode bits");return;
        }
        String beforePermissionChange=digest(context(permissions));
        Set<PosixFilePermission> changedPermissions=new HashSet<>(originalPermissions);
        if(changedPermissions.remove(PosixFilePermission.OWNER_WRITE))changedPermissions.add(PosixFilePermission.OWNER_READ);
        else changedPermissions.add(PosixFilePermission.OWNER_WRITE);
        try {
            Files.setPosixFilePermissions(permissionOnly,changedPermissions);
            assertNotEquals(beforePermissionChange,digest(context(permissions)),
                    "A permission-only change must affect the source identity");
        } finally { Files.setPosixFilePermissions(permissionOnly,originalPermissions); }

        Fixture manifest = fixture(temp.resolve("manifest"));
        String manifestBefore = digest(context(manifest));
        Files.writeString(manifest.packageRoot.resolve("package.yaml"), "schemaVersion: att-package/v1\nid: changed\n",
                StandardCharsets.UTF_8);
        assertNotEquals(manifestBefore, digest(context(manifest)));

        Fixture config = fixture(temp.resolve("config"));
        String configBefore = digest(context(config));
        Files.writeString(config.globalConfigPath, "schemaVersion: att-runtime/v1\nenvironment: changed\n",
                StandardCharsets.UTF_8);
        assertNotEquals(configBefore, digest(context(config)));

        Fixture helper = fixture(temp.resolve("helper"));
        String helperBefore = digest(context(helper));
        Files.writeString(helper.globalConfigRoot.resolve("config/dbhelpers/query.sql"), "select 2;\n",
                StandardCharsets.UTF_8);
        assertNotEquals(helperBefore, digest(context(helper)));

        Fixture selectedConfig = fixture(temp.resolve("selected-config"));
        String selectedBefore = digest(context(selectedConfig));
        Path alternateConfig = selectedConfig.globalConfigRoot.resolve("config/alternate.yaml");
        Files.copy(selectedConfig.globalConfigPath, alternateConfig);
        ResolvedLiveSourceContext alternateContext = new ResolvedLiveSourceContext("demo",
                selectedConfig.packageRoot, "registry-1", 7, selectedConfig.globalConfigRoot,
                alternateConfig, "qa", null, "4.7.0", "commit-a", "schema-a");
        List<String> alternateConfigPaths = List.of("config/alternate.yaml", "config/dbhelpers/query.sql");
        assertNotEquals(selectedBefore, digest(alternateContext, PACKAGE_PATHS, alternateConfigPaths));
    }

    @Test void executionFingerprintBindsTrustEnvironmentRuntimeDefinitionOwnerAndExpiry() throws Exception {
        Fixture source = fixture(temp.resolve("identity"));
        ResolvedLiveSourceContext base = context(source);
        String digest = digest(base);
        Instant expiry = Instant.parse("2026-12-11T01:00:00Z");
        LiveSourceIdentity.ValidatedExecutionIdentity identity = approval(base, definition(), digest, digest);
        assertEquals(identity.executionFingerprint(), approval(base, definitionReordered(), digest, digest).executionFingerprint());

        assertNotEquals(identity.executionFingerprint(), approval(context(source, "prod", "registry-1", 7,
                "4.7.0", "commit-a", "schema-a"), definition(), digest, digest).executionFingerprint());
        assertNotEquals(identity.executionFingerprint(), approval(context(source, "qa", "registry-2", 8,
                "4.7.0", "commit-a", "schema-a"), definition(), digest, digest).executionFingerprint());
        assertNotEquals(identity.executionFingerprint(), approval(context(source, "qa", "registry-1", 7,
                "4.7.1", "commit-a", "schema-a"), definition(), digest, digest).executionFingerprint());
        assertNotEquals(identity.executionFingerprint(), approval(context(source, "qa", "registry-1", 7,
                "4.7.0", "commit-a", "schema-b"), definition(), digest, digest).executionFingerprint());
        assertNotEquals(identity.executionFingerprint(), approval(context(source, "qa", "registry-1", 7,
                "4.7.0", "commit-b", "schema-a"), definition(), digest, digest).executionFingerprint());
        assertNotEquals(identity.executionFingerprint(), approval(context(source, "qa", "registry-1", 7,
                "4.7.0", "commit-a", "schema-a"), definition(), digest, digest,
                "another-principal", expiry).executionFingerprint());

        ObjectNode changed = definition();
        changed.put("timeoutSeconds", 45);
        assertNotEquals(identity.executionFingerprint(), approval(base, changed, digest, digest).executionFingerprint());
        assertNotEquals(identity.executionFingerprint(), approval(base, definition(), digest, digest,
                "operator", expiry.plusSeconds(1)).executionFingerprint());
        assertEquals(digest, digest(context(source, "prod", "registry-1", 7,
                "4.7.0", "commit-a", "schema-a")));
    }

    @Test void publicSensitiveApprovalHidesDefinitionDigestsAndMalformedIdentityFailsClosed() throws Exception {
        Fixture source=fixture(temp.resolve("public-handoff"));
        String digest=digest(context(source));
        LiveSourceIdentity.ValidatedExecutionIdentity identity=approval(context(source),definition(),digest,digest);
        Map<String,Object> handoff=new LinkedHashMap<>();
        handoff.put("schemaVersion","att-live-source-approval/v1");handoff.put("status","validated");
        handoff.put("dispatchable",Boolean.FALSE);handoff.put("identity",identity.handoffView());

        Map<String,Object> sensitive=ServerRuntime.publicLiveSourceApprovalView(handoff,true);
        @SuppressWarnings("unchecked") Map<String,Object> sensitiveIdentity=(Map<String,Object>)sensitive.get("identity");
        assertEquals(digest,sensitiveIdentity.get("sourceDigest"));
        assertFalse(sensitiveIdentity.containsKey("definitionDigest"));
        assertFalse(sensitiveIdentity.containsKey("executionFingerprint"));
        assertFalse(sensitiveIdentity.containsKey("packageLogicalPaths"));
        assertFalse(sensitiveIdentity.containsKey("configLogicalPaths"));

        Map<String,Object> ordinary=ServerRuntime.publicLiveSourceApprovalView(handoff,false);
        @SuppressWarnings("unchecked") Map<String,Object> ordinaryIdentity=(Map<String,Object>)ordinary.get("identity");
        assertTrue(String.valueOf(ordinaryIdentity.get("definitionDigest")).matches("[a-f0-9]{64}"));
        assertTrue(String.valueOf(ordinaryIdentity.get("executionFingerprint")).matches("[a-f0-9]{64}"));

        Map<String,Object> malformed=new LinkedHashMap<>(handoff);
        malformed.put("identity",List.of("not an identity map"));malformed.put("unexpected","must not escape");
        Map<String,Object> safe=ServerRuntime.publicLiveSourceApprovalView(malformed,false);
        assertEquals("unavailable",safe.get("status"));
        assertEquals(Boolean.FALSE,safe.get("dispatchable"));
        assertFalse(safe.containsKey("identity"));
        assertFalse(safe.containsKey("unexpected"));
    }

    @Test void approvalRejectsUnstableObservationsAndVerifierRejectsChangedOrExpiredCapture() throws Exception {
        Fixture source = fixture(temp.resolve("unstable"));
        String before = digest(context(source));
        Files.writeString(source.packageRoot.resolve("files/payload.bin"), "changed payload\n",
                StandardCharsets.UTF_8);
        String after = digest(context(source));
        assertThrows(LiveSourceIdentity.StaleLiveSourceException.class,
                () -> approval(context(source), definition(), before, after));

        Fixture approvedSource = fixture(temp.resolve("approved"));
        Fixture captured = fixture(temp.resolve("captured-change"));
        String digest = digest(context(approvedSource));
        LiveSourceIdentity.ValidatedExecutionIdentity approval = approval(context(approvedSource), definition(), digest, digest);
        Files.writeString(captured.packageRoot.resolve("files/payload.bin"), "different payload\n",
                StandardCharsets.UTF_8);
        assertThrows(LiveSourceIdentity.StaleLiveSourceException.class,
                () -> LiveSourceIdentity.verifyCaptured(approval, captured.packageRoot,
                        captured.globalConfigRoot, Instant.parse("2026-12-11T00:00:00Z")));
        assertThrows(LiveSourceIdentity.StaleLiveSourceException.class,
                () -> LiveSourceIdentity.verifyCaptured(approval, approvedSource.packageRoot,
                        approvedSource.globalConfigRoot, Instant.parse("2026-12-11T01:00:00Z")));

        Fixture approvedMode = fixture(temp.resolve("approved-mode"));
        Path approvedScript = approvedMode.packageRoot.resolve("tools/scripts/runner.sh");
        assumeTrue(approvedScript.toFile().setExecutable(true, false), "fixture must support executable-mode changes");
        String modeDigest = digest(context(approvedMode));
        LiveSourceIdentity.ValidatedExecutionIdentity modeApproval = approval(context(approvedMode), definition(),
                modeDigest, modeDigest);
        Fixture capturedMode = fixture(temp.resolve("captured-mode"));
        Path capturedScript = capturedMode.packageRoot.resolve("tools/scripts/runner.sh");
        assumeTrue(capturedScript.toFile().setExecutable(false, false), "fixture must support executable-mode changes");
        assertThrows(LiveSourceIdentity.StaleLiveSourceException.class,
                () -> LiveSourceIdentity.verifyCaptured(modeApproval, capturedMode.packageRoot,
                        capturedMode.globalConfigRoot, Instant.parse("2026-12-11T00:00:00Z")));

        Fixture capturedPermission = fixture(temp.resolve("captured-permission"));
        Path permissionFile = capturedPermission.packageRoot.resolve("files/payload.bin");
        Set<PosixFilePermission> capturedPermissions;
        try { capturedPermissions=Files.getPosixFilePermissions(permissionFile); }
        catch(UnsupportedOperationException unsupported) {
            assumeTrue(false,"fixture filesystem must expose stable POSIX mode bits");return;
        }
        Set<PosixFilePermission> changedPermissions=new HashSet<>(capturedPermissions);
        if(changedPermissions.remove(PosixFilePermission.OWNER_WRITE))changedPermissions.add(PosixFilePermission.OWNER_READ);
        else changedPermissions.add(PosixFilePermission.OWNER_WRITE);
        try {
            Files.setPosixFilePermissions(permissionFile,changedPermissions);
            assertThrows(LiveSourceIdentity.StaleLiveSourceException.class,
                    () -> LiveSourceIdentity.verifyCaptured(approval, capturedPermission.packageRoot,
                            capturedPermission.globalConfigRoot,Instant.parse("2026-12-11T00:00:00Z")),
                    "A mode change unrelated to executable status must invalidate the selected capture");
        } finally { Files.setPosixFilePermissions(permissionFile,capturedPermissions); }

        Fixture capturedExtra = fixture(temp.resolve("captured-extra"));
        Files.writeString(capturedExtra.packageRoot.resolve("templates/alternate.yaml"),
                "name: alternate resolution candidate\n",StandardCharsets.UTF_8);
        assertThrows(java.io.IOException.class,
                () -> LiveSourceIdentity.verifyCaptured(approval, capturedExtra.packageRoot,
                        capturedExtra.globalConfigRoot,Instant.parse("2026-12-11T00:00:00Z")),
                "An unapproved alternate resolution candidate must not enter the captured namespace");
    }

    @Test void executionDefinitionHasABoundedCanonicalEncoding() throws Exception {
        Fixture source = fixture(temp.resolve("bounded-definition"));
        String digest = digest(context(source));
        ObjectNode oversized = definition();
        oversized.put("large", "x".repeat(300_000));
        assertThrows(java.io.IOException.class,
                () -> approval(context(source), oversized, digest, digest));
    }

    @Test void unsafeLinksAndMissingConfiguredConfigFailClosed() throws Exception {
        Fixture source = fixture(temp.resolve("unsafe"));
        Path payload = source.packageRoot.resolve("files/payload.bin");
        try {
            Files.delete(payload);
            Files.createSymbolicLink(payload, Path.of("missing-target.bin"));
        } catch (UnsupportedOperationException | SecurityException failure) {
            assumeTrue(false, "fixture filesystem does not support symbolic links");
        }
        assertThrows(java.io.IOException.class, () -> digest(context(source)));

        Files.delete(payload);
        Files.delete(source.globalConfigPath);
        assertThrows(java.io.IOException.class, () -> digest(context(source)));
    }

    @Test void selectedPathListsDefineTheDigestAndRejectNestedLinksAndInvalidPaths() throws Exception {
        Fixture source = fixture(temp.resolve("selected-paths"));
        String initial = digest(context(source));
        Files.writeString(source.packageRoot.resolve("not-selected.txt"), "ignored\n", StandardCharsets.UTF_8);
        Files.writeString(source.globalConfigRoot.resolve("config/not-selected.yaml"), "ignored: true\n",
                StandardCharsets.UTF_8);
        assertEquals(initial, digest(context(source)));

        List<String> reordered = new ArrayList<>(PACKAGE_PATHS);
        java.util.Collections.reverse(reordered);
        assertEquals(initial, digest(context(source), reordered, CONFIG_PATHS));
        List<String> narrower = PACKAGE_PATHS.stream().filter(path -> !path.equals("testdata/users.csv")).toList();
        assertNotEquals(initial, digest(context(source), narrower, CONFIG_PATHS));
        String narrowerDigest = digest(context(source), narrower, CONFIG_PATHS);
        LiveSourceIdentity.ValidatedExecutionIdentity narrowerIdentity = LiveSourceIdentity.bind(context(source),
                "operator", definition(), Instant.parse("2026-12-11T01:00:00Z"),
                narrower, CONFIG_PATHS, narrowerDigest, narrowerDigest);
        LiveSourceIdentity.ValidatedExecutionIdentity originalIdentity = approval(context(source), definition(), initial, initial);
        assertNotEquals(originalIdentity.executionFingerprint(), narrowerIdentity.executionFingerprint());
        assertThrows(LiveSourceIdentity.StaleLiveSourceException.class, () -> LiveSourceIdentity.bind(context(source),
                "operator", definition(), Instant.parse("2026-12-11T01:00:00Z"),
                narrower, CONFIG_PATHS, initial, initial));
        assertThrows(java.io.IOException.class, () -> digest(context(source),
                List.of("package.yaml", "../outside"), CONFIG_PATHS));
        assertThrows(java.io.IOException.class, () -> digest(context(source),
                List.of("package.yaml", "templates/../templates/run.yaml"), CONFIG_PATHS));
        assertThrows(java.io.IOException.class, () -> digest(context(source),
                List.of("package.yaml", "package.yaml"), CONFIG_PATHS));

        Fixture missing = fixture(temp.resolve("missing-selected"));
        Files.delete(missing.packageRoot.resolve("testdata/users.csv"));
        assertThrows(java.io.IOException.class, () -> digest(context(missing)),
                "A selected dependency missing from the live source must fail closed");

        Fixture nestedLink = fixture(temp.resolve("nested-link"));
        Path scripts = nestedLink.packageRoot.resolve("tools/scripts");
        Path realScripts = nestedLink.packageRoot.resolve("tools/scripts-real");
        try {
            Files.move(scripts, realScripts);
            Files.createSymbolicLink(scripts, Path.of("scripts-real"));
        } catch (UnsupportedOperationException | SecurityException failure) {
            assumeTrue(false, "fixture filesystem does not support symbolic links");
        }
        assertThrows(java.io.IOException.class, () -> digest(context(nestedLink)));
    }

    private Fixture fixture(Path root) throws Exception {
        Path packageRoot = Files.createDirectories(root.resolve("package"));
        Files.createDirectories(packageRoot.resolve("templates"));
        Files.writeString(packageRoot.resolve("templates/run.yaml"), "name: stable\n", StandardCharsets.UTF_8);
        Files.createDirectories(packageRoot.resolve("testdata"));
        Files.writeString(packageRoot.resolve("testdata/users.csv"), "id\n1\n", StandardCharsets.UTF_8);
        Files.createDirectories(packageRoot.resolve("files"));
        Files.writeString(packageRoot.resolve("files/payload.bin"), "payload\n", StandardCharsets.UTF_8);
        Files.createDirectories(packageRoot.resolve("tools/scripts"));
        Path script = packageRoot.resolve("tools/scripts/runner.sh");
        Files.writeString(script, "#!/bin/sh\necho stable\n", StandardCharsets.UTF_8);
        script.toFile().setExecutable(false, false);
        Files.writeString(packageRoot.resolve("package.yaml"),
                "schemaVersion: att-package/v1\nid: demo\n", StandardCharsets.UTF_8);

        Path globalConfigRoot = Files.createDirectories(root.resolve("global"));
        Path configDirectory = Files.createDirectories(globalConfigRoot.resolve("config"));
        Path globalConfigPath = configDirectory.resolve("config.yaml");
        Files.createDirectories(configDirectory.resolve("dbhelpers"));
        Files.writeString(configDirectory.resolve("dbhelpers/query.sql"), "select 1;\n", StandardCharsets.UTF_8);
        Files.writeString(globalConfigPath, "schemaVersion: att-runtime/v1\nenvironment: qa\ndbhelpers:\n  - ./dbhelpers/query.sql\n",
                StandardCharsets.UTF_8);
        return new Fixture(packageRoot, globalConfigRoot, globalConfigPath);
    }

    private ResolvedLiveSourceContext context(Fixture fixture) {
        return context(fixture, "qa", "registry-1", 7, "4.7.0", "commit-a", "schema-a");
    }

    private ResolvedLiveSourceContext context(Fixture fixture, String environment, String registryRevision,
                                              long registryGeneration, String serverVersion,
                                              String serverCommit, String schemaDigest) {
        return new ResolvedLiveSourceContext("demo", fixture.packageRoot, registryRevision, registryGeneration,
                fixture.globalConfigRoot, fixture.globalConfigPath, environment, null, serverVersion,
                serverCommit, schemaDigest);
    }

    private LiveSourceIdentity.ValidatedExecutionIdentity approval(ResolvedLiveSourceContext context,
            ObjectNode definition, String before, String after) throws Exception {
        return approval(context, definition, before, after, "operator", Instant.parse("2026-12-11T01:00:00Z"));
    }

    private LiveSourceIdentity.ValidatedExecutionIdentity approval(ResolvedLiveSourceContext context,
            ObjectNode definition, String before, String after, String principal, Instant expiresAt) throws Exception {
        return LiveSourceIdentity.bind(context, principal, definition, expiresAt,
                PACKAGE_PATHS, CONFIG_PATHS, before, after);
    }

    private String digest(ResolvedLiveSourceContext context) throws Exception {
        return digest(context, PACKAGE_PATHS, CONFIG_PATHS);
    }

    private String digest(ResolvedLiveSourceContext context, List<String> packagePaths,
                          List<String> configPaths) throws Exception {
        return LiveSourceIdentity.sourceDigest(context, packagePaths, configPaths);
    }

    private ObjectNode definition() {
        ObjectNode value = ServerRuntime.JSON.createObjectNode();
        value.put("executionType", "run");
        value.set("target", ServerRuntime.JSON.createObjectNode().put("type", "case").put("id", "smoke"));
        value.set("parameters", ServerRuntime.JSON.createObjectNode().put("browser", "chromium"));
        return value;
    }

    private ObjectNode definitionReordered() {
        ObjectNode value = ServerRuntime.JSON.createObjectNode();
        value.set("parameters", ServerRuntime.JSON.createObjectNode().put("browser", "chromium"));
        value.set("target", ServerRuntime.JSON.createObjectNode().put("id", "smoke").put("type", "case"));
        value.put("executionType", "run");
        return value;
    }

    private record Fixture(Path packageRoot, Path globalConfigRoot, Path globalConfigPath) { }
}
