package io.floci.cli.commands;

import io.floci.cli.GlobalOptions;
import io.floci.cli.ProductProfile;
import io.floci.cli.ServerCompatibility;
import io.floci.cli.docker.DockerClient;
import io.floci.cli.docker.DockerException;
import io.floci.cli.http.FlociHttpClient;
import io.floci.cli.http.FlociHttpClient.HealthInfo;
import io.floci.cli.output.Ansi;
import io.floci.cli.output.OutputFormat;
import io.floci.cli.output.Printer;
import picocli.CommandLine.*;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;

@Command(
        name = "status",
        description = "Show Floci AWS container and server status",
        mixinStandardHelpOptions = true
)
public class StatusCommand implements Callable<Integer> {

    protected final ProductProfile profile;

    @Mixin
    protected GlobalOptions global;

    public StatusCommand() {
        this(ProductProfile.AWS);
    }

    protected StatusCommand(ProductProfile profile) {
        this(profile, new DockerClient());
    }

    /** Test seam: {@code docker} answers the container lookup. */
    public StatusCommand(ProductProfile profile, DockerClient docker) {
        this.profile = profile;
        this.global = new GlobalOptions(profile);
        this.docker = docker;
    }

    private final DockerClient docker;

    @Override
    public Integer call() {
        Printer printer = global.printer();

        // Gather container info
        String containerState = "not found";
        String containerImage = "";
        String containerPorts = "";
        String effectiveEndpoint = global.endpoint;
        boolean endpointKnown = global.canUseConfiguredEndpoint();
        try {
            Optional<DockerClient.ContainerInfo> info = docker.inspectContainer(global.container);
            if (info.isPresent()) {
                containerState = info.get().state();
                containerImage = info.get().image();
                containerPorts = info.get().ports();
                String published = global.configuredEndpointWins() ? null : global.endpointFromPorts(containerPorts, null);
                if (published != null) {
                    effectiveEndpoint = published;
                    endpointKnown = true;
                }
            }
        } catch (DockerException e) {
            containerState = "error: " + e.getMessage();
        }

        // Gather server info
        String serverVersion = "unavailable";
        String serverEdition = "";
        boolean reachable = false;
        if (!endpointKnown) effectiveEndpoint = null;
        if (endpointKnown) {
            FlociHttpClient client = new FlociHttpClient(effectiveEndpoint, profile);
            try {
                HealthInfo health = client.health();
                serverVersion = health.version();
                serverEdition = health.edition();
                reachable = true;
            } catch (Exception ignored) {}
        }
        // On stderr, so structured output stays one document.
        ServerCompatibility.warning(profile, serverVersion, global.instanceSelector()).ifPresent(printer::warn);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("container", global.container);
        data.put("state", containerState);
        data.put("image", containerImage);
        data.put("ports", containerPorts);
        data.put("endpoint", effectiveEndpoint);
        data.put("reachable", reachable);
        data.put("version", serverVersion);
        data.put("edition", serverEdition);

        int exit = exitCode(containerState, reachable);
        if (printer.format() != OutputFormat.text) {
            printer.structured(data);
            return exit;
        }

        printer.println(Ansi.bold(profile.displayName() + " Status"));
        printer.println("");
        String stateColor = switch (containerState) {
            case "running" -> Ansi.green(containerState);
            case "not found" -> Ansi.gray(containerState);
            default -> Ansi.red(containerState);
        };
        printer.println("  Container:  " + global.container + "  " + stateColor);
        if (!containerImage.isBlank()) printer.println("  Image:      " + containerImage);
        if (!containerPorts.isBlank()) printer.println("  Ports:      " + containerPorts);
        printer.println("  Endpoint:   " + (endpointKnown ? effectiveEndpoint : "unknown"));
        printer.println("  Reachable:  " + (reachable ? Ansi.green("yes") : Ansi.red("no")));
        if (reachable) {
            printer.println("  Version:    " + serverVersion);
            if (!serverEdition.isBlank()) printer.println("  Edition:    " + serverEdition);
        }

        if (!reachable && !"running".equals(containerState)) {
            printer.println("");
            printer.println(Ansi.gray("Run '" + profile.commandPrefix() + " start" + global.instanceSelector() + "' to launch " + profile.displayName() + "."));
        }

        return exit;
    }

    /**
     * 0 when the instance is up, 1 when it is not, so a script can ask. Up means the server
     * answers and its container, if there is one, is running. An instance with no container here
     * (a remote endpoint, a Compose service under another name), or whose container docker could
     * not look up, is up when it answers.
     */
    public static int exitCode(String containerState, boolean reachable) {
        // A lookup that failed ("error: ...") says nothing about the container either way.
        boolean containerDown = !"running".equals(containerState) && !"not found".equals(containerState)
                && !containerState.startsWith("error:");
        return reachable && !containerDown ? 0 : 1;
    }

}
