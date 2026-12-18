---
name: create-commit
description: Stage, review, and commit files following the project's commit conventions.
slash: true
---

# Skill: create-commit

Produce a git commit that follows the project's commit message conventions. This skill handles staging review and safety checks — it does not implement features or push.

## When to Use

- After code changes are complete and files need to be committed
- When delegated by a workflow step (e.g. implement-plan) to handle the commit

## Required Reading

Before drafting any commit, follow the project's required memory reads (`AGENTS.md` first) and read the commit flow it declares, when it declares one, end-to-end; that declaration is authoritative for format, emoji menu, subject/body limits, trailers, and any checker. If the project declares no commit flow, infer the style from recent commits (`git log --oneline -20` plus a few full messages): mirror their subject shape, body wrapping, and trailers, and do not invent an emoji prefix or an `AI-assisted-by` trailer the history does not show.

## Iron Rules (non-negotiable)

Follow the message rules and exceptions the project declares. **Run the project's declared commit checker when it has one and require exit code 0.** A non-zero exit is a hard blocker: fix the message and re-check it before reporting success.

## Workflow

1. **Stage the files** specified by the calling context. Do not ask for confirmation.
2. Run `git diff --staged` to review the content. If you see secrets (API keys, tokens, passwords, private keys, `.env` values), debug prints, or anything that does not match the stated intent, **STOP** and tell the user before committing.
3. Draft the message following the declared format, and run:
   ```bash
   git commit -m "<subject>" -m "<body>"
   ```
   (or `git commit -F -` if the body has unusual characters).
4. **Verify the message with the declared checker**, when the project has one. If it fails, amend the message (`git commit --amend`) until it passes. Do not finish with a failing checker.
5. When adding an `AI-assisted-by` trailer (only when the project declares or shows one), use the canonical model ID from the calling context as a bare lowercase slug (for example, `gpt-6.1-terra`), without a provider prefix or display name. Do not guess the ID.

## Constraints

- Do not push. Pushing is a separate workflow handled by the user.
- Do not run `git reset`, `git checkout`, `git restore`, `git clean`, or `rm`.
- Do not pass `--author`. Author identity comes from the local git config.
- Do not amend a commit you did not create in this session, unless explicitly asked.
- Do not bypass pre-commit hooks (`--no-verify`) unless explicitly asked.
- Add `Co-authored-by:` only for a human co-author. AI providers, agents and bots are rejected by declared checkers; for AI participation use the trailer format the project declares.
- Do not add untracked files that were not created in this session.
- Do not skip the declared commit-checker verification step, when the project declares one.
