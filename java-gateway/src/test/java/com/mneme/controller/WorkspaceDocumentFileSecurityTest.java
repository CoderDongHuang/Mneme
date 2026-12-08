package com.mneme.controller;

import com.mneme.service.WorkspaceService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.client.RestTemplate;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WorkspaceDocumentFileSecurityTest {
    @TempDir
    Path root;

    @Test
    void htmlOriginalIsSandboxedAndOtherInlineDocumentsKeepTheirPresentation() throws Exception {
        WorkspaceService workspace = mock(WorkspaceService.class);
        WorkspaceController controller = new WorkspaceController(workspace, new RestTemplate());
        Path html = Files.writeString(root.resolve("unsafe.html"), "<script>document.title='ran'</script>");
        when(workspace.documentPath(7L, 11L, null)).thenReturn(html);

        var htmlResponse = controller.documentFile(7L, 11L, null);

        assertThat(htmlResponse.getHeaders().getFirst("Content-Type")).startsWith("text/html");
        assertThat(htmlResponse.getHeaders().getFirst("Content-Disposition")).startsWith("inline;");
        assertThat(htmlResponse.getHeaders().getFirst("Content-Security-Policy")).isEqualTo("sandbox");
        assertThat(htmlResponse.getHeaders().getFirst("X-Content-Type-Options")).isEqualTo("nosniff");

        Path pdf = Files.write(root.resolve("notes.pdf"), new byte[] { '%', 'P', 'D', 'F' });
        when(workspace.documentPath(7L, 12L, null)).thenReturn(pdf);

        var pdfResponse = controller.documentFile(7L, 12L, null);

        assertThat(pdfResponse.getHeaders().getFirst("Content-Disposition")).startsWith("inline;");
        assertThat(pdfResponse.getHeaders().getFirst("Content-Security-Policy")).isNull();
        assertThat(pdfResponse.getHeaders().getFirst("X-Content-Type-Options")).isEqualTo("nosniff");
    }
}
