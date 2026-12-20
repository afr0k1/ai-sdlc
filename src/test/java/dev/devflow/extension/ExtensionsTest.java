package dev.devflow.extension;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.json.JsonMapper;

import dev.devflow.DevFlowApplication;
import dev.devflow.extension.DevFlowExtension.BackendAgent;
import dev.devflow.extension.DevFlowExtension.FrontendAgent;
import dev.devflow.extension.DevFlowExtension.McpContext;
import dev.devflow.extension.DevFlowExtension.PilotInput;
import dev.devflow.extension.DevFlowExtension.SkillContext;
import dev.devflow.extension.DevFlowExtension.Stage;
import dev.devflow.proposal.FrontendPilotEdit;
import dev.devflow.proposal.PilotEdit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class ExtensionsTest {
    private static final String COMMIT = "e".repeat(40);
    private static final String PREFIX = "devflow.extensions.";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void disablingExtensionsIgnoresEvenMissingClasses() {
        var registry = new ExtensionRegistry(new MockEnvironment()
                .withProperty(PREFIX + "mcp-context", "example.Missing@1")
                .withProperty(PREFIX + "backend-agent", "example.Missing@1"));
        assertThat(registry.context(Stage.REQUIREMENTS)).isEmpty();
        assertThat(registry.backend()).isEmpty();
        assertThat(registry.frontend()).isEmpty();
    }

    @Test
    void requiresAnExactVersionAndTheRightRole() {
        var enabled = new MockEnvironment().withProperty(PREFIX + "enabled", "true");
        assertThatThrownBy(() -> new ExtensionRegistry(enabled.withProperty(PREFIX + "mcp-context",
                FixtureMcp.class.getName() + "@2"))).hasMessageContaining("version");
        assertThatThrownBy(() -> new ExtensionRegistry(enabled.withProperty(PREFIX + "mcp-context",
                FixtureSkill.class.getName() + "@1"))).hasMessageContaining("Cannot load trusted extension");
        var registry = new ExtensionRegistry(enabled.withProperty(PREFIX + "mcp-context", descriptor(FixtureMcp.class))
                .withProperty(PREFIX + "skill-context", descriptor(FixtureSkill.class)));
        assertThat(registry.context(Stage.REQUIREMENTS)).extracting(DevFlowExtension.Context::text)
                .containsExactly("MCP fixture at REQUIREMENTS", "Skill fixture at REQUIREMENTS");
    }

    @Test
    void actualCliEntryUsesInjectedTypedAgentsWithoutAModel(@TempDir Path temp) throws Exception {
        var source = Files.writeString(temp.resolve("source.txt"), "Reviewed source");
        for (boolean frontend : new boolean[] {false, true}) {
            var out = temp.resolve(frontend ? "frontend.json" : "backend.json");
            String agent = frontend ? "frontend" : "backend";
            var type = frontend ? FixtureFrontend.class : FixtureBackend.class;
            var app = new SpringApplication(DevFlowApplication.class);
            app.setDefaultProperties(Map.of(PREFIX + "enabled", true, PREFIX + agent + "-agent", descriptor(type)));
            try (var context = app.run(frontend ? "--frontend-pilot-propose" : "--pilot-propose",
                    "--base-commit=" + COMMIT, "--source=" + source, "--task=Approved requirement", "--out=" + out)) {
                assertThat(context.getEnvironment().getProperty("devflow.models.provider")).isEqualTo("none");
            }
            var json = JSON.readTree(Files.readString(out));
            assertThat(json.get("baseCommit").asString()).isEqualTo(COMMIT);
            assertThat(frontend ? json.get("role").asString() : json.get("direction").asString())
                    .isEqualTo(frontend ? "STATUS" : "ASC");
        }
    }

    private static String descriptor(Class<?> type) {
        return type.getName() + "@1";
    }

    public static final class FixtureMcp implements McpContext {
        public String version() { return "1"; }
        public String read(Stage stage) { return "MCP fixture at " + stage; }
    }

    public static final class FixtureSkill implements SkillContext {
        public String version() { return "1"; }
        public String instructions(Stage stage) { return "Skill fixture at " + stage; }
    }

    public static final class FixtureBackend implements BackendAgent {
        public String version() { return "1"; }
        public PilotEdit.Direction propose(PilotInput input) {
            assertThat(input.approvedTask()).isEqualTo("Approved requirement");
            assertThat(input.fixtureSource()).isEqualTo("Reviewed source");
            return PilotEdit.Direction.ASC;
        }
    }

    public static final class FixtureFrontend implements FrontendAgent {
        public String version() { return "1"; }
        public FrontendPilotEdit.Role propose(PilotInput input) {
            assertThat(input.approvedTask()).isEqualTo("Approved requirement");
            assertThat(input.fixtureSource()).isEqualTo("Reviewed source");
            return FrontendPilotEdit.Role.STATUS;
        }
    }
}
