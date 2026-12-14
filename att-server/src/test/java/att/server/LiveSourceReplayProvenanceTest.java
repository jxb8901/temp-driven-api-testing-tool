package att.server;

import att.server.api.source.SourceManagementContracts.RevisionIdentity;
import att.server.api.source.SourceManagementContracts.RevisionKind;
import att.server.api.source.SourceManagementContracts.RevisionSet;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class LiveSourceReplayProvenanceTest {
    @TempDir Path temporary;

    @Test void acceptedJobAndScheduleIdentityUsesCapturedBytesAfterLiveSourceDiverges() throws Exception {
        List<String> packagePaths=List.of("templates/SIMPLE/template.yaml");
        List<String> configPaths=List.of("config/config.yaml");
        Path livePackage=Files.createDirectories(temporary.resolve("live-package"));
        Path liveConfig=Files.createDirectories(temporary.resolve("live-config"));
        writeSource(livePackage,liveConfig,"live bytes before capture");
        Path captured=Files.createDirectories(temporary.resolve("snapshot"));
        Path capturedPackage=Files.createDirectories(captured.resolve("package"));
        Path capturedConfig=Files.createDirectories(captured.resolve("config"));
        writeSource(capturedPackage,capturedConfig,"bytes accepted by the Worker");

        ResolvedLiveSourceContext currentContext=new ResolvedLiveSourceContext("p",livePackage,"registry-r1",7,
                liveConfig,liveConfig.resolve("config/config.yaml"),"SIT",null,"4.7.0",
                "0123456789abcdef0123456789abcdef01234567","a".repeat(64));
        RevisionIdentity registration=RevisionIdentity.of(RevisionKind.PACKAGE_REGISTRATION,"p","registry-r1");
        RevisionIdentity packageSource=RevisionIdentity.of(RevisionKind.PACKAGE_SOURCE,"p","package-r1");
        RevisionIdentity configSource=RevisionIdentity.of(RevisionKind.CONFIG_SOURCE,
                SourceRevisionDomains.CENTRAL_SCOPE_ID,"config-r1");
        RevisionIdentity environment=new RevisionIdentity(RevisionKind.ENVIRONMENT,"SIT","p","environment-r1");
        RevisionSet revisions=new RevisionSet(registration,null,null,null,configSource,null,environment,null,null,
                packageSource,null);
        Path configFile=capturedConfig.resolve("config/config.yaml");
        JobSourceClosureStore.SourceSnapshot accepted=new JobSourceClosureStore.SourceSnapshot("lease-1",revisions,
                captured,capturedPackage,capturedConfig,configFile,temporary.resolve("snapshot.zip"),"b".repeat(64),
                "config/config.yaml",List.of(),packagePaths,configPaths);
        JsonNode definition=ServerRuntime.JSON.readTree("{\"executionType\":\"run\",\"target\":{\"type\":\"template\",\"id\":\"SIMPLE\"}}");
        Clock clock=Clock.fixed(Instant.parse("2026-12-12T00:00:00Z"),ZoneOffset.UTC);
        String acceptedDigest=LiveSourceIdentity.sourceDigest("p",capturedPackage,capturedConfig,configFile,
                packagePaths,configPaths);

        LiveSourceReplayProvenance beforeDivergence=LiveSourceReplayProvenance.fromAcceptedCapture(
                currentContext,definition,"alice",accepted,packagePaths,configPaths,clock,"c".repeat(64));
        assertEquals(acceptedDigest,beforeDivergence.sourceDigest);
        assertNotEquals(LiveSourceIdentity.sourceDigest(currentContext,packagePaths,configPaths),
                beforeDivergence.sourceDigest);
        assertThrows(java.io.IOException.class,()->LiveSourceReplayProvenance.fromAcceptedCapture(
                currentContext,definition,"alice",accepted,List.of("templates/OTHER/template.yaml"),
                configPaths,clock,"c".repeat(64)),"Provenance must reject requested paths outside the accepted closure");

        writeSource(livePackage,liveConfig,"live bytes changed after capture");
        LiveSourceReplayProvenance afterDivergence=LiveSourceReplayProvenance.fromAcceptedCapture(
                currentContext,definition,"alice",accepted,packagePaths,configPaths,clock,"c".repeat(64));
        assertEquals(acceptedDigest,afterDivergence.sourceDigest,
                "Job/Schedule provenance must remain bound to accepted snapshot bytes");
        assertNotEquals(LiveSourceIdentity.sourceDigest(currentContext,packagePaths,configPaths),
                afterDivergence.sourceDigest);
    }

    private static void writeSource(Path packageRoot,Path configRoot,String body) throws Exception {
        Path template=packageRoot.resolve("templates/SIMPLE/template.yaml");
        Files.createDirectories(template.getParent());
        Files.writeString(template,"schemaVersion: att-template/v3.6\nname: SIMPLE\ndescription: "
                +body+"\nactions:\n  show: {type: log, message: safe}\n");
        Path config=configRoot.resolve("config/config.yaml");
        Files.createDirectories(config.getParent());
        Files.writeString(config,"schemaVersion: att-config/v2.15\nenvironment: SIT\n");
    }
}
