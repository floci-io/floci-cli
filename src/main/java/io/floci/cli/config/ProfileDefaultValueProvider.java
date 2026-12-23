package io.floci.cli.config;

import io.floci.cli.GlobalOptions;
import io.floci.cli.output.Ansi;
import io.floci.cli.output.OutputFormat;
import io.floci.cli.util.Causes;
import picocli.CommandLine;
import picocli.CommandLine.IDefaultValueProvider;
import picocli.CommandLine.Model.ArgSpec;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Model.OptionSpec;

import java.io.IOException;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Applies a named config profile as the default value of every option it covers.
 *
 * Registered once on the root {@code CommandLine}; picocli propagates it to the whole subcommand
 * hierarchy. Picocli consults a default-value provider only for options that were NOT matched on
 * the command line, and only after the command's own arguments have been processed — which gives
 * the precedence this CLI documents, for free:
 *
 * <pre>CLI flag &gt; --profile &gt; environment variable &gt; default profile &gt; product default</pre>
 *
 * The environment variable and product default live in the {@code GlobalOptions} field initial
 * values, which picocli keeps whenever this provider returns {@code null}.
 *
 * <p>Without {@code --profile}, the product's {@link io.floci.cli.ProductProfile#defaultProfile()
 * default profile} is applied if it exists. Nobody asked for it on this run, so it yields to the
 * environment, and when another container is selected it withholds the settings that belong to its
 * own instance.
 */
public class ProfileDefaultValueProvider implements IDefaultValueProvider {

    private final ProfileStore store;

    // Resolved once per name: the provider is called for every unmatched argument, including
    // the positionals and the parent commands, which carry no --profile of their own.
    private String resolvedName;
    private Profile resolved;

    // Names of default profiles found missing, so their absence is part of the same snapshot.
    private final Set<String> absent = new HashSet<>();

    // What the last parse applied: 'resolved', less anything a default profile withheld.
    private Profile applied;

    public ProfileDefaultValueProvider(ProfileStore store) {
        this.store = store;
    }

    /**
     * The provider {@code FlociCli.buildCommandLine} registered, as picocli propagated it to
     * {@code spec}'s command. A command that reads a profile back after parsing goes through here,
     * so it reuses the store the CLI was built with and the snapshot the parse already took, never a
     * second read of the file. A command built by hand, outside that wiring, gets a fresh provider
     * over the default store.
     */
    public static ProfileDefaultValueProvider of(CommandSpec spec) {
        if (spec != null && spec.commandLine() != null
                && spec.commandLine().getDefaultValueProvider() instanceof ProfileDefaultValueProvider provider) {
            return provider;
        }
        return new ProfileDefaultValueProvider(new ProfileStore());
    }

    /** The store profiles are read from. */
    public ProfileStore store() {
        return store;
    }

    /**
     * The profile the last parse applied, if any: the one {@code --profile} named, or the
     * product's default profile without what it withheld. Reading it costs nothing
     * and, crucially, costs no second read of the file: a caller that needs both which keys the
     * profile declares and what they expand to gets both from one snapshot.
     */
    public Optional<Profile> resolved() {
        return Optional.ofNullable(applied);
    }

    @Override
    public String defaultValue(ArgSpec arg) {
        // Positional parameters reach the provider too; only options map to profile fields.
        if (!(arg instanceof OptionSpec option)) return null;

        CommandSpec command = arg.command();
        // Group commands, the root, and `update` carry no GlobalOptions mixin.
        OptionSpec profileOption = command.findOption("--profile");
        if (profileOption == null || !command.mixins().containsKey("global")) return null;
        GlobalOptions global = (GlobalOptions) command.mixins().get("global").userObject();
        String name = profileOption.getValue();
        boolean isDefault = name == null;
        if (isDefault) {
            if (!global.usesDefaultProfile()) return null;
            name = global.product.defaultProfile();
        }

        // Help renders ${DEFAULT-VALUE} through this provider, so a good profile's values show up
        // in `--help`. A bad one must not stop `floci start --profile typo --help` from printing
        // its usage, so only then is the failure swallowed.
        Profile profile;
        try {
            profile = isDefault ? resolveDefault(name, command.commandLine()) : resolve(name, command.commandLine());
        } catch (ProfileNotFoundException e) {
            if (helpRequested(command)) return null;
            throw e;
        }
        if (profile != null && isDefault && selectsAnotherContainer(command, global, profile)) {
            profile = profile.withoutInstanceSettings();
        }
        applied = profile;
        if (profile == null) return null;
        if (isDefault) global.defaultProfileApplies();
        for (String optionName : option.names()) {
            if (isDefault && global.setByEnvironment(optionName)) return null;
            if ("--endpoint".equals(optionName) && profile.port != null) global.endpointCameFromProfilePort();
            String value = ProfileDefaults.valueFor(profile, optionName, global.product);
            if (value != null) {
                if (isDefault) global.suppliedByDefaultProfile(optionName, value);
                return value;
            }
        }
        return null;
    }

    // Whether a flag or the environment picked a container other than the default profile's own.
    // The port, state directory and namespace of the default instance would be wrong for it.
    private static boolean selectsAnotherContainer(CommandSpec command, GlobalOptions global, Profile profile) {
        boolean typed = !command.findOption("--container").stringValues().isEmpty();
        if (!typed && !global.setByEnvironment("--container")) return false;
        String own = profile.container != null ? interpolated(profile.container) : global.product.defaultContainer();
        return !global.container.equals(own);
    }

    // What picocli makes of a value holding ${env:...} and the like when it applies it as a default,
    // asked of picocli itself so the two cannot disagree.
    private static String interpolated(String value) {
        if (!value.contains("${")) return value;
        OptionSpec option = OptionSpec.builder("--value").type(String.class).defaultValue(value).build();
        new CommandLine(CommandSpec.create().addOption(option)).parseArgs();
        return option.getValue();
    }

    // The default profile is optional: when there is none, nothing is applied.
    private Profile resolveDefault(String name, CommandLine commandLine) {
        if (absent.contains(name)) return null;
        if (!name.equals(resolvedName) && !Files.exists(store.existingFile(name))) {
            absent.add(name);
            return null;
        }
        return resolve(name, commandLine);
    }

    private static boolean helpRequested(CommandSpec command) {
        for (CommandSpec spec = command; spec != null; spec = spec.parent()) {
            for (OptionSpec option : spec.options()) {
                if ((option.usageHelp() || option.versionHelp()) && Boolean.TRUE.equals(option.getValue())) {
                    return true;
                }
            }
        }
        return false;
    }

    private Profile resolve(String name, CommandLine commandLine) {
        if (name.equals(resolvedName)) return resolved;

        Optional<Profile> loaded;
        try {
            loaded = store.get(name);
        } catch (IllegalArgumentException e) {
            throw new ProfileNotFoundException(commandLine, e.getMessage());
        } catch (IOException e) {
            throw invalid(commandLine, name, Causes.firstLine(e));
        }
        if (loaded.isEmpty()) {
            throw new ProfileNotFoundException(commandLine,
                    "Profile '" + name + "' not found in " + store.profilesDir() + ".\n"
                            + "Run 'floci config profile list' to see available profiles, "
                            + "or 'floci config profile create " + name + "' to create it.");
        }
        Profile profile = loaded.get();
        validate(commandLine, name, profile);

        warnAboutUnknownKeys(store, name, profile);

        resolvedName = name;
        resolved = profile;
        return resolved;
    }

    // Picocli would otherwise reject these while converting, in a message that blames an option
    // the user never typed and never names the file the value actually came from.
    private void validate(CommandLine commandLine, String name, Profile profile) {
        if (profile.port != null && (profile.port < 1 || profile.port > 65535)) {
            throw invalid(commandLine, name, "port must be between 1 and 65535, but was " + profile.port);
        }
        if (profile.output != null) {
            try {
                OutputFormat.valueOf(profile.output.toLowerCase());
            } catch (IllegalArgumentException e) {
                throw invalid(commandLine, name, "output must be text, json or yaml, but was '" + profile.output + "'");
            }
        }
    }

    private ProfileNotFoundException invalid(CommandLine commandLine, String name, String detail) {
        return new ProfileNotFoundException(commandLine,
                "Profile '" + name + "' is invalid: " + detail + "\n"
                        + "Edit " + store.existingFile(name) + " and try again.");
    }

    // A command can resolve the same profile through more than one provider (config show reads it
    // back after the parse), so the warning is printed once per profile file per run.
    private static final Set<String> WARNED = ConcurrentHashMap.newKeySet();

    /**
     * Prints one stderr warning for keys {@code profile} sets that floci does not read. Shared by
     * every path that loads a profile ({@code --profile}, {@code config profile show}).
     */
    public static void warnAboutUnknownKeys(ProfileStore store, String name, Profile profile) {
        if (profile.unknownKeys().isEmpty()) return;
        if (!WARNED.add(store.profilesDir().toAbsolutePath() + "/" + name)) return;
        System.err.println(Ansi.yellow("Warning: ") + "Profile '" + name + "' sets "
                + String.join(", ", profile.unknownKeys().stream().map(k -> "'" + k + "'").toList())
                + ", which floci does not read, so " + (profile.unknownKeys().size() == 1 ? "it is" : "they are")
                + " ignored.\nCheck the spelling; the keys a profile can set are: "
                + String.join(", ", Profile.KNOWN_KEYS) + ".");
    }
}
