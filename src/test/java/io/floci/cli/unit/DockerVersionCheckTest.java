package io.floci.cli.unit;

import io.floci.cli.docker.CachingDockerClient;
import io.floci.cli.docker.DockerClient;
import io.floci.cli.doctor.CheckResult;
import io.floci.cli.doctor.checks.DockerVersionCheck;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class DockerVersionCheckTest {

    @TempDir
    Path tempDir;

    @ParameterizedTest
    @CsvSource({
            "24.0.7, true",
            "20.10.0, true",
            "20.10, true",
            "20.9.0, false",
            "19.03.0, false",
            "26.1.3, true"
    })
    void testVersionParsing(String version, boolean expected) {
        assertEquals(expected, DockerVersionCheck.meetsMinimum(version));
    }

    @Test
    void testUnparseable() {
        assertTrue(DockerVersionCheck.meetsMinimum("dev"), "unparseable version should pass");
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void podmanIsNotHeldToDockersMinimum() throws Exception {
        assertEquals(CheckResult.ok("docker.version", "Podman 6.1.4"),
                check("echo 6.1.4", "echo 'Podman Engine|Conmon|OCI Runtime (crun)|Engine|'"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"20.10.0", "27.3.1", "dev"})
    @DisabledOnOs(OS.WINDOWS)
    void dockerFromTheMinimumUpIsOk(String version) throws Exception {
        assertEquals(CheckResult.ok("docker.version", "Docker " + version + " (>= 20.10)"),
                check("echo " + version, "echo 'Podman Engine|'"), "the component list must not decide this");
    }

    /** The podman-docker shim runs podman itself, which has no component list and fails that query. */
    @ParameterizedTest
    @CsvSource({
            "19.03.15, echo 'Engine|containerd|runc|docker-init|'",
            "5.4.0, exit 125"
    })
    @DisabledOnOs(OS.WINDOWS)
    void anyOtherEngineBelowTheMinimumIsWarnedAbout(String version, String components) throws Exception {
        assertEquals(CheckResult.warn("docker.version",
                        "Docker " + version + " is below the recommended minimum (20.10)",
                        "Upgrade Docker: https://docs.docker.com/engine/install/"),
                check("echo " + version, components));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void anUnreachableDaemonHasNoVersion() throws Exception {
        assertEquals(CheckResult.warn("docker.version", "Could not determine Docker version", null),
                check("exit 1", "exit 1"));
    }

    /** The check as doctor runs it, against a docker that answers the version and the component query. */
    private CheckResult check(String version, String components) throws Exception {
        Path docker = tempDir.resolve("docker");
        Files.writeString(docker, "#!/bin/sh\ncase \"$*\" in\n*Components*) " + components + " ;;\n*) " + version + " ;;\nesac\n");
        assertTrue(docker.toFile().setExecutable(true));
        return new DockerVersionCheck(new CachingDockerClient(new DockerClient(docker.toString()))).run(null, "floci");
    }
}
