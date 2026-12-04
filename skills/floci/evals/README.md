# Evals for the floci skill

Each folder is one test case in the layout `claude plugin eval` reads: `prompt.md` (run
settings, then the prompt), `case.yaml` (the expected outcome) and `graders/` (one checked
statement per file).

The MCP cases depend on the machine's state, which neither the prompt nor the CLI sets up.
Prepare it before a run, and keep the agent away from your real Claude Code configuration by
putting a stand-in `claude` command first on its PATH that records `claude mcp add` instead of
applying it.

| Case | Machine state |
|------|---------------|
| `mcp-setup-podman-only` | Docker not reachable (a stand-in `docker` that fails as if the daemon were stopped), Podman running, the `floci/floci-mcp` image available to Podman, no floci MCP server registered |
| `mcp-setup-plugin-present` | The floci plugin's MCP server connected, so its tools are `mcp__plugin_floci_floci__*`, and `claude mcp list` shows `plugin:floci:floci` |
| `mcp-tools-list-buckets` | A `floci` MCP server registered (tools `mcp__floci__*`), and the AWS emulator running with one bucket: `floci aws start`, then `aws s3 mb s3://eval-bucket-1` against it |

First run (2026-12-03, against the skill before and after the MCP review fixes): 9 of 9 checks
passed with the fixes, 8 of 9 without. Only the Podman case told the two apart: without the
fixes the helper did not know Podman and registered for one project only.
