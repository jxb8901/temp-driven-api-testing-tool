<!-- att-doc-status: planned release=4.7.0 issue=494 candidate-acceptance-pending -->

# Phase 5B：候選版本回歸矩陣

這是 [#494](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/494)（隸屬 [#463](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/463)）的可追蹤測試計畫，不代表已完成 release acceptance。最終結果須識別確切候選 commit 與產物 checksum、環境、fixture、預期與實際結果、證據、缺陷連結及重測。文件分支上的測試不會自動成為最終候選通過證據。

## 狀態定義

- **PASS**：針對已識別候選實際執行，且保留的證據支持預期結果。
- **FAIL**：記錄不符或不安全行為，並連結負責 issue。
- **BLOCKED**：前置條件不足以安全或有效執行，須指出缺少的證據。
- **NOT RUN**：尚無測試結果，不代表豁免。
- **NOT APPLICABLE**：只適用於明確移除的功能，並連結核准移除決策。線上 source editing 是刻意移除，不可標成「修復」。

## 每次最終執行所需的候選識別資料

記錄候選 commit/branch、各 Maven module 版本、WAR/runtime/CLI/Client SHA-256、Java、Tomcat、OS/filesystem、安全設定、依賴版本、clean build/CI、測試 fixture 與角色，以及 #466 baseline 證據。使用 fresh install 和 #493 的代表性 4.6.2 migration fixture。候選有重大變動時，重跑受影響項目。報告不得包含機密。

## 可追蹤測試矩陣

| ID | 要求與控制 | 現有或新增測試入口 | 目前最終候選狀態 |
| --- | --- | --- | --- |
| RC-00 | 固定候選、套件、環境及完整 clean build/CI。 | Maven distribution build、checksum manifest、實際 WAR/CLI/Client 部署。 | **BLOCKED** — 尚無 Phase 3/4 整合候選或最終套件身份。 |
| DATA-01 | 升級已填入資料的 4.6.2 fixture；保留帳戶、角色、Jobs、artifacts、schedules、來源 provenance 和 executable metadata，驗證 restore/rollback。 | [#493 runbook](issue-493-migration-runbook.zh.md)、issue-466 disposable application fixture。 | **NOT RUN** — 合成檔案 fixture 不是 H2 資料庫或 migration 結果。 |
| READ-01 | 唯讀 Explorer/Shared Config 支援保留的 Package、Tool、Manifest、LOAD、Testdata、File-expression、Environment、Helper、SUT Metrics views，且 context、遮罩及 ADMIN/USER 權限正確。 | `tools/ui-acceptance/issue-466/`；packaged Studio 角色/context 檢查。 | 尚未對最終候選執行；須攜帶精確 #466 baseline 並在整合候選重跑。 |
| RET-01 | 已退役 source write API 維持 410 且不改寫 history；editing capability 仍關閉。 | `ApiServletIntegratedLimitsTest#centralExternalConfigEditsStayUnreviewedAcrossRestartAndPauseNewJobs`；實際 servlet 測試亦涵蓋退役 SUT Metrics routes。 | 尚未在最終候選執行；須跑指定測試與 packaged API 檢查。 |
| CFG-01 | 舊 editing flags 仍可解析，environment allow/explicit-selection policy 維持。 | `ServerConfigTest#legacySourceEditingFlagsAndEnvironmentPolicyRemainParsedAndEnforced`；`ApiServletIntegratedLimitsTest#nativeSourceWorkbookArchiveIsOmittedWhenLegacyFlagIsFalse`。 | 尚未在最終候選執行；須測 parser、policy enforcement 和 private-artifact controls。 |
| SRC-01 | 一般 startup recovery/唯讀來源檢視保留 live bytes、executable mode/mtime 和舊 pointer，並呈現差異。 | `SourceFileTransactionTest#startupRecoveryCanPreservePackagePointerForLiveSourceReads`（本分支新增防禦性控制）。 | 待指定 Maven 測試通過；不代表 Phase 3 架構驗收。 |
| SRC-02 | 外部 Package/Global Config 變更可預期地被看見；缺失/無效來源和過期 approval 明確失敗，不回退隱藏的舊來源。 | `ApiServletIntegratedLimitsTest#liveReadApisObserveExternalPackageAndGlobalConfigEditsWithoutMovingRevisionPointers`；再以 packaged Refresh/Validate/Run 演練。 | 尚未對最終候選執行；API unit coverage 不等同 packaged restart/cache 演練。 |
| EXEC-01 | RUN、DEBUG、LOAD、Quick LOAD、validation、inputs、artifacts/reports、CLI/Client 及支援的 Worker/transport 維持正常。 | Server/Worker/CLI/Studio suites 與實際 distribution entry points。 | 等待 #474 整合及最終 distribution，狀態 **BLOCKED**。 |
| ISO-01 | Accepted Job inputs 在 capture/queue/run 間穩定；Worker/descendants 不可改寫 source；輸出可獨立寫入；新流程不持有 persistent source archive/AST authority。 | Phase 3 capture、Worker isolation、crash/cancel/descendant/disk-quota fixtures；候選上重跑。 | 等待 #474 真實證據，狀態 **BLOCKED**；僅 mocks 不算通過。 |
| SCHED-01 | Strict/current replay、schedule 編輯、pause/resume、restart、duplicate occurrence 及舊 archive compatibility 符合核准政策。 | Phase 3/#452 schedule/replay suites 與填入資料的 migrated fixture。 | 等待 #474 和 #493，狀態 **BLOCKED**。 |
| SEC-01 | Authentication、角色界線、CSRF、遮罩、path/link safety、symlink/hardlink/traversal、secret protection 及失敗處理安全。 | 整合 API/security 測試、packaged role 檢查及 Phase 3 fault fixtures。 | 等待整合候選實際證據，狀態 **BLOCKED**。 |
| OPS-01 | Runtime settings、monitoring/SUT metrics、reports、schedules、一般 artifacts 可用；儲存錯誤及 cleanup 有安全診斷。 | Server/Worker 測試與 non-root Tomcat、支援的 CLI/Client 檢查。 | 尚未對最終候選執行。 |
| REG-01 | 重查 #462/#443/#445 及 #466/#468/#474/#453 所有延遲缺陷；逐項記錄修復/重測或 owner 明確核准為非阻擋。 | 每個 finding 的 issue、重現步驟及候選測試證據。 | 尚未完成最終整合回歸，狀態 **BLOCKED**。 |
| LOAD-01 | 可比較 benchmark 及不中斷 24 小時 LOAD；在受控 Job 執行中修改來源並觀察資源/輸出成長。 | [#495 harness/程序](issue-495-load-evidence.zh.md)。 | **NOT RUN** — 本機短 smoke 只驗證 harness，不是 baseline 或 soak 通過。 |
| REL-01 | 產物 checksum、release docs、舊資料保留、限制及明確 go/no-go 對應已測候選。 | [#496 checklist](issue-496-release-gate.zh.md)。 | **BLOCKED** — 最終候選產物與必要證據尚未具備。 |

## 證據交接

每列附上 command/workflow、確切候選 SHA 和產物 checksum、fixture 身份、預期/實際結果、時間、已遮罩的輸出/報告及重測/缺陷連結。不可把無關的 CI 綠燈、mock、純文件 PR 或 issue 關閉推定為 PASS。本矩陣目前將最終候選 acceptance 留在 **BLOCKED / NOT RUN**，直到 #453 與 #474 整合並提供真實 runtime 證據。

Refs #494、#493、#495、#496、#453、#474、#463。

## 本分支的本機控制證據

Phase 5 source tree 的聚焦 contract selection 共通過四項測試：`ServerConfigTest#legacySourceEditingFlagsAndEnvironmentPolicyRemainParsedAndEnforced`、`ApiServletIntegratedLimitsTest#centralExternalConfigEditsStayUnreviewedAcrossRestartAndPauseNewJobs`、`ApiServletIntegratedLimitsTest#nativeSourceWorkbookArchiveIsOmittedWhenLegacyFlagIsFalse` 及 `SourceFileTransactionTest#startupRecoveryCanPreservePackagePointerForLiveSourceReads`。Maven reactor 亦執行現有 UI suite，63 個檔案／602 項測試通過。這些結果只核實列出的本機控制，不會把上方最終候選列由 **NOT RUN / BLOCKED** 改為通過。

執行命令：

```sh
mvn -pl att-worker,att-server -am \
  -Dtest=ServerConfigTest#legacySourceEditingFlagsAndEnvironmentPolicyRemainParsedAndEnforced,ApiServletIntegratedLimitsTest#centralExternalConfigEditsStayUnreviewedAcrossRestartAndPauseNewJobs,ApiServletIntegratedLimitsTest#nativeSourceWorkbookArchiveIsOmittedWhenLegacyFlagIsFalse,SourceFileTransactionTest#startupRecoveryCanPreservePackagePointerForLiveSourceReads \
  -Dsurefire.failIfNoSpecifiedTests=false test
```
