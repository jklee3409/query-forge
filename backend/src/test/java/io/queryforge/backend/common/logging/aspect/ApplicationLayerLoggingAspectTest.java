package io.queryforge.backend.common.logging.aspect;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionRequest;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult;
import io.queryforge.backend.rag.provider.chat.gateway.ChatModelGateway;
import io.queryforge.backend.rag.provider.environment.model.ChatModelSettings.Stage;
import io.queryforge.backend.rag.provider.environment.service.RuntimeEnvService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(OutputCaptureExtension.class)
class ApplicationLayerLoggingAspectTest {

    private static final String SECRET = "fixture-secret-value";
    private final Logger logger = (Logger) LoggerFactory.getLogger(ApplicationLayerLoggingAspect.class);
    private Level level;

    @BeforeEach
    void useTheConfiguredDebugLevel() {
        level = logger.getLevel();
        logger.setLevel(Level.DEBUG);
    }

    @AfterEach
    void restoreLevel() {
        logger.setLevel(level);
    }

    @Test
    void doesNotLogValuesReadFromTheEnvironment(CapturedOutput output) {
        RuntimeEnvService environment = proxy(new RuntimeEnvService(null) {
            @Override
            public String get(String key) {
                return SECRET;
            }
        });

        assertThat(environment.get("OPENAI_API_KEY")).isEqualTo(SECRET);
        assertThat(environment.getOrDefault("OPENAI_API_KEY", "")).isEqualTo(SECRET);

        assertThat(output).doesNotContain(SECRET);
    }

    @Test
    void logsModelRequestsWithoutTheApiKey(CapturedOutput output) {
        ChatModelGateway gateway = proxy(new ChatModelGateway(null, null, null, null) {
            @Override
            public ChatCompletionResult complete(ChatCompletionRequest request) {
                return null;
            }
        });

        gateway.complete(new ChatCompletionRequest(Stage.ANSWER, "openai", "model-1", "http://127.0.0.1:1", SECRET,
                "system prompt", "user prompt", 0.1d, 10, Duration.ofSeconds(1)));

        assertThat(output).contains("model-1").doesNotContain(SECRET);
    }

    private <T> T proxy(T target) {
        AspectJProxyFactory factory = new AspectJProxyFactory(target);
        factory.setProxyTargetClass(true);
        factory.addAspect(new ApplicationLayerLoggingAspect(new ObjectMapper()));
        return factory.getProxy();
    }
}
