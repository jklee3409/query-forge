package io.queryforge.backend.rag.chat.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.queryforge.backend.rag.chat.answer.exception.GeminiServiceUnavailableException;
import io.queryforge.backend.rag.chat.dto.ChatDtos;
import io.queryforge.backend.rag.chat.service.RagService;
import io.queryforge.backend.rag.eval.report.controller.EvalReportController;
import io.queryforge.backend.rag.eval.report.dto.EvalReportDtos;
import io.queryforge.backend.rag.eval.report.service.EvalReportService;
import io.queryforge.backend.rag.provider.usage.exception.LlmCallBlockedException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.hamcrest.Matchers.contains;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = {RagController.class, EvalReportController.class})
@AutoConfigureMockMvc(addFilters = false)
class RagControllerWebTest {

    private static final String DOMAIN_ID = "11111111-1111-1111-1111-111111111111";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private RagService ragService;

    @MockitoBean
    private EvalReportService evalReportService;

    @Test
    void askEndpointReturnsTracePayload() throws Exception {
        UUID queryId = UUID.randomUUID();
        when(ragService.ask(any())).thenReturn(
                new ChatDtos.AskResponse(
                        queryId,
                        "answer",
                        "final query",
                        "raw query",
                        true,
                        List.of(),
                        List.of(),
                        List.of(),
                        objectMapper.createArrayNode(),
                        "gemini-2.5-flash-lite",
                        List.of(),
                        List.of(),
                        null,
                        Map.of("totalMs", 12L),
                        null
                )
        );

        mockMvc.perform(post("/api/chat/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "query": "스프링 시큐리티 필터 체인 순서가 궁금해요",
                                  "domainId": "11111111-1111-1111-1111-111111111111"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.onlineQueryId").value(queryId.toString()))
                .andExpect(jsonPath("$.answer").value("answer"))
                .andExpect(jsonPath("$.rewriteApplied").value(true));
    }

    @Test
    void askEndpointReturnsGeminiServiceUnavailableProblemDetail() throws Exception {
        when(ragService.ask(any())).thenThrow(new GeminiServiceUnavailableException(
                "gemini-2.5-flash-lite",
                503,
                2
        ));

        mockMvc.perform(post("/api/chat/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "query": "스프링 시큐리티 필터 체인 순서가 궁금해요",
                                  "domainId": "11111111-1111-1111-1111-111111111111"
                                }
                                """))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.errorCode").value("GEMINI_SERVICE_UNAVAILABLE"))
                .andExpect(jsonPath("$.detail").value("Gemini 모델에 문제가 발생하였습니다. 잠시 후 다시 시도해주세요."))
                .andExpect(jsonPath("$.retryMessage").value("Gemini 모델에 문제가 발생하였습니다. 답변을 다시 생성 중입니다"))
                .andExpect(jsonPath("$.attempts").value(2))
                .andExpect(jsonPath("$.retryable").value(true))
                .andExpect(jsonPath("$.provider").value("gemini"))
                .andExpect(jsonPath("$.model").value("gemini-2.5-flash-lite"))
                .andExpect(jsonPath("$.statusCode").value(503))
                .andExpect(jsonPath("$.code").doesNotHaveJsonPath());
    }

    @ParameterizedTest
    @CsvSource({"DAILY_LIMIT_REACHED, 429, llm_daily_limit_reached", "PRICE_NOT_CONFIGURED, 503, llm_price_not_configured"})
    void blockedLlmCallReturnsItsReason(LlmCallBlockedException.Reason reason, int status, String code) throws Exception {
        when(ragService.ask(any())).thenThrow(new LlmCallBlockedException(reason, "모델을 부르지 않았습니다.", null));

        mockMvc.perform(post("/api/chat/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"query":"filter chain", "domainId": "11111111-1111-1111-1111-111111111111"}
                                """))
                .andExpect(status().is(status))
                .andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.detail").value("모델을 부르지 않았습니다."));
    }

    @ParameterizedTest
    @MethodSource("unexpectedFailures")
    void unexpectedFailureHidesItsMessage(RuntimeException failure) throws Exception {
        when(ragService.ask(any())).thenThrow(failure);

        ask("""
                {"query":"filter chain", "domainId": "11111111-1111-1111-1111-111111111111"}
                """)
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("chat_failed"))
                .andExpect(jsonPath("$.detail").value("질문을 처리하지 못했습니다. 잠시 후 다시 시도해 주세요."));
    }

    static Stream<RuntimeException> unexpectedFailures() {
        return Stream.of(
                new IllegalStateException("dense query embedding failed: Traceback"),
                new IllegalArgumentException("chat model base URL is not a valid HTTP URL"),
                new DataAccessResourceFailureException("SELECT secret FROM table")
        );
    }

    @ParameterizedTest
    @MethodSource("invalidRequests")
    void invalidRequestNamesTheWrongField(String body, String field, String message) throws Exception {
        ask(body)
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("invalid_request"))
                .andExpect(jsonPath("$.errors.length()").value(1))
                .andExpect(jsonPath("$.errors[0].field").value(field))
                .andExpect(jsonPath("$.errors[0].message").value(message));
        verifyNoInteractions(ragService);
    }

    static Stream<Arguments> invalidRequests() {
        return Stream.of(
                arguments(body("  ", DOMAIN_ID), "query", "질문을 입력해 주세요."),
                arguments(body("가".repeat(1001), DOMAIN_ID), "query", "질문은 1,000자까지 쓸 수 있습니다."),
                arguments("{\"domainId\": \"" + DOMAIN_ID + "\"}", "query", "질문을 입력해 주세요."),
                arguments("{\"query\": \"filter chain\"}", "domainId", "도메인을 선택해 주세요."),
                arguments(body("filter chain", "spring"), "domainId", "값의 형식이 올바르지 않습니다."),
                arguments("""
                        {"query": "filter chain", "domainId": "%s", "sessionId": "%s"}
                        """.formatted(DOMAIN_ID, "s".repeat(201)), "sessionId", "세션 ID는 200자까지 쓸 수 있습니다.")
        );
    }

    @Test
    void everyWrongFieldIsListed() throws Exception {
        ask("{}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[*].field").value(contains("domainId", "query")));
    }

    @Test
    void queryOfTheMaximumLengthIsAccepted() throws Exception {
        ask(body("가".repeat(1000), DOMAIN_ID)).andExpect(status().isOk());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{\"query\": \"filter", "not json"})
    void unreadableBodyIsABadRequest(String body) throws Exception {
        ask(body)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("malformed_request"))
                .andExpect(jsonPath("$.detail").value("요청 본문을 JSON으로 읽을 수 없습니다."))
                .andExpect(jsonPath("$.errors").doesNotHaveJsonPath());
    }

    @Test
    void unsupportedContentTypeKeepsItsStatus() throws Exception {
        mockMvc.perform(post("/api/chat/ask").contentType(MediaType.TEXT_PLAIN).content("filter chain"))
                .andExpect(status().isUnsupportedMediaType());
    }

    @Test
    void otherRagApisKeepTheirErrorFormat() throws Exception {
        when(evalReportService.readEvalReport("retrieval")).thenThrow(new IllegalStateException("report is broken"));

        mockMvc.perform(get("/api/eval/retrieval"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.title").value("Pipeline error"))
                .andExpect(jsonPath("$.detail").value("report is broken"))
                .andExpect(jsonPath("$.code").doesNotHaveJsonPath());
    }

    @Test
    void retrievalEvalEndpointReturnsLatestPayload() throws Exception {
        when(evalReportService.readEvalReport("retrieval")).thenReturn(
                new EvalReportDtos.EvalReportResponse("retrieval", objectMapper.readTree("{\"ok\":true}"))
        );

        mockMvc.perform(get("/api/eval/retrieval"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reportType").value("retrieval"))
                .andExpect(jsonPath("$.payload.ok").value(true));
    }

    private ResultActions ask(String body) throws Exception {
        return mockMvc.perform(post("/api/chat/ask").contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static String body(String query, String domainId) {
        return """
                {"query": "%s", "domainId": "%s"}
                """.formatted(query, domainId);
    }
}
