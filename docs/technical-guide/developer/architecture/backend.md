---
title: Backend app
desc: Dive into self-hosting, configuration, developer insights (architecture, data model), integration, and troubleshooting. See Penpot's Technical Guide.
---

# Backend app

This app is in charge of CRUD of data, integrity validation and persistence
into a database and also into a file system for media attachments.

When a user deletes a file, the backend first marks it with `deleted_at`. Ordinary file reads exclude marked files. `purge-file-scheduler` submits `purge-file` jobs for files whose own deletion deadline has arrived. Parent purge jobs submit files that qualify through an ancestor's deadline. Some reads, such as restore and [linked library reads](#linked-library-reads), can still use marked rows under their own access rules.

The trash hides a file as soon as its own or its project's deletion deadline arrives. `restore-deleted-team-files` always submits a job that rechecks permissions, current paths and deadlines under locks. If a deadline for an object being restored has expired, the whole request fails. When a project reopens, unselected files remain in the trash; selected files with a different non-null deadline remain deleted and are not reported as restored. Matching deadlines are a compatibility heuristic, not proof of a shared deletion: an independent mark with the same deadline can be cleared. The SSE stream can close without cancelling the job.

New deletions mark only the requested profile, team, project or file. Descendants retain their own marks. The purge schedulers discover due marks and enqueue jobs without an activation flag. A versioned `reason` identifies a root, but is not authority by itself: each job locks and rechecks the root's current deadline, the current path and the applicable profile and default-reference guards. A due parent can authorize deletion of a child with no mark or a later deadline. A restore followed by a new deletion of the same root is governed by its current state, not an identity stored in the job.

The purge jobs reuse the locked path to check references on marked teams and projects, even if those marks have not expired. With a team reason, `purge-file` applies only the team guard, which includes profile defaults that refer to any project in the team. `purge-project` also applies the guard for the marked target project.

Each scheduler streams all eligible roots and submits their jobs in one PostgreSQL transaction. Producers share one exclusive job per object within the tenant's `:cron` queue and keep its reason and path until it terminates. `preview-file-purge` checks a file's current deadline under lock without deleting anything. Preview and purge jobs share `:cron` with other maintenance. A backlog does not limit admissions; a worker claims work only when the queue has a free slot.

The `delete-object` and `file-data-gc` jobs are retired. New workers do not claim pending Valkey jobs. `jobs-gc` closes abandoned rows without replay, and purge schedulers discover eligible roots from their current state. Migration 0176 removes `object_deletion_order` and `root_only_deletion_marker`. Old workers that depend on those tables are incompatible with the new schema; a traffic switch alone does not stop them. Deploying a new frontend does not update open tabs: older tabs can omit marked libraries or show the previous unpublish warning until they reload.

Soft delete keeps a published library's links until physical deletion, so authorized consumers can still read it through a valid path. `purge-file` deletes an eligible library and its owned rows in one transaction without waiting for linked consumers or copying assets into them. The delete removes its links; designs that depend on them can be affected. Unpublishing removes incoming links and their sync rows immediately without copying assets or changing consumer files. Republishing does not restore removed links. A new link requires a published destination with a live path.

The [historical private library links rollout](../private-library-links-rollout.md) describes the offline cleanup for self-hosted upgrades and records the separate SaaS requirement. Old clients may remain open after the backend switch. Neither upgrade restores links already removed or files already physically deleted.

`purge-project-scheduler` discovers due projects. `purge-project` submits all eligible `purge-file` jobs. If any files remain, it reprograms the same parent job in the transaction that submits those jobs. The parent releases its slot and waits without spending retries or recording a terminal result. Each claim rechecks the current root, deadline and path under locks. Once no files remain, the parent deletes the project, writes the audit event and completes in one transaction.

`purge-team-scheduler` finds due teams. `purge-team` submits all eligible `purge-project` and `purge-team-font-variant` jobs in the same pass. The root can authorize children within its current scope, even if they have no deletion mark. `purge-team` retains the photo until the last project and font variant are gone, then touches it and deletes the team in one transaction. Storage GC still decides when to remove shared blobs.

`purge-team-font-variant-scheduler` discovers font variants with an expired individual deadline in its daily pass. Only `purge-team-font-variant` rechecks and deletes an eligible variant.

`purge-profile-scheduler` finds due profiles. `purge-profile` keeps the profile and its relationships while removing eligible teams, and checks current ownership and membership under locks. Shared owned teams and unverified default references can block finalization. Personal default references have additional guards; an organization Personal Projects team without a personal default reference follows the organization deletion rules instead. Deleting a profile detaches its jobs rather than waiting for them to expire; detached user jobs retain their user-job retention policy and cannot publish a new result. Replace old `jobs-gc` processes before detaching jobs.

The parent job row tracks ordinary waiting; there is no continuation job or cron entry. A replay-safe attempt that loses its lease can be reclaimed. After a terminal failure, the root scheduler can rebuild the branch from its current deletion mark, even for children without their own mark.

Three daily jobs remove expired rows in batches. `file-history-gc` uses the deadline on `file_change` to remove expired snapshots (`kind = 1`), with or without a label, and their payloads in one transaction. A branch or base revision reference protects the snapshot even if the row that references it is marked for deletion. Revisions and their payloads stay until file purge. `file-assets-gc` removes expired media, file thumbnails and object thumbnails. `upload-sessions-gc` reclaims expired consumed sessions. It reclaims unconsumed sessions after an hour only when no active import references them. These jobs release references; only storage GC removes bytes. The paused `file-gc` does not currently process unused assets or fragments. Existing fragments, including those already marked for deletion, remain until their future collector rechecks references.

After deleting rows and updating Storage references, each batch with a durable job checks the attempt and locks the job row in the same transaction before commit. If the attempt has expired or a revocation won the lock first, the batch rolls back and the sweep stops. Batch commits made under a valid attempt stand. A heartbeat between batches signals progress to the controller; it does not itself renew the lease or protect a commit.

The backend runs five internal PostgreSQL queues: `:default` for application work such as email, `:webhooks` for deliveries, `:binfile` for package imports and exports, `:cron` for maintenance and `:restore` for `restore-deleted-team-files`. `:cron` shares [four slots per worker instance by default](/technical-guide/configuration/#maintenance-worker-parallelism); no job type has reserved slots within it. The other queues keep their own capacity. See the [backend guide](/technical-guide/developer/backend/#internal-queues) for routing and the [maintenance queue migration](/technical-guide/developer/backend/#maintenance-queue-migration) for what happens to existing jobs.

`update-file-v2` records a request in `project_modified_pending` in the same transaction as the file save. It confirms the save without waiting for `:project-modified` to update the timestamp used to order projects. The scheduler runs every minute, but `:project-modified` waits for a slot in `:cron` and its turn among eligible jobs. The schedule does not bound when the project order changes.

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
* <code class="language-text">http/websocket.clj</code> manages the websocket endpoint: clients subscribe
  to open files or teams and the server keeps the subscriptions; revoked access
  is re-checked and dropped. <code class="language-text">rpc/notifications.clj</code> publishes
  access-change events on the bus so the websocket re-checks the subscriptions
  it owns.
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

### Linked library reads

An authenticated client can pass `include-deleted-libraries: true` to `get-file-libraries` to list the source file's dependencies, including files and projects marked for deletion. The server checks read access to the live source file and follows only links within its team. Without the option, the list keeps its previous behavior.

Use `get-linked-library` with the source `file-id` and the `library-id`. If the response contains pointers, use `get-linked-library-fragment` with both IDs and the `fragment-id`. Each request checks the source permission and current links again. A fragment must belong to the library and appear in its current data. These scoped responses use `Cache-Control: no-store`. `get-file` and `get-file-fragment` do not grant this access by ID alone.

The workspace opens active libraries with `get-file` and skips thumbnail requests for marked libraries. If an active library or one of its fragments returns `not-found`, the workspace refreshes the inventory and retries the complete read once. It uses scoped reads if the entry is now marked and bypasses the browser cache if it is still active. If the refreshed inventory has no entry or the retry returns `not-found`, the workspace drops only that dependency locally; it does not write an unlink. A failed inventory request does not establish that the dependency is gone. A concurrent restore can still require a later read to obtain the restored version.

If linking another library starts a new load for a shared dependency, the workspace cancels the earlier link-triggered load for that dependency. A superseded load cannot remove the copy that the new load installed. This does not change the dependency's link or cancel a restore.

After removing a direct link, the workspace refreshes the inventory so dependencies with another path stay loaded. An explicit unlink cleans the selected library's color and typography references only after the inventory confirms it has no remaining path. It does not copy pending asset values. If the library was the tokens source, the file returns to its local tokens without recalculating visible values. An automatic unlink after a read failure does not edit the document.

`update-file-library-sync-status` records a date for a direct or indirect dependency. It requires edit access to both live files in the same team and checks that a path still exists under the team graph lock. A stored date does not grant read access or restore a link.

A share link uses `get-view-only-bundle` with the same opt-in. The bundle includes only the names of allowed pages and the library components those pages need. For files with `token-values/v1`, it includes only active tokens applied on the allowed pages and the active tokens they reference. Membership bundles can include all active tokens. Both use the same dependency snapshot to select the token source and load libraries. A share link never exposes library pages or authorizes separate reads of library fragments. The opt-in does not change what soft delete retains or when the garbage collector runs.

### PubSub

To manage subscriptions to a file, to be notified of changes, we use a redis
server as a pub/sub broker. Whenever a user visits a file and opens a
websocket, the backend creates a subscription in redis, with a topic that has
the id of the file. If the user sends any change to the file, backend sends a
notification to this topic, that is received by all subscribers. Then the
notification is retrieved and sent to the user via the websocket.

