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
#      in a container, an endpoint on localhost is rewritten to host.docker.internal.
# Exit 69: no Docker, Podman or Node 20+ to run it with.
set -euo pipefail

image="${FLOCI_MCP_IMAGE:-floci/floci-mcp}"
passed=(FLOCI_CLOUD FLOCI_MCP_READ_ONLY FLOCI_ENDPOINT FLOCI_AZURE_ENDPOINT FLOCI_GCP_ENDPOINT FLOCI_OCI_ENDPOINT)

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

# Inside the container localhost is the container itself.
env_args=()
for var in "${passed[@]}"; do
  value="${!var:-}"
  [[ -z "$value" ]] && continue
  value="$(sed -E 's#://(localhost|127\.0\.0\.1|localhost\.floci\.io)([:/]|$)#://host.docker.internal\2#' <<<"$value")"
  env_args+=(-e "$var=$value")
done

exec "$engine" run -i --rm --add-host=host.docker.internal:host-gateway \
  ${env_args[@]+"${env_args[@]}"} "$image" "$@"
