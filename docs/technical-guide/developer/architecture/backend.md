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

<code class="language-text">app.rpc/wrap</code> wraps every method in a fixed order of controls. A request
goes through them from the outside in:

  1. Authentication: a logged-in profile, and the access token type and
     permissions some methods require.
  2. Validation of the params against the method schema.
  3. Audit.
  4. Rate limit.
  5. Metrics.
  6. Concurrency limit.
  7. Organization SSO gate (only with the <code class="language-text">admin-console</code> flag).
  8. Retry, for the methods that enable it.
  9. Conditional response (ETag).
  10. Database transaction, when the method asks for one.

The SSO gate sits inside the limits, so a refused request never calls the
admin console (Nitrate) and the concurrency permit covers its calls. It runs
before the conditional response, so a cached response never skips it, and
outside the transaction, so no transaction waits on Nitrate. Management
methods have no rate limit or conditional response, and check the shared key
before anything else.

The SSO gate checks the organization that owns each team, project and file
the request reaches, and any organization it names. It takes them only from
params the method schema declares and from the references the method
metadata lists, and checks that the profile may reach each one before it asks
Nitrate. When the profile cannot reach a resource, the gate skips it and the
method answers with its own error, so the answer says nothing about the
organization. Right before the method runs, the gate checks again whether the
profile can reach the resources it skipped, and checks the organization of
any it now reaches. A method that acts on several resources at once, such as an
export or a move of files, runs its own checks in the gate before it asks
Nitrate: when one resource is out of reach, the gate refuses the request with
the method's own error, and otherwise it checks the organization of every
resource. A method that chooses a resource the request leaves out, such as
the team of a font family, makes that choice in the gate, and then acts on the
resource the gate checked. The gate does not replace the method's own
permission checks.

#### SSO policy and session

The gate keeps two things apart:

* **Policy.** Whether the organization has SSO active, and whether the profile
  is on its SSO exceptions list. The backend reads it from Nitrate and keeps it
  in memory for 15 minutes, per profile and team or organization. It holds no
  provider credentials.
* **Session.** Whether the session that authenticated this request holds an
  unexpired SSO grant for the organization. The gate decides this on every
  request and never caches it, so a grant never passes to another session or
  to an access token.

A cached policy can only let a request through: when it refuses one, the gate
reads it again before it refuses. A team that joins or leaves an organization,
a change of the organization's SSO, and a profile that leaves the exceptions
list or the organization drop the cached policies on the instance that gets
the notice. A change of an organization's SSO also drops the teams that
Nitrate reported in no organization with SSO, since its first SSO
configuration can make them teams of that organization. A read that overlaps
one of those changes, and whose policy the change affects, is read again
before it is cached or used, and the request fails when changes affect three
reads of it in a row; a change that affects other policies leaves it alone.
The read of a team in no organization with SSO that only the change of
another organization overlaps is served once, uncached, because it was
correct when the request began; the next request reads it again. Other
instances keep their entries until they expire.

#### When the policy lookup fails

The policy counts only when Nitrate answers with a valid policy, or confirms
that there is none with the 404 error the endpoint documents. Any other answer
(a timeout, another error status, an invalid body) fails the request with
<code class="language-text">:nitrate-unavailable</code> as a temporary error, and nothing is cached. All the
Nitrate calls of one request share one time budget, the default timeout of
the HTTP client, retries included; when it runs out, the request fails the same
way, as it does when the policy keeps changing while the gate reads it, or
when a resource the request reaches moves to another team while the gate
checks it. The method never runs after a failed lookup.

### PubSub

To manage subscriptions to a file, to be notified of changes, we use a redis
server as a pub/sub broker. Whenever a user visits a file and opens a
websocket, the backend creates a subscription in redis, with a topic that has
the id of the file. If the user sends any change to the file, backend sends a
notification to this topic, that is received by all subscribers. Then the
notification is retrieved and sent to the user via the websocket.

