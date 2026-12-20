package dev.devflow.proposal;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.boot.SpringApplication;
import tools.jackson.databind.json.JsonMapper;

import dev.devflow.DevFlowApplication;

import static org.junit.jupiter.api.Assertions.*;

/** Exercises the real Spring AI adapter against a local compatible model API fixture. */
class PilotDeveloperTest {
    private static final String COMMIT = "0123456789abcdef0123456789abcdef01234567";
    private static final String SOURCE = "class OrderFilter { /* CURRENT_FILTER_SOURCE */ }";
    private final JsonMapper json = JsonMapper.builder().build();

    @ParameterizedTest
    @EnumSource(PilotEdit.Direction.class)
    void decodesModelDirectionAndBindsBaseCommitInHostCode(PilotEdit.Direction direction) throws IOException {
        String requirement = direction == PilotEdit.Direction.ASC
                ? "Sort the filtered order IDs in ascending order."
                : "Sort the filtered order IDs in descending order.";
        var expected = new PilotEdit.Proposal(COMMIT, direction);
        String prompt = runModel(json.writeValueAsString(Map.of("direction", direction)),
                developer -> assertEquals(expected, developer.propose(COMMIT, SOURCE, requirement)));
        assertNotNull(prompt);
        assertFalse(prompt.contains(COMMIT), "The commit stays in host code, not in the model prompt");
        assertTrue(prompt.contains(SOURCE), "Expected the current source in the prompt");
        assertTrue(prompt.contains(requirement), "Expected the operator requirement in the prompt");
    }

    @Test
    void refusesToGuessIfModelDeclinesTheProposal() throws IOException {
        String prompt = runModel("{\"direction\":null}", developer -> assertThrows(IllegalArgumentException.class,
                () -> developer.propose(COMMIT, SOURCE, "Sort somehow.")));
        assertNotNull(prompt, "The refusal must come from the model response");
    }

    private String runModel(String proposedJson, Consumer<PilotDeveloper> assertions) throws IOException {
        var prompt = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            prompt.set(json.readTree(exchange.getRequestBody()).get("messages").toString());
            reply(exchange, Map.of("choices", java.util.List.of(
                    Map.of("message", Map.of("role", "assistant", "content", proposedJson)))));
        });
        server.start();
        try (var context = SpringApplication.run(DevFlowApplication.class,
                "--devflow.models.provider=openai-compatible", "--DEVFLOW_MODEL_API_KEY=fixture-key",
                "--devflow.models.chat-model=test-chat", "--devflow.models.embedding-model=test-embed",
                "--devflow.models.base-url=http://127.0.0.1:" + server.getAddress().getPort() + "/v1")) {
            assertions.accept(new PilotDeveloper(context.getBean(ChatModel.class)));
            return prompt.get();
        } finally {
            server.stop(0);
        }
    }

    private void reply(HttpExchange exchange, Object body) throws IOException {
        try (exchange) {
            var bytes = json.writeValueAsBytes(body);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
