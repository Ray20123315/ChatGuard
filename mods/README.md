# ChatGuard native Mod adapters — v0.3.1-dev

Three server-side development targets. Each builds its own JAR; do not install the Bukkit JAR on a mod loader.

| Directory | Minecraft | Loader | Java | Gradle |
|---|---|---|---|---|
| fabric-1.21 | exactly 1.21 | Fabric Loader 0.16.14 + Fabric API 0.102.0+1.21 | 21 | 8.8 |
| fabric-26.2 | exactly 26.2 | Fabric Loader 0.19.3 + Fabric API 0.149.1+26.2 | 25 | 9.5.1 |
| forge-1.21.11 | exactly 1.21.11 | Minecraft Forge 61.2.4 (not NeoForge) | 21 | 9.5.1 |

All use the existing Policy, StrictDecision, AiClient and Store sources directly. Keep the Purpur build unchanged. The JAR must contain the SQLite dependency; Fabric uses Loom include, Forge uses JarJar. Minecraft's Gson is reused. No API keys are included.

## Commands

Install the loader-specific JAR into mods/ plus the matching Fabric API where appropriate. On startup config/chatguard contains chatguard-native.properties, moderation.txt, review.txt and moderation.db. Add administrator UUIDs (comma-separated) in admin.uuids and restart; an OP is not implicitly an admin. Configure authorized AI endpoints and environment-variable credentials after testing. Start OBSERVE, then PROTECT, then ENFORCE.

- /cg or /chatguard: vanilla chest UI.
- /cg terms, /cg rules, /cg accept VERSION: versioned terms.
- /cg status, /cg cases, /cg appeal ID: points and cases.
- /cg report: list actual recorded unfiltered deliveries; /cg report MESSAGE_UUID CATEGORY.
- /cg admin, /cg queue, /cg history, /cg case ID, /cg review ID.
- /cg resolve ID uphold|revoke REASON, /cg stats, /cg incidents.
- /cg confirmattack INCIDENT_ID REASON, /cg unban UUID REASON.

## Scope and deployment gates

The native mixin gates ordinary public player-chat at the original broadcast boundary after vanilla filtering, releases the original PlayerChatMessage (not a system-chat reconstruction), and collects matching unfiltered recipient evidence from the native delivery path. Queue saturation, uncertainty and outages do not add points. Reviewed local-deny.N literals can hold a message without an AI request or points. The local ban set is loaded at startup, updated with persistent administrator-confirmed bans, and checked immediately at join. In OBSERVE, chat is allowed after consent even when the model is unavailable. There is at most one pending normal chat per player; stale/closed sessions are not replayed. This is a development implementation, not verified in a production server.

Private messages, commands such as /me, mod-defined/custom chat channels, signed-chat command ordering, GUI inventory synchronization, Forge client compatibility and Mixin target resolution need integration testing. The optional shared read-only Web dashboard binds 127.0.0.1 and requires the configured environment token. Set web.enabled=true only after validation. The port does not yet implement all of the Purpur native security listeners. Only block-break burst detection and administrator-confirmed local bans are included; automatic attribution of crash attempts, full chunk backup/rollback/reset and shared cross-server storage remain outstanding. A burst is not evidence of malicious intent; observe first and preserve protected builds. Do not enable destructive recovery.

## Build

From repository root (use the corresponding Java runtime and Gradle):

- gradle -p mods/fabric-1.21 clean check build
- gradle -p mods/fabric-26.2 clean check build
- gradle -p mods/forge-1.21.11 clean check jarJar

The workflow builds all three, runs the existing core/JDBC tests and uploads version-specific development JARs only when the jobs succeed. Building is not a server smoke test.

## Dedicated-server validation

The runtime checks that the required chat mixin actually adds its marker interface before ChatGuard starts. A missing hook aborts startup instead of silently allowing unmoderated public chat.

The smoke harness launches the packaged distribution with the pinned official loader, a fresh temporary flat world, localhost binding, no production credentials and no real AI requests. It checks actual startup, the required hook, SQLite integrity and tables, Web API authentication, /cg registration, and orderly shutdown. It does not verify player chat or GUI interaction; those still require client integration tests.

Run the harness unit tests with `python3 mods/tools/smoke_server.py --self-test`. Archive-only validation is `python3 mods/tools/smoke_server.py --target fabric-1.21 --jar PATH --verify-only`.

Before running Minecraft, review the [Minecraft EULA](https://www.minecraft.net/en-us/eula). CI does not accept it automatically. If the repository owner explicitly agrees to use Minecraft for these isolated tests, set the Actions repository variable `CHATGUARD_ACCEPT_MINECRAFT_EULA` to `true` and run the build workflow again. For a local test, explicitly set that same environment variable to `true` and invoke the harness without `--verify-only`. This creates an EULA file only in the temporary test directory; it does not modify or access any existing server. Without consent the boot test is skipped in CI and local execution refuses to start. Do not interpret a skipped smoke test as passing.
