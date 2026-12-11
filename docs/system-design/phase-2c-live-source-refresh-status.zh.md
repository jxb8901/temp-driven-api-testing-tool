# Phase 2C 即時來源重新整理與狀態

本文件說明 #467 重新整理與狀態切片，並堆疊於 #449 PR #475 和 #448 PR #472。兩者目前都是供審查的草稿，整合與驗收仍待完成。

## 重新整理行為

Studio 使用既有的唯讀 `GET` 路由。重新整理會使用新的內部 Worker 快取身分執行所選讀取，並且只在讀取成功後提交記憶體中的檢查快取世代。遭拒、未授權或失敗的讀取不會使其他讀者的範圍失效。

| Studio 操作 | 讀取路由 | 範圍 |
| --- | --- | --- |
| **重新整理資源** | `GET /packages/{packageId}/resources?refresh=true` | 所選的已註冊 Package；只接受第一頁重新整理。 |
| **重新整理 Package 設定** | `GET /packages/{packageId}/package-configuration/{view}?refresh=true` | 所選的已註冊 Package。 |
| **重新整理設定來源** | `GET /configuration/files?refresh=true` | 共用 Global Config。 |

資源清單重新整理會使用該 Package 既有的有界檢查流程。Worker 會收到新的內部快取身分，並在下一次讀取時重建 Package 索引，即使檔案系統監視器尚未送達事件。此操作不會列舉其他 Package，也不會掃描所選來源根目錄以外的路徑。

一般快取命中時，Worker 也會檢查已索引來源的有界檔案時間戳，以及既有監視目錄的時間戳，再重用解析後的索引。監視器是失效訊號，不是唯一的新鮮度檢查；快取命中不會重新走訪整個 Package。

共用設定重新整理只接受既有有界檔案清單路由的第一個未篩選頁面。設定快照每次存取時也會重新比對相依檔案內容。目錄清單頁面仍採用原有上限。

明確重新整理不會在短暫的時間範圍內重用先前結果：檔案系統監視器延遲送達變更事件時，近期觀察可能會漏掉已編輯內容。每個明確請求都會取得新的 Worker 快取身分；Worker 仍只保留原有上限的檢查器。此設計保留明確重新整理的新鮮度，但重複請求可能會重建所選索引。安全合併請求仍待設計；並行請求不應取得比其重新整理開始時間更舊的觀察，尤其是來源在其間變更時。

重新整理請求沿用讀取路由的授權檢查和 Server 解析出的主體。已驗證的 Package Configuration 路由會保留精確且有效的主體。若 Server 停用驗證，這些路由會使用共用的 `anonymous` 身分，不提供逐使用者隔離。公開請求本文無法設定內部 `inspectionCacheEpoch`。世代值只保存在記憶體，範圍限於 Package 或共用 Global Config，也不會持久化。Server 重新啟動時，世代值和 Worker 檢查快取都會清除。

Package 重新整理只會使該 Package 的瀏覽器檢查投影失效。共用 Global Config 重新整理會重新載入目前工作階段的檢查投影，因為共用來源可能影響任何 Package。兩種操作都保留已驗證的內容和工作階段世代，不會清除 Job 或驗證歷史記錄、不會建立 Job、不會發布或匯入來源、不會建立快照，也不會變更執行准入。

## 身分狀態

檢查和設定投影仍無法提供目前的即時來源身分，因此顯示 **未知**。快取世代、Package 索引、Manifest 修訂版和啟用狀態都不是選取來源閉包摘要。

RUN、DEBUG 和 LOAD 草稿回應會攜帶 #449 的選取閉包 `liveSourceApproval`。Studio 顯示該次驗證的邏輯摘要和派送狀態。Explorer Debug 及範圍內的 RUN 與 LOAD 流程，只有在收到所選 Package 的重新整理成功確認，並另外明確驗證相同 Package、Environment、目標/模式和輸入後，UI 才會比較身分；重新整理不會自動啟動驗證。比較要求兩筆身分完整且未逾期，並且 Package、Environment、目標定義、Registry 修訂版/世代、Global Config 路徑、Server/Worker schema 及已驗證主體相同。每次驗證的 `executionFingerprint` 會隨逾期時間更新，因此不會跨驗證比較。來源摘要相同時顯示 **目前**；來源摘要改變時顯示 **過期**；重新整理/驗證失敗、身分缺漏或逾期，或選取/工作階段改變時顯示 **未知**。計時器會在較早的核准到期時間將目前/過期狀態改回未知。重新驗證無法取得身分時，保留最後可用的驗證身分和安全診斷。

這些 UI 比較仍須透過整合後的 Server 回應驗收，證明來源未變/已變，包括 Global Config 和模式變更。無法信任驗證上下文時，一律安全地顯示 **未知**。舊版 `revisionDigest`、`sourceRevision`、Package Manifest 修訂版、重新整理世代、快取結果和啟用狀態都不會提供目前即時來源身分。交接維持 `dispatchable=false`；此比較不會授權保留的舊版 Run Now 操作，也不會改變 Job 准入。本切片沒有背景輪詢、自動重新驗證、新端點或派送。

## 重新啟動限制

位於已設定 Package 和 Global Config 根目錄內的檔案變更，可在 Server 持續執行時透過 Studio 重新讀取。資源重新整理會透過既有有界檢查器重建所選 Package 索引。重用設定快照前，系統也會重新指紋比對所選相依檔案。

Package Registry 每 250 毫秒輪詢已載入的 Server Config，並以 750 毫秒防抖變更。若變更只涉及 `packages:` 區段，可安裝新的進程內 Registry 快照。`packages:` 以外的部署設定變更會以 `ATT-DEPLOYMENT-POLICY-RESTART-REQUIRED` 拒絕；請重新啟動或重新部署 Server 才能套用。這包括變更 Server Config 路徑、已設定 Global Config 路徑、驗證或安全設定、監聽器、Worker 設定、Java 執行檔、類別路徑，以及 Server/Worker 二進位檔。重新整理不會重新載入這些設定，也不會替換執行中的進程。

## 驗證

本機 API fixture 的 Debug 驗證在來源未變時回傳相同核准摘要；選取 Package 位元組或 Global Config 位元組變更後，則回傳新摘要。選取來源檔案僅變更 POSIX 模式時，回應為 `ATT-SOURCE-EXECUTION-REVISION-STALE` 且不含核准身分，因此即時比較仍顯示 **未知**。另一個 API 測試確認遭拒的 Environment 重新整理不會推進 Package 世代，而成功讀取只會推進一次；兩種情況都沒有建立 Job 或 Schedule。此分支先前通過 5 個即時身分元件測試及聚焦的 Explorer 重新整理/重新驗證 UI 測試；該 UI 測試使用受控 API 回應。前端型別檢查、Vite 建置及 `python3 tools/verify_documentation.py` 均通過。完整前端測試未完成；較廣泛的 Maven reactor 測試另有一項非本變更的失敗：`MultiWorkloadRuntimeTest.coordinatedRunKeepsPerWorkloadSuccessCapsIndependent`。RUN/LOAD 的整合 UI-to-Server 未變/已變驗收、僅模式變更驗收及 #448/#449 驗收仍待完成。
