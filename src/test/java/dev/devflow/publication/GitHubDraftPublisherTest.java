package dev.devflow.publication;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class GitHubDraftPublisherTest {
    private static final UUID RUN = UUID.fromString("1791576a-7862-4c12-92c7-b761dbf3ee77");
    private static final String BASE = "a".repeat(40);
    private static final String CANDIDATE = "b".repeat(40);
    private static final String OTHER = "c".repeat(40);
    private static final String TOKEN = "test_draft_token_abcdefghijklmnopqrstuvwxyz";
    private static final String REPO = "afr0k1/ai-sdlc";
    private static final String REPO_PATH = "/repos/" + REPO;
    private static final String BRANCH = "devflow/pilot/" + RUN + "/" + CANDIDATE;
    private static final String TARGET = "examples/order-filter/src/OrderFilter.java";
    private static final String SORTING_TEST = "examples/order-filter/test/OrderFilterSortingTest.java";

    @Test
    void createsOnlyADraftAndReusesTheSameNumberOnRetry() throws IOException {
        try (var github = new FakeGitHub()) {
            var publisher = github.publisher();
            assertEquals(BRANCH, GitHubDraftPublisher.branch(RUN, CANDIDATE));
            var first = publisher.publish(RUN, BASE, CANDIDATE);
            assertEquals(42, first.number());
            assertEquals("https://github.com/" + REPO + "/pull/42", first.url());
            assertEquals(BRANCH, first.branch());
            assertEquals(CANDIDATE, first.commit());
            assertFalse(first.reused());

            var retry = publisher.publish(RUN, BASE, CANDIDATE);
            assertEquals(first.number(), retry.number());
            assertEquals(first.url(), retry.url());
            assertEquals(first.branch(), retry.branch());
            assertEquals(first.commit(), retry.commit());
            assertTrue(retry.reused());
            assertEquals(1, github.posts.get());

            JsonNode creation = github.postBody.get();
            assertEquals("main", creation.get("base").asString());
            assertEquals(BRANCH, creation.get("head").asString());
            assertTrue(creation.get("draft").isBoolean() && creation.get("draft").asBoolean());
            assertFalse(creation.get("title").asString().isBlank());
            assertFalse(creation.get("body").asString().isBlank());
            assertTrue(github.authorizations.stream().allMatch(header -> ("Bearer " + TOKEN).equals(header)));
            assertTrue(github.pullQueries.stream().allMatch(query -> query.equals(Set.of(
                    "state=all", "head=afr0k1:" + BRANCH, "base=main", "per_page=100"))));
        }
    }

    @Test
    void refusesToCreateAgainstAnUnexpectedHeadBaseOrParent() throws IOException {
        try (var github = new FakeGitHub()) {
            var publisher = github.publisher();
            github.head = OTHER;
            assertThrows(GitHubDraftPublisher.Rejection.class, () -> publisher.publish(RUN, BASE, CANDIDATE));
            github.head = CANDIDATE;
            github.main = OTHER;
            assertThrows(GitHubDraftPublisher.Rejection.class, () -> publisher.publish(RUN, BASE, CANDIDATE));
            github.main = BASE;
            github.parents = List.of(Map.of("sha", OTHER));
            assertThrows(GitHubDraftPublisher.Rejection.class, () -> publisher.publish(RUN, BASE, CANDIDATE));
            github.parents = List.of(Map.of("sha", BASE), Map.of("sha", OTHER));
            assertThrows(GitHubDraftPublisher.Rejection.class, () -> publisher.publish(RUN, BASE, CANDIDATE));
            assertEquals(0, github.posts.get());
        }
    }

    @Test
    void refusesToChangeTrustedTestsOrAnyAdditionalFile() throws IOException {
        try (var github = new FakeGitHub()) {
            var publisher = github.publisher();
            github.files = List.of(modified(SORTING_TEST));
            assertThrows(GitHubDraftPublisher.Rejection.class, () -> publisher.publish(RUN, BASE, CANDIDATE));
            github.files = List.of(modified(TARGET), modified(SORTING_TEST));
            assertThrows(GitHubDraftPublisher.Rejection.class, () -> publisher.publish(RUN, BASE, CANDIDATE));
            assertEquals(0, github.posts.get());
        }
    }

    @Test
    void refusesToReuseExistingNonDraft() throws IOException {
        try (var github = new FakeGitHub()) {
            github.existing = pull(false);
            assertThrows(GitHubDraftPublisher.Rejection.class, () -> github.publisher().publish(RUN, BASE, CANDIDATE));
            assertEquals(0, github.posts.get());
        }
    }

    @Test
    void reconcilesConcurrentCreationOnceWithoutAnotherPost() throws IOException {
        try (var github = new FakeGitHub()) {
            github.concurrentCreation = true;
            var draft = github.publisher().publish(RUN, BASE, CANDIDATE);
            assertEquals(42, draft.number());
            assertTrue(draft.reused());
            assertEquals(1, github.posts.get());
            assertEquals(2, github.pullQueries.size());
        }
    }

    @Test
    void reportsUnavailableGitHubWithoutAttemptingToCreate() throws IOException {
        try (var github = new FakeGitHub()) {
            github.unavailable = true;
            assertThrows(GitHubDraftPublisher.RemoteFailure.class, () -> github.publisher().publish(RUN, BASE, CANDIDATE));
            assertEquals(0, github.posts.get());
        }
    }

    private static Map<String, String> modified(String filename) {
        return Map.of("filename", filename, "status", "modified");
    }

    private static Map<String, Object> pull(boolean draft) {
        Map<String, String> repository = Map.of("full_name", REPO);
        return Map.of("number", 42, "state", "open", "draft", draft,
                "html_url", "https://not-used.example/incorrect/pull/42",
                "head", Map.of("ref", BRANCH, "sha", CANDIDATE, "repo", repository),
                "base", Map.of("ref", "main", "sha", BASE, "repo", repository));
    }

    private static final class FakeGitHub implements AutoCloseable {
        private final JsonMapper json = JsonMapper.builder().build();
        private final HttpServer server;
        private final AtomicInteger posts = new AtomicInteger();
        private final AtomicReference<JsonNode> postBody = new AtomicReference<>();
        private final List<String> authorizations = new CopyOnWriteArrayList<>();
        private final List<Set<String>> pullQueries = new CopyOnWriteArrayList<>();
        private volatile String head = CANDIDATE;
        private volatile String main = BASE;
        private volatile List<Map<String, String>> parents = List.of(Map.of("sha", BASE));
        private volatile List<Map<String, String>> files = List.of(modified(TARGET));
        private volatile Map<String, Object> existing;
        private volatile boolean concurrentCreation;
        private volatile boolean unavailable;

        private FakeGitHub() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle);
            server.start();
        }

        private GitHubDraftPublisher publisher() {
            return new GitHubDraftPublisher(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), TOKEN);
        }

        private void handle(HttpExchange exchange) throws IOException {
            try (exchange) {
                String path = exchange.getRequestURI().getRawPath();
                String authorization = exchange.getRequestHeaders().getFirst("Authorization");
                authorizations.add(authorization == null ? "" : authorization);
                if (unavailable) {
                    reply(exchange, 503, Map.of("message", "Fixture unavailable"));
                    return;
                }
                if ("GET".equals(exchange.getRequestMethod())) {
                    if (path.equals(REPO_PATH + "/git/ref/heads/" + BRANCH)) {
                        reply(exchange, 200, ref(BRANCH, head));
                    } else if (path.equals(REPO_PATH + "/git/ref/heads/main")) {
                        reply(exchange, 200, ref("main", main));
                    } else if (path.equals(REPO_PATH + "/git/commits/" + CANDIDATE)) {
                        reply(exchange, 200, Map.of("sha", CANDIDATE, "parents", parents));
                    } else if (path.equals(REPO_PATH + "/commits/" + CANDIDATE)
                            && "per_page=2".equals(exchange.getRequestURI().getRawQuery())) {
                        reply(exchange, 200, Map.of("sha", CANDIDATE, "files", files));
                    } else if (path.equals(REPO_PATH + "/pulls")) {
                        pullQueries.add(rawQueryParameters(exchange));
                        reply(exchange, 200, existing == null ? List.of() : List.of(existing));
                    } else {
                        reply(exchange, 404, Map.of("message", "Unknown fixture path"));
                    }
                } else if ("POST".equals(exchange.getRequestMethod()) && path.equals(REPO_PATH + "/pulls")) {
                    postBody.set(json.readTree(exchange.getRequestBody()));
                    posts.incrementAndGet();
                    existing = pull(true);
                    if (concurrentCreation) {
                        reply(exchange, 422, Map.of("message", "A pull request already exists"));
                    } else {
                        reply(exchange, 201, existing);
                    }
                } else {
                    reply(exchange, 404, Map.of("message", "Unknown fixture path"));
                }
            }
        }

        private static Set<String> rawQueryParameters(HttpExchange exchange) {
            String query = exchange.getRequestURI().getRawQuery();
            if (query == null) {
                return Set.of();
            }
            return Set.copyOf(Arrays.stream(query.split("&"))
                    .map(value -> URLDecoder.decode(value, StandardCharsets.UTF_8)).toList());
        }

        private static Map<String, Object> ref(String branch, String sha) {
            return Map.of("ref", "refs/heads/" + branch, "object", Map.of("sha", sha));
        }

        private void reply(HttpExchange exchange, int status, Object body) throws IOException {
            byte[] bytes = json.writeValueAsBytes(body);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
