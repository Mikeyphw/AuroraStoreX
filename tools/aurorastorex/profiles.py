# SPDX-License-Identifier: GPL-3.0-or-later
from .manifest import decode, exact, require
SCHEMA='aurorastorex.profiles.v1'
BUILTINS={'all','upstream-only'}

def resolve(groups,order,profiles,name=None,include=(),exclude=()):
    if name is None: name='upstream-only' if include else 'all'
    active={g['id']:g for g in groups if g['state']=='active'}
    require(name in BUILTINS or name in profiles,'Unknown profile')
    roots=set(active) if name=='all' else set() if name=='upstream-only' else set(profiles[name]['include'])
    omitted=set() if name in BUILTINS else set(profiles[name]['exclude'])
    require(len(set(include))==len(include) and len(set(exclude))==len(exclude),'Duplicate explicit selection')
    roots.update(include); omitted.update(exclude)
    require((roots|omitted)<=active.keys(),'Unknown or inactive feature selection')
    require(not set(include)&omitted,'Explicitly included feature excluded')
    if name!='all': require(not roots&omitted,'Named profile includes excluded feature')
    chosen=roots-omitted; pending=list(chosen)
    while pending:
        for dep in active[pending.pop()]['requires']:
            require(dep not in omitted,f'Excluded required dependency: {dep}')
            require(dep in active,'Inactive dependency')
            if dep not in chosen: chosen.add(dep); pending.append(dep)
    return [x for x in order if x in chosen]

def load(raw,groups,order):
    import re
    v=decode(raw); exact(v,('schema','profiles')); require(v['schema']==SCHEMA and type(v['profiles']) is dict,'Invalid profile schema')
    for name,p in v['profiles'].items():
        require(re.fullmatch(r'[a-z][a-z0-9-]{0,63}',name) and name not in BUILTINS,'Invalid profile name')
        exact(p,('include','exclude'))
        for k in ('include','exclude'):
            require(type(p[k]) is list and all(isinstance(x,str) for x in p[k]) and len(set(p[k]))==len(p[k]),'Invalid profile selection')
        resolve(groups,order,v['profiles'],name)
    return v['profiles']


def qualification_selections(groups,order,profiles):
    """Qualify declared profiles and every individually selectable feature closure."""
    result={name:resolve(groups,order,profiles,name) for name in sorted(set(profiles)|BUILTINS)}
    for group in groups:
        if group['state']=='active':
            name=group['id']
            result['feature:'+name]=resolve(groups,order,profiles,'upstream-only',include=[name])
    return result
