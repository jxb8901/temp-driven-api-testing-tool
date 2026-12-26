# 4.8.0 候選版手工遷移指南

[English](migration-4.8.0.md) · [4.8.0 開發計畫](../system-design/4.8.0-development-plan.zh.md)

**狀態：**本指南與 fixtures 對應尚未發行的 4.8.0 候選版。原 Package 和 workbook 保持不變。請複製到獨立工作目錄，並使用非生產環境。

本指南包含兩個手工步驟：

1. 把 `att-template/v3.6` 定義轉成 `att-flow/v3.6`。
2. 把符合條件的單 Stage Excel/Sidecar 群組轉成綁定一個固定 Flow 的 `att-testcase/v1` Definition。

內容以實際支援行為為準，不會產生遷移結果，也不承諾自動或無損轉換。範例 Package 已去識別，只讀本機檔案，並用本機 per-Case receipt Tool；不呼叫真實業務服務。

## Worked example 檔案

[Legacy Package](../../examples/migrations/v4.8.0/legacy-package/) 和 [Native Package](../../examples/migrations/v4.8.0/native-package/) 使用相同兩個工作表的 [workbook](../../examples/migrations/v4.8.0/legacy-package/testcase/migration.xlsx)、payload、SQL 文字、Tool scripts 和 nested Flow。兩份 workbook 位元組完全相同。[Runtime config](../../examples/migrations/v4.8.0/runtime/config/config.yaml) 位於兩個 Package root 以外。

Legacy Sidecar 把 Hong Kong 和 Overseas 工作表分到不同群組。每組只有一個 required Stage。Template selector 儲存 YAML map，包含觀察到的 `ExpectedCtStus`、`cinNo` 和 `ExpectedResult` 欄位。兩份 Native Definition 各自綁定一個 canonical Flow ID，保留 Case ID、來源順序、tags 和實體 workbook 列。舊 display name 是 `香港付款樣本` 和 `海外付款樣本`；手工編寫的 Native 名稱是 `香港付款流程` 和 `海外付款流程`。保留 Unicode 支援，但有意更改了實際名稱文字。

## 修改 Package 前

1. 將 Package、workbook、Sidecar 和 runtime config 複製至獨立工作目錄。原 workbook 和 sidecar 位元組不變。
2. 記錄原檔 hash 和 mode。保留 payload、SQL、Tools、Helper descriptors、Testdata、environment overrides、歷史 Jobs 和 external config root。
3. 分開 Package root 與 runtime-config root。config 中相對於 package 的 resource 目錄，仍以所選 Package 為根解析。
4. 修改前用實際 4.2.11 package 驗證副本。不要對真實業務 endpoint 執行 fixture。
5. 建立對照表，列出每個舊 Template 名稱／路徑、workbook 群組和來源列，以及新 Flow ID 和 qualified Native Case ID。

Fixture 的舊 Case ID 為 `migration.hk.HK01`、`migration.hk.HK02`、`migration.overseas.OS01` 和 `migration.overseas.OS02`。Native Definition ID 為 `migration.hk` 和 `migration.overseas`；再加 record suffix 後會得到相同的 qualified ID。

## Template 轉 Flow

Fixture 把 `templates/LEGACY_HK/template.yaml` 對應至 `migration.hk.v1`，把 `templates/LEGACY_OVERSEAS/template.yaml` 對應至 `migration.overseas.v1`。Native 名稱 `香港付款流程` 和 `海外付款流程` 保留 Unicode，但不是舊名稱的文字副本。每個 Flow 保留有序檔案讀取、nested Flow 和有條件的本機 Tool effect。先由 `assign` Action 初始化 `EXEC.VARS.overlayValid`，再由 `set` Action 檢查並 assertion typed status mapping，最多重試兩次，之後執行 cleanup 和最後的 log。payload 和 SQL 都是 Package 內唯讀檔案。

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

Case 和 Stage 的同名 key 遵循另一條規則。Workbook 內 Case-level 的 `channel` 和 `payload` 可以與 Stage 同名；Stage 的 `dataColumns` 會在該 Stage 中覆蓋 `EXEC.INPUT` 內的 Case 值，Stage 結束後還原 Case 值。Worked fixture 刻意設為不同 typed values：Case `channel: "case/HK01"` 和 `payload: {origin: case, amount: 912}`，Stage 則是 `channel: local` 和 `payload: {amount: 12, enabled: true, note: null}`。`caseChannelSource` 和 `casePayloadSource` 讓兩個原始 Case 值仍可檢查。Legacy Tool argument 及 `effectiveChannel`／`effectivePayload` log 必須顯示 Stage 值。Native Definition 把相同來源欄映射到 `caseChannelSource`／`casePayloadSource`，再把 Stage 欄映射到 `channel`／`payload`；這是明確的手工選擇，可保留兩邊來源及舊執行中的有效 winner。

能承載 map、list、boolean、number 或明確 null 的 Excel 欄位要標記 `(yaml)`。同時比較值與欄位是否存在。Fixture 有一列包含巢狀明確 null，另一列則沒有該 optional key。`ScalarNull(yaml)` cell 使用 YAML null token `~`；另一個已映射的 `BlankScalar` cell 則留空。在兩個固定 package 中，純文字 `null` 會在 YAML parsing 前被共同 blank-marker normalization 當成空白，所以結果是仍存在的 String `""`。`~` 會交給 YAML parser：4.2.11 Legacy loader 把解析成 scalar null 的 document 轉成仍存在的 String `""`，Native 則保留為仍存在的 null。兩邊已映射的空白 cell 都是仍存在的 String `""`。兩邊都會保留巢狀 `note: null` 和未提供的 `note` 之差異。

| Source cell | 固定 4.2.11 Legacy 有效值 | Native 有效值 | 手工決定 |
|---|---|---|---|
| mapped blank cell | 存在的 String `""` | 存在的 String `""` | 不變。 |
| `(yaml)` cell 為純文字 `null` | 存在的 String `""` | 存在的 String `""` | 共用 blank-marker normalization 先於 YAML parsing。 |
| `(yaml)` cell 使用 YAML null token `~` | 存在的 String `""` | 存在的 null | 本 fixture 記錄語義變更。若要在另一份工作副本保留舊有效行為，將作者提供的空白 cell 映射至 Native input；原 workbook 不變，並記錄額外 mapping。 |
| nested `note: null` | 存在的 null | 存在的 null | 保留 typed null。 |
| nested `note` 未提供 | 不存在 | 不存在 | 保留不存在；不要插入 null。 |

每個符合條件的 sheet/group 使用一份 Native Definition，且每份只綁定一個 Flow。同一群組的 rows 若選擇不同 Template，只有能無損保留 identity、tags、順序和 provenance 時，才手工拆成不同 Definition。否則標記為不支援。一份 Definition 不代表多 Stage 或混合 Flow execution。

Native definition 將 workbook 保留為唯讀 Excel Data Source，並在 Case provenance 記錄 worksheet 和從 1 起算的實體來源列。原 workbook 寫入結果、layout／formula 保留及報表等價性延至 4.8.2。本次遷移不要加上 `report.template: sourceWorkbook`，也不要寫入來源 workbook。

### 直接 Flow smoke

`migration.hk.v1` 和 `migration.overseas.v1` 是已遷移的 Case Flow；其 `recordEffect` call 讀取 `META.SOURCE.caseId`。沒有 Native Case source identity 時，不可原樣直接執行這兩個 target 或放入 LOAD。本 Native Package 因此另加一個無 resource 的 `migration.direct.v1` smoke Flow，以及 typed input fixture `templates/flows/migration/direct/debug.yaml` 和 `load/migration-direct.yaml`。它只執行 log Action，所以 RUN、DEBUG 和 bounded one-user/one-second LOAD 都不會呼叫外部服務。

設定 ATT_PACKAGE_ROOT 和外部 --config 後，Validate、RUN、DEBUG 均使用 canonical Flow ID。Validate 仍接受原有 encoded resource ID。

```sh
"$ATT_HOME/att.sh" validate flow migration.direct.v1 \
  --config "$RUNTIME_ROOT/config/config.yaml" --env SIT --format json
```

以下 candidate commands 實際均回報 PASS。RUN／DEBUG log 顯示 `label: run-debug-load-smoke`、整數 `count: 3`、boolean `enabled: true`，以及存在的 `optional: null`。Authored LOAD scenario 使用一個 VU、固定 100 ms think time、執行一秒；結果 PASS，9/9 iterations 成功且沒有 failure：

```sh
"$ATT_HOME/att.sh" run flow migration.direct.v1 \
  --config "$RUNTIME_ROOT/config/config.yaml" --env SIT \
  --input "$ATT_PACKAGE_ROOT/templates/flows/migration/direct/debug.yaml" \
  --run-id migration-direct-run --format json
"$ATT_HOME/att.sh" debug flow migration.direct.v1 \
  --config "$RUNTIME_ROOT/config/config.yaml" --env SIT \
  --input "$ATT_PACKAGE_ROOT/templates/flows/migration/direct/debug.yaml" \
  --debug-id migration-direct-debug --format json
"$ATT_HOME/att.sh" load load/migration-direct.yaml \
  --config "$RUNTIME_ROOT/config/config.yaml" --env SIT --format json
```

這是手工編寫且可直接執行的相容 Flow smoke，不是轉換 Template Debug input，也不遷移既有 LOAD scenario。LOAD 使用 `att-load/v1.9` 和既有 scheduler。

## 驗證和執行副本

下列 runtime config 使用絕對路徑，位於 Package root 外的 `$RUNTIME_ROOT/config/config.yaml`。將 `ATT_HOME` 指向正在驗證的解壓 package，`ATT_PACKAGE_ROOT` 指向相應 Package 副本，`RUNTIME_ROOT` 指向外部 `config/` 目錄的父目錄。

固定的 4.2.11 baseline：

```sh
export ATT_HOME=/path/to/att-4.2.11-local
export ATT_PACKAGE_ROOT=/path/to/legacy-package-copy
"$ATT_HOME/att.sh" validate --config "$RUNTIME_ROOT/config/config.yaml" --env SIT --package
"$ATT_HOME/att.sh" run --config "$RUNTIME_ROOT/config/config.yaml" --env SIT \
  --suite testcase/migration.xlsx --format json
```

候選套件使用同一個外部設定路徑及 Native Package 副本。以 att.sh version 核對 4.8.0-rc.1。下方早期的配對紀錄使用標示為 4.2.11 的開發建置。

```sh
export ATT_HOME=/path/to/candidate-local-package
export ATT_PACKAGE_ROOT=/path/to/native-package-copy
"$ATT_HOME/att.sh" validate suite testcase/hk/testcase.yaml \
  --config "$RUNTIME_ROOT/config/config.yaml" --env SIT --case migration.hk.HK01 --format json
"$ATT_HOME/att.sh" run suite testcase/hk/testcase.yaml \
  --config "$RUNTIME_ROOT/config/config.yaml" --env SIT \
  --case migration.hk.HK02 --case migration.hk.HK01 --format json
"$ATT_HOME/att.sh" run suite testcase/overseas/testcase.yaml \
  --config "$RUNTIME_ROOT/config/config.yaml" --env SIT --format json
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

分別驗證每個 sheet group。將 Server Job artifacts 與 Local per-Case result 對照；只使用受控 Tool 和 file fixtures，不連接 live service。Local 和 Server 都從 Package 外載入此 config。本 fixture 沒有配置相對於 shared config root 的 DB／MQ／HTTP／SSH Helper descriptor；這類 external helper descriptor 的 path resolution 尚未驗證，遷移前要依實際 helper contract 另行確認。

## Negative checks 和 rollback

- 驗證獨立的 conflict fixture Package。Validation 必須指出 selector-map 與 Stage-column 重複 key，而且不能呼叫任何一個 fixture Tool。
- 驗證 Native empty-source fixture，並指定未知 Case ID。兩者都必須在任何 Case Action 或 Tool effect 前失敗。
- [刻意無效的 multi-Stage/mixed-Flow fixture](../../examples/migrations/v4.8.0/native-package/testcase/invalid-multi-stage/testcase.yaml) 在同一份 Definition 放入兩個 Flow ID 和 Stage list。Native validation 會在 Actions 前拒絕。只有拆分為不同 Definition 並能對應每個 Case 後，才可手工遷移；對照表不得漏列來源 row。
- 保持 source Package、workbook、Sidecar 和原 config 不變。Rollback 時丟棄工作副本並回到已保留的來源。已部署變更則依 deployment 自身的 backup 流程還原先前 package/config。
- Review 後手工重新設定舊 schedules 和 LOAD targets；本指南不遷移它們。另行檢查歷史 Job evidence。

### Server 切換及回復

先停止接收新提交並暫停排程。等待排隊中和執行中的 Job 完成，或取消後確認 Worker 已清理資源。將 Server 資料庫、產物、套件、外部設定和相應版本的執行檔一併備份。在停用派發的隔離副本上測試還原。

重啟後，分開核對歷史紀錄和產物的存取權限，以及重播行為。舊 Template 和 workbook Job 只供查閱。再次重啟並確認受影響的排程仍暫停。檔案式 LOAD 須逐一對照原始定義中的 workload 和 mix 成員，尤其當已儲存的目標預覽缺漏或遭截短時。未能確認的排程保持停用。手動重建已審核的 Flow 或 Tool 排程，並核對首次受控執行。Native Case 僅支援驗證及 RUN。需要回復時，先停止派發，還原整套相應備份後才恢復流量。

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
| 兩份共用 source workbook | `fc41ffb633182207019656c5eafd4a1b35acdeeaffbf1439830cb0b052951760` |

Packaged Local commands 使用 `att.sh validate --config <external-config> --env SIT --package`，再執行 `att.sh run --config <external-config> --env SIT --suite testcase/migration.xlsx --format json`。Native Package 使用 `att.sh validate suite testcase/hk/testcase.yaml` 和 `att.sh run suite <definition> --case <id> ... --format json`。外部測試環境使用 OpenJDK `17.0.21.0.3`；Server/Worker 使用 Tomcat `10.1.24` 和匹配的 Local archive。

Paired run 在執行前複製 fixture inputs，並於 Local 和 Server/Worker 執行後比較 SHA-256 與 POSIX mode。下列每個 source 和 test copy 的 digest、mode 都沒有改變：

| Protected input | SHA-256 | Mode before → after |
|---|---|---|
| `legacy-package/testcase/migration.xlsx`（Native copy 位元組相同） | `fc41ffb633182207019656c5eafd4a1b35acdeeaffbf1439830cb0b052951760` | `0644 → 0644` |
| `legacy-package/testcase/migration.yaml` | `3a3491a6fa1eddedf2dbae9f46748df8ca08fefec98555d97b99d5b00d533a2c` | `0644 → 0644` |
| `legacy-package/testcase/migration.xml` | `2df3f67295f5cc6b05470323c65192d727ec8af8784f2b6d802aa90819e9b619` | `0600 → 0600` |
| `legacy-package/templates/LEGACY_HK/template.yaml` | `4edaa0078c0eaa400546f5ac2349f0a1342fc3d7fb0bcc137e14ec5e87bdc78b` | `0644 → 0644` |
| `legacy-package/templates/LEGACY_OVERSEAS/template.yaml` | `d24e7b9547509d94ab11d976a0a61e57ff7d00b3b62a49889163d7d358c95e99` | `0644 → 0644` |
| `legacy-package/tools/record-effect.sh`（Native copy 位元組相同） | `05455d918839a58fc31f08bcf21cd81d4746759594dddeba83e0e8cf661a5f37` | `0755 → 0755` |
| `native-package/testcase/hk/testcase.yaml` | `4f304e7814a34988837c7b944113b3a027774200b3073854bedbde56f80a78d3` | `0644 → 0644` |
| `native-package/templates/flows/migration/hk/flow.yaml` | `a72d53bfce74c12dd610e677379ba4ed12d48541b8e8a4c9e1411510ed4af36b` | `0644 → 0644` |
| `runtime/config/config.yaml`（兩個 Package 以外） | `d2c33e9fb144ae213bbce6f57ee75463cfd4de37d8adc2c56a8e73326129330f` | `0644 → 0644` |

### Local 和 Server/Worker 配對結果

負向 fixture 分開後，baseline Package validation 通過。Legacy workbook RUN 的四筆均為 PASS：`migration.hk.HK01`、`migration.hk.HK02`、`migration.overseas.OS01`、`migration.overseas.OS02`；實體列為 2、3、2、3。獨立 conflict Package 因重複 `ExpectedResult` 以 `ATT-STG-001` validation fail；validation 沒有執行 fixture Tools。

Native Local Package 的兩個 sheet group 各自完成選中 validation 和 RUN，都是 2/2 PASS；另有單筆 `migration.hk.HK01` RUN (1/1 PASS)。即使 selector 反向傳入，結果仍依來源列順序回傳。Server/Worker 以註冊的 `migration` Package 和 packaged WAR API 執行：baseline legacy suite validation/RUN 回傳相同四個 ID 和 rows (4/4 PASS)；candidate Native 兩組 validation/RUN 各回傳兩個 ID 和 rows (每組 2/2 PASS)，另有 HK01 單筆 RUN (1/1 PASS)。Server Job artifacts 的 Case ID 和實體列相符。每個 enabled Case 都完成受控 receipt 寫入與清理；artifact 中沒有留下 receipt。

配對 output 以不同值驗證合法的 Case-to-Stage override。下表列出的預期 Stage values 都與 Legacy 和 Native log 的實際輸出相符。Local 與 Server/Worker artifacts 都保留 Case source value，並將 Stage value 顯示為有效值；全部結果 PASS。實際 Action 順序為 `readRequest → readSql → nestedInspection → recordEffect → initializeOverlay → verifyOverlay → cleanupEffect → summarize`；disabled row 在相同位置 SKIPPED `recordEffect` 和 `cleanupEffect`。每個 enabled row 的 Tool output 都帶有實際 qualified Case ID 和有效 channel。四筆的 `verifyOverlay` 都第一次即 PASS。

| Case（實體 row） | 保留的 Case-level source | 有效 Stage input | Tool／assertion evidence |
|---|---|---|---|
| `migration.hk.HK01`（Hong Kong, 2） | `channel=case/HK01`; `payload={origin: case, amount: 912}` | `channel=local`; `payload={amount: 12, enabled: true, note: null}` | `recorded: migration.hk.HK01\tlocal`; `verifyOverlay` PASS; cleanup `removed: true`; Case PASS |
| `migration.hk.HK02`（Hong Kong, 3） | `channel=case/HK02`; `payload={origin: case, amount: 930}` | `channel=local`; `payload={amount: 30, enabled: false}` | `enabled=false`，Tool 和 cleanup SKIPPED; `verifyOverlay` PASS; Case PASS |
| `migration.overseas.OS01`（Overseas, 2） | `channel=case/OS01`; `payload={origin: case, amount: 808}` | `channel=remote`; `payload={amount: 8, enabled: true, nested: {flag: false}}` | `recorded: migration.overseas.OS01\tremote`; `verifyOverlay` PASS; cleanup `removed: true`; Case PASS |
| `migration.overseas.OS02`（Overseas, 3） | `channel=case/OS02`; `payload={origin: case, amount: 819}` | `channel=remote`; `payload={amount: 19, enabled: false}` | `enabled=false`，Tool 和 cleanup SKIPPED; `verifyOverlay` PASS; Case PASS |

Scalar fixture 的 `~` cell 在 Legacy 為存在的 String `""`、在 Native 為存在的 null；已映射 blank cell 在兩邊都是存在的 String `""`。巢狀 explicit null 和 absent nested key 亦一致。兩個 package root 外的 runtime config 都成功載入。本 fixture 沒有相對於該 shared config root 的 Helper descriptor，因此 external relative Helper path resolution 尚未驗證。

Server requests 使用 `http://127.0.0.1:<ephemeral-port>/tools/att/api/v1`。實際 `POST /validation` JSON bodies：

```jsonl
{"packageId":"migration","environment":"SIT","command":"validate","targetKind":"package"}
{"packageId":"migration","environment":"SIT","command":"validate","targetKind":"suite","target":"testcase/hk/testcase.yaml","caseIds":["migration.hk.HK02","migration.hk.HK01"]}
{"packageId":"migration","environment":"SIT","command":"validate","targetKind":"suite","target":"testcase/overseas/testcase.yaml","caseIds":["migration.overseas.OS02","migration.overseas.OS01"]}
{"packageId":"migration","environment":"SIT","command":"validate","targetKind":"suite","target":"testcase/hk/testcase.yaml","caseIds":["migration.hk.HK01"]}
```

實際 `POST /drafts/run` bodies 按 baseline、HK batch、Overseas batch、HK01 single 順序排列：

```jsonl
{"schemaVersion":"att-execution/v1","executionType":"run","packageId":"migration","environment":"SIT","selection":{"suites":["testcase/migration.xlsx"],"caseIds":["migration.overseas.OS02","migration.overseas.OS01","migration.hk.HK02","migration.hk.HK01"]},"options":{"debug":false,"failFast":false}}
{"schemaVersion":"att-execution/v1","executionType":"run","packageId":"migration","environment":"SIT","selection":{"suites":["testcase/hk/testcase.yaml"],"caseIds":["migration.hk.HK02","migration.hk.HK01"]},"options":{"debug":false,"failFast":false}}
{"schemaVersion":"att-execution/v1","executionType":"run","packageId":"migration","environment":"SIT","selection":{"suites":["testcase/overseas/testcase.yaml"],"caseIds":["migration.overseas.OS02","migration.overseas.OS01"]},"options":{"debug":false,"failFast":false}}
{"schemaVersion":"att-execution/v1","executionType":"run","packageId":"migration","environment":"SIT","selection":{"suites":["testcase/hk/testcase.yaml"],"caseIds":["migration.hk.HK01"]},"options":{"debug":false,"failFast":false}}
```

每個 draft 以 `POST /jobs/run` body `{"packageId":"migration","draftId":"<表格中的 Draft ID>"}` 啟動。

| Packaged Server/Worker run | Draft ID | Job ID | 回傳 Cases / rows | Artifact archive |
|---|---|---|---|---|
| 4.2.11 Legacy all | `R6713A9517EF54EA59D25EC1633E3F23B` | `J43D913F00B174ED4` | HK01/2, HK02/3, OS01/2, OS02/3 — 4/4 PASS | `/private/tmp/att-526-536-pair-review-20261226/baseline-legacy-all-artifacts.zip` |
| Candidate Native HK | `R50982FFE353C41DBAEED031D0FDEBBE5` | `J2EE6F58854CC43FF` | HK01/2, HK02/3 — 2/2 PASS | `/private/tmp/att-526-536-pair-review-20261226/candidate-native-hk-artifacts.zip` |
| Candidate Native Overseas | `R9A5210B0306B4A3498E1B82BB02B9025` | `J71A112125CB94732` | OS01/2, OS02/3 — 2/2 PASS | `/private/tmp/att-526-536-pair-review-20261226/candidate-native-overseas-artifacts.zip` |
| Candidate Native HK01 single | `R22EC856F4A274869B1D4EDB6D385187A` | `J05672F2458DF4C38` | HK01/2 — 1/1 PASS | `/private/tmp/att-526-536-pair-review-20261226/candidate-native-single-hk-artifacts.zip` |

兩份 workbook 的 SHA-256 相同。比較包含 `ExpectedCtStus`、`cinNo`、`ExpectedResult`、typed nested values、tags 和 sheet/row provenance。HK01 保留巢狀明確 `note: null`；Overseas OS01 保留未提供的 `note` key。空 Native input、未知 Case selection 和 invalid multi-Stage/mixed-Flow Definition 都在 RUN dispatch 前失敗。Server validation 拒絕這些輸入，也沒有啟動 execution Worker。

### 預期 evidence 差異和限制

配對結果顯示需要手工處理的 metadata 差異。Legacy `${META.TEMPLATE.id}` 輸出 Template display name `香港付款樣本`；Native `${META.TARGET.id}` 輸出 `migration.hk.v1`。在 nested Flow 內，`META.FLOW.id` 都是 `migration.inspect.v1`，但 `META.FLOW.depth` 由 1 變成 2，`META.TARGET.id` 由 Case ID 變成固定 Flow ID。若要舊 Template name，不可用 `META.TARGET.id` 代替。Legacy provenance 的 `workbookId` 為 `migration`、group 為 `hk`；Native 保留 qualified ID 和實體列，但 group 回報 Definition ID，也沒有 workbook ID。這些是明確 mapping 差異，不表示結果逐 byte 相同。

在 #527 前要求的 initial paired migration gate，已使用固定 4.2.11 baseline 和記錄中的 packaged `e139abc` candidate 完成；本指南的 Native Package 亦已直接通過 Flow validation、RUN、DEBUG 和 bounded LOAD。#528/#529 的獨立工作仍需重建 final release candidate 並重跑配對比較；這項未來 release check 不會阻擋 #527。保留的 #535 packaged smoke 亦在相同 candidate source tree 上通過直接 Flow 和 Tool DEBUG/RUN/LOAD。LOAD result 和 report 通過，但 archive summary 記錄一個 unsupported-type artifact omission；不能據此宣稱 artifact 完全等價。本指南不宣稱整個 Package 等價、不宣稱從本文件分支重建過 release package、不宣稱已完成 #528/#529 final candidate 驗證，也不連接真實 DB/MQ/HTTP/SSH 服務。
