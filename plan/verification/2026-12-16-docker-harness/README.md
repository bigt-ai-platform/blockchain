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

Historical note: the `runs/` and `runs-20261218/` evidence below was produced
under that unprivileged-daemon arrangement. On 2026-12-19 a direct host Docker
daemon became reachable at `/var/run/docker.sock` (Docker Engine 29.10.1;
`newuidmap`/`newgidmap` still absent), so the exact-final-jar reruns in
`runs-20261219/` used direct Docker Compose with host networking and the host
PostgreSQL container; see `runs-20261219/README.md`.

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

## Final release-gate runs — `runs-20261218/` (2026-12-18/19)

Final-tree harness evidence on a host with a working Docker daemon. The
executable jar and image used by each run are recorded with that run; the
`run-tests`/`fault-drill-5` runs used `layer0-server:review-2026-12-18-final`
(jar `0a7003532f3f9c2ee69152881bea275464ae4f8a38dfd44b7bb6d92900729aa7`),
and the final leak run used `layer0-server:review-2026-12-19-anchorfix` (jar
`d1936ec2d4d93d2cf9f13199b6be104b0d41455477d0ef3c85693d4cedea3b8d`, built
after the SyncBlockService finalized-anchor fix and full `mvn -B verify`
BUILD SUCCESS).

### `runs-20261218/run-tests/` — PASS (exit 0)

`KAFKA_STREAMS=0`, host PostgreSQL, `L0_TEST_DB_PORT=5432`; image
`layer0-server:review-2026-12-18-final` (jar `0a700353...`). The transcript
ends with `All tests passed.` / `Done.`; 29 surefire reports total 218 tests,
0 failures, 0 errors, 9 skipped. Metadata is in `run-metadata.txt`.

### `runs-20261218/fault-drill-5/` — PASS (exit 0)

Production profile (`SERVER_NET=Mainnet`, 12s slots, 8-slot epochs,
`POS_SINGLEPROPOSER=false`, gossip mesh, `KEEP_MESH=1`). Pre-outage finalized
epoch 3 at chainlength 163; stopping 2/5 validators kept the live nodes
advancing 165 -> 166 with the finalized checkpoint unchanged; restarting them
converged all five on finalized epoch 5 /
`0d95be12320ee4d4293eb56690d35b7061e2a72f86065c645167d6ab142aa02b` at
chainlength 248. `final-snapshot.txt` records 5 deposits, 0 slashed validators
and total bond `160000000000` on every node; `logs/` retains per-node logs.

### `runs-20261218/deep-reorg/` — PASS (exit 0)

Targeted PostgreSQL regression suite (`LAYER0_RC=0`, `SERVERCORE_RC=0`).
Archived surefire XML totals: `layer0-server` 36 reports / 239 tests, and
`bigt-ai-servercore` 343 reports / 1100 tests, all 0 failures / 0 errors
(layer0 has 9 skipped). Named layer0 integration tests include
`NodeWedgeReorgIT`, `ReorgFinalityGuardIT`, `StaleBacklogIT`,
`FinalitySurvivesRestartIT`, `DivergedSyncCutoffIT`,
`SideBranchBeaconValidationIT`, `BlockPruneIT`, and `SyncForkTest`; servercore
DB tests include `DeepChainActivationFactDbTest`,
`PrunedAnchorSeedParityDbTest`, `CheckpointIndexDeepAncestryDbTest`,
`SyncPageLocalChainValidationTest`, `L0ReorgAtomicDbTest`,
`DeepDoubleSpendTwoStoreDbTest`, `TwoNodeConvergenceDbTest`,
`WithdrawalBranchDeterminismDbTest`, `WithdrawalChurnConvergenceDbTest`,
`LeakBranchVisibilityDbTest`, `BondBurnBranchVisibilityDbTest`, and
`ReStakeGenerationDbTest`. A final-tree targeted rerun on the anchor-fix code
is retained as `commands-final-anchorfix.log` / `exit-code-final-anchorfix.txt`
and records `LAYER0_RC=0` and `SERVERCORE_RC=0` (previous transcript kept as
`commands-pre-anchorfix.log`).

### `runs-20261218/leak-drill-5/` — final production-profile inactivity-leak drill

Command: `L0_IMAGE=layer0-server:review-2026-12-19-anchorfix KEEP_MESH=1
LEAK_MAX_WAIT=7200 CONVERGE_MAX_WAIT=1800 PRE_FINALITY_ATTEMPTS=300
bash helper/fulltest/leak-drill-5.sh`, with the scratch production-profile
compose override (`Mainnet`, 12s slots, `POS_SINGLEPROPOSER=false`, per-node
`REQUESTER`, gossip peers on 19093, `-Dpos.warmupSlots=1`).

Result: **PASS, exit 0** (`exit-code.txt` / `final-exit-code.txt`).
Pre-outage all five nodes were finalized at epoch 1, chainlength 24
(`74c747a4fcbfb4f5…`). After stopping `l0-svr-1` and `l0-svr-2` (2/5 = 40%
of stake), the live three advanced without finality while the leak drained the
offline weight (`totalStake` 160000000000 -> 140104690344); finality resumed
while the two stayed offline: `finality resumed WHILE 2/5 stayed offline
(epoch 1 -> 22)`, and the three live nodes agreed on the leaked-chain
finalized hash `3e71f0deb67ce3b4…`. After restarting the two nodes, all five
converged on finalized epoch 23 /
`374d206e496768d8ca1cbf9ad63b608f93b4946b794f151cd7150bd9e2970c30`
(helper: `all 5 nodes agree on 374d206e496768d8…` /
`5-node inactivity-leak drill passed`). `final-snapshot.txt` records the
five-node post-pass state (chainlength 206-207, justified epoch 24, finalized
epoch 23, totalStake 140104690344) and `final-db/leak-db-summary.txt` records
5 deposit rows, 0 slashed, stake-deposit sum 140104690344 on all five
databases. Node logs are retained under `final-logs/`.

The drill's pre-outage wait was made configurable by
`PRE_FINALITY_ATTEMPTS` (default 150, unchanged); the production run used 300
because a fresh five-node mesh on this host needed slightly over the default
wall window to reach finalized epoch 1. The outage/leak assertions themselves
are unchanged: 2/5 validators offline, finality must resume while they remain
offline, then all five must converge after rejoin.

Retained pre-final attempts (all failure logs kept for audit):

- `commands-pre-sync-fix.log`: Test-profile attempt on the pre-fix image that
  exposed the stale-branch sync-page rejection.
- `commands-timeout-3600.log` + `post-timeout-finality.txt`: production-profile
  attempt that timed out at 3600 s just before the leak finalized epoch 22;
  the retained mesh then finalized epoch 22 on the next block (~45 s later),
  showing the leak itself worked and the window was simply too tight.
- `commands-preoutage-stuck-node5.log` + `node5-stuck-tail.log`: a rerun where
  node 5 forked at chainlength 11 and rejected manual peer pages starting at
  chainlength 12 because the peer's parent block 11 was not stored locally.
  This exposed the sync-range start gap fixed by
  `SyncBlockService.rangeSyncStart` (start at the local finalized checkpoint);
  the production mesh run then exercised the new anchor path and converged.
- `commands-preoutage-timeout-final.log`: failed ahead of outage because the
  default 150-attempt pre-outage wait expired while all five nodes were still
  at `cl=28, justified=1, finalized=0`; this led to the configurable
  `PRE_FINALITY_ATTEMPTS` env and the final 300-attempt run.

## Exact-final-jar review-closure reruns — `runs-20261219/` (2026-12-19)

With the direct host Docker daemon at `/var/run/docker.sock` (Engine 29.10.1;
`newuidmap`/`newgidmap` still absent), all four Docker harnesses were rerun on
the exact latest-review closure jar, SHA-256
`327ced1f6a664397b6c3d4062273c8c044cd10d73c19e810c4feea7f8b12a3a9`, image
`layer0-server:review-2026-12-19-latest` (image ID
`sha256:b2a5d43c3167b2ea9dfcfff583de541860169146689cd9d96906d775997b5891`),
using host networking and the host PostgreSQL container. Full metadata, helper
scripts, commands, snapshots, node logs and surefire reports are in
`runs-20261219/README.md`.

- `run-tests` — PASS (exit 0, `11:00:35Z`-`11:11:24Z`; 38 reports / 246 tests,
  0 failures, 0 errors, 9 skipped; `All tests passed.`).
- `deep-reorg` — PASS (exit 0, `11:12:00Z`-`11:16:38Z`; `layer0-server` 30
  tests and `bigt-ai-servercore` 26 DB tests, both `BUILD SUCCESS`, 0 failures,
  0 errors).
- `fault-drill-5` — PASS (exit 0, `11:44:54Z`-`12:00:30Z`; production 12s
  profile, pre-outage finalized epoch 3 at chainlength 40, 2/5 outage advanced
  live nodes 41 -> 42 with the checkpoint unchanged, rejoin resumed finality
  epoch 3 -> 6 with all five on
  `f14ae8236d5fbdfca1c06e78daa0b8e049c2f73a1187c5525c3a39df35b4f532` at
  chainlength 72-73; every database 5 deposits, 0 slashed, total bond
  160000000000).
- `leak-drill-5` — PASS (exit 0, `12:01:07Z`-`13:28:38Z`; production 12s
  profile, pre-outage finalized epoch 1 at chainlength 24; with 2/5 offline,
  total stake drained 160000000000 -> 140104690344 and finality resumed while
  they stayed offline (epoch 1 -> 22), the three live nodes agreeing on
  leaked-chain finalized `bb3555f969a195e2…`; after rejoin all five converged
  on finalized epoch 25 /
  `d48dc6604ccd756a1ae6c2fbfb2347b8d80e5e7107fbb0b830174da6c1ee1708` at
  chainlength 220-223; every database 5 deposits, 0 slashed, stake sum
  140104690344).
