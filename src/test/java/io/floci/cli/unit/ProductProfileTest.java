package io.floci.cli.unit;

import io.floci.cli.ProductProfile;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Pins every field of the four product constants — the drift firewall for the unified tree. */
class ProductProfileTest {

    @Test
    void everyRecoveryPrefixNamesItsProduct() {
        for (ProductProfile product : List.of(ProductProfile.AWS, ProductProfile.GCP, ProductProfile.AZ, ProductProfile.OCI)) {
            assertEquals(product.explicitCommandPrefix(), product.commandPrefix());
        }
    }

    @Test
    void aws() {
        assertEquals("aws", ProductProfile.AWS.name());
        assertEquals("Floci AWS", ProductProfile.AWS.displayName());
        assertEquals("floci/floci", ProductProfile.AWS.image());
        assertEquals("floci/floci:latest", ProductProfile.AWS.defaultImageRef());
        assertEquals("floci", ProductProfile.AWS.defaultContainer());
        assertEquals(4566, ProductProfile.AWS.defaultPort());
        assertEquals("http://localhost:4566", ProductProfile.AWS.defaultEndpoint());
        assertEquals("FLOCI_ENDPOINT", ProductProfile.AWS.envVar("ENDPOINT"));
        assertEquals("/_floci", ProductProfile.AWS.controlPrefix());
        assertNull(ProductProfile.AWS.legacyControlPrefix());
        assertEquals("2.6.0", ProductProfile.AWS.contractRelease());
        assertEquals("floci", ProductProfile.AWS.emulatorName());
        assertEquals("floci aws", ProductProfile.AWS.commandPrefix());
        assertEquals("floci aws", ProductProfile.AWS.explicitCommandPrefix());
        assertEquals(Map.of(), ProductProfile.AWS.startEnv());
    }

    @Test
    void gcp() {
        assertEquals("gcp", ProductProfile.GCP.name());
        assertEquals("Floci GCP", ProductProfile.GCP.displayName());
        assertEquals("floci/floci-gcp", ProductProfile.GCP.image());
        assertEquals("floci-gcp", ProductProfile.GCP.defaultContainer());
        assertEquals(4588, ProductProfile.GCP.defaultPort());
        assertEquals("FLOCI_GCP_CONTAINER", ProductProfile.GCP.envVar("CONTAINER"));
        assertEquals("/_floci", ProductProfile.GCP.controlPrefix());
        assertEquals("/_floci-gcp", ProductProfile.GCP.legacyControlPrefix());
        assertEquals("0.14.0", ProductProfile.GCP.contractRelease());
        assertEquals("floci-gcp", ProductProfile.GCP.emulatorName());
        assertEquals("floci gcp", ProductProfile.GCP.commandPrefix());
        assertEquals("floci gcp", ProductProfile.GCP.explicitCommandPrefix());
        assertEquals(Map.of(), ProductProfile.GCP.startEnv());
    }

    @Test
    void az() {
        assertEquals("az", ProductProfile.AZ.name());
        assertEquals("Floci Azure", ProductProfile.AZ.displayName());
        assertEquals("floci/floci-az", ProductProfile.AZ.image());
        assertEquals("floci-az", ProductProfile.AZ.defaultContainer());
        assertEquals(4577, ProductProfile.AZ.defaultPort());
        assertEquals("FLOCI_AZ_ENDPOINT", ProductProfile.AZ.envVar("ENDPOINT"));
        assertEquals("/_floci", ProductProfile.AZ.controlPrefix());
        assertNull(ProductProfile.AZ.legacyControlPrefix());
        assertEquals("0.18.0", ProductProfile.AZ.contractRelease());
        assertEquals("floci az", ProductProfile.AZ.commandPrefix());
        assertEquals("floci az", ProductProfile.AZ.explicitCommandPrefix());
        assertEquals(Map.of("TLS_ENABLED", "true"), ProductProfile.AZ.startEnv());
    }

    @Test
    void oci() {
        assertEquals("oci", ProductProfile.OCI.name());
        assertEquals("Floci OCI", ProductProfile.OCI.displayName());
        assertEquals("floci/floci-oci", ProductProfile.OCI.image());
        assertEquals("floci-oci", ProductProfile.OCI.defaultContainer());
        assertEquals(4599, ProductProfile.OCI.defaultPort());
        assertEquals("FLOCI_OCI_ENDPOINT", ProductProfile.OCI.envVar("ENDPOINT"));
        assertEquals("/_floci", ProductProfile.OCI.controlPrefix());
        assertEquals("/_floci-oci", ProductProfile.OCI.legacyControlPrefix());
        assertEquals("0.7.0", ProductProfile.OCI.contractRelease());
        assertEquals("floci oci", ProductProfile.OCI.commandPrefix());
        assertEquals("floci oci", ProductProfile.OCI.explicitCommandPrefix());
        assertEquals(Map.of(), ProductProfile.OCI.startEnv());
    }

    @Test
    void resourceNamespaceDropsTheDefaultContainerPrefix() {
        assertNull(ProductProfile.AWS.resourceNamespace("floci"));
        assertNull(ProductProfile.GCP.resourceNamespace("floci-gcp"));
        assertEquals("b", ProductProfile.AWS.resourceNamespace("floci-b"));
        assertEquals("b", ProductProfile.GCP.resourceNamespace("floci-gcp-b"));
        assertEquals("b", ProductProfile.AZ.resourceNamespace("floci-az-b"));
        assertEquals("b", ProductProfile.OCI.resourceNamespace("floci-oci-b"));
        assertEquals("team-b", ProductProfile.GCP.resourceNamespace("team-b"));
        assertEquals("floci-gcp-", ProductProfile.GCP.resourceNamespace("floci-gcp-"));
    }
}
