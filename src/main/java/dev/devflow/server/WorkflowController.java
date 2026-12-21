package dev.devflow.server;

import java.net.URI;
import java.time.Clock;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import dev.devflow.evidence.AcceptanceEvidence.Contract;
import dev.devflow.evidence.AcceptanceEvidence.Criterion;
import dev.devflow.evidence.PilotEvidence.Scope;
import dev.devflow.evidence.PostgresEvidenceStore.Entry;
import dev.devflow.process.PostgresWorkflowStore;
import dev.devflow.process.PostgresProjectMemory;
import dev.devflow.process.PostgresProjectMemory.Rule;
import dev.devflow.process.PostgresJobQueue;
import dev.devflow.process.VersionedWorkflow.*;
import dev.devflow.publication.GitHubDraftPublisher;
import dev.devflow.proposal.FrontendPilotEdit.Role;
import dev.devflow.proposal.PilotRepairPolicy;
import dev.devflow.proposal.PilotRepairPolicy.Reason;
import dev.devflow.proposal.PilotRepairPolicy.Suggestion;
import dev.devflow.proposal.PilotEdit.Direction;
import dev.devflow.proposal.PilotRepairComparison.Proof;

@RestController
@Profile("server")
class WorkflowController {
    private final PostgresWorkflowStore store;
    private final Clock clock;
    private final PostgresJobQueue queue;
    private final String operator;
    private final EvidenceGate evidence;
    private final PilotAuthentication authentication;
    private final DraftPublicationGate publication;
    private final RequirementsDraftGate requirements;
    private final PostgresProjectMemory projectMemory;

    WorkflowController(PostgresWorkflowStore store, Clock clock, PostgresJobQueue queue,
                       EvidenceGate evidence, PilotAuthentication authentication, DraftPublicationGate publication,
                       RequirementsDraftGate requirements, PostgresProjectMemory projectMemory, @Value("${devflow.api.operator}") String operator) {
        if (!operator.matches("[A-Za-z0-9_.-]{1,80}")) {
            throw new IllegalArgumentException("Invalid DEVFLOW_OPERATOR");
        }
        this.store = store;
        this.clock = clock;
        this.queue = queue;
        this.operator = operator;
        this.evidence = evidence;
        this.authentication = authentication;
        this.publication = publication;
        this.requirements = requirements;
        this.projectMemory = projectMemory;
    }

    record PublishTemplate(String process, int version, List<Step> steps) {}
    record PublishTemplateVersion(int baseVersion, List<Step> steps) {}
    record SaveProjectRule(Integer version, String guidance, String source, Boolean enabled) {}
    record StartRun(String process, String request, Boolean requirementsDraftRequired) {}
    record DraftRequirements(int revision) {}
    record ReviseRun(int revision, String request) {}
    record DecideRun(int revision, DecisionKind decision, String commit) {}
    record BindEvidence(int revision, String commit, List<Criterion> criteria) {}
    record BindPilotCandidate(int revision, String baseCommit, String candidateCommit, String direction,
                              Role frontendRole) {}
    record SubmitEvidence(UUID runId, int revision, String commit, String junitXml,
                          String frontendCommit, String frontendJunitXml) {}

    @GetMapping("/health")
    Map<String, String> health() {
        return store.apply(false, ignored -> Map.of("status", "UP"));
    }

    @GetMapping("/api/templates")
    ResponseEntity<List<Template>> templates(@RequestParam(name = "limit", defaultValue = "100") int limit) {
        validateLimit(limit);
        return noStore(store.apply(false, flow -> flow.latestTemplates(limit)));
    }

    @GetMapping("/api/capabilities")
    ResponseEntity<Map<String, Boolean>> capabilities() {
        return noStore(Map.of("requirementsDraftAvailable", requirements.isAvailable()));
    }

    @GetMapping("/api/runs")
    ResponseEntity<List<Run>> runs(@RequestParam(name = "limit", defaultValue = "100") int limit) {
        validateLimit(limit);
        return noStore(store.apply(false, flow -> flow.runs(limit)));
    }

    private static <T> ResponseEntity<T> noStore(T value) {
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore()).body(value);
    }

    private static void validateLimit(int limit) {
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("List limit must be between 1 and 100");
        }
    }

    @PostMapping("/api/templates")
    ResponseEntity<Template> publish(@RequestBody PublishTemplate body) {
        validateProcess(body.process());
        validateTemplateSteps(body.process(), body.steps());
        var template = new Template(body.process(), body.version(), body.steps());
        return ResponseEntity.status(HttpStatus.CREATED).body(store.apply(true, flow -> flow.publish(template)));
    }

    @GetMapping("/api/templates/{process}/versions")
    ResponseEntity<List<Template>> templateVersions(@PathVariable("process") String process,
                                                    @RequestParam(name = "limit", defaultValue = "20") int limit) {
        validateProcess(process);
        validateLimit(limit);
        return noStore(store.apply(false, flow -> flow.templateVersions(process, limit)));
    }

    @PostMapping("/api/templates/{process}/versions")
    ResponseEntity<Template> publishTemplateVersion(@PathVariable("process") String process,
                                                    @RequestBody PublishTemplateVersion body) {
        validateProcess(process);
        if (body.baseVersion() < 1) {
            throw new IllegalArgumentException("Base template version must be positive");
        }
        validateTemplateSteps(process, body.steps());
        return ResponseEntity.status(HttpStatus.CREATED).body(
                store.apply(true, flow -> flow.publishNext(process, body.baseVersion(), body.steps())));
    }

    private static void validateTemplateSteps(String process, List<Step> steps) {
        if (steps == null || steps.stream().anyMatch(java.util.Objects::isNull)) {
            throw new IllegalArgumentException("Workflow steps are required");
        }
        if (EvidenceGate.isPilot(process) && !steps.contains(Step.REQUIREMENTS_APPROVAL)) {
            throw new IllegalArgumentException("Pilot templates require a requirements approval step");
        }
    }

    @GetMapping("/api/project-memory")
    ResponseEntity<List<Rule>> projectRules() {
        return noStore(store.withWorkflow(false, (flow, connection) -> projectMemory.latest(connection)));
    }

    @GetMapping("/api/project-memory/{id}")
    ResponseEntity<List<Rule>> projectRuleHistory(@PathVariable("id") UUID id) {
        return noStore(store.withWorkflow(false, (flow, connection) -> projectMemory.history(connection, id)));
    }

    @PostMapping("/api/project-memory")
    ResponseEntity<Rule> createProjectRule(@RequestBody SaveProjectRule body) {
        if (!Boolean.TRUE.equals(body.enabled())) throw new IllegalArgumentException("Confirm the project rule");
        return ResponseEntity.status(HttpStatus.CREATED).body(saveProjectRule(null, body));
    }

    @PostMapping("/api/project-memory/{id}")
    ResponseEntity<Rule> reviseProjectRule(@PathVariable("id") UUID id, @RequestBody SaveProjectRule body) {
        if (body.version() == null) throw new IllegalArgumentException("Expected the current project rule version");
        checkRevision(body.version());
        return noStore(saveProjectRule(id, body));
    }

    private Rule saveProjectRule(UUID id, SaveProjectRule body) {
        if (body.enabled() == null) throw new IllegalArgumentException("Specify the project rule status");
        int version = body.version() == null ? 0 : body.version();
        return store.withWorkflow(true, (flow, connection) -> projectMemory.save(connection, id, version,
                body.guidance(), body.source(), body.enabled(), operator, clock.instant()));
    }

    @GetMapping("/api/runs/{id}/project-memory")
    ResponseEntity<List<Rule>> runProjectRules(@PathVariable("id") UUID id, @RequestParam("revision") int revision) {
        checkRevision(revision);
        return noStore(boundRules(id, revision));
    }

    private List<Rule> boundRules(UUID id, int revision) {
        return store.withWorkflow(false, (flow, connection) -> {
            if (flow.show(id).revision() != revision) throw new Conflict("Run revision changed");
            return projectMemory.bound(connection, id, revision);
        });
    }

    private Run bindProjectRules(Connection connection, Run run) throws SQLException {
        projectMemory.bind(connection, run.id(), run.revision());
        return enqueueReview(connection, run);
    }

    @PostMapping("/api/runs")
    ResponseEntity<Run> start(@RequestBody StartRun body) {
        validateProcess(body.process());
        if (EvidenceGate.isPilot(body.process()) && !authentication.requiresEvidenceForNewRuns()) {
            throw new Conflict("Pilot process requires a separate CI token");
        }
        String request = validateRequest(body.request());
        boolean draftRequired = Boolean.TRUE.equals(body.requirementsDraftRequired());
        if (draftRequired) {
            requirements.requireAvailable();
        }
        Run run = store.withWorkflow(true, (flow, connection) -> bindProjectRules(connection,
                flow.start(body.process(), request, authentication.requiresEvidenceForNewRuns(), draftRequired)));
        return ResponseEntity.created(URI.create("/api/runs/" + run.id())).body(run);
    }

    @GetMapping("/api/runs/{id}")
    Run show(@PathVariable("id") UUID id) {
        return store.apply(false, flow -> flow.show(id));
    }

    @GetMapping("/api/runs/{id}/requirements-draft")
    ResponseEntity<RequirementDraft> requirementsDraft(@PathVariable("id") UUID id) {
        return requirements.current(id).map(WorkflowController::noStore)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    @PostMapping("/api/runs/{id}/requirements-draft")
    ResponseEntity<RequirementDraft> prepareRequirements(@PathVariable("id") UUID id,
                                                          @RequestBody DraftRequirements body) {
        checkRevision(body.revision());
        var guidance = boundRules(id, body.revision()).stream().map(Rule::guidance).toList();
        return noStore(requirements.prepare(id, body.revision(), guidance));
    }

    @PostMapping("/api/runs/{id}/revisions")
    Run revise(@PathVariable("id") UUID id, @RequestBody ReviseRun body) {
        checkRevision(body.revision());
        String request = validateRequest(body.request());
        return store.withWorkflow(true, (flow, connection) ->
                bindProjectRules(connection, flow.revise(id, body.revision(), request)));
    }

    @PostMapping("/api/runs/{id}/decisions")
    Run decide(@PathVariable("id") UUID id, @RequestBody DecideRun body) {
        checkRevision(body.revision());
        if (body.decision() == null) {
            throw new IllegalArgumentException("Decision is required");
        }
        return store.withWorkflow(true, (flow, connection) -> {
            Run current = flow.show(id);
            String reviewedCommit = null;
            if (body.decision() == DecisionKind.APPROVE_REVIEW && body.revision() == current.revision()
                    && current.status() == Status.WAITING_REVIEW) {
                if (queue.find(connection, id, current.revision())
                        .filter(job -> job.status() == PostgresJobQueue.Status.SUCCEEDED).isEmpty()) {
                    throw new Conflict("Review preparation has not succeeded for this revision");
                }
                reviewedCommit = evidence.requirePassingEvidence(connection, current, body.commit());
            }
            return enqueueReview(connection, flow.decide(id, body.revision(), body.decision(),
                    operator, clock.instant(), reviewedCommit));
        });
    }

    @PostMapping("/api/runs/{id}/evidence-contract")
    Entry bindEvidence(@PathVariable("id") UUID id, @RequestBody BindEvidence body) {
        return evidence.bind(new Contract(id, body.revision(), body.commit(), body.criteria()));
    }

    @PostMapping("/api/runs/{id}/pilot-candidate")
    Entry bindPilotCandidate(@PathVariable("id") UUID id, @RequestBody BindPilotCandidate body) {
        return evidence.bindPilot(id, body.revision(), body.baseCommit(), body.candidateCommit(),
                body.direction(), body.frontendRole());
    }

    @GetMapping("/api/runs/{id}/evidence")
    ResponseEntity<Entry> showEvidence(@PathVariable("id") UUID id) {
        return evidence.view(id).map(ResponseEntity::ok).orElseGet(() -> ResponseEntity.noContent().build());
    }

    record RepairView(UUID runId, int revision, String candidateCommit, Scope scope,
                      Direction originalDirection, Role originalFrontendRole, Suggestion suggestion, Reason reason) {}

    @GetMapping("/api/runs/{id}/repair-suggestion")
    ResponseEntity<RepairView> repairSuggestion(@PathVariable("id") UUID id) {
        return evidence.view(id)
                .filter(entry -> entry.contract().pilotCandidate() != null && entry.report() != null)
                .map(entry -> PilotRepairPolicy.assess(entry.contract(), entry.report()))
                .map(result -> new RepairView(result.runId(), result.revision(), result.candidateCommit(), result.scope(),
                        result.originalDirection(), result.originalFrontendRole(), result.suggestion().orElse(null),
                        result.reason()))
                .map(WorkflowController::noStore).orElseGet(() -> ResponseEntity.noContent().build());
    }

    @GetMapping("/api/runs/{id}/repair-comparison")
    ResponseEntity<Proof> repairComparison(@PathVariable("id") UUID id,
                                           @RequestParam("fromRevision") int fromRevision) {
        checkRevision(fromRevision);
        return evidence.compareRepair(id, fromRevision).map(WorkflowController::noStore)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    @PostMapping(PilotAuthentication.CI_PATH)
    Entry submitEvidence(HttpServletRequest request, @RequestBody SubmitEvidence body) {
        PilotAuthentication.requireCi(request);
        return evidence.submit(body.runId(), body.revision(), body.commit(), body.junitXml(),
                body.frontendCommit(), body.frontendJunitXml());
    }

    record PublishDraft(int revision, String commit) {}

    @GetMapping("/api/runs/{id}/draft-pr")
    DraftPublicationGate.Plan draftPlan(@PathVariable("id") UUID id) {
        return publication.plan(id);
    }

    @PostMapping("/api/runs/{id}/draft-pr")
    GitHubDraftPublisher.Draft publishDraft(@PathVariable("id") UUID id, @RequestBody PublishDraft body) {
        checkRevision(body.revision());
        return publication.publish(id, body.revision(), body.commit());
    }

    @GetMapping("/api/runs/{id}/jobs")
    ResponseEntity<PostgresJobQueue.Job> reviewJob(@PathVariable("id") UUID id) {
        return store.withWorkflow(false, (flow, connection) ->
                queue.find(connection, id, flow.show(id).revision())
                        .map(ResponseEntity::ok).orElseGet(() -> ResponseEntity.noContent().build()));
    }

    private Run enqueueReview(Connection connection, Run run) throws SQLException {
        if (run.status() == Status.WAITING_REVIEW) {
            queue.enqueue(connection, run);
        }
        return run;
    }

    @GetMapping("/api/runs/{id}/decisions")
    List<Decision> decisions(@PathVariable("id") UUID id) {
        return store.apply(false, flow -> flow.decisions(id));
    }

    @ExceptionHandler(GitHubDraftPublisher.Rejection.class)
    ResponseEntity<Map<String, String>> githubRejected(GitHubDraftPublisher.Rejection error) {
        return error(HttpStatus.CONFLICT, error.getMessage());
    }

    @ExceptionHandler(GitHubDraftPublisher.RemoteFailure.class)
    ResponseEntity<Map<String, String>> githubUnavailable(GitHubDraftPublisher.RemoteFailure error) {
        return error(HttpStatus.BAD_GATEWAY, error.getMessage());
    }

    @ExceptionHandler(Conflict.class)
    ResponseEntity<Map<String, String>> conflict(Conflict error) {
        return error(HttpStatus.CONFLICT, error.getMessage());
    }

    @ExceptionHandler(NotFound.class)
    ResponseEntity<Map<String, String>> notFound(NotFound error) {
        return error(HttpStatus.NOT_FOUND, error.getMessage());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<Map<String, String>> invalid(IllegalArgumentException error) {
        return error(HttpStatus.BAD_REQUEST, error.getMessage());
    }

    private static ResponseEntity<Map<String, String>> error(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(Map.of("error", message));
    }

    private static void validateProcess(String process) {
        if (process == null || !process.matches("[a-z][a-z0-9-]{0,63}")) {
            throw new IllegalArgumentException("Invalid process name");
        }
    }

    private static void checkRevision(int revision) {
        if (revision < 1) {
            throw new IllegalArgumentException("Revision must be positive");
        }
    }

    private static String validateRequest(String request) {
        if (request == null || request.isBlank() || request.length() > 16000) {
            throw new IllegalArgumentException("Request must contain 1–16000 characters");
        }
        return request;
    }
}
