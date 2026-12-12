<!-- att-doc-status: planned release=4.7.0 issue=493 rehearsal-pending -->

# Phase 5A：4.6.2 遷移準備與復原手冊

本手冊為 [#493](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/493) 的非破壞性準備程序，隸屬於 [#463](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/463)。這不是 4.6.2 安裝已完成升級或回復演練的證據。待 Phase 3 與 Phase 4 整合候選版本及其證據齊備後，才可進行 packaged WAR 演練。

## 已核實的儲存格式及限制

以下格式是從 4.7.0 整合基底原始碼 `464204d47e280f434631ac957623be65e0f25e19` 核對所得。其 Maven 專案版本仍為 4.6.2；本工作不宣稱已建置 4.7.0 套件。內容僅供盤點，不可為了升級而編輯或偽造這些資料。

| 項目 | 已觀察到的位置或格式 | 遷移時的要求 |
| --- | --- | --- |
| Server 控制資料庫 | `<dataDir>/db/att-server.mv.db`，H2 file store | 只能在一致且已停止的狀態下複製，或使用已核實的 H2 備份程序。執行中的檔案複製不是一致備份。目前 `JobStore` 以 `jdbc:h2:file:.../db/att-server` 開啟資料庫。 |
| Jobs、帳戶、排程及排程執行記錄 | H2 tables 包含 `jobs`、`auth_users`、`load_schedules`、`load_schedule_executions`；來源發佈歷史另存在 `source_publication_audit` | 合成演練須使用 Server 支援的 seed/API 路徑。不可手動插入資料列或編輯 H2 檔案來偽造「有效」資料庫。 |
| Job 檔案 | `<dataDir>/jobs/<jobId>/`，包含 `output/`、`events.jsonl`，以及適用時的 `artifacts.zip` | 與資料庫一併備份並記錄 ID。還原後逐一確認保留的資料庫記錄仍能找到預期 artifacts。 |
| 舊版來源版本 | Package/Config root 旁按 root 雜湊命名的 `.att-source-revisions-<hash>/`；Central Config 使用自己的 sibling store；每個 store 含 `identity`、`active` 及 revision 目錄 | 比較已設定 Package/Config roots 與舊版 `active` pointer 指向的版本。現有 pointer 格式包含 `att-source-revision-pointer-v1` 和 `-v2`；不可假定固定路徑或改寫 pointer。 |
| 來源發佈復原及歷史 | `<dataDir>/source-transactions/`、`<dataDir>/package-source-history/` 及 H2 發佈 audit 記錄 | 一起保留；它們不是互相可替代的 live source。 |
| 已接納 Job/Schedule 來源閉包 | `<dataDir>/job-source-closures/{leases,snapshots,materialized}/` 及其 retired/lease metadata | 保留支援 replay 與 active work 所需的舊版 bytes 和 ownership metadata。Preflight 不得清除此目錄。 |
| 尚未提交的線上來源草稿 | 目前 Change Set/Manifest draft 狀態存在於 process memory；#466 M0 restart control 已觀察到一般 Server 重啟會使其消失 | 停止舊 Server 前，使用授權的操作流程將待處理內容另存到受保護的審查位置。不可假設 H2 備份包含未提交的 draft。 |
| 可執行檔 metadata 與機密 | Package/helper/script 檔案及 H2 以外的部署設定 | 保留檔案 bytes、支援的 executable bits、擁有者及存取控制。Manifest 和 evidence 不得包含機密值。 |

已提交的[合成檔案系統 fixture](../../tools/ui-acceptance/issue-493/prepare_synthetic_fixture.py)只表示內容和 mode 差異。其 `seed-plan.json` 明確標記為**非 H2 資料**。如需以應用程式實際填入的 H2/Job/Schedule records，請重用[Phase 1C issue-466 disposable fixture harness](../../tools/ui-acceptance/issue-466/README.md)；該 harness 目前的 M0 restart/upgrade 情境只提供同產品版本的程式碼升級證據，**不能**證明跨版本 4.6.2 遷移。

## 安全演練步驟

1. **固定兩個 build 和環境身份。** 記錄確切 source commit、版本輸出、WAR SHA-256、Local runtime archive/JAR SHA-256、Java、Tomcat、OS/filesystem、non-root context path、`att-server.yaml` checksum、資料庫 schema 版本及部署路徑。只記「4.6.2」不足以識別 build。候選 commit 和產物須連結到 Phase 5 evidence matrix。
2. **使用隔離副本。** 若輸入是 production data 或指向 production Package/Config root，立即停止。使用 synthetic fixture、disposable Tomcat、database、output directory 和 ports。Fixture generator 只接受 checkout 外新的絕對路徑；不會覆寫或清理既有路徑。
3. **備份前先靜止服務。** 依支援的操作程序停用 Schedule dispatch 和新 admission，記錄排程狀態，排空 queued/running Jobs，並確認 Worker 與 descendants 已結束。若仍有 Worker 或狀態不明，不可替換 WAR 或資料庫。
4. **記錄待處理內容並比較來源 authority。** 在獨立存取控制下匯出 pending draft。盤點每個登錄 Package root、Global Config root、相關外部 helper、設定中的 live tree，以及舊版 active pointer 指向的版本。記錄正規化相對路徑、SHA-256、檔案類型、symlink 狀態和 executable mode。發現差異時必須停止；不可猜測要選哪一份 bytes、覆蓋其中一個 tree 或發佈 pending draft。
5. **建立一致的完整備份。** 正常停止 Tomcat 並確認程序已停止。備份 `att-server.yaml`、完整 `<dataDir>`（含 H2、`jobs`、`source-transactions`、`package-source-history`、`job-source-closures` 及 activation state）、每個登錄 Package root、Global Config 和必要外部來源。保留擁有者/mode metadata。備份放在 source 和 candidate tree 之外、限制讀取權限，並產生 SHA-256 inventory。如需線上備份，使用並演練 H2 支援的備份方式；不可複製仍在寫入的 `.mv.db`。
6. **升級前驗證還原。** 將備份還原至另一個新建的 disposable root。核對各檔案 checksum 和資料庫/來源路徑對應。只以確切舊版 build 開啟還原副本；檢查預期使用者/角色、Packages、Jobs、artifacts、Schedules 和 occurrences。正常停止後保留 pristine backup，不再修改。
7. **只有明確決策後才調和。** 將每項差異的 active 與 configured 值、hash、mode 提交給有權限的負責人。將選定來源匯出到外部版本控制、審查，並在啟用候選執行前驗證核准結果。pointer 缺失/毀損、ownership 不明、路徑越界或記錄模糊時，狀態維持 BLOCKED 並保留資料。本手冊不包含自動合併、發佈、啟用或「一律用最新來源」回退。
8. **在另一個還原副本升級。** 只有 #453 和 #474 提供整合安全交接後，才可在隔離的 non-root Tomcat 部署確切候選 WAR/runtime。保留副本的 data/source paths；不可讓新舊版本同時操作同一 H2 database。驗證啟動、診斷、唯讀 source/Config views、角色、歷史 Job metadata/artifacts、支援的 legacy replay 及明確的 Schedule policy。確認沒有重複 occurrence，亦沒有靜默套用 pending draft。
9. **以完整還原測試 rollback。** 停止候選版，將 pristine pre-upgrade 備份還原到新目錄，再還原確切舊 WAR/runtime/configuration。核對 checksum 和舊版健康狀態。除非另有證據證明 downgrade 支援，否則不可讓舊 binary 開啟候選版寫過的資料庫。記錄回到備份會遺失哪些升級後工作，並防止排程重複執行。
10. **預設保留舊版 bytes。** 只產生未引用候選資料的 dry-run 清單及引用來源。本演練不刪除 Package tree、revision directory、Job archive、H2 table 或 column。清理屬選擇性工作，須另行核准，並先驗證備份和 ownership/reference 證據。

## 目前準備證據

- 合成內容差異及 mode fixture：本 PR 已產生並通過單元測試；不包含 H2，也未啟動 Server。
- 以應用程式填入資料的 4.6.2 migration、fresh packaged WAR、備份還原和 rollback：**NOT RUN**。
- Active/configured 調和及完整 accepted-Job/Schedule lifecycle：等待 #474/#453 真實 Phase 3/4 整合證據，狀態 **BLOCKED**。
- Production 資料修改或部署：**未授權**。

不可把這份準備文件視為 migration pass 或 release waiver。Refs #493、#453、#474。
