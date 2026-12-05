# Psql

`scripts/psql` is a wrapper around `psql` that connects to the Penpot PostgreSQL database using environment variables (`PENPOT_DB_HOST`, `PENPOT_DB_USER`, `PENPOT_DB_PASSWORD`, `PENPOT_DB_NAME`) with sensible defaults for local development.

## When to use

- Running ad-hoc SQL queries against the Penpot database.
- Inspecting schema, migrations, or data during development or debugging.

## How to use (CLI)

```bash
# Default connection (penpot db, postgres host)
scripts/psql -c "SELECT version();"

# External test database named penpot_test at the selected host
scripts/psql --test -c "SELECT * FROM migrations;"

# External legacy workspace-named test database
scripts/psql --test --ws 1 -c "SELECT * FROM migrations;"

# Custom host/user/database
scripts/psql --host myhost --user myuser --db mydb
```

`--ws N` only applies together with `--test`: it selects the name `penpot_test` on `--ws 0` and `penpot_test_wsN` on `--ws N`. These names are not automatically created or isolated by devenv. `scripts/db-schema` accepts the same flags. `scripts/psql` uses `PENPOT_DB_*`, not `PENPOT_TEST_DATABASE_*`; neither command automatically targets a managed instance. Configure the actual host, port and credentials explicitly if needed, and verify the target.

`scripts/psql` must be invoked from the repo root so the path resolves.

## Recreate the selected backend test database

`scripts/recreate-test-db --yes` drops and creates only the database selected by `PENPOT_TEST_DATABASE_URI`. It is destructive: stop test runs first and verify the current environment selects the intended database. It never terminates sessions; a busy database makes the drop fail. A failed create after a successful drop leaves the database absent. It connects to the `postgres` maintenance database and needs permission to drop and create databases. Tests use a fake `psql` and never connect to PostgreSQL: `python3 scripts/test_recreate_test_db.py`.

The script's own URI defaults to `postgresql://postgres/penpot_test`; username and password default to `penpot`. Unlike this tool, backend DB-backed fixtures require an explicit URI. The script supports a single host, optional port and percent-encoded URI credentials; query `user` and `password` override URI credentials, which override `PENPOT_TEST_DATABASE_USERNAME` and `PENPOT_TEST_DATABASE_PASSWORD`. It supports `sslmode` and rejects all other query parameters, including database or host overrides, duplicate keys, malformed URIs and names other than `penpot_test` or `penpot_test_` followed by ASCII letters, digits or underscores (at most 63 bytes total). It clears inherited `PG*` variables to prevent libpq overrides, passes credentials in the child environment rather than arguments, disables psql startup files and password prompts, and suppresses psql output to avoid disclosing secrets. Other connection options and client certificate configuration are not supported.

These are tool-specific fallbacks, not values to copy into another environment. `recreate-test-db` targets an external DB unless explicitly configured otherwise; it is not the normal managed cleanup path. Use managed `stop` and `cleanup` instead; see `mem:backend/testing`.
