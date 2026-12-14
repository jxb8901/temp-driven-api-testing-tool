package att.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ServerRuntimeSourceWorkbookAuthorizationTest {
    @TempDir Path temp;

    @Test void sourceWorkbookReportsUseTrustedManualJobIdentityAndTheOriginatingUser() throws Exception {
        Path allowed=Files.createDirectories(temp.resolve("packages"));
        Path shared=Files.createDirectories(allowed.resolve("shared"));
        Path admin=Files.createDirectories(allowed.resolve("admin"));
        Path runtimeConfig=Files.createDirectories(temp.resolve("runtime/config")).resolve("config.yaml");
        Files.writeString(runtimeConfig,"schemaVersion: att-config/v2.15\nenvironment: SIT\nenvironments: {SIT: {}}\n");
        Path serverConfig=temp.resolve("server.yaml");
        writeServerConfig(serverConfig,allowed,shared,admin);
        Path libs=Files.createDirectories(temp.resolve("libs"));
        for(String module:List.of("att-worker","att-engine","att-server-api","att-security"))
            ServerRuntimeTestSupport.addModuleJar(libs,module,Path.of(module+"/target/classes"));
        ServerRuntimeTestSupport.addWorkerClasspathJars(libs);

        try(var runtime=new ServerRuntime(ServerConfig.load(serverConfig),libs.toString())) {
            Map<String,Object> alice=manualJob("alice");
            assertTrue(runtime.canPublishNativeSourceWorkbook(alice),
                    "A trusted manual RUN keeps its optional report when legacy editor settings are present");
            assertTrue(runtime.canPublishNativeSourceWorkbook(manualJob("bob")),
                    "Report publication does not depend on a retired Package editor grant");

            assertTrue(runtime.withPackageSourceAuthority("alice",login->true,
                    ()->runtime.canReadNativeSourceWorkbook(alice,"alice")));
            assertFalse(runtime.withPackageSourceAuthority("bob",login->true,
                    ()->runtime.canReadNativeSourceWorkbook(alice,"bob")),
                    "A legacy editor assignment does not grant access to another user's Job artifact");
            assertFalse(runtime.withPackageSourceAuthority("alice",login->false,
                    ()->runtime.canReadNativeSourceWorkbook(alice,"alice")),
                    "The current request still requires a live authenticated USER check");

            Map<String,Object> mismatchedSubmitter=new HashMap<>(alice);
            mismatchedSubmitter.put("submittedBy","bob");
            assertFalse(runtime.canPublishNativeSourceWorkbook(mismatchedSubmitter));
            Map<String,Object> mismatchedExecutor=new HashMap<>(alice);
            mismatchedExecutor.put("executionPrincipal","bob");
            assertFalse(runtime.canPublishNativeSourceWorkbook(mismatchedExecutor));
            Map<String,Object> scheduled=new HashMap<>(alice);
            scheduled.put("submissionSource","scheduled");
            scheduled.put("originatingScheduleId","S123");
            scheduled.put("scheduleId","S123");
            assertFalse(runtime.canPublishNativeSourceWorkbook(scheduled));
            Map<String,Object> ambiguous=new HashMap<>(alice);
            ambiguous.put("triggeredBy","scheduler");
            assertFalse(runtime.canPublishNativeSourceWorkbook(ambiguous));
        }
    }

    private Map<String,Object> manualJob(String principal) {
        return Map.of("jobId","J0123456789ABCDEF","command","run","packageId","shared",
                "principal",principal,"submissionSource","manual","executionPrincipal",principal,
                "submittedBy",principal);
    }

    private static void writeServerConfig(Path serverConfig,Path allowed,Path shared,Path admin)
            throws Exception {
        Files.writeString(serverConfig,"server:\n  dataDir: "+ServerRuntimeTestSupport.yaml(serverConfig.getParent().resolve("data"))+"\n"
                +"  runtimeConfigPath: "+ServerRuntimeTestSupport.yaml(serverConfig.getParent().resolve("runtime/config/config.yaml"))+"\n"
                +"  authenticationRequired: true\n  auth: {mode: container}\n"
                +"  packageConfiguration: {sourceEditingEnabled: false}\nworkers: {}\npackages:\n"
                +"  allowedRoots: ["+ServerRuntimeTestSupport.yaml(allowed)+"]\n  entries:\n"
                +"    shared:\n      path: "+ServerRuntimeTestSupport.yaml(shared)+"\n      editors: [bob]\n"
                +"    admin:\n      path: "+ServerRuntimeTestSupport.yaml(admin)+"\n      editors: [admin]\n");
    }
}
