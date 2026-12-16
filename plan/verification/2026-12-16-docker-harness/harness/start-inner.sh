#!/bin/sh
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
export HOME=/tmp/opencode/docker-home
mkdir -p /tmp/opencode/docker-home /tmp/opencode/docker-data /tmp/opencode/docker-exec /tmp/opencode/verify/relay
exec unshare -Ur -n -C -m sh -c '
  set -x
  mkdir -p /sys/fs/cgroup
  mount -t cgroup2 none /sys/fs/cgroup
  ip link set lo up
  mount --bind /usr/bin/runc /tmp/opencode/runc-real
  mount --bind /tmp/opencode/bin/runc /usr/bin/runc
  rm -f /tmp/opencode/verify/relay/in-*.sock /tmp/opencode/verify/relay/pg.sock /tmp/opencode/docker.sock
  for p in 8081 8082 8083 8084 8085 8086 8087 8088 8089 8090; do
    python3 /tmp/opencode/verify/relay.py unix-listen /tmp/opencode/verify/relay/in-$p.sock tcp-connect 127.0.0.1:$p &
  done
  python3 /tmp/opencode/verify/relay.py tcp-listen 127.0.0.1:15432 unix-connect /tmp/opencode/verify/relay/pg.sock &
  dockerd --config-file=/tmp/opencode/daemon.json -G 0 --host=unix:///tmp/opencode/docker.sock --data-root=/tmp/opencode/docker-data --exec-root=/tmp/opencode/docker-exec --pidfile=/tmp/opencode/docker.pid --storage-driver=vfs --iptables=false --ip6tables=false --bridge=none --ip-forward=false --ip-masq=false --userland-proxy=false &
  # keep the namespace alive
  wait
'
