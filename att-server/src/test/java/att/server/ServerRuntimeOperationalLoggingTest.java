package att.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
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

    public static final class StderrFlood {
        public static void main(String[] args) throws Exception {
            System.out.println("ready");System.out.flush();
            if(System.in.read()!='x')throw new IllegalStateException("test handshake failed");
            String record="worker-stderr-"+"x".repeat(128);
            for(int index=0;index<12000;index++)System.err.println(record+index);
        }
    }
}
