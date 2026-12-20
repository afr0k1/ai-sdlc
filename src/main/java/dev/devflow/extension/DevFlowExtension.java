package dev.devflow.extension;

import java.util.List;

import dev.devflow.proposal.FrontendPilotEdit;
import dev.devflow.proposal.PilotEdit;

/** SPI for trusted, explicitly installed operator adapters. No adapters are bundled. */
public interface DevFlowExtension {
    String version();

    enum Stage { REQUIREMENTS, BACKEND, FRONTEND }

    record Context(String kind, String version, String text) {}

    /** Only the fixed fixture and approved requirements are sent to a custom executor. */
    record PilotInput(String approvedTask, String fixtureSource, List<Context> context) {
        public PilotInput {
            if (approvedTask == null || approvedTask.isBlank() || approvedTask.length() > 4_000
                    || fixtureSource == null || fixtureSource.isBlank() || fixtureSource.length() > 25_000) {
                throw new IllegalArgumentException("Invalid bounded pilot inputs");
            }
            context = List.copyOf(context);
        }
    }

    /** Supplies reference text; DevFlow does not expose arbitrary discovered tools to the model. */
    interface McpContext extends DevFlowExtension {
        String read(Stage stage);
    }

    /** Supplies reviewed instructions, not executable scripts or permissions. */
    interface SkillContext extends DevFlowExtension {
        String instructions(Stage stage);
    }

    interface BackendAgent extends DevFlowExtension {
        PilotEdit.Direction propose(PilotInput input);
    }

    interface FrontendAgent extends DevFlowExtension {
        FrontendPilotEdit.Role propose(PilotInput input);
    }
}
