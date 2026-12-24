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

    // ---- P1 re-review: coordinated aggregate quota ----

    @Test void simultaneousWritersNeverExceedSmallAggregateQuota() throws Exception {
        Path root=temp.resolve("simultaneous");
        OperationalLog.Settings settings=new OperationalLog.Settings("INFO",4096,3,8192,7);
        int writers=8;
        List<OperationalLog.Sink> sinks=new ArrayList<OperationalLog.Sink>();
        for(int index=0;index<writers;index++)
            sinks.add(OperationalLog.openFile("server","writer-"+index,root,
                    Paths.get("server","writer-"+index+".log"),settings));
        CountDownLatch start=new CountDownLatch(1);
        List<Thread> threads=new ArrayList<Thread>();
        for(final OperationalLog.Sink sink:sinks) {
            Thread thread=new Thread(new Runnable() {
                @Override public void run() {
                    try { start.await(); }
                    catch(InterruptedException interrupted) { Thread.currentThread().interrupt(); return; }
                    for(int index=0;index<60;index++)
                        sink.info("SIMULTANEOUS_TEST","record "+index+" "+repeat("x",80),
                                Collections.<String,Object>emptyMap());
                }
            });
            threads.add(thread);
            thread.start();
        }
        start.countDown();
        for(Thread thread:threads) thread.join(10000L);
        long dropped=0L;
        for(OperationalLog.Sink sink:sinks) {
            sink.close();
            dropped+=sink.droppedRecords();
        }
        long total=totalLogBytes(root);
        assertTrue(total>0L,"Some records must be retained");
        assertTrue(total<=settings.maxTotalBytes,
                "Simultaneous writers must never exceed the aggregate quota: "+total);
        assertTrue(dropped>0L,"Records beyond the quota must be dropped and counted");
    }

    @Test void repeatedShortLivedSinksAfterMoreThan512ExistingLogsEnforceQuota() throws Exception {
        Path root=temp.resolve("many-existing");
        writeOwnerMarker(root);
        Path server=Files.createDirectories(root.resolve("server"));
        long base=System.currentTimeMillis()-TimeUnit.DAYS.toMillis(30);
        for(int index=0;index<600;index++) {
            Path old=server.resolve("old-"+index+".log");
            Files.write(old,attRecord("server","old-"+index).getBytes(StandardCharsets.UTF_8));
            Files.setLastModifiedTime(old,FileTime.fromMillis(base+index*1000L));
        }
        assertTrue(totalLogBytes(root)>8192L,"Fixture must start over quota");
        OperationalLog.Settings settings=new OperationalLog.Settings("INFO",1024,3,8192,3650);
        for(int index=0;index<20;index++) {
            OperationalLog.Sink sink=OperationalLog.openFile("server","short-"+index,root,
                    Paths.get("server","short-"+index+".log"),settings);
            sink.info("SHORT_LIVED_TEST","record "+index+" "+repeat("x",80),
                    Collections.<String,Object>emptyMap());
            sink.close();
            assertEquals(0L,sink.droppedRecords(),
                    "Short-lived sink "+index+" must evict oldest inactive logs, not drop or overrun");
            assertTrue(totalLogBytes(root)<=settings.maxTotalBytes,
                    "Total must stay within quota after short-lived sink "+index
                            +": "+totalLogBytes(root));
        }
        int remainingOld=0;
        for(int index=0;index<600;index++)
            if(Files.exists(server.resolve("old-"+index+".log"))) remainingOld++;
        assertTrue(remainingOld<600,"Oldest inactive logs must have been evicted");
        for(int index=0;index<20;index++)
            assertTrue(Files.exists(server.resolve("short-"+index+".log")),
                    "New short-lived log must be retained: short-"+index);
    }

    @Test void foreignQuotaLockDropsRecordsAndCreatesNoFile() throws Exception {
        Path root=temp.resolve("foreign-lock");
        writeOwnerMarker(root);
        Path lock=root.resolve(OperationalLog.QUOTA_LOCK_NAME);
        Files.write(lock,"foreign lock\n".getBytes(StandardCharsets.UTF_8));
        OperationalLog.Settings settings=new OperationalLog.Settings("INFO",1024,3,8192,7);
        OperationalLog.Sink sink=OperationalLog.openFile("server","foreign-lock-instance",root,
                Paths.get("server","foreign-lock-instance.log"),settings);
        sink.info("FOREIGN_LOCK_TEST","must drop, not write against an unknown total",
                Collections.<String,Object>emptyMap());
        sink.close();
        assertTrue(sink.droppedRecords()>=1L,"Record must be dropped and counted");
        assertFalse(Files.exists(root.resolve("server/foreign-lock-instance.log")),
                "A quota-dropped first record must not create an empty log file");
        assertEquals("foreign lock\n",read(lock),"Foreign lock file must be untouched");
        assertEquals(0L,totalLogBytes(root));
    }

    @Test void contendedQuotaLockDropsThenRecoversAfterRelease() throws Exception {
        Path root=temp.resolve("contended-lock");
        OperationalLog.Settings settings=new OperationalLog.Settings("INFO",1024,3,8192,7);
        OperationalLog.Sink first=OperationalLog.openFile("server","first-instance",root,
                Paths.get("server","first-instance.log"),settings);
        first.info("CONTENDED_LOCK_TEST","before contention",Collections.<String,Object>emptyMap());
        first.close();
        assertEquals(0L,first.droppedRecords());
        long totalBefore=totalLogBytes(root);
        assertTrue(totalBefore>0L);

        Path lockPath=root.resolve(OperationalLog.QUOTA_LOCK_NAME);
        FileChannel channel=FileChannel.open(lockPath,StandardOpenOption.WRITE);
        FileLock held=channel.lock();
        OperationalLog.Sink contended=OperationalLog.openFile("server","contended-instance",root,
                Paths.get("server","contended-instance.log"),settings);
        try {
            contended.info("CONTENDED_LOCK_TEST","during contention",
                    Collections.<String,Object>emptyMap());
            awaitPending(contended,1L);
            assertFalse(Files.exists(root.resolve("server/contended-instance.log")),
                    "Contended admission must drop without creating a file");
            assertEquals(totalBefore,totalLogBytes(root),
                    "Contended admission must not change total log bytes");
        } finally {
            held.release();
            channel.close();
        }
        contended.close();
        assertEquals(1L,contended.droppedRecords());
        assertTrue(totalLogBytes(root)<=settings.maxTotalBytes);
        assertTrue(read(root.resolve("server/contended-instance.log")).contains("LOG_QUEUE_DROPPED"),
                "Final drop report must be written once the lock is released");

        OperationalLog.Sink recovered=OperationalLog.openFile("server","recovered-instance",root,
                Paths.get("server","recovered-instance.log"),settings);
        recovered.info("CONTENDED_LOCK_TEST","after contention",Collections.<String,Object>emptyMap());
        recovered.close();
        assertEquals(0L,recovered.droppedRecords());
        assertTrue(totalLogBytes(root)<=settings.maxTotalBytes);
    }

    @Test void truncatedQuotaLedgerIsRebuiltBySweepNotTrustedAsZero() throws Exception {
        Path root=temp.resolve("truncated-ledger");
        writeOwnerMarker(root);
        Path server=Files.createDirectories(root.resolve("server"));
        long base=System.currentTimeMillis()-TimeUnit.DAYS.toMillis(30);
        for(int index=0;index<40;index++) {
            Path old=server.resolve("old-"+index+".log");
            Files.write(old,attRecord("server","old-"+index).getBytes(StandardCharsets.UTF_8));
            Files.setLastModifiedTime(old,FileTime.fromMillis(base+index*1000L));
        }
        Files.write(root.resolve(OperationalLog.QUOTA_LOCK_NAME),
                (OperationalLog.QUOTA_LOCK_MAGIC+"\n"
                        +"att-operational-quota/v1 totalBytes=0 truncated\n")
                        .getBytes(StandardCharsets.UTF_8));
        OperationalLog.Settings settings=new OperationalLog.Settings("INFO",1024,3,4096,3650);
        OperationalLog.Sink sink=OperationalLog.openFile("server","truncated-instance",root,
                Paths.get("server","truncated-instance.log"),settings);
        for(int index=0;index<20;index++)
            sink.info("TRUNCATED_LEDGER_TEST","record "+index+" "+repeat("x",80),
                    Collections.<String,Object>emptyMap());
        sink.close();
        assertTrue(Files.exists(server.resolve("truncated-instance.log")));
        assertTrue(totalLogBytes(root)<=settings.maxTotalBytes,
                "Rebuilt ledger must account for existing logs: "+totalLogBytes(root));
        int remainingOld=0;
        for(int index=0;index<40;index++)
            if(Files.exists(server.resolve("old-"+index+".log"))) remainingOld++;
        assertTrue(remainingOld<40,"Existing inactive logs must be evicted to make room");
    }

    // ---- P2 re-review: empty streams ----

    @Test void manyErrorThresholdZeroRecordSinksCreateNoLogFiles() throws Exception {
        Path root=temp.resolve("error-zero-record");
        OperationalLog.Settings settings=new OperationalLog.Settings("ERROR",1024,3,8192,7);
        for(int index=0;index<100;index++) {
            OperationalLog.Sink sink=OperationalLog.openFile("server","error-"+index,root,
                    Paths.get("server","error-"+index+".log"),settings);
            sink.info("FILTERED_TEST","below threshold",Collections.<String,Object>emptyMap());
            sink.warn("FILTERED_TEST","below threshold",Collections.<String,Object>emptyMap());
            sink.close();
            assertEquals(0L,sink.droppedRecords(),"Level-filtered records are not drops");
        }
        assertEquals(0,countFilesEnding(root,".log"),
                "Zero-record sinks must not accumulate empty log files");
        assertEquals(0,countFilesEnding(root,".active"),
                "Zero-record sinks must not accumulate active markers");

        OperationalLog.Sink lazy=OperationalLog.openFile("server","lazy-instance",root,
                Paths.get("server","lazy-instance.log"),settings);
        assertFalse(Files.exists(root.resolve("server/lazy-instance.log")),
                "Log file must not exist before the first admitted record");
        lazy.error("LAZY_TEST","first admitted record",Collections.<String,Object>emptyMap(),null);
        lazy.close();
        assertTrue(Files.exists(root.resolve("server/lazy-instance.log")));
        assertTrue(read(root.resolve("server/lazy-instance.log")).contains("LAZY_TEST"));
    }

    @Test void duplicateActiveStreamIsRefusedWithoutDisturbingTheOwner() throws Exception {
        Path root=temp.resolve("duplicate-active");
        OperationalLog.Settings settings=new OperationalLog.Settings("INFO",1024,3,8192,7);
        OperationalLog.Sink owner=OperationalLog.openFile("server","dup-instance",root,
                Paths.get("server","dup-instance.log"),settings);
        assertThrows(IOException.class,()->OperationalLog.openFile("server","dup-instance",root,
                Paths.get("server","dup-instance.log"),settings),
                "A second sink for an active stream must fail closed");
        owner.info("DUPLICATE_TEST","owner still writes",Collections.<String,Object>emptyMap());
        owner.close();
        assertEquals(0L,owner.droppedRecords());
        assertTrue(read(root.resolve("server/dup-instance.log")).contains("DUPLICATE_TEST"));
        assertFalse(Files.exists(root.resolve("server/dup-instance.log.active")));
    }

    @Test void staleOwnedEmptyLogsAreReclaimedAndForeignEmptyLogsAreLeft() throws Exception {
        Path root=temp.resolve("stale-empty");
        writeOwnerMarker(root);
        Path server=Files.createDirectories(root.resolve("server"));
        // Crash leftovers: empty log plus stale ATT active marker proving ownership.
        for(String instance:new String[] {"direct-instance","stale-instance"}) {
            Path empty=Files.createFile(server.resolve(instance+".log"));
            Path marker=Files.write(server.resolve(instance+".log.active"),
                    (OperationalLog.ACTIVE_MAGIC+" "+instance+"\n").getBytes(StandardCharsets.UTF_8));
            setOld(empty);
            setOld(marker);
        }
        // Crash during the first append: partial record plus stale marker.
        for(String instance:new String[] {"partial-direct-instance","partial-stale-instance"}) {
            Path partial=Files.write(server.resolve(instance+".log"),
                    "timestamp=\"partial".getBytes(StandardCharsets.UTF_8));
            Path marker=Files.write(server.resolve(instance+".log.active"),
                    (OperationalLog.ACTIVE_MAGIC+" "+instance+"\n").getBytes(StandardCharsets.UTF_8));
            setOld(partial);
            setOld(marker);
        }
        Path foreignEmpty=Files.createFile(server.resolve("keep-instance.log"));
        setOld(foreignEmpty);

        OperationalLog.Settings settings=new OperationalLog.Settings("INFO",1024,3,8192,3650);
        // Reopening the crashed stream reclaims its marker and reuses its empty file.
        OperationalLog.Sink direct=OperationalLog.openFile("server","direct-instance",root,
                Paths.get("server","direct-instance.log"),settings);
        direct.info("STALE_EMPTY_TEST","reused",Collections.<String,Object>emptyMap());
        direct.close();
        assertTrue(read(server.resolve("direct-instance.log")).contains("STALE_EMPTY_TEST"));

        OperationalLog.Sink partialDirect=OperationalLog.openFile("server","partial-direct-instance",root,
                Paths.get("server","partial-direct-instance.log"),settings);
        partialDirect.info("STALE_EMPTY_TEST","restarted",Collections.<String,Object>emptyMap());
        partialDirect.close();
        assertTrue(read(server.resolve("partial-direct-instance.log")).contains("restarted"));
        assertFalse(read(server.resolve("partial-direct-instance.log")).contains("timestamp=\"partial"));

        // Another sink's reconciliation sweep reclaims the other stale owned empty.
        OperationalLog.Sink sweeper=OperationalLog.openFile("server","sweeper-instance",root,
                Paths.get("server","sweeper-instance.log"),settings);
        sweeper.info("STALE_EMPTY_TEST","sweep",Collections.<String,Object>emptyMap());
        sweeper.close();
        assertEquals(0L,sweeper.droppedRecords());
        assertFalse(Files.exists(server.resolve("stale-instance.log")),
                "Stale owned empty log must be reclaimed");
        assertFalse(Files.exists(server.resolve("stale-instance.log.active")),
                "Stale owned empty log's marker must be reclaimed with it");
        assertFalse(Files.exists(server.resolve("partial-stale-instance.log")),
                "Stale owned partial log must be reclaimed");
        assertFalse(Files.exists(server.resolve("partial-stale-instance.log.active")));
        assertTrue(Files.exists(foreignEmpty),"Foreign empty log must be left untouched");
        assertEquals(0L,Files.size(foreignEmpty));

        assertThrows(IOException.class,()->OperationalLog.openFile("server","keep-instance",root,
                Paths.get("server","keep-instance.log"),settings),
                "A bare empty file has no ownership proof and must not be appended to");
        assertTrue(Files.exists(foreignEmpty));
        assertEquals(0L,Files.size(foreignEmpty));
        assertFalse(Files.exists(server.resolve("keep-instance.log.active")));
    }

    // ---- helpers ----


    private static long totalLogBytes(Path root) throws IOException {
        if(!Files.exists(root)) return 0L;
        List<Path> logs;
        try(java.util.stream.Stream<Path> paths=Files.walk(root)) {
            logs=paths.filter(Files::isRegularFile)
                    .filter(path->path.getFileName().toString().matches(".*\\.log(?:\\.[0-9]+)?"))
                    .collect(java.util.stream.Collectors.toList());
        }
        long total=0L;
        for(Path log:logs) total+=Files.size(log);
        return total;
    }

    private static int countFilesEnding(Path root,String suffix) throws IOException {
        if(!Files.exists(root)) return 0;
        try(java.util.stream.Stream<Path> paths=Files.walk(root)) {
            return (int)paths.filter(Files::isRegularFile)
                    .filter(path->path.getFileName().toString().endsWith(suffix)).count();
        }
    }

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


    @Test void boundedRenderingReservesPrimaryCauseWhenSuppressedFillThrowableLimit() {
        IOException cause=new IOException("primary cause password=hidden-password");
        cause.setStackTrace(rendererShortStack());
        IllegalStateException failure=new IllegalStateException(
                "root failure at /Users/host/private/server.yaml token=hidden-token");
        failure.initCause(cause);
        failure.setStackTrace(rendererShortStack());
        for(int index=0;index<15;index++) {
            IllegalArgumentException suppressed=
                    new IllegalArgumentException("suppressed-"+index);
            suppressed.setStackTrace(rendererShortStack());
            failure.addSuppressed(suppressed);
        }

        String rendered=SafeExceptionRenderer.boundedStackTrace(
                failure,Collections.singletonList("hidden-token"));

        // Root + reserved cause leave 14 of the 16 throwable slots for
        // suppressed failures; the 15th is omitted explicitly, never silently,
        // and the primary cause is present despite coming after them.
        assertTrue(rendered.contains("Caused by: java.io.IOException"),rendered);
        assertTrue(rendered.contains("primary cause"),rendered);
        assertEquals(14,rendererOccurrences(rendered,"Suppressed:"),rendered);
        assertTrue(rendered.contains("1 throwable(s) omitted"),rendered);
        assertTrue(rendered.contains("... stack trace truncated ..."),rendered);
        assertTrue(rendered.contains("$EXTERNAL/server.yaml"),rendered);
        assertFalse(rendered.contains("hidden-token"),rendered);
        assertFalse(rendered.contains("hidden-password"),rendered);
        assertFalse(rendered.contains("/Users/host/private"),rendered);
        assertRendererBounds(rendered);
    }

    @Test void boundedRenderingCapsVeryLargeStackAndKeepsCause() {
        IOException cause=new IOException("cause after huge stack");
        cause.setStackTrace(rendererShortStack());
        RuntimeException failure=new RuntimeException("huge failure token=hidden-token");
        failure.initCause(cause);
        StackTraceElement[] frames=new StackTraceElement[100000];
        for(int index=0;index<frames.length;index++)
            frames[index]=new StackTraceElement(
                    "example.Frame"+index,"run","Frame.java",index);
        failure.setStackTrace(frames);

        String rendered=SafeExceptionRenderer.boundedStackTrace(
                failure,Collections.singletonList("hidden-token"));

        assertTrue(rendered.contains("example.Frame0"),rendered);
        assertFalse(rendered.contains("example.Frame99999"),rendered);
        assertTrue(rendered.contains(" more"),rendered);
        assertTrue(rendered.contains("Caused by: java.io.IOException"),rendered);
        assertTrue(rendered.contains("cause after huge stack"),rendered);
        assertTrue(rendered.contains("... stack trace truncated ..."),rendered);
        assertFalse(rendered.contains("hidden-token"),rendered);
        assertRendererBounds(rendered);
    }

    @Test void boundedRenderingMarksCircularCauseExplicitly() {
        Exception first=new Exception("first");
        Exception second=new Exception("second");
        first.initCause(second);
        second.initCause(first);
        first.setStackTrace(rendererShortStack());
        second.setStackTrace(rendererShortStack());

        String rendered=SafeExceptionRenderer.boundedStackTrace(
                first,Collections.<String>emptyList());

        assertTrue(rendered.contains("Caused by: java.lang.Exception: second"),rendered);
        assertTrue(rendered.contains("[CIRCULAR REFERENCE omitted:"),rendered);
        assertTrue(rendered.contains("... stack trace truncated ..."),rendered);
        assertRendererBounds(rendered);
    }

    @Test void boundedRenderingKeepsHeadersWithinBoundsWhenMessagesAreLong() {
        IOException cause=new IOException("primary cause "+rendererRepeat('c',2000));
        cause.setStackTrace(rendererShortStack());
        IllegalStateException failure=new IllegalStateException(
                "root "+rendererRepeat('r',5000)+" token=hidden-token");
        failure.initCause(cause);
        failure.setStackTrace(rendererShortStack());
        for(int index=0;index<15;index++) {
            IllegalArgumentException suppressed=new IllegalArgumentException(
                    "suppressed-"+index+" "+rendererRepeat('s',2000));
            suppressed.setStackTrace(rendererShortStack());
            failure.addSuppressed(suppressed);
        }

        String rendered=SafeExceptionRenderer.boundedStackTrace(
                failure,Collections.singletonList("hidden-token"));

        assertTrue(rendered.contains("Caused by: java.io.IOException"),rendered);
        assertTrue(rendered.contains("primary cause"),rendered);
        assertEquals(14,rendererOccurrences(rendered,"Suppressed:"),rendered);
        assertTrue(rendered.contains("1 throwable(s) omitted"),rendered);
        assertFalse(rendered.contains("hidden-token"),rendered);
        assertRendererBounds(rendered);
    }

    private static StackTraceElement[] rendererShortStack() {
        return new StackTraceElement[] {
                new StackTraceElement("example.Worker","run","Worker.java",42) };
    }

    private static void assertRendererBounds(String rendered) {
        assertTrue(rendered.length()<=SafeExceptionRenderer.DEFAULT_MAX_CHARS,
                "Rendered length "+rendered.length()+" exceeds the character bound");
        assertTrue(rendered.split("\\n",-1).length<=SafeExceptionRenderer.DEFAULT_MAX_LINES,
                "Rendered line count exceeds the line bound: "+rendered);
    }

    private static int rendererOccurrences(String text,String needle) {
        int count=0;
        for(int index=text.indexOf(needle);index>=0;index=text.indexOf(needle,index+needle.length()))
            count++;
        return count;
    }

    private static String rendererRepeat(char value,int count) {
        StringBuilder result=new StringBuilder(count);
        for(int index=0;index<count;index++)result.append(value);
        return result.toString();
    }
}
