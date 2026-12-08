package io.floci.cli.doctor.checks;

import io.floci.cli.ProductProfile;
import io.floci.cli.docker.DockerClient;
import io.floci.cli.docker.DockerException;
import io.floci.cli.doctor.Check;
import io.floci.cli.doctor.CheckResult;

public class ImageVersionCheck implements Check {

    @Override
    public String name() {
        return "image.version";
    }

    private final String image;
    private final DockerClient docker;
    /** The oldest server version this CLI supports. */
    public static final String MIN_VERSION = "1.5.0";

    public ImageVersionCheck() {
        this("floci/floci");
    }

    public ImageVersionCheck(String image) {
        this(image, new DockerClient());
    }

    /** {@code docker} is shared across one doctor run so each docker fact is fetched once. */
    public ImageVersionCheck(String image, DockerClient docker) {
        this(image, docker, "floci", true);
    }

    /**
     * {@code product}'s image, with hints that name its tree. Only the AWS image has a minimum: the
     * other emulators are versioned on their own lines (0.x), where it would flag every release.
     */
    public ImageVersionCheck(ProductProfile product, DockerClient docker) {
        this(product.image(), docker, product.explicitCommandPrefix(), "aws".equals(product.name()));
    }

    private ImageVersionCheck(String image, DockerClient docker, String commandPrefix, boolean hasMinimum) {
        this.image = image;
        this.docker = docker;
        this.pullHint = commandPrefix + " start --pull always";
        this.hasMinimum = hasMinimum;
    }

    private final String pullHint;
    private final boolean hasMinimum;

    @Override
    public CheckResult run(String endpoint, String container) {
        return run(endpoint, container, "");
    }

    @Override
    public CheckResult run(String endpoint, String container, String selector) {
        String pullHint = this.pullHint + selector;
        try {
            if (!docker.isImagePresent(image)) {
                return CheckResult.warn("image.version", image + " not present — version cannot be checked",
                        pullHint);
            }
            // Try reading version label from the image
            String version = readImageLabel(docker, image);
            if (version == null) {
                return CheckResult.ok("image.version", "Image version unknown (no label); assuming compatible");
            }
            if (!hasMinimum) {
                return CheckResult.ok("image.version", "Server image version " + version);
            }
            if (meetsMinimum(version, MIN_VERSION)) {
                return CheckResult.ok("image.version", "Server image version " + version + " (>= " + MIN_VERSION + ")");
            }
            return CheckResult.warn("image.version",
                    "Server image version " + version + " is below minimum " + MIN_VERSION,
                    "docker pull " + image + ":latest");
        } catch (DockerException e) {
            return CheckResult.warn("image.version", "Could not check image version: " + e.getMessage(), null);
        }
    }

    private String readImageLabel(DockerClient docker, String image) throws DockerException {
        return docker.imageLabel(image, "org.opencontainers.image.version").orElse(null);
    }

    public static boolean meetsMinimum(String version, String minimum) {
        try {
            int[] v = parseSemVer(version);
            int[] m = parseSemVer(minimum);
            for (int i = 0; i < 3; i++) {
                if (v[i] > m[i]) return true;
                if (v[i] < m[i]) return false;
            }
            return true;
        } catch (Exception e) {
            return true;
        }
    }

    private static int[] parseSemVer(String v) {
        String[] parts = v.replaceAll("[^0-9.]", "").split("\\.", 3);
        int[] result = new int[3];
        for (int i = 0; i < Math.min(parts.length, 3); i++) {
            try { result[i] = Integer.parseInt(parts[i]); } catch (NumberFormatException ignored) {}
        }
        return result;
    }
}
