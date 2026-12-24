package att.server.api;

import java.util.List;

/** Stable error envelope returned by the v1 REST API. */
public final class ApiError {
    public Error error;
    public String requestId;
    public List<ResourceInspection.Diagnostic> diagnostics;
    public Boolean diagnosticsTruncated;
    public Integer diagnosticsOmitted;
    public ApiError() { }
    public static final class Error {
        public String code;
        public String summary;
        public String detail;
        public String requestId;
        public Error() { }
    }
}
