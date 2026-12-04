#!/usr/bin/env bash
# Start the Floci MCP server on stdio with whatever this machine has: Docker, then Podman,
# then Node (npx). The floci Claude Code plugin runs this; any MCP client can too.
#
# Usage (as an MCP server command):
#   <skill dir>/scripts/floci-mcp.sh [floci-mcp arguments]
#
# stdout carries the MCP protocol, so every message from this script goes to stderr.
# Env: FLOCI_MCP_ENGINE (docker, podman or npx) to choose instead of detecting;
#      FLOCI_MCP_IMAGE (default floci/floci-mcp);
#      FLOCI_CLOUD, FLOCI_MCP_READ_ONLY and the endpoint variables FLOCI_ENDPOINT,
#      FLOCI_AZURE_ENDPOINT, FLOCI_GCP_ENDPOINT, FLOCI_OCI_ENDPOINT are passed to the server;
#      FLOCI_MCP_NETWORK (host or bridge) to choose how the container reaches the host.
#      In a container on native Linux the server shares the host's network; elsewhere an
#      endpoint on localhost is rewritten to host.docker.internal.
# Exit 69: no Docker, Podman or Node 20+ to run it with.
set -euo pipefail

image="${FLOCI_MCP_IMAGE:-floci/floci-mcp}"
passed=(FLOCI_CLOUD FLOCI_MCP_READ_ONLY FLOCI_ENDPOINT FLOCI_AZURE_ENDPOINT FLOCI_GCP_ENDPOINT FLOCI_OCI_ENDPOINT)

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
node_ok() {
  command -v npx >/dev/null 2>&1 &&
    (( $(node -p 'process.versions.node.split(".")[0]' 2>/dev/null || echo 0) >= 20 ))
}

engine="${FLOCI_MCP_ENGINE:-}"
if [[ -z "$engine" ]]; then
  if engine_up docker; then engine=docker
  elif engine_up podman; then engine=podman
  elif node_ok; then engine=npx
  else
    echo "floci-mcp: no Docker, Podman or Node 20+ found. Start Docker or Podman, or install Node, then reconnect the server (/mcp in Claude Code)." >&2
    exit 69
  fi
fi

if [[ "$engine" == npx ]]; then
  exec npx -y @floci/mcp "$@"
fi

if host_network "$engine"; then
  net_args=(--network=host -e FLOCI_EMULATOR_HOST=localhost)
  rewrite=0
else
  net_args=(--add-host=host.docker.internal:host-gateway)
  rewrite=1
fi

env_args=()
for var in "${passed[@]}"; do
  value="${!var:-}"
  [[ -z "$value" ]] && continue
  # On a bridge network, localhost inside the container is the container itself.
  if (( rewrite )); then
    value="$(sed -E 's#://(localhost|127\.0\.0\.1|localhost\.floci\.io)([:/]|$)#://host.docker.internal\2#' <<<"$value")"
  fi
  env_args+=(-e "$var=$value")
done

exec "$engine" run -i --rm "${net_args[@]}" \
  ${env_args[@]+"${env_args[@]}"} "$image" "$@"
