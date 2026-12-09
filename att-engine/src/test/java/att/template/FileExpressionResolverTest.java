package att.template;

import att.Version;
import att.core.CaseRuntimeContext;
import att.core.TestCase;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.InvalidClassException;
import java.io.ObjectOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.math.BigDecimal;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FileExpressionResolverTest {
    @TempDir Path project;

    @Test void staticFileIsReturnedAsOneStringAndCachedByFingerprint() throws Exception {
        Path file = write("templates/request.txt", "plain UTF-8 body");
        FileExpressionResolver resolver = new FileExpressionResolver(project);

        String value = resolver.evaluate("templates/request.txt", project.resolve("templates"), runtime(Collections.<String, Object>emptyMap()));

        assertEquals("plain UTF-8 body", value);
        assertEquals(1L, resolver.stats().compiled());
        assertEquals(1L, resolver.stats().staticHits());
        assertEquals(file.toRealPath(), resolver.resolve("templates/request.txt", project.resolve("templates")));
    }

    @Test void projectAwareEngineEvaluatesExactFileValuesWithoutReparsingRenderedOutput() throws Exception {
        write("templates/T/request.txt", "body-${CASE.caseId}");
        CaseRuntimeContext context = new CaseRuntimeContext(
                new TestCase(2, "suite", "sheet", "TC1", Collections.<String>emptyList(),
                        Collections.<String, Object>emptyMap(), Collections.emptyMap(), null),
                project, "RUN-1", project, project.resolve("case.log"));
        UnifiedTemplateEngine engine = UnifiedTemplateEngine.forProject(project);

        try (UnifiedTemplateEngine.SourceScope ignored = engine.pushSourceDirectory(project.resolve("templates/T"))) {
            assertEquals("body-suite.TC1", engine.evaluate("&{./request.txt}", context, null));
            assertEquals("prefix body-suite.TC1 suffix", engine.render("prefix &{./request.txt} suffix", context, null));
            assertEquals("BODY-SUITE.TC1", engine.evaluate("#{upper(value=&{./request.txt})}", context, null));
        }
    }

    @Test void dynamicFilePlanReevaluatesContextAndCallWithoutReparsingSource() throws Exception {
        write("templates/request.txt", "id=${EXEC.INPUT.id}|name=#{upper(value=${EXEC.INPUT.name})}");
        FileExpressionResolver resolver = new FileExpressionResolver(project);
        Map<String, Object> first = new LinkedHashMap<String, Object>();
        first.put("EXEC.INPUT.id", "A");
        first.put("EXEC.INPUT.name", "alice");
        Map<String, Object> second = new LinkedHashMap<String, Object>();
        second.put("EXEC.INPUT.id", "B");
        second.put("EXEC.INPUT.name", "bob");

        String one = resolver.evaluate("templates/request.txt", project.resolve("templates"), runtime(first));
        String two = resolver.evaluate("templates/request.txt", project.resolve("templates"), runtime(second));

        assertEquals("id=A|name=ALICE", one);
        assertEquals("id=B|name=BOB", two);
        assertEquals(1L, resolver.stats().compiled());
        assertTrue(resolver.stats().hits() >= 1L);
        assertEquals(2L, resolver.stats().evaluations());
    }

    @Test void fingerprintChangeRecompilesPlanAndUsesNewContent() throws Exception {
        Path file = write("request.txt", "one");
        FileExpressionResolver resolver = new FileExpressionResolver(project);
        RuntimeStub runtime = runtime(Collections.<String, Object>emptyMap());

        assertEquals("one", resolver.evaluate("request.txt", project, runtime));
        Files.write(file, "changed content".getBytes(StandardCharsets.UTF_8));

        assertEquals("changed content", resolver.evaluate("request.txt", project, runtime));
        assertEquals(2L, resolver.stats().compiled());
    }

    @Test void descriptorRelativeParentInsideRootIsAllowedButOutsideRootIsRejected() throws Exception {
        write("templates/shared/request.txt", "shared");
        Path template = project.resolve("templates/payment");
        Files.createDirectories(template);
        FileExpressionResolver resolver = new FileExpressionResolver(project);

        assertEquals("shared", resolver.evaluate("../shared/request.txt", template, runtime(Collections.<String, Object>emptyMap())));
        assertThrows(IllegalArgumentException.class,
                () -> resolver.evaluate("../../outside.txt", template, runtime(Collections.<String, Object>emptyMap())));
    }

    @Test void symlinkEscapeAndGlobLocatorsAreRejected() throws Exception {
        Path outside = project.getParent().resolve("att-file-expression-outside-" + System.nanoTime() + ".txt");
        Files.write(outside, "secret".getBytes(StandardCharsets.UTF_8));
        Path link = project.resolve("linked.txt");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (UnsupportedOperationException | java.io.IOException error) {
            Assumptions.assumeTrue(false, "symbolic links are unavailable");
        }
        try {
            FileExpressionResolver resolver = new FileExpressionResolver(project);
            assertThrows(IllegalArgumentException.class,
                    () -> resolver.evaluate("linked.txt", project, runtime(Collections.<String, Object>emptyMap())));
            assertThrows(IllegalArgumentException.class,
                    () -> resolver.evaluate("*.txt", project, runtime(Collections.<String, Object>emptyMap())));
            assertThrows(IllegalArgumentException.class,
                    () -> resolver.evaluate("C:/outside.txt", project, runtime(Collections.<String, Object>emptyMap())));
            assertThrows(IllegalArgumentException.class,
                    () -> resolver.evaluate("\\\\server\\share\\outside.txt", project, runtime(Collections.<String, Object>emptyMap())));
        } finally {
            Files.deleteIfExists(link);
            Files.deleteIfExists(outside);
        }
    }

    @Test void invalidUtf8AndDirectoryValuesAreRejected() throws Exception {
        Files.createDirectories(project.resolve("directory"));
        Files.write(project.resolve("invalid.txt"), new byte[]{(byte) 0xc3, (byte) 0x28});
        FileExpressionResolver resolver = new FileExpressionResolver(project);

        assertThrows(IllegalArgumentException.class,
                () -> resolver.evaluate("invalid.txt", project, runtime(Collections.<String, Object>emptyMap())));
        assertThrows(IllegalArgumentException.class,
                () -> resolver.evaluate("directory", project, runtime(Collections.<String, Object>emptyMap())));
    }

    @Test void loadSnapshotFreezesCompiledPlanAndFileContent() throws Exception {
        Path templateDirectory = project.resolve("templates/T");
        Files.createDirectories(templateDirectory);
        Path source = write("templates/T/request.txt", "before");
        Map<String, Object> values = new LinkedHashMap<String, Object>();
        values.put("type", "assign");
        values.put("name", "request");
        values.put("expression", "&{templates/T/request.txt}");
        StageTemplate template = new StageTemplate("T", templateDirectory,
                Collections.singletonList(new TemplateAction("request", values, Version.TEMPLATE_SCHEMA)),
                Version.TEMPLATE_SCHEMA, templateDirectory.resolve("template.yaml"));
        FileExpressionResolver resolver = new FileExpressionResolver(project);
        FileExpressionResolver.FileExpressionSnapshot snapshot = resolver.snapshotFor(template, null);
        Files.write(source, "after".getBytes(StandardCharsets.UTF_8));

        FileExpressionResolver frozen = new FileExpressionResolver(project, snapshot);
        assertEquals("before", frozen.evaluate("templates/T/request.txt", templateDirectory,
                runtime(Collections.<String, Object>emptyMap())));
        assertEquals(1, snapshot.size());
    }

    @Test void mergedSnapshotsRetainEveryAuthoredCallerForSharedFilePlans() throws Exception {
        write("templates/shared/request.txt", "accepted");
        FileExpressionResolver resolver = new FileExpressionResolver(project);
        StageTemplate first = template("one", "templates/one", "../shared/request.txt");
        StageTemplate second = template("two", "templates/two", "../shared/request.txt");

        FileExpressionResolver.FileExpressionSnapshot merged = FileExpressionResolver.FileExpressionSnapshot.merge(
                project, Arrays.asList(resolver.snapshotFor(first, null), resolver.snapshotFor(second, null)));

        assertEquals(2, merged.size(), "Each authored source directory keeps its own compiled plan");
        assertEquals(2, merged.references().size(), "Both authored inbound edges remain available");
        assertEquals("templates/shared/request.txt", merged.references().get(0).logicalPath());
        assertEquals(merged.references().get(0).logicalPath(), merged.references().get(1).logicalPath());
        assertEquals(merged.references().get(0).sourceFingerprint(), merged.references().get(1).sourceFingerprint());
        assertTrue(merged.references().stream().anyMatch(reference -> reference.callSite().contains("templates/one")),
                merged.references().get(0).callSite() + " | " + merged.references().get(1).callSite());
        assertTrue(merged.references().stream().anyMatch(reference -> reference.callSite().contains("templates/two")),
                merged.references().get(0).callSite() + " | " + merged.references().get(1).callSite());
    }

    @Test void portableApprovedPlanRestoresCompiledAstAndNeverRereadsWorkerFile() throws Exception {
        Path templateDirectory = project.resolve("templates/T");
        Files.createDirectories(templateDirectory);
        Path source = write("templates/T/request.txt", "id=${EXEC.INPUT.id}|name=#{upper(value=${EXEC.INPUT.name})}");
        StageTemplate template = new StageTemplate("T", templateDirectory, Collections.singletonList(
                new TemplateAction("request", values("type", "assign", "name", "request",
                        "expression", "&{./request.txt}"), Version.TEMPLATE_SCHEMA)), Version.TEMPLATE_SCHEMA,
                templateDirectory.resolve("template.yaml"));
        FileExpressionResolver.FileExpressionSnapshot accepted = new FileExpressionResolver(project)
                .snapshotFor(template, null);
        byte[] encoded = accepted.serialize();

        Path workerRoot = Files.createDirectories(project.resolveSibling("worker-plan-root" + System.nanoTime()));
        Path workerDirectory = Files.createDirectories(workerRoot.resolve("templates/T"));
        Files.copy(source, workerDirectory.resolve("request.txt"));
        Files.write(source, "owner mutation B".getBytes(StandardCharsets.UTF_8));
        FileExpressionResolver.FileExpressionSnapshot restored = FileExpressionResolver.FileExpressionSnapshot.restore(workerRoot, encoded);
        Files.write(workerDirectory.resolve("request.txt"), "worker filesystem mutation C".getBytes(StandardCharsets.UTF_8));

        Map<String,Object> values = new LinkedHashMap<String,Object>();
        values.put("EXEC.INPUT.id", "accepted-A");values.put("EXEC.INPUT.name", "alice");
        try (AutoCloseable ignored = FileExpressionResolver.registerApprovedSnapshot(workerRoot, restored)) {
            FileExpressionResolver workerResolver = new FileExpressionResolver(workerRoot);
            assertEquals("id=accepted-A|name=ALICE", workerResolver.evaluate("./request.txt", workerDirectory, runtime(values)));
            assertEquals(1, restored.size());
        } finally {
            try (java.util.stream.Stream<Path> paths = Files.walk(workerRoot)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> { try { Files.deleteIfExists(path); } catch (Exception ignored) { } });
            }
        }
    }

    @Test void portableSnapshotRestoresXmlFileCallsWithPositionalNumericLiterals() throws Exception {
        Path templateDirectory = Files.createDirectories(project.resolve("templates/T"));
        Path source = write("templates/T/request.xml", "<request integer=\"#{probe(6)}\" decimal=\"#{probe(1.25)}\""
                + " negative=\"#{probe(-2)}\" large=\"#{probe(123456789012345678901234567890)}\"/>");
        StageTemplate template = new StageTemplate("T", templateDirectory, Collections.singletonList(
                new TemplateAction("request", values("type", "assign", "name", "request",
                        "expression", "&{./request.xml}"), Version.TEMPLATE_SCHEMA)), Version.TEMPLATE_SCHEMA,
                templateDirectory.resolve("template.yaml"));
        FileExpressionResolver.FileExpressionSnapshot accepted = new FileExpressionResolver(project)
                .snapshotFor(template, null);
        byte[] encoded = accepted.serialize();

        Path workerRoot = Files.createDirectories(project.resolveSibling("worker-numeric-plan-" + System.nanoTime()));
        Path workerDirectory = Files.createDirectories(workerRoot.resolve("templates/T"));
        Files.copy(source, workerDirectory.resolve("request.xml"));
        FileExpressionResolver.FileExpressionSnapshot restored = FileExpressionResolver.FileExpressionSnapshot.restore(workerRoot, encoded);
        final List<BigDecimal> received = new ArrayList<BigDecimal>();
        FileExpressionResolver.Runtime numericRuntime = new FileExpressionResolver.Runtime() {
            @Override public Object context(String path, boolean optional) { throw new AssertionError(path); }
            @Override public Object call(String name, Map<String, Object> arguments) {
                assertEquals("probe", name);
                Object value = arguments.get("arg0");
                assertTrue(value instanceof BigDecimal, String.valueOf(value));
                received.add((BigDecimal) value);
                return value;
            }
            @Override public String interpolate(String value) { return value; }
            @Override public boolean hasContext(String path) { return false; }
            @Override public String file(String path) { throw new AssertionError(path); }
        };
        try (AutoCloseable ignored = FileExpressionResolver.registerApprovedSnapshot(workerRoot, restored)) {
            String rendered = new FileExpressionResolver(workerRoot).evaluate("./request.xml", workerDirectory, numericRuntime);
            assertEquals("<request integer=\"6\" decimal=\"1.25\" negative=\"-2\" large=\"123456789012345678901234567890\"/>", rendered);
            assertEquals(Arrays.asList(new BigDecimal("6"), new BigDecimal("1.25"), new BigDecimal("-2"),
                    new BigDecimal("123456789012345678901234567890")), received);
        } finally {
            try (java.util.stream.Stream<Path> paths = Files.walk(workerRoot)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try { Files.deleteIfExists(path); } catch (Exception ignored) { }
                });
            }
        }
    }

    @Test void approvedReferenceMetadataRebuildsNumericLiteralPlansWithoutJavaAstBytes() throws Exception {
        Path templateDirectory = project.resolve("flows/CTI_HK");
        Files.createDirectories(templateDirectory);
        write("flows/CTI_HK/Pacs008.xml",
                "ts=#{systimestamp('yyyyMMddHHmmss')}#{seq.next(6)}|n=#{str.concat(a=-12.5)}|big=#{str.concat(a=100000000000000000000)}");
        StageTemplate template = new StageTemplate("sendPacs008", templateDirectory, Collections.singletonList(
                new TemplateAction("call", values("type", "assign", "name", "payload",
                        "expression", "&{./Pacs008.xml}"), Version.TEMPLATE_SCHEMA)), Version.TEMPLATE_SCHEMA,
                templateDirectory.resolve("template.yaml"));
        FileExpressionResolver.FileExpressionSnapshot accepted = new FileExpressionResolver(project).snapshotFor(template, null);
        byte[] metadata = accepted.encodeApprovedReferences();
        assertTrue(FileExpressionResolver.FileExpressionSnapshot.looksLikeApprovedReferences(metadata));
        assertEquals(FileExpressionResolver.APPROVED_REFS_FORMAT,
                FileExpressionResolver.FileExpressionSnapshot.payloadFormat(metadata));
        String json = new String(metadata, StandardCharsets.UTF_8);
        assertTrue(json.contains(FileExpressionResolver.APPROVED_REFS_SCHEMA));
        assertFalse(json.contains("java.math.BigDecimal"));
        assertFalse(json.contains("PortablePlan"));

        Path workerRoot = Files.createDirectories(project.resolveSibling("worker-refs-" + System.nanoTime()));
        Path workerDirectory = Files.createDirectories(workerRoot.resolve("flows/CTI_HK"));
        Files.copy(project.resolve("flows/CTI_HK/Pacs008.xml"), workerDirectory.resolve("Pacs008.xml"));
        FileExpressionResolver.FileExpressionSnapshot rebuilt =
                FileExpressionResolver.FileExpressionSnapshot.open(workerRoot, metadata);
        assertEquals(accepted.size(), rebuilt.size());
        assertEquals(accepted.dependencies().get(0).logicalPath(), rebuilt.dependencies().get(0).logicalPath());
        assertEquals(accepted.dependencies().get(0).sourceFingerprint(),
                rebuilt.dependencies().get(0).sourceFingerprint());
        assertEquals(1, rebuilt.references().size());
        assertTrue(rebuilt.references().get(0).callSite().contains("actions[call]"),
                rebuilt.references().get(0).callSite());

        SeqRuntime seq = new SeqRuntime();
        try (AutoCloseable ignored = FileExpressionResolver.registerApprovedSnapshot(workerRoot, rebuilt)) {
            FileExpressionResolver workerResolver = new FileExpressionResolver(workerRoot);
            String rendered = workerResolver.evaluate("./Pacs008.xml", workerDirectory, seq);
            assertTrue(rendered.startsWith("ts="), rendered);
            assertTrue(rendered.contains("|n=-12.5|"), rendered);
            assertTrue(rendered.contains("|big=100000000000000000000"), rendered);
            assertEquals(0L, workerResolver.stats().compiled(), "Approved snapshot must not recompile during LOAD evaluation");
            assertEquals(1L, workerResolver.stats().evaluations());
        } finally {
            try (java.util.stream.Stream<Path> paths = Files.walk(workerRoot)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try { Files.deleteIfExists(path); } catch (Exception ignored) { }
                });
            }
        }
    }

    @Test void portableSnapshotStillRejectsClassesOutsideItsNarrowAllowlist() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream output = new ObjectOutputStream(bytes)) {
            output.writeObject(new ArrayList<Object>(Collections.<Object>singletonList(new java.io.File("outside.txt"))));
        }

        FileExpressionResolver.FileExpressionPlanException rejected = assertThrows(
                FileExpressionResolver.FileExpressionPlanException.class,
                () -> FileExpressionResolver.FileExpressionSnapshot.open(project, bytes.toByteArray()));
        assertEquals("ATT-FILE-PLAN-LEGACY-UNSUPPORTED", rejected.code);
        assertTrue(rejected.getCause() instanceof InvalidClassException, String.valueOf(rejected.getCause()));
        assertTrue(rejected.getCause().getMessage().contains("java.io.File"), rejected.getCause().getMessage());
    }

    @Test void approvedReferenceRebuildRejectsFingerprintMismatchWithTypedDiagnostic() throws Exception {
        Path templateDirectory = project.resolve("templates/T");
        Files.createDirectories(templateDirectory);
        write("templates/T/request.txt", "before");
        StageTemplate template = new StageTemplate("T", templateDirectory, Collections.singletonList(
                new TemplateAction("request", values("type", "assign", "name", "request",
                        "expression", "&{./request.txt}"), Version.TEMPLATE_SCHEMA)), Version.TEMPLATE_SCHEMA,
                templateDirectory.resolve("template.yaml"));
        byte[] metadata = new FileExpressionResolver(project).snapshotFor(template, null).encodeApprovedReferences();
        Path workerRoot = Files.createDirectories(project.resolveSibling("worker-mismatch-" + System.nanoTime()));
        Path workerDirectory = Files.createDirectories(workerRoot.resolve("templates/T"));
        Files.write(workerDirectory.resolve("request.txt"), "tampered".getBytes(StandardCharsets.UTF_8));
        try {
            FileExpressionResolver.FileExpressionPlanException failure = assertThrows(
                    FileExpressionResolver.FileExpressionPlanException.class,
                    () -> FileExpressionResolver.FileExpressionSnapshot.open(workerRoot, metadata));
            assertEquals("ATT-FILE-PLAN-SOURCE-INTEGRITY", failure.code);
            assertEquals("FILE_PLAN_REBUILD", failure.stage);
            assertEquals("templates/T/request.txt", failure.logicalPath);
            assertTrue(failure.callSite != null && failure.callSite.contains("actions[request]"),
                    String.valueOf(failure.callSite));
        } finally {
            try (java.util.stream.Stream<Path> paths = Files.walk(workerRoot)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try { Files.deleteIfExists(path); } catch (Exception ignored) { }
                });
            }
        }
    }

    @Test void approvedReferenceMetadataPreservesEmptyPackageRootSourceDirectory() throws Exception {
        write("root-body.txt", "root-owned");
        StageTemplate template = new StageTemplate("Root", project, Collections.singletonList(
                new TemplateAction("body", values("type", "assign", "name", "body",
                        "expression", "&{./root-body.txt}"), Version.TEMPLATE_SCHEMA)), Version.TEMPLATE_SCHEMA,
                project.resolve("template.yaml"));
        FileExpressionResolver.FileExpressionSnapshot accepted = new FileExpressionResolver(project).snapshotFor(template, null);
        assertEquals("", accepted.dependencies().get(0).sourceDirectory());
        byte[] metadata = accepted.encodeApprovedReferences();
        String json = new String(metadata, StandardCharsets.UTF_8);
        assertTrue(json.contains("\"sourceDirectory\":\"\""), json);
        FileExpressionResolver.FileExpressionSnapshot rebuilt =
                FileExpressionResolver.FileExpressionSnapshot.open(project, metadata);
        assertEquals(1, rebuilt.size());
        assertEquals("", rebuilt.dependencies().get(0).sourceDirectory());
        assertEquals("root-body.txt", rebuilt.dependencies().get(0).logicalPath());
    }

    @Test void approvedReferenceRebuildRequiresTrustedExactEngineIdentityMatch() throws Exception {
        write("templates/T/request.txt", "identity");
        Path templateDirectory = project.resolve("templates/T");
        Files.createDirectories(templateDirectory);
        StageTemplate template = new StageTemplate("T", templateDirectory, Collections.singletonList(
                new TemplateAction("request", values("type", "log", "message", "&{./request.txt}"),
                        Version.TEMPLATE_SCHEMA)), Version.TEMPLATE_SCHEMA,
                templateDirectory.resolve("template.yaml"));
        byte[] metadata;
        try (AutoCloseable ignored = FileExpressionResolver.withApprovedRefsEngineIdentity(Version.PRODUCT, "encode-build-commit")) {
            metadata = new FileExpressionResolver(project).snapshotFor(template, null).encodeApprovedReferences();
        }
        FileExpressionResolver.FileExpressionPlanException mismatched = assertThrows(
                FileExpressionResolver.FileExpressionPlanException.class,
                () -> FileExpressionResolver.FileExpressionSnapshot.open(project, metadata));
        assertEquals("ATT-FILE-PLAN-ENGINE-INCOMPATIBLE", mismatched.code);
        try (AutoCloseable ignored = FileExpressionResolver.withApprovedRefsEngineIdentity(Version.PRODUCT, "other-build-commit")) {
            FileExpressionResolver.FileExpressionPlanException other = assertThrows(
                    FileExpressionResolver.FileExpressionPlanException.class,
                    () -> FileExpressionResolver.FileExpressionSnapshot.open(project, metadata));
            assertEquals("ATT-FILE-PLAN-ENGINE-INCOMPATIBLE", other.code);
        }
        try (AutoCloseable ignored = FileExpressionResolver.withApprovedRefsEngineIdentity(Version.PRODUCT, "unknown")) {
            FileExpressionResolver.FileExpressionPlanException bothUnknown = assertThrows(
                    FileExpressionResolver.FileExpressionPlanException.class,
                    () -> FileExpressionResolver.FileExpressionSnapshot.open(project, metadata));
            assertEquals("ATT-FILE-PLAN-ENGINE-INCOMPATIBLE", bothUnknown.code);
            FileExpressionResolver.FileExpressionPlanException encodeUnknown = assertThrows(
                    FileExpressionResolver.FileExpressionPlanException.class,
                    () -> new FileExpressionResolver(project).snapshotFor(template, null).encodeApprovedReferences());
            assertEquals("ATT-FILE-PLAN-ENGINE-INCOMPATIBLE", encodeUnknown.code);
        }
        try (AutoCloseable ignored = FileExpressionResolver.withApprovedRefsEngineIdentity(Version.PRODUCT, "encode-build-commit")) {
            assertEquals(1, FileExpressionResolver.FileExpressionSnapshot.open(project, metadata).size());
        }
        byte[] digestMetadata = new FileExpressionResolver(project).snapshotFor(template, null).encodeApprovedReferences();
        String digestJson = new String(digestMetadata, StandardCharsets.UTF_8);
        assertTrue(digestJson.contains("\"engineGitCommit\":\"digest:")
                || !digestJson.contains("\"engineGitCommit\":\"unknown\""), digestJson);
        assertEquals(1, FileExpressionResolver.FileExpressionSnapshot.open(project, digestMetadata).size());
        String missingCommit = new String(metadata, StandardCharsets.UTF_8)
                .replaceFirst("\"engineGitCommit\"\\s*:\\s*\"[^\"]*\"\\s*,", "");
        FileExpressionResolver.FileExpressionPlanException missing = assertThrows(
                FileExpressionResolver.FileExpressionPlanException.class,
                () -> FileExpressionResolver.FileExpressionSnapshot.open(project,
                        missingCommit.getBytes(StandardCharsets.UTF_8)));
        assertEquals("ATT-FILE-PLAN-METADATA-INVALID", missing.code);
    }

    @Test void compilerCompatibilityDigestMatchesAcrossJarAndExplodedClassTrees() throws Exception {
        Path classes = project.resolve("engine-classes");
        Path nested = classes.resolve("att/template");
        Files.createDirectories(nested);
        Files.write(nested.resolve("Sample.class"), "class-bytes".getBytes(StandardCharsets.UTF_8));
        Files.write(classes.resolve("att-build.properties"), "git.commit=unknown\n".getBytes(StandardCharsets.UTF_8));
        Files.write(classes.resolve("notes.txt"), "ignored".getBytes(StandardCharsets.UTF_8));
        Path jar = project.resolve("engine.jar");
        try (OutputStream file = Files.newOutputStream(jar); JarOutputStream packed = new JarOutputStream(file)) {
            packed.putNextEntry(new JarEntry("att/template/Sample.class"));
            packed.write("class-bytes".getBytes(StandardCharsets.UTF_8));
            packed.closeEntry();
            packed.putNextEntry(new JarEntry("att-build.properties"));
            packed.write("git.commit=unknown\n".getBytes(StandardCharsets.UTF_8));
            packed.closeEntry();
            packed.putNextEntry(new JarEntry("notes.txt"));
            packed.write("ignored".getBytes(StandardCharsets.UTF_8));
            packed.closeEntry();
        }
        MessageDigest fromTree = MessageDigest.getInstance("SHA-256");
        MessageDigest fromJar = MessageDigest.getInstance("SHA-256");
        FileExpressionResolver.updateDigestFromEngineArtifact(fromTree, classes);
        FileExpressionResolver.updateDigestFromEngineArtifact(fromJar, jar);
        byte[] treeDigest = fromTree.digest();
        byte[] jarDigest = fromJar.digest();
        assertEquals(hexDigest(treeDigest), hexDigest(jarDigest));
        Path otherJar = project.resolve("engine-other-path.jar");
        Files.copy(jar, otherJar);
        MessageDigest relocated = MessageDigest.getInstance("SHA-256");
        FileExpressionResolver.updateDigestFromEngineArtifact(relocated, otherJar);
        assertEquals(hexDigest(jarDigest), hexDigest(relocated.digest()),
                "Absolute jar install path must not change the Engine compatibility digest");
    }

    @Test void compilerCompatibilityDigestResolvesNestedWarJarUrlsWithoutWarProvider() throws Exception {
        Path engineJar = project.resolve("att-engine.jar");
        try (OutputStream file = Files.newOutputStream(engineJar); JarOutputStream packed = new JarOutputStream(file)) {
            packed.putNextEntry(new JarEntry("att/template/Sample.class"));
            packed.write("class-bytes".getBytes(StandardCharsets.UTF_8));
            packed.closeEntry();
            packed.putNextEntry(new JarEntry("att-build.properties"));
            packed.write("git.commit=unknown\n".getBytes(StandardCharsets.UTF_8));
            packed.closeEntry();
        }
        Path war = project.resolve("att-server.war");
        try (OutputStream file = Files.newOutputStream(war); JarOutputStream packed = new JarOutputStream(file)) {
            packed.putNextEntry(new JarEntry("WEB-INF/lib/att-engine.jar"));
            packed.write(Files.readAllBytes(engineJar));
            packed.closeEntry();
        }
        MessageDigest fromFile = MessageDigest.getInstance("SHA-256");
        MessageDigest fromWarStar = MessageDigest.getInstance("SHA-256");
        MessageDigest fromWarCaret = MessageDigest.getInstance("SHA-256");
        FileExpressionResolver.updateDigestFromEngineArtifact(fromFile, engineJar);
        FileExpressionResolver.updateDigestFromCodeSourceLocation(fromWarStar,
                nestedWarUrl(war, "*/WEB-INF/lib/att-engine.jar"));
        FileExpressionResolver.updateDigestFromCodeSourceLocation(fromWarCaret,
                nestedWarUrl(war, "^/WEB-INF/lib/att-engine.jar"));
        String expected = hexDigest(fromFile.digest());
        assertEquals(expected, hexDigest(fromWarStar.digest()),
                "Tomcat war:*/ nested Engine jars must match the standalone jar digest");
        assertEquals(expected, hexDigest(fromWarCaret.digest()),
                "Tomcat war:^/ nested Engine jars must match the standalone jar digest");
    }

    private static java.net.URL nestedWarUrl(Path war, String separatorAndEntry) throws Exception {
        return new java.net.URL("war", "", -1, war.toUri() + separatorAndEntry, new java.net.URLStreamHandler() {
            @Override protected java.net.URLConnection openConnection(java.net.URL url) {
                throw new UnsupportedOperationException("test war URL is parse-only");
            }
        });
    }

    private static String hexDigest(byte[] value) {
        StringBuilder result = new StringBuilder(value.length * 2);
        for (byte item : value) result.append(String.format("%02x", item & 255));
        return result.toString();
    }

    @Test void approvedReferenceMergeAndEncodeAreIdempotentForDuplicateCallSiteEdges() throws Exception {
        write("templates/T/request.txt", "shared");
        Path templateDirectory = project.resolve("templates/T");
        Files.createDirectories(templateDirectory);
        StageTemplate template = new StageTemplate("T", templateDirectory, Collections.singletonList(
                new TemplateAction("request", values("type", "assign", "name", "request",
                        "expression", "&{./request.txt}"), Version.TEMPLATE_SCHEMA)), Version.TEMPLATE_SCHEMA,
                templateDirectory.resolve("template.yaml"));
        FileExpressionResolver.FileExpressionSnapshot snapshot =
                new FileExpressionResolver(project).snapshotFor(template, null);
        FileExpressionResolver.FileExpressionSnapshot merged =
                FileExpressionResolver.FileExpressionSnapshot.merge(project, Arrays.asList(snapshot, snapshot));
        assertEquals(1, merged.references().size());
        byte[] metadata = merged.encodeApprovedReferences();
        assertEquals(1, FileExpressionResolver.FileExpressionSnapshot.open(project, metadata).size());
        assertEquals(1, FileExpressionResolver.FileExpressionSnapshot.open(project, metadata).references().size());
    }

    @Test void approvedReferenceRebuildClassifiesMissingSourceAsIoWithCallSite() throws Exception {
        write("templates/T/request.txt", "present");
        Path templateDirectory = project.resolve("templates/T");
        Files.createDirectories(templateDirectory);
        StageTemplate template = new StageTemplate("T", templateDirectory, Collections.singletonList(
                new TemplateAction("request", values("type", "assign", "name", "request",
                        "expression", "&{./request.txt}"), Version.TEMPLATE_SCHEMA)), Version.TEMPLATE_SCHEMA,
                templateDirectory.resolve("template.yaml"));
        byte[] metadata = new FileExpressionResolver(project).snapshotFor(template, null).encodeApprovedReferences();
        Path workerRoot = Files.createDirectories(project.resolveSibling("worker-missing-" + System.nanoTime()));
        Files.createDirectories(workerRoot.resolve("templates/T"));
        try {
            FileExpressionResolver.FileExpressionPlanException failure = assertThrows(
                    FileExpressionResolver.FileExpressionPlanException.class,
                    () -> FileExpressionResolver.FileExpressionSnapshot.open(workerRoot, metadata));
            assertEquals("ATT-FILE-PLAN-IO", failure.code);
            assertTrue(failure.callSite != null && failure.callSite.contains("actions[request]"),
                    String.valueOf(failure.callSite));
        } finally {
            try (java.util.stream.Stream<Path> paths = Files.walk(workerRoot)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try { Files.deleteIfExists(path); } catch (Exception ignored) { }
                });
            }
        }
    }

    @Test void openDualReadsLegacyAstPayloadsAndApprovedReferenceMetadata() throws Exception {
        Path templateDirectory = project.resolve("templates/T");
        Files.createDirectories(templateDirectory);
        write("templates/T/request.txt", "legacy-or-refs");
        StageTemplate template = new StageTemplate("T", templateDirectory, Collections.singletonList(
                new TemplateAction("request", values("type", "log", "message", "&{./request.txt}"),
                        Version.TEMPLATE_SCHEMA)), Version.TEMPLATE_SCHEMA,
                templateDirectory.resolve("template.yaml"));
        FileExpressionResolver.FileExpressionSnapshot accepted = new FileExpressionResolver(project).snapshotFor(template, null);
        byte[] legacy = accepted.serialize();
        byte[] refs = accepted.encodeApprovedReferences();
        assertFalse(FileExpressionResolver.FileExpressionSnapshot.looksLikeApprovedReferences(legacy));
        assertTrue(FileExpressionResolver.FileExpressionSnapshot.looksLikeLegacyAst(legacy));
        assertEquals(FileExpressionResolver.LEGACY_AST_FORMAT,
                FileExpressionResolver.FileExpressionSnapshot.payloadFormat(legacy));
        assertTrue(FileExpressionResolver.FileExpressionSnapshot.looksLikeApprovedReferences(refs));
        assertFalse(FileExpressionResolver.FileExpressionSnapshot.looksLikeLegacyAst(refs));
        assertEquals(FileExpressionResolver.APPROVED_REFS_FORMAT,
                FileExpressionResolver.FileExpressionSnapshot.payloadFormat(refs));
        assertEquals(1, FileExpressionResolver.FileExpressionSnapshot.open(project, legacy).size());
        assertEquals(1, FileExpressionResolver.FileExpressionSnapshot.open(project, refs).size());
    }

    @Test void openRejectsUnknownPayloadFormatAndTrailingTokens() throws Exception {
        write("templates/T/request.txt", "contract");
        Path templateDirectory = project.resolve("templates/T");
        Files.createDirectories(templateDirectory);
        StageTemplate template = new StageTemplate("T", templateDirectory, Collections.singletonList(
                new TemplateAction("request", values("type", "log", "message", "&{./request.txt}"),
                        Version.TEMPLATE_SCHEMA)), Version.TEMPLATE_SCHEMA,
                templateDirectory.resolve("template.yaml"));
        byte[] refs = new FileExpressionResolver(project).snapshotFor(template, null).encodeApprovedReferences();
        byte[] garbage = "not-json-and-not-java-stream".getBytes(StandardCharsets.UTF_8);
        assertEquals(FileExpressionResolver.UNKNOWN_PAYLOAD_FORMAT,
                FileExpressionResolver.FileExpressionSnapshot.payloadFormat(garbage));
        FileExpressionResolver.FileExpressionPlanException unknown = assertThrows(
                FileExpressionResolver.FileExpressionPlanException.class,
                () -> FileExpressionResolver.FileExpressionSnapshot.open(project, garbage));
        assertEquals("ATT-FILE-PLAN-METADATA-INVALID", unknown.code);
        assertEquals("FILE_PLAN_OPEN", unknown.stage);

        byte[] trailing = (new String(refs, StandardCharsets.UTF_8) + "\n{\"extra\":true}")
                .getBytes(StandardCharsets.UTF_8);
        FileExpressionResolver.FileExpressionPlanException trailingTokens = assertThrows(
                FileExpressionResolver.FileExpressionPlanException.class,
                () -> FileExpressionResolver.FileExpressionSnapshot.open(project, trailing));
        assertEquals("ATT-FILE-PLAN-METADATA-INVALID", trailingTokens.code);

        String withExtraProperty = new String(refs, StandardCharsets.UTF_8)
                .replaceFirst("\\{", "{\"unexpected\":true,");
        FileExpressionResolver.FileExpressionPlanException extra = assertThrows(
                FileExpressionResolver.FileExpressionPlanException.class,
                () -> FileExpressionResolver.FileExpressionSnapshot.open(project,
                        withExtraProperty.getBytes(StandardCharsets.UTF_8)));
        assertEquals("ATT-FILE-PLAN-METADATA-INVALID", extra.code);
    }

    @Test void directFlowLoadSnapshotTraversesTheActualFlowBehindItsSyntheticWrapper() throws Exception {
        att.TestSchemas.install(project);
        Path flowDirectory = project.resolve("templates/flows/mqtest");
        Files.createDirectories(flowDirectory);
        Path source = write("templates/flows/mqtest/AFT19222.xml", "before-load");
        Files.write(flowDirectory.resolve("flow.yaml"), ("schemaVersion: att-flow/v3.4\n"
                + "id: mqtest.v1\nname: MQ Test\ndescription: MQ Test Flow\nactions:\n"
                + "  request: {type: assign, name: request, expression: '&{./AFT19222.xml}'}\n")
                .getBytes(StandardCharsets.UTF_8));
        att.flow.FlowRegistry flows = new att.flow.FlowRegistry(project, project.resolve("templates"), false);
        Map<String, Object> wrapperAction = values("type", "flow", "use", "mqtest.v1");
        StageTemplate wrapper = new StageTemplate("MQ Test", flowDirectory,
                Collections.singletonList(new TemplateAction("loadFlow", wrapperAction, Version.TEMPLATE_SCHEMA)),
                Version.TEMPLATE_SCHEMA, flowDirectory.resolve("flow.yaml"));

        FileExpressionResolver.FileExpressionSnapshot snapshot = new FileExpressionResolver(project)
                .snapshotForLoadFlow(wrapper, flows, "mqtest.v1");
        assertEquals(1, snapshot.size());
        Files.write(source, "after-load".getBytes(StandardCharsets.UTF_8));
        FileExpressionResolver frozen = new FileExpressionResolver(project, snapshot);
        assertEquals("before-load", frozen.evaluate("./AFT19222.xml", flowDirectory,
                runtime(Collections.<String, Object>emptyMap())));
    }

    @Test void runtimeStringsNeverBecomeFileLocatorsInRunDebugOrLoad() throws Exception {
        write("templates/T/private.txt", "private-content");
        write("templates/T/request.txt", "${EXEC.INPUT.value}");
        Path directory = project.resolve("templates/T");
        CaseRuntimeContext context = new CaseRuntimeContext(
                new TestCase(2, "suite", "sheet", "TC1", Collections.<String>emptyList(),
                        Collections.<String, Object>emptyMap(), Collections.emptyMap(), null),
                project, "RUN-1", project, project.resolve("case.log"));
        context.beginStage(new att.core.StageCaseData("invoke", "T",
                Collections.<String, Object>singletonMap("value", "&{templates/T/private.txt}")), "T", directory);
        att.config.ToolConfig tool = new att.config.ToolConfig("literal", "literal", "", "Literal", "",
                Collections.<String>emptyList(), "#{str.concat(a=${TOOL.input.value})}",
                Collections.<String>emptyList(), "",
                Collections.singletonMap("value", new att.config.ToolArgumentConfig("value", "", "", true, "")), null, null);
        att.config.FrameworkConfig config = new att.config.FrameworkConfig(project, project, project, "SIT", 1000,
                project, Collections.singletonMap("literal", tool), null, null);
        att.exec.ToolInvoker invoker = new att.exec.ToolInvoker(project, config);
        StageTemplate template = new StageTemplate("T", directory, Collections.singletonList(
                new TemplateAction("request", values("type", "assign", "name", "request",
                        "expression", "&{./request.txt}"), Version.TEMPLATE_SCHEMA)), Version.TEMPLATE_SCHEMA);
        FileExpressionResolver.FileExpressionSnapshot snapshot = new FileExpressionResolver(project).snapshotFor(template, null);
        UnifiedTemplateEngine[] engines = {new UnifiedTemplateEngine(invoker), new UnifiedTemplateEngine(invoker),
                UnifiedTemplateEngine.withFileSnapshot(invoker, null, null, null, new DefaultBuiltInProvider(), snapshot)};
        for (UnifiedTemplateEngine engine : engines) {
            try (UnifiedTemplateEngine.SourceScope ignored = engine.pushSourceDirectory(directory)) {
                assertEquals("prefix &{templates/T/private.txt}", engine.render("prefix ${EXEC.INPUT.value}", context, null));
                assertEquals("&{templates/T/private.txt}", engine.evaluate("${EXEC.INPUT.value}", context, null));
                assertEquals("prefix &{templates/T/private.txt}",
                        engine.render("prefix #{literal(value=${EXEC.INPUT.value})}", context, null));
                assertEquals("&{templates/T/private.txt}",
                        engine.evaluate("#{str.concat(a='${EXEC.INPUT.value}')}", context, null));
                assertEquals("prefix &{templates/T/private.txt}", engine.render("prefix &{./request.txt}", context, null));
            }
        }
        assertEquals(1, snapshot.size());
        assertEquals("private-content", UnifiedTemplateEngine.forProject(project)
                .evaluate("&{templates/T/private.txt}", context, null));
    }

    @Test void nestedFileLocatorsAreRejectedInRunDebugAndLoadIncludingCallArguments() throws Exception {
        Path directory = project.resolve("templates/T");
        write("templates/T/part.txt", "part");
        String[] contents = {"&{./part.txt}", "#{str.concat(a=&{./part.txt})}"};
        for (int index = 0; index < contents.length; index++) {
            String file = "nested" + index + ".txt";
            write("templates/T/" + file, contents[index]);
            StageTemplate template = new StageTemplate("T", directory, Collections.singletonList(
                    new TemplateAction("nested", values("type", "assign", "name", "nested",
                            "expression", "&{" + file + "}"), Version.TEMPLATE_SCHEMA)), Version.TEMPLATE_SCHEMA);
            for (int mode = 0; mode < 2; mode++) {
                FileExpressionResolver resolver = new FileExpressionResolver(project);
                IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                        () -> resolver.evaluate("./" + file, directory, runtime(Collections.<String, Object>emptyMap())));
                assertTrue(error.getMessage().contains("Nested file-content expressions"));
            }
            assertThrows(IllegalArgumentException.class, () -> new FileExpressionResolver(project).snapshotFor(template, null));
        }
    }

    private static Map<String, Object> values(Object... pairs) {
        Map<String, Object> values = new LinkedHashMap<String, Object>();
        for (int index = 0; index < pairs.length; index += 2) values.put(String.valueOf(pairs[index]), pairs[index + 1]);
        return values;
    }

    private Path write(String relative, String value) throws Exception {
        Path file = project.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.write(file, value.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private StageTemplate template(String name, String directory, String file) throws Exception {
        Path sourceDirectory = Files.createDirectories(project.resolve(directory));
        Path sourceFile = sourceDirectory.resolve("template.yaml");
        Files.write(sourceFile, Collections.<String>emptyList());
        return new StageTemplate(name, sourceDirectory, Collections.singletonList(new TemplateAction("read",
                values("type", "log", "message", "&{" + file + "}"), Version.TEMPLATE_SCHEMA)),
                Version.TEMPLATE_SCHEMA, sourceFile.toRealPath());
    }

    private RuntimeStub runtime(final Map<String, Object> values) {
        return new RuntimeStub(values);
    }

    private static final class RuntimeStub implements FileExpressionResolver.Runtime {
        private final Map<String, Object> values;
        private RuntimeStub(Map<String, Object> values) { this.values = values; }
        @Override public Object context(String path, boolean optional) {
            Object value = values.get(path);
            if (value == null && !optional) throw new IllegalArgumentException("missing " + path);
            return value;
        }
        @Override public Object call(String name, Map<String, Object> arguments) {
            assertEquals("upper", name);
            return String.valueOf(arguments.get("value")).toUpperCase(java.util.Locale.ROOT);
        }
        @Override public String interpolate(String value) { return value; }
        @Override public boolean hasContext(String path) { return values.containsKey(path); }
        @Override public String file(String authoredPath) { throw new UnsupportedOperationException(authoredPath); }
    }

    private static final class SeqRuntime implements FileExpressionResolver.Runtime {
        private long sequence;
        @Override public Object context(String path, boolean optional) {
            if (!optional) throw new IllegalArgumentException("missing " + path);
            return null;
        }
        @Override public Object call(String name, Map<String, Object> arguments) {
            if ("systimestamp".equals(name)) return "20261209120100";
            if ("seq.next".equals(name)) return String.format(java.util.Locale.ROOT, "%06d", ++sequence);
            if ("str.concat".equals(name)) return String.valueOf(arguments.get("a"));
            throw new IllegalArgumentException("unexpected call " + name);
        }
        @Override public String interpolate(String value) { return value; }
        @Override public boolean hasContext(String path) { return false; }
        @Override public String file(String authoredPath) { throw new UnsupportedOperationException(authoredPath); }
    }
}
