"""Offline assembler for assemble-bootstrap.sh. Never execute package payloads on the host."""

import gzip
import hashlib
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import stat
import struct
import subprocess as sp
import tarfile
import tempfile
import zipfile


BUILD = Path(__file__).resolve().parents[1]
ARTIFACTS = BUILD.parent / 'artifacts'
HOME = Path('/home/builder')
TREE = HOME / 'termux-packages'
GENERATOR = TREE / 'scripts/generate-bootstraps.sh'
KEY_DIR = HOME / '.config/kitty-repository'
GPG_HOME = KEY_DIR / 'gnupg'
KEY_NAME = 'kitty-archive-keyring.gpg'
KEY = 'share/keyrings/' + KEY_NAME
PREFIX = os.environ['KITTY_PREFIX']
SOURCE = f"deb [signed-by={PREFIX}/{KEY}] {os.environ['KITTY_REPO_URI']} stable main"
REPO = 'share/kitty-repository/'
DIST = 'dists/stable/'
INDEX = 'main/binary-aarch64/Packages'
ARCHIVE = 'bootstrap-aarch64.zip'
SECOND = 'etc/termux/termux-bootstrap/second-stage/termux-bootstrap-second-stage.sh'
OLD = '/data/data/com.termux/'


def require(condition, message):
    if not condition:
        raise ValueError(message)


def output(*args, **kwargs):
    return sp.check_output(args, **kwargs)


def digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def records(data):
    # Only single-line control fields are used. Reject ambiguity in the signed index.
    for block in data.decode().strip().split('\n\n'):
        fields = {}
        last = None
        for line in block.splitlines():
            if line.startswith((' ', '\t')):
                require(last and last not in ('Depends', 'Pre-Depends'), 'Wrapped dependency field')
                continue
            last, sep, value = line.partition(':')
            require(sep and last not in fields, f'Bad package field: {last}')
            fields[last] = value.strip()
        yield fields


def catalog():
    packages = {}
    for path in sorted((TREE / 'output').glob('*.deb')):
        require(path.is_file() and not path.is_symlink(), f'Invalid input: {path}')
        item, = records(output('dpkg-deb', '--field', path))
        name, version, arch = (item[k] for k in ('Package', 'Version', 'Architecture'))
        require(re.fullmatch(r'[a-z0-9][a-z0-9.+-]+', name) and
                re.fullmatch(r'[0-9A-Za-z.+:~-]+', version), f'Invalid control: {path}')
        require(arch in ('aarch64', 'all'), f'Wrong architecture: {path}')
        require(name not in packages, f'Multiple builds of {name}; isolate a single snapshot')
        packages[name] = (item, path)
    return packages


def closure(packages, roots):
    # Match the pinned generator's first alternative. This snapshot also declares
    # Pre-Depends (notably openssl3); check those and dpkg epoch versions explicitly.
    todo = list(roots)
    seen = set()
    while todo:
        name = todo.pop()
        if name in seen:
            continue
        require(name in packages, f'Missing package: {name}')
        seen.add(name)
        item, _ = packages[name]
        for field in ('Pre-Depends', 'Depends'):
            for expr in filter(str.strip, item.get(field, '').split(',')):
                dep = expr.partition('|')[0].strip()
                match = re.fullmatch(r'([a-z0-9.+-]+)(?:\s*\((<<|<=|=|>=|>>)\s*([^()\s]+)\))?', dep)
                require(match, f'Unsupported {name} {field}: {expr}')
                other, op, version = match.groups()
                require(other in packages, f'{name} requires missing {dep}')
                if op:
                    actual = packages[other][0]['Version']
                    result = sp.run(['dpkg', '--compare-versions', actual, op, version])
                    require(result.returncode == 0, f'{name} requires {dep}, got {actual}')
                todo.append(other)
    return seen


def public_key():
    public = KEY_DIR / KEY_NAME
    require(GPG_HOME.is_dir() and GPG_HOME.resolve() == GPG_HOME and
            GPG_HOME.stat().st_uid == os.getuid() and not GPG_HOME.stat().st_mode & 0o077,
            'Expected a private, builder-owned repository GNUPGHOME')
    require(public.is_file() and public.resolve() == public, 'Missing binary public keyring')
    gpg = ['gpg', '--no-options', '--homedir', str(GPG_HOME), '--batch', '--no-tty']
    listing = output(*gpg, '--with-colons', '--list-secret-keys').decode().splitlines()
    require(sum(line.startswith('sec:') for line in listing) == 1, 'Expected one repository key')
    fingerprint = next(line.split(':')[9] for line in listing if line.startswith('fpr:'))
    # Only a byte-for-byte public export may enter a package or ZIP, never a key directory.
    exported = output(*gpg, '--export', fingerprint)
    configured = public.read_bytes()
    require(exported and configured == exported,
            'Expected the binary gpg --export of the repository signing key')
    return configured, [*gpg, '--local-user', fingerprint]


def check_elf(stream, header, name):
    require(len(header) == 64 and header[4:6] == b'\x02\x01' and
            struct.unpack_from('<H', header, 18)[0] == 183, f'Not AArch64 ELF: {name}')
    offset, = struct.unpack_from('<Q', header, 32)
    width, count = struct.unpack_from('<HH', header, 54)
    if not count:
        return
    end = offset + width * count
    require(width >= 56 and 64 <= offset <= end <= 1048576, f'Bad ELF headers: {name}')
    data = header + stream.read(end - 64)
    for start in range(offset, end, width):
        kind, _, pos, _, _, size = struct.unpack_from('<IIQQQQ', data, start)
        if kind == 3:  # PT_INTERP
            require(pos + size <= 1048576, f'Bad interpreter offset: {name}')
            data += stream.read(max(0, pos + size - len(data)))
            require(data[pos:pos + size] == b'/system/bin/linker64\0', f'Wrong linker: {name}')


def safe_name(name):
    path = PurePosixPath(name)
    require(not path.is_absolute() and '..' not in path.parts and not re.search(r'[\r\n\\]', name),
            f'Unsafe archive path: {name!r}')
    return str(path)


def check_policy(path, data, public):
    if path == KEY:
        require(data == public, 'Wrong repository key in termux-keyring')
    elif path == 'etc/apt/sources.list':
        lines = [s.strip() for s in data.decode().splitlines() if s.strip() and not s.lstrip().startswith('#')]
        require(lines == [SOURCE], 'Expected only the signed local APT source')
    elif path.startswith(('etc/apt/sources.list.d/', 'etc/apt/trusted.gpg', 'share/termux-keyring/')):
        raise ValueError(f'Unexpected source or trust anchor: {path}')
    elif path in ('bin/pkg', 'bin/termux-change-repo') or path.startswith('etc/apt/apt.conf'):
        active = b'\n'.join(line for line in data.splitlines() if not line.lstrip().startswith(b'#'))
        require(not re.search(rb'https?://|\b(?:select_mirror|check_mirror)\b|trusted\s*=\s*yes|'
                              rb'(?:AllowInsecureRepositories|AllowUnauthenticated)\s+"?(?:true|1)',
                              active, re.I), f'Unexpected mirror or insecure APT setting: {path}')
        if path == 'bin/pkg':
            require(b'apt' in active and OLD.encode() not in active, 'Expected local apt wrapper in bin/pkg')


def inspect_deb(path, name, public):
    root = PurePosixPath(PREFIX.lstrip('/'))
    payload = set()
    with sp.Popen(['dpkg-deb', '--fsys-tarfile', path], stdout=sp.PIPE) as proc:
        with tarfile.open(fileobj=proc.stdout, mode='r|') as tar:
            for member in tar:
                entry = PurePosixPath(safe_name(member.name))
                if member.isdir() and entry in root.parents:
                    continue
                require(entry.is_relative_to(root), f'Foreign prefix in {name}: {entry}')
                if member.isdir():
                    continue
                rel = str(entry.relative_to(root))
                require(rel not in payload and not rel.startswith(REPO) and
                        not re.search(r'(^|/)(private-keys-v1.d|\.gnupg|secring.gpg|.*\.key)(/|$)', rel),
                        f'Unexpected file in {name}: {rel}')
                payload.add(rel)
                if member.issym() or member.islnk():
                    require(OLD not in member.linkname and '\n' not in member.linkname,
                            f'Invalid link in {name}: {rel}')
                    if member.islnk():
                        require(PurePosixPath(safe_name(member.linkname)).is_relative_to(root), rel)
                    check_policy(rel, b'', public)
                    continue
                require(member.isfile(), f'Special file in {name}: {rel}')
                stream = tar.extractfile(member)
                header = stream.read(64)
                if header.startswith(b'\x7fELF'):
                    check_elf(stream, header, rel)
                if header.startswith(b'#!'):
                    require(OLD.encode() not in header, f'Foreign shebang: {rel}')
                if rel.startswith(('etc/apt/', 'share/termux-keyring/')) or rel in (KEY, 'bin/pkg', 'bin/termux-change-repo'):
                    check_policy(rel, header + stream.read(), public)
        proc.stdout.read()
        require(proc.wait() == 0, f'Cannot inspect {path}')
    required = {'apt': ['etc/apt/sources.list', 'lib/apt/methods/file'],
                'termux-keyring': [KEY], 'termux-tools': ['bin/pkg', 'bin/login'],
                'python': ['bin/python', 'bin/python3', 'lib/python3.*/lib-dynload/_ssl.*.so',
                           'lib/python3.*/lib-dynload/_sqlite3.*.so'],
                'git': ['bin/git'], 'openssh': ['bin/ssh', 'bin/sshd', 'bin/scp', 'bin/sftp']}
    for pattern in required.get(name, []):
        require(any(PurePosixPath(p).match(pattern) for p in payload), f'{name} lacks {pattern}')
    return sorted(p for p in payload if p.startswith('share/doc/') and 'license' in p.lower())


def make_repo(repo, packages, selected, public, signer):
    pool = repo / 'pool'
    pool.mkdir(parents=True)
    manifest = ['Package\tVersion\tArchitecture\tSHA256\tSource-deb\tHomepage\tLicense-files']
    for name in sorted(selected):
        item, source = packages[name]
        version, arch = item['Version'], item['Architecture']
        deb = pool / f"{name}_{version.replace(':', '-')}_{arch}.deb"
        shutil.copyfile(source, deb)
        copied, = records(output('dpkg-deb', '--field', deb))
        require(copied == item, f'Changed input: {source}')
        # Offline apt/keyring/pkg adaptations belong to the package recipes. Never
        # repack a .deb: the indexed bytes must match the package builder's output.
        sha = digest(deb)
        require(sha == digest(source), f'Package changed during copy: {source}')
        licenses = inspect_deb(deb, name, public)
        manifest.append('\t'.join([name, version, arch, sha, source.name,
                                   item.get('Homepage', ''), ';'.join(licenses)]))
    dist = repo / DIST
    index = dist / INDEX
    index.parent.mkdir(parents=True)
    # One index includes all + aarch64. The pinned generator permits absent binary-all.
    index.write_bytes(output('apt-ftparchive', 'packages', 'pool', cwd=repo))
    index.with_suffix('.gz').write_bytes(gzip.compress(index.read_bytes(), mtime=0))
    release = dist / 'Release'
    args = ['apt-ftparchive']
    for pair in ('Origin=Kitty', 'Label=Kitty', 'Suite=stable', 'Codename=stable',
                 'Architectures=aarch64', 'Components=main'):
        args.extend(['-o', 'APT::FTPArchive::Release::' + pair])
    release.write_bytes(output(*args, 'release', '.', cwd=dist))
    sp.run([*signer, '--digest-algo', 'SHA256', '--output', dist / 'InRelease',
            '--clearsign', release], check=True)
    return '\n'.join(manifest) + '\n'


def verify_repo(repo, public_path, packages, selected):
    dist = repo / DIST
    verified = output('gpgv', '--homedir', public_path.parent, '--keyring', public_path,
                      '--output', '-', dist / 'InRelease')
    require(verified == (dist / 'Release').read_bytes(), 'Release does not match InRelease')
    hashes = verified.decode().split('\nSHA256:\n', 1)[1]
    covered = set()
    for row in hashes.splitlines():
        if not row.startswith(' '):
            break
        sha, size, filename = row.split()
        name = safe_name(filename)
        require(name in (INDEX, INDEX + '.gz') and name not in covered, name)
        path = dist / name
        require(path.stat().st_size == int(size) and digest(path) == sha, f'Index mismatch: {name}')
        covered.add(name)
    require(covered == {INDEX, INDEX + '.gz'}, 'Incomplete signed indices')
    data = (dist / INDEX).read_bytes()
    require(data == gzip.decompress((dist / (INDEX + '.gz')).read_bytes()), 'Packages.gz mismatch')
    listed = set()
    for record in records(data):
        name = record['Package']
        require(name in selected and name not in listed, f'Unexpected index record: {name}')
        listed.add(name)
        item, _ = packages[name]
        for key in ('Version', 'Architecture', 'Depends', 'Pre-Depends'):
            require(item.get(key) == record.get(key), f'{name}: inconsistent {key}')
        deb = repo / safe_name(record['Filename'])
        require(deb.parent == repo / 'pool' and deb.stat().st_size == int(record['Size']) and
                digest(deb) == record['SHA256'], f'Package mismatch: {name}')
    require(listed == selected, f'Missing from Packages: {selected - listed}')


def generate(work, repo, public, base):
    # Keep upstream curl strictly file-only and ignore ~/.curlrc. No --add, no Android 10 mode.
    curl_home = work / 'curl'
    curl_home.mkdir()
    (curl_home / '.curlrc').write_text('proto = "=file"\nsilent\nshow-error\n')
    env = dict(os.environ, CURL_HOME=str(curl_home), TMPDIR=str(work))
    sp.run(['bash', GENERATOR, '--pm', 'apt', '--architectures', 'aarch64',
            '--repository', repo.as_uri()], check=True, cwd=work, env=env)
    archive = work / ARCHIVE
    files = {REPO + p.relative_to(repo).as_posix(): p for p in repo.rglob('*') if p.is_file()}
    with zipfile.ZipFile(archive, 'a') as z:
        for name, path in files.items():
            z.write(path, name, compress_type=zipfile.ZIP_STORED)
    with zipfile.ZipFile(archive) as z:
        entries = set()
        for info in z.infolist():
            name = safe_name(info.filename)
            require(name not in entries and not stat.S_ISLNK(info.external_attr >> 16), name)
            entries.add(name)
            if name.startswith(REPO):
                with z.open(info) as stream:
                    require(name in files and hashlib.file_digest(stream, 'sha256').hexdigest() == digest(files[name]),
                            f'ZIP repository mismatch: {name}')
        require(files.keys() <= entries, 'Missing embedded repository files')
        require(z.testzip() is None, 'Bad bootstrap CRC')
        for name in ('bin/login', SECOND):
            text = z.read(name).decode()
            require(PREFIX in text and OLD not in text, f'Wrong prefix in {name}')
        for name in (KEY, 'etc/apt/sources.list', 'bin/pkg'):
            check_policy(name, z.read(name), public)
        links = z.read('SYMLINKS.txt').decode().splitlines()
        require(links, 'Empty SYMLINKS.txt')
        for line in links:
            target, sep, link = line.partition('←')
            name = safe_name(link)
            require(target and sep and name != '.' and name not in entries and OLD not in line and
                    not name.startswith(REPO), f'Invalid bootstrap symlink: {line}')
            entries.add(name)
        installed = {p['Package'] for p in records(z.read('var/lib/dpkg/status'))}
        require(installed == base, f'Unexpected default seed closure: {installed ^ base}')
        require('python' not in installed and not any(re.fullmatch(r'bin/python[0-9.]*', p) for p in entries),
                'Python must not be preinstalled')
        require({'bin/bash', 'bin/apt', 'bin/dpkg', 'bin/gpgv', 'lib/apt/methods/file'} <= entries,
                'Incomplete APT bootstrap')
    return archive


def publish(repo, manifest, archive):
    ARTIFACTS.mkdir(exist_ok=True)
    destination = ARTIFACTS / 'bootstrap'
    destination.mkdir(exist_ok=True)
    # Stage on the destination filesystem, never merge stale packages into a new snapshot.
    with tempfile.TemporaryDirectory(dir=ARTIFACTS, prefix='.kitty-') as directory:
        stage = Path(directory)
        snapshot = stage / 'repository'
        shutil.copytree(repo, snapshot, copy_function=shutil.copyfile)
        for path in repo.rglob('*'):
            if path.is_file():
                require(digest(path) == digest(snapshot / path.relative_to(repo)),
                        f'Repository changed during copy: {path.name}')
        (snapshot / 'manifest.tsv').write_text(manifest)
        copied = stage / ARCHIVE
        shutil.copyfile(archive, copied)
        sha = digest(archive)
        require(digest(copied) == sha, 'ZIP changed during copy')
        checksum = stage / (ARCHIVE + '.sha256')
        checksum.write_text(f'{sha}  {ARCHIVE}\n')
        current = ARTIFACTS / 'repository'
        if current.exists():
            require(not current.is_symlink() and (current / 'manifest.tsv').is_file() and
                    all(p.name in {'manifest.tsv', 'pool', 'dists'} for p in current.iterdir()),
                    'Refusing to replace an unmanaged repository directory')
        # Preserve the previous set if a Windows file lock interrupts publication.
        backups, published = [], []
        try:
            for src, dst in ((snapshot, current), (copied, destination / ARCHIVE),
                             (checksum, destination / checksum.name)):
                if dst.exists():
                    backup = ARTIFACTS / (stage.name + '.old-' + dst.name)
                    dst.rename(backup)
                    backups.append((backup, dst))
                src.rename(dst)
                published.append((src, dst))
        except OSError:
            for src, dst in reversed(published):
                dst.rename(src)
            for backup, dst in reversed(backups):
                backup.rename(dst)
            raise
        for backup, dst in backups:
            backup.rename(stage / ('previous-' + dst.name))
    print(f'{sha}  {destination / ARCHIVE}')


def main():
    require(Path.cwd() == TREE and Path.home() == HOME, 'Use assemble-bootstrap.sh')
    public, signer = public_key()
    packages = catalog()
    # Literal calls from the hash-pinned APT path. proot is Android-10-only;
    # the manager call uses a shell variable, not a literal.
    seeds = set(re.findall(r'^\s*pull_package ([a-z0-9.+-]+)\b', GENERATOR.read_text(), re.M))
    seeds.remove('proot')
    base = closure(packages, seeds | {'apt'})
    extra = {line.partition('#')[0].strip() for line in
             (BUILD / 'config/repository-packages.txt').read_text().splitlines()} - {''}
    require({'python', 'git', 'openssh'} <= extra and 'python' not in base, 'Invalid package policy')
    selected = closure(packages, base | extra)
    with tempfile.TemporaryDirectory(dir=HOME, prefix='.kitty-bootstrap-') as directory:
        work = Path(directory)
        repo = work / 'repository'
        public_path = work / KEY_NAME
        public_path.write_bytes(public)
        manifest = make_repo(repo, packages, selected, public, signer)
        verify_repo(repo, public_path, packages, selected)
        archive = generate(work, repo, public, base)
        publish(repo, manifest, archive)


if __name__ == '__main__':
    main()
