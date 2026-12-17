# SPDX-License-Identifier: GPL-3.0-or-later
"""Read exact Git objects; mutate only a private, disposable bare store."""
from contextlib import contextmanager
import hashlib
import os
from pathlib import Path
import subprocess
import tempfile
import unicodedata
from .manifest import require, Refused, match, OID
from .upstream import git_env


def run(repo,*args,data=None,index=None,check=True):
    env=git_env()
    if index is not None: env['GIT_INDEX_FILE']=str(index)
    try:
        p=subprocess.run(['git','--no-replace-objects','-C',str(repo),*args],input=data,capture_output=True,env=env,timeout=180)
    except (OSError,subprocess.TimeoutExpired) as e: raise Refused(f'Git execution failed: {e}') from e
    if check: require(p.returncode==0, f'Git {args[0]} failed: {(p.stderr+p.stdout).decode(errors="replace")[:4000]}')
    return p.stdout if check else p


def out(repo,*args,**kw): return run(repo,*args,**kw).decode().strip()
def digest(kind,data): return hashlib.sha1(kind.encode()+b' '+str(len(data)).encode()+b'\0'+data).hexdigest()
def object_bytes(repo,kind,oid):
    require(match(OID,oid),'Expected exact object ID')
    raw=run(repo,'cat-file',kind,oid)
    require(digest(kind,raw)==oid,f'Object hash mismatch: {oid}')
    return raw


def commit_tree(repo,commit):
    raw=object_bytes(repo,'commit',commit)
    line=raw.split(b'\n',1)[0]
    require(line.startswith(b'tree '),'Invalid commit tree header')
    tree=line[5:].decode('ascii'); require(match(OID,tree),'Invalid tree identity')
    object_bytes(repo,'tree',tree)
    return tree


def entries(repo,tree):
    object_bytes(repo,'tree',tree)
    result={}
    for item in run(repo,'ls-tree','-r','-z','--full-tree',tree).split(b'\0'):
        if not item: continue
        meta,path=item.split(b'\t',1); mode,kind,oid=meta.decode('ascii').split(); path=path.decode('utf8')
        require(path not in result,'Duplicate Git path')
        result[path]={'mode':mode,'blob':oid,'kind':kind}
    return result


def check_objects(repo,tree):
    # Verify each reachable tree/blob's actual byte identity in one batch process.
    ids={tree:'tree'}
    for item in run(repo,'ls-tree','-r','-t','-z',tree).split(b'\0'):
        if not item: continue
        mode,kind,oid=item.split(b'\t',1)[0].decode('ascii').split()
        if kind!='commit': ids[oid]=kind
    env=git_env()
    # Use temporary files to avoid pipe deadlocks and unbounded memory use.
    with tempfile.TemporaryFile() as req, tempfile.TemporaryFile() as res:
        req.write(''.join(x+'\n' for x in ids).encode()); req.seek(0)
        try:
            p=subprocess.run(['git','--no-replace-objects','-C',str(repo),'cat-file','--batch'],stdin=req,stdout=res,stderr=subprocess.PIPE,env=env,timeout=180)
        except (OSError,subprocess.TimeoutExpired) as exc:
            raise Refused(f'Git object inventory execution failed: {exc}') from exc
        require(p.returncode==0,'Git object inventory failed'); res.seek(0)
        for oid,kind in ids.items():
            header=res.readline().decode('ascii').split()
            require(len(header)==3 and header[:2]==[oid,kind],f'Missing or wrong type object: {oid}')
            size=int(header[2]); h=hashlib.sha1(f'{kind} {size}\0'.encode()); remaining=size
            while remaining:
                chunk=res.read(min(remaining,1024*1024)); require(chunk,'Truncated object'); h.update(chunk); remaining-=len(chunk)
            require(res.read(1)==b'\n' and h.hexdigest()==oid,f'Object integrity mismatch: {oid}')
        require(not res.read(1),'Unexpected batch output')


def pin(entry):
    return None if entry is None else {k:entry[k] for k in ('mode','blob')}


def canon(path): return unicodedata.normalize('NFC',path).casefold()
def aliases(paths):
    seen={}
    for path in paths:
        parts=path.split('/')
        for i in range(1,len(parts)+1):
            prefix='/'.join(parts[:i]); key=canon(prefix)
            require(seen.setdefault(key,prefix)==prefix,f'Case/Unicode alias collision: {prefix}')
    return seen


def changed(a,b): return {p for p in a.keys()|b.keys() if a.get(p)!=b.get(p)}

@contextmanager
def isolated(source):
    objects=Path(out(source,'rev-parse','--path-format=absolute','--git-path','objects')).resolve(strict=True)
    require(not any(x in str(objects) for x in ('\n','\r')),'Unsafe object directory')
    with tempfile.TemporaryDirectory(prefix='aurx-store-') as tmp:
        repo=Path(tmp)/'store.git'; repo.mkdir(); run(repo,'init','--bare','--quiet','--template=','--object-format=sha1')
        (repo/'objects/info/alternates').write_text(str(objects)+'\n')
        run(repo,'config','core.whitespace','blank-at-eol,blank-at-eof,space-before-tab,cr-at-eol')
        yield repo,Path(tmp)/'index'
