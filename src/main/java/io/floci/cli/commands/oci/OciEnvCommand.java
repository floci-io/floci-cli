package io.floci.cli.commands.oci;

import io.floci.cli.GlobalOptions;
import io.floci.cli.ProductProfile;
import io.floci.cli.docker.DockerClient;
import io.floci.cli.http.FlociException;
import io.floci.cli.http.FlociHttpClient;
import io.floci.cli.output.Ansi;
import io.floci.cli.output.OutputFormat;
import io.floci.cli.output.Printer;
import io.floci.cli.output.ShellExport;
import picocli.CommandLine.*;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Command(
        name = "env",
        description = "Print OCI environment variables to connect to Floci OCI",
        mixinStandardHelpOptions = true
)
public class OciEnvCommand implements Callable<Integer> {

    @Mixin
    GlobalOptions global = new GlobalOptions(ProductProfile.OCI);

    @Option(names = {"--shell"},
            description = "Shell format: bash, zsh, sh, fish, powershell (default: bash)",
            defaultValue = "bash",
            paramLabel = "<shell>")
    String shell;

    /**
     * The {@code oracle/oci} Terraform provider has no single endpoint: each SDK client is routed
     * on its own through {@code client_host_overrides}, and a client left out goes to real OCI.
     * Keyed by floci-oci's service names (its health map), valued by the provider's
     * {@code RegisterOracleClient} keys, in the order floci-oci's Terraform compat suite uses
     * (compatibility-tests/compat-terraform/test/test_helper/common-setup.bash). Every client is
     * exported whether or not its service is enabled: a disabled service then fails at the
     * emulator instead of reaching a real tenancy.
     */
    public static final Map<String, List<String>> TERRAFORM_CLIENTS = terraformClients();

    private static Map<String, List<String>> terraformClients() {
        Map<String, List<String>> clients = new LinkedHashMap<>();
        clients.put("identity", List.of("oci_identity.IdentityClient"));
        clients.put("objectstorage", List.of("oci_object_storage.ObjectStorageClient"));
        clients.put("queue", List.of("oci_queue.QueueAdminClient"));
        clients.put("kms", List.of("oci_kms.KmsVaultClient"));
        clients.put("vault", List.of("oci_vault.VaultsClient", "oci_secrets.SecretsClient"));
        clients.put("streaming", List.of("oci_streaming.StreamAdminClient"));
        clients.put("functions", List.of("oci_functions.FunctionsManagementClient"));
        clients.put("oke", List.of("oci_containerengine.ContainerEngineClient"));
        clients.put("organizations", List.of("oci_tenantmanagercontrolplane.OrganizationClient",
                "oci_tenantmanagercontrolplane.LinkClient", "oci_tenantmanagercontrolplane.WorkRequestClient"));
        clients.put("psql", List.of("oci_psql.PostgresqlClient"));
        clients.put("artifacts", List.of("oci_artifacts.ArtifactsClient"));
        clients.put("networking", List.of("oci_core.VirtualNetworkClient"));
        clients.put("events", List.of("oci_events.EventsClient"));
        clients.put("notifications", List.of("oci_ons.NotificationControlPlaneClient", "oci_ons.NotificationDataPlaneClient"));
        clients.put("monitoring", List.of("oci_monitoring.MonitoringClient"));
        clients.put("logging", List.of("oci_logging.LoggingManagementClient"));
        clients.put("nosql", List.of("oci_nosql.NosqlClient"));
        clients.put("dns", List.of("oci_dns.DnsClient"));
        clients.put("mysql", List.of("oci_mysql.DbSystemClient", "oci_mysql.DbBackupsClient",
                "oci_mysql.MysqlaasClient", "oci_mysql.WorkRequestsClient"));
        clients.put("containerinstances", List.of("oci_container_instances.ContainerInstanceClient"));
        clients.put("database", List.of("oci_database.DatabaseClient"));
        clients.put("redis", List.of("oci_redis.RedisClusterClient"));
        clients.put("apigateway", List.of("oci_apigateway.GatewayClient", "oci_apigateway.DeploymentClient",
                "oci_apigateway.WorkRequestsClient"));
        clients.put("loadbalancer", List.of("oci_load_balancer.LoadBalancerClient"));
        // floci-oci serves block volumes from its compute service.
        clients.put("compute", List.of("oci_core.ComputeClient", "oci_core.BlockstorageClient"));
        clients.put("recovery", List.of("oci_recovery.DatabaseRecoveryClient"));
        clients.put("integration", List.of("oci_integration.IntegrationInstanceClient"));
        // Served, but floci-oci's Terraform suite routes no client for it yet.
        clients.put("governancerules", List.of());
        return Collections.unmodifiableMap(clients);
    }

    /** The services the emulator at {@code endpoint} runs, as its health reports them. */
    @FunctionalInterface
    public interface RunningServices {
        String[] at(String endpoint) throws FlociException;
    }

    private final DockerClient docker;
    private final RunningServices runningServices;

    public OciEnvCommand() {
        this(new DockerClient(),
                endpoint -> new FlociHttpClient(endpoint, ProductProfile.OCI).health(Duration.ofSeconds(2)).services());
    }

    /** Test seam: {@code runningServices} stands in for the emulator's health. */
    public OciEnvCommand(DockerClient docker, RunningServices runningServices) {
        this.docker = docker;
        this.runningServices = runningServices;
    }

    /** {@code TF_VAR_CLIENT_HOST_OVERRIDES}: every client in {@link #TERRAFORM_CLIENTS}, at {@code endpoint}. */
    public static String terraformOverrides(String endpoint) {
        return TERRAFORM_CLIENTS.values().stream()
                .flatMap(List::stream)
                .map(client -> client + "=" + endpoint)
                .collect(Collectors.joining(";"));
    }

    /** The running services {@link #TERRAFORM_CLIENTS} does not know, so Terraform would send them to real OCI. */
    public static List<String> unrouted(String[] running) {
        return Stream.of(running).filter(service -> !TERRAFORM_CLIENTS.containsKey(service)).toList();
    }

    @Override
    public Integer call() {
        Printer printer = global.printer();
        if (!ShellExport.isSupported(shell)) {
            printer.error(ShellExport.unsupported(shell));
            return 2;
        }
        boolean[] notRunning = {false};
        String endpoint = global.resolvedEndpoint(docker, problem -> {
            notRunning[0] = true;
            printer.warn(problem);
        });

        Map<String, String> vars = new LinkedHashMap<>();
        // OCI SDKs and CLI take one endpoint for every service; ocilocal reads FLOCI_OCI_ENDPOINT.
        vars.put("OCI_CLI_ENDPOINT", endpoint);
        vars.put("FLOCI_OCI_ENDPOINT", endpoint);
        // The oracle/oci Terraform provider routes via per-client host overrides.
        vars.put("TF_VAR_CLIENT_HOST_OVERRIDES", terraformOverrides(endpoint));
        // A container already reported as not running has nothing to ask.
        if (!notRunning[0]) warnUnrouted(printer, endpoint);
        // Select the throwaway profile written by 'floci oci setup', when present.
        // DEFAULT needs no selection — the OCI CLI uses it implicitly.
        try {
            Path config = Path.of(System.getProperty("user.home"), ".oci", "config");
            String setupProfile = OciSetupCommand.detectSetupProfile(config);
            if (setupProfile != null && !"DEFAULT".equals(setupProfile)) {
                vars.put("OCI_CLI_PROFILE", setupProfile);
            }
        } catch (Exception ignored) {
        }

        if (printer.format() != OutputFormat.text) {
            printer.structured(vars);
            return 0;
        }

        for (Map.Entry<String, String> entry : vars.entrySet()) {
            printer.println(ShellExport.formatExport(shell, entry.getKey(), entry.getValue()));
        }
        printer.println("");
        printer.println(Ansi.gray("# Run: " + ShellExport.loadHint(shell, "floci oci env" + global.envLoadFlags(shell))));
        return 0;
    }

    // Only a running emulator can say what it serves; before 'start' every known client is exported silently.
    private void warnUnrouted(Printer printer, String endpoint) {
        List<String> unrouted;
        try {
            unrouted = unrouted(runningServices.at(endpoint));
        } catch (FlociException | RuntimeException e) {
            return;
        }
        if (unrouted.isEmpty()) return;
        printer.warn("TF_VAR_CLIENT_HOST_OVERRIDES does not route "
                + unrouted.stream().map(OciEnvCommand::printable).collect(Collectors.joining(", "))
                + ", which Floci OCI at " + endpoint + " runs, so Terraform sends those calls to real OCI.\n"
                + "Run 'floci update' for a CLI that routes them, or add their clients to the variable yourself.");
    }

    /**
     * {@code name} as the emulator sent it, with control and line-break characters escaped
     * (as hex code points), so a health answer cannot add lines or terminal sequences to the warning.
     */
    public static String printable(String name) {
        StringBuilder out = new StringBuilder();
        name.codePoints().forEach(c -> {
            if (Character.isISOControl(c) || Character.getType(c) == Character.LINE_SEPARATOR
                    || Character.getType(c) == Character.PARAGRAPH_SEPARATOR) {
                out.append(String.format("\\u%04x", c));
            } else {
                out.appendCodePoint(c);
            }
        });
        return out.toString();
    }
}
