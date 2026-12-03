package com.mneme.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mneme.controller.WorkspaceController;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ArchiveWorkspaceTest {
    @Test
    void concurrentOperationsHaveSharedLimitAndReleaseOnClose() throws Exception {
        Path directory;
        try (var first = ArchiveWorkspace.open(); var second = ArchiveWorkspace.open()) {
            directory = first.archivePath().getParent();
            first.stage(new ByteArrayInputStream(new byte[] {1, 2, 3}));
            assertThatThrownBy(ArchiveWorkspace::open).isInstanceOf(ResponseStatusException.class)
                .satisfies(error -> assertThat(((ResponseStatusException) error).getStatusCode().value()).isEqualTo(429));
            second.close();
            second.close();
            try (var next = ArchiveWorkspace.open()) { assertThat(next.archivePath().getParent()).exists(); }
        }
        assertThat(directory).doesNotExist();
    }

    @Test
    void diskBudgetFailureReleasesPermit() throws Exception {
        var store = mock(java.nio.file.FileStore.class);
        when(store.getUsableSpace()).thenReturn(1L);
        try (var files = org.mockito.Mockito.mockStatic(Files.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
            files.when(() -> Files.getFileStore(Path.of(System.getProperty("java.io.tmpdir")))).thenReturn(store);
            assertThatThrownBy(ArchiveWorkspace::open).isInstanceOf(ResponseStatusException.class)
                .satisfies(error -> assertThat(((ResponseStatusException) error).getStatusCode().value()).isEqualTo(507));
        }
        try (var first = ArchiveWorkspace.open(); var second = ArchiveWorkspace.open()) {
            assertThat(first.archivePath()).isNotEqualTo(second.archivePath());
        }
    }

    @Test
    void oversizedAndInterruptedWritesAreCleaned() throws Exception {
        Path directory;
        try (var workspace = ArchiveWorkspace.open()) {
            directory = workspace.archivePath().getParent();
            try (var output = workspace.archiveOutput()) {
                byte[] block = new byte[1024 * 1024];
                for (int index = 0; index < 50; index++) output.write(block);
                assertThatThrownBy(() -> output.write(1)).isInstanceOf(IllegalArgumentException.class);
            }
        }
        assertThat(directory).doesNotExist();
        try (var workspace = ArchiveWorkspace.open(); var output = workspace.archiveOutput()) {
            Thread.currentThread().interrupt();
            try { assertThatThrownBy(() -> output.write(1)).isInstanceOf(java.io.InterruptedIOException.class); }
            finally { Thread.interrupted(); }
        }
    }

    private WorkspaceService service() {
        var jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of());
        return spy(new WorkspaceService(jdbc, new ObjectMapper().findAndRegisterModules(), new RestTemplate()));
    }

    @Test
    void httpDownloadUsesFileAndCleansItAfterDisconnect() throws Exception {
        var service = service();
        var controller = new WorkspaceController(service, new RestTemplate());
        var archive = service.prepareArchive(7L);
        var path = archive.archivePath();
        doReturn(archive).when(service).prepareArchive(7L);
        var response = mock(HttpServletResponse.class);
        var output = mock(ServletOutputStream.class);
        when(response.getOutputStream()).thenReturn(output);
        org.mockito.Mockito.doThrow(new IOException("disconnected")).when(output).write(any(byte[].class), org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt());
        assertThatThrownBy(() -> controller.exportArchive(7L, response)).isInstanceOf(IOException.class);
        assertThat(path.getParent()).doesNotExist();
        verify(service, never()).exportArchive(7L);

        doReturn(service.prepareArchive(8L)).when(service).prepareArchive(8L);
        var success = new MockHttpServletResponse();
        controller.exportArchive(8L, success);
        assertThat(success.getContentAsByteArray()).startsWith((byte) 'P', (byte) 'K');
    }

    @Test
    void httpImportAndPreviewUseStreamsWithoutMultipartByteCopies() throws Exception {
        var service = service();
        var controller = new WorkspaceController(service, new RestTemplate());
        var output = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(output)) {
            zip.putNextEntry(new ZipEntry("workspace.json"));
            zip.write("{\"schema\":\"mneme.workspace\",\"version\":2}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        var multipart = new MockMultipartFile("archive", "workspace.zip", "application/zip", output.toByteArray()) {
            @Override public byte[] getBytes() { throw new AssertionError("multipart byte copy"); }
        };
        assertThat(controller.previewArchive(7L, multipart, "all")).isNotNull();
        assertThat(controller.importArchive(7L, multipart, "all", null)).isNotNull();
    }

    @Test
    void oversizedMultipartHasExplicitHttp413Receipt() throws Exception {
        var service = mock(WorkspaceService.class);
        when(service.previewArchive(org.mockito.ArgumentMatchers.eq(7L), any(java.io.InputStream.class), org.mockito.ArgumentMatchers.eq("all")))
            .thenThrow(new org.springframework.web.multipart.MaxUploadSizeExceededException(50L * 1024 * 1024));
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders
            .standaloneSetup(new WorkspaceController(service, new RestTemplate()))
            .setControllerAdvice(new com.mneme.controller.GlobalExceptionHandler()).build();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart("/api/v1/workspace/import/archive/preview")
            .file(new MockMultipartFile("archive", new byte[] {1})).requestAttr("userId", 7L))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().is(413));
    }
}
