package att.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class ServerRuntimeOperationalLoggingTest {
    @TempDir Path temp;

    @Test void drainsHighVolumeWorkerStderrWithoutContaminatingStdoutOrExceedingQuota() throws Exception {
        Path allowed=Files.createDirectories(temp.resolve("allowed"));
        Path packageRoot=Files.createDirectory(allowed.resolve("p"));
        Path data=temp.resolve("data");
        Path configFile=temp.resolve("server.yaml");
        Path java=Path.of(System.getProperty("java.home"),"bin","java");
        Files.writeString(configFile,"server:\n  dataDir: "+ServerRuntimeTestSupport.yaml(data)
                +"\n  javaExecutable: "+ServerRuntimeTestSupport.yaml(java)
                +"\n  logging: {level: DEBUG, maxFileBytes: 8192, fileCount: 3, maxTotalBytes: 24576, retentionDays: 1}"
                +"\n  inspection: {enabled: false, maxConcurrent: 1, queuedLimit: 1, timeoutMs: 30000, heapMaxMb: 256}"
                +"\nworkers: {}\npackages:\n  allowedRoots: ["+ServerRuntimeTestSupport.yaml(allowed)+"]"
                +"\n  entries: {p: "+ServerRuntimeTestSupport.yaml(packageRoot)+"}\n");
        ServerRuntime runtime=new ServerRuntime(ServerConfig.load(configFile),null);
        Process process=null;
        try {
            ProcessBuilder builder=new ProcessBuilder(java.toString(),"-cp",
                    System.getProperty("surefire.test.class.path",System.getProperty("java.class.path")),
                    ServerRuntimeOperationalLoggingTest.StderrFlood.class.getName());
            process=runtime.startWorkerProcess(builder);
            String instanceId=builder.environment().get("ATT_WORKER_INSTANCE_ID");
            try(BufferedReader stdout=new BufferedReader(new InputStreamReader(process.getInputStream(),StandardCharsets.UTF_8))) {
                assertEquals("ready",stdout.readLine());
                runtime.assignWorkerLogCapture(process,null,"job-531","request-531");
                process.getOutputStream().write('x');process.getOutputStream().close();
                assertTrue(process.waitFor(20,TimeUnit.SECONDS),"Server must continue draining a noisy child");
                assertNull(stdout.readLine(),"Captured Worker stderr must not write to the protocol stdout stream");
            }
            Path workerLog=data.resolve("logs/workers/execution").resolve(instanceId+".log");
            runtime.close();
            assertTrue(Files.isRegularFile(workerLog));
            String contents;
            try(Stream<Path> files=Files.list(workerLog.getParent())) {
                contents=files.filter(path->path.getFileName().toString().startsWith(workerLog.getFileName().toString()))
                        .map(path->{try{return Files.readString(path);}catch(Exception failure){throw new java.io.UncheckedIOException((java.io.IOException)failure);}})
                        .collect(Collectors.joining("\n"));
            }
            assertTrue(contents.contains("WORKER_STDERR"),contents);
            for(String line:contents.lines().toList())if(line.contains("operation=\"WORKER_STDERR\"")) {
                assertTrue(line.contains("correlationScope=\"process\""),line);
                assertFalse(line.contains("requestId=\"request-531\""),line);
                assertFalse(line.contains("jobId=\"job-531\""),line);
            }
            String serverContents;
            try(Stream<Path> files=Files.walk(data.resolve("logs/server"))) {
                serverContents=files.filter(Files::isRegularFile)
                        .map(path->{try{return Files.readString(path);}catch(Exception failure){throw new java.io.UncheckedIOException((java.io.IOException)failure);}})
                        .collect(Collectors.joining("\n"));
            }
            assertTrue(serverContents.contains("requestId=\"request-531\""),serverContents);
            assertTrue(serverContents.contains("jobId=\"job-531\""),serverContents);
            assertTrue(serverContents.contains("operation=\"WORKER_ASSIGNED\""),serverContents);
            List<Path> logs;
            try(Stream<Path> files=Files.walk(data.resolve("logs"))) {
                logs=files.filter(Files::isRegularFile).filter(path->path.getFileName().toString().endsWith(".log")).toList();
            }
            long total=0;for(Path path:logs)total+=Files.size(path);
            assertTrue(total<=24576,"Configured aggregate operational log quota must hold: "+total);
        } finally {
            if(process!=null&&process.isAlive())process.destroyForcibly();
            runtime.close();
        }
    }


    @Test void relaysStructuredInspectionWorkerStderrAtOriginLevelUnderWarnAndErrorThresholds() throws Exception {
        String warnLog=runStructuredInspectionWorker("WARN");
        assertFalse(warnLog.contains("WORKER_REQUEST_START"),warnLog);
        assertTrue(warnLog.contains("level=\"WARN\" component=\"worker\" operation=\"WORKER_REQUEST_REJECTED\""),warnLog);
        assertTrue(warnLog.contains("level=\"ERROR\" component=\"worker\" operation=\"WORKER_REQUEST_FAILED\""),warnLog);
        assertTrue(warnLog.contains("requestId=\"req-531\""),warnLog);
        assertTrue(warnLog.contains("inspectionId=\"insp-531\""),warnLog);
        assertTrue(warnLog.contains("jobId=\"job-531\""),warnLog);
        assertTrue(warnLog.contains("diagnosticCode=\"ATT-PKG-001\""),warnLog);
        assertTrue(warnLog.contains("detail-end"),"Diagnostic detail beyond 200 chars must survive capture: "+warnLog);
        assertTrue(warnLog.contains("Caused by: java.io.IOException"),warnLog);
        assertTrue(warnLog.contains("nested-end"),"Nested exception beyond 200 chars must survive capture: "+warnLog);
        assertTrue(warnLog.contains("workerRole=\"inspection\""),warnLog);
        assertTrue(warnLog.contains("structured=\"true\""),warnLog);
        assertFalse(warnLog.contains("output=\"timestamp="),"Structured records must not be wrapped as opaque output: "+warnLog);
        String unstructured=warnLog.lines().filter(line->line.contains("unstructured-inspection-stderr-marker"))
                .findFirst().orElse("");
        assertTrue(unstructured.contains("level=\"WARN\""),unstructured);
        assertTrue(unstructured.contains("operation=\"WORKER_STDERR\""),unstructured);
        assertTrue(unstructured.contains("structured=\"false\""),unstructured);
        assertTrue(unstructured.contains("correlationScope=\"process\""),unstructured);
        assertFalse(unstructured.contains("requestId=\"req-531\""),unstructured);

        String errorLog=runStructuredInspectionWorker("ERROR");
        assertFalse(errorLog.contains("WORKER_REQUEST_START"),errorLog);
        assertFalse(errorLog.contains("WORKER_REQUEST_REJECTED"),errorLog);
        assertFalse(errorLog.contains("unstructured-inspection-stderr-marker"),errorLog);
        assertTrue(errorLog.contains("level=\"ERROR\" component=\"worker\" operation=\"WORKER_REQUEST_FAILED\""),errorLog);
        assertTrue(errorLog.contains("nested-end"),errorLog);
        assertTrue(errorLog.contains("requestId=\"req-531\""),errorLog);
    }

    private String runStructuredInspectionWorker(String level) throws Exception {
        Path base=Files.createDirectories(temp.resolve("structured-"+level.toLowerCase()));
        Path allowed=Files.createDirectories(base.resolve("allowed"));
        Path packageRoot=Files.createDirectory(allowed.resolve("p"));
        Path data=base.resolve("data");
        Path configFile=base.resolve("server.yaml");
        Path java=Path.of(System.getProperty("java.home"),"bin","java");
        Files.writeString(configFile,"server:\n  dataDir: "+ServerRuntimeTestSupport.yaml(data)
                +"\n  javaExecutable: "+ServerRuntimeTestSupport.yaml(java)
                +"\n  logging: {level: "+level+", maxFileBytes: 1048576, fileCount: 3, maxTotalBytes: 3145728, retentionDays: 1}"
                +"\n  inspection: {enabled: false, maxConcurrent: 1, queuedLimit: 1, timeoutMs: 30000, heapMaxMb: 256}"
                +"\nworkers: {}\npackages:\n  allowedRoots: ["+ServerRuntimeTestSupport.yaml(allowed)+"]"
                +"\n  entries: {p: "+ServerRuntimeTestSupport.yaml(packageRoot)+"}\n");
        ServerRuntime runtime=new ServerRuntime(ServerConfig.load(configFile),null);
        Process process=null;
        try {
            ProcessBuilder builder=new ProcessBuilder(java.toString(),"-cp",
                    System.getProperty("surefire.test.class.path",System.getProperty("java.class.path")),
                    ServerRuntimeOperationalLoggingTest.StructuredInspectionStderr.class.getName());
            builder.environment().put("ATT_WORKER_ROLE","inspection");
            process=runtime.startWorkerProcess(builder);
            String instanceId=builder.environment().get("ATT_WORKER_INSTANCE_ID");
            try(BufferedReader stdout=new BufferedReader(new InputStreamReader(process.getInputStream(),StandardCharsets.UTF_8))) {
                assertEquals("ready",stdout.readLine());
                assertTrue(process.waitFor(20,TimeUnit.SECONDS),"Structured Worker child must exit");
            }
            Path workerLog=data.resolve("logs/workers/inspection").resolve(instanceId+".log");
            // Condition-based wait for the asynchronous stderr drainer/sink,
            // bounded by a deadline rather than a fixed sleep.
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
            String contents="";
            while(System.nanoTime()<deadline) {
                if(Files.isRegularFile(workerLog)) {
                    contents=Files.readString(workerLog);
                    if(contents.contains("nested-end"))break;
                }
                Thread.sleep(50);
            }
            assertTrue(contents.contains("nested-end"),"Worker ERROR record was not captured: "+contents);
            assertTrue(contents.contains("workerInstanceId=\""+instanceId+"\""),contents);
            return contents;
        } finally {
            if(process!=null&&process.isAlive())process.destroyForcibly();
            runtime.close();
        }
    }

    public static final class StructuredInspectionStderr {
        public static void main(String[] args) {
            // Explicit DEBUG at the origin so this test exercises the Server
            // capture threshold, not the Worker's own level filtering.
            att.logging.OperationalLog.Sink log=att.logging.OperationalLog.openStderr("worker",
                    System.getenv("ATT_WORKER_INSTANCE_ID"),"inspection","test","test","DEBUG");
            Map<String,Object> fields=new LinkedHashMap<>();
            fields.put("requestId","req-531");fields.put("inspectionId","insp-531");fields.put("jobId","job-531");
            fields.put("packageId","p");fields.put("code","ATT-PKG-001");fields.put("diagnosticCode","ATT-PKG-001");
            fields.put("summary","Schema version is not registered");
            fields.put("detail","schemaVersion=att-config/v2.14 "+"d".repeat(600)+" detail-end");
            fields.put("suggestion","Use a schemaVersion registered by this ATT package.");
            log.info("WORKER_REQUEST_START","Worker request accepted",fields);
            log.warn("WORKER_REQUEST_REJECTED","Worker request was rejected",fields);
            log.error("WORKER_REQUEST_FAILED","Worker request failed",fields,
                    new IllegalStateException("outer failure "+"o".repeat(300),
                            new java.io.IOException("nested cause "+"n".repeat(600)+" nested-end")));
            log.close();
            System.err.println("unstructured-inspection-stderr-marker");
            System.out.println("ready");System.out.flush();
        }
    }

    public static final class StderrFlood {
        public static void main(String[] args) throws Exception {
            System.out.println("ready");System.out.flush();
            if(System.in.read()!='x')throw new IllegalStateException("test handshake failed");
            String record="worker-stderr-"+"x".repeat(128);
            for(int index=0;index<12000;index++)System.err.println(record+index);
        }
    }
}
