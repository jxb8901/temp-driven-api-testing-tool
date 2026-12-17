package att.server;

import att.config.FrameworkConfig;
import att.config.FrameworkConfigLoader;
import att.config.PackageConfig;
import att.exec.JobSourceInventory;
import att.server.api.WorkerRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JobOwnedPackageCaptureTest {
    @TempDir Path temp;

    @Test void fullPackageInventoryExcludesOnlyEffectiveOutputAndRetainsUnreferencedSources() throws Exception {
        Fixture fixture=fixture("output");

        JobSourceInventory.Root root=JobOwnedPackageCapture.authorizedRoot(fixture.packageRoot,
                fixture.framework,fixture.packageConfig,new WorkerRequest());
        JobSourceInventory.Manifest manifest=JobSourceInventory.inspect(Collections.singletonList(root));

        assertTrue(manifest.entries().stream().anyMatch(entry->"tools/read.txt".equals(entry.logicalPath())));
        assertTrue(manifest.entries().stream().anyMatch(entry->"unreferenced/retained.txt".equals(entry.logicalPath())));
        assertFalse(manifest.entries().stream().anyMatch(entry->entry.logicalPath().startsWith("output/")));
    }

    @Test void outputRootOverlappingDeclaredResourcesOrRequestInputsIsRejected() throws Exception {
        Fixture resourceOverlap=fixture("templates");
        assertThrows(java.io.IOException.class,()->JobOwnedPackageCapture.authorizedRoot(resourceOverlap.packageRoot,
                resourceOverlap.framework,resourceOverlap.packageConfig,new WorkerRequest()));

        Fixture requestOverlap=fixture("output");
        WorkerRequest request=new WorkerRequest();request.nativeCaseSourcePath="output/case.yaml";
        assertThrows(java.io.IOException.class,()->JobOwnedPackageCapture.authorizedRoot(requestOverlap.packageRoot,
                requestOverlap.framework,requestOverlap.packageConfig,request));
    }

    private Fixture fixture(String outputDirectory) throws Exception {
        Path packageRoot=Files.createDirectories(temp.resolve("package-"+outputDirectory));
        Files.createDirectories(packageRoot.resolve("templates"));
        Files.createDirectories(packageRoot.resolve("flows"));
        Files.createDirectories(packageRoot.resolve("testcase"));
        Files.createDirectories(packageRoot.resolve("tools"));
        Files.createDirectories(packageRoot.resolve("unreferenced"));
        Files.createDirectories(packageRoot.resolve("output"));
        Files.write(packageRoot.resolve("tools/read.txt"),"synthetic tool support file\n".getBytes(StandardCharsets.UTF_8));
        Files.write(packageRoot.resolve("unreferenced/retained.txt"),"retained\n".getBytes(StandardCharsets.UTF_8));
        Files.write(packageRoot.resolve("output/prior-run.txt"),"generated\n".getBytes(StandardCharsets.UTF_8));
        Files.write(packageRoot.resolve("package.yaml"),("schemaVersion: att-package/v2\n"
                +"resources: {templatesRoot: templates, flowRoot: flows, testcaseRoot: testcase}\n")
                .getBytes(StandardCharsets.UTF_8));

        Path runtimeRoot=Files.createDirectories(temp.resolve("runtime-"+outputDirectory));
        Path configDirectory=Files.createDirectories(runtimeRoot.resolve("config"));
        Path config=configDirectory.resolve("config.yaml");
        Files.write(config,("schemaVersion: att-config/v2.13\nenvironment: SIT\n"
                +"outputDirectory: "+outputDirectory+"\n"
                +"templates: {root: templates}\ntestcase: {root: testcase}\n")
                .getBytes(StandardCharsets.UTF_8));
        FrameworkConfig framework=new FrameworkConfigLoader().load(config,runtimeRoot,packageRoot,"SIT");
        return new Fixture(packageRoot,framework,PackageConfig.load(packageRoot));
    }

    private static final class Fixture {
        final Path packageRoot;
        final FrameworkConfig framework;
        final PackageConfig packageConfig;
        Fixture(Path packageRoot,FrameworkConfig framework,PackageConfig packageConfig) {
            this.packageRoot=packageRoot;this.framework=framework;this.packageConfig=packageConfig;
        }
    }
}
