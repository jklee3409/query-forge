package io.queryforge.backend.agent.mcp.tool;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.module.SimpleModule;
import io.modelcontextprotocol.server.McpStatelessServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.Page;
import io.queryforge.backend.agent.analysis.exception.AnalysisException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

import static io.queryforge.backend.agent.analysis.exception.AnalysisException.Code.INVALID_ARGUMENT;
import static io.queryforge.backend.agent.analysis.exception.AnalysisException.Code.UNAVAILABLE;

/** Turns service results into tool responses with a size limit and a fixed error format. */
public final class McpToolResponses {

    static final int MAX_JSON_CHARS = 12_000;

    private static final Logger log = LoggerFactory.getLogger(McpToolResponses.class);

    private final ObjectMapper mapper;

    public McpToolResponses(ObjectMapper mapper) {
        this.mapper = mapper.copy()
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .registerModule(new SimpleModule().addSerializer(Double.class, new RoundedDoubleSerializer())
                        .addSerializer(double.class, new RoundedDoubleSerializer()));
    }

    CallToolResult single(Supplier<?> call) {
        return guard(() -> write(call.get()));
    }

    /** Drops items from the end until the response fits, and says so through {@link Page#truncated()}. */
    <R, T> CallToolResult paged(Supplier<R> call, Function<R, Page<T>> page, PageReplacer<R, T> replacer) {
        return guard(() -> {
            R result = call.get();
            Page<T> full = page.apply(result);
            String json = write(result);
            for (int size = full.items().size() - 1; size >= 0 && json.length() > MAX_JSON_CHARS; size--) {
                json = write(replacer.replace(result,
                        new Page<>(List.copyOf(full.items().subList(0, size)), full.totalCount(), true)));
            }
            return json;
        });
    }

    /**
     * Tool methods answer every failure themselves. What is left comes from the library converting the arguments, and
     * its message names Java types.
     */
    public static SyncToolSpecification withArgumentErrors(SyncToolSpecification specification) {
        return SyncToolSpecification.builder()
                .tool(specification.tool())
                .callHandler((context, request) -> {
                    CallToolResult result = specification.callHandler().apply(context, request);
                    boolean ownError = result.content().stream()
                            .anyMatch(content -> content instanceof TextContent text && text.text().startsWith("{\"error\":"));
                    return Boolean.TRUE.equals(result.isError()) && !ownError
                            ? error(INVALID_ARGUMENT, "인자의 형식이 맞지 않습니다.")
                            : result;
                })
                .build();
    }

    static CallToolResult error(AnalysisException.Code code, String message) {
        ObjectMapper plain = new ObjectMapper();
        String json = plain.createObjectNode()
                .set("error", plain.createObjectNode().put("code", code.value()).put("message", message))
                .toString();
        return CallToolResult.builder().isError(true).addTextContent(json).build();
    }

    static UUID requiredId(String name, String value) {
        UUID id = optionalId(name, value);
        if (id == null) {
            throw new AnalysisException(INVALID_ARGUMENT, name + "가 필요합니다.");
        }
        return id;
    }

    static UUID optionalId(String name, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value.trim());
        } catch (IllegalArgumentException exception) {
            throw new AnalysisException(INVALID_ARGUMENT, name + "는 UUID 형식이어야 합니다.");
        }
    }

    static int limit(String name, Integer value, int defaultValue, int maximum) {
        if (value == null) {
            return defaultValue;
        }
        if (value < 1) {
            throw new AnalysisException(INVALID_ARGUMENT, name + "는 1 이상이어야 합니다.");
        }
        return Math.min(value, maximum);
    }

    private CallToolResult guard(Supplier<String> call) {
        try {
            return CallToolResult.builder().addTextContent(call.get()).build();
        } catch (AnalysisException exception) {
            if (exception.getCause() != null) {
                log.warn("MCP tool could not finish: {}", exception.getMessage(), exception);
            }
            return error(exception.code(), exception.getMessage());
        } catch (RuntimeException exception) {
            log.error("MCP tool failed", exception);
            return error(UNAVAILABLE, "조회하지 못했습니다. 자세한 원인은 서버 로그에 있습니다.");
        }
    }

    private String write(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("tool response could not be written", exception);
        }
    }

    @FunctionalInterface
    interface PageReplacer<R, T> {
        R replace(R result, Page<T> page);
    }

    /** Six decimals are enough to compare scores and keep responses short. */
    private static final class RoundedDoubleSerializer extends JsonSerializer<Double> {
        @Override
        public void serialize(Double value, JsonGenerator generator, SerializerProvider provider) throws IOException {
            if (value.isNaN() || value.isInfinite()) {
                generator.writeNull();
            } else {
                generator.writeNumber(BigDecimal.valueOf(value).setScale(6, RoundingMode.HALF_UP).doubleValue());
            }
        }
    }
}
