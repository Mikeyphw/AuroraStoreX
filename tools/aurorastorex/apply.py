# SPDX-License-Identifier: GPL-3.0-or-later
"""M01C/D: committed catalog admission, exact replay in a private index."""
from contextlib import contextmanager
import hashlib
import json
from . import manifest as m, upstream as u, profiles, gitstore as g

ROOT='config/aurorastorex/'
class Conflict(m.Refused):
    def __init__(self,category,path,detail=''):
        self.category=category; self.path=path
        super().__init__(f'{category}: {path}: {detail}')

def read_catalog(repo,commit):
    tree=g.commit_tree(repo,commit); es=g.entries(repo,tree)
    # Do not allow case-equivalent catalog/payload paths to bypass admission.
    for path in es:
        canonical=g.canon(path)
        for root in ('patches','extensions','config/aurorastorex'):
            if canonical==root or canonical.startswith(root+'/'):
                m.require(path==root or path.startswith(root+'/'),'Catalog namespace case alias: '+path)
    g.aliases(es)
    def read(path):
        e=es.get(path); m.require(e and e['mode']=='100644' and e['kind']=='blob',f'Missing regular catalog entry: {path}')
        m.require(int(g.out(repo,'cat-file','-s',e['blob']))<=m.MAX_PAYLOAD,'Oversize catalog payload')
        return g.object_bytes(repo,'blob',e['blob'])
    raw=read(ROOT+'patches.json'); value,order=m.validate(raw)
    lock=u.load(read(ROOT+'upstream.lock.json'))
    pr=profiles.load(read(ROOT+'profiles.json'),value['groups'],order)
    payloads={}
    for group in value['groups']:
        for e in group['patches']+group['extensions']:
            b=read(e['file']); authenticate(e,b); payloads[e['file']]=b
    present={p for p in es if p.startswith(('patches/','extensions/'))}
    m.require(not ({'patches','extensions'} & es.keys()),'Non-directory payload root')
    m.require(present==payloads.keys(),'Undeclared or missing payloads')
    g.aliases(present)
    return dict(commit=commit,manifest=value,order=order,lock=lock,profiles=pr,payloads=payloads,catalog_sha256=hashlib.sha256(raw).hexdigest())

def authenticate(e,b):
    m.require(len(b)==e['bytes'] and hashlib.sha256(b).hexdigest()==e['sha256'],f'Payload digest mismatch: {e["file"]}')
    if 'destination' in e: m.require(g.digest('blob',b)==e['after']['blob'],'Extension blob mismatch')

def check_pin(es,path,wanted):
    got=g.pin(es.get(path))
    if got!=wanted:
        raise Conflict('occupied' if wanted is None else 'deleted' if got is None else 'type-or-mode' if got['mode']!=wanted['mode'] else 'preimage-drift',path,f'expected {wanted}; actual {got}')
    if wanted is None:
        if any(p.startswith(path+'/') or path.startswith(p+'/') for p in es): raise Conflict('structural-collision',path)
        try: g.aliases([*es,path])
        except m.Refused as e: raise Conflict('case-alias',path,str(e)) from e

def diff_check(repo,before,after):
    g.run(repo,'diff','--check','--no-ext-diff','--no-textconv',before,after,'--')

def replay_group(repo,index,current,group,payloads):
    checkpoints=[]; extension_evidence=[]; original=current; es=g.entries(repo,current)
    # All extensions preflight before any writes.
    for e in group['extensions']:
        try:
            check_pin(es,e['destination'],None); authenticate(e,payloads[e['file']])
        except m.Refused as exc:
            exc.operation=e['file']; raise
    dests=[e['destination'] for e in group['extensions']]
    m.require(len(set(dests))==len(dests),'Duplicate extension destination'); g.aliases([*es,*dests])
    for i,p in enumerate(sorted(dests)):
        m.require(not any(q.startswith(p+'/') for q in sorted(dests)[i+1:]),'Extension file/directory collision')
    for e in sorted(group['extensions'],key=lambda e:e['destination']):
        path=e['destination']; data=payloads[e['file']]; blob=g.out(repo,'hash-object','-w','--stdin',data=data)
        m.require(blob==e['after']['blob'],'Extension object write mismatch')
        g.run(repo,'update-index','-z','--index-info',data=f'{e["after"]["mode"]} {blob}\t{path}\0'.encode(),index=index)
    if dests:
        after=g.out(repo,'write-tree',index=index); new=g.entries(repo,after)
        m.require(g.changed(es,new)==set(dests),'Extension changed undeclared paths')
        for e in group['extensions']: m.require(g.pin(new.get(e['destination']))==e['after'],'Extension postimage mismatch')
        diff_check(repo,current,after); current=after; es=new
        extension_evidence=[dict(file=e['file'],destination=e['destination'],sha256=e['sha256'],after=e['after']) for e in sorted(group['extensions'],key=lambda e:e['destination'])]
    for p in group['patches']:
        try:
            data=payloads[p['file']]; authenticate(p,data)
            for path,c in p['changes'].items(): check_pin(es,path,c['before'])
            args=('apply','--cached','--binary','--whitespace=error-all')
            g.run(repo,*args,'--check','-',data=data,index=index)
            g.run(repo,*args,'-',data=data,index=index)
            after=g.out(repo,'write-tree',index=index); new=g.entries(repo,after)
            m.require(g.changed(es,new)==set(p['changes']),'Patch changed undeclared paths')
            for path,c in p['changes'].items(): m.require(g.pin(new.get(path))==c['after'],f'Postimage mismatch: {path}')
            g.aliases(new); diff_check(repo,current,after)
            checkpoints.append(dict(file=p['file'],before=current,after=after)); current=after; es=new
        except m.Refused as exc:
            exc.operation=p['file']; raise
    return current,dict(group=group['id'],before=original,after=current,extensions=extension_evidence,patches=checkpoints)

def replay(repo,index,cat,base_tree,selected,review=False):
    current=base_tree; g.run(repo,'read-tree',current,index=index)
    by={x['id']:x for x in cat['manifest']['groups']}; results=[]; failed=set(); ancestors={}
    for name in cat['order']:
        ancestors[name]=set(by[name]['requires'])
        for dep in by[name]['requires']: ancestors[name].update(ancestors[dep])
    base_entries=g.entries(repo,base_tree)
    g.aliases(base_entries)
    m.require(selected==[x for x in cat['order'] if x in set(selected)],'Selection must follow catalog dependency order')
    m.require(all(by[x]['state']=='active' and set(by[x]['requires'])<=set(selected) for x in selected),'Invalid feature closure')
    owned_modules=set(); expected_pins={}
    for name in selected:
        group=by[name]
        if set(group['requires'])&failed:
            failed.add(name); results.append(dict(group=name,status='BLOCKED_DEPENDENCY')); continue
        try:
            paths=[e['destination'] for e in group['extensions']]+[p for patch in group['patches'] for p in patch['changes']]
            module_owners=set()
            for p in paths:
                if p.startswith('aurorastorex-extensions/'):
                    parts=p.split('/'); owner=parts[1]
                    m.require(len(parts)>2 and owner in ({name}|ancestors[name]),'Unowned module path')
                    module_owners.add(owner)
            for owner in module_owners-owned_modules:
                prefix=f'aurorastorex-extensions/{owner}'
                canonical=g.canon(prefix)
                if any(g.canon(p)==canonical or g.canon(p).startswith(canonical+'/') or canonical.startswith(g.canon(p)+'/') for p in base_entries):
                    raise Conflict('reserved-module-collision',prefix)
            for owner in module_owners-{name}:
                m.require(owner in owned_modules,'Module owner must materialize its namespace first')
            current_new,result=replay_group(repo,index,current,group,cat['payloads'])
            owned_modules.update(module_owners)
            for e in group['extensions']: expected_pins[e['destination']]=e['after']
            for patch in group['patches']:
                for p,c in patch['changes'].items(): expected_pins[p]=c['after']
            current=current_new; results.append(dict(result,status='APPLIED'))
        except m.Refused as exc:
            if not review: raise
            g.run(repo,'read-tree',current,index=index); failed.add(name)
            results.append(dict(group=name,status='CONFLICT' if isinstance(exc,Conflict) else 'REVIEW_ERROR',reason=str(exc),category=getattr(exc,'category',None),path=getattr(exc,'path',None),operation=getattr(exc,'operation',None)))
    final=g.entries(repo,current)
    for p,pin in expected_pins.items(): m.require(g.pin(final.get(p))==pin,'Final owned path mismatch: '+p)
    for owner in owned_modules:
        prefix='aurorastorex-extensions/'+owner+'/'
        m.require({p for p in final if p.startswith(prefix)}=={p for p,pin in expected_pins.items() if p.startswith(prefix) and pin is not None},'Final module inventory mismatch: '+owner)
    g.check_objects(repo,current)
    return dict(tree=current,groups=results,status='PARTIAL_REVIEW' if failed else 'REPLAYED')

@contextmanager
def candidate(source,catalog_commit,profile=None,include=(),exclude=()):
    with g.isolated(source) as (repo,index):
        cat=read_catalog(repo,catalog_commit); u.verify(repo,cat['lock'])
        selected=profiles.resolve(cat['manifest']['groups'],cat['order'],cat['profiles'],profile,include,exclude)
        result=replay(repo,index,cat,cat['lock']['tree'],selected)
        selection_bytes=json.dumps({'schema':'aurorastorex.selection.v1','catalog':catalog_commit,'upstream':cat['lock']['commit'],'tree':cat['lock']['tree'],'selected':selected},sort_keys=True,separators=(',',':')).encode()
        yield repo,dict(result,base=cat['lock']['commit'],catalog=catalog_commit,selected=selected,catalog_sha256=cat['catalog_sha256'],selection_sha256=hashlib.sha256(selection_bytes).hexdigest())
