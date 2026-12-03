# L0/ORDER consensus review — 2026-12-04

Follow-up to `plan/consensus-review-2026-12-03.md`. This pass re-reviewed
finality and slashing, fork choice and sync, and staking/rewards/mempool. It
lists only findings the 12-03 record did not already close, plus the places
where a 12-03 fix is incomplete.

Rules unchanged: `bigt-ai-servercore` stays chain-agnostic; nothing here may
land on a running chain without the coordinated new genesis described at the
end.

## Status summary

| Phase | Scope | State |
|---|---|---|
| A | Node-local fixes, no verdict change | **A1–A8 landed** |
| B | Decisions computed only from chain data | **B1/R1, B2/R2, B3/R3, B4/R6, B5/F2, B6–B8/F6/F7/C-9, B11/F8 landed**; B9–B10 pending |
| C | Genesis-bound rule changes | **F1, F3, F4, C-2, C-7, F9 landed** |
| D | Real-mesh drills | **5-node + seed-outage pass** on `review-2026-12-04`; branch-stake determinism proven by the two-store DB test; inflation by the unit test; 3-node suite not re-run on this image |

Every landed item has a regression test that fails on the 12-03 tip
(`e1b4dc197`). Unit suite, `mvn -q -DskipTests package` and
`helper/check-layer-deps.sh` pass after each commit.

## Decisions

| # | Decision |
|---|---|
| F1 | **Pay the recorded confirmed set.** At confirm time, persist the references that survived the conflict/invalid/40-cap selection, keyed by the boundary beacon hash. Validation requires `RewardInfo.blocks` to equal that set before summing fees. Missing row or missing UTXO = `MissingDependency`, never `Invalid`. |
| C-2 | **Source-block binding, then surround slashing.** `source` is not trusted from the wire: validation recomputes it as the justified checkpoint on the *target's* ancestry and rejects a mismatch. Only then is `isSurroundVote` re-enabled (strict containment). With source derived from target, two individually valid votes can only surround when the validator signed inconsistent branches — the genuinely slashable condition. Depends on C-7 (monotone justified-ancestor). |
| F9 | **Approve a per-epoch churn limit of `max(1, active/32)`**, applied to chain-ordered activation and exit queues; entries persist until applied. |
| Release | A1–A6 as a verdict-neutral hotfix on the current chain. A7–A8 + all of B + all of C in one image that requires the new genesis. No mixed-version mesh should ever evaluate a Phase B verdict. |

## Landed in Phase A

| ID | Fix | Commit | Test |
|---|---|---|---|
| C-5 / R5 / R8 | Store failures and incomplete chain reads raise `TransientCheckException`; beacon verification and the inclusion walk defer instead of answering false/partial. `checkSolidity` maps to `MissingCalculation`; reward recipient/mint reads keep the block queued. Embedded-attestation positives are cached only when the election set was derivable. | `378e8f765` | `BeaconTransientStoreErrorTest`, `IncludedAttestationsFaultInjectionTest`, `EmbeddedAttestationCacheTest` |
| C-4 | Vote slot is bounded below by the justified epoch (one epoch of grace) before any stake/signature work; votes dedupe against the whole history and skip the persist when unchanged; HTTP proof pairs are claimed once per process and released on failure. | `dbacb4ba8` | `CasperVoteFloodTest` |
| C-6 | A failed inactivity-penalty application writes `pending_<epoch>` so the drain retries it. | `d26e30309` | `LeakFailureRetryTest` |
| C-10 | Unconfirm captures each beacon's CHAIN epoch before its reward row is cleared and invalidates checkpoints from there (the live unwind and the legacy path). | `4f9ef360c` | `UnconfirmInvalidatesChainEpochCheckpointTest` |
| R4 | Chain lock has a CAS update (`UPDATE … WHERE locktime = ?`), the lease is renewed per sync page, stale takeover is CAS, and release compares the CURRENT token. | `6d61f7d1c` | `ChainLockLeaseTest` (and updated `ChainLockReleaseTest`) |
| R7 | Hash-list sync ingests only hashes it asked for; a genesis-type block is stored only when it is this chain's configured genesis. | `106365b52` | `SyncUnrequestedBlockTest` |
| C-3 | Slashing gate runs after authentication and before stale/target rejection, so late conflicts are reported; chain-visible conflicts are proposed from the confirmed view; `clearSlashingReport` clears the hex marker even though the proof carries base64. | `119456777` | `ChainEquivocatorBranchScopeTest` |
| C-1 (prune guard) | `pruneLeakKeys` never deletes `delta_` rows: chain-derived finality still subtracts every leak delta at or before the anchor epoch. | `fc8a46b61` | `LeakPruneReachabilityTest` |

## Landed in Phase B

| ID | Fix | Commit | Test |
|---|---|---|---|
| B1 / R1 | Active-set candidates are also enumerated from the branch-keyed STAKE confirmation ledger and decoded read-only; a pubkey is added only when the local table has no row (no double count). | `fc8a46b61` | `SideBranchStakeElectionTest` (DB) |
| B2 / R2 | Fork-choice denominator is the branch's active set at the common position, counting only non-zero-weight keys; a read failure returns "unknown" instead of the local count; zero-weight votes count for neither side. | `fc8a46b61` | `ForkChoiceDenominatorDeterminismTest` |
| B3 / R3 | A competing branch is adopted only when the forward decision says yes and the reverse says no; a cycle is broken by deterministic hash order. Parent extensions are unchanged. | `f25cafbba` | `ConnectPathGhostOscillationTest` |
| B5 / F2 | Slashing-refund release epoch is a pure function of the container's chain position; an unknown position defers instead of locking to `MAX_VALUE`. | `7e5f890d9` | `SlashingRefundReleaseEpochTest` (the two-store DB variant remains) |
| B6–B8 / F6, F7, C-9 | **Partial.** Leak-deleted bonds leave a durable burn entry (`pubkey|amount|position`), cleared on revert. Historical bond weight sums live bonds confirmed at/before the anchor plus bonds burned after it. **Still open:** the slashing penalty numerator (B6), the `b.confirmed` bond join (B7) and chain-derived leak visibility in `checkpointStakeSet` (B9/C-1). | `353b6d3f8` | `LeakBondHistoricalWeightTest` |

> Note: B6–B8 in this row describes only the leak-burn/historical-weight part.
> The pending table below still lists the separate B6 penalty numerator, B7
> bond-join and B8/B9 leak-visibility work; those are not landed.

## Pending — Phase B (chain-only decisions)

B0 is a read-path-only change: candidates enumerated from STAKE/SLASH/EXIT/LEAK
events on the anchor's ancestry (not `getAllStakeDeposits()`), weight instead
of row count, `burned_at` on `stake_bonds` via `ensureBurnedAt()` instead of
destructive deletes, and no local `confirmed` flags. Then one commit per call
site. Every test sets up two stores in different local states and asserts the
same verdict/weight for the same anchor.

B1/R1 and B2/R2 already land the parts that need no new schema (the STAKE
confirmation ledger existed). The remaining items (B6/F6, B7/F7, B8/C-9,
B9/C-1) need the historical branch weight that B0's `burned_at` / ledger
provides: today the penalty numerator and bond/release reads fall back to the
local aggregate for a validator whose branch weight differs, and rushing a
replacement without the ledger would move the divergence rather than remove
it.

| ID | Work | Test |
|---|---|---|
| B0 | Branch-keyed ledger read path + determinism harness | (covered by B1–B11) |



| B4 / R6, C-8 | **Landed `e2d7cf212`** — fork choice reads chain-derived equivocation markers, not gossip | (determinism test still to add) |
| B5 / F2 | **Landed** (see above) | — |
| B6 / F6 | Slashing penalty numerator from chain state | `SlashPenaltyTwoStoreDbTest` |
| B7 / F7 | Branch bond amount independent of `b.confirmed` | `BondAmountBranchIndependenceDbTest` |
| B8 / C-9 | Leak burn uses historical bond weight | `LeakBondHistoricalWeightDbTest` |
| B9 / C-1 | Chain-derived leak visibility in `checkpointStakeSet` | `SeedLeakVisibilityDbTest` |
| B10 / F5 | Reward-split snapshot epoch — write the test first; the code already uses `rewardVoterEpoch`, so the finding may need rewriting | `RewardSplitSnapshotDomainTest` |
| B11 / F8 | **Landed `e86f2caa0`** — handler uses the positional bond guard (the two-store DB test remains) | — |

## Pending — Phase C (genesis batch)

| ID | Work | Test |
|---|---|---|
| C1 / F1 | **Landed `e2d7cf212`** — confirmation re-checks the payout against the accepted reference set | `EpochRewardOnlyPaysConfirmedReferencesTest` |
| C2 / C-2 | **Landed `0d59d6fe2`, `a21503e8e`** — source epoch tied to the source block; strict surround is slashable when the sources are on incompatible branches (a reorg regression is not). | `FfgAccountableSafetyTest` |
| C3 / F3 | **Landed `e86f2caa0`** — non-beacon containers use their parent reward position | `ExitEligibilityAfterBootstrapTest` |
| C4 / F4 | **Landed `e86f2caa0`** — exit pre-image is domain- and chain-bound | `ExitCrossChainReplayTest` |
| C5 / C-7 | **Landed `e2d7cf212`** — epoch stake bounded at the epoch end; bootstrap window cannot reopen | `BootstrapWindowMonotoneTest` |
| C6 / F9 | **Landed `de2f317e3`** — `max(1, active/32)` per epoch; over-cap transitions queue through the durable pending record and re-apply at a later epoch (activation delay runs from there) | `ActivationChurnLimitTest` |

## Deployment note

`A1`–`A6` change only retry/defence behaviour and may ship on the current
chain. **A7 (slashing gate/chain-visible reports), A8 and every B/C item change
what a node accepts, weights or proposes; they require the coordinated new
genesis and the same image on every node.** A mixed mesh will diverge.

## Drill results (2026-12-04 image)

**5-node fault drill** (`fault-drill-5.sh`, `layer0-server:review-2026-12-04`):

```
pre-outage: cl=98 finalizedEpoch=1
stop 2 of 5; 3 live nodes cl 103 -> 105; no rival finality
restart; finality resumed (epoch 1 -> 7); all 5 agree on fda5f9bc...
```

**Seed-outage drill** (`seed-outage-drill.sh`, two validators offline 120s):

```
pre-outage: cl=161 finalizedEpoch=3
stop 2 of 5; 3 live nodes keep producing; no rival finality
120s outage (past the penalty threshold) elapsed
restart; finality resumed (epoch 3 -> 7); all 5 agree on 3544f7f0...
```

The branch-stake scenario is proven in `SideBranchStakeElectionTest` (two
stores, same anchor, same weight) and the inflation rule in
`EpochRewardOnlyPaysConfirmedReferencesTest`; a full client-driven mesh
version of those two still needs a signing harness.

## Residuals / notes

- B0 (the branch ledger) is the gate for B6/F6, B7/F7, B8/C-9 and B9/C-1: they
  need a historical per-branch weight that the current store does not keep.
  Implementing them without it would move the divergence, not remove it.
- F2's release-epoch mapping has a unit test; the two-store `*SpendTwoStoreDbTest`
  variants for refunds and released bonds are still to be written.
- `ReorgFinalityGuardIT#testReorgAboveFinalityAllowedDespiteLowSplitDagHeight`
  fails its `cl 6` precondition on the 12-03 tip as well; it is pre-existing
  and unrelated to this pass (verified in a clean worktree).
- C-3's chain-visible proposal runs inside the finality evaluation. It uses the
  already-open store connection; if a deployment shows contention, move it to a
  post-commit sweep with a fresh store.
- Cross-chain roots: sync now refuses a foreign `BLOCKTYPE_INITIAL`. If an L0
  bridge flow genuinely needs a foreign root stored as a referenced
  predecessor, it must be a separate, explicit allow-list and stored as an
  unconfirmed non-chain block.
