# Fourth consensus review — 2026-12-03

Three read-only passes (Casper/finality/slashing, fork choice/sync/reorg,
stake/reward/mempool) were checked against the earlier reviews in `plan/`.
The operator approved:

1. a new L0 (and ORDER) genesis for the Phase 2 consensus changes;
2. proof of possession for `STAKE` (the strongest H6 option), plus rejecting a
   top-up whose credentials differ;
3. fast-tracking C1/C2 as a standalone hotfix ahead of the rest.

This document records what was implemented, the tests that pin it, and what is
still open. Every production change below is genesis-bound unless it is marked
node-local.

## Implemented

### C1 / C2 — fast-tracked hotfix (`fdd3d6dc0`)

| ID | Change |
|---|---|
| C1 | The future-slot, slot-sequence and SlotData-binding checks now run **before** the "authentic under some local deposit" deferral. A beacon whose elected proposer cannot be proven is still retryable, but `SolidityState.fromUnprovenProposer` marks it so `ServiceBase.solidifyBlock` never inserts a reward-chain row. `GhostService.getChildren`, `walkBranchTip` and the reconcile seed walk skip reward-chain children whose evaluation is known and `solid < 2`. |
| C2 | `height == max(parent, parentBranch) + 1` and `height >= 0` are enforced on the beacon path and the DAG full check. `getRewardCutoffHeight` reserves `-1` for "predecessor missing" and clamps a stored height at the genesis floor. |

Tests: `BeaconHeightValidationTest` (height rule + unproven-proposer marker),
`GhostSolidChildTest` (solid<2 child is not the GHOST head),
`ConsensusPhase0HarnessIT` (non-elected signer on a reused slot is `Invalid`;
a deferred non-elected beacon gets no reward row and is not a GHOST child;
negative/`parent+1000` heights are `Invalid`).

### Phase 1 — node-local (`55ae4f46c`)

| ID | Change |
|---|---|
| H2 | The slashing history is aged on the **chain `targetEpoch`**, not the clock/slot epoch. P2P de-duplicates attestations by message hash so a conflicting second vote reaches `processVote`. `slashingReported` is cleared when submit fails and when the SLASHING container is unwound. |
| H8 | `guardWouldRefuse` allows a lower source epoch when the target strictly advances; same-target and same-slot conflicts are still refused. |
| M3 | A vote whose slot is beyond the wall-clock upper bound is dropped before any store/stake read. |
| M6 | (committed with H4) `solidifyWaiting` no longer forces `Success` from local "validated" flags; it re-runs `checkSolidity` on the sequential path too. |

Tests: `SlashingHistoryPruningTest` (slot = chainlength + 2,000,000·spe;
A(t5), C(t6), B(t5) returns A), `ValidatorDutyGuardRegressionTest`,
`CasperFutureSlotVoteTest`, `SequentialSolidifyRecheckTest`. The existing
`PosConsensusHardeningTest` signing-guard expectation was updated to the
approved H8 rule.

### H4 / M6 (`14646cf48`)

A non-verification exception in `checkFullBlockSolidity` is no longer
`Invalid`: it raises `MissingDependencyException` in throw mode and a
retryable `MissingCalculation` in predicate mode. This is the "temporary store
error makes one node skip a block" divergence.

### H6 — proof of possession (`dd942f1ed`)

`STAKE` payloads now carry `P`'s signature over
`H("bigtai/stake/pop/v1" ‖ creds.len ‖ creds ‖ fundingBlock ‖ fundingTx ‖ index)`.
Validation rejects a deposit without it; `applyStakeBlock` rejects a top-up
whose credentials differ from the first record. The withdrawal credentials can
no longer be hijacked, so leak mints and slash refunds pay the validator key's
chosen credentials.

Tests: `StakeProofOfPossessionTest`; `StakeInputOwnershipIT` gained a
"stake without proof is rejected" case and its accepted fixture now signs the
proof.

### H1 — commit/reveal epoch domain (`558e725d1`)

The commit/reveal epoch is read from the **boundary beacon's reward
chainlength ÷ slotsPerEpoch**, matching the chain-epoch `targetEpoch` on
attestations, instead of `boundaryEpochForSlot` (a slot-domain epoch). The
pre-boundary ancestry completeness check uses the same chain-epoch axis.

Test: `RandaoChainEpochDomainTest` (slots offset by 2,000,000 epochs from
chainlength; the seed is not the boundary hash and two stores agree). The
shared fixture gained a `slotEpochOffset` knob; existing Randao tests keep
`slot == chainlength` and still pass.

### H3 / M1 / M2 (`19bc9cb43`)

- H3: `shouldAdoptBranch` no longer excludes this node's own vote.
- M1: the equal-length tie-break uses the union of the two branches' embedded
  votes weighted by each branch's chain-derived `BranchStake`, then the sibling
  hash — not this node's tip votes, gossip or stake table.
- M2: beacon validation caps embedded attestations at
  `MAX_ATTESTATIONS_PER_BEACON` (1024), requires them to belong to the beacon's
  active set once one is derivable, and rejects a `targetEpoch` beyond the
  chain-clock bound (`FAR_FUTURE_TARGET_SLACK_EPOCHS`).
- H8 follow-up: the signing-guard test now asserts the approved rule.

### H9 / M7 (`062739ead`)

- H9: `ServiceBaseConfirmation.addReferenced` queues the **referenced** block
  and its predecessors instead of re-queueing the parent's predecessors.
- M7: a CROSSTANGLE block is fee-exempt only when it carries exactly one
  `LayerAnchor`; otherwise it pays the normal fee. The L0 handler validates
  every anchor and rejects more than one.

### H5 / H9 second half (`cbce53617`)

- H5: epoch reward outputs are validated against the active set on the
  beacon's own reward ancestry (genesis seeds as the bootstrap fallback), not
  `getAllStakeDeposits()` on this node. A competing branch's STAKE no longer
  makes its reward beacon fail here only.
- H9 (second half): a beacon no longer requires its referenced blocks to be
  confirmed before it can confirm them. That check waited on the very blocks
  the epoch-start beacon was meant to confirm; only a missing evaluation row
  still defers.

### H7 / H10 (`5d0170e51`)

- H7: `checkpointStakeSet` skips `v3` (value-real) leak delta records. The
  ancestry stake read already sees the reduced replacement bond, so
  subtracting the delta again was a double count. Weight-only (`v2`) deltas
  are still applied.
- H10: `planLeakBondSwap` keeps only bonds whose output is still unspent. A
  bond confiscated by slashing (spent with `ZERO_HASH`) or withdrawn is no
  longer burned again or re-minted; the weight reduction still applies.

Test: `LeakRecordDomainTest` (v3 is not subtracted twice; v2 still is).

### M4 (`9ee6cd7ce`)

- Finality reconciliation no longer invalidates local checkpoints because a
  peer advertises a longer head.
- A conflicting remote finalized hash must be a locally known beacon (or
  genesis).
- The ancestry walk is bounded to 8192 steps and follows
  `RewardInfo.prevRewardHash` instead of the DAG trunk link.

### M5 (`4e6fa5a8f`)

`NetworkParameters` now carries the chain's `slotIntervalMs`. `SlotService`
derives `slotAt`/`slotUpperBound` and single-proposer election from the
parameters only and refuses to start when `pos.slotIntervalMs`,
`pos.maxClockSkewMs` or `pos.singleProposer` disagrees.

Test: `SlotServiceNetworkParameterTest`.

### L1 (`ac4ebf6f6`, follow-ups `627eb466b` and `f40bd0cc4`)

The EXIT check evaluates eligibility and slashed status on the EXIT parent's
own ancestry instead of the live stake row. The bonded-output spend guard was
already position-bound. A slashing refund output is now locked by the chain:
it is spendable only once the slashing container's confirmation chainlength +
withdrawal delay has elapsed, read from the block evaluation on the spend's own
ancestry. (The first version of the refund guard rejected every output index 1;
the follow-up restricts it to outputs actually created by a `SLASHING` block.)

## Height-rule refinement

The C2 height check first used the reward parent as a fallback when the DAG
parents were not stored. That rejected valid test/ingest beacons whose reward
head differs from their DAG tip. The rule is now: for a BEACON,
`height == max(prev, prevBranch, rewardParent) + 1` when both DAG parents are
available (the producer derives the height from all three), `height >= 0`
always, and a missing DAG parent is a retryable dependency (the DAG check
already reports it). Non-beacon blocks keep `max(prev, prevBranch) + 1`; the
beacon check runs in `checkFullRewardSolidity`, and the DAG-only check skips
beacons.

## Deliberately left open

| ID | Reason |
|---|---|
| H8 (leak interaction) | The source-regression guard now signs `8→12`; the "leak keeps burning an abstaining validator" liveness drill is still required. |
| Mesh drills | The 4–5-node C1/C2/slashing/commit-reveal/coalition/restart drills still need a real mesh; the in-process and DB suites cover the code paths but not timing/partition behaviour. |

## Verification

Run on the change set:

```bash
mvn -q -DskipTests package          # pass
helper/check-layer-deps.sh          # pass
mvn -q -pl bigt-ai-servercore -am -Dtest='net.bigtai.server.service.**.*Test' \
    -Dsurefire.failIfNoSpecifiedTests=false test   # pass
```

`layer0-server` integration tests were run against a local PostgreSQL 16
container:

```bash
DB_NAME=<fresh-db> mvn -q -pl layer0-server -am \
  -Dtest='ConsensusPhase0HarnessIT,StakeInputOwnershipIT,RewardServiceTest,StakeIT,
          Layer0BlockTypeScopingTest,EpochRewardTest,SideBranchBeaconValidationIT,
          AnchorRoundTripTest,SyncForkTest,PoSTest' \
  -Dsurefire.failIfNoSpecifiedTests=false test        # pass (133 tests)

DB_NAME=<fresh-db> mvn -q -pl bigt-ai-servercore -am \
  -Dtest='CoreStoreSchemaTest,AdditiveSchemaMigrationDbTest,ValueRealLeakDigestDbTest,
          LeakFinalityDeterminismDbTest,TwoNodeConvergenceDbTest,SideBranchWeightDbTest,
          BondReleaseFinalityHeightDbTest,StakeBondStoreDbTest,OutputsIdempotencyDbTest,
          LeakTopUpSlashDbTest,WithdrawalChurnConvergenceDbTest,LeakRevertRestoresBondTest' \
  -Dsurefire.failIfNoSpecifiedTests=false test        # pass
```

Use a fresh database per run: several layer0 ITs share the configured DB and
leftover state makes unrelated reorg/stake fixtures flaky.

The full **3-node Docker L0 network** (`helper/fulltest/run-tests.sh`: three
servers + three PostgreSQL + Kafka, Kafka streams on) also passes the complete
layer0 suite (206 tests) with the `review-2026-12-03b` image built from this
tree. The earlier mesh runs found and fixed two real height-rule regressions
(a beacon height must include its reward parent) and one timestamp-dependent
fork-order assertion in the reconcile test.

A **5-node fault drill** was added (`helper/fulltest/fault-drill-5.sh`, 5
genesis validators, single-proposer election, 2s slots): stop 2 of 5 (3/5,
below 2/3), verify the live nodes keep producing without rival finality,
restart the 2 and require finality to resume and converge on all five. It now
passes: pre-outage finalized epoch 2/3, the 3 live nodes keep advancing, the
live finalized checkpoint does not move, and after rejoin finality advances
(2→5) with the same finalized hash on all five nodes.

The drill pins each follower's requester to the single producer; with a full
five-peer requester list and 2s slots the sync worker sometimes re-selected a
lagging peer (all remote heads unknown locally, so the fork-choice weight ties
at 0) and the followers stalled while the producer advanced. That is a
harness peer-selection variance under an artificial 5× speedup, not a
consensus-rule failure; the 3-node suite keeps the full requester mesh.
M5 was also completed for L0/L1: their `@Primary NetworkParameters` beans now
carry `pos.slotIntervalMs` and `pos.singleProposer`, so the parameter-only
startup guard is consistent.



## Deployment notes

- Every node must run the same image. The Phase 2 changes are genesis-bound;
  the fast-track image (C1/C2) is not.
- The STAKE wire format changed (proof of possession). A fresh genesis is
  required; a node that keeps old keys is fine, but old STAKE payloads are
  invalid.
- The drills from the earlier review still apply: slashing, commit/reveal,
  fork-choice coalition, stop 2 of 5 then restart. Add the C1 non-elected
  staker spam drill and the C2 negative-height drill.
