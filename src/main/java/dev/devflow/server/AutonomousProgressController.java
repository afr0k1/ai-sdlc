package dev.devflow.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@RestController
@Profile("server")
class AutonomousProgressController {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Set<String> STAGES = Set.of("checking_baseline", "generating", "checking_attempt",
            "retrying", "ready_for_review", "already_passes", "invalid_baseline",
            "attempts_exhausted", "failed", "interrupted");
    private static final Set<String> RESULTS = Set.of("passed", "test_failed", "compile_failed", "no_change");
    private static final String TARGET = "examples/order-filter/src/OrderFilter.java";
    private static final String ID = "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}";
    private static final String COMMIT = "[a-f0-9]{40}|[a-f0-9]{64}";

    record Attempt(int number, String status) {}
    record Progress(String id, String target, String baseCommit, String updatedAt, String status,
                    String baseline, int currentAttempt, int maxAttempts, List<Attempt> attempts) {}

    @GetMapping("/api/autonomous-runs")
    List<Progress> runs() throws IOException {
        return readRuns(Path.of(".devflow", "autonomous"));
    }

    static List<Progress> readRuns(Path folder) throws IOException {
        if (Files.isSymbolicLink(folder.getParent()) || !Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        try (var files = Files.list(folder)) {
            return files.filter(file -> file.getFileName().toString().matches(ID + "\\.json"))
                    .map(AutonomousProgressController::readRun).filter(Objects::nonNull)
                    .sorted(Comparator.comparing((Progress item) -> Instant.parse(item.updatedAt())).reversed().thenComparing(Progress::id))
                    .limit(20).toList();
        }
    }

    private static Progress readRun(Path path) {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null;
        try (var file = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] data = file.readNBytes(8_193);
            if (data.length > 8_192) return null;
            var doc = JSON.readTree(data);
            String id = doc.path("id").asString("");
            String commit = doc.path("baseCommit").asString("");
            String status = doc.path("status").asString("");
            String baseline = doc.path("baseline").asString("");
            int max = integer(doc.path("maxAttempts"));
            int current = integer(doc.path("currentAttempt"));
            if (!path.getFileName().toString().equals(id + ".json") || !commit.matches(COMMIT)
                    || !TARGET.equals(doc.path("target").asString("")) || !STAGES.contains(status)
                    || (!baseline.isEmpty() && !Set.of("passed", "test_failed", "compile_failed").contains(baseline))
                    || max < 1 || max > 3 || current < 0 || current > max) return null;
            var entries = doc.path("attempts");
            if (!entries.isArray() || entries.size() > current) return null;
            var attempts = new ArrayList<Attempt>();
            for (var entry : entries) {
                int number = integer(entry.path("number"));
                String result = entry.path("status").asString("");
                if (number != attempts.size() + 1 || !RESULTS.contains(result)) return null;
                attempts.add(new Attempt(number, result));
            }
            if (status.equals("ready_for_review") && (attempts.isEmpty() || !attempts.getLast().status().equals("passed"))) {
                return null;
            }
            return new Progress(id, "OrderFilter", commit, Instant.parse(doc.path("updatedAt").asString("")).toString(),
                    status, baseline, current, max, List.copyOf(attempts));
        } catch (IOException | RuntimeException invalidOrRemoved) {
            // Local writers replace snapshots atomically; skip invalid/stale directory entries.
            return null;
        }
    }

    private static int integer(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToInt() ? value.asInt() : -1;
    }
}
