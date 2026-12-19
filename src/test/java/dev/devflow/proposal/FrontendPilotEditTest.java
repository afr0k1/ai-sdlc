package dev.devflow.proposal;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

import static dev.devflow.proposal.FrontendPilotEdit.Role.*;
import static org.junit.jupiter.api.Assertions.*;

class FrontendPilotEditTest {
    private static final String COMMIT = "a".repeat(40);
    private static final String EMPTY_TEXT_LINE = "    message.textContent = view.emptyMessage;\n";

    @Test
    void insertsOnlyTheChosenRoleAtTheReviewedFixtureAnchor() throws IOException {
        String source = source();
        for (var role : FrontendPilotEdit.Role.values()) {
            String tag = role == STATUS ? "status" : "alert";
            String expected = source.replace(EMPTY_TEXT_LINE,
                    "    message.setAttribute(\"role\", \"" + tag + "\");\n" + EMPTY_TEXT_LINE);
            assertEquals(expected, FrontendPilotEdit.render(source, COMMIT.toUpperCase(java.util.Locale.ROOT),
                    new FrontendPilotEdit.Proposal(COMMIT, role)));
        }
    }

    @Test
    void refusesWrongBaseChangedDuplicateOrPreviouslyRenderedAnchors() throws IOException {
        String source = source();
        var proposal = new FrontendPilotEdit.Proposal(COMMIT, STATUS);
        assertThrows(IllegalArgumentException.class, () -> FrontendPilotEdit.render(source, "b".repeat(40), proposal));
        assertThrows(IllegalArgumentException.class, () -> FrontendPilotEdit.render(source + source, COMMIT, proposal));
        assertThrows(IllegalArgumentException.class, () -> FrontendPilotEdit.render(source.replace(EMPTY_TEXT_LINE,
                "    message.textContent = 'different';\n"), COMMIT, proposal));
        String rendered = FrontendPilotEdit.render(source, COMMIT, proposal);
        assertThrows(IllegalArgumentException.class, () -> FrontendPilotEdit.render(rendered, COMMIT, proposal));
        assertThrows(IllegalArgumentException.class, () -> new FrontendPilotEdit.Proposal(COMMIT, null));
    }

    @Test
    void requiresAnExplicitNumericLoopbackEndpointBeforeBoot() {
        FrontendPilotProposalCli.validateProposalArguments(arguments("http://127.0.0.1:11434"));
        FrontendPilotProposalCli.validateProposalArguments(arguments("http://[::1]:11434"));
        assertThrows(IllegalArgumentException.class,
                () -> FrontendPilotProposalCli.validateProposalArguments(arguments()));
        for (String endpoint : new String[] {
                "http://localhost:11434", "http://127.0.0.1", "https://127.0.0.1:11434",
                "http://192.0.2.1:11434", "http://127.0.0.1:11434/download", "http://127.0.0.1:11434/?a=b",
                "http://username@127.0.0.1:11434",
        }) {
            assertThrows(IllegalArgumentException.class,
                    () -> FrontendPilotProposalCli.validateProposalArguments(arguments(endpoint)));
        }
    }

    private static String source() throws IOException {
        // Git's Windows checkout can use CRLF; the candidate renderer expects the LF Git blob.
        return Files.readString(Path.of("examples/order-view/src/order-view.mjs")).replace("\r\n", "\n");
    }

    private static String[] arguments(String... optionalEndpoint) {
        var args = new java.util.ArrayList<>(java.util.List.of("--frontend-pilot-propose",
                "--base-commit=" + COMMIT, "--source=fixture", "--task=Announce politely", "--out=proposal.json"));
        if (optionalEndpoint.length != 0) {
            args.add("--spring.ai.ollama.base-url=" + optionalEndpoint[0]);
        }
        return args.toArray(String[]::new);
    }
}
