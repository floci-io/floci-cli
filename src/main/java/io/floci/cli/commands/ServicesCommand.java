package io.floci.cli.commands;

import io.floci.cli.GlobalOptions;
import io.floci.cli.ProductProfile;
import io.floci.cli.docker.CachingDockerClient;
import io.floci.cli.docker.DockerClient;
import io.floci.cli.http.EmulatorDownException;
import io.floci.cli.http.EmulatorUnavailableException;
import io.floci.cli.http.FlociException;
import io.floci.cli.http.FlociHttpClient;
import io.floci.cli.http.FlociHttpClient.HealthInfo;
import io.floci.cli.http.WrongEmulatorException;
import io.floci.cli.output.Ansi;
import io.floci.cli.output.Glyphs;
import io.floci.cli.output.OutputFormat;
import io.floci.cli.output.Printer;
import picocli.CommandLine.*;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

@Command(
        name = "services",
        description = "List services available in the running Floci AWS instance",
        mixinStandardHelpOptions = true
)
public class ServicesCommand implements Callable<Integer> {

    protected final ProductProfile profile;

    @Mixin
    protected GlobalOptions global;

    public ServicesCommand() {
        this(ProductProfile.AWS);
    }

    protected ServicesCommand(ProductProfile profile) {
        this(profile, new CachingDockerClient());
    }

    public ServicesCommand(ProductProfile profile, DockerClient docker) {
        this.docker = docker;
        this.profile = profile;
        this.global = new GlobalOptions(profile);
    }

    private final DockerClient docker;

    @Override
    public Integer call() {
        Printer printer = global.printer();
        // Resolve the endpoint from the container's port mapping, like status/wait/env do,
        // so a container started with --port <n> is still found without --endpoint.
        String effectiveEndpoint = global.resolvedEndpoint(docker);
        FlociHttpClient client = new FlociHttpClient(effectiveEndpoint, profile);

        List<String> services;
        try {
            HealthInfo health = client.health();
            services = Arrays.asList(health.services());
        } catch (WrongEmulatorException e) {
            printer.error(e.getMessage());
            return 1;
        } catch (EmulatorDownException e) {
            printer.error(e.getMessage() + "\n" + logsHint(effectiveEndpoint));
            return 1;
        } catch (Exception e) {
            // A 3xx, or a 2xx that is not JSON: the client's message names the answer.
            if (e instanceof FlociException f && f.status() > 0 && f.status() < 400) {
                printer.error(f.getMessage(), "Run '" + profile.explicitCommandPrefix() + " status"
                        + global.instanceSelector() + "' to check the emulator.");
                return 1;
            }
            // An HTTP status is an answer: the endpoint was reached.
            String opener = e instanceof FlociException f && f.status() != 0
                    ? profile.displayName() + " at " + effectiveEndpoint + " did not return 200."
                    : "Could not reach " + profile.displayName() + " at " + effectiveEndpoint + ".";
            printer.error(opener + "\n"
                    + (e instanceof EmulatorUnavailableException
                            ? logsHint(effectiveEndpoint)
                            : "Is " + profile.displayName() + " running? Try '" + profile.explicitCommandPrefix() + " start" + global.instanceSelector() + "'."));
            return 1;
        }

        if (printer.format() != OutputFormat.text) {
            printer.structured(Map.of("services", services, "count", services.size()));
            return 0;
        }

        printer.println(Ansi.bold(profile.displayName() + " Services") + "  " + Ansi.gray("(" + services.size() + " enabled)"));
        printer.println("");
        for (String svc : services) {
            printer.println("  " + Ansi.green(Glyphs.ok()) + "  " + svc);
        }
        if (services.isEmpty()) {
            printer.println("  " + Ansi.gray("(no services reported)"));
        }

        return 0;
    }

    /** The next step when the emulator at {@code endpoint} answered but cannot serve: its logs. */
    private String logsHint(String endpoint) {
        // logs reads the container and ignores --endpoint.
        String logs = global.instanceSelector().replace(" --endpoint " + GlobalOptions.shellWord(global.endpoint), "");
        return GlobalOptions.publishes(docker, global.container, profile.defaultPort(), endpoint)
                ? "Check '" + profile.explicitCommandPrefix() + " logs" + logs + "' for the cause."
                : "Check that emulator's logs for the cause.";
    }
}
