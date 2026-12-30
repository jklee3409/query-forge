package io.queryforge.backend.rag.provider.usage.model;

import org.yaml.snakeyaml.Yaml;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/** {@code dailyLimitUsd} is null when no limit is configured. The pipeline reads the same file in llm_usage.py. */
public record LlmUsagePolicy(BigDecimal dailyLimitUsd, ZoneId timezone, Map<String, Price> prices) {

    public static final String FILE = "configs/app/llm_usage_policy.yml";

    public static LlmUsagePolicy parse(String yaml, String limitOverride) {
        if (!(new Yaml().load(yaml) instanceof Map<?, ?> root)) {
            throw new IllegalArgumentException(FILE + " is empty");
        }
        Map<String, Price> prices = new HashMap<>();
        if (root.get("model_prices") instanceof Map<?, ?> models) {
            models.forEach((model, value) -> {
                if (value instanceof Map<?, ?> price) {
                    prices.put(key(String.valueOf(model)), new Price(
                            amount(price.get("input_usd_per_million_tokens")),
                            amount(price.get("output_usd_per_million_tokens"))
                    ));
                }
            });
        }
        Object limit = limitOverride == null || limitOverride.isBlank()
                ? root.get("daily_cost_limit_usd") : limitOverride;
        return new LlmUsagePolicy(amount(limit), ZoneId.of(String.valueOf(root.get("timezone"))), prices);
    }

    public Optional<Price> price(String model) {
        return Optional.ofNullable(prices.get(key(model)))
                .filter(price -> price.input() != null && price.output() != null);
    }

    private static String key(String model) {
        String name = model.trim().toLowerCase(Locale.ROOT);
        return name.startsWith("models/") ? name.substring("models/".length()) : name;
    }

    private static BigDecimal amount(Object value) {
        if (value == null || String.valueOf(value).isBlank()) {
            return null;
        }
        BigDecimal amount = new BigDecimal(String.valueOf(value).trim());
        if (amount.signum() < 0) {
            throw new IllegalArgumentException("negative amount: " + amount);
        }
        return amount;
    }

    /** US dollars per million tokens. */
    public record Price(BigDecimal input, BigDecimal output) {

        public BigDecimal cost(long inputTokens, long outputTokens) {
            return input.multiply(BigDecimal.valueOf(inputTokens))
                    .add(output.multiply(BigDecimal.valueOf(outputTokens)))
                    .movePointLeft(6)
                    .setScale(8, RoundingMode.CEILING);
        }
    }
}
