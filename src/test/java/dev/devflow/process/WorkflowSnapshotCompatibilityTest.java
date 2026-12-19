package dev.devflow.process;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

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
}
