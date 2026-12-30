# On-demand PR reviews

Start a PR comment or review body with `/review` and, optionally, a request: `/review Review the changed tests.` Omit the request for a general review. The command also works in inline threads and submitted review bodies.

Only `/review` is routed, and it runs OpenCode Go with the repository defaults. The `/claude`, `/copilot` and `/oc` commands are disabled; the Claude Code and Copilot CLI scripts and job remain in the repository, but no command reaches them.

| Reviewer | Repository Actions secret | Optional Actions variables | Example trigger |
| --- | --- | --- | --- |
| OpenCode Go | `OPENCODE_GO_API_KEY` from the OpenCode Go console | `OPENCODE_MODEL`, `OPENCODE_EFFORT` | `/review Review the changed tests.` |

Set secrets and variables under **Settings → Secrets and variables → Actions**. With the GitHub CLI, use `gh secret set NAME` for a credential or `gh variable set NAME --body VALUE` for a default. Without overrides, OpenCode uses DeepSeek V4.1 Flash at high effort. GitHub supplies the token for posting reviews.

Each reviewer CLI uses Serena for code navigation. The CI-only MCP config defines how to start the image’s bundled `serena` in the checked-out project. The setup writes a `.serena/project.local.yml` that forces the read-only tools interface without shell or Python execution, overriding the reviewed checkout’s project configuration. A shared adapter translates that config for each supported CLI. [CI MCP config](../scripts/pr-review/config/mcp.json) · [Adapter](../scripts/pr-review/render-mcp-config.py)

The review job installs `playwright-cli` and headless Chromium in its official `penpotapp/devenv` container. On same-repository PRs, the reviewer can open a page with `playwright-cli open --browser=chromium <url>` and inspect it with `playwright-cli snapshot`. [Container setup and CLI version](../scripts/pr-review/setup-review-tools.sh)

Only people who can push to the repository can request a review. Commands in the main PR conversation use the workflow on the default branch. To test a new workflow from an inline thread on an older PR, first update the PR branch from its base. For a PR from another fork, post the command in the main conversation. The reviewer reads the proposed changes alongside the base repository’s code. GitHub normally withholds credentials from inline comments and submitted reviews on those PRs.

### Claude Code (disabled)

No command routes to Claude Code. The `run-claude.sh` script remains in `.github/scripts/pr-review/` for reference, but `/claude` does nothing.

### Copilot CLI (disabled)

No command routes to Copilot CLI. The `run-copilot.sh` script remains in `.github/scripts/pr-review/` for reference, but `/copilot` does nothing.

### OpenCode Go

Start the comment or review body with `/review`. Text after `/review` becomes the request; omit it for a general review. The `/oc` command is disabled.

| Request | OpenCode behavior |
| --- | --- |
| Same-repository PR conversation | The native GitHub agent gathers the PR history, handles comment attachments, and posts its summary in the conversation. It can attach changed-line findings. |
| Inline thread | Plain `opencode run` gets the file, line, diff hunk, and discussion. The workflow replies in that thread. |
| Submitted review body or external PR | Plain `opencode run` reads the diff and discussion. The workflow publishes a review with the summary and any inline findings. |

Both paths use the Go provider and a checksum-pinned V1 CLI because V2 lacks `github run`. The plain CLI handles text and diff context where the native agent posts inline answers at the top level, rejects review-body events, or would check out an external contributor’s branch.

Both OpenCode paths apply `.agents/skills/code-review-criteria/SKILL.md` and use `mem:common/feature-flags` from the trusted workflow base, including for mixed-version and feature-flag compatibility checks even when the reviewed revision predates the memory. Workflow rules for permissions, checks and publishing take precedence; the reviewed PR cannot change these instructions for its own review.

Run `python3 scripts/test_review_opencode.py` to check the trusted instructions setup and command routing locally without downloading the CLI or calling GitHub.
