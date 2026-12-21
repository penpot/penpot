---
name: create-pr
description: PR flow — open a new PR for the current task branch or update an existing PR's title or description to match the project's PR conventions. Use it when the user asks to open or create a PR, in any phrasing.
---

# Skill: create-pr

Entry point for all GitHub PR work. Follow the project's required memory reads (`AGENTS.md` first). If the project declares a PR workflow in its memories, follow it exactly — its commands, helpers, titles, bodies, merge strategy, and issue linking. Do not restate or second-guess it here. If the project declares none, use the generic steps below with plain `gh`.

## When to Use

- **Open mode** — the user asks to open or create a NEW PR for the current task branch, in any phrasing ("open a PR", "create the pull request", "put this up for review") — or invokes `@create-pr`. → **Open mode** below.
- **Update mode** — the user asks to fix or update an existing PR's title or description. → **Update mode** below.

If the running agent cannot write (for example, the plan agent), say so and stop — this skill needs the build agent.

Opening or updating a PR does not authorize a push. If the command reports that the branch was not pushed, report that blocker. Handle a separate explicit push request under `AGENTS.md`.

For draft PRs, warn that CI may not run on them (check the project's workflow for draft conditions) and only add `--draft` when the user agrees.

## Open mode

1. Write the title and the body following the project's declared PR rules. With no declared rules, mirror the style of recent PRs in the repo, but explain semantically how the implemented behavior change solves the problem and why the approach was chosen — do not repeat the code diff. Use short, structured prose, add a diagram when it explains a flow or decision more clearly, and keep the issue's need distinct from the PR's implementation rationale. Include an `AI-assisted-by` line only when recent PRs carry one. Put the body in a temp file to avoid shell quoting.
2. Decide whether the PR resolves an issue. If it does, include `Closes #NNNN` in the body and link the issue the way the declared workflow says. Plain `gh` keyword linking only works when the base resolved in step 3 is the remote's default branch; for any other base, use the declared explicit linking method, or state that the issue is referenced but not linked. If the user's invocation says `no issue` / `without issue` / `sin issue`, skip the link and apply any no-issue label only when the declared workflow defines one.
3. Run the command — the project's declared helper when it has one; otherwise plain `gh`:

```bash
gh pr create --base <BASE> --head <HEAD> --title "<TITLE>" --body-file /tmp/pr-body.md [--draft]
```

Resolve `<BASE>` in this order: the base the user named, else the base the declared workflow prescribes, else the remote's default branch (`gh repo view --json defaultBranchRef`). Always pass `--head` explicitly — the current branch name, or `<owner>:<branch>` for a published fork branch: omitting it can make `gh` offer to push an unpublished branch or create a fork, and this flow never does either; if the head is not found on the remote, report that blocker. An explicit `--head` can also silently open an older published revision when the remote branch tip differs from your local `HEAD`: before opening, confirm the intended revision is the published one (the user confirms it, or a read-only comparison of local `HEAD` with the remote tip matches) — on a mismatch, report it and stop; never push or silently open the older revision. `--draft` marks the PR as draft.

4. Report the URL from the command's output and stop. If it fails, report the `gh` error as-is; do not add local pre-flight checks.

## Update mode

1. Identify the PR: the number given by the user, or `gh pr list --head <branch>`.
2. Write the new title and/or body following the project's declared PR rules. Preserve each model attribution using the same rules as in Open mode.
3. Apply and verify:

```bash
gh pr edit <NUMBER> --repo <owner>/<repo> --title "<TITLE>" --body-file /tmp/pr-body.md
gh pr view <NUMBER> --repo <owner>/<repo> --json title,body
```

If the updated body contains `Closes #NNNN` and the declared workflow defines a linking command, run it; otherwise the keyword is the link only when the PR's base is the remote's default branch — for any other base, say the issue is referenced but not linked.

4. Report and stop.

## User context

Extra context in the user's invocation (the message that triggered this skill) plays the role command arguments play elsewhere: overrides such as `no issue` / `without issue`, an explicit base branch (`from origin/<base>`), a PR number for Update mode, and so on.
