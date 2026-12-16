# Docker-harness L0 consensus verification (2026-12-16)

This directory retains the Docker-harness verification for the 2026-12-23
consensus-review implementation, complementing the local-process
production-parameter mesh evidence in `../2026-12-16-production-mesh/`.

The host has Docker Engine and Compose installed but no host
`/var/run/docker.sock`, no `newuidmap`/`newgidmap`, and only a single-UID user
namespace mapping. The harness therefore runs a real Docker daemon inside an
unprivileged user/network/cgroup/mount namespace, with real Compose services,
real containers, the built `layer0-server` executable jar, and the real
PostgreSQL server reachable on host `localhost:5432`.

The container runtime environment adaptation is limited to:

- single-UID user namespace => vfs storage driver, a minimal OCI spec edit in
  `harness/runc-wrapper.py` (drop unmapped-UID/gid devpts/sysfs mounts), and
  host `/usr` + `/etc` bind mounts for Java 25;
- PostgreSQL runs on the host server with one database per node
  (`layer0_0`..`layer0_4`) instead of five `postgres:16` containers;
- the daemon runs in its own network namespace, bridged to the host with
  `harness/relay.py` (Unix-socket relays for API ports 8081-8085 and PostgreSQL
  15432 -> host 5432);
- the compose override uses host networking with distinct gossip/peer ports
  per node and adds `gossip.peers` so the 5-node mesh connects (the original
  bridge network gives each container its own loopback).

None of this changes consensus rules, the layer0-server jar, the compose
service definitions' envelope, or the helper drill scripts under test. The
original `helper/fulltest/run-tests.sh`, `fault-drill-5.sh` and
`leak-drill-5.sh` are executed unmodified; `harness/docker-wrapper.sh` only
injects the override compose file, resets per-node host databases on
`compose up`, and maps `docker exec l0-pg-0 psql ...` to the host JDBC admin
helper.

## Harness files

- `harness/relay.py` — TCP/Unix socket relay.
- `harness/DbTool.java`, `harness/dbtool.sh` — reset/exec/query helper using
  the PostgreSQL JDBC driver.
- `harness/docker-compose.override.yml` — host-network/database/port override.
- `harness/docker-wrapper.sh` — wrapper injecting the override and DB reset.
- `harness/start-inner.sh`, `harness/start-outer.sh` — daemon and relay
  startup.
- `harness/runc-wrapper.py` — OCI spec adapter for the single-UID user
  namespace.
- `harness/docker-daemon.json`, `harness/image-build.sh` — daemon config and
  base image build.

## Runs

Each run directory contains `commands.log` (verbatim command output),
`exit-code.txt`, `final-snapshot.txt` (all node finality responses plus
per-node `stake_deposits` aggregates from the final state), `logs/` (node
log4j files and `docker logs`), and any drill-specific artifacts.

All runs use the built `layer0-server-0.6.120-exec.jar`, SHA-256
`950251104c8498c6a2b839ee26e305b0af543e3ef71fcff28f6fd5704e96daf2`, and execute
the helper scripts under `helper/fulltest/` unmodified.

### `runs/fault-drill-5/` — PASS (exit 0)

`helper/fulltest/fault-drill-5.sh` on the production profile
(`SERVER_NET=Mainnet`, `Layer0Params`, 12s slots, 8-slot epochs,
`POS_SINGLEPROPOSER=false`, gossip mesh restored on distinct host-network
ports; `KEEP_MESH=1` for post-run capture; no consensus or source changes).

Result: 5-node mesh reached finalized epoch 2 at chain length 32; stopping
2/5 validators left the 3 live nodes advancing (cl 33 -> 34) without moving
the finalized checkpoint; restarting them resumed finality (epoch 2 -> 3) and
all 5 converged on finalized hash
`0ecaba71da0acfbbc34a9668cf96f514846158224c9123f06f4680751562796d`
(chain length 40, justified epoch 4). All five `stake_deposits` snapshots show
5 deposits, 0 slashed, total bond `160000000000`.

### `runs/run-tests/` — PASS (exit 0)

`helper/fulltest/run-tests.sh` with `KAFKA_STREAMS=0`, `L0_TEST_DB_PORT=5432`
(host PostgreSQL on the Docker daemon host). `mvn test -pl layer0-server`
passed 245 tests across 29 reports (0 failures, 0 errors, 10 skipped); the
`surefire-reports/` tree is retained. Command transcript ends with
`All tests passed.` / `Done.`

### `runs/deep-reorg/` — PASS (exit 0)

Targeted deep-reorg / restart / partition-parent regression run against the
same PostgreSQL and built jar (no mesh required):

- `layer0-server` ITs (30 tests, 0 failures): `NodeWedgeReorgIT`,
  `ReorgFinalityGuardIT`, `StaleBacklogIT`, `FinalitySurvivesRestartIT`,
  `DivergedSyncCutoffIT`, `SideBranchBeaconValidationIT`, `BlockPruneIT`,
  `SyncForkTest`.
- `bigt-ai-servercore` DB tests (24 tests, 0 failures):
  `L0ReorgAtomicDbTest`, `DeepDoubleSpendTwoStoreDbTest`,
  `TwoNodeConvergenceDbTest`, `WithdrawalBranchDeterminismDbTest`,
  `WithdrawalChurnConvergenceDbTest`, `PrunedAnchorSeedParityDbTest`,
  `DeepChainActivationFactDbTest`, `LeakBranchVisibilityDbTest`,
  `BondBurnBranchVisibilityDbTest`, `ReStakeGenerationDbTest`.

Full command output and copied surefire XML reports are retained.

### `runs/leak-drill-5/` — full wall-clock inactivity-leak drill

`helper/fulltest/leak-drill-5.sh` on the production profile
(`SERVER_NET=Mainnet`, `Layer0Params`, 12s slots, 8-slot epochs, validator
rotation, gossip mesh), with `LEAK_MAX_WAIT=7200`, `CONVERGE_MAX_WAIT=1800`,
and `KEEP_MESH=1` so the post-drill finality/DB snapshot and node logs are
captured before teardown. The helper script asserts that finality resumes
while 2/5 validators remain offline and then that all five converge after
rejoin. See `commands.log`, `exit-code.txt`, `final-snapshot.txt`, `logs/`.
