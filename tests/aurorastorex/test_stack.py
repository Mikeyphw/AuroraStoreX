# SPDX-License-Identifier: GPL-3.0-or-later
import hashlib,json,os,shutil,subprocess,tempfile,unittest
from pathlib import Path
from aurorastorex import apply,compatibility,regenerate,profiles,manifest as m,upstream as u,gitstore as g,export

A='p00-a'; B='p01-b'; C='p02-c'; X='app/src/main/A.kt'; Y='app/src/main/B.kt'; Z='app/src/main/C.kt'
def spec(name,requires=(),checkpoint=None,extensions=()): return dict(id=name,title=name,requires=list(requires),checkpoint=checkpoint,extensions=list(extensions))
def group(name,requires=(),patches=(),extensions=()): return dict(id=name,title=name,requires=list(requires),state='active' if patches or extensions else 'planned',patches=list(patches),extensions=list(extensions))
def pr(**values): return dict(schema=profiles.SCHEMA,profiles=values)
def encode(v): return regenerate.encode(v)

class Stack(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory(); self.addCleanup(self.tmp.cleanup); self.root=Path(self.tmp.name); self.repo=self.root/'source'; self.repo.mkdir()
        self.git('init','-q'); self.git('config','user.email','test@example.invalid'); self.git('config','user.name','Fixture')
        self.put(X,b'original\n'); self.put(Y,b'beta\n'); self.put('settings.gradle.kts',b'include(":app")\n'); self.base=self.commit('base'); self.tree=self.git('rev-parse','HEAD^{tree}')
        self.lock=dict(schema=u.SCHEMA,repository='AuroraOSS/AuroraStore',url=u.URL,ref=u.REF,object_format='sha1',commit=self.base,tree=self.tree)
    def git(self,*a): return subprocess.check_output(['git','-C',str(self.repo),*a],stderr=subprocess.PIPE).decode().strip()
    def put(self,p,data):
        f=self.repo/p; f.parent.mkdir(parents=True,exist_ok=True); f.write_bytes(data)
    def commit(self,msg): self.git('add','-A'); self.git('commit','-qm',msg); return self.git('rev-parse','HEAD')
    def checkout(self,sha): self.git('checkout','--detach','-q',sha)
    def patch(self,name,before,after,paths,number=1):
        data=g.run(self.repo,'diff','--binary','--full-index','--no-renames',before,after,'--',*paths)
        es=g.entries(self.repo,g.commit_tree(self.repo,before)); ns=g.entries(self.repo,g.commit_tree(self.repo,after))
        path=f'patches/{name}/{number:04d}-test.patch'
        return dict(regenerate.descriptor(path,data),changes={p:dict(before=g.pin(es.get(p)),after=g.pin(ns.get(p))) for p in paths}),data
    def catalog(self,groups,payloads,profile=None):
        self.checkout(self.base)
        for path,data in payloads.items(): self.put(path,data)
        for path,v in [('patches.json',dict(schema=m.SCHEMA,groups=groups)),('upstream.lock.json',self.lock),('profiles.json',profile or pr())]: self.put(apply.ROOT+path,encode(v))
        return self.commit('catalog')
    def one(self):
        self.put(X,b'fork\n'); first=self.commit('first'); p,data=self.patch(A,self.base,first,[X]); return self.catalog([group(A,patches=[p])],{p['file']:data}),first,p
    def two(self):
        self.put(X,b'first\n'); first=self.commit('first'); p,data=self.patch(A,self.base,first,[X]); self.put(X,b'second\n'); second=self.commit('second'); q,other=self.patch(B,first,second,[X]); return self.catalog([group(B,[A],[q]),group(A,patches=[p])],{p['file']:data,q['file']:other},pr(minimal=dict(include=[A],exclude=[]))),first,second
    def test_exact_patch_and_determinism(self):
        cat,target,p=self.one(); before=self.git('status','--porcelain'); head=self.git('rev-parse','HEAD'); refs=self.git('show-ref'); objects=sorted(str(p.relative_to(self.repo/'.git/objects')) for p in (self.repo/'.git/objects').rglob('*') if p.is_file())
        for _ in range(2):
            with apply.candidate(self.repo,cat) as (_,r): self.assertEqual(r['tree'],g.commit_tree(self.repo,target))
        self.assertEqual(self.git('status','--porcelain'),before); self.assertEqual(self.git('rev-parse','HEAD'),head); self.assertEqual(self.git('show-ref'),refs); self.assertEqual(objects,sorted(str(p.relative_to(self.repo/'.git/objects')) for p in (self.repo/'.git/objects').rglob('*') if p.is_file()))
    def test_working_copy_not_authority(self):
        cat,target,p=self.one(); self.put(p['file'],b'tampered'); self.put(X,b'dirty'); self.git('add',X)
        with apply.candidate(self.repo,cat) as (_,r): self.assertEqual(r['tree'],g.commit_tree(self.repo,target))
        self.assertEqual((self.repo/X).read_bytes(),b'dirty'); self.assertIn('M ',self.git('status','--short'))
    def test_tampered_committed_payload(self):
        cat,_,p=self.one(); self.put(p['file'],b'bad'); bad=self.commit('tamper')
        with self.assertRaises(m.Refused):
            with apply.candidate(self.repo,bad,profile='upstream-only'): pass
    def test_undeclared_payload(self):
        cat,_,p=self.one(); self.put('patches/extra.patch',b'x'); bad=self.commit('extra')
        with self.assertRaises(m.Refused): apply.read_catalog(self.repo,bad)
    def test_wrong_preimage(self):
        cat,_,p=self.one(); data=json.loads((self.repo/(apply.ROOT+'patches.json')).read_bytes()); data['groups'][0]['patches'][0]['changes'][X]['before']['blob']='f'*40; self.put(apply.ROOT+'patches.json',encode(data)); bad=self.commit('wrong pin')
        with self.assertRaises(apply.Conflict):
            with apply.candidate(self.repo,bad): pass
    def test_wrong_postimage(self):
        cat,_,p=self.one(); data=json.loads((self.repo/(apply.ROOT+'patches.json')).read_bytes()); data['groups'][0]['patches'][0]['changes'][X]['after']['blob']='f'*40; self.put(apply.ROOT+'patches.json',encode(data)); bad=self.commit('wrong pin')
        with self.assertRaises(m.Refused):
            with apply.candidate(self.repo,bad): pass
    def test_undeclared_actual_change(self):
        self.put(X,b'fork\n'); self.put(Y,b'other\n'); target=self.commit('both'); p,data=self.patch(A,self.base,target,[X,Y]); del p['changes'][Y]; cat=self.catalog([group(A,patches=[p])],{p['file']:data})
        with self.assertRaises(m.Refused):
            with apply.candidate(self.repo,cat): pass
    def test_binary_and_deletion(self):
        self.put(X,bytes(range(256))); (self.repo/Y).unlink(); target=self.commit('binary and delete'); p,data=self.patch(A,self.base,target,[X,Y]); cat=self.catalog([group(A,patches=[p])],{p['file']:data})
        with apply.candidate(self.repo,cat) as (_,r): self.assertEqual(r['tree'],g.commit_tree(self.repo,target))
    def test_profile_dependency_closure(self):
        cat,first,second=self.two()
        for name,inc,expected in [('all',[],second),('minimal',[],first),('upstream-only',[B],second),('upstream-only',[],self.base)]:
            with apply.candidate(self.repo,cat,profile=name,include=inc) as (_,r): self.assertEqual(r['tree'],g.commit_tree(self.repo,expected))
        with self.assertRaises(m.Refused):
            with apply.candidate(self.repo,cat,exclude=[A]): pass
    def test_planned_group_rejected(self):
        cat=self.catalog([group(A)],{})
        with self.assertRaises(m.Refused):
            with apply.candidate(self.repo,cat,include=[A]): pass
    def test_bad_named_profile(self):
        cat=self.catalog([group(A)],{},pr(bad=dict(include=[A],exclude=[])))
        with self.assertRaises(m.Refused): apply.read_catalog(self.repo,cat)
    def test_extension_module_and_integration(self):
        module=f'aurorastorex-extensions/{A}/build.gradle.kts'; data=b'plugins {}\r\n'; self.put(module,data); self.put(Z,b''); first=self.commit('extensions'); self.put('settings.gradle.kts',b'include(":app", ":module")\n'); last=self.commit('integration'); p,patch=self.patch(A,first,last,['settings.gradle.kts']); payloads={p['file']:patch}; es=[]
        for dest,content in [(module,data),(Z,b'')]:
            path=f'extensions/{A}/{Path(dest).name}'; payloads[path]=content; es.append(dict(regenerate.descriptor(path,content),destination=dest,after=dict(blob=g.digest('blob',content),mode='100644')))
        cat=self.catalog([group(A,patches=[p],extensions=es)],payloads)
        with apply.candidate(self.repo,cat) as (store,r):
            self.assertEqual(r['tree'],g.commit_tree(self.repo,last)); result=export.export(store,self.base,r['tree'],self.root/'out')
        self.assertEqual((self.root/'out'/module).read_bytes(),data); self.assertEqual((self.root/'out'/Z).read_bytes(),b''); self.assertEqual(result['status'],'EXPORTED')
    def test_extension_occupied(self):
        data=b'x'; path=f'extensions/{A}/x'; e=dict(regenerate.descriptor(path,data),destination=X,after=dict(blob=g.digest('blob',data),mode='100644')); cat=self.catalog([group(A,extensions=[e])],{path:data})
        with self.assertRaises(apply.Conflict):
            with apply.candidate(self.repo,cat): pass
    def test_alias(self):
        self.put(X.lower(),b'alias\n'); last=self.commit('alias'); p,data=self.patch(A,self.base,last,[X.lower()]); cat=self.catalog([group(A,patches=[p])],{p['file']:data})
        with self.assertRaises(apply.Conflict):
            with apply.candidate(self.repo,cat): pass
    def test_whitespace_config_cannot_weaken(self):
        self.put(X,b'bad \n'); last=self.commit('bad'); p,data=self.patch(A,self.base,last,[X]); cat=self.catalog([group(A,patches=[p])],{p['file']:data}); self.git('config','core.whitespace','-blank-at-eol')
        with self.assertRaises(m.Refused):
            with apply.candidate(self.repo,cat): pass
    def test_prospective_conflict_and_independent(self):
        self.put(X,b'fork\n'); first=self.commit('a'); p,data=self.patch(A,self.base,first,[X]); self.put(Z,b'dependent\n'); second=self.commit('b'); q,other=self.patch(B,first,second,[Z]); self.put(Y,b'independent\n'); third=self.commit('c'); t,thirddata=self.patch(C,second,third,[Y]); cat=self.catalog([group(A,patches=[p]),group(B,[A],[q]),group(C,patches=[t])],{p['file']:data,q['file']:other,t['file']:thirddata}); self.checkout(self.base); self.put(X,b'upstream\n'); new=self.commit('upstream'); result=compatibility.review(self.repo,cat,new)
        self.assertEqual(result['status'],'PARTIAL_REVIEW'); self.assertEqual({x['group']:x['status'] for x in result['groups']},{A:'CONFLICT',B:'BLOCKED_DEPENDENCY',C:'APPLIED'}); self.assertEqual(result['changes'][0]['classification'],['modified-preimage'])
    def test_prospective_unrelated(self):
        cat,_,_=self.one(); self.checkout(self.base); self.put('README.md',b'upstream docs\n'); new=self.commit('upstream'); self.assertEqual(compatibility.review(self.repo,cat,new)['status'],'REPLAYED')
    def test_regenerate_hotfix_and_standalone(self):
        cat,first,_=self.one(); self.checkout(first); self.put(X,b'hotfixed\n'); last=self.commit('hotfix'); plan=dict(upstream=self.base,groups=[spec(A,checkpoint=last)],profiles=pr(minimal=dict(include=[A],exclude=[])),acknowledged_removed=[]); result=regenerate.regenerate(self.repo,cat,plan,self.root/'out'); self.assertEqual(result['tree'],g.commit_tree(self.repo,last)); shutil.rmtree(self.repo)
        with apply.candidate(self.root/'out',result['catalog'],profile='minimal') as (_,r): self.assertEqual(r['tree'],result['tree'])
    def test_regenerate_upstream_conflict(self):
        cat,first,_=self.one(); self.checkout(self.base); self.put(X,b'upstream\n'); new=self.commit('new upstream'); self.put(X,b'reconciled\n'); last=self.commit('reviewed resolution'); result=regenerate.regenerate(self.repo,cat,dict(upstream=new,groups=[spec(A,checkpoint=last)],profiles=pr(),acknowledged_removed=[]),self.root/'out'); self.assertEqual(result['tree'],g.commit_tree(self.repo,last))
    def test_regenerate_requires_removed_ack(self):
        cat,_,_=self.one(); plan=dict(upstream=self.base,groups=[spec(A)],profiles=pr(),acknowledged_removed=[])
        with self.assertRaises(m.Refused): regenerate.regenerate(self.repo,cat,plan,self.root/'out')
        plan['acknowledged_removed']=[[A,X]]; result=regenerate.regenerate(self.repo,cat,plan,self.root/'out'); self.assertEqual(result['tree'],self.tree)
    def test_regenerate_structural_rename(self):
        cat=self.catalog([group(A)],{}); self.checkout(self.base); (self.repo/X).unlink(); self.put(X+'/nested',b'new\n'); last=self.commit('file to dir'); result=regenerate.regenerate(self.repo,cat,dict(upstream=self.base,groups=[spec(A,checkpoint=last)],profiles=pr(),acknowledged_removed=[]),self.root/'out'); self.assertEqual(result['tree'],g.commit_tree(self.repo,last))
    def test_regenerate_case_rename(self):
        cat=self.catalog([group(A)],{}); self.checkout(self.base); (self.repo/X).rename(self.repo/X.replace('A.kt','a.kt')); last=self.commit('case rename'); result=regenerate.regenerate(self.repo,cat,dict(upstream=self.base,groups=[spec(A,checkpoint=last)],profiles=pr(),acknowledged_removed=[]),self.root/'out'); self.assertEqual(result['tree'],g.commit_tree(self.repo,last))
    def test_regenerate_named_structural_dependency(self):
        cat=self.catalog([group(A),group(B)],{}); self.checkout(self.base); (self.repo/X).unlink(); first=self.commit('remove'); self.put(X+'/nested',b'new\n'); last=self.commit('add'); plan=dict(upstream=self.base,groups=[spec(A,checkpoint=first),spec(B,checkpoint=last)],profiles=pr(partial=dict(include=[B],exclude=[])),acknowledged_removed=[])
        with self.assertRaises(m.Refused): regenerate.regenerate(self.repo,cat,plan,self.root/'out')
    def test_bad_lock_passed_directly(self):
        with self.assertRaises(m.Refused): u.verify(self.repo,dict(self.lock,url='https://example.invalid'))
    def test_missing_blob(self):
        blob=g.entries(self.repo,self.tree)[Y]['blob']; (self.repo/'.git/objects'/blob[:2]/blob[2:]).unlink()
        with self.assertRaises(m.Refused): u.verify(self.repo,self.lock)
    def test_real_fetch_and_moving_ref_refusal(self):
        self.git('branch','prospective',self.base)
        with g.isolated(self.repo) as (store,_):
            self.assertEqual(compatibility.fetch_revision(store,str(self.repo),'refs/heads/prospective',self.base),self.base)
            with self.assertRaises(m.Refused): compatibility.fetch_revision(store,str(self.repo),'refs/heads/prospective','a'*40)
    def test_conflict_after_first_patch_rolls_back_entire_group(self):
        self.put(X,b'first\n'); first=self.commit('first'); p,data=self.patch(A,self.base,first,[X]); self.put(Y,b'second\n'); second=self.commit('second'); q,other=self.patch(A,first,second,[Y],2); cat=self.catalog([group(A,patches=[p,q])],{p['file']:data,q['file']:other}); self.checkout(self.base); self.put(Y,b'upstream\n'); newer=self.commit('new'); result=compatibility.review(self.repo,cat,newer)
        self.assertEqual(result['tree'],g.commit_tree(self.repo,newer)); self.assertEqual(result['groups'][0]['status'],'CONFLICT')
    def test_non_descendant_upstream(self):
        cat,_,_=self.one(); self.git('checkout','--orphan','unrelated'); self.git('rm','-rf','.'); self.put('unrelated',b'x'); unrelated=self.commit('orphan')
        with self.assertRaises(m.Refused): compatibility.review(self.repo,cat,unrelated)
    def test_payload_root_is_file(self):
        cat=self.catalog([group(A)],{}); self.put('patches',b'unlisted'); bad=self.commit('payload root')
        with self.assertRaises(m.Refused): apply.read_catalog(self.repo,bad)
    def test_namespace_upstream_collision(self):
        module=f'aurorastorex-extensions/{A}/build.gradle.kts'; self.put(f'aurorastorex-extensions/{A}/other',b'upstream'); self.base=self.commit('occupied namespace'); self.tree=g.commit_tree(self.repo,self.base); self.lock.update(commit=self.base,tree=self.tree); data=b'plugins {}\n'; path=f'extensions/{A}/module'; e=dict(regenerate.descriptor(path,data),destination=module,after=dict(blob=g.digest('blob',data),mode='100644')); cat=self.catalog([group(A,extensions=[e])],{path:data})
        with self.assertRaises(apply.Conflict):
            with apply.candidate(self.repo,cat): pass
    def test_module_regeneration_and_idempotency(self):
        cat=self.catalog([group(A)],{}); self.checkout(self.base); module=f'aurorastorex-extensions/{A}/build.gradle.kts'; self.put(module,b'plugins {}\n'); self.put('settings.gradle.kts',b'include(":app", ":module")\n'); last=self.commit('module'); plan=dict(upstream=self.base,groups=[spec(A,checkpoint=last,extensions=[module])],profiles=pr(module=dict(include=[A],exclude=[])),acknowledged_removed=[])
        result=regenerate.regenerate(self.repo,cat,plan,self.root/'out'); again=regenerate.regenerate(self.repo,cat,plan,self.root/'out'); self.assertEqual(result['catalog'],again['catalog']); self.assertEqual(again['export']['status'],'REUSED')
    def test_cli_integrated_export(self):
        cat,target,_=self.one(); tools=Path(__file__).resolve().parents[2]/'tools'; env=dict(os.environ,PYTHONPATH=str(tools)); import sys
        result=subprocess.run([sys.executable,'-B','-m','aurorastorex','--repo',str(self.repo),'--catalog',cat,'export','--output',str(self.root/'cli')],env=env,capture_output=True,check=True); self.assertEqual(json.loads(result.stdout)['tree'],g.commit_tree(self.repo,target)); self.assertEqual((self.root/'cli'/X).read_bytes(),b'fork\n')
    def test_occupied_module_alias(self):
        data=b'foo\n'; path=f'extensions/{A}/module'; dest=f'aurorastorex-extensions/{B}/foo'; e=dict(regenerate.descriptor(path,data),destination=dest,after=dict(blob=g.digest('blob',data),mode='100644'))
        with self.assertRaises(m.Refused): m.validate(encode(dict(schema=m.SCHEMA,groups=[group(A,extensions=[e])])))
    def test_integrated_qualification(self):
        from aurorastorex import qualification
        cat,first,second=self.two(); result=qualification.qualify(self.repo,cat)
        self.assertEqual(result["profiles"]["all"]["tree"],g.commit_tree(self.repo,second))
        self.assertEqual(result["profiles"]["minimal"]["tree"],g.commit_tree(self.repo,first))
        self.assertEqual(result["profiles"]["upstream-only"]["tree"],self.tree)
        self.assertEqual(result["hosted"],"NOT_RUN")
    def test_initial_lock_derivation(self):
        from unittest.mock import patch
        with patch.object(u,'INITIAL_COMMIT',self.base): self.assertEqual(u.initial_lock(self.repo,check_remote=False),self.lock)
    def test_regenerate_rejects_unrelated_checkpoint(self):
        cat=self.catalog([group(A)],{}); self.git('checkout','--orphan','bad'); self.git('rm','-rf','.'); self.put(X,b'new\n'); bad=self.commit('unrelated'); plan=dict(upstream=self.base,groups=[spec(A,checkpoint=bad)],profiles=pr(),acknowledged_removed=[])
        with self.assertRaises(m.Refused): regenerate.regenerate(self.repo,cat,plan,self.root/'out')
