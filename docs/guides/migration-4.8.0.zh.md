# 4.8.0 候選版手工遷移指南

[English](migration-4.8.0.md) · [4.8.0 開發計畫](../system-design/4.8.0-development-plan.zh.md)

**狀態：**本指南與 fixtures 對應尚未發行的 4.8.0 候選版。原 Package 和 workbook 保持不變。請複製到獨立工作目錄，並使用非生產環境。

本指南包含兩個手工步驟：

1. 把 `att-template/v3.6` 定義轉成 `att-flow/v3.6`。
2. 把符合條件的單 Stage Excel/Sidecar 群組轉成綁定一個固定 Flow 的 `att-testcase/v1` Definition。

內容以實際支援行為為準，不會產生遷移結果，也不承諾自動或無損轉換。範例 Package 已去識別，只讀本機檔案，並用本機 per-Case receipt Tool；不呼叫真實業務服務。

## Worked example 檔案

[Legacy Package](../../examples/migrations/v4.8.0/legacy-package/) 和 [Native Package](../../examples/migrations/v4.8.0/native-package/) 使用相同兩個工作表的 [workbook](../../examples/migrations/v4.8.0/legacy-package/testcase/migration.xlsx)、payload、SQL 文字、Tool scripts 和 nested Flow。兩份 workbook 位元組完全相同。[Runtime config](../../examples/migrations/v4.8.0/runtime/config.yaml) 位於兩個 Package root 以外。

Legacy Sidecar 把 Hong Kong 和 Overseas 工作表分到不同群組。每組只有一個 required Stage。Template selector 儲存 YAML map，包含觀察到的 `ExpectedCtStus`、`cinNo` 和 `ExpectedResult` 欄位。兩份 Native Definition 各自綁定一個 canonical Flow ID，保留 Case ID、來源順序、tags 和實體 workbook 列。

## 修改 Package 前

1. 將 Package、workbook、Sidecar 和 runtime config 複製至獨立工作目錄。原 workbook 和 sidecar 位元組不變。
2. 記錄原檔 hash 和 mode。保留 payload、SQL、Tools、Helper descriptors、Testdata、environment overrides、歷史 Jobs 和 external config root。
3. 分開 Package root 與 runtime-config root。config 中相對於 package 的 resource 目錄，仍以所選 Package 為根解析。
4. 修改前用實際 4.2.11 package 驗證副本。不要對真實業務 endpoint 執行 fixture。
5. 建立對照表，列出每個舊 Template 名稱／路徑、workbook 群組和來源列，以及新 Flow ID 和 qualified Native Case ID。

Fixture 的舊 Case ID 為 `migration.hk.HK01`、`migration.hk.HK02`、`migration.overseas.OS01` 和 `migration.overseas.OS02`。Native Definition ID 為 `migration.hk` 和 `migration.overseas`；再加 record suffix 後會得到相同的 qualified ID。

## Template 轉 Flow

Fixture 把 `templates/LEGACY_HK/template.yaml` 對應至 `migration.hk.v1`，把 `templates/LEGACY_OVERSEAS/template.yaml` 對應至 `migration.overseas.v1`。兩者保留 Unicode display name。每個 Flow 保留有序檔案讀取、nested Flow 和有條件的本機 Tool effect。先由 `assign` Action 初始化 `EXEC.VARS.overlayValid`，再由 `set` Action 檢查並 assertion typed status mapping，最多重試兩次，之後執行 cleanup 和最後的 log。payload 和 SQL 都是 Package 內唯讀檔案。

在 `templates/LEGACY_HK/` 下的 descriptor 中，`&{./request.yaml}` 讀取同目錄檔案，`&{../../sql/lookup.sql}` 從 descriptor 目錄回到 Package root 下的檔案。位於 `templates/flows/migration/hk/` 的 Flow descriptor 使用 `&{./request.yaml}` 和 `&{../../../../sql/lookup.sql}`。不帶 `./` 或 `../` 的 locator 以 canonical Package root 為基準。請確認每個相對路徑的 canonical target；任何越出 Package root 的 parent path 都會被拒絕。

| Legacy reference | 手工 Flow 調整 |
|---|---|
| Template 有序 Actions | 依序保留於 Flow 的 `actions` map。 |
| Template 或 Stage input | 把值映射至 Case 的 `EXEC.INPUT`；明確發布的可變狀態使用 `EXEC.VARS`。 |
| `META.TEMPLATE.id` | 沒有 alias。舊值可以是 Template display name；若要保留這段文字，請以明確 constant 或 typed input 傳入。只有需要實際解析後的頂層 target 時才用 `META.TARGET.id`；worked example 中兩者不同。在 Flow call 內，使用作用中的 `META.FLOW.id`。 |
| `META.TEMPLATE.path` | 沒有 runtime alias。保留靜態且位於 Package 內的檔案引用，或明確提供 author-side path value。 |
| 即時的 `CASE.STAGES.*` | Native Case 沒有對應的即時 Stage state。必要的業務值移入 typed Case input，並使用一般 Action result。歷史 Stage 記錄仍是歷史 evidence。 |
| Nested Flow | 保留 canonical `use: <flow-id>` call，並驗證 input 和 scope。 |
| Retry、assertion、continuation 和 rollback policy | 只保留 active Action／resource contract 支援的語義。除非外部 Tool 具冪等性，否則不要重試會變更狀態的呼叫。DB transaction rollback 是 resource lifecycle policy，不能取代已完成 HTTP／MQ／SSH effect 的補償。 |

每次 Flow call 都有自己的 `EXEC.ACTIONS` scope，並暫時發布 `META.FLOW`。`EXEC.VARS` 按 active contract 共用。不要用虛構的 Template 標記替代已退役的 metadata。舊 expression 若沒有對應語義，先記錄並決定手工改法，再執行。

## 單 Stage Excel 和 Sidecar 轉 Native Case

Native Case 使用固定 Flow binding。Fixture 中 Hong Kong 工作表轉成 `testcase/hk/testcase.yaml` 和 `migration.hk.v1`；Overseas 工作表轉成 `testcase/overseas/testcase.yaml` 和 `migration.overseas.v1`。每份 Definition 指向同一份未更動 workbook 的其中一張表。

Native Case adapter 將舊 Template YAML cell 讀成 typed `DATA.selector`。Legacy selector map 會直接 overlay 到該 Stage 的 `EXEC.INPUT`；Native Flow 則在 `EXEC.INPUT.selector` 下讀取相同值。這是明確且可檢查的對照：

| Legacy effective Stage input | Native mapped input |
|---|---|
| selector-map `ExpectedCtStus` | `selector.ExpectedCtStus` |
| selector-map `cinNo` | `selector.cinNo` |
| selector-map `ExpectedResult` | `selector.ExpectedResult` |
| Stage `channel`、`enabled`、`payload` | top-level `channel`、`enabled`、`payload` |
| Case `caseName` 和 expected-value 欄 | top-level `caseName` 和 `expected` |

舊 loader 會把 selector-map keys（包括 `name`）複製到 Stage Context。Stage 的 `dataColumns` 會再加入 Stage values。如果 selector map 和 Stage `dataColumns` 同時提供同一 key，validation 會拒絕 Sidecar，不會自行選一個值。獨立的 [conflict fixture Package](../../examples/migrations/v4.8.0/legacy-conflict-package/) 刻意同時映射 `ExpectedResult`。請明確處理來源，再只寫一個 Native value 和一個 mapping；不可靜默丟棄任何一側。

能承載 map、list、boolean、number 或明確 null 的 Excel 欄位要標記 `(yaml)`。同時比較值與欄位是否存在。Fixture 有一列包含巢狀明確 null，另一列則沒有該 optional key。若 legacy loader 正規化出的值不同，先停下並記錄差異供手工決策；不可只依顯示文字相同就宣稱 parity。

每個符合條件的 sheet/group 使用一份 Native Definition，且每份只綁定一個 Flow。同一群組的 rows 若選擇不同 Template，只有能無損保留 identity、tags、順序和 provenance 時，才手工拆成不同 Definition。否則標記為不支援。一份 Definition 不代表多 Stage 或混合 Flow execution。

Native definition 將 workbook 保留為唯讀 Excel Data Source，並在 Case provenance 記錄 worksheet 和從 1 起算的實體來源列。原 workbook 寫入結果、layout／formula 保留及報表等價性延至 4.8.2。本次遷移不要加上 `report.template: sourceWorkbook`，也不要寫入來源 workbook。

## 驗證和執行副本

下列 runtime config 使用絕對路徑，並留在 Package root 外。將 `ATT_HOME` 指向正在驗證的解壓 package，將 `ATT_PACKAGE_ROOT` 指向相應 Package 副本。

固定的 4.2.11 baseline：

```sh
export ATT_HOME=/path/to/att-4.2.11-local
export ATT_PACKAGE_ROOT=/path/to/legacy-package-copy
"$ATT_HOME/att.sh" validate --config /path/to/runtime/config.yaml --env SIT --package
"$ATT_HOME/att.sh" run --config /path/to/runtime/config.yaml --env SIT \
  --suite testcase/migration.xlsx --format json
```

打包的 4.8.0 candidate 使用相同 external config path 和 Native Package 副本。目前 development build 仍使用 4.2.11 package label；請指向 release branch 產生的 exact candidate package：

```sh
export ATT_HOME=/path/to/candidate-local-package
export ATT_PACKAGE_ROOT=/path/to/native-package-copy
"$ATT_HOME/att.sh" validate suite testcase/hk/testcase.yaml \
  --config /path/to/runtime/config.yaml --env SIT --case migration.hk.HK01 --format json
"$ATT_HOME/att.sh" run suite testcase/hk/testcase.yaml \
  --config /path/to/runtime/config.yaml --env SIT \
  --case migration.hk.HK02 --case migration.hk.HK01 --format json
"$ATT_HOME/att.sh" run suite testcase/overseas/testcase.yaml \
  --config /path/to/runtime/config.yaml --env SIT --format json
```

重複的 Native selector 仍按來源順序執行。逐筆比較 legacy 和 Native 的 qualified ID、來源 sheet／row、tags、typed input mapping、有序 Actions、nested Flow output、assertions、最終 status 和受控 Tool output。忽略新產生的 Run／Execution ID 和時間。此 fixture 的 `set` Action assertion 設有兩次上限的 `retryOn: [ASSERTION]`，但本例首次即成功；既有 `FlowRuntimeTest` 覆蓋實際 retry。enabled row 會在該 Case 的 output directory 建立再刪除 receipt；disabled row 會 skip 這兩個 Tool Action。這示範本機受控 effect 的補償清理，沒有模擬 DB transaction rollback 或外部服務補償。請核對 receipt 清理和 artifact 中的 per-Case Action result。若執行在 cleanup 前失敗，只從該次 disposable test output 移除 fixture receipt，再調查原因。

Server/Worker 使用註冊好的 Package ID，並透過打包 Server URL 執行相同 Native validation 和 selected／suite RUN：

```sh
"$ATT_HOME/att.sh" validate suite testcase/hk/testcase.yaml \
  --server <test-server-profile> --package migration --env SIT \
  --case migration.hk.HK01 --format json
"$ATT_HOME/att.sh" run suite testcase/hk/testcase.yaml \
  --server <test-server-profile> --package migration --env SIT \
  --case migration.hk.HK02 --case migration.hk.HK01 --format json
```

分別驗證每個 sheet group。將 Server Job artifacts 與 Local per-Case result 對照；只使用受控 Tool 和 file fixtures，不連接 live service。

## Negative checks 和 rollback

- 驗證獨立的 conflict fixture Package。Validation 必須指出 selector-map 與 Stage-column 重複 key，而且不能呼叫任何一個 fixture Tool。
- 驗證 Native empty-source fixture，並指定未知 Case ID。兩者都必須在任何 Case Action 或 Tool effect 前失敗。
- [刻意無效的 multi-Stage/mixed-Flow fixture](../../examples/migrations/v4.8.0/native-package/testcase/invalid-multi-stage/testcase.yaml) 在同一份 Definition 放入兩個 Flow ID 和 Stage list。Native validation 會在 Actions 前拒絕。只有拆分為不同 Definition 並能對應每個 Case 後，才可手工遷移；對照表不得漏列來源 row。
- 保持 source Package、workbook、Sidecar 和原 config 不變。Rollback 時丟棄工作副本並回到已保留的來源。已部署變更則依 deployment 自身的 backup 流程還原先前 package/config。
- Review 後手工重新設定舊 schedules 和 LOAD targets；本指南不遷移它們。另行檢查歷史 Job evidence。

## Evidence 和已知界線

### 固定 artifact 和 build

4.2.11 baseline 是 commit `fa0f01dd6e66b6f3b23ba3628ace41fe3da402df`，release CI run [#2299](https://github.com/jxb8901/temp-driven-api-testing-tool/actions/runs/51590351048)。Package 來源和 hash 記錄於 [#524 baseline](../system-design/issue-524-flow-baseline.zh.md)。4.8.0 development candidate package 來自 commit `e139abcf0af58c5d42288fdb4ed9b253b6df2d73`；其 source tree hash `830ac758d4646b5112b74c6d0db42bc201bcd5e5` 與已合併至 `release/v4.8.0` 的 commit `fd68f3dbd052b31da7846565b888b0dd87c77120` 相同。

Candidate CI run [#2310](https://github.com/jxb8901/temp-driven-api-testing-tool/actions/runs/51752268583) 的八個 jobs 全部成功。組裝 Package 的 step 執行 `ATT_CI_SKIP_COVERED_TESTS=true ATT_UI_SERVER_PLAYWRIGHT=1 ./build.sh`，並上傳 `att-release-packages-51752268583-1`，SHA-256 為 `33eaddd93d6bfc07b9ca37e6679152120bad01dfc54a66c38896b0302be7eff7`。Packaged runtime 仍回報版本 `4.2.11` 和 commit `e139abc`，不是最終版本化 release archive。

| Artifact | SHA-256 |
| --- | --- |
| 4.2.11 Local JAR | `b5a2838e0db084c4e98839da4b1228bb5bc4354beb19590a10794622a25ac935` |
| 4.2.11 Server WAR | `8ef72c31e67ffe71398e65845d72ea5a3cbdd0f8183a76d7f36977371d234110` |
| Candidate Local JAR | `ebf5f625711b14bb9f198771ce8cb5a334b327f566ba78fd30949379974d0163` |
| Candidate Server WAR | `105cea31b1324a9b779adfa039cefbd7d4acad79195c9d2e638dea4dc43166aa` |
| 兩份共用 source workbook | `f000c04a6ca98105cffbc1b3477941a6254df82c6371761d2d0c4939fcf10090` |

Packaged Local commands 使用 `att.sh validate --config <external-config> --env SIT --package`，再執行 `att.sh run --config <external-config> --env SIT --suite testcase/migration.xlsx --format json`。Native Package 使用 `att.sh validate suite testcase/hk/testcase.yaml` 和 `att.sh run suite <definition> --case <id> ... --format json`。外部測試環境使用 OpenJDK `17.0.21.0.3`；Server/Worker 使用 Tomcat `10.1.24` 和匹配的 Local archive。

### Local 和 Server/Worker 配對結果

負向 fixture 分開後，baseline Package validation 通過。Legacy workbook RUN 的四筆均為 PASS：`migration.hk.HK01`、`migration.hk.HK02`、`migration.overseas.OS01`、`migration.overseas.OS02`；實體列為 2、3、2、3。獨立 conflict Package 因重複 `ExpectedResult` 以 `ATT-STG-001` validation fail；validation 沒有執行 fixture Tools。

Native Local Package 的兩個 sheet group 各自完成選中 validation 和 RUN，都是 2/2 PASS；另有單筆 `migration.hk.HK01` RUN (1/1 PASS)。即使 selector 反向傳入，結果仍依來源列順序回傳。Server/Worker 以註冊的 `migration` Package 和 packaged WAR API 執行：baseline legacy suite validation/RUN 回傳相同四個 ID 和 rows (4/4 PASS)；candidate Native 兩組 validation/RUN 各回傳兩個 ID 和 rows (每組 2/2 PASS)，另有 HK01 單筆 RUN (1/1 PASS)。Server Job artifacts 的 Case ID 和實體列相符。每個 enabled Case 都完成受控 receipt 寫入與清理；artifact 中沒有留下 receipt。

兩份 workbook 的 SHA-256 相同。比較包含 `ExpectedCtStus`、`cinNo`、`ExpectedResult`、typed nested values、tags 和 sheet/row provenance。HK01 保留巢狀明確 `note: null`；Overseas OS01 保留未提供的 `note` key。空 Native input、未知 Case selection 和 invalid multi-Stage/mixed-Flow Definition 都在 RUN dispatch 前失敗。Server validation 拒絕這些輸入，也沒有啟動 execution Worker。

### 預期 evidence 差異和限制

配對結果顯示需要手工處理的 metadata 差異。Legacy `${META.TEMPLATE.id}` 輸出 Template display name `香港付款樣本`；Native `${META.TARGET.id}` 輸出 `migration.hk.v1`。在 nested Flow 內，`META.FLOW.id` 都是 `migration.inspect.v1`，但 `META.FLOW.depth` 由 1 變成 2，`META.TARGET.id` 由 Case ID 變成固定 Flow ID。若要舊 Template name，不可用 `META.TARGET.id` 代替。Legacy provenance 的 `workbookId` 為 `migration`、group 為 `hk`；Native 保留 qualified ID 和實體列，但 group 回報 Definition ID，也沒有 workbook ID。這些是明確 mapping 差異，不表示結果逐 byte 相同。

保留的 #535 packaged smoke 亦在相同 candidate source tree 上通過直接 Flow 和 Tool DEBUG/RUN/LOAD。LOAD result 和 report 通過，但 archive summary 記錄一個 unsupported-type artifact omission；不能據此宣稱 artifact 完全等價。本指南不宣稱整個 Package 等價、不宣稱從本文件分支重建過 release package、不宣稱已完成 #528/#529 final candidate 驗證，也不連接真實 DB/MQ/HTTP/SSH 服務。#528/#529 需用 final candidate 重建並重跑配對比較。
