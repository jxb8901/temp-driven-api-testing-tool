# ADR-0001：以 Flow 為核心的 Test Case 定義與解析模型

- **狀態：** Proposed（提案中，尚未接受為已實作契約）
- **日期：** 2026-11-20
- **適用範圍：** 以 Flow 為核心的 Native Case 編寫、解析、RUN 與 Legacy 相容性
- **Native Case 狀態：** ATT 4.6.2 已發布 Inline 與 Excel 解析、Studio 的 Package Change Set 編輯流程、Native Case RUN 與 Suite 選取，以及 Native Case 報表。
- **相關工作：** [Issue #388](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/388)、[Source Management #233](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/233)、[PR #386](https://github.com/jxb8901/temp-driven-api-testing-tool/pull/386)
- **英文主文件：** [ADR-0001](0001-flow-centric-testcase-resolution.md)
- **S10 相容性證據：** [Template–Flow–Stage 矩陣及 golden fixture](../system-design/template-flow-stage-compatibility.zh.md)

> **架構決策：** Test Case Definition 已將可重用的 Flow 綁定至 Data Source 與解析規則。長期模型可解析出 **0..m 個 Resolved Test Cases**。已發布的 RUN 契約執行選定的 Case；解析結果為零筆時，RUN 前會回傳驗證錯誤。Native Case 的 LOAD target 由後續工作處理。Case 解析與執行各有獨立的生命週期。

## 背景與問題

現有 ATT 的測試案例撰寫流程是「XLSX Workbook + `att-sidecar/v2.2` + 產生的 XML Snapshot → Testcase → Stage → Template → Action」，其中 Action 也可呼叫 Flow。雖然功能成熟，但作者需要理解太多相互重疊的概念，且 Excel 與 Testcase Source、報告版面耦合。

目前 `att-flow/v3.6` 已具備有序 Actions 與巢狀 Flow；Debug 可利用 `att-debug/v1.2` 的 Input 獨立執行 Flow；LOAD 已能重複執行 Flow、Template、Tool Target。因此下一代模型應**重用 Flow**，而不是另外發明 Steps 執行語言。

本文仍屬 **Proposed**，記錄架構方向及分階段實作範圍。目前的 default branch 包含 S03–S07 和 S12 的實作，包括 Native Case RUN、Excel source、Studio 編輯、implicit Suite、報告及 Default Package examples。這些程式已整合在 master，不是開啟中的 stacked PR。Native RUN 驗收（[#393](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/393)）已關閉。報告驗收（[#397](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/397)）及 S12 採納（[#413](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/413)）仍然開啟。共享編輯器部署驗收由獨立的 [#387](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/387) 跟進。S10/#398 只提供相容性分析和 golden fixture，不會改變 FrameworkEngine runtime semantics。Native LOAD target（[#418](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/418)）、進階 Testdata／generator（[#419](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/419)）、Debug interoperability（[#420](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/420)）及 Helper rollback／teardown 驗證（[#421](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/421)）均屬目標以外的後續工作。ADR approval 和 architecture closure 由獨立的 [#422](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/422) 跟進，不是發佈阻礙。

## 決策

### 精簡領域模型

| 概念 | 職責 | 是否為獨立的持久資源 |
| --- | --- | --- |
| **Action** | 一個操作或巢狀 Flow 呼叫 | Flow 內部 |
| **Flow** | 可重用、有序的 Actions、Assertions、錯誤及清理邏輯 | 是：`flow.yaml` |
| **Test Case Definition** | Flow 引用、Metadata、Data Source、資料映射與 Case ID 規則；後續版本可增加生成／過濾 | 是：`testcase.yaml` + 內嵌／引用資料 |
| **Data Source** | V1：Inline YAML 或 Excel 資料列；未來的版本化擴展可加入 ATT Testdata 或生成／轉換資料 | Definition 的一部分；不強制新增資源類型 |
| **Resolved Test Case**（Case Instance） | 已解析、具體、可識別和可選取的案例身份，以及 Flow／Input Binding | **不是**新的檔案或 Resource Type |
| **Test Suite** | 一個或多個 Definition 的 Resolved Cases 的選取或分組 | 預設可隱式形成，必要時才持久化 |
| **Case Execution** | Resolved Case 的一次實際執行及 Result／Evidence | Runtime Record／Artifacts |
| **LOAD Run／Iteration** | 整個負載 Job／選定 Target 的一次執行 | 既有 Scheduler／Iteration 模型 |
| **Debug Input** | 指定 Target 的臨時 Inputs／Vars | 現有 `debug.yaml`；不是自動發佈的 Test Case |

不引入獨立的 **Steps／Step Group Resource 或 DSL**。邏輯步驟直接是 Flow 中的 Action 或巢狀 Flow 呼叫。新的 `testcase.yaml` **直接引用一個入口 Flow**，自身不再包含一套 Template／Stage／Actions 定義。Expected Values 作為 Input，由 Flow Assertion 驗證；預設不另建 Test Case Assertion 語法。

### Case Resolution 與 Execution 分離

```text
Flow
  + Test Case Definition (testcase.yaml)
  + Data Source (V1: Inline | Excel；未來版本化擴展：其他來源)
  + Resolution Rules (V1: Mapping / Case ID；未來版本可增加展開／過濾)
                   |
                   v
            Case Resolution
                   |
          0..m Resolved Cases
                   |
          Suite / Target Selection
                   |
         RUN 或 LOAD Case Executions
```

`Resolve(Definition, ResolutionContext) → {ResolvedCase_1, ..., ResolvedCase_m}`

未來 Schema 版本或經獨立核准的版本化擴展可由 `n` 筆來源資料／規則產生 `m` 個 Cases。V1 不會過濾、展開或重排記錄：每筆來源記錄恰好產生一個 Resolved Case，並保留來源順序。沒有 Data Source 的單一 Inline Definition 會產生一個 `default` Case。例子：

| Data Source | n | Resolution | m |
| --- | ---: | --- | ---: |
| 沒有 Data Source 的單一 Inline Case（V1） | 1 | 使用 `default` ID | 1 |
| Inline 記錄（V1） | 3 | 保留來源順序；不過濾或展開 | 3 |
| Excel 靜態資料列（V1） | 100 | 保留來源順序；不過濾或展開 | 100 |
| 未來版本化來源／規則 | 1 | Boundary-value 展開 | 6 |
| 未來版本化來源／規則 | 100 | 過濾為 smoke | 20 |

空來源或未來規則若會解析出零個案例，必須在 RUN 前成為驗證錯誤；不得視為成功的空選取或全部 PASS。Resolution 不可呼叫業務 Tool 或執行 Flow Actions。

### 案例身份與重現性

必須區分：

- **Definition ID：** 例如 `fpp.transfer.boundary`，標識持久的案例定義。
- **來源記錄 ID：** Inline 記錄的 `recordId`，或 Excel 中由 `dataSource.caseId` 指定欄位的值；多筆來源必須提供，不可用行號代替。
- **Resolved Case ID：** 一個路徑安全段落，例如 `min_minus_1`，在 Definition 範圍內唯一。
- **Qualified Case ID：** `<definition-id>.<resolved-case-id>`，例如 `fpp.transfer.boundary.min_minus_1`。它是 Package 範圍的邏輯身份，不是檔案系統路徑，長度最多 255 個 ASCII 字元。
- **Execution／Iteration ID：** 每次實際執行的唯一身份；同一 Case 可以有無數次執行。

`recordId` 是來源記錄身份；`caseIdExpression` 是可選的 Resolved Case ID 覆寫規則，兩者不可混為一談。支援透過 **Case ID Expression** 或穩定 Source Key，在 **Resolution 時**用受限、可預測的資料上下文產生 Resolved Case ID。若提供 expression，只能是單一 `${DATA.key}` 直接鍵查詢；函式、串接、巢狀路徑、`EXEC.*`、`META.*`、環境狀態及其他 runtime 值均非法。結果必須是非空、符合 Resolved Case ID 語法的字串。缺值、null、非字串、非法值、重複或相撞均為驗證錯誤。即使 expression 覆寫 Resolved Case ID，同一 Definition 內重複的 `recordId` 仍須拒絕；Excel 物理行號不可作為長期案例身份。

V1 保留 Inline 記錄宣告順序及 Excel 工作表資料列順序，每筆記錄恰好解析成一個 Resolved Case。V1 不支援過濾或展開；空來源或任何會產生零個案例的解析結果，都必須在 RUN 前成為驗證錯誤，絕不可當作全部 PASS。

相同 Case ID **不代表**每次執行都使用相同的動態 Input。例如 LOAD 的 Testdata 可依 Iteration 重新選取，但 Resolved Case ID 不變。精確重跑須保存已固定的來源／Flow／Data Revision、Generator 版本和 Seed、Resolved Binding，以及可保留的實際 Input 選取證據；並區分「按歷史固定資料重跑」與「以最新資料重新執行」。

### 多種 Data Source，共用 Resolution 模型

#### S01 凍結的 `att-testcase/v1` authoring contract

S01 凍結欄位、型別與身份規則；S03 已把 schema 登錄至 Engine active registry，並支援 inline Definition discovery、resolution 和 execution。S04 加入 package-contained Excel source resolution，並沿用現有 Sidecar mapping 語義。Schema 和範例位於 `schemas/` 及 `docs/adr/examples/att-testcase-v1/`。

頂層包含 `schemaVersion`、Package 範圍的 `id`、可選 `name`／`description`／`tags`、靜態且 canonical 的版本化 `flow`，以及以下其中一種資料形態：

- **Singleton inline Case：** 必須提供 `inputs`；不可同時提供 `dataSource` 或 `caseIdExpression`；Resolved Case ID 固定為 `default`。`inputs` 是完整 `EXEC.INPUT` map，可使用字串、數字、boolean、null、list 和 object，空 map 亦有效。
- **多筆 Data Source：** `dataSource.type` 為 `inline` 或 `excel`。Inline 每筆記錄必須有穩定 `recordId` 和 `data` map。Excel 以 `dataSource.caseId` 指定穩定 ID 欄的表頭，並指定 `.xlsx` 路徑和 `sheet`；`headerRows`、`tags`、`dataColumns` 可選。

V1 schema 只接受 `inline` 及 `excel` 兩種 Data Source type。Validator 必須把未知或未識別的 `dataSource.type` 當作 unsupported type 拒絕；`x-` 擴展欄位不會新增 Data Source type。以 ATT Testdata 作為案例生成來源、生成記錄及轉換記錄，都必須使用未來 Schema 版本或另行核准的版本化擴展。這些來源在套用 V1 binding 和 Case ID 規則前，必須先正規化成有序記錄，且每筆都有穩定記錄 ID、具型別的值、來源 revision 和 provenance。

Definition ID 使用點號分隔的 `[A-Za-z0-9_-]+` 段落，長度最多 126 個 ASCII 字元；Resolved Case ID 使用 `[A-Za-z0-9_-]{1,128}`，不得包含路徑分隔符。ID 保留作者提供的大小寫，不會自動 trim 或轉小寫。Resolver 必須拒絕 Package 內以 ASCII case-folding 比較時相撞的 Definition ID，以及同一 Definition 內相撞的 Resolved Case ID；完整 Qualified Case ID 在 Package 內也必須 case-fold 唯一。任何輸出路徑映射均須另行定義並保持路徑 containment。Descriptor 的檔名和目錄只是位置；移動或改名不改變 Definition identity，修改 `id` 則代表新 Definition，不會遷移舊結果。

`recordId` 是來源記錄 identity；`caseIdExpression` 是可選的 Resolved Case ID 覆蓋規則，兩者不可混為一談。Excel `dataSource.caseId` 是物理表頭選擇器；`caseIdExpression` 則只能是單一 `${DATA.key}` 直接鍵查詢，在 Resolution 時對 record `DATA` 求值。函式、串接、巢狀路徑、`EXEC.*`、`META.*` 及其他 runtime 值均非法。結果必須是非空、符合 Case ID 段落規則的字串。缺值、null、非字串、非法值、重複結果或衝突均為錯誤；不可用 Excel 行號當作身份。同一 Definition 內的 `recordId` 必須按 ASCII case-folding 唯一，即使 `caseIdExpression` 覆寫 Resolved Case ID 亦然；Resolved Case ID 同樣須在 Definition 內按 ASCII case-folding 唯一。Active schema 會驗證 ID 語法；S03 inline Resolver 會拒絕同一 Definition 內的重複來源 ID、重複 expression 結果，以及 Package 內 Definition ID 的大小寫碰撞。重複 ID fixture 見[resolution-invalid 範例](examples/att-testcase-v1/resolution-invalid-duplicate-ids.yaml)。S04 Excel adapter 亦會拒絕重複來源 ID 及 Resolved Case ID。

沒有 `inputs` 時，Data Source 的每個 `DATA` 鍵以同名 Flow input identity-mapped。提供 `inputs` 時，它是完整 projection，取代 identity projection，不是合併或 override 層。每個 projection 值必須是 `{from: DATA.key}` 或 `{value: <typed value>}`。來源鍵不存在為錯誤；來源值為 null 時保留 null。V1 沒有隱含 defaults、環境 overlay 或 override precedence。Flow input 填入 `EXEC.INPUT`，不初始化 `EXEC.VARS` 或 Debug bootstrap vars。

Excel mapping 延用 `att-sidecar/v2.2`：`dataSource.caseId` 和 `tags` 是物理表頭 selector；`dataColumns` 是逗號分隔的 scalar string，不是 YAML map，語法沿用 `alias=ColumnName`、`ColumnName(yaml)`、雙引號保護逗號／等號及 quoted name 內的 doubled quote。`(yaml)` 安全解析 scalar/list/map。無 alias 時，trim 後的欄名就是 `DATA` key；無效 key 要明確指定 alias。`headerRows` 預設 1。

**省略或空白的 `dataColumns` 代表明確的空選取，不是隱式匯入全部欄位。** 行為等同 `ColumnSpecParser.dataColumns(null / "")`，因此 `DATA` 不含任何業務欄。Case ID 與可選 tags selector 欄只作 metadata 選取；V1 不會自動把它們或其他未映射表頭暴露成 `DATA` key。若需要 Excel 業務輸入，作者必須明確宣告 `dataColumns`。若同時省略 `inputs`，對空 `DATA` 做 identity projection 會得到空的 `EXEC.INPUT` map（合法）。若 `inputs` 已提供並引用不存在的 `DATA` key，仍屬 resolve-time 錯誤。見[excel-omitted-data-columns.yaml](examples/att-testcase-v1/excel-omitted-data-columns.yaml)。

`dataSource.path` 必須是 Package 相對的可移植路徑：僅允許非空 ASCII `[A-Za-z0-9_-]` 路徑段、`/` 分隔，並以 `.xlsx`／`.XLSX` 結尾。Active Schema 在語法層拒絕空段、`.`／`..`、反斜線、磁碟機／冒號形式、空白與控制字元。Schema 拒絕是必要條件但不足夠；S04 Excel adapter 仍須在 Package root 下解析路徑，並拒絕逃逸或不安全的檔案系統形式。

空白或 whitespace、`N/A`、`NA`、`NULL`、`NONE` 正規化為空字串；空白 `(yaml)` 不解析。Inline YAML 的 null 仍為 typed null。Excel tags 以逗號分隔；Definition 與 record tags 按來源順序合併並去重。缺少或重複欄位、重複 alias、錯誤 quoting、不安全路徑或不支援的 workbook 結構均須報錯。S04 Excel adapter 從單一有界 byte snapshot（壓縮後最多 32 MiB）解析並計算該 revision fingerprint，ZIP 解壓上限為 256 entries、每個 expanded entry 32 MiB、合計 64 MiB；每張 worksheet 最多掃描 100,000 個物理列、解析 10,000 筆非空記錄，headerRows 最多 86,400，header row/column 合計掃描最多 1,000,000 cells。YAML cells 沿用共用 `YamlSupport` 上限：3,000,000 code points、50 個 collection aliases 及 50 層巢狀；解析後的 value graph 另限制為最多 64 層及 100,000 個值，並拒絕非有限數字和遞迴 alias。adapter 不會修改 workbook 或建立舊式 XML Snapshot。Excel 資料列按工作表來源順序解析，每列恰好產生一個 Resolved Case。Stage selector 和 `stages[].dataColumns` 不適用；Definition 直接綁定一個入口 Flow。

Excel Case ID 的 identity 規則比一般資料欄嚴格。`dataSource.caseId` 必須來自文字儲存格，並以現有 `DataFormatter(Locale.ROOT)` 方式讀取；公式、數字、日期、布林及錯誤儲存格均無效。空白儲存格，或經現有 `ValueNormalizer` 判定為空白標記的值（`N/A`、`NA`、`NULL`、`NONE`，忽略前後空白及 ASCII 大小寫），代表缺少 ID；若該列其他已映射欄位有資料，便會報錯。其餘值保留原文及大小寫，不可 trim 或轉換大小寫。前後空白、控制字元、不符合 `[A-Za-z0-9_-]{1,128}` 的值及 Windows 保留裝置名稱（不分大小寫）均會被拒絕。來源 ID 重複時按 ASCII case-folding 比較。`caseIdExpression` 可以產生不同的 Resolved Case ID，但不能免除來源 ID。Excel 行號只可作為診斷來源資訊，不可作為 ID。

`report` 只允許 `format: xlsx`；`template: sourceWorkbook` 只可與 Excel Data Source 一起使用，且會將來源複製為新的輸出 workbook。S07 會在 RUN 前驗證已接受的 Workbook revision 和所選實體來源列，並在執行後產生該可選報告。它會保留來源公式、遮蔽敏感來源值，且不會寫回 Package 內的 Workbook。若可選來源版面 artifacts 超出支援範圍或限制，完整的標準 Native 報告仍作為 fallback。Server 只有在目前 Package editor 權限通過時才會提供來源版面 Workbook。

Definition、Data Source、record 和 report object 可使用以 `x-` 為前綴的擴展欄位；其他未知欄位一律拒絕。Projection 和 binding 結構維持嚴格驗證。

V1 Schema 必須拒絕空白／格式錯誤 IDs、空 `records`、不支援或未知 Data Source type、動態 Flow ID、模糊的 Case ID 欄位、runtime-only ID expression、inline Actions／Steps、Excel `dataColumns` map、未知欄位及 inline Source Workbook report。Inline 和 Excel 記錄均按來源順序一對一解析；V1 不支援過濾或展開。空來源或零解析案例必須在 RUN 前成為驗證錯誤，不能當作全部 PASS。Schema-invalid 範例及 S03 Resolver 的 resolution-invalid 重複 ID 範例見[英文 ADR 的驗證案例](0001-flow-centric-testcase-resolution.md#native-and-data-driven-authoring)。

### Test Suite 是選取集合

已發布的 `run native-suite` 可從一個或多個 Definition 選取 Case，也支援綁定不同 Flow 的 Definition。可選取全部 Case、指定 qualified Case ID，或依 tag 選取並排除指定 tag。單一 Definition 可直接形成隱式 Suite，無須建立 `suite.yaml`。持久保存選取的 Suite Descriptor 仍是後續設計選項。

Resolved Case 可以被多個 Suites 選取，但不需要複製其 Definition。

### RUN 與 LOAD 的數量模型

**RUN：** 選取 `m` 個 Resolved Cases，通常每個執行一次。

**未來的 Native LOAD（[#418](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/418)）：** 選取 `k` 個 Resolved Case Targets，由 Scheduler 控制重複執行。**每次 Iteration 不會產生新的 Resolved Case。**

| 操作 | Resolved Cases 數 | 實際 Executions／Iterations |
| --- | ---: | ---: |
| RUN 選 m 個案例各一次 | m | m |
| LOAD 選 1 Case 執行 n 次 | **1** | **n** |
| LOAD 選 k Cases，各執行 n 次 | **k** | **n × k** |
| LOAD 選 k Cases，各執行次數不同 | **k** | **sum(n_i)** |

對 Weighted Mix、Arrival-rate、Dropped／Cancelled Iterations，實際每個 Target 的 `n_i` 取決於 Scheduler。報告應分開顯示 **Selected Case Count、Started／Completed Iterations、Success／Failure 和 Retained Evidence Samples**，不可把 Sample 當成執行數。

每次 LOAD Iteration 可以選取不同 Testdata（workload／user／iteration Scope），但只會產生新的 Execution ID，**不會改變 Resolved Case 身份**。

如果 Definition Resolution 產生很多 Cases，也**不代表 LOAD 自動執行全部 Cases**；需要由 Scenario／Workload 明確選取目標。

既有 `att-load/v1.9` 直接執行 **Template／Flow／Tool**、Weighted Mix 和 Pacing 的能力必須保留。支持 Resolved Case Target 屬於未來增量擴展。

### Debug 與正式 Test Case 的分別

`Flow + debug.yaml` 通常足夠執行一個測試場景，但 `att-debug/v1.2` 是臨時 Invocation Input，缺乏持久 Case ID、Suite Membership、Source Revision Binding 及正式 RUN 報告身份。

可共用適用的 Input Mapping／Bootstrap Vars 解析。未來如提供 **Save as Test Case** 或 **Debug this Case**，必須明確確認和驗證 Debug-only Fields，不得暗中把 `debug.yaml` 轉換成 Test Case。

### Excel 同時可作為 Data Source 和 Report Layout

Excel 有兩個**邏輯上分離的角色**：

1. **Data Source：** 提供 Case ID、Inputs 和 Expected Values。
2. **Report Layout：** 可選擇複製來源 Workbook 的格式，並把結果寫入**新的結果 Workbook**，不可更改原始 Excel。

已發布的 Inline Case 可在無 Excel 輸入時輸出 HTML、CI／JUnit 和標準 XLSX 報告。Generated 與 Testdata 資料來源由 [#419](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/419) 追蹤。報告由標準化 Case Execution Results 產生，不應依賴 Excel 作為唯一來源。

## Resolution 生命週期與安全約束

- **Discovery／Preview：** 檢查來源和 Metadata；預覽或估算 Cases 及 IDs；大型／動態來源須有上限，不執行業務 I/O。
- **Resolve／Prepare：** V1 保留來源順序，套用資料映射和 Case ID 規則，並在 RUN 前拒絕空結果；驗證唯一性並固定所選 Cases 及 Source／Flow／Data／Dependency Closure。未來版本化擴展可加入過濾／展開及所需的 provenance、Seed 規則。
- **Execute：** 使用已選的 Resolved Case Binding，依政策選取執行時 Testdata，記錄每次執行的 ID、Result 和 Evidence。

View／Validate／Preview 不可改動 Source、產生有副作用的 Legacy Snapshot 或呼叫業務 Tool。Job 接受後的來源必須固定，不能被後續編輯影響。所有 Preview／Logs／Artifacts／Excel Report 須遵守權限、脫敏、容量與保留上限。

將來即使採用決定性 Lazy Resolution，也不等於在每次 LOAD Iteration 重新生成不同 Case ID。

## 比較過的替代方案

| 方案 | 判斷 |
| --- | --- |
| 繼續以 Stage／Template／Excel 為唯一撰寫模型 | 不採作長期主模型：概念重疊、與 Workbook 耦合 |
| 另外引入 Steps／Step Group | 不採用：重複 Flow Actions／控制語義 |
| 把 `debug.yaml` 直接當正式 Test Case | 不自動等同：缺持久案例身份與報告契約 |
| Excel 每行產生一份 `testcase.yaml` | 不作預設：過度重複 |
| 在 Excel Cell 中編寫完整 Flow／Actions | 不採用：引入第二套不直觀 DSL |
| LOAD 每個 Iteration 生成一個 Resolved Case | 不採用：混淆 Case Identity 與 Execution |
| **Flow + Definition + Data Source → Resolution → Cases** | **建議方向** |

## 正面影響、成本與兼容策略

**好處：** 概念較少、Flow 複用、靜態與動態資料共用模型、可選取及精確追蹤案例、改善 Web 編輯及報告架構。

**成本：** 需要新 Definition Schema、Resolver、穩定 ID 規則、擴展／容量限制、來源溯源、跨 RUN／LOAD／Debug 的兼容處理。

現有 **XLSX + Sidecar + XML Snapshot**、多 Stage Case、Template Target、CLI、Job／Schedule、報告必須繼續可用。Stage 的 required、runWhen、onFailure、Scope／Input Overlay、Rollback／Cleanup 和 Nested Flow Scope **不能假設等同普通 Flow Action**。S10 fixture 只證明一種明確的失敗／rollback／cleanup 對應方式，並揭示 Stage-only input overlay 和輸出結構差異。未驗證相容前應保留 Legacy Adapter／Execution Path。

必須重用現有 Package Source／Change Sets／Validate／Review／Publish／Revision／History／Restore 流程及不可變 Job Source Snapshot，不另建平行發佈系統。

原始 rollout 計劃將 PR #386 與 Native Case、dynamic generator、Flow／Template consolidation 和新 LOAD target 分開處理。目前 4.6.2 target 只包括上述範圍；S08／S09／S11 和 Helper rollback 驗證仍是後續工作。本 ADR 仍須在目標工作後由 #422 進行架構評審及批准；該 closure 不會阻礙 release target。

## 後續 ADR 評審仍需處理的問題

1. Legacy `workbookId.groupId.rowCaseId` 到 Native Definition／Case identity 的遷移及歷史重跑行為。
2. Generator seed／上限、外部或非決定性來源及精確重跑保證。
3. Eager 與決定性 bounded/lazy Resolution，以及何時固定選定 Target 集合。
4. 若跨 Definition 使用持久 Suite selection，其表示方式。
5. 將已選 Case Target 映射到既有 LOAD workload/mix，同時保持直接 Flow／Template／Tool 行為。
6. Stage scope/failure/cleanup 與 Flow Action 語義的精確兼容性，以及 Template 到 Flow 的轉換（見[S10 矩陣](../system-design/template-flow-stage-compatibility.zh.md)）。
7. Debug 轉換為 Case、敏感 input evidence 及可選 Excel report template 的細節。

狀態保持 **Proposed**，待架構評審及首階段實作契約確定後才轉為 **Accepted**。

## 必須驗證的代表案例

- Inline Definition → 1 Resolved Case → 1 次 RUN Execution。
- Excel 3 行 → 3 個可獨立選取的 Cases，個別 Result／Rerun、可選新 Workbook Report。
- 未來版本化擴展：一條 Boundary Rule → 6 個穩定 IDs；過濾／展開呈現 n→m。零案例必須在 RUN 前成為驗證錯誤。
- 未來的 Native LOAD 選定 1 Case × 100 Iterations → **1 Case ID、100 Execution IDs**；每次 Testdata 不同亦不改 Case 身份。
- 未來的 Native LOAD 選定 3 Cases，各執行 100 次 → **3 Cases、300 Executions**；Weighted Mix 報告實際 Target 分布。
- Legacy 五 Stage Case（Prepare、Invoke、Verify、Rollback、Cleanup）及 Job／Schedule／Snapshot／報告相容無回歸。
