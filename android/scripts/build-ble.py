"""Build just the JNI library. Requires a Rust host toolchain and rust-std for aarch64-linux-android."""
import os
import shutil
import subprocess
import sys
from pathlib import Path

root = Path(__file__).resolve().parents[1]
crate = root / 'native' / 'otter-ble'
ndk = Path(sys.argv[1])
output = Path(sys.argv[2]) / 'arm64-v8a'
target = 'aarch64-linux-android'
host = {'win32': 'windows', 'darwin': 'darwin', 'linux': 'linux'}[sys.platform]
bin_dir = ndk / 'toolchains/llvm/prebuilt' / (host + '-x86_64') / 'bin'
clang = bin_dir / ('clang.exe' if host == 'windows' else 'clang')
if not clang.is_file():
    raise SystemExit(f'找不到 NDK 编译器：{clang}')
if not shutil.which('cargo'):
    raise SystemExit('构建需要 Cargo 和 aarch64-linux-android 标准库，请查看 README.md。')
env = os.environ.copy()
if host == 'windows' and not shutil.which('dlltool'):
    # GNU dlltool needs a separate assembler absent from portable Rust.
    import tempfile
    host_tools = tempfile.TemporaryDirectory(dir=root / 'app/build')
    shutil.copyfile(bin_dir / 'llvm-dlltool.exe', Path(host_tools.name) / 'dlltool.exe')
    env['PATH'] = host_tools.name + os.pathsep + env['PATH']
work = root / 'app/build/rust-target'
env.update(CARGO_TARGET_DIR=str(work),
           CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=str(clang),
           CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS='-C link-arg=--target=aarch64-linux-android26 -C link-arg=-Wl,-z,max-page-size=16384',
           CC_aarch64_linux_android=str(clang),
           CFLAGS_aarch64_linux_android='--target=aarch64-linux-android26',
           AR_aarch64_linux_android=str(bin_dir / 'llvm-ar'))
subprocess.run(['cargo', 'build', '--locked', '--jobs', '2', '--target', target, '--profile', 'dev'],
               cwd=crate, env=env, check=True)
output.mkdir(exist_ok=True, parents=True)
so = work / target / 'debug/libotter_ble.so'
if so.read_bytes()[:4] != b'\x7fELF':
    raise SystemExit('蓝牙库不是有效 ELF')
shutil.copy2(so, output / so.name)
