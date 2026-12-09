# SentryBridge（原 ChatGuard）

Purpur / Paper 的聊天審查、申訴與本地防護插件，含繁體中文自架 Web 管理台。`0.4.4-appeals.1` 是獨立測試候選，不是正式服升級。顯示名稱為 SentryBridge；保留插件識別 `AIChatGuard`、資料目錄、`/cg`、`chatguard.*` 權限和既有設定。

## 1. 目標及實作狀態

目標 Purpur 1.21.11（Java 21）及 26.3（Java 25），以 Paper API 分別建置，Gradle 9.1.0。既有 `v0.4.2-dev` 預發版與此候選分開。實際伺服器 Java、既有聊天與領地插件仍待確認；勿直接將本候選用於正式伺服器。

| 已寫入原始碼 | 實作說明 |
|---|---|
| 條款 | 第一次一般聊天時攔截並開啟 Inventory GUI；玩家接受後自行重送；UUID、版本及時間持久化。更新條款務必提高 terms-version。 |
| 聊天審查 | Paper AsyncChatEvent HIGHEST；不自行重新全服廣播；同步事件不等待網路，直接攔截；每名玩家同一時間一則，並發上限、限流及超時。 |
| AI Provider | OpenAI-compatible Chat Completions 與 Gemini native generateContent；HTTPS 完整 endpoint、模型名稱、環境變數金鑰及額外認證 header。初審與複核需使用不同模型（名稱檢查，不代表已證明兩模型獨立或國別）。不自動搜尋或購買模型。 |
| 嚴格策略 | 初審 ALLOW 放行；兩模型同類別 BLOCK 才加分；分歧、未確認或 API 不可用在嚴格模式下暫不發送且不加分。可配置明確本地規則，命中攔截但不加分。未計分攔截可申訴。 |
| 七天積分 | Asia/Taipei 每週一 00:00 自然歸零；不刪歷史紀錄、不取消未到期處罰。門檻 3/5/8/12/16 分對應 5 分/30 分/2 小時/24 小時/7 天；禁言時長不疊加。 |
| 警告／禁言 | 私下通知積分、案件 ID、申訴連結及期限；ENFORCE 模式才自動禁言。撤銷案件後重新計算有效積分及剩餘禁言，不重新廣播舊訊息。 |
| 檢舉 | 玩家只能檢舉其 UUID 列於 Paper 最終事件 viewers 的訊息；選擇原因並確認；同一檢舉者重複檢舉同訊息不重複建立，其他檢舉者可有獨立案件；同一訊息最多一筆有效違規。 |
| 案件／複核 | 玩家自己的紀錄與申訴；管理員案件佇列、歷史、AI 再審、維持或撤銷、稽核紀錄。AI 再審不自動裁決申訴。原始文字、模型判定、Prompt SHA-256 與提示詞版本快照保存。 |
| 安全防護 | 本地指令/方塊操作/紅石/實體生成限流、大範圍爆炸阻斷、暫時隔離已定位異常區塊的特定事件及阻止玩家進入；只保存必要安全事件，不保存指令正文；預設先觀察。 |
| 封鎖 | 目前需管理員確認已識別 UUID 的安全事件，再由插件持久化 UUID 封鎖清單並踢出在線玩家，登入時阻止。可解除。不把單次限流、TPS 下降或玩家所在區塊直接當成惡意證據。 |
| 管理介面 | `/cg` 玩家 GUI、`/cg admin` 管理員 GUI；選用本機 Web 查閱面板（只讀）。 |
| 資料與費用 | SQLite、存取權限、保存期限、每日請求量上限、模型回覆大小限制、超時與熔斷。根據 API 回報 token 與人工填寫的費率估算費用，非真實帳單。 |

### 尚未完成或未經驗證的規格（不可當作已具備）

- 整個區塊的完整備份、回滾、回滾失敗後自動重置：**尚未實作**。不能只用 Bukkit `regenerateChunk()`（部分版本未實作且可能修改鄰近區塊）。本版本不會自動刪除方塊、區塊、實體或地圖檔案；安全事件介面會保留位置與證據，供管理員處置。區塊限制只是事件層部分隔離，不能保證停止既有實體或所有 tick、卸載區塊或讓已卡死的主執行緒恢復。
- 無人確認的自動永久 BAN：未啟用。必須先定義可靠的攻擊證據來源及可測試的辨識器，不能把高頻率或 TPS 當成惡意證明。現有封鎖清單屬插件自身，不是 Bukkit 全域封鎖清單；停用插件後不生效。被封鎖的玩家不能登入，需要另設管理員聯絡／申訴管道。
- 封包層漏洞偵測、完整行為溯源（方塊歷史／實體所有權）、TPS/MSPT 與外部 watchdog 整合、完整 Web 裁決功能、Discord 通知、完整管理員玩家歷史視圖、跨訊息語意上下文與模型標註抽樣統計：未實作。
- `/msg`、`/tell`、其他插件自行發送的聊天或跨服頻道不保證經過 AsyncChatEvent；需要核對實際插件。最終 viewers 是事件提供的接收者集合，不等於客戶端已收到；若另有插件在 HIGHEST 後改寫或取消事件，可能影響審查及紀錄。不得宣稱已相容所有聊天插件或 Signed Chat 路徑。
- 兩模型未配置、未比較實際價格與準確率，亦未執行外部 AI API 或 Cloudflare 配置；模型國別及使用地區授權須由部署者依服務商規範驗證。未配置 API 時 OBSERVE 不提供 AI 保障，PROTECT/ENFORCE 則暫不發送未確認訊息。
- 本地安全閾值需要實測。區塊隔離僅保護出生點範圍，尚未整合領地保護插件。預設 `security.enforce: false`，勿未經測試直接啟用。
- CI 或本機建置不等於實際遊戲服驗證。候選須另外測試遊戲內 GUI、與其他插件的相容性、網路與負載後，才可部署到正式服。

## 2. 建置

需要已安裝的 JDK 21 或 25（依目標版本）、Gradle 9.1.0（本專案未含 Gradle Wrapper）及可連線至 Gradle Plugin Portal、Maven Central、Paper Maven Repository 的建置環境。可以在非正式伺服器的開發電腦建置。

```bash
java -version
gradle --version
gradle clean check shadowJar -PmcVersion=1.21.11
# JDK 25 for the 26.3 target:
# gradle clean check shadowJar -PmcVersion=26.3
```

建置成功時預期輸出：`build/libs/AIChatGuard-<mcVersion>-0.4.4-appeals.1.jar`（不要安裝 `-thin.jar`）。`check` 會執行核心、SQLite JDBC、網路、安全策略及 Web HTTP 行為測試；任一失敗都不可部署。

只驗證不依賴伺服器套件的核心邏輯：

```bash
./scripts/test-core.sh
```

另外可執行 `gradle webPreview -PmcVersion=1.21.11` 驗證合成資料的管理台流程；依賴及啟用方式見 [Web 管理中心](docs/DASHBOARD.md)。

## 3. 測試服安裝與設定

1. 建立獨立測試服與完整世界備份，核對 Purpur 版本、Java、現有聊天、封鎖、領地及效能插件；不要先安裝到正式地圖。
2. 建置成功後，將 shadow JAR 放入測試服 `plugins/`，完整啟動。確認啟動日志有 AIChatGuard 成功啟用；如果插件啟動失敗並被停用，原生聊天可能繼續運作，並不保證 fail-closed。
3. 在 `plugins/AIChatGuard/config.yml` 配置兩個不同、可合法使用的模型及完整 HTTPS API endpoint，服務程序的環境變數設置 API 金鑰。不要將金鑰寫入 YAML、Git 或聊天。Gemini native endpoint 需包含實際模型路徑，`model` 須填同一模型名稱用於版本識別。OpenAI-compatible endpoint 必須是實際 Chat Completions 路徑；額外認證欄位按合法可用服務的官方規格填寫，`extra-auth-env` 環境變數值包含完整 header value。未配置任何 API 時不會呼叫外部服務。
4. 先保留 `mode: OBSERVE`，對 AI 只記錄、不加分；條款、資源防濫用及既有禁言／封鎖獨立運作。觀察正常／違規／政治對稱案例。通過測試後重啟切換 `PROTECT`，再切換 `ENFORCE`。安全模組先保持觀察，獨立確認閾值再開啟。
5. 設置適當第三方 AI 告知及資料保護政策。只傳目前待審訊息，不傳 UUID、IP 或其他玩家的歷史聊天；玩家自己打入訊息的敏感資料仍可能被送往第三方。確認服務商日誌、資料保存及適用規範後才能正式上線。

### 模式

| 模式 | AI 判斷 | 已確認違規加分 | 自動禁言 |
|---|---|---|---|
| OBSERVE | 觀察記錄，不因 AI 攔截 | 否 | 否 |
| PROTECT | 嚴格攔截、未確認暫停 | 是 | 否 |
| ENFORCE | 嚴格攔截、未確認暫停 | 是 | 是 |

切換模式、修改配置或 prompt 需完整重啟；不支援熱重載。已累積的積分仍會參與之後違規計算。處罰門檻目前採現行設定回算，因此修改門檻可能改變既有禁言的計算結果；有未結案處罰時勿直接更改門檻，先備份並另行驗證。

### 指令

- `/cg`：玩家中心
- `/cg rules`：條款
- `/cg report`：檢舉已記錄聊天
- `/cg appeal <案件ID>`：申訴；不帶 ID 查看個人案件
- `/cg admin`：管理中心（`chatguard.admin`，預設 OP）
- `/cg resolve <案件ID> uphold|revoke <理由>`：管理員裁決
- `/cg confirmattack <安全事件ID> <理由>`：人工確認有證據的攻擊，插件建立 UUID 封鎖
- `/cg unban <UUID> <理由>`：解除插件封鎖

### 選用 Web 面板

`web.enabled: false` 預設關閉。啟用時以 `http://127.0.0.1:8765/` 開啟 SentryBridge，需伺服器程序環境變數 `AI_CHATGUARD_WEB_TOKEN`（至少 32 字元，應使用安全隨機值）。不要放入 URL、公開反向代理或 log。一般登入仍唯讀；要在獨立測試服開放聊天申訴與裁決，另啟用 `web.appeals-enabled` 並以角色專屬登入碼操作。[使用說明](docs/DASHBOARD.md)

### 保存與備份

一般聊天 7 天、結案紀錄 30 天、安全事件 90 天為預設；待裁決案件及有效封鎖的關聯事件保留至處置，非隨週一重置清除。SQLite WAL 模式下不能在運行中只複製 `.db` 當作完整備份；停止伺服器後備份整個 `plugins/AIChatGuard/`，或使用合適的 SQLite 線上備份工具。插件自己的資料庫備份**不是世界區塊備份**。

本次只將 Paper／Purpur 根工程的 SQLite JDBC 更新至 3.53.4.0，包含上游 WAL 修正；不改資料表或資料目錄，不代表 Fabric、Forge 或 Velocity 的打包依賴也已升級。多臺伺服器仍不可直接共用同一 SQLite 檔。

## 4. 正式上線前驗證 Gate

- [ ] 已取得伺服器版本清單；核對各服 `/version`、`/plugins`、`java -version`，按實際目標建置並成功啟動。
- [ ] Gradle `check` / shadow JAR 成功；SQLite JDBC 測試全部通過，重啟後資料一致。
- [ ] 多位玩家測試首次同意／拒絕／重登／版本升級、GUI 防搬移、權限、誤判申訴、禁言時申訴。
- [ ] 實測正常與違規、多語言及政治對稱案例，記錄誤判漏判；確保模型的回傳格式及費率正確。
- [ ] 斷網、429、5xx、回傳過長、無效 JSON、API 逾時、並發飽和；不得加分或阻塞主執行緒。
- [ ] 週一跨日、重啟後禁言延續、重複檢舉、撤銷及權限隔離；確認原有聊天格式、接收者與私人頻道。
- [ ] 在複製地圖上測試安全閾值、區塊事件隔離與解除，觀察 TPS/MSPT；人工確認的封鎖及解除。
- [ ] 完整區塊備份／回滾／重置及可驗證的惡意攻擊自動識別尚未實作，須另完成並通過地圖復原及誤判測試，才可啟用。

## 5. 技術參考

- Paper 開發環境：https://docs.papermc.io/paper/dev/project-setup/
- 26.3 AsyncChatEvent：https://jd.papermc.io/paper/26.3/io/papermc/paper/event/player/AsyncChatEvent.html
- Paper Java 需求：https://docs.papermc.io/paper/getting-started/

## 6. 多服部署範圍

| 伺服器 | 本版目標 |
|---|---|
| Lobby 26.3 (Purpur) | 26.3 / Java 25 |
| survival / creative / lobby / 2B2T (Purpur) | 1.21.11 / Java 21 |
| xyx 小遊戲、Fabric 1.21.0 | 未支援，需 Fabric adapter |
| NeedsOfNature (Forge) | 未支援，需 Forge adapter |
| TECH 生電服 | 核心未知，不假設相容 |
| Velocity | 未支援，需代理端 adapter |

目前每個 Purpur 實例使用獨立 SQLite。條款、積分、禁言、封鎖與案件不跨服同步；不得宣稱玩家無法透過切服避開本地處罰。正式多服部署應先完成共享狀態服務及身份驗證，禁止多個伺服器直接共用同一 SQLite 檔。AI API 未配置時保持 OBSERVE。

CI: `.github/workflows/build.yml` 分別使用 Java 21/25 及 Gradle 9.1.0 執行 `check`、`shadowJar`，僅在成功時上傳對應目標 JAR；CI 成功也不等於實際 Purpur 啟動及地圖安全測試通過。
