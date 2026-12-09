"""Private, server-free Network Core laboratory; accepts synthetic fixtures only."""
from contextlib import contextmanager, closing
import json
import os
from pathlib import Path
import re
import sqlite3
from types import MappingProxyType

NODES = MappingProxyType({"lobby-a": "lobby", "survival-a": "survival", "survival-b": "survival",
                          "extraction-a": "extraction", "extraction-b": "extraction"})
REALMS = ("survival", "extraction")
IDENTITIES = ("sim:alice", "sim:bob", "sim:cora")
APP_ID = 0x4E434C42   # NCLB; refuse foreign databases
VERSION = 1
MAX_KIT = 64


class Rejected(ValueError):
    """Invalid request, conflicting retry, unknown authority or state."""


def _slug(s):
    if not isinstance(s, str) or len(s) > 48 or not re.fullmatch(r"[a-z][a-z0-9-]*", s):
        raise Rejected("expected an ASCII fixture ID (1–48 characters)")
    return s


def _identity(i):
    if i not in IDENTITIES:
        raise Rejected("unknown synthetic identity; never substitute a player name")
    return i


def _realm(r):
    if r not in REALMS:
        raise Rejected("unknown or non-game realm")
    return r


def _canonical(x):
    return json.dumps(x, ensure_ascii=True, sort_keys=True, separators=(",", ":"))


SCHEMA = """
CREATE TABLE identities(id TEXT PRIMARY KEY NOT NULL);
CREATE TABLE cases(
  id TEXT PRIMARY KEY NOT NULL, owner TEXT NOT NULL REFERENCES identities,
  realm TEXT NOT NULL CHECK(realm IN('survival','extraction')),
  revoked INTEGER NOT NULL DEFAULT 0 CHECK(revoked IN(0,1)));
CREATE INDEX active_scope ON cases(owner, realm) WHERE revoked=0;
CREATE TABLE matches(
  id TEXT PRIMARY KEY NOT NULL, manifest TEXT NOT NULL,
  settlement TEXT, receipt TEXT, CHECK((settlement IS NULL)=(receipt IS NULL)));
CREATE TABLE items(
  id TEXT PRIMARY KEY NOT NULL, realm TEXT NOT NULL CHECK(realm IN('survival','extraction')),
  owner TEXT NOT NULL REFERENCES identities, state TEXT NOT NULL CHECK(state IN('STASH','ESCROW','SINK')),
  locked_match TEXT REFERENCES matches, CHECK((state='ESCROW')=(locked_match IS NOT NULL)));
CREATE TABLE commands(
  id TEXT PRIMARY KEY NOT NULL, match_id TEXT NOT NULL REFERENCES matches, payload TEXT NOT NULL);
"""


class Lab:
    def __init__(self, path):
        self.path = Path(path).resolve()
        # mode=rw never silently creates storage when a DB is missing.
        with closing(self._connect()):
            pass

    @classmethod
    def create(cls, path):
        p = Path(path).resolve()
        with p.open("xb"):  # no overwrite, no implicit migration or attaching existing DBs
            pass
        with closing(sqlite3.connect(p.as_uri() + "?mode=rw", uri=True, isolation_level=None)) as c:
            c.execute("PRAGMA foreign_keys=ON")
            c.executescript("BEGIN IMMEDIATE;\n" + SCHEMA)
            c.executemany("INSERT INTO identities VALUES(?)", ((i,) for i in IDENTITIES))
            c.execute(f"PRAGMA application_id={APP_ID}")
            c.execute(f"PRAGMA user_version={VERSION}")
            c.commit()
        return cls(p)

    def _connect(self):
        c = sqlite3.connect(self.path.as_uri() + "?mode=rw", uri=True, timeout=4, isolation_level=None)
        try:
            if (c.execute("PRAGMA application_id").fetchone()[0],
                c.execute("PRAGMA user_version").fetchone()[0]) != (APP_ID, VERSION):
                raise Rejected("not a supported isolated lab database")
            if c.execute("PRAGMA journal_mode").fetchone()[0].lower() != "delete":
                raise Rejected("only the local rollback journal is supported")
            c.execute("PRAGMA foreign_keys=ON")
            c.execute("PRAGMA synchronous=FULL")
            return c
        except BaseException:
            c.close()
            raise

    @contextmanager
    def _write(self):
        with closing(self._connect()) as c:
            c.execute("BEGIN IMMEDIATE")    # serialize check + effect + receipt, including across processes
            try:
                yield c
                c.commit()
            except BaseException:
                c.rollback()
                raise

    def allows(self, identity, resolved_node):
        """Route decision on a known *resolved* node; any missing authority returns False."""
        if identity not in IDENTITIES or not isinstance(resolved_node, str) or resolved_node not in NODES:
            return False
        try:
            with closing(self._connect()) as c:
                # Single snapshot. Lobby never matches an ordinary case; registered identity still required.
                return bool(c.execute(
                    "SELECT EXISTS(SELECT 1 FROM identities WHERE id=?) AND NOT EXISTS("
                    "SELECT 1 FROM cases WHERE owner=? AND realm=? AND revoked=0)",
                    (identity, identity, NODES[resolved_node])).fetchone()[0])
        except (sqlite3.Error, Rejected):
            return False  # in this lab even lobby is unavailable when authority cannot be checked

    def issue(self, case, identity, realm):
        """Trusted test operator only; models an already confirmed, non-expiring fixture decision."""
        _slug(case); _identity(identity); _realm(realm)
        with self._write() as c:
            old = c.execute("SELECT owner,realm FROM cases WHERE id=?", (case,)).fetchone()
            if old:
                if old != (identity, realm):
                    raise Rejected("case ID already bound to a different decision")
                return False  # replay never reopens a revoked case
            c.execute("INSERT INTO cases(id,owner,realm) VALUES(?,?,?)", (case, identity, realm))
            return True

    def revoke(self, case, realm):
        _slug(case); _realm(realm)
        with self._write() as c:
            old = c.execute("SELECT revoked FROM cases WHERE id=? AND realm=?", (case, realm)).fetchone()
            if old is None:
                raise Rejected("no case in this realm")
            return bool(c.execute("UPDATE cases SET revoked=1 WHERE id=? AND realm=? AND revoked=0",
                                  (case, realm)).rowcount)

    @staticmethod
    def preview_legacy(case, identity, provenance_node=None):
        """No DB handle, no automatic import. A route hint is not an adjudication or proof."""
        _slug(case); _identity(identity)
        realm = NODES.get(provenance_node) if isinstance(provenance_node, str) else None
        return {"case": case, "identity": identity, "suggested_realm": realm if realm in REALMS else None,
                "status": "REVIEW_ONLY" if realm in REALMS else "QUARANTINED", "applied": False}

    def seed_item(self, item, identity, realm="extraction"):
        _slug(item); _identity(identity); _realm(realm)
        with self._write() as c:
            old = c.execute("SELECT realm,owner FROM items WHERE id=?", (item,)).fetchone()
            if old:
                if old != (realm, identity):
                    raise Rejected("fixture item already belongs elsewhere")
                return False
            c.execute("INSERT INTO items VALUES(?,?,?,'STASH',NULL)", (item, realm, identity))
            return True

    def open_round(self, match, manifest):
        """Move a verified kit into escrow, preserving each original owner. One atomic transaction."""
        _slug(match)
        if not isinstance(manifest, dict) or not (1 <= len(manifest) <= MAX_KIT):
            raise Rejected("nonempty bounded item→owner manifest required")
        data = {_slug(item): _identity(owner) for item, owner in manifest.items()}
        canonical = _canonical(data)
        with self._write() as c:
            old = c.execute("SELECT manifest FROM matches WHERE id=?", (match,)).fetchone()
            if old:
                if old[0] != canonical:
                    raise Rejected("match ID already bound to another manifest")
                return False
            for owner in set(data.values()):
                if c.execute("SELECT 1 FROM cases WHERE realm='extraction' AND owner=? AND revoked=0",
                             (owner,)).fetchone():
                    raise Rejected("owner not eligible for extraction")
            c.execute("INSERT INTO matches(id,manifest) VALUES(?,?)", (match, canonical))
            for item, owner in data.items():
                if c.execute("UPDATE items SET state='ESCROW',locked_match=? WHERE id=? AND owner=? "
                             "AND realm='extraction' AND state='STASH'", (match, item, owner)).rowcount != 1:
                    raise Rejected("unknown, foreign, spent or unavailable kit item")
            return True

    def settle(self, command, match, outcome, survivors=()):
        """CANCEL returns all escrow; EXTRACT returns only surviving owners' original items."""
        _slug(command); _slug(match)
        if outcome not in ("CANCEL", "EXTRACT") or not isinstance(survivors, (list, tuple)):
            raise Rejected("unknown outcome or invalid survivors")
        if len(survivors) > len(IDENTITIES):
            raise Rejected("too many survivors")
        people = sorted(_identity(who) for who in survivors)
        if len(set(people)) != len(people) or (outcome == "CANCEL" and people):
            raise Rejected("invalid survivors for outcome")
        payload = _canonical([outcome, people])
        with self._write() as c:
            row = c.execute("SELECT manifest,settlement,receipt FROM matches WHERE id=?", (match,)).fetchone()
            if row is None:
                raise Rejected("unknown match")
            manifest = json.loads(row[0])
            if not set(people) <= set(manifest.values()):
                raise Rejected("survivor not in this match")
            old = c.execute("SELECT match_id,payload FROM commands WHERE id=?", (command,)).fetchone()
            if old and old != (match, payload):
                raise Rejected("command ID bound to different match or payload")
            if row[1] is not None and row[1] != payload:
                raise Rejected("match finalized with different outcome")
            if not old:
                c.execute("INSERT INTO commands VALUES(?,?,?)", (command, match, payload))
            if row[1] is not None:
                return json.loads(row[2])   # different retry ID, same natural match + payload
            stash, sink = [], []
            for item, owner in sorted(manifest.items()):
                returned = outcome == "CANCEL" or owner in people
                (stash if returned else sink).append(item)
                if c.execute("UPDATE items SET state=?,locked_match=NULL WHERE id=? AND owner=? AND "
                             "realm='extraction' AND state='ESCROW' AND locked_match=?",
                             ("STASH" if returned else "SINK", item, owner, match)).rowcount != 1:
                    raise Rejected("escrow mismatch; no partial settlement allowed")
            receipt = {"match": match, "outcome": outcome, "survivors": people,
                       "returned": stash, "sunk": sink}
            c.execute("UPDATE matches SET settlement=?,receipt=? WHERE id=?", (payload, _canonical(receipt), match))
            return receipt   # context manager commits before returning to caller

    def items(self):
        with closing(self._connect()) as c:
            return c.execute("SELECT id,realm,owner,state,locked_match FROM items ORDER BY id").fetchall()
