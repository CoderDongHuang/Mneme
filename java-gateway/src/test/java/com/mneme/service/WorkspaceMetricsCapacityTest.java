package com.mneme.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.client.RestTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers(disabledWithoutDocker = true)
class WorkspaceMetricsCapacityTest {
    @Container static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
        .withDatabaseName("mneme").withUsername("mneme").withPassword("metrics-capacity");
    static JdbcTemplate jdbc;
    WorkspaceService service;

    @BeforeAll static void database() {
        var source = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        Flyway.configure().dataSource(source).locations("classpath:db/migration").load().migrate();
        jdbc = new JdbcTemplate(source);
    }

    @BeforeEach void setup() {
        jdbc.update("DELETE FROM user");
        jdbc.update("INSERT INTO user(id,username,password_hash) VALUES(7,'metrics-owner','unused'),(8,'metrics-other','unused'),(9,'metrics-empty','unused')");
        service = new WorkspaceService(jdbc, new ObjectMapper().findAndRegisterModules(), new RestTemplate());
    }

    @Test void boundsWindowAndSampleWithStableChronologicalScores() {
        jdbc.update("""
            INSERT INTO learning_outcome_event(user_id,event_type,score,success,created_at)
            VALUES(7,'quiz',0,false,DATE_SUB(NOW(), INTERVAL 91 DAY)),(8,'quiz',0,false,NOW())
            """);
        String digits = "(SELECT 0 n UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9)";
        jdbc.update("INSERT INTO learning_outcome_event(user_id,event_type,score,success,created_at) "
            + "SELECT 7,'quiz',IF(a.n+10*b.n+100*c.n+1000*d.n<5000,20,80),true,NOW() FROM "
            + digits + " a CROSS JOIN " + digits + " b CROSS JOIN " + digits + " c CROSS JOIN " + digits + " d "
            + "ORDER BY a.n+10*b.n+100*c.n+1000*d.n");
        jdbc.update("INSERT INTO learning_outcome_event(user_id,event_type,score,success,created_at) VALUES(7,'quiz',80,true,NOW())");

        var plan = jdbc.queryForMap("""
            EXPLAIN SELECT score,success,created_at FROM learning_outcome_event FORCE INDEX (idx_learning_outcome_user_time)
            WHERE user_id=7 AND created_at>=DATE_SUB(NOW(), INTERVAL 90 DAY)
            ORDER BY created_at DESC,id DESC LIMIT 10001
            """);
        assertThat(plan.get("key")).isEqualTo("idx_learning_outcome_user_time");
        assertThat(String.valueOf(plan.get("Extra"))).doesNotContain("filesort");

        @SuppressWarnings("unchecked")
        var effect = (Map<String, Object>) service.metrics(7L).get("learning_effect");
        assertThat(effect).containsEntry("observations", 10000)
            .containsEntry("window_days", 90).containsEntry("sample_limit", 10000)
            .containsEntry("sample_limited", true).containsEntry("average_score", 50.01)
            .containsEntry("early_score", 20.01).containsEntry("recent_score", 80.0)
            .containsEntry("retention_rate", 1.0);
        @SuppressWarnings("unchecked")
        var empty = (Map<String, Object>) service.metrics(9L).get("learning_effect");
        assertThat(empty).containsEntry("observations", 0).containsEntry("sample_limited", false);
    }

    @Test void concurrentRequestsShareDatabaseSnapshotThrottleAndRefreshAfterExpiry() throws Exception {
        service.metrics(7L);
        var original = jdbc.queryForMap("SELECT * FROM learning_metric_snapshot WHERE user_id=7");
        jdbc.update("INSERT INTO learning_plan(user_id,title,goal,status) VALUES(7,'completed','test','completed')");
        var pool = Executors.newFixedThreadPool(4);
        try {
            var requests = new ArrayList<Callable<Map<String, Object>>>();
            for (int index = 0; index < 8; index++) requests.add(() -> service.metrics(7L));
            for (var result : pool.invokeAll(requests)) result.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForMap("SELECT * FROM learning_metric_snapshot WHERE user_id=7")).isEqualTo(original);
        jdbc.update("UPDATE learning_metric_snapshot SET updated_at=DATE_SUB(NOW(), INTERVAL 6 MINUTE) WHERE user_id=7");
        service.metrics(7L);
        assertThat(jdbc.queryForObject("SELECT plan_completion_rate FROM learning_metric_snapshot WHERE user_id=7", Double.class))
            .isEqualTo(1.0);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM learning_metric_snapshot WHERE user_id=7", Integer.class)).isEqualTo(1);
    }
}
