#!/usr/bin/env python3
"""Boot an isolated, packaged server mod; never touches an existing server directory."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import queue
import re
import secrets
import signal
import shutil
import socket
import sqlite3
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
import zipfile

TARGETS = {
    "fabric-1.21": ("1.21", "0.16.14", "0.102.0+1.21"),
    "fabric-26.2": ("26.2", "0.19.3", "0.149.1+26.2"),
    "forge-1.21.11": ("1.21.11", "61.2.4", None),
}
FABRIC_INSTALLER = "1.1.2"
FORGE_INSTALLER_SHA1 = "d110e0020d37995f8d7bf92fb6b90b0aa34ec4c2"
TABLES = {"consent", "messages", "viewers", "cases", "audit", "incidents",
          "security_bans", "usage"}
FATAL = re.compile(r"MixinApplyError|InvalidMixinException|InjectionError|"
                   r"ChatGuard startup failed|ChatGuard chat interception mixin is absent|"
                   r"Failed to start the minecraft server", re.I)


def download(url, path):
    with urllib.request.urlopen(url, timeout=90) as response, path.open("wb") as out:
        shutil.copyfileobj(response, out)


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def verify_db(db):
    if not db.is_file():
        raise RuntimeError("SQLite file not created: " + str(db))
    with sqlite3.connect(db.as_uri() + "?mode=ro", uri=True, timeout=10) as conn:
        tables = {r[0] for r in conn.execute("SELECT name FROM sqlite_master WHERE type='table'")}
        if not TABLES <= tables:
            raise RuntimeError("Missing SQLite tables: " + str(TABLES - tables))
        if conn.execute("PRAGMA quick_check").fetchone() != ("ok",):
            raise RuntimeError("SQLite quick_check failed")


def replace_properties(config, changes):
    lines = config.splitlines()
    for key, value in changes.items():
        lines = [line for line in lines if not line.startswith(key + "=")]
        lines.append(key + "=" + str(value))
    return "\n".join(lines) + "\n"


def verify_jar(target, jar):
    if not jar.is_file():
        raise RuntimeError("Mod JAR not found")
    with zipfile.ZipFile(jar) as z:
        names = set(z.namelist())
        required = {"tw/chatguard/NativeGuard.class", "tw/chatguard/mod/NativeChatHook.class",
                    "tw/chatguard/mod/mixin/NativeChatMixin.class",
                    "chatguard-native.properties", "chatguard.mixins.json"}
        if not required <= names:
            raise RuntimeError("Missing packaged classes/resources: " + str(required - names))
        mixin = json.loads(z.read("chatguard.mixins.json"))
        if not mixin.get("required") or "NativeChatMixin" not in mixin.get("mixins", []):
            raise RuntimeError("Chat mixin is not required")
        if target.startswith("fabric"):
            mod = json.loads(z.read("fabric.mod.json"))
            if mod["id"] != "chatguard" or mod["environment"] != "server" or \
                    "chatguard.mixins.json" not in mod["mixins"]:
                raise RuntimeError("Fabric metadata mismatch")
        else:
            manifest = z.read("META-INF/MANIFEST.MF").decode("utf-8")
            manifest = re.sub(r"\r?\n ", "", manifest)
            if not re.search(r"^MixinConfigs:\s*chatguard\.mixins\.json\s*$", manifest, re.M):
                raise RuntimeError("Forge packaged JAR missing MixinConfigs manifest entry")
            if "META-INF/mods.toml" not in names:
                raise RuntimeError("Forge mod metadata missing")
        if not any("sqlite-jdbc" in name and name.endswith(".jar") for name in names):
            raise RuntimeError("SQLite nested jar missing")
        if z.testzip() is not None:
            raise RuntimeError("Corrupt mod archive")
        return z.read("chatguard-native.properties").decode("utf-8")


def configure(root, config, port, web_port):
    cfg = root / "config" / "chatguard"
    cfg.mkdir(parents=True)
    (cfg / "chatguard-native.properties").write_text(replace_properties(config, {
        "mode": "OBSERVE", "web.enabled": "true", "web.port": web_port,
        "web.token-env": "CHATGUARD_SMOKE_WEB_TOKEN", "primary.endpoint": "",
        "primary.model": "", "review.endpoint": "", "review.model": "",
        "security.enforce": "false", "admin.uuids": "",
    }), encoding="utf-8")
    (root / "server.properties").write_text(
        f"server-ip=127.0.0.1\nserver-port={port}\nonline-mode=true\n"
        "enable-query=false\nenable-rcon=false\nwhite-list=true\n"
        "level-type=minecraft:flat\nview-distance=2\nsimulation-distance=2\n"
        "max-players=2\nmotd=ChatGuard isolated smoke test\n", encoding="utf-8")


def install(target, root):
    mc, loader, api = TARGETS[target]
    if target.startswith("fabric"):
        launcher = root / "fabric-server.jar"
        download(f"https://meta.fabricmc.net/v2/versions/loader/{mc}/{loader}/{FABRIC_INSTALLER}/server/jar", launcher)
        filename = f"fabric-api-{api}.jar"
        download(f"https://maven.fabricmc.net/net/fabricmc/fabric-api/fabric-api/{api}/{filename}",
                 root / "mods" / filename)
        return ["java", "-Xms512M", "-Xmx2G", "-jar", str(launcher), "nogui"]
    version = f"{mc}-{loader}"
    installer = root / "forge-installer.jar"
    download(f"https://maven.minecraftforge.net/net/minecraftforge/forge/{version}/forge-{version}-installer.jar", installer)
    if hashlib.sha1(installer.read_bytes()).hexdigest() != FORGE_INSTALLER_SHA1:
        raise RuntimeError("Forge installer does not match official version checksum")
    subprocess.run(["java", "-jar", str(installer), "--installServer"], cwd=root,
                   check=True, timeout=720)
    if not (root / "run.sh").is_file():
        raise RuntimeError("Forge did not generate run.sh")
    (root / "user_jvm_args.txt").write_text("-Xms512M\n-Xmx2G\n", encoding="ascii")
    return ["bash", "run.sh", "nogui"]


def verify_web(port, token):
    url = f"http://127.0.0.1:{port}/api/stats"
    # Bypass environment proxy settings, even on the test runner.
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    try:
        opener.open(url, timeout=10).close()
    except urllib.error.HTTPError as exc:
        if exc.code != 401:
            raise
    else:
        raise RuntimeError("Unauthenticated dashboard request unexpectedly succeeded")
    req = urllib.request.Request(url, headers={"Authorization": "Bearer " + token})
    with opener.open(req, timeout=10) as response:
        stats = json.load(response)
    expected = {"messages", "blocked", "uncertain", "pending", "requests", "errors"}
    if not expected <= set(stats) or stats["requests"] != 0:
        raise RuntimeError("Unexpected smoke stats: " + repr(stats))


def smoke(target, jar, log_path, timeout):
    if os.environ.get("CHATGUARD_ACCEPT_MINECRAFT_EULA") != "true":
        raise RuntimeError("Dedicated-server test requires explicit Minecraft EULA consent. "
                           "Read https://www.minecraft.net/en-us/eula and opt in first.")
    config = verify_jar(target, jar)
    with tempfile.TemporaryDirectory(prefix="chatguard-smoke-") as temporary:
        root = Path(temporary).resolve()
        (root / "mods").mkdir()
        shutil.copy2(jar, root / "mods" / jar.name)
        port, web_port = free_port(), free_port()
        while web_port == port:
            web_port = free_port()
        configure(root, config, port, web_port)
        (root / "eula.txt").write_text("eula=true\n", encoding="ascii")
        command = install(target, root)
        token = secrets.token_hex(32)
        env = dict(os.environ)
        # Ensure test never consumes production credentials.
        for key in list(env):
            if key.startswith("AI_CHATGUARD_"):
                del env[key]
        env["CHATGUARD_SMOKE_WEB_TOKEN"] = token
        log_path.parent.mkdir(parents=True, exist_ok=True)
        proc = subprocess.Popen(command, cwd=root, env=env, stdin=subprocess.PIPE,
                                stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                text=True, encoding="utf-8", errors="replace", bufsize=1,
                                start_new_session=True)
        lines = queue.Queue()

        def reader():
            with log_path.open("w", encoding="utf-8") as log:
                for line in proc.stdout:
                    log.write(line)
                    log.flush()
                    print(line.rstrip(), flush=True)
                    lines.put(line)
            lines.put(None)

        thread = threading.Thread(target=reader, daemon=True)
        thread.start()
        try:
            deadline = time.monotonic() + timeout
            started = ready = False
            while not (started and ready):
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise RuntimeError("Timed out before mod and Minecraft readiness")
                try:
                    line = lines.get(timeout=min(remaining, 2))
                except queue.Empty:
                    if proc.poll() is not None:
                        raise RuntimeError("Server exited before readiness")
                    continue
                if line is None or FATAL.search(line):
                    raise RuntimeError("Dedicated-server startup failed")
                started |= "ChatGuard native adapter started in OBSERVE" in line
                ready |= bool(re.search(r'Done \([0-9.]+s\)!', line))
            verify_db(root / "config" / "chatguard" / "moderation.db")
            verify_web(web_port, token)
            proc.stdin.write("help cg\n")
            proc.stdin.flush()
            help_deadline = time.monotonic() + 15
            while time.monotonic() < help_deadline:
                try:
                    line = lines.get(timeout=1)
                except queue.Empty:
                    continue
                if line is None or FATAL.search(line):
                    raise RuntimeError("Server stopped during command registration check")
                if re.search(r"(?<![\w/])/cg(?:\s|$)", line):
                    break
            else:
                raise RuntimeError("No /cg command registration in help output")
            proc.stdin.write("stop\n")
            proc.stdin.flush()
            if proc.wait(timeout=90) != 0:
                raise RuntimeError("Server did not exit cleanly")
            thread.join(timeout=5)
            verify_db(root / "config" / "chatguard" / "moderation.db")
            print("PASS: packaged dedicated server boot, required mixin marker, "
                  "SQLite, authenticated web API, /cg registration and clean shutdown")
        finally:
            if proc.poll() is None:
                try:
                    proc.stdin.write("stop\n")
                    proc.stdin.flush()
                    proc.wait(timeout=15)
                except (OSError, subprocess.TimeoutExpired):
                    try:
                        os.killpg(proc.pid, signal.SIGKILL)
                    except ProcessLookupError:
                        pass
                    proc.wait(timeout=10)
            thread.join(timeout=5)


class SmokeUnitTests(unittest.TestCase):
    def test_properties(self):
        self.assertEqual(replace_properties("# comment\nmode=ENFORCE\nmode=PROTECT\nx=y\n",
                                             {"mode": "OBSERVE"}), "# comment\nx=y\nmode=OBSERVE\n")

    def test_db(self):
        with tempfile.TemporaryDirectory() as directory:
            p = Path(directory) / "test.db"
            with sqlite3.connect(p) as conn:
                for table in TABLES:
                    conn.execute("CREATE TABLE " + table + " (id INTEGER)")
            verify_db(p)
            with sqlite3.connect(p) as conn:
                conn.execute("DROP TABLE audit")
            with self.assertRaises(RuntimeError):
                verify_db(p)

    def test_jar(self):
        with tempfile.TemporaryDirectory() as directory:
            p = Path(directory) / "test.jar"
            with zipfile.ZipFile(p, "w") as z:
                for name in ("tw/chatguard/NativeGuard.class", "tw/chatguard/mod/NativeChatHook.class",
                             "tw/chatguard/mod/mixin/NativeChatMixin.class", "META-INF/jars/sqlite-jdbc.jar"):
                    z.writestr(name, b"test")
                z.writestr("chatguard.mixins.json", json.dumps({"required": True, "mixins": ["NativeChatMixin"]}))
                z.writestr("chatguard-native.properties", "mode=OBSERVE")
                z.writestr("fabric.mod.json", json.dumps({"id": "chatguard", "environment": "server",
                                                          "mixins": ["chatguard.mixins.json"]}))
            self.assertEqual(verify_jar("fabric-1.21", p), "mode=OBSERVE")
            with self.assertRaises((RuntimeError, KeyError)):
                verify_jar("forge-1.21.11", p)

    def test_eula_gate(self):
        from unittest.mock import patch
        with patch.dict(os.environ, {"CHATGUARD_ACCEPT_MINECRAFT_EULA": "false"}):
            with self.assertRaisesRegex(RuntimeError, "explicit Minecraft EULA"):
                smoke("fabric-1.21", Path("nonexistent.jar"), Path("not-created.log"), 1)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--self-test", action="store_true")
    parser.add_argument("--target", choices=TARGETS)
    parser.add_argument("--jar", type=Path)
    parser.add_argument("--log", type=Path, default=Path("smoke-server.log"))
    parser.add_argument("--verify-only", action="store_true")
    parser.add_argument("--timeout", type=int, default=300)
    args = parser.parse_args()
    if args.self_test:
        suite = unittest.defaultTestLoader.loadTestsFromTestCase(SmokeUnitTests)
        return 0 if unittest.TextTestRunner(verbosity=2).run(suite).wasSuccessful() else 1
    if not args.target or not args.jar:
        parser.error("--target and --jar are required")
    if args.verify_only:
        verify_jar(args.target, args.jar.resolve())
        print("PASS: packaged mod metadata, required chat hook and nested SQLite")
    else:
        smoke(args.target, args.jar.resolve(), args.log.resolve(), args.timeout)
    return 0


if __name__ == "__main__":
    sys.exit(main())
