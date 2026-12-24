# #524 ATT 4.2.11 調用鏈與 Golden 回歸基準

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

- `DebugEngine.resolveTarget` 把 Flow／Tool 包成一個 `debugFlow`／`debugTool` Action 的 `StageTemplate`，建立合成 Case／Stage 並由 `StageTemplateRunner` 執行。File 表達式使用實際來源目錄。
- `LoadTargetResolver` 建立 `loadFlow`／`loadTool` wrapper。`LoadExecutionContextAdapter` 建立 iteration Case／Stage。`IterationExecutor` 固定 Flow 可達圖與執行計劃，在既有 LOAD helper 資源上執行。
- `StageTemplateRunner.executeFlow` 亦將每個巢狀 Flow 的動作包成 StageTemplate body，再遞迴呼叫同一執行器。`FileExpressionResolver.snapshotForLoadFlow` 有特別處理，以區分指向同一來源檔的合成 wrapper 和真正的 Flow；`CompiledExecutionPlan` 亦接收目前的 StageTemplate。移除 wrapper 時，這些呼叫端要一起適配。
- 優先保留 `StageTemplateRunner` 內已有的動作執行、狀態聚合與資源處理，待 Flow 路徑驗證後才刪除 authored Template loader 和 wrapper。分清 `TemplateRenderer` 的 File／文字渲染和 Stage Template 執行，並保留 LOAD 的 `LoadTemplateCatalog` 預設工作負載，兩者仍有現行用途。

### 必須維持的可觀察行為

- `FlowRegistry` 以 canonical Flow ID 解析巢狀呼叫。`CaseRuntimeContext.beginFlow/finishFlow` 切換並還原 `EXEC.ACTIONS`；`EXEC.VARS` 是顯式跨 scope 發佈途徑。保留 `runWhen`、停止／繼續、重試、`ActionExecutionResult`、診斷及巢狀證據。Flow 呼叫輸出仍有 `status`／`success`；ERROR／INVALID 可帶型別診斷。
- 保留 `EXEC.INPUT` 的型別與明確 null、`EXEC.VARS` bootstrap、模式適用的 sidecar／覆寫順序。Testdata 先解析，bootstrap 再求值；LOAD 的 testdata 還可參與 execution ID 初始化。輸出比對應保留狀態、型別、動作與受保護證據，排除 run ID、時間、工作目錄等每次執行會改變的值。
- `FrameworkConfigLoader` 裝載 package 與有效 environment。保留 `ToolInvoker` 的 package-owned standalone／grouped Tool、command／call 實作、cwd、超時及清理。DB 的 case transaction、MQ 連線、HTTP／SSH 資源與 LOAD 的 `LoadRunResources`／`LoadResourcePool` 各自維持現行生命週期與隔離。
- `FileExpressionResolver` 以描述檔所在目錄解析 `&{...}`，通過 `PackageResourceResolver` 的 package 邊界檢查；執行期字串不能升格為 locator。保留 LOAD 中現有的 File plan 快照，以及 `CaseExecutionLog`／結果檔的來源與路徑投影。
- `RuntimeConfigurationValidator`、`PackageValidator` 及 `LoadTargetValidator` 負責 schema 和語義檢查；`PackageResourceInspector` 供 Explorer、驗證及 draft 檢查，`executionRevisionDigest` 包含來源與有效配置。Server draft 提交會重查 revision，Worker dispatch 在有 `expectedRevisionDigest` 時再次驗證。另有 `PackageConfigurationSnapshots` 用於配置檢視的 fingerprint，與檔案表達式快照、workbook XML 及 JobExecutionSpec 是不同機制。

## 最小公開契約改動

| 建議 | 公開欄位與行為 |
| --- | --- |
| 刪除新執行的舊選項 | RUN 的 case／suite／batch 選取與 `suites`、`suiteDirectory`、`caseIds`、`tags`、`excludeTags`、`all`、`rerunFailed` 等 workbook 選取欄位；CLI `snapshot`、`--update-snapshot`；RUN／DEBUG／LOAD 的 authored `target.type: template`。 |
| 保留並適配 | `target.type/id` 中的 Flow／Tool、`packageId`、`environment`、型別化 input／vars、`draftId`／revision、Job 結果及 LOAD scenario 的 Flow／Tool 工作負載、mix、政策與輸出。從現有 `att-flow/v3.6`、RUN 定義和 LOAD 驗證規則作最小必要調整。 |
| 歷史唯讀 | 保留現存 template／case 型別字串、Stage／Case 證據、既有 Job、archive、workbook 與 schedule／replay 來源記錄供顯示、查詢、匯出。舊 target 的新提交、排程觸發與重播共用支援檢查。 |

## Golden fixture 與證據來源

| 驗證面向 | 重用案例 |
| --- | --- |
| Template／Flow 行為等價 | `FlowRuntimeTest.movingRenderActionIntoFlowKeepsCaseExpressionsAndResultUnchanged`；`LoadCrossModeTest.sameTemplateFlowAndToolRunWithCanonicalInputInTestcaseDebugAndLoad`；`PackageManifestExecutionTest` 的兩個等價 package。 |
| 巢狀 scope／失敗與輸入 | `FlowRuntimeTest` 的 nested、skip、stop／continue、retry；`DebugEngineTest` 的 sidecar、explicit null、typed override、bootstrap；`TestdataRuntimeTest` 的 typed selection、scope、環境 descriptor 覆蓋。 |
| File／來源檢查 | `FileExpressionResolverTest.descriptorRelativeParentInsideRootIsAllowedButOutsideRootIsRejected` 和 `directFlowLoadSnapshotTraversesTheActualFlowBehindItsSyntheticWrapper`；`PackageResourceResolverTest`、`PackageValidatorTest`；`ServerRuntimeInspectionTest` 的 stale draft／安全來源投影。 |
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

同一發佈 JAR 內的 `att.worker.WorkerMain` 另以 `java -Datt.home="$ATT_HOME" -cp 'lib/*' att.worker.WorkerMain` 直送 `att-worker/v1` JSON。RUN 和 DEBUG 用 `target: {type: flow, id: common.compose.v1}`、相同 debug input 及獨立 ID；LOAD 指定 `scenario: load/issue524.yaml`。三個程序均 exit 0，各有一則 `type: RESULT`、`status: PASS`。這個試驗覆蓋發佈 Worker process boundary。Server HTTP 入口另由 WAR 測試覆蓋。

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

本機兩項皆 PASS。範圍包括 `/tools/att` 的認證及 API、Flow 來源／檔案依賴投影、缺檔 Flow 診斷、RUN 與多 workload LOAD archive。使用同套件比對的正向 Flow RUN／DEBUG／LOAD 是上述 Local／Worker 測試。代表性 package 的 Server Flow 正向操作與跨服務效能採樣仍需 owner 測試環境及 Phase 0 驗收。
