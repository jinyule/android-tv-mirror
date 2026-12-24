#!/bin/bash
# 重出宣传页和 README 用的界面图、风景图和分享卡片。加 --og-only 只重出分享卡片。
# 要有：node、cwebp、ffmpeg、Chromium（默认用 Playwright 装好的那份，也可以用环境变量 CHROME 指定）。
# 只重出分享卡片需要 ffmpeg 和 Chromium。
set -euo pipefail
case "${1:-}" in
  ''|--og-only) ;;
  *) echo "用法：tools/promo/build.sh [--og-only]" >&2; exit 2 ;;
esac
cd "$(dirname "$0")/../.."
here=tools/promo
img=docs/img
work=$(mktemp -d /tmp/promo.XXXXXX)
chrome=${CHROME:-$(ls -d "$HOME"/Library/Caches/ms-playwright/chromium_headless_shell-*/*/chrome-headless-shell | tail -1)}
echo "中间文件在 $work"

snap() { # 网页 输出 宽 高
  "$chrome" --hide-scrollbars --allow-file-access-from-files --default-background-color=00000000 \
    --window-size="$3,$4" --screenshot="$work/$2" "file://$work/$1" 2>/dev/null
}
webp() { cwebp -quiet -m 6 -sharp_yuv -q "$2" "$work/$1" -o "$img/$3.webp"; }

all() { for p in $(jobs -p); do wait "$p"; done; } # 等后台的都做完，有一个失败就停

mkdir -p "$img"
cp "$here/og.html" "$here/og-photo.webp" "$work/"
snap og.html og-render.png 1280 640
ffmpeg -v error -i "$work/og-render.png" -frames:v 1 -update 1 \
  -map_metadata -1 -pix_fmt rgb24 -pred mixed -compression_level 9 "$work/og.png"
if [ "$(wc -c < "$work/og.png")" -gt 500000 ]; then
  echo '分享卡片超过 500 KB，请调整照片后再试。' >&2
  exit 1
fi
if [ "${1:-}" = --og-only ]; then
  cp "$work/og.png" "$img/og.png"
  exit
fi

cp "$here/scan-bg.html" "$work/"
node "$here/scene.mjs" > "$work/scene.svg"
snap scene.svg scene.png 1920 1080

# 电视的图先出：扫码那张的取景里要放等待页
PROMO_OUT="$work" PROMO_SCENE="$work/scene.png" \
  ./gradlew -q :receiver:testDebugUnitTest --rerun --tests '*PromoShotsTest'
for n in wait confirm keys play; do
  ffmpeg -v error -y -i "$work/tv-$n.png" -vf scale=1280:720:flags=lanczos "$work/tv-$n-720.png" &
done
snap scan-bg.html scan-bg.png 780 1789 &
all
PROMO_OUT="$work" PROMO_SCAN_BG="$work/scan-bg.png" \
  ./gradlew -q :sender:testDebugUnitTest --rerun --tests '*PromoShotsTest'

for n in wait confirm keys play; do webp "tv-$n-720.png" 92 "tv-$n" & done
for n in home home-dark app casting scan setup; do webp "phone-$n.png" 90 "phone-$n" & done
webp scene.png 88 scene &
all
cp "$work/og.png" "$img/og.png"
ls -l "$img"
