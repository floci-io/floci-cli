# Floci MCP server (agent tools)

`floci-mcp` gives an agent ten tools over every service of the four emulators: `floci_status`,
`list_services`, `describe_service`, `list_resources`, `get_resource`, `create_resource`,
`update_resource`, `delete_resource`, `update_tags` and `run_action` (a service's own actions:
invoke a function, send and receive messages, upload and download objects, query a table,
encrypt with a key, start an instance, ...). It is the Floci console's backend, without the
console. Source and full docs: https://github.com/floci-io/floci-ui#mcp-server-for-ai-agents

The MCP tools complement the native CLIs: use them to look around and to drive services the
user has no CLI for; keep using `aws`, `gcloud`, `az` and `oci` (rule 2 of SKILL.md still
applies) when the user asked for those commands or for a script they will run again.

## Is it there already?

- Search your tools for `floci_status` (any prefix; some clients load tools on demand). Found:
  skip to "Check it works".
- Claude Code: `claude mcp list` shows a `floci` entry, or a `plugin:floci:floci` entry when
  the floci plugin provides it. Never add a second one: the agent would see every tool twice.
- Other clients: look for a `floci` entry in the client's MCP configuration (below).

The floci Claude Code plugin starts the server through `scripts/floci-mcp.sh`, which uses
Docker, then Podman, then Node (`npx`), whichever this machine has. When none is running, the
server shows as failed in `/mcp`: start Docker or Podman and reconnect it there, or turn the
plugin's server off in `/mcp` if the user does not want it.

## Which way to run it

| Way | Needs | Pick it when |
|---|---|---|
| Image `floci/floci-mcp` | Docker or Podman (already there for the emulators) | Default |
| npm `@floci/mcp` (`npx -y @floci/mcp`) | Node 20 or later | No Docker for the agent, or the user prefers Node |
| The console's HTTP route `http://localhost:4500/api/mcp` | The Floci console running | The console is already up (`floci-ui` on port 4500) |

The image reaches the emulators on the host through `host.docker.internal` (Docker Desktop and
Podman machine have that name already; `--add-host=host.docker.internal:host-gateway` adds it
elsewhere). On native Linux, Docker Engine or Podman, that name is the bridge address, which does
not reach ports published on `127.0.0.1` (how the compose templates publish them), so there the
container shares the host's network instead: `--network=host -e FLOCI_EMULATOR_HOST=localhost`.
The ports stay loopback-only. The plugin's launcher and `ensure-mcp.sh` choose this by themselves
(`FLOCI_MCP_NETWORK=host` or `bridge` overrides it). The npm package reaches the emulators on
`localhost`.

**Podman.** Use `podman` where the commands below say `docker`; the helper and the plugin's
launcher pick Podman by themselves when Docker is not reachable.

## Install and register

Ask the user before registering a server or pulling an image, as for installing the CLI. Then
the helper does it in one step: it checks Docker (or Node with `--npx`), pulls the image, checks
that the server answers, and registers it with Claude Code when the `claude` CLI is present
and has no `floci` server yet. For any other client it prints the configuration to add:

```sh
scripts/ensure-mcp.sh                  # container image, Docker or Podman
scripts/ensure-mcp.sh --npx            # npm package
scripts/ensure-mcp.sh --read-only      # only the tools that change nothing
scripts/ensure-mcp.sh --scope local    # this project only (default: user, every project)
```

By hand, Claude Code:

```sh
claude mcp add -s user floci -- docker run -i --rm --add-host=host.docker.internal:host-gateway floci/floci-mcp
claude mcp add -s user floci -- npx -y @floci/mcp
claude mcp add -s user --transport http floci http://localhost:4500/api/mcp
```

Most other clients take an `mcpServers` block: Cursor (`.cursor/mcp.json`, or
`~/.cursor/mcp.json` for every project), Claude Desktop (`claude_desktop_config.json`), Windsurf,
and Kiro (`.kiro/settings/mcp.json` for the workspace, `~/.kiro/settings/mcp.json` for the user).
Show the user the snippet and the file; do not edit another client's configuration without
asking:

```json
{
  "mcpServers": {
    "floci": {
      "command": "docker",
      "args": ["run", "-i", "--rm", "--add-host=host.docker.internal:host-gateway", "floci/floci-mcp"]
    }
  }
}
```

Codex and the remaining clients: the floci-ui README keeps their snippets,
https://github.com/floci-io/floci-ui#mcp-server-for-ai-agents

A client loads MCP servers when it starts: after registering, tell the user the tools appear
in a new session (Claude Code: `/mcp` shows the server and can reconnect it).

## Check it works

Call `floci_status`. Each cloud reports its endpoint and `runtime`: `reachable` means the
emulator answered. `unavailable` for a cloud the user has not started is expected; start it
with `floci <tree> start --detach` and call `floci_status` again.

## Non-default ports, instances and namespaces

The server looks for each emulator on its default port. For an instance on another port, read
its endpoint from `floci <tree> status -o json --profile <name>` (the `endpoint` field) and pass
it in. With the image on Docker Desktop or Podman machine, replace `localhost` by
`host.docker.internal`; on native Linux, keep `localhost` and use `--network=host`:

```sh
claude mcp add -s user floci-b -- docker run -i --rm --add-host=host.docker.internal:host-gateway \
  -e FLOCI_ENDPOINT=http://host.docker.internal:14566 floci/floci-mcp
```

| Variable | For |
|---|---|
| `FLOCI_ENDPOINT` | The AWS emulator (or the cloud named by `FLOCI_CLOUD`) |
| `FLOCI_AZURE_ENDPOINT`, `FLOCI_GCP_ENDPOINT`, `FLOCI_OCI_ENDPOINT` | The other three emulators |
| `FLOCI_EMULATOR_HOST` | The host of all four default endpoints (`localhost`; `host.docker.internal` in the image) |
| `FLOCI_CLOUD` | Offer one cloud only: `aws`, `az`, `gcp` or `oci` |
| `FLOCI_MCP_READ_ONLY` | `true`: only the tools and actions that change nothing |

One server per instance, each under its own name (`floci`, `floci-b`), keeps them apart.

## Troubleshooting

| Symptom | Fix |
|---|---|
| `floci_status` shows the endpoint but `unavailable` | The emulator is not running, or listens on another port: `floci <tree> status -o json`, then pass the endpoint as above |
| Linux, image: every cloud `unavailable` | A hand-written registration uses the bridge network: on native Linux register it with `--network=host -e FLOCI_EMULATOR_HOST=localhost` (and `localhost` in any endpoint) instead of `--add-host=host.docker.internal:host-gateway` |
| The server does not appear in the agent | The client loads servers at start: open a new session. Claude Code: `/mcp` lists it with its error |
| `npx` is slow the first time | It downloads the package once; later starts use the npm cache |
| The plugin's server shows as failed in `/mcp` | No Docker, Podman or Node 20+ was running when the session started: start one and reconnect it in `/mcp` |
| The tools appear twice | Both the plugin and a manual registration provide them: remove the manual one (`claude mcp remove -s user floci`) |
