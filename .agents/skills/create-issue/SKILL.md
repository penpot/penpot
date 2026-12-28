---
name: create-issue
description: Create or update GitHub issues (from PR, from draft body, retitle existing). Routes to the project's canonical flow when it declares one in its memories or AGENTS.md.
slash: true
---

# Skill: create-issue

Entry point for all GitHub issue work. Follow the project's required memory reads (`AGENTS.md` first). If the project declares an issue flow in its memories or in `AGENTS.md`, that flow is canonical: follow it exactly (its title derivation, metadata, body templates, Issue Type IDs, flows, and commands). If the project declares no such flow, use the generic fallback at the end of this skill.

## When to Use

- **Create from PR** — PR exists; the issue describes the problem and desired outcome from the user or system perspective, and the PR documents the implemented behavior change, its rationale, and its implications. Issue = WHAT, PR = HOW. Keep the issue free of implementation details. → memory section **Creating Issues from PRs**
- **Create from draft body** — user report, discussion, draft text; no PR yet. → memory section **Creating Issues from Draft Body**
- **Create as sub-issue** — the issue must be grouped under an umbrella/EPIC issue; create it first, then link it to its parent. → memory section **Adding an Issue as a Sub-issue**
- **Retitle existing issue** — current title is vague, prefixed, or stale. → memory section **Retitling an Existing Issue**

Everything else (title derivation, metadata policy, body templates, Issue Type IDs, create/verify/cleanup commands) lives in the project's declared flow — go to the matching section there. For the creation step, use the project's declared helper when it has one; title derivation, body templates and verification still follow the declared flow.

## Generic fallback (no declared flow)

Infer title and body style from recent issues in the repo (`gh issue list`). Derive the title from the source material: descriptive present tense for bugs, imperative for enhancements, no prefix or emoji. Body: Description, Use case (or Steps to reproduce / Expected behavior for bugs), one line per paragraph. Create with `gh issue create --title "..." --body-file <file>` plus only the labels/project the repo actually uses, then verify with `gh issue view <NUMBER>`. Create as sub-issue: before creating anything, choose the linking path — `--parent` at creation when supported (`gh issue create --parent <NUMBER>`), else a supported post-create linking method the project declares. If neither is available, report that blocker and get the user's approval before creating a standalone issue instead; never create the issue first and disclose the missing link afterwards. Verify the parent relationship before reporting it linked (`gh issue view <NUMBER> --json parent` where supported, or the parent's sub-issue list) — never report a link you did not verify. Retitle: `gh issue edit <NUMBER> --title "..."`, then verify the new title with `gh issue view <NUMBER>`.
