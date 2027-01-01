"""Internal helper for build-packages.sh. Never run the bootstrap downloader."""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess as sp
import sys
import tarfile
import tempfile

BASE = Path(__file__).resolve().parents[1]
TREE = Path('/home/builder/termux-packages')
STATE = Path('/home/builder/.termux-build/kitty-debian-aarch64')
PREFIX = '/data/data/app.kitty/files/usr'
MARKERS = Path('/data/data/.built-packages')
OUTPUT = TREE / 'output'
KEY = Path('/home/builder/.config/kitty-repository/kitty-archive-keyring.gpg')
KEY_REL = 'share/keyrings/kitty-archive-keyring.gpg'
SOURCE = f'deb [signed-by={PREFIX}/{KEY_REL}] file:{PREFIX}/share/kitty-repository stable main\n'
LOCAL = {'apt', 'termux-keyring', 'termux-tools'}
# codeload 737ee7771f3e85983cd8a5c04c594841955f842c (archive SHA-256 in HOST.md).
# Manifest = sorted SHA256 + two spaces + relative path + LF; hash link text, not targets.
PREFIX_ONLY = '92121fedc53aa135234dc4e773f89449cd310e32118f299924d1bfed547599b3'
APT_PATCHED = '243052d5528f45663f5399a3dcd7b01dd353ac89439f788c0f652a35ccae589c'
PREFIX_PATCHED = '571fcf670c4b3e39a254d5b1318735b4049b02af158213230ed29a52e6ba0af9'
PATCHED = '2e230cff40b7510053c722181fc7d703c0d14ed03a1581a6358d6bd88e8d4e17'
PREFIX_FIXES = {'termux-am', 'termux-tools'}


def check(ok, message):
    if not ok:
        raise SystemExit(f'Kitty: {message}')


def digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def snapshot():
    paths = [Path('build-package.sh'), Path('build-all.sh')]
    for directory in ('scripts', 'packages'):
        paths.extend(p for p in Path(directory).rglob('*') if p.is_symlink() or p.is_file())
    manifest = hashlib.sha256()
    for p in sorted(paths, key=str):
        value = hashlib.sha256(os.readlink(p).encode()).hexdigest() if p.is_symlink() else digest(p)
        manifest.update(f'{value}  {p}\n'.encode())
    return manifest.hexdigest()


def prepare():
    check(digest(Path('repo.json')) == 'ca98924f4cd78e63dfb5c8dca10bfa34d407861cd864d97f1bf3f2ef63554271', 'Unexpected repo.json')
    patch = BASE / 'patches/0002-signed-local-apt.patch'
    check(digest(patch) == 'bfeae925a4fc35a45abb64df5aac740f143a0a3279862a72ad8b94e4ff3e6587', 'Unexpected 0002 patch; use LF')
    current = snapshot()
    if current == PREFIX_ONLY:
        args = ['patch', '-p1', '--batch', '--forward', '--fuzz=0', '-i', str(patch)]
        sp.run(args + ['--dry-run'], check=True)
        sp.run(args, check=True)
        current = snapshot()
    patch = BASE / 'patches/0003-runtime-prefix.patch'
    check(digest(patch) == '6f8478ac9a4c5ef145a6bb7ef6438f0efd5737fa0581ff9e8615a6514c0d2ff3', 'Unexpected 0003 patch')
    if current == APT_PATCHED:
        args = ['patch', '-p1', '--batch', '--forward', '--fuzz=0', '-i', str(patch)]
        sp.run(args + ['--dry-run'], check=True)
        sp.run(args, check=True)
        current = snapshot()
    patch = BASE / 'patches/0004-icu-license.patch'
    check(digest(patch) == 'f7b70c6b2ec51548f8a32e7187e1bf70e104d627b84837ade80c728021fcefc0', 'Unexpected 0004 patch')
    if current == PREFIX_PATCHED:
        args = ['patch', '-p1', '--batch', '--forward', '--fuzz=0', '-i', str(patch)]
        sp.run(args + ['--dry-run'], check=True)
        sp.run(args, check=True)
        current = snapshot()
    check(current == PATCHED, f'Unexpected source digest {current}; expected fixed tree and Kitty patches')


def public_key():
    check(KEY.is_file() and KEY.resolve() == KEY and 0 < KEY.stat().st_size < 1048576,
          f'Provide one binary public key export at {KEY}, then resume')
    data = KEY.read_bytes()
    # A fresh, disposable read-only inspection context. No secret keyring or trustdb from the user.
    with tempfile.TemporaryDirectory(dir=STATE) as home:
        gpg = ['gpg', '--no-options', '--homedir', home, '--batch', '--no-tty', '--no-autostart']
        listing = sp.check_output([*gpg, '--with-colons', '--show-keys'], input=data)
        packets = sp.check_output([*gpg, '--list-packets'], input=data, env=dict(os.environ, LC_ALL='C'))
    tags = re.findall(rb'^# off=\d+ .*?tag=(\d+)\b', packets, re.M)
    check(tags and tags[0] == b'6' and tags.count(b'6') == 1 and set(tags) <= {b'6', b'13', b'2', b'14', b'17'}
          and len(re.findall(rb'^pub:', listing, re.M)) == 1 and not re.search(rb'^(sec|ssb):', listing, re.M),
          'Expected a single binary OpenPGP public export only')
    return data


def plan():
    # The pinned generator uses a variable for apt and an alternate Android-10 branch for proot.
    script = Path('scripts/generate-bootstraps.sh').read_text()
    seeds = re.findall(r'^\s*pull_package ([a-z0-9.+-]+)\b', script, re.M)
    seeds.remove('proot')
    extra = [s.partition('#')[0].strip() for s in (BASE / 'config/repository-packages.txt').read_text().splitlines()]
    check(set(filter(None, extra)) == {'bash', 'python', 'git', 'openssh'}, 'Unexpected additional packages')
    roots = list(dict.fromkeys(['apt', *seeds, *filter(None, extra)]))
    # build-package.sh takes source directories, not binary names. In this pin
    # bzip2, curl and xz-utils come from libbz2, libcurl and liblzma respectively.
    owners = {p.name.removesuffix('.subpackage.sh'): p.parent.name for p in Path('packages').glob('*/*.subpackage.sh')}
    dirs = sorted(set(json.loads(Path('repo.json').read_text())) - {'pkg_format'})
    order = {}
    for name in roots:
        parent = owners.get(name, name)
        if parent in order:
            continue
        path = 'packages/' + parent
        output = sp.check_output(['./scripts/buildorder.py', path, *dirs], text=True)
        for line in output.splitlines():
            dep, directory = line.split()
            check(directory == 'packages/' + dep and re.fullmatch(r'[a-z0-9.+-]+', dep), f'Unexpected dependency: {line}')
            order[dep] = directory
        order[parent] = path
    check(LOCAL <= order.keys(), 'Missing local repository packages')
    (STATE / 'order.txt').write_text(''.join(f'{name}\n' for name in order))
    return roots, order


def has_icu_license(path):
    with sp.Popen(['dpkg-deb', '--fsys-tarfile', path], stdout=sp.PIPE) as proc:
        found = False
        with tarfile.open(fileobj=proc.stdout, mode='r|') as archive:
            for member in archive:
                if member.isfile() and member.name.endswith('/share/doc/libicu/LICENSE'):
                    found = hashlib.sha256(archive.extractfile(member).read()).hexdigest() == 'e09827667e0bb3c808b2a463548ba814a5e6249b67353234d70c8dfc2bcc417d'
        proc.stdout.read()
        return proc.wait() == 0 and found


def inspect(path, public):
    check(path.is_file() and not path.is_symlink(), f'Invalid deb {path}')
    fields = sp.check_output(['dpkg-deb', '-f', path, 'Package', 'Version', 'Architecture'], text=True)
    info = dict(line.split(': ', 1) for line in fields.splitlines())
    name, version, arch = (info[k] for k in ('Package', 'Version', 'Architecture'))
    check(arch in ('all', 'aarch64') and path.name == f'{name}_{version}_{arch}.deb', f'Bad control: {path}')
    expected = {'apt': {'etc/apt/sources.list', 'lib/apt/methods/file'}, 'termux-keyring': {KEY_REL},
                'termux-am': {'bin/am'},
                'termux-tools': {'bin/pkg', 'bin/termux-change-repo', 'bin/login'}}.get(name, set())
    with sp.Popen(['dpkg-deb', '--fsys-tarfile', path], stdout=sp.PIPE) as proc:
        with tarfile.open(fileobj=proc.stdout, mode='r|') as archive:
            root = PREFIX.lstrip('/')
            for item in archive:
                n = item.name.removeprefix('./').rstrip('/')
                if item.isdir() and (n in ('', '.') or root.startswith(n + '/') or n == root):
                    continue
                check(n.startswith(root + '/') and '..' not in n.split('/') and '/data/data/com.termux/' not in item.linkname,
                      f'Non-Kitty payload: {path}: {n}')
                rel = n[len(root) + 1:]
                if item.isdir():
                    continue
                check(not rel.startswith(('etc/apt/trusted.gpg', 'etc/apt/sources.list.d/', 'share/termux-keyring/', 'etc/termux/mirrors/')),
                      f'Unwanted key or mirror: {rel}')
                if rel in expected:
                    check(item.isfile(), f'Not a regular file: {rel}')
                    expected.remove(rel)
                    if rel == KEY_REL:
                        check(archive.extractfile(item).read() == public, 'Wrong public key')
                    elif rel == 'etc/apt/sources.list':
                        check(archive.extractfile(item).read() == SOURCE.encode(), 'Unexpected APT source')
                    elif rel in ('bin/pkg', 'bin/termux-change-repo', 'bin/am', 'bin/login'):
                        script = archive.extractfile(item).read()
                        check(PREFIX.encode() in script and b'/data/data/com.termux/' not in script, f'Wrong prefix: {rel}')
                        if rel in ('bin/pkg', 'bin/termux-change-repo'):
                            check(b'://' not in script, f'Network mirror: {rel}')
        proc.stdout.read()
        check(proc.wait() == 0, f'Bad payload: {path}')
    check(not expected, f'{path} lacks {expected}')
    return name, version


def build():
    roots, order = plan()
    print(f'{len(order)} source packages; order: {STATE}/order.txt', flush=True)
    # Preserve previously completed local source builds, including HOST.md's libandroid-support.
    # Never adopt a pre-existing apt/keyring/tools build without our own checkpoint.
    public = public_key()
    key_hash = hashlib.sha256(public).hexdigest()
    env = dict(os.environ, TERMUX_BUILD_IGNORE_LOCK='true', KITTY_PUBLIC_KEY=str(KEY), KITTY_PUBLIC_SHA256=key_hash)
    db = STATE / 'completed.json'
    saved = json.loads(db.read_text()) if db.exists() else {}
    available = {}
    for deb in OUTPUT.glob('*.deb'):
        name = deb.name.partition('_')[0]
        check(name not in available, f'Multiple versions of {name} in output; isolate the snapshot first')
        available[name] = deb
    for index, (name, directory) in enumerate(order.items(), 1):
        print(f'[{index}/{len(order)}] {name}', flush=True)
        marker = MARKERS / name
        stamp = saved.get(name, {})
        trees = {PATCHED, PREFIX_PATCHED}
        if name not in PREFIX_FIXES:
            trees.add(APT_PATCHED)
        if name == 'libicu' and stamp.get('tree') in {APT_PATCHED, PREFIX_PATCHED}:
            prior = available.get(name)
            if not prior or not has_icu_license(prior):
                trees = {PATCHED}
        if (stamp.get('tree') in trees and stamp.get('key') == key_hash and marker.is_file()
                and marker.read_text().strip() == stamp['version'] and name in available
                and all((OUTPUT / file).is_file() and not (OUTPUT / file).is_symlink()
                        and digest(OUTPUT / file) == sha for file, sha in stamp['files'].items())):
            print('  verified checkpoint', flush=True)
            continue
        # Only first-run, unmodified local builds can be adopted. Check actual archive
        # paths, not just control architecture (official binaries are also aarch64).
        adopt = not stamp and name not in LOCAL | PREFIX_FIXES and name in available and marker.is_file()
        if adopt:
            ver = marker.read_text().strip()
            adopt = available[name].name in (f'{name}_{ver}_aarch64.deb', f'{name}_{ver}_all.deb')
        with tempfile.TemporaryDirectory(dir=STATE, prefix='deb-') as tmp:
            if adopt:
                subs = {p.name.removesuffix('.subpackage.sh') for p in Path(directory).glob('*.subpackage.sh')}
                files = [available[n] for n in {name, name + '-static', *subs} if n in available]
            else:
                # -s is exactly the upstream source-dependency child mode: the entire
                # order has already been resolved above, so no cyclic binary fallback.
                sp.run(['./build-package.sh', '-a', 'aarch64', '-j', '2', '--format', 'debian',
                        '--library', 'bionic', '-s', '-f', '-o', tmp, directory], env=env, check=True)
                files = list(Path(tmp).glob('*.deb'))
            check(marker.is_file(), f'No upstream marker for {name}')
            version = marker.read_text().strip()
            produced = {}
            for file in files:
                binary, actual = inspect(file, public)
                check(actual == version and binary not in produced, f'Version or duplicate error: {file}')
                check(binary not in available or available[binary].name == file.name, f'Stale version of {binary} in output')
                produced[binary] = file
            check(name in produced, f'No main deb: {name}')
            hashes = {file.name: digest(file) for file in files}
            for binary, file in produced.items():
                target = OUTPUT / file.name
                if not adopt:
                    file.replace(target)
                available[binary] = target
            saved[name] = dict(tree=PATCHED, key=key_hash, version=version, files=hashes)
            pending = db.with_suffix('.tmp')
            pending.write_text(json.dumps(saved, sort_keys=True, indent=2) + '\n')
            pending.replace(db)
    verified = {file.partition('_')[0] for name in order for file in saved[name]['files']}
    check(set(roots) <= verified, f'Missing binary seeds: {set(roots) - verified}')
    check(set(available) == verified, f'Unexpected deb(s) in output: {set(available) - verified}')
    print(f'Complete: {len(verified)} local .deb files in {OUTPUT}. No signing or assembly performed.')


if __name__ == '__main__':
    check(Path.cwd() == TREE and Path.home() == TREE.parent and os.path.samefile(9, '/tmp/.termux-build.lck'),
          'Use build-packages.sh')
    if sys.argv[1:] == ['prepare']:
        prepare()
    elif sys.argv[1:] == ['build']:
        build()
    else:
        raise SystemExit('Use build-packages.sh')
