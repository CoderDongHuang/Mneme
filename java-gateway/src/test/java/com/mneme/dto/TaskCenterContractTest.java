package com.mneme.dto;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mneme.controller.WorkspaceController;
import com.mneme.service.WorkspaceService;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class TaskCenterContractTest {
    private final ObjectMapper mapper = new ObjectMapper();

    private JsonNode definitions() throws Exception {
        return mapper.readTree(Path.of("../contracts/task-center.schema.json").toFile()).get("$defs");
    }

    @Test
    void javaAndBrowserAgreeOnTaskCenterCases() throws Exception {
        var definitions = definitions();
        var cases = mapper.readTree(Path.of("../contracts/task-center.cases.json").toFile());
        for (var item : cases) {
            assertEquals(item.path("valid").asBoolean(), SchemaContract.matches(
                definitions.get(item.path("schema").asText()), item.get("data"), definitions), item.path("id").asText());
        }
    }

    @Test
    void taskEndpointsSerializeActualGatewayResponses() throws Exception {
        var task = new LinkedHashMap<String, Object>();
        task.put("id", 17);
        task.put("task_id", "task_abc123");
        task.put("task_type", "document_ingest");
        task.put("aggregate_id", 42);
        task.put("status", "processing");
        task.put("attempt_count", 1);
        task.put("max_attempts", 5);
        task.put("error_code", null);
        task.put("error_message", null);
        task.put("created_at", "2026-11-29T10:00:00Z");
        task.put("updated_at", "2026-11-29T10:01:00Z");
        task.put("next_attempt_at", null);
        task.put("cleanup_report", null);
        task.put("file_name", "notes.pdf");
        var operation = new LinkedHashMap<String, Object>();
        operation.put("operation_id", "task_abc123");
        operation.put("operation_type", "document_ingest");
        operation.put("aggregate_id", 42);
        operation.put("step", "parse");
        operation.put("status", "completed");
        operation.put("error_message", null);
        operation.put("attempts", 2);
        operation.put("created_at", "2026-11-29T10:00:00Z");
        operation.put("updated_at", "2026-11-29T10:01:00Z");
        var receipt = new LinkedHashMap<String, Object>();
        receipt.put("task_id", "task_abc123");
        receipt.put("status", "cancelling");
        var retryReceipt = Map.<String, Object>of("task_id", "task_abc123", "status", "retry");
        var service = mock(WorkspaceService.class);
        when(service.tasks(7L)).thenReturn(List.of(task));
        when(service.operationLogs(7L, 200)).thenReturn(List.of(operation));
        when(service.cancelTask(7L, "task_abc123")).thenReturn(receipt);
        when(service.retryTask(7L, "task_abc123")).thenReturn(retryReceipt);
        var mvc = MockMvcBuilders.standaloneSetup(new WorkspaceController(service, new RestTemplate()))
            .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();
        var definitions = definitions();

        assertTrue(SchemaContract.matches(definitions.get("TaskRecord"),
            data(mvc, get("/api/v1/workspace/tasks")).get(0), definitions));
        assertTrue(SchemaContract.matches(definitions.get("TaskOperation"),
            data(mvc, get("/api/v1/workspace/operations?limit=200")).get(0), definitions));
        assertTrue(SchemaContract.matches(definitions.get("TaskActionReceipt"),
            data(mvc, post("/api/v1/workspace/tasks/task_abc123/cancel")), definitions));
        assertTrue(SchemaContract.matches(definitions.get("TaskActionReceipt"),
            data(mvc, post("/api/v1/workspace/tasks/task_abc123/retry")), definitions));

        verify(service).tasks(7L);
        verify(service).operationLogs(7L, 200);
        verify(service).cancelTask(7L, "task_abc123");
        verify(service).retryTask(7L, "task_abc123");
        verifyNoMoreInteractions(service);
    }

    private JsonNode data(MockMvc mvc, org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request) throws Exception {
        var bytes = mvc.perform(request.requestAttr("userId", 7L)).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsByteArray();
        return mapper.readTree(bytes).get("data");
    }
}
