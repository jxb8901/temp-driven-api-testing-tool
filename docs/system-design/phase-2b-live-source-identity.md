# Phase 2B live-source identity checkpoint

This work is based on provisional #448 commit `3d822a63803c12ce22607744809f37fbc346d0a8` in the isolated worktree. It is a local dependency only. The provisional base is seven commits beyond `origin/4.7.0` at `780a422c1a2fa3399a790aa7f3de912312cb35c5`; do not publish the branch as-is. Keep Phase 2B commits separable for replay onto actual `4.7.0` after #448 is integrated.

## Source closure and digest

The caller supplies the selected Package and Config logical-path lists produced by validation's `execution-source-closure`. The current #447 path builder combines Worker-selected source paths, resolved dependency paths (Package paths and Config helper or environment-binding paths), selected request/schedule inputs, SUT-metrics descriptors, and the configured Global Config file. This class does not discover that closure or claim completeness for arbitrary external files or services; callers must use the validated closure from the same execution.

The digest binds the Package ID (or shared-configuration namespace), configured Config logical path, source namespace, sorted selected logical paths, declared byte length, file bytes, and executable bit. It excludes absolute roots, timestamps, file keys, traversal order, registry revision, environment, runtime build, and normalized execution parameters. The exact same immutable path lists must bracket read-only semantic validation; identity binding also recomputes the selected digest and checks it against the verified observation. Each path is relative, normalized, unique, and resolved without following symlinks, including parent components. File-count, per-file, total-byte, and read-stability bounds fail closed.

## Execution identity and verifier handoff

The fingerprint binds the logical digest and exact selected path lists to trusted Package ID, registry revision and generation, configured Config logical path, selected Environment, server version and commit, Worker schema digest, canonical normalized definition digest, server-resolved principal, and expiry. Canonical JSON sorts object keys and preserves array order. The handoff exposes these identity fields and `dispatchable=false`; it omits raw execution definitions, secrets, and absolute source roots.

`verifyCaptured` rechecks expiry and recomputes the selected source digest from captured Package and Config roots, allowing the trees to be relocated while requiring the same logical Config path, selected paths, bytes, and executable bits. It is a read-only Phase 3 verifier handoff only: this change does not call it from admission, capture a Job, switch execution, add a store, publish sources, or make Phase 2 approval dispatchable through legacy admission. The identity type alone does not authenticate an approval or establish the completeness of caller-supplied selected paths.

## Compatibility and focused tests

Existing revision digest aliases and legacy readers remain untouched. Focused disposable-fixture tests cover path selection, relocation and timestamps, content and executable-mode changes, manifest/Config/helper changes, stable canonical definition encoding, runtime and trust identity binding, stale validation observations, verifier acceptance/rejection, limits, invalid paths, and leaf/parent symlinks. Run through Maven's server module entry point; no live target or production source tree is used.
