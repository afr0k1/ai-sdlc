package dev.devflow.evidence;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static dev.devflow.evidence.AcceptanceEvidence.Status.*;
import static dev.devflow.evidence.PilotEvidence.Scope.*;
import static dev.devflow.proposal.FrontendPilotEdit.Role.*;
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
    private static final String ACCESSIBILITY_SUITE_XML = """
            <testsuite name="OrderViewAccessibility">
                <testcase classname="OrderViewAccessibility" name="announces no orders as a polite status without changing the message"/>
                <testcase classname="OrderViewAccessibility" name="announces no matches as a polite status without changing the message"/>
                <testcase classname="OrderViewAccessibility" name="restores a semantic list after an empty state"/>
            </testsuite>
            """;
    private static final String BASE = "b".repeat(40);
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
        assertNull(contract.pilotCandidate().frontendRole());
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

    @Test
    void keepsFrontendAndFullstackContractsWithoutARoleReadableAndEvaluable() {
        var mapper = JsonMapper.builder().build();
        for (var scope : List.of(FRONTEND, FULLSTACK)) {
            var legacyCandidate = new LinkedHashMap<String, Object>();
            legacyCandidate.put("baseCommit", BASE);
            legacyCandidate.put("scope", scope.name());
            legacyCandidate.put("direction", scope == FRONTEND ? null : "ASC");
            String oldJson = mapper.writeValueAsString(Map.of("runId", RUN, "revision", 2, "commit", COMMIT,
                    "criteria", PilotEvidence.criteria(scope), "pilotCandidate", legacyCandidate));
            var legacy = mapper.readValue(oldJson, AcceptanceEvidence.Contract.class);
            assertEquals(scope, legacy.pilotCandidate().scope());
            assertNull(legacy.pilotCandidate().frontendRole());
            assertEquals(scope == FRONTEND ? 3 : 6, legacy.criteria().size());
            assertTrue(PilotEvidence.evaluate(legacy, scope, scope == FRONTEND ? null : BACKEND_INPUT,
                    FRONTEND_INPUT).passed());
        }
    }

    @Test
    void typedFrontendAndFullstackRequireAllThreeAccessibilityCases() {
        var frontend = AcceptanceEvidence.pilot(RUN, 2, BASE, COMMIT, null, FRONTEND, STATUS);
        var fullstack = AcceptanceEvidence.pilot(RUN, 2, BASE, COMMIT, "ASC", FULLSTACK, STATUS);
        var accessible = input(FRONTEND_XML.replace("</testsuites>", ACCESSIBILITY_SUITE_XML + "</testsuites>"));
        assertEquals(STATUS, frontend.pilotCandidate().frontendRole());
        var frontendReport = PilotEvidence.evaluate(frontend, FRONTEND, null, accessible);
        var stackReport = PilotEvidence.evaluate(fullstack, FULLSTACK, BACKEND_INPUT, accessible);
        assertTrue(frontendReport.passed());
        assertTrue(stackReport.passed());
        assertEquals(List.of("AC-4", "AC-5", "AC-6", "AC-7", "AC-8", "AC-9"),
                frontendReport.criteria().stream().map(AcceptanceEvidence.CriterionEvidence::id).toList());
        assertEquals(List.of("AC-1", "AC-2", "AC-3", "AC-4", "AC-5", "AC-6", "AC-7", "AC-8", "AC-9"),
                stackReport.criteria().stream().map(AcceptanceEvidence.CriterionEvidence::id).toList());
        var mapper = JsonMapper.builder().build();
        assertEquals(fullstack, mapper.readValue(mapper.writeValueAsString(fullstack), AcceptanceEvidence.Contract.class));
    }

    @Test
    void frontendRolesCannotBeAttachedToBackendOrLowerTheRequiredCriteria() {
        assertThrows(IllegalArgumentException.class,
                () -> AcceptanceEvidence.pilot(RUN, 2, BASE, COMMIT, "ASC", BACKEND, STATUS));
        assertThrows(IllegalArgumentException.class,
                () -> new AcceptanceEvidence.PilotCandidate(BASE, "ASC", null, STATUS));
        assertThrows(IllegalArgumentException.class, () -> PilotEvidence.criteria(BACKEND, STATUS));
        var candidate = new AcceptanceEvidence.PilotCandidate(BASE, null, FRONTEND, STATUS);
        assertThrows(IllegalArgumentException.class, () -> new AcceptanceEvidence.Contract(RUN, 2, COMMIT,
                PilotEvidence.criteria(FRONTEND), candidate));
        assertThrows(IllegalArgumentException.class,
                () -> AcceptanceEvidence.pilot(RUN, 2, BASE, COMMIT, "ASC", FRONTEND, STATUS));
    }

    @Test
    void baselineEvidenceCannotPassForATypedRoleAndAlertFailuresArePreserved() {
        var status = AcceptanceEvidence.pilot(RUN, 2, BASE, COMMIT, "ASC", FULLSTACK, STATUS);
        var missing = PilotEvidence.evaluate(status, FULLSTACK, BACKEND_INPUT, FRONTEND_INPUT);
        assertFalse(missing.passed());
        assertEquals(List.of(MISSING, MISSING, MISSING), missing.criteria().subList(6, 9).stream()
                .map(criterion -> criterion.tests().getFirst().status()).toList());

        var alert = AcceptanceEvidence.pilot(RUN, 2, BASE, COMMIT, null, FRONTEND, ALERT);
        String failedAccessibility = ACCESSIBILITY_SUITE_XML.replace(
                "without changing the message\"/>", "without changing the message\"><failure/></testcase>");
        var alertInput = input(FRONTEND_XML.replace("</testsuites>", failedAccessibility + "</testsuites>"));
        var report = PilotEvidence.evaluate(alert, FRONTEND, null, alertInput);
        assertFalse(report.passed());
        assertEquals(List.of(FAILED, FAILED, PASSED), report.criteria().subList(3, 6).stream()
                .map(criterion -> criterion.tests().getFirst().status()).toList());
    }

    @Test
    void rejectsAccessibilityCasesWhenMixedWithBackendEvidenceEvenOnLegacyContracts() {
        var mixedBackend = input("<testsuites>" + BACKEND_XML + ACCESSIBILITY_SUITE_XML + "</testsuites>");
        assertThrows(IllegalArgumentException.class,
                () -> PilotEvidence.evaluate(contract(BACKEND), BACKEND, mixedBackend, null));
        var typed = AcceptanceEvidence.pilot(RUN, 2, BASE, COMMIT, "ASC", FULLSTACK, STATUS);
        var accessibilityOnly = input(ACCESSIBILITY_SUITE_XML);
        assertThrows(IllegalArgumentException.class,
                () -> PilotEvidence.evaluate(typed, FULLSTACK, accessibilityOnly, BACKEND_INPUT));
        assertThrows(IllegalArgumentException.class,
                () -> PilotEvidence.evaluate(typed, FULLSTACK, BACKEND_INPUT, mixedBackend));
    }

    private static AcceptanceEvidence.Contract contract(PilotEvidence.Scope scope) {
        return new AcceptanceEvidence.Contract(RUN, 2, COMMIT, PilotEvidence.criteria(scope));
    }

    private static PilotEvidence.LaneInput input(String xml) {
        return new PilotEvidence.LaneInput(COMMIT, xml);
    }
}
