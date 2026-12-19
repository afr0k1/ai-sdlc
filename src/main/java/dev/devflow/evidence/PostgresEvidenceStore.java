package dev.devflow.evidence;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import javax.sql.DataSource;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import dev.devflow.evidence.AcceptanceEvidence.Contract;
import dev.devflow.evidence.AcceptanceEvidence.Report;
import dev.devflow.process.VersionedWorkflow.Conflict;

/** Keeps a single immutable contract and report per workflow run revision. */
public final class PostgresEvidenceStore {
    public record Entry(Contract contract, Report report) {}

    private static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS devflow_acceptance_evidence (
                run_id uuid NOT NULL,
                revision integer NOT NULL CHECK (revision > 0),
                contract jsonb NOT NULL CHECK (jsonb_typeof(contract) = 'object'),
                report jsonb CHECK (jsonb_typeof(report) = 'object'),
                PRIMARY KEY (run_id, revision)
            )
            """;
    private static final String FIND = """
            SELECT contract, report FROM devflow_acceptance_evidence WHERE run_id = ? AND revision = ?
            """;
    private static final String BIND = """
            INSERT INTO devflow_acceptance_evidence (run_id, revision, contract)
            VALUES (?, ?, CAST(? AS jsonb)) ON CONFLICT (run_id, revision) DO NOTHING
            """;
    private static final String SAVE_REPORT = """
            UPDATE devflow_acceptance_evidence SET report = CAST(? AS jsonb)
            WHERE run_id = ? AND revision = ? AND report IS NULL
            """;

    private final DataSource dataSource;
    private final JsonMapper mapper;

    public PostgresEvidenceStore(DataSource dataSource, JsonMapper mapper) {
        this.dataSource = Objects.requireNonNull(dataSource);
        this.mapper = Objects.requireNonNull(mapper);
    }

    /** Creates the table without modifying existing evidence, including during concurrent startup. */
    public void initialize() {
        try (var connection = dataSource.getConnection()) {
            connection.setReadOnly(false);
            connection.setAutoCommit(false);
            try {
                try (var schema = connection.createStatement()) {
                    schema.execute("SELECT pg_advisory_xact_lock(1146504780, 3)");
                    schema.executeUpdate(CREATE_TABLE);
                }
                connection.commit();
            } catch (SQLException | RuntimeException | Error failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(databaseError("roll back", rollbackFailure));
                }
                throw failure;
            }
        } catch (SQLException failure) {
            throw databaseError("initialize", failure);
        }
    }

    public Optional<Entry> find(Connection connection, UUID runId, int revision) throws SQLException {
        return find(connection, runId, revision, false);
    }

    /** Uses the caller's workflow transaction; a retry cannot replace a bound contract. */
    public Entry bind(Connection connection, Contract contract) throws SQLException {
        Objects.requireNonNull(contract);
        try (var insert = connection.prepareStatement(BIND)) {
            insert.setObject(1, contract.runId());
            insert.setInt(2, contract.revision());
            insert.setString(3, encode(contract));
            if (insert.executeUpdate() == 1) {
                return new Entry(contract, null);
            }
        }
        Entry existing = find(connection, contract.runId(), contract.revision(), true)
                .orElseThrow(() -> new IllegalStateException("Bound acceptance contract is missing"));
        if (!existing.contract().equals(contract)) {
            throw new Conflict("An acceptance contract is already bound to this run revision");
        }
        return existing;
    }

    /** Uses the caller's workflow transaction; only the first matching report may be saved. */
    public Entry saveReport(Connection connection, Report report) throws SQLException {
        Objects.requireNonNull(report);
        Entry existing = find(connection, report.runId(), report.revision(), true)
                .orElseThrow(() -> new Conflict("No acceptance contract is bound to this run revision"));
        if (!existing.contract().commit().equals(report.commit())) {
            throw new Conflict("Report commit does not match the acceptance contract");
        }
        if (existing.report() != null) {
            if (existing.report().equals(report)) {
                return existing;
            }
            throw new Conflict("An acceptance report is already saved for this run revision");
        }
        try (var update = connection.prepareStatement(SAVE_REPORT)) {
            update.setString(1, encode(report));
            update.setObject(2, report.runId());
            update.setInt(3, report.revision());
            if (update.executeUpdate() != 1) {
                throw new Conflict("The acceptance report could not be saved for this run revision");
            }
        }
        return new Entry(existing.contract(), report);
    }

    private Optional<Entry> find(Connection connection, UUID runId, int revision, boolean lock)
            throws SQLException {
        try (var query = connection.prepareStatement(lock ? FIND + " FOR UPDATE" : FIND)) {
            query.setObject(1, runId);
            query.setInt(2, revision);
            try (var row = query.executeQuery()) {
                if (!row.next()) {
                    return Optional.empty();
                }
                Contract contract = decode(row.getString(1), Contract.class);
                String storedReport = row.getString(2);
                Report report = storedReport == null ? null : decode(storedReport, Report.class);
                if (!runId.equals(contract.runId()) || revision != contract.revision()
                        || (report != null && (!runId.equals(report.runId()) || revision != report.revision()
                        || !contract.commit().equals(report.commit())))) {
                    throw new IllegalStateException("Stored acceptance evidence does not match its run revision");
                }
                return Optional.of(new Entry(contract, report));
            }
        }
    }

    private String encode(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JacksonException invalidData) {
            throw new IllegalStateException("Acceptance evidence cannot be encoded");
        }
    }

    private <T> T decode(String value, Class<T> type) {
        try {
            T decoded = mapper.readValue(value, type);
            if (decoded != null) {
                return decoded;
            }
        } catch (JacksonException invalidData) {
            // Do not leak excerpts from stored criteria or reports.
        }
        throw new IllegalStateException("Stored acceptance evidence cannot be decoded");
    }

    private static IllegalStateException databaseError(String operation, SQLException failure) {
        String code = failure.getSQLState();
        String detail = code != null && code.matches("[A-Z0-9]{5}") ? " (SQLSTATE " + code + ")" : "";
        return new IllegalStateException("Cannot " + operation + " DevFlow evidence store" + detail);
    }
}
