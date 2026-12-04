import { spawnSync } from "node:child_process";
import { shadowEnvironment } from "./asset-paths.js";

const env = shadowEnvironment(process.env);
const result = spawnSync(
  "clojure",
  ["-M:dev:shadow-cljs", "release", ...process.argv.slice(2)],
  { env, stdio: "inherit" },
);
if (result.error) throw result.error;
process.exit(result.status ?? 1);
