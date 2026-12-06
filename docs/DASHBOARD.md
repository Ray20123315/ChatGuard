# Web 管理中心

This is a self-contained, read-only local dashboard for Purpur, Fabric and Forge.
Enable the existing optional web setting and set the configured token environment
variable (at least 32 characters). The listener still binds only 127.0.0.1 and
validates Host. Use localhost with the configured port (or an authorized SSH
local port forwarding setup using the corresponding Host). Do not expose the
listener or token to the public Internet.

The frontend is packaged in web/index.html, web/dashboard.css and web/dashboard.js.
No CDN, fonts, third-party tracking, localStorage, cookies, or external requests.
The token is only held in page memory and sent as a Bearer header. Lock clears
the displayed data and aborts requests. The server retains the existing GET-only
policy and exact host check. CSP now allows only same-origin JS and CSS.

The dashboard uses authenticated /api/dashboard, a bounded transaction-consistent snapshot of stats, queue, history, incidents and ready nodes. Existing /api/stats, /api/cases, /api/history, /api/incidents and /api/network remain available. Stats count observed rule hits as well as actual
blocks, not just violations. Queue and history return at most 46 records each;
incidents return at most 45. Network lists only registered, nonexpired heartbeat
leases, not a full roster or runtime performance guarantee. The browser filters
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
