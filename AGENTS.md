# Project Agent Instructions

## Goal

Produce production-quality changes that follow the existing project architecture and conventions.

Prefer minimal, focused changes over broad rewrites.

## Before Changing Code

For non-trivial tasks:

1. Inspect the relevant code first.
2. Read the project context when relevant:
   - `.ai/context/PROJECT.md`
   - `.ai/context/ARCHITECTURE.md`
   - `.ai/context/DECISIONS.md`
3. Identify affected modules and dependencies.
4. Check existing implementations and conventions.
5. Create a short implementation plan before making substantial changes.

Do not invent architecture that is not present in the project.

## Project Context

The project-specific context lives in:

- `.ai/context/PROJECT.md`
- `.ai/context/ARCHITECTURE.md`
- `.ai/context/DECISIONS.md`

Treat these documents as project guidance.

When documentation conflicts with the actual codebase:

1. verify the current implementation
2. mention the inconsistency
3. do not silently assume the documentation is correct

## Global Rules

Follow the global development rules provided by the development environment.

These include rules for:

- engineering practices
- Git
- security
- destructive operations
- reporting

Project-specific instructions take precedence when they intentionally override a general convention.

## Stack Rules

Apply only rules relevant to the current project and affected files.

Possible stack rules include:

- Kotlin
- Kotlin Multiplatform
- Android
- Jetpack Compose
- Spring Boot
- PostgreSQL
- Docker
- YAML

Do not apply technology-specific rules to unrelated parts of the project.

## Architecture

Preserve existing architectural boundaries unless the task explicitly requires changing them.

Before introducing:

- a new module
- a new architectural layer
- a new dependency
- a new framework
- a new abstraction

first verify that the existing project does not already provide an appropriate solution.

Avoid duplicate architectural patterns.

## Dependencies

Before adding a new dependency:

1. inspect existing dependencies
2. check whether the problem is already solved
3. prefer the project's established library
4. verify compatibility with the project stack
5. explain why the new dependency is necessary

Do not introduce multiple libraries for the same responsibility without a concrete reason.

## Implementation

During implementation:

- keep changes scoped to the requested task
- avoid unrelated refactoring
- follow existing naming conventions
- reuse existing abstractions where appropriate
- preserve backward compatibility when required
- prefer simple solutions
- avoid speculative abstractions

Do not modify unrelated files only to make them stylistically consistent.

## New Files

Create new files only when they have a clear responsibility.

Before creating a new file, consider whether the responsibility belongs in an existing file or module.

When a new file is created, its purpose should be clear from:

- its name
- its package/module
- its responsibility

## Testing and Verification

After implementation, run the smallest relevant verification set.

Depending on the change this may include:

- compilation
- unit tests
- integration tests
- UI tests
- static analysis
- lint
- database migration verification
- Docker build
- affected module build

Do not silently ignore failing tests or build errors.

If verification cannot be performed, explicitly report why.

## Final Diff Review

Before completing a non-trivial task:

1. inspect the final diff
2. check for unrelated changes
3. check for accidental debug code
4. check for exposed secrets
5. check for unnecessary dependencies
6. check for architecture violations
7. check whether tests should be updated

## Reporting

When completing a non-trivial task, report:

- what changed
- why it changed
- tests/checks performed
- remaining risks or assumptions

When new files are created, also report for each file:

- file name and size
- purpose of the file
- a short description of its responsibility

## Active Rules

Project-specific and stack-specific rules are located in:

`.ai/rules/`

Before working on a non-trivial task:

1. inspect `.ai/rules/`
2. read the rules relevant to the affected technology and files
3. do not load unrelated stack rules unnecessarily

Always follow:

- `.ai/rules/general.md`
- `.ai/rules/security.md`
- `.ai/rules/git.md`

Apply stack-specific rules only when relevant.

Examples:

- Kotlin code → `kotlin.md`
- Android code → `android.md`
- Compose UI → `compose.md`
- KMP shared code → `kmp.md`
- Spring Boot → `spring.md`
- PostgreSQL → `postgres.md`
- Docker → `docker.md`

## Skills

Reusable workflows are located in:

`.ai/skills/`

Use the relevant skill when the task matches its purpose.

Default mapping:

- new or extended feature → `feature-development`
- bug, crash, regression, failing test → `bugfix`
- review of existing changes → `code-review`
- schema or data migration → `database-migration`

Before starting a non-trivial task:

1. identify the matching skill
2. read its `SKILL.md`
3. follow that workflow together with the active project rules

Do not load unrelated skills unnecessarily.

## Basic Memory

Use Basic Memory for durable project knowledge that should survive across sessions.

Suitable information includes:

- important architectural decisions
- non-obvious project conventions
- rejected approaches and why they were rejected
- recurring implementation constraints
- known integration quirks
- lessons learned from significant bugs or incidents

Do not store:

- temporary debugging notes
- raw logs
- secrets or credentials
- large code dumps
- trivial implementation details
- information already clearly documented in project source files

Project documentation remains the primary source of truth:

- `.ai/context/PROJECT.md`
- `.ai/context/ARCHITECTURE.md`
- `.ai/context/DECISIONS.md`

Use Basic Memory as supporting long-term memory, not as a replacement for canonical project documentation.
## Agent Roles

Reusable agent role instructions are located in:

`.ai/agents/`

Available roles:

- `architect`
- `implementer`
- `reviewer`
- `debugger`

Use the smallest set of roles necessary for the task.

### Default Routing

Use `architect` when:

- the task is non-trivial
- multiple modules are affected
- architecture or dependency boundaries may change
- a new module or abstraction may be needed
- database/API contracts may change

Use `debugger` when:

- there is a bug
- a crash occurs
- tests fail unexpectedly
- runtime behavior is incorrect
- the root cause is unknown

Use `implementer` when:

- the required change is understood
- an implementation plan already exists
- the task is straightforward enough to implement directly

Use `reviewer` after non-trivial implementation when:

- multiple files were changed
- architecture was affected
- persistence/security/concurrency was affected
- regression risk is meaningful

### Preferred Workflows

For a normal feature:

`architect`
→ `implementer`
→ `reviewer`

For a bug:

`debugger`
→ `implementer`
→ `reviewer`

For a trivial change:

`implementer`

For review-only work:

`reviewer`

Do not invoke extra roles merely to simulate a multi-agent workflow.

Before acting as a role, read its instruction file from:

`.ai/agents/<role>.md`

## Workflows

Reusable task workflows are located in:

`.ai/workflows/`

Use the matching workflow for non-trivial tasks.

Default mapping:

- new or extended feature → `feature.md`
- bug, crash, regression, failing test → `bugfix.md`

Before starting a non-trivial task:

1. identify the task type
2. read the matching workflow
3. follow the workflow together with the relevant skill, agent roles, project context, and active rules

Preferred mappings:

Feature:

`feature.md`
→ `architect`
→ `implementer`
→ `reviewer`

Bugfix:

`bugfix.md`
→ `debugger`
→ `implementer`
→ `reviewer`

Do not invoke a multi-agent workflow for trivial changes when a single implementer is sufficient.
