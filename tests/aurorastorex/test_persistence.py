# SPDX-License-Identifier: GPL-3.0-or-later
"""M03: real Git replay and SQLite execution of the Kotlin-owned SQL.
Android Room callback/concurrency behavior is qualified by on-device tests, not these fixtures.
"""
from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
import re
import sqlite3
import subprocess
import sys
import tempfile
import threading
import unittest
from fixture_sources import install_download_preimages
from aurorastorex import apply, ci, delivery, gitstore as g, manifest as m, packager, upstream as u

ROOT = Path(__file__).resolve().parents[2]
PAYLOAD = ROOT/'extensions/p01-persistence'
ROOM = 'app/src/main/java/com/aurora/store/data/room/RoomModule.kt'
SCHEMA = (PAYLOAD/'ForkSchema.kt').read_text()
STORE = (PAYLOAD/'ForkPersistence.kt').read_text()
DDL = dict(re.findall(r'const val (CREATE_\w+) = """(.*?)"""',SCHEMA,re.S))
LIVE, RETRY = [s.strip() for s in re.findall(r'"""(.*?)"""',STORE,re.S)]
ARCHIVE = re.search(r'db\.execSQL\("(ALTER TABLE play_delivery_evidence.*?)"\)', SCHEMA).group(1)
INSERT = re.search(r'"(INSERT INTO aurx_attempt VALUES.*?)"',STORE).group(1)
DEPENDENCIES = re.search(r'"(SELECT 1 FROM sqlite_master WHERE tbl_name <> .*?)"', SCHEMA).group(1)
LEGACY_DDL = """CREATE TABLE IF NOT EXISTS `play_delivery_evidence` (
    `packageName` TEXT NOT NULL, `versionCode` INTEGER NOT NULL,
    `attemptGeneration` INTEGER NOT NULL, `accountBinding` TEXT NOT NULL,
    `variant` TEXT NOT NULL, `state` TEXT NOT NULL, `verifiedApkVersion` INTEGER,
    `unavailableVersion` INTEGER, `resolvedFileCount` INTEGER NOT NULL, PRIMARY KEY(`packageName`))"""
UPDATE = re.search(r'"(UPDATE aurx_attempt SET revision.*?)"',STORE).group(1)


class SQLiteContract(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory(); self.addCleanup(self.tmp.cleanup)
        self.path=Path(self.tmp.name)/'db.sqlite'
        self.db=sqlite3.connect(self.path); self.addCleanup(self.db.close)
        self.db.executescript('CREATE TABLE download (packageName TEXT PRIMARY KEY, versionCode INTEGER, downloadedAt INTEGER, downloadStatus TEXT, progress INTEGER, speed INTEGER, timeRemaining INTEGER, totalFiles INTEGER, downloadedFiles INTEGER);')
        for sql in DDL.values(): self.db.execute(sql)
        self.db.execute("INSERT INTO aurx_persistence_meta VALUES (1, 'AuroraStoreX', 1, 0)")
        self.db.execute("INSERT INTO download VALUES ('com.example.test', 3, 100, 'QUEUED', 10, 20, 30, 4, 3)")
        self.db.commit()

    def bind_fixture(self):
        with self.db:
            self.db.execute('UPDATE aurx_persistence_meta SET last_generation=1')
            self.db.execute(INSERT,('com.example.test',3,100,1))

    def test_schema_constraints(self):
        self.bind_fixture()
        for statement in ["UPDATE aurx_persistence_meta SET last_generation=-1", "UPDATE aurx_persistence_meta SET owner='other'", "UPDATE aurx_attempt SET phase='VERIFIED'", "UPDATE aurx_attempt SET revision=-1", "UPDATE aurx_attempt SET generation=0"]:
            with self.assertRaises(sqlite3.IntegrityError): self.db.execute(statement)
        with self.assertRaises(sqlite3.IntegrityError): self.db.execute(INSERT,('other',3,100,1))

    def test_integer_affinity_cannot_bypass_generation_constraints(self):
        self.bind_fixture()
        for field in ('version_code','upstream_generation','generation','revision'):
            for value in (1.5, 'not-an-integer', 9.223372036854776e18):
                with self.subTest(field=field,value=value), self.assertRaises(sqlite3.IntegrityError):
                    self.db.execute('UPDATE aurx_attempt SET '+field+'=?',(value,))
        for field in ('schema_version','last_generation'):
            for value in (1.5,'invalid',9.223372036854776e18):
                with self.assertRaises(sqlite3.IntegrityError):
                    self.db.execute('UPDATE aurx_persistence_meta SET '+field+'=?',(value,))

    def test_retry_does_not_touch_installer_owned_rows(self):
        self.bind_fixture()
        for status in ('AWAITING_INSTALL','INSTALLING','PURCHASING','DOWNLOADING','VERIFYING'):
            self.db.execute('UPDATE download SET downloadStatus=?',(status,))
            self.assertEqual(self.db.execute(RETRY,(101,'com.example.test',3,100)).rowcount,0)
            self.assertEqual(self.db.execute('SELECT downloadedAt, downloadStatus FROM download').fetchone(),(100,status))

    def test_live_generation_and_status(self):
        self.assertEqual(self.db.execute(LIVE,('com.example.test',3,100)).fetchone(),(1,))
        self.assertIsNone(self.db.execute(LIVE,('com.example.test',4,100)).fetchone())
        self.assertIsNone(self.db.execute(LIVE,('com.example.test',3,99)).fetchone())
        self.db.execute("UPDATE download SET downloadStatus='CANCELLED'")
        self.assertIsNone(self.db.execute(LIVE,('com.example.test',3,100)).fetchone())

    def test_retry_and_generation_cas(self):
        self.bind_fixture()
        self.assertEqual(self.db.execute(RETRY,(101,'com.example.test',3,100)).rowcount,0)
        self.db.execute("UPDATE download SET downloadStatus='FAILED'")
        self.assertEqual(self.db.execute(RETRY,(101,'com.example.test',3,100)).rowcount,1)
        self.assertEqual(self.db.execute(RETRY,(102,'com.example.test',3,100)).rowcount,0)
        self.assertEqual(self.db.execute('SELECT downloadedAt,downloadStatus,progress,speed,timeRemaining,totalFiles,downloadedFiles FROM download').fetchone(),(101,'QUEUED',0,0,0,0,0))
        self.assertEqual(self.db.execute(UPDATE,(1,'TRANSFERRING','com.example.test',1,0)).rowcount,1)
        self.assertEqual(self.db.execute(UPDATE,(1,'RETIRED','com.example.test',1,0)).rowcount,0)

    def test_retry_crash_rolls_back_both_authorities(self):
        self.bind_fixture()
        with self.db: self.db.execute("UPDATE download SET downloadStatus='FAILED'")
        code='import sqlite3,sys,os; db=sqlite3.connect(sys.argv[1]); db.execute(sys.argv[2],(101,"com.example.test",3,100)); db.execute("UPDATE aurx_persistence_meta SET last_generation=2"); db.execute("DELETE FROM aurx_attempt"); db.execute(sys.argv[3],("com.example.test",3,101,2)); os._exit(71)'
        proc=subprocess.run([sys.executable,'-B','-c',code,str(self.path),RETRY,INSERT],timeout=20)
        self.assertEqual(proc.returncode,71)
        self.assertEqual(self.db.execute('SELECT downloadedAt,downloadStatus FROM download').fetchone(),(100,'FAILED'))
        self.assertEqual(self.db.execute('SELECT generation FROM aurx_attempt').fetchone(),(1,))
        self.assertEqual(self.db.execute('SELECT last_generation FROM aurx_persistence_meta').fetchone(),(1,))

    def test_two_retry_transactions_cannot_both_win(self):
        self.bind_fixture()
        with self.db: self.db.execute("UPDATE download SET downloadStatus='FAILED'")
        barrier=threading.Barrier(2)
        def attempt():
            with sqlite3.connect(self.path,timeout=10) as db:
                barrier.wait(timeout=5)
                db.execute('BEGIN IMMEDIATE')
                changed=db.execute(RETRY,(101,'com.example.test',3,100)).rowcount
                if changed:
                    db.execute('UPDATE aurx_persistence_meta SET last_generation=2')
                    db.execute('DELETE FROM aurx_attempt')
                    db.execute(INSERT,('com.example.test',3,101,2))
                return changed
        with ThreadPoolExecutor(max_workers=2) as pool:
            futures=[pool.submit(attempt) for _ in range(2)]
            self.assertEqual(sorted(f.result(timeout=20) for f in futures),[0,1])
        self.assertEqual(self.db.execute('SELECT downloadedAt,downloadStatus FROM download').fetchone(),(101,'QUEUED'))
        self.assertEqual(self.db.execute('SELECT upstream_generation,generation FROM aurx_attempt').fetchone(),(101,2))
        self.assertEqual(self.db.execute('SELECT last_generation FROM aurx_persistence_meta').fetchone(),(2,))

    def test_legacy_rename_preserves_bytes_and_rolls_back(self):
        self.db.execute(LEGACY_DDL)
        row=('com.example.test',3,100,'opaque','offer','VERIFIED_SET',3,None,2)
        self.db.execute('INSERT INTO play_delivery_evidence VALUES (?,?,?,?,?,?,?,?,?)',row)
        self.db.commit()
        self.db.execute('BEGIN'); self.db.execute(ARCHIVE); self.db.rollback()
        self.assertEqual(self.db.execute('SELECT * FROM play_delivery_evidence').fetchall(),[row])
        with self.db: self.db.execute(ARCHIVE)
        self.assertEqual(self.db.execute('SELECT * FROM aurx_legacy_play_delivery_evidence').fetchall(),[row])
        self.assertEqual(self.db.execute('SELECT COUNT(*) FROM aurx_attempt').fetchone(),(0,))

    def test_external_legacy_dependencies_detected_before_rename(self):
        self.db.execute(LEGACY_DDL)
        args=('play_delivery_evidence','play_delivery_evidence')
        self.assertIsNone(self.db.execute(DEPENDENCIES,args).fetchone())
        for sql in ('CREATE VIEW consumer AS SELECT * FROM play_delivery_evidence',
                    'CREATE TABLE consumer (pkg TEXT REFERENCES `play_delivery_evidence`(packageName))',
                    'CREATE TRIGGER consumer AFTER DELETE ON download BEGIN DELETE FROM play_delivery_evidence; END'):
            self.db.execute('SAVEPOINT dependency')
            self.db.execute(sql)
            self.assertEqual(self.db.execute(DEPENDENCIES,args).fetchone(),(1,))
            self.db.execute('ROLLBACK TO dependency'); self.db.execute('RELEASE dependency')
        self.assertIsNone(self.db.execute(DEPENDENCIES,args).fetchone())


class PersistenceCatalog(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory(); self.addCleanup(self.tmp.cleanup)
        self.repo=Path(self.tmp.name); g.run(self.repo,'init','-q','-b','master')
        dest=self.repo/ROOM; dest.parent.mkdir(parents=True); b=(ROOT/'tests/aurorastorex/fixtures/RoomModule.kt').read_bytes()
        self.assertEqual(g.digest('blob',b),'961782f7c093eb1052a6e9072c56a63c55ba2752'); dest.write_bytes(b)
        (self.repo/'settings.gradle.kts').write_bytes((ROOT/'tests/aurorastorex/fixtures/settings.gradle.kts').read_bytes())
        (self.repo/'app/build.gradle.kts').write_bytes((ROOT/'tests/aurorastorex/fixtures/app.build.gradle.kts').read_bytes())
        install_download_preimages(self.repo)
        g.run(self.repo,'add','.'); g.run(self.repo,'-c','user.name=Fixture','-c','user.email=fixture@example.invalid','commit','-qm','base')
        self.base=g.out(self.repo,'rev-parse','HEAD'); self.tree=g.commit_tree(self.repo,self.base)
        self.files=packager.collect(ROOT)
        self.files[delivery.LOCK_PATH]=delivery.encode(dict(schema=u.SCHEMA,repository='AuroraOSS/AuroraStore',url=u.URL,ref=u.REF,object_format='sha1',commit=self.base,tree=self.tree))

    def test_real_delivery_replay_and_profiles(self):
        plan=delivery.plan(self.repo,self.base,self.files)
        with g.isolated(self.repo) as (store,index):
            head=delivery.construct(store,plan,self.files,index)
            cat=apply.read_catalog(store,head)
            ci.audit_catalog(store,head,cat)
            for name,selection in ci.selections(cat).items():
                result=apply.replay(store,index,cat,self.tree,selection)
                entries=g.entries(store,result['tree'])
                if 'p01-persistence' in selection:
                    room=g.object_bytes(store,'blob',entries[ROOM]['blob'])
                    self.assertIn(b'.openHelperFactory(ForkOpenHelperFactory)',room)
                    self.assertIn(b'.addCallback(ForkSchema.CALLBACK)',room)
                    self.assertTrue(any(p.endswith('ForkPersistenceTest.kt') for p in entries))
                    self.assertTrue(any(p.endswith('ForkAttemptPolicy.kt') for p in entries))
                    self.assertTrue(any(p.startswith('app/src/test/') and p.endswith('ForkAttemptPolicyTest.kt') for p in entries))
                    self.assertFalse(any(p.startswith('extensions/') for p in entries))
                else: self.assertEqual(entries[ROOM]['blob'],'961782f7c093eb1052a6e9072c56a63c55ba2752')

    def test_declared_payload_inventory_and_digests(self):
        for mutation in ('missing','tamper','extra'):
            files=dict(self.files); path=next(p for p in files if p.startswith('extensions/'))
            if mutation=='missing': del files[path]
            elif mutation=='tamper': files[path]+=b'\n'
            else: files['extensions/p01-persistence/undeclared.kt']=b'bad'
            with self.subTest(mutation=mutation),self.assertRaises(m.Refused): delivery.validate_files(files)

    def test_exact_provider_root_plan_includes_payloads(self):
        proof=dict(ref=self.base,tree=self.tree,entries=[])
        for row in g.run(self.repo,'ls-tree','-z',self.tree).split(b'\0'):
            if row:
                info,name=row.split(b'\t'); mode,kind,oid=info.decode().split()
                proof['entries'].append(dict(mode=mode,id=oid,name=name.decode()))
        self.assertEqual(delivery.plan_from_root(proof,self.files),delivery.plan(self.repo,self.base,self.files))
