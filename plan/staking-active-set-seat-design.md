# Active-Set Seat Selection Design

Companion to `plan/staking-economics-100b.md`. Status: **core state machine
and consensus consumer migration implemented in the tree; not activated.**
`StakeWeights` has the 1,024-seat constants, stake-ranked admission and
deterministic lease/churn transition; `SlotService` freezes lease-bearing seat
snapshots and its lazy read path derives seats. `SlotService.seatValidatorsForEpoch`
resolves the branch-keyed seat snapshot by chain position for finality and
inactivity weights, reward recipients and caps, slashing correlation
denominators, churn counts and GHOST/fork-choice weights; branch-derived
membership clears mutable local exit/slash flags before seat selection. Still
pending before activation: real-store end-to-end reorg/branch verification of
seat evolution, bridge wire-format migration, operator approval and a fresh
genesis. This replaces the FIFO
`StakeWeights.capActiveValidators` rule when the active set moves from 64 to
1,024 seats.

Parameters fixed by the parent plan:

| Symbol | Value | Meaning |
|---|---|---|
| `N` | 1,024 | active validator seats |
| `M` | 1,000,000 BIG | minimum bond / minimum effective balance |
| `C` | 32,000,000 BIG | maximum effective balance per validator |
| `LEASE` | 256 epochs | seat lease length (6.8 h on mainnet's 96 s epochs) |
| `HYSTERESIS_BPS` | 500 (5%) | incumbent ranking bonus |
| `CHURN` | `max(4, N / 65536)` = 4 | seat changes per epoch |
| activation delay | 5 epochs | existing rule |

This is a `[BREAKING]` consensus rule: it is from genesis, every node runs the
same image, and it is never enabled on a running chain by a node flag. It is
listed here to expose the state machine and its determinism requirements
before anyone writes consensus code.

## 1. Why the current derivation cannot be kept

`capActiveValidators` sorts deposits by `(activatedEpoch, pubkey)`, truncates
to the first 64 and sorts the survivors by pubkey. With `N = 1,024`,
`M = 1,000,000 BIG`, FIFO capture costs only
`1,024 x 1,000,000 = 1.024B BIG` (1.024% of supply): an attacker fills every
seat with minimum bonds, and a 32M BIG honest deposit queues indefinitely
behind dust until an incumbent exits. The rule must be stake-ranked and
churn-bounded, while remaining a pure function of the chain anchor used by
every election/finality/reward/slashing read.

## 2. State and canonical identity

The seat state is not a node-local map. For each epoch in the consensus
history, the chain fixes:

- the ordered set of seated validator identities;
- each seat's `leaseEndEpoch`.

Store identities as a 32-byte `SHA-256(validatorPubkey)` digest, not the
2,592-byte ML-DSA key. A full 1,024-seat snapshot then costs about 40 KB
(32-byte digest + 8-byte lease end per seat), not 2.6 MB. Resolve a digest
through a stake-table index to the full `StakeRecord`; reject duplicate
digests (two records with the same key are one validator). Do not use the
existing MD5 uniqueness key as the consensus identity; keep it as a store
index only.

Persist seat transitions in the same branch-keyed apply/revert pattern as the
withdrawal and inactivity-leak ledgers (for example a `pos_state` service
namespace plus compact snapshots at lease boundaries). **Do not assume
`pos_state` overwrites undo themselves on a reorg.** Every snapshot and delta
must be keyed by chain position and applied/reverted with the block, and a
historical read at an anchor must reconstruct the seat set from that branch,
never from the local live table.

There is at most one seat per validator and at most `N` seats. A validator
can be bonded, not seated (waiting or displaced). Waiting is not exiting: its
bond stays locked and it earns no reward and owes no attestation because it is
not in the active set. It can be seated again at a later vacant/expired seat.

## 3. Eligibility and ranking

For chain anchor `A` and epoch `E`:

```text
eligible(v, E, A) :=
       v.bond >= M
   and effective(v, A) >= M
   and v.activatedEpoch <= E
   and not v.exiting at or before E
   and not v.slashed at or before E
```

`effective(v, A) = min(v.bond, C)` per the parent plan. A validator whose
effective balance falls below `M` after a slash or leak is ineligible and
loses its seat (it may requalify by bonding back up to at least `M` and
waiting any activation delay that applies to the new bond).

Ranking key for a challenger:

```text
(effective(v, A) * 10000, activatedEpoch, pubkey)   descending by score,
                                                    then ascending by
                                                    activatedEpoch, pubkey
```

For an expired seat's incumbent, multiply only the ranking score by
`10000 + HYSTERESIS_BPS` (`10500`). Hysteresis never changes effective
weight, rewards, or the finality denominator. It only means a challenger
must beat the incumbent's effective balance by more than 5% to take its
expired seat. Integer arithmetic only; no floating point.

Ties are broken by `activatedEpoch` ascending, then `pubkey` bytes
lexicographically. One validator can win at most one seat in an epoch.

## 4. Epoch transition (deterministic pseudocode)

Inputs are the previous epoch's seat list and stake facts from the epoch's
chain anchor. The transition is computed once per epoch in the confirm/apply
flow, and the resulting seat snapshot is what all consumers read for that
epoch.

```text
deriveSeats(E, anchor):
  prev       = seats at E-1 from the branch
  records    = stake records at anchor
  seats      = copy of prev with ineligible seats removed
               (exit at E, slashed at E, or effective < M)
  vacancies  = removed seats
  expired    = remaining seats with leaseEndEpoch <= E,
               sorted by (leaseEndEpoch asc, pubkey asc)
  pool       = eligible records whose digest is not in seats
               and not a publicly exited/slashed key
  budget     = CHURN

  # Priority 1: fill vacancies first (keeps the active set full/live).
  for each vacant slot in deterministic slot order:
      if pool empty or budget == 0: leave vacant; continue
      winner = best(pool) by challenger score
      assign winner to slot with leaseEndEpoch = E + LEASE
      remove winner from pool; budget -= 1

  # Priority 2: process expired leases in lease order.
  for each expired seat:
      incumbent = its current validator (still eligible)
      challenger = best(pool)
      if challenger exists and
         eff(challenger) * 10000 > eff(incumbent) * (10000 + HYSTERESIS_BPS):
          if budget > 0:
              assign challenger; leaseEndEpoch = E + LEASE
              remove challenger from pool; budget -= 1
              # displaced incumbent is now waiting, not exiting
          else:
              keep incumbent as grace: leaseEndEpoch = E + 1
      else:
          renew incumbent: leaseEndEpoch = E + LEASE

  return seats
```

The comparison is integer only: `eff(challenger) * 10000 > eff(incumbent) * 10500`
for `HYSTERESIS_BPS = 500`. A challenger at exactly 5% does not win; the
incumbent is protected until the challenger is strictly above the bonus.
Do not multiply a score that already includes the bonus a second time.

Notes:

- **Expired-seat grace.** If an incumbent outranks challengers, renewal costs
  no churn budget. If a challenger outranks but `budget == 0`, the incumbent
  stays for one grace epoch (`leaseEndEpoch = E + 1`) and is revisited next
  epoch. This keeps the active set alive while churn is saturated.
- **Vacancy priority.** Vacancies from exit/slash/below-`M` are filled before
  lease expiries, so a mass slash does not leave the chain idle while
  incumbents' leases are renewed. Filling a vacancy consumes entrant churn.
- **One entrant per change.** A challenger replacing an incumbent consumes one
  `budget`; both the entrant and the displaced incumbent count against the
  per-epoch churn bound. Voluntary exits are additionally bounded by the
  existing exit queue (`churnLimit`); a slash or leak removal is immediate and
  does not wait for the exit queue.
- **Displaced validator.** A displaced incumbent is not exited and its bond is
  not withdrawn. It returns to the candidate pool on the next epoch. It earns
  no reward while unseated.
- **New validator activation.** Existing 5-epoch activation delay still
  applies; a fresh deposit is not in `pool` until `activatedEpoch <= E`.
- **Seat changes never move funds.** Seats are selection/weight state only;
  the bond, slashing and withdrawal paths remain the stake-table ones.
- **Ordering within ties.** Vacant slots and expired seats have a canonical
  seat-index/pubkey order; the same input state must produce byte-identical
  seat snapshots on every node.

## 5. Bootstrap

At genesis / epoch 0 there are no incumbents. Rank all eligible bootstrap
validators by `(effective desc, activatedEpoch asc, pubkey asc)`, take the top
`N` (or all, if fewer), and assign staggered leases so expiries are uniform:

```text
leaseEndEpoch(rank i) = 1 + (i mod LEASE)
```

With `N = 1,024` and `LEASE = 256`, exactly four seats expire in each epoch
1..256. Ties and rank ordering are canonical. The epoch-0 bootstrap exception
stays so a fresh chain can start; it still cannot create more than `N` seats
or seat an ineligible key. After epoch 0 the normal transition runs.

If fewer than `N` validators are eligible at bootstrap, the remaining seats
stay vacant and are filled as deposits finish the activation delay and as
churn permits.

## 6. Seat state, epoch lookahead and reorgs

The active set used for an epoch must be the set frozen at that epoch's
existing selection/snapshot anchor. Do not derive a new lookahead rule.

- **Frozen boundary:** the seat snapshot for epoch `E` is computed once at
  the same chain position where the current `posvalidators` snapshot for `E`
  is writable. An exit/slash/deposit that arrives after that anchor affects
  the next unfrozen epoch, exactly like the current election snapshot.
- **Consumers:** proposer election (`SlotService.selectionValidators` /
  `selectProposerForSlot`), attestation duties, finality and inactivity
  weights (`CasperService`), reward splits (`EpochRewardService` and
  `ServiceVerifyReward`), slashing correlation denominators
  (`StakeService.slashingPenaltyAt`), and the full validator-set commitment
  used by the bridge must all call the one seat derivation. Replace the FIFO
  `capActiveValidators` call sites rather than keeping a second rule.
- **Historical reads:** reads for epoch `E` at anchor `A` use the seat
  snapshot frozen for `E` on the branch ending at `A`. Keep compact snapshots
  plus deltas within the existing lookback/prune horizon; prune only what the
  finality/attestation lookback already allows.
- **Reorg:** unconfirming a block restores the exact prior seats and lease
  ends; a reorg that restores an exited/slashed validator restores its seat
  too (determinism, not ad-hoc repair). A displaced validator is not
  restored by a reorg unless the displacing transition rolls back.
- **No wall clock:** all lease arithmetic uses chain epochs; `LEASE = 256` is
  a consensus constant (network-parameter candidate), not wall time.
- **Ordering:** return the active set ordered by public key (the canonical
  order used by existing proposer selection and bridge commitments), even
  though selection state is kept in seat order internally.

## 7. Interactions to specify when coding

- **Exit requests:** an `EXIT` request enters the existing exit queue; the
  validator is removed on its exit epoch (mandatory removal), and the freed
  seat is filled only by a new entrant using the entrant churn budget. A
  validator cannot exit while it has delegated stake; delegation is Phase 2
  in the parent plan.
- **Slashing and leak:** removal is immediate at the applying epoch; the
  correlated penalty denominator uses the seat set at the same anchor; a
  below-`M` remainder cannot keep a seat. Refund-lock rows are not seats.
- **Top-ups:** a top-up raises effective balance under the existing stake
  activation rules; it changes the ranking score at the next frozen epoch,
  not mid-lease unless the validator is already expired/being evaluated.
- **Delegation:** when Phase 2 adds delegated stake, a validator's effective
  stake includes delegations up to `C`; a validator is active only with its
  own self-bond ≥ `M`. Seat selection sees the capped effective total, so a
  delegated validator cannot exceed `C`.
- **Bridge:** the active set is `N = 1,024`, while the bridge certificate
  cannot be a 64-slot FIFO list. Use the full-set commitment + committee
  design in the parent plan section 6; do not reintroduce a 64-entry cap in
  `StakeWeights`.
- **Performance:** keep seat snapshots compact (32-byte digests); benchmark
  replay of 1,024-seat transitions at 900 epochs/day. Do not store full
  ML-DSA pubkeys in the seat ledger.

## 8. Required tests

1. **Bootstrap:** zero/short/full sets; `N` not divisible by `LEASE`;
   staggered expiries are exactly uniform; no more than `N` seats; ineligible
   keys excluded.
2. **Lease boundary:** renewal at exact leaseEnd; challenger above 5% wins;
   challenger at exactly 5% does not win; tie-break by activation/pubkey;
   integer overflow bounds with 32M BIG and 10000/10500 multipliers.
3. **Hysteresis is ranking-only:** winner's weight/reward/denominator is the
   actual `effective`, not the multiplied score.
4. **Churn:** five challengers in one epoch with `budget = 4`; vacancies
   prioritized over expiries; grace lease (`E + 1`) when budget is zero;
   displaced incumbent can re-enter the next epoch; one seat per pubkey.
5. **Mandatory removals:** exit at exit epoch, slash at apply epoch,
   below-`M` after leak; slot refill respects budget; no reward/attestation
   duty while unseated.
6. **Reorg determinism:** apply then revert seat transitions; historical
   snapshot at an anchor matches the original branch byte-for-byte; a reorg
   restoring an exited or slashed validator restores the same seat.
7. **Consumer equality:** proposer selection, attestation assignment,
   justification denominator, reward recipients, slashing correlation and
   bridge commitment all see the identical set and order at the same anchor.
8. **Property test:** a stream of deposits/top-ups/exits/slashes/leases
   replayed from genesis equals the incremental seat state; no wall clock,
   hash-map iteration or local state may leak in.
9. **Performance:** 1,024-seat transition replay and snapshot size; the
   compact digest state fits the prune/lookback window with room to spare.

## 9. Explicit non-goals / open decisions

- Whether a displaced validator keeps its original `activatedEpoch` for
  ranking ties (proposed yes; its bond never left the chain).
- Exact grace duration if a challenger cannot be seated for many consecutive
  epochs (`E + 1` proposed; alternatively a bounded max).
- Whether lease length should be a per-network consensus parameter or a fixed
  constant (mainnet 256 epochs = 6.8 h; a 32-slot network would be 27.3 h).
- Delegation's effect on `activatedEpoch` for delegated stake (Phase 2).
- Bridge full-set commitment/committee design (parent plan section 6).

No implementation should start from this document alone: the parent plan's
operator decisions, the fresh-genesis rule, and a separate review of the
branch-keyed seat ledger are prerequisites.
