package com.mneme.dto;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mneme.controller.MemoryController;
import com.mneme.dto.internal.MemoryContracts;
import com.mneme.service.MemoryService;
import com.mneme.service.PendingMemoryService;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class MemoryContractTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void casesMatchSharedDefinitions() throws Exception {
        JsonNode root = mapper.readTree(Path.of("../contracts/memory.schema.json").toFile());
        JsonNode defs = root.get("$defs");
        for (JsonNode item : mapper.readTree(Path.of("../contracts/memory.cases.json").toFile())) {
            assertTrue(SchemaContract.matches(defs.get(item.path("schema").asText()), item.get("data"), defs) == item.path("valid").asBoolean(), item.path("id").asText());
        }
    }

    @Test
    void memoryEndpointsSerializeSharedShapes() throws Exception {
        var memory = mock(MemoryService.class);
        var pending = mock(PendingMemoryService.class);
        when(memory.readMemory("7", List.of("preference", "weak_point", "progress")))
            .thenReturn(new MemoryContracts.ReadResult("7", List.of(), List.of(), Map.of()));
        when(memory.writeMemory("7", "preference", "keep", "reading"))
            .thenReturn(new MemoryContracts.OperationResult("success", null, null));
        when(pending.list(7L)).thenReturn(List.of());
        var mvc = MockMvcBuilders.standaloneSetup(new MemoryController(memory, pending))
            .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();
        JsonNode definitions = mapper.readTree(Path.of("../contracts/memory.schema.json").toFile()).get("$defs");
        assertTrue(SchemaContract.matches(definitions.get("MemoryReadResult"), data(mvc, get("/api/v1/memory")), definitions));
        assertTrue(SchemaContract.matches(definitions.get("PendingMemoryList"), data(mvc, get("/api/v1/memory/pending")), definitions));
        assertTrue(SchemaContract.matches(definitions.get("MemoryOperationResult"), data(mvc, post("/api/v1/memory/write").contentType("application/json").content("{\"category\":\"preference\",\"content\":\"keep\",\"topic\":\"reading\"}")), definitions));
    }

    private JsonNode data(MockMvc mvc, org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request) throws Exception {
        return mapper.readTree(mvc.perform(request.requestAttr("userId", 7L)).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray()).get("data");
    }
}
