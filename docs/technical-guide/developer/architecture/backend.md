---
title: Backend app
desc: Dive into self-hosting, configuration, developer insights (architecture, data model), integration, and troubleshooting. See Penpot's Technical Guide.
---

# Backend app

This app is in charge of CRUD of data, integrity validation and persistence
into a database and also into a file system for media attachments.

When a user deletes a file, the backend first marks it with `deleted_at`. Ordinary file reads exclude marked files. `file-purge-scheduler` periodically submits `purge-file` jobs for eligible files. Some reads, such as restore and [linked library reads](#linked-library-reads), can still use marked rows under their own access rules.

The trash hides a file as soon as its own or its project's deletion deadline arrives. A restore checks the deadlines of objects it will restore after locking the affected rows. If one has expired, the whole request fails, even if the garbage collector has not run. When restoring a root-only project, an independently marked file remains deleted even if selected, so its deadline does not block the project restore and it is not reported as restored. Administrative restores also check the affected team or account. The collector cannot bypass these deadlines; an immediate deletion moves the deadline forward to now.

Legacy purge defers a marked personal default while an account still references it. Before removing a legacy account, `purge-profile` verifies the default and ownership, and records which teams it hands off for purge in the same transaction. Root-only profile purge instead keeps the profile and its relationships while its authorized teams are removed. An organization Personal Projects team that has no personal default reference follows the organization deletion rules instead.

`preview-file-purge` checks a file's deadline and deletion order under lock without deleting anything. The `purge` runner uses one slot by default; `PENPOT_WORKER_PURGE_PARALLELISM` sets the number of slots per worker.

New deletions mark only the requested profile, team, project or file and record a root-only marker in the same transaction. Descendants retain their own marks. Restoring a root-only project restores the project as a whole but leaves independently marked files deleted. Unregistered marks keep their legacy cascade and restore paths.

The four purge schedulers enqueue jobs without an activation flag. They discover due root-only roots, eligible legacy orders and due legacy marks not reserved by either. A job for a legacy mark rechecks the deadline and locks the affected rows. It does not create a root-only marker or use the parent mark to authorize deletion of its children. `purge-file` deletes an eligible library and its owned rows in one transaction without waiting for linked consumers or copying assets into them. The delete removes its links; designs that depend on them can be affected. Preview and purge jobs share the tenant's `purge` queue capacity.

New workers handle pending legacy `delete-object` jobs, so self-hosted operators do not need to drain the queue before upgrading. The SaaS blue/green rollout still needs a compatibility review: old workers cannot interpret root-only markers and older runners cannot read new job payloads. A traffic switch alone does not stop those workers. Check actual deployed versions and queued jobs rather than assuming an earlier version of this branch was deployed. The separate `deletion-generations` flag selects durable product restore and affects legacy deletion admission, permanent-delete locking and SREPL paths; it does not activate root-only deletion or purge. Earlier durable restore jobs created by this branch used a different payload; inspect for them only when upgrading from a version that could have queued them. Deploying a new frontend does not update open tabs: older tabs can omit marked libraries or show the previous unpublish warning until they reload.

Soft delete keeps a published library's links until physical deletion, so authorized consumers can still read it through a valid path. Unpublishing removes incoming links and their sync rows immediately without copying assets or changing consumer files. Republishing does not restore removed links. A new link requires a published destination with a live path.

The [historical private library links rollout](../private-library-links-rollout.md) describes the offline cleanup for self-hosted upgrades and records the separate SaaS requirement. Old clients may remain open after the backend switch. Neither upgrade restores links already removed or files already physically deleted.

`project-purge-scheduler` discovers due root-only projects and eligible legacy orders, and `purge-project` enqueues a bounded number of `purge-file` jobs. Each child rechecks the current root, deadline and hierarchy under locks; a legacy job also checks the generation. The project's deadline can authorize deletion even if the file has no mark or a later one. `purge-project` deletes the project and logs the deletion in a separate transaction only after all its files are gone.

`team-purge-scheduler` finds due root-only teams and eligible independent legacy orders. `purge-team` enqueues individual `purge-project` and `purge-team-font-variant` jobs. The root can authorize children within its current scope, even if they have no deletion mark. `purge-team` retains the photo until the last project and font variant are gone, then touches it and deletes the team in one transaction. Storage GC still decides when to remove shared blobs.

`font-variant-purge-scheduler` discovers font variants with an expired individual deadline. It scans at most 128 candidates per daily run and shares the bounded purge queue. Only `purge-team-font-variant` rechecks and deletes an eligible variant. A project or team with only a legacy mark waits for its remaining files, projects or fonts to expire through their own paths; it does not enqueue children under the authority of that mark.

Deleting a profile detaches its jobs rather than waiting for them to expire; detached user jobs retain their user-job retention policy and cannot publish a new result. `app.jobs/submit` rejects new jobs that would attach to a due root-only profile or verified profile deletion order. Replace old `jobs-gc` processes before detaching jobs. Legacy account deletion checks owned teams for participants, stores a verified ownership handoff and reclaims upload sessions and chunk mappings in the same transaction. Independently ordered or root-only teams retain their own deletion paths.

Four daily jobs remove expired rows in batches. `file-history-gc` removes expired history and the matching snapshot payload in one transaction, using the deadline on `file_change`. Only unlabeled revisions can expire without the hierarchy checks. `file-data-gc` removes other expired payloads, including marked fragments and marked snapshot payloads whose history is already gone. `file-assets-gc` removes expired media, file thumbnails and object thumbnails. `upload-sessions-gc` reclaims expired consumed sessions and unconsumed sessions abandoned for an hour. These jobs release references; only storage GC removes bytes. `file-gc` still decides what unused file assets and fragments to mark.

The hierarchy checks for legacy file purge and batch expiry do not lock the owner profile. An already expired file selected before a profile marker commits can still be deleted afterward. A legacy cascade can also leave expired revision marks whose origin is unknown. Measure backlog, throughput, migration locks and transaction cost on representative data before deployment; bounded child admission does not bound every final database cascade.

For this, and other possibly slow tasks, there is an internal async tasks
worker, that may be used to queue tasks to be scheduled and executed when the
backend is idle. Other tasks are email sending, collecting data for telemetry
and detecting unused media attachment, for removing them from the file storage.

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

The workspace uses the scoped reads only for marked entries. It still opens active libraries with `get-file` and skips thumbnail requests for marked libraries. After removing a direct link, it refreshes the inventory so dependencies with another path stay loaded.

A share link uses `get-view-only-bundle` with the same opt-in. The bundle includes only library components needed by the allowed pages. It never exposes library pages or authorizes separate reads of library fragments. The opt-in does not change what soft delete retains or when the garbage collector runs.

### PubSub

To manage subscriptions to a file, to be notified of changes, we use a redis
server as a pub/sub broker. Whenever a user visits a file and opens a
websocket, the backend creates a subscription in redis, with a topic that has
the id of the file. If the user sends any change to the file, backend sends a
notification to this topic, that is received by all subscribers. Then the
notification is retrieved and sent to the user via the websocket.

