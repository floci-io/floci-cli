package io.floci.cli.doctor.checks;

import io.floci.cli.GlobalOptions;
import io.floci.cli.ProductProfile;
import io.floci.cli.docker.DockerClient;
import io.floci.cli.doctor.Check;
import io.floci.cli.doctor.CheckResult;
import io.floci.cli.http.EmulatorDownException;
import io.floci.cli.http.EmulatorUnavailableException;
import io.floci.cli.http.FlociHttpClient;
import io.floci.cli.http.FlociHttpClient.HealthInfo;
import io.floci.cli.http.WrongEmulatorException;

import java.time.Duration;
import java.util.function.BiPredicate;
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
    // (container, endpoint): whether that container is the server, so a DOWN or a 503 that says UP can point at its logs
    private final BiPredicate<String, String> serves;

    public EndpointReachableCheck() {
        this(FlociHttpClient.DEFAULT_CONTROL_PREFIX);
    }

    public EndpointReachableCheck(String controlPrefix) {
        this.controlPrefix = controlPrefix;
        this.commandPrefix = "floci";
        this.product = null;
        this.clients = endpoint -> new FlociHttpClient(endpoint, controlPrefix);
        this.serves = (container, endpoint) -> false;
    }

    /**
     * {@code product}'s health endpoint, with a hint that names its tree. An image older than the
     * product's {@code /_floci} contract release still passes, as a warning to upgrade.
     * {@code docker} says whether the selected container is the server that answered.
     */
    public EndpointReachableCheck(ProductProfile product, DockerClient docker) {
        this.controlPrefix = product.controlPrefix();
        this.commandPrefix = product.explicitCommandPrefix();
        this.product = product;
        this.clients = endpoint -> new FlociHttpClient(endpoint, product);
        this.serves = (container, endpoint) -> GlobalOptions.publishes(docker, container, product.defaultPort(), endpoint);
    }

    @Override
    public CheckResult run(String endpoint, String container) {
        return run(endpoint, container, "");
    }

    @Override
    public CheckResult run(String endpoint, String container, String selector) {

        FlociHttpClient client = clients.apply(endpoint);
        String reachable;
        Exception failure = null;
        try {
            HealthInfo health = client.health(Duration.ofSeconds(3));
            reachable = endpoint + " is reachable (server v" + health.version() + ")";
        } catch (WrongEmulatorException e) {
            String[] lines = e.getMessage().split("\n", 2);
            return CheckResult.fail("endpoint.reachable", lines[0], lines.length > 1 ? lines[1] : null);
        } catch (EmulatorDownException e) {
            return CheckResult.fail("endpoint.reachable", e.getMessage(), logsHint(endpoint, container, selector));
        } catch (Exception e) {
            // The health body could not be read as JSON, or the request failed. Only then ask the
            // cheaper status-only question, so a reachable server with an odd body still passes.
            reachable = client.isReachable() ? endpoint + " is reachable" : null;
            failure = e;
        }
        if (reachable == null) {
            return CheckResult.fail("endpoint.reachable",
                    "GET " + controlPrefix + "/health at " + endpoint + " did not return 200",
                    failure instanceof EmulatorUnavailableException
                            ? logsHint(endpoint, container, selector)
                            : "Is Floci running? Try '" + commandPrefix + " start" + selector + "'.");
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

    /** The next step when the emulator answered but cannot serve: its logs. */
    private String logsHint(String endpoint, String container, String selector) {
        // logs reads the container and ignores --endpoint.
        String logs = selector.replace(" --endpoint " + GlobalOptions.shellWord(endpoint), "");
        return serves.test(container, endpoint)
                ? "Check '" + commandPrefix + " logs" + logs + "' for the cause."
                : "Check that emulator's logs for the cause.";
    }
}
