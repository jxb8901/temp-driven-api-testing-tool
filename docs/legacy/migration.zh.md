# 舊式 Package 遷移

Native Case model 可與既有 Package 執行並存，逐步遷移各個 Package。

## 離線 migrate CLI（MVP）

Issue [#511](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/511) 提供 Package 範圍的離線轉換，適用於**單一 Stage**的舊式 Excel Testcase：

Issue [#520](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/520) 擴充此離線 MVP：Runtime Config 與所選 Package 分開解析、保留可表示的 Stage selector YAML overlay，並轉換多個已設定的 Excel sheet group，不遺漏 Case。

```sh
./att.sh migrate --package <id> --dry-run
./att.sh migrate --package <id> --output /tmp/<id>-migrated
```

可選參數：`--format human|json`、`--config`、`--quiet`、`--verbose`。

`--package <id>` 解析為 `ATT_HOME/packages/<id>`。共用 Runtime Config 預設為 `ATT_HOME/config/config.yaml`；`--config` 可選擇其他 Runtime Config。Runtime descriptor 仍位於共用 Config root；Package resource 則從所選 Package 解析，output 驗證時改從遷移副本解析。

Dry-run 只讀，但仍會阻擋可靜態偵測的 Native Excel / sourceWorkbook 不相容（例如數值型 Case ID 儲存格，或結果欄含公式）。相對 `--output` 以使用者呼叫 launcher 時的目錄解析，早於 launcher 的工作目錄切換。目的地的 parent 必須已存在；目的地必須不存在，且經 canonical parent path 檢查後不可與來源 Package 重疊（包含 symlink parent 的實際位置）。寫入使用同父目錄的 staged directory move。診斷會提供解析後路徑，方便修正目的地。

符合條件的 sheet group 會轉成 `att-flow/v3.6` Flow 與 `att-testcase/v1` Definition，並以遷移副本中的 workbook 作為 Excel Data Source，且設定：

```yaml
report:
  format: xlsx
  template: sourceWorkbook
```

### MVP 限制

- 恰好一個 Stage。同一個已設定的 Excel sheet group 內，所有 Case 必須解析到同一個 Template（允許名稱/路徑別名）。每個非空 group 各自產生 Native Definition。相同 workbook 的多個 group 共用一份遷移副本，並取得確定性的 group-qualified Definition ID；單一 group 保留原有 ID 規則。所有已設定 group 都必須符合條件；其中一個受阻時，不會只遷移該 workbook 的部分 group。
- 不轉換 LOAD、Template Debug、多 Stage，或同一 Definition 內混用不同 Template。
- Stage selector 中超出 `name` 的 YAML overlay，會依 Legacy loader 的有效輸入與優先順序處理。可表示的 overlay 會以 YAML data column 寫入遷移副本，並映射至 Native `dataColumns`；巢狀值、scalar 型別和明確 null 都會檢查 round-trip 等價。原始 Package 和 workbook 不會修改。若某 Case 的值不存在且無等價 fallback、型別不支援、header 衝突或 workbook 版面不安全，該 group 會被阻擋，不會靜默改變輸入。Case 與 Stage 原始 input map 會分別檢查 Legacy `${Context}` 或 `@{testdata}` reference。即使靜態 Stage 值之後覆蓋同一 key，動態 Case 值仍會被阻擋，因為 Legacy 會先解析 Case map；目前 Native Excel 會直接發布來源儲存格值。診斷只列 Case、Excel 實體列和最上層 input key，不輸出值。
- 不相容的 Native Case ID、data/report column 衝突，以及 Flow/Definition ID 碰撞會被阻擋並提供診斷（不會靜默改名或覆寫）。
- 目的地碰撞（testdata workbook 檔名、既有 Flow/Definition 路徑、重複 ID、大小寫不敏感路徑別名）會在寫入前拒絕。
- 轉換後仍保守保留 Template；LOAD/Template Debug consumer 以 out-of-scope 診斷回報，不會刪除。
- 支援的 Legacy report column key 會保留到 `package.yaml` 的 `defaults.report.columns`；不支援的 key 會標示。
- 整體成功需要有可轉換項且沒有被阻擋的嘗試；被阻擋的 suite 會分開報告。若被阻擋的 suite 含 Legacy 動態 input reference，因保留該 suite 時無法證明整個 Package 通過驗證，即使其他 suite 可轉換，命令也會拒絕發布部分 output；dry-run 仍會顯示其他可轉換項。只有來源 workbook 的所有已設定 group 都完成轉換後，才會從 output 副本移除原 workbook 和 sidecar。

## 使用隔離的 Package

舊有 payment、FPP 和 `V3_FLOW_EXAMPLE` asset 已集中到 `packages/legacy`。Descriptor、Workbook Case ID、Tool 和本地 dependency 仍放在一起。本地 CLI 請明確選取 Package：

```sh
ATT_PACKAGE_ROOT="$PWD/packages/legacy" ./att.sh validate --package
ATT_PACKAGE_ROOT="$PWD/packages/legacy" ./att.sh run --suite testcase/payment_regression.xlsx --dry-run
ATT_PACKAGE_ROOT="$PWD/packages/legacy" ./att.sh debug template PAYMENT_INVOKE
ATT_PACKAGE_ROOT="$PWD/packages/legacy" ./att.sh load ../../examples/legacy/load/closed-minimal.yaml --users 1 --duration 100ms
```

選取 `V3_FLOW_EXAMPLE` 的 LOAD 範例會繼續使用該 ID。搬移 Package 不會轉換檔案，也不會改動 Case ID。寫出 output 前可用 `./att.sh migrate --package legacy --dry-run` 盤點 MVP 可轉換項目。

## 選擇轉換邊界

若自動轉換會改變選取內容、Action 順序、Case ID 或報告版面，請勿自動轉換 Stage 或 Template。等價分析由 [#398](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/398) 追蹤。Native LOAD Case target 由 [#418](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/418) 追蹤。每個 consumer 都有經驗證的替代方案前，請保留現有 runtime 契約。

[遷移矩陣](../maintenance/example-migration-matrix.md)記錄 migration status、runtime support、offline CI coverage 和各檔案的已知 consumer。`legacy` 表示資源所有權和相容支援狀態，不代表資源不能執行。

## 使用 Native Case 開始新工作

新工作可使用 Test Case Definition、Flow 及 inline 或 Excel Data Source。[Native 快速入門](../quick-start.zh.md)可離線執行，不需先轉換既有 Package。
