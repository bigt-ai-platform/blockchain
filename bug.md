# 2026-10-02: ORDER rollout stopped on conflicting finalized roots

Status: **blocked on a consensus-safety decision**. Do not reset databases,
clear checkpoints, or force a reorg across finalized history to finish this rollout.

## Confirmed Signing Defect: 2026-10-02

Read-only queries of `pos_state` service `attestation` on ordereu1 and ordereu3
found records from all five validators targeting BOTH conflicting epoch-2528
roots at different slots. Counts alone are not validated quorum certificates.
Two actual votes from the SAME validator were extracted and cryptographically
verified using `AttestationData.verifySignature()`:

| Slot | Source Epoch | Target Epoch | Target Root |
| --- | --- | --- | --- |
| 21502434 | 2527 | 2528 | `9a89f5d97b725c7d079722091ef4e1f8f3bd007cf201d6eb0d804e9df215af2a` |
| 21502656 | 2527 | 2528 | `2cd905fd1123497154b27a6fc135c9daf02e8ef853f3d1d7c30629aa34f21e03` |

Both signatures verified, both public validator identities match, and both BLS
keys match the currently registered key of that validator (activatedEpoch=0).
Evidence files: `/tmp/order-conflicting-votes-735a9853.json` and
`/tmp/order-registered-validators-735a9853.json`. These contain public signed
votes and public validator records, not private keys. This proves that an
actual validator signed conflicting target roots, but does not establish the
full historical quorum/inclusion sequence that finalized each branch.

Cause: `ValidatorDutyService.mayAttest` restricted slot reuse, but allowed
changing a target checkpoint in a later slot of the SAME target epoch.
`SlashingService` intentionally disables cross-slot same-target-epoch and
surround-vote detection, so these conflicts did not produce slashing alerts.
Changing those consensus slashing rules now could slash existing validators;
they are not changed by this fix.

Local prevention: `reserveAttestation` now durably reserves the full unsigned
message before signing, keyed by validator identity. It refuses target changes
within an epoch, source/target epoch regressions, changed content in a reused
slot, inconsistent source roots, and storage read/write/commit failures.
It permits subsequent heads voting the same source/target and forward epoch
progression. Legacy validators with only a slot-level duty record fail closed:
their signing history must be migrated before enabling this version. Do NOT
erase duty records to bypass this requirement or deploy this as an automatic
recovery of the existing production split. Multiple processes sharing a
validator key/database are not supported by this service-level guard.

Validation: 38 `PosConsensusHardeningTest` tests passed after a clean build;
the PostgreSQL reconnect regression passed; the combined checkpoint, validator
duty, restart, vote-direction and reorg suite passed 56 tests. Logs:
`/tmp/order-signing-guard-clean.log`, `/tmp/order-signing-guard-postgres.log`,
`/tmp/order-signing-neighbors.log`. The first test draft failed because the new
guard API did not exist, then a fixture exception package was corrected; those
runs are not claimed as a behavioral red/green reproduction. The signed live
vote pair is the direct evidence of the original behavior.

This signing patch is local only, not in the earlier test/deployed images.
Its production migration and full multi-node runtime gate remain outstanding.
Repairing the live network requires an explicitly agreed recovery checkpoint,
backups, and preservation/migration of signing history; neither root can be
selected solely by process count or the presence of some valid signatures.

## Latest Live Check: 2026-10-02 11:32 UTC

Reran `../bigtai/check/checkchains.sh`. L0 and SOCIAL progress and agree;
Kafka is healthy. ORDER remains stalled in finality at 20224. The checker
omitted two deployed ORDER validators; its built-in registry now includes:

- ordereu4: s1001:8088, `l1-order-server-1`, social-pg database
  `ordermatch_ordereu4`.
- ordereu5: s2001:8087, `l1-order-server-1`, l0-pg database
  `ordermatch_ordereu5`.

The actual five-validator split is ordereu1/2/4 finalized on `9a89f5d9...`,
versus ordereu3/5 on `2cd905fd...` (full hashes below). All five advertise the
same five active, unslashed validators. Recent Casper logs show
`votedStake=64000000/160000000 (need 106666666)`. Even all three validators
on one side provide only 96000000, below the four-validator quorum. Sync logs
explicitly refuse the conflicting finalized root. More restarts alone cannot
resolve this safety conflict; a majority of node processes is not a certificate.

Validation of the registry correction: `bash -n` passed; the ORDER-only rerun
checked all five APIs and databases successfully, then correctly failed with
7 critical findings and 6 warnings. Confirmed heights were 20255..20393;
ordereu4 was also 73 blocks behind. The full check additionally reported
s2001 disk usage at 85%. Log: `/tmp/order-five-node-check-735a9853.log`.
Six hours of retained container logs did not reveal the epoch-2528 finalization
or rewrite event. No production containers, checkpoints, or databases were
modified during this follow-up. Recovery remains blocked on validating the
canonical finalized history, not on Kafka or API availability.

## Changes And Validation

- Upstream `b2d3301f3` attributes reconciliation votes to the branch named by
  the attestation, not the branch embedding its freshest copy.
- Local `ServiceBaseConfirmation.checkSum()` now gates the full token-output
  audit on TRACE rather than DEBUG. The earlier live chain-driver stack was
  blocked in this audit's PostgreSQL query.
- `VoteDirectionReconcileTest`: 2 tests passed using a disposable PostgreSQL
  database. `ServiceBaseConfirmationAuditTest`: 1 test passed, proving DEBUG
  skips the audit and TRACE invokes it.
- Published `ghcr.io/bigt-ai-platform/l1-order-server:fix-order-b2d3301-trace-20261002`.
  Registry digest: `sha256:00d1e081602e5362df3775c1e39f870e51e13abb924800731668ada0e326f0e0`.
  Running image ID: `sha256:c7930a3c2fa502503f78e81a8934ba0faf1441f1d9f6b5caff22545c12a31dd9`.
- Rolled out to ordereu1, then ordereu2, via `prod-order.sh up-one`, preserving
  JVM options, validator keystore mounts, API credentials, genesis and databases.
  Both passed readiness, HTTPS, image verification and pre-restart height catch-up.
  ordereu1 temporarily reorganized to 20218 before catching up to 20274.
- ordereu3 was **not upgraded** and remains on `0.6.64`. No database reset,
  checkpoint edit, Kafka purge or finality override was performed.

## Observed Safety Blocker

Before rollout all three APIs reported finalized height 20216 with root
`0a72b8483765e15400bd7b7c9dfbd938e7fadf8a1944b4d3aac376c0d80dd002`.
After the second node's rollout, repeated API reads showed:

| Node | Confirmed Height | Finalized Height | Finalized Root |
| --- | --- | --- | --- |
| ordereu1 | 20277 | 20224 | `9a89f5d97b725c7d079722091ef4e1f8f3bd007cf201d6eb0d804e9df215af2a` |
| ordereu2 | 20277 | 20224 | `9a89f5d97b725c7d079722091ef4e1f8f3bd007cf201d6eb0d804e9df215af2a` |
| ordereu3 | 20241 | 20224 | `2cd905fd1123497154b27a6fc135c9daf02e8ef853f3d1d7c30629aa34f21e03` |

Direct `txreward` reads from s1001/social-pg databases `ordermatch` and
`ordermatch_ordereu3` confirmed those different hashes are locally confirmed at
20224; both databases still agree at 20216. This is not merely different tip
heights or a transient API response. The cause of conflicting finalization has
not yet been established; the passing vote-direction tests do not prove Casper
finality safety.

The rollout is stopped, consistent with the finalized-root agreement gate in
`helper/prod/upgrade.sh`. Preserve both histories and investigate checkpoint
certificates, validator votes and finalization rules before choosing a recovery
checkpoint. Majority node count alone is not proof of a valid finalized root.

## Local Root-Cause Reproduction And Prevention

`CasperService.repairStaleCheckpoint()` could replace a checkpoint's block hash
with a confirmed sibling while retaining `justified=true,finalized=true`.
Finality votes for one hash do not authorize another hash. The store-aware
finalized lookup could also hide the conflicting anchor by selecting an older
confirmed checkpoint. These are reproduced code defects; the available live
logs did not establish that this exact path caused the production 20224 split.

The local patch refuses to rewrite finalized checkpoints, retains their anchor
even when off-chain, clears justification when replacing an unfinalized
checkpoint, and blocks further on-chain finalization while its finalized anchor
is unconfirmed. This prevents unsafe state transfer; it does not automatically
recover an already-conflicting finalized history. It is NOT deployed or pushed.

Validation on 2026-10-02:

- Two deterministic sibling-repair regressions failed before the fix and passed
  afterward. The completed `StaleCheckpointRepairTest` has six passing tests,
  including refusal to finalize a confirmed child across conflicting finality.
- `FinalitySurvivesRestartIT.testRestartCannotTransferFinalityToConfirmedSibling`
  uses PostgreSQL checkpoint persistence, conflicting stored sibling rows, and
  repeated restore. It preserves the original finalized hash. This is a stored
  conflict fixture, not a simulation of independently formed quorum certificates.
- Neighboring restart, reorg-guard, vote-direction, and consensus-hardening tests
  passed (48 consensus tests across the focused runs).
- A local-only ORDER image, `test-finality-735a9853`, contains the safety patch.
  Image ID: `sha256:8792aada0b4a817a4ac5f79e626ff64d9ba62355c6fad74b761007ca7a91243a`.
- The first mesh run replayed stale ORDER Kafka traffic and the trade failed
  during funding. `testnodes.sh` sourced Kafka's L0 default before selecting the
  ORDER lane. The harness now selects the lane first. A clean rerun created all
  three ORDER topics and `RemoteOrderIT#testCreateTokenAndTrade` passed, including
  token issuance, matching orders, and seller payout.
- Three nodes, PostgreSQL mapping `0,1,0`, 12-second slots, and 640 MB heaps:
  retained-state restart preserved finalized blocks at heights 8 and 16 on all
  nodes. `relfinality 3 360` passed for every node. All then reported confirmed
  height 33, finalized height 24, root
  `3fca47deac57b2caa70ce2cf63e128fdfa77ebd2555be18cb8ded03fe8e0a715`.
  Old checkpoint rows are normally pruned below finalized epoch minus one;
  retained rows and the original confirmed block hashes were checked separately.
- Full `testnodes.sh verify` is NOT green: ORDER does not expose
  `getOptimisticFinality` (errorcode 100), so justified/vote telemetry validation
  remains blocked. Root agreement and spread/common-height hash checks passed
  before that gate failed. No threshold was relaxed or gate disabled.

Reproduction commands (local test environment only):

```bash
TAG=test-finality-735a9853 helper/deploy.sh --module l1-order-server
export CHAIN=ordermatch
export IMAGE=ghcr.io/bigt-ai-platform/l1-order-server:test-finality-735a9853
export WORKDIR=/tmp/finality-mesh-735a9853 CONTAINER_PREFIX=finality735-
export DB_PREFIX=finality735 PER_NODE_PG=1 PGSET=0,1,0 PG_PORT_BASE=24533 XMX=640m
export TESTWALLET_SEED=0101010101010101010101010101010101010101010101010101010101010101
# Fresh up wipes only this mesh's test databases and local ORDER Kafka topics.
helper/prod/testnodes.sh up
helper/prod/testnodes.sh stake
mvn -B -pl layer0-server -am -Dtest=RemoteOrderIT#testCreateTokenAndTrade \
  -Dsurefire.failIfNoSpecifiedTests=false -Dnet.params=main \
  -Dserver.url=http://127.0.0.1:8281/ -Dl1.url=http://127.0.0.1:8281/ test
helper/prod/testnodes.sh finality 16 420
NO_WIPE=1 helper/prod/testnodes.sh up
helper/prod/testnodes.sh relfinality 3 360
helper/prod/testnodes.sh verify
```

Logs: `/tmp/checkpoint-root-repro.log`, `/tmp/checkpoint-root-fixed.log`,
`/tmp/checkpoint-guard.log`, `/tmp/checkpoint-restart.log`,
`/tmp/checkpoint-neighbors.log`, `/tmp/finality-remoteorder-clean.log`, and
`/tmp/finality-mesh-*.log`. The disposable mesh's keys/genesis and checkpoint
snapshots remain under `/tmp/finality-mesh-735a9853`; databases are retained in
the stopped `finality735-pg-0` and `finality735-pg-1` containers. Start those
containers before using `NO_WIPE=1` to resume this retained run.

---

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
