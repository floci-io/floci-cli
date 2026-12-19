package io.floci.cli.unit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@DisabledOnOs(OS.WINDOWS)
class PublishReleaseTest {
    @TempDir
    Path tempDir;

    private static final List<String> ASSETS = List.of(
            "floci-linux-amd64/floci-linux-amd64", "floci-linux-arm64/floci-linux-arm64",
            "floci-darwin-amd64/floci-darwin-amd64", "floci-darwin-arm64/floci-darwin-arm64",
            "floci-windows-amd64/floci-windows-amd64.exe", "floci-jar/floci.jar");

    private record Run(int exit, String trace, String error) {}

    private Run publish(String scenario) throws Exception {
        Path dist = Files.createDirectory(tempDir.resolve("dist"));
        StringBuilder sums = new StringBuilder();
        for (String asset : ASSETS) {
            Path file = dist.resolve(asset);
            Files.createDirectories(file.getParent());
            Files.writeString(file, "binary " + asset);
            sums.append(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))))
                    .append("  ./").append(asset).append('\n');
        }
        Files.writeString(dist.resolve("sha256sums.txt"), sums.toString());
        if (scenario.equals("missing-local")) Files.delete(dist.resolve(ASSETS.get(0)));
        if (scenario.equals("corrupt")) Files.writeString(dist.resolve(ASSETS.get(5)), "wrong jar");
        Path bin = Files.createDirectory(tempDir.resolve("bin"));
        Path gh = bin.resolve("gh");
        Files.writeString(gh, """
                #!/usr/bin/env bash
                set -eu
                echo "$2" >> "$TEST_TRACE"
                case "$2" in
                  view)
                    if [[ "$5" == isDraft ]]; then
                      [[ "$TEST_SCENARIO" == published ]] && echo false || echo true
                    else
                      printf '%s\n' floci-linux-amd64 floci-linux-arm64 floci-darwin-amd64 floci-darwin-arm64 floci-windows-amd64.exe floci.jar
                      [[ "$TEST_SCENARIO" == missing-remote ]] || echo sha256sums.txt
                    fi
                    ;;
                  upload) [[ "$TEST_SCENARIO" != upload-failed ]] ;;
                  edit) [[ "$4" == --draft=false && "$5" == --title && "$6" == "floci 1.2.3" ]] ;;
                  *) exit 99 ;;
                esac
                """);
        assertTrue(gh.toFile().setExecutable(true));
        Path trace = tempDir.resolve("trace");
        Path error = tempDir.resolve("stderr");
        ProcessBuilder builder = new ProcessBuilder("bash", Path.of(".github/scripts/publish-release.sh").toAbsolutePath().toString(),
                "1.2.3", dist.toString());
        builder.environment().put("PATH", bin + File.pathSeparator + builder.environment().get("PATH"));
        builder.environment().put("TEST_TRACE", trace.toString());
        builder.environment().put("TEST_SCENARIO", scenario);
        Process process = builder.redirectOutput(tempDir.resolve("stdout").toFile()).redirectError(error.toFile()).start();
        try {
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            return new Run(process.exitValue(), Files.exists(trace) ? Files.readString(trace) : "", Files.readString(error));
        } finally {
            process.destroyForcibly();
        }
    }

    @Test
    void publishesOnlyAfterUploadingAndVerifyingEveryAsset() throws Exception {
        Run run = publish("draft");
        assertEquals(0, run.exit(), run.error());
        assertEquals("view\nupload\nview\nedit\n", run.trace());
    }

    @Test
    void recoveringAPublishedReleaseDoesNotTurnItBackIntoADraft() throws Exception {
        Run run = publish("published");
        assertEquals(0, run.exit(), run.error());
        assertEquals("view\nupload\nview\n", run.trace());
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-local", "corrupt", "upload-failed", "missing-remote"})
    void aFailedOrIncompleteUploadNeverPublishes(String scenario) throws Exception {
        Run run = publish(scenario);
        assertNotEquals(0, run.exit());
        assertFalse(run.trace().contains("edit"), run.trace());
        if (scenario.equals("missing-local") || scenario.equals("corrupt")) assertEquals("", run.trace());
    }
}
