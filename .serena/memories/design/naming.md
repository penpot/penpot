# Name the observable result

Ask what remains after success. Name the operation for that outcome, not the algorithm, historical trigger or worker that runs it. If the reader needs an explanation of the algorithm before the name makes sense, the API likely exposes an implementation detail.

| Verb | What the reader should expect |
| --- | --- |
| `expire` | Determine expiry or mark the entity for deletion because it expired. The row can still exist. |
| `purge` | Physically remove data eligible under a deletion mark. This need not delete shared Storage bytes. |
| `gc` | Discover unused resources or determine what can be discarded. Check the particular collector's contract before inferring its writes. |
| `restore` | Recover an entity marked for deletion, not reconstruct data already physically removed. |

`app.tasks.expire-demo-profile/execute` leaves a deletion mark, not a missing account. Calling the job `:purge-demo-profile` would promise a different result. For actual eligibility and cascade rules see `mem:backend/deletion-lifecycle`.

## Carry one concept across layers

- Compare these naming choices, not a list of supported aliases: `:file-assets-gc` → `:purge-file-assets`, `:file-history-gc` → `:purge-file-snapshots`, `:purge-team-font-variant` → `:purge-team-font`. The snapshot task removes eligible snapshots, not the whole history. The team font job targets one variant, not every font in the team.
- Trace the name from `app.main` registration through namespace, functions, keywords, job payloads, queries, logs, tests and docs. Use the same noun at each point where it denotes the same thing. For example, keep `restore-deleted-team-files` recognizable from dashboard to RPC rather than inventing a second name for the same restore. This saves the reader from having to remember a translation at each call.
- Distinguish real contracts rather than mechanically replacing strings. `app.tasks.purge-team-font` registers `:purge-team-font` but takes `:font-variant-id`, deletes a `team_font_variant` row and reports `purge-team-font-variant` to audit. Check queued jobs, serialized files, event readers and external consumers before changing a persisted name; see `mem:design/compatibility`.

## Let the caller and namespace supply context

A traversal may start at a root. A purge caller needs to know which deletion triggered the work, not how the traversal represents its tree. Prefer this field to `{:root ...}` or an ambiguous `:source`:

```clojure
{:deletion-source {:type :team :id team-id}}
```

This is the source portion of a payload, not the whole job. The target can be a file. The source identifies the team whose deadline must justify the work; it does not grant permanent authorization. See `app.features.purge/schema:deletion-source` and `get-locked-authorization`.

`app.tasks.purge-file/execute`, `app.tasks.purge-team/execute` and `app.tasks.purge-project/execute` each describe one task when read with the namespace. These are private steps behind handlers, not public APIs to call from other tasks. A uniform entry name avoids learning a different verb for each task. In a namespace with several operations, `execute` alone loses that context; keep distinct names at the public boundary. For task wiring see `mem:backend/jobs`.
