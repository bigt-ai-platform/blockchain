# Docker acceptance-gate runs — 2026-12-20 follow-up

These are the Docker-harness reruns required by the latest consensus review on
the final working tree after the genesis-parent parity and admission-fact
write-failure fixes. Unlike the earlier 2026-12-20 note in
`../docker-feasibility.txt`, a host Docker daemon is reachable again
(`/var/run/docker.sock`, Docker Engine 29.10.1), so both required helper
scripts were executed unmodified.

The helper scripts under `helper/fulltest/` were run as-is. As in the retained
2026-12-19 direct-daemon runs, the host uses a host-network compose override
(the generated `docker-compose.override.yml` in each run directory) and the
host PostgreSQL container `test-bigtai-postgres` (`root`/`test1234`, databases
`layer0_0`..`layer0_4` reset before compose `up`). Setup helpers retained in
this directory:

- `gen_override.py` — generates the host-network `production` and `test2s`
  compose overrides with per-node requester lists and gossip/peer ports.
- `docker-wrapper.sh` — injects the override after `-f`, resets the per-node
  databases on compose `up`, and maps `docker exec l0-pg-0 ...` to
  `docker exec test-bigtai-postgres ...`.
- `capture_snapshot.sh` — captures all five nodes' `getOptimisticFinality`
  responses and each database's `stake_deposits` aggregate.

No consensus rule, production Java, or helper script was modified for these
runs. The node work directories were made writable by the unprivileged
container user (`UID 10001`).

## Final tree and image

- Executable jar `layer0-server/target/layer0-server-0.6.120-exec.jar` SHA-256
  `c7764453a8636ae7f80c5f9cce8fc86a3ead759ea4f4f77817934c681005b6ea`.
- Docker image `layer0-server:review-2026-12-20-followup`, image ID
  `sha256:89306f1bb698dae8c1c0f4e64537fef17c9776247951b49ef015e11052434f1c`,
  built from `helper/bigt-ai/Dockerfile` with `BIG_AI_VERSION=0.6.120`
  (`image-build.log`). `/app/app.jar` inside the image has the same SHA-256 as
  the host executable jar.

## `run-tests/` — PASS (exit 0)

Command: `KAFKA_STREAMS=0 L0_TEST_DB_PORT=5432
L0_IMAGE=layer0-server:review-2026-12-20-followup bash
helper/fulltest/run-tests.sh` against the `test2s` override and host
PostgreSQL.

Started `2026-12-20T17:26:10Z`, ended `2026-12-20T17:33:46Z`, exit 0.
`commands.log` ends with `[OK] All tests passed.` and `[OK] Done.`. Archived
surefire reports contain 42 `TEST-*.xml` classes and 288 tests, 0 failures,
0 errors, 11 skipped (`surefire-layer0-server/`). Run metadata:
`run-metadata.txt`.

## `fault-drill-5/` — PASS (exit 0)

Command: `KEEP_MESH=1 RUNKAFKASTREAM=false PRE_FINALITY_ATTEMPTS=400
L0_IMAGE=layer0-server:review-2026-12-20-followup bash
helper/fulltest/fault-drill-5.sh`.

Started `2026-12-20T17:34:38Z`, ended `2026-12-20T17:45:16Z`, exit 0.
Result: pre-outage all five nodes reached chainlength 24 / finalized epoch 1
(`7750e270d9ca3465…`); stopping `l0-svr-1` and `l0-svr-2` (2/5 of the stake)
kept the three live nodes advancing chainlength 25 -> 26 without moving the
finalized checkpoint; restarting the two validators resumed finality
(epoch 1 -> 2) and all five agreed on finalized
`0f2914459f3ec6187ce98ff8473974747ef56dffacc5019cad55dbeb312133cb`, head
`16cd3ea2b62f8715100b75e1396357d887c8f284b9bd310fafba1c3d9380c70e`, chain
length 40, justified epoch 4. `final-snapshot.txt` records every node at that
same head/finalized epoch and every `stake_deposits` aggregate as
`5|0|160000000000` (5 deposits, 0 slashed, total bond 160000000000). Run
metadata: `run-metadata.txt`; per-node logs: `docker-node-0.log`..`-4.log`.
