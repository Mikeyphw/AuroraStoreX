# SPDX-License-Identifier: GPL-3.0-or-later
"""Exact production patch replay and SQLite execution of generation-bound DAO queries."""
import re
import sqlite3
import tempfile
import unittest
from pathlib import Path
from fixture_sources import install_download_preimages, PREIMAGES
from aurorastorex import apply, ci, delivery, gitstore as g, manifest as m, packager, upstream as u

ROOT=Path(__file__).resolve().parents[2]
GROUP='p03-download-reliability'
BASE='app/src/main/java/com/aurora/store/'

class Downloads(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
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
                cls.group=group;cls.seen=set();cls.sources={}
                for name,selection in ci.selections(cat).items():
                    if 'p04-installation-lifecycle' in selection:
                        continue  # M06 has its own exact replay and cross-group ownership tests.
                    result=apply.replay(store,index,cat,tree,selection);entries=g.entries(store,result['tree'])
                    cls.seen.add(GROUP in selection)
                    for name,(folder,sha) in PREIMAGES.items():
                        path=(folder if folder.startswith('app/') else BASE+folder)+name
                        change=group['patches'][0]['changes'].get(path)
                        expected=change['after']['blob'] if GROUP in selection and change else sha
                        assert entries[path]['blob']==expected
                        if GROUP in selection: cls.sources[name]=g.object_bytes(store,'blob',expected).decode()
                    for ext in group['extensions']:
                        if GROUP in selection: assert g.object_bytes(store,'blob',entries[ext['destination']]['blob'])==files[ext['file']]
                        else: assert ext['destination'] not in entries
        cls.sql=dict((name,sql) for sql,name in re.findall(r'@Query\("""(.*?)"""\)\s*suspend fun (\w+)\(',cls.sources['DownloadDao.kt'],re.S))

    def setUp(self):
        self.db=sqlite3.connect(':memory:');self.addCleanup(self.db.close)
        self.db.execute('CREATE TABLE download(packageName TEXT PRIMARY KEY, versionCode INTEGER, downloadedAt INTEGER, downloadStatus TEXT, progress INTEGER, speed INTEGER, timeRemaining INTEGER, totalFiles INTEGER, downloadedFiles INTEGER, fileList TEXT, sharedLibs TEXT)')
        self.db.execute("INSERT INTO download VALUES ('example.app',1,100,'DOWNLOADING',20,5,9,2,0,'[]','[]')")

    def execute(self,name,**kw):
        return self.db.execute(self.sql[name],dict(packageName='example.app',versionCode=1,generation=100,**kw)).rowcount

    def test_exact_replay_and_dependency_closure(self):
        self.assertEqual(self.seen,{True,False})
        self.assertEqual(set(self.group['requires']),{'p01-persistence','p02-apk-verification'})
        self.assertIn('verification.verify(context, download)',self.sources['DownloadWorker.kt'])
        self.assertIn('coordinator.enqueue(download)',self.sources['DownloadHelper.kt'])

    def test_cancel_prevents_progress_and_completion(self):
        self.assertEqual(self.execute('cancelAttempt'),1)
        self.assertEqual(self.execute('updateAttemptProgress',progress=99,speed=3,remaining=1,total=2,completed=1),0)
        self.assertEqual(self.execute('transitionAttempt',expected='DOWNLOADING',replacement='COMPLETED'),0)
        self.assertEqual(self.execute('updateAttemptFiles',files='new',libs='new'),0)

    def test_replacement_prevents_stale_mutation(self):
        self.db.execute('UPDATE download SET downloadedAt=101')
        self.assertEqual(self.execute('cancelAttempt'),0)
        self.assertEqual(self.execute('transitionAttempt',expected='DOWNLOADING',replacement='FAILED'),0)
        self.db.execute("UPDATE download SET downloadStatus='FAILED'")
        self.assertEqual(self.execute('deleteAttempt'),0)
        self.assertEqual(self.db.execute('SELECT downloadedAt FROM download').fetchone(),(101,))

    def test_completion_is_atomic(self):
        self.assertEqual(self.execute('transitionAttempt',expected='DOWNLOADING',replacement='COMPLETED'),1)
        self.assertEqual(self.db.execute('SELECT downloadStatus,progress,speed,timeRemaining FROM download').fetchone(),('COMPLETED',100,0,0))
        self.assertEqual(self.execute('updateAttemptProgress',progress=40,speed=2,remaining=3,total=2,completed=1),0)

    def test_installer_owned_row_is_not_cancelled_or_deleted(self):
        self.db.execute("UPDATE download SET downloadStatus='INSTALLING'")
        self.assertEqual(self.execute('cancelAttempt'),0)
        self.assertEqual(self.execute('deleteAttempt'),0)

    def test_legacy_normalization_compare_and_set(self):
        self.db.execute("UPDATE download SET downloadedAt=0,downloadStatus='QUEUED'")
        self.assertEqual(self.execute('normalizeLegacyGeneration',timestamp=200,expected='DOWNLOADING'),0)
        self.assertEqual(self.execute('normalizeLegacyGeneration',timestamp=200,expected='QUEUED'),1)
        self.assertEqual(self.execute('normalizeLegacyGeneration',timestamp=201,expected='QUEUED'),0)

    def test_notification_actions_bound_to_generation(self):
        sender=self.sources['NotificationUtil.kt']
        for action in ('Cancel','Retry'):
            receiver=self.sources[f'Download{action}Receiver.kt']
            self.assertIn(f'.authority("{action.lower()}")',sender)
            self.assertIn('DownloadHelper.ATTEMPT_GENERATION',receiver)
            self.assertIn('if (intent.data != expected) return',receiver)
            self.assertIn(f'downloadHelper.{action.lower()}Download(packageName, version, generation)',receiver)
            self.assertIn('goAsync()',receiver)
        self.assertIn('download.downloadedAt.toString()',sender)
        self.assertIn('.authority("install")',sender)
        self.assertIn('downloadHelper.installPendingSession(targetPackage, version, generation)',self.sources['InstallActivity.kt'])
        self.assertNotIn('sessionInstaller.install(',self.sources['InstallActivity.kt'])

    def test_pending_rows_never_deleted_by_generic_cleanup(self):
        self.db.execute("UPDATE download SET downloadStatus='AWAITING_INSTALL'")
        self.assertEqual(self.execute('cancelAttempt'),0)
        self.assertEqual(self.execute('deleteAttempt'),0)
        self.assertEqual(self.execute('transitionAttempt',expected='AWAITING_INSTALL',replacement='FAILED'),1)
        self.assertEqual(self.execute('deleteAttempt'),1)

    def test_cache_consumers_and_watchdog_are_wired(self):
        self.assertIn('cleanup.sweep(clearAll = false)',self.sources['CacheWorker.kt'])
        self.assertIn('cacheCleanup.sweep(clearAll = true)',self.sources['DownloadHelper.kt'])
        for name in ('InstallerBase.kt','BaseInstallerStatusReceiver.kt'):
            self.assertNotIn('.deleteRecursively()',self.sources[name])
        self.assertIn('DownloadTransport.execute(okHttpClient, request',self.sources['DownloadWorker.kt'])
        self.assertIn('received.received(bytes)',self.sources['DownloadWorker.kt'])
        self.assertIn('recoverMissingPending(list)',self.sources['DownloadHelper.kt'])
        self.assertIn('manager.cancelWorkById(item.id)',self.sources['DownloadHelper.kt'])
        self.assertIn('delay(5_000L)',self.sources['DownloadHelper.kt'])

    def test_inventory_checked_before_handoff_and_pruned_before_transfer(self):
        ext = ROOT / 'extensions' / GROUP
        verify = (ext / 'DownloadVerification.kt').read_text()
        worker = self.sources['DownloadWorker.kt']
        helper = self.sources['DownloadHelper.kt']
        self.assertIn('DownloadCachePolicy.apkInventory(directory.canonicalFile, apks.map { it.name }.toSet())', verify)
        self.assertLess(worker.index('verification.pruneStaleApks(context, download)'), worker.index('for (file in files) {', worker.index('// Download files')))
        self.assertIn('val install = verification.installSnapshot(context, existing)', helper)
        self.assertIn('installer.install(install)', helper)
        self.assertIn('installPendingExact(existing.packageName, existing.versionCode, existing.downloadedAt, false)', helper)
        self.assertIn('require(entry.name.endsWith(".apk"))', verify)

    def test_missing_pending_retry_rolls_back_as_one_transaction(self):
        coordinator = (ROOT / 'extensions' / GROUP / 'DownloadCoordinator.kt').read_text()
        retry = coordinator.split('internal suspend fun retryMissing', 1)[1].split('/** Older standalone', 1)[0]
        self.assertIn('database.withTransaction', retry)
        self.assertIn('?: throw RetryRefused()', retry)
        self.assertIn('== null) throw RetryRefused()', retry)
        self.assertIn('return coordinator.retryMissing(current)', self.sources['DownloadHelper.kt'])
        self.db.execute("UPDATE download SET downloadStatus='AWAITING_INSTALL'")
        self.db.commit()
        try:
            with self.db:
                self.assertEqual(self.execute('transitionAttempt', expected='AWAITING_INSTALL', replacement='FAILED'), 1)
                self.db.execute("UPDATE download SET downloadedAt=101, downloadStatus='QUEUED'")
                raise RuntimeError('generation allocation fails')
        except RuntimeError:
            pass
        self.assertEqual(self.db.execute('SELECT downloadStatus, downloadedAt FROM download').fetchone(), ('AWAITING_INSTALL', 100))

    def test_strict_response_headers_and_cancellation_wiring(self):
        worker = self.sources['DownloadWorker.kt']
        for name in ('Content-Range', 'Content-Encoding', 'Content-Length'):
            self.assertIn(f'TransferPolicy.singleHeader(response.headers.values("{name}"))', worker)
        self.assertIn('response.header("Transfer-Encoding") != null', worker)
        self.assertIn('catch (exception: CancellationException) {\n            throw exception\n        } catch (exception: Exception) {\n            // Keep digest-bound partials', worker)
        self.assertIn('callTimeout(5, java.util.concurrent.TimeUnit.SECONDS)', worker)

    def test_installer_ownership_precedes_transfer_and_retry(self):
        worker = self.sources['DownloadWorker.kt']
        helper = self.sources['DownloadHelper.kt']
        self.assertLess(worker.index('if (ownership.owns(download.packageName, download)) return Result.retry()'),
                        worker.index('val bound = coordinator.bind(download)'))
        self.assertIn('if (ownership.owns(download.packageName, existing ?: download)) return', helper)
        self.assertIn('if (!hasInstallerOwner(existing)) coordinator.retry(existing)', helper)
        self.assertIn('!hasInstallerOwner(existing) && coordinator.retry(existing)', helper)
        self.assertEqual(helper.count('awaitPackageLease(packageName).use'), 2)

    def test_cache_expiry_uses_descendant_freshness(self):
        cleanup = (ROOT / 'extensions' / GROUP / 'DownloadCacheCleanup.kt').read_text()
        self.assertIn('DownloadCachePolicy.expiredTree(packageDir, now, age)', cleanup)
        self.assertIn('DownloadCachePolicy.expiredTree(version, now, age)', cleanup)
        self.assertNotIn('DownloadCachePolicy.expired(version.lastModified()', cleanup)
