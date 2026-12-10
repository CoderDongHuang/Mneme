package com.mneme.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mneme.dto.ChatRequest;
import com.mneme.dto.ChatResponse;
import com.mneme.dto.ChatStopRequest;
import com.mneme.entity.ChatMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

@Service
public class ChatService {
    private static final Logger log = LoggerFactory.getLogger(ChatService.class);

    private final RestTemplate restTemplate;
    private final RedisTemplate<String, Object> redisTemplate;
    private final ObjectMapper objectMapper;
    private final ChatSessionService sessionService;
    private final ChatStreamMonitor streamMonitor;
    private final HttpClient streamClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RetrievalScopeService retrievalScope;
    @org.springframework.beans.factory.annotation.Autowired
    private UserSettingsService userSettings;

    @Value("${mneme.python-agent-url}")
    private String pythonAgentUrl;

    @Value("${mneme.internal-service-token}")
    private String internalServiceToken;

    public ChatService(
        RestTemplate restTemplate,
        RedisTemplate<String, Object> redisTemplate,
        ObjectMapper objectMapper,
        ChatSessionService sessionService,
        ChatStreamMonitor streamMonitor
    ) {
        this.restTemplate = restTemplate;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.sessionService = sessionService;
        this.streamMonitor = streamMonitor;
    }

    public record StopResult(String status) { }

    public StopResult stop(Long userId, ChatStopRequest request) {
        return new StopResult(sessionService.stopAnswer(userId, request.sessionId(), request.requestId(), request.answerGeneration()));
    }

    public ChatResponse chat(Long userId, ChatRequest request) {
        if (retrievalScope != null) retrievalScope.apply(userId, request);
        Long sessionId = parseSessionId(request.getSessionId());
        ChatSessionService.Exchange exchange = sessionService.prepareExchange(
            userId, sessionId, request.getRequestId(), request.getMessage()
        );
        ChatMessage assistant = exchange.assistantMessage();
        if (exchange.completed()) {
            ChatResponse replay = new ChatResponse();
            replay.setAnswer(assistant.getContent());
            replay.setSources(readSources(assistant.getSourcesJson()));
            return replay;
        }
        ChatResponse response;
        try {
            request.setConversationHistory(sessionService.conversationHistory(userId, sessionId, assistant.getId()));
            response = restTemplate.postForObject(
                pythonAgentUrl + "/api/v1/chat", request, ChatResponse.class
            );
            if (response == null) throw new IllegalStateException("Python Agent 返回空响应");
            finishAnswer(assistant.getId(), assistant.getAnswerGeneration(), response.getAnswer(),
                serializeSources(response.getSources()), response.getPendingMemories(), response.getMemoryCompletion());
            if (response.getMemoryCompletion() != null || (response.getPendingMemories() != null && !response.getPendingMemories().isEmpty())) {
                response.setMemoryStatus("queued");
                response.setPendingMemories(java.util.List.of());
            }
        } catch (Exception error) {
            sessionService.failMessage(assistant.getId(), assistant.getAnswerGeneration(), "", error.getClass().getSimpleName());
            throw error;
        }
        try {
            redisTemplate.opsForValue().set(
                "mneme:last-answer:" + userId, response.getAnswer(), 30, TimeUnit.MINUTES
            );
        } catch (Exception error) {
            log.debug("Redis 缓存不可用: {}", error.getMessage());
        }
        return response;
    }

    public StreamingResponseBody stream(Long userId, ChatRequest request) {
        if (retrievalScope != null) retrievalScope.apply(userId, request);
        Long sessionId = parseSessionId(request.getSessionId());
        ChatSessionService.Exchange exchange = sessionService.prepareExchange(
            userId, sessionId, request.getRequestId(), request.getMessage()
        );
        ChatMessage assistant = exchange.assistantMessage();
        if (exchange.completed()) {
            return output -> replayStream(assistant, output);
        }
        return output -> proxyStream(userId, sessionId, assistant.getId(), assistant.getAnswerGeneration(), request, output);
    }

    private java.util.List<ChatResponse.Source> readSources(String value) {
        if (value == null || value.isBlank()) return java.util.List.of();
        try { return objectMapper.readValue(value, objectMapper.getTypeFactory().constructCollectionType(java.util.List.class, ChatResponse.Source.class)); }
        catch (Exception ignored) { return java.util.List.of(); }
    }

    private String serializeSources(java.util.List<ChatResponse.Source> sources) {
        try { return objectMapper.writeValueAsString(sources == null ? java.util.List.of() : sources); }
        catch (Exception error) { throw new IllegalStateException("引用保存失败", error); }
    }

    private void replayStream(ChatMessage assistant, OutputStream output) throws java.io.IOException {
        String answer = assistant.getContent();
        String meta = objectMapper.writeValueAsString(java.util.Map.of("sources", readSources(assistant.getSourcesJson())));
        writeFrame(output, "meta", meta);
        String token = objectMapper.writeValueAsString(java.util.Map.of("content", answer));
        writeFrame(output, "token", token);
        writeFrame(output, "done", "{\"ok\":true,\"replayed\":true}");
        output.flush();
    }

    private void writeFrame(OutputStream output, String event, String json) throws java.io.IOException {
        com.mneme.dto.ChatStreamContract.read(event, json, false);
        output.write(("event: " + event + "\ndata: " + json + "\n\n").getBytes(StandardCharsets.UTF_8));
    }

    private void proxyStream(Long userId, Long sessionId, Long assistantMessageId, long generation, ChatRequest request, OutputStream output) {
        ChatStreamMonitor.Control control = null;
        StringBuilder answer = new StringBuilder();
        String sourcesJson = "[]";
        boolean completed = false;
        boolean failed = false;
        java.util.List<ChatResponse.PendingMemory> candidates = java.util.List.of();
        JsonNode completion = null;
        try {
            control = streamMonitor.watch(assistantMessageId, generation, output);
            control.frame("start", objectMapper.writeValueAsString(java.util.Map.of(
                "session_id", sessionId.toString(), "request_id", request.getRequestId(), "answer_generation", generation)));
            request.setConversationHistory(sessionService.conversationHistory(userId, sessionId, assistantMessageId));
            var builder = HttpRequest.newBuilder(URI.create(pythonAgentUrl + "/api/v1/chat/stream"))
                .header("Content-Type", "application/json")
                .header("X-Internal-Service-Token", internalServiceToken)
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(request)));
            if (userSettings != null) {
                String model = userSettings.modelHeader(userId);
                if (!model.isEmpty()) builder.header("X-Mneme-Model", model);
            }
            control.check();
            var pending = streamClient.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
            control.response(pending);
            var response = pending.get();
            control.body(response.body());

            try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(response.body(), StandardCharsets.UTF_8)
            )) {
                if (response.statusCode() != 200) throw new IllegalStateException("AGENT_UNAVAILABLE");
                SseEvent event;
                while ((event = readEvent(reader)) != null) {
                    control.check();
                    JsonNode payload = com.mneme.dto.ChatStreamContract.read(event.type(), event.data(), true);
                    switch (event.type()) {
                        case "token" -> answer.append(payload.path("content").asText(""));
                        case "meta" -> sourcesJson = payload.path("sources").isArray() ? payload.path("sources").toString() : "[]";
                        case "memory" -> candidates = payload.path("pending").isArray()
                            ? objectMapper.convertValue(payload.path("pending"), objectMapper.getTypeFactory()
                                .constructCollectionType(java.util.List.class, ChatResponse.PendingMemory.class))
                            : java.util.List.of();
                        case "completion" -> completion = payload.path("input");
                        case "done" -> {
                            control.frame("phase", "{\"stage\":\"persisting\"}");
                            finishAnswer(assistantMessageId, generation, answer.toString(), sourcesJson, candidates, completion);
                            completed = true;
                            control.close();
                            if (completion != null || !candidates.isEmpty()) control.frame("memory", "{\"pending\":[],\"status\":\"queued\"}");
                        }
                        case "error" -> {
                            String code = payload.path("code").asText("AGENT_ERROR");
                            if (!java.util.Set.of("MODEL_ERROR", "MODEL_TIMEOUT", "GROUNDING_FAILED", "MEMORY_FAILED").contains(code)) code = "AGENT_ERROR";
                            sessionService.failMessage(assistantMessageId, generation, answer.toString(), code);
                            failed = true;
                            control.close();
                        }
                        default -> { }
                    }
                    // Uncommitted candidates must not expose confirmation buttons or report success.
                    if (!java.util.Set.of("memory", "completion").contains(event.type())) control.frame(event.type(), objectMapper.writeValueAsString(payload));
                    // Browser stops reading on done. Never wait for provider EOF to persist.
                    if (completed || failed) break;
                }
            }
            if (!completed && !failed) throw new IllegalStateException("INCOMPLETE_RESPONSE");
        } catch (Exception error) {
            if (completed) return; // Delivery failure cannot roll back a committed answer.
            String code = control == null ? "STREAM_CAPACITY_EXCEEDED" : control.reason();
            if (control != null) control.close();
            Throwable cause = error;
            while ((cause instanceof java.util.concurrent.ExecutionException || cause instanceof java.util.concurrent.CompletionException)
                && cause.getCause() != null) cause = cause.getCause();
            if (cause instanceof InterruptedException) Thread.currentThread().interrupt();
            try {
                var state = sessionService.answerState(assistantMessageId);
                if (state != null && state.generation() == generation && "stopped".equals(state.status())) code = "USER_STOPPED";
                if (code == null) code = cause instanceof java.net.http.HttpTimeoutException ? "MODEL_TIMEOUT"
                    : cause instanceof com.fasterxml.jackson.core.JsonProcessingException
                        || (cause instanceof IllegalArgumentException && "INVALID_CHAT_EVENT".equals(cause.getMessage()))
                        ? "INVALID_CHAT_EVENT" : cause.getClass().getSimpleName();
                if ("USER_STOPPED".equals(code)) sessionService.saveStoppedPartial(assistantMessageId, generation, answer.toString(), sourcesJson);
                else sessionService.failMessage(assistantMessageId, generation, answer.toString(), code);
            }
            catch (Exception persistenceError) { log.error("SSE 状态保存异常: messageId={}, errorType={}", assistantMessageId, persistenceError.getClass().getSimpleName()); }
            log.error("SSE 转发失败: userId={}, sessionId={}, errorType={}", userId, sessionId, error.getClass().getSimpleName());
            try {
                String payload = objectMapper.writeValueAsString(
                    java.util.Map.of("message", "USER_STOPPED".equals(code) ? "已停止生成"
                        : "INVALID_CHAT_EVENT".equals(code) ? "回答流格式异常，请重试" : "Agent 服务暂时不可用",
                        "code", code == null ? "AGENT_ERROR" : code)
                );
                String terminal = "USER_STOPPED".equals(code) ? "stopped" : "error";
                if (control != null) control.frame(terminal, payload);
                else {
                    writeFrame(output, terminal, payload);
                    output.flush();
                }
            } catch (Exception ignored) {
                // Client connection may already be closed.
            }
        } finally {
            if (control != null) control.close();
        }
    }

    private record SseEvent(String type, String data) { }

    private void finishAnswer(Long messageId, long generation, String answer, String sources,
                              java.util.List<ChatResponse.PendingMemory> candidates, JsonNode completion) {
        if (completion != null && !completion.isNull()) sessionService.finishAnswer(messageId, generation, answer, sources, candidates, completion);
        else if (candidates == null || candidates.isEmpty()) sessionService.finishAnswer(messageId, generation, answer, sources);
        else sessionService.finishAnswer(messageId, generation, answer, sources, candidates);
    }

    private SseEvent readEvent(BufferedReader reader) throws java.io.IOException {
        String type = "message";
        StringBuilder data = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.isEmpty()) {
                if (!data.isEmpty()) return new SseEvent(type, data.substring(0, data.length() - 1));
                type = "message";
            } else if (line.startsWith("event:")) type = line.substring(6).trim();
            else if (line.startsWith("data:")) {
                String value = line.substring(5);
                data.append(value.startsWith(" ") ? value.substring(1) : value).append('\n');
                if (data.length() > 2_000_000) throw new java.io.IOException("SSE event too large");
            }
        }
        return null; // An incomplete frame must not publish a terminal event.
    }

    private Long parseSessionId(String value) {
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("session_id 必须来自 Java 会话接口");
        }
    }
}
