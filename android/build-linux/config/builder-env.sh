#!/usr/bin/env bash
# Source in kitty-build only. Keep Windows tools and the host Android SDK out of package builds.
export ANDROID_HOME=/opt/android-sdk
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export NDK=/opt/android-ndk/android-ndk-r30
export ANDROID_NDK_HOME="$NDK"
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
export PATH="$HOME/.local/kitty-gnu:$JAVA_HOME/bin:$ANDROID_HOME/cmdline-tools/bin:$ANDROID_HOME/build-tools/37.0.0:/usr/lib/llvm-21/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"
export TERMUX_ARCH=aarch64
export TERMUX_PKG_MAKE_PROCESSES=2
export TERMUX_TOPDIR="$HOME/.termux-build"
export CMAKE_BUILD_PARALLEL_LEVEL=2
export CARGO_BUILD_JOBS=2
export MAKEFLAGS=-j2
export JAVA_TOOL_OPTIONS='-XX:ActiveProcessorCount=2 -Xmx768m'
export LC_ALL=C.UTF-8
