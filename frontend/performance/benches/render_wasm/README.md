# WASM renderer benchmarks

The renderer benchmark suite measures the Penpot WASM renderer in Chromium and
Firefox.

It uses synthetic **scenes** describing Penpot shapes of all kinds. A series
of **cases** for each scene describe work (camera movements, dragging, resizing,
...) to perform on them.

The suite records a number of metrics and can compare runs with different
renderer builds. [How to run](#how-to-run) gives the commands.

**See the [Case construction tutorial](CASE_AUTHORING.md) for a step-by-step
guide to authoring a scene and its cases.**

See below for more exhaustive documentation pertaining to the design and
implementation of the whole suite.


## Contents

- [Main concepts](#main-concepts)
- [Architecture](#architecture)
- [Workloads](#workloads)
- [Renderer commands](#renderer-commands)
- [Measurement](#measurement)
- [Results and reports](#results-and-reports)
- [A/B feature experiments](#ab-feature-experiments)
- [How to run](#how-to-run)
- [Unit tests](#unit-tests)
- [Scope and limitations](#scope-and-limitations)
- [Repository map](#repository-map)
- [Further reading](#further-reading)

## Main concepts

### Workload

- **Renderer**: the Rust Skia renderer compiled to WebAssembly. It owns shape
  storage, tiles, caches, and the WebGL2 graphics state for one canvas.
- **Module**: one instantiated copy of the renderer. The browser creates a
  module per prepared page and releases it with the page.
- **Graphics context**: the WebGL2 context and renderer state bound to one
  canvas. A benchmark _case_ can use either a fresh or a reused context.
- **Scene**: a recipe that produces a starting set of shapes. A scene has an
  id, a closed parameter schema, and a builder function. This function is given
  a random seed and returns a _snapshot_. Scenes can be **procedural**, or
  **captured**. The former build shapes from code, parameters, and a random
  seed, whereas the latter render a page exported from Penpot.
- **Scene snapshot**: the concrete shapes a run renders. This is only static
  data, camera movement and other interactions belong to a **case**.
- **Master seed**: the initial seed for the run, supplied on the command line.
  It defaults to 42 and accepts a 32-bit unsigned integer.
- **Seed**: a 32-bit integer derived from the master seed, scene id, and
  canonical parameters. The seed makes a scene reproducible. Load, pan, and
  zoom cases for the same scene and parameters share one seed.
- **Scene builder**: the construction API used inside a scene. It provides basic
  shapes (`rect`, `path`, `circle`, `frame`, `group`, and `bool`) constructors,
  and a (hopefully) self-explanatory API.
- **Shape reference**: a label that a scene attaches to a shape during
  construction. A _case_ body uses references to find shapes it needs.
- **Case**: a scene plus its execution settings: parameters, base view, context
  policy, optional preparation callback, optional reset function, and an
  executable body. A case is the unit that is measured.
- **Case body**: the function declared by `defcase` that performs a case's work
  during one attempt. It receives a command context with the case data, scene
  snapshot, current view, and hooks. It can call `render/to-full`,
  `camera/render-sync`, `camera/pan`, `camera/zoom`, `camera/restore`, or
  `text/layout` and their measured variants.
- **View**: the camera's zoom `:scale` and offsets `:x` and `:y`.
  Optional `:viewport` settings give the canvas width, height, and device pixel
  ratio, the number of drawing-buffer pixels per CSS pixel along each dimension.
- **Hook**: a function supplied through `:hooks` for clock readings,
  scheduling, view updates, rendering, or checking whether work may continue.
- **Case descriptor**: What gets sent to the browser. It contains the case id,
  scene, scene description, derived seed, parameters, view, context policy, and
  preparation settings. Functions stay in the local registry and are removed
  from the descriptor; the browser resolves them by case id.
- **Catalogue**: the compiled list of case descriptors and scene declarations
  for one build. Node reads the catalogue to select cases. The browser executor
  contains the same declarations and looks up the case body by case id.
  `render-bench list` shows the registered scenes and cases.
- **Fingerprint**: SHA-256 digest of the validated starting snapshot. A
  comparison checks it to establish equal starting scene content.

### Execution

- **Build**: one compiled renderer plus the matching catalogue and browser
  executor. A build id ties the three outputs together, and the runner rejects
  a mismatch.
- **Retained build**: a ready build that the suite stores under the managed
  build directory for reuse in later runs.
- **Fresh case**: a case with `:context :fresh`. Each attempt gets a new page,
  module, graphics context, and upload.
- **Warm case**: a case with `:context :reuse`. One page, module, graphics
  context, snapshot, and upload serve all attempts of the case.
- **Preparation**: setup for one graphics context. It covers module
  instantiation, WebGL2 context creation, scene build, snapshot validation,
  fingerprinting, upload-order derivation, and upload. For text scenes, it
  registers declared fonts and lays out saved text. It finalizes the view,
  runs the optional preparation callback, and drains to `Full` unless the case
  declares `:preparation {:render :none}`. One page owns one preparation.
- **Attempt**: one execution of a case against a preparation. It records an
  `:attempt-id`, one outcome, main and optional reset phase blocks, and failure
  or partial evidence. A failed attempt still consumes its allocated slot.
- **Warmup**: an attempt that runs the case before measured attempts to warm
  caches and stabilize the page. The run records warmups but excludes them from
  statistics.
- **Repetition**: a measured attempt. A case has a fixed number of repetitions
  chosen before the run.
- **Run**: a set of attempts over selected cases. A run owns the browser
  processes it starts, fixes warmup and repetition counts, records failures in
  chronological order, and performs no hidden retries.
- **Run record**: the saved evidence for one run: plan, build and environment
  provenance, quantity descriptions, preparations, attempts with their phase
  histories, failures, terminal case outcomes, remaining slots, and termination.
  The runner stores it as a data file validated by a schema.
- **Bridge**: the object that runs in the browser, receives plain requests from
  Node, owns the page's renderer context, runs preparations and attempts, and
  returns plain results.
- **Runner**: the Node command line interface that builds or reuses a build,
  selects cases, serves the build, launches the browser, runs attempts, saves
  records, and prints reports.
- **Browser executor**: the compiled page and JavaScript that execute
  preparations and case bodies. Its bridge exposes the requests that Node can
  send.
- **Measurement**: a numeric result for a quantity such as elapsed duration.
  The suite measures module start, graphics start, upload, first render, and
  camera movement separately.
- **Metric**: the name of a measured quantity. A command event records its raw
  numeric values in a vector. A saved run supplies a `:unit` and an optional
  `:description` for each metric type. It stores no statistic or reduction.
- **Metric key**: `[phase scope metric-type]`. Scope is the command that recorded
  the metric or `:global` for every command with that type in the phase.
- **Observation**: one eligible phase execution's sum for one metric key. Inner
  calls, slices, and loop repetitions stay within that execution and do not add
  observations. Warmups and failed attempts supply none.
- **Slice**: a trace entry for one renderer call: timestamp, flags, frame type,
  and duration. Slices describe the work within an attempt.
- **Trace**: details of the work, including individual renderer calls,
  cached previews, requested waits, and observed durations.
- **Clock reading**: a time in milliseconds from the clock's origin. Subtracting
  two readings from that clock gives an elapsed duration.
- **Endpoint**: the clock reading at the end of the measured work. The renderer
  endpoint is the reading immediately after a renderer call returns.
- **Render drain**: repeated renderer calls until one returns `Full`. Partial
  completion schedules another call on the next animation frame.
- **Cached preview**: one render from cached tiles after a view update.
- **Camera session**: camera start, view updates with cached previews, a settling
  wait, camera end, and the final render drain.
- **Active interval**: the part of a camera session from camera start through
  the last cached preview and its guard check, or an explicit pause that follows
  the preview.
- **Settling wait**: the requested pause after the active interval and before
  ending the interaction. The observed wait includes scheduling delays.
- **Camera finalization**: the interval from immediately before ending the
  interaction through the renderer call that returns `Full`.
- **Frame type**: the completion signal from one renderer call. See
  [Renderer completion](#renderer-completion) for what each signal means.
- **Tile**: a unit of renderer work with a fixed size. A logical tile covers
  512 document units. The renderer caches rendered tiles in a texture atlas.
- **Atlas**: a GPU texture that stores many tiles or a document-space preview.
  Atlases let warm pan and zoom present cached pixels before new tiles finish.

### Command execution

- **Renderer command**: a function that accepts a command context or its Promise
  and returns a Promise of the next context. The base function uses the declared
  name, such as `pan`. The measured function adds `*`, such as `pan*`, and records
  an event for its work.
- **Command context**: the map with keys `:case`, `:scene`, `:view`, and `:hooks`.
  It carries the case descriptor, prepared scene snapshot, current view, and
  hooks.
- **Command body**: the work declared by `defcommand`. A synchronous body
  returns the next context. An asynchronous body completes through callbacks
  named by its declaration.
- **Composite command**: a command that combines calls to other commands.
  A declaration with `:measured-variant false` defines its base function and
  collects events from the measured commands it calls.
- **Command execution**: one call to `commands/execute`, which runs a function
  from one command context to the next and records measured calls in completion
  order.
- **Event**: the record for one measured command call. It contains the command
  name, vectors of raw metric values, and an optional trace.
- **Guard**: the `:check` hook. A return authorizes work; an error rejects it.
  The renderer owner is the execution authorized to use the renderer. The guard
  can report cancellation, deadline expiry, context loss, or replacement of
  that owner.
- **Completion callback**: `complete` or `fail` in an asynchronous command body.
  The first call determines the outcome: `complete` supplies the next context
  and optional measurements; `fail` supplies a cause.

### Results

- **Report**: the statistics and tables computed from one or more run records.
  Reports run in Node or the browser and do not load the renderer.
- **Comparison**: an offline analysis of two saved run records. It pairs cases,
  checks which settings match, and reports changes for each metric key with
  intervals.
- **A/B comparison**: a comparison of two runs that differ by one renderer
  feature. The feature is off in one run and on in the other.
- **Permission**: In principle, only run records with equal builds and equal
  scenes are comparable. Because one sometimes needs to override this strict
  requirement, permissions allow build environment or scene differences in a
  comparison.
- **Termination**: the final state of a run: completed, failed, incomplete, or
  interrupted.

### Feature experiments

- **Feature**: a switch at compile time in the renderer's Cargo manifest.
- **Feature configuration**: the set of Cargo features enabled for one renderer
  build.
- **Feature comparison**: all on and off combinations of the requested features.
  $N$ requested features produce $2^N$ configurations.
- **Edge**: two configurations that differ in exactly one feature, compared from
  the configuration with the feature off to the configuration with the feature
  on. A comparison with $N$ features has $N 2^{N-1}$ edges.
- **Edge comparison**: the comparison record for one edge, stored with the
  feature comparison.
- **Feature-comparison record**: the saved plan, configurations, runs, edges,
  failures, and termination for one A/B experiment.

## Architecture

The suite has three components: **runner**, **browser**, and **reports**.
They are all driven via the same CLI.

### Node runner

The runner owns everything outside the page and controls the experiment.

- it prepares or loads a build;
- it reads the compiled catalogue and selects cases;
- it serves the selected build from a server on `127.0.0.1`;
- it launches the selected browser and creates pages;
- it schedules warmups and measured attempts;
- it records preparations, attempts, failures, and termination;
- it writes the run record as work progresses;
- it prints a final report.

### Browser bridge

The bridge owns everything inside the page that runs the benchmark:

- it validates a request before assigning the page to that work;
- it imports the renderer module and creates the canvas and WebGL2 context;
- it builds, validates, fingerprints, orders, and uploads the scene;
- it carries each phase's returned context into the next phase or attempt;
- it runs the case body and records the measurements its commands select;
- it returns plain data and disposes the context when asked.

### Reporting

This code performs the analysis offline:

- it normalizes run records into summaries;
- it computes statistics and intervals for each metric;
- it pairs saved cases and checks their recorded settings;
- it formats run summaries, comparisons, and feature-comparison edge reports;
- it imports no browser, server, or renderer code.

### End-to-end path

```mermaid
sequenceDiagram
    participant N as Node runner
    participant S as Owned server
    participant B as Browser bridge
    participant W as WASM renderer

    N->>N: select cases from the catalogue
    N->>S: serve the selected build
    N->>N: launch browser
    N->>B: open a page
    B->>W: instantiate the module
    B->>W: create the WebGL2 context
    B->>B: build, validate, fingerprint the snapshot
    B->>W: upload shapes in tree order
    B->>B: run preparation callback
    B->>W: render Full unless disabled
    B-->>N: preparation evidence and raw phase block
    N->>N: persist the run record
    N->>B: run main and reset
    B-->>N: raw main and reset phase blocks
    N->>N: persist the run record
```

The runner saves the initial plan before it starts a browser, and updates
the run record after each preparation and attempt, and at termination. Reports
use these saved records.

### Builds and catalogues

A build has three matching outputs:

- the renderer module;
- the case catalogue compiled for Node;
- the browser executor and its page.

Build preparation compiles the renderer in release mode with Cargo, then compiles
the catalogue and browser executor with the same build id. The runner then checks
the id before case collection and when a page starts, rejecting mismatches

An ordinary measurement build uses the renderer's default Cargo feature set, but
a feature experiment may enable selected functional features. Note that one
should always exclude diagnostic features such as `stats`, `profile`,
`profile-macros`, and `profile-raf` from benchmarking builds. By default, we
check that we are in release mode, the optimization level, and disabled
profiling marks.

The build record captures a fixed list of environment values supplied to Cargo,
including compiler, target, and Emscripten settings. These values provide
provenance for interpreting a run. Reproducing a build also requires its other
environment settings and dependencies.

Builds are saved under `target/performance/render-wasm/builds/<id>/`. The
manifest records the build id, status, functional settings, Git provenance, and
build facts. An experiment run can select a retained build with `--build <id>`,
and `run` prepares a new build when it omits `--build`.

`build` and a run that prepares its build accept `--features`,
`--[no-]default-features`, and `--build-timeout-ms`. A run with `--build` reuses
the retained build and rejects those preparation options.

Run one build preparation at a time in a checkout and keep renderer watchers
stopped until it finishes. The renderer build lock covers Cargo compilation
and copying the renderer files. The build script releases that lock before
ClojureScript compilation.

### Browser host

The runner serves the selected build directory from `127.0.0.1` on an allocated
port, then launches headless Chromium or Firefox with Playwright. Chromium uses
the full bundled browser and excludes Playwright's extra launch flags for
features, scheduling, and other browser defaults. Review the flag filter when
changing the Playwright version. The runner requires local headless execution,
so unset `SELENIUM_REMOTE_URL` and keep `PWDEBUG` off.

Cases run serially within this browser and can be either "fresh", each one
getting a new page and context for every preparation, or "warm", where each
keeps one page and context for all of its attempts.

Before cases run, `--startup-timeout-ms` bounds Git provenance, server startup,
and the initial browser launch. Each case then gets one absolute `--timeout-ms`
deadline. The deadline covers the case's page setup, preparation, warmups,
repetitions, reset, and screenshot diagnostics. It does not restart for a phase,
attempt, or browser replacement. Work on a reused preparation keeps its original
case deadline; a request timeout can only tighten that deadline. A browser
launched after a failed case uses the next case's remaining deadline.

When a page stalls past its deadline, Node records the failure and closes the
browser through Playwright before running another case. Playwright can take up
to 30 seconds to try a force kill during shutdown. An unexpected disconnect
can leave process exit uncertain because Playwright owns the process handle.
The runner stops if it sees a disconnect before shutdown. If an interruption
arrives during launch, the runner waits for launch to settle and closes any browser
it receives. Startup and shutdown time stay outside the measured phases. The browser bridge also checks for context loss, expired deadlines,
and work associated with a superseded renderer owner before and after
asynchronous work. A browser thread occupied by synchronous work relies on the
Node deadline to stop it. The runner persists each delivered preparation and
attempt. It does not stream browser-local records and cannot recover in-flight
data when a blocked browser cannot return; records delivered before the block
remain saved.

Clean-up closes the page, then the browser, then the server. The runner deletes
a build selected with `--remove` after its final browser shuts down and saves
its run record.

## Workloads

### Declaring a scene

A scene declaration names an id, a description, a closed parameter schema, and a
builder function. The builder runs inside a seeded scope. Random values come
from one generator owned by that scope, so the same recipe, parameters, and seed
produce the same snapshot.

```clojure
(defscene :rects
  {:description "Seeded rectangles with translucent fills and centered strokes"
   :params-schema schema:params}
  [params]
  (scene {:seed (:seed params)
          :root {:x 0 :y 0 :width (:width params) :height (:height params)}
          :defaults {:rect {:x (gen-int 0 (:width params))
                            :y (gen-int 0 (:height params))
                            :width (gen-int 20 100)
                            :height (gen-int 20 100)
                            :fills (gen-vector (gen-fill))}}}
    (doseq [_ (range (:count params))]
      (rect))))
```

Each scene has one construction scope. Starting another scene inside it raises
an error. Ordinary `let`, `doseq`, and functions defined outside the scope work
inside the body. Each shape constructor accepts an optional label
or a label plus attributes. Attributes override generated defaults by key.
Labels must be keywords or vectors and must be unique within the snapshot.

Containers follow the same pattern:

- `frame` keeps the supplied `:x`, `:y`, `:width`, and `:height`.
- `group` derives bounds from its children. A masked group uses its first child
  as the mask.
- `bool` derives content and bounds from its children with the standard path
  engine. It requires a boolean operation type. Frame children raise a
  construction error.

### Declaring a case

For a scene named `:rects`, case ids start with `:rects/`. The `defcase` form
derives the scene from that keyword namespace and attaches the case body.

```clojure
(defcase :rects/pan
  {:description "Pans horizontally across the prepared rectangles."
   :params default-params
   :view {:scale 1 :x 0 :y 0}
   :context :reuse
   :reset (fn [rtx]
            (camera/restore rtx (get-in rtx [:case :view])))}
   [rtx]
   (camera/pan* rtx {:steps 20 :dx 200 :dy 0 :settle-ms 100}))
```

The case declares:

- `:description`: a nonblank description for `render-bench list`.
- `:params`: scene parameters. Collection validates them against the scene's
  closed schema.
- `:view`: the starting camera, with an optional viewport override. The default
  viewport is 1920 by 1080 at device pixel ratio 2.
- `:context`: `:fresh` creates a page, module, and context per attempt.
  `:reuse` keeps one page, module, context, snapshot, and upload for all
  attempts of the case.
- `:preparation`: an optional `:callback` function runs after upload and returns
  the next context or its Promise. Preparation then renders Full by default.
  `:render :none` completes preparation after the callback for cold-render cases.
- `:reset`: an optional function that receives the context after successful
  main execution and returns the next context or its Promise. Reset runs after
  every successful main, including warmups and the final attempt.

A reused case that commits modifiers can declare `:reset scene/reset`.
This command rebuilds the declared scene with the case's parameters and
scene seed, restores the geometry on the same renderer, and renders the
declared view through Full. It clears the modifier preview, leaves modifier
mode, and restores the defaults for snapping. It requires the declared shape
IDs and hierarchy. A case that uses a preparation callback to customize its
starting geometry or view can supply its own reset or use a fresh context.

The case body owns the command sequence, arguments, and any deliberate
repetition. The declaration supplies the starting settings; the body and the
commands it calls own the work.

Commands receive workload arguments from the case body. The callback, main body,
and reset share the command context and can each call measured commands.

### Case collection and seeds

Node collects cases from the compiled catalogue. Collection loads every
declaration, validates every scene and case, derives the scene seed, selects
the case's data fields, and checks that the descriptor survives a serialization
round trip. Shape construction, browser startup, and renderer initialization
take place during execution.

The local registry keeps the main, reset, and preparation callback functions.
The descriptor carries the declared preparation data. The browser resolves the
functions from its registry using the case id.

The scene seed depends only on the master seed, the scene id, and the canonical
parameters. These inputs give load, pan, and zoom cases the same starting
content across case bodies, collection orders, attempt counts, and feature
configurations. They also give A/B configurations matching scene content.

`run` and `ab` accept either a substring (`--filter`) or exact IDs
(`--case`). Repeat `--case` to choose the order. The collector validates
all declarations and rejects an unknown ID or an empty result.

### Snapshots and upload order

The snapshot contract requires the canonical root frame, shape ids that match
their object keys, consistent child and parent links, a tree that reaches every
shape from the root, and references that point at present shapes. Validation
runs during preparation, before the upload timer starts.

The browser derives upload order from the snapshot. The root comes first, then
descendants in the order of each shape's
child list. The browser computes the order and the fingerprint before the upload
clock starts. The upload uses the same batch serializer as the editor, with
structure, fill, and stroke data batched and path and SVG attributes handled per
shape.

### Some example scenes

| Scene   | Content                                                                 | Cases                                  |
| ------- | ----------------------------------------------------------------------- | -------------------------------------- |
| `rects` | 1000 rectangles with random size, translucent fills, strokes, and radii | load, pan, zoom, blocking-full, mixed-pans |
| `paths` | 1000 curved paths with fills and strokes                                | load, pan, zoom                        |
| `plus`  | 1000 plus signs made from two open line subpaths                        | load, pan, zoom                        |
| `masks` | 24 masked groups, each with a circle mask and 8 striped rectangles      | load, pan, zoom                        |
| `texts` | Two saved paragraphs in a fixed box                                     | load, register-font                    |

The examples above have load, pan, and zoom cases. The rectangle scene also
defines `rects/blocking-full` and `rects/mixed-pans`. Every load case starts
from a fresh renderer, with `:context :fresh` and
`:preparation {:render :none}`, and its body calls `render/to-full*`. The pan
and zoom cases for each scene reuse one prepared context and keep their
declared offsets, steps, factor, and settling time; their reset
calls the bare `camera/restore` to return to the case view without recording an
event. `rects/blocking-full` is another fresh cold case and calls
`camera/render-sync*`. `rects/mixed-pans` runs two measured pans around one bare
pan and resets with measured `camera/restore*`.

Both `swatch-page/open-near` and `swatch-page/open-far` open the same page
in a fresh context. Each view shows 64 blue swatches. Only the near view
has a strip of 2,048 green swatches in the next tile. Compare the change
in preparation's `:view-finalization-ms` across builds for each case, then
subtract the far change from the near change. Check `:upload-ms` and the
main phase's first draw separately.

Scene recipes supply canonical geometry for rendering and camera workloads.
Camera sessions submit view updates and wait for settling before their final
render. Each case declares its sequence, arguments, and reset behavior in code.

### Saved text and font fixtures

`texts/load` uses the embedded Source Sans Pro Regular face.
`texts/register-font` declares Work Sans Regular under `[:params :font-fixtures]`.
Each declaration gives an exact `.ttf` filename, a nonzero family UUID, a
weight, and a style. The scene uses the UUID as its `custom-<uuid>` content
font ID and reads the weight and style from the same declaration.

Build preparation searches `frontend/resources/fonts` first, then each
`--font-dir DIR` in the order supplied. Use that option with `build`, a
`run` that prepares its build, or `ab`. The build copies only the declared
fonts. Retained runs use the copies under the build's `fonts/` directory.

Run both text cases once from a retained build:

```bash
pnpm run render-bench run --build <id> --filter texts/ \
  --warmups 0 --repetitions 1 --screenshots
```

For a text scene, the browser fetches the declared fonts before measuring
each registration and checks that the face registers in the fresh renderer.
Layout then runs as its own measured preparation command. A case body can
also request layout for a particular text shape:

```clojure
(text/layout* rtx [(snapshot/ref-id (:scene rtx) :sample)])
```

## Renderer commands

A renderer command accepts a command context or its Promise and returns a
Promise of the next context. The command context has these fields:

| Field | Meaning |
| --- | --- |
| `:case` | Case descriptor, including the case id. |
| `:scene` | Current committed snapshot with concrete shapes and references. |
| `:modifier-update` | Optional pending pose, managed by modifier commands. |
| `:snap-pixel` | Optional pixel snapping for modifier propagation, false by default. |
| `:snap-ignore-axis` | Optional axis (:x or :y) to leave unsnapped. |
| `:view` | Current zoom scale, camera offsets, and optional viewport settings. |
| `:hooks` | Functions for clocks, scheduling, rendering, view changes, and the execution guard. |

Commands return committed geometry through `:scene`, view changes through
`:view`, and apply renderer work through hooks. Every command context
supplies `:now`, `:check`, `:frame`, `:sleep`, `:render`, `:render-sync`,
`:render-from-cache`, `:set-view`, `:set-view-start`, and `:set-view-end` as
functions. The `:now` hook returns a clock reading in milliseconds.
The `:check` guard authorizes work by returning and reports cancellation,
deadline expiry, context loss, or a superseded owner
by throwing an error. The owner is the execution authorized to use the renderer.
Returned contexts retain the execution's `:check` guard; replacing it rejects
completion.

### Public commands

Each command has a bare function and a measured variant with `*`. Both forms
accept a context or its Promise and return a Promise of the next context.

| Command | Work | Recorded metric types |
| --- | --- | --- |
| `render-sync` | Runs the blocking renderer path once. | `:command/elapsed` |
| `render/to-full` | Waits for an animation frame, then renders until `Full`. | `:command/elapsed`, `:renderer/call-elapsed` |
| `pan` | Moves by `:dx` and `:dy` through `:steps` cached previews, waits `:settle-ms`, ends the interaction, and renders until `Full`. | `:command/elapsed`, `:renderer/cache-call-elapsed`, `:renderer/call-elapsed`, `:camera/finalization-to-full` |
| `zoom` | Multiplies scale by `:factor` with the same camera session. | The same types as `pan`. |
| `restore` | Applies a view and renders immediately with `SyncTiles` until `Full`. | `:command/elapsed`, `:renderer/call-elapsed` |
| `text/layout` | Updates layout for explicit text shape IDs. | `:command/elapsed` |
| `fonts/upload` | Transfers supplied font bytes to the renderer for an encoded face. | `:command/elapsed` |

Modifier commands separate interactive mode from geometry: `modifiers/start`
and `modifiers/end` only change mode. `modifiers/propagate` takes
`{:transforms [[id matrix] ...]}` relative to committed geometry. It uses the
context's snapping settings unless the options supply `:snap-pixel` or
`:snap-ignore-axis`. Propagation clears the previous transforms.
`modifiers/apply-preview` installs the result temporarily; draw after applying
it. Author each replacement pose for the same targets. `modifiers/commit`
accepts the applied pose in the context it receives.

`modifiers/drag` takes `(rtx target steps dx dy)` in page coordinates.
`modifiers/resize` takes `(rtx target steps sx sy anchor)` with positive
scale factors and a fixed point in page coordinates for the requested scale.
Both accept a shape UUID and draw one replacement preview per animation frame.
An empty propagation result previews the committed geometry. Committing that
pose leaves the geometry unchanged.
Measured variants record time for propagation, preview application, and rendering,
plus the active interval spanning those stages. The command interval includes
frame waits and ends at the last renderer return.

`modifiers/translate` takes the same arguments as `modifiers/drag`. Use a
top-level frame without layout. Start with snapping off and all previous
previews committed. Supply a positive integer step count and a nonzero
displacement that fits in two finite 32-bit floats. Keep the translated
frame and its contents within the signed 32-bit coordinate range.

Each preview sends one translation for the frame. The renderer moves its
descendants. `translate*` records preview application and renderer calls
for each step. The command clock ends at the final renderer return. The
main phase also includes expanding the last translation to the frame and
its descendants before `commit` starts.

`modifiers/set-snap` takes a boolean and sets pixel snapping for subsequent
modifier poses. It preserves the ignored axis and leaves the current preview
untouched.

`modifiers/sequence` enters interactive modifier mode and runs thread-first
steps. It accepts a context or its Promise, and awaits each step before
evaluating the next one with the resolved context. On success it leaves
modifier mode and resolves to the final context. Enter with modifier mode
off and run one sequence at a time. If a step fails, the case runner
handles cleanup.

Use `modifiers/commit` as a step to accept a preview. With a leading
`:auto-commit` after the context, the sequence accepts any applied preview
after each step and waits for the commit. Steps without an applied preview
pass their context through. A sequence records measurements from its
starred commands. Render through `Full` with a separate command.

With the modifier namespace aliased as `mod` and `tile` and `group` resolved
from the scene's references, use `as->` to read the committed anchor after
the drag:

```clojure
(-> rtx
    (mod/set-snap true)
    (mod/sequence :auto-commit
      (mod/drag* tile 12 -479.75 0)
      (mod/set-snap false)
      (as-> current
        (let [{:keys [x y]} (get-in current [:scene :objects group :selrect])]
          (mod/resize* current group 12 1.125 1 (gpt/point x y)))))
    render/to-full)
```

The group scene uses a nested 8 × 8 grid. `groups/drag-child` measures a
snapped tile drag. `groups/resize-inner` measures an unsnapped resize of the
inner group. `groups/drag-resize-pan-zoom` measures the four gestures
separately and resets the reused scene after each successful attempt.

In `mosaics/drag-coarse` and `mosaics/drag-fine`, both boards show the same
four quadrants. One board has four squares and the other has 2,304. Each
case moves one board by (48, 32) in eight steps, commits, then draws through
`Full`. Sum the eight `:modifier/apply-preview-elapsed` values per drag.
Compare builds within each case, then subtract the coarse change from the
fine change. Report elapsed time for the whole main phase separately.

The `large-board/drag` and `large-board/move` cases move a board with
20 groups and 5,000 swatches by (120, 80) in eight steps. The drag sends
5,021 transforms per preview. The move sends one. Compare preview application
as for the mosaics, then check the commit and final draw separately.

The flex cases resize a row or column with one fill item between two fixed
items. `flex/resize-row` and `flex/resize-column` measure one 12-pose resize.
Their round-trip cases expand, contract and expand again in 12, 12 and 24
poses, with a commit after each gesture. Each case starts from a fresh
context and renders through Full after leaving modifier mode.

Bare commands update the context but record no event. A measured command records
one event. `render/to-full`, `pan`, `zoom`, and `restore` carry the final
renderer return into `:end-ms`. Command timing ends at that return.
In drains and modifier gestures, `:renderer/call-elapsed` holds one duration
per renderer call, in call order. `pan` and `zoom` also record one
`:renderer/cache-call-elapsed` value per cached preview and a single
`:camera/finalization-to-full` value. `render/to-full*` also keeps the
drain's `:full-ms` in its trace. `render-sync` records only its command elapsed.

`restore` requires the target view's resolved viewport to equal the current
context's resolved viewport. A different width, height, or device pixel ratio
fails before the command changes the renderer state.

### Declaring a command

`defcommand` defines two functions from one body. The base function runs the
work; the function with a `*` suffix also records a measurement event. Measured
functions require an active command execution. Both functions resolve their
incoming context before running the body. A synchronous body
returns the next command context.

```clojure
(ns example.renderer-commands
  (:require
   [benches.render-wasm.runtime.camera :as camera]
   [benches.render-wasm.runtime.commands :as commands :refer [defcommand]]
   [benches.render-wasm.runtime.protocol :as protocol]))

(defcommand render-sync
  "Renders the prepared scene synchronously."
  [rtx]
  ((get-in rtx [:hooks :render-sync]))
  rtx)
```

`:pre` conditions validate arguments before work and timing in every build.
Input resolution, context validation, and argument validation precede the start
clock reading. Context validation checks the complete set of hooks. Output
validation and event recording follow the endpoint.

The body duration is

\[
\Delta t = t_{\mathrm{end}} - t_{\mathrm{start}},
\]

where both clock readings use milliseconds from the same origin. A synchronous
command captures the endpoint immediately after its body returns. An
asynchronous command supplies an endpoint or captures it when `complete` runs.

### Asynchronous completion

The option `:async [complete fail]` supplies two completion callbacks to the
body. Their names belong to the declaration; the public command arguments stay
the same. The first callback call determines the outcome:

- `(complete next-rtx)` succeeds with the next command context and captures the
  endpoint at that call.
- `(complete next-rtx evidence)` succeeds with an explicit endpoint and raw
  measurements when `evidence` supplies them.
- `(fail cause)` rejects the command with its cause and available partial trace.

Successful completion requires a call to `complete`. A returned Promise forwards
its rejection to `fail`. The execution records diagnostics for repeated
completion calls while it is active. Its guard checks authorization at
completion, and the measured command records its event after output validation.

The optional completion map has these fields:

| Field | Meaning |
| --- | --- |
| `:end-ms` | Clock reading at the end of the work, using the same clock origin as the start. |
| `:metrics` | Namespaced metric keywords mapped to nonempty vectors of raw numbers. |
| `:trace` | Details of the work, such as traces of render calls and requested waits. |

The command supplies `:command/elapsed`, its body duration in milliseconds.
`:metrics` supplies additional quantities. Command events preserve zero,
negative, `NaN`, and infinite numeric values as raw measurements.

Camera completion uses `render/drain-evidence` to include the protocol's
captured endpoint and renderer call durations in the completion map:

```clojure
(defn- camera-evidence
  [evidence]
  (-> (render/drain-evidence evidence)
      (assoc-in [:metrics :renderer/cache-call-elapsed]
                (mapv :duration-ms (:cached-slices evidence)))
      (assoc-in [:metrics :camera/finalization-to-full]
                [(:time-to-full-ms evidence)])))

(defcommand pan
  "Moves the view by `:dx` and `:dy` through `:steps` cached previews.
  Waits `:settle-ms` milliseconds, ends the interaction and renders until Full."
  {:async [complete fail]}
  [rtx {:keys [dx dy] :as options}]
  {:pre [(valid-pan? options) (valid-view? (pan-view (:view rtx) dx dy))]}
  (let [target (pan-view (:view rtx) dx dy)]
    (-> (run-camera rtx target options)
        (.then (fn [evidence]
                 (complete (assoc rtx :view target)
                           (camera-evidence evidence))))
        (.catch fail))))
```

The final renderer call can return before the Promise callback runs. The
`:end-ms` field carries that renderer endpoint through the scheduling delay.
For example, renderer work lasting 7 ms followed by a 500 ms callback delay
still supplies a renderer duration of 7 ms. A clock reading in the later
callback would measure 507 ms. The public commands table lists the metric types
each measured command records.

### Composition and execution

A composite combines commands. `:measured-variant false` defines its base
function and selects measurements through the calls in its body:

```clojure
(defcommand selected-pans
  {:measured-variant false}
  [rtx]
  (-> rtx
      (camera/pan* {:dx 10 :dy 0 :steps 2 :settle-ms 5})
      (camera/pan {:dx 0 :dy 5 :steps 2 :settle-ms 5})
      (camera/pan* {:dx -10 :dy 0 :steps 2 :settle-ms 5})))
```

All three calls update the view and renderer. The first and third record
events. Command functions resolve incoming Promises, so threading passes each
updated context to the next command. `rects/mixed-pans` declares this pattern:
two measured pans and one bare pan in main, then a measured `camera/restore*`
in reset.

A command execution runs a function from one command context to the next,
authorizes its work, and collects events in completion order. Given a prepared
command context `rtx`:

```clojure
(commands/execute rtx selected-pans)
```

The returned Promise resolves to an outcome. A successful outcome contains
`:outcome :completed`, the next `:context`, and ordered `:events`. A failed
outcome contains `:outcome :failed`, `:error`, and the events recorded before
failure. Existing Errors retain their identity and partial trace. Other thrown
values become Errors with the original value in `:thrown`. An active execution
can also record repeated completion calls in `:diagnostics`.

An event has this shape:

```clojure
{:command :benches.render-wasm.runtime.camera/pan
 :metrics {:command/elapsed [74]
           :renderer/call-elapsed [7 7]
           :renderer/cache-call-elapsed [2 2]
           :camera/finalization-to-full [33]}
 :trace {:end-ms 74}}
```

One event represents one measured command call. Its metric vectors describe
the individual values that call produced. The command execution owns this
history; its guard authorizes work for that execution. Pass the resulting
context to `commands/execute` to start another command execution.

### Case phases

The browser executes preparation, main, and reset through the command executor.
Preparation builds and uploads the scene, registers any declared fonts, lays out
saved text, and finalizes the view. It runs any preparation callback and renders
to Full unless the case declares `:preparation {:render :none}`. A fresh context
prepares once for its attempt; a reused context prepares once for its case. Each
phase passes its returned context to the next phase.

A successful preparation response contains its raw block in
`[:preparation :phases]`. A failed preparation returns its available blocks in
top-level `:phases`. An attempt response contains main and any declared reset
in `:phases`:

```clojure
{:phase :main
 :preparation-id "preparation-1"
 :outcome :completed
 :elapsed-ms 9.5
 :events [{:command :benches.render-wasm.runtime.camera/render-sync
           :metrics {:command/elapsed [7]}}]}
```

Each block retains ordered command events with raw numeric vectors, plus any
completion diagnostics. A completed block carries `:elapsed-ms` even when it
has no measured command events. See [Lifecycle of a fresh load](#lifecycle-of-a-fresh-load)
for the timing boundaries and the separate setup measurements.

Reset runs after successful main. Its returned context supplies the next reused
attempt. A phase failure releases its owned context and returns the failed
block with earlier events and available traces. Completed preparation retains
its own evidence when main or reset fails. Any preparation, main, or reset
failure stops the case; the runner attempts no later slot. It disposes the
case's browser and starts the next case in a new browser when the run continues.

### Runtime code

[`runtime/commands.clj`](runtime/commands.clj) declares commands;
[`runtime/commands.cljs`](runtime/commands.cljs) executes them.
[`runtime/camera.cljs`](runtime/camera.cljs) defines rendering and camera
commands. [`runtime/protocol.cljs`](runtime/protocol.cljs) defines render
drains, camera sessions, hook contracts, and trace fields.

Case declarations such as [`scenes/rects.cljs`](scenes/rects.cljs) attach case
bodies through [`declarations.cljc`](declarations.cljc). Node loads these
declarations and functions during catalogue collection. Renderer commands run
through the supplied hooks when the functions execute in the browser.
[`browser/bridge.cljs`](browser/bridge.cljs) constructs the runtime context for
case bodies and prepares graphics contexts, snapshots, and uploads. Reused
cases carry their returned context into the next attempt; their reset function
controls restoration.

## Measurement

When a benchmark gets slower, start by asking where the extra time went. A run
times renderer startup, shape upload, and drawing separately. During a gesture
it also separates time spent inside the renderer from intervals that include
waiting for the browser.

All durations use milliseconds. The diagrams show the order of work and label
each measured interval.

### Lifecycle of a fresh load

Start with preparation elapsed when you want to know how long it took to get
a scene ready. The steps inside that interval include narrower measurements
that help explain where the time went.

```text
Preparation elapsed (:elapsed-ms)
│ Load the renderer script
│ Start the WebAssembly module                 :module-init-ms
│ Set up WebGL and size the view               :graphics-init-ms
│ Build, validate, fingerprint, and order shapes
│ Upload the scene                             :upload-ms
│   Set the initial view and allocate space for shapes
│   Encode and copy the shapes into the renderer
│   Write saved text, if any                   :saved-text-upload-ms
│   Finish bulk loading
│ For scenes with text:
│   Fetch each declared font
│   Transfer and register its bytes            fonts/upload* → :command/elapsed
│   Lay out the text                           text/layout* → :command/elapsed
│ Finalize the initial view                    :view-finalization-ms
│ Run the optional preparation callback
│ Draw the starting view if enabled            :setup-render trace
└ Context ready for main
```

Preparation starts after the browser accepts the request, before it loads
the renderer script. The run saves the whole span as `:elapsed-ms` on the
completed preparation phase block. Main and reset get their own
`:elapsed-ms` readings on the attempt's phase blocks, from before each body
runs through its awaited work and completion checks. These clocks include
unmeasured work and waits inside each phase. The runner sends its requests,
receives replies, launches and closes pages, saves results, and takes
screenshots outside the phase clocks.

Look in the preparation's `:diagnostics` for the startup, upload, and view
finalization timings. The module clock starts after script import, and the
graphics clock starts after the browser adds the canvas to the page. Upload
ends when the renderer finishes bulk loading. For scenes with saved text,
`:saved-text-upload-ms` covers selecting and clearing text shapes, setting
their vertical alignment, and encoding and writing their paragraphs. After
bulk loading, the browser registers any declared fonts and lays out the
text. Finalizing the view then updates which tiles the renderer needs to
draw for the shapes.

The preparation block's `:events` list holds command timings. For instance, a
slow font fetch increases preparation elapsed. The `fonts/upload*` event times
transferring and registering bytes that are already in the browser.
`text/layout*` records a separate event for laying out the saved text.

By default, preparation includes an initial draw so that a gesture can start
with drawn tiles to reuse. The run saves the details of that draw as
`:setup-render` in the preparation diagnostics. To measure that first draw as
the main task instead, cases such as `:rects/load` skip the automatic draw
with `:preparation {:render :none}` and call `render/to-full*` in main. A
fresh case saves setup timings per attempt; a warm case sets up once and
shares that preparation across attempts.

### Renderer completion

A large scene can take several calls to draw. Between calls, the benchmark can
wait for an **animation frame**, the browser's signal that another drawing
opportunity has arrived. A call reports how much of the request the renderer
has submitted:

- `Partial`: the renderer paused before finishing the request. It may have
  already submitted the visible area.
- `ViewportReady`: the renderer has submitted the visible area and may still
  have work outside it.
- `Full`: the renderer has submitted the complete request. If no earlier call
  returned `ViewportReady`, this return marks both milestones.

The benchmark calls this sequence a *render drain*. It keeps drawing after
`Partial` or `ViewportReady` and stops the timer at `Full`. A return of `None`
(no frame) or an unknown value fails the draw, whether it runs in preparation
or as a measured command. At `Full` the GPU can still have work queued, and
the browser presents pixels on its own schedule.

```text
render/to-full*
A  Start the command
   Wait for an animation frame
   Draw a slice                       :renderer/call-elapsed for this call
   If needed, wait and draw again     :renderer/call-elapsed for each call
B  The last call returns Full

A → B  :command/elapsed
```

The `*` marks a command that saves an event. In this example,
`:command/elapsed` answers "how long did the draw take including frame waits?"
Each `:renderer/call-elapsed` value answers "how much time did the calling
thread spend inside this call?" That duration can include a wait inside the
graphics driver. The command timer stops at the last renderer return, even if
the browser runs the command's completion callback later.

The automatic draw during preparation follows the same schedule. Its trace
records `:viewport-ready-ms` and `:full-ms` from before the first frame wait,
as well as the individual calls. These milestones tell you how soon the
renderer submitted the visible area and how long it took to submit the
entire request. A measured `render/to-full*` event also
carries these trace fields alongside its metrics.

Two commands use different schedules. `camera/restore*` restores the
view, then starts its first draw without waiting for a frame. Its
`:command/elapsed` includes restoring the view, while the two milestones in
its trace start after the command restores the view. The `:rects/blocking-full`
case uses `render-sync*` to draw in a single blocking call and saves only
`:command/elapsed`.

### Warm interactions

**Pan and zoom.** The renderer keeps previously drawn areas in a cache. As
the benchmark moves the view, it can reuse those areas to draw a quick
preview before it finishes drawing the new view. Panning can reuse tiles at
the same scale; zooming changes the scale and requires new tiles. Each preview
starts on an animation frame. After the last preview the benchmark pauses
before it ends the interaction. The case sets the length of this *settling
wait*.

```text
pan* or zoom*
A  Start the command
   Enter camera interaction
   Repeat: wait for frame → change view → draw cached preview
                                         └ :renderer/cache-call-elapsed
   Wait for the case's settling time
B  Tell the renderer the interaction has ended
   Draw without a frame wait, then wait between further calls
   └ :renderer/call-elapsed for each call in this final draw
C  The last call returns Full

A → C  :command/elapsed
B → C  :camera/finalization-to-full
```

Use the whole command to compare the duration of the scripted gesture,
including the settling wait. The standard pan and zoom cases request a 100 ms
wait, so the whole command can exceed 100 ms even when the renderer spends
very little time drawing. Use `:camera/finalization-to-full` to see how long
the benchmark spends finishing the view after that wait. This timer includes
the call that ends the interaction. The preview metric times the cached draw
alone; it starts after the view update.

**Drag and resize.** A shape change can also move or resize related shapes.
For example, widening a row can make a child grow to fill the extra space.
The renderer uses temporary transforms, called *modifiers*, to preview those
changes. Each step of a drag or resize computes the transforms for that
position, applies them, and draws one preview.

```text
drag* or resize*
Start the command
For each step:
    Wait for an animation frame
 A  Work out what changes and how    :modifier/propagate-elapsed
 B  Apply the temporary transforms   :modifier/apply-preview-elapsed
 C  Draw the preview                 :renderer/call-elapsed
 D  The call returns

A → D                    :modifier/update-elapsed, once per step
Command start → last D   :command/elapsed, including frame waits
```

If an update takes longer, the three narrower timings help you check whether
the extra time went into working out the changes, applying them, or drawing
the preview. The gesture ends at the last preview call. In `:groups/drag-child`,
for example, the case then makes the change permanent and draws through
`Full` as separate steps.

### WASM memory snapshots

Pass `--memory` to take an automatic snapshot after each completed preparation,
main, or reset phase. Cases can also place named snapshots around individual
operations. For example, `rects/pan` takes readings before and after the pan:

```bash
pnpm run render-bench run --filter rects/pan --memory --warmups 0 --repetitions 2
```

The phase clock stops at `|`, before the automatic snapshot:

```text
Preparation  Finalize view → :after-upload → draw the starting view  | :after-preparation
Main         :before-pan   → pan*          → :after-pan              | :after-main
Reset        Restore view  → :after-restore                           | :after-reset
```

The phase clock includes the time to take the case-authored snapshots. In
main, `:command/elapsed` for `pan*` starts after `:before-pan` and ends before
`:after-pan`. A snapshot stores byte readings separately from command events.
See the [case authoring guide](CASE_AUTHORING.md#sample-wasm-memory-at-a-checkpoint)
to add a checkpoint.

Start with bytes in use (`:allocator-in-use-bytes`) to see how much memory
the allocator counts as allocated. The allocator also reports bytes in free
chunks it can reuse (`:allocator-free-bytes`). The module's linear memory is
the buffer those allocations come from. Its current size
(`:linear-memory-bytes`) can stay the same as allocations come and go. For
example, if in-use drops from 3 MiB to 2 MiB after a pan and linear memory
stays at 258 MiB, the allocator uses fewer bytes while the module keeps the
same capacity. The preparation records the maximum size the module can grow
to as `:linear-memory-limit-bytes`.

Read [checkpoint statistics](#memory-snapshots) in the run report or
[open the saved run](#open-a-saved-run) to see individual readings. The before
and after snapshots describe those two points. Measuring a peak between them,
or measuring GPU memory or the browser's total memory, takes a different
measurement.

### Read a saved measurement

Each measured command starts its clock when its own work begins. Waiting for
a preceding command and checking the arguments happen before that clock
starts. The benchmark saves results and takes any requested screenshots
outside these intervals.

If a first draw took 18 ms and made two renderer calls that took 3 ms and
4 ms, the event's `:metrics` map would contain:

```clojure
{:command/elapsed [18.0]
 :renderer/call-elapsed [3.0 4.0]}
```

The 7 ms sum gives the time inside renderer calls. The other 11 ms include
animation-frame waits and work between calls. If the total goes up but the
call sum stays steady, look at that time outside the calls. Adding 18 and 7
would count the calls twice. The same overlap applies to camera finalization
and the work inside each modifier update. If this draw is the only command
and main's `:elapsed-ms` reads 22 ms, the other 4 ms come from work around the
command, such as phase setup and completion checks.

Look in the corresponding [case phase](#case-phases) for the event. Each
measured invocation saves its own event. For example,
`:rects/mixed-pans` performs three pans but saves two main events, one for
each starred pan. It also measures the view restore in reset. In the first
draw example above, if no other event in the same phase contributes to that
metric, the report uses the 7 ms sum as one observation. See
[Summaries](#summaries) for how reports group values and which observations
qualify.

### Read the details behind a measurement

A *trace* lets you look inside one draw or gesture. Use it when you need to
know which calls ran and when they finished. For the automatic draw, look
under `:setup-render` in preparation diagnostics. For a measured command,
look at its event's `:trace`.

A draw trace lists the calls under `:slices`. Each entry records what mode
the call requested (`:flags`), its result (`:frame-type`), and the time it
spent in the renderer (`:duration-ms`). The `:timestamp` is the time the
benchmark passed into the renderer, usually the browser's animation-frame
timestamp. Use it to follow the sequence, and use `:duration-ms` to time
each call. In a modifier gesture, `:poses` holds the call for each step, with
`:wait-ms` for the preceding frame wait.

For a pan or zoom, the trace puts the previews in `:cached-slices` and the
final draw in `:slices`. Use the saved timings to answer questions such as:

| Question | Where to look |
| --- | --- |
| How much time did the view update add? | In a cached slice, compare `:view-and-preview-ms` (both steps) with `:duration-ms` (the preview alone). |
| How long did movement and previewing last? | `:active-ms` runs from the start of the interaction through the last preview and its check, or through a pause that follows it. The trace lists any explicit pauses under `:authored-sleeps`. |
| How much time went into settling? | Compare `:settling-requested-ms` with `:settling-actual-ms`, which includes the browser's delay before it resumes work. |
| Was ending the interaction itself slow? | `:set-view-end-ms` times just the call that ends it. |
| How long did finalization take? | `:time-to-viewport-ready-ms` and `:time-to-full-ms` measure both milestones from before the call that ends the interaction. The second is also the value saved as `:camera/finalization-to-full`. |
| How long did the last view update take to reach `Full`? | `:last-input-to-full-ms` starts just before that update, so it includes its preview and the settling wait. |

The trace's `:interact-ms` measures from entering the camera interaction
through `Full`, while `:command/elapsed` also includes the command's work
before entering it. For draws and camera sessions, `:end-ms` is the
clock reading at the last renderer return, useful as an endpoint rather than
a duration.

### Graphics environment

Check how the browser rendered before interpreting a timing difference.
WebGL can use a GPU or a software renderer. A change between those paths,
or a change in how many pixels the browser draws, can affect the measurements
even when the scene and renderer build match.

The run records the browser's renderer and vendor, whether it identified
software rendering, and the WebGL settings under `:effective-graphics` for
each successful preparation. The same record gives the CSS size, device
pixel ratio, and actual drawing buffer size. The default
viewport request is 1920 by 1080 at a device pixel ratio of 2. That means two
drawing pixels per CSS pixel along each axis, or a request for a 3840 by 2160
drawing buffer. The benchmark requests WebGL2 with `antialias=false`,
`depth=true`, `stencil=true`, `alpha=true`, and `preserveDrawingBuffer=true`.

To measure on hardware in the Linux development container, start it with
`./manage.sh run-devenv --gpu` and use `--require-gpu` with
`pnpm run render-bench run` or `pnpm run render-bench ab`. The flag checks the
container's `PENPOT_GPU=1` signal before building. For each prepared page, it
requires a WebGL2 context with a recognized hardware renderer and usable
vendor and renderer names. It checks the recorded graphics identity for each
preparation. If the check fails, the runner saves the graphics details and
ends the run with exit status 1. An A/B run skips later configurations. A dry
run of `ab` skips these checks. Without `--require-gpu`, the runner accepts
software rendering, and the report flags cases where the browser identified
a software renderer.

With GPU access enabled, the runner asks Chromium to use ANGLE Vulkan, which
translates the browser's graphics calls to Vulkan. The `render-bench` wrapper
starts a virtual display (Xvfb) for `run` and `ab` in a GPU-enabled container.
For headless Firefox, the runner requests EGL to create the WebGL context.
Firefox inherits the process's driver settings and uses the browser build
that ships with Playwright. Check `:effective-graphics` for the renderer the
browser reported.

Start a comparison with matching graphics settings. To compare Chromium
with Firefox, use `--allow-browser-differences` to acknowledge changes in
browser and renderer identity. Check that both browsers reported the same
rendering class (hardware or software) and effective WebGL settings. A
comparison between known hardware and software runs requires
`--allow-all-differences` and measures the combined effect of the graphics
environment and any other changes you allow. See
[Comparison permissions](#comparison-permissions) for the matching rules.

## Results and reports

### Run record

A run record contains:

- the plan: selected case descriptors, warmup and repetition counts, timeout
  policy (`:case-ms`), and the memory sampling setting (`:memory`);
- metadata: Git revision and dirty flag, build facts, environment, and diagnostics;
- the resolved analysis settings;
- saved quantity descriptions;
- preparations in chronological order;
- attempts in chronological order, each with its case, preparation,
  `:attempt-id`, warmup flag, outcome, main/reset phase blocks, and failure or
  partial evidence;
- terminal outcomes in `:case-outcomes`;
- remaining slots for each case;
- the termination reason.

A preparation records its case, warmup flag, setup diagnostics, phase history,
and any failure. A completed preparation also has its fingerprint and effective
graphics. An attempt records one outcome and its main and optional reset phase
blocks. A phase block retains ordered command events, raw metric vectors,
optional completion diagnostics, and the duration if the phase completed.
Errors retain available phase evidence and traces after a failure.

The preparation or attempt saves its memory readings in order under
`:memory-samples`. Each snapshot carries the `:phase`, `:source` (`:automatic`
or `:case`), checkpoint `:tag`, and byte `:values`. The preparation diagnostics
store the module's configured memory limit for all attempts that use that
preparation.

Each case has a terminal entry in `:case-outcomes` with `:outcome` set to
`:completed`, `:failed`, `:timed-out`, or `:interrupted` and an optional
`:failure`. Recording a terminal outcome closes the case: later preparation or
attempt evidence for that case is rejected.

### Failures and termination

A failed attempt still consumes its allocated slot. A fresh preparation failure
records a failed attempt and consumes the current slot. A reuse preparation
failure records no main or reset execution and consumes no main slot. Any
preparation, main, or reset failure stops the case for fresh and reuse alike,
so later slots stay unattempted. The runner disposes the failed case's browser
and starts the next case in a new browser when the run continues. A browser or
page failure follows the same case-stop rule. A failure to clean up the browser
for a failed case aborts later cases. The run fixes its attempt count before
execution and uses each allocated slot at most once.

A malformed delivered response follows the same slot rules. An attempt response
consumes the slot it invoked, keeps the valid phase prefix, and saves the raw
response as partial evidence. A malformed preparation response fails its
preparation; a fresh case still consumes the current slot.

A screenshot failure is diagnostic when it is an ordinary error. A deadline
expiry or interruption during the screenshot stops the case, while earlier
completed attempts remain saved.

A case that finishes all its slots without a measured command gets a failed
case outcome whose failure has `:reason :no-measurements`. The run then
terminates as failed or incomplete according to the remaining slots.

A run terminates in one of four states:

- **completed**: every allocated slot was attempted, every case outcome is
  `:completed`, and every case has at least one measurement.
- **failed**: every allocated slot was attempted and at least one attempt failed
  or one case outcome is not `:completed`.
- **incomplete**: slots remain because a case stopped early or a startup,
  browser, or storage failure prevented execution.
- **interrupted**: `SIGINT` or `SIGTERM` stopped the run.

The runner saves partial records before it exits. Use exit status to determine
whether the command completed successfully; saved records also describe work
that ended in failure.

### Summaries

The run report shows a **Phase elapsed (ms)** table for cases with eligible
readings. Each row gives a sample count and median, plus a bootstrap confidence
interval when enough readings are available. Each sample is one saved
`:elapsed-ms` reading from a completed phase. Zero counts as a reading.
Phase rows and command statistics use the same eligibility rules.

A summary reports one entry per case and metric key
`[phase scope metric-type]`. The scope is the command that recorded the metric,
or `:global` for every command with that type in the phase. For each key, the
report sums the raw values of one metric type within each eligible phase
execution and computes statistics across those execution sums. It labels the
reduction `:statistic :sum`.

For each metric key, the report includes:

- the observed mean, median, minimum, maximum, sample standard deviation, and
  median absolute deviation;
- a bootstrap confidence interval for the median. The interval comes from
  repeated resampling of the observed execution sums;
- observed p95 and p99 values when the sample is large enough;
- counts for the valid, invalid, absent, failed, unattempted, and warmup
  categories, plus command invocation and raw-value counts;
- the saved quantity unit and optional description, and any validity
  diagnostics.

Statistical `n` is the valid count. Invocations count command events and
raw-values count all recorded numbers across eligible executions; neither is the
number of observations. Warmups and failed attempts are excluded. A failed
attempt excludes both its main and reset blocks. A completed preparation remains
eligible after a later main or reset failure. A fresh warmup preparation is
excluded; one reuse preparation supplies one observation, not one per attempt.

A finite zero is valid. Negative and non-finite raw values remain in the saved
record but invalidate the dependent execution sum and aggregate; independent
metric keys remain usable. Unknown or malformed quantity metadata appears as a
diagnostic and leaves that key without usable statistics. A phase can complete
with no events. Preparation-only and reset-only measured cases are valid. A
case that finishes all its slots without any measured command gets a failed
case outcome with `:reason :no-measurements`; the run is failed when every slot
was attempted and incomplete when slots remain.

The case report also counts actual preparation, main, and reset executions.
Completed and failed counts use each execution's own outcome, and a separate
count records warmup executions. These phase counts do not filter by attempt
eligibility. A completed main block from an attempt whose reset failed still
appears in the main phase counts but supplies no observation.

The default analysis settings are:

| Setting     | Default      |
| ----------- | ------------ |
| Draws       | 2000         |
| Seed        | `0x70656e70` |
| Confidence  | 0.95         |
| Minimum CI  | 10           |
| Minimum p95 | 100          |
| Minimum p99 | 500          |

The run records draw count, seed, confidence, and minimum counts, and a report
can override them at analysis time. An estimate that cannot be computed keeps a
reason and, when applicable, the minimum count it needs.

The intervals are exploratory and conditional on available executions.
Incomplete and timed-out cases can select which observations survive. Attempts
within one run share evolving caches and can have dependent durations. Repeated
whole runs provide evidence about reproducibility across those cache conditions.

#### Memory snapshots

The **Memory snapshots (bytes)** section gives a median for each byte
quantity at a checkpoint and a confidence interval when there are enough
readings. For example, `[:main :case :before-pan]` identifies the checkpoint
that the case declared in main. Look at `measured` to see how many eligible
executions sampled it. Each supplies one reading for the median if it sampled
the checkpoint once. The `samples` count includes every saved snapshot there,
including readings from warmups and failed executions.

If an eligible execution repeats the checkpoint or produces an invalid
reading, the report gives a reason instead of statistics for that checkpoint.
The run keeps the readings in order. An execution that skips the checkpoint
contributes no reading.

### Comparisons

A comparison pairs saved cases by identical case id unless `--cases A,B`
selects one explicit baseline, candidate pair. The CLI checks the selector
syntax before it loads either record, then resolves each selector by saved case
id or exact name.

By default, a comparison requires equal:

- scene identity, scene seed, scene parameters, and digests for every font file
  the paired cases declare;
- starting-snapshot fingerprints;
- view, context policy, and preparation settings;
- effective graphics settings and runtime environment;
- build mode, effective features, instrumentation settings, and recorded build
  environment;
- warmup count, timeout policy (`:case-ms`), memory sampling setting, and saved
  quantity units.

Comparison pairs metric keys `[phase scope metric-type]` and checks their
units. Unknown or malformed quantity metadata appears in the report diagnostics
for each run and leaves that key without usable statistics.

Git revision, dirty state, run ids, timestamps, and saved analysis defaults
provide provenance for interpreting the paired cases.

The comparison reports absolute and percentage median changes between execution
sums, with a bootstrap interval for each change. A zero baseline suppresses a
percentage change. The comparison leaves a metric key with differing quantity
units or incomplete quantity evidence out unless the all-differences
permission allows its valid raw values.

Keep the memory sampling setting the same for timing comparisons. Sampling
costs time within the phase and can change when a command reaches its next
animation frame. To compare timings with sampling on and off, pass
`--allow-all-differences`. For memory readings, [open each run](#open-a-saved-run)
and inspect the same checkpoints; `compare` reports changes in command
metrics.

### Comparison permissions

The comparison records differences in inputs and settings, then labels each
allowed difference with the rule that allowed it.

- `--allow-build-differences` acknowledges recorded build settings, effective
  features, instrumentation, and the recorded build environment. Runtime
  environment, graphics, and saved quantity units stay strict.
- `--allow-scene-differences` acknowledges scene identity, scene seed, scene
  parameters, changed font digests, and differences in fingerprint content.
  Execution settings stay strict. Missing font digests and missing or varying
  fingerprint evidence still need the all-differences permission.
- `--allow-browser-differences` acknowledges Chromium and Firefox's engine,
  version, launch settings and graphics identity differences. It requires the
  same rendering class (both hardware or both software) and the same effective
  WebGL settings. The report keeps both vendor and renderer strings visible.
- `--allow-all-differences` acknowledges every recorded difference,
  including different memory sampling settings or mixed quantity units. The
  report compares valid raw execution sums in their recorded units.

Build and scene permissions combine by union. All-differences includes both.
A report shows the selected permissions, every recorded difference, and the
rule that acknowledged it. Exit status tells you whether the command
completed and accepted the differences. The estimates describe the timing
changes.

## A/B feature experiments

An A/B experiment answers one question: how do the selected cases behave when a
renderer feature is off versus on, with everything else held constant?

The `ab` command takes the requested features, plans the configurations, builds
every configuration, runs every configuration, and compares every edge: a pair
of configurations that differ by one feature.

### Planning

A feature configuration is a set of enabled Cargo features. The planner:

1. normalizes the requested names by trimming, deduplicating, and sorting them;
2. validates them against the renderer manifest with Cargo metadata;
3. requires an empty Cargo default feature set, so each configuration states
   its features explicitly;
4. rejects diagnostic features used for profiling or statistics;
5. orders the configurations in reflected Gray order, so adjacent
   configurations differ by one feature, with the first requested feature as the
   most significant bit;
6. emits every pair of configurations that differ in exactly one feature, from
   the configuration with that feature off to the configuration with it on.

The command requires at least one requested feature. For $N$ features, the
comparison has $2^N$ configurations and $N 2^{N-1}$ edges. The planner
compares each edge once, in the direction from off to on. For features
`[a, b]`, the configurations are `00, 01, 11, 10` and the edges are:

```text
00 -> 10 : a
00 -> 01 : b
01 -> 11 : a
10 -> 11 : b
```

`--max-features` accepts 1 through 6 and defaults to 3. When `--dry-run`
is absent, the command requires `--confirm` for more than 8 configurations
or when you supply neither `--case` nor a nonblank `--filter`. `--dry-run`
checks the requested features using Cargo metadata, selects cases from their
declarations, and prints the browsers, build and run counts, features,
configurations, edges, selected case count, and time limits. It creates no
comparison directory, builds no renderer, and launches no browser.

### Running a feature comparison

Each feature configuration gets one compiled build. Each selected browser
runs the configurations in turn and writes its own feature comparison, with
edges between runs from that browser. Each run owns its asset server and
browser. All runs share the selected cases, seeds, parameters, views, context
policies, preparation settings, memory sampling setting, and case deadlines.
Collection checks each configuration's catalogue identity and requires the
same selected case descriptors in the same order.

```bash
pnpm run build:renderer-benchmarks:runner

pnpm run render-bench ab \
  --features <feature-a>,<feature-b> \
  --filter rects/load \
  --warmups 3 --repetitions 10
```

The feature names must exist in the renderer manifest. Placeholders appear here
because the manifest decides which features are available.

After a configuration records attempts, scheduling continues with its recorded
failures and remaining slots. A build failure, a catalogue
identity failure, or a run with zero attempts stops scheduling later
configurations; those configurations are recorded as unattempted with a reason.
`SIGINT` and `SIGTERM` save the available state and return 130 or 143.

### Feature-comparison output

The default output directory is
`target/performance/render-wasm/feature-comparisons/<ab-id>/`. It contains:

```text
feature-comparison.transit             plan, progress, edges, termination
feature-comparison.log                 comparison progress and diagnostics
configs/<slug>/run.transit             the configuration's run record
configs/<slug>/run.log                 the configuration's log
configs/<slug>/*.png                   optional screenshots
comparisons/<from>__<to>.transit       one edge comparison
```

The feature-comparison record stores the normalized options, comparison
permissions, selected cases, configuration order, requested and effective
features, build and run references, edges, failures, and interpretation
warnings. The runner validates the record with a schema and writes it
atomically. It writes the initial plan before the first build and updates the
record after each configuration, after each edge, and at termination. The
command prints `Comparison <id>`, `Output <absolute path>`, and `Status <status>`
on stdout at termination. When a failed outcome has an empty error list, the
command appends a `Failures` section with saved reasons and artefact references.
The section shows up to eight failed configurations and comparisons, then names
the saved record and log with the complete evidence. Progress and runtime
failures go to stderr. Each configuration has its own build and run log.

With `ab --memory`, look for checkpoint readings in each configuration's
`configs/<slug>/run.transit` file. The edges compare timings. To inspect the
readings, [open the configuration's saved run](#open-a-saved-run).

### Edge comparisons

An edge comparison uses the ordinary comparison path. It automatically
acknowledges one difference: the effective feature change that matches the
planner's evidence. The evidence records the requested feature, both effective
feature sets, and the added and removed features. It also requires the two
configurations' requested feature selections to differ only by the requested
toggle and to record the same default-feature policy. If the saved sets do not
match that evidence, the difference remains unacknowledged.

The comparison record also carries the edge context: the source and target
configuration slugs and the expected feature facts. An edge is analysed when
both endpoint records exist, even if one run recorded failed attempts. A missing
endpoint or an analysis error produces an explicit edge outcome. An edge that
retains an unacknowledged difference keeps its saved report, is marked failed,
and makes the invocation exit 1.

A case pair with all differences acknowledged can include `:phase-elapsed` in
its saved edge report. Each entry gives the sample counts on both sides and
the median change (candidate minus baseline), in milliseconds and percent,
with confidence intervals when supported. The entries use the run table's
sample rules. A phase needs readings on both sides to appear.

Other build differences require `--allow-build-differences`. Scene differences
require `--allow-scene-differences`. View, context, preparation, graphics,
runtime environment, and saved quantity-unit differences stay strict unless
`--allow-all-differences` is selected. If two configurations report the same effective feature set, the
comparison includes their edge and labels it with that fact. Effective feature
sets describe the code settings that accompany the observed timings.

The command returns 0 when every configuration completes, every edge analysis
finishes, and every difference is acknowledged. It returns 1 for execution,
persistence, or analysis failures, including unacknowledged differences. Edge
reports show raw times and statistics for the observed differences. Establishing
a causal effect requires experimental control and repeated measurements.

## Open a saved run

From `frontend/` inside devenv with dependencies installed:

```bash
pnpm run build:renderer-benchmarks:dashboard
```

Open `/renderer-benchmarks/` on the devenv frontend's origin. The page starts
with one empty card. **Choose a run** lists saved runs from
`target/performance/render-wasm/runs/`. Reload to see newly saved runs. Use
**or choose file** to open a `run.transit` file from another location.

Opening a run in the trailing empty card shows its first planned case and
adds a new empty card below it. Use the picker in a filled card's header to
replace its run. The card shows the current run while the replacement loads.
A read error keeps that run open. Invalid run data clears the card and shows
an error. A successful replacement keeps the card's chart settings and selects
the same case when available, or the first planned case. Each card has its own
case controls and chart scales. Compare values on the axes.

Quantity rows sit under their command heading within Preparation, Main, or
Reset. Each row pools raw readings for one quantity, and setup timings supply
one reading per actual preparation. Dots spread vertically within each row
to reduce overlap. Hover over a dot to see its preparation or attempt,
recorded call, and position within that call.

Use Timings to show command and setup timings together, the elapsed time of
each measured command call, or the internal timings that those commands
record. **Group by phase** plots the elapsed time saved for each completed
Preparation, Main, or Reset. Preparation includes setup, and a reused context
contributes one Preparation reading.

Color by call uses the same color for the same recorded call position in each
attempt. The logarithmic option keeps zero visible. Triangles mark warmups.
Crosses mark readings from failed attempts or preparations. Turn off Show
warmups to filter warmup readings from the plots and row counts. Row labels
count invalid readings and executions without readings for that row.

In **Memory snapshots**, **Renderer trace** follows allocator bytes in use
through each renderer's lifetime. From left to right, it shows automatic
phase-end snapshots and case checkpoints in the order they were taken.
Preparation, main, and reset each use a consistent color. The trace ends at
the renderer's last snapshot and breaks at invalid readings or hidden
warmups. Each fresh renderer starts a separate trace.

Choose **By checkpoint** to compare the spread at each phase and tag.
Each valid snapshot contributes one dot to **Allocator in use** and one to
**Allocator free chunks**. The plot shows repeated snapshots separately.

Look above either plot for the observed linear memory sizes and configured
limits. Hover over a dot for its exact bytes, snapshot number, and preparation
or attempt. The linear value axis uses one unit per chart. Log ticks and
individual readings choose B, KiB (1,024 B), or MiB (1,048,576 B) by size.
**Show warmups** and **Log scale** apply to both timing and memory charts.

Download run saves the opened run as `run.transit`. Download case saves a
Transit extract with the selected case, its preparations, attempts, traces,
and failures. Plot filters only affect the chart. The file picker opens full
run records.

## How to run

From `frontend/` inside the development container with dependencies installed,
build the runner and its command module:

```bash
pnpm run build:renderer-benchmarks:runner
```

List the registered scenes and cases, or see the available commands:

```bash
pnpm run render-bench list
pnpm run render-bench --help
pnpm run render-bench run --help
```

`list` compiles the Node catalogue from the current checkout and validates
its declarations before printing the tree. Use `--no-color` for plain output.
For benchmark runs, install the selected Playwright browsers. Chromium is the
default. Install Firefox with `pnpm exec playwright install firefox` if setup
did not provision it. Keep renderer watchers stopped until preparation
finishes.

Command options select declared cases and control the build source, sampling,
output and hardware policy. Case declarations own workload bodies, scene
parameters, view, context policy, preparation, reset, and case lifecycle.
`--seed` is the explicit exception: it changes generated scene content
reproducibly, but it does not replace a case body, its command arguments, or its
lifecycle settings.

Run one case with one measured attempt:

```bash
pnpm run render-bench run \
  --filter paths/pan --seed 42 --warmups 0 --repetitions 1 --screenshots
```

Run the blocking renderer and mixed gesture proof cases:

```bash
pnpm run render-bench run \
  --filter rects/blocking-full --seed 42 \
  --warmups 0 --repetitions 1 --screenshots

pnpm run render-bench run \
  --filter rects/mixed-pans --seed 42 \
  --warmups 0 --repetitions 1 --screenshots
```

Prepare a build once and reuse it:

```bash
pnpm run render-bench build
pnpm run render-bench run --build <build-id>
```

Run a selection with the default sampling:

```bash
pnpm run render-bench run --filter rects
```

For example, `--filter flex/resize-row` also selects
`flex/resize-row-round-trip`. Use the full IDs from `list` to run just
the column resize followed by the row resize:

```bash
pnpm run render-bench run --case flex/resize-column --case flex/resize-row
```

Give each ID once. Use `--repetitions` for repeated measurements.

Require hardware rendering for the rectangle cases in a GPU container:

```bash
pnpm run render-bench run --filter rects --require-gpu
```

For a functional check, add `--warmups 0 --repetitions 1`. A successful
run renders the scenes through `Full` and saves the vendor and renderer strings
with `:software false` in each preparation's `:effective-graphics`.

Choose a new path for `--output-dir`. The runner rejects an existing output
directory. A/B feature comparisons apply the same rule.

Pass `--browser` once or select both engines in the order you want to measure
them. The commands reuse the same build and save a separate result for each
browser. With two browsers, `--output-dir` groups their results in named
subdirectories. A browser failure returns exit 1; the runner tries the other
browser if it can safely continue. Each browser keeps its own progress log
and saved result.

```bash
pnpm run render-bench run --build <build-id> --filter rects/blocking-full \
  --browser chromium --browser firefox --output-dir out
pnpm run render-bench compare out/chromium/run.transit out/firefox/run.transit \
  --allow-browser-differences
```

Compare two saved runs offline:

```bash
pnpm run render-bench compare \
  target/performance/render-wasm/runs/<baseline>/run.transit \
  target/performance/render-wasm/runs/<candidate>/run.transit
```

Allow a difference in build configuration, or compare two given scenes,
irrespective of their differences:

```bash
pnpm run render-bench compare \
  target/performance/render-wasm/runs/<baseline>/run.transit \
  target/performance/render-wasm/runs/<candidate>/run.transit \
  --allow-build-differences

pnpm run render-bench compare \
  target/performance/render-wasm/runs/<baseline>/run.transit \
  target/performance/render-wasm/runs/<candidate>/run.transit \
  --cases rects/load,paths/load --allow-scene-differences
```

Merge an additional saved run into a base run:

```bash
pnpm run render-bench merge \
  target/performance/render-wasm/runs/<base>/run.transit \
  target/performance/render-wasm/runs/<additional>/run.transit \
  --output-dir target/performance/render-wasm/runs/<merged>
```

The merged record gets a new run id and directory. `merge` requires two
completed runs with matching case definitions, warmup counts, timeout policy,
memory sampling setting, analysis settings, build facts, runtime environment,
Git provenance, and quantity definitions apart from their descriptions.
It appends the additional run's measured attempts and uses the base run's
warmups. Each included preparation needs a distinct ID, so adding a run
that the base already includes fails. The command works entirely from the
two saved records.

Inspect and clean managed outputs:

```bash
pnpm run render-bench purge builds
pnpm run render-bench purge runs
pnpm run render-bench purge comparisons
pnpm run render-bench purge all
```

`purge` requires exactly one target: `builds`, `runs`, `comparisons`, or `all`.
It removes known build, standalone-run, or feature-comparison outputs and keeps
directories and unrelated files. It follows directory symlinks and can remove
matching output files from their targets, including targets outside the managed
directories. `all` removes every category. A missing, unknown or multiple target
is an argument error.

The commands write results to stdout:

- `build`: `Build <id>` and `Output <absolute path>` after build preparation
  ends.
- `run`: `Run <id>` and `Output <absolute path>` after the run ends. When a
  report is available, a `Report` heading and the formatted summary follow.
- `ab`: `Comparison <id>`, `Output <absolute path>`, and final
  `Status <status>`. A failed outcome with an empty error list also prints a
  bounded `Failures` section from the saved comparison record.
- `compare`: the comparison report.
- `merge`: `Run <id>` and `Output <absolute path>`.
- `--help` and `COMMAND --help`: usage text with that command's options and
  defaults. `purge` produces no output on success.

Each CLI command produces an outcome with an exit code, errors, log path, and
optional report text. The runner prints the final output once and returns the
numeric status.

Progress and diagnostics go to stderr. The default shows build stages, case
headings, and attempt progress. `-q` / `--quiet` shows results, warnings, and
errors. `-v` / `--verbose` also shows debug details and raw build output. Quiet
and verbose are mutually exclusive. These options apply to every command.

`--color` forces terminal colours; `--no-color` disables them. Automatic colour
uses a terminal stream when `NO_COLOR` is empty or absent and `TERM` is not
`dumb`. Colour choices apply to terminal diagnostics. Result text and file logs
use plain text. The runner reads child output as lines and normalizes their
line endings. Verbose terminal output prefixes and dims these lines; file logs
store the lines as text. Terminal errors include a limited extract from the end
of the log when available.

Files receive every log level, including debug output hidden from the console.
Each build writes `build.log`; each A/B comparison writes
`feature-comparison.log`. The default run directory is
`target/performance/render-wasm/runs/<run-id>/`, which contains `run.log`,
`run.transit`, and optional screenshots.

Exit 0 means the command completed successfully: a ready build for `build`,
every allocated attempt for `run`, a valid comparison for `compare`, a
validated merged record for `merge`, every configuration and edge for `ab`, and
a clean purge for `purge`. Exit 1 means a failed preparation, a failed attempt,
an incomplete run, an invalid selection, mismatched merge settings, an
unacknowledged comparison difference, or a harness failure. Exits 130 and 143
mean interruption by `SIGINT` and `SIGTERM` for `build`, `run` and `ab`.
Interruption uses those statuses to report aborted work. Errors writing the
command's record or log also produce diagnostics.

`--warmups` defaults to 3, `--repetitions` to 10, `--timeout-ms` (the case
deadline) to 120000, and `--startup-timeout-ms` (host and initial browser
readiness) to 30000. `build`, a run that prepares its build, and an A/B
experiment use a default `--build-timeout-ms` of 300000; a run with `--build`
uses the retained build's recorded provenance. The master seed defaults to 42
and accepts a 32-bit unsigned integer.

Memory sampling is off by default. The [memory example](#wasm-memory-snapshots)
shows how to enable it with `--memory`.

## Unit tests

Run these commands from `frontend/` inside the development container with
dependencies and Playwright Chromium and Firefox installed. The tests use the
`performance-tests` build target and the runner in
`test/performance_tests/render_wasm/runner.cljs`.

Build and run the full suite:

```bash
pnpm run test:renderer-benchmarks
```

Build once, then run the compiled tests:

```bash
pnpm run build:renderer-benchmarks:tests
node target/performance-tests/test.js
```

Focus on one namespace or one test var:

```bash
node target/performance-tests/test.js \
  --focus performance-tests.render-wasm.contracts-test

node target/performance-tests/test.js \
  --focus performance-tests.render-wasm.contracts-test/defscene-registers-metadata-and-build
```

Rebuild the test bundle after changing source or tests. `--focus` accepts one
namespace or one `namespace/test-var`. The runner exits 0 when the selected tests
pass and 1 when they fail.

## Scope and limitations

The suite records elapsed time for browser phases and for individual renderer
operations. Render-call timings end at renderer return. With `--memory`, the
suite samples WebAssembly memory after the clock stops for each completed phase
and at checkpoints the case defines.
Power, frame rate, frame drops, visual correctness, network latency, and editor
input-to-paint each require a separate measurement.

A fresh case starts a new page, module, and WebGL2 graphics context. The browser
process persists across successful cases, and module script import precedes
module timing. These startup conditions define measurements for fresh cases.

Attempts share evolving caches, so bootstrap intervals describe the observations
within a run. Repeat whole runs to assess reproducibility, and judge whether the
observed change matters for the workload.


## Repository map

```text
frontend/performance/benches/render_wasm/
├── browser/          page entry and browser bridge
├── features/         feature selection, configurations and comparison edges
├── node/
│   ├── catalog/      compiled catalog entry and retained catalog loader
│   ├── cli/          CLI entry, resolution, requests and execution lifecycle
│   │   └── commands/ per-command schemas, help and resolution
│   ├── report/       saved-record comparison and merge
│   ├── runner/       build preparation, server, browser host and run orchestration
│   └── storage/      artifacts and saved runs
├── report/           summaries, comparisons, statistics, formatting
├── runtime/          renderer commands, render drains, and camera sessions
├── scenes/           scene recipes and their cases
├── builder.cljc      scene construction
├── declarations.cljc scene and case registry, schemas, seed derivation
├── cases.cljs        case discovery and collection
├── codec.cljs        Transit round-trip validation
├── errors.cljc       failure values and diagnostics
├── snapshot.cljs     snapshot validation and upload order
├── fingerprint.cljs  digest of the starting snapshot
├── identity.cljc     build identity and bundle matching checks
├── measurement.cljs  projection of phase evidence into attempts
├── random.cljs       seeded random generators
├── result.cljs       raw run, comparison and feature-comparison records
├── README.md         this document
└── REPORTING.md      raw records, metrics, and statistics

frontend/test/performance_tests/render_wasm/
├── runner.cljs         test entry point, namespace registration, focus selection
├── *_test.cljs         tests for benchmark modules
├── test_helpers.cljs   shared scene-test helpers
└── cli_integration.js  tests for the CLI through Node

frontend/package.json          build and test commands
frontend/shadow-cljs.edn       benchmark and performance-tests build targets
frontend/src/app/render_wasm/  production renderer wrapper
render-wasm/                   Rust renderer and build
```

## Further reading

- [`REPORTING.md`](REPORTING.md) describes the record schemas, raw command
  histories, quantity metadata, and statistical calculations in detail. This
  guide is the source for the command line and the A/B workflow.
- [`render-wasm/README.md`](../../../../render-wasm/README.md) and the renderer
  source describe the Rust side.
- [`frontend/src/app/render_wasm/`](../../../src/app/render_wasm/) contains the
  production renderer orchestration whose renderer bindings and upload
  serializers the benchmark shares.
