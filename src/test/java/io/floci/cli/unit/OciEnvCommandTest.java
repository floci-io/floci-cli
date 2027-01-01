package io.floci.cli.unit;

import io.floci.cli.commands.oci.OciEnvCommand;
import io.floci.cli.http.FlociException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class OciEnvCommandTest {

    private static final String ENDPOINT = "http://localhost:4599";

    /**
     * The clients floci-oci's own Terraform suite routes, in its order: floci-oci
     * compatibility-tests/compat-terraform/test/test_helper/common-setup.bash (main 16e2db68).
     * A service floci-oci adds lands here and in OciEnvCommand.TERRAFORM_CLIENTS together.
     */
    private static final List<String> SUITE_CLIENTS = List.of(
                "oci_identity.IdentityClient",
                "oci_object_storage.ObjectStorageClient",
                "oci_queue.QueueAdminClient",
                "oci_kms.KmsVaultClient",
                "oci_vault.VaultsClient",
                "oci_secrets.SecretsClient",
                "oci_streaming.StreamAdminClient",
                "oci_functions.FunctionsManagementClient",
                "oci_containerengine.ContainerEngineClient",
                "oci_tenantmanagercontrolplane.OrganizationClient",
                "oci_tenantmanagercontrolplane.LinkClient",
                "oci_tenantmanagercontrolplane.WorkRequestClient",
                "oci_psql.PostgresqlClient",
                "oci_artifacts.ArtifactsClient",
                "oci_core.VirtualNetworkClient",
                "oci_events.EventsClient",
                "oci_ons.NotificationControlPlaneClient",
                "oci_ons.NotificationDataPlaneClient",
                "oci_monitoring.MonitoringClient",
                "oci_logging.LoggingManagementClient",
                "oci_nosql.NosqlClient",
                "oci_dns.DnsClient",
                "oci_mysql.DbSystemClient",
                "oci_mysql.DbBackupsClient",
                "oci_mysql.MysqlaasClient",
                "oci_mysql.WorkRequestsClient",
                "oci_container_instances.ContainerInstanceClient",
                "oci_database.DatabaseClient",
                "oci_redis.RedisClusterClient",
                "oci_apigateway.GatewayClient",
                "oci_apigateway.DeploymentClient",
                "oci_apigateway.WorkRequestsClient",
                "oci_load_balancer.LoadBalancerClient",
                "oci_core.ComputeClient",
                "oci_core.BlockstorageClient",
                "oci_recovery.DatabaseRecoveryClient",
                "oci_integration.IntegrationInstanceClient");

    private record Run(int exit, String out, String err) {}

    private static Run run(OciEnvCommand.RunningServices running, String... args) {
        String[] all = new String[args.length + 2];
        all[0] = "--endpoint";
        all[1] = ENDPOINT;
        System.arraycopy(args, 0, all, 2, args.length);
        return runAs(running, all);
    }

    private static Run runAs(OciEnvCommand.RunningServices running, String... args) {
        PrintStream out = System.out;
        PrintStream err = System.err;
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outBuf));
        System.setErr(new PrintStream(errBuf));
        try {
            int exit = new CommandLine(new OciEnvCommand(new InstanceHintsTest.FakeDocker(), running)).execute(args);
            return new Run(exit, outBuf.toString(), errBuf.toString());
        } finally {
            System.setOut(out);
            System.setErr(err);
        }
    }

    private static String expectedOverrides() {
        return SUITE_CLIENTS.stream().map(client -> client + "=" + ENDPOINT).collect(Collectors.joining(";"));
    }

    @Test
    void routesEveryClientTheEmulatorsTerraformSuiteRoutes() {
        assertEquals(SUITE_CLIENTS, OciEnvCommand.TERRAFORM_CLIENTS.values().stream().flatMap(List::stream).toList());
        assertEquals(expectedOverrides(), OciEnvCommand.terraformOverrides(ENDPOINT));
    }

    @Test
    void beforeStartEveryClientIsExportedWithoutAWarning() {
        Run r = run(endpoint -> { throw new FlociException("Connection refused at " + endpoint); });

        assertEquals(0, r.exit());
        assertTrue(r.out().contains("export TF_VAR_CLIENT_HOST_OVERRIDES='" + expectedOverrides() + "'"), r.out());
        assertEquals("", r.err());
    }

    /** A disabled service stays routed: the emulator then refuses it, instead of a real tenancy answering. */
    @Test
    void aSubsetOfRunningServicesStillExportsEveryClient() {
        Run r = run(endpoint -> new String[] {"identity", "queue"});

        assertEquals(0, r.exit());
        assertTrue(r.out().contains("export TF_VAR_CLIENT_HOST_OVERRIDES='" + expectedOverrides() + "'"), r.out());
        assertEquals("", r.err());
    }

    @Test
    void aRunningServiceTheCliDoesNotKnowIsNamedOnStderr() {
        String[] running = {"identity", "newservice", "queue", "other"};
        Run r = run(endpoint -> running);

        assertEquals(0, r.exit());
        assertTrue(r.out().contains("export TF_VAR_CLIENT_HOST_OVERRIDES='" + expectedOverrides() + "'"), r.out());
        assertTrue(r.err().contains("TF_VAR_CLIENT_HOST_OVERRIDES does not route newservice, other, which Floci OCI at "
                + ENDPOINT + " runs, so Terraform sends those calls to real OCI."), r.err());
        assertTrue(r.err().contains("Run 'floci update'"), r.err());
        assertEquals(List.of("newservice", "other"), OciEnvCommand.unrouted(running));
    }

    @Test
    void everyServiceFlociOciRegistersIsKnown() {
        String[] registered = {"apigateway", "artifacts", "compute", "containerinstances", "database", "dns",
                "events", "functions", "governancerules", "identity", "integration", "kms", "loadbalancer", "logging",
                "monitoring", "mysql", "networking", "nosql", "notifications", "objectstorage", "oke",
                "organizations", "psql", "queue", "recovery", "redis", "streaming", "vault"};
        assertEquals(List.of(), OciEnvCommand.unrouted(registered));
        assertEquals(registered.length, OciEnvCommand.TERRAFORM_CLIENTS.size(), Arrays.toString(registered));
    }

    @Test
    void jsonOutputCarriesTheSameValue() {
        Run r = run(endpoint -> new String[0], "-o", "json");

        assertEquals(0, r.exit());
        assertTrue(r.out().contains("\"TF_VAR_CLIENT_HOST_OVERRIDES\" : \"" + expectedOverrides() + "\""), r.out());
    }

    /** A health answer cannot add lines or terminal sequences to the warning. */
    @Test
    void anUnknownNameIsShownWithItsControlCharactersEscaped() {
        Run r = run(endpoint -> new String[] {"evil\nfake line\u001b[31m"}, "--no-color");

        assertEquals(0, r.exit());
        assertTrue(r.err().contains("does not route evil\\u000afake line\\u001b[31m, which"), r.err());
        assertFalse(r.err().contains("\u001b"), r.err());
        assertEquals(2, r.err().strip().split("\n").length, r.err());
    }

    @ParameterizedTest
    @CsvSource({
            "queue, queue",
            "new-service.v2, new-service.v2",
    })
    void printableKeepsPlainNames(String name, String shown) {
        assertEquals(shown, OciEnvCommand.printable(name));
    }

    @Test
    void printableEscapesControlsAndLineSeparators() {
        assertEquals("a\\u0009b\\u2028c\\u0085d", OciEnvCommand.printable("a\tb\u2028c\u0085d"));
    }

    /** A container already reported as not running is not asked what it runs (FakeDocker finds no container). */
    @Test
    void aContainerThatIsNotRunningIsNotAsked() {
        boolean[] asked = {false};
        Run r = runAs(endpoint -> {
            asked[0] = true;
            return new String[] {"newservice"};
        });

        assertEquals(0, r.exit(), r.err());
        assertFalse(asked[0], r.err());
        assertTrue(r.out().contains("TF_VAR_CLIENT_HOST_OVERRIDES"), r.out());
        assertTrue(r.err().contains("Container 'floci-oci' is not running."), r.err());
        assertFalse(r.err().contains("does not route"), r.err());
    }

    /** An endpoint given on the command line may be an emulator outside Docker, so it is still asked. */
    @Test
    void anExplicitEndpointIsStillAsked() {
        boolean[] asked = {false};
        run(endpoint -> {
            asked[0] = true;
            return new String[0];
        }, "--container", "floci-oci-envtest-missing");

        assertTrue(asked[0]);
    }
}
