# Network Lab: isolated realm and settlement contract

This directory is a test harness for ChatGuard. Nothing here is loaded by the proxy, game plugins, or their Gradle source sets. It does not change global login enforcement, existing databases, live inventory or player authentication. Do **not** point it at a real server database. No services, credentials, real accounts, world files or ports are required.

## Run

From the repository root:

- Offline reference tests and a small demo: `python3 -B tools/network-lab/run_lab.py` (Windows: `py -3 -B tools/network-lab/run_lab.py`). Python 3.10+ and its built-in SQLite support are sufficient. Add `--tests-only` or `--demo-only` for either part.
- JVM interoperability checks: `gradle --no-daemon -p tools/network-lab check`. Use JDK 21, Gradle 9.1.0 and Python. On a machine whose Python command is `python`, append `-Ppython=python`. The isolated Gradle build resolves only the same three Maven dependency versions already specified in the main build and verifies SHA-256 before executing. It is **not** part of the release build. With the artifacts cached Gradle can be run with `--offline`.
- If the three verified JARs are already available, no Gradle or network is needed: `python3 -B tools/network-lab/test_jvm.py --classpath "<sqlite-jdbc-3.49.1.0.jar>:<gson-2.12.1.jar>:<slf4j-api-2.0.17.jar>"`. Replace each placeholder with the file path; Windows uses `;` instead of `:`. Use the SHA-256 values in [build.gradle](build.gradle). Both test commands create disposable databases; the JVM suite compiles into a temporary directory and launches separate JVMs against the same fixture file.

## What is exercised

| Operation | Proved by the test harness |
|---|---|
| Route a synthetic identity by the **resolved** destination node | Ordinary cases block just one realm, including both its nodes; the lobby and unrelated realm stay available. Unknown identities/destinations or missing/unavailable records fail closed. |
| Issue, replay and revoke cases | One immutable ID binds to an identity and a realm. Replaying an issue does not resurrect a revoked case. Revoking one case does not clear a second case. JVM and Python observe the same persisted result. |
| Preview synthetic legacy cases | No input is applied. Missing/unknown provenance returns `QUARANTINED`, a known gameplay node returns `REVIEW_ONLY`. A hint is not adjudication; this is not migration or removal of existing bans. |
| Escrow a synthetic extraction kit | A whole batch moves atomically from the correct owners' extraction stash into match escrow, or none moves. Unknown, wrong-owner, wrong-realm, locked and spent gear is rejected. |
| Cancel or settle once | Cancellation returns original items. The example extraction outcome returns survivors' original items; other items are kept in a non-spendable sink. Both command IDs and natural match IDs detect replays/conflicts. Replays must not affect an item already carried into a later match. This is an example, not a final game economy. |
| Recovery | Python hard-stops an actual child process on either side of COMMIT, tests concurrent competing writers and restores a synthetic SQLite backup. Separate JVM tests read/write the **same** rows, retry settlements across runtimes, and verify rollback after a partial-kit inconsistency. The JVM is not being killed in those crash tests. |

The reference database (`lab.py`) contains only fixed test identities and a fixture-only item issuer. `NetworkLab.java` is a native Java/JDBC adapter for scoped admission, case issue/revoke and settlement, with independent implementations of those operations, not a process wrapper around Python. The Python fixture owns schema creation, initial inventory, match opening and legacy previews. A nonempty approved manifest is required before either runtime can settle. Both readers require a matching application ID and schema version and reject non-DELETE journal modes. The JDBC version is kept for **isolated baseline comparability**, not recommended for production. The identity strings, node names, and CLI arguments are not authentication or permission controls.

## Integration boundary

[Current Store](../../src/main/java/tw/chatguard/core/Store.java) keys existing security bans by player, and [VelocityGuard](../../velocity/src/main/java/tw/chatguard/velocity/VelocityGuard.java) checks them at proxy login and sweeps connected players. Installing this test harness does **not** replace any of those paths; do not infer that existing servers now enforce per-realm bans. For more on ChatGuard's single-host shared store, see [NETWORK.md](../../docs/NETWORK.md).

Before a runtime adapter is enabled, verify actual proxy/backend versions, authenticated identity and trusted node bindings, the effective destination on first entry and every switch/redirect, backend admission and targeted handling of current sessions. A final target can differ from the initial request ([Velocity event](https://jd.papermc.io/velocity/3.3.0/com/velocitypowered/api/event/player/ServerPreConnectEvent.html)). Existing global enforcement must not silently run in parallel. Keep unauthenticated direct backend access closed ([Velocity security](https://docs.papermc.io/velocity/security/)). Migration needs a reviewed scope map, snapshot/restore rehearsal, treatment of unresolved old cases and incompatible nodes, and an explicit cutover. Account auth, actual player inventory, TTLs, admin authorization, audit, monetary flows and live load are outside this harness. A SQLite transaction cannot cover a game's separately persisted inventory; a future design must reconcile that boundary before issuing real items.
