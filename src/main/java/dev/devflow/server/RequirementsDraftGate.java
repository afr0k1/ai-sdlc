package dev.devflow.server;

import java.util.Optional;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Semaphore;

import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import dev.devflow.DeliveryWorkflow.Spec;
import dev.devflow.RagAnalyst;
import dev.devflow.extension.DevFlowExtension.Stage;
import dev.devflow.extension.ExtensionRegistry;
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
    private final ObjectProvider<ChatModel> chat;
    private final ObjectProvider<EmbeddingModel> embeddings;
    private final ExtensionRegistry extensions;
    private final Semaphore inFlight = new Semaphore(1);

    RequirementsDraftGate(PostgresWorkflowStore workflows,
                          @Value("${devflow.rag.enabled}") boolean enabled,
                          @Qualifier("analystChatModel") ObjectProvider<ChatModel> chat,
                          ObjectProvider<EmbeddingModel> embeddings,
                          ExtensionRegistry extensions) {
        this.workflows = workflows;
        this.enabled = enabled;
        this.chat = chat;
        this.embeddings = embeddings;
        this.extensions = extensions;
    }

    boolean isAvailable() {
        return enabled && chat.getIfUnique() != null && embeddings.getIfUnique() != null;
    }

    void requireAvailable() {
        if (!isAvailable()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Requirements analysis needs an enabled chat and embedding provider");
        }
    }

    Optional<RequirementDraft> current(UUID id) {
        return workflows.apply(false, flow -> flow.requirementsDraft(id));
    }

    RequirementDraft prepare(UUID id, int revision, List<String> guidance) {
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
                var model = chat.getIfUnique();
                var embed = embeddings.getIfUnique();
                if (model == null || embed == null) {
                    throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Chat and embedding models are not configured");
                }
                var analyst = new RagAnalyst(model, embed, ignored -> {});
                result = analyst.collect(fresh.run().request(), guidance, extensions.context(Stage.REQUIREMENTS));
            } catch (ResponseStatusException known) {
                throw known;
            } catch (RuntimeException unavailable) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Model provider could not prepare requirements");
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
}
