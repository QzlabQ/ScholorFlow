package org.scholarflow.worker.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.scholarflow.collection.api.CollectionFailure;
import org.scholarflow.collection.api.SourceHttpClient;
import org.scholarflow.collection.api.SourceRequests;
import org.scholarflow.collection.api.TaskLeases;

class SourceHttpClientTest {
    private final TaskLeases.Lease lease =
            new TaskLeases.Lease(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), null);

    @Test
    void waitsWithoutSendingAndClassifiesRateLimit() throws Exception {
        var requests = mock(SourceRequests.class);
        Instant until = Instant.parse("2026-12-26T08:01:30Z");
        when(requests.beforeRequest(lease))
                .thenReturn(new SourceRequests.WaitUntil(until), new SourceRequests.Ready());
        var received = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    received.incrementAndGet();
                    exchange.getResponseHeaders().add("Retry-After", "90");
                    exchange.sendResponseHeaders(429, -1);
                    exchange.close();
                });
        server.start();
        try {
            var client = new SourceHttpClient(requests);
            URI address = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            assertThat(client.get(lease, address)).isEqualTo(new SourceHttpClient.Wait(until));
            assertThat(received).hasValue(0);
            assertThatThrownBy(() -> client.get(lease, address))
                    .isInstanceOfSatisfying(
                            CollectionFailure.class,
                            error -> {
                                assertThat(error.failure().kind())
                                        .isEqualTo(TaskLeases.FailureKind.RATE_LIMITED);
                                assertThat(error.failure().retryAfter()).isEqualTo("90");
                            });
            assertThat(received).hasValue(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void keepsRateLimitHeadersWhenResponseBodyBreaks() throws Exception {
        var requests = mock(SourceRequests.class);
        when(requests.beforeRequest(lease)).thenReturn(new SourceRequests.Ready());
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    exchange.getResponseHeaders().add("Retry-After", "90");
                    exchange.sendResponseHeaders(429, 100);
                    exchange.getResponseBody().write(1);
                    exchange.close();
                });
        server.start();
        try {
            URI address = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            assertThatThrownBy(() -> new SourceHttpClient(requests).get(lease, address))
                    .isInstanceOfSatisfying(
                            CollectionFailure.class,
                            error -> {
                                assertThat(error.failure().kind())
                                        .isEqualTo(TaskLeases.FailureKind.RATE_LIMITED);
                                assertThat(error.failure().retryAfter()).isEqualTo("90");
                            });
        } finally {
            server.stop(0);
        }
    }

    @Test
    void keepsRateLimitFailureWhenCompletionAuditFails() throws Exception {
        var requests = mock(SourceRequests.class);
        when(requests.beforeRequest(lease)).thenReturn(new SourceRequests.Ready());
        var auditFailure = new IllegalStateException("completion audit unavailable");
        doThrow(auditFailure).when(requests).afterRequest(lease);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    exchange.getResponseHeaders().add("Retry-After", "90");
                    exchange.sendResponseHeaders(429, -1);
                    exchange.close();
                });
        server.start();
        try {
            URI address = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            assertThatThrownBy(() -> new SourceHttpClient(requests).get(lease, address))
                    .isInstanceOfSatisfying(
                            CollectionFailure.class,
                            error -> {
                                assertThat(error.failure().kind())
                                        .isEqualTo(TaskLeases.FailureKind.RATE_LIMITED);
                                assertThat(error.failure().retryAfter()).isEqualTo("90");
                                assertThat(error.getSuppressed()).containsExactly(auditFailure);
                            });
        } finally {
            server.stop(0);
        }
    }

    @Test
    void boundsTheWholeResponseBodyRead() throws Exception {
        var requests = mock(SourceRequests.class);
        when(requests.beforeRequest(lease)).thenReturn(new SourceRequests.Ready());
        var release = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    exchange.sendResponseHeaders(200, 100);
                    exchange.getResponseBody().write(1);
                    exchange.getResponseBody().flush();
                    try {
                        release.await(40, TimeUnit.SECONDS);
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                    } finally {
                        exchange.close();
                    }
                });
        server.start();
        try {
            URI address = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            assertThatThrownBy(() -> new SourceHttpClient(requests).get(lease, address))
                    .isInstanceOfSatisfying(
                            CollectionFailure.class,
                            error ->
                                    assertThat(error.failure().kind())
                                            .isEqualTo(TaskLeases.FailureKind.NETWORK));
        } finally {
            release.countDown();
            server.stop(0);
        }
    }
}
