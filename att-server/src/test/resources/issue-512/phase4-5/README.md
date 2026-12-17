# Issue #512 Phase 4 and Phase 5 synthetic fixture

This fixture uses synthetic values only. The normal functional target is a local
Template with a single `log` action; it does not connect to a database, message
broker, HTTP endpoint, shell Tool, deployment, or SUT.

## Phase 4 positive path

Copy `packages/payments` and `runtime/config` below a repository-local `target/`
directory, register the Package root, then exercise Validate, LOAD draft review,
submission, Job completion, report retrieval, restart recovery, and replay through
the Server API. `packages/payments/load/phase4-positive.yaml` is a one-user,
one-second functional scenario. The expected report contains one synthetic
successful iteration and no generator drops.

The `migration-4.6.2` directory is a separate Package migration input. It contains
one Legacy Excel Case, one Legacy Template, and one synthetic workbook row. It
tests the Package CLI conversion path only; it does not stand in for a populated
4.6.2 Server database upgrade. The local checkout does not yet contain the
remotely merged #516 migrator code because Git metadata sync is blocked, so no
migration command was run from this fixture.

`Issue512Phase45FixtureContractTest` validates the checked-in YAML against the
current Package, Config, Template, LOAD, and sidecar schemas and reads the
synthetic workbook through Apache POI. This is fixture-shape evidence only; it
does not claim that LOAD dispatch, migration, or packaged-WAR execution passed.

## Phase 5 soak setup

`packages/payments/load/phase5-soak.yaml` configures a closed one-user, 24-hour
synthetic run with one-second think time and failure-only evidence. It is a
fixture for the final stabilized candidate. It was not run on the current
baseline. The acceptance run must record the candidate SHA, OS/JDK, fixture
hashes, elapsed time, queue and Worker metrics, disk use, errors, report
integrity, and retained artifacts. Do not point this Package at an external SUT.
