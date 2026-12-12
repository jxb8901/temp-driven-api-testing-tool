# Issue #468 live-source QA fixtures

This fixture corpus provides synthetic Package and Global Config trees for the
Phase 2D checks in [the acceptance matrix](../../../../docs/maintenance/phase-2d-qa.md).
It contains no production data, credentials, or usable network endpoint. The
`.example.invalid` hostnames are inert placeholders. The shell files
are digest inputs only; do not execute them. `templates/phase2d/debug.yaml`
provides a harmless `att-debug/v1.2` default for the selected Template; its
legacy mutation changes only the default value.

The local prep smoke described below passes, but it is not a combined Phase 2
packaged-WAR check. No positive approval/status runtime result is claimed.
Packaged UI/API, transaction-backed update, live digest/current-stale status,
SUT mock query, legacy-submit isolation, and Phase 3 verifier checks remain
pending until the Phase 1 baseline is accepted and #448/#449/#467 are
integrated. Do not merge before integrated Phase 2 acceptance.

## Prepare and validate disposable fixture pairs

From the repository root, run:

```sh
python3 -B tools/ui-acceptance/issue-468/fixtures/prepare-and-validate.py
```

The script creates independent `live` and `legacy` copies under a private
temporary directory, applies deterministic Template, File Expression, and
Debug-sidecar changes to the legacy selected-default case, and verifies the
Package manifest and Global Config hashes still match across that pair. It
also prepares a separate same-ID SUT binding pair with different inert
`.example.invalid` URLs. It checks the fixture target IDs and the mode-only
Tool script's `0755` mode, without executing that script.

It then runs the supported local `./att.sh validate --package` command against
the default and payments Packages on both selected-default sides and both
SUT-binding sides (six validation invocations). Only disposable fixture paths
and placeholder environment values are used. `VALIDATE` reads schemas and
references without executing Tools, DB/MQ business operations, Server Jobs, or
a LOAD scheduler ([validator contract](../../../../docs/guides/validate.md)).
All temporary copies are removed when the command exits. The exact output,
digests, command summary, and limitations are recorded in
[`preparation-smoke-evidence.json`](preparation-smoke-evidence.json).

The Flow and Test Case Definition fixtures use the canonical `flow.yaml` and
`testcase.yaml` file names with `.vN` Flow IDs, so Package validation discovers
them; each of the six summaries reports `cases=1`. Earlier fixture revisions
named these files `read-fixture.yaml` and `case.yaml`, which Package validation
never loaded, so their `cases=0` summaries did not exercise the Flow or Case.

The local CLI reports ATT `4.6.2`. This smoke does not exercise the packaged
WAR, the transaction-backed Package/Config update path, selected-target
execution, catalog or Preview behavior, a SUT query, API/UI refresh ordering,
approval/status, legacy submit, or dispatch. Those rows remain `NOT RUN` or
`PENDING` in the acceptance matrix. Do not count documentation verification
or local Package validation as product acceptance evidence.

## Rerun and compare the preparation smoke

The script is not wired into CI; the review checked `.github` for a call to
`prepare-and-validate.py` on 2026-12-11 UTC and found none. Before a later
comparison, run it from the intended clean checkout and preserve its stdout as
a new, dated local artifact:

```sh
python3 -B tools/ui-acceptance/issue-468/fixtures/prepare-and-validate.py > /tmp/issue-468-fixture-preparation.json
```

Compare the recorded source commit and `workingTreeCleanAtCapture`, exact ATT
version, six command exit codes and summaries, selected-target hashes, mode,
and same-ID descriptor hashes against the previous artifact. Ignore only the
timestamp. A dirty checkout must be corrected and rerun before treating its
commit as a reproducible fixture reference. The script records that it creates
only disposable copies and runs CLI `VALIDATE`; the network, endpoint, Tool,
Job, and external-service counters are explicitly marked **not measured**.
Their no-call scope is by construction of this script and the VALIDATE entry
point, not instrumented traffic evidence. For actual endpoint counts, use
receiving counters on the two disposable loopback mocks during the packaged
API/UI test.

The six committed invocations are SIT-only. A separate extended local run on
2026-12-12 is recorded in
[`extended-validation-evidence-2026-12-12.json`](extended-validation-evidence-2026-12-12.json):
payments Package validation for SIT, UAT, and the alternate Config path, plus
each documented mutation applied alone to a fresh copy. Schema-valid mutations
(Manifest, Flow, Template, File Expression, Testdata, Debug sidecar, DBHelper,
SUT Metrics descriptor) stay valid, as expected; identity change is proven by
the packaged refresh/revalidate rows, not by `VALIDATE`. The malformed Config
fails with `ATT-CFG-001`, the unrelated invalid Flow fails full Package
validation with `ATT-TPL-001`, and clearing the Tool script's executable bit
fails with `ATT-TOOL-EXEC-005`.

Current selected Flow, Template, and Tool validation takes the Package
inspector resource ID. Logical IDs return `ATT-RESOURCE-INVALID`. The
payments Flow, Template, and Tool selections pass with those resource IDs;
the same rule passes for the default Package Flow. Native Case selected
validation still returns `ATT-TC-001` on the CLI and on the packaged Server
API, and the packaged Explorer case list for this fixture is empty. Package
validation still counts the Native Case.

The payments Package includes `load/load.yaml`, `load/load.visualuser.yaml`,
`load/load.arrivalrate.yaml`, and the declared scenario
`load/phase2d-closed.yaml`. CLI discovery lists that scenario. It lists the
policy-only model files as non-executable descriptors. A packaged Server run
must copy the fixtures and rewrite the `.example.invalid` SUT URLs to
loopback HTTP mocks before startup: the Server egress policy rejects those
hosts. Server secrets are `ATT_SECRET_<secretRef>`, not the bare fixture
placeholder names. The stock WAR needs a container BASIC security constraint
before Tomcat authenticates a Servlet Principal. These deployment notes are
recorded in
[`packaged-api-evidence-2026-12-12.json`](packaged-api-evidence-2026-12-12.json).
They are not matrix PASS results.

Do not extrapolate coverage beyond the recorded invocations. The final
paired comparison still requires the explicitly accepted Phase 1 baseline and
the exact integrated Phase 2 candidate.

## Copy isolated fixture trees

Use a new, private temporary directory for every baseline/candidate run. Copy
`live-source/packages/default`, `live-source/packages/payments`,
and `live-source/global-config` to locations reserved for that run.
Register those copied roots in the disposable Server configuration with
Package IDs `default` and `payments`, and configure the copied
`global-config` as Global Config. Keep the Server DB, source roots, WAR
checkout, evidence output, and Tomcat installation in separate paths. Never
point a fixture run at a user's real Package or Global Config root.

Copy the same fixture bytes and file modes independently for both sides of a
comparison. The baseline is the exact accepted Phase 1 integrated commit; the
candidate is the final integrated Phase 2 candidate. The current source branch
is only the `4.7.0` preparation base, so do not run the full comparison
from it.

The `default` Package is intentionally small. The `payments`
Package adds a Package-owned SUT Metrics source/profile. Global Config supplies
distinct SIT and UAT DBHelper and Prometheus descriptors. Both Package trees
include a synthetic Flow, Template, Test Case Definition, Testdata, a File
Expression, and a command Tool whose script is only a digest/mode input.

## Apply deterministic mutations

Apply each mutation only inside a fresh copied fixture tree, then use the
normal Studio read, refresh, or validation entry point under test:

| Scenario | Copy or edit inside the disposable tree |
| --- | --- |
| Same-manifest/config live vs legacy selected-default divergence | Use `payments` on independent `live`/`legacy` copies. Keep `package.yaml` and the Global Config `config.yaml` byte-identical; change the legacy Template, File Expression request, and `templates/phase2d/debug.yaml` default. First use the prep smoke to verify the pair shape; the final matrix case requires the supported transaction-backed Server setup and compares the actual live observation/digest with legacy state. |
| Same-ID SUT binding context | In a separate copy pair, retain `phase2d-prometheus` and use the live and legacy binding descriptors with different inert URLs. For the final UI Test-action check, replace only those URLs with separate loopback mock bindings in the isolated test environment; never call `.example.invalid` or a real service. |
| Debug selected-default change | Copy `mutations/debug-sidecar-legacy.yaml` over `packages/payments/templates/phase2d/debug.yaml`; confirm the schema remains `att-debug/v1.2`. This mutation is only a fixture input; it does not start Debug. |
| Package Manifest change | Copy `mutations/manifest-changed.yaml` over `packages/payments/package.yaml`. |
| Flow change | Copy `mutations/flow-changed.yaml` over `packages/payments/flows/phase2d/flow.yaml`. |
| Template change | Copy `mutations/template-changed.yaml` over `packages/payments/templates/phase2d/template.yaml`. |
| File Expression content change | Copy `mutations/request-changed.txt` over `packages/payments/templates/phase2d/request.txt`. |
| Package Testdata change | Copy `mutations/accounts-changed.yaml` over `packages/payments/testdata/accounts.yaml`. |
| Environment-specific Testdata change | Copy `mutations/accounts-uat-changed.yaml` over `packages/payments/testdata/accounts-uat.yaml` and select UAT. |
| SIT/UAT helper change | Copy `mutations/dbhelper-sit-changed.yaml` or `mutations/dbhelper-uat-changed.yaml` over the matching file under `global-config/config/dbhelpers/`. |
| SIT/UAT SUT Metrics source change | Copy the matching `mutations/prometheus-*-changed.yaml` file over the source under `global-config/config/sut-metrics/`. |
| Config logical path change | Point the disposable Server to `global-config/config/alternate.yaml` instead of `config/config.yaml`; the file contents match. Apply the restart rule for a configured Global Config path change. |
| Executable-mode-only change | Record the mode and digest of `packages/payments/tools/phase2d-mode-only.sh`; toggle only its executable bit in the copied tree and recalculate identity. Do not invoke it. |
| Invalid source | Copy `mutations/malformed-config.yaml` over `global-config/config/config.yaml`; verify the read or validation path reports the invalid live source instead of serving a hidden fallback. Restore from the original fixture before continuing. |
| Unrelated semantic error | Copy `mutations/unrelated-invalid-flow.yaml` to `packages/payments/flows/phase2d-unrelated/flow.yaml` in the copied tree (Package discovery loads only `flow.yaml` files), then run selected validation for the valid fixture target and full Package validation separately. |
| Concurrent edit | Use two copied versions of `request.txt` (original and changed) and a deterministic test barrier between before/after identity observations. Do not use timing sleeps or edit the source tree during an uncontrolled real execution. |

The mutations change only fixture bytes or the executable bit. They do not
invoke Helpers, SUT Metrics, Tools, or a Worker. To exercise source changes,
refresh, then revalidate through the product UI/API using the disposable
packaged-WAR environment. Do not treat copying a mutation as evidence that a
product test passed.
