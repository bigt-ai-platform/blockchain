# Tokenized Bonds — Design & Implementation Plan

Status: **Draft — design; first typed-block implementation exists.**
Implementation: see [`plan/l1-order-securities.md`](l1-order-securities.md) for the
shipped on-chain models, handlers, tables, APIs and tests.
Scope: native bond tokens on a bigtangle L1 chain, plus the full bond-action
surface: fixed/floating/zero-coupon/step-up/PIK/inflation-linked coupons,
accrued interest, amortization, sinking funds, maturity and partial redemption,
issuer calls, holder puts, tender/buyback/exchange offers, conversion and
exchangeability, covenant breaches, default/forbearance, consent
solicitations/voting and restructuring.

Companion documents:

- [`plan/stock-equity-token.md`](stock-equity-token.md) — the parallel equity
  plan; this document reuses its `AssetPolicy`, snapshot/entitlement engine,
  `CONTRACT_EVENT` executor pattern, order-book rules, store layout and API
  conventions. Read §4–§11 there first.
- [`plan/l1-order-securities.md`](l1-order-securities.md) — how to land both
  plans on `L1-order`, including the contract-table/store-domain gap, handler
  composition and activation sequence.
- [`plan/stablecoin-policy.md`](stablecoin-policy.md) — the existing
  `BLOCKTYPE_STABLECOIN_POLICY` / `checkPreConfirm` model that becomes
  `AssetPolicy`.
- [`plan/hkd.md`](hkd.md) — native HKD / HKD-X settlement asset.
- [`layers.md`](../layers.md) — chain catalogue, finality and bridge limits.
- [`docs/technical.md`](../docs/technical.md) — confirmation, chainlength,
  finality and reorg behaviour.

---

## 1. Executive summary

Add a **tokenized debt asset class** to bigtangle:

1. A bond token is a normal native token (`TokenType.token`) with an
   `asset.class=bond` profile in `TokenKeyValues`. The `Token` wire format does
   **not** change. No new persisted `TokenType` ordinal is needed in v1.
2. A **bond contract** (`TokenType.contract`, classname
   `net.bigtangle.server.service.BondContract`) holds the indenture
   configuration, coupon/principal reserves, trustee/registrar authority and
   bond-action state. It uses the existing `BLOCKTYPE_CONTRACT_EVENT` /
   `ContractExecutor` machinery, so no new `BlockType` is required for bond
   actions.
3. Compliance uses the generalized `AssetPolicy` from the equity plan:
   allowlist/denylist, freeze, pause, lock-up, trading halt and
   trustee/issuer authority.
4. Trading uses the existing `L1-order` order book against HKD-X, BIG or
   another settlement token. Bonds add accrued-interest handling, clean/dirty
   price display, yield display, lot/tick/price bands and coupon-period halts.
5. Bond actions are deterministic state-machine events:
   - **v1:** fixed-rate coupon payments, accrued-interest settlement, maturity
     redemption, amortization and holder claims.
   - **v2:** calls/puts, sinking funds, zero-coupon, step-up, floating-rate
     resets, PIK, inflation-linked principal, convertible/exchangeable bonds,
     tender/exchange offers, covenant/default/restructuring and bondholder
     voting.
6. The snapshot/entitlement engine from the equity plan is reused, with one
   important difference: **entitlement weight is principal outstanding, not
   share count**. That is required for amortizing bonds, sinking funds and
   bondholder votes.

Recommended chain: **`L1-order` first**, same as equity, because it already has
token creation, the order book and HKD-X. Keep the bond engine pluggable so it
can move to a dedicated `l1-stock-server` / `l1-bond-server` later.

Do **not** ship anything here before securities counsel, the trustee and the
paying agent sign off on the legal model (see §3).

### 1.1 Key differences from the equity plan

| Dimension | Equity (`stock-equity-token.md`) | Bond (this plan) |
|---|---|---|
| Legal claim | Ownership / residual | Contractual debt / creditor |
| Entitlement weight | Shares | Principal outstanding (`units * face * factor`) |
| Periodic distribution | Dividend (discretionary) | Coupon (contractual, scheduled) |
| Supply changes | Issuance, splits, buybacks | Issuance, amortization, redemption, PIK |
| Trading price | Currency per share | Clean/dirty price, accrued interest, yield |
| Typical actions | Splits, stock dividends, rights, mergers | Coupons, amortization, sinking funds, calls/puts, conversion, default/restructuring |
| Voting | Shares / shareholder meeting | Principal / bondholder consent |
| Key authority | Issuer/registrar | Issuer + trustee + paying agent |

---

## 2. Goals and non-goals

### 2.1 Goals

1. Issue a token that represents a bond series with authoritative metadata
   (issuer, ISIN/CUSIP, seniority, secured/unsecured, coupon type, maturity,
   day-count convention, trustee, paying agent, governing law).
2. Let holders trade the token on the native order book with atomic DvP,
   including accrued interest.
3. Restrict transfers to eligible holders and support freeze/pause/halt for
   compliance and trustee instructions.
4. Support the full bond lifecycle with deterministic, auditable on-chain
   records and claimable entitlements:
   - coupon record dates and payments;
   - principal amortization and sinking funds;
   - maturity and partial redemption;
   - calls, puts, tenders and exchanges;
   - conversion/exchangeability;
   - consent solicitations and bondholder votes;
   - default, forbearance and restructuring records.
5. Keep principal, coupon, tax and claim accounting reconcilable to the
   trustee/paying agent and bank records.
6. Survive reorgs, restarts and partial failures without double-paying,
   over-redeeming or losing entitlements.
7. Avoid a `Token` serialization hard fork and reuse the equity plan's
   infrastructure.

### 2.2 Non-goals for v1

- A full bond trading venue with RFQ, dealer inventory, repo, securities
  lending or margin.
- Short selling, leverage or derivatives on bonds.
- A trustless floating-rate oracle or inflation-index oracle. v1 is fixed-rate;
  floating/inflation-linked are v2 with signed rate/index feeds and fallbacks.
- A trustless credit-default model or credit rating on chain. Ratings and
  credit analysis stay off-chain.
- Replacing the indenture/trust deed or the trustee's legal role with code.
- Cross-chain settlement. There is no L1↔L1 bridge today; the bond and its
  settlement cash must be on the same chain.
- Fiat settlement automation. Fiat legs remain off-chain and
  reconciliation-gated.
- A general-purpose smart-contract VM. The bond executor is a deterministic
  domain engine.

---

## 3. What a tokenized bond legally means

This is the most important decision and it is not a code decision.

### 3.1 Three possible legal models

| Model | What the token is | Who is the legal creditor | Chain role |
|---|---|---|---|
| **A. Direct registered holder** | Token holder is the registered bondholder | Token holder (if law recognises the chain register) | Chain is the register |
| **B. Beneficial owner via custodian/clearing system** | Token is a beneficial-interest claim on bonds held by a custodian/clearing system | Custodian/ nominee, or holder beneficially | Chain is a settlement/record layer; the register/clearing system is canonical |
| **C. Synthetic exposure** | Token tracks bond returns, not a debt claim | Issuer/counterparty | Not a bond; derivatives/securities rules apply |

**Recommendation:** start with **B** unless counsel confirms A is legally
possible in the target jurisdiction. Model C must not be marketed as a bond.

### 3.2 Required legal/operational decisions before code

- Issuer entity, jurisdiction, governing law and insolvency ranking.
- Whether the bonds are newly issued or existing bonds tokenized.
- Indenture/trust deed, fiscal agent, trustee, paying agent, registrar and
  clearing/settlement arrangements.
- Offering exemptions/licences and investor eligibility (institutional,
  accredited, QIB, professional investor, etc.).
- Whether the chain register is authoritative or a mirror of the trustee/
  clearing register.
- Coupon record dates, ex-coupon dates, business-day conventions and notice
  periods for calls/puts.
- Tax withholding, gross-up, accrual/tax reporting and investor tax status.
- Collective action clauses, quorum/threshold for waivers, acceleration,
  restructuring and debt-to-equity conversion.
- Custody/insolvency treatment of coupon/principal reserves.
- Sanctions/AML/KYC and data residency.
- Privacy: whether the bondholder register is public, permissioned or committed
  with hashed addresses.

**Do not describe the token as a "bond" in user-facing copy until the legal
model and licence are settled.** "Tokenized debt", "tokenized note" or
"beneficial-interest token" are safer working terms.

### 3.3 On-chain vs off-chain register

If the trustee/clearing system remains canonical:

- The chain records **settlement** and **entitlement commitments**.
- The trustee/paying agent supplies or confirms the record-date holder list; the
  chain verifies the commitment against as-of balances where possible.
- Coupons/principal can still be paid on-chain, but the legal entitlement is
  determined by the indenture and the trustee's register.

If the chain is canonical, the snapshot/entitlement engine becomes the legal
record and needs independent audit, a dispute process, key ceremony and
regulator acceptance.

---

## 4. Current code facts that constrain the design

The facts are the same as the equity plan (`stock-equity-token.md` §4). The
bond-specific consequences are:

- `Token` is binary-serialized; use `TokenKeyValues` for the bond profile, not
  new `Token` fields.
- `checkFullTokenSolidity` enforces `Token.amount == issuance outputs`, not
  authorized/outstanding principal. Bond issuance needs an explicit principal
  cap and outstanding-principal check.
- The token model is UTXO-based. A bond cannot mutate holder UTXOs. Therefore:
  - amortization should use a **principal factor** (each token represents a
    declining principal amount), or a conversion to a new token;
  - calls/puts/redemptions require holders to surrender/burn units and claim
    cash;
  - coupon payments require a snapshot + claim/airdrop.
- `getOpenAllOutputs(tokenid)` returns confirmed, unspent outputs; there is no
  historical "as of chainlength" query. The equity plan's snapshot extension
  (`createdchainlength` / `spentchainlength`) is required for bond coupons too.
- `OrderOpenInfo` uses `long` for price/value. Bond prices need a defined scale
  (currency per unit, or basis points of par) and accrued-interest handling.
- `ServiceBaseOrder.generateOrderMatching` is two-leg (offer token vs target
  token). There is no third "accrued interest" leg. v1 must trade a **dirty
  (all-in) price** or halt around coupon dates.
- `BLOCKTYPE_CONTRACT_EVENT` + `ContractExecutor` is the right engine for bond
  actions; it already supports deterministic state, checkpoints and payout
  transactions (prediction market).
- The stablecoin policy `checkPreConfirm` pattern is the right enforcement
  point for bond transfer/order/payout restrictions.
- `notify-worker` only reports `FINALIZED`; external coupon/principal payouts
  and trustee actions wait for finality.
- There is no L1↔L1 bridge; a bond and its settlement cash must be on one chain.

---

## 5. Architecture decision

### 5.1 Options

| Option | Where the bond lives | Pros | Cons |
|---|---|---|---|
| **A. `L1-order`** (recommended v1) | Native token + `CONTRACT_EVENT` bond contract on `ordermatch` | Existing order book, HKD-X, token creation, policy pattern; no bridge; fastest path | Adds bond/contract-event surface to the order chain; one chain carries payments + securities; coordinated validator upgrade |
| **B. New `l1-bond-server`** | Dedicated debt chain, chainId `bond` | Isolation from equity/payments; custom params/release cadence | No HKD-X liquidity or bridge; need settlement cash on that chain; another validator set; duplicated order book |
| **C. `L1-evm`** | ERC-20/ERC-3643-style bond contract | Rich Solidity bond logic; standards/tooling | EVM maturity/gas; bond not native to order book; bridge to HKD-X; contract audit/upgrade risk |
| **D. Shared securities chain** | `l1-stock-server` hosting both equity and bonds | One securities venue, shared policy/snapshot engine, shared liquidity | Still no HKD-X unless issued/bridged; one more chain; governance/regulatory scope |

**Recommendation: A for v1, designed as a pluggable module so B/D can happen
later without rewriting the engine.** The equity plan makes the same choice for
the same reasons.

### 5.2 Target architecture (v1 on `L1-order`)

```text
                     L1-order ("ordermatch")
  ┌───────────────────────────────────────────────────────────────┐
  │  bond token (TokenType.token, asset.class=bond)              │
  │      │                                                        │
  │      ├── transfer / order book / DvP (existing UTXO paths)    │
  │      │        ▲                                               │
  │      │        │ AssetPolicy checkPreConfirm                   │
  │      │        │ (allowlist, freeze, halt, lock-up)            │
  │      │                                                        │
  │      ├── bond contract (TokenType.contract)                   │
  │      │      classname=net.bigtangle.server.service.BondContract
  │      │      ├── coupon/principal/action events                │
  │      │      ├── coupon reserve + principal reserve            │
  │      │      ├── trustee/registrar authority                   │
  │      │      ├── snapshot + entitlement Merkle root            │
  │      │      └── claims -> deterministic payout tx             │
  │      │                                                        │
  │      └── HKD-X / BIG settlement (same chain, atomic DvP)      │
  │                                                               │
  │  notify-worker: FINALIZED webhooks to trustee/paying agent    │
  └───────────────────────────────────────────────────────────────┘
```

### 5.3 Activation

Same pattern as equity:

- Add `BLOCKTYPE_CONTRACT_EVENT` / `BLOCKTYPE_CONTRACTEVENT_CANCEL` to
  `OrderMatchL1Params` / `OrderMatchL1TestParams`.
- Register the bond executor and handlers.
- Height-gate activation (`bond.active`, testnet height, production height).
- Reject bond issuance/contracts before the activation height so a partially
  upgraded network cannot accept a bond token.
- Run a coordinated validator upgrade.

If a dedicated chain is chosen, copy the equity plan's `StockL1Params` pattern
to `BondL1Params` (chainId `bond`) and reuse the same executor. Issue or bridge
settlement cash on that chain; do not assume HKD-X exists there.

---

## 6. Asset model

### 6.1 Bond profile in `TokenKeyValues`

Keep `TokenType.token` and `tokentype` unchanged. Put the profile in key-values:

```text
asset.class                 = "bond"
asset.schema                = "1"
asset.issuer                = "<legal entity id>"
asset.issuerName            = "<display name>"
asset.jurisdiction          = "HK" | "US" | ...
asset.governingLaw          = "HK" | "NY" | "EN"
asset.isin                  = "HK0000000000"          (optional but recommended)
asset.cusip                 = "000000000"             (optional)
asset.series                = "2026-A"
asset.seniority             = "senior-secured" | "senior-unsecured" | "subordinated" | ...
asset.secured               = "true" | "false"
asset.guarantor             = "<entity id>" | ""
asset.currency              = "HKD"
asset.faceValue             = "1000"                  (per whole bond unit)
asset.denomination          = "1000"                  (minimum tradable principal)
asset.authorizedPrincipal   = "1000000000"            (maximum principal amount)
asset.issuePrice            = "1000"                  (issue price; for zero-coupon use the discount price)
asset.decimals              = "2"
asset.issueChainlength      = "<chainlength or date>"
asset.maturityChainlength   = "<chainlength or date>"
asset.couponType            = "fixed" | "zero" | "step-up" | "floating" | "PIK" | "inflation"
asset.couponRateBps         = "500"                   (5.00%)
asset.couponFrequency       = "2"                     (per year)
asset.dayCount              = "ACT/ACT" | "30/360" | "ACT/365" | "ACT/360"
asset.businessDayConvention = "following" | "modified-following" | "preceding" | "modified-preceding"
asset.firstCouponDate       = "<UTC date>"
asset.couponDates           = "<comma-separated UTC dates or encoded schedule>"
asset.initialPrincipalFactor = "1.0"                   (pool factor at issuance; 1.0 = 100% outstanding)
asset.amortizationSchedule  = "<encoded schedule>"     (optional)
asset.sinkingFundSchedule   = "<encoded schedule>"     (optional)
asset.callSchedule          = "<encoded schedule>"     (optional)
asset.putSchedule           = "<encoded schedule>"     (optional)
asset.convertible           = "false"
asset.conversionRatio       = "0"                     (shares per bond unit)
asset.conversionPrice       = "0"
asset.exchangeable          = "false"
asset.underlyingTokenId     = ""                      (for exchangeables)
asset.trustee               = "<trustee id/address>"
asset.payingAgent           = "<paying-agent id/address>"
asset.registrar             = "<registrar id>"
asset.covenantsHash         = "<hash of covenant schedule>"
asset.legalDocHash          = "<hash of indenture/trust deed>"
asset.transferRestricted    = "true"
asset.allowlistDomain       = "<regulated domain token>" | ""
asset.taxWithholdingBps     = "0"
asset.rating                = "<off-chain rating, informational>"
asset.listedVenue           = "ordermatch"
asset.lotSize               = "1"                     (base units)
asset.tickSize              = "1"                     (price base units)
asset.priceScale            = "2"                     (display scaling; see §9)
asset.shortSaleAllowed      = "false"
asset.marginAllowed         = "false"
asset.successorOf           = "<tokenid>" | ""
asset.predecessorOf         = "<tokenid>" | ""
asset.actionSeq             = "0"
```

Rules:

- `asset.class=bond` is required for every bond token.
- `asset.decimals` is authoritative; reject a mismatch with `Token.decimals`.
- One whole token unit represents one bond with `asset.faceValue` principal;
  `asset.decimals` allows fractions of a bond. State this explicitly in the
  token metadata and client display so a "unit" is never confused with one
  currency unit.
- `asset.faceValue` and `asset.denomination` are in the bond currency's base
  units (with `decimals` for fractions); be explicit and validate against the
  settlement token.
- `asset.initialPrincipalFactor` is the pool factor at issuance. The **current**
  factor is authoritative in the bond contract state (`BondState` /
  `bond_principal`) and is updated by principal actions. Do **not** reissue the
  bond token just to change the factor; a reissuance mints units and would
  change supply.
- The current factor must never increase except for an explicit PIK or
  accretion action that says so.
- `asset.couponType` drives the coupon engine. v1 supports `fixed` and `zero`;
  other types are v2.
- `asset.maturityChainlength` (or date) is mandatory. A bond without a maturity
  is not a bond.
- `asset.trustee`/`asset.payingAgent` are required for a regulated bond; if the
  chain is canonical, they are at least co-signers/attesters.
- `asset.transferRestricted=true` must have a non-empty allowlist or
  `AssetPolicy`; otherwise reject.

### 6.2 Token and contract roles

| Object | Type | Purpose |
|---|---|---|
| **Bond token** | `TokenType.token`, `asset.class=bond` | The tradable debt units |
| **Bond contract** | `TokenType.contract`, `classname=...BondContract` | Indenture config, coupon/principal reserves, action state, claims, trustee authority |
| **Equity token** (optional) | `TokenType.token`, `asset.class=equity` | Conversion target for convertible bonds |
| **Underlying token** (optional) | any | Exchangeable bond underlying, held in custody |
| **Settlement cash** | HKD-X (`asset.class=stablecoin`) or BIG | Coupons, principal and atomic DvP |

`BondContract` key-values:

```text
classname                   = "net.bigtangle.server.service.BondContract"
bondTokenid                 = "<bond token id>"
issuerAuthority             = "<comma-separated pubkeys or multi-sign address set>"
issuerThreshold             = "M"
trusteeAuthority            = "<comma-separated pubkeys or multi-sign address set>"
trusteeThreshold            = "M"
settlementTokenid           = "<HKD-X token id or BIG>"
couponReserveAddress        = "<address holding coupon cash>"
principalReserveAddress     = "<address holding principal cash>"
registrar                   = "<registrar id>"
recordDateMode              = "at-declaration" | "scheduled"
claimWindowChainlength      = "<number of reward chainlengths>"
actionFeeTokenid            = "<BIG or token id>"
actionFeeAmount             = "<small fee to create an action event>"
legalDocHash                = "<hash>"
```

### 6.3 Issuance and principal

- Initial issuance is a normal `BLOCKTYPE_TOKEN_CREATION` (`tokenindex=0`) with
  outputs to the initial holders/clearing account.
- Further issuance (tap/new series tranche) is a reissuance authorized by the
  previous token's permissioned addresses and `signnumber`, subject to the
  indenture's authorized principal.
- Add a `BondIssuanceHandler` / pre-confirm check that:
  1. validates the `asset.class=bond` profile;
  2. computes `outstandingPrincipal = issuedPrincipal - redeemedPrincipal -
     amortizedPrincipal` (or `issuedPrincipal * principalFactor`);
  3. enforces `outstandingPrincipal + newPrincipal <= asset.authorizedPrincipal`
     (the indenture cap);
  4. enforces `tokenstop=false` while issuance is allowed;
  5. rejects issuance to non-eligible addresses;
  6. records issuance amount, reference and legal-doc hash.
- Do not use `Token.amount` as total outstanding. It is the amount of that
  issuance.
- A reissuance that changes the coupon schedule, maturity or seniority is a
  **new series** (new tokenid), not a metadata edit. Keep old and new series
  distinct.

### 6.4 Principal factor vs unit burn

A bond's principal can decline through amortization, sinking funds, calls or
redemptions. There are two representations:

| Approach | How | Pros | Cons |
|---|---|---|---|
| **Principal factor** (recommended) | Token supply stays constant; `principalFactor` declines; each unit represents less principal | No forced holder action; simple; matches pool-factor conventions | Every calculation must use the factor; price/UI must display factor |
| **Unit burn/conversion** | Holders surrender units and receive cash/new units | Explicit; clean supply count | Requires holder action; stuck units; more complex claims |
| **New series** | Create a new token for the remaining principal | Clean legal/tax treatment | Migration overhead; two tokens in the market |

**Recommendation:** use **principal factor** for scheduled amortization and
pro-rata sinking funds; use **unit redemption/claims** for calls, puts, maturity
and partial redemptions where specific bonds are selected; use a **new series**
for a legal restructuring that changes terms.

At `principalFactor=0`, the token represents no principal; freeze transfers,
delist the pair and archive the token.

### 6.5 Decimals, denomination and lots

Define `D = 10^asset.decimals` and `balanceBonds = balanceBaseUnits / D`.
`faceValue` is principal per **whole bond**, so every formula must divide the
token's base units by `D` before multiplying by `faceValue`. Implementations
must never treat a token base unit as one whole bond when `decimals > 0`.

- `asset.decimals` defines fractional bond units. Many bonds trade in
  denominations; set `asset.denomination` and `asset.lotSize`.
- Coupon/principal math uses `balanceBonds * faceValue * principalFactor`.
- Rounding is deterministic:
  - `gross = floor(balanceBaseUnits * faceValue * rate * periodFactor /
    (D * denominator))`;
  - remainder stays in the reserve or is handled per the indenture;
  - never round up, never create fractional currency units.
- If the bond requires whole-unit denomination, reject orders/claims that are
  not multiples of `lotSize`.

---

## 7. Bond math

Bond math must be deterministic, documented and testable across leap years,
end-of-month dates and business-day conventions.

### 7.1 Day-count conventions

Implement a `DayCountConvention` enum with exact integer/rational arithmetic:

| Convention | Day count | Typical use |
|---|---|---|
| `ACT/ACT` (ICMA) | actual days accrued / actual days in coupon period | Most fixed-rate bonds |
| `ACT/365` | actual days / 365 | Some floating/sterling bonds |
| `ACT/360` | actual days / 360 | Money-market-style |
| `30/360` | 360*(y2-y1) + 30*(m2-m1) + (d2-d1), with end-of-month rules | US corporates, some agencies |

Rules:

- Use UTC dates for coupon periods; do not rely on block timestamps for the
  coupon fraction.
- Business-day convention adjusts **payment dates**, not accrual math; define
  whether the adjustment is following/modified-following/preceding.
- End-of-month: a bond issued on the 31st pays on the last day of the month;
  define the rule in the profile.
- Leap years: `ACT/ACT` uses actual days in the coupon period; test Feb 29.
- Store the convention and schedule in the profile; do not hardcode.

### 7.2 Coupon formula

For a fixed-rate bond with annual coupon rate `c` and frequency `f`:

```text
D = 10^decimals
balanceBonds = balanceBaseUnits / D
periodFactor = dayCount(lastCouponDate, nextCouponDate, convention)
grossCouponPerWholeBond = faceValue * c * periodFactor
gross_h = floor(balanceBonds * grossCouponPerWholeBond)
```

For a regular full period under `ACT/ACT`, `periodFactor = 1/f`, so a 5%
semiannual bond pays 2.5% of face per period.

With withholding:

```text
tax_h = floor(gross_h * withholdingBps / 10000)
net_h = gross_h - tax_h
sum(net_h) + sum(tax_h) + unclaimed + expired = fundedCouponPool
```

The coupon action declares:

```text
periodStart, periodEnd, paymentDate
couponRateBps (or a step-up schedule entry)
dayCount, businessDayConvention
grossPool, netPool, taxPool
recordChainlength, payChainlength
```

The contract verifies the schedule and the pool, then snapshots at
`recordChainlength` and builds entitlements.

### 7.3 Accrued interest

Accrued interest is compensation to the seller for the portion of the coupon
period held before settlement:

```text
accruedPerWholeBond = faceValue * c * dayCount(lastCouponDate, settlementDate, convention)
dirtyPricePerWholeBond = cleanPricePerWholeBond + accruedPerWholeBond
accruedPerBaseUnit = accruedPerWholeBond / 10^decimals
```

For a bond quoted at 98.00 (clean, % of par), 5% coupon, 90/180 days accrued:

```text
accrued = 100 * 5% * 90/180 = 1.25
dirty = 98.00 + 1.25 = 99.25
```

Trading rules:

- **v1:** the order-book price is the **dirty (all-in) price** in settlement
  currency per whole bond. The UI/API shows clean price + accrued + yield.
  This keeps atomic two-leg DvP without a third accrued leg.
- **v2:** support a clean-price order with an accrued true-up at settlement,
  if the matching engine and settlement transaction can carry it. Do not
  pretend the current two-leg engine already does this.
- Halt trading around the record date/ex-date if the dirty-price convention
  would create ambiguity. The policy must be consensus-enforced.
- For coupon claims, the holder of record receives the full coupon; the buyer
  compensates the seller through the dirty price. This is the standard
  economic treatment.

### 7.4 Zero-coupon bonds

- No periodic coupon. Issue at a discount; redeem at face at maturity.
- On-chain v1: a single maturity redemption of `faceValue *
  principalFactor`; no coupon pool.
- Accretion is a tax/accounting concept; if needed, emit annual
  `ACCRETION_REPORT` events off-chain or as `USERDATA` hashes. Do not mint
  tokens for accretion unless the indenture says so.
- If the bond is amortizing, use the principal factor.

### 7.5 Step-up / step-down coupons

- The profile contains a coupon schedule:
  `[{fromDate, rateBps}, ...]`.
- Each coupon action selects the rate effective for the period and verifies it
  against the schedule.
- A rate change is not a new token; it is part of the indenture.
- If the schedule can change by issuer election, require a `COUPON_RESET` action
  with issuer/trustee signatures and a notice period.

### 7.6 Floating-rate coupons

- `couponRate = referenceRate + spread`, floored/capped per the indenture.
- Reference rate (SOFR/HIBOR/SONIA/etc.) cannot be trustlessly read on-chain in
  v1. Options:
  - issuer/trustee signs a `RATE_RESET` event with the observed rate and source;
  - a permissioned oracle signs it;
  - fallback: last known rate, or a fallback rate defined in the indenture.
- Add a dispute window and a trustee override; record the source hash.
- Do not claim the rate is trustless. The legal indenture defines the rate and
  the calculation agent; the chain records the result.

### 7.7 PIK (payment-in-kind)

- Coupon is paid by issuing additional bonds instead of cash.
- At each PIK date, compute the coupon, then mint new bond units to holders
  pro-rata at the indenture's PIK price.
- Increase `outstandingPrincipal` and supply; update `principalFactor` or mint
  new units consistently (choose one and document it).
- Cap PIK periods per the indenture; a PIK action requires issuer/trustee
  signatures and a reserve/supply check.
- PIK is v2; it changes supply and needs careful tax/accounting disclosure.

### 7.8 Inflation-linked bonds

- Principal and/or coupon adjusted by an inflation index ratio.
- The index cannot be trustlessly read on-chain in v1.
- v2: signed index events from a permissioned source, with a base index, a
  publication lag, a deflation floor and a dispute/fallback process.
- Do not implement without a legal/calculation-agent agreement.

### 7.9 Amortization

An amortization schedule defines dates and principal repayment percentages:

```text
[{date, principalPercentBps}, ...]
```

At each date:

```text
newFactor = oldFactor * (1 - principalPercentBps / 10000)
principalPaid_h = balanceBonds * faceValue * (oldFactor - newFactor)
```

- The token supply does not change; each unit represents less principal.
- Coupons after the date use `newFactor`.
- The principal pool must be funded before the action; holders claim pro-rata.
- The action is deterministic and does not require holder-specific selection.
- If the indenture requires actual unit cancellation, use a conversion to a new
  token/series instead.

### 7.10 Sinking fund

A sinking fund redeems a scheduled principal amount before maturity. Two modes:

| Mode | How | On-chain mechanism |
|---|---|---|
| **Pro-rata factor** | All holders participate proportionally | Same as amortization: reduce `principalFactor`; pay pro-rata claims |
| **Lottery/selection** | Specific bonds are selected and redeemed at par | Commit a selection root (address/outpoint list) using deterministic beacon randomness; selected holders claim; burn/freeze units; remaining bonds continue |

For lottery mode:

- Use a verifiable random seed derived from a future beacon hash + action ID, so
  neither issuer nor holders can grind the selection.
- Publish the selected list/root and a proof; selected holders claim
  principal + accrued.
- Unclaimed selected bonds remain claimable; non-selected bonds continue.
- Do not let the issuer choose winners after seeing the seed.

### 7.11 Call / put / make-whole

**Issuer call:**

- Terms: call date(s), call price (often par + premium), notice period,
  full/partial, make-whole spread.
- Action: `CALL_NOTICE` with issuer/trustee signatures, call date, price,
  principal amount, selection mode.
- Full call: freeze new transfers at the call date, holders claim
  `callPrice * principalFactor + accrued`, burn/freeze units, delist.
- Partial call: select bonds pro-rata or by lottery; selected holders claim;
  remaining continue with the same factor.
- Make-whole: the call price is the NPV of remaining coupons at a defined
  discount rate. If the calculation is off-chain, the issuer/trustee commits a
  calculation hash and a fixed amount; the contract verifies the amount and
  pool, not the NPV. Do not claim trustless make-whole math.

**Holder put:**

- Terms: put date(s), put price, notice window, minimum/maximum.
- Holder submits `PUT_NOTICE` + claim; surrender units; receive
  `putPrice * principalFactor + accrued`.
- If oversubscribed, pro-rate per the indenture.

### 7.12 Conversion / exchangeability

**Convertible bond:**

- Conversion ratio: shares per bond unit, or `faceValue / conversionPrice`.
- Holder elects conversion during the conversion window.
- Burn bond units; deliver shares from treasury or a new issuance (equity
  plan's successor/treasury mechanics).
- Anti-dilution: adjust the conversion ratio for splits, stock dividends and
  rights per the indenture. The equity plan's corporate actions must publish
  adjustment factors; the bond contract applies them deterministically.
- If the shares are on another chain, use a custodian/escrow; not atomic.

**Exchangeable bond:**

- Converts into shares of a third party held in custody.
- The bond contract must verify the underlying custody and the delivery
  instructions; on-chain delivery only if the underlying token is on the same
  chain.
- Legal/beneficial ownership of the underlying is a trustee/custodian matter.

### 7.13 Tender / exchange offers

- **Tender:** issuer offers to buy bonds at a price; holders tender; pro-rata if
  oversubscribed; issuer funds escrow.
- **Exchange offer:** holders exchange old bonds for new bonds/equity/cash;
  old bonds are cancelled, new securities issued.
- Both need a tender/exchange window, a clearing price, pro-rata allocation and
  a settlement report.
- Use a contract escrow for pro-rata; the order book is price-time and cannot
  do pro-rata allocation.

### 7.14 Default, forbearance and restructuring

These are legal processes, not just token events. The chain records and
executes the outcome.

| Event | Meaning | On-chain action |
|---|---|---|
| `PAYMENT_DEFAULT` | Missed coupon/principal | Trustee/issuer declares; freeze or continue per indenture; start cure period |
| `CURE` | Default cured | Clear default; resume payments |
| `ACCELERATION` | Principal becomes due | Declare acceleration; holders claim; may require vote |
| `FORBEARANCE` | Holders waive default temporarily | Vote/consent; record waiver period |
| `CONSENT_SOLICITATION` | Request to amend terms | Snapshot + weighted vote; record result |
| `COVENANT_BREACH` | Breach of a covenant | Trustee notice; may trigger put/default |
| `RESTRUCTURING` | Haircut, extension, rate change, principal reduction | Bondholder vote/consent; cancel old series, issue new series or amend factor |
| `DEBT_TO_EQUITY` | Swap debt for shares | Conversion at agreed ratio; burn bonds, issue equity |
| `SUBSTITUTION` | Replace issuer/guarantor | Trustee/issuer action; update profile/guarantor; legal docs |
| `GUARANTEE_RELEASE` | Release guarantee/security | Trustee action; update profile; legal docs |

Rules:

- Collective action clauses define quorum/thresholds; the chain enforces the
  declared threshold against the snapshot.
- A restructuring that changes terms should create a **new series** rather than
  mutating the old token's economic terms. The old series is frozen/cancelled;
  holders convert/claim the new series.
- The chain does not determine whether a default legally occurred; the trustee
  does. The chain records the trustee's signed determination and executes the
  mechanical consequences.
- External legal notices and forbearance agreements remain off-chain.

### 7.15 Bondholder voting / consent

- Snapshot weight = **principal outstanding**:
  `weight_h = balanceBonds * faceValue * principalFactor`.
- Proposal types: waiver, amendment, acceleration, restructuring, trustee
  removal, etc.
- Quorum and approval thresholds come from the indenture; store them in the
  proposal and enforce them.
- Votes are signed by holders; record choice, weight and nullifier.
- The result is binding only if the legal process says so; the chain records it
  and the trustee executes.
- Protect against vote buying/empty voting? Off-chain legal/regulatory issue.

### 7.16 Tax withholding and gross-up

- Coupon actions declare `grossPool`, `withholdingBps`/investor-specific
  withholding, `netPool`, `taxPool`.
- The contract enforces `gross = net + tax` and pays the tax pool to the tax
  authority/account.
- Gross-up (issuer pays additional amount so holder receives gross) is a
  separate `GROSS_UP` action or part of the coupon terms; model it explicitly.
- Accrued interest and capital gains tax are off-chain; record totals/hashes
  only.
- Do not put investor tax IDs/PII on chain.

---

## 8. Compliance and transfer restrictions

Use the equity plan's generalized `AssetPolicy` (`stock-equity-token.md` §7).
Bond-specific additions:

- **Holder eligibility:** institutional/qualified/professional investor,
  accreditation, jurisdiction, sanctions. The actual proof stays off-chain; the
  chain stores allowlist membership/hashed attributes.
- **Trustee/registrar authority:** the trustee may need to freeze transfers,
  declare default, or instruct a redemption. Model as a separate M-of-N role,
  not the issuer admin key.
- **Paying agent:** may need to co-sign coupon/principal actions and fund
  reserves.
- **Transfer restrictions:** Reg S/Reg D, lock-ups, minimum denomination,
  holding-period rules.
- **Covenant/notice:** trading halt around consent solicitations or default
  notices if required by the indenture.
- **Privacy:** hashed addresses/Merkle roots; no PII or tax IDs on chain.

Enforcement points are the same table as equity §7.2: transfer, issuance,
order open/cancel/matching/payout, cross-tangle (bonds are not bridgeable),
corporate-action claims and conversions. A policy that only checks direct
transfers is bypassable.

### 8.1 Roles and key ceremony

- Separate roles: issuer admin, trustee, paying agent, registrar, pauser,
  blocklister, coupon/principal signer, treasury signer.
- M-of-N, HSM/MPC, geographically split, two-person approval.
- Key rotation via a new token index/series; test on testnet.
- The platform does not store issuer/trustee private keys in application config
  for production.
- Trustee override/dispute process must be documented and tested.

---

## 9. Trading

### 9.1 Venue and pairs

- Use `L1-order` `ORDER_OPEN` / `ORDER_CANCEL` and deterministic matching.
- Primary pair: `bond / HKD-X`; secondary `bond / BIG` if approved.
- Both legs on one chain → atomic DvP.
- Fiat settlement is off-chain and T+1/T+2, reconciled by the paying agent.
- No cross-chain bond/cash leg.

### 9.2 Price conventions

- Bond prices are usually quoted as a **clean price in percent of par**;
  settlement is **dirty = clean + accrued**.
- v1 order book price = **dirty price** in settlement currency per bond unit.
  The API/UI derives clean price and accrued.
- Define `asset.priceScale` and `asset.faceValue` so clients can render
  `% of par` consistently. Example: face HKD 1,000, dirty price 992.50,
  clean 980.00, accrued 12.50.
- If the venue requires clean-price orders, add an accrued true-up at
  settlement in v2; do not silently reinterpret the existing two-leg order.

### 9.3 Order rules

| Rule | Enforcement |
|---|---|
| Trading halt | Reject `ORDER_OPEN`; skip matching; cancel/refund per policy |
| Coupon-period halt | Halt around record/ex date if dirty-price ambiguity exists |
| Lot/denomination | `targetValue`/`offerValue` multiple of `lotSize`/`denomination` |
| Tick size | `price` multiple of `tickSize` |
| Price band | Price within band around last trade/reference |
| Max order/account | Caps to prevent fat-finger/manipulation |
| Short sale/margin | Disabled in v1 |
| Issuer/affiliate orders | Flag/disclose; prohibit around buybacks/tenders where required |
| Delisting | Halt, cancel orders, redeem/convert per terms |

`OrderOpenInfo` uses `long`; validate with `BigInteger` before casting and use
`decimals + priceScale` consistently.

### 9.4 Coupon dates, ex-date and record date

- Record date = reward chainlength at which coupon entitlement is fixed.
- Ex-date = the first chainlength/date on which a buyer is not entitled to the
  upcoming coupon; accrued interest compensates the seller.
- v1: halt trading from ex-date through record date if the dirty-price order
  cannot represent the accrued change cleanly. This avoids disputes.
- v2: continuous trading with clean price + accrued true-up.
- Snapshot at record chainlength; coupon claim after pay date; unclaimed
  amounts handled per terms.
- A trade after record date does not change the coupon entitlement; the buyer
  pays accrued in the price.

### 9.5 Market data and analytics

- Display clean price, accrued, dirty price, coupon, yield-to-maturity,
  yield-to-worst, duration, maturity and principal factor.
- Adjust historical prices for splits/amortization/calls where meaningful.
- Publish last trade, best bid/offer, volume; do not publish holder identities.
- Yield/duration are display analytics, not consensus values.

---

## 10. Bond lifecycle and action catalogue

### 10.1 Lifecycle

```text
DRAFT (off-chain)
  -> ISSUED             token + bond contract created, principal funded
  -> ACCRUING           coupon clock running
  -> COUPON_DUE         record date / entitlement
  -> COUPON_PAID        claims paid or batch distribution
  -> AMORTIZING         scheduled principal reduction (repeatable)
  -> CALL_NOTICE        optional issuer call / make-whole
  -> PUT_WINDOW         optional holder put
  -> TENDER/EXCHANGE    optional liability management
  -> MATURITY           final coupon + principal
  -> REDEEMED           all principal paid, token frozen/delisted
  -> DEFAULTED          payment/covenant default, cure/forbearance/acceleration
  -> RESTRUCTURED       new series / amended terms / debt-to-equity
  -> CANCELLED          issuance cancelled before settlement
```

### 10.2 Full action catalogue

Legend: **v1** = first production slice; **v2** = later slice; **out** = not
planned.

| # | Action | Economic effect | On-chain mechanism | Principal/supply change | Holder action | Phase |
|---|---|---|---|---|---|---|
| 1 | **Fixed coupon payment** | Pay coupon per principal | Snapshot + Merkle entitlement + claim/airdrop | No | Claim | v1 |
| 2 | **Accrued-interest true-up** | Buyer pays seller accrued | Dirty price includes accrued; or separate settlement leg | No | Automatic | v1 |
| 3 | **Maturity redemption** | Repay principal + final coupon | Snapshot/claim; burn/freeze units; delist | Yes (to zero) | Claim | v1 |
| 4 | **Partial redemption** | Repay part of principal | Pro-rata factor or selected-unit claim | Yes | Claim | v1/v2 |
| 5 | **Amortization** | Scheduled principal repayment | Reduce `principalFactor`; pro-rata claim | Yes (factor) | Claim | v1 |
| 6 | **Sinking fund (pro-rata)** | Scheduled redemption, all holders | Factor reduction + pro-rata claim | Yes | Claim | v2 |
| 7 | **Sinking fund (lottery)** | Scheduled redemption, selected bonds | Verifiable selection root; selected claims; burn/freeze | Yes | Claim | v2 |
| 8 | **Issuer call (full)** | Redeem all at call price | Call notice; freeze; claim principal + accrued + premium; delist | Yes | Claim | v2 |
| 9 | **Issuer call (partial)** | Redeem some at call price | Pro-rata/lottery selection; selected claims; remaining continue | Yes | Claim | v2 |
| 10 | **Make-whole call** | NPV-based redemption | Issuer/trustee commits calculated amount + hash; claim | Yes | Claim | v2 |
| 11 | **Holder put** | Holder sells back at put price | Put notice; surrender; claim principal + accrued | Yes | Put/claim | v2 |
| 12 | **Tender offer** | Issuer buys bonds at a price | Escrow + tender window; pro-rata if oversubscribed | Yes if cancelled | Tender | v2 |
| 13 | **Buyback** | Issuer buys in the market | Order book bid and/or escrow; cancel/treasury | Yes if cancelled | Sell/tender | v2 |
| 14 | **Exchange offer** | Exchange old bonds for new bonds/equity/cash | Escrow; cancel old; issue new | Yes (series change) | Exchange | v2 |
| 15 | **Convertible conversion** | Bond → equity at conversion ratio | Burn bond; deliver shares from treasury/new issue | Yes (bond retired; equity issued) | Convert | v2 |
| 16 | **Exchangeable conversion** | Bond → third-party shares | Custody/escrow; burn bond; deliver underlying | Yes | Convert | v2 |
| 17 | **Zero-coupon redemption** | Pay face at maturity | Single maturity claim; no periodic coupon | Yes | Claim | v2 |
| 18 | **Step-up/step-down coupon** | Coupon rate changes per schedule | Coupon action selects scheduled rate | No | Claim | v2 |
| 19 | **Floating-rate reset** | Coupon = reference + spread | Signed rate-reset event + fallback/dispute | No | Claim | v2 |
| 20 | **PIK coupon** | Pay coupon in additional bonds | Mint new bonds pro-rata; increase principal | Yes (increase) | Claim | v2 |
| 21 | **Inflation-linked adjustment** | Principal/coupon indexed | Signed index event; adjust factor/coupon | Yes (factor) | Claim | v2 |
| 22 | **Covenant breach notice** | Legal notice, possible put/default | Trustee-signed event; may trigger put window | No | Maybe put | v2 |
| 23 | **Payment default** | Missed coupon/principal | Trustee/issuer event; cure period; freeze/continue | No | Claim after cure | v2 |
| 24 | **Cure** | Default cured | Trustee event; resume payments | No | None | v2 |
| 25 | **Acceleration** | Principal immediately due | Trustee/vote event; claims | Yes (early) | Claim | v2 |
| 26 | **Forbearance/waiver** | Holders waive default | Weighted vote/consent; record period | No | Vote | v2 |
| 27 | **Consent solicitation / bondholder vote** | Amend terms/waive covenants | Snapshot + weighted vote; quorum/threshold | No | Vote | v2 |
| 28 | **Restructuring** | Haircut, extension, rate change | Vote/consent; new series or factor change | Yes | Vote/convert | v2 |
| 29 | **Debt-to-equity swap** | Bonds → shares | Conversion at agreed ratio; burn bonds; issue equity | Yes | Convert | v2 |
| 30 | **Issuer/guarantor substitution** | Replace obligor/guarantee | Trustee action; update profile/guarantor; legal docs | No | None | v2 |
| 31 | **Guarantee/security release** | Release collateral/guarantee | Trustee action; update profile; legal docs | No | None | v2 |
| 32 | **Delisting** | Stop trading | Halt, cancel orders, redeem/convert | Depends | Redeem/convert | v2 |
| 33 | **Tax gross-up** | Issuer pays additional withholding | Coupon action with gross-up terms | No | Claim | v2 |
| 34 | **Extension option** | Extend maturity per issuer/holder option | Signed option notice; update maturity/schedule; holder consent if required | No | Elect/consent | v2 |
| 35 | **Detachable warrant exercise** | Bond unit + warrant → shares/cash | Burn warrant/bond; deliver shares/cash per terms | Yes | Exercise | v2 |
| 36 | **Purchase fund** | Issuer buys bonds in market if price below target | Order-book bid/escrow; cancel/treasury | Yes if cancelled | Sell | v2 |
| 37 | **Defeasance** | Set aside funds/securities to discharge the bond | Trustee-signed defeasance; reserve/escrow; legal docs | No (economic) | None | out |
| 38 | **Repo / securities lending** | Financing/lending | Needs collateral/borrow primitives | No | N/A | out |
| 39 | **Short selling / margin** | Leverage | Needs lending/margin engine | No | N/A | out |
| 40 | **Credit default swap / derivative** | Synthetic credit exposure | Separate product | No | N/A | out |

Notes:

- A **coupon payment** is economically a distribution of interest, but it is
  not a dividend; tax and accounting treatment differ.
- **Amortization** and **pro-rata sinking funds** are similar; keep separate
  action types for reporting.
- **Lottery sinking funds** and **partial calls** need verifiable selection.
- **Restructuring** that changes terms should create a new series; do not
  mutate the old token's coupon/maturity.
- **Conversion** depends on the equity plan's shares being on the same chain or
  in custody.

---

## 11. Mechanics in detail

### 11.1 Coupon payment

1. Declare `COUPON` with period start/end, payment date, rate, day count,
   record chainlength, pool, tax.
2. Verify the coupon schedule and rate; verify the coupon reserve balance.
3. Snapshot principal at `recordChainlength`:
   `weight_h = balanceBonds * faceValue * principalFactor`.
4. Compute `gross_h`, `tax_h`, `net_h`; build Merkle root.
5. Commit root/total/tax to the bond contract state.
6. Holders claim; executor verifies proof/nullifier and pays from the coupon
   reserve.
7. Reconcile: `sum(net) + sum(tax) + unclaimed + expired = fundedPool`.
8. Emit `FINALIZED` webhook after confirmation.

### 11.2 Maturity redemption

1. Declare `MATURITY` with final coupon + principal amounts.
2. Fund the principal/coupon reserve before the pay date.
3. Freeze new transfers at the maturity/record chainlength.
4. Snapshot holders; compute principal + final coupon entitlements.
5. Holders claim; burn/freeze redeemed units.
6. After the claim window, unclaimed amounts remain claimable or are handled
   per the indenture/trust.
7. Delist the pair; mark the token redeemed; archive.
8. Invariant: `redeemedPrincipal + unclaimedPrincipal = outstandingPrincipal`.

### 11.3 Amortization

1. Declare `AMORTIZATION` with date, principal percent, old/new factor,
   principal pool.
2. Verify the schedule, factor math and funding.
3. Snapshot holders; entitlement = principal repaid per unit.
4. Holders claim cash; `principalFactor` decreases for everyone.
5. Future coupons use the new factor.
6. Invariant: `oldFactor - newFactor = principalPercent`; total paid = supply *
   face * deltaFactor.

### 11.4 Sinking fund

- Pro-rata mode: same as amortization; all holders participate.
- Lottery mode:
  1. Declare `SINKING_FUND` with amount, selection mode, selection chainlength.
  2. At the selection chainlength, derive a random seed from the beacon hash +
     action ID; select bonds/units until the target amount is reached.
  3. Commit the selected root; publish proofs.
  4. Selected holders claim principal + accrued; burn/freeze selected units.
  5. Remaining holders continue.
  6. Invariant: selected principal = target; no duplicate selection.

### 11.5 Call / put

- Full call: freeze all transfers, claim principal + accrued + call premium,
  burn/freeze all units, delist.
- Partial call: select pro-rata/lottery; selected holders claim; remaining
  continue with the same factor.
- Put: holder submits notice within the window; surrender units; claim
  principal + accrued; burn.
- Notice periods and record dates are legal terms; the chain enforces the
  declared dates and signatures, not the legal validity.

### 11.6 Conversion

1. Declare `CONVERSION` with conversion ratio/price, window, share source
   (treasury/new issue), and anti-dilution adjustments.
2. Holder submits conversion; bond units are burned into the contract.
3. Contract delivers shares from the equity treasury or triggers an equity
   issuance; cash-in-lieu for fractions if applicable.
4. Update outstanding principal; delist/reduce the bond series.
5. Anti-dilution: apply the equity plan's split/dividend adjustment factor.
6. Invariant: shares delivered ≤ authorized shares; bond principal burned =
   converted principal.

### 11.7 Default / restructuring

- The trustee signs a `DEFAULT`/`ACCELERATION`/`FORBEARANCE` event; the chain
  records status and starts/stops the relevant claim windows.
- A restructuring vote uses principal-weighted snapshot; thresholds from the
  indenture.
- If approved, create a new series with new terms; old series is frozen and
  holders convert/claim. Do not silently rewrite the old token.
- Debt-to-equity uses the conversion mechanics with the agreed ratio.
- External legal notices, standstills and forbearance agreements are off-chain;
  the chain records hashes/references.

### 11.8 Tax

- Coupon action declares gross, withholding, net, tax pool and tax authority.
- If gross-up applies, the issuer funds the additional amount; record it.
- Accrued interest tax and capital gains are off-chain; record totals/hashes.
- No investor tax IDs/PII on chain.

---

## 12. Snapshot, entitlement and claims

Reuse the equity plan's engine (`stock-equity-token.md` §10) with these
changes:

- Snapshot weight = `balanceBonds * faceValue * principalFactor`, not share
  count.
- `equity_snapshot`/`equity_entitlement` should be generalized to
  `security_snapshot`/`security_entitlement` so bonds and equities share one
  table family. If the equity tables are already shipped, add bond tables or a
  `securitytype` column; do not duplicate the engine.
- Coupon entitlements include `gross`, `tax`, `net`, `payoutTokenId`.
- Principal entitlements include `principal`, `accrued`, `premium`,
  `cashInLieu`.
- Claims have a `claimType` (`COUPON`, `PRINCIPAL`, `CALL`, `PUT`, `TENDER`,
  `CONVERSION`, `SINKING_FUND`).
- Nullifier = `hash(actionId, addressHash, claimType)`.
- The coupon/principal reserve address must be checked at commit and at claim.
- Escrowed/open orders: decide whether the order beneficiary or the escrow is
  entitled at record date. Recommendation: the order beneficiary is entitled,
  as in equity; snapshot must include escrowed principal attributed to the
  beneficiary.
- Treasury/contract-held bonds are excluded from entitlements.

The as-of query and Merkle tree are identical to equity §10.1–§10.4. The
`outputs.createdchainlength`/`spentchainlength` extension is required for both.

---

## 13. Conservation invariants

1. **Principal:** `authorizedPrincipal >= issuedPrincipal =
   outstandingPrincipal + redeemedPrincipal + amortizedPrincipal + treasury`.
   `outstandingPrincipal = totalIssuedPrincipal * principalFactor`, where
   `totalIssuedPrincipal = supplyBonds * faceValue` (or the equivalent factor
   schedule).
2. **Coupon:** `sum(net) + sum(tax) + unclaimed + expired = fundedCouponPool`;
   no mint.
3. **Accrued:** `accrued >= 0`; accrued resets at each coupon date; dirty price
   = clean + accrued.
4. **Maturity:** `redeemedPrincipal + unclaimedPrincipal = outstandingPrincipal`
   at maturity.
5. **Amortization:** `oldFactor - newFactor = principalPercent`; total paid =
   `supplyBonds * faceValue * deltaFactor`.
6. **Sinking fund:** selected principal = target; no duplicate selection;
   selected + remaining = outstanding.
7. **Call/put:** called/put principal + remaining = outstanding; cash paid =
   principal * price + accrued + premium.
8. **Conversion:** bond principal burned = converted principal; shares
   delivered ≤ authorized shares; conversion ratio after anti-dilution is
   correct.
9. **Restructuring:** old series principal = new series principal + cash
   consideration + written-off amount (haircut); no value disappears without an
   explicit term.
10. **Claim uniqueness:** `(actionId, addressHash, claimType)` nullifier spent
    at most once.
11. **Order book:** escrowed value conserved; no payout to a blocked address;
    no matching across a halt.

---

## 14. Consensus and implementation mapping

### 14.1 New core models

`bigtangle-core/src/main/java/net/bigtangle/core/`:

- `BondProfile.java` — parse/validate `asset.class=bond` key-values.
- `BondType.java` — fixed/zero/step-up/floating/PIK/inflation (persisted by
  name).
- `BondActionType.java` — coupon, amortization, sinking fund, call, put,
  tender, conversion, default, restructuring, vote, etc.
- `BondAction.java` — typed action payload with canonical JSON.
- `DayCountConvention.java` — ACT/ACT, 30/360, ACT/365, ACT/360.
- `CouponSchedule.java` / `AmortizationSchedule.java` / `CallSchedule.java` —
  typed schedules.
- `BondEntitlement.java` — principal/coupon/tax claim model.

Do not change `Token` serialization. If a new enum is needed, append it.

### 14.2 Server / handlers

`bigtangle-servercore/src/main/java/net/bigtangle/server/bond/` (new):

- `BondIssuanceHandler` — token-creation pre-confirm: profile, authorized
  principal, mint eligibility.
- `BondPolicySupport` / generalized `AssetPolicySupport` — reuse equity.
- `BondTransferHandler` — or extend the generalized `AssetPolicyTransferHandler`
  to cover bonds (one handler per `BLOCKTYPE_TRANSFER`).
- `BondOrderSupport` — lot/tick/price band/halt/accrued display checks.
- `BondConfig.java` — parse the bond contract key-values.
- `BondState.java` — checkpoint state: principal factor, coupon periods,
  actions, entitlements, claims, default status.
- `BondContractExecutor.java` — deterministic bond engine, registered under
  `net.bigtangle.server.service.BondContract`.
- `BondContractRegistrar.java` — `@PostConstruct` registration with
  `ContractExecutorRegistry`.
- `CouponCalculator.java` / `AccruedInterestCalculator.java` — exact math.
- `BondProjectionService.java` — write `security_corporate_action`,
  `security_snapshot`, `security_entitlement`, `security_claim`,
  `bond_coupon`, `bond_principal` rows.
- `BondReconciliationService.java` — principal, coupon, tax and claim
  reconciliation.
- `BondSelectionService.java` — verifiable lottery/pro-rata selection for
  sinking funds/partial calls.

Existing classes to modify:

- `ServiceBaseCheck`:
  - `checkFullTokenSolidity` → call `BondIssuanceHandler` after token checks;
  - `checkFullOrderOpenSolidity` → bond lot/tick/halt checks;
  - `checkFullTransferSolidity` → route through `AssetPolicy` handler;
  - `checkFullContractEventSolidity` → ensure bond events target a valid bond
    contract and are shape-valid.
- `ServiceBaseOrder`:
  - generalize `stablecoinOrderEligible` to `assetOrderEligible`;
  - halt coupon-period pairs;
  - no payout to blocked addresses.
- `TokenCreationHandler.checkPreConfirm` → include bond mint eligibility.
- `StablecoinPolicySupport` / `StablecoinTransferHandler` → generalize to
  `AssetPolicySupport` / `AssetPolicyTransferHandler`.
- `BlockTypeHandlerRegistry` / `ContractExecutorRegistry` → register the bond
  executor.
- `ServiceBaseConfirmation` → confirm/unconfirm bond contract results and
  claims with the same reorg handling as prediction/equity.

### 14.3 Chain params and registration

On `L1-order`:

- `OrderMatchL1Params` / `OrderMatchL1TestParams`: add
  `BLOCKTYPE_CONTRACT_EVENT`, `BLOCKTYPE_CONTRACTEVENT_CANCEL`; keep
  `TOKEN_CREATION`, `ORDER_OPEN`, `ORDER_CANCEL`, `STABLECOIN_POLICY`.
- `Layer1HandlerConfiguration`: register contract event handlers, the
  generalized transfer/issuance handlers and `BondContractRegistrar`.
- `DispatcherController`: add bond endpoints.
- `OrderMatchL1NetworkConfiguration` / test config: `bond.active` and
  activation height.

If a dedicated chain is chosen:

- `BondL1Params` chainId `bond`; include order-book + contract-event + policy
  + UserData.
- Reuse the same executor/handlers.
- Issue or bridge settlement cash before listing.

### 14.4 Store and schema

Generalize the equity tables to a shared security family:

```sql
-- shared
security_corporate_action
security_snapshot
security_entitlement
security_claim

-- bond-specific
bond_coupon (
  actionid, bondtokenid, periodstart, periodend, paymentdate,
  ratebps, daycount, grosspool, netpool, taxpool, status
)
bond_principal (
  actionid, bondtokenid, actiontype, oldfactor, newfactor,
  principalamount, accruedamount, premiumamount, status
)
bond_rate_reset (
  actionid, bondtokenid, effectivedate, reference, spreadbps,
  observedratebps, sourcehash, status
)
bond_selection (
  actionid, selectionmode, seedhash, selectedroot, totalselected, status
)
```

Indexes: `(tokenid, recordchainlength)`, `(actionid, addresshash)`,
`(bondtokenid, paymentdate)`, `(actionid, claimtype)`.

Reorg-safe updates: on unconfirm, reverse `spentchainlength`, claim rows,
selection rows and contract result state atomically.

### 14.5 Wallet and client

`bigtangle-core/src/main/java/net/bigtangle/wallet/Wallet.java` and `../wallet`:

- `createBondToken(...)` — `createToken` with bond key-values.
- `createBondActionTransaction(...)` — `ContractEventInfo` with action JSON +
  fee.
- `claimCouponTransaction(...)`, `redeemPrincipalTransaction(...)`,
  `putBondTransaction(...)`, `convertBondTransaction(...)`,
  `voteBondTransaction(...)`.
- `getBondPortfolio(...)` — balance, principal factor, accrued, coupons,
  claims, calls/puts.

Signing modes: non-custodial, relay, custodial (trustee/paying agent only,
HSM/MPC). Never put issuer/trustee keys in the client.

### 14.6 Notifications

Reuse `notify-worker`:

- `BOND_ACTION_DECLARED`, `BOND_COUPON_DUE`, `BOND_COUPON_PAID`,
  `BOND_PRINCIPAL_PAID`, `BOND_CALL_NOTICE`, `BOND_PUT_WINDOW`,
  `BOND_TENDER_RESULT`, `BOND_CONVERSION`, `BOND_DEFAULT`, `BOND_CURED`,
  `BOND_RESTRUCTURED`, `BOND_REDEEMED`.
- HMAC, at-least-once, `FINALIZED` only.
- Payload: `actionId`, `bondTokenId`, `actionType`, `status`, `chainlength`,
  `txHash`, `totals`, opaque references. No PII.
- No second webhook system.

---

## 15. API surface

### 15.1 Issuer / trustee / paying agent (privileged)

```text
POST /v1/bonds/assets
  create token/profile (issuer, ISIN, seniority, coupon, maturity, day count,
  trustee, paying agent, authorized principal, decimals, domain)

GET  /v1/bonds/assets/{assetId}
GET  /v1/bonds/assets/{assetId}/principal
GET  /v1/bonds/assets/{assetId}/schedule
GET  /v1/bonds/assets/{assetId}/holders        (privacy-limited/aggregate)

POST /v1/bonds/assets/{assetId}/issue
  { principal, to, reference, legalDocHash, signatures }

POST /v1/bonds/assets/{assetId}/policy
  { paused, tradingHalted, mode, listRoot, lockupUntil, version, signatures }

POST /v1/bonds/assets/{assetId}/actions
  { type, sequence, recordChainlength, paymentDate, periodStart, periodEnd,
    rateBps, principalPercentBps, callPrice, putPrice, tenderPrice,
    successorTokenId, legalDocHash, terms, issuerSignatures, trusteeSignatures }

GET  /v1/bonds/assets/{assetId}/actions
GET  /v1/bonds/assets/{assetId}/actions/{actionId}
GET  /v1/bonds/assets/{assetId}/actions/{actionId}/entitlements
GET  /v1/bonds/assets/{assetId}/actions/{actionId}/claims

POST /v1/bonds/assets/{assetId}/actions/{actionId}/snapshot
  { registrarSignature? }
POST /v1/bonds/assets/{assetId}/actions/{actionId}/cancel
  { reason, signatures }
```

### 15.2 Holder

```text
GET  /v1/bonds/assets/{assetId}/accounts/{address}/balance
GET  /v1/bonds/assets/{assetId}/accounts/{address}/accrued
GET  /v1/bonds/assets/{assetId}/accounts/{address}/history
GET  /v1/bonds/assets/{assetId}/accounts/{address}/actions
GET  /v1/bonds/assets/{assetId}/accounts/{address}/entitlements
GET  /v1/bonds/assets/{assetId}/accounts/{address}/claims

POST /v1/bonds/assets/{assetId}/actions/{actionId}/claim
  { claimType, proof, amount, payoutTokenId, signedTx? }
POST /v1/bonds/assets/{assetId}/actions/{actionId}/put
  { amount, signedTx? }
POST /v1/bonds/assets/{assetId}/actions/{actionId}/convert
  { amount, signedTx? }
POST /v1/bonds/assets/{assetId}/actions/{actionId}/vote
  { choice, signedTx? }
```

### 15.3 Market / public

```text
GET  /v1/bonds/markets
GET  /v1/bonds/markets/{pair}/orderbook
GET  /v1/bonds/markets/{pair}/trades
GET  /v1/bonds/markets/{pair}/ticker      (clean, accrued, dirty, yield)
GET  /v1/bonds/assets/{assetId}/actions/{actionId}   (public status)
```

### 15.4 Operational requirements

- Idempotency keys on all writes; store `(requestId, actionId, txHash, status)`.
- Issuer/trustee endpoints use mTLS/API keys and separate auth scopes.
- Holder endpoints require a wallet signature or signed transaction.
- Rate limits, audit logs, four-eyes approval for coupons/principal/calls/
  restructuring.
- Never trust client-supplied decimals, face value, factor, coupon amount or
  entitlement.
- Return unsigned transactions for non-custodial signing.

---

## 16. Security and threat model

| Threat | Impact | Control |
|---|---|---|
| Issuer/trustee key compromise | Unauthorized coupon/call/redemption | M-of-N HSM, separation of duties, dual signatures, caps, timelock, alerts |
| Over-issuance beyond authorized principal | Fraud/dilution of creditors | On-chain authorized/principal check, reconciliation, audit |
| Coupon pool underfunded | Missed coupon | Fund reserve before claims; executor checks balance; fail closed |
| Double claim | Pool drained | Nullifier `(actionId, addressHash, claimType)`, atomic updates, reorg rollback |
| Forged entitlement/proof | Theft | Merkle root committed on chain, domain-separated leaves, proof verification |
| Wrong principal factor | Over/under-payment | Schedule validation, monotonic factor, invariant tests |
| Accrued-interest miscalculation | Trade disputes/loss | Deterministic day-count, clean/dirty display, test matrix |
| Dirty/clean price ambiguity | Wrong settlement | v1 dirty price; halt around coupon dates; explicit API fields |
| Call/put selection manipulation | Unfair redemption | Verifiable beacon randomness, committed root, no post-hoc issuer choice |
| Sinking-fund duplicate selection | Over-redemption | Nullifiers, selected root, invariant selected = target |
| Conversion dilution/ratio error | Wrong share delivery | Anti-dilution schedule, authorized-share check, trustee sign-off |
| Restructuring vote manipulation | Wrong outcome | Principal-weighted snapshot, quorum/threshold enforcement, trustee audit |
| Default/forbearance misrecorded | Legal/accounting error | Trustee-signed events; chain records, does not adjudicate |
| Reorg after external payout | Inconsistent records | Wait for finality before external payment; rollback claims with contract result |
| Policy bypass via order book | Blocked address trades | `checkPreConfirm` on order open/matching/payout/cancel |
| Trading halt bypass | Trading during record date | Consensus-enforced halt, not API-only |
| Floating-rate oracle manipulation | Wrong coupon | Signed source, fallback, dispute window, trustee override; v2 |
| Inflation-index manipulation | Wrong principal/coupon | Permissioned index feed, lag, floor, dispute; v2 |
| Price/quantity overflow | Incorrect matching | `BigInteger` math, bounds checks before `long` |
| Privacy leak | Holder/tax data exposure | Hashed addresses/Merkle roots, permissioned queries, no PII on chain |
| DoS via huge proof/claim | Resource exhaustion | Proof size/depth limits, rate limits, fees |
| Cross-chain misrepresentation | Users think bonds moved | No bridge; explicit same-chain-only disclosure |

Additional controls:

- Independent reserve/custody attestations for coupon/principal accounts.
- Reconciliation: principal vs outputs, coupon pool vs claims, tax vs withheld,
  selection vs redemptions.
- Bug bounty and external audit before real-money pilot.
- Incident runbooks: over-issuance, double claim, pool shortfall, wrong factor,
  oracle failure, key compromise, chain halt, reorg, trustee dispute, default.
- Circuit breakers: pause issuance, pause transfers, halt trading, pause claims,
  freeze asset, each with an owner and tested procedure.

---

## 17. Testing and acceptance

### 17.1 Unit / property tests

- Bond profile parse/validate: required fields, coupon type, maturity, day
  count, seniority, trustee/paying agent, transfer restrictions.
- Issuance: authorized principal, outstanding principal, tokenstop, signatures,
  new series vs reissuance.
- Day count: ACT/ACT, 30/360, ACT/365, ACT/360; leap years; end-of-month;
  business-day conventions.
- Coupon: fixed, zero, step-up, floating reset, PIK, inflation; rounding, tax,
  gross-up.
- Accrued interest and clean/dirty price; coupon-date boundaries.
- Amortization factor; pro-rata and lottery sinking fund; selection
  determinism.
- Call/put/make-whole: full/partial, premium, accrued, notice window.
- Conversion/exchangeability: ratio, anti-dilution, fractions/cash-in-lieu.
- Default/forbearance/acceleration/restructuring: state transitions, votes,
  thresholds.
- Merkle: leaf encoding, root, proof verify/reject, duplicate leaves, ordering.
- Nullifiers: double claim rejected, reorg rollback.
- Conservation property tests: principal, coupon, tax, selection, conversion.

### 17.2 Integration / end-to-end

On a local/testnet chain with real beacons and finality:

1. Create bond token + bond contract; issue principal.
2. Transfer between eligible holders; reject ineligible/blocked addresses.
3. Place/cancel/match orders; verify dirty price + accrued display + DvP.
4. Coupon: declare, snapshot, fund, claim, tax, reconcile.
5. Amortization: factor reduction, coupon on new factor, claims.
6. Sinking fund: pro-rata and lottery; selected claims; remaining continue.
7. Call: full and partial; notice; claims; delist/reduce.
8. Put: holder notice; claim; burn.
9. Maturity: final coupon + principal; redeem; delist.
10. Zero-coupon: issue discount, redeem face.
11. Step-up/floating: rate reset and coupon.
12. PIK: mint new bonds, principal increase.
13. Conversion: bond → equity; anti-dilution after a split.
14. Tender/exchange: escrow, pro-rata, new series.
15. Default/cure/forbearance/acceleration/restructuring vote.
16. Bondholder voting: principal-weighted, quorum, thresholds.
17. Reorg across record date and claim; rollback/replay.
18. Restart a node mid-action; deterministic recomputation.
19. Webhook delivery: `FINALIZED` only, HMAC, retries, ordering.

### 17.3 Adversarial tests

- Forged Merkle proof, wrong action/address/amount.
- Replay a claim in a different block/chain.
- Claim after deadline/cancellation/default.
- Unauthorized coupon/call/redemption; threshold not met.
- Over-issue beyond authorized principal; mint to blocked address.
- Match/payout through a blocked beneficiary; trade during halt.
- Wrong principal factor; factor increase without PIK; amortization over 100%.
- Coupon pool underfunded/overfunded; tax mismatch.
- Sinking-fund selection manipulation/duplicate selection.
- Conversion ratio wrong/dilutive; shares exceed authorized.
- Restructuring vote quorum/threshold bypass.
- Floating-rate/index oracle manipulation (v2).
- Overflow/large amounts; zero/negative values; malformed JSON.
- Huge holder set/proof; claim spam.
- Treasury/escrow snapshot edge cases.

### 17.4 Performance

- Snapshot 100k/1M outputs; query/tree build.
- Coupon claim throughput; proof verification; DB indexes.
- Sinking-fund selection for large holder sets.
- Reorg rollback of a large entitlement/claim set.
- Order-book matching with bond orders and price scaling.

### 17.5 Definition of done (v1)

- Bond token and bond contract issue/transfer/trade on testnet.
- Policy enforcement covers transfer, order open/cancel/matching, issuance.
- Fixed coupon + accrued + maturity redemption end-to-end with claims and
  reconciliation.
- Amortization works with principal factor.
- Reorg and restart tests pass.
- No double claim, no over-issue, no policy bypass in adversarial tests.
- Trustee/paying-agent/legal sign-off; external audit.
- Monitoring, alerts and runbooks in place.
- Deferred actions (calls/puts/sinking funds/floating/convertible/restructuring)
  explicitly documented.

---

## 18. Rollout and milestones

`B0` = legal/trustee/paying-agent decisions. Durations are rough; a regulated
production launch is gated by counsel and audit.

| Phase | Duration | Deliverables | Exit gate |
|---|---|---|---|
| **B0 — Legal/product** | 2–4 weeks | Legal model, issuer/trustee/paying agent, indenture terms, jurisdiction, investor eligibility, privacy model | Signed legal memo; trustee/paying-agent integration plan |
| **B1 — Asset + issuance + fixed coupon** | 5–7 weeks | `BondProfile`, issuance/principal checks, coupon schedule, day-count engine, read APIs, wallet builders | Testnet issuance + fixed coupon math; principal reconciliation |
| **B2 — Trading + coupon claims** | 4–6 weeks | Order rules, dirty price/accrued display, coupon snapshot/claim, reconciliation | End-to-end coupon claim + DvP; reorg tests |
| **B3 — Amortization + sinking fund + call/put** | 6–8 weeks | Principal factor, amortization, pro-rata/lottery sinking fund, call/put notices/claims | Each action end-to-end; selection determinism |
| **B4 — Zero/step-up/floating/PIK/inflation** | 6–9 weeks | Zero-coupon, coupon schedule, signed rate reset, PIK, index feed (v2) | Rate/index fallback/dispute tests |
| **B5 — Conversion + tender/exchange + default/restructuring** | 8–12 weeks | Convertible/exchangeable, tender/exchange, default/cure/forbearance/acceleration, restructuring vote | Each action end-to-end; trustee/legal sign-off |
| **B6 — Production pilot** | 4–6 weeks | One issuer/one series, trustee/paying-agent integration, monitoring, audit, incident drills | Pilot with limited holders; regulator/trustee approval |
| **B7 — GA / dedicated chain (optional)** | — | Scale, additional issuers, `l1-bond-server`/shared securities chain | Production readiness review |

Activation:

- Testnet activation height first; run all integration tests.
- Production activation height with coordinated validator upgrade.
- Feature flag `bond.active`; reject bond issuance/contracts before the height.
- Rollback plan: disable new actions, halt trading, keep coupon/principal
  claims and redemptions available; never roll back a finalized payment.

---

## 19. Operations and observability

Metrics:

- Principal: authorized, issued, outstanding, amortized, redeemed, treasury.
- Principal factor per bond; schedule adherence.
- Coupons: due, paid, unclaimed, tax withheld, pool balance.
- Claims: count, amount, failures, double-claim attempts, proof rejects.
- Calls/puts/sinking funds: notices, selected amount, claims, remaining.
- Conversion: bonds converted, shares delivered, ratio/anti-dilution events.
- Default/restructuring: status, cure period, vote quorum/threshold.
- Order book: orders, trades, halts, rejected orders.
- Finality latency, reorg depth, contract result rollbacks.
- Webhook delivery rate/lag/failures.
- Policy: blocked addresses, pauses, halts, lock-ups.

Dashboards:

- Principal outstanding vs reserve vs trustee statement.
- Coupon pipeline (due → snapshot → entitled → paid).
- Claim progress by action.
- Accrued interest and dirty/clean price.
- Call/put/sinking-fund calendar.
- Default/restructuring status.

Alerts:

- Principal mismatch; coupon pool shortfall; claim failure streak; root
  mismatch; factor anomaly; finality stall; reorg across record date;
  unauthorized action; large issuance/redemption; policy bypass attempt;
  trustee webhook failure; rate/index feed stale.

Runbooks:

- Declare/cancel an action; snapshot; fund coupon/principal; resolve a claim
  dispute; handle a shortfall; rotate keys; freeze; call/put; sinking-fund
  selection; conversion; default/cure; restructuring vote; tax reporting;
  regulator/trustee request.

---

## 20. Open decisions

1. **Chain placement:** `L1-order` v1 vs dedicated `l1-bond-server` vs shared
   securities chain vs `L1-evm`. Recommendation: `L1-order` v1 with a pluggable
   module.
2. **Legal model:** direct registered holder vs beneficial owner via
   trustee/clearing system. Recommendation: B until counsel says A.
3. **Chain register authority:** canonical vs mirror of the trustee register.
4. **Principal representation:** factor vs unit burn vs new series.
   Recommendation: factor for amortization/pro-rata sinking funds; unit
   redemption for calls/puts/maturity; new series for restructuring.
5. **Price convention:** dirty price v1 vs clean price + accrued true-up v2.
   Recommendation: dirty v1, halt around coupon dates.
6. **Coupon date/record date:** at-declaration vs scheduled; how to map legal
   dates to chainlength without relying on manipulable block time.
7. **Day-count/business-day conventions:** supported set and end-of-month rules.
8. **Floating-rate/index source:** signed oracle vs issuer/trustee calculation
   agent; fallback/dispute process.
9. **Sinking-fund/partial-call selection:** pro-rata vs verifiable lottery;
   randomness source.
10. **Default/restructuring governance:** trustee powers, collective action
    clauses, vote thresholds, legal effect.
11. **Tax:** on-chain withholding/gross-up vs paying-agent/tax service; who is
    the withholding agent.
12. **Trustee/paying-agent integration:** API/file/on-chain signatures; who
    operates it.
13. **Shared security tables:** generalize equity `equity_*` to `security_*` or
    keep separate bond tables.
14. **Fees:** who pays `bc` for issuance/coupons/claims; issuer-sponsored vs
    holder-paid.
15. **Cross-chain:** explicitly out of scope until a bridge/custodian is chosen.
16. **Convertible/exchangeable:** same-chain equity vs custodian/underlying
    token; anti-dilution source of truth.

---

## 21. Appendix — worked examples

The examples assume `decimals=0` so one token base unit is one whole bond. With
`decimals>0`, divide base units by `D = 10^decimals` before applying the
formulas.

### 21.1 Fixed 5% semiannual coupon

- Face HKD 1,000; 1,000 bonds; 5% annual; semiannual; ACT/ACT.
- Coupon per bond = `1,000 * 5% / 2 = HKD 25`.
- Holder A has 100 bonds → gross HKD 2,500.
- Withholding 0% → net HKD 2,500.
- Pool = 1,000 * 25 = HKD 25,000; A claims 2,500.
- Reconciliation: `sum(net) + sum(tax) + unclaimed = 25,000`.

### 21.2 Accrued interest and dirty price

- 5% semiannual bond; 90 days into a 180-day period.
- Clean price 98.00 (% of par).
- Accrued = `100 * 5% * 90/180 = 1.25`.
- Dirty price = 99.25.
- Buyer pays 99.25 per bond; seller receives clean + accrued.

### 21.3 Amortization

- Face HKD 1,000; 10% principal repayment; principal factor 1.0 → 0.9.
- Principal paid per bond = HKD 100.
- Future coupon = 5% * HKD 900 / 2 = HKD 22.50 per bond per semiannual period.
- Holder A has 100 bonds → claims HKD 10,000 principal; factor becomes 0.9 for
  everyone.

### 21.4 Call at 102

- Outstanding face HKD 1,000; call price 102% of par; accrued HKD 12.50.
- Holder receives `1,020 + 12.50 = HKD 1,032.50` per bond; units burned/frozen.
- Full call delists the bond; partial call selects pro-rata/lottery.

### 21.5 Zero-coupon bond

- Issue price 80% of face; face HKD 1,000; maturity 5 years.
- No periodic coupon; at maturity holder claims HKD 1,000 per bond.
- Accretion (HKD 200 over 5 years) is tax/accounting off-chain; optionally
  publish annual accretion reports as hashes.

### 21.6 Convertible bond

- Face HKD 1,000; conversion price HKD 20; conversion ratio = 50 shares per
  bond.
- Holder converts 10 bonds → 500 shares; bonds burned; principal reduced.
- If the issuer splits 2:1 before conversion, the ratio adjusts to 100 shares
  per bond (anti-dilution).

### 21.7 Sinking fund lottery

- Outstanding 1,000 bonds; sinking fund target 100 bonds.
- At selection chainlength, seed = beacon hash + action ID; select 100 bonds
  deterministically; publish root/proofs.
- Selected holders claim principal + accrued; 900 bonds remain outstanding.

### 21.8 Default and restructuring

- Coupon missed; trustee declares `PAYMENT_DEFAULT`; cure period starts.
- Cure fails; bondholder vote approves restructuring: 40% haircut, 2-year
  extension, coupon 5% → 3%.
- Old series frozen; new series issued for 60% of principal with new terms;
  holders convert/claim. Written-off 40% is recorded explicitly.
- If the vote fails, acceleration may make principal immediately due; the
  trustee/legal process determines the outcome.

---

## 22. Summary of what to build first

1. `BondProfile` + `BondIssuanceHandler` + bond token creation/read APIs.
2. Reuse the equity plan's `AssetPolicy` and enforce transfer, order
   open/matching/payout and issuance.
3. Add `CONTRACT_EVENT` to `L1-order`; register `BondContractExecutor`.
4. Build/reuse the as-of snapshot + `security_*` entitlement tables + Merkle
   service, with principal-weighted entitlements.
5. Implement fixed coupon + accrued + maturity redemption with claims and
   reconciliation.
6. Add amortization/principal factor.
7. Harden: reorg tests, adversarial tests, audit, monitoring, trustee/legal
   sign-off.
8. Then calls/puts/sinking funds, zero/step-up/floating/PIK/inflation,
   conversion, tender/exchange, default/restructuring and voting.

The invariant to keep in mind throughout: **the chain may pay coupons and
principal, but it must never create a coupon, a principal repayment or a claim
that the indenture did not authorize, that the holder is not entitled to, or
that has already been paid.**
