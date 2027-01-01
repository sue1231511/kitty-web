#!/usr/bin/env bash
# Manual packaging step only. Run as builder with completed package outputs.
set -euo pipefail
[[ $# == 0 && $(id -un) == builder && $HOME == /home/builder ]] || {
    printf '%s\n' 'Run without arguments as the Ubuntu builder user.' >&2
    exit 2
}
umask 077
scripts=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
source "$HOME/.termuxrc"
source "$scripts/../config/kitty.env"
[[ $KITTY_TERMUX_PACKAGES_REV == 737ee7771f3e85983cd8a5c04c594841955f842c &&
   $KITTY_PACKAGE == app.kitty && $KITTY_ARCH == aarch64 && $KITTY_ABI == arm64-v8a &&
   $KITTY_PREFIX == /data/data/app.kitty/files/usr &&
   $KITTY_REPO_URI == "file:$KITTY_PREFIX/share/kitty-repository" ]] || {
    printf '%s\n' 'Unexpected kitty.env target or upstream revision.' >&2
    exit 1
}
cd "$HOME/termux-packages"
# Exact upstream generator and second stage; properties.sh includes 0001 only.
sha256sum --check --strict <<'HASHES'
2ddfaacb2f92a569f971996f0185a92e6765af1502566f2b8c5ac0be6f690a81  scripts/generate-bootstraps.sh
1e39cc491ee565baba41fb5a5597c9ec3831da0759de3680523b010d5e9affd8  scripts/properties.sh
8ed5473984a80645465d63db3a6a1db163b07fe19b02a36d1f1645684891cc1d  scripts/bootstrap/01-termux-bootstrap-second-stage-fallback.sh
bdcfcb41e9368ed8c13a4b40540cbbce309a3cc5fbff478a95bbdd9892a65fbb  scripts/bootstrap/termux-bootstrap-second-stage.sh
HASHES
for cmd in python3 dpkg dpkg-deb apt-ftparchive gpg gpgv ar awk curl grep gzip find sed tar xargs xz zip jq; do
    command -v "$cmd" >/dev/null || { printf 'Missing tool: %s\n' "$cmd" >&2; exit 1; }
done
# Do not pass the signing home, curl config or zip options to the generator.
exec env -i HOME="$HOME" PATH="$PATH" LC_ALL=C.UTF-8 KITTY_PREFIX="$KITTY_PREFIX" \
    KITTY_REPO_URI="$KITTY_REPO_URI" python3 -IB "$scripts/kitty-repository.py"
