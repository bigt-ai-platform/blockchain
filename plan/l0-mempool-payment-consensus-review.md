# L0 mempool, payment transaction and consensus review

> **2026-11-29 review annotation.** C1 is stale (the live confirm/unwind path is
> now `ServiceVerifyReward` → `PosTransitionService`). C3b remains open (a
> single peer's finalized hint controls the bootstrap window). See
> `plan/l0-consensus-review-2026-11-29.md` for the current verdicts.
>
> **Fix status (2026-11-29, second review).** C3b is addressed behind the
> default-off `bootstrapWindowEpoch` gate (chain-derived finality lag, no peer
> value). F-02 and F-04 are fixed behind their own gates. C7/F-06 is fixed: the
> boundary snapshot is chain-derived on the writer's branch and overwritten,
> with a `_chain` key domain so a pre-activation row cannot be preferred.
> The **Sixth review** additionally records the canonical leak anchor/basis,
> equivocator drain, ungated K8 bound and lazy election anchor.

Scope: the L0 (`layer0-server` + shared `bigt-ai-servercore`) paths that the
order/prediction review (`order-prediction-review.md`) did not cover:

1. mempool / transaction admission (`MempoolService`, `BlockService.batchBlock`,
   `BlockBatchService`, gossip/p2p intake),
2. payment / TRANSFER transactions (create → validate → connect → confirm →
   rollback → notify),
3. consensus (beacon verification, proposer election, Casper finality, stake /
   slashing / exit, conflict resolution, reorg).

Method: source trace only — no production code was changed. Every finding
below was confirmed by reading the code, and the highest-impact ones
(C1, C2, P1–P4) were re-checked independently. Findings are grouped per area
and ordered by severity. "L0 change" states whether a fix alters L0
consensus / block acceptance / storage and therefore, per `AGENTS.md`, needs an
activation height and explicit approval before implementation.

Status: **partially fixed.** P2, P3, P4 (behind the activation gate), P6, C10,
L4 and M11 are implemented and the build is green; everything else is open. A
reproducing test for P3 (`ConfirmedReferenceConflictIT`) fails before the fix
and passes with it; P3's entry records what it pinned down.

> **Review pass 2 (2026-11-29, HEAD `4acb6781f` + this pass's changes).** Every
> open and every "fixed" finding was re-read against the tree; the matrix is in
> [Review pass 2](#review-pass-2). Three admission findings are now fixed and
> tested (`L1`, `M2b`, `M8b`); the consensus findings that change L0 block
> acceptance or schema remain **not implemented** and are marked `BLOCKED` on an
> operator-approved activation, per `AGENTS.md`.


## Summary

Counts (this table is authoritative): **3 Critical, 12 High, 13 Medium, 10 Low**
— the `L1–L10` row covers ten findings, so the row count is 37 + 10 = 47 table
rows but 38 findings. An earlier summary of this review said "11 High, 15
Medium"; the table is the corrected version (P1–P4, C4–C7 and M1–M4 are the
twelve Highs).


| ID | Sev | Area | Title | L0 change |
|---|---|---|---|---|
| C1 | Critical | consensus | Stake/slash/exit/withdraw/leak only wired into the dead `confirmDo` path | yes |
| C2 | Critical | consensus | Proposer seed is node-local finality (`randao/fseed`) | yes |
| C3 | Critical | consensus | Proposer auth falls back to "any key that ever deposited" | yes |
| P1 | High | payment | Child of a parked double-spend sibling confirms | yes |
| P2 | High | payment | Invalid (bad signature) blocks are rehabilitated and confirmed | yes |
| P3 | High | payment/consensus | Beacon connect removes the wrong blocks after `hasSpentInputs` | yes |
| P4 | High | payment | Parallel solidify forces Success without validation | yes |
| C4 | High | consensus | One peer can make a node finalize/pin its minority branch | yes (node-local) |
| C5 | High | consensus | Competing SLASHING blocks mint to different keys per node | yes |
| C6 | High | consensus | Stake top-up unbonds the original deposit, inflates refund | yes |
| C7 | High | consensus | Validator snapshots are write-once, local, not reorg-aware | yes |
| M1 | High | mempool | L0 admission never rejects confirmed-spent inputs | admission only |
| M2 | High | mempool | Pending txs never evicted when included by another builder | admission only |
| M3 | High | mempool | L0 admits L1 payload types it can never include → permanent mempool fill | admission only |
| M4 | High | mempool | Mempool rules weaker than block rules; producer skips batch checks | admission (stricter) |
| C8 | Medium | consensus | Fee rewards use wall-clock epoch vs chain epoch → never paid | yes |
| C9 | Medium | consensus | EXIT/SLASHING validity depends on current mutable stake state | yes |
| C10 | Medium | consensus | `processWithdrawal` HTTP endpoint with caller-supplied epoch | no (API) |
| P5 | Medium | payment | Block hash does not commit memo/dataSignature/PQ bundles | partial |
| P6 | Medium | payment | Address payment notifications filter on unused `confirmed` column | no |
| P7 | Medium | payment (L1 via core) | TOKEN_CREATION can mint BIG via extra coinbase tx | L1 only |
| M5 | Medium | mempool | Transiently rejected tx id blacklisted; retry silently lost | no |
| M6 | Medium | mempool | Check-then-act outpoint race on L0 | no |
| M7 | Medium | mempool | `pendingTxnsByType` `EnumMap` mutated concurrently | no |
| M8 | Medium | mempool | L0 `batchBlock` double-queues, bypasses capacity, counter drift | admission only |
| M9 | Medium | mempool | `evictTokenTransactions` leaves the dedup entry | no |
| M10 | Medium | mempool | Duplicate submit overwrites sealed status to MEMPOOL | no |
| M11 | Medium | mempool/p2p | Gossip frame length trusted before allocation (OOM) | no |
| L1–L10 | Low | mixed | see Low section | mixed |

## Fix status

All fixes that change which blocks L0 accepts sit behind
`L0ConsensusFixGate` (`bigt-ai-servercore/.../service/base/L0ConsensusFixGate.java`):
system property `l0.consensusFix.activationHeight` or env
`L0_CONSENSUS_FIX_ACTIVATION_HEIGHT`, default `-1` = **never**, so a node that
does not set it behaves exactly as before. Height semantics follow the PQ suite
precedent: the fix applies to blocks at or above the configured height.

| Finding | Status | Verification |
|---|---|---|
| P2 | fixed behind the gate (an invalid reference is not confirmed) | build + `ConfirmedReferenceConflictIT` green |
| P3 | fixed behind the gate (drop the flagged references, never the beacon) | `ConfirmedReferenceConflictIT` red before, green after |
| P4 | fixed behind the gate (re-run `checkSolidity`, no forced Success) | build only — **no test yet** |
| P6 | fixed (stale `outputs.confirmed` filter removed from 3 queries) | build only — **no test yet** |
| C10 | fixed (endpoint ignores the caller epoch, uses the chain epoch) | build only — **no test yet** |
| L4 | fixed (`setBatchDurability(false)` in a `finally`) | build only |
| M11 | fixed (gossip frame length capped at `MAX_REWARD_BLOCK_SIZE`) | build only |
| M1 | fixed (admission rejects `utxo.isSpent()`) | `L0AdmissionHardeningIT` |
| M2 | fixed (connect evicts pending txs the block contains) | build only — **no test yet** |
| M3 | fixed (block type not in `getAllowedBlockTypes()` rejected at admission) | `L0AdmissionHardeningIT` |
| M5 | fixed (dedup id recorded only after successful validation) | `MempoolDedupTest` |
| M6 | fixed (outpoints claimed atomically before verification) | `MempoolDedupTest` |
| M7 | fixed (`pendingTxnsByType` is a `ConcurrentHashMap`) | build only |
| M9 | fixed (`evictTokenTransactions` clears the dedup entry) | build only |
| M10 | fixed (status upsert never downgrades a sealed row to MEMPOOL) | build only |
| P1 | fixed behind the gate (an output whose creating block is parked is unspendable) | `ConfirmedReferenceConflictIT` red before, green after |
| M8 | fixed (`batchBlock` feeds one consumer; capacity checked per transaction) | targeted L0 set (incl. `DoubleBatchStatusIT`) |
| M4a | fixed (admission applies the bonded-stake and burned-address rules) | `MempoolDedupTest` |
| M8b | fixed in pass 2 (whole-block capacity check + rollback) | `MempoolDedupTest.blockAdmissionRejectsAtomicallyWhenCapacityIsShort` |
| L1 | fixed in pass 2 (only the failed group is re-queued) | `MempoolDedupTest.partialBatchSaveRequeuesOnlyTheFailedGroup` |
| M2b | fixed in pass 2 (evicted inclusion is restored when its block never confirms) | `MempoolDedupTest.evictedTxWhoseBlockNeverConfirmsIsRestored` |
| C6 | fixed in pass 3 behind `l0.consensusFix.stateTransitionEpoch` | `StakeBondStoreDbTest`, `ConsensusPhase0HarnessIT.aTopUpAddsABondInsteadOfUnbondingTheOriginalDeposit` |
| C1b | fixed in pass 3 behind the same gate (revert now wired to the live unwind) | `ConsensusPhase0HarnessIT` (direct revert) — real-reorg fixture still missing |
| C5 | fixed in pass 3 behind the same gate | `SlashingEvidenceIdentityTest`, `ConsensusPhase0HarnessIT.duplicateSlashingContainersApplyOnceAndRevertExactly` (red without the applied-container guard) |
| C9 | fixed in pass 3 behind the same gate (SLASHING half) | source + snapshot path; no dedicated test |
| L9 / L10 | fixed in pass 3 behind `l0.consensusFix.forkChoiceEpoch` | `ParallelBranchReconcileTest`, `VoteDirectionReconcileTest` still pin the hash tie-break when the gate is off |
| P5 | fixed in pass 3 behind the height gate (`l0.consensusFix.activationHeight`), only for a stored copy with `solid < 0` | no byte-replacement fixture |
| P7 | fixed in pass 3 behind `l1.tokenCreation.fixActivationHeight` | no fixture yet |

> **Review pass 3 (2026-11-29).** C6, C1b, C5, C9's SLASHING half, L9, L10, P5
> and P7 are now **implemented behind activation** (gates B/C/L1, all default
> never) and exercised by new fixtures. The pass-2 matrix rows for those
> findings below are superseded by this note and by
> `plan/l0-consensus-redesign.md` §0d, which also records the correction that
> the unconfirm revert path was unreachable (`updateUnConfirmedDo` has no
> callers), so C1b had to wire the revert too and C6 had to land first.

Still open: C3b, M4b (the producer still skips batch transaction checks:
`ServiceBaseCheck.checkFullTransactionalSolidity` returns Success for `batch`), L2,
L3 (stale), L5–L10.

M4b is deliberately not done: enabling the producer-side batch check rejects the
locally built double-spend fixtures the P1/P3 tests need (they fail with
"precondition: `op` is spent by the confirmed winner"), so it needs its own test
strategy and, because it changes what this node is willing to build, the
operator's activation decision.

Note for running L0 integration tests: pass `-am` **and** `clean`. With
`-pl layer0-server` alone, Maven resolves `bigt-ai-servercore` from the local
repository, so the test silently runs against the last installed jar. Even with
`-am`, an incremental build can leave a test class compiled with
"Unresolved compilation problems" and every test in the class then fails with
`java.lang.Error` while the compile step reports success.

## Review pass 2

Method: re-read every finding against `HEAD 4acb6781f` plus this pass's changes;
for each claim, re-run the repro where one exists. Dispositions are
`fixed`, `confirmed` (still present), `stale` (the original claim no longer
matches the code), or `blocked` (needs an approved L0 activation before it may
change block acceptance / schema / consensus).

### Status matrix

| ID | Pass-2 disposition | Evidence in the tree |
|---|---|---|
| C1 | **fixed (gated, pass 3)** | `getActiveStakeDeposits` requires the deposit's `blocks.confirmed`; `PosTransitionService.applyConfirmed/applyUnconfirmed` now runs from the LIVE confirm/unconfirm paths (`verifyRewardChainConfirmReferenced`, `unconfirmBlocks`), including finality-bounded bond release, and connect/save-time application is skipped at/after gate B. `confirmDo` remains unreachable and is left as `@Deprecated` legacy. |
| C2 | **fixed (gated)** | `RandaoService.seedForAncestry` / `boundaryHashForAncestry` (`RandaoService.java:84-100`); acceptance test in `ConsensusPhase0HarnessIT`. |
| C3 | **partially fixed / blocked** | Slot horizon + active-set bootstrap are in (`ServiceBaseCheck` future-slot refusal and `bootstrapActiveSetEmpty`). Single-peer `getPeerFinalizedChainLength()` is still trusted (`SyncBlockService`); no quorum. |
| C4 | **fixed (gated)** | Peer quorum anchor adoption, commit `722fc1a50`; `CasperService.adoptedAnchors()` counter. |
| C5 | **fixed (gated, pass 3)** | `evidenceHash` is order-independent and binds the reporter; the applied-container ledger under `posslash_ev` makes a later container a deterministic no-op and promotes the next one on revert; the mint key is the evidence under the gate; the penalty window comes from the ledger at the parent chainlength. Note: the pass-2 claim "mint keyed by the container block" was already stale (the hash was tx 0's), but the UTXO row identity still included the container, so two containers could each mint — fixed. |
| C6 | **fixed (gated, pass 3)** | Additive `stake_bonds` table (created by `getCreateTablesSQL()` and `ensureStakeBondsTable()`); one row per bonded output; the aggregate is derived from the set and keeps the earliest bond's identity; the spend guard consults `getStakeBondByOutput`; confiscation burns all bonds; revert deactivates only on the last bond. Activation seeding re-derives history from the STAKE blocks. |
| C7 | **fixed (gated)** | Boundary-keyed snapshots written from the confirm path and deleted from the unwind. |
| C8 | **fixed (gated)** | Voter set keyed by the beacon parent's chain epoch; `RewardVoterEpochTest`. |
| C9 | **fixed (gated, pass 3)** | `checkExitSolidity` evaluates `isSlashedAsOf(parentChainlength)`; `checkSlashingSolidity`/`applySlashingBlock` resolve the elected proposer from the epoch snapshot via `expectedProposerPubkeyForEvidence` and fail closed when the snapshot is missing. |
| C10 | **fixed** | Endpoint uses the chain epoch. |
| P1 | **fixed (gated)** | `ServiceBaseConfirmation.java:2064-2076` rejects an input whose creating block is parked; `ConfirmedReferenceConflictIT`. |
| P2 | **fixed (gated)** | `rehabilitateInvalidBlocks` (`ServiceBaseConfirmation.java:584-624`) is followed by a re-check; references with `solid != 2` are dropped. |
| P3 | **fixed (gated)** | Drops exactly the flagged wraps; `ConfirmedReferenceConflictIT` red→green. |
| P4 | **regressed then fixed in this pass** | The main-thread branch was gated, but `evaluateSolidityForParallel` still returned a forced `Success` on `MissingPredecessor` **before** that branch could run (`ServiceBase.java:818-832`), so the parallel path (default on) never executed the gated re-check. The evaluator now returns `MissingPredecessor` when the gate is active, and the main store re-runs `checkSolidity`. Test: none yet (the fixture needs a same-batch predecessor). |
| P5 | **fixed (height gate, pass 3)** | `ServiceBase.solidifyBlock`'s Success case calls `replaceStoredBlockBytes` only when the stored copy is `solid < 0`, under `L0ConsensusFixGate.active(block)`, and evicts the cached block. Committing the fields in the merkle leaf remains a future hard fork. |
| P6 | **fixed** | Three notification queries no longer filter `outputs.confirmed`. No test. |
| P7 | **fixed (L1 gate, pass 3)** | Both token checks require tx 0 to output only the issued token (`getOutputSum()` sums every token, so BIG in tx 0 passed the amount check) and reject a coinbase after tx 0; BIG fee change in later non-coinbase transactions stays legal. Behind `l1.tokenCreation.fixActivationHeight` (default never). L0 never allows TOKEN_CREATION. |
| M1 | **fixed** | Admission rejects `utxo.isSpent()` (`MempoolService.java` verify loop). |
| M2 / M2b | **M2 fixed; M2b confirmed then fixed in this pass** | `evictIncluded` (`MempoolService.java:731`) keeps the guard by design; `reconcileEvictedInclusions` (`MempoolService.java:791-874`) now re-admits after a lease when the including block is neither confirmed nor advancing. Test: `evictedTxWhoseBlockNeverConfirmsIsRestored`. |
| M3 | **fixed** | `checkBlockTypeAllowed` rejects types not in `getAllowedBlockTypes()`. |
| M4a | **fixed** | Bonded-output + burned-address rules at admission. |
| M4b | **confirmed / residual** | `ServiceBaseCheck.java:321` still returns `Success` for `batch`; the producer skips the transaction checks peers run. Deliberately unchanged: enabling it rejects the double-spend fixtures the P1/P3 tests need. |
| M5 | **fixed** | Dedup id recorded only after successful validation. |
| M6 | **fixed** | Outpoints claimed with `putIfAbsent` before verification. |
| M7 | **fixed** | `pendingTxnsByType` is a `ConcurrentHashMap`. |
| M8 | **fixed** | One consumer per block. |
| M8b | **confirmed then fixed in this pass** | `submit(Block)` checked capacity per transaction inside the loop and queued a prefix before throwing. Now capacity is checked for the whole block and a failure rolls the prefix back (`MempoolService.java:150-196`). Test: `blockAdmissionRejectsAtomicallyWhenCapacityIsShort`. |
| M9 | **fixed** | Eviction clears the dedup entry. |
| M10 | **fixed** | Status upsert never downgrades a sealed row. |
| M11 | **fixed** | Gossip frame length capped. |
| L1 | **confirmed then fixed in this pass** | `GroupBySize` splits a drained window into independent blocks, but any group failure re-queued the **whole** window, including siblings already saved. Now each group records its outcome and only the failed group is re-queued (`BlockSaveService.java:866-905`). Test: `partialBatchSaveRequeuesOnlyTheFailedGroup`. |
| L2 | **confirmed / deliberately deferred** | Unknown `DataClassName` still maps to `TRANSFER` (`MempoolService.java:1947-1984`). Rejecting it needs an allowlist of every legitimate opaque payload (`SocialRecord`, `PegInInfo`, `NFT`, …); a wrong list would reject valid L0 traffic, so this stays a documented residual rather than a brittle fix. |
| L3 | **stale** | `submitTransactions`' staged/rollback path is shared and intentional for a shared store; it does not change L0 consensus. |
| L4 | **fixed** | `setBatchDurability(false)` in `finally`. |
| L5 | **confirmed / blocked** | Fee gate is per block; tightening it changes block acceptance. |
| L6–L7 | **confirmed / blocked** | Script re-encoding / SIGHASH rules are consensus changes. |
| L8 | **confirmed / decision needed** | Fee accumulator is written but never read by reward logic; `BlockFeeAccountingTest` pins it, so removing it must be an explicit decision. |
| L9 | **fixed (gate C, pass 3)** | `BlockStoreService.forkChoiceDenominator` uses the epoch at the shorter of the two tips, so not-yet-activated deposits no longer inflate the supermajority denominator. |
| L10 | **fixed (gate C, pass 3)** | `GhostService.preferCandidate` compares `branchVoterCount` (the GHOST weight) before the sibling hash on an equal-length tie. |

### New candidates triaged in this pass

1. **C1 × C6 top-up interaction — confirmed.** Once the C1 filter is on, a
   deposit's row is active only while `blocks.confirmed` is true *for the row's
   current `blockhash`*. A top-up rewrites `blockhash` to the top-up block
   (`StakeService.java:390`), so an **unconfirmed** top-up temporarily removes
   the validator from the active set, and the original deposit output is no
   longer matched by `getStakeDepositByOutput`. This is the same root cause as
   C6 and must be fixed by the `stake_bonds` set, not by loosening the C1
   filter. No code changed: it would move proposer selection, which is blocked.
2. **M2b — confirmed and fixed** (see matrix).
3. **L9 — confirmed** (see matrix); the denominator fix belongs with the
   fork-choice activation.
4. **L2 — confirmed**; deferred with rationale above.
5. **M4b/L5 — confirmed residual.** Admission now applies M1/M3/M4a, so the
   *admission* rules are much closer to the block rules, but the producer's
   `batch` short-circuit is unchanged. The correct next step is a
   producer-vs-peer parity test that builds a block with the producer and feeds
   it to a peer verifier, then enabling the check behind an activation. Without
   that fixture the existing P1/P3 tests regress (they rely on locally built
   double-spend blocks).

### Changes made in pass 2

| Finding | Change | Test |
|---|---|---|
| P4 | `evaluateSolidityForParallel` no longer forces `Success` when the gate is active; the main store re-checks | none yet (same-batch predecessor fixture) |
| L1 | per-group outcome in `BlockSaveService.batchTransactionGroup`; `PartialBatchException` carries only the failed transactions | `MempoolDedupTest.partialBatchSaveRequeuesOnlyTheFailedGroup` |
| M2b | bounded `evictedInclusions` record + scheduled `reconcileEvictedInclusions` after a lease | `MempoolDedupTest.evictedTxWhoseBlockNeverConfirmsIsRestored`, `evictedTxThatConfirmsIsNotRestored` |
| M8b | whole-block capacity pre-check and prefix rollback in `submit(Block)` | `MempoolDedupTest.blockAdmissionRejectsAtomicallyWhenCapacityIsShort` |

### Verification record (pass 2)

| Command | Result |
|---|---|
| `mvn -B clean install -DskipTests` | BUILD SUCCESS (all 13 modules) |
| `mvn -B -pl bigt-ai-servercore test -Dtest=MempoolDedupTest,MempoolServiceTest,BlockSaveService*Test,ServiceBase*Test,PosConsensusHardeningTest,StakeIT` | 75 tests, 0 failures, 0 errors |
| `helper/check-layer-deps.sh` | `layer-dependency guard: OK` |
| `mvn -B verify -DskipITs` | see `/tmp/opencode/verify.log`; the suite is environment-sensitive (PostgreSQL absent) and is not a pass/fail signal for the changed files |
| Layer0 integration tests (`ConfirmedReferenceConflictIT`, `L0AdmissionHardeningIT`, `ConsensusPhase0HarnessIT`) | **not run**: no `DB_HOSTNAME`/PostgreSQL in this environment |

The new tests are red on the pre-change code by construction: `M8b` (the old
loop never incremented the counter, so a block of two txs was accepted with a
cap of one), `M2b` (no record existed, so nothing was restored), and `L1` (the
old catch re-queued the whole window). `P4` has no test yet.

### Coverage gaps that remain

- No test for P2 (invalid-block rehabilitation), P4 (parallel solidify),
  a REAL-reorg STAKE/SLASHING revert (the wiring is in place since pass 3 but
  the direct-call fixtures do not exercise it), or the two-node schema digest.
- C5 container promotion (two confirmed containers of one evidence, revert the
  applied one) and the C6 activation backfill have no fixture.
- P5 byte replacement and P7 have no fixture.
- L2/L9/L10 and every consensus fix in the matrix are source-confirmed but have
  no repro test yet; per the review rule, none of them was changed.


## Consensus

Phased design for C1–C9 (target invariants, per-phase activation heights, test
plan, open questions): `plan/l0-consensus-redesign.md`. The current
implemented/blocked split is recorded in that note's status header and in the
pass-2 matrix above; the per-finding text below still describes the original
defect, and the pass-2 matrix is authoritative for its current state.

### C1 — PoS state transitions only run in a confirm path production never calls

- Files: `bigt-ai-servercore/.../store/BlockStoreService.java`
  (`updateChain()` → `updateChain(false)`; `confirmDo` / `unconfirmDo`);
  `schedule/UpdateChainService` and `SyncBlockService` (only callers, no-arg);
  `ServiceVerifyReward.processConfirmedPosState`.
- Observed: `updateChain()` is `updateChain(false)`, and
  `if (confirmTimebox) updateConfirmedTimeBoxed();` is the only route to
  `confirmDo`. Every caller uses the no-arg form, so `confirmDo`/`unconfirmDo`
  are dead in production (verified). The hooks that live only there —
  `applyInactivityLeak`, `applySlashingConfirmed`/`applyExitConfirmed`,
  `processWithdrawals`, `finalizeCheckpoint`, and the stake/slash/exit reverts
  in `unconfirmDo` — never run. STAKE/SLASHING/EXIT are applied at *connect*
  time (`BlockStoreService.connect`, `BlockSaveService.notifyChainDerived`) and
  never reverted; `getActiveStakeDeposits` has no confirmed filter.
- Consequence: a STAKE block that loses a double-spend race, or sits on an
  orphaned branch, remains active stake on the nodes that received it. Validator
  sets diverge and feed snapshots, GHOST weight and attestation acceptance.
  Withdrawals never release; inactivity leak (plan 0.2), graded-slash confirm
  side (2.3) and exit queue (3.3) are inert despite being marked done.
- Fix: move the stake/withdraw/leak transitions into the path that does run
  (`verifyRewardChainConfirmReferenced` / its unconfirm), in chainlength order,
  and filter active deposits to confirmed stake blocks. Activation-gated.
- Tests: `PoSTest`, `StakeIT`, `RewardServiceTest` call `confirmDo` directly,
  which hides the gap. Missing: a test that only drives `updateChain()`.
- **Correction (2026-11-29, re-checked in the tree):** the "never reverted" half
  is wrong. `BlockStoreService`'s unconfirm path already reverts chain-derived
  state per unconfirmed block — `StakeService.revertStakeBlock`,
  `revertSlashingBlock`, `revertExitBlock`, `resetReferencedWithdrawables` and
  `CasperService.revertInactivityLeak`. What actually remains for C1 is narrower:
  (a) transitions are applied at CONNECT and on save (`notifyChainDerived`), not
  at confirm, so state is live before the block is confirmed;
  (b) `getActiveStakeDeposits` filters `activated_epoch/slashed/exiting` but not
  "the deposit's block is confirmed", so an unconfirmed STAKE deposit counts as
  active; (c) no test exercises the revert path at all. The dead `confirmDo`
  observation still stands.

### C2 — Proposer election seed is node-local finality

- Files: `RandaoService.selectionMixForSlot` (returns `randao/fseed`),
  `ServiceBaseCheck.verifyProposerSignature` / `verifyBeaconSlotData`,
  `CasperService.persistFinalizedSelectionSeed`, `SlotTickService.epochTick`,
  `CasperService.canSwitchJustification` (uses `System.currentTimeMillis()`),
  `votedStakeFromChain` (excludes a gossip-fed equivocator registry).
- Observed: the seed is the latest finalized hash *on this node*. Finality is
  evaluated on a 5 s wall-clock tick, once per epoch change, with a wall-clock
  justification switch and a gossip-fed equivocator set; peers can also move it
  (C4). Two honest nodes can therefore hold different seeds and compute
  different expected proposers for the same slot; one defers the other's
  beacon indefinitely and produces a competing one.
- Fix: bind the seed to the beacon's own ancestry (e.g. the epoch-boundary hash
  at `slot/32 − 2` on its prev-reward chain); make justification a pure function
  of `(prevRewardHash, epoch)`. Activation-gated.
- Tests: `PosConsensusHardeningTest`, `EpochAttestationFinalityIT`,
  `FinalitySurvivesRestartIT` are single-node; no skewed-tick two-node test.

### C3 — Proposer authentication falls back to any historical depositor

- Files: `ServiceBaseCheck.bootstrapProposerOk` (iterates
  `getAllStakeDeposits()`, incl. slashed/exiting keys), the `bootstrapWindow`
  condition (`snap == null || snap.isEmpty() || !finalizedSelectionSeedIsChainFact`),
  reorg leniency (`ServiceVerifyReward` `setReorgElectionLenient(true)`),
  `SlotService.slotSequenceValid` (only `slot > prevSlot`, no wall-clock bound),
  `SlotService.prunePosState` (deletes old snapshots),
  `SyncBlockService` raising `peerFinalizedChainLength` from any single peer.
- Trigger: a staker (even a slashed one) publishes a beacon at `now + 3 epochs`.
  No snapshot exists, so the bootstrap path accepts it; honest proposers then
  fail `slot > prevSlot` and production halts while the attacker extends the
  chain. Also reachable through pruned history or one peer advertising a huge
  finalized length.
- Fix: reject beacon slots `> wallSlot + skew`; never accept on "any deposit"
  (defer instead); keep snapshots for the finality horizon; restrict reorg
  leniency to the elected proposer under the winning branch's snapshot; require
  a peer quorum for finalized-length hints. Activation-gated.
- Tests: none for future-slot beacons or pruned snapshots.

### C4 — One peer can make a node finalize and pin its own branch

- Files: `SlotTickService` → `CasperService.adoptFinalizedAnchor`,
  `SyncBlockService.getBestPeerFinalizedCheckpoint` (single highest claim).
- Observed: the anchor is accepted when its hash equals this node's own
  chain-derived boundary; the epoch comes from one peer. A node on a temporary
  minority fork finalizes it, then `handleNewBestChain` refuses the majority
  chain forever (`splitCl < finLen`) and its `fseed` changes (C2).
- Fix: peer quorum plus on-chain ≥ 2/3 vote evidence, or accept only at/below
  the node's own justified checkpoint. Tests: none.

### C5 — Competing SLASHING blocks mint to different keys on different nodes

- Files: `CasperService.processVote` (per-node `slashingReported`),
  `StakeService.checkSlotSightingForEquivocation`, `applySlashingBlock`
  (first-applied wins), `slashingMintTxHash(block)`, `slashingPenalty`
  (depends on locally applied slash count; `slashingEpochOf` = current epoch
  because withdrawable epoch is always −1, see C1).
- Consequence: nodes that saw different SLASHING blocks first mint the
  whistleblower reward/refund under different tx hashes and to different
  reporters; a later spend of one is rejected by the other — UTXO sets split.
- Fix: apply slashing at confirm in chain order; key mints by
  `(validator, evidence hash)`; deterministic reporter. Activation-gated.
- Tests: `PoSTest` slash cases are single-block.

### C6 — Stake top-up unbonds the original deposit

- Files: `StakeService.applyStakeBlock` (top-up branch →
  `updateStakeDepositAmount(pubkey, sum, block.getHash(), tx.getHash(), …)`),
  `DatabaseFullBlockStore` (overwrites `blockhash`/`txhash`),
  `ServiceBaseCheck` bond guard → `getStakeDepositByOutput`
  (`WHERE blockhash=? AND txhash=?`), `confiscateBond`, `mintSlashingRefund`.
- Trigger: deposit 32 (A), top up 32 (B), spend A (no longer guarded), get
  slashed: only B is burned but the refund is computed on 64. Re-applying A
  after B also double-adds A (idempotency compares the overwritten blockhash).
- Fix: one row per bonded output; confiscate all; idempotent per block hash.
- Tests: none for top-ups.

### C7 — Validator snapshots are write-once, node-local and not reorg-aware

- Files: `SlotService.snapshotValidatorsForEpoch`
  (`if (getPosState(...) == null)` from local active deposits), no delete on
  unconfirm; `ServiceBaseCheck.checkSlashingSolidity` and `applySlashingBlock`
  use `expectedProposerPubkey` (snapshot + local `fseed`).
- Consequence: a snapshot frozen on a losing branch permanently changes that
  node's expected proposers; proposal-equivocation SLASHING blocks become
  invalid on nodes whose seed moved, so syncing nodes reject mesh-confirmed
  blocks.
- Fix: key snapshots by boundary beacon hash, delete on unconfirm; verify
  against the slot-bound seed (C2). Tests: none.

### C8 — Fee rewards are never paid (epoch domain mismatch)

- Files: `SlotService.proposeBeaconBlock` and `ServiceBaseCheck` verifier call
  `votersForEpoch(epoch - 2, …)` with the wall-clock slot epoch;
  `CasperService.votersForEpoch` compares `att.getTargetEpoch()` (chain epoch).
- Observed: the voter set is always empty, so the fee pool is silently burned
  (plan 2.1 is inert). Fixing only the domain would introduce divergence,
  because `votersForEpoch` walks from the local confirmed tip rather than the
  beacon's parent. Fix both, activation-gated. Tests: `EpochRewardTest` covers
  only `planEpochRewards`.

### C9 — EXIT/SLASHING validity depends on current mutable state

- `checkExitSolidity` requires `!dep.isSlashed()` and `activatedEpoch >= 0`
  *now*; a syncing node that already applied a later slash rejects a historical
  EXIT the mesh confirmed. Evaluate against stake state at the block's parent.

### C10 — `processWithdrawal` endpoint takes a caller-chosen epoch

- Status: **fixed** — the endpoint ignores the caller-supplied epoch and uses
  the node's chain epoch.
- `layer0-server` `DispatcherController` → `processWithdrawal`, protected only
  by the optional `server.apiKey` (`BaseDispatcherController` allows the call
  when unset). `{"epoch": 9e18}` releases/deactivates stake rows on that node
  only. Remove it, or ignore the epoch and require auth. Not a consensus change.

## Payment / TRANSFER transactions

### P1 — A spend of a parked double-spend sibling's output confirms

- Files: `ServiceBaseConfirmation.addAllUnconfirmedBlocks`,
  `hasMissingDependency`, `spentByOther`;
  `ServiceVerifyReward.verifyRewardChainConfirmReferenced`;
  `Layer0HandlerConfiguration` (L0 TRANSFER → `NoOpConfirmHandler`);
  `StablecoinTransferHandler.checkPreConfirm` (the `solid < 0` source check is
  ORDER-only).
- Observed: the sweep and beacon connect only ask whether an input outpoint is
  spent, never whether its creating block is confirmed or still valid. A parked
  double-spend loser keeps its outputs in `outputs`.
- Trigger: D1 and D2 both spend `op`; D1 confirms, D2 is parked; C spends D2's
  output X2. `spentByOther(X2)` is `NoConflict`, so C is referenced and
  confirmed — `op` has effectively been spent twice.
- Fix (activation-gated): reject an input whose source block has `solid < 0`
  or is neither confirmed nor accepted in the same beacon set (sweep + pre-confirm).
- Tests: `SiblingBatchDeadlockIT` covers the sibling only;
  `ValidatorServiceTest.testSolidityTXDoubleSpend` is `@Disabled`.

### P2 — Invalid blocks are rehabilitated and confirmed

- Status: **fixed** behind `L0ConsensusFixGate` — a reference that
  `solidifyBlocks` leaves `solid < 0` is dropped instead of confirmed.
- Files: `ServiceBaseConfirmation.rehabilitateInvalidBlocks`
  (`store.updateBlockEvaluationSolid(hash, 0)` with no re-check, default on via
  `pos.invalidBlockRetry=true`); `verifyRewardChainConfirmReferenced`
  (`solidifyBlocks(...)` then confirms every reference without re-reading the
  result); `confirmBlockTransactionSpentBatch` (no existence check).
- Trigger: gossip a TRANSFER block spending a victim's output with a garbage
  signature and no outputs. It is stored `solid=-1`, reset to 0, referenced,
  re-marked Invalid by `solidifyBlocks` but still confirmed: the victim's
  output is marked spent and its value lands in the epoch fee surplus.
- Fix (activation-gated): after `solidifyBlocks`, drop/veto references whose
  `solid != 2`; rehabilitation must re-run `checkSolidity`.
- Tests: none (`SettlementVetoConfirmationTest` covers ORDER only).

### P3 — Beacon connect removes the wrong blocks after `hasSpentInputs`

- Status: **fixed** behind `L0ConsensusFixGate` — the gate now drops exactly
  the blocks it flagged and never the beacon.
- File: `ServiceVerifyReward.verifyRewardChainConfirmReferenced` (the
  `hasSpentInputs(...)` / `removeIf(chainlength > 0)` block, and
  `mergeConflictCache(loadLatestSweep())` earlier). Same bug as reported by the
  consensus pass (originally C-L0-4).
- Observed:
  ```java
  if (hasSpentInputs(allApprovedNewBlocks, true, store)) {
      allApprovedNewBlocks.removeIf(bw -> bw.getBlockEvaluation().getChainlength() > 0);
  ```
  `removeIf` drops already-confirmed blocks; the unconfirmed conflicting block
  stays. `hasSpentInputs` is `anyMatch` and only writes the DB. The spent batch
  overwrites `spenderblockhash` unconditionally. The sweep conflict cache is
  keyed by outpoint only and reused across head changes.
- Trigger: B1 confirmed spending `op`; one elected proposer references B2
  (also spends `op`); every honest node confirms B2. A later rollback of B2
  unspends `op` although B1 still spends it. The beacon does not have to be
  malicious: re-referencing an already-confirmed block is an explicitly
  supported case (the comment above the gate says so), and any stale reference
  set that names a conflicting loser reaches the same predicate.
- Mechanism confirmed by test (2026-11-29): the winner's spend is reassigned to
  the loser (`outputs.spenderblockhash` = B2) and the loser is confirmed with a
  positive chainlength although the gate had just parked it (`solid=-1`).
- Order dependence (why it is intermittent live): `prefetchTransactionOutputConflicts`
  caches ONE verdict per outpoint, resolved from whichever claimant it visits
  first. If the already-confirmed spender is visited first, `spentByOther`
  answers `NoConflict` (claimant == spender and `confirmed`) and the gate never
  fires — the beacon is then rejected by the in-set conflict check instead
  (`conflicts exist between the current set of`). The attack therefore only
  lands when the loser wins the iteration order, i.e. it depends on block-hash
  ordering. A test that names both blocks is flaky for this reason.
- Minimal attack is two references, not one: with only the loser in the set,
  `removeIf` also drops the beacon and `size() <= 1` returns early, so nothing
  is confirmed. One extra pending (innocent) reference keeps the set larger
  than one and lets `confirmBlocksSorted` confirm the loser.
- Second half of the same predicate: when the gate fires, the beacon itself is
  removed from its own confirmation set, so its references silently never
  confirm. A fix must drop the flagged blocks without dropping the beacon.
- Fix (activation-gated): remove exactly the flagged wraps or reject the
  beacon; don't reuse sweep results across heads; key the cache by
  `(outpoint, claimant)`; `UPDATE ... WHERE spent=false OR spenderblockhash=?`.
- Tests: `ConfirmedReferenceConflictIT` reproduces this on the production
  gossip path. Before the fix it failed with

  ```
  op.spent=true op.spender=<loser> (winner=<winner>)
  loser.confirmed=true loser.chainlength=5 loser.solid=-1
  ```

  and it is green with `l0.consensusFix.activationHeight=0`. It also goes green
  under a hand-written "drop the flagged wraps" patch (verified before the fix
  was written), so it is a real guard rather than an over-assertion.

### P4 — Parallel solidify forces Success without validation

- Status: **fixed** behind `L0ConsensusFixGate` — the forced
  `getSuccessState()` is replaced by a real `checkSolidity` on the main store.
- File: `ServiceBase.solidifyBlocks` parallel branch (`pos.parallelSolidify`,
  default true): on `MissingPredecessor`, `if (prev != null && prevBranch != null
  && allInputsExist(b, store)) st = SolidityState.getSuccessState();`.
- Observed: `MissingPredecessor` is returned before conservation and signature
  checks, so a block whose input is created earlier in the same batch is marked
  Success unchecked. The sequential path re-runs `checkSolidity`, so nodes with
  `pos.parallelSolidify=false` already disagree.
- Fix: replace the forced Success with `checkSolidity(b, false, store, false)`
  on the main store. Confidence medium (timing-dependent trigger). Tests: none.

### P5 — Block hash does not commit memo / dataSignature / PQ bundles

- `Transaction.getHash` uses `bitcoinSerializeWithoutMemoAndDataSignature`; the
  merkle leaf is the tx hash; the sighash covers the full serialization. A relay
  that flips the memo keeps the block hash but breaks the signature; the first
  copy stored (`solid=-1`) is never replaced (`putUpdateStoredBlock` ignores
  duplicates). Non-fork fix: replace stored bytes when a validating copy
  arrives. Committing the fields in the leaf is a hard fork.

### P6 — Payment notifications never fire

- Status: **fixed** — the three queries no longer filter on the unused
  `outputs.confirmed` column.
- `NotificationStore.findConfirmedPaymentTxs` / `findOutputsToAddress` /
  `findFinalizedOutputs` filter `o.confirmed = TRUE`; no main code sets it
  (documented as stale/unused). Use the block-derived confirmed state.
  `NotificationStoreTest` inserts `confirmed = TRUE` directly. `getOutputsAsOf`
  (L1 `SecuritySnapshotService`) has the same filter. Not an L0 consensus change.

### P7 — TOKEN_CREATION can mint BIG via an extra coinbase tx (shared core, L1)

- `ServiceBaseCheck.checkFullTokenSolidity` / `checkFormalTokenSolidity` allow
  outputs of the issued token `|| isBIG()` in any tx, and coinbase is allowed
  in any tx of a TOKEN_CREATION block. L0 does not allow TOKEN_CREATION, so
  this affects L1 chains; fix (tx 0 only, issued token only) needs L1 gating.

## Mempool / admission

None of these change L0 consensus, but they change which transactions an L0
builder places into blocks, so they still need approval.

### M1 — L0 admission never rejects confirmed-spent inputs

- Files: `MempoolService.verifyTransaction` (non-durable path only checks the
  input exists; `isSpent()` is checked only on the durable/ORDER paths),
  `pruneSpentOutpoints` (drops the guard once the input is spent),
  `reSubmitUnsealed`, `ServiceBaseConfirmation.reconcileInvalidatedBlock`
  (comment assumes re-verification rejects spent inputs — false on L0),
  `ServiceBaseCheck` (`if (batch) return Success`).
- Trigger: replay a different spend of an already-confirmed outpoint after the
  guard is pruned or after restart. It is admitted (no fee ever paid), batched
  with honest txs, parked, and the reconcile re-queues it and its batch-mates
  together — a livelock every slot.
- Fix: on the non-durable path throw `ConflictPossibleException` when
  `utxo.isSpent()`. Tests: gap.

### M2 — Pending txs are never evicted when another builder includes them

- Nothing removes a pending tx when a block containing it is saved or
  confirmed; only the outpoint guard is pruned. On builder rotation the new
  builder re-batches already-included txs into duplicate blocks; non-builders
  fill the 4,000 cap with confirmed txs. Fix: evict on save/confirm, or recheck
  at drain time.

### M3 — L0 admits L1 payload types it can never include

- `MempoolService.getTransactionType` maps L1 class names (`OrderOpen`,
  `SecurityActionInfo`, `EVMTransactionInfo`, …) to block types that
  `Layer0Params.getAllowedBlockTypes()` rejects. Input-less such txs need no
  fee/signature, so ~4,000 of them fill every L0 mempool; `saveBatchBlock`
  throws "Block type … is not allowed" and `requeue` (no re-verification)
  re-adds them forever, logging per tx and leaking `synchronous_commit=off`
  (L4). Fix: reject at admission when the type is not allowed; drop instead of
  re-queue on deterministic `VerificationException`.

### M4 — Mempool rules are weaker than block rules; the producer skips batch checks

- Mempool lacks the bonded-stake and burned-address checks and requires a fee
  only when BIG is an input; the block rule needs at least one fee payer.
  The producer saves batch blocks without the tx checks (`if (batch) return
  Success`) and marks them validated, while peers run the full check, so the
  producer's beacon can reference a block peers consider invalid. Fix: add the
  missing checks at admission and require `FEE_DEFAULT` per tx (or per batch).

### M5 — Transiently rejected tx id is blacklisted (behaviour kept by N1)

- `isDuplicateResubmission` records the id before validation. A retry after a
  transient failure ("UTXO not found", DB error) returns `false`; the
  controller still writes MEMPOOL, broadcasts and returns OK. 100k rejected ids
  also flush `seenTxIds` wholesale. Fix: record only after successful admission.
  `MempoolDedupTest.rejectedL0ResubmissionReturnsTheHistoricalResult` pins the
  current behaviour.

### M6 — Check-then-act outpoint race on L0 (behaviour kept by N2)

- `checkMempoolConflicts` (`containsKey`) → verify → `finishCheckAndAdd`
  (`put`). Concurrent HTTP/Kafka/gossip threads can both admit spends of one
  outpoint. Fix: `putIfAbsent` before verify with rollback.
  `MempoolDedupTest.nonDurableOutpointMapOverwritesLikeHead` pins the overwrite.

### M7 — `pendingTxnsByType` is a plain `EnumMap` mutated concurrently

- `computeIfAbsent` races can lose a queue; its txs stay counted and guarded
  but are never drained. Fix: pre-populate all queues or use a concurrent map.

### M8 — L0 `batchBlock` double-queues and bypasses capacity

- `BlockService.batchBlock` both `mempoolService.submit(block)` and
  `store.insertBatchBlock(block)`; with both batchers enabled (prod) every tx is
  drained twice into twin blocks. Capacity/size are checked per block, not per
  tx, and a mid-block rejection skips `mempoolSize.addAndGet`, letting the
  counter drift. ORDER already uses a single queue.

### M9 — `evictTokenTransactions` leaves the dedup entry

- Evicted txs keep MEMPOOL status forever and their resubmission is silently
  acknowledged. Fix: `seenTxIds.remove` and mark DROPPED.

### M10 — Duplicate submit overwrites a sealed status to MEMPOOL

- `BaseDispatcherController` upserts MEMPOOL with a null block hash on every
  submit; a BATCHED/CONFIRMED tx then reads MEMPOOL forever and
  `reconcileInvalidatedBlock` can no longer find it. Never downgrade a sealed
  status.

### M11 — Gossip frame length trusted before allocation

- `GossipProtocol.handleConnection`: `int len = in.readInt(); byte[] data = new
  byte[len];` on the unauthenticated p2p port. A few ~1 GB frames OOM the node.
  Cap `len` at the max block size; reject ≤ 0.

## Low

- **L1** (mempool) A failed sub-block in `batchTransactionGroup` re-queues the
  whole group, including txs in sibling blocks already saved → twin blocks.
- **L2** (mempool) Unknown L1 class names default to TRANSFER and land
  unvalidated in L0 TRANSFER blocks (value conservation still holds).
  Rejecting them is consensus-adjacent.
- **L3** (mempool) `submitTransactions` now stages/rolls back on L0 too; benign,
  but it contradicts the "L0 unchanged" claim in the order review.
- **L4** (mempool) `saveBatchBlock` sets `setBatchDurability(true)` without a
  `finally`; an exception leaks `synchronous_commit=off` to pooled connections.
- **L5** (payment) The fee gate is per block, not per tx; gossip-delivered
  blocks skip the mempool's per-tx fee. Consensus change if tightened.
- **L6** (payment) No MINIMALDATA/SIGPUSHONLY: third parties can re-encode
  scriptSig pushes and change the tx id.
- **L7** (payment) ECDSA path accepts SIGHASH_NONE/SINGLE (`Script.executeCheckSig`
  TODO); SINGLE beyond outputs signs the constant `0100…` hash.
- **L8** (payment) `posState("fee")` / `SlotData.feePool` are accumulated at
  save time (including invalid blocks) and never read by the reward logic.
  *Correction (2026-11-29):* not dead code — `BlockFeeAccountingTest` asserts the
  accumulator in three cases, so "delete it" is wrong. The finding is that the
  value is accumulated but not consumed: either wire it into the epoch pool or
  stop maintaining it, and remove the test deliberately with that decision.
- **L9** (consensus) `shouldAdoptBranch` majority denominator includes
  not-yet-activated deposits (`getActiveStakeDeposits(Long.MAX_VALUE)`).
- **L10** (consensus) Same-slot / same-chainlength tie-breaks prefer the higher
  hash over GHOST weight; deterministic but grindable by an equivocating proposer.

## Reviewed and found sound

- Mempool: L0 never takes the durable ORDER branch (`durableAdmissionStore()`
  is null, `CorePostgreSQLFullBlockStore` is not a `DurableAdmissionStore`);
  signature (`correctlySpends`) and per-token conservation at admission;
  in-tx duplicate outpoints rejected by `tx.verify()`; `requeue` restores
  guards and `remove(op, hash)` only removes the owner's entry; batch byte cap
  and per-tx size cap on HTTP/gossip/Kafka; reorg re-mempool waits for adoption
  commit; block-level `checkAllowedBlockType` keeps L1 block types out of the
  L0 DAG.
- Payment: duplicate inputs within a tx and across a block; negative values
  rejected and amounts are BigInteger; per-token conservation (input-only
  tokens are burned); coinbase rejected in TRANSFER blocks; PQ path signs
  SIGHASH_ALL; multisig thresholds enforced by script; bonded-stake spend guard
  in block validation; `L0AnchorHandler` conservation and owner checks;
  epoch reward split is exact and BIG-only; rollback unspends only when this
  block is the spender; zero-value outputs skipped; stablecoin transfer policy
  not registered on L0; `PaymentTransactionService`/`OutputService`/
  `PayMultiSignService` are off-chain wrappers.
- Consensus: attestation message hash covers all fields and the verdict cache
  key includes the signature; validator duty guard persists before signing;
  monotone-finality reorg guard and materialize-before-unwind; checkpoint cache
  never re-roots finalized checkpoints; deterministic GHOST tie-break,
  proposer selection over an ordered snapshot, and attestation root ordering;
  slashing evidence form (a) requires both signatures, other forms fail closed;
  scheduler re-entrancy guards; handler registration is idempotent with no L1
  arms.

## Suggested order of work

All Critical/High consensus and payment fixes change L0 block acceptance and
need an activation height plus explicit approval (`AGENTS.md`).

1. Payment safety, narrow and testable: P3, P2, P4, P1 (each is a local
   connect/sweep guard; write a failing verifier-side test first).
2. Admission hygiene that does not change consensus: M1, M3, M11, M5–M10, L4.
3. Consensus redesign items, which need a design note: C1 (move PoS state to
   the live confirm path), C2/C7 (slot-bound seed + reorg-aware snapshots),
   C3/C4 (future-slot bound, no depositor fallback, peer quorum), C5/C6
   (deterministic slashing, per-output bonds), C8.

## Coverage gaps

- No test drives the production `updateChain()` path for PoS state (C1).
- No two-node test with skewed epoch ticks or divergent finality (C2, C4).
- No verifier-side double-spend test at beacon connect for P1; P3 now has a
  failing one (`ConfirmedReferenceConflictIT`). Still missing: invalid-block
  rehabilitation test (P2), parallel-solidify test (P4).
- `MempoolDedupTest` pins the L0 behaviours behind M5/M6; changing them requires
  updating those assertions deliberately.
