---
name: update-changelog
description: Update the project CHANGES.md from a GitHub milestone, with correct categories and references.
---

# Skill: update-changelog

Use this skill to prepare, refresh, or audit a changelog version.

Read `mem:workflow/updating-changelog` for the rules and follow its **Flow**: collect, review, write, verify. Start with `collect <VERSION>` and keep its JSON snapshot in a private temporary file. Reuse it for the review and checks; collect again if the GitHub data changes.

During review, use only the deterministic rule in `mem:workflow/updating-changelog`: a closed Bug whose parent is a Feature or Enhancement in the same milestone. Show each candidate with links to the Bug and its parent. Do not infer `no changelog` from `develop`, PRE/RC builds, `regression`, `release blocker`, or other evidence. If candidates exist, ask the user before applying labels. After explicit approval, run `python3 scripts/changelog.py dev-only-bugs "<VERSION>" --snapshot "$snapshot" --apply`, then collect a fresh snapshot before writing the changelog.
