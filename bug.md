# BUG: L0 chain forks ~50% of beacons (non-chain `BLOCKTYPE_BEACON` / `depth=-1`)

Status: **open** — investigated, partial fixes attempted and reverted from production.
Affects: `layer0-server` (PoS L0), image `ghcr.io/bigt-ai-platform/layer0-server:0.6.6`.
Branch with attempted fixes: `fix/pos-reward-head` (PR #1) — **not safe to merge as-is**.

---

## 1. Symptom

The block explorer `https://cc.bigtangle.org/public/blocks.jsf` lists many
`BLOCKTYPE_BEACON` rows with `Depth = -1` (non-chain). Measured on the live mesh:

- Canonical chain advances **~1 block per ~2.5 slots** (slots are 12 s → 5 slots/min,
  but only ~2.3 canonical blocks/min).
- `txreward` has ~10–25 % extra rows (siblings at the same `chainlength`).
- `blocks` table: roughly **half of all beacons are non-chain** (`chainlength = -1`).
- Example (eu2, one window): `chainlength` sequence by slot —
  `17186@809/810`, `17187@811/812/813`, `17188@814/815` — i.e. siblings at every height.

The chain still finalizes, but the canonical chain advances at confirmation speed,
not at slot speed, and the explorer is dominated by forked beacons.

## 2. Environment

- 3 L0 validators, all running the same image:
  - `eu1` = s1001.bigt.ai (`l0-server`, api :8082)
  - `eu2` = s2001.bigt.ai (`l0-server`, api :8082)
  - `eu3` = s2001.bigt.ai (`l0-server-1`, api :8083)
- Deployed with `helper/prod/prod.sh up`; shared Kafka transport; full-mesh
  requester/gossip/`pos.gossipPeers`.
- Equal stake: 3 validators × `999999000` (`stake_deposits`, none slashed).
- Slots: `pos.slotIntervalMs=12000` (default). `slotsPerEpoch=8`.
- Weak-subjectivity checkpoint pinned: `POS_WEAKSUBJECTIVITYCHECKPOINT=268:462d5f4b…`.

## 3. Key evidence

### 3.1 `pos_state` is missing the PoS selection state

On the live node the `pos_state` services are only:

```
attestation | 53217
casper      |    19   (keys: src_<pubkey>, tgt_<pubkey>, vote_<pubkey>)
duty        |     2
fee         |     1
pos         | 27289   (keys: slotsight_<slot>, wall-clock slot ~21.3M)
slash       |     3
```

**There are no `randao` (`mixfinal_*`) and no `posvalidators` (`validators_*`) rows,
and no `casper` `ckpt_*` checkpoints.** Those are the inputs to proposer selection
(`SlotService.selectProposer` → `getSelectionMix` + `selectionValidators`).

### 3.2 Proposer schedule is skewed

With equal stake, over a 13-slot window `eu1` proposed **8** slots, `eu2` 2, `eu3` 2.
`SlotService.proposeBeaconBlock` logs the elected index: eu1=1, eu2=2, eu3=0
(fixed per node), so index 1 is being elected far more than 1/3.

### 3.3 `confirmDo` is never called

- `UpdateChainService` (the `pos-chain-driver`) calls `blockGraph.updateChain()`.
- `BlockStoreService.updateChain()` → `updateChain(false)`.
- `updateConfirmedTimeBoxed()` (which calls `updateConfirmed()` → `confirmDo(store)`)
  only runs when `updateChain(true)`.

So the entire `confirmDo` block that folds RANDAO reveals and freezes the epoch
mix / validator snapshot / checkpoint **never executes**:

- `BlockStoreService.confirmDo` lines ~966–1030:
  `applyRevealFromBeacon` → `finalizeEpochMix` → `slotService.snapshotValidatorsForEpoch`.
- In PoS mode confirmation actually runs via
  `ServiceVerifyReward.verifyRewardChainConfirmReferenced` → `confirmBlocksSorted`.

### 3.4 Restart loses finality

`ckpt_*` is not persisted, so a process restart drops `justifiedEpoch` from the live
value (e.g. 2142) to the weak-subjectivity floor (268). Observed after each restart
during this investigation.

## 4. Root cause

Proposer selection has no per-epoch RANDAO mix and no immutable active-validator
snapshot on the live mesh. `SlotService.getSelectionMix()` falls back to
`sha256(sourceEpoch)` and `SlotService.selectionValidators()` falls back to the
node-local live validator set (`store.getActiveStakeDeposits`). Combined with the
proposer/attester/fork-choice walks rooting at different heads, the mesh produces
siblings at each `chainlength` and advances only at confirmation rate.

Contributing / related defects found along the way:

1. **`confirmDo` dead in PoS mode** (3.3) — the per-epoch selection state is never written.
2. **`ckpt_*` not persisted** (3.4) — restart resets finality to the weak floor.
3. **Proposer/attester vs connect-side GHOST roots differ**:
   `SlotService.proposeBeaconBlock` rooted GHOST at the max confirmed reward,
   `BlockStoreService.ghostWinsForkChoice` at `getDagRoot()` (justified checkpoint).
4. **Queue hygiene drops needed ancestors**:
   `BlockStoreService.processChainConnected` dropped queued beacons whose claimed
   chainlength ≤ the local confirmed tip, archiving bytes but never inserting their
   `txreward` row → a synced competing branch's reward chain is orphaned and GHOST
   can never reach its head (reproduced by `SyncForkTest`).

## 5. Fixes attempted (branch `fix/pos-reward-head`, PR #1)

| # | Commit | Change | Result |
|---|--------|--------|--------|
| 1 | `f5f41e78c` | Keep unconnected queued beacons ≤ confirmed tip instead of dropping them | Fixes `SyncForkTest`; **stalls the live chain** — the stale entry (`cl=9405`) becomes the queue max and `processChainConnected` hits its "not longest chain" early-return, so new beacons stop connecting |
| 2 | `1e27146ee` | Root proposer + attester GHOST at `getDagRoot()` (match `ghostWinsForkChoice`) | Unit/integration tests green; **no measurable effect** on live fork rate |
| 3 | `23ec98b2c` | Call `processConfirmedPosState` from `ServiceVerifyReward.verifyRewardChainConfirmReferenced` | **Never fired** — live `pos_state` still had no `randao`/`posvalidators` rows, so that is not the confirm path for locally-proposed beacons |

Test results (against local `test-bigtangle-postgres`, port 21532):
`SyncForkTest` 2/2, `PoSTest` 59/59, `DivergedSyncCutoffIT` 3/3 pass with #1–#2;
pre-existing/flaky failures on pristine `proto`: `NodeWedgeReorgIT.testIncompleteReorgDoesNotCollapseChain`,
`ValidatorService2Test`, `UserdataTest`, `RewardServiceTest`.

Note: the `layer0-server` test module resolves `bigtangle-servercore` from the local
Maven repo unless built with `-am`; run tests as
`mvn -o -pl layer0-server -am test -Dtest=... -Dsurefire.failIfNoSpecifiedTests=false`.

## 6. Current production state

- Live image **rolled back to `0.6.6`** to stabilize.
- Chain recovering (eu1/eu3 back to `justifiedEpoch=2149`; eu2 catching up).
- The three commits remain on `fix/pos-reward-head` but are **not safe to merge** in
  this form (change #1 stalls the chain).

## 7. Recommended fix / next steps

Do **not** iterate on the production validators. Stand up a separate 3-node L0 test
mesh and reproduce there.

1. **Write the per-epoch PoS state on the real PoS confirm path.**
   Fold RANDAO reveals and freeze `mixfinal_` + `validators_` wherever confirmation
   actually happens (`ServiceVerifyReward.verifyRewardChainConfirmReferenced` /
   `confirmBlocksSorted`), not in `confirmDo`. Verify by asserting
   `pos_state` gains `randao/mixfinal_<epoch>` and `posvalidators/validators_<epoch>`
   after beacons confirm.
2. **Persist and reload Casper checkpoints (`ckpt_*`)** so a restart does not reset
   `justifiedEpoch` to the weak-subjectivity floor.
3. **Align the GHOST root** used by proposer, attester and `ghostWinsForkChoice`
   (change #2 is a starting point).
4. **Rework queue hygiene**: connect/`txreward`-insert a stale queued beacon (or skip
   it) without leaving it as the queue max that trips the "not longest chain"
   early-return. The current `guardedDeleteChainQueue` archives bytes but never
   connects, which both orphans competing branches (#4) and, if kept, stalls the queue.
5. Add a multi-node integration test that runs several slots with 3 validators and
   asserts the canonical chain advances ~1 block per slot with no siblings.

## 8. 2026-09-11 wedge: guard compared DAG height to reward chainlength (FIXED)

Live L0 froze at cl 2274 / finalized epoch 283 for ~40 min while a 150-block
unconfirmed branch (2273→2427) kept growing and every node logged
`Reorg REFUSED: split at height 2263 would unwind finalized checkpoint`.

Root cause: the monotone-finality guard in
`ServiceVerifyReward.handleNewBestChain` compared `splitPoint.getHeight()`
(the block DAG height, 2263) against `finLen` (the finalized REWARD
chainlength, 2264). DAG height lags chainlength whenever beacons build on
stale DAG tips (pre-0.6.13 blocks lack the prevReward height term), so a reorg
splitting ABOVE finality in reward terms (split cl 2272 > finLen 2264,
displacing only unfinalized 2273/2274) was refused forever — canonical chain
frozen, finality frozen, winner branch unconfirmable. Restart cannot help
(`ckpt_*` is persisted and reloaded, so fork choice re-roots at the same
justified checkpoint).

Fix (`ServiceVerifyReward.java`, image 0.6.14): compare like-for-like —
`getExecuteChainlength(splitPoint)` (the split block's own RewardInfo
chainlength, the same scale the unwind operates on) against `finLen`, falling
back to DAG height only for non-beacon splits. Regression tests in
`SyncForkTest`: `testReorgAboveFinalityAllowedDespiteLowSplitDagHeight`
(fails on the old code, passes on the new) and
`testReorgAtOrBelowFinalityStillRefused` (guard still refuses true
below-finality reorgs). Suites green: SyncForkTest 6/6, PoSTest 59/59,
DivergedSyncCutoffIT 3/3.

Follow-up (FIXED): `getRewardPrevBlockHash` threw PSQLException on a missing
txreward row instead of returning null — reachable when reconnecting a rowless
beacon (e.g. queue replay after row archival). Now null-safe
(`DatabaseFullBlockStore.getRewardPrevBlockHash` returns null, `confirmReward`
skips the predecessor spend-state update). Reproduced by
`StaleBacklogIT.testRowlessBeaconReplayReconnectsAndRebuildsRewardRow`, which
additionally exposed (and fixed) a second recovery gap: `solidifyBlock`'s
`solid==2` short-circuit skipped `solidifyReward`, so a SOLID beacon whose
txreward row was archived reconnected to a no-op and stayed invisible to
GHOST/fork choice forever; the reconnect now rebuilds the missing row.

Restart-preservation IT (plan §3 item 3) landed as `FinalitySurvivesRestartIT`:
simulated restart (store close/reopen, all caches evicted, casper/ghost
restoreState) preserves the finalized/justified checkpoints, keeps the
below-finality reorg guard armed, and the weak-subjectivity pin never lowers a
restored epoch. En route it found that `restoreState` SWALLOWED the
`IllegalStateException` of a conflicting WS anchor — the documented
fail-closed startup guarantee was dead code; now rethrown.

Long-chain/stale-backlog IT landed as `StaleBacklogIT`: deferred (missing
prevReward) beacons stay queued without head-of-line-blocking later beacons,
and the 2026-09-11 wedge shape is verified at production scale (150-block
branch over a finalized checkpoint with a low-DAG-height split at cl 41
adopts to cl 191).

## 8b. 2026-09-19 fork: node-local attestation target at an epoch boundary (FIXED)

Live L0 3-way split, image `0.6.15`: all three nodes agreed through cl **48429**
(`7ce604ec…`, 2026-09-19 13:48:47Z); eu2/eu3 then stalled ~99 min and, on resume
at 15:29Z, produced their own cl **48430** (`a4ecfb53…`) while eu1 had produced
`285fb1e6…` at 13:50Z. eu2/eu3 shared that branch to cl 48432 and split again at
48433. Result: eu1 cl 50053 / eu2 cl 49274 / eu3 cl 49237, no finality, each node
counting only its own `32000000/96000000` (1/3) vote weight.

Root cause: `ValidatorDutyService.performDuty` computed the target epoch from the
**live store tip** (`SlotService.currentChainEpoch`), but the epoch boundary hash
came from the **memoized `CacheBlockService` tip** (`epochBoundaryHash`). With the
confirmed tip sitting exactly on an epoch boundary (48430 is in epoch 6054) the top
epoch's checkpoint is transient; the fallback then used
`CasperService.highestCanonicalEpoch()`, which reads the node's in-memory
checkpoint cache. After the stall the per-node caches sat at different epochs, so
the three validators signed different `targetCheckpoint` values — no two-thirds
link, the split persisted, and new confirmations only deepened it.

Fix:
- `CasperService.epochBoundaryHash` now reads the boundary tip from the **store**
  (`store.getMaxConfirmedReward()`), the same source as `currentChainEpoch`, so
  every node that confirmed the same chain derives the same boundary.
- New `CasperService.highestConfirmableEpoch(store, maxEpoch)`: the highest epoch
  whose boundary is a pure function of the confirmed tip
  (`(cl-1)/slotsPerEpoch`), used by `ValidatorDutyService` instead of the
  node-local `highestCanonicalEpoch()` cache fallback.
- New liveness-filtered `CasperService.getJustifiedCheckpoint(store)` (mirrors
  `getLastFinalizedCheckpoint(store)`); the advertised justified anchor
  (`BlockService.getMaxConfirmedReward`) and L0 optimistic-finality reporting use
  it so a dead reorged checkpoint is never published to peers.

Tests: `PosConsensusHardeningTest.highestConfirmableEpochIsZeroCappedAndStoreSafe`
(unit, 24/24 green) and
`AttestationStallReproIT.confirmableEpochIsDeterministicFromStoreTip` (the cl==sp
boundary case and the one-past case).

## 9. References

- Code:
  - `bigtangle-servercore/.../store/BlockStoreService.java` — `updateChain`,
    `processChainConnected`, `connectRewardBlock`, `confirmDo`, `ghostWinsForkChoice`
  - `bigtangle-servercore/.../server/service/SlotService.java` — `proposeBeaconBlock`,
    `selectProposerForSlot`, `selectionValidators`, `getSelectionMix`
  - `bigtangle-servercore/.../server/service/ValidatorDutyService.java` — `performDuty`, `attest`
  - `bigtangle-servercore/.../server/service/GhostService.java` — `executeGhost`, `getDagRoot`
  - `bigtangle-servercore/.../server/service/RandaoService.java` — `applyReveal`, `finalizeEpochMix`, `getSelectionMix`
  - `bigtangle-servercore/.../server/service/base/ServiceVerifyReward.java` — `verifyRewardChainConfirmReferenced`
  - `bigtangle-servercore/.../server/service/schedule/UpdateChainService.java` — driver calls `updateChain()`
- Tests: `layer0-server/.../SyncForkTest.java` (documented production reproduction),
  `PoSTest.java`, `DivergedSyncCutoffIT`, `NodeWedgeReorgIT`
- Deployment: `helper/prod/prod.sh`; PR #1 `fix/pos-reward-head`.

---

# BUG: identical transfer tx sealed in two blocks (twin TRANSFER blocks, single submit)

Status: **fix implemented, uncommitted** — mempool re-admission hardened
(`MempoolService.reSubmit` refuses still-sealed txs, `requeue` skips
already-pending txs) + regression tests (`MempoolDedupTest` green;
`DoubleBatchStatusIT` additions compile but the Spring ITs cannot boot in this
env — pre-existing, fails identically without the change). Re-admission path
on eu2 not yet pinned; needs eu2 log check. Date: 2026-09-11. Observed on
`eu2` (L1 payment path / mempool batching).

## 1. Symptom

One wallet payment produced TWO `BLOCKTYPE_TRANSFER` blocks ~10 s apart, both
unconfirmed, both containing the byte-identical transaction. Wallets then show
the payment + change outputs twice.

- tx `83ad7b0e4c0d55dbfd940bedbb37003f77b21829fbfdfc8bc106fa158d972a5f`
- block `55463c23…` @ 2026-09-11 19:12:31+0800 and block `7b4d6d90…` @ 19:12:41+0800,
  each holding exactly this one tx. Both blocks fetched via `getBlockByHash`
  (511 bytes each) and decoded: identical except prev-hash/height/time fields;
  same tx hash, same input, same outputs.

## 2. Key evidence (client submitted ONCE)

App (`cc`, `WalletPayAction.pay`) logs show exactly one
`POST https://eu2.bigtangle.org/submitTransaction` and one
`Blockhash:83ad7b0e…` for this tx (13:12:30 CEST). A first click failed safe in
local signing (`VerificationException: Could not decode DER`, no broadcast);
the immediate retry submitted once. The webapp additionally serializes
payments per wallet (DB lock) and rejects a byte-identical resubmit within
120 s — neither produced a second submit here.

## 3. Analysis

The mempool already dedupes resubmissions (`MempoolService.seenTxIds`, plus the
`spentOutpoints` guard retained after drain). For the tx to be batched twice it
must have been re-admitted between the two blocks via a path that bypasses that
dedup (`reSubmit` reorg recovery, `requeue` on batch-save failure), via
`seenTxIds` loss (clear past 100k entries / restart + gossip/kafka redelivery),
or via a second block assembly racing the first drain.

## 4. Recommended fix / next steps

1. Check eu2 logs 13:12:31–13:12:41 CEST for `requeue` / `reSubmit` / reorg
   around these two blocks to pin the re-admission path.
2. Make `requeue` dedupe (skip txs already pending/seen) and make `reSubmit`
   refuse txs already sealed in a non-orphaned block.
3. Consider a persistent (not only in-memory) recent-txid filter so a restart +
   redelivery cannot re-admit an already-batched, still-unconfirmed tx.
4. Add a regression test: submit one tx, drain into a block, then re-submit /
   requeue / re-mempool it and assert it is NOT batched into a second block.

## 5. References

- `bigtangle-servercore/.../server/service/MempoolService.java` — `seenTxIds`,
  `submitTransaction`, `reSubmit`, `requeue`, `drainAllByType`
- `bigtangle-servercore/.../server/service/BlockSaveService.java` — `batchBlocksFromMempool`
- `bigtangle-servercore/.../server/service/base/ServiceVerifyReward.java` — `reMempool`
- Client guard: vmproject `WalletPayAction` pay lock + 120 s duplicate fingerprint.

---

# BUG: ordermatch L1 — eu3 forked at cl 37340, wedged (reorg refused), finality frozen at 37336

Status: **open** — node forked and stuck; targeted resync is the mitigation.
Date: 2026-09-20.
Affects: `ordermatch` L1, image `ghcr.io/bigt-ai-platform/l1-order-server:0.6.17`
(built 2026-09-20 ~10:14 UTC). The fork-choice quarantine fix `8986cc763` is
present in this image — the `fork choice: quarantined invalid block …` line fires
in the live logs — yet it did not prevent or heal this wedge.
Nodes: `ordereu1` (s1001, `l1-order-server`, db `ordermatch`, social-pg),
`ordereu2` (s2001, `l1-order-server`, db `ordermatch`, l0-pg),
`ordereu3` (s1001, `l1-order-server-2`, db `ordermatch_ordereu3`, social-pg).

## 1. Symptom

- Finality frozen at **cl 37336** on all three nodes (`finalizedEpoch=4667`)
  while `justifiedEpoch` advanced to 4671 — the justified tracker moves, the
  finalized epoch does not, so the finality lag grows without bound.
- `ordereu1`/`ordereu2` keep producing/confirming (cl 37706/37717 at 14:56 UTC).
- `ordereu3`'s **confirmed** chain is stuck at **cl 37339** for ~3 h, yet its
  `txreward` holds **unconfirmed** rows up to cl 37720 — it has the canonical
  blocks but refuses to unwind its confirmed fork and re-apply them.
- `ordereu3` burns **~374 % CPU** in a reward-reconnect loop (main driver of the
  `europa`/s1001 100 % CPU alerts).

## 2. Key evidence — confirmed fork at cl 37340

Confirmed `txreward.blockhash` (first 16 hex), eu1 = eu2 = canonical:

| cl | eu1 / eu2 | eu3 |
|----|-----------|-----|
| 37336 (finalized) | `97fef27ba439926d` | `97fef27ba439926d` |
| 37339 | `7348bf14d3f38220` | `7348bf14d3f38220` |
| **37340** | `9896a3895778b525` | **`ff3d873419654ae0`** |
| 37341 | `7dde2b91ee8914a0` | **`ffda04bed6d1fa37`** |
| 37342 | `149bbb9e967ca061` | **`df6c36ab8146d303`** |

The last common confirmed block is at cl **37339**; eu3 forks exactly one block
later.

## 3. Node logs (eu3, `l1-order-server-2`)

```
WARN n.b.s.s.b.ServiceVerifyReward: Reorg reconnect failed at f6900ce7… after
  unwinding old chain; the periodic sync loop will re-materialize the winning
  chain and retry the reorg. Do not restart with a collapsed chain:
  .checkSolidity is failed: SolidityState [state=Invalid, missingDependency=null,
  directlyMissing=false]  with block = hash f6900ce7… height 37337 chain length 37341
  blocktype BLOCKTYPE_BEACON
  at ServiceVerifyReward.verifyRewardChainConfirmReferenced(…:147)
  at …handleNewBestChain(…:652)
  at BlockStoreService.connectRewardBlock(…:768)
  at …saveChainConnected(…:485) → processChainConnected(…:393) → updateChain(…:210)

WARN n.b.s.BlockStoreService: fork choice: quarantined invalid block f6900ce7…
  (reward reconnect failed); falling back to a valid sibling
INFO n.b.s.BlockStoreService: saveChainConnected phases: verify=1ms solidify=0ms
  check=4ms connect=53538ms total=53543ms          # 53 s per attempt
WARN c.z.h.p.ProxyLeakTask: Connection leak detection triggered for
  PgConnection@… on thread pos-chain-driver
  at StoreService.getStore(…:58) → BlockStoreService.updateChainConnected(…:224)
```

Repeated at both reward heights 37337 (`BLOCKTYPE_BEACON`, 2 txs) and 37308.

## 4. Analysis

- The node receives the canonical branch (unconfirmed rows to cl 37720) but its
  **confirmed** head is on a sibling at cl 37340; the reorg guard refuses the
  backward reorg ("backward reorg refused" for incoming cl < confirmed tip), so
  it can never re-base on the canonical chain.
- `verifyRewardChainConfirmReferenced` rejects the canonical `BLOCKTYPE_BEACON`
  reward block as `SolidityState[Invalid]` with `missingDependency=null`,
  `directlyMissing=false` — i.e. not a missing-ancestor deferral, a hard
  "invalid". The quarantine then falls back to a sibling, which does not
  reconcile, and the loop repeats (53 s each, pegging ~4 cores).
- This is the same failure family as the 2026-09-11 (§8) and 2026-09-19 (§8b)
  wedges, now on the L1 ordermatch chain: a node-local divergence that the
  monotone-finality/reorg guard will not unwind, combined with a reward-reconnect
  path that cannot re-materialize the winning chain. Commit `8986cc763`
  ("quarantine invalid fork-choice winner so an unconfirmable sibling cannot
  wedge the chain") is running (the quarantine log fires) yet does not resolve
  this case — the quarantine fallback selects a sibling that also never connects.
- The `updateChainConnected` Hikari leak is a symptom of the 53 s connect being
  interrupted/retried without releasing the store connection.
- With eu3 (a validator) on a fork and not attesting to the canonical chain, the
  finalized epoch cannot advance — hence finality pinned at 37336.

Impact: ordermatch L1 finality stalled; eu3 ~374 % CPU on s1001 (co-located with
L0-eu1, ordereu1, SOCIAL-eu1, bigtangle, bigtangle-mysql on 8 cores); the
co-located L0 `l0-server` restart/recreate around 12:00 UTC produced transient
`502`s that `l1-social-server` logged against eu1.

## 5. Immediate mitigation

Targeted resync of the single forked node (peers untouched): see
`helper/prod/resync-order-node.md` and the new `prod-order.sh resync <node>`
subcommand. This drops only `ordermatch_ordereu3` and lets the node rebuild from
`ordereu1`/`ordereu2`. Confirm the peers agree before/after; if all three nodes
diverge, escalate instead of resyncing.

**Root-cause fix (upstream, 2026-09-20):** commit `0e038c9f5` — *"treat an unsolid
reorg winner as retryable, not invalid"* — reclassifies `MissingCalculation` /
non-directly-missing dependency states in `verifyRewardChainConfirmReferenced` as
retryable `MissingDependencyException` instead of a hard `VerificationException`,
which is exactly the `.checkSolidity is failed … SolidityState[Invalid]`
misclassification in §3. **Deploy an image containing `0e038c9f5` *before*
resyncing** — rebuilding eu3 onto `0.6.17` (which predates it) can re-wedge on the
same beacon the rest of the mesh already has.

## 6. Follow-ups

1. Why does the quarantine "fall back to a valid sibling" without ever
   reconciling to the canonical chain? The fallback sibling must not be
   re-selected forever.
2. Persist/repair the confirmed tip when a fork is quarantined so the node can
   adopt the canonical branch below the fork point.
3. `ServiceVerifyReward.verifyRewardChainConfirmReferenced` rejecting a
   canonical BEACON as `Invalid` (not `missingDependency`) — capture the block and
   the state that produced `SolidityState[Invalid]`.
4. Fix the connection leak across the 53 s `updateChainConnected` retry.
5. Resource isolation: stop co-locating four validators + bigtangle + mysql on
   the 8-core s1001; the overload is a standing co-factor in every wedge.

## 7. References

- Code: `bigtangle-servercore/.../server/service/base/ServiceVerifyReward.java`
  (`verifyRewardChainConfirmReferenced`, `handleNewBestChain`),
  `bigtangle-servercore/.../store/BlockStoreService.java` (`saveChainConnected`,
  `connectRewardBlock`, `updateChainConnected`, `ghostWinsForkChoice`),
  `bigtangle-servercore/.../server/service/StoreService.java` (`getStore`).
- Tooling: `helper/prod/prod-order.sh` (`resync`), `helper/prod/resync-order-node.md`,
  `helper/prod/forkcheck.sh` (L0 analog), bigtai `check/checkchains.sh`.
- Related: §8 (2026-09-11 L0 wedge), §8b (2026-09-19 L0 attestation split).
