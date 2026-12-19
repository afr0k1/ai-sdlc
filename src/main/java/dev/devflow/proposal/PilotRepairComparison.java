package dev.devflow.proposal;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import dev.devflow.evidence.AcceptanceEvidence.Contract;
import dev.devflow.evidence.AcceptanceEvidence.Report;
import dev.devflow.evidence.PilotEvidence.Scope;
import dev.devflow.proposal.PilotRepairPolicy.Reason;

/** Measures a single reviewed pilot correction using its two stored CI reports. */
public final class PilotRepairComparison {
    private PilotRepairComparison() {}

    public record Proof(UUID runId, int beforeRevision, String beforeCommit, int afterRevision, String afterCommit,
                        Scope scope, int beforePassedCount, int afterPassedCount, List<String> fixedCriterionIds) {
        public Proof {
            fixedCriterionIds = List.copyOf(fixedCriterionIds);
        }

        public int fixedCount() {
            return fixedCriterionIds.size();
        }
    }

    /**
     * The caller supplies immutable stored contracts and CI reports. No revision, approval,
     * or publication is performed by this comparison.
     */
    public static Optional<Proof> compare(Contract before, Report beforeReport, Contract after, Report afterReport) {
        if (before == null || after == null || before.pilotCandidate() == null || after.pilotCandidate() == null
                || !before.runId().equals(after.runId())
                || (long) before.revision() + 1 != after.revision()
                || before.commit().equals(after.commit())
                || before.commit().length() != after.commit().length()
                || before.pilotCandidate().baseCommit().length() != before.commit().length()
                || !before.pilotCandidate().baseCommit().equals(after.pilotCandidate().baseCommit())
                || before.pilotCandidate().scope() != after.pilotCandidate().scope()
                || !before.criteria().equals(after.criteria())) {
            return Optional.empty();
        }
        var original = PilotRepairPolicy.assess(before, beforeReport);
        if (original.reason() != Reason.REVIEWED_CORRECTION_AVAILABLE || original.suggestion().isEmpty()) {
            return Optional.empty();
        }
        var followUp = PilotRepairPolicy.assess(after, afterReport);
        var suggestion = original.suggestion().orElseThrow();
        if (followUp.reason() != Reason.NO_FAILED_CRITERIA
                || !Objects.equals(suggestion.direction(), followUp.originalDirection())
                || !Objects.equals(suggestion.frontendRole(), followUp.originalFrontendRole())) {
            return Optional.empty();
        }
        int afterPassed = after.criteria().size();
        return Optional.of(new Proof(before.runId(), before.revision(), before.commit(), after.revision(),
                after.commit(), original.scope(), afterPassed - suggestion.criterionIds().size(), afterPassed,
                suggestion.criterionIds()));
    }
}
