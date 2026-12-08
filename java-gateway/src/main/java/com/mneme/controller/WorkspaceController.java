package com.mneme.controller;

import com.mneme.dto.Result;
import com.mneme.service.WorkspaceService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.http.MediaTypeFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.client.RestTemplate;

import java.util.List;
import java.util.Map;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

@RestController
@RequestMapping("/api/v1/workspace")
public class WorkspaceController {
    private final WorkspaceService workspace;
    private final RestTemplate restTemplate;
    @org.springframework.beans.factory.annotation.Autowired
    private com.mneme.service.RetrievalScopeService retrievalScope;

    @GetMapping("/documents/{id}/tags")
    public Result<List<String>> tags(@RequestAttribute("userId") Long userId, @PathVariable Long id) {
        return Result.success(retrievalScope.tags(userId, id));
    }
    @PutMapping("/documents/{id}/tags")
    public Result<List<String>> setTags(@RequestAttribute("userId") Long userId, @PathVariable Long id,
                                       @RequestBody List<String> tags) {
        return Result.success(retrievalScope.setTags(userId, id, tags));
    }

    @Value("${mneme.python-agent-url}") private String pythonAgentUrl;

    public WorkspaceController(WorkspaceService workspace, RestTemplate restTemplate) {
        this.workspace = workspace;
        this.restTemplate = restTemplate;
    }

    @GetMapping("/documents/{id}/preview") public Result<Map<String, Object>> preview(@RequestAttribute("userId") Long userId, @PathVariable Long id, @RequestParam(required=false) String sha256) throws Exception { return Result.success(workspace.preview(userId, id, sha256)); }
    @GetMapping(value="/documents/{id}/pages/{page}", produces="image/png")
    public ResponseEntity<byte[]> pageImage(@RequestAttribute("userId") Long userId, @PathVariable Long id,
                                           @PathVariable int page, @RequestParam(required=false) String sha256) {
        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG).body(workspace.pageImage(userId, id, sha256, page));
    }
    @GetMapping("/documents/{id}/file")
    public ResponseEntity<Resource> documentFile(@RequestAttribute("userId") Long userId, @PathVariable Long id, @RequestParam(required=false) String sha256) {
        Path path = workspace.documentPath(userId, id, sha256);
        Resource resource = new FileSystemResource(path);
        MediaType contentType = MediaTypeFactory.getMediaType(path.getFileName().toString())
            .orElse(MediaType.APPLICATION_OCTET_STREAM);
        ResponseEntity.BodyBuilder response = ResponseEntity.ok()
            .contentType(contentType)
            .header("X-Content-Type-Options", "nosniff")
            .header("Content-Disposition", ContentDisposition.inline()
                .filename(path.getFileName().toString(), StandardCharsets.UTF_8).build().toString());
        String filename = path.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        if (filename.endsWith(".html") || filename.endsWith(".htm")) {
            response.header("Content-Security-Policy", "sandbox");
        }
        return response.body(resource);
    }
    @GetMapping("/tasks") public Result<List<Map<String, Object>>> tasks(@RequestAttribute("userId") Long userId) { return Result.success(workspace.tasks(userId)); }
    @PostMapping("/tasks/{taskId}/cancel") public Result<Map<String, Object>> cancel(@RequestAttribute("userId") Long userId, @PathVariable String taskId) { return Result.success(workspace.cancelTask(userId, taskId)); }
    @PostMapping("/tasks/{taskId}/retry") public Result<Map<String, Object>> retry(@RequestAttribute("userId") Long userId, @PathVariable String taskId) { return Result.success(workspace.retryTask(userId, taskId)); }
    @GetMapping("/operations") public Result<List<Map<String, Object>>> operations(@RequestAttribute("userId") Long userId, @RequestParam(defaultValue="100") int limit) { return Result.success(workspace.operationLogs(userId, limit)); }
    @GetMapping("/retrieval/debug") public Result<Map<String, Object>> debug(@RequestAttribute("userId") Long userId,
        @RequestParam Long kbId, @RequestParam String query, @RequestParam(defaultValue="6") int topK,
        @RequestParam(required=false) List<String> documentIds, @RequestParam(required=false) List<String> tags,
        @RequestParam(required=false) String dateFrom, @RequestParam(required=false) String dateTo) {
        List<String> scope = retrievalScope.resolve(userId, List.of(kbId.toString()), documentIds, tags, dateFrom, dateTo);
        return Result.success(workspace.debugRetrieval(userId, kbId, query, topK, scope));
    }
    @GetMapping("/plans") public Result<List<Map<String, Object>>> plans(@RequestAttribute("userId") Long userId) { return Result.success(workspace.plans(userId)); }
    @GetMapping("/metrics") public Result<Map<String, Object>> metrics(@RequestAttribute("userId") Long userId) { return Result.success(workspace.metrics(userId)); }
    @GetMapping("/metrics/history") public Result<List<Map<String, Object>>> metricHistory(
        @RequestAttribute("userId") Long userId,
        @RequestParam(defaultValue = "30") int days
    ) { return Result.success(workspace.metricHistory(userId, days)); }
    @GetMapping("/outcomes") public Result<List<Map<String, Object>>> outcomes(
        @RequestAttribute("userId") Long userId,
        @RequestParam(defaultValue = "50") int limit
    ) { return Result.success(workspace.learningOutcomes(userId, limit)); }
    @PostMapping("/plans") public Result<Map<String, Object>> plan(@RequestAttribute("userId") Long userId, @RequestBody Map<String, Object> body) { return Result.success(workspace.createPlan(userId, body)); }
    @GetMapping("/reviews") public Result<List<Map<String, Object>>> reviews(@RequestAttribute("userId") Long userId) { return Result.success(workspace.reviews(userId)); }
    @PostMapping("/reviews/{id}") public Result<Map<String, Object>> review(@RequestAttribute("userId") Long userId, @PathVariable Long id, @RequestBody Map<String, Object> body) { return Result.success(workspace.review(userId, id, Integer.parseInt(String.valueOf(body.getOrDefault("rating", 3))))); }
    @GetMapping("/quizzes") public Result<List<Map<String, Object>>> quizzes(@RequestAttribute("userId") Long userId) { return Result.success(workspace.quizzes(userId)); }
    @GetMapping("/quizzes/{id}/draft") public Result<?> quizDraft(@RequestAttribute("userId") Long userId, @PathVariable Long id) { return Result.success(workspace.quizDraft(userId, id)); }
    @PutMapping("/quizzes/{id}/draft") public Result<?> saveQuizDraft(@RequestAttribute("userId") Long userId, @PathVariable Long id, @RequestBody Map<String,Object> body) throws Exception { return Result.success(workspace.saveQuizDraft(userId, id, body)); }
    @GetMapping("/quizzes/{id}/attempts") public Result<?> quizAttempts(@RequestAttribute("userId") Long userId, @PathVariable Long id) { return Result.success(workspace.quizAttempts(userId, id)); }
    @PostMapping("/quizzes/{id}/reports") public Result<?> reportQuestion(@RequestAttribute("userId") Long userId, @PathVariable Long id, @RequestBody Map<String,Object> body) throws Exception { return Result.success(workspace.reportQuestion(userId, id, body)); }
    @PostMapping("/quizzes/generate") public Result<Map<String, Object>> generateQuiz(@RequestAttribute("userId") Long userId, @RequestBody Map<String, Object> body) throws Exception { return Result.success(workspace.generateQuiz(userId, body)); }
    @PostMapping("/quizzes/{id}/submit") public Result<Map<String, Object>> submitQuiz(@RequestAttribute("userId") Long userId, @PathVariable Long id, @RequestBody Map<String, Object> body) throws Exception { return Result.success(workspace.submitQuiz(userId, id, body)); }
    @GetMapping("/branches") public Result<List<Map<String, Object>>> branches(@RequestAttribute("userId") Long userId) { return Result.success(workspace.branches(userId)); }
    @PostMapping("/branches") public Result<Map<String, Object>> branch(@RequestAttribute("userId") Long userId, @RequestBody Map<String, Object> body) { return Result.success(workspace.createBranch(userId, body)); }
    @GetMapping("/branches/{id}/compare") public Result<Map<String, Object>> compare(@RequestAttribute("userId") Long userId, @PathVariable Long id) { return Result.success(workspace.compareBranch(userId, id)); }

    @GetMapping("/memories") public Result<Object> memories(@RequestAttribute("userId") Long userId) { return Result.success(restTemplate.getForObject(pythonAgentUrl + "/api/v1/memory/admin/" + userId, Object.class)); }
    @PatchMapping("/memories/{id}") public Result<Object> updateMemory(@RequestAttribute("userId") Long userId, @PathVariable String id, @RequestBody Map<String, Object> body) {
        body.put("user_id", userId.toString());
        return Result.success(restTemplate.exchange(
            pythonAgentUrl + "/api/v1/memory/admin/" + id,
            HttpMethod.PATCH,
            new HttpEntity<>(body),
            Object.class
        ).getBody());
    }
    @DeleteMapping("/memories/{id}") public Result<Object> deleteMemory(@RequestAttribute("userId") Long userId, @PathVariable String id) {
        return Result.success(restTemplate.exchange(
            pythonAgentUrl + "/api/v1/memory/admin/" + id + "?user_id=" + userId,
            HttpMethod.DELETE, HttpEntity.EMPTY, Object.class
        ).getBody());
    }
    @GetMapping("/memories/{id}/versions") public Result<Object> memoryVersions(@RequestAttribute("userId") Long userId, @PathVariable String id) {
        return Result.success(restTemplate.getForObject(
            pythonAgentUrl + "/api/v1/memory/admin/" + id + "/versions?user_id=" + userId,
            Object.class
        ));
    }
    @PostMapping("/memories/{id}/restore") public Result<Object> restoreMemory(@RequestAttribute("userId") Long userId, @PathVariable String id, @RequestBody Map<String, Object> body) {
        body.put("user_id", userId.toString());
        return Result.success(restTemplate.postForObject(
            pythonAgentUrl + "/api/v1/memory/admin/" + id + "/restore",
            body,
            Object.class
        ));
    }

    @GetMapping(value="/export", produces=MediaType.APPLICATION_JSON_VALUE) public ResponseEntity<Map<String, Object>> exportData(@RequestAttribute("userId") Long userId) {
        return ResponseEntity.ok().header("Content-Disposition", "attachment; filename=mneme-export.json").body(workspace.exportData(userId));
    }
    @GetMapping(value="/export/archive", produces="application/zip") public void exportArchive(@RequestAttribute("userId") Long userId,
        jakarta.servlet.http.HttpServletResponse response) throws Exception {
        try (var archive = workspace.prepareArchive(userId)) {
            response.setContentType("application/zip");
            response.setHeader("Content-Disposition", "attachment; filename=mneme-workspace.zip");
            response.setContentLengthLong(java.nio.file.Files.size(archive.archivePath()));
            java.nio.file.Files.copy(archive.archivePath(), response.getOutputStream());
        }
    }
    @PostMapping(value="/import/archive", consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<Map<String, Object>> importArchive(@RequestAttribute("userId") Long userId, @RequestParam("archive") MultipartFile archive,
        @RequestParam(defaultValue="all") String scope, @RequestParam(required=false) String sha256) throws Exception {
        try (var input = archive.getInputStream()) {
            return Result.success(workspace.importArchive(userId, input, scope, sha256));
        }
    }
    @PostMapping(value="/import/archive/preview", consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<Map<String, Object>> previewArchive(@RequestAttribute("userId") Long userId, @RequestParam("archive") MultipartFile archive,
        @RequestParam(defaultValue="all") String scope) throws Exception {
        try (var input = archive.getInputStream()) {
            return Result.success(workspace.previewArchive(userId, input, scope));
        }
    }
    @PostMapping("/import") public Result<Map<String, Object>> importData(@RequestAttribute("userId") Long userId, @RequestBody Map<String, Object> body) throws Exception { return Result.success(workspace.importData(userId, body)); }
}
