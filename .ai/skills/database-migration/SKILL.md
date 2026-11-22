---
name: database-migration
description: Design, review, and implement safe database schema or data migrations with attention to backward compatibility, locking, production data, rollback strategy, indexes, and application compatibility.
---

# Database Migration

Use this skill when changing database schema or performing data migrations.

## 1. Inspect Existing State

Before changing anything, inspect:

- existing schema
- migration framework
- migration naming/versioning
- relevant tables
- constraints
- indexes
- affected application code
- expected production data shape

Do not modify an already-applied migration.

## 2. Define the Change

Identify:

- schema change
- data migration
- affected tables
- affected application versions
- compatibility requirements
- expected row volume

## 3. Backward Compatibility

Consider whether old and new application versions may run at the same time.

Prefer staged migrations when needed.

Typical safe sequence:

1. add new nullable/backward-compatible structure
2. deploy application code supporting both old and new formats
3. backfill data if required
4. switch application behavior
5. remove legacy structure in a later migration

Avoid combining incompatible schema removal and application migration in one risky deployment unless explicitly justified.

## 4. Columns

Before adding or changing a column, consider:

- nullability
- default value
- existing rows
- data type
- storage cost
- table rewrite risk
- application compatibility

Do not add a non-null column to a large populated table without considering migration behavior.

## 5. Constraints

When adding:

- foreign keys
- unique constraints
- check constraints
- not-null constraints

verify that existing data satisfies them.

Consider staged validation for large tables where appropriate.

## 6. Indexes

Before adding an index, identify the exact query pattern it supports.

Consider:

- filter predicates
- join conditions
- sort order
- column order
- selectivity
- existing indexes
- write amplification
- storage cost

For large production tables, consider concurrent index creation when appropriate.

## 7. Large Data Changes

For large backfills or data migrations:

- avoid one massive transaction where practical
- consider batching
- avoid long-running locks
- estimate affected rows
- make progress observable if needed
- make the operation restartable when practical

## 8. Transactions

Use transactions deliberately.

Avoid holding transactions open during:

- network calls
- user interaction
- unrelated work

For large migrations, understand whether one transaction or staged commits are safer.

## 9. Production Safety

Potentially destructive operations require explicit user confirmation before execution.

Examples:

- `DROP`
- `TRUNCATE`
- destructive `ALTER`
- mass `DELETE`
- mass `UPDATE`
- irreversible conversion
- dropping indexes or constraints

Prefer reversible or staged alternatives.

## 10. Data Validation

Before destructive or transformative steps, verify affected data.

Examples:

- count affected rows
- check for nulls
- check duplicates
- inspect invalid foreign keys
- validate enum/domain values

## 11. Application Compatibility

Check affected:

- JPA entities
- JDBC queries
- repositories
- DTO mappings
- serialization
- APIs
- tests

Do not treat migration work as isolated from application code.

## 12. Rollback / Recovery

Define what happens if deployment fails.

Possible strategies:

- reversible migration
- forward-fix migration
- restore from backup
- application rollback with compatible schema

Do not claim rollback is safe unless it actually is.

## 13. Verification

After implementing the migration:

1. apply it to a representative local/test database
2. verify schema
3. verify existing data compatibility
4. run affected application tests
5. inspect query behavior where relevant
6. verify application startup
7. inspect final diff

## 14. Final Report

Report:

- migration name/version
- schema/data changes
- affected tables
- compatibility assumptions
- locking/performance risks
- verification performed
- rollback/recovery strategy
- remaining risks
