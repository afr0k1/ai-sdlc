package dev.devflow.server;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class AutonomousProgressControllerTest {
    @TempDir Path temp;

    @Test
    void ignoresUntrustedFilesAndShowsOnlyRecentSanitizedRuns() throws Exception {
        Path folder = temp.resolve("autonomous");
        assertTrue(AutonomousProgressController.readRuns(folder).isEmpty());
        Files.createDirectory(folder);
        for (int i = 0; i < 22; i++) {
            String id = UUID.randomUUID().toString();
            Files.writeString(folder.resolve(id + ".json"), snapshot(id, String.format("2026-12-21T05:30:%02dZ", i)));
        }
        String id = UUID.randomUUID().toString();
        Files.writeString(folder.resolve(id + ".json"), snapshot(id, "not-a-date"));
        if (!System.getProperty("os.name").startsWith("Windows")) {
            String linked = UUID.randomUUID().toString();
            Files.createSymbolicLink(folder.resolve(linked + ".json"),
                    Files.writeString(temp.resolve("private.json"), snapshot(linked, "2026-12-21T05:31:00Z")));
        }
        String oversized = UUID.randomUUID().toString();
        Files.writeString(folder.resolve(oversized + ".json"), snapshot(oversized, "2026-12-21T05:31:00Z") + " ".repeat(9_000));

        var rows = AutonomousProgressController.readRuns(folder);
        assertEquals(20, rows.size());
        var first = rows.getFirst();
        assertEquals("2026-12-21T05:30:21Z", first.updatedAt());
        assertEquals("OrderFilter", first.target());
        assertEquals("ready_for_review", first.status());
        assertEquals("compile_failed", first.attempts().getFirst().status());
        assertEquals("passed", first.attempts().getLast().status());
        assertFalse(first.toString().contains("DO_NOT_RETURN"));
    }

    private static String snapshot(String id, String instant) {
        return """
                {"id":"%s","updatedAt":"%s","target":"examples/order-filter/src/OrderFilter.java",
                "baseCommit":"%s","maxAttempts":3,"currentAttempt":2,"status":"ready_for_review",
                "baseline":"test_failed","privateField":"DO_NOT_RETURN",
                "attempts":[{"number":1,"status":"compile_failed"},{"number":2,"status":"passed"}]}
                """.formatted(id, instant, "a".repeat(40));
    }
}
