package io.queryforge.backend.rag.embedding.configuration;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * @param startTimeout   모델을 올리는 첫 요청이 기다리는 시간
 * @param requestTimeout 모델이 올라온 뒤 요청 하나가 기다리는 시간
 * @param idleTimeout    요청이 없을 때 프로세스가 스스로 끝나기까지의 시간
 */
@ConfigurationProperties(prefix = "query-forge.embedding.worker")
public record EmbeddingWorkerProperties(
        boolean enabled,
        Duration startTimeout,
        Duration requestTimeout,
        Duration idleTimeout
) {
}
