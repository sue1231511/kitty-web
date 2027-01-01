#!/bin/sh
# 插件头像：chrome-extension/icons/avatar.svg（或 avatar.png）是唯一来源，换头像就替换它，再跑这个脚本
# 生成 icons/16、32、48、128.png（工具栏和扩展管理页用）；侧边栏壳里直接显示 avatar.svg / avatar.png
# 需要 ImageMagick（convert）或 rsvg-convert
set -e
cd "$(dirname "$0")/../chrome-extension/icons"
src=avatar.svg; [ -f avatar.png ] && src=avatar.png
for s in 16 32 48 128; do
  if [ "$src" = avatar.svg ] && command -v rsvg-convert >/dev/null; then rsvg-convert -w $s -h $s avatar.svg -o $s.png
  else convert -background none -density 1024 "$src" -resize ${s}x${s} -gravity center -extent ${s}x${s} $s.png; fi
done
echo "已生成 icons/16、32、48、128.png（来源 $src）"
