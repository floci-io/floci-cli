package io.floci.cli.unit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.floci.cli.FlociCli;
import io.floci.cli.config.ProfileStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GcpEnvCommandTest {

    @TempDir
    Path profiles;

    private JsonNode envJson(String... args) throws Exception {
        PrintStream previous = System.out;
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(stdout));
            assertEquals(0, FlociCli.buildCommandLine(new ProfileStore(profiles)).execute(args));
        } finally {
            System.setOut(previous);
        }
        return new ObjectMapper().readTree(stdout.toString());
    }

    private String envText(String... args) {
        PrintStream previous = System.out;
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(stdout));
            assertEquals(0, FlociCli.buildCommandLine(new ProfileStore(profiles)).execute(args));
        } finally {
            System.setOut(previous);
        }
        return stdout.toString();
    }

    @ParameterizedTest
    @CsvSource({
            "http://localhost:4588, http://localhost:4588, localhost:4588",
            "http://remote.example:14588, http://remote.example:14588, remote.example:14588",
            "https://remote.example:17443, https://remote.example:17443, remote.example:17443",
            "https://remote.example, https://remote.example, remote.example:443",
            "https://[2001:db8::12]:17443, https://[2001:db8::12]:17443, [2001:db8::12]:17443",
            "http://floci_gcp:14588, http://floci_gcp:14588, floci_gcp:14588",
            "https://floci_gcp:17443, https://floci_gcp:17443, floci_gcp:17443",
            "floci_gcp:14588, http://floci_gcp:14588, floci_gcp:14588",
            "remote.example:14588, http://remote.example:14588, remote.example:14588",
            "https://remote.example:17443/gcs/?token=abc#frag, https://remote.example:17443/gcs, remote.example:17443",
            "http://192.0.2.10:4588/, http://192.0.2.10:4588, 192.0.2.10:4588",
            "http://localhost, http://localhost:4588, localhost:4588"
    })
    void exportsSelectedEndpointAcrossSchemesComposeHostnamesAndSchemelessInputs(
            String selected, String expectedGcs, String expectedHostPort) throws Exception {
        JsonNode vars = envJson("gcp", "env", "--endpoint", selected, "--json");

        assertEquals(expectedGcs, vars.path("STORAGE_EMULATOR_HOST").asText());
        assertEquals(expectedHostPort, vars.path("PUBSUB_EMULATOR_HOST").asText());
        assertEquals(expectedHostPort, vars.path("FIRESTORE_EMULATOR_HOST").asText());
        assertEquals(expectedHostPort, vars.path("DATASTORE_EMULATOR_HOST").asText());
        assertEquals(expectedHostPort, vars.path("SECRET_MANAGER_EMULATOR_HOST").asText());
    }

    @Test
    void textOutputPreservesHttpsAndComposeHostname() {
        String out = envText("gcp", "env", "--endpoint", "https://floci_gcp:17443");

        assertTrue(out.contains("export STORAGE_EMULATOR_HOST='https://floci_gcp:17443'"), out);
        assertTrue(out.contains("export PUBSUB_EMULATOR_HOST='floci_gcp:17443'"), out);
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://profile.example:17443", "http://floci_gcp:14588"})
    void remoteProfileEndpointIsPreserved(String selected) throws Exception {
        Files.writeString(profiles.resolve("remote.yaml"),
                "endpoint: " + selected + "\ncontainer: floci-gcp-envtest-none\n");
        JsonNode vars = envJson("gcp", "env", "--profile", "remote", "--json");

        assertEquals(selected, vars.path("STORAGE_EMULATOR_HOST").asText());
    }
}
