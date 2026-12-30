package io.queryforge.backend.rag.chat.exception;

import lombok.Getter;

import java.util.List;

/** The question is valid, but an administrator has to change the chat settings of the domain first. */
@Getter
public class ChatUnavailableException extends RuntimeException {

    private final Reason reason;
    private final List<String> blockingReasons;

    public ChatUnavailableException(Reason reason, List<String> blockingReasons) {
        super(reason.getCode() + ": " + String.join("; ", blockingReasons));
        this.reason = reason;
        this.blockingReasons = List.copyOf(blockingReasons);
    }

    public ChatUnavailableException(Reason reason) {
        this(reason, List.of());
    }

    @Getter
    public enum Reason {
        NOT_CONFIGURED("chat_not_configured", "이 도메인의 채팅 설정이 없습니다. Chat Settings에서 저장해 주세요."),
        DISABLED("chat_disabled", "이 도메인의 채팅이 꺼져 있습니다."),
        NOT_READY("chat_not_ready", "이 도메인은 아직 채팅할 준비가 되지 않았습니다. Chat Settings를 확인해 주세요.");

        private final String code;
        private final String message;

        Reason(String code, String message) {
            this.code = code;
            this.message = message;
        }
    }
}
