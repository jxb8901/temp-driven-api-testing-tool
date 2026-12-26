# #524 ATT 基準版本 4.2.11 調用鏈與 Golden 回歸基準

基準取自 GitHub `master` 的 `fa0f01dd6e66b6f3b23ba3628ace41fe3da402df`。根 POM 版本為 4.2.11。[基準提交](https://github.com/jxb8901/temp-driven-api-testing-tool/commit/fa0f01dd6e66b6f3b23ba3628ace41fe3da402df) · [#524](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/524)

## 實際調用鏈

| 入口 | 4.2.11 實際路徑 | Phase 1A 建議 |
| --- | --- | --- |
| Local Flow／Tool RUN | `FrameworkRunner` → `VNextOptions`／`VNextCommand.runTarget` → `DefaultAttService.debug(DebugRequest)` → `DebugEngine`。`att.sh run flow <id>` 已可解析並執行。 | 適配現有命令及執行入口，先確認 RUN 結果契約。 |
| Local DEBUG／LOAD | `FrameworkRunner` 的 DEBUG 走 `DefaultAttService.debug`。傳統 LOAD 的目標分支與 VNext `load <target>` 均以 `DefaultAttService.load` 執行；Debug 輸入提升為 LOAD 工作負載後由 `LoadRunCoordinator` 排程。 | 保留 Flow／Tool、輸入提升、排程、資源池、報表及取消。 |
| 舊 Case／Template RUN | `DefaultAttService.run(RunRequest)` → `FrameworkEngine` → `ExcelTestSuiteLoader`、`TestcaseSnapshotService.verify` → `TestCase`／`StageCaseData` → `StageTemplateRunner`。顯式 `snapshot` 走 `DefaultAttService.snapshot` 和 `SnapshotCommand`。 | 待 Flow 執行驗收後刪除 workbook 選取、XML snapshot 生成／校驗及 authored Stage Template 執行入口。歷史 Case 輸出與 workbook 結果保留讀取。 |
| Server RUN／DEBUG／LOAD | `ApiServlet` → `ServerRuntime` 的 draft 建立／驗證／提交 → Job 與 Worker。資源 RUN 由 `RunDefinition` 轉用 Debug draft 驗證；Worker 收到 `command=run` 加 `target` 時呼叫 `service.debug`，Case 選取才走 `service.run`。DEBUG 與 LOAD 各自組裝 `DebugRequest`、`LoadRequest`。 | 適配 RUN 契約及 target 欄位。保留 API 授權、Job 生命週期與 `WorkerProtocol` 事件及終態。傳輸 DTO 位於 `att-server-api`，Worker 的反序列化 DTO 位於 `att-worker`。 |
| Remote | `RemoteCommand.submit` 將舊式 `remote run/debug/load` 送往 `/jobs/<operation>`。`VNextCommand` 的 `--server` 經 `RemoteCommand.runVNext` 直接提交 `/jobs/run`、`/jobs/load` 或同步 `/validation`。Studio 經獨立的 draft 路由提交。 | 適配受影響的 target、選取及路徑參數。保留邏輯 package 路徑、Job 結果／取消／追蹤契約。 |
| Schedule／Replay | `LoadScheduleScheduler` 交由 `ServerRuntime` 提交排程 Job。`JobStore` 保存歷史，`JobExecutionSpec` v2 保存可重播的安全定義、revision、配置與來源政策，亦可讀 v1。Replay 在現行 package 上重新驗證，`strict` 核對 revision，`current` 要求建立可核對的 draft。 | 保留支援中的 Flow／Tool 排程與 replay。移除目標的記錄、events、報表和 `ArtifactArchive` 保留讀取，阻止執行並向使用者提供原因。 |
| Studio | `RunPage.tsx` 使用 Case／Batch 和 Template／Flow／Tool draft。`QuickLoadPage.tsx`、`LoadPage.tsx`、`ScheduleExecutionEditor.tsx` 專案化目標及輸入。`ExplorerPage.tsx`、`ActionInspector.tsx` 顯示資源與依賴來源。 | 適配表單、選項與 API 型別。保留 Flow／Tool 操作、既有存取控制及歷史呈現。 |

主要執行與接入點可從 [FrameworkRunner](../../att-cli/src/main/java/att/FrameworkRunner.java)、[VNextCommand](../../att-cli/src/main/java/att/VNextCommand.java)、[DefaultAttService](../../att-engine/src/main/java/att/api/DefaultAttService.java)、[WorkerMain](../../att-worker/src/main/java/att/worker/WorkerMain.java) 和 [ApiServlet](../../att-server/src/main/java/att/server/ApiServlet.java) 進入。

先證明 Flow／Tool 可沿 Local 及 Server 實際入口執行，再移除舊目標。需改動的邊界集中在 `att-cli` 的命令轉譯、`att-engine` 的入口／執行適配器、`att-worker` 的 dispatch、`att-server` 的定義與 admission，以及 Remote、Studio 和公開參考文件。詳見[統一 RUN](unified-run.md)、[執行上下文](runtime-execution.md)及[驗證路由](validation-worker-routes.md)。

### 執行時仍使用的 Stage 適配

- `DebugEngine.resolveTarget` 把 Flow／Tool 包成一個 `debugFlow`／`debugTool` Action 的 `StageTemplate`，建立合成 Case／Stage 並由 `StageTemplateRunner` 執行。wrapper 保留實際來源目錄，供 `./`、`../` locator 使用；bare locator 仍從 package root 解析。
- `LoadTargetResolver` 建立 `loadFlow`／`loadTool` wrapper。`LoadExecutionContextAdapter` 建立 iteration Case／Stage。`IterationExecutor` 固定 Flow 可達圖與執行計劃，在既有 LOAD helper 資源上執行。
- `StageTemplateRunner.executeFlow` 亦將每個巢狀 Flow 的動作包成 StageTemplate body，再遞迴呼叫同一執行器。`FileExpressionResolver.snapshotForLoadFlow` 有特別處理，以區分指向同一來源檔的合成 wrapper 和真正的 Flow；`CompiledExecutionPlan` 亦接收目前的 StageTemplate。移除 wrapper 時，這些呼叫端要一起適配。
- 優先保留 `StageTemplateRunner` 內已有的動作執行、狀態聚合與資源處理，待 Flow 路徑驗證後才刪除 authored Template loader 和 wrapper。分清 `TemplateRenderer` 的 File／文字渲染和 Stage Template 執行，並保留 LOAD 的 `LoadTemplateCatalog` 預設工作負載，兩者仍有現行用途。

### 必須維持的可觀察行為

- `FlowRegistry` 以 canonical Flow ID 解析巢狀呼叫。`CaseRuntimeContext.beginFlow/finishFlow` 切換並還原 `EXEC.ACTIONS`；`EXEC.VARS` 是顯式跨 scope 發佈途徑。保留 `runWhen`、停止／繼續、重試、`ActionExecutionResult`、診斷及巢狀證據。Flow 呼叫輸出仍有 `status`／`success`；ERROR／INVALID 可帶型別診斷。
- 保留 `EXEC.INPUT` 的型別與明確 null、`EXEC.VARS` bootstrap、模式適用的 sidecar／覆寫順序。Testdata 先解析，bootstrap 再求值；LOAD 的 testdata 還可參與 execution ID 初始化。輸出比對應保留狀態、型別、動作與受保護證據，排除 run ID、時間、工作目錄等每次執行會改變的值。
- `FrameworkConfigLoader` 裝載 package 與有效 environment。保留 `ToolInvoker` 的 package-owned standalone／grouped Tool、command／call 實作、cwd、超時及清理。DB 的 case transaction、MQ 連線、HTTP／SSH 資源與 LOAD 的 `LoadRunResources`／`LoadResourcePool` 各自維持現行生命週期與隔離。
- `FileExpressionResolver` 委託 `PackageResourceResolver` 解析 `&{...}`。Bare locator（如 `&{templates/T/request.txt}`）從 package root 起算；`./`、`../` 從描述檔 origin 起算。兩種形式都檢查正規化路徑及 canonical target 的 package 邊界，越界拒絕。執行期字串不能升格為 locator。保留 LOAD 中現有的 File plan 快照，以及 `CaseExecutionLog`／結果檔的來源與路徑投影。
- `RuntimeConfigurationValidator`、`PackageValidator` 及 `LoadTargetValidator` 負責 schema 和語義檢查；`PackageResourceInspector` 供 Explorer、驗證及 draft 檢查，`executionRevisionDigest` 包含來源與有效配置。Server draft 提交會重查 revision，Worker dispatch 在有 `expectedRevisionDigest` 時再次驗證。另有 `PackageConfigurationSnapshots` 用於配置檢視的 fingerprint，與檔案表達式快照、workbook XML 及 JobExecutionSpec 是不同機制。

## 最小公開契約改動

| 建議 | 公開欄位與行為 |
| --- | --- |
| 刪除新執行的舊選項 | RUN 的 case／suite／batch 選取與 `suites`、`suiteDirectory`、`caseIds`、`tags`、`excludeTags`、`all`、`rerunFailed` 等 workbook 選取欄位；CLI `snapshot`、`--update-snapshot`；RUN／DEBUG／LOAD 的 authored `target.type: template`。 |
| 保留並適配 | `target.type/id` 中的 Flow／Tool、`packageId`、`environment`、型別化 input／vars、`draftId`／revision、Job 結果及 LOAD scenario 的 Flow／Tool 工作負載、mix、政策與輸出。從現有 `att-flow/v3.6`、RUN 定義和 LOAD 驗證規則作最小必要調整。 |
| 歷史唯讀 | 保留現存 template／case 型別字串、Stage／Case 證據、既有 Job、archive、workbook 與 schedule／replay 來源記錄供顯示、查詢、匯出。舊 target 的新提交、排程觸發與重播共用支援檢查。 |

### 類別與檔案處置順序

| 目前的檔案／類別 | 4.2.11 用途 | 建議處置與順序 |
| --- | --- | --- |
| `DebugEngine`、`LoadTargetResolver`、`LoadExecutionContextAdapter`、`IterationExecutor`、`StageTemplateRunner`、`CompiledExecutionPlan` | 直接 Flow／Tool 與巢狀 Flow 仍用合成 StageTemplate；共用 Action 執行、編譯與 LOAD 適配。 | **適配 #525。** 先以既有 RUN／DEBUG／LOAD 入口證明等價，重用 Action 執行與已公開的 RUN 結果、exit code、狀態。解除各 wrapper 依賴後，#527 才移除 authored Stage 結構。 |
| `FlowRegistry`、`FlowDefinition`、`ActionExecutionResult`、`ToolInvoker`、`LoadRunResources`、`LoadResourcePool`、`att-flow-v3.6.schema.json` | canonical ID、巢狀 Action、Helper／Tool 與 LOAD 執行。 | **保留 #525。** 保持 scope、錯誤分類、資源清理與效能；避免讓 Flow 綁定 workbook。 |
| `CaseRuntimeContext`、`ContextPathPolicy`、`ExecutionBootstrapVariables` | `EXEC`／`META` 是 canonical；明示 `CASE`／`RUN`／`ACTIONS` 仍是相容視圖，`TOOL`／`DB` 是暫態 scope，`output` 只在當前 Action 可見。 | **適配 #525，保留仍在用的相容視圖至 4.8.1 Native Case 契約審查。** 先把 Flow 需要的輸入、metadata、Action scope 與 helper 生命週期從合成 Case／Stage 拆開。任何 alias 退場須先確認呼叫者及遷移對應。 |
| `CaseRuntimeContext.beginStage/finishStage`、`setTemplateMetadata` | Stage 暫存／還原 `META.TEMPLATE`；DEBUG 或 LOAD bootstrap 亦能讀 Template metadata。`META.FLOW` 由 Flow frame 管理。 | **適配 #525。** 留下已觀測的 scope 行為，Flow 以 `META.FLOW` 表達 Flow 身份。#527 先停用 authored Stage metadata 建立；現行 Flow／Tool 路徑仍依賴的相容欄位需等用例核對與 4.8.1 契約審查，再決定移除。 |
| `CaseRuntimeContext.caseTree`、`CaseExecutionLog`、`ArtifactArchive`、`JobStore` | `CASE.STAGES` 是序列化證據；明示 expression view 把它排除。原碼有 legacy evidence shorthand collector，但 `resolution` 現行以 `readablePaths` 取得 canonical／transient 候選，未呼叫該 collector。 | **歷史唯讀 #527／#528。** 保存已發佈的 Stage／Template 路徑與 evidence。保留仍依賴的產出與投影，驗證讀取端後才停止產生舊 Stage 專屬格式。Flow 之間維持 `EXEC.VARS` 發佈與巢狀 Action evidence。 |
| `FrameworkEngine` 的 workbook 路徑、`ExcelTestSuiteLoader`、`StageCaseData`、`StageTemplateLoader`、`SnapshotCommand`、`TestcaseSnapshotService`、`att-template-v3.6.schema.json`、sidecar／snapshot XSD | Case 批次執行，workbook 選取、Template 裝載、XML snapshot 檢查。 | **刪除新執行的舊路徑 #527。** 等 #525 脫離合成 Stage，#526 完成手動遷移示例，再刪執行分支。保留歷史格式文件和 artifacts 供讀取及 4.8.1 遷移。 |
| `PackageValidator`、`LoadTargetValidator`、`RuntimeConfigurationValidator`、`PackageResourceInspector`、`FileExpressionResolver`、`PackageResourceResolver` | Schema／依賴、唯讀 inspection、revision、File origin 與 containment。 | **適配 #525／#527。** 卸下舊 workbook／Template 編譯前置；保留 Flow／Tool、`att-debug/v1.2` 的有效輸入、LOAD `att-load/v1.9`、File 安全與 stale-draft 行為。 |
| `FrameworkRunner`、`VNextOptions`、`VNextCommand`、`RemoteCommand`、兩個 `WorkerRequest`、`WorkerMain`、`att-run-v2.1.schema.json`、`RunDefinition`、`ApiServlet`、`ServerRuntime` | CLI 選取／轉譯，API draft 至 Worker dispatch，資源／Case 走不同 request 分支。 | **適配 #525／#528。** 保留 Flow／Tool 的 target 與既有 transport；在可跑路徑驗收後移除新提交的 workbook／Template 欄位。選取 ID 和 LOAD flags 只按批准的契約改動。 |
| `LoadScheduleScheduler`、`JobExecutionSpec`、`JobReplayOverrides`、`ScheduleExecutionEditor.tsx`、`RunPage.tsx`、`QuickLoadPage.tsx`、`ExplorerPage.tsx`、`LoadTemplateCatalog` | 排程／重播持久化、Studio 入口與歷史呈現，LOAD Preset 提供現用的 pacing。 | **適配／歷史唯讀 #528。** 停止新執行、排程觸發與重播已移除的目標，保留舊記錄、合法 Flow／Tool 和 LOAD Preset 功能。#529 用既有 API 與 Studio 測試確認。 |

## Golden fixture 與證據來源

| 驗證面向 | 重用案例 |
| --- | --- |
| Template／Flow 行為等價 | `FlowRuntimeTest.movingRenderActionIntoFlowKeepsCaseExpressionsAndResultUnchanged`；`LoadCrossModeTest.sameTemplateFlowAndToolRunWithCanonicalInputInTestcaseDebugAndLoad`；`PackageManifestExecutionTest` 的兩個等價 package。 |
| 巢狀 scope／失敗與輸入 | `FlowRuntimeTest` 的 nested、skip、stop／continue、retry；`DebugEngineTest` 的 sidecar、explicit null、typed override、bootstrap；`TestdataRuntimeTest` 的 typed selection、scope、環境 descriptor 覆蓋。 |
| File／來源檢查 | Golden Server Flow 比對 bare 與 `./` locator 的實際輸出。`FileExpressionResolverTest.descriptorRelativeParentInsideRootIsAllowedButOutsideRootIsRejected` 覆蓋合法 `../` 與越界拒絕，`symlinkEscapeAndGlobLocatorsAreRejected` 覆蓋 symlink 越界；另重用 `directFlowLoadSnapshotTraversesTheActualFlowBehindItsSyntheticWrapper`；`PackageResourceResolverTest`、`PackageValidatorTest`；`ServerRuntimeInspectionTest` 的 stale draft／安全來源投影。 |
| Helper／Tool | `LoadCrossModeTest` 的 MQ timeout parity、package-local command、call-backed tool；`DbHelperExecutorTest`、`MqHelperExecutorTest`、`HttpHelperExecutorTest` 的 loopback HTTP、`SshHelperFeatureTest`。外部服務使用測試替身與合成資料。 |
| LOAD／Job | `LoadRuntimeTest`、`LoadDbPoolingTest`、`LoadMqPoolingTest`、`LoadResourcePoolGrowthTest`、`LoadAcceptanceTest`；`WorkerMainTest`、`ExecutionWorkerSemanticParityTest`、`ServerRuntimeQuickLoadTest`、`ServerRuntimeScheduleTest`、`ServerRuntimeJobReplayTest`；CI 的 `ServerWarUiIT` 與 Chromium 煙測。 |
| Workbook 對照 | `ExcelTestSuiteLoaderTest`、`TestcaseSnapshotServiceTest`。用同一份歷史 binary／workbook／sidecar 在隔離資料目錄重現舊報表。 |

以既有測試建立第一層 Golden 證據。單一去識別化 package 的混合 Helpers、已部署功能及資料回復仍需 Phase 0 的 fixture 和測試環境。每次測試使用獨立 Job／Run ID 和輸出目錄，禁止以真實付款資料或服務做回歸。

## 待 owner 決定

1. **Phase 0 起跑門檻。** 將 4.2.11 的確切提交、已驗證的套件及 Linux UAT 寫入 #522 的驗收記錄，再確認 Phase 1A 的正式分支與起點。
2. **Flow RUN 回應及證據。** VNext Local 與 Server 資源 RUN 已經過 Debug 執行器。確認是否保留其現行資源結果、輸出路徑及 exit/status，或明確定義不同的 RUN 結果契約。確認選取驗證的 canonical ID／資源 ID 契約，以及 VNext LOAD 的顯式 ID、輸出路徑及 legacy flags。
3. **公開相容性。** 確認移除目標的拒絕碼、舊排程的暫停及顯示方式，以及 v1/v2 歷史 execution spec 保留的 API 可見欄位。既有 LOAD Preset 的 Template 命名是否調整亦由 owner 決定。
4. **發佈效能基線。** 決定可重複的 Linux／Tomcat 測試環境、流量及受控 DB／MQ／HTTP／SSH 端點。先實測相同環境的波動，再評定 #523 的 Validate／LOAD p95 與 throughput 門檻。

## 套件來源與可重複測試

2026-12-24 的 exact-head GitHub Actions push run `51590351048` 有八個工作全部成功，包括 Java 8、Linux Server／完整發佈、Tomcat redeploy、process／replay 及 Chromium。下載 `att-release-packages-51590351048-1`，核對 ZIP 的 Actions SHA-256 後解開兩個發佈包。Local JAR 與 WAR 內層 Server JAR 的 `att-build.properties` 均報 4.2.11／`fa0f01d`。本機項目使用 macOS 26.1 arm64、OpenJDK 17.0.21.0.3。 [CI 工件與工作](https://github.com/jxb8901/temp-driven-api-testing-tool/actions/runs/51590351048)

| 檔案 | SHA-256 |
| --- | --- |
| Actions artifact ZIP | `ef0693cd87f029077e66e24a4f75042ffed1c8c9e39d4bbf2cf40e8b9b27595e` |
| `att-4.2.11-local.tar.gz` | `4ba9d6dfc5f904e4be53b5fe09f90ca5f2ab53470c391f5a81be3741b51700a5` |
| `att-4.2.11-server.tar.gz` | `24adbe20b5a31d1b87abb637f1ebe2d4d8edbab2490ae6b7640736947d34a4f7` |
| `att-local-4.2.11.jar`，13:02:03 UTC | `b5a2838e0db084c4e98839da4b1228bb5bc4354beb19590a10794622a25ac935` |
| `att-server-4.2.11.war`，13:02:33 UTC | `8ef72c31e67ffe71398e65845d72ea5a3cbdd0f8183a76d7f36977371d234110` |

### 使用原發佈 Local JAR

在新解開的 Local 安裝根目錄執行。使用發佈包附帶的 SIT 配置，本機 shell 使用驗證 placeholder；以下 Flow 只執行內建 Tool、賦值、斷言或 log。

```sh
export ATT_HOME="$PWD" ATT_PACKAGE_ROOT="$PWD/packages/default"
export ORDERS_DB_USERNAME=att-validation-placeholder ORDERS_DB_PASSWORD=att-validation-placeholder
export PAYMENT_MQ_USERNAME=att-validation-placeholder PAYMENT_MQ_PASSWORD=att-validation-placeholder
evidence=$(mktemp -d)
cat > "$evidence/compose.debug.yaml" <<'YAML'
schemaVersion: att-debug/v1.2
case:
  caseId: GOLDEN-524
inputs:
  source: baseline
  count: 2
  enabled: true
YAML
./att.sh debug template V3_FLOW_EXAMPLE --input "$evidence/compose.debug.yaml" \
  --debug-id issue524-template --output-dir "$evidence"
./att.sh debug flow common.compose.v1 --input "$evidence/compose.debug.yaml" \
  --debug-id issue524-debug --output-dir "$evidence"
./att.sh run flow common.compose.v1 --package default \
  --input "$evidence/compose.debug.yaml" --run-id issue524-run --output-dir "$evidence" --format json
./att.sh validate --package
```

三個執行均為 PASS。比較 `debug/<id>/result.yaml` 的 `EXEC.VARS.decoratedResult`、`common.identity.v1`／`common.decorate.v1` 的成功與略過狀態。這組資料的 `META.SOURCE.caseId` 由目標生成，因此比較各自的 `<source case ID>-done`。Template 多一個驗證這項等式的斷言。CLI RUN JSON 報 `command=run`，實際保留 DEBUG 目錄和報表。Package 驗證 PASS。

獨立 LOAD 重用 `PackageManifestExecutionTest` 的無 I/O log Flow，依照 `examples/load/closed-minimal.yaml` 的工作負載形式。只在解開的測試套件加入以下資料：

```sh
mkdir -p packages/default/templates/flows/issue524 packages/default/load
cat > packages/default/templates/flows/issue524/flow.yaml <<'YAML'
schemaVersion: att-flow/v3.6
id: sample.shared.v1
name: Shared ID
description: Selected Package only
actions:
  show: {type: log, message: 'package=default'}
YAML
cat > packages/default/load/issue524.yaml <<'YAML'
schemaVersion: att-load/v1.9
workloads:
  - id: sample
    target: {type: flow, id: sample.shared.v1}
    load: {users: 1, duration: 2s}
    execution: {thinkTime: 100ms}
evidence: {mode: metrics}
YAML
./att.sh validate flow flow.ZmxvdwpzYW1wbGUuc2hhcmVkLnYx --package default --env SIT --format json
./att.sh load scenario load/issue524.yaml --package default --env SIT --format json
```

兩個命令各重跑五次，逐次啟動 JVM，交替量測單調時鐘 wall time。LOAD 使用自動分配的 Run ID，讀取 JSON 的 `summary.metrics`。五輪全部 PASS，每輪 zero failure、runtimeError 和 dropped。資料只覆蓋單 VU、2 秒且含 100 ms pacing 的本機煙測。正式比較須重用[既有 RUN／LOAD benchmark](run-load-benchmark.md)及相同 Linux 部署、pacing、warm-up、受控端點與資源限制。

| 樣本 | Validate wall ms | LOAD wall ms | 完成迭代 | LOAD p95 ms | 完成迭代／秒 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 1 | 1009 | 2538 | 19 | 4 | 9.5 |
| 2 | 892 | 2518 | 19 | 4 | 9.5 |
| 3 | 974 | 2514 | 18 | 4 | 9.0 |
| 4 | 901 | 2565 | 18 | 4 | 9.0 |
| 5 | 1108 | 2580 | 19 | 4 | 9.5 |

同一發佈 JAR 內的 `att.worker.WorkerMain` 另以 `java -Datt.home="$ATT_HOME" -cp 'lib/*' att.worker.WorkerMain` 直送 `att-worker/v1` JSON。RUN 和 DEBUG 用 `target: {type: flow, id: common.compose.v1}`、相同 debug input 及獨立 ID；LOAD 指定 `scenario: load/issue524.yaml`。三個程序均 exit 0，各有一則 `type: RESULT`、`status: PASS`。這個試驗覆蓋發佈 Worker process boundary。以下正向 Server 煙測另覆蓋同一 Flow 的 HTTP 入口與 draft。

### 已重現的基準差異

- `validate flow common.compose.v1 --package default --env SIT` 為 INVALID（`ATT-RESOURCE-INVALID`、`ResourceNotFoundException`）。`VNextCommand.validate` 把參數傳給 Inspector detail lookup。同一 Flow 傳入資源 ID `flow.Zmxvdwpjb21tb24uY29tcG9zZS52MQ` 可驗證，而 RUN 使用 canonical ID。這一差異需在切換入口時確認公開 ID 契約。
- `load flow ... --run-id ... --output-dir ...` 為 INVALID，VNext parser 將兩個參數限制在 RUN。`load --debug flow common.compose.v1 ...` 的 `flow` positional 令其被 vNext detector 接收，`--debug` 隨後被拒絕。正向煙測使用 `load scenario`。
- `common.compose.v1` 的示例依賴 `META.SOURCE.caseId`，放入 LOAD 後觀察到 `ATT-CTX-001`。因此以無 Case metadata 相依的 `sample.shared.v1` 測量獨立 Flow LOAD。這也確立了篩選手工遷移範例的前置條件。
- 第一次本機 Maven 篩選執行有 13 個 HTTP loopback 測試被 sandbox 拒絕，另有 `LoadResourcePoolGrowthTest.coldGrowthCreatesResourcesOutsideMonitorAndNeverExceedsPoolLimit` 一次觀察到連線數 1（期望 2）。允許 loopback 和子程序觀察後，Engine 的 377 個測試全數通過，包括上述項目。保留第一次結果為環境及時序證據。

### 重跑既有測試

在基準提交的 source checkout 以 JDK 17 執行。HTTP 和 Server 測試需要 loopback，Worker 的程序測試會啟動子程序。指令選取原有測試，使用 Maven reactor 和既有 JUnit suites。

```sh
engine_tests=FlowRuntimeTest,StageTemplateRunnerTest,ExcelTestSuiteLoaderTest,TestcaseSnapshotServiceTest,TestdataRuntimeTest,PackageResourceResolverTest,LoadRuntimeTest,LoadCrossModeTest,LoadDbPoolingTest,LoadMqPoolingTest,LoadResourcePoolGrowthTest,PackageValidatorTest,DebugEngineTest,ToolInvokerTest,FileExpressionResolverTest,ExecutionBootstrapVariablesTest,DbHelperExecutorTest,MqHelperExecutorTest,HttpHelperExecutorTest,SshHelperFeatureTest,CommandRunnerTest,PackageManifestExecutionTest
entry_tests=LoadAcceptanceTest,FrameworkRunnerTest,WorkerMainTest,RemoteCommandTest
server_tests=ServerRuntimeQuickLoadTest,ServerRuntimeScheduleTest,ServerRuntimeJobReplayTest,ServerRuntimeValidationAggregationTest,ServerRuntimeInspectionTest,ExecutionWorkerSemanticParityTest
mvn -B -ntp -fae -pl att-engine,att-cli,att-worker,att-server -am \
  -Dtest="$engine_tests,$entry_tests,$server_tests" \
  -Dsurefire.failIfNoSpecifiedTests=false -Datt.skipFrontendUnitTests=true test
```

本機 reactor 共通過 454 項，零失敗、錯誤或略過。Engine 377、Remote 10、CLI 14、Worker 14、Server 39。GitHub CI 對 Java 8 與 Linux 的結果見上方原提交 run。

### 使用原發佈 WAR

指定已驗證的 WAR，重用 `ServerWarUiIT`。測試從 reactor 的 class 目錄組裝隔離的 Worker 測試 JAR，故要以發佈版 short SHA 設定資源過濾。第一次未設 `att.gitCommit` 時，測試 Worker 報 `unknown`，WAR 啟動時正確拒絕該 Worker，兩個路由因 context 未啟動而回 404。以下命令指定相同 build identity 並覆寫生成資源後通過。

```sh
war=/absolute/path/to/server/att-server-4.2.11.war
methods='packagedWarPublishesRunAndMultiWorkloadLoadArchives+packagedWarServesAuthenticatedUiAssetsUnderNonRootContext'
mvn -B -ntp -pl att-server,att-worker -am -Dtest="ServerWarUiIT#$methods" \
  -Datt.server.war="$war" -Datt.gitCommit=fa0f01d -Dmaven.resources.overwrite=true \
  -Dsurefire.failIfNoSpecifiedTests=false -Datt.skipFrontendUnitTests=true test
```

本機兩項皆 PASS。範圍包括 `/tools/att` 的認證及 API、Flow 來源／檔案依賴投影、缺檔 Flow 診斷、RUN 與多 workload LOAD archive。再用同一發佈 WAR 與 Local 套件執行下列同目標 Server 煙測。

### 同一 Flow 的 Server Validate、RUN、DEBUG、LOAD

使用上表的原發佈 WAR 與相符 Local 套件，將 WAR 部署到隔離 loopback Tomcat。下列結果在 Tomcat 10.1.24、macOS arm64 和 JDK 17 取得。以 `ATT_HOME` 指向解開的 Local 套件，使用分開的 Runtime Config、Server data 和測試 package 目錄。啟用 `server.inspection.enabled` 與 `server.inlineLoad.enabled`，將 package 註冊為 `golden524`。使用測試 Realm 的 `ATT_USER` 身份，POST 帶同源 Origin。部署和驗證依現有操作指南。 [Server 部署](../operations/server-deployment.zh.md) · [Server API](../interfaces/server-api/execution.zh.md)

Runtime Config 使用 `att-config/v2.13`、`environment: SIT` 和 `environments: {SIT: {}}`。在註冊的 package 下建立以下 fixture。它只寫 log，兩個 locator 刻意指向同一 payload。

```sh
mkdir -p "$package_root/templates/flows/golden" "$package_root/templates/flows/payload"
printf '%s\n' 'schemaVersion: att-package/v1' > "$package_root/package.yaml"
cat > "$package_root/templates/flows/golden/flow.yaml" <<'YAML'
schemaVersion: att-flow/v3.6
id: golden.server.v1
name: Server Golden
description: Isolated same-target RUN DEBUG LOAD
actions:
  payload: {type: flow, use: golden.payload.v1}
YAML
cat > "$package_root/templates/flows/payload/flow.yaml" <<'YAML'
schemaVersion: att-flow/v3.6
id: golden.payload.v1
name: Golden Payload
description: Compare the two authored locator forms
actions:
  rooted: {type: log, message: '&{templates/flows/payload/marker.txt}'}
  relative: {type: log, message: '&{./marker.txt}'}
YAML
printf '%s\n' 'GOLDEN-524 value=${EXEC.INPUT.value}' > "$package_root/templates/flows/payload/marker.txt"
```

以下各路徑相對於 `/tools/att/api/v1`，POST 使用 JSON。同一測試身份完成驗證、draft、提交與 artifacts 查詢。

1. `GET /version` 核對 `version=4.2.11`、`gitCommit=fa0f01d`、`inlineLoadEnabled=true`。
2. `GET /packages/golden524/resources?type=flow&environment=SIT` 取得 `logicalId=golden.server.v1` 的 `resourceId`。將該資源 ID 用於 `POST /validation` 的 `target`。其餘欄位為 `{"command":"validate","targetKind":"flow","packageId":"golden524","environment":"SIT"}`。預期 200、`overallStatus=PASS`、`exitCode=0`。在此基準直接傳 canonical ID 會得到 `ATT-VALIDATION-TARGET-INVALID`。
3. 使用下列 JSON 建立三個 draft。預期各回 201。將回傳的 `draftId` 和 `packageId: golden524` 送到對應的 `POST /jobs/run`、`POST /jobs/debug`、`POST /jobs/load`。預期各回 202 與不同 Job ID。

`POST /drafts/run`

```json
{"schemaVersion":"att-execution/v1","executionType":"run","packageId":"golden524","environment":"SIT","target":{"type":"flow","id":"golden.server.v1"},"input":{"inputs":{"value":"golden524-run"}},"options":{"debug":false}}
```

`POST /drafts/debug`

```json
{"packageId":"golden524","environment":"SIT","target":{"type":"flow","id":"golden.server.v1"},"input":{"inputs":{"value":"golden524-debug"}}}
```

`POST /drafts/load`

```json
{
  "packageId": "golden524",
  "environment": "SIT",
  "scenario": {
    "schemaVersion": "att-load/v1.9",
    "workloads": [{
      "id": "golden524",
      "target": {"type": "flow", "id": "golden.server.v1"},
      "inputs": {"value": "golden524-load"},
      "load": {"users": 1, "duration": "2s"},
      "execution": {"thinkTime": "100ms"}
    }],
    "evidence": {"mode": "all"}
  }
}
```

4. 在 `GET /jobs/<jobId>` 等待終態。保存 `GET /jobs/<jobId>/result`，核對 `job.status=PASS` 與 `result.exitCode=0`。在 `GET /jobs/<jobId>/artifacts/status` 等 `archiveStatus=READY`，再下載 `GET /jobs/<jobId>/artifacts/archive.zip`。比對各模式的 `case.log`，`rooted` 與 `relative` 都應輸出同一 `GOLDEN-524 value=golden524-<mode>`。LOAD 從 ZIP 的 samples 讀 case log，另檢查完成迭代大於零且 failure、runtime error、dropped 為零。
5. 要取得完整 Worker JSON，在隔離 fixture 的 `server.javaExecutable` 設定臨時轉送程式。讓 inspector／prewarm 呼叫直接 exec 真正的 Java。對 `ATT_WORKER_ROLE=execution`，先讀取 stdin 的第一個 JSON 行，以權限 0600 存至測試目錄的 `$ATT_WORKER_INSTANCE_ID.json`，將同一行及後續控制訊息傳給真正的 Java，維持 stdout 和 stderr，並在 Java 結束時用同一 exit code 結束轉送程式。以 `jobId` 比對捕獲的 request，核對 `command`、`expectedRevisionDigest` 和 RUN／DEBUG 的 `target`／`inlineDebugInput` 或 LOAD 的 `inlineLoadScenario`。Server 組裝及傳送位置為 `ServerRuntime.submit`、`workerRequestBytes` 和 Worker 啟動段。僅在無敏感資料的測試 package 擷取，完整 request 含本機路徑，供本機驗證用。

### 實測結果

四個 HTTP 路徑在同一 WAR／Worker 配對驗證成功。三個 Worker request 均含同一 package revision digest；相同 payload 的兩個 locator 在各自的 case log 產生相同 run-specific 值。

| 操作 | 實測 Job ID | 結果／封存位置 |
| --- | --- | --- |
| Validate | 同步回應 | HTTP 200，PASS／0 |
| RUN | `JEE4003648E584930` | PASS／0，`debug/flow-golden.server.v1/result.yaml` |
| DEBUG | `J73826BA378214EBA` | PASS／0，`debug/flow-golden.server.v1/result.yaml` |
| LOAD | `J0D023244062C49CA` | PASS／0，`load/load-1798121404467/load-summary.json`；17 completed、0 failure／runtimeError／dropped，report READY |

三個 archive 均達 READY。RUN 與 DEBUG 的相對路徑相同，各自屬於獨立 Job ZIP。LOAD ZIP 含可讀 case logs 和 report，另有一個候選項目依 archive policy 分類為 `unsupported_type`。本次審查另重跑 `FileExpressionResolverTest`、`PackageResourceResolverTest`、`ContextsTest`、`ContextPathPolicyTest`、`ExecutionBootstrapVariablesTest`、`FlowRuntimeTest`、`DebugEngineTest`，共 77 項全數通過。

### 驗收分工

| 狀態 | 負責方與證據 |
| --- | --- |
| 已測 | 本 PR 使用原發佈套件驗證 synthetic Flow 的 HTTP admission、Worker 輸入、終態與 artifacts，及本機短 Validate／LOAD 波動。FILE 越界拒絕重跑原有測試。 |
| 待驗收 | Owner 提供／批准去識別化代表性 Golden Package、對照 Template、受控 DB／MQ／HTTP／SSH 端點及 Linux 測試環境。維護者以既有案例重跑跨服務對照、pacing、p95、throughput、資源池和歷史／排程／取消。 |
| 待簽核 | Owner 驗收 Linux UAT、精確 4.2.11 baseline SHA／tag、正式效能門檻及 #522 Phase 0。#524 維持開啟，#525 須待 #522／#524 gate。 |
