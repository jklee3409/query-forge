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
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = {RagController.class, EvalReportController.class})
@AutoConfigureMockMvc(addFilters = false)
class RagControllerWebTest {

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
                                  "query": "스프링 시큐리티 필터 체인 순서가 궁금해요"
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
                                  "query": "스프링 시큐리티 필터 체인 순서가 궁금해요"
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
                                {"query":"filter chain"}
                                """))
                .andExpect(status().is(status))
                .andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.detail").value("모델을 부르지 않았습니다."));
    }

    @Test
    void chatStateFailureIsAnInternalServerError() throws Exception {
        when(ragService.ask(any())).thenThrow(new IllegalStateException("answer failed"));

        mockMvc.perform(post("/api/chat/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"query":"filter chain"}
                                """))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.title").value("Pipeline error"))
                .andExpect(jsonPath("$.detail").value("answer failed"))
                .andExpect(jsonPath("$.errorCode").doesNotHaveJsonPath());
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
}
