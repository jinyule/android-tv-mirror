#!/bin/bash
# 门禁：逻辑测试、模拟器编译、真机编译（不签名）三件并行；
# 按帧数计的实时测试怕抢处理器，等编译完再单独跑。全过才算过。
# 用法：ios/scripts/check.sh
set -uo pipefail
cd "$(dirname "$0")/.."
out="build/check"
mkdir -p "$out"

run() { # 名字 命令...
    local name=$1; shift
    if "$@" >"$out/$name.log" 2>&1; then
        echo "通过  ${name}"
    else
        echo "失败  ${name}（日志 ios/$out/$name.log）"
        grep -E 'error:|failed' "$out/$name.log" | sort -u | head -20
        return 1
    fi
}

xcode() { # 目标平台 产物目录
    xcodebuild -project Jingtou.xcodeproj -scheme Jingtou -destination "$1" \
        -derivedDataPath "build/$2" CODE_SIGNING_ALLOWED="$3" build
}

realtime='PipelineTests|EndToEndTests'
pkg() { swift test --package-path JingtouKit --scratch-path build/spm "$@"; }

run 逻辑测试 pkg --skip "$realtime" & a=$!
run 模拟器编译 xcode 'generic/platform=iOS Simulator' dd-sim YES & b=$!
run 真机编译 xcode 'generic/platform=iOS' dd-device-unsigned NO & c=$!

bad=0
for p in $a $b $c; do wait "$p" || bad=1; done
run 实时测试 pkg --filter "$realtime" || bad=1
[ $bad = 0 ] && echo "全部通过"
exit $bad
