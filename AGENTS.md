# AGENTS.md

Guidance for AI coding agents working in the `floci-cli` repository.

This file defines repository-specific operating rules for autonomous or semi-autonomous coding agents. Follow these instructions unless a maintainer explicitly tells you otherwise.

---

## Project Overview

`floci-cli` is the official command-line interface for [Floci](https://floci.io), the free, open-source local cloud emulator for AWS, GCP, and Azure. It manages emulator lifecycle (start/stop/status/logs), configuration profiles, diagnostics (`doctor`), and state snapshots.

- Stack: Java 25, Picocli 4.7.x, Jackson (JSON + YAML), JUnit 5
- Distribution: GraalVM native binaries (linux/amd64, linux/arm64, darwin/amd64, darwin/arm64, windows/amd64) + fat-JAR fallback
- No frameworks beyond Picocli: plain `java.net.http.HttpClient` and `docker` CLI subprocesses

---

## Build and Test Commands

```sh
mvn compile                          # compile only
mvn test                             # run all unit tests
mvn test -Dtest=WaitCommandParseTest # run a single test class
mvn test -Dtest=DockerVersionCheckTest#testVersionParsing  # run a single test method
mvn test -Pintegration               # integration suite: the CLI against real emulator images (needs Docker)
mvn package                          # compile + test + produce target/floci.jar (fat JAR)
mvn package -DskipTests              # skip tests
mvn package -Pnative -DskipTests     # build native binary → target/floci  (requires GraalVM)
```

Running the fat JAR (requires Java 25+):

```sh
java -jar target/floci.jar <command>
```

---

## Architecture

### Entry point and command wiring

`FlociCli` is the Picocli root command. Every subcommand is registered in its `subcommands = {}` array. All commands implement `Callable<Integer>` and return an exit code.

Bare commands (`floci start`) route to the configured default product (`aws` unless changed via `floci config default-product aws|gcp|az|oci`). Explicit product groups are `floci aws` (same classes as the root tree), `floci gcp`, `floci az`, and `floci oci`.

### The unified product tree (CRITICAL)

There is ONE implementation of every shared command, in `commands/`, parameterized by `ProductProfile` (`io.floci.cli.ProductProfile`), the single source of per-product config:

| Profile | Default endpoint | Container | Env prefix | Control prefix | Legacy fallback |
|---------|------------------|-----------|------------|----------------|-----------------|
| `AWS` (root tree) | `http://localhost:4566` | `floci` | `FLOCI_*` | `/_floci` | none |
| `GCP` | `http://localhost:4588` | `floci-gcp` | `FLOCI_GCP_*` | `/_floci` | `/_floci-gcp` (images before 0.14.0) |
| `AZ` | `http://localhost:4577` | `floci-az` | `FLOCI_AZ_*` | `/_floci` | reset only: `POST /_admin/reset` (images before 0.18.0) |
| `OCI` | `http://localhost:4599` | `floci-oci` | `FLOCI_OCI_*` | `/_floci` | `/_floci-oci` (images before 0.7.0) |

The `commands/gcp/`, `commands/az/`, and `commands/oci/` leaf classes are **~8-line shims**: `GcpStartCommand extends StartCommand { super(ProductProfile.GCP); }` with their own `@Command` annotation carrying the per-product description. `ProductProfileTest` pins every profile field; `ProductTreesParsingTest` pins each tree's defaults.

Rules for the unified tree:

- **Every parameterized command pre-initializes its mixin in the constructor**: `this.global = new GlobalOptions(profile)`. Picocli uses a non-null `@Mixin` field instance as-is; a command that forgets gets AWS defaults in every tree (the per-tree parse tests catch this).
- **Per-product option defaults are constructor-set field values**, not annotation `defaultValue`s (annotation strings are compile-time constants). Use `(default: ${DEFAULT-VALUE})` in the option description to render them in help.
- **Never subclass a group command** (`GcpCommand`, `*ConfigCommand`, `*SnapshotCommand` groups): picocli registers the `subcommands` arrays of both super and subclass, an instant duplicate-name crash. Groups stay standalone registration-only classes.
- Product-varying strings come from the profile: `displayName()` for banners, `explicitCommandPrefix()` for hint strings (a bare `floci` runs the configured default product), `envVar("SERVICES")` for container env vars, `controlPrefix()` and `legacyControlPrefix()` for `FlociHttpClient`, `serverRepo()` for issue-tracker links.
- Only `EnvCommand`/`GcpEnvCommand`/`AzEnvCommand`/`OciEnvCommand` are genuinely product-specific (not shims), plus two product-only `setup` commands: `OciSetupCommand` (the OCI CLI/SDKs require a config file + signing key, so `floci oci setup` scaffolds them) and `AzSetupCommand` (the `az` CLI needs a registered cloud, the emulator's CA trusted and a login, so `floci az setup` does that through `io.floci.cli.azcli`). AWS and GCP need no equivalent. `add-command/checklist.sh setup` reports the shared-tree rows as MISSING for these by design.

Commands call `global.printer()` at the start of `call()`; never store a `Printer` as a field.

### Two I/O boundaries

**Docker:** `DockerClient` wraps `docker` CLI subprocesses, with no docker-java library. This is a deliberate native-image trade-off. `DockerClient` returns plain records (`ContainerInfo`, `ImageInfo`) and throws `DockerException` on non-zero exit codes.

**Floci server:** `FlociHttpClient` wraps `java.net.http.HttpClient` against the Floci REST API. All methods throw `FlociException`. Every product uses the `/_floci` control-plane contract: `/_floci/health`, `/_floci/info`, `/_floci/init`, `POST /_floci/state/reset` (`floci reset`; any 2xx is success) and `/_floci/tls-cert` (`tlsCert()`, the PEM CA; the setup command fetches it from floci-az; 404 when TLS is off). The CLI attaches to whatever image is running, so a client built from a `ProductProfile` detects an older image once per endpoint and caches it for the run: on gcp and oci a 404 on `GET /_floci/health` (its body is never read; an old floci-gcp answers a GCS 404) switches every call to `legacyControlPrefix()`, and a 503 without a JSON `status` of `UP`/`DOWN` asks the legacy health path, switching if that answers non-404. aws and az images always served `/_floci/health`, so on az a 404 on `POST /_floci/state/reset` is retried on `POST /_admin/reset` (204) and kept only if that answers non-404. A health answer whose `cloud` names another emulator throws `WrongEmulatorException`. A 503 whose health `status` is `DOWN` throws `EmulatorDownException`, and one that says `UP` throws `EmulatorUnavailableException` with a plain 503's message. Neither message has a next step: the command adds one with `global.instanceSelector()`, and names `logs` (without `--endpoint`, which `logs` ignores) only when the selected container publishes that endpoint (`GlobalOptions.publishes`). Older AWS images missing `tls-cert` fall back to `/_floci/ca.pem`, cached for that client; an explicit `tlsEnabled` answer prevents this fallback. `doctor` warns when a fallback was used. Remove the fallback (the profile's legacy fields and `LEGACY_RESET_PATHS`) once the oldest supported images carry the contract. Snapshot endpoints (`/_floci/snapshots/*`) do not exist on the server yet.

### Output pipeline

Every command checks `printer.format()` to decide between text and structured output:

```java
if (printer.format() != OutputFormat.text) {
    printer.structured(map);   // renders as JSON or YAML via Jackson
    return 0;
}
// ... build human-readable text with Ansi helpers
```

`Ansi` is a static utility with a global `disable()` call (triggered by `--no-color` or non-TTY). Color is disabled once per JVM invocation; it cannot be re-enabled.

### Doctor checks

`Check` is a `@FunctionalInterface` taking `(endpoint, container)` and returning `CheckResult`. Order matters: Docker checks run before server checks because later checks depend on Docker being up.

One `DoctorCommand` serves every tree: `dockerChecks(profile)` builds the 9 Docker/server checks (image and control prefix from the profile), and the constructor appends the product's companion list: `AWS_COMPANION_CHECKS` (AWS CLI checks), `AZ_COMPANION_CHECKS` (az CLI checks), empty for GCP/OCI. `DoctorCheckListTest` pins each product's composition and order.

To add a check: create a class in `doctor/checks/`, then add it to `dockerChecks()` (all products) or the relevant companion list.

### Config profiles

`ProfileStore` reads/writes YAML files under `~/.floci/profiles/<name>.yaml` via Jackson. `Profile` is a plain bean; keep it `@JsonIgnoreProperties(ignoreUnknown = true)` to stay forward-compatible. The store is shared by all four product trees (no per-product namespacing). `GlobalConfigStore` persists `~/.floci/config.yaml` (currently just `default-product`).

**`--profile` is applied by exactly one class; do not add per-command profile reads.** `ProfileDefaultValueProvider` is a picocli `IDefaultValueProvider` registered once in `FlociCli.buildCommandLine(...)`; picocli propagates it to the whole subcommand tree and consults it *only* for options the user did not pass, *after* that command's arguments have been processed. That yields the documented precedence for free:

```
command-line flag  >  --profile <name>  >  FLOCI_* env var  >  default profile  >  product default
```

(the env var and product default are the `GlobalOptions` field initial values, which picocli keeps whenever the provider returns `null`).

Without `--profile` the provider applies `ProductProfile.defaultProfile()` (`default` for AWS, `default-<name>` otherwise) if that file exists. `global.profile` stays `null` then: use `global.profileInEffect()` to ask whether any profile supplied settings. A default profile yields to `FLOCI_*`, withholds `endpoint`, `port`, `persistDir` and `namespace` when another container is selected (`Profile.withoutInstanceSettings`), and is written by `create` without the product's defaults. A plain `restart` reads the running container, not the default profile. Commands that manage the CLI itself (`config profile`, `config default-product`, `completion`) opt out with `GlobalOptions.withoutDefaultProfile()`, so a broken default profile can still be repaired.

Rules when touching this:

- A list-valued field (`securityOpts`) reaches picocli as one string joined with `ProfileDefaults.LIST_SEPARATOR`, which its option declares as `split`.
- The field→flag mapping lives in `ProfileDefaults.valueFor` as a pure function, matched on **exact** option names. `--service` (wait/logs/env) is not `--services`; `--profile-name` (`floci oci setup`) is not `--profile`.
- The provider is called for positionals and for commands with no `GlobalOptions` mixin (`update`, the group commands, the root); both guards must stay.
- Register it **programmatically**. The annotation form `@Command(defaultValueProvider = ...)` makes picocli instantiate it reflectively and would need a `reflect-config.json` entry.
- A bad profile throws `ProfileNotFoundException` (a `ParameterException`), which `FlociCli`'s parameter-exception handler renders without a usage dump and exits 2. The provider returns `null` when `-h`/`-V` was requested so `--help` still works.
- A command that reads the profile back after parsing (`RestartCommand` building its `StartCommand`, `ConfigShowCommand`) gets the parse's provider with `ProfileDefaultValueProvider.of(spec)` (an `@Spec CommandSpec spec` field) and passes it to `StartCommand.resolvedFor`. The provider memoizes the profile it resolved, so this reuses the parse's snapshot; never construct a `ProfileStore` or a second provider in a command.
- Use `FlociCli.buildCommandLine(ProfileStore)` in tests; `new CommandLine(new FlociCli())` has none of the wiring.

### Multiple instances

An instance is a profile: its container name is its identity, its port is the only thing that must differ, and its persist dir keeps its state. Rules:

- Commands find their instance through the container (`GlobalOptions.resolvedEndpoint`); never persist an endpoint as instance identity.
- Local state about one running instance (certificates, generated vendor-CLI config) lives under `InstanceState.dir(product, container)`, which is `~/.floci/<product>/<container>/`. Never a fixed per-product path: a second instance would overwrite the first. `floci az setup` is the reference (its az cloud is also named after the container).
- Hints that tell the user to re-run a command append `global.instanceSelector()` so they select the same instance again.
- Instance-independent state (the OCI CLI profile from `floci oci setup`) may stay shared.
- `StartCommand.resourceNamespace()` passes the emulator's `<PREFIX>_DOCKER_RESOURCE_NAMESPACE`: explicit `--namespace`/profile `namespace` (verbatim), else `ProductProfile.resourceNamespace(container)`: nothing for the default container, otherwise the container name minus the `<defaultContainer>-` prefix (the emulator adds `floci-<cloud>-` itself, so keeping it would stutter). It scopes the child containers each emulator launches and its orphan sweeps; never derive one for the default container (it would rename existing users' child containers).
- On a non-default `--port`, `start` also passes `<PREFIX>_BASE_URL`, the endpoint with that port (`http://localhost:<port>` by default): every emulator builds returned URLs (SQS `QueueUrl`, OCI invoke endpoint) from it, and its default names the product port.
- `config profile create` takes `--container --port --persist --services --image --namespace --bind --security-opt` (and `--endpoint`); it reads only flags the user typed (`ParseResult.hasMatchedOption`), never values the profile provider or `FLOCI_*` env vars applied.

### Self-update

`UpdateCommand` (`floci update`) downloads the release binary for the current platform, verifies its sha256 against the release's `sha256sums.txt`, and atomically replaces the running binary (staged in the same directory, `ATOMIC_MOVE`). It refuses to update Homebrew-managed installs. `--check` exits 0 when up to date, 1 when an update is available. `ReleaseChannel` builds the GitHub release asset URLs.

---

## Code Style and Good Practices

- **Prefer `record` for data carriers.** Any DTO, value object, or result type that just holds data should be a `record` (like `ContainerInfo`, `ImageInfo`, `CheckResult`, `HealthInfo`), not a mutable bean with getters/setters. Exception: Jackson-mapped config beans that must stay forward-compatible and field-name-bound for the native image (`Profile`, `GlobalConfig`) may stay as plain beans; if you do make a Jackson-(de)serialized type a record, it still needs a `reflect-config.json` entry.
- **Prefer constructor injection over field mutation.** Collaborators (`DockerClient`, `FlociHttpClient`, `ProfileStore`, check lists) should be passed through the constructor and stored in `final` fields; see `DoctorCommand(List<Check> companionChecks)` for the pattern. Provide a no-arg constructor with defaults for Picocli, and a parameterized one as the test seam. Exception: Picocli requires non-final fields for `@Option`, `@Parameters`, and `@Mixin`; that is framework-mandated and fine.
- **Import classes; don't fully-qualify inline.** Add an `import` and use the simple name instead of writing `io.floci.cli.output.Printer` (or `java.util.List`, etc.) inline in signatures and bodies. Avoid wildcard imports except the existing `picocli.CommandLine.*` convention.
- Keep fields `final` wherever possible; prefer immutable collections (`List.of`, `List.copyOf`) over mutable ones exposed outside a method.

---

## Native Image Constraints

- **No new reflection-heavy dependencies.** If adding a library, verify it works under `--no-fallback`.
- **New Jackson DTOs** (anything `ObjectMapper` serializes/deserializes by field name) must be added to `src/main/resources/META-INF/native-image/io.floci/floci-cli/reflect-config.json`. Prefer passing `Map`/`JsonNode` to `printer.structured(...)`; those need no registration.
- **`@Command` classes** do not need manual reflect-config entries: `picocli-codegen` (the annotation processor in `pom.xml`) generates them automatically at compile time.
- **Do not remove** `--enable-url-protocols=http,https` from `native-image.properties`; `java.net.http.HttpClient` requires it.
- The native profile builds with `-Os` (about 17% smaller with GraalVM Community, about 35% with Oracle GraalVM, for about 10 ms more startup). `ci.yml` fails the native job when the linux/arm64 binary exceeds `NATIVE_SIZE_BUDGET_MB`; raise the budget deliberately in the PR that needs the room, and say why.

---

## Scope Rules

- **No cloud resource commands.** This CLI manages Floci itself (lifecycle, config, diagnostics, state). Resource operations belong to the vendor CLIs pointed at the emulator: `aws` + `AWS_ENDPOINT_URL`, `gcloud`/SDK emulator-host vars, `az` + connection string.
- **No telemetry, no TUI, no Floci Cloud commands.**
- **Self-update is in scope** (`floci update`), but it must never auto-run; updates happen only on explicit user invocation.
- **Snapshot commands:** the AWS `save/load/list/delete` call `/_floci/snapshots/*` and degrade gracefully (404/501 → "not available"); `export/import` and the entire GCP/Azure/OCI snapshot subtrees are stubs pending server-side endpoints in `floci-io/floci`, `floci-io/floci-gcp`, `floci-io/floci-az`, and `floci-io/floci-oci`. Do not invent client-side snapshot behavior: the server API contract comes first.

---

## Error Message Convention

Every `printer.error(...)` call must end with a suggested next step:

```java
printer.error("Container 'floci' not found.\nRun 'floci start' to launch one.");
```

---

## Documentation Rules

- `README.md` documents all four product trees (AWS, GCP, Azure, OCI). If you add/change a command or flag, update the README in the same change.
- `docs/help/` holds the generated `--help` text of every command, and `HelpSnapshotTest` fails when it no longer matches the code. After changing a command, flag or description, regenerate it with `mvn test -Dtest=HelpSnapshotTest -Dfloci.help.update=true` and commit the result; never edit those files by hand.
- The `Exit Codes` table in `README.md` is the contract scripts rely on. A change to what a command returns updates that table in the same change.
- `skills/floci/` is the agent skill published from this repo (`.claude-plugin/marketplace.json` exposes it as a Claude Code plugin, and the root `plugin.json` as a Kiro power in the Agent Plugins format, whose `skills/` folder must stay next to the manifest; bump its `version` when the skill changes). Agents run what it says, so a change to a command, a flag, what `env` prints or an exit code updates the skill in the same change; `SkillDocsTest` fails when the skill quotes a command or flag that does not exist. Emulator facts (coverage, variables, URLs) are not copied into it beyond what is needed to get started: the skill sends the agent to the published docs (`references/docs.md`). Verify anything you add against the emulator's `main` branch docs, and keep `SKILL.md` frontmatter to `name` and `description`.
- The README header (logo, tagline, badges, nav row), the `The Floci emulators` table and the closing Testcontainers / Community / License / trademark footer follow the Floci family pattern, with `floci-io/testcontainers-floci`'s README as the reference. Keep them in step with it rather than restyling them here.
- `CHANGELOG.md` is generated by release-please from Conventional Commit messages (the squash-merged PR title on `main`); **never edit it by hand**. A `feat`, `fix` or `perf` subject (or a breaking change) becomes a release note verbatim, so write those from the user's point of view: what was broken or what is new, not how it was implemented. The other accepted types (`docs`, `chore`, `refactor`, `test`, `build`, `ci`) pass CI but produce no release and no entry. `changelog-guard.yml` fails any PR that touches the file; genuine corrections to history need the `changelog-edit` label.
- **No em or en dashes** (U+2014, U+2013) in tracked Markdown or in issue and PR text: use a colon, semicolon, comma, parentheses or a new sentence instead. `CHANGELOG.md` is exempt (generated from commit subjects).
- `CLAUDE.md` is gitignored (maintainer-local); this file (`AGENTS.md`) is the tracked source of truth for agent guidance. Update it here.
