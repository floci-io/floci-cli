package io.floci.cli.unit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.floci.cli.FlociCli;
import io.floci.cli.commands.az.AzEnvCommand;
import io.floci.cli.commands.az.AzSetupCommand;
import io.floci.cli.config.ProfileStore;
import io.floci.cli.doctor.CheckResult;
import io.floci.cli.doctor.CheckStatus;
import io.floci.cli.doctor.checks.AzCliConnectionStringCheck;
import io.floci.cli.http.FlociException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AzEnvCommandTest {

    // Containers nobody runs, so the configured endpoint is used and Docker finds nothing.
    private static final String A = "floci-az-envtest-a";
    private static final String B = "floci-az-envtest-b";

    @TempDir
    Path tempDir;

    private AzSetupCommand.CertSource certs = endpoint -> {
        throw new FlociException("Connection refused");
    };

    private String endpoint = "http://localhost:4577";

    private String stderr;

    private String run(String container, String... args) {
        PrintStream out = System.out;
        PrintStream err = System.err;
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outBuf));
        System.setErr(new PrintStream(errBuf));
        try {
            String[] all = new String[args.length + 4];
            all[0] = "--container";
            all[1] = container;
            all[2] = "--endpoint";
            all[3] = endpoint;
            System.arraycopy(args, 0, all, 4, args.length);
            assertEquals(0, new CommandLine(new AzEnvCommand(tempDir, certs)).execute(all));
        } finally {
            System.setOut(out);
            System.setErr(err);
        }
        stderr = errBuf.toString();
        return outBuf.toString();
    }

    private Path dir(String container) {
        return tempDir.resolve("az").resolve(container);
    }

    private void setUpDone(String container) throws Exception {
        Files.createDirectories(dir(container).resolve("azure-config"));
        Files.writeString(dir(container).resolve("ca-bundle.pem"), "bundle");
        Files.writeString(dir(container).resolve("floci-az-ca.pem"), "saved-ca\n");
    }

    @Test
    void beforeSetupOnlyTheStorageVariables() {
        String out = run(A);

        assertTrue(out.contains("AZURE_STORAGE_CONNECTION_STRING"), out);
        assertFalse(out.contains("AZURE_CONFIG_DIR"), out);
        assertFalse(out.contains("REQUESTS_CA_BUNDLE"), out);
    }

    @Test
    void afterSetupPointsAzAtThatInstancesConfig() throws Exception {
        setUpDone(A);

        String out = run(A);

        assertTrue(out.contains("export AZURE_CONFIG_DIR='" + dir(A).resolve("azure-config").toAbsolutePath() + "'"), out);
        assertTrue(out.contains("export REQUESTS_CA_BUNDLE='" + dir(A).resolve("ca-bundle.pem").toAbsolutePath() + "'"), out);
    }

    @Test
    void anotherInstanceDoesNotSeeIt() throws Exception {
        setUpDone(A);

        assertFalse(run(B).contains("AZURE_CONFIG_DIR"));
    }

    @Test
    void afterAGlobalSetupOnlyTheBundle() throws Exception {
        Files.createDirectories(dir(A));
        Files.writeString(dir(A).resolve("ca-bundle.pem"), "bundle");

        String out = run(A);

        // No isolated config to point at, and a stale one from another instance is cleared.
        assertFalse(out.contains("export AZURE_CONFIG_DIR"), out);
        assertTrue(out.contains("unset AZURE_CONFIG_DIR"), out);
        assertTrue(out.contains("REQUESTS_CA_BUNDLE"), out);
        assertTrue(run(A, "--shell", "fish").contains("set -e AZURE_CONFIG_DIR"));
        assertTrue(run(A, "--shell", "powershell").contains("Remove-Item Env:AZURE_CONFIG_DIR"));
    }

    @Test
    void beforeAnySetupAnInheritedConfigDirIsLeftAlone() {
        // Nothing was set up for this instance, so a user's own AZURE_CONFIG_DIR is not ours to clear.
        assertFalse(run(A).contains("AZURE_CONFIG_DIR"));
    }

    @Test
    void sdkVarsModeAndOtherShellsGetThemToo() throws Exception {
        setUpDone(A);

        assertTrue(run(A, "--format", "sdk-vars").contains("export AZURE_CONFIG_DIR="));
        assertTrue(run(A, "--shell", "fish").contains("set -x REQUESTS_CA_BUNDLE '"));
        assertTrue(run(A, "--shell", "powershell").contains("$env:AZURE_CONFIG_DIR = '"));
    }

    @Test
    void jsonCarriesThem() throws Exception {
        setUpDone(A);

        String out = run(A, "-o", "json");

        assertTrue(out.contains("\"AZURE_CONFIG_DIR\""), out);
        assertTrue(out.contains("\"REQUESTS_CA_BUNDLE\""), out);
    }

    @Test
    void warnsOnStderrWhenTheServersCertificateChanged() throws Exception {
        setUpDone(A);
        certs = endpoint -> "a-new-ca\n";

        String out = run(A);

        assertTrue(stderr.contains("certificate changed"), stderr);
        assertTrue(stderr.contains("floci az setup --container " + A), stderr);
        assertFalse(out.contains("certificate changed"), "the warning must not reach eval: " + out);
    }

    @Test
    void noWarningWhenTheCertificateMatches() throws Exception {
        setUpDone(A);
        certs = endpoint -> "saved-ca";

        run(A);

        assertFalse(stderr.contains("certificate changed"), stderr);
    }

    @Test
    void noWarningWhenTheServerIsDown() throws Exception {
        setUpDone(A);

        run(A);

        assertFalse(stderr.contains("Warning"), stderr);
    }

    // The well-known Azurite/devstoreaccount1 key. An emulator that checks keys refuses any other.
    private static final String WELL_KNOWN_KEY =
            "Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==";

    @Test
    void connectionStringCarriesTheWellKnownDevKey() {
        String out = run(A);

        assertTrue(out.contains("AccountKey=" + WELL_KNOWN_KEY + ";"), out);
    }

    @Test
    void sdkVarsExportTheWellKnownDevKey() {
        String text = run(A, "--format", "sdk-vars");
        String json = run(A, "--format", "sdk-vars", "-o", "json");

        assertTrue(text.lines().anyMatch(l -> l.contains("AZURE_STORAGE_KEY") && l.contains(WELL_KNOWN_KEY)), text);
        assertTrue(json.contains("\"AZURE_STORAGE_KEY\"") && json.contains(WELL_KNOWN_KEY), json);
    }

    private static String connectionString(String base) {
        return "DefaultEndpointsProtocol=" + base.substring(0, base.indexOf(':'))
                + ";AccountName=devstoreaccount1;AccountKey=" + WELL_KNOWN_KEY
                + ";BlobEndpoint=" + base + "/devstoreaccount1"
                + ";QueueEndpoint=" + base + "/devstoreaccount1-queue"
                + ";TableEndpoint=" + base + "/devstoreaccount1-table;";
    }

    private static String connectionStringIn(String json) throws Exception {
        return new ObjectMapper().readTree(json).path("AZURE_STORAGE_CONNECTION_STRING").asText();
    }

    private void assertExports(String base) throws Exception {
        assertEquals(connectionString(base), connectionStringIn(run(A, "--json")));
        JsonNode vars = new ObjectMapper().readTree(run(A, "--json", "--format", "sdk-vars"));
        assertEquals(base + "/devstoreaccount1", vars.path("AZURE_STORAGE_BLOB_ENDPOINT").asText());
        assertEquals(base + "/devstoreaccount1-keyvault", vars.path("AZURE_KEY_VAULT_ENDPOINT").asText());
    }

    @ParameterizedTest
    @CsvSource({
            "http://remote.example:14577, http://remote.example:14577",
            "https://remote.example:17443, https://remote.example:17443",
            "https://remote.example, https://remote.example",
            "http://192.0.2.10:4577/, http://192.0.2.10:4577",
            "https://[2001:db8::12]:17443, https://[2001:db8::12]:17443",
            "http://floci_az:14577, http://floci_az:14577",
            "remote.example:14577, http://remote.example:14577",
            "https://remote.example/?token=abc#frag, https://remote.example",
            "https://remote.example:17443/az/?next=a/, https://remote.example:17443/az",
            "http://floci_az:14577#frag, http://floci_az:14577",
            "https://remote.example/az//, https://remote.example/az",
            "remote.example/?next=http://x, http://remote.example",
            "remote.example?next=http://x, http://remote.example",
            "remote.example#http://x, http://remote.example",
            "remote.example:14577/az/http://x, http://remote.example:14577/az/http://x"
    })
    void aRemoteEndpointIsExportedAsSelected(String selected, String expected) throws Exception {
        endpoint = selected;

        assertExports(expected);
    }

    @Test
    void textOutputNamesTheRemoteHostToo() {
        endpoint = "https://remote.example:17443";

        String out = run(A);
        assertTrue(out.contains("export AZURE_STORAGE_CONNECTION_STRING='" + connectionString(endpoint) + "'"), out);
        String sdkVars = run(A, "--format", "sdk-vars");
        assertTrue(sdkVars.contains("export AZURE_STORAGE_BLOB_ENDPOINT='" + endpoint + "/devstoreaccount1'"), sdkVars);
    }

    // The .NET Storage SDK takes the account as the container name when the host is not an IP address.
    @ParameterizedTest
    @CsvSource({
            "http://localhost:14577, http://127.0.0.1:14577",
            "http://127.0.0.1:14577/, http://127.0.0.1:14577",
            "http://localhost.floci.io:14577, http://127.0.0.1:14577",
            "https://localhost:14577, http://127.0.0.1:14577",
            "localhost:14577, http://127.0.0.1:14577",
            "http://localhost, http://127.0.0.1:4577",
            "localhost:14577?next=http://x, http://127.0.0.1:14577",
            "'', http://127.0.0.1:4577"
    })
    void aLoopbackOrEmptyEndpointIsExportedAsAnIpAddress(String selected, String expected) throws Exception {
        endpoint = selected;

        assertExports(expected);
    }

    @ParameterizedTest
    @CsvSource({
            "http://remote.example:14577, http://custom.example:14577",
            "https://remote.example, http://custom.example:4577",
            "http://localhost:14577, http://custom.example:14577",
            "localhost:14577, http://custom.example:14577",
            "http://floci_az:14577, http://custom.example:14577",
            "https://floci_az:14577/, http://custom.example:14577",
            "remote.example:14577, http://custom.example:14577",
            "tcp://remote.example:14577, http://custom.example:14577",
            "http://not a host:14577, http://custom.example:4577",
            "remote.example:14577?u=http://x:1, http://custom.example:14577",
            "remote.example:14577#http://x:1, http://custom.example:14577",
            "remote.example:14577/az/http://x:1, http://custom.example:14577"
    })
    void aHostOverrideReplacesTheHostname(String selected, String expected) throws Exception {
        endpoint = selected;

        assertEquals(connectionString(expected), connectionStringIn(run(A, "--json", "--host", "custom.example")));
    }

    @Test
    void aRemoteProfileIsExportedAsSelected() throws Exception {
        Files.writeString(tempDir.resolve("remote.yaml"), "endpoint: https://profile.example:17443\ncontainer: " + A + "\n");
        PrintStream previous = System.out;
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        System.setOut(new PrintStream(stdout));
        try {
            assertEquals(0, FlociCli.buildCommandLine(new ProfileStore(tempDir))
                    .execute("az", "env", "--profile", "remote", "--json"));
        } finally {
            System.setOut(previous);
        }

        assertEquals(connectionString("https://profile.example:17443"),
                connectionStringIn(stdout.toString()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://floci_az:14577", "https://floci_az:14577", "remote.example:14577",
            "http://remote.example:14577", "localhost:14577", "https://remote.example", "https://[2001:db8::12]:14577",
            "http://not a host:14577"})
    void doctorAcceptsWhatEnvPrints(String selected) throws Exception {
        endpoint = selected;

        for (String exported : new String[] {connectionStringIn(run(A, "--json")),
                connectionStringIn(run(A, "--json", "--host", "floci_az"))}) {
            CheckResult result = doctor(selected, exported);
            assertEquals(CheckStatus.ok, result.status(), result.message());
        }
    }

    private static CheckResult doctor(String selected, String exported) {
        return new AzCliConnectionStringCheck(Map.of("AZURE_STORAGE_CONNECTION_STRING", exported)::get).run(selected, A);
    }

    @ParameterizedTest
    @CsvSource({
            "http://remote.example:14577, http://remote.example, 14577",
            "http://floci_az:4577, http://floci_az, 4577",
            "https://floci_az:14577, https://floci_az, 14577",
            "remote.example:14577, http://remote.example, 14577",
            "localhost:4577, http://127.0.0.1, 4577",
            "'http://[2001:db8::12]:14577', 'http://[2001:db8::12]', 14577",
            "http://localhost, http://127.0.0.1, 4577",
            "'', http://127.0.0.1, 4577"
    })
    void doctorReportsAnotherPort(String selected, String exportedHost, String port) {
        CheckResult result = doctor(selected, connectionString(exportedHost + ":5000"));

        assertEquals(CheckStatus.warn, result.status());
        assertTrue(result.message().endsWith("port " + port), result.message());
        assertTrue(result.fix().contains(connectionString(exportedHost + ":" + port)), result.fix());
    }

    @Test
    void doctorSuggestsTheWellKnownDevKey() {
        String fix = new AzCliConnectionStringCheck(name -> null).run("http://localhost:14577", A).fix();

        assertTrue(fix.contains(connectionString("http://127.0.0.1:14577")), fix);
    }
}
