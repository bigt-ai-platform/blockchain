# L0 consensus review — 2026-12-01

Second fresh review of L0 consensus after the 2026-11-29 / 2026-11-30
fixes and the gate removal. Findings are reported only where they are new or
where an earlier fix turned out incomplete.

## Decisions

| Decision | Answer |
|---|---|
| Rollout | **Fresh reset.** L0 and ORDER are re-cut from genesis; Phases 1–5 may change rules outright. No activation gate or legacy compatibility path is required. Every node must run the same image and start from the same genesis. |
| Inactivity leak (H3) | **Off.** The leak is weight-only — a leaked validator still withdraws its full bond — so it is disabled (`CasperService.INACTIVITY_LEAK_ENABLED = false`) until it reduces the bonded value itself (value-real leak). The leak test classes are `@Disabled` with this reason. |
| H10 / H11 / K9 (Phase 5) | Pending a separate design pass. H11 (real RANDAO) has its own design note; do not implement it here. |

## Status

Branch `fix/consensus-review-2026-12-01` from `502bf184f` (main, leak
disabled). Phase 0 is complete: one failing test per Phase 1 finding, all five
observed red before any production change. Each Phase 1 finding then gets one
fix commit that turns its test green.

| ID | Severity | Status |
|---|---|---|
| C1 burned-output respend | Critical | **fixed** (Phase 1) |
| C2 prewarm election cache | Critical | **fixed** (Phase 1) |
| H1 reward voter set anchored on parent | High | open — Phase 2 |
| H2 bond release as a chain fact | High | open — Phase 2 |
| H3 inactivity leak | High | **disabled** (decision above); value-real leak + prune/zero-weight/chain-finality fixes deferred to Phase 4 |
| H4 fail-closed checkpoint restore | High | open — Phase 3 |
| H5 peer anchor adoption | High | open — Phase 3 |
| H6 reorg unwind order | High | open — Phase 2 |
| H7 parked-source rule per-node flag | High | **fixed** (Phase 1) |
| H8 chain-lock ownership/watchdog | High | open — Phase 3 |
| H9 finality/reorg shared lock | High | open — Phase 3 |
| H10 bootstrap window opens on finality lag | High | design — Phase 5 |
| H11 grindable election seed | High | design — Phase 5 |
| H12 side-branch election weights | High | open — Phase 2 |
| M1 gossip-derived equivocation exclusion | Medium | open — Phase 2 |
| M2 slash refund vs seized amount | Medium | open — Phase 4 |
| M3 refund paid to front-run output 0 | Medium | open — Phase 4 |
| M4 admin stake endpoints | Medium | open — Phase 4 |
| M5 failed transition retry is not durable | Medium | open — Phase 4 |
| M6 empty accepted set stalls the beacon | Medium | open — Phase 3 |
| M7 fail-open spent/finality guards | Medium | **fixed** (Phase 1) |
| M8 slashing evidence seed fallback | Medium | open — Phase 2 |
| M9 genesis fallback ignores branch slash/exit | Medium | **fixed** (Phase 1) |
| Lower-priority list | Low | open — Phase 5 |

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
| H7 | `ParkedSourceTwoStoreDbTest.anUnconfirmedSourceIsRefusedOnBothStoresWhateverTheSolidFlagSays` (two PostgreSQL stores) | `X=1 (refused), Y=-10 (allowed)` for the SAME child spend: the rule reads the mutable `solid` flag (X parked it, Y did not), not whether the creating block is confirmed on the branch. |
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

`creatingBlockParked` read `BlockEvaluation.solid`, a local flag that flips with
parking and rehabilitation. Two nodes holding the same chain could judge the
same child spend differently. The rule is now "the output's creating block is
confirmed on this branch": the creating block's evaluation (the store's
block-confirmation read when the block is pruned), for both the batched prefetch
and the per-candidate path. An unreadable source fails closed (M7).

- Red: `ParkedSourceTwoStoreDbTest` (two real PostgreSQL stores, same chain,
  `solid = -1` on X and `2` on Y) → `X=1 (refused), Y=-10 (allowed)`.
- Green: both refuse the unconfirmed source and both allow it once it is
  confirmed.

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

## H3 disable (this commit)

- `CasperService.INACTIVITY_LEAK_ENABLED = false`; `applyInactivityLeak` and
  `retryPendingInactivityLeaks` no-op while disabled, and
  `PosTransitionService` no longer schedules leak operations.
- `bug.md` keeps the value-real requirement as the gate for re-enabling.
- `LeakTopUpSlashTest`, `LeakTopUpSlashDbTest`, `LeakDeferralOrderTest`,
  `LeakFinalityDeterminismTest` are `@Disabled` with the decision reason; they
  are re-enabled with the value-real leak.

## Verification (this commit)

- `mvn -q -pl bigt-ai-servercore -am test` — leak tests disabled, suite green.
- Full `mvn -B verify` / layer0 set / staging drill are re-run after each
  phase; the 4–5 node Docker drill remains the staging gate.
