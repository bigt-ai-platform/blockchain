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

## Not reproduced / deliberately left open

These need a reproduction before a consensus change. They are recorded, not
silently dropped.

| ID | Reason |
|---|---|
| H5 | The competing-branch validator set and "confirmed" flag still come from this node's tables in the paths named by the review. The deterministic ancestry readers already exist; switching the remaining call sites needs a two-store reproduction. |
| H7 | The value-real (v3) leak weight double count in `checkpointStakeSet` was not reproduced; `LeakFinalityDeterminismTest` is green. |
| H10 | A deferred value-real leak re-minting a confiscated bond was not reproduced. |
| H9 (second half) | The "referenced blocks must already be confirmed" precondition is unchanged: it needs an epoch-start-beacon reproduction before it is relaxed. The `addReferenced` queue bug is fixed. |
| M5 | `slotUpperBound` still follows the configured slot interval. Moving it to `NetworkParameters` needs a chain-scoped interval (not just the maximum) and touches every test that runs a faster slot clock. |
| L1 | The redundant live-row spend/EXIT checks were left in place; the output-position guard already covers the spend case, but the EXIT path uses the live row for the slashed flag and needs a chain-derived replacement in the same change. |
| H8 (leak interaction) | The source-regression guard now signs `8→12`; the "leak keeps burning an abstaining validator" liveness drill is still required. |

`M4` (sync trust) is also still open: the sync walk bound/finalized-anchor
rules are not changed in this pass.

## Verification

Run on the change set:

```bash
mvn -q -DskipTests package          # pass
helper/check-layer-deps.sh          # pass
mvn -q -pl bigt-ai-servercore -am -Dtest='net.bigtai.server.service.**.*Test' \
    -Dsurefire.failIfNoSpecifiedTests=false test   # pass
```

`layer0-server` integration tests were **not** run in this environment: the
suite requires PostgreSQL (`DB_HOSTNAME`, `DB_PORT`, `DB_USERNAME`,
`DB_PASSWORD`) and no server was available. The new IT cases in
`ConsensusPhase0HarnessIT` and `StakeInputOwnershipIT` are written but must be
run on the DB-enabled CI before deployment.

## Deployment notes

- Every node must run the same image. The Phase 2 changes are genesis-bound;
  the fast-track image (C1/C2) is not.
- The STAKE wire format changed (proof of possession). A fresh genesis is
  required; a node that keeps old keys is fine, but old STAKE payloads are
  invalid.
- The drills from the earlier review still apply: slashing, commit/reveal,
  fork-choice coalition, stop 2 of 5 then restart. Add the C1 non-elected
  staker spam drill and the C2 negative-height drill.
