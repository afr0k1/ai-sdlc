package dev.devflow.process;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;
import java.util.function.Function;

import javax.sql.DataSource;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import dev.devflow.process.VersionedWorkflow.Snapshot;

/** Single-tenant pilot store: one PostgreSQL JSONB snapshot, one lock for all writes. */
public final class PostgresWorkflowStore {
    private static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS devflow_workflow_snapshot (
                id integer PRIMARY KEY CHECK (id = 1),
                state jsonb NOT NULL
            )
            """;
    private static final String INITIALIZE = """
            INSERT INTO devflow_workflow_snapshot (id, state)
            VALUES (1, CAST(? AS jsonb)) ON CONFLICT (id) DO NOTHING
            """;
    private static final String READ = "SELECT state FROM devflow_workflow_snapshot WHERE id = 1";
    private static final String UPDATE = """
            UPDATE devflow_workflow_snapshot SET state = CAST(? AS jsonb) WHERE id = 1
            """;

    private final DataSource dataSource;
    private final JsonMapper mapper;

    public PostgresWorkflowStore(DataSource dataSource, JsonMapper mapper) {
        this.dataSource = Objects.requireNonNull(dataSource);
        this.mapper = Objects.requireNonNull(mapper);
    }

    /** Initializes the schema without replacing existing state, including during concurrent startup. */
    public void initialize() {
        transaction(false, "initialize", connection -> {
            try (var schema = connection.createStatement()) {
                // App-scoped DDL lock: IF NOT EXISTS alone does not serialize concurrent creates.
                schema.execute("SELECT pg_advisory_xact_lock(1146504780, 1)");
                schema.executeUpdate(CREATE_TABLE);
            }
            try (var insert = connection.prepareStatement(INITIALIZE)) {
                insert.setString(1, encode(Snapshot.empty()));
                insert.executeUpdate();
            }
            return null;
        });
    }

    /** The callback must not perform external I/O; it runs while the write lock is held. */
    public <T> T apply(boolean write, Function<VersionedWorkflow, T> command) {
        Objects.requireNonNull(command);
        return withWorkflow(write, (workflow, connection) -> command.apply(workflow));
    }

    /** Allows the server to update tightly coupled DB state in the same transaction. */
    public <T> T withWorkflow(boolean write, WorkflowCommand<T> command) {
        Objects.requireNonNull(command);
        return transaction(!write, write ? "write" : "read", connection -> {
            Snapshot snapshot = read(connection, write);
            T result = command.run(new VersionedWorkflow(snapshot), connection);
            if (write) {
                try (var update = connection.prepareStatement(UPDATE)) {
                    update.setString(1, encode(snapshot));
                    if (update.executeUpdate() != 1) {
                        throw new IllegalStateException("DevFlow workflow state was not updated");
                    }
                }
            }
            return result;
        });
    }

    private Snapshot read(Connection connection, boolean write) throws SQLException {
        try (var select = connection.prepareStatement(write ? READ + " FOR UPDATE" : READ);
             var rows = select.executeQuery()) {
            if (!rows.next()) {
                throw new IllegalStateException("DevFlow workflow store is not initialized");
            }
            try {
                Snapshot snapshot = mapper.readValue(rows.getString(1), Snapshot.class);
                if (snapshot == null) {
                    throw new IllegalStateException("DevFlow workflow state is missing");
                }
                return snapshot;
            } catch (JacksonException invalidState) {
                // Do not leak excerpts from stored requests in an exception.
                throw new IllegalStateException("DevFlow workflow state cannot be decoded");
            }
        }
    }

    private String encode(Snapshot snapshot) {
        try {
            return mapper.writeValueAsString(snapshot);
        } catch (JacksonException invalidState) {
            throw new IllegalStateException("DevFlow workflow state cannot be encoded");
        }
    }

    private <T> T transaction(boolean readOnly, String operation, SqlCommand<T> command) {
        try (var connection = dataSource.getConnection()) {
            connection.setReadOnly(readOnly);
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
        return new IllegalStateException("Cannot " + operation + " DevFlow workflow store" + detail);
    }

    @FunctionalInterface
    public interface WorkflowCommand<T> {
        T run(VersionedWorkflow workflow, Connection connection) throws SQLException;
    }

    @FunctionalInterface
    private interface SqlCommand<T> {
        T run(Connection connection) throws SQLException;
    }
}
