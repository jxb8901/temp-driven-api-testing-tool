package att.logging;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class OperationalLogTest {
    @TempDir Path temp;

    @Test void writesCorrelatedSecretSafeRecordsWithRotationAndPrivatePermissions() throws Exception {
        OperationalLog.Settings settings=new OperationalLog.Settings("DEBUG",1024,3,3072,1);
        Path file=Paths.get("server","server-test.log");
        OperationalLog.Sink sink=OperationalLog.openFile("server","server-test",temp,file,settings);
        try(OperationalLog.Scope ignored=OperationalLog.context(Collections.singletonMap("requestId","req-531"))) {
            for(int index=0;index<12;index++) {
                Map<String,Object> fields=new LinkedHashMap<String,Object>();
                fields.put("diagnostic","schema rejected");fields.put("apiKey","api-secret-value");
                fields.put("sourceFile","/Users/host/private/config.yaml");
                fields.put("index",index);
                sink.info("VALIDATION_FAILED","configuration rejected\nsecond line",fields);
            }
        } finally { sink.close(); }

        String latest=new String(Files.readAllBytes(temp.resolve(file)),StandardCharsets.UTF_8);
        assertTrue(latest.contains("requestId=\"req-531\""));
        assertTrue(latest.contains("[REDACTED_SECRET]"));
        assertTrue(latest.contains("$EXTERNAL/config.yaml"),latest);
        assertFalse(latest.contains("api-secret-value"));
        assertFalse(latest.contains("/Users/host/private"));
        List<Path> logs;
        try(java.util.stream.Stream<Path> paths=Files.walk(temp)) {
            logs=paths.filter(Files::isRegularFile).filter(path->path.getFileName().toString().matches("server-test\\.log(?:\\.[0-9]+)?"))
                    .collect(java.util.stream.Collectors.toList());
        }
        assertTrue(logs.size()<=3,"Rotation must cap the active log and retained rotations");
        long physicalLines=0;
        long total=0;for(Path log:logs)total+=Files.size(log);
        for(Path log:logs)for(String line:Files.readAllLines(log)) {
            physicalLines++;
            assertTrue(line.startsWith("timestamp=\""),"Every physical line must remain one complete record: "+line);
            assertTrue(line.contains("configuration rejected second line"),"Control characters must be sanitized inside the record: "+line);
        }
        assertTrue(physicalLines>0,"At least one bounded log record must be retained");
        assertTrue(total<=settings.maxTotalBytes,"Aggregate quota must cap retained log bytes");
        try {
            Set<PosixFilePermission> permissions=Files.getPosixFilePermissions(temp.resolve(file));
            assertEquals(EnumSet.of(PosixFilePermission.OWNER_READ,PosixFilePermission.OWNER_WRITE),permissions);
        } catch(UnsupportedOperationException ignored) { }
    }

    @Test void rejectsSymlinkLogFilesAndValidatesLevel() throws Exception {
        OperationalLog.Settings settings=OperationalLog.Settings.defaults();
        Path outside=Files.write(temp.resolve("outside.log"),"untouched".getBytes(StandardCharsets.UTF_8));
        Path root=Files.createDirectory(temp.resolve("logs"));
        Path link=root.resolve("server.log");Files.createSymbolicLink(link,outside);
        assertThrows(java.io.IOException.class,()->OperationalLog.openFile("server","instance",root,Paths.get("server.log"),settings));
        assertEquals("untouched",new String(Files.readAllBytes(outside),StandardCharsets.UTF_8));
        assertThrows(IllegalArgumentException.class,()->new OperationalLog.Settings("TRACE",1024,1,1024,1));
    }

    @Test void loggerLevelAndDefaultsStayStable() {
        assertEquals(java.util.logging.Level.INFO,OperationalLog.Settings.defaults().level);
        assertEquals(java.util.logging.Level.FINE,OperationalLog.parseLevel("DEBUG"));
        assertEquals(java.util.logging.Level.WARNING,OperationalLog.parseLevel("WARN"));
        assertEquals(java.util.logging.Level.SEVERE,OperationalLog.parseLevel("ERROR"));
        assertThrows(IllegalArgumentException.class,()->OperationalLog.parseLevel("TRACE"));
    }

    @Test void boundedExceptionRenderingKeepsCausesAndSuppressedFailuresWithoutSecretsOrHostPaths() throws Exception {
        Path root=Files.createDirectory(temp.resolve("exception-logs"));
        OperationalLog.Sink sink=OperationalLog.openFile("server","exception-instance",root,Paths.get("server.log"),OperationalLog.Settings.defaults());
        IllegalStateException failure=new IllegalStateException("failed at /Users/host/private/server.yaml");
        failure.initCause(new java.io.IOException("token=hidden-token"));
        failure.addSuppressed(new IllegalArgumentException("password=hidden-password"));
        sink.error("RUNTIME_FAILURE","Unexpected failure",Collections.<String,Object>emptyMap(),failure);
        sink.close();
        String log=new String(Files.readAllBytes(root.resolve("server.log")),StandardCharsets.UTF_8);
        assertTrue(log.contains("java.lang.IllegalStateException"));
        assertTrue(log.contains("Caused by: java.io.IOException"));
        assertTrue(log.contains("Suppressed: java.lang.IllegalArgumentException"));
        assertTrue(log.contains("$EXTERNAL/server.yaml"));
        assertFalse(log.contains("hidden-token"));
        assertFalse(log.contains("hidden-password"));
        assertFalse(log.contains("/Users/host/private"));
    }
}
