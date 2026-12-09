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

The frontend is packaged in web/index.html, web/dashboard.css and web/dashboard.js.
No CDN, fonts, third-party tracking, localStorage, cookies, or external requests.
The token is only held in page memory and sent as a Bearer header. Lock clears
the displayed data and aborts requests. The server retains the existing GET-only
policy and exact host check. CSP now allows only same-origin JS and CSS.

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

No browser-based punishment or world mutation is added. Use the in-game
authorized GUI or the existing trusted local security commands.

Browser tests run against an explicitly synthetic SQLite fixture served by the real WebPanel, not production data. `gradle webPanelTest` runs the local HTTP contract tests. `gradle webPreview` additionally runs the Playwright browser checks after installing Python Playwright and Chromium. CI exports the synthetic-data screenshots as a layout review artifact. No Minecraft startup or EULA acceptance is needed for these tests.

The snapshot includes generatedAt (server epoch milliseconds). All date labels use that timestamp in Asia/Taipei; fixture tests freeze the server clock to avoid midnight races. Browser CI uses a pinned Ubuntu 24.04 runner with CJK fonts.

Narrow screens use stacked record cards with the same table content and directly accessible detail buttons. The browser test covers cases and incidents at phone widths (including 320px) without a forced click or horizontal scroll workaround.
