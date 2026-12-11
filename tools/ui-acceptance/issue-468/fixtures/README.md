# Issue #468 live-source QA fixtures

This fixture corpus provides synthetic Package and Global Config trees for the
Phase 2D checks in [the acceptance matrix](../../../../docs/maintenance/phase-2d-qa.md).
It contains no production data, credentials, or usable network endpoint. The
`.example.invalid` hostnames are inert placeholders. The shell files
are digest inputs only; do not execute them.

This PR publishes the reviewable plan and fixture guide only. The fixture has
not been exercised through a combined Phase 2 packaged WAR, and no positive
approval/status runtime result is claimed. Those checks remain pending until
the Phase 1 baseline is accepted and the #448/#449/#467 candidate is integrated.
Do not merge before integrated Phase 2 acceptance.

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
| Package Manifest change | Copy `mutations/manifest-changed.yaml` over `packages/payments/package.yaml`. |
| Flow change | Copy `mutations/flow-changed.yaml` over `packages/payments/flows/phase2d/read-fixture.yaml`. |
| Template change | Copy `mutations/template-changed.yaml` over `packages/payments/templates/phase2d/template.yaml`. |
| File Expression content change | Copy `mutations/request-changed.txt` over `packages/payments/templates/phase2d/request.txt`. |
| Package Testdata change | Copy `mutations/accounts-changed.yaml` over `packages/payments/testdata/accounts.yaml`. |
| Environment-specific Testdata change | Copy `mutations/accounts-uat-changed.yaml` over `packages/payments/testdata/accounts-uat.yaml` and select UAT. |
| SIT/UAT helper change | Copy `mutations/dbhelper-sit-changed.yaml` or `mutations/dbhelper-uat-changed.yaml` over the matching file under `global-config/config/dbhelpers/`. |
| SIT/UAT SUT Metrics source change | Copy the matching `mutations/prometheus-*-changed.yaml` file over the source under `global-config/config/sut-metrics/`. |
| Config logical path change | Point the disposable Server to `global-config/config/alternate.yaml` instead of `config/config.yaml`; the file contents match. Apply the restart rule for a configured Global Config path change. |
| Executable-mode-only change | Record the mode and digest of `packages/payments/tools/phase2d-mode-only.sh`; toggle only its executable bit in the copied tree and recalculate identity. Do not invoke it. |
| Invalid source | Copy `mutations/malformed-config.yaml` over `global-config/config/config.yaml`; verify the read or validation path reports the invalid live source instead of serving a hidden fallback. Restore from the original fixture before continuing. |
| Unrelated semantic error | Copy `mutations/unrelated-invalid-flow.yaml` into an additional Flow under the copied `payments/flows/` tree, then run selected validation for the valid fixture target and full Package validation separately. |
| Concurrent edit | Use two copied versions of `request.txt` (original and changed) and a deterministic test barrier between before/after identity observations. Do not use timing sleeps or edit the source tree during an uncontrolled real execution. |

The mutations change only fixture bytes or the executable bit. They do not
invoke Helpers, SUT Metrics, Tools, or a Worker. To exercise source changes,
refresh, then revalidate through the product UI/API using the disposable
packaged-WAR environment. Do not treat copying a mutation as evidence that a
product test passed.
