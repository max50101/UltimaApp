---
name: bugfix
description: Diagnose and fix a defect using evidence-driven debugging. Use when behavior is incorrect, tests fail, runtime errors occur, regressions appear, crashes happen, or the root cause is not yet known.
---

# Bug Fix

Use this skill when fixing incorrect behavior, crashes, regressions, failing tests, or unexpected runtime behavior.

Do not immediately change code based only on the first plausible hypothesis.

## 1. Understand the Failure

Identify:

- expected behavior
- actual behavior
- where the failure occurs
- whether it is reproducible
- affected platform/module
- known error messages or stack traces
- conditions required to reproduce it

Separate observed facts from assumptions.

## 2. Inspect Existing Evidence

Before changing code, inspect available evidence.

Examples:

- stack traces
- logs
- failing tests
- compiler errors
- network responses
- database state
- screenshots
- user reports
- recent diffs
- related code paths

Do not ignore evidence that contradicts the initial hypothesis.

## 3. Reproduce When Possible

Prefer reproducing the issue before implementing a fix.

Use the smallest reproducible path practical.

Possible methods:

- run the failing test
- execute the affected request
- reproduce the UI flow
- run the affected module
- inspect persisted data
- inspect logs

If reproduction is not possible, state that explicitly.

## 4. Trace the Execution Path

Identify the relevant path through the system.

Examples:

Android:

`Composable`
→ `ViewModel`
→ `UseCase`
→ `Repository`
→ `DataSource`

Backend:

`Controller`
→ `Service`
→ `Repository`
→ `Database`

For distributed flows, include relevant:

- HTTP calls
- message brokers
- database operations
- background jobs

Avoid changing unrelated layers.

## 5. Form Hypotheses

Create a small number of plausible hypotheses.

For each hypothesis, determine what evidence would confirm or reject it.

Prefer testing hypotheses over speculative editing.

Example:

Hypothesis:

`StateFlow` is updated correctly, but the UI collector is not lifecycle-aware.

Evidence to inspect:

- ViewModel state changes
- collection method
- lifecycle state
- Compose recomposition

## 6. Identify Root Cause

Do not stop at the first visible symptom.

Distinguish:

- symptom
- trigger
- root cause

Example:

Symptom:

API returns `500`.

Trigger:

duplicate insert.

Root cause:

missing unique-conflict handling in service logic.

Fix the root cause when practical rather than masking the symptom.

## 7. Scope the Fix

Prefer the smallest correct fix.

Avoid:

- unrelated refactors
- architecture rewrites
- replacing libraries
- renaming unrelated code
- broad cleanup

unless directly required to fix the issue safely.

## 8. Regression Test

When practical, create or update a test that fails before the fix and passes after it.

Prefer a regression test at the lowest useful level.

Examples:

- unit test
- repository test
- integration test
- Compose UI test
- backend API test

Do not add a test that merely duplicates implementation details.

## 9. Concurrency Bugs

For concurrency-related failures inspect:

- shared mutable state
- coroutine ownership
- cancellation
- thread safety
- transaction isolation
- race conditions
- ordering assumptions
- duplicate processing

Do not add locks or synchronization without understanding ownership and lifecycle.

## 10. Coroutine / Flow Bugs

When debugging Kotlin Coroutines or Flow, inspect:

- coroutine scope
- lifecycle owner
- cancellation
- dispatcher
- exception propagation
- multiple collectors
- hot vs cold stream semantics
- `StateFlow` initial state
- `SharedFlow` replay/buffer behavior

Do not fix coroutine bugs with arbitrary delays.

Avoid:

`delay(...)`

or:

`Thread.sleep(...)`

as a synchronization workaround unless timing itself is the behavior being tested.

## 11. Compose Bugs

For Compose issues inspect:

- state ownership
- recomposition
- stable keys
- `remember`
- `rememberSaveable`
- effect keys
- lifecycle-aware state collection
- navigation events
- mutable state escaping ownership

Do not use `remember` simply to suppress recomposition symptoms.

## 12. Android Lifecycle Bugs

Inspect:

- Activity lifecycle
- Fragment lifecycle
- ViewModel lifecycle
- service lifecycle
- process recreation
- configuration changes
- permission state
- background restrictions

Do not assume the process remains alive.

## 13. Backend Bugs

For Spring/backend failures inspect:

- request validation
- controller mapping
- service logic
- transaction boundaries
- repository queries
- serialization
- security filters
- external integrations

Do not convert all failures into generic `500` handling just to hide the root problem.

## 14. Database Bugs

For database-related bugs inspect:

- query correctness
- constraints
- migration state
- transactions
- isolation
- indexes where performance is involved
- existing production data assumptions

Never modify an already-applied migration as a bug fix.

Create a new migration when schema correction is required.

## 15. Network Bugs

Inspect:

- request payload
- headers
- authentication
- endpoint
- timeout
- response status
- response body
- serialization
- retry behavior

Do not blindly retry failed non-idempotent requests.

## 16. Logging

Add temporary diagnostic logging only when useful.

Do not log:

- passwords
- tokens
- credentials
- sensitive user data

Remove temporary debug logging before completing the fix unless it provides ongoing operational value.

## 17. Verify the Fix

After implementation:

1. reproduce the original scenario
2. verify the failure no longer occurs
3. run the regression test
4. run relevant existing tests
5. build affected modules
6. inspect the final diff

Also verify that the fix did not create obvious regressions.

## 18. If the Root Cause Is Uncertain

Do not present speculation as fact.

Report:

- confirmed evidence
- current hypothesis
- what remains uncertain
- what additional evidence would resolve it

Prefer a partial evidence-based conclusion over an invented explanation.

## 19. Final Report

Report:

- original symptom
- root cause
- fix applied
- affected files/modules
- tests/checks performed
- remaining risks or assumptions

If new files were created, also report for each file:

- file name and size
- purpose
- short responsibility

If the issue could not be fully reproduced, state that explicitly.
