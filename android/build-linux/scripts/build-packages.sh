#!/usr/bin/env bash
# Run as builder in the dedicated Linux distribution.
# Builds .deb files only; no key generation, signing, ZIP assembly or installation.
set -eo pipefail
fail() { printf 'Kitty: %s\n' "$*" >&2; exit 1; }
[[ $# == 0 ]] || fail 'No arguments allowed (source-only, aarch64, -j 2).'
[[ $(id -un) == builder && $HOME == /home/builder && $(uname -s) == Linux ]] || fail 'Use kitty-build as builder.'
base=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)
cd "$HOME/termux-packages"
[[ $(pwd -P) == /home/builder/termux-packages ]] || fail 'Unexpected work tree.'
# Do not inherit fast-build, alternate package directories, lock bypasses or signing settings.
for var in ${!TERMUX_@}; do unset "$var"; done
unset GNUPGHOME APT_CONFIG BASH_ENV PYTHONPATH PYTHONHOME
export TMPDIR=/tmp PYTHONDONTWRITEBYTECODE=1
source "$HOME/.termuxrc"
source "$base/config/kitty.env"
[[ $KITTY_TERMUX_PACKAGES_REV == 737ee7771f3e85983cd8a5c04c594841955f842c ]] || fail 'Wrong upstream revision.'
[[ $KITTY_PACKAGE == app.kitty && $KITTY_ARCH == aarch64 && $KITTY_ABI == arm64-v8a &&
   $KITTY_PREFIX == /data/data/app.kitty/files/usr && $KITTY_REPO_URI == file:"$KITTY_PREFIX/share/kitty-repository" ]] || fail 'Wrong local target.'
[[ $(< /data/TERMUX_ARCH) == aarch64 && -w /data/data/.built-packages && -w $KITTY_PREFIX ]] || fail 'Check HOST.md staging directories.'
[[ ! -f build-tools/.installed && ! -L output ]] || fail 'Unexpected offline bundle or output link.'
# Hold the very same lock as build-package.sh across patching, planning and ALL packages.
exec 9>>/tmp/.termux-build.lck
flock -n 9 || fail 'Another Termux build is active. Retry after it exits.'
state=$HOME/.termux-build/kitty-debian-aarch64
mkdir -p "$state/logs" output
log=$state/logs/$(date -u +%Y%m%dT%H%M%SZ)-$$.log
printf 'Log: %s\n' "$log"
exec > >(tee -a "$log") 2>&1
trap 'rc=$?; printf "[%s] exit=%s log=%s\n" "$(date -Is)" "$rc" "$log"' EXIT
printf '[%s] revision=%s target=%s\n' "$(date -Is)" "$KITTY_TERMUX_PACKAGES_REV" "$KITTY_PREFIX"
for cmd in python3 dpkg-deb gpg jq patch tar sha256sum; do command -v "$cmd" >/dev/null || fail "Missing $cmd"; done
python3 -B "$base/scripts/package-plan.py" prepare
# properties.sh reads ~/.termuxrc as well. Test the effective values without exporting
# its internal shell state to the individual upstream builds.
(
    source scripts/properties.sh
    [[ $TERMUX_APP__PACKAGE_NAME == "$KITTY_PACKAGE" && $TERMUX_APP_PACKAGE == "$KITTY_PACKAGE" &&
       $TERMUX_PREFIX == "$KITTY_PREFIX" && $TERMUX__HOME == "$KITTY_HOME" &&
       $TERMUX_ARCH == aarch64 && $TERMUX_PKG_MAKE_PROCESSES == 2 &&
       $TERMUX_REPO_APP__PACKAGE_NAME == com.termux && $TERMUX_REPO__PREFIX != "$TERMUX_PREFIX" &&
       ${TERMUX_INSTALL_DEPS:-false} == false && ${TERMUX_PKGS__BUILD__REUSE_BUILT_PACKAGES:-false} == false ]] || fail 'Unsafe upstream defaults.'
)
set -u
export TERMUX_ARCH=aarch64 TERMUX_PKG_MAKE_PROCESSES=2 TERMUX_PACKAGE_LIBRARY=bionic TERMUX_PACKAGE_FORMAT=debian
export TERMUX_INSTALL_DEPS=false TERMUX_PKGS__BUILD__REUSE_BUILT_PACKAGES=false
export CMAKE_BUILD_PARALLEL_LEVEL=2 MAKEFLAGS=-j2 CARGO_BUILD_JOBS=2 GOMAXPROCS=2
# Python invokes upstream buildorder.py and build-package.sh; only the children
# skip the already-held lock. Failures leave completed .debs and checkpoints intact.
python3 -B "$base/scripts/package-plan.py" build
