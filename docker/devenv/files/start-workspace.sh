#!/usr/bin/env bash
#
# Starts the devenv's tmux session from the mounted branch. The image's
# /home/start-tmux.sh runs this file when it carries a start version line
# the image supports.
#
# Start-up variables. Each has a default here, so an unset variable keeps
# the default start; ./manage.sh run-devenv sets none of them. The table in
# docs/technical-guide/developer/devenv.md ("Start-up variables") lists
# every script that reads them.
#
#   PENPOT_DEVENV_SERVICES  a comma list of frontend, storybook, exporter,
#                           backend, mcp, serena; empty for no service at
#                           all. Unset: frontend, storybook, exporter and
#                           backend, plus serena with SERENA_ENABLED=true.
#                           Each service keeps its window index. mcp and the
#                           enable-mcp flag of PENPOT_FLAGS bring each other.
#
# The image runs this file only when the next line names a version it
# supports; change the version when the way the image calls it changes.
# devenv-start-version: 1

sudo chown penpot:users /home/penpot

cd ~;

source ~/.bashrc

PENPOT_TMUX_SESSION="penpot"
PENPOT_TMUX_ATTACH="${PENPOT_TMUX_ATTACH:-true}"

function attach_or_exit() {
    if [ "$PENPOT_TMUX_ATTACH" = "true" ]; then
        exec tmux -2 attach-session -t "$PENPOT_TMUX_SESSION"
    fi

    echo "[start-workspace.sh] tmux session '$PENPOT_TMUX_SESSION' is running detached"
    exit 0
}

if tmux has-session -t "$PENPOT_TMUX_SESSION" 2>/dev/null; then
    echo "[start-workspace.sh] Reusing existing tmux session '$PENPOT_TMUX_SESSION'"
    attach_or_exit
fi

# The selected services, as keys.
declare -A selected=()

if [ -z "${PENPOT_DEVENV_SERVICES+set}" ]; then
    services="frontend,storybook,exporter,backend"
    if [ "${SERENA_ENABLED:-false}" = "true" ]; then
        services+=",serena"
    fi
else
    services="$PENPOT_DEVENV_SERVICES"
fi

IFS=',' read -ra names <<< "$services"
for name in "${names[@]}"; do
    name="${name//[[:space:]]/}"
    case "$name" in
        "") ;;
        frontend|storybook|exporter|backend|mcp|serena) selected[$name]=1 ;;
        *) echo "[start-workspace.sh] Unknown service '$name', skipped" >&2 ;;
    esac
done

# The MCP service and the enable-mcp flag go together: either one brings
# the other. The flag is exported before the tmux server starts, so every
# window sees it.
if echo "${PENPOT_FLAGS:-}" | grep -q "enable-mcp"; then
    selected[mcp]=1
elif [ -n "${selected[mcp]:-}" ]; then
    export PENPOT_FLAGS="${PENPOT_FLAGS:+$PENPOT_FLAGS }enable-mcp"
fi

# The storybook build is compiled by the frontend's watch, so storybook
# brings the frontend with it.
if [ -n "${selected[storybook]:-}" ]; then
    selected[frontend]=1
fi

function wants() {
    [ -n "${selected[$1]:-}" ]
}

# Create the tmux session first so attach-devenv can connect immediately
# even while setup scripts are still running.
tmux -2 new-session -d -s "$PENPOT_TMUX_SESSION"

if wants frontend || wants storybook; then
    echo "[start-workspace.sh] Installing the frontend's dependencies"
    pushd ~/penpot/frontend/
    ./scripts/setup;
    popd
fi

if wants exporter; then
    echo "[start-workspace.sh] Installing the exporter's dependencies"
    pushd ~/penpot/exporter/
    ./scripts/setup;
    popd
fi

# Each service keeps its window index, whatever else is selected. Window 0
# is the session's first window: the frontend's when it is selected.
if wants frontend; then
    tmux rename-window -t "$PENPOT_TMUX_SESSION:0" 'frontend watch'
    tmux select-window -t "$PENPOT_TMUX_SESSION:0"
    tmux send-keys -t "$PENPOT_TMUX_SESSION" 'cd penpot/frontend' enter C-l
    tmux send-keys -t "$PENPOT_TMUX_SESSION" './scripts/watch app' enter
fi

if wants storybook; then
    tmux new-window -t "$PENPOT_TMUX_SESSION:1" -n 'frontend storybook'
    tmux select-window -t "$PENPOT_TMUX_SESSION:1"
    tmux send-keys -t "$PENPOT_TMUX_SESSION" 'cd penpot/frontend' enter C-l
    tmux send-keys -t "$PENPOT_TMUX_SESSION" './scripts/watch storybook' enter
fi

if wants exporter; then
    tmux new-window -t "$PENPOT_TMUX_SESSION:2" -n 'exporter'
    tmux select-window -t "$PENPOT_TMUX_SESSION:2"
    tmux send-keys -t "$PENPOT_TMUX_SESSION" 'cd penpot/exporter' enter C-l
    tmux send-keys -t "$PENPOT_TMUX_SESSION" 'rm -f target/app.js*' enter C-l
    tmux send-keys -t "$PENPOT_TMUX_SESSION" './scripts/watch' enter

    tmux split-window -v -t "$PENPOT_TMUX_SESSION"
    tmux send-keys -t "$PENPOT_TMUX_SESSION" 'cd penpot/exporter' enter C-l
    tmux send-keys -t "$PENPOT_TMUX_SESSION" './scripts/wait-and-start.sh' enter
fi

if wants backend; then
    tmux new-window -t "$PENPOT_TMUX_SESSION:3" -n 'backend'
    tmux select-window -t "$PENPOT_TMUX_SESSION:3"
    tmux send-keys -t "$PENPOT_TMUX_SESSION" 'cd penpot/backend' enter C-l
    tmux send-keys -t "$PENPOT_TMUX_SESSION" './scripts/start-dev' enter
fi

if wants mcp; then
    pushd ~/penpot/mcp/
    ./scripts/setup;
    pnpm run build;
    popd

    tmux new-window -t "$PENPOT_TMUX_SESSION:4" -n 'mcp'
    tmux select-window -t "$PENPOT_TMUX_SESSION:4"
    tmux send-keys -t "$PENPOT_TMUX_SESSION" 'cd penpot/mcp' enter C-l
    tmux send-keys -t "$PENPOT_TMUX_SESSION" './scripts/start-mcp-devenv' enter
fi

if wants serena; then
    if [ -n "${SERENA_UPDATE_VERSION}" ]; then
        # update Serena (use sudo since the initial Serena installation is global; see Dockerfile)
        sudo -E uv tool install -p 3.13 serena-agent@${SERENA_UPDATE_VERSION} --prerelease=allow
    fi
    tmux new-window -t "$PENPOT_TMUX_SESSION:5" -n 'serena'
    tmux select-window -t "$PENPOT_TMUX_SESSION:5"
    tmux send-keys -t "$PENPOT_TMUX_SESSION" "serena start-mcp-server --transport streamable-http --port 14281 --project penpot --context ${SERENA_CONTEXT:-desktop-app} --host 0.0.0.0" enter
fi

# Without the frontend, the first window is an empty shell: it goes when
# another window holds the session.
if ! wants frontend && [ "$(tmux list-windows -t "$PENPOT_TMUX_SESSION" | wc -l)" -gt 1 ]; then
    tmux kill-window -t "$PENPOT_TMUX_SESSION:0"
fi

attach_or_exit
