#!/usr/bin/env bash
# Maps a git ref to the single name an environment is known by: its directory
# in the state repository, its namespace and its hostname.
#
# Deterministic, so deploying the same branch twice updates one environment
# instead of leaving a second one behind.
set -euo pipefail

ref="${1:?usage: preview-env-name.sh <ref> | --reserved}"

# Each of these already answers on the preview domain, and qa is a shared
# environment people are working in. Destroying reads the list back out of
# here so the two cannot drift apart.
reserved="registry argocd qa"

if [ "$ref" = "--reserved" ]; then
  printf '%s\n' "$reserved"
  exit 0
fi

# What binds is the namespace, preview-<name>, capped at 63 characters, and
# the instance label that carries the same string.
#
# It binds only because the template sets fullnameOverride, which stops the
# chart from naming its services preview-<name>-penpot-admin-console. Drop
# that line and services become the limit instead, at 34.
limit=55
truncated_limit=47

name=$(printf '%s' "$ref" |
  tr '[:upper:]' '[:lower:]' |
  sed -E 's#[^a-z0-9-]+#-#g; s#-+#-#g; s#^-+##; s#-+$##')

if [ -z "$name" ]; then
  echo "::error::'$ref' leaves no characters usable in a hostname" >&2
  exit 1
fi

if [ "${#name}" -gt "$limit" ]; then
  # Truncating alone would collide between long branches sharing a prefix.
  suffix=$(printf '%s' "$ref" | sha1sum | cut -c1-7)
  name="$(printf '%s' "${name:0:$truncated_limit}" | sed -E 's#-+$##')-${suffix}"
fi

for r in $reserved; do
  if [ "$name" = "$r" ]; then
    echo "::error::'$name' is reserved; deploy this branch under another name" >&2
    exit 1
  fi
done

printf '%s\n' "$name"
