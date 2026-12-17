# ATT Worker protocol v1 及 accepted-source v2、v3、v4

`att-worker` 是 ATT Server 使用的內部 process adapter。一般 Worker process 會從 stdin 讀取一個 JSON request，直接呼叫 typed `AttService` operation，然後以 JSON Lines 寫入 stdout 並退出。Inspection daemon 僅供讀取，會拒絕 execution command。選用的 [one-shot prewarm handshake](execution-prewarm.zh.md) 在同一個 execution request 前執行，不允許跨 Job 重用 JVM。

## Request

Request 是 JSON object。一般 request 使用 `protocolVersion: att-worker/v1`。歷史上以 archive 保存來源的 accepted Job 使用 `att-worker/v2`；此版本邊界會令舊版 v1 Worker 拒絕 request，避免忽略快照欄位。V2 必須帶齊 archive、archive digest、materialized directory 及 Config path。Managed-source Job 使用現有 handoff 的 `att-worker/v3`。Job-owned accepted source tree 使用 `att-worker/v4`；必須提供 Job source directory、Config path、Job ID 及已接受的 execution digest，並省略 v2 archive 欄位。不支援的版本會先回傳 `DIAGNOSTIC`，再回傳 `INVALID` `RESULT`。空白、格式錯誤、截斷或多份 JSON 文件都使用相同的終端 event 順序拒絕。`jobId` 是 Worker orchestration event 的識別碼，與 operation result 中 ATT 的 `executionId` 分開。`command` 可為 `run`、`debug`、`load`、`validate` 或 `snapshot`。`packageRoot` 必填，並會獨立於 process working directory 傳入 Engine。`expectedExecutionRevisionDigest` 是 canonical execution-bound Package identity；`expectedRevisionDigest` 保留為相容 alias，供 rolling upgrade 使用。兩者同時出現時必須相同。

常用選填欄位包括 `config`、`environment`、`outputDirectory` 和 `runId`。相對 config、suite、scenario 及 output 路徑均以指定的 package root 為基準。`target` 為 Debug 或不含 scenario 的 Load 提供 `type` 和 `id`。`suites`、`suiteDirectory`、`caseIds`、`tags`、`excludeTags` 及 `all` 用於選取 Run、Validate 或 Snapshot 的輸入。`load` 可包含 `users`、`arrivalRate`、`duration` 和 `maxConcurrent` 等 policy override；`overrides` 使用 ATT 接受的安全 value syntax 傳遞 typed input、argument 及 variable 指派。

V2 accepted Job 會以完整一組內部欄位傳入 `sourceSnapshotArchivePath`、`sourceSnapshotArchiveSha256`、`sourceSnapshotDirectory` 和 `sourceSnapshotConfigPath`。Worker 會先檢查 archive digest、manifest 版本和 Package identity、execution revision、Config path、materialized tree digest、已聲明的 dependencies 及核准的 File-expression 參考 metadata，然後才 dispatch。新 archive 使用版本化 `att-approved-file-expression-refs/v1` metadata（不含 Java AST bytes）；Worker 會在已驗證的 Package tree 上重建一次不可變的 in-memory File Expression snapshot。仍內嵌舊版 compiled AST 的歷史 archive 可 dual-read。V4 直接指向 `data/jobs/<jobId>/source/{package,config}`，並以已接受的 inventory digest 綁定兩個 namespace；Worker 會驗證來源及 Job/output path binding，不需解開 archive。Server 會直接提供每個 Job 專用的 output directory；欄位不完整或來源檢查失敗會拒絕執行。不使用 OS 強制的來源邊界或 admission probe。Worker 和 Helper 程式會以 Server service account 的檔案系統權限執行，因此此契約只適用於可信任程式，不提供惡意程式或 multi-tenant OS 隔離。呼叫端不得自行建立 snapshot 內部欄位。`managedSourceHandle` 與 `managedSourceDigest` 識別 owned managed-source handoff；欄位存在時，Worker 會驗證保留的 managed tree，不會改用 live Package/Config 或 archive reader。Server 啟動時要求 Local Worker bundle 的產品版本相符；Server build identity 已知時，Git commit 亦須相符。Server 與 Worker 使用不同 build version 不受支援，並會 fail closed。詳見 [issue-454-approved-file-expression-refs.md](../maintenance/issue-454-approved-file-expression-refs.md)。

## Events

每個 event 是一個 JSON object，後接 newline。Event 一定有 `type`，已知時亦包含 `jobId`。

| Type | 意義 |
| --- | --- |
| `STATUS` | Worker lifecycle，初始狀態為 `RUNNING`。 |
| `LOG` | 安全、結構化的執行日誌。 |
| `PROGRESS` | 機器可讀的進度觀察。 |
| `DIAGNOSTIC` | Request、配置、validation 或 runtime 問題。 |
| `RESULT` | Canonical operation result、狀態及 process exit code。 |

一般順序為 `STATUS`、零項或多項 `LOG`／`PROGRESS`，最後是 `RESULT`；無效或失敗的 request 可先發出 `DIAGNOSTIC`。非 LOAD result 保留 `executionId`、`status`、`exitCode`、duration、typed diagnostics、paths 及 summary。Server 代理的 LOAD result 則在 `result.summary` 使用版本化 `att-load-terminal-result/v1` projection；Engine 會從有界 metrics view 建立 DTO，不會先序列化 CLI 完整結果。主要 runtime/preparation 原因及實際觀察到的失敗數量優先於傳輸問題。完整 LOAD metrics、bucket series 及 retained evidence 仍在報告 artifact。直接 Engine／CLI 結果維持完整的舊版 summary contract，其 schema 定義保留於 `schemas/history/`；封存的 `LoadReportWriter` 輸出則使用新增的 `att-load-summary/v1.3` schema 及 `details/v1/` sidecar。

精簡 LOAD summary 的 UTF-8 JSON 上限為 32 KiB。量度 terminal Journal 和 SSE envelope 後，各自低於 48 KiB；Worker frame 1 MiB 上限和 Journal data 64 KiB 上限均未更改。Compatibility `metrics.buckets` 會回報 4,096 筆的一秒 rolling window；`LoadWindowMetrics` 另行回報 bin 寬度和涵蓋範圍。DTO 把 execution outcome、performance verdict、detail completeness 及 archive availability 分開。完整契約和相容性說明見[精簡 LOAD 終端結果](load-terminal-result.zh.md)。

### Execution frame budget

每個 execution event 的上限為 **1,048,576 UTF-8 bytes**，不含 LF 或 CRLF delimiter。容量依編碼 bytes 計算，包含 JSON escaping，而不是 Java UTF-16 字元數。Worker 會透過有界 capture 序列化，超出 frame 限制時不會寫出部分 JSON。普通超限 event 會保留有界識別／狀態／訊息欄位，並加入 `truncated`／`protocolLimit` metadata，內容只列出已知 event type、原始量度 bytes 和上限。

超限的終端 `RESULT` 會保留實際 status、exit code、execution ID、duration、最多四項有界原始診斷及最後的 Worker metrics，並明確標示 truncation。這個 legacy fallback 維持既有非 LOAD result shape，並支援較舊 Worker。超限的 legacy LOAD result 則由 WorkerMain 先從 bounded failure diagnostics、metrics、preparation data 或 outer diagnostics 擷取經 sanitization 的主要診斷，保留實際 status 和 exit code；`ATT-WORKER-EVENT-TRUNCATED` 只作次要訊息。新的 Server 代理 LOAD 會在 frame 序列化前先投影，正常詳細資料不會走這個 fallback。Sanitized 的完整 legacy result 會嘗試存入指定 output directory 的 `worker-protocol-result.json`，再依一般 archive publication policy 處理；policy 可能省略超限或不符合資格的項目。若檔案寫入失敗，會回報 `detailsUnavailable`，但不會取代執行結果。Typed preparation exception 提供分類代碼；分類不解析 exception message 內的字串，也不會虛構失敗數量。

Server 會以有界記憶體獨立讀取超限 frame，並以 UTF-8 `sizeBytes`、`limitBytes` 及 allowlisted `eventType`（或 `UNKNOWN`）記錄 `ATT-SERVER-WORKER-EVENT-TOO-LARGE`，不會在診斷內保留 payload。之後到達的有效 result 仍可完成 Job。若 Worker 未送出 result 就退出，該 protocol 診斷會優先於巢狀的 `ATT-SERVER-WORKER-EXITED`，並與終端 Job 一起保存。Inspection daemon response 使用獨立的 aggregate response cap；超限時會 fail，而不會回傳被截斷的 discovery data。

## 受保護的 process 診斷

Worker protocol 只使用 stdout 傳送 JSON Lines。Worker 會把一般 Java `System.out` 文字改寫成有界、附帶關聯欄位的 stderr marker，避免 library 輸出污染 protocol frame；文字內容本身會丟棄。Server 對執行中的 process 只設一個 stderr reader，並只將符合固定格式的 Worker 診斷、Java exception type 及安全 stack frame 位置寫到私有 Job 目錄 `data/jobs/<jobId>/logs/worker-<pid>.<index>.log`。任意或無法分類的 stdout/stderr 文字及 exception message 都會省略。現有 Job 儲存量度及 retention lifecycle 會計入此目錄。Public Job event、result、SSE、artifact index 及下載不會公開原始 process stderr。

每個 execution log 上限為 **每個 Job 10 MiB × 3 個檔案**；每行最多 **16 KiB**，非同步 queue 最多 **64 行**。Queue 飽和、超長行、無法分類的記錄及檔案輪替會留下明確截斷提示，前提是 sink 仍可寫。系統不靠字串遮罩來保存任意 process output。POSIX 檔案及目錄設為 owner-only；其他平台必須支援 ACL view，並在寫入前設定及驗證目錄和檔案只有 owner 可讀寫。若 ACL 不受支援，sink 會 fail closed。Log sink 失敗不會阻塞 stderr reader 或改變 Job 結果；Server 會記錄有界失敗 metadata，但受影響的記錄可能無法保存。Prewarm 啟動輸出保留在 64 KiB ring 中，發佈時不指派給 Job；one-shot handoff 後只有核准記錄才帶有該 Job 關聯資訊。Inspector stderr 只排水一次，並以 request、PID、Package 及 Environment 欄位記錄有界 request-window tail。

正常 process 和儲存可用時，Server 端 drain failure 的受保護診斷會保留 exception type、安全 stack frame 位置及巢狀 cause／suppressed 關係，不含 exception message。Worker 結構化 protocol 診斷仍保留原有受保護 cause chain。預期的 validation rejection 和一般 cancellation 仍使用分類後的 public summary。JVM 致命終止、作業系統 kill、斷電或 Job volume 已滿／不可寫，都可能令完整診斷 tail 無法保存；截斷及 sink failure 記錄屬 best effort，並非 crash-proof log 保證。沒有新增 public log API 或下載 endpoint。

## Process 與輸出邊界

使用 `java -cp 'lib/*' att.worker.WorkerMain` 執行 packaged Worker。終止該 process 即取消該 Job 邊界。Engine resource 依正常 cleanup 路徑釋放；command-backed Tool process 則盡力清理。Java 8 Windows 上停止 Worker 不保證一併停止外部 Tool 的所有 descendants。Worker contract 不會只為保證 descendants cleanup 而加入強制 native dependency；Server 可另行採用自己的 process supervision 和 escalation policy。Package-authored file 由呼叫者負責，僅可位於 `packageRoot` 以下或明確指定的 output location。

Worker artifact 是為未來 Server integration 提供；目前支援的終端入口仍為 `att.sh` 和 `att.bat`。
