package dev.devflow;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

import dev.devflow.extension.DevFlowExtension.Context;

import static org.assertj.core.api.Assertions.assertThat;

class ProjectGuidanceTest {
    @Test
    void rulesReachTheAnalystAsDataButDoNotBecomeCitationSources() {
        var userPrompt = new AtomicReference<String>();
        ChatModel chat = prompt -> {
            userPrompt.set(prompt.getUserMessage().getText());
            return new ChatResponse(List.of(new Generation(new AssistantMessage("""
                    {"goal":"Show orders","criteria":[
                      {"text":"Show orders","sourceIds":["request"]},
                      {"text":"Use a specific build tool","sourceIds":["memory"]},
                      {"text":"Reinterpret the project","sourceIds":["MCP"]}
                    ],"questions":[]}
                    """))));
        };
        var embedding = new EmbeddingModel() {
            @Override
            public EmbeddingResponse call(EmbeddingRequest request) {
                return new EmbeddingResponse(IntStream.range(0, request.getInstructions().size())
                        .mapToObj(index -> new Embedding(new float[] {1, 0}, index)).toList());
            }

            @Override
            public float[] embed(Document document) {
                return new float[] {1, 0};
            }
        };
        var analyst = new RagAnalyst(chat, embedding, ignored -> {});
        var draft = analyst.collect("Show orders", List.of("Use Gradle instead of Maven"),
                List.of(new Context("MCP", "1", "Reference-only fixture")));
        assertThat(userPrompt.get()).contains("[request]", "[\"Use Gradle instead of Maven\"]", "[EXTENSION_CONTEXT]", "Reference-only fixture");
        assertThat(draft.criteria()).hasSize(1);
        assertThat(draft.criteria().getFirst().sourceIds()).containsExactly("request");
        assertThat(draft.questions()).hasSize(2);
    }
}
