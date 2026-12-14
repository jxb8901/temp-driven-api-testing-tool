package att.server;

/** Server-side authorization rules for privileged system settings. */
final class SourceAuthorizationPolicy {
    private SourceAuthorizationPolicy() { }

    static boolean canWriteSystemSettings(boolean authenticationRequired, boolean systemSettingsWrite) {
        return authenticationRequired && systemSettingsWrite;
    }
}
