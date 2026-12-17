#!/bin/sh
# macOS 15+ 的"本地网络"隐私限制会让未授权的 java/python 访问局域网时报 "No route to host"，
# 而系统自带的 /usr/bin/nc 不受限制。没有给终端/IDE 授予本地网络权限时，用它做 TCP 中转：
#   tools/testsender/nc-relay.sh 27190 192.168.1.11 &      # 本机 127.0.0.1:27190 → 电视:27183
#   testsender --host 127.0.0.1 --port 27190 ...
# 每次只转一条连接，连接结束后自动重新监听。注意 nc 没开 TCP_NODELAY，小包可能多几毫秒。
LPORT=${1:?本地端口}
HOST=${2:?电视IP}
PORT=${3:-27183}
while true; do
  F=$(mktemp -u /tmp/nc-relay.XXXXXX)
  mkfifo "$F"
  # 等客户端发来第一个字节后才连电视，避免电视端握手超时
  /usr/bin/nc -l 127.0.0.1 "$LPORT" < "$F" | {
    dd bs=1 count=1 of="$F.first" 2>/dev/null
    cat "$F.first" - | /usr/bin/nc "$HOST" "$PORT"
  } > "$F"
  rm -f "$F" "$F.first"
done
