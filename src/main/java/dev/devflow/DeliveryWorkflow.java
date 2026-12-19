package dev.devflow;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** In-process reference workflow. No side effects except through the injected roles. */
public final class DeliveryWorkflow {
    public enum Scope { BACKEND, FRONTEND, FULLSTACK }
    public enum Status { NEEDS_INPUT, WAITING_APPROVAL, BLOCKED, READY_FOR_REVIEW }

    public record Criterion(String id, String text, List<String> sourceIds) {
        public Criterion {
            if (!required(id).matches("AC-[1-9][0-9]*")) {
                throw new IllegalArgumentException("Invalid acceptance criterion ID");
            }
            text = required(text);
            sourceIds = List.copyOf(sourceIds);
            if (sourceIds.isEmpty()) {
                throw new IllegalArgumentException("Expected at least one source for " + id);
            }
            sourceIds.forEach(DeliveryWorkflow::required);
        }
    }

    public record Spec(String goal, List<Criterion> criteria, List<String> questions) {
        public Spec {
            goal = required(goal);
            criteria = List.copyOf(criteria);
            questions = List.copyOf(questions);
            if (criteria.stream().map(Criterion::id).distinct().count() != criteria.size()) {
                throw new IllegalArgumentException("Duplicate acceptance criterion ID");
            }
            questions.forEach(DeliveryWorkflow::required);
            if (criteria.isEmpty() && questions.isEmpty()) {
                throw new IllegalArgumentException("Expected acceptance criteria or clarification questions");
            }
        }
    }

    public record Plan(Scope scope, String contract) {
        public Plan {
            Objects.requireNonNull(scope);
            contract = required(contract);
        }
    }

    public record Patch(String reference) {
        public Patch { reference = required(reference); }
    }

    public record Report(boolean passed, String details) {
        public Report { details = required(details); }
    }

    @FunctionalInterface public interface Analyst { Spec collect(String task); }
    @FunctionalInterface public interface Architect { Plan design(Spec spec); }
    @FunctionalInterface public interface Developer {
        Patch implement(Spec spec, Plan plan, Patch previous, String feedback);
    }
    @FunctionalInterface public interface Check {
        Report inspect(Spec spec, Plan plan, Map<Scope, Patch> patches);
    }

    private static final int MAX_FIXES = 2;
    private final Analyst analyst;
    private final Architect architect;
    private final Developer backend;
    private final Developer frontend;
    private final Check tests;
    private final Check review;

    public DeliveryWorkflow(Analyst analyst, Architect architect, Developer backend,
                            Developer frontend, Check tests, Check review) {
        this.analyst = analyst;
        this.architect = architect;
        this.backend = backend;
        this.frontend = frontend;
        this.tests = tests;
        this.review = review;
    }

    public Status run(String task, Predicate<Spec> approved, Consumer<String> log) {
        var spec = analyst.collect(required(task));
        logSpec(spec, log);
        if (!spec.questions().isEmpty()) return Status.NEEDS_INPUT;
        if (!approved.test(spec)) return Status.WAITING_APPROVAL;

        var plan = architect.design(spec);
        log.accept("План → " + plan.scope() + " · " + plan.contract());
        var patches = new java.util.EnumMap<Scope, Patch>(Scope.class);
        String feedback = "";
        for (int attempt = 1; attempt <= MAX_FIXES + 1; attempt++) {
            log.accept("Попытка " + attempt);
            if (plan.scope() != Scope.FRONTEND) {
                patches.put(Scope.BACKEND, backend.implement(spec, plan, patches.get(Scope.BACKEND), feedback));
            }
            if (plan.scope() != Scope.BACKEND) {
                patches.put(Scope.FRONTEND, frontend.implement(spec, plan, patches.get(Scope.FRONTEND), feedback));
            }
            var snapshot = Map.copyOf(patches);
            patches.forEach((role, patch) -> log.accept(role + " → " + patch.reference()));
            var result = tests.inspect(spec, plan, snapshot);
            log.accept("QA → " + result.details());
            if (result.passed()) {
                result = review.inspect(spec, plan, snapshot);
                log.accept("Ревью → " + result.details());
                if (result.passed()) return Status.READY_FOR_REVIEW;
            }
            feedback = result.details();
        }
        return Status.BLOCKED;
    }

    static void logSpec(Spec spec, Consumer<String> log) {
        log.accept("Цель → " + spec.goal());
        spec.criteria().forEach(c -> log.accept("Критерий " + c.id() + " → " + c.text()
                + " [" + String.join(", ", c.sourceIds()) + "]"));
        spec.questions().forEach(q -> log.accept("Уточнить → " + q));
    }

    private static String required(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing required text");
        return value;
    }
}
