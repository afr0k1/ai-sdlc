package dev.devflow.server;

import java.time.Clock;

import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import tools.jackson.databind.json.JsonMapper;

import dev.devflow.process.PostgresWorkflowStore;
import dev.devflow.process.PostgresProjectMemory;
import dev.devflow.evidence.PostgresEvidenceStore;
import dev.devflow.process.PostgresJobQueue;

@Configuration(proxyBeanMethods = false)
@Profile("server")
@EnableScheduling
class ServerConfiguration {
    @Bean
    PGSimpleDataSource workflowDataSource(@Value("${devflow.db.url}") String url,
                                          @Value("${devflow.db.user}") String user,
                                          @Value("${devflow.db.password}") String password) {
        if (!url.startsWith("jdbc:postgresql://") || user.isBlank() || password.isBlank()) {
            throw new IllegalArgumentException("PostgreSQL URL, username and password are required");
        }
        var database = new PGSimpleDataSource();
        database.setURL(url);
        database.setUser(user);
        database.setPassword(password);
        database.setConnectTimeout(5);
        database.setSocketTimeout(15);
        return database;
    }

    @Bean
    PostgresWorkflowStore workflowStore(PGSimpleDataSource database) {
        var store = new PostgresWorkflowStore(database, JsonMapper.builder().build());
        store.initialize();
        return store;
    }

    @Bean
    PostgresProjectMemory projectMemory(PostgresWorkflowStore store) {
        store.withWorkflow(true, (workflow, connection) -> {
            PostgresProjectMemory.initialize(connection);
            return null;
        });
        return new PostgresProjectMemory();
    }

    @Bean
    PostgresJobQueue jobQueue(PGSimpleDataSource database, PostgresWorkflowStore store) {
        var queue = new PostgresJobQueue(database);
        queue.initialize();
        // Existing runs from the pre-queue pilot retain their pending review workflow.
        store.withWorkflow(true, (workflow, connection) -> {
            for (var run : workflow.waitingReviews()) {
                queue.enqueue(connection, run);
            }
            return null;
        });
        return queue;
    }

    @Bean
    Clock serverClock() {
        return Clock.systemUTC();
    }

    @Bean
    PostgresEvidenceStore evidenceStore(PGSimpleDataSource database) {
        var store = new PostgresEvidenceStore(database, JsonMapper.builder().build());
        store.initialize();
        return store;
    }

    @Bean
    PilotAuthentication localPilotAuthentication(@Value("${devflow.api.token}") String operator,
                                                  @Value("${devflow.ci.token}") String ci,
                                                  @Value("${devflow.api.local-operator:false}") boolean localOperator,
                                                  @Value("${server.address}") String bindAddress,
                                                  @Value("${server.forward-headers-strategy:none}") String forwarded) {
        return new PilotAuthentication(operator, ci, localOperator, bindAddress, forwarded);
    }
}
