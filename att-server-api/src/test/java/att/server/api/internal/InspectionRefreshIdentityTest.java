package att.server.api.internal;

import att.server.api.WorkerRequest;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class InspectionRefreshIdentityTest {
    @TempDir Path root;

    @Test void refreshEpochChangesOnlyTheDerivedLiveInspectionIdentity() throws Exception {
        WorkerRequest request=new WorkerRequest();
        request.config="config.yaml";
        request.environment="SIT";
        String original=InspectionRefreshIdentity.context(root,request);
        assertEquals(InspectionCacheIdentity.context(root,request),original,
                "ordinary requests keep the existing inspection identity");

        request.inspectionCacheEpoch="global=1;package=0";
        String refreshed=InspectionRefreshIdentity.context(root,request);
        assertNotEquals(original,refreshed);
        assertNotEquals(InspectionCacheIdentity.resource(root,request),InspectionRefreshIdentity.resource(root,request));
        assertNotEquals(InspectionCacheIdentity.requested(root,request),InspectionRefreshIdentity.requested(root,request));
    }
}
