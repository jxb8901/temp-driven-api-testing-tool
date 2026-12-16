# Synthetic fresh-start fixture for issue #503 / #512

All values in this fixture are synthetic. A future Phase 1 test should copy it
under `target/`, substitute the server-config placeholders with absolute paths
encoded by `ServerRuntimeTestSupport.yaml`, and start from a newly created,
empty data directory. Do not point it at an installed Server or existing data.

Expected behavior after the Phase 1 contract is implemented:

- startup and live Explorer/Validate reads work with the registered Package and
  Config roots when no legacy revision, closure, or managed-source store exists
  before startup;
- Explorer and Validate use the registered live roots, do not create an
  execution Job, and do not require an old source-store pointer; and
- existing authorization, path-containment, source-identity, and private
  storage checks remain in force.

This is fixture data and an expectation only. It is not wired to a test and was
not run against the current baseline: `ServerRuntime` still initializes
`SourceFileTransaction`, `JobSourceClosureStore`, and
`ManagedSourcePromotionStore`. Do not add a deliberately failing baseline test
or treat this as proof of #503 acceptance. The populated 4.6.2 migration,
non-private old-store modes, Linux/non-root startup, pending-job recovery, and
packaged WAR evidence remain separate checks.
