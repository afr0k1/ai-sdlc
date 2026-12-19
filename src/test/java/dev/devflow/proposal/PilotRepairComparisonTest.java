package dev.devflow.proposal;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import dev.devflow.evidence.AcceptanceEvidence;
import dev.devflow.evidence.AcceptanceEvidence.Contract;
import dev.devflow.evidence.AcceptanceEvidence.CriterionEvidence;
import dev.devflow.evidence.AcceptanceEvidence.Report;
import dev.devflow.evidence.AcceptanceEvidence.Status;
import dev.devflow.evidence.AcceptanceEvidence.TestEvidence;
import dev.devflow.evidence.PilotEvidence.Scope;
import dev.devflow.proposal.FrontendPilotEdit.Role;
import org.junit.jupiter.api.Test;

import static dev.devflow.evidence.AcceptanceEvidence.Status.*;
import static dev.devflow.evidence.PilotEvidence.Scope.*;
import static dev.devflow.proposal.FrontendPilotEdit.Role.*;
import static org.junit.jupiter.api.Assertions.*;

class PilotRepairComparisonTest {
    private static final UUID RUN = UUID.fromString("fe26acb5-9417-436f-9f22-1f5231341470");
    private static final String BASE = "a".repeat(40);
    private static final String OLD = "b".repeat(40);
    private static final String NEW = "c".repeat(40);
    private static final Contract BEFORE = pilot(RUN, 2, BASE, OLD, "DESC", FULLSTACK, ALERT);
    private static final Contract AFTER = pilot(RUN, 3, BASE, NEW, "ASC", FULLSTACK, STATUS);
    private static final Report BAD = report(BEFORE, Map.of("AC-3", FAILED, "AC-7", FAILED, "AC-8", FAILED));
    private static final Report GOOD = report(AFTER, Map.of());

    @Test
    void provesSixPassingCriteriaImprovedToNineOnTheImmediatelyNextCandidate() {
        var proof = PilotRepairComparison.compare(BEFORE, BAD, AFTER, GOOD).orElseThrow();
        assertEquals(new PilotRepairComparison.Proof(RUN, 2, OLD, 3, NEW, FULLSTACK, 6, 9,
                List.of("AC-3", "AC-7", "AC-8")), proof);
        assertEquals(3, proof.fixedCount());
        assertThrows(UnsupportedOperationException.class, () -> proof.fixedCriterionIds().clear());
    }

    @Test
    void refusesDifferentRunSkippedRevisionScopeBaseOrReusedShaEvenWithGreenEvidence() {
        for (Contract after : List.of(
                pilot(UUID.randomUUID(), 3, BASE, NEW, "ASC", FULLSTACK, STATUS),
                pilot(RUN, 4, BASE, NEW, "ASC", FULLSTACK, STATUS),
                pilot(RUN, 2, BASE, NEW, "ASC", FULLSTACK, STATUS),
                pilot(RUN, 3, BASE, OLD, "ASC", FULLSTACK, STATUS),
                pilot(RUN, 3, BASE, NEW, "ASC", BACKEND, null),
                pilot(RUN, 3, "d".repeat(40), NEW, "ASC", FULLSTACK, STATUS),
                pilot(RUN, 3, BASE, NEW, "ASC", FULLSTACK, null),
                new Contract(RUN, 3, NEW, AFTER.criteria()))) {
            reject(BEFORE, BAD, after, report(after, Map.of()));
        }
    }

    @Test
    void refusesDifferentCorrectionEvenWithGreenEvidence() {
        for (Contract after : List.of(
                pilot(RUN, 3, BASE, NEW, "ASC", FULLSTACK, ALERT),
                pilot(RUN, 3, BASE, NEW, "DESC", FULLSTACK, STATUS))) {
            reject(BEFORE, BAD, after, report(after, Map.of()));
        }
        var sortOnly = report(BEFORE, Map.of("AC-3", FAILED));
        reject(BEFORE, sortOnly, AFTER, GOOD);
        var sortOnlyAfter = pilot(RUN, 3, BASE, NEW, "ASC", FULLSTACK, ALERT);
        assertEquals(List.of("AC-3"), PilotRepairComparison.compare(BEFORE, sortOnly, sortOnlyAfter,
                report(sortOnlyAfter, Map.of())).orElseThrow().fixedCriterionIds());
    }

    @Test
    void refusesUntrustedMissingWrongIdentityOrDegradedEvidenceInEitherRevision() {
        reject(BEFORE, null, AFTER, GOOD);
        reject(BEFORE, BAD, AFTER, null);
        reject(BEFORE, new Report(RUN, 2, OLD, false, "OPERATOR_SUPPLIED_REPORT", BAD.criteria()), AFTER, GOOD);
        reject(BEFORE, BAD, AFTER, new Report(RUN, 3, NEW, true, "OPERATOR_SUPPLIED_REPORT", GOOD.criteria()));
        reject(BEFORE, BAD, AFTER, new Report(RUN, 3, OLD, true, "CI_TOKEN", GOOD.criteria()));
        reject(BEFORE, new Report(RUN, 1, OLD, false, "CI_TOKEN", BAD.criteria()), AFTER, GOOD);
        reject(BEFORE, BAD, AFTER, new Report(RUN, 3, NEW, true, "CI_TOKEN", GOOD.criteria().subList(1, 9)));
        for (var status : List.of(FAILED, SKIPPED, AMBIGUOUS, MISSING)) {
            reject(BEFORE, BAD, AFTER, report(AFTER, Map.of("AC-7", status)));
        }
        reject(BEFORE, BAD, AFTER, report(AFTER, Map.of("AC-9", FAILED)));
        reject(BEFORE, report(BEFORE, Map.of("AC-3", FAILED, "AC-2", FAILED)), AFTER, GOOD);
        reject(BEFORE, report(BEFORE, Map.of()), AFTER, GOOD);
    }

    private static void reject(Contract before, Report oldReport, Contract after, Report newReport) {
        assertTrue(PilotRepairComparison.compare(before, oldReport, after, newReport).isEmpty());
    }

    private static Contract pilot(UUID run, int revision, String base, String sha, String direction,
                                  Scope scope, Role role) {
        return AcceptanceEvidence.pilot(run, revision, base, sha, direction, scope, role);
    }

    private static Report report(Contract contract, Map<String, Status> statuses) {
        var rows = contract.criteria().stream().map(criterion -> {
            var status = statuses.getOrDefault(criterion.id(), PASSED);
            return new CriterionEvidence(criterion.id(), status == PASSED, criterion.tests().stream()
                    .map(test -> new TestEvidence(test, status)).toList());
        }).toList();
        return new Report(contract.runId(), contract.revision(), contract.commit(),
                rows.stream().allMatch(CriterionEvidence::passed), "CI_TOKEN", rows);
    }
}
