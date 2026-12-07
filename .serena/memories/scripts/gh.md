# GitHub operations helper

`scripts/gh.py` is a multi-purpose CLI for querying the penpot/penpot GitHub
repository via GraphQL and REST APIs through the authenticated `gh` CLI.

## When to use

- Listing issues in a milestone (for changelog generation).
- Finding issues with no milestone.
- Fetching PR details by number or by milestone.
- Comparing milestone issues against CHANGES.md to find missing entries.
- Explicitly linking a GitHub issue to a pull request.
- Creating an issue with its Issue Type set in a single command.
- Creating a pull request with optional issue linking in a single command.
- Listing or inspecting GitHub Security Advisories (GHSA).
- Fetching issue comments (the `## Breaking change note` markdown for the changelog).

## Prerequisites

- `gh` CLI authenticated (`gh auth status`).
- Python 3.8+.

## Subcommands

### `issues`

List issues in a milestone, with filtering by state, labels, and project status.

```bash
# Closed issues in a milestone (default)
python3 scripts/gh.py issues "2.16.0"

# All issues in a milestone
python3 scripts/gh.py issues "2.16.0" --state all

# Issues with no milestone
python3 scripts/gh.py issues none
python3 scripts/gh.py issues none --state open

# Filter by label (include only)
python3 scripts/gh.py issues "2.16.0" --label "bug"
python3 scripts/gh.py issues "2.16.0" --label "bug,regression"

# Exclude by label
python3 scripts/gh.py issues "2.16.0" --exclude "no changelog"

# Show only issues NOT yet in CHANGES.md
python3 scripts/gh.py issues "2.16.0" --compare CHANGES.md
```

**Default filters** (override with flags):
- Issues with type "Task" are excluded (`--include-tasks` to keep them).
- Issues with "Rejected" project status are excluded (`--include-rejected` to keep them).

Every issue entry carries `assignees` (logins) and `projects` (board titles); every PR entry carries `assignees`.

**Output**: JSON array to stdout; progress to stderr.

### `prs`

Fetch PR details by number or by milestone. Every entry includes a `milestone` field (title or null).

```bash
# Fetch specific PRs
python3 scripts/gh.py prs 9179 9204 9311

# Read PR numbers from file
python3 scripts/gh.py prs --file prs.txt

# Read PR numbers from stdin
cat prs.txt | python3 scripts/gh.py prs --stdin

# All PRs in a milestone (default: merged only)
python3 scripts/gh.py prs --milestone "2.16.0"

# All PRs in a milestone (all states)
python3 scripts/gh.py prs --milestone "2.16.0" --state all
```

**Output**: JSON array to stdout; progress to stderr.

### `issue`

Fetch issue details by number in batches of 50 (same input styles as `prs`: numbers, `--file`, `--stdin`). No filters. A dead number fails its whole batch (unlike PRs, issues error instead of resolving to null), so the batch falls back to one-by-one lookups and reports misses as `{"number", "error": "not_found"}`. Any other failure aborts.

**Output**: JSON array to stdout; progress to stderr. Each issue carries the shared issue fields plus `body` and `parent` (`number`, `issue_type`, `milestone`, or null); `changelog.py dev-only-bugs` reads both.

### `comments`

Fetch every comment of one or more issues via REST (paginated, 100 per page), oldest first. Same input styles as `issue`: numbers, `--file`, `--stdin`.

```bash
python3 scripts/gh.py comments 11235 11236
```

**Output fields per comment**: `issue`, `id`, `author`, `created_at`, `body`. JSON array to stdout; progress to stderr. `changelog.py boom` reads the `## Breaking change note` comment from this output.

### `link-issue`

Explicitly assign a GitHub issue to a pull request:

```bash
python3 scripts/gh.py link-issue <ISSUE_NUMBER> <PR_NUMBER>
# Short alias: python3 scripts/gh.py link <ISSUE_NUMBER> <PR_NUMBER>
```

The command resolves both node IDs and calls `addCloseIssueReferences`. It trusts the successful mutation instead of re-querying, because GitHub does not reliably report mutation-created links through `closedByPullRequestsReferences(userLinkedOnly: true)`. It is safe to rerun and works for merged PRs. It does not guarantee the issue stays open: adding `Closes #N` to the body of an already-merged PR closed the issue immediately when tried (#12896 / PR #12067, 2026-11-09). JSON goes to stdout; progress and errors go to stderr; a missing issue/PR or a failed mutation exits non-zero.

### `create-issue`

Create an issue and set its Issue Type in one command. `gh issue create` cannot set the type, so the script runs `gh issue create` (always with `--project Main` by default) and then two GraphQL calls: one to get the issue's node ID and one `updateIssue` mutation to set the type. The issue number is parsed from the URL returned by `gh issue create`.

```bash
python3 scripts/gh.py create-issue \
  --type task \
  --title "Expand backend email tests" \
  --body-file /tmp/issue-body.md

# Optional label (comma-separated); no --milestone (set it later if needed)
python3 scripts/gh.py create-issue --type bug --title "..." \
  --body-file /tmp/issue-body.md --label "breaking change"
```

`--type` is a name from the Issue Type table in `mem:workflow/creating-issues` (`bug`, `enhancement`, `feature`, `task`, `question`, `docs`, `epic`); it is case-insensitive and the ID mapping lives in `ISSUE_TYPE_IDS` in `scripts/gh.py`. The command prints JSON with `number`, `url`, `title` and `issue_type` to stdout, and progress to stderr. If the type assignment fails after creation, the issue is left in place and the error reports its number and URL so it can be fixed by hand. This shortcut does not replace the workflow in `mem:workflow/creating-issues`: title derivation, body templates and verification still follow that memory.

**Output**: JSON object on stdout; progress and errors on stderr. A bad type, a `gh` failure, or a type that was not applied exits non-zero.

### `create-pr`

Create a pull request and optionally link its issue in one command.

```bash
python3 scripts/gh.py create-pr \
  --title "Expand backend email tests" --body-file /tmp/pr-body.md \
  [--issue 13202] [--base staging] [--head issue-13202] \
  [--project Main] [--draft]
```

`gh pr create` is run with `--repo penpot/penpot`, `--base`, `--head`,
`--title`, `--project` (default `Main`) and `--body-file`, plus `--draft`
when requested.
`--base` defaults to `detect_target_branch()`, a port of
`scripts/detect-target-branch` that uses `git name-rev` plus a graph-walk
fallback; it is local-only and needs no network. When several branches point
at the same commit, one published to a remote (`refs/remotes/*/<name>`) beats
a local-only one, then `staging`/`develop`/`main` beat the rest: a stale local
branch can alias the integration branch. It strips trailing `~`/`^` suffixes
and `remotes/<remote>/`, `heads/`, `refs/heads/` and `tags/` prefixes, then
checks the result is a local branch. If it is not, the command fails with
`detected base '<name>' is not a local branch; pass --base explicitly`, and the
caller retries with that `--base`. Pass `--base` to override the detection.
`--head` defaults to the current branch; when the branch's push remote
(`branch.<name>.remote`, `origin` when unset) is a GitHub fork, the value
becomes `<owner>:<branch>`, because `gh` looks for a bare head in the base
repository. An explicit `--head` is passed as-is. The PR number is parsed
from the URL returned by `gh`. The URL is printed to stderr immediately, before
any issue linking. When `--issue N` is given, the command calls
`link_issue_to_pr(N, PR)` after creation; a failure there leaves the PR in
place and exits non-zero with the URL in the error message.

**Output**: JSON object on stdout with `number`, `url`, `title`, `base`,
`head` and `linked_issue`; progress and errors on stderr. A blank title, an
undetectable base, a URL without a number or a `gh` failure exits non-zero.
The command does not check authentication or push state: `gh` reports those
errors itself. Keep `scripts/detect-target-branch` and `detect_target_branch`
in sync — the heuristic is implemented twice by decision.

### `advisories`

List or inspect GitHub Security Advisories for the repository.

```bash
# List all advisories (summary view)
python3 scripts/gh.py advisories

# Filter by severity
python3 scripts/gh.py advisories --severity critical

# Filter by state
python3 scripts/gh.py advisories --state triage

# Filter by patched version declared in the advisory
python3 scripts/gh.py advisories --patched-version 2.19.1

# Get full detail for a single advisory
python3 scripts/gh.py advisories GHSA-xvj6-fh9w-gjw7
```

**Summary output fields**: ghsa_id, cve_id, severity, cvss_score, state, summary, cwes, published_at, closed_at, url.

**Detail output** (single advisory) adds: description, vulnerabilities (package, version ranges), credits, timestamps.

`--patched-version` filters the raw advisories before formatting: the match is an exact token of `vulnerabilities[*].patched_versions` (split on `,`/`;`), so `2.19.1` never matches `2.19.10`. Every state is included (`triage`, `draft`, `published`, `closed`, `withdrawn`). The raw `vulnerabilities` stay internal to the filter: the list output keeps the summary schema.

The repository security-advisories endpoint uses cursor pagination (`before`/`after`), not numeric `page` pagination. Observed failure: `page=1` and `page=2` both returned the same 100 advisories, so a length-based loop never ended. `fetch_advisories` must use `gh api --paginate --slurp` so the GitHub CLI follows the response `Link` headers and returns page arrays for flattening. Do not hand-increment `page`.

**Output**: JSON to stdout; progress to stderr.

## Key principles

- `issues --compare` collects every `#NNNN` token in the file regardless of its link target, so a same-numbered reference to another tracker (e.g. `[Taiga #12312](...)`) or an inline prose number falsely marks that GitHub issue as already listed; verify against `changelog.py cross-ref` when a number collides.
- Changelog-specific checks (merge-status verification, milestone-vs-changelog cross-reference, anomaly report) live in `scripts/changelog.py`, which calls this script via subprocess — see `mem:scripts/changelog`.

- All output is JSON — pipe into `jq` or other tools for further processing.
- Transient HTTP 504 responses from `gh` are retried automatically (3 attempts, 5s/15s backoff); any other error fails fast with no retry.
- Milestone lookup is by exact title match.
- `issues` subcommand auto-paginates (100 items per page).
- `prs` subcommand batches PR number lookups (50 per GraphQL query).
