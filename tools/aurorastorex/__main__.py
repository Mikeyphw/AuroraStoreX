# SPDX-License-Identifier: GPL-3.0-or-later
import argparse,json
from pathlib import Path
from . import apply,compatibility,regenerate,export,upstream,qualification

def main():
    p=argparse.ArgumentParser(description='AuroraStoreX exact cumulative patch infrastructure')
    p.add_argument('--repo',type=Path,default=Path.cwd()); p.add_argument('--catalog',help='Exact committed catalog SHA')
    p.add_argument('--profile',help='Named profile; defaults to all, or explicit feature inclusion if --include is used'); p.add_argument('--include',action='append',default=[]); p.add_argument('--exclude',action='append',default=[])
    sub=p.add_subparsers(dest='command',required=True)
    sub.add_parser('initial-lock'); sub.add_parser('apply'); sub.add_parser('qualify'); check=sub.add_parser('verify'); check.add_argument('--check-remote',action='store_true')
    review=sub.add_parser('review'); review.add_argument('--prospective'); review.add_argument('--fetch',action='store_true')
    gen=sub.add_parser('regenerate'); gen.add_argument('--plan',type=Path,required=True); gen.add_argument('--output',type=Path,required=True)
    materialize=sub.add_parser('export'); materialize.add_argument('--output',type=Path,required=True)
    a=p.parse_args(); selection=dict(profile=a.profile,include=a.include,exclude=a.exclude)
    try:
        if a.command=='initial-lock':
            print(json.dumps(upstream.initial_lock(a.repo),sort_keys=True,indent=2)); return 0
        apply.m.require(apply.m.match(apply.m.OID,a.catalog),'Exact catalog commit required')
        if a.command=='review': result=compatibility.review(a.repo,a.catalog,a.prospective,fetch=a.fetch,**selection)
        elif a.command=='regenerate': result=regenerate.regenerate(a.repo,a.catalog,regenerate.m.decode(a.plan.read_bytes()),a.output)
        elif a.command=='qualify':
            apply.m.require(a.profile in (None,'all') and not a.include and not a.exclude,'Qualification covers every committed profile')
            result=qualification.qualify(a.repo,a.catalog)
        elif a.command=='verify':
            cat=apply.read_catalog(a.repo,a.catalog); result=upstream.verify(a.repo,cat['lock'],check_remote=a.check_remote)
        else:
            with apply.candidate(a.repo,a.catalog,**selection) as (store,result):
                if a.command=='export': result['export']=export.export(store,result['base'],result['tree'],a.output)
        print(json.dumps(result,sort_keys=True,indent=2)); return 2 if result.get('status')=='PARTIAL_REVIEW' or result.get('remote_matches_lock') is False else 0
    except (OSError,ValueError) as exc: print(json.dumps(dict(status='REFUSED',reason=str(exc)))); return 1

if __name__=='__main__': raise SystemExit(main())
