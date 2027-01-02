# Clojure Core

How to shape a function in this codebase. Each rule came from a review round; do not re-derive from taste.

- **HARD RULE: no new `!` names.** Do not introduce a function or macro ending in `!`; side effects alone do not justify the suffix. Allowed exceptions, and only these: mutating public fns in `app.db` (`insert!`, `update!`, `delete!`, `run!`, `tx-run!`, ...) and fns whose contract is to work over transients (stdlib `conj!`/`assoc!`/`dissoc!`/`persistent!` and custom helpers over them). Add a new exception to `mem:clojure/idioms` with its justification **before** using it. Existing `!` elsewhere (e.g. `emit!`, `send!`, `submit!`, `validate-file!`) stays until its refactor, so a family stays consistent meanwhile; that is a reason to keep an old name, never to add a new one. Reporting helpers (log, sample-and-publish) never take `!`: the mutation happens in the `!` API they call.
- **Preconditions belong to the boundary, not to the core.** A function documents what it needs (hints, docstring) and assumes it. Absence checks live where the value enters the system: the caller that resolves optional objects, `ig/init-key`, the request handler — including `nil` that is optional-by-design (`when-let [cs (some-> server ...)]` at the entry point, as with `ConnectorStatistics` when the server option is off). A `(when (and (some? a) (some? b)) ...)` inside a leaf function means the guard is in the wrong place — if you cannot get `a` or `b`, you should not be calling it.
- **Validate internal options once, before the first side effect.** If the function that starts the work already has the option, normalize it in a local binding before writing state or starting a thread; do not rebuild the options map or add a parameter to carry the same value back to that function. Let checked conversions fail there unless the contract calls for a different error or recovery.
- **A static set of operations is written statically.** With a fixed, small set (four metrics) write the four calls. Do not build a collection and iterate it (`doseq` over a literal vector): it allocates, adds indirection and hides each operation. Use a collection when the set is dynamic (config, registry, input).
- **Functions that obtain data start with `get-` or `fetch-`.** A reader must see at a glance that the function reads (`get-file`, `get-snapshot`, `get-file-json`); a bare noun hides it (`file-json` says nothing about reading). New helpers that fetch by id follow this, never a `current-` prefix: the id parameter already says which one it is.
- **`?` marks a predicate, not a data prop.** A var or function that answers a question takes `?` (`export-error?`, `(defn editable? …)`); a map key that names a property does not (`:export-error`, never `:export-error?`), even when its value is a boolean. Existing `?` keys are legacy to remove gradually; do not add a new one.
- **Do not shape production code for tests.** No return values added just to assert them; assert on the observable effect. When preconditions move, move the tests with them.
- **Update a value where it lives.** Prefer `update` or `update-in` when the new value depends on the current one. Use `assoc` or `assoc-in` when inserting or storing an already computed value. If an absent key must stay absent, use `app.common.data/update-when` or `update-in-when`; see `mem:clojure/idioms`.
- **All code-facing text MUST be in English** — identifiers, comments, docstrings, test descriptions. No exceptions; see the hard rule in `AGENTS.md`.

## Choose the traversal by its contract

Ask what the caller needs after the last item: nothing, an aggregate, a stable collection, or a stream? Then ask when the work must happen. Shorter syntax is not a reason to hide a write.

- Use `doseq` when only the effects matter. Use `reduce` when each effect contributes to a result, such as a count or the IDs of released objects. Keep the write and the decision about its result adjacent. Do not rely on the truthiness of a database result to mean that a row changed.
- Keep `filter` and `filterv` predicates free of writes. The eager version is not lazy, but it still presents an operation as a question. Moving that predicate into a lazy pipeline later can change when, or whether, writes run. `logical-deletion/lock-files-for-cleanup` shows the useful split: issue the locking query, then use `filterv` for a pure membership test against the returned IDs.
- For example, suppose `delete-row` returns an affected-row count. A caller that must release references only for successful deletions cannot simply replace the filter with `doseq`. A zero count is truthy in Clojure. Preserve the positive-count test, the original rows and their order:

```clojure
;; Avoid: selecting records appears to be the only operation.
(filterv #(pos? (delete-row %)) candidates)

;; The write determines which rows contribute to the result.
(reduce (fn [deleted row]
          (let [n (delete-row row)]
            (if (pos? n)
              (conj deleted row)
              deleted)))
        []
        candidates)
```

If all the caller needs is a count, accumulate that count instead. If both a count and references are needed, check whether holding the bounded rows makes the two uses clearer than maintaining a compound accumulator. Never count skipped or rolled-back work as committed.

### Decide where to materialize

1. Can the query return only the required rows and columns without changing authorization, row locks, ordering or pagination? Filtering after `LIMIT` need not select the same batch as filtering before it.
2. Is the result used once? For a pure transformation followed by collection, `(into #{} (map :file-id) rows)` avoids an intermediate vector. For an aggregate, reduce directly. Do not turn a short, readable traversal into a custom abstraction just to fuse two steps.
3. Keep `mapv` or `filterv` when a vector is the result, repeated passes need the same values or the next stage needs a bounded batch. A lazy sequence over a closed cursor is not a memory optimization. With `db/plan`, copy the needed fields while each row is current; collecting row views alone does not detach them from the cursor.

### Keep the decision at the right boundary

- Parse a timeout or validate an option before starting the transaction. Pass the normalized value to the private step instead of repeating defaults or widening every helper's signature. Recheck a mutable fact such as the file's current project after locking when authorization depends on it. The option and the relationship have different lifetimes.
- A fixed sequence of different calls belongs in the function that orders them. A batch of rows supplied at runtime is real data: iterate it. Do not replace a small `case` with a registry to accommodate an unnamed future caller.
- Extract a private function when its name explains a decision that obscures the surrounding flow. Keep it near its caller. Before exporting it, compare the preconditions and failure behavior of the second caller; matching argument lists alone do not define a shared API.

Reference implementation: the http metrics samplers in `app.http` (`sample-worker-metrics` / `sample-connector-metrics` are guard-free; `sample-http-metrics` guards at the boundary).

See also: `mem:clojure/idioms` (language behaviors and naming exceptions), `mem:clojure/logging` (structured logging), `mem:testing` (TDD and test conventions).
