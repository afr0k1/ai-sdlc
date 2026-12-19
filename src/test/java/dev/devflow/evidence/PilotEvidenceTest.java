package dev.devflow.evidence;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static dev.devflow.evidence.AcceptanceEvidence.Status.*;
import static dev.devflow.evidence.PilotEvidence.Scope.*;
import static org.junit.jupiter.api.Assertions.*;

class PilotEvidenceTest {
    private static final UUID RUN = UUID.fromString("12345678-4321-1234-4321-123456789abc");
    private static final String COMMIT = "a".repeat(40);
    private static final String BACKEND_XML = """
            <testsuite>
                <testcase classname="OrderFilterTest" name="filtersByOwnerAndStatus()"/>
                <testcase classname="OrderFilterTest" name="clearingStatusStillLimitsToOwner()"/>
                <testcase classname="OrderFilterSortingTest" name="sortsFilteredOrdersById()"/>
            </testsuite>
            """;
    private static final String FRONTEND_XML = """
            <testsuites><testsuite name="OrderView">
                <testcase classname="OrderView" name="filters orders by status and keeps the response order and input intact"/>
                <testcase classname="OrderView" name="shows distinct empty states for no orders and no filter matches"/>
                <testcase classname="OrderView" name="renders markup-shaped order IDs as plain text and replaces stale rows"/>
            </testsuite></testsuites>
            """;
    private static final PilotEvidence.LaneInput BACKEND_INPUT = input(BACKEND_XML);
    private static final PilotEvidence.LaneInput FRONTEND_INPUT = input(FRONTEND_XML);

    @Test
    void recognizesOnlyTheReservedProcessNamespaces() {
        assertEquals(BACKEND, PilotEvidence.scopeForProcess("pilot-order-filter").orElseThrow());
        assertEquals(FRONTEND, PilotEvidence.scopeForProcess("pilot-order-view-demo").orElseThrow());
        assertEquals(FULLSTACK, PilotEvidence.scopeForProcess("pilot-order-stack-demo").orElseThrow());
        assertTrue(PilotEvidence.scopeForProcess("pilot-order-filtered").isEmpty());
        assertTrue(PilotEvidence.scopeForProcess("hotfix").isEmpty());
    }

    @Test
    void readsLegacyBackendContractJsonWithoutAScopeField() {
        String legacy = """
                {
                  "runId": "%s",
                  "revision": 2,
                  "commit": "%s",
                  "criteria": [
                    {"id":"AC-1","tests":["OrderFilterTest#filtersByOwnerAndStatus()"]},
                    {"id":"AC-2","tests":["OrderFilterTest#clearingStatusStillLimitsToOwner()"]},
                    {"id":"AC-3","tests":["OrderFilterSortingTest#sortsFilteredOrdersById()"]}
                  ],
                  "pilotCandidate": {"baseCommit":"%s","direction":"ASC"}
                }
                """.formatted(RUN, COMMIT, "b".repeat(40));
        var mapper = JsonMapper.builder().build();
        var contract = mapper.readValue(legacy, AcceptanceEvidence.Contract.class);
        assertEquals(BACKEND, contract.pilotCandidate().scope());
        assertEquals("ASC", contract.pilotCandidate().direction());
        assertEquals(PilotEvidence.criteria(BACKEND), contract.criteria());
        assertTrue(PilotEvidence.evaluate(contract, BACKEND, BACKEND_INPUT, null).passed());
        assertEquals(contract, mapper.readValue(mapper.writeValueAsString(contract), AcceptanceEvidence.Contract.class));
    }

    @Test
    void assessesEachScopeAgainstItsFixedExpectedCases() {
        var backend = PilotEvidence.evaluate(contract(BACKEND), BACKEND, BACKEND_INPUT, null);
        var frontend = PilotEvidence.evaluate(contract(FRONTEND), FRONTEND, null, FRONTEND_INPUT);
        var stack = PilotEvidence.evaluate(contract(FULLSTACK), FULLSTACK, BACKEND_INPUT, FRONTEND_INPUT);
        assertTrue(backend.passed());
        assertTrue(frontend.passed());
        assertTrue(stack.passed());
        assertEquals(RUN, stack.runId());
        assertEquals(2, stack.revision());
        assertEquals(COMMIT, stack.commit());
        assertEquals("OPERATOR_SUPPLIED_REPORT", stack.origin());
        assertEquals(List.of("AC-1", "AC-2", "AC-3", "AC-4", "AC-5", "AC-6"),
                stack.criteria().stream().map(AcceptanceEvidence.CriterionEvidence::id).toList());
    }

    @Test
    void doesNotAcceptMissingOrSwappedLanesOrDifferentCommits() {
        var stack = contract(FULLSTACK);
        assertThrows(IllegalArgumentException.class,
                () -> PilotEvidence.evaluate(stack, FULLSTACK, BACKEND_INPUT, null));
        assertThrows(IllegalArgumentException.class,
                () -> PilotEvidence.evaluate(stack, FULLSTACK, FRONTEND_INPUT, BACKEND_INPUT));
        assertThrows(IllegalArgumentException.class,
                () -> PilotEvidence.evaluate(stack, FULLSTACK, BACKEND_INPUT,
                        new PilotEvidence.LaneInput("b".repeat(40), FRONTEND_XML)));
        assertThrows(IllegalArgumentException.class,
                () -> PilotEvidence.evaluate(contract(BACKEND), BACKEND, BACKEND_INPUT, FRONTEND_INPUT));
        assertThrows(IllegalArgumentException.class,
                () -> PilotEvidence.evaluate(contract(FRONTEND), FULLSTACK, BACKEND_INPUT, FRONTEND_INPUT));
    }

    @Test
    void doesNotAcceptCombinedReportsInPlaceOfAnIndependentLane() {
        var mixed = input("<testsuites>" + BACKEND_XML + FRONTEND_XML
                .replace("<testsuites>", "").replace("</testsuites>", "") + "</testsuites>");
        assertThrows(IllegalArgumentException.class,
                () -> PilotEvidence.evaluate(contract(FULLSTACK), FULLSTACK, mixed, FRONTEND_INPUT));
    }

    @Test
    void preservesFailuresDuplicatesAndMissingCasesWithoutFallingBackToTheOtherLane() {
        String failedBackend = """
                <testsuite>
                    <testcase classname="OrderFilterTest" name="filtersByOwnerAndStatus()"/>
                    <testcase classname="OrderFilterTest" name="filtersByOwnerAndStatus()"/>
                    <testcase classname="OrderFilterSortingTest" name="sortsFilteredOrdersById()"><failure/></testcase>
                </testsuite>
                """;
        var report = PilotEvidence.evaluate(contract(FULLSTACK), FULLSTACK, input(failedBackend), FRONTEND_INPUT);
        assertFalse(report.passed());
        assertEquals(List.of(AMBIGUOUS, MISSING, FAILED, PASSED, PASSED, PASSED),
                report.criteria().stream().map(criterion -> criterion.tests().getFirst().status()).toList());
    }

    private static AcceptanceEvidence.Contract contract(PilotEvidence.Scope scope) {
        return new AcceptanceEvidence.Contract(RUN, 2, COMMIT, PilotEvidence.criteria(scope));
    }

    private static PilotEvidence.LaneInput input(String xml) {
        return new PilotEvidence.LaneInput(COMMIT, xml);
    }
}
