"""JVM ↔ Python conformance on a private, disposable fixture store; no network access."""
import argparse
from contextlib import closing
import json
import os
from pathlib import Path
import sqlite3
import subprocess
import tempfile
import unittest

from lab import Lab, Rejected

HERE = Path(__file__).resolve().parent
ARGS = None
ALICE, BOB = "sim:alice", "sim:bob"


class JVMContract(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.classes = tempfile.TemporaryDirectory(prefix="cg-compiled-")
        cls.addClassCleanup(cls.classes.cleanup)
        compiler = [ARGS.java, "-m", "jdk.compiler/com.sun.tools.javac.Main"]
        subprocess.run(compiler + ["-source","21","-target","21","-encoding","UTF-8","-cp",ARGS.classpath,
                                   "-d",cls.classes.name,str(HERE / "NetworkLab.java")],
                       check=True,timeout=45)
        cls.cp = cls.classes.name + os.pathsep + ARGS.classpath

    def setUp(self):
        t = tempfile.TemporaryDirectory(prefix="cg-jvm-fixture-")
        self.addCleanup(t.cleanup)
        self.p = Path(t.name, "synthetic.sqlite")
        self.lab = Lab.create(self.p)

    def jvm(self, *command, reject=False, path=None):
        process = subprocess.run([ARGS.java,"-cp",self.cp,"NetworkLab",str(path or self.p),*command],
                                 capture_output=True,text=True,timeout=20)
        self.assertEqual(process.returncode,2 if reject else 0,process.stderr)
        if reject:
            self.assertIn("REJECTED",process.stderr)
            return None
        return json.loads(process.stdout)

    def kit(self):
        self.lab.seed_item("lantern",ALICE)
        self.lab.seed_item("compass",BOB)
        self.lab.open_round("demo",{"lantern":ALICE,"compass":BOB})

    def test_route_and_case_lifecycle_in_both_runtimes(self):
        self.lab.issue("case-one",ALICE,"extraction")
        self.assertTrue(self.jvm("issue","case-two",ALICE,"extraction"))
        for node, allow in (("lobby-a",True),("survival-a",True),("extraction-a",False),("extraction-b",False),("other",False)):
            self.assertEqual(self.jvm("route",ALICE,node),allow)
            self.assertEqual(self.lab.allows(ALICE,node),allow)
        self.jvm("revoke","case-two","survival",reject=True)
        self.assertTrue(self.jvm("revoke","case-one","extraction"))
        self.assertFalse(self.lab.allows(ALICE,"extraction-a"))
        self.assertFalse(self.jvm("issue","case-one",ALICE,"extraction"))
        self.lab.revoke("case-two","extraction")
        self.assertTrue(self.jvm("route",ALICE,"extraction-b"))
        self.jvm("issue","case-one",BOB,"extraction",reject=True)
        self.assertFalse(self.jvm("route","someone","lobby-a"))

    def test_jvm_settlement_is_atomic_idempotent_and_readable_by_python(self):
        self.kit()
        first = self.jvm("settle","cmd","demo","EXTRACT",ALICE)
        receipt = {"match":"demo","outcome":"EXTRACT","survivors":[ALICE],"returned":["lantern"],"sunk":["compass"]}
        self.assertEqual(first,receipt)
        self.assertEqual(self.lab.settle("new-command","demo","EXTRACT",[ALICE]),receipt)
        self.assertEqual(self.jvm("settle","cmd","demo","EXTRACT",ALICE),receipt)
        self.jvm("settle","bad","demo","CANCEL",reject=True)
        self.lab.open_round("second",{"lantern":ALICE})
        self.jvm("settle","cmd","second","CANCEL",reject=True)
        self.assertEqual(self.jvm("settle","replay","demo","EXTRACT",ALICE),receipt)
        self.assertEqual(self.lab.items(),[("compass","extraction",BOB,"SINK",None),
                                          ("lantern","extraction",ALICE,"ESCROW","second")])

    def test_python_settlement_is_replayable_from_fresh_jvms(self):
        self.kit()
        first=self.lab.settle("one","demo","EXTRACT",[BOB,ALICE])
        for cmd in ["one","two"]:
            self.assertEqual(self.jvm("settle",cmd,"demo","EXTRACT",ALICE,BOB),first)
        self.jvm("settle","three","demo","EXTRACT",ALICE,reject=True)
        self.assertTrue(all(x[3]=="STASH" for x in self.lab.items()))

    def test_partial_failure_rolls_back_jvm_receipt_and_items(self):
        self.kit()
        # Invalid late row is fault injection in a disposable fixture, not recovery advice.
        with closing(sqlite3.connect(self.p)) as c:
            c.execute("UPDATE items SET state='STASH',locked_match=NULL WHERE id='lantern'")
            c.commit()
        before=self.lab.items()
        self.jvm("settle","try","demo","CANCEL",reject=True)
        self.assertEqual(before,self.lab.items())
        with closing(sqlite3.connect(self.p)) as c:
            self.assertEqual(c.execute("SELECT count(*) FROM commands").fetchone(),(0,))
            self.assertEqual(c.execute("SELECT settlement FROM matches").fetchone(),(None,))

    def test_foreign_missing_wal_and_invalid_payload_fail_closed(self):
        missing=self.p.with_name("absent.sqlite")
        self.assertFalse(self.jvm("route",ALICE,"lobby-a",path=missing))
        self.assertFalse(missing.exists())
        foreign=self.p.with_name("foreign.sqlite")
        with closing(sqlite3.connect(foreign)) as conn: conn.execute("CREATE TABLE unrelated(x)")
        self.assertFalse(self.jvm("route",ALICE,"lobby-a",path=foreign))
        self.jvm("issue","not-allowed",ALICE,"survival",path=foreign,reject=True)
        self.kit()
        before=self.lab.items()
        self.jvm("settle","oops","demo","CANCEL",ALICE,reject=True)
        self.jvm("settle","oops","demo","EXTRACT",ALICE,ALICE,reject=True)
        self.assertEqual(self.lab.items(),before)
        with closing(sqlite3.connect(self.p)) as c:
            self.assertEqual(c.execute("PRAGMA journal_mode=WAL").fetchone()[0],"wal")
        self.assertFalse(self.jvm("route",ALICE,"lobby-a"))
        self.assertFalse(self.lab.allows(ALICE,"lobby-a"))
        self.jvm("issue","reject-wal",ALICE,"survival",reject=True)
        with self.assertRaises(Rejected): self.lab.issue("reject-wal", ALICE,"survival")


if __name__ == "__main__":
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--classpath",required=True,help="OS-separated paths to the three verified lab jars")
    p.add_argument("--java",default="java",help="JDK 21+ java executable")
    ARGS=p.parse_args()
    unittest.main(argv=[__file__],verbosity=2)
