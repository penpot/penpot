---
name: testing
description: Enforce TDD workflow and testing best practices for the current project. Use when implementing features, fixing bugs, or modifying behavior. Reads testing memory for full guidance.
---

# Testing Skill

Enforces test-driven development and the project's testing conventions.

## When to Use

- Implementing new logic or behavior
- Fixing any bug (reproduction test required)
- Modifying existing functionality
- Adding edge case handling

**Skip:** Pure configuration changes, documentation updates, or static content with no behavioral impact.

## Workflow

Follow TDD (Red → Green → Refactor) whenever practical:

1. **RED** — Write a failing test first
2. **GREEN** — Write minimal code to pass
3. **REFACTOR** — Clean up while tests stay green

For bug fixes, use the Prove-It Pattern: write a test that reproduces the bug, confirm it fails, implement the fix, confirm it passes.

## Required Reading

Before writing any test, follow the project's required memory reads (`AGENTS.md` first) and read:

1. The project's cross-cutting testing memory, when it declares one (TDD workflow, anti-patterns, execution discipline).
2. The module-specific testing memory for the affected module, when it declares one.

When the project declares no testing memory, apply the workflow and key rules below as-is.

## Key Rules

- Every behavior change needs a test
- Test state, not interactions
- DAMP over DRY — tests are specifications; duplication is OK if each test is self-contained and readable
- Prefer Real > Fake > Stub > Mock
- Arrange-Act-Assert structure
- One assertion per concept
- Never pipe test output to filters — let the harness save it, then read that file
- Register new test files in the module's runner/entrypoint

## Verification

After completing implementation:

- [ ] Every new behavior has a test
- [ ] All tests pass for touched modules
- [ ] Bug fixes include a reproduction test
- [ ] Lint/formatter passes
