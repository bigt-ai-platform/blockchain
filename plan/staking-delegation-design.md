# Delegation and Staking Pool Design

Companion to `plan/staking-economics-100b.md`. Status: **design only; no code,
schema, consensus or deployment change.** Phase 2 of the parent plan.

The parent plan's `N = 1,024` seats need roughly 20B–30B BIG of effective
stake for a 20%–30% bonded share. Without delegation, that means 1,024
independent holders of ~20M BIG each; the current mainnet genesis holds all
100B in one 2-of-3 multisig, so the holder count does not exist. Delegation
lets many small bond holders back independent operators while the protocol
keeps the per-validator cap (`C = 32,000,000 BIG`), the minimum self-bond
(`M = 1,000,000 BIG`), the seat cap (`N = 1,024`) and the 100B fixed supply.

## 1. Current tree limitation

- A `STAKE` transaction (`StakeService.STAKE_DATA_CLASS = "StakeDeposit"`)
  binds a BIG bond output to a validator **pubkey** and carries
  `withdrawalCredentials` plus a proof of possession (PoP) over the funding
  outpoint (`buildStakeDepositData`).
- `stake_deposits` stores one aggregate record per validator pubkey:
  `amount`, `withdrawal_credentials`, activation/exit/slash flags.
- `stake_bonds` stores one row per bonded output but has no per-bond owner
  credentials, no target-validator field, and no delegation flag.
- Slash refunds (`bondedOutputScript`) use the aggregate validator record's
  single `withdrawalCredentials`; all bonds of a validator go back to the same
  owner. Rewards pay one output address per validator in
  `EpochRewardService`.
- There is no proof that a delegator's bond is separable from the operator's
  self-bond, and no way to credit rewards per delegator without writing one
  output or one state row per delegator per epoch.

Delegation therefore is not a parameter change; it is a new bond ledger and
reward-claim subsystem. It must be a fresh-genesis consensus design and follow
the `AGENTS.md` store rules (additive columns behind `ensure*` probes,
idempotent migrations, no chain-specific methods on `BlockStoreInterface`).

## 2. Roles and records

| Role | On-chain identity | Requirement |
|---|---|---|
| Operator (validator) | validator pubkey with PoP | self-bond ≥ `M` (1,000,000 BIG), seat eligible |
| Delegator | owner of a bond output | delegation ≥ `D_MIN` (propose 100,000 BIG) to one registered operator |
| Seat | active validator record | selected by seat rules; delegators never hold seats |

Operator registration:

- Existing validator pubkey and PoP and RANDAO commitment.
- Self-bond bond row(s) ≥ `M`, with the operator's own withdrawal credentials.
- `commissionBps` (propose ≤ 2,000 = 20%) and `delegationCap` ≤ `C − selfBond`
  (the operator declares how much delegated stake it will accept).
- `acceptingDelegations` flag; `delegationCap` may be lowered at any time, and
  raised only subject to new-deposit checks.
- Operating facts (activation, exit, slash) remain on the aggregate validator
  record used by seat selection.

Delegation bond:

- A BIG UTXO bond output whose data names `targetValidatorPubkey` and the
  delegator's `ownerCredentials`; the transaction input signature proves the
  delegator controls the bond.
- No validator-key PoP is required from a delegator (they cannot sign for the
  operator); the target validator must have a registered self-bond at the
  activation epoch.
- Activation delay 5 epochs, same as a direct deposit. Two different facts
  must not be conflated:
  - **Bond in the validator's effective stake.** As soon as the delegation
    is active and the target validator is registered/eligible, the bond
    backs that validator for slashing even if the operator is currently
    waiting for a seat.
  - **Reward eligibility.** Only a validator in the active seat set earns
    rewards and attests; a delegation to a waiting or displaced validator
    accrues weight toward its future effective stake but no current reward.
- `totalEffective = min(selfBond + activeDelegations, C)`. Deposit acceptance
  must reject an activation that would exceed `delegationCap` or `C`.
- A top-up by a delegator is another bond row, not an overwrite of the
  aggregate.

The aggregate `StakeRecord` remains the one unit for proposer election,
finality weight, rewards, slashing correlation and seat selection. Delegators
are accounting rows behind that aggregate, not additional validators.

## 3. Bond ledger and slashing

Every self-bond and delegation bond needs an outpoint row that carries:

```text
(blockHash, txHash, outputIndex)  primary key
targetValidatorPubkey             self-bond target == operator pubkey
ownerCredentials                  refund/withdrawal script of this bond's owner
amount                            BIG
activatedEpoch                    chain epoch, or -1 pending
exiting / withdrawableEpoch
slashed / burnedAt / burnedBy
lastRewardIndex                   reward-index checkpoint for claims
```

The cleanest model is one **bond ledger** for both self and delegated rows (the
existing `stake_bonds` can become this table, or a parallel
`stake_delegations` table can be joined; the implementation must pick one for
the seizure/refund path to avoid two sources of truth). Additive columns
belong in `updateDatabse()` behind `ensure*` probes; do not edit only
`getCreateTablesSQL()`.

Slashing:

- A slashing penalty is computed on the validator's total bond base and
  effective stake as today, then seized across every bond row of that
  validator. Proposed seizure order: **operator self-bonds first** (skin in
  the game), then delegated bonds **pro rata** by bond amount with a
  deterministic largest-remainder tie-break by outpoint. A correlation
  penalty can consume the whole self-bond and part or all of delegations.
- Each seized bond row mints its own refund UTXO to that row's
  `ownerCredentials` (not the aggregate validator credentials), locked for the
  withdrawal delay. The current single-refund-per-validator path is
  insufficient once rows have different owners.
- A refund is bounded by what that bond row actually contributed; never mint
  more than the row's amount minus its share of the penalty. Test value
  conservation across every bond row.
- A delegator cannot lose more than its bond; a slashed validator's remaining
  effective stake is removed per the seat rules and cannot keep a seat below
  `M`.
- Inactivity leak: replace/shrink bond rows using the same per-owner refund
  credentials. If a leak only reduced the aggregate, delegators' withdrawals
  would diverge from the chain-recorded obligation.

## 4. Reward split and delegator claims

For each seated validator `v` in an epoch:

```text
effective_v   = min(selfBond_v + activeDelegations_v, C)
selfEff_v     = selfBond_v  (clamped to effective_v if necessary)
delegEff_v    = effective_v - selfEff_v
R_v           = validator's share of the epoch attestation/proposer pool

delegatorPool_v = R_v * delegEff_v / effective_v * (1 - commissionBps_v/10000)
operatorPayout  = R_v - delegatorPool_v       # self share + commission
validatorRewardIndex[v] += delegatorPool_v * 1e18 / delegEff_v
```

- `validatorRewardIndex` is a monotone BIG-per-effective-BIG accumulator
  scaled by `1e18` (BigInteger arithmetic; integer divide floors). A
  delegator's claim at any time is
  `bondAmount * (validatorRewardIndex[v] - bond.lastRewardIndex) / 1e18`.
  Update `bond.lastRewardIndex` on activation, claim, and exit. This is O(1)
  state per bond and O(N) per epoch, not O(delegators x epochs).
- The operator's own self-bond share and commission are paid to the
  operator's reward credentials as today; the delegator share is paid
  separately (see payout below).
- Commission changes apply only to future epochs; cap at 2,000 bps and
  propose a timelock (for example a 30-day/epoch lock) so an operator cannot
  steal a delegator's already-earned index.
- Rounding: floor each index increment; the remainder stays with the pool or
  operator deterministically. A delegator's claim can never exceed the pool's
  actual balance; tests assert `sum(claims) + dust == pool` at every step.

### 4.1 Non-custodial payout (recommended): reward claim pool

Paying the whole reward to the operator address makes delegation custodial:
the operator can keep delegator rewards. The parent plan's fixed-supply rule
also forbids minting a claim out of nowhere.

Recommended trustless design:

1. `EpochRewardService` (or its successor) splits each validator's epoch
   reward into an operator payout output and a **delegator reward pool**
   output. The pool is a protocol-controlled UTXO/address with no private
   key; only a consensus-validated claim may spend it.
2. Each epoch's validator attestation update increments
   `validatorRewardIndex[v]` as above and credits the pool by the same
   `delegatorPool_v` amount. No per-delegator state is written each epoch.
3. A **claim transaction** (new block type or a dedicated extension added
   through the existing claim/withdrawal seam, not a new arm in a chain switch)
   proves control of `ownerCredentials`, names the bond outpoint, computes the
   unbounded accrued claim from the current index, spends the pool UTXO, pays
   the delegator, and returns the change to the pool address. It updates
   `bond.lastRewardIndex`.
4. Consensus checks: target validator exists and has the recorded index; bond
   is not refund-lock/slashed/exiting beyond entitlement; claim amount is
   exactly the index delta (or the delegator may claim less, carrying the
   rest); pool input value covers it; total value is conserved; no mint.
5. Batch/claim cadence is user-driven. A claim threshold (for example dust
   below 1,000 base units stays accrued) avoids worthless claims; dust never
   leaves the pool's accounting.

Open implementation choice: whether the pool is one global UTXO or one per
validator. A per-validator pool makes claims smaller and accounting local; a
global pool needs a keyed liability map to prevent one validator's
over-claim. Prefer per-validator pool state or a single pool with a
validator-indexed liability ledger; either way the index/claim invariant is
the same.

### 4.2 Custodial fallback (not recommended)

Pay the full validator reward to the operator address and rely on the
operator to forward delegator shares off-chain. This is much less consensus
work and preserves bond/slashing security, but delegators have counterparty
risk and the "many validators" economy becomes trust-based. Use it only if
the operator explicitly accepts a custodial model; document the trust
assumption and never call it non-custodial.

## 5. Exit, forced exit and churn

- **Delegator exit:** a delegation bond can request exit at any time. It
  enters the existing exit queue/churn; at its exit epoch it stops counting
  in the validator's effective stake, and its principal becomes withdrawable
  after the 1,024-epoch withdrawal delay (mainnet 27.3 h) to its
  `ownerCredentials`. Settle reward index up to the exit epoch before
  removing it.
- **Validator exit:** a validator with active delegations cannot simply vanish
  with their bonds. Two workable rules:
  1. reject the operator's exit while `delegEff > 0` (operator stops accepting
     new delegations and waits); a single delegator could delay exit;
  2. **recommended:** an operator exit marks every delegation bond exiting at
     the same epoch (queued under the exit churn bound); the validator remains
     responsible for slashing until the last delegation exits, and its own
     withdrawal is delayed behind them. No delegator can be trapped by an
     operator that wants out, and no operator can abandon delegated bonds.
- **Seat removal vs exit:** losing a seat (lease/challenger) is not an exit;
  delegated bonds stay bonded to the validator and can earn again if it is
  reseated. Delegators who do not want that exposure can exit during the
  waiting period.
- **Churn:** operator entries/exits remain bounded by the unified
  `churnLimit`; delegations entering/exiting should use a separate, larger
  cap (they are not validator set churn) but must be deterministic and stored
  in a branch-keyed queue. A mass delegation exit must not let a validator
  evade slashing; the withdrawal delay and correlation window apply to every
  bond row.

## 6. Store and state sketch

All staking is chain-agnostic core state today, so its DDL lives in the
shared staking store, not an order/contract module store. Follow the existing
rule: additive columns/tables only, idempotent `ensure*` probes, no new
methods on `BlockStoreInterface` beyond what the staking store already
exposes.

Proposed additions:

| Data | Key | Contents |
|---|---|---|
| Validator pool settings + reward index | validator pubkey | commission bps, delegation cap, accepting flag, reward index (1e18 scale), last update epoch |
| Delegation bond | `(blockHash, txHash, outputIndex)` | target validator, owner credentials, amount, activated/exit/withdrawable epochs, slash/burn fields, last reward index |
| Claim liability / pool | validator pubkey or pool id | pool balance/UTXO pointer, dust, total accrued liability, last claim epoch |
| Reward claim proof/receipt | claim tx hash | bond outpoint, amount paid, index consumed (idempotent / reorg-safe) |

- Prefer reusing `stake_bonds` with `target_pubkey`, `owner_credentials`, and
  `bond_kind` columns over creating a second bond ledger that seizure might
  miss. If a separate table is chosen, the seizure/refund/reorg code must
  iterate both and prove no bond is double-counted or missed.
- Aggregate `stake_deposits` is still derived from bond rows; it must not be
  the only place an owner credential lives.
- Every new row is branch-aware: apply on confirmed block, revert on reorg,
  keyed by block hash, same as `stake_bonds`/slashing refunds. Tests must
  replay reorgs without duplicate mints or stale reward-index increments.
- Add a deterministic serialization/canonical-order rule for multiple bonds
  (sort by outpoint) so slashing largest-remainder and reward index division
  never depend on database row order.

## 7. Security and anti-abuse checks

- Operator self-bond ≥ 1M BIG is non-negotiable; no delegation can activate
  a key with no operator registration.
- Per-validator cap 32M BIG and global seat cap 1,024 limit concentration;
  delegations do not create extra seats.
- `D_MIN` (100k BIG proposal) prevents dust UTXO spam; each bond is a real
  on-chain output, so delegation is not free sybil weight.
- Commission ≤ 20%, timelocked changes; operator cannot front-run a
  delegator's reward claim by raising commission retroactively.
- Slashing and inactivity leak act on bond principal; a delegator cannot
  escape by exiting because the withdrawal delay is at least the correlation
  window (parent plan).
- The reward pool must never be spendable by any single key; if the claim
  system is not implemented, use the explicit custodial fallback and disclose
  it.
- Fixed supply invariant: principal refunds, slashing transfers/burns and
  reward claims conserve value; no claim mints; any penalty sink policy from
  the parent plan applies identically to every bond row.

## 8. Test matrix

1. **Ledger:** self-bond + multiple delegations; `delegationCap` and `C`
   rejection; top-ups; one bond one owner; duplicate outpoint idempotence;
   target validator missing/inactive/slashed refusal.
2. **Effective stake:** aggregate weights match sum of active bonds capped
   at `C`; exited/slashed bonds drop out at their apply epoch; seat derivation
   sees only the aggregate.
3. **Slashing:** lone 1/16 floor; correlated whole-bond penalty; self-bond
   first then pro-rata delegations; per-owner refund amounts and locks;
   value conservation across rows; inactivity leak same.
4. **Rewards:** single/compound epoch index math; commission change applies
   forward only; cap rounding; one epoch with zero delegation; delegator
   claims equal index delta; double-claim rejected; claim above accrual
   rejected; pool solvency after arbitrary claim order; dust accounting.
5. **Exit/forced exit:** delegator exit queue; operator exit forces all
   delegations exiting; operator cannot withdraw before last delegation;
   withdrawal delay and correlation window.
6. **Reorg:** bond and reward-index apply/revert; claims cannot replay on a
   reorged branch; historical snapshot equals original branch.
7. **Supply:** total BIG conservation across deposit, top-up, slash, leak,
   claim, exit on a long randomized stream.
8. **Determinism:** no floating point, no hash-map iteration, no wall clock;
   BigInt/index overflow bounds; two nodes with different DB row order derive
   the same liabilities and refunds.

## 9. Open decisions

1. Trustless claim pool (new claim consensus path) vs documented custodial
   operator payouts.
2. Self-bond-first seizure vs pro-rata across all bonds; largest-remainder
   tie-break.
3. Minimum delegation (`D_MIN`), commission cap/timelock, operator exit
   forced-delegation rule.
4. Whether delegation ships with the 1,024-seat fresh genesis or a later
   second fresh genesis after direct-operator operation is measured.
5. One unified bond table vs a separate delegation table plus shared seizure
   path.
6. Claim block type vs extension of an existing withdrawal/claim seam.

None of these decisions is a production deployment; the implementation must
still stop for operator confirmation and a fresh genesis under `AGENTS.md`.
