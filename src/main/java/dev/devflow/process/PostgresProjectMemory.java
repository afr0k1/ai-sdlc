package dev.devflow.process;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import dev.devflow.process.VersionedWorkflow.Conflict;
import dev.devflow.process.VersionedWorkflow.NotFound;

/** Append-only operator decisions, pinned to the exact run revision that consumes them. */
public final class PostgresProjectMemory {
    private static final String LATEST = """
            SELECT DISTINCT ON (id) id, version, guidance, source, operator, confirmed_at, enabled
            FROM devflow_project_rule_event ORDER BY id, version DESC
            """;

    public record Rule(UUID id, int version, String guidance, String source,
                       String operator, Instant confirmedAt, boolean enabled) {}

    public static void initialize(Connection connection) throws SQLException {
        try (var sql = connection.createStatement()) {
            sql.execute("SELECT pg_advisory_xact_lock(1146504780, 4)");
            sql.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS devflow_project_rule_event (
                        id uuid NOT NULL, version int NOT NULL CHECK (version > 0),
                        guidance text NOT NULL, source text NOT NULL, operator text NOT NULL,
                        confirmed_at timestamptz NOT NULL, enabled boolean NOT NULL,
                        PRIMARY KEY (id, version)
                    )
                    """);
            sql.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS devflow_project_rule_binding (
                        run_id uuid NOT NULL, revision int NOT NULL, rule_id uuid NOT NULL,
                        rule_version int NOT NULL, PRIMARY KEY (run_id, revision, rule_id),
                        FOREIGN KEY (rule_id, rule_version) REFERENCES devflow_project_rule_event (id, version)
                    )
                    """);
        }
    }

    /** Writes are serialized by the caller's workflow lock. */
    public Rule save(Connection connection, UUID id, int expected, String guidance, String source,
                     boolean enabled, String operator, Instant now) throws SQLException {
        if (id == null) {
            if (expected != 0 || !enabled) throw new IllegalArgumentException("Invalid new project rule");
            id = UUID.randomUUID();
        } else {
            var current = history(connection, id).getFirst();
            if (current.version() != expected) throw new Conflict("Project rule has a newer version");
        }
        guidance = line(guidance, 240);
        source = line(source, 160);
        if (enabled) {
            try (var query = connection.prepareStatement("SELECT count(*) FROM (" + LATEST
                    + ") rules WHERE enabled AND id <> ?")) {
                query.setObject(1, id);
                try (var rows = query.executeQuery()) {
                    rows.next();
                    if (rows.getInt(1) >= 6) throw new Conflict("At most six active project rules are allowed");
                }
            }
        }
        try (var query = connection.prepareStatement("""
                INSERT INTO devflow_project_rule_event VALUES (?, ?, ?, ?, ?, ?, ?)
                RETURNING id, version, guidance, source, operator, confirmed_at, enabled
                """)) {
            query.setObject(1, id);
            query.setInt(2, Math.addExact(expected, 1));
            query.setString(3, guidance);
            query.setString(4, source);
            query.setString(5, operator);
            query.setObject(6, now.atOffset(ZoneOffset.UTC));
            query.setBoolean(7, enabled);
            try (var rows = query.executeQuery()) {
                rows.next();
                return rule(rows);
            }
        }
    }

    public List<Rule> latest(Connection connection) throws SQLException {
        try (var sql = connection.createStatement();
             var rows = sql.executeQuery("SELECT * FROM (" + LATEST
                     + ") rules ORDER BY enabled DESC, confirmed_at DESC, id LIMIT 100")) {
            return rules(rows);
        }
    }

    public List<Rule> history(Connection connection, UUID id) throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT * FROM devflow_project_rule_event WHERE id = ? ORDER BY version DESC LIMIT 100
                """)) {
            query.setObject(1, id);
            try (var rows = query.executeQuery()) {
                var history = rules(rows);
                if (history.isEmpty()) throw new NotFound("Project rule not found");
                return history;
            }
        }
    }

    public void bind(Connection connection, UUID runId, int revision) throws SQLException {
        try (var query = connection.prepareStatement("""
                INSERT INTO devflow_project_rule_binding (run_id, revision, rule_id, rule_version)
                SELECT ?, ?, id, version FROM (
                """ + LATEST + ") rules WHERE enabled")) {
            query.setObject(1, runId);
            query.setInt(2, revision);
            query.executeUpdate();
        }
    }

    public List<Rule> bound(Connection connection, UUID runId, int revision) throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT event.* FROM devflow_project_rule_binding binding
                JOIN devflow_project_rule_event event ON event.id = binding.rule_id
                  AND event.version = binding.rule_version
                WHERE binding.run_id = ? AND binding.revision = ? ORDER BY event.id
                """)) {
            query.setObject(1, runId);
            query.setInt(2, revision);
            try (var rows = query.executeQuery()) {
                return rules(rows);
            }
        }
    }

    private static String line(String value, int maxLength) {
        if (value == null || value.isBlank() || value.strip().length() > maxLength
                || value.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Project rule text and source must be bounded single lines");
        }
        return value.strip();
    }

    private static List<Rule> rules(ResultSet rows) throws SQLException {
        var result = new ArrayList<Rule>();
        while (rows.next()) result.add(rule(rows));
        return List.copyOf(result);
    }

    private static Rule rule(ResultSet row) throws SQLException {
        return new Rule(row.getObject("id", UUID.class), row.getInt("version"), row.getString("guidance"),
                row.getString("source"), row.getString("operator"),
                row.getObject("confirmed_at", OffsetDateTime.class).toInstant(), row.getBoolean("enabled"));
    }
}
