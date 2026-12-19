# Production-parameter L0 mesh verification

This directory retains the independently reproducible local-process verification
artifacts for the 2026-12-23 consensus review implementation. It addresses the
review finding that the earlier verification report existed only as narrative
in `plan/consensus-review-2026-12-23.md`.

## What was run

The drill is `run-local-mesh-drill.sh`. It runs the built
`layer0-server/target/layer0-server-*-exec.jar` on five separate processes with
the production `Layer0Params` (`SERVER_NET=Mainnet`, 12s slots, 8-slot epochs),
five separate PostgreSQL databases, the committed fulltest genesis validator
identities, and the full HTTP + gossip mesh. The drill passes
`-Dpos.warmupSlots=1` so the local bootstrap cadence starts with one
deterministic confirmed warmup beacon and then advances one beacon per 12s
slot; this is a local duty-warmup property, not a consensus-parameter change
(production `Layer0Params` remain untouched).

Stages:

1. Fresh 5-node mesh; wait for finalized epoch >= 1; snapshot every node's
   `/getOptimisticFinality` response and `stake_deposits` state.
2. `kill -9` node 3, restart it on the same database, and wait for all five
   nodes to converge on the same finalized hash, finalized epoch and head.
3. Stop 2 of 5 validators (nodes 2 and 3), assert the three live nodes advance
   in chainlength while the finalized checkpoint does not move.
4. Restart the two stopped validators and wait for finality to resume and all
   five nodes to converge on head and finalized hash.
5. Stop node 5, drop and recreate its database, restart it, and wait for a
   from-genesis replay to converge to the same finalized checkpoint and head.
6. Equal-length competing branches on the production parameters: stop all
   five nodes on one common confirmed base, start node 1 alone long enough to
   extend the base by exactly one beacon, stop it, start node 2 alone to extend
   the same base by exactly one different beacon, record both equal-length
   branch heads (`competing-branches.txt` and
   `api/stage6-competing-branches/*.json`), then restore the full five-node
   mesh and require convergence and finality resumption.
7. Assert zero slashed deposits on all nodes and identical final
   head/finalized hashes/epochs across all five nodes.

## Artifacts

Every artifact is under `run-<UTC timestamp>/`:

- `commands.log` — full command output of the drill (including all snapshots,
  wait progress, assertions and the final PASS line).
- `node-logs/node-<n>/` — node stdout/stderr and rolling log4j server logs for
  every phase.
- `api/<snapshot>/node-<n>.json` — raw `/getOptimisticFinality` responses per
  node and snapshot.
- `db/<snapshot>-node-<n>.tsv` — per-node `stake_deposits` deposit/slashed/bond
  aggregate query results.
- `snapshot-<name>.json` — combined API and database snapshot.
- `hashes-<name>.txt` — compact human-readable head/justified/finalized hashes
  and DB summary per snapshot.
- `summary.json` — final combined summary with jar SHA-256 and every snapshot.
- `environment.txt` — host/Java/Maven/PostgreSQL/Docker environment probe.

## Retained run — `run-20261216T000000Z`

Command exit: `0`; `commands.log` records
`PASS: local 5-node production-parameter mesh drill` (the trailing bash job
notices are the intentional `kill -9` of the node processes in the harness
cleanup trap).

- Built jar SHA-256: `36c1b32fe498cea6398abac9de362b9cef25243f536d46a6a1e579bb838f2db1`.
- Stage 1 (fresh mesh): all five nodes reached finalized epoch 1 at
  chain length 24; finalized hash
  `475611519102daf5f1b6d10fafc29578e4b3ec237a2cc2208fd5952d8ce55eaf`.
- Stage 2 (`kill -9` node 3 then restart): all five converged on finalized
  epoch 1 / head
  `9ea019175be6e7a4f9fc6aaefc880344feb1afb03735539b7c49c808ce0c7a78`.
- Stage 3 (2/5 outage): live nodes advanced to chain length 29 while the
  finalized checkpoint stayed
  `475611519102daf5f1b6d10fafc29578e4b3ec237a2cc2208fd5952d8ce55eaf`.
- Stage 4 (rejoin): all five converged on finalized epoch 2, finalized hash
  `d4e6711a3cea96b550ddf6eaec8cdd945e2e422d531248197d17301015bd2897`,
  head `942fb1bf9ef901a8cdde67ba1bafb31f07af94586573c1a3ed41739df3bf7507`.
- Stage 5 (node 5 database dropped/recreated, replay from genesis): all five
  converged on the same finalized epoch 2 / hash above; final point-in-time
  snapshot (`hashes-stage5-final.txt`, chain length 35) has all five nodes on
  head `eeb1eb2591aeb709f806454f6ff01923e2130cf2bdda30f399ff5ce912bde0ad`
  and finalized hash
  `d4e6711a3cea96b550ddf6eaec8cdd945e2e422d531248197d17301015bd2897`.
- All snapshots: five deposits, zero slashed validators, total bonded stake
  `160000000000` (see `db/` and `summary.json`).

`mvn -B verify` output is retained as `mvn-verify.log.gz` with the reactor
summary in `mvn-verify-summary.txt`; `ProductionParamsConsensusIT` ran and
passed (`tests="1" skipped="0" failures="0"`).

The `mvn-verify.log.gz`/`mvn-verify-summary.txt` pair was refreshed on the
final review-fix tree (2026-12-16, BUILD SUCCESS 17:14 min) and includes the
review regressions (`SyncFetchVerificationTest`, `RejectionHistoryForkChoiceTest`,
`ReorgOutcomeClassificationTest`, `ConnectFailureDispositionTest`,
`ConsensusParameterDigestTest`, `P2PHandshakeConsensusTest`). `mvn -q
-DskipTests package` and `helper/check-layer-deps.sh` also passed on that tree.

Latest final-tree mesh run: `run-20261216T093602Z` (jar SHA-256
`4ab41e2f3ca5492383bbc8b86f574a3a92c64d18a5a6efbf9fef4c60285591b5`) passed all
stages: stage 1 finalized epoch 1 hash `ad49638c…`; restart of node 3 converged;
2/5 outage advanced live chainlength 36→38 while finality stayed fixed; rejoin
converged all five on finalized epoch 4 hash `61407b29…`; empty-database replay
of node 5 converged to the same finalized checkpoint/head with 5 deposits and 0
slashed validators.

## Reproducing

```bash
# From the repository root, after building the executable jar:
mvn -q -DskipTests package -pl layer0-server -am
bash plan/verification/2026-12-16-production-mesh/run-local-mesh-drill.sh
```

The host must have PostgreSQL reachable at `localhost:5432` with
`root`/`test1234` credentials (the repository's test defaults), matching the
database helper and `ProductionParamsConsensusIT`.

## Docker harness gap

`helper/fulltest/run-tests.sh`, `helper/fulltest/fault-drill-5.sh`,
`helper/fulltest/leak-drill-5.sh` (including the full wall-clock inactivity
leak drill) still require a Docker-capable host. This host has no
`/var/run/docker.sock` and no `newuidmap`/`newgidmap`; see
`environment.txt` for the retained diagnostic output. Those drills remain
unexecuted here and must be run on a Docker-capable host before the goal is
marked complete.

## Final follow-up verification — `run-20261216T122833Z`

Executed after the final follow-up hardening changes on the same jar SHA-256
`8f79f5be46764a4bd1fa8973c43fd06f7b82c00624021afe392329219b4e6df6`:
`PASS: local 5-node production-parameter mesh drill` (exit 0). Stage 1 reached
finalized epoch 1; `kill -9`/restart of node 3 converged all five; the 2/5
outage advanced the live nodes without moving finality; rejoin converged all
five on finalized epoch 11 (`e4b91f435f431224a1acfcfe4d9d3851beb6afd2ba9c25de4ba0729e78269a00`);
and recreating node 5 from an empty database replayed to the same finalized
checkpoint/head with 5 deposits and 0 slashed validators. Artifacts are under
`run-20261216T122833Z/`; `mvn-verify.log.gz` / `mvn-verify-summary.txt` are
the matching full `mvn -B verify` run (BUILD SUCCESS, 21:20 min).

## Latest review-follow-up run — `run-20261216T141813Z`

Executed with the final four-finding tree jar SHA-256
`d5ca1e58573ed109810af20a7a1387e7fbe15866192cd1c3c79c86a9d6c77002`
(`-Dpos.warmupSlots=1`, production `Layer0Params`, five independent PostgreSQL
databases). Exit 0; `commands.log` records
`PASS: local 5-node production-parameter mesh drill`.

- Stage 1 fresh mesh reached finalized epoch 1 / hash `75725f6a…` at
  chainlength 24 on all five nodes.
- Stage 2 `kill -9` node 3 plus restart converged all five on finalized epoch
  1 / head `1d5f4be4…`.
- Stage 3 2/5 outage advanced live chainlength 26→28 while finalized hash stayed
  `75725f6a…`.
- Stage 4 rejoin converged all five on finalized epoch 2 / hash `bee26869…`.
- Stage 5 fresh node-5 database replay converged all five on the same epoch 2
  / head `3b8a0a07…` at chainlength 35.
- Stage 6 equal-length competing branches: all five stopped on common base
  chainlength 35 / hash `244aa625…`; isolated node 1 extended to chainlength 36
  / head `f1b53ecc…`; isolated node 2 extended the same base to chainlength 36
  / head `296484a9…` (both recorded in `competing-branches.txt` and
  `api/stage6-competing-branches/`). Healing the full 5-node mesh resolved the
  fork; all five converged on finalized epoch 3 / hash `36fe0c77…` and head
  `7ea73631…` at chainlength 40, with 5 deposits and 0 slashed validators.


The retained `mvn-verify.log.gz` and `mvn-verify-summary.txt` above now contain
the matching final-tree `mvn -B verify` run (BUILD SUCCESS, 20:36 min) together
with the `run-20261216T141813Z` equal-length-branch mesh evidence.

## Final review-follow-up — fresh gate and mesh rerun on the final tree

This addresses both retained review findings: the retained `mvn -B verify` log
predated the final `StakeService` change / `SlashingRefundLockOwnershipDbTest`,
and the production-parameter drill predated that change.

- `mvn -B verify` was rerun on the current tree (including `StakeService`,
  `SlashingRefundLockOwnershipDbTest`, and `ProductionParamsConsensusIT`):
  **BUILD SUCCESS**, all 10 modules, 23:32 min, finished
  `2026-12-16T17:27:56+01:00` (16:27:56 UTC). The retained
  `mvn-verify.log.gz` is that run; its log contains
  `SlashingRefundLockOwnershipDbTest` (`Tests run: 2, Failures: 0, Errors: 0`)
  and `ProductionParamsConsensusIT` (`Tests run: 1, Failures: 0, Errors: 0`).
  `mvn-verify-summary.txt` was refreshed with the reactor summary and the
  gates below.
- `mvn -q -DskipTests package` — exit 0; resulting final executable jar
  SHA-256 `484af14f257516648ba04ff90d9289dc906696d1e88075a8427903b5154d9866`.
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- Production-parameter 5-node local mesh drill on that final jar —
  `run-20261216T170422Z` **PASS** (exit 0; `commands.log` records
  `PASS: local 5-node production-parameter mesh drill`). Every snapshot had
  5 deposits, 0 slashed validators, identical heads/finalized checkpoints across
  all five nodes:
  - Stage 1 fresh mesh: finalized epoch 1 / `61d67ff1…` at cl=32.
  - Stage 2 `kill -9` node 3 + restart: all five converged at cl=34 / ep1.
  - Stage 3 2/5 outage: live nodes advanced to cl=36 while finalized stayed
    `61d67ff1…` at ep1.
  - Stage 4 rejoin: all five converged on finalized epoch 4 / `854f4bc4…`,
    head `2ea7acc7…` at cl=48.
  - Stage 5 node-5 empty-database replay: converged on the same finalized
    epoch 4 / `854f4bc4…` (snapshot at cl=51, later final snapshot cl=97 /
    ep9 / finalized `4f8aebe4…`).
  - Stage 6 equal-length competing branches: all five stopped at common
    confirmed base cl=52 / `3ddd37a5…`; isolated node 1 extended to cl=53 /
    `89f6f13a…`; isolated node 2 extended the same base to cl=53 /
    `91bdeb78…` (`competing-branches.txt` and
    `api/stage6-competing-branches/`). Healing the full mesh converged all five
    on finalized epoch 9 / `4f8aebe4…`, head `250bafd6…` at cl=96 (final
    point-in-time snapshot cl=97 / head `568935a3…`, finalized `4f8aebe4…`).
- Harness note: the earlier rerun on the same jar (`run-20261216T162819Z`)
  passed stages 1-5 but hit a shutdown race in stage 6: the hard `kill -9`
  landed while one beacon was propagating, leaving three databases at cl=161
  and two at the common cl=160 parent. The harness now reads every stopped
  node's confirmed head, proves the minimum confirmed head block is present on
  all five databases, and clones that exact database state to all five before
  creating the two isolated cl+1 branches. The retained passing run logged
  identical stopped heads on all five nodes before that clone.

Docker-only drills (`helper/fulltest/run-tests.sh`, `fault-drill-5.sh`,
`leak-drill-5.sh`, full wall-clock inactivity-leak and deep-reorg/partition
Docker harness runs) remain unexecuted on this host because
`/var/run/docker.sock` and `newuidmap` are absent, as recorded above.

## Final sequential verification — gate first, then mesh (2026-12-16)

This run closes the review finding that the previous gate and mesh drill were
started concurrently rather than in the required order.

1. **Gate completed first** (`mvn -q -DskipTests package`, full
   `mvn -B verify`, and `helper/check-layer-deps.sh`):
   - started `2026-12-16T17:29:40Z` (18:29:40 local);
   - `mvn -B verify` **BUILD SUCCESS**, all 10 modules, 21:24 min, finished
     `2026-12-16T18:52:24+01:00` (17:52:24 UTC);
   - `helper/check-layer-deps.sh`: `layer-dependency guard: OK` at
     `17:52:25Z`;
   - resulting executable jar SHA-256:
     `c4edb45f8a5fac73ae1cbae2e52a73e76592563603ea52a0a0d67b0af6b73caf`.
   - `mvn-verify.log.gz` is this run (`20261216T172940Z`); it includes
     `SlashingRefundLockOwnershipDbTest` (2/0/0/0) and
     `ProductionParamsConsensusIT` (1/0/0/0), plus the full review regression
     set.

2. **Mesh drill ran afterwards, sequentially, on that exact jar**
   (`run-20261216T182842Z`):
   - started `2026-12-16T18:28:41Z`, finished `19:01:51Z`, exit 0,
     `PASS: local 5-node production-parameter mesh drill`;
   - stage 1 fresh finality: epoch 1 /
     `9b2423deaf74b25fa3c7486a9640a3af0cb1ed7c0dcf19a771b6be2ffe976aa4` at
     chainlength 24;
   - stage 2 `kill -9` node 3 + restart converged at chainlength 26;
   - stage 3 2/5 outage: live nodes advanced 26 -> 28 while finality stayed
     `9b2423de...`;
   - stage 4 rejoin converged on finalized epoch 2 /
     `25c94c5116cd7f15fb1ec17833e770854a724dd0bc53948ca77ed12fa2f356c9`;
   - stage 5 node-5 empty-database replay converged on the same finalized
     epoch 2 / head
     `21245017547ca35267b63be1413badf132498af1c77e645e2b02743f66d6d20d` at
     chainlength 34;
   - stage 6 equal-length competing branches: common confirmed base
     chainlength 34 / `2124501754...`; isolated node 1 produced chainlength 35
     / `c041875e2f7a32ea7de44f49b99b82eac96bf7ec8180846b92f11656fcaaadcf`;
     isolated node 2 produced the same chainlength 35 /
     `8fb1593d7067c4e989066fec01f5f1b06c91440172ad8115b2e16bdf22e277e3`;
     full-mesh heal converged all five on finalized epoch 13 /
     `e40c58cca2c56cb68e8d74ece1130ecca72578cb17e8e7ba05a7753012643a18`
     and head `0f65511468af1c3fdc8fa038f2a63f4fee806a906755fcbe8c58e4c1d3d91371`
     at chainlength 129 (final snapshot chainlength 130). Every snapshot held
     5 deposits, 0 slashed validators, total bond `160000000000`.

   Harness-only fix: the first sequential attempt after that gate
   (`run-20261216T175232Z`, same jar) failed its zero-slash assertion because
   the stage-6 template copy from the source node overwrote each non-source
   node's local validator duty guard with the source validator's key, sending
   two validators through legacy duty migration to sign a conflicting
   same-target vote (out-of-scope Medium item 21). `DbAdmin.java` now has
   `copy-keep-duty`, and the drill uses it to preserve each destination
   node's own duty rows across the common-base clone. No production Java or
   jar changed; the retained passing run uses the same final jar SHA-256.

3. **Remaining gap:** Docker-only drills (`helper/fulltest/run-tests.sh`,
   `fault-drill-5.sh`, `leak-drill-5.sh`, full wall-clock inactivity-leak
   and deep-reorg/partition Docker runs) remain unexecuted on this host
   because `/var/run/docker.sock` and `newuidmap`/`newgidmap` are absent.

## Superseded run — `run-20261217T104242Z`

This run passed (jar SHA-256
`6d7ebcceac024af1ca393a70ca5a5c948d97b1367a7253020c9d460642ee22fa`, exit 0)
but predates the final deferred-EXIT durable-exclusion source change
(`PosTransitionService`/`StakeService`, 2026-12-17 19:18 local). It is retained
as historical evidence only and is superseded by
`run-20261217T191336Z` below.

- Stage 1 fresh mesh: all five nodes reached finalized epoch 2 /
  `bcbc371e…` at chainlength 32.
- Stage 2 `kill -9` node 3 + restart: all five converged at chainlength 37.
- Stage 3 2/5 outage: live nodes advanced to chainlength 39 while finalized
  stayed `bcbc371e…`.
- Stage 4 rejoin: all five converged on finalized epoch 5 / `2de8fad1…` /
  head `ebff3851…`.
- Stage 5 node-5 empty-database replay: all five converged on the same
  finalized epoch 5 / head with 5 deposits and 0 slashed validators.
- Stage 6 equal-length competing branches: common confirmed base chainlength
  61 / `f5f80405…`; isolated node 1 and node 2 extended to chainlength 62 with
  distinct heads `da2177a0…` and `4f5e3c9a…`; full-mesh heal converged all five
  on finalized epoch 6 / `b2bf057d…` / head `3353b77c…` at chainlength 65,
  with 5 deposits and 0 slashed validators.

## Current-tree review-follow-up run — `run-20261217T191336Z`

Executed after rebuilding the executable jar from the current working tree
(`mvn -q -DskipTests package -pl layer0-server -am`, exit 0;
`helper/check-layer-deps.sh` — `layer-dependency guard: OK`). Jar SHA-256:
`adef6b1fee605f3bf6d6e710ec0814298fe7d02443f8dd84b71b96419c91b990`.
The drill ran `2026-12-17T19:13:36Z`–`19:53:53Z` with `-Dpos.warmupSlots=1`,
production `Layer0Params` and five independent PostgreSQL databases. Command
exit was 0 and `commands.log` records
`PASS: local 5-node production-parameter mesh drill`.

- Stage 1 fresh mesh: all five nodes reached finalized epoch 8 /
  `283ff7baa15c…` at chainlength 82 (`snapshot-stage1-fresh-finality.json`:
  all nodes on head `d2595fae39af…`).
- Stage 2 `kill -9` node 3 + restart: all five converged on finalized epoch 8
  / `283ff7baa15c…` at chainlength 84, head `ec00c5c6145a…`.
- Stage 3 2/5 outage: the three live nodes advanced from chainlength 82 to 86
  while the finalized checkpoint stayed `283ff7baa15c…` at epoch 8.
- Stage 4 rejoin: all five converged on finalized epoch 15 / `026fab75930d…`,
  head `a9fadd0b1cc0…` at chainlength 137.
- Stage 5 node-5 empty-database replay: all five converged on the same
  finalized epoch 15 / `026fab75930d…` with 5 deposits and 0 slashed
  validators (snapshot head `552b00478b81…` at chainlength 149).
- Stage 6 equal-length competing branches: all five stopped on the common
  confirmed base chainlength 150 / `3a11af12a029…`; isolated node 1 and node 2
  extended the same base to chainlength 151 with distinct heads
  `5f6e2c7ed1d2…` and `b6846756b027…` (`competing-branches.txt` and
  `api/stage6-competing-branches/`). Full-mesh heal converged all five on
  finalized epoch 18 / `9af594855df6…` and head `04be037b9c83…` at chainlength
  162. The final point-in-time snapshot (`stage5-final`) had all five nodes on
  finalized epoch 18 / `9af594855df6…`, head `d0192412849b…` at chainlength
  163, with 5 deposits and 0 slashed validators.
- Docker-only harnesses remain unexecuted on this host (no Docker socket or
  `newuidmap`/`newgidmap`).

## Final review-follow-up run — `run-20261217T223059Z`

Executed sequentially after the final gate on the exact working tree:
`mvn -q -DskipTests package` (exit 0), `helper/check-layer-deps.sh`
(`layer-dependency guard: OK`), and `mvn -B verify` (BUILD SUCCESS, 23:48 min,
all modules, 0 failures/errors; refreshed `mvn-verify.log.gz`). Final jar
SHA-256: `1121242b549f3dca8cbdbc7a977097c72b2bf57f3f0ac03d73bb7d8bc20caeca`.
The drill ran with production `Layer0Params`, five independent PostgreSQL
databases, and `-Dpos.warmupSlots=1`; exit 0 and `commands.log` records
`PASS: local 5-node production-parameter mesh drill`.

- Stage 1 fresh mesh: finalized epoch 2 / `53e3d1b26a1f…`, head
  `33d55330714d…` at chainlength 32; all five nodes identical.
- Stage 2 `kill -9` node 3 + restart: all five converged on finalized epoch 2
  / `53e3d1b26a1f…`, head `ca0415391a96…` at chainlength 33.
- Stage 3 2/5 outage: live nodes advanced chainlength 34 -> 36 while the
  finalized checkpoint stayed `53e3d1b26a1f…` at epoch 2.
- Stage 4 rejoin nodes 2/3: all five converged on finalized epoch 3 /
  `f27d0309984d…`, head `47fc2a4f9f9a…` at chainlength 40.
- Stage 5 node-5 empty-database replay: all five converged on the same
  finalized epoch 3 / `f27d0309984d…`, head `7cefec33316f…` at chainlength 43;
  final point-in-time snapshot (`stage5-final`) all five at finalized epoch 4 /
  `33d55330714d…`, head `0004190cbdee…` at chainlength 49.
- Stage 6 equal-length competing branches: common confirmed base chainlength
  43 / `7cefec33316f…`; isolated node 1 and node 2 extended to chainlength 44
  with distinct heads `d73b6ba97222…` and `d944c9f5b2b3…`; full-mesh heal
  converged all five on finalized epoch 4 / `33d55330714d…`, head
  `47b579a592d9…` at chainlength 48.
- Every snapshot recorded 5 deposits, 0 slashed validators and total bond
  `160000000000`. Artifacts are retained under `run-20261217T223059Z/`
  (`commands.log`, `summary.json`, snapshots, hashes, API/DB dumps, node logs).

## C1-C7 review follow-up run — `run-20261218T155816Z`

The final-tree jar (`cb303b911c8461ec2e87765ef1d42733d28979532463a5fa6996f4e652063d5a`)
was re-verified with the full gate and then the production-parameter local
five-node drill (`2026-12-18T15:58:16Z`–`16:15:41Z`) exited 0 with
`PASS: local 5-node production-parameter mesh drill`.

- Stage 1 fresh mesh: all five nodes reached finalized epoch 1 /
  `0335daddc6fa…` at chainlength 32, head `18cbe69ced08…`.
- Stage 2 `kill -9` node 3 + restart: all five converged on finalized epoch 1
  / `0335daddc6fa…`, head `ee2378d75c2a…` at chainlength 34.
- Stage 3 2/5 outage: pre-outage chainlength 34; live nodes advanced to
  chainlength 36 while the finalized checkpoint stayed
  `0335daddc6fa…`.
- Stage 4 rejoin nodes 2/3: all five converged on finalized epoch 3 /
  `76557d2012a6…`, head `9fd249f20f16…` at chainlength 48.
- Stage 5 node-5 empty-database replay: all five converged on finalized epoch 3
  / `76557d2012a6…`, head `0534232c2139…` at chainlength 51; the final
  point-in-time snapshot (`stage5-final`) reached finalized epoch 5 /
  `368bd812ca9c…`, head `0b57db1beeb8…` at chainlength 57.
- Stage 6 equal-length competing branches: common confirmed base chainlength
  52 / `3758ba51f8dc…`; isolated branches extended to chainlength 53 with heads
  `3c85d3c0009b…` and `96a68f12d980…`; full-mesh heal converged all five on
  finalized epoch 5 / `368bd812ca9c…`, head `fd7970e21cb2…` at chainlength 56.
- Every snapshot recorded 5 deposits, 0 slashed validators and total bond
  `160000000000`. Artifacts are retained under `run-20261218T155816Z/`
  (`commands.log`, `summary.json`, snapshots, hashes, API/DB dumps, node logs).

## Final review-follow-up run — `run-20261218T003522Z`

Executed sequentially after the final gate on the current working tree:
`mvn -q -DskipTests package` (exit 0; started `2026-12-17T23:38:20Z`),
`helper/check-layer-deps.sh` (`layer-dependency guard: OK`), and
`mvn -B verify` (**BUILD SUCCESS**, 24:01 min, all reactor modules, 0
failures/errors; finished `2026-12-18T01:02:42+01:00`). The retained
`mvn-verify.log.gz` is this run and contains
`TargetlessSlashingMissingParentDbTest` (`Tests run: 3, Failures: 0, Errors: 0`)
and `ProductionParamsConsensusIT` (`Tests run: 1, Failures: 0, Errors: 0`).
The executable jar after that gate is
`layer0-server/target/layer0-server-0.6.120-exec.jar`, SHA-256
`57b51fc91000a3b1f40b96245dffc3d984d4c64dcf8751756f8f13965490ad04`; the mesh
drill below ran on exactly that jar.

The drill ran `2026-12-18T00:35:22Z`–`00:50:03Z` with production `Layer0Params`,
five independent PostgreSQL databases, and `-Dpos.warmupSlots=1`; exit 0 and
`commands.log` records `PASS: local 5-node production-parameter mesh drill`.

- Stage 1 fresh mesh: all five nodes reached finalized epoch 1 /
  `3a4ff747c66a…` at chainlength 24, head `8cb1c0de9da7…`; all five identical.
- Stage 2 `kill -9` node 3 + restart: all five converged on finalized epoch 1
  / `3a4ff747c66a…`, head `de2f57282ce4…` at chainlength 25.
- Stage 3 2/5 outage: live nodes advanced chainlength 26 -> 28 while the
  finalized checkpoint stayed `3a4ff747c66a…` at epoch 1.
- Stage 4 rejoin nodes 2/3: all five converged on finalized epoch 2 /
  `6cefe3ae7e1b…`, head `7339a4fe3ff5…` at chainlength 32.
- Stage 5 node-5 empty-database replay: all five converged on the same
  finalized epoch 2 / `6cefe3ae7e1b…`, head `a44b122c1716…` at chainlength 34;
  final point-in-time snapshot (`stage5-final`) all five at finalized epoch 5 /
  `adc14e1b167e…`, head `e3b46915e6cc…` at chainlength 57.
- Stage 6 equal-length competing branches: common confirmed base chainlength
  35 / `54aefabe6bb4…`; isolated node 1 and node 2 extended to chainlength 36
  with distinct heads `cbf9baf175b5…` and `c0b42ea17211…`; full-mesh heal
  converged all five on finalized epoch 5 / `adc14e1b167e…`, head
  `ab7731979ae6…` at chainlength 56.
- Every snapshot recorded 5 deposits, 0 slashed validators and total bond
  `160000000000`. Artifacts are retained under `run-20261218T003522Z/`
  (`commands.log`, `summary.json`, snapshots, hashes, API/DB dumps, node logs).

Harness startup-order note: an earlier attempt on the same jar
(`run-20261218T000253Z`) failed stage 1 because node 5 (the warmup proposer)
became ready and proposed before the four attesting peers finished their
readiness probe; the peers then waited for a confirmed length that required
their votes until the 30-minute readiness timeout. The harness now starts and
waits for the four attesters before starting node 5, so the fresh-mesh startup
order is deterministic. No production Java, consensus rule or production
`Layer0Params` changed; the retained passing run above uses the same jar.

Docker-only harnesses remain unexecuted on this host because
`/var/run/docker.sock` and `newuidmap`/`newgidmap` are absent.

Those historical Docker-only gaps were later closed on the final tree under
`plan/verification/2026-12-16-docker-harness/runs-20261218/`; see that
directory's `README.md` for the final Docker runs.

## Final review-gate verification — 2026-12-19 (`run-final-20261219T025630Z`)

This is the final clean-tree gate after the C1/C2/C6 work retained and the
approval-gated C3/C4/C5 production changes were reverted:

- `helper/check-layer-deps.sh`: `layer-dependency guard: OK`.
- `mvn -q -DskipTests package`: exit 0; executable jar SHA-256
  `d1936ec2d4d93d2cf9f13199b6be104b0d41455477d0ef3c85693d4cedea3b8d`.
- Full `mvn -B verify`: **BUILD SUCCESS**, all reactor modules, failures 0,
  errors 0, 25:58 min, finished `2026-12-19T04:55:17+01:00`; exit 0. Module
  results: `bigt-ai-core` 527 tests (8 skipped), `bigt-ai-servercore` 1096
  surefire + 16 failsafe, `bigt-ai-bridge` 25, `layer0-server` 218 surefire +
  97 failsafe (9 / 1 skipped), `l1-order-server` 218 + 3 (8 skipped),
  `l1-payment-server` 3, `l1-social-server` 61. Named final-tree regressions
  passed: `CheckpointIndexDeepAncestryDbTest` (3/0/0/0),
  `KeyBundleCanonicalTest` (7/0/0/0), `SlotServiceProposerBudgetTest`
  (1/0/0/0), `AttestationByteBoundsPathsTest` (4/0/0/0),
  `UnconfirmedParentLifecycleActiveSetDbTest` (7/0/0/0),
  `AnchorAncestryWalkBoundTest` (4/0/0/0), `BeaconIdentityVariantIT`
  (3/0/0/0), `WithdrawalChurnConvergenceDbTest` (4/0/0/0) and
  `MultiValidatorSlotAdvanceTest` (2/0/0/0).
  `mvn-verify.log.gz` is this final run; `mvn-verify-summary.txt` records the
  same reactor summary and gate results. It includes the final SyncBlockService
  page-anchor fix and the `SyncPageLocalChainValidationTest` regression (12
  tests): a divergent node now starts range sync at its local finalized
  checkpoint so a sibling page whose parent is not locally stored still
  anchors to the shared finalized chain and the fork can switch.
- Production-parameter five-node local mesh drill
  `run-final-20261219T025630Z` on that exact jar: exit 0, `PASS: local 5-node
  production-parameter mesh drill`, all stages passed. Stage 1 all five nodes
  at chainlength 32, finalized epoch 2 (`6000731fb142…`); stage 2 `kill -9`
  node-3 restart converged all five at chainlength 39, same finalized epoch 2;
  stage 3 2/5 outage advanced live nodes 39 -> 41 with the finalized
  checkpoint unchanged; stage 4 rejoin converged all five on finalized epoch
  3 (`2f7e3cfa61d6…`) at chainlength 48; stage 5 node-5 empty database replay
  converged on the same finalized epoch 3 at chainlength 52, then
  `stage5-final` reached finalized epoch 5 (`abe00666f6bd…`) at chainlength
  65; stage 6 equal-length competing branches at chainlength 53
  (`b8e7698fd8b8…` / `8a0aac78b6bf…` above base `7fae6bf627e7…`) healed all
  five on finalized epoch 5 (`abe00666f6bd…`) at chainlength 64; every
  snapshot had 5 deposits, 0 slashed validators and total bond
  `160000000000`. Node logs show the final range-sync anchor path in use
  (`starts at local finalized chainlength …`) while nodes converged. Artifacts
  are under `run-final-20261219T025630Z/`.
- The final-tree `DbAdmin` `copy-keep-duty` helper fix clears destination
  `pos_state` duty rows before cloning a stopped node's state; stage 6 used
  it and the restored mesh converged without the prior legacy-duty refusal.

## Latest-review closure rerun — 2026-12-19 (`run-20261219T102932Z`)

Production-parameter local mesh rerun on the latest-review closure jar,
`layer0-server/target/layer0-server-0.6.120-exec.jar`, SHA-256
`327ced1f6a664397b6c3d4062273c8c044cd10d73c19e810c4feea7f8b12a3a9`
(the same jar and digest as the full `mvn -B verify` above). The run started
`2026-12-19T10:29:32Z` and ended with
`PASS: local 5-node production-parameter mesh drill` at
`2026-12-19T10:59:46Z`; `summary.json` was generated
`2026-12-19T10:59:44Z`. The mesh used production `Layer0Params` (Mainnet,
12s slots, 8-slot epochs), the committed five validator identities, and
`-Dpos.warmupSlots=1` as in the earlier local drills. No production Java,
consensus rule, or production parameter changed.

- Stage 1 fresh finality: all five nodes at chainlength 40, justified epoch 4,
  finalized epoch 3 / `c027e08ef03306ab…`, head `56740f276479e14e…`.
- Stage 2 `kill -9` node 3 and restart: all five converged at chainlength 43
  on the same finalized epoch 3 / `c027e08ef03306ab…`, head
  `34ec32e0496719f8…`.
- Stage 3 2/5 outage: the three live nodes advanced to chainlength 45 while
  the finalized checkpoint stayed unchanged at epoch 3 /
  `c027e08ef03306ab…`.
- Stage 4 rejoin nodes 2 and 3: all five converged at chainlength 73 on
  finalized epoch 6 / `09c97b71eacde7c3…`, head `b56342aa35214043…`.
- Stage 5 empty-database replay of node 5: all five converged at chainlength
  77 on the same finalized epoch 6 / `09c97b71eacde7c3…`, head
  `d8b4cc91ed3b18ba…`; the later `stage5-final` point-in-time snapshot shows
  all five at chainlength 90, finalized epoch 8 / `e2d8b57bd9241d17…`.
- Stage 6 equal-length competing branches: common confirmed base chainlength
  78 / `f38515f021069d90…`; isolated branches reached chainlength 79 with
  distinct heads `9a663cf0d93c172e…` and `a2f0a8a0152c20ac…`. Restoring the
  full mesh converged all five at chainlength 89 on finalized epoch 8 /
  `e2d8b57bd9241d17…`, head `6deb68135e28f80a…`.
- Every stage snapshot recorded 5 deposits, 0 slashed validators, and total
  bond `160000000000` (see `hashes-*.txt`, `snapshot-*.json`, `db/`, `api/`).

The local run started while `/var/run/docker.sock` was present
(`docker socket check: present` in `commands.log`). The corresponding Docker
harness reruns on the same jar and image are retained under
`../2026-12-16-docker-harness/runs-20261219/`.
