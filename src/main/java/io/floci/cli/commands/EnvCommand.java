package io.floci.cli.commands;

import io.floci.cli.GlobalOptions;
import io.floci.cli.ProductProfile;
import io.floci.cli.docker.DockerClient;
import io.floci.cli.output.Ansi;
import io.floci.cli.output.OutputFormat;
import io.floci.cli.output.Printer;
import io.floci.cli.output.ShellExport;
import picocli.CommandLine.*;

import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;

@Command(
        name = "env",
        description = "Print AWS environment variables to connect to Floci AWS",
        mixinStandardHelpOptions = true
)
public class EnvCommand implements Callable<Integer> {

    @Mixin
    GlobalOptions global = new GlobalOptions();

    @Option(names = {"--host"},
            description = {"Override the endpoint hostname (or set FLOCI_HOST).",
                    "Default: selected host; localhost.floci.io for loopback."},
            paramLabel = "<host>")
    String host = System.getenv("FLOCI_HOST");

    @Option(names = {"--region"},
            description = "AWS region (default: us-east-1)",
            defaultValue = "${AWS_DEFAULT_REGION:-us-east-1}",
            paramLabel = "<region>")
    String region;

    @Option(names = {"--shell"},
            description = "Shell format: bash, zsh, sh, fish, powershell (default: bash)",
            defaultValue = "bash",
            paramLabel = "<shell>")
    String shell;

    private final DockerClient docker;

    public EnvCommand() { this(new DockerClient()); }

    public EnvCommand(DockerClient docker) { this.docker = docker; }

    @Override
    public Integer call() throws MalformedURLException {
        Printer printer = global.printer();
        if (!ShellExport.isSupported(shell)) {
            printer.error(ShellExport.unsupported(shell));
            return 2;
        }
        String effectiveEndpoint = global.resolvedEndpoint(docker, printer::warn);
        String endpointUrl = endpointUrl(effectiveEndpoint);

        Map<String, String> vars = new LinkedHashMap<>();
        vars.put("AWS_ENDPOINT_URL", endpointUrl);
        vars.put("AWS_ACCESS_KEY_ID", "test");
        vars.put("AWS_SECRET_ACCESS_KEY", "test");
        vars.put("AWS_DEFAULT_REGION", region);

        if (printer.format() != OutputFormat.text) {
            printer.structured(vars);
            return 0;
        }

        for (Map.Entry<String, String> entry : vars.entrySet()) {
            printer.println(ShellExport.formatExport(shell, entry.getKey(), entry.getValue()));
        }
        printer.println("");
        printer.println(Ansi.gray("# Run: " + ShellExport.loadHint(shell, ProductProfile.AWS.explicitCommandPrefix() + " env" + global.envLoadFlags(shell))));
        return 0;
    }

    private String endpointUrl(String endpoint) throws MalformedURLException {
        String url = endpoint.contains("://") ? endpoint : "http://" + endpoint;
        String exportHost = host;
        if (exportHost == null) {
            if (!GlobalOptions.isLoopback(url)) return url;
            exportHost = "localhost.floci.io";
        }
        // URL accepts Compose hostnames with underscores; URI cannot split their authority.
        URL parsed = URL.of(URI.create(url), null);
        String authority = (parsed.getUserInfo() == null ? "" : parsed.getUserInfo() + "@")
                + exportHost + (parsed.getPort() == -1 ? "" : ":" + parsed.getPort());
        // Replace only the authority, retaining the scheme and the raw, possibly encoded suffix.
        int authorityStart = url.indexOf("://") + 3;
        return url.substring(0, authorityStart) + authority
                + url.substring(authorityStart + parsed.getAuthority().length());
    }
}
