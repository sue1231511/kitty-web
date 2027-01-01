"""Smoke test the signing and verification pipeline on one real DEB without publishing."""
from pathlib import Path
from tempfile import TemporaryDirectory
import runpy

repo = runpy.run_path(str(Path(__file__).with_name('kitty-repository.py')))
public, signer = repo['public_key']()
packages = repo['catalog']()
selected = repo['closure'](packages, ['libandroid-support'])
with TemporaryDirectory(dir=repo['HOME'], prefix='.kitty-test-') as directory:
    work = Path(directory)
    archive = work / 'repository'
    key = work / repo['KEY_NAME']
    key.write_bytes(public)
    repo['make_repo'](archive, packages, selected, public, signer)

    def verify():
        repo['verify_repo'](archive, key, packages, selected)

    verify()
    print('Verified real package, signature and indices.')
    for path in (archive / repo['DIST'] / repo['INDEX'], next((archive / 'pool').glob('*.deb'))):
        original = path.read_bytes()
        path.write_bytes(original[:-1] + bytes([original[-1] ^ 1]))
        try:
            verify()
        except ValueError as exc:
            if 'mismatch' not in str(exc):
                raise
            print('Rejected modified', path.name)
        else:
            raise RuntimeError('Modified file was accepted: ' + path.name)
        path.write_bytes(original)
