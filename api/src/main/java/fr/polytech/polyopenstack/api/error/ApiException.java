package fr.polytech.polyopenstack.api.error;

import java.util.Map;

/**
 * An error returned to the console as {@code {code, message, details}} (docs/ARCHITECTURE.md
 * section 11.2, docs/adr/0020). The message is shown to the user as is.
 */
public class ApiException extends RuntimeException {

    private final int status;
    private final String code;
    private final transient Map<String, Object> details;

    public ApiException(int status, String code, String message) {
        this(status, code, message, Map.of());
    }

    public ApiException(int status, String code, String message, Map<String, Object> details) {
        super(message);
        this.status = status;
        this.code = code;
        this.details = details;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    public Map<String, Object> details() {
        return details;
    }

    public ErrorBody body() {
        return new ErrorBody(code, getMessage(), details);
    }

    public static ApiException invalid(String message) {
        return new ApiException(400, "INVALID", message);
    }

    public static ApiException invalid(String field, String message) {
        return new ApiException(400, "INVALID", message, Map.of("fields", Map.of(field, message)));
    }
}
