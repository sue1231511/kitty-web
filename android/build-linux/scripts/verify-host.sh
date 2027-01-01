#!/usr/bin/env bash
set -eo pipefail
[[ ! -e /var/run/reboot-required ]] || { echo 'Ubuntu 请求重启，停止验证'; exit 42; }
[[ $(id -un) == builder ]]
source "$HOME/.termuxrc"
cd "$HOME/termux-packages"
source scripts/properties.sh
set -u
[[ $TERMUX_APP__PACKAGE_NAME == app.kitty ]]
[[ $TERMUX_PREFIX == /data/data/app.kitty/files/usr && -w $TERMUX_PREFIX ]]
[[ $TERMUX__HOME == /data/data/app.kitty/files/home && -w $TERMUX__HOME ]]
[[ $TERMUX_ARCH == aarch64 && $TERMUX_PKG_MAKE_PROCESSES == 2 ]]
printf '应用：%s\n前缀：%s\n用户目录：%s\n架构：%s\n并发：%s\n' "$TERMUX_APP__PACKAGE_NAME" "$TERMUX_PREFIX" "$TERMUX__HOME" "$TERMUX_ARCH" "$TERMUX_PKG_MAKE_PROCESSES"
for cmd in clang llvm-readelf gcc g++ make cmake meson ninja git dpkg-deb apt-ftparchive gpg gpgv java javac; do command -v "$cmd"; done
for api in 24 28 35; do [[ -s "$ANDROID_HOME/platforms/android-$api/android.jar" ]]; done
"$ANDROID_HOME/build-tools/37.0.0/aapt2" version
bin="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
work=$(mktemp -d "$HOME/.termux-build/verify.XXXXXXXX")
trap 'rm -f -- "$work/test.c" "$work/test" "$work/test.cpp" "$work/test-cpp"; rmdir "$work"' EXIT
printf '%s\n' '#include <stdio.h>' 'int main(void) {return puts("arm64") < 0;}' > "$work/test.c"
printf '%s\n' '#include <string>' 'int main() {return std::string("arm64").empty();}' > "$work/test.cpp"
"$bin/aarch64-linux-android26-clang" -fPIE -pie "$work/test.c" -o "$work/test"
"$bin/aarch64-linux-android26-clang++" -fPIE -pie "$work/test.cpp" -o "$work/test-cpp"
for sample in "$work/test" "$work/test-cpp"; do
    "$bin/llvm-readelf" -h "$sample" | grep -E 'Machine: *AArch64'
    "$bin/llvm-readelf" -l "$sample" | grep -F '/system/bin/linker64'
done
printf 'Android ARM64 编译和链接验证通过。\n'
