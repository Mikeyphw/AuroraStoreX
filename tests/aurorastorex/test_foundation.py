# SPDX-License-Identifier: GPL-3.0-or-later
import copy
import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from aurorastorex import manifest as m, upstream as u

ROOT = Path(__file__).resolve().parents[2]
CATALOG = (ROOT/'config/aurorastorex/patches.json').read_bytes()

def group(id, requires=(), state='planned', patches=(), extensions=()):
    return dict(id=id,title=id,state=state,requires=list(requires),patches=list(patches),extensions=list(extensions))

def raw(*groups):
    return json.dumps(dict(schema=m.SCHEMA,groups=list(groups))).encode()

def patch(id, before=None, after=None, target='app/src/main/A.kt'):
    return dict(file=f'patches/{id}/0001-test.patch',sha256=hashlib.sha256(b'x').hexdigest(),bytes=1,changes={target:dict(before=before,after=after or dict(blob='b'*40,mode='100644'))})

class ManifestTests(unittest.TestCase):
    def test_initial_catalog(self):
        v,order=m.validate(CATALOG)
        self.assertEqual(len(order),14)
        self.assertTrue({'p00-identity-integration','p01-persistence'} <= {g['id'] for g in v['groups'] if g['state']=='active'})
        self.assertEqual(set(m.validate_payloads(ROOT,v)),{e['file'] for g in v['groups'] for e in g['patches']+g['extensions']})
    def test_order_independent_of_input(self):
        a=group('p00-a'); b=group('p01-b',['p00-a']); c=group('p02-c',['p00-a'])
        self.assertEqual(m.validate(raw(c,b,a))[1],['p00-a','p01-b','p02-c'])
    def test_unknown_dependency(self):
        with self.assertRaises(m.Refused): m.validate(raw(group('p00-a',['p01-b'])))
    def test_cycle(self):
        with self.assertRaises(m.Refused): m.validate(raw(group('p00-a',['p01-b']),group('p01-b',['p00-a'])))
    def test_duplicate_id(self):
        with self.assertRaises(m.Refused): m.validate(raw(group('p00-a'),group('p00-a')))
    def test_duplicate_number(self):
        with self.assertRaises(m.Refused): m.validate(raw(group('p00-a'),group('p00-b')))
    def test_duplicate_key(self):
        with self.assertRaises(m.Refused): m.validate(b'{"schema":"x","schema":"y","groups":[]}')
    def test_active_requires_payload(self):
        with self.assertRaises(m.Refused): m.validate(raw(group('p00-a',state='active')))
    def test_active_requires_active(self):
        with self.assertRaises(m.Refused): m.validate(raw(group('p00-a'),group('p01-b',['p00-a'],'active',[patch('p01-b')])))
    def test_planned_payload_refused(self):
        with self.assertRaises(m.Refused): m.validate(raw(group('p00-a',patches=[patch('p00-a')])))
    def test_traversal(self):
        with self.assertRaises(m.Refused): m.validate(raw(group('p00-a',state='active',patches=[patch('p00-a',target='app/src/../x')])))
    def test_unordered_overlap(self):
        a=group('p00-a',state='active',patches=[patch('p00-a')]); b=group('p01-b',state='active',patches=[patch('p01-b')])
        with self.assertRaises(m.Refused): m.validate(raw(a,b))
    def test_ordered_overlap(self):
        a=group('p00-a',state='active',patches=[patch('p00-a')]); b=group('p01-b',['p00-a'],'active',[patch('p01-b',before=dict(blob='b'*40,mode='100644'),after=dict(blob='c'*40,mode='100644'))])
        self.assertEqual(m.validate(raw(b,a))[1],['p00-a','p01-b'])
        b['patches'][0]['changes']['app/src/main/A.kt']['before']['blob']='d'*40
        with self.assertRaises(m.Refused): m.validate(raw(a,b))
    def test_payload_hash_inventory_and_symlink(self):
        v,_=m.validate(raw(group('p00-a',state='active',patches=[patch('p00-a')])))
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp); p=root/'patches/p00-a/0001-test.patch'; p.parent.mkdir(parents=True); p.write_bytes(b'x')
            self.assertEqual(m.validate_payloads(root,v),['patches/p00-a/0001-test.patch'])
            p.write_bytes(b'y')
            with self.assertRaises(m.Refused): m.validate_payloads(root,v)
            p.write_bytes(b'x'); extra=p.parent/'extra.patch'; extra.write_bytes(b'x')
            with self.assertRaises(m.Refused): m.validate_payloads(root,v)
            extra.unlink(); p.unlink(); p.symlink_to(root/'missing')
            with self.assertRaises(m.Refused): m.validate_payloads(root,v)
    def test_extension_blob(self):
        data=b'hello'; blob=hashlib.sha1(b'blob 5\0'+data).hexdigest()
        e=dict(file='extensions/p00-a/A.kt',sha256=hashlib.sha256(data).hexdigest(),bytes=5,destination='app/src/main/A.kt',after=dict(blob=blob,mode='100644'))
        v,_=m.validate(raw(group('p00-a',state='active',extensions=[e])))
        with tempfile.TemporaryDirectory() as tmp:
            p=Path(tmp)/e['file']; p.parent.mkdir(parents=True); p.write_bytes(data)
            self.assertEqual(m.validate_payloads(tmp,v),[e['file']])
            e['after']['blob']='c'*40
            v,_=m.validate(raw(group('p00-a',state='active',extensions=[e])))
            with self.assertRaises(m.Refused): m.validate_payloads(tmp,v)

class LockTests(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory(); self.addCleanup(self.tmp.cleanup); self.repo=Path(self.tmp.name)
        def g(*a): return subprocess.check_output(['git','-C',str(self.repo),*a],stderr=subprocess.DEVNULL).decode().strip()
        g('init','-q'); (self.repo/'a').write_text('a'); g('add','a'); g('-c','user.name=Fixture','-c','user.email=fixture@example.invalid','commit','-qm','base')
        self.lock=dict(schema=u.SCHEMA,repository='AuroraOSS/AuroraStore',url=u.URL,ref=u.REF,object_format='sha1',commit=g('rev-parse','HEAD'),tree=g('rev-parse','HEAD^{tree}'))
    def test_exact_objects(self):
        lock=u.load(json.dumps(self.lock).encode()); self.assertEqual(u.verify(self.repo,lock)['status'],'LOCK_VERIFIED')
    def test_wrong_tree(self):
        self.lock['tree']='a'*40
        with self.assertRaises(m.Refused): u.verify(self.repo,self.lock)
    def test_wrong_commit(self):
        self.lock['commit']='a'*40
        with self.assertRaises(m.Refused): u.verify(self.repo,self.lock)
    def test_wrong_repository(self):
        self.lock['url']='https://example.invalid/repo.git'
        with self.assertRaises(m.Refused): u.load(json.dumps(self.lock).encode())
    def test_abbreviated_commit(self):
        self.lock['commit']=self.lock['commit'][:12]
        with self.assertRaises(m.Refused): u.load(json.dumps(self.lock).encode())
    def test_git_env_override_removed(self):
        from unittest.mock import patch
        with patch.dict(os.environ,{'GIT_DIR':'/invalid','GIT_REPLACE_REF_BASE':'refs/other/'}):
            self.assertEqual(u.verify(self.repo,self.lock)['status'],'LOCK_VERIFIED')
