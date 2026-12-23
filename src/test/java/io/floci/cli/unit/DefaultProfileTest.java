package io.floci.cli.unit;

import io.floci.cli.FlociCli;
import io.floci.cli.GlobalOptions;
import io.floci.cli.ProductProfile;
import io.floci.cli.commands.RestartCommand;
import io.floci.cli.commands.StartCommand;
import io.floci.cli.commands.config.ConfigProfileCommand;
import io.floci.cli.config.Profile;
import io.floci.cli.config.ProfileDefaultValueProvider;
import io.floci.cli.config.ProfileNotFoundException;
import io.floci.cli.config.ProfileStore;
import io.floci.cli.docker.DockerClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.ParseResult;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** The default profile: applied without --profile, one per product, below the environment. */
class DefaultProfileTest {

    private static final List<String> SOCKET = List.of("-v", "/sock:/sock");

    @TempDir
    Path tempDir;

    private void writeProfile(String name, String yaml) throws IOException {
        Files.writeString(tempDir.resolve(name + ".yaml"), yaml);
    }

    private CommandSpec leafSpec(String... args) {
        ParseResult r = FlociCli.buildCommandLine(new ProfileStore(tempDir)).parseArgs(args);
        while (r.hasSubcommand()) r = r.subcommand();
        return r.commandSpec();
    }

    private List<String> startArgs(String... args) {
        return ((StartCommand) leafSpec(args).userObject()).dockerRunArgs(SOCKET);
    }

    private record Run(int exit, String out, String err) {}

    private Run run(String... args) {
        return run(FlociCli.buildCommandLine(new ProfileStore(tempDir)), args);
    }

    // The registered command writes to the real store, so writes go through the test seam.
    private Run profileCmd(ProductProfile product, String... args) {
        return run(new CommandLine(new ConfigProfileCommand(product, new ProfileStore(tempDir)))
                .setDefaultValueProvider(new ProfileDefaultValueProvider(new ProfileStore(tempDir))), args);
    }

    private static Run run(CommandLine cmd, String... args) {
        PrintStream out = System.out;
        PrintStream err = System.err;
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outBuf));
        System.setErr(new PrintStream(errBuf));
        try {
            int exit = cmd.execute(args);
            return new Run(exit, outBuf.toString(), errBuf.toString());
        } finally {
            System.setOut(out);
            System.setErr(err);
        }
    }

    private Optional<Profile> stored(String name) throws IOException {
        return new ProfileStore(tempDir).get(name);
    }

    @ParameterizedTest
    @CsvSource({"aws, default", "gcp, default-gcp", "az, default-az", "oci, default-oci"})
    void eachTreeAppliesItsOwnDefaultProfileAndNoOther(String tree, String name) throws Exception {
        writeProfile(name, "securityOpts:\n  - label=disable\n");

        for (String other : List.of("aws", "gcp", "az", "oci")) {
            assertEquals(other.equals(tree), startArgs(other, "start").contains("label=disable"), other);
        }
    }

    @Test
    void everySecurityOptionReachesDockerIncludingOnesWithCommas() throws Exception {
        writeProfile("default", "securityOpts: [\"label=level:s0:c100,c200\", no-new-privileges]\n");

        List<String> args = startArgs("start");

        assertEquals(List.of("--security-opt", "label=level:s0:c100,c200", "--security-opt", "no-new-privileges"),
                args.subList(args.indexOf("--security-opt"), args.indexOf("--security-opt") + 4));
    }

    @Test
    void aTypedSecurityOptionReplacesTheProfiles() throws Exception {
        writeProfile("default", "securityOpts: [label=disable]\n");

        List<String> args = startArgs("start", "--security-opt", "label=level:s0:c1,c2");

        assertTrue(args.contains("label=level:s0:c1,c2"), args.toString());
        assertFalse(args.contains("label=disable"), args.toString());
    }

    @Test
    void aNamedProfileReplacesTheDefaultOne() throws Exception {
        writeProfile("default", "port: 14566\nsecurityOpts: [label=disable]\n");
        writeProfile("other", "container: floci-other\n");

        List<String> args = startArgs("start", "--profile", "other");

        assertTrue(args.contains("4566:4566"), args.toString());
        assertFalse(args.contains("label=disable"), args.toString());
    }

    /** The port and state directory belong to the default instance; two must not share them. */
    @Test
    void anotherContainerDoesNotInheritTheDefaultInstancesPortAndState() throws Exception {
        writeProfile("default", "port: 14566\npersistDir: /tmp/default-data\nnamespace: mine\nsecurityOpts: [label=disable]\n");

        List<String> own = startArgs("start");
        assertTrue(own.containsAll(List.of("14566:4566", "/tmp/default-data:/app/data", "label=disable")), own.toString());
        assertEquals(own, startArgs("start", "--container", "floci"));

        List<String> other = startArgs("start", "--container", "floci-b");
        assertTrue(other.containsAll(List.of("4566:4566", "label=disable",
                "FLOCI_DOCKER_RESOURCE_NAMESPACE=b")), other.toString());
        assertFalse(other.contains("/tmp/default-data:/app/data"), other.toString());
    }

    @Test
    void aDefaultProfileThatNamesAContainerOwnsThatOne() throws Exception {
        writeProfile("default", "container: mine\nport: 14566\n");

        assertTrue(startArgs("start").containsAll(List.of("mine", "14566:4566")));
        assertTrue(startArgs("start", "--container", "mine").contains("14566:4566"));
        assertTrue(startArgs("start", "--container", "floci").contains("4566:4566"));
    }

    @Command(name = "probe")
    static class EnvProbe implements Runnable {
        @Mixin
        GlobalOptions global;

        EnvProbe(Map<String, String> env) {
            this.global = new GlobalOptions(ProductProfile.AWS, env::get);
        }

        @Override
        public void run() {}
    }

    private GlobalOptions globals(Map<String, String> env, String... args) {
        EnvProbe probe = new EnvProbe(env);
        new CommandLine(probe)
                .setDefaultValueProvider(new ProfileDefaultValueProvider(new ProfileStore(tempDir)))
                .parseArgs(args);
        return probe.global;
    }

    @Test
    void theEnvironmentBeatsTheDefaultProfileButNotANamedOne() throws Exception {
        writeProfile("default", "container: from-default\nport: 14566\n");
        Map<String, String> env = Map.of("FLOCI_CONTAINER", "from-env", "FLOCI_ENDPOINT", "http://from-env:1");

        assertEquals("from-default", globals(Map.of()).container);
        assertEquals("http://localhost:14566", globals(Map.of()).endpoint);
        assertEquals("from-env", globals(env).container);
        assertEquals("http://from-env:1", globals(env).endpoint);
        assertEquals("from-default", globals(env, "--profile", "default").container);
        // Another container's endpoint is not the default instance's.
        assertEquals("http://localhost:4566", globals(Map.of("FLOCI_CONTAINER", "from-env")).endpoint);
    }

    /** A pasted hint picks up the default profile again, so repeating its values is noise. */
    @Test
    void hintsLeaveOutWhatTheDefaultProfileSupplies() throws Exception {
        writeProfile("default", "container: mine\nport: 14566\noutput: json\n");

        assertEquals("", globals(Map.of()).instanceSelector());
        assertEquals(" -o text", globals(Map.of()).envLoadFlags("bash"));
        assertEquals(" --container floci", globals(Map.of(), "--container", "floci").instanceSelector());
        assertEquals(" --profile default", globals(Map.of(), "--profile", "default").instanceSelector());
    }

    private StartCommand restart(DockerClient.RunSettings running, String... args) throws Exception {
        DockerClient docker = new DockerClient(tempDir.resolve("no-docker").toString()) {
            @Override
            public Optional<RunSettings> inspectRunSettings(String name, int containerPort) {
                return Optional.ofNullable(running);
            }
        };
        RestartCommand restart = new RestartCommand(ProductProfile.AWS, docker);
        new CommandLine(restart)
                .setDefaultValueProvider(new ProfileDefaultValueProvider(new ProfileStore(tempDir)))
                .parseArgs(args);
        return restart.buildStartCommand();
    }

    @Test
    void aPlainRestartKeepsTheRunningSettingsAndUsesTheDefaultProfileOnlyWithoutAContainer() throws Exception {
        writeProfile("default", "port: 14566\nservices: s3\nsecurityOpts: [label=disable]\n");
        DockerClient.RunSettings running = new DockerClient.RunSettings(
                "floci/floci:x", 5000, null, Map.of(), List.of("no-new-privileges"), null);

        StartCommand kept = restart(running);
        assertEquals(5000, kept.port());
        assertNull(kept.services());
        assertEquals(List.of("no-new-privileges"), kept.securityOpts());

        StartCommand fresh = restart(null);
        assertEquals(14566, fresh.port());
        assertEquals(List.of("label=disable"), fresh.securityOpts());
        assertEquals(4566, restart(null, "--container", "floci-b").port());
    }

    @Test
    void restartWithANamedProfileAppliesItsSecurityOptionsAndOtherwiseKeepsTheRunningOnes() throws Exception {
        writeProfile("sets", "securityOpts: [label=disable]\n");
        writeProfile("silent", "port: 4599\n");
        DockerClient.RunSettings running = new DockerClient.RunSettings(
                "floci/floci:x", 4566, null, Map.of(), List.of("no-new-privileges"), null);

        assertEquals(List.of("label=disable"), restart(running, "--profile", "sets").securityOpts());
        assertEquals(List.of("no-new-privileges"), restart(running, "--profile", "silent").securityOpts());
    }

    @Test
    void createWritesOnlyWhatWasAskedForAndStartThenUsesIt() throws Exception {
        Run created = profileCmd(ProductProfile.AWS, "create", "default",
                "--security-opt", "label=disable", "--security-opt", "no-new-privileges");
        assertEquals(0, created.exit(), created.err());
        assertTrue(created.out().contains("run without --profile"), created.out());

        Profile p = stored("default").orElseThrow();
        assertEquals("default", p.name);
        assertEquals(List.of("label=disable", "no-new-privileges"), p.securityOpts);
        assertNull(p.endpoint);
        assertNull(p.container);
        assertNull(p.image);
        assertNull(p.port);

        assertTrue(startArgs("start").contains("label=disable"));
        Run shown = profileCmd(ProductProfile.AWS, "show", "default");
        assertTrue(shown.out().contains("securityOpts: label=disable, no-new-privileges"), shown.out());
    }

    @Test
    void aTreeRefusesToCreateAnotherTreesDefaultProfile() throws Exception {
        Run r = profileCmd(ProductProfile.GCP, "create", "default");

        assertEquals(2, r.exit());
        assertTrue(r.err().contains("floci gcp config profile create default-gcp"), r.err());
        assertTrue(stored("default").isEmpty());
    }

    @Test
    void createRejectsAMalformedSecurityOption() throws Exception {
        assertEquals(2, profileCmd(ProductProfile.AWS, "create", "default", "--security-opt", "nonsense").exit());
        assertTrue(stored("default").isEmpty());
    }

    /** Otherwise a typo in the default profile could not be repaired with the CLI. */
    @Test
    void aBrokenDefaultProfileStopsCommandsButNotTheOnesThatRepairIt() throws Exception {
        writeProfile("default", "port: 99999\n");

        ProfileNotFoundException e = assertThrows(ProfileNotFoundException.class, () -> leafSpec("start"));
        assertTrue(e.getMessage().contains("default.yaml"), e.getMessage());
        assertDoesNotThrow(() -> leafSpec("gcp", "start"));
        assertDoesNotThrow(() -> leafSpec("completion", "bash"));
        assertDoesNotThrow(() -> leafSpec("config", "default-product", "gcp"));
        for (String action : List.of("show", "edit", "delete")) {
            assertDoesNotThrow(() -> leafSpec("config", "profile", action, "default"), action);
        }
        assertEquals(0, run("start", "--help").exit());
    }

    @Test
    void configShowReportsTheDefaultProfilesSettings() throws Exception {
        writeProfile("default-gcp", "port: 14588\nsecurityOpts: [label=disable]\n");

        String gcp = run("gcp", "config", "show").out();
        assertTrue(gcp.contains("default-gcp"), gcp);
        assertTrue(gcp.contains("http://localhost:14588"), gcp);
        assertTrue(gcp.contains("SecurityOpts: label=disable"), gcp);

        String other = run("gcp", "config", "show", "--container", "floci-gcp-b").out();
        assertFalse(other.contains("14588"), other);

        String aws = run("config", "show").out();
        assertFalse(aws.contains("label=disable"), aws);
    }

    /** The case the README recommends sets no option that config show has itself. */
    @Test
    void configShowNamesADefaultProfileThatOnlySetsStartSettings() throws Exception {
        writeProfile("default-gcp", "securityOpts: [label=disable]\n");

        String out = run("gcp", "config", "show", "-o", "json").out();

        assertTrue(out.contains("\"profile\" : \"default-gcp\""), out);
        assertTrue(out.contains("label=disable"), out);
    }

    /** The container in effect is expanded, so the profile's own has to be before comparing them. */
    @Test
    void anInterpolatedContainerIsStillTheDefaultProfilesOwn() throws Exception {
        writeProfile("default", "container: floci-${sys:user.name}\nport: 14566\npersistDir: /tmp/default-data\n");
        String own = "floci-" + System.getProperty("user.name");

        for (List<String> args : List.of(startArgs("start"), startArgs("start", "--container", own),
                restart(null).dockerRunArgs(SOCKET))) {
            assertTrue(args.containsAll(List.of(own, "14566:4566", "/tmp/default-data:/app/data")), args.toString());
        }
        String shown = run("config", "show").out();
        assertTrue(shown.contains("/tmp/default-data"), shown);
        assertTrue(startArgs("start", "--container", "floci-b").contains("4566:4566"));
    }

    @Test
    void createWarnsAboutAPortAnotherProfileOfTheSameEmulatorUses() throws Exception {
        assertEquals(0, profileCmd(ProductProfile.AWS, "create", "dev", "--container", "floci-dev", "--port", "14566").exit());

        Run clash = profileCmd(ProductProfile.AWS, "create", "default", "--port", "14566");
        assertTrue(clash.err().contains("Profile 'dev' already uses port 14566"), clash.err());

        Run otherEmulator = profileCmd(ProductProfile.GCP, "create", "default-gcp", "--port", "14566");
        assertEquals("", otherEmulator.err());

        Run named = profileCmd(ProductProfile.AWS, "create", "dev2", "--container", "floci-dev2", "--port", "14566");
        assertTrue(named.err().contains("Profile 'default' already uses port 14566"), named.err());
    }

    /** Nothing about the instance was asked for, so its built-in port and container are not news. */
    @Test
    void createDoesNotWarnAboutSettingsTheDefaultProfileLeavesOut() throws Exception {
        assertEquals(0, profileCmd(ProductProfile.AWS, "create", "dev").exit());

        assertEquals("", profileCmd(ProductProfile.AWS, "create", "default", "--security-opt", "label=disable").err());
    }
}
