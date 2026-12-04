package io.floci.cli.unit;

import com.sun.net.httpserver.HttpServer;
import io.floci.cli.FlociCli;
import io.floci.cli.config.ProfileStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** What floci services says when the endpoint cannot list services, against a stub emulator. */
class ServicesErrorTest {

    @TempDir
    Path tempDir;

    private HttpServer server;
    private volatile int status;
    private volatile String body;

    private record Run(int exit, String out, List<String> err) {}

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/_floci/health", exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private String endpoint() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private Run run(String endpoint, String... args) {
        List<String> all = new ArrayList<>(List.of(args));
        all.addAll(List.of("--endpoint", endpoint));
        PrintStream out = System.out;
        PrintStream err = System.err;
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outBuf));
        System.setErr(new PrintStream(errBuf));
        try {
            int exit = FlociCli.buildCommandLine(new ProfileStore(tempDir)).execute(all.toArray(String[]::new));
            return new Run(exit, outBuf.toString(), errBuf.toString().lines().toList());
        } finally {
            System.setOut(out);
            System.setErr(err);
        }
    }

    /** Another emulator on the port is named, as wait does: starting the default instance cannot help. */
    @Test
    void anotherEmulatorAnsweringIsNamed() {
        status = 200;
        body = "{\"status\":\"UP\",\"cloud\":\"gcp\",\"version\":\"0.14.0\",\"services\":{\"gcs\":\"running\"}}";

        Run r = run(endpoint(), "services", "-o", "json");

        assertEquals(1, r.exit());
        assertEquals("", r.out());
        assertEquals(List.of(
                "Error: port " + server.getAddress().getPort() + " answered as floci-gcp, expected floci (aws).",
                "Use 'floci gcp' commands for that emulator, or point --endpoint at the floci one."), r.err());
    }

    /** floci-az answers DOWN with a 503 and a problems map when a service cannot serve. */
    @Test
    void aDownEmulatorPointsAtTheLogsOfTheSameInstance() {
        status = 503;
        body = "{\"status\":\"DOWN\",\"cloud\":\"az\",\"version\":\"0.18.0\",\"services\":{\"blob\":\"running\"},"
                + "\"problems\":{\"servicebus\":\"sidecar did not start\"}}";

        Run r = run(endpoint(), "az", "services", "--container", "floci-az-2");

        assertEquals(1, r.exit());
        assertEquals(List.of(
                "Error: Floci Azure at " + endpoint() + " reports itself DOWN: servicebus: sidecar did not start.",
                "Check 'floci az logs --container floci-az-2 --endpoint " + endpoint() + "' for the cause."), r.err());
    }

    @Test
    void nothingListeningStillSuggestsStart() throws Exception {
        String closed;
        try (ServerSocket socket = new ServerSocket(0)) {
            closed = "http://127.0.0.1:" + socket.getLocalPort();
        }

        Run r = run(closed, "services");

        assertEquals(1, r.exit());
        assertEquals(List.of("Error: Could not reach Floci AWS at " + closed + ".",
                "Is Floci AWS running? Try 'floci start --endpoint " + closed + "'."), r.err());
    }

    /** A 503 without the contract's status (a proxy with nothing behind it) is not an emulator reporting DOWN. */
    @Test
    void aForeign503StillSuggestsStart() {
        status = 503;
        body = "Service Unavailable";

        Run r = run(endpoint(), "services");

        assertEquals(1, r.exit());
        assertEquals(List.of("Error: Could not reach Floci AWS at " + endpoint() + ".",
                "Is Floci AWS running? Try 'floci start --endpoint " + endpoint() + "'."), r.err());
    }

    @Test
    void anEmulatorThatIsUpStillListsItsServices() {
        status = 200;
        body = "{\"status\":\"UP\",\"cloud\":\"aws\",\"services\":{\"s3\":\"running\",\"sqs\":\"running\"}}";

        Run r = run(endpoint(), "services");

        assertEquals(0, r.exit());
        assertEquals(List.of(), r.err());
        assertTrue(r.out().contains("s3") && r.out().contains("sqs") && r.out().contains("(2 enabled)"), r.out());
    }
}
