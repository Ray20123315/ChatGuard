"""Black-box integration tests using disposable, on-disk SQLite DBs."""
import concurrent.futures
from contextlib import closing
import os
from pathlib import Path
import sqlite3
import subprocess
import sys
import tempfile
import threading
import unittest
from unittest.mock import patch

from lab import IDENTITIES, Lab, Rejected

ALICE, BOB, CORA = IDENTITIES


class LabTests(unittest.TestCase):
    def setUp(self):
        self.t = tempfile.TemporaryDirectory()
        self.addCleanup(self.t.cleanup)
        self.p = Path(self.t.name, "lab.sqlite")
        self.db = Lab.create(self.p)

    def open_kit(self):
        self.db.seed_item("hat", ALICE)
        self.db.seed_item("compass", BOB)
        self.db.open_round("round-one", {"hat": ALICE, "compass": BOB})

    def test_realms_both_directions_multiple_nodes_and_lobby(self):
        db = self.db
        db.issue("case-one", ALICE, "extraction")
        db.issue("case-two", BOB, "survival")
        for player, outcomes in [(ALICE, (True, True, False, False, True)),
                                 (BOB, (False, False, True, True, True)),
                                 (CORA, (True, True, True, True, True))]:
            actual = tuple(Lab(self.p).allows(player, n) for n in
                           ("survival-a", "survival-b", "extraction-a", "extraction-b", "lobby-a"))
            self.assertEqual(actual, outcomes)

    def test_precise_revoke_and_case_replay_no_resurrection(self):
        db = self.db
        self.assertTrue(db.issue("one", ALICE, "extraction"))
        self.assertFalse(db.issue("one", ALICE, "extraction"))
        db.issue("two", ALICE, "extraction")
        with self.assertRaises(Rejected): db.revoke("two", "survival")
        self.assertTrue(db.revoke("one", "extraction"))
        self.assertFalse(db.revoke("one", "extraction"))
        self.assertFalse(db.issue("one", ALICE, "extraction"))
        self.assertFalse(db.allows(ALICE, "extraction-b"))
        self.assertTrue(db.revoke("two", "extraction"))
        self.assertTrue(Lab(self.p).allows(ALICE, "extraction-b"))
        for player, realm in [(BOB, "extraction"), (ALICE, "survival")]:
            with self.assertRaises(Rejected): db.issue("one", player, realm)

    def test_dry_run_legacy_unknown_or_known_provenance_has_zero_effect(self):
        with closing(sqlite3.connect(self.p)) as c:
            before = list(c.iterdump())
            for scope in [None, "unknown", "lobby-a", "survival"]:
                x = self.db.preview_legacy("old", ALICE, scope)
                self.assertEqual((x["status"], x["suggested_realm"], x["applied"]), ("QUARANTINED", None, False))
            x = self.db.preview_legacy("old", ALICE, "extraction-b")
            self.assertEqual((x["status"], x["suggested_realm"], x["applied"]), ("REVIEW_ONLY", "extraction", False))
            self.assertEqual(before, list(c.iterdump()))

    def test_fail_closed_unknown_inputs_and_authority(self):
        for who, node in [(ALICE,"new-node"),(ALICE,None),("alice","lobby-a"),("sim:stranger","survival-a")]:
            self.assertFalse(self.db.allows(who, node))
        for realm in ("lobby", "extraction-a", "", None):
            with self.assertRaises(Rejected): self.db.issue("bad", ALICE, realm)
        for bad in ("", "x"*49, "\ncase", ["case"], None):
            with self.assertRaises(Rejected): self.db.issue(bad, ALICE, "survival")
        with self.assertRaises(Rejected): self.db.issue("bad", "username", "survival")
        self.p.rename(self.p.with_suffix(".parked"))
        self.assertFalse(self.db.allows(ALICE,"lobby-a"))
        self.assertFalse(self.p.exists())
        with self.assertRaises(sqlite3.OperationalError): self.db.issue("offline", ALICE, "survival")

    def test_no_overwrite_or_foreign_database(self):
        with self.assertRaises(FileExistsError): Lab.create(self.p)
        p = Path(self.t.name, "other.sqlite")
        with closing(sqlite3.connect(p)) as c: c.execute("CREATE TABLE unrelated(x)")
        before = p.read_bytes()
        with self.assertRaises(Rejected): Lab(p)
        self.assertEqual(before, p.read_bytes())

    def test_escrow_is_scoped_owned_and_all_or_nothing(self):
        self.db.seed_item("item-a", ALICE)
        self.db.seed_item("item-b", BOB, "survival")
        before = self.db.items()
        for invalid in ({"item-a":ALICE, "item-b":BOB}, {"item-a":BOB}, {"not-here":BOB}, {},
                        {"thing"+str(i):ALICE for i in range(65)}):
            with self.assertRaises(Rejected): self.db.open_round("round-one", invalid)
            self.assertEqual(self.db.items(), before)
        self.db.issue("prevent", ALICE, "extraction")
        with self.assertRaises(Rejected): self.db.open_round("round-one", {"item-a":ALICE})
        self.db.revoke("prevent","extraction")
        self.db.issue("unrelated", ALICE, "survival")
        self.db.open_round("round-one", {"item-a":ALICE})
        with self.assertRaises(Rejected): self.db.open_round("round-two", {"item-a":ALICE})
        self.assertFalse(self.db.open_round("round-one", {"item-a":ALICE}))
        with self.assertRaises(Rejected): self.db.open_round("round-one", {"other":ALICE})

    def test_extract_keeps_only_survivors_original_gear(self):
        self.open_kit()
        result = self.db.settle("finish", "round-one", "EXTRACT", [ALICE])
        self.assertEqual(result["returned"], ["hat"])
        self.assertEqual(result["sunk"], ["compass"])
        self.assertEqual(self.db.items(), [("compass","extraction",BOB,"SINK",None),
                                          ("hat","extraction",ALICE,"STASH",None)])
        self.assertFalse(self.db.seed_item("compass", BOB))
        with self.assertRaises(Rejected): self.db.open_round("round-two", {"compass": BOB})
        with self.assertRaises(Rejected): self.db.seed_item("compass", BOB, "survival")

    def test_cancel_replay_after_restart_and_after_new_round(self):
        self.open_kit()
        rc = self.db.settle("cmd", "round-one", "CANCEL")
        self.assertEqual(rc, {"match":"round-one","outcome":"CANCEL","survivors":[],
                              "returned":["compass","hat"],"sunk":[]})
        self.assertTrue(Lab(self.p).open_round("round-two", {"hat":ALICE}))
        before = self.db.items()
        for key in ("cmd","retry-new-key"):
            self.assertEqual(Lab(self.p).settle(key,"round-one","CANCEL"),rc)
            with self.assertRaises(Rejected): self.db.settle(key,"round-two","CANCEL")
        self.assertFalse(self.db.open_round("round-one", {"compass":BOB, "hat":ALICE}))
        self.assertEqual(self.db.items(),before)

    def test_conflicting_outcome_or_payload_even_with_new_key(self):
        self.open_kit()
        rc = self.db.settle("one","round-one","EXTRACT",[BOB,ALICE])
        self.assertEqual(self.db.settle("two","round-one","EXTRACT",[ALICE,BOB]), rc)
        before = self.db.items()
        for key in ("one","three"):
            for outcome, winners in [("EXTRACT",[BOB]), ("CANCEL",[])]:
                with self.assertRaises(Rejected): self.db.settle(key,"round-one",outcome,winners)
        self.assertEqual(self.db.items(),before)

    def test_invalid_settlement_does_not_touch_escrow(self):
        self.open_kit()
        before = self.db.items()
        for match, outcome, people in [("round-one","CANCEL",[ALICE]),("round-one","EXTRACT",[ALICE,ALICE]),
                                      ("round-one","EXTRACT",[CORA]),("round-one","EXTRACT",[None]),
                                      ("round-one","EXTRACT",ALICE),("round-one","OTHER",[]),
                                      ("never-opened","CANCEL",[])]:
            with self.assertRaises(Rejected): self.db.settle("pending", match, outcome, people)
        self.assertEqual(self.db.items(),before)
        self.assertEqual(self.db.settle("pending","round-one","EXTRACT",[])["returned"],[])

    def test_escrow_mismatch_rolls_back_entire_batch(self):
        self.open_kit()
        # Isolated fault injection only: emulate inconsistent second row.
        with closing(sqlite3.connect(self.p)) as c:
            c.execute("UPDATE items SET state='STASH',locked_match=NULL WHERE id='hat'")
            c.commit()
        before = self.db.items()
        with self.assertRaises(Rejected): self.db.settle("cmd","round-one","CANCEL")
        self.assertEqual(self.db.items(),before)
        with closing(sqlite3.connect(self.p)) as c:
            self.assertEqual(c.execute("SELECT COUNT(*) FROM commands").fetchone(),(0,))
            self.assertEqual(c.execute("SELECT settlement FROM matches").fetchone(),(None,))

    def test_racing_writers_one_logical_settlement(self):
        self.open_kit()
        gate = threading.Barrier(6)
        def op(i):
            worker = Lab(self.p)
            gate.wait(timeout=8)
            try: return worker.settle("cmd-"+str(i),"round-one",["EXTRACT","CANCEL"][i%2])
            except Rejected: return None
        with concurrent.futures.ThreadPoolExecutor(6) as pool: results = list(pool.map(op,range(6)))
        wins = [r for r in results if r]
        self.assertEqual(len(wins),3)
        self.assertTrue(all(r==wins[0] for r in wins))
        self.assertEqual(len(self.db.items()),2)
        self.assertTrue(all(x[3] == ("STASH" if wins[0]["outcome"]=="CANCEL" else "SINK") for x in self.db.items()))

    def test_process_death_before_commit_and_after_commit_before_ack(self):
        self.open_kit()
        before = self.db.items()
        for phase, code in (("before",70),("after",71)):
            p = subprocess.run([sys.executable,"-B",str(Path(__file__).resolve()),
                                "--crash-worker",str(self.p),phase], capture_output=True, timeout=15)
            self.assertEqual(p.returncode,code,p.stderr)
            reopened = Lab(self.p)
            if phase == "before":
                self.assertEqual(reopened.items(),before)
                with closing(sqlite3.connect(self.p)) as c:
                    self.assertEqual(c.execute("SELECT COUNT(*) FROM commands").fetchone(),(0,))
            else:
                self.assertEqual(reopened.settle("crash-retry","round-one","CANCEL")["returned"],["compass","hat"])
                self.assertEqual(reopened.settle("crash","round-one","CANCEL")["returned"],["compass","hat"])
                self.assertTrue(all(x[3]=="STASH" and x[4] is None for x in reopened.items()))
        with closing(sqlite3.connect(self.p)) as c:
            self.assertEqual(c.execute("PRAGMA integrity_check").fetchone(),("ok",))
            self.assertEqual(c.execute("PRAGMA foreign_key_check").fetchall(),[])

    def test_disposable_backup_restore_preserves_decisions_and_receipts(self):
        self.open_kit()
        receipt = self.db.settle("cmd","round-one","CANCEL")
        self.db.issue("live-case",BOB,"survival")
        target = Path(self.t.name,"restored.sqlite")
        with closing(sqlite3.connect(self.p)) as src, closing(sqlite3.connect(target)) as dest:
            src.backup(dest)
        restored = Lab(target)
        self.assertEqual(restored.items(),self.db.items())
        self.assertFalse(restored.allows(BOB,"survival-b"))
        self.assertTrue(restored.allows(BOB,"lobby-a"))
        self.assertEqual(restored.settle("fresh","round-one","CANCEL"),receipt)


def crash_worker(path, when):
    # File-backed SQLite, same transaction as real settle(). No fake exception/recovery.
    db = Lab(path)
    original = db._connect
    def crashable_connection():
        c = original()
        if when == "before":
            c.set_trace_callback(lambda sql: os._exit(70) if sql.strip().upper()=="COMMIT" else None)
        return c
    with patch.object(db, "_connect", crashable_connection):
        db.settle("crash","round-one","CANCEL")
        if when=="after": os._exit(71)   # committed; caller never received acknowledgement
    raise RuntimeError("fault point was not reached")


if __name__ == "__main__":
    if len(sys.argv)==4 and sys.argv[1]=="--crash-worker":
        crash_worker(sys.argv[2],sys.argv[3])
    else:
        unittest.main(verbosity=2)
