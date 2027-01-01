#!/usr/bin/env bash
set -eo pipefail
[[ $# == 0 && $(id -un) == builder && $HOME == /home/builder ]]
scripts=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
source "$HOME/.termuxrc"
cd "$HOME/termux-packages"
exec 8>>"$HOME/.kitty-linux-build.lock"
flock -n 8 || { printf '%s\n' 'Another bootstrap build is active.' >&2; exit 1; }
state=$TERMUX_TOPDIR/kitty-debian-aarch64
mkdir -p "$state"
trap 'rc=$?; printf "[%s] exit=%s\n" "$(date -Is)" "$rc"; exit "$rc"' EXIT
bash "$scripts/verify-host.sh"
(
    set -a
    source "$scripts/../config/kitty.env"
    set +a
    python3 -IB "$scripts/test-repository.py"
)
export GIT_HTTP_LOW_SPEED_LIMIT=100 GIT_HTTP_LOW_SPEED_TIME=60 GIT_TERMINAL_PROMPT=0
export GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0=http.version GIT_CONFIG_VALUE_0=HTTP/1.1
for attempt in 1 2 3; do
    [[ ! -e /var/run/reboot-required ]] || exit 42
    # The toolchain's FUSE daemon must not inherit the outer build lock.
    if taskset -c 0,1 bash "$scripts/build-packages.sh" 8>&- 2>&1 | tee "$state/latest-build.log"; then
        break
    else
        rc=$?
        if [[ $attempt == 3 ]] || ! tail -c 6000 "$state/latest-build.log" | grep -Eiq 'curl: \((6|7|18|28|35|52|55|56|92)\)|Failed to connect|Could not resolve host|connection (reset|timed out)|early EOF|HTTP (429|50[0234])|TLS connection was non-properly terminated'; then
            exit "$rc"
        fi
        sleep $((attempt * 15))
    fi
done
bash "$scripts/assemble-bootstrap.sh"
cd "$scripts/../../artifacts/bootstrap"
sha256sum -c bootstrap-aarch64.zip.sha256
