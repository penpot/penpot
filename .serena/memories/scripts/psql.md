# Psql

`scripts/psql` is a wrapper around `psql` that connects to the Penpot PostgreSQL
database using environment variables (`PENPOT_DB_HOST`, `PENPOT_DB_USER`,
`PENPOT_DB_PASSWORD`, `PENPOT_DB_NAME`) with sensible defaults for local
development.

## When to use

- Running ad-hoc SQL queries against the Penpot database.
- Inspecting schema, migrations, or data during development or debugging.

## How to use (CLI)

```bash
# Default connection (penpot db, localhost)
scripts/psql -c "SELECT version();"

# Test database (ws0)
scripts/psql --test -c "SELECT * FROM migrations;"

# Isolated test database of another instance (ws1+)
scripts/psql --test --ws 1 -c "SELECT * FROM migrations;"

# Custom host/user/database
scripts/psql --host myhost --user myuser --db mydb
```

`--ws N` only applies together with `--test` (the main database is
shared by all instances): it selects `penpot_test` on `--ws 0` and
`penpot_test_wsN` on `--ws N`. `scripts/db-schema` accepts the same flags.

`scripts/psql` must be invoked from the repo root so the path resolves.

## Recreate the selected backend test database

`scripts/recreate-test-db --yes` drops and creates only the database selected by `PENPOT_TEST_DATABASE_URI`. It is destructive: stop test runs first and verify the current environment selects the intended database. It never terminates sessions; a busy database makes the drop fail. A failed create after a successful drop leaves the database absent. It connects to the `postgres` maintenance database and needs permission to drop and create databases. Tests use a fake `psql` and never connect to PostgreSQL: `python3 scripts/test_recreate_test_db.py`.

The URI defaults to `postgresql://postgres/penpot_test`; username and password default to `penpot` (the backend test helper and `app.config` defaults). The script supports a single host, optional port and percent-encoded URI credentials; query `user` and `password` override URI credentials, which override `PENPOT_TEST_DATABASE_USERNAME` and `PENPOT_TEST_DATABASE_PASSWORD`. It supports `sslmode` and rejects all other query parameters, including database or host overrides, duplicate keys, malformed URIs and names other than `penpot_test` or `penpot_test_` followed by ASCII letters, digits or underscores (at most 63 bytes total). It clears inherited `PG*` variables to prevent libpq overrides, passes credentials in the child environment rather than arguments, disables psql startup files and password prompts, and suppresses psql output to avoid disclosing secrets. Other connection options and client certificate configuration are not supported.

These are fallbacks, not values to copy into another environment. `manage.sh` injects the database and Redis test URIs per devenv workspace, CI sets its own test URI and credentials, and an environment without test variables uses backend defaults. Use the variables of the environment where the command runs; never copy or hardcode values from CI or a different workspace. See `mem:backend/testing`.

## Native Tool Available (OpenCode V2)

A native OpenCode V2 tool `penpot-psql` is available. It is defined in
`.opencode/plugins/penpot.js` and registered through `setup()`. The LLM can
call it directly with:
- `sql`: SQL command string to execute
- `test`: Boolean flag to use the `penpot_test` database

Example usage by the LLM:
```
penpot-psql(sql="SELECT version();")
penpot-psql(sql="SELECT * FROM migrations;", test=true)
```
