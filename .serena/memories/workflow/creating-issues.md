# Creating Issues

Create GitHub issues only on explicit request. Use `gh` CLI authenticated to `penpot/penpot`.

## Title Derivation

Derive the title from the source material (bug report, user feedback, feature request, etc.) — not from any pre-existing title which may be auto-generated or stale.

### Bug titles (descriptive present tense)

Describe the symptom as it appears to the user. Format: `[Where] [present-tense verb] when [condition]`.

- *"Plugin API crashes when setting text fills"*
- *"Canvas renders glitches when zooming quickly"*
- *"French Canada locale falls back to French (fr) translations"*

Do **not** start bug titles with "Fix" or any imperative verb — state what's broken, not command a fix.

### Feature / Enhancement titles (imperative mood)

Command what should be built. Format: `[Imperative verb] [what] in/on [where]`.

- *"Add customizable dash and gap length controls to dashed strokes in the sidebar"*
- *"Show user, timestamp, and hash in the workspace history panel like git commits"*

### Universal rules

- **Include the "where"** — name the affected UI or module (e.g. "in the sidebar", "on the stroke options").
- **No prefixes** — strip `bug:`, `feature:`, `feat:`, `:bug:`, `:sparkles:`, `[PENPOT FEEDBACK]`, etc.
- **No emoji** — plain text only
- **Be specific** — prefer concrete detail over generality
- **Two problems → cover both** — when two related symptoms matter, include both in the title.

## Metadata

| Field | Rule |
|-------|------|
| **Labels** | `community contribution` (PRs from non-core) · `breaking change` when the change breaks compatibility (see below) · skip workflow labels (`backport candidate`, `team-qa`) · do **not** add `bug` or `enhancement` labels (use Issue Type instead) |
| **Milestone** | Use the current or next planned milestone when clear. Issues created from PRs inherit that PR's milestone, or none. Fetch available milestones: `gh api repos/penpot/penpot/milestones --jq '.[].title'`. If unsure, omit; assign a known milestone later with `gh issue edit --milestone`. The `create-issue` helper has no milestone option. |
| **Project** | Always `Main` (project number 8). Use `--project "Main"` flag. |
| **Issue Type** | `Bug` for broken behavior, `Enhancement` for improvements and ordinary feature requests, `Feature` for feature-level work, and `EPIC` for an umbrella tracking issue. Use `Question` or `Docs` when appropriate and `Task` for other work. Parentage does not decide type: fixing a bug under an epic is still a Bug. See the mapping and IDs below. |

## Breaking changes

When the issue introduces a breaking change or a deprecation, it is the unit `mem:workflow/updating-changelog` turns into a block under `### :boom: Breaking changes & Deprecations`. The section is generated from the issue (`scripts/changelog.py boom`), so the issue must carry both:

1. The `breaking change` label.
2. A `## Breaking change note` **comment** (not a body section). Everything after that marker line is copied to the changelog: paragraphs, bullet lists, code blocks and headings are kept (headings are demoted to level 5 in `CHANGES.md`). Write it for self-hosters: what changes, what they must do, and what breaks if they do nothing. Keep it short: explain the implications and link the runbook or docs for the detail, never paste the runbook itself. Links must point to a long-lived branch (`staging` or `main`), never to a feature branch.

Post the note as a new comment. Do not add a breaking-change section to the issue body and do not hand-write the changelog block. When the issue comes from a PR, reuse the text of the PR's breaking-change section. Do not hard-wrap the note: one line per paragraph or bullet.

The full changelog rules (sections, exclusions, `:rocket:`, pre-flight and anomaly report) live in `mem:workflow/updating-changelog`.

## Issue Body Template

Write the body to a temp file to avoid shell quoting issues:

**Bug template:**
```markdown
### Context and problem

<what breaks, how it affects the user or workflow, and who or what is affected>

### Steps to reproduce

1. <step 1>
2. <step 2>

### Expected behavior

<what should happen instead>

### Impact and scope

<how often it happens and any relevant limits or conditions>

### Environment

<affected version, browser, host, and other relevant environment details>
```

**Enhancement template:**
```markdown
### Context and problem

<how things work now, what limitation or need exists, and who it affects>

### Desired outcome

<what should become possible or how behavior should change, without prescribing code-level implementation>

### Why it matters and alternatives

<who benefits and any relevant alternatives or constraints, if known>

### Implications

<relevant effects on users, compatibility, workflows, or related work, if known>
```

Task issues should explain the context and rationale, the desired semantic outcome and how completion can be recognized, plus relevant scope, dependencies, compatibility, or rollout concerns. EPIC issues should describe the broader need, intended outcomes, scope and exclusions, and important reasoning or dependencies. An issue describes the need and desired outcome; it does not describe the implementation approach or the PR's design rationale.

Use short, clear sections rather than long lists. Do not soft-wrap paragraphs in the body. Each paragraph is a single line in the source; newlines are reserved for structural breaks (section headers, list items, code-block fences, blank-line separators). GitHub renders single-line paragraphs correctly, and wrapping makes diffs noisy on every small wording change. Same rule applies to PR bodies.

## Create, recover and verify

After authorization, prefer `python3 scripts/gh.py create-issue --type <type> --title "<title>" --body-file <private-file>` with any intended labels. The helper adds the issue to `Main` and assigns its Issue Type; see `mem:scripts/gh` for current options. Keep the body in a private temporary file and remove it after use.

Record the returned issue number and URL. If creation fails or its result is unclear, check whether the issue already exists before retrying. Use the number or URL in the error when present; otherwise search recent issues by the derived title and body. If creation succeeded but Issue Type assignment failed, use `ISSUE_TYPE_IDS`, `GQL_ISSUE_NODE_ID_QUERY` and `GQL_UPDATE_ISSUE_TYPE` in `scripts/gh.py` to repair that existing issue. Never create a duplicate to repair type or linkage. Apply any other authorized edits to the existing issue, then verify the title, labels, milestone and `Main` membership with `gh issue view <NUMBER> --repo penpot/penpot --json title,labels,milestone,projectItems`; verify Issue Type on the issue or through GraphQL `repository.issue.issueType.name`. Return the verified URL and disclose incomplete follow-up.

## Creating the Issue

```bash
cat > /tmp/issue-body.md << 'ISSUE_BODY'
<body content here>
ISSUE_BODY

gh issue create \
  --repo penpot/penpot \
  --title "<Derived title>" \
  --label "<label>" \
  --project "Main" \
  --body-file /tmp/issue-body.md
```

Output: `https://github.com/penpot/penpot/issues/<NUMBER>`

**Shortcut:** `python3 scripts/gh.py create-issue --type <type> --title "..." --body-file /tmp/issue-body.md` does the creation and the Issue Type assignment in one command (see `mem:scripts/gh`). Title derivation, body templates and verification in this memory still apply.

## Setting the Issue Type

`gh issue create` can't set Issue Type directly. Use GraphQL after creation.

**Issue Type IDs for penpot/penpot:**

| Type | ID |
|------|----|
| Bug | `IT_kwDOAcyBPM4AX5Nb` |
| Enhancement | `IT_kwDOAcyBPM4B_IQN` |
| Feature | `IT_kwDOAcyBPM4AX5Nf` |
| Task | `IT_kwDOAcyBPM4AX5NY` |
| Question | `IT_kwDOAcyBPM4B_IQj` |
| Docs | `IT_kwDOAcyBPM4B_IQz` |
| EPIC | `IT_kwDOAcyBPM4CEMzF` |

**Map:**
- Bug report (steps to reproduce, expected vs. actual) → Bug
- Enhancement / new feature → Enhancement
- Feature-level work → Feature
- Umbrella/EPIC tracking issue that groups sub-issues → EPIC
- Docs → Docs
- None of the above → Task

**Set it:**
```bash
ISSUE_ID=$(gh api graphql -f query='
query { repository(owner: "penpot", name: "penpot") {
  issue(number: <NUMBER>) { id }
}}' --jq '.data.repository.issue.id')

gh api graphql -f query='
mutation {
  updateIssue(input: {
    id: "'"$ISSUE_ID"'"
    issueTypeId: "<TYPE_ID>"
  }) {
    issue { number issueType { name } }
  }
}'
```

## Verification

```bash
gh issue view <NUMBER> --repo penpot/penpot \
  --json title,labels,milestone,projectItems \
  --jq '{title, milestone: .milestone.title, labels: [.labels[].name], projects: [.projectItems[].title]}'

gh api graphql -f query='
query { repository(owner: "penpot", name: "penpot") {
  issue(number: <NUMBER>) { issueType { name } }
}}' --jq '.data.repository.issue.issueType.name'
```

## Cleanup

```bash
rm -f /tmp/issue-body.md
```

## Adding an Issue as a Sub-issue

Sub-issues group work under an umbrella/EPIC issue. `gh issue create` cannot link a sub-issue at creation time: create the issue first (normal flow above), then link it.

**1. Create the sub-issue** as usual and note its number (`NNNN`).

**2. Get the issue's database id** (the REST `id`, not the `number`):

```bash
SUB_ID=$(gh api repos/penpot/penpot/issues/NNNN --jq .id)
```

**3. Link it to the parent** (`PARENT` = umbrella/EPIC issue number):

```bash
gh api --method POST repos/penpot/penpot/issues/PARENT/sub_issues \
  -F sub_issue_id=$SUB_ID
```

Use `-F` (typed field), never `-f`: with `-f` the value is sent as a string and the API rejects it with `422 ... /sub_issue_id ... is not of type integer`.

**4. Verify both directions:**

```bash
gh api repos/penpot/penpot/issues/NNNN/parent --jq '{number, title}'
gh api repos/penpot/penpot/issues/PARENT/sub_issues --jq '.[] | {number, title}'
```

Notes:

- The `POST` response is the parent issue and includes `sub_issues_summary` with `total`, `completed` and `percent_completed`, useful to track EPIC progress.
- A sub-issue has a single parent.
- Issue Type is independent of the parent relationship: choose it with the normal mapping above (an EPIC child that fixes broken behavior is a Bug, not a Task).

## Creating Issues from PRs

Used when the project board needs an issue as the primary changelog/release unit and the PR describes the implementation. The issue describes the user- or system-facing need and desired outcome. The PR explains the implemented behavior change, its rationale, and its implications.

### Fetch the PR

```bash
gh pr view <PR_NUMBER> --repo penpot/penpot \
  --json title,body,author,labels,baseRefName,mergedAt,state,milestone
```

Identify the user- or system-facing problem, impact, and desired outcome for the issue. Keep the implementation details and design rationale in the PR; describe its semantic behavior change and relevant implications there.

### Determine metadata

- **Title:** rewrite from user perspective using the title rules above. Strip leading emoji prefixes (`:bug:`, `:sparkles:`, `:tada:`). Focus on observable behavior.
- **Labels:** copy `community contribution` if present on the PR.
- **Milestone:** always copy what's on the PR.

  ```bash
  gh pr view <PR_NUMBER> --json milestone --jq '.milestone.title'
  ```

  If the PR has no milestone, create the issue without one.
- **Project:** `Main`.
- **Body:** describe the need, user-facing problem or feature, and desired outcome. Omit implementation details and design rationale; use the relevant issue template above.
- **Issue Type:** use the mapping table above (also handles `:bug:` / `:sparkles:` / `:tada:` title prefixes).
- **Breaking changes:** when the PR body has a breaking-change section, post its user-facing text as a `## Breaking change note` comment on the issue and add the `breaking change` label (see **Breaking changes** above).

### Create the issue

```bash
cat > /tmp/issue-body.md << 'ISSUE_BODY'
<body content here>
ISSUE_BODY

gh issue create \
  --repo penpot/penpot \
  --title "<Title>" \
  --label "community contribution" \  # only if PR has this label
  --milestone "<milestone>" \
  --project "Main" \
  --body-file /tmp/issue-body.md
```

Output: `https://github.com/penpot/penpot/issues/<NUMBER>`

### Assign to the PR author

```bash
AUTHOR=$(gh pr view <PR_NUMBER> --repo penpot/penpot --json author --jq '.author.login')
gh issue edit <ISSUE_NUMBER> --repo penpot/penpot --add-assignee "$AUTHOR"
```

GitHub only allows assigning users with write permission, org members, or users who have already commented on the issue. Assigning an outside contributor fails with `422 ... assignees ... invalid`, and `gh issue edit` still exits 0 and prints the issue URL. Verify the result and, when the list stays empty, skip the assignment:

```bash
gh api repos/penpot/penpot/issues/<ISSUE_NUMBER> --jq '[.assignees[].login]'
```

### Set Issue Type and verify

See the **Setting the Issue Type** and **Verification** sections above — the GraphQL mutations and `gh issue view` calls are identical regardless of how the issue was sourced.

### Link the PR to the issue

Add `Closes #<ISSUE_NUMBER>` to the PR body for readable context, then run the explicit assignment command from `mem:workflow/creating-prs`:

```bash
python3 scripts/gh.py link-issue <ISSUE_NUMBER> <PR_NUMBER>
```

The command creates the GitHub Development link by calling `addCloseIssueReferences` and trusts the successful mutation (GitHub does not reliably report mutation-created links back through the API). It is safe to rerun. Do not rely on it to keep the issue open: adding `Closes #N` to the body of an already-merged PR closed the issue immediately when tried (#12896 / PR #12067, 2026-11-09; the timeline shows a cross-reference plus a ClosedEvent with no closer). For changelog units that outcome is fine — a merged fix means a closed issue — but be aware when linking old merged PRs. Do not rely on the body keyword as the assignment operation.

### Clean up

```bash
rm -f /tmp/issue-body.md /tmp/pr-body.md
```

### Rules for this flow

- **One issue per PR** — even if a PR fixes multiple things, create a single issue that summarizes the overall change.
- **Community attribution:** if the PR has the `community contribution` label or the author is not a core team member, add the label to the issue.
- **Don't put implementation details or PR design rationale in the issue body** — the issue is for users, QA, and changelog readers; describe the need and desired outcome.
- **Drop the PR's `no issue required` label** once the issue exists: it only marks PRs that need no changelog unit, and it is stale from then on.

## Creating Issues from Draft Body

Used when the user provides a draft body from elsewhere (Taiga story, user report, discussion transcript) and there is no PR yet.

### Get the body

Read the draft body from wherever it was provided. If the user gives only a vague one-liner, ask them to expand it (steps to reproduce, expected vs. actual, use case) before proceeding.

### Derive the title

Apply the title rules in the **Title Derivation** section above. Distinguish bug vs. feature from the body content:

- Steps to reproduce + expected vs. actual → bug
- "would be nice", "add support for", "allow users to" → feature / enhancement

### Choose a body template

Use the bug or enhancement template from the **Issue Body Template** section above. Fill in placeholders with the user-provided details. If the body doesn't fit either, ask the user which template to use.

### Determine metadata

- **Project:** `Main` (always).
- **Milestone:** ask the user if not obvious; otherwise omit.
- **Labels:** usually none for new user-reported issues. Add `community contribution` if the user is a non-team contributor.
- **Issue Type:** use the mapping table above (bug description → Bug; feature request → Enhancement or Feature).

### Create the issue

```bash
cat > /tmp/issue-body.md << 'ISSUE_BODY'
<body content here>
ISSUE_BODY

gh issue create \
  --repo penpot/penpot \
  --title "<Title>" \
  --label "community contribution" \  # only if applicable
  --milestone "<milestone>" \        # only if provided
  --project "Main" \
  --body-file /tmp/issue-body.md
```

### Set Issue Type and verify

Same GraphQL mutation and `gh issue view` commands as in the **Setting the Issue Type** and **Verification** sections above.

### Clean up

```bash
rm -f /tmp/issue-body.md
```

## Retitling an Existing Issue

Used when an issue's current title is vague, prefixed, or no longer matches the body (e.g. `[PENPOT FEEDBACK]: ...`, `feature: ...`).

### Fetch the issue

```bash
gh issue view <NUMBER> --repo penpot/penpot --json title,body
```

### Derive a new title

Read the body (not the current title) and apply the title rules in the **Title Derivation** section above.

### Apply the new title

```bash
gh issue edit <NUMBER> --repo penpot/penpot --title "<NEW TITLE>"
```

### Confirm

```bash
gh issue view <NUMBER> --repo penpot/penpot --json title
```

## See Also

- End-to-end orchestration entry point: the `create-issue` skill at `.agents/skills/create-issue/SKILL.md`. The skill is a thin entry point; this memory is the canonical home for all issue-creation rules.
