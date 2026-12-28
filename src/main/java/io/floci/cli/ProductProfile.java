package io.floci.cli;

import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * The single source of per-product configuration for the unified command tree.
 * Every value that differs between the AWS, GCP, Azure, and OCI emulators lives here;
 * command classes are parameterized with one of the four constants below.
 */
public record ProductProfile(
        String name,             // CLI group name: "aws" | "gcp" | "az" | "oci"
        String displayName,      // banner name: "Floci" | "Floci GCP" | "Floci Azure" | "Floci OCI"
        String image,            // Docker image without tag
        String defaultContainer,
        int defaultPort,
        String envPrefix,        // FLOCI | FLOCI_GCP | FLOCI_AZ | FLOCI_OCI
        String controlPrefix,    // control-plane path prefix on the server: /_floci for every product
        String legacyControlPrefix, // prefix of images released before the /_floci contract, or null
        String contractRelease,  // first emulator release that serves the /_floci contract
        Map<String, String> startEnv  // extra container env on 'start', keyed by envVar suffix
) {

    public String defaultEndpoint() {
        return "http://localhost:" + defaultPort;
    }

    public String defaultImageRef() {
        return image + ":latest";
    }

    /** {@code envVar("SERVICES")} → {@code FLOCI_GCP_SERVICES} */
    public String envVar(String suffix) {
        return envPrefix + "_" + suffix;
    }

    /** Explicit product prefix for copyable hints, independent of the configured default. */
    public String commandPrefix() {
        return explicitCommandPrefix();
    }

    /** Always names the tree: a bare {@code floci} goes to whatever default product is configured. */
    public String explicitCommandPrefix() {
        return "floci " + name;
    }

    /**
     * The config profile this tree applies when no {@code --profile} is given. One per product:
     * profiles are shared by every tree, and a port or state directory meant for one emulator must
     * not reach another.
     */
    public String defaultProfile() {
        return "aws".equals(name) ? "default" : "default-" + name;
    }

    /** The product whose {@link #defaultProfile()} is {@code profileName}, if it is one. */
    public static Optional<ProductProfile> ofDefaultProfile(String profileName) {
        return Stream.of(AWS, GCP, AZ, OCI).filter(p -> p.defaultProfile().equals(profileName)).findFirst();
    }

    /**
     * The Docker resource namespace an instance in {@code container} gets when none is set: none
     * for the default container, so its child containers keep their names; otherwise the container
     * name without the default-container prefix. The emulator already prefixes child names with
     * {@code floci-<cloud>-}, so {@code floci-gcp-b} becomes {@code b}, not
     * {@code floci-gcp-floci-gcp-b-...}.
     */
    public String resourceNamespace(String container) {
        if (container == null || container.equals(defaultContainer)) return null;
        String prefix = defaultContainer + "-";
        return container.startsWith(prefix) && container.length() > prefix.length()
                ? container.substring(prefix.length())
                : container;
    }

    /** GitHub repository of the product's emulator server, for issue-tracker hints. */
    public String serverRepo() {
        return "https://github.com/floci-io/" + ("aws".equals(name) ? "floci" : "floci-" + name);
    }

    /**
     * The control-plane prefix every emulator serves since its contract release. An image older than
     * that answers 404 there; the client then falls back to {@link #legacyControlPrefix()} (gcp and
     * oci; aws and az images always served {@code /_floci/health}). Remove the legacy fields once the
     * oldest supported image carries the contract.
     */
    public static final String CONTROL_PREFIX = "/_floci";

    /** The emulator's own name: {@code floci} for aws, {@code floci-<name>} otherwise. */
    public String emulatorName() {
        return emulatorName(name);
    }

    /** {@link #emulatorName()} of a cloud named in a health answer ({@code aws|az|gcp|oci}). */
    public static String emulatorName(String cloud) {
        return "aws".equals(cloud) ? "floci" : "floci-" + cloud;
    }

    public static final ProductProfile AWS = new ProductProfile(
            "aws", "Floci AWS", "floci/floci", "floci", 4566, "FLOCI", CONTROL_PREFIX, null, "2.6.0", Map.of());

    public static final ProductProfile GCP = new ProductProfile(
            "gcp", "Floci GCP", "floci/floci-gcp", "floci-gcp", 4588, "FLOCI_GCP", CONTROL_PREFIX, "/_floci-gcp", "0.14.0",
            Map.of());

    // TLS is always on: the az CLI's MSAL refuses an HTTP authority, so 'floci az setup' needs
    // HTTPS. floci-az serves HTTP and HTTPS on the same port, so HTTP clients are unaffected.
    public static final ProductProfile AZ = new ProductProfile(
            "az", "Floci Azure", "floci/floci-az", "floci-az", 4577, "FLOCI_AZ", CONTROL_PREFIX, null, "0.18.0",
            Map.of("TLS_ENABLED", "true"));

    public static final ProductProfile OCI = new ProductProfile(
            "oci", "Floci OCI", "floci/floci-oci", "floci-oci", 4599, "FLOCI_OCI", CONTROL_PREFIX, "/_floci-oci", "0.7.0",
            Map.of());
}
