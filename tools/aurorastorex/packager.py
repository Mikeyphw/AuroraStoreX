# SPDX-License-Identifier: GPL-3.0-or-later
"""Build a source-bound zipapp only from an exact verified predecessor.

The bootstrap validates every payload byte before importing implementation code.
The caller must additionally authenticate the executable's outer SHA-256.
"""
import argparse
import json
import os
import tempfile
from pathlib import Path
import zipfile
from . import delivery as d, gitstore as g, manifest as m, upstream as u, discovery, export

BOOTSTRAP = r'''import hashlib,json,sys,tempfile,zipfile
from pathlib import Path

def require(ok, message):
    if not ok: raise ValueError(message)

def unique(pairs):
    out={}
    for k,v in pairs:
        require(k not in out,'Duplicate JSON key'); out[k]=v
    return out

def main():
    with zipfile.ZipFile(sys.argv[0]) as z:
        names=z.namelist(); require(len(names)==len(set(names)),'Duplicate archive entry')
        manifest=json.loads(z.read('manifest.json'),object_pairs_hook=unique)
        require(set(names)=={'__main__.py','manifest.json'}|{'payload/'+p for p in manifest['files']},'Unexpected package inventory')
        files={}
        for p,pin in manifest['files'].items():
            require((p.startswith(('tools/aurorastorex/','config/aurorastorex/','tests/aurorastorex/','docs/aurorastorex/','patches/','extensions/')) or p in {'.github/workflows/aurx-'+n+'.yml' for n in ('patch-qualification','android','instrumentation','upstream-review','release')}) and all(x not in ('','.','..') and '\\' not in x for x in p.split('/')),'Unsafe path')
            data=z.read('payload/'+p); require(len(data)==pin['bytes'] and hashlib.sha256(data).hexdigest()==pin['sha256'],'Payload integrity mismatch: '+p)
            files[p]=data
    with tempfile.TemporaryDirectory(prefix='aurx-verified-payload-') as tmp:
        root=Path(tmp)
        for p,data in files.items():
            if p.startswith('tools/aurorastorex/'):
                dest=root/p; dest.parent.mkdir(parents=True,exist_ok=True); dest.write_bytes(data)
        sys.path.insert(0,str(root/'tools'))
        from aurorastorex import delivery
        return delivery.main(manifest=manifest,files=files)
try: raise SystemExit(main())
except (OSError,ValueError,KeyError,TypeError,zipfile.BadZipFile) as exc:
    print(json.dumps({'status':'REFUSED','reason':str(exc)}),file=sys.stderr); raise SystemExit(1)
'''

def collect(root):
    root=Path(root).resolve(strict=True); files={}
    for prefix in ('config/aurorastorex','tools/aurorastorex','tests/aurorastorex','docs/aurorastorex','patches','extensions'):
        if prefix in ('patches','extensions') and not os.path.lexists(root/prefix): continue
        base=root
        for part in prefix.split('/'):
            base=base/part
            m.require(base.is_dir() and not base.is_symlink(),'Missing or aliased payload directory: '+prefix)
        for p in sorted(base.rglob('*')):
            if '__pycache__' in p.parts: continue
            m.require(not p.is_symlink(),'Symlink payload refused')
            if p.is_file(): files[p.relative_to(root).as_posix()]=p.read_bytes()
            else: m.require(p.is_dir(),'Non-regular package source: '+str(p))
    for name in sorted(d.CI_WORKFLOWS):
        p=root/name
        if p.exists():
            m.require(p.is_file() and not any(x.is_symlink() for x in (p,p.parent,p.parent.parent)),'Aliased workflow payload')
            files[name]=p.read_bytes()
    d.validate_files(files); return files

def build(repo,root,output,*,base=u.INITIAL_COMMIT):
    files=collect(root); manifest=d.plan(repo,base,files)
    with g.isolated(repo) as (store,index):
        head=d.construct(store,manifest,files,index)
        # Test the actual exact committed payload, never the source workspace.
        d.test_payload(store,manifest,head,full=True)
    return write_package(output,manifest,files)

def build_from_root(proof,root,output):
    files=collect(root); manifest=d.plan_from_root(proof,files)
    d.test_files(files,full=True)
    return dict(write_package(output,manifest,files),authoring='PROVIDER_ROOT_PROOF',raw_upstream_verification='PENDING_DEVICE')

def write_package(output,manifest,files):
    output=Path(output).absolute(); d.verify_payload(manifest,files)
    m.require(not os.path.lexists(output),'Package destination already exists')
    with tempfile.TemporaryDirectory(prefix='.aurx-package-',dir=output.parent) as tmp:
        staged=Path(tmp)/'delivery.pyz'
        with staged.open('xb') as f:
            f.write(b'#!/usr/bin/env python3\n')
            with zipfile.ZipFile(f,'w',compression=zipfile.ZIP_DEFLATED) as z:
                for path,data in [('__main__.py',BOOTSTRAP.encode()),('manifest.json',d.encode(manifest))]+[('payload/'+p,b) for p,b in sorted(files.items())]:
                    info=zipfile.ZipInfo(path,date_time=(2000,1,1,0,0,0)); info.compress_type=zipfile.ZIP_DEFLATED; info.external_attr=0o100644<<16
                    z.writestr(info,data)
        staged.chmod(0o700)
        verify(staged,manifest,files)
        export.publish_noreplace(staged,output)
    verify(output,manifest,files)
    digest=d.sha(output.read_bytes()); size=output.stat().st_size
    return dict(manifest,package_sha256=digest,package_bytes=size,execution_command=discovery.command(digest,size))

def verify(path,manifest,files):
    with zipfile.ZipFile(path) as z:
        expected={'__main__.py':BOOTSTRAP.encode(),'manifest.json':d.encode(manifest),**{'payload/'+p:b for p,b in files.items()}}
        m.require(len(z.namelist())==len(expected) and set(z.namelist())==set(expected),'Package entry inventory mismatch')
        for p,b in expected.items(): m.require(z.read(p)==b,'Package byte mismatch: '+p)
    d.verify_payload(manifest,files)

def main():
    p=argparse.ArgumentParser(description=__doc__); mode=p.add_mutually_exclusive_group(required=True); mode.add_argument('--repo',type=Path); mode.add_argument('--root-proof',type=Path); p.add_argument('--source',type=Path,required=True); p.add_argument('--output',type=Path,required=True); a=p.parse_args()
    result=build(a.repo,a.source,a.output) if a.repo else build_from_root(m.decode(a.root_proof.read_bytes()),a.source,a.output)
    print(json.dumps(result,indent=2,sort_keys=True))
if __name__=='__main__': main()
