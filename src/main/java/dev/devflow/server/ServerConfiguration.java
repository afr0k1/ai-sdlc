package dev.devflow.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

import dev.devflow.process.PostgresWorkflowStore;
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
    OncePerRequestFilter localOperatorAuthentication(@Value("${devflow.api.token}") String token) {
        if (!token.matches("[A-Za-z0-9_-]{32,128}")) {
            throw new IllegalArgumentException("Configure DEVFLOW_API_TOKEN with 32–128 token characters");
        }
        byte[] expected = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
        return new OncePerRequestFilter() {
            @Override
            protected boolean shouldNotFilter(HttpServletRequest request) {
                return request.getMethod().equals("GET")
                        && request.getRequestURI().equals(request.getContextPath() + "/health");
            }

            @Override
            protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                            FilterChain chain) throws IOException, ServletException {
                String supplied = request.getHeader("Authorization");
                if (supplied == null || !MessageDigest.isEqual(expected, supplied.getBytes(StandardCharsets.UTF_8))) {
                    response.setHeader("WWW-Authenticate", "Bearer");
                    response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                    return;
                }
                chain.doFilter(request, response);
            }
        };
    }
}
