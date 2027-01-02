package io.floci.cli.commands.gcp;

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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;

@Command(
        name = "env",
        description = "Print GCP environment variables to connect to Floci GCP",
        mixinStandardHelpOptions = true
)
public class GcpEnvCommand implements Callable<Integer> {

    private static final int DEFAULT_PORT = 4588;
    private static final int HTTPS_DEFAULT_PORT = 443;

    private static final Set<String> ALL_SERVICES =
            Set.of("gcs", "pubsub", "firestore", "datastore", "secretmanager", "iam", "firebaseauth");

    private record ParsedEndpoint(String gcsUrl, String hostPort) {
    }

    @Mixin
    GlobalOptions global = new GlobalOptions(ProductProfile.GCP);

    @Option(names = {"--service"},
            description = "Comma-separated services: gcs,pubsub,firestore,datastore,secretmanager,iam,firebaseauth",
            paramLabel = "<csv>")
    String serviceFilter;

    @Option(names = {"--shell"},
            description = "Shell format: bash, zsh, sh, fish, powershell (default: bash)",
            defaultValue = "bash",
            paramLabel = "<shell>")
    String shell;

    private final DockerClient docker;

    public GcpEnvCommand() { this(new DockerClient()); }

    public GcpEnvCommand(DockerClient docker) { this.docker = docker; }

    @Override
    public Integer call() {
        Printer printer = global.printer();
        if (!ShellExport.isSupported(shell)) {
            printer.error(ShellExport.unsupported(shell));
            return 2;
        }
        List<String> requestedServices = resolveServices();
        for (String svc : requestedServices) {
            if (!ALL_SERVICES.contains(svc)) {
                printer.error("Unknown service '" + svc + "'.\nUse --service with gcs, pubsub, firestore, datastore, secretmanager, iam or firebaseauth.");
                return 2;
            }
        }
        String effectiveEndpoint = global.resolvedEndpoint(docker, printer::warn);
        ParsedEndpoint parsedEndpoint = parseEndpoint(effectiveEndpoint);

        Map<String, String> vars = new LinkedHashMap<>();
        for (String svc : requestedServices) {
            String name = envVarName(svc);
            String value = buildValue(svc, parsedEndpoint);
            vars.put(name, value);
        }

        if (printer.format() != OutputFormat.text) {
            printer.structured(new LinkedHashMap<>(vars));
            return 0;
        }

        for (Map.Entry<String, String> entry : vars.entrySet()) {
            printer.println(ShellExport.formatExport(shell, entry.getKey(), entry.getValue()));
        }
        printer.println("");
        printer.println(Ansi.gray("# Run: " + ShellExport.loadHint(shell, "floci gcp env" + global.envLoadFlags(shell))));

        return 0;
    }

    private List<String> resolveServices() {
        if (serviceFilter != null && !serviceFilter.isBlank()) {
            List<String> result = new ArrayList<>();
            for (String s : serviceFilter.split(",")) {
                String svc = s.trim().toLowerCase(Locale.ROOT);
                if (ALL_SERVICES.contains(svc)) result.add(svc);
                else if (!svc.isEmpty()) result.add(s.trim());
            }
            return result;
        }
        return List.of("gcs", "pubsub", "firestore", "datastore", "secretmanager");
    }

    private String envVarName(String service) {
        return switch (service) {
            case "gcs"           -> "STORAGE_EMULATOR_HOST";
            case "pubsub"        -> "PUBSUB_EMULATOR_HOST";
            case "firestore"     -> "FIRESTORE_EMULATOR_HOST";
            case "datastore"     -> "DATASTORE_EMULATOR_HOST";
            case "secretmanager" -> "SECRET_MANAGER_EMULATOR_HOST";
            case "iam"           -> "IAM_EMULATOR_HOST";
            case "firebaseauth"  -> "FIREBASE_AUTH_EMULATOR_HOST";
            default              -> service.toUpperCase().replace('-', '_') + "_EMULATOR_HOST";
        };
    }

    private String buildValue(String service, ParsedEndpoint endpoint) {
        // GCS SDK expects a full URL; the rest expect host:port
        if ("gcs".equals(service)) {
            return endpoint.gcsUrl();
        }
        return endpoint.hostPort();
    }

    private static ParsedEndpoint parseEndpoint(String endpoint) {
        String defaultHostPort = "localhost:" + DEFAULT_PORT;
        ParsedEndpoint fallback = new ParsedEndpoint("http://" + defaultHostPort, defaultHostPort);
        if (endpoint == null || endpoint.isBlank()) {
            return fallback;
        }
        try {
            // A path, query or fragment can hold "://" too, and that is no scheme.
            String url = endpoint.trim().replaceFirst("^(?![^/?#]*://)", "http://");
            int schemeEnd = url.indexOf("://");
            String scheme = url.substring(0, schemeEnd).toLowerCase(Locale.ROOT);
            // URL accepts Compose hostnames with underscores; URI cannot split their authority.
            // Parse authority with http:// because URL rejects unknown schemes.
            URL parsed = URL.of(URI.create("http://" + url.substring(schemeEnd + 3)), null);
            String host = parsed.getHost();
            if (host == null || host.isBlank()) {
                host = "localhost";
            }
            int explicitPort = parsed.getPort();
            String path = parsed.getPath() == null ? "" : parsed.getPath().replaceAll("/+$", "");
            if (explicitPort > 0) {
                String hostPort = host + ":" + explicitPort;
                return new ParsedEndpoint(scheme + "://" + hostPort + path, hostPort);
            }
            if ("https".equals(scheme)) {
                return new ParsedEndpoint("https://" + host + path, host + ":" + HTTPS_DEFAULT_PORT);
            }
            String hostPort = host + ":" + DEFAULT_PORT;
            return new ParsedEndpoint(scheme + "://" + hostPort + path, hostPort);
        } catch (IllegalArgumentException | MalformedURLException e) {
            return fallback;
        }
    }
}
