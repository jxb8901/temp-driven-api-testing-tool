<!-- att-doc-status: current release=4.6.2 status=current legacy-code-line=4.3.1 -->

# Package 檢視 API

## 可信任的 registry 與 source scope

Server 只會從選定、由部署管理的 `att-server.yaml` 之 `packages.entries` 載入 Package 根目錄。Tomcat 持續服務時，Server 會監看原地編輯及原子替換；候選 mapping 必須整體通過 canonical 既存目錄及 `packages.allowedRoots` 驗證。無效或不穩定的候選設定會保留最後已知良好的 registry。`packages` 以外的設定變更會標示為需要重新啟動，不會部分套用。未註冊的目錄不會成為 Package。

```http
GET /api/v1/registry
GET /api/v1/packages/payments/scope
```

`GET /registry` 回傳 `att-package-registry/v1`：content-addressable `revision`、單調遞增的 `generation`、reload 時間、`Ready` 或 `Invalid` 狀態、安全診斷，以及明確註冊的邏輯 Package ID 和 `Registered`、`Warming` 或 `Ready` 狀態。回應不會公開檔案系統路徑。`GET /packages/{packageId}/scope` 回傳 `att-source-scope/v1`，並區分 registry、Package source、Package Manifest、Central Runtime Config source、active effective Config、execution 及 embedded Engine schema 的 revision identity，以及安全的 environment/version metadata。`packageSourceRevision` 追蹤 Package 擁有的內容；`executionRevisionDigest` 綁定所選 Engine/schema、effective Config 與 Environment 的 execution 比對。Change Set 的 `baseSourceRevision` 是獨立的 aggregate optimistic-concurrency fence，不可代替上述兩種 identity。Versioned Source Management `RevisionSet` 會提供 typed `packageSourceRevision` 和 `executionRevisionDigest`；`businessSource` 保留為 Package source 的相容別名。此 API 僅供讀取；client 不能指定 source root。registry 變更後，以舊 registry revision 建立的 draft 和 approval 會被拒絕。已接受的 Job 會保留其已核准的 Package root 與輸入。

## 套件資源探索

這些公開唯讀 endpoint 使用 Server 解析出的身份：驗證模式下為 Servlet Principal，匿名模式下為共享的 `anonymous` 身份。`kind` 可為 `case`、`template`、`flow` 或 `tool`；`resourceId` 是清單 endpoint 回傳的不透明套件範圍 ID。清單的 `query` 會比對邏輯 ID、名稱、描述及 tags。省略 `type`、`query` 或 `limit` 時會使用預設值。續頁 cursor 只適用於相同 package、身份、type 及 query。

```http
GET /api/v1/packages/payments/resources?type=case&query=refund&limit=50
```

回應包含安全摘要、總數，以及存在下一頁時才提供的不透明 `nextCursor`：

```json
{
  "items": [{
    "resourceId": "case.<opaque>",
    "type": "case",
    "logicalId": "PAYMENT.REFUND01",
    "name": "Refund request",
    "state": "ready",
    "sourceAvailable": false,
    "provenance": {"suite": "testcase/payments.xlsx", "groupId": "PAYMENT", "sheet": "Cases", "rowNumber": 12},
    "references": [{"type": "template", "logicalId": "PAYMENT.refund", "resourceId": "template.<opaque>", "resolution": "resolved"}],
    "referencedBy": [],
    "diagnostics": []
  }],
  "total": 1,
  "nextCursor": null,
  "diagnostics": [],
  "requestId": "..."
}
```

先讀取單一資源的解析後定義及關聯，再另外要求安全來源投影：

```http
GET /api/v1/packages/payments/resources/template/{resourceId}
GET /api/v1/packages/payments/resources/template/{resourceId}/source
GET /api/v1/packages/payments/resources/template/{resourceId}/source-file?referenceId=<opaque>
```

詳細回應包含 `resource`、`definition`、`diagnostics` 及 `requestId`。Template/Flow YAML source 回應包含 `resource`、`available`、`format`、`text`、`redacted`、`fileReferences`、`fileReferencesTruncated`、`fileReferencesUnavailable` 及 `requestId`。每個合資格 `fileReferences` 項目包含 package-relative `logicalPath` 及不透明 `referenceId`；將 ID 傳給 `source-file` 後，Server 會再次執行 canonical containment 及 visibility 檢查並回傳有界文字。若有一個或多個 locator 無法安全驗證，`fileReferencesUnavailable` 會是 `true`；不會因此公開原始路徑或檔案內容。Source-file 回應包含 `logicalPath`、已淨化的 `text` 及 `redacted`。此 route 使用與其他 inspection endpoint 相同的身份及授權 mode；匿名模式仍受個別 inspection feature gate 限制。不要由 logical path 建立 filesystem URL。來源不可用時，`available` 為 `false`，會回傳穩定 reason，而且不會回傳部分內容。找不到目標的關聯會標示 `resolution: "unresolved"`，並附有穩定資源診斷碼。

無效清單參數會回傳 `400`；未知 package/resource 使用相同的 `404` 格式。過期 cursor 回傳 `409`，超大回應回傳 `413`，探索佇列已滿回傳 `503`，Inspector 逾時回傳 `504`。錯誤回應使用既有的 `error.code`、`error.summary` 及 `requestId` 格式，不會包含實體路徑或 parser exception 訊息。

## Package configuration inspection

設定檢查使用與 package resource 相同、受界限限制的 inspection Worker。以下唯讀 endpoint 使用 Server 解析出的已驗證或匿名身份：

```http
GET /api/v1/configuration/declared
GET /api/v1/configuration/effective?environment=SIT
GET /api/v1/configuration/compare?left=SIT&right=UAT&section=dbhelpers
GET /api/v1/configuration/files?path=config&limit=100
GET /api/v1/configuration/source?path=config/config.yaml
GET /api/v1/packages/payments/configuration?view=declared
GET /api/v1/packages/payments/configuration/effective?environment=SIT
GET /api/v1/packages/payments/configuration/effective?environment=SIT&section=dbhelpers&offset=0&limit=50
GET /api/v1/packages/payments/configuration/effective?environment=SIT&section=dbhelpers&includeAllFields=true
GET /api/v1/packages/payments/configuration/compare?left=SIT&right=UAT&section=dbhelpers
GET /api/v1/packages/payments/configuration/compare?left=SIT&right=UAT&section=dbhelpers&includeInherited=true&offset=0&limit=50
GET /api/v1/packages/payments/configuration/compare?left=SIT&right=UAT&section=dbhelpers&includeAllFields=true
GET /api/v1/packages/payments/configuration/source?path=templates%2Fpayment%2Fpayload%2Frequest.xml&origin=flows%2Fpayment.yaml
GET /api/v1/packages/payments/configuration/testdata/accounts/records?environment=SIT&offset=0&limit=50
GET /api/v1/packages/payments/configuration/testdata/generatedAccounts/records?environment=SIT&offset=0&limit=50&previewGenerated=true
```

Declared view 會回傳 schema version、安全的 global 欄位、已設定 profile，以及每個設定 section 的 declared/absent 狀態、項目數量和 profile 繼承或替換狀態，不會回傳 helper 欄位值。Effective view 使用 `FrameworkConfigLoader` 選擇 environment，並回傳安全的 helper、Tool 及 Testdata descriptor metadata。Root-only package 或使用已設定的預設值時可省略 `environment`。第一個 effective 回應會提供各 section 的數量；按 section ID（`dbhelpers`、`mqhelpers`、`sshhelpers`、`httphelpers`、`tools` 或 `testdata`）要求其項目。Effective section 及 comparison 欄位回應支援 `offset` 與 `limit`（1–100，預設 50），並回傳 `total` 和 `nextOffset` 以供分頁。比較要求必須提供 section ID；Server 會先驗證並篩選兩個 profile，再分頁。檢查過程不會連接 DB、MQ、HTTP 或 SSH 服務，也不會回傳未限制的設定 YAML。只有所選 environment 已設定的 Testdata descriptor 可透過上述 records endpoint 分頁預覽；一般值預設可見，憑證、認證資料及常見個人資料欄位始終遮蔽。啟用 `redaction` 後亦會套用設定的敏感路徑和欄位 pattern。未知或未設定的 descriptor 回傳 `404`。

Compare 預設比較 profile-sourced values；`includeInherited=true` 會一併包括 inherited/global values 及其來源。Section filter 會在分頁前套用。比較結果會列出可顯示的 effective 欄位及其來源。敏感欄位會以 `state: "hidden"` 和 `change: "hidden"` 回傳；回應不會洩露其值是否相同。系統不回傳絕對本機路徑、憑證、Server 自身的秘密或未限制的 descriptor 內容。關閉 masking 時，非憑證 URL 和 MQ host／port 可在 Effective／Compare 顯示；HTTP header maps 及 SSH host／user／port／identity-file 在各 view 始終受保護。啟用 masking 後，設定的操作欄位及路徑亦會遮蔽。

`includeAllFields=true` 只適用於 effective 或 compare view，並加入其他非秘密 DB properties、evidence SQL／parameters 及平常會遮蔽的 DB 運作設定。Caller 必須具備 active `SYSTEM_SETTINGS_WRITE` (ADMIN)。回應不會快取並會寫入 audit log。Username、password、token、個人資料、HTTP header maps、MQ evidence payload、SSH 連線資料及 identity-file 路徑、已分類欄位及設定的敏感值仍會遮蔽。Source 保持安全淨化；Declared 只提供宣告狀態和數量。

`source` endpoint 在 `safe-package-files` policy 下可依 origin 解析合資格的 package-local 文字參照；`allowlist-only` 則要求既有 `server.inspection.safeTextSources` 精確 package-relative 路徑。連結請求必須包含已授權 parent source 回傳的 Server 不透明 `referenceId`；caller 自行提供 path 和 origin 並不足以授權。External scripts 只會透過設定 external root 下每 package 的 canonical 精確 allowlist 提供，且不會回傳其絕對路徑。這仍是有界 source endpoint，並非任意檔案瀏覽器。Testdata records endpoint 需要 effective descriptor ID。Literal records 使用 `limit` 1–100 分頁（UI 每次讀取 50 筆）。Generated descriptor 預設回傳 `state: "preview-required"` 且不含 records；只有明確設定 `previewGenerated=true` 才會回傳有界 generated preview。此 endpoint 使用相同身份、redaction policy、bounded inspection worker、source/response 大小、佇列和逾時限制。

設定回應包含 `view`、`state`、可用時的 `schemaVersion` 及 `diagnostics`。分頁回應亦包含 `section`、`offset`、`limit`、`total` 及 `nextOffset`。無效設定會以 HTTP 200 回傳 `state: "invalid"` 及穩定診斷碼；格式錯誤的 profile 參數回傳 `400`。未知 package 回傳 `404`，超大回應回傳 `413`，檢查佇列已滿回傳 `503`，Inspector 逾時回傳 `504`。回應大小、佇列和逾時限制與資源探索相同。

## 已停用的線上來源編輯 API

[#463](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/463) 第一階段停用 `/api/v1` 的線上來源編輯。舊端點在驗證身分、角色及適用的請求驗證後，回傳 HTTP `410 Gone`、錯誤代碼 `ATT-SOURCE-AUTHORING-RETIRED`、請求 ID 及 `Cache-Control: private, no-store`。未登入或未獲授權時仍適用原有的拒絕規則。各 HTTP 方法皆適用停用規則。用戶端收到 `410` 後應停止呼叫該端點。

停用範圍包含 Package 和中央設定的 `authoring-source`、`change-sets` 和 `source-history`，以及 Package 的 `native-testcase-preview`、Manifest 草稿、歷史、復原和 SUT Metrics 原始資源與草稿。請參閱[完整端點清單](packages.md#retired-source-authoring-routes)。

Package 資源、相依資訊與經過遮罩的來源投影仍可讀取。請使用 `package-configuration` 查看 Manifest、使用 `sut-metrics/catalog` 查看可見的指標資料，以及使用現有的 Shared Configuration 檢視與受保護的 `configuration/activation-status`。正規化 Testcase XML 請使用 CLI 的 `snapshot` 指令。執行草稿、儲存的情境、排程、Job 操作及獨立驗證仍使用原有端點。

`/auth/capabilities` 新增 `capabilities.sourceEditing: false`。Package 的 `canEditPackageContent` 與各檢視的 `canEdit` 仍為布林欄位，並固定回傳 `false`。既有設定檔中的 `server.centralConfigurationEditingEnabled` 和 `server.packageConfiguration.sourceEditingEnabled` 仍可解析；設定檔含有任一鍵時，Server 啟動會產生棄用訊息。前者仍在內部控制舊版中央設定 publisher scope；後者仍控制舊版 Package publisher 程式碼，以及符合條件的歷史手動 RUN 來源活頁簿 artifacts。任何設定值都不能重新啟用已停用的端點或瀏覽器編輯。受保護的 `GET /configuration/activation-status` 仍是舊版狀態契約；Studio 仍讀取此狀態，但它描述舊版 Runtime Config 啟用狀態，不代表已登錄的即時來源身分。

保留的歷史 Job replay 依照一般操作性 Job API 授權。已登入且有效的 USER operator 可讀取及 replay 安全保留的 Job，不受提交者、`sourceEditingEnabled` 或 Package 編輯者指派影響；沒有操作權限的呼叫者會遭拒。建立 replay draft 時仍會套用指定的來源 policy 和目前驗證；每個 draft 仍綁定建立它的 principal。Replay 權限不會授予私人來源活頁簿讀取權。對符合條件的目前及歷史手動 RUN artifacts，舊版 publisher 必須在 `server.packageConfiguration.sourceEditingEnabled` 為 `true` 時才會納入活頁簿。發佈時會使用已驗證、非匿名的手動執行身份紀錄及目前 Package 擁有者／編輯者 policy；排程 Job 不適用。使用 local-auth 時，publisher 會檢查原始 principal 是否仍是有效的本機 USER。使用 container-auth 時，Server 已在提交請求時檢查原始 USER role；背景 publisher 會重新檢查目前的 Package 編輯者 policy，但請求結束後無法再查驗即時 role。讀取既有活頁簿則是另一項檢查：設定仍須為 `true`，且「目前讀取者」必須通過該請求的有效 USER 檢查，並且目前是 Package 擁有者或列於受信任的 `editors` 清單。原始提交者日後失去授權時，該使用者無法讀取，但不會妨礙另一位目前仍獲授權的編輯者讀取 artifact。設定停用或讀取者未獲授權時，不會公開來源活頁簿；一般 Job artifacts 仍依原有存取規則處理。若仍使用這些舊設定或編輯者指派，請予以保留；不要只因棄用訊息而移除。

第一階段仍依賴既有的持久化來源版本。曾透過交易發佈的 Package 繼續使用其發佈版本。外部修改中央設定可能造成來源漂移，暫停接收新工作。直接複製檔案或重新啟動伺服器不會啟用修改後的中央設定。這兩種情況須在第二及第三階段完成來源與快照切換後才能解除正式發行阻礙。

升級前請保存仍需使用的候選內容，並備份部署來源、資料庫、伺服器資料目錄、來源版本及 Job 封存。既有來源歷史與 Job 資料依原有授權及保留規則保存。
