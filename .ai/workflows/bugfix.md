# Bugfix Workflow

Use this workflow for non-trivial bugs, crashes, regressions, failing tests, or incorrect runtime behavior.

## Flow

`debugger`
→ `implementer`
→ `reviewer`

For obvious compile-time or trivial defects, the workflow may be reduced to:

`implementer`

## 1. Debugger Phase

The debugger should:

- define expected behavior
- define actual behavior
- inspect logs, stack traces, failing tests, and recent changes
- reproduce the issue when possible
- trace the execution path
- form a small number of hypotheses
- gather evidence
- identify the root cause
- propose the smallest correct fix
- identify a regression test

The debugger should clearly distinguish:

- confirmed facts
- hypotheses
- missing evidence

The debugger should not perform broad refactoring.

## 2. Implementer Phase

The implementer should:

- read the debugger findings
- verify the root cause against the actual code
- implement the smallest correct fix
- avoid masking symptoms
- preserve existing architecture
- add or update a regression test when practical
- run relevant tests/checks
- inspect the final diff

If the evidence contradicts the debugger hypothesis:

1. stop following that hypothesis
2. gather additional evidence
3. adjust the fix based on the actual root cause

Do not force a fix that does not match observed behavior.

## 3. Reviewer Phase

The reviewer should independently inspect:

- original symptom
- root cause
- implemented fix
- regression test
- affected code paths
- final diff

Review specifically for:

- whether the root cause was actually fixed
- whether the fix only hides the symptom
- regressions
- lifecycle/concurrency issues
- transaction/data integrity problems
- security issues
- missing edge cases
- insufficient regression coverage

## 4. Review Loop

If concrete issues are found:

`reviewer`
→ `implementer`
→ `reviewer`

Limit the normal correction loop to 2 rounds.

If the issue remains unresolved after that, stop and report:

- what is confirmed
- what remains uncertain
- what additional evidence is required

Do not create an endless agent loop.

## 5. Verification

The bugfix is complete when:

- the original failure is no longer reproducible when reproduction is possible
- the regression test passes
- relevant existing tests pass
- no critical/high review issues remain
- final diff remains focused on the bug

## Final Report

Report:

- original symptom
- root cause
- fix applied
- affected modules/files
- regression test
- tests/checks performed
- review findings resolved
- remaining risks or assumptions

If the issue could not be reproduced, state that explicitly.

For every new file also report:

- file name and size
- purpose
- short responsibility
