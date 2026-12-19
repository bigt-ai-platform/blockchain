#!/usr/bin/env python3
"""Generate the host-network compose override for direct Docker daemon runs.

Adapted from plan/verification/2026-12-16-docker-harness/harness/gen-compose-override.py
for the current host: the Docker daemon is directly reachable (/var/run/docker.sock),
and the per-node databases live in the host PostgreSQL container
(test-bigtai-postgres, localhost:5432, root/test1234). The helper scripts under
helper/fulltest are executed unmodified.

Profiles:
  production  - SERVER_NET=Mainnet (12s slots, 8-slot epochs), POS_SINGLEPROPOSER=false,
                -Dpos.warmupSlots=1 (matches the retained local mesh drill).
  test2s      - SERVER_NET=Test, 2s slots, single-proposer (run-tests).
"""
import sys
from pathlib import Path

profile = sys.argv[1] if len(sys.argv) > 1 else "production"
out_path = Path(sys.argv[2] if len(sys.argv) > 2 else "docker-compose.override.yml")
work = sys.argv[3] if len(sys.argv) > 3 else "work"
image = sys.argv[4] if len(sys.argv) > 4 else "layer0-server:review-2026-12-19-latest"

if profile not in ("production", "test2s"):
    raise SystemExit("profile must be production or test2s")

services = []
for i in range(5):
    peers = ",".join(f"127.0.0.1:{8081 + j}" for j in range(5))
    requester = ",".join(f"http://127.0.0.1:{8081 + j}" for j in range(5) if j != i)
    gossip = ",".join(f"127.0.0.1:{19093 + j}" for j in range(5))
    if profile == "production":
        net, slot, single, warmup = "Mainnet", "12000", "false", "1"
    else:
        net, slot, single, warmup = "Test", "2000", "true", "0"
    java_opts = (
        f"-Dpos.warmupSlots={warmup} -Xmx1g -Dgossip.port={19093 + i} "
        f"-Dgossip.peers={gossip} -Dpeer.udpPort={19303 + 2 * i} "
        f"-Dpeer.tcpPort={19304 + 2 * i}"
    )
    env = {
        "DB_HOSTNAME": "127.0.0.1",
        "DB_PORT": "5432",
        "DB_NAME": f"layer0_{i}",
        "SERVER_NET": net,
        "POS_GOSSIP_PEERS": peers,
        "REQUESTER": requester,
        "POS_SLOT_INTERVAL_MS": slot,
        "POS_SINGLEPROPOSER": single,
        "LOGGING_LEVEL_BIGTANGLE": "INFO",
        "HIKARI_MAX_POOL": "8",
        "HIKARI_MIN_IDLE": "1",
        "SERVICE_SCHEDULE_UPCHAINRATE": "1000",
        "SERVICE_SYNC_RATE": "4000",
        "JAVA_OPTS": java_opts,
    }
    serv = f"""  l0-server-{i}:
    network_mode: host
    networks: !reset []
    ports: !reset []
    working_dir: /work
    depends_on: !reset {{}}
    environment:"""
    for k, v in env.items():
        serv += f'\n      {k}: "{v}"'
    serv += (
        "\n    volumes:"
        f'\n      - "{work}/node-{i}:/work"'
    )
    services.append(serv)
    pg = (
        f"  postgres-l0-{i}:\n"
        f"    image: {image}\n"
        '    entrypoint: ["/bin/sh", "-c", "while true; do sleep 3600; done"]\n'
        "    command: !reset []\n"
        "    network_mode: host\n"
        "    networks: !reset []\n"
        "    ports: !reset []\n"
        "    healthcheck:\n"
        "      disable: true\n"
        "    depends_on: !reset {}\n"
    )
    services.append(pg)

out_path.write_text("services:\n" + "\n".join(services) + "\n")
print(f"wrote {out_path} ({profile}, image={image}, work={work})")
