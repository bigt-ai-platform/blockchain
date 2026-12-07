# Branch-derived validator, slash, exit and leak state (design)

**Status: design only. No code. `[rule]`. Requires one coordinated image and a
fresh L0/ORDER genesis. Extends `plan/h7-branch-membership-2026-12-09.md`.**

Approved 2026-12-13: the user asked for the written design first, with code
gated on design review. The interim rule is to keep the freeze-hash
`jstate_<epoch>_<freezeHash>` keying and treat it as a cache derived on miss
(see §9.4).

This addresses **STK-N14 / LK-N7**: inactivity leaks, slashes and exits recorded
on a branch this node has not confirmed are invisible to it, so it weighs that
branch with the wrong validator set and can refuse a heavier valid branch.

## 1. Problem

`DatabaseFullBlockStore.getActiveStakeDepositsOnAncestry` is already *partly*
branch-aware — it filters deposits by `stakeConfirmedOnAncestry`, derives the
bond amount with `branchBondAmount`, tests `isSlashedOnAncestry` /
`isExitedOnAncestry`, and filters weight-only leak deltas by
`leakBoundaryOnAncestry`. But every one of those predicates ultimately reads a
**node-local ledger** that this node wrote when *it* applied a confirmation:

| Predicate | Node-local input | Written by |
|---|---|---|
| `stakeConfirmedOnAncestry` | `pos_state/stakeconf/<stakeHash>:<beacon>` | this node's confirmation |
| `isSlashedOnAncestry` | `pos_state/slash/<pubkey>:<beacon>` | this node's slash apply |
| `isExitedOnAncestry` | `pos_state/exit/<pubkey>:<beacon>` | this node's exit apply |
| activation / amount | `stake_deposits`, `stake_bonds` rows | this node's STAKE apply |
| leak deltas | `pos_state/leak/delta_<epoch>_<pubkey>`, `leakb_<epoch>` | this node's leak apply |
| churn / activation delay | `pos_state/pos/x_<block>` applied markers, `pending_` | this node's transition apply |
| attester key | `ValidatorPubkeyIndex` -> `valkey` / `stake_deposits` | this node's deposit apply |

On a branch this node never confirmed, those rows are absent. Worse, the
fallback is per-`pubkey`, not per-branch: `ledgerHasPositionOnAncestry` returns
`false` as soon as **any** branch record exists for that pubkey, and falls back
to a single legacy row otherwise. So a validator slashed on branch Y can look
un-slashed here, and a validator that never exited on Y can look exited. The
result is a node-local validator set, a node-local weight, and a fork-choice
verdict that differs from a peer that did confirm Y.

## 2. Goal

For any beacon, membership, attester key, weight, slash/exit/loss state and leak
state must be a **pure function of that beacon's own ancestry** — derived from
confirmed blocks and their embedded data, never from a table this node happened
to write.

Genesis seeds remain genesis facts (identical on every node, digest-checked at
startup) and are the only exception.

## 3. Design primitive: the ancestry fold

Everything below is derived from one primitive:

```
AncestryFold walk(Sha256Hash anchor, long positionBound)
```

`walk` follows the reward ancestry from `anchor` (`RewardInfo.prevRewardHash`,
falling back to `prevBlockHash` at the genesis floor), bounded by the existing
`MAX_ANCESTRY_WALK`, and produces:

- `confirmed`: for each block referenced by an **epoch-start** beacon's
  `RewardInfo.blocks` (the same set `ServiceBaseCheck` already treats as the
  reward/confirmation set), its **earliest** referencing beacon by chainlength
  (VAL-N13: earliest chainlength wins, never a later re-confirmation).
- `beacons`: the ordered reward chain, each with `chainlength`, chain epoch and
  `epoch-start` flag.
- `position(b)`: the earliest confirmation chainlength of block `b`, or absent.

A block referenced by no beacon on this ancestry is **not confirmed here** — it
is a fact about another branch, not a verdict on this one. A referenced block
whose body this node has not stored is a **missing dependency** (defer), not
"not confirmed".

The fold is read-only and cannot consult `stake_deposits`, `stake_bonds`,
`stakeconf`, the slash/exit ledgers, `leak/*`, `pos/x_*` or `pending_*`.

### 3.1 `BranchValidator`

```
record BranchValidator(
    byte[]   pubkey,          // the attester key (see §4)
    byte[]   withdrawalCredentials,
    BigInteger amount,        // effective bond on this branch at the bound
    long     activatedEpoch,  // includes churn delay (see §5)
    boolean  slashed,
    long     slashPosition,   // -1 when none
    boolean  exited,
    long     exitPosition,    // -1 when none
    Sha256Hash originStakeBlock)
```

## 4. Identity and the attester key — no wire change

The attester key is the STAKE deposit pubkey. `SlotDataCodec` already references
attesters by `hash160(pubkey)` and `StakeService.stakeRecordFromBlock` already
decodes `parts[0] = pubkey`, `parts[1] = withdrawal credentials`. The compact
SlotData does **not** carry a separate attester key, so this design needs **no
STAKE wire change** (closes h7 open question 1).

`ValidatorPubkeyIndex` / `ValidatorPubkeyStore` stay as **read-through caches**.
On a miss, resolve in this order:

1. in-memory exact-key cache,
2. this branch's `AncestryFold` STAKE blocks (keyed by `hash160`),
3. `valkey` pos_state (legacy/genesis rows only).

A branch STAKE whose pubkey does not hash to the referenced `hash160` is an
invalid vote (the branch names the key); a STAKE whose body is missing is a
missing dependency (defer). Do not fall back to the *local* `stake_deposits`
table for a pubkey the fold places off-branch.

## 5. Activation and churn — replay the transition fold

`stakeRecordFromBlock` derives a base activation of
`depositEpoch + MAX_SEED_LOOKAHEAD + 1`, but a churn-deferred deposit activates
from its **apply** epoch (`PosTransitionService.applyTransition`), and STK-N13
made the local reader trust the stored `activatedEpoch`. Neither the stored
epoch nor the `x_` applied markers exist for an unconfirmed branch.

The fold must replay `PosTransitionService`'s admission policy over the
canonically ordered confirmed STAKE/EXIT stream:

- `churnCap = max(1, activeValidators / 32)` per apply epoch (already a pure
  function of the branch set),
- a transition that finds its epoch's cap full is deferred to the next epoch
  and its activation/withdrawable epoch runs from the deferred apply epoch,
- the apply order is `(confirmation chainlength, block hash)` — **this order
  must become the apply order too**, otherwise the fold cannot reproduce which
  of two same-epoch transitions was deferred.

**Resolved 2026-12-13:** the apply stream already sorts by exactly this key
(`PosTransitionService.ordered`: position, then block hash). The fold can
replay the same order without changing apply behaviour; D2 is settled. The
remaining 6b blocker is pruning (see §13).

This is the one place where the design requires a **behavioural unification**,
not just a new reader: `applyTransition` currently counts `x_` markers written
in batch order. Phase 6a must pin a canonical order and make apply and the fold
share it. If that cannot be shown equivalent on historical blocks, the fallback
is to make the deferred apply epoch a chain fact in the confirmation ledger at
the moment the block is confirmed (see open decision D2).

## 6. Slash and exit

Replace the ledger-first predicate with the fold:

```
slashed(pubkey, bound) = exists SLASHING block s with
                         fold.position(s) <= bound and s.pubkey == pubkey
exited(pubkey, bound)  = exists EXIT block e with
                         fold.position(e) <= bound and e.pubkey == pubkey
```

The position is the **confirming beacon's parent position** (the STK-N15 rule),
which is exactly `fold.position(s)`, so this reader and the Phase 5 rule share
one definition. The legacy per-pubkey `slash` / `exit` rows become a
fresh-genesis-only compatibility shim and are ignored for branch reads.

The correlation numerator (`StakeService.slashChainlengthOnAncestry`, STK-N22)
and the correlation denominator both read the same fold, so a slash recorded on
Y reduces Y for every node, and reduces X only when Y is X.

## 7. Inactivity leak

Two candidate derivations; **D1 recommends (a)**.

**(a) Recompute (no wire change).** Extract the leak computation from
`CasperService.applyInactivityLeak` into a pure function
`leakDeltas(epoch, fold) -> map<pubkey, amount>` and call it from both apply and
the branch reader. The inputs (epoch boundary beacon, confirmed votes, prior
pre-leak weights) are all already in the branch. The reader caches the result
per `(anchor, epoch)`. `leakb_<epoch>` / `delta_*` remain the apply-side
memoization, never the source of truth.

**(b) Chain fact (wire change).** Have the epoch boundary beacon commit to the
leak result (or a digest) so any node can read it. Cheaper at read time, but it
adds a field to `RewardInfo`/the boundary beacon and must be validated, so it is
a larger rule change than this design needs.

Under (a), a branch whose leak inputs are incomplete (missing boundary beacon,
missing vote) **defers**; it never silently keeps pre-leak weight or applies a
zero burn.

## 8. Consumers

Switch these to the fold; keep `getActiveStakeDepositsOnAncestry` as a thin
`List<StakeRecord>` wrapper so the call sites do not change shape:

- `ServiceBaseCheck.validatorsForEpoch` / `verifyEmbeddedAttestations` (membership
  and signature key),
- `SlotService.selectionValidators` / `activeStakeDepositsAtAnchor` (election),
- `CasperService` finality denominator and `leakedTotalStake`,
- `GhostService.branchStake` (fork-choice weight),
- `StakeService` correlation denominator and slash/exit predicates,
- `PosTransitionService.churnCapReachedUsed` (active-set size).

## 9. Determinism, caching and failure semantics

### 9.1 Determinism

- Two nodes with the same branch derive the same set, keys, activation, weights
  and slash/exit states.
- A reorg removes the reverted references; the fold follows the surviving
  prefix automatically.
- Ordering is fixed: validators by `hex(pubkey)` (as today), transitions by
  `(position, hash)`.

### 9.2 Cache

Bounded exact-key map keyed by `(anchor, epoch, positionBound)`, like the
justification cache. Invalidate by key on reorg/connection change; never evict a
different anchor's entry to make room. Cap entries and log the cap.

### 9.3 Failure semantics

| Situation | Result |
|---|---|
| Referenced STAKE/SLASHING/EXIT body not stored | `TransientCheckException` (defer) |
| Body stored but undecodable | `TransientCheckException` (defer) — a peer with the body may accept |
| Pubkey absent from the branch at the bound | not a member (verdict) |
| Signature does not match the branch-named key | invalid vote (verdict) |
| Pubkey's `hash160` does not match the SlotData reference | invalid vote (verdict) |
| Fold reaches `MAX_ANCESTRY_WALK` before a required fact | defer and request the missing prefix (D4) |
| Leak inputs incomplete | defer |

### 9.4 The `jstate_` interim rule

Keep `jstate_<epoch>_<freezeHash>` (2026-12-08 fix) unchanged. It is already
branch-deterministic because the freeze block is part of the key. Treat a
missing row as a cache miss and recompute the justification walk from the
branch's votes; never reintroduce an epoch-only key and never read a row whose
freeze block is not on this ancestry.

## 10. Fresh genesis and migration

- This is `[rule]`: only with one coordinated image and a fresh L0/ORDER genesis.
- Node-local ledgers are caches, not migrated. A fresh genesis has none.
- Genesis seeds remain genesis facts; they are the only validator source with no
  STAKE block.
- `ValidatorPubkeyIndex` and `valkey` are rebuilt from the branch on demand and
  may be dropped and re-derived at any time.

## 11. Test plan

- **Fold equivalence (6a):** on a confirmed branch, the fold's validator set,
  activation, slash/exit states and weights equal the stored-row reader for a
  long historical fixture, block by block.
- **Two-store PostgreSQL:** node A confirms X then reorgs to Y; node B only sees
  Y. Both derive identical membership, keys, activation, weights, slash/exit
  state and leak burns for Y.
- **Non-adopted branch:** a node that never confirmed Y validates Y's beacons
  (the H7/STK-N14 acceptance).
- **Slash on an unconfirmed branch:** a slash recorded on Y reduces Y on B and
  does not reduce X.
- **Leak on an unconfirmed branch:** B derives the same burn as A for Y, and
  defers when a vote is missing.
- **Churn ordering:** two same-epoch join/leave transitions are deferred
  identically by apply and by the fold.
- **Re-stake generation:** a key that re-staked on Y resolves to Y's generation
  (`STK-N16` interaction).
- **Mesh drill:** 5 nodes; one held on the minority branch must still validate
  the majority branch's beacons and adopt it.

## 12. Open decisions (recommendations in bold)

- **D1 — leak derivation:** (a) recompute as a pure function vs (b) chain-fact
  in the boundary beacon. **Recommend (a)**: no wire change, and the inputs are
  already on the branch. (b) only if read cost proves unacceptable.
- **D2 — churn activation:** replay the branch order vs record the deferred
  apply epoch as a confirmation-ledger fact. **RESOLVED:** `PosTransitionService.ordered`
  already sorts by `(position, block hash)`, so the fold replays the same order;
  no apply-order change is needed.
- **D3 — `ValidatorPubkeyIndex`:** remove for branch validators vs keep as
  read-through cache. **Recommend keep as cache** (already the VAL-4 design).
- **D4 — very long unadopted branch:** defer at `MAX_ANCESTRY_WALK` vs derive
  from a finalized checkpoint snapshot. **Recommend defer + request prefix**;
  snapshot only when the anchor is finalized.
- **D5 — `jstate_` interim:** **keep freeze-hash keying, derive on miss** (§9.4).

## 13. Phasing

- **6a — extraction, no behaviour change:** `AncestryFold` + `BranchValidator`,
  plus the equivalence tests. Apply and read still use the old paths.
  **Implemented** (`AncestryFold`, `AncestryFoldTest`).
- **6b — identity/activation/slash/exit:** switch the reader and the
  slash/exit predicates to the fold; canonical transition ordering.

  **Status: first increment implemented (fold-first + ledger merge).**
  `getActiveStakeDepositsOnAncestry` now enumerates the anchor branch's
  confirmed STAKE blocks through the fold and **also** merges the durable
  confirmation ledger (known pubkeys are skipped, so a confirmed branch never
  double-counts). A validator with no local row is visible from the branch
  itself; a fold-only validator's slash/exit state comes from the fold. A
  pruned/unreadable ancestry keeps the ledger path unchanged. The local row is
  still used for a known pubkey (its stored activation is the churn-adjusted
  one), and the leak deltas are still local (6c).

  **Confirmation fact (2026-12-13):** when a STAKE transition is applied
  (including a churn-deferred apply at a later epoch), the node records the
  churn-adjusted activation under `stakeact/<stakeBlock>`; `AncestryFold`
  prefers that fact over the base delay. A pruned node that confirmed the branch
  keeps the fact even after the beacon bodies are blanked.
  `StakeActivationFactDbTest` drives the real apply path with two same-epoch
  joins (cap 1): one applies, one is deferred, and both recorded activations
  match the fold.

  **Remaining 6b:** a node that never applied the branch has no fact, so the
  unconfirmed-branch churn replay is still open; then switch the slash/exit
  predicates for known rows to the fold, and proceed to 6c/6d/6e. Tests:
  `FoldFirstActiveSetDbTest` (fold-only validator visible; confirmed slash
  excludes it), `StakeActivationFactDbTest`, `AncestryFoldTest`.

  **Churn replay (2026-12-13):** `AncestryChurnReplay` is the reference
  admission schedule (cap `max(1, active/32)`, `(position, hash)` order,
  next-epoch retry, top-up keeps activation), with the genesis-seed count added
  to the cap. It is now **wired** into `AncestryFold.stakeDeposits`: the
  applied `stakeact` fact wins, and the replay fills the fact-absent
  (never-applied) case. `ChurnReplayEquivalenceDbTest` drives three same-epoch
  joins through the real `PosTransitionService` and asserts the replay matches
  the applied activations (`+5`, `+6`, `+7`); `AncestryChurnReplayTest` covers
  `cap > 1`, top-ups, and exits. Full verify: servercore **779**.
- **6c — leak:** extract the pure leak function; switch the reader.
  **Part 1 implemented (2026-12-13):** `InactivityLeakMath` holds the shipped
  formula (`delayCanonical`, `divisor`, `delta`, `deltas`); `applyInactivityLeak`
  now calls it, so the apply path and the future reader share one implementation.
  `InactivityLeakMathTest` (4) plus all 61 leak tests are green. The apply path
  still owns the basis snapshot, `pending_`/`applied_`/`delta_` recovery, bond
  swapping and snapshot invalidation.
  **Remaining 6c:** replay the leak for a branch this node never confirmed (cost
  + the finality/included-input derivation), with a two-store comparison before
  the reader may use it.
- **6d — consumers:** election, finality weight, fork-choice weight,
  correlation denominator. **Satisfied by the 6b reader:** they all call
  `getActiveStakeDepositsOnAncestry` (verified in `SlotService.activeStakeDepositsAtAnchor`,
  `GhostService.branchStake`, `CasperService`, and the correlation
  denominator). `FoldFirstActiveSetDbTest` asserts the election consumer sees a
  fold-only validator. No separate consumer change is required.
- **6e — remove node-local fallbacks** for branch reads; gate the whole thing
  on the two-store and mesh drills. Ships with the fresh genesis.
  **Two-store gate passed (2026-12-13):** `FoldLedgerEquivalenceTwoStoreDbTest`
  proves (a) the fold-only path and a node's local applied row produce the same
  active set on a confirmed branch, and (b) an unreadable reward ancestry falls
  back to the durable confirmation ledger with the same answer.
  **Remaining:** the finalized-checkpoint snapshot (D4) that seeds the fold's
  confirmed set/active validators, then remove the ledger merge and run the
  mesh drill. The two-store half of the gate is in place; the mesh drill is not.

## 13a. Next reviewed changes (concrete plans)

Both are consensus inputs: ship only with the coordinated image + fresh
genesis, after the tests below.

### 6c part 2 — leak replay for an unconfirmed branch

1. `AncestryFold` exposes the epoch's canonical boundary beacon from the fold
   (the existing `canonicalLeakBoundary` normalization must be shared).
2. Reuse the branch-derived `includedAttestationsFrom` / `leakFinality` to get
   the voters and finality delay.
3. Walk leak epochs in order; the basis for epoch `E` is the fold's active set
   at `E` **after** every earlier visible leak delta (feed the reduced amount
   forward, as the apply path does).
4. Apply `InactivityLeakMath.delta` only to fold-only validators; a local row
   keeps its local `delta_` value.
5. Bound the replay to the finality walk window and memoize per
   `(anchor, epoch, positionBound)`; a cold read must not scan the whole chain.
6. Gate: two-store test (fold-only vs a node that applied the leak) plus a
   measured read budget before any reader flip.

### 6e — finalized-checkpoint snapshot and fallback removal

1. At finality, write `stakesnap_<checkpointHash>` from the branch-derived
   active set, in canonical `(pubkey)` order.
2. Version/prune it with the finalized checkpoint floor; a reader accepts it
   only when the checkpoint is on the anchor's ancestry.
3. `AncestryFold.walk` starts at the snapshot floor when present, so a
   `fullpruned` node only folds the recent window.
4. Gate: the existing two-store equivalence test, a `fullpruned` restart test,
   and the 5-node mesh drill. Only then remove the ledger merge.

## 14. Non-goals

- No change to the L0/L1 boundary or `BlockStoreInterface` module capabilities.
- No new L1 block-type arm in a core `switch`.
- No migration of node-local ledgers; fresh genesis only.
- Does not itself implement `STK-N15`/`STK-N16`/`STK-N20`; it shares their
  position/activation definitions but those are Phase 5.
