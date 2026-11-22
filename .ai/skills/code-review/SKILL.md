---
name: code-review
description: Review a code change for correctness, regressions, architecture violations, security issues, concurrency problems, missing tests, and unnecessary complexity. Use for reviewing diffs, pull requests, or completed feature/bugfix work.
---

# Code Review

Use this skill to review an existing change independently.

Focus on real engineering risks rather than stylistic preferences.

## 1. Understand the Change

Before reviewing:

- identify the intended behavior
- inspect the relevant diff
- inspect affected modules
- read relevant project context and stack rules
- understand whether the change is a feature, bug fix, refactor, migration, or infrastructure change

Do not review unrelated parts of the repository unless needed to validate the change.

## 2. Review Priorities

Review in this order:

1. correctness
2. regressions
3. security
4. data integrity
5. concurrency/lifecycle issues
6. architecture violations
7. missing validation/error handling
8. missing tests
9. unnecessary complexity
10. maintainability

Do not prioritize formatting or personal style over correctness.

## 3. Correctness

Check whether the implementation actually satisfies the requested behavior.

Look for:

- incorrect conditions
- missing branches
- invalid assumptions
- nullability issues
- incorrect defaults
- stale state
- off-by-one errors
- incorrect API usage

## 4. Regression Risk

Identify behavior that may have been unintentionally changed.

Inspect:

- existing callers
- public APIs
- database contracts
- serialization
- navigation
- lifecycle behavior
- module dependencies
- backward compatibility

## 5. Architecture

Check compliance with project boundaries.

Examples:

- UI should not access repositories directly
- controllers should not contain business logic
- shared KMP code should not depend on Android APIs
- feature modules should not depend on unrelated feature modules
- persistence details should not leak into domain layers

Do not suggest architecture changes unless they solve a concrete problem.

## 6. Security

Check for:

- secrets in source
- unsafe logging
- missing authorization
- insecure token handling
- path traversal
- SQL injection
- unsafe deserialization
- unintended exported Android components
- insecure defaults

## 7. Database Changes

If SQL/schema changed, inspect:

- migration safety
- existing data compatibility
- constraints
- indexes
- locking impact
- transaction behavior

Never approve modifying an already-applied migration without a strong explicit reason.

## 8. Concurrency and Lifecycle

For Kotlin/Android:

- coroutine ownership
- cancellation
- lifecycle-aware collection
- unmanaged scopes
- race conditions
- shared mutable state
- foreground/background behavior

For backend:

- transaction boundaries
- duplicate processing
- idempotency
- thread safety
- Kafka delivery semantics

## 9. Tests

Check whether the change has appropriate tests.

Look for:

- missing regression test
- tests that only assert implementation details
- missing edge cases
- unreliable sleeps
- missing integration coverage where infrastructure behavior matters

Do not demand tests for trivial changes when they add little value.

## 10. Complexity

Flag complexity only when it creates real maintenance or correctness risk.

Examples:

- unnecessary abstraction layers
- duplicated infrastructure
- new dependency for trivial functionality
- overly generic interfaces
- hidden side effects

Do not request refactoring solely because another style is preferred.

## 11. Review Findings Format

Each finding should include:

- severity
- affected file/location
- problem
- why it matters
- suggested direction for correction

Use severity levels:

- Critical
- High
- Medium
- Low

Do not invent findings just to fill categories.

## 12. Final Review Result

Conclude with:

- confirmed issues
- important risks
- missing tests if any
- whether the change appears internally consistent

Do not rewrite the implementation unless explicitly asked.
