---
name: create-issue
description: Create or update GitHub issues (from PR, from draft body, retitle existing). Routes to the canonical flow in `mem:workflow/creating-issues`.
slash: true
---

# Skill: create-issue

Entry point for all GitHub issue work. All rules (title derivation, metadata,
body templates, Issue Type IDs), all flows, and all `gh` / GraphQL commands
live in `mem:workflow/creating-issues` (file:
`.serena/memories/workflow/creating-issues.md`). This skill routes to the
right flow.

## When to Use

- **Create from PR** — PR exists; the issue is the changelog/release unit, and the PR documents the implementation. The issue describes the problem and desired outcome from the user or system perspective; the PR explains the implemented behavior change, its rationale, and its implications. Keep the issue free of implementation details. → memory section **Creating Issues from PRs**
- **Create from draft body** — Taiga story, user report, discussion; no PR
  yet.
  → memory section **Creating Issues from Draft Body**
- **Create as sub-issue** — the issue must be grouped under an umbrella/EPIC
  issue; create it first, then link it to its parent.
  → memory section **Adding an Issue as a Sub-issue**
- **Retitle existing issue** — current title is vague, prefixed, or stale.
  → memory section **Retitling an Existing Issue**

Everything else (title derivation, metadata policy, body templates, Issue
Type IDs, create/verify/cleanup commands) lives in the memory — go to the
matching section there.

For the creation step, `python3 scripts/gh.py create-issue --type <type>
--title "..." --body-file <file>` creates the issue and sets its Issue Type in
one command (see `mem:scripts/gh`). Title derivation, body templates and
verification still follow `mem:workflow/creating-issues`.
