package dev.devflow.process;

import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import static dev.devflow.process.PostgresJobQueue.Status.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class PostgresJobQueueIntegrationTest {
    private static final Duration LEASE = Duration.ofMinutes(5);

    private PGSimpleDataSource dataSource;
    private PostgresJobQueue queue;
    private String schema;

    @BeforeEach
    void connectToIsolatedSchema() throws SQLException {
        String url = System.getenv("DEVFLOW_DB_URL");
        assumeTrue(url != null && !url.isBlank(), "Set DEVFLOW_DB_URL to run PostgreSQL integration tests");

        dataSource = new PGSimpleDataSource();
        dataSource.setURL(url);
        dataSource.setUser(requiredEnv("DEVFLOW_DB_USER"));
        dataSource.setPassword(requiredEnv("DEVFLOW_DB_PASSWORD"));
        dataSource.setConnectTimeout(5);
        dataSource.setSocketTimeout(15);
        String newSchema = "devflow_queue_it_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + newSchema);
        }
        schema = newSchema;
        dataSource.setCurrentSchema(schema);
        queue = new PostgresJobQueue(dataSource);
        queue.initialize();
    }

    @AfterEach
    void removeOnlyThisTestsSchema() throws SQLException {
        if (schema != null) {
            try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
                statement.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    @Test
    void recoversAnAbandonedClaimAndRejectsItsOldToken() throws SQLException {
        var run = jobInput();
        enqueue(run);
        var abandoned = queue.claim(LEASE).orElseThrow();
        assertEquals(run.id(), abandoned.runId());
        assertEquals(1, abandoned.attempt());
        assertEquals(RUNNING, find(run).status());
        assertTrue(queue.claim(LEASE).isEmpty(), "An active lease is not available");

        expire(run);
        assertFalse(queue.complete(abandoned, "expired result"));
        var restarted = new PostgresJobQueue(dataSource);
        restarted.initialize();
        var replacement = restarted.claim(LEASE).orElseThrow();
        assertEquals(run.id(), replacement.runId());
        assertEquals(run.revision(), replacement.revision());
        assertEquals(run.request(), replacement.request());
        assertEquals(2, replacement.attempt());
        assertNotEquals(abandoned.token(), replacement.token());

        assertFalse(queue.complete(abandoned, "stale result"));
        assertTrue(restarted.complete(replacement, "fresh result"));
        var result = find(run);
        assertEquals(SUCCEEDED, result.status());
        assertEquals(2, result.attempts());
        assertEquals("fresh result", result.result());
    }

    @Test
    void becomesFailedAfterTheThirdAttemptAndEnqueueCannotResetIt() throws SQLException {
        var run = jobInput();
        enqueue(run);
        enqueue(run);
        assertEquals(PENDING, find(run).status());
        assertEquals(0, find(run).attempts());

        for (int attempt = 1; attempt <= 3; attempt++) {
            var lease = queue.claim(LEASE).orElseThrow();
            assertEquals(run.id(), lease.runId());
            assertEquals(attempt, lease.attempt());
            assertTrue(queue.fail(lease));
        }

        assertEquals(FAILED, find(run).status());
        assertEquals(3, find(run).attempts());
        enqueue(run);
        assertEquals(FAILED, find(run).status());
        assertEquals(3, find(run).attempts());
        assertTrue(queue.claim(LEASE).isEmpty(), "Duplicate enqueue must not create another attempt");
    }

    @Test
    void thirdAbandonedClaimCannotBeReclaimed() throws SQLException {
        var run = jobInput();
        enqueue(run);
        for (int attempt = 1; attempt <= 3; attempt++) {
            var abandoned = queue.claim(LEASE).orElseThrow();
            assertEquals(attempt, abandoned.attempt());
            expire(run);
            assertFalse(queue.complete(abandoned, "too late"));
        }

        assertTrue(queue.claim(LEASE).isEmpty());
        assertEquals(FAILED, find(run).status());
        assertEquals(3, find(run).attempts());
    }

    private VersionedWorkflow.Run jobInput() {
        return new VersionedWorkflow.Run(UUID.randomUUID(), "feature", 1, 1, "Prepare a report",
                VersionedWorkflow.Status.WAITING_REVIEW, List.of(VersionedWorkflow.Step.PLAN), 1, null);
    }

    private void enqueue(VersionedWorkflow.Run run) throws SQLException {
        try (var connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            queue.enqueue(connection, run);
            connection.commit();
        }
    }

    private PostgresJobQueue.Job find(VersionedWorkflow.Run run) throws SQLException {
        try (var connection = dataSource.getConnection()) {
            return queue.find(connection, run.id(), run.revision()).orElseThrow();
        }
    }

    private void expire(VersionedWorkflow.Run run) throws SQLException {
        // Move only this test's lease behind the PostgreSQL clock; no timing-sensitive sleeps.
        try (var connection = dataSource.getConnection(); var update = connection.prepareStatement("""
                UPDATE devflow_workflow_job SET lease_until = CURRENT_TIMESTAMP - INTERVAL '1 second'
                WHERE run_id = ? AND revision = ?
                """)) {
            update.setObject(1, run.id());
            update.setInt(2, run.revision());
            assertEquals(1, update.executeUpdate());
        }
    }

    private static String requiredEnv(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Set " + key + " for PostgreSQL integration tests");
        }
        return value;
    }
}
