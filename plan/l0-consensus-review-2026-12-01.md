# L0 consensus review — 2026-12-01

Second fresh review of L0 consensus after the 2026-11-29 / 2026-11-30
fixes and the gate removal. Findings are reported only where they are new or
where an earlier fix turned out incomplete.

## Decisions

| Decision | Answer |
|---|---|
| Rollout | **Fresh reset.** L0 and ORDER are re-cut from genesis; Phases 1–5 may change rules outright. No activation gate or legacy compatibility path is required. Every node must run the same image and start from the same genesis. |
| Inactivity leak (H3) | **On, value-real (2026-12-02).** The leak reduces the bonded value itself: the validator's bonded output(s) are burned and a replacement bond of the reduced value is minted to the same chain-recorded withdrawal credentials, so the recorded weight and the withdrawable value agree. `CasperService.INACTIVITY_LEAK_ENABLED = true`; the leak tests are enabled. See "H3 — value-real inactivity leak" below. |
| H10 / H11 / K9 (Phase 5) | Design pass recorded in `plan/l0-consensus-review-2026-12-01-phase5-design.md`. No consensus rule is changed by this pass; H11 is a wire-format change and K9 stays an accepted risk until the staging drill. |

## Status

Branch `fix/consensus-review-2026-12-01` from `502bf184f` (main, leak
disabled). Phase 0 is complete: one failing test per Phase 1 finding, all five
observed red before any production change. Each Phase 1 finding then gets one
fix commit that turns its test green.

The H3 value-real leak is the follow-up branch `fix/l0-residuals-h3` from
`a62851c58` (main after H10/K9); it is the only finding whose fix lands outside
that chain.

| ID | Severity | Status |
|---|---|---|
| C1 burned-output respend | Critical | **fixed** (Phase 1) |
| C2 prewarm election cache | Critical | **fixed** (Phase 1) |
| H1 reward voter set anchored on parent | High | **fixed** (Phase 2) |
| H2 bond release as a chain fact | High | **fixed** (Phase 2) |
| H3 inactivity leak | High | **fixed** (`fix/l0-residuals-h3`): value-real leak — bonds are burned and the reduced value re-bonded to the same credentials; enabled unconditionally, reorg revert restored bond-exact |
| H4 fail-closed checkpoint restore | High | **fixed** (Phase 3) |
| H5 peer anchor adoption | High | **fixed** (Phase 3) |
| H6 reorg unwind order | High | **fixed** (Phase 2) |
| H7 parked-source rule per-node flag | High | **fixed** (Phase 1) |
| H8 chain-lock ownership/watchdog | High | **fixed** (Phase 3) |
| H9 finality/reorg shared lock | High | **fixed** (Phase 3) |
| H10 bootstrap window opens on finality lag | High | **fixed** (`fix/l0-residuals-h10-k9`): window closes permanently at the first finalized epoch on the ancestry; missing post-finality snapshot defers. Staging drill remains |
| H11 grindable election seed | High | **fixed** (`fix/l0-residuals-h11-commit-reveal`): real commit–reveal RANDAO carried in the signed attestations; the boundary's pre-boundary ancestry fixes the set and the boundary block is never read |
| H12 side-branch election weights | High | **fixed** (Phase 2) |
| M1 gossip-derived equivocation exclusion | Medium | **fixed** (Phase 2) |
| M2 slash refund vs seized amount | Medium | **fixed** (Phase 4) |
| M3 refund paid to front-run output 0 | Medium | **fixed** (Phase 4) |
| M4 admin stake endpoints | Medium | **fixed** (Phase 4) |
| M5 failed transition retry is not durable | Medium | **fixed** (Phase 4) |
| M6 empty accepted set stalls the beacon | Medium | **fixed** (Phase 3) |
| M7 fail-open spent/finality guards | Medium | **fixed** (Phase 1) |
| M8 slashing evidence seed fallback | Medium | **fixed** (Phase 2) |
| M9 genesis fallback ignores branch slash/exit | Medium | **fixed** (Phase 1) |
| Lower-priority list | Low | **text unavailable** — recorded, not guessed (Phase 5 note) |

## Phase 0 — failing tests (commit `test(l0): phase-0 ...`)

Command (servercore; the `*IT` name is run explicitly because surefire's
default includes are `*Test`):

```bash
mvn -B -pl bigt-ai-servercore test \
  -Dtest='BurnedOutputRespendTest,SpentCheckFailsClosedTest,GenesisFallbackBranchSlashExitTest,ParkedSourceTwoStoreDbTest,PrewarmElectionBypassIT' \
  -Dsurefire.failIfNoSpecifiedTests=false
```

Observed: `Tests run: 7, Failures: 5` — exactly the five Phase 1 findings
(two H7 tests: one red, one green-by-design control).

| ID | Test | Red evidence (before any production change) |
|---|---|---|
| C1 | `BurnedOutputRespendTest.aBurnedOutputCanNeverBeSpentAgain` | `verdict -10` (`NoConflict`): a bond burned with `spenderBlockHash = ZERO_HASH` is accepted as spendable because no block exists for the marker. |
| C2 | `PrewarmElectionBypassIT.anUnelectedSignerIsRejectedWhateverOrderBlocksArriveIn` (real PostgreSQL) | `PROPOSER_SIG_CACHE` contains the beacon after `prewarmBeaconCrypto` ran with the reward parent absent: a positive verdict from the empty election set is cached and reused. |
| H7 | `ParkedSourceTwoStoreDbTest.aConflictParkedSourceIsRefusedOnBothStoresWhateverTheSolidFlagSays` (two PostgreSQL stores) | `X=1 (refused), Y=-10 (allowed)` for the SAME child spend: the rule read the mutable `solid` flag (X parked it, Y had not updated it), not the persisted conflict marker both stores share. |
| M7 | `SpentCheckFailsClosedTest.aStoreErrorDuringTheSpentCheckIsAConflictNotAPermit` | `hasSpentInputs` returns `false` when `getOutputSpentStatus` throws. |
| M7 | `SpentCheckFailsClosedTest.aFinalityGuardErrorDefersTheReorgInsteadOfProceeding` | status `ADOPTED` when `getLastFinalizedCheckpoint` throws: an unreadable finality guard proceeds. |
| M9 | `GenesisFallbackBranchSlashExitTest.aSeedSlashedOnTheAnchorBranchCannotAuthenticateABootstrapBeacon` | returns `true`: a genesis seed slashed by a beacon ON the anchor branch still authenticates a bootstrap beacon. |

## Phase 1 — fixes

### C1 — a burned output can never be spent again

`ServiceBaseConfirmation.spentByOther` (prefetch path) and
`checkSpentByOther` (per-candidate path) treated "no block for the spender
marker" as `NoConflict`. Burned bonds and cancelled slashing mints are marked
spent with `Sha256Hash.ZERO_HASH`, so a re-spend of a confiscated bond was
accepted. A foreign spender that cannot be loaded is now
`ConflictWithParkedSource` (a positive conflict for both `checkChainlength`
modes); `ZERO_HASH` is recognised explicitly.

- Red: `BurnedOutputRespendTest` → `verdict -10`.
- Green: same test → conflict; `mvn -pl bigt-ai-servercore test` green.

### C2 — no election verdict without a stored parent, no caching of an empty set

`storedAncestryAnchor` returns the beacon itself when its reward parent is not
local, so the ancestry active set was empty and `bootstrapProposerOk` fell back
to the genesis seeds — accepting any seed signer — and the positive result was
memoized. `PROPOSER_SIG_CACHE`/`SLOTDATA_CACHE` are also consulted by the live
`checkSolidity`, so the cached result was reused after the parent arrived.

- `SlotService.storedRewardParent` exposes the reward-parent lookup.
- `verifyProposerSignature`, `verifyBeaconSlotData`, `bootstrapProposerOk` and
  `checkFullRewardSolidity` now treat a missing parent as "cannot decide yet"
  (defer / reject, never a bootstrap acceptance).
- `prewarmBeaconCrypto` skips a beacon whose parent is not stored.
- `cachedCheck` takes a `cachePositive` predicate; a positive is memoized only
  when `electionDecidable` (parent stored AND the ancestry-derived set is
  non-empty). Negative verdicts remain uncached.

- Red: `PrewarmElectionBypassIT` → `PROPOSER_SIG_CACHE` contains the out-of-order
  beacon (cached positive from the empty set).
- Green: cache stays empty; after the parent is stored the unelected signer is
  rejected.

### H7 — the parked-source rule is chain-derived

`creatingBlockParked` read `BlockEvaluation.solid`, a local flag set
asynchronously by conflict detection and reset by rehabilitation. Two nodes
holding the same chain could judge the same child spend differently. The rule is
now derived from the **persisted conflict marker**, `blocks.chainlength < -1`,
which conflict resolution writes on every node:
`ServiceBaseConfirmation.ConflictChainlength = -2` is stored by the candidate
conflict path (`hasSpentInputs`) and by `updateChainlengthConflicts` alongside
`solid`.

`-1` keeps its existing meaning ("stored, not referenced by a beacon yet"), so
the threshold is strictly below `-1`. That distinction matters: an
**unreferenced** source must stay spendable — the bridge's permissive peg-in
blocks and transaction chains inside the approval window legitimately spend
outputs that no beacon has referenced yet. Only a *conflicted* source is
refused. The batched prefetch reads the marker from the `blocks` join
(`OutputSpentStatus.sourceChainlength`) and the per-candidate path reads the
creating block's evaluation; an unreadable source fails closed (M7).

- Red: `ParkedSourceTwoStoreDbTest` (two real PostgreSQL stores, same persisted
  marker, `solid = -1` on X and `2` on Y) → `X=1 (refused), Y=-10 (allowed)`.
- Green: both refuse the conflict-parked source and both allow a source with
  `chainlength = -1` (unreferenced) or confirmed; the bridge suite
  (`BridgeServiceTest`, 20 tests) is the control for the unreferenced case.
- The spender is resolved BEFORE the source gate, so a real foreign spend still
  reports its own chainlength (keeps the H-4 per-claimant ordering).
  `ConflictCacheClaimantTest` now stores the fabricated source block
  (chainlength `-1`); its assertion (per-claimant cache key) is unchanged.

### M7 — an error is not permission

- `ServiceBaseConfirmation.hasSpentInputs` caught a store failure and returned
  `false` ("nothing spent"). It now logs and returns `true`: refuse the block
  and retry, never confirm it without the check.
- `ServiceVerifyReward`'s monotone-finality guard swallowed every exception and
  continued to the unwind. It now returns `ReorgOutcome.DEFERRED`: a reorg that
  cannot prove it stays above finality is not adopted.

- Red: `SpentCheckFailsClosedTest` → spent check `false` on a throwing store;
  finality guard `ADOPTED` on a throwing checkpoint read.
- Green: both fail closed (`true` / `DEFERRED`).

### M9 — the genesis fallback reads the branch ledgers

`genesisSeedDeposits` filtered only `refundLock` rows, so a genesis seed that
had been slashed (or exited) by a beacon on the very branch being extended
still authenticated a bootstrap beacon. It now takes the stored ancestry anchor
and removes seeds for which `StakeService.isSlashedOnAncestry` or
`isExitedOnAncestry` is true — the same predicates the active-set read uses,
including the position-ledger fallback. A null anchor yields no seeds.

- Red: `GenesisFallbackBranchSlashExitTest` → a seed slashed by the anchor
  beacon still authenticated (`true`).
- Green: `false`; the non-slash/sibling-branch control is covered by
  `AnchorStakeReadDbTest.branchLedgersDoNotLeakOntoTheAnchor`.

### H7 follow-up verification

The first H7 implementation ("source block confirmed") passed its own test but
broke existing permissive-block flows: `BridgeServiceTest` failed
`testRoundTripConservesValueExactly` and `testPegOutReplayCannotDoubleRelease`
(the peg-in block is unreferenced when the release spends its vault output).
The rule was corrected to the conflict marker described above.

```bash
mvn -q -pl bigt-ai-servercore test   # 0  (436 tests, 19 skipped)
mvn -q -pl layer0-server -Dtest=BridgeServiceTest ... test  # 0  (20 tests)
mvn -B verify                        # BUILD SUCCESS
```

## Phase 1 — verification

Branch commits (oldest first): `00c4bfa19` Phase 0 tests, `7164c2da4` C1,
`4893c5e50` PoSTest leak fixture, `378c4964e` C2, `49b814f2e` H7,
`a071f85dc` M7, `8c7e885f5` M9, `7de95217b` Phase 1 close-out. Pushed to
`origin/fix/consensus-review-2026-12-01`; not merged.

```bash
mvn -q clean -DskipTests install                 # 0
mvn -q -pl bigt-ai-servercore test               # 0  (436 tests, 19 skipped)
mvn -B -q -pl layer0-server -am \
  -Dtest='PoSTest,SyncForkTest,StrictFinalityThresholdIT,LateInclusionFinalityIT,ElectionSnapshotActivationIT,ConfirmedReferenceConflictIT,GenesisGateMatrixIT,AnchorStakeReadDbTest,SideBranchBeaconValidationIT,BeaconCommitmentBindingIT,ConsensusPhase0HarnessIT' \
  -Dsurefire.failIfNoSpecifiedTests=false test    # 0  (110 tests, 3 skipped)
helper/check-layer-deps.sh                       # layer-dependency guard: OK
```

Skipped tests: 19 in servercore (includes the four `@Disabled` H3 leak
classes) and 3 in layer0 (the two `ConsensusPhase0HarnessIT` C2/C3 design gates
and the PoSTest leak assertion disabled in `4893c5e50`). No existing assertion
was weakened: the only fixture change outside the new tests is
`ConflictCacheClaimantTest` storing its fabricated source block with chainlength
`-1`, because H7 now reads the source block's persisted conflict marker. The
H7 follow-up also fixed the `BridgeServiceTest` regression that the first
attempt (treating every unconfirmed source as parked) caused: 2 failures → 20/20
green with the `chainlength < -1` rule.

## Phase 2 — fixes

### H1 — the reward voter set and election set are parent-anchored

`CasperService.votersForEpoch(epoch, store, slotsPerEpoch)` walked
`getMaxConfirmedReward()`, i.e. this node's confirmed tip. The proposer and the
verifier therefore derived different voter sets for the SAME epoch-start
beacon whenever their tips differed by one confirmed beacon: the fee split
computed by the proposer was rejected by every lagging node. The election set
had the same shape — `ServiceBaseCheck.validatorsForEpoch` started the boundary
walk at the block under check (and fell back to `storedAncestryAnchor`, which is
the block itself when the parent is absent), while the proposer used a fresh
confirmed-tip read rather than the parent it actually builds on.

- `CasperService.votersForEpoch(epoch, Sha256Hash ancestryTip, store,
  slotsPerEpoch)` walks `includedAttestationsFrom(ancestryTip)`.
- `SlotService.rewardVotersFor(beacon, store, slotsPerEpoch)` resolves the
  beacon's stored reward parent and uses that as the anchor; both the proposer
  (`proposeBeaconBlock`) and the verifier (`ServiceBaseCheck` epoch-reward
  split) call it. The split's validator list is the parent-anchored
  `selectionValidators`/`validatorsForEpoch` list, no fresh tip read.
- `ServiceBaseCheck.validatorsForEpoch` resolves `storedRewardParent(block)` up
  front and anchors the snapshot boundary and the bootstrap fallback on it; no
  parent means an empty set (the caller defers, C2).
- A missing parent in the reward split defers on the beacon's
  `prevRewardHash` instead of recomputing from the wrong chain.

- Red (`RewardVoterSetAnchoredOnParentTest`, before the fix):
  `Tests run: 2, Failures: 2`. A validator that attested only above the parent
  was included in the parent beacon's set:
  `expected <[A]> but was <[A, B]>`; the two-tip test failed the same way
  (`a node one beacon ahead must compute the SAME reward voter set`).
- Green: both tests pass, and the full servercore suite is
  `438 tests, 0 failures, 19 skipped`.

### H2 — bond release is evaluated at the spending block's height

Two node-local reads decided a chain question:

- **Release bound.** `ServiceVerifyReward.finalizedChainEpoch` read
  `CasperService.getLastFinalizedCheckpoint(store)` — this node's counted
  finality. Two nodes confirming the same beacon released different tranches.
  It is now `SlotService.finalizedEpochNearChainEpoch(newChainlengthBlock, …)`:
  finality derived from the confirming beacon's own embedded attestations (the
  same bound used to close the bootstrap window). No local `ckpt_`/`fseed` row
  is read. A missing ancestry-final epoch means no release this batch (delayed,
  never unrevertible).
- **Spend guard.** `StakeService.isGuardedBondOutput` answered "is the stake row
  in this node's table". A node whose tip had passed the release had deleted the
  row, so the same spend below the release height validated differently. The
  guard now takes the spending block's chain epoch
  (`StakeService.evaluationEpoch`) and compares it with the chain-derived
  release epoch: the deterministic tranche writes a per-outpoint
  `withdraw/bondrel_<block>_<tx>_<index>` marker (the row's
  `withdrawableEpoch`, a confirmation-time chain fact) before deleting anything.
  `ServiceBaseCheck` uses `isGuardedBondOutputAtPosition`; mempool admission
  keeps the node-local form (not consensus).

- Red (`BondReleaseFinalityHeightDbTest`, PostgreSQL, before the position-aware
  guard): `Tests run: 1, Failures: 1` —
  `at its own release height the chain verdict is releasable … expected: <false>
  but was: <true>`. The old guard kept the bond locked while the row was
  present.
- Green: both directions pass — a release valid at its own height but not at the
  tip is accepted, and a release valid at the tip but above the spending height
  is still refused. Full servercore suite `439 tests, 0 failures, 19 skipped`;
  layer0 `PoSTest` (59), `ConsensusPhase0HarnessIT` (26), `BridgeServiceTest`
  (20) and the consensus/finality set green.

### H6 — every chain is unwound highest-first

`ServiceBaseConfirmation.unconfirmBlocksSorted` sorted the unwind set
**ascending** by DAG height, and `ServiceVerifyReward.handleNewBestChainInternal`
only used a descending order on the ORDER chain (L0 sorted ascending). A parent
could therefore be unwound before its child: the child's revert then ran after
the outputs/state it depends on had been released, and side/batch chains were
interleaved by insertion order.

- `unconfirmBlocksSorted` sorts descending by height, hash tie-break.
- `ServiceVerifyReward` sorts `oldBlocks` descending on every chain (the
  ORDER-only special case is gone).
- `PosTransitionService.applyUnconfirmed` already unwinds its transition set in
  descending chainlength order; it now receives the same descending set.

- Red (`L0ReorgUnwindOrderTest`, observing `unconfirmBlocksSorted`'s actual
  call order): `Tests run: 2, Failures: 2` — a parent/child pair came out
  parent-first, and two interleaved forks produced `1 -> 1 -> 2 -> 2` (the walk
  goes back up the DAG).
- Green: child-before-parent for both forks, never ascending.
  Full servercore `441 tests, 0 failures, 19 skipped`; layer0 `PoSTest` (59),
  `SyncForkTest` (9), `ConsensusPhase0HarnessIT` (26), `BridgeServiceTest` (20)
  and the consensus/finality set green.

### H12 — branch weight is read from stored blocks/outputs

`DatabaseFullBlockStore.branchBondAmount` already summed the bond rows
confirmed on the anchor, but fell back to `record.getAmount()` whenever no bond
row was confirmed — including the legacy/genesis shape with no `stake_bonds`
rows at all. That amount is this node's mutable aggregate: a top-up applied
locally (with no branch block/output carrying it) changed the election weight on
one node and not another.

- When no bond row is confirmed, the weight is derived from the STAKE
  transaction's bonded output (output 0) stored on the branch
  (`bondedOutputAmount`). If the block/transaction is unavailable the weight is
  zero, never the local aggregate.
- A genesis identity with no block keeps its genesis amount (configured seed
  first, seeded row second) — there is no block/output to read.

- Red (`SideBranchWeightDbTest`, PostgreSQL, two identical stores and a
  local-only `updateStakeDepositAmount` on one): `Tests run: 1, Failures: 1` —
  `a local-only stake-table mutation must not change the branch weight:
  expected: <32000000000> but was: <96000000000>`.
- Green: both stores weigh the branch at the stored STAKE output; the mutation
  does not move it. `AnchorStakeReadDbTest` (re-staked seed identity) stays
  green. Full servercore `442 tests, 0 failures, 19 skipped`; layer0 `PoSTest`
  (59), `ConsensusPhase0HarnessIT` (26), `SyncForkTest` (9), `BridgeServiceTest`
  (20) and the consensus/finality set green.

### M1 — only chain-visible equivocation excludes stake

`CasperService.votedStakeFromChain` excluded a validator when
`chainEquivocators(included)` flagged it **or** `isEquivocator(epoch, vkey,
store)` did. The second predicate reads the `eq_` registry, which the gossip
receive path (`processAttestation` → `noteVoteTarget`) also populates and
persists. A conflict that only one node heard about therefore removed that
validator's stake from that node's justification count: two nodes with the same
chain disagreed about the same checkpoint.

- A separate CHAIN-EVIDENCE registry (`ceq_<epoch>_<pubkey>`) is written only
  from `chainEquivocators(included)` at the finality evaluation
  (`recordChainEquivocators`). Counting uses `chainEq` (the live ancestry) or
  `isChainEquivocator` (the durable chain marker), never `isEquivocator`.
- The gossip registry/`eq_` markers remain for fork-choice/observability; they
  no longer decide consensus stake.

- Red (`EquivocationExclusionTest.gossipOnlyEquivocationCannotStopJustification`):
  two validators with a gossip-only conflict → `expected: <true> but was:
  <false>` (the checkpoint failed to justify because 20 of 50 stake was
  dropped).
- Green: the same beacon justifies. The three existing exclusion tests were
  re-fixtured to put the conflicting pair **on chain** (or seed the `ceq_`
  marker) with their assertions unchanged; `chainWalkDetectsConflictingEmbeddedVotes`
  still proves the chain walk persists `eq_` for observability.
  Full servercore `443 tests, 0 failures, 19 skipped`; layer0 `PoSTest` (59),
  `ConsensusPhase0HarnessIT` (26), `SyncForkTest` (9), `BridgeServiceTest` (20)
  and the finality set green. (One combined-set PoSTest run showed a
  pre-existing order-dependent LMD-weight NPE; it passed both in isolation and
  on rerun of the identical set, and is unrelated to this change.)

### M8 — slashing evidence fails closed when the chain seed is missing

`StakeService.expectedProposerPubkeyForEvidence` derived the proposer with
`RandaoService.seedForAncestry(seedAnchor, …)`, which falls back to
`selectionMixForSlot` — the node-local `randao/fseed` checkpoint — when the
ancestry walk cannot reach the seed boundary. It also substituted the node's
confirmed tip for a container with no ancestry anchor. Two nodes at different
local finality could therefore authenticate different proposers for the same
proposal-equivocation proof.

- A container with no ancestry anchor returns {@code null} (fail closed); the
  confirmed-tip substitution is gone.
- The seed is the ancestry boundary itself
  (`RandaoService.boundaryHashForAncestry`); a missing boundary returns
  {@code null} instead of the local `randao/fseed` fallback.

- Red (`SlashingEvidenceSeedFallbackTest`, missing chain seed + a local
  `randao/fseed` + a shared evidence snapshot):
  `expected: <null> but was: <local-seed-derived pubkey>`.
- Green: the missing-seed case returns {@code null}; the control with a
  derivable ancestry boundary authenticates the proposer elected by the
  boundary hash (not by the local seed). `EvidenceSeedFromContainerTest` stays
  green. Full servercore `445 tests, 0 failures, 19 skipped`; layer0 `PoSTest`
  (59), `ConsensusPhase0HarnessIT` (26), `SyncForkTest` (9), `BridgeServiceTest`
  (20) and the finality set green.

## Phase 2 — verification

Branch commits (Phase 2, oldest first): `7a90cd47a` H1, `b56aa9bff` H2,
`5cc923850` H6, `68488ea3d` H12, `29182707a` M1, `c2d7e1ef8` M8. Not merged to
main.

```bash
mvn -B verify                      # BUILD SUCCESS (all modules)
helper/check-layer-deps.sh         # layer-dependency guard: OK
mvn -B -pl bigt-ai-servercore test # 445 tests, 0 failures, 19 skipped
# layer0 consensus set (PoSTest, SyncForkTest, StrictFinalityThresholdIT,
# LateInclusionFinalityIT, ElectionSnapshotActivationIT,
# ConfirmedReferenceConflictIT, GenesisGateMatrixIT, SideBranchBeaconValidationIT,
# BeaconCommitmentBindingIT, ConsensusPhase0HarnessIT):
#   110 tests, 0 failures, 3 skipped
```

Skipped tests are the four `@Disabled` H3 leak classes (servercore) and the
three design-gate/leak assertions in layer0 — unchanged from Phase 1. No
existing assertion was weakened: the M1 commit re-fixtured three
equivocation tests to put the conflicting pair on chain (and to seed the
chain-evidence marker) because the old fixtures relied on gossip-only evidence
that M1 makes non-consensus; the assertions themselves are unchanged.

## Phase 3 — fixes

### H4 — checkpoint restore is fail-closed

`CasperService.restoreState()` cleared the checkpoint map first and copied every
`ckpt_` row into it. A malformed row aborted the copy (the generic catch left a
partial/empty map), a row naming a block this node does not have was accepted as
finality, a block from a later epoch was accepted, two independently validated
rows could splice a fork, and a weaker row replaced a live finalized anchor. At
boot that silently restarted finality from genesis or from an unverifiable
checkpoint.

- Each row is now parsed strictly (`hash,justified,finalized`, 32-byte hash,
  boolean flags, `finalized ⇒ justified`), its block must exist locally, an
  epoch-0 row must be the genesis root, and a block whose stored chainlength is
  in a later epoch is rejected.
- A finalized restored checkpoint must descend from the finalized checkpoint
  already accepted; otherwise it is rejected.
- A same-epoch live finalized checkpoint is never replaced by a weaker or
  conflicting row.
- If the store contains checkpoint rows but none is verifiable, the live anchor
  is kept (not reset to genesis). A clean store (zero rows) still clears the
  map, so reload stays idempotent.
- `AttestationStallReproIT.voteBelowJustifiedCheckpointIsStillRejected` used a
  fabricated hash that was never stored; the fixture now persists the real
  epoch-2 boundary block it built. Assertions are unchanged.

- Red (`CasperRestoreFailClosedTest`, before the fix): `Tests run: 6,
  Failures: 5`. Malformed row → finality epoch `0` (was 2); missing block → row
  accepted as finality; later-epoch block accepted for epoch 1; non-ancestor
  epoch 2 accepted as finality (`expected: <1> but was: <2>`); weaker row
  erased the live finalized anchor (`expected: not <null>`). The valid-restore
  control already passed.
- Green: all six pass; servercore `451 tests, 0 failures, 19 skipped`; layer0
  `FinalitySurvivesRestartIT`, `ReorgFinalityGuardIT`, `SyncForkTest`,
  `StaleBacklogIT`, `AttestationStallReproIT`, `ConsensusPhase0HarnessIT`
  (53 tests, 0 failures, 2 skipped).

### H5 — a peer anchor is adopted only when our chain derives it

`CasperService.adoptFinalizedAnchor` verified the peer hash with
`ensureCheckpoint(epoch, store)`. While an epoch boundary is not yet derivable
(the confirmed tip still sits on it), `ensureCheckpoint` returns a TRANSIENT
checkpoint that carries the PREVIOUS epoch's cached hash. A quorum of peers
claiming `(epoch E, previous boundary)` therefore finalized E at a block that is
not E's boundary at all.

- Adoption now requires `epochBoundaryHash(epoch, store)` to be non-null and
  equal to the advertised hash, the derived boundary to be locally confirmed,
  the epoch not to exceed local justification, and the anchor to descend from
  the finalized anchor this node already holds. `ensureCheckpoint` is only used
  afterwards to install the already-verified canonical checkpoint.

- Red (`AdoptAnchorTest`, before the fix): `Tests run: 3, Failures: 1` — with
  the confirmed tip at chainlength `slotsPerEpoch` (epoch 1's boundary still
  underivable), `adoptFinalizedAnchor(1, genesisHash)` returned `true` and
  finalized epoch 1 at genesis. The mismatching-anchor control was green.
- Green: the underivable case and the forged-hash case are refused; a
  chain-derived boundary is still adopted. `PeerEpochBoundTest` and
  `FinalizedAnchorQuorumTest` stay green (17 tests across the four classes).

### H8 — the chain lock belongs to the operation that took it

`BlockStoreService.releaseChainLock` trusted only a thread-local depth and then
deleted the `lockobject` row. A driver whose lease had been reaped and replaced
by another operation (another node, or a second owner on the same thread) still
deleted the NEW owner's row. Separately, a row timestamped in the future could
never satisfy `locktime < now - lease`, so a skewed/corrupt lease wedged every
chain pass forever.

- The held entry now carries an owner token (the lease timestamp this call
  wrote). `releaseChainLock(store, id, token)` only deletes when the stored row
  still carries that token; a foreign release is a no-op. The nested
  initial-sync reentrancy keeps sharing one token/depth.
- `runWithChainLock` releases by token, so a late release after a takeover can
  never delete the new owner's row.
- A lease more than one full window in the FUTURE is treated as corrupt and
  reaped, so an impossible timestamp cannot block progress permanently; an
  ordinary expired lease is still replaced as before.
- `ChainLockReleaseTest` now uses a stateful lockobject mock (select reflects
  insert/delete); its assertions are unchanged.

- Red (`ChainLockOwnershipTest`, before the fix): `Tests run: 3, Failures: 2` —
  after a second owner replaced A's expired lease, A's late release deleted the
  new row (`expected: not <null>`), and a future-dated lease never became
  acquirable (`expected: <true> but was: <false>`). The foreign-thread control
  was green.
- Green: both pass, the foreign-thread control stays green, and the existing
  `ChainLockReleaseTest` (3) plus `InitialSyncChainLockDbTest` (4, real
  PostgreSQL) stay green.

### H9 — finality and reorg/unwind share one chain-state lock

Finality wrote through `CasperService.checkpointLock`, while the reorg guard,
unwind and reconnect ran with no shared monitor. A reorg could therefore
unconfirm a block while finality was being written for it: the finalized anchor
then named history the node was actively reverting.

- New chain-agnostic `net.bigtai.server.service.ChainStateLock` (a process-wide
  monitor). `CasperService.checkpointLock` is that monitor;
  `ServiceVerifyReward.handleNewBestChainAttempt` holds it across the
  finality guard, unwind and reconnect; `ServiceBaseConfirmation
  .unconfirmBlocksSorted` holds it for every unwind (reentrant, so the reorg
  path can nest). The lock is deliberately static: servercore constructs both
  services manually in tests/tools, where Spring bean identity is unavailable.

- Red (`ReorgFinalityRaceTest`, before the fix): the finality control passed,
  and `anUnwindCannotRunWhileFinalityHoldsTheChainLock` failed —
  `a reorg unwind must not run while finality is being written ==> expected:
  <false> but was: <true>` (the unwind completed while the finality monitor was
  held).
- Green: the unwind waits for the finality monitor and proceeds after release;
  the finality write still serializes on the same monitor. `StaleCheckpointRepairTest`
  and `L0ReorgUnwindOrderTest` stay green.

### M6 — an empty accepted reference set still advances the beacon

`verifyRewardChainConfirmReferenced` removed every reference the conflict gate
flagged and then did `if (allApprovedNewBlocks.size() <= 1) return;`. The beacon
itself is always in that set, so "empty accepted set" silently meant "return
without confirming the beacon": the head stayed put, the next proposal
referenced the same unusable block again, and the reward chain stalled.

- The early return is gone. Dropping references never makes the beacon invalid;
  the beacon confirms with an empty accepted set (logged), and only the flagged
  references are left unconfirmed.
- The beacon-solidity probe is extracted to the protected
  `checkBeaconSolidity` seam so the empty-set contract can be unit-tested without
  a full chain fixture (behaviour unchanged).

- Red (`EmptyAcceptedSetBeaconTest`, with the gate forced to flag the beacon's
  only reference and before removing the early return): `Tests run: 1,
  Failures: 1` — `the beacon must confirm with an empty accepted set instead of
  stalling the chain ==> expected: <true> but was: <false>`; the forced
  reference was correctly not confirmed.
- Green: the beacon is confirmed, the conflicting reference is not, and the
  other confirm-path tests (`SettlementVetoConfirmationTest`,
  `ConfirmedReferenceConflictIT`, `SyncForkTest`) stay green.

## Phase 3 — verification

Branch commits (Phase 3, oldest first): `50af1d3c6` H4, `8b5cb41c9` H5,
`f44cc98e4` H8, `64bf80d9d` H9, `2d5480c8d` M6. Not merged to main.

```bash
mvn -q clean -DskipTests install             # 0
mvn -B verify                                # BUILD SUCCESS (all modules)
helper/check-layer-deps.sh                   # layer-dependency guard: OK
mvn -B -pl bigt-ai-servercore test           # included in verify: 460 tests,
                                             # 0 failures, 19 skipped
# layer0 in verify: 204 tests, 0 failures, 10 skipped
```

Red/green per finding (all observed before the production change except M6's
testability seam, which does not change behaviour):

| ID | Test | Red (before) | Green |
|---|---|---|---|
| H4 | `CasperRestoreFailClosedTest` | 6 run, 5 failures: malformed row reset finality to genesis; unknown/later-epoch/non-ancestor rows accepted; a weaker row erased the live anchor | 6/6 |
| H5 | `AdoptAnchorTest` | 3 run, 1 failure: epoch 1 finalized at genesis while its boundary was underivable | 3/3 |
| H8 | `ChainLockOwnershipTest` | 3 run, 2 failures: a reaped holder deleted the new owner's row; a future-dated lease was never reaped | 3/3 |
| H9 | `ReorgFinalityRaceTest` | 2 run, 1 failure: the unwind completed while the finality monitor was held | 2/2 |
| M6 | `EmptyAcceptedSetBeaconTest` | 1 run, 1 failure: the beacon did not confirm when its only reference was dropped | 1/1 |

Skipped tests are unchanged: 19 in servercore (the four `@Disabled` H3 leak
classes plus the pre-existing skips) and 10 in layer0. Existing assertions were
not weakened. Fixture changes: `AttestationStallReproIT` now persists the real
epoch-2 boundary block instead of a fabricated hash (H4 makes an unverifiable
checkpoint row non-consensus), and `ChainLockReleaseTest` uses a stateful
lockobject mock so select reflects insert/delete (H8 release verifies the owner
token; assertions unchanged).

The first M6 end-to-end attempt (parked-loser child reference) passed before the
fix because save-time conflict detection had already marked the reference
invalid, so the gate skipped it instead of flagging it. The finding was
reproduced at the decision point by forcing the gate to flag the beacon's only
reference; that test is red before the early return is removed. This is recorded
here rather than claiming a broader end-to-end reproduction.

## Phase 4 — fixes

### M2 — a slash refund is clamped to what the ledger actually seized

`StakeService.mintSlashingRefund` computed the refund as
`stake.getAmount() - penalty`. `stake_deposits.amount` is the aggregate the
validator set reads; the amount **seized** by `confiscateBond` is the sum of the
bond outputs the slash actually burned. The aggregate can carry value no bond
output describes (a genesis base, or a bond set a sync re-derived later), so the
old formula minted more than the confiscation removed — the slashed validator
recovered value that was never at risk.

- `mintSlashingRefund` now takes the seized amount and mints
  `seized - penalty`; both call sites pass the value `confiscateBond` returned.
  `penalty` is already clamped to `seized` by `applySlashingBlock`, so the
  refund is zero for a fully correlated slash and for a seed with no bonded
  output.

- Red (`SlashRefundClampTest.aClampedSlashRefundsOnlyWhatWasSeized`, real
  PostgreSQL, aggregate 64 BIG / bond set 32 BIG):
  `refund=60000000000 seized=32000000000 penalty=4000000000` — the refund was
  `64 - 4`, i.e. 28 BIG above what was seized.
- Green: the mint and the refund lock both record `28 BIG`; the no-op seed slash
  mints nothing and creates no lock.

### M3 — the refund pays the recorded depositor, not output 0

`StakeService.bondedOutputScript` read output index 0 of the STAKE transaction
and minted the refund to that script. The bonded output is the first BIG output,
which may be at another index, and output 0 can carry an unrelated token paid to
a third party. That party then received the slashed validator's refund.

- The payee is now derived from the chain-recorded owner: the deposit's
  withdrawal credentials (a 20-byte owner hash, or a legacy public-key
  credential hashed to its P2PKH owner). Output 0 is never consulted. Without
  credentials the bonded output is resolved at the bond set's recorded index
  (`stake_bonds.outputindex`), then the STAKE transaction's first BIG output,
  and only then the depositor's own key hash.

- Red (`RefundPayeeTest.theRefundPaysTheRecordedDepositorNotOutputZero`, real
  PostgreSQL, output 0 = unrelated token to an attacker, bonded BIG output at
  index 1): the minted refund address was the attacker's, not the depositor's
  (`expected: <depositor address> but was: <attacker address>`).
- Green: the refund address and script are the depositor's; the attacker's
  output 0 cannot be the payee.

### M4 — admin stake endpoints fail closed

`BaseDispatcherController` already required `X-Api-Key` for
`stakeDeposit`, `activateValidator`, `processWithdrawal` and `setValidatorKey`,
but only when `server.apiKey` was configured. The default is blank, and on such a
node any remote client could stake, activate or withdraw.

- `checkApiKey` is now fail-closed. A configured key must be presented
  (constant-time compare). With no key configured, only a **direct** loopback
  caller (the local operator) is allowed; `X-Forwarded-For` is ignored so a
  proxy header cannot turn a remote caller into the local admin. A proxy in
  front of a loopback listener therefore requires `server.apiKey`.
- The `ServerConfiguration` startup warning and field documentation match the
  new behaviour.

- Red (`AdminStakeAuthTest.anUnauthenticatedStakeMutationIsRejectedWhenNoApiKeyIsConfigured`):
  the unauthenticated `activateValidator` call reached the handler
  (`expected a response ... but was: <null>` — no 403 was written).
- Green: the call is refused with 403 and the handler is not invoked; a
  configured key still authorizes the call; a wrong/missing key is refused; a
  read-only command and a direct loopback call still work. The pre-existing
  configured-key guard is proven by the second test (recorded as "already
  fixed" for that half).

### M5 — a failed PoS transition is retried durably

`PosTransitionService.applyTransition` caught every exception from
`applyStakeBlock` / `applySlashingBlock` / `applyExitBlock`, logged it and
returned. The block was not necessarily referenced by a later confirming beacon,
so the transition was never retried: after a restart the deposit, slash or exit
never applied.

- A failed transition now writes a pending `postx` row carrying the chain facts
  (`chainlength`, chain epoch, transition block hash, confirming beacon hash).
  Every confirm batch drains those rows into the same chainlength-ordered
  stream, reusing the stored epoch and beacon so the retry reproduces the
  original chain facts rather than this node's tip. Success clears the pending
  row and writes the existing per-block applied marker, so a retry is
  exactly-once even across a restart.

- Red (stash the production change; `TransitionRetryDurabilityTest`): after the
  injected failure the durable pending set was
  `expected: <1> but was: <0>` — the failure existed only in the log.
- Green: the pending row is present; a fresh `StakeService` over the same store
  (the restart) drains it, applies the deposit once (amount unchanged, one bond,
  applied marker present), clears the pending row, and a second drain is a
  no-op.

## Phase 4 — verification

Branch commits (Phase 4, oldest first): `7a6895bf4` M2, `64eb57583` M3,
`5f2ef22cf` M5, `d02b194a3` M4. Not merged to main.

Red evidence (all observed before the production change; M5 was observed by
stashing only the `PosTransitionService` change and re-running the same test):

| ID | Test | Red (before) | Green |
|---|---|---|---|
| M2 | `SlashRefundClampTest` | 2 run, 1 failure: `refund=60000000000 seized=32000000000 penalty=4000000000` | 2/2 |
| M3 | `RefundPayeeTest` | 1 run, 1 failure: refund paid the attacker's output-0 address | 1/1 |
| M4 | `AdminStakeAuthTest` | 3 run, 1 failure: unauthenticated call reached the stake mutation (no 403) | 4/4 |
| M5 | `TransitionRetryDurabilityTest` | 1 run, 1 failure: durable pending set `0` after the injected failure | 1/1 |

```bash
mvn -q clean -DskipTests install             # 0
mvn -B verify                                # BUILD SUCCESS (all modules)
helper/check-layer-deps.sh                   # layer-dependency guard: OK
mvn -B -pl bigt-ai-servercore test           # included in verify: 468 tests,
                                             # 0 failures, 19 skipped
# layer0 in verify: 204 tests, 0 failures, 11 skipped
```

Per-module verify totals: core 471 (8 skipped), servercore 468 (19),
bridge 16, evm 27, layer0 204 (11), l1-order 185 (8), l1-contract 5,
l1-payment 3, l1-social 60 — all green.

Skipped tests: servercore's 19 are unchanged (the four `@Disabled` H3 leak
classes plus the pre-existing skips). Layer0 gained one skip relative to
Phase 3: `PoSTest.testDutyProtectionAcrossRestart` aborted on its own
wall-clock assumption ("the wall-clock slot moved past the assigned slot during
setup") after the suite ran 67 s; it is a pre-existing time-based assumption,
not a weakened assertion, and the test ran green in the targeted PoSTest run.
No existing assertion was changed.

Residuals:

- M4 keeps a documented local-operator exception: with no `server.apiKey`, a
  direct loopback caller may still mutate stake. A deployment that fronts the
  node with a loopback reverse proxy must configure `server.apiKey`; a remote
  caller is never authorized by the exception.
- M5 retries a permanently failing transition on every confirm batch (one warn
  line per attempt). That is deliberate: a transient store failure is much more
  likely than a permanently inapplicable block (invalid blocks return early
  without throwing), and losing the transition was the original defect.
- M2/M3 tests and M5 run against real PostgreSQL scratch databases and skip when
  none is reachable (the existing DB-test convention).

## Phase 5 — design pass (docs only)

Phase 4 is complete. Phase 5 is recorded in
`plan/l0-consensus-review-2026-12-01-phase5-design.md`:

- **H10** — the bootstrap window must close permanently at the first finalized
  epoch on the ancestry (not reopen because the local finality view lags), and a
  post-finality beacon with no boundary snapshot must defer. Implementation and
  a finality-stall drill remain.
- **H11** — real RANDAO via commit–reveal with a fixed reveal window, missing
  reveals slashable, and the finalized checkpoint hash mixed in. This is a
  wire-format/slashing change; it is not implemented in this pass.
- **K9** — hybrid fork-choice gate (> 1/2 validators AND > 1/2 stake) is the
  recommended near-term rule; it stays an accepted risk in `bug.md` until the
  staging drill.
- **Lower-priority list** — the review text was not supplied; it is recorded as
  unavailable rather than guessed.
- **H3** is FIXED in the follow-up branch `fix/l0-residuals-h3`: the leak is
  value-real and enabled. See the H3 section below.



## H3 disable (historical commit `502bf184f`)

Kept for the record; superseded by the value-real leak below.

- `CasperService.INACTIVITY_LEAK_ENABLED = false`; `applyInactivityLeak` and
  `retryPendingInactivityLeaks` no-op while disabled, and
  `PosTransitionService` no longer schedules leak operations.
- `bug.md` keeps the value-real requirement as the gate for re-enabling.
- `LeakTopUpSlashTest`, `LeakTopUpSlashDbTest`, `LeakDeferralOrderTest`,
  `LeakFinalityDeterminismTest` are `@Disabled` with the decision reason; they
  are re-enabled with the value-real leak.

## H3 — value-real inactivity leak (2026-12-02, `fix/l0-residuals-h3`)

Commit `fix(l0): H3 make the inactivity leak reduce the bonded value` (+ this
docs commit). Fresh genesis: no activation gate, no legacy fallback, same image
on every node.

**What changed.** `CasperService.applyInactivityLeak` computes the reduction as
before (per-epoch basis delta, clamped to the current row) and then, for a
validator with a bond set:

1. clamps the reduction to the value the bonds actually hold
   (`min(applied, sum(bonds))`), so the non-bonded part of an aggregate (a
   genesis/config base) is never leaked and no value is minted that the bond did
   not hold;
2. burns every bond output with the C1 `ZERO_HASH` spender marker (the same
   burn the slashing confiscation writes — never a real block hash) and removes
   those bond rows by exact outpoint (`BlockStoreInterface.deleteStakeBond`,
   added for this; never pubkey-scoped, so a later top-up's bond survives);
3. mints a replacement bond of the reduced value at a deterministic store-level
   outpoint — `leakMintTxHash(epoch, pubkey)` in the boundary beacon, output 0,
   the slashing-refund pattern — paying the chain-recorded withdrawal
   credentials (falling back to the burned bond output's script, then the
   validator key hash, never output 0 of the STAKE tx);
4. writes the replacement into `stake_bonds` and announces the boundary beacon
   in the stake-confirmation ledger, so the ancestry-derived election weight
   (H12/N4) reads the reduced bond value instead of falling back to the original
   deposit output;
5. applies the same delta to the aggregate, so the recorded weight and the
   bonded value agree at exit. Withdrawal deletes the bond rows and releases the
   replacement UTXO: the validator can withdraw only the reduced value.

The aggregate keeps its original (earliest-bond) identity: repointing it at the
beacon mint would make `bondedOutputAmount` unreadable and zero a pre-boundary
ancestry read. `getStakeBondByOutput(mintBlock, mintTx, 0)` resolves the
replacement for the spend guard and the release marker.

**Crash safety.** The leak record is written before any burn/mint and now
carries the full swap plan: `v3:pre:reduced:applied:mintBlock:mintTx:minted:
mintActivated:scriptHex:address:n:bond...` with each bond as
`blockHex|txHex|index|amount|activatedEpoch`. A retry after a crash
(`recoverLeakRow`) re-applies the idempotent legs and completes the amount once;
`v2` records (weight-only rows) still decode. The revert burns the replacement,
restores the recorded original bond rows and unspent outputs, deletes the
mint's confirmation row, and credits the recorded delta exactly once using a
`revert_<epoch>_<pubkey>` intent whose post-credit amount is the witness.

**Red (before).** With the leak disabled (`INACTIVITY_LEAK_ENABLED = false`)
and the four `@Disabled` annotations removed:

```
mvn -B -pl bigt-ai-servercore test \
  -Dtest='LeakTopUpSlashTest,LeakDeferralOrderTest,LeakFinalityDeterminismTest,LeakTopUpSlashDbTest' \
  -Dsurefire.failIfNoSpecifiedTests=false
Tests run: 19, Failures: 14, Errors: 1, Skipped: 0
```

plus the two new tests:

```
mvn -B -pl bigt-ai-servercore test -Dtest='ValueRealLeakExitTest,LeakRevertRestoresBondTest'
Tests run: 7, Failures: 4   # "the leak must reduce the recorded stake weight" ... false
```

**Green (after).** Same hammer:

```
LeakTopUpSlashTest 10, LeakDeferralOrderTest 4, LeakFinalityDeterminismTest 3,
LeakTopUpSlashDbTest 2, ValueRealLeakExitTest 3, LeakRevertRestoresBondTest 4,
ValueRealLeakDigestDbTest 1  ->  Tests run: 27, Failures: 0, Errors: 0, Skipped: 0
```

`ValueRealLeakExitTest` proves the leaked validator's bond set / exit UTXO
equal the reduced amount, an un-leaked validator is untouched, and
`burned - minted == weight removed`. `LeakRevertRestoresBondTest` proves the
revert restores the original outpoints/amounts/UTXOs and stake, that a second
revert is a no-op, that a crash between burn and mint retries without
double-applying, and that a later top-up/slash survives.
`ValueRealLeakDigestDbTest` applies the same leak on two PostgreSQL stores and
asserts identical stake/bond/UTXO/leak rows and an identical pre-leak state
after the revert. `PoSTest.testInactivityLeakRestoresFinality` is re-enabled
(its validators have no bonded output, so the leak is the weight-only leg there
by construction).

**Residual risks.**

- Leak reverts must be applied in DESCENDING epoch order, which the unwind path
  guarantees (`PosTransitionService.applyUnconfirmed` orders by descending
  chainlength and reverts the leak before the transitions of the same batch).
  An out-of-order revert of an older leak while a newer one is applied is
  detected (the epoch's mint is no longer the live bond) and fails SAFE: it
  leaves the bonded value untouched instead of restoring a second bond set.
- A withdrawal already released cannot be un-released (unchanged design), so a
  leak revert after a withdrawal leaves the reduced value withdrawn.
- The two-store digest test needs PostgreSQL, as every DB test here does.

## Verification (this commit)

- `mvn -q -pl bigt-ai-servercore -am test` — leak tests disabled, suite green.
- Full `mvn -B verify` / layer0 set / staging drill are re-run after each
  phase; the 4–5 node Docker drill remains the staging gate.

## Final local acceptance (2026-12-01)

Full branch, 27 commits from `502bf184f`:

```bash
mvn -B clean verify                    # BUILD SUCCESS (all 10 modules)
# servercore 468, layer0 204, l1-order 185, core 471, bridge 16,
# evm 27, l1-contract 5, l1-payment 3, l1-social 60 (0 failures)
helper/check-layer-deps.sh             # OK
grep -r "import net\.bigtai\.l1\." bigt-ai-servercore/src/main layer0-server/src/main  # none
```

Delivered: C1, C2, H1–H12 except H3/H10/H11 (which were disabled or design
only at that point), M1–M9. Every C/H/M fix has a red-before-green test, one
commit per finding, and evidence above. The residual branch then delivered
H3, H10, H11 and K9 (see below).

Residual-branch acceptance (2026-12-02, `main` after H10/K9/H3/H11):

```bash
mvn -B verify                          # BUILD SUCCESS (all 10 modules)
# servercore 501 (0 skipped, commit-reveal), layer0 204 + 92 IT, core 471,
# l1-order 185, bridge 16, evm 27, l1-contract 5, l1-payment 3, l1-social 60
helper/check-layer-deps.sh             # OK
```

Post-merge residuals (2026-12-02):

- **H10, K9, H3, H11 are now implemented**, not design-only:
  - H10: the bootstrap window closes permanently at the first finalized epoch
    on the ancestry; a post-finality missing snapshot defers.
  - K9: adoption needs both a strict validator majority and a strict branch
    stake majority; the finality descent guard is enforced in fork choice.
  - H3: the leak burns the bonded output(s) and re-bonds only the reduced
    value; the four `Leak*` classes and `PoSTest` leak assertion are enabled.
  - H11: the seed is a real commit–reveal RANDAO over validators' per-epoch
    secrets, carried in the signed attestations; the boundary block is never
    read. Missing/invalid reveals contribute the commitment only, and the
    documented boundary-hash fallback applies before any commit/reveal set
    exists. Residual: omission/withholding bias, no slashing for a missing
    reveal yet, and the production drill.
- **5-node prodsim drill passed** (local Docker, final commit-reveal `main`):
  - 5 nodes converged and finalized (all `cl=107–108`, `finalized=1`,
    `justified=2`);
  - stopping 2 of 5 validators (60% stake < 2/3) stalled finality at epoch 1
    with no fork; the three live nodes stayed on one chain;
  - restarting them converged all 5 at `cl=164–166`, `finalized=3`,
    `justified=4`; finality resumed.
  - A 4-node variant of the same drill also passed earlier (stop 2/4, restart,
    convergence). Harness note: the prodsim compose needs
    `SERVICE_CHAINLENGTH=true`, `bigtangle.readinessTimeoutMinutes=1`, and the
    five genesis validator pubkeys in `L0_GENESIS_VALIDATORS`; the fifth node
    was added by a local override and the genesis CSV was reduced to one output
    to avoid the 17k-row cold insert. A production 4–5 node drill on the real
    host topology is still recommended before genesis.
- No code/schema change is required for the drill; the harness overrides were
  local (`/tmp`), not committed.
