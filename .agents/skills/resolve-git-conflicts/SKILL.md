---
name: resolve-git-conflicts
description: Conflict resolution flow — understand the local git conflicts, present a resolution plan and resolve them once the user approves it, asking at the same time whether to stop or continue the operation with `GIT_EDITOR=true`. For rebases, select CI scope based on whether commits will be preserved or squashed. Use it when the repo has unresolved conflicts (rebase, merge, cherry-pick) or the user asks to resolve them.
---

# Resolve Git Conflicts

Resolve conflicts in the local repository. When you present the resolution plan, confirm what comes next once per operation: approve and stop, or approve and continue with `GIT_EDITOR=true`. Approval covers later conflicts and fixes to checks within the agreed scope. If a rebase is in progress, also establish whether the final merge preserves individual commits or squashes them, because this changes when full checks must run. Run the step's checks after staging and continue only when they pass (for a squash-bound rebase, defer full checks until after the rebase completes). Never run `git rebase --skip` or any abort command unless the user explicitly asks.

## When to use

- The repository has unresolved conflicts — during a rebase, merge, or cherry-pick — whether the user asks about them or not.
- The user asks to resolve conflicts, in any phrasing: "fix the merge conflicts", "resolve these", "what's conflicting here?".

## Phase 1 — Understand the problem (read-only)

1. Run `git status` to detect the conflict state (rebase, merge, cherry-pick, etc.) and list conflicted files. If a rebase is in progress, inspect the commits being replayed and determine whether the intended merge strategy is known from the context. If it is not clear whether the commits will be preserved individually or squashed, ask the user in Phase 2; do not infer the eventual merge strategy from the rebase state alone.
2. Inspect `git ls-files -u`, `git diff --cached` and `git diff` before editing. Identify the operation's changes and any unrelated staged or unstaged work. For each conflict:
   - Inspect available index stages with `git show :1:<path>` (common base), `git show :2:<path>` (ours) and `git show :3:<path>` (theirs). Use the actual paths and stages listed, including renamed paths. A stage may be absent, for example when one side deleted the file. Not every conflict has text markers.
   - Identify the commits and intent behind the changes with `git log` and `git show`. During a rebase, stage 2 is the new base plus work already replayed; stage 3 is the commit being replayed. Explain the sides by what they changed, not just by Git's labels.

## Phase 2 — Present the resolution plan

3. **Present a clear plan to the user before touching any file.** For each conflicted file, state:
   - What each side changed and why.
   - Your proposed resolution and the reasoning behind it.
   - How the two sides are combined (both additive → merge; both modify the same code → keep the semantically correct version, merging intent from both sides when clear from code and context).
4. For a rebase, state the CI strategy in the plan:
   - **Preserve individual commits (no squash):** run full CI for the affected modules at each resolved rebase step before continuing. This verifies the steps where Git stopped for conflicts, not every commit replayed automatically.
   - **Squash commits:** do not run full CI at each rebase step. Run full CI once for all affected modules after the rebase completes.

   In either strategy, always perform the conflict-integrity checks in Phase 4.
5. **Ask the user only when genuinely unclear.** Do not ask about anything you can determine yourself from the code, commit messages, or context. Only decisions that are not determinable and change the outcome warrant a question. If rebase strategy is unclear, ask whether commits will be preserved individually or squashed. **Collect all open questions together at the end of the plan.**
6. **Ask for approval together with what comes next.** If the user has not already approved the operation and chosen what to do next, ask open questions, including the rebase strategy when needed, and approval in the same `question` call (in chat if the tool is unavailable): **Approve and stop** (default) or **Approve and continue**. Wait for any missing decision before editing or staging. If the answer approves without choosing, treat it as **Approve and stop** and say so in the report. Record the approved scope and carry it through the operation; ask again only when a new decision would change that scope or the intended behavior.

## Phase 3 — Execute

Apply the agreed resolution to the intended paths. For text conflicts, remove conflict markers. For renames, deletions or binary conflicts, preserve the agreed content and file layout. If a change belongs in a replacement file, port it there rather than reviving the deleted file.

## Phase 4 — Stage, verify and check

7. **Stage only the approved resolution.** Use `git add -- <path>` for a resolved file or `git rm -- <path>` for an agreed deletion. Include both paths of a rename as appropriate. Never stage a whole file containing unrelated edits. Stage only owned hunks where possible; if changes cannot be separated safely, stop and explain. Do not discard or unstage the user's work.
8. **Verify the index before continuing.** Check `git ls-files -u` is empty, inspect resolved text for leftover markers and review `git diff --cached` for the whole step, including automatically merged changes. Check `git diff -- <path>` for each affected path and `git status` for omitted new files. Account for every difference between what checks will read and what Git will commit. Stop if unrelated staged changes would enter the commit or if unstaged changes make verification ambiguous.
9. Select the checks of the modules the step touches based on the operation and the agreed strategy, using the commands the project declares for them (follow its required memory reads), and wait for each run to end without overlapping resource-heavy checks:
   - Rebase preserving individual commits: after each resolved step, run the declared checks for the affected modules before continuing.
   - Rebase that will be squashed: do not run full checks at intermediate steps; defer the declared checks for all affected modules until after the rebase completes.
   - Other operations: run the checks relevant to the resolved step.

   If a run moves to the background, wait for its completion notification instead of polling. When the step touches no code module (documentation only), there is no module check to run; say so in the report. When the project declares no checks, ask the user how to verify instead of inventing commands.
10. If a check fails, pause continuation, report the failure and log path, and diagnose the cause. Fix within the approved scope without asking again. Ask before changing agreed behavior or touching unrelated code. While the operation is still in progress, repeat steps 7–8 after every correction, including changes made by formatters. Rerun failed checks and any checks invalidated by the edits. Recheck the index after checks and before continuing. Never continue with a failed check or an omitted correction. For failures after the rebase ends, follow step 14 instead.

## Phase 5 — Continue the operation

11. When the answer was **Approve and continue** and the required checks for this step passed (conflict-integrity checks for intermediate squash-rebase steps), run the continuation command for the state detected in Phase 1 with `GIT_EDITOR=true`:
    - rebase → `GIT_EDITOR=true git rebase --continue`
    - cherry-pick → `GIT_EDITOR=true git cherry-pick --continue`
    - merge → `GIT_EDITOR=true git merge --continue`
    - any other sequencer (for example `revert`) → its own `--continue`

    `GIT_EDITOR=true` takes the commit message git would ask you to confirm instead of opening an editor.
12. If the command refuses to progress (nothing staged, empty commit, a message it needs to edit), stop and report. Never `--skip` or invent changes; skipping and aborting need an explicit request from the user.
13. If it stops on another conflict, go back to Phase 1 for that step: inspect both sides, explain the resolution and run the required checks. Keep the existing approval and CI strategy. Ask only if the new conflict needs a decision outside the agreed scope or the intended behavior is unclear.
14. When a squash-bound rebase completes, run full CI for all affected modules. If it fails, report the failure and log path, diagnose it and fix only within the approved scope. Rerun failed and affected checks. The rebase has ended: leave subsequent fixes unstaged, do not run `--continue` again, and do not commit or amend without explicit authorization. If checks pass only with local fixes, report the working tree as verified, not the rebased commit.
15. When the operation finishes, or the answer was **Approve and stop**, report and stop.

## Phase 6 — Report

16. Briefly report the agreed resolutions by path, approval, operation state and next action. Distinguish resolved conflicts, staged changes, committed changes and any fixes still outside the commit. State which checks passed, failed or remain deferred and what version they covered. For **Approve and stop**, make clear that Git has not continued and name any pending final CI.
