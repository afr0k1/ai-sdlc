package dev.devflow.process;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;

import static dev.devflow.process.VersionedWorkflow.*;

public final class FlowCli {
    private FlowCli() {}

    public static boolean requested(String[] args) {
        return java.util.Arrays.stream(args).anyMatch(arg -> arg.startsWith("--flow=") || arg.equals("--flow"));
    }

    public static void main(String[] args) {
        try {
            execute(args);
        } catch (IllegalArgumentException | IOException problem) {
            System.err.println("DevFlow: " + problem.getMessage());
            System.exit(2);
        }
    }

    private static void execute(String[] args) throws IOException {
        var options = parse(args);
        String action = require(options, "flow");
        Set<String> allowed = switch (action) {
            case "publish" -> Set.of("template", "template-file");
            case "start" -> Set.of("process", "request");
            case "show" -> Set.of("run");
            case "revise" -> Set.of("run", "revision", "request");
            case "approve", "review" -> Set.of("run", "revision");
            default -> throw new IllegalArgumentException("Unknown command: " + action);
        };
        for (String option : options.keySet()) {
            if (!option.equals("flow") && !option.equals("flow-store") && !allowed.contains(option)) {
                throw new IllegalArgumentException("Unexpected option: --" + option);
            }
        }
        var store = new FileWorkflowStore(Path.of(require(options, "flow-store")));
        if (action.equals("publish")) {
            Template template = readTemplate(options);
            Template published = store.apply(true, workflow -> workflow.publish(template));
            System.out.printf("process=%s%nversion=%d%n", published.process(), published.version());
            return;
        }
        var run = store.apply(!action.equals("show"), workflow -> switch (action) {
            case "start" -> workflow.start(require(options, "process"), require(options, "request"));
            case "show" -> workflow.show(uuid(options));
            case "revise" -> workflow.revise(uuid(options), revision(options), require(options, "request"));
            case "approve" -> workflow.approve(uuid(options), revision(options));
            case "review" -> workflow.review(uuid(options), revision(options));
            default -> throw new IllegalStateException("Unexpected command");
        });
        System.out.printf("run=%s%nprocess=%s%nversion=%d%nrevision=%d%nstatus=%s%nexecuted=%s%n",
                run.id(), run.process(), run.version(), run.revision(), run.status(),
                FileWorkflowStore.formatSteps(run.executed()));
    }

    private static Template readTemplate(Map<String, String> options) throws IOException {
        if (options.containsKey("template") == options.containsKey("template-file")) {
            throw new IllegalArgumentException("Provide exactly one of --template and --template-file");
        }
        var values = new Properties();
        if (options.containsKey("template-file")) {
            try (var reader = Files.newBufferedReader(Path.of(require(options, "template-file")))) {
                values.load(reader);
            }
        } else {
            String key = require(options, "template");
            if (!key.matches("[a-z][a-z0-9-]*")) {
                throw new IllegalArgumentException("Invalid template name");
            }
            try (var input = FlowCli.class.getResourceAsStream("/processes/" + key + ".properties")) {
                if (input == null) {
                    throw new IllegalArgumentException("Unknown template: " + key);
                }
                values.load(input);
            }
        }
        if (!values.stringPropertyNames().equals(Set.of("process", "version", "steps"))) {
            throw new IllegalArgumentException("Template must specify process, version, and steps");
        }
        return new Template(values.getProperty("process"), Integer.parseInt(values.getProperty("version")),
                FileWorkflowStore.parseSteps(values.getProperty("steps")));
    }

    private static Map<String, String> parse(String[] args) {
        Map<String, String> values = new LinkedHashMap<>();
        for (String arg : args) {
            int split = arg.indexOf('=');
            if (!arg.startsWith("--") || split < 3) {
                throw new IllegalArgumentException("Expected --option=value: " + arg);
            }
            String name = arg.substring(2, split);
            if (values.putIfAbsent(name, arg.substring(split + 1)) != null) {
                throw new IllegalArgumentException("Duplicate option: --" + name);
            }
        }
        return values;
    }

    private static String require(Map<String, String> options, String name) {
        String value = options.get(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing --" + name);
        }
        return value;
    }

    private static UUID uuid(Map<String, String> options) {
        return UUID.fromString(require(options, "run"));
    }

    private static int revision(Map<String, String> options) {
        return Integer.parseInt(require(options, "revision"));
    }
}
