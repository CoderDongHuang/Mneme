package com.mneme.service;

import com.mneme.entity.ProcessingTask;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.util.Map;

@Service
public class TaskLifecycleService {
    private final JdbcTemplate jdbc;
    private final NotificationService notificationService;
    @Autowired(required = false)
    private OperationLogService operationLog;

    public TaskLifecycleService(JdbcTemplate jdbc, NotificationService notificationService) {
        this.jdbc = jdbc;
        this.notificationService = notificationService;
    }

    public void completeLocked(ProcessingTask task, TaskLeaseService.Lease lease) {
        jdbc.update("UPDATE processing_task SET error_code=NULL WHERE id=? AND owner_token=? AND lease_fence=?",
            task.getId(), lease.owner(), lease.fence());
        lease.finish("completed", null);
        task.setStatus("completed");
        task.setLockedAt(null);
        task.setLockedBy(null);
        task.setErrorCode(null);
        task.setErrorMessage(null);
        notificationService.publish(task);
    }

    public void record(
        ProcessingTask task,
        String step,
        String status,
        Map<String, ?> payload,
        Exception error
    ) {
        if (operationLog != null) {
            operationLog.record(
                task.getTaskId(),
                task.getUserId(),
                task.getTaskType(),
                String.valueOf(task.getAggregateId()),
                step,
                status,
                payload,
                error
            );
        }
    }
}
