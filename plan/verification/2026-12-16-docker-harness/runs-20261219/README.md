# Docker-harness runs on the final 2026-12-19 review-closure jar

This directory holds the Docker-harness reruns for the 2026-12-23 consensus
review closure on the exact final jar. Unlike the historical `runs/` and
`runs-20261218/` Docker evidence, these runs used a reachable host Docker
daemon (`/var/run/docker.sock`, Docker Engine 29.10.1) instead of the
unprivileged user-namespace daemon. `newuidmap`/`newgidmap` remain absent, so
the runs used host networking plus the existing host PostgreSQL container
`test-bigtai-postgres` (`root`/`test1234`, port 5432) with one database per
node (`layer0_0`..`layer0_4`).

Image and jar:

- `layer0-server:review-2026-12-19-latest`
- image ID `sha256:b2a5d43c3167b2ea9dfcfff583de541860169146689cd9d96906d775997b5891`
- `/app/app.jar` in the image and
  `layer0-server/target/layer0-server-0.6.120-exec.jar` both SHA-256
  `327ced1f6a664397b6c3d4062273c8c044cd10d73c19e810c4feea7f8b12a3a9`
- build log: `image-build.log`
- source commit: `26d62d5da5a1400b4429ea8780b5428849cd406e`

Helper setup kept in this directory:

- `gen_override.py` generates the host-network compose overrides. The
  `production` profile uses Mainnet production `Layer0Params` (12s slots,
  8-slot epochs), `POS_SINGLEPROPOSER=false`, `-Dpos.warmupSlots=1`,
  per-node `REQUESTER` lists pointing at the other four nodes, and the five
  gossip peers on 19093-19097. The `test2s` profile is the 2s-slot test
  configuration.
- `docker-wrapper.sh` injects the override after `-f`, resets the per-node
  databases on `compose up`, and maps `docker exec l0-pg-0` to the host
  PostgreSQL container.
- `capture_snapshot.sh` captures all five nodes' `getOptimisticFinality`
  responses and each database's `stake_deposits` aggregate.

The helper drill scripts under `helper/fulltest/` were executed unmodified
except for one documented wait-window knob: `fault-drill-5.sh` now accepts
`PRE_FINALITY_ATTEMPTS` (default 150, unchanged), matching `leak-drill-5.sh`,
because a fresh Mainnet 12s mesh on this host needed more than 450 s to reach
finalized epoch 1. Production Java, `Layer0Params`, and consensus rules were
not changed by any run.

## `run-tests/` — PASS (exit 0)

Command: `KAFKA_STREAMS=0 L0_TEST_DB_PORT=5432
L0_IMAGE=layer0-server:review-2026-12-19-latest bash helper/fulltest/run-tests.sh`
against the `test2s` override and host PostgreSQL.

Started `2026-12-19T11:00:35Z`, ended `2026-12-19T11:11:24Z`, exit 0.
`commands.log` ends with `All tests passed.`. Archived surefire reports contain
38 `TEST-*.xml` classes and 246 tests, 0 failures, 0 errors, 9 skipped.

## `deep-reorg/` — PASS (exit 0)

Targeted PostgreSQL deep-reorg / restart / divergent-sync suites on the final
tree:

- `layer0-server` ITs: `NodeWedgeReorgIT`, `ReorgFinalityGuardIT`,
  `StaleBacklogIT`, `FinalitySurvivesRestartIT`, `DivergedSyncCutoffIT`,
  `SideBranchBeaconValidationIT`, `BlockPruneIT`, `SyncForkTest` — 30 tests,
  0 failures, 0 errors, `BUILD SUCCESS`.
- `bigt-ai-servercore` DB tests: `L0ReorgAtomicDbTest`,
  `DeepDoubleSpendTwoStoreDbTest`, `TwoNodeConvergenceDbTest`,
  `WithdrawalBranchDeterminismDbTest`, `WithdrawalChurnConvergenceDbTest`,
  `PrunedAnchorSeedParityDbTest`, `DeepChainActivationFactDbTest`,
  `LeakBranchVisibilityDbTest`, `BondBurnBranchVisibilityDbTest`,
  `ReStakeGenerationDbTest` — 26 tests, 0 failures, 0 errors,
  `BUILD SUCCESS`.

Started `2026-12-19T11:12:00Z`, ended `2026-12-19T11:16:38Z`;
`layer0_rc=0`, `servercore_rc=0`. Command logs and copied surefire XML
reports are retained.

## `fault-drill-5/` — PASS (exit 0)

The `production` profile was run with
`KEEP_MESH=1 RUNKAFKASTREAM=false PRE_FINALITY_ATTEMPTS=400
L0_IMAGE=layer0-server:review-2026-12-19-latest bash
helper/fulltest/fault-drill-5.sh`. The wrapper captured the final snapshot and
node logs before tearing down the mesh.

Started `2026-12-19T11:44:54Z`, ended `2026-12-19T12:00:30Z`, exit 0.
Result: pre-outage all five nodes reached chainlength 40 / finalized epoch 3
(`f753d0e5bca24d5b…`); stopping `l0-svr-1` and `l0-svr-2` (2/5 of the stake)
kept the three live nodes advancing chainlength 41 -> 42 without moving the
finalized checkpoint; restarting the two validators resumed finality
(epoch 3 -> 6) and all five agreed on finalized
`f14ae8236d5fbdfca1c06e78daa0b8e049c2f73a1187c5525c3a39df35b4f532`,
justified epoch 7 at chainlength 72-73. Every `stake_deposits` aggregate was
`5|0|160000000000` (5 deposits, 0 slashed, total bond 160000000000).

Retained failure attempts:

- `fault-drill-5-failed-attempt1-self-requester/` (exit 1,
  `2026-12-19T11:18:30Z`-`11:28:36Z`): the generated override set every
  node's `REQUESTER` to `http://127.0.0.1:8085`, so node 5 pointed at itself
  (`Requester discovery: 1 endpoint(s) known`) and could not fetch missing
  referenced blocks while lagging. Fixed by generating a per-node requester
  list of the other four nodes (`Requester discovery: 4 endpoint(s) known`),
  matching the local production mesh invocation.
- `fault-drill-5-failed-attempt2-prefinality-timeout/` (exit 1,
  `2026-12-19T11:31:00Z`-`11:40:41Z`): node requester discovery was fixed
  (4 endpoints), but the default 150 x 3 s = 450 s pre-outage wait expired
  before the 12s-slot fresh mesh reached finalized epoch 1. The wait was made
  configurable through `PRE_FINALITY_ATTEMPTS` (default unchanged at 150),
  and the passing run used 400.

## `leak-drill-5/` — PASS (exit 0)

The same image and production profile were used with
`KEEP_MESH=1 RUNKAFKASTREAM=false PRE_FINALITY_ATTEMPTS=400 LEAK_MAX_WAIT=7200
CONVERGE_MAX_WAIT=1800 L0_IMAGE=layer0-server:review-2026-12-19-latest bash
helper/fulltest/leak-drill-5.sh`.

Started `2026-12-19T12:01:07Z`, ended `2026-12-19T13:28:38Z`, exit 0.
Result: pre-outage all five nodes were at chainlength 24 / finalized epoch 1
(`54d18aea94129bcf…`). After stopping `l0-svr-1` and `l0-svr-2` (2/5 = 40% of
the stake), the live three kept producing while the leak drained total stake
from `160000000000` to `140104690344`; finality resumed while the two stayed
offline (epoch 1 -> 22) and the three live nodes agreed on leaked-chain
finalized `bb3555f969a195e2…`. After restarting the two nodes, all five
converged on finalized epoch 25 /
`d48dc6604ccd756a1ae6c2fbfb2347b8d80e5e7107fbb0b830174da6c1ee1708`
(justified epoch 26). The final snapshot (`final-snapshot.txt`, captured
`2026-12-19T13:27:27Z`) shows chainlength 220-223 on all five nodes,
`totalStake`/`headVoteWeight` `140104690344`, and every database aggregate
`5|0|140104690344` (5 deposits, 0 slashed, stake-deposit sum 140104690344).
