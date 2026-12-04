package io.floci.cli.unit;

import io.floci.cli.ProductProfile;
import io.floci.cli.docker.DockerClient;
import io.floci.cli.doctor.CheckResult;
import io.floci.cli.doctor.CheckStatus;
import io.floci.cli.doctor.checks.ImageVersionCheck;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class ImageVersionCheckTest {

    private static final Map<String, ProductProfile> PRODUCTS = Map.of(
            "aws", ProductProfile.AWS, "gcp", ProductProfile.GCP, "az", ProductProfile.AZ, "oci", ProductProfile.OCI);

    @ParameterizedTest
    @CsvSource({
            "1.5.0, 1.5.0, true",
            "1.5.1, 1.5.0, true",
            "2.0.0, 1.5.0, true",
            "1.4.9, 1.5.0, false",
            "1.5.0-SNAPSHOT, 1.5.0, true"
    })
    void testSemVerComparison(String version, String minimum, boolean expected) {
        assertEquals(expected, ImageVersionCheck.meetsMinimum(version, minimum));
    }

    @ParameterizedTest
    @CsvSource({
            "aws, 1.4.9,  warn, Server image version 1.4.9 is below minimum 1.5.0, docker pull floci/floci:latest",
            "aws, 2.6.0,  ok,   Server image version 2.6.0 (>= 1.5.0),",
            "gcp, 0.14.0, ok,   Server image version 0.14.0,",
            "az,  0.18.0, ok,   Server image version 0.18.0,",
            "oci, 0.8.0,  ok,   Server image version 0.8.0,",
            "oci, ,       ok,   Image version unknown (no label); assuming compatible,"
    })
    void onlyTheAwsImageIsHeldToTheMinimum(String product, String version, CheckStatus status, String message,
                                           String fix) {
        ProductProfile profile = PRODUCTS.get(product);

        CheckResult r = new ImageVersionCheck(profile, imageVersioned(version))
                .run(profile.defaultEndpoint(), profile.defaultContainer());

        assertEquals(status, r.status());
        assertEquals(message, r.message());
        assertEquals(fix, r.fix());
    }

    @Test
    void theImageConstructorKeepsTheMinimum() {
        CheckResult r = new ImageVersionCheck("floci/floci", imageVersioned("1.4.9")).run("http://localhost:4566", "floci");

        assertEquals(CheckStatus.warn, r.status());
    }

    /** A local image whose version label is {@code version}, or that has none when it is null. */
    private static DockerClient imageVersioned(String version) {
        return new DockerClient() {
            @Override
            public boolean isImagePresent(String image) {
                return true;
            }

            @Override
            public Optional<String> imageLabel(String image, String key) {
                return Optional.ofNullable(version);
            }
        };
    }
}
