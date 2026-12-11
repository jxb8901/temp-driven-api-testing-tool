# Phase 2C live-source refresh and status

This note describes the local #467 refresh and status slice. It builds on the provisional #448/#449 contracts in [the Phase 2B identity checkpoint](phase-2b-live-source-identity.md). The accepted `4.7.0` upstream base is still pending, so this branch is not ready to publish.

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

The current source identity is **Unknown** until a current live-source digest is available from a wired verifier route. Validation status uses only explicit 64-character SHA-256 fields named `currentSourceDigest` and `validatedSourceDigest`:

- **Current**: both fields are present and match.
- **Stale**: both fields are present and differ.
- **Unknown**: either field is unavailable or invalid.

Legacy `revisionDigest`, `sourceRevision`, package-manifest revision, and activation-status fields do not supply the current live-source identity. The admin-only legacy activation panel remains separate and labels its data as legacy. Prior validation records remain available as history.

The #449 selected-path verifier remains a read-only handoff with `dispatchable=false`; it is not wired to an approval route. This slice does not invent a digest from older state, add approval dispatch, or change unrelated legacy consumers.

## Restart limits

Edits to files inside the already configured Package and Global Config roots can be re-read through Studio while the Server remains running. Resource refresh rebuilds the selected Package index through the existing bounded inspector. Configuration snapshot access fingerprints its selected dependencies again before reuse.

The Package Registry polls the loaded Server Config every 250 ms and debounces changes for 750 ms. A change limited to the `packages:` section can install a new in-process registry snapshot. A change to deployment settings outside `packages:` is rejected with `ATT-DEPLOYMENT-POLICY-RESTART-REQUIRED`; restart or redeploy the Server to apply it. This includes changing the Server Config path, configured Global Config path, authentication or security settings, listeners, Worker settings, Java executable, classpath, or Server/Worker binaries. Refresh does not reload those settings or replace running processes.

## Verification

Focused UI tests exercise the Studio refresh controls and ensure they request the scoped refresh routes. `InspectionRefreshIdentityTest` checks that ordinary requests keep their prior identity and explicit epochs create a distinct Worker cache identity. `ServerRuntimeInspectionTest` exercises the authenticated, Package-scoped refresh contract with disposable fixtures.
