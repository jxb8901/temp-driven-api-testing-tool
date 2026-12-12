<!-- att-doc-status: planned release=4.7.0 issue=495 candidate-soak-pending -->

# Phase 5C：合成 LOAD 測量程序

本程序為 [#495](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/495)（隸屬 [#463](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/463)）準備隔離測量。短 smoke 只驗證現有本機 benchmark 入口；不是 baseline 比較、效能宣稱、Phase 3 隔離證明或 release soak。

## 有界本機 smoke

Wrapper 重用 [`tools/benchmark_run_load_workloads.py`](../../tools/benchmark_run_load_workloads.py)，建立合成 20-case Run workbook，使用本機 distribution launcher 執行兩個 sample，並以 1 TPS 向綁定 `127.0.0.1` 的 helper 發送一秒 workload。它會從 benchmark 子程序移除繼承的 proxy 環境變數，不接受外部 URL。輸出必須是 checkout 外的新 evidence 目錄；runtime tree 只讀。記錄內容包括指定 runtime commit、tree digest、命令、CPU、可用記憶體、輸出/temp filesystem 剩餘空間、open-file limit、run report，以及明確的 `soakStatus: NOT_RUN`。

先建立或解開獨立的本機 distribution，再只對該副本執行。輸出目錄的父目錄必須已存在，輸出目錄本身不可存在，runtime 必須包含本機 launcher、`lib/` ATT JAR 和 repository schemas：

```sh
python3 tools/ui-acceptance/issue-495/phase5_local_load_smoke.py \
  --runtime-root /absolute/path/to/extracted-att-distribution \
  --runtime-revision <exact-40-character-source-commit> \
  --output /absolute/path/to/new-phase5-smoke-evidence
```

預設 preflight 要求 evidence 與 temporary filesystem 都至少有 512 MiB 可用空間。`--minimum-available-memory-mib` 可另設主機記憶體下限；腳本會記錄觀察到的記憶體/CPU/file limits。Linux 記憶體取自 `MemAvailable`；macOS 則以 `vm_stat` 的 free、inactive、speculative pages 估算可回收記憶體。若指定的記憶體下限無法測量或 preflight 失敗，會在啟動 benchmark 前 fail closed，並保留失敗證據。不可指向 production、共用的 live installation、遠端 endpoint 或含有不可取代資料的目錄。

## 最終候選測量方法

測量前須由 release owner 和操作人員先核准可行 workload、並行度、硬體/資源預算、acceptance threshold、logging/report 保留方式及停止條件。固定確切的 4.6.2 baseline 與整合候選 commit/產物；盡量使用等同的 host/VM、OS、Java、Tomcat、Worker settings、DB/MQ/HTTP doubles 或受控 SUT、package 大小/內容、warmup、workload、reports 和 concurrency。記錄無法避免的差異及 baseline 已知失敗，不可捏造等同性或數據。

有效比較需收集重複 Refresh/discovery、standalone Validate、approval/admission/capture、Worker startup latency（只有 sample 數足夠才報 median/p95/p99）；source bytes/files 和 hashing/read/write I/O；CPU、heap/RSS、GC、thread/process/file descriptors；並把 temporary-source 成長與一般 logs、reports、artifacts 分開。涵蓋小型及具代表性大型 Package、至少 100 個 unchanged-source 已完成 Jobs，以及代表性 queued/running concurrency batch。保留原始報告和帶 checksum 的 manifest。

完整整合的最終候選必須完成真實、不中斷的 24 小時 LOAD。檢查過的 `tools/run_load_soak.py` 目前要求至少**連續測量 25 小時**，並要求以 5 分鐘間隔觀察到超過 24 小時的 continuous window；排程時須符合實際 gate，不可縮短。該工具使用本機合成 no-op workload，但最終候選 acceptance 仍要求協調資源、設定 thresholds、保留證據，以及 #474/#453 安全交接。不可在尚未整合的文件分支執行。若中斷或未開始，標 **NOT RUN/BLOCKED**，不可標 PASS。

Release soak 須記錄已同意的 offered/achieved TPS、latency percentiles、errors/timeouts/drops、queue/in-flight work、CPU/memory/GC、Worker/process 數、disk 及 output 隨時間的成長。在受控 source edit 下，驗證已接納 Job 持續使用核准 bytes，而後續重新驗證的 Job 會讀取新的 live Package/Config/helper/script-mode bytes。驗證完成、cleanup，並計算 active、failed、cancelled work。不可關閉必要 isolation、logging 或 reports 來美化數據。短 smoke 不能代替 soak。

## 目前證據及限制

- Wrapper unit tests：只對命令形狀、本機 distribution preflight、安全的新輸出路徑、資源下限失敗控制標示 **PASS**。
- 僅檢查主機資源的 preflight：以預設 512 MiB 可用空間下限 **PASS**。當次數值為 8 logical CPUs、可用記憶體估算 2,174,468,096 bytes、輸出/temp filesystems 各有 30,268,383,232 bytes 可用空間、open-file soft limit 1,048,575；未啟動 workload。
- 人工短本機 smoke：執行前已 **BLOCKED**。`mvn -pl att-dist -am -DskipTests package` 仍進入 `att-engine` LOAD tests，並觀察到 `MultiWorkloadRuntimeTest.coordinatedRunKeepsPerWorkloadSuccessCapsIndependent` 失敗（`expected: <2> but was: <1>`）；reactor 在產出本機 distribution 前已中斷。未使用 skip-test workaround，沒有 smoke report，也沒有部署 runtime package。
- 4.6.2/candidate 可比較 benchmark、100-Job/並行 storage 測量和最終 24 小時 soak：**NOT RUN**。
- 最終 soak 準備狀態：等待 #474/#453 整合候選、owner 核准資源預算/threshold 和安全隔離的測試資源，故為 **BLOCKED**。
- 本程序未授權外部或 production traffic。

Refs #495、#494、#453、#474、#463。
