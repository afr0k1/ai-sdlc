package dev.devflow.evidence;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import dev.devflow.evidence.AcceptanceEvidence.Contract;
import dev.devflow.evidence.AcceptanceEvidence.Criterion;
import dev.devflow.evidence.AcceptanceEvidence.CriterionEvidence;
import dev.devflow.evidence.AcceptanceEvidence.Report;
import dev.devflow.evidence.AcceptanceEvidence.Status;
import dev.devflow.evidence.AcceptanceEvidence.TestEvidence;
import dev.devflow.proposal.FrontendPilotEdit.Role;

/** Fixed acceptance suites for the typed pilot. It does not authenticate artifact provenance. */
public final class PilotEvidence {
    public enum Scope { BACKEND, FRONTEND, FULLSTACK }

    public record LaneInput(String commit, String junitXml) {}

    private static final List<Criterion> BACKEND = List.of(
            criterion("AC-1", "OrderFilterTest#filtersByOwnerAndStatus()"),
            criterion("AC-2", "OrderFilterTest#clearingStatusStillLimitsToOwner()"),
            criterion("AC-3", "OrderFilterSortingTest#sortsFilteredOrdersById()"));
    private static final List<Criterion> FRONTEND = List.of(
            criterion("AC-4", "OrderView#filters orders by status and keeps the response order and input intact"),
            criterion("AC-5", "OrderView#shows distinct empty states for no orders and no filter matches"),
            criterion("AC-6", "OrderView#renders markup-shaped order IDs as plain text and replaces stale rows"));
    private static final List<Criterion> FRONTEND_ACCESSIBILITY = List.of(
            criterion("AC-7", "OrderViewAccessibility#announces no orders as a polite status without changing the message"),
            criterion("AC-8", "OrderViewAccessibility#announces no matches as a polite status without changing the message"),
            criterion("AC-9", "OrderViewAccessibility#restores a semantic list after an empty state"));
    private static final List<Criterion> FRONTEND_WITH_ACCESSIBILITY = Stream.concat(
            FRONTEND.stream(), FRONTEND_ACCESSIBILITY.stream()).toList();
    private static final List<Criterion> FULLSTACK = Stream.concat(BACKEND.stream(), FRONTEND.stream()).toList();
    private static final List<Criterion> FULLSTACK_WITH_ACCESSIBILITY = Stream.concat(
            BACKEND.stream(), FRONTEND_WITH_ACCESSIBILITY.stream()).toList();

    private PilotEvidence() {}

    public static Optional<Scope> scopeForProcess(String process) {
        if (inNamespace(process, "pilot-order-filter")) return Optional.of(Scope.BACKEND);
        if (inNamespace(process, "pilot-order-view")) return Optional.of(Scope.FRONTEND);
        if (inNamespace(process, "pilot-order-stack")) return Optional.of(Scope.FULLSTACK);
        return Optional.empty();
    }

    public static List<Criterion> criteria(Scope scope) {
        return criteria(scope, null);
    }

    public static List<Criterion> criteria(Scope scope, Role frontendRole) {
        if (scope == Scope.BACKEND && frontendRole != null) {
            throw new IllegalArgumentException("A backend-only contract cannot require a frontend role");
        }
        return switch (scope) {
            case BACKEND -> BACKEND;
            case FRONTEND -> frontendRole == null ? FRONTEND : FRONTEND_WITH_ACCESSIBILITY;
            case FULLSTACK -> frontendRole == null ? FULLSTACK : FULLSTACK_WITH_ACCESSIBILITY;
        };
    }

    public static Report evaluate(Contract contract, Scope scope, LaneInput backend, LaneInput frontend) {
        var candidate = contract.pilotCandidate();
        Role frontendRole = candidate == null ? null : candidate.frontendRole();
        if ((candidate != null && candidate.scope() != scope) || !contract.criteria().equals(criteria(scope, frontendRole))) {
            throw new IllegalArgumentException("The acceptance criteria do not match the fixed pilot scope");
        }
        boolean needsBackend = scope != Scope.FRONTEND;
        boolean needsFrontend = scope != Scope.BACKEND;
        if (needsBackend != (backend != null) || needsFrontend != (frontend != null)) {
            throw new IllegalArgumentException("Supply exactly the evidence lanes required by the pilot scope");
        }
        if (needsBackend) requireCommit(contract.commit(), backend.commit());
        if (needsFrontend) requireCommit(contract.commit(), frontend.commit());

        var results = new ArrayList<CriterionEvidence>();
        if (needsBackend) {
            appendLane(results, BACKEND, FRONTEND_WITH_ACCESSIBILITY, backend.junitXml(), "Backend");
        }
        if (needsFrontend) {
            appendLane(results, criteria(Scope.FRONTEND, frontendRole), BACKEND, frontend.junitXml(), "Frontend");
        }
        return new Report(contract.runId(), contract.revision(), contract.commit(),
                results.stream().allMatch(CriterionEvidence::passed), "OPERATOR_SUPPLIED_REPORT", List.copyOf(results));
    }

    private static void appendLane(List<CriterionEvidence> results, List<Criterion> expected,
                                   List<Criterion> otherLane, String junitXml, String lane) {
        Map<String, JUnitReportReader.TestStatus> actual = JUnitReportReader.read(junitXml);
        if (otherLane.stream().flatMap(criterion -> criterion.tests().stream()).anyMatch(actual::containsKey)) {
            throw new IllegalArgumentException(lane + " JUnit report contains cases from the other pilot lane");
        }
        for (Criterion criterion : expected) {
            List<TestEvidence> cases = criterion.tests().stream().map(test -> {
                var status = actual.get(test);
                return new TestEvidence(test, status == null ? Status.MISSING : Status.valueOf(status.name()));
            }).toList();
            results.add(new CriterionEvidence(criterion.id(), cases.stream().allMatch(c -> c.status() == Status.PASSED),
                    cases));
        }
    }

    private static Criterion criterion(String id, String test) {
        return new Criterion(id, List.of(test));
    }

    private static void requireCommit(String expected, String supplied) {
        if (supplied == null || !supplied.matches("(?i)[a-f0-9]{40}(?:[a-f0-9]{24})?")
                || !expected.equals(supplied.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("Each evidence lane must match the acceptance contract commit");
        }
    }

    private static boolean inNamespace(String process, String namespace) {
        return namespace.equals(process) || (process != null && process.startsWith(namespace + "-"));
    }
}
