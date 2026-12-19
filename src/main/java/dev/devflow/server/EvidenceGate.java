package dev.devflow.server;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import dev.devflow.evidence.AcceptanceEvidence;
import dev.devflow.evidence.AcceptanceEvidence.Contract;
import dev.devflow.evidence.AcceptanceEvidence.Report;
import dev.devflow.evidence.PilotEvidence;
import dev.devflow.evidence.PilotEvidence.Scope;
import dev.devflow.evidence.PostgresEvidenceStore;
import dev.devflow.evidence.PostgresEvidenceStore.Entry;
import dev.devflow.process.PostgresWorkflowStore;
import dev.devflow.process.VersionedWorkflow.Conflict;
import dev.devflow.process.VersionedWorkflow.Run;
import dev.devflow.process.VersionedWorkflow.Status;
import dev.devflow.proposal.PilotRepairComparison;
import dev.devflow.proposal.PilotRepairComparison.Proof;
import dev.devflow.proposal.FrontendPilotEdit.Role;

@Service
@Profile("server")
class EvidenceGate {
    private static final String CI_ORIGIN = "CI_TOKEN";
    private final PostgresWorkflowStore workflows;
    private final PostgresEvidenceStore evidence;

    EvidenceGate(PostgresWorkflowStore workflows, PostgresEvidenceStore evidence) {
        this.workflows = workflows;
        this.evidence = evidence;
    }

    Entry bind(Contract contract) {
        return workflows.withWorkflow(true, (workflow, connection) -> {
            Run run = workflow.show(contract.runId());
            requireActiveReview(run, contract.revision());
            if (isPilot(run.process())) {
                throw new Conflict("Pilot runs require the fixed candidate contract");
            }
            return evidence.bind(connection, contract);
        });
    }

    Entry bindPilot(UUID id, int revision, String base, String candidate, String direction, Role frontendRole) {
        return workflows.withWorkflow(true, (workflow, connection) -> {
            Run run = workflow.show(id);
            requireActiveReview(run, revision);
            Scope scope = pilotScope(run.process());
            if (scope == null || !java.util.Objects.equals(run.requirementsApprovedRevision(), revision)) {
                throw new Conflict("Pilot candidate requires approved requirements in a pilot run");
            }
            if (scope != Scope.BACKEND && frontendRole == null) {
                var legacy = evidence.find(connection, id, revision);
                // Let an existing pre-role contract replay its exact binding without weakening a new contract.
                if (legacy.isEmpty() || legacy.get().contract().pilotCandidate() == null
                        || legacy.get().contract().pilotCandidate().frontendRole() != null) {
                    throw new IllegalArgumentException("Frontend and fullstack candidates require a typed frontend role");
                }
            }
            return evidence.bind(connection,
                    AcceptanceEvidence.pilot(id, revision, base, candidate, direction, scope, frontendRole));
        });
    }

    static boolean isPilot(String process) {
        return pilotScope(process) != null;
    }

    static Scope pilotScope(String process) {
        return PilotEvidence.scopeForProcess(process).orElse(null);
    }

    java.util.Optional<Entry> view(UUID id) {
        return workflows.withWorkflow(false, (workflow, connection) ->
                evidence.find(connection, id, workflow.show(id).revision()));
    }

    java.util.Optional<Proof> compareRepair(UUID id, int beforeRevision) {
        return workflows.withWorkflow(false, (workflow, connection) -> {
            Run run = workflow.show(id);
            if (!isPilot(run.process()) || beforeRevision != run.revision() - 1) {
                return java.util.Optional.empty();
            }
            var before = evidence.find(connection, id, beforeRevision).orElse(null);
            var after = evidence.find(connection, id, run.revision()).orElse(null);
            if (before == null || after == null) {
                return java.util.Optional.empty();
            }
            return PilotRepairComparison.compare(before.contract(), before.report(), after.contract(), after.report());
        });
    }

    Entry submit(UUID id, int revision, String commit, String xml, String frontendCommit, String frontendXml) {
        if (id == null || revision < 1) {
            throw new IllegalArgumentException("Run ID and positive revision are required");
        }
        var contract = workflows.withWorkflow(false, (workflow, connection) -> {
            requireActiveReview(workflow.show(id), revision);
            return bound(connection, id, revision).contract();
        });
        requireCommit(contract, commit);
        // Parse bounded untrusted XML without holding a database write lock.
        var candidate = contract.pilotCandidate();
        if (candidate == null && (frontendCommit != null || frontendXml != null)) {
            throw new IllegalArgumentException("Frontend evidence requires a scoped pilot");
        }
        if (frontendCommit != null) {
            requireCommit(contract, frontendCommit);
        }
        var evaluated = candidate == null ? AcceptanceEvidence.evaluate(contract, commit, xml)
                : PilotEvidence.evaluate(contract, candidate.scope(),
                        xml == null ? null : new PilotEvidence.LaneInput(commit, xml),
                        frontendCommit == null && frontendXml == null ? null
                                : new PilotEvidence.LaneInput(frontendCommit, frontendXml));
        var report = new Report(evaluated.runId(), evaluated.revision(), evaluated.commit(), evaluated.passed(),
                CI_ORIGIN, evaluated.criteria());
        return workflows.withWorkflow(true, (workflow, connection) -> {
            requireActiveReview(workflow.show(id), revision);
            return evidence.saveReport(connection, report);
        });
    }

    String requirePassingEvidence(Connection connection, Run run, String commit) throws SQLException {
        if (!run.evidenceRequired()) {
            if (isPilot(run.process())) {
                throw new Conflict("Start a new pilot run with CI evidence enabled");
            }
            return null;
        }
        Entry entry = bound(connection, run.id(), run.revision());
        requireCommit(entry.contract(), commit);
        Scope scope = pilotScope(run.process());
        if (scope != null && (entry.contract().pilotCandidate() == null
                || entry.contract().pilotCandidate().scope() != scope)) {
            throw new Conflict("Pilot review requires the fixed candidate contract");
        }
        if (entry.report() == null || !entry.report().passed() || !CI_ORIGIN.equals(entry.report().origin())
                || !entry.report().commit().equals(entry.contract().commit())) {
            throw new Conflict("Passing CI evidence is required for this revision and commit");
        }
        return entry.contract().commit();
    }

    private Entry bound(Connection connection, UUID id, int revision) throws SQLException {
        return evidence.find(connection, id, revision)
                .orElseThrow(() -> new Conflict("No evidence contract for this revision"));
    }

    private static void requireActiveReview(Run run, int revision) {
        if (run.revision() != revision || run.status() != Status.WAITING_REVIEW || !run.evidenceRequired()) {
            throw new Conflict("Run is not waiting for evidence for this revision");
        }
    }

    private static void requireCommit(Contract contract, String commit) {
        if (!contract.commit().equalsIgnoreCase(commit)) {
            throw new Conflict("Commit does not match the evidence contract");
        }
    }
}
