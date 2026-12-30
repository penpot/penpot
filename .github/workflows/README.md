# On-demand PR reviews

Start a PR comment or review body with `/review` and, optionally, a request: `/review Review the changed tests.` Omit the request for a general review. The command also works in inline threads and submitted review bodies.

Only `/review` is routed, and it runs OpenCode Go with the repository defaults. The `/claude`, `/copilot` and `/oc` commands are disabled; the Claude Code and Copilot CLI scripts and job remain in the repository, but no command reaches them.

| Reviewer | Repository Actions secret | Optional Actions variables | Example trigger |
| --- | --- | --- | --- |
| OpenCode Go | `OPENCODE_GO_API_KEY` from the OpenCode Go console | `OPENCODE_MODEL`, `OPENCODE_EFFORT` | `/review Review the changed tests.` |

Set secrets and variables under **Settings → Secrets and variables → Actions**. With the GitHub CLI, use `gh secret set NAME` for a credential or `gh variable set NAME --body VALUE` for a default. Without overrides, OpenCode uses DeepSeek V4.1 Flash at high effort. GitHub supplies the token for posting reviews.

Each reviewer CLI uses Serena for code navigation. The CI-only MCP config defines how to start the image’s bundled `serena` in the checked-out project. The setup writes a `.serena/project.local.yml` that forces the read-only tools interface without shell or Python execution, overriding the reviewed checkout’s project configuration. A shared adapter translates that config for each supported CLI. [CI MCP config](../scripts/pr-review/config/mcp.json) · [Adapter](../scripts/pr-review/render-mcp-config.py)

The review runs read-only: the OpenCode shell tool is denied and Serena runs in its tools interface with `read_only` enabled, without shell or Python execution.

Only people who can push to the repository can request a review. Commands in the main PR conversation use the workflow on the default branch. To test a new workflow from an inline thread on an older PR, first update the PR branch from its base. For a PR from another fork, post the command in the main conversation. The reviewer reads the proposed changes alongside the base repository’s code. GitHub normally withholds credentials from inline comments and submitted reviews on those PRs.

### Claude Code (disabled)

No command routes to Claude Code. The `run-claude.sh` script remains in `.github/scripts/pr-review/` for reference, but `/claude` does nothing.

### Copilot CLI (disabled)

No command routes to Copilot CLI. The `run-copilot.sh` script remains in `.github/scripts/pr-review/` for reference, but `/copilot` does nothing.

### OpenCode Go

Start the comment or review body with `/review`. Text after `/review` becomes the request; omit it for a general review. The `/oc` command is disabled.

Every review runs `opencode run` with the diff, discussion and triggering thread collected by the workflow. Comment attachments are not read. An inline request replies in the original thread; any other request publishes a review with the summary and any inline findings.

The review uses the Go provider and a checksum-pinned CLI, and applies `.agents/skills/code-review-criteria/SKILL.md` and `mem:common/feature-flags` from the trusted workflow base, including for mixed-version and feature-flag compatibility checks even when the reviewed revision predates the memory. Workflow rules for permissions, tool use and publishing take precedence; the reviewed PR cannot change these instructions for its own review.

Run `python3 scripts/test_review_opencode.py` to check the trusted instructions setup and command routing locally without downloading the CLI or calling GitHub.
