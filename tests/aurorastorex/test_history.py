# SPDX-License-Identifier: GPL-3.0-or-later
"""Exact P05 replay against pinned upstream and previous group postimages."""
import tempfile
import unittest
from pathlib import Path
from fixture_sources import install_download_preimages
from aurorastorex import apply, ci, delivery, gitstore as g, packager, upstream as u
ROOT = Path(__file__).resolve().parents[2]
GROUP = 'p05-historical-versions'
BASE = 'app/src/main/java/com/aurora/store/'

class History(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp)
            g.run(repo, 'init', '-q', '-b', 'master')
            room = repo / BASE / 'data/room/RoomModule.kt'
            room.parent.mkdir(parents=True)
            room.write_bytes((ROOT / 'tests/aurorastorex/fixtures/RoomModule.kt').read_bytes())
            for name in ('settings.gradle.kts', 'app/build.gradle.kts'):
                (repo / name).write_bytes((ROOT / 'tests/aurorastorex/fixtures' / name.replace('/', '.')).read_bytes())
            install_download_preimages(repo)
            g.run(repo, 'add', '.')
            g.run(repo, '-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.invalid', 'commit', '-qm', 'base')
            base = g.out(repo, 'rev-parse', 'HEAD'); tree = g.commit_tree(repo, base)
            files = packager.collect(ROOT)
            files[delivery.LOCK_PATH] = delivery.encode(dict(schema=u.SCHEMA, repository='AuroraOSS/AuroraStore', url=u.URL, ref=u.REF, object_format='sha1', commit=base, tree=tree))
            plan = delivery.plan(repo, base, files)
            with g.isolated(repo) as (store, index):
                head = delivery.construct(store, plan, files, index)
                cat = apply.read_catalog(store, head)
                cls.group = next(group for group in cat['manifest']['groups'] if group['id'] == GROUP)
                cls.sources = {}; cls.seen = set()
                for _, selection in ci.selections(cat).items():
                    active = GROUP in selection
                    result = apply.replay(store, index, cat, tree, selection)
                    entries = g.entries(store, result['tree'])
                    cls.seen.add(active)
                    for patch in cls.group['patches']:
                        for path, change in patch['changes'].items():
                            if not active and not set(cls.group['requires']).issubset(selection):
                                continue
                            expected = change['after' if active else 'before']['blob']
                            assert entries[path]['blob'] == expected, path
                            if active: cls.sources[Path(path).name] = g.object_bytes(store, 'blob', expected).decode()
                    for ext in cls.group['extensions']:
                        if active: assert entries[ext['destination']]['blob'] == ext['after']['blob']
                        else: assert ext['destination'] not in entries

    def test_profile_isolation_and_exact_replay(self):
        self.assertEqual(self.seen, {True, False})
        self.assertIn('p04-installation-lifecycle', self.group['requires'])

    def test_version_input_and_metadata(self):
        s = self.sources['ManualDownloadScreen.kt']
        self.assertIn('HistoricalVersionPolicy.parse(versionCode.text)', s)
        self.assertIn('selectedApp.copy(versionCode = versionCode, fileList = emptyList(),', s)
        self.assertIn('HistoricalMetadataPolicy.REQUEST_OFFER', s)
        self.assertNotIn('lib.copy(versionCode = versionCode)', s)
        self.assertNotIn('versionCode.text.toLong()', s)
        self.assertNotIn('Request.LIBRARY_METADATA_REQUIRED', s)
        self.assertNotIn('filterNot(Char::isWhitespace)', s)

    def test_managed_backends_recheck_before_submission(self):
        s = self.sources['ManagedSessionInstaller.kt']
        self.assertIn('if (target == download.packageName) InstalledVersionGuard.requireAllowed(context, proof)', s)
        self.assertLess(s.index('InstalledVersionGuard.requireAllowed(context, proof)', s.index('private suspend fun stageParent')), s.index('ledger.advance(record, Phase.COMMITTING)'))
        e = self.sources['ManagedExternalInstaller.kt'].split('private suspend fun stageParent', 1)[1]
        self.assertLess(e.index('InstalledVersionGuard.requireAllowed(context, proof)'), e.index('ledger.advanceExternal(initial, Phase.SUBMITTED)'))

    def test_guard_does_not_hide_query_errors(self):
        s = (ROOT / 'extensions' / GROUP / 'InstalledVersionGuard.kt').read_text()
        self.assertIn('catch (_: PackageManager.NameNotFoundException)', s)
        self.assertNotIn('runCatching', s)
        self.assertIn('apkContentsSigners', s)
        self.assertIn('proof.signerSha256', s)
        self.assertIn('HistoricalVersionPolicy.allowed(admission)', s)

    def test_exact_resolution_and_consent_wiring(self):
        worker = self.sources['DownloadWorker.kt']
        self.assertIn('HistoricalMetadataResolver.resolve(deliveryClient, download.packageName, download.versionCode)', worker)
        self.assertIn('if (download.offerType != HistoricalMetadataPolicy.REQUEST_OFFER) download = download.copy', worker)
        self.assertIn('sharedLibs = resolved.libraries', worker)
        self.assertLess(worker.index('InstalledVersionGuard.isDowngradeCandidate'), worker.index('managedSession.install(download)'))
        helper = self.sources['DownloadHelper.kt']
        self.assertIn('downgradeConsent.approve(challenge, actual', helper)
        self.assertIn('val actual = downgradeTarget', helper)
        self.assertIn('DownloadLease.acquire(context.noBackupFilesDir, target.packageName)', helper)
        self.assertNotIn('downgradeConsent.consume(', helper)
        activity = self.sources['InstallActivity.kt']
        self.assertLess(activity.index('.setPositiveButton(R.string.aurx_downgrade_approve)'), activity.index('downloadHelper.confirmDowngrade(challenge)'))
        self.assertIn('downloadHelper.revokeDowngrade(challenge)', activity)

    def test_downgrade_dispatch_requires_consumed_consent_and_durable_owner(self):
        e = self.sources['ManagedExternalInstaller.kt']
        lane = e.split('internal suspend fun installDowngrade', 1)[1].split('private suspend fun submit', 1)[0]
        self.assertIn('ledger.beginExternal(download, backend, fingerprint', lane)
        self.assertLess(lane.index('ledger.advanceExternal(initial, Phase.SUBMITTED)'), lane.index('consent.consume(target, submitted.nonce'))
        self.assertLess(lane.index('consent.consume(target, submitted.nonce'), lane.index('ledger.recordOperation(submitted, step, session)'))
        self.assertIn('receipt.operationNonce == submitted.nonce', lane)
        self.assertIn('beforeCommit = {', lane)
        self.assertIn('downgrade = true', lane)
        self.assertIn('proofs.installedMatches', e)
        helper = self.sources['DownloadHelper.kt']
        self.assertEqual(helper.count('managedExternal.installDowngrade('), 1)
        self.assertIn('if (!downgradeConsent.approve(challenge, actual', helper)
        self.assertIn('InstalledVersionGuard.isDowngradeCandidate(context, packageName, existing.versionCode)) return@withContext false', helper)
        policy = self.sources['PrivilegedInstallPolicy.kt']
        self.assertLess(policy.index('beforeCommit()'), policy.index('commitStarted = true'))
        self.assertIn('if (downgrade) listOf("-d") else emptyList()', policy)
        resolver = (ROOT / 'extensions' / GROUP / 'HistoricalMetadataResolver.kt').read_text()
        self.assertIn('client.apps.fdfeDetails(packageName)', resolver)
        self.assertIn('validate(alternate, packageName, version, leaf)', resolver)
        self.assertIn('val session = noAuthPlaySessions.session()', self.sources['DownloadWorker.kt'])
        self.assertIn('PlayClient(httpEngine, PlaySessions { session }, AndroidLogger)', self.sources['DownloadWorker.kt'])

    def test_lineage_and_simplified_downgrade(self):
        verifier = self.sources['ApkSetVerifier.kt']
        self.assertIn('ApkSignatureBackend.evidence(file, api, targetSdk)', verifier)
        self.assertIn('evidence.distinct().size != 1', verifier)
        self.assertIn('portable == nativeSigners(file, targetSdk)', verifier)
        backend = self.sources['ApkSignatureBackend.kt']
        self.assertLess(backend.index('require(result.isVerified)'), backend.index('result.signingCertificateLineage'))
        self.assertIn('getSubLineage(certificates.single())', backend)
        self.assertIn('capabilities.hasInstalledData(), capabilities.hasRollback()', backend)
        guard = (ROOT / 'extensions' / GROUP / 'InstalledVersionGuard.kt').read_text()
        self.assertIn('ApkSetVerifier(context).verify', guard)
        self.assertIn('require(expected == null || expected == baseline)', guard)
        self.assertIn('info.sharedUserId == null', guard)
        lane = self.sources['ManagedExternalInstaller.kt'].split('internal suspend fun installDowngrade',1)[1].split('private suspend fun submit',1)[0]
        self.assertIn('beforeCommit = {\n                        recheck()', lane)
        self.assertNotIn('DowngradeRecoveryCheckpoint', lane)
        self.assertNotIn('acknowledge.isChecked', self.sources['InstallActivity.kt'])
        self.assertFalse((ROOT / 'extensions' / GROUP / 'RecoveryApkArchive.kt').exists())
