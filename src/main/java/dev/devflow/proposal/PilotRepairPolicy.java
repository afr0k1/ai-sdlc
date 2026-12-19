package dev.devflow.proposal;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import dev.devflow.evidence.AcceptanceEvidence.Contract;
import dev.devflow.evidence.AcceptanceEvidence.CriterionEvidence;
import dev.devflow.evidence.AcceptanceEvidence.Report;
import dev.devflow.evidence.AcceptanceEvidence.Status;
import dev.devflow.evidence.PilotEvidence;
import dev.devflow.evidence.PilotEvidence.Scope;
import dev.devflow.proposal.FrontendPilotEdit.Role;
import dev.devflow.proposal.PilotEdit.Direction;

/**
 * Suggests one bounded follow-up revision from persisted, trusted pilot evidence.
 * The caller must supply the stored contract and CI report, and enforce human review and attempt limits.
 * This class does not authenticate evidence or modify a run, proposal, or pull request.
 */
public final class PilotRepairPolicy {
    private static final String SORT_CASE = "AC-3";
    private static final String EMPTY_ORDERS_CASE = "AC-7";
    private static final String EMPTY_FILTER_CASE = "AC-8";

    public enum Reason {
        NO_TYPED_CANDIDATE,
        EVIDENCE_MISSING,
        EVIDENCE_NOT_TRUSTED,
        EVIDENCE_IDENTITY_MISMATCH,
        EVIDENCE_INCOMPLETE_OR_INCONSISTENT,
        NO_FAILED_CRITERIA,
        UNSUPPORTED_FAILURE_PATTERN,
        REVIEWED_CORRECTION_AVAILABLE
    }

    /** Effective choices for a follow-up proposal, including any unchanged passing lane. */
    public record Suggestion(Direction direction, Role frontendRole, List<String> criterionIds) {
        public Suggestion {
            criterionIds = List.copyOf(criterionIds);
        }
    }

    public record Assessment(UUID runId, int revision, String candidateCommit, Scope scope,
                             Direction originalDirection, Role originalFrontendRole,
                             Optional<Suggestion> suggestion, Reason reason) {
        public Assessment {
            Objects.requireNonNull(suggestion);
            Objects.requireNonNull(reason);
        }
    }

    private PilotRepairPolicy() {}

    public static Assessment assess(Contract contract, Report report) {
        Objects.requireNonNull(contract);
        var candidate = contract.pilotCandidate();
        Scope scope = candidate == null ? null : candidate.scope();
        Direction direction = candidate == null || candidate.direction() == null
                ? null : Direction.valueOf(candidate.direction());
        Role role = candidate == null ? null : candidate.frontendRole();
        if (scope == null || (scope != Scope.BACKEND && role == null)
                || !contract.criteria().equals(PilotEvidence.criteria(scope, role))) {
            return assessment(contract, scope, direction, role, null, Reason.NO_TYPED_CANDIDATE);
        }
        if (report == null) {
            return assessment(contract, scope, direction, role, null, Reason.EVIDENCE_MISSING);
        }
        if (!"CI_TOKEN".equals(report.origin())) {
            return assessment(contract, scope, direction, role, null, Reason.EVIDENCE_NOT_TRUSTED);
        }
        if (!contract.runId().equals(report.runId()) || contract.revision() != report.revision()
                || !contract.commit().equals(report.commit())) {
            return assessment(contract, scope, direction, role, null, Reason.EVIDENCE_IDENTITY_MISMATCH);
        }

        Optional<List<String>> assessed = failedCriteria(contract, report);
        if (assessed.isEmpty()) {
            return assessment(contract, scope, direction, role, null, Reason.EVIDENCE_INCOMPLETE_OR_INCONSISTENT);
        }
        List<String> failed = assessed.get();
        if (failed.isEmpty()) {
            return assessment(contract, scope, direction, role, null, Reason.NO_FAILED_CRITERIA);
        }

        boolean fixSort = direction == Direction.DESC && failed.contains(SORT_CASE);
        boolean fixRole = role == Role.ALERT && failed.contains(EMPTY_ORDERS_CASE) && failed.contains(EMPTY_FILTER_CASE);
        // All observed failures must be explained by the known affected cases, and both
        // accessibility assertions must fail together for the assertive-role correction.
        if (failed.size() != (fixSort ? 1 : 0) + (fixRole ? 2 : 0)) {
            return assessment(contract, scope, direction, role, null, Reason.UNSUPPORTED_FAILURE_PATTERN);
        }
        var correction = new Suggestion(fixSort ? Direction.ASC : direction, fixRole ? Role.STATUS : role, failed);
        return assessment(contract, scope, direction, role, correction, Reason.REVIEWED_CORRECTION_AVAILABLE);
    }

    private static Optional<List<String>> failedCriteria(Contract contract, Report report) {
        if (report.criteria() == null || report.criteria().size() != contract.criteria().size()) {
            return Optional.empty();
        }
        var byId = new HashMap<String, CriterionEvidence>();
        for (CriterionEvidence actual : report.criteria()) {
            if (actual == null || actual.id() == null || byId.putIfAbsent(actual.id(), actual) != null) {
                return Optional.empty();
            }
        }

        var failed = new ArrayList<String>();
        for (var expected : contract.criteria()) {
            CriterionEvidence actual = byId.get(expected.id());
            if (actual == null || actual.tests() == null || actual.tests().size() != expected.tests().size()) {
                return Optional.empty();
            }
            boolean allPassed = true;
            for (int i = 0; i < expected.tests().size(); i++) {
                var test = actual.tests().get(i);
                if (test == null || !expected.tests().get(i).equals(test.test())
                        || (test.status() != Status.PASSED && test.status() != Status.FAILED)) {
                    return Optional.empty();
                }
                allPassed &= test.status() == Status.PASSED;
            }
            if (actual.passed() != allPassed) {
                return Optional.empty();
            }
            if (!allPassed) {
                failed.add(expected.id());
            }
        }
        return report.passed() == failed.isEmpty() ? Optional.of(List.copyOf(failed)) : Optional.empty();
    }

    private static Assessment assessment(Contract contract, Scope scope, Direction direction, Role role,
                                         Suggestion suggestion, Reason reason) {
        return new Assessment(contract.runId(), contract.revision(), contract.commit(), scope, direction, role,
                Optional.ofNullable(suggestion), reason);
    }
}
