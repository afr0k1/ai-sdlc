package dev.devflow.evidence;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** Evaluates supplied evidence; it does not run tests or attest the origin of artifacts. */
public final class AcceptanceEvidence {
    private AcceptanceEvidence() {}

    public record Criterion(String id, List<String> tests) {
        public Criterion {
            if (id == null || !id.matches("AC-[1-9][0-9]{0,8}")) {
                throw new IllegalArgumentException("Invalid criterion ID");
            }
            if (tests == null || tests.isEmpty() || tests.size() > 100) {
                throw new IllegalArgumentException("Each criterion needs 1–100 test IDs");
            }
            var unique = new HashSet<String>();
            for (String test : tests) {
                if (test == null || test.length() > 2000 || test.indexOf('#') <= 0
                        || test.endsWith("#") || !test.equals(test.strip()) || !unique.add(test)) {
                    throw new IllegalArgumentException("Invalid or repeated test ID for " + id);
                }
            }
            tests = List.copyOf(tests);
        }
    }

    private static final List<Criterion> ORDER_FILTER_CRITERIA = List.of(
            new Criterion("AC-1", List.of("OrderFilterTest#filtersByOwnerAndStatus()")),
            new Criterion("AC-2", List.of("OrderFilterTest#clearingStatusStillLimitsToOwner()")),
            new Criterion("AC-3", List.of("OrderFilterSortingTest#sortsFilteredOrdersById()")));

    public record PilotCandidate(String baseCommit, String direction) {
        public PilotCandidate {
            baseCommit = normalizeCommit(baseCommit);
            if (!"ASC".equals(direction) && !"DESC".equals(direction)) {
                throw new IllegalArgumentException("Expected a typed pilot direction");
            }
        }
    }

    public record Contract(UUID runId, int revision, String commit, List<Criterion> criteria,
                           PilotCandidate pilotCandidate) {
        public Contract(UUID runId, int revision, String commit, List<Criterion> criteria) {
            this(runId, revision, commit, criteria, null);
        }

        public Contract {
            if (runId == null || revision < 1 || criteria == null || criteria.isEmpty() || criteria.size() > 500) {
                throw new IllegalArgumentException("Contract requires a run, a positive revision and 1–500 criteria");
            }
            commit = normalizeCommit(commit);
            var unique = new HashSet<String>();
            for (Criterion criterion : criteria) {
                if (criterion == null || !unique.add(criterion.id())) {
                    throw new IllegalArgumentException("Criteria must have distinct IDs");
                }
            }
            criteria = List.copyOf(criteria);
            if (pilotCandidate != null && (!criteria.equals(ORDER_FILTER_CRITERIA)
                    || pilotCandidate.baseCommit().equals(commit))) {
                throw new IllegalArgumentException("Pilot requires a distinct candidate and the fixed criteria");
            }
        }
    }

    public static Contract orderFilterPilot(UUID runId, int revision, String baseCommit, String candidateCommit,
                                            String direction) {
        return new Contract(runId, revision, candidateCommit, ORDER_FILTER_CRITERIA,
                new PilotCandidate(baseCommit, direction));
    }

    public enum Status { PASSED, FAILED, SKIPPED, AMBIGUOUS, MISSING }

    public record TestEvidence(String test, Status status) {}
    public record CriterionEvidence(String id, boolean passed, List<TestEvidence> tests) {}
    public record Report(UUID runId, int revision, String commit, boolean passed, String origin,
                         List<CriterionEvidence> criteria) {}

    public static Report evaluate(Contract contract, String reportedCommit, String junitXml) {
        if (!contract.commit().equals(normalizeCommit(reportedCommit))) {
            throw new IllegalArgumentException("Report commit does not match the acceptance contract");
        }
        var actualTests = JUnitReportReader.read(junitXml);
        var results = new ArrayList<CriterionEvidence>();
        for (Criterion criterion : contract.criteria()) {
            List<TestEvidence> tests = criterion.tests().stream().map(test -> {
                var result = actualTests.get(test);
                return new TestEvidence(test, result == null ? Status.MISSING : Status.valueOf(result.name()));
            }).toList();
            results.add(new CriterionEvidence(criterion.id(),
                    tests.stream().allMatch(test -> test.status() == Status.PASSED), tests));
        }
        return new Report(contract.runId(), contract.revision(), contract.commit(),
                results.stream().allMatch(CriterionEvidence::passed), "OPERATOR_SUPPLIED_REPORT", List.copyOf(results));
    }

    private static String normalizeCommit(String value) {
        if (value == null || !value.matches("(?i)[a-f0-9]{40}(?:[a-f0-9]{24})?")) {
            throw new IllegalArgumentException("Expected a complete 40- or 64-digit Git commit SHA");
        }
        return value.toLowerCase(Locale.ROOT);
    }
}
