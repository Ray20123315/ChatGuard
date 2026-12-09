# SentryBridge Web 管理中心（原 ChatGuard）

This is the plugin's self-hosted, read-only dashboard. The Paper/Purpur
candidate packages the website in its JAR so it uses the real plugin data
without a second identity service, database, or hosted copy of player records.
The compatible plugin ID, config location and permissions are unchanged.

## 開啟網站

1. Start with an isolated Paper/Purpur test server and leave the production
   plugin unchanged. In `plugins/AIChatGuard/config.yml`, set `web.enabled: true`.
2. Inject a strong, randomly generated token of at least 32 characters into
   the server process via `AI_CHATGUARD_WEB_TOKEN` (or the variable named by
   `web.token-env`). Restart the test process. The token must not appear in
   source control, URLs, shell history, or screenshots.
3. On that host, open `http://127.0.0.1:8765/` (or the configured port), enter
   the token and choose 登入管理中心. When finished, choose 鎖定 to clear the page.

The listener binds only `127.0.0.1` and checks the Host header. For authorized
remote maintenance use a private SSH local port forward with the same port
on both sides, not public DNS or a public reverse proxy. The token permits
read access to case data; give it only to authorized administrators. No site
hosting is required, and the production port should not be published.

The frontend is packaged with the plugin's web assets.
No CDN, fonts, third-party tracking, localStorage, cookies, or external requests.
The token is only held in page memory and sent as a Bearer header. Lock clears
the displayed data and aborts requests. The general console remains GET-only;
only the two opt-in appeal routes accept same-origin POST. The listener checks
Host and CSP allows only same-origin JS and CSS.

The dashboard uses authenticated /api/dashboard, a bounded transaction-consistent snapshot of stats, queue, history, incidents and ready nodes. Existing /api/stats, /api/cases, /api/history, /api/incidents and /api/network remain available. Stats count observed rule hits as well as actual
blocks, not just violations. Queue and history return at most 46 records each;
incidents return at most 45. Network lists up to 128 registered, nonexpired heartbeat
leases, not a full roster or runtime performance guarantee. A truncated list
does not represent an exact total. The browser filters
the returned records locally; it does not claim to search the full database.
Costs are estimates based on configured rates. Empty values and failed requests
do not become fabricated statistics. Automatic refresh is every 30 seconds when
the page is visible; errors retain last successful data with a stale warning,
except invalid authorization, which locks and clears the display.

## 網頁申訴（隔離測試、預設關閉）

The shared dashboard token can only read data. It cannot submit or decide
appeals. To test the separate appeals workflow on a standalone Paper/Purpur
server with `online-mode=true` and no configured `network.shared-db`, set
`web.appeals-enabled: true` (as well as `web.enabled: true`) and restart.
Never enable this on a public proxy or expose the local console port.

- **玩家**：在遊戲內輸入 `/cg webappeal`，點擊複製登入碼，再貼到網站的申訴入口。選擇自己的可申訴案件、填寫理由，送出後可以查看案號、進度與結果。
- **管理員**：具有 `chatguard.admin` 的在線帳號輸入 `/cg webreview`。用個人登入碼進入申訴佇列，確認原案及理由後，選擇維持或撤銷；理由必填，裁決依既有規則入庫並留下操作人稽核。
- **權限與期限**：登入碼約 10 分鐘有效，不放進網址。離開遊戲即吊銷；每次管理員操作會再核對在線身分與權限。不要把登入碼傳給其他人。一般讀取用的 `AI_CHATGUARD_WEB_TOKEN` 不可用來裁決。

This is a private, self-hosted workflow bundled in the plugin. It does not
create a public appeal portal; users must already have an authorized private
route to the test site or they can keep using the in-game flow. It adds no
ability to edit worlds, ban arbitrary players, or reverse an already final
appeal. An already-issued outcome is shown instead of making a duplicate.
This covers chat violations and held messages, not login/security bans; a
player who cannot log into the game needs the server's separate contact path.

Browser tests run against an explicitly synthetic SQLite fixture served by the real WebPanel, not production data. `gradle webPanelTest` runs the local HTTP contract tests. `gradle webPreview` additionally runs the Playwright browser checks after installing Python Playwright and Chromium. CI exports the synthetic-data screenshots as a layout review artifact. No Minecraft startup or EULA acceptance is needed for these tests.

The snapshot includes generatedAt (server epoch milliseconds). All date labels use that timestamp in Asia/Taipei; fixture tests freeze the server clock to avoid midnight races. Browser CI uses a pinned Ubuntu 24.04 runner with CJK fonts.

Narrow screens use stacked record cards with the same table content and directly accessible detail buttons. The browser test covers cases and incidents at phone widths (including 320px) without a forced click or horizontal scroll workaround.

任務捷徑、檢視切換、數字更新與成功回執有短動效；作業系統開啟「減少動態效果」時會停用，不影響任何操作或案件狀態。
