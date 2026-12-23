#!/bin/sh
# 重新生成对照数据：gen.sh [输出目录] [规模倍数] [种子]。安卓端改了协议或拥塞规则后跑一次，再改 Swift 直到测试通过。
set -eu
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../../../../.." && pwd)
out=${1:-$here}; scale=${2:-1}; seed=${3:-7}
classes=$(mktemp -d /tmp/golden-classes.XXXXXX)
s=$root/sender/src/main/java/com/jinyule/mirror/sender
# 这两个类牵出整个界面和安卓接口，只取用得到的部分
sed -n '/^enum ConnectFailure/,/^    static ConnectFailure classify/p' "$s/ConnectFailure.java" | sed '$d' > "$classes/body"
{ echo 'package com.jinyule.mirror.sender;'; cat "$classes/body"; echo '}'; } > "$classes/ConnectFailure.java"
{ echo 'package com.jinyule.mirror.sender; class VideoPipeline {'; grep -E 'static final int (DEFAULT_FPS|MAX_FPS|DEFAULT_BOX_LONG|DEFAULT_BOX_SHORT) =' "$s/VideoPipeline.java"; echo '}'; } > "$classes/VideoPipeline.java"
echo 'package com.jinyule.mirror.sender; class Target { } class TvNames { static String show(Target t) { return ""; } }' > "$classes/Target.java"
javac -encoding UTF-8 -nowarn -d "$classes" "$here/GoldenGen.java" "$classes/ConnectFailure.java" "$classes/VideoPipeline.java" "$classes/Target.java" \
  "$root"/common/src/main/java/com/jinyule/mirror/proto/*.java \
  "$s"/CongestionController.java "$s"/RetryPolicy.java "$s"/MediaScheduler.java "$s"/CastTips.java "$s"/BlackTipJudge.java \
  "$s"/SlowNetJudge.java "$s"/LateSends.java "$s"/TvTipSender.java "$s"/AddressParser.java "$s"/Caps.java "$s"/Copy.java "$s"/CopyTrust.java
java -cp "$classes" com.jinyule.mirror.sender.GoldenGen "$out" "$scale" "$seed"
