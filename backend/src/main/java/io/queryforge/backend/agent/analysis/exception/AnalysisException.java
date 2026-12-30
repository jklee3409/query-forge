package io.queryforge.backend.agent.analysis.exception;

/** A problem the caller can act on. The message is safe to show and never carries SQL, paths or provider text. */
public class AnalysisException extends RuntimeException {

    public enum Code {
        NOT_FOUND("not_found"),
        INVALID_ARGUMENT("invalid_argument"),
        NOT_COMPARABLE("not_comparable"),
        CONFLICT("conflict"),
        UNAVAILABLE("unavailable");

        private final String value;

        Code(String value) {
            this.value = value;
        }

        public String value() {
            return value;
        }
    }

    private final Code code;

    public AnalysisException(Code code, String message) {
        super(message);
        this.code = code;
    }

    public AnalysisException(Code code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public Code code() {
        return code;
    }
}
