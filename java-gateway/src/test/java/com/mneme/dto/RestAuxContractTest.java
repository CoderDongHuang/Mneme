package com.mneme.dto;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.mneme.controller.AuthController;
import com.mneme.controller.ChatController;
import com.mneme.controller.HealthController;
import com.mneme.controller.KnowledgeController;
import com.mneme.controller.NotificationController;
import com.mneme.controller.AdminController;
import com.mneme.controller.InfrastructureDiagnosticsController;
import com.mneme.controller.OperationsCenterController;
import com.mneme.controller.PrivacyController;
import com.mneme.controller.RecoveryManagementController;
import com.mneme.entity.AuditLog;
import com.mneme.entity.KnowledgeDocument;
import com.mneme.mapper.AuditLogMapper;
import com.mneme.service.AdminAuthorizationService;
import com.mneme.service.InfrastructureDiagnosticsService;
import com.mneme.service.InternalServiceTokenProvider;
import com.mneme.service.OperationLogService;
import com.mneme.service.OperationsCenterService;
import com.mneme.service.RecoveryManagementService;
import com.mneme.service.SiteRecoveryService;
import com.mneme.service.AuthService;
import com.mneme.service.ChatService;
import com.mneme.service.KnowledgeService;
import com.mneme.service.NotificationService;
import com.mneme.service.PasswordResetDelivery;
import com.mneme.service.ProfileService;
import com.mneme.service.StorageDiagnosticsService;
import com.mneme.service.UploadSubmissionService;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class RestAuxContractTest {
    private final ObjectMapper mapper = new ObjectMapper()
        .registerModule(new JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    @Test
    void browserAndJavaAgreeOnSharedPositiveAndNegativeCases() throws Exception {
        JsonNode root = mapper.readTree(Path.of("../contracts/rest-aux.schema.json").toFile());
        JsonNode definitions = root.get("$defs");
        for (JsonNode item : mapper.readTree(Path.of("../contracts/rest-aux.cases.json").toFile())) {
            assertEquals(item.path("valid").asBoolean(), SchemaContract.matches(
                definitions.get(item.path("schema").asText()), item.get("data"), definitions), item.path("id").asText());
        }
    }

    @Test
    void knowledgeDocumentAndActionSerializeThroughActualHttpEntryPoints() throws Exception {
        KnowledgeDocument document = new KnowledgeDocument();
        document.setId(7L);
        document.setKbId(3L);
        document.setFileName("notes.pdf");
        document.setStatus("ready");
        document.setFilePath("/srv/notes.pdf");
        document.setChunkCount(4);
        document.setIndexGeneration(2L);
        document.setCreatedAt(LocalDateTime.parse("2026-11-30T10:00:00"));
        KnowledgeService service = mock(KnowledgeService.class);
        when(service.listDocuments(7L, 3L)).thenReturn(List.of(document));
        KnowledgeController controller = new KnowledgeController(service, mock(UploadSubmissionService.class));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
            .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();
        JsonNode list = data(mvc, get("/api/v1/knowledge/base/3/documents"));
        assertContract("KnowledgeDocumentList", list);
        assertEquals("notes.pdf", list.get(0).path("fileName").asText());
    }

    @Test
    void authChatAndNotificationsSerializeActualResponses() throws Exception {
        AuthService auth = mock(AuthService.class);
        when(auth.login("alice", "password", false)).thenReturn(new com.mneme.dto.AuthResponse("secret", 7L, "alice", 0));
        AuthController authController = new AuthController(auth, mock(ProfileService.class), mock(PasswordResetDelivery.class));
        JsonNode authData = data(MockMvcBuilders.standaloneSetup(authController)
            .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build(),
            post("/api/v1/auth/login").contentType("application/json").content("{\"username\":\"alice\",\"password\":\"password\"}"));
        assertContract("AuthResponse", authData);
        assertTrue(authData.path("token").isMissingNode());

        ChatService chat = mock(ChatService.class);
        when(chat.stop(7L, new com.mneme.dto.ChatStopRequest(9L, "request", 1L)))
            .thenReturn(new ChatService.StopResult("stopped"));
        JsonNode stop = data(MockMvcBuilders.standaloneSetup(new ChatController(chat))
            .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build(),
            post("/api/v1/chat/stop").requestAttr("userId", 7L).contentType("application/json")
                .content("{\"session_id\":9,\"request_id\":\"request\",\"answer_generation\":1}"));
        assertContract("ChatStopReceipt", stop);
        assertEquals("stopped", stop.path("status").asText());

        NotificationService notifications = mock(NotificationService.class);
        when(notifications.recent(7L)).thenReturn(List.of(Map.ofEntries(
            Map.entry("id", 11), Map.entry("event_type", "task"), Map.entry("severity", "info"),
            Map.entry("task_id", "task_11"), Map.entry("task_type", "document_ingest"),
            Map.entry("aggregate_id", "7"), Map.entry("status", "completed"),
            Map.entry("attempt_count", 1), Map.entry("max_attempts", 3),
            Map.entry("error_code", ""), Map.entry("error_message", ""),
            Map.entry("created_at", "2026-11-30T10:00:00"), Map.entry("updated_at", "2026-11-30T10:00:00")
        )));
        JsonNode notificationData = data(MockMvcBuilders.standaloneSetup(new NotificationController(notifications))
            .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build(),
            get("/api/v1/notifications").requestAttr("userId", 7L));
        assertContract("NotificationList", notificationData);
        assertEquals("task_11", notificationData.get(0).path("task_id").asText());
    }

    @Test
    void healthEndpointKeepsBareObjectContract() throws Exception {
        JsonNode root = mapper.readTree(Path.of("../contracts/rest-aux.schema.json").toFile());
        HealthController controller = new HealthController(mock(org.springframework.jdbc.core.JdbcTemplate.class),
            mock(RestTemplate.class), mock(StorageDiagnosticsService.class), mock(AdminAuthorizationService.class));
        JsonNode health = mapper.valueToTree(controller.health());
        assertTrue(SchemaContract.matches(root.get("$defs").get("HealthObject"), health, root.get("$defs")));
    }

    @Test
    void privacyAdminOperationsDiagnosticsAndRecoverySerializeSharedContracts() throws Exception {
        var privacyClient = mock(RestTemplate.class);
        var policy = Map.<String, Object>of("cloud_allowed", false, "trace_days", 7, "trace_max_days", 30,
            "providers", List.of("DeepSeek"), "sending_scope", List.of("对话"), "offline_embeddings", true);
        when(privacyClient.getForObject("http://agent/api/v1/agent/privacy/7", Object.class)).thenReturn(policy);
        assertContract("PrivacyPolicy", data(mvc(new PrivacyController(privacyClient, mock(OperationLogService.class), "http://agent")),
            get("/api/v1/privacy")));

        var admins = mock(AdminAuthorizationService.class);
        var audit = new AuditLog();
        audit.setId(1L); audit.setUserId(7L); audit.setAction("privacy_policy"); audit.setResource("7");
        audit.setStatusCode(200); audit.setClientIp(null); audit.setTraceId("trace-1");
        audit.setCreatedAt(LocalDateTime.parse("2026-11-30T10:00:00"));
        var auditMapper = mock(AuditLogMapper.class);
        when(auditMapper.selectList(any())).thenReturn(List.of(audit));
        var adminController = new AdminController(auditMapper, admins,
            mock(InternalServiceTokenProvider.class), mock(RestTemplate.class), "http://agent");
        var adminMvc = mvc(adminController);
        assertContract("AuditLogList", data(adminMvc, get("/api/v1/admin/audit").header("X-Admin-Token", "admin")));

        Map<String, Object> snapshot = Map.ofEntries(
            Map.entry("health", Map.of("mysql", "up", "redis", "down", "agent", Map.of("status", "ready"))),
            Map.entry("mail", Map.of()), Map.entry("model_keys", Map.of()), Map.entry("storage", Map.of()),
            Map.entry("capacity", Map.of()), Map.entry("rate_limits", Map.of()), Map.entry("monitoring", Map.of()),
            Map.entry("queue", List.of()), Map.entry("sagas", List.of()), Map.entry("deletion_tasks", List.of()),
            Map.entry("task_alerts", List.of()), Map.entry("task_data_status", "available"),
            Map.entry("checked_at", "2026-11-30T10:00:00Z"));
        var operations = mock(OperationsCenterService.class);
        when(operations.snapshot()).thenReturn(snapshot);
        assertContract("OperationsSnapshot", data(mvc(new OperationsCenterController(admins, operations)),
            get("/api/v1/admin/operations").header("X-Admin-Token", "admin")));

        Map<String, Object> diagnostic = Map.of("configuration", "present", "connection", "not_checked",
            "operation", "not_run", "cleanup", "not_required", "code", "NOT_RUN",
            "checked_at", "2026-11-30T10:00:00Z", "latency_ms", 0);
        var diagnostics = mock(InfrastructureDiagnosticsService.class);
        when(diagnostics.check("mysql", 7L)).thenReturn(diagnostic);
        assertContract("InfrastructureDiagnostic", data(mvc(new InfrastructureDiagnosticsController(admins, diagnostics)),
            post("/api/v1/admin/operations/check/mysql").header("X-Admin-Token", "admin")));

        var drillHistory = Map.<String, Object>of("runs", List.of(Map.of("id", 9, "run_number", 2)));
        var evidence = Map.<String, Object>of("run", Map.of("id", 9, "run_number", 2), "jobs", List.of(), "artifacts", List.of());
        var recovery = mock(RecoveryManagementService.class);
        when(recovery.history()).thenReturn(drillHistory);
        when(recovery.evidence(9L)).thenReturn(evidence);
        when(recovery.dispatch(7L, "ISOLATED DRILL")).thenReturn(Map.of("status", "accepted"));
        var site = mock(SiteRecoveryService.class);
        when(site.history()).thenReturn(Map.of("archives", List.of(), "jobs", List.of()));
        when(site.preview("backup.tar.gz")).thenReturn(Map.ofEntries(
            Map.entry("name", "backup.tar.gz"), Map.entry("sha256", "a".repeat(64)), Map.entry("bytes", 10),
            Map.entry("version", 2), Map.entry("security", Map.of()), Map.entry("metadata", Map.of()),
            Map.entry("compatible", true), Map.entry("verified", true), Map.entry("overwrites", List.of()),
            Map.entry("preserves", List.of()), Map.entry("rollback", "checkpoint")));
        var acceptedSiteJob = new java.util.LinkedHashMap<String, Object>();
        acceptedSiteJob.put("id", "job-1"); acceptedSiteJob.put("action", "backup");
        acceptedSiteJob.put("created_at", "2026-11-30T10:00:00Z"); acceptedSiteJob.put("status", "queued");
        acceptedSiteJob.put("report", null);
        when(site.submit(eq(7L), any())).thenReturn(acceptedSiteJob);
        var recoveryController = new RecoveryManagementController(admins, recovery);
        ReflectionTestUtils.setField(recoveryController, "site", site);
        var recoveryMvc = mvc(recoveryController);
        assertContract("RecoveryDrillHistory", data(recoveryMvc, get("/api/v1/admin/recovery").header("X-Admin-Token", "admin")));
        assertContract("RecoveryDrillEvidence", data(recoveryMvc, get("/api/v1/admin/recovery/9").header("X-Admin-Token", "admin")));
        assertContract("AcceptedReceipt", data(recoveryMvc, post("/api/v1/admin/recovery").header("X-Admin-Token", "admin")
            .contentType("application/json").content("{\"confirmation\":\"ISOLATED DRILL\"}")));
        assertContract("SiteRecoveryHistory", data(recoveryMvc, get("/api/v1/admin/recovery/site").header("X-Admin-Token", "admin")));
        assertContract("SiteRecoveryPreview", data(recoveryMvc, post("/api/v1/admin/recovery/site/preview")
            .header("X-Admin-Token", "admin").contentType("application/json").content("{\"archive\":\"backup.tar.gz\"}")));
        assertContract("SiteRecoveryJob", data(recoveryMvc, post("/api/v1/admin/recovery/site/jobs")
            .header("X-Admin-Token", "admin").contentType("application/json").content("{\"action\":\"backup\"}")));
    }

    private MockMvc mvc(Object controller) {
        return MockMvcBuilders.standaloneSetup(controller)
            .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();
    }

    private JsonNode data(MockMvc mvc, org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request) throws Exception {
        JsonNode response = mapper.readTree(mvc.perform(request.requestAttr("userId", 7L)).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsByteArray());
        JsonNode result = mapper.readTree(Path.of("../contracts/gateway-result.schema.json").toFile());
        assertTrue(SchemaContract.matches(result, response, mapper.createObjectNode()));
        return response.get("data");
    }

    private void assertContract(String name, JsonNode value) throws Exception {
        JsonNode root = mapper.readTree(Path.of("../contracts/rest-aux.schema.json").toFile());
        assertTrue(SchemaContract.matches(root.get("$defs").get(name), value, root.get("$defs")), name);
    }
}
