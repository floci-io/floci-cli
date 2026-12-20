package io.floci.cli.unit;

import com.sun.net.httpserver.HttpServer;
import io.floci.cli.http.FlociException;
import io.floci.cli.http.FlociHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;

import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class FlociHttpWriteTest {
    private HttpServer server;
    private final CountDownLatch headersSent = new CountDownLatch(1);
    private final CountDownLatch releaseBody = new CountDownLatch(1);
    private final RecordingHttpClient transport = new RecordingHttpClient();

    @AfterEach
    void stop() {
        releaseBody.countDown();
        if (server != null) server.stop(0);
    }

    private FlociHttpClient stalledServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write('{');
            exchange.getResponseBody().flush();
            headersSent.countDown();
            try {
                releaseBody.await(45, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        return new FlociHttpClient("http://127.0.0.1:" + server.getAddress().getPort(), "/_floci", transport);
    }

    private void assertRequestWasCancelled() {
        assertNotNull(transport.response, "a real HTTP request was submitted");
        assertTrue(transport.cancellationRequested.get(),
                "the client must request cancellation before server cleanup releases the body");
        assertTrue(transport.interruptRequested.get(), "cancellation must interrupt the exchange");
    }

    private void write(FlociHttpClient client, String method) throws FlociException {
        if (method.equals("POST")) client.resetState();
        else client.deleteSnapshot("sample");
    }

    @ParameterizedTest
    @ValueSource(strings = {"POST", "DELETE"})
    void aStalledResponseBodyCannotOutliveTheWriteDeadline(String method) throws Exception {
        FlociHttpClient client = stalledServer();
        long started = System.nanoTime();
        int expectedSeconds = method.equals("POST") ? 30 : 10;
        FlociException failure = assertTimeoutPreemptively(Duration.ofSeconds(expectedSeconds + 4),
                () -> assertThrows(FlociException.class, () -> write(client, method)));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertEquals(0, headersSent.getCount(), "the body stalled after headers, not before");
        assertTrue(elapsedMs >= expectedSeconds * 1000L - 1000, "deadline was not shortened: " + elapsedMs);
        assertTrue(failure.getMessage().contains("No complete response"), failure.getMessage());
        assertTrue(failure.getMessage().contains(expectedSeconds * 1000 + " ms"), failure.getMessage());
        assertRequestWasCancelled();
    }

    @ParameterizedTest
    @ValueSource(strings = {"POST", "DELETE"})
    void interruptionStopsTheWriteAndRestoresTheFlag(String method) throws Exception {
        FlociHttpClient client = stalledServer();
        AtomicBoolean interrupted = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                write(client, method);
            } catch (Throwable e) {
                failure.set(e);
                interrupted.set(Thread.currentThread().isInterrupted());
            }
        });
        worker.start();
        try {
            assertTrue(headersSent.await(5, TimeUnit.SECONDS));
            worker.interrupt();
            worker.join(2000);
            assertFalse(worker.isAlive(), "interruption must stop waiting for the body");
            assertInstanceOf(FlociException.class, failure.get());
            assertTrue(failure.get().getMessage().contains("Request interrupted"));
            assertTrue(interrupted.get());
            assertRequestWasCancelled();
        } finally {
            releaseBody.countDown();
            worker.interrupt();
            worker.join(2000);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"POST", "DELETE"})
    void aClosedPortNamesTheEndpointInsteadOfNull(String method) throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) { port = socket.getLocalPort(); }
        String endpoint = "http://127.0.0.1:" + port;
        FlociException failure = assertThrows(FlociException.class,
                () -> write(new FlociHttpClient(endpoint), method));
        assertTrue(failure.getMessage().contains("Connection refused at " + endpoint), failure.getMessage());
        assertTrue(failure.getMessage().contains("floci status"), failure.getMessage());
        assertFalse(failure.getMessage().contains("null"), failure.getMessage());
    }
    /** Records cancellation requests on futures backed by a real client and local server. */
    private static final class RecordingHttpClient extends HttpClient {
        private final HttpClient delegate = HttpClient.newBuilder()
                .version(Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();
        private volatile CompletableFuture<?> response;
        private final AtomicBoolean cancellationRequested = new AtomicBoolean();
        private final AtomicBoolean interruptRequested = new AtomicBoolean();

        @Override public Optional<CookieHandler> cookieHandler() { return delegate.cookieHandler(); }
        @Override public Optional<Duration> connectTimeout() { return delegate.connectTimeout(); }
        @Override public Redirect followRedirects() { return delegate.followRedirects(); }
        @Override public Optional<ProxySelector> proxy() { return delegate.proxy(); }
        @Override public SSLContext sslContext() { return delegate.sslContext(); }
        @Override public SSLParameters sslParameters() { return delegate.sslParameters(); }
        @Override public Optional<Authenticator> authenticator() { return delegate.authenticator(); }
        @Override public Version version() { return delegate.version(); }
        @Override public Optional<Executor> executor() { return delegate.executor(); }

        @Override
        public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
                throws IOException, InterruptedException {
            return delegate.send(request, handler);
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            return track(delegate.sendAsync(request, handler));
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> handler,
                                                               HttpResponse.PushPromiseHandler<T> pushHandler) {
            return track(delegate.sendAsync(request, handler, pushHandler));
        }

        private <T> CompletableFuture<HttpResponse<T>> track(CompletableFuture<HttpResponse<T>> actual) {
            // Record cancellation and propagate it to the real HTTP exchange. Assertions do
            // not depend on how its future or TCP connection finishes.
            CompletableFuture<HttpResponse<T>> tracked = new CompletableFuture<>() {
                @Override
                public boolean cancel(boolean mayInterruptIfRunning) {
                    cancellationRequested.set(true);
                    interruptRequested.set(mayInterruptIfRunning);
                    boolean cancelled = super.cancel(mayInterruptIfRunning);
                    actual.cancel(mayInterruptIfRunning);
                    return cancelled;
                }
            };
            actual.whenComplete((result, failure) -> {
                if (failure == null) tracked.complete(result);
                else tracked.completeExceptionally(failure);
            });
            response = tracked;
            return tracked;
        }
    }
}
