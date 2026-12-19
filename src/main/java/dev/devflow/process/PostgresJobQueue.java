package dev.devflow.process;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import javax.sql.DataSource;

/** Durable local-simulation jobs. A lease is fencing data, not permission to run external work. */
public final class PostgresJobQueue {
    public enum Status { PENDING, RUNNING, SUCCEEDED, FAILED }

    public record Lease(UUID runId, int revision, UUID token, int attempt,
                        String request, String process, int version) {}

    public record Job(UUID runId, int revision, Status status, int attempts, String result) {}

    private static final int MAX_ATTEMPTS = 3;
    private static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS devflow_workflow_job (
                run_id uuid NOT NULL,
                revision integer NOT NULL CHECK (revision > 0),
                request text NOT NULL,
                process text NOT NULL,
                version integer NOT NULL CHECK (version > 0),
                status text NOT NULL DEFAULT 'PENDING'
                    CHECK (status IN ('PENDING', 'RUNNING', 'SUCCEEDED', 'FAILED')),
                attempts integer NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 3),
                result text,
                lease_token uuid,
                lease_until timestamptz,
                created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
                PRIMARY KEY (run_id, revision),
                CHECK ((status = 'RUNNING' AND lease_token IS NOT NULL AND lease_until IS NOT NULL)
                       OR (status <> 'RUNNING' AND lease_token IS NULL AND lease_until IS NULL))
            )
            """;
    private static final String ENQUEUE = """
            INSERT INTO devflow_workflow_job (run_id, revision, request, process, version)
            VALUES (?, ?, ?, ?, ?) ON CONFLICT (run_id, revision) DO NOTHING
            """;
    private static final String FIND = """
            SELECT status, attempts, result FROM devflow_workflow_job WHERE run_id = ? AND revision = ?
            """;
    private static final String EXPIRE_EXHAUSTED = """
            WITH expired AS (
                SELECT run_id, revision FROM devflow_workflow_job
                WHERE status = 'RUNNING' AND attempts >= ? AND lease_until <= statement_timestamp()
                ORDER BY lease_until, run_id, revision
                LIMIT 64 FOR UPDATE SKIP LOCKED
            )
            UPDATE devflow_workflow_job AS job
            SET status = 'FAILED', lease_token = NULL, lease_until = NULL
            FROM expired WHERE job.run_id = expired.run_id AND job.revision = expired.revision
            """;
    private static final String CLAIM = """
            WITH candidate AS (
                SELECT run_id, revision FROM devflow_workflow_job
                WHERE attempts < ? AND (status = 'PENDING'
                    OR (status = 'RUNNING' AND lease_until <= statement_timestamp()))
                ORDER BY created_at, run_id, revision
                LIMIT 1 FOR UPDATE SKIP LOCKED
            )
            UPDATE devflow_workflow_job AS job
            SET status = 'RUNNING', attempts = attempts + 1, lease_token = ?,
                lease_until = clock_timestamp() + (? * INTERVAL '1 millisecond')
            FROM candidate WHERE job.run_id = candidate.run_id AND job.revision = candidate.revision
            RETURNING job.run_id, job.revision, job.attempts, job.request, job.process, job.version
            """;
    private static final String LOCK_RUNNING = """
            SELECT 1 FROM devflow_workflow_job
            WHERE run_id = ? AND revision = ? AND status = 'RUNNING' AND lease_token = ?
            FOR UPDATE
            """;
    private static final String FINISH = """
            UPDATE devflow_workflow_job
            SET status = CASE WHEN ? THEN 'SUCCEEDED' WHEN attempts >= ? THEN 'FAILED' ELSE 'PENDING' END,
                result = ?, lease_token = NULL, lease_until = NULL
            WHERE run_id = ? AND revision = ? AND status = 'RUNNING'
                AND lease_token = ? AND lease_until > clock_timestamp()
            """;

    private final DataSource dataSource;

    public PostgresJobQueue(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource);
    }

    public void initialize() {
        transaction("initialize", connection -> {
            try (var schema = connection.createStatement()) {
                schema.execute("SELECT pg_advisory_xact_lock(1146504780, 2)");
                schema.executeUpdate(CREATE_TABLE);
            }
            return null;
        });
    }

    /** Must be called in the same transaction that persists the run revision. */
    public void enqueue(Connection connection, VersionedWorkflow.Run run) throws SQLException {
        try (var insert = connection.prepareStatement(ENQUEUE)) {
            insert.setObject(1, run.id());
            insert.setInt(2, run.revision());
            insert.setString(3, run.request());
            insert.setString(4, run.process());
            insert.setInt(5, run.version());
            insert.executeUpdate();
        }
    }

    public Optional<Job> find(Connection connection, UUID runId, int revision) throws SQLException {
        try (var query = connection.prepareStatement(FIND)) {
            query.setObject(1, runId);
            query.setInt(2, revision);
            try (var rows = query.executeQuery()) {
                return rows.next() ? Optional.of(new Job(runId, revision,
                        Status.valueOf(rows.getString(1)), rows.getInt(2), rows.getString(3))) : Optional.empty();
            }
        }
    }

    public Optional<Lease> claim(Duration duration) {
        Objects.requireNonNull(duration);
        long millis;
        try {
            millis = duration.toMillis();
        } catch (ArithmeticException tooLarge) {
            throw new IllegalArgumentException("Invalid lease duration");
        }
        if (millis < 1) {
            throw new IllegalArgumentException("Lease duration must be at least one millisecond");
        }
        return transaction("claim", connection -> {
            try (var expire = connection.prepareStatement(EXPIRE_EXHAUSTED)) {
                expire.setInt(1, MAX_ATTEMPTS);
                expire.executeUpdate();
            }
            UUID token = UUID.randomUUID();
            try (var claim = connection.prepareStatement(CLAIM)) {
                claim.setInt(1, MAX_ATTEMPTS);
                claim.setObject(2, token);
                claim.setLong(3, millis);
                try (var rows = claim.executeQuery()) {
                    return rows.next() ? Optional.of(new Lease(rows.getObject(1, UUID.class), rows.getInt(2),
                            token, rows.getInt(3), rows.getString(4), rows.getString(5), rows.getInt(6)))
                            : Optional.empty();
                }
            }
        });
    }

    public boolean complete(Lease lease, String result) {
        return finish(lease, true, Objects.requireNonNull(result));
    }

    public boolean fail(Lease lease) {
        return finish(lease, false, null);
    }

    private boolean finish(Lease lease, boolean succeeded, String result) {
        Objects.requireNonNull(lease);
        return transaction(succeeded ? "complete" : "fail", connection -> {
            // Lock first, then compare against the database clock after any wait for that lock.
            try (var lock = connection.prepareStatement(LOCK_RUNNING)) {
                lock.setObject(1, lease.runId());
                lock.setInt(2, lease.revision());
                lock.setObject(3, lease.token());
                try (var rows = lock.executeQuery()) {
                    if (!rows.next()) {
                        return false;
                    }
                }
            }
            try (var update = connection.prepareStatement(FINISH)) {
                update.setBoolean(1, succeeded);
                update.setInt(2, MAX_ATTEMPTS);
                update.setString(3, result);
                update.setObject(4, lease.runId());
                update.setInt(5, lease.revision());
                update.setObject(6, lease.token());
                return update.executeUpdate() == 1;
            }
        });
    }

    private <T> T transaction(String operation, SqlCommand<T> command) {
        try (var connection = dataSource.getConnection()) {
            connection.setReadOnly(false);
            connection.setAutoCommit(false);
            try {
                T result = command.run(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException | Error failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(databaseError("roll back", rollbackFailure));
                }
                throw failure;
            }
        } catch (SQLException failure) {
            throw databaseError(operation, failure);
        }
    }

    private static IllegalStateException databaseError(String operation, SQLException failure) {
        String code = failure.getSQLState();
        String detail = code != null && code.matches("[A-Z0-9]{5}") ? " (SQLSTATE " + code + ")" : "";
        return new IllegalStateException("Cannot " + operation + " DevFlow job queue" + detail);
    }

    @FunctionalInterface
    private interface SqlCommand<T> {
        T run(Connection connection) throws SQLException;
    }
}
