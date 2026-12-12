<!-- att-doc-status: current release=4.6.2 status=current legacy-code-line=4.3.1 -->

# Package inspection APIs

## Trusted registry and source scope

The Server loads Package roots only from the selected deployment-controlled `att-server.yaml` `packages.entries` mapping. It polls for in-place edits and atomic replacements while Tomcat serves requests. Each candidate mapping is validated as a whole against canonical existing directories and `packages.allowedRoots`; invalid or unstable candidates keep the last-known-good registry. Changes to settings outside `packages` are reported as restart-required and are not partially applied. Unregistered directories never appear as Packages.

```http
GET /api/v1/registry
GET /api/v1/packages/payments/scope
```

`GET /registry` returns `att-package-registry/v1`: a content-addressable `revision`, monotonic `generation`, reload timestamps, `Ready` or `Invalid` status, sanitized diagnostic, and explicitly registered logical package IDs with `Registered`, `Warming`, or `Ready` states. It does not expose filesystem paths. `GET /packages/{packageId}/scope` returns `att-source-scope/v1` with distinct registry, Package source, Package Manifest, Central Runtime Config source, active effective Config, execution, and embedded Engine schema revision identities, plus safe environment/version metadata. `packageSourceRevision` tracks Package-owned content; `executionRevisionDigest` binds execution comparisons to the selected Engine/schema, effective Config, and Environment. Change Set `baseSourceRevision` is a separate aggregate optimistic-concurrency fence and must not be substituted for either identity. The versioned Source Management `RevisionSet` exposes typed `packageSourceRevision` and `executionRevisionDigest` identities; `businessSource` remains a compatibility alias for Package source. It is read-only; the API does not accept source roots from clients. Drafts and approvals created against a prior registry revision are rejected after a registry change. Accepted Jobs retain their already-approved package root and inputs.

## Package resource inspection

Use the public read-only endpoints with the identity resolved by the Server: a Servlet Principal in authenticated mode or the shared `anonymous` identity in anonymous mode. `kind` is `case`, `template`, `flow`, or `tool`; `resourceId` is the opaque package-scoped ID returned by the list endpoint. The list `query` matches logical IDs, names, descriptions, and tags. Omit `type`, `query`, or `limit` to use the defaults. A continuation cursor is valid only for the same package, identity, type, and query.

```http
GET /api/v1/packages/payments/resources?type=case&query=refund&limit=50
```

The response includes safe summaries, a total count, and an opaque `nextCursor` when another page exists:

```json
{
  "items": [{
    "resourceId": "case.<opaque>",
    "type": "case",
    "logicalId": "PAYMENT.REFUND01",
    "name": "Refund request",
    "state": "ready",
    "sourceAvailable": false,
    "provenance": {"suite": "testcase/payments.xlsx", "groupId": "PAYMENT", "sheet": "Cases", "rowNumber": 12},
    "references": [{"type": "template", "logicalId": "PAYMENT.refund", "resourceId": "template.<opaque>", "resolution": "resolved"}],
    "referencedBy": [],
    "diagnostics": []
  }],
  "total": 1,
  "nextCursor": null,
  "diagnostics": [],
  "requestId": "..."
}
```

Read one resource's parsed definition and relationships, then request its safe source projection separately:

```http
GET /api/v1/packages/payments/resources/template/{resourceId}
GET /api/v1/packages/payments/resources/template/{resourceId}/source
GET /api/v1/packages/payments/resources/template/{resourceId}/source-file?referenceId=<opaque>
```

The detail response contains `resource`, `definition`, `diagnostics`, and `requestId`. The Template/Flow YAML source response contains `resource`, `available`, `format`, `text`, `redacted`, `fileReferences`, `fileReferencesTruncated`, `fileReferencesUnavailable`, and `requestId`. Each eligible `fileReferences` item contains a package-relative `logicalPath` and opaque `referenceId`; pass that ID to `source-file` to read the bounded text after the Server repeats canonical containment and visibility checks. `fileReferencesUnavailable` is `true` when one or more literal locators could not be safely verified; it does not expose the authored path or file contents. Source-file responses include `logicalPath`, sanitized `text`, and a `redacted` flag. The route uses the same configured identity and authorization mode as other inspection endpoints; anonymous mode remains subject to its independent inspection feature gate. Never construct a filesystem URL from a logical path. For unavailable source, `available` is `false`, `reason` is stable, and no partial text is returned. References with no matching resource have `resolution: "unresolved"` and a stable resource diagnostic.

Invalid list parameters return `400`; unknown packages/resources return the same `404` shape. Stale cursors return `409`, oversized responses `413`, a full inspection queue `503`, and an inspector timeout `504`. Error responses use the existing `error.code`, `error.summary`, and `requestId` envelope; they do not include physical paths or parser exception messages.

## Package configuration inspection

Configuration inspection uses the same bounded inspection Worker as package resources. These read-only endpoints use the resolved authenticated or anonymous identity:

```http
GET /api/v1/configuration/declared
GET /api/v1/configuration/effective?environment=SIT
GET /api/v1/configuration/compare?left=SIT&right=UAT&section=dbhelpers
GET /api/v1/configuration/files?path=config&limit=100
GET /api/v1/configuration/source?path=config/config.yaml
GET /api/v1/packages/payments/configuration?view=declared
GET /api/v1/packages/payments/configuration/effective?environment=SIT
GET /api/v1/packages/payments/configuration/effective?environment=SIT&section=dbhelpers&offset=0&limit=50
GET /api/v1/packages/payments/configuration/effective?environment=SIT&section=dbhelpers&includeAllFields=true
GET /api/v1/packages/payments/configuration/compare?left=SIT&right=UAT&section=dbhelpers
GET /api/v1/packages/payments/configuration/compare?left=SIT&right=UAT&section=dbhelpers&includeInherited=true&offset=0&limit=50
GET /api/v1/packages/payments/configuration/compare?left=SIT&right=UAT&section=dbhelpers&includeAllFields=true
GET /api/v1/packages/payments/configuration/source?path=templates%2Fpayment%2Fpayload%2Frequest.xml&origin=flows%2Fpayment.yaml
GET /api/v1/packages/payments/configuration/testdata/accounts/records?environment=SIT&offset=0&limit=50
GET /api/v1/packages/payments/configuration/testdata/generatedAccounts/records?environment=SIT&offset=0&limit=50&previewGenerated=true
```

The declared view returns the schema version, safe global fields, configured profiles, and for each configuration section its declared or absent state, entry count, and profile inheritance or replacement state. It does not return helper field values. Effective views use `FrameworkConfigLoader` to select the environment and return safe helper, Tool, and Testdata descriptor metadata. Omit `environment` to inspect a root-only package or use the configured default. The first effective response returns section counts; request a section by its ID (`dbhelpers`, `mqhelpers`, `sshhelpers`, `httphelpers`, `tools`, or `testdata`) to read its entries. Effective section and comparison field responses accept `offset` and `limit` (1–100; default 50) and return `total` and `nextOffset` for paging. Inspection never connects to DB, MQ, HTTP, or SSH services and never returns unrestricted configuration YAML. Testdata records are available only through the bounded, configured-descriptor preview endpoint below.

```http
GET /api/v1/packages/payments/configuration/testdata/{descriptorId}/records?environment=SIT&offset=0&limit=50
```

The descriptor must be configured for the selected environment. Records are paged (1–100 per response); credentials, authentication material, and classified personal-data fields are always masked, including in anonymous mode. Ordinary values remain visible by default. When `redaction.enabled` is true, the configured sensitive paths and field patterns are masked as well. The masking switch cannot authorize disclosure of protected values. Unknown or unconfigured descriptors return `404`.

Comparison requires a section ID returned by the declared or effective view. The Server verifies that ID, filters both profiles to that section, and only then paginates. By default, it compares profile-sourced values; `includeInherited=true` also includes inherited and global values with their origins. `includeAllFields=true` adds otherwise-omitted non-secret DB properties and evidence fields, and requires active `SYSTEM_SETTINGS_WRITE` (ADMIN). These responses are not cached and are audited. This prevents unrelated sections from leaking into later pages. A sensitive field is returned as `state: "hidden"` with `change: "hidden"`; the response does not reveal whether its value is equal or different. Absolute local paths, credentials, server-owned secrets, and unrestricted descriptor content are not returned. Non-credential URLs and MQ host/port values can be visible in Effective/Compare when masking is disabled; HTTP header maps and SSH host/user/port/identity-file values remain protected in every view. Enabling masking also hides configured operational paths and fields.

The `source` endpoint resolves eligible package-local text references against their origin under `safe-package-files`; `allowlist-only` requires the existing exact package-relative `server.inspection.safeTextSources` entries. A linked request must include the opaque Server-issued `referenceId` returned by its authorized parent source; caller-supplied path and origin are insufficient. External scripts are available only through their exact canonical per-package allowlist under a configured external root, and their absolute paths are never returned. This remains a bounded source endpoint, not an arbitrary file browser. Testdata record previews require an effective descriptor ID. Literal records are paged with `limit` from 1 to 100 (the UI requests 50 at a time). Generated descriptors return `state: "preview-required"` and no records unless `previewGenerated=true` is explicitly requested. The same inspection identity, redaction policy, worker, source-size, response-size, queue, and timeout limits apply.

Configuration responses include `view`, `state`, `schemaVersion` when available, and `diagnostics`. Paged responses also include `section`, `offset`, `limit`, `total`, and `nextOffset`. An invalid configuration returns HTTP 200 with `state: "invalid"` and a stable diagnostic; malformed profile parameters return `400`. Unknown packages return `404`, oversized responses return `413`, a full inspection queue returns `503`, and an inspector timeout returns `504`. The same response-size, queue, and timeout limits used by resource inspection apply.

## Phase 2A live-source read contract

Package resource discovery, Explorer details and source, LOAD catalog inspection, Package and Shared Configuration views, Testdata previews, standalone Validate, and read-only SUT Metrics catalogs resolve the registered Package root and configured Global Config path for each operation. The Server binds a request to the Package ID and canonical registered root, Package Registry revision and generation, configured Config root and file, selected Environment, and runtime/schema identity. Callers cannot provide filesystem roots. The inspection Worker rechecks this binding before and after a read; a changed registry binding or configured path fails the operation instead of retargeting it.

These read paths use the current on-disk source and do not import it into a persistent revision, switch a revision pointer, or create a per-read archive. An edit under the same registered Package root or configured Config path is visible on the next read. Cursors and UI cache entries remain tied to the content digest; refresh the view when a cursor is rejected as stale. Missing or invalid live content returns a safe diagnostic and does not fall back to an older revision.

Package registrations are canonicalized with `toRealPath` when the Server loads the trusted registry. A configured Package path reached through a symlinked parent alias is therefore stored and checked as its canonical path; the live-source containment and equality checks remain in force. If the registered path or its symlink mapping changes after startup, the request fails closed and requires a registry reload or restart.

The Runtime-level SUT Metrics catalog routes (`GET /sut-metrics/{sources,profiles,metric-sources,groups}`), profile preview, and ADMIN-only connection test each derive the selected Environment and catalog from one bounded read and parse of the configured Global Config. Their `sourceContext` includes `globalConfigSha256`, the SHA-256 of those exact Config bytes; the Server checks the trusted path and digest before using the observation and checks it again before returning the response. The connection-test route completes ADMIN authorization and binding checks before contacting the configured source. If the Config changes during the operation, the Server returns `409 ATT-SUT-METRICS-SOURCE-CHANGED`; retry against the refreshed view. The digest is a read fence for this observation, not an execution revision or approval identity.

These responses identify their source with `sourceContext.sourceRole: "LIVE"` and report the migration handoff in `sourceContext.migrationHandoff`. Each scope is `MATCHED`, `DIVERGED`, or `UNVERIFIED`; the aggregate is `RECONCILIATION_REQUIRED` if any scope is not matched. `executionCutover.state` remains `BLOCKED_PENDING_PHASE_3` and `liveApprovalDispatchEnabled` is always `false` in this phase. A missing legacy pointer is reported as `UNVERIFIED`; a live read does not recreate it. The live catalog's `configuration` object reports `origin`, `state: "LIVE"`, and whether definitions are configured. It does not carry the former process-level last-known-good revision diagnostics (`revision`, `diagnosticCode`, `field`, or `message`); consult the existing activation/status response for publication or activation diagnostics. Absence of those fields does not assert that legacy execution has reconciled to the live source.

Startup journal recovery preserves existing Package revision pointers and does not import a changed configured Package mirror. When the live Package differs from its retained legacy active revision, the Server emits an `ATT live-source migration conflict` warning containing only the Package ID; operators must reconcile this divergence before execution cutover. External Central Config drift remains visible through the existing activation status and does not move its active pointer. New read-only paths do not change legacy admission: legacy execution may still pin its selected source on demand, accepted Jobs retain their captured inputs, and existing Schedule and historical readers keep their prior source policy. Phase 3 owns the execution cutover, and Phase 5 owns full migration tooling.

## Retired source authoring routes

Phase 1 of [#463](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/463) retires online authoring under the existing `/api/v1` namespace. For recognized retired routes, the Server checks authentication, role and applicable request verification before returning HTTP `410 Gone` with error code `ATT-SOURCE-AUTHORING-RETIRED`, a request ID, and `Cache-Control: private, no-store`. Missing identity and denied roles continue through the normal authentication and authorization handling. A recognized retired route stays retired for every HTTP method. Clients should stop calling it when they receive `410`.

| Former method and route, relative to `/api/v1` | Previous access | Retained interface or workflow |
| --- | --- | --- |
| GET `/packages/{id}/authoring-source` (Manifest, Case, Template, Flow, Tool/Group, File expressions, LOAD and Testdata, including native Testcase content) | Authenticated Package owner or assigned USER editor. Individual source kinds also had allowlists. | Resource list, detail, Source, Dependencies and bounded source-file projections. Use the LOAD catalog and configured Testdata record preview. |
| POST `/packages/{id}/native-testcase-preview` | Authenticated Package owner or assigned USER editor | Canonical read-only validation via `POST /validation`. |
| POST `/packages/{id}/change-sets`, `/{draftId}/{validate,review,publish,discard,generate-snapshot}` and `/import` beneath it | Authenticated Package owner or assigned USER editor | Edit in the external Git/IDE/CI/CD workflow. ZIP import staged a browser Change Set. Use the CLI `snapshot` command for canonical Testcase XML normalization. |
| GET `/packages/{id}/source-history` and `/diff`, POST `/restore` beneath it | Package owner or assigned USER editor. Other authenticated Package operators could read summaries. | Use external version control and protected backups. |
| GET `/packages/{id}/package-configuration/history` and `/drafts/{draftId}/source`, POST `/drafts`, `/drafts/{draftId}/{validate,review,publish,discard}` and `/rollback` beneath `/package-configuration` | Authenticated Package owner or assigned USER editor | GET `/packages/{id}/package-configuration` with optional `/declared`, `/effective`, `/compare`, or `/source` for safe Manifest inspection. |
| GET `/packages/{id}/sut-metrics/resource`, POST `/packages/{id}/sut-metrics/drafts` and `/drafts/{draftId}/{validate,review,publish,discard}` beneath `/sut-metrics` | Authenticated Package owner or assigned USER editor | GET `/packages/{id}/sut-metrics/catalog` for policy-filtered metadata. |
| POST `/admin/sut-metrics/{sources,profiles,metric-sources,groups}` and DELETE `/admin/sut-metrics/{collection}/{id}` | ADMIN. These compatibility write routes already rejected changes to the Runtime Config-backed catalog. | Existing SUT Metrics listings, configured-source connection test, and profile preview. |
| GET `/configuration/authoring-source`, `/configuration/source-history` and `/configuration/source-history/diff` | `SYSTEM_SETTINGS_WRITE` | Safe Shared Configuration inspection. |
| POST `/configuration/change-sets`, `/configuration/change-sets/{draftId}/{validate,review,publish,discard}` and `/configuration/source-history/restore`, GET `/configuration/change-sets/{draftId}/impact` | `SYSTEM_SETTINGS_WRITE` | Safe Shared Configuration inspection and existing protected `GET /configuration/activation-status`. |

`GET /auth/capabilities` adds `capabilities.sourceEditing: false`. Package metadata continues to include `canEditPackageContent: false`, and file inventory, Manifest and Package SUT Metrics catalog responses include `canEdit: false`. The existing `operate`, `accountManage`, `systemSettingsWrite`, and `configurationAdmin` fields retain their operational meanings. These fields and the `410` response let clients detect retirement independently of the product version.

The legacy boolean settings `server.centralConfigurationEditingEnabled` and `server.packageConfiguration.sourceEditingEnabled` still parse during upgrade and produce a startup warning when present. The first still gates the legacy Central Config publisher scope internally; the second still gates legacy Package publisher code and eligible historical manual RUN source-workbook artifacts. Neither value can re-enable a retired route or browser authoring. `GET /configuration/activation-status` remains a protected legacy status response; Studio still reads it for compatibility, and it reports legacy Runtime Config activation rather than registered live-source identity.

Retained historical Job replay uses the normal operational Job API authorization. An authenticated active USER operator can read and replay a safely retained Job regardless of its submitter, `sourceEditingEnabled`, or Package editor assignments; callers without operational access are denied. Replay-draft creation still applies its requested source policy and current validation, and each resulting draft remains bound to the principal that created it. Replay access does not grant access to a private source workbook. For eligible current and historical manual RUN artifacts, `server.packageConfiguration.sourceEditingEnabled` must be `true` for the legacy publisher to include the workbook. Publication uses the recorded authenticated, non-anonymous manual-run identity and current Package owner/editor policy; scheduled Jobs are excluded. In local-auth mode the publisher checks that the original principal is still an active local USER. In container-auth mode the original USER role was checked on the submitting request; the background publisher rechecks current Package editor policy but cannot recheck that live role after the request ends. Reading an existing workbook is a separate check: the flag must still be `true`, and the CURRENT requester must pass that request's active USER check and currently own the Package or appear in its trusted `editors` list. A later loss of access by the original submitter blocks that user's reads but does not prevent another currently authorized editor from reading the artifact. A disabled flag or unauthorized requester prevents source-workbook exposure; ordinary Job artifacts retain their existing access policy. Keep the legacy keys and editor assignments in use; do not remove them solely because of the deprecation warning.

## External deployment during Phase 1

Trusted registry edits still register Package roots under the configured allowed roots. Phase 1 still uses persistent runtime revisions and Job source capture. A Package whose active revision has no publication transaction can pick up configured-directory changes through the existing source refresh. A previously transaction-backed Package continues to use its published revision. Central Runtime Config can report drift and pause new admission after a configured-file change. An out-of-band copy or restart does not activate changed Central Config. There is no general supported external update path for those two cases during Phase 1. This blocks production release until the live-source and capture transition in Phase 2/3.

Online Change Sets and Manifest drafts were held in Server memory and had a bounded lifetime. Preserve candidate edits separately in the operator's controlled Git working tree before upgrade if they are still needed. The new responses do not access existing draft state. Keep protected backups of configured sources, the Server data directory (including the DB, `package-source-history`, `source-transactions` and `job-source-closures`) and the revision stores adjacent to configured sources. Compare the configured copies with the active published revisions during migration planning. Keep existing active Job and historical artifact data with their authorization and retention rules.

The retired handlers called `ChangeSetPublisher` or `PackageManifestPublisher`, or requested editor-only content through the Worker. The Server still initializes the legacy publishers where runtime services share lifecycle, validation, history, or authorization code. `SourceRevisionStore`, `JobSourceClosureStore`, accepted Job and Schedule pins, runtime validators and Worker execution retain their current responsibilities. Execution drafts, saved scenarios, Schedules, Job operations, protected non-source settings and standalone validation continue through their existing endpoints.
