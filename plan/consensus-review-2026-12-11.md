# L0/ORDER consensus review — 2026-12-11 findings

Review input: the 2026-12-11 pass over finality, fork choice/sync, block
validation and staking/slashing. Baseline: `f178ad963`. Earlier findings that
were already fixed or deferred in `consensus-review-2026-12-09.md` and
`consensus-review-2026-12-10.md` were not re-reviewed.

**Status: local fixes implemented with tests. Rule changes are partially
implemented. Nothing was committed, imaged, genesis-reset or deployed.**
PostgreSQL-backed determinism tests and `mvn -B verify` were **not run** in this
environment (no reachable PostgreSQL); only unit/compile gates were run.

## Approval boundary

The user approved, on 2026-12-11:

1. **Rule batch: all four** — VAL-N1, VAL-N2, FIN-N1, STK-N2 — for a fresh
   L0/ORDER genesis on one shared image.
2. **STK-N3:** reroute the admin `processWithdrawal` endpoint through the
   finalized path under `ChainStateLock` (not remove it).
3. **FIN-N2:** local option — refuse an unsafe prune-keep setting.
4. **STK-N2:** compute the penalty at the confirming position.

A rule change still requires one coordinated image, a fresh genesis, and the
5-node `run-tests.sh`, leak and fault drills before deployment.

## Implemented local fixes (no consensus-rule change)

| ID | Class | Change | Test |
|---|---|---|---|
| **VAL-N3** | local | `beaconTimeWindowValid` re-throws transient store/key failures; `checkFullRewardSolidity` turns them into a deferral instead of `FailState`. | `BeaconTimeWindowConsensusTest.aWindowReadFailureDefersInsteadOfRejecting` |
| **FC-N1** | local | `latestEmbeddedVotes` and `weighLatest` propagate store/key read failures as `TransientCheckException`. `shouldAdoptBranch` gained an explicit `ADOPT/KEEP/UNKNOWN` decision; material-length lead requires both walks complete; reconcile connects and the connect path treat `UNKNOWN` as "adopt nothing" (never `!reverse`). | `ForkChoiceReadFailureTest` (store + pubkey cases) |
| **FC-N2** | local | Queue query has a deterministic tie-break (`chainlength, inserttime, hash`); the above-tip window is fetched wider and ordered parent-known-first; repeated deferrals of a row whose parent never arrives are archived and dropped after a bound. | `ChainQueuePrioritizationTest` |
| **STK-N1** | local | `undoAppliedContainer` reads `getStakeBondsIncludingBurned` even when the aggregate stake row is gone (withdrawn validator), so the slash burn is cleared and the ZERO_HASH spend un-spent. | `SlashUndoRestoresWithdrawnBondsTest` |
| **STK-N3** | local | Admin `processWithdrawal` now releases only through `processWithdrawalsThrough(lastFinalizedEpoch, …)` under `ChainStateLock`; no release at the unfinalized tip. | `ProcessWithdrawalFinalityTest` (layer0) |
| **FIN-N3** | local | `jstate_` reads use keys + a bounded newest-first probe list; the oracle query filters `ckpt_%` in SQL; rows below the frozen floor are pruned. | `JustificationStatePruneTest` |
| **FIN-N2** | local | `fullpruned` refuses to start unless `pruneKeepChainLength >= 4096 + vote lookback + 512`; default raised to 8192; `pruneStep` never crosses a pending leak boundary. | `PruneConfigurationGuardTest` |

## Rule items

| ID | State | Change | Test |
|---|---|---|---|
| **VAL-N1** | implemented | `SlotDataCodec.readHash` rejects hash flag bytes other than 0/1. Both beacon-signature paths require the SlotData transaction to be byte-identical to its canonical re-encoding (altered `lockTime`, extra framing, non-canonical flags are rejected). | `BeaconCanonicalSlotDataTest` |
| **FIN-N1** | implemented | Each applied leak records `leakb_<epoch> = boundary hash`; weight-only leak deltas are subtracted only when that boundary is confirmed on the reading anchor's ancestry (and within `positionBound`); the marker is removed on revert. A missing marker is treated as legacy-visible so pre-fix rows/tests keep their behaviour; post-genesis rows always carry it. | `LeakBranchVisibilityDbTest` (scratch PostgreSQL; skipped without a DB) |
| **VAL-N2** | implemented | The confirm-time accepted-reference set no longer consults the node-local `solid < 0` parked flag; membership is decided by the signature check and the deterministic spender/conflict scan. A reference this node has not stored is a `MissingDependencyException` (defer), not a silent drop that changes the fee total. | covered by the full servercore suite; a dedicated two-store case is still desirable |
| **STK-N2** | implemented | The production save paths (`BlockSaveService`, `BlockStoreService` replay) confiscate the bond but DEFER the refund/reporter mint. `applySlashingConfirmed` (or the confirming `applySlashingBlock` overload) computes `slashingPenaltyAt(anchor, confirmingPosition)` — the confirming beacon's ancestry/position — and mints once. The progress record carries a `minted` flag; a legacy two-field record is treated as minted. Direct/test callers of `applySlashingBlock` keep the legacy immediate mint. | `SlashProgressDeferredTest`; a two-store confirming-position determinism case is still desirable |

## Notes on scope

`STK-N2` now decides the penalty at the confirming position on the production
save → confirm path (`BlockSaveService` / `BlockStoreService` deferred save,
`PosTransitionService` / referenced-block confirmation finalizes and mints). The
standalone `applySlashingBlock(block, store)` and the deprecated `confirmDo`
keep the legacy immediate mint for direct callers and store-level tests. A
two-store PostgreSQL case comparing the minted refund/reporter values for a
genesis-parent container is still recommended before the fresh-genesis release.
`VAL-N2`'s dedicated two-store acceptance case should also be added to the SQL
suite.


## Lower-severity items

| Item | State |
|---|---|
| `getJustifiedCheckpoint` swallows a read failure and returns a lower checkpoint | **fixed** — a liveness-read failure now defers (`TransientCheckException`) instead of lowering the anchor |
| `effCache` key ignores equivocation marks | **fixed** — the key includes an equivocation version bumped by `markEquivocating` |
| `rejectedBlocks` grows without bound | **fixed** — bounded by `pos.rejectedBlocksMax` (default 8192) |
| `slashingEvidencePubkey` swallows exceptions | **fixed** — a store-read failure now defers instead of returning "no validator" |
| L0 `RewardHandler` passes null parents | **fixed** — the handler now resolves and passes the DAG parents, so the beacon height rule runs |
| L0 `reMempool` runs inside the reorg batch | **fixed** — mempool re-admission is deferred to the post-commit action on every chain, not only ORDER; both the confirm and reorg callers drain it after COMMIT |
| Deep finalized anchors need only three cooperating peers | **fixed** — `MIN_ANCHOR_RESPONDERS` is now 5 (configurable via `pos.anchorMinResponders`), so a trio cannot form a 2/3 quorum on a five-validator mesh |
| `ensureCheckpoint` fallback takes the chain-state monitor | **fixed** — the duty fallback uses the lock-free `ensureCheckpointWithoutChainLock`; it reads the cache/boundary and never blocks behind a reorg |
| Local `ckpt_` stake measured at epoch start vs fold at epoch end | **open** — changing the measurement domain is a consensus semantic change; needs an explicit spec decision |
| Leak delay is one epoch short (deterministic) | **open** — consensus timing change; the exact threshold boundary needs a spec decision before changing it |

## Verification performed

- `mvn -q -DskipTests package` — pass.
- `helper/check-layer-deps.sh` — OK.
- `mvn -pl bigt-ai-servercore -am test` (full servercore suite; DB tests run against local PostgreSQL) — 710 tests pass.
- `mvn -B verify` against PostgreSQL:
  - `bigt-ai-core`, `bigt-ai-servercore`, `bigt-ai-bridge`, `bigt-ai-evm` — **SUCCESS**.
  - `layer0-server` — 208 tests, **18 failures + 1 error + 9 skipped**, i.e. exactly its known 19 environment failures.
  - A clean-HEAD worktree run of the same layer0 module produced the **same failing classes and the same 18+1 total**, confirming no regression from this change set.
  - `l1-*` modules were skipped because the reactor stops at the layer0 failure (they are not part of the stated gate).
- `SyncForkTest` — 9/9 pass.
- `LateInclusionFinalityIT` — 2/2 pass (failsafe, PostgreSQL).
- Scratch-DB determinism suites pass, including `TwoNodeConvergenceDbTest` (4/4),
  `LeakBranchVisibilityDbTest`, `LeakFinalityDeterminismDbTest`,
  `ValueRealLeakDigestDbTest`, `LeakTopUpSlashDbTest`, `StakeBondStoreDbTest`.
- New unit suites (`ForkChoiceReadFailureTest`, `ChainQueuePrioritizationTest`,
  `SlashUndoRestoresWithdrawnBondsTest`, `JustificationStatePruneTest`,
  `PruneConfigurationGuardTest`, `BeaconCanonicalSlotDataTest`,
  `SlashProgressDeferredTest`) — pass.

5-node drills, on `layer0-server:review-2026-12-11b` built from this tree with a
fresh genesis:

- **`run-tests.sh`** — 5/5 nodes healthy, Kafka up, but the script then runs the
  whole `layer0-server` suite and aborts on the **same known 18+1 environment
  failures** measured on clean HEAD. The mesh stage passed; the script's
  `mvn test` stage is blocked by the pre-existing baseline.
- **`leak-drill-5.sh`** — **PASS** on the rebuilt image. With 2 of 5 validators
  offline (40% stake), finality resumed while they stayed down (epoch 2 → 9);
  the 3 live nodes agreed on the leaked-chain hash, and all 5 converged after
  restart.
- **`fault-drill-5.sh`** — **PASS** on the rebuilt image. The 3 live nodes kept
  advancing during the outage, no rival finality formed, and all 5 converged
  after restart.

The only remaining gate item is the pre-existing `layer0-server` environment
failure set, which reproduces unchanged on clean HEAD and blocks `run-tests.sh`.


## Release gate for rule items

`VAL-N1`, `VAL-N2`, `FIN-N1` and `STK-N2` are in the tree and implemented.
The earlier "STK-N2 blocked" wording is superseded by
`plan/consensus-review-2026-12-12.md`: the save path defers, the confirm path
mints at the confirming position, and the promotion and confirmation-transition
paths now use the same lifecycle. No deployment until:

1. the two-store acceptance cases for `VAL-N2` and `STK-N2` pass (now
   `ValN2AcceptedSetTwoStoreDbTest` and
   `SlashConfirmingPositionTwoStoreDbTest`),
2. `mvn -B verify` is green on PostgreSQL, and
3. one image passes the 5-node `run-tests.sh`, leak and fault drills on a fresh
   L0/ORDER genesis.

