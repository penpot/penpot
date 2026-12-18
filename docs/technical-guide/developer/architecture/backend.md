---
title: Backend app
desc: Dive into self-hosting, configuration, developer insights (architecture, data model), integration, and troubleshooting. See Penpot's Technical Guide.
---

# Backend app

This app is in charge of CRUD of data, integrity validation and persistence
into a database and also into a file system for media attachments.

To handle deletions it uses a garbage collector mechanism: no object in the
database is deleted instantly. Instead, a field <code class="language-bash">deleted_at</code> is set with the
date and time of the deletion, and every query ignores db rows that have this
field set. Then, an async task that runs periodically, locates rows whose
deletion date is older than a given threshold and permanently deletes them.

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

  1. Frontend calls the <code class="language-text">xxx</code> method and passes a Clojure object as
     params.
  2. Params are string-encoded using
     [transit](https://github.com/cognitect/transit-clj), a format similar to
     JSON but more powerful.
  3. The call is mapped to <code class="language-text">&lt;backend-host&gt;/api/main/methods/xxx</code>, with
     a GET request for <code class="language-text">get-</code> methods and a POST request for the others.
  4. The <code class="language-text">rpc</code> module receives the call, decodes the parameters and executes
     the corresponding method in one of the <code class="language-text">app.rpc.commands</code> namespaces
     (<code class="language-text">src/app/rpc/commands/</code>). The
     <code class="language-text">sv/defmethod</code> macro declares an RPC method, and its metadata
     declares the parameter schema and the controls that apply to it.
  5. The result value is also transit-encoded and returned to the frontend.

This way, frontend can execute backend calls like it was calling an async function,
with all the power of Clojure data structures.

#### Order of the controls

<code class="language-text">app.rpc/wrap</code> wraps every method in a fixed order of controls. A request goes through them from the outside in:

  1. Authentication: a logged-in profile, and the access token type and permissions some methods require.
  2. Validation of the params against the method schema.
  3. Audit.
  4. Rate limit.
  5. Metrics.
  6. Concurrency limit.
  7. Preparation phase.
  8. Organization SSO gate (only with the <code class="language-text">admin-console</code> flag).
  9. Retry, for the methods that enable it.
  10. Conditional response (ETag).
  11. Database transaction, when the method asks for one.

The preparation phase and the SSO gate sit inside the rate and concurrency limits, so a refused request never calls the admin console (Nitrate) and the concurrency permit covers their calls. They run before the conditional response, so a cached response never skips them, and outside the transaction, so no transaction waits on Nitrate. Preparation runs before the gate and shares its Nitrate time budget; the handler receives the original <code class="language-text">cfg</code>. Management methods have no rate limit or conditional response, keep shared-key authorization before everything else, and place preparation between the concurrency limit and the SSO gate.

#### Preparation and permissions

The preparation phase (<code class="language-text">app.rpc.prepare/wrap-prepare</code>) resolves the resources a request reaches, checks that the profile can reach them, completes parameters, and builds the SSO references. A method may declare a <code class="language-text">::rpc/prepare</code> function that receives the budgeted <code class="language-text">cfg</code> and the params and returns <code class="language-text">{:params ... :context ... :sso-refs ...}</code>; it always runs, even with <code class="language-text">:admin-console</code> off. Otherwise default preparation runs when the gate can be active and derives direct references from the resource keys the params schema declares (<code class="language-text">:organization-id</code>, <code class="language-text">:team-id</code>, <code class="language-text">:project-id</code>, <code class="language-text">:file-id</code>, and <code class="language-text">:id</code> with <code class="language-text">::rpc/id-type</code>). A schema whose keys cannot be read fails closed. Only declared keys count; an extra key an open schema lets through never does.

Prepared references are maps with <code class="language-text">:type</code> (<code class="language-text">:team</code>, <code class="language-text">:project</code>, <code class="language-text">:file</code>, or <code class="language-text">:organization</code>), <code class="language-text">:id</code>, and for resources the <code class="language-text">:team-id</code> that owns them. Organization references come first; resource references keep direct references, then custom non-file references, then custom file references, and a custom reference replaces only a matching direct reference. Resolved rows, permissions, choices, the Nitrate deadline, and the recheck of skipped access travel in server-only metadata; handlers read context through <code class="language-text">app.rpc.prepare/get-context</code>. Client body fields are never trusted as prepared data, and the context and references never leak into serialized responses, audit props, or stored jobs.

The shared authorizer (<code class="language-text">app.rpc.permissions/authorize</code>) resolves a team, project, or file to its owning team and applies read, edit, comment, or delete rules, share-link page scope, the organization-owner fallback, and optional deleted-row lookup, returning the resource, team, and permissions or raising the standard not-found error. Preparation and profile-aware internal helpers use it; low-level primitives keep a documented caller-authorized contract, and queued jobs recheck permissions where the design requires it. For a team, <code class="language-text">:delete</code> checks membership ownership only; organization-scoped deletion policy remains enforced in <code class="language-text">teams/delete-team</code>. Once a request passes its applicable permission check, a later permission change does not by itself revoke that request; specific integrity invariants can require checks inside transactions and locks. Preparation checks resource resolution and access only, not business rules such as quotas, uniqueness, state transitions, content, locks, or transaction consistency; those stay in handlers.

Access actually granted by a valid share link is exempt from SSO for that file. The server retains the accepted file, page and action scope; the presence of a share ID alone does not exempt membership access or other resources. A share link cannot authorize a file whose file, project or team is marked for deletion. Anonymous viewing remains available when the link allows it; commenting still requires a logged-in profile and a link that permits comments.

The unused <code class="language-text">clone-file-media-object</code> RPC has been removed. Old browser tabs or external clients that still call it must update before using that operation.

Access before challenge is decided during preparation. A missing or unreachable reference is skipped, so the handler answers with its own error and the answer says nothing about the organization; a batch method runs its whole-batch check in preparation and refuses with the handler's error before any SSO policy lookup. After the SSO lookups, preparation rechecks the skipped access and sends newly reachable targets through the gate before the handler; access gained between that last check and the handler is an accepted residual. An initially reachable resource uses the team of its accepted preparation check. An initially inaccessible resource accepted by the later recheck uses the team of that later check, not an earlier ownership read. A move after access is accepted does not by itself revoke the request.

The authorizer reads a resource's team and local permission facts together so the SSO gate does not combine the permissions of one team with the policy of another. For <code class="language-text">get-job</code> and <code class="language-text">cancel-job</code>, resources in stored job parameters that are initially inaccessible also participate in the recheck. A job that belongs to another profile still fails its ownership check before those resources are examined.

<code class="language-text">move-project</code> binds the source team and its team-edit permission in one database statement. <code class="language-text">move-files</code> binds the requested files, their projects and teams, and project-edit permissions in one statement. A missing file or a file or project marked for deletion rejects the whole batch with <code class="language-text">:not-found</code> before the SSO gate. After SSO, the write transaction locks the affected projects and files in separate ordered batches, then verifies that their ownership still matches the accepted set and that none is marked for deletion before moving anything. A missing or changed relationship or a resource marked for deletion rejects the batch without partial writes; this is an integrity check, not a later membership revocation check. Direct callers without prepared authorization still check permissions.

For a client-supplied organization, preparation distinguishes confirmed absence or nonmembership from an inconclusive Nitrate response. An inconclusive access check fails as <code class="language-text">:nitrate-unavailable</code> instead of skipping the organization's SSO policy. A strict policy response for an explicit organization must identify that organization; a mismatch fails as <code class="language-text">:nitrate-unavailable</code> and is not cached. <code class="language-text">all-team-members-in-organizations</code> checks access to the whole list before challenging for any of its organizations, then checks each distinct organization's policy. These calls share the existing time budget, so a large or slow list can exhaust it.

#### Organization SSO gate

The SSO gate (<code class="language-text">app.nitrate.sso/wrap-nitrate-sso</code>) consumes only the prepared references and performs no resource resolution or access check. It requires the prepared marker and fails closed with <code class="language-text">:missing-prepared-request</code> when an active request lacks it; an explicitly empty reference list runs no policy lookup. It checks organization references first, then resource references grouped by their owning team in first-seen order, each team once. An organization reference applies when the profile belongs to the organization or owns it. Each check decides the organization SSO policy against the session that authenticated the request. The gate raises <code class="language-text">:nitrate-sso-required</code> with the failing organization and team id when a check refuses the request.

The preparation phase and the gate share one Nitrate time budget, the default request timeout of the HTTP client, retries and the wait for each response included (<code class="language-text">nitrate/with-request-budget</code>). Preparation's access checks, including the organization-owner fallback, use that budget too. A policy read fails as <code class="language-text">:nitrate-unavailable</code> when the budget runs out or Nitrate gives no conclusive answer: only a valid policy or the absence that the endpoint confirms is cached and decided. The handler never runs after failed preparation or a failed policy lookup.

#### SSO policy and session

The gate keeps two things apart:

* **Policy.** Whether the organization has SSO active, and whether the profile is on its SSO exceptions list. The backend reads it from Nitrate and keeps it in memory for 15 minutes, per profile and team or organization. It holds no provider credentials.
* **Session.** Whether the session that authenticated this request holds an unexpired SSO grant for the organization. The gate decides this on every request and never caches it, so a grant never passes to another session or to an access token.

A cached policy can only let a request through: when it refuses one, the gate reads it again before it refuses. A team that joins or leaves an organization, a change of the organization's SSO, and a profile that leaves the exceptions list or the organization drop the cached policies on the instance that gets the notice. A change of an organization's SSO also drops the teams that Nitrate reported in no organization with SSO, since its first SSO configuration can make them teams of that organization. A read that overlaps one of those changes, and whose policy the change affects, is read again before it is cached or used, and the request fails when changes affect three reads of it in a row; a change that affects other policies leaves it alone. The read of a team in no organization with SSO that only the change of another organization overlaps is served once, uncached, because it was correct when the request began; the next request reads it again. Other instances keep their entries until they expire.

When the organization's SSO exceptions list lets a profile through, the successful RPC operation's audit event includes <code class="language-text">:sso-exemptions</code> with the affected organizations and references, including references accepted by the later access recheck for an already checked team. The gate reuses the team's decision without repeating the policy lookup just to record those references. An exemption is not an application error. Failed or audit-skipped RPCs do not emit this operation event, so it is not a complete access trail. Webhooks and telemetry do not receive the exemption data. The historical <code class="language-text">organization-sso-exception-access</code> event remains eligible for Admin Console replay but is no longer produced.

For <code class="language-text">move-files</code>, the single Penpot audit event carries source and destination team scope and the organization identities available from the SSO policies used by the gate, including cached policies. An unknown identity is not guessed from a later team membership. Admin Console projects one entry per known organization, or one entry when both sides share an organization; each entry receives only its own permitted data. This is the access-check snapshot, not an atomic record of organization ownership at mutation time: cached policies can retain an earlier organization on another instance until expiry.

The Admin Console consumer forwards <code class="language-text">move-files</code> and trusted RPC events with SSO exemptions only when <code class="language-text">PENPOT_ADMIN_CONSOLE_MOVE_AUDIT_ENABLED</code> is true. It defaults to off: either kind of pending event holds the consumer cursor before its chunk and delays later events until delivery is enabled. Admin Console omits ordinary events carrying trusted SSO exemptions when their recipient scope cannot be established; the full Penpot audit row still contains the event. Before enabling producers, stop or upgrade every old consumer that shares the cursor; old consumers can skip move events or forward unfiltered exemptions. Deploy the compatible Nitrate receiver to every receiving instance before enabling delivery.

Before rolling back any compatible consumer or receiver, stop all producers that can emit backend audit events, including every RPC entry point, and wait for in-flight operations and their audit submissions to finish. Keep all compatible Admin Console receivers and consumers running with delivery enabled until consumer 2 has advanced past every remaining backend row. Check <code class="language-text">audit_log_consumer_cursor</code> and <code class="language-text">audit_log</code> using their <code class="language-text">(xid, seq)</code> ordering, and confirm there are no failed or in-flight deliveries. Disabling delivery before draining holds the cursor instead. If the deployment cannot establish quiescence and drain, do not roll back. The query must target the correct instance and must not alter the cursor:

```sql
SELECT count(*)
  FROM audit_log AS a
  JOIN audit_log_consumer_cursor AS c ON c.consumer = 2
 WHERE a.source = 'backend'
   AND (a.xid, a.seq) > (c.xid, c.seq);
```

A zero count is meaningful only after producers and in-flight requests are quiescent, the cursor exists, and successful delivery has been confirmed. An absent cursor must not be interpreted as a drained queue.

#### When the policy lookup fails

The policy counts only when Nitrate answers with a valid policy, or confirms that there is none with the 404 error the endpoint documents. Any other answer (a timeout, another error status, an invalid body) fails the request with <code class="language-text">:nitrate-unavailable</code> as a temporary error, and nothing is cached. All the Nitrate calls of one request, preparation's access checks included, share one time budget, the default timeout of the HTTP client, retries included; when it runs out, the request fails the same way, as it does when the policy keeps changing while the gate reads it. The method never runs after a failed lookup or preparation.

### PubSub

To manage subscriptions to a file, to be notified of changes, we use a redis
server as a pub/sub broker. Whenever a user visits a file and opens a
websocket, the backend creates a subscription in redis, with a topic that has
the id of the file. If the user sends any change to the file, backend sends a
notification to this topic, that is received by all subscribers. Then the
notification is retrieved and sent to the user via the websocket.

