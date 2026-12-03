package com.mneme.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

class MaliciousContentScannerTest {
    @Test
    void productionRequiresEnabledFailClosedScanning() {
        assertThatThrownBy(() -> new MaliciousContentScanner(false, true, "127.0.0.1", 1, 500, true))
            .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new MaliciousContentScanner(true, false, "127.0.0.1", 1, 500, true))
            .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void unavailableScannerFailsClosed() throws Exception {
        int port;
        try (var server = new ServerSocket(0)) {
            port = server.getLocalPort();
        }
        var scanner = new MaliciousContentScanner(true, true, "127.0.0.1", port, 500, true);
        assertThatThrownBy(() -> scanner.scan(new ByteArrayInputStream(new byte[1])))
            .isInstanceOfSatisfying(ResponseStatusException.class,
                error -> org.assertj.core.api.Assertions.assertThat(error.getStatusCode().value()).isEqualTo(503));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "stream: ERROR", "unexpected OK", "truncated", "stream: OK"})
    void onlyCompleteCleanResponseAllowsUpload(String response) throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        try (var server = new ServerSocket(0)) {
            var reply = executor.submit(() -> {
                try (var socket = server.accept()) {
                    readStream(socket);
                    String wire = "truncated".equals(response) ? "stream: OK" : response + "\0";
                    socket.getOutputStream().write(wire.getBytes(StandardCharsets.UTF_8));
                }
                return null;
            });
            var scanner = new MaliciousContentScanner(true, true, "127.0.0.1", server.getLocalPort(), 1000, true);
            if ("stream: OK".equals(response)) {
                assertDoesNotThrow(() -> scanner.scan(new ByteArrayInputStream(new byte[1])));
            } else {
                assertThatThrownBy(() -> scanner.scan(new ByteArrayInputStream(new byte[1])))
                    .isInstanceOf(ResponseStatusException.class);
            }
            reply.get(5, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void timeoutReleasesScanPermit() throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        var release = new CountDownLatch(1);
        try (var server = new ServerSocket(0)) {
            var reply = executor.submit(() -> {
                try (var socket = server.accept()) {
                    readStream(socket);
                    release.await(5, TimeUnit.SECONDS);
                }
                return null;
            });
            var scanner = new MaliciousContentScanner(true, true, "127.0.0.1", server.getLocalPort(), 500, true);
            assertThatThrownBy(() -> scanner.scan(new ByteArrayInputStream(new byte[1])))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                    error -> org.assertj.core.api.Assertions.assertThat(error.getStatusCode().value()).isEqualTo(503));
            release.countDown();
            reply.get(5, TimeUnit.SECONDS);
            var permits = (java.util.concurrent.Semaphore) org.springframework.test.util.ReflectionTestUtils.getField(scanner, "permits");
            org.assertj.core.api.Assertions.assertThat(permits.availablePermits()).isEqualTo(2);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void twoInFlightScansRejectExcessAndReleaseAfterCompletion() throws Exception {
        var executor = Executors.newFixedThreadPool(4);
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        try (var server = new ServerSocket(0)) {
            var responses = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int index = 0; index < 2; index++) {
                responses.add(executor.submit(() -> {
                    try (var socket = server.accept()) {
                        readStream(socket);
                        entered.countDown();
                        release.await(5, TimeUnit.SECONDS);
                        socket.getOutputStream().write("stream: OK\0".getBytes(StandardCharsets.UTF_8));
                    }
                    return null;
                }));
            }
            var scanner = new MaliciousContentScanner(true, true, "127.0.0.1", server.getLocalPort(), 2000, true);
            for (int index = 0; index < 2; index++) {
                responses.add(executor.submit(() -> scanner.scan(new ByteArrayInputStream(new byte[1]))));
            }
            org.assertj.core.api.Assertions.assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> scanner.scan(new ByteArrayInputStream(new byte[1])))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                    error -> org.assertj.core.api.Assertions.assertThat(error.getStatusCode().value()).isEqualTo(429));
            release.countDown();
            for (var response : responses) response.get(5, TimeUnit.SECONDS);
            var permits = (java.util.concurrent.Semaphore) org.springframework.test.util.ReflectionTestUtils.getField(scanner, "permits");
            org.assertj.core.api.Assertions.assertThat(permits.availablePermits()).isEqualTo(2);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    private static void readStream(java.net.Socket socket) throws Exception {
        var input = new DataInputStream(socket.getInputStream());
        input.readNBytes(10);
        for (int size = input.readInt(); size > 0; size = input.readInt()) input.readNBytes(size);
    }

    @Test
    void disabledScannerDoesNotRequireClamAv() {
        MaliciousContentScanner scanner = new MaliciousContentScanner(false, true, "127.0.0.1", 1, 500, false);
        assertDoesNotThrow(() -> scanner.scan(new ByteArrayInputStream("file".getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    void rejectsAClamAvFoundResponse() throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        try (ServerSocket server = new ServerSocket(0)) {
            executor.submit(() -> {
                try (var socket = server.accept()) {
                    DataInputStream input = new DataInputStream(socket.getInputStream());
                    input.readNBytes(10);
                    for (int size = input.readInt(); size > 0; size = input.readInt()) {
                        input.readNBytes(size);
                    }
                    socket.getOutputStream().write("stream: Test-Signature FOUND\0".getBytes(StandardCharsets.UTF_8));
                }
                return null;
            });
            MaliciousContentScanner scanner = new MaliciousContentScanner(
                true, true, "127.0.0.1", server.getLocalPort(), 2000, false);
            assertThatThrownBy(() -> scanner.scan(new ByteArrayInputStream("infected".getBytes(StandardCharsets.UTF_8))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("恶意内容扫描");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void failOpenAllowsUnavailableScannerOnlyWhenConfigured() {
        MaliciousContentScanner scanner = new MaliciousContentScanner(true, false, "127.0.0.1", 1, 500, false);
        assertDoesNotThrow(() -> scanner.scan(new ByteArrayInputStream("file".getBytes(StandardCharsets.UTF_8))));
    }
}
