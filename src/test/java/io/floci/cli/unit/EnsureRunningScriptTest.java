package io.floci.cli.unit;

import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** The skill must not offer to replace a container whose state Docker could not read. */
@DisabledOnOs(OS.WINDOWS)
class EnsureRunningScriptTest {

    @TempDir
    Path tempDir;

    @ParameterizedTest
    @CsvSource({
            "aws, error: cannot connect to Docker, false, 1, false",
            "aws, error: cannot connect to Docker, true, 1, false",
            "gcp, error: cannot connect to Docker, false, 1, false",
            "gcp, error: cannot connect to Docker, true, 1, false",
            "az, error: cannot connect to Docker, false, 1, false",
            "az, error: cannot connect to Docker, true, 1, false",
            "oci, error: cannot connect to Docker, false, 1, false",
            "oci, error: cannot connect to Docker, true, 1, false",
            "aws, '', false, 1, false",
            "aws, '', true, 1, false",
            "aws, running, false, 0, false",
            "aws, not found, false, 0, true",
            "aws, exited, false, 3, false",
            "aws, exited, true, 0, true"
    })
    void handlesContainerStateWithoutReplacingAnUnknownContainer(
            String tree, String state, boolean replace, int expectedExit, boolean expectedStart) throws Exception {
        Path bin = Files.createDirectory(tempDir.resolve("bin"));
        Path floci = bin.resolve("floci");
        Files.writeString(floci, """
                #!/usr/bin/env bash
                case "$2" in
                  status)
                    printf '{"state":"%s"}\n' "$TEST_STATE"
                    [[ "$TEST_STATE" == running ]] && exit 0
                    exit 1
                    ;;
                  start) touch "$TEST_STARTED" ;;
                  wait) exit 0 ;;
                  env) echo "export AWS_ENDPOINT_URL='http://localhost:4566'" ;;
                  *) exit 99 ;;
                esac
                """);
        assertTrue(floci.toFile().setExecutable(true));
        Path started = tempDir.resolve("started");
        Path stdout = tempDir.resolve("stdout");
        Path stderr = tempDir.resolve("stderr");
        ProcessBuilder builder = new ProcessBuilder("bash",
                Path.of("skills/floci/scripts/ensure-running.sh").toAbsolutePath().toString(), tree);
        Map<String, String> env = builder.environment();
        env.keySet().removeIf(name -> name.startsWith("FLOCI_"));
        env.put("PATH", bin + File.pathSeparator + env.get("PATH"));
        env.put("TEST_STATE", state);
        env.put("TEST_STARTED", started.toString());
        if (replace) env.put("FLOCI_REPLACE_STOPPED", "1");
        Process process = builder.redirectOutput(stdout.toFile()).redirectError(stderr.toFile()).start();
        try {
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "ensure-running.sh did not finish");
            String err = Files.readString(stderr);
            assertEquals(expectedExit, process.exitValue(), err);
            assertEquals(expectedStart, Files.exists(started), "whether a container was started");
            assertEquals(expectedExit == 0 ? "export AWS_ENDPOINT_URL='http://localhost:4566'\n" : "",
                    Files.readString(stdout));
            if (state.isEmpty() || state.startsWith("error:")) {
                assertTrue(err.contains("floci " + tree + " doctor"), err);
                assertFalse(err.contains("FLOCI_REPLACE_STOPPED"), err);
            }
        } finally {
            process.destroyForcibly();
        }
    }
}
