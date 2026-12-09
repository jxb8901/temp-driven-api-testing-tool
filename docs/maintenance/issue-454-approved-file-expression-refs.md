# Issue #454 — Approved File Expression references

Parent architecture: #447. Stabilization base: #443–#445 / PR #446.

## Change

Inspection and admission no longer persist or transmit Java-serialized File Expression ASTs (`PortablePlan` object graphs). The new durable payload is versioned, value-free approved reference metadata:

- schema: `att-approved-file-expression-refs/v1`
- format label: `approved-refs/v1`
- fields: Engine product/build identity, deduplicated `plans` (`authoredPath`, `sourceDirectory`, `logicalPath`, `sourceFingerprint`), and inbound `references` (same identity fields plus `callSite`)

Workers reconstruct an immutable `FileExpressionSnapshot` once before LOAD by recompiling each approved reference against the verified Package tree. Steady-state evaluation still uses the registered snapshot (no per-iteration compilation or extra file reads).

## Transport and dual-read

- New Jobs write the JSON metadata bytes into the existing `file-plans.bin` archive member and record `compiledFilePlansSha256` plus additive `compiledFilePlansFormat`.
- `FileExpressionSnapshot.open` dual-reads: JSON approved refs rebuild; historical Java AST payloads still restore through the constrained legacy reader.
- Unsupported legacy classes (for example historical `[B` / `InvalidClassException`) surface as `ATT-FILE-PLAN-LEGACY-UNSUPPORTED` without broadening the allowlist.

## Diagnostics

Typed codes distinguish rebuild and admission failures, including:

| Code | Meaning |
| --- | --- |
| `ATT-FILE-PLAN-INVALID-EXPRESSION` | Approved source failed to compile |
| `ATT-FILE-PLAN-UNAPPROVED-REFERENCE` | Missing, ambiguous, or nested unapproved reference |
| `ATT-FILE-PLAN-PATH-SCOPE` | Caller/path escapes Package or is unavailable |
| `ATT-FILE-PLAN-SOURCE-INTEGRITY` | Fingerprint or resolved path mismatch |
| `ATT-FILE-PLAN-ENGINE-INCOMPATIBLE` | Engine product/build identity mismatch |
| `ATT-FILE-PLAN-METADATA-INVALID` | Metadata schema/fields invalid |
| `ATT-FILE-PLAN-MISSING` / `ATT-FILE-PLAN-RESOURCE-LIMIT` | Missing/oversized payload |
| `ATT-FILE-PLAN-LEGACY-UNSUPPORTED` | Legacy AST restore failed |
| `ATT-FILE-PLAN-IO` / `ATT-FILE-PLAN-INTERNAL` | I/O or unexpected internal failure |

Public API/Studio keep a safe summary with Package-relative path and call site when known. Protected Server/Worker logs retain the original causal chain and correlation id. Genuine stale revisions remain `ATT-SOURCE-REVISION-STALE`; generic `ATT-SERVER-SOURCE-SNAPSHOT-FAILED` is reserved for non-typed internal snapshot failures.

## Migration / rollback

- Older supported queued/scheduled/replay archives that still carry Java AST `file-plans.bin` continue to open on this binary via dual-read.
- New records are not readable by older binaries that only understand Java AST payloads; roll back by redeploying the previous Server/Worker pair and re-approving or draining new-format Jobs.
- Removal of the legacy AST reader waits until supported consumers and retention policy are inventoried (#452 / #453).

## Non-goals

Expression grammar, Tool behavior, LOAD scheduling, and user Package formats are unchanged. The urgent 4.6.x byte[] allowlist stabilization for the old format remains coordinated on PR #446 and is independent of this metadata path.
