package io.floci.cli.doctor.checks;

import io.floci.cli.ProductProfile;
import io.floci.cli.doctor.Check;
import io.floci.cli.doctor.CheckResult;
import io.floci.cli.http.EmulatorDownException;
import io.floci.cli.http.FlociHttpClient;
import io.floci.cli.http.WrongEmulatorException;

import java.time.Duration;
import java.util.function.Function;

public class EndpointReachableCheck implements Check {

    @Override
    public String name() {
        return "endpoint.reachable";
    }

    private final String controlPrefix;
    private final String commandPrefix;
    private final ProductProfile product;   // null: a bare prefix, no fallback and no upgrade warning
    private final Function<String, FlociHttpClient> clients;

    public EndpointReachableCheck() {
        this(FlociHttpClient.DEFAULT_CONTROL_PREFIX);
    }

    public EndpointReachableCheck(String controlPrefix) {
        this.controlPrefix = controlPrefix;
        this.commandPrefix = "floci";
        this.product = null;
        this.clients = endpoint -> new FlociHttpClient(endpoint, controlPrefix);
    }

    /**
     * {@code product}'s health endpoint, with a hint that names its tree. An image older than the
     * product's {@code /_floci} contract release still passes, as a warning to upgrade.
     */
    public EndpointReachableCheck(ProductProfile product) {
        this.controlPrefix = product.controlPrefix();
        this.commandPrefix = product.commandPrefix();
        this.product = product;
        this.clients = endpoint -> new FlociHttpClient(endpoint, product);
    }

    @Override
    public CheckResult run(String endpoint, String container) {
        return run(endpoint, container, "");
    }

    @Override
    public CheckResult run(String endpoint, String container, String selector) {

        FlociHttpClient client = clients.apply(endpoint);
        String reachable;
        try {
            var health = client.health(Duration.ofSeconds(3));
            reachable = endpoint + " is reachable (server v" + health.version() + ")";
        } catch (WrongEmulatorException e) {
            String[] lines = e.getMessage().split("\n", 2);
            return CheckResult.fail("endpoint.reachable", lines[0], lines.length > 1 ? lines[1] : null);
        } catch (EmulatorDownException e) {
            return CheckResult.fail("endpoint.reachable", e.getMessage(),
                    "Check '" + commandPrefix + " logs" + selector + "' for the cause.");
        } catch (Exception e) {
            // The health body could not be read as JSON, or the request failed. Only then ask the
            // cheaper status-only question, so a reachable server with an odd body still passes.
            reachable = client.isReachable() ? endpoint + " is reachable" : null;
        }
        if (reachable == null) {
            return CheckResult.fail("endpoint.reachable",
                    "GET " + controlPrefix + "/health at " + endpoint + " did not return 200",
                    "Is Floci running? Try '" + commandPrefix + " start" + selector + "'.");
        }
        if (product != null && client.usedLegacyFallback()) {
            // Works today through the legacy paths, which newer emulator releases remove.
            return CheckResult.warn("endpoint.reachable",
                    reachable + ", but its image is older than " + product.emulatorName() + " "
                            + product.contractRelease() + ", the first release with the /_floci control plane",
                    "Upgrade the image: 'docker pull " + product.defaultImageRef() + "', then '"
                            + commandPrefix + " restart" + selector + "'.");
        }
        return CheckResult.ok("endpoint.reachable", reachable);
    }
}
