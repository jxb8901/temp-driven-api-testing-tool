# 執行 functional test

本指南使用目前 ATT 4.2.11 Local CLI，明確保留 Snapshot 建立步驟，並執行已提交的 offline Case。

## 1. 編譯 source checkout

~~~sh
mvn -DskipTests -pl att-cli -am compile
~~~

Packaged installation 已包含 application JAR。

## 2. 產生並驗證 authored input

從 repository root 執行時，launcher 會選擇 default Package。

~~~sh
./att.sh snapshot --suite testcase/quick_start.xlsx
./att.sh validate --package
~~~

Snapshot generation 會寫入 workbook 的 canonical representation。Validation 檢查目前 configuration 和 Package input，不會呼叫 business Tool 或建立 Snapshot。

## 3. 執行 Case

~~~sh
./att.sh run --suite testcase/quick_start.xlsx --case quickStart.default.QS001
~~~

請依據結果摘要中的 Local Run ID 和 output directory 尋找執行 evidence。Template、Flow 或 Tool diagnostics 使用目前相容 command standalone Debug：

~~~sh
./att.sh debug template PAYMENT_INVOKE
~~~

Target 與 selection semantics 請參閱 [Unified RUN](../reference.zh/execution-modes/unified-run.md)。Local CLI vNext 語法[預計於未來版本推出](../interfaces/cli/vnext-proposed.zh.md)。

## release/v4.8.0 Native Case 預覽（#535）

把 `testcase.yaml` 放在 `resources.testcaseRoot`（預設 `testcase`）之下，以 Package 相對路徑選取。每份定義固定綁定同一 Package 的一個完整 Flow ID。以下例子假設 demo 已有 payment.verify.v1。

~~~yaml
schemaVersion: att-testcase/v1
id: payment.check
flow: payment.verify.v1
dataSource:
  type: inline
  records:
    - {recordId: first, data: {order: {amount: 12, paid: true}}}
    - {recordId: next, data: {order: {amount: 30, paid: false}}}
inputs:
  order: {from: DATA.order}
  note: {value: null}
~~~

~~~sh
./att.sh validate suite testcase/check/testcase.yaml -p demo --case payment.check.first --format json
./att.sh run suite testcase/check/testcase.yaml -p demo --case payment.check.next --case payment.check.first --format json
~~~

只需替換 dataSource 即可讀取 XLSX。ID 欄使用文字常值。一般欄讀取格式化文字，標示 (yaml) 的欄保留型別。系統記錄工作表和從 1 起算的實體列號，原檔保持唯讀。

~~~yaml
dataSource:
  type: excel
  path: testdata/orders.xlsx
  sheet: Orders
  headerRows: 1
  caseId: Case ID
  dataColumns: 'order=Order(yaml)'
~~~

定義 ID 在設定的根目錄內唯一。完整 Case ID 以點連接定義與記錄 ID，也可用 `caseIdExpression: '${DATA.key}'` 選取文字欄作後綴。沒有 dataSource 時直接提供 inputs，後綴為 `.default`。有多列資料時，省略 inputs 會傳入全部欄位，明確映射則每個輸入只可用 `from: DATA.key` 或 `value` 其中一項。巢狀值、明確 null 和未提供欄位維持原義，指定不存在的欄位會失敗。

省略 --case 會選取所有列。重複使用參數時按來源順序執行，上例先跑 first 再跑 next。每份定義上限 1 MiB 和 1,000 列。預覽只顯示前 10 筆，selectedCaseIds 保留完整選取。重複 ID（含大小寫衝突）、未知 ID、空資料、無效映射和找不到 Flow 都會在執行前拒絕。驗證唯讀。執行期斷言失敗時，之前的動作可能已執行。

遠端 CLI 加上 --server。POST /validation 使用 targetKind suite、target 路徑和可選的 caseIds。POST /drafts/run 使用 att-execution/v1，selection.suites 只放該路徑，可加 selection.caseIds。明確空陣列無效。將 draft 提交至 /jobs/run。Worker 與 Local CLI 共用 DefaultAttService、TestCaseDefinitionResolver 及 DebugEngine 的直接 Flow 路徑。批次摘要 caseResults 記錄完整 ID、來源、執行 ID、狀態和相對批次目錄的 case.log 及 result.yaml 路徑。退出碼 0 成功、1 斷言失敗、2 無效、3 執行錯誤。

保留資料型別、Flow 動作及生命週期，舊解析器改用明確的 suite 選取。未移植舊 revision、replay 及排程。report 僅為中繼資料。本階段不提供 Native LOAD、標籤篩選、資料生成、工作簿回寫或遷移。
