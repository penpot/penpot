# Exporter testing

- READ `mem:testing` first. Tests use `cljs.test` under `exporter/test/exporter_tests/`. Add each test namespace both to the `:require` list and to `test-namespaces` in `exporter-tests.runner`.
- For a focused run, from `exporter/` compile with `pnpm run build:test`, then run `PENPOT_SECRET_KEY=test-secret-key node target/tests/test.js --focus exporter-tests.exporter-wasm-svg-test` (append `/test-var` to focus a var). Recompile after source or test changes: the direct runner executes the existing bundle. `--log-level warn` adjusts application logging.
- `pnpm run test` and `pnpm run test:quiet` default `PENPOT_SECRET_KEY=test-secret-key` when the environment says nothing; the direct `node target/tests/test.js` runner does not, so set it there. `test:quiet` rebuilds even when forwarding a focus option. For the full module checks, see `mem:scripts/ci`.
- The runner fails if Node exits before `end-run-tests`; an unresolved promise alone does not keep Node alive. PDF integration tests require `pdfunite` and `pdftotext`, and ZIP integration tests require `unzip`.
