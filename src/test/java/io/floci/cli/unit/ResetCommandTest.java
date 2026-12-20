package io.floci.cli.unit;

import com.sun.net.httpserver.HttpServer;
import io.floci.cli.FlociCli;
import io.floci.cli.ProductProfile;
import io.floci.cli.commands.ResetCommand;
import io.floci.cli.config.ProfileDefaultValueProvider;
import io.floci.cli.config.ProfileStore;
import io.floci.cli.docker.DockerClient;
import io.floci.cli.docker.DockerClient.DockerHost;
import io.floci.cli.docker.DockerClient.Kind;
import io.floci.cli.docker.DockerException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** BL-064: floci reset against a stub emulator. */
class ResetCommandTest {

    @TempDir
    Path tempDir;

    private HttpServer server;
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final AtomicInteger status = new AtomicInteger(200);

    private record Run(int exit, String out, String err) {}

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
            byte[] body = "{\"status\":\"OK\"}".getBytes(StandardCharsets.UTF_8);
            if (status.get() == 200) {
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            } else {
                exchange.sendResponseHeaders(status.get(), -1);
            }
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private Run run(String... args) {
        List<String> all = new ArrayList<>(List.of(args));
        all.addAll(List.of("--endpoint", "http://127.0.0.1:" + server.getAddress().getPort(),
                "--container", "floci-reset-test-none"));
        PrintStream out = System.out;
        PrintStream err = System.err;
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outBuf));
        System.setErr(new PrintStream(errBuf));
        try {
            int exit = FlociCli.buildCommandLine(new ProfileStore(tempDir)).execute(all.toArray(String[]::new));
            return new Run(exit, outBuf.toString(), errBuf.toString());
        } finally {
            System.setOut(out);
            System.setErr(err);
        }
    }

    @Test
    void yesPostsToTheProductsResetEndpoint() {
        Run r = run("gcp", "reset", "--yes");

        assertEquals(0, r.exit(), r.err());
        // The first control call probes the contract health path; a 200 there keeps /_floci.
        assertEquals(List.of("GET /_floci/health", "POST /_floci/state/reset"), requests);
        assertTrue(r.out().contains("state reset"), r.out());
    }

    @Test
    void structuredOutputReportsTheReset() {
        Run r = run("reset", "-y", "-o", "json");

        assertEquals(0, r.exit(), r.err());
        assertEquals(List.of("POST /_floci/state/reset"), requests);
        assertTrue(r.out().contains("\"reset\" : true") || r.out().contains("\"reset\":true"), r.out());
    }

    /** Nobody to ask: without --yes nothing is deleted and the exit code says it was a usage problem. */
    @Test
    void withoutATerminalItNeedsYes() {
        Run r = run("oci", "reset");

        assertEquals(2, r.exit());
        assertTrue(r.err().contains("Pass --yes"), r.err());
        assertEquals(List.of(), requests, "nothing was reset");
    }

    @Test
    void aServerWithoutTheEndpointSaysResetIsNotAvailable() {
        status.set(404);

        Run r = run("az", "reset", "--yes");

        assertEquals(1, r.exit());
        assertTrue(r.err().contains("not available"), r.err());
        assertTrue(r.err().contains("floci-az"), r.err());
        // floci-az before 0.18.0 resets on /_admin/reset: tried once, after the contract 404.
        assertEquals(List.of("POST /_floci/state/reset", "POST /_admin/reset"), requests);
    }

    // ---- which server a reset acts on -------------------------------------------------------

    private static final DockerHost LOCAL = new DockerHost(Kind.UNIX, "/var/run/docker.sock", null);

    private static DockerClient dockerWith(String name, String state, String ports) {
        return dockerWith(name, state, ports, LOCAL);
    }

    /** A docker reached through {@code daemon} that holds one container. */
    private static DockerClient dockerWith(String name, String state, String ports, DockerHost daemon) {
        return new DockerClient() {
            @Override
            public Optional<ContainerInfo> inspectContainer(String asked) {
                return asked.equals(name)
                        ? Optional.of(new ContainerInfo("abc", name, "floci/floci:latest", state, ports))
                        : Optional.empty();
            }

            @Override
            public DockerHost daemonHost() {
                return daemon;
            }
        };
    }

    private static final ResetCommand.Prompt NOBODY = new ResetCommand.Prompt() {
        @Override
        public boolean available() {
            return false;
        }

        @Override
        public String ask(String question) {
            throw new AssertionError("nobody to ask");
        }
    };

    private static ResetCommand.Target targetOf(DockerClient docker, String... args) {
        ResetCommand reset = new ResetCommand(ProductProfile.AWS, docker, NOBODY);
        new CommandLine(reset).parseArgs(args);
        return reset.target();
    }

    /** A typed --endpoint is the server to reset, even with a local container of the same name running. */
    @Test
    void aTypedEndpointIsNeverReplacedByALocalContainer() {
        DockerClient local = dockerWith("floci", "running", "14566->4566/tcp");

        ResetCommand.Target target = targetOf(local, "--endpoint", "http://remote-host:4566");

        assertEquals("http://remote-host:4566", target.endpoint());
        assertNull(target.error());
    }

    private ResetCommand.Target targetWithProfile(DockerClient docker, String yaml, String... args) throws Exception {
        Files.createDirectories(tempDir);
        Files.writeString(tempDir.resolve("p.yaml"), yaml);
        ResetCommand reset = new ResetCommand(ProductProfile.AWS, docker, NOBODY);
        List<String> all = new ArrayList<>(List.of("--profile", "p"));
        all.addAll(List.of(args));
        new CommandLine(reset)
                .setDefaultValueProvider(new ProfileDefaultValueProvider(new ProfileStore(tempDir)))
                .parseArgs(all.toArray(String[]::new));
        return reset.target();
    }

    /**
     * BL-084: an endpoint from a profile names a server, and a container that happens to run
     * locally under the default name must never take its place. A created profile also carries
     * that default container name, so when the two are different servers nothing is reset.
     */
    @Test
    void anEndpointFromAProfileIsNeverReplacedByTheLocalDefaultContainer() throws Exception {
        DockerClient local = dockerWith("floci", "running", "4566->4566/tcp");

        ResetCommand.Target target = targetWithProfile(local, "container: floci\nendpoint: http://remote-host:4566\n");

        assertNull(target.endpoint(), "neither server is picked");
        assertTrue(target.error().contains("The configured endpoint is http://remote-host:4566"), target.error());
        assertTrue(target.error().contains("container 'floci' is running at http://localhost:4566"), target.error());
        assertTrue(target.error().contains("so nothing was reset."), target.error());
        assertTrue(target.error().contains("Pass --endpoint <url> or --container <name>"), target.error());
    }

    /** The same holds with the container name left out of the profile, or a local port that differs. */
    @ParameterizedTest
    @ValueSource(strings = {"endpoint: http://remote-host:4566\n", "endpoint: http://localhost:14566\n",
            "container: floci\nendpoint: http://localhost:14566\nport: 14566\n"})
    void aRunningDefaultContainerThatIsAnotherServerStopsTheReset(String yaml) throws Exception {
        ResetCommand.Target target = targetWithProfile(dockerWith("floci", "running", "4566->4566/tcp"), yaml);

        assertNull(target.endpoint(), yaml);
        assertTrue(target.error().contains("They are different servers, so nothing was reset."), target.error());
    }

    /** No local container to contradict it: the endpoint the profile names is the server. */
    @ParameterizedTest
    @CsvSource({"something-else, running, ''", "floci, exited, ''", "floci, running, '18080->8080/tcp'"})
    void anEndpointFromAProfileIsUsedWhenNoLocalContainerContradictsIt(String name, String state, String ports) throws Exception {
        ResetCommand.Target target = targetWithProfile(dockerWith(name, state, ports), "endpoint: http://remote-host:4566\n");

        assertNull(target.error(), target.error());
        assertEquals("http://remote-host:4566", target.endpoint());
    }

    /** The endpoint and the running container are one server: the profile is consistent, reset goes ahead. */
    @ParameterizedTest
    @ValueSource(strings = {"http://localhost:14566", "http://127.0.0.1:14566", "http://localhost.floci.io:14566", "http://localhost:14566/"})
    void anEndpointThatIsTheRunningContainerIsUsed(String endpoint) throws Exception {
        ResetCommand.Target target = targetWithProfile(dockerWith("floci", "running", "14566->4566/tcp"),
                "container: floci\nport: 14566\nendpoint: " + endpoint + "\n");

        assertNull(target.error(), target.error());
        assertEquals(endpoint, target.endpoint());
    }

    @Test
    void forALocalDaemonTheSameServerIsTheSamePortOnThisMachine() {
        assertTrue(ResetCommand.sameServer("http://localhost:4566", "http://127.0.0.1:4566", LOCAL));
        assertTrue(ResetCommand.sameServer("http://localhost:4566", "https://localhost:4566/", LOCAL));
        assertFalse(ResetCommand.sameServer("http://localhost:4566", "http://localhost:14566", LOCAL));
        assertFalse(ResetCommand.sameServer("http://localhost:4566", "http://remote-host:4566", LOCAL));
        assertFalse(ResetCommand.sameServer("http://localhost:4566", "not a url", LOCAL));
    }

    /** A remote daemon publishes the port on its own machine: that host, not this one, is the server's. */
    @ParameterizedTest
    @CsvSource({
            "ssh://deploy@remote-host,     http://remote-host:14566, true",
            "tcp://remote-host:2375,       http://remote-host:14566, true",
            "tcp://remote-host:2375,       http://REMOTE-HOST:14566/, true",
            "ssh://deploy@remote-host,     http://localhost:14566,   false",
            "ssh://deploy@remote-host,     http://other-host:14566,  false",
            "ssh://deploy@remote-host,     http://remote-host:4566,  false"})
    void forARemoteDaemonTheSameServerIsTheSamePortOnTheDaemonsHost(String dockerHost, String endpoint, boolean same) {
        DockerHost remote = DockerClient.parseDockerHost(dockerHost, null, "Linux");

        assertEquals(same, ResetCommand.sameServer("http://localhost:14566", endpoint, remote));
    }

    /** Docker on this machine reached over TCP is local: its published ports are this machine's. */
    @ParameterizedTest
    @CsvSource({
            "tcp://127.0.0.1:2375, false",
            "tcp://localhost:2375, false",
            "tcp://[::1]:2376, false",
            "unix:///var/run/docker.sock, false",
            "tcp://remote-host:2375, true",
            "ssh://deploy@remote-host, true",
            "ssh://user@127.0.0.1:2222, true",
            "ssh://localhost, true",
            "tcp://192.168.1.20:2375, true"})
    void onlyADaemonOnAnotherMachineIsRemote(String dockerHost, boolean remote) {
        assertEquals(remote, ResetCommand.isRemote(DockerClient.parseDockerHost(dockerHost, null, "Linux")));
    }

    @Test
    void aLocalTcpDaemonResetsItsContainerLikeASocketOne() throws Exception {
        DockerHost localTcp = DockerClient.parseDockerHost("tcp://127.0.0.1:2375", null, "Linux");

        ResetCommand.Target plain = targetOf(dockerWith("floci", "running", "4566->4566/tcp", localTcp));
        ResetCommand.Target withProfile = targetWithProfile(dockerWith("floci", "running", "14566->4566/tcp", localTcp),
                "container: floci\nport: 14566\nendpoint: http://localhost:14566\n");

        assertEquals("http://localhost:4566", plain.endpoint());
        assertNull(withProfile.error(), withProfile.error());
        assertEquals("http://localhost:14566", withProfile.endpoint());
        assertTrue(ResetCommand.sameServer("http://localhost:14566", "http://localhost:14566", localTcp));
    }

    /** SSH to a loopback address is a forwarded port to somewhere else: never reset through localhost. */
    @Test
    void anSshDaemonOnALoopbackAddressIsStillRemote() {
        DockerHost forwarded = DockerClient.parseDockerHost("ssh://user@127.0.0.1:2222", null, "Linux");

        ResetCommand.Target target = targetOf(dockerWith("floci", "running", "4566->4566/tcp", forwarded));

        assertNull(target.endpoint());
        assertTrue(target.error().contains("runs on the remote Docker host ssh://user@127.0.0.1:2222"), target.error());
    }

    /** A profile for an instance on a remote Docker host: its endpoint and its container are one server. */
    @Test
    void aRemoteInstanceWhoseEndpointMatchesIsReset() throws Exception {
        DockerHost remote = DockerClient.parseDockerHost("ssh://deploy@remote-host", null, "Linux");

        ResetCommand.Target target = targetWithProfile(dockerWith("floci", "running", "14566->4566/tcp", remote),
                "container: floci\nport: 14566\nendpoint: http://remote-host:14566\n");

        assertNull(target.error(), target.error());
        assertEquals("http://remote-host:14566", target.endpoint());
    }

    /** On a remote daemon 'localhost:<port>' is this machine, not the container: without an endpoint nothing is reset. */
    @ParameterizedTest
    @ValueSource(strings = {"floci", "floci-b"})
    void aRemoteContainerWithoutAnEndpointResetsNothing(String container) {
        DockerHost remote = DockerClient.parseDockerHost("tcp://remote-host:2375", null, "Linux");
        List<String> args = container.equals("floci") ? List.of() : List.of("--container", container);

        ResetCommand.Target target = targetOf(dockerWith(container, "running", "4566->4566/tcp", remote), args.toArray(String[]::new));

        assertNull(target.endpoint());
        assertTrue(target.error().contains("runs on the remote Docker host tcp://remote-host:2375"), target.error());
        assertTrue(target.error().contains("Pass --endpoint <url>"), target.error());
    }

    /**
     * A profile that names a container, even one with the default name, has selected it: when it is
     * not running, the profile's endpoint is not a fallback and nothing is reset.
     */
    @ParameterizedTest
    @CsvSource({"something-else, running, not found", "floci, exited, is not running"})
    void aContainerFromAProfileMustBeRunningEvenWithTheDefaultName(String name, String state, String reason) throws Exception {
        ResetCommand.Target target = targetWithProfile(dockerWith(name, state, ""),
                "container: floci\nendpoint: http://remote-host:4566\n");

        assertNull(target.endpoint());
        assertTrue(target.error().contains("Container 'floci' " + reason), target.error());
        assertTrue(target.error().contains("so nothing was reset."), target.error());
    }

    /** The environment selects a container the same way a profile does. */
    @Test
    void aContainerFromTheEnvironmentMustBeRunningToo() {
        ResetCommand reset = new ResetCommand(ProductProfile.AWS, dockerWith("something-else", "running", ""), NOBODY,
                Map.of("FLOCI_CONTAINER", "floci", "FLOCI_ENDPOINT", "http://remote-host:4566")::get);
        new CommandLine(reset).parseArgs();

        ResetCommand.Target target = reset.target();

        assertNull(target.endpoint());
        assertTrue(target.error().contains("Container 'floci' not found, so nothing was reset."), target.error());
    }

    /** FLOCI_ENDPOINT alone names a server, like an endpoint-only profile. */
    @Test
    void anEndpointFromTheEnvironmentIsUsedAsGiven() {
        ResetCommand reset = new ResetCommand(ProductProfile.AWS, dockerWith("something-else", "running", ""), NOBODY,
                Map.of("FLOCI_ENDPOINT", "http://remote-host:4566")::get);
        new CommandLine(reset).parseArgs();

        assertEquals("http://remote-host:4566", reset.target().endpoint());
    }

    /** When docker cannot be asked, nothing contradicts the endpoint the user configured. */
    @Test
    void aDockerFailureDoesNotOverrideAConfiguredEndpoint() throws Exception {
        DockerClient broken = new DockerClient() {
            @Override
            public Optional<ContainerInfo> inspectContainer(String name) throws DockerException {
                throw new DockerException("Cannot connect to the Docker daemon");
            }
        };

        assertEquals("http://remote-host:4566", targetWithProfile(broken, "endpoint: http://remote-host:4566\n").endpoint());
    }

    /** A profile's container and its endpoint have to be one server, whatever the container is called. */
    @Test
    void aProfileWhoseContainerAndEndpointDisagreeResetsNothing() throws Exception {
        ResetCommand.Target target = targetWithProfile(dockerWith("floci-b", "running", "24566->4566/tcp"),
                "container: floci-b\nendpoint: http://localhost:14566\n");

        assertNull(target.endpoint());
        assertTrue(target.error().contains("container 'floci-b' is running at http://localhost:24566"), target.error());
        assertTrue(target.error().contains("They are different servers, so nothing was reset."), target.error());
    }

    /** A profile made by 'config profile create --container --port' keeps the default endpoint: no conflict. */
    @Test
    void aProfileWithTheDefaultEndpointIsFoundThroughItsContainer() throws Exception {
        ResetCommand.Target target = targetWithProfile(dockerWith("floci-b", "running", "24566->4566/tcp"),
                "container: floci-b\nport: 24566\nendpoint: http://localhost:4566\n");

        assertNull(target.error(), target.error());
        assertEquals("http://localhost:24566", target.endpoint());
    }

    /** A typed flag wins over the profile's endpoint, as everywhere else. */
    @Test
    void typedFlagsWinOverAProfilesEndpoint() throws Exception {
        String yaml = "endpoint: http://remote-host:4566\n";

        ResetCommand.Target typedEndpoint = targetWithProfile(dockerWith("floci", "running", "4566->4566/tcp"), yaml,
                "--endpoint", "http://other-host:4566");
        ResetCommand.Target typedContainer = targetWithProfile(dockerWith("floci-b", "running", "24566->4566/tcp"), yaml,
                "--container", "floci-b");

        assertEquals("http://other-host:4566", typedEndpoint.endpoint());
        assertEquals("http://localhost:24566", typedContainer.endpoint());
    }

    /** The environment's endpoint counts the same way; what matters is that it is not the default. */
    @ParameterizedTest
    @CsvSource({
            "http://remote-host:4566, true",
            "http://localhost:14566, true",
            "https://localhost:4566, true",
            "http://localhost:4566, false",
            "http://localhost:4566/, false",
            "' http://localhost:4566// ', false"})
    void anEndpointOtherThanTheDefaultNamesAServer(String endpoint, boolean names) {
        assertEquals(names, ResetCommand.namesAServer(endpoint, ProductProfile.AWS));
    }

    @Test
    void eachProductHasItsOwnDefaultEndpoint() {
        assertFalse(ResetCommand.namesAServer("http://localhost:4588", ProductProfile.GCP));
        assertTrue(ResetCommand.namesAServer("http://localhost:4566", ProductProfile.GCP));
        assertFalse(ResetCommand.namesAServer(null, ProductProfile.OCI));
    }

    /** End to end with --yes: the request goes to the profile's server, not to the local container's port. */
    @Test
    void yesWithAProfileEndpointPostsToThatEndpoint() throws Exception {
        Files.createDirectories(tempDir);
        Files.writeString(tempDir.resolve("p.yaml"), "endpoint: http://127.0.0.1:" + server.getAddress().getPort() + "\n");
        // A stopped container of the default name does not contradict the profile's endpoint.
        ResetCommand reset = new ResetCommand(ProductProfile.AWS, dockerWith("floci", "exited", ""), NOBODY);
        PrintStream out = System.out;
        PrintStream err = System.err;
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        System.setOut(new PrintStream(new ByteArrayOutputStream()));
        System.setErr(new PrintStream(errBuf));
        int exit;
        try {
            exit = new CommandLine(reset)
                    .setDefaultValueProvider(new ProfileDefaultValueProvider(new ProfileStore(tempDir)))
                    .execute("--yes", "--profile", "p");
        } finally {
            System.setOut(out);
            System.setErr(err);
        }

        assertEquals(0, exit, errBuf.toString());
        assertEquals(List.of("POST /_floci/state/reset"), requests);
    }

    /** End to end with --yes: two different servers, no request at all. */
    @Test
    void yesWithAContradictingLocalContainerSendsNothing() throws Exception {
        Files.createDirectories(tempDir);
        Files.writeString(tempDir.resolve("p.yaml"), "endpoint: http://127.0.0.1:" + server.getAddress().getPort() + "\n");
        int elsewhere;
        try (ServerSocket socket = new ServerSocket(0)) {
            elsewhere = socket.getLocalPort();
        }
        ResetCommand reset = new ResetCommand(ProductProfile.AWS,
                dockerWith("floci", "running", elsewhere + "->4566/tcp"), NOBODY);
        PrintStream out = System.out;
        PrintStream err = System.err;
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        System.setOut(new PrintStream(new ByteArrayOutputStream()));
        System.setErr(new PrintStream(errBuf));
        int exit;
        try {
            exit = new CommandLine(reset)
                    .setDefaultValueProvider(new ProfileDefaultValueProvider(new ProfileStore(tempDir)))
                    .execute("--yes", "--profile", "p");
        } finally {
            System.setOut(out);
            System.setErr(err);
        }

        assertEquals(1, exit);
        assertEquals(List.of(), requests, "nothing was reset");
        assertTrue(errBuf.toString().contains("They are different servers"), errBuf.toString());
    }

    @Test
    void theDefaultContainerIsFoundThroughItsPortMapping() {
        ResetCommand.Target target = targetOf(dockerWith("floci", "running", "14566->4566/tcp"));

        assertEquals("http://localhost:14566", target.endpoint());
    }

    /** A container the user chose and that is not there must not fall back to the default instance. */
    @Test
    void aChosenContainerThatIsMissingResetsNothing() {
        ResetCommand.Target target = targetOf(dockerWith("floci", "running", "4566->4566/tcp"),
                "--container", "floci-team-b");

        assertNull(target.endpoint());
        assertTrue(target.error().contains("Container 'floci-team-b' not found, so nothing was reset."), target.error());
        assertTrue(target.error().contains("floci aws status --container floci-team-b"), target.error());
        assertTrue(target.error().contains("--endpoint <url>"), target.error());
    }

    /** A stopped container has no port mapping; the fallback would again be the default instance. */
    @Test
    void aChosenContainerThatIsStoppedResetsNothing() {
        ResetCommand.Target target = targetOf(dockerWith("floci-team-b", "exited", ""), "--container", "floci-team-b");

        assertNull(target.endpoint());
        assertTrue(target.error().contains("is not running (state: exited)"), target.error());
    }

    /**
     * Running, but with no published port for the emulator (or only an unrelated one): there is
     * nothing to find it by, and the configured endpoint may be the default instance.
     */
    @ParameterizedTest
    @ValueSource(strings = {"", "18080->8080/tcp"})
    void aChosenContainerWithoutAMatchingPortResetsNothing(String ports) {
        ResetCommand.Target target = targetOf(dockerWith("floci-team-b", "running", ports), "--container", "floci-team-b");

        assertNull(target.endpoint());
        assertTrue(target.error().contains("publishes no port for the emulator, so nothing was reset."), target.error());
    }

    @Test
    void aChosenContainerIsFoundThroughItsPortMapping() {
        ResetCommand.Target target = targetOf(dockerWith("floci-team-b", "running", "14566->4566/tcp"),
                "--container", "floci-team-b");

        assertEquals("http://localhost:14566", target.endpoint());
    }

    /**
     * An instance on its own host port: the profile's endpoint names that host port (14566), the
     * container still listens on the emulator's (4566). It is found by the latter.
     */
    @Test
    void anInstanceOnACustomHostPortIsFoundByTheEmulatorsPort() throws Exception {
        Files.createDirectories(tempDir);
        Files.writeString(tempDir.resolve("team-b.yaml"),
                "container: floci-team-b\nendpoint: http://localhost:14566\nport: 14566\n");
        ResetCommand reset = new ResetCommand(ProductProfile.AWS,
                dockerWith("floci-team-b", "running", "14566->4566/tcp"), NOBODY);
        new CommandLine(reset)
                .setDefaultValueProvider(new ProfileDefaultValueProvider(new ProfileStore(tempDir)))
                .parseArgs("--profile", "team-b");

        ResetCommand.Target target = reset.target();

        assertNull(target.error(), target.error());
        assertEquals("http://localhost:14566", target.endpoint());
    }

    @Test
    void theOtherProductsAreFoundByTheirOwnPort() {
        ResetCommand gcp = new ResetCommand(ProductProfile.GCP, dockerWith("floci-gcp-b", "running", "14588->4588/tcp"), NOBODY);
        new CommandLine(gcp).parseArgs("--container", "floci-gcp-b");

        assertEquals("http://localhost:14588", gcp.target().endpoint());
    }

    /** The default container without a published port (host networking) is still the default instance. */
    @Test
    void theDefaultContainerWithoutAPublishedPortUsesItsConfiguredEndpoint() {
        ResetCommand.Target target = targetOf(dockerWith("floci", "running", ""));

        assertEquals("http://localhost:4566", target.endpoint());
    }

    @Test
    void aChosenContainerDockerCannotLookUpResetsNothing() {
        DockerClient broken = new DockerClient() {
            @Override
            public Optional<ContainerInfo> inspectContainer(String name) throws DockerException {
                throw new DockerException("Cannot connect to the Docker daemon");
            }
        };

        ResetCommand.Target target = targetOf(broken, "--container", "floci-team-b");

        assertNull(target.endpoint());
        assertTrue(target.error().contains("Cannot connect to the Docker daemon"), target.error());
    }

    @Test
    void aChosenContainerWithATypedEndpointUsesTheEndpoint() {
        ResetCommand.Target target = targetOf(dockerWith("floci", "running", "4566->4566/tcp"),
                "--container", "floci-team-b", "--endpoint", "http://localhost:14577");

        assertEquals("http://localhost:14577", target.endpoint());
    }

    /** Without any selection the default instance is meant, also when it runs outside a 'floci' container. */
    @Test
    void theDefaultInstanceFallsBackToItsConfiguredEndpoint() {
        ResetCommand.Target target = targetOf(dockerWith("something-else", "running", ""));

        assertEquals("http://localhost:4566", target.endpoint());
    }

    @Test
    void aMissingChosenContainerSendsNoRequest() {
        ResetCommand reset = new ResetCommand(ProductProfile.AWS, dockerWith("floci", "running", "4566->4566/tcp"), NOBODY);

        Run r = execute(reset, "--yes", "--container", "floci-team-b");

        assertEquals(1, r.exit());
        assertTrue(r.err().contains("nothing was reset"), r.err());
        assertEquals(List.of(), requests);
    }

    // ---- the confirmation --------------------------------------------------------------------

    private static ResetCommand.Prompt answering(String answer, List<String> asked) {
        return new ResetCommand.Prompt() {
            @Override
            public boolean available() {
                return true;
            }

            @Override
            public String ask(String question) {
                asked.add(question);
                return answer;
            }
        };
    }

    private Run execute(ResetCommand reset, String... args) {
        PrintStream out = System.out;
        PrintStream err = System.err;
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outBuf));
        System.setErr(new PrintStream(errBuf));
        try {
            int exit = new CommandLine(reset).execute(args);
            return new Run(exit, outBuf.toString(), errBuf.toString());
        } finally {
            System.setOut(out);
            System.setErr(err);
        }
    }

    private Run confirmWith(String answer, List<String> asked) {
        ResetCommand reset = new ResetCommand(ProductProfile.AWS, dockerWith("none", "running", ""), answering(answer, asked));
        return execute(reset, "--endpoint", "http://127.0.0.1:" + server.getAddress().getPort());
    }

    /** Anything but a yes deletes nothing: a no, a bare Enter, something else. */
    @ParameterizedTest
    @ValueSource(strings = {"n", "N", "no", "", "  ", "yep", "y es"})
    void decliningSendsNoRequest(String answer) {
        List<String> asked = new ArrayList<>();

        Run r = confirmWith(answer, asked);

        assertEquals(1, r.exit());
        assertEquals(List.of(), requests, "nothing was reset");
        assertTrue(r.out().contains("Reset cancelled."), r.out());
        assertEquals(1, asked.size());
    }

    /** End of input (Ctrl-D) is not a yes. */
    @Test
    void endOfInputSendsNoRequest() {
        Run r = confirmWith(null, new ArrayList<>());

        assertEquals(1, r.exit());
        assertEquals(List.of(), requests, "nothing was reset");
    }

    @ParameterizedTest
    @ValueSource(strings = {"y", "Y", "yes", "YES", " yes "})
    void confirmingSendsExactlyOneRequest(String answer) {
        List<String> asked = new ArrayList<>();

        Run r = confirmWith(answer, asked);

        assertEquals(0, r.exit(), r.err());
        assertEquals(List.of("POST /_floci/state/reset"), requests);
        assertTrue(asked.get(0).contains("http://127.0.0.1:" + server.getAddress().getPort()), asked.get(0));
    }

    /** --yes asks nobody. */
    @Test
    void yesDoesNotAsk() {
        List<String> asked = new ArrayList<>();
        ResetCommand reset = new ResetCommand(ProductProfile.AWS, dockerWith("none", "running", ""), answering("n", asked));

        Run r = execute(reset, "--yes", "--endpoint", "http://127.0.0.1:" + server.getAddress().getPort());

        assertEquals(0, r.exit(), r.err());
        assertEquals(List.of(), asked);
        assertEquals(List.of("POST /_floci/state/reset"), requests);
    }
}
