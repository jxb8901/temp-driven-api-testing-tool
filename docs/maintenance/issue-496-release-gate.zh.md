<!-- att-doc-status: planned release=4.7.0 issue=496 go-no-go-pending -->

# Phase 5D：候選套件與 go/no-go 清單

這是 [#496](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/496)（隸屬 [#463](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/463)）的條件式準備草稿，不代表已核准發布、publication、tag、merge 或 deployment。

## 候選版與產物身份

不可只憑 branch 或版本標籤識別候選版。驗收前須記錄並互相核對：

| 產物 / 環境 | 必要身份資料 | 目前證據 |
| --- | --- | --- |
| Source | 最終候選 exact commit、branch、整合後 #453/#474 SHA 及 clean build 狀態 | **BLOCKED** — 尚無已驗收整合候選。 |
| Maven modules | 所有 module 的建置版本及 build log | 目前 Phase 5 worktree 繼承 root Maven 版本 **4.6.2**；此處未建置 4.7.0 release version。 |
| Server WAR | 確切檔名、大小、SHA-256、source commit 及 non-root Tomcat 測試結果 | 尚未以 release candidate 身份**建置／驗證**。 |
| Local / Server / source distributions | 確切檔名、大小、SHA-256、source commit 及安裝/入口測試 | 尚未以 release candidate 身份**建置／驗證**。 |
| CLI / Client / Worker | 版本相容性、套件 checksum 及支援的 transport/runtime 組合 | 等待最終 package build 和矩陣，狀態 **BLOCKED**。 |
| Environment | Java、Tomcat、OS/filesystem、安全設定、依賴、fixture IDs、logs 和測試負責人 | 須與最終 #493–#495 證據一併記錄。 |

checksum manifest 只有在確切產物通過最終測試後才可填入。驗收後若 packaging、metadata 或候選程式碼變動，須重新 build、計算 checksum 並重跑受影響測試。為 smoke harness 建置的本機 distribution 不等同 release artifact。

## 證據與 go/no-go gate

| Gate | 所需證據 | 目前決定 |
| --- | --- | --- |
| #453 Phase 4 整合 | 移除/盤點證據、相容性讀取、無舊寫入及整合回歸交接 | **BLOCKED** — 最終證據未提供。 |
| #474 Phase 3 runtime 整合 | 真實 Job capture/verification/isolation、Worker descendants、生命週期/復原、replay/Schedule 政策 | **BLOCKED** — 最終 runtime 證據未提供。 |
| #493 migration | 已填入資料的 4.6.2 fixture、明確 live/active 調和、backup、restore、rollback、舊記錄相容性 | **NOT RUN**。 |
| #494 regression | 確切候選上的 fresh/migrated 功能、安全、資料完整性、package/API/CLI/Client/fault 必要項全部 PASS，且沒有 BLOCKED/FAIL | **NOT RUN**；見[矩陣](issue-494-acceptance-matrix.zh.md)。 |
| #495 效能與穩定性 | 可比較 raw benchmark、owner 核准預算、重複/並行 source accounting 和實際不中斷 soak | **NOT RUN**；見[程序](issue-495-load-evidence.zh.md)。 |
| Release materials | WAR/distribution checksums、版本/依賴/license 檢視、安裝/健康檢查/rollback 指示及符合候選的 EN/ZH docs | **BLOCKED** — 尚無 release candidate package。 |
| 缺陷和殘餘事項 | 重查 #462/#443/#445 及所有延遲 issue，連結修復/重測或 owner 核准的非阻擋理由；不可一概沿用 baseline 豁免。 | **BLOCKED** — 尚未做最終檢視。 |
| Owner 決策 | Release owner 檢視所有證據後明確 go/no-go | **PENDING**。 |

**目前建議：NO-GO / BLOCKED。** #453/#474 runtime handoff、migration/rollback、完整最終候選 regression、比較測量、soak、套件 checksum 和 owner 決定都尚未完成。文件或 unit-test CI 綠燈不符合這些 gate。

## 條件式 release note 草稿 — English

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

此清單未授權 tag、release publication、master merge 或 production deployment。

Refs #496、#493、#494、#495、#453、#474、#463。
