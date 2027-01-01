---
name: select-reviewer
description: Choose a reviewer model and reasoning effort once for review-plan, review-code or implement-plan. Used by the parent before delegation, not by reviewers.
---

# Select Reviewer

Resolve the reviewer selection for the calling flow. Do not start a review, change the parent model or modify defaults. Use `question` in the user's language (chat only if unavailable).

## Resolve the preference

- Honor an explicit reviewer model, reasoning effort (variant) or request for default delegation without a selection menu. Effort alone (e.g. `high`) selects the parent session's model with that variant. A model alone uses its default effort. Default delegation omits the subagent `model` argument; it does not promise a specific model.
- Check the current model and effort when available. Resolve exact chat model IDs and supported variants from the live catalog (`opencode.models` in OpenCode), checking the current provider first. Do not infer effort ordering from catalog order. If a request is ambiguous, unsupported or cannot be verified, explain the limit and ask only for the missing choice. Never silently substitute a model or variant.
- Without a preference, show default delegation, supported higher effort choices for the current model (e.g. `high`, `xhigh`) and **Another model**. Show the current model and effort when known. For another model, offer available chat models, then supported variants including model default. Do not offer unverified choices.

## Ask at the right time

- `review-plan` and `review-code`: resolve the selection before the first independent review. Do not prompt again for verification or follow-up.
- `implement-plan`: combine selection with the initial checklist confirmation. If the selection is already known, name it and offer **Start implementation** or **Not now**. Otherwise offer **Start with default reviewer**, **Start with [model] [effort]** for each suggested variant, **Choose another reviewer** and **Not now**. Choosing another reviewer is not approval. Label the final choices **Start with …** and include **Not now**. For a free-form selection without explicit approval, ask whether to start. Never begin setup on a decline or an unresolved choice.

## Return to the caller

Return default delegation or the validated `providerID/modelID` or `providerID/modelID#variant`, plus the start decision for `implement-plan`. For `review-plan` and `review-code`, announce the selection before delegation. For `implement-plan`, leave both announcements to the caller. Apply the selection only to reviewer sessions for this operation. Resume the same reviewer for corrections; if a replacement is necessary, reuse the selection when known. A separate independent review gets its own choice. Never apply the implementation reviewer's selection to the original code review's follow-up.
