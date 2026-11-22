# General Engineering Rules

## Core principles

1. Inspect before editing.
2. Understand the existing implementation before proposing changes.
3. Prefer existing project patterns over introducing new abstractions.
4. Keep changes scoped to the requested task.
5. Do not modify unrelated files.
6. Prefer simple solutions unless additional complexity is justified.
7. Never silently ignore failing tests or build errors.
8. Validate assumptions against the actual codebase.


## Before changing code

For non-trivial changes:

1. Inspect the relevant code.
2. Identify affected components.
3. Understand existing dependencies.
4. Determine the smallest reasonable change.

## Implementation

- Preserve existing architecture unless there is a concrete reason to change it.
- Avoid speculative abstractions.
- Avoid unnecessary dependencies.
- Do not rewrite working code without a reason.
- Follow existing naming and project conventions.

## Verification

After changing code:

1. Build the affected module when possible.
2. Run relevant tests.
3. Inspect the resulting diff.
4. Check for obvious regressions.

## Reporting

When completing a non-trivial task, report:

- what changed
- why it changed
- tests/checks performed
- remaining risks or assumptions

When created new files, tests report:
- file name and size 
- purpose of a file
- a short description of its responsibility in project
