package dev.devflow.model;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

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
