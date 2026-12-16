#!/bin/sh
set -e
# Stop previous relays if any
if [ -f /tmp/opencode/verify/outer-pids ]; then
  while read pid; do kill "$pid" 2>/dev/null || true; done < /tmp/opencode/verify/outer-pids
fi
sleep 1
mkdir -p /tmp/opencode/verify/relay
: > /tmp/opencode/verify/outer-pids
for p in 8081 8082 8083 8084 8085; do
  nohup python3 /tmp/opencode/verify/relay.py tcp-listen 127.0.0.1:$p unix-connect /tmp/opencode/verify/relay/in-$p.sock >/tmp/opencode/verify/relay/outer-$p.log 2>&1 &
  echo $! >> /tmp/opencode/verify/outer-pids
done
nohup python3 /tmp/opencode/verify/relay.py unix-listen /tmp/opencode/verify/relay/pg.sock tcp-connect 127.0.0.1:5432 >/tmp/opencode/verify/relay/outer-pg.log 2>&1 &
echo $! >> /tmp/opencode/verify/outer-pids
