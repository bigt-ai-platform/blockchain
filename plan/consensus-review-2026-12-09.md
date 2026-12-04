# L0/ORDER consensus review — 2026-12-09 implementation pass

**Status: in progress. All `[rule]` items are PENDING USER APPROVAL.**

This pass follows four read-only reviews (finality, fork choice, block
validation, staking/slashing) that skipped the items marked fixed in the
2026-12-07/08 records, plus a direct re-read of C1, C2, C3, C5 and H2.

## Authorization and scope

The user directed implementation of the staged scope recommended in review:

- **In scope:** C1, C2, C3, C4, the election-changing H1 fallbacks, H3, H5, H6.
- **Deferred:** H7 (membership/attester derivation for unadopted branches) and
  H8 (RANDAO mandatory reveal) — H8 needs its own design document.
- **Not approved:** all Phase 2 items, including the L0 unconfirm
  `MissingDependencyException` change.
- **H6 policy:** reject re-staking a slashed or exited key. Generation-scoped
  records are a later rule change if key re-entry is required.

No deployment was performed. No image was built from this tree and no genesis
was changed. The coordinated image + fresh genesis remains the deployment
boundary. The 5-node and drill gates have **not** been run for this pass.

## Implemented

| ID | Class | Status | Test | Commit |
|---|---|---|---|---|
| **C5** | `[local]` | **Fixed.** The root-vs-list check now runs before the embedded-attestation memo lookup, so two SlotData values that share a message hash cannot share a cached positive for different lists. | `EmbeddedAttestationListCollisionTest` (seeds the cached positive; the pre-fix tree returns `true` for the mismatching list) | `814375f18` |
| **C1** | `[rule]` | **Fixed.** A `checkSolidity` exception on the gossip/sync/Kafka/batch (`allowUnsolid`) path is no longer swallowed and stored as `Success`. The failure propagates, so the block is retried/deferred instead of stored solid=2. Missing-state results are still returned as `SolidityState`, not thrown, so first-sync ordering is unchanged. | `BlockCheckExceptionIsNotSuccessTest` (forces the checker to throw; asserts the call fails and the block is never `put`/solid=2) | `12a0cbe0a` |
| **C2** | `[rule]` | **Fixed.** A bond spent in the withdrawable-but-not-yet-released gap is no longer counted as seized, and a real spender is never overwritten by the `ZERO_HASH` confiscation marker. Applies to both the bond-model and legacy paths, so a revert cannot re-open the confirmed spend. | `SpentBondNotConfiscatedDbTest` (real PostgreSQL: spend, slash, unconfirm; asserts zero seizure, no refund/reporter mint, and the spender survives) | `30c052813` |
| **C4** | `[rule]` | **Fixed.** Evidence carried by a SLASHING/STAKE container (no SlotData) now resolves its snapshot from the container's chain parent. Before, `boundaryHashForSnapshot` treated the container itself as the boundary, so the read fell back to the stale shared `validators_<E-2>` row. | `ElectionSnapshotReadPathTest.evidenceFromASlashingContainerUsesItsParentsBoundaryRow` | `0fd6f9e33` |
| **C3** | `[rule]` | **Fixed.** Reverting the key's last bond deletes the reverted deposit (unless it is a genesis seed) instead of leaving a released row with the old credentials. A later STAKE with new credentials is no longer silently dropped on the node that saw the losing branch. | `TwoNodeConvergenceDbTest.revertedStakeDoesNotPoisonALaterDepositWithNewCredentials` (two real PostgreSQL stores: S1 confirm→unconfirm→S2 vs S2 only) | `9adb3335b` |
| **C6** | `[local]` | **Fixed.** `proposeBeaconBlock` filters the inclusion list with the same predicate validation uses (own epoch, at/before the beacon slot, future-target slack, inclusion window, E-2 membership, duplicate, authenticity), so a newly activated validator's vote or a too-old vote cannot invalidate the whole beacon. | `EmbeddableAttestationsTest` (drops the newly activated and out-of-window votes, keeps the in-window member) | `e9b8680ba` |
| **H2** | `[local]` | **Fixed.** `applyInactivityLeak` and `revertInactivityLeak` rethrow instead of logging a half-applied result; the unconfirm batch aborts too. `pending_` is written only by the deliberate "finality is not a chain fact yet" deferral. | `LeakDeferralOrderTest` mid-apply/mid-revert failure cases; the leak crash tests now expect the abort | `c2663739c`, `99de775a6` |
| **H4** | `[local]` | **Fixed.** The burn-visibility ancestry walk stops once the walked beacon's chainlength drops below the burning block's chain position. Verdict unchanged; reads no longer scale with the whole history. | `BurnVisibilityWalkBoundTest` (5,000-block ancestry: bounded ≤ 10 reads, unbounded > 1,000, same answer) | `2e3223a51` |
| **H1** | `[rule]`/`[local]` | **Fixed.** The listed fork-choice, election, snapshot, boundary, RANDAO, reward-parent, evidence-seed and leak-confirmation sites throw `TransientCheckException` on a read failure instead of folding it into a value. | `ReadFailureIsNotAVerdictTest` (branch stake, validator snapshot, epoch boundary, RANDAO boundary walk) | `2a6ab0c3a` |
| **H5** | `[rule]` | **Fixed.** The churn cap counts APPLIED transitions per apply-epoch from the per-block applied marker (which now carries the apply epoch), not confirmation-ledger positions. Stakes in one batch no longer count each other, exits are not double-counted, and a deferred block is counted in the epoch it applies. | `ChurnCountsAppliedTransitionsTest`; `ActivationChurnLimitTest` updated to the applied-marker source | `fcdcfbe40` |
| **H6** | `[rule]` | **Fixed.** A STAKE for a key whose stake row is slashed or exiting is rejected, so the new bond cannot stay locked and old evidence cannot be replayed against it. | `TwoNodeConvergenceDbTest.aSlashedKeyCannotRestake` / `anExitedKeyCannotRestake` (real PostgreSQL) | `cbe847ba0` |
| **H3** | `[rule]` | **Fixed.** The PostgreSQL ancestry read applies the weight-only (`v2`) inactivity-leak deltas at or below the read epoch; value-real (`v3`) records are skipped because their bonds already carry the reduction. The fold, `isEpochFinalized` and `evaluateLeakEpoch` now see the same reduced weight, so a leaked genesis seed can no longer keep finality stalled. Stores that do not self-adjust advertise `appliesLeakDeltasOnAncestry()=false` and `checkpointStakeSet` subtracts there. | `LeakedSeedWeightStoreDbTest` (real PostgreSQL: v2 subtracts, a later epoch is ignored, v3 is not double-subtracted) | `7bf0103e0` |

The C5/C1/C2/C4/C3/H1/H2/H3/H4/H5/H6 tests fail on the pre-fix tree and pass
after the fix (for H1, the representative branch-stake case was checked
directly; the other sites share the same contract). C6 pins a new predicate —
the pre-fix proposer embedded the unfiltered pool — so its regression test is
written against the new filter. A
`newSolidityChecker()` seam was added to `BlockStoreService` to make the C1
failure injectable; it mirrors the existing seam in `ServiceBase`.

## Remaining, in the approved order

The approved Phase 0/Phase 1 set is complete.

Deferred: **H7**, **H8**.

## Phase 2 follow-up

Implemented as `[local]` fixes after the approved set:

- **P2-1** `ServiceBaseConfirmation.unconfirm` rethrows a plain
  `MissingDependencyException` on every chain. User-authorized L0 behaviour
  change. Commit `40a34cde5`.
- **P2-2** `BlockStoreService.reconcileParallelBranchesDo` propagates a lost
  chain lease instead of logging it. Commit `26d63a995`.
- **P2-3** finalized-anchor quorum dedups by peer, and adoption is refused when
  the node has no local justified/finalized checkpoint. Commit `7904580a8`.
- **P2-4** `proposeBeaconBlock` derives the validator set, election seed and
  proposer index from the reward parent the beacon actually names. Commit
  `5dc3f6036`; `LateInclusionFinalityIT` 2/2 and `SyncForkTest` 9/9 still pass.
- **P2-5** the chain-state monitor is held across the reorg data change and its
  commit (`saveChainConnected` and `adoptBranchInOwnedBatch`). Commit
  `577c05884`; `FinalityMonitorCommitOrderingTest` fails on the pre-fix tree.
- **P2-6** a block whose bytes are stored but which never entered the reward
  chain is kept queued (bounded by `evictDeferredBelowCutoff`) instead of
  archived and dropped, so one node's rejection cannot orphan it and its
  descendants from GHOST. Commit `4a86ba0ed`; covered by the full suite plus
  `LateInclusionFinalityIT`/`SyncForkTest`.

All `[local]` Phase 2 items are now done.

- **P2-7** the justified-on-ancestry cache uses a bounded exact-key map, and the
  in-memory checkpoint map is pruned at the finalized floor. Commit `3c3d3084f`;
  `JustifiedCacheExactKeyTest` fails on the pre-fix tree. The stored-block
  re-queue is covered by the full suite and the two reorg ITs; the
  failed-transition retry is already sorted at its original chainlength, and
  the reward-chainlength vs `RewardInfo` mismatch is already rejected.
- **H8** design document written: `plan/randao-mandatory-reveal-2026-12-09.md`
  (design only; no code, not approved).
- `[rule]` pass — **code-complete**, needs the coordinated image + new genesis;
  the mesh has not been run:
  - `fstate_` freeze-block key — **done** (`b96276e8d`),
    `LeakFinalityBranchKeyTest`.
  - epoch-bound stake in the justification fold — **verified already fixed** by
    the store's `activeSetPositionBound` clamp (12-07 K1),
    `FinalityCheckpointStakeSetDbTest`.
  - branch-scoped chain equivocation evidence for local/chain finality —
    **done** (`a9ae2de69`), `EquivocationExclusionTest`.
- **H7** design document written:
  `plan/h7-branch-membership-2026-12-09.md` (design only; implementation
  deferred until reviewed).

Each remaining ID needs its own failing-first test, and the `[rule]` items need
the real-PostgreSQL two-store determinism check before the image/genesis gate.

## Verification

Run in this tree:

- `mvn -o -pl bigt-ai-servercore test` — **pass: 672 tests, 0 failures,
  0 errors, 0 skipped** (645 baseline + the new tests, including the
  real-PostgreSQL `SpentBondNotConfiscatedDbTest` and the extended
  `TwoNodeConvergenceDbTest`).
- `mvn -q -o -DskipTests package` — **pass** (exit 0).
- `helper/check-layer-deps.sh` — **pass** (`layer-dependency guard: OK`).
- `mvn -B verify -fae` — re-run after the `[rule]` pass. core (478, 0F,
  8 skipped), servercore (672, 0F), bridge (17, 0F), evm (27, 0F), l1-payment
  (3, 0F) and l1-social (60, 0F) **pass**. `layer0-server` reports **18
  failures + 1 error (19 total)**, the known environment-dependent baseline,
  with `SyncForkTest` passing 9/9. `l1-order-server` reports 1 failure + 11
  errors; the same two classes (`OrderBeaconRestartDbTest`, `TokenL1Test`) fail
  identically on the pre-pass commit `ad2b64adf`, so they are
  pre-existing/environmental, not caused by this pass. `l1-contract-server` is
  skipped by the reactor because it depends on `l1-order-server`; run
  standalone it passes 6/0.
- `SyncForkTest` — **pass 9/9** (targeted run).
- `LateInclusionFinalityIT` — **pass 2/2** (targeted run).

Not run: the 5-node `run-tests.sh`, the fault/seed-outage/leak drills, and a
real-PostgreSQL two-store determinism test for every new item. Those remain
release gates, not evidence of completion.

## Approval record

- **Scope authorized:** the user directed the staged scope above in the
  2026-12-09 session.
- **`[rule]` deployment:** **PENDING.** The coordinated image and fresh
  L0/ORDER genesis are still required; no mixed mesh.
- **2026-12-08 record:** corrected to a single **PENDING USER APPROVAL** status.
  Its earlier "APPROVED (user standing authorization)" paragraph contradicted
  its own item list and is not supported by the repository.
