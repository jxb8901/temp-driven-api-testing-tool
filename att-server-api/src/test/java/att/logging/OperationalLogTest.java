package att.logging;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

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
        Path root=Files.createDirectories(temp.resolve("logs/server"));
        Path link=root.resolve("server.log");Files.createSymbolicLink(link,outside);
        assertThrows(java.io.IOException.class,()->OperationalLog.openFile("server","server",temp.resolve("logs"),Paths.get("server","server.log"),settings));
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
        Path file=Paths.get("server","exception-instance.log");
        OperationalLog.Sink sink=OperationalLog.openFile("server","exception-instance",root,file,OperationalLog.Settings.defaults());
        IllegalStateException failure=new IllegalStateException("failed at /Users/host/private/server.yaml");
        failure.initCause(new java.io.IOException("token=hidden-token"));
        failure.addSuppressed(new IllegalArgumentException("password=hidden-password"));
        sink.error("RUNTIME_FAILURE","Unexpected failure",Collections.<String,Object>emptyMap(),failure);
        sink.close();
        String log=new String(Files.readAllBytes(root.resolve(file)),StandardCharsets.UTF_8);
        assertTrue(log.contains("java.lang.IllegalStateException"));
        assertTrue(log.contains("Caused by: java.io.IOException"));
        assertTrue(log.contains("Suppressed: java.lang.IllegalArgumentException"));
        assertTrue(log.contains("$EXTERNAL/server.yaml"));
        assertFalse(log.contains("hidden-token"));
        assertFalse(log.contains("hidden-password"));
        assertFalse(log.contains("/Users/host/private"));
    }

    // ---- P1: ATT-owned namespace ----

    @Test void sharedRootIsRefusedAndSentinelsAndPermissionsAreUntouched() throws Exception {
        Path root=Files.createDirectories(temp.resolve("shared"));
        Path sentinel=Files.write(root.resolve("unrelated.log"),"do not delete".getBytes(StandardCharsets.UTF_8));
        Files.createDirectory(root.resolve("other"));
        setOld(sentinel);
        boolean posix=setPermissions(root,EnumSet.of(PosixFilePermission.OWNER_READ,PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE,PosixFilePermission.GROUP_READ,PosixFilePermission.GROUP_EXECUTE,
                PosixFilePermission.OTHERS_READ,PosixFilePermission.OTHERS_EXECUTE));

        assertThrows(IOException.class,()->OperationalLog.openFile("server","instance",root,
                Paths.get("server","instance.log"),OperationalLog.Settings.defaults()));

        assertEquals("do not delete",read(sentinel));
        assertFalse(Files.exists(root.resolve("server")),"Nothing may be created in a shared root");
        assertFalse(Files.exists(root.resolve("cli")));
        assertFalse(Files.exists(root.resolve(OperationalLog.OWNER_MARKER_NAME)));
        if(posix) assertEquals(7,Files.getPosixFilePermissions(root).size(),"Pre-existing root permissions must not be chmodded");

        // A legacy-looking root whose namespace holds a foreign log is also refused.
        Path legacy=Files.createDirectories(temp.resolve("legacy-foreign/server"));
        Path foreign=Files.write(legacy.resolve("unrelated.log"),"keep".getBytes(StandardCharsets.UTF_8));
        setOld(foreign);
        assertThrows(IOException.class,()->OperationalLog.openFile("server","instance",temp.resolve("legacy-foreign"),
                Paths.get("server","instance.log"),OperationalLog.Settings.defaults()));
        assertEquals("keep",read(foreign));
        assertFalse(Files.exists(temp.resolve("legacy-foreign").resolve(OperationalLog.OWNER_MARKER_NAME)));
    }

    @Test void retentionAndQuotaOnlyDeletePositivelyIdentifiedAttLogs() throws Exception {
        Path root=temp.resolve("owned");
        writeOwnerMarker(root);
        Path server=Files.createDirectories(root.resolve("server"));
        Path cli=Files.createDirectories(root.resolve("cli"));
        Path workers=Files.createDirectories(root.resolve("workers/execution"));
        Path other=Files.createDirectories(root.resolve("other"));
        // Sentinels: old and (for one) far larger than the whole quota. None is a
        // positively identified ATT record, so none may be deleted or counted.
        Map<Path,String> sentinels=new LinkedHashMap<Path,String>();
        sentinels.put(server.resolve("unrelated.log"),repeat("foreign server log\n",400));
        sentinels.put(cli.resolve("keep.log"),"foreign cli log");
        sentinels.put(workers.resolve("foreign.log.1"),"foreign worker rotation");
        sentinels.put(other.resolve("evil.log"),"outside the namespace");
        sentinels.put(root.resolve("top.log"),"root level");
        // A forged-looking record whose instance does not match its file name.
        sentinels.put(server.resolve("forged.log"),attRecord("server","someone-else"));
        for(Map.Entry<Path,String> sentinel:sentinels.entrySet()) {
            Files.write(sentinel.getKey(),sentinel.getValue().getBytes(StandardCharsets.UTF_8));
            setOld(sentinel.getKey());
        }
        Path outside=Files.write(temp.resolve("outside-sentinel.log"),"outside".getBytes(StandardCharsets.UTF_8));
        setOld(outside);
        try { Files.createSymbolicLink(server.resolve("link.log"),outside); }
        catch(UnsupportedOperationException|IOException ignored) { }

        Path expired=Files.write(server.resolve("old-instance.log"),
                attRecord("server","old-instance").getBytes(StandardCharsets.UTF_8));
        setOld(expired);
        Path active=Files.write(server.resolve("active-instance.log"),
                attRecord("server","active-instance").getBytes(StandardCharsets.UTF_8));
        setOld(active);
        Path activeMarker=Files.write(server.resolve("active-instance.log.active"),
                (OperationalLog.ACTIVE_MAGIC+" active-instance\n").getBytes(StandardCharsets.UTF_8));

        OperationalLog.Settings settings=new OperationalLog.Settings("INFO",1024,3,3072,1);
        try(FileChannel channel=FileChannel.open(activeMarker,StandardOpenOption.WRITE);
            FileLock ignored=channel.lock()) {
            OperationalLog.Sink sink=OperationalLog.openFile("server","quota-instance",root,
                    Paths.get("server","quota-instance.log"),settings);
            for(int index=0;index<12;index++)
                sink.info("QUOTA_TEST","record "+index+" "+repeat("x",80),Collections.<String,Object>emptyMap());
            sink.close();
            assertEquals(0L,sink.droppedRecords(),"Foreign bytes must not consume the ATT quota");
        }

        for(Map.Entry<Path,String> sentinel:sentinels.entrySet()) {
            assertTrue(Files.exists(sentinel.getKey()),"Sentinel must survive: "+sentinel.getKey());
            assertEquals(sentinel.getValue(),read(sentinel.getKey()));
        }
        assertEquals("outside",read(outside));
        assertFalse(Files.exists(expired),"Expired positively identified ATT log must be retained out");
        assertTrue(Files.exists(active),"An active ATT log must never be deleted by retention or quota");
        assertTrue(Files.exists(server.resolve("quota-instance.log")));
    }

    @Test void preExistingDirectoriesAndFilesKeepTheirPermissions() throws Exception {
        Path root=Files.createDirectories(temp.resolve("preexisting/server"));
        Path rootDir=temp.resolve("preexisting");
        writeOwnerMarker(rootDir);
        Set<PosixFilePermission> rootPermissions=EnumSet.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,PosixFilePermission.OWNER_EXECUTE,PosixFilePermission.GROUP_READ,
                PosixFilePermission.GROUP_EXECUTE,PosixFilePermission.OTHERS_READ,PosixFilePermission.OTHERS_EXECUTE);
        Set<PosixFilePermission> serverPermissions=EnumSet.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,PosixFilePermission.OWNER_EXECUTE,PosixFilePermission.GROUP_READ,
                PosixFilePermission.GROUP_EXECUTE);
        if(!setPermissions(rootDir,rootPermissions)||!setPermissions(root,serverPermissions)) return;

        OperationalLog.Sink sink=OperationalLog.openFile("server","perm-instance",rootDir,
                Paths.get("server","perm-instance.log"),OperationalLog.Settings.defaults());
        sink.info("PERM_TEST","hello",Collections.<String,Object>emptyMap());
        sink.close();

        assertEquals(rootPermissions,Files.getPosixFilePermissions(rootDir));
        assertEquals(serverPermissions,Files.getPosixFilePermissions(root));
        assertEquals(EnumSet.of(PosixFilePermission.OWNER_READ,PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(root.resolve("perm-instance.log")),
                "Only the file ATT created gets private permissions");

        // Appending to a pre-existing positively identified ATT log must not chmod it.
        Path returning=Files.write(root.resolve("returning-instance.log"),
                attRecord("server","returning-instance").getBytes(StandardCharsets.UTF_8));
        Set<PosixFilePermission> filePermissions=EnumSet.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,PosixFilePermission.GROUP_READ);
        setPermissions(returning,filePermissions);
        OperationalLog.Sink reopened=OperationalLog.openFile("server","returning-instance",rootDir,
                Paths.get("server","returning-instance.log"),OperationalLog.Settings.defaults());
        reopened.info("PERM_TEST","again",Collections.<String,Object>emptyMap());
        reopened.close();
        assertEquals(filePermissions,Files.getPosixFilePermissions(returning));
        assertTrue(read(returning).contains("again"));
    }

    @Test void legacyAttRootIsAdoptedWithoutChmodOrDeletion() throws Exception {
        Path root=temp.resolve("legacy");
        Path server=Files.createDirectories(root.resolve("server"));
        Path old=Files.write(server.resolve("old-instance.log"),
                attRecord("server","old-instance").getBytes(StandardCharsets.UTF_8));
        Path legacyLock=Files.createFile(root.resolve(OperationalLog.LEGACY_QUOTA_LOCK_NAME));
        Set<PosixFilePermission> rootPermissions=EnumSet.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,PosixFilePermission.OWNER_EXECUTE,PosixFilePermission.GROUP_READ,
                PosixFilePermission.GROUP_EXECUTE,PosixFilePermission.OTHERS_READ,PosixFilePermission.OTHERS_EXECUTE);
        boolean posix=setPermissions(root,rootPermissions);

        OperationalLog.Sink sink=OperationalLog.openFile("server","new-instance",root,
                Paths.get("server","new-instance.log"),OperationalLog.Settings.defaults());
        sink.info("LEGACY_TEST","hello",Collections.<String,Object>emptyMap());
        sink.close();

        assertTrue(Files.exists(root.resolve(OperationalLog.OWNER_MARKER_NAME)),"Adoption writes the owner marker");
        assertTrue(Files.exists(old));
        assertEquals(0L,Files.size(legacyLock),"Legacy lock file is left untouched");
        if(posix) assertEquals(rootPermissions,Files.getPosixFilePermissions(root));
    }

    @Test void unsafeRootsAndNonNamespaceFilesAreRejectedBeforeTouchingTheFilesystem() {
        Path root=temp.resolve("namespace");
        OperationalLog.Settings settings=OperationalLog.Settings.defaults();
        assertThrows(IllegalArgumentException.class,()->OperationalLog.openFile("server","instance",
                Paths.get("/"),Paths.get("server","instance.log"),settings));
        assertThrows(IllegalArgumentException.class,()->OperationalLog.openFile("server","instance",
                Paths.get(System.getProperty("user.home")),Paths.get("server","instance.log"),settings));
        for(Path relative:new Path[] {Paths.get("instance.log"),Paths.get("other","instance.log"),
                Paths.get("cli","instance.log"),Paths.get("workers","execution","instance.log"),
                Paths.get("server","instance.txt"),Paths.get("server",".hidden.log"),
                Paths.get("server","..","cli","instance.log")}) {
            assertThrows(IllegalArgumentException.class,()->OperationalLog.openFile("server","instance",
                    root,relative,settings),String.valueOf(relative));
        }
        assertThrows(IllegalArgumentException.class,()->OperationalLog.openFile("worker","instance",
                root,Paths.get("workers","..","server","instance.log"),settings));
        assertThrows(IllegalArgumentException.class,()->OperationalLog.openFile("server","other-instance",
                root,Paths.get("server","instance.log"),settings),
                "File name must be <instanceId>.log");
        assertFalse(Files.exists(root),"Rejected opens must not create the root");
    }

    // ---- P2: bounded housekeeping, drop accounting, bounded shutdown ----

    @Test void housekeepingDoesNotRunPerRecord() throws Exception {
        Path root=temp.resolve("housekeeping");
        OperationalLog.Settings settings=new OperationalLog.Settings("INFO",1024*1024,3,4*1024*1024,7);
        OperationalLog.Sink sink=OperationalLog.openFile("server","housekeeping-instance",root,
                Paths.get("server","housekeeping-instance.log"),settings);
        for(int index=0;index<50;index++)
            sink.info("HOUSEKEEPING_TEST","record "+index,Collections.<String,Object>emptyMap());
        sink.close();
        assertEquals(1L,sink.housekeepingSlicesForTest(),
                "One initial slice, then no inventory work per record");
        assertEquals(50,Files.readAllLines(root.resolve("server/housekeeping-instance.log")).size());
    }

    @Test void saturatedQueueRetainsDropCountUntilAReportIsAccepted() throws Exception {
        BlockingOutput output=new BlockingOutput();
        OperationalLog.Sink sink=new OperationalLog.Sink("server","saturation-instance",
                java.util.logging.Level.INFO,output,2,3000L);
        sink.info("TEST","A",Collections.<String,Object>emptyMap());
        assertTrue(output.awaitEntered(),"Writer must be blocked writing A");
        sink.info("TEST","B",Collections.<String,Object>emptyMap());
        sink.info("TEST","C",Collections.<String,Object>emptyMap());
        // Queue (capacity 2) is now full and the writer is blocked: D and E drop.
        // E claims the pending count from D; because E itself is not accepted, the
        // claimed count must be retained, not lost.
        sink.info("TEST","D",Collections.<String,Object>emptyMap());
        assertEquals(1L,sink.pendingDroppedRecords());
        sink.info("TEST","E",Collections.<String,Object>emptyMap());
        assertEquals(2L,sink.pendingDroppedRecords(),"Claimed drops survive a rejected report record");
        assertEquals(2L,sink.droppedRecords());

        output.release();
        output.awaitLines(3);
        sink.info("TEST","F",Collections.<String,Object>emptyMap());
        output.awaitLines(4);
        sink.close();

        List<String> lines=output.lines();
        assertTrue(lines.get(3).contains("droppedBefore=\"2\""),lines.get(3));
        assertEquals(0L,sink.pendingDroppedRecords());
        assertEquals(2L,sink.droppedRecords(),"Total stays visible after reporting");
    }

    @Test void failedWriteRecreditsTheDropCountItWasReporting() throws Exception {
        FailingOutput output=new FailingOutput(1);
        OperationalLog.Sink sink=new OperationalLog.Sink("server","failure-instance",
                java.util.logging.Level.INFO,output,8,3000L);
        sink.info("TEST","first",Collections.<String,Object>emptyMap());
        output.awaitAttempts(1);
        awaitPending(sink,1L);
        assertEquals(1L,sink.droppedRecords());
        sink.info("TEST","second",Collections.<String,Object>emptyMap());
        output.awaitLines(1);
        sink.close();
        assertTrue(output.lines().get(0).contains("droppedBefore=\"1\""),output.lines().get(0));
        assertEquals(0L,sink.pendingDroppedRecords());
        assertEquals(1L,sink.droppedRecords());
    }

    @Test void closeWithAFullQueueIsBoundedAndReportsDrops() throws Exception {
        BlockingOutput output=new BlockingOutput();
        OperationalLog.Sink sink=new OperationalLog.Sink("server","close-instance",
                java.util.logging.Level.INFO,output,2,200L);
        sink.info("TEST","A",Collections.<String,Object>emptyMap());
        assertTrue(output.awaitEntered());
        sink.info("TEST","B",Collections.<String,Object>emptyMap());
        sink.info("TEST","C",Collections.<String,Object>emptyMap());
        sink.info("TEST","D",Collections.<String,Object>emptyMap());
        sink.info("TEST","E",Collections.<String,Object>emptyMap());
        assertEquals(2L,sink.pendingDroppedRecords());

        long started=System.nanoTime();
        sink.close(); // writer is stuck in A; close must interrupt, drain and report
        long elapsedMillis=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started);
        assertTrue(elapsedMillis<5000L,"Close must be bounded, took "+elapsedMillis+"ms");

        List<String> lines=output.lines();
        assertEquals(3,lines.size(),String.valueOf(lines));
        assertTrue(lines.get(2).contains("operation=\"LOG_QUEUE_DROPPED\""),lines.get(2));
        // D and E dropped at the queue, A dropped when its write was interrupted.
        assertTrue(lines.get(2).contains("droppedRecords=3"),lines.get(2));
        assertEquals(3L,sink.droppedRecords());
        assertEquals(0L,sink.pendingDroppedRecords());

        sink.info("TEST","after close",Collections.<String,Object>emptyMap());
        assertEquals(4L,sink.droppedRecords(),"Records after close are counted, not swallowed");
        assertEquals(1L,sink.pendingDroppedRecords());
        sink.close(); // idempotent
    }

    // ---- helpers ----

    private static String attRecord(String component,String instanceId) {
        return "timestamp=\"2026-01-01T00:00:00Z\" level=\"INFO\" component=\""+component
                +"\" operation=\"TEST\" instanceId=\""+instanceId+"\" message=\"old\"\n";
    }

    private void writeOwnerMarker(Path root) throws IOException {
        Files.createDirectories(root);
        Files.write(root.resolve(OperationalLog.OWNER_MARKER_NAME),
                (OperationalLog.OWNER_MAGIC+"\n").getBytes(StandardCharsets.UTF_8));
    }

    private static void setOld(Path path) throws IOException {
        Files.setLastModifiedTime(path,FileTime.fromMillis(System.currentTimeMillis()-TimeUnit.DAYS.toMillis(30)));
    }

    private static String read(Path path) throws IOException {
        return new String(Files.readAllBytes(path),StandardCharsets.UTF_8);
    }

    private static String repeat(String value,int count) {
        StringBuilder result=new StringBuilder();
        for(int index=0;index<count;index++) result.append(value);
        return result.toString();
    }

    private static boolean setPermissions(Path path,Set<PosixFilePermission> permissions) {
        try { Files.setPosixFilePermissions(path,permissions); return true; }
        catch(UnsupportedOperationException|IOException unsupported) { return false; }
    }

    private static void awaitPending(OperationalLog.Sink sink,long expected) throws Exception {
        long deadline=System.currentTimeMillis()+5000L;
        while(sink.pendingDroppedRecords()!=expected) {
            if(System.currentTimeMillis()>deadline)
                fail("Pending drops never reached "+expected+": "+sink.pendingDroppedRecords());
            Thread.sleep(5L);
        }
    }

    /** Output whose first write blocks until released or interrupted. */
    private static final class BlockingOutput implements OperationalLog.Output {
        private final List<String> lines=new ArrayList<String>();
        private final CountDownLatch entered=new CountDownLatch(1);
        private final CountDownLatch release=new CountDownLatch(1);
        private volatile boolean blocking=true;

        @Override public void write(String line) throws IOException {
            if(blocking) {
                entered.countDown();
                try { release.await(); }
                catch(InterruptedException interrupted) {
                    blocking=false;
                    throw new IOException("interrupted while blocked");
                }
                blocking=false;
            }
            synchronized(lines) { lines.add(line); lines.notifyAll(); }
        }
        boolean awaitEntered() throws InterruptedException { return entered.await(5,TimeUnit.SECONDS); }
        void release() { release.countDown(); }
        void awaitLines(int expected) throws InterruptedException {
            long deadline=System.currentTimeMillis()+5000L;
            synchronized(lines) {
                while(lines.size()<expected) {
                    long remaining=deadline-System.currentTimeMillis();
                    if(remaining<=0) fail("Only "+lines.size()+" lines written: "+lines);
                    lines.wait(remaining);
                }
            }
        }
        List<String> lines() { synchronized(lines) { return new ArrayList<String>(lines); } }
        @Override public void close() { }
    }

    /** Output that fails its first {@code failures} writes, then succeeds. */
    private static final class FailingOutput implements OperationalLog.Output {
        private final List<String> lines=new ArrayList<String>();
        private int failuresRemaining;
        private int attempts;
        FailingOutput(int failures) { this.failuresRemaining=failures; }

        @Override public synchronized void write(String line) throws IOException {
            attempts++;
            notifyAll();
            if(failuresRemaining>0) {
                failuresRemaining--;
                throw new IOException("simulated write failure");
            }
            lines.add(line);
            notifyAll();
        }
        synchronized void awaitAttempts(int expected) throws InterruptedException {
            long deadline=System.currentTimeMillis()+5000L;
            while(attempts<expected) {
                long remaining=deadline-System.currentTimeMillis();
                if(remaining<=0) fail("Only "+attempts+" write attempts");
                wait(remaining);
            }
        }
        synchronized void awaitLines(int expected) throws InterruptedException {
            long deadline=System.currentTimeMillis()+5000L;
            while(lines.size()<expected) {
                long remaining=deadline-System.currentTimeMillis();
                if(remaining<=0) fail("Only "+lines.size()+" lines written: "+lines);
                wait(remaining);
            }
        }
        synchronized List<String> lines() { return new ArrayList<String>(lines); }
        @Override public void close() { }
    }
    @Test void relayPreservesWorkerErrorLevelCorrelationAndNestedExceptionAcrossThresholds() throws Exception {
        Path root=Files.createDirectory(temp.resolve("relay-logs"));
        OperationalLog.Sink worker=OperationalLog.openFile("worker","worker-1",root,Paths.get("workers","inspection","worker-1.log"),
                new OperationalLog.Settings("DEBUG",1048576,3,3145728,1),"inspection","4.2.11","abc123");
        Map<String,Object> fields=new LinkedHashMap<String,Object>();
        fields.put("requestId","req-531");fields.put("inspectionId","insp-531");fields.put("jobId","job-531");
        fields.put("packageId","p");fields.put("code","ATT-PKG-001");fields.put("diagnosticCode","ATT-PKG-001");
        fields.put("summary","Schema version is not registered");
        fields.put("detail","schemaVersion=att-config/v2.14 "+filled('d',600)+" detail-end");
        fields.put("suggestion","Use a schemaVersion registered by this ATT package.");
        IllegalStateException failure=new IllegalStateException("outer failure "+filled('o',300),
                new java.io.IOException("nested cause "+filled('n',600)+" nested-end"));
        worker.info("WORKER_REQUEST_START","Worker request accepted",fields);
        worker.warn("WORKER_REQUEST_REJECTED","Worker request was rejected",fields);
        worker.error("WORKER_REQUEST_FAILED","Worker request failed",fields,failure);
        worker.close();
        List<String> workerLines=Files.readAllLines(root.resolve("workers/inspection/worker-1.log"),StandardCharsets.UTF_8);
        assertEquals(3,workerLines.size(),workerLines.toString());

        Map<String,Object> provenance=new LinkedHashMap<String,Object>();
        provenance.put("workerRole","inspection");provenance.put("workerInstanceId","authoritative-1");
        provenance.put("workerPid",4242L);provenance.put("assignedJobId","job-531");
        provenance.put("assignedRequestId","req-531");

        // WARN threshold: INFO is recognised but filtered, WARN/ERROR survive at
        // their origin level instead of being reclassified as INFO output.
        Path warnRoot=Files.createDirectory(temp.resolve("relay-warn-logs"));
        OperationalLog.Sink warnCapture=OperationalLog.openFile("worker","authoritative-1",warnRoot,Paths.get("workers","inspection","authoritative-1.log"),
                new OperationalLog.Settings("WARN",1048576,3,3145728,1));
        for(String line:workerLines)assertTrue(warnCapture.relay(line,provenance),line);
        assertFalse(warnCapture.relay("plain library stderr",provenance));
        assertFalse(warnCapture.relay(workerLines.get(2).replace("component=\"worker\"","component=\"server\""),provenance),
                "Only Worker records may be relayed");
        warnCapture.close();
        String warnLog=new String(Files.readAllBytes(warnRoot.resolve("workers/inspection/authoritative-1.log")),StandardCharsets.UTF_8);
        assertFalse(warnLog.contains("WORKER_REQUEST_START"),warnLog);
        assertTrue(warnLog.contains("level=\"WARN\" component=\"worker\" operation=\"WORKER_REQUEST_REJECTED\""),warnLog);
        assertTrue(warnLog.contains("level=\"ERROR\" component=\"worker\" operation=\"WORKER_REQUEST_FAILED\""),warnLog);
        assertTrue(warnLog.contains("requestId=\"req-531\""),warnLog);
        assertTrue(warnLog.contains("inspectionId=\"insp-531\""),warnLog);
        assertTrue(warnLog.contains("jobId=\"job-531\""),warnLog);
        assertTrue(warnLog.contains("diagnosticCode=\"ATT-PKG-001\""),warnLog);
        assertTrue(warnLog.contains("detail-end"),"Diagnostic detail beyond 200 chars must survive relay: "+warnLog);
        assertTrue(warnLog.contains("Caused by: java.io.IOException"),warnLog);
        assertTrue(warnLog.contains("nested-end"),"Nested exception beyond 200 chars must survive relay: "+warnLog);
        assertTrue(warnLog.contains("workerInstanceId=\"authoritative-1\""),warnLog);
        assertTrue(warnLog.contains("reportedInstanceId=\"worker-1\""),warnLog);
        assertTrue(warnLog.contains("workerPid=\"4242\""),warnLog);
        assertTrue(warnLog.contains("structured=\"true\""),warnLog);
        assertTrue(warnLog.contains("correlationScope=\"request\""),warnLog);
        assertFalse(warnLog.contains("output=\"timestamp="),"Structured records must not be wrapped as opaque output: "+warnLog);

        // ERROR threshold: WARN is recognised but filtered, ERROR still survives.
        Path errorRoot=Files.createDirectory(temp.resolve("relay-error-logs"));
        OperationalLog.Sink errorCapture=OperationalLog.openFile("worker","authoritative-1",errorRoot,Paths.get("workers","inspection","authoritative-1.log"),
                new OperationalLog.Settings("ERROR",1048576,3,3145728,1));
        for(String line:workerLines)assertTrue(errorCapture.relay(line,provenance),line);
        errorCapture.close();
        String errorLog=new String(Files.readAllBytes(errorRoot.resolve("workers/inspection/authoritative-1.log")),StandardCharsets.UTF_8);
        assertFalse(errorLog.contains("WORKER_REQUEST_REJECTED"),errorLog);
        assertTrue(errorLog.contains("operation=\"WORKER_REQUEST_FAILED\""),errorLog);
        assertTrue(errorLog.contains("nested-end"),errorLog);
    }

    @Test void diagnosticFieldsAreBoundedWithExplicitTruncationIndicator() throws Exception {
        Path root=Files.createDirectory(temp.resolve("diagnostic-logs"));
        OperationalLog.Sink sink=OperationalLog.openFile("server","diag-instance",root,Paths.get("server","diag-instance.log"),
                OperationalLog.Settings.defaults());
        Map<String,Object> fields=new LinkedHashMap<String,Object>();
        fields.put("diagnosticCode","ATT-PKG-001");
        fields.put("summary","summary "+filled('s',1000)+" summary-end");
        fields.put("detail","detail "+filled('d',1000)+" detail-end");
        fields.put("suggestion","suggestion "+filled('g',1000)+" suggestion-end");
        sink.warn("CLI_DIAGNOSTIC","ATT command returned a structured diagnostic",fields);
        Map<String,Object> oversized=new LinkedHashMap<String,Object>();
        oversized.put("diagnosticCode","ATT-PKG-001");
        oversized.put("detail","detail "+filled('x',6000)+" unreachable-end");
        sink.warn("CLI_DIAGNOSTIC","Oversized diagnostic",oversized);
        sink.close();
        List<String> lines=Files.readAllLines(root.resolve("server/diag-instance.log"),StandardCharsets.UTF_8);
        assertEquals(2,lines.size(),lines.toString());
        assertTrue(lines.get(0).contains("summary-end"),lines.get(0));
        assertTrue(lines.get(0).contains("detail-end"),lines.get(0));
        assertTrue(lines.get(0).contains("suggestion-end"),lines.get(0));
        assertFalse(lines.get(0).contains("truncated=\"true\""),lines.get(0));
        assertTrue(lines.get(1).contains("truncated=\"true\""),lines.get(1));
        assertTrue(lines.get(1).contains("truncatedFields=\"detail\""),lines.get(1));
        assertFalse(lines.get(1).contains("unreachable-end"),lines.get(1));
        assertTrue(lines.get(1).length()<=24000,lines.get(1));
    }

    private static String filled(char value,int count) {
        StringBuilder result=new StringBuilder(count);
        for(int index=0;index<count;index++)result.append(value);
        return result.toString();
    }
}
