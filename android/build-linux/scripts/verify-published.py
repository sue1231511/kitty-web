"""Verify the ZIP with host APT in a temporary tree. No target code or dpkg installation."""
from pathlib import Path
import hashlib
import os
import subprocess as sp
import tempfile
import zipfile
import re

artifacts = Path(__file__).resolve().parents[2] / 'artifacts'
archive = artifacts / 'bootstrap/bootstrap-aarch64.zip'
prefix = '/data/data/app.kitty/files/usr'
key = 'share/keyrings/kitty-archive-keyring.gpg'
repo = 'share/kitty-repository'
with archive.open('rb') as f:
    sha = hashlib.file_digest(f, 'sha256').hexdigest()
if sha != archive.with_suffix('.zip.sha256').read_text().split()[0]:
    raise ValueError('Archive SHA-256 mismatch')
print(archive.stat().st_size, sha, flush=True)
with tempfile.TemporaryDirectory(prefix='kitty-apt-') as d, zipfile.ZipFile(archive) as z:
    root = Path(d)
    if z.testzip() is not None:
        raise ValueError('Invalid ZIP')
    source = z.read('etc/apt/sources.list').decode().strip()
    if source != f'deb [signed-by={prefix}/{key}] file:{prefix}/{repo} stable main':
        raise ValueError('Unexpected source')
    for file in z.namelist():
        if file.startswith(repo + '/') or file == key:
            z.extract(file, root)
        if file in {'bin/pkg', 'bin/am', 'bin/login'} and b'/data/data/com.termux/' in z.read(file):
            raise ValueError('Wrong runtime prefix: ' + file)
    for directory in ('lists/partial', 'archives/partial', 'empty', 'log'):
        (root / directory).mkdir(parents=True)
    status = z.read('var/lib/dpkg/status')
    print('Bootstrap entries:', len(re.findall(rb'^Package: ', status, re.M)), flush=True)
    if re.search(rb'^Package: (python|git|openssh)$', status, re.M):
        raise ValueError('Requested packages already installed')
    (root / 'status').write_bytes(status)
    (root / 'sources.list').write_text(source.replace(prefix, d) + '\n')
    config = root / 'apt.conf'
    config.write_text(f'''Dir::Etc::parts "{d}/empty";
Dir::Etc::main "-";
Dir::Etc::sourcelist "{d}/sources.list";
Dir::Etc::sourceparts "{d}/empty";
Dir::Etc::trusted "-";
Dir::Etc::trustedparts "{d}/empty";
Dir::Etc::preferences "-";
Dir::Etc::preferencesparts "{d}/empty";
Dir::State "{d}";
Dir::State::status "{d}/status";
Dir::State::lists "{d}/lists";
Dir::Cache "{d}";
Dir::Cache::archives "{d}/archives";
Dir::Log "{d}/log";
Acquire::Languages "none";
APT::Architecture "aarch64";
APT::Architectures {{ "aarch64"; }};
APT::Update::Error-Mode "any";
''')
    def apt(*args):
        return sp.check_output(['apt-get', *args], cwd=root, env={'APT_CONFIG':str(config), 'PATH':'/usr/bin:/bin', 'LC_ALL':'C'}, text=True)
    print(apt('update'), flush=True)
    for target in ('python', 'git', 'openssh'):
        plan = apt('--simulate', '--no-remove', 'install', target)
        install = [s for s in plan.splitlines() if s.startswith('Inst ' + target + ' ')]
        if len(install) != 1 or 'Kitty' not in install[0]:
            raise ValueError(plan[-1000:])
        print(*install)
    print('Local-only installation simulation passed.')
