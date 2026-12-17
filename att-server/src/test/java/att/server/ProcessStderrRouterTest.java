package att.server;

import att.server.api.WorkerRequest;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProcessStderrRouterTest {
    @Test void inspectorStderrUsesTheRequestWindowCorrelationAndDrainsOnClose() throws Exception {
        BlockingInputStream input = new BlockingInputStream(
                "synthetic inspector diagnostic\n".getBytes(StandardCharsets.UTF_8));
        Logger logger = Logger.getLogger(ExecutionWorkerPool.class.getName());
        CapturingHandler handler = new CapturingHandler();
        logger.addHandler(handler);
        ProcessStderrRouter router = ProcessStderrRouter.inspector(input, 4812L);
        try {
            assertTrue(input.delivered.await(2, TimeUnit.SECONDS), "stderr reader consumed the synthetic line");
            WorkerRequest request = new WorkerRequest();
            request.requestId = "REQ-SYNTHETIC";
            request.registeredPackageId = "PKG-SYNTHETIC";
            request.environment = "SIT";
            router.beginInspectorRequest(request);
            router.flushInspectorTail(request);

            String record = handler.message();
            assertTrue(record.contains("requestId=REQ-SYNTHETIC jobId=unavailable pid=4812"), record);
            assertTrue(record.contains("packageId=PKG-SYNTHETIC environment=SIT component=inspector"), record);
            assertTrue(record.contains("stage=inspector.request-window.stderr"), record);
            assertFalse(record.contains("requestId=per-line"), record);
        } finally {
            router.close();
            logger.removeHandler(handler);
        }
    }

    @Test void inspectorDrainFailureRetainsCauseChainWithOnlyTheActiveRequestCorrelation() throws Exception {
        FailingInputStream input = new FailingInputStream();
        Logger logger = Logger.getLogger(ExecutionWorkerPool.class.getName());
        CapturingHandler handler = new CapturingHandler();
        logger.addHandler(handler);
        ProcessStderrRouter router = ProcessStderrRouter.inspector(input, 4813L);
        try {
            assertTrue(input.waiting.await(2, TimeUnit.SECONDS), "stderr reader reached the controlled failure point");
            WorkerRequest request = new WorkerRequest();
            request.requestId = "REQ-FAILURE";
            request.registeredPackageId = "PKG-FAILURE";
            request.environment = "UAT";
            router.beginInspectorRequest(request);
            input.fail.countDown();

            assertTrue(handler.published.await(2, TimeUnit.SECONDS), "protected drain failure is logged");
            String record = handler.message();
            assertTrue(record.contains("requestId=REQ-FAILURE jobId=unavailable pid=4813"), record);
            assertTrue(record.contains("packageId=PKG-FAILURE environment=UAT component=inspector"), record);
            assertTrue(record.contains("stage=inspector.stderr-drain"), record);
            assertTrue(record.contains("Caused by:"), record);
            assertFalse(record.contains("visible-canary"), record);
        } finally {
            router.close();
            logger.removeHandler(handler);
        }
    }

    private static final class CapturingHandler extends Handler {
        private final StringBuilder text = new StringBuilder();
        private final CountDownLatch published = new CountDownLatch(1);
        @Override public synchronized void publish(LogRecord record) {
            if (record != null) {
                text.append(record.getMessage()).append('\n');
                published.countDown();
            }
        }
        @Override public void flush() { }
        @Override public void close() { }
        synchronized String message() { return text.toString(); }
    }

    private static final class FailingInputStream extends InputStream {
        private final CountDownLatch waiting = new CountDownLatch(1);
        private final CountDownLatch fail = new CountDownLatch(1);
        @Override public int read() throws IOException { return read(new byte[1], 0, 1); }
        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            waiting.countDown();
            try { fail.await(); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Synthetic stderr reader interrupted", interrupted);
            }
            throw new IOException("Synthetic stderr read failed", new IllegalStateException("token=visible-canary"));
        }
    }

    private static final class BlockingInputStream extends InputStream {
        private final byte[] content;
        private final CountDownLatch delivered = new CountDownLatch(1);
        private final CountDownLatch closed = new CountDownLatch(1);
        private boolean emitted;
        BlockingInputStream(byte[] content) { this.content = content; }

        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            int count = read(one, 0, 1);
            return count < 0 ? -1 : one[0] & 0xff;
        }

        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            if (!emitted) {
                emitted = true;
                System.arraycopy(content, 0, bytes, offset, Math.min(length, content.length));
                delivered.countDown();
                return Math.min(length, content.length);
            }
            try { closed.await(); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Synthetic stderr stream interrupted", interrupted);
            }
            return -1;
        }

        @Override public void close() { closed.countDown(); }
    }
}
