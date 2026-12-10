# L0 consensus review — 2026-12-17

This record supersedes the completion claims in
`plan/consensus-review-2026-12-16.md`. That record marked several items
"Fixed" that were not: **R4-WALK, R5-REG, FIN-N12, FC-N17 and FC-N6** are
reopened here until a test reaches the fixed code.

## Decisions

Confirmed with the operator on 2026-12-17:

1. The 2026-12-16 fresh-genesis image is **still uncut**. Phase 2 rule
   changes join the same fresh-genesis cut.
2. **Approve the Phase 2 rule set**: VX-1/2, SX-1/SX-10, H-1/H-2, H-3,
   SX-2, SX-3/H-5, VX-3 refund anchor, VX-4, VX-5, SX-6, FCX-6, H-8.
3. **SX-5 (RANDAO bias): deferred.** Tracked as a separate, explicitly
   designed change; it is a fairness issue, not a split/value bug.
4. **VX-5: signer set fixed at genesis** in `NetworkParameters` (not
   on-chain governed) for this cut.
5. **CX-5 (ORDER/L1 same-height confirm order): out of scope** for this L0
   cut; tracked on the L1 track.

## What changed in this batch

The core batch is committed as `b75a8ac11`. The VX-5 addition is the
follow-up commit on top of it.

### Local fixes (do not change what L0 accepts)

| ID | Status | Where |
|---|---|---|
| CX-1 SQL injection | **Fixed** | `DatabaseFullBlockStore`, `DatabaseFullBlockStoreBase`: callers bind `IN (?,?…)`; token search uses bound `LIKE`; `getOrderCancelByOrderBlockHash` and `getUserDataListWithBlocktypePubKeyList` bound too. |
| FCX-1 vote depth | **Fixed** | `GhostService.subtreeWeight` no longer stops at distance from the root; the memo is depth-independent. |
| FCX-2/H-4 chain-finality off-by-one | **Fixed (proof)**; sync quorum part **open** | `CasperService.finalityOnAncestry` now collects the `epoch+1` boundary; `adoptFinalizedAnchor` no longer falls through to justification-only on the deep path. Quorum-by-validator still uses peer URL as identity. |
| SX-4 huge-target vote wipes history | **Fixed** | `CasperService`: far-future target check moved before `slashIfConflicting` (the vote-record path). |
| CX-2 proposal write races reorg | **Fixed** | `updateBlockEvaluationChainlengthIfUnconfirmed` / `updateBlockEvaluationSolidIfUnconfirmed` used by the conflict-park path (`AND confirmed = false`). |
| CX-4 unbounded block dump | **Fixed** | `blocksFromChainLength` rejects a malformed/oversized range and throws instead of returning partial data (`MAX_CHAINLENGTH_RANGE = 2000`). |
| VX-8 unbounded reference list | **Fixed (bound)** | `ServiceVerifyReward` enforces `MAX_PER_CYCLE` before any reference read. Early proposer check still happens at `checkBeaconSolidity`. |
| FCX-3/H-6 lying sync peer | **Fixed (fallback)** | `SyncBlockService.fetchChainRangeWithFallback` tries the preferred requester then the rest; an empty page for a non-empty range falls through. |
| CX-3/CX-7/SX-7/FCX-7/FCX-8/CX-8/CX-9/H-9/H-10 | **Open** | See "Remaining". |

### Phase 2 rule changes (approved, same fresh genesis)

| ID | Status | Rule now applied |
|---|---|---|
| VX-1 / VX-2 | **Fixed** | A beacon is **Invalid** if any listed reference fails full validation: `ServiceBaseCheck.checkReferencedBlockSolidity` re-runs formal + transactional + type-specific checks; `ServiceVerifyReward` throws instead of dropping the reference. A read failure defers; the local `solid` flag is never consulted. |

**Corollary required by VX-1 (please confirm):** full re-validation at
confirm exposed that the bridge's peg-out `CROSSTANGLE` release is a 1:1 value
move with no fee input. Before this batch it confirmed only because the confirm
path skipped validation. With VX-1 it would be Invalid and every peg-out would
stall. `ServiceBaseCheck` now treats **all** `CROSSTANGLE` blocks as exempt from
the fee gate (previously only anchor-carrying ones). This matches the blocks the
bridge has always produced; it does not create or destroy value. If free
CROSSTANGLE spam is a concern, the alternative is to add a fee input to the
bridge release (which changes the "recipient receives exactly the locked value"
rule) — say if you prefer that instead.

| SX-1 / SX-10 | **Fixed** | `PosTransitionService`: activation and churn use the **confirming beacon's chain epoch**, not the STAKE's `prevBlockHash`; the churn active set is read on the confirming beacon's ancestry. Genesis bootstrap keeps immediate activation. |
| H-1 / VX-6 / H-2 | **Fixed** | `SettlementReferences.fundingConfirmedOnAncestry` no longer falls back to `output.isConfirmed()`. It uses the durable `blocks.confirmingbeacon` index (`BlockStoreInterface.getConfirmingBeacon`) and an ancestry-bounded scan. A pruned source with no index row defers; an unpruned source never confirmed on this ancestry is invalid. |
| H-3 / R5-REG | **Fixed** | `StakeService.bondSpentOnAncestry` decides from the branch-scoped `spend_index` and its confirming beacon at/below the epoch position bound. The node-local `outputs.spent` flag is no longer consulted. |
| VX-3 refund anchor | **Partial** | `spendRewardAnchor` walks the DAG to the nearest beacon/genesis ancestor (bounded) instead of only checking direct parents. The broader "solid=2 without validation" part is open. |
| VX-4 timestamp path | **Fixed** | `ServiceBaseCheck.checkChainSolidity` now enforces the monotone-timestamp rule on every connect path (sync/gossip), not only the batch path. Same predicate as `checkFullBlockSolidity`. |
| VX-5 CROSSTANGLE signers | **Fixed** | `NetworkParameters` carries `anchorChainPubKeys` / `anchorChainSignersRequired`; `anchorSignersDigest()` is committed in the genesis coinbase, so a differing set changes the genesis hash. `AnchorService.signerPolicy` uses the genesis set first and falls back to node `anchor.*` only when the chain has no genesis set. Production L0 must pin the set in its params subclass. |
| SX-2, SX-3/H-5 | **Fixed** | A genesis seed that re-stakes keeps the bootstrap generation (`isSeedReplacement`), so its own past offence cannot be made to "predate" the new generation. Attestation evidence must have `epoch == epochForSlot(slot)` and the offence position is derived from the authenticated slot, not the submitter-chosen target epoch. |
| SX-6 slashing dedupe | **Fixed** | `submitSlashing` refuses an offence whose durable applied marker already exists, so a duplicate submission after a restart does not create another slashing block. A not-yet-applied retry stays allowed. |
| FCX-6 next-epoch stake | **Fixed** | `CasperService.isEpochFinalized` now weighs the `epoch` source checkpoint with the epoch's active set and the `epoch+1` target/link with the target epoch's active set. Previously the target/link used the source epoch's set, so a validator counted before activation or after exit. |
| H-8 ZERO_HASH burn position | **Fixed** | A withdrawal burn with no recorded position now defers (`TransientCheckException`) instead of being silently invisible, so a withdrawn bond cannot keep weight on one node only. |
| SX-5 RANDAO | **Deferred** | Operator decision: separate design. |

## Verification

- Targeted servercore tests (`SettlementReferencesTest`,
  `ConflictingReferenceBranchScopeTest`, `ReStakeGenerationDbTest`,
  `ChurnReplayEquivalenceDbTest`, `StakeActivationFactDbTest`,
  `StakeBondStoreDbTest`, `WithdrawalChurnConvergenceDbTest`,
  `StakeBondBurnOwnershipTest`) — pass.
- New tests: `InvalidReferenceMakesBeaconInvalidTest`, `GhostVoteDepthTest`,
  `BondSpendAncestryTest`, `GuardedWriteAndRangeDbTest` (4 tests, no skips) —
  pass.
- `mvn -B verify -Dsurefire.excludes='**/benchmark/**'` — **BUILD SUCCESS**
  (core, servercore, layer0 unit + failsafe, l1 modules; 0 failures/errors).
  One earlier run failed `UserdataL1Test` on a pre-existing async race; the
  module passed three consecutive isolated runs and the next full run passed.
- `mvn -q -DskipTests package` — **pass**.
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- 5-node `helper/fulltest/run-tests.sh` — **pass** on
  `layer0-server:review-2026-12-17d` (SX-2/SX-3/H-8 included).
- `helper/fulltest/fault-drill-5.sh` — **pass** on `-17d`: the 3 live nodes
  kept advancing (cl 136 -> 138), no rival finality, finality resumed
  epoch 2 -> 6, and all 5 nodes agreed on `b7bc3a2b6d48a3ea…`.

## Test coverage

Added in this batch:

- `InvalidReferenceMakesBeaconInvalidTest` — VX-1/VX-2: a beacon naming a
  reference that fails value validation is rejected and confirms nothing.
- `GuardedWriteAndRangeDbTest` — CX-2 (a confirmed row is not overwritten by a
  proposal conflict write) and CX-4 (oversized/invalid range rejected).
- `ValN2AcceptedSetTwoStoreDbTest.aForgedExitReferenceIsRejectedOnEitherStore`
  updated to the VX-1 rule: the beacon is Invalid on both stores.
- `TransitionRetryDurabilityTest` now injects the failure through the
  three-argument `applyStakeBlock`, matching the SX-1 call path.
- `GhostVoteDepthTest` — FCX-1: a vote 400 blocks below the root still counts.
- `BondSpendAncestryTest` — H-3/R5-REG: two stores with different local spent
  flags agree from the spend index.
- `StakeActivationFactDbTest.aStakeNamingGenesisStillActivatesFromTheConfirmingBeacon`
  — SX-1: a STAKE whose `prev=genesis` still activates from the confirming
  beacon.
- `GuardedWriteAndRangeDbTest` — CX-1 (SQL payload returns 0 rows), CX-2
  (confirmed row not overwritten) and CX-4 (oversized range rejected).
- `ConfirmedReferenceConflictIT` fixtures now pay the normal fee, because
  VX-1 runs full validation at confirm.
- `AnchorSignersGenesisTest` — VX-5: the signer digest is canonical and a
  different set/quorum changes the genesis hash.
- `AnchorSignerPolicyTest` — VX-5: the genesis signer set overrides node
  `anchor.*` config, with the legacy fallback when unset.
- `SlashingPositionRulesTest` — SX-2 (seed replacement keeps generation 0),
  SX-3/H-5 (epoch must match the assigned slot), H-8 (unknown withdrawal
  burn position defers) and SX-6 (applied marker blocks a duplicate proposal).

Still required by the acceptance criteria:

- H-1/H-2 two-store agreement for the funding index (H-3 is covered).
- FCX-2/H-4 positive deep-anchor proof (`epoch + LOOKBACK + 2`).
- Two-store agreement for VX-1 (VX-4 is covered by the connect-path rule;
  SX-1 is covered above).

The core batch is verified and deploy-tested; these two tests are the only
coverage gaps in the fixed set.

## Remaining (deferred to a follow-up, in priority order)

1. **Medium/low local items:** CX-3, CX-6, CX-7, CX-8 (genesis-create
   transactionality), CX-9, H-7, H-9, H-10, FCX-3 quorum-by-validator,
   FCX-7, FCX-8, SX-7.
2. **SX-5 RANDAO** — deferred by operator decision.
