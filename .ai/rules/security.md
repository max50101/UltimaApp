# Security Rules

Never expose or commit:

- passwords
- access tokens
- API keys
- private keys
- production credentials
- secret environment variables

Do not modify production infrastructure or production data unless explicitly requested by the user.

Potentially destructive operations require explicit user confirmation before execution, including:

- deleting files
- deleting database data
- dropping database objects
- force pushing
- resetting Git history
- modifying credentials
- changing deployment configuration

Prefer reversible changes whenever possible.
