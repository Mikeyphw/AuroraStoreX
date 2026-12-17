# SPDX-License-Identifier: GPL-3.0-or-later
"""Exact M06 replay, actual SQLite constraints, durable transaction and stale event tests."""
import hashlib
import re
import sqlite3
import tempfile
import unittest
from pathlib import Path
from fixture_sources import install_download_preimages
from aurorastorex import apply, ci, delivery, gitstore as g, packager, upstream as u

ROOT=Path(__file__).resolve().parents[2]
GROUP='p04-installation-lifecycle'
BASE='app/src/main/java/com/aurora/store/'
EXT=ROOT/'extensions'/GROUP

class Installation(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.ledger=(EXT/'InstallLedger.kt').read_text()
        cls.installer=(EXT/'ManagedSessionInstaller.kt').read_text()
        cls.schema=re.search(r'internal const val CREATE = """(.*?)"""', cls.ledger,re.S)[1]
        cls.child_schema=re.search(r'internal const val CREATE_CHILD = """(.*?)"""',cls.ledger,re.S)[1]
        cls.child_insert=re.search(r'db.execSQL\("(INSERT INTO aurx_install_child_v1.*?)"',cls.ledger)[1]
        cls.child_update=re.search(r'db.execSQL\("(UPDATE aurx_install_child_v1 SET phase=\?,.*?)"',cls.ledger)[1]
        cls.insert=re.search(r'db.execSQL\("(INSERT INTO aurx_install_v1.*?)"',cls.ledger)[1]
        cls.update=re.search(r'db.execSQL\("(UPDATE aurx_install_v1 SET phase=\?,.*?)"',cls.ledger)[1]
        cls.orphan=re.search(r'db.execSQL\("(UPDATE aurx_install_v1 SET phase=\'INTERRUPTED\'.*?)"',cls.ledger)[1]
        with tempfile.TemporaryDirectory() as tmp:
            repo=Path(tmp);g.run(repo,'init','-q','-b','master')
            room=repo/BASE/'data/room/RoomModule.kt';room.parent.mkdir(parents=True)
            room.write_bytes((ROOT/'tests/aurorastorex/fixtures/RoomModule.kt').read_bytes())
            (repo/'settings.gradle.kts').write_bytes((ROOT/'tests/aurorastorex/fixtures/settings.gradle.kts').read_bytes())
            (repo/'app/build.gradle.kts').write_bytes((ROOT/'tests/aurorastorex/fixtures/app.build.gradle.kts').read_bytes())
            install_download_preimages(repo)
            g.run(repo,'add','.');g.run(repo,'-c','user.name=Fixture','-c','user.email=fixture@example.invalid','commit','-qm','base')
            base=g.out(repo,'rev-parse','HEAD');tree=g.commit_tree(repo,base)
            files=packager.collect(ROOT)
            files[delivery.LOCK_PATH]=delivery.encode(dict(schema=u.SCHEMA,repository='AuroraOSS/AuroraStore',url=u.URL,ref=u.REF,object_format='sha1',commit=base,tree=tree))
            plan=delivery.plan(repo,base,files)
            with g.isolated(repo) as (store,index):
                head=delivery.construct(store,plan,files,index);cat=apply.read_catalog(store,head)
                group=next(group for group in cat['manifest']['groups'] if group['id']==GROUP)
                cls.group=group;cls.sources={};cls.seen=set()
                for name,selection in ci.selections(cat).items():
                    if 'p05-historical-versions' in selection: continue  # P05 owns its later postimages.
                    if GROUP not in selection and 'p03-download-reliability' not in selection: continue
                    result=apply.replay(store,index,cat,tree,selection);entries=g.entries(store,result['tree'])
                    active=GROUP in selection;cls.seen.add(active)
                    for path,change in group['patches'][0]['changes'].items():
                        expected=change['after' if active else 'before']['blob']
                        assert entries[path]['blob']==expected,path
                        if active: cls.sources[Path(path).name]=g.object_bytes(store,'blob',expected).decode()
                    for ext in group['extensions']:
                        if active: assert g.object_bytes(store,'blob',entries[ext['destination']]['blob'])==files[ext['file']]
                        else: assert ext['destination'] not in entries

    def setUp(self):
        self.db=sqlite3.connect(':memory:');self.addCleanup(self.db.close)
        self.db.execute(self.schema)
        self.db.execute(self.child_schema)
        self.db.execute('CREATE TABLE download(packageName TEXT PRIMARY KEY, versionCode INTEGER, downloadedAt INTEGER, downloadStatus TEXT)')
        self.db.execute("INSERT INTO download VALUES ('example.app',1,100,'COMPLETED')")
        self.db.commit()

    def begin(self, generation=100, nonce='a'*32, package='example.app'):
        self.db.execute(self.insert,(package,1,generation,nonce,'b'*64,'c'*64,1))

    def update_phase(self, before, after, session, nonce='a'*32):
        return self.db.execute(self.update,(after,session,2,'example.app',nonce,before)).rowcount

    def test_exact_replay_and_integration(self):
        self.assertEqual(self.seen,{True,False})
        self.assertEqual(set(self.group['requires']),{'p01-persistence','p02-apk-verification','p03-download-reliability'})
        self.assertIn('managedSession.install(download)',self.sources['DownloadWorker.kt'])
        self.assertIn('managedSession.install(install)',self.sources['DownloadHelper.kt'])
        self.assertIn('ledger.get(packageName)?.phase?.active == true',self.sources['DownloadInstallerOwnership.kt'])
        self.assertIn('services.managedSessionInstaller().handle(intent)',self.sources['BaseInstallerStatusReceiver.kt'])
        self.assertIn('installLedger.get(targetPackage)',self.sources['InstallActivity.kt'])

    def test_schema_rejects_malformed_generation_nonce_and_missing_session(self):
        for invalid in (-1,0,1.5,'bad'):
            with self.assertRaises(sqlite3.IntegrityError): self.begin(generation=invalid)
        with self.assertRaises(sqlite3.IntegrityError): self.begin(nonce='A'*32)
        self.begin()
        with self.assertRaises(sqlite3.IntegrityError): self.update_phase('PREPARING','COMMITTING',None)
        with self.assertRaises(sqlite3.IntegrityError): self.update_phase('PREPARING','PREPARING',10)
        self.assertEqual(self.update_phase('PREPARING','STAGING',10),1)

    def test_nonce_and_phase_cas_refuse_late_callbacks(self):
        self.begin();self.assertEqual(self.update_phase('PREPARING','STAGING',10),1)
        self.assertEqual(self.update_phase('STAGING','COMMITTING',10),1)
        self.assertEqual(self.update_phase('COMMITTING','PENDING',10,nonce='f'*32),0)
        self.assertEqual(self.update_phase('COMMITTING','PENDING',10),1)
        self.assertEqual(self.update_phase('COMMITTING','PENDING',10),0)
        self.assertEqual(self.update_phase('PENDING','SUCCEEDED',10),1)
        self.assertEqual(self.update_phase('PENDING','FAILED',10),0)
        self.db.execute('DELETE FROM aurx_install_v1');self.begin(generation=101,nonce='f'*32)
        self.assertEqual(self.update_phase('PREPARING','STAGING',11),0)

    def test_crash_rollback_preserves_download_and_ledger(self):
        try:
            with self.db:
                self.db.execute("UPDATE download SET downloadStatus='INSTALLING'")
                self.begin()
                raise RuntimeError('simulated interruption')
        except RuntimeError: pass
        self.assertEqual(self.db.execute('SELECT downloadStatus FROM download').fetchone(),('COMPLETED',))
        self.assertEqual(self.db.execute('SELECT COUNT(*) FROM aurx_install_v1').fetchone(),(0,))

    def test_orphan_retirement_cannot_mutate_replacement(self):
        self.begin();self.update_phase('PREPARING','STAGING',10)
        self.db.execute("UPDATE download SET downloadedAt=101,downloadStatus='QUEUED'")
        self.assertEqual(self.db.execute(self.orphan,(5,'example.app','a'*32,'STAGING')).rowcount,1)
        self.assertEqual(self.db.execute('SELECT downloadedAt,downloadStatus FROM download').fetchone(),(101,'QUEUED'))
        self.assertEqual(self.db.execute(self.orphan,(6,'example.app','a'*32,'STAGING')).rowcount,0)

    def test_verified_bytes_and_durable_commit_order(self):
        s=self.installer
        self.assertLess(s.index('ledger.begin(download, chainIdentity(proof.identity, children), digests(proof), children)'),s.index('installer.createSession(parameters)'))
        self.assertLess(s.index('ledger.advance(record, Phase.STAGING, sessionId)'),s.index('proof.writeVerified(artifact.split, output)'))
        self.assertLess(s.index('proof.writeVerified(artifact.split, output)'),s.index('session.fsync(output)'))
        self.assertLess(s.index('ledger.advance(record, Phase.COMMITTING)'),s.index('session.commit(callback.intentSender)'))
        self.assertEqual(s.count('session.commit('),2)
        self.assertIn('actual?.nonce == record.nonce',s)
        self.assertIn('if (!committing && record.phase.active)',s)

    def test_callback_validation_and_reconciliation(self):
        s=self.installer
        self.assertIn('record.generation != generation || record.nonce != nonce',self.ledger)
        self.assertIn('InstallAttemptPolicy.acceptsCallback(record.phase, record.session, session)',self.ledger)
        self.assertIn('ledger.acceptCallback(packageName, version, generation, nonce, session, Phase.SUCCEEDED)',s)
        self.assertIn('ledger.advance(record, Phase.RECONCILED)',s)
        self.assertIn('PackageInfoCompat.getLongVersionCode(info) != version',s)
        self.assertIn('== expectedDigests',s)
        self.assertIn('System.currentTimeMillis() - record.updatedAt >= 60_000L',s)
        self.assertIn('if (installLedger.managed(existing)) {',self.sources['DownloadHelper.kt'])
        self.assertIn('services.installLedger().legacyTransition(existing, DownloadStatus.AWAITING_INSTALL)',self.sources['BaseInstallerStatusReceiver.kt'])
        self.assertIn('record.version == row.versionCode && record.generation == row.downloadedAt',self.ledger)

    def test_partial_scope_is_explicit(self):
        self.assertIn('require(download.sharedLibs.size <= 64)',self.installer)
        self.assertNotIn('managedSession.supports',self.sources['DownloadWorker.kt'])
        self.assertNotIn('installer.install(download)',self.sources['DownloadWorker.kt'])
        self.assertNotIn('installer.install(install)',self.sources['DownloadHelper.kt'])

    def child(self, ordinal=0, target='example.lib', nonce='d'*32):
        self.db.execute(self.child_insert,('example.app','a'*32,ordinal,target,7,'b'*64,'c'*64,nonce,1))

    def step(self, before, after, session, nonce='d'*32):
        return self.db.execute(self.child_update,(after,session,2,'example.app','a'*32,nonce,before)).rowcount

    def test_durable_child_records_and_cas(self):
        self.begin();self.child();self.child(1,'example.other','e'*32)
        with self.assertRaises(sqlite3.IntegrityError): self.child(2,'example.lib','f'*32)
        with self.assertRaises(sqlite3.IntegrityError): self.child(64,'example.third','f'*32)
        with self.assertRaises(sqlite3.IntegrityError): self.step('PREPARING','STAGING',None)
        self.assertEqual(self.step('PREPARING','STAGING',17),1)
        self.assertEqual(self.step('STAGING','COMMITTING',17),1)
        self.assertEqual(self.step('COMMITTING','PENDING',17,'f'*32),0)
        self.assertEqual(self.step('COMMITTING','SUCCEEDED',17),1)
        self.assertEqual(self.step('COMMITTING','FAILED',17),0)
        self.assertEqual(self.db.execute('SELECT ordinal,phase,session_id FROM aurx_install_child_v1 ORDER BY ordinal').fetchall(),[(0,'SUCCEEDED',17),(1,'PREPARING',None)])
        self.assertEqual(self.db.execute('SELECT phase FROM aurx_install_v1').fetchone(),('PREPARING',))

    def test_child_plan_rollback(self):
        self.db.commit()
        with self.assertRaises(sqlite3.IntegrityError):
            with self.db:
                self.db.execute("UPDATE download SET downloadStatus='INSTALLING'")
                self.begin();self.child();self.child(1,'example.lib','e'*32)
        self.assertEqual(self.db.execute('SELECT COUNT(*) FROM aurx_install_v1').fetchone(),(0,))
        self.assertEqual(self.db.execute('SELECT COUNT(*) FROM aurx_install_child_v1').fetchone(),(0,))
        self.assertEqual(self.db.execute('SELECT downloadStatus FROM download').fetchone(),('COMPLETED',))

    def test_chain_recovery_and_exact_notification_entrypoints(self):
        self.assertIn('InstallAttemptPolicy.nextChild(children.map { it.phase }) != child.position',self.ledger)
        self.assertIn('children.any { it.phase !in setOf(Phase.SUCCEEDED, Phase.RECONCILED) }',self.ledger)
        self.assertIn('resumeChain(record, row)',self.installer)
        self.assertIn('record.identity == chainIdentity(proof.identity, children.map { it.spec })',self.installer)
        self.assertIn('ledger.acceptChildCallback(owner, version, generation, parentNonce, childNonce, target, targetVersion, session, next)',self.installer)
        self.assertIn('PendingIntent.FLAG_NO_CREATE',self.installer)
        self.assertIn('pendingOwner(uri) == null',self.installer)
        self.assertIn('installPendingGeneration(download.packageName, download.versionCode, download.downloadedAt)',self.sources['DownloadsViewModel.kt'])
        self.assertIn('entry.download.downloadedAt',self.sources['NotificationsViewModel.kt'])
        self.assertIn('managedSession.cancel(existing)',self.sources['DownloadHelper.kt'])
        self.assertIn('ledger.cancelUnsubmitted(record, child)',self.installer)

    def test_external_ledger_exact_cas_and_no_inferred_success(self):
        schema=re.search(r'internal const val CREATE_EXTERNAL = """(.*?)"""',self.ledger,re.S)[1]
        insert=re.search(r'db.execSQL\("(INSERT INTO aurx_install_external_v1 VALUES.*?)"',self.ledger)[1]
        update=re.search(r'db.execSQL\("(UPDATE aurx_install_external_v1 SET phase=\?.*?)"',self.ledger)[1]
        self.db.execute(schema)
        self.db.execute(insert,('example.app',1,100,'a'*32,'AM','b'*64,'c'*64))
        self.assertEqual(self.db.execute(update,('SUBMITTED','example.app','f'*32,'PREPARING')).rowcount,0)
        self.assertEqual(self.db.execute(update,('SUBMITTED','example.app','a'*32,'PREPARING')).rowcount,1)
        self.assertEqual(self.db.execute(update,('RECONCILED','example.app','a'*32,'PREPARING')).rowcount,0)
        self.assertEqual(self.db.execute(update,('CANCEL_REQUESTED','example.app','a'*32,'SUBMITTED')).rowcount,1)
        self.assertEqual(self.db.execute('SELECT phase FROM aurx_install_external_v1').fetchone(),('CANCEL_REQUESTED',))
        self.assertEqual(self.db.execute(update,('RECONCILED','example.app','a'*32,'CANCEL_REQUESTED')).rowcount,1)
        self.assertEqual(self.db.execute(update,('FAILED','example.app','a'*32,'CANCEL_REQUESTED')).rowcount,0)

    def test_external_admission_rollback_and_constraints(self):
        schema=re.search(r'internal const val CREATE_EXTERNAL = """(.*?)"""',self.ledger,re.S)[1]
        insert=re.search(r'db.execSQL\("(INSERT INTO aurx_install_external_v1 VALUES.*?)"',self.ledger)[1]
        self.db.execute(schema);self.db.commit()
        for backend in ('UNKNOWN',''):
            with self.assertRaises(sqlite3.IntegrityError):
                self.db.execute(insert,('example.app',1,100,'a'*32,backend,'b'*64,'c'*64))
        self.db.rollback()
        with self.assertRaises(sqlite3.IntegrityError):
            with self.db:
                self.db.execute("UPDATE download SET downloadStatus='INSTALLING'")
                self.db.execute(insert,('example.app',1,100,'a'*32,'AM','b'*64,'c'*64))
                self.db.execute(insert,('example.app',1,101,'b'*32,'AM','b'*64,'c'*64))
        self.assertEqual(self.db.execute('SELECT COUNT(*) FROM aurx_install_external_v1').fetchone(),(0,))
        self.assertEqual(self.db.execute('SELECT downloadStatus FROM download').fetchone(),('COMPLETED',))

    def test_external_handoff_production_integration(self):
        external=(EXT/'ManagedExternalInstaller.kt').read_text()
        materializer=(EXT/'ExternalHandoffFiles.kt').read_text()
        policy=(EXT/'ExternalInstallPolicy.kt').read_text()
        worker=self.sources['DownloadWorker.kt'];helper=self.sources['DownloadHelper.kt']
        self.assertIn('managedExternal.install(download, backend)',worker)
        self.assertIn('managedExternal.install(install, backend)',helper)
        self.assertIn('managedExternal.reconcile()',helper)
        self.assertIn('managedExternal.cancel(download)',helper)
        self.assertIn('ledger.external(packageName)?.phase?.active == true',self.sources['DownloadInstallerOwnership.kt'])
        stage=external.split('private suspend fun stageParent(')[1].split('private suspend fun finishChild(')[0]
        self.assertLess(stage.index('ledger.advanceExternal(initial, Phase.SUBMITTED)'),stage.index('submit(submitted, proof, files, intent)'))
        self.assertIn('context.startActivity(checkNotNull(intent))',external)
        self.assertIn('proofs.installedMatches(record.packageName, record.version, record.digests)',external)
        self.assertIn('proof::writeVerified',external)
        self.assertIn('ZipFile(target).use',materializer)
        self.assertIn('check(directory.mkdir())',materializer)
        self.assertIn('Phase.SUBMITTED -> to in setOf(Phase.CANCEL_REQUESTED, Phase.RECONCILED)',policy)
        self.assertIn('path="aurx-install-handoffs/"',self.sources['backup_rules.xml'])
        self.assertIn('path="aurx-install-handoffs/"',self.sources['backup_rules_legacy.xml'])

    def test_privileged_operation_schema_and_session_identity(self):
        schema=re.search(r'internal const val CREATE_OPERATION = """(.*?)"""',self.ledger,re.S)[1]
        insert=re.search(r'db.execSQL\("(INSERT INTO aurx_install_operation_v1.*?)"',self.ledger)[1]
        update=re.search(r'db.execSQL\("(UPDATE aurx_install_operation_v1 SET step=.*?)"',self.ledger)[1]
        self.db.execute(schema)
        self.db.execute(insert,('a'*32,'ROOT','CREATING',None,None))
        self.assertEqual(self.db.execute(update,('WRITING',17,None,'b'*32,'CREATING')).rowcount,0)
        self.assertEqual(self.db.execute(update,('WRITING',17,None,'a'*32,'CREATING')).rowcount,1)
        self.assertEqual(self.db.execute(update,('COMMITTING',17,None,'a'*32,'WRITING')).rowcount,1)
        self.assertEqual(self.db.execute(update,('ABANDONED',17,None,'a'*32,'WRITING')).rowcount,0)
        self.assertEqual(self.db.execute(update,('COMMIT_ACK',17,None,'a'*32,'COMMITTING')).rowcount,1)
        self.assertEqual(self.db.execute('SELECT step,session_id FROM aurx_install_operation_v1').fetchone(),('COMMIT_ACK',17))
        for backend,step,session,status in [('ROOT','WRITING',None,None),('ROOT','SERVICE_ACK',None,0),('SHIZUKU','WRITING',-1,None),('SERVICE','SERVICE_ACK',None,1),('SERVICE','SERVICE_REJECTED',None,-1),('SERVICE','SERVICE_CALL',1,None)]:
            with self.assertRaises(sqlite3.IntegrityError): self.db.execute(insert,('c'*32,backend,step,session,status))
        self.db.execute(insert,('d'*32,'SERVICE','SERVICE_CALL',None,None))
        self.assertEqual(self.db.execute(update,('SERVICE_ACK',None,0,'d'*32,'SERVICE_CALL')).rowcount,1)
        self.assertIn('previous.session != null && previous.session != session',self.ledger)
        self.assertIn('ExternalInstallPolicy.safeToRelease(record.backend, operation?.step)',self.ledger)

    def test_activity_ledger_upgrade_retains_active_ownership(self):
        schema=re.search(r'internal const val CREATE_EXTERNAL = """(.*?)"""',self.ledger,re.S)[1]
        old=schema.replace("'NATIVE','AM','MICROG','ROOT','SHIZUKU','SERVICE'","'NATIVE','AM','MICROG'")
        self.db.execute(old)
        self.db.execute("INSERT INTO aurx_install_external_v1 VALUES (?,?,?,?,?,'SUBMITTED',?,?)",('example.app',1,100,'a'*32,'AM','b'*64,'c'*64))
        self.db.commit()
        with self.db:
            self.db.execute('ALTER TABLE aurx_install_external_v1 RENAME TO aurx_install_external_upgrade')
            self.db.execute(schema)
            self.db.execute('INSERT INTO aurx_install_external_v1 SELECT * FROM aurx_install_external_upgrade')
            self.db.execute('DROP TABLE aurx_install_external_upgrade')
        self.assertEqual(self.db.execute('SELECT backend,phase,nonce FROM aurx_install_external_v1').fetchone(),('AM','SUBMITTED','a'*32))
        for i,backend in enumerate(('ROOT','SHIZUKU','SERVICE')):
            self.db.execute("INSERT INTO aurx_install_external_v1 VALUES (?,?,?,?,?,'PREPARING',?,?)",(f'example.app{i}',1,100,str(i)*32,backend,'b'*64,'c'*64))
        self.assertEqual(self.db.execute('SELECT COUNT(*) FROM aurx_install_external_v1').fetchone(),(4,))

    def test_all_backends_are_managed_and_service_receipt_not_completion(self):
        external=(EXT/'ManagedExternalInstaller.kt').read_text()
        privileged=(EXT/'PrivilegedInstallPolicy.kt').read_text()
        service=(EXT/'ManagedServiceHandoff.kt').read_text()
        for cls,backend in [('NativeInstaller','NATIVE'),('AMInstaller','AM'),('MicroGInstaller','MICROG'),('RootInstaller','ROOT'),('ShizukuInstaller','SHIZUKU'),('ServiceInstaller','SERVICE')]:
            self.assertIn(f'is {cls} -> Backend.{backend}',external)
        self.assertIn('proof::writeVerified',external)
        self.assertLess(privileged.index('persist(Step.CREATING, null)'),privileged.index('"install-create"'))
        self.assertLess(privileged.index('persist(Step.WRITING, session)'),privileged.index('"install-write"'))
        self.assertLess(privileged.index('persist(Step.COMMITTING, session)'),privileged.index('"install-commit"'))
        self.assertIn('Binder.getCallingUid() == serviceUid && packageNameFromService == packageName',service)
        self.assertEqual(service.count('service.installSplitPackageX('),1)
        self.assertNotIn('service.installSplitPackageMore(',service)
        self.assertIn("backend='SERVICE' AND phase IN ('PREPARING','SUBMITTED','CANCEL_REQUESTED')",self.ledger)
        self.assertNotIn('Phase.FAILED && record.backend == ExternalInstallPolicy.Backend.SERVICE',self.ledger)
        self.assertIn('managedExternal.reconcile()',self.sources['DownloadHelper.kt'].split('private fun observeInstalls()')[1].split('private fun observeDownloads()')[0])

    def test_external_recovery_requires_transactional_dispatch_proof(self):
        external=(EXT/'ManagedExternalInstaller.kt').read_text()
        policy=(EXT/'ExternalInstallPolicy.kt').read_text()
        transition=self.ledger.split('internal suspend fun advanceExternal(')[1].split('internal suspend fun removeExternal(')[0]
        self.assertIn('val operation = operation(db, record.nonce)',transition)
        self.assertIn('(operation == null || operation.backend == record.backend)',transition)
        self.assertIn('&& !safeRelease) return@withTransaction null',transition)
        self.assertIn('Backend.ROOT, Backend.SHIZUKU -> step == null || step == PrivilegedInstallPolicy.Step.ABANDONED',policy)
        self.assertIn('Backend.SERVICE -> step == null',policy)
        self.assertIn('ledger.advanceExternal(requested, Phase.CANCELLED)',external)
        self.assertIn('if (record.phase == Phase.CANCEL_REQUESTED) Phase.CANCELLED else Phase.FAILED',external)

    def test_external_chain_durable_order_and_exact_child_cas(self):
        schema=re.search(r'internal const val CREATE_EXTERNAL_CHILD = """(.*?)"""',self.ledger,re.S)[1]
        parent=re.search(r'internal const val CREATE_EXTERNAL = """(.*?)"""',self.ledger,re.S)[1]
        insert=re.search(r'db.execSQL\("(INSERT INTO aurx_install_external_child_v1 VALUES.*?)"',self.ledger)[1]
        update=re.search(r'db.execSQL\("(UPDATE aurx_install_external_child_v1 SET phase=.*?)"',self.ledger)[1]
        self.db.execute(schema);self.db.execute(parent)
        self.db.execute("INSERT INTO aurx_install_external_v1 VALUES (?,?,?,?,?,'PREPARING',?,?)",('example.app',1,100,'a'*32,'ROOT','b'*64,'c'*64))
        for i in range(2): self.db.execute(insert,('example.app','a'*32,i,f'example.lib{i}',2,'b'*64,'c'*64,str(i)*32))
        with self.assertRaises(sqlite3.IntegrityError): self.db.execute(insert,('example.app','a'*32,2,'example.lib0',2,'b'*64,'c'*64,'f'*32))
        self.assertEqual(self.db.execute(update,('SUBMITTED','example.app','e'*32,'0'*32,'PREPARING')).rowcount,0)
        self.assertEqual(self.db.execute(update,('SUBMITTED','example.app','a'*32,'0'*32,'PREPARING')).rowcount,1)
        self.assertEqual(self.db.execute(update,('RECONCILED','example.app','a'*32,'0'*32,'SUBMITTED')).rowcount,1)
        self.assertEqual(self.db.execute(update,('FAILED','example.app','a'*32,'0'*32,'SUBMITTED')).rowcount,0)
        self.assertEqual(self.db.execute('SELECT phase FROM aurx_install_external_child_v1 ORDER BY ordinal').fetchall(),[('RECONCILED',),('PREPARING',)])
        self.assertIn('ExternalInstallPolicy.nextChild(rows.map { it.phase }) == child.ordinal',self.ledger)
        self.assertIn('children.any { it.phase != ExternalInstallPolicy.Phase.RECONCILED }',self.ledger)

    def test_external_chain_dispatch_and_cancel_integration(self):
        external=(EXT/'ManagedExternalInstaller.kt').read_text()
        self.assertIn('ledger.recordChildOperation(parent, submitted, step, session, status)',external)
        self.assertIn('ledger.advanceExternalChild(parent, child, Phase.SUBMITTED)',external)
        self.assertIn('ledger.advanceExternalChild(record, child, Phase.CANCEL_REQUESTED)',external)
        self.assertIn('child.phase == ExternalInstallPolicy.Phase.CANCEL_REQUESTED && next == ExternalInstallPolicy.Phase.RECONCILED',self.ledger)
        self.assertIn('installLedger.ownsTarget(event.packageName)',self.sources['DownloadHelper.kt'])
        self.assertIn('managedExternal.resumePending(existing)',self.sources['DownloadHelper.kt'])
        self.assertIn('VersionedPackage(packageName, version)',self.installer)
        self.assertIn('children.any { !proofs.installedMatches',external)

    def test_tagged_privileged_recovery_is_precommit_only(self):
        external=(EXT/'ManagedExternalInstaller.kt').read_text()
        recovery=external.split('private suspend fun recoverPrivileged(')[1].split('private suspend fun recoverParent(')[0]
        self.assertIn('operation.step !in setOf(PrivilegedInstallPolicy.Step.CREATING, PrivilegedInstallPolicy.Step.WRITING)',recovery)
        self.assertIn('if (inspect(id) != id) return',recovery)
        self.assertLess(recovery.index('if (inspect(id) != id) return'),recovery.index('"install-abandon"'))
        self.assertNotIn('install-commit',recovery)
        self.assertIn('reply.stderr.isBlank()',recovery)
        self.assertIn('next in setOf(PrivilegedInstallPolicy.Step.WRITING, PrivilegedInstallPolicy.Step.ABANDONED)',self.ledger)
        self.assertIn('recoverChild(record, requested)',external)
        self.assertIn('recoverParent(requested)',external)
