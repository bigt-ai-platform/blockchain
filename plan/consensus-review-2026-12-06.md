# L0/ORDER consensus review — 2026-12-06 implementation pass

Implementation pass over the findings in `plan/consensus-review-2026-12-05.md`
(reviewed tip `1429b010f`, with follow-ups through `77f9af76f`). Production
changes are in `bigt-ai-servercore` and `bigt-ai-core`; there are no
`net.bigtai.l1.*` imports and no order/contract-specific methods on
`BlockStoreInterface`.

## Corrections to the 2026-12-05 status table

The 12-05 document was wrong in these rows:

| Row | 12-05 claim | Actual state at 12-05 | 12-06 state |
|---|---|---|---|
| **H3/H5** | Fixed — bonds are marked burned | Only the storage primitive existed; `applyLeakBondSwap` still deleted rows and `markStakeBondBurned` had no production caller. `burnedBondWeightBefore` had no caller either. | Fixed: leak, slashing and withdrawal paths mark burns; `burned_by` identifies the branch; historical reads use ancestry. |
| **K3** | Fixed (source binding) | The counter only required the source to be an ancestor of the target with a matching epoch. It did **not** require the canonical epoch boundary or a justified source. | Fixed: source must be `boundary(sourceEpoch)` on the target's ancestry and that epoch must be in `justifiedOnAncestry(target)`. |

The 12-05 "verification run" is also superseded by this pass's run below.

## Release classes

**[rule]** changes what every node accepts, proposes or weights. They belong in
one coordinated new image/genesis. No mixed-version mesh:

- C1 declared-reference conflict scope
- C2 bond burn ledger / `burned_by`
- C3 unproven-proposer reward rows and GHOST invalid exclusion
- C4 justification source binding, surround slashing, signing guard
- H-b ORDER settlement selection
- H-e branch-derived equivocator set for fork choice

**[local]** changes only how one node behaves before it produces/votes:

- H-a finality retry ordering
- H-c remaining retryable store reads and partial-slash markers
- H-d observation admission, bounds and de-duplication
- H-f pending-transition reorg scope

## What changed

### C1 — declared references are judged on the beacon's branch

`SettlementReferences.validateDeclared` now:

- groups `BlockWrap.toConflictCandidates()` by `ConflictPoint` to reject
  intra-set conflicts from block content alone;
- counts a spender only when its confirming beacon is on the beacon's own
  `prevRewardHash` ancestry (`confirmedOnAncestry`);
- treats a `ZERO_HASH` spender as a conflict on every branch;
- raises a retryable `MissingDependencyException` for missing blocks/outputs
  and propagates `BlockStoreException` for read failures.

The old node-local `hasConflictingInput` was removed.
`checkRewardReferencedBlocks` re-throws `BlockStoreException`,
`MissingDependencyException` and `TransientCheckException` instead of wrapping
them in a generic verification error. `ConflictingReferenceBranchScopeTest`
covers the competing-branch, intra-set, burned-output and retryable cases.

### C2 — burned bonds stay on the books

- `StakeBond` has `burnedBy`; `stake_bonds.burned_by` is created with the table
  and added by an idempotent `ensureColumn` probe on existing databases.
- The inactivity leak, `confiscateBond`, withdrawal release and slashing revert
  use ancestry-aware burn visibility instead of deleting/losing the pre-burn
  position.
- `historicalBondWeight` has an anchor-hash overload and uses
  `stakeConfirmedOnAncestry`; `branchBondAmount` uses the same burn rule.
- Slashing has a durable per-container progress marker: seizure/penalty are
  calculated before writes, bond marking is resumable, and a retry finishes the
  refund instead of returning at `isSlashed()`.

### C3 — unvalidated beacons cannot enter GHOST

Every deferral before the proposer/SlotData checks returns
`fromUnprovenProposer` (no reward row): missing reward parent, future slot,
proposer-read failure, SlotData-read failure and SlotData-invalid-but-authentic.
`GhostService.getChildren` excludes a proven `solid < 0` child again.
`GhostSolidChildTest` covers the invalid-child exclusion.

### C4 — one justification source rule everywhere

`CasperService.justifiedOnAncestry(tip, tipChainlength, included, slots, store)`
evaluates epochs in ascending order and caches per tip/store. A target counts
only when its source is `boundary(sourceEpoch)` on the target's ancestry and the
source epoch is already justified. The set is used by:

- `finalizeCheckpointLocked` / `votedStakeFromChain`;
- the bootstrap/ancestry finality counters (`votesForCheckpoint`);
- the inactivity-leak evaluator.

The first-pass local-checkpoint base was removed in the second pass: all three
counters and the finality source gate now use only `justifiedOnAncestry` on the
target's ancestry. The leak no longer finalizes merely because the parent was
finalized: the consecutive-epoch supermajority link is required.

Surround slashing is re-enabled as a pure epoch comparison, and the signing
guard refuses both surround directions. The signer derives its source epoch and
source checkpoint from the highest justified epoch on the **target's** ancestry.
`isSurroundProof` is no longer used.

### High items

- **H-a:** `SlotTickService` evaluates one ascending range ending at
  `chainEpoch-1`; `BlockStoreService` uses a sorted `TreeSet` of finality epochs.
- **H-b:** the ORDER producer and confirm path use
  `SettlementReferences.select(..., anchorHash)`, which reads confirmation from
  the beacon's own `RewardInfo` ancestry. The earlier "declared set equals the
  deterministic selection" validation rule was removed as unverifiable (see the
  second-pass table).
- **H-c:** the validator-set read, slash/exit ledger reads, `slashingPenalty`
  and bond confiscation defer on store errors. `confiscateBond` throws
  `TransientCheckException` on a partial write.
- **H-d:** observation is gated on the proposer signature; embedded votes are
  bounded before signature work; slot bound, stake and de-duplication precede PQ
  verification; embedded validation does cheap checks first; Kafka votes are
  de-duplicated by message hash.
- **H-e:** `GhostService.shouldAdoptBranch` derives equivocators from the two
  branches being compared, not from durable `ceq_` markers.
- **H-f:** pending-transition drains require the transition block and its beacon
  to still be confirmed, refuse zero-beacon markers, and a failed marker clear
  aborts the unwind for retry.

### Medium items included

- `SlotService.chainEpochOfAnchor` returns `-1` instead of the local tip epoch
  when the anchor is unknown.
- The countable-source cache key includes `(sourceHash, sourceEpoch)`.

Not implemented in this pass: connect-queue tie expiry/archival, deriving the
reward row's chainlength from the block's `RewardInfo`, and the bootstrap-window
proposer-signature cap. These remain open Medium items.

## Second review pass (2026-12-06, latest findings)

The follow-up review found that the first pass still depended on node-local
state in four places and that two fixes were not actually in effect. This
pass corrects them:

| Finding | State |
|---|---|
| **C1** branch scope still used the local spender row / `confirmed` flag | Fixed. `validateDeclared` now decides membership from the `RewardInfo.blocks` of the beacons walked back from `prevRewardHash`; the local UTXO row is only an index and an ancestry-confirmed spender is also found by re-scanning confirmed block content. `confirmedOnAncestry` is a pure `RewardInfo` walk (no `getBlockEvaluationsByhashs`). `ConflictingReferenceBranchScopeTest` now covers both directions (competing-branch spend valid, same-branch spend invalid, missing ancestry-confirmed spender found by content). |
| **H-b** declared-set equality was a tautology on L0 and node-local on ORDER | The equality check is **dropped** from both validation sites. The declared set is not reconstructable from the beacon alone (it is a function of the producer's candidate pool), so it cannot be a consensus rule. `SettlementReferences.select(..., anchorHash)` now derives "already confirmed" and "funding confirmed earlier" from the beacon's `RewardInfo` ancestry for the ORDER producer/confirm paths. Size and the C1 conflict rule remain. |
| **C2** burn visibility used local confirmation; one `burned_by` overwrote another branch | Fixed. `burnVisibleOnAncestry` / `stakeConfirmedOnAncestry` / `blockOnAncestry` are content walks. A new additive `stake_bond_burns` table records one row per burning branch; `burned_by` remains the newest-writer column. `BondBurnBranchVisibilityDbTest` runs against a real `PostgreSQLFullBlockStore` and checks A-burn-only, B-burn-only, both, and a branch-scoped revert. |
| **C4** `votedStakeFromChain` / `isCountableJustificationSource` added local checkpoints; cache omitted `included` | The local-checkpoint top-up is removed from both counters and from the finality source gate; the source is the highest epoch in `justifiedOnAncestry(target)`. The single-entry cache now includes a SHA-256 digest of the inclusion set. `EquivocationExclusionTest` fixtures were updated to justify earlier epochs from embedded votes instead of writing `cp2().justified = true`. |
| **C4** surround slashing accepted but never proposed | `CasperService.slashIfConflicting` now calls `checkSurroundVote` after `checkDoubleVote` (and before RANDAO withholding). |
| **H-d** Kafka de-dup keyed by message hash only | The key is now message hash **plus signature bytes**. `AttestationData` already caches negative signature verdicts, so a forged copy cannot suppress the signed original. |
| **Medium** `chainEpochOfAnchor == -1` passed to stake-set lookups | `ServiceBaseCheck` (validator set, bootstrap eligibility, reward recipients), `SlotService.selectionValidators` and `GhostService.branchStake` now defer or return an empty set instead of reading at `-1`. |
| **Approval / verification** | See "Release gate" and "Verification run" below. The three Medium items from the 12-05 plan remain open. |
| **Non-bond ZERO_HASH burn marker** | Fixed for the legacy confiscation fallback: it now writes a `stake_bond_burns` row with the burning block, so the marker has branch identity even without a `stake_bonds` row. The guard still treats an unknown ZERO_HASH marker conservatively (safe direction). |
| **Surround proposal test** | `SurroundProposalTest` drives `slashIfConflicting`: a strict-containment pair proposes exactly one SLASHING block and a repeat is deduped. |

## Release gate

**Recorded decision (2026-12-06):**

- **Approval:** the user disabled the per-change `AGENTS.md` confirmation gate
  and asked for the remaining items to be fixed; that is the standing approval
  for the `[rule]` items (C1, C2, C3, C4, H-b, H-e).
- **No running chain:** this pass was never deployed. Tip `1429b010f` and the
  12-06 pass exist only in the repository; no image was built from them and no
  genesis was changed. The reset still ships one image to every node at once.
- **C4 accepted:** the signing-guard liveness change and its fork-choice filter
  are accepted together. The source rule is ancestry-bound, surround is a pure
  epoch comparison, and fork choice derives equivocators from the two branches
  being compared (H-e), so a refused surround cannot strand a node on a dead
  branch.

The remaining pre-reset item is verification on the new image (3-node and
5-node drills), not a code decision.

## Verification run

- `mvn -q -DskipTests package` — pass (all modules).
- `mvn -pl bigt-ai-servercore -am clean test` — pass (605 tests, 0 failures /
  errors; includes the new `ConflictingReferenceBranchScopeTest` cases, the
  anchor-scoped `select` test, `BondBurnBranchVisibilityDbTest` against the
  real PostgreSQL store, and the updated `EquivocationExclusionTest` fixtures).
- `mvn -B verify` — `bigt-ai-core`, `bigt-ai-servercore`, `bigt-ai-bridge` and
  `bigt-ai-evm` pass; `layer0-server` reports 19 failures + 1 error (20 total).
  The three `PoSTest` finalization failures reproduce on an untouched
  `77f9af76f` worktree, as do the other environment-dependent classes named in
  the previous pass (`SyncForkTest`, `EcToPqMigrationTest`,
  `PaymentServiceTest`, `CrossChainFlowTest`, `RewardServiceTest`,
  `BridgeServiceTest`). No new failure is attributable to this pass. The
  downstream `l1-*` modules were skipped by the reactor after the `layer0`
  failure; they compile in `mvn -q -DskipTests package`.
- `helper/check-layer-deps.sh` — pass.
- The 5-node and seed-outage drills were **not** run. They must run on the
  coordinated new image before release.

## Still open (Medium)

Tracked, not claimed fixed:

1. Connect-queue ties never expire (chainlength, local receive time, hash;
   TTL/retry archival; per-chainlength cap).
2. `RewardInfo.getChainlength()` should be preferred over a separately stored
   reward-row chainlength where the two can disagree.
3. The bootstrap-window proposer check still costs one signature check per
   eligible deposit for a junk beacon; cap it.
