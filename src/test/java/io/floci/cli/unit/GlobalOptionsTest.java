package io.floci.cli.unit;

import io.floci.cli.FlociCli;
import io.floci.cli.GlobalOptions;
import io.floci.cli.ProductProfile;
import io.floci.cli.config.ProfileStore;
import io.floci.cli.docker.DockerClient;
import io.floci.cli.docker.DockerException;
import org.junit.jupiter.api.Test;
import picocli.CommandLine.ParseResult;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.*;

class GlobalOptionsTest {

    private static UnaryOperator<String> env(Map<String, String> vars) {
        return vars::get;
    }

    @Test
    void productDefaultsWhenEnvUnset() {
        GlobalOptions gcp = new GlobalOptions(ProductProfile.GCP, env(Map.of()));
        assertEquals("http://localhost:4588", gcp.endpoint);
        assertEquals("floci-gcp", gcp.container);

        GlobalOptions oci = new GlobalOptions(ProductProfile.OCI, env(Map.of()));
        assertEquals("http://localhost:4599", oci.endpoint);
        assertEquals("floci-oci", oci.container);
    }

    @Test
    void envVarOverridesDefault() {
        GlobalOptions az = new GlobalOptions(ProductProfile.AZ,
                env(Map.of("FLOCI_AZ_ENDPOINT", "http://remote:9999", "FLOCI_AZ_CONTAINER", "custom")));
        assertEquals("http://remote:9999", az.endpoint);
        assertEquals("custom", az.container);
    }

    @Test
    void wrongProductEnvVarIsIgnored() {
        GlobalOptions gcp = new GlobalOptions(ProductProfile.GCP,
                env(Map.of("FLOCI_ENDPOINT", "http://aws-only:1")));
        assertEquals("http://localhost:4588", gcp.endpoint);
    }

    @Test
    void emptyEnvVarCountsAsSet() {
        // Matches picocli ${VAR:-fallback} semantics: only null falls back.
        GlobalOptions aws = new GlobalOptions(ProductProfile.AWS,
                env(Map.of("FLOCI_ENDPOINT", "")));
        assertEquals("", aws.endpoint);
    }

    @Test
    void noArgConstructorIsAws() {
        GlobalOptions options = new GlobalOptions();
        assertEquals(ProductProfile.AWS, options.product);
        // Cannot assert endpoint literal here: real env may set FLOCI_ENDPOINT.
    }

    @Test
    void endpointFromPortsUsesProductFallbackPortForPortlessEndpoint() {
        // Endpoint URL without a port → the product's default port must be matched.
        for (ProductProfile p : new ProductProfile[]{
                ProductProfile.AWS, ProductProfile.GCP, ProductProfile.AZ, ProductProfile.OCI}) {
            GlobalOptions options = new GlobalOptions(p, env(Map.of()));
            String result = options.endpointFromPorts(
                    "12345->" + p.defaultPort() + "/tcp", "http://localhost");
            assertEquals("http://localhost:12345", result, p.name());
        }
    }

    @Test
    void endpointFromPortsMatchesExplicitPort() {
        GlobalOptions gcp = new GlobalOptions(ProductProfile.GCP, env(Map.of()));
        assertEquals("http://localhost:9999",
                gcp.endpointFromPorts("9999->4588/tcp", "http://localhost:4588"));
        assertEquals("http://localhost:4588",
                gcp.endpointFromPorts("9999->1111/tcp", "http://localhost:4588"));
    }

    /** Only the container that publishes the endpoint on this machine is the server there. */
    @Test
    void aContainerPublishesOnlyItsOwnPortOnThisMachine() {
        DockerClient running = new DockerClient() {
            @Override
            public Optional<ContainerInfo> inspectContainer(String name) {
                return Optional.of(new ContainerInfo("id", name, "floci/floci-az:latest", "running", "14577->4577/tcp"));
            }
        };
        assertTrue(GlobalOptions.publishes(running, "floci-az-2", 4577, "http://127.0.0.1:14577"));
        assertTrue(GlobalOptions.publishes(running, "floci-az-2", 4577, "http://localhost:14577/"));
        assertTrue(GlobalOptions.publishes(running, "floci-az-2", 4577, "http://LOCALHOST:14577"));
        assertFalse(GlobalOptions.publishes(running, "floci-az-2", 4577, "http://localhost:4577"));
        assertFalse(GlobalOptions.publishes(running, "floci-az-2", 4577, "http://shared-host:14577"));

        DockerClient none = new DockerClient() {
            @Override
            public Optional<ContainerInfo> inspectContainer(String name) {
                return Optional.empty();
            }
        };
        assertFalse(GlobalOptions.publishes(none, "floci-az", 4577, "http://localhost:4577"));

        DockerClient down = new DockerClient() {
            @Override
            public Optional<ContainerInfo> inspectContainer(String name) throws DockerException {
                throw new DockerException("Cannot connect to the Docker daemon");
            }
        };
        assertFalse(GlobalOptions.publishes(down, "floci-az", 4577, "http://localhost:4577"));
    }

    /** A URL without a port means its scheme's default, as for the AWS CLI's endpoint. */
    @Test
    void anEndpointWithoutAPortMeansItsSchemesDefault() {
        assertTrue(GlobalOptions.publishes(publishing("80->4577/tcp"), "floci-az", 4577, "http://localhost"));
        assertTrue(GlobalOptions.publishes(publishing("443->4577/tcp"), "floci-az", 4577, "https://localhost"));
        assertFalse(GlobalOptions.publishes(publishing("443->4577/tcp"), "floci-az", 4577, "http://localhost"));
    }

    private static DockerClient publishing(String ports) {
        return new DockerClient() {
            @Override
            public Optional<ContainerInfo> inspectContainer(String name) {
                return Optional.of(new ContainerInfo("id", name, "floci/floci-az:latest", "running", ports));
            }
        };
    }

    @Test
    void instanceSelectorNamesTheProfileOrANonDefaultContainer() {
        GlobalOptions az = new GlobalOptions(ProductProfile.AZ, env(Map.of()));
        assertEquals("", az.instanceSelector());

        az.container = "floci-az-b";
        assertEquals(" --container floci-az-b", az.instanceSelector());

        az.profile = "team-b";
        assertEquals(" --profile team-b", az.instanceSelector());
    }

    /** Hints are pasted into a shell: a profile name with a space must survive as one word. */
    @Test
    void instanceSelectorQuotesNamesThatAreNotPlainWords() throws Exception {
        Path store = Files.createTempDirectory("floci-profiles");
        Files.writeString(store.resolve("team alpha.yaml"), "container: floci-az-a\n");

        GlobalOptions quoted = azOptions(store, "--profile", "team alpha");
        assertEquals(" --profile 'team alpha'", quoted.instanceSelector());

        GlobalOptions withContainer = azOptions(store, "--profile", "team alpha", "--container", "floci-az-b");
        assertEquals(" --profile 'team alpha' --container floci-az-b", withContainer.instanceSelector());
    }

    @Test
    void aTypedDefaultContainerIsKeptInHints() throws Exception {
        GlobalOptions options = azOptions(Files.createTempDirectory("selector-profiles"), "--container", "floci-az");
        assertEquals(" --container floci-az", options.instanceSelector());
        assertEquals(" --container floci-az", options.envLoadFlags("bash"));
    }

    private static GlobalOptions azOptions(Path store, String... flags) {
        String[] args = new String[flags.length + 2];
        args[0] = "az";
        args[1] = "env";
        System.arraycopy(flags, 0, args, 2, flags.length);
        ParseResult r = FlociCli.buildCommandLine(new ProfileStore(store)).parseArgs(args);
        while (r.hasSubcommand()) r = r.subcommand();
        return (GlobalOptions) r.commandSpec().mixins().get("global").userObject();
    }
}
