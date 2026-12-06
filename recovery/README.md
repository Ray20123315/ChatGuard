# Offline chunk recovery (Linux)

This is a repair engine and optional local systemd supervisor, not an online
world editor. It never invokes Minecraft regenerateChunk. It operates on
exactly one authorized chunk's Anvil records (region, entities, poi, including
the selected chunk's external .mcc files). Other chunk records are preserved.
It validates sector allocation, record framing, identity, version, and hashes;
it does not decode all NBT or prove a backup is healthy.

Prepare a dedicated private queue and backup directory outside the world,
and copy config.example.json to a private config. A trusted operator sets the
actual world root, dimension path relative to it, identity, exact installed
server/data version, allow rectangles in chunk coordinates, protected rectangles,
and explicit allow_reset and allow_corroborated permissions. Keep spawn,
community builds, and mod-specific protected areas outside allow rectangles or
inside protect rectangles. A Bukkit world uses uid.dat; for other worlds create
a stable .chatguard-world-id UUID marker in the actual root while stopped.
If both markers exist they must match. Never replace them when restoring a
different world. The actual session.lock file must exist and be lockable.

Healthy baseline: after a verified clean server stop, run
python3 recovery/chunk_recovery.py --config CONFIG baseline WORLD UUID X Z
for each intended protected-by-recovery chunk. Baselines are immutable and
bound to exact world identity, chunk, version and dimension. A baseline is
not assumed healthy simply because it parses. Maintain normal full world
backups independently.

Confirmed jobs are written atomically by the server-side trusted queue API.
The operator may process one while stopped using:
python3 recovery/chunk_recovery.py --config CONFIG run

The engine takes a complete pre-image of all affected region and external files,
writes and verifies staged post-images, records PREPARED and APPLYING before
changing files, then verifies all resulting file SHA-256 hashes and commits.
It prefers a verified healthy baseline. If the baseline is absent or structurally
invalid, it may reset exactly that chunk only when allow_reset is explicitly
true. A write/backup/locking error does NOT trigger destructive fallback. On
an interrupted/failed apply it restores exact pre-images if the current files
match known pre/post hashes; otherwise it stops for operator recovery. Unfinished
transactions block further repair. A failed PREPARING job needs manual review;
it cannot have written to the world.

After an interrupted APPLYING/PREPARED transaction, use recover JOB_UUID while
stopped. After a committed operation, use undo JOB_UUID while stopped to restore
only the selected chunk from the verified pre-image, preserving other chunks'
later changes. Backups are retained, never silently deleted. A target outside
allowlist, protected area, unknown/corrupt record format, unavailable lock,
disk failure, mismatched identity or oversized region blocks mutation.

For automatic operation set automatic_supervisor=true and the actual named
systemd unit after review, then run the supervise subcommand from an independently
configured privileged timer or service. It checks queue authorization, stops
only the configured unit, verifies clean inactive status, processes one job
and starts the service only after commit. A failed repair leaves it stopped.
Run as an account permitted to operate only the intended service. The timer
must not run concurrently with the game or another recovery process. Disable
automatic restarts/alternate launchers during recovery; use the normal game
session lock as a second guard. Do not place the world or backup on network FS.

Runtime verification is separate: after boot, use a trusted local monitor or
operator to test server readiness, target chunk loading and sustained tick
health. Submit the measured result:
python3 recovery/chunk_recovery.py --config CONFIG report JOB_UUID recovered "evidence"
or report JOB_UUID failed "evidence". A failed *rollback* report queues a
single reset retry if the world explicitly permits reset. A failed reset never
recurses. Do not claim repaired merely because files were written or systemd
started. Actual target-chunk runtime health is not simulated by this tool.

Custom mod data stored outside Anvil region/entities/poi (e.g. global networks,
claims, player inventories) is not automatically restored. A reset may destroy
legitimate objects in the selected chunk; use allowlists and full backups.
World-generation changes or modpack mismatches can change regenerated terrain.
No complete anti-crash guarantee, no online production repair tests performed.

Tests: python3 -m unittest discover -s recovery/tests -v

Optional watchdog: if the supervisor is authorized and watchdog.enabled=true, the server-written tick-originated heartbeat is checked when no repair is queued. A stale heartbeat can trigger one clean stop/start per cooldown. A missing heartbeat, failed/forced stop, unfinished repair, or invalid heartbeat does not authorize a restart. The watchdog never modifies world files. Use a per-server queue/backup directory and separate systemd service configuration. A restart request is not runtime health verification.
