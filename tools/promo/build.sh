#!/bin/bash
# 重出宣传页和 README 用的全部图片（docs/img/）。在仓库根目录跑：tools/promo/build.sh
# 要有：node、cwebp、ffmpeg、Chromium（默认用 Playwright 装好的那份，也可以用环境变量 CHROME 指定）。
# 界面图是两端的 PromoShotsTest 用真界面代码画的；风景、主图、分享卡片由本目录的 scene.mjs 和两个 html 画。
set -euo pipefail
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
cp "$here"/*.html "$work/"
node "$here/scene.mjs" > "$work/scene.svg"
snap scene.svg scene.png 1920 1080

# 电视的图先出：扫码那张的取景里要放等待页
PROMO_OUT="$work" PROMO_SCENE="$work/scene.png" \
  ./gradlew -q :receiver:testDebugUnitTest --rerun --tests '*PromoShotsTest'
for n in wait confirm keys play; do
  ffmpeg -v error -y -i "$work/tv-$n.png" -vf scale=1280:720:flags=lanczos "$work/tv-$n-720.png" &
done
snap scan-bg.html scan-bg.png 780 1789 &
snap hero.html hero.png 1600 900 &
snap 'hero.html#og' og.png 1280 640 &
all
PROMO_OUT="$work" PROMO_SCAN_BG="$work/scan-bg.png" \
  ./gradlew -q :sender:testDebugUnitTest --rerun --tests '*PromoShotsTest'

for n in wait confirm keys play; do webp "tv-$n-720.png" 92 "tv-$n" & done
for n in home home-dark app casting scan setup; do webp "phone-$n.png" 90 "phone-$n" & done
webp scene.png 88 scene &
webp hero.png 92 hero &
all
cp "$work/og.png" "$img/og.png"
ls -l "$img"
