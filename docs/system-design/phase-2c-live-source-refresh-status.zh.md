# Phase 2C 即時來源重新整理與狀態

本文件說明 #467 重新整理與狀態切片，並堆疊於 #449 PR #475 和 #448 PR #472。兩者目前都是供審查的草稿，整合與驗收仍待完成。

## 重新整理行為

Studio 使用既有且經驗證的唯讀 `GET` 路由。重新整理只會變更記憶體中的檢查快取世代，然後重新載入所選檢視。

| Studio 操作 | 讀取路由 | 範圍 |
| --- | --- | --- |
| **重新整理資源** | `GET /packages/{packageId}/resources?refresh=true` | 所選的已註冊 Package；只接受第一頁重新整理。 |
| **重新整理 Package 設定** | `GET /packages/{packageId}/package-configuration/{view}?refresh=true` | 所選的已註冊 Package。 |
| **重新整理設定來源** | `GET /configuration/files?refresh=true` | 共用 Global Config。 |

資源清單重新整理會使用該 Package 既有的有界檢查流程。Worker 會收到新的內部快取身分，並在下一次讀取時重建 Package 索引，即使檔案系統監視器尚未送達事件。此操作不會列舉其他 Package，也不會掃描所選來源根目錄以外的路徑。

共用設定重新整理會先更新共用快取世代，再使用既有且有界的檔案清單路由。設定快照每次存取時也會重新比對相依檔案內容。目錄清單頁面仍採用原有上限。

重新整理請求沿用讀取路由的授權檢查和 Server 解析出的主體。公開請求本文無法設定內部 `inspectionCacheEpoch`。世代值只保存在記憶體，範圍限於 Package 或共用 Global Config，也不會持久化。Server 重新啟動時，世代值和 Worker 檢查快取都會清除。

Package 重新整理只會使該 Package 的瀏覽器檢查投影失效。共用 Global Config 重新整理會重新載入目前工作階段的檢查投影，因為共用來源可能影響任何 Package。兩種操作都保留已驗證的內容和工作階段世代，不會清除 Job 或驗證歷史記錄、不會建立 Job、不會發布或匯入來源、不會建立快照，也不會變更執行准入。

## 身分狀態

檢查及設定檢視路由不會回傳可比較的即時來源摘要，因此目前來源身分為 **未知**。只有在路由明確提供 64 字元 SHA-256 欄位 `currentSourceDigest` 和 `validatedSourceDigest` 時，驗證狀態才會使用這些欄位：

- **目前**：兩個欄位都存在且相同。
- **過期**：兩個欄位都存在但不同。
- **未知**：任一欄位不可用或格式無效。

舊版 `revisionDigest`、`sourceRevision`、Package Manifest 修訂版和啟用狀態欄位，都不能代表目前即時來源身分。過去的驗證記錄仍可從歷史資料查看。

RUN、DEBUG 和 LOAD 草稿回應會攜帶 #449 的選取閉包 `liveSourceApproval`。Studio 只顯示其已驗證邏輯摘要和派送狀態。摘要代表該次驗證已確認的身分；驗證以外的目前身分仍為 **未知**，直到再次驗證。外部檔案變更後請重新驗證。交接的 `dispatchable=false`，不會啟用或變更舊版 Job 准入。本切片不會從舊狀態推測摘要，也不會新增派送。

## 重新啟動限制

位於已設定 Package 和 Global Config 根目錄內的檔案變更，可在 Server 持續執行時透過 Studio 重新讀取。資源重新整理會透過既有有界檢查器重建所選 Package 索引。重用設定快照前，系統也會重新指紋比對所選相依檔案。

Package Registry 每 250 毫秒輪詢已載入的 Server Config，並以 750 毫秒防抖變更。若變更只涉及 `packages:` 區段，可安裝新的進程內 Registry 快照。`packages:` 以外的部署設定變更會以 `ATT-DEPLOYMENT-POLICY-RESTART-REQUIRED` 拒絕；請重新啟動或重新部署 Server 才能套用。這包括變更 Server Config 路徑、已設定 Global Config 路徑、驗證或安全設定、監聽器、Worker 設定、Java 執行檔、類別路徑，以及 Server/Worker 二進位檔。重新整理不會重新載入這些設定，也不會替換執行中的進程。

## 驗證

聚焦的 UI 測試會操作 Studio 重新整理控制項、確認請求使用具範圍的重新整理路由，並驗證只有可比較的已驗證摘要才會顯示。UI 建置和 60 個前端測試檔案均通過（572 個測試）。`InspectionRefreshIdentityTest` 驗證一般請求維持原有身分，明確世代值則產生不同的 Worker 快取身分。`ServerRuntimeInspectionTest`、`ServerRuntimeQuickLoadTest`、`ApiServletIntegratedLimitsTest` 和 `LiveSourceIdentityTest` 的指定案例使用一次性測試資料通過；Quick Load 案例確認選定範本的位元組變更會改變摘要，且不會建立 Job 或 Schedule；Debug 案例確認側邊檔變更後舊草稿失效，且不會建立 Job。較廣泛的舊版測試選擇也在一個舊 Quick Load 測試資料中發現 schema 身分不符；Worker 執行測試則被 Mac 的作業系統強制沙箱探測阻擋。由 UI 重新整理後比較核准身分，以及整合 #448/#449 的驗收仍待完成。
