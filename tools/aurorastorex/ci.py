# SPDX-License-Identifier: GPL-3.0-or-later
"""M02: committed CI routing, exact generated source and result evidence."""
import argparse
import hashlib
import json
import os
import shutil
import stat
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET
from . import apply, compatibility, export, gitstore as g, manifest as m, profiles, upstream as u

POLICY = 'config/aurorastorex/ci.json'
DOWNLOAD_GROUP = 'p03-download-reliability'
DOWNLOAD_TEST_CLASS = 'com.aurora.store.aurx.download.DownloadLifecycleTest'
DOWNLOAD_TESTS = frozenset(('roomRetryAndOldNotificationTupleCannotCancelReplacement',
    'workManagerUniqueGenerationAndCompetingRequests', 'realTlsResumeAndWatchdogCancelsSlowDrip'))
VERIFIER_GROUP = 'p02-apk-verification'
VERIFIER_TEST_CLASS = 'com.aurora.store.aurx.verification.ApkSetVerifierTest'
VERIFIER_COMPAT_IMAGES = tuple(f'system-images;android-{api};google_apis;x86_64' for api in (23, 28, 35))
VERIFIER_TESTS = frozenset(('signedSplitSetAndStableHandoff', 'exactVersionAndSignerMismatch',
    'unsignedMissingBaseAndDuplicate', 'expectedBytesHashAndSymlinkRefused',
    'realInstalledDebugApkAndSignerPin', 'stagedTamperingAndClosedProofRefused',
    'realModernSignatureTamperingRejected'))


def instrumentation_images(policy, selected):
    return tuple(dict.fromkeys((policy['emulator'],) + (VERIFIER_COMPAT_IMAGES if VERIFIER_GROUP in selected else ())))


def instrumentation_matrix(repo, head, plan):
    choices = selections(apply.read_catalog(repo,head))
    rows=[]
    for row in plan['matrix']['include']:
        for image in instrumentation_images(plan['policy'], choices[row['selection']]):
            api=image.split(';')[1].split('-')[1]
            rows.append(dict(row,id=row['id']+'-api'+api,image=image,
                test_class='' if image==plan['policy']['emulator'] else VERIFIER_TEST_CLASS))
    m.require(len(rows)<=256,'Instrumentation matrix exceeds GitHub capacity; split the reviewed catalog')
    return {'include':rows}


def require_verifier_tests(reports, *, only=False):
    actual=[]
    for path in reports:
        for case in ET.parse(path).iter('testcase'):
            if case.get('classname')==VERIFIER_TEST_CLASS:
                actual.append(case.get('name'))
            elif only:
                raise m.Refused('Unexpected testcase in verifier compatibility lane')
    m.require(len(actual)==len(VERIFIER_TESTS) and set(actual)==VERIFIER_TESTS,
        'Incomplete or duplicate verifier instrumentation test inventory')


def require_download_tests(reports):
    actual=[case.get('name') for path in reports for case in ET.parse(path).iter('testcase')
            if case.get('classname')==DOWNLOAD_TEST_CLASS]
    m.require(len(actual)==len(DOWNLOAD_TESTS) and set(actual)==DOWNLOAD_TESTS,
              'Incomplete or duplicate M05 instrumentation inventory')


def encode(value):
    return json.dumps(value, sort_keys=True, separators=(',', ':'))


def read_policy(repo, catalog):
    es = g.entries(repo, g.commit_tree(repo, catalog))
    e = es.get(POLICY)
    m.require(e and e['mode'] == '100644' and e['kind'] == 'blob', 'Missing committed CI policy')
    p = m.decode(g.object_bytes(repo, 'blob', e['blob']))
    m.exact(p, ('schema', 'java', 'platform', 'build_tools', 'emulator', 'release_group'))
    m.require(p['schema'] == 'aurorastorex.ci.v1' and type(p['java']) is int and 17 <= p['java'] <= 99, 'Invalid CI Java policy')
    m.require(m.match(re.compile(r'android-[0-9]+(?:\.[0-9]+)?'), p['platform']), 'Invalid compile platform')
    m.require(m.match(re.compile(r'[0-9]+\.[0-9]+\.[0-9]+'), p['build_tools']), 'Invalid build tools')
    m.require(m.match(re.compile(r'system-images;android-[0-9]+;google_apis;x86_64'), p['emulator']), 'Invalid emulator image')
    m.require(p['release_group'] == 'p13-release', 'Invalid release prerequisite')
    return p


def catalog_infrastructure(path):
    # These paths belong to the catalog, not to the generated application.
    # All upstream-owned application/build/README changes must be payloads.
    return path.startswith(('config/aurorastorex/','tools/aurorastorex/','tests/aurorastorex/','docs/aurorastorex/','patches/','extensions/','scripts/ci/aurorastorex/')) or bool(re.fullmatch(r'\.github/workflows/aurx-[a-z0-9-]+\.ya?ml',path) or re.fullmatch(r'\.github/actions/aurx-[a-z0-9-]+/.+',path))


def audit_catalog(repo, catalog, cat=None):
    cat=cat or apply.read_catalog(repo,catalog)
    u.verify(repo,cat['lock'])
    m.require(g.run(repo,'merge-base','--is-ancestor',cat['lock']['commit'],catalog,check=False).returncode==0,'Catalog does not descend from accepted upstream')
    accepted=g.entries(repo,cat['lock']['tree'])
    current=g.entries(repo,g.commit_tree(repo,catalog))
    changed=g.changed(accepted,current)
    for path in sorted(changed):
        m.require(catalog_infrastructure(path),'Direct upstream-owned catalog drift; use a patch: '+path)
        # The catalog must not shadow upstream-owned files in a reserved
        # namespace. A collision must be resolved explicitly before a new lock.
        m.require(path not in accepted and current.get(path) is not None and current[path]['kind']=='blob' and current[path]['mode'] in ('100644','100755'),'Upstream or nonregular catalog infrastructure collision: '+path)
        m.require(not any(m.path_relation(path,q) for q in accepted),'Catalog infrastructure structural collision: '+path)
    return sorted(changed)


def infrastructure_collisions(repo, cat, prospective_tree, infrastructure):
    accepted=g.entries(repo,cat['lock']['tree']); future=g.entries(repo,prospective_tree)
    return [dict(upstream=p,catalog=q,relation=m.path_relation(p,q)) for p in sorted(g.changed(accepted,future)) for q in infrastructure if m.path_relation(p,q)]


def selections(cat):
    return profiles.qualification_selections(cat['manifest']['groups'], cat['order'], cat['profiles'])


def route(repo, head, base=None, *, force=False, prospective=None):
    cat = apply.read_catalog(repo, head)
    audit_catalog(repo,head,cat)
    policy = read_policy(repo, head)
    matrix = selections(cat)
    current = g.entries(repo, g.commit_tree(repo, head))
    changed = []
    impacted = set()
    global_change = bool(force or prospective or not base or base == '0' * 40)
    reason = 'full-or-prospective' if global_change else 'feature-owned-change'
    if base and base != '0' * 40:
        # An unavailable or divergent base never authorizes reduced testing.
        m.require(m.match(m.OID, base), 'Invalid CI base SHA')
        if g.run(repo, 'cat-file', '-e', base+'^{commit}', check=False).returncode != 0:
            global_change = True
            reason = 'base-unavailable'
        else:
            previous = g.entries(repo, g.commit_tree(repo, base))
            changed = sorted(g.changed(previous, current))
            if g.run(repo, 'merge-base', '--is-ancestor', base, head, check=False).returncode != 0:
                global_change = True
                reason = 'non-ancestor-base'
            # No catalog at pristine predecessor means this is the foundation.
            if apply.ROOT+'patches.json' not in previous:
                global_change = True
                reason = 'initial-catalog'
            else:
                try:
                    old = apply.read_catalog(repo, base)
                    audit_catalog(repo,base,old)
                    read_policy(repo,base)
                except (ValueError,OSError):
                    # A corrected catalog must be qualifiable even if the
                    # comparison baseline was itself broken. Never reduce tests.
                    global_change = True
                    reason = 'invalid-previous-catalog'
                else:
                    old_by = {x['id']: x for x in old['manifest']['groups']}
                    new_by = {x['id']: x for x in cat['manifest']['groups']}
                    impacted.update(x for x in old_by.keys() | new_by.keys() if old_by.get(x) != new_by.get(x))
                    if old['lock'] != cat['lock'] or old['profiles'] != cat['profiles']:
                        global_change = True
                        reason = 'lock-or-profile-change'
                    owners = {d['file']: group['id'] for c in (old,cat) for group in c['manifest']['groups'] for d in group['patches']+group['extensions']}
                    for path in changed:
                        if path in owners:
                            impacted.add(owners[path])
                        elif path == apply.ROOT+'patches.json' or path.startswith('docs/aurorastorex/'):
                            continue
                        else:
                            # Build/dependency/CI/tool/test changes and unknown upstream paths.
                            global_change = True
                            reason = 'global-or-unknown-change'
                    # Retirements or dependency changes can alter a formerly selected
                    # closure even if the retired group is no longer in the new one.
                    if any(x not in new_by or old_by.get(x, {}).get('requires') != new_by[x]['requires'] or new_by[x]['state'] != 'active' for x in impacted):
                        global_change = True
                        reason = 'dependency-or-retirement-change'
    if not global_change and not impacted:
        reason = 'documentation-or-no-change'
    selected = {}
    for name, groups in matrix.items():
        if global_change or impacted.intersection(groups):
            key = tuple(groups)
            # Prefer the full profile name when equivalent to another closure.
            if key not in selected or name == 'all':
                selected[key] = name
    rows = [dict(selection=name, id=hashlib.sha256(encode(list(key)).encode()).hexdigest()[:16]) for key,name in selected.items()]
    m.require(len(rows) <= 256, 'CI matrix exceeds GitHub capacity; split the reviewed catalog')
    return dict(schema='aurorastorex.ci-plan.v1', catalog=head, base=base, upstream=cat['lock']['commit'], prospective=prospective, reason=reason, changed=changed, impacted=sorted(impacted), matrix={'include':rows}, needs_android=bool(rows), policy=policy)


def prepare(repo, catalog, selection, destination, prospective=None, *, release=False):
    cat = apply.read_catalog(repo, catalog)
    infrastructure=audit_catalog(repo,catalog,cat)
    policy = read_policy(repo, catalog)
    choices = selections(cat)
    m.require(selection in choices, 'Unknown committed CI selection')
    selected = choices[selection]
    if release:
        groups={x['id']:x for x in cat['manifest']['groups']}
        m.require(not prospective and selection == 'all' and policy['release_group'] in selected and 'p12-qualification' in selected and 'p12-qualification' in groups[policy['release_group']]['requires'], 'Production release requires active release group, qualification prerequisite and accepted full stack')
    with g.isolated(repo) as (store,index):
        u.verify(store, cat['lock'])
        # Validate the accepted profile first, including disabled payload integrity.
        apply.replay(store,index,cat,cat['lock']['tree'],selected)
        base = cat['lock']['commit']
        if prospective:
            m.require(m.match(m.OID, prospective), 'Invalid prospective SHA')
            base = compatibility.fetch_revision(store,u.URL,u.REF,prospective)
            m.require(g.run(store,'merge-base','--is-ancestor',cat['lock']['commit'],base,check=False).returncode == 0,'Non-descendant prospective source')
        tree = g.commit_tree(store,base)
        g.check_objects(store,tree)
        m.require(not infrastructure_collisions(store,cat,tree,infrastructure),'Prospective catalog infrastructure collision')
        result = apply.replay(store,index,cat,tree,selected)
        out = export.export(store,base,result['tree'],destination)
    return dict(schema='aurorastorex.ci-source.v1',catalog=catalog,upstream=base,accepted_upstream=cat['lock']['commit'],selection=selection,selected=selected,tree=result['tree'],commit=out['commit'],prospective=bool(prospective),policy=policy)


def review(repo, catalog):
    cat = apply.read_catalog(repo,catalog)
    infrastructure=audit_catalog(repo,catalog,cat)
    # Fetch once and use the same admitted prospective revision for every closure.
    with g.isolated(repo) as (store,index):
        prospective = compatibility.fetch_revision(store,u.URL,u.REF)
        # Review with local object only after the official ref was bound above.
        reports = {}
        seen = set()
        for name,groups in selections(cat).items():
            if tuple(groups) in seen:
                continue
            seen.add(tuple(groups))
            reports[name] = compatibility.review(store,catalog,prospective,profile='upstream-only',include=groups)
        collisions=infrastructure_collisions(store,cat,g.commit_tree(store,prospective),infrastructure)
        clean = not collisions and all(x['status'] == 'REPLAYED' for x in reports.values())
        return dict(catalog_collisions=collisions,schema='aurorastorex.upstream-review.v1',catalog=catalog,accepted=cat['lock']['commit'],prospective=prospective,changed=prospective!=cat['lock']['commit'],compatible=clean,reports=reports,lock_changed=False,semantic_qualification='NOT_RUN')


def verify_source(repo, catalog, checkout, source):
    m.exact(source, ('schema','catalog','upstream','accepted_upstream','selection','selected','tree','commit','prospective','policy'))
    m.require(source['schema']=='aurorastorex.ci-source.v1' and source['catalog']==catalog, 'Evidence catalog mismatch')
    cat=apply.read_catalog(repo,catalog)
    infrastructure=audit_catalog(repo,catalog,cat)
    choices=selections(cat)
    m.require(source['selection'] in choices and source['selected']==choices[source['selection']], 'Evidence feature selection mismatch')
    m.require(source['policy']==read_policy(repo,catalog) and source['accepted_upstream']==cat['lock']['commit'], 'Evidence policy or accepted lock mismatch')
    m.require(type(source['prospective']) is bool and (source['prospective'] or source['upstream']==cat['lock']['commit']), 'Evidence upstream mismatch')
    with g.isolated(repo) as (store,index):
        # Prospective objects were fetched in prepare and exported independently.
        # Rehash them now; the exact receipt SHA must agree with the checkout.
        obj=Path(g.out(checkout,'rev-parse','--path-format=absolute','--git-path','objects')).resolve(strict=True)
        m.require(not any(x in str(obj) for x in ('\n','\r')), 'Unsafe checkout object path')
        with (store/'objects/info/alternates').open('a') as f: f.write(str(obj)+'\n')
        u.verify(store,cat['lock'])
        base=source['upstream']; tree=g.commit_tree(store,base); g.check_objects(store,tree)
        m.require(g.run(store,'merge-base','--is-ancestor',cat['lock']['commit'],base,check=False).returncode==0,'Evidence upstream ancestry mismatch')
        m.require(not infrastructure_collisions(store,cat,tree,infrastructure),'Evidence prospective infrastructure collision')
        result=apply.replay(store,index,cat,tree,source['selected'])
        m.require(result['tree']==source['tree'] and export.expected_commit(store,base,result['tree'])==source['commit'],'Evidence generated tree mismatch')
    return True


def report_counts(paths):
    """Validate actual leaf testcases and every declared aggregate recursively."""
    keys = ('tests', 'failures', 'errors', 'skipped')
    def check(node):
        m.require(node.tag in ('testsuite', 'testsuites'), 'Unrecognized JUnit XML root')
        counts = dict.fromkeys(keys, 0)
        m.require(not any(c.tag in ('failure','error','skipped') for c in node), 'Unexpected suite-level outcome')
        children = [c for c in node if c.tag in ('testsuite', 'testsuites')]
        cases = node.findall('testcase')
        m.require(not (children and cases) and (node.tag == 'testsuite' or not cases), 'Mixed or invalid JUnit hierarchy')
        for child in children:
            for key, number in check(child).items(): counts[key] += number
        for case in cases:
            m.require(bool(case.get('name', '').strip()), 'Unnamed testcase')
            outcomes = [key for tag, key in [('failure','failures'),('error','errors'),('skipped','skipped')] for _ in case.findall(tag)]
            m.require(len(outcomes)<=1,'Conflicting testcase outcomes')
            counts['tests'] += 1
            for key in outcomes: counts[key] += 1
        for key in keys:
            if key in node.attrib:
                value=node.attrib[key]
                m.require(re.fullmatch(r'[0-9]+',value) is not None and int(value)==counts[key], 'Inconsistent JUnit aggregate: '+key)
        return counts
    counts=dict.fromkeys(keys,0); identities=set()
    m.require(paths, 'No test result XML files')
    for path in map(Path,paths):
        m.require(path.is_file() and not path.is_symlink(), 'Invalid test result path')
        st=path.stat(); identity=(st.st_dev,st.st_ino)
        m.require(identity not in identities, 'Duplicate test result identity'); identities.add(identity)
        # Gradle emits ordinary JUnit XML, not DTDs/entities.
        raw=path.read_bytes()
        m.require(b'\0' not in raw,'Unsupported JUnit XML encoding')
        m.require(not re.search(br'<!\s*(?:DOCTYPE|ENTITY)\b',raw,re.I), 'Unexpected JUnit DTD/entity')
        for key,number in check(ET.fromstring(raw)).items(): counts[key]+=number
    m.require(counts['tests'] > counts['skipped'] and not counts['failures'] and not counts['errors'], 'No successful executed tests or failing test results')
    return counts


def verify_built_checkout(checkout, source):
    """Git diff/stat flags are not byte-level evidence. Allow only build outputs."""
    m.require(g.out(checkout,'rev-parse','HEAD')==source['commit'] and g.commit_tree(checkout,source['commit'])==source['tree'],'Generated source identity drift')
    m.require((checkout/'.git').is_dir() and not (checkout/'.git').is_symlink(),'Generated source is not a standalone checkout')
    m.require(Path(g.out(checkout,'rev-parse','--absolute-git-dir')).resolve()==checkout/'.git','Unexpected Git directory')
    m.require(not any(os.path.lexists(checkout/'.git/objects/info'/p) for p in ('alternates','http-alternates')),'External Git object dependency')
    entries=export.inventory(checkout,source['tree'])
    export.verify_index(checkout,entries)
    parents=set()
    for name,(mode,blob) in entries.items():
        path=checkout/name
        for parent in path.parents:
            if parent==checkout: break
            if parent not in parents:
                m.require(parent.is_dir() and not parent.is_symlink(),'Aliased source directory: '+name)
                parents.add(parent)
        st=path.lstat()
        if mode=='120000':
            m.require(stat.S_ISLNK(st.st_mode),'Source symlink mode drift: '+name)
            target=os.readlink(path); export.check_link(name,target)
            resolved=path.resolve(strict=False)
            m.require(resolved.is_relative_to(checkout) and not resolved.is_relative_to(checkout/'.git'),'Source symlink escapes checkout: '+name)
            data=target.encode()
        else:
            m.require(stat.S_ISREG(st.st_mode) and bool(st.st_mode & 0o111)==(mode=='100755'),'Source file mode drift: '+name)
            data=path.read_bytes()
        m.require(export.blob_hash(data)==blob,'Build modified tracked source: '+name)
    # Never use --exclude-standard: ignored files can also be build inputs.
    modules={str(Path(p).parent) for p in entries if Path(p).name in ('build.gradle','build.gradle.kts')}
    allowed={'.gradle','.kotlin','build'}|{f'{p}/build' for p in modules if p!='.'}
    for raw in g.run(checkout,'ls-files','--others','-z').split(b'\0'):
        if not raw: continue
        name=raw.decode('utf8')
        m.require(any(name.startswith(prefix+'/') for prefix in allowed),'Unreviewed generated '+('Room schema: ' if name.startswith('app/schemas/') else 'source input: ')+name)
    return True


def lane_paths(checkout,lane,reports,artifacts):
    report_root={'android':'app/build/test-results/testVanillaDebugUnitTest','instrumentation':'app/build/outputs/androidTest-results/connected'}.get(lane)
    apk_names={'android':('app/build/outputs/apk/vanilla/debug/app-vanilla-debug.apk','app/build/outputs/apk/androidTest/vanilla/debug/app-vanilla-debug-androidTest.apk'),
               'instrumentation':('app/build/outputs/apk/vanilla/debug/app-vanilla-debug.apk','app/build/outputs/apk/androidTest/vanilla/debug/app-vanilla-debug-androidTest.apk'),
               'release':('app/build/outputs/apk/vanilla/release/app-vanilla-release-unsigned.apk',)}[lane]
    def checked(path):
        path=Path(path).absolute()
        m.require(path.is_file() and path.resolve(strict=True)==path and path.is_relative_to(checkout),'Invalid or aliased lane output: '+str(path))
        return path
    actual=[checked(p) for p in reports]; apks=[checked(p) for p in artifacts]
    m.require(set(apks)=={checkout/p for p in apk_names} and len(apks)==len(apk_names),'Unexpected or incomplete lane APK inventory')
    if report_root:
        root=checkout/report_root
        discovered={p for p in root.rglob('TEST-*.xml') if p.is_file()}
        m.require(set(actual)==discovered and len(actual)==len(discovered) and actual,'Incomplete or unexpected lane test report inventory')
    else: m.require(not actual,'Unexpected release test reports')
    return actual,apks


def read_device(path, policy, image=None):
    m.require(path is not None,'Missing emulator evidence')
    data=m.decode(Path(path).read_bytes())
    m.exact(data,('serial','api','abi','qemu'))
    expected=int((image or policy['emulator']).split(';')[1].split('-')[1])
    m.require(isinstance(data['serial'],str) and re.fullmatch(r'emulator-[0-9]+',data['serial']) is not None and type(data['api']) is int and data['api']==expected and data['abi']=='x86_64' and data['qemu']=='1','Unexpected hosted emulator identity')
    return data


def sha256(path):
    with path.open('rb') as stream:
        h=hashlib.sha256()
        for block in iter(lambda:stream.read(1024*1024),b''): h.update(block)
    return h.hexdigest()


def signature_evidence(paths, output):
    expected={'app-signature.txt','test-signature.txt'}; result={}
    for path in map(Path,paths):
        m.require(path.is_file() and not path.is_symlink() and path.parent.resolve()==output.parent.resolve() and path.name in expected and path.name not in result,'Unexpected APK signature evidence path')
        matches=re.findall(r'^Signer #[0-9]+ certificate SHA-256 digest: ([0-9a-fA-F]{64})$',path.read_text(),re.M)
        m.require(matches and len(matches)==len(set(x.lower() for x in matches)),'Missing or duplicate APK certificate fingerprint')
        result[path.name]=dict(certificates=sorted(x.lower() for x in matches),bytes=path.stat().st_size,sha256=sha256(path))
    m.require(set(result)==expected,'Missing APK signature evidence')
    return result


def seal(checkout, source, lane, output, *, reports=(), artifacts=(), run_id='', run_attempt='', device=None, signatures=(), expected_emulator=None):
    m.require(lane in ('android','instrumentation','release'), 'Unknown CI lane')
    checkout=Path(checkout).resolve(strict=True); output=Path(output)
    verify_built_checkout(checkout,source)
    report_paths,apk_paths=lane_paths(checkout,lane,reports,artifacts)
    counts=report_counts(report_paths) if lane!='release' else None
    m.require(counts is None or counts['skipped']==0,'Hosted test skips require explicit review')
    if lane=='instrumentation':
        image=expected_emulator or source['policy']['emulator']
        m.require(image in instrumentation_images(source['policy'],source['selected']), 'Unapproved emulator lane')
        if VERIFIER_GROUP in source['selected']:
            require_verifier_tests(report_paths,only=image!=source['policy']['emulator'])
        if DOWNLOAD_GROUP in source['selected'] and image==source['policy']['emulator']:
            require_download_tests(report_paths)
        device_data=read_device(device,source['policy'],image)
    else:
        m.require(expected_emulator is None,'Unexpected emulator lane')
        device_data=None
    m.require(lane=='instrumentation' or device is None,'Unexpected emulator evidence')
    m.require(lane!='release' or not signatures,'Unexpected debug signature evidence for unsigned release')
    m.require(re.fullmatch(r'[1-9][0-9]*',run_id) is not None and re.fullmatch(r'[1-9][0-9]*',run_attempt) is not None,'Invalid hosted run identity')
    signature_data=signature_evidence(signatures,output) if lane!='release' else {}
    m.require(not os.path.lexists(output),'Existing CI receipt; use a fresh evidence directory')
    # Preserve paths relative to the uploaded evidence directory, so consumers
    # can verify them after the runner disappears. Do not depend on temp paths.
    report_hashes={}; items={}
    output.parent.mkdir(parents=True,exist_ok=True)
    for p in sorted(report_paths):
        key='reports/'+p.relative_to(checkout).as_posix()
        dest=output.parent/key; dest.parent.mkdir(parents=True,exist_ok=True)
        shutil.copyfile(p,dest); report_hashes[key]=dict(bytes=dest.stat().st_size,sha256=sha256(dest))
    for p in apk_paths:
        m.require(p.stat().st_size>0 and p.name not in items,'Invalid or duplicate APK artifact')
        dest=output.parent/p.name; shutil.copyfile(p,dest)
        items[p.name]=dict(bytes=dest.stat().st_size,sha256=sha256(dest))
    receipt=dict(schema='aurorastorex.ci-evidence.v1',status='PASS',lane=lane,source=source,tests=counts,test_reports=report_hashes,artifacts=items,device=device_data,signatures=signature_data,run_id=run_id,run_attempt=run_attempt,physical_device_qualified=False,release_qualified=False)
    # No success receipt until all evidence has been preserved.
    staged=output.with_suffix('.tmp'); staged.write_text(encode(receipt)+'\n'); os.replace(staged,output)
    return receipt


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--repo',type=Path,default=Path.cwd())
    parser.add_argument('--catalog',required=True)
    sub=parser.add_subparsers(dest='command',required=True)
    plan=sub.add_parser('plan'); plan.add_argument('--base'); plan.add_argument('--force',action='store_true'); plan.add_argument('--prospective'); plan.add_argument('--github-output',type=Path); plan.add_argument('--instrumentation',action='store_true')
    pre=sub.add_parser('prepare'); pre.add_argument('--selection',required=True); pre.add_argument('--destination',type=Path,required=True); pre.add_argument('--prospective'); pre.add_argument('--release',action='store_true')
    sub.add_parser('audit-catalog')
    rev=sub.add_parser('review'); rev.add_argument('--github-output',type=Path)
    p=sub.add_parser('seal'); p.add_argument('--checkout',type=Path,required=True); p.add_argument('--source',type=Path,required=True); p.add_argument('--lane',required=True); p.add_argument('--output',type=Path,required=True); p.add_argument('--report',action='append',default=[]); p.add_argument('--artifact',action='append',default=[]); p.add_argument('--run-id',default=''); p.add_argument('--run-attempt',default=''); p.add_argument('--device',type=Path); p.add_argument('--signature',action='append',default=[]); p.add_argument('--expected-selection',required=True); p.add_argument('--expected-prospective',default=''); p.add_argument('--expected-emulator')
    a=parser.parse_args()
    try:
        if a.command=='plan':
            result=route(a.repo,a.catalog,a.base,force=a.force,prospective=a.prospective)
            if a.instrumentation: result['matrix']=instrumentation_matrix(a.repo,a.catalog,result)
            outputs=dict(matrix=encode(result['matrix']),needs_android=str(result['needs_android']).lower())
        elif a.command=='audit-catalog':
            result=dict(status='CATALOG_VERIFIED',catalog=a.catalog,infrastructure=audit_catalog(a.repo,a.catalog)); outputs={}
        elif a.command=='review':
            result=review(a.repo,a.catalog); outputs=dict(prospective=result['prospective'],changed=str(result['changed']).lower(),compatible=str(result['compatible']).lower())
        elif a.command=='prepare':
            result=prepare(a.repo,a.catalog,a.selection,a.destination,a.prospective,release=a.release); outputs={}
        else:
            source=m.decode(a.source.read_bytes()); verify_source(a.repo,a.catalog,a.checkout,source)
            m.require(source['selection']==a.expected_selection and (source['upstream'] if source['prospective'] else '')==a.expected_prospective,'Evidence workflow selection or prospective SHA mismatch')
            result=seal(a.checkout,source,a.lane,a.output,reports=a.report,artifacts=a.artifact,run_id=a.run_id,run_attempt=a.run_attempt,device=a.device,signatures=a.signature,expected_emulator=a.expected_emulator); outputs={}
        if getattr(a,'github_output',None):
            with a.github_output.open('a') as f:
                for k,v in outputs.items(): f.write(f'{k}={v}\n')
        print(encode(result))
        return 2 if a.command=='review' and not result['compatible'] else 0
    except (OSError,ValueError,ET.ParseError) as exc:
        # Keep the review artifact informative even for transport/identity refusal.
        failure=encode(dict(status='REFUSED',reason=str(exc)))
        print(failure,file=sys.stderr)
        if a.command=='review': print(failure)
        return 1

if __name__=='__main__': raise SystemExit(main())
