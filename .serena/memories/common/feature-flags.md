# Config and Feature Flags

## Scope and activation

- Config flags apply to an instance; Docker deployments configure `PENPOT_FLAGS` using `enable-<name>` or `disable-<name>`. Register them in `common/src/app/common/flags.cljc`. Some config flags activate team features through the mapping in `app.common.features`.
- Registering a flag in `flags/varia` does not enable it; only `flags/default` is on without explicit configuration. Backend-only diagnostic switches with a runtime cost, such as `:gc-pause-metrics`, belong in `varia` and must be enabled explicitly so a costly listener does not start in every instance.
- `:enable-binfile-v3-compact` is on by default; `:binfile-v3-compact-zstd` and `:binfile-v1` are in `varia` and off by default. `:export-file-v3` is gone: v3 export is materialized and cannot be disabled. `flags/parse` does not validate names against `all-flags`, so stale `disable-export-file-v3` in `PENPOT_FLAGS` is an ignored no-op.
- `:file-catch-up` is on by default. `disable-file-catch-up` turns off incremental reads and the editor's reconnect handshake, not canonical revision writes, POST acknowledgements or notices. This opt-out does not restore the legacy team delta and does not make older builds compatible with new writes.
- Feature flags are team-level activators and file metadata used for compatibility checks. Register supported names and their categories in `common/src/app/common/features.cljc`; the categories are not a substitute for checking actual readers and writers.
- Team features can be sticky: once persisted on a team, disabling the global config flag does not by itself remove the team feature or undo data written under it. Check the actual propagation and explicit removal paths for the feature.
- `get-enabled-features` combines defaults with mapped config flags; disabling a config flag does not remove a feature from `default-features`. `get-team-enabled-features` combines stored team features with globally enabled no-migration features. A default alone does not migrate existing teams or files for a feature that requires migration.

## Categories and file compatibility

- Migration features require explicit team activation or migration; existing files may need a separate file migration before they can be used with the feature. Activation for newly created teams does not migrate old teams or files.
- No-migration features are intended to work without mandatory file migration and without destructive data changes; enabled features may be propagated when files are updated. This classification does not prove that an older application can read new data or that disabling the feature reverses written data.
- Frontend-only features should not change the file data structure. Runtime activation is transient, but a frontend-only feature can be stored permanently on a team; do not assume that every activation is non-sticky. Despite the comment in `features.cljc`, file creation can include frontend-only features inherited from the team or global features; file updates exclude new frontend-only features but keep any already recorded.
- Backend-only features should either be transparent to other components or have a fallback when the client lacks support. Verify the actual negotiation path: `mem:backend/file-data/reads-and-versions` documents why `fdata/objects-map` and `fdata/pointer-map` differ.
- `check-client-features!`, `check-supported-features!`, `check-file-features!`, `check-teams-compatibility!` and `check-paste-features!` enforce different directional contracts and exemptions; no-migration does not exempt every file-to-team check. A file written by a new version can be rejected by an older version because its feature is unknown, or its data can be incompatible even without a feature-mismatch error. The file version check is separate.

## Rollout and operations

- In a rolling release old and new processes may share the database: inspect migrations, new writes and feature activation for effects on processes still running the old version. File compatibility after a rollback or import is a separate question from coexistence during rollout.
- For manual instance operations see `operations/README.md`; procedures may include online steps or require a stop. For release communication and the issue-based `breaking change` label and note contract see `mem:workflow/updating-changelog`.
