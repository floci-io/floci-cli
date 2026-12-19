package io.floci.cli.unit;

import com.sun.net.httpserver.HttpServer;
import io.floci.cli.http.FlociException;
import io.floci.cli.http.FlociHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class FlociHttpWriteTest {
    private HttpServer server;
    private final CountDownLatch headersSent = new CountDownLatch(1);
    private final CountDownLatch releaseBody = new CountDownLatch(1);
    private final CountDownLatch observeCancellation = new CountDownLatch(1);
    private final CountDownLatch connectionClosed = new CountDownLatch(1);

    @AfterEach
    void stop() {
        observeCancellation.countDown();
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
                observeCancellation.await(45, TimeUnit.SECONDS);
                // Before cleanup releases the body, a cancelled HTTP/1.1 exchange has closed
                // its connection. An uncancelled request keeps consuming these chunks.
                byte[] chunk = new byte[1024];
                for (int i = 0; i < 1024; i++) {
                    exchange.getResponseBody().write(chunk);
                    exchange.getResponseBody().flush();
                }
            } catch (IOException e) {
                connectionClosed.countDown();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                try {
                    releaseBody.await(45, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                exchange.close();
            }
        });
        server.start();
        return new FlociHttpClient("http://127.0.0.1:" + server.getAddress().getPort());
    }

    private void assertRequestWasCancelled() throws Exception {
        observeCancellation.countDown();
        assertTrue(connectionClosed.await(3, TimeUnit.SECONDS),
                "the server must observe cancellation before cleanup releases the response body");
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
}
