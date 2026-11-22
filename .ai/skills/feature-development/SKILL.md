---
name: feature-development
description: Implement a new application feature or extend an existing feature while preserving the project's architecture, module boundaries, stack rules, tests, and existing conventions. Use for non-trivial feature work that may touch multiple files or modules.
---

# Feature Development

Use this skill when implementing or significantly extending a product feature.

Do not use it for trivial one-line changes, formatting-only edits, or simple renames.

## 1. Understand the Request

Identify:

- requested behavior
- expected user-visible result
- affected platform or platforms
- explicit constraints
- relevant acceptance criteria

Do not invent product requirements that were not requested.

If a minor implementation detail is unspecified, prefer the existing project convention.

## 2. Inspect the Existing Project

Before implementation:

1. read relevant project context
2. inspect the affected modules
3. inspect similar existing features
4. inspect relevant interfaces and contracts
5. inspect existing dependencies
6. inspect relevant tests

Prefer extending an established pattern over introducing a parallel architecture.

## 3. Identify Affected Areas

Determine which parts may be affected.

Examples:

- UI
- ViewModel / presentation
- domain
- repository
- local storage
- network API
- backend
- database
- migrations
- navigation
- dependency injection
- tests

Do not modify areas that are unrelated to the feature.

## 4. Check Module Boundaries

Before creating or changing modules:

- verify existing module ownership
- respect dependency direction
- avoid circular dependencies
- avoid feature-to-unrelated-feature dependencies
- keep shared code genuinely shared

Create a new module only when it has a clear architectural responsibility.

## 5. Produce a Short Plan

For non-trivial work, produce a concise implementation plan before substantial editing.

The plan should include:

- affected modules
- important files or components
- data flow
- new contracts if required
- persistence/API changes if required
- tests to add or update

Do not produce an unnecessarily long design document for a straightforward feature.

## 6. Implement Incrementally

Prefer implementing in coherent steps.

A typical flow may be:

1. contracts/models
2. data/persistence
3. business logic
4. presentation state
5. UI
6. navigation/integration
7. tests

The exact order should follow the project's architecture.

Keep intermediate code compilable where practical.

## 7. Reuse Existing Infrastructure

Before adding:

- library
- utility
- abstraction
- service
- mapper
- module

check whether an existing solution already exists.

Do not duplicate infrastructure.

## 8. Dependencies

When a new dependency is genuinely required:

1. verify the project does not already provide equivalent functionality
2. verify compatibility with the active stack
3. add it only to modules that require it
4. explain why it was needed

Do not add a dependency solely to avoid a small amount of straightforward code.

## 9. Persistence and API Changes

If the feature changes persistence or APIs:

- preserve compatibility where required
- use new database migrations rather than modifying applied migrations
- validate serialization changes
- consider existing stored data
- consider old clients when backend APIs change

Follow database and backend stack rules.

## 10. UI Features

For UI work:

- define state ownership
- preserve unidirectional data flow
- keep business logic outside UI code
- handle loading, content, empty, and error states where relevant
- keep navigation at an appropriate boundary
- reuse established design-system components

For Compose work, apply the Compose stack rules.

## 11. Failure Cases

Consider relevant failure scenarios.

Examples:

- network unavailable
- backend error
- invalid input
- missing data
- permission denied
- persistence failure
- authentication expiration
- duplicate operation

Do not add complex handling for impossible or irrelevant scenarios.

## 12. Testing

Add or update tests proportional to the change.

Prefer:

- unit tests for business logic
- regression tests for discovered edge cases
- integration tests for persistence/backend behavior
- UI tests for important user interactions

Avoid testing implementation details that provide little confidence.

## 13. Verification

After implementation:

1. build affected modules
2. run relevant tests
3. run lint/static checks when applicable
4. inspect the final diff
5. check for unrelated changes
6. check for debug code
7. check for accidental secrets
8. check module dependency changes

If something cannot be verified, report it explicitly.

## 14. Final Report

Report:

- what was implemented
- affected modules
- important architectural decisions
- tests/checks performed
- remaining risks or assumptions

For every newly created file also report:

- file name and size
- purpose
- short responsibility

For every new dependency report:

- dependency
- affected module
- purpose
- why the existing stack was insufficient
