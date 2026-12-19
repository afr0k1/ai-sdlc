package dev.devflow.publication;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Opens only a draft PR for an operator-pushed pilot branch, with no ref writes. */
public final class GitHubDraftPublisher {
    private static final String OWNER = "afr0k1";
    private static final String REPOSITORY = OWNER + "/ai-sdlc";
    private static final String REPO_PATH = "/repos/" + REPOSITORY;
    private static final String MAIN = "main";
    private static final String FIXTURE = "examples/order-filter/src/OrderFilter.java";
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_RESPONSE_BYTES = 1_000_000;

    public record Draft(int number, String url, String branch, String commit, boolean reused) {}

    public static final class RemoteFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public RemoteFailure(String message) {
            super(message);
        }
    }

    public static final class Rejection extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        public Rejection(String message) {
            super(message);
        }
    }

    private final URI api;
    private final String token;
    private final HttpClient http;
    private final JsonMapper json = JsonMapper.builder().build();

    public GitHubDraftPublisher(String token) {
        this(URI.create("https://api.github.com"), token);
    }

    GitHubDraftPublisher(URI api, String token) {
        this.api = Objects.requireNonNull(api);
        if (!api.isAbsolute() || api.getHost() == null || api.getUserInfo() != null
                || api.getQuery() != null || api.getFragment() != null
                || !("https".equals(api.getScheme()) || "http".equals(api.getScheme()))) {
            throw new IllegalArgumentException("Invalid GitHub API origin");
        }
        if (token == null || token.length() > 1024 || !token.matches("[!-~]+")) {
            throw new IllegalArgumentException("A valid GitHub API token is required");
        }
        this.token = token;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    public static String branch(UUID runId, String candidateCommit) {
        if (runId == null) {
            throw new Rejection("A run ID is required");
        }
        return "devflow/pilot/" + runId + "/" + normalizeCommit(candidateCommit);
    }

    public Draft publish(UUID runId, String baseCommit, String candidateCommit) {
        String base = normalizeCommit(baseCommit);
        String candidate = normalizeCommit(candidateCommit);
        String branch = branch(runId, candidate);
        if (base.equals(candidate)) {
            throw new Rejection("Base and candidate commits must differ");
        }

        verifyRef(branch, candidate);
        verifyRef(MAIN, base);
        verifyParent(candidate, base);
        verifyFixtureOnly(candidate);

        var existing = findExisting(branch, base, candidate);
        if (existing.isPresent()) {
            return existing.get();
        }

        String payload = json.writeValueAsString(Map.of(
                "title", "DevFlow pilot: order ID sorting",
                "body", "DevFlow pilot run: " + runId + "\n\nCandidate commit: " + candidate
                        + "\n\nDraft for human review. Review the diff before approving.",
                "head", branch,
                "base", MAIN,
                "draft", true));
        var response = send(REPO_PATH + "/pulls", payload);
        if (response.statusCode() == 422) {
            return findExisting(branch, base, candidate)
                    .orElseThrow(() -> new Rejection("GitHub refused to create the requested draft pull request"));
        }
        return matchingDraft(expectJson(response, 201), branch, base, candidate, false);
    }

    private void verifyRef(String branch, String sha) {
        var response = send(REPO_PATH + "/git/ref/heads/" + branch, null);
        if (response.statusCode() == 404) {
            throw new Rejection(branch.equals(MAIN) ? "GitHub main branch was not found"
                    : "The operator must push the pilot branch before publication");
        }
        JsonNode ref = expectJson(response, 200);
        if (!textEquals(ref.path("ref"), "refs/heads/" + branch)
                || !textEquals(ref.path("object").path("sha"), sha)) {
            throw new Rejection(branch.equals(MAIN) ? "GitHub main no longer points to the expected base commit"
                    : "The pilot branch does not point to the expected candidate commit");
        }
    }

    private void verifyParent(String candidate, String base) {
        var response = send(REPO_PATH + "/git/commits/" + candidate, null);
        JsonNode commit = expectJson(response, 200);
        JsonNode parents = commit.path("parents");
        if (!textEquals(commit.path("sha"), candidate) || !parents.isArray() || parents.size() != 1
                || !textEquals(parents.path(0).path("sha"), base)) {
            throw new Rejection("Candidate must have the expected base as its only parent");
        }
    }

    private void verifyFixtureOnly(String candidate) {
        var response = send(REPO_PATH + "/commits/" + candidate + "?per_page=2", null);
        JsonNode commit = expectJson(response, 200);
        JsonNode files = commit.path("files");
        if (!response.headers().allValues("Link").isEmpty()
                || !textEquals(commit.path("sha"), candidate) || !files.isArray() || files.size() != 1
                || !textEquals(files.path(0).path("filename"), FIXTURE)
                || !textEquals(files.path(0).path("status"), "modified")) {
            throw new Rejection("Candidate must modify only the pilot OrderFilter.java fixture");
        }
    }

    private Optional<Draft> findExisting(String branch, String base, String candidate) {
        String head = URLEncoder.encode(OWNER + ":" + branch, StandardCharsets.UTF_8);
        var response = send(REPO_PATH + "/pulls?state=all&head=" + head + "&base=main&per_page=100", null);
        JsonNode items = expectJson(response, 200);
        if (!items.isArray()) {
            throw new RemoteFailure("GitHub did not return a pull request list");
        }
        if (!response.headers().allValues("Link").isEmpty() || items.size() > 1) {
            throw new Rejection("Multiple pull requests already exist for the pilot branch");
        }
        return items.isEmpty() ? Optional.empty()
                : Optional.of(matchingDraft(items.path(0), branch, base, candidate, true));
    }

    private static Draft matchingDraft(JsonNode pr, String branch, String base, String candidate, boolean reused) {
        JsonNode number = pr.path("number");
        JsonNode draft = pr.path("draft");
        if (!number.isIntegralNumber() || !number.canConvertToInt() || number.asInt() <= 0
                || !textEquals(pr.path("state"), "open") || !draft.isBoolean() || !draft.asBoolean()
                || !matchingRef(pr.path("base"), MAIN, base)
                || !matchingRef(pr.path("head"), branch, candidate)) {
            throw new Rejection("GitHub pull request is not the expected open draft for this candidate and base");
        }
        int id = number.asInt();
        return new Draft(id, "https://github.com/" + REPOSITORY + "/pull/" + id, branch, candidate, reused);
    }

    private static boolean matchingRef(JsonNode side, String ref, String commit) {
        return textEquals(side.path("ref"), ref) && textEquals(side.path("sha"), commit)
                && textEquals(side.path("repo").path("full_name"), REPOSITORY);
    }

    private static boolean textEquals(JsonNode node, String expected) {
        return node.isString() && expected.equals(node.asString());
    }

    private static String normalizeCommit(String value) {
        if (value == null || !value.matches("(?i)[a-f0-9]{40}(?:[a-f0-9]{24})?")) {
            throw new Rejection("Expected a complete 40- or 64-digit Git commit SHA");
        }
        return value.toLowerCase(Locale.ROOT);
    }

    private JsonNode expectJson(HttpResponse<byte[]> response, int status) {
        if (response.statusCode() != status) {
            throw new RemoteFailure("GitHub API request failed (HTTP " + response.statusCode() + ")");
        }
        try {
            JsonNode result = json.readTree(response.body());
            if (result != null && !result.isMissingNode()) {
                return result;
            }
        } catch (JacksonException invalidBody) {
            // Do not surface the upstream response, even in exception causes.
        }
        throw new RemoteFailure("GitHub API returned invalid JSON");
    }

    private HttpResponse<byte[]> send(String path, String payload) {
        var request = HttpRequest.newBuilder(api.resolve(path)).timeout(REQUEST_TIMEOUT)
                .header("Accept", "application/vnd.github+json")
                .header("Authorization", "Bearer " + token)
                .header("X-GitHub-Api-Version", "2022-11-28");
        if (payload == null) {
            request.GET();
        } else {
            request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(payload));
        }
        var pending = http.sendAsync(request.build(), ignored -> new BoundedBody());
        try {
            return pending.get(REQUEST_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw new RemoteFailure("GitHub API request was interrupted");
        } catch (TimeoutException timeout) {
            pending.cancel(true);
            throw new RemoteFailure("GitHub API request timed out");
        } catch (ExecutionException unavailable) {
            throw new RemoteFailure("GitHub API request failed or exceeded its response limit");
        }
    }

    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();
        private Flow.Subscription subscription;

        @Override public CompletionStage<byte[]> getBody() {
            return result;
        }

        @Override public void onSubscribe(Flow.Subscription value) {
            subscription = value;
            subscription.request(Long.MAX_VALUE);
        }

        @Override public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > MAX_RESPONSE_BYTES - output.size()) {
                    subscription.cancel();
                    result.completeExceptionally(new RemoteFailure("GitHub response exceeds the size limit"));
                    return;
                }
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                output.writeBytes(chunk);
            }
        }

        @Override public void onError(Throwable error) {
            result.completeExceptionally(error);
        }

        @Override public void onComplete() {
            result.complete(output.toByteArray());
        }
    }
}
