#!/usr/bin/env bash
set -euo pipefail
# Only /review is accepted. It runs OpenCode with the repository defaults.
command=$(jq -r '(.comment.body // .review.body // "") |
  if test("^/review(?=\\s|$)") then "/review" else empty end' "$GITHUB_EVENT_PATH")
[[ -n $command ]] || exit 0
# The OpenCode GitHub agent looks for /review in the PR conversation.
mention=$command
user=$(jq -r '.comment.user.login // .review.user.login' "$GITHUB_EVENT_PATH")
access=$(gh api "repos/$GITHUB_REPOSITORY/collaborators/$user/permission" --jq .permission)
case "$access" in admin|maintain|write) ;; *) echo "Write access required."; exit 1 ;; esac

provider=opencode
model=${DEFAULT_GO_MODEL#opencode-go/}
effort=$DEFAULT_GO_EFFORT
if [[ ! $model =~ ^[a-z0-9]+([.-][a-z0-9]+)*$ || ! $effort =~ ^(default|minimal|low|medium|high|xhigh|max)$ ]]; then
  echo "Invalid model or effort for $provider."; exit 1
fi
model="opencode-go/$model"
pr=$(jq -r '.pull_request.number // .issue.number' "$GITHUB_EVENT_PATH")
data=$(gh api "repos/$GITHUB_REPOSITORY/pulls/$pr")
head=$(jq -r .head.sha <<< "$data")
# A fork can supply a diff, but never the checkout that loads plugins or runs checks.
checkout=$(jq -r --arg repo "$GITHUB_REPOSITORY" 'if .head.repo.full_name == $repo
  then .head.sha else .base.sha end' <<< "$data")
native=false
if [[ $GITHUB_EVENT_NAME == issue_comment ]]; then
  native=$(jq -r --arg repo "$GITHUB_REPOSITORY" '.head.repo.full_name == $repo' <<< "$data")
fi
printf '%s\n' "provider=$provider" "model=$model" "effort=$effort" "pr=$pr" \
  "head=$head" "checkout=$checkout" "native=$native" "mention=$mention" >> "$GITHUB_OUTPUT"
