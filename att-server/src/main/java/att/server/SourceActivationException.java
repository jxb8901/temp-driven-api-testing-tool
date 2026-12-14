package att.server;

/** A fail-closed source activation failure retained by the legacy transaction journal. */
final class SourceActivationException extends RuntimeException {
    final String code;

    SourceActivationException(String code) {
        super("Source activation was rejected");
        this.code = code != null && code.matches("ATT-[A-Z0-9-]{3,80}")
                ? code : "ATT-CONFIG-ACTIVATION-FAILED";
    }
}
