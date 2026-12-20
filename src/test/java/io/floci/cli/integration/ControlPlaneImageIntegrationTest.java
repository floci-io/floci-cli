package io.floci.cli.integration;

import io.floci.cli.ProductProfile;
import io.floci.cli.commands.az.AzSetupCommand;
import io.floci.cli.http.FlociException;
import io.floci.cli.http.FlociHttpClient;
import io.floci.cli.http.TlsUnavailableException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** Pinned image coverage for the shared paths and the supported pre-contract fallbacks. */
@Tag("integration")
class ControlPlaneImageIntegrationTest {
    record Image(ProductProfile product, String reference, boolean legacy) {
        @Override
        public String toString() {
            return reference;
        }
    }

    static Stream<Image> images() throws IOException {
        String imageSet = System.getProperty("floci.test.imageSet", "contract");
        if (!List.of("contract", "legacy").contains(imageSet)) throw new IllegalArgumentException(imageSet);
        return Files.readAllLines(Path.of("src/test/resources/contracts/control-plane-images.tsv")).stream()
                .filter(line -> !line.startsWith("#") && !line.isBlank()).map(line -> {
                    String[] row = line.split("\\s+");
                    ProductProfile product = switch (row[0]) {
                        case "aws" -> ProductProfile.AWS;
                        case "az" -> ProductProfile.AZ;
                        case "gcp" -> ProductProfile.GCP;
                        case "oci" -> ProductProfile.OCI;
                        default -> throw new IllegalArgumentException(row[0]);
                    };
                    return new Image(product, row["legacy".equals(imageSet) ? 2 : 1], "legacy".equals(imageSet));
                });
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("images")
    void healthInfoInitResetAndTls(Image image) throws Exception {
        String name = "floci-cli-contract-" + UUID.randomUUID();
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        Path log = Files.createTempFile("floci-cli-contract-", ".log");
        try {
            // No Docker socket: a reset can only affect this disposable emulator, including on old images.
            Process start = new ProcessBuilder("docker", "run", "-d", "--name", name,
                    "-p", "127.0.0.1:" + port + ":" + image.product().defaultPort(),
                    "-e", image.product().envVar("TLS_ENABLED") + "=true", image.reference()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
            assertTrue(start.waitFor(60, TimeUnit.SECONDS), "docker run timed out");
            assertEquals(0, start.exitValue(), Files.readString(log));
            FlociHttpClient client = new FlociHttpClient("http://127.0.0.1:" + port, image.product());
            long deadline = System.nanoTime() + Duration.ofSeconds(120).toNanos();
            while (client.healthOptional().isEmpty() && System.nanoTime() < deadline) Thread.sleep(500);
            assertFalse(client.health().version().isBlank());
            // Pre-contract Azure has neither info nor init; their absence is not a failed contract.
            if (image.legacy() && "az".equals(image.product().name())) {
                assertEquals(404, assertThrows(FlociException.class, client::info).status());
                assertEquals(404, assertThrows(FlociException.class, client::initState).status());
            } else {
                assertFalse(client.info().version().isBlank());
                client.initState();
            }
            client.resetState();
            assertDoesNotThrow(() -> { client.health(); });
            if (image.legacy() && "oci".equals(image.product().name())) {
                // Older OCI did not expose its CA at a control endpoint.
                assertThrows(TlsUnavailableException.class, client::tlsCert);
            } else {
                assertTrue(AzSetupCommand.fetchWithRetry(ignored -> client.tlsCert(), "", 10,
                        Duration.ofMillis(500)).contains("BEGIN CERTIFICATE"), image.reference());
            }
            if (image.legacy()) assertTrue(client.usedLegacyFallback(), image.reference());
            if (!image.legacy()) assertFalse(client.usedLegacyFallback(), image.reference());
        } finally {
            new ProcessBuilder("docker", "logs", name).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile())).start().waitFor(10, TimeUnit.SECONDS);
            Process remove = new ProcessBuilder("docker", "rm", "-f", "--", name)
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            assertTrue(remove.waitFor(30, TimeUnit.SECONDS), "cleanup timed out: " + name);
            assertEquals(0, remove.exitValue(), "cleanup failed: " + name);
            System.out.println("Emulator output: " + log);
        }
    }
}
