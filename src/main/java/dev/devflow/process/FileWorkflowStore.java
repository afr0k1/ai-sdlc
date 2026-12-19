package dev.devflow.process;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import static dev.devflow.process.VersionedWorkflow.*;

/** Local demo adapter. The file lock serializes independent CLI processes. */
final class FileWorkflowStore {
    private final Path directory;

    FileWorkflowStore(Path directory) {
        this.directory = directory.toAbsolutePath().normalize();
    }

    <T> T apply(boolean write, Function<VersionedWorkflow, T> command) throws IOException {
        Files.createDirectories(directory);
        var file = directory.resolve("workflow.properties");
        try (var channel = FileChannel.open(directory.resolve("workflow.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var ignored = channel.lock()) {
            Snapshot state = read(file);
            T result = command.apply(new VersionedWorkflow(state));
            if (write) {
                persist(file, state);
            }
            return result;
        }
    }

    private static Snapshot read(Path file) throws IOException {
        Snapshot state = Snapshot.empty();
        if (Files.notExists(file)) {
            return state;
        }
        var values = new Properties();
        try (var reader = Files.newBufferedReader(file)) {
            values.load(reader);
        }
        if (!"1".equals(values.getProperty("format"))) {
            throw new IOException("Unknown workflow state format");
        }
        for (String key : values.stringPropertyNames()) {
            if (key.startsWith("template.") && key.endsWith(".steps")) {
                String id = key.substring("template.".length(), key.length() - ".steps".length());
                int split = id.lastIndexOf(':');
                var template = new Template(id.substring(0, split), Integer.parseInt(id.substring(split + 1)),
                        parseSteps(values.getProperty(key)));
                state.templates().put(template.key(), template);
            }
            if (key.startsWith("run.") && key.endsWith(".request")) {
                String prefix = key.substring(0, key.length() - "request".length());
                UUID id = UUID.fromString(prefix.substring("run.".length(), prefix.length() - 1));
                var run = new Run(id, values.getProperty(prefix + "process"),
                        Integer.parseInt(values.getProperty(prefix + "version")),
                        Integer.parseInt(values.getProperty(prefix + "revision")), values.getProperty(key),
                        Status.valueOf(values.getProperty(prefix + "status")),
                        parseSteps(values.getProperty(prefix + "executed")),
                        optionalInt(values, prefix + "requirementsApproved"),
                        optionalInt(values, prefix + "reviewApproved"));
                state.runs().put(id, run);
            }
        }
        return state;
    }

    private void persist(Path file, Snapshot state) throws IOException {
        var values = new Properties();
        values.setProperty("format", "1");
        state.templates().values().forEach(t ->
                values.setProperty("template." + t.key() + ".steps", formatSteps(t.steps())));
        for (var run : state.runs().values()) {
            String prefix = "run." + run.id() + ".";
            values.setProperty(prefix + "process", run.process());
            values.setProperty(prefix + "version", Integer.toString(run.version()));
            values.setProperty(prefix + "revision", Integer.toString(run.revision()));
            values.setProperty(prefix + "request", run.request());
            values.setProperty(prefix + "status", run.status().name());
            values.setProperty(prefix + "executed", formatSteps(run.executed()));
            setOptionalInt(values, prefix + "requirementsApproved", run.requirementsApprovedRevision());
            setOptionalInt(values, prefix + "reviewApproved", run.reviewApprovedRevision());
        }
        Path temporary = Files.createTempFile(directory, "workflow-", ".tmp");
        try {
            try (var writer = Files.newBufferedWriter(temporary)) {
                values.store(writer, "DevFlow local simulation");
            }
            try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    static List<Step> parseSteps(String steps) {
        if (steps.isBlank()) {
            return List.of();
        }
        return Arrays.stream(steps.split(",", -1)).map(String::strip).map(Step::valueOf).toList();
    }

    static String formatSteps(List<Step> steps) {
        return steps.stream().map(Step::name).collect(Collectors.joining(","));
    }

    private static Integer optionalInt(Properties values, String key) {
        String value = values.getProperty(key);
        return value == null ? null : Integer.valueOf(value);
    }

    private static void setOptionalInt(Properties values, String key, Integer value) {
        if (value != null) {
            values.setProperty(key, value.toString());
        }
    }
}
