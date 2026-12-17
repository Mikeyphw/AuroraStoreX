# SPDX-License-Identifier: GPL-3.0-or-later
"""M01H: source-bound, resumable initial foundation delivery.

Git mutations are limited to new local branch refs and normal fast-forward
publication. Application worktrees are never reset, cleaned or checked out.
The package binds an independently constructed postimage to exact input bytes.
"""
from __future__ import annotations
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import signal
import subprocess
import sys
import tempfile
import zipfile
from . import apply, gitstore as g, manifest as m, upstream as u

REPOSITORY = 'Mikeyphw/AuroraStoreX'
REPOSITORY_ID = 1498593846
BASE_BRANCH = 'custom'
FEATURE = 'feature/aurx-m01-m07-ci24'
PREVIOUS_FEATURE = 'feature/aurx-m01-patch-foundation'
MESSAGE = 'feat(aurx): deliver M01-M07 with CI24 qualification'
TITLE = 'AURX-M01–M07: Cumulative delivery and CI24'
MARKER = '<!-- aurx-m01-m07-ci24-v1 -->'
BODY = MARKER + '\nCumulative M01–M07 application patch stack. Local integrity and smoke checks only; full Python, exact source replay, Android build/lint/JVM and instrumentation qualification run in hosted CI24. No merge or release readiness until hosted checks pass.'
SCHEMA = 'aurorastorex.delivery.v1'
IDENTITY = 'AuroraStoreX Delivery <delivery@aurorastorex.invalid>'
LOCK_PATH = 'config/aurorastorex/upstream.lock.json'
CI_WORKFLOWS = {'.github/workflows/aurx-'+n+'.yml' for n in ('patch-qualification','android','instrumentation','upstream-review','release')}

def sha(data): return hashlib.sha256(data).hexdigest()
def encode(value): return (json.dumps(value, sort_keys=True, indent=2)+'\n').encode()
def allowed_path(p):
    workflow = p in CI_WORKFLOWS
    m.safe_path(p, dotgithub=workflow)
    m.require(workflow or p.startswith(('config/aurorastorex/', 'tools/aurorastorex/', 'tests/aurorastorex/', 'docs/aurorastorex/', 'patches/', 'extensions/')), 'Out-of-scope delivery path: '+p)
    return p

def tree_id(entries):
    """Independently encode Git trees, including executable and symlink modes."""
    root = {}
    for p,e in entries.items():
        parts=p.split('/'); node=root
        for x in parts[:-1]:
            node=node.setdefault(x,{})
            m.require(isinstance(node,dict),'Structural tree collision')
        m.require(parts[-1] not in node,'Duplicate tree path')
        node[parts[-1]]=(e['mode'], e['blob'])
    def walk(node):
        result=[]
        for name,entry in node.items():
            b=name.encode('utf8'); isdir=isinstance(entry,dict)
            mode,oid=('40000',walk(entry)) if isdir else entry
            directory=isdir or mode in ('040000','40000')
            result.append((b+(b'/' if directory else b''), mode.lstrip('0').encode()+b' '+b+b'\0'+bytes.fromhex(oid)))
        return g.digest('tree',b''.join(raw for _,raw in sorted(result)))
    return walk(root)

def validate_files(files):
    m.require(isinstance(files,dict) and files,'Empty delivery payload')
    for path,data in files.items():
        allowed_path(path); m.require(isinstance(data,bytes) and len(data)<=m.MAX_PAYLOAD,'Invalid delivery bytes')
        if path.endswith('.py'): compile(data,path,'exec',dont_inherit=True)
        elif path.endswith('.json'): m.decode(data)
    if CI_WORKFLOWS.intersection(files) or 'config/aurorastorex/ci.json' in files:
        m.require(CI_WORKFLOWS <= files.keys() and 'config/aurorastorex/ci.json' in files, 'Incomplete M02 CI payload')
    m.require(LOCK_PATH in files,'Missing exact source lock')
    u.load(files[LOCK_PATH]); catalog,order=m.validate(files[apply.ROOT+'patches.json'])
    from . import profiles
    profiles.load(files[apply.ROOT+'profiles.json'],catalog['groups'],order)
    declared={e['file']:e for group in catalog['groups'] for e in group['patches']+group['extensions']}
    present={p for p in files if p.startswith(('patches/','extensions/'))}
    m.require(present==declared.keys(),'Delivery patch/extension inventory mismatch')
    for p,e in declared.items(): apply.authenticate(e,files[p])

def plan(repo, base, files):
    """Verify full authenticated predecessor and construct expected postimage independently."""
    validate_files(files); lock=u.load(files[LOCK_PATH]); m.require(lock['commit']==base,'Wrong predecessor in lock')
    u.verify(repo,lock); old=g.entries(repo,lock['tree']); m.require(tree_id(old)==lock['tree'],'Predecessor tree encoding mismatch')
    new=dict(old)
    for path,data in files.items():
        m.require(path not in old and not any(p.startswith(path+'/') or path.startswith(p+'/') for p in old),'Unexpected occupied delivery path: '+path)
        new[path]=dict(mode='100644',blob=g.digest('blob',data),kind='blob')
    g.aliases(new)
    return dict(schema=SCHEMA,repository=REPOSITORY,repository_id=REPOSITORY_ID,base_branch=BASE_BRANCH,branch=FEATURE,base=base,base_tree=lock['tree'],tree=tree_id(new),files={p:dict(bytes=len(b),sha256=sha(b)) for p,b in sorted(files.items())})

def plan_from_root(proof,files):
    """Compute the exact addition-only postimage from a complete provider root tree.

    This is authoring evidence, not authentication of raw commit bytes. Execution
    MUST reconstruct the same plan from the actual hash-verified commit/tree.
    """
    validate_files(files); lock=u.load(files[LOCK_PATH]); m.require(proof.get('ref')==lock['commit'] and proof.get('tree')==lock['tree'],'Root proof identity mismatch')
    rows=proof.get('entries'); m.require(type(rows) is list and rows,'Missing root entries')
    entries={}
    for row in rows:
        m.exact(row,('name','mode','id')); name=row['name']; mode=row['mode']; oid=row['id']
        m.require(isinstance(name,str) and name and '/' not in name and name not in ('.','..') and '\0' not in name and name not in entries,'Invalid root entry')
        m.require(mode in ('040000','100644','100755','120000','160000') and m.match(m.OID,oid),'Invalid root entry identity')
        entries[name]=dict(mode=mode,blob=oid)
    m.require(tree_id(entries)==lock['tree'],'Root proof tree hash mismatch')
    for p,b in files.items():
        m.require(p.split('/')[0] not in entries,'Offline plan requires entirely new root namespaces')
    new=dict(entries); new.update({p:dict(mode='100644',blob=g.digest('blob',b)) for p,b in files.items()})
    g.aliases(new)
    return dict(schema=SCHEMA,repository=REPOSITORY,repository_id=REPOSITORY_ID,base_branch=BASE_BRANCH,branch=FEATURE,base=lock['commit'],base_tree=lock['tree'],tree=tree_id(new),files={p:dict(bytes=len(b),sha256=sha(b)) for p,b in sorted(files.items())})

def verify_payload(manifest, files):
    m.exact(manifest,('schema','repository','repository_id','base_branch','branch','base','base_tree','tree','files'))
    m.require((manifest['schema'],manifest['repository'],manifest['repository_id'],manifest['base_branch'],manifest['branch'])==(SCHEMA,REPOSITORY,REPOSITORY_ID,BASE_BRANCH,FEATURE),'Wrong package identity')
    for k in ('base','base_tree','tree'): m.require(m.match(m.OID,manifest[k]),'Missing exact source identity')
    m.require(type(manifest['files']) is dict and manifest['files'].keys()==files.keys(),'Payload inventory mismatch')
    for p,b in files.items():
        m.exact(manifest['files'][p],('bytes','sha256'))
        m.require(manifest['files'][p]==dict(bytes=len(b),sha256=sha(b)),'Payload mismatch: '+p)
    validate_files(files)

def commit_bytes(manifest):
    # Deterministic object allows safe recovery even if interrupted before ref creation.
    ident=IDENTITY+' 946684800 +0000'
    return (f'tree {manifest["tree"]}\nparent {manifest["base"]}\nauthor {ident}\ncommitter {ident}\n\n{MESSAGE}\n').encode()

def head_id(manifest): return g.digest('commit',commit_bytes(manifest))

def construct(repo,manifest,files,index,*,replay=True):
    m.require(plan(repo,manifest['base'],files)==manifest,'Reviewed postimage differs from packaged source')
    g.run(repo,'read-tree',manifest['base_tree'],index=index)
    for p,b in sorted(files.items()):
        oid=g.out(repo,'hash-object','-w','--stdin',data=b)
        g.run(repo,'update-index','-z','--index-info',index=index,data=f'100644 {oid}\t{p}\0'.encode())
    after=g.out(repo,'write-tree',index=index); m.require(after==manifest['tree'],'Actual index postimage differs from reviewed tree')
    # Unified diff context has a mandatory leading space, including blank lines.
    # Check all other catalog files here; authenticated patches are separately
    # replayed with --whitespace=error-all and generated-tree diff checks below.
    g.run(repo,'diff','--check','--no-ext-diff','--no-textconv',manifest['base_tree'],after,'--','.',':(exclude)patches/**')
    old,new=g.entries(repo,manifest['base_tree']),g.entries(repo,after)
    m.require(g.changed(old,new)==files.keys(),'Unexpected delivery changed paths')
    for p,b in files.items(): m.require(g.object_bytes(repo,'blob',new[p]['blob'])==b,'Postimage byte mismatch')
    head=g.out(repo,'hash-object','-t','commit','-w','--stdin',data=commit_bytes(manifest))
    m.require(head==head_id(manifest),'Commit identity mismatch')
    cat=apply.read_catalog(repo,head); u.verify(repo,cat['lock'])
    # Authoring performs all profile replays; native delivery delegates them to CI24.
    from . import profiles
    if replay:
        for selected in profiles.qualification_selections(cat['manifest']['groups'],cat['order'],cat['profiles']).values():
            apply.replay(repo,index,cat,cat['lock']['tree'],selected)
    return head

def ref(repo,name):
    result=g.run(repo,'show-ref','--verify','--hash',name,check=False)
    if result.returncode==0: return result.stdout.decode().strip()
    m.require(result.returncode in (1,128),'Ref lookup failed')
    # show-ref returns 128 for an absent fully qualified ref on some Git versions.
    check=g.run(repo,'rev-parse','--verify','--quiet',name,check=False)
    m.require(check.returncode==1,'Uncertain ref state: '+name)
    return None

def canonical(url):
    match=re.fullmatch(r'(?:https://github\.com/|git@github\.com:|ssh://git@github\.com/)([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+?)(?:\.git)?/?',url)
    return match.group(1).lower() if match else None

def remotes(repo, *, allow_missing=False):
    matches=[]
    for name in g.out(repo,'remote').splitlines():
        fetch=g.out(repo,'remote','get-url','--all',name).splitlines()
        push=g.out(repo,'remote','get-url','--push','--all',name).splitlines()
        if any(canonical(url)==REPOSITORY.lower() for url in fetch+push):
            m.require(len(fetch)==len(push)==1 and canonical(fetch[0])==canonical(push[0])==REPOSITORY.lower(),'Unexpected fetch/push URL')
            matches.append(name)
    if not matches and allow_missing: return None
    m.require(len(matches)==1,'Target remote missing or ambiguous')
    return matches[0]

def root_of(p):
    return Path(g.out(p,'rev-parse','--show-toplevel')).resolve()

def discover(override=None):
    if override is not None:
        root=root_of(Path(override).expanduser().resolve(strict=True)); return root,remotes(root)
    roots=[Path.cwd(),Path.home()/'Code/AuroraStoreX',Path.home()/'AuroraStoreX']
    for parent in (Path.home()/'Code',Path.home()/'Code/.worktrees/AuroraStoreX'):
        if parent.is_dir(): roots.extend(p for p in parent.iterdir() if p.is_dir())
    matches={}
    for p in roots:
        if not p.is_dir(): continue
        try: root=root_of(p)
        except (OSError,m.Refused): continue
        remote=remotes(root,allow_missing=True)
        if remote is None: continue
        common=Path(g.out(root,'rev-parse','--path-format=absolute','--git-common-dir')).resolve()
        matches.setdefault(common,(root,remote))
    m.require(len(matches)==1,'Target repository missing or ambiguous; use --repo only when needed')
    return next(iter(matches.values()))

def worktrees(repo):
    result=[]
    for block in g.run(repo,'worktree','list','--porcelain','-z').split(b'\0\0'):
        row={}
        for field in block.split(b'\0'):
            if field:
                k,_,v=field.decode().partition(' '); row[k]=v
        if row: result.append(row)
    return result

def ancestor(repo,first,second):
    p=g.run(repo,'merge-base','--is-ancestor',first,second,check=False)
    m.require(p.returncode in (0,1),'Cannot verify commit ancestry')
    return p.returncode==0

def merged(repo,manifest,tip):
    if tip in (None,manifest['base']): return None
    m.require(ancestor(repo,manifest['base'],tip),'Custom branch diverged from predecessor')
    for row in g.out(repo,'log','--format=%H %T %P',manifest['base']+'..'+tip).splitlines():
        oid,tree,*parents=row.split()
        if tree==manifest['tree'] and (manifest['base'] in parents or oid==head_id(manifest)):
            return oid
    m.require(False,'Custom branch advanced without an exact integrated delivery')

def transport(remote):
    return ('-c','credential.helper=','-c','credential.helper=!gh auth git-credential') if remote.startswith('https://github.com/') else ()

def remote_heads(repo,remote):
    names=['refs/heads/master','refs/heads/'+BASE_BRANCH,'refs/heads/'+FEATURE]
    raw=g.out(repo,*transport(remote),'ls-remote','--refs',remote,*names); result={name:None for name in names}
    for line in raw.splitlines():
        oid,name=line.split('\t'); m.require(name in result and result[name] is None and m.match(m.OID,oid),'Malformed remote ref response'); result[name]=oid
    return result

def ensure_remote_objects(repo,remote,heads):
    for name,oid in heads.items():
        if oid is not None and g.run(repo,'cat-file','-e',oid+'^{commit}',check=False).returncode:
            g.run(repo,*transport(remote),'fetch','--no-tags','--no-write-fetch-head',remote,name)
            m.require(g.run(repo,'cat-file','-e',oid+'^{commit}',check=False).returncode==0,'Remote ref moved during fetch')

def local_commit(repo,manifest,files,*,dry=False):
    base=manifest['base']; wanted=head_id(manifest)
    master='refs/heads/master'; custom='refs/heads/'+BASE_BRANCH; feature='refs/heads/'+FEATURE
    m.require(ref(repo,master)==base,'Local master differs from exact predecessor')
    local_base=ref(repo,custom); local_head=ref(repo,feature)
    if local_base not in (None,base):
        found=merged(repo,manifest,local_base)
        if found: return dict(head=wanted,local_status='ALREADY_INTEGRATED',integrated=found)
    m.require(local_head in (None,wanted),'Unexpected local feature branch divergence')
    with g.isolated(repo) as (store,index):
        head=construct(store,manifest,files,index,replay=False)
        if dry: return dict(head=head,local_status='DRY_RUN')
        if local_head is None:
            g.run(store,'update-ref','refs/heads/delivery',head)
            g.run(repo,'-c','protocol.file.allow=always','fetch','--no-tags','--no-write-fetch-head',str(store),'refs/heads/delivery')
        m.require(g.commit_tree(repo,head)==manifest['tree'],'Imported commit tree mismatch')
    # Never update a checked-out ref. New refs cannot have checked-out worktrees,
    # except an unborn branch; refuse that case before transaction.
    for w in worktrees(repo):
        m.require(not (w.get('branch')==feature and local_head is None or w.get('branch')==custom and local_base is None),'Unborn target branch is checked out')
    commands=['start',f'verify {master} {base}',f'create {custom} {base}' if local_base is None else f'verify {custom} {base}',f'create {feature} {head}' if local_head is None else f'verify {feature} {head}','prepare','commit','']
    g.run(repo,'update-ref','--stdin',data='\n'.join(commands).encode())
    return dict(head=head,local_status='RESUMED' if local_head else 'COMMITTED',worktree_strategy='ISOLATED_INDEX_NO_CHECKOUT',worktrees=worktrees(repo))

# Explicit lightweight device selection; full suite remains available for
# authoring/hosted qualification. No hardlink or Gradle invocation is present.
TARGETED = (
    'test_foundation.ManifestTests.test_initial_catalog',
    'test_foundation.ManifestTests.test_duplicate_key',
    'test_foundation.ManifestTests.test_traversal',
    'test_foundation.ManifestTests.test_extension_blob',
    'test_foundation.LockTests.test_exact_objects',
    'test_foundation.LockTests.test_wrong_tree',
    'test_foundation.LockTests.test_git_env_override_removed',
)


def test_files(files, *, full=False):
    """Run exact authenticated bytes in a private, fresh test workspace."""
    validate_files(files)
    with tempfile.TemporaryDirectory(prefix='aurx-delivery-tests-') as tmp:
        root=Path(tmp)
        for p,data in files.items():
            dest=root/p; dest.parent.mkdir(parents=True,exist_ok=True); dest.write_bytes(data)
        code=('import sys,unittest;sys.path[:0]=["tools","tests/aurorastorex"];'
              'loader=unittest.defaultTestLoader;'
              'suite=loader.discover("tests/aurorastorex") if sys.argv[1]=="full" '
              'else loader.loadTestsFromNames(sys.argv[2:]);'
              'result=unittest.TextTestRunner(verbosity=2).run(suite);'
              'import json;open("test-summary.json","w").write(json.dumps({"run":result.testsRun,"skipped":len(result.skipped)}));'
              'sys.exit(not result.wasSuccessful())')
        cmd=[sys.executable,'-I','-B','-c',code,'full' if full else 'targeted',*TARGETED]
        env={k:v for k,v in os.environ.items() if not k.startswith(('PYTHON','GIT_'))}
        env['PYTHONPATH']=str(root/'tools')
        proc=subprocess.Popen(cmd,cwd=root,env=env,start_new_session=True)
        try: rc=proc.wait(timeout=900 if full else 60)
        except subprocess.TimeoutExpired:
            os.killpg(proc.pid,signal.SIGKILL); proc.wait(); raise m.Refused('Tests exceeded authoring timeout' if full else 'Local smoke checks exceeded 60 seconds')
        m.require(rc==0,'Tests failed; any local delivery commit is retained')
        summary=m.decode((root/'test-summary.json').read_bytes())
        m.require(summary['run']>summary['skipped'],'No applicable tests executed')
        if summary['skipped']:
            raise m.Refused('Qualification tests contain unqualified skips')
    return 'PASSED'


def test_payload(repo,manifest,head,*,full=False):
    es=g.entries(repo,manifest['tree']); m.require(g.commit_tree(repo,head)==manifest['tree'],'Test source drift')
    files={}
    for p in manifest['files']:
        data=g.object_bytes(repo,'blob',es[p]['blob']); m.require(sha(data)==manifest['files'][p]['sha256'],'Test payload drift'); files[p]=data
    return test_files(files,full=full)

class GitHub:
    def run(self,*args):
        env=dict(os.environ,GH_HOST='github.com',GH_PAGER='cat',GH_PROMPT_DISABLED='1',GIT_TERMINAL_PROMPT='0')
        result=subprocess.run(['gh',*args],capture_output=True,env=env,timeout=60)
        m.require(result.returncode==0,'GitHub CLI refused: '+result.stderr.decode(errors='replace')[:2000]); return result.stdout.decode()
    def verify(self):
        r=json.loads(self.run('api','repos/'+REPOSITORY)); m.require(r['id']==REPOSITORY_ID and r['full_name'].lower()==REPOSITORY.lower(),'GitHub repository identity mismatch')
        m.require(r.get('fork') is True and r.get('parent',{}).get('full_name')=='AuroraOSS/AuroraStore','Direct upstream relationship mismatch')
    def prs(self):
        history=json.loads(self.run('pr','list','--repo',REPOSITORY,'--state','all','--head',FEATURE,'--limit','100','--json','number,url,body,headRefName,headRefOid,baseRefName,isCrossRepository,state'))
        m.require(len(history)<100,'Incomplete PR inventory')
        rows=[x for x in history if x['state']=='OPEN']
        m.require(all(x['headRefName']==FEATURE and not x['isCrossRepository'] and x['baseRefName']==BASE_BRANCH for x in rows),'Conflicting existing PR')
        m.require(len(rows)<=1,'Ambiguous existing PRs')
        if not rows:
            m.require(not any(not x['isCrossRepository'] and x['headRefName']==FEATURE and x['baseRefName']==BASE_BRANCH for x in history),'Previous PR is closed or merged; refusing to create a duplicate')
        return rows
    def reconcile(self,head):
        rows=self.prs()
        if not rows:
            self.run('pr','create','--repo',REPOSITORY,'--head',FEATURE,'--base',BASE_BRANCH,'--title',TITLE,'--body',BODY,'--draft')
        else:
            row=rows[0]
            m.require(row['headRefOid']==head,'Existing PR points to an unexpected commit')
            if MARKER not in (row['body'] or ''):
                self.run('pr','edit',str(row['number']),'--repo',REPOSITORY,'--body',(row['body'] or '')+'\n\n'+BODY)
        rows=self.prs(); m.require(len(rows)==1 and rows[0]['headRefOid']==head and MARKER in (rows[0]['body'] or ''),'PR head/body verification pending or failed'); return rows[0]['url']

def execute(repo,remote,manifest,files,*,github=None,no_push=False,skip_tests=False,dry_run=False,status=False,tester=test_payload,check_official=False):
    verify_payload(manifest,files); m.require(plan(repo,manifest['base'],files)==manifest,'Package does not reproduce reviewed postimage')
    base=manifest['base']; wanted=head_id(manifest); remote_master='refs/heads/master'; remote_base='refs/heads/'+BASE_BRANCH; remote_feature='refs/heads/'+FEATURE
    if github is not None: github.verify()
    heads=remote_heads(repo,remote)
    if heads[remote_base] not in (None,base):
        # Verify remote integration even in read-only mode without importing
        # unrelated remote objects into the user's repository.
        with g.isolated(repo) as (store,_):
            target=remote if remote not in g.out(repo,'remote').splitlines() else g.out(repo,'remote','get-url',remote)
            ensure_remote_objects(store,target,{remote_base:heads[remote_base]})
            integrated=merged(store,manifest,heads[remote_base])
        return dict(status='MERGED',integrated=integrated,head=wanted,tree=manifest['tree'],hosted='NOT_VERIFIED')
    m.require(heads[remote_master]==base,'Remote master drift')
    if check_official:
        checked=u.verify(repo,u.load(files[LOCK_PATH]),check_remote=True)
        if not checked['remote_matches_lock']:
            # Delivery targets the authenticated fork baseline, not moving upstream.
            # Upstream review and regeneration remain separate, explicit operations.
            print(json.dumps(dict(status='UPSTREAM_UPDATE_AVAILABLE',
                locked=base, official=checked['remote_head'],
                action='REVIEW_SEPARATELY_NO_REPIN')), file=sys.stderr, flush=True)
    m.require(heads[remote_feature] in (None,wanted),'Remote feature divergence')
    if status: return dict(status='STATUS',local_feature=ref(repo,remote_feature),remote_feature=heads[remote_feature],remote_base=heads[remote_base],head=wanted,tree=manifest['tree'])
    r=local_commit(repo,manifest,files,dry=dry_run)
    if dry_run: return dict(r,status='DRY_RUN',tree=manifest['tree'])
    if r['local_status']=='ALREADY_INTEGRATED': return dict(r,status='LOCAL_INTEGRATION_REVIEW_REQUIRED',tree=manifest['tree'])
    if not no_push and github is not None and heads[remote_base]==base and heads[remote_feature]==wanted:
        rows=github.prs()
        if len(rows)==1 and rows[0]['headRefOid']==wanted and MARKER in (rows[0]['body'] or ''):
            m.require(remote_heads(repo,remote)==heads,'Published ref changed during reconciliation')
            return dict(r,status='PUBLISHED',tree=manifest['tree'],tests='NOT_RERUN_ALREADY_PUBLISHED',hosted='NOT_VERIFIED',pr=rows[0]['url'])
    # Never open a competing initial-delivery PR after HF01/HF02 was published.
    if not no_push and github is not None:
        old=g.out(repo,*transport(remote),'ls-remote','--refs',remote,'refs/heads/'+PREVIOUS_FEATURE)
        m.require(not old,'Previous delivery branch is already published; review its PR before starting CI24')
    tests='DEFERRED' if skip_tests else tester(repo,manifest,wanted)
    m.require(tests in (('DEFERRED',) if skip_tests else ('PASSED','PASSED_WITH_SKIPS')),'Targeted testing did not establish success; local commit retained')
    result=dict(r,tree=manifest['tree'],tests=tests,local_test_scope='SMOKE_ONLY',hosted='CI24_PENDING')
    if no_push: return dict(result,status='LOCAL_ONLY')
    m.require(github is not None,'GitHub PR integration required before publication')
    github.prs() # Refuse an incompatible existing PR before any push.
    current=remote_heads(repo,remote); m.require(current==heads,'Remote refs changed during qualification')
    # Only publish the exact source commits, not whatever a worktree currently has checked out.
    if current[remote_base] is None or current[remote_feature] is None:
        specs=[]
        if current[remote_base] is None: specs.append(base+':'+remote_base)
        if current[remote_feature] is None: specs.append(wanted+':'+remote_feature)
        g.run(repo,*transport(remote),'push','--atomic',remote,*specs)
    current=remote_heads(repo,remote)
    m.require(current=={remote_master:base,remote_base:base,remote_feature:wanted},'Published ref verification failed')
    url=github.reconcile(wanted)
    m.require(remote_heads(repo,remote)==current,'Remote refs changed during PR reconciliation')
    return dict(result,status='PUBLISHED',pr=url)

def main(argv=None,*,manifest=None,files=None):
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--repo',type=Path); p.add_argument('--inspect',action='store_true'); p.add_argument('--status',action='store_true'); p.add_argument('--dry-run',action='store_true'); p.add_argument('--no-push',action='store_true'); p.add_argument('--skip-tests',action='store_true')
    a=p.parse_args(argv)
    try:
        m.require(manifest is not None and files is not None,'Use authenticated delivery executable')
        verify_payload(manifest,files)
        if a.inspect: print(json.dumps(manifest,indent=2,sort_keys=True)); return 0
        repo,remote=discover(a.repo)
        # Bind transport to the verified URL, not an independently mutable name.
        remote_url=g.out(repo,'remote','get-url','--push',remote)
        m.require(canonical(remote_url)==REPOSITORY.lower(),'Remote URL changed after resolution')
        result=execute(repo,remote_url,manifest,files,github=GitHub(),no_push=a.no_push,skip_tests=a.skip_tests,dry_run=a.dry_run,status=a.status,check_official=True)
        print(json.dumps(result,indent=2,sort_keys=True)); return 0
    except (OSError,ValueError,subprocess.SubprocessError) as e:
        print(json.dumps(dict(status='REFUSED',reason=str(e))),file=sys.stderr); return 1
