#!/usr/bin/env bash

set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
SCRIPT="${SCRIPT_DIR%/tests}/files/select-worktree"
TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

mkdir -p "$TMP_DIR/bin" "$TMP_DIR/home/workdir" "$TMP_DIR/home/penpot"
printf '%s\n' 'include /etc/nginx/penpot-checkout.conf;' > "$TMP_DIR/nginx.conf"
printf '%s\n' 'set $penpot_checkout "/previous";' > "$TMP_DIR/active.conf"

cat > "$TMP_DIR/bin/privilege" <<'EOF'
#!/usr/bin/env bash
if [[ "${FAIL_STAGING_INSTALL:-}" == "1" && "$1" == "install" ]]; then
    exit 1
fi
if [[ "${FAIL_STAGING_MOVE:-}" == "1" && "$1" == "mv" ]]; then
    exit 1
fi
exec "$@"
EOF

cat > "$TMP_DIR/bin/nginx" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
if [[ "$1" == "-t" ]]; then
    exit "${NGINX_TEST_STATUS:-0}"
fi
if [[ "$1" == "-s" && "$2" == "reload" ]]; then
    if [[ -n "${NGINX_RELOAD_STATUS:-}" && ! -e "$NGINX_RELOAD_MARKER" ]]; then
        : > "$NGINX_RELOAD_MARKER"
        exit "$NGINX_RELOAD_STATUS"
    fi
    exit 0
fi
exit 2
EOF

chmod +x "$TMP_DIR/bin/privilege" "$TMP_DIR/bin/nginx"

make_checkout() {
    local path="$1"
    local include_bundle="${2:-yes}"
    mkdir -p "$path/frontend/resources/public/js"
    : > "$path/.git"
    : > "$path/frontend/resources/public/index.html"
    if [[ "$include_bundle" == "yes" ]]; then
        : > "$path/frontend/resources/public/js/main.js"
    fi
}

assert_eq() {
    local expected="$1"
    local actual="$2"
    local message="$3"

    if [[ "$expected" != "$actual" ]]; then
        echo "FAIL: $message: expected '$expected', got '$actual'" >&2
        exit 1
    fi
}

assert_fails() {
    local message="$1"
    shift

    if "$@" >/dev/null 2>&1; then
        echo "FAIL: $message: expected command to fail" >&2
        exit 1
    fi
}

assert_no_staging_files() {
    if compgen -G "$ACTIVE_CHECKOUT_CONFIG.*" >/dev/null; then
        echo "FAIL: unexpected staged checkout config file remains" >&2
        exit 1
    fi
}

source "$SCRIPT"

DEFAULT_CHECKOUT="$TMP_DIR/home/penpot"
WORKDIR_ROOT="$TMP_DIR/home/workdir"
NGINX_CONFIG="$TMP_DIR/nginx.conf"
ACTIVE_CHECKOUT_CONFIG="$TMP_DIR/active.conf"
NGINX_BIN="$TMP_DIR/bin/nginx"
PRIVILEGE_CMD="$TMP_DIR/bin/privilege"

make_checkout "$DEFAULT_CHECKOUT"
make_checkout "$WORKDIR_ROOT/priority"
make_checkout "$WORKDIR_ROOT/worktrees/priority"
make_checkout "$WORKDIR_ROOT/worktrees/index-only" no-bundle
mkdir -p "$WORKDIR_ROOT/feature"
: > "$WORKDIR_ROOT/feature/.git"
make_checkout "$WORKDIR_ROOT/worktrees/feature"
mkdir -p "$WORKDIR_ROOT/not-a-checkout"
make_checkout "$TMP_DIR/outside"
make_checkout "$WORKDIR_ROOT/unsafe \"checkout"
make_checkout "$DEFAULT_CHECKOUT/.worktrees/review" no-bundle
make_checkout "$DEFAULT_CHECKOUT/.worktrees/feature"
resolved="$(resolve_checkout penpot)"
assert_eq "$DEFAULT_CHECKOUT" "$resolved" "default checkout takes priority"

resolved="$(resolve_checkout priority)"
assert_eq "$WORKDIR_ROOT/priority" "$resolved" "direct checkout takes priority"

resolved="$(resolve_checkout feature)"
assert_eq "$WORKDIR_ROOT/feature" "$resolved" "checkout without index or bundle takes priority"

resolved="$(resolve_checkout index-only)"
assert_eq "$WORKDIR_ROOT/worktrees/index-only" "$resolved" "worktree with an index but no bundle is accepted"

resolved="$(resolve_checkout review)"
assert_eq "$DEFAULT_CHECKOUT/.worktrees/review" "$resolved" "worktree in the default checkout's .worktrees is accepted"

resolved="$(resolve_checkout feature)"
assert_eq "$WORKDIR_ROOT/feature" "$resolved" "the workdir takes priority over .worktrees"

ln -s "$TMP_DIR/outside" "$DEFAULT_CHECKOUT/.worktrees/escape-checkout"
assert_fails "checkout symlink escaping .worktrees" resolve_checkout escape-checkout

ln -s "$TMP_DIR/outside" "$WORKDIR_ROOT/worktrees/escape"
ln -s "$WORKDIR_ROOT/unsafe \"checkout" "$WORKDIR_ROOT/worktrees/unsafe"
assert_fails "invalid checkout name" resolve_checkout '../feature'
assert_fails "unknown checkout" resolve_checkout missing
assert_fails "directory without Git metadata" resolve_checkout not-a-checkout
assert_fails "checkout symlink escaping workdir" resolve_checkout escape
assert_fails "checkout path unsafe for Nginx config" resolve_checkout unsafe

WORKDIR_ROOT="$TMP_DIR/home/escape-workdir"
mkdir -p "$WORKDIR_ROOT"
mkdir -p "$TMP_DIR/outside-worktrees"
make_checkout "$TMP_DIR/outside-worktrees/escape-root"
ln -s "$TMP_DIR/outside-worktrees" "$WORKDIR_ROOT/worktrees"
assert_fails "worktrees root symlink escaping workdir" resolve_checkout escape-root
WORKDIR_ROOT="$TMP_DIR/home/workdir"

saved_checkout="$DEFAULT_CHECKOUT"
DEFAULT_CHECKOUT="$TMP_DIR/home/escape-checkout"
make_checkout "$DEFAULT_CHECKOUT"
make_checkout "$TMP_DIR/outside-dot-worktrees/escape-dot"
ln -s "$TMP_DIR/outside-dot-worktrees" "$DEFAULT_CHECKOUT/.worktrees"
assert_fails ".worktrees symlink escaping the checkout" resolve_checkout escape-dot
DEFAULT_CHECKOUT="$saved_checkout"

export NGINX_TEST_STATUS=1
previous_config="$(cat "$ACTIVE_CHECKOUT_CONFIG")"
assert_fails "invalid candidate Nginx config" select_checkout feature
assert_eq "$previous_config" "$(cat "$ACTIVE_CHECKOUT_CONFIG")" "test failure preserves active config"

export NGINX_TEST_STATUS=0
export FAIL_STAGING_INSTALL=1
assert_fails "staging install failure" select_checkout feature
assert_eq "$previous_config" "$(cat "$ACTIVE_CHECKOUT_CONFIG")" "staging failure preserves active config"
assert_no_staging_files
unset FAIL_STAGING_INSTALL

export FAIL_STAGING_MOVE=1
assert_fails "staging rename failure" select_checkout feature
assert_eq "$previous_config" "$(cat "$ACTIVE_CHECKOUT_CONFIG")" "rename failure preserves active config"
assert_no_staging_files
unset FAIL_STAGING_MOVE

export NGINX_RELOAD_STATUS=1
export NGINX_RELOAD_MARKER="$TMP_DIR/reload-failed"
assert_fails "failed Nginx reload" select_checkout feature
assert_eq "$previous_config" "$(cat "$ACTIVE_CHECKOUT_CONFIG")" "reload failure restores active config"

unset NGINX_RELOAD_STATUS
select_checkout feature >/dev/null
assert_eq "set \$penpot_checkout \"$WORKDIR_ROOT/feature\";" \
    "$(cat "$ACTIVE_CHECKOUT_CONFIG")" "successful selection updates active config"

echo "select-worktree tests passed"
