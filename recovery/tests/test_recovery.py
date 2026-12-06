import base64
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import unittest
import uuid

sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
import chunk_recovery as r


def payload(text, external=False):
    body=(bytes([2|128])+b"") if external else bytes([3])+text
    return len(body).to_bytes(4,"big")+body


class RecoveryTest(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory()
        self.root=Path(self.tmp.name).resolve()
        self.world=self.root/"world";self.world.mkdir()
        (self.world/"session.lock").touch()
        self.identity=str(uuid.uuid4())
        (self.world/".chatguard-world-id").write_text(self.identity)
        self.queue=self.root/"queue";self.queue.mkdir()
        self.backup=self.root/"backup";self.backup.mkdir()
        self.configfile=self.root/"config.json"
        self.raw={"enabled":True,"queue":str(self.queue),"backup":str(self.backup),
                  "worlds":{"world":{"identity":self.identity,"root":str(self.world),"dimension":".",
                  "data_version":"fixture-1","allow_reset":True,"allow_corroborated":False,
                  "allow":[[-2,-2,4,4]],"protect":[[0,0,0,0]]}}}
        self.configfile.write_text(json.dumps(self.raw))
        self.cfg=r.Config(self.configfile)
        self.x,self.z=-1,-1
        self.slot=1023
        self.seed(b"healthy")

    def tearDown(self):
        self.tmp.cleanup()

    def seed(self,label,external=False):
        for kind,region,ext in r.locations(self.x,self.z):
            old=r.Region(None)
            neighbor,_=old.with_slot(7,payload(b"neighbor"),101,None)
            current,external_data=r.Region(neighbor).with_slot(self.slot,payload(label,external),102,
                                                              label if external else None)
            r.durable_write(self.world/region,current)
            if external_data is not None:r.durable_write(self.world/ext,external_data)
            elif (self.world/ext).exists():(self.world/ext).unlink()

    def job(self,x=None,z=None,kind="CONFIRMED"):
        return {"id":str(uuid.uuid4()),"world":"world","identity":self.identity,"x":self.x if x is None else x,
                "z":self.z if z is None else z,"kind":kind,"mode":"repair","parent":"",
                "created":int(time.time()*1000),"evidence":base64.urlsafe_b64encode(b"test evidence").decode().rstrip("=")}

    def queue_job(self,j=None):
        j=j or self.job()
        path=self.queue/(j["id"]+".job");path.write_bytes(r.encode_job(j))
        return path,j

    def state(self):
        return {n:r.digest(r.read_file(self.world/n,r.file_cap(n)))
                for _,a,b in r.locations(self.x,self.z) for n in (a,b)}

    def verify(self,expected,external=False):
        for _,reg,ext in r.locations(self.x,self.z):
            parsed=r.Region(r.read_file(self.world/reg,r.MAX_REGION))
            self.assertEqual(parsed.get(7,None),(payload(b"neighbor"),101,None))
            got=parsed.get(self.slot,r.read_file(self.world/ext,r.MAX_EXTERNAL))
            if expected is None:self.assertEqual(got,(None,0,None))
            else:self.assertEqual(got,(payload(expected,external),102,expected if external else None))

    def test_rollback_preserves_neighbors(self):
        r.snapshot(self.cfg,self.job());self.seed(b"bad")
        before=self.state();path,j=self.queue_job()
        tx=r.process(self.cfg,path);self.verify(b"healthy")
        m=r.read_json(tx/"manifest.json")
        self.assertEqual(m["action"],"rollback")
        self.assertEqual({n:h["before"] for n,h in m["files"].items()},before)
        r.undo(self.cfg,j["id"]);self.verify(b"bad")

    def test_reset_without_baseline(self):
        path,j=self.queue_job()
        m=r.read_json(r.process(self.cfg,path)/"manifest.json")
        self.assertEqual(m["action"],"reset")
        self.verify(None)

    def test_external_round_trip(self):
        self.seed(b"healthy external",True);r.snapshot(self.cfg,self.job())
        self.seed(b"bad");path,j=self.queue_job()
        r.process(self.cfg,path);self.verify(b"healthy external",True)
        r.undo(self.cfg,j["id"]);self.verify(b"bad")

    def test_reset_external(self):
        self.seed(b"bad external",True)
        path,j=self.queue_job();r.process(self.cfg,path);self.verify(None)

    def test_protected(self):
        before=self.state();p,j=self.queue_job(self.job(0,0))
        with self.assertRaisesRegex(r.Unsafe,"protected"):r.process(self.cfg,p)
        self.assertEqual(self.state(),before)

    def test_correlated_requires_opt_in(self):
        p,j=self.queue_job(self.job(kind="CORROBORATED"))
        with self.assertRaisesRegex(r.Unsafe,"not authorized"):r.process(self.cfg,p)

    def test_no_reset_authorization(self):
        self.raw["worlds"]["world"]["allow_reset"]=False
        self.configfile.write_text(json.dumps(self.raw));cfg=r.Config(self.configfile)
        before=self.state();p,j=self.queue_job()
        with self.assertRaisesRegex(r.Unsafe,"reset not authorized"):r.process(cfg,p)
        self.assertEqual(self.state(),before)

    def test_corrupt_baseline_falls_back_only_if_authorized(self):
        j=self.job();r.snapshot(self.cfg,j)
        (self.cfg.baseline_dir(j)/"region.chunk").write_bytes(b"bad")
        p,j=self.queue_job(j);r.process(self.cfg,p);self.verify(None)

    def test_fault_restores_preimage(self):
        r.snapshot(self.cfg,self.job());self.seed(b"bad")
        before=self.state();p,j=self.queue_job()
        with self.assertRaises(OSError):r.process(self.cfg,p,inject_failure=2)
        self.assertEqual(self.state(),before)
        self.assertEqual(r.read_json(self.cfg.txdir(j["id"])/"manifest.json")["state"],"RESTORED_AFTER_FAILURE")
        self.assertTrue(p.exists())

    def test_session_lock(self):
        program="import fcntl,sys;f=open(sys.argv[1],'r+b');fcntl.lockf(f,fcntl.LOCK_EX);print('locked',flush=True);sys.stdin.read()"
        proc=subprocess.Popen([sys.executable,"-c",program,str(self.world/"session.lock")],
                              stdin=subprocess.PIPE,stdout=subprocess.PIPE,text=True)
        try:
            self.assertEqual(proc.stdout.readline().strip(),"locked")
            p,j=self.queue_job()
            with self.assertRaisesRegex(r.Unsafe,"lock held"):r.process(self.cfg,p)
        finally:
            proc.stdin.close();proc.wait(timeout=10);proc.stdout.close()

    def test_bad_region_never_resets(self):
        _,a,b=r.locations(self.x,self.z)[0]
        (self.world/a).write_bytes(b"corrupt")
        before=self.state();p,j=self.queue_job()
        with self.assertRaisesRegex(r.Unsafe,"invalid region size"):r.process(self.cfg,p)
        self.assertEqual(self.state(),before)

    def test_identity_mismatch(self):
        (self.world/".chatguard-world-id").write_text(str(uuid.uuid4()))
        p,j=self.queue_job()
        with self.assertRaisesRegex(r.Unsafe,"identity marker mismatch"):r.process(self.cfg,p)

    def test_runtime_failed_rollback_queues_reset(self):
        r.snapshot(self.cfg,self.job());self.seed(b"bad");p,j=self.queue_job()
        r.process(self.cfg,p)
        r.report(self.cfg,j["id"],False,"trusted test monitor confirmed repeated fault")
        retry=r.pending(self.cfg)[0]
        m=r.read_json(r.process(self.cfg,retry)/"manifest.json")
        self.assertEqual(m["action"],"reset")
        self.verify(None)

    def test_wrong_retry_cannot_reset(self):
        j=self.job();j["mode"]="reset";j["parent"]=str(uuid.uuid4())
        p,j=self.queue_job(j)
        with self.assertRaises(r.Unsafe):r.process(self.cfg,p)


if __name__=="__main__":
    unittest.main()
