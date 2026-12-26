package org.scholarflow.collection.api;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 限流许可与 HTTP 超时共用的读取入口。来源地址须由读取程序按许可核实。 */
public final class SourceHttpClient {
    public sealed interface Result permits Response, Wait, Stopped {}

    public record Response(HttpResponse<byte[]> value) implements Result {}

    public record Wait(Instant until) implements Result {}

    public record Stopped() implements Result {}

    private final SourceRequests requests;
    private final HttpClient client;

    public SourceHttpClient(SourceRequests requests) {
        this(
                requests,
                HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(10))
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build());
    }

    SourceHttpClient(SourceRequests requests, HttpClient client) {
        this.requests = Objects.requireNonNull(requests);
        this.client = Objects.requireNonNull(client);
    }

    public Result get(TaskLeases.Lease lease, URI uri) throws InterruptedException {
        return get(lease, uri, Map.of("Accept", "application/json"));
    }

    public Result get(TaskLeases.Lease lease, URI uri, Map<String, String> headers)
            throws InterruptedException {
        SourceRequests.Decision decision = requests.beforeRequest(lease);
        if (decision instanceof SourceRequests.WaitUntil wait) return new Wait(wait.at());
        if (decision instanceof SourceRequests.Stop) return new Stopped();
        HttpRequest.Builder builder =
                HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30)).GET();
        headers.forEach(builder::header);
        HttpRequest request = builder.build();
        CompletableFuture<HttpResponse<byte[]>> pending =
                client.sendAsync(
                        request,
                        info ->
                                info.statusCode() >= 400
                                        ? discardBody()
                                        : HttpResponse.BodySubscribers.ofByteArray());
        try (var completion = new RequestCompletion(requests, lease)) {
            HttpResponse<byte[]> response = pending.get(30, TimeUnit.SECONDS);
            String retryAfter = response.headers().firstValue("Retry-After").orElse(null);
            if (response.statusCode() == 429) {
                throw new CollectionFailure(
                        new TaskLeases.Failure(TaskLeases.FailureKind.RATE_LIMITED, retryAfter));
            }
            if (response.statusCode() >= 500 && response.statusCode() <= 599) {
                throw new CollectionFailure(
                        new TaskLeases.Failure(
                                TaskLeases.FailureKind.TEMPORARY_SERVER, retryAfter));
            }
            if (response.statusCode() == 401 || response.statusCode() == 403) {
                throw new CollectionFailure(
                        new TaskLeases.Failure(TaskLeases.FailureKind.AUTHENTICATION, null));
            }
            return new Response(response);
        } catch (InterruptedException error) {
            pending.cancel(true);
            throw error;
        } catch (ExecutionException | TimeoutException error) {
            pending.cancel(true);
            throw new CollectionFailure(
                    new TaskLeases.Failure(TaskLeases.FailureKind.NETWORK, null));
        }
    }

    private record RequestCompletion(SourceRequests requests, TaskLeases.Lease lease)
            implements AutoCloseable {
        @Override
        public void close() {
            requests.afterRequest(lease);
        }
    }

    private static HttpResponse.BodySubscriber<byte[]> discardBody() {
        return new HttpResponse.BodySubscriber<>() {
            private final CompletableFuture<byte[]> body = new CompletableFuture<>();

            @Override
            public CompletionStage<byte[]> getBody() {
                return body;
            }

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                body.complete(new byte[0]);
                subscription.cancel();
            }

            @Override
            public void onNext(List<ByteBuffer> items) {}

            @Override
            public void onError(Throwable error) {
                body.completeExceptionally(error);
            }

            @Override
            public void onComplete() {
                body.complete(new byte[0]);
            }
        };
    }
}
