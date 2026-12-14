package att.server;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SourceAuthorizationPolicyTest {
    @Test void systemSettingsRequireTheIndependentAuthenticatedCapability() {
        assertTrue(SourceAuthorizationPolicy.canWriteSystemSettings(true,true));
        assertFalse(SourceAuthorizationPolicy.canWriteSystemSettings(true,false));
        assertFalse(SourceAuthorizationPolicy.canWriteSystemSettings(false,true));
    }
}
