#!/bin/bash
# 编译签名版，装到插着线的苹果设备上。两个扩展（系统直播、控制中心按钮和实时卡片）包在 App 里，一起装。
# 用法：ios/scripts/install.sh [all|ipad|iphone] [--build-only|--no-build|--back]
#   --build-only 只编译、签名、检查，不找设备也不装；--no-build 直接装刚才编好的；--back 装回上一版。
#   都是覆盖安装，用过的电视和设置都在。别先删再装，删了要重新加电视。
#   iOS 17 及以上走 devicectl；iOS 15、16 的 devicectl 不支持，走 legacy_device.c。
# 不打印设备名和序列号，只写机型。
set -uo pipefail
cd "$(dirname "$0")/.."

usage="用法：$0 [all|ipad|iphone] [--build-only|--no-build|--back]"
kind=all; build=1; install=1; back=0
for a in "$@"; do
    case $a in
        all|ipad|iphone) kind=$a ;;
        --build-only) install=0 ;;
        --no-build) build=0 ;;
        --back) build=0; back=1 ;;
        *) echo "$usage"; exit 2 ;;
    esac
done
[ $install = 1 ] || [ $build = 1 ] || { echo "$usage"; exit 2; }

if ! grep -qE '^DEVELOPMENT_TEAM *= *[A-Z0-9]{10}' Local.xcconfig 2>/dev/null; then
    echo "先把 Local.xcconfig.example 复制成 Local.xcconfig，填上团队号。"; exit 1
fi
if grep -qE '^JINGTOU_.*改成你自己的' Local.xcconfig; then
    echo "Local.xcconfig 里还有「改成你自己的」没换掉，换成只有你会用的字母和数字。"; exit 1
fi

app=build/dd-device/Build/Products/Release-iphoneos/Jingtou.app
# 装上去过的留一份，新版不行时退回去用
now=build/installed/Jingtou.app; old=build/previous/Jingtou.app
[ $back = 0 ] || app=$old
mkdir -p build

# App 和扩展是分开签名的，装之前挨个看：签名完好、没过期、认同一个共享组
signed() {
    local p name end group first="" bad=0
    for p in "$app" "$app"/PlugIns/*.appex; do
        name=$(basename "$p")
        codesign --verify --strict "$p" 2>/dev/null || { echo "$name 的签名不对。"; bad=1; continue; }
        end=$(security cms -D -i "$p/embedded.mobileprovision" 2>/dev/null | plutil -extract ExpirationDate raw - 2>/dev/null) \
            || { echo "$name 里没有描述文件。"; bad=1; continue; }
        [[ $end > $(date -u +%Y-%m-%dT%H:%M:%SZ) ]] || { echo "$name 的签名过期了，免费账号只管 7 天。"; bad=1; }
        group=$(codesign -d --entitlements - --xml "$p" 2>/dev/null | plutil -extract 'com\.apple\.security\.application-groups.0' raw - 2>/dev/null) || group=""
        first=${first:-$group}
        [ -n "$group" ] && [ "$group" = "$first" ] || { echo "$name 的共享组和 App 不一样，App 和扩展会互相看不到。"; bad=1; }
    done
    return $bad
}

# 装成功以后：这一版记成「现在的」，原来那版留作退路
remember() {
    if [ $back = 1 ]; then
        rm -rf build/swap
        mv build/previous build/swap
        [ ! -d build/installed ] || mv build/installed build/previous
        mv build/swap build/installed
    elif ! diff -rq "$app" "$now" >/dev/null 2>&1; then
        if [ -d "$now" ]; then rm -rf build/previous; mv build/installed build/previous; fi
        ditto "$app" "$now"
    fi
}

# 列出插着线、已信任的新设备：标识、UDID、机型
json=$(mktemp -t jingtou-devices)
trap 'rm -f "$json"' EXIT
[ $install = 0 ] || xcrun devicectl list devices --json-output "$json" >/dev/null 2>&1
devices=$(/usr/bin/python3 -I - "$json" "$kind" <<'P'
import json, sys
kind = sys.argv[2]
try:
    found = json.load(open(sys.argv[1]))["result"]["devices"]
except ValueError:
    found = []
for d in found:
    h, c = d.get("hardwareProperties", {}), d.get("connectionProperties", {})
    model = h.get("productType") or ""
    if h.get("reality") == "simulated" or c.get("transportType") != "wired" or c.get("pairingState") != "paired":
        continue
    if not model.startswith(("iPhone", "iPad")) or (kind != "all" and not model.lower().startswith(kind)):
        continue
    print(d["identifier"], h.get("udid", ""), model)
P
)

if [ $build = 1 ]; then
    # 指着具体设备编译，Xcode 才会把它登记到团队里；没有新设备就编通用的
    destinations=()
    while read -r _ udid _; do
        [ -n "$udid" ] && destinations+=(-destination "id=$udid")
    done <<<"$devices"
    [ ${#destinations[@]} -gt 0 ] || destinations=(-destination 'generic/platform=iOS')
    echo "编译签名版……"
    if ! xcodebuild -project Jingtou.xcodeproj -scheme Jingtou -configuration Release \
        "${destinations[@]}" -destination-timeout 30 -derivedDataPath build/dd-device \
        -allowProvisioningUpdates -allowProvisioningDeviceRegistration build >build/install.log 2>&1; then
        echo "编译失败，设备上的镜投没动（日志 ios/build/install.log）"
        if grep -q 'Developer Mode disabled' build/install.log; then
            echo "设备的开发者模式没开：设置 → 隐私与安全性 → 开发者模式，打开后会重启一次。"
        fi
        if grep -qE 'No Accounts|No Account for Team|Failed to load credentials' build/install.log; then
            echo "读不到 Xcode 里登录的苹果账号：打开 Xcode → Settings… → Apple Accounts，看账号还在不在，要重新登录就登录；弹框要用钥匙串时点「始终允许」。"
        fi
        if grep -qi 'maximum App ID limit' build/install.log; then
            echo "免费账号每 7 天最多登记 10 个 App ID，已经用完了，等几天再来。镜投要三个：App 和两个扩展。"
        fi
        if grep -q 'is not available. Change your bundle identifier' build/install.log; then
            echo "包名被别人用过了：在 Local.xcconfig 里换一个 JINGTOU_BUNDLE_ID 和 JINGTOU_APP_GROUP。"
        fi
        grep 'error:' build/install.log | grep -v 'platform:' | sort -u \
            | sed -E 's/[[:<:]][A-Z0-9]{10}[[:>:]]/<团队号>/g; s/[^ ]+@[^ ]+/<账号>/g; s/[0-9A-F]{8}-[0-9A-F-]{16,}/<设备>/g' | head -20
        exit 1
    fi
fi
if [ ! -d "$app" ]; then
    [ $back = 1 ] && echo "没有留着上一版：在这个目录里装过两个不同的版本才有。" || echo "没有编好的 App，去掉 --no-build 再来一次。"
    exit 1
fi
if ! signed; then
    [ $back = 1 ] && echo "上一版装不了了：用 git 切回旧代码，重新编译安装。" || echo "没有装，设备上的镜投没动。"
    exit 1
fi
[ $install = 1 ] || { echo "编好了，签名没问题。接上设备，用 --no-build 装。"; exit 0; }

done_any=0; ok_any=0; bad=0

# 新设备
while read -r id _ model; do
    [ -n "$id" ] || continue
    done_any=1
    echo "装到 $model ……"
    if xcrun devicectl device install app --device "$id" "$app" >build/install-device.log 2>&1; then
        ok_any=1
        echo "装好了：$model"
    else
        bad=1
        echo "没装上：${model}。上面原来有镜投的，别删，删了要重新加电视。"
        grep -iE 'error|reason' build/install-device.log | head -8 | sed -E 's/[0-9A-F]{8}-[0-9A-F-]{16,}/<设备>/g'
    fi
done <<<"$devices"

# 老设备
tool=build/legacy_device
if [ ! -x $tool ] || [ scripts/legacy_device.c -nt $tool ]; then
    clang -Wall -o $tool scripts/legacy_device.c -framework CoreFoundation || exit 1
fi
$tool install "$app" "$kind"
case $? in
    0) done_any=1; ok_any=1 ;;
    3) ;;                       # 没有老设备
    *) done_any=1; bad=1 ;;
esac

[ $ok_any = 0 ] || remember
[ $done_any = 1 ] || { echo "没找到能装的设备：插好线、解锁、点过「信任」再试。"; exit 1; }
exit $bad
