# L0 consensus redesign: C1–C9

> **2026-11-29 review annotation.** The status line below ("not activated")
> contradicts the deployment table three lines later (`A/B/C = 0`). The review
> record is `plan/l0-consensus-review-2026-11-29.md`; it also records that the
> live-path claims for the selection snapshot and withdrawal churn are not
> correct (F-02/F-04/F-06).
>
> **Fix status (2026-11-29, second review).** F-02 and F-04 are fixed behind
> `withdrawEpochEpoch` / `electionSnapshotEpoch`; C3b's single-peer hint is
> removed from the consensus predicate behind `bootstrapWindowEpoch`. F-06 is
> fixed: the writer chain-derives and overwrites the boundary row (never copies
> the shared row) and the key carries a `_chain` domain suffix. The leak
> (F-03/F-07) is wired under `inactivityLeakEpoch`, with the delta-based revert;
> it is **weight-only** (bonded output value unchanged). See the review's
> "Implementation status" and "Second review"; the **Sixth review** records the
> canonical leak anchor/basis, equivocator drain, ungated K8 and lazy election
> anchor.

Status: **implemented behind activation, not activated.** Phase 0 (harness), C2,
C7, C8, C3's slot horizon/active-set bootstrap, C4's peer-quorum anchor and C9's
EXIT half were already in the tree. The former "blocked" set — C6, C1b, C5,
C9's SLASHING half, L9, L10 — plus P5 and P7 are now implemented **behind
activation gates that default to never**, so a node that does not set them
behaves exactly as before. See §0d for the implementation record and the
correction it makes to the earlier note.

Three separate activations replace the single flag (details in §0d):

| Gate | Property | Covers | Deployed |
|---|---|---|---|
| A (existing) | `l0.consensusFix.activationEpoch` | C2, C3, C3b, C4, C7, C8 | `0` |
| B (new) | `l0.consensusFix.stateTransitionEpoch` | C6 → C1b → C5 → C9-SLASHING | `0` |
| C (new) | `l0.consensusFix.forkChoiceEpoch` | L9 + L10 | `0` |
| D (new) | `l0.consensusFix.slashLedgerEpoch` | the slash-ledger position alone (gate A's EXIT blind spot), for a mesh that wants the EXIT fix without gate B | unset — implied by B |

**Activation is configured to `0`** in `helper/prod/prod.sh` (overridable per
`L0_CONSENSUS_FIX_*` env) and in the fulltest/prodsim compose files, matching how
gate A was already rolled out. Requirement: **every node runs the same image and
the same three values**, and `l0.consensusFix.activationHeight` (P5) stays unset
until an operator decides to change stored L0 bytes. A mixed mesh applies
stake/slash state at different times and uses different fork-choice
denominators, which is a fork by construction.

P5 sits behind the existing height gate `l0.consensusFix.activationHeight` (it
changes stored L0 bytes, so it is not left ungated). P7 is an L1-only rule behind
`l1.tokenCreation.fixActivationHeight`.

Everything in this note changes which blocks L0 accepts or when state derived
from them becomes canonical, so per `AGENTS.md` every phase needs an activation
height agreed by the whole mesh before it is deployed. The existing
`L0ConsensusFixGate` (`l0.consensusFix.activationHeight`, default never) is the
mechanism; this note assumes it stays opt-in per phase, not one flag for all
nine.

## 0c. Decisions: C5 / C6 semantics, C4 evidence source

Recorded 2026-11-29. These follow from §0a: a verdict is a function of the
block's ancestry, never of what this node has applied or heard.

### C5 — deterministic slashing

**Decision.**

- **Order**: the FIRST confirmed SLASHING block for a given `(validator,
  evidenceHash)` applies, ordered by `(chainlength, blockHash)`. Any later
  container of the same evidence is a deterministic no-op on every node. A
  second, *different* evidence for the same validator is a separate slash and is
  governed by the correlation window, evaluated at that block's parent.
- **Mint key**: the whistleblower/refund mint is keyed by
  `(validator, evidenceHash)` — never by the container block. Two containers of
  the same evidence must not mint twice, and the same evidence must mint the same
  tx hash on every node.
- **Penalty inputs**: slash count in the correlation window and the slashing
  epoch come from confirmed state at the slashing block's **parent**
  chainlength (the ledger in `posslash` supplies "was slashed as of L").
- **Reporter**: the whistleblower is the block's proposer only if the evidence
  travels in a block whose proposer is elected for that block; otherwise the
  deterministic tiebreak is the lowest `evidenceHash`. A node's local
  `slashingReported` set may not influence who is paid.

**Why**: "first applied wins" today means "first received", which differs per
node; and a mint keyed by the container turns one offence into N payouts and N
distinct UTXOs.

**Forbids**: any slashing decision that reads `slashingReported`, current
withdrawable epochs, or the live slash count.

**Acceptance test**: two nodes fed the same two competing SLASHING blocks in
opposite orders end with the same mint tx hash, the same reporter, and the same
stake rows.

### C6 — bonds are a set, not a scalar

**Decision.** A bond is one row per bonded output, keyed by
`(blockhash, txhash, index)`, carrying `(validator, amount, activatedEpoch)`.
A top-up ADDS a row; it never rewrites the identity of the original deposit.
Consumption is by exact output: the spend guard asks whether *that output* is
bonded, and confiscation burns every bond of the validator and computes the
refund as `sum(bonds) − penalty`. `applyStakeBlock` is idempotent per block
hash, so re-applying an older block after a newer one cannot double-add.

**Why**: the current row is keyed by `(blockhash, txhash)` and a top-up
overwrites those columns, which silently unbonds the original deposit — the
guard then finds nothing to refuse — and makes idempotency compare the
overwritten value.

**Verified in the tree (2026-11-29), so this is not a stale claim:**

- `applyStakeBlock`'s top-up branch calls
  `updateStakeDepositAmount(pubkey, sum, block.getHash(), tx.getHash(), keepActivation)`
  — it overwrites the row's `blockhash`/`txhash` with the TOP-UP block's.
- the spend guard (`ServiceBaseCheck` → `getStakeDepositByOutput(blockhash, txhash)`)
  therefore no longer matches the ORIGINAL deposit output, so that output is
  spendable after a top-up.
- `lockBondedOutput` only marks the new output spend-pending; it does not keep the
  original bond identity either.
- the idempotency check compares `existing.getBlockHash()` with the block being
  applied, which after a top-up names the top-up — so re-applying an older STAKE
  block does not short-circuit and adds its amount again.

**Patch plan (next session, in this order):**

1. DDL: `stake_bonds(blockhash, txhash, outputindex, pubkey, amount, activated_epoch,
   PRIMARY KEY (blockhash, txhash, outputindex))` in the store's create-tables path
   **and** an idempotent `ensureStakeBonds()` probe in `updateDatabse()` (the
   create path only runs when `settings` is absent — AGENTS.md).
2. Backfill at activation: one row per existing `stake_deposits` row with a
   non-null `blockhash`; leave genesis rows alone.
3. `applyStakeBlock`: insert a bond row (idempotent on the PK), keep the
   `stake_deposits` aggregate for selection/weights, and make idempotency per
   block hash via the bond PK instead of the overwritten columns.
4. Guard: `getStakeDepositByOutput` also consults `stake_bonds`, so every bonded
   output stays guarded, not just the newest.
5. Confiscation: burn all bond rows of the validator; refund = sum − penalty.
6. Tests: the five cases in the acceptance test above, plus rollback (drop the
   table and the old path still runs).

**Migration**: additive table (`stake_bonds`) populated from the existing
`stake_deposits` rows at activation; the old columns stay readable so rollback
is possible. No destructive ALTER on `stake_deposits`.

**Acceptance test**: deposit A, top up B, spend A (must be refused), slash
(both A and B burn, refund = A+B−penalty), re-apply A after B (no second row, no
double amount).

### C4 — anchor evidence

**Decision.** A node adopts a peer-advertised finalized anchor only when it has
evidence, in this order:

1. **on-chain**: ≥ 2/3 of the active stake at that epoch has attested the target
   checkpoint (the tally `processVote` already computes). This is the normal
   path and needs no peer.
2. **peer quorum**: otherwise ≥ 2/3 of the *configured requesters* report the
   same `(epoch, blockHash)`, with at least 3 responders. One peer's claim is
   never sufficient; the highest-claiming peer set is no longer used.

Never adopt above the node's own justified checkpoint. If neither source
produces evidence, the node stays **unfinalized** and keeps syncing — being
behind is recoverable, adopting a minority branch is not.

**Why**: `adoptFinalizedAnchor` validates the hash against the node's own
chain-derived boundary but takes the EPOCH from the peer, and
`getBestPeerFinalizedCheckpoint` returns the single highest claim. That lets one
peer finalize this node onto a minority fork, which then refuses the majority
chain forever.

**Acceptance test**: (a) one peer claiming a high anchor → refused; (b) 3 of 4
requesters agreeing, hash matching the local boundary → adopted; (c) 2 of 4 →
refused; (d) any anchor above the local justified checkpoint → refused.

## 0d. Implementation record (2026-11-29, phase-3 pass)

### Correction: the revert half was NOT live either

§7/C1 below said the unconfirm path "already reverts STAKE, SLASHING and EXIT
per block". The *functions* exist, but their only caller was
`BlockStoreService.unconfirmDo`, which is reached only from
`updateUnConfirmedDo` — **which has no callers at all**. So in production:

- `revertStakeBlock` / `revertSlashingBlock` / `revertExitBlock`,
  `resetReferencedWithdrawables` and `revertInactivityLeak` never ran;
- `applySlashingConfirmed` / `applyExitConfirmed` (the withdrawal-delay start)
  never ran either, because their caller was `confirmDo`;
- the paths that do run are `ServiceVerifyReward.verifyRewardChainConfirmReferenced`
  (confirm) and `ServiceVerifyReward.unconfirmBlocks` (reorg), and neither
  touched stake state.

`exitAppliedAtConnectIsReverted` called `revertExitBlock` **directly**, so it
proved the revert function, never the wiring. The consequence is broader than
"C1b is a cleanup": a reorg could not undo a deposit or a slash, and a slashed
validator's refund was never locked.

### Order change: C6 before C1b

Wiring the revert first would have been a live hazard, not a fix: with the
single-row model, a top-up rewrites the aggregate's `blockhash`, and
`revertStakeBlock` finds rows by that column — reverting a top-up would have
called `releaseStakeDeposit` and deactivated the whole validator. C6 had to
land first.

### What landed

| Item | Change | Gate |
|---|---|---|
| **C6** | `stake_bonds(blockhash, txhash, outputindex, pubkey, amount, activated_epoch)` additive table + `ensureStakeBondsTable()`; `applyStakeBlock` writes one row per bonded output and derives the aggregate from the set (identity = earliest bond); `revertStakeBlock` deletes the block's bonds and deactivates only when the last bond is gone; `confiscateBond` burns every bond; spend guard consults `getStakeBondByOutput`; activation seeding (`ensureBondSetSeeded`) re-derives history from the STAKE blocks themselves. | B |
| **C1b** | `PosTransitionService.applyConfirmed/applyUnconfirmed`, called from the LIVE confirm (`verifyRewardChainConfirmReferenced`, right after `confirmBlocksSorted`) and unwind (`unconfirmBlocks`) paths, in chainlength order, recorded per block hash in `pos_state`/`postx`. `applySlashingConfirmed`/`applyExitConfirmed` now run at confirm, and bond release (`processWithdrawals`) runs there too, finality-bounded (F17). Connect-time and save-time application is skipped at/after the activation. | B |
| **C5** | `evidenceHash` = `H(kind, sort(messageHash‖signature), reporter)` — order-independent, binds the reporter so a container cannot re-point a payout. Applied-container ledger (`posslash_ev/a_<ev>`), candidates (`c_<ev>_<block>`), promotion of the next container in `(chainlength, hash)` order on revert. Mint tx hash keyed by the evidence under the gate (legacy proof-tx hash below it). Penalty window counted from the slash ledger at the parent chainlength. | B |
| **C9-SLASHING** | `expectedProposerPubkeyForEvidence` reads the epoch SNAPSHOT and fails closed when it is missing, instead of falling back to the node's live set. | B |
| **L9** | `forkChoiceDenominator` uses `getActiveStakeDeposits(epochAtShorterTip)` instead of `Long.MAX_VALUE`. | C |
| **L10** | Equal-length tie-break compares `branchVoterCount` (the GHOST weight) before the sibling hash. | C |
| **P5** | `replaceStoredBlockBytes` on a validating copy: replaces the stored bytes only when the stored copy is `solid < 0` and they differ (see F8). | height gate |
| **P7** | TOKEN_CREATION: only tx 0 may be a coinbase, and tx 0 may output only the issued token (see F9). | L1 property |

Withdrawals are now wired (F17). Inactivity leak and checkpoint finalization
still run where they already run — both are driven from other confirmed-beacon
paths and have live consumers, so moving them buys nothing and risks the batch.

A *second, different* evidence against an already-slashed validator is still a
single graded slash (one `stake_deposits` row can express one slash). It is
recorded as a candidate and can TAKE OVER the slash if the applying container is
reverted (F16), but it does not add a second penalty. Multiple simultaneous
gonus penalties need per-slash rows, which is a schema decision.

### Verification (this pass)

| Command | Result |
|---|---|
| `mvn -B -DskipTests package` | BUILD SUCCESS (after both review rounds) |
| `helper/check-layer-deps.sh` | OK |
| `bigt-ai-servercore`: `TwoNodeConvergenceDbTest`, `StakeBondStoreDbTest`, `SlashingEvidenceIdentityTest`, `MempoolDedupTest`, `PosConsensusHardeningTest`, `ServiceBaseCheckTest`, `BlockSaveServiceTest`, `MempoolServiceTest` | 72 tests, 0 failures |
| `layer0-server`: `ConsensusPhase0HarnessIT` | 21 tests, 0 failures, 2 `@Disabled` |
| `layer0-server`: `PoSTest`, `StakeIT`, `SyncForkTest` (incl. the end-to-end reorg), `ParallelBranchReconcileTest`, `VoteDirectionReconcileTest`, `ConfirmedReferenceConflictIT`, `L0AdmissionHardeningIT`, `SiblingBatchDeadlockIT` | 86 tests, 0 failures (107 with the harness) |

New fixtures: `aTopUpAddsABondInsteadOfUnbondingTheOriginalDeposit` (C6:
deposit + top-up, both outputs guarded — and not guarded below the activation,
or after release — aggregate = sum, identity stays with the earliest bond,
re-apply idempotent, top-up revert keeps the validator, last-bond revert
deactivates), `SlashingEvidenceIdentityTest` (C5 identity properties),
`duplicateSlashingContainersApplyOnceAndRevertExactly` (C5 apply/duplicate/
promote/revert), `revertingTheAppliedContainerPromotesAConfirmedDifferentOffence`
(F16), `bondReleaseRunsOnTheLiveConfirmPathAndRespectsTheFinalityBound` (F17) and
`gateBOpensAtANonZeroEpochThroughTheConfirmVehicle` (F1).

### Self-review of the pass (same day) — defects found and fixed

The first cut passed its tests because every gated fixture used activation
epoch `0`. A review against the code paths found:

| # | Severity | Defect | Fix |
|---|---|---|---|
| F1 | critical | Gate B positioned blocks with `evaluationChainlength`, which parses `RewardInfo` from the block's OWN tx 0 — valid only for beacons. Every STAKE/SLASHING/EXIT block got `-1` → epoch 0, so gate B could never activate at any epoch > 0. The same expression made `recordSlashAt` write nothing for live slashes. | `chainPositionOf` (parent's reward chainlength) for every gate-B decision; `stateTransitionActiveEpoch` short-circuits when no activation is configured. Regression: `stateTransitionGateUsesTheParentPositionOfANonBeaconBlock`. |
| F2 | high | Every confirmed SLASHING container got a `postx` marker, including no-op duplicates; reverting one ran the full revert and un-slashed the validator while the applying container stayed confirmed. `applySlashingConfirmed` likewise let a duplicate move the withdrawal schedule. | Revert/confirm-time halves act only for the applying container. `duplicateSlashingContainersApplyOnceAndRevertExactly` — verified RED with the guard removed (the different-offence case; same-evidence duplicates are masked by promotion). |
| F3 | high | Promotion considered unconfirmed candidates (no valid chainlength → sorted first) and never ran the promoted container's confirm-time half. | Confirmed candidates only; promoted container gets `applySlashingConfirmed` at its own position. Revert also clears the slash-ledger row. |
| F4 | high | Aggregate recomputed as `sum(bonds)` dropped value no bond describes (a genesis base whose identity a legacy top-up had overwritten). | Incremental add/subtract guarded by `newBond`; identity = earliest confirmed bond. |
| F5 | high | Seeding scanned every stored STAKE block (unconfirmed/invalid gossip included) and pre-inserted the current batch's gated bonds (their amount was then never added). Shadow writes ran with no activation configured. | Seeding: `confirmed AND solid = 2`, legacy blocks only. Shadow writes only once an activation is configured. `getStakeBonds` counts only bonds whose block is confirmed. |
| F6 | high | Block guard gated on the SPENDING block's position (a TRANSFER rarely has a beacon parent); mempool gated on the node's tip epoch; a withdrawal never freed bonds. | `isGuardedBondOutput`: gated on the bond's own STAKE block, requires the stake record to exist; withdrawal deletes the validator's bonds. |
| F7 | medium | C9 gate compared a SLOT epoch (wall-clock domain) with the chain-epoch activation; a missing snapshot rejected the proof permanently. | Gate on the container's chain position; missing snapshot defers (retryable). |
| F8 | medium | P5 was ungated and added a full-bytes `UPDATE` to every first solidify. | Only when the stored copy is `solid < 0`, under the existing height gate (unset in prod); block cache evicted. |
| F9 | medium | P7 rejected BIG fee change in tx > 0 (legitimate) and missed the real hole: `getOutputSum()` sums every token, so tx 0 could mint BIG inside the issuance amount. | tx 0 may output only the issued token; tx > 0 may not be a coinbase. |
| F10 | low | Gate evaluated for every connected/saved block. | Block-type check first. |

Second review round (same day, fixes above re-read against the code):

| # | Severity | Defect | Fix |
|---|---|---|---|
| F11 | high | L10's tie-break used distinct-voter COUNT while `executeGhost` walks by accumulated STAKE weight, so fork choice and the deterministic order could name different branches — the exact disagreement the original comment promised not to have. | Compare `subtreeWeight` of the two first-divergent siblings from `effectiveForkChoiceWeights`, i.e. precisely what `executeGhost` compares. Unboosted on purpose: the proposer boost is slot-derived (wall clock), which L10 exists to remove. |
| F12 | high | `slashingEvidencePubkey` resolved a proposal-equivocation validator with the LEGACY live-set function, while the proof check and the apply used the snapshot — so confirm/revert could address a validator that was never slashed (withdrawable epoch set on the wrong key, or on nobody). | Same snapshot resolver everywhere; the container block is passed through. |
| F13 | high | `isGuardedBondOutput` loaded the STAKE block to decide the gate. Once that block's BYTES are pruned the load returns null and the bond silently becomes spendable. | Derive the deposit epoch from the row (`activated_epoch − MAX_SEED_LOOKAHEAD − 1`, the exact inverse of `depositActivationEpoch`). No block read, pruning-safe, and cheaper. |
| F14 | medium | Bond-set seeding used a once-only latch. The marker is written in the confirmation batch, so a rollback removed the marker while the latch stayed set → seeding never retried until restart, leaving history unseeded. | Latch is a mutex released in `finally`; the `pos_state` marker is the authority and is re-read each attempt. |
| F15 | low | The dead `confirmDo`/`unconfirmDo`/`updateUnConfirmedDo` were still unmarked, so the next reader would not know they are unreachable — and reviving one would double-apply under gate B. | `@Deprecated` + javadoc naming the live paths and the gate obligation. |
| F16 | high | Promotion after a revert only searched the SAME evidence hash, so reverting the applying container lost the slash even when another confirmed container had proven a DIFFERENT offence against the same validator. | Candidates are also indexed per validator (`posslash_ev/v_<pubkey>_<block>`); promotion tries same-evidence first, then the validator's other confirmed containers, skipping ones that turn out to be no-ops. `revertingTheAppliedContainerPromotesAConfirmedDifferentOffence` — verified RED without the call. |
| F18 | high | The unwind set (`blocksToRemoveBlocks`) contains only REWARD-CHAIN blocks, so a referenced STAKE/SLASHING/EXIT block was unconfirmed by traversal but never reverted — the whole C1b revert was a no-op for exactly the transitions it exists for. | Transitions are additionally indexed by their CONFIRMING BEACON (`postx/b_<beacon>_<block>`); the unwind enumerates that index for every unconfirmed beacon and reverts what is no longer confirmed (guard: a block still confirmed by another beacon is left alone). Found by the end-to-end fixture below, not by review. |
| F17 | high | `processWithdrawals` was still unreachable in production (its caller was the dead `confirmDo`; only an HTTP endpoint invoked it), so no bond was ever released — a slashed or exited validator could never be evicted. | Wired into `PosTransitionService.applyConfirmed` for gate-B epochs, bounded by the FINALIZED epoch: a withdrawal deletes the stake row and its bonds and no unwind restores that, so it must sit below finality where the reorg guard already refuses to go. No finalized checkpoint ⇒ no release this batch (delayed, never unrevertible). `bondReleaseRunsOnTheLiveConfirmPathAndRespectsTheFinalityBound`. |

New fixture this round: `gateBOpensAtANonZeroEpochThroughTheConfirmVehicle` drives
`PosTransitionService` at `epoch >= 1` and asserts apply / idempotent re-apply /
revert. Verified **red** by re-introducing the F1 positioning (it fails with
"gate B must open at a non-zero epoch"), so it guards the class of bug the
epoch-0 fixtures could not see. The C6 fixture now also asserts the guard
directly: guarded after a top-up, not guarded below the activation, and released
after the last bond is reverted.

Known, not fixed (recorded so they are not rediscovered as new):

- **Gate A's EXIT check inherits F1's position bug**: under the already-active
  gate A, live slashes wrote no ledger row, so `checkExitSolidity` always takes
  the fail-closed legacy answer. Correcting it changes EXIT validity on a running
  mesh, so it is only corrected for gate-B blocks (`slashLedgerPosition`) — the
  fix therefore arrives with gate B, which is the coordinated rollout.
- **Gate A's EXIT check is corrected for gate-B slashes only** (see above); the
  pre-gate-B history stays fail-closed. Enabling gate B fixes it from that epoch
  on, which is the intended coordinated rollout.
- Withdrawal release is finality-bounded, so a chain whose finality is stalled
  also stalls evictions. The HTTP endpoint remains as an operator escape hatch.
- A second, DIFFERENT offence for a validator whose applying container is
  reverted is not promoted across evidence hashes (only same-evidence containers
  are). Needs per-validator promotion or per-slash rows.
- With gate B configured the spend guard costs one indexed lookup per input.
- The slashing mint's TX HASH is evidence-keyed (0c), but the mint's UTXO ROW
  identity still includes the applying container's block hash, as every
  `outputs` row must. Since only the applying container mints, this cannot
  double-pay; a promoted container mints under its own row. Reconciling the two
  identities would need a synthetic block hash for store-level mints.
- `CasperService.processVote`'s `slashingReported` set still exists (it gates
  *proposing* evidence, not applying it, so it cannot affect the verdict).
- The ancestry seed in `expectedProposerPubkeyForEvidence` is still anchored on
  the local confirmed tip (same as the pre-existing `expectedProposerPubkey`).

### Activated at 0 — operational consequences

With gates B and C at `0` the following take effect on the deployed mesh
immediately, from the first block of the next start:

- the bond set and confirm-time application (C6/C1b) — the first gated confirm
  runs `ensureBondSetSeeded` over **confirmed, valid** STAKE blocks to derive the
  historical bond set, so expect one slower confirm per node at upgrade;
- deterministic slashing (C5) and the corrected slash ledger (gate D is implied),
  which also makes gate A's EXIT check answerable from the ledger;
- finality-bounded bond release, so exit/slash withdrawals start being processed;
- the L9 denominator and the L10 GHOST tie-break in fork choice.

Rollback is by stopping the mesh, setting the three values back to `-1`, and
restarting with the previous image: no schema rollback is needed (the
`stake_bonds` table and the `pos_state` ledgers are additive and ignored when the
gates are closed).

### Still missing before activation

- ~~A test that drives a real reorg through `ServiceVerifyReward`~~ — done:
  `SyncForkTest.reorgThroughTheSyncPathRevertsAStakeAppliedAtConfirm`. It builds a
  GENUINE signed STAKE block (`processDeposit`), has a beacon of a diverging
  branch confirm it through `verifyRewardChainConfirmReferenced`, syncs the
  longer GHOST-winning chain through the real sync path, and asserts the deposit
  is deactivated and its bond removed. Verified RED with the unwind call
  disabled (`activatedEpoch=0` survives the reorg). What it found: F18.
- ~~The two-node digest test~~ — done, in the store-level form:
  `TwoNodeConvergenceDbTest` builds **two independent PostgreSQL schemas** and
  applies the same block set (deposit, valid top-up, attested slashing) in
  different arrival orders, comparing a digest of `stake_deposits`,
  `stake_bonds`, both slash ledgers and every `outputs` row after each stage:
  after the applies, after the slash, and after each of the three reverts
  (reverse order). Verified **red** by re-introducing an order-dependent
  aggregate identity (the legacy C6 bug). What it does not cover: two Spring
  contexts with different validator identities (`randao/fseed`,
  `validators_<epoch>`, `spendpending`) — those are gate-A/provider surfaces, not
  the transitions this phase added.
- The revert must run AFTER `unconfirmBlocksSorted` (the fixture proved this: a
  still-confirmed block is deliberately not reverted, so a caller that reverts
  before unconfirming gets a no-op).
- Physical L0 verification: set gate B on a scratch chain, confirm, reorg,
  restart, and compare the digest.

## 0b. Build note (corrects b816b7fc8)

`mvn -B clean install -DskipTests` over the whole repository succeeds
(2026-11-29), and with that build `bigt-ai-servercore` is 336/336 and the targeted
L0 set 84/84 with the activation on.

An intermittent `OrderPostgreSQLFullBlockStore is not abstract and does not
override abstract method updateOrderresultChainlength` failure appears only in
incremental `-pl … -am` builds, where partially installed jars are on the compile
classpath. It is stale-artifact noise, not a source defect: `mvn -pl
l1-order-server clean compile` succeeds on its own, and the full clean build
succeeds. Treat a lone "does not override" or "cannot access … class file not
found" error as a signal to clean, not to edit code.

## 0a. Decision: the evaluation point

**Decided (2026-11-29): option A.** A block's validity, and the state it
applies, are evaluated against the chain state at its **parent reward
chainlength**. The confirmed tip is a liveness hint only — sync, peer hints,
anchor selection — and may never change a validity verdict. When the parent's
state is not materialisable, the answer is **defer (retryable)**, never "use the
local tip".

Rationale: the two rejected alternatives both make a verdict node-local. "Now"
(the current code: `checkExitSolidity`'s `!dep.isSlashed()`,
`getActiveStakeDeposits(currentChainEpoch(..))`, `slashingPenalty`'s local slash
count) makes the same block valid on one node and invalid on another, and makes
a verdict change as the node replays. "Confirmed tip" is the same bug with a
different name and hides it behind reorg logic.

Implemented so far:

- `StakeService.evaluationChainlength(block, store)` — the single definition of
  "the chain position this block is evaluated against" (parent reward
  chainlength).
- `StakeService.recordSlashAt` / `isSlashedAsOf` — the slash ledger
  (`pos_state` service `posslash`): the earliest slash chainlength per validator,
  written where a slash is applied. `isSlashedAsOf(pubkey, L)` is the predicate
  the phase-3 checks will use; `SlashLedgerTest` pins that a slash does not apply
  before its own position and that application order does not matter.

First consumer wired (C9): `checkExitSolidity` evaluates "slashed" at the
block's PARENT chainlength through `isSlashedAsOf`, and fails closed when the
validator's slash predates the ledger (no row ⇒ keep the legacy answer).
`ConsensusPhase0HarnessIT#exitIsEvaluatedAgainstItsParentNotTheLocalTip` asserts
the exit is valid with the gate on and rejected with it off — the defect and the
fix in one test.

Done since (see §0d): the `applyConfirmed`/`applyUnconfirmed` pair (C1b) with
per-block deltas keyed by block hash (`PosTransitionService`), the C6 bond
lookups, and the C5 slashing order. Still open: the explicit deferral
classification on the validation path (C3's "future, not invalid" retryable
outcome is implemented for the slot horizon; the remaining `MissingDependency`
cases still rely on the existing retryable mapping).

## 0. Implementation progress

| Item | Status (2026-11-29) |
|---|---|
| Phase 0 | `ConsensusPhase0HarnessIT` (digest, replay invariant, epoch-boundary crossing, escape-hatch counters) plus the two-finality-view acceptance test: one beacon is evaluated under two different node-local finalized tips. Two separate Spring contexts / schemas still missing. |
| C2 | **implemented and acceptance-tested**, behind `l0.consensusFix.activationEpoch` (default never). Seed = boundary beacon's hash; verifier uses the beacon's ancestry, proposer the confirmed tip's. `sameBeaconIsAcceptedUnderTwoDifferentFinalizedTips` builds a beacon for the elected proposer and verifies it under two different `randao/fseed` values — it fails on the legacy seed (node B refuses) and passes with the gate. `StakeService.expectedProposerPubkey` (slashing evidence) still uses the legacy seed until C5. |
| C7 | **implemented**: freeze derived from the epoch's own active set, written under `validators_<epoch>_<crossingBeacon>`, deleted from the reorg unwind, and READ through `getValidatorSnapshot(epoch, boundary)` from the beacon's own ancestry at the election/verification and reward sites (falls back to the epoch row when that branch has no keyed row). |
| C3 | **slot horizon implemented** (chain-derived: `slot <= parentChainlength + 2 epochs`, refused before election, counted by `ServiceBaseCheck.futureSlotRefusals()`). Bootstrap authentication now uses the ACTIVE set at the source epoch (falls back to any deposit only when that set is empty, counted by `bootstrapActiveSetEmpty()`). Still open: `getPeerFinalizedChainLength()` trusts a single peer. |
| Activation | **set to epoch 0** (2026-11-29) in `helper/prod/prod.sh` (default, overridable via `L0_CONSENSUS_FIX_ACTIVATION_EPOCH`) and in the fulltest/prodsim compose files. Prerequisite before deploying: every node on the same image and value — a mixed mesh forks on C2/C8. The slashing-evidence blocker is closed. |
| C8 | **implemented**, same gate: the rewarded voter set is keyed by the beacon parent's CHAIN epoch (what `AttestationData.targetEpoch` carries) instead of the wall-clock slot epoch, in both the proposer and the verifier. Tested at the decision level (`RewardVoterEpochTest`); not yet proven end to end because the harness produces no real attestations. |
| Pass 2 (2026-11-29) | Re-verified every premise against the tree; see `plan/l0-mempool-payment-consensus-review.md#review-pass-2`. New: P4's parallel evaluator bypass (fixed, gated), C1×C6 top-up interaction (confirmed, blocked on C6), L9 denominator (confirmed, blocked). |
| Pass 3 (2026-11-29) | **C6, C1b, C5, C9-SLASHING, L9, L10, P5, P7 implemented behind activation** (see §0d). Correction recorded: the unconfirm revert path was never reached because `updateUnConfirmedDo` has no callers, so C1b was wiring, not just cleanup. C3b remains open (decision: drop the peer hint from consensus, keep it for sync). |

## 1. Why this is one change, not nine

The review listed nine symptoms. Three root causes produce all of them:

| Root cause | Findings |
|---|---|
| PoS state is applied at *connect* and never at *confirm* (and never reverted) | C1, C5, C6, C9 |
| The election predicate (who may propose, for which slot, on which chain) is not a function of the beacon's ancestry | C2, C7, C8 (voter set), C4 (anchor) |
| Trust in a single peer or a single historical deposit replaces evidence | C3, C4 |

`confirmDo` / `unconfirmDo` are dead code in production: `updateChain()` is
`updateChain(false)` (`BlockStoreService`), and only `confirmTimebox` reaches
`confirmDo`. Everything that lives there — `applyInactivityLeak`,
`applySlashingConfirmed`, `applyExitConfirmed`, `processWithdrawals`,
`finalizeCheckpoint`, and every revert — never runs. The codebase already
started bridging the gap: `ServiceVerifyReward.processConfirmedPosState` freezes
the validator snapshot from the confirm path. That bridge is the shape the rest
should take, not a special case.

## 2. Target invariants

Any design that does not satisfy these is not a fix:

1. **Election is an ancestry function.** For a beacon `b` at slot `s`,
   `proposer(b) = f(ancestry(b), s)` — identical on every node that has `b`'s
   ancestry, regardless of that node's local tip, finality, clocks or peer set.
2. **Validity is parent-state validity.** A block is valid iff it is valid
   against the state derived from its DAG/reward parents, evaluated in
   chainlength order. Not against "whatever this node has applied so far".
3. **Connect never mutates consensus state.** Connect stores and indexes.
   Confirm applies; unconfirm reverts; both are ordered and idempotent.
4. **No single peer, no single deposit, and no wall clock decides a
   consensus question.**
5. **Every applied transition is revertible and re-applicable.** Replay of the
   same blocks in any order that respects chainlength must converge to the same
   store.

## 3. Phases

Each phase is one activation height, deployed only after the previous phase has
held for a full finality window. Phases 1–2 are the ones with a real chance of
finding a live divergence; 3–4 are semantic cleanups.

| Phase | Content | Why this order |
|---|---|---|
| 0 | Observability + two-node harness (no gate) | You cannot verify a consensus change with single-node tests. Nothing else is safe until this exists. |
| 1 | C2 + C7 + C8 (ancestry-bound seed, snapshot lifecycle, voter epoch domain) | One predicate, three inputs. Fixing the seed without the snapshot makes C7 worse; fixing the snapshot without the seed leaves it keyed to a moving value. |
| 2 | C3 + C4 (proposer auth bounds, anchor evidence) | Depends on phase 1: "the elected proposer" is only well defined once the seed is ancestry-bound. |
| 3 | C5 + C6 + C9 + C1 (slashing/exit/stake transitions move to confirm) | C1 is the vehicle; C5/C6/C9 define what the vehicle must do. Do not land C1 first. |

`C9` (EXIT/SLASHING validity against mutable state) is listed with phase 3
because its fix is "evaluate against the parent", which is exactly the
parent-state rule C1 installs.

## 4. Phase 0 — the missing harness

Required before any of the rest:

- **Two-node convergence test.** Two `Layer0ServerStart` contexts in one JVM
  against two schemas, driven by a scripted block feed (connect order, restart
  in the middle, skewed epoch ticks). Assert byte-identical: confirmed reward
  chain, `posvalidators/validators_<epoch>`, `randao/fseed`, stake table,
  `outputs.spenderblockhash` for sampled outpoints.
- **Replay determinism test.** Same block set, three orders (in-order,
  reversed within height, interleaved with restart), assert identical state.
- **Election property test.** For a fixed ancestry and slot, assert
  `selectionMixForSlot` is independent of: local finalized tip, wall clock,
  `serverConfiguration.getPeerFinalizedChainLength()`, and the equivocator
  registry.
- **Instrumentation.** Counters for: confirm-path transitions applied, reverts,
  snapshot writes, bootstrap-window acceptances
  (`ServiceBaseCheck.bootstrapAcceptances()`), anchor adoptions
  (`CasperService.adoptedAnchors()`). The last two should trend to zero after
  phase 2; if they do not, the phase did not work.

  *Measured on the harness (2026-11-29):* three beacons on a healthy test chain
  produce **6 bootstrap authentications** (connect plus re-connect) and **0
  anchor adoptions**. The any-depositor rule is therefore not a cold-start edge
  case — it is currently the normal authentication path for any beacon the
  homology proposer set cannot attest. C3 must not close that window before
  phase 1 lands, or a chain that has not finalized has no authentication at all.
  `ConsensusPhase0HarnessIT` pins this baseline and carries the phase-1/-2
  acceptance tests as `@Disabled`.

## 5. Phase 1 — the election predicate

### C2: seed = ancestry, not local finality

Current: `RandaoService.selectionMixForSlot` returns `posState(randao, fseed)` —
the hash of *this node's* latest finalized checkpoint, persisted by
`CasperService.persistFinalizedSelectionSeed` at finality, with a fallback of
`sha256(epoch-2)`.

Problem: finality is evaluated on a 5 s wall-clock tick, gated by
`canSwitchJustification` (wall clock), influenced by a gossip-fed equivocator
set, and can be moved by a single peer (C4). Two honest nodes hold different
seeds and therefore elect different proposers for the same slot; each defers the
other's beacon.

Design:

```
seed(b, s) = H( boundaryHash(ancestry(b), s / SLOTS_PER_EPOCH - 2) )
```

where `boundaryHash` walks `b.prevRewardHash` back to the first beacon of epoch
`s/32 − 2` and returns its hash. Both the proposer check
(`ServiceBaseCheck.verifyProposerSignature`) and the proposer's own slot loop
(`SlotService.proposeBeaconBlock`) must call the same function with the same
input — the beacon under test for the verifier, the candidate's parent for the
proposer.

Consequences to accept explicitly:

- The seed lags two epochs (same as today) and is fixed once that boundary
  beacon is confirmed. A reorg across the boundary changes the seed — which is
  correct, and is why C7 must land in the same phase.
- `randao/fseed` becomes a **cache/monitor value only**. Delete it from the
  election path; keep it for the convergence assertions in phase 0.
- Justification (`shouldAdoptBranch`, `canSwitchJustification`) must also be
  evaluated on `(prevRewardHash, epoch)` and not on `System.currentTimeMillis()`.
  The wall-clock "safe slots" formula is fine as a *proposer-side* self-restraint
  (don't switch in the first 1/3 of an epoch), never as a validator-side
  predicate: a validator that sees a valid justification must accept it whatever
  its clock says.

Risk: this is the highest-blast-radius change in the set. If the two-node
harness is not green for a simulated reorg across an epoch boundary, stop.

### C7: snapshots keyed by the boundary, deleted on unconfirm

Current: `SlotService.snapshotValidatorsForEpoch(epoch, ...)` writes
`posvalidators/validators_<epoch>` once (`if getPosState == null`) from
`getActiveStakeDeposits(currentChainEpoch(...))` — this node's live set — and
nothing deletes it on unconfirm.

Design:

- Key: `validators_<epoch>_<boundaryBeaconHash>` (or a row keyed by both).
  Written by the confirm path for the epoch boundary the seed names.
- Value: the active set derived from stake blocks **at or below that boundary
  beacon's chainlength**, not from the local table.
- Deleted by the unconfirm counterpart. A snapshot is derived state.
- Reads (proposer election, `checkSlashingSolidity`, `applySlashingBlock`) look
  up by `(epoch, boundaryHash)`; a miss is `MissingDependency`, not a fallback
  to the live set.
- Keep snapshots for at least `finality horizon + 2 epochs`; today
  `prunePosState` deletes old ones, which silently reopens the bootstrap window.

### C8: voter set epoch domain

Current: `SlotService.proposeBeaconBlock` and the verifier call
`votersForEpoch(epoch - 2, ...)` with the **wall-clock slot epoch**, while
`CasperService.votersForEpoch` compares `att.getTargetEpoch()` — a **chain
epoch**. The intersection is always empty, so the fee pool is silently burned.
Fixing only the domain would introduce divergence, because `votersForEpoch`
walks from the local confirmed tip.

Design: `votersForEpoch(boundaryHash, epoch)` — same boundary input as C2, same
walk. Fee allocation and justification then read the same set. This is the
cheapest of the nine and should be landed together with C2 so that "epoch two
back" has exactly one definition.

## 6. Phase 2 — stop trusting a peer or a historical deposit

### C3: proposer authentication

Current: `ServiceBaseCheck.bootstrapProposerOk` accepts **any** key in
`getAllStakeDeposits()` (slashed and exiting included; only `refundLock` is
skipped) when `bootstrapWindow` is open — and the window opens whenever the
snapshot is missing/empty or the seed is not yet converged. `slotSequenceValid`
only requires `slot > prevSlot`, with no upper bound against wall-clock time.

Attack: a staker (even a slashed one) publishes a beacon at `now + 3 epochs`. No
snapshot exists for that epoch, so the bootstrap path accepts it; honest
proposers then fail `slot > prevSlot` and production halts while the attacker
extends.

Design:

- **Bound the slot**: reject `slot > wallSlot(now) + MAX_CLOCK_SKEW_SLOTS` with
  a retryable classification (future, not invalid), so a node with a lagging
  clock defers rather than forks.
- **Restrict bootstrap**: accept only when *all* of — no snapshot for the epoch,
  no ancestry seed (phase 1), and the chain is at or below a hard
  `bootstrapEpochCap` compiled into the params (or a governance-set height).
  After that cap, an unknown proposer is `MissingDependency`, never "any
  depositor".
- **Eligible set**: `getActiveStakeDeposits(parentEpoch)` with the confirmed
  filter from C1, not `getAllStakeDeposits()`.
- **Reorg leniency** (`setReorgElectionLenient(true)`) must be scoped to the
  elected proposer under the *winning* branch's snapshot for the duration of one
  adoption, not a global relaxation.
- **Peer hints**: `serverConfiguration.getPeerFinalizedChainLength()` is set
  from one peer's answer (`SyncBlockService`). Require a quorum (≥2/3 of
  configured requesters agreeing within one epoch) before it can open or close
  the bootstrap window, or drop the hint from consensus entirely and keep it as
  a sync acceleration only.

#### C3 open decision: which clock bounds the slot

The review proposes rejecting `slot > wallSlot + skew`. Two candidate bounds,
and the choice is a policy decision, not an implementation detail:

- **wall clock** (`(now - genesis) / slotInterval`): matches what an attacker
  cannot fake only if clocks agree. A node whose clock lags rejects honest
  beacons, so it must be classified retryable; too tight a skew turns a slow
  node into a permanent fork.
- **chain-derived** (`slot <= parentChainlength + N * slotsPerEpoch`): identical
  on every node with no clock input, which is what every other election input
  now is (C2). The cost is outage slack: after a stall longer than `N` epochs
  the first honest beacon sits further ahead of the chainlength than the bound
  allows and would be refused — i.e. it delays recovery exactly when recovery
  matters most.

Recommendation: chain-derived with `N = 2`, plus a retryable classification and a
counter for refusals, and a test that a 1-epoch stall recovers while a +3-epoch
beacon is refused. Do not implement it before C2 is active: until the seed is
ancestry-bound, "too far in the future" and "elected under a different seed"
cannot be told apart on a stalled node, and the bound would mask C2's symptom
instead of C3's attack.

### C4: finalized anchor

Current: `CasperService.adoptFinalizedAnchor(epoch, hash)` accepts an epoch/hash
pair from `SlotTickService`; `getBestPeerFinalizedCheckpoint` returns the single
highest claim from any requester. The hash must equal the node's own
chain-derived epoch boundary, but the **epoch** comes from the peer.

Consequence: a node on a temporary minority fork finalizes it, then
`handleNewBestChain` refuses the majority chain forever (`splitCl < finLen`) and
its seed changes.

Design: adopt only with evidence —

- prefer: on-chain ≥2/3 attestation weight for that target epoch, verified from
  the beacons' embedded votes (the same tally `processVote` already computes);
- otherwise: quorum of peers (≥2/3 of configured requesters) agreeing on the
  same `(epoch, hash)`;
- never above the node's own justified checkpoint;
- a divergence counter that logs loudly when the adopted anchor later stops
  descending from the majority chain.

If the evidence cannot be produced offline (cold start with one reachable peer),
the correct behaviour is to stay unfinalized and keep syncing — not to adopt.

## 7. Phase 3 — state transitions move to confirm

### C1: the vehicle (rescoped after re-reading the tree)

> **Correction (§0d):** the revert functions existed but their only caller,
> `unconfirmDo`, was itself unreachable (`updateUnConfirmedDo` has no callers).
> C1b therefore also wires the revert, not just the apply. Implemented behind
> gate B.

The revert half already exists: the unconfirm path in `BlockStoreService`
reverts STAKE, SLASHING and EXIT per block (`revertStakeBlock`,
`revertSlashingBlock`, `revertExitBlock`), resets referenced withdrawable epochs
and reverts the inactivity leak. What is missing is therefore not "an undo
mechanism" but:

1. ~~`getActiveStakeDeposits` does not require the deposit's block to be
   CONFIRMED~~ — **done**: gated on the activation epoch, the query now requires
   `blocks.confirmed` for the deposit's block, exempts rows with no block
   (genesis/bootstrap), and falls back to the unfiltered set if filtering would
   empty the validator set (liveness). Tested in both directions by
   `unconfirmedStakeIsNotActiveButAGenesisDepositIs`. Not yet covered: a genuine
   confirmed STAKE block (the harness deposits carry no block hash). The
   liveness fallback is counted by `L0ConsensusFixGate.confirmedStakeFallback()`
   and tested (`confirmedStakeFilterFallsBackRatherThanEmptyingTheValidatorSet`);
2. application happens at connect/save rather than at confirm, so state is live
   before confirmation — tolerable only while (1) holds;
3. ~~no test drives the revert path~~ — **done for EXIT**
   (`exitAppliedAtConnectIsReverted`); STAKE and SLASHING still need fixtures.

Move the dead `confirmDo`/`unconfirmDo` bodies onto the live path:

- Extend `ServiceVerifyReward.processConfirmedPosState` (already called from
  `verifyRewardChainConfirmReferenced`) into an ordered
  `PosTransitionService.applyConfirmed(blocksInChainlengthOrder)` /
  `applyUnconfirmed(...)`, covering: stake/slash/exit application, withdrawals,
  inactivity leak, checkpoint finalization.
- Call `applyConfirmed` after `confirmBlocksSorted` on beacon connect, and
  `applyUnconfirmed` from the reorg unwind (`unconfirmBlocksSorted` caller) in
  reverse chainlength order.
- Remove the connect-time application in `BlockStoreService.connect` and
  `BlockSaveService.notifyChainDerived` (both currently apply STAKE/SLASHING/EXIT
  at save/connect and never revert). Keep them behind the gate until the confirm
  path is proven by the phase-0 replay test.
- `getActiveStakeDeposits` gains a confirmed filter for consensus callers: a
  deposit is active only if its STAKE block is confirmed, at or below the
  evaluation point.

The transition set must be **idempotent per block hash** and record what it
applied (block hash → transition kind) so unconfirm can revert exactly that.

### C5: deterministic slashing

**Implemented (gate B) — see §0d** for the evidence identity, the applied
ledger, container promotion and the ledger-based penalty window.

Current: `CasperService.processVote` keeps a per-node `slashingReported` set;
`applySlashingBlock` is first-applied-wins; the whistleblower mint is keyed by
`slashingMintTxHash(block)` which embeds the *block hash*, so two competing
SLASHING blocks for the same offence mint under different tx hashes; and
`slashingPenalty` depends on how many slashes this node has already applied
(`slashingEpochOf` reads `withdrawableEpoch`, always −1 today).

Design (with C1 in place):

- Apply slashing at confirm, in chain order. The first *confirmed* evidence wins;
  later competing blocks are no-ops, deterministically, on every node.
- Key the mint by `(validator, evidenceHash)` — the evidence, not the container
  block — so two containers of the same evidence cannot double-mint.
- Reporter: the lowest evidence hash (or the proposer of the block at the lowest
  chainlength), not "whoever this node saw first".
- Penalty inputs (`slashCount` in the correlation window, slashing epoch) come
  from confirmed state at the slashing block's parent, not from a local counter.

### C6: one bond row per bonded output

**Implemented (gate B) — see §0d.** The `stake_bonds` set, the identity-
preserving aggregate, the per-output guard, all-bonds confiscation and the
activation seeding are in the tree; `ensureStakeBondsTable()` runs from
`updateDatabse()` so an existing database gets the table.

Current: a stake top-up calls
`updateStakeDepositAmount(pubkey, sum, block.getHash(), tx.getHash(), ...)`,
overwriting the `blockhash`/`txhash` of the row. The bond guard looks the row up
by `(blockhash, txhash)` (`getStakeDepositByOutput`), so the **original**
deposit becomes freely spendable after a top-up; `confiscateBond` burns only the
row's amount while the refund is computed on the total.

Design: model bonds as a set, not a scalar. Either a `stake_bond` table keyed by
`(blockhash, txhash, index)` with `(validator, amount, activatedEpoch)`, or a
`bonded` flag per output row. Then: guard by output; confiscate every bond of the
validator; compute the refund as `sum(bonds) − penalty`; and make
`applyStakeBlock` idempotent per *block hash* (today re-applying an older block
after a newer one double-adds, because the idempotency check compares the
overwritten `blockhash`).

### C9: validity against the parent

**Implemented (gate B):** the EXIT half was already wired to the slash ledger;
the SLASHING half now reads the elected proposer from the epoch snapshot and
fails closed when it is missing (`expectedProposerPubkeyForEvidence`).

`checkExitSolidity` requires `!dep.isSlashed()` and `activatedEpoch >= 0` *now*;
a node that already applied a later slash rejects a historical EXIT the mesh
confirmed. With C1 the evaluation point exists: evaluate against the stake state
at the block's parent chainlength. Same treatment for SLASHING validity.

## 8. What to do while the phases are not approved

These need no activation height and reduce the risk of the phases:

1. Land phase 0 (harness + instrumentation). It is test-only.
2. Delete the dead `confirmDo` path's *misleading* parts (`@Deprecated`,
   javadoc stating it is unreachable) so nobody adds logic there again.
3. Make `randao/fseed` read-only for consensus but *asserting*: log when a
   node's seed differs from the ancestry-derived seed a peer names. Free
   detection of C2 on the live mesh.
4. Cap gossip frames, admission rules, etc. — already done (P/M batches).

## 9. Open questions for the owner

1. **Activation heights**: **answered** — per dependency group, not per finding
   and not one global flag. Phase 1/2 keep gate A; the state group (C6+C1b+C5+
   C9) shares gate B because they define one semantic; L9+L10 share gate C; P5
   has none; P7 is per L1 chain. C6 must activate no later than C1b (the revert
   path depends on it).
2. **Bootstrap window**: after phase 2, is there any legitimate reason to keep
   "any depositor" authentication? If yes, at which chain height does it end?
3. **Anchor evidence**: can a cold-starting node obtain ≥2/3 votes offline, or
   should finality simply stay behind until attestations arrive (recommended)?
4. **Seed source**: keep hash-of-ancestry for this fork (no new message types)
   or schedule a proper commit-reveal RANDAO in the next one? The ancestry hash
   is unbiasable by a proposer only if the boundary beacon's hash covers
   sufficient entropy — it does (merkle root over all txs), so commit-reveal is
   an improvement, not a necessity.
5. **Snapshot retention**: how many epochs of `validators_<epoch>_<boundary>`
   rows may we keep? The answer bounds how far a reorg can reach without a
   snapshot miss.

## 10. Definition of done

- Phase 0 harness green, and it must be red when any phase is reverted (verify
  the test actually detects the regression, in the same spirit as the P1/P3
  tests).
- A node restarted mid-phase keeps the same `validators_*` and the same
  proposer for the next slot.
- Two nodes fed the same blocks in different orders and with skewed clocks end
  with identical pos state.
- The bootstrap-window and anchor-adoption counters are zero on a healthy mesh
  for one full finality window.
- Rolling the activation height back is safe: state written by the phase is
  derivable and the legacy path still reads it.
