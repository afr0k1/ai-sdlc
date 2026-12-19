package dev.devflow.publication;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import dev.devflow.evidence.AcceptanceEvidence.PilotCandidate;
import dev.devflow.evidence.PilotEvidence.Scope;
import dev.devflow.proposal.FrontendPilotEdit;
import dev.devflow.proposal.PilotEdit;

import static org.junit.jupiter.api.Assertions.*;

class ScopedGitHubDraftPublisherTest {
    private static final UUID RUN = UUID.fromString("1791576a-7862-4c12-92c7-b761dbf3ee77");
    private static final String BASE = "a".repeat(40);
    private static final String CANDIDATE = "b".repeat(40);
    private static final String MOVED = "c".repeat(40);
    private static final String BASE_TREE = "d".repeat(40);
    private static final String CANDIDATE_TREE = "e".repeat(40);
    private static final String FE_BEFORE = "11".repeat(20);
    private static final String FE_AFTER = "12".repeat(20);
    private static final String BE_BEFORE = "21".repeat(20);
    private static final String BE_AFTER = "22".repeat(20);
    private static final String TRUSTED_TEST = "31".repeat(20);
    private static final String DIFFERENT_TEST = "32".repeat(20);
    private static final String TOKEN = "scoped_draft_test_token_abcdefghijklmnopqrstuvwxyz";
    private static final String REPO = "afr0k1/ai-sdlc";
    private static final String REPO_PATH = "/repos/" + REPO;
    private static final String BRANCH = "devflow/pilot/" + RUN + "/" + CANDIDATE;
    private static final String HEAD_REF = REPO_PATH + "/git/ref/heads/" + BRANCH;
    private static final String MAIN_REF = REPO_PATH + "/git/ref/heads/main";
    private static final String PULLS = REPO_PATH + "/pulls";
    private static final String FRONTEND = "examples/order-view/src/order-view.mjs";
    private static final String BACKEND = "examples/order-filter/src/OrderFilter.java";
    private static final String TEST_FIXTURE = "examples/order-view/test/order-view.test.mjs";

    private enum Fault {
        NONE, WRONG_FRONTEND_ROLE, EXTRA_PATH, EXECUTABLE_MODE, TRUNCATED_TREE,
        INVALID_BASE64, WRONG_BLOB_SIZE, INVALID_BASE_UTF8, LATE_MAIN_DRIFT, LATE_BRANCH_DRIFT
    }

    private record Request(String method, String path) {}

    @ParameterizedTest
    @EnumSource(value = Scope.class, names = {"FRONTEND", "FULLSTACK"})
    void verifiesBothTreesAndEverySelectedBlobBeforeCreatingAnExactDraft(Scope scope) throws IOException {
        try (var github = new FakeGitHub(scope, Fault.NONE)) {
            var draft = github.publisher().publish(RUN, BASE, CANDIDATE, proposal(scope));
            assertEquals(42, draft.number());
            assertEquals("https://github.com/" + REPO + "/pull/42", draft.url());
            assertEquals(BRANCH, draft.branch());
            assertEquals(CANDIDATE, draft.commit());
            assertFalse(draft.reused());
            assertEquals(1, github.posts.get());

            assertTrue(github.postBody.get().path("draft").isBoolean());
            assertTrue(github.postBody.get().path("draft").asBoolean());
            assertEquals("main", github.postBody.get().path("base").asString());
            assertEquals(BRANCH, github.postBody.get().path("head").asString());
            assertTrue(github.requests.contains(new Request("GET", REPO_PATH + "/git/commits/" + BASE)));
            assertTrue(github.requests.contains(new Request("GET", REPO_PATH + "/git/commits/" + CANDIDATE)));
            assertTrue(github.requests.contains(new Request("GET", REPO_PATH + "/git/trees/" + BASE_TREE)));
            assertTrue(github.requests.contains(new Request("GET", REPO_PATH + "/git/trees/" + CANDIDATE_TREE)));
            assertTrue(github.requests.contains(blobRequest(FE_BEFORE)));
            assertTrue(github.requests.contains(blobRequest(FE_AFTER)));
            assertEquals(scope == Scope.FULLSTACK, github.requests.contains(blobRequest(BE_BEFORE)));
            assertEquals(scope == Scope.FULLSTACK, github.requests.contains(blobRequest(BE_AFTER)));
            assertEquals(List.of(new Request("GET", MAIN_REF), new Request("GET", HEAD_REF),
                    new Request("POST", PULLS)), github.requests.subList(github.requests.size() - 3, github.requests.size()));
            assertTrue(github.requests.stream().allMatch(request -> request.method().equals("GET")
                    || request.equals(new Request("POST", PULLS))));
        }
    }

    @ParameterizedTest
    @EnumSource(value = Fault.class, mode = EnumSource.Mode.EXCLUDE, names = "NONE")
    void rejectsUnverifiedFrontendCandidatesWithoutPosting(Fault fault) throws IOException {
        try (var github = new FakeGitHub(Scope.FRONTEND, fault)) {
            assertThrows(GitHubDraftPublisher.Rejection.class,
                    () -> github.publisher().publish(RUN, BASE, CANDIDATE, proposal(Scope.FRONTEND)), fault.name());
            assertEquals(0, github.posts.get());
            assertTrue(github.requests.stream().allMatch(request -> request.method().equals("GET")));
            boolean late = fault == Fault.LATE_MAIN_DRIFT || fault == Fault.LATE_BRANCH_DRIFT;
            assertEquals(late, github.requests.contains(new Request("GET", PULLS)));
            if (late) {
                assertEquals(2, github.mainReads.get());
                assertEquals(fault == Fault.LATE_BRANCH_DRIFT ? 2 : 1, github.headReads.get());
            }
        }
    }

    private static Request blobRequest(String sha) {
        return new Request("GET", REPO_PATH + "/git/blobs/" + sha);
    }

    private static PilotCandidate proposal(Scope scope) {
        return new PilotCandidate(BASE, scope == Scope.FRONTEND ? null : "ASC", scope, FrontendPilotEdit.Role.STATUS);
    }

    private static Map<String, Object> pull() {
        var repo = Map.of("full_name", REPO);
        return Map.of("number", 42, "state", "open", "draft", true,
                "head", Map.of("ref", BRANCH, "sha", CANDIDATE, "repo", repo),
                "base", Map.of("ref", "main", "sha", BASE, "repo", repo));
    }

    private static final class FakeGitHub implements AutoCloseable {
        private final JsonMapper json = JsonMapper.builder().build();
        private final HttpServer server;
        private final Scope scope;
        private final Fault fault;
        private final Map<String, byte[]> blobs;
        private final AtomicInteger posts = new AtomicInteger();
        private final AtomicInteger mainReads = new AtomicInteger();
        private final AtomicInteger headReads = new AtomicInteger();
        private final AtomicReference<JsonNode> postBody = new AtomicReference<>();
        private final List<Request> requests = new CopyOnWriteArrayList<>();

        private FakeGitHub(Scope scope, Fault fault) throws IOException {
            this.scope = scope;
            this.fault = fault;
            String frontend = readFixture(FRONTEND);
            String backend = readFixture(BACKEND);
            var receivedRole = fault == Fault.WRONG_FRONTEND_ROLE ? FrontendPilotEdit.Role.ALERT : FrontendPilotEdit.Role.STATUS;
            String renderedFrontend = FrontendPilotEdit.render(frontend, BASE,
                    new FrontendPilotEdit.Proposal(BASE, receivedRole));
            String renderedBackend = PilotEdit.render(backend, BASE, new PilotEdit.Proposal(BASE, PilotEdit.Direction.ASC));
            blobs = Map.of(FE_BEFORE, fault == Fault.INVALID_BASE_UTF8 ? new byte[]{(byte) 0xc3, 0x28} : utf8(frontend),
                    FE_AFTER, utf8(renderedFrontend), BE_BEFORE, utf8(backend), BE_AFTER, utf8(renderedBackend));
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
                String method = exchange.getRequestMethod();
                requests.add(new Request(method, path));
                if (!("Bearer " + TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    reply(exchange, 401, Map.of());
                } else if (method.equals("POST") && path.equals(PULLS)) {
                    posts.incrementAndGet();
                    postBody.set(json.readTree(exchange.getRequestBody()));
                    reply(exchange, 201, pull());
                } else if (method.equals("GET")) {
                    get(exchange, path);
                } else {
                    reply(exchange, 404, Map.of());
                }
            }
        }

        private void get(HttpExchange exchange, String path) throws IOException {
            if (path.equals(HEAD_REF)) {
                int count = headReads.incrementAndGet();
                reply(exchange, 200, ref(BRANCH, fault == Fault.LATE_BRANCH_DRIFT && count > 1 ? MOVED : CANDIDATE));
            } else if (path.equals(MAIN_REF)) {
                int count = mainReads.incrementAndGet();
                reply(exchange, 200, ref("main", fault == Fault.LATE_MAIN_DRIFT && count > 1 ? MOVED : BASE));
            } else if (path.equals(REPO_PATH + "/git/commits/" + BASE)) {
                reply(exchange, 200, Map.of("sha", BASE, "tree", Map.of("sha", BASE_TREE), "parents", List.of()));
            } else if (path.equals(REPO_PATH + "/git/commits/" + CANDIDATE)) {
                reply(exchange, 200, Map.of("sha", CANDIDATE, "tree", Map.of("sha", CANDIDATE_TREE),
                        "parents", List.of(Map.of("sha", BASE))));
            } else if (path.startsWith(REPO_PATH + "/git/trees/") && "recursive=1".equals(exchange.getRequestURI().getRawQuery())
                    && (path.endsWith(BASE_TREE) || path.endsWith(CANDIDATE_TREE))) {
                boolean after = path.endsWith(CANDIDATE_TREE);
                reply(exchange, 200, Map.of("sha", after ? CANDIDATE_TREE : BASE_TREE, "tree", tree(after),
                        "truncated", after && fault == Fault.TRUNCATED_TREE));
            } else if (path.startsWith(REPO_PATH + "/git/blobs/") && blobs.containsKey(path.substring(path.lastIndexOf('/') + 1))) {
                String sha = path.substring(path.lastIndexOf('/') + 1);
                byte[] bytes = blobs.get(sha);
                int declaredSize = bytes.length + (FE_AFTER.equals(sha) && fault == Fault.WRONG_BLOB_SIZE ? 1 : 0);
                String encoded = FE_AFTER.equals(sha) && fault == Fault.INVALID_BASE64 ? "!not-base64!"
                        : Base64.getMimeEncoder(60, new byte[]{'\r', '\n'}).encodeToString(bytes);
                reply(exchange, 200, Map.of("sha", sha, "encoding", "base64", "size", declaredSize, "content", encoded));
            } else if (path.equals(PULLS)) {
                reply(exchange, 200, List.of());
            } else {
                reply(exchange, 404, Map.of());
            }
        }

        private List<Map<String, String>> tree(boolean after) {
            var entries = new ArrayList<Map<String, String>>();
            entries.add(directory("examples", after ? "01" : "02"));
            entries.add(directory("examples/order-view", after ? "03" : "04"));
            entries.add(directory("examples/order-view/src", after ? "05" : "06"));
            entries.add(directory("examples/order-view/test", after && fault == Fault.EXTRA_PATH ? "0d" : "0e"));
            boolean backendChanged = after && scope == Scope.FULLSTACK;
            entries.add(directory("examples/order-filter", backendChanged ? "07" : "08"));
            entries.add(directory("examples/order-filter/src", backendChanged ? "09" : "0a"));
            entries.add(blob(BACKEND, "100644", backendChanged ? BE_AFTER : BE_BEFORE));
            entries.add(blob(FRONTEND, after && fault == Fault.EXECUTABLE_MODE ? "100755" : "100644",
                    after ? FE_AFTER : FE_BEFORE));
            entries.add(blob(TEST_FIXTURE, "100644", after && fault == Fault.EXTRA_PATH ? DIFFERENT_TEST : TRUSTED_TEST));
            return List.copyOf(entries);
        }

        private static Map<String, String> directory(String path, String id) {
            return Map.of("path", path, "mode", "040000", "type", "tree", "sha", id.repeat(20));
        }

        private static Map<String, String> blob(String path, String mode, String sha) {
            return Map.of("path", path, "mode", mode, "type", "blob", "sha", sha);
        }

        private static Map<String, Object> ref(String name, String sha) {
            return Map.of("ref", "refs/heads/" + name, "object", Map.of("sha", sha));
        }

        private static String readFixture(String path) throws IOException {
            return Files.readString(Path.of(path), StandardCharsets.UTF_8).replace("\r\n", "\n");
        }

        private static byte[] utf8(String value) {
            return value.getBytes(StandardCharsets.UTF_8);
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
