"""Usage: python3 -B run_lab.py [--demo-only | --tests-only]. No external services."""
import argparse
from pathlib import Path
import sqlite3
import sys
import tempfile
import unittest
import json

from lab import Lab, Rejected
import test_lab


def demo():
    with tempfile.TemporaryDirectory(prefix="network-core-lab-") as t:
        path = Path(t, "synthetic.sqlite")
        db = Lab.create(path)
        alice = "sim:alice"
        db.issue("case-a",alice,"extraction")
        db.issue("case-b",alice,"extraction")
        nodes = ("lobby-a","extraction-a","extraction-b","survival-a")
        route = {node: db.allows(alice,node) for node in nodes}
        preview = db.preview_legacy("unknown-old",alice)
        db.revoke("case-a","extraction")
        remains_blocked = not Lab(path).allows(alice, "extraction-b")
        db.revoke("case-b","extraction")
        db.seed_item("lantern",alice)
        db.open_round("night",{"lantern":alice})
        first = db.settle("first","night","CANCEL")
        restarted = Lab(path)
        replay = restarted.settle("other-key","night","CANCEL")
        try:
            restarted.settle("conflict","night","EXTRACT",[alice])
        except Rejected:
            conflict_rejected = True
        else:
            conflict_rejected = False
        actual = {"source":"synthetic fixtures; no Minecraft runtime",
                  "initial_routes":route, "blocked_after_revoking_one":remains_blocked,
                  "legacy_preview":preview, "settlement":first,
                  "same_receipt_after_reopen_and_new_key":first==replay,
                  "conflict_rejected":conflict_rejected, "inventory":restarted.items()}
        # Make a failed acceptance visible even when running --demo-only.
        if (route != {"lobby-a":True,"extraction-a":False,"extraction-b":False,"survival-a":True}
                or not remains_blocked or preview["applied"] or first != replay or not conflict_rejected
                or restarted.items()!=[("lantern","extraction",alice,"STASH",None)]):
            raise RuntimeError("demo contract failed")
        print(json.dumps(actual,indent=2,sort_keys=True))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--demo-only",action="store_true")
    mode.add_argument("--tests-only",action="store_true")
    a = parser.parse_args()
    print(f"Network Core | LOCAL SYNTHETIC LAB | Python {sys.version.split()[0]} | SQLite {sqlite3.sqlite_version}",
          flush=True)
    if not a.demo_only:
        result = unittest.TextTestRunner(verbosity=2,stream=sys.stdout).run(
            unittest.defaultTestLoader.loadTestsFromModule(test_lab))
        if not result.wasSuccessful(): return 1
    if not a.tests_only: demo()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
