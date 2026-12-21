<p align="center">
  <img src="docs/assets/floci-black.svg#gh-light-mode-only" alt="Floci CLI" width="500" />
  <img src="docs/assets/floci-white.svg#gh-dark-mode-only" alt="Floci CLI" width="500" />
</p>

<p align="center">
  <strong>Any Cloud. Locally.</strong><br />
  One CLI for your local AWS, Azure, GCP and OCI emulators.<br />
  Light, fluffy, and always free.<br />
  No account. No auth token. No feature gates.
</p>

<p align="center">
  <a href="https://github.com/floci-io/floci-cli/releases/latest"><img src="https://img.shields.io/github/v/release/floci-io/floci-cli?label=release&color=blue" alt="Latest release"></a>
  <a href="https://github.com/floci-io/floci-cli/actions/workflows/ci.yml"><img src="https://github.com/floci-io/floci-cli/actions/workflows/ci.yml/badge.svg?branch=main" alt="CI"></a>
  <a href="https://opensource.org/licenses/MIT"><img src="https://img.shields.io/badge/license-MIT-green" alt="License: MIT"></a>
  <a href="https://github.com/floci-io/floci-cli/stargazers"><img src="https://img.shields.io/github/stars/floci-io/floci-cli?style=flat" alt="GitHub Stars"></a>
</p>

<p align="center">
  <a href="#installation">Install</a> ·
  <a href="#quick-start">Quick Start</a> ·
  <a href="#features">Features</a> ·
  <a href="#the-floci-emulators">Emulators</a> ·
  <a href="docs/cli-reference.md">Docs</a>
</p>

---

## What is Floci CLI?

Floci CLI gets your local cloud ready for development, testing and CI. Start an emulator,
connect your existing cloud tools, and check that everything is working from one command line.

Use the same workflow across **AWS, Azure, GCP and OCI**. The CLI manages the emulators;
your usual `aws`, `az`, `gcloud`, `oci` commands and SDKs manage the resources.

## Installation

**macOS / Linux with Homebrew:**

```sh
brew install floci-io/floci/floci
```

<details>
<summary>Install scripts, Windows and direct downloads</summary>

**Linux / macOS:**

```sh
curl -fsSL https://floci.io/install.sh | sh
```

**Windows (PowerShell):**

```powershell
iwr https://floci.io/install.ps1 | iex
```

Native binaries and a Java 25+ JAR are available in the [latest release](https://github.com/floci-io/floci-cli/releases/latest).
See the [installation guide](docs/cli-reference.md#installation) for the JVM fallback and update options.

</details>

## Quick Start

Have Docker running and the AWS CLI installed, then:

```sh
floci aws start              # Start the local AWS emulator and wait until ready
floci aws doctor             # Check your environment

eval "$(floci aws env)"       # Point the AWS CLI at Floci (bash / zsh)
aws s3 mb s3://my-bucket      # Create your first local bucket

floci aws stop               # Stop the emulator when finished
```

Bare commands such as `floci start` use AWS by default. For example,
`floci config default-product gcp` makes GCP the default.

<details>
<summary>Azure, GCP and OCI quick starts</summary>

Use the matching vendor CLI for each example. The `eval` examples use bash / zsh;
see the [CLI guide](docs/cli-reference.md#commands) for other shells.

**Azure**

```sh
floci az start
floci az setup
eval "$(floci az env)"
az group create -n my-rg -l westeurope
```

**GCP**

```sh
floci gcp start
eval "$(floci gcp env)"
gcloud storage buckets create gs://my-bucket
```

**OCI**

```sh
floci oci start
floci oci setup
eval "$(floci oci env)"
oci os ns get
```

Each tree has the same `doctor`, `status`, `logs` and `stop` commands.

</details>

## Features

- **One workflow for four clouds.** Start, stop, restart and inspect every Floci emulator.
- **Keep your cloud tools.** Export the local endpoints and credentials your CLIs and SDKs need.
- **Find problems quickly.** Check your setup with `doctor`, inspect health with `status`, and stream `logs`.
- **Save your setup.** Use named profiles, persistent state and multiple instances for different projects.
- **Automate your tests.** Wait for readiness, read JSON or YAML output, and use documented exit codes in CI.
- **Work with AI agents.** Install the Floci skill to connect coding agents to your local emulators.

## The Floci emulators

floci-cli drives every member of the [Floci](https://github.com/floci-io) emulator family. Floci is named after
[floccus](https://en.wikipedia.org/wiki/Cirrocumulus_floccus), the cloud formation that looks like popcorn.

| Emulator                                           | Cloud | Port | CLI tree                         |
|----------------------------------------------------|-------|:----:|----------------------------------|
| [floci](https://github.com/floci-io/floci)         | AWS   | 4566 | `floci` / `floci aws` (default)  |
| [floci-az](https://github.com/floci-io/floci-az)   | Azure | 4577 | `floci az`                       |
| [floci-gcp](https://github.com/floci-io/floci-gcp) | GCP   | 4588 | `floci gcp`                      |
| [floci-oci](https://github.com/floci-io/floci-oci) | OCI   | 4599 | `floci oci`                      |

## Documentation

| I want to... | Read |
|---|---|
| Find a command | [Command reference](docs/cli-reference.md#command-reference) and [generated help](docs/help/) |
| Configure flags and environment variables | [Global flags](docs/cli-reference.md#global-flags) |
| Run several instances | [Profiles and multiple instances](docs/cli-reference.md#running-several-instances-side-by-side) |
| Use Docker contexts or Podman | [Docker daemon resolution](docs/cli-reference.md#docker-daemon-resolution-podman-rootless-remote-contexts) |
| Run Floci in CI | [CI examples for all four clouds](docs/cli-reference.md#ci-usage) |
| Check snapshot availability | [Snapshot support](docs/cli-reference.md#floci-snapshot) |

## AI agents

Give your coding agent the Floci skill:

```sh
npx skills add floci-io/floci-cli
```

Works with Claude Code, Codex, Cursor, Kiro, Gemini CLI and other agents that support
[Agent Skills](https://agentskills.io). See the [agent setup guide](docs/cli-reference.md#ai-agents)
for the Claude Code plugin, Kiro power and MCP server setup.

<details>
<summary>Exit codes for scripts and CI</summary>

## Exit Codes

Every command in every tree (`floci`, `floci aws`, `floci gcp`, `floci az`, `floci oci`) follows
the same three codes:

| Code | Meaning |
|---|---|
| `0` | The command did what it was asked. |
| `1` | It ran and failed, or the answer to the question it asks is "no". |
| `2` | The command line could not be used: an unknown flag or command, a missing argument, a value picocli cannot convert (`--port abc`), or a `--profile` that does not exist or cannot be read. |

A value the command line accepts but the command then rejects is exit `2` as well, in every
command: an out-of-range `--port`, an unknown `--pull` policy, a `--persist` path that cannot be
used, a `--version` that is not a release version, an unknown product or action, a missing or
invalid name. Exit `1` always means the command ran.

Where a command's codes carry a specific meaning a script can rely on:

| Command | `0` | `1` | `2` |
|---|---|---|---|
| `status` | the instance is up | it is not: the server does not answer, or its container is stopped | bad flag or profile |
| `wait` | ready before `--timeout` | timed out | `--timeout` is not a positive duration |
| `doctor` | every check passed (warnings allowed) | at least one check failed | `--check` names no known check |
| `update --check` | up to date | an update is available | the check itself failed |
| `update` | updated, or already up to date | the update failed; the binary is unchanged | `--version` is not a release version |
| `start`, `restart` | started (and ready, unless `--detach`) | Docker, the image, the port or readiness failed, or the `--persist` directory cannot be created | `--port`, `--pull`, the namespace, the `--persist` path, a `--security-opt` value or the `--bind` address is not valid |
| `stop` | stopped, or was not running | no such container, or Docker failed | bad flag or profile |
| `reset` | state reset | declined, not available on this server, no running instance to reset, or the configuration names two different servers | no terminal to ask on and no `--yes` |
| `config validate` | no errors (warnings allowed) | errors found, or the file cannot be read | bad flag |
| `config profile ...` | done | not found, already exists, cannot be read, or (for `edit`) no editor is set, the editor failed or the file no longer parses | unknown action, missing or invalid profile name, `--port` out of range |
| `config default-product` | saved | the file cannot be written | not `aws`, `gcp`, `az` or `oci` |
| `env` | variables printed | the selected container has no known endpoint | `--shell` is not supported, `--service` names an unknown service (`gcp`, `az`) or `--format` is not `connection-string` or `sdk-vars` (`az`) |
| `completion` | script printed | | the shell is not `bash` or `zsh` |
| `snapshot ...` | done | failed, or the server has no snapshot API yet | invalid snapshot name |

`docs/help/` holds the `--help` text of every command, generated from the code. A test fails when
the files and the commands drift apart; regenerate them with
`mvn test -Dtest=HelpSnapshotTest -Dfloci.help.update=true`.

</details>

## Testcontainers

Running Floci in tests? Use the Testcontainers module for your language instead of scripting the CLI:

| Language | Repository |
|---|---|
| Java | [testcontainers-floci](https://github.com/floci-io/testcontainers-floci) |
| Node.js / TypeScript | [testcontainers-floci-node](https://github.com/floci-io/testcontainers-floci-node) |
| Python | [testcontainers-floci-python](https://github.com/floci-io/testcontainers-floci-python) |
| Go | [testcontainers-floci-go](https://github.com/floci-io/testcontainers-floci-go) |
| .NET | [testcontainers-floci-dotnet](https://github.com/floci-io/testcontainers-floci-dotnet) |

## Community

- 💬 [Slack](https://floci.io/slack): quick questions and community chat
- 🗣️ [GitHub Discussions](https://github.com/orgs/floci-io/discussions): ideas, design tradeoffs, and proposals
- 🐛 [Issues](https://github.com/floci-io/floci-cli/issues): bugs in this CLI or in the agent skill (emulator bugs go to that emulator's repository)
- 🛟 [SUPPORT.md](https://github.com/floci-io/.github/blob/main/SUPPORT.md): where to get help, and what community support covers
- [CONTRIBUTING.md](CONTRIBUTING.md) · [SECURITY.md](https://github.com/floci-io/.github/blob/main/SECURITY.md) · [CODE_OF_CONDUCT.md](https://github.com/floci-io/.github/blob/main/CODE_OF_CONDUCT.md) · [MAINTAINERS.md](MAINTAINERS.md)

## Privacy

No telemetry, analytics or sign-in. Profiles and state stay on your machine.
Interactive terminals check GitHub for updates at most once a day; set `FLOCI_NO_UPDATE_CHECK=1`
to disable that check. See [Privacy and network requests](docs/cli-reference.md#privacy) for details.

## License

MIT. See [LICENSE](LICENSE).

---

<div align="center">

Floci™ is a trademark of Hector Ventura. Code is MIT-licensed; see
[TRADEMARK.md](https://github.com/floci-io/.github/blob/main/TRADEMARK.md) for name and logo use.

</div>
