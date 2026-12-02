package com.mneme.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mneme.mapper.KnowledgeBaseMapper;
import com.mneme.mapper.KnowledgeDocumentMapper;
import com.mneme.mapper.ProcessingTaskMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestTemplate;

final class ProcessingTaskFixtures {
    private ProcessingTaskFixtures() {}

    static ProcessingTaskService worker(ProcessingTaskMapper tasks, KnowledgeDocumentMapper documents,
        KnowledgeBaseMapper bases, ObjectMapper json, RestTemplate http, MeterRegistry metrics,
        NotificationService notifications, JdbcTemplate jdbc, ObjectStorageService storage,
        TaskLeaseService leases, PendingMemoryService memories) {
        var lifecycle = new TaskLifecycleService(jdbc, notifications);
        var ingestion = new DocumentIngestionSaga(documents, json, http, jdbc, storage, notifications, lifecycle, "http://agent");
        var deletion = new KnowledgeDeletionSaga(documents, bases, json, http, jdbc, storage, lifecycle, "http://agent", "./data/files");
        return new ProcessingTaskService(tasks, documents, json, http, metrics, notifications, jdbc, leases,
            memories, ingestion, deletion, lifecycle);
    }

    static DocumentIngestionSaga ingestion(ProcessingTaskService worker) {
        return (DocumentIngestionSaga) ReflectionTestUtils.getField(worker, "documentIngestion");
    }

    static KnowledgeDeletionSaga deletion(ProcessingTaskService worker) {
        return (KnowledgeDeletionSaga) ReflectionTestUtils.getField(worker, "knowledgeDeletion");
    }
}
