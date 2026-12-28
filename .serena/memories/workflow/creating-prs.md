# Creating Pull Requests

PR only on explicit request.

## Branch Naming

- Primary: `issue-NNNN` — one branch per GitHub issue (e.g. `issue-11525`).
- No issue: free-form descriptive name, dash-separated, no slashes (e.g. `fix-ellipse-icon-typo`, `feat-auto-link-libraries`).
- If the user already created the branch, use it as-is — never rename.

## Target Branch

The `create-pr` shortcut detects the base branch automatically: it ports the heuristic of `scripts/detect-target-branch` into `detect_target_branch()` in `scripts/gh.py` (local commit graph, no remote/network), usually yielding `staging` or `develop`. When several branches point at the same commit, it prefers one published to a remote and then `staging`/`develop`/`main`, so a stale local branch cannot win. Do not ask the user for the target branch unless the command fails. Pass `--base` only when the detected branch is not the one wanted; explicit user context overrides the detection. If detection fails with `detected base '<name>' is not a local branch; pass --base explicitly`, rerun with `--base <name>` using the name from the error; do not ask the user and do not add pre-flight checks for this case.

The head is the current branch. When it is pushed to a fork, the command prefixes it with the fork owner (`<owner>:<branch>`) using the branch's push remote, because `gh` looks for a bare head in the base repository. An explicit `--head` is passed as-is.

## Metadata

Always add the PR to the Main project (`--project "Main"`) unless the user explicitly requests a different project.

## Title Format

PR titles follow commit title conventions:

```
:emoji: Subject line (imperative, capitalized, no period, <=80 chars)
```

See `mem:workflow/creating-commits` for emoji codes. Squash merge uses the PR title as the final commit subject, so title format matters.

## Merge Strategy

Policy: `CONTRIBUTING.md` → "Merging", under "Pull Requests".

- Squash merge is the default, so the PR's own commits never reach `main` and the PR title becomes the landed subject.
- A regular merge is possible on request only. The request is the **first line** of the PR body, above the `**Note:**` line: `> **Merge:** do not squash; each commit is self-contained.`
- Ask for it only when every commit on the branch is self-contained (builds and passes lint on its own). Default to squash unless the user asks for the opposite.

## Description Body

Include concise sections covering the problem, the semantic behavior change, the rationale for the chosen solution, and relevant implications. An issue describes the need and desired outcome from the user or system perspective; the PR explains the implemented change and its decisions. Keep the shared context concise and do not copy implementation rationale into the issue.

PR descriptions follow this structure:

```markdown
**Note:** This PR was created with AI assistance.

## Context and problem

<how things worked before and the problem, limitation, or risk that motivated the change, focused on its effect for users or the system>

## Behavioral change

<what behavior is removed, added, or changed and how that solves the problem, described semantically rather than as a code or file inventory>

## Rationale

<why this approach was chosen and the important reasons, constraints, or alternatives behind it>

## Implications

<relevant effects on users, compatibility, migration, rollout, operations, or future work; clarify out-of-scope areas when useful>
```

Use short paragraphs and clear headings rather than long lists. Add a diagram when it explains a flow, relationship, or complex decision more clearly than prose. Do not repeat details visible in the code tab. Also include related GitHub issues (`Closes #NNNN` for issues resolved by the PR, `Relates to #NNNN` for context); use the explicit issue assignment process below for each `Closes` issue. For security fixes labelled `pr pt`, include the advisory as a markdown link or its GHSA id on its own line after a short label (`Fixes GHSA-…`, `Security advisory: GHSA-…`); the changelog generator ignores ids mentioned only in passing. Include screenshots or recordings for UI-visible changes, relevant verification and residual risk, and breaking changes or migration notes when applicable.

The "Note:" line is required at the top. Adjust if this is a manual (non-AI) PR. When the PR requests a regular merge instead of a squash merge, its `**Merge:**` line goes above the `**Note:**` line (see Merge Strategy). For AI-assisted work, include one `AI-assisted-by:` trailer per model that worked on the branch, using the canonical model ID rules in `mem:workflow/creating-commits`. Preserve the attributions when updating a PR.

## Writing Principles

- **Write for humans.** The diff shows what changed. The description explains why.
- **Explain the semantic change.** Describe the problem, behavior change, rationale, and relevant implications; do not restate the code diff.
- **Structure for scanning.** Prefer short paragraphs under clear headings; use compact bullets only when they make several points easier to compare.
- **Use diagrams when useful.** A flow, relationship, or complex decision may be clearer as a diagram than as prose.
- **No manual line wraps.** Markdown renders adapting to the viewport; hard-wrapped lines degrade rendering. One line per paragraph or bullet, however long. This applies to PR descriptions and to PR/issue comments and review replies alike.
- **Skip the obvious.** Don't explain what `git diff` already shows.

### What NOT to Include

- ❌ List of files changed (visible in diff)
- ❌ Step-by-step test instructions already covered by CI; do summarize relevant verification and residual risk
- ❌ Screenshots unless UI-visible
- ❌ Migration notes unless breaking changes
- ❌ Regression fixes introduced during the PR (they're part of the development process, not the feature)

## Explicit Issue Assignment

- For each GitHub issue that a PR resolves, run `python3 scripts/gh.py link-issue <ISSUE_NUMBER> <PR_NUMBER>` after creating or editing the PR. Do not rely on `Closes #NNNN` in the body; it is only human-readable context.
- The command calls `addCloseIssueReferences` and trusts the successful mutation: GitHub does not reliably report mutation-created links back through `closedByPullRequestsReferences(userLinkedOnly: true)`, so the command exits non-zero only when a link target is missing or the mutation fails. It is safe to rerun and also works for an already merged PR. Do not rely on it to keep the issue open: adding `Closes #N` to the body of an already-merged PR closed the issue immediately when tried (#12896 / PR #12067, 2026-11-09).
- Skip this process for `Relates to #NNNN` and Taiga references, which do not represent a closing relationship.
- Merges into `develop` close linked issues through GitHub's closing references. Merges into any other branch are closed by `.github/workflows/issues-close-on-merge.yml` with `stateReason: COMPLETED`, which then triggers `issues-triage.yml` to move the board card. It skips issues already closed and issues linked from other repositories; rerun it with `workflow_dispatch` and `pr_number` to recover a missed close.

## Before Opening

- Follow `mem:workflow/creating-commits` for commits
- Run the focused tests/lints appropriate to touched modules.
- If the PR touches component behavior (sync, swaps, variants, overrides), run the generative tests of common and the frontend first: CI skips them. Commands and scope in `mem:common/testing`.
- A PR or review request does not authorize a push. Handle a separate explicit push request under the rules in `AGENTS.md`, including the `--force-with-lease` requirement for a remote rewrite.
- When the user says the code is already pushed, trust that — do not verify remote branch existence via `git ls-remote` or `git fetch`.

## Creating the PR

Write the body to a temp file and run the shortcut. It detects the base, runs `gh pr create` with `--project Main`, parses the PR number and, with `--issue N`, creates the explicit issue link (see `mem:scripts/gh`):

```bash
cat > /tmp/pr-body.md << 'PR_BODY'
<body content here>
PR_BODY

python3 scripts/gh.py create-pr \
  --title "<title>" --body-file /tmp/pr-body.md \
  [--issue NNNN] [--base <branch>] [--project <project>]

rm -f /tmp/pr-body.md
```

If the invocation says `no issue` / `without issue` / `sin issue`, pass no `--issue` and, after creation, add the `no issue required` label with `gh pr edit <NUMBER> --repo penpot/penpot --add-label "no issue required"` — a non-draft PR with neither a linked issue nor that label fails `Require Linked Issue`.

Do not pre-check authentication, push state or an existing PR: the command and `gh` report those errors. If the command reports that the branch was not pushed, report that blocker. Do not infer authorization to push from the PR request.
