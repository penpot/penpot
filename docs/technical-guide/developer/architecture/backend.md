---
title: Backend app
desc: Dive into self-hosting, configuration, developer insights (architecture, data model), integration, and troubleshooting. See Penpot's Technical Guide.
---

# Backend app

This app is in charge of CRUD of data, integrity validation and persistence
into a database and also into a file system for media attachments.

When a user deletes a file, the backend first marks it with `deleted_at`. Ordinary file reads exclude marked files. `purge-file-scheduler` submits `purge-file` jobs for files whose own deletion deadline has arrived. Parent purge jobs submit files that qualify through an ancestor's deadline. Some reads, such as restore and [linked library reads](#linked-library-reads), can still use marked rows under their own access rules.

The trash hides a file as soon as its own or its project's deletion deadline arrives. `restore-deleted-team-files` runs directly in one transaction when the SSE stream opens. It checks the current paths, the authenticated profile, team edit permission and deadlines under lock. A marked profile cannot restore files even if it still has team membership. If a deadline for an object being restored has expired, the whole request fails. When a project reopens, unselected files remain in the trash; selected files with a different non-null deadline remain deleted and are not reported as restored. Matching deadlines are a compatibility heuristic, not proof of a shared deletion: an independent mark with the same deadline can be cleared. An empty list of restored files does not tell the dashboard whether the project reopened; for a project restore it checks the project's updated state. The stream reports progress and sends `:end` with the restored IDs after commit. A lock conflict sends `:error` with `:database-unavailable` without retrying.

New deletions mark only the requested profile, team, project or file. An ancestor's deadline never extends a descendant's own deadline. For example, an independently expired file can be purged while its project is still restorable. The purge schedulers discover due marks and enqueue jobs without an activation flag. `deletion-source` identifies the marked object by `type` and `id`, but is not authority by itself: each job locks and rechecks the root's current deadline, the current path and the applicable profile and default-reference guards. A due parent can authorize deletion of a child with no mark or a later deadline. A restore followed by a new deletion of the same root is governed by its current state, not an identity stored in the job.

A deadline copied by 2.20 can authorize an independent purge. For example, an expired file can disappear while its project remains protected as a profile default, even with identical deadlines. A project source protects that project and its files if any profile references it as a default. A file or font variant source does not inherit ancestor guards. A variant must still belong to the expected team. A team source protects defaults referencing the team or any of its projects throughout the cascade. A marked owner blocks that source unless another membership exists.

Cron staggers root discovery so the five scans do not all compete for maintenance slots at once. Each runs every three hours in the cron parser's time zone, starting at 00:25 for files, 01:00 for projects, 01:35 for teams, 02:10 for profiles and 02:45 for team fonts. These times determine when cron tries to submit a job, not when a worker starts it. An active sweep excludes another for the same entry. The schedule does not change deletion deadlines.

Each scheduler streams all eligible roots and submits their jobs in one PostgreSQL transaction. Producers share one exclusive job per object within the tenant's `:maintenance` queue and keep its source and path until it terminates. Purge jobs share `:maintenance` with other maintenance. On deletion, `hard-delete-objects` records the deleted IDs in `props.objects` and the marked object in `props.deletion-source`. Telemetry omits both. A backlog does not limit admissions; a worker claims work only when the queue has a free slot.

The `delete-object` job is retired. New workers do not claim pending Valkey jobs. Migration `0167-delete-legacy-jobs` discards pending and completed legacy jobs and their events without replay, and purge schedulers discover eligible roots from the deletion dates already stored on them. A traffic switch alone does not stop old workers.

Soft delete keeps a published library's links until physical deletion, so authorized consumers can still read it through a valid path. `purge-file` deletes an eligible library and its owned rows in one transaction without waiting for linked consumers or copying assets into them. The delete removes its links; designs that depend on them can be affected. Unpublishing removes incoming links and their sync rows immediately without copying assets or changing consumer files. Republishing does not restore removed links. A new link requires a published destination with a live path.

On a stop-upgrade-start upgrade, stop all old writers before starting the new backend. Migration `0166-cleanup-private-library-links` automatically removes historical links to unpublished files and the matching sync rows. For rolling upgrades, preregister the migration, run the batches in `operations/2.21.0-unified.md` and repeat them after all old writers and their transactions finish. Both paths preserve links to published libraries, including those in the trash. Neither copies assets or edits file contents. Designs can lose access to assets, and republishing does not restore removed links.

A tab still running the 2.20 frontend against the 2.21 backend can incorrectly promise that unpublishing will not break designs. The backend already removes incoming links without copying assets. Moving a published library to the trash keeps its links.

A separate issue can occur when that tab opens an active file that still links to a same-team library whose file or project is marked for deletion. The 2.21 `get-file-libraries` response includes the library. The 2.20 frontend requests `get-file` and `get-file-object-thumbnails` directly. A `:not-found` response can lead to an error page instead of opening the workspace. This temporary incompatibility is accepted during the upgrade. After a reload, the tab runs the 2.21 frontend, which uses `get-linked-library` and `get-linked-library-fragment` for marked libraries and skips their thumbnails. Reloading does not restore removed links and may lose unsaved changes.

Cron, reconciliation and runners start after migrations. Migration `0167-delete-legacy-jobs` removes the `objects-gc` schedule and its history across the database. It leaves PostgreSQL jobs intact. Rolling upgrades skip this migration at startup and remove the schedule and history once after old writers stop, before deleting legacy jobs in batches.

`purge-project-scheduler` discovers due projects. `purge-project` submits all eligible `purge-file` jobs. If any files remain, the runner reschedules the same parent row for 30 seconds later after child submissions commit. The parent releases its slot and waits without spending retries or recording a terminal result. Each claim rechecks the current root, deadline and path under locks. Once no files remain, the parent commits the deletion and audit event together. The runner records completion in a separate transaction.

`purge-team-scheduler` finds due teams. `purge-team` submits all eligible `purge-project` and `purge-team-font` jobs in the same pass. The root can authorize children within its current scope, even if they have no deletion mark. Project jobs pass the team source on to their file jobs. `purge-team` retains the photo until the last project and font variant are gone, then touches it and deletes the team in one transaction. Storage GC still decides when to remove shared blobs.

`purge-team-font-scheduler` discovers font variants with an expired individual deadline. Only `purge-team-font` rechecks and deletes an eligible variant.

If `permanently-delete-team-files` cannot lock a selected project or file, the transaction rolls back all deadline changes and the open SSE stream sends an `error` event with code `database-unavailable`. A changed selection instead returns `delete-scope-changed`. Neither case triggers an automatic retry.

`delete-profile` locks the profile and sets `deleted_at` to seven days after the first request. It keeps any existing mark. Organization cleanup, session invalidation and permission notifications do not wait for purge. Authentication requires an unmarked profile even if a response creates a session after invalidation. A new account can reuse the email but does not inherit the old profile's credentials or access requests. There is no account restore operation.

The scheduler compares the profile deadline with a PostgreSQL `clock_timestamp()` cutoff. A queued purge, including a child acting on the profile's behalf, checks the deadline again under lock against PostgreSQL `now()`. The deadline permits purge; it does not guarantee removal at that instant. SREPL `delete-profile!` and `:expire-demo-profile` do not add the RPC's seven days.

`check-team-for-admission` locks the live team, its memberships and owner profiles in the transaction that admits members or assigns a successor. It then checks visibility before the membership change can make a hidden team visible. If admission commits first, `delete-profile` sees the new participant when it counts members. If the sole member's owner profile is already marked for deletion, admission fails even before the deadline. An organization-only invitation does not require a team. A mark on the sole owner hides a team immediately if the owner is its only member. With other members, the team stays visible until that profile deadline passes. A co-owner prevents this rule from hiding the team. After committing new `purge-team` jobs for active shared teams, `purge-profile` asks each backend to revalidate subscriptions to those teams and their files.

`purge-profile-scheduler` finds due profiles. `purge-profile` keeps the profile and its relationships while removing eligible teams. A profile source requires the marked profile to remain the team's only owner, not its only member. A team deadline is not required. Co-ownership and unverified defaults can still block finalization. A child can retry while another profile references a protected default; the parent keeps waiting without duplicating that check. Personal default references have additional guards; an organization Personal Projects team without a personal default reference follows the organization deletion rules instead. Deleting a profile detaches its jobs rather than waiting for them to expire; detached user jobs retain their user-job retention policy and cannot publish a new result.

During rolling upgrades, keep the usual worker order unless the old `jobs-gc` retention is shorter than the user job TTL or jobs without expiry need protection. In those cases, prevent detachment until old workers and their transactions finish. See “Retention during overlap” in `operations/2.21.0-unified.md`.

With `disable-admin-console`, `delete-profile` rejects an account deletion if the profile owns a live shared team, but can accept it after `delete-team` marks a shared non-default team for deletion. Once the profile expires, `purge-profile` submits `purge-team` under the profile source. It does not need `purge-team-scheduler` to run first. After the team and its memberships are gone, the profile job can complete without deleting the other members' profiles. If an earlier profile job already finished with `owned-team-has-participants`, the scheduler can submit a new job for the still-marked profile without changing the old outcome.

The parent job row tracks ordinary waiting; there is no continuation job or cron entry. If the lease expires between commits, a replayable job can be reclaimed. The next attempt can find the target absent or the children already queued. It must not repeat the deletion audit or infer that the parent is empty from zero new admissions. After a terminal failure, the root scheduler can rebuild the branch from its current deletion mark, even for children without their own mark.

Three daily jobs remove expired rows in batches. `purge-file-snapshots` and `purge-file-assets` recheck each resource's own deadline regardless of deletion marks on the file, project or team. Both take a shared lock on the file and skip busy files so they do not race with restore or physical file purge. Neither job locks the project, team or owner. `purge-file-snapshots` uses the deadline on `file_change` to remove expired snapshots (`kind = 1`), with or without a label, and their payloads in one transaction. A branch or base revision reference protects the snapshot even if the row that references it is marked for deletion. Revisions and their payloads stay until file purge. `purge-file-assets` removes media, file thumbnail and object thumbnail rows already marked for deletion once their deadlines pass. It does not determine which media are unused. Object thumbnails expire independently by file, tag and object ID. `purge-file-assets` counts only rows it deletes and queues their Storage references for review in the same transaction. A failed delete or Storage update rolls back the whole batch, not other batches. `upload-sessions-gc` reclaims expired consumed sessions. It reclaims unconsumed sessions after an hour only when no active import references them. These jobs release references; only storage GC removes bytes. The paused `file-gc` does not currently process unused assets or fragments. Existing fragments, including those already marked for deletion, remain until their future collector rechecks references.

Only a direct call to `app.tasks.file-gc/execute` runs the legacy repair. It skips busy files and stale revisions, locks the current project and checks team visibility before loading data. The exclusive team row lock also prevents library links and project paths from changing while migrations read dependencies. Both `file-gc` and its scheduler remain paused.

These three collectors delete rows and touch the released Storage objects in the same transaction. They do not lock their own job row. A batch that still meets the cleanup rules can commit after lease loss. An interruption during a batch rolls it back and stops the sweep, even when JDBC wraps the interruption in a SQL exception. An ordinary SQL error rolls back its batch but does not stop later batches. Earlier commits stand. The next sweep checks the remaining candidates against current data.

`assemble-file-media-object` and `create-font-variant` check edit permission first. Fonts also require team ownership of an existing font and room under the variant quota. A short transaction checks all upload sessions and rejects the whole batch if any session is unavailable, incomplete, repeated or reserved by an active import. It commits consumption before downloading the first chunk. This frees quota immediately. After that commit, retry with new sessions for every format, even if only one download, validation, conversion or attachment failed.

Consumption does not delete the chunks. For images and fonts, `upload-sessions-gc` uses a deadline one hour after the consumption transaction starts, regardless of the upload’s age. This is a grace period, not a guarantee against profile purge or a longer download. Binfile imports instead consume the session after assembly and make it eligible for collection immediately.

The backend runs four internal PostgreSQL queues: `:application` for application work such as email, `:webhook-delivery` for deliveries, `:binfile-processing` for package imports and exports and `:maintenance` for maintenance. Cron always uses `:maintenance`. Each queue has its own [capacity per worker instance](/technical-guide/configuration/#worker-queue-parallelism). Jobs on `:maintenance` share four slots by default; no job type has reserved slots. See the [backend guide](/technical-guide/developer/backend/#internal-queues) for routing.

After PostgreSQL confirms a claim, the runner checks that the attempt is still active before invoking the handler. Retrying this read after a transient database error does not start a new attempt or consume an import's upload.

A binfile import locks the owned upload session to list its chunks, then releases the connection while copying them from Storage. Before consuming the session, it locks it again, checks the ordered object IDs and sizes and locks the active attempt. Cancellation uses the same lock order: upload session before job. The file write transaction starts only after preparation.

For each internal library link, v1 and v3 importers lock the team graph once, validate the link, insert it and write its sync date in the same transaction. An external link can conflict with one already inserted, so the importer checks that the direct link exists before writing its sync date.

V3 `:link-later` imports decide external links before remapping references. On the first unique editable match, the importer tries once to lock the destination team's library graph without waiting. If the graph is busy, no external match gets remapped. Otherwise the importer holds the graph through commit to exclude moves and unpublishing. It rechecks each unique editable match by ID, live path, team, publication, slug and edit permission before choosing it. A later save, rename or move to trash does not change the chosen ID.

The importer locks the destination project and team, not the candidate file or its project for this decision. Foreign key checks and writes can still wait. The same transaction saves the imported files, direct links, sync dates and initial history bases. Required package links still undergo their own checks. For pending choices the importer rereads only the original candidate IDs, never newly imported files.

V3 exports read the graph and files in one repeatable-read transaction. They take shared row locks on package files and on the source read for `tokens-status.json`. This lets two exports read libraries in different orders without blocking each other, while writers must wait for the locks to clear.

With `:include-libraries`, v3 exports reuse the package graph for external tokens. They follow links from the current file only, including when reading a source to write `tokens-status.json`. With `:link-later`, the direct links in the manifest cannot establish indirect access, so the exporter queries the graph when it encounters an external source.

Uploading a binfile export to Storage does not publish it. The runner attaches the resource only when the attempt is still valid and the job still has an owner. Physical profile deletion clears `job.profile_id`. If that happens before completion, a valid attempt cancels the job and leaves the uploaded object for Storage GC.

`update-file-v2` saves the file without locking the project or changing `project.modified_at`. Saving a file alone does not change the order of projects sorted by that timestamp.

## Backend structure

Penpot backend app code resides under <code class="language-text">backend/src/app</code> path in the main repository.

@startuml BackendGeneral
!include https://raw.githubusercontent.com/plantuml-stdlib/C4-PlantUML/master/C4_Container.puml
!define DEVICONS https://raw.githubusercontent.com/tupadr3/plantuml-icon-font-sprites/master/devicons
!include DEVICONS/react.puml
!include DEVICONS/java.puml
!include DEVICONS/clojure.puml
!include DEVICONS/postgresql.puml
!include DEVICONS/redis.puml
!include DEVICONS/chrome.puml

HIDE_STEREOTYPE()

Container(frontend_app, "Frontend app", "React / ClojureScript", "", "react")

System_Boundary(backend, "Backend") {
    Container(backend_app, "Backend app", "Clojure / JVM", "", "clojure")
    ContainerDb(db, "Database", "PostgreSQL", "", "postgresql")
    ContainerDb(redis, "Broker", "Redis", "", "redis")
}

BiRel(frontend_app, backend_app, "Open", "websocket")
Rel(frontend_app, backend_app, "Uses", "RPC API")
Rel(backend_app, db, "Uses", "SQL")
Rel(redis, backend_app, "Subscribes", "pub/sub")
Rel(backend_app, redis, "Notifies", "pub/sub")

@enduml

```
  ▾ backend/src/app/
    ▸ cli/
    ▸ http/
    ▸ migrations/
    ▸ rpc/
    ▸ setup/
    ▸ srepl/
    ▸ util/
    ▸ tasks/
      main.clj
      config.clj
      health.clj
      http.clj
      jobs.clj
      metrics.clj
      migrations.clj
      nitrate.clj
      rpc.clj
      setup.clj
      srepl.clj
      system.clj
      worker.clj
      ...
```

* <code class="language-text">main.clj</code> defines the app global settings and the main entry point of the
  application, served by a JVM.
* <code class="language-text">config.clj</code> defines of the configuration options read from linux
  environment.
* <code class="language-text">http</code> contains the HTTP server and the backend routes list.
* <code class="language-text">migrations</code> contains the SQL scripts that define the database schema, in
  the form of a sequence of migrations.
* <code class="language-text">rpc</code> is the main module to handle the RPC API calls.
* <code class="language-text">http/websocket.clj</code> manages WebSocket subscriptions to files and teams. The server checks team access before replacing a subscription and again after registering the new channel, before forwarding messages. This catches revocations during organization lookup. Each backend rechecks its subscriptions periodically and when <code class="language-text">rpc/notifications.clj</code> publishes access changes on the bus.
* <code class="language-text">setup</code> initializes the environment (loads config variables, sets up the
  database, executes migrations, loads initial data, etc).
* <code class="language-text">srepl</code> sets up an interactive REPL shell, with some useful commands to be
  used to debug a running instance.
* <code class="language-text">cli</code> sets a command-line interface, with some more maintenance commands.
* <code class="language-text">metrics.clj</code> has some interceptors that watches RPC calls, calculate
  statistics and other metrics, and send them to external systems to store and
  analyze.
* <code class="language-text">worker.clj</code> and <code class="language-text">tasks</code> define some async tasks that are executed in
  parallel to the main http server (using java threads), and scheduled in a
  cron-like table. They are useful to do some garbage collection, data packing
  and similar periodic maintenance tasks.
* <code class="language-text">db.clj</code>, <code class="language-text">emails.clj</code>, <code class="language-text">media.clj</code>, <code class="language-text">msgbus.clj</code>, <code class="language-text">storage.clj</code>,
  <code class="language-text">rlimits.clj</code> are general libraries to use I/O resources (SQL database,
  send emails, handle multimedia objects, use REDIS messages, external file
  storage and semaphores).
* <code class="language-text">util/</code> has a collection of generic utility functions.

### RPC calls

The RPC (Remote Procedure Call) subsystem consists of a mechanism that allows
to expose clojure functions as an HTTP endpoint. We take advantage of being
using Clojure at both front and back ends, to avoid needing complex data
conversions.

  1. The frontend calls a command and passes its parameters.
  2. Params are string-encoded using
     [transit](https://github.com/cognitect/transit-clj), a format similar to
     JSON but more powerful.
  3. The call goes to `/api/main/methods/<name>`. `/api/rpc/command/<name>` remains available for older clients.
  4. The RPC module decodes the parameters and calls the method declared with `sv/defmethod` under `backend/src/app/rpc/commands/`.
  5. The result value is also transit-encoded and returned to the frontend.

This way, frontend can execute backend calls like it was calling an async function,
with all the power of Clojure data structures.

### Image attachments

The backend uploads image bytes to Storage before locking the destination. It takes shared locks on the live file, project and team, rechecks the path and edit permission, then inserts the media reference. Other image and thumbnail attachments can hold the same locks concurrently. A conflicting writer can still cause a `503` because the attachment does not wait for those locks.

### Linked library reads

`get-file-libraries` lists the dependencies of a live source file, including libraries whose file or project is marked for deletion. The server checks read access to the source and follows only links within its team, including indirect links through marked libraries. The client cannot change this rule. The inventory and `get-view-only-bundle` each use one read-only transaction and return `Cache-Control: no-store`.

File migrations can resolve the same dependencies even when migrating a marked library. This does not grant direct access to marked files or change which libraries enter an export package: the package follows links to published libraries in the same team.

Use `get-linked-library` with the source `file-id` and the `library-id`. If the response contains pointers, use `get-linked-library-fragment` with both IDs and the `fragment-id`. Each request checks the source permission and current links again. A fragment must belong to the library and appear in its current data. These scoped responses use `Cache-Control: no-store`. `get-file` and `get-file-fragment` do not grant this access by ID alone.

The workspace opens active libraries with `get-file` and skips thumbnail requests for marked libraries. If an active library or one of its fragments returns `not-found`, the workspace refreshes the inventory and retries the complete read once. It uses scoped reads if the entry is now marked and bypasses the browser cache if it is still active. Only a current inventory can confirm that a dependency is gone. A failed read never unlinks a library or changes the design. If the initial inventory fails, the workspace warns the user and opens without checking for library updates. If a library or fragment still fails after retries, the workspace warns the user and continues loading the other libraries. Thumbnail failures do not affect library content. Authentication errors still go to the session error handler. If the library already loaded, the workspace keeps its data and local edits. A concurrent restore can still require a later read to obtain the restored version.

If linking another library starts a new load for a shared dependency, the workspace cancels the earlier link-triggered load for that dependency. A superseded load cannot remove the copy that the new load installed. This does not change the dependency's link or cancel a restore.

The libraries dialog removes the local entry before running `sync-file` so it does not copy pending library values. If the library was the effective tokens source, the dialog switches to local tokens. Neither step waits for the server. After unlink succeeds, the workspace refreshes the inventory and reloads the library if another path still reaches it.

`update-file-library-sync-status` records a date for a direct or indirect dependency. It requires edit access to both live files in the same team and checks that a path still exists under the team graph lock. A stored date does not grant read access or restore a link. An editor can still apply updates from a marked dependency to the consumer. The workspace does not send a sync date for a dependency it knows is marked, and it offers only updates that would change the consumer. Assets still shows the marked library's resources but does not link to its workspace.

`get-view-only-bundle` rejects a share link if the source file, project or team is marked for deletion or if the owner's deletion hides the team. It checks access and reads the bundle in the same database snapshot.

`get-view-only-bundle` applies migrations in memory without saving the file or its libraries. For a share link, it keeps library metadata even when no component is in scope. The bundle includes only the names of allowed pages and the library components those pages need. For files with `token-values/v1`, it includes only active tokens applied on the allowed pages and the active tokens they reference. Membership bundles can include all active tokens. Both use the same dependency snapshot to select the token source and load libraries. A share link never exposes library pages or authorizes separate reads of library fragments.

For files with `token-values/v1`, `get-page` and `get-file-data-for-thumbnail` resolve an external token source through the live consumer's current links, within the same team and in the same database snapshot as the consumer permission check. The source can be marked for deletion as long as a valid path remains. These responses use `Cache-Control: no-store` when the consumer uses an external source, even if the path no longer exists. `get-page` still enforces the share link's page scope, and a share link alone does not grant access to thumbnail data. Neither endpoint returns the library itself.

### PubSub

To manage subscriptions to a file, to be notified of changes, we use a redis
server as a pub/sub broker. Whenever a user visits a file and opens a
websocket, the backend creates a subscription in redis, with a topic that has
the id of the file. If the user sends any change to the file, backend sends a
notification to this topic, that is received by all subscribers. Then the
notification is retrieved and sent to the user via the websocket.

