#!/usr/bin/env bash
set -euo pipefail

scripts=$(cd -- "$(dirname -- "$0")" && pwd)
review="$RUNNER_TEMP/review"
mkdir -p "$review"

# Force a read-only Serena session with no shell or Python execution. The
# reviewed checkout can carry its own .serena/project.yml, so override the
# relevant settings locally instead of relying on its context and config.
mkdir -p .serena
rm -f .serena/project.local.yml
cat > .serena/project.local.yml <<'YAML'
agent_interface: tools
read_only: true
fixed_tools: []
included_optional_tools: []
excluded_tools:
  - execute_shell_command
included_apis: []
excluded_apis:
  - shell
YAML

python3 "$scripts/render-mcp-config.py" "${PROVIDER,,}" > "$review/mcp.json"
