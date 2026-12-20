package dev.devflow;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ExtendWith(OutputCaptureExtension.class)
class DevFlowProfilesTest {
    @ParameterizedTest
    @ValueSource(strings = {"backend", "frontend", "fullstack"})
    void runsOnlyTheSelectedDemo(String profile, CapturedOutput output) {
        try (var context = SpringApplication.run(DevFlowApplication.class, "--spring.profiles.active=" + profile)) {
            assertThat(context.getEnvironment().getActiveProfiles()).containsExactly(profile);
            assertThat(output.getAll()).contains("READY_FOR_REVIEW");
            if (profile.equals("frontend")) assertThat(output.getAll()).doesNotContain("orders-api/");
            else assertThat(output.getAll()).contains("orders-api/");
            if (profile.equals("backend")) assertThat(output.getAll()).doesNotContain("orders-ui/");
            else assertThat(output.getAll()).contains("orders-ui/");
        }
    }

    @Test
    void rejectsConflictingDemoProfiles() {
        assertThatThrownBy(() -> SpringApplication.run(DevFlowApplication.class,
                "--spring.profiles.active=backend,frontend"))
                .hasStackTraceContaining("Select only one DevFlow demo profile");
    }

    @Test
    void rejectsOldScopeInsteadOfSilentlyRunningFullstack() {
        assertThatThrownBy(() -> SpringApplication.run(DevFlowApplication.class, "--scope=backend"))
                .hasStackTraceContaining("--scope was replaced by");
    }

    @Test
    void readsModelDefaultsAndAnExternalOverride(@TempDir Path temp, CapturedOutput output) throws IOException {
        var override = Files.writeString(temp.resolve("models.properties"),
                "spring.ai.ollama.chat.model=local-test-model\n");
        try (var context = SpringApplication.run(DevFlowApplication.class,
                "--spring.config.additional-location=" + override.toUri())) {
            var env = context.getEnvironment();
            assertThat(env.getProperty("spring.ai.model.chat")).isEqualTo("ollama");
            assertThat(env.getProperty("spring.ai.model.embedding")).isEqualTo("ollama");
            assertThat(env.getProperty("spring.ai.ollama.chat.model")).isEqualTo("local-test-model");
            assertThat(env.getProperty("spring.ai.ollama.embedding.model")).isEqualTo("bge-m3");
            assertThat(output.getAll()).contains("orders-api/", "orders-ui/");
        }
    }
}
