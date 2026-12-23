#!/bin/bash
# 编译签名版，装到插着线的苹果设备上。两个扩展（系统直播、控制中心按钮和实时卡片）包在 App 里，一起装。
# 用法：ios/scripts/install.sh [all|ipad|iphone] [--no-build]
#   iOS 17 及以上走 devicectl；iOS 15、16 的 devicectl 不支持，走 legacy_device.c。
# 不打印设备名和序列号，只写机型。
set -uo pipefail
cd "$(dirname "$0")/.."

kind=all; build=1
for a in "$@"; do
    case $a in
        all|ipad|iphone) kind=$a ;;
        --no-build) build=0 ;;
        *) echo "用法：$0 [all|ipad|iphone] [--no-build]"; exit 2 ;;
    esac
done

if ! grep -qE '^DEVELOPMENT_TEAM *= *[A-Z0-9]{10}' Local.xcconfig 2>/dev/null; then
    echo "先把 Local.xcconfig.example 复制成 Local.xcconfig，填上团队号。"; exit 1
fi
if grep -qE '^JINGTOU_.*改成你自己的' Local.xcconfig; then
    echo "Local.xcconfig 里还有「改成你自己的」没换掉，换成只有你会用的字母和数字。"; exit 1
fi

app=build/dd-device/Build/Products/Release-iphoneos/Jingtou.app
mkdir -p build

# 列出插着线、已信任的新设备：标识、UDID、机型
json=$(mktemp -t jingtou-devices)
trap 'rm -f "$json"' EXIT
xcrun devicectl list devices --json-output "$json" >/dev/null 2>&1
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
        echo "编译失败（日志 ios/build/install.log）"
        if grep -q 'Developer Mode disabled' build/install.log; then
            echo "设备的开发者模式没开：设置 → 隐私与安全性 → 开发者模式，打开后会重启一次。"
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
[ -d "$app" ] || { echo "没有编好的 App，去掉 --no-build 再来一次。"; exit 1; }

done_any=0; bad=0

# 新设备
while read -r id _ model; do
    [ -n "$id" ] || continue
    done_any=1
    echo "装到 $model ……"
    if xcrun devicectl device install app --device "$id" "$app" >build/install-device.log 2>&1; then
        echo "装好了：$model"
    else
        bad=1
        echo "没装上：$model"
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
    0) done_any=1 ;;
    3) ;;                       # 没有老设备
    *) done_any=1; bad=1 ;;
esac

[ $done_any = 1 ] || { echo "没找到能装的设备：插好线、解锁、点过「信任」再试。"; exit 1; }
exit $bad
