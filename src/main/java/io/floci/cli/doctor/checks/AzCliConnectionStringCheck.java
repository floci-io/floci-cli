package io.floci.cli.doctor.checks;

import io.floci.cli.doctor.Check;
import io.floci.cli.doctor.CheckResult;
import io.floci.cli.output.ShellExport;

import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class AzCliConnectionStringCheck implements Check {

    /**
     * The host printed for a local emulator. It must be an IP address: the .NET Storage SDK reads the
     * account from the URL path only for an IP host (or an Azurite port), and with a hostname it takes
     * the account as the container name.
     */
    public static final String LOOPBACK_HOST = "127.0.0.1";

    private final UnaryOperator<String> env;

    public AzCliConnectionStringCheck() {
        this(System::getenv);
    }

    /** Test seam: {@code env} answers the {@code AZURE_STORAGE_CONNECTION_STRING} lookup. */
    public AzCliConnectionStringCheck(UnaryOperator<String> env) {
        this.env = env;
    }

    @Override
    public String name() {
        return "az.cli.connection-string";
    }

    private static final Pattern ENDPOINT_PORT_PATTERN =
            Pattern.compile("BlobEndpoint=https?://[^/]+:(\\d+)/", Pattern.CASE_INSENSITIVE);

    @Override
    public CheckResult run(String endpoint, String container) {
        String connStr = env.apply("AZURE_STORAGE_CONNECTION_STRING");
        int effectivePort = endpointPort(endpoint);

        if (connStr != null && !connStr.isBlank()) {
            Matcher m = ENDPOINT_PORT_PATTERN.matcher(connStr);
            if (m.find()) {
                int connPort = Integer.parseInt(m.group(1));
                if (effectivePort != -1 && connPort != effectivePort) {
                    String corrected = connStr.replaceAll(":(\\d+)/", ":" + effectivePort + "/");
                    return CheckResult.warn("az.cli.connection-string",
                            "AZURE_STORAGE_CONNECTION_STRING port mismatch — floci-az is on port " + effectivePort,
                            ShellExport.formatExport("bash", "AZURE_STORAGE_CONNECTION_STRING", corrected));
                }
            }
            return CheckResult.ok("az.cli.connection-string", "AZURE_STORAGE_CONNECTION_STRING is set");
        }

        int port = effectivePort != -1 ? effectivePort : 4577;
        String suggested = buildConnectionString("devstoreaccount1", "http://" + LOOPBACK_HOST + ":" + port);
        return CheckResult.warn("az.cli.connection-string",
                "AZURE_STORAGE_CONNECTION_STRING is not set",
                ShellExport.formatExport("bash", "AZURE_STORAGE_CONNECTION_STRING", suggested));
    }

    /** The port {@code endpoint} names, 4577 when it names none, -1 when it cannot be parsed. */
    public static int endpointPort(String endpoint) {
        if (endpoint.isBlank()) return 4577;
        try {
            // URL accepts Compose hostnames with underscores; URI cannot split their authority.
            // Any scheme reads as http, because URL rejects the ones it does not know.
            int port = URL.of(URI.create("http://" + endpoint.replaceFirst("^[^/?#]*://", "")), null).getPort();
            return port == -1 ? 4577 : port;
        } catch (IllegalArgumentException | MalformedURLException e) {
            return -1;
        }
    }

    public static String buildConnectionString(String account, String baseUrl) {
        String base = baseUrl + "/" + account;
        return "DefaultEndpointsProtocol=" + baseUrl.substring(0, baseUrl.indexOf(':')) +
                ";AccountName=" + account +
                ";AccountKey=Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==" +
                ";BlobEndpoint=" + base +
                ";QueueEndpoint=" + base + "-queue" +
                ";TableEndpoint=" + base + "-table;";
    }
}
