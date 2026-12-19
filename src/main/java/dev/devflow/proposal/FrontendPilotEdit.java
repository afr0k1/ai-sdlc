package dev.devflow.proposal;

/** Renders just one fixed ARIA role edit in the reviewed OrderView empty-state branch. */
public final class FrontendPilotEdit {
    private static final String ANCHOR =
            "  if (view.emptyMessage !== null) {\n"
            + "    const message = document.createElement(\"p\");\n"
            + "    message.textContent = view.emptyMessage;\n"
            + "    container.replaceChildren(message);\n"
            + "    return;\n"
            + "  }\n";
    private static final String TEXT_LINE = "    message.textContent = view.emptyMessage;";

    private FrontendPilotEdit() {}

    public enum Role { STATUS, ALERT }

    public record Proposal(String baseCommit, Role role) {
        public Proposal {
            baseCommit = PilotEdit.normalizeCommit(baseCommit);
            if (role == null) {
                throw new IllegalArgumentException("Expected an empty-state announcement role");
            }
        }
    }

    public static String render(String source, String expectedBase, Proposal proposal) {
        if (proposal == null || !PilotEdit.normalizeCommit(expectedBase).equals(proposal.baseCommit())) {
            throw new IllegalArgumentException("Frontend proposal belongs to a different base commit");
        }
        if (source == null || source.length() > 25_000) {
            throw new IllegalArgumentException("Expected the bounded order-view source");
        }
        int offset = source.indexOf(ANCHOR);
        if (offset < 0 || source.indexOf(ANCHOR, offset + 1) >= 0) {
            throw new IllegalArgumentException("Expected exactly one order-view empty-state insertion point");
        }

        int insertion = offset + ANCHOR.indexOf(TEXT_LINE);
        String role = switch (proposal.role()) {
            case STATUS -> "status";
            case ALERT -> "alert";
        };
        return source.substring(0, insertion) + "    message.setAttribute(\"role\", \"" + role + "\");\n"
                + source.substring(insertion);
    }
}
