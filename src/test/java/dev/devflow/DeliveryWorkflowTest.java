package dev.devflow;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static dev.devflow.DeliveryWorkflow.*;
import static dev.devflow.DeliveryWorkflow.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class DeliveryWorkflowTest {
    private final Spec spec = new Spec("Заказы",
            List.of(new Criterion("AC-1", "Доступны только свои заказы", List.of("orders/access"))), List.of());
    private final Check ok = (s, p, patches) -> new Report(true, "ok");
    private final Developer unexpected = (s, p, previous, feedback) -> fail("Unexpected developer");

    @Test
    void openQuestionsBlockApprovalAndDevelopment() {
        var flow = new DeliveryWorkflow(task -> new Spec(task, List.of(), List.of("Кому доступно?")),
                s -> fail(), unexpected, unexpected, ok, ok);
        assertEquals(NEEDS_INPUT, flow.run("Фильтр", s -> fail(), line -> {}));
    }

    @Test
    void approvalIsRequiredBeforePlanning() {
        var flow = new DeliveryWorkflow(task -> spec, s -> fail(), unexpected, unexpected, ok, ok);
        assertEquals(WAITING_APPROVAL, flow.run("Фильтр", s -> false, line -> {}));
    }

    @ParameterizedTest
    @EnumSource(Scope.class)
    void routesWorkAndRetriesFailedTest(Scope scope) {
        var trace = new ArrayList<String>();
        var status = DevFlowApplication.demo(scope).run("Фильтр", s -> true, trace::add);
        assertEquals(READY_FOR_REVIEW, status);
        assertEquals(scope != Scope.FRONTEND, trace.stream().anyMatch(l -> l.startsWith("BACKEND")));
        assertEquals(scope != Scope.BACKEND, trace.stream().anyMatch(l -> l.startsWith("FRONTEND")));
        assertEquals(2, trace.stream().filter(l -> l.startsWith("QA")).count());
        assertEquals(1, trace.stream().filter(l -> l.startsWith("Ревью")).count());
    }

    @Test
    void reviewFeedbackReturnsToDeveloperAndTestsRunAgain() {
        var tests = new AtomicInteger();
        var flow = new DeliveryWorkflow(t -> spec, s -> new Plan(Scope.BACKEND, "API"),
                (s, p, previous, feedback) -> {
                    if (previous == null) return new Patch("v1");
                    assertEquals("v1", previous.reference());
                    assertEquals("Нет проверки прав", feedback);
                    return new Patch("v2");
                }, unexpected,
                (s, p, changes) -> new Report(true, "QA " + tests.incrementAndGet()),
                (s, p, changes) -> changes.get(Scope.BACKEND).reference().equals("v1")
                        ? new Report(false, "Нет проверки прав") : new Report(true, "ok"));
        assertEquals(READY_FOR_REVIEW, flow.run("Фильтр", s -> true, line -> {}));
        assertEquals(2, tests.get());
    }

    @Test
    void persistentFailureStopsAfterTwoFixesWithoutReview() {
        var attempts = new AtomicInteger();
        var flow = new DeliveryWorkflow(t -> spec, s -> new Plan(Scope.FRONTEND, "UI"),
                unexpected, (s, p, previous, feedback) -> new Patch("v" + attempts.incrementAndGet()),
                (s, p, changes) -> new Report(false, "Ошибка"), (s, p, changes) -> fail());
        assertEquals(BLOCKED, flow.run("Фильтр", s -> true, line -> {}));
        assertEquals(3, attempts.get());
    }

    @Test
    void rejectsDuplicateCriterionIdsAndUnsourcedCriteria() {
        var criterion = new Criterion("AC-1", "Только свои", List.of("orders/access"));
        assertThrows(IllegalArgumentException.class, () -> new Spec("Фильтр", List.of(criterion, criterion), List.of()));
        assertThrows(IllegalArgumentException.class, () -> new Criterion("AC-2", "Все статусы", List.of()));
    }

    @Test
    void rejectsSpecWithoutCriteriaOrQuestions() {
        assertThrows(IllegalArgumentException.class, () -> new Spec("Фильтр", List.of(), List.of()));
    }
}
