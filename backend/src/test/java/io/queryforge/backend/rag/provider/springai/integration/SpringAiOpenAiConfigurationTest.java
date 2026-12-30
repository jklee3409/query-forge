package io.queryforge.backend.rag.provider.springai.integration;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.model.chat.client.autoconfigure.ChatClientAutoConfiguration;
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration;
import org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.annotation.ImportCandidates;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

class SpringAiOpenAiConfigurationTest {

    @Test
    void defaultConfigurationDoesNotCreateChatModel() throws Exception {
        var defaults = applicationDefaults();
        assertThat(defaults.getProperty("spring.ai.model.chat")).isEqualTo("none");

        new ApplicationContextRunner()
                .withPropertyValues(property(defaults, "spring.ai.model.chat"))
                .withConfiguration(AutoConfigurations.of(
                        OpenAiChatAutoConfiguration.class, ChatClientAutoConfiguration.class))
                .run(context -> assertThat(context).hasNotFailed()
                        .doesNotHaveBean(ChatModel.class)
                        .doesNotHaveBean(ChatClient.class));
        assertThat(ImportCandidates.load(AutoConfiguration.class, getClass().getClassLoader()).getCandidates())
                .noneMatch(name -> name.contains("google.genai"));
    }

    @Test
    void applicationNeverCreatesEmbeddingModel() throws Exception {
        new ApplicationContextRunner()
                .withPropertyValues(
                        property(applicationDefaults(), "spring.ai.model.embedding"),
                        "spring.ai.openai.api-key=fixture-key")
                .withConfiguration(AutoConfigurations.of(OpenAiEmbeddingAutoConfiguration.class))
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(EmbeddingModel.class));
    }

    private MockEnvironment applicationDefaults() throws IOException {
        var environment = new MockEnvironment();
        new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml"))
                .forEach(environment.getPropertySources()::addLast);
        return environment;
    }

    private String property(MockEnvironment environment, String key) {
        return key + "=" + environment.getRequiredProperty(key);
    }
}
