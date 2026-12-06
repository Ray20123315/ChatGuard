#!/usr/bin/env python3
"""Offline, single-chunk Anvil repair for trusted local Linux operators.

No online world edits. Only explicitly allowed chunks. A failed backup,
unrecognized format, active session lock or unfinished transaction stops repair.
"""
import argparse
import base64
import contextlib
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import tempfile
import time
import uuid

SECTOR = 4096
HEADER = 8192
REGIONS = ("region", "entities", "poi")
MAX_REGION = 256 * 1024 * 1024
MAX_EXTERNAL = 64 * 1024 * 1024
MAX_JOB = 8192
ID = re.compile(r"[A-Za-z0-9_.-]{1,64}")
UNIT = re.compile(r"[A-Za-z0-9_.@-]{1,128}\.service")
COMPRESSION = {1, 2, 3, 4, 127}


class Unsafe(RuntimeError):
    pass


def require(value, reason):
    if not value:
        raise Unsafe(reason)


def uid(value):
    require(isinstance(value, str), "UUID must be a string")
    require(str(uuid.UUID(value)) == value, "noncanonical UUID")
    return value


def safe_name(value):
    require(isinstance(value, str) and ID.fullmatch(value) and value not in (".", ".."),
            "invalid world key")
    return value


def coord(value):
    require(type(value) is int and -1875000 <= value <= 1875000, "invalid chunk coordinate")
    return value


def existing_dir(value):
    p = Path(value)
    require(p.is_absolute() and p == Path(os.path.normpath(p)), "absolute normalized directory required")
    require(p.is_dir() and p.resolve() == p, "directory missing or contains symlink")
    return p


def child(root, relative):
    p = root / relative
    require(p.is_relative_to(root) and not p.is_symlink() and p.resolve().is_relative_to(root),
            "unsafe path")
    for q in [p, *p.parents]:
        if q == root:
            break
        require(not q.is_symlink(), "symlink in path")
    return p


def read_file(path, cap):
    if not path.exists():
        return None
    require(path.is_file() and not path.is_symlink(), "not a regular file: " + path.name)
    require(path.stat().st_size <= cap, "file exceeds bounded repair size: " + path.name)
    with path.open("rb") as f:
        b = f.read(cap + 1)
    require(len(b) <= cap, "file grew beyond repair limit")
    return b


def digest(data):
    return None if data is None else hashlib.sha256(data).hexdigest()


def sync_dir(p):
    fd = os.open(p, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def durable_write(path, data, mode=0o600, owner=None):
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    require(not path.is_symlink(), "symlink destination")
    fd, temp = tempfile.mkstemp(prefix=".chatguard-", dir=path.parent)
    try:
        with os.fdopen(fd, "wb") as out:
            if owner is not None:
                if (os.fstat(out.fileno()).st_uid,os.fstat(out.fileno()).st_gid)!=tuple(owner):
                    os.fchown(out.fileno(),*owner)
            os.fchmod(out.fileno(),mode)
            out.write(data)
            out.flush()
            os.fsync(out.fileno())
        os.replace(temp, path)
        sync_dir(path.parent)
    finally:
        if os.path.exists(temp):
            os.unlink(temp)


def write_json(path, value):
    durable_write(path, (json.dumps(value, ensure_ascii=True, indent=2, sort_keys=True) + "\n").encode())


def read_json(path, cap=1024 * 1024):
    data = read_file(path, cap)
    require(data is not None, "required JSON missing: " + path.name)
    def strict(pairs):
        result = {}
        for key, value in pairs:
            require(key not in result, "duplicate JSON key")
            result[key] = value
        return result
    return json.loads(data, object_pairs_hook=strict)


@contextlib.contextmanager
def lock_file(path, create=False):
    require(not path.is_symlink(), "unsafe lock path")
    flags = os.O_RDWR | getattr(os, "O_NOFOLLOW", 0)
    if create:
        flags |= os.O_CREAT
    fd = os.open(path, flags, 0o600)
    try:
        try:
            # POSIX record locks interoperate with Java FileChannel locks on Linux.
            fcntl.lockf(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError as exc:
            raise Unsafe("lock held; server or another recovery process is active") from exc
        yield
    finally:
        os.close(fd)


class Region:
    def __init__(self, data):
        self.data = data
        self.slots = {}
        if data is None:
            return
        require(len(data) >= HEADER and len(data) % SECTOR == 0, "invalid region size")
        allocations = []
        for i in range(1024):
            location = int.from_bytes(data[4*i:4*i+4], "big")
            if not location:
                continue
            offset, count = location >> 8, location & 255
            require(offset >= 2 and count > 0 and (offset+count)*SECTOR <= len(data),
                    "out-of-range region sector")
            start = offset * SECTOR
            length = int.from_bytes(data[start:start+4], "big")
            require(1 <= length <= count*SECTOR-4, "invalid region record length")
            allocations.append((offset, offset+count))
            self.slots[i] = (start, length, int.from_bytes(data[SECTOR+4*i:SECTOR+4*i+4], "big"))
        allocations.sort()
        require(all(a[1] <= b[0] for a, b in zip(allocations, allocations[1:])), "overlapping region sectors")

    def get(self, i, external):
        if i not in self.slots:
            require(external is None, "orphan target external record")
            return None, 0, None
        start, length, timestamp = self.slots[i]
        raw = self.data[start:start+4+length]
        flag = raw[4]
        require(flag & 127 in COMPRESSION, "unknown target compression")
        if flag & 128:
            require(length == 1 and external is not None and len(external) > 0,
                    "missing or invalid external target record")
        else:
            require(external is None, "unexpected target external record")
        return raw, timestamp, external

    def with_slot(self, i, record, timestamp, external):
        if self.data is None and record is None:
            return None, None
        data = bytearray(self.data if self.data is not None else b"\0"*HEADER)
        if record is None:
            data[i*4:i*4+4] = b"\0"*4
            data[SECTOR+i*4:SECTOR+i*4+4] = b"\0"*4
        else:
            require(len(record) >= 5 and int.from_bytes(record[:4],"big") == len(record)-4,
                    "invalid replacement record")
            flag = record[4]
            require(flag & 127 in COMPRESSION, "unsupported replacement compression")
            require(bool(flag & 128) == (external is not None), "external replacement mismatch")
            if external is not None:
                require(len(record)==5 and 0<len(external)<=MAX_EXTERNAL, "invalid external replacement")
            count = (len(record)+SECTOR-1)//SECTOR
            require(0<count<=255, "replacement exceeds inline allocation")
            offset = len(data)//SECTOR
            require(offset <= 0xffffff and len(data)+count*SECTOR <= MAX_REGION, "region repair size limit")
            data.extend(record)
            data.extend(b"\0"*(count*SECTOR-len(record)))
            data[i*4:i*4+4] = ((offset<<8)|count).to_bytes(4,"big")
            data[SECTOR+i*4:SECTOR+i*4+4] = timestamp.to_bytes(4,"big")
        result = bytes(data)
        parsed = Region(result)
        require(parsed.get(i, external) == (record, timestamp if record is not None else 0, external),
                "replacement verification failed")
        # Preserve every other slot's location, timestamp and bytes, including external pointers.
        if self.data is not None:
            for j, (start, length, stamp) in self.slots.items():
                if j == i:
                    continue
                require(parsed.slots.get(j) == (start,length,stamp) and
                        result[start:start+4+length] == self.data[start:start+4+length],
                        "neighbor record changed")
        return result, external


def locations(x, z):
    return [(kind, f"{kind}/r.{x//32}.{z//32}.mca", f"{kind}/c.{x}.{z}.mcc") for kind in REGIONS]


def file_cap(name):
    return MAX_EXTERNAL if name.endswith(".mcc") else MAX_REGION


def in_rect(x,z,r):
    require(isinstance(r,list) and len(r)==4, "rectangle must be [minX,minZ,maxX,maxZ]")
    a,b,c,d = map(coord,r)
    require(a<=c and b<=d, "invalid rectangle")
    return a<=x<=c and b<=z<=d


class Config:
    def __init__(self,path):
        self.raw=read_json(Path(path))
        require(self.raw.get("enabled") is True, "recovery disabled")
        self.queue=existing_dir(self.raw["queue"])
        self.backup=existing_dir(self.raw["backup"])
        require(self.queue!=self.backup and not self.queue.is_relative_to(self.backup) and
                not self.backup.is_relative_to(self.queue), "separate queue and backup directories required")
        self.worlds=self.raw["worlds"]
        require(isinstance(self.worlds,dict) and self.worlds, "no configured worlds")
        for sub in ("transactions","baselines"):
            child(self.backup,sub).mkdir(mode=0o700,exist_ok=True)
        child(self.queue,"done").mkdir(mode=0o700,exist_ok=True)

    def world(self,key,identity,x,z,kind="CONFIRMED"):
        safe_name(key);uid(identity);coord(x);coord(z)
        w=self.worlds.get(key)
        require(isinstance(w,dict) and w.get("identity")==identity, "unconfigured world or identity mismatch")
        require(any(in_rect(x,z,r) for r in w.get("allow",[])), "chunk outside recovery allowlist")
        require(not any(in_rect(x,z,r) for r in w.get("protect",[])), "protected chunk")
        if kind=="CORROBORATED":
            require(w.get("allow_corroborated") is True, "automatic anomaly recovery not authorized")
        root=existing_dir(w["root"])
        require(not self.backup.is_relative_to(root) and not self.queue.is_relative_to(root),
                "queue/backups must be outside world")
        marker=read_file(child(root,".chatguard-world-id"),128)
        bukkit=read_file(child(root,"uid.dat"),16)
        actual=marker.decode("ascii").strip() if marker is not None else (str(uuid.UUID(bytes=bukkit)) if bukkit is not None and len(bukkit)==16 else "")
        require(actual==identity,"world identity marker mismatch")
        if bukkit is not None:
            require(len(bukkit)==16 and str(uuid.UUID(bytes=bukkit))==identity,"Bukkit world UUID mismatch")
        dim_name=w.get("dimension",".")
        require(isinstance(dim_name,str) and not Path(dim_name).is_absolute() and ".." not in Path(dim_name).parts,
                "invalid dimension path")
        dim=child(root,dim_name)
        require(dim.is_dir(), "dimension directory missing")
        require(child(root,"session.lock").is_file(), "actual Minecraft session.lock is required")
        require(isinstance(w.get("data_version"),str) and w["data_version"], "exact server/data version required")
        return root,dim,w

    def txdir(self,jobid):
        return child(self.backup,Path("transactions")/uid(jobid))

    def baseline_dir(self,job):
        return child(self.backup,Path("baselines")/job["identity"]/job["world"]/f'{job["x"]}.{job["z"]}')


def parse_job(path):
    data=read_file(path,MAX_JOB)
    require(data is not None,"job missing")
    job={}
    for line in data.decode("ascii").splitlines():
        require("=" in line,"invalid job field")
        key,value=line.split("=",1)
        require(key not in job,"duplicate job field")
        job[key]=value
    required={"id","world","identity","x","z","kind","evidence","created","mode","parent"}
    require(set(job)==required,"unexpected job schema")
    require(path.name==uid(job["id"])+".job","job filename/ID mismatch")
    safe_name(job["world"]);uid(job["identity"])
    for key in ("x","z"):
        job[key]=coord(int(job[key]))
    require(job["kind"] in ("CONFIRMED","CORROBORATED"),"unknown evidence kind")
    require(job["mode"] in ("repair","reset"),"unknown repair mode")
    require(re.fullmatch(r"[A-Za-z0-9_-]{1,4096}",job["evidence"]),"invalid encoded evidence")
    decoded=base64.urlsafe_b64decode(job["evidence"]+"="*(-len(job["evidence"])%4)).decode("utf-8")
    require(decoded.strip() and len(decoded)<=2048,"empty/oversized evidence")
    job["created"]=int(job["created"])
    require(0<job["created"]<=int(time.time()*1000)+60000,"invalid request time")
    if job["mode"]=="reset":
        uid(job["parent"])
    else:
        require(job["parent"]=="","repair must not have parent")
    return job


def encode_job(job):
    return "".join(f"{k}={job[k]}\n" for k in ("id","world","identity","x","z","kind","evidence","created","mode","parent")).encode("ascii")


def snapshot(config,job):
    root,dim,w=config.world(job["world"],job["identity"],job["x"],job["z"])
    dest=config.baseline_dir(job)
    require(not dest.exists(),"healthy baseline already exists; preserve it before replacing")
    slot=(job["z"]%32)*32+job["x"]%32
    with lock_file(child(root,"session.lock")):
        records={}
        for kind,region,external in locations(job["x"],job["z"]):
            raw,stamp,ext=Region(read_file(child(dim,region),MAX_REGION)).get(slot,read_file(child(dim,external),MAX_EXTERNAL))
            records[kind]=(raw,stamp,ext)
        require(records["region"][0] is not None,"healthy terrain chunk required")
        dest.mkdir(mode=0o700,parents=True)
        manifest={"identity":job["identity"],"world":job["world"],"x":job["x"],"z":job["z"],
                  "data_version":w["data_version"],"dimension":w.get("dimension","."),"records":{}}
        for kind,(raw,stamp,ext) in records.items():
            if raw is not None:durable_write(dest/(kind+".chunk"),raw)
            if ext is not None:durable_write(dest/(kind+".mcc"),ext)
            manifest["records"][kind]={"record":digest(raw),"external":digest(ext),"timestamp":stamp}
        write_json(dest/"manifest.json",manifest)
        print("Healthy baseline saved:",dest)


def load_baseline(config,job,w):
    folder=config.baseline_dir(job)
    if not folder.exists():
        raise Unsafe("no healthy baseline")
    m=read_json(child(folder,"manifest.json"))
    for k in ("identity","world","x","z"):
        require(m.get(k)==job[k],"baseline identity/coordinate mismatch")
    require(m.get("data_version")==w["data_version"] and m.get("dimension")==w.get("dimension","."),
            "baseline version/dimension mismatch")
    out={}
    for kind in REGIONS:
        raw=read_file(child(folder,kind+".chunk"),255*SECTOR)
        ext=read_file(child(folder,kind+".mcc"),MAX_EXTERNAL)
        r=m["records"][kind]
        require(digest(raw)==r["record"] and digest(ext)==r["external"],"baseline hash mismatch")
        stamp=r["timestamp"]
        require(type(stamp) is int and 0<=stamp<=0xffffffff,"invalid baseline timestamp")
        if raw is None:
            require(stamp==0 and ext is None,"invalid missing baseline record")
        # Validate record by constructing a scratch empty region.
        Region(None).with_slot(0,raw,stamp,ext)
        out[kind]=(raw,stamp,ext)
    require(out["region"][0] is not None,"baseline missing terrain")
    return out


def backup_file(tx,folder,name,data):
    if data is not None:
        durable_write(child(tx,Path(folder)/name),data)
    return digest(data)


def read_verified(tx,folder,name,expected):
    data=read_file(child(tx,Path(folder)/name),file_cap(name))
    require(digest(data)==expected,"transaction backup/stage hash mismatch")
    return data


def prepare(config,job,dim,w,action,records):
    tx=config.txdir(job["id"])
    tx.mkdir(mode=0o700)
    slot=(job["z"]%32)*32+job["x"]%32
    manifest={"job":job,"action":action,"state":"PREPARING","created":int(time.time()*1000),
              "data_version":w["data_version"],"dimension":w.get("dimension","."),"files":{}}
    write_json(tx/"manifest.json",manifest)
    for kind,region,external in locations(job["x"],job["z"]):
        before=read_file(child(dim,region),MAX_REGION)
        before_ext=read_file(child(dim,external),MAX_EXTERNAL)
        old=Region(before)
        old.get(slot,before_ext)
        after,after_ext=old.with_slot(slot,*records[kind])
        for name,previous,next_value in [(region,before,after),(external,before_ext,after_ext)]:
            original=child(dim,name)
            st=original.stat() if previous is not None else dim.stat()
            metadata={"uid":st.st_uid,"gid":st.st_gid,"mode":(st.st_mode&0o777) if previous is not None else 0o600}
            manifest["files"][name]={"before":backup_file(tx,"before",name,previous),
                                      "after":backup_file(tx,"after",name,next_value),"metadata":metadata}
            for phase in ("before","after"):
                read_verified(tx,phase,name,manifest["files"][name][phase])
    require(set(manifest["files"])=={n for _,a,b in locations(job["x"],job["z"]) for n in (a,b)},
            "incomplete chunk transaction")
    manifest["state"]="PREPARED"
    write_json(tx/"manifest.json",manifest)
    return tx,manifest


def apply_file(dim,name,data,metadata=None):
    path=child(dim,name)
    if data is None:
        if path.exists():
            require(path.is_file() and not path.is_symlink(),"invalid delete target")
            path.unlink()
            sync_dir(path.parent)
    else:
        # Atomic replacement within the target filesystem, retaining server ownership.
        if not path.parent.exists():
            parent=dim.stat()
            path.parent.mkdir(mode=0o750)
            if (path.parent.stat().st_uid,path.parent.stat().st_gid)!=(parent.st_uid,parent.st_gid):
                os.chown(path.parent,parent.st_uid,parent.st_gid)
            sync_dir(dim)
        st=path.stat() if path.exists() else path.parent.stat()
        if metadata is None:
            metadata={"uid":st.st_uid,"gid":st.st_gid,"mode":(st.st_mode&0o777) if path.exists() else 0o600}
        durable_write(path,data,metadata["mode"],(metadata["uid"],metadata["gid"]))


def validate_manifest(m,job,version,dimension):
    require(m.get("job")==job and m.get("data_version")==version and m.get("dimension")==dimension,
            "transaction metadata mismatch")
    require(set(m["files"])=={n for _,a,b in locations(job["x"],job["z"]) for n in (a,b)},
            "unexpected transaction file list")


def restore_partial(tx,m,dim):
    # Recover only if every current file is exactly the pre- or post-image.
    for name,h in m["files"].items():
        read_verified(tx,"before",name,h["before"])
        read_verified(tx,"after",name,h["after"])
        require(digest(read_file(child(dim,name),file_cap(name))) in (h["before"],h["after"]),
                "world changed after interruption; refusing blind restore")
    for name,h in m["files"].items():
        if digest(read_file(child(dim,name),file_cap(name)))!=h["before"]:
            apply_file(dim,name,read_verified(tx,"before",name,h["before"]),h["metadata"])
    for name,h in m["files"].items():
        require(digest(read_file(child(dim,name),file_cap(name)))==h["before"],"pre-image restore failed")
    m["state"]="RESTORED_AFTER_FAILURE"
    write_json(tx/"manifest.json",m)


def commit(tx,m,dim,inject_failure=None):
    for name,h in m["files"].items():
        require(digest(read_file(child(dim,name),file_cap(name)))==h["before"],"world changed during preflight")
        read_verified(tx,"before",name,h["before"])
        read_verified(tx,"after",name,h["after"])
    m["state"]="APPLYING"
    write_json(tx/"manifest.json",m)
    try:
        for index,(name,h) in enumerate(m["files"].items()):
            if h["before"]!=h["after"]:
                apply_file(dim,name,read_verified(tx,"after",name,h["after"]),h["metadata"])
            if inject_failure is not None and index==inject_failure:
                raise OSError("test fault after replacement")
        for name,h in m["files"].items():
            require(digest(read_file(child(dim,name),file_cap(name)))==h["after"],"post-image verification failed")
        m["state"]="COMMITTED"
        m["verification"]="AWAITING_RUNTIME_VERIFICATION"
        write_json(tx/"manifest.json",m)
    except BaseException:
        restore_partial(tx,m,dim)
        raise


def check_unfinished(config,exclude=None):
    for folder in child(config.backup,"transactions").iterdir():
        require(folder.is_dir() and not folder.is_symlink(),"invalid transaction directory")
        if folder.name==exclude:
            continue
        m=read_json(child(folder,"manifest.json"))
        require(m["state"] in ("COMMITTED","RESTORED_AFTER_FAILURE"),"unfinished transaction "+folder.name)


def process(config,path,inject_failure=None):
    job=parse_job(path)
    root,dim,w=config.world(job["world"],job["identity"],job["x"],job["z"],job["kind"])
    check_unfinished(config,job["id"])
    with lock_file(child(root,"session.lock")):
        tx=config.txdir(job["id"])
        if tx.exists():
            m=read_json(tx/"manifest.json")
            validate_manifest(m,job,w["data_version"],w.get("dimension","."))
            require(m["state"]=="COMMITTED","previous transaction did not commit; inspect/recover first")
        else:
            records=None
            action="rollback"
            if job["mode"]=="reset":
                parent=read_json(config.txdir(job["parent"])/"manifest.json")
                require(parent["state"]=="COMMITTED" and parent["action"]=="rollback" and
                        parent.get("verification")=="FAILED" and parent.get("retry")==job["id"] and
                        all(parent["job"][k]==job[k] for k in ("world","identity","x","z")),
                        "reset retry not authorized by failed rollback verification")
            else:
                try:
                    records=load_baseline(config,job,w)
                except (Unsafe,ValueError,KeyError,TypeError) as e:
                    print("Rollback candidate rejected:",str(e))
            if records is None:
                require(w.get("allow_reset") is True,"reset not authorized for this world/area")
                action="reset"
                records={k:(None,0,None) for k in REGIONS}
            # One destructive reset per configured cooldown; never react to a disk I/O failure by deleting data.
            if action=="reset":
                cooldown=int(config.raw.get("reset_cooldown_seconds",3600))
                require(60<=cooldown<=86400,"invalid reset cooldown")
                for other in child(config.backup,"transactions").iterdir():
                    if other.is_dir():
                        old=read_json(child(other,"manifest.json"))
                        require(not(old.get("state")=="COMMITTED" and old.get("action")=="reset" and
                                    int(time.time()*1000)-old["created"]<cooldown*1000),
                                "reset cooldown reached")
            tx,m=prepare(config,job,dim,w,action,records)
            commit(tx,m,dim,inject_failure)
        dest=child(config.queue,Path("done")/path.name)
        require(not dest.exists(),"completed queue ID already exists")
        os.replace(path,dest)
        sync_dir(config.queue);sync_dir(dest.parent)
        print("COMMITTED:",m["action"],job["id"],"(runtime verification still required)")
        return tx


def recover(config,jobid):
    tx=config.txdir(jobid);m=read_json(tx/"manifest.json");job=m["job"]
    root,dim,w=config.world(job["world"],job["identity"],job["x"],job["z"],job["kind"])
    validate_manifest(m,job,w["data_version"],w.get("dimension","."))
    require(m["state"] in ("PREPARED","APPLYING"),"only interrupted prepared/applying transactions can be restored")
    with lock_file(child(root,"session.lock")):
        restore_partial(tx,m,dim)
    print("Restored exact pre-image. Original queue remains blocked for review.")


def undo(config,jobid):
    tx=config.txdir(jobid);m=read_json(tx/"manifest.json");original=m["job"]
    require(m["state"]=="COMMITTED","undo requires committed transaction")
    root,dim,w=config.world(original["world"],original["identity"],original["x"],original["z"],original["kind"])
    validate_manifest(m,original,w["data_version"],w.get("dimension","."))
    check_unfinished(config)
    slot=(original["z"]%32)*32+original["x"]%32
    job=dict(original,id=str(uuid.uuid4()),mode="repair",parent="",created=int(time.time()*1000))
    with lock_file(child(root,"session.lock")):
        records={}
        for kind,region,external in locations(job["x"],job["z"]):
            before=read_verified(tx,"before",region,m["files"][region]["before"])
            ext=read_verified(tx,"before",external,m["files"][external]["before"])
            records[kind]=Region(before).get(slot,ext)
        new,manifest=prepare(config,job,dim,w,"undo",records)
        commit(new,manifest,dim)
        print("Target chunk restored from verified pre-image; neighbors preserved:",job["id"])


def report(config,jobid,ok,evidence):
    require(isinstance(evidence,str) and 1<=len(evidence.strip())<=2048,"runtime evidence required")
    tx=config.txdir(jobid);m=read_json(tx/"manifest.json");j=m["job"]
    if m["state"]=="COMMITTED" and m.get("verification")=="FAILED" and not ok and "retry_job" in m:
        retry=m["retry_job"]
        require(m.get("runtime_evidence")==evidence,"retry evidence mismatch")
        if not child(config.queue,Path("done")/(retry["id"]+".job")).exists() and not child(config.queue,retry["id"]+".job").exists() and not config.txdir(retry["id"]).exists():
            durable_write(child(config.queue,retry["id"]+".job"),encode_job(retry))
        print("Reset retry publication recovered:",retry["id"])
        return
    require(m["state"]=="COMMITTED" and m.get("verification")=="AWAITING_RUNTIME_VERIFICATION",
            "transaction not awaiting verification")
    config.world(j["world"],j["identity"],j["x"],j["z"],j["kind"])
    m["verification"]="RECOVERED" if ok else "FAILED"
    m["runtime_evidence"]=evidence
    if not ok and m["action"]=="rollback":
        w=config.worlds[j["world"]]
        if w.get("allow_reset") is True:
            retry=dict(j,id=str(uuid.uuid4()),mode="reset",parent=jobid,
                       created=int(time.time()*1000),
                       evidence=base64.urlsafe_b64encode(evidence.encode()).decode().rstrip("="))
            m["retry"]=retry["id"]
            m["retry_job"]=retry
            write_json(tx/"manifest.json",m)
            durable_write(child(config.queue,retry["id"]+".job"),encode_job(retry))
            print("Reset retry queued after reported rollback failure:",retry["id"])
            return
    write_json(tx/"manifest.json",m)
    print("Recorded trusted operator/monitor runtime report:",m["verification"])


def pending(config):
    files=sorted(config.queue.glob("*.job"))
    require(len(files)<=1000,"queue capacity exceeded")
    return files


def supervised(config):
    require(config.raw.get("automatic_supervisor") is True,"supervisor not explicitly authorized")
    unit=config.raw.get("systemd_unit","")
    require(isinstance(unit,str) and UNIT.fullmatch(unit) and not unit.startswith("-"),"invalid systemd unit")
    jobs=pending(config)
    if not jobs:
        watchdog=config.raw.get("watchdog",{})
        if watchdog.get("enabled") is not True:
            return
        timeout=int(watchdog.get("stale_seconds",120))
        cooldown=int(watchdog.get("cooldown_seconds",600))
        require(60<=timeout<=3600 and 300<=cooldown<=86400,"invalid watchdog timing")
        beat=read_file(child(config.queue,"heartbeat"),64)
        if beat is None:return # never restart a server which has not reported a valid heartbeat
        now=int(time.time()*1000)
        last=int(beat.decode("ascii").strip())
        require(0<last<=now+60000,"invalid heartbeat")
        if now-last<=timeout*1000:return
        previous=read_file(child(config.backup,"watchdog-last-restart"),64)
        if previous is not None and now-int(previous.decode("ascii"))<cooldown*1000:return
        check_unfinished(config)
        if subprocess.run(["systemctl","is-active","--quiet",unit],timeout=15).returncode!=0:return
        durable_write(child(config.backup,"watchdog-last-restart"),str(now).encode("ascii"))
        subprocess.run(["systemctl","stop",unit],check=True,timeout=180)
        props=subprocess.check_output(["systemctl","show",unit,"-p","ActiveState","-p","Result"],text=True,timeout=15)
        require("ActiveState=inactive" in props.splitlines() and "Result=success" in props.splitlines(),"watchdog stop not clean; no automatic restart")
        subprocess.run(["systemctl","start",unit],check=True,timeout=180)
        print("Watchdog restarted cleanly stopped service; no world files modified")
        return
    # Reject out-of-scope requests before stopping the service.
    j=parse_job(jobs[0]);config.world(j["world"],j["identity"],j["x"],j["z"],j["kind"])
    check_unfinished(config,j["id"])
    subprocess.run(["systemctl","stop",unit],check=True,timeout=180)
    props=subprocess.check_output(["systemctl","show",unit,"-p","ActiveState","-p","Result"],text=True,timeout=15)
    require("ActiveState=inactive" in props.splitlines() and "Result=success" in props.splitlines(),
            "server did not stop cleanly; no world repair attempted")
    process(config,jobs[0])
    # Any error above leaves the service stopped for operator inspection.
    subprocess.run(["systemctl","start",unit],check=True,timeout=180)
    print("Service start requested; this is not proof of game/world health")


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--config",required=True)
    sub=p.add_subparsers(dest="command",required=True)
    s=sub.add_parser("baseline");s.add_argument("world");s.add_argument("identity");s.add_argument("x",type=int);s.add_argument("z",type=int)
    sub.add_parser("run")
    sub.add_parser("supervise")
    for name in ("recover","undo"):
        sub.add_parser(name).add_argument("id")
    v=sub.add_parser("report");v.add_argument("id");v.add_argument("result",choices=["recovered","failed"]);v.add_argument("evidence")
    args=p.parse_args()
    config=Config(args.config)
    with lock_file(child(config.backup,"recovery.lock"),create=True):
        if args.command=="baseline":
            snapshot(config,vars(args))
        elif args.command=="run":
            jobs=pending(config)
            if jobs:process(config,jobs[0])
            else:print("No queued jobs")
        elif args.command=="supervise":
            supervised(config)
        elif args.command=="recover":
            recover(config,args.id)
        elif args.command=="undo":
            undo(config,args.id)
        else:
            report(config,args.id,args.result=="recovered",args.evidence)


if __name__=="__main__":
    try:
        main()
    except Exception as exc:
        raise SystemExit("BLOCKED: "+str(exc))
