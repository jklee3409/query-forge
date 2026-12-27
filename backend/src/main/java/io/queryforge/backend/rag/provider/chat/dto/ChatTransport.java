package io.queryforge.backend.rag.provider.chat.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

public enum ChatTransport {
    @JsonProperty("http") HTTP,
    @JsonProperty("spring_ai") SPRING_AI
}
