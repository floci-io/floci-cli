package io.floci.cli.unit;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.floci.cli.FlociCli;
import io.floci.cli.config.ProfileStore;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class EnvCommandTest {
    @TempDir Path profiles;

    private String endpoint(String... args) throws Exception {
        PrintStream previous = System.out;
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(stdout));
            assertEquals(0, FlociCli.buildCommandLine(new ProfileStore(profiles)).execute(args));
        } finally {
            System.setOut(previous);
        }
        return new ObjectMapper().readTree(stdout.toString()).path("AWS_ENDPOINT_URL").asText();
    }

    @ParameterizedTest
    @CsvSource({
            "http://remote.example:14566, http://remote.example:14566",
            "https://remote.example:17443, https://remote.example:17443",
            "https://remote.example, https://remote.example",
            "http://remote.example, http://remote.example",
            "https://[2001:db8::12]:17443, https://[2001:db8::12]:17443",
            "http://floci_aws:4566, http://floci_aws:4566",
            "https://floci_aws:17443, https://floci_aws:17443",
            "http://floci_aws, http://floci_aws",
            "floci_aws:14566, http://floci_aws:14566",
            "localhost:4566, http://localhost.floci.io:4566",
            "http://localhost:14566, http://localhost.floci.io:14566",
            "https://127.0.0.1, https://localhost.floci.io",
            "http://[::1]:14566, http://localhost.floci.io:14566"
    })
    void exportsTheSelectedEndpointWithTheLocalS3Hostname(String selected, String expected) throws Exception {
        assertEquals(expected, endpoint("aws", "env", "--endpoint", selected, "--json"));
    }

    @ParameterizedTest
    @CsvSource({
            "https://remote.example:17443/api%2Fv1?q=a%2Fb, custom.example, https://custom.example:17443/api%2Fv1?q=a%2Fb",
            "http://floci_aws:4566, floci_aws, http://floci_aws:4566",
            "https://floci_aws:17443/api%2Fv1?q=a%2Fb, custom.example, https://custom.example:17443/api%2Fv1?q=a%2Fb",
            "localhost:14566, floci_aws, http://floci_aws:14566",
            "https://remote.example, [2001:db8::13], https://[2001:db8::13]"
    })
    void aHostOverrideChangesOnlyTheHostname(String selected, String host, String expected) throws Exception {
        assertEquals(expected, endpoint("aws", "env", "--endpoint", selected, "--host", host, "--json"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://profile.example:17443", "http://floci_aws:4566"})
    void aRemoteProfileIsRespectedAndTheEndpointFlagStillWins(String selected) throws Exception {
        Files.writeString(profiles.resolve("remote.yaml"), "endpoint: " + selected + "\nport: 14566\n");
        assertEquals(selected, endpoint("aws", "env", "--profile", "remote", "--json"));
        assertEquals("https://flag.example", endpoint("aws", "env", "--profile", "remote",
                "--endpoint", "https://flag.example", "--json"));
    }
}
