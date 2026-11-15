# Bank Deposits with Configurable Interest — Design & Implementation Plan

Status: **Draft — design only, no code yet.**
Scope: tokenized bank deposit products on `L1-order`, with fixed, periodic,
step-up, tiered, floating and compounding interest variants. The deposit token
is a bank-liability receipt, not a bond or equity.

Companion documents:

- [`plan/hkd.md`](hkd.md) — native HKD-X settlement asset and `asset.class`
  profiles.
- [`plan/bond-token.md`](bond-token.md) — coupon/accrual/redemption math and
  the typed action/claim engine this plan reuses.
- [`plan/l1-order-securities.md`](l1-order-securities.md) — where the action,
  snapshot and claim engine actually lives.
- [`plan/stablecoin-policy.md`](stablecoin-policy.md) — transfer restrictions,
  allowlists and pause/freeze policy.
- [`AGENTS.md`](../AGENTS.md) — L0/L1 ownership and the “do not change L0
  deployment behaviour” rule.

---

## 1. Executive summary

Add a **tokenized deposit receipt** product to `L1-order`:

1. A deposit product is a normal native token (`TokenType.token`) with
   `asset.class=deposit` in `TokenKeyValues`. The `Token` wire format and
   `TokenType` ordinals do not change.
2. One token unit represents deposit principal in the product currency (for
   HKD, `decimals=2`, so 100 units = HKD 1.00).
3. The bank pre-mints receipt tokens into a reserve address. A customer opens a
   deposit by exchanging HKD-X for receipt tokens in one `BLOCKTYPE_TRANSFER`
   block (cash and receipt legs are atomic).
4. Interest and principal use the existing typed action/claim engine:
   - `BLOCKTYPE_SECURITY_ACTION` records the bank-signed interest, bonus,
     capitalization, rate-reset, early-withdrawal or maturity action.
   - `BLOCKTYPE_SECURITY_CLAIM` pays the holder from a bank-funded pool and
     marks the entitlement claimed.
5. Interest variants:
   - **fixed bullet** — one payment at maturity;
   - **fixed periodic** — monthly/quarterly/semi-annual/annual cash interest;
   - **step-up** — rate schedule by period;
   - **tiered** — rate depends on the holder’s principal band;
   - **compounding** — interest paid in deposit tokens, increasing principal;
   - **floating** — bank-signed rate reset per period (v2; no external oracle
     in v1);
   - **promotional/bonus** — one-off extra interest action.
6. Maturity and early withdrawal are principal actions. A maturity claim spends
   the holder’s receipt tokens back to the bank and receives principal cash from
   the bank’s funded pool, so the receipt cannot be claimed twice.
7. No new `BlockType` and no L0 change. The feature lives entirely on
   `L1-order`; L0 continues to reject deposit token creation and typed action
   blocks through its existing allow-set.

Recommended chain: **`L1-order` first**, because it already has token creation,
HKD-X, the typed security action/claim engine, snapshots/entitlements and the
order book if the bank later wants a secondary market.

Do **not** launch before bank counsel, the regulator and the deposit-protection
adviser sign off on the legal model.

---

## 2. Goals and non-goals

### 2.1 Goals

1. Issue deposit products whose terms are authoritative and immutable:
   currency, term, maturity, rate structure, payment frequency, day count,
   early-withdrawal penalty and transferability.
2. Let a customer open a deposit atomically: HKD-X in, deposit receipt token
   out.
3. Pay interest in cash or in kind, on a schedule, with deterministic on-chain
   calculation, auditable entitlements and claim nullifiers.
4. Support multiple interest structures without introducing a new block type or
   a smart-contract VM.
5. Support maturity and early withdrawal atomically: receipt token back to the
   bank, principal cash to the holder.
6. Keep deposit principal, interest pool, tax and bank-ledger reconciliation
   reconcilable.
7. Preserve L0 deployment behaviour and the L0/L1 store boundary.

### 2.2 Non-goals for v1

- A lending/credit product, mortgage, overdraft or revolving facility.
- A money-market fund, collective investment scheme or negotiable CD that is
  legally a security. Those require separate securities analysis.
- Partial withdrawals. v1 is full withdrawal/maturity only; partial redemption
  needs token splitting and a separate claim rule.
- A trustless interest-rate oracle. Floating rates are bank-signed; no external
  feed becomes consensus data in v1.
- Automatic compounding by mutating an existing token. Compounding is paid in
  deposit-token units.
- Fiat bank-rail automation. Fiat deposits/withdrawals remain off-chain and
  reconciliation-gated.
- Negative interest rates.
- Cross-chain deposits or L1↔L1 bridges.

---

## 3. Legal model and product boundary

### 3.1 What the token is

The token is a **bank-issued deposit receipt**, not a bond, share or
stablecoin:

- The bank remains the legal deposit taker and debtor.
- The token records the bank’s obligation and the holder’s principal.
- The token is **non-transferable by default**. A transferable deposit receipt
  may be a negotiable instrument or security in some jurisdictions; that is a
  separate legal product and must not be enabled by a product flag alone.
- The on-chain record does not replace the bank’s core ledger, regulatory
  reporting or deposit-protection records.

Recommended legal model: **beneficial record layer**, where the bank’s ledger
and the chain register are reconciled, and the bank remains the regulated
deposit taker. Do not market the token as a security, fund share or
stablecoin.

### 3.2 Required sign-offs

- Banking/deposit-taking licence and permitted activities.
- Deposit-protection scheme treatment.
- Customer disclosures: fixed vs floating, early withdrawal, penalties,
  compounding, tax withholding.
- AML/KYC, sanctions and source-of-funds controls.
- Whether the product is transferable at all.
- Reserve/attestation and insolvency treatment.

---

## 4. Product model

A product is a token with immutable terms. A new rate, term or promotion is a
new product token; existing product terms are never mutated.

### 4.1 Deposit types

| Type | Description | Interest |
|---|---|---|
| `term` | Fixed term, maturity date/chainlength | Fixed/step-up/tiered/floating |
| `notice` | Withdrawal after notice period | Fixed, paid on withdrawal |
| `demand` | Instant access | Tiered or promotional; no fixed maturity |
| `compounding` | Term deposit that capitalizes interest | Paid in deposit units |

### 4.2 Token profile keys

All keys live in `TokenKeyValues`; no `Token` field is added.

```text
asset.class                     = "deposit"
asset.deposit.kind              = "term" | "notice" | "demand" | "compounding"
asset.deposit.productId         = "<bank product id>"
asset.deposit.currency          = "HKD"
asset.deposit.issuer            = "<licensed bank legal entity>"
asset.deposit.legalDocHash      = "<terms/disclosure hash>"
asset.deposit.termsHash         = "<product terms hash>"
asset.deposit.authorizedPrincipal = "<max outstanding principal, minor units>"
asset.deposit.termDays          = "90" | "180" | "365" | ...
asset.deposit.maturityDate      = "<ISO date>"          (optional)
asset.deposit.maturityChainlength = "<chainlength>"     (optional)
asset.deposit.interestMode      = "fixed" | "step_up" | "tiered" | "floating" | "compounding"
asset.deposit.payoutMode        = "cash" | "capitalize"
asset.deposit.frequency         = "monthly" | "quarterly" | "semi_annual" | "annual" | "at_maturity"
asset.deposit.rateBps           = "350"                 (fixed base rate)
asset.deposit.rateSchedule      = "0:350,90:400,180:450" (period/day -> bps)
asset.deposit.tierSchedule      = "0:200,100000:300,500000:400" (min principal -> bps)
asset.deposit.dayCount          = "ACT/365" | "ACT/360" | "30/360"
asset.deposit.earlyWithdrawalPenaltyBps = "100"
asset.deposit.transferable      = "false"               (must be false in v1)
asset.deposit.rollover          = "none" | "auto"
asset.deposit.protectionScheme  = "<scheme id>"         (optional)
asset.deposit.rateAuthority     = "<bank rate-signing pubkey>"
```

Validation rules:

- `authorizedPrincipal`, rates, thresholds and penalties are non-negative;
  rates are capped by a network/product limit.
- `rateSchedule` and `tierSchedule` are strictly sorted, non-overlapping and
  canonically encoded; malformed schedules reject the token.
- `maturityDate` and `maturityChainlength` are not both absent for `term` or
  `compounding`.
- `transferable=true` is rejected in v1.
- `asset.deposit.rateAuthority` must be a bank-authorised key for floating
  products.
- `asset.deposit.currency` must be a settlement token available on the chain
  (HKD-X in v1).

### 4.3 Interest calculation

Use `BigInteger` only; no floating point.

```text
interest = floor(principalUnits * rateBps * days
                 / (10000 * dayCountDenominator))
```

- `principalUnits` is the holder’s deposit balance in token minor units.
- `ACT/365`: denominator 365 (366 in a leap year if the product says so).
- `ACT/360`: denominator 360.
- `30/360`: day count uses 30-day months and 360-day years.
- Rounding is always down per holder; residual dust stays in the bank pool.
- Tiered products split the balance across tiers and sum each band’s interest:
  `sum(floor(bandPrincipal * bandRateBps * days / (10000 * denom)))`.
- Step-up products select the rate by period index from `rateSchedule`.
- Compounding products calculate interest on the current principal at each
  capitalization and pay it in deposit-token units:
  `units = floor(interest / principalUnit)`.
- Negative or zero rates are rejected in v1 unless a future product explicitly
  supports them.
- Interest period boundaries come from the bank-signed action; the chain does
  not invent business-day calendars.

### 4.4 Payment modes

| Mode | Action | Payout |
|---|---|---|
| Fixed bullet | `INTEREST` at maturity | Cash |
| Fixed periodic | `INTEREST` per period | Cash |
| Step-up | `INTEREST` per period with schedule rate | Cash |
| Tiered | `INTEREST` per period, snapshot-based | Cash |
| Compounding | `INTEREST_CAPITALIZATION` per period | Deposit tokens |
| Bonus/promotional | `BONUS_INTEREST` | Cash |
| Floating | `RATE_RESET` then `INTEREST` per period | Cash |

Floating-rate v2: the bank signs a `RATE_RESET` action before each period. The
interest action must reference the latest confirmed reset for that product and
period. No external oracle is consensus data in v1.

---

## 5. On-chain flows

### 5.1 Product issuance

1. Bank creates the product token with `BLOCKTYPE_TOKEN_CREATION` and the
   `asset.class=deposit` profile.
2. `DepositTokenPolicy` (L1-order) validates the profile, authorised principal,
   maturity, schedules and non-transferability.
3. Bank mints receipt tokens into its reserve address, capped by
   `authorizedPrincipal`.

The token supply is bank inventory + customer holdings. Outstanding deposits are
customer holdings, not total supply.

### 5.2 Deposit open (atomic DvP)

A normal `BLOCKTYPE_TRANSFER` block with two transactions:

1. Customer transfers HKD-X to the bank.
2. Bank transfers the equivalent deposit receipt tokens to the customer.

`checkFullTransactionalSolidity` validates each transaction independently, so
the block is atomic: both legs confirm or neither does. KYC/allowlist checks
happen before the block is built; the chain records the DvP.

### 5.3 Interest payment

1. Bank computes the holder snapshot as of `recordChainlength`.
2. Bank signs an `INTEREST` action with:
   - token id, action sequence, record/ex/pay chainlengths;
   - period start/end, rate (or schedule reference), day count;
   - entitlement root/total and payout token/pool.
3. On confirmation, the action is stored and the entitlement rows are published.
4. Each holder submits a `BLOCKTYPE_SECURITY_CLAIM`:
   - claim input is owned by the entitled address;
   - payout is at least the claim amount of the payout token;
   - the entitlement row is marked claimed.
5. Unconfirm reverses the claimed mark; reorgs cannot double-pay.

Interest is paid from a bank-funded HKD-X pool. The action must not be
confirmed unless the pool covers `entitlementTotal`.

### 5.4 Compounding

`INTEREST_CAPITALIZATION` uses the deposit token as the payout token and the
bank’s token reserve as the payout pool. The claim transfers deposit tokens to
the holder; principal grows without changing total token supply. The next
interest period uses the increased balance.

### 5.5 Maturity / principal redemption

1. Bank signs a `DEPOSIT_REDEMPTION` action at maturity.
2. The holder’s claim transaction:
   - spends the holder’s deposit receipt tokens and sends them to the bank
     reserve address;
   - receives principal cash from the bank’s funded pool.
3. The entitlement is marked claimed.

This prevents the holder from keeping the receipt token and claiming principal
twice. The claim rule is enforced in `SecurityClaimHandler` for deposit
principal actions.

### 5.6 Early withdrawal

1. Holder requests withdrawal through the bank API/wallet.
2. Bank signs `EARLY_WITHDRAWAL` with:
   - principal returned;
   - accrued interest to the withdrawal date;
   - penalty (bps or fixed) deducted;
   - net payout.
3. Claim spends the receipt tokens to the bank and pays the net cash.

v1 supports full withdrawal only. Partial withdrawal needs token splitting and a
new claim rule; defer to v2.

### 5.7 Rollover

v1 handles rollover off-chain: at maturity the bank can open a new deposit and
transfer a new product token. A typed `DEPOSIT_ROLLOVER` action can be added in
v2 once the legal/tax treatment of automatic rollover is settled.

---

## 6. Reuse of the action/claim engine

Do **not** add a new block type. Extend the existing typed action/claim engine,
which already provides snapshots, Merkle entitlements, claim nullifiers,
reorg-safe confirmation and payout enforcement.

### 6.1 `asset.class=deposit`

Add `DEPOSIT` to `SecurityProfile` and the action-class checks. The name
“security” is historical; the block type remains `BLOCKTYPE_SECURITY_ACTION`.
A deposit is not a security, but it uses the same deterministic action engine.

### 6.2 New action types

Append by name (the enum is persisted by name, so existing ordinals do not
shift):

```text
INTEREST
INTEREST_CAPITALIZATION
BONUS_INTEREST
RATE_RESET
DEPOSIT_REDEMPTION
EARLY_WITHDRAWAL
DEPOSIT_ROLLOVER
```

Existing `COUPON`, `REDEMPTION` and `AMORTIZATION` remain bond/equity actions.
Do not overload them with deposit semantics.

### 6.3 Rules and math

- `SecurityActionRules` gains deposit cases:
  - `INTEREST`: period, rate/schedule, day count and payout token required;
  - `INTEREST_CAPITALIZATION`: payout token must be the deposit token;
  - `BONUS_INTEREST`: fixed amount/pool;
  - `RATE_RESET`: rate authority signature and period required;
  - `DEPOSIT_REDEMPTION`: principal payout and maturity/early terms;
  - `EARLY_WITHDRAWAL`: principal, penalty and accrued interest terms;
  - `DEPOSIT_ROLLOVER`: successor product token.
- `SecurityActionCalculator` gains deposit entitlement math and returns zero
  for `RATE_RESET`.
- `SecuritySnapshotService` reuses the as-of holder query and Merkle tree.
- `SecurityClaimHandler` gains deposit claim rules:
  - interest/bonus: no receipt-token spend;
  - capitalization: payout token is the deposit token;
  - principal/early withdrawal: claim must move the receipt tokens to the bank.

### 6.4 Activation

- `bigtangle.deposits.active=false` by default.
- `bigtangle.deposits.activationChainlength=<height>`.
- Deposit token creation and deposit actions are rejected before activation.
- Activation is an L1-order parameter change, not an L0 change.

---

## 7. Store and API surface

### 7.1 Store

Reuse:

- `security_snapshot` / `security_entitlement` for snapshots and claims;
- `UserData` rows for deposit actions;
- existing token and UTXO tables.

No new table is required for v1. If a product/position read model is needed for
the bank console, add it as a projection in `l1-order`, not as consensus state.

### 7.2 APIs

```text
GET  /api/deposit/products
GET  /api/deposit/product/{productTokenId}
GET  /api/deposit/positions?address=
GET  /api/deposit/interest/preview?productTokenId=&principal=&from=&to=
GET  /api/deposit/actions?tokenId=
GET  /api/deposit/claims?tokenId=&address=
POST /api/deposit/snapshot        (bank authority)
POST /api/deposit/interest        (bank authority, signed action)
POST /api/deposit/principal       (bank authority, signed action)
POST /api/deposit/early-withdrawal (holder request; bank signs action)
POST /api/deposit/claim           (holder claim)
```

All bank-authority write endpoints require the bank signing key and the same
M-of-N authority as token issuance. Holder claim endpoints build the claim
transaction and require the holder’s signature.

### 7.3 Wallet

Add builders:

- `createDepositOpenTransaction(...)` — HKD-X to bank, receipt tokens to holder.
- `createDepositInterestClaimTransaction(...)`.
- `createDepositPrincipalClaimTransaction(...)` — receipt tokens to bank,
  principal to holder.
- `createDepositEarlyWithdrawalClaimTransaction(...)`.

---

## 8. Phased implementation

### Phase 0 — Legal and product definition

- Confirm deposit-taking licence, deposit protection, transferability and
  disclosure.
- Define the v1 product catalogue and rate schedules.
- Decide whether the token is a record layer or a redeemable instrument.
- No code.

### Phase 1 — Core profile and math

- Add `DEPOSIT` to `SecurityProfile` and `DepositProfile` helpers.
- Add deposit action types.
- Add `DepositMath` / extend `SecurityActionCalculator`.
- Add strict schedule parsing and validation.
- Tests: fixed, periodic, step-up, tiered, compounding, day count, leap year,
  rounding, malformed schedules.

### Phase 2 — Product issuance and token policy

- `DepositTokenPolicy` in `l1-order` registered as a `TokenCreationPolicy`.
- Validate `asset.class=deposit`, authorised principal, maturity, schedules,
  non-transferability and activation gate.
- Tests: accepted/rejected profiles, L0 rejection, supply cap.

### Phase 3 — Deposit open / close DvP

- Wallet builders and transfer policy for non-transferable receipts.
- Atomic open block tests (cash + receipt legs).
- Principal claim that returns receipts to the bank.
- Tests: replay, double claim, insufficient pool, wrong holder.

### Phase 4 — Cash interest

- `INTEREST` action creation and snapshot.
- Claim payout from the bank pool.
- Tests: fixed bullet, periodic, step-up, tiered; multi-holder Merkle;
  unconfirm/reorg; dust.

### Phase 5 — Compounding and bonus

- `INTEREST_CAPITALIZATION` with deposit-token payout.
- `BONUS_INTEREST`.
- Tests: principal growth, total supply unchanged, next-period base.

### Phase 6 — Early withdrawal and maturity

- `EARLY_WITHDRAWAL` and `DEPOSIT_REDEMPTION`.
- Penalty and accrued-interest math.
- Tests: full withdrawal only, maturity, penalty, no double claim.

### Phase 7 — Floating rate (v2)

- `RATE_RESET` action and authority validation.
- Interest action references the latest reset.
- Tests: stale reset, wrong authority, period mismatch.

### Phase 8 — API, wallet and operations

- Bank console endpoints, reconciliation reports, monitoring.
- Runbooks for rate changes, maturity, failed pools, reorgs.
- No activation until legal and operational sign-off.

### Phase 9 — Activation

- Set `bigtangle.deposits.active=true` and activation chainlength.
- Coordinated L1-order validator upgrade.
- No L0 deployment change.

---

## 9. Tests and acceptance

Minimum test matrix:

- Interest math vectors for every mode and day-count convention.
- Tier boundaries and exact-boundary rounding.
- Step-up periods and leap-year edge cases.
- Compounding principal and token-unit rounding.
- Snapshot/claim Merkle proofs, claim nullifiers and double-claim rejection.
- Principal claim requires receipt tokens to the bank.
- Early-withdrawal penalty and net payout.
- Insufficient interest/principal pool rejects the action/claim.
- Reorg unconfirm restores entitlement state.
- Non-transferable receipt transfer rejection.
- Activation gate before/after height.
- L0 still rejects deposit token creation and action blocks.
- `helper/check-layer-deps.sh` passes.
- Full `mvn verify` passes.

Acceptance:

- A customer can open, accrue, claim interest, compound, withdraw early and
  redeem at maturity on `L1-order`.
- No L0 code path, allow-set, schema or deployment behaviour changes.
- The bank’s on-chain outstanding principal, pool balances and ledger reconcile.
- Legal/regulatory sign-off is recorded before activation.

---

## 10. Risks and open questions

| Risk | Mitigation |
|---|---|
| Deposit receipt treated as a security/negotiable instrument | Non-transferable v1; legal sign-off |
| Bank fails to fund interest/principal | Pool required for action; claims fail closed; reserve attestation |
| Double payment after reorg | Existing entitlement/claim nullifier and unconfirm path |
| Rounding drains pool | Floor per holder; pool must cover entitlement total; dust disclosed |
| Tier/schedule ambiguity | Strict canonical encoding; immutable product terms |
| Floating-rate manipulation | Bank-signed rate authority; no external oracle in v1 |
| Partial withdrawal complexity | Not in v1; full withdrawal only |
| Tax withholding | Gross on-chain; bank withholds off-chain unless a tax action is added |
| Maturity date/timezone | Bank terms define dates; chain uses epoch/chainlength |
| Transfer restrictions | `asset.deposit.transferable=false`; transfer policy rejects non-bank transfers |

Open questions:

1. Is the token a bank record only, or a redeemable bearer instrument?
2. Which jurisdiction and deposit-protection scheme apply?
3. Is interest paid in HKD-X, BIG, or capitalized deposit units?
4. Who signs rates, and what is the fallback if the bank stops signing?
5. Are early withdrawals allowed, and what is the penalty formula?
6. Is partial withdrawal required at launch?
7. Does the bank want a secondary market for term deposits? If yes, that is a
   separate transferable-instrument product and legal analysis.
8. What is the reserve/attestation cadence?
9. How are withholding tax and reporting handled?
10. Does the product need a successor on rollover, or is rollover off-chain?

---

## 11. Recommendation

Ship **v1 as a non-transferable term-deposit receipt token on `L1-order`** with:

- fixed bullet and fixed periodic cash interest;
- step-up and tiered rates;
- compounding in deposit units;
- full maturity and early withdrawal;
- reuse of the typed action/claim engine.

Defer floating rates, partial withdrawals, transferable deposit receipts and
automatic rollover until the legal model and operational controls are proven.
Do not touch L0.
