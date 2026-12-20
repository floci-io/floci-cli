package io.floci.cli.unit;

import io.floci.cli.FlociCli;
import io.floci.cli.ProductProfile;
import io.floci.cli.commands.RestartCommand;
import io.floci.cli.commands.StartCommand;
import io.floci.cli.commands.StopCommand;
import io.floci.cli.config.ProfileDefaultValueProvider;
import io.floci.cli.config.ProfileStore;
import io.floci.cli.docker.DockerClient;
import io.floci.cli.docker.DockerClient.RunSettings;
import io.floci.cli.docker.DockerException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import picocli.CommandLine;
import picocli.CommandLine.ParseResult;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * Restart builds its StartCommand programmatically, so picocli never applies the profile to it.
 * Without the hand-off in buildStartCommand(), 'restart --profile x' would drop the persistence
 * directory that 'start --profile x' honours.
 */
class RestartCommandTest {

    private static final List<String> SOCKET = List.of("-v", "/sock:/sock");

    @TempDir
    Path tempDir;

    // Through the real wiring, so restart sees the provider the parse used.
    /** A restart whose docker lookups answer from {@code settings} (none: no such container). */
    private RestartCommand restartWith(ProductProfile product, DockerClient.RunSettings settings, String... args) {
        // No binary behind it: a call the override does not answer cannot reach a daemon.
        DockerClient docker = new DockerClient(tempDir.resolve("no-docker").toString()) {
            @Override
            public Optional<RunSettings> inspectRunSettings(String name, int containerPort) {
                return Optional.ofNullable(settings);
            }
        };
        RestartCommand restart = new RestartCommand(product, docker);
        new CommandLine(restart)
                .setDefaultValueProvider(new ProfileDefaultValueProvider(new ProfileStore(tempDir)))
                .parseArgs(args);
        return restart;
    }

    private RestartCommand parse(ProductProfile product, String... args) {
        List<String> all = new ArrayList<>();
        if (product != ProductProfile.AWS) all.add(product.name());
        all.add("restart");
        all.addAll(List.of(args));
        ParseResult r = FlociCli.buildCommandLine(new ProfileStore(tempDir)).parseArgs(all.toArray(String[]::new));
        while (r.hasSubcommand()) r = r.subcommand();
        return (RestartCommand) r.commandSpec().userObject();
    }

    private void writeProfile(String name, String yaml) throws IOException {
        Files.createDirectories(tempDir);
        Files.writeString(tempDir.resolve(name + ".yaml"), yaml);
    }

    @Test
    void carriesTheProfileIntoTheStartItRuns() throws Exception {
        writeProfile("probe", """
                image: floci/floci:enforced
                port: 4599
                persistDir: /tmp/floci-persist-test
                services: s3,lambda
                """);

        List<String> args = restartWith(ProductProfile.AWS, null, "--profile", "probe")
                .buildStartCommand().dockerRunArgs(SOCKET);

        assertEquals(List.of(
                "-d", "--name", "floci",
                "-p", "4599:4566",
                "-v", "/sock:/sock",
                "-v", "/tmp/floci-persist-test:/app/data",
                "-e", "FLOCI_STORAGE_MODE=persistent",
                "-e", "FLOCI_SERVICES=s3,lambda",
                "-e", "FLOCI_BASE_URL=http://localhost:4599",
                "floci/floci:enforced"), args);
    }

    /**
     * Values reach a real 'start' through picocli, which interpolates ${env:...}. Restart applies
     * the profile itself, so it has to go through the same machinery or one profile means two
     * different host directories depending on which command you ran.
     */
    @Test
    void interpolatesProfileValuesExactlyAsStartDoes() throws Exception {
        writeProfile("interp", "persistDir: ${env:HOME}/floci-data\n");

        List<String> args = restartWith(ProductProfile.AWS, null, "--profile", "interp")
                .buildStartCommand().dockerRunArgs(SOCKET);

        assertTrue(args.contains(System.getenv("HOME") + "/floci-data:/app/data"),
                "restart must expand the profile the way start does, but got: " + args);
        assertFalse(args.stream().anyMatch(a -> a.contains("${env:")), args.toString());
    }

    @Test
    void carriesTheProfileNamespaceIntoTheStartItRuns() throws Exception {
        writeProfile("ns", "container: floci-oci-b\nnamespace: team-b\n");

        List<String> args = restartWith(ProductProfile.OCI, null, "--profile", "ns")
                .buildStartCommand().dockerRunArgs(SOCKET);

        assertTrue(args.contains("FLOCI_OCI_DOCKER_RESOURCE_NAMESPACE=team-b"), args.toString());
    }

    @Test
    void withoutAProfileItStillUsesTheProductDefaults() throws Exception {
        List<String> args = restartWith(ProductProfile.GCP, null).buildStartCommand().dockerRunArgs(SOCKET);

        assertEquals(List.of("-d", "--name", "floci-gcp", "-p", "4588:4588",
                "-v", "/sock:/sock", "floci/floci-gcp:latest"), args);
    }

    @Test
    void fieldsTheProfileOmitsKeepTheProductDefault() throws Exception {
        writeProfile("partial", "persistDir: /tmp/only-persist\n");

        List<String> args = restartWith(ProductProfile.OCI, null, "--profile", "partial")
                .buildStartCommand().dockerRunArgs(SOCKET);

        assertEquals(List.of("-d", "--name", "floci-oci", "-p", "4599:4599",
                "-v", "/sock:/sock",
                "-v", "/tmp/only-persist:/app/data",
                "-e", "FLOCI_OCI_STORAGE_MODE=persistent",
                "floci/floci-oci:latest"), args);
    }

    /** A namespace start would reject must fail restart before it stops anything. */
    @Test
    void anInvalidProfileNamespaceFailsBeforeTheStop() throws Exception {
        writeProfile("bad", "container: floci-bad\nnamespace: bad/name\n");
        RestartCommand restart = restartWith(ProductProfile.AWS, null, "--profile", "bad");

        PrintStream err = System.err;
        System.setErr(new PrintStream(new ByteArrayOutputStream()));
        try {
            assertEquals(2, restart.call());
        } finally {
            System.setErr(err);
        }
    }

    /**
     * A persist directory that cannot be created fails the restart before the stop, so the running
     * instance is left alone instead of being removed and never started again.
     */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    void anUnwritablePersistDirFailsBeforeTheStop() throws Exception {
        Path readOnly = Files.createDirectories(tempDir.resolve("read-only"));
        assertTrue(readOnly.toFile().setWritable(false));
        writeProfile("ro", "container: floci-ro-none\npersistDir: " + readOnly.resolve("state") + "\n");
        RestartCommand restart = restartWith(ProductProfile.AWS, null, "--profile", "ro");

        PrintStream out = System.out;
        PrintStream err = System.err;
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        try {
            // Root writes through the permission bits; the restart would then reach Docker.
            assumeFalse(Files.isWritable(readOnly), "permissions do not bind this user (root)");
            System.setOut(new PrintStream(outBuf));
            System.setErr(new PrintStream(errBuf));
            assertEquals(1, restart.call());
        } finally {
            System.setOut(out);
            System.setErr(err);
            readOnly.toFile().setWritable(true);
        }
        assertTrue(errBuf.toString().contains("Could not create the persist directory"), errBuf.toString());
        assertFalse(outBuf.toString().contains("Stopping"), "nothing was stopped: " + outBuf);
    }

    /**
     * One snapshot: restart applies the profile the parse read, not a second read of the file, so
     * an edit or delete in between cannot mix two versions into one restart.
     */
    @Test
    void usesTheParsesSnapshotEvenIfTheFileChangesAfterwards() throws Exception {
        writeProfile("snap", "container: floci-snap\npersistDir: /from-the-parse\n");
        RestartCommand restart = restartWith(ProductProfile.AWS, null, "--profile", "snap");

        writeProfile("snap", "container: floci-snap\npersistDir: /edited-later\n");
        List<String> args = restart.buildStartCommand().dockerRunArgs(SOCKET);
        assertTrue(args.contains("/from-the-parse:/app/data"), args.toString());

        Files.delete(tempDir.resolve("snap.yaml"));
        assertTrue(restart.buildStartCommand().dockerRunArgs(SOCKET).contains("/from-the-parse:/app/data"));
    }

    /** BL-029: the stop removes the container, so start needs no pause and no second removal. */
    @Test
    void theStopItRunsRemovesTheContainer() throws Exception {
        StopCommand stop = parse(ProductProfile.AWS).buildStopCommand();

        assertEquals(Boolean.TRUE, new CommandLine(stop).getCommandSpec().findOption("--remove").getValue());
    }

    /** BL-033: without a profile, the running container is the record of how it was started. */
    @Test
    void withoutAProfileTheRunningContainersSettingsCarryOver() throws Exception {
        RunSettings running = new DockerClient.RunSettings("floci/floci-gcp:0.9", 14588, "/data/gcp",
                Map.of("FLOCI_GCP_SERVICES", "storage", "FLOCI_GCP_DOCKER_RESOURCE_NAMESPACE", "team"),
                List.of("label=disable"), null);

        List<String> args = restartWith(ProductProfile.GCP, running).buildStartCommand().dockerRunArgs(SOCKET);

        assertTrue(args.contains("14588:4588"), args.toString());
        assertTrue(args.contains("/data/gcp:/app/data"), args.toString());
        assertTrue(args.contains("FLOCI_GCP_SERVICES=storage"), args.toString());
        assertTrue(args.contains("FLOCI_GCP_DOCKER_RESOURCE_NAMESPACE=team"), args.toString());
        assertEquals("label=disable", args.get(args.indexOf("--security-opt") + 1), args.toString());
        assertEquals("floci/floci-gcp:0.9", args.get(args.size() - 1));
    }

    /** A profile still decides: carry-over only fills in for a restart without one. */
    @Test
    void aProfileWinsOverTheRunningContainersSettings() throws Exception {
        writeProfile("pinned", "port: 15000\n");
        RunSettings running = new DockerClient.RunSettings("floci/floci:0.9", 14566, "/data/x", Map.of(),
                List.of("label=disable"), null);

        List<String> args = restartWith(ProductProfile.AWS, running, "--profile", "pinned")
                .buildStartCommand().dockerRunArgs(SOCKET);

        assertTrue(args.contains("15000:4566"), args.toString());
        assertFalse(args.contains("/data/x:/app/data"), args.toString());
        assertEquals("label=disable", args.get(args.indexOf("--security-opt") + 1), args.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"aws", "gcp", "az", "oci"})
    void aProfileKeepsSecurityOptionsEvenWhenItOverridesTheBind(String tree) throws Exception {
        ProductProfile product = switch (tree) {
            case "gcp" -> ProductProfile.GCP;
            case "az" -> ProductProfile.AZ;
            case "oci" -> ProductProfile.OCI;
            default -> ProductProfile.AWS;
        };
        writeProfile("secured", "bind: 127.0.0.2\nport: 15000\n");
        RunSettings running = new DockerClient.RunSettings(product.image(), product.defaultPort(), "/old-data",
                Map.of(), List.of("label=disable", "no-new-privileges"), "127.0.0.1");

        List<String> args = restartWith(product, running, "--profile", "secured")
                .buildStartCommand().dockerRunArgs(SOCKET);

        assertEquals("127.0.0.2:15000:" + product.defaultPort(), args.get(args.indexOf("-p") + 1));
        assertEquals(2, args.stream().filter("--security-opt"::equals).count());
        assertTrue(args.containsAll(List.of("label=disable", "no-new-privileges")), args.toString());
        assertFalse(args.contains("/old-data:/app/data"), "profile still decides persistence");
    }

    @Test
    void inlineSeccompWithAProfileFailsBeforeStoppingAnything() throws Exception {
        writeProfile("secured", "bind: 127.0.0.2\nport: 14577\nimage: custom/profile:3\npersistDir: /tmp/profile-state\n");
        DockerClient docker = new DockerClient() {
            @Override
            public Optional<RunSettings> inspectRunSettings(String name, int containerPort) {
                return Optional.of(new RunSettings("floci/floci:latest", 4566, null, Map.of(),
                        List.of("seccomp={\"defaultAction\":\"SCMP_ACT_ALLOW\"}"), "127.0.0.1"));
            }
        };
        List<String> ran = new ArrayList<>();
        Ran result = run(recordingRestart(docker, ran, "--profile", "secured"));
        assertEquals(2, result.exit());
        assertEquals(List.of(), ran, "validation must happen before the stop");
        assertTrue(result.err().contains("--port 14577"), result.err());
        assertTrue(result.err().contains("--image custom/profile:3"), result.err());
        assertTrue(result.err().contains("--bind 127.0.0.2"), result.err());
    }

    @ParameterizedTest
    @ValueSource(strings = {"invalid-local-path", "relative-remote-path", "invalid-bind"})
    void inlineSeccompRecoveryRequiresValidRemainingSettings(String scenario) throws Exception {
        String profile = switch (scenario) {
            case "invalid-local-path" -> "persistDir: \"bad\\0path\"\n";
            case "relative-remote-path" -> "persistDir: ./state\n";
            default -> "bind: '[[::1]]'\n";
        };
        writeProfile("invalid-secured", profile);
        for (ProductProfile product : List.of(ProductProfile.AWS, ProductProfile.GCP, ProductProfile.AZ, ProductProfile.OCI)) {
            DockerClient docker = new DockerClient(tempDir.resolve("no-docker").toString()) {
                @Override
                public DockerHost daemonHost() {
                    return scenario.equals("relative-remote-path")
                            ? new DockerHost(Kind.TCP, null, "tcp://build-host:2375")
                            : new DockerHost(Kind.UNIX, "/tmp/docker.sock", "unix:///tmp/docker.sock");
                }

                @Override
                public Optional<RunSettings> inspectRunSettings(String name, int containerPort) {
                    return Optional.of(new RunSettings(product.defaultImageRef(), product.defaultPort(), null, Map.of(),
                            List.of("seccomp={\"defaultAction\":\"SCMP_ACT_ALLOW\"}"), null));
                }

                @Override
                public void stopContainer(String name, int timeout) { fail("must not stop the container"); }

                @Override
                public void removeContainer(String name) { fail("must not remove the container"); }
            };
            RestartCommand restart = new RestartCommand(product, docker);
            new CommandLine(restart).setDefaultValueProvider(new ProfileDefaultValueProvider(new ProfileStore(tempDir)))
                    .parseArgs("--profile", "invalid-secured");
            Ran result = run(restart);
            assertEquals(2, result.exit(), result.err());
            String expected = scenario.equals("invalid-bind") ? "Invalid --bind"
                    : scenario.equals("relative-remote-path") ? "--persist must be an absolute path" : "Invalid persist directory";
            assertTrue(result.err().contains(expected), result.err());
            assertFalse(result.err().contains("stop --remove"), result.err());
            assertFalse(result.err().contains("then:"), result.err());
        }
    }

    /** Without one, a restart would quietly publish a loopback-only instance on every interface. */
    @Test
    void withoutAProfileTheRecordedAddressCarriesOver() throws Exception {
        RunSettings running = new DockerClient.RunSettings("floci/floci:0.9", 14566, null, Map.of(), List.of(), "127.0.0.1");

        List<String> args = restartWith(ProductProfile.AWS, running).buildStartCommand().dockerRunArgs(SOCKET);

        assertEquals("127.0.0.1:14566:4566", args.get(args.indexOf("-p") + 1), args.toString());
    }

    @Test
    void anIpv6RecordedAddressCarriesOverInBrackets() throws Exception {
        RunSettings running = new DockerClient.RunSettings("floci/floci-oci:0.9", 4599, null, Map.of(), List.of(), "::1");

        List<String> args = restartWith(ProductProfile.OCI, running).buildStartCommand().dockerRunArgs(SOCKET);

        assertTrue(args.contains("[0:0:0:0:0:0:0:1]:4599:4599"), args.toString());
    }

    /**
     * A profile decides everything it names, but one that names no address keeps the one start
     * recorded on the container: falling back to every interface would widen the instance silently.
     */
    @Test
    void aProfileWithoutABindKeepsTheRecordedAddress() throws Exception {
        writeProfile("pinned", "port: 15000\n");
        RunSettings running = new DockerClient.RunSettings("floci/floci:0.9", 14566, null, Map.of(), List.of(), "127.0.0.1");

        List<String> args = restartWith(ProductProfile.AWS, running, "--profile", "pinned")
                .buildStartCommand().dockerRunArgs(SOCKET);

        assertEquals("127.0.0.1:15000:4566", args.get(args.indexOf("-p") + 1), args.toString());
    }

    @Test
    void aProfilesOwnBindBeatsTheRecordedAddress() throws Exception {
        writeProfile("v6", "bind: ::1\n");
        RunSettings running = new DockerClient.RunSettings("floci/floci:0.9", 4566, null, Map.of(), List.of(), "127.0.0.1");

        List<String> args = restartWith(ProductProfile.AWS, running, "--profile", "v6")
                .buildStartCommand().dockerRunArgs(SOCKET);

        assertEquals("[0:0:0:0:0:0:0:1]:4566:4566", args.get(args.indexOf("-p") + 1), args.toString());
    }

    /** A client whose docker answers every call with an inspect document: these port bindings and labels. */
    private DockerClient inspecting(String bindings, String labels) throws IOException {
        Path json = Files.writeString(tempDir.resolve("inspect.json"), """
                {"Config":{"Image":"floci/floci:0.9","Env":[],"Labels":%s},
                 "HostConfig":{"PortBindings":{"4566/tcp":%s}}}
                """.formatted(labels, bindings));
        Path docker = tempDir.resolve("docker");
        Files.writeString(docker, "#!/bin/sh\ncat '" + json + "'\n");
        assertTrue(docker.toFile().setExecutable(true));
        return new DockerClient(docker.toString());
    }

    private RestartCommand restartOn(DockerClient docker, String... args) {
        RestartCommand restart = new RestartCommand(ProductProfile.AWS, docker);
        new CommandLine(restart).setDefaultValueProvider(new ProfileDefaultValueProvider(new ProfileStore(tempDir))).parseArgs(args);
        return restart;
    }

    /**
     * What a runtime reports it published also holds its own defaults: Docker "", Podman 0.0.0.0,
     * or one binding per address of Podman's default_host_ips. Without the label, none of it is
     * taken for a --bind, so the restart gets exactly the arguments it had before the flag existed,
     * with or without a profile.
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "[{\"HostIp\":\"\",\"HostPort\":\"14566\"}]",
            "[{\"HostIp\":\"0.0.0.0\",\"HostPort\":\"14566\"}]",
            "[{\"HostIp\":\"127.0.0.1\",\"HostPort\":\"14566\"},{\"HostIp\":\"::1\",\"HostPort\":\"14566\"}]"})
    @DisabledOnOs(OS.WINDOWS)
    void aContainerStartedWithoutBindRestartsWithoutOne(String bindings) throws Exception {
        writeProfile("plain", "port: 15000\n");
        DockerClient docker = inspecting(bindings, "{}");

        assertEquals(List.of("-d", "--name", "floci", "-p", "14566:4566", "-v", "/sock:/sock",
                "-e", "FLOCI_BASE_URL=http://localhost:14566", "floci/floci:0.9"), restartOn(docker).buildStartCommand().dockerRunArgs(SOCKET));
        assertEquals(List.of("-d", "--name", "floci", "-p", "15000:4566", "-v", "/sock:/sock",
                "-e", "FLOCI_BASE_URL=http://localhost:15000", "floci/floci:latest"),
                restartOn(docker, "--profile", "plain").buildStartCommand().dockerRunArgs(SOCKET));
    }

    /** What start records, restart reads back and publishes again, whatever the runtime reports. */
    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "0.0.0.0", "::1"})
    @DisabledOnOs(OS.WINDOWS)
    void theAddressStartRecordsIsTheOneRestartPublishes(String bind) throws Exception {
        StartCommand start = new StartCommand(ProductProfile.AWS, new DockerClient(tempDir.resolve("no-docker").toString()));
        new CommandLine(start).parseArgs("--bind", bind, "--port", "14566");
        List<String> started = start.dockerRunArgs(SOCKET);
        String label = started.get(started.indexOf("--label") + 1);
        String recorded = label.substring(label.indexOf('=') + 1);

        List<String> restarted = restartOn(inspecting("[{\"HostIp\":\"0.0.0.0\",\"HostPort\":\"14566\"}]",
                "{\"floci_bind\":\"" + recorded + "\"}")).buildStartCommand().dockerRunArgs(SOCKET);

        assertEquals(started.get(started.indexOf("-p") + 1), restarted.get(restarted.indexOf("-p") + 1), restarted.toString());
        assertTrue(restarted.contains(label), restarted.toString());
    }

    /**
     * An address docker would refuse, from the profile or from the container, fails the restart
     * before the stop, so the running instance is left alone.
     */
    @Test
    void aBindDockerWouldRefuseFailsTheRestartBeforeTheStop() throws Exception {
        writeProfile("brackets", "bind: '[[::1]]'\n");
        for (String fromContainer : new String[]{null, "[[::1]]"}) {
            DockerClient running = new DockerClient(tempDir.resolve("no-docker").toString()) {
                @Override
                public Optional<RunSettings> inspectRunSettings(String name, int containerPort) {
                    return Optional.of(new RunSettings("floci/floci:0.9", 4566, null, Map.of(), List.of(), fromContainer));
                }

                @Override
                public Optional<ContainerInfo> inspectContainer(String name) {
                    return Optional.of(new ContainerInfo("abc", name, "floci/floci:0.9", "running", "4566->4566/tcp"));
                }
            };
            List<String> ran = new ArrayList<>();
            String[] args = fromContainer == null ? new String[]{"--profile", "brackets"} : new String[0];

            Ran r = run(recordingRestart(running, ran, args));

            assertEquals(2, r.exit(), r.err());
            assertEquals(List.of(), ran, "nothing was stopped or started");
            assertTrue(r.err().contains("Invalid --bind '[[::1]]'"), r.err());
        }
    }

    /** What a restart did, in order: "stop" and "start" as it ran them. */
    private RestartCommand recordingRestart(DockerClient docker, List<String> ran, String... args) {
        RestartCommand restart = new RestartCommand(ProductProfile.AWS, docker) {
            @Override
            public StartCommand buildStartCommand() throws DockerException {
                // The real one first, so its docker failure still surfaces; it also answers the
                // checks restart runs before the stop, as only it carries the resolved settings.
                StartCommand real = super.buildStartCommand();
                return new StartCommand(ProductProfile.AWS, docker) {
                    @Override
                    public String restartValidationError() {
                        return real.restartValidationError();
                    }

                    @Override
                    public String preparePersistDir() {
                        return real.preparePersistDir();
                    }

                    @Override
                    public Integer call() {
                        ran.add("start");
                        return 0;
                    }
                };
            }

            @Override
            public StopCommand buildStopCommand() {
                return new StopCommand(ProductProfile.AWS, docker) {
                    @Override
                    public Integer call() {
                        ran.add("stop");
                        return 0;
                    }
                };
            }
        };
        new CommandLine(restart)
                .setDefaultValueProvider(new ProfileDefaultValueProvider(new ProfileStore(tempDir)))
                .parseArgs(args);
        return restart;
    }

    private record Ran(int exit, String out, String err) {}

    private static Ran run(RestartCommand restart) {
        PrintStream out = System.out;
        PrintStream err = System.err;
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outBuf));
        System.setErr(new PrintStream(errBuf));
        try {
            return new Ran(restart.call(), outBuf.toString(), errBuf.toString());
        } finally {
            System.setOut(out);
            System.setErr(err);
        }
    }

    /** BL-033: with no container there is nothing to stop, so restart only starts. */
    @Test
    void aMissingContainerIsStartedWithoutAStop() {
        DockerClient absent = new DockerClient() {
            @Override
            public Optional<RunSettings> inspectRunSettings(String name, int containerPort) {
                return Optional.empty();
            }

            @Override
            public Optional<ContainerInfo> inspectContainer(String name) {
                return Optional.empty();
            }
        };
        List<String> ran = new ArrayList<>();

        Ran r = run(recordingRestart(absent, ran));

        assertEquals(0, r.exit());
        assertEquals(List.of("start"), ran);
        assertTrue(r.out().contains("not found; starting it"), r.out());
    }

    @Test
    void anExistingContainerIsStoppedThenStarted() {
        DockerClient present = new DockerClient() {
            @Override
            public Optional<RunSettings> inspectRunSettings(String name, int containerPort) {
                return Optional.of(new RunSettings("floci/floci:0.9", 14566, null, Map.of(), List.of(), null));
            }

            @Override
            public Optional<ContainerInfo> inspectContainer(String name) {
                return Optional.of(new ContainerInfo("abc", name, "floci/floci:0.9", "running", ""));
            }
        };
        List<String> ran = new ArrayList<>();

        Ran r = run(recordingRestart(present, ran));

        assertEquals(0, r.exit());
        assertEquals(List.of("stop", "start"), ran);
    }

    /**
     * A failed read of the running container's settings is not "no container": restart must stop
     * there, or it would remove the instance and bring it back on the default port without its data.
     */
    @Test
    void settingsThatCannotBeReadFailTheRestartBeforeTheStop() {
        DockerClient stalled = new DockerClient() {
            @Override
            public Optional<RunSettings> inspectRunSettings(String name, int containerPort) throws DockerException {
                throw new DockerException("'docker container inspect' did not finish within 30s.");
            }

            @Override
            public Optional<ContainerInfo> inspectContainer(String name) {
                return Optional.of(new ContainerInfo("abc", name, "floci/floci:0.9", "running", ""));
            }
        };
        List<String> ran = new ArrayList<>();

        Ran r = run(recordingRestart(stalled, ran));

        assertEquals(1, r.exit());
        assertEquals(List.of(), ran);
        assertTrue(r.err().contains("did not finish within 30s"), r.err());
        assertTrue(r.err().contains("floci aws restart"), r.err());
    }

    /** docker inspect reports a seccomp profile file inline, which docker run does not take back. */
    @Test
    void anInlineSeccompProfileFailsTheRestartBeforeTheStop() {
        DockerClient seccomp = new DockerClient() {
            @Override
            public Optional<RunSettings> inspectRunSettings(String name, int containerPort) {
                return Optional.of(new RunSettings("custom/emulator:7", 14566, "/tmp/state with spaces",
                        Map.of("FLOCI_SERVICES", "s3", "FLOCI_DOCKER_RESOURCE_NAMESPACE", "team"),
                        List.of("label=disable", "seccomp={\"defaultAction\":\"SCMP_ACT_ALLOW\"}"), "127.0.0.1"));
            }

            @Override
            public Optional<ContainerInfo> inspectContainer(String name) {
                return Optional.of(new ContainerInfo("abc", name, "floci/floci:0.9", "running", ""));
            }
        };
        List<String> ran = new ArrayList<>();

        Ran r = run(recordingRestart(seccomp, ran));

        assertEquals(2, r.exit());
        assertEquals(List.of(), ran);
        assertTrue(r.err().contains("was left unchanged"), r.err());
        assertTrue(r.err().contains("floci aws stop --remove"), r.err());
        for (String flag : List.of("--port 14566", "--image custom/emulator:7", "--persist '/tmp/state with spaces'",
                "--services s3", "--namespace team", "--bind 127.0.0.1", "--security-opt label=disable",
                "--security-opt 'seccomp=<file>'")) assertTrue(r.err().contains(flag), r.err());
        assertFalse(r.err().contains("SCMP_ACT_ALLOW"), r.err());
    }

    /**
     * A --persist value that cannot be used is a usage error (exit 2), and restart finds out before
     * it stops anything: here a relative path, which a remote daemon cannot resolve.
     */
    @Test
    void aPersistPathThatCannotBeUsedExitsTwoBeforeTheStop() {
        DockerClient.DockerHost remote = new DockerClient.DockerHost(DockerClient.Kind.TCP, null, "tcp://build-host:2375");
        DockerClient running = new DockerClient() {
            @Override
            public Optional<RunSettings> inspectRunSettings(String name, int containerPort) {
                // What the running container was started with: a relative data directory.
                return Optional.of(new RunSettings("floci/floci:0.9", 14566, "data", Map.of(), List.of(), null));
            }

            @Override
            public Optional<ContainerInfo> inspectContainer(String name) {
                return Optional.of(new ContainerInfo("abc", name, "floci/floci:0.9", "running", "14566->4566/tcp"));
            }
        };
        List<String> ran = new ArrayList<>();
        RestartCommand restart = new RestartCommand(ProductProfile.AWS, running) {
            @Override
            public StartCommand buildStartCommand() throws DockerException {
                StartCommand real = super.buildStartCommand();
                return new StartCommand(ProductProfile.AWS) {
                    @Override
                    public String restartValidationError() {
                        return real.restartValidationError();
                    }

                    @Override
                    public String persistPathError() {
                        return real.persistPathError(remote);
                    }

                    @Override
                    public String preparePersistDir() {
                        return real.preparePersistDir(remote);
                    }

                    @Override
                    public Integer call() {
                        ran.add("start");
                        return 0;
                    }
                };
            }

            @Override
            public StopCommand buildStopCommand() {
                return new StopCommand(ProductProfile.AWS) {
                    @Override
                    public Integer call() {
                        ran.add("stop");
                        return 0;
                    }
                };
            }
        };
        new CommandLine(restart)
                .setDefaultValueProvider(new ProfileDefaultValueProvider(new ProfileStore(tempDir)))
                .parseArgs();

        Ran r = run(restart);

        assertEquals(2, r.exit());
        assertEquals(List.of(), ran, "nothing was stopped or started");
        assertTrue(r.err().contains("--persist must be an absolute path on the daemon's machine"), r.err());
    }
}
