# SPDX-License-Identifier: GPL-3.0-or-later
"""Standalone M01H checkout exporter; consumes an exact candidate tree.

No patch replay or catalog qualification is implied by a successful export.
Requires integration with the cumulative candidate-producing engine.
"""
from __future__ import annotations

import argparse
import ctypes
import fcntl
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import stat
import subprocess
import tempfile
import unicodedata

from .manifest import Refused, require, decode
from .upstream import git_env

OID = re.compile(r'[0-9a-f]{40}\Z')
SCHEMA = 'aurorastorex.checkout-export.v1'
MAX_COMMAND = 180


def oid(value):
    require(isinstance(value, str) and OID.fullmatch(value), 'Expected full SHA-1 identity')
    return value


def run(repo, *args, data=None, extra=None):
    env = git_env()
    env.update(extra or {})
    try:
        p = subprocess.run(['git', '--no-replace-objects', '-C', str(repo), *args],
                           input=data, capture_output=True, env=env, timeout=MAX_COMMAND)
    except (OSError, subprocess.TimeoutExpired) as exc:
        raise Refused(f'Git execution failed: {exc}') from exc
    require(p.returncode == 0, f'Git {args[0]} failed: {p.stderr.decode(errors="replace").strip()}')
    return p.stdout


def out(repo, *args, **kwargs):
    return run(repo, *args, **kwargs).decode('utf-8').strip()


def safe_path(path):
    require(isinstance(path, str) and path and not path.startswith('/'), 'Unsafe source path')
    parts = path.split('/')
    require(all(p not in ('', '.', '..') and p.casefold() != '.git' and
                '\\' not in p and not any(ord(c) < 32 or ord(c) == 127 for c in p)
                for p in parts), f'Unsafe source path: {path!r}')
    return parts


def inventory(repo, tree):
    oid(tree)
    require(out(repo, 'cat-file', '-t', tree) == 'tree', 'Expected candidate tree')
    entries = {}
    aliases = {}
    raw = run(repo, 'ls-tree', '-r', '-z', '--full-tree', tree)
    for entry in raw.split(b'\0'):
        if not entry:
            continue
        meta, name = entry.split(b'\t', 1)
        mode, kind, blob = meta.decode('ascii').split(' ')
        path = name.decode('utf-8', 'strict')
        parts = safe_path(path)
        for i in range(1, len(parts) + 1):
            prefix = '/'.join(parts[:i])
            canonical = unicodedata.normalize('NFC', prefix).casefold()
            require(aliases.setdefault(canonical, prefix) == prefix,
                    f'Case/Unicode alias collision: {prefix}')
        require(path not in entries, f'Duplicate path: {path}')
        require(kind == 'blob' and mode in ('100644', '100755', '120000'),
                f'External gitlink or unsupported tree entry: {path} ({mode})')
        entries[path] = (mode, oid(blob))
    return entries


def check_link(path, target):
    require(target and not target.startswith('/') and '\\' not in target and
            not any(ord(c) < 32 or ord(c) == 127 for c in target), f'Unsafe symlink: {path}')
    parts = path.split('/')[:-1]
    for part in target.split('/'):
        if part in ('', '.'):
            continue
        if part == '..':
            require(parts, f'Symlink escapes checkout: {path}')
            parts.pop()
        else:
            require(part.casefold() != '.git', f'Symlink references Git metadata: {path}')
            parts.append(part)


def git_hash(kind, data):
    return hashlib.sha1(kind.encode('ascii') + b' ' + str(len(data)).encode('ascii') + b'\0' + data).hexdigest()


def blob_hash(data):
    return git_hash('blob', data)


def base_timestamp(repo, base):
    # Aurora's Gradle build embeds git log %ct. Preserve the upstream commit
    # timestamp rather than manufacturing a year-2000 build timestamp.
    raw = run(repo, 'cat-file', 'commit', oid(base))
    require(git_hash('commit', raw) == base, 'Base commit identity mismatch')
    line = next((x for x in raw.split(b'\n\n', 1)[0].splitlines() if x.startswith(b'committer ')), b'')
    fields = line.rsplit(b' ', 2)
    require(len(fields) == 3 and fields[1].isdigit(), 'Invalid base committer timestamp')
    return int(fields[1])


def expected_commit(repo, base, tree):
    identity = f'AuroraStoreX Export <export@aurorastorex.invalid> {base_timestamp(repo, base)} +0000'
    raw = (f'tree {tree}\nparent {base}\nauthor {identity}\ncommitter {identity}\n\n'
           'AuroraStoreX generated checkout\n').encode('ascii')
    return git_hash('commit', raw)


def blob_bytes(repo, blob):
    data = run(repo, 'cat-file', 'blob', oid(blob))
    require(blob_hash(data) == blob, f'Blob hash mismatch: {blob}')
    # A Git LFS pointer is not a build-ready binary. Do not silently present it as one.
    require(not data.startswith(b'version https://git-lfs.github.com/spec/v1\n'),
            f'External LFS object requires independent materialization: {blob}')
    return data


def materialize(repo, entries):
    for path, (mode, blob) in sorted(entries.items()):
        data = blob_bytes(repo, blob)
        dest = repo.joinpath(*safe_path(path))
        dest.parent.mkdir(parents=True, exist_ok=True)
        if mode == '120000':
            target = data.decode('utf-8', 'strict')
            check_link(path, target)
            dest.symlink_to(target)
        else:
            with dest.open('xb') as f:
                f.write(data)
            dest.chmod(0o755 if mode == '100755' else 0o644)


def verify_files(repo, entries):
    present = set()
    expected_dirs = {str(PurePosixPath(path).parent) for path in entries}
    for path in tuple(expected_dirs):
        expected_dirs.update(str(p) for p in PurePosixPath(path).parents)
    expected_dirs.discard('.')
    def walk_error(exc):
        raise exc
    for root, dirs, files in os.walk(repo, followlinks=False, onerror=walk_error):
        base = Path(root)
        if base == repo:
            require('.git' in dirs and not (repo / '.git').is_symlink(), 'Missing private Git directory')
            dirs.remove('.git')
        for name in list(dirs):
            p = base / name
            rel = p.relative_to(repo).as_posix()
            if p.is_symlink():
                dirs.remove(name)
                files.append(name)
            else:
                require(rel in expected_dirs, f'Unexpected directory: {rel}')
        for name in files:
            p = base / name
            rel = p.relative_to(repo).as_posix()
            require(rel in entries, f'Unexpected checkout file: {rel}')
            mode, blob = entries[rel]
            st = p.lstat()
            if mode == '120000':
                require(stat.S_ISLNK(st.st_mode), f'Symlink mode mismatch: {rel}')
                target = os.readlink(p)
                check_link(rel, target)
                try:
                    resolved = p.resolve(strict=False)
                except (OSError, RuntimeError) as exc:
                    raise Refused(f'Unresolvable symlink: {rel}') from exc
                require(resolved.is_relative_to(repo) and not resolved.is_relative_to(repo / '.git'),
                        f'Symlink chain escapes checkout or accesses Git metadata: {rel}')
                data = target.encode('utf-8')
            else:
                require(stat.S_ISREG(st.st_mode), f'Non-regular checkout file: {rel}')
                require(bool(st.st_mode & 0o111) == (mode == '100755'), f'Executable mode mismatch: {rel}')
                data = p.read_bytes()
            require(blob_hash(data) == blob, f'Checkout byte mismatch: {rel}')
            present.add(rel)
    require(present == set(entries), 'Missing checkout entries')


def verify_index(repo, entries):
    actual = {}
    for item in run(repo, 'ls-files', '--stage', '-z').split(b'\0'):
        if item:
            meta, path = item.split(b'\t', 1)
            mode, blob, stage = meta.decode('ascii').split(' ')
            name = path.decode('utf-8', 'strict')
            require(stage == '0' and name not in actual, 'Unexpected index stage')
            actual[name] = (mode, blob)
    require(actual == entries, 'Checkout index differs from candidate tree')


def verify_checkout(repo, base, tree):
    repo = Path(repo).resolve(strict=True)
    require((repo / '.git').is_dir() and not (repo / '.git').is_symlink(), 'Not a standalone checkout')
    require(Path(out(repo, 'rev-parse', '--show-toplevel')).resolve() == repo, 'Unexpected Git worktree')
    require(Path(out(repo, 'rev-parse', '--absolute-git-dir')).resolve() == repo / '.git',
            'Unexpected external Git directory')
    gitdir=repo / '.git'
    # A checkout with symlinked packs/config/index can appear valid while its
    # original store exists, then disappear. Standalone means private metadata.
    for root, dirs, files in os.walk(gitdir,followlinks=False):
        for name in dirs+files:
            p=Path(root)/name
            require(not p.is_symlink(),'External Git metadata symlink: '+str(p.relative_to(gitdir)))
    require(not any(os.path.lexists(repo / '.git' / 'objects' / 'info' / p) for p in ('alternates', 'http-alternates')),
            'External Git object dependency')
    require(out(repo, 'rev-parse', '--is-shallow-repository') == 'false', 'Shallow export')
    commit = oid(out(repo, 'rev-parse', '--verify', 'HEAD'))
    require(commit == expected_commit(repo, base, tree), 'Candidate commit is not deterministic export identity')
    require(out(repo, 'rev-list', '--parents', '-n', '1', commit).split() == [commit, base],
            'Unexpected candidate commit lineage')
    require(out(repo, 'rev-parse', commit + '^{tree}') == tree, 'Candidate tree mismatch')
    entries = inventory(repo, tree)
    verify_files(repo, entries)
    verify_index(repo, entries)
    run(repo, 'fsck', '--full', '--no-reflogs')
    receipt_path = repo / '.git' / 'aurx-export.json'
    require(receipt_path.is_file() and not receipt_path.is_symlink(), 'Missing export receipt')
    result = decode(receipt_path.read_bytes())
    expected = {'schema': SCHEMA, 'base': base, 'tree': tree, 'commit': commit, 'files': len(entries)}
    require(result == expected, 'Export receipt mismatch')
    return result


def init(repo, bare=False):
    repo.mkdir()
    run(repo, 'init', '--quiet', '--object-format=sha1', '--template=', *(['--bare'] if bare else []))
    run(repo, 'config', 'core.autocrlf', 'false')
    run(repo, 'config', 'core.filemode', 'true')
    run(repo, 'config', 'core.symlinks', 'true')


def build(source, stage, base, tree):
    store = stage / 'store.git'
    checkout = stage / 'checkout'
    init(store, bare=True)
    source_objects = Path(out(source, 'rev-parse', '--path-format=absolute', '--git-path', 'objects')).resolve(strict=True)
    require('\n' not in str(source_objects) and '\r' not in str(source_objects), 'Unsafe object store path')
    (store / 'objects' / 'info' / 'alternates').write_text(str(source_objects) + '\n', encoding='utf-8')
    require(out(store, 'cat-file', '-t', base) == 'commit', 'Missing exact base commit')
    entries = inventory(store, tree)
    # Stable author, timestamps and message: identical base and tree yield identical commit.
    identity = {'GIT_AUTHOR_NAME': 'AuroraStoreX Export', 'GIT_AUTHOR_EMAIL': 'export@aurorastorex.invalid',
                'GIT_COMMITTER_NAME': 'AuroraStoreX Export', 'GIT_COMMITTER_EMAIL': 'export@aurorastorex.invalid',
                'GIT_AUTHOR_DATE': f'@{base_timestamp(store, base)} +0000', 'GIT_COMMITTER_DATE': f'@{base_timestamp(store, base)} +0000'}
    commit = oid(out(store, 'commit-tree', tree, '-p', base, data=b'AuroraStoreX generated checkout\n', extra=identity))
    require(commit == expected_commit(store, base, tree), 'Generated commit identity mismatch')
    run(store, 'update-ref', 'refs/heads/export', commit)
    init(checkout)
    run(checkout, '-c', 'protocol.file.allow=always', 'fetch', '--no-tags', '--no-write-fetch-head',
        str(store), 'refs/heads/export')
    run(checkout, 'update-ref', '--no-deref', 'HEAD', commit)
    run(checkout, 'read-tree', commit)
    materialize(checkout, entries)
    receipt = {'schema': SCHEMA, 'base': base, 'tree': tree, 'commit': commit, 'files': len(entries)}
    with (checkout / '.git' / 'aurx-export.json').open('x', encoding='utf-8') as f:
        json.dump(receipt, f, sort_keys=True)
        f.write('\n')
    return verify_checkout(checkout, base, tree)


def publish_noreplace(source, target):
    # Linux/Android renameat2 prevents even a concurrent non-cooperating process
    # from having an empty destination directory silently replaced.
    libc = ctypes.CDLL(None, use_errno=True)
    rename = getattr(libc, 'renameat2', None)
    require(rename is not None, 'Atomic no-replace rename unavailable on this platform')
    rename.argtypes = [ctypes.c_int, ctypes.c_char_p, ctypes.c_int, ctypes.c_char_p, ctypes.c_uint]
    rename.restype = ctypes.c_int
    if rename(-100, os.fsencode(source), -100, os.fsencode(target), 1) != 0:
        code = ctypes.get_errno()
        raise Refused(f'Atomic checkout publication refused: {os.strerror(code)} ({code})')


def export(source, base, tree, destination, *, validator=None):
    base, tree = oid(base), oid(tree)
    source = Path(source).resolve(strict=False)
    dest = Path(destination).absolute()
    require(dest.name not in ('', '.', '..'), 'Invalid destination')
    parent = dest.parent.resolve(strict=True)
    dest = parent / dest.name
    require(not dest.is_relative_to(source), 'Destination must be outside source repository')
    require(not source.is_relative_to(dest), 'Destination contains source repository')
    key = hashlib.sha256(os.fsencode(dest) + b'\0' + base.encode() + tree.encode()).hexdigest()[:24]
    prefix = f'.aurx-export-{key}-'
    # Serialize cooperating exports without a mutable lockfile or touching the source.
    fd = os.open(parent, os.O_RDONLY | os.O_DIRECTORY)
    try:
        fcntl.flock(fd, fcntl.LOCK_EX)
        if os.path.lexists(dest):
            require(dest.is_dir() and not dest.is_symlink(), 'Destination already exists and is not an owned checkout')
            result = verify_checkout(dest, base, tree)
            if validator is not None: validator(dest)
            return dict(result, status='REUSED', destination=str(dest), interrupted_stages=[])
        marker = {'destination': str(dest), 'base': base, 'tree': tree, 'schema': SCHEMA}
        interrupted = []
        for stage in sorted(parent.glob(prefix + '*')):
            if not stage.is_dir() or stage.is_symlink():
                continue
            try:
                marker_path = stage / 'owner.json'
                if not marker_path.is_file() or marker_path.is_symlink() or decode(marker_path.read_bytes()) != marker:
                    continue
                checkout = stage / 'checkout'
                require(not checkout.is_symlink(), 'Unexpected staged checkout symlink')
                result = verify_checkout(checkout, base, tree)
            except (OSError, ValueError):
                interrupted.append(str(stage))
                continue
            if validator is not None: validator(checkout)
            publish_noreplace(checkout, dest)
            return dict(result, status='RECOVERED', destination=str(dest), interrupted_stages=interrupted,
                        recovered_stage=str(stage))
        require(source.exists(), 'Source unavailable and no verified staged checkout is recoverable')
        stage = Path(tempfile.mkdtemp(prefix=prefix, dir=parent))
        try:
            with (stage / 'owner.json').open('x', encoding='utf-8') as f:
                json.dump(marker, f, sort_keys=True)
            result = build(source, stage, base, tree)
            if validator is not None: validator(stage / 'checkout')
            publish_noreplace(stage / 'checkout', dest)
        except BaseException:
            # Preserve potentially useful interrupted state. A later invocation
            # can promote a fully verified staged checkout or construct a new one.
            raise
        else:
            # Only remove the private directory created by this invocation.
            shutil.rmtree(stage)
        return dict(result, status='EXPORTED', destination=str(dest), interrupted_stages=interrupted)
    finally:
        os.close(fd)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source', required=True, type=Path)
    parser.add_argument('--base', required=True)
    parser.add_argument('--tree', required=True)
    parser.add_argument('--output', required=True, type=Path)
    args = parser.parse_args()
    try:
        print(json.dumps(export(args.source, args.base, args.tree, args.output), sort_keys=True, indent=2))
    except (OSError, ValueError) as exc:
        print(json.dumps({'status': 'REFUSED', 'reason': str(exc)}))
        return 1
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
