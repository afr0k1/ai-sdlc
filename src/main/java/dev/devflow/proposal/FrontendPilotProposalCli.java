package dev.devflow.proposal;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import org.springframework.ai.chat.model.ChatModel;

import dev.devflow.extension.DevFlowExtension.PilotInput;
import dev.devflow.extension.DevFlowExtension.Stage;
import dev.devflow.extension.ExtensionRegistry;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

public final class FrontendPilotProposalCli {
    public static final String PROPOSE = "--frontend-pilot-propose";
    private static final String RENDER = "--frontend-pilot-render";
    private static final Set<String> PROPOSE_OPTIONS = Set.of("base-commit", "source", "task", "out");

    private FrontendPilotProposalCli() {}

    public static boolean rendering(String[] args) {
        return Arrays.asList(args).contains(RENDER);
    }

    public static boolean proposing(String[] args) {
        return Arrays.asList(args).contains(PROPOSE);
    }

    public static void validateProposalArguments(String[] args) {
        proposalOptions(args);
    }

    public static void propose(String[] args, ExtensionRegistry extensions, Supplier<ChatModel> model) {
        var options = proposalOptions(args);
        try {
            var commit = PilotEdit.normalizeCommit(options.get("base-commit"));
            var input = new PilotInput(options.get("task"), PilotProposalCli.read(options.get("source"), 25_000),
                    extensions.context(Stage.FRONTEND));
            var agent = extensions.frontend();
            var proposal = agent.isEmpty()
                    ? new FrontendPilotDeveloper(model.get()).propose(commit, input.fixtureSource(), input.approvedTask(), input.context())
                    : new FrontendPilotEdit.Proposal(commit, agent.get().propose(input));
            Files.writeString(Path.of(options.get("out")), JsonMapper.builder().build().writeValueAsString(proposal) + "\n",
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        } catch (IOException invalidFile) {
            throw new IllegalArgumentException("Cannot read the fixture or create a new frontend proposal file", invalidFile);
        }
    }

    private static Map<String, String> proposalOptions(String[] args) {
        return PilotProposalCli.readOptions(args, PROPOSE, PROPOSE_OPTIONS);
    }

    public static int render(String[] args) {
        try {
            var options = PilotProposalCli.readOptions(args, RENDER, Set.of("base-commit", "source", "proposal"));
            var json = JsonMapper.builder().build();
            var proposal = json.readValue(PilotProposalCli.read(options.get("proposal"), 4096),
                    FrontendPilotEdit.Proposal.class);
            System.out.print(FrontendPilotEdit.render(PilotProposalCli.read(options.get("source"), 25_000),
                    options.get("base-commit"), proposal));
            return 0;
        } catch (JacksonException invalidData) {
            System.err.println("DevFlow frontend pilot: invalid proposal");
        } catch (IOException invalidFile) {
            System.err.println("DevFlow frontend pilot: could not read an input file as UTF-8");
        } catch (IllegalArgumentException invalid) {
            System.err.println("DevFlow frontend pilot: " + invalid.getMessage());
        }
        return 2;
    }
}
