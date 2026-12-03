package com.mneme.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.DataOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Semaphore;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

@Service
public class MaliciousContentScanner {
    private final boolean enabled;
    private final boolean failClosed;
    private final String host;
    private final int port;
    private final int timeoutMs;
    private final Semaphore permits = new Semaphore(2);

    public MaliciousContentScanner(
        @Value("${mneme.malware-scan-enabled:false}") boolean enabled,
        @Value("${mneme.malware-scan-fail-closed:true}") boolean failClosed,
        @Value("${mneme.clamav-host:localhost}") String host,
        @Value("${mneme.clamav-port:3310}") int port,
        @Value("${mneme.clamav-timeout-ms:5000}") int timeoutMs,
        @Value("${mneme.production:false}") boolean production
    ) {
        if (production && (!enabled || !failClosed)) {
            throw new IllegalStateException("生产上传必须启用恶意内容扫描及 fail-closed");
        }
        this.enabled = enabled;
        this.failClosed = failClosed;
        this.host = host;
        this.port = port;
        this.timeoutMs = Math.max(500, timeoutMs);
    }

    public void scan(InputStream input) {
        if (!enabled) return;
        if (!permits.tryAcquire()) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "文件扫描已达到并发上限，请稍后再试");
        }
        try {
            scanContent(input);
        } finally {
            permits.release();
        }
    }

    private void scanContent(InputStream input) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), timeoutMs);
            socket.setSoTimeout(timeoutMs);
            DataOutputStream output = new DataOutputStream(socket.getOutputStream());
            output.write("zINSTREAM\0".getBytes(StandardCharsets.US_ASCII));
            byte[] buffer = new byte[8192];
            for (int read = input.read(buffer); read >= 0; read = input.read(buffer)) {
                if (read == 0) continue;
                output.writeInt(read);
                output.write(buffer, 0, read);
            }
            output.writeInt(0);
            output.flush();
            ByteArrayOutputStream responseBytes = new ByteArrayOutputStream();
            int value;
            while ((value = socket.getInputStream().read()) >= 0 && value != 0) {
                if (responseBytes.size() >= 4096) throw new IllegalStateException("ClamAV 返回结果过长");
                responseBytes.write(value);
            }
            if (value != 0) throw new IllegalStateException("ClamAV 响应中断");
            String response = responseBytes.toString(StandardCharsets.UTF_8).trim();
            if (response.endsWith("FOUND")) {
                throw new IllegalArgumentException("文件未通过恶意内容扫描");
            }
            if (!"stream: OK".equals(response)) {
                throw new IllegalStateException("ClamAV 返回未知结果: " + response);
            }
        } catch (IllegalArgumentException error) {
            throw error;
        } catch (Exception error) {
            if (failClosed) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "恶意内容扫描服务不可用", error);
        }
    }
}
