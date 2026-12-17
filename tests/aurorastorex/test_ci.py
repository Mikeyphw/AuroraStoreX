# SPDX-License-Identifier: GPL-3.0-or-later
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import test_stack as stack
from aurorastorex import apply, ci, compatibility, delivery, export, gitstore as g, manifest as m, packager, profiles, upstream as u

ROOT=Path(__file__).resolve().parents[2]
POLICY=(ROOT/ci.POLICY).read_bytes()

class CIRouting(unittest.TestCase):
    def setUp(self):
        stack.Stack.setUp(self)
        self.put('app/build.gradle.kts',b'plugins {}\n')
        self.put('.gitignore',b'*.hidden\n')
        self.base=self.commit('fixture Android build module')
        self.tree=g.commit_tree(self.repo,self.base)
        self.lock.update(commit=self.base,tree=self.tree)

    def lane_outputs(self,dest,lane='android',xml=None):
        outputs=[]
        for name in ('vanilla/debug/app-vanilla-debug.apk','androidTest/vanilla/debug/app-vanilla-debug-androidTest.apk'):
            p=dest/'app/build/outputs/apk'/name; p.parent.mkdir(parents=True,exist_ok=True); p.write_bytes(b'fixture bytes, not an Android APK'); outputs.append(p)
        root=dest/('app/build/test-results/testVanillaDebugUnitTest' if lane=='android' else 'app/build/outputs/androidTest-results/connected')
        root.mkdir(parents=True,exist_ok=True); report=root/'TEST-fixture.xml'; report.write_text(xml or '<testsuite tests="1" failures="0" errors="0" skipped="0"><testcase name="fixture"/></testsuite>')
        return outputs,report
    git=stack.Stack.git
    put=stack.Stack.put
    commit=stack.Stack.commit
    checkout=stack.Stack.checkout
    patch=stack.Stack.patch
    catalog=stack.Stack.catalog
    one=stack.Stack.one
    two=stack.Stack.two

    def signatures(self,output):
        output.parent.mkdir(parents=True,exist_ok=True); result=[]
        for name in ('app-signature.txt','test-signature.txt'):
            p=output.parent/name; p.write_text('Signer #1 certificate SHA-256 digest: '+'a'*64+'\n'); result.append(p)
        return result

    def policy(self):
        self.put(ci.POLICY,POLICY)
        return self.commit('ci policy')

    def initial(self):
        self.catalog([stack.group(stack.A)],{})
        return self.policy()

    def test_initial_matrix_deduplicates_pristine(self):
        cat=self.initial(); p=ci.route(self.repo,cat,self.base)
        self.assertTrue(p['needs_android']); self.assertEqual([x['selection'] for x in p['matrix']['include']],['all'])
        self.assertEqual(p['reason'],'initial-catalog')

    def test_documentation_only_does_not_claim_android_run(self):
        base=self.initial(); self.put('docs/aurorastorex/example.md',b'notes\n'); cat=self.commit('docs')
        p=ci.route(self.repo,cat,base); self.assertFalse(p['needs_android']); self.assertEqual(p['reason'],'documentation-or-no-change')
        self.assertTrue(ci.route(self.repo,cat,base,force=True)['needs_android'])

    def test_dependency_only_change_routes_all(self):
        self.two(); base=self.policy()
        self.checkout(self.base); self.put('gradle/libs.versions.toml',b'[versions]\njava = "21"\n'); upstream=self.commit('upstream dependencies only')
        new_lock=dict(self.lock,commit=upstream,tree=g.commit_tree(self.repo,upstream))
        self.checkout(base); self.git('merge','--no-ff','--no-commit',upstream); self.put(apply.ROOT+'upstream.lock.json',stack.encode(new_lock)); cat=self.commit('reviewed dependency-only lock update')
        p=ci.route(self.repo,cat,base)
        self.assertTrue(p['needs_android']); self.assertEqual(len(p['matrix']['include']),3)
        self.assertEqual(p['reason'],'global-or-unknown-change')

    def test_owned_payload_routes_dependent_profiles(self):
        cat,first,second=self.two(); base=self.policy()
        self.checkout(second); self.put(stack.X,b'changed dependent\n'); new=self.commit('hotfix')
        q,data=self.patch(stack.B,first,new,[stack.X]); self.checkout(base)
        v=json.loads((self.repo/(apply.ROOT+'patches.json')).read_bytes())
        next(x for x in v['groups'] if x['id']==stack.B)['patches']=[q]
        self.put(apply.ROOT+'patches.json',stack.encode(v)); self.put(q['file'],data); head=self.commit('new payload')
        p=ci.route(self.repo,head,base)
        self.assertEqual(p['impacted'],[stack.B]); self.assertEqual([x['selection'] for x in p['matrix']['include']],['all'])

    def test_direct_application_drift_refused(self):
        base=self.initial(); self.put(stack.X,b'not represented by any patch\n'); cat=self.commit('bypass patch stack')
        with self.assertRaisesRegex(m.Refused,'Direct upstream-owned catalog drift'): ci.route(self.repo,cat,base)
        with self.assertRaises(m.Refused): ci.prepare(self.repo,cat,'all',self.root/'invalid')

    def test_upstream_catalog_infrastructure_collision(self):
        cat=self.initial(); self.checkout(self.base); self.put(ci.POLICY,b'upstream owns this path\n'); future=self.commit('collision'); self.git('update-ref','refs/heads/prospective-fixture',future)
        fetch=compatibility.fetch_revision
        with patch.object(compatibility,'fetch_revision',side_effect=lambda repo,url,ref,expected=None:fetch(repo,str(self.repo),'refs/heads/prospective-fixture',expected)):
            r=ci.review(self.repo,cat)
            with self.assertRaisesRegex(m.Refused,'Prospective catalog infrastructure collision'):
                ci.prepare(self.repo,cat,'all',self.root/'collision',future)
        self.assertFalse(r['compatible']); self.assertEqual(r['catalog_collisions'][0]['catalog'],ci.POLICY)

    def test_unknown_base_full_matrix(self):
        cat=self.initial(); self.assertTrue(ci.route(self.repo,cat,'a'*40)['needs_android'])

    def test_policy_working_tree_not_authority(self):
        cat=self.initial(); self.put(ci.POLICY,b'bad'); self.assertEqual(ci.read_policy(self.repo,cat)['java'],21)

    def test_bad_policy_refused(self):
        self.initial(); value=json.loads(POLICY); value['platform']='android-37;danger'; self.put(ci.POLICY,stack.encode(value)); cat=self.commit('bad')
        with self.assertRaises(m.Refused): ci.route(self.repo,cat)

    def test_prepare_and_seal_real_checkout(self):
        self.two(); cat=self.policy(); dest=self.root/'generated'
        src=ci.prepare(self.repo,cat,'minimal',dest)
        self.assertEqual((dest/stack.X).read_bytes(),b'first\n')
        self.assertEqual(g.out(dest,'log','-1','--format=%ct'),g.out(self.repo,'show','-s','--format=%ct',self.base))
        self.assertTrue(ci.verify_source(self.repo,cat,dest,src))
        apks,xml=self.lane_outputs(dest); apk=apks[0]
        output=self.root/'result.json'; result=ci.seal(dest,src,'android',output,reports=[xml],artifacts=apks,run_id='42',run_attempt='1',signatures=self.signatures(output))
        self.assertEqual(result['tests']['tests'],1); self.assertEqual(result['artifacts'][apk.name]['sha256'],ci.sha256(apk)); self.assertFalse(result['release_qualified'])
        tampered=dict(src,selected=[])
        with self.assertRaises(m.Refused): ci.verify_source(self.repo,cat,dest,tampered)
        (dest/stack.X).write_bytes(b'tampered\n')
        with self.assertRaises(m.Refused): ci.seal(dest,src,'android',output,reports=[xml],artifacts=apks)

    def test_release_planned_refuses(self):
        cat=self.initial()
        with self.assertRaisesRegex(m.Refused,'active release group'):
            ci.prepare(self.repo,cat,'all',self.root/'release',release=True)

    def test_release_qualified_group_admission(self):
        q='p12-qualification'; r='p13-release'
        self.put(stack.X,b'qualified\n'); first=self.commit('qualification'); p,data=self.patch(q,self.base,first,[stack.X])
        self.put('updates.json',b'{}\n'); second=self.commit('release metadata'); pp,dd=self.patch(r,first,second,['updates.json'])
        self.catalog([stack.group(q,patches=[p]),stack.group(r,[q],[pp])],{p['file']:data,pp['file']:dd})
        cat=self.policy(); dest=self.root/'release'; source=ci.prepare(self.repo,cat,'all',dest,release=True)
        self.assertEqual(source['selected'],[q,r]); self.assertEqual((dest/'updates.json').read_bytes(),b'{}\n')
        self.assertTrue(ci.verify_source(self.repo,cat,dest,source))

    def test_hosted_skip_cannot_seal_success(self):
        cat=self.initial(); dest=self.root/'generated'; src=ci.prepare(self.repo,cat,'all',dest)
        apks,xml=self.lane_outputs(dest,'instrumentation','<testsuite tests="2" skipped="1"><testcase name="ok"/><testcase name="skipped"><skipped/></testcase></testsuite>')
        with self.assertRaisesRegex(m.Refused,'skips require explicit review'):
            ci.seal(dest,src,'instrumentation',self.root/'result.json',reports=[xml],artifacts=apks)

    def test_unreviewed_schema_refused(self):
        cat=self.initial(); dest=self.root/'generated'; src=ci.prepare(self.repo,cat,'all',dest)
        p=dest/'app/schemas/new.json'; p.parent.mkdir(); p.write_text('{}')
        with self.assertRaisesRegex(m.Refused,'Room schema'): ci.seal(dest,src,'release',self.root/'result.json')

    def test_prospective_real_fetch_and_prepare(self):
        self.two(); cat=self.policy(); self.checkout(self.base); self.put('gradle.properties',b'new=true\n'); prospective=self.commit('new upstream')
        self.git('update-ref','refs/heads/prospective-fixture',prospective)
        # Official transport URL is a fixture; fetch and replay are actual Git.
        fetch=compatibility.fetch_revision
        with patch.object(compatibility,'fetch_revision',side_effect=lambda repo,url,ref,expected=None:fetch(repo,str(self.repo),'refs/heads/prospective-fixture',expected)):
            review=ci.review(self.repo,cat)
            self.assertTrue(review['compatible']); self.assertTrue(review['changed']); self.assertEqual(review['prospective'],prospective)
            dest=self.root/'prospective'; src=ci.prepare(self.repo,cat,'all',dest,prospective)
            self.assertEqual((dest/'gradle.properties').read_bytes(),b'new=true\n'); self.assertEqual((dest/stack.X).read_bytes(),b'second\n'); self.assertTrue(ci.verify_source(self.repo,cat,dest,src))
            with self.assertRaises(m.Refused): ci.prepare(self.repo,cat,'all',self.root/'bad','a'*40)
        self.assertEqual(apply.read_catalog(self.repo,cat)['lock']['commit'],self.base)

    def test_repaired_invalid_catalog_routes_full(self):
        self.initial(); self.put(ci.POLICY,b'{}'); broken=self.commit('broken predecessor')
        self.put(ci.POLICY,POLICY); fixed=self.commit('repair')
        self.assertEqual(ci.route(self.repo,fixed,broken)['reason'],'invalid-previous-catalog')
        self.assertTrue(ci.route(self.repo,fixed,broken)['needs_android'])
        with self.assertRaises(m.Refused): ci.route(self.repo,broken,fixed)

    def test_build_drift_even_with_assume_unchanged(self):
        cat=self.initial(); dest=self.root/'generated'; src=ci.prepare(self.repo,cat,'all',dest)
        g.run(dest,'update-index','--assume-unchanged',stack.X)
        (dest/stack.X).write_bytes(b'modified but hidden from diff\n')
        self.assertEqual(g.run(dest,'diff','--quiet','HEAD','--',check=False).returncode,0)
        with self.assertRaisesRegex(m.Refused,'Build modified tracked source'): ci.verify_built_checkout(dest,src)

    def test_build_rejects_ignored_input(self):
        cat=self.initial(); dest=self.root/'generated'; src=ci.prepare(self.repo,cat,'all',dest)
        (dest/'settings.hidden').write_text('hidden build input')
        self.assertEqual(g.out(dest,'ls-files','--others','--exclude-standard'),'')
        with self.assertRaisesRegex(m.Refused,'Unreviewed generated source input'): ci.verify_built_checkout(dest,src)

    def test_seal_exact_lane_inventory_and_portable_receipt(self):
        cat=self.initial(); dest=self.root/'generated'; src=ci.prepare(self.repo,cat,'all',dest); apks,xml=self.lane_outputs(dest)
        result=self.root/'evidence/result.json'; args=dict(reports=[xml],artifacts=apks,run_id='42',run_attempt='1',signatures=self.signatures(result))
        with self.assertRaisesRegex(m.Refused,'APK inventory'): ci.seal(dest,src,'android',result,**dict(args,artifacts=apks[:1]))
        extra=xml.with_name('TEST-extra.xml'); extra.write_bytes(xml.read_bytes())
        with self.assertRaisesRegex(m.Refused,'test report inventory'): ci.seal(dest,src,'android',result,**args)
        extra.unlink()
        r=ci.seal(dest,src,'android',result,**args)
        self.assertEqual(set(r['artifacts']),{p.name for p in apks})
        for name,pin in {**r['artifacts'],**r['test_reports']}.items():
            self.assertEqual(pin['sha256'],ci.sha256(result.parent/name))
        self.assertFalse(result.parent.joinpath('source.json').exists())
        self.assertTrue(all(not Path(name).is_absolute() for name in r['test_reports']))

    def test_instrumentation_device_identity_and_artifacts(self):
        cat=self.initial(); dest=self.root/'generated'; src=ci.prepare(self.repo,cat,'all',dest); apks,xml=self.lane_outputs(dest,'instrumentation')
        out=self.root/'evidence/result.json'; device=self.root/'device.json'; data=dict(serial='emulator-5554',api=36,abi='x86_64',qemu='1')
        args=dict(reports=[xml],artifacts=apks,run_id='42',run_attempt='1',signatures=self.signatures(out))
        with self.assertRaisesRegex(m.Refused,'Missing emulator'): ci.seal(dest,src,'instrumentation',out,**args)
        for change in (dict(serial='physical'),dict(api=35),dict(qemu='0'),dict(abi='arm64-v8a')):
            device.write_bytes(stack.encode(dict(data,**change)))
            with self.assertRaisesRegex(m.Refused,'emulator identity'): ci.seal(dest,src,'instrumentation',out,device=device,**args)
        device.write_bytes(stack.encode(data))
        r=ci.seal(dest,src,'instrumentation',out,device=device,**args)
        self.assertEqual(r['device'],data); self.assertFalse(r['physical_device_qualified'])
        self.assertEqual(len(r['artifacts']),2)
        self.assertEqual(r['signatures']['app-signature.txt']['certificates'],['a'*64])

    def test_missing_or_invalid_signature_evidence(self):
        cat=self.initial(); dest=self.root/'generated'; src=ci.prepare(self.repo,cat,'all',dest); apks,xml=self.lane_outputs(dest)
        out=self.root/'evidence/result.json'; args=dict(reports=[xml],artifacts=apks,run_id='42',run_attempt='1')
        with self.assertRaisesRegex(m.Refused,'Missing APK signature'): ci.seal(dest,src,'android',out,**args)
        paths=self.signatures(out); paths[0].write_text('unverified signature')
        with self.assertRaisesRegex(m.Refused,'fingerprint'): ci.seal(dest,src,'android',out,signatures=paths,**args)
        self.assertFalse(out.exists())
        paths=self.signatures(out); receipt=ci.seal(dest,src,'android',out,signatures=paths,**args)
        self.assertEqual(receipt['signatures']['test-signature.txt']['sha256'],ci.sha256(paths[1]))
        with self.assertRaisesRegex(m.Refused,'Existing CI receipt'): ci.seal(dest,src,'android',out,signatures=paths,**args)

    def test_seal_wrong_run_identity(self):
        cat=self.initial(); dest=self.root/'generated'; src=ci.prepare(self.repo,cat,'all',dest); apks,xml=self.lane_outputs(dest)
        with self.assertRaisesRegex(m.Refused,'run identity'): ci.seal(dest,src,'android',self.root/'result.json',reports=[xml],artifacts=apks)

class Evidence(unittest.TestCase):
    def test_reject_empty_failure_skipped_and_forged_count(self):
        with tempfile.TemporaryDirectory() as tmp:
            p=Path(tmp)/'result.xml'
            for data in ('<testsuite/>','<testsuite><testcase name="x"><failure/></testcase></testsuite>','<testsuite><testcase name="x"><skipped/></testcase></testsuite>','<testsuite tests="99"><testcase name="x"/></testsuite>','<testsuites errors="1"><testsuite><testcase name="x"/></testsuite></testsuites>'):
                p.write_text(data)
                with self.assertRaises(m.Refused): ci.report_counts([p])
    def test_report_real_case_count(self):
        with tempfile.TemporaryDirectory() as tmp:
            p=Path(tmp)/'result.xml'; p.write_text('<testsuites><testsuite tests="2" skipped="1"><testcase name="x"/><testcase name="y"><skipped/></testcase></testsuite></testsuites>')
            self.assertEqual(ci.report_counts([p]),dict(tests=2,skipped=1,failures=0,errors=0))
    def test_junit_root_aggregates_and_nested_cases(self):
        with tempfile.TemporaryDirectory() as tmp:
            p=Path(tmp)/'TEST-x.xml'
            p.write_text('<testsuites tests="1"><testsuite tests="1"><testcase name="ok"/></testsuite></testsuites>')
            self.assertEqual(ci.report_counts([p])['tests'],1)
            for bad in ('<testsuites tests="2"><testsuite><testcase name="ok"/></testsuite></testsuites>',
                        '<bogus><testsuite><testcase name="ok"/></testsuite></bogus>',
                        '<testsuite><testcase name="ok"/><testsuite><testcase name="extra"/></testsuite></testsuite>',
                        '<!DOCTYPE testsuite [<!ENTITY x "ok">]><testsuite><testcase name="&x;"/></testsuite>'):
                p.write_text(bad)
                with self.assertRaises(m.Refused): ci.report_counts([p])
            p.write_text('<testsuite><testcase name="ok"/></testsuite>')
            alias=p.parent/'alias.xml'; alias.symlink_to(p)
            with self.assertRaises(m.Refused): ci.report_counts([p,alias])

    def test_release_signing_has_no_repo_write_token(self):
        text=(ROOT/'.github/workflows/aurx-release.yml').read_text()
        sign,publish=text.split('  publish-draft:',1); sign=sign.split('  sign:',1)[1]
        self.assertNotIn('contents: write',sign)
        self.assertIn('contents: write',publish); self.assertNotIn('secrets.',publish)
        self.assertIn('--verify-tag',publish); self.assertIn('--method POST',publish)
        self.assertIn('needs: sign',publish)

    def test_workflows_in_exact_package(self):
        files=packager.collect(ROOT)
        self.assertTrue(delivery.CI_WORKFLOWS<=files.keys())
        for path in delivery.CI_WORKFLOWS:
            content=files[path].decode()
            self.assertIn('permissions:',content); self.assertIn('contents: read',content)
            self.assertNotIn('pull_request_target:',content)
            for target in re.findall(r'uses: ([^\n]+)',content):
                self.assertTrue(target.startswith('./.github/workflows/') or re.fullmatch(r'[^@]+@[0-9a-f]{40}',target),target)
        with self.assertRaises(m.Refused): delivery.allowed_path('.github/workflows/unrelated.yml')
        del files[next(iter(delivery.CI_WORKFLOWS))]
        with self.assertRaisesRegex(m.Refused,'Incomplete M02'): delivery.validate_files(files)
