# SPDX-License-Identifier: GPL-3.0-or-later
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile
from fixture_sources import install_download_preimages
from aurorastorex import delivery as d, packager, discovery, gitstore as g, upstream as u, manifest as m

ROOT=Path(__file__).resolve().parents[2]

class FakeGitHub:
    """Only provider API is a fixture; actual Git transport is real."""
    def __init__(self): self.head=None; self.calls=0; self.fail=False
    def verify(self): pass
    def prs(self): return []
    def reconcile(self,head):
        self.calls+=1
        if self.fail: raise m.Refused('Simulated PR failure')
        self.head=head; return 'https://example.invalid/pr/1'

class Delivery(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory(); self.addCleanup(self.tmp.cleanup); self.root=Path(self.tmp.name)
        self.repo=self.root/'repo'; self.repo.mkdir(); self.git('init','-q','-b','master'); self.git('config','user.name','Fixture'); self.git('config','user.email','test@example.invalid')
        (self.repo/'app').mkdir(); (self.repo/'app/a').write_bytes(b'original\n'); (self.repo/'gradlew').write_text('#!/bin/sh\n'); (self.repo/'gradlew').chmod(0o755); self.git('add','.'); self.git('commit','-qm','base')
        self.base=self.git('rev-parse','HEAD'); self.tree=self.git('rev-parse','HEAD^{tree}')
        self.remote=self.root/'remote.git'; subprocess.run(['git','init','--bare','-q','-b','master',str(self.remote)],check=True); self.git('remote','add','origin',str(self.remote)); self.git('push','-q','origin','master')
        self.files={p:(ROOT/p).read_bytes() for p in ('config/aurorastorex/patches.json','config/aurorastorex/profiles.json')}
        catalog=json.loads(self.files['config/aurorastorex/patches.json'])
        for group in catalog['groups']: group.update(state='planned',patches=[],extensions=[])
        self.files['config/aurorastorex/patches.json']=d.encode(catalog)
        self.files['config/aurorastorex/profiles.json']=d.encode(dict(schema='aurorastorex.profiles.v1',profiles={}))
        self.files[d.LOCK_PATH]=d.encode(dict(schema=u.SCHEMA,repository='AuroraOSS/AuroraStore',url=u.URL,ref=u.REF,object_format='sha1',commit=self.base,tree=self.tree))
        self.files['tools/aurorastorex/example.py']=b'X = 1\n'; self.manifest=d.plan(self.repo,self.base,self.files); self.github=FakeGitHub(); self.tests=0
    def git(self,*a): return g.out(self.repo,*a)
    def qualify_fixture(self,*a): self.tests+=1; return 'PASSED'
    def execute(self,**kw): return d.execute(self.repo,'origin',self.manifest,self.files,github=self.github,tester=self.qualify_fixture,**kw)
    def test_real_publish_and_resume(self):
        (self.repo/'app/a').write_text('dirty\n'); old_index=(self.repo/'.git/index').read_bytes(); result=self.execute(); self.assertEqual(result['status'],'PUBLISHED'); self.assertEqual(result['head'],d.head_id(self.manifest)); self.assertEqual((self.repo/'app/a').read_text(),'dirty\n'); self.assertEqual((self.repo/'.git/index').read_bytes(),old_index); self.assertEqual(self.git('rev-parse','master'),self.base)
        again=self.execute(); self.assertEqual(again['head'],result['head']); self.assertEqual(again['local_status'],'RESUMED'); self.assertEqual(g.out(self.remote,'rev-parse',d.FEATURE),result['head'])
    def test_published_delivery_does_not_repeat_tests(self):
        class Provider(FakeGitHub):
            def prs(self): return [] if self.head is None else [dict(headRefOid=self.head,body=d.BODY,url='https://example.invalid/pr/1')]
        self.github=Provider(); first=self.execute(); second=self.execute()
        self.assertEqual(first['head'],second['head']); self.assertEqual(self.tests,1)
        self.assertEqual(second['tests'],'NOT_RERUN_ALREADY_PUBLISHED')
    def test_local_only_and_resume(self):
        r=self.execute(no_push=True); self.assertEqual(r['status'],'LOCAL_ONLY'); self.assertIsNone(d.ref(self.remote,'refs/heads/'+d.FEATURE)); self.assertEqual(self.execute()['head'],r['head'])
    def test_skip_tests_not_pass(self):
        r=self.execute(skip_tests=True); self.assertEqual(r['tests'],'DEFERRED'); self.assertEqual(self.tests,0)
    def test_test_failure_retains_commit(self):
        def fail(*a): raise m.Refused('test failure')
        with self.assertRaises(m.Refused): d.execute(self.repo,'origin',self.manifest,self.files,github=self.github,tester=fail)
        self.assertEqual(d.ref(self.repo,'refs/heads/'+d.FEATURE),d.head_id(self.manifest)); self.assertIsNone(d.ref(self.remote,'refs/heads/'+d.FEATURE)); self.assertEqual(self.execute()['status'],'PUBLISHED')
    def test_pr_interruption(self):
        self.github.fail=True
        with self.assertRaises(m.Refused): self.execute()
        self.assertEqual(d.ref(self.remote,'refs/heads/'+d.FEATURE),d.head_id(self.manifest)); self.github.fail=False; self.assertEqual(self.execute()['status'],'PUBLISHED')
    def test_dry_run_and_status_no_mutations(self):
        before=self.git('show-ref'); objects=sorted(str(p.relative_to(self.repo/'.git/objects')) for p in (self.repo/'.git/objects').rglob('*') if p.is_file()); self.assertEqual(self.execute(dry_run=True)['status'],'DRY_RUN'); self.assertEqual(self.execute(status=True)['status'],'STATUS'); self.assertEqual(before,self.git('show-ref')); self.assertEqual(objects,sorted(str(p.relative_to(self.repo/'.git/objects')) for p in (self.repo/'.git/objects').rglob('*') if p.is_file()))
    def test_remote_drift(self):
        self.git('commit','--allow-empty','-qm','new upstream'); self.git('push','-q','origin','master')
        with self.assertRaisesRegex(m.Refused,'Remote master drift'): self.execute()
    def test_official_drift_does_not_repin_delivery(self):
        original = u.verify
        def verify(repo, lock, *, check_remote=False):
            result = original(repo, lock)
            if check_remote:
                result.update(remote_checked=True, remote_head='a'*40, remote_matches_lock=False)
            return result
        import contextlib, io
        diagnostics = io.StringIO()
        with patch.object(u, 'verify', side_effect=verify), contextlib.redirect_stderr(diagnostics):
            result = self.execute(check_official=True)
        self.assertEqual(result['status'], 'PUBLISHED')
        self.assertEqual(result['head'], d.head_id(self.manifest))
        self.assertEqual(g.out(self.remote, 'rev-parse', 'custom'), self.base)
        self.assertEqual(g.out(self.remote, 'rev-parse', d.FEATURE+'^{tree}'), self.manifest['tree'])
        notice = json.loads(diagnostics.getvalue())
        self.assertEqual(notice, dict(status='UPSTREAM_UPDATE_AVAILABLE', locked=self.base,
                                     official='a'*40, action='REVIEW_SEPARATELY_NO_REPIN'))
    def test_official_drift_does_not_relax_fork_guard(self):
        self.git('commit','--allow-empty','-qm','fork changed'); self.git('push','-q','origin','master')
        with self.assertRaisesRegex(m.Refused,'Remote master drift'):
            self.execute(check_official=True)
        self.assertIsNone(d.ref(self.remote,'refs/heads/'+d.FEATURE))
    def test_official_lookup_failure_still_refuses(self):
        original = u.verify
        def verify(repo, lock, *, check_remote=False):
            if check_remote: raise m.Refused('Official lookup failed')
            return original(repo, lock)
        with patch.object(u, 'verify', side_effect=verify):
            with self.assertRaisesRegex(m.Refused, 'Official lookup failed'):
                self.execute(check_official=True)
        self.assertIsNone(d.ref(self.remote,'refs/heads/'+d.FEATURE))
    def test_ci24_preserves_previous_local_feature(self):
        self.git('branch',d.PREVIOUS_FEATURE,self.base)
        result=self.execute()
        self.assertEqual(result['status'],'PUBLISHED')
        self.assertEqual(self.git('rev-parse',d.PREVIOUS_FEATURE),self.base)
        self.assertEqual(self.git('rev-parse',d.FEATURE),result['head'])
    def test_ci24_refuses_competing_remote_delivery(self):
        self.git('push','-q','origin',self.base+':refs/heads/'+d.PREVIOUS_FEATURE)
        with self.assertRaisesRegex(m.Refused,'Previous delivery branch is already published'):
            self.execute()
        self.assertIsNone(d.ref(self.remote,'refs/heads/'+d.FEATURE))
        self.assertEqual(self.tests,0)
    def test_remote_feature_divergence(self):
        self.git('push','-q','origin',self.base+':refs/heads/'+d.FEATURE)
        with self.assertRaisesRegex(m.Refused,'Remote feature divergence'): self.execute()
    def test_local_feature_divergence(self):
        self.git('branch',d.FEATURE,self.base)
        with self.assertRaisesRegex(m.Refused,'local feature branch divergence'): self.execute()
    def test_already_merged(self):
        r=self.execute(); self.git('push','-q','origin',r['head']+':refs/heads/custom'); self.assertEqual(self.execute()['status'],'MERGED')
    def test_tamper_and_postimage(self):
        files=dict(self.files); files['tools/aurorastorex/example.py']=b'X = 2\n'
        with self.assertRaises(m.Refused): d.execute(self.repo,'origin',self.manifest,files)
        bad=dict(self.manifest,tree='a'*40)
        with self.assertRaises(m.Refused): d.execute(self.repo,'origin',bad,self.files)
    def test_linked_worktree_preservation(self):
        self.execute(no_push=True); work=self.root/'linked'; self.git('worktree','add','-q',str(work),d.FEATURE); (work/'app/a').write_text('do not change'); self.assertEqual(self.execute()['status'],'PUBLISHED'); self.assertEqual((work/'app/a').read_text(),'do not change'); self.assertTrue(any(x.get('branch')=='refs/heads/'+d.FEATURE for x in d.worktrees(self.repo)))
    def test_independent_tree_hash_with_symlink(self):
        (self.repo/'link').symlink_to('app/a'); self.git('add','link'); tree=self.git('write-tree'); self.assertEqual(d.tree_id(g.entries(self.repo,tree)),tree)
    def test_canonical_remote(self):
        for url in ['https://github.com/Mikeyphw/AuroraStoreX.git','git@github.com:Mikeyphw/AuroraStoreX.git','ssh://git@github.com/Mikeyphw/AuroraStoreX','https://github.com/Mikeyphw/AuroraStoreX/']:
            self.assertEqual(d.canonical(url),d.REPOSITORY.lower())
        self.assertIsNone(d.canonical('https://github.com.evil/Mikeyphw/AuroraStoreX'))
    def test_provider_root_plan_matches_real_git(self):
        proof=dict(ref=self.base,tree=self.tree,entries=[])
        for row in g.run(self.repo,'ls-tree','-z',self.tree).split(b'\0'):
            if not row: continue
            info,name=row.split(b'\t'); mode,kind,oid=info.decode().split()
            proof['entries'].append(dict(mode=mode,id=oid,name=name.decode()))
        self.assertEqual(d.plan_from_root(proof,self.files),self.manifest)
        proof['entries'].pop()
        with self.assertRaises(m.Refused): d.plan_from_root(proof,self.files)
    def test_remote_identity_resolution(self):
        self.git('remote','set-url','origin','git@github.com:Mikeyphw/AuroraStoreX.git')
        self.assertEqual(d.discover(self.repo),(self.repo.resolve(),'origin'))
        self.git('remote','set-url','--push','origin','git@github.com:someone/other.git')
        with self.assertRaises(m.Refused): d.discover(self.repo)
    def test_real_staged_test_harness(self):
        # Exercise the exact staged subprocess including a nested Python import,
        # without recursively executing the full delivery suite.
        files=dict(self.files)
        files['tools/aurorastorex/__init__.py']=b'VALUE = 42\n'
        files['tests/aurorastorex/test_nested.py']=b'import unittest,subprocess,sys\nclass Nested(unittest.TestCase):\n def test_import(self):\n  subprocess.run([sys.executable,"-B","-c","import aurorastorex; assert aurorastorex.VALUE == 42"],check=True)\n'
        manifest=d.plan(self.repo,self.base,files)
        r=d.local_commit(self.repo,manifest,files)
        self.assertEqual(d.test_payload(self.repo,manifest,r['head'],full=True),'PASSED')
    def test_sha_discovery_renamed_and_refusal(self):
        home=self.root/'home'; download=home/'Downloads'; download.mkdir(parents=True)
        executable=download/'renamed (2)'; code=b'import sys; print("VERIFIED RUN",*sys.argv[1:])\n'
        with zipfile.ZipFile(executable,'w') as z: z.writestr('__main__.py',code)
        data=executable.read_bytes(); (download/'wrong').write_bytes(b'x'*len(data)); env=dict(os.environ,HOME=str(home))
        command=discovery.command(d.sha(data),len(data),['--inspect'])
        run=subprocess.run(['bash','-c',command],env=env,capture_output=True)
        self.assertEqual(run.returncode,0,run.stderr.decode()); self.assertIn(b'VERIFIED RUN --inspect',run.stdout)
        executable.unlink(); run=subprocess.run(['bash','-c',command],env=env,capture_output=True)
        self.assertNotEqual(run.returncode,0); self.assertIn(b'no matching SHA-256',run.stderr)
    def test_packaged_bootstrap_and_tamper(self):
        # Real package payload requires the authenticated upstream RoomModule preimage.
        room=self.repo/'app/src/main/java/com/aurora/store/data/room/RoomModule.kt'
        room.parent.mkdir(parents=True); room.write_bytes((ROOT/'tests/aurorastorex/fixtures/RoomModule.kt').read_bytes())
        (self.repo/'settings.gradle.kts').write_bytes((ROOT/'tests/aurorastorex/fixtures/settings.gradle.kts').read_bytes())
        (self.repo/'app/build.gradle.kts').write_bytes((ROOT/'tests/aurorastorex/fixtures/app.build.gradle.kts').read_bytes())
        install_download_preimages(self.repo)
        self.git('add','.'); self.git('commit','-qm','exact RoomModule preimage')
        self.base=self.git('rev-parse','HEAD'); self.tree=self.git('rev-parse','HEAD^{tree}')
        source=self.root/'payload'; files=packager.collect(ROOT)
        files[d.LOCK_PATH]=d.encode(dict(schema=u.SCHEMA,repository='AuroraOSS/AuroraStore',url=u.URL,ref=u.REF,object_format='sha1',commit=self.base,tree=self.tree))
        for p,b in files.items(): dest=source/p; dest.parent.mkdir(parents=True,exist_ok=True); dest.write_bytes(b)
        target=self.root/'fixture.pyz'
        with patch.object(d,'test_payload',return_value='PASSED'): result=packager.build(self.repo,source,target,base=self.base)
        self.assertEqual(result['package_sha256'],d.sha(target.read_bytes())); proc=subprocess.run([sys.executable,'-I','-B',str(target),'--inspect'],capture_output=True); self.assertEqual(proc.returncode,0,proc.stderr.decode()); self.assertEqual(json.loads(proc.stdout)['base'],self.base)
        bad=self.root/'tampered.pyz'
        with zipfile.ZipFile(target) as src,zipfile.ZipFile(bad,'w') as out:
            for p in src.namelist(): out.writestr(p,b'bad' if p=='payload/'+d.LOCK_PATH else src.read(p))
        proc=subprocess.run([sys.executable,'-I','-B',str(bad),'--inspect'],capture_output=True); self.assertNotEqual(proc.returncode,0); self.assertIn(b'Payload integrity mismatch',proc.stderr)

class GitHubFixture(unittest.TestCase):
    def test_pr_preservation_and_idempotency(self):
        class Provider(d.GitHub):
            def __init__(self): self.body='Original description'; self.edits=0
            def prs(self): return [dict(number=1,url='https://example.invalid/pr/1',body=self.body,headRefOid='a'*40)]
            def run(self,*args): self.edits+=1; self.body=args[-1]
        p=Provider(); p.reconcile('a'*40); p.reconcile('a'*40); self.assertTrue(p.body.startswith('Original description')); self.assertEqual(p.body.count(d.MARKER),1); self.assertEqual(p.edits,1)
    def test_pr_wrong_head(self):
        class Provider(d.GitHub):
            def prs(self): return [dict(number=1,url='x',body=d.BODY,headRefOid='b'*40)]
        with self.assertRaises(m.Refused): Provider().reconcile('a'*40)
