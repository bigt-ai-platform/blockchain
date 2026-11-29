# L0 consensus redesign: C1–C9

Status: **design only. Nothing here is implemented.** The payment/admission
findings (P1–P4, M1–M10) are separate and already handled; this note covers the
nine consensus findings from
`plan/l0-mempool-payment-consensus-review.md` (C1–C9).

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

Still to do under this decision: the `applyConfirmed`/`applyUnconfirmed` pair
(C1) with per-block deltas keyed by block hash, the remaining consumers (C6 bond
lookups, C5 slashing order), and the deferral classification on the validation
path.

## 0. Implementation progress

| Item | Status (2026-11-29) |
|---|---|
| Phase 0 | `ConsensusPhase0HarnessIT` (digest, replay invariant, epoch-boundary crossing, escape-hatch counters) plus the two-finality-view acceptance test: one beacon is evaluated under two different node-local finalized tips. Two separate Spring contexts / schemas still missing. |
| C2 | **implemented and acceptance-tested**, behind `l0.consensusFix.activationEpoch` (default never). Seed = boundary beacon's hash; verifier uses the beacon's ancestry, proposer the confirmed tip's. `sameBeaconIsAcceptedUnderTwoDifferentFinalizedTips` builds a beacon for the elected proposer and verifies it under two different `randao/fseed` values — it fails on the legacy seed (node B refuses) and passes with the gate. `StakeService.expectedProposerPubkey` (slashing evidence) still uses the legacy seed until C5. |
| C7 | **implemented**: freeze derived from the epoch's own active set, written under `validators_<epoch>_<crossingBeacon>`, deleted from the reorg unwind, and READ through `getValidatorSnapshot(epoch, boundary)` from the beacon's own ancestry at the election/verification and reward sites (falls back to the epoch row when that branch has no keyed row). |
| C3 | **slot horizon implemented** (chain-derived: `slot <= parentChainlength + 2 epochs`, refused before election, counted by `ServiceBaseCheck.futureSlotRefusals()`). Bootstrap authentication now uses the ACTIVE set at the source epoch (falls back to any deposit only when that set is empty, counted by `bootstrapActiveSetEmpty()`). Still open: `getPeerFinalizedChainLength()` trusts a single peer. |
| Activation | **set to epoch 0** (2026-11-29) in `helper/prod/prod.sh` (default, overridable via `L0_CONSENSUS_FIX_ACTIVATION_EPOCH`) and in the fulltest/prodsim compose files. Prerequisite before deploying: every node on the same image and value — a mixed mesh forks on C2/C8. The slashing-evidence blocker is closed. |
| C8 | **implemented**, same gate: the rewarded voter set is keyed by the beacon parent's CHAIN epoch (what `AttestationData.targetEpoch` carries) instead of the wall-clock slot epoch, in both the proposer and the verifier. Tested at the decision level (`RewardVoterEpochTest`); not yet proven end to end because the harness produces no real attestations. |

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

1. **Activation heights**: one per phase (recommended) or one for the whole set?
   Phases 1 and 2 change proposer selection; a partial rollout splits the mesh.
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
