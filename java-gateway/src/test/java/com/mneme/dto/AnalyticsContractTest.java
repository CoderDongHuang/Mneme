package com.mneme.dto;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mneme.controller.LearningAnalyticsController;
import com.mneme.service.LearningAnalyticsService;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AnalyticsContractTest {
    private final ObjectMapper mapper = new ObjectMapper();

    private JsonNode definitions() throws Exception {
        return mapper.readTree(Path.of("../contracts/analytics.schema.json").toFile()).get("$defs");
    }

    @Test
    void javaAndBrowserAgreeOnAnalyticsCases() throws Exception {
        var definitions = definitions();
        var cases = mapper.readTree(Path.of("../contracts/analytics.cases.json").toFile());
        for (var item : cases) {
            assertEquals(item.path("valid").asBoolean(), SchemaContract.matches(
                definitions.get(item.path("schema").asText()), item.get("data"), definitions), item.path("id").asText());
        }
    }

    @Test
    void analyticsEndpointsSerializeActualGatewayResponses() throws Exception {
        var summary = Map.of(
            "window_days", 7,
            "topics", List.of(Map.of("topic", "代数", "observations", 4, "average_score", 75, "success_rate", 0.75)),
            "daily", List.of(Map.of("day", "2026-11-29", "event_type", "quiz", "observations", 2, "average_score", 81)),
            "feedback_summary", List.of(),
            "feedback", List.of(Map.of("id", 3, "message_id", 44, "outcome", "helpful", "citation_rating", "correct", "reason", "none", "note", "清晰")),
            "answers", List.of(Map.of("id", 44, "excerpt", "回答摘录")),
            "trace_quality", Map.of("status", "available", "sampled_trace_rows", 12, "truncated", false));
        var service = mock(LearningAnalyticsService.class);
        when(service.summary(7L, 7)).thenReturn(summary);
        var mvc = MockMvcBuilders.standaloneSetup(new LearningAnalyticsController(service))
            .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();
        var definitions = definitions();

        assertTrue(SchemaContract.matches(definitions.get("AnalyticsSummary"),
            data(mvc, get("/api/v1/analytics?days=7")), definitions));
        assertTrue(SchemaContract.matches(definitions.get("FeedbackMutationReceipt"),
            data(mvc, put("/api/v1/analytics/feedback")
                .contentType("application/json")
                .content("{\"message_id\":44,\"outcome\":\"helpful\",\"citation_rating\":\"correct\",\"reason\":\"none\",\"note\":\"清晰\"}")), definitions));
        assertTrue(SchemaContract.matches(definitions.get("FeedbackMutationReceipt"),
            data(mvc, delete("/api/v1/analytics/feedback/3")), definitions));

        verify(service).summary(7L, 7);
        verify(service).feedback(7L, 44L, "helpful", "correct", "none", "清晰");
        verify(service).deleteFeedback(7L, 3L);
        verifyNoMoreInteractions(service);
    }

    private JsonNode data(MockMvc mvc, org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request) throws Exception {
        var bytes = mvc.perform(request.requestAttr("userId", 7L)).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsByteArray();
        return mapper.readTree(bytes).get("data");
    }
}
