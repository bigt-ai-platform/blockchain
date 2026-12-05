# TODO

Remaining gaps after layered architecture implementation (see LAYERING-PLAN.md, now removed).

## P0 - Boundary-sibling finality wedge (2026-09-30) — fixed, deployed, verified

Status: **resolved**. Fix shipped as `l1-order-server:0.6.52` and rolled onto
all five ordermatch nodes; finality resumed and the mesh reconverged (see the
verified deploy note below).

Two beacons raced at an epoch boundary (same parent, same chainlength, different
hash). Every node confirmed one sibling (`72758436…`, cl 10960) but one node had
cached the other (`36fdb5c5…`) as checkpoint epoch 1370, justified it from still-
readable historical votes and finalized it. Because the finalized anchor was on
no one's confirmed chain, every later reorg was refused ("Reorg refused: new
chain does not descend from finalized checkpoint epoch 1370"), all justification
was blocked by the same anchor, branches fragmented, and `targetCheckpoint`
votes never reached 2/3. Finality froze at epoch 1370 and lag grew past 128 on
all five nodes. There is no self-heal: the inactivity leak only penalizes
validators absent from an epoch's voter set, and all five attest every slot.

Root cause: a cached checkpoint was never re-validated against the confirmed
chain, and the anchor lookups accepted a checkpoint whose `txreward` row merely
existed (a lost sibling keeps a row) rather than one that was **confirmed**.

Fix ([CasperService.java](bigt-ai-servercore/src/main/java/net/bigtai/server/service/CasperService.java)):

- [x] `repairStaleCheckpoint` re-roots a cached checkpoint whose block is not
      confirmed onto the chain-derived epoch boundary, keeping its
      justified/finalized flags (the siblings share parent and chainlength, so
      this is an identity correction, not a new finality claim). Run from
      `ensureCheckpoint`, from `restoreState` (heals on deploy/restart, before
      the weak-subjectivity check), and from the reorg sweeps in
      [BlockStoreService.java](bigt-ai-servercore/src/main/java/net/bigtai/store/BlockStoreService.java).
- [x] `getJustifiedCheckpoint(store)` / `getLastFinalizedCheckpoint(store)` and
      the fork-choice guards now require `getRewardConfirmed`, not row presence.
- [x] `finalizeCheckpoint` refuses to justify/finalize a target that is not on
      the confirmed chain (gated on on-chain attestation mode); its justified
      source is store-aware in that mode. `ValidatorDutyService` publishes a
      store-aware source too.
- [x] Regression tests in
      [StaleCheckpointRepairTest.java](bigt-ai-servercore/src/test/java/net/bigtai/server/service/StaleCheckpointRepairTest.java)
      (re-root, anchor filtering, finalize refusal); each fails with the fix
      disabled. `PoSTest`, the servercore suite and the L0 reorg/finality ITs
      pass.
- [x] Roll the ordermatch nodes onto a build containing this fix and confirm
      finality resumes. Deployed 2026-09-30 as `l1-order-server:0.6.52`
      (commit `854ee2e41`, tag `v0.6.52`) via `helper/prod/upgrade.sh order` with
      the genesis5 5-node topology. On restart each node re-rooted the stale
      cached checkpoint 1370 from `36fdb5c5…` to the confirmed boundary
      `7275843640dc…`; once all five were on 0.6.52 the finalized root agreed,
      `FINALITY RECONCILE` churn stopped, `Reorg refused` dropped to zero, and
      finality advanced from the frozen cl 10960 (epoch 1370) to cl 11352
      (epoch 1419) and continued epoch-by-epoch with lag 8-16 (well under the
      128 gate) and an identical finalized root on every node.

Deploy note: `upgrade.sh`'s per-node init-sync gate (600 s) is too short for a
node that must replay a large `FINALITY RECONCILE` adoption (eu2, eu4): the
container comes back healthy and catches up, but `up-one` reports "getChainNumber
never answered" and `upgrade.sh` aborts that run. Re-running `upgrade.sh order`
is safe (already-upgraded nodes are skipped by image digest) and finishes the
roll. Consider raising that gate or treating a still-healthy container as a
retryable condition.

## P0 - One confirmed beacon per chainlength (2026-10-01) — fixed, tests green

Status: **code fix implemented; unit + integration tests green**.

The `head hash mismatch at cl=N` symptom: two beacons at the same reward HEIGHT
but different slots. A proposer builds on the confirmed tip it last saw before
the previous slot's beacon has solidified, so two adjacent-slot beacons carry
the same `prevRewardHash` and therefore the same `chainlength`. The existing
one-beacon-per-slot gate (`ServiceVerifyReward.sameSlotGateEntry`) keys on
`SlotData.slot`, so it cannot see them; each node confirmed whichever sibling it
received first via the extend-head fast path, and two nodes reported different
confirmed heads at that height until the 15 s reconcile sweep converged them.

Fix ([ServiceVerifyReward.java](bigt-ai-servercore/src/main/java/net/bigtai/server/service/base/ServiceVerifyReward.java)):
a `pos_state` `chainlen/cl_<chainlength>` marker mirrors the slot gate — first
confirmed beacon wins, the higher hash supersedes a confirmed lower-hash marker
in-batch, and the lower-hash sibling is refused (fork-choice quarantine). A
stale/unconfirmed marker (after a reorg rewind) reopens the height. The marker
is recorded only after the beacon confirms; markers below the finalized floor
are pruned in [SlotService.java](bigt-ai-servercore/src/main/java/net/bigtai/server/service/SlotService.java)
`prunePosState`. The same-slot pre-unwind deferral in `handleNewBestChain` is
mirrored so a reorg that would collide with a marker outside the unwind set is
deferred rather than throwing mid-reconnect.

Scope of the guarantee (2026-10-01, ORDER cl=19650): the monitor sampled the
race window — one node's API head was `7f247bc4e59b` (the **higher** sibling),
the other two `6b5bafda84cb` (the lower), with siblings also at 19651/19653;
every DB converged on `6b5bafda84cb` within ~1 min, no `CONFIRMED FORK`, no
`sameChainlength is failed` line. The tie-break did not choose the winner
because it only arbitrates *concurrent confirms on one node*: where the lower
sibling confirmed first, the higher never won GHOST on that node so it never
superseded; on the node that had the higher sibling as tip, the follow-up
reorg unconfirmed it (`oldHashes.contains(marker)` → stale → height reopened)
and fork choice recorded the lower sibling. So the gate enforces **at most one
CONFIRMED row per height**; across a reorg the winner is GHOST's, not the
hash comparison. `bigtai/check/checkchains.sh` therefore debounces
`head hash mismatch at cl=N` over `HEAD_RECHECK_S` (60 s) before FAILing and
report a converged race as a warning; `helper/prod/forkcheck.sh` (the L0
shared-chainlength check) got the same treatment.

Tests: `SameChainlengthGateTest` (decision table, antisymmetry) and
`ParallelBranchReconcileTest.lowerHashSameChainlengthSiblingIsRefused` (a real
cl-5 sibling is refused and the canonical marker is unchanged). Regression
suites green: servercore 117, layer0 fork/finality 116.

## P0 - Close the simulation gap exposed by the 2026-09-20 finality incident

Status: **open**. The production incident is understood well enough to fix the
test oracle, but the L0 alerts still need raw-response and log triage before they
can be assigned the same root cause.

### Incident review

The ordermatch alerts are one failure, not four independent warnings:

- `ordereu1` and `ordereu2` advanced to cl 37818/37824 while `ordereu3` stayed
  near cl 37339. The resulting spread was 485 blocks.
- All nodes still advertised finalized cl 37336, so the two advancing nodes had
  finality lags of 482 and 488 blocks.
- `ordereu3` stopped confirming new blocks and emitted 79 errors in one hour.
- The last common confirmed block was cl 37339. At cl 37340, `ordereu3` had a
  different confirmed hash. It received the canonical branch as unconfirmed
  data but repeatedly failed to unwind its local branch and reconnect it.

The detailed evidence is in [bug.md](bug.md) and the recovery procedure is in
[helper/prod/resync-order-node.md](helper/prod/resync-order-node.md). The known
runtime defect was an unsolid canonical beacon being treated as permanently
invalid during reward-chain reconnect. The current source makes missing or not
yet solid dependencies retryable in
[ServiceVerifyReward.java](bigt-ai-servercore/src/main/java/net/bigtai/server/service/base/ServiceVerifyReward.java).
That fix must be in the deployed image; source tests being green do not prove
that a running container contains it.

The L0 optimistic-finality warnings need separate investigation. In the current
endpoint implementation, positive `headVoteWeight=96000000` and
`totalStake=96000000` mathematically require `supermajority=true`. A report of
`no supermajority (96000000/96000000)` is internally inconsistent. Possible
causes are an old container image, a monitor JSON/boolean parsing defect, or
values sampled from different requests. Do not infer an L0 consensus failure
from that line until the raw JSON and image digest are captured. The 1/9/17 L0
log errors also need their actual messages; counts alone are not a diagnosis.

### Why the current tests can pass this failure

| Test surface                             | What it currently checks                                                            | Why this incident escapes                                                                                                                                                                                                                                                                                |
| ---------------------------------------- | ----------------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `testnodes.sh finality`                  | The **best** finalized length among all nodes reaches a fixed absolute number.      | One healthy or stale node is enough. It does not require every node to advance. The post-join target `40` may already have been exceeded before the join, so it can return immediately without proving recovered finality.                                                                               |
| `testnodes.sh verify`                    | Reachable nodes have enough validators and all non-empty finalized roots are equal. | It silently lowers the expected node count to the reachable count, skips nodes with no finalized root, accepts zero roots, and does not check chain spread or progress. During this incident all APIs were reachable and all nodes shared the same **stale** finalized root, so verification could pass. |
| `testnodes.sh status`                    | Prints chain/finality/head snapshots.                                               | A divergence banner is informational and the command exits successfully. It also compares current tip hashes without first aligning nodes to a common chainlength.                                                                                                                                       |
| `testnodes.sh transfer`                  | One transfer becomes visible before the leave/join phase.                           | It is not a continuous liveness probe and does not run while the fork/reconnect race is exercised.                                                                                                                                                                                                       |
| `testnodes.sh forkrate` and `meshmon.sh` | Print/store diagnostic snapshots.                                                   | Neither is a required gate in `testnodes.sh all`; `meshmon.sh` never exits on a breach. Logs are collected but not judged.                                                                                                                                                                               |
| `FullAttackSuite` V8                     | One spread snapshot and 30 seconds of chain advancement on one selected node.       | It has no per-node finality-delta assertion and is too short to expose an asynchronous reconnect loop that develops later.                                                                                                                                                                               |
| `MeshLoad` V46                           | Implemented code samples chainlength spread and minimum-head movement.              | No normal soak script invokes V46. Its advertised finality-lag, RSS, row-count, and pool-wait checks are not implemented in V46. The recorded run is 45 minutes while the 72-hour run remains open.                                                                                                      |
| `helper/prod/validators/soak.sh`         | One authoritative load/attack driver (`load` / `attack` / `3d` / `3d-reuse`); old wrappers delegate. | Fixed: `set -euo pipefail`, every wave/attack/V46 verdict aggregated, non-zero exit on any FAIL, 30s strict health sampler with two-consecutive abort, canonical-hash agreement at a common chainlength, per-node finalized-epoch/chainlength regression and stall gate. V46 runs as the endurance lane with progress/lag/common-hash/error oracles. Still open: RSS/row-count/pool-wait oracles (not exposed remotely) and the CI/nightly lanes. |
| Maven CI                                 | Runs one-process unit/integration tests.                                            | `.github/workflows/maven.yml` uses `-DskipTests`; `integration-test.yml` does not run for the `ordermatch` branch and its Spring tests do not create three independent processes/databases/transports.                                                                                                   |

The environment also lacks production parity. `testnodes.sh` hardcodes an L0
chain on one host with a fresh local Kafka broker and fresh databases. The
incident happened on the long-lived ordermatch L1 at cl 37340, across two
hosts, with two nodes co-located on an overloaded host, retained Kafka state,
independent databases, and real network delay. The shared `servercore` code is
the same, but the timing and state needed to trigger the race are not.

### P0 - Recover and establish facts

- [x] Confirm `ordereu1` and `ordereu2` have the same confirmed hash at a
      chainlength above the last common point before modifying `ordereu3`.
      (Done 2026-09-20: agreed at 37370 `172ca19b…`, converged at 38153 `d4d6eb25…`.)
- [x] Build and deploy an immutable image containing `0e038c9f5` (retry unsolid
      reorg winners) and `8986cc763` (fork-choice quarantine). Record the image
      digest and Git commit in the incident notes.
      (Done 2026-09-20 for order: `l1-order-server:0.6.18` from source at
      `0e038c9f5`+test-gates, mesh converged. L0 `layer0-server:0.6.18` rolled
      to eu1/eu2/eu3 with duties on (keys from `helper/prod/validators/node-{0,1,2}/validator.env`);
      3/3 attestations, justified=finalized advancing.)
- [x] Use `prod-order.sh resync ordereu3`; do not reset the whole chain or purge
      Kafka. Verify that cl and finalized cl advance on **all three** nodes for at
      least three epochs and that hashes agree at a common chainlength.
      (Superseded 2026-09-20: eu3 healed without resync — quarantine retries on
      0.6.17/0.6.18 caught it from 37339 to the converged head; resync path kept
      for next time.)
- [x] Capture the 79 ordermatch and 1/9/17 L0 error messages with timestamps,
      image digests, CPU, DB-pool state, and the raw health endpoint responses.
      (Done 2026-09-20: eu3 quarantine-loop sample + raw L0 optimistic-finality
      JSON for eu1/eu2 + image digests; DB-pool internals still unexposed — see P2.)
- [x] Query raw `getOptimisticFinality` JSON on each L0 node. If it says
      `supermajority=true`, fix the external monitor. If it says `false` with equal
      positive weights, first verify the running binary and then add server-side
      invariant logging.
      (Done 2026-09-20: eu1/eu2 both report consistent `supermajority=true`
      (96M/96M, finalized 6420) — the earlier `false` line was monitor-side
      sampling, not a consensus failure. eu3 was down; re-check after restart.)
- [ ] Remove validator co-location as a recurring trigger: give `ordereu3`
      dedicated CPU/DB capacity or enforce resource reservations and alert before
      the host reaches saturation.

### P0 - Make `testnodes.sh` fail closed (implemented 2026-09-20, stub-harness 18/18 in `/tmp/tntest`)

- [x] Replace `wait_finality MIN` with a relative, all-node gate (`relfinality`). Snapshot each
      node's finalized length, then require every expected node to advance by at
      least one checkpoint within three epochs. Keep an explicit absolute-target
      mode only for bootstrap.
- [x] Make `verify` require exactly `EXPECTED` reachable nodes. Intentional
      outages must be declared with an explicit node list; never reduce the
      expected count from observations.
- [x] Fail if any expected node has an empty/invalid finalized root, if no root
      is collected, or if finalized lengths regress.
- [x] Add chain spread and common-height hash agreement to `verify`. Compare
      hashes at `min(chainLength)`, not unaligned current tips.
- [x] Add a bounded progress window that requires **each node's** chainlength to
      increase. A healthy majority must not hide one wedged process.
- [x] Enforce both per-node finality lag and mesh spread. Use the production
      alert limits as the outer bound (`lag <= 128`, `spread <= 32`) and a tighter
      test bound where deterministic.
- [x] Query `getOptimisticFinality` on every sample and independently recompute
      `3 * headVoteWeight >= 2 * totalStake`. Report inconsistent telemetry
      separately from a genuine lack of votes.
- [x] Snapshot container logs before each phase and fail on new unexpected
      `ERROR`, reconnect loops, `checkSolidity is failed`, `backward reorg
refused`, connection-leak warnings, or repeated quarantine of one hash.
- [x] Turn `forkrate` into an asserting mode and call it from `all` before and
      after leave/join. Keep the current printable mode for diagnosis.
- [x] Run a post-join transfer plus relative chain/finality progress checks;
      the existing pre-leave transfer is insufficient.

### P1 - Add a deterministic regression for this reorg

- [x] Extend the Java integration test beyond
      [ServiceVerifyRewardRetryableTest.java](bigt-ai-servercore/src/test/java/net/bigtai/server/service/base/ServiceVerifyRewardRetryableTest.java).
      The existing test checks only state classification. Build two reward branches
      and drive the real `handleNewBestChain` path with a winning beacon whose
      dependency is present but not yet solid.
      (Done 2026-09-20: `UnsolidWinnerRetryIT` 2/2 green; also fixed a real gap
      found while writing it — retryable winners were still handed to quarantine.)
- [x] On the first reconnect attempt, assert the outcome is retryable, the
      winner is not quarantined, the old confirmed head is not collapsed, and all
      stores/connections are released.
      (Done in `UnsolidWinnerRetryIT.missingDependencyDefersBeforeUnwind`.)
- [x] Solidify the dependency, retry, and assert the node adopts the winning
      branch, the losing sibling is not selected forever, and finality can advance.
      (Done in `UnsolidWinnerRetryIT.solidifiedWinnerAdoptsBranch`.)
- [x] Add a test-only synchronization hook at the solidity/reconnect boundary.
      Do not rely on random sleeps to reproduce the race.
      (Done: `ServiceVerifyReward.setReconnectHook`, null by default, prod-safe.)
- [x] Add a three-process `MeshChaos` scenario: isolate node 2 just after a
      common finalized point, let it confirm a sibling, let nodes 0/1 advance the
      canonical branch, deliver the canonical dependency out of order, heal the
      network, and require convergence plus a finality delta on every node.
      (Done: V71 in `MeshChaos.java`, compiles; needs a live mesh to execute.)
- [ ] Run the scenario once against `0.6.17` as a negative control (the health
      oracle must detect the wedge), then against the fixed image (the node must
      recover without a DB wipe).

### P1 - Exercise the production shape

- [x] Add an ordermatch mode to the mesh harness (`SERVER_CHAIN=ordermatch`,
      order store domain, `l1-order-server` image and production schedulers). The
      L0-only harness is not sufficient for an L1 release.
      (Done 2026-09-20: `CHAIN=ordermatch` in `testnodes.sh`; Kafka topics,
      store domain and default image follow the lane; `orderhealth` gates the
      chart/reads paths (ticker NPE regression) in `all`. Needs a live mesh run.
      Full match-flow E2E (BUY/SELL fill + payout) still needs a second-token
      fixture — see the L1 token fixtures item.)
- [x] Provide two required lanes: independent PostgreSQL per node for consensus
      isolation, and a co-location stress lane matching `ordereu1`/`ordereu3` on
      one PostgreSQL host.
      (Done 2026-09-20: `PER_NODE_PG=1` + `PGSET="0,1,0"`; validated in harness.)
- [x] Add deterministic latency, jitter, packet loss, reorder, process pause,
      and CPU-pressure controls. Record the fault schedule in the test artifact.
      (Done 2026-09-20: `fault pause|cpu|partition|loss|heal`, `fault-run` with
      `fault-schedule.log` artifact; `delay` refuses without a dedicated
      NET_IFACE since host-network has no per-node iface — documented, not silent.)
- [x] Add restart-from-long-lived-state and retained-Kafka-offset cases instead
      of always wiping databases/topics at startup.
      (Done 2026-09-20: `NO_WIPE=1` keeps DBs/keys/genesis/offsets.)
- [x] Build the test image from the checked-out SHA and verify its digest before
      starting nodes; never let `latest` make source and runtime differ silently.
      (Done 2026-09-20: `IMAGE_BUILD=1`, `image.digest` record, `digestcheck` in
      `all`; `:latest` needs explicit opt-in.)

### P1 - Make soak and CI results authoritative

- [x] Invoke V46 from the consolidated soak as its endurance lane. Implemented
      there: per-node chain progress, finality delta/lag, common-height hash and
      error rate. Still open (no remote node API exposes them): RSS slope,
      `pos_state`/orphan row counts and DB pool wait/leak count.
- [x] Consolidate the soak scripts into one driver (`soak.sh` modes `load` /
      `attack` / `3d` / `3d-reuse`; the old wrappers delegate). It uses
      `set -euo pipefail`, aggregates every attack/load/V46 verdict, terminates
      the monitor cleanly, and returns non-zero if any of them or the final
      health gate fails.
- [x] Replace hourly tip-hash sampling with a 30-second strict health sampler
      that requires two consecutive bad samples before aborting, and asserts
      per-node chainlength/finalized-epoch monotonicity, a stall bound, and
      canonical-hash agreement at a COMMON chainlength (V46 uses the same).
- [ ] Add a short deterministic reorg smoke lane to pull requests, a 6-hour
      ordermatch lane nightly, and the full 72-hour lane before release. Upload
      logs, health TSV, image digest, and fault schedule even on failure.
- [ ] Run tests on the `ordermatch` branch. Remove the test-skipping release
      path or make publishing depend on the integration and mesh jobs.

### P2 - Improve runtime detection and containment

- [ ] Expose one versioned health payload containing chainlength, finalized
      length/root, justified epoch, vote weight/total, last successful connect,
      last proposal/attestation, sync queue age, quarantine count/reason, reconnect
      failure count, and build commit. Sample it atomically.
- [ ] Alert first on the causal condition (one node has stopped advancing or is
      retrying one reorg hash), then on consequences (spread and finality lag).
- [ ] Bound reconnect retries with backoff and emit a single structured event
      per block/reason instead of an unbounded error loop.
- [ ] Finish the quarantine fallback: prove it cannot repeatedly select an
      unconnectable sibling and can repair the confirmed tip above finality.
- [ ] Add a connection-pool regression around failed/deferred reconnects and
      verify active connections return to baseline after every attempt.

### Acceptance gates

- [ ] A fixture with cl `37818,37824,37339` and finalized cl `37336,37336,37336`
      fails the local health command within two samples, despite equal finalized
      roots and responsive APIs.
- [ ] A missing node, missing finalized root, unchanged post-join finality, or
      zero collected roots can never produce `verify OK`.
- [ ] A raw optimistic-finality fixture with `96000000/96000000` and
      `supermajority=false` is classified as inconsistent telemetry; the equivalent
      `true` fixture passes.
- [ ] The deterministic old-image control reproduces the wedge and the fixed
      image converges repeatedly without resync or DB deletion.
- [ ] During the fixed-image chaos and soak lanes, every node advances,
      `spread <= 32`, `lag <= 128`, finalized roots agree, no reconnect error loop
      occurs, and DB connections/RSS return to baseline after healing.
- [ ] Release artifacts identify the exact source SHA and container digest that
      passed the ordermatch mesh gate.

## P1 — L1 token fixtures use gated native mint instead of bridged tokens

The `signToken` endpoint on L1 is gated to reject `BLOCKTYPE_TOKEN_CREATION`, but L1 tests still create tokens locally via a gated path for setup. L1 tokens should only arrive via peg-in from L0 (bridge/wrapped tokens). Requires multi-node L0+L1 test infrastructure.

## Phase 4 — M-of-N vault multisig — DONE

Peg-out releases locked L0 UTXOs from a vault. Implemented as an M-of-N P2SH vault: `vaultPubKeyHexList` (N keys) + `vaultM` (threshold) + `vaultPriKeyHexList` (the M private keys a node holds); legacy single-key mode remains when the list is empty. The peg-in binds to the vault script program (P2PKH or P2SH), and the release carries M ordered signatures + the redeem script, which passes L0 CROSSTANGLE consensus. Follow-up: true distributed M-of-N signing ceremony across N nodes (currently one node holds all M keys).

## Phase 4 — General contract model

Partially done: a `ContractExecutorRegistry` + `ContractEngineRegistrar` dispatch by contract classname (default native `ContractEngine` + `EVMContractEngine`). The native engine still hardcodes only the `LotteryContract` path (`// TODO run others`) — generalize it so arbitrary native contract types can be registered/executed on `l1-contract-server`.

## Phase 4 — Anchor liveness fallback

If the L1 milestone node stops posting anchors to L0, peg-out stalls. No degraded mode detects the gap, suspends peg-out, and auto-recovers when anchors resume.

## Phase 4 — Light-client sync

An L1 light node should sync by downloading only L0 anchors and verifying SPV proofs, without replaying full L1 history. `MerkleProof` exists but the sync path doesn't.

## Phase 4 — Observability

Per-chain metrics (sync health, anchor latency, consensus state) and seed discovery by `chainId`. Implementation plan drafted (JSON metrics endpoints + `AnchorRecord` timestamps + chainId in peer seed discovery); `spring-boot-starter-actuator` is already a dependency but no metrics endpoints exist yet.
