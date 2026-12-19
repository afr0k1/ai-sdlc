package dev.devflow;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.boot.SpringApplication;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

/** Exercises the real Spring AI adapters against a local Ollama protocol fixture. */
class RagAnalystTest {
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void retrievesOrderNotesAndConvertsTheModelResponse() throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var prompt = new AtomicReference<String>();
        server.createContext("/api/embed", exchange -> {
            var inputs = json.readTree(exchange.getRequestBody()).get("input");
            var vectors = new ArrayList<List<Double>>();
            for (var input : inputs) {
                vectors.add(input.asString().contains("заказ") ? List.of(1.0, 0.0) : List.of(0.0, 1.0));
            }
            reply(exchange, Map.of("model", "bge-m3", "embeddings", vectors));
        });
        var expected = new DeliveryWorkflow.Spec("Фильтр", List.of("Только свои"), List.of("Какие статусы?"));
        server.createContext("/api/chat", exchange -> {
            prompt.set(json.readTree(exchange.getRequestBody()).get("messages").toString());
            reply(exchange, Map.of("model", "qwen2.5:7b", "done", true, "done_reason", "stop",
                    "message", Map.of("role", "assistant", "content", json.writeValueAsString(expected))));
        });
        server.start();
        try (var context = SpringApplication.run(DevFlowApplication.class,
                "--spring.ai.ollama.base-url=http://127.0.0.1:" + server.getAddress().getPort())) {
            var agent = new RagAnalyst(context.getBean(ChatModel.class),
                    context.getBean(EmbeddingModel.class), line -> {});
            assertEquals(expected, agent.collect("Фильтр заказов"));
            assertTrue(prompt.get().contains("orders/api"));
            assertTrue(prompt.get().contains("orders/access"));
            assertFalse(prompt.get().contains("catalog/search"));
            assertFalse(prompt.get().contains("profile/language"));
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
