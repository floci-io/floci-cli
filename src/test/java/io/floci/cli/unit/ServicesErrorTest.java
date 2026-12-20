package io.floci.cli.unit;

import com.sun.net.httpserver.HttpServer;
import io.floci.cli.FlociCli;
import io.floci.cli.ProductProfile;
import io.floci.cli.commands.ServicesCommand;
import io.floci.cli.config.ProfileStore;
import io.floci.cli.docker.DockerClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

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

    /** Where the lookup finds a container that publishes the stub's port. */
    private String published() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    private Run run(String endpoint, String... args) {
        List<String> all = new ArrayList<>(List.of(args));
        all.addAll(List.of("--endpoint", endpoint));
        return run(FlociCli.buildCommandLine(new ProfileStore(tempDir)), all.toArray(String[]::new));
    }

    /** {@code services} of {@code product} against a docker where {@code ports} is what its container publishes, or no container. */
    private Run services(ProductProfile product, String ports, String... args) {
        DockerClient docker = new DockerClient() {
            @Override
            public Optional<ContainerInfo> inspectContainer(String name) {
                return ports == null ? Optional.empty() : Optional.of(new ContainerInfo("id", name, "image", "running", ports));
            }
        };
        return run(new CommandLine(new ServicesCommand(product, docker)), args);
    }

    private Run run(CommandLine cli, String... args) {
        PrintStream out = System.out;
        PrintStream err = System.err;
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outBuf));
        System.setErr(new PrintStream(errBuf));
        try {
            int exit = cli.execute(args);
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

        Run r = services(ProductProfile.AZ, server.getAddress().getPort() + "->4577/tcp", "--container", "floci-az-2");

        assertEquals(1, r.exit());
        assertEquals(List.of(
                "Error: Floci Azure at " + published() + " reports itself DOWN: servicebus: sidecar did not start.",
                "Check 'floci az logs --container floci-az-2' for the cause."), r.err());
    }

    /** A typed endpoint that the container publishes is still its server, and logs ignores --endpoint. */
    @Test
    void aDownEmulatorAtATypedEndpointPointsAtTheLogsOfTheContainerThatPublishesIt() {
        status = 503;
        body = "{\"status\":\"DOWN\",\"cloud\":\"az\",\"problems\":{\"servicebus\":\"sidecar did not start\"}}";

        Run r = services(ProductProfile.AZ, server.getAddress().getPort() + "->4577/tcp", "--endpoint", endpoint());

        assertEquals(1, r.exit());
        assertEquals(List.of(
                "Error: Floci Azure at " + endpoint() + " reports itself DOWN: servicebus: sidecar did not start.",
                "Check 'floci az logs' for the cause."), r.err());
    }

    /** logs reads the container, not the endpoint: with Compose there is no container of that name. */
    @Test
    void aDownEmulatorThatNoContainerServesPointsAtItsOwnLogs() {
        status = 503;
        body = "{\"status\":\"DOWN\",\"cloud\":\"az\",\"problems\":{\"servicebus\":\"sidecar did not start\"}}";

        Run r = services(ProductProfile.AZ, null, "--endpoint", endpoint());

        assertEquals(1, r.exit());
        assertEquals(List.of(
                "Error: Floci Azure at " + endpoint() + " reports itself DOWN: servicebus: sidecar did not start.",
                "Check that emulator's logs for the cause."), r.err());
    }

    /** A bare 'floci' runs the configured default product, which need not be AWS. */
    @Test
    void aDownAwsEmulatorNamesTheAwsTree() {
        status = 503;
        body = "{\"status\":\"DOWN\",\"cloud\":\"aws\",\"problems\":[\"s3: disk full\"]}";

        Run r = services(ProductProfile.AWS, server.getAddress().getPort() + "->4566/tcp");

        assertEquals(1, r.exit());
        assertEquals(List.of(
                "Error: Floci AWS at " + published() + " reports itself DOWN: s3: disk full.",
                "Check 'floci aws logs' for the cause."), r.err());
    }

    /** A 503 that says UP is no DOWN report, but an emulator answered: its logs say why, as for a DOWN. */
    @Test
    void a503ThatSaysUpPointsAtTheLogsOfTheSameInstance() {
        status = 503;
        body = "{\"status\":\"UP\",\"cloud\":\"az\",\"services\":{\"blob\":\"running\"}}";

        Run r = services(ProductProfile.AZ, server.getAddress().getPort() + "->4577/tcp",
                "--container", "floci-az-2", "--endpoint", endpoint());

        assertEquals(1, r.exit());
        assertEquals(List.of("Error: Floci Azure at " + endpoint() + " did not return 200.",
                "Check 'floci az logs --container floci-az-2' for the cause."), r.err());
    }

    @Test
    void a503ThatSaysUpThatNoContainerServesPointsAtItsOwnLogs() {
        status = 503;
        body = "{\"status\":\"UP\",\"cloud\":\"az\",\"services\":{\"blob\":\"running\"}}";

        Run r = services(ProductProfile.AZ, null, "--container", "floci-az-2", "--endpoint", endpoint());

        assertEquals(1, r.exit());
        assertEquals(List.of("Error: Floci Azure at " + endpoint() + " did not return 200.",
                "Check that emulator's logs for the cause."), r.err());
    }

    @Test
    void a503ThatSaysUpOnAwsNamesTheAwsTree() {
        status = 503;
        body = "{\"status\":\"UP\",\"cloud\":\"aws\",\"services\":{\"s3\":\"running\"}}";

        for (String format : List.of("text", "json")) {
            Run r = services(ProductProfile.AWS, server.getAddress().getPort() + "->4566/tcp", "-o", format);

            assertEquals(1, r.exit());
            assertEquals("", r.out());
            assertEquals(List.of("Error: Floci AWS at " + published() + " did not return 200.",
                    "Check 'floci aws logs' for the cause."), r.err());
        }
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
                "Is Floci AWS running? Try 'floci aws start --endpoint " + closed + "'."), r.err());
    }

    /** A 503 without the contract's status (a proxy with nothing behind it) is not an emulator reporting DOWN. */
    @Test
    void aForeign503StillSuggestsStart() {
        status = 503;
        body = "Service Unavailable";

        Run r = run(endpoint(), "services");

        assertEquals(1, r.exit());
        assertEquals(List.of("Error: Floci AWS at " + endpoint() + " did not return 200.",
                "Is Floci AWS running? Try 'floci aws start --endpoint " + endpoint() + "'."), r.err());
    }

    /** Only a 503 is an emulator saying it cannot serve: another error that says UP still suggests start. */
    @Test
    void anotherErrorThatSaysUpStillSuggestsStart() {
        status = 500;
        body = "{\"status\":\"UP\",\"cloud\":\"aws\",\"services\":{\"s3\":\"running\"}}";

        Run r = services(ProductProfile.AWS, null, "--endpoint", endpoint());

        assertEquals(1, r.exit());
        assertEquals(List.of("Error: Floci AWS at " + endpoint() + " did not return 200.",
                "Is Floci AWS running? Try 'floci aws start --endpoint " + endpoint() + "'."), r.err());
    }

    /** A 503 whose status is neither the contract's UP nor DOWN still suggests start. */
    @Test
    void a503WithAnotherStatusStillSuggestsStart() {
        status = 503;
        for (String other : List.of("OUT_OF_SERVICE", "up")) {
            body = "{\"status\":\"" + other + "\",\"cloud\":\"aws\"}";

            Run r = services(ProductProfile.AWS, null, "--endpoint", endpoint());

            assertEquals(1, r.exit());
            assertEquals(List.of("Error: Floci AWS at " + endpoint() + " did not return 200.",
                    "Is Floci AWS running? Try 'floci aws start --endpoint " + endpoint() + "'."), r.err());
        }
    }

    /** A 4xx is an answer too, even from a server that is not Floci. */
    @Test
    void a404WasStillReached() {
        status = 404;
        body = "Not Found";

        Run r = services(ProductProfile.AWS, null, "--endpoint", endpoint());

        assertEquals(1, r.exit());
        assertEquals(List.of("Error: Floci AWS at " + endpoint() + " did not return 200.",
                "Is Floci AWS running? Try 'floci aws start --endpoint " + endpoint() + "'."), r.err());
    }

    /** A redirect is an answer too: the client's message says so, not "Could not reach". */
    @Test
    void aRedirectPrintsTheClientsMessage() {
        status = 302;
        body = "<html></html>";

        Run r = services(ProductProfile.AWS, null, "--endpoint", endpoint());

        assertEquals(1, r.exit());
        assertEquals(List.of("Error: Server redirected /_floci/health to another address.",
                "Point --endpoint at the address Floci listens on."), r.err());
    }

    @Test
    void a200ThatIsNotJsonPrintsTheClientsMessage() {
        status = 200;
        body = "<html></html>";

        Run r = services(ProductProfile.AWS, null, "--endpoint", endpoint());

        assertEquals(1, r.exit());
        assertEquals(List.of("Error: The response from " + endpoint() + "/_floci/health is not JSON, so this may not be a Floci server.",
                "Run 'floci aws status --endpoint " + endpoint() + "' to check the emulator."), r.err());
    }

    /** An endpoint with a newline fails before any request: nothing answered. */
    @Test
    void anEndpointWithANewlineStillSuggestsStart() {
        String typed = endpoint() + "\n";

        for (String format : List.of("text", "json")) {
            Run r = services(ProductProfile.AWS, null, "--endpoint", typed, "-o", format);

            assertEquals(1, r.exit());
            assertEquals("", r.out());
            assertEquals(("Error: Could not reach Floci AWS at " + typed + ".\n"
                    + "Is Floci AWS running? Try 'floci aws start --endpoint '" + typed + "''.").lines().toList(), r.err());
        }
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
