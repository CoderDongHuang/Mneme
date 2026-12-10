package com.mneme.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mneme.dto.ChatRequest;
import com.mneme.entity.ChatMessage;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestTemplate;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatStreamTerminalTest {
    @Test void historyReadFailureTerminatesPreparedAnswerWithoutCallingAgent() throws Exception {
        try (var fixture = new Fixture(success(), false)) {
            when(fixture.sessions.conversationHistory(7L, 9L, 2L)).thenThrow(new IllegalStateException("private SQL detail"));
            var output = new ByteArrayOutputStream(); fixture.run(output);
            assertThat(output.toString(StandardCharsets.UTF_8)).contains("event: error")
                .doesNotContain("event: token", "event: done", "private SQL detail");
            verify(fixture.sessions).failMessage(2L, 3L, "", "IllegalStateException");
            verify(fixture.sessions, never()).finishAnswer(anyLong(), anyLong(), anyString(), anyString());
        }
    }

    @Test void completeMemoryInputCommitsBeforeDoneAndNeverLeavesGateway() throws Exception {
        String body = "event: token\ndata: {\"content\":\"answer\"}\n\n"
            + "event: completion\ndata: {\"input\":{\"user_id\":\"7\",\"session_id\":\"9\",\"delivery_id\":\"request\",\"reference_time\":\"2026-11-06T00:00:00Z\",\"history\":[],\"answer\":\"answer\"}}\n\n"
            + "event: done\ndata: {\"ok\":true}\n\n";
        for (boolean fail : new boolean[]{false, true}) try (var fixture = new Fixture(body, false)) {
            var committed = new AtomicBoolean();
            doAnswer(call -> {
                assertThat(((com.fasterxml.jackson.databind.JsonNode) call.getArgument(5)).path("delivery_id").asText()).isEqualTo("request");
                if (fail) throw new IllegalStateException("private database detail");
                committed.set(true); return null;
            }).when(fixture.sessions).finishAnswer(eq(2L), eq(3L), eq("answer"), eq("[]"), anyList(), any());
            var output = new ByteArrayOutputStream() {
                @Override public synchronized void write(byte[] data, int offset, int length) {
                    if (new String(data, offset, length, StandardCharsets.UTF_8).contains("event: done")) assertThat(committed).isTrue();
                    super.write(data, offset, length);
                }
            };
            fixture.run(output);
            assertThat(output.toString(StandardCharsets.UTF_8)).doesNotContain("event: completion", "delivery_id", "history", "private database detail");
            if (fail) assertThat(output.toString(StandardCharsets.UTF_8)).contains("event: error").doesNotContain("event: done", "queued");
            else assertThat(output.toString(StandardCharsets.UTF_8)).contains("event: done", "queued");
        }
    }

    @Test void phasesAreForwardedAndPersistencePhasePrecedesCommitAndDone() throws Exception {
        String body = "event: phase\ndata: {\"stage\":\"generating\"}\n\n"
            + "event: phase\ndata: {\"stage\":\"verifying\"}\n\n" + success();
        try (var fixture = new Fixture(body, false)) {
            var output = new ByteArrayOutputStream();
            doAnswer(call -> {
                assertThat(output.toString(StandardCharsets.UTF_8)).contains("\"stage\":\"persisting\"")
                    .doesNotContain("event: done");
                return null;
            }).when(fixture.sessions).finishAnswer(eq(2L), eq(3L), eq("answer"), eq("[]"));
            fixture.run(output);
            String wire = output.toString(StandardCharsets.UTF_8);
            assertThat(wire.indexOf("generating")).isLessThan(wire.indexOf("verifying"));
            assertThat(wire.indexOf("verifying")).isLessThan(wire.indexOf("event: token"));
            assertThat(wire.indexOf("persisting")).isLessThan(wire.indexOf("event: done"));
            verify(fixture.sessions).finishAnswer(2L, 3L, "answer", "[]");
        }
    }

    private static String withCandidates() {
        return "event: token\ndata: {\"content\":\"answer\"}\n\n"
            + "event: memory\ndata: {\"pending\":[{\"temp_id\":\"m1\",\"content\":\"private candidate\",\"category\":\"preference\",\"confidence\":0.8}]}\n\n"
            + "event: done\ndata: {\"ok\":true}\n\n";
    }

    @Test void invalidUpstreamPayloadNeverCommitsOrPublishesDone() throws Exception {
        for (String frame : new String[]{
            "event: token\ndata: {\"content\":123}\n\n",
            "event: token\ndata: not-json-private\n\n",
            "event: done\ndata: {\"ok\":true} {\"private\":\"secret\"}\n\n",
            "event: meta\ndata: {\"sources\":null}\n\n",
            "event: memory\ndata: {\"pending\":[{\"content\":\"private\"}]}\n\n",
            "event: done\ndata: {}\n\n",
            "event: unknown\ndata: {\"content\":\"private\"}\n\n"}) {
            try (var fixture = new Fixture(frame + success(), false)) {
                var output = new ByteArrayOutputStream(); fixture.run(output);
                assertThat(output.toString(StandardCharsets.UTF_8)).contains("event: error", "INVALID_CHAT_EVENT")
                    .doesNotContain("event: done", "private", "123");
                verify(fixture.sessions, never()).finishAnswer(anyLong(), anyLong(), anyString(), anyString());
                verify(fixture.sessions, never()).finishAnswer(anyLong(), anyLong(), anyString(), anyString(), anyList());
                verify(fixture.sessions).failMessage(2L, 3L, "", "INVALID_CHAT_EVENT");
            }
        }
    }

    @Test void candidatesAreHandedOffBeforePublishingQueuedWithoutExposingUnstoredItems() throws Exception {
        try (var fixture = new Fixture(withCandidates(), true)) {
            var committed = new AtomicBoolean();
            doAnswer(call -> {
                java.util.List<com.mneme.dto.ChatResponse.PendingMemory> items = call.getArgument(4);
                assertThat(items).hasSize(1);
                assertThat(items.get(0).getTempId()).isEqualTo("m1");
                committed.set(true); return null;
            }).when(fixture.sessions).finishAnswer(eq(2L), eq(3L), eq("answer"), eq("[]"), anyList());
            var output = new ByteArrayOutputStream() {
                @Override public synchronized void write(byte[] data, int offset, int length) {
                    if (new String(data, offset, length, StandardCharsets.UTF_8).contains("event: memory"))
                        assertThat(committed).isTrue();
                    super.write(data, offset, length);
                }
            };
            fixture.run(output);
            String body = output.toString(StandardCharsets.UTF_8);
            assertThat(body).contains("\"pending\":[],\"status\":\"queued\"", "event: done")
                .doesNotContain("private candidate", "m1");
            assertThat(body.indexOf("event: memory")).isLessThan(body.indexOf("event: done"));
            verify(fixture.sessions, never()).failMessage(anyLong(), anyLong(), anyString(), anyString());
        }
    }

    @Test void failedHandoffNeverPublishesQueuedOrDone() throws Exception {
        try (var fixture = new Fixture(withCandidates(), false)) {
            doThrow(new IllegalStateException("private database detail")).when(fixture.sessions)
                .finishAnswer(anyLong(), anyLong(), anyString(), anyString(), anyList());
            var output = new ByteArrayOutputStream(); fixture.run(output);
            assertThat(output.toString(StandardCharsets.UTF_8)).contains("event: error")
                .doesNotContain("queued", "event: memory", "event: done", "private database detail");
            verify(fixture.sessions).failMessage(2L, 3L, "answer", "IllegalStateException");
        }
    }

    @Test void disconnectDeliveringQueuedCannotUndoAnswerOrDurableTask() throws Exception {
        try (var fixture = new Fixture(withCandidates(), false)) {
            fixture.run(new ByteArrayOutputStream() {
                @Override public synchronized void write(byte[] data, int offset, int length) {
                    if (new String(data, offset, length, StandardCharsets.UTF_8).contains("event: memory"))
                        throw new java.io.UncheckedIOException(new IOException("client closed"));
                    super.write(data, offset, length);
                }
            });
            verify(fixture.sessions).finishAnswer(eq(2L), eq(3L), eq("answer"), eq("[]"), anyList());
            verify(fixture.sessions, never()).failMessage(anyLong(), anyLong(), anyString(), anyString());
        }
    }

    @Test void persistsBeforeDoneWithoutWaitingForProviderEof() throws Exception {
        try (var fixture = new Fixture("event:meta\ndata:{\"sources\":[]}\n\nevent:token\ndata:{\n"
            + "data: \"content\":\"verified answer\"}\n\nevent:done\ndata:{\"ok\":true}\n\n", true)) {
            var committed = new AtomicBoolean();
            doAnswer(call -> { committed.set(true); return null; }).when(fixture.sessions)
                .finishAnswer(2L, 3L, "verified answer", "[]");
            var output = new ByteArrayOutputStream() {
                @Override public synchronized void write(byte[] data, int offset, int length) {
                    String frame = new String(data, offset, length, StandardCharsets.UTF_8);
                    if (frame.contains("event: done")) assertThat(committed).isTrue();
                    super.write(data, offset, length);
                }
            };
            var pool = Executors.newSingleThreadExecutor();
            try { pool.submit(() -> { fixture.run(output); return true; }).get(5, TimeUnit.SECONDS); }
            finally { pool.shutdownNow(); }
            assertThat(output.toString(StandardCharsets.UTF_8)).contains("data: {\"content\":\"verified answer\"}\n\n", "event: done");
            verify(fixture.sessions, never()).failMessage(anyLong(), anyLong(), anyString(), anyString());
        }
    }

    @Test void persistenceFailureNeverPublishesDone() throws Exception {
        try (var fixture = new Fixture(success(), false)) {
            doThrow(new IllegalStateException("database unavailable")).when(fixture.sessions)
                .finishAnswer(anyLong(), anyLong(), anyString(), anyString());
            var output = new ByteArrayOutputStream(); fixture.run(output);
            assertThat(output.toString(StandardCharsets.UTF_8)).contains("event: error").doesNotContain("event: done", "database unavailable");
            verify(fixture.sessions).failMessage(2L, 3L, "answer", "IllegalStateException");
        }
    }

    @Test void disconnectDeliveringDoneCannotUndoCommittedAnswer() throws Exception {
        try (var fixture = new Fixture(success(), false)) {
            fixture.run(new ByteArrayOutputStream() {
                @Override public synchronized void write(byte[] data, int offset, int length) {
                    if (new String(data, offset, length, StandardCharsets.UTF_8).contains("event: done"))
                        throw new java.io.UncheckedIOException(new IOException("client closed"));
                    super.write(data, offset, length);
                }
            });
            verify(fixture.sessions).finishAnswer(2L, 3L, "answer", "[]");
            verify(fixture.sessions, never()).failMessage(anyLong(), anyLong(), anyString(), anyString());
        }
    }

    @Test void prematureEofAndTruncatedOrMalformedFramesCannotComplete() throws Exception {
        for (String body : new String[]{"event: token\ndata: {\"content\":\"partial\"}\n\n",
            "event: token\ndata: {\"content\":\"partial\"}\n\nevent: done\ndata: {}\n",
            "event: token\ndata: invalid-json\n\n", "event: done\ndata: {}\n\n"}) {
            try (var fixture = new Fixture(body, false)) {
                if (body.startsWith("event: done")) doThrow(new IllegalArgumentException("empty answer"))
                    .when(fixture.sessions).finishAnswer(2L, 3L, "", "[]");
                var output = new ByteArrayOutputStream(); fixture.run(output);
                assertThat(output.toString(StandardCharsets.UTF_8)).contains("event: error").doesNotContain("event: done");
                verify(fixture.sessions).failMessage(eq(2L), eq(3L), anyString(), anyString());
            }
        }
    }

    private static String success() {
        return "event: token\ndata: {\"content\":\"answer\"}\n\nevent: done\ndata: {\"ok\":true}\n\n";
    }

    private static class Fixture implements AutoCloseable {
        final ChatSessionService sessions = mock(ChatSessionService.class);
        final HttpServer server;
        final CountDownLatch release = new CountDownLatch(1);
        final ExecutorService executor = Executors.newCachedThreadPool();
        final ChatService service;
        final ChatStreamMonitor monitor;
        @SuppressWarnings("unchecked") Fixture(String response, boolean holdOpen) throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(executor);
            server.createContext("/api/v1/chat/stream", exchange -> {
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                try (var out = exchange.getResponseBody()) {
                    out.write(response.getBytes(StandardCharsets.UTF_8)); out.flush();
                    if (holdOpen) try { release.await(10, TimeUnit.SECONDS); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                }
            });
            server.start();
            var assistant = new ChatMessage(); assistant.setId(2L); assistant.setAnswerGeneration(3L);
            when(sessions.prepareExchange(7L, 9L, "request", "question"))
                .thenReturn(new ChatSessionService.Exchange(null, assistant, false));
            when(sessions.answerState(2L)).thenReturn(new ChatSessionService.AnswerState(3L, "processing"));
            monitor = new ChatStreamMonitor(sessions);
            service = new ChatService(mock(RestTemplate.class), (RedisTemplate<String,Object>) mock(RedisTemplate.class),
                new ObjectMapper(), sessions, monitor);
            ReflectionTestUtils.setField(service, "pythonAgentUrl", "http://127.0.0.1:" + server.getAddress().getPort());
            ReflectionTestUtils.setField(service, "internalServiceToken", "test-only");
        }
        void run(java.io.OutputStream out) throws IOException {
            var request = new ChatRequest(); request.setSessionId("9"); request.setRequestId("request"); request.setMessage("question");
            service.stream(7L, request).writeTo(out);
        }
        public void close() { monitor.close(); release.countDown(); server.stop(0); executor.shutdownNow(); }
    }
}
