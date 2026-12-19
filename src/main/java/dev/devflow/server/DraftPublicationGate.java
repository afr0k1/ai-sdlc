package dev.devflow.server;

import java.util.Objects;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import dev.devflow.evidence.PilotEvidence.Scope;
import dev.devflow.evidence.PostgresEvidenceStore;
import dev.devflow.process.PostgresWorkflowStore;
import dev.devflow.process.VersionedWorkflow.Conflict;
import dev.devflow.process.VersionedWorkflow.DecisionKind;
import dev.devflow.process.VersionedWorkflow.Status;
import dev.devflow.publication.GitHubDraftPublisher;

@Service
@Profile("server")
class DraftPublicationGate {
    record Plan(UUID runId, int revision, String repository, String base, String baseCommit,
                String branch, String candidateCommit) {}

    private final PostgresWorkflowStore workflows;
    private final PostgresEvidenceStore evidence;
    private final GitHubDraftPublisher publisher;

    DraftPublicationGate(PostgresWorkflowStore workflows, PostgresEvidenceStore evidence,
                         @Value("${devflow.github.token}") String githubToken) {
        this.workflows = workflows;
        this.evidence = evidence;
        this.publisher = githubToken.isBlank() ? null : new GitHubDraftPublisher(githubToken);
    }

    Plan plan(UUID id) {
        return workflows.withWorkflow(false, (workflow, connection) -> {
            var run = workflow.show(id);
            if (EvidenceGate.pilotScope(run.process()) != Scope.BACKEND || !run.evidenceRequired()
                    || run.status() != Status.SIMULATION_COMPLETE
                    || !Objects.equals(run.requirementsApprovedRevision(), run.revision())
                    || !Objects.equals(run.reviewApprovedRevision(), run.revision())) {
                throw new Conflict("A completed backend pilot with approved requirements and review is required");
            }
            var entry = evidence.find(connection, id, run.revision())
                    .orElseThrow(() -> new Conflict("Test evidence is missing"));
            var contract = entry.contract();
            var report = entry.report();
            var candidate = contract.pilotCandidate();
            if (candidate == null || candidate.scope() != Scope.BACKEND || report == null || !report.passed() || !"CI_TOKEN".equals(report.origin())
                    || !id.equals(contract.runId()) || !id.equals(report.runId())
                    || report.revision() != run.revision() || contract.revision() != run.revision()
                    || !contract.commit().equals(report.commit())) {
                throw new Conflict("Passing evidence for the exact pilot candidate is required");
            }
            var approvals = workflow.decisions(id);
            if (approvals.isEmpty() || approvals.getLast().decision() != DecisionKind.APPROVE_REVIEW
                    || approvals.getLast().revision() != run.revision()
                    || !contract.commit().equals(approvals.getLast().commit())) {
                throw new Conflict("Review in the audit log must approve the candidate commit");
            }
            return new Plan(id, run.revision(), "afr0k1/ai-sdlc", "main", candidate.baseCommit(),
                    GitHubDraftPublisher.branch(id, contract.commit()), contract.commit());
        });
    }

    GitHubDraftPublisher.Draft publish(UUID id, int revision, String commit) {
        Plan plan = plan(id);
        if (revision != plan.revision() || !plan.candidateCommit().equalsIgnoreCase(commit)) {
            throw new Conflict("Publication must use the reviewed revision and commit");
        }
        if (publisher == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "GitHub publication is disabled");
        }
        // Completed runs cannot be revised. Never hold the workflow transaction across GitHub calls.
        return publisher.publish(id, plan.baseCommit(), plan.candidateCommit());
    }
}
