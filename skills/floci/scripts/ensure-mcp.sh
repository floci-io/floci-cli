#!/usr/bin/env bash
# Install the Floci MCP server and register it with the agent.
#
# Usage:
#   <skill dir>/scripts/ensure-mcp.sh [--npx] [--read-only] [--name NAME] [--scope SCOPE]
#
#   --npx         run the npm package @floci/mcp (needs Node 20+) instead of the container image
#   --read-only   offer only the tools that change nothing (FLOCI_MCP_READ_ONLY=true)
#   --name NAME   the server's name in the agent (default: floci)
#   --scope SCOPE Claude Code scope: user (default, every project), local (this project only)
#                 or project (.mcp.json, shared with the repository)
#
# Runs the image with Docker, or with Podman when Docker is not reachable. Pulls the image (or
# warms the npm cache), checks that the server starts, then registers it
# with Claude Code when the `claude` CLI is present and has neither a server of that name nor
# the floci plugin's server (which would offer the same tools twice).
# Otherwise it prints the configuration to add to the user's MCP client. It never edits the
# configuration files of other clients. Progress goes to stderr.
# Env: FLOCI_MCP_IMAGE, the image to run (default floci/floci-mcp; pin one with floci/floci-mcp:<version>).
#      FLOCI_MCP_ENGINE, docker or podman, to choose the engine instead of detecting it.
#      FLOCI_MCP_NETWORK, host or bridge: how the container reaches the emulators (default: host on
#      native Linux, so ports published on 127.0.0.1 are reached; bridge elsewhere).
# Exit 0: registered, already registered, or snippet printed. Exit 69: no container engine, or no Node.
set -euo pipefail

mode=docker
read_only=0
name=floci
scope=user
while [[ $# -gt 0 ]]; do
  case "$1" in
    --npx) mode=npx ;;
    --read-only) read_only=1 ;;
    --name) name="${2:?--name needs a value}"; shift ;;
    --scope)
      scope="${2:?--scope needs a value}"; shift
      case "$scope" in user|local|project) ;; *) echo "--scope is user, local or project" >&2; exit 64 ;; esac
      ;;
    -h|--help) sed -n '2,23p' "$0"; exit 0 ;;
    *) echo "unknown argument: $1" >&2; exit 64 ;;
  esac
  shift
done

image="${FLOCI_MCP_IMAGE:-floci/floci-mcp}"
# A native Linux engine maps host.docker.internal to the bridge address, which does not reach
# ports published on 127.0.0.1 (how the compose templates publish them). There the container
# shares the host's network instead, so the emulators stay loopback-only and are still reached.
# FLOCI_MCP_NETWORK=host or bridge overrides the choice.
host_network() {
  case "${FLOCI_MCP_NETWORK:-}" in host) return 0 ;; bridge) return 1 ;; esac
  [[ "$(uname -s)" == Linux ]] || return 1
  ! "$1" info --format '{{.OperatingSystem}}' 2>/dev/null | grep -q 'Docker Desktop'
}
engine_up() { command -v "$1" >/dev/null 2>&1 && "$1" info >/dev/null 2>&1; }

# Nothing to install when the agent already has the server: check before any download.
if command -v claude >/dev/null 2>&1; then
  if [[ "$name" == floci ]] && claude mcp list 2>/dev/null | grep -qE '^plugin[:_]floci[:_]'; then
    echo "The floci Claude Code plugin already provides this server; not adding a second one (use --name for another instance)" >&2
    exit 0
  fi
  if claude mcp get "$name" >/dev/null 2>&1; then
    echo "Claude Code already has an MCP server named $name; leaving it as it is" >&2
    exit 0
  fi
fi

if [[ "$mode" == docker ]]; then
  engine="${FLOCI_MCP_ENGINE:-}"
  if [[ -z "$engine" ]]; then
    if engine_up docker; then engine=docker
    elif engine_up podman; then engine=podman
    fi
  fi
  if [[ -z "$engine" ]] || ! engine_up "$engine"; then
    echo "No container engine is reachable (Docker or Podman). Start one, or use --npx (needs Node 20+)." >&2
    exit 69
  fi
  echo "pulling $image with $engine..." >&2
  if ! "$engine" pull -q "$image" >&2; then
    "$engine" image inspect "$image" >/dev/null 2>&1 || { echo "could not pull $image" >&2; exit 1; }
    echo "could not pull $image; using the local copy" >&2
  fi
  if host_network "$engine"; then
    cmd=("$engine" run -i --rm --network=host -e FLOCI_EMULATOR_HOST=localhost)
  else
    cmd=("$engine" run -i --rm --add-host=host.docker.internal:host-gateway)
  fi
  [[ "$read_only" == 1 ]] && cmd+=(-e FLOCI_MCP_READ_ONLY=true)
  cmd+=("$image")
else
  if ! command -v npx >/dev/null 2>&1; then
    echo "npx not found. Install Node 20 or later, or use the Docker image." >&2
    exit 69
  fi
  node_major="$(node -p 'process.versions.node.split(".")[0]' 2>/dev/null || echo 0)"
  if (( node_major < 20 )); then
    echo "Node $node_major is too old: @floci/mcp needs Node 20 or later." >&2
    exit 69
  fi
  cmd=(npx -y @floci/mcp)
fi

echo "checking that the server starts..." >&2
printed="$("${cmd[@]}" --version 2>/dev/null || true)"
if [[ -z "$printed" ]]; then
  echo "the server did not start: run '${cmd[*]} --help' to see why" >&2
  exit 1
fi
echo "floci-mcp $printed" >&2

if command -v claude >/dev/null 2>&1; then
  env_args=()
  [[ "$mode" == npx && "$read_only" == 1 ]] && env_args=(-e FLOCI_MCP_READ_ONLY=true)
  claude mcp add --scope "$scope" "$name" ${env_args[@]+"${env_args[@]}"} -- "${cmd[@]}" >&2
  echo "registered with Claude Code as $name ($scope scope): start a new session (or run /mcp) to load it" >&2
  exit 0
fi

# No Claude Code: print the configuration for the user's client.
json_args=""
for arg in "${cmd[@]:1}"; do
  json_args+="${json_args:+, }\"$arg\""
done
env_json=""
[[ "$mode" == npx && "$read_only" == 1 ]] && env_json=', "env": {"FLOCI_MCP_READ_ONLY": "true"}'
cat <<JSON
{
  "mcpServers": {
    "$name": {"command": "${cmd[0]}", "args": [$json_args]$env_json}
  }
}
JSON
echo "add this to the MCP configuration of your client (see references/mcp.md)" >&2
