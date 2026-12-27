# Validator Staking Economics for a Fixed 100B BIG Supply

Status: **Partially implemented in the tree; not activated.** The core
economics, seat selection, lease/churn engine and bridge full-set primitives
now exist in code and tests (see section 11 and
`plan/staking-economics-100b-verification.md`). No genesis or production change
is made by this document. Every consensus-rule change below is `[BREAKING]`
per `AGENTS.md`: it must be correct from genesis on a fresh chain, every node
must run the same image, and production cuts are operator work, not agent
work. All arithmetic is reproducible with
`python3 plan/staking-economics-100b-model.py` (stdlib only). Companion
designs: `plan/staking-active-set-seat-design.md`,
`plan/staking-delegation-design.md`, and
`plan/staking-bridge-committee-design.md`.

Goal: choose the staking rules that give the best validator set for BIG with

- **many validators** (not a 64-key cartel, and not a single whale),
- **security** (an attacker must buy/lock a material share of the 100B supply),
- **sustainable validator economics** (rewards cover operator cost and risk),
- **total supply fixed at 100,000,000,000 BIG** with no new minting.

Recommended headline:
**1,024 active validators, 1,000,000 BIG minimum bond, 32,000,000 BIG maximum
effective balance (32.768B BIG = 32.77% capacity), stake-ranked seats, a 0.5 BIG
fee floor, 5% target yield, delegation bounded by the per-validator cap, and a
1024-epoch slashing-correlation window.** At a 20–30B BIG staked equilibrium the
cost to buy a one-third consensus attack rises from 682,667 BIG (0.00068% of
supply) to 6.67B–10B BIG (6.67%–10.0% of supply), roughly a 10,000–15,000x
increase, while the validator set grows 16x and still fits the current
per-beacon attestation cap with balanced slot assignment.

---

## 1. What the tree does today

Supply is fixed and already pre-minted at genesis:

- `BIG` has 6 decimals (`NetworkParameters.BIGT_AI_DECIMAL = 6`), so
  `1 BIG = 1,000,000` base units.
- `NetworkParameters.BigtaiCoinTotal = 10^(11+6)` base units =
  **100,000,000,000 BIG**.
- `UtilGeneseBlock` puts the whole supply in the genesis coinbase to
  `params.genesisPub` unless a `GenesisOutput` CSV is supplied. On mainnet
  `genesisPub` is the 2-of-3 multisig named in `MainNetParams`'s genesis
  ceremony comment.
- BIG is created only on L0. L1 chains get BIG by bridge peg; they do not mint.
- There is no block subsidy. `EpochRewardService` pays the epoch fee pool to
  the validators that attested, pro rata to effective balance, as outputs of
  a transaction embedded by the epoch's first beacon proposer.

Mainnet consensus time:

- `MainNetParams` sets `slotsPerEpoch = 8`; slot interval is 12 s
  (`NetworkParameters.slotIntervalMs`). Epoch = 96 s, 900 epochs/day.

Current staking constants (all in `bigt-ai-core` / `bigt-ai-servercore`):

| Constant | Current value | Meaning |
|---|---|---|
| `StakeWeights.MIN_STAKE` | 32,000 BIG | minimum bond |
| `StakeWeights.MAX_EFFECTIVE_BALANCE` | 32,000 BIG | per-validator cap on weight/reward |
| `StakeWeights.MAX_ACTIVE_VALIDATORS` | `BridgeValidatorSetCommitment.MAX_VALIDATORS` = 64 | maximum active validators |
| Effective capacity | 64 x 32,000 = **2,048,000 BIG** | 0.002048% of supply |
| `StakeWeights.capActiveValidators` | earliest `activatedEpoch`, then pubkey, truncate to 64, sort by pubkey | admission rule |
| Attestation cap | `CasperService.MAX_ATTESTATIONS_PER_BEACON` = 180 | per-beacon attestation limit |
| Attestation lookback | `CasperService.ATTESTATION_LOOKBACK_EPOCHS` = 10 | retention horizon |
| Slot assignment | `AttestationData.assignedSlot` = hash(pubkey, epoch) % slotsPerEpoch | random per validator |
| Activation delay | `StakeService.MAX_SEED_LOOKAHEAD + 1` = 5 epochs | deposit to active |
| Withdrawal delay | 8192 slots = 1024 epochs on mainnet = **27.3 h** | bond lock |
| Join/leave churn | `StakeService.churnLimit` = max(4, active/65536) | 4/epoch at 1024 |
| Transition churn | `PosTransitionService.churnCap` and `AncestryChurnReplay.cap` = max(1, active/32) | 32/epoch at 1024 |
| Slash floor | `SLASH_PENALTY_DIVISOR` = 16 | 6.25% of bond |
| Slash correlation | multiplier 3, `CORRELATION_PENALTY_WINDOW_EPOCHS` = 64 | 1.71 h at 96 s epochs |
| Whistleblower | `WHISTLEBLOWER_REWARD_DIVISOR` = 32 | 1/32 of penalty |
| Default fee | `NetworkParameters.defaultFee` = 1000 base = **0.001 BIG** flat | per-transaction floor |
| Reward recipients | `EpochRewardService.MAX_EPOCH_REWARD_RECIPIENTS` = 5000 | cap per epoch; 50 outputs/tx |
| Bridge proof budget | ~380 KiB for 64 signatures | reason for the 64-validator cap |
| Attestation size bound | `AttestationData.MAX_SERIALIZED_BYTES` = 16 KiB; ML-DSA-87 sig 4627 B, pubkey 2592 B | per-validator bandwidth |
| Genesis supply | 100B BIG in one 2-of-3 multisig (or GenesisOutput CSV) | distribution prerequisite |

### 1.1 Findings that block the goal

1. **The active set cannot hold meaningful stake (critical).**
   `MAX_ACTIVE_VALIDATORS = 64` and `MAX_EFFECTIVE_BALANCE = 32,000 BIG` cap the
   entire effective stake at 2,048,000 BIG, 0.002048% of supply. Buying one
   third of consensus costs 682,667 BIG (0.000683% of supply); buying two
   thirds costs 1,365,333 BIG. A 100B-supply chain is therefore secured by
   less than 0.01% of its supply.
2. **A bond larger than 32,000 BIG buys no extra weight or reward.**
   Effective balance is `min(amount, cap)` and the cap equals the minimum.
   There is no reason for a well-capitalized validator to bond more; yet the
   full bond is still slashable, so over-bonding is a pure loss.
3. **Admission is FIFO, not stake-ranked.** `capActiveValidators` keeps the
   earliest 64 deposits regardless of size. The 64 seats can be filled for
   64 x 32,000 = 2,048,000 BIG and honest larger stake queues behind them.
   If the cap were simply raised to 1,024 with the same FIFO rule, the seats
   could be captured for 1,024 x 1,000,000 = 1.024B BIG (1.024% of supply)
   and honest stake could not enter until an incumbent exits.
4. **There is no delegation or pool primitive.** Only a direct UTXO bond tied
   to the validator pubkey earns weight. With no delegation, "many validators"
   requires many independent holders of ~20M BIG each; that cannot be
   manufactured by consensus rules.
5. **Two different churn formulas exist.** `StakeService.churnLimit` allows
   4 joins/exits per epoch at 1,024 active, while the transition gate uses
   `active / 32` = 32 per epoch. That is an 8x divergence in turnover speed
   and must be resolved before changing the set size.
6. **The slashing correlation window is much shorter than the withdrawal
   delay.** 64 epochs = 1.71 h on mainnet versus 1,024 epochs = 27.3 h of
   withdrawal delay. An attacker can space equivocations beyond 1.71 h so
   each slash only sees the 1/16 floor instead of the correlated whole-bond
   penalty, while the bond remains locked for 27.3 h.
7. **Fee revenue is disconnected from the security budget.** At the current
   0.001 BIG flat fee and 100 TPS, annual gross fees are 3.15M BIG (0.003% of
   supply). Because the active set can only hold 2.048M BIG, that produces an
   absurd nominal 154% yield at the cap; it cannot secure a 100B chain. The
   fee-market plan already recommends 0.5 BIG base; this plan ties that to a
   target yield and target stake.
8. **Supply is not actually constant if burns happen.** Slashing burns the
   penalty and the value-real inactivity leak burns the leaked bond. The
   maximum supply stays 100B, but outstanding supply falls below 100B. If
   "constant 100B" means exactly 100B in existence, the penalty sink must be
   a transfer (for example to the honest voter pool or a protocol reserve),
   not a burn.
9. **The bridge cap is coupled to the consensus set.** Raising the active set
   above 64 is impossible while `BridgeValidatorSetCommitment.MAX_VALIDATORS`
   is 64 and the certificate must fit 380 KiB. A larger consensus set needs a
   bridge committee/commitment redesign; see section 6.
10. **One genesis key currently holds all 100B BIG.** Until the genesis
    allocation is distributed/vested (or a fresh genesis uses a distribution
    CSV), the number of independent validators is operationally limited by the
    holders the multisig chooses to fund, not by protocol rules.

---

## 2. Design targets and constraints

Let `S = 100,000,000,000 BIG`, `N` = active validator slots, `M` = minimum
bond, `C` = maximum effective balance per validator.

Design rules:

1. **Supply ceiling is fixed.** No rule may mint new BIG beyond genesis. Fees
   move BIG from users to validators. Any subsidy is a pre-minted genesis
   allocation, transferred, not minted.
2. **Linear stake weight up to a hard cap.**
   `effective(v) = min(bond(v), C)` for `bond(v) >= M`; weight, rewards and
   the finality denominator all use `effective`. No superlinear weight (it
   concentrates power) and no sublinear weight (it under-pays committed
   capital). Excess above `C` must be rejected or queued, not silently
   slashable without weight.
3. **Many validators, bounded individual power.** Target `N >= 1024`, and
   `C / S <= 0.04%` (so one validator cannot approach a blocking share).
   Security comes from total effective stake `E`, not from `N` alone;
   increasing `N` at fixed `N x C` improves decentralization and costs
   bandwidth.
4. **Capacity must not bind below equilibrium.** `N x C` should cover the
   target staked share plus headroom; otherwise stake cannot respond to fee
   revenue and yield stays artificially high while security is capped.
5. **One active-set derivation.** Proposer election, finality weights,
   rewards, slashing denominator, bridge commitments and exit queues must all
   see the same set at the same chain anchor. No wall-clock or node-local
   order.
6. **Stake-ranked admission with tenure, not FIFO.** A full set must be able
   to replace a low-stake incumbent with a higher-stake challenger, but only
   at a bounded churn rate and with hysteresis, so an attacker cannot churn
   seats or grief liveness.
7. **Attack cost is priced in BIG and in fiat.** At total effective stake `E`
   the cost to acquire one third is approximately `E/3` in BIG before market
   impact, plus the correlated slash and lock time. At supply share `s`,
   `E/3 = (s/3) x 100B BIG`.
8. **Yield target `y* = 5%` on effective stake.** With fee-only rewards,
   equilibrium stake is `s* = feeRevenue / (y* x S)`, capped by `N x C`.
   Validator operating cost and risk must fit inside `5% x effective stake`
   (see 4.4).
9. **Deterministic, consensus-safe.** Every rule is a pure function of chain
   state at a fixed anchor; no local state, no wall-clock epoch, and every
   change is gated by a fresh genesis per `AGENTS.md`.

---

## 3. Recommended parameter set

### 3.1 Decision table

| Parameter | Current | Recommended | Why |
|---|---|---|---|
| Total supply | 100B BIG fixed | unchanged, no mint | requirement |
| Active validator slots `N` | 64 | **1,024** | 16x more validators; 128 per slot on an 8-slot epoch; fits 180/beacon with headroom; 1024 divides evenly by 8 |
| Minimum bond `M` | 32,000 BIG | **1,000,000 BIG** | meaningful skin; 1.024B BIG to fill all seats with dust; filters key spam |
| Maximum effective `C` | 32,000 BIG | **32,000,000 BIG** (32x `M`) | capacity 32.768B BIG = 32.77% of supply; single validator ≤0.032% of supply |
| Effective capacity `N x C` | 2.048M BIG | **32,768,000,000 BIG** | matches 5% yield on ~31.5B at 0.5 BIG / 100 TPS |
| Target staked share | n/a | **20%–30%** (20B–30B BIG) | 1/3 attack cost 6.67B–10B BIG = 6.67%–10% supply |
| Admission | FIFO by activation | **stake-ranked seats, lease + hysteresis** | prevents 1% supply seat capture; see 3.2 |
| Effective weight | `min(amount, 32k)` | `min(amount, 32M)` | linear until cap |
| Delegation | none | **yes, bounded by `C`** | broad stake without 1,024 whales; see 3.3 |
| Attestations/beacon | ≤180 | unchanged 180 at N=1024; **balanced assignment** | current hash assignment has ~1 overflow slot/120 days at 1024; balanced eliminates it |
| Fee floor | 0.001 BIG | **0.5 BIG** (fee-market plan) | 1.577B BIG/year at 100 TPS = 5.26% on 30B |
| Target yield | none | **5% gross on effective stake** | viable validator economics |
| Reward split | 100% voters by stake | **85% attestation / 15% proposer** | pays block production; see 3.4 |
| Activation delay | 5 epochs | 5 epochs (keep) | reasonable queue time |
| Churn (join/leave) | 4 vs 32 per epoch | **one formula: max(4, N/65536)=4/epoch** | align `StakeService`, `PosTransitionService`, `AncestryChurnReplay` |
| Withdrawal delay | 1024 epochs | keep 1024 epochs (27.3 h) | bond lock |
| Seat lease | n/a | **256 epochs** (~6.8 h) | limits seat churn and reorg churn; enough time for a challenger |
| Slash floor | 1/16 | keep 1/16 of full bond | lone fault is costly but not fatal |
| Slash correlation | x3, 64 epochs | **x3, window = withdrawal delay (1024 epochs)** | no stagger loophole; matches bond lock |
| Whistleblower | 1/32 | keep 1/32 | pays detection |
| Penalty sink | burn | **reserve/honest-pool transfer** if strict 100B constancy; else burn is a policy choice | exact 100B invariant |
| Inactivity leak sink | burn (reduced replacement bound) | same choice as slashing sink | exact 100B invariant |
| Bridge committee | 64-validator cert | **decoupled full-set root + sampled/rotating committee** | bridge cap must not cap consensus; see section 6 |

### 3.2 Active-set selection and lifecycle (the non-negotiable fix)

`capActiveValidators` must not remain FIFO. The full deterministic state
machine, pseudocode, reorg rules and test matrix are in
`plan/staking-active-set-seat-design.md`. Recommended state machine, to be
implemented only after a separate consensus design review:

- **Deposit:** a `STAKE` bond ≥ `M` to a validator pubkey. A top-up adds to
  the same validator and cannot exceed `C` effective; excess is returned or
  held as non-effective (recommended: reject above `C`).
- **Activation delay:** unchanged, 5 epochs. No deposit is active earlier.
- **Seat lease:** a validator occupies an active seat for `SEAT_LEASE_EPOCHS`
  = 256 epochs from activation/assignment. During a lease, only exit, slash,
  or an effective balance below `M` removes it.
- **Refill:** at a lease boundary, and whenever a seat is empty, seats are
  ranked by `(effective balance desc, activatedEpoch asc, pubkey asc)` among
  eligible validators with bond ≥ `M`. An incumbent's effective balance is
  multiplied by `1 + HYSTERESIS` (`HYSTERESIS = 5%`) for ranking only, so a
  challenger must beat an incumbent by 5%; ranking never changes actual
  weight or reward. A validator whose effective balance falls below `M`
  after a slash/leak is removed and cannot hold a seat with dust.
- **Churn:** at most `churnLimit` seats are reassigned per epoch (4/epoch at
  1,024). Voluntary exits enter the exit queue; only `churnLimit` leave per
  epoch.
- **Determinism:** every input is from the chain anchor used by the existing
  election snapshot. No wall-clock epoch and no node-local array order.
  Active-set snapshots are part of consensus state and must roll back with
  reorgs.
- **Bootstrap:** keep the existing epoch-0 bootstrap window so a fresh chain
  can produce blocks; do not let it bypass the cap after epoch 0.

Why not simply `top N` every epoch: a 1-unit stake change at the boundary can
swap seats continuously, and the current reward/slashing reads would thrash.
Why not FIFO: at 1,024 seats and 1M minimum, an attacker can occupy every
seat for 1.024B BIG (1.024% of supply), and honest 32M BIG deposits would wait
behind dust. Stake-ranked leases fix both.

### 3.3 Delegation (needed for broad staking)

Without delegation, 1,024 validators at a 20B BIG target each need ~19.5M BIG
of direct stake. That is not a broad validator set; it is 1,024 whales (and
currently there is one genesis multisig). Delegation is the only way to let
many small holders participate without lowering the bond threshold to dust.
The full bond ledger, slashing, reward-index and non-custodial claim design
is in `plan/staking-delegation-design.md`. Minimum viable delegation outline
(separate consensus/store design required):

- A delegator bond names a validator pubkey; the validator's effective stake
  is the sum of its self-bond and delegated bonds, capped at `C` = 32M BIG.
  Deposits beyond the cap are rejected or queued; they never earn weight.
- Operator **self-bond ≥ M = 1M BIG** is required to be active. Delegated
  stake cannot activate a validator with no self-bond.
- **Slashing pass-through:** a slash seizes the operator's self-bond first,
  then delegated stake pro rata. The correlation penalty applies to the whole
  effective stake including delegations. Delegators inherit the operator's
  risk; their remaining bond is refunded after the withdrawal delay.
- **Rewards:** fee pool is distributed per validator pro rata effective stake
  to the validator's reward account; the operator takes a declared commission
  capped at, say, **20%** (parameter to confirm); the remainder accrues to
  delegators pro rata. With 1M self-bond + 31M delegation at 5.26%, the
  operator earns its own stake's yield plus 20% of delegators' yield: about
  378,720 BIG/year before costs, or 1.18% of the 32M pool; delegators net
  about 4.21%.
- **Claim model:** pay each validator's aggregate output on-chain (1,024
  validators = ~21 reward txs at 50 outputs/tx), and track delegator shares
  in a pull-claim ledger. Pushing one output per delegator per epoch does not
  scale.
- **Exit:** delegator exits enter the same 1024-epoch withdrawal delay and
  churn queue; a validator cannot exit while it has delegated stake, or
  delegators must exit first. This avoids orphaned delegation.

If delegation is rejected, the alternative is a smaller active set and a
published distribution of ≥20M BIG bonds to independent operators; that is an
operational/genesis decision, not a protocol rule.

### 3.4 Rewards, penalties and the supply invariant

Rewards come only from fees (and optionally a pre-minted reserve; section 4):

- **Eligibility:** only active validators that attested the rewarded epoch
  receive rewards. Non-voters forfeit their share; their share is
  redistributed to voters, not burned.
- **Split:** 85% of the epoch fee pool pro rata effective stake among voters;
  15% is split across the epoch's 8 beacon slots, and each produced beacon's
  slot share goes to its proposer. A missed slot's share goes to the
  attestation pool, so block production is paid and dropped slots are not
  rewarded. The split is a parameter; 100% voter-only is acceptable in v1
  if the complexity of proposer accounting is not wanted, but a proposer has
  no direct production incentive without it.
- **Slashing:** floor `bond/16`; correlated penalty `max(floor, 3 x
  slashedEffective/totalEffective x bond)` capped at the full bond, evaluated
  over `CORRELATION_PENALTY_WINDOW_EPOCHS = withdrawalDelayEpochs`
  (1,024 epochs on mainnet), using the same anchor/effective weights as the
  rest of consensus. At 1/3 slashed, `3 x 1/3 = 1`, so the entire bond is at
  risk. Keep the full-bond base (`stake.getAmount()`), not the capped
  effective amount, so over-funded bonds cannot cheaply insure an attack.
- **Whistleblower:** 1/32 of the penalty; remainder refund locked for the
  withdrawal delay.
- **Inactivity leak:** keep value-real leak as the liveness backstop. It
  should be triggered only after the chain fails to finalize, never for a
  short outage.
- **Supply invariant:**
  - `maxSupply = 100B BIG` is a hard cap; no transaction, block, reward or
    genesis rule after genesis mints more.
  - Fees and rewards are transfers; they never change total supply.
  - Current code burns slash penalties and leaked value. If "constant 100B"
    means exactly 100B outstanding, route those amounts to a protocol
    security reserve (or to the honest voter reward pool next epoch) instead
    of burning. If burns are kept, document that the cap is 100B and the
    outstanding supply is deflationary. This is a decision, not an
    implementation detail: the reward verification code and tests must match
    it.

### 3.5 Why 1,024 validators and not more

The attestation embedding budget is the binding throughput limit:

- `MAX_ATTESTATIONS_PER_BEACON = 180`, 8 slots/epoch => 1,440 attestations per
  epoch hard ceiling; `MAX_EPOCH_REWARD_RECIPIENTS = 5000`.
- At 1,024 validators, average is 128 per slot. The current hash-based
  assignment has a binomial overflow tail: P(more than 180 in one slot) is
  about 1.16e-6, i.e. roughly one overflow slot every ~120 days at 900
  epochs/day. Overflow slots deterministically drop attestations.
  **Balanced assignment removes the tail:** rank active validators by a
  chain-derived epoch seed and assign ranks round-robin across the 8 slots, so
  every slot gets exactly 128. This is a consensus change to
  `AttestationData.assignedSlot` and its validation.
- Each attestation is bounded by 16 KiB (`MAX_SERIALIZED_BYTES`), including
  the 4,627-byte ML-DSA-87 signature, 2,592-byte pubkey and optional 8 KiB
  bridge sidecar. `AttestationData.serializedSize()` gives exact budgets at
  N=1,024 / 128 per slot:

  | Attestation shape | bytes each | MB/epoch | MB/beacon (128) | Mbps |
  |---|---|---|---|---|
  | minimal, no RANDAO/bridge | 7,367 | 7.54 | 0.94 | 0.63 |
  | RANDAO, no bridge | 7,431 | 7.61 | 0.95 | 0.63 |
  | RANDAO + typical 4,627 B bridge sidecar | 12,058 | 12.35 | 1.54 | 1.03 |
  | RANDAO + max 8,192 B bridge sidecar | 15,623 | 16.00 | 2.00 | 1.33 |

  These fit a 20 MB block and the 180-per-beacon cap, but the bridge sidecar
  roughly doubles the payload; measure real hardware verify CPU before
  locking the sidecar rule. `attestation_votes` is the hidden cost: one row
  stores the full 2,592-byte ML-DSA pubkey (~2.67 KB/row), so 1,024
  validators x 900 epochs/day means **921,600 upserts/day and ~2.5 GB/day**
  of worst-case row churn (live rows are only ~N, but writes are per
  attestation). Before adopting N=1,024, benchmark the database and consider
  storing a 32-byte pubkey digest (join the stake table) or skipping an
  upsert when the beacon/weight is unchanged. That is a storage/performance
  change, not a consensus change, but it must be measured first.
  Reward outputs are cheap by comparison: 1,024 recipients at 50 outputs/tx
  is 21 reward transactions per epoch (18,900/day).
  A local ML-DSA-87 verify microbenchmark on the 2026-12-27 development
  machine (i5-6600K, BC provider) measured ~289 us/verify (~3,456/s): 1,024
  verifications per 96 s epoch is ~0.31% of one core, or ~0.62% if every
  attestation also verifies its bridge sidecar; a 128-attestation 12 s slot
  is also ~0.31% of one core. That is not a production guarantee; rerun on
  the operator's target hardware before lock-in, but verification CPU is not
  the binding limit at N=1,024. The database write churn above is the cost
  that needs the benchmark.
- 2,048 / 4,096 validators are possible later only after raising
  `MAX_ATTESTATIONS_PER_BEACON` (to at least 320 / 512) and benchmarking
  ML-DSA verification, bandwidth, and storage. Keep `N x C` near 32.8B when
  scaling `N`, so the security ceiling does not change; more validators then
  split the same stake into smaller pieces. Recommended path: 1,024 first,
  2,048 after benchmarks if operator demand justifies it.

Candidate sets at constant `N x C = 32.768B BIG`:

| N | min BIG | cap BIG | capacity BIG | cap % supply | avg @20B staked | avg @30B staked | attestations/slot |
|---|---|---|---|---|---|---|---|
| 256 | 4,000,000 | 128,000,000 | 32,768,000,000 | 32.77% | 78.12M | 117.19M | 32 |
| 512 | 2,000,000 | 64,000,000 | 32,768,000,000 | 32.77% | 39.06M | 58.59M | 64 |
| **1,024** | **1,000,000** | **32,000,000** | **32,768,000,000** | **32.77%** | **19.53M** | **29.30M** | **128** |
| 2,048 | 500,000 | 16,000,000 | 32,768,000,000 | 32.77% | 9.77M | 14.65M | 256 (cap must rise) |
| 4,096 | 250,000 | 8,000,000 | 32,768,000,000 | 32.77% | 4.88M | 7.32M | 512 (cap must rise) |

At 1,024 with a 32M cap, the smallest set that can reach 1/3 at 30B staked is
ceil(10B / 32M) = 313 validators, i.e. 30% of all seats; no single validator
or small cartel can approach a blocking share. 256/512 sets need huge caps
(128M/64M BIG per validator) and give a smaller validator count for the same
security; 2,048/4,096 need the attestation-cap raise but are the scale-up
option. 1,024 is the best fit for current consensus limits.

---

## 4. Economics: fixed 100B, zero inflation, fee-only security budget

### 4.1 Fee revenue

`R = feePerTx x TPS x 31,536,000 s/year`. At the 0.5 BIG base recommended
in `plan/fee-market.md` (section 5.12–5.13):

| TPS | 0.001 BIG (current) | 0.1 BIG | 0.5 BIG |
|---|---|---|---|
| 1 | 0.000B (0.000%) | 0.003B (0.003%) | 0.016B (0.016%) |
| 10 | 0.000B (0.000%) | 0.032B (0.032%) | 0.158B (0.158%) |
| 100 | 0.003B (0.003%) | 0.315B (0.315%) | 1.577B (1.577%) |
| 1000 | 0.032B (0.032%) | 3.154B (3.154%) | 15.768B (15.768%) |

(Percentages are share of 100B supply per year. These are gross transfers to
the validator pool, not burns or net yield.)

Yield on staked share at 0.5 BIG base, fee-only:

| Staked share | E | 10 TPS | 100 TPS | 1000 TPS |
|---|---|---|---|---|
| 5% | 5.0B | 3.15% | 31.54% | 315.36% |
| 10% | 10.0B | 1.58% | 15.77% | 157.68% |
| 20% | 20.0B | 0.79% | 7.88% | 78.84% |
| 30% | 30.0B | 0.53% | 5.26% | 52.56% |
| 32.77% (capacity) | 32.77B | 0.48% | 4.81% | 48.12% |

At the 5% target yield, equilibrium staked share `s* = R / (5% x 100B)`:

| TPS | fee 0.1 BIG | fee 0.5 BIG |
|---|---|---|
| 1 | 0.06% (0.06B) | 0.32% (0.32B) |
| 10 | 0.63% (0.63B) | 3.15% (3.15B) |
| 100 | 6.31% (6.31B) | 31.54% (31.54B) |
| 1000 | 63.07% (63.07B) | 100% (cap) |

Reading:

- At **100 TPS and 0.5 BIG base**, equilibrium is ~31.5B BIG (31.5% of
  supply), just under the 32.77% capacity. Yield is 7.88% at 20B and 5.26% at
  30B; the capacity binds at 4.81%, so stake cannot run away into a
  2M-validator problem. This is the design center.
- At **10 TPS**, fee-only equilibrium is only 3.15B BIG (3.15% of supply;
  1/3 attack cost 1.05B = 1.05%). If that is not acceptable, one of:
  1. a **pre-minted security reserve** (section 4.3) tops up the reward pool,
  2. target yield is lowered (requires validators to accept lower return),
  3. accept lower security while usage is low; never fake security with an
     arbitrary cap raise.
- At **1000 TPS**, 0.5 BIG base overpays: equilibrium exceeds supply and
  yield at capacity is 48%. Fees should fall with throughput (or capacity
  should scale). The required base fee for 5% on 30B is:

| TPS | base fee to pay 1.5B BIG/year |
|---|---|
| 10 | 4.7565 BIG |
| 100 | 0.4756 BIG |
| 1000 | 0.0476 BIG |

  Fee-market v1 deliberately has no dynamic base fee; plan a periodic
  operator/governance review (or a future deterministic fee adjustment) so
  the security budget stays near `y* x E*` instead of becoming a 48% rent at
  high throughput. Keep the fee rule consensus-identical across nodes.

### 4.2 Attack cost

At total effective stake `E`, acquiring one third costs at least `E/3` in BIG
(before price impact), and the correlated slash puts the whole bond at risk.
The 2/3 threshold is the finalization threshold; >1/3 is the liveness halt
threshold.

| E (BIG) | share of supply | 1/3 cost BIG | 1/3 % supply | 2/3 cost BIG | 2/3 % supply |
|---|---|---|---|---|---|
| 2,048,000 (current max) | 0.0020% | 682,667 | 0.0007% | 1,365,333 | 0.0014% |
| 3,150,000,000 (10 TPS fee-only) | 3.1500% | 1,050,000,000 | 1.0500% | 2,100,000,000 | 2.1000% |
| 10,000,000,000 | 10.0000% | 3,333,333,333 | 3.3333% | 6,666,666,667 | 6.6667% |
| 20,000,000,000 (target low) | 20.0000% | 6,666,666,667 | 6.6667% | 13,333,333,333 | 13.3333% |
| 30,000,000,000 (target high) | 30.0000% | 10,000,000,000 | 10.0000% | 20,000,000,000 | 20.0000% |
| 32,768,000,000 (capacity) | 32.7680% | 10,922,666,667 | 10.9227% | 21,845,333,333 | 21.8453% |

In fiat terms, if BIG market cap is `Mcap`, the one-third attack costs
approximately `Mcap x (s/3)` plus market impact and slash loss. For example
at `s = 30%`, that is about **10% of market cap**; at `s = 20%`, about 6.7%.
This is the whole point of the design: security scales with the value staked,
not with a hard-coded 64-slot cap.

The 1/3 attacker loses its whole bond under the correlation penalty
(`3 x 1/3 = 1`) over the 1024-epoch window, cannot withdraw for 27.3 h, and
the correlation window is now equal to the withdrawal delay so it cannot
stagger past the penalty.

### 4.3 If fees are insufficient: pre-minted security reserve

Because supply is fixed and already pre-minted at genesis, a predictable
security budget is possible without inflation: reserve a tranche of the
100B at genesis for validator security and release it deterministically as a
transfer. It is not new supply.

Example: pre-allocate **10B BIG (10% of supply)** to a security reserve and
release a declining/fixed schedule over 8 years (e.g. 1.5B BIG/year for the
first years). Gap at 10 TPS and 0.5 BIG base to hold 30B staked at 5%:

- fees: 0.158B BIG/year; needed: 1.5B BIG/year; gap: **1.342B BIG/year**.
- A 10B reserve lasts ~7.4 years at that full gap; it lasts longer as TPS
  grows (at 100 TPS the gap is zero).
- Release schedule, not `target - actual fees`, is safer: a formula tied to
  measured fees can be gamed by self-paying fees. Use a deterministic per-epoch
  reserve release, cap it at the reserve balance, and stop when exhausted.
- The reserve is part of the genesis distribution CSV/coinbase, so no supply
  rule mints it; every node must see the same allocation and schedule.

If the operators reject a reserve, keep fee-only and accept that security is
proportional to usage; the 10 TPS row above (3.15B staked, 1.05% attack cost)
is the honest consequence.

### 4.4 Validator operating economics

A validator needs to cover hardware, bandwidth, ML-DSA verification CPU,
monitoring and key custody, plus a return for its bonded capital and
slashing risk. Let annual opex be `O` USD. At yield `y` and BIG price `p`:

`required effective stake (BIG) = O / (y x p)`.

For `O = $6,000/year`, `y = 5%`: required stake value = $120,000. At
`p = $0.01/BIG` that is 12M BIG (fits in the 32M cap); at `p = $0.001/BIG`
it is 120M BIG (does not fit; the chain cannot pay for professional operators
at 5% on a 32M cap in that scenario). At a 32M cap and 5% yield, gross
revenue per fully staked validator is worth `$1.6M x p` per year; opex is
covered when `p >= about $0.004/BIG` for `$6k` opex. This is a fiat-price
constraint outside consensus; publish it with the parameter set rather than
assuming an arbitrary USD yield.

With delegation (self-bond 1M, total cap 32M, commission ≤20%), a fully
delegated operator at 5.26% gross yield earns roughly:

- own bond: 1M x 5.26% = 52,600 BIG/year;
- commission: 20% x (31M x 5.26%) = 326,120 BIG/year;
- total: about 378,720 BIG/year before costs and proposer bonus, plus a strong
  incentive to keep the validator honest and online.

A delegator earns about 4.21% before the proposer bonus; the 1.05-percentage-
point difference is the operator's commission, and the operator also earns
5.26% on its own 1M BIG self-bond. This makes many validators economically
viable without lowering the minimum bond to dust.

---

## 5. Stake distribution and decentralization

Protocol parameters alone cannot create independent operators; the genesis
allocation and delegation policy decide whether "many validators" is real.

Current mainnet mints 100B BIG to one 2-of-3 multisig. That is a single
administrative key set and a single holder. For any future fresh genesis
(AGENTS: no production cut from agent work), publish and commit the allocation
in the genesis CSV/coinbase:

- **≥20% (20B BIG) to a validator/staking reserve** for self-bond grants,
  delegation programs and the security-budget release above, with a published
  schedule and independent-operator criteria; not held by one operator.
- **≥20% (20B BIG) to broad public distribution** (users, airdrop, liquidity,
  ecosystem participants) with vesting as needed, so 1,024 operators can
  attract delegated stake.
- **Team/treasury allocations with vesting and disclosure**, and a policy
  against a single entity holding a blocking share of active stake. The
  protocol can enforce per-validator caps and delegation caps; it cannot see
  common ownership, so operator diversity needs off-chain monitoring,
  foundation delegation criteria, geographic/client diversity and public
  reporting.
- **Self-bond requirement:** each active operator has ≥1M BIG at risk;
  1,024 operators require ≥1.024B BIG (1.024% of supply) in self-bonds.
  Combined with the 1024-seat churn limit (4/epoch) and 5-epoch activation
  delay, filling the set with sybils is slow and expensive; stake-ranked
  leases then let honest larger stake displace low-stake seats after a lease.

Key targets to report and verify:

- active validator count (target 1,024; monitor actual > 500 for launch),
- effective stake `E` and share of supply (`E/100B`),
- Nakamoto coefficient for 1/3 (validators needed to reach 1/3; target ≥ 100;
  at 30B staked and 32M cap it is 313),
- largest validator effective share (≤ 0.032% of supply; at 20B–30B active
  stake, one max-capped validator is about 0.11%–0.16% of active stake),
- delegation concentration (policy) and operator count per host/client,
- stake yield net of commission and actual opex coverage.

---

## 6. Bridge and other consensus couplings

`StakeWeights.MAX_ACTIVE_VALIDATORS` is defined as
`BridgeValidatorSetCommitment.MAX_VALIDATORS = 64` because the bridge
certificate for 64 validators fits the 380 KiB proof budget. A 1,024-active
validator set therefore needs a bridge redesign before or together with the
consensus set change:

- **Option A (recommended): full-set commitment + weighted point sortition.**
  The full active set is a Merkle-sum tree root (weights + total stake `E`)
  in the checkpoint. For each certificate, `K` points in `[0, E)` are
  derived from the finalized sortition seed; a point selects the validator
  whose stake interval contains it. Signers prove leaf membership/interval
  and sign the covered point indices; the light client verifies `q =
  floor(2K/3)+1` covered points. No full list is needed. Details, tree
  proofs and certificate format are in
  `plan/staking-bridge-committee-design.md`.
  With stake-weighted points and replacement, a 1/3 adversary controls
  ≥43/64 with probability ~3.3e-8 per checkpoint (~1.1% per year at 900
  epochs/day); at 40% stake it is ~1.0e-5 per checkpoint (~3.3 per year).
  `K = 64` on the 380 KiB budget is not safe enough. `K = 128` (~641 KiB,
  q=86) gives ~1.8e-9/year at 1/3 and ~1.6e-4/year at 40%; `K = 192`
  (~961 KiB, q=129) gives ~3.6e-16/year at 1/3 and ~8.5e-9/year at 40%.
  The 380 KiB budget must grow to ~650 KiB–1 MiB or the bridge must use a
  separate bonded custodian set/aggregation. Choose the committee size and
  proof budget explicitly; do not ship a sampled-64 bridge on the budget
  alone.
- **Option B: raise the single bridge set cap** to 1,024 and accept ~5–6 MB
  certificates. Rejected by the existing 380 KiB budget and light-client
  constraints; possible only with a much larger proof budget.
- **Option C: keep bridge custodians separate from consensus validators.**
  A separate fixed bridge custodian set (for example 64 custodians each
  bonding 100M BIG = 6.4B BIG, 1/3 attack cost 2.13B BIG = 2.13% of supply)
  avoids the coupling and fits 380 KiB, but adds a second trust/economic
  system. Use only if the certificate budget cannot grow.

Also update the bridge bootstrap/light-client code that currently reads `MAX_VALIDATORS` and the capped active set (`BridgeBootstrapSupport`, `BridgeLightClientCommitments`, `SlashingService`, `CasperService` sidecar paths) so every consumer uses the same full-set root and committee rule. All of this is consensus-visible and fresh-genesis.

---

## 7. Implementation phases (plan only; no code here)

### Phase 0 — validate the numbers and measure (no consensus change)

- Run `python3 plan/staking-economics-100b-model.py`; freeze the target
  parameter set after review with operators.
- Benchmark N=1024 (and 2048 for the scale-up case): serialized attestation
  bytes with/without bridge sidecar, ML-DSA verify throughput per epoch,
  `attestation_votes` rows and pruning under the 10-epoch lookback, beacon
  size, `EpochRewardService` output count and block shape.
- Write a deterministic simulation/invariant harness for attack cost, yield,
  seat churn, withdrawal queue and correlation penalty; add tables as tests
  once constants are selected.
- Confirm the supply-sink decision (strict 100B vs deflationary burn) and
  whether a pre-minted reserve is adopted.

### Phase 1 — fresh-genesis consensus cut (all nodes same image)

1. **StakeWeights / StakeService:** `MIN_STAKE = 1_000_000 BIG`,
   `MAX_EFFECTIVE_BALANCE = 32_000_000 BIG`, `MAX_ACTIVE_VALIDATORS = 1024`;
   keep one shared derivation for all consumers. Replace FIFO
   `capActiveValidators` with the stake-ranked lease/queue state machine
   (separate design review first); update `ActiveValidatorCapTest`,
   election-snapshot, finality, reward, slashing and bridge tests.
2. **Attestation schedule:** balanced `assignedSlot` (epoch seed + rank
   round-robin) so N=1024 gives exactly 128 per slot; update validation and
   tests. Eliminates the ~one overflow slot/120 days tail of the current hash
   assignment.
3. **Churn unification:** `PosTransitionService.churnCap` and
   `AncestryChurnReplay.cap` use `StakeService.churnLimit` (max(4,
   active/65536)); keep activation delay 5 epochs and withdrawal delay 1024
   epochs on mainnet; test queue bounds and reorg restoration.
4. **Slashing:** set `CORRELATION_PENALTY_WINDOW_EPOCHS` to
   `withdrawalDelayEpochs(slotsPerEpoch)` (1024 on mainnet); keep full-bond
   penalty base and multiplier 3; implement the chosen penalty sink and test
   value conservation (strict 100B) or burn (deflationary).
5. **Rewards:** implement 85/15 voter/proposer split if adopted; preserve
   voter-only eligibility, deterministic rounding, recipient cap, and
   no-burn redistribution; update `EpochRewardService`, reward verification
   and epoch reward tx tests. Reward outputs stay ≤5,000 recipients.
6. **Fees:** adopt the 0.5 BIG base recommended in `plan/fee-market.md` (or
   the operator-chosen value) in the same fresh-genesis release; confirm that
   fee accounting is transfer-only and the epoch pool is not burned.
7. **Bridge:** decouple consensus set from bridge certificate; implement the
   chosen full-set commitment + committee/aggregation design from
   `plan/staking-bridge-committee-design.md` and prove the security math in
   tests (committee selection determinism, quorum threshold, light-client
   verification, bootstrap).
8. **Parameters as consensus identity:** these constants currently live in
   static classes; if they become per-network, include them in canonical
   network parameters so two nodes with different values cannot share a
   genesis/handshake. At minimum, document that every node must run the same
   image. After approval, update `blockchain.md`'s staking section (it still
   describes 32,000 BIG / 64-slot-era rules) so public docs match the chain.

### Phase 2 — delegation/pool subsystem

Follow `plan/staking-delegation-design.md` (separate design document and
review required): bond ledger with per-bond owner credentials, reward-index
claim accounting, commission cap, slashing pass-through, exit/withdraw
queues, anti-spam minimum delegation, reorg/replay determinism, and either a
trustless claim pool or an explicitly disclosed custodial payout model. Must
follow `AGENTS.md` store rules: new columns in `updateDatabse()` behind
`ensure*` probes, module store ownership, deterministic reward/refund
accounting. Do not add validator-specific methods to `BlockStoreInterface`.

### Phase 3 — security reserve and fee sustainability

- If adopted: encode the pre-minted reserve allocation in the genesis
  distribution and a deterministic per-epoch release in reward planning.
- Add a reviewed periodic base-fee adjustment (or a future deterministic fee
  formula) so revenue tracks `y* x E*`, not 48% at high TPS. Keep the v1
  fee-market rule simple; do not hide a node-local fee switch.

### Phase 4 — scale-out (optional)

- After N=1024 has run stably and the bridge design is proven, benchmark and
  consider N=2,048 with cap 16M and `MAX_ATTESTATIONS_PER_BEACON >= 320`
  (keep `N x C ≈ 32.8B`). Do not scale N without the same bridge and
  attestation review.

**Deployment rule:** none of Phase 1–4 is deployed by agent work. Production
requires operator approval, a fresh genesis where consensus rules change, the
same image on every node, and the verification in `AGENTS.md`. No
`helper/prod` up/reset/upgrade commands from this plan.

---

## 8. Verification matrix for the implementation

- **Unit/invariant tests:** effective balance cap; min/max bond; N cap;
  stake-ranked lease determinism and reorg rollback; hysteresis; churn
  single-source; balanced slot assignment exactly balanced for N=1024/2048;
  active-set equality across election, finality, rewards, slashing and
  bridge; reward split sums to the epoch fee pool without dust loss; slashing
  penalty at 1/16 floor and at 1/3 correlation equals full bond; correlation
  window 1024 epochs; penalty sink conserves total (or burn ledger);
  withdrawal/exit queue bounds; supply invariant across a full epoch
  (mint/transfer/burn accounting).
- **Security scenarios:** fill 1,024 seats with minimum bonds and displace
  with higher stake; attacker buys 1/3 at 10B/20B/30B staked; stagger
  equivocations across epochs; offline 1/3 and inactivity leak; bridge
  committee sampling and quorum; light-client bootstrap from a full-set root.
- **Economic checks:** equilibrium stake `s*` for measured TPS/fee; yield at
  target; reserve exhaustion schedule; voting/proposer reward share; operator
  commission economics; delegation concentration limits.
- **Performance checks:** N=1024 attestation payload/verification/DB rows;
  N=2048 feasibility; reward transaction count; beacon size; sync snapshot
  and reorg cost.
- **Repository checks after code changes (not this doc):**
  `mvn -q -DskipTests package`, `mvn -B verify`, and
  `helper/check-layer-deps.sh` per `AGENTS.md`.

---

## 9. Open decisions for the operator

1. Strict 100B outstanding supply (route slash/leak penalties to reserve or
   honest pool) vs 100B cap with burns (deflationary).
2. Delegation/pools adopted now, or a smaller active set with a published
   genesis distribution to independent operators.
3. Pre-minted security reserve (size and release schedule) vs fee-only.
4. Choose N=1,024 (recommended v1) or plan 2,048 after benchmarks; minimum
   self-bond 1M and cap 32M.
5. Fee base: 0.5 BIG at ~100 TPS, with a chosen periodic adjustment rule.
6. Penalty sink and commission cap (20% proposal); delegation minimum.
7. Bridge committee size/proof budget (128–192 signers or aggregation) and
   whether L0 consensus finality must back bridge certificates.
8. Genesis allocation/vesting for any fresh genesis; current mainnet chain
   stays untouched unless a new genesis is explicitly approved.

---

## 10. Reference appendix

Formulas:

```text
S             = 100,000,000,000 BIG
effective(v)  = min(bond(v), C)               for active v with bond >= M, else 0
E             = sum(effective(v))             over active seats (<= N x C)
capacity      = N x C
attack(1/3)   = E / 3
attack(2/3)   = 2E / 3
yield         = feeRevenue / E
feeRevenue    = feePerTx x TPS x 31,536,000
equilibrium s = min(capacity, feeRevenue / (y* x S)) / S
baseFee needed for (E*, y*) = y* x E* / (TPS x 31,536,000)
```

Selected constants to change in code when approved:

- `bigt-ai-core/src/main/java/net/bigtai/core/StakeWeights.java`
  (`MIN_STAKE`, `MAX_EFFECTIVE_BALANCE`, `MAX_ACTIVE_VALIDATORS`,
  `capActiveValidators`; selection/lease rules and tests)
- `bigt-ai-servercore/src/main/java/net/bigtai/server/service/StakeService.java`
  (churn, activation/withdrawal, slashing reward accounting, stake lifecycle)
- `bigt-ai-servercore/src/main/java/net/bigtai/server/service/PosTransitionService.java`
  and `AncestryChurnReplay.java` (churn unification)
- `bigt-ai-core/src/main/java/net/bigtai/core/AttestationData.java`
  (`assignedSlot`, balanced schedule)
- `bigt-ai-servercore/src/main/java/net/bigtai/server/service/CasperService.java`
  (`MAX_ATTESTATIONS_PER_BEACON`, leak, slashing correlation trigger,
  finality weights)
- `bigt-ai-servercore/src/main/java/net/bigtai/server/service/SlashingService.java`
  (correlation window and evidence)
- `bigt-ai-servercore/src/main/java/net/bigtai/server/service/EpochRewardService.java`
  and `bigt-ai-servercore/src/main/java/net/bigtai/server/service/base/ServiceVerifyReward.java`
  (85/15 split, recipients, no-burn/sink)
- `bigt-ai-servercore/src/main/java/net/bigtai/server/service/SlotService.java`
  (proposer reward accounting, fee pool)
- `bigt-ai-core/src/main/java/net/bigtai/core/BridgeValidatorSetCommitment.java`
  and `bigt-ai-servercore/.../BridgeLightClientCommitments.java`,
  `BridgeBootstrapSupport.java` (bridge decoupling)
- `bigt-ai-core/src/main/java/net/bigtai/params/NetworkParameters.java`
  (`defaultFee`, any per-network consensus parameters, canonical identity)
- `bigt-ai-core/src/main/java/net/bigtai/core/UtilGeneseBlock.java`
  (genesis allocation/reserve only if a fresh genesis is approved)

This appendix is a touch-point map for a future implementation, not a change
list for this plan.

---

## 11. Implementation status (working tree, not activated)

### 11.1 Implemented primitives

- **Economics constants.** `StakeWeights` now uses `MAX_ACTIVE_VALIDATORS =
  1024`, `MIN_STAKE = 1_000_000 BIG`, `MAX_EFFECTIVE_BALANCE = 32_000_000 BIG`,
  `SEAT_LEASE_EPOCHS = 256`, `HYSTERESIS_BPS = 500`, and churn limit
  `max(4, active / 65536)` (4 at the 1024-seat target).
- **Stake-ranked admission.** `StakeWeights.capActiveValidators` filters on the
  minimum bond, canonicalises duplicate validator keys, ranks by effective
  balance, and truncates to 1024. It is deterministic and chain-derived.
- **Seat leases and churn.** `StakeWeights.bootstrapSeats` staggers initial
  leases, and `StakeWeights.deriveSeats` runs the deterministic lease/churn
  state machine with grace epochs, hysteresis-only ranking, and re-entry of
  displaced incumbents. `StakeRecord.leaseEndEpoch` carries the lease bound.
- **Unified churn and correlation windows.** `PosTransitionService.churnCap`
  and `AncestryChurnReplay.cap` share `StakeService.churnLimit`; the slashing
  correlation window is derived from `withdrawalDelayEpochs(slotsPerEpoch)`
  instead of the fixed 64-epoch value.
- **Seat snapshots.** `SlotService` validator snapshots carry
  `leaseEndEpoch` as a fifth field and derive seat snapshots from the prior
  branch-keyed seat list. `RandaoService` can locate the boundary beacon at or
  below a slot epoch. The read path's lazy derivation now applies the same
  lease-aware bootstrap/transition instead of returning an unseated active
  list.
- **Consensus consumers.** `SlotService.seatValidatorsForEpoch` resolves the
  frozen seat snapshot for a chain epoch from the branch's last beacon at or
  below the epoch end, using the writer's slot-keyed boundary row (with lazy
  lease derivation when the row is absent). Finality and inactivity weights
  (`CasperService`), reward recipients and the reward stake cap
  (`ServiceBaseCheck`), the slashing correlation denominator (`StakeService`),
  withdrawal/activation churn counts (`StakeService`, `AncestryFold`,
  `PosTransitionService`) and GHOST/fork-choice weights and validator counts
  (`GhostService`, `ServiceVerifyReward`, `BlockStoreService`) now read that
  one seat set instead of the stake-ranked active set. Branch-derived
  membership is copied with local mutable exit/slash flags cleared so a node's
  own apply position cannot shrink a frozen seat set.
- **Balanced attestation scheduling.** `AttestationSchedule` assigns seats to
  slots round-robin with a deterministic permutation, giving exact balance
  when `seats % slotsPerEpoch == 0`, with a hash-per-key legacy slot for
  sparse sets below one full round, plus `AttestationData` overloads.
  `AttestationScheduleService` resolves the cached epoch view from the frozen
  seat snapshot and the boundary-hash epoch seed; duty signing, P2P relay,
  `CasperService.processVote`, embedded-attestation validation and proposer
  embedding, and slashing-evidence checks all validate against that view.
- **Bridge full-set commitment.** `BridgeValidatorSetCommitment.MAX_VALIDATORS`
  is raised to 1024. `BridgeValidatorSetTree` provides Merkle-sum full-set
  leaves, quorum/recommended `k` constants, and weighted point sortition.
  `BridgeCommitteeCertificate` adds the bounded header/entry certificate
  verifier over that root (leaf interval, claimed points, ML-DSA signature,
  distinct-point quorum, duplicate/fail-closed checks).
  `BridgeProofService` stays fail-closed at 64 full-list signers.
- **Fee base and fixed-supply penalty sink.** The fee-market work already in
  the tree sets `MainNetParams` to `FeeSchedule.V1_BASE_FEE` (0.5 BIG) with the
  v1 schedule active, so no new fee base change is needed here. V1 rewards
  remain 100% to attesting voters (the plan explicitly allows voter-only v1);
  the optional 85/15 proposer split remains an operator choice.
  `PenaltySink` derives a deterministic protocol-reserve address from the
  chain identity. Slashing now mints the refund, whistleblower share and
  penalty remainder separately, with the remainder sent to the reserve;
  inactivity leaks mint the reduced replacement bond plus the leaked
  reduction to the reserve (`v4` leak intent records, with legacy `v3` records
  still readable). Neither path burns value, so the 100B total supply is
  unchanged; releasing the reserve later requires a fresh-genesis policy.
- **Public documentation.** `blockchain.md` describes the 1M BIG bond, 1024
  seats, 32M BIG effective cap, lease/hysteresis, correlated slashing, fixed
  supply, the balanced attestation schedule and the 0.5 BIG v1 fee target.

### 11.2 Remaining work before activation

These items remain deliberately out of the current change and are required
before activation:

1. Real-store end-to-end reorg/branch verification of seat evolution remains
   before activation. The finality, inactivity, reward, slashing-denominator,
   churn-count and fork-choice consumers now read the frozen seat snapshot
   through `SlotService.seatValidatorsForEpoch`; unit tests cover chain-vs-slot
   epoch resolution and a frozen-snapshot consumer read.
2. `BridgeLightClientCommitments` / `BridgeBootstrapSupport` and light-client
   certificate verification still use the legacy full-list certificate
   format. `BridgeValidatorSetTree` and `BridgeCommitteeCertificate` are
   primitives only until that format is replaced and every node is upgraded
   together; certificate budget/`K` remains an operator decision.
3. The optional 85/15 voter/proposer split is not implemented; the current
   `EpochRewardService` remains fee-pool-to-attesters. The fixed-supply
   penalty sink is implemented as a deterministic protocol-reserve transfer
   for slashing and inactivity leaks.
4. Delegation and pools (`plan/staking-delegation-design.md`) are not
   implemented.
5. Production activation still requires operator approval, coordinated image
   rollout, and a fresh genesis.
