// Should be the same as `ROOT-NAME` and `EXPERIMENT-ROOT-NAME` in
// `/src/app/main/style.clj`.
const ROOT_NAME = "app";
const EXPERIMENT_ROOT_NAME = "exp";

// Returns the css-modules class prefix of the stylesheet in the folder
// `dir` named `name` (without extension). Core's root folder leaves
// the prefix; a Kitchen experiment's stays, so its classes can't clash
// with core's. Should be the same as `get-prefix` in
// `/src/app/main/style.clj`.
export function getScopedPrefix(dir, name) {
  const parts = dir.split("/");
  const rootIdx = parts.findLastIndex(
    (s) => s === ROOT_NAME || s === EXPERIMENT_ROOT_NAME,
  );
  const start =
    rootIdx < 0 ? 0 : parts[rootIdx] === ROOT_NAME ? rootIdx + 1 : rootIdx;
  return parts.slice(start).join("_") + "_" + name + "__";
}

// A Kitchen experiment's version of a core stylesheet: under
// `exp/<id>/overlays/`, at the path of core's from `app/`, so it
// compiles with core's class names (see `getScopedPrefix`). It applies
// while the experiment is active.
const OVERLAY_ROOT = /^exp\/[^/]+\/overlays\//;

export function isOverlayFile(path) {
  return OVERLAY_ROOT.test(path);
}

// The path of the core stylesheet an overlay at `path` stands for, or
// `path` itself for any other stylesheet
export function getOverlayCorePath(path) {
  return path.replace(OVERLAY_ROOT, "");
}

// Puts the overlays after core's stylesheets, so that an overlay's
// rules come after core's rules they replace
export function sortOverlaysLast(paths) {
  return [
    ...paths.filter((path) => !isOverlayFile(path)),
    ...paths.filter(isOverlayFile),
  ];
}
