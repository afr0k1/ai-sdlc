package dev.devflow.process;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import dev.devflow.DeliveryWorkflow.Spec;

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
                      Integer reviewApprovedRevision, Boolean evidenceRequired, Boolean requirementsDraftRequired) {
        public Run {
            executed = List.copyOf(executed);
            evidenceRequired = Boolean.TRUE.equals(evidenceRequired);
            requirementsDraftRequired = Boolean.TRUE.equals(requirementsDraftRequired);
        }

        public Run(UUID id, String process, int version, int revision, String request,
                   Status status, List<Step> executed, Integer requirementsApprovedRevision,
                   Integer reviewApprovedRevision, Boolean evidenceRequired) {
            this(id, process, version, revision, request, status, executed,
                    requirementsApprovedRevision, reviewApprovedRevision, evidenceRequired, false);
        }

        public Run(UUID id, String process, int version, int revision, String request,
                   Status status, List<Step> executed, Integer requirementsApprovedRevision,
                   Integer reviewApprovedRevision) {
            this(id, process, version, revision, request, status, executed,
                    requirementsApprovedRevision, reviewApprovedRevision, false, false);
        }
    }

    public record RequirementDraft(UUID runId, int revision, Spec spec) {
        public RequirementDraft {
            if (runId == null || revision < 1 || spec == null) {
                throw new IllegalArgumentException("Expected a run, a positive revision, and a requirements spec");
            }
        }
    }

    public enum DecisionKind { APPROVE_REQUIREMENTS, APPROVE_REVIEW }

    public record Decision(UUID runId, int revision, DecisionKind decision, String operator, Instant at, String commit) {}

    public static final class Conflict extends IllegalArgumentException {
        public Conflict(String message) { super(message); }
    }

    public static final class NotFound extends IllegalArgumentException {
        public NotFound(String message) { super(message); }
    }

    public record Snapshot(Map<String, Template> templates, Map<UUID, Run> runs, List<Decision> decisions,
                           Map<String, RequirementDraft> requirementsDrafts) {
        public Snapshot {
            templates = new HashMap<>(templates);
            runs = new HashMap<>(runs);
            decisions = decisions == null ? new ArrayList<>() : new ArrayList<>(decisions);
            requirementsDrafts = requirementsDrafts == null ? new HashMap<>() : new HashMap<>(requirementsDrafts);
        }

        public Snapshot(Map<String, Template> templates, Map<UUID, Run> runs, List<Decision> decisions) {
            this(templates, runs, decisions, Map.of());
        }

        public Snapshot(Map<String, Template> templates, Map<UUID, Run> runs) {
            this(templates, runs, List.of(), Map.of());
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
            throw new Conflict("Published template versions are immutable");
        }
        int expectedVersion = state.templates().values().stream()
                .filter(p -> p.process().equals(template.process()))
                .mapToInt(Template::version).max().orElse(0) + 1;
        if (template.version() != expectedVersion) {
            throw new Conflict("Expected next process version " + expectedVersion);
        }
        state.templates().put(template.key(), template);
        return template;
    }

    public Run start(String process, String request) {
        return start(process, request, false);
    }

    public Run start(String process, String request, boolean evidenceRequired) {
        return start(process, request, evidenceRequired, false);
    }

    public Run start(String process, String request, boolean evidenceRequired, boolean requirementsDraftRequired) {
        var template = state.templates().values().stream().filter(p -> p.process().equals(process))
                .max(java.util.Comparator.comparingInt(Template::version))
                .orElseThrow(() -> new NotFound("No published process: " + process));
        if (requirementsDraftRequired && !template.steps().contains(Step.REQUIREMENTS_APPROVAL)) {
            throw new Conflict("A requirements-draft run requires a requirements approval step");
        }
        var run = new Run(UUID.randomUUID(), process, template.version(), 1, nonBlank(request),
                Status.WAITING_REQUIREMENTS, List.of(), null, null, evidenceRequired, requirementsDraftRequired);
        return save(advance(run));
    }

    public Run show(UUID id) {
        var run = state.runs().get(id);
        if (run == null) {
            throw new NotFound("Unknown run: " + id);
        }
        return run;
    }

    public Run revise(UUID id, int expectedRevision, String request) {
        var run = show(id);
        requireRevision(run, expectedRevision);
        if (run.status() == Status.SIMULATION_COMPLETE) {
            throw new Conflict("A completed run cannot be revised");
        }
        return save(advance(new Run(id, run.process(), run.version(), run.revision() + 1,
                nonBlank(request), Status.WAITING_REQUIREMENTS, List.of(), null, null,
                run.evidenceRequired(), run.requirementsDraftRequired())));
    }

    /** Returns the current revision's draft only, even when prior revisions had drafts. */
    public Optional<RequirementDraft> requirementsDraft(UUID id) {
        return Optional.ofNullable(currentDraft(show(id)));
    }

    public RequirementDraft saveRequirementsDraft(UUID id, int expectedRevision, Spec spec) {
        var run = show(id);
        requireRevision(run, expectedRevision);
        if (!run.requirementsDraftRequired() || run.status() != Status.WAITING_REQUIREMENTS) {
            throw new Conflict("Run is not accepting a requirements draft");
        }
        var proposed = new RequirementDraft(id, run.revision(), spec);
        var existing = currentDraft(run);
        if (existing != null) {
            if (existing.equals(proposed)) {
                return existing;
            }
            throw new Conflict("Requirements draft is already saved; create a new revision to change it");
        }
        state.requirementsDrafts().put(requirementsKey(id, run.revision()), proposed);
        return proposed;
    }

    public Run approve(UUID id, int expectedRevision) {
        var run = show(id);
        requireRevision(run, expectedRevision);
        if (run.status() != Status.WAITING_REQUIREMENTS) {
            throw new Conflict("Run is not waiting for requirements approval");
        }
        if (run.requirementsDraftRequired()) {
            var draft = currentDraft(run);
            if (draft == null) {
                throw new Conflict("Save a requirements draft for the current revision before approving it");
            }
            if (draft.spec().criteria().isEmpty() || !draft.spec().questions().isEmpty()) {
                throw new Conflict("Approval requires acceptance criteria and no open requirements questions");
            }
        }
        return save(advance(new Run(id, run.process(), run.version(), run.revision(), run.request(),
                run.status(), run.executed(), run.revision(), null, run.evidenceRequired(),
                run.requirementsDraftRequired())));
    }

    public Run review(UUID id, int expectedRevision) {
        return review(id, expectedRevision, null);
    }

    private Run review(UUID id, int expectedRevision, String commit) {
        var run = show(id);
        requireRevision(run, expectedRevision);
        if (run.status() != Status.WAITING_REVIEW) {
            throw new Conflict("Run is not waiting for review");
        }
        if (run.evidenceRequired() && (commit == null || !commit.matches("[a-f0-9]{40}(?:[a-f0-9]{24})?"))) {
            throw new Conflict("Review requires the verified commit");
        }
        return save(advance(new Run(id, run.process(), run.version(), run.revision(), run.request(),
                run.status(), run.executed(), run.requirementsApprovedRevision(), run.revision(), run.evidenceRequired(),
                run.requirementsDraftRequired())));
    }

    public Run decide(UUID id, int expectedRevision, DecisionKind decision, String operator, Instant at) {
        return decide(id, expectedRevision, decision, operator, at, null);
    }

    public Run decide(UUID id, int expectedRevision, DecisionKind decision, String operator, Instant at, String commit) {
        nonBlank(operator);
        java.util.Objects.requireNonNull(at);
        Run run = switch (decision) {
            case APPROVE_REQUIREMENTS -> approve(id, expectedRevision);
            case APPROVE_REVIEW -> review(id, expectedRevision, commit);
        };
        state.decisions().add(new Decision(id, expectedRevision, decision, operator, at,
                decision == DecisionKind.APPROVE_REVIEW ? commit : null));
        return run;
    }

    public List<Template> templateVersions(String process, int limit) {
        var versions = state.templates().values().stream()
                .filter(template -> template.process().equals(process))
                .sorted(java.util.Comparator.comparingInt(Template::version).reversed())
                .limit(limit).toList();
        if (versions.isEmpty()) {
            throw new NotFound("No published process: " + process);
        }
        return versions;
    }

    /** Must be invoked under the same write transaction as persistence. */
    public Template publishNext(String process, int baseVersion, List<Step> steps) {
        var latest = templateVersions(process, 1).getFirst();
        if (latest.version() != baseVersion) {
            throw new Conflict("Template changed; reload the latest version before publishing");
        }
        if (latest.steps().equals(steps)) {
            throw new Conflict("The proposed template has no changes");
        }
        if (latest.version() == Integer.MAX_VALUE) {
            throw new Conflict("No further version is available");
        }
        return publish(new Template(process, baseVersion + 1, steps));
    }

    public List<Template> latestTemplates(int limit) {
        var latest = new java.util.TreeMap<String, Template>();
        for (Template current : state.templates().values()) {
            latest.merge(current.process(), current, (left, right) -> left.version() >= right.version() ? left : right);
        }
        return latest.values().stream().limit(limit).toList();
    }

    public List<Run> runs(int limit) {
        return state.runs().values().stream()
                .sorted(java.util.Comparator.comparing(Run::process).thenComparing(Run::id))
                .limit(limit).toList();
    }

    public List<Run> waitingReviews() {
        return state.runs().values().stream().filter(run -> run.status() == Status.WAITING_REVIEW).toList();
    }

    public List<Decision> decisions(UUID id) {
        show(id);
        return state.decisions().stream().filter(entry -> entry.runId().equals(id)).toList();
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
                executed, run.requirementsApprovedRevision(), run.reviewApprovedRevision(), run.evidenceRequired(),
                run.requirementsDraftRequired());
    }

    private RequirementDraft currentDraft(Run run) {
        var draft = state.requirementsDrafts().get(requirementsKey(run.id(), run.revision()));
        if (draft != null && (!run.id().equals(draft.runId()) || run.revision() != draft.revision())) {
            throw new IllegalStateException("Stored requirements draft does not match the run revision");
        }
        return draft;
    }

    private static String requirementsKey(UUID id, int revision) {
        return id + ":" + revision;
    }

    private Run save(Run run) {
        state.runs().put(run.id(), run);
        return run;
    }

    private static void requireRevision(Run run, int expectedRevision) {
        if (run.revision() != expectedRevision) {
            throw new Conflict("Stale revision: expected " + expectedRevision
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
