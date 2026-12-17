# SPDX-License-Identifier: GPL-3.0-or-later
"""Committed M04 payload admission and fixture tests. JVM/Android run separately."""
from pathlib import Path
import tempfile
import unittest
import zipfile
from fixture_sources import install_download_preimages
from aurorastorex import apply, ci, delivery, gitstore as g, manifest as m, packager, upstream as u

ROOT = Path(__file__).resolve().parents[2]
PAYLOAD = ROOT/'extensions/p02-apk-verification'
GROUP = 'p02-apk-verification'
ROOM = 'app/src/main/java/com/aurora/store/data/room/RoomModule.kt'

class VerificationCatalog(unittest.TestCase):
    def test_exact_fixture_inventory(self):
        catalog,order=m.validate((ROOT/'config/aurorastorex/patches.json').read_bytes())
        group=next(g for g in catalog['groups'] if g['id']==GROUP)
        self.assertEqual(group['state'],'active')
        self.assertEqual(group['requires'],['p00-identity-integration'])
        self.assertEqual(len(group['patches']),1)
        self.assertEqual(set(group['patches'][0]['changes']),{'app/build.gradle.kts','settings.gradle.kts'})
        self.assertEqual({e['file'] for e in group['extensions']},{p.relative_to(ROOT).as_posix() for p in PAYLOAD.iterdir()})
        for e in group['extensions']:
            data=(ROOT/e['file']).read_bytes(); apply.authenticate(e,data)
        for p in PAYLOAD.glob('*.apk'):
            with zipfile.ZipFile(p) as z:
                self.assertEqual(z.testzip(),None)
                self.assertEqual(len(z.namelist()),len(set(z.namelist())))
                self.assertTrue(z.read('AndroidManifest.xml').startswith(b'\x03\x00\x08\x00'))
                if p.name!='fixture-unsigned.apk':
                    self.assertIn('META-INF/FIXTURE.RSA',z.namelist())
                else:
                    self.assertFalse(any(n.startswith('META-INF/') for n in z.namelist()))

    def test_real_profile_replay_and_binary_assets(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo=Path(tmp);g.run(repo,'init','-q','-b','master')
            room=repo/ROOM;room.parent.mkdir(parents=True)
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
                ci.audit_catalog(store,head,cat)
                matrix=ci.instrumentation_matrix(store,head,ci.route(store,head,force=True))['include']
                for row in matrix:
                    expected=ci.instrumentation_images(ci.read_policy(store,head),ci.selections(cat)[row['selection']])
                    self.assertIn(row['image'],expected)
                    self.assertEqual(bool(row['test_class']),row['image']!=ci.read_policy(store,head)['emulator'])
                self.assertEqual({r['image'] for r in matrix if r['selection']=='all'},set(ci.VERIFIER_COMPAT_IMAGES)|{ci.read_policy(store,head)['emulator']})
                checked=0
                for name,selection in ci.selections(cat).items():
                    result=apply.replay(store,index,cat,tree,selection)
                    entries=g.entries(store,result['tree'])
                    gradle=g.object_bytes(store,'blob',entries['app/build.gradle.kts']['blob'])
                    settings=g.object_bytes(store,'blob',entries['settings.gradle.kts']['blob'])
                    self.assertEqual(b'com.github.MuntashirAkon:apksig-android:4.4.0' in gradle,GROUP in selection)
                    self.assertEqual(b'includeModule("com.github.MuntashirAkon", "apksig-android")' in settings,GROUP in selection)
                    for e in next(g for g in cat['manifest']['groups'] if g['id']==GROUP)['extensions']:
                        if GROUP in selection:
                            expected = e['after']['blob']
                            for later in cat['manifest']['groups']:
                                if later['id'] in selection and later['id'] != GROUP:
                                    for patch in later['patches']:
                                        if e['destination'] in patch['changes']:
                                            change = patch['changes'][e['destination']]
                                            self.assertEqual(change['before']['blob'], expected)
                                            expected = change['after']['blob']
                            self.assertEqual(entries[e['destination']]['blob'],expected);checked+=1
                        else: self.assertNotIn(e['destination'],entries)
                self.assertGreater(checked,0)

    def test_tampered_binary_fixture_refused(self):
        files=packager.collect(ROOT)
        name=next(p for p in files if p.endswith('fixture-config.apk'))
        files[name]=files[name][:-1]+bytes([files[name][-1]^1])
        with self.assertRaises(m.Refused): delivery.validate_files(files)

    def test_compatibility_evidence_must_contain_every_real_test(self):
        import xml.etree.ElementTree as ET
        with tempfile.TemporaryDirectory() as tmp:
            p=Path(tmp)/'TEST-verifier.xml'
            root=ET.Element('testsuite')
            for name in sorted(ci.VERIFIER_TESTS):
                ET.SubElement(root,'testcase',name=name,classname=ci.VERIFIER_TEST_CLASS)
            ET.ElementTree(root).write(p)
            ci.require_verifier_tests([p],only=True)
            root.remove(root[0]); ET.ElementTree(root).write(p)
            with self.assertRaises(m.Refused): ci.require_verifier_tests([p],only=True)

    def test_old_device_results_bind_requested_api(self):
        import json
        with tempfile.TemporaryDirectory() as tmp:
            p=Path(tmp)/'device.json'; policy={'emulator':'system-images;android-36;google_apis;x86_64'}
            device=dict(serial='emulator-5554',api=23,abi='x86_64',qemu='1')
            p.write_text(json.dumps(device))
            self.assertEqual(ci.read_device(p,policy,ci.VERIFIER_COMPAT_IMAGES[0]),device)
            with self.assertRaises(m.Refused): ci.read_device(p,policy)
            self.assertEqual(ci.instrumentation_images(policy,[]),(policy['emulator'],))

    def test_runtime_backend_is_mandatory_without_legacy_metadata_fallback(self):
        source=(PAYLOAD/'ApkSetVerifier.kt').read_text(); backend=(PAYLOAD/'ApkSignatureBackend.kt').read_text()
        self.assertIn('ApkSignatureBackend.verify(file, api, targetSdk)',source)
        self.assertIn('require(portable == nativeSigners(file, targetSdk))',source)
        self.assertIn('if (api < ApkSignatureBackend.MIN_API)',source)
        self.assertIn('.setMinCheckedPlatformVersion(api)',backend)
        self.assertIn('.setMaxCheckedPlatformVersion(api)',backend)
        self.assertIn('require(result.isVerified)',backend)
        self.assertIn('result.isVerifiedUsingV31Scheme',backend)
        self.assertNotIn('if (Build.VERSION.SDK_INT < 36)',(PAYLOAD/'ApkSetVerifierTest.kt').read_text())
