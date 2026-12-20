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

/** Exercises the real Spring AI adapters against a local compatible model API fixture. */
class RagAnalystTest {
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void retrievesOrderNotesAndAssignsCriterionIds() throws IOException {
        var result = collect(List.of(
                criterion("Только свои", "orders/access", "orders/api", "orders/access"),
                criterion("Фильтр заказов", "request")), List.of("Какие статусы?"));

        assertEquals(new DeliveryWorkflow.Spec("Фильтр", List.of(
                new DeliveryWorkflow.Criterion("AC-1", "Только свои", List.of("orders/access", "orders/api")),
                new DeliveryWorkflow.Criterion("AC-2", "Фильтр заказов", List.of("request"))),
                List.of("Какие статусы?")), result.spec());
        assertTrue(result.prompt().contains("orders/api"));
        assertTrue(result.prompt().contains("orders/access"));
        assertFalse(result.prompt().contains("catalog/search"));
        assertFalse(result.prompt().contains("profile/language"));
    }

    @Test
    void dropsUnsupportedCriteriaAndRequiresClarification() throws IOException {
        var result = collect(List.of(
                criterion("Посторонний источник", "catalog/search"),
                criterion("Выдуманный источник среди допустимых", "orders/api", "orders/nonexistent"),
                criterion("Неверный регистр", "ORDERS/API"),
                criterion("Пустая ссылка", "orders/access", " "),
                criterion("Пустой список"),
                Map.of("text", "Нет поля с источниками"),
                criterion("Разрешённый источник", "orders/api")), List.of());

        assertEquals(List.of(new DeliveryWorkflow.Criterion("AC-1", "Разрешённый источник",
                List.of("orders/api"))), result.spec().criteria());
        assertFalse(result.spec().questions().isEmpty(),
                "Dropped criteria must prevent the draft from advancing to approval");
        assertFalse(result.prompt().contains("catalog/search"));
    }

    private record Result(DeliveryWorkflow.Spec spec, String prompt) {}

    private static Map<String, Object> criterion(String text, String... sourceIds) {
        return Map.of("text", text, "sourceIds", List.of(sourceIds));
    }

    private Result collect(List<Map<String, Object>> criteria, List<String> questions) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var prompt = new AtomicReference<String>();
        server.createContext("/v1/embeddings", exchange -> {
            var inputs = json.readTree(exchange.getRequestBody()).get("input");
            var vectors = new ArrayList<List<Double>>();
            for (var input : inputs) {
                vectors.add(input.asString().contains("заказ") ? List.of(1.0, 0.0) : List.of(0.0, 1.0));
            }
            var data = java.util.stream.IntStream.range(0, vectors.size())
                    .mapToObj(index -> Map.of("index", index, "embedding", vectors.get(index))).toList();
            reply(exchange, Map.of("data", data));
        });
        String draft = json.writeValueAsString(Map.of("goal", "Фильтр", "criteria", criteria, "questions", questions));
        server.createContext("/v1/chat/completions", exchange -> {
            prompt.set(json.readTree(exchange.getRequestBody()).get("messages").toString());
            reply(exchange, Map.of("choices", java.util.List.of(
                    Map.of("message", Map.of("role", "assistant", "content", draft)))));
        });
        server.start();
        try (var context = SpringApplication.run(DevFlowApplication.class,
                "--devflow.models.provider=openai-compatible", "--DEVFLOW_MODEL_API_KEY=fixture-key",
                "--devflow.models.chat-model=test-chat", "--devflow.models.embedding-model=test-embed",
                "--devflow.models.base-url=http://127.0.0.1:" + server.getAddress().getPort() + "/v1")) {
            var agent = new RagAnalyst(context.getBean(ChatModel.class),
                    context.getBean(EmbeddingModel.class), line -> {});
            return new Result(agent.collect("Фильтр заказов"), prompt.get());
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
