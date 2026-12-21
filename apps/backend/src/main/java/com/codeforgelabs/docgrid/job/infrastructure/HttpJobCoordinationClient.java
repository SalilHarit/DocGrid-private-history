package com.codeforgelabs.docgrid.job.infrastructure;

import com.codeforgelabs.docgrid.job.application.JobClaim;
import com.codeforgelabs.docgrid.job.application.JobCoordinationPort;
import com.codeforgelabs.docgrid.job.application.RemoteClaim;
import com.codeforgelabs.docgrid.storage.PublishedResult;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.json.JsonMapper;

/** Explicit loopback-only development transport. No DB or application server dependency. */
public final class HttpJobCoordinationClient implements JobCoordinationPort, AutoCloseable {
    private static final int MAX_RESPONSE_BYTES = 16 * 1024;
    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private final URI endpoint;
    private final String worker;
    private final String authorization;
    private final JsonMapper json;
    private final HttpClient client;

    public HttpJobCoordinationClient(URI endpoint, String worker, String password, JsonMapper json) {
        Objects.requireNonNull(endpoint);
        if (!"http".equals(endpoint.getScheme()) || !"127.0.0.1".equals(endpoint.getHost())
                || endpoint.getPort() < 1 || endpoint.getPort() > 65535
                || endpoint.getUserInfo() != null || endpoint.getQuery() != null
                || endpoint.getFragment() != null
                || !(endpoint.getPath().isEmpty() || "/".equals(endpoint.getPath()))) {
            throw new IllegalArgumentException("Explicit loopback HTTP endpoint required");
        }
        if (worker == null || !worker.matches("[a-zA-Z0-9_-]{1,64}")
                || password == null || password.length() < 32) {
            throw new IllegalArgumentException("Worker credentials required");
        }
        this.endpoint = endpoint;
        this.worker = worker;
        this.authorization = "Basic " + Base64.getEncoder().encodeToString(
                (worker + ":" + password).getBytes(StandardCharsets.UTF_8));
        this.json = Objects.requireNonNull(json);
        this.client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER).proxy(ProxySelector.of(null)).build();
    }

    public Optional<RemoteClaim> claimRemote() {
        return claimRemoteWithCapabilities(Set.of(NATIVE_PROCESSOR));
    }

    public Optional<RemoteClaim> claimRemoteWithCapabilities(Set<String> processors) {
        Set<String> supported = JobCoordinationPort.validateProcessors(processors);
        String capabilities = supported.equals(Set.of(NATIVE_PROCESSOR))
                ? null : String.join(",", supported.stream().sorted().toList());
        var response = post("/claim", null, capabilities);
        if (response.statusCode() == 204 && response.body().length == 0) return Optional.empty();
        if (response.statusCode() != 200) throw unexpected(response.statusCode());
        if (!response.headers().firstValue("Content-Type").orElse("")
                .toLowerCase(java.util.Locale.ROOT).startsWith("application/json")) {
            throw new CoordinationException("Unexpected claim content type");
        }
        try {
            RemoteClaim claim = json.readValue(response.body(), RemoteClaim.class);
            if (claim == null || claim.claim() == null || claim.claim().jobId() == null
                    || claim.claim().leaseToken() == null || claim.claim().documentId() == null
                    || claim.claim().processorVersion() == null
                    || !supported.contains(claim.claim().processorVersion())
                    || claim.objectId() == null || claim.sizeBytes() < 1
                    || claim.sha256() == null || !claim.sha256().matches("[0-9a-f]{64}")
                    || !(claim.objectId() + "/original.pdf").equals(claim.storageKey())) {
                throw new IllegalArgumentException("Invalid claim descriptor");
            }
            return Optional.of(claim);
        } catch (Exception invalid) {
            throw new CoordinationException("Invalid claim response");
        }
    }

    @Override
    public Optional<JobClaim> claimNext(String workerId) {
        if (!worker.equals(workerId)) throw new IllegalArgumentException("Worker identity mismatch");
        return claimRemote().map(RemoteClaim::claim);
    }

    @Override
    public Optional<JobClaim> claimNext(String workerId, Set<String> processors) {
        if (!worker.equals(workerId)) throw new IllegalArgumentException("Worker identity mismatch");
        return claimRemoteWithCapabilities(processors).map(RemoteClaim::claim);
    }

    @Override
    public boolean heartbeat(UUID job, UUID token) {
        return transition(job, "/heartbeat", new Lease(token));
    }

    @Override
    public boolean acknowledgeCancellation(UUID job, UUID token) {
        return transition(job, "/cancelled", new Lease(token));
    }

    @Override
    public boolean fail(UUID job, UUID token, String code, boolean retryable) {
        // Retry disposition is derived by the coordinator, not accepted from the caller.
        return transition(job, "/fail", new Failure(token, code));
    }

    @Override
    public boolean complete(UUID job, UUID token, PublishedResult result) {
        Objects.requireNonNull(result);
        return transition(job, "/complete", new Completion(token, result.key(), result.sizeBytes(), result.sha256()));
    }

    private boolean transition(UUID job, String action, Object body) {
        var response = post("/" + Objects.requireNonNull(job) + action, body);
        if (response.statusCode() == 204 && response.body().length == 0) return true;
        if (response.statusCode() == 409 && response.body().length == 0) return false;
        throw unexpected(response.statusCode());
    }

    private HttpResponse<byte[]> post(String path, Object body) {
        return post(path, body, null);
    }

    private HttpResponse<byte[]> post(String path, Object body, String capabilities) {
        var builder = HttpRequest.newBuilder(endpoint.resolve("/internal/v1/jobs" + path))
                .timeout(TIMEOUT)
                .header("Authorization", authorization)
                .header("X-DocGrid-Worker", "1")
                .header("Accept", "application/json");
        if (capabilities != null) builder.header("X-DocGrid-Processors", capabilities);
        if (body == null) {
            builder.POST(HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
        }
        var future = client.sendAsync(builder.build(), info -> new BoundedBody());
        try {
            return future.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new CoordinationException("Coordination interrupted; state unconfirmed");
        } catch (Exception failure) {
            future.cancel(true);
            throw new CoordinationException("Coordination unavailable; state unconfirmed");
        }
    }

    private static CoordinationException unexpected(int status) {
        return new CoordinationException("Coordinator HTTP " + status);
    }

    @Override public void close() { client.shutdownNow(); }

    public static final class CoordinationException extends RuntimeException {
        public CoordinationException(String message) { super(message); }
    }

    public record Lease(UUID token) {}
    public record Failure(UUID token, String errorCode) {}
    public record Completion(UUID token, String key, long sizeBytes, String sha256) {}

    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private Flow.Subscription subscription;

        @Override public CompletionStage<byte[]> getBody() { return result; }
        @Override public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(1);
        }
        @Override public void onNext(List<ByteBuffer> buffers) {
            for (var buffer : buffers) {
                if (buffer.remaining() > MAX_RESPONSE_BYTES - bytes.size()) {
                    subscription.cancel();
                    result.completeExceptionally(new IOException("Coordination response too large"));
                    return;
                }
                byte[] part = new byte[buffer.remaining()];
                buffer.get(part);
                bytes.writeBytes(part);
            }
            subscription.request(1);
        }
        @Override public void onError(Throwable failure) { result.completeExceptionally(failure); }
        @Override public void onComplete() { result.complete(bytes.toByteArray()); }
    }
}
