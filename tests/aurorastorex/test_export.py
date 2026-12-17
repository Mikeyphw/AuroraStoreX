# SPDX-License-Identifier: GPL-3.0-or-later
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

from aurorastorex import export as e
from aurorastorex.manifest import Refused


def git(repo, *args):
    return subprocess.check_output(['git', '-C', str(repo), *args], stderr=subprocess.PIPE).decode().strip()


class ExportTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.source = self.root / 'source'
        e.init(self.source)
        git(self.source, 'config', 'user.name', 'Fixture')
        git(self.source, 'config', 'user.email', 'fixture@example.invalid')
        (self.source / 'base.txt').write_text('base\n')
        git(self.source, 'add', '.')
        git(self.source, 'commit', '-m', 'base')
        self.base = git(self.source, 'rev-parse', 'HEAD')
        (self.source / 'gradlew').write_text('#!/bin/sh\nexit 0\n')
        (self.source / 'gradlew').chmod(0o755)
        (self.source / 'binary').write_bytes(b'\x00\xff\r\n')
        (self.source / 'empty').touch()
        (self.source / 'base.txt').write_bytes(b'new\r\n')
        (self.source / 'link').symlink_to('base.txt')
        git(self.source, 'add', '.')
        self.tree = git(self.source, 'write-tree')
        self.dest = self.root / 'candidate'

    def export(self):
        return e.export(self.source, self.base, self.tree, self.dest)

    def test_actual_checkout_and_source_preservation(self):
        old_index = (self.source / '.git/index').read_bytes()
        old_status = git(self.source, 'status', '--porcelain')
        result = self.export()
        self.assertEqual(result['status'], 'EXPORTED')
        self.assertEqual(git(self.dest, 'rev-parse', 'HEAD^{tree}'), self.tree)
        self.assertEqual(git(self.dest, 'status', '--porcelain'), '')
        self.assertEqual((self.dest / 'base.txt').read_bytes(), b'new\r\n')
        self.assertEqual((self.dest / 'binary').read_bytes(), b'\x00\xff\r\n')
        self.assertEqual(os.readlink(self.dest / 'link'), 'base.txt')
        self.assertTrue(os.access(self.dest / 'gradlew', os.X_OK))
        self.assertEqual((self.source / '.git/index').read_bytes(), old_index)
        self.assertEqual(git(self.source, 'status', '--porcelain'), old_status)
        self.assertEqual(git(self.source, 'rev-parse', 'HEAD'), self.base)
        shutil.rmtree(self.source)
        self.assertEqual(e.verify_checkout(self.dest, self.base, self.tree)['commit'], result['commit'])
        subprocess.run([str(self.dest / 'gradlew')], check=True)

    def test_repeated_export_same_commit(self):
        first = self.export()
        other = e.export(self.source, self.base, self.tree, self.root / 'second')
        self.assertEqual(first['commit'], other['commit'])
        self.assertEqual(self.export()['status'], 'REUSED')

    def test_reuse_after_source_removed(self):
        self.export()
        shutil.rmtree(self.source)
        self.assertEqual(self.export()['status'], 'REUSED')

    def test_forged_commit_refused(self):
        result = self.export()
        git(self.dest, 'config', 'user.name', 'Other')
        git(self.dest, 'config', 'user.email', 'other@example.invalid')
        git(self.dest, 'commit', '--amend', '-m', 'different identity')
        self.assertNotEqual(git(self.dest, 'rev-parse', 'HEAD'), result['commit'])
        with self.assertRaisesRegex(Refused, 'not deterministic'):
            self.export()

    def test_tampered_file_refused(self):
        self.export()
        (self.dest / 'base.txt').write_text('bad')
        with self.assertRaisesRegex(Refused, 'byte mismatch'):
            self.export()
        self.assertEqual((self.dest / 'base.txt').read_text(), 'bad')

    def test_extra_untracked_file_refused(self):
        self.export()
        (self.dest / 'local.secret').write_text('preserve')
        with self.assertRaisesRegex(Refused, 'Unexpected checkout file'):
            self.export()
        self.assertEqual((self.dest / 'local.secret').read_text(), 'preserve')

    def test_modified_index_refused(self):
        self.export()
        git(self.dest, 'rm', '--cached', 'base.txt')
        with self.assertRaisesRegex(Refused, 'index differs'):
            self.export()

    def test_existing_arbitrary_directory_preserved(self):
        self.dest.mkdir()
        (self.dest / 'user').write_text('mine')
        with self.assertRaises(Refused):
            self.export()
        self.assertEqual((self.dest / 'user').read_text(), 'mine')

    def test_interruption_after_ready_before_publish_recovers(self):
        with patch.object(e, 'publish_noreplace', side_effect=KeyboardInterrupt):
            with self.assertRaises(KeyboardInterrupt):
                self.export()
        self.assertFalse(self.dest.exists())
        shutil.rmtree(self.source)
        result = self.export()
        self.assertEqual(result['status'], 'RECOVERED')
        self.assertEqual(git(self.dest, 'rev-parse', 'HEAD^{tree}'), self.tree)

    def test_incomplete_stage_automatic_retry(self):
        with patch.object(e, 'materialize', side_effect=KeyboardInterrupt):
            with self.assertRaises(KeyboardInterrupt):
                self.export()
        self.assertFalse(self.dest.exists())
        result = self.export()
        self.assertEqual(result['status'], 'EXPORTED')
        self.assertEqual(len(result['interrupted_stages']), 1)

    def test_actual_process_exit_recovers(self):
        code = ("import os,sys; from aurorastorex import export as e; "
                "e.publish_noreplace=lambda *args: os._exit(86); e.export(*sys.argv[1:])")
        result = subprocess.run([sys.executable, '-B', '-c', code, str(self.source),
                                 self.base, self.tree, str(self.dest)], capture_output=True)
        self.assertEqual(result.returncode, 86, result.stderr.decode())
        self.assertFalse(self.dest.exists())
        self.assertEqual(self.export()['status'], 'RECOVERED')

    def test_concurrent_export(self):
        cmd = [sys.executable, '-B', '-m', 'aurorastorex.export', '--source', str(self.source),
               '--base', self.base, '--tree', self.tree, '--output', str(self.dest)]
        processes = [subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE) for _ in range(2)]
        results = [p.communicate(timeout=20) for p in processes]
        self.assertEqual([p.returncode for p in processes], [0, 0], results)
        import json
        self.assertEqual({json.loads(out)['status'] for out, _ in results}, {'EXPORTED', 'REUSED'})

    def test_no_clobber_even_empty_directory(self):
        source = self.root / 'stage'
        source.mkdir()
        self.dest.mkdir()
        with self.assertRaises(Refused):
            e.publish_noreplace(source, self.dest)
        self.assertTrue(source.is_dir())
        self.assertTrue(self.dest.is_dir())

    def test_symlink_escape_refused(self):
        (self.source / 'escape').symlink_to('../outside')
        git(self.source, 'add', 'escape')
        self.tree = git(self.source, 'write-tree')
        with self.assertRaisesRegex(Refused, 'escapes'):
            self.export()
        self.assertFalse(self.dest.exists())

    def test_git_metadata_symlink_refused(self):
        (self.source / 'escape').symlink_to('.git/config')
        git(self.source, 'add', 'escape')
        self.tree = git(self.source, 'write-tree')
        with self.assertRaisesRegex(Refused, 'Git metadata'):
            self.export()

    def test_alias_refused(self):
        (self.source / 'BASE.txt').touch()
        git(self.source, 'add', 'BASE.txt')
        self.tree = git(self.source, 'write-tree')
        with self.assertRaisesRegex(Refused, 'alias collision'):
            self.export()

    def test_gitlink_refused(self):
        git(self.source, 'update-index', '--add', '--cacheinfo', '160000,' + self.base + ',external')
        self.tree = git(self.source, 'write-tree')
        with self.assertRaisesRegex(Refused, 'gitlink'):
            self.export()

    def test_lfs_pointer_refused(self):
        (self.source / 'lfs').write_text('version https://git-lfs.github.com/spec/v1\noid sha256:' + '0'*64 + '\nsize 50\n')
        git(self.source, 'add', 'lfs')
        self.tree = git(self.source, 'write-tree')
        with self.assertRaisesRegex(Refused, 'LFS'):
            self.export()

    def test_wrong_tree_refused(self):
        self.tree = '0' * 40
        with self.assertRaises(Refused):
            self.export()

    def test_source_destination_overlap_refused(self):
        with self.assertRaisesRegex(Refused, 'outside source'):
            e.export(self.source, self.base, self.tree, self.source / 'output')


if __name__ == '__main__':
    unittest.main()
