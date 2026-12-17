# SPDX-License-Identifier: GPL-3.0-or-later
"""M01B: exact Git commit/tree lock. No checkout or ref mutation."""
from __future__ import annotations
import os
import subprocess
from pathlib import Path
from .manifest import decode, exact, match, OID, require, Refused

SCHEMA = 'aurorastorex.upstream-lock.v1'
URL = 'https://github.com/AuroraOSS/AuroraStore.git'
SSH = 'git@github.com:AuroraOSS/AuroraStore.git'
REF = 'refs/heads/master'

def git_env():
    env = {k:v for k,v in os.environ.items() if not k.startswith('GIT_')}
    env.update(GIT_NO_REPLACE_OBJECTS='1', GIT_CONFIG_NOSYSTEM='1', GIT_CONFIG_GLOBAL=os.devnull,
               GIT_OPTIONAL_LOCKS='0', GIT_NO_LAZY_FETCH='1', GIT_TERMINAL_PROMPT='0', LC_ALL='C')
    return env

def git(repo, *args):
    try:
        p = subprocess.run(['git','--no-replace-objects','-C',str(repo),*args], env=git_env(),
                           stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=60)
    except (OSError, subprocess.TimeoutExpired) as exc:
        raise Refused(f'Git unavailable: {exc}') from exc
    require(p.returncode == 0, f'Git {args[0]} refused: {p.stderr.decode(errors="replace").strip()}')
    return p.stdout.decode('utf-8').strip()

def load(raw):
    v = decode(raw)
    exact(v, ('schema','repository','url','ref','object_format','commit','tree'))
    require(v['schema']==SCHEMA and v['repository']=='AuroraOSS/AuroraStore' and v['url']==URL and v['ref']==REF and v['object_format']=='sha1', 'Unexpected upstream identity')
    require(match(OID,v['commit']) and match(OID,v['tree']), 'Lock must contain full commit and tree IDs')
    return v

def verify(repo, lock, *, check_remote=False):
    repo = Path(repo).resolve(strict=True)
    import json
    from .gitstore import commit_tree, check_objects
    lock = load(json.dumps(lock).encode())
    require(git(repo,'rev-parse','--show-object-format') == 'sha1','Unexpected Git object format')
    require(git(repo,'cat-file','-t',lock['commit'])=='commit','Locked object is not a commit')
    require(git(repo,'rev-parse','--verify',lock['commit']+'^{tree}')==lock['tree'],'Locked tree mismatch')
    require(git(repo,'cat-file','-t',lock['tree'])=='tree','Locked tree missing')
    require(commit_tree(repo,lock['commit']) == lock['tree'], 'Locked commit/tree bytes mismatch')
    check_objects(repo,lock['tree'])
    result = {'status':'LOCK_VERIFIED','commit':lock['commit'],'tree':lock['tree'],'remote_checked':False}
    if check_remote:
        # A newer upstream head is reported, not silently adopted. No local remote
        # config is used as evidence of provider identity. Git URL rewrite rules
        # in the local repo are avoided by performing ls-remote outside it.
        import tempfile
        with tempfile.TemporaryDirectory(prefix='aurx-upstream-') as tmp:
            actual = git(tmp,'ls-remote','--exit-code',URL,REF).splitlines()
        require(len(actual)==1, 'Unexpected upstream ref response')
        fields = actual[0].split('\t')
        require(len(fields)==2 and match(OID,fields[0]) and fields[1]==REF, 'Malformed upstream ref response')
        result.update(remote_checked=True,remote_head=fields[0],remote_matches_lock=fields[0]==lock['commit'])
    return result


INITIAL_COMMIT = 'bcd6a76bf5131e9ef12615bfb008fb7483ad2621'

def initial_lock(repo, *, check_remote=True):
    """Derive the initial exact tree from the pinned commit, never from HEAD."""
    from .gitstore import commit_tree
    lock=dict(schema=SCHEMA,repository='AuroraOSS/AuroraStore',url=URL,ref=REF,object_format='sha1',commit=INITIAL_COMMIT,tree=commit_tree(repo,INITIAL_COMMIT))
    result=verify(repo,lock,check_remote=check_remote)
    require(result.get('remote_matches_lock',True),'Official upstream moved; review before initialization')
    return lock
