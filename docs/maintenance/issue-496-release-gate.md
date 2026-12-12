<!-- att-doc-status: planned release=4.7.0 issue=496 go-no-go-pending -->

# Phase 5D: Candidate package and go/no-go checklist

This is a conditional preparation draft for [#496](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/496), under [#463](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/463). It records no release approval, publication, tag, merge or deployment.

## Candidate and artifact identity

Do not identify a candidate by branch or version label alone. Before acceptance, record and cross-check:

| Artifact / environment | Required identity | Current evidence |
| --- | --- | --- |
| Source | Exact final candidate commit, branch, integrated #453/#474 SHAs and clean build status | **BLOCKED** — no accepted integrated candidate recorded. |
| Maven modules | Every module version from the built POMs and build log | The current Phase 5 worktree inherits root Maven version **4.6.2**; no 4.7.0 release version was built here. |
| Server WAR | Exact filename, byte size, SHA-256, source commit and non-root Tomcat test result | **NOT BUILT / NOT VERIFIED** as a release candidate. |
| Local / Server / source distributions | Exact filenames, byte sizes, SHA-256, source commit and installation/entry-point checks | **NOT BUILT / NOT VERIFIED** as release candidates. |
| CLI / Client / Worker | Version compatibility, package checksum and supported transport/runtime combinations | **BLOCKED** pending final package build and matrix. |
| Environment | Java, Tomcat, OS/filesystem, security config, dependencies, fixture IDs, logs and test owners | Must be captured with final #493–#495 evidence. |

Checksum manifest entries remain empty until created from the exact artifacts that passed final testing. If packaging, metadata or candidate code changes after acceptance, rebuild, recalculate checksums and rerun affected tests. A local harness distribution built for a smoke test is not a release artifact.

## Evidence and go/no-go gate

| Gate | Evidence required | Current decision |
| --- | --- | --- |
| #453 Phase 4 integration | Removal/inventory evidence, compatibility reads, no obsolete writes, integrated regression handoff | **BLOCKED** — final evidence unavailable. |
| #474 Phase 3 runtime integration | Real Job capture/verification/isolation, Worker descendants, lifecycle/recovery, replay/Schedule policy | **BLOCKED** — final runtime evidence unavailable. |
| #493 migration | Populated 4.6.2 fixture, explicit live/active reconciliation, backup, restore, rollback, legacy record compatibility | **NOT RUN**. |
| #494 regression | All mandatory fresh/migrated functional, security, data-safety, package/API/CLI/Client and fault rows PASS on the exact candidate; no mandatory BLOCKED/FAIL | **NOT RUN**; see [matrix](issue-494-acceptance-matrix.md). |
| #495 performance/stability | Comparable raw benchmark, owner-approved budgets, repeated/concurrent source accounting and actual uninterrupted soak gate | **NOT RUN**; see [procedure](issue-495-load-evidence.md). |
| Release materials | WAR and distribution package checksums, version/dependency/license review, installation/health/rollback instructions and EN/ZH docs match candidate | **BLOCKED** — no release candidate package. |
| Defects and residuals | Review #462/#443/#445 plus every deferred issue; link fix/retest or owner-approved non-blocking rationale. No blanket baseline waiver. | **BLOCKED** — final review not performed. |
| Owner decision | Explicit release-owner go/no-go after reviewing all evidence | **PENDING**. |

**Current recommendation: NO-GO / BLOCKED.** #453/#474 runtime handoff, migration/rollback, comprehensive final-candidate regression, comparative measurements, soak, package checksums and owner decision are all outstanding. A green documentation or unit-test job does not satisfy these gates.

## Conditional release-note draft — English

> **DRAFT — DO NOT PUBLISH.** Subject to integrated Phase 3/4 acceptance and release-owner approval.
>
> The planned 4.7.0 release is intended to focus on read-only inspection, validation, execution and observability. If the approved candidate passes its gates, Package and shared Runtime Config changes will be managed through external version control and deployment workflows, then refreshed and revalidated in ATT. Online source editing, publication and persistent revision workflows are planned for retirement. Existing authentication, authorization, environment restrictions, secret handling, normal Job outputs and required historical compatibility remain acceptance requirements.
>
> Before upgrading, operators will need to inventory configured live Package/Config files and legacy active revision state, export any pending authoring work, drain active execution, and retain a complete verified backup. Upgrade and rollback instructions, supported versions and precise policy changes must be confirmed against the accepted candidate before publication. No old source directory or database structure is assumed to be automatically deleted.

## 條件式 release note 草稿 — 繁體中文

> **草稿，禁止發布。** 須先完成 Phase 3/4 整合驗收並取得 release owner 核准。
>
> 預定的 4.7.0 release 方向是專注於唯讀檢視、驗證、執行與觀測。若核准候選版通過所有 gate，Package 與共用 Runtime Config 將透過外部版本控制和部署流程管理，再由 ATT refresh 並重新驗證。線上 source editing、發布及 persistent revision 流程預計退役。既有 authentication、authorization、environment 限制、secret 保護、一般 Job outputs 及必要的歷史相容性仍須通過驗收。
>
> 升級前，操作人員須盤點已設定的 live Package/Config files 與舊版 active revision 狀態、匯出待處理的 authoring 工作、排空執行中的工作，並保留已驗證的完整備份。升級/回復程序、支援版本及確切政策變更，須先依通過驗收的候選版核實後才能發布。不可假設舊 source directory 或 database 結構會自動刪除。

## Release owner sign-off record

| Decision | Owner | Date/time | Candidate SHA and artifact manifest | Evidence / residuals |
| --- | --- | --- | --- | --- |
| **NOT RECORDED — no release authorization** | — | — | — | Release remains blocked. |

No tag, release publication, master merge or production deployment is authorized by this draft.

Refs #496, #493, #494, #495, #453, #474, #463.
