package att.server.api.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkerInspectionArtifactTest {
    @TempDir Path temporary;

    @Test void transferBudgetCoversConcurrentReadsUntilContentsClose() throws Exception {
        Path firstDirectory=Files.createDirectory(temporary.resolve("first"));
        Path secondDirectory=Files.createDirectory(temporary.resolve("second"));
        byte[] result="{\"ready\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] payload=new byte[] {1,2,3,4};
        Map<String,Object> firstSummary=WorkerInspectionArtifact.write(firstDirectory,result,payload);
        Map<String,Object> secondSummary=WorkerInspectionArtifact.write(secondDirectory,result,payload);
        long weight=result.length*3L+payload.length;
        WorkerInspectionArtifact.TransferBudget budget=new WorkerInspectionArtifact.TransferBudget(2,weight);
        WorkerInspectionArtifact.Lease firstLease=budget.tryAcquireOperation();
        WorkerInspectionArtifact.Contents first=WorkerInspectionArtifact.read(firstDirectory,firstSummary,
                firstLease,Long.MAX_VALUE);
        assertEquals(1,budget.activeOperations());
        assertEquals(weight,budget.inFlightBytes());

        WorkerInspectionArtifact.Lease secondLease=budget.tryAcquireOperation();
        assertNotNull(secondLease);
        assertThrows(WorkerInspectionArtifact.CapacityException.class,()->WorkerInspectionArtifact.read(
                secondDirectory,secondSummary,secondLease,Long.MAX_VALUE));
        assertEquals(1,budget.activeOperations());
        assertEquals(weight,budget.inFlightBytes());

        first.close();
        assertEquals(0,budget.activeOperations());
        assertEquals(0,budget.inFlightBytes());
        try(WorkerInspectionArtifact.Contents second=WorkerInspectionArtifact.read(secondDirectory,secondSummary,
                budget.tryAcquireOperation(),Long.MAX_VALUE)) {
            assertEquals("{\"ready\":true}",new String(second.takeResult(),java.nio.charset.StandardCharsets.UTF_8));
            assertEquals(payload.length,second.takePayload().length);
        }
        assertEquals(0,budget.activeOperations());
        assertEquals(0,budget.inFlightBytes());
    }

    @Test void expiredReadReleasesOperationCapacity() throws Exception {
        Path directory=Files.createDirectory(temporary.resolve("expired"));
        Map<String,Object> summary=WorkerInspectionArtifact.write(directory,new byte[] {1},null);
        WorkerInspectionArtifact.TransferBudget budget=new WorkerInspectionArtifact.TransferBudget(1,16);
        WorkerInspectionArtifact.Lease lease=budget.tryAcquireOperation();
        assertThrows(WorkerInspectionArtifact.ReadTimeoutException.class,
                ()->WorkerInspectionArtifact.read(directory,summary,lease,System.nanoTime()-1));
        assertEquals(0,budget.activeOperations());
        assertEquals(0,budget.inFlightBytes());
        assertNotNull(budget.tryAcquireOperation());
    }

    @Test void rejectsCombinedOversizeAndReleasesLeaseAfterDigestOrFileFailures() throws Exception {
        Path directory=Files.createDirectory(temporary.resolve("invalid"));
        Map<String,Object> summary=WorkerInspectionArtifact.write(directory,new byte[] {1,2,3},new byte[] {4});
        WorkerInspectionArtifact.TransferBudget budget=new WorkerInspectionArtifact.TransferBudget(1,1024);
        Map<String,Object> staleIdentity=new LinkedHashMap<>(summary);
        staleIdentity.put("schemaVersion","att-worker-inspection-artifact/v0");
        WorkerInspectionArtifact.Lease identityLease=budget.tryAcquireOperation();
        assertThrows(IOException.class,()->WorkerInspectionArtifact.read(directory,staleIdentity,identityLease,Long.MAX_VALUE));
        assertEquals(0,budget.activeOperations());

        Map<String,Object> oversized=new LinkedHashMap<>(summary);
        oversized.put("resultBytes",WorkerInspectionArtifact.MAX_RESULT_BYTES+1);
        WorkerInspectionArtifact.Lease tooLargeLease=budget.tryAcquireOperation();
        assertThrows(WorkerInspectionArtifact.TooLargeException.class,
                ()->WorkerInspectionArtifact.read(directory,oversized,tooLargeLease,Long.MAX_VALUE));
        assertEquals(0,budget.activeOperations());

        Map<String,Object> badDigest=new LinkedHashMap<>(summary);
        badDigest.put("resultSha256",String.format(java.util.Locale.ROOT,"%064d",0));
        WorkerInspectionArtifact.Lease digestLease=budget.tryAcquireOperation();
        assertThrows(IOException.class,()->WorkerInspectionArtifact.read(directory,badDigest,digestLease,Long.MAX_VALUE));
        assertEquals(0,budget.activeOperations());
        assertEquals(0,budget.inFlightBytes());

        Files.write(directory.resolve("result.json"),new byte[] {1});
        WorkerInspectionArtifact.Lease truncatedLease=budget.tryAcquireOperation();
        assertThrows(WorkerInspectionArtifact.TooLargeException.class,
                ()->WorkerInspectionArtifact.read(directory,summary,truncatedLease,Long.MAX_VALUE));
        assertEquals(0,budget.activeOperations());
        assertEquals(0,budget.inFlightBytes());

        Files.write(directory.resolve("result.json"),new byte[] {1,2,3});
        Files.write(directory.resolve("unexpected.tmp"),new byte[] {1});
        WorkerInspectionArtifact.Lease unexpectedLease=budget.tryAcquireOperation();
        assertThrows(IOException.class,()->WorkerInspectionArtifact.read(directory,summary,unexpectedLease,Long.MAX_VALUE));
        assertEquals(0,budget.activeOperations());
        WorkerInspectionArtifact.Lease recovered=budget.tryAcquireOperation();
        assertNotNull(recovered);
        recovered.close();
    }

    @Test void rejectsSymlinkedArtifactFiles() throws Exception {
        Path directory=Files.createDirectory(temporary.resolve("symlink"));
        Map<String,Object> summary=WorkerInspectionArtifact.write(directory,new byte[] {1},null);
        Path target=temporary.resolve("target.json");
        Files.write(target,new byte[] {1});
        Files.delete(directory.resolve("result.json"));
        try { Files.createSymbolicLink(directory.resolve("result.json"),target); }
        catch(UnsupportedOperationException | IOException | SecurityException unavailable) {
            org.junit.jupiter.api.Assumptions.abort("Symlinks are unavailable on this test host");
        }
        WorkerInspectionArtifact.TransferBudget budget=new WorkerInspectionArtifact.TransferBudget(1,16);
        WorkerInspectionArtifact.Lease lease=budget.tryAcquireOperation();
        assertThrows(IOException.class,()->WorkerInspectionArtifact.read(directory,summary,lease,Long.MAX_VALUE));
        assertTrue(budget.inFlightBytes()==0);
        assertEquals(0,budget.activeOperations());
    }
}
