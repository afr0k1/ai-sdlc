package dev.devflow.proposal;

import java.util.Locale;

/** The pilot can render one reviewed edit, not execute model-produced code. */
public final class PilotEdit {
    private PilotEdit() {}

    public enum Direction { ASC, DESC }

    public record Proposal(String baseCommit, Direction direction) {
        public Proposal {
            baseCommit = normalizeCommit(baseCommit);
            if (direction == null) {
                throw new IllegalArgumentException("Expected an order-ID sort direction");
            }
        }
    }

    private static final String ANCHOR =
            "                .filter(order -> status.isEmpty() || order.status() == status.get())\n"
            + "                .toList();\n";

    public static String normalizeCommit(String value) {
        if (value == null || !value.matches("(?i)[a-f0-9]{40}(?:[a-f0-9]{24})?")) {
            throw new IllegalArgumentException("Expected a complete Git commit SHA");
        }
        return value.toLowerCase(Locale.ROOT);
    }

    public static String render(String source, String expectedBase, Proposal proposal) {
        if (proposal == null || !normalizeCommit(expectedBase).equals(proposal.baseCommit())) {
            throw new IllegalArgumentException("Proposal belongs to a different base commit");
        }
        if (source == null || source.length() > 25_000) {
            throw new IllegalArgumentException("Expected the bounded order-filter source");
        }
        String anchor = ANCHOR;
        // Exact reviewed fixture format only; if the shape changes, do not synthesize arbitrary code.
        int offset = source.indexOf(anchor);
        if (offset < 0 || source.indexOf(anchor, offset + anchor.length()) >= 0) {
            throw new IllegalArgumentException("Expected exactly one order-filter insertion point");
        }
        int insertion = source.indexOf("                .toList();", offset);
        if (insertion < 0 || insertion >= offset + anchor.length()) {
            throw new IllegalStateException("Insertion point is inconsistent");
        }
        String comparator = proposal.direction() == Direction.ASC
                ? "java.util.Comparator.comparing(Order::id)"
                : "java.util.Comparator.comparing(Order::id).reversed()";
        return source.substring(0, insertion) + "                .sorted(" + comparator + ")\n"
                + source.substring(insertion);
    }
}
