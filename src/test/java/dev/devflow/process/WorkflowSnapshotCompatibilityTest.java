package dev.devflow.process;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import dev.devflow.DeliveryWorkflow.Criterion;
import dev.devflow.DeliveryWorkflow.Spec;

import static org.junit.jupiter.api.Assertions.*;

class WorkflowSnapshotCompatibilityTest {
    private static final UUID RUN_ID = UUID.fromString("1791576a-7862-4c12-92c7-b761dbf3ee77");
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void readsPreEvidenceSnapshotsWithNoGateFlagOrDecisionCommit() {
        var old = json.readValue("""
                {
                  "templates": {
                    "hotfix:1": {
                      "process": "hotfix",
                      "version": 1,
                      "steps": ["PLAN", "IMPLEMENT", "CI", "REVIEW"]
                    }
                  },
                  "runs": {
                    "1791576a-7862-4c12-92c7-b761dbf3ee77": {
                      "id": "1791576a-7862-4c12-92c7-b761dbf3ee77",
                      "process": "hotfix",
                      "version": 1,
                      "revision": 1,
                      "request": "Fix totals",
                      "status": "SIMULATION_COMPLETE",
                      "executed": ["PLAN", "IMPLEMENT", "CI", "REVIEW"],
                      "requirementsApprovedRevision": null,
                      "reviewApprovedRevision": 1
                    }
                  },
                  "decisions": [{
                    "runId": "1791576a-7862-4c12-92c7-b761dbf3ee77",
                    "revision": 1,
                    "decision": "APPROVE_REVIEW",
                    "operator": "local-operator",
                    "at": "2026-12-19T12:00:00Z"
                  }]
                }
                """, VersionedWorkflow.Snapshot.class);

        var workflow = new VersionedWorkflow(old);
        assertFalse(workflow.show(RUN_ID).evidenceRequired());
        assertFalse(workflow.show(RUN_ID).requirementsDraftRequired());
        assertTrue(workflow.requirementsDraft(RUN_ID).isEmpty());
        assertTrue(old.requirementsDrafts().isEmpty());
        var decision = workflow.decisions(RUN_ID).getFirst();
        assertNull(decision.commit());
        assertEquals(Instant.parse("2026-12-19T12:00:00Z"), decision.at());

        var restored = json.readValue(json.writeValueAsString(old), VersionedWorkflow.Snapshot.class);
        assertEquals(workflow.show(RUN_ID), restored.runs().get(RUN_ID));
        assertEquals(List.of(decision), restored.decisions());
    }

    @Test
    void keepsCurrentEvidenceRequirementThroughSerialization() {
        var snapshot = VersionedWorkflow.Snapshot.empty();
        var workflow = new VersionedWorkflow(snapshot);
        workflow.publish(new VersionedWorkflow.Template("hotfix", 1, List.of(VersionedWorkflow.Step.PLAN,
                VersionedWorkflow.Step.IMPLEMENT, VersionedWorkflow.Step.CI, VersionedWorkflow.Step.REVIEW)));
        var run = workflow.start("hotfix", "Fix totals", true);

        var restored = json.readValue(json.writeValueAsString(snapshot), VersionedWorkflow.Snapshot.class);
        assertTrue(restored.runs().get(run.id()).evidenceRequired());
    }
    @Test
    void restoresDraftsAndRequiresTheCurrentRevisionAfterReload() {
        var snapshot = VersionedWorkflow.Snapshot.empty();
        var workflow = new VersionedWorkflow(snapshot);
        workflow.publish(new VersionedWorkflow.Template("feature", 1, List.of(
                VersionedWorkflow.Step.REQUIREMENTS_APPROVAL, VersionedWorkflow.Step.PLAN,
                VersionedWorkflow.Step.IMPLEMENT, VersionedWorkflow.Step.CI, VersionedWorkflow.Step.REVIEW)));
        var run = workflow.start("feature", "Фильтр заказов", false, true);
        var unresolved = new Spec("Фильтр заказов", List.of(), List.of("Какие статусы входят в фильтр?"));
        workflow.saveRequirementsDraft(run.id(), 1, unresolved);
        workflow.revise(run.id(), 1, "Только оплаченные заказы");
        var ready = new Spec("Фильтр заказов",
                List.of(new Criterion("AC-1", "Отображаются только оплаченные заказы", List.of("request"))),
                List.of());
        var draft = workflow.saveRequirementsDraft(run.id(), 2, ready);

        var restored = json.readValue(json.writeValueAsString(snapshot), VersionedWorkflow.Snapshot.class);
        var resumed = new VersionedWorkflow(restored);
        assertTrue(resumed.show(run.id()).requirementsDraftRequired());
        assertEquals(draft, resumed.requirementsDraft(run.id()).orElseThrow());
        assertEquals(2, restored.requirementsDrafts().size());
        assertTrue(restored.requirementsDrafts().values().stream().anyMatch(old -> old.spec().equals(unresolved)));
        assertThrows(VersionedWorkflow.Conflict.class, () -> resumed.approve(run.id(), 1));
        assertEquals(VersionedWorkflow.Status.WAITING_REVIEW, resumed.approve(run.id(), 2).status());
    }

}
