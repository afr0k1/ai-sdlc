package dev.devflow.proposal;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import dev.devflow.evidence.AcceptanceEvidence;
import dev.devflow.evidence.AcceptanceEvidence.Contract;
import dev.devflow.evidence.AcceptanceEvidence.CriterionEvidence;
import dev.devflow.evidence.AcceptanceEvidence.Report;
import dev.devflow.evidence.AcceptanceEvidence.Status;
import dev.devflow.evidence.AcceptanceEvidence.TestEvidence;
import dev.devflow.evidence.PilotEvidence.Scope;
import dev.devflow.proposal.FrontendPilotEdit.Role;
import dev.devflow.proposal.PilotEdit.Direction;
import dev.devflow.proposal.PilotRepairPolicy.Reason;

import static dev.devflow.evidence.AcceptanceEvidence.Status.*;
import static dev.devflow.evidence.PilotEvidence.Scope.*;
import static dev.devflow.proposal.FrontendPilotEdit.Role.*;
import static dev.devflow.proposal.PilotEdit.Direction.*;
import static dev.devflow.proposal.PilotRepairPolicy.Reason.*;
import static org.junit.jupiter.api.Assertions.*;

class PilotRepairPolicyTest {
    private static final UUID RUN = UUID.fromString("1791576a-7862-4c12-92c7-b761dbf3ee77");
    private static final int REVISION = 2;
    private static final String BASE = "a".repeat(40);
    private static final String CANDIDATE = "b".repeat(40);

    @Test
    void suggestsAscendingOnlyWhenTheTrustedDescendingOrderCaseFailsAlone() {
        var contract = contract(BACKEND, DESC, null);
        var assessment = PilotRepairPolicy.assess(contract, trusted(contract, Map.of("AC-3", FAILED)));
        var suggestion = assessment.suggestion().orElseThrow();
        assertEquals(REVIEWED_CORRECTION_AVAILABLE, assessment.reason());
        assertEquals(RUN, assessment.runId());
        assertEquals(REVISION, assessment.revision());
        assertEquals(CANDIDATE, assessment.candidateCommit());
        assertEquals(BACKEND, assessment.scope());
        assertEquals(DESC, assessment.originalDirection());
        assertNull(assessment.originalFrontendRole());
        assertEquals(ASC, suggestion.direction());
        assertNull(suggestion.frontendRole());
        assertEquals(List.of("AC-3"), suggestion.criterionIds());
        assertThrows(UnsupportedOperationException.class, () -> suggestion.criterionIds().add("AC-1"));

        var ascendingContract = contract(BACKEND, ASC, null);
        noSuggestion(ascendingContract, trusted(ascendingContract, Map.of("AC-3", FAILED)), UNSUPPORTED_FAILURE_PATTERN);
    }

    @Test
    void suggestsPoliteStatusOnlyWhenBothExpectedAssertiveRoleCasesFail() {
        var contract = contract(FRONTEND, null, ALERT);
        var assessment = PilotRepairPolicy.assess(contract, trusted(contract, Map.of("AC-7", FAILED, "AC-8", FAILED)));
        var suggestion = assessment.suggestion().orElseThrow();
        assertEquals(ALERT, assessment.originalFrontendRole());
        assertNull(assessment.originalDirection());
        assertEquals(STATUS, suggestion.frontendRole());
        assertNull(suggestion.direction());
        assertEquals(List.of("AC-7", "AC-8"), suggestion.criterionIds());
        noSuggestion(contract, trusted(contract, Map.of("AC-7", FAILED)), UNSUPPORTED_FAILURE_PATTERN);
        noSuggestion(contract, trusted(contract, Map.of("AC-8", FAILED)), UNSUPPORTED_FAILURE_PATTERN);

        var politeContract = contract(FRONTEND, null, STATUS);
        noSuggestion(politeContract, trusted(politeContract, Map.of("AC-7", FAILED, "AC-8", FAILED)),
                UNSUPPORTED_FAILURE_PATTERN);
    }

    @Test
    void keepsPassingLanesAndCanCombineTwoCleanCorrectionsInOneSuggestion() {
        var contract = contract(FULLSTACK, DESC, ALERT);

        var sortOnly = PilotRepairPolicy.assess(contract, trusted(contract, Map.of("AC-3", FAILED)))
                .suggestion().orElseThrow();
        assertEquals(ASC, sortOnly.direction());
        assertEquals(ALERT, sortOnly.frontendRole());
        assertEquals(List.of("AC-3"), sortOnly.criterionIds());

        var roleOnly = PilotRepairPolicy.assess(contract, trusted(contract, Map.of("AC-7", FAILED, "AC-8", FAILED)))
                .suggestion().orElseThrow();
        assertEquals(DESC, roleOnly.direction());
        assertEquals(STATUS, roleOnly.frontendRole());
        assertEquals(List.of("AC-7", "AC-8"), roleOnly.criterionIds());

        var combined = PilotRepairPolicy.assess(contract,
                trusted(contract, Map.of("AC-3", FAILED, "AC-7", FAILED, "AC-8", FAILED))).suggestion().orElseThrow();
        assertEquals(ASC, combined.direction());
        assertEquals(STATUS, combined.frontendRole());
        assertEquals(List.of("AC-3", "AC-7", "AC-8"), combined.criterionIds());
    }

    @Test
    void doesNotSuggestWhenAnyUnrelatedRegressionFailedOrAlreadyAllPass() {
        var contract = contract(FULLSTACK, DESC, ALERT);
        noSuggestion(contract, trusted(contract, Map.of()), NO_FAILED_CRITERIA);
        for (String unrelated : List.of("AC-1", "AC-2", "AC-4", "AC-5", "AC-6", "AC-9")) {
            noSuggestion(contract, trusted(contract, Map.of("AC-3", FAILED, "AC-7", FAILED, "AC-8", FAILED,
                    unrelated, FAILED)), UNSUPPORTED_FAILURE_PATTERN);
        }
    }

    @ParameterizedTest
    @EnumSource(value = Status.class, names = {"MISSING", "SKIPPED", "AMBIGUOUS"})
    void refusesIncompleteOrAmbiguousCasesInAffectedOrPassingLanes(Status dubious) {
        var contract = contract(FULLSTACK, DESC, ALERT);
        noSuggestion(contract, trusted(contract, Map.of("AC-3", FAILED, "AC-7", dubious)),
                EVIDENCE_INCOMPLETE_OR_INCONSISTENT);
        noSuggestion(contract, trusted(contract, Map.of("AC-3", FAILED, "AC-5", dubious)),
                EVIDENCE_INCOMPLETE_OR_INCONSISTENT);
        noSuggestion(contract, trusted(contract, Map.of("AC-3", dubious)), EVIDENCE_INCOMPLETE_OR_INCONSISTENT);
    }

    @Test
    void rejectsManualReportsAndWrongRunRevisionOrCommit() {
        var contract = contract(BACKEND, DESC, null);
        var trusted = trusted(contract, Map.of("AC-3", FAILED));
        noSuggestion(contract, null, EVIDENCE_MISSING);
        noSuggestion(contract, new Report(RUN, REVISION, CANDIDATE, false, "OPERATOR_SUPPLIED_REPORT",
                trusted.criteria()), EVIDENCE_NOT_TRUSTED);
        noSuggestion(contract, new Report(RUN, REVISION, CANDIDATE, false, "CI_TOKEN\nAC-3 failed",
                trusted.criteria()), EVIDENCE_NOT_TRUSTED);
        noSuggestion(contract, new Report(UUID.randomUUID(), REVISION, CANDIDATE, false, "CI_TOKEN",
                trusted.criteria()), EVIDENCE_IDENTITY_MISMATCH);
        noSuggestion(contract, new Report(RUN, REVISION + 1, CANDIDATE, false, "CI_TOKEN",
                trusted.criteria()), EVIDENCE_IDENTITY_MISMATCH);
        noSuggestion(contract, new Report(RUN, REVISION, BASE, false, "CI_TOKEN", trusted.criteria()),
                EVIDENCE_IDENTITY_MISMATCH);
    }

    @Test
    void rejectsFabricatedIdentityDuplicatesAndInconsistentPassFlags() {
        var contract = contract(BACKEND, DESC, null);
        var trusted = trusted(contract, Map.of("AC-3", FAILED));

        var duplicate = new ArrayList<>(trusted.criteria());
        duplicate.set(1, duplicate.getFirst());
        noSuggestion(contract, withCriteria(trusted, duplicate), EVIDENCE_INCOMPLETE_OR_INCONSISTENT);
        noSuggestion(contract, withCriteria(trusted, trusted.criteria().subList(1, 3)),
                EVIDENCE_INCOMPLETE_OR_INCONSISTENT);

        var wrongCase = new ArrayList<>(trusted.criteria());
        wrongCase.set(2, new CriterionEvidence("AC-3", false, List.of(new TestEvidence("OrderFilterTest#wrongCase()", FAILED))));
        noSuggestion(contract, withCriteria(trusted, wrongCase), EVIDENCE_INCOMPLETE_OR_INCONSISTENT);

        var wrongCriterionFlag = new ArrayList<>(trusted.criteria());
        wrongCriterionFlag.set(2, new CriterionEvidence("AC-3", true, trusted.criteria().getLast().tests()));
        noSuggestion(contract, withCriteria(trusted, wrongCriterionFlag), EVIDENCE_INCOMPLETE_OR_INCONSISTENT);
        noSuggestion(contract, new Report(RUN, REVISION, CANDIDATE, true, "CI_TOKEN", trusted.criteria()),
                EVIDENCE_INCOMPLETE_OR_INCONSISTENT);
    }

    @Test
    void doesNotCreateTypedCorrectionsForLegacyUnboundOrPartialContracts() {
        var plain = new Contract(RUN, REVISION, CANDIDATE, contract(BACKEND, DESC, null).criteria());
        noSuggestion(plain, trusted(plain, Map.of("AC-3", FAILED)), NO_TYPED_CANDIDATE);
        var legacy = contract(FULLSTACK, DESC, null);
        noSuggestion(legacy, trusted(legacy, Map.of("AC-3", FAILED)), NO_TYPED_CANDIDATE);
    }

    private static void noSuggestion(Contract contract, Report report, Reason reason) {
        var assessment = PilotRepairPolicy.assess(contract, report);
        assertEquals(reason, assessment.reason());
        assertTrue(assessment.suggestion().isEmpty());
    }

    private static Contract contract(Scope scope, Direction direction, Role role) {
        return AcceptanceEvidence.pilot(RUN, REVISION, BASE, CANDIDATE,
                direction == null ? null : direction.name(), scope, role);
    }

    private static Report trusted(Contract contract, Map<String, Status> statuses) {
        var criteria = contract.criteria().stream().map(criterion -> {
            var status = statuses.getOrDefault(criterion.id(), PASSED);
            return new CriterionEvidence(criterion.id(), status == PASSED, criterion.tests().stream()
                    .map(test -> new TestEvidence(test, status)).toList());
        }).toList();
        return new Report(contract.runId(), contract.revision(), contract.commit(),
                criteria.stream().allMatch(CriterionEvidence::passed), "CI_TOKEN", criteria);
    }

    private static Report withCriteria(Report report, List<CriterionEvidence> criteria) {
        return new Report(report.runId(), report.revision(), report.commit(), report.passed(), report.origin(), criteria);
    }
}
