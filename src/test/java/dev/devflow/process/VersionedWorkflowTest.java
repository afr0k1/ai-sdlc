package dev.devflow.process;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.devflow.DeliveryWorkflow.Criterion;
import dev.devflow.DeliveryWorkflow.Spec;

import static dev.devflow.process.VersionedWorkflow.*;
import static dev.devflow.process.VersionedWorkflow.Status.*;
import static dev.devflow.process.VersionedWorkflow.Step.*;
import static org.junit.jupiter.api.Assertions.*;

class VersionedWorkflowTest {
    private static final List<Step> FEATURE = List.of(REQUIREMENTS_APPROVAL, PLAN, IMPLEMENT, CI, REVIEW);
    private static final List<Step> HOTFIX = List.of(PLAN, IMPLEMENT, CI, REVIEW);
    private static final Template FEATURE_V1 = new Template("feature", 1, FEATURE);

    @Test
    void publishesOnlyAgainstTheCurrentVersionAndDoesNotSwitchActiveRuns() {
        var workflow = new VersionedWorkflow(Snapshot.empty());
        workflow.publish(FEATURE_V1);
        var original = workflow.start("feature", "Original");
        var addedUx = List.of(REQUIREMENTS_APPROVAL, PLAN, IMPLEMENT, UX_CHECK, CI, REVIEW);
        assertThrows(Conflict.class, () -> workflow.publishNext("feature", 1, FEATURE));
        assertEquals(2, workflow.publishNext("feature", 1, addedUx).version());
        assertThrows(Conflict.class, () -> workflow.publishNext("feature", 1, FEATURE));
        assertEquals(List.of(2, 1), workflow.templateVersions("feature", 10).stream().map(Template::version).toList());
        assertThrows(NotFound.class, () -> workflow.templateVersions("not-published", 10));

        var next = workflow.start("feature", "New");
        assertEquals(1, workflow.approve(original.id(), 1).version());
        assertFalse(workflow.show(original.id()).executed().contains(UX_CHECK));
        assertEquals(2, workflow.approve(next.id(), 1).version());
        assertTrue(workflow.show(next.id()).executed().contains(UX_CHECK));
    }

    @Test
    void listsOnlyLatestTemplateVersionsAndBoundsRuns() {
        var workflow = new VersionedWorkflow(Snapshot.empty());
        workflow.publish(FEATURE_V1);
        workflow.publish(new Template("feature", 2, FEATURE));
        workflow.publish(new Template("hotfix", 1, HOTFIX));

        assertEquals(List.of("feature", "hotfix"), workflow.latestTemplates(100).stream().map(Template::process).toList());
        assertEquals(2, workflow.latestTemplates(1).getFirst().version());
        workflow.start("hotfix", "One");
        var feature = workflow.start("feature", "Two");
        assertEquals(List.of(feature), workflow.runs(1));
    }

    @Test
    void rejectsUnsafeOrderAndMissingGates() {
        assertThrows(IllegalArgumentException.class,
                () -> new Template("feature", 1, HOTFIX));
        assertThrows(IllegalArgumentException.class,
                () -> new Template("hotfix", 1, List.of(PLAN, IMPLEMENT, REVIEW)));
        assertThrows(IllegalArgumentException.class,
                () -> new Template("hotfix", 1, List.of(PLAN, IMPLEMENT, REVIEW, CI)));
        assertThrows(IllegalArgumentException.class,
                () -> new Template("hotfix", 1, List.of(PLAN, IMPLEMENT, CI, CI, REVIEW)));
    }

    @Test
    void publishedVersionsCannotBeReplaced() {
        var workflow = new VersionedWorkflow(Snapshot.empty());
        var steps = new ArrayList<>(FEATURE);
        var original = new Template("feature", 1, steps);
        steps.clear();
        assertEquals(FEATURE, original.steps());
        workflow.publish(original);
        assertEquals(original, workflow.publish(FEATURE_V1));
        assertThrows(IllegalArgumentException.class, () -> workflow.publish(
                new Template("feature", 1, List.of(REQUIREMENTS_APPROVAL, PLAN, IMPLEMENT, UX_CHECK, CI, REVIEW))));
        assertThrows(IllegalArgumentException.class,
                () -> workflow.publish(new Template("feature", 3, FEATURE)));
    }

    @Test
    void editingAnApprovedRevisionClearsApprovalAndBlocksStaleReview() {
        var workflow = new VersionedWorkflow(Snapshot.empty());
        workflow.publish(FEATURE_V1);
        var run = workflow.start("feature", "Original");
        assertThrows(IllegalArgumentException.class, () -> workflow.review(run.id(), 1));
        assertEquals(WAITING_REVIEW, workflow.approve(run.id(), 1).status());
        var edited = workflow.revise(run.id(), 1, "Changed");
        assertEquals(WAITING_REQUIREMENTS, edited.status());
        assertNull(edited.requirementsApprovedRevision());
        assertTrue(edited.executed().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> workflow.review(run.id(), 1));
        assertEquals(edited, workflow.show(run.id()));
        workflow.approve(run.id(), 2);
        var completed = workflow.review(run.id(), 2);
        assertEquals(SIMULATION_COMPLETE, completed.status());
        assertEquals(2, completed.reviewApprovedRevision());
        assertThrows(IllegalArgumentException.class, () -> workflow.revise(run.id(), 2, "Third"));
    }

    @Test
    void optsIntoDraftsOnlyWithAnApprovalStepWithoutChangingLegacyRuns() {
        var workflow = new VersionedWorkflow(Snapshot.empty());
        workflow.publish(new Template("hotfix", 1, HOTFIX));
        assertThrows(Conflict.class, () -> workflow.start("hotfix", "Require analysis", false, true));
        assertTrue(workflow.runs(100).isEmpty());

        var legacy = workflow.start("hotfix", "Legacy");
        assertFalse(legacy.requirementsDraftRequired());
        assertEquals(WAITING_REVIEW, legacy.status());

        workflow.publish(new Template("hotfix", 2, FEATURE));
        var flagged = workflow.start("hotfix", "Opted in", false, true);
        assertTrue(flagged.requirementsDraftRequired());
        assertEquals(WAITING_REQUIREMENTS, flagged.status());

        var ordinaryFeature = workflow.start("hotfix", "Gate only");
        assertThrows(Conflict.class, () -> workflow.saveRequirementsDraft(ordinaryFeature.id(), 1, readySpec()));
        assertEquals(WAITING_REVIEW, workflow.approve(ordinaryFeature.id(), 1).status());
    }

    @Test
    void blocksRequirementsApprovalUntilTheDraftExistsAndHasNoOpenQuestions() {
        var workflow = new VersionedWorkflow(Snapshot.empty());
        workflow.publish(FEATURE_V1);
        var run = workflow.start("feature", "Filter orders", true, true);
        var when = java.time.Instant.parse("2026-12-19T13:00:00Z");
        assertTrue(workflow.requirementsDraft(run.id()).isEmpty());
        assertThrows(Conflict.class, () -> workflow.decide(run.id(), 1, DecisionKind.APPROVE_REQUIREMENTS, "tester", when));
        assertTrue(workflow.decisions(run.id()).isEmpty());

        var uncertain = new Spec("Filter orders", readySpec().criteria(), List.of("Include cancelled orders?"));
        var draft = workflow.saveRequirementsDraft(run.id(), 1, uncertain);
        assertEquals(uncertain, draft.spec());
        assertThrows(Conflict.class, () -> workflow.approve(run.id(), 1));

        var next = workflow.revise(run.id(), 1, "Exclude cancelled orders");
        assertTrue(next.requirementsDraftRequired());
        assertTrue(next.evidenceRequired());
        assertTrue(workflow.requirementsDraft(run.id()).isEmpty());
        assertThrows(Conflict.class, () -> workflow.saveRequirementsDraft(run.id(), 1, readySpec()));
        assertThrows(Conflict.class, () -> workflow.approve(run.id(), 2));

        workflow.saveRequirementsDraft(run.id(), 2, readySpec());
        var approved = workflow.decide(run.id(), 2, DecisionKind.APPROVE_REQUIREMENTS, "tester", when);
        assertEquals(WAITING_REVIEW, approved.status());
        assertTrue(approved.requirementsDraftRequired());
        assertEquals(readySpec(), workflow.requirementsDraft(run.id()).orElseThrow().spec());
        assertThrows(Conflict.class, () -> workflow.saveRequirementsDraft(run.id(), 2, readySpec()));
        assertThrows(Conflict.class, () -> workflow.review(run.id(), 2));
        var complete = workflow.decide(run.id(), 2, DecisionKind.APPROVE_REVIEW, "tester", when, "a".repeat(40));
        assertEquals(SIMULATION_COMPLETE, complete.status());
        assertTrue(complete.requirementsDraftRequired());
    }

    @Test
    void immutableDraftSupportsExactRetryAndDoesNotCarryOverAfterApprovalAndRevision() {
        var workflow = new VersionedWorkflow(Snapshot.empty());
        workflow.publish(FEATURE_V1);
        var first = workflow.start("feature", "First run", false, true);
        var second = workflow.start("feature", "Second run", false, true);
        var initiallyEditable = new ArrayList<>(readySpec().criteria());
        var spec = new Spec("Filter orders", initiallyEditable, List.of());
        var draft = workflow.saveRequirementsDraft(first.id(), 1, spec);
        initiallyEditable.clear();

        assertEquals(1, draft.spec().criteria().size());
        assertSame(draft, workflow.saveRequirementsDraft(first.id(), 1, readySpec()));
        assertThrows(Conflict.class, () -> workflow.saveRequirementsDraft(first.id(), 1,
                new Spec("Changed", readySpec().criteria(), List.of())));
        assertTrue(workflow.requirementsDraft(second.id()).isEmpty());

        workflow.approve(first.id(), 1);
        var revised = workflow.revise(first.id(), 1, "Changed revision");
        assertTrue(revised.requirementsDraftRequired());
        assertNull(revised.requirementsApprovedRevision());
        assertTrue(workflow.requirementsDraft(first.id()).isEmpty());
        assertThrows(Conflict.class, () -> workflow.approve(first.id(), 2));
    }

    private static Spec readySpec() {
        return new Spec("Filter orders", List.of(new Criterion("AC-1", "Return only the current customer's orders",
                List.of("request"))), List.of());
    }

    @Test
    void storesThePinnedVersionAndUnicodeRequestAcrossStoreInstances(@TempDir java.nio.file.Path dir)
            throws Exception {
        var original = new FileWorkflowStore(dir);
        original.apply(true, workflow -> workflow.publish(FEATURE_V1));
        var request = "Изменить фильтр\nс пробелами и знаком =";
        var run = original.apply(true, workflow -> workflow.start("feature", request));
        var restarted = new FileWorkflowStore(dir);
        restarted.apply(true, workflow -> workflow.publish(
                new Template("feature", 2, List.of(REQUIREMENTS_APPROVAL, PLAN, IMPLEMENT, UX_CHECK, CI, REVIEW))));
        assertEquals(run, restarted.apply(false, workflow -> workflow.show(run.id())));
        assertEquals(request, run.request());
        assertEquals(2, restarted.apply(true, workflow -> workflow.start("feature", request)).version());
    }
}
