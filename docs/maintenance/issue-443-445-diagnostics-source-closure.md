# Issues 443–445: diagnostics and execution source closure

This note records the implementation boundaries for protected diagnostics (#443), Windows Case locations (#444), and selected execution source snapshots (#445).

## Protected diagnostics

Server admission failures carry the HTTP request ID and a bounded stage name into protected Server logs. Source snapshot admission maps stale approved revisions to a conflict, metadata size-limit failures to HTTP 413, typed File Expression plan failures to stable `ATT-FILE-PLAN-*` codes (#454), and other internal capture or restore failures to HTTP 500. The mapped public failure keeps a safe summary and the original cause for protected logging. Source capture and snapshot verification finish before the Job is handed to the worker queue.

Worker source-operation errors retain their bounded cause and suppressed cleanup trace for Server-side protected logging. Debug and LOAD runtime failures preserve their primary cause; cleanup or evidence failures are attached as suppressed exceptions and logged with run, iteration, request, or source-lease owner correlation where available. Log text passes through secret protection, and Engine paths are rendered relative to the Package root when that root is available.

Checkpoint write failures remain non-fatal to the running LOAD because checkpoints are recovery evidence. The existing write-failure counter and error code are preserved, while the protected log now includes the cause and temporary-file cleanup failures.

## Case locations

Diagnostics retain the workbook path, sheet, and row as separate values. The legacy `caseFile` display string remains compatible and may contain `path!sheet:row`; this string is not a filesystem path. Consumers that open or compare a workbook use the physical path field. Package-relative workbook paths are derived from the canonical Package root, including when the configured root is a symlink.

## Selected source closure

Accepted RUN, Debug, and LOAD snapshots start from the selected targets and include reachable descriptors and data only. The closure follows nested Flow and Template references, selected Case and Suite data, Testdata references, Tools and their scripts, selected Debug inputs, LOAD scenarios/mixes/workloads, package manifest metadata, and compiled File Expression dependencies. A selected missing or invalid dependency fails closed; an unrelated broken resource does not enter the snapshot or block the accepted selection.

The Worker archive is captured from the approved logical-path set and verified before publication. Lease and manifest metadata use the same shared byte limit and boundary checks. Archive paths outside the accepted closure are not copied into the Worker snapshot.

## Catch audit

The audit covered exception paths in Server admission and source leases, Worker source operations, Engine Debug and LOAD execution, LOAD checkpoint/evidence cleanup, Package resource inspection, CLI discovery, and source publication file transactions.

The following catches were changed to retain causes or suppressed cleanup failures in protected diagnostics: LOAD coordinator cancel/close, iteration abort and evidence cleanup, checkpoint persistence, Server admission rollback and secondary audit writes, source lease release/verification, and private source-file permissions. Cleanup errors no longer replace the primary execution/admission error.

Some catches remain as bounded fallback behavior:

- CLI discovery and Package Resource Inspector indexing keep healthy entries available when an unrelated candidate is malformed. Selected execution closure uses typed unresolved-dependency errors and does not use these presentation fallbacks to authorize execution.
- Debug input display helpers fall back to a safe label if a path cannot be canonicalized. Actual selected-input resolution remains strict.
- Optional Worker resource telemetry reports unavailable values when the operating system does not expose a sensor. Telemetry does not determine execution success.
- Directory fsync is best-effort for filesystem providers that cannot open or force directory channels. File contents, transaction journals, and source pointers still use forced writes and atomic-move recovery where supported; crash durability depends on the filesystem provider.

These fallback cases are deliberately kept separate from accepted execution failures: selected dependency resolution, source snapshot capture/restore, and source permission setup fail with a typed or protected diagnostic when they cannot complete safely.
