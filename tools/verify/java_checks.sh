#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
sdk=${ANDROID_JAR:-${ANDROID_HOME:?Set ANDROID_HOME or ANDROID_JAR}/platforms/android-36/android.jar}
test -f "$sdk" || { echo "Set ANDROID_JAR to an installed platform android.jar" >&2; exit 1; }
classes=$(mktemp -d)
trap 'rm -rf "$classes"' EXIT
vd=sender/src/main/java/com/jinyule/mirror/sender/vd
javac -encoding UTF-8 -classpath "$sdk" -d "$classes" \
    "$vd/VdError.java" "$vd/VdStateMachine.java" "$vd/VdHelperHandoff.java" "$vd/VdHelperNonces.java" \
    "$vd/builtin/CastLease.java" "$vd/builtin/PrepareGate.java" \
    tools/verify/VdChecks.java tools/verify/SlotChecks.java
java -classpath "$classes:$sdk" com.jinyule.mirror.sender.vd.builtin.VdChecks
java -classpath "$classes:$sdk" com.jinyule.mirror.sender.vd.SlotChecks
