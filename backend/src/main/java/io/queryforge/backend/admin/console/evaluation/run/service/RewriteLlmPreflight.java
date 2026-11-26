package io.queryforge.backend.admin.console.evaluation.run.service;

import io.queryforge.backend.admin.console.runtime.service.ConsoleEnvironment;
import io.queryforge.backend.rag.provider.environment.model.RewriteModelSelection;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class RewriteLlmPreflight {

    private final ConsoleEnvironment environment;

    public void validateRewriteStageLlmConfig(RewriteModelSelection selection) {
        if (selection.apiKey(environment::readEnv).isBlank()) {
            throw new IllegalArgumentException(
                    "rewrite_enabled=true requires rewrite-stage LLM API key for " + selection.provider()
            );
        }
    }
}
