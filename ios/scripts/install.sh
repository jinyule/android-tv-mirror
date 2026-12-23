#!/bin/bash
# 编译签名版，装到插着线的苹果设备上。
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

app=build/dd-device/Build/Products/Release-iphoneos/Jingtou.app
mkdir -p build
if [ $build = 1 ]; then
    echo "编译签名版……"
    if ! xcodebuild -project Jingtou.xcodeproj -scheme Jingtou -configuration Release \
        -destination 'generic/platform=iOS' -derivedDataPath build/dd-device \
        -allowProvisioningUpdates build >build/install.log 2>&1; then
        echo "编译失败（日志 ios/build/install.log）"
        grep 'error:' build/install.log | sort -u | sed -E 's/[A-Z0-9]{10}/<团队号>/g' | head -20
        exit 1
    fi
fi
[ -d "$app" ] || { echo "没有编好的 App，去掉 --no-build 再来一次。"; exit 1; }

done_any=0; bad=0

# 新设备
json=$(mktemp -t jingtou-devices)
xcrun devicectl list devices --json-output "$json" >/dev/null 2>&1
while read -r id model; do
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
done < <(/usr/bin/python3 -I - "$json" "$kind" <<'P'
import json, sys
kind = sys.argv[2]
for d in json.load(open(sys.argv[1]))["result"]["devices"]:
    h, c = d.get("hardwareProperties", {}), d.get("connectionProperties", {})
    model = h.get("productType") or ""
    if h.get("reality") == "simulated" or c.get("transportType") != "wired" or c.get("pairingState") != "paired":
        continue
    if not model.startswith(("iPhone", "iPad")) or (kind != "all" and not model.lower().startswith(kind)):
        continue
    print(d["identifier"], model)
P
)
rm -f "$json"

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
