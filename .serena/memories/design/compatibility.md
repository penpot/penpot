# Bound compatibility in time and by contract

Before adding an alias, optional field, second reader, fallback path or versioned envelope, identify the producer, reader, stored state, supported versions and duration of coexistence. Which contract requires the combination? What happens without the fallback? What event ends the obligation? Decide explicitly whether to preserve, migrate, reject or accept a known incompatibility. Do not silently drop a supported reader or writer.

Check old writer → new reader and new writer → old reader separately. A queued payload can outlive its writer; an open browser tab can outlive the server it loaded from. Check actual released formats, persisted rows and supported upgrade paths, not just HEAD. An intermediate commit on a working branch does not establish a legacy format. Conversely, absence of one SHA does not rule out equivalent released code. Follow `AGENTS.md` for branch and release evidence.

## Would this still run after every installation upgrades?

If not, prefer an upgrade step. A permanent `objects-gc-retirement` component would need configuration, startup ordering, execution and maintenance even after there was nothing left to retire. `backend/src/app/migrations/sql/0167-delete-legacy-jobs.sql` removes the old `objects-gc` schedule and history and retires non-PostgreSQL jobs rather than teaching the new runner to replay them. This is not a blanket deletion of PostgreSQL jobs.

A one-time cleanup is insufficient while old writers can recreate the state. Identify the last writer and arrange the ordering first; do not assume normal startup and a rolling upgrade have the same boundary. A permanent worker needs an ongoing producer. See `mem:backend/jobs` for the migration boundary and `mem:backend/deletion-lifecycle` for how eligible deletion work is rediscovered.

## Different compatibility questions have different answers

- **Old input mechanism:** `app.tasks.import-binfile` requires `:upload-id`. A missing session does not justify reading `job.resource_id` as a second import source. Check the actual creation request, stored params and ownership contract in `mem:backend/binfile` before inferring support from an old column.
- **Former option:** accepting a request that contains `:include-deleted-libraries` is not a promise to honor two behaviors. `get-file-libraries` and `get-view-only-bundle` include reachable marked dependencies even when the former option is false. Do not restore a switch merely because a client once sent it.
- **Older frontend:** a 2.20 tab against a 2.21 backend can receive a marked dependency and then fail when fetching it directly. The accepted temporary incompatibility does not justify broadening direct file access. Reloading changes the reader, may lose unsaved changes and cannot recreate removed links. See `mem:backend/deletion-lifecycle` for scoped access and the exact overlap.
- **Real retained state:** old deletion marks can survive the upgrade. Restore still accounts for matching legacy deadlines; equality is a heuristic, not proof of common origin. Removing a legacy job does not remove every compatibility obligation concerning its data.
