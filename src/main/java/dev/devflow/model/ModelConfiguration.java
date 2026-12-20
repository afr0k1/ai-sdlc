package dev.devflow.model;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "devflow.models.provider", havingValue = "openai-compatible")
class ModelConfiguration {
    @Bean
    CompatibleApi modelApi(Environment env) {
        return new CompatibleApi(endpoint(required(env, "devflow.models.base-url")),
                required(env, "DEVFLOW_MODEL_API_KEY"));
    }

    @Bean
    @Primary
    ChatModel configuredChatModel(CompatibleApi api, Environment env) {
        return chatModel(api, required(env, "devflow.models.chat-model"));
    }

    @Bean
    ChatModel analystChatModel(CompatibleApi api, Environment env) {
        String property = "devflow.models.analyst-chat-model";
        String override = env.getProperty(property, "");
        return chatModel(api, override.isEmpty()
                ? required(env, "devflow.models.chat-model") : required(env, property));
    }

    private static ChatModel chatModel(CompatibleApi api, String model) {
        return prompt -> {
            var messages = prompt.getInstructions().stream().map(message -> {
                String role = message.getMessageType().getValue();
                if (!Set.of("system", "user", "assistant").contains(role)) {
                    throw new IllegalArgumentException("Only plain text chat messages are supported");
                }
                return Map.of("role", role, "content", message.getText());
            }).toList();
            var content = api.post("chat/completions", Map.of("model", model, "messages", messages))
                    .path("choices").path(0).path("message").path("content");
            if (!content.isTextual() || content.asString().isBlank()) {
                throw new IllegalStateException("Model provider returned no text");
            }
            return new ChatResponse(List.of(new Generation(new AssistantMessage(content.asString()))));
        };
    }

    @Bean
    EmbeddingModel configuredEmbeddingModel(CompatibleApi api, Environment env) {
        String model = required(env, "devflow.models.embedding-model");
        return new EmbeddingModel() {
            @Override
            public float[] embed(Document document) {
                return embed(document.getText());
            }

            @Override
            public EmbeddingResponse call(EmbeddingRequest request) {
                int count = request.getInstructions().size();
                var data = api.post("embeddings", Map.of("model", model, "input", request.getInstructions(),
                        "encoding_format", "float")).path("data");
                if (!data.isArray() || data.size() != count) {
                    throw new IllegalStateException("Model provider returned an invalid embedding batch");
                }
                var vectors = new Embedding[count];
                int dimensions = -1;
                for (var item : data) {
                    var position = item.path("index");
                    var vector = item.path("embedding");
                    if (!position.isIntegralNumber() || !position.canConvertToInt() || !vector.isArray()
                            || vector.isEmpty() || (dimensions >= 0 && dimensions != vector.size())) {
                        throw new IllegalStateException("Model provider returned an invalid embedding");
                    }
                    int index = position.asInt();
                    if (index < 0 || index >= count || vectors[index] != null) {
                        throw new IllegalStateException("Model provider returned an invalid embedding index");
                    }
                    dimensions = vector.size();
                    var values = new float[dimensions];
                    for (int i = 0; i < dimensions; i++) {
                        var value = vector.get(i);
                        if (!value.isNumber() || !Float.isFinite(values[i] = (float) value.asDouble())) {
                            throw new IllegalStateException("Model provider returned an invalid vector");
                        }
                    }
                    vectors[index] = new Embedding(values, index);
                }
                return new EmbeddingResponse(List.of(vectors));
            }
        };
    }

    private static String required(Environment env, String property) {
        String value = env.getProperty(property);
        if (value == null || value.isBlank() || !value.equals(value.strip())
                || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Set " + property + " before enabling the model provider");
        }
        return value;
    }

    static URI endpoint(String value) {
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Invalid model base URL");
        }
        boolean loopback = Set.of("127.0.0.1", "[::1]").contains(uri.getHost() == null ? "" : uri.getHost());
        if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || uri.getPort() == 0 || uri.getPort() > 65535
                || !("https".equals(uri.getScheme())
                    || (loopback && "http".equals(uri.getScheme()) && uri.getPort() > 0))) {
            throw new IllegalArgumentException("Model base URL must use HTTPS or explicit numeric HTTP loopback");
        }
        return URI.create(value.endsWith("/") ? value : value + "/");
    }

    static final class CompatibleApi {
        private static final int MAX_RESPONSE = 2_000_000;
        private final JsonMapper json = JsonMapper.builder().build();
        private final URI base;
        private final String key;

        CompatibleApi(URI base, String key) {
            this.base = base;
            this.key = key;
        }

        JsonNode post(String path, Map<String, ?> body) {
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) base.resolve(path).toURL().openConnection();
                connection.setConnectTimeout(3_000);
                connection.setReadTimeout(35_000);
                connection.setInstanceFollowRedirects(false);
                connection.setRequestMethod("POST");
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setRequestProperty("Authorization", "Bearer " + key);
                connection.setDoOutput(true);
                byte[] payload = json.writeValueAsBytes(body);
                connection.setFixedLengthStreamingMode(payload.length);
                try (var output = connection.getOutputStream()) {
                    output.write(payload);
                }
                int status = connection.getResponseCode();
                if (status != 200) {
                    throw new IllegalStateException("Model provider returned HTTP " + status);
                }
                try (var stream = connection.getInputStream()) {
                    byte[] data = stream.readNBytes(MAX_RESPONSE + 1);
                    if (data.length > MAX_RESPONSE) {
                        throw new IllegalStateException("Model provider response exceeds the size limit");
                    }
                    try {
                        return json.readTree(data);
                    } catch (JacksonException invalid) {
                        throw new IllegalStateException("Model provider returned invalid JSON");
                    }
                }
            } catch (IOException error) {
                throw new IllegalStateException("Model provider request failed");
            } finally {
                if (connection != null) connection.disconnect();
            }
        }
    }
}
