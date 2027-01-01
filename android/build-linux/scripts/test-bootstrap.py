"""Exercise the upstream generator before optional packages finish. Never publish this ZIP."""
import runpy
import tempfile
import re
from pathlib import Path

r = runpy.run_path(str(Path(__file__).with_name('kitty-repository.py')))
public, signer = r['public_key']()
packages = r['catalog']()
seeds = set(re.findall(r'^\s*pull_package ([a-z0-9.+-]+)\b', r['GENERATOR'].read_text(), re.M))
seeds.remove('proot')
base = r['closure'](packages, seeds | {'apt'})
selected = r['closure'](packages, base | {'python'})
print(len(base), 'base;', len(selected), 'in test repository', flush=True)
with tempfile.TemporaryDirectory(dir=r['HOME'], prefix='.kitty-dry-run-') as tmp:
    work = Path(tmp)
    key = work / r['KEY_NAME']
    key.write_bytes(public)
    repo = work / 'repository'
    r['make_repo'](repo, packages, selected, public, signer)
    r['verify_repo'](repo, key, packages, selected)
    archive = r['generate'](work, repo, public, base)
    print('Test passed:', archive.stat().st_size)
