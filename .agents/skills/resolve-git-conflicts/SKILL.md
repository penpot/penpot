---
name: resolve-git-conflicts
description: Conflict resolution flow — understand the local git conflicts, present a resolution plan, and resolve them after the user approves it, then ask whether to stop or continue the rebase, cherry-pick or merge with `GIT_EDITOR=true`; on request, keep continuing on its own. Use it when the repo has unresolved conflicts (rebase, merge, cherry-pick) or the user asks to resolve them.
---

# Resolve Git Conflicts

Resolve conflicts in the local repository. Once the resolved files are staged,
ask whether to stop or continue the operation with `GIT_EDITOR=true`; on
request, keep continuing on its own for the rest of the sequence. Never run
`git rebase --skip` or any abort command unless the user explicitly asks.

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
5. **Wait for the user to accept the plan** (and answer any open questions) before editing, staging, or otherwise modifying anything.

## Phase 3 — Execute

6. Resolve each conflicted file by editing the file to the agreed merged content and removing all conflict markers.

## Phase 4 — Stage and verify

7. **Stage every resolved file** with `git add <file>`. Do not stage unrelated untracked files unless clearly part of the resolution.
8. Verify no conflict markers remain (search for `<<<<<<<` / `>>>>>>>` in resolved files) and that `git status` shows no unmerged paths.

## Phase 5 — Decide whether to finish the step

9. Once every file is staged and verified, ask with the `question` tool (in chat if the tool is unavailable), in this order:
   - **Stop here** (default): report and leave the operation paused.
   - **Continue**: run the continuation command once.
   - **Continue always**: run it, and stop asking this question for the rest of the sequence. Each new conflict still gets its resolution plan and the user's approval.
10. Pick the continuation command from the state detected in Phase 1:
    - rebase → `GIT_EDITOR=true git rebase --continue`
    - cherry-pick → `GIT_EDITOR=true git cherry-pick --continue`
    - merge → `GIT_EDITOR=true git merge --continue`
    - any other sequencer (for example `revert`) → its own `--continue`

    `GIT_EDITOR=true` takes the commit message git would ask you to confirm instead of opening an editor.
11. If the command refuses to progress (nothing staged, empty commit, a message it needs to edit), stop and report. Never `--skip` or invent changes; skipping needs an explicit request from the user.
12. If it stops on another conflict, go back to Phase 1 for that step: same read-only analysis, same resolution plan and approval.
13. When the operation finishes, report what it applied and any message git took as is, then stop.

## Phase 6 — Report

14. Briefly report the conflict state, how each conflicted file was resolved (and any answers received to open questions), and what the continuation did.
