# SPDX-License-Identifier: GPL-3.0-or-later
"""M01 triple-audit regressions, including adversarial real Git transitions."""
import json
import os
from pathlib import Path
import shutil
import tempfile
import unittest
from unittest.mock import patch

import test_stack as stack
import test_delivery as deliver
import test_export as exporter
from aurorastorex import apply, compatibility, delivery, export, gitstore as g, manifest as m, packager, profiles, qualification, regenerate


class AuditStack(unittest.TestCase):
    # Reuse the fixture, not the previous test methods.
    setUp = stack.Stack.setUp
    git = stack.Stack.git
    put = stack.Stack.put
    commit = stack.Stack.commit
    checkout = stack.Stack.checkout
    patch = stack.Stack.patch
    catalog = stack.Stack.catalog
    one = stack.Stack.one
    two = stack.Stack.two

    def test_manifest_rejects_undeclared_structural_dependency_without_named_profile(self):
        a, b, x = stack.A, stack.B, stack.X
        self.put(x, b'original\n')
        (self.repo / x).unlink()
        first = self.commit('remove')
        p, data = self.patch(a, self.base, first, [x])
        self.put(x + '/nested', b'new\n')
        second = self.commit('add')
        q, other = self.patch(b, first, second, [x + '/nested'])
        cat = self.catalog([stack.group(a, patches=[p]), stack.group(b, patches=[q])], {p['file']: data, q['file']: other})
        with self.assertRaisesRegex(m.Refused, 'Unordered structural ownership'):
            apply.read_catalog(self.repo, cat)
        cat = self.catalog([stack.group(a, patches=[p]), stack.group(b, [a], [q])], {p['file']: data, q['file']: other})
        with apply.candidate(self.repo, cat, include=[b]) as (_, result):
            self.assertEqual(result['tree'], g.commit_tree(self.repo, second))
            self.assertEqual(result['selected'], [a, b])

    def test_manifest_rejects_undeclared_case_transition_dependency(self):
        a, b, x = stack.A, stack.B, stack.X
        (self.repo / x).unlink()
        first = self.commit('remove')
        p, data = self.patch(a, self.base, first, [x])
        self.put(x.lower(), b'new\n')
        second = self.commit('add case alias')
        q, other = self.patch(b, first, second, [x.lower()])
        cat = self.catalog([stack.group(a, patches=[p]), stack.group(b, patches=[q])], {p['file']: data, q['file']: other})
        with self.assertRaisesRegex(m.Refused, 'Unordered structural ownership'):
            apply.read_catalog(self.repo, cat)

    def test_case_variant_undeclared_payload(self):
        cat = self.catalog([stack.group(stack.A)], {})
        self.put('Patches/hidden.patch', b'ignored before\n')
        bad = self.commit('case payload')
        with self.assertRaisesRegex(m.Refused, 'Catalog namespace case alias'):
            apply.read_catalog(self.repo, bad)

    def test_explicit_include_without_profile_selects_only_requested_closure(self):
        cat, first, second = self.two()
        with apply.candidate(self.repo, cat, include=[stack.A]) as (_, selected):
            self.assertEqual(selected['tree'], g.commit_tree(self.repo, first))
            self.assertEqual(selected['selected'], [stack.A])
        with apply.candidate(self.repo, cat, profile='minimal') as (_, equivalent):
            self.assertEqual(selected['selection_sha256'], equivalent['selection_sha256'])
        with apply.candidate(self.repo, cat) as (_, all_features):
            self.assertNotEqual(all_features['selection_sha256'], selected['selection_sha256'])

    def test_every_feature_closure_qualified(self):
        cat, first, second = self.two()
        result = qualification.qualify(self.repo, cat)
        self.assertEqual(result['profiles']['feature:'+stack.A]['tree'], g.commit_tree(self.repo, first))
        self.assertEqual(result['profiles']['feature:'+stack.B]['tree'], g.commit_tree(self.repo, second))

    def test_structural_conflict_reports_owner_and_failed_patch(self):
        a, x = stack.A, stack.X
        path = 'app/src/main/new/child.kt'
        self.put(path, b'fork\n')
        first = self.commit('fork')
        p, data = self.patch(a, self.base, first, [path])
        cat = self.catalog([stack.group(a, patches=[p])], {p['file']: data})
        self.checkout(self.base)
        self.put('app/src/main/new', b'upstream\n')
        new = self.commit('upstream file')
        result = compatibility.review(self.repo, cat, new)
        self.assertEqual(result['status'], 'PARTIAL_REVIEW')
        self.assertEqual(result['groups'][0]['operation'], p['file'])
        self.assertEqual(result['groups'][0]['category'], 'structural-collision')
        self.assertEqual(result['changes'][0]['owners'], [a])
        self.assertEqual(result['changes'][0]['classification'], ['structural-collision'])
        self.assertEqual(result['source_provenance'], 'LOCAL_OBJECT_ONLY')

    def test_case_alias_conflict_reports_owner(self):
        a = stack.A
        path = 'app/src/main/Feature/New.kt'
        self.put(path, b'fork\n')
        first = self.commit('fork')
        p, data = self.patch(a, self.base, first, [path])
        cat = self.catalog([stack.group(a, patches=[p])], {p['file']: data})
        self.checkout(self.base)
        self.put('app/src/main/feature/Other.kt', b'upstream\n')
        new = self.commit('upstream case alias')
        result = compatibility.review(self.repo, cat, new)
        self.assertEqual(result['groups'][0]['category'], 'case-alias')
        self.assertEqual(result['changes'][0]['owners'], [a])
        self.assertEqual(result['changes'][0]['classification'], ['case-alias'])

    def test_regenerated_catalog_contains_new_upstream_not_stale_application(self):
        cat, _, _ = self.one()
        self.put('tools/aurorastorex/local.py', b'VALUE=1\n')
        cat = self.commit('catalog tools')
        self.checkout(self.base)
        self.put(stack.X, b'upstream new source\n')
        self.put('README.md', b'new upstream docs\n')
        (self.repo / stack.Y).unlink()
        new = self.commit('upstream changes')
        self.put(stack.X, b'reviewed fork\n')
        reviewed = self.commit('reviewed reconciliation')
        plan = dict(upstream=new, groups=[stack.spec(stack.A, checkpoint=reviewed)], profiles=stack.pr(), acknowledged_removed=[])
        out = self.root / 'regenerated'
        result = regenerate.regenerate(self.repo, cat, plan, out)
        self.assertEqual((out / stack.X).read_bytes(), b'upstream new source\n')
        self.assertFalse((out / stack.Y).exists())
        self.assertEqual((out / 'README.md').read_bytes(), b'new upstream docs\n')
        self.assertEqual((out / 'tools/aurorastorex/local.py').read_bytes(), b'VALUE=1\n')
        self.assertFalse(result['lock_accepted'])
        with apply.candidate(out, result['catalog']) as (_, materialized):
            self.assertEqual(materialized['tree'], g.commit_tree(self.repo, reviewed))

    def test_regeneration_refuses_catalog_infrastructure_collision(self):
        cat = self.catalog([stack.group(stack.A)], {})
        self.put('tools/aurorastorex/local.py', b'VALUE=1\n')
        cat = self.commit('catalog tools')
        self.checkout(self.base)
        self.put('tools/aurorastorex/local.py', b'VALUE=2\n')
        new = self.commit('upstream infrastructure overlap')
        plan = dict(upstream=new, groups=[stack.spec(stack.A)], profiles=stack.pr(), acknowledged_removed=[])
        with self.assertRaisesRegex(m.Refused, 'Upstream/catalog infrastructure conflict'):
            regenerate.regenerate(self.repo, cat, plan, self.root/'out')
        self.assertFalse((self.root/'out').exists())

    def test_regeneration_refuses_reserved_upstream_payload_alias(self):
        cat = self.catalog([stack.group(stack.A)], {})
        self.checkout(self.base)
        self.put('Extensions/foreign', b'upstream\n')
        new = self.commit('upstream reserved path')
        plan = dict(upstream=new, groups=[stack.spec(stack.A)], profiles=stack.pr(), acknowledged_removed=[])
        with self.assertRaisesRegex(m.Refused, 'Upstream occupies catalog-managed paths'):
            regenerate.regenerate(self.repo, cat, plan, self.root/'out')
        self.assertFalse((self.root/'out').exists())

    def test_regeneration_does_not_publish_failed_standalone_validation(self):
        cat, first, _ = self.one()
        plan = dict(upstream=self.base, groups=[stack.spec(stack.A, checkpoint=first)], profiles=stack.pr(), acknowledged_removed=[])
        with patch.object(apply, 'candidate', side_effect=m.Refused('standalone replay rejected')):
            with self.assertRaisesRegex(m.Refused, 'standalone replay rejected'):
                regenerate.regenerate(self.repo, cat, plan, self.root/'out')
        self.assertFalse((self.root/'out').exists())
        recovered = regenerate.regenerate(self.repo, cat, plan, self.root/'out')
        self.assertEqual(recovered['export']['status'], 'RECOVERED')


    def test_identity_metadata_patch_and_release_controls(self):
        a, ci, release=stack.A,'p12-ci','p13-release'
        cat=self.catalog([stack.group(a),stack.group(ci),stack.group(release)],{})
        self.checkout(self.base)
        self.put('README.md',b'Fork identity with upstream attribution\n')
        first=self.commit('identity')
        workflow='.github/workflows/aurx-qualification.yml'
        self.put(workflow,b'name: Qualification\n')
        second=self.commit('CI controls')
        self.put('updates.json',b'{}\n')
        third=self.commit('release metadata')
        plan=dict(upstream=self.base,groups=[stack.spec(a,checkpoint=first),stack.spec(ci,[a],second,[workflow]),stack.spec(release,[ci],third)],profiles=stack.pr(),acknowledged_removed=[])
        result=regenerate.regenerate(self.repo,cat,plan,self.root/'out')
        with apply.candidate(self.root/'out',result['catalog'],include=[release]) as (_,r):
            self.assertEqual(r['tree'],g.commit_tree(self.repo,third))

    def test_role_path_restrictions(self):
        for path,role in [('.github/workflows/aurx-qualification.yml','p03-downloads'),('.github/workflows/unowned.yml','p12-ci'),('.github/../outside.yml','p12-ci'),('app/src/.git/config','p00-a'),('updates.json','p03-downloads'),('LICENSE','p00-a')]:
            with self.subTest(path=path,role=role):
                with self.assertRaises(m.Refused): m.target_path(path,role)
        for path,role in [('README.md','p00-a'),('fastlane/metadata/android/en-US/title.txt','p00-a'),('.github/workflows/aurx-check.yml','p12-ci'),('.github/actions/aurx-check/action.yml','p12-ci'),('updates.json','p13-release')]:
            self.assertEqual(m.target_path(path,role),path)


class AuditDelivery(unittest.TestCase):
    setUp = deliver.Delivery.setUp
    git = deliver.Delivery.git
    qualify_fixture = deliver.Delivery.qualify_fixture
    execute = deliver.Delivery.execute

    def test_non_success_test_result_blocks_push(self):
        with self.assertRaisesRegex(m.Refused, 'Targeted testing did not establish success'):
            delivery.execute(self.repo,'origin',self.manifest,self.files,github=self.github,tester=lambda *args:'FAILED')
        self.assertIsNone(delivery.ref(self.remote,'refs/heads/'+delivery.FEATURE))
        self.assertEqual(delivery.ref(self.repo,'refs/heads/'+delivery.FEATURE),delivery.head_id(self.manifest))

    def test_status_remote_merged_commit_without_local_objects(self):
        result = self.execute()
        self.git('push','-q','origin',result['head']+':refs/heads/custom')
        # Another checkout creates a fresh commit on remote custom.
        other = self.root/'other'
        g.run(self.root,'clone','--quiet','--branch','custom',str(self.remote),str(other))
        g.run(other,'-c','user.name=Fixture','-c','user.email=fixture@example.invalid','commit','--allow-empty','-qm','later change')
        g.run(other,'push','--quiet','origin','custom')
        remote_tip = g.out(self.remote,'rev-parse','custom')
        self.assertNotEqual(g.run(self.repo,'cat-file','-e',remote_tip,check=False).returncode,0)
        r = self.execute(status=True)
        self.assertEqual(r['status'],'MERGED')
        self.assertNotEqual(g.run(self.repo,'cat-file','-e',remote_tip,check=False).returncode,0)

    def test_packager_invalid_payload_leaves_no_output(self):
        output = self.root/'bad.pyz'
        invalid = dict(self.files)
        invalid['tools/aurorastorex/example.py'] = b'X=999\n'
        with self.assertRaises(m.Refused):
            packager.write_package(output,self.manifest,invalid)
        self.assertFalse(output.exists())

    def test_packager_existing_output_never_overwritten(self):
        output = self.root/'existing.pyz'
        output.write_bytes(b'preserve me')
        with self.assertRaisesRegex(m.Refused,'already exists'):
            packager.write_package(output,self.manifest,self.files)
        self.assertEqual(output.read_bytes(),b'preserve me')

    def test_packager_validation_failure_never_publishes(self):
        output = self.root/'bad.pyz'
        with patch.object(packager,'verify',side_effect=m.Refused('staged validation failed')):
            with self.assertRaisesRegex(m.Refused,'staged validation failed'):
                packager.write_package(output,self.manifest,self.files)
        self.assertFalse(output.exists())


class AuditExport(unittest.TestCase):
    setUp = exporter.ExportTests.setUp
    export = exporter.ExportTests.export

    def test_external_git_metadata_symlink_refused(self):
        self.export()
        config = self.dest/'.git/config'
        other = self.root/'external-config'
        config.rename(other)
        config.symlink_to(other)
        with self.assertRaisesRegex(m.Refused,'External Git metadata symlink'):
            self.export()

    def test_validation_applies_to_reused_and_new_checkout(self):
        def reject(_): raise m.Refused('custom validation refused')
        with self.assertRaisesRegex(m.Refused,'custom validation refused'):
            export.export(self.source,self.base,self.tree,self.dest,validator=reject)
        self.assertFalse(self.dest.exists())
        calls=[]
        def record(path): calls.append(path); self.assertTrue((path/'.git').is_dir())
        self.assertEqual(export.export(self.source,self.base,self.tree,self.dest,validator=record)['status'],'RECOVERED')
        self.assertEqual(export.export(self.source,self.base,self.tree,self.dest,validator=record)['status'],'REUSED')
        self.assertEqual(len(calls),2)


class AuditProvider(unittest.TestCase):
    def test_closed_pr_is_not_duplicated(self):
        class Provider(delivery.GitHub):
            def run(self,*args):
                self.args=args
                return json.dumps([dict(state='CLOSED',headRefName=delivery.FEATURE,baseRefName=delivery.BASE_BRANCH,isCrossRepository=False)])
        provider=Provider()
        with self.assertRaisesRegex(m.Refused,'refusing to create a duplicate'):
            provider.prs()
        self.assertIn('all',provider.args)

    def test_one_open_pr_with_closed_history_is_reused(self):
        class Provider(delivery.GitHub):
            def run(self,*args):
                return json.dumps([dict(state=s,headRefName=delivery.FEATURE,baseRefName=delivery.BASE_BRANCH,isCrossRepository=False) for s in ['CLOSED','OPEN']])
        self.assertEqual(len(Provider().prs()),1)
