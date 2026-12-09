# Releasing the Plugins Libs and the MCP

Two npm releases, in this order: the plugins libs (`@penpot/plugin-types`, `@penpot/plugin-styles`, `@penpot/plugins-runtime`, one shared version), then `@penpot/mcp`, whose plugin package depends on the published libs. Publishing is done by a maintainer with `@penpot` scope rights; the agent prepares files and verifies, never publishes.

## Plugins libs

- From `plugins/`: `pnpm run release --version <X.Y.Z>` is a dry run (`--dryRun` defaults to true); add `--dryRun=false` for the real one. `pnpm run` passes the flags through; do not put `--` before them (yargs stops parsing there). The flag is `--version`, not `--release`.
- The real run writes the three `package.json` versions (and `plugins-runtime`'s `^X.Y.Z` dep on plugin-types) before building and publishing to tag `latest`. If a publish fails midway, the versions are already bumped: publish the rest by hand from `plugins/dist/<pkg>` with `pnpm publish --tag latest --access public --no-git-checks`.
- The script does not touch `apps/composable-test-suite/package.json`, which pins plugin-styles and plugin-types to an exact version. Bump it to the new version; otherwise pnpm stops linking the workspace libs for that app and resolves the old version from the registry (visible as new `@penpot/plugin-*@<old>` entries in `plugins/pnpm-lock.yaml`). After the bump, `pnpm install` in `plugins/` must change only version specifiers in the lock.
- `plugins/CHANGELOG.md`: turn `## X.Y.Z (Unreleased)` into `## X.Y.Z (<YYYY-MM-DD>)`. This file is hand-maintained (unlike root `CHANGES.md`).

## MCP

- `mcp/packages/plugin/package.json`: pin both `@penpot/plugin-styles` and `@penpot/plugin-types` to the just-published version, and replace their `minimumReleaseAgeExclude` entries in `mcp/pnpm-workspace.yaml` (a fresh release is younger than the age limit, so install refuses it otherwise). Then `pnpm install` in `mcp/`.
- Never ship a `link:` to `plugins/libs/*`: the tarball has no `plugins/` folder, install leaves a dangling link and the bootstrap build fails with `TS2688: Cannot find type definition file for 'plugin-types'` (verified). The dependency only type-checks the MCP plugin's own source; the agent's API knowledge comes from `api_types.yml` and the runtime API from Penpot. If the plugin needs unreleased types, link temporarily and re-pin before the release.
- `pnpm run build:types` regenerates `packages/server/data/api_types.yml` from the repo typedoc (needs `caddy` and `pixi`; it runs `rm -rf node_modules` + `pnpm install` in `plugins/`). Its exit status is 0 even when the generator fails: read the `[1]` lines for `Writing API type information`. A pixi env under `mcp/types-generator/.pixi/envs/default` built in the devenv container (`/home/penpot/...`) refuses to run on the host ("environment directory has moved"); delete that dir and pixi recreates it from `pixi.lock`.
- Feature PRs usually regenerate `api_types.yml` and update `initial_instructions.md` as they land, so the release diff is small. Still review `initial_instructions.md` against the libs changelog section of the release (behavior changes, nullable returns, new methods) — it is the agent's system prompt.
- Version: major.minor must equal the Penpot version the MCP targets (the plugin warns on mismatch; patch is free). `bash scripts/set-version` derives it from `git describe` (`2.20.0-RC5-8-g…` → `2.20.0-rc.5.8`); for a stable release before its tag exists, set it with `npm pkg set version=X.Y.Z`.
- Then `pnpm run build`, `pnpm run test`, `pnpm run fmt:check`, and `bash scripts/pack` → `penpot-mcp-<version>.tgz` (do not commit it).

## Smoke test and npm behavior

- Test the tarball as users get it: `npm install --prefix <empty dir> <abs path>.tgz`, then `node <dir>/node_modules/@penpot/mcp/bin/mcp-local.js`; success = servers listening on 4400/4401/4402. The process does not exit; stop it.
- `npx <path>.tgz` executes the path ("Permission denied"); `npx --package=<tgz> penpot-mcp` fails inside the launcher because its own `npx pnpm@…` inherits the `--package` config.
- The launcher copies the package once per version to `~/.cache/penpot-mcp/<version>` and reuses it; delete that dir after a local test so a later real install is not shadowed.
- `npx @penpot/mcp@<exact version>` run from inside `mcp/` resolves to the local project (same name and version), finds no bin in its own `node_modules/.bin` and fails with `penpot-mcp: command not found`. Test from another directory; a dist-tag spec (`@next`) is not affected.
- `npm publish` without `--tag` uses `latest`; prerelease versions require an explicit `--tag` (e.g. `next`). The README tells users `npx @penpot/mcp@latest`, so a stable release must end on `latest` (`npm dist-tag add @penpot/mcp@X.Y.Z latest` if it went elsewhere). Remove stale tags with `npm dist-tag rm <pkg> <tag>`.
- A new version can take minutes to show in `npm view` after publish (npm reports it as validating); `ETARGET`/`E404` in that window is not a failed publish.
- `npm unpublish <pkg>@<version>` works within 72 h, but the number can never be published again; prefer `npm deprecate` plus moving the dist-tag when the version is only misleading.
- `npm warn Unknown user config "link-workspace-packages"` comes from a pnpm key in the developer's `~/.npmrc`; harmless.
