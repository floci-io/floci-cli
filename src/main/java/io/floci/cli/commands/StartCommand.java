package io.floci.cli.commands;

import io.floci.cli.GlobalOptions;
import io.floci.cli.ProductProfile;
import io.floci.cli.config.ProfileDefaultValueProvider;
import io.floci.cli.config.ProfileDefaults;
import io.floci.cli.docker.DockerClient;
import io.floci.cli.docker.DockerException;
import io.floci.cli.doctor.CheckResult;
import io.floci.cli.doctor.CheckStatus;
import io.floci.cli.doctor.checks.DockerSocketCheck;
import io.floci.cli.doctor.checks.PortAvailableCheck;
import io.floci.cli.output.Ansi;
import io.floci.cli.output.OutputFormat;
import io.floci.cli.output.Printer;
import picocli.CommandLine;
import picocli.CommandLine.*;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import java.util.regex.Pattern;

@Command(
        name = "start",
        description = "Start the Floci AWS emulator container",
        mixinStandardHelpOptions = true
)
public class StartCommand implements Callable<Integer> {

    protected final ProductProfile profile;

    @Mixin
    protected GlobalOptions global;

    private final DockerClient docker;

    public StartCommand() {
        this(ProductProfile.AWS);
    }

    protected StartCommand(ProductProfile profile) {
        this(profile, new DockerClient());
    }

    /** Test seam: {@code docker} answers every docker call this start makes. */
    public StartCommand(ProductProfile profile, DockerClient docker) {
        this.docker = docker;
        this.profile = profile;
        this.global = new GlobalOptions(profile);
        this.port = profile.defaultPort();
        this.image = profile.defaultImageRef();
    }

    @Option(names = {"--port"}, description = "Host port to bind (default: ${DEFAULT-VALUE})", paramLabel = "<port>")
    int port;

    @Option(names = {"--persist"}, description = "Host directory for persistent state", paramLabel = "<dir>")
    String persistDir;

    @Option(names = {"--services"}, description = "Comma-separated list of services to enable", paramLabel = "<csv>")
    String services;

    @Option(names = {"--detach"}, description = "Return immediately without waiting for readiness")
    boolean detach;

    @Option(names = {"--image"}, description = "Image reference to use (default: ${DEFAULT-VALUE})", paramLabel = "<ref>")
    String image;

    @Option(names = {"--namespace"}, description = "Docker resource namespace for the containers this instance launches (default: derived from --container; none for the default container)", paramLabel = "<name>")
    String namespace;

    // Docker's own name rule: the emulators put the namespace inside child container names.
    private static final Pattern NAMESPACE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]*");

    @Option(names = {"--security-opt"}, description = "Docker security option for the emulator container, repeatable (label=disable lets it reach the Docker socket on SELinux hosts)", paramLabel = "<opt>",
            split = ProfileDefaults.LIST_SEPARATOR, hideParamSyntax = true)
    List<String> securityOpts = List.of();

    @Option(names = {"--bind"}, description = "Host address to publish the API port on, such as 127.0.0.1, and on AWS the web console too (default: every interface). An address other than 127.0.0.1 or 0.0.0.0 also needs --endpoint", paramLabel = "<address>")
    String bind;

    @Option(names = {"--pull"}, description = "Image pull policy: always, missing, never", defaultValue = "missing", paramLabel = "always|missing|never")
    String pull;

    /**
     * A {@code StartCommand} with {@code profileName} applied by exactly the machinery a real
     * {@code start} invocation uses: same provider, same precedence, same {@code ${...}}
     * interpolation. Anything that needs to know what a profile would start with must go through
     * here rather than reading the {@link io.floci.cli.config.Profile} bean, or it silently
     * disagrees with {@code start} on any interpolated value.
     *
     * <p>Pass the provider the outer parse used ({@link ProfileDefaultValueProvider#of}): it
     * memoizes the profile it resolved, so this applies that same snapshot instead of reading the
     * file again, and a caller can read the snapshot back through
     * {@link ProfileDefaultValueProvider#resolved()}.
     */
    public static StartCommand resolvedFor(ProductProfile product,
                                           ProfileDefaultValueProvider provider,
                                           String profileName) {
        return resolvedFor(product, provider, profileName, new DockerClient());
    }

    /** Reuse the caller's Docker client when a restart starts the resolved instance. */
    public static StartCommand resolvedFor(ProductProfile product,
                                           ProfileDefaultValueProvider provider,
                                           String profileName, DockerClient docker) {
        return parsed(product, provider, docker, "--profile", profileName);
    }

    /**
     * {@link #resolvedFor} without a {@code --profile}: the product's default profile, if there is
     * one, applied the way {@code start --container <container>} would.
     */
    public static StartCommand resolvedForDefault(ProductProfile product,
                                                  ProfileDefaultValueProvider provider,
                                                  String container, DockerClient docker) {
        return parsed(product, provider, docker, "--container", container);
    }

    private static StartCommand parsed(ProductProfile product, ProfileDefaultValueProvider provider,
                                       DockerClient docker, String... args) {
        StartCommand start = new StartCommand(product, docker);
        new CommandLine(start)
                .setCaseInsensitiveEnumValuesAllowed(true)
                .setDefaultValueProvider(provider)
                .parseArgs(args);
        return start;
    }

    // The rest of what was typed, so a retried start is the same start. Empty for a start built by
    // restart, which was never parsed.
    private String typedStartFlags() {
        StringBuilder flags = new StringBuilder();
        if (global.typed("--port")) flags.append(" --port ").append(port);
        if (global.typed("--image")) flags.append(" --image ").append(GlobalOptions.shellWord(image));
        if (global.typed("--persist")) flags.append(" --persist ").append(GlobalOptions.shellWord(persistDir));
        if (global.typed("--services")) flags.append(" --services ").append(GlobalOptions.shellWord(services));
        if (global.typed("--namespace")) flags.append(" --namespace ").append(GlobalOptions.shellWord(namespace));
        if (global.typed("--security-opt")) securityOpts.forEach(opt -> flags.append(" --security-opt ").append(GlobalOptions.shellWord(opt)));
        if (global.typed("--bind")) flags.append(" --bind ").append(GlobalOptions.shellWord(bind));
        return flags.toString();
    }

    /** A self-contained POSIX command that recovers the resolved settings after a failed restart. */
    public String recoveryCommand() {
        return recoveryCommand(securityOpts);
    }

    private String recoveryCommand(List<String> options) {
        StringBuilder command = new StringBuilder(profile.explicitCommandPrefix()).append(" start");
        command.append(" --container ").append(GlobalOptions.shellWord(global.container));
        command.append(" --port ").append(port);
        command.append(" --image ").append(GlobalOptions.shellWord(image));
        // --port already moves the default endpoint, so only a different one is worth naming.
        if (!profile.defaultEndpoint().equals(global.endpoint)) {
            command.append(" --endpoint ").append(GlobalOptions.shellWord(global.endpoint));
        }
        // Resolved, so the retry mounts the same directory from wherever it is run.
        if (persistDir != null && !persistDir.isBlank()) {
            command.append(" --persist ").append(GlobalOptions.shellWord(bindSource(docker.daemonHost())));
        }
        if (services != null) command.append(" --services ").append(GlobalOptions.shellWord(services));
        if (namespace != null) command.append(" --namespace ").append(GlobalOptions.shellWord(namespace));
        options.forEach(opt -> command.append(" --security-opt ").append(GlobalOptions.shellWord(opt)));
        if (bind != null) command.append(" --bind ").append(GlobalOptions.shellWord(bind));
        return command.toString();
    }

    /** What a profile-resolved instance would start with. Read by {@code config show}. */
    public String image() { return image; }

    public int port() { return port; }

    public String persistDir() { return persistDir; }

    public String services() { return services; }

    public String bind() { return bind; }

    public List<String> securityOpts() { return List.copyOf(securityOpts); }

    /**
     * The resource namespace this instance passes to the emulator, which scopes the child
     * containers and volumes it launches (Lambda, ECS, Cloud Run, Service Bus, ...) and its
     * startup orphan sweeps. Without it two instances of one emulator remove each other's
     * children. An explicit {@code --namespace} wins; otherwise it is derived from the container
     * ({@link ProductProfile#resourceNamespace(String)}).
     */
    /**
     * Why these settings cannot start, or {@code null}. Checked before anything touches Docker,
     * and by {@code restart} before it stops the running container, so a bad profile value never
     * leaves an instance stopped.
     */
    public String validationError() {
        return validationError(false);
    }

    /** Validation with a recovery command built from this resolved restart snapshot. */
    public String restartValidationError() {
        return validationError(true);
    }

    private String validationError(boolean restart) {
        if (namespace != null && !namespace.isBlank() && !NAMESPACE.matcher(namespace).matches()) {
            return "Invalid namespace '" + namespace + "'.\nUse letters, digits, '_', '.' and '-', starting with a letter or digit.";
        }
        if (port < 1 || port > 65535) {
            return "--port must be between 1 and 65535, but was " + port + ".\nPick a free port, for example "
                    + (profile.defaultPort() + 10000) + ".";
        }
        if (pull == null || !PULL_POLICIES.contains(pull.toLowerCase(Locale.ROOT))) {
            // Anything else used to fall through to a pull, so a typo silently meant "always".
            return "Invalid --pull '" + pull + "'.\nUse always, missing or never.";
        }
        String invalidSecurityOpt = securityOptError(securityOpts);
        if (invalidSecurityOpt != null) return invalidSecurityOpt;
        // A blank one too: '--bind "$ADDR"' with ADDR unset must not mean every interface.
        if (bind != null && bindHost() == null) {
            return "Invalid --bind '" + bind + "'.\nPass one IP address, such as 127.0.0.1, or leave --bind out to publish on every interface.";
        }
        // Inspect returns file contents, not a reusable filename. Never stop before the user fixes it.
        if (securityOpts.stream().anyMatch(StartCommand::inlineSeccomp)) {
            if (restart) {
                // Recovery resolves the persist source, so reject unusable paths before formatting it.
                String invalidPath = persistPathError();
                if (invalidPath != null) return invalidPath;
                List<String> corrected = securityOpts.stream()
                        .map(option -> inlineSeccomp(option) ? "seccomp=<file>" : option).toList();
                return "The container was left unchanged: its seccomp profile was reported inline.\n"
                        + "Replace <file> with the original profile path before recreating it. Run '"
                        + profile.explicitCommandPrefix() + " stop --remove --container "
                        + GlobalOptions.shellWord(global.container) + "', then:\n" + recoveryCommand(corrected);
            }
            String prefix = profile.explicitCommandPrefix();
            return "--security-opt seccomp= takes the path of a profile file, not the profile itself.\n"
                    + "Run '" + prefix + " start" + global.instanceSelector() + " --security-opt seccomp=<file>', after '"
                    + prefix + " stop" + global.instanceSelector() + " --remove' if the container exists.";
        }
        return null;
    }

    /** Why {@code options} are not {@code --security-opt} values, or {@code null}. */
    public static String securityOptError(List<String> options) {
        for (String option : options) {
            int equals = option.indexOf('=');
            int colon = option.indexOf(':');
            int separator = equals < 0 ? colon : colon < 0 ? equals : Math.min(equals, colon);
            if (option.isBlank() || (!"no-new-privileges".equals(option) && separator <= 0)) {
                return "Invalid --security-opt value.\nUse name=value, name:value, or no-new-privileges.";
            }
        }
        return null;
    }

    private static boolean inlineSeccomp(String option) {
        return option.startsWith("seccomp={") || option.startsWith("seccomp:{");
    }

    private static final List<String> PULL_POLICIES = List.of("always", "missing", "never");

    /**
     * {@code --bind} parsed (never looked up) and written the one way start passes it on: IPv4
     * dotted, IPv6 in full (0:0:0:0:0:0:0:1), so docker and podman only ever see a form they read,
     * whatever spelling the JDK accepted. Null when it is not one IP address, for an IPv6 zone,
     * which docker refuses, and for IPv4 not typed dotted (Java also reads 127.1 and ::ffff:1.2.3.4).
     */
    private String bindHost() {
        try {
            InetAddress address = InetAddress.ofLiteral(bind);
            String host = address.getHostAddress();
            return host.contains("%") || address instanceof Inet4Address && !host.equals(bind) ? null : host;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * {@code persistDir} as an absolute, normalized path. Docker reads a bind source without a
     * leading slash as a named volume, so {@code --persist ./data} would otherwise keep the state
     * in an anonymous Docker volume instead of the directory the user named.
     */
    public String persistPath() {
        return Path.of(persistDir).toAbsolutePath().normalize().toString();
    }

    // Absolute on the daemon's machine, whichever system that is: a leading slash, a drive
    // letter with a separator, or a UNC share.
    // Not decided by this machine's Path rules, which know only its own file system.
    private static final Pattern REMOTE_ABSOLUTE = Pattern.compile("^(/|[A-Za-z]:[\\\\/]|\\\\\\\\)");

    /**
     * The bind source handed to a daemon reached through {@code daemon}. A remote daemon gets
     * {@code persistDir} exactly as given: the path names a directory on its machine, and
     * resolving it here would apply this machine's rules to it (a Windows CLI turns
     * {@code /srv/data} into a drive path). Only a local daemon gets {@link #persistPath()}.
     */
    public String bindSource(DockerClient.DockerHost daemon) {
        return daemon.kind() == DockerClient.Kind.TCP ? persistDir : persistPath();
    }

    /**
     * Creates the state directory, returning why it could not be created, or {@code null}. Done by
     * the CLI rather than docker: a bind source docker creates is owned by root on Linux, and the
     * emulator then cannot write to it. Restart calls this before it stops anything, so a
     * directory that cannot be created leaves the running instance alone.
     *
     * <p>An existing directory is accepted as it is, with no write check: the emulator runs as its
     * own user (uid 1001) and the AWS image re-owns its data directory at startup, so whether the
     * CLI's user can write there says nothing about whether the emulator can. The emulator reports
     * a directory it cannot write to itself.
     */
    public String preparePersistDir() {
        // The daemon docker resolved, so a remote context counts as remote here too.
        return preparePersistDir(docker.daemonHost());
    }

    /**
     * Why the {@code --persist} value cannot be used at all, or {@code null}. This is about the
     * value, not about the file system: a path this machine cannot parse, or a relative one for
     * a remote daemon. Callers report it as a usage error (exit 2); a directory that is fine as a
     * value but cannot be created is {@link #preparePersistDir}'s to report (exit 1).
     */
    public String persistPathError(DockerClient.DockerHost daemon) {
        if (persistDir == null || persistDir.isBlank()) return null;
        // A remote daemon reads the bind source on its own machine, where this CLI can neither
        // create nor check it; it is passed on untouched (bindSource), so nothing here can fail
        // on it later either. It does have to be absolute: there is no working directory to
        // resolve it against over there, and docker reads a bare name as a named volume.
        if (daemon.kind() == DockerClient.Kind.TCP) {
            return REMOTE_ABSOLUTE.matcher(persistDir).find() ? null
                    : "With a remote Docker daemon, --persist must be an absolute path on the daemon's machine, but was '"
                            + persistDir + "'.\nPass an absolute path, for example /srv/floci-data.";
        }
        try {
            Path.of(persistPath());
            return null;
        } catch (InvalidPathException e) {
            // Names persistDir as given: resolving it is what failed.
            return "Invalid persist directory '" + persistDir + "': " + e.getReason()
                    + ".\nPass a --persist path that is valid on this system.";
        }
    }

    /** {@link #persistPathError(DockerClient.DockerHost)} for the daemon docker resolved. */
    public String persistPathError() {
        return persistPathError(docker.daemonHost());
    }

    /** {@link #preparePersistDir()} for a daemon reached through {@code daemon}; the test seam. */
    public String preparePersistDir(DockerClient.DockerHost daemon) {
        if (persistDir == null || persistDir.isBlank()) return null;
        String rejected = persistPathError(daemon);
        if (rejected != null) return rejected;
        // A remote daemon creates the directory on its own machine.
        if (daemon.kind() == DockerClient.Kind.TCP) return null;
        Path path = Path.of(persistPath());
        try {
            Files.createDirectories(path);
            return null;
        } catch (Exception e) {
            return "Could not create the persist directory " + path + ": " + e.getMessage()
                    + "\nPass a --persist directory you can write to.";
        }
    }

    public String resourceNamespace() {
        return resourceNamespaceFor(global.container);
    }

    /** {@link #resourceNamespace()} for an instance in {@code container}, which a flag may have overridden. */
    public String resourceNamespaceFor(String container) {
        if (namespace != null && !namespace.isBlank()) return namespace;
        return profile.resourceNamespace(container);
    }

    /**
     * The {@code docker run} arguments this invocation would use. Extracted from {@link #call()}
     * as a test seam so the persistence mount can be pinned without starting a container;
     * {@code socketArgs} is a parameter because {@link DockerClient#dockerSocketRunArgs()} reads
     * the ambient {@code DOCKER_HOST} and so differs per machine.
     */
    public List<String> dockerRunArgs(List<String> socketArgs) {
        return dockerRunArgs(socketArgs, LOCAL_DAEMON);
    }

    private static final DockerClient.DockerHost LOCAL_DAEMON =
            new DockerClient.DockerHost(DockerClient.Kind.UNIX, null, null);

    /** {@link #dockerRunArgs(List)} for a daemon reached through {@code daemon}, which decides the bind source. */
    public List<String> dockerRunArgs(List<String> socketArgs, DockerClient.DockerHost daemon) {
        List<String> args = new ArrayList<>();
        args.addAll(List.of("-d", "--name", global.container));
        String published = port + ":" + profile.defaultPort();
        if (bind == null) {
            args.addAll(List.of("-p", published));
        } else {
            // docker takes an IPv6 host address in brackets. The label is what restart reads back:
            // the addresses a runtime reports also hold its own defaults (Podman's 0.0.0.0).
            String host = bindHost();
            args.addAll(List.of("-p", (host.contains(":") ? "[" + host + "]" : host) + ":" + published,
                    "--label", DockerClient.BIND_LABEL + "=" + host));
        }
        args.addAll(socketArgs);
        securityOpts.forEach(opt -> args.addAll(List.of("--security-opt", opt)));
        if (persistDir != null && !persistDir.isBlank()) {
            args.addAll(List.of("-v", bindSource(daemon) + ":/app/data"));
            // The server defaults to in-memory storage; enable persistent mode so
            // state is actually written to the mounted directory and survives restarts.
            args.addAll(List.of("-e", profile.envVar("STORAGE_MODE") + "=persistent"));
        }
        if (services != null && !services.isBlank()) {
            args.addAll(List.of("-e", profile.envVar("SERVICES") + "=" + services));
        }
        // URLs the emulator hands back (SQS QueueUrl, presigned URLs, the OCI invoke endpoint)
        // are built from its base URL, which defaults to localhost and the product port. On any
        // other host port they would point at whichever instance owns the default one; the host
        // comes from the endpoint, so a remote Docker host is named too.
        if (port != profile.defaultPort()) {
            args.addAll(List.of("-e", profile.envVar("BASE_URL") + "=" + withPort(global.endpoint, port)));
        }
        // The AWS emulator publishes its unauthenticated web console itself, on every interface
        // unless told an address, so it follows the API port.
        if (bind != null && "aws".equals(profile.name())) {
            args.addAll(List.of("-e", profile.envVar("SERVICES_UI_BIND_ADDRESS") + "=" + bindHost()));
        }
        String ns = resourceNamespace();
        if (ns != null) {
            args.addAll(List.of("-e", profile.envVar("DOCKER_RESOURCE_NAMESPACE") + "=" + ns));
        }
        new TreeMap<>(profile.startEnv()).forEach((suffix, value) ->
                args.addAll(List.of("-e", profile.envVar(suffix) + "=" + value)));
        args.add(image);
        return args;
    }

    // DockerClient reports a missing binary as "docker binary not found"; on Windows the JDK says
    // "Cannot run program" instead.
    static boolean dockerMissing(DockerException e) {
        String message = e.getMessage() == null ? "" : e.getMessage();
        return message.contains("docker binary not found") || message.contains("Cannot run program");
    }

    /** {@code endpoint} with its port replaced, or a localhost URL if it cannot be parsed. */
    public static String withPort(String endpoint, int port) {
        try {
            URI uri = URI.create(endpoint);
            if (uri.getHost() == null) return "http://localhost:" + port;
            // Raw components: the decoding getters would turn ?token=a%26b into ?token=a&b.
            StringBuilder url = new StringBuilder(uri.getScheme()).append("://");
            if (uri.getRawUserInfo() != null) url.append(uri.getRawUserInfo()).append('@');
            url.append(uri.getHost()).append(':').append(port); // getHost keeps IPv6 brackets
            if (uri.getRawPath() != null) url.append(uri.getRawPath());
            if (uri.getRawQuery() != null) url.append('?').append(uri.getRawQuery());
            if (uri.getRawFragment() != null) url.append('#').append(uri.getRawFragment());
            return url.toString();
        } catch (Exception e) {
            return "http://localhost:" + port;
        }
    }

    @Override
    public Integer call() {
        Printer printer = global.printer();
        // Structured output is one document on stdout: the progress lines a person reads are
        // left out, and docker's own pull progress goes to stderr.
        boolean structured = printer.format() != OutputFormat.text;
        Consumer<String> progress = structured ? line -> { } : printer::println;

        String invalid = validationError();
        if (invalid != null) {
            printer.error(invalid);
            return 2;
        }

        // Asked once: the persist directory, the port probe and the bind source all turn on
        // whether the daemon docker will talk to is on this machine.
        DockerClient.DockerHost daemon = docker.daemonHost();

        String rejected = persistPathError(daemon);
        if (rejected != null) {
            printer.error(rejected);
            return ExitCode.USAGE;
        }
        String unwritable = preparePersistDir(daemon);
        if (unwritable != null) {
            printer.error(unwritable);
            return 1;
        }

        // Check if container already exists. This is also the first docker call, so a missing
        // binary shows up here, without a separate `docker --version` probe on every start.
        try {
            Optional<DockerClient.ContainerInfo> existing = docker.inspectContainer(global.container);
            if (existing.isPresent()) {
                String state = existing.get().state();
                if ("running".equals(state)) {
                    printer.error("Container '" + global.container + "' is already running.\nRun '" + profile.commandPrefix() + " stop" + global.instanceSelector() + "' first or pass --container <name> to use a different name.");
                    return 1;
                }
                // Remove stopped container so we can start fresh
                progress.accept(Ansi.gray("Removing stopped container '" + global.container + "'..."));
                docker.removeContainer(global.container);
            }
        } catch (DockerException e) {
            if (dockerMissing(e)) {
                printer.error("docker binary not found in PATH.\nInstall Docker Desktop from https://docs.docker.com/get-docker/");
                return 1;
            }
            // The socket guidance, when there is any, is the next step; otherwise the general one.
            String guidance = socketGuidance(daemon);
            printer.error("Failed to inspect container: " + (guidance.isEmpty()
                    ? e.withNextStep(DockerClient.CHECK_DOCKER)
                    : e.getMessage().strip() + guidance));
            return 1;
        }

        // Checked here rather than left to 'docker run', whose bind error names neither the port
        // flag nor how to find what holds the port. A remote daemon publishes on another machine,
        // so a local probe would say nothing about it.
        if (probesPortLocally(daemon, port) && !(bind == null ? PortAvailableCheck.isPortFree(port)
                : PortAvailableCheck.isPortFree(InetAddress.ofLiteral(bind), port))) {
            printer.error("Port " + port + " is already in use by another process.\n"
                    + "Run 'lsof -i :" + port + "' to find it, or pass --port <other> to use a different port.");
            return 1;
        }

        // Pull image if needed
        try {
            progress.accept(Ansi.gray("Checking image " + image + " (policy: " + pull + ")..."));
            if (structured) {
                docker.pull(image, pull, System.err);
            } else {
                docker.pull(image, pull);
            }
        } catch (DockerException e) {
            printer.error("Failed to pull image: " + e.getMessage() + "\nRun '" + profile.commandPrefix() + " start --pull never" + global.instanceSelector() + typedStartFlags() + "' to skip pulling.");
            return 1;
        }

        List<String> args = dockerRunArgs(socketRunArgs(docker, daemon, printer), daemon);

        String id;
        try {
            progress.accept("Starting " + Ansi.gold(profile.displayName()) + " container...");
            id = docker.startContainer(args);
            progress.accept(Ansi.green("Container started") + " (" + id.substring(0, Math.min(12, id.length())) + ")");
        } catch (DockerException e) {
            // withNextStep, not the two-argument error: docker's own output is often several
            // lines, which must not be taken for a next step.
            printer.error("Failed to start container: " + e.withNextStep(
                    "Run '" + profile.commandPrefix() + " doctor" + global.instanceSelector() + "' to check Docker, the image and the port."));
            return 1;
        }

        // The endpoint of the port actually bound, keeping whatever host the endpoint already
        // names — a profile or --endpoint may well point somewhere else.
        String endpoint = withPort(global.endpoint, port);

        if (detach) {
            progress.accept(Ansi.gray("Detached. Run '" + profile.commandPrefix() + " wait" + global.instanceSelector() + "' to poll for readiness."));
            if (structured) printer.structured(result(id, endpoint, null));
            return 0;
        }

        global.endpoint = endpoint;

        // Wait for readiness
        progress.accept(Ansi.gray("Waiting for " + profile.displayName() + " to be ready..."));
        WaitCommand wait = new WaitCommand(profile);
        wait.global = global;
        wait.knownEndpoint = endpoint;
        wait.timeout = readinessTimeout();
        wait.embedded = true;
        int exit = wait.call();
        if (structured) printer.structured(result(id, endpoint, exit == 0));
        return exit;
    }

    private String readinessTimeout = "30s";

    /** How long start waits for the emulator to answer. A seam: tests do not wait half a minute. */
    protected String readinessTimeout() {
        return readinessTimeout;
    }

    /** Test seam for a start built by {@code restart}, which cannot be subclassed from outside. */
    public void readinessTimeout(String timeout) {
        this.readinessTimeout = timeout;
    }

    // What -o json/yaml reports for a start: 'ready' is left out when --detach did not wait for it.
    private Map<String, Object> result(String id, String endpoint, Boolean ready) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("container", global.container);
        result.put("id", id);
        result.put("image", image);
        result.put("endpoint", endpoint);
        result.put("state", stateNow());
        if (ready != null) result.put("ready", ready);
        return result;
    }

    // Read back, not assumed: a container that crashed while start waited for it has exited, and
    // a script must not be told it is running. "unknown" when docker cannot say.
    private String stateNow() {
        try {
            return docker.inspectContainer(global.container).map(DockerClient.ContainerInfo::state).orElse("removed");
        } catch (DockerException e) {
            return "unknown";
        }
    }

    /**
     * The socket mount for this start: the daemon's own socket inside a {@code podman machine} VM
     * when there is one ({@link DockerClient#podmanMachineSocket}), else the path the environment
     * resolves. When podman cannot say where its socket is, the environment's path is still used,
     * with a warning: it may work (podman's mac helper links {@code /var/run/docker.sock} to the
     * rootful socket), and the user has a way to name the right one.
     */
    public static List<String> socketRunArgs(DockerClient docker, DockerClient.DockerHost daemon, Printer printer) {
        try {
            Optional<String> vmSocket = docker.podmanMachineSocket(daemon);
            if (vmSocket.isPresent()) return DockerClient.socketMountArgs(vmSocket.get());
        } catch (DockerException e) {
            printer.warn("The Docker daemon is a Podman machine, but podman could not report its socket inside the VM: "
                    + e.getMessage().strip() + "\nIf Docker-backed services fail, set DOCKER_SOCK to the daemon's socket"
                    + " inside the VM (/run/podman/podman.sock for a rootful machine,"
                    + " /run/user/<uid>/podman/podman.sock for a rootless one) and re-run the command.");
        }
        return DockerClient.dockerSocketRunArgs();
    }

    /**
     * Whether a busy local {@code port} would stop this start. Not for a remote daemon, which
     * publishes the port on its own machine, and not for a number that is no port at all:
     * docker reports that one, and a socket cannot be opened on it to probe.
     */
    public static boolean probesPortLocally(DockerClient.DockerHost daemon, int port) {
        return daemon.kind() != DockerClient.Kind.TCP && port >= 1 && port <= 65535;
    }

    /**
     * What to do when {@code daemon} is unreachable because its local socket is missing, or
     * nothing: docker's own error ("Cannot connect to the Docker daemon") does not say.
     */
    public static String socketGuidance(DockerClient.DockerHost daemon) {
        CheckResult socket = DockerSocketCheck.check(daemon);
        return socket.status() == CheckStatus.fail
                ? "\n" + socket.message() + ".\n" + socket.fix() + ", then re-run the command."
                : "";
    }
}
