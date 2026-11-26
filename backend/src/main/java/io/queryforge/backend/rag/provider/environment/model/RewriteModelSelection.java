package io.queryforge.backend.rag.provider.environment.model;

import java.util.Locale;
import java.util.function.Function;

public record RewriteModelSelection(String provider, String model) {

    public RewriteModelSelection {
        if (!"gemini".equals(provider) && !"openai".equals(provider)) {
            throw new IllegalArgumentException("llm_model has no supported Java rewrite provider in the catalog: " + model);
        }
    }

    public String apiKey(Function<String, String> readEnv) {
        String common = configuredProvider(readEnv.apply("QUERY_FORGE_LLM_PROVIDER"), "gemini");
        String rewrite = configuredProvider(readEnv.apply("QUERY_FORGE_LLM_REWRITE_PROVIDER"), common);
        String key = provider.equals(rewrite) ? firstKey(readEnv, "QUERY_FORGE_LLM_REWRITE_API_KEY") : "";
        if (!key.isEmpty()) {
            return key;
        }
        key = "openai".equals(provider)
                ? firstKey(readEnv, "QUERY_FORGE_LLM_OPENAI_API_KEY", "OPENAI_API_KEY")
                : firstKey(readEnv, "QUERY_FORGE_LLM_GEMINI_API_KEY", "QUERY_FORGE_GEMINI_API_KEY", "GEMINI_API_KEY", "GOOGLE_API_KEY");
        if (!key.isEmpty()) {
            return key;
        }
        return provider.equals(common) ? firstKey(readEnv, "QUERY_FORGE_LLM_API_KEY") : "";
    }

    private static String configuredProvider(String configured, String fallback) {
        if (configured == null || configured.isBlank()) {
            return fallback;
        }
        String normalized = configured.trim().toLowerCase(Locale.ROOT).replace('_', '-');
        return "gemini-native".equals(normalized) ? "gemini" : normalized;
    }

    private static String firstKey(Function<String, String> readEnv, String... keys) {
        for (String key : keys) {
            String value = readEnv.apply(key);
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return "";
    }
}
