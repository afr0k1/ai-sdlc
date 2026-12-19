package dev.devflow.process;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class VersionedWorkflow {
    public enum Step {
        REQUIREMENTS_APPROVAL, PLAN, IMPLEMENT, UX_CHECK, CI, REVIEW
    }

    public enum Status {
        WAITING_REQUIREMENTS, WAITING_REVIEW, SIMULATION_COMPLETE
    }

    public record Template(String process, int version, List<Step> steps) {
        public Template {
            if (process == null || !process.matches("[a-z][a-z0-9-]*") || version < 1) {
                throw new IllegalArgumentException("Invalid process name or version");
            }
            steps = List.copyOf(steps);
            if (!steps.containsAll(List.of(Step.PLAN, Step.IMPLEMENT, Step.CI, Step.REVIEW))
                    || (process.equals("feature") && !steps.contains(Step.REQUIREMENTS_APPROVAL))) {
                throw new IllegalArgumentException("Required workflow steps are missing");
            }
            for (int i = 1; i < steps.size(); i++) {
                if (steps.get(i - 1).ordinal() >= steps.get(i).ordinal()) {
                    throw new IllegalArgumentException("Workflow steps must be unique and in supported order");
                }
            }
        }

        String key() {
            return process + ":" + version;
        }
    }

    public record Run(UUID id, String process, int version, int revision, String request,
                      Status status, List<Step> executed, Integer requirementsApprovedRevision,
                      Integer reviewApprovedRevision) {
        public Run {
            executed = List.copyOf(executed);
        }
    }

    public record Snapshot(Map<String, Template> templates, Map<UUID, Run> runs) {
        public Snapshot {
            templates = new HashMap<>(templates);
            runs = new HashMap<>(runs);
        }

        public static Snapshot empty() {
            return new Snapshot(Map.of(), Map.of());
        }
    }

    private final Snapshot state;

    public VersionedWorkflow(Snapshot state) {
        this.state = state;
    }

    public Template publish(Template template) {
        var existing = state.templates().get(template.key());
        if (existing != null) {
            if (existing.equals(template)) {
                return existing;
            }
            throw new IllegalArgumentException("Published template versions are immutable");
        }
        int expectedVersion = state.templates().values().stream()
                .filter(p -> p.process().equals(template.process()))
                .mapToInt(Template::version).max().orElse(0) + 1;
        if (template.version() != expectedVersion) {
            throw new IllegalArgumentException("Expected next process version " + expectedVersion);
        }
        state.templates().put(template.key(), template);
        return template;
    }

    public Run start(String process, String request) {
        var template = state.templates().values().stream().filter(p -> p.process().equals(process))
                .max(java.util.Comparator.comparingInt(Template::version))
                .orElseThrow(() -> new IllegalArgumentException("No published process: " + process));
        var run = new Run(UUID.randomUUID(), process, template.version(), 1, nonBlank(request),
                Status.WAITING_REQUIREMENTS, List.of(), null, null);
        return save(advance(run));
    }

    public Run show(UUID id) {
        var run = state.runs().get(id);
        if (run == null) {
            throw new IllegalArgumentException("Unknown run: " + id);
        }
        return run;
    }

    public Run revise(UUID id, int expectedRevision, String request) {
        var run = show(id);
        requireRevision(run, expectedRevision);
        if (run.status() == Status.SIMULATION_COMPLETE) {
            throw new IllegalArgumentException("A completed run cannot be revised");
        }
        return save(advance(new Run(id, run.process(), run.version(), run.revision() + 1,
                nonBlank(request), Status.WAITING_REQUIREMENTS, List.of(), null, null)));
    }

    public Run approve(UUID id, int expectedRevision) {
        var run = show(id);
        requireRevision(run, expectedRevision);
        if (run.status() != Status.WAITING_REQUIREMENTS) {
            throw new IllegalArgumentException("Run is not waiting for requirements approval");
        }
        return save(advance(new Run(id, run.process(), run.version(), run.revision(), run.request(),
                run.status(), run.executed(), run.revision(), null)));
    }

    public Run review(UUID id, int expectedRevision) {
        var run = show(id);
        requireRevision(run, expectedRevision);
        if (run.status() != Status.WAITING_REVIEW) {
            throw new IllegalArgumentException("Run is not waiting for review");
        }
        return save(advance(new Run(id, run.process(), run.version(), run.revision(), run.request(),
                run.status(), run.executed(), run.requirementsApprovedRevision(), run.revision())));
    }

    private Run advance(Run run) {
        var template = state.templates().get(run.process() + ":" + run.version());
        if (template == null) {
            throw new IllegalStateException("Pinned template is missing");
        }
        // Automatic steps are deliberately only recorded, not performed, in this slice.
        var executed = new ArrayList<Step>();
        Status status = Status.SIMULATION_COMPLETE;
        for (Step step : template.steps()) {
            if (step == Step.REQUIREMENTS_APPROVAL && run.requirementsApprovedRevision() == null) {
                status = Status.WAITING_REQUIREMENTS;
                break;
            }
            if (step == Step.REVIEW && run.reviewApprovedRevision() == null) {
                status = Status.WAITING_REVIEW;
                break;
            }
            executed.add(step);
        }
        return new Run(run.id(), run.process(), run.version(), run.revision(), run.request(), status,
                executed, run.requirementsApprovedRevision(), run.reviewApprovedRevision());
    }

    private Run save(Run run) {
        state.runs().put(run.id(), run);
        return run;
    }

    private static void requireRevision(Run run, int expectedRevision) {
        if (run.revision() != expectedRevision) {
            throw new IllegalArgumentException("Stale revision: expected " + expectedRevision
                    + ", current " + run.revision());
        }
    }

    private static String nonBlank(String request) {
        if (request == null || request.isBlank()) {
            throw new IllegalArgumentException("Request cannot be blank");
        }
        return request;
    }
}
