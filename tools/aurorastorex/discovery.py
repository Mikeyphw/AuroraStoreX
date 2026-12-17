# SPDX-License-Identifier: GPL-3.0-or-later
"""Render a ready-to-paste checksum-based Termux execution command."""
import shlex
from .manifest import DIGEST, match, require


def command(digest, size, args=()):
    require(match(DIGEST,digest) and type(size) is int and size>0,'Invalid package identity')
    require(all(isinstance(x,str) for x in args),'Invalid execution arguments')
    header='python3 -I -B -'+(' '+shlex.join(args) if args else '')+" <<'PY'\n"
    return header+f'''import hashlib, os, subprocess, sys, tempfile
from pathlib import Path
expected = {digest!r}
size = {size}
roots = [Path('/sdcard/Download'), Path('/storage/emulated/0/Download'),
         Path.home()/'storage/downloads', Path.home()/'Downloads', Path.home()/'Download']
seen = set()
for root in roots:
    try:
        root = root.resolve()
        if root in seen or not root.is_dir(): continue
    except OSError:
        continue
    seen.add(root)
    for folder, dirs, names in os.walk(root, followlinks=False):
        dirs.sort(); names.sort()
        for name in names:
            path = Path(folder)/name
            try:
                if not path.is_file() or path.stat().st_size != size: continue
                data = path.read_bytes()
                if len(data) != size or hashlib.sha256(data).hexdigest() != expected: continue
            except OSError:
                continue
            print('VERIFIED_PACKAGE:', path, file=sys.stderr, flush=True)
            with tempfile.TemporaryDirectory(prefix='aurx-verified-') as tmp:
                executable = Path(tmp)/'delivery.pyz'
                with executable.open('xb') as stream: stream.write(data)
                executable.chmod(0o500)
                if hashlib.sha256(executable.read_bytes()).hexdigest() != expected:
                    sys.exit('REFUSED: copied bytes differ')
                sys.exit(subprocess.call([sys.executable, '-I', '-B', str(executable), *sys.argv[1:]]))
sys.exit('REFUSED: no matching SHA-256 executable found')
PY
'''
