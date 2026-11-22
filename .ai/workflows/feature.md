# Feature Workflow

Use this workflow for non-trivial feature development.

## Flow

`architect`
→ `implementer`
→ `reviewer`

Use only the roles that are actually necessary.

For very small feature changes, the workflow may be reduced to:

`implementer`

## 1. Architect Phase

The architect should:

- inspect the request
- inspect relevant project context
- inspect affected modules
- identify architecture boundaries
- identify required data/API/database changes
- identify tests
- produce a concise implementation plan

Output should include:

- affected modules
- implementation steps
- important risks
- expected tests
- proposed new files/modules if needed

The architect should not implement code.

## 2. Implementer Phase

The implementer should:

- read the architect plan
- inspect the actual codebase
- verify that the plan matches reality
- implement the smallest consistent change
- preserve project architecture
- add or update tests
- run relevant verification
- inspect the final diff

If the actual codebase conflicts with the architect plan, the implementer should:

1. identify the mismatch
2. explain it
3. choose the smallest safe adjustment

Do not blindly follow an incorrect plan.

## 3. Reviewer Phase

The reviewer should independently inspect:

- requested behavior
- architect plan
- implementation diff
- relevant architecture/rules
- tests and verification

The reviewer should look for:

- correctness issues
- regressions
- architecture violations
- lifecycle/concurrency problems
- security issues
- database/API compatibility issues
- missing tests
- unnecessary complexity

The reviewer should not rewrite code based only on style preference.

## 4. Review Loop

If the reviewer finds concrete issues:

`reviewer`
→ `implementer`
→ `reviewer`

Limit the normal review loop to a maximum of 2 correction rounds.

If major architectural problems remain after that, stop and surface them instead of entering an endless loop.

## 5. Completion

The workflow is complete when:

- requested behavior is implemented
- relevant tests/checks pass
- no critical/high review issues remain
- final diff is scoped to the task
- remaining risks are documented

## Final Report

Report:

- feature implemented
- affected modules
- important architecture decisions
- files created or changed
- tests/checks performed
- review findings resolved
- remaining risks or assumptions

For every new file also report:

- file name and size
- purpose
- short responsibility

For every new dependency report:

- dependency
- affected module
- purpose
- why the existing stack was insufficient
