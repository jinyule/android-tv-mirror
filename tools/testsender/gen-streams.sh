#!/bin/sh
# 生成 testsender 用的 H.264 Annex-B 测试码流（带烧录时间戳/帧号的 testsrc2，每秒开头 100ms 白色闪块）。
# 用法：tools/testsender/gen-streams.sh [输出目录]，默认 build/teststreams（已被 gitignore）。
# 产物：横屏 1920x864、竖屏 486x1080，各 30/60fps；20 秒；每 2 秒一个 IDR；无 B 帧。
# SET=vo60 时改为生成视频层 60fps 验证用的 1280x576、320x720、1920x864、480x1072（均 60fps）。
set -e
OUT=${1:-build/teststreams}
DUR=${DUR:-20}
mkdir -p "$OUT"
FONT=/System/Library/Fonts/Supplemental/Arial\ Bold.ttf
[ -f "$FONT" ] || FONT=/System/Library/Fonts/Helvetica.ttc

gen() { # 宽 高 帧率 码率 名称
  W=$1; H=$2; R=$3; B=$4; NAME=$5
  FS=$((H / 14))
  ffmpeg -hide_banner -loglevel error -y \
    -f lavfi -i "testsrc2=size=${W}x${H}:rate=${R}" -t "$DUR" \
    -vf "drawbox=x=0:y=0:w=iw:h=ih/8:color=white:t=fill:enable='lt(mod(t\,1)\,0.1)',\
drawtext=fontfile='$FONT':text='%{pts\:hms} #%{frame_num}':x=(w-tw)/2:y=h/2-th:fontsize=$FS:fontcolor=white:box=1:boxcolor=black@0.7,\
drawtext=fontfile='$FONT':text='${W}x${H} ${R}fps':x=(w-tw)/2:y=h/2+th:fontsize=$((FS/2)):fontcolor=yellow:box=1:boxcolor=black@0.7" \
    -c:v libx264 -preset veryfast -tune zerolatency -profile:v high -pix_fmt yuv420p \
    -g $((R * 2)) -keyint_min $((R * 2)) -sc_threshold 0 -bf 0 \
    -b:v "$B" -maxrate "$B" -bufsize "$B" \
    -x264-params "sliced-threads=0" \
    -f h264 "$OUT/$NAME"
  echo "已生成 $OUT/$NAME ($(du -h "$OUT/$NAME" | cut -f1))"
}

if [ "$SET" = vo60 ]; then
  # 视频层 60fps 验证用（SET=vo60）：720 档和 1080 档的横/竖屏
  gen 1280 576 60 6M  land_1280x576_60fps.h264
  gen 320 720 60 2M   port_320x720_60fps.h264
  gen 1920 864 60 10M land_1920x864_60fps_10M.h264
  gen 480 1072 60 4M  port_480x1072_60fps.h264
  exit 0
fi

gen 1920 864 30 8M  land_1920x864_30fps.h264
gen 1920 864 60 8M  land_1920x864_60fps.h264
gen 486 1080 30 4M  port_486x1080_30fps.h264
gen 486 1080 60 4M  port_486x1080_60fps.h264
