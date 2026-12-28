package io.floci.cli.commands.az;

import io.floci.cli.GlobalOptions;
import io.floci.cli.ProductProfile;
import io.floci.cli.config.InstanceState;
import io.floci.cli.docker.DockerClient;
import io.floci.cli.doctor.checks.AzCliConnectionStringCheck;
import io.floci.cli.http.FlociHttpClient;
import io.floci.cli.output.Ansi;
import io.floci.cli.output.OutputFormat;
import io.floci.cli.output.Printer;
import io.floci.cli.output.ShellExport;
import picocli.CommandLine.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;

@Command(
        name = "env",
        description = "Print Azure environment variables to connect to Floci Azure",
        mixinStandardHelpOptions = true
)
public class AzEnvCommand implements Callable<Integer> {

    private static final String DEV_ACCOUNT = "devstoreaccount1";
    private static final String DEV_KEY =
            "Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==";

    private static final Set<String> ALL_SERVICES =
            Set.of("blob", "queue", "table", "functions", "app-config", "key-vault");

    @Mixin
    GlobalOptions global = new GlobalOptions(ProductProfile.AZ);

    @Option(names = {"--format"},
            description = "Output mode: connection-string, sdk-vars (default: connection-string)",
            defaultValue = "connection-string",
            paramLabel = "connection-string|sdk-vars")
    String format;

    @Option(names = {"--service"},
            description = "Comma-separated services for sdk-vars mode: blob,queue,table,functions,app-config,key-vault",
            paramLabel = "<csv>")
    String serviceFilter;

    @Option(names = {"--account"},
            description = "Storage account name (default: devstoreaccount1)",
            defaultValue = "${FLOCI_AZ_ACCOUNT:-devstoreaccount1}",
            paramLabel = "<name>")
    String account;

    @Option(names = {"--host"},
            description = {"Override the endpoint hostname (or set FLOCI_AZ_HOST).",
                    "Default: selected host; 127.0.0.1 for loopback."},
            paramLabel = "<host>")
    String host = System.getenv("FLOCI_AZ_HOST");

    @Option(names = {"--shell"},
            description = "Shell format: bash, zsh, sh, fish, powershell (default: bash)",
            defaultValue = "bash",
            paramLabel = "<shell>")
    String shell;

    private final DockerClient docker;
    private final Path stateRoot;
    private final AzSetupCommand.CertSource certSource;

    public AzEnvCommand() {
        this(InstanceState.defaultRoot(),
                endpoint -> new FlociHttpClient(endpoint, ProductProfile.AZ).tlsCert());
    }

    /**
     * Test seam: {@code stateRoot} stands in for {@code ~/.floci}, where 'floci az setup' wrote
     * each instance's config dir and CA; {@code certSource} reads the running server's CA.
     */
    public AzEnvCommand(Path stateRoot, AzSetupCommand.CertSource certSource) {
        this(stateRoot, certSource, new DockerClient());
    }

    public AzEnvCommand(Path stateRoot, AzSetupCommand.CertSource certSource, DockerClient docker) {
        this.docker = docker;
        this.stateRoot = stateRoot;
        this.certSource = certSource;
    }

    @Override
    public Integer call() {
        Printer printer = global.printer();
        if (!ShellExport.isSupported(shell)) {
            printer.error(ShellExport.unsupported(shell));
            return 2;
        }
        if (!"connection-string".equalsIgnoreCase(format) && !"sdk-vars".equalsIgnoreCase(format)) {
            printer.error("Unknown format '" + format + "'.\nUse --format connection-string or sdk-vars.");
            return 2;
        }
        List<String> requestedServices = resolveServices();
        for (String svc : requestedServices) {
            if (!ALL_SERVICES.contains(svc)) {
                printer.error("Unknown service '" + svc + "'.\nUse --service with blob, queue, table, functions, app-config or key-vault.");
                return 2;
            }
        }
        String effectiveEndpoint = global.resolvedEndpoint(docker, printer::warn);
        String baseUrl = baseUrl(effectiveEndpoint);

        boolean sdkVarsMode = "sdk-vars".equalsIgnoreCase(format) || serviceFilter != null;
        Map<String, String> azCliVars = azCliVars(printer, effectiveEndpoint);

        if (printer.format() != OutputFormat.text) {
            Map<String, Object> out = new LinkedHashMap<>();
            if (!sdkVarsMode) {
                out.put("AZURE_STORAGE_CONNECTION_STRING",
                        AzCliConnectionStringCheck.buildConnectionString(account, baseUrl));
            } else {
                out.put("AZURE_STORAGE_ACCOUNT", account);
                out.put("AZURE_STORAGE_KEY", DEV_KEY);
                for (String svc : requestedServices) {
                    out.put(envVarName(svc), buildEndpointUrl(svc, baseUrl, account));
                }
            }
            out.putAll(azCliVars);
            printer.structured(out);
            return 0;
        }

        if (!sdkVarsMode) {
            String connStr = AzCliConnectionStringCheck.buildConnectionString(account, baseUrl);
            printer.println(ShellExport.formatExport(shell, "AZURE_STORAGE_CONNECTION_STRING", connStr));
            printAzCliVars(printer, azCliVars);
            printer.println("");
            printer.println(Ansi.gray("# Run: " + ShellExport.loadHint(shell, "floci az env" + global.envLoadFlags(shell))));
        } else {
            printer.println(ShellExport.formatExport(shell, "AZURE_STORAGE_ACCOUNT", account));
            printer.println(ShellExport.formatExport(shell, "AZURE_STORAGE_KEY", DEV_KEY));
            for (String svc : requestedServices) {
                printer.println(ShellExport.formatExport(shell, envVarName(svc), buildEndpointUrl(svc, baseUrl, account)));
            }
            printAzCliVars(printer, azCliVars);
            printer.println("");
            printer.println(Ansi.gray("# Run: " + ShellExport.loadHint(shell, "floci az env --format sdk-vars" + global.envLoadFlags(shell))));
        }

        return 0;
    }

    // Only after 'floci az setup' has run: point a plain 'az' in this shell at the isolated config
    // and make it trust floci-az's certificate. A --global setup leaves no config dir, so the
    // bundle is exported and AZURE_CONFIG_DIR is cleared (a null value).
    // The state is per instance (keyed by container), so --profile and --container pick the
    // setup that belongs to the emulator this env points at.
    private Map<String, String> azCliVars(Printer printer, String endpoint) {
        Map<String, String> vars = new LinkedHashMap<>();
        Path dir;
        try {
            dir = InstanceState.dir(stateRoot, ProductProfile.AZ, global.container);
        } catch (IllegalArgumentException e) {
            return vars; // not a usable container name; the storage variables still stand
        }
        Path configDir = dir.resolve(AzSetupCommand.CONFIG_DIR_NAME);
        Path bundle = dir.resolve(AzSetupCommand.BUNDLE_NAME);
        if (Files.isDirectory(configDir)) {
            vars.put("AZURE_CONFIG_DIR", configDir.toAbsolutePath().toString());
        } else if (Files.isRegularFile(bundle)) {
            // Set up with --global: clear an AZURE_CONFIG_DIR a previous 'eval $(floci az env)'
            // left in this shell, or plain 'az' keeps using that other instance's isolated login.
            vars.put("AZURE_CONFIG_DIR", null);
        }
        if (Files.isRegularFile(bundle)) vars.put("REQUESTS_CA_BUNDLE", bundle.toAbsolutePath().toString());
        warnIfCertificateChanged(printer, dir.resolve(AzSetupCommand.CA_NAME), endpoint);
        return vars;
    }

    // A container recreated without a persist dir generates a new CA, and the saved bundle then
    // fails every az call with a TLS error that says nothing about why. Warn on stderr, which
    // 'eval $(floci az env)' leaves visible. Any failure to fetch stays silent: env must keep
    // working with the emulator stopped.
    private void warnIfCertificateChanged(Printer printer, Path savedCa, String endpoint) {
        if (!Files.isRegularFile(savedCa)) return;
        try {
            String live = certSource.fetch(endpoint);
            if (!live.strip().equals(Files.readString(savedCa).strip())) {
                printer.warn("The Floci Azure certificate changed since 'floci az setup' ran.\n"
                        + "Run 'floci az setup" + global.instanceSelector() + "' to trust the new one.");
            }
        } catch (Exception ignored) {
        }
    }


    private void printAzCliVars(Printer printer, Map<String, String> vars) {
        vars.forEach((key, value) -> printer.println(value == null
                ? ShellExport.formatUnset(shell, key)
                : ShellExport.formatExport(shell, key, value)));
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
        return List.of("blob", "queue", "table", "functions", "app-config", "key-vault");
    }

    private String envVarName(String service) {
        return switch (service) {
            case "blob"       -> "AZURE_STORAGE_BLOB_ENDPOINT";
            case "queue"      -> "AZURE_STORAGE_QUEUE_ENDPOINT";
            case "table"      -> "AZURE_STORAGE_TABLE_ENDPOINT";
            case "functions"  -> "AZURE_FUNCTIONS_ENDPOINT";
            case "app-config" -> "AZURE_APP_CONFIGURATION_ENDPOINT";
            case "key-vault"  -> "AZURE_KEY_VAULT_ENDPOINT";
            default           -> "AZURE_" + service.toUpperCase().replace('-', '_') + "_ENDPOINT";
        };
    }

    private String buildEndpointUrl(String service, String baseUrl, String accountName) {
        String base = baseUrl + "/" + accountName;
        return switch (service) {
            case "blob"       -> base;
            case "queue"      -> base + "-queue";
            case "table"      -> base + "-table";
            case "functions"  -> base + "-functions";
            case "app-config" -> base + "-appconfig";
            case "key-vault"  -> base + "-keyvault";
            default           -> base + "-" + service;
        };
    }

    private String baseUrl(String endpoint) {
        // A path, query or fragment can hold "://" too, and that is no scheme.
        String url = endpoint.replaceFirst("^(?![^/?#]*://)", "http://");
        // FLOCI_AZ_ENDPOINT set but empty selects no remote host.
        if (host == null && !endpoint.isBlank() && !GlobalOptions.isLoopback(url)) {
            // Callers append the account path, so a query or fragment cannot stay.
            return url.replaceFirst("/*([?#].*)?$", "");
        }
        int port = AzCliConnectionStringCheck.endpointPort(endpoint);
        return "http://" + (host == null ? AzCliConnectionStringCheck.LOOPBACK_HOST : host) + ":" + (port == -1 ? 4577 : port);
    }
}
