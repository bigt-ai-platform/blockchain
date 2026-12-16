#!/usr/bin/env python3
"""Generate the host-network compose override for the Docker harness.

Profiles:
  production  - SERVER_NET=Mainnet (Layer0Params: 12s slots, 8-slot epochs),
                multi-validator rotation (matches production parameters).
  test3s      - SERVER_NET=Test with 3s slots and single-proposer (used for
                the wall-clock inactivity-leak drill where the Test net's
                32-slot epoch / 4-epoch leak threshold is the intended config).

The helper scripts under test are not modified. Only the compose service
environment/volumes/network attachment is adapted because the single-UID
user namespace cannot run the bridge network or the stock images.
"""
import sys
from pathlib import Path

profile = sys.argv[1] if len(sys.argv) > 1 else "production"
if profile not in ("production", "test2500", "test2250", "test1s", "test2s", "test3s", "test4s"):
    raise SystemExit("profile must be production, test2500, test2250, test1s, test2s, test3s or test4s")

services = []
for i in range(5):
    peers = ",".join(f"127.0.0.1:{8081 + j}" for j in range(5))
    gossip = ",".join(f"127.0.0.1:{19093 + j}" for j in range(5))
    java_opts = (
        f"-Dpos.warmupSlots=0 -Xmx1g -Dgossip.port={19093 + i} "
        f"-Dgossip.peers={gossip} -Dpeer.udpPort={19303 + 2 * i} "
        f"-Dpeer.tcpPort={19304 + 2 * i}"
    )
    if profile == "production":
        net, slot, single = "Mainnet", "12000", "false"
    elif profile == "test4s":
        net, slot, single = "Test", "4000", "true"
    elif profile == "test2s":
        net, slot, single = "Test", "2000", "true"
    elif profile == "test1s":
        net, slot, single = "Test", "1000", "true"
    elif profile == "test2250":
        net, slot, single = "Test", "2250", "true"
    elif profile == "test2500":
        net, slot, single = "Test", "2500", "true"
    else:
        net, slot, single = "Test", "3000", "true"
    env = {
        "DB_HOSTNAME": "127.0.0.1",
        "DB_PORT": "15432",
        "DB_NAME": f"layer0_{i}",
        "SERVER_NET": net,
        "POS_GOSSIP_PEERS": peers,
        "REQUESTER": "http://127.0.0.1:8085",
        "POS_SLOT_INTERVAL_MS": slot,
        "POS_SINGLEPROPOSER": single,
        "LOGGING_LEVEL_BIGTANGLE": "INFO",
        "HIKARI_MAX_POOL": "8",
        "HIKARI_MIN_IDLE": "1",
        "SERVICE_SCHEDULE_UPCHAINRATE": "1000",
        "SERVICE_SYNC_RATE": "4000",
        "JAVA_OPTS": java_opts,
    }
    if profile != "production":
        env["JAVA_OPTS"] = java_opts + " -XX:+UseSerialGC -XX:ActiveProcessorCount=1"
        env["LOGGING_LEVEL_BIGTANGLE"] = "INFO"
    vols = ["/usr:/usr:ro", "/etc:/etc:ro", f"/tmp/opencode/verify/work/node-{i}:/work"]
    serv = f"""  l0-server-{i}:
    image: local/l0base:latest
    network_mode: host
    networks: !reset []
    ports: !reset []
    working_dir: /work
    depends_on: !reset {{}}
    environment:"""
    for k, v in env.items():
        serv += f'\n      {k}: "{v}"'
    serv += "\n    volumes:"
    for v in vols:
        serv += f'\n      - "{v}"'
    services.append(serv)
    pg = (
        f"  postgres-l0-{i}:\n"
        "    image: local/l0base:latest\n"
        '    entrypoint: ["/bin/sh", "-c", "while true; do sleep 3600; done"]\n'
        "    command: !reset []\n"
        "    network_mode: host\n"
        "    networks: !reset []\n"
        "    ports: !reset []\n"
        "    healthcheck:\n"
        "      disable: true\n"
        "    depends_on: !reset {}\n"
        "    volumes:\n"
        '      - "/usr:/usr:ro"\n'
        '      - "/etc:/etc:ro"'
    )
    services.append(pg)

Path("/tmp/opencode/verify/docker-compose.override.yml").write_text(
    "services:\n" + "\n".join(services) + "\n"
)
print(f"wrote /tmp/opencode/verify/docker-compose.override.yml ({profile})")
