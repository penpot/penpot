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
