"""Optional Windows-side accelerator for hash-pinned single-archive recipes in kitty-build."""
import hashlib
import re
import shutil
import subprocess
import tempfile
from pathlib import Path
from urllib.parse import urlsplit

home = Path('//wsl.localhost/kitty-build/home/builder')
cache = home / '.termux-build'
state = cache / 'kitty-debian-aarch64'
packages = home / 'termux-packages/packages'


def field(text, name):
    match = re.search(r'^TERMUX_PKG_' + name + r'=["\']?([^\s"\']+)["\']?\s*$', text, re.M)
    return match[1] if match else ''


def fetch(name, url, expected):
    dest = cache / name / 'cache' / Path(urlsplit(url).path).name
    if dest.exists() or any((cache / name / 'tmp').glob('download.*')):
        return
    with tempfile.TemporaryDirectory(dir='D:/kitty-build/Downloads', prefix='kitty-src-') as d:
        temp = Path(d) / 'source'
        result = subprocess.run(['curl', '-q', '--proxy', 'http://127.0.0.1:12334', '-fsSL', '--proto', '=https',
                                 '--connect-timeout', '12', '--max-time', '300', '--retry', '1', '--speed-limit', '2000',
                                 '--speed-time', '40', '-o', str(temp), url])
        if result.returncode:
            print('upstream will retry:', name, flush=True)
            return
        with temp.open('rb') as stream:
            if hashlib.file_digest(stream, 'sha256').hexdigest() != expected:
                print('rejected:', name, flush=True)
                return
        dest.parent.mkdir(exist_ok=True, parents=True)
        with tempfile.TemporaryDirectory(dir=dest.parent, prefix='.kitty-prefetch-') as stage:
            copy = Path(stage) / 'checked'
            shutil.copyfile(temp, copy)
            with copy.open('rb') as stream:
                if hashlib.file_digest(stream, 'sha256').hexdigest() != expected:
                    raise IOError('cache copy failed')
            if not dest.exists():
                copy.rename(dest)
        print('verified:', name, temp.stat().st_size, flush=True)


for name in (state / 'order.txt').read_text().splitlines():
    if not re.fullmatch('[a-z0-9.+-]+', name) or name in ('libc++', 'ca-certificates'):
        continue
    if any((home / 'termux-packages/output').glob(name + '_*.deb')):
        continue
    text = (packages / name / 'build.sh').read_text(encoding='utf-8')
    ver = field(text, 'VERSION')
    url = field(text, 'SRCURL')
    checksum = field(text, 'SHA256')
    if not re.fullmatch('[0-9a-f]{64}', checksum):
        continue
    for expr, value in [('${TERMUX_PKG_VERSION}', ver), ('$TERMUX_PKG_VERSION', ver),
                        ('${TERMUX_PKG_VERSION:2}', ver[2:]), ('${TERMUX_PKG_VERSION%.*}', ver.rpartition('.')[0]),
                        ('${TERMUX_PKG_VERSION//./_}', ver.replace('.', '_'))]:
        url = url.replace(expr, value)
    if re.fullmatch(r'https://[A-Za-z0-9._/-]+(?:[+~:%-][A-Za-z0-9._/-]+)*', url) and urlsplit(url).path.endswith(('.gz', '.xz', '.bz2', '.zip', '.tgz')):
        fetch(name, url, checksum)
