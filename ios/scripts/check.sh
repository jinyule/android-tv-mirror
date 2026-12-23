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

# App 要能装在 iOS 15 上，两个扩展都得在包里；小组件扩展要的系统更新，旧系统会略过它
bundles() {
    local app=build/dd-device-unsigned/Build/Products/Debug-iphoneos/Jingtou.app bad=0 path want got
    while read -r path want; do
        got=$(plutil -extract MinimumOSVersion raw "$app/$path" 2>&1)
        [ "$got" = "$want" ] || { echo "error: $path 最低系统应是 ${want}，现在是 $got"; bad=1; }
    done <<'L'
Info.plist 15.0
PlugIns/JingtouBroadcast.appex/Info.plist 15.0
PlugIns/JingtouWidgets.appex/Info.plist 26.0
L
    [ "$(plutil -extract NSSupportsLiveActivities raw "$app/Info.plist" 2>&1)" = true ] || { echo "error: 没有打开实时卡片"; bad=1; }
    return $bad
}

realtime='PipelineTests|EndToEndTests'
pkg() { swift test --package-path JingtouKit --scratch-path build/spm "$@"; }

run 逻辑测试 pkg --skip "$realtime" & a=$!
run 模拟器编译 xcode 'generic/platform=iOS Simulator' dd-sim YES & b=$!
run 真机编译 xcode 'generic/platform=iOS' dd-device-unsigned NO & c=$!

bad=0
for p in $a $b $c; do wait "$p" || bad=1; done
run 扩展齐全 bundles || bad=1
run 实时测试 pkg --filter "$realtime" || bad=1
[ $bad = 0 ] && echo "全部通过"
exit $bad
