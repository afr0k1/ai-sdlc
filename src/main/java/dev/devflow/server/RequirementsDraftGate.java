package dev.devflow.server;

import java.net.URI;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Semaphore;

import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.ollama.OllamaEmbeddingModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import dev.devflow.DeliveryWorkflow.Spec;
import dev.devflow.RagAnalyst;
import dev.devflow.process.PostgresWorkflowStore;
import dev.devflow.process.VersionedWorkflow.Conflict;
import dev.devflow.process.VersionedWorkflow.RequirementDraft;
import dev.devflow.process.VersionedWorkflow.Run;
import dev.devflow.process.VersionedWorkflow.Status;

@Service
@Profile("server")
class RequirementsDraftGate {
    private final PostgresWorkflowStore workflows;
    private final boolean enabled;
    private final ObjectProvider<OllamaChatModel> chat;
    private final ObjectProvider<OllamaEmbeddingModel> embeddings;
    private final Semaphore inFlight = new Semaphore(1);

    RequirementsDraftGate(PostgresWorkflowStore workflows,
                          @Value("${devflow.rag.enabled}") boolean enabled,
                          @Value("${spring.ai.ollama.base-url}") String modelUrl,
                          ObjectProvider<OllamaChatModel> chat, ObjectProvider<OllamaEmbeddingModel> embeddings) {
        this.workflows = workflows;
        this.enabled = enabled;
        this.chat = chat;
        this.embeddings = embeddings;
        if (enabled && !localEndpoint(modelUrl)) {
            throw new IllegalArgumentException("Requirements analysis requires a numeric HTTP loopback Ollama URL");
        }
    }

    void requireAvailable() {
        if (!enabled) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Requirements analysis is disabled");
        }
    }

    Optional<RequirementDraft> current(UUID id) {
        return workflows.apply(false, flow -> flow.requirementsDraft(id));
    }

    RequirementDraft prepare(UUID id, int revision) {
        var before = input(id, revision);
        if (before.draft().isPresent()) {
            return before.draft().get();
        }
        requireAvailable();
        if (!inFlight.tryAcquire()) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Requirements analysis is busy");
        }
        try {
            // Model I/O runs outside PostgreSQL transactions. The draft write checks the revision again.
            var fresh = input(id, revision);
            if (fresh.draft().isPresent()) {
                return fresh.draft().get();
            }
            Spec result;
            try {
                var model = chat.getIfAvailable();
                var embed = embeddings.getIfAvailable();
                if (model == null || embed == null) {
                    throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Local Ollama is not configured");
                }
                var analyst = new RagAnalyst(model, embed, ignored -> {});
                result = analyst.collect(fresh.run().request());
            } catch (ResponseStatusException known) {
                throw known;
            } catch (RuntimeException unavailable) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Local requirements analysis failed");
            }
            return workflows.apply(true, flow -> flow.saveRequirementsDraft(id, revision, result));
        } finally {
            inFlight.release();
        }
    }

    private record Input(Run run, Optional<RequirementDraft> draft) {}

    private Input input(UUID id, int revision) {
        return workflows.apply(false, flow -> {
            var run = flow.show(id);
            if (run.revision() != revision || !run.requirementsDraftRequired()) {
                throw new Conflict("No requirements analysis for this run revision");
            }
            var draft = flow.requirementsDraft(id);
            if (draft.isEmpty() && run.status() != Status.WAITING_REQUIREMENTS) {
                throw new Conflict("Requirements are no longer waiting for analysis");
            }
            return new Input(run, draft);
        });
    }

    private static boolean localEndpoint(String value) {
        try {
            URI uri = URI.create(value);
            String host = uri.getHost();
            return "http".equals(uri.getScheme()) && ("127.0.0.1".equals(host) || "[::1]".equals(host))
                    && uri.getPort() > 0 && uri.getPort() <= 65535 && uri.getUserInfo() == null
                    && (uri.getPath().isEmpty() || uri.getPath().equals("/"))
                    && uri.getQuery() == null && uri.getFragment() == null;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }
}
