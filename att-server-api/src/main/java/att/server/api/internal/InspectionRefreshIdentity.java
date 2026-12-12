package att.server.api.internal;

import att.server.api.WorkerRequest;
import att.metrics.InspectionCacheKey;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;

/** Adds the Server's in-memory live-source refresh epoch to existing Worker cache identities. */
public final class InspectionRefreshIdentity {
    private InspectionRefreshIdentity() { }

    public static String context(Path root, WorkerRequest request) throws Exception {
        String context=InspectionCacheIdentity.context(root,request);
        String epoch=request.inspectionCacheEpoch;
        if(epoch==null||epoch.trim().isEmpty())return context;
        byte[] digest=MessageDigest.getInstance("SHA-256").digest((context+"\n"+epoch).getBytes(StandardCharsets.UTF_8));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
    }

    public static String resource(Path root, WorkerRequest request) throws Exception {
        return InspectionCacheKey.environment(context(root,request),request.environment,"resource");
    }

    public static String requested(Path root, WorkerRequest request) throws Exception {
        if("configuration".equals(request.inspectionType)&&!"source".equals(request.inspectionAction)) {
            if("files".equals(request.inspectionAction))return "";
            String environment="declared".equals(request.inspectionAction)?null:request.inspectionEnvironment;
            return InspectionCacheKey.environment(context(root,request),environment,"configuration");
        }
        return resource(root,request);
    }
}
