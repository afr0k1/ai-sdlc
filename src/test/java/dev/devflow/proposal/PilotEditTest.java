package dev.devflow.proposal;

import org.junit.jupiter.api.Test;

import static dev.devflow.proposal.PilotEdit.*;
import static org.junit.jupiter.api.Assertions.*;

class PilotEditTest {
    private static final String COMMIT = "a".repeat(40);
    private static final String SOURCE =
            "                .filter(order -> currentCustomerId.equals(order.customerId()))\n"
            + "                .filter(order -> status.isEmpty() || order.status() == status.get())\n"
            + "                .toList();\n";

    @Test
    void rendersOnlyTheAllowlistedComparator() {
        for (Direction direction : Direction.values()) {
            String comparator = direction == Direction.ASC
                    ? "java.util.Comparator.comparing(Order::id)"
                    : "java.util.Comparator.comparing(Order::id).reversed()";
            assertEquals(SOURCE.replace("                .toList();",
                            "                .sorted(" + comparator + ")\n                .toList();"),
                    render(SOURCE, COMMIT, new Proposal(COMMIT, direction)));
        }
    }

    @Test
    void refusesStaleProposalsAndChangedOrAmbiguousSource() {
        var proposal = new Proposal(COMMIT, Direction.ASC);
        assertThrows(IllegalArgumentException.class, () -> render(SOURCE, "b".repeat(40), proposal));
        assertThrows(IllegalArgumentException.class, () -> render(".toList();", COMMIT, proposal));
        assertThrows(IllegalArgumentException.class, () -> render(SOURCE + SOURCE, COMMIT, proposal));
    }
}
