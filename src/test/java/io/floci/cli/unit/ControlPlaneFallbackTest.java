package io.floci.cli.unit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.floci.cli.ProductProfile;
import io.floci.cli.commands.DoctorCommand;
import io.floci.cli.commands.WaitCommand;
import io.floci.cli.docker.DockerClient;
import io.floci.cli.doctor.CheckResult;
import io.floci.cli.doctor.CheckStatus;
import io.floci.cli.doctor.checks.EndpointReachableCheck;
import io.floci.cli.http.EmulatorUnavailableException;
import io.floci.cli.http.FlociException;
import io.floci.cli.http.FlociHttpClient;
import io.floci.cli.http.TlsUnavailableException;
import io.floci.cli.http.WrongEmulatorException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

/** Every product calls /_floci, and falls back to its legacy paths on an older image. */
class ControlPlaneFallbackTest {

    private record Answer(int status, String body) {}

    private static final String HEALTH_UP = "{\"status\":\"UP\",\"version\":\"1.0.0\",\"services\":{\"storage\":\"UP\"}}";
    private static final String GCS_404 = "{\"error\":{\"code\":404,\"message\":\"object not found bucket=_floci name=health\"}}";

    private HttpServer server;
    private ExecutorService executor;
    private final Map<String, Answer> routes = new ConcurrentHashMap<>();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final List<String> acceptHeaders = new CopyOnWriteArrayList<>();
    private final Map<String, Long> delaysMillis = new ConcurrentHashMap<>();
    private final CountDownLatch headersSent = new CountDownLatch(1);
    private final CountDownLatch releaseBody = new CountDownLatch(1);
    private String stalledPath;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            acceptHeaders.add(String.valueOf(exchange.getRequestHeaders().getFirst("Accept")));
            String key = exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath();
            requests.add(key);
            Answer answer = routes.getOrDefault(key, new Answer(404, ""));
            if (key.equals(stalledPath)) {
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write('B');
                exchange.getResponseBody().flush();
                headersSent.countDown();
                try {
                    releaseBody.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    exchange.close();
                }
                return;
            }
            Long delay = delaysMillis.get(key);
            if (delay != null) {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] body = answer.body().getBytes(StandardCharsets.UTF_8);
            if (body.length == 0) {
                exchange.sendResponseHeaders(answer.status(), -1);
            } else {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(answer.status(), body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            }
            exchange.close();
        });
        // One thread per exchange, so a delayed answer the client gave up on does not hold the next.
        executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        server.start();
    }

    @AfterEach
    void stop() {
        releaseBody.countDown();
        server.stop(0);
        executor.shutdownNow();
    }

    private void route(String request, int status, String body) {
        routes.put(request, new Answer(status, body));
    }

    private String endpoint() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private FlociHttpClient client(ProductProfile product) {
        return new FlociHttpClient(endpoint(), product);
    }

    /** A docker whose container publishes this stub server's port as the product's own. */
    private DockerClient publishing(ProductProfile product) {
        String ports = server.getAddress().getPort() + "->" + product.defaultPort() + "/tcp";
        return containerWith(ports);
    }

    private static DockerClient containerWith(String ports) {
        return new DockerClient() {
            @Override
            public Optional<ContainerInfo> inspectContainer(String name) {
                return ports == null ? Optional.empty() : Optional.of(new ContainerInfo("id", name, "image", "running", ports));
            }
        };
    }

    private static void routeLegacy(ControlPlaneFallbackTest t, String prefix) {
        t.route("GET " + prefix + "/health", 200, "{\"version\":\"0.11.0\",\"services\":[\"storage\"]}");
        t.route("POST " + prefix + "/state/reset", 200, "{\"status\":\"OK\"}");
        t.route("GET " + prefix + "/init", 200, "{\"completed\":{\"boot\":true,\"start\":true,\"ready\":true,\"shutdown\":false}}");
    }

    @ParameterizedTest
    @ValueSource(strings = {"aws", "az", "gcp", "oci"})
    void everyProductUsesTheWholeStandardControlPlane(String name) throws Exception {
        ProductProfile product = switch (name) {
            case "aws" -> ProductProfile.AWS;
            case "az" -> ProductProfile.AZ;
            case "gcp" -> ProductProfile.GCP;
            default -> ProductProfile.OCI;
        };
        route("GET /_floci/health", 200, "{\"status\":\"UP\",\"cloud\":\"" + name + "\",\"services\":{}}");
        route("GET /_floci/info", 200, "{\"version\":\"1.0.0\"}");
        route("GET /_floci/init", 200, "{\"completed\":{\"ready\":true}}");
        route("POST /_floci/state/reset", 204, "");
        route("GET /_floci/tls-cert", 200, "test-ca-pem");
        FlociHttpClient client = client(product);
        client.health();
        assertEquals("1.0.0", client.info().version());
        assertTrue(client.initState().ready());
        client.resetState();
        assertEquals("test-ca-pem", client.tlsCert());
        assertFalse(client.usedLegacyFallback());
        assertEquals(List.of("GET /_floci/health", "GET /_floci/info", "GET /_floci/init",
                "POST /_floci/state/reset", "GET /_floci/tls-cert"), requests);
    }

    @Test
    void oldAwsCertificateFallsBackToCaPemOnlyAfter404() throws Exception {
        route("GET /_floci/tls-cert", 404, "not found");
        route("GET /_floci/ca.pem", 200, "old-ca-pem");
        FlociHttpClient client = client(ProductProfile.AWS);
        assertEquals("old-ca-pem", client.tlsCert());
        assertTrue(client.usedLegacyFallback());
        assertEquals("old-ca-pem", client.tlsCert());
        assertEquals(List.of("GET /_floci/tls-cert", "GET /_floci/ca.pem", "GET /_floci/ca.pem"), requests);
        assertEquals(List.of("null", "null", "null"), acceptHeaders, "PEM endpoints must accept the request");
    }

    @Test
    void explicitTlsOffDoesNotProbeTheLegacyCertificate() {
        route("GET /_floci/tls-cert", 404, "{\"tlsEnabled\":false,\"message\":\"TLS is not enabled\"}");
        assertThrows(TlsUnavailableException.class, () -> client(ProductProfile.AWS).tlsCert());
        assertEquals(List.of("GET /_floci/tls-cert"), requests);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/_floci/tls-cert", "/_floci/ca.pem"})
    void aStalledCertificateBodyCannotOutliveTheSharedDeadline(String path) {
        stalledPath = "GET " + path;
        route("GET /_floci/tls-cert", 404, "not found");
        long started = System.nanoTime();
        FlociException failure = assertTimeoutPreemptively(Duration.ofSeconds(13),
                () -> assertThrows(FlociException.class, () -> client(ProductProfile.AWS).tlsCert()));
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertEquals(0, headersSent.getCount(), "the body stalled after headers arrived");
        assertTrue(elapsed >= 9000, "the full deadline was available: " + elapsed);
        assertTrue(failure.getMessage().contains("No complete response"), failure.getMessage());
        assertTrue(failure.getMessage().contains("10000 ms"), failure.getMessage());
        assertTrue(failure.getMessage().contains(path), failure.getMessage());
    }

    // ---- gcp and oci: a 404 on /_floci/health is a pre-contract image ----------------------

    /** An old floci-gcp routes /_floci into GCS: its 404 is the signal, and later calls stay legacy. */
    @Test
    void aGcsStyle404OnGcpSwitchesToTheLegacyPrefixForTheRun() throws Exception {
        route("GET /_floci/health", 404, GCS_404);
        routeLegacy(this, "/_floci-gcp");
        FlociHttpClient client = client(ProductProfile.GCP);

        assertEquals("0.11.0", client.health().version());
        client.resetState();
        assertTrue(client.initState().ready());

        assertEquals(List.of("GET /_floci/health", "GET /_floci-gcp/health",
                "POST /_floci-gcp/state/reset", "GET /_floci-gcp/init"), requests);
        assertTrue(client.usedLegacyFallback());
    }

    /** The first control call need not be health: reset probes first, then goes to the legacy path. */
    @ParameterizedTest
    @ValueSource(strings = {"gcp", "oci"})
    void aResetAsTheFirstCallProbesHealthThenUsesTheLegacyPath(String name) throws Exception {
        ProductProfile product = name.equals("gcp") ? ProductProfile.GCP : ProductProfile.OCI;
        routeLegacy(this, product.legacyControlPrefix());
        FlociHttpClient client = client(product);

        client.resetState();
        client.resetState();

        assertEquals(List.of("GET /_floci/health", "POST " + product.legacyControlPrefix() + "/state/reset",
                "POST " + product.legacyControlPrefix() + "/state/reset"), requests);
    }

    /** Any answer but 404 on the contract health path is a contract image: no legacy request, ever. */
    @ParameterizedTest
    @ValueSource(ints = {200, 401, 503})
    void aContractServerGetsNoLegacyRequest(int status) {
        String body = switch (status) {
            case 200 -> HEALTH_UP;
            case 503 -> "{\"status\":\"DOWN\",\"problems\":[\"storage: disk full\"]}";
            default -> "{\"code\":\"NotAuthenticated\"}";
        };
        route("GET /_floci/health", status, body);
        route("POST /_floci/state/reset", 200, "{\"status\":\"OK\"}");
        FlociHttpClient client = client(ProductProfile.OCI);

        if (status == 200) {
            assertDoesNotThrow(() -> client.health());
        } else {
            FlociException e = assertThrows(FlociException.class, client::health);
            assertEquals(status, e.status());
            if (status == 503) {
                assertTrue(e.getMessage().contains("DOWN"), e.getMessage());
                assertTrue(e.getMessage().contains("storage: disk full"), e.getMessage());
            }
        }
        assertDoesNotThrow(client::resetState);

        assertEquals(List.of("GET /_floci/health", "POST /_floci/state/reset"), requests);
        assertFalse(client.usedLegacyFallback());
    }

    /** A 503 that says UP contradicts itself: it keeps a plain 503's message and status, and still decides the contract. */
    @Test
    void a503ThatSaysUpIsNotReportedAsDown() {
        route("GET /_floci/health", 503, "{\"status\":\"UP\",\"version\":\"0.7.0\",\"services\":{}}");
        FlociHttpClient client = client(ProductProfile.OCI);

        FlociException e = assertThrows(EmulatorUnavailableException.class, client::health);

        assertEquals(503, e.status());
        assertEquals("Server returned HTTP 503 for /_floci/health", e.getMessage());
        assertEquals(List.of("GET /_floci/health"), requests);
        assertFalse(client.usedLegacyFallback());
    }

    /** Old floci-gcp with GCS off answers /_floci/health with a Google 503: not a contract DOWN. */
    @Test
    void aForeign503OnGcpWithALiveLegacyHealthSwitchesToLegacy() throws Exception {
        route("GET /_floci/health", 503, "{\"error\":{\"code\":503,\"message\":\"Service storage is disabled\"}}");
        routeLegacy(this, "/_floci-gcp");
        FlociHttpClient client = client(ProductProfile.GCP);

        assertEquals("0.11.0", client.health().version());
        client.resetState();

        // The legacy answer that decided it is the health answer: it is not asked twice.
        assertEquals(List.of("GET /_floci/health", "GET /_floci-gcp/health",
                "POST /_floci-gcp/state/reset"), requests);
        assertTrue(client.usedLegacyFallback());
    }

    /** A foreign 503 whose legacy path is also 404 decides nothing: the next call probes again. */
    @Test
    void aForeign503WithoutALegacyHealthDecidesNothing() {
        route("GET /_floci/health", 503, "Service Unavailable");

        FlociHttpClient client = client(ProductProfile.GCP);
        FlociException e = assertThrows(FlociException.class, client::health);
        assertEquals(503, e.status());
        assertThrows(FlociException.class, client::health);

        assertEquals(List.of("GET /_floci/health", "GET /_floci-gcp/health",
                "GET /_floci/health", "GET /_floci-gcp/health"), requests);
        assertFalse(client.usedLegacyFallback());
    }

    /** The timeout bounds the whole health call: the legacy fallback gets only what is left. */
    @ParameterizedTest
    @ValueSource(ints = {404, 503})
    void theLegacyFallbackSharesTheHealthTimeout(int contractStatus) {
        route("GET /_floci/health", contractStatus, contractStatus == 404 ? GCS_404 : "Service Unavailable");
        delaysMillis.put("GET /_floci/health", 500L);
        routeLegacy(this, "/_floci-gcp");
        delaysMillis.put("GET /_floci-gcp/health", 500L);
        FlociHttpClient client = client(ProductProfile.GCP);

        long started = System.nanoTime();
        FlociException e = assertThrows(FlociException.class, () -> client.health(Duration.ofMillis(800)));
        long elapsedMillis = (System.nanoTime() - started) / 1_000_000;

        assertTrue(e.getMessage().contains("within 800 ms"), e.getMessage());
        assertTrue(elapsedMillis < 1000, "took " + elapsedMillis + " ms");
    }

    // ---- aws and az: health cannot tell, so no probe -----------------------------------------

    @Test
    void awsAndAzSendNoProbeBeforeAControlCall() throws Exception {
        route("POST /_floci/state/reset", 200, "{\"status\":\"OK\"}");

        client(ProductProfile.AWS).resetState();
        client(ProductProfile.AZ).resetState();

        assertEquals(List.of("POST /_floci/state/reset", "POST /_floci/state/reset"), requests);
    }

    /** floci-az before 0.18.0 answers /_floci/health but resets on /_admin/reset with a 204. */
    @Test
    void azRetriesAResetThatIs404OnTheContractPathOnAdminReset() throws Exception {
        route("POST /_admin/reset", 204, "");
        FlociHttpClient client = client(ProductProfile.AZ);

        assertEquals(Map.of(), client.resetState());
        assertEquals(Map.of(), client.resetState());

        assertEquals(List.of("POST /_floci/state/reset", "POST /_admin/reset", "POST /_admin/reset"), requests);
        assertTrue(client.usedLegacyFallback());
    }

    @Test
    void azKeepsTheContractResetWhenItAnswers() throws Exception {
        route("POST /_floci/state/reset", 200, "{\"status\":\"OK\"}");
        FlociHttpClient client = client(ProductProfile.AZ);

        client.resetState();
        client.resetState();

        assertEquals(List.of("POST /_floci/state/reset", "POST /_floci/state/reset"), requests);
        assertFalse(client.usedLegacyFallback());
    }

    @Test
    void azReportsTheContract404WhenNeitherResetPathExists() {
        FlociException e = assertThrows(FlociException.class, () -> client(ProductProfile.AZ).resetState());

        assertTrue(e.endpointMissing());
        assertTrue(e.getMessage().contains("/_floci/state/reset"), e.getMessage());
    }

    /** Only az has a per-path reset fallback: a 404 elsewhere is just a 404. */
    @Test
    void awsDoesNotRetryAResetOnAdminReset() {
        route("POST /_admin/reset", 204, "");

        assertThrows(FlociException.class, () -> client(ProductProfile.AWS).resetState());
        assertEquals(List.of("POST /_floci/state/reset"), requests);
    }

    // ---- the emulator named in the answer ----------------------------------------------------

    @Test
    void aHealthAnswerNamingAnotherCloudFailsClearly() {
        route("GET /_floci/health", 200, "{\"status\":\"UP\",\"cloud\":\"az\",\"version\":\"0.18.0\",\"services\":{}}");

        WrongEmulatorException e = assertThrows(WrongEmulatorException.class, () -> client(ProductProfile.AWS).health());

        assertTrue(e.getMessage().startsWith("port " + server.getAddress().getPort()
                + " answered as floci-az, expected floci (aws)"), e.getMessage());
    }

    /** Another emulator reporting itself DOWN is still another emulator, not a wait-until-timeout. */
    @ParameterizedTest
    @ValueSource(strings = {"aws", "gcp"})
    void aDownAnswerNamingAnotherCloudIsTheWrongEmulator(String name) {
        ProductProfile product = name.equals("aws") ? ProductProfile.AWS : ProductProfile.GCP;
        route("GET /_floci/health", 503, "{\"status\":\"DOWN\",\"cloud\":\"oci\",\"problems\":[\"x\"]}");

        WrongEmulatorException e = assertThrows(WrongEmulatorException.class, () -> client(product).health());

        assertTrue(e.getMessage().contains("answered as floci-oci, expected " + product.emulatorName()), e.getMessage());
    }

    /** The gcp probe checks it too, so a reset never reaches the wrong emulator. */
    @Test
    void theProbeRefusesAnotherCloudBeforeAnyReset() {
        route("GET /_floci/health", 200, "{\"status\":\"UP\",\"cloud\":\"oci\",\"services\":{}}");

        WrongEmulatorException e = assertThrows(WrongEmulatorException.class, () -> client(ProductProfile.GCP).resetState());

        assertTrue(e.getMessage().contains("answered as floci-oci, expected floci-gcp (gcp)"), e.getMessage());
        assertEquals(List.of("GET /_floci/health"), requests);
    }

    @Test
    void theMatchingCloudAndBothServicesShapesAreAccepted() throws Exception {
        route("GET /_floci/health", 200, "{\"status\":\"UP\",\"cloud\":\"aws\",\"services\":{\"s3\":\"running\",\"sqs\":\"running\"}}");
        assertArrayEquals(new String[]{"s3", "sqs"}, client(ProductProfile.AWS).health().services());

        route("GET /_floci/health", 200, "{\"services\":[\"s3\",\"sqs\"]}");
        assertArrayEquals(new String[]{"s3", "sqs"}, client(ProductProfile.AWS).health().services());
    }

    /** The contract reports a disabled service as "available": it is left out, and any other status is kept. */
    @Test
    void aServiceReportedAsAvailableIsDisabledAndLeftOut() throws Exception {
        route("GET /_floci/health", 200, "{\"status\":\"UP\",\"cloud\":\"aws\",\"services\":{\"s3\":\"running\",\"sqs\":\"available\",\"sns\":\"running\"}}");
        assertArrayEquals(new String[]{"s3", "sns"}, client(ProductProfile.AWS).health().services());

        route("GET /_floci/health", 200, HEALTH_UP);
        assertArrayEquals(new String[]{"storage"}, client(ProductProfile.OCI).health().services());
    }

    @Test
    void waitForADisabledServiceTimesOut() {
        route("GET /_floci/health", 200, "{\"status\":\"UP\",\"cloud\":\"aws\",\"services\":{\"s3\":\"running\",\"sqs\":\"available\"}}");
        DockerClient noContainer = new DockerClient() {
            @Override
            public Optional<ContainerInfo> inspectContainer(String name) {
                return Optional.empty();
            }
        };
        PrintStream out = System.out;
        PrintStream err = System.err;
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        System.setOut(new PrintStream(new ByteArrayOutputStream()));
        System.setErr(new PrintStream(errBuf));
        try {
            assertEquals(0, new CommandLine(new WaitCommand(ProductProfile.AWS, noContainer)).execute("--service", "s3", "--endpoint", endpoint()));
            assertEquals(1, new CommandLine(new WaitCommand(ProductProfile.AWS, noContainer)).execute("--service", "sqs", "--timeout", "300ms", "--endpoint", endpoint()));
            assertTrue(errBuf.toString().contains("Timed out waiting"), errBuf.toString());
        } finally {
            System.setOut(out);
            System.setErr(err);
        }
    }

    // ---- doctor ------------------------------------------------------------------------------

    @Test
    void doctorWarnsToUpgradeWhenTheFallbackWasUsed() {
        route("GET /_floci/health", 404, GCS_404);
        routeLegacy(this, "/_floci-gcp");

        CheckResult r = new EndpointReachableCheck(ProductProfile.GCP, containerWith(null)).run(endpoint(), "floci-gcp");

        assertEquals(CheckStatus.warn, r.status(), r.message());
        assertTrue(r.message().contains("older than floci-gcp 0.14.0"), r.message());
        assertTrue(r.message().contains("/_floci control plane"), r.message());
        assertTrue(r.fix().contains("docker pull floci/floci-gcp:latest"), r.fix());
        assertTrue(r.fix().contains("floci gcp restart"), r.fix());
    }

    @Test
    void doctorDoesNotWarnOnAContractImage() {
        route("GET /_floci/health", 200, HEALTH_UP);

        CheckResult r = new EndpointReachableCheck(ProductProfile.OCI, containerWith(null)).run(endpoint(), "floci-oci");

        assertEquals(CheckStatus.ok, r.status(), r.message());
        assertEquals(List.of("GET /_floci/health"), requests);
    }

    @ParameterizedTest
    @ValueSource(strings = {"UP", "DOWN"})
    void doctorFailsWhenAnotherEmulatorAnswers(String state) {
        route("GET /_floci/health", state.equals("UP") ? 200 : 503,
                "{\"status\":\"" + state + "\",\"cloud\":\"gcp\",\"services\":{}}");

        CheckResult r = new EndpointReachableCheck(ProductProfile.AZ, containerWith(null)).run(endpoint(), "floci-az");

        assertEquals(CheckStatus.fail, r.status());
        assertTrue(r.message().contains("answered as floci-gcp, expected floci-az (az)"), r.message());
        assertNotNull(r.fix());
    }

    /** floci-az answers DOWN with a 503 and a problems map when a service cannot serve: start cannot help. */
    @Test
    void doctorShowsWhatADownEmulatorReportsAndPointsAtItsLogs() {
        route("GET /_floci/health", 503,
                "{\"status\":\"DOWN\",\"cloud\":\"az\",\"problems\":{\"servicebus\":\"sidecar did not start\"}}");

        CheckResult r = new EndpointReachableCheck(ProductProfile.AZ, publishing(ProductProfile.AZ))
                .run(endpoint(), "floci-az-2", " --container floci-az-2 --endpoint " + endpoint());

        assertEquals(CheckStatus.fail, r.status());
        assertEquals("Floci Azure at " + endpoint() + " reports itself DOWN: servicebus: sidecar did not start.", r.message());
        assertEquals("Check 'floci az logs --container floci-az-2' for the cause.", r.fix(), "logs ignores --endpoint");
    }

    /** logs reads the container, not the endpoint: Compose names its own, and another port is another server. */
    @Test
    void doctorPointsAtLogsOnlyWhenTheContainerIsTheServer() {
        route("GET /_floci/health", 503, "{\"status\":\"DOWN\",\"cloud\":\"az\",\"problems\":[\"blob: disk full\"]}");

        for (String ports : new String[]{null, "4577->4577/tcp"}) {
            CheckResult r = new EndpointReachableCheck(ProductProfile.AZ, containerWith(ports)).run(endpoint(), "floci-az", "");

            assertEquals(CheckStatus.fail, r.status());
            assertEquals("Floci Azure at " + endpoint() + " reports itself DOWN: blob: disk full.", r.message());
            assertEquals("Check that emulator's logs for the cause.", r.fix());
        }
    }

    /** A bare 'floci' follows the configured default product, so the AWS hints name their tree. */
    @Test
    void doctorHintsNameTheAwsTree() throws Exception {
        route("GET /_floci/health", 503, "{\"status\":\"DOWN\",\"cloud\":\"aws\",\"problems\":[\"s3: disk full\"]}");
        String closed;
        try (ServerSocket socket = new ServerSocket(0)) {
            closed = "http://127.0.0.1:" + socket.getLocalPort();
        }
        EndpointReachableCheck check = new EndpointReachableCheck(ProductProfile.AWS, publishing(ProductProfile.AWS));

        assertEquals("Check 'floci aws logs' for the cause.", check.run(endpoint(), "floci", "").fix());
        assertEquals("Is Floci running? Try 'floci aws start'.", check.run(closed, "floci", "").fix());
        route("GET /_floci/health", 503, "{\"status\":\"UP\",\"cloud\":\"aws\",\"services\":{}}");
        assertEquals("Check 'floci aws logs' for the cause.", check.run(endpoint(), "floci", "").fix());
    }

    /** A 503 that says UP is no DOWN report, but an emulator answered: its logs say why, as for a DOWN. */
    @Test
    void doctorPointsA503ThatSaysUpAtTheLogs() {
        route("GET /_floci/health", 503, "{\"status\":\"UP\",\"cloud\":\"az\",\"services\":{}}");

        CheckResult served = new EndpointReachableCheck(ProductProfile.AZ, publishing(ProductProfile.AZ))
                .run(endpoint(), "floci-az-2", " --container floci-az-2 --endpoint " + endpoint());
        CheckResult elsewhere = new EndpointReachableCheck(ProductProfile.AZ, containerWith(null))
                .run(endpoint(), "floci-az-2", " --container floci-az-2");

        for (CheckResult r : List.of(served, elsewhere)) {
            assertEquals(CheckStatus.fail, r.status());
            assertEquals("GET /_floci/health at " + endpoint() + " did not return 200", r.message());
        }
        assertEquals("Check 'floci az logs --container floci-az-2' for the cause.", served.fix());
        assertEquals("Check that emulator's logs for the cause.", elsewhere.fix());
    }

    /** -o json carries that hint as the fix, under the same keys. */
    @Test
    void doctorJsonPointsA503ThatSaysUpAtTheLogs() throws Exception {
        route("GET /_floci/health", 503, "{\"status\":\"UP\",\"cloud\":\"az\",\"services\":{}}");
        DockerClient docker = publishing(ProductProfile.AZ);
        DoctorCommand doctor = new DoctorCommand(ProductProfile.AZ, docker, List.of(new EndpointReachableCheck(ProductProfile.AZ, docker)));
        PrintStream out = System.out;
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outBuf));
        int exit;
        try {
            exit = new CommandLine(doctor).execute("-o", "json", "--endpoint", endpoint());
        } finally {
            System.setOut(out);
        }

        assertEquals(1, exit);
        assertEquals(List.of(Map.of("name", "endpoint.reachable", "status", "fail",
                        "message", "GET /_floci/health at " + endpoint() + " did not return 200",
                        "fix", "Check 'floci az logs' for the cause.")),
                new ObjectMapper().readValue(outBuf.toString(), List.class));
    }

    /** A 503 without the contract's status, or nothing listening, is no emulator reporting DOWN. */
    @Test
    void doctorStillSuggestsStartWhenNoEmulatorAnswers() throws Exception {
        route("GET /_floci/health", 503, "Service Unavailable");
        String closed;
        try (ServerSocket socket = new ServerSocket(0)) {
            closed = "http://127.0.0.1:" + socket.getLocalPort();
        }

        for (String endpoint : List.of(endpoint(), closed)) {
            CheckResult r = new EndpointReachableCheck(ProductProfile.AZ, containerWith(null)).run(endpoint, "floci-az-2", " --container floci-az-2");

            assertEquals(CheckStatus.fail, r.status());
            assertEquals("GET /_floci/health at " + endpoint + " did not return 200", r.message());
            assertEquals("Is Floci running? Try 'floci az start --container floci-az-2'.", r.fix());
        }
    }
}
