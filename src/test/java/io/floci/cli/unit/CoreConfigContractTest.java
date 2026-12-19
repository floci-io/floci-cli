package io.floci.cli.unit;

import com.fasterxml.jackson.databind.JsonNode;
import io.floci.cli.FlociCli;
import io.floci.cli.ProductProfile;
import io.floci.cli.commands.StartCommand;
import io.floci.cli.commands.config.YamlTree;
import io.floci.cli.config.ProfileStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine.ParseResult;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** The small shared configuration surface this CLI uses, pinned to upstream source revisions. */
class CoreConfigContractTest {
    private static final Path CONTRACT = Path.of("src/test/resources/contracts/core-config.tsv");
    private static final List<ProductProfile> PRODUCTS = List.of(
            ProductProfile.AWS, ProductProfile.AZ, ProductProfile.GCP, ProductProfile.OCI);

    @TempDir
    Path profiles;

    @Test
    void emittedSharedStartSettingsExistInThePinnedContract() throws Exception {
        List<String> rows = Files.readAllLines(CONTRACT);
        for (ProductProfile product : PRODUCTS) {
            Set<String> accepted = rows.stream().filter(row -> row.startsWith(product.name() + "\t"))
                    .map(row -> row.split("\t")[2]).collect(Collectors.toSet());
            List<String> args = new ArrayList<>(List.of(product.name(), "start", "--persist", "./data",
                    "--port", "14566", "--namespace", "contract"));
            ParseResult parsed = FlociCli.buildCommandLine(new ProfileStore(profiles)).parseArgs(args.toArray(String[]::new));
            while (parsed.hasSubcommand()) parsed = parsed.subcommand();
            List<String> docker = ((StartCommand) parsed.commandSpec().userObject()).dockerRunArgs(List.of());
            for (int i = 0; i < docker.size() - 1; i++) {
                if ("-e".equals(docker.get(i))) {
                    String key = docker.get(i + 1).split("=", 2)[0];
                    assertTrue(accepted.contains(key), "Unrecognized shared setting: " + key);
                }
            }
            assertTrue(docker.contains(product.envVar("STORAGE_MODE") + "=persistent"));
            assertTrue(docker.contains(product.envVar("DOCKER_RESOURCE_NAMESPACE") + "=contract"));
        }
    }

    @Test
    void sharedEnvironmentNamesMatchThePinnedEmulatorMappings() throws Exception {
        List<String> rows = Files.readAllLines(CONTRACT).stream().filter(line -> !line.startsWith("#")).toList();
        assertEquals(28, rows.size(), "seven shared keys for each product");
        for (ProductProfile product : PRODUCTS) {
            List<String> productRows = rows.stream().filter(row -> row.startsWith(product.name() + "\t")).toList();
            assertEquals(7, productRows.size(), product.name());
            for (String row : productRows) {
                String[] fields = row.split("\t");
                String property = fields[1].substring(fields[1].indexOf('.') + 1);
                String suffix = property.toUpperCase(Locale.ROOT).replace('.', '_').replace('-', '_');
                assertEquals(fields[2], product.envVar(suffix), row);
            }
        }
    }

    @Test
    void composeNetworksUseTheCanonicalKeyWithAnEqualCompatibilityAlias() throws Exception {
        for (Map.Entry<String, ProductProfile> template : Map.of(
                "aws", ProductProfile.AWS, "gcp", ProductProfile.GCP, "oci", ProductProfile.OCI).entrySet()) {
            JsonNode compose = YamlTree.read(Files.readString(Path.of(
                    "skills/floci/assets/compose/" + template.getKey() + ".yml")));
            JsonNode env = compose.path("services").path(template.getValue().defaultContainer()).path("environment");
            String canonical = env.path(template.getValue().envVar("DOCKER_NETWORK")).asText();
            assertFalse(canonical.isBlank(), template.getKey());
            assertEquals(compose.path("networks").path("default").path("name").asText(), canonical,
                    "Child containers must join the same declared Compose network: " + template.getKey());
            assertEquals(canonical, env.path(template.getValue().envVar("SERVICES_DOCKER_NETWORK")).asText());
        }
    }
}
