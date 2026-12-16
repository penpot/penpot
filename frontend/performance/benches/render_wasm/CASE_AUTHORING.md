# Tutorial: Adding a renderer benchmark case in 4 steps

A **scene** builds the starting shapes. Scenes are parametric: in a **case**
(basically a scene instance) we pick the scene's parameters and say what to do
and measure each time it runs.

If you already have a scene, open its file under
[`frontend/performance/benches/render_wasm/scenes/`](scenes/) and go to
[step 2](#2-declare-a-case) below. Otherwise, see #1.

## 1. Build a scene

Create `frontend/performance/benches/render_wasm/scenes/card_board.cljs`. This
board will have a header and three rows of cards. We will define cases later
where we choose the number of columns.

Every scene declares a **parameter schema** which cases must adhere to.
Here it requires `:columns` and accepts only that key from a case. The runner
also supplies a seed for the pseudo-random number generator, to make any
randomness reproducible, like for instance the generated shape IDs.

Note how we define the scene's hierarchy of shapes simply by nesting them.

```clojure
(ns benches.render-wasm.scenes.card-board
  (:require
   [app.common.geom.point :as gpt]
   [benches.render-wasm.builder :as sb]
   [benches.render-wasm.declarations :as decl]
   [benches.render-wasm.runtime.camera :as camera]
   [benches.render-wasm.runtime.modifiers :as mod]
   [benches.render-wasm.runtime.render :as render]
   [benches.render-wasm.runtime.scene :as scene]
   [benches.render-wasm.snapshot :as snapshot]))

(decl/defscene :card-board
  {:description "A board with a header and a grid of cards"
   :params-schema [:map {:closed true}
                   [:columns [:int {:min 1 :max 6}]]]}
  [params]
  (sb/scene {:seed (:seed params)
             :root {:x 0 :y 0 :width 960 :height 540}}
    (sb/frame {:x 32 :y 32 :width 736 :height 408
               :fills [{:fill-color "#e2e8f0"}]}
      (sb/rect {:x 64 :y 56 :width 224 :height 16
                :fills [{:fill-color "#334155"}]})
      (sb/group :grid {}  ;; :grid is a label for later reference
        (doseq [row (range 3)
                col (range (:columns params))]
          (let [x (+ 96 (* col 100))
                y (+ 112 (* row 84))]
            (sb/group [:card row col] {}
              (sb/rect {:x x :y y :width 84 :height 64
                        :fills [{:fill-color "#ffffff"}]})
              (sb/rect {:x (+ x 12) :y (+ y 12) :width 44 :height 8
                        :fills [{:fill-color "#334155"}]}))))))))
```

A scene is "compiled" into a **snapshot**, which holds the shapes and their
labels. Labels like the `:grid` above give cases a way to find a shape even
when the seed changes its ID.

**Important:** You must add the namespace `benches.render-wasm.scenes.card-board`
to the `:require` list in [`cases.cljs`](cases.cljs). **Also,** both Node and
the browser load that list, so we must keep the namespace and its imports usable
from Node.

### Shape IDs

Shapes and containers accept a UUID in their attributes:

```clojure
(sb/frame :board {:id board-id :x 0 :y 0 :width 200 :height 150}
  (sb/rect :tile {:id tile-id :x 20 :y 20 :width 40 :height 40}))
```

The IDs must be unique within the scene. The root uses `uuid/zero`. Supply
each ID on its shape. `:defaults` can set attributes such as position or fill.
The builder consumes the same draws with either explicit or generated IDs,
so changing one ID leaves later generated values unchanged.

A case that uses `scene/reset` rebuilds the scene with the same IDs and
hierarchy. [`large-board`](scenes/large_board.cljs) replays 5,000 rectangle IDs
in panel and swatch order. The capture comes from one run of Penpot's JavaScript
`uuid/next` at revision `4a19a6baf1`, using the system clock and entropy.
Each pair in `swatch-id-runs` gives the first UUID and the length of a run.
The low 64 bits increase by one within a run. The board and groups use the
builder's seeded IDs.

After changing `uuid/next`, run `pnpm run test:renderer-benchmarks` from
`frontend/`. The `large-board-uuid-generator-contract` test controls the clock
and entropy to check the counter, its wraparound and the start of a new
millisecond. If it fails, review whether the capture still represents the IDs
that Penpot generates. The `large-board-replays-its-swatches` test checks the
SHA-256 of the rectangle IDs in upload order, one UUID per line with a final
newline.

## 2. Declare a case

Paste the case below its scene. Cases are named with a prefix: in
`:card-board/first-render`, the part before the slash names the scene, and the
full keyword uniquely names the case.


Give each case a short `:description` so readers can tell what it measures.
Then supply the scene's `:params` and the initial camera settings in `:view`.
Here `:viewport` sets the canvas size in CSS pixels, with one drawing-buffer
pixel per CSS pixel at `:dpr 1`.

The core object in every case is the renderer **context** `rtx`, which holds the
state for one canvas.  We call a run of case an attempt
because they can fail, stall or just die if something is broken.

```clojure
;; We will reuse these options in multiple cases
(def ^:private start-options
  {:params {:columns 6}
   :view {:scale 1 :x 0 :y 0
          :viewport {:width 960 :height 540 :dpr 1}}})

(decl/defcase :card-board/first-render
  (assoc start-options
         :description "Measures the first draw after upload."
         ;; With `:context :fresh`, each case attempt uploads the scene into a new context
         :context :fresh
         ;; Measure the first draw after upload, not the upload itself
         :preparation {:render :none})
  [rtx]
  (render/to-full* rtx))
```

`rtx` is the command context. It carries the current scene and view.
Commands return a promise that resolves to the next context when the work
finishes. It is important to remember that evaluation is always delayed, since
sometimes we will need actual values within the context in commands, and those
calls will have to be `.then`'d or wrapped in some way. Howver, most of the time,
our helpers should make this unnecessary.

A case must return the last command's promise so the runner waits for it.

**Where are measurements taken?** The `*` suffix in a command records a
measurement for that call. Here `render/to-full*`renders until the renderer
signals `Full`, meaning it finished the request.

## 3. Drag, resize, then move the camera

We will now implement a more complex case with "gestures".

We now use `:context :reuse` to keep the renderer context across attempts.
Since this case changes the shapes and the camera, we use `scene/reset` after
each successful attempt to ensure a clean slate.

```clojure
(decl/defcase :card-board/drag-resize-pan-zoom
  (assoc start-options
         :description "Drags a card, resizes the grid, then pans and zooms."
         :context :reuse
         :reset scene/reset)
  [rtx]
  ;; `snapshot/ref-id` turns each label into a shape ID.
  (let [card (snapshot/ref-id (:scene rtx) [:card 0 0])
        grid (snapshot/ref-id (:scene rtx) :grid)]
    (-> rtx  ;; we thread the state through every command
        (mod/sequence :auto-commit ;; waits for and commits each step
          ;; move the first card 20 page units left and 10 up over 12 previews
          (mod/drag* card 12 -20 -10)
          (as-> current
            (let [{:keys [x y]} (get-in current [:scene :objects grid :selrect])]
              ;; scale everything by factors of 1.1 horizontally and 1.15 vertically
              ;; over 12 previews
              (mod/resize* current grid 12 1.1 1.15 (gpt/point x y)))))
        render/to-full  ;; finishes the draw __without__ recording a measurement
        (camera/pan* {:steps 12 :dx 24 :dy 16 :settle-ms 100})
        (camera/zoom* {:steps 12 :factor 1.1 :settle-ms 100}))))
```
Note how we used `:auto-commit` so each step starts with the edited geometry from
the previous step. Also, remember what we said about promises: here `as->` binds
the context after the drag so the resize can read the grid's current selrect.


### Sample WASM memory at a checkpoint

With `--memory`, the runner takes an automatic snapshot after the clock
stops for each of the three main phases, `preparation`, `main`, or `reset`.
When the preparation phase is reused, only one snapshot is taken.

You can use the `memory/sample` command to add "named checkpoints" within a case
at any point. **Note that the phase clock will include the time to take this
snapshot.**

```clojure
;; require [benches.render-wasm.runtime.memory :as memory]
(-> rtx
    (memory/sample :before-render)  ;; arbitrary tag to identify this checkpoint
    (render/to-full*)
    (memory/sample :after-render))
```

One must pass `--memory` to the runner for the command to record data (allocator
bytes in use, bytes in free allocator chunks, and the current WASM linear memory
size). Without `--memory` the command is a noop.

The run also saves the configured linear memory limit for each preparation.

We have examples in cases `:rects/load` and `:rects/pan`:

```bash
pnpm run render-bench run --filter rects/load --memory --warmups 0 --repetitions 2
pnpm run render-bench run --filter rects/pan --memory --warmups 0 --repetitions 2
```

As with other metrics, the CLI report aggregates memory usage at each checkpoint
across executions, but the run's record keeps all samples in the order they are
captured.

Finally, note that because sampling memory usage costs time, comparing timings
across runs with different memory settings requires `--allow-all-differences`.

## 4. Check the declaration and run it

From `frontend/` in the Penpot
[development container](../../../../docs/technical-guide/developer/devenv.md),
build the CLI once. Then list the cases from your checkout:

```bash
pnpm run build:renderer-benchmarks:runner
pnpm run render-bench list
```

`list` compiles the Node catalogue, the bundle that loads the scene files
and collects their cases. If a declaration fails its checks, the command
reports the error and exits with status 1. After collection succeeds, look
for `card-board` and its two cases in the tree. If the scene is missing,
check its entry in
[`cases.cljs`](cases.cljs).

To draw the scene and try its commands, install Chromium with
`pnpm exec playwright install chromium` if needed and stop other renderer
builds and watchers. Then run:

```bash
pnpm run render-bench run --filter card-board/ --warmups 0 --repetitions 2
```

The filter matches part of a case ID, so this runs both cases from the new
scene. To focus on one, use its full ID, such as `card-board/first-render`.
The two attempts let you try the gestures again after reset. In the report,
look for separate measurements for drag, resize, pan, and zoom.
