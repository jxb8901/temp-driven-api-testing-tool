<!-- att-doc-status: current release=4.2.11 -->

> **4.8.0-rc.1 介面變更**　以下 4.2.11 說明只供舊版對照。請使用 Flow、Tool 或綁定 Flow 的 testcase.yaml。舊活頁簿、Snapshot、Template 不可執行。實際命令和驗證請參閱遷移指引。


# CLI interfaces

ATT 基準版本 4.2.11 發行 legacy Local CLI 及 ATT Remote 相容用戶端。

| Interface | 狀態 | 指南 |
|---|---|---|
| Local command：run、validate、snapshot、debug、load、docs、report、build、clean | 4.2.11 Current | [CLI Reference](../../reference.zh/cli.md) |
| att remote profile、Job、event 及 artifact | 4.2.11 Legacy-compatible | [ATT Remote 指南](../../remote-client.zh.md) |
| 共用 run、load、validate grammar 及 Local/Server routing | 規劃中，尚未發行 | [Proposed CLI vNext](vnext-proposed.zh.md) |

vNext proposal 不會移除現有 Server、Studio 或 REST capability。Job management、detach 及其他 #294 P3 proposal 不屬於該 grammar。
