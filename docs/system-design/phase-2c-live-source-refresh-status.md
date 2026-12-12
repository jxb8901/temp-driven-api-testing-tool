# Phase 2C live-source refresh and status

This note describes the #467 refresh and status slice, stacked on #449 PR #475 and #448 PR #472. Both are review drafts; integration and acceptance remain pending.

## Refresh behavior

Studio uses existing read-only `GET` routes. A refresh runs the selected read with a fresh internal Worker cache identity and commits the in-memory inspection-cache epoch only after that read succeeds. A rejected, unauthorized, or failed read does not invalidate the scope for other readers.

| Studio action | Read route | Scope |
| --- | --- | --- |
| **Refresh resources** | `GET /packages/{packageId}/resources?refresh=true` | The selected registered Package; refresh is accepted only on page one. |
| **Refresh Package Configuration** | `GET /packages/{packageId}/package-configuration/{view}?refresh=true` | The selected registered Package. |
| **Refresh configuration sources** | `GET /configuration/files?refresh=true` | Shared Global Config. |

The resource list refresh uses the existing bounded inspection path for that Package. The Worker receives a new internal cache identity and rebuilds the Package index on the next read, even if the filesystem watcher has not delivered its event yet. It does not enumerate other Packages or scan outside the selected source roots.

For ordinary cache hits, the Worker also checks bounded file stamps for the indexed sources and directory stamps for the already known watched roots before reusing the parsed index. The watcher is an invalidation signal, not the only freshness check; cache hits do not start a new package-wide walk.

The shared Configuration refresh is accepted only on the first unfiltered page of the existing bounded file-list route. Configuration snapshots are also reconciled against their dependency contents on every access. Directory-list pages retain their existing limits.

Explicit refreshes are not reused through a short time-to-live window: a recent observation can miss an edit when a filesystem watcher delivers its event late. Each explicit request gets a fresh Worker cache identity, and the Worker retains its existing bounded inspector set. This preserves explicit-refresh freshness but repeated refreshes can rebuild the selected index. Safe coalescing is still open; a concurrent request must not receive an older observation than its own refresh begins after an intervening source change.

The refresh request uses the same route authorization and server-resolved principal as the read it refreshes. Authenticated Package Configuration routes preserve the exact validated principal. When Server authentication is disabled, those routes use the shared `anonymous` identity; they do not provide per-user isolation. A public body cannot set the internal `inspectionCacheEpoch`. Epochs are held in memory, scoped to a Package or shared Global Config, and are not persisted. A server restart clears them along with the Worker inspection caches.

Package refresh invalidates only that Package's browser inspection projection. Shared Global Config refresh reloads the active session's inspection projections because the shared source can affect any Package. Both operations preserve the authenticated context and session epoch. Neither operation clears Job or validation history, creates a Job, publishes or imports source, creates a snapshot, or changes execution admission.

## Identity status

Inspection and configuration projections remain **Unknown** for current live-source identity. Their cache epochs, package index, manifest revision, and activation status do not provide the selected-closure digest.

RUN, DEBUG, and LOAD draft responses carry #449's selected-closure `liveSourceApproval`. Studio displays its validated logical digest and dispatchability. The digest belongs to that validation only. Explorer Debug and the in-scope RUN and LOAD flows compare identities only after a successful scoped Package refresh acknowledgement and a separate explicit validation of the same Package, Environment, target/mode, and inputs. No validation is started automatically by refresh. The comparison requires two complete, unexpired identities and matching Package, Environment, target definition, registry revision/generation, Global Config path, Server/runtime schema, and authenticated principal. The per-validation `executionFingerprint` is not compared because expiry changes for each validation. A matching source digest is **Current**; a changed source digest is **Stale**; a failed or unavailable refresh/revalidation, expired or incomplete identity, or changed selection/session remains **Unknown**. A timer changes Current/Stale back to Unknown at the earlier approval expiry. The last usable validation identity and the latest safe diagnostic are retained when revalidation is unavailable.

These UI comparisons still require integrated unchanged/changed Server-response acceptance, including Global Config and mode-only changes. They fail closed to **Unknown** when the auth context cannot be trusted. Legacy `revisionDigest`, `sourceRevision`, package-manifest revision, refresh epoch, cached result, and activation-status fields never supply current live-source identity. The handoff has `dispatchable=false`; the comparison does not authorize retained legacy Run Now actions or change Job admission. No polling, automatic revalidation, new endpoint, or dispatch is added.

## Restart limits

Edits to files inside the already configured Package and Global Config roots can be re-read through Studio while the Server remains running. Resource refresh rebuilds the selected Package index through the existing bounded inspector. Configuration snapshot access fingerprints its selected dependencies again before reuse.

The Package Registry polls the loaded Server Config every 250 ms and debounces changes for 750 ms. A change limited to the `packages:` section can install a new in-process registry snapshot. A change to deployment settings outside `packages:` is rejected with `ATT-DEPLOYMENT-POLICY-RESTART-REQUIRED`; restart or redeploy the Server to apply it. This includes changing the Server Config path, configured Global Config path, authentication or security settings, listeners, Worker settings, Java executable, classpath, or Server/Worker binaries. Refresh does not reload those settings or replace running processes.

## Verification

The local API fixture returned the same approval digest for unchanged Debug validation and new digests after selected Package bytes and Global Config bytes changed. A selected POSIX mode-only change returned `ATT-SOURCE-EXECUTION-REVISION-STALE` with no approval identity, so the live comparison remains **Unknown** in that case. A separate API test confirms a denied Environment refresh does not advance the Package epoch, while a successful read advances it once; neither path created a Job or Schedule. On this branch, the 5 live-identity component tests and focused Explorer refresh/revalidate UI test passed earlier; the UI test uses controlled API responses. Frontend typecheck and Vite build passed, and `python3 tools/verify_documentation.py` passed. The full frontend suite was not completed; a broader Maven reactor attempt separately failed the unrelated `MultiWorkloadRuntimeTest.coordinatedRunKeepsPerWorkloadSuccessCapsIndependent`. Integrated unchanged/changed UI-to-Server acceptance across RUN/LOAD, mode-only acceptance, and #448/#449 acceptance remain pending.
