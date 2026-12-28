package io.floci.cli.commands;

import io.floci.cli.GlobalOptions;
import io.floci.cli.ProductProfile;
import io.floci.cli.config.ProfileDefaultValueProvider;
import io.floci.cli.config.ProfileNotFoundException;
import io.floci.cli.docker.DockerClient;
import io.floci.cli.docker.DockerException;
import io.floci.cli.output.OutputFormat;
import io.floci.cli.output.Printer;
import picocli.CommandLine.*;
import picocli.CommandLine.Model.CommandSpec;

import java.util.Optional;
import java.util.concurrent.Callable;

@Command(
        name = "restart",
        description = "Stop and restart the Floci AWS container",
        mixinStandardHelpOptions = true
)
public class RestartCommand implements Callable<Integer> {

    protected final ProductProfile profile;

    @Mixin
    protected GlobalOptions global;

    @Spec
    CommandSpec spec;

    public RestartCommand() {
        this(ProductProfile.AWS);
    }

    protected RestartCommand(ProductProfile profile) {
        this(profile, new DockerClient());
    }

    /** Test seam: {@code docker} answers the inspect that recovers the running instance's settings. */
    public RestartCommand(ProductProfile profile, DockerClient docker) {
        this.profile = profile;
        this.global = new GlobalOptions(profile);
        this.docker = docker;
    }

    private final DockerClient docker;

    @Override
    public Integer call() {
        Printer printer = global.printer();

        // Resolve the profile BEFORE stopping anything. A failure here must not leave the
        // container stopped, and the values must not be re-read from a file that could change
        // during the stop.
        StartCommand start;
        try {
            start = buildStartCommand();
        } catch (ProfileNotFoundException e) {
            // Gone or broken since the parse resolved it: nothing has been stopped yet, and the
            // exit code matches a bad --profile at parse time.
            printer.error(e.getMessage());
            return ExitCode.USAGE;
        } catch (DockerException e) {
            // The container may well be there with settings this restart could not read. Going
            // on would remove it and bring it back on the defaults, so stop here instead.
            printer.error("Could not read how container '" + global.container + "' was started, so it was left as it is: "
                    + e.getMessage()
                    + "\nCheck that Docker is responsive ('docker info'), then re-run '"
                    + profile.commandPrefix() + " restart" + global.instanceSelector() + "'.");
            return 1;
        }
        String invalid = start.restartValidationError();
        if (invalid != null) {
            printer.error(invalid);
            return 2;
        }
        String rejected = start.persistPathError();
        if (rejected != null) {
            printer.error(rejected);
            return ExitCode.USAGE;
        }
        String unwritable = start.preparePersistDir();
        if (unwritable != null) {
            printer.error(unwritable);
            return 1;
        }

        if (!containerExists()) {
            // Nothing to stop: start it, rather than failing on the stop.
            if (printer.format() == OutputFormat.text) {
                printer.println("Container '" + global.container + "' not found; starting it.");
            }
            return start.call();
        }

        int stopResult = buildStopCommand().call();
        if (stopResult != 0) return stopResult;

        // Capture before start mutates its endpoint while waiting. This command stands alone,
        // even if the profile is edited or deleted after the failed restart.
        String recovery = start.recoveryCommand();
        int result = start.call();
        if (result != 0) {
            printer.error(recoveryMessage(recovery));
        }
        return result;
    }

    /**
     * The {@code stop} this restart runs. It removes the container: {@code docker stop} returns
     * once the container has exited, and removing it releases its port bindings, so the start
     * that follows needs neither a pause nor a second inspect-and-remove of its own.
     */
    public StopCommand buildStopCommand() {
        StopCommand stop = new StopCommand(profile, docker);
        stop.global = global;
        // The start that follows reports the restart; one structured document, not two.
        stop.embedded = true;
        stop.remove = true;
        stop.timeout = 10;
        return stop;
    }

    /**
     * The {@code start} this restart will run. Picocli never parses this instance, so the profile
     * has to be applied by hand, and copying fields out of the Profile bean is not good enough:
     * values reach a real {@code start} through picocli, which interpolates {@code ${env:HOME}}
     * and friends. Going through {@link StartCommand#resolvedFor} keeps the two paths on the same
     * provider, the same precedence and the same interpolation, so one profile cannot mean one
     * directory on {@code start} and a different one on {@code restart}.
     */
    public StartCommand buildStartCommand() throws DockerException {
        // The outer parse's provider: its memoized profile is the snapshot the globals below were
        // resolved from, so the start settings cannot come from a newer version of the file.
        ProfileDefaultValueProvider provider = ProfileDefaultValueProvider.of(spec);
        StartCommand start;
        if (global.profile != null) {
            start = StartCommand.resolvedFor(profile, provider, global.profile, docker);
            // A profile that names no security options or address keeps the running instance's,
            // rather than silently dropping them or publishing a loopback-only instance on every
            // interface.
            runningSettings().ifPresent(run -> {
                if (start.bind == null) start.bind = run.bind();
                if (start.securityOpts.isEmpty()) start.securityOpts = run.securityOpts();
            });
        } else {
            // The container is the whole record of how it was started, flags included, so the
            // default profile only decides when there is no container to read.
            Optional<DockerClient.RunSettings> running = runningSettings();
            start = running.isPresent() ? new StartCommand(profile, docker)
                    : StartCommand.resolvedForDefault(profile, provider, global.container, docker);
            running.ifPresent(run -> carryOver(start, run));
        }

        // The real invocation's globals win: they already carry the profile plus any flag the
        // user passed, resolved once by the outer parse.
        start.global = global;
        start.pull = "missing";
        start.detach = false;
        return start;
    }

    private Optional<DockerClient.RunSettings> runningSettings() throws DockerException {
        return docker.inspectRunSettings(global.container, profile.defaultPort());
    }

    // Without a profile, the running container is the only record of how it was started: its
    // port, image, data directory and services come back from it, or a restart would quietly
    // move the instance to the default port and drop its state. Read before the stop, which
    // removes the container. Only a container that does not exist (an empty result) means
    // "start with the defaults"; a failed read is thrown, so the caller can stop before the stop.
    private void carryOver(StartCommand start, DockerClient.RunSettings run) {
        if (run.hostPort() != null) start.port = run.hostPort();
        start.bind = run.bind();
        if (run.image() != null) start.image = run.image();
        if (run.persistSource() != null) start.persistDir = run.persistSource();
        String services = run.env().get(profile.envVar("SERVICES"));
        if (services != null) start.services = services;
        String namespace = run.env().get(profile.envVar("DOCKER_RESOURCE_NAMESPACE"));
        if (namespace != null) start.namespace = namespace;
        start.securityOpts = run.securityOpts();
    }

    // A new container that is up but has not answered yet cannot be started again: start refuses a
    // running container. So the retry command is only for a container that did not come up.
    private String recoveryMessage(String recovery) {
        boolean running;
        try {
            running = docker.inspectContainer(global.container)
                    .filter(info -> "running".equals(info.state())).isPresent();
        } catch (DockerException e) {
            running = false;
        }
        if (running) {
            String prefix = profile.explicitCommandPrefix();
            String selector = global.instanceSelector();
            // By now this is the endpoint start waited on, with the port it bound.
            String wait = global.typed("--endpoint") && !selector.contains(" --endpoint ")
                    ? selector + " --endpoint " + GlobalOptions.shellWord(global.endpoint)
                    : selector;
            return "The new container is running but did not become ready.\n"
                    + "Check it with '" + prefix + " logs" + selector + "', then run '"
                    + prefix + " wait" + wait + "' to wait again.";
        }
        return "Restart did not finish after the old container was removed.\n"
                + "To retry with the same settings, run:\n" + recovery;
    }

    private boolean containerExists() {
        try {
            return docker.inspectContainer(global.container).isPresent();
        } catch (DockerException e) {
            return true; // let stop report the docker problem
        }
    }
}
