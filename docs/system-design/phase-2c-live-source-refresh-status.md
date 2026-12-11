# Phase 2C live-source refresh and status

This note describes the #467 refresh and status slice, stacked on #449 PR #475 and #448 PR #472. Both are review drafts; integration and acceptance remain pending.

## Refresh behavior

Studio uses existing authenticated, read-only `GET` routes. A refresh changes only an in-memory inspection-cache epoch, then reloads the selected view.

| Studio action | Read route | Scope |
| --- | --- | --- |
| **Refresh resources** | `GET /packages/{packageId}/resources?refresh=true` | The selected registered Package; refresh is accepted only on page one. |
| **Refresh Package Configuration** | `GET /packages/{packageId}/package-configuration/{view}?refresh=true` | The selected registered Package. |
| **Refresh configuration sources** | `GET /configuration/files?refresh=true` | Shared Global Config. |

The resource list refresh uses the existing bounded inspection path for that Package. The Worker receives a new internal cache identity and rebuilds the Package index on the next read, even if the filesystem watcher has not delivered its event yet. It does not enumerate other Packages or scan outside the selected source roots.

The shared Configuration refresh bumps the shared cache epoch before reading the existing bounded file-list route. Configuration snapshots are also reconciled against their dependency contents on every access. Directory-list pages retain their existing limits.

The refresh request uses the same route authorization and server-resolved principal as the read it refreshes. A public body cannot set the internal `inspectionCacheEpoch`. Epochs are held in memory, scoped to a Package or shared Global Config, and are not persisted. A server restart clears them along with the Worker inspection caches.

Package refresh invalidates only that Package's browser inspection projection. Shared Global Config refresh reloads the active session's inspection projections because the shared source can affect any Package. Both operations preserve the authenticated context and session epoch. Neither operation clears Job or validation history, creates a Job, publishes or imports source, creates a snapshot, or changes execution admission.

## Identity status

Inspection and configuration projections remain **Unknown** for current live-source identity. Their cache epochs, package index, manifest revision, and activation status do not provide the selected-closure digest.

RUN, DEBUG, and LOAD draft responses carry #449's selected-closure `liveSourceApproval`. Studio displays its validated logical digest and dispatchability. The digest belongs to that validation only. In the Explorer embedded Debug flow, the UI can compare identities only after the user receives a successful scoped Package refresh acknowledgement and then explicitly validates the same target and input again. No validation is started automatically by refresh. The comparison requires two complete, unexpired identities and matching Package, Environment, target definition, registry revision/generation, Global Config path, Server/runtime schema, and authenticated principal. The per-validation `executionFingerprint` is not compared because expiry changes for each validation. A matching source digest is **Current**; a changed source digest is **Stale**; a failed or unavailable refresh/revalidation, expired or incomplete identity, or changed selection/session remains **Unknown**. The last usable validation identity and the latest safe diagnostic are retained when revalidation is unavailable.

Other RUN and LOAD validation screens continue to report **Unknown** outside their individual validation until they are wired to the same acknowledged-refresh and explicit-revalidation comparison. Legacy `revisionDigest`, `sourceRevision`, package-manifest revision, refresh epoch, cached result, and activation-status fields never supply current live-source identity. The handoff has `dispatchable=false`; the comparison does not authorize legacy Run Now or change Job admission. No polling, automatic revalidation, new endpoint, or dispatch is added.

## Restart limits

Edits to files inside the already configured Package and Global Config roots can be re-read through Studio while the Server remains running. Resource refresh rebuilds the selected Package index through the existing bounded inspector. Configuration snapshot access fingerprints its selected dependencies again before reuse.

The Package Registry polls the loaded Server Config every 250 ms and debounces changes for 750 ms. A change limited to the `packages:` section can install a new in-process registry snapshot. A change to deployment settings outside `packages:` is rejected with `ATT-DEPLOYMENT-POLICY-RESTART-REQUIRED`; restart or redeploy the Server to apply it. This includes changing the Server Config path, configured Global Config path, authentication or security settings, listeners, Worker settings, Java executable, classpath, or Server/Worker binaries. Refresh does not reload those settings or replace running processes.

## Verification

Focused UI tests exercise the Studio refresh controls, ensure they request the scoped refresh routes, and verify that only a comparable validated digest is displayed. The UI build and 60 frontend test files passed (572 tests). `InspectionRefreshIdentityTest` checks that ordinary requests keep their prior identity and explicit epochs create a distinct Worker cache identity. Selected `ServerRuntimeInspectionTest`, `ServerRuntimeQuickLoadTest`, `ApiServletIntegratedLimitsTest`, and `LiveSourceIdentityTest` cases passed with disposable fixtures; the Quick Load case verified a selected-template byte change changes the digest with no Job or Schedule created, and the Debug case verified a changed sidecar invalidates the prior draft without creating a Job. A broader legacy test selection also exposed a schema-identity mismatch in an older Quick Load fixture, and Worker execution tests were blocked by the Mac's OS-enforced sandbox probe. End-to-end UI refresh-to-approval comparison and integrated #448/#449 acceptance remain pending.
