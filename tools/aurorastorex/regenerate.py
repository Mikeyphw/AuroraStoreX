# SPDX-License-Identifier: GPL-3.0-or-later
"""M01F: regenerate from explicit cumulative feature checkpoint commits.

Input plan describes the complete desired catalog; every active group has a
reviewed cumulative checkpoint and declares its independent extension paths.
No automatic conflict resolution or acceptance of dropped ownership.
"""
import hashlib,json
from . import apply,gitstore as g,manifest as m,upstream as u,profiles,export


def encode(value): return (json.dumps(value,sort_keys=True,indent=2)+'\n').encode()
def descriptor(path,data): return dict(file=path,bytes=len(data),sha256=hashlib.sha256(data).hexdigest())
def put(repo,index,path,data):
    blob=g.out(repo,'hash-object','-w','--stdin',data=data)
    g.run(repo,'update-index','-z','--index-info',data=f'100644 {blob}\t{path}\0'.encode(),index=index)
def set_entry(repo,index,path,entry):
    prefix='0 '+'0'*40 if entry is None else f'{entry["mode"]} {entry["blob"]}'
    g.run(repo,'update-index','-z','--index-info',data=f'{prefix}\t{path}\0'.encode(),index=index)
def write(repo,index): return g.out(repo,'write-tree',index=index)
def group_paths(group): return {e['destination'] for e in group['extensions']}|{p for x in group['patches'] for p in x['changes']}


def regenerate(source,catalog_commit,plan,destination):
    m.exact(plan,('upstream','groups','profiles','acknowledged_removed'))
    with g.isolated(source) as (repo,index):
        old=apply.read_catalog(repo,catalog_commit); u.verify(repo,old['lock'])
        apply.replay(repo,index,old,old['lock']['tree'],profiles.resolve(old['manifest']['groups'],old['order'],old['profiles']))
        base=plan['upstream']; tree=g.commit_tree(repo,base); g.check_objects(repo,tree)
        m.require(g.run(repo,'merge-base','--is-ancestor',old['lock']['commit'],base,check=False).returncode==0,'Non-descendant upstream revision')
        m.require(type(plan['groups']) is list and plan['groups'],'Empty group plan')
        by={}; specs=[]
        for s in plan['groups']:
            m.exact(s,('id','title','requires','checkpoint','extensions'))
            m.require(m.match(m.ID,s['id']) and s['id'] not in by,'Invalid or duplicate group')
            m.require(type(s['requires']) is list and all(m.match(m.ID,x) for x in s['requires']) and len(set(s['requires']))==len(s['requires']),'Invalid dependencies')
            m.require(type(s['extensions']) is list and all(isinstance(x,str) for x in s['extensions']) and len(set(s['extensions']))==len(s['extensions']),'Invalid extension selection')
            by[s['id']]=s; specs.append(dict(id=s['id'],requires=s['requires']))
        m.require(all(set(s['requires'])<=by.keys() for s in specs),'Unknown dependency')
        order=m.order_groups(specs); groups=[]; payloads={}; checkpoints={}; current=tree; parents=[catalog_commit,base]
        for name in order:
            s=by[name]; group=dict(id=name,title=s['title'],requires=s['requires'],state='planned',patches=[],extensions=[])
            groups.append(group)
            if s['checkpoint'] is None:
                m.require(not s['extensions'],'Planned group cannot contain extensions'); continue
            target=g.commit_tree(repo,s['checkpoint']); g.check_objects(repo,target); parents.append(s['checkpoint'])
            m.require(g.run(repo,'merge-base','--is-ancestor',base,s['checkpoint'],check=False).returncode==0,'Checkpoint does not descend from reviewed upstream')
            before=g.entries(repo,current); after=g.entries(repo,target); changes=g.changed(before,after)
            m.require(changes,'Active group must change source')
            for p in changes:
                m.target_path(p,name)
                for e in (before.get(p),after.get(p)):
                    if e is not None: m.pin(g.pin(e)); m.require(e['kind']=='blob','Unsupported change type')
            m.require(set(s['extensions'])<=changes,'Unchanged extension declaration')
            g.run(repo,'read-tree',current,index=index)
            for p in sorted(s['extensions']):
                m.require(p not in before and p in after,'Extension must be an addition')
                data=g.object_bytes(repo,'blob',after[p]['blob']); path=f'extensions/{name}/{p}'
                payloads[path]=data; group['extensions'].append(dict(descriptor(path,data),destination=p,after=g.pin(after[p])))
                set_entry(repo,index,p,after[p])
            intermediate=write(repo,index); cur=g.entries(repo,intermediate)
            # Remove first, then add/modify. This handles structural and case-only renames.
            for phase in ('remove','change'):
                paths=sorted(p for p in g.changed(cur,after) if (p not in after)==(phase=='remove'))
                if not paths: continue
                for p in paths: set_entry(repo,index,p,after.get(p))
                nxt=write(repo,index); new=g.entries(repo,nxt)
                data=g.run(repo,'diff','--binary','--full-index','--no-renames','--no-ext-diff','--no-textconv',intermediate,nxt,'--')
                path=f'patches/{name}/{len(group["patches"])+1:04d}-cumulative-{phase}.patch'
                payloads[path]=data; group['patches'].append(dict(descriptor(path,data),changes={p:dict(before=g.pin(cur.get(p)),after=g.pin(new.get(p))) for p in paths}))
                intermediate=nxt; cur=new
            m.require(intermediate==target,'Regeneration failed to reproduce checkpoint'); current=target; checkpoints[name]=target; group['state']='active'
        manifest=dict(schema=m.SCHEMA,groups=groups); _,order=m.validate(encode(manifest))
        old_paths={(x['id'],p) for x in old['manifest']['groups'] for p in group_paths(x)}
        new_paths={(x['id'],p) for x in groups for p in group_paths(x)}
        removed=sorted([list(p) for p in old_paths-new_paths])
        m.require(plan['acknowledged_removed']==removed,f'Explicit removed ownership acknowledgment required: {removed}')
        lock=dict(old['lock'],commit=base,tree=tree); pr=profiles.load(encode(plan['profiles']),groups,order)
        cat=dict(manifest=manifest,order=order,lock=lock,profiles=pr,payloads=payloads)
        result=apply.replay(repo,index,cat,tree,profiles.resolve(groups,order,pr))
        m.require(result['tree']==current and all(r['after']==checkpoints[r['group']] for r in result['groups']),'Regenerated checkpoint mismatch')
        profile_trees={}
        selections=profiles.qualification_selections(groups,order,pr)
        for name,selected in selections.items():
            profile_trees[name]=apply.replay(repo,index,cat,tree,selected)['tree']
        # Rebase catalog infrastructure onto prospective upstream, not stale source.
        oldtree=g.commit_tree(repo,catalog_commit); es=g.entries(repo,oldtree)
        previous=g.entries(repo,old['lock']['tree']); next_entries=g.entries(repo,tree)
        special=lambda p: p.startswith(('patches/','extensions/')) or p in {apply.ROOT+x for x in ('patches.json','upstream.lock.json','profiles.json')}
        managed=('patches','extensions',apply.ROOT.rstrip('/'))
        m.require(not any(m.path_relation(p,root) for p in next_entries for root in managed),'Upstream occupies catalog-managed paths')
        infrastructure=sorted(p for p in g.changed(previous,es) if not special(p))
        g.run(repo,'read-tree',tree,index=index)
        for p in infrastructure:
            m.require(next_entries.get(p)==previous.get(p) or next_entries.get(p)==es.get(p),'Upstream/catalog infrastructure conflict: '+p)
            if es.get(p)!=next_entries.get(p) and es.get(p) is not None:
                for q in next_entries:
                    m.require(q==p or not m.path_relation(p,q),'Upstream/catalog structural conflict: '+p+' / '+q)
        for p in infrastructure:
            if p not in es: set_entry(repo,index,p,None)
        for p in infrastructure:
            if p in es: set_entry(repo,index,p,es[p])
        new_payloads=dict(payloads)
        for name,value in [('patches.json',manifest),('upstream.lock.json',lock),('profiles.json',plan['profiles'])]: new_payloads[apply.ROOT+name]=encode(value)
        expected=dict(next_entries)
        for p in infrastructure:
            if p in es: expected[p]=es[p]
            else: expected.pop(p,None)
        for p,data in sorted(new_payloads.items()):
            m.require(p not in expected and not any(m.path_relation(p,q) for q in expected),'Regenerated catalog destination collision: '+p)
            put(repo,index,p,data)
            expected[p]=dict(mode='100644',blob=g.digest('blob',data),kind='blob')
        catalog_tree=write(repo,index)
        m.require(g.entries(repo,catalog_tree)==expected,'Catalog regeneration changed unexpected paths')
        # Make objects reachable without alternates in the final standalone export.
        identity='AuroraStoreX Regeneration <regenerate@aurorastorex.invalid> 946684800 +0000'
        raw=(f'tree {catalog_tree}\n'+''.join(f'parent {p}\n' for p in dict.fromkeys(parents))+f'author {identity}\ncommitter {identity}\n\nRegenerate AuroraStoreX catalog\n').encode()
        commit=g.out(repo,'hash-object','-t','commit','-w','--stdin',data=raw)
        admitted=apply.read_catalog(repo,commit); u.verify(repo,admitted['lock'])
        m.require(apply.replay(repo,index,admitted,tree,profiles.resolve(groups,order,pr))['tree']==current,'Committed catalog replay mismatch')
        # Independently admit and replay every committed selection before export.
        for name,selected in selections.items():
            m.require(apply.replay(repo,index,admitted,tree,selected)['tree']==profile_trees[name],'Committed profile replay mismatch')
        def verify_standalone(checkout):
            for name,selected in selections.items():
                with apply.candidate(checkout,commit,profile='upstream-only',include=selected) as (_,verified):
                    m.require(verified['tree']==profile_trees[name],'Exported catalog profile replay mismatch')
        out=export.export(repo,commit,catalog_tree,destination,validator=verify_standalone)
        return dict(status='REGENERATED',catalog=commit,tree=current,profile_trees=profile_trees,export=out,lock_accepted=False,upstream_provenance='LOCAL_REVIEWED_OBJECT')
