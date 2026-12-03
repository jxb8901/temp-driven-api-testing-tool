# Legacy Package

[English](README.md)

這個 Package 是尚未成為 Native Flow Case 的範例 Template 與 workbook 的可註冊位置。`package.yaml` 是 manifest，本身不會把 Package 加進 Server registry。Local CLI 用 `ATT_PACKAGE_ROOT` 選用它。`config/att-server.example.yaml` 只列出 `default` 和 `fpp-common`。部署要註冊時，在 `packages.allowedRoots` 與 `packages.entries` 加入 id 為 `legacy`、路徑指向本目錄的項目。在該項目存在之前，Server 和 Studio 不會列出它。Template ID 與 workbook Case ID 維持不變。

這些資源沒有改寫成 `att-testcase/v1`。改寫會替換 Stage 選擇、`runWhen`／`onFailure` 或 workbook Case ID，而且沒有保留該行為的 golden。請在這裡執行 Run 與 Debug。除非 scenario 明確提供 business TestCase ID，否則不要把 `PAYMENT_*`、FPP Template 或本地付款 Template 當成 Quick 或 Advanced Load target。保留的 Template-target LOAD 範例位於 `examples/legacy/load/`，仍使用 target id `V3_FLOW_EXAMPLE`，並以這個 Package 為工作目錄執行。

本 Package 的 `flows/common/` 與 `tools/` 是這些 Template 在 package 內解析到的複本。Tool 與 Flow 查找不會跨到 `packages/default`。common Flow 與目前 Tool catalog 的現行正本仍在 `packages/default`。

從 repository root 執行的離線檢查。`./att.sh` 會進入 `ATT_PACKAGE_ROOT` 指定的 Package：

```sh
ATT_PACKAGE_ROOT="$PWD/packages/legacy" ./att.sh validate --package
ATT_PACKAGE_ROOT="$PWD/packages/legacy" ./att.sh --local run suite testcase/payment_regression.xlsx --dry-run
debug_input=$(mktemp)
printf 'schemaVersion: att-debug/v1.2\ninputs: {}\n' > "$debug_input"
ATT_PACKAGE_ROOT="$PWD/packages/legacy" ./att.sh --local run template V3_FLOW_EXAMPLE --input "$debug_input"
rm -f "$debug_input"
ATT_PACKAGE_ROOT="$PWD/packages/legacy" ./att.sh --local load scenario "$PWD/examples/legacy/load/closed-minimal.yaml" --users 1 --duration 100ms
```

`payment_regression` dry-run 選取 22 個 Case 並略過全部 22 個。它不會呼叫 FPP、MQ 或 DB。這些 Template 的實際業務執行不屬於這次搬移。
