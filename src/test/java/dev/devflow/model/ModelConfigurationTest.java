package dev.devflow.model;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class ModelConfigurationTest {
    @Test
    void acceptsAnExplicitTlsBaseOrNumericTestLoopback() {
        assertEquals("https://models.example/v1/",
                ModelConfiguration.endpoint("https://models.example/v1").toString());
        assertEquals("http://127.0.0.1:1234/v1/",
                ModelConfiguration.endpoint("http://127.0.0.1:1234/v1").toString());
        for (String endpoint : new String[] {"http://models.example/v1", "http://localhost:1234/v1",
                "https://user:password@models.example/v1", "https://models.example/v1?key=test",
                "https://models.example/v1#extra", "file:///tmp/provider", "http://127.0.0.1/v1"}) {
            assertThrows(IllegalArgumentException.class, () -> ModelConfiguration.endpoint(endpoint));
        }
    }

    @Test
    void routesAnalystIndependentlyAndFallsBackToGeneralModelWhenUnset() throws Exception {
        var provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                var json = JsonMapper.builder().build();
                var model = json.readTree(exchange.getRequestBody()).path("model").asString();
                byte[] response = json.writeValueAsString(Map.of("choices",
                        List.of(Map.of("message", Map.of("content", model)))))
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        provider.start();
        try {
            for (String analyst : List.of("", "specialist")) {
                try (var context = new AnnotationConfigApplicationContext()) {
                    context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                            "devflow.models.provider", "openai-compatible",
                            "devflow.models.base-url", "http://127.0.0.1:" + provider.getAddress().getPort() + "/v1",
                            "devflow.models.chat-model", "developer",
                            "devflow.models.analyst-chat-model", analyst,
                            "devflow.models.embedding-model", "embedding",
                            "DEVFLOW_MODEL_API_KEY", "fixture-key")));
                    context.register(ModelConfiguration.class);
                    context.refresh();
                    var developer = context.getBeanProvider(ChatModel.class).getIfUnique();
                    assertNotNull(developer);
                    assertEquals("developer", developer.call(new Prompt("test")).getResult().getOutput().getText());
                    var selected = context.getBean("analystChatModel", ChatModel.class);
                    assertEquals(analyst.isEmpty() ? "developer" : analyst,
                            selected.call(new Prompt("test")).getResult().getOutput().getText());
                }
            }
        } finally {
            provider.stop(0);
        }
    }

    @Test
    void neverFollowsARedirectWithTheKeyOrPrompt() throws Exception {
        var requests = new AtomicInteger();
        var provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                if ("Bearer fixture-key".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    requests.incrementAndGet();
                }
                exchange.getResponseHeaders().set("Location", "/different-endpoint");
                exchange.sendResponseHeaders(307, -1);
            }
        });
        provider.createContext("/different-endpoint", exchange -> {
            try (exchange) {
                requests.addAndGet(100);
                exchange.sendResponseHeaders(200, -1);
            }
        });
        provider.start();
        try {
            var api = new ModelConfiguration.CompatibleApi(ModelConfiguration.endpoint(
                    "http://127.0.0.1:" + provider.getAddress().getPort() + "/v1"), "fixture-key");
            var error = assertThrows(IllegalStateException.class,
                    () -> api.post("chat/completions", Map.of("model", "fixture")));
            assertEquals("Model provider returned HTTP 307", error.getMessage());
            assertEquals(1, requests.get());
        } finally {
            provider.stop(0);
        }
    }
}
