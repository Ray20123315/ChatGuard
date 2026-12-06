# Security and recovery deployment

No universal plugin can stop every malformed packet, upstream network flood, JVM hang or unknown exploit. ChatGuard's safety policy uses bounded local counters and confirmed evidence, not LLMs or TPS alone. All automatic punishment/repair settings are off by default. Start with observation and measure legitimate farms, mod tools and network load.

Purpur: rate limits for player commands and block actions; entity spawn, redstone, explosion, piston, hopper and interaction restrictions; temporary chunk quarantine; protected spawn radius and explicit protected chunk IDs. Native Fabric/Forge: ordinary public chat hook, block-break, entity-spawn and optional mapped unsigned-command and neighbor-update hooks. A neighbor-update signal is broad, not proof of a redstone exploit. Optional native hooks and custom mod paths require live verification; native event limits do not cover all Purpur events. Do not assume full packet protection. Use Paper packet-limiter and Velocity/firewall controls per official documentation, and supported version-specific anti-exploit mods; verify compatibility before activation.

Verified actor: a local trusted detector can issue at the actual Purpur console:
  cgsecurity confirm PLAYER_UUID DETECTOR EVENT_UUID EVIDENCE
or at the enabled Velocity local console (security.accept-trusted-evidence=true):
  cgnet confirm-attack PLAYER_UUID DETECTOR EVENT_UUID EVIDENCE
The source and unique event UUID are audited. A confirmed direct event atomically creates the incident and UUID ban in the shared store; replay after unban cannot re-ban. No client plugin-message RPC, no arbitrary external HTTP or AI ban endpoint. A detector must independently prove the actor/action; nearest-player, low TPS, and one threshold crossing never prove malicious intent.

Optional automated repeated-abuse ban: when security.enforce and security.auto-ban-confirmed-abuse are enabled, direct denied command and block-action events must recur after warning, across separate time buckets and multiple categories. Admin exemptions apply. This is an explicit server abuse policy (not proof of malicious intent); disabled by default and needs calibrated thresholds, especially for modded servers.

Confirmed chunk:
- Purpur local console: cgsecurity chunk WORLD X Z EVIDENCE
- Native configured admin: /cg repairchunk X Z EVIDENCE (only explicitly mapped overworld).
- Optional corroborated automatic queue requires repeated distinct chunk activity signals and elevated tick time, plus explicit opt-in and area allowlist. False positives remain possible, so use only designated disposable or fully backed-up regions; never use this mode for community builds or spawn.
- Set security.enforce, recovery.queue, exact allowed worlds/identity and allow-rectangles, plus protected rectangles, in the backend configuration. The independent offline config must also explicitly allow the same area. Queue files persist; a pending job re-isolates its chunk on next startup. Queue does not run shell commands or mutate region files from Minecraft.
- Set up the separate Linux recovery supervisor only after fixture and real test-world validation. See recovery/README.md. Start with full backups, verify real world identity, capture healthy baselines, keep backups private and check ownership.
- Runtime verification and report from a trusted local operator/monitor is required; only a reported failed rollback can queue a reset retry. I/O failures never authorize reset. A successful reset is not proof a lag problem is resolved.

The local tick-originated heartbeat in a configured queue supports the external supervisor watchdog; stale shared-node heartbeats also prevent Velocity routing to an unready backend. This is mitigation and safe recovery, not a promise that a frozen JVM can execute event handlers.

Platform-specific runtime tests still require Minecraft EULA opt-in, actual loader/version, mod list, and a non-production world. Never enable destructive repair before restoration tests.
