# SPDX-License-Identifier: GPL-3.0-or-later
"""M01E: replay prospective upstream revisions without accepting new locks."""
from . import apply, gitstore as g, manifest as m, upstream as u, profiles


def fetch_revision(repo,url,ref,expected=None):
    remote=g.out(repo,'ls-remote','--exit-code',url,ref).splitlines()
    m.require(len(remote)==1,'Unexpected upstream ref response')
    fields=remote[0].split('\t'); m.require(len(fields)==2 and m.match(m.OID,fields[0]) and fields[1]==ref,'Invalid upstream ref response')
    sha=fields[0]
    if expected is not None: m.require(expected==sha,'Prospective remote head drift')
    g.run(repo,'fetch','--no-tags','--no-write-fetch-head',url,ref+':refs/heads/prospective')
    actual=g.out(repo,'rev-parse','refs/heads/prospective'); m.require(actual==sha,'Remote changed during fetch')
    return actual


def review(source,catalog_commit,prospective=None,*,fetch=False,profile=None,include=(),exclude=()):
    with g.isolated(source) as (repo,index):
        cat=apply.read_catalog(repo,catalog_commit); lock=cat['lock']; u.verify(repo,lock)
        selected=profiles.resolve(cat['manifest']['groups'],cat['order'],cat['profiles'],profile,include,exclude)
        # A broken accepted catalog is not an upstream conflict.
        apply.replay(repo,index,cat,lock['tree'],profiles.resolve(cat['manifest']['groups'],cat['order'],cat['profiles']))
        apply.replay(repo,index,cat,lock['tree'],selected)
        if fetch:
            prospective=fetch_revision(repo,u.URL,u.REF,prospective)
        m.require(m.match(m.OID,prospective),'Exact prospective commit required')
        tree=g.commit_tree(repo,prospective); g.check_objects(repo,tree)
        m.require(g.run(repo,'merge-base','--is-ancestor',lock['commit'],prospective,check=False).returncode==0,'Non-descendant upstream revision')
        old=g.entries(repo,lock['tree']); new=g.entries(repo,tree); changes=[]
        for p in sorted(g.changed(old,new)):
            owners=[]; classifications=[]
            for group in cat['manifest']['groups']:
                for patch in group['patches']:
                    for target,c in patch['changes'].items():
                        relation=m.path_relation(p,target)
                        if not relation: continue
                        owners.append(group['id'])
                        classifications.append(relation if relation!='exact' else 'identical-postimage' if g.pin(new.get(p))==c['after'] else 'deleted' if p not in new else 'added' if p not in old else 'mode-change' if old[p]['mode']!=new[p]['mode'] else 'modified-preimage')
                for e in group['extensions']:
                    d=e['destination']
                    if m.path_relation(p,d) or (d.startswith('aurorastorex-extensions/') and m.path_relation(p,'/'.join(d.split('/')[:2]))):
                        owners.append(group['id']); classifications.append('extension-overlap')
            changes.append(dict(path=p,owners=sorted(set(owners)),classification=sorted(set(classifications)) or ['unrelated'],build_review=p.endswith(('.gradle','.gradle.kts','.toml')) or p.startswith('gradle/') or p in ('gradle.properties','gradlew','gradlew.bat')))
        result=apply.replay(repo,index,cat,tree,selected,review=True)
        return dict(result,accepted=lock['commit'],prospective=prospective,prospective_tree=tree,changes=changes,selected=selected,lock_changed=False,source_provenance='FETCHED_OFFICIAL_REF' if fetch else 'LOCAL_OBJECT_ONLY',semantic_qualification='NOT_RUN')
