---
name: resolve-git-conflicts
description: Conflict resolution flow — understand the local git conflicts, present a resolution plan and resolve them once the user approves it, asking at the same time whether to stop or continue the operation with `GIT_EDITOR=true`. Runs the step's checks and continues only when they pass. Use it when the repo has unresolved conflicts (rebase, merge, cherry-pick) or the user asks to resolve them.
---

# Resolve Git Conflicts

Resolve conflicts in the local repository. When you present the resolution plan,
ask for approval and what comes next in the same question: approve and stop, or
approve and continue the operation with `GIT_EDITOR=true`. Run the step's checks
after staging and continue only when they pass. Never run `git rebase --skip` or
any abort command unless the user explicitly asks.

## When to use

- The repository has unresolved conflicts — during a rebase, merge, or
  cherry-pick — whether the user asks about them or not.
- The user asks to resolve conflicts, in any phrasing: "fix the merge
  conflicts", "resolve these", "what's conflicting here?".

## Phase 1 — Understand the problem (read-only)

1. Run `git status` to detect the conflict state (rebase, merge, cherry-pick, etc.) and list conflicted files.
2. For each conflicted (unmerged) file, understand the situation **without modifying anything**:
   - Read the file and identify the conflict markers (`<<<<<<<`, `=======`, `>>>>>>>`).
   - Inspect both sides — `git show <ours>:<file>` and `git show <theirs>:<file>` — plus `git log`/`git show` on the commits involved to understand intent.
   - Identify what each side changed and why, and how they should be combined.

## Phase 2 — Present the resolution plan

3. **Present a clear plan to the user before touching any file.** For each conflicted file, state:
   - What each side changed and why.
   - Your proposed resolution and the reasoning behind it.
   - How the two sides are combined (both additive → merge; both modify the same code → keep the semantically correct version, merging intent from both sides when clear from code and context).
4. **Ask the user only when genuinely unclear.** Do not ask about anything you can determine yourself from the code, commit messages, or context. Only decisions that are not determinable and change the outcome (e.g. conflicting product decisions, which side to discard) warrant a question. **Collect all such questions together in an "Open Questions" section at the end of the plan**, so the user has full context to answer them properly.
5. **Ask for approval together with what comes next.** Ask the open questions, if any, and the approval in the same `question` call (in chat if the tool is unavailable): **Approve and stop** (default) or **Approve and continue**. Wait for the answer before editing, staging, or otherwise modifying anything. When the user asks for changes, rework the plan and ask again. If the answer approves without choosing, treat it as **Approve and stop** and say so in the report.

## Phase 3 — Execute

6. Resolve each conflicted file by editing the file to the agreed merged content and removing all conflict markers.

## Phase 4 — Stage, verify and check

7. **Stage every resolved file** with `git add <file>`. Do not stage unrelated untracked files unless clearly part of the resolution.
8. Verify no conflict markers remain (search for `<<<<<<<` / `>>>>>>>` in resolved files) and that `git status` shows no unmerged paths.
9. Run the checks of the modules the step touches with `./scripts/ci MODULE...`, following `mem:scripts/ci` (entry point: the `local-ci` skill), and wait until the run ends. If the run moves to the background, wait for its completion notification instead of polling. Continue only when every selected task passed. When the step touches no code module (documentation only), there is no module check to run; say so in the report.
10. If any task fails, stop and report the failed `module:task` with its `.ci-logs/` path. Never continue with failing checks.

## Phase 5 — Continue the operation

11. When the answer was **Approve and continue** and every check passed, run the continuation command for the state detected in Phase 1 with `GIT_EDITOR=true`:
    - rebase → `GIT_EDITOR=true git rebase --continue`
    - cherry-pick → `GIT_EDITOR=true git cherry-pick --continue`
    - merge → `GIT_EDITOR=true git merge --continue`
    - any other sequencer (for example `revert`) → its own `--continue`

    `GIT_EDITOR=true` takes the commit message git would ask you to confirm instead of opening an editor.
12. If the command refuses to progress (nothing staged, empty commit, a message it needs to edit), stop and report. Never `--skip` or invent changes; skipping and aborting need an explicit request from the user.
13. If it stops on another conflict, go back to Phase 1 for that step: same read-only analysis, same resolution plan, same approval question and same checks.
14. When the operation finishes, or the answer was **Approve and stop**, report and stop.

## Phase 6 — Report

15. Briefly report the conflict state, how each conflicted file was resolved (and any answers received to open questions), the approval answer, the checks result, and what the continuation did.
