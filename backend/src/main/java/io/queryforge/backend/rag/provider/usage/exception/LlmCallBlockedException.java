package io.queryforge.backend.rag.provider.usage.exception;

import lombok.Getter;

/**
 * The model was not called. Callers let this end the request: treating it as a failed rewrite would fall back to the
 * raw query and change evaluation scores without anyone noticing.
 */
@Getter
public class LlmCallBlockedException extends RuntimeException {

    private final Reason reason;

    public LlmCallBlockedException(Reason reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    /** The pipeline uses the same codes in llm_usage.py. */
    @Getter
    public enum Reason {
        DAILY_LIMIT_REACHED("llm_daily_limit_reached"),
        LIMIT_NOT_CONFIGURED("llm_daily_limit_not_configured"),
        PRICE_NOT_CONFIGURED("llm_price_not_configured"),
        USAGE_STORE_UNAVAILABLE("llm_usage_store_unavailable");

        private final String code;

        Reason(String code) {
            this.code = code;
        }
    }
}
