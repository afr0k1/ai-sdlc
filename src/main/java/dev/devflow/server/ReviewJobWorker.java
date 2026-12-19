package dev.devflow.server;

import java.time.Duration;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import dev.devflow.process.PostgresJobQueue;

@Component
@Profile("server")
class ReviewJobWorker {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(ReviewJobWorker.class);
    private final PostgresJobQueue queue;
    private final boolean enabled;
    private final JsonMapper json = JsonMapper.builder().build();

    ReviewJobWorker(PostgresJobQueue queue, @Value("${devflow.worker.enabled:true}") boolean enabled) {
        this.queue = queue;
        this.enabled = enabled;
    }

    record ReviewHandoff(String kind, int revision, String process, int version, String request,
                         boolean codeOrCiVerified) {}

    @Scheduled(fixedDelayString = "${devflow.worker.delay-ms:1000}")
    void poll() {
        if (!enabled) {
            return;
        }
        var pending = queue.claim(Duration.ofSeconds(30));
        if (pending.isEmpty()) {
            return;
        }
        var lease = pending.get();
        final String result;
        try {
            result = json.writeValueAsString(new ReviewHandoff("SIMULATION_ONLY", lease.revision(),
                    lease.process(), lease.version(), lease.request(), false));
        } catch (RuntimeException error) {
            LOG.warn("Cannot prepare review handoff for run {} revision {}", lease.runId(), lease.revision());
            queue.fail(lease);
            return;
        }
        queue.complete(lease, result);
    }
}
