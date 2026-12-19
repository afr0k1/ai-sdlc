package dev.devflow.process;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
