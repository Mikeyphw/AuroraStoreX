# SPDX-License-Identifier: GPL-3.0-or-later
"""M01A: strict catalog validation and deterministic dependency ordering."""
from __future__ import annotations
import hashlib
import json
import re
import unicodedata
from pathlib import Path

SCHEMA = 'aurorastorex.patch-manifest.v1'
ID = re.compile(r'p[0-9]{2}-[a-z][a-z0-9]*(?:-[a-z0-9]+)*\Z')
OID = re.compile(r'[0-9a-f]{40}\Z')
DIGEST = re.compile(r'[0-9a-f]{64}\Z')
PART = re.compile(r'[A-Za-z0-9_][A-Za-z0-9_.+-]*\Z')
MAX_JSON = 2 * 1024 * 1024
MAX_PAYLOAD = 32 * 1024 * 1024

class Refused(ValueError):
    pass

def require(ok, reason):
    if not ok:
        raise Refused(reason)

def exact(obj, keys):
    require(type(obj) is dict and set(obj) == set(keys), f'Invalid fields: expected {keys}')

def unique_pairs(pairs):
    obj = {}
    for k, v in pairs:
        require(k not in obj, f'Duplicate JSON key: {k}')
        obj[k] = v
    return obj

def decode(raw):
    require(len(raw) <= MAX_JSON, 'JSON exceeds limit')
    try:
        return json.loads(raw.decode('utf-8'), object_pairs_hook=unique_pairs,
                          parse_constant=lambda x: (_ for _ in ()).throw(Refused('Non-finite JSON')))
    except (UnicodeError, ValueError) as exc:
        raise Refused(f'Invalid JSON: {exc}') from exc

def match(pattern, value):
    return isinstance(value, str) and pattern.fullmatch(value) is not None

def safe_path(path, *, dotgithub=False):
    require(isinstance(path, str) and len(path) <= 512 and all(PART.fullmatch(p) or (dotgithub and p=='.github') for p in path.split('/')), 'Unsafe path')
    require(all(p.lower() != '.git' for p in path.split('/')), 'Git administrative path')
    return path

def path_relation(first, second):
    """Classify exact, structural and case/normalization aliases of Git paths."""
    a=first.split('/'); b=second.split('/')
    for x,y in zip(a,b):
        if unicodedata.normalize('NFC',x).casefold()!=unicodedata.normalize('NFC',y).casefold():
            return None
        if x!=y:
            return 'case-alias'
    return 'exact' if len(a)==len(b) else 'structural-collision'

def target_path(path, group=None):
    # Application code is the normal integration surface. Identity and release
    # groups additionally own narrowly scoped, explicitly reviewed metadata.
    role=group[:3] if isinstance(group,str) else None
    release=role in ('p12','p13')
    safe_path(path,dotgithub=release and isinstance(path,str) and path.startswith('.github/'))
    ordinary=path.startswith(('app/src/', 'app/schemas/', 'aurorastorex-extensions/')) or path in {'app/build.gradle.kts','app/build.gradle','build.gradle.kts','build.gradle','settings.gradle.kts','settings.gradle','gradle/libs.versions.toml','gradle.properties'}
    identity=role=='p00' and (path=='README.md' or path.startswith('fastlane/metadata/android/'))
    controls=release and (path.startswith('scripts/ci/aurorastorex/') or path in {'gradle/wrapper/gradle-wrapper.properties','gradlew','gradlew.bat'} or re.fullmatch(r'\.github/workflows/aurx-[a-z0-9-]+\.ya?ml',path) or re.fullmatch(r'\.github/actions/aurx-[a-z0-9-]+/.+',path))
    release_metadata=role=='p13' and path=='updates.json'
    require(ordinary or identity or controls or release_metadata, f'Unapproved application integration path: {path}')
    return path

def pin(value):
    if value is not None:
        exact(value, ('blob','mode'))
        require(match(OID, value['blob']) and value['mode'] in ('100644','100755'), 'Invalid regular-file Git blob pin')

def payload_entry(entry, prefix):
    p = safe_path(entry['file'],dotgithub=prefix.startswith(('extensions/p12-','extensions/p13-')))
    require(p.startswith(prefix) and len(p) > len(prefix), 'Payload outside own group')
    require(match(DIGEST, entry['sha256']), 'Invalid SHA-256')
    require(type(entry['bytes']) is int and (0 if 'destination' in entry else 1) <= entry['bytes'] <= MAX_PAYLOAD, 'Invalid payload size')
    return p

def order_groups(groups):
    by = {g['id']:g for g in groups}
    remaining = set(by)
    ordered = []
    while remaining:
        ready = sorted(k for k in remaining if set(by[k]['requires']) <= set(ordered))
        require(ready, 'Dependency cycle')
        ordered.extend(ready)
        remaining.difference_update(ready)
    return ordered

def validate(raw):
    value = decode(raw)
    exact(value, ('schema','groups'))
    require(value['schema'] == SCHEMA and type(value['groups']) is list and 0 < len(value['groups']) <= 100, 'Invalid schema or groups')
    groups = value['groups']; ids = set(); numbers = set(); files = set()
    for g in groups:
        exact(g, ('id','title','state','requires','patches','extensions'))
        name = g['id']
        require(match(ID,name) and name not in ids and name[:3] not in numbers, 'Invalid or duplicate feature ID')
        ids.add(name); numbers.add(name[:3])
        require(isinstance(g['title'],str) and 0 < len(g['title']) <= 200, 'Invalid feature title')
        require(g['state'] in ('planned','active'), 'Unknown feature state')
        req = g['requires']
        require(type(req) is list and all(match(ID,x) for x in req) and len(set(req)) == len(req) and name not in req, 'Invalid dependencies')
        require(type(g['patches']) is list and type(g['extensions']) is list, 'Invalid payload lists')
        require(bool(g['patches'] or g['extensions']) == (g['state']=='active'), 'Planned groups must be empty; active groups require payloads')
        for i,p in enumerate(g['patches'],1):
            exact(p, ('file','sha256','bytes','changes'))
            path = payload_entry(p, f'patches/{name}/')
            require(re.fullmatch(rf'patches/{name}/{i:04d}-[a-z0-9][a-z0-9-]*\.patch', path), 'Invalid patch sequence')
            require(path not in files, 'Duplicate payload'); files.add(path)
            require(type(p['changes']) is dict and p['changes'], 'Empty patch changes')
            for target, change in p['changes'].items():
                target_path(target,name); exact(change, ('before','after'))
                pin(change['before']); pin(change['after'])
                require(change['before'] != change['after'], 'No-op path change')
        for e in g['extensions']:
            exact(e, ('file','sha256','bytes','destination','after'))
            path = payload_entry(e, f'extensions/{name}/')
            require(path not in files, 'Duplicate payload'); files.add(path)
            target_path(e['destination'],name); pin(e['after'])
            if e['destination'].startswith('aurorastorex-extensions/'):
                require(e['destination'].startswith(f'aurorastorex-extensions/{name}/'), 'Extension module belongs to another group')
            require(e['after'] is not None, 'Extension must create a regular file')
    by = {g['id']:g for g in groups}
    for g in groups:
        require(set(g['requires']) <= ids, 'Unknown dependency')
        if g['state']=='active':
            require(all(by[x]['state']=='active' for x in g['requires']), 'Active group depends on planned group')
    order = order_groups(groups); ancestors = {}; changes = {}; prefix_owners={}; leaf_owners={}
    for name in order:
        g = by[name]; ancestors[name] = set(g['requires'])
        for dep in g['requires']:
            ancestors[name].update(ancestors[dep])
        # Extensions precede integration patches within each group.
        sequence = [(e['destination'], None, e['after']) for e in g['extensions']]
        sequence += [(t,c['before'],c['after']) for p in g['patches'] for t,c in p['changes'].items()]
        for target,before,after in sequence:
            if target.startswith('aurorastorex-extensions/'):
                parts=target.split('/')
                require(len(parts)>2 and parts[1] in ({name}|ancestors[name]), 'Unowned module path')
            # Prefix ownership makes the structural dependency check scale with
            # path depth and group count, not the square of the file inventory.
            parts=target.split('/'); allowed={name}|ancestors[name]
            prefixes=[]
            for i in range(1,len(parts)+1):
                literal='/'.join(parts[:i]); canonical=unicodedata.normalize('NFC',literal).casefold()
                spellings=prefix_owners.get(canonical,{})
                conflict=set().union(*(owners for spelling,owners in spellings.items() if spelling!=literal))
                if i<len(parts): conflict.update(leaf_owners.get(canonical,set()))
                else:
                    # All descendants share this canonical prefix. An exact
                    # path's ownership chain is checked separately below.
                    conflict.update(set().union(*spellings.values())-leaf_owners.get(canonical,set()))
                require(conflict<=allowed,f'Unordered structural ownership: {target} (owners {sorted(conflict-allowed)})')
                prefixes.append((canonical,literal))
            if target in changes:
                owner, previous = changes[target]
                require(owner == name or owner in ancestors[name], f'Unordered overlapping ownership: {target}')
                require(before == previous, f'Broken pre/post image chain: {target}')
            changes[target] = (name,after)
            for canonical,literal in prefixes: prefix_owners.setdefault(canonical,{}).setdefault(literal,set()).add(name)
            leaf_owners.setdefault(prefixes[-1][0],set()).add(name)
    return value, order

def validate_payloads(root, value):
    root = Path(root).resolve(strict=True); declared = set()
    for g in value['groups']:
        for e in g['patches'] + g['extensions']:
            path = e['file']; declared.add(path); p = root
            for part in path.split('/'):
                p = p / part
                require(not p.is_symlink(), f'Symlink payload: {path}')
            require(p.is_file() and p.stat().st_size == e['bytes'], f'Missing or wrong-size payload: {path}')
            data = p.read_bytes()
            require(len(data) == e['bytes'] and hashlib.sha256(data).hexdigest() == e['sha256'], f'Payload digest mismatch: {path}')
            if 'destination' in e:
                blob = hashlib.sha1(b'blob '+str(len(data)).encode()+b'\0'+data).hexdigest()
                require(blob == e['after']['blob'], f'Extension blob mismatch: {path}')
    present = set()
    for name in ('patches','extensions'):
        base = root/name
        require(not base.is_symlink(), f'Symlink payload root: {name}')
        if not base.exists(): continue
        require(base.is_dir(), f'Invalid payload root: {name}')
        for p in base.rglob('*'):
            require(not p.is_symlink(), f'Symlink in payload root: {p}')
            if not p.is_dir():
                require(p.is_file(), f'Non-regular payload: {p}')
                present.add(p.relative_to(root).as_posix())
    require(present == declared, f'Undeclared or missing payloads: {sorted(present ^ declared)}')
    return sorted(declared)
