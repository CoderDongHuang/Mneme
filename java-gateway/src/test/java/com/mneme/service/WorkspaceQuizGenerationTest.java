package com.mneme.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

class WorkspaceQuizGenerationTest {
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final RestTemplate remote = mock(RestTemplate.class);
    private final AtomicReference<Map<String, Object>> saved = new AtomicReference<>();

    private WorkspaceService service() throws Exception {
        var service = spy(new WorkspaceService(jdbc, mapper, remote));
        ReflectionTestUtils.setField(service, "pythonAgentUrl", "http://agent");
        var transactions = mock(org.springframework.transaction.PlatformTransactionManager.class);
        when(transactions.getTransaction(any())).thenReturn(new org.springframework.transaction.support.SimpleTransactionStatus());
        ReflectionTestUtils.setField(service, "transactionManager", transactions);
        doReturn(Map.of("chunks", List.of(Map.of("content", "链式法则用于计算复合函数的导数", "metadata", Map.of()))))
            .when(service).debugRetrieval(7L, 4L, "导数", 3);
        when(jdbc.update(anyString(), any(Object[].class))).thenAnswer(invocation -> {
            if (invocation.<String>getArgument(0).startsWith("INSERT INTO knowledge_quiz")) {
                Object[] args = invocation.getArguments();
                Map<String, Object> quiz = new LinkedHashMap<>();
                quiz.put("id", 21L);
                quiz.put("title", "导数测验");
                quiz.put("questions_json", args[args.length - 2]);
                quiz.put("generation_json", args[args.length - 1]);
                saved.set(quiz);
            }
            return 1;
        });
        when(jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class)).thenReturn(21L);
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenAnswer(invocation ->
            invocation.<String>getArgument(0).contains("FOR UPDATE") ? List.of(Map.of("id", 7L)) : List.of(saved.get()));
        return service;
    }

    @Test
    void successfulModelSourceSurvivesListAndHidesAnswers() throws Exception {
        var service = service();
        when(remote.postForObject(anyString(), any(), eq(Map.class))).thenReturn(Map.of("questions", List.of(Map.of(
            "id", 1, "type", "choice", "prompt", "导数如何计算？", "options", List.of("链式法则", "忽略导数"),
            "answer", "0", "key_points", List.of("链式法则"), "evidence", "链式法则用于计算复合函数的导数"))));
        var quiz = service.generateQuiz(7L, Map.of("kb_id", 4, "topic", "导数"));
        assertThat(quiz.get("generation")).isEqualTo(service.quizzes(7L).get(0).get("generation"));
        assertThat(mapper.valueToTree(quiz.get("generation")).path("source").asText()).isEqualTo("model");
        assertThat(mapper.valueToTree(quiz.get("generation")).path("degraded").asBoolean()).isFalse();
        assertThat(quiz.get("questions_json").toString()).doesNotContain("answer", "key_points", "evidence");
        assertThat(quiz).doesNotContainKey("generation_json");
    }

    @ParameterizedTest
    @CsvSource({"timeout,timeout", "unavailable,service_unavailable", "json,invalid_json", "questions,invalid_questions"})
    void fallbackPersistsSanitizedReason(String failure, String expectedCode) throws Exception {
        var service = service();
        RuntimeException error = switch (failure) {
            case "timeout" -> new ResourceAccessException("private endpoint", new SocketTimeoutException("private key"));
            case "json" -> new HttpServerErrorException(HttpStatus.SERVICE_UNAVAILABLE, "private endpoint", null,
                "{\"detail\":{\"code\":\"invalid_json\"}}".getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
            case "questions" -> new IllegalArgumentException("private model response");
            default -> new ResourceAccessException("private endpoint");
        };
        when(remote.postForObject(anyString(), any(), eq(Map.class))).thenThrow(error);
        var quiz = service.generateQuiz(7L, Map.of("kb_id", 4, "topic", "导数"));
        assertThat(mapper.valueToTree(quiz.get("generation")).path("error_code").asText()).isEqualTo(expectedCode);
        assertThat(mapper.valueToTree(quiz.get("generation")).path("source").asText()).isEqualTo("local_fallback");
        assertThat(mapper.valueToTree(quiz.get("generation")).path("degraded").asBoolean()).isTrue();
        assertThat(quiz.get("generation")).isEqualTo(service.quizzes(7L).get(0).get("generation"));
        assertThat(saved.get().get("generation_json").toString()).doesNotContain("private");
    }

    @Test
    void invalidModelAnswerTriggersFallback() throws Exception {
        var service = service();
        when(remote.postForObject(anyString(), any(), eq(Map.class))).thenReturn(Map.of("questions", List.of(Map.of(
            "type", "choice", "prompt", "无效答案题目", "options", List.of("甲", "乙"), "answer", "9",
            "key_points", List.of("甲"), "evidence", "甲"))));
        var quiz = service.generateQuiz(7L, Map.of("kb_id", 4, "topic", "导数"));
        assertThat(mapper.valueToTree(quiz.get("generation")).path("error_code").asText()).isEqualTo("invalid_questions");
    }

    @Test
    void olderQuizzesRemainReadableWithUnknownSource() throws Exception {
        var service = service();
        saved.set(Map.of("id", 21L, "title", "旧测验", "questions_json", "[]"));
        var generation = mapper.valueToTree(service.quizzes(7L).get(0).get("generation"));
        assertThat(generation.path("source").asText()).isEqualTo("unknown");
        assertThat(generation.path("degraded").isNull()).isTrue();
    }

    @Test
    void archiveImportPreservesSourceAndSupportsLegacyRecords() throws Exception {
        var service = service();
        var metadata = Map.of("source", "local_fallback", "degraded", true, "error_code", "timeout");
        service.importData(7L, Map.of("quizzes", List.of(Map.of("id", 21, "title", "导入测验",
            "questions_json", "[]", "generation_json", metadata))));
        assertThat(mapper.readTree(saved.get().get("generation_json").toString()).path("error_code").asText()).isEqualTo("timeout");
        service.importData(7L, Map.of("quizzes", List.of(Map.of("id", 22, "title", "旧测验", "questions_json", "[]"))));
        assertThat(mapper.readTree(saved.get().get("generation_json").toString()).path("source").asText()).isEqualTo("unknown");
    }
}
