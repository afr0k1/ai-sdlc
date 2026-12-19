package dev.devflow.evidence;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import static dev.devflow.evidence.AcceptanceEvidence.*;
import static org.junit.jupiter.api.Assertions.*;

class AcceptanceEvidenceTest {
    private static final String COMMIT = "a".repeat(40);
    private static final UUID RUN = UUID.fromString("1791576a-7862-4c12-92c7-b761dbf3ee77");

    @Test
    void fixesCriteriaForAPilotCandidateAndRejectsBaseAsCandidate() {
        String base = "b".repeat(40);
        var contract = orderFilterPilot(RUN, 2, base, COMMIT, "ASC");
        assertEquals(COMMIT, contract.commit());
        assertEquals(base, contract.pilotCandidate().baseCommit());
        assertEquals("ASC", contract.pilotCandidate().direction());
        assertEquals(List.of("AC-1", "AC-2", "AC-3"),
                contract.criteria().stream().map(Criterion::id).toList());
        assertTrue(contract.criteria().getLast().tests().contains("OrderFilterSortingTest#sortsFilteredOrdersById()"));
        assertThrows(IllegalArgumentException.class, () -> orderFilterPilot(RUN, 2, base, base, "ASC"));
        assertThrows(IllegalArgumentException.class, () -> new Contract(RUN, 2, COMMIT,
                List.of(new Criterion("AC-1", List.of("AnyTest#test"))), contract.pilotCandidate()));
    }

    @Test
    void passesOnlyTheCriteriaWhoseRequiredTestsPassed() {
        var contract = new Contract(RUN, 2, COMMIT, List.of(
                new Criterion("AC-1", List.of("Queue#passed")),
                new Criterion("AC-2", List.of("Queue#failed", "Queue#skipped", "Queue#absent", "Queue#duplicate"))));
        var result = evaluate(contract, COMMIT.toUpperCase(java.util.Locale.ROOT), """
                <testsuite>
                  <testcase classname="Queue" name="passed"/>
                  <testcase classname="Queue" name="failed"><failure/></testcase>
                  <testcase classname="Queue" name="skipped"><skipped/></testcase>
                  <testcase classname="Queue" name="duplicate"/>
                  <testcase classname="Queue" name="duplicate"/>
                </testsuite>
                """);
        assertEquals(RUN, result.runId());
        assertEquals(2, result.revision());
        assertEquals(COMMIT, result.commit());
        assertEquals("OPERATOR_SUPPLIED_REPORT", result.origin());
        assertFalse(result.passed());
        assertTrue(result.criteria().getFirst().passed());
        assertEquals(List.of(Status.FAILED, Status.SKIPPED, Status.MISSING, Status.AMBIGUOUS),
                result.criteria().getLast().tests().stream().map(TestEvidence::status).toList());
    }

    @Test
    void rejectsStaleCommitAndDuplicateCriteria() {
        var criterion = new Criterion("AC-1", List.of("Queue#passed"));
        var contract = new Contract(RUN, 2, COMMIT, List.of(criterion));
        assertThrows(IllegalArgumentException.class, () -> evaluate(contract, "b".repeat(40), "<testsuite/>"));
        assertThrows(IllegalArgumentException.class, () -> new Contract(RUN, 2, COMMIT, List.of(criterion, criterion)));
        assertThrows(IllegalArgumentException.class, () -> new Contract(RUN, 2, "ab12", List.of(criterion)));
    }
}
