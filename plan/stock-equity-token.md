# Tokenized Equity (Stock Shares) — Design & Implementation Plan

Status: **Draft — design; first typed-block implementation exists.**
Implementation: see [`plan/l1-order-securities.md`](l1-order-securities.md) for the
shipped on-chain models, handlers, tables, APIs and tests.
Scope: native equity tokens on a bigtangle L1 chain, plus the full corporate-action
surface: cash and stock dividends, forward/reverse splits, bonus issues, rights
issues, mergers, spin-offs, tender offers/buybacks, redemptions, voting, share-class
conversions, name/symbol changes, fractional-share handling and delisting.

Companion documents:

- [`plan/hkd.md`](hkd.md) — native HKD / stablecoin on `L1-order`, `asset.class`
  profiles and the "do not change the `Token` wire format" rule.
- [`plan/stablecoin-policy.md`](stablecoin-policy.md) — the existing
  `BLOCKTYPE_STABLECOIN_POLICY`, `checkPreConfirm` enforcement and the UTXO
  policy model this plan generalizes.
- [`plan/bond-token.md`](bond-token.md) — the parallel plan for tokenized bonds
  (coupons, accrual, amortization, calls/puts, sinking funds, conversion and
  restructuring).
- [`plan/l1-order-securities.md`](l1-order-securities.md) — how to land both
  plans on `L1-order`, including the contract-table/store-domain gap, handler
  composition and activation sequence.
- [`layers.md`](../layers.md) — chain catalogue, `chainId`, allowed block types,
  finality and bridge constraints.
- [`docs/technical.md`](../docs/technical.md) — confirmation, chainlength,
  finality and reorg behaviour.

---

## 1. Executive summary

Add a **tokenized equity asset class** to bigtangle:

1. A share token is a normal native token (`TokenType.token`) with an
   `asset.class=equity` profile in `TokenKeyValues`. The `Token` wire format does
   **not** change. No new persisted `TokenType` ordinal is needed in v1.
2. A **stock contract** (`TokenType.contract`, classname
   `net.bigtangle.server.service.StockContract`) holds the issuer/registrar
   configuration, treasury, dividend reserve and corporate-action state. It uses
   the existing `BLOCKTYPE_CONTRACT_EVENT` / `ContractExecutor` machinery that
   already powers the prediction market, so no new `BlockType` is required for
   corporate actions.
3. Compliance is enforced at confirmation time (`checkPreConfirm`), reusing and
   generalizing the stablecoin policy model: allowlist/denylist, per-address
   freeze, global pause, trading halt, lock-up and jurisdiction gates.
4. Trading uses the existing `L1-order` order book (`ORDER_OPEN`/`ORDER_CANCEL`)
   against HKD-X, BIG or another settlement token, with lot size, tick size,
   price bands and trading halts added for equity tokens.
5. Corporate actions are deterministic state-machine events:
   - **v1:** issuer-signed distribution + on-chain action record + holder
     claims (Merkle-entitled) for cash dividends, forward splits, stock
     dividends and voting.
   - **v2:** reverse splits and mergers via a successor token conversion,
     rights issues, tender offers, spin-offs and redemptions.
6. A **snapshot/entitlement service** computes holders as of a chainlength,
   commits a Merkle root, and tracks claims/nullifiers. This is the core new
   infrastructure; without it, dividends and splits are trust-me off-chain
   spreadsheets.

Recommended chain: **`L1-order` first**, because it already has token creation,
the order book and HKD-X. Keep the stock engine in a pluggable module
(`StockContractExecutor` + `EquityPolicySupport`) so it can move to a dedicated
`l1-stock-server` later if legal/regulatory separation is required.

Do **not** ship anything here before securities counsel signs off on the legal
model (see §3).

---

## 2. Goals and non-goals

### 2.1 Goals

1. Issue a token that represents a share class, with authoritative metadata
   (issuer, ISIN/CUSIP, jurisdiction, class, voting rights, authorized supply,
   decimals, transfer restrictions).
2. Let holders trade the token on the native order book with atomic DvP.
3. Restrict transfers to eligible holders, and support freeze/seize/pause for
   compliance and court orders.
4. Support the full corporate-action lifecycle with deterministic, auditable
   on-chain records and claimable entitlements.
5. Keep the share register, entitlements, distributions and claims reconcilable
   to a registrar/transfer-agent system and to bank/tax records.
6. Survive reorgs, restarts and partial failures without double-paying,
   over-issuing or losing entitlements.
7. Keep the design compatible with the existing `Token`, order-book and
   contract-event code, and avoid a `Token` serialization hard fork.

### 2.2 Non-goals for v1

- Naked short selling, margin lending, securities lending, derivatives,
  options/warrants trading (warrant **exercise** can be added later as a
  conversion action).
- Cross-chain bridges. There is no L1↔L1 bridge today; a stock token lives on
  one L1 and settlement cash must be on the same chain.
- A public permissionless market for unaccredited retail investors.
- Replacing the legal share register with a token unless counsel and the
  regulator accept the chain as the register.
- A general-purpose smart-contract VM for corporate actions. The contract-event
  executor is a deterministic domain engine, not Solidity.
- Fiat settlement automation. Fiat legs remain off-chain and reconciliation-
  gated.

---

## 3. What "a stock share as a token" legally means

This is the most important decision and it is not a code decision.

### 3.1 Three possible legal models

| Model | What the token is | Who is the legal shareholder | Chain role |
|---|---|---|---|
| **A. Direct registered holder** | The token holder is the registered shareholder | Token holder (if law recognises the chain register) | Chain is the register |
| **B. Beneficial owner via custodian/transfer agent** | Token is a beneficial-interest claim on shares held by a custodian/registrar | Custodian/ nominee, or the holder beneficially | Chain is a settlement/record layer; registrar is canonical |
| **C. Synthetic exposure** | Token is a contract that tracks the share price, not equity | Issuer/counterparty | Not equity; securities/derivatives rules apply |

**Recommendation:** start with **B** unless counsel confirms A is legally
possible in the target jurisdiction. Model C must not be marketed as a share.

### 3.2 Required legal/operational decisions before code

- Issuer entity, jurisdiction, share class and whether the shares are newly
  issued or existing shares tokenized.
- Whether the chain register is authoritative or a mirror of a registrar.
- Transfer agent/registrar identity and integration contract.
- Offering exemptions/licences (e.g. Hong Kong SFC Type 1/7/VATP regime, US
  Reg D/Reg S, prospectus rules) and investor eligibility.
- Shareholder rights: voting, dividends, information rights, pre-emption.
- Corporate-action notices and statutory deadlines; the chain must not replace
  legally required notices.
- Tax withholding and reporting (e.g. US W-8/W-9, local withholding).
- Custody/insolvency treatment of treasury and dividend reserves.
- Sanctions/AML/KYC and data residency.
- Privacy: whether the holder register is public, permissioned or committed
  with hashed addresses.

**Do not describe the token as a "stock" in user-facing copy until the legal
model and licence are settled.** "Tokenized equity", "tokenized share" or
"beneficial-interest token" are safer working terms.

### 3.3 On-chain vs off-chain register

If the registrar remains canonical:

- The chain records **settlement** and **entitlement commitments**.
- The registrar supplies or confirms the record-date holder list; the chain
  verifies the commitment against as-of balances where possible.
- Distributions are still paid on-chain (or via the registrar), but the legal
  entitlement is determined by the registrar's register.

If the chain is canonical, the snapshot/entitlement engine in §10 becomes the
legal record and needs a much higher bar: independent audit, dispute process,
key ceremony and regulator acceptance.

---

## 4. Current code facts that constrain the design

These are taken from the current tree and drive the decisions below.

### 4.1 Token model

- `Token` (`bigtangle-core/.../core/Token.java`) is a binary-serialized UTXO-era
  token record. Fields include `tokenid`, `tokenindex`, `tokenname`,
  `tokentype` (int ordinal), `tokenstop`, `prevblockhash`, `amount`, `decimals`,
  `domainName`, `domainNameBlockHash`, `signnumber`, `revoked` and
  `TokenKeyValues`.
- `TokenKeyValues` is an open list of string key/values and is already used by
  the stablecoin work (`asset.class`, `asset.issuer`, etc.). **Do not add fields
  to `Token` for equity in v1** — that is a serialization/hard-fork change.
- `TokenType` (`token, market, subtangle, domainname, currency, contract,
  identity, certificate, prescription, web, nft`) is persisted as an int in the
  `tokens` table. Append-only if a new value is ever added; v1 does not need one.
- `checkFullTokenSolidity` (`ServiceBaseCheck`) enforces:
  - the coinbase transaction's output sum equals `Token.amount`;
  - all issuance outputs are the token or BIG;
  - initial issuance has `tokenindex=0` and a non-zero `prevblockhash` for
    reissuance;
  - `signnumber <= multiSignAddresses.size()`;
  - a valid domain predecessor;
  - the previous token allows further issuance (`tokenstop=false`);
  - name, decimals, token type and domain cannot change on reissuance.
- There is **no authorized-supply check**. A reissuance mints `Token.amount` new
  units; total circulating supply is the sum of unspent outputs. Equity
  issuance must add that check (see §6.3).
- Metadata in `TokenKeyValues` **can** change on reissuance because the token
  check does not compare key-values. This is useful for registrar/legal-doc
  hashes, but does not allow changing name/symbol displayed from `tokenname`.
  A name/symbol change needs either a key-value display override or a successor
  token.

### 4.2 UTXO, not accounts

- Value lives in `outputs` rows (`hash`, `outputindex`, `coinvalue`,
  `toaddress`, `tokenid`, `spent`, `confirmed`, `spenderblockhash`, ...).
- `getOpenAllOutputs(tokenid)` returns **confirmed, unspent** outputs for a
  token, ordered by `(hash, outputindex)`. It is the basis for a current holder
  list.
- There is no historical "balance as of height" query. `outputs` has
  `blockhash` (creation) and `spenderblockhash` (spend); both can be joined to
  `blocks.height/chainlength`, but that is expensive and does not directly give
  a snapshot set. Corporate actions need an as-of query or a snapshot table
  (§10).
- A corporate action cannot mutate UTXOs owned by holders. A split or
  conversion must either:
  - mint and distribute new units (forward split / bonus issue), or
  - require holders to claim/convert by spending old units (reverse split,
    merger, redemption).

### 4.3 Order book

- `OrderOpenInfo` carries `targetValue`, `targetTokenid`, `offerValue`,
  `offerTokenid`, `orderBaseToken`, `price`, `beneficiaryPubKey` and valid
  times. Amounts and price are `long` in base units; `decimals` and
  `priceShift` are applied by display/market-data code (`MarketOrderItem`).
- `ServiceBaseOrder.generateOrderMatching` deterministically matches orders and
  creates a synthetic payout transaction. It already has a
  `stablecoinOrderEligible` check that keeps blocked/paused beneficiaries out of
  matching so their funds stay escrowed.
- `checkFullOrderOpenSolidity` validates value conservation, base-token
  combination, price > 0 and timeout. It has no equity lot/tick/halt checks.
- The order book can list any token against a base token; no protocol allowlist
  of trade pairs exists today. Equity must add its own listing/trading policy.

### 4.4 Contract events and the prediction pattern

- `BLOCKTYPE_CONTRACT_EVENT` + `ContractEventInfo` + `ContractEventRecord` +
  `ContractExecutor` / `ContractExecutorRegistry` already provide a
  deterministic domain engine:
  - a contract token (`TokenType.contract`) carries `classname` and config in
    `TokenKeyValues`;
  - `PredictionContractExecutor` reads config (`PredictionConfig`), replays
    events in deterministic order, maintains a state checkpoint in
    `ContractExecutionResult.extraData`, and emits a payout transaction from a
    vault.
  - `PredictionContractRegistrar` registers the executor under its classname.
- This is the closest existing template for a corporate-action engine. It
  supports `create/split/merge/resolve/dispute/vote/redeem` actions with one
  block type.
- Contract execution is tied to beacon confirmation and can reorg with the
  reward chain; state is recomputed from the previous checkpoint plus ordered
  events. Corporate actions must respect the same finality rules.

### 4.5 Compliance pattern

- `StablecoinPolicy` is a consensus record (`paused`, `mode`, `listRoot`,
  authority M-of-N, version, `updatedAtHeight`).
- `StablecoinPolicyHandler` validates and stores it as a `UserData` row;
  `StablecoinTransferHandler.checkPreConfirm` enforces it when a block is about
  to be confirmed, using the policy in force at
  `chainlength - policyDelay`.
- `TokenCreationHandler.checkPreConfirm` applies mint-output eligibility.
- `BlockTypeHandlerRegistry` holds **one handler per block type**; a new asset
  class cannot simply register a second `BLOCKTYPE_TRANSFER` handler. Extend or
  compose the existing handlers instead.
- `ServiceBaseOrder` already checks stablecoin beneficiary eligibility in
  matching; equity must reuse that seam for trading halts and payouts.

### 4.6 Finality, reorg and notifications

- Only `FINALIZED` is final. `notify-worker` emits signed, at-least-once
  `FINALIZED` webhooks; it should also carry corporate-action status and claim
  payouts.
- A corporate action must not trigger an irreversible external payout before
  finality. On-chain claims can be processed after the action's confirmation,
  but external bank/tax/registrar actions wait for finality plus a safety
  margin.
- Reorgs can unconfirm blocks; contract results and claims must be reorg-safe
  (§9.8).

### 4.7 No cross-L1 bridge

There is no L1↔L1 or external-chain bridge. A stock token and its settlement
cash must be on the same chain. If the stock moves to a dedicated `l1-stock`
chain, HKD-X/BIG liquidity must be issued there or bridged by a separate
project. Do not describe a same-chain transfer as cross-chain.

---

## 5. Architecture decision

### 5.1 Options

| Option | Where the stock lives | Pros | Cons |
|---|---|---|---|
| **A. `L1-order`** (recommended v1) | Native token + `CONTRACT_EVENT` stock contract on `ordermatch` | Existing order book, HKD-X, token creation, stablecoin policy pattern; no bridge; fastest path | Adds equity/contract-event surface to the order chain; one chain carries payments + securities; needs a coordinated validator upgrade |
| **B. New `l1-stock-server`** | Dedicated securities chain, chainId `stock` | Regulatory/operational isolation; custom params and release cadence; no impact on other chains | No HKD-X liquidity or bridge; need to issue/bridge settlement cash; another validator set; duplicated order-book infrastructure |
| **C. `L1-evm`** | ERC-20/ERC-3643-style contract on `EVM` chain | Rich Solidity corporate actions; ecosystem tooling; token standards | EVM layer maturity/gas; stock not native to the order book; bridge to HKD-X; contract audit and upgrade risk |
| **D. Hybrid** | Native token on `L1-order`, optional ERC-20 wrapper on `L1-evm` | Native trading + external composability | Wrapper supply/bridge invariant; two representations; more legal/accounting complexity; not v1 |

**Recommendation: A for v1, designed as a pluggable module so B can happen
later without rewriting the engine.**

Reasons:

- The order book and HKD-X are already on `L1-order`. A dedicated stock chain
  would launch without cash liquidity, and there is no L1↔L1 bridge.
- The prediction market proves the contract-event executor pattern is viable
  without changing `Token` or adding a block type per action.
- The equity engine can be isolated in `server/equity` and registered only on
  the chains that allow it.
- If the regulator or issuer later requires a separate chain, move the module
  and the token to `l1-stock-server`; the state machine remains the same.

### 5.2 Target architecture (v1 on `L1-order`)

```text
                     L1-order ("ordermatch")
  ┌───────────────────────────────────────────────────────────────┐
  │  equity token (TokenType.token, asset.class=equity)          │
  │      │                                                        │
  │      ├── transfer / order book / DvP (existing UTXO paths)    │
  │      │        ▲                                               │
  │      │        │ EquityPolicy checkPreConfirm                  │
  │      │        │ (allowlist, freeze, halt, lock-up)            │
  │      │                                                        │
  │      ├── stock contract (TokenType.contract)                  │
  │      │      classname=net.bigtangle.server.service.StockContract
  │      │      ├── corporate-action events (CONTRACT_EVENT)      │
  │      │      ├── treasury / dividend reserve vault             │
  │      │      ├── snapshot + entitlement Merkle root            │
  │      │      └── claims -> deterministic payout tx             │
  │      │                                                        │
  │      └── HKD-X / BIG settlement (same chain, atomic DvP)      │
  │                                                               │
  │  notify-worker: FINALIZED webhooks to registrar/ERP/tax       │
  └───────────────────────────────────────────────────────────────┘
```

### 5.3 Activation

If the stock feature is added to `L1-order`:

- Add `BLOCKTYPE_CONTRACT_EVENT` and `BLOCKTYPE_CONTRACTEVENT_CANCEL` to
  `OrderMatchL1Params` / `OrderMatchL1TestParams`.
- Register the stock executor and handlers.
- Height-gate activation (testnet height, then production height). Old nodes
  that do not understand the stock contract classname or the new allowed types
  must not confirm stock blocks.
- Gate issuance and transfers with an `equity.active` / activation-height check
  so a partially upgraded network cannot accept a stock token.
- Run a coordinated validator upgrade, as with the stablecoin policy.

If a dedicated `l1-stock-server` is chosen instead:

- Copy `OrderMatchL1Params` → `StockL1Params` (chainId `stock`), allow the order
  book and contract-event types, and reuse the same `StockContractExecutor`.
- Issue or bridge settlement cash on that chain. Do not assume HKD-X exists
  there.

---

## 6. Asset model

### 6.1 Equity profile in `TokenKeyValues`

Keep `TokenType.token` and `tokentype` unchanged. Put the profile in key-values:

```text
asset.class                 = "equity"
asset.schema                = "1"
asset.issuer                = "<legal entity id>"
asset.issuerName            = "<display name>"
asset.jurisdiction          = "HK" | "US" | ...
asset.isin                  = "HK0000000000"          (optional but recommended)
asset.cusip                 = "000000000"             (optional)
asset.symbol                = "ACME"
asset.shareClass            = "ordinary" | "preferred" | "class-A" | ...
asset.votingRights          = "1"                     (votes per share; "0" for non-voting)
asset.parValue              = "0.01"
asset.currency              = "HKD"
asset.decimals              = "0".."6"
asset.authorizedShares      = "1000000000"            (base units)
asset.issuedShares          = "<derived, informational>" 
asset.transferRestricted    = "true"
asset.allowlistDomain       = "<regulated domain token>" | ""
asset.registrar             = "<registrar/transfer-agent id>"
asset.legalDocHash          = "<hash of the offering/shareholder agreement>"
asset.profileHash           = "<hash of the signed equity profile>"
asset.tradingVenue          = "ordermatch"
asset.lotSize               = "1"                     (base units)
asset.tickSize              = "1"                     (price base units)
asset.priceScale            = "2"                     (display scaling; see §8)
asset.shortSaleAllowed      = "false"
asset.marginAllowed         = "false"
asset.successorOf           = "<tokenid>" | ""
asset.predecessorOf         = "<tokenid>" | ""
asset.corporateActionSeq    = "0"                     (monotonic action sequence)
asset.regulatorRef          = "<opaque regulator/reference id>"
```

Rules:

- `asset.class=equity` is required for every equity token.
- `asset.decimals` is authoritative; reject a mismatch with `Token.decimals`.
- `asset.authorizedShares` is the hard cap. `asset.issuedShares` is derived from
  chain state and is **not trusted** from metadata.
- `asset.transferRestricted=true` must have a non-empty `asset.allowlistDomain`
  or an `AssetPolicy` allowlist; otherwise reject the profile.
- `asset.successorOf`/`asset.predecessorOf` link a conversion chain. Never
  overwrite them; use a new token for a successor.
- The token's `tokenname` is the display name and is immutable. A name change
  requires a successor token or a display override key (e.g.
  `asset.displayName`) that clients must prefer over `tokenname`. Be explicit
  about which one is authoritative.

### 6.2 Token and contract roles

| Object | Type | Purpose |
|---|---|---|
| **Share token** | `TokenType.token`, `asset.class=equity` | The tradable share units |
| **Stock contract** | `TokenType.contract`, `classname=...StockContract` | Registrar/config, treasury, dividend reserve, action state, claims |
| **Rights token** (optional) | `TokenType.token`, `asset.class=equity-right` | Pro-rata rights for a rights issue |
| **Successor token** | `TokenType.token`, `asset.class=equity`, `successorOf=old` | Post-reverse-split / merger / name-change shares |
| **Settlement cash** | HKD-X (`asset.class=stablecoin`) or BIG | Atomic DvP and dividend payments |

The stock contract's key-values:

```text
classname                   = "net.bigtangle.server.service.StockContract"
stockTokenid                = "<share token id>"
issuerAuthority             = "<comma-separated pubkeys or multi-sign address set>"
issuerThreshold             = "M"
settlementTokenid           = "<HKD-X token id or BIG>"
treasuryAddress             = "<address holding unissued/treasury shares>"
dividendReserveAddress      = "<address holding dividend cash>"
registrar                   = "<registrar id>"
recordDateMode              = "at-declaration" | "scheduled"
claimWindowChainlength      = "<number of reward chainlengths>"
actionFeeTokenid            = "<BIG or token id>"
actionFeeAmount             = "<small fee to create an action event>"
legalDocHash                = "<hash>"
```

### 6.3 Issuance and supply

- Initial issuance is a normal `BLOCKTYPE_TOKEN_CREATION` (`tokenindex=0`) with
  outputs to the treasury/initial holders.
- Further issuance is a reissuance (`tokenindex=n+1`) authorized by the previous
  token's permissioned addresses and `signnumber`. This is the existing mint
  path; equity adds policy checks on top.
- Add an `EquityIssuanceHandler` / pre-confirm check that:
  1. validates the `asset.class=equity` profile;
  2. computes `circulating = sum(unspent outputs of tokenid)` (or trusts the
     latest confirmed issuance plus known burns);
  3. enforces `circulating + newIssuance <= asset.authorizedShares`;
  4. enforces `tokenstop=false` while issuance is allowed; a terminal
     `tokenstop=true` is a wind-down action and must be flagged;
  5. rejects any issuance to a non-eligible address under the equity policy;
  6. records the issuance amount, reference and legal-doc hash in key-values or
     an `equity_issuance` projection row.
- Do not use `Token.amount` as total supply; it is the amount of that issuance.
- A buyback/redemption that burns shares must reduce circulating supply
  explicitly. The current model has no burn; use `BLOCKTYPE_STABLECOIN_REDEEM`'s
  pattern only if generalized, or send shares to a frozen treasury address and
  account for `circulating = issued - treasury`. The stablecoin plan already
  discusses this trade-off. For equity, prefer an explicit
  `CORPORATE_ACTION` burn/convert event so supply accounting is unambiguous.

### 6.4 Decimals, lots and fractional shares

- Whole-share tokens: `decimals=0`. This is the simplest and most compatible
  with registrar systems.
- Fractional shares: `decimals>0`, but only if legal and the registrar supports
  it. Define `shareBase = 10^decimals`.
- `asset.lotSize` is in base units (e.g. `1` share = `10^decimals`).
- Corporate-action ratios must produce integer base units. Rounding policy is
  deterministic:
  - entitlement = `floor(balance * numerator / denominator)`;
  - the remainder stays in the distribution pool or is paid as cash-in-lieu;
  - never round up, never create fractional base units.
- If a reverse split would produce a fractional share, pay cash-in-lieu from a
  designated reserve; record it as a separate `FRACTIONAL_CASH_OUT` line item.

---

## 7. Compliance and transfer restrictions

### 7.1 Generalize the stablecoin policy into `AssetPolicy`

The stablecoin policy is new and testnet-only. Now is the right time to
generalize it rather than copy it.

Preferred model:

- Rename the core concept to `AssetPolicy` (keep `StablecoinPolicy` as a
  compatibility wrapper if needed).
- Add `assetClass` (`stablecoin` | `equity` | `equity-right`).
- Keep the existing wire name `BLOCKTYPE_STABLECOIN_POLICY` for v1 if it has
  already shipped; otherwise append `BLOCKTYPE_ASSET_POLICY` and read the old
  type for stablecoins. Do **not** add a second, parallel policy engine.
- One policy lookup path, one `checkPreConfirm` path, one set of tests.

`AssetPolicy` fields:

```text
tokenId
assetClass
paused                 // global stop: no transfers, no orders
tradingHalted          // no new orders; matching paused
mode                   // allowlist | denylist
listRoot               // Merkle root of hashed addresses
authority              // M-of-N pubkeys
threshold
version
updatedAtChainlength
legalRefHash
lockupUntilChainlength // insider/employee lock-up
allowedJurisdictions   // optional, hashed or off-chain
accreditationRequired  // boolean; actual proof stays off-chain
shortSaleAllowed       // false by default
notesHash
```

### 7.2 Enforcement points (must cover every value path)

A policy that only checks `BLOCKTYPE_TRANSFER` is bypassable. Enforce at
`checkPreConfirm` and at the corresponding type-specific paths for:

| Path | Where | What to check |
|---|---|---|
| Direct transfer | `StablecoinTransferHandler` / generalized `AssetPolicyTransferHandler` | every input owner and output recipient eligible; `paused`; lock-up; denylist |
| Token issuance | `TokenCreationHandler.checkPreConfirm` | mint outputs eligible; authorized supply; issuer authority |
| Order open | `OrderOpenHandler` + `checkFullOrderOpenSolidity` | both sides eligible; token not halted; lot/tick/price band |
| Order cancel/refund | `OrderCancelHandler` + `ServiceBaseOrder` | beneficiary eligible; blocked refund stays locked |
| Order matching payout | `ServiceBaseOrder.generateOrderMatching` | skip ineligible beneficiaries; halt the pair; no payout through a blocked address |
| Cross-tangle mint/burn | `L1CrosstangleHandler` / bridge | equity tokens are not bridgeable; reject |
| Corporate-action claim | `StockContractExecutor` | claimant controls the entitled address; policy not paused; nullifier unused |
| Successor conversion | `StockContractExecutor` | old token frozen; ratio and deadline; new token eligible |

### 7.3 Freeze, seize and court orders

- Allowlist removal freezes both spend and receive.
- A denylist blocks the address but leaves the balance on-chain.
- `paused` stops all transfers and orders.
- `tradingHalted` only stops the order book; P2P transfers may continue unless
  `paused` or lock-up applies.
- **Seizure is separate and legally sensitive.** If required, implement a
  dedicated authority M-of-N action with a court/legal-order hash and a
  timelock. Do not hide it behind a generic admin flag.
- Publish hashed addresses/Merkle roots, not a raw public blocklist, to reduce
  privacy leakage.

### 7.4 Roles and key ceremony

- Separate roles: issuer admin, registrar, pauser, blocklister, corporate-action
  signer, treasury signer.
- M-of-N, HSM/MPC, geographically split. No single application config key.
- Two-person approval for issuance, splits, mergers, redemptions and seizure.
- Key rotation via a new token index with a new multi-sign address set; test it
  on testnet before production.
- The platform must not store issuer/registrar private keys in application
  config for production.

---

## 8. Trading

### 8.1 Venue and pairs

- Use `L1-order` `ORDER_OPEN` / `ORDER_CANCEL` and the deterministic matching
  engine.
- Primary pair: `stock / HKD-X` (native stablecoin on the same chain).
- Secondary pair: `stock / BIG` for fee/liquidity purposes, if approved.
- Both legs on the same chain → atomic DvP; no cross-chain settlement claim.
- If cash is fiat, the on-chain leg is separate and fiat settlement is T+1/T+2
  off-chain, reconciled by the registrar/PSP.

### 8.2 Equity order rules

Add an `EquityTradingPolicy` (can be part of `AssetPolicy` or the equity
profile):

| Rule | Enforcement |
|---|---|
| Trading halt | Reject `ORDER_OPEN`; skip matching; keep existing orders escrowed or cancel/refund by policy |
| Lot size | `targetValue` / `offerValue` must be a multiple of `lotSize` (in base units) |
| Tick size | `price` must be a multiple of `tickSize` |
| Price band | `price` within `[reference * (1 - band), reference * (1 + band)]`; reference from last trade/auction |
| Max order size | Cap per order and per account to limit fat-finger/market manipulation |
| Short sale | Disabled in v1; no borrow/lending primitive |
| Margin | Disabled in v1 |
| Issuer/affiliate orders | Flag and apply disclosure/blackout rules; optional prohibition during buybacks |
| Delisting | Halt, cancel open orders, then redeem or convert to successor |

`OrderOpenInfo` uses `long` for price/value. Validate with `BigInteger` before
casting to avoid overflow, and apply `decimals + priceScale` consistently. If
the existing price scaling cannot represent the required tick for a low-priced
stock, add a pair-level `priceShift` (as market data already does) rather than
changing the wire format.

### 8.3 Trading halts and corporate actions

- On declaration of a record-date action, set `tradingHalted=true` from the
  ex-date chainlength until the action is complete. Existing orders:
  - cancel and refund eligible beneficiaries, or
  - keep escrowed and resume after the action if the terms allow.
- A halt must be enforceable by consensus (`checkPreConfirm`), not just the API.
- The halt reason and legal reference are part of the action record.
- Do not match orders across an ex-date/record-date boundary. The matching
  engine must use the policy in force at the beacon chainlength, like the
  stablecoin `policyDelay` pattern.

### 8.4 Market data and surveillance

- Reuse `matching`, `matchingdaily`, `orderresult` tables for trades/OHLCV.
- Add equity-specific fields: lot, tick, halt status, action-adjusted prices
  (for charts after splits), and a split/dividend adjustment factor.
- Surveillance: wash trading, spoofing, layering, insider trading around
  corporate actions. On-chain data helps but does not replace a surveillance
  vendor/regulator feed.
- Publish best bid/offer and last trade; do not publish hidden order sizes or
  holder identities.

---

## 9. Corporate actions

### 9.1 Model

A corporate action is a deterministic, issuer-authorized event with a lifecycle
and a set of entitlements. It is not a generic smart contract.

Two implementation layers:

1. **Action record** — terms, record date, legal reference, issuer M-of-N
   signatures, status.
2. **Settlement** — snapshot → entitlement root → claims/payouts (or successor
   conversion).

Use the contract-event engine for both:

- `ContractEventInfo.contractTokenid` = stock contract id.
- `ContractEventInfo.offerSystem` = canonical JSON action payload.
- The event transaction pays a small `actionFeeAmount` to the contract vault.
  This gives the event a real input/output, prevents spam and makes the
  declaration auditable.
- `StockContractExecutor` validates the payload, issuer signatures, record
  date, supply and vault balances, and updates the `StockState` checkpoint.
- `BLOCKTYPE_CONTRACTEVENT_CANCEL` cancels a not-yet-effective action.

Why contract events rather than a new block type per action:

- The prediction market already proves the pattern.
- Actions are a flexible set; JSON + typed Java validation avoids a block type
  per action.
- No `Token`/`BlockType` wire change; only the chain's allowed types and the
  executor registration.
- Action records can be projected into SQL tables for query/audit.

Trade-off: a generic contract event is less self-describing than a typed block.
Mitigate with a strict schema version, canonical JSON, a typed parser and an
`equity_corporate_action` projection row.

### 9.2 Corporate-action lifecycle

```text
DRAFT (off-chain)
  -> DECLARED          issuer-signed action event, terms + record date
  -> HALTED            trading halt / ex-date
  -> SNAPSHOTTED       holder set + total committed at record chainlength
  -> ENTITLED          per-holder entitlements + Merkle root committed
  -> SETTLING          claims / batch distribution / conversion in progress
  -> COMPLETED         all claims paid or deadline reached
  -> CANCELLED         before effective date, issuer-signed
  -> FAILED            insufficient reserve, missed legal condition, chain halt
```

Rules:

- `DECLARED` must include a deterministic `actionId`:
  `hash(tokenId, actionType, sequence, recordChainlength, termsHash)`.
- One active action per `(tokenId, actionType, recordChainlength)`; a new
  declaration with the same key is rejected unless it is an amendment with a
  higher sequence and no claims yet.
- `CANCELLED` is only allowed before `SNAPSHOTTED`/`ENTITLED`; after that, the
  remedy is a compensating action.
- `COMPLETED` requires: paid + unclaimed reserve + expired/unclaimed sweep =
  total entitlement, and the vault reconciliation matches.
- All status transitions are chain events; external systems consume
  `FINALIZED` webhooks.

### 9.3 Full action catalogue

Legend: **v1** = first production slice; **v2** = later slice; **out** = not
planned in this project.

| # | Action | Economic effect | On-chain mechanism | Supply change | Holder action | Phase |
|---|---|---|---|---|---|---|
| 1 | **Cash dividend** | Pay cash per share from reserve | Snapshot + Merkle entitlement + claim; or issuer batch transfer | No | Claim | v1 |
| 2 | **Interim/final dividend** | Same as cash dividend, different period/tax | Same | No | Claim | v1 |
| 3 | **Special dividend** | One-off cash distribution | Same | No | Claim | v1 |
| 4 | **Return of capital** | Cash distribution, different tax basis | Same, with tax metadata | No | Claim | v2 |
| 5 | **Stock dividend / bonus issue** | Give extra shares pro-rata | Mint bonus shares to treasury; snapshot + claim/airdrop | Yes (increase) | Claim | v1 |
| 6 | **Forward split** (e.g. 2:1) | More shares, lower price | Bonus issue of `(numerator-denominator)` per old share; snapshot + claim/airdrop | Yes (increase) | Claim | v1 |
| 7 | **Reverse split / consolidation** (e.g. 1:10) | Fewer shares, higher price | Successor token or conversion: burn `m` old → receive `n` new; freeze old after deadline | Yes (decrease) | Convert | v2 |
| 8 | **Rights issue** | Existing holders get right to buy new shares | Rights token pro-rata; subscribe by paying strike; receive new shares | Yes (increase) | Claim right + pay | v2 |
| 9 | **Bonus issue** | Same as stock dividend | Same as #5 | Yes | Claim | v1 |
| 10 | **Preferred dividend** | Fixed/periodic cash to preferred class | Cash dividend with class-specific terms | No | Claim | v2 |
| 11 | **Preferred → common conversion** | Convert preferred into common at ratio | Burn preferred, pay common from treasury/successor | Class shift | Convert | v2 |
| 12 | **Merger / acquisition** | Old shares become acquirer shares + cash | Successor token + conversion claim; old token frozen | Old token retired; successor issued | Convert | v2 |
| 13 | **Spin-off** | Distribute new entity shares pro-rata | New token minted to treasury; snapshot + claim/airdrop | New token supply | Claim | v2 |
| 14 | **Tender offer** | Holder sells at offer price | Issuer-funded bid on order book or contract escrow; pro-rata if oversubscribed | Yes if bought back/burned | Tender | v2 |
| 15 | **Buyback** | Issuer buys its own shares | Order book bid and/or contract escrow; burn or treasury | Yes (decrease if burned) | Sell/tender | v2 |
| 16 | **Redemption / call** | Issuer redeems shares at a price | Contract escrow; holder surrenders shares; cash paid | Yes (decrease) | Redeem | v2 |
| 17 | **Voting / proxy** | Governance decision | Snapshot + vote events; tally weighted by shares; quorum | No | Vote | v1 |
| 18 | **Name change** | Display/legal name change | New key-values on reissuance (`asset.displayName`) or successor token | No | None | v1 |
| 19 | **Symbol/ticker change** | Display change | Key-values (`asset.symbol`) or successor token; update market data | No | None | v1 |
| 20 | **Domicile/jurisdiction change** | Legal/regulatory change | Successor token; old token frozen/converted | No | Convert | v2 |
| 21 | **Share-class conversion** | Convert one class to another | Burn old class, pay new class at ratio | Class shift | Convert | v2 |
| 22 | **Warrant/option exercise** | Pay strike, receive shares | Separate warrant token; burn warrant + pay strike → new shares | Yes (increase) | Exercise | v2 |
| 23 | **Fractional cash-out** | Cash for fractional entitlements | Cash-in-lieu line item in a split/merger | No | Automatic/claim | v2 |
| 24 | **Delisting** | Stop trading, exit venue | Halt, cancel orders, redeem or convert to successor | Depends | Redeem/convert | v2 |
| 25 | **Liquidation / wind-down** | Distribute residual assets | Waterfall calculation off-chain; on-chain claims from a reserve | Yes (decrease) | Claim | out |
| 26 | **Stock loan / securities lending** | Temporary transfer | Needs collateral/borrow primitives | No | N/A | out |
| 27 | **Short selling / margin** | Leverage | Needs lending/margin engine | No | N/A | out |
| 28 | **Derivatives/options** | Synthetic exposure | Separate product, not equity | No | N/A | out |

Notes:

- A **forward split** can be implemented as a bonus issue. The old units do not
  change; the holder receives enough new units that each old unit becomes
  `numerator/denominator` units. This avoids a forced conversion.
- A **reverse split** cannot be implemented by distribution; it needs a burn or
  a successor token. Use a successor token for clean legal/accounting treatment.
- A **stock dividend** and a **bonus issue** are economically the same; keep
  separate action types only for reporting/tax labels.
- A **merger** can combine successor shares and cash. If the acquirer is on
  another chain, a custodian/bridge is required; not v1.
- A **tender offer** can be implemented with the order book if the issuer places
  a bid; for pro-rata oversubscription, use a contract escrow because the order
  book matches price-time, not pro-rata.

### 9.4 Mechanism A — issuer-signed batch distribution (v1 fallback)

For the first pilot, before the trustless claim engine is ready:

1. Issuer declares the action and commits the terms + record chainlength.
2. Registrar/issuer computes the holder list and entitlements off-chain from the
   snapshot.
3. Issuer submits a batch transaction (many outputs) paying each holder, or a
   single `CONTRACT_EVENT` that pays from the contract vault using an
   issuer-supplied payout list.
4. The action record includes a hash of the payout list and totals; the contract
   executor verifies `sum(payouts) <= reserve` and `payouts` match the committed
   root.
5. Reconciliation report maps each payout to a holder and tax line.

This is auditable but trusts the issuer/registrar for the entitlement
calculation. It is acceptable only as a pilot. The production design is
Mechanism B.

### 9.5 Mechanism B — snapshot + Merkle claim (production)

1. **Declare** the action with terms, record chainlength, ex chainlength, pay
   chainlength, total pool, legal-doc hash and issuer M-of-N signatures.
2. **Snapshot** the share token at the record chainlength. The snapshot service
   produces a canonical list of `(addressHash, amount)` and a Merkle root.
3. **Commit** the root, total and holder count on chain in the stock contract
   state. If the chain is not the legal register, also require the registrar's
   signature/hash over the same root.
4. **Fund** the pool: cash dividend in HKD-X/BIG, or new shares in the stock
   token, transferred to the contract vault before claims open. The executor
   checks the vault balance against the committed total.
5. **Claim**: a holder submits a `CONTRACT_EVENT` with `action=claim`, a Merkle
   proof, and a transaction signed by the entitled address. The event's
   beneficiary address must match the entitlement leaf. The executor:
   - verifies the proof against the committed root;
   - checks the nullifier `hash(actionId, addressHash)` is unused;
   - checks the vault has enough of the payout token;
   - records the nullifier and claim amount;
   - adds a payout to the synthetic payout transaction.
6. **Expire/complete**: after `claimDeadlineChainlength`, unclaimed amounts are
   either:
   - swept back to the issuer (escheatment/terms permit), or
   - kept claimable indefinitely (better for shareholder rights; requires a
     perpetual reserve), or
   - moved to a regulator/trust account.
   Record the choice in the action terms before declaration.

The Merkle tree is built over a canonical encoding:

```text
leaf = SHA256("equity-entitlement-v1" || actionId || addressHash || amountBaseUnits)
```

Use a domain-separated hash and sort leaves deterministically (by address hash)
to avoid ambiguity. Publish the tree/root and an off-chain proof service.

### 9.6 Mechanism C — successor token conversion (reverse split, merger)

A successor token is a new equity token (`newTokenId`) with:

```text
asset.class=equity
asset.successorOf=<oldTokenId>
asset.isin=<new ISIN if changed>
asset.decimals=<same as old unless legally changed>
asset.authorizedShares=<post-action authorized>
```

Conversion:

1. Declare the action with `oldTokenId`, `newTokenId`, ratio `m:n` and cash
   consideration (if any).
2. Mint/allocate the new token supply to the stock contract vault (or a
   conversion vault).
3. Freeze old-token transfers at the effective chainlength (policy
   `paused=true` or a dedicated `converting` flag).
4. Holder claims by sending `m` old shares to the conversion vault and receiving
   `n` new shares + cash-in-lieu/consideration.
5. After the deadline:
   - remaining old shares are frozen and cannot be transferred;
   - remaining new shares stay in the vault for late claims under the terms;
   - issuer/registrar publishes an unclaimed report.
6. Update `asset.predecessorOf`/market data; delist the old pair; list the new
   pair.

This is the cleanest model for reverse splits, mergers, share-class
conversions and domicile changes. It also avoids mutating holder UTXOs.

### 9.7 Action algorithms and formulas

Let `D = 10^decimals`, `B_h` = holder balance in base units at record date,
`S = sum(B_h)`.

#### Cash dividend

```text
gross_h = floor(B_h * dividendPerShare / D)
tax_h   = floor(gross_h * withholdingBps / 10000)
net_h   = gross_h - tax_h
sum(net_h) + sum(tax_h) <= dividendPool
```

- `dividendPerShare` is in settlement-token base units per whole share.
- The pool must be funded before claims open.
- Remainder (from floor) stays in the pool or is swept per terms.
- Tax is paid to a designated tax address/account or withheld off-chain; record
  the tax total and rate in the action.

#### Forward split / stock dividend / bonus issue

```text
ratio = numerator / denominator   (e.g. 2/1 for 2:1, 3/2 for 3:2)
newUnits_h = floor(B_h * (numerator - denominator) / denominator)
postUnits_h = B_h + newUnits_h
postSupply = sum(postUnits_h)   (<= S * numerator / denominator)
```

- Mint `sum(newUnits_h) + remainder` to the contract/treasury; distribute
  `newUnits_h` via claims/airdrop.
- The remainder handles indivisible units; keep it in treasury or pay
  cash-in-lieu.
- For a 2:1 split, a holder of 100 shares gets 100 new shares; total 200.
- Update market data with the split factor; adjust historical prices.

#### Reverse split / consolidation

```text
ratio = m / n   (m > n, e.g. 10/1 for 1-for-10)
oldRequired_h = m
newUnits_h = n
fractional_h = B_h mod m
cashInLieu_h = floor(fractional_h * pricePerOldShare / m)
```

- The holder must surrender `m` old units per `n` new units.
- If `B_h` is not a multiple of `m`, the remainder gets cash-in-lieu or is
  rounded down per the terms.
- Use a successor token; do not try to mutate old balances.

#### Rights issue

```text
rights_h = floor(B_h * rightsRatioNumerator / rightsRatioDenominator)
subscriptionCost_h = rightsExercised_h * subscriptionPrice
newShares_h = rightsExercised_h * sharesPerRight
```

- Issue a rights token pro-rata (or record a rights entitlement in the stock
  contract state).
- Holder exercises by burning rights + paying the strike into the vault.
- Unsubscribed rights expire or are allocated to a standby underwriter per the
  terms.
- New shares come from treasury or a new issuance, capped by authorized shares.

#### Merger

```text
newShares_h = floor(B_h * exchangeRatioNumerator / exchangeRatioDenominator)
cash_h = floor(B_h * cashPerOldShare / D)
```

- Successor token + cash consideration.
- If the acquirer is on another chain, use a custodian/escrow; the chain cannot
  atomically settle both legs.
- Old token frozen after the conversion deadline.

#### Spin-off

```text
newEntityUnits_h = floor(B_h * distributionRatioNumerator / distributionRatioDenominator)
```

- Mint/allocate the new entity token to the distribution vault; holders claim
  pro-rata.
- No old-share burn. The parent share price adjusts economically; update market
  data.

#### Tender offer / buyback

```text
tendered_h <= B_h
accepted_h = min(tendered_h, proRataShare_h)  if oversubscribed
cash_h = accepted_h * offerPrice / D
```

- Issuer funds an escrow.
- If using the order book, matching is price-time, not pro-rata; for a
  pro-rata tender, use a contract escrow with a tender window and deterministic
  allocation.
- Bought-back shares are burned or moved to treasury per the terms; update
  supply.

#### Redemption / call

```text
cash_h = redeemed_h * redemptionPrice / D
```

- Holder surrenders shares to the vault; issuer pays cash.
- Shares are burned/retired; supply decreases.
- Protect against partial redemption/oversubscription with a deterministic
  pro-rata rule.

#### Voting

```text
weight_h = B_h at snapshot
votePower = sum(weight_h for votes for proposal)
quorum = sum(weight_h for all votes) / totalEligible >= threshold
```

- Proposals are declared with a hash of the resolution text and a voting
  window.
- Votes are signed by the holder; record choice + weight + nullifier.
- Results are advisory or binding per the legal terms; the chain does not
  enforce the underlying corporate decision beyond recording it.
- Protect against vote buying? Off-chain legal/regulatory issue; on-chain
  transparency helps.

#### Name/symbol change

- `Token.tokenname` cannot change on reissuance. Use:
  - `asset.displayName` and `asset.symbol` key-values, with clients preferring
    them; and/or
  - a successor token for a legal name/ISIN change.
- Update market data and delist/relist the pair if the ticker changes.
- Keep a mapping in `asset.successorOf`/`predecessorOf`.

#### Fractional cash-out

- A split/merger may create fractional remainders. Pay `cashInLieu` from a
  designated reserve; record it as a separate entitlement line.
- If cash-in-lieu is not funded, the action cannot complete; fail closed.

#### Tax withholding

- The action declares `grossPool`, `withholdingBps`, `netPool`, `taxPool` and a
  tax authority address.
- The contract enforces `grossPool = netPool + taxPool` and pays both.
- Tax rates are determined off-chain by investor jurisdiction/status; the chain
  records the totals, not the PII.

### 9.8 Record date, ex-date and finality

- Use **reward chainlength**, not DAG height, for record/ex/pay dates. Chainlength
  is the confirmation/finality axis (`docs/technical.md`).
- `at-declaration` mode: record chainlength = the chainlength of the beacon that
  confirms the declaration. Trading halts immediately. Simplest and deterministic.
- `scheduled` mode: record chainlength is in the future. The stock contract
  executor must run at that chainlength even if no holder submits an event.
  Options:
  - extend the contract engine to tick stock contracts every beacon, or
  - require a registrar-submitted `snapshot` event at/after the record
    chainlength, with a validity window.
  Do not rely on an event that may never be submitted for a legally binding
  record date.
- Snapshot must be taken before any output confirmed at/after the record
  chainlength. Use an as-of query (§10), not the current open-output set, unless
  the record date is the declaration point.
- External payouts (bank, tax, registrar) wait for `FINALIZED` plus a safety
  margin. On-chain claims can start after the action is confirmed, but a reorg
  must roll them back.

Reorg rules:

- A corporate action's status and entitlements are derived from confirmed
  chainlength. If a reorg unconfirms the declaration, the action reverts.
- Claims recorded in a reorged block are reverted; nullifiers and payouts must
  roll back atomically with the contract result.
- Never send an irreversible external payment before finality.
- Test a reorg across the record date and a claim block.

### 9.9 Conservation invariants

These become tests and, where possible, consensus/executor checks:

1. **Share supply:** `authorized >= issued = circulating + treasury + vault +
   unclaimed entitlements + burned`.
2. **Forward split:** `postSupply = preSupply * numerator / denominator` with
   only the deterministic rounding remainder in treasury.
3. **Reverse split / merger:** `newSupply = oldSupply * n / m` (or the declared
   exchange ratio) plus cash-in-lieu; old shares are burned/frozen exactly.
4. **Cash dividend:** `sum(net) + sum(tax) + unclaimed + expiredSweep =
   fundedPool`; no mint.
5. **Stock dividend:** new shares paid + unclaimed = minted bonus; no other
   supply change.
6. **Rights:** rights issued = entitled; subscriptions <= rights; new shares =
   subscriptions * sharesPerRight; strike cash = subscriptions * price.
7. **Tender/buyback:** accepted shares + refunded = tendered; cash paid =
   accepted * price; bought shares are burned or treasury-accounted.
8. **Claim uniqueness:** each `(actionId, addressHash)` nullifier is spent at
   most once.
9. **Order-book conservation:** no payout to a blocked address; no matching
   across a halt; escrowed value is conserved (existing `assertPayoutConservation`).
10. **No negative balances / no overflow:** use `BigInteger` for all
    entitlement math; reject amounts outside `long` before order-book use.

---

## 10. Snapshot and entitlement engine

This is the main new infrastructure. Without it, dividends/splits are
off-chain spreadsheets with an on-chain hash.

### 10.1 As-of holder query

Need: "all unspent outputs of `tokenId` as of reward chainlength `H`, grouped by
address."

Options:

| Option | How | Pros | Cons |
|---|---|---|---|
| **A. Join current `outputs` to `blocks`** | output created at `blockhash` height/chainlength ≤ H and not spent at ≤ H | No schema change | Expensive for large sets; chainlength not directly on `outputs`; reorg-sensitive |
| **B. Add `createdchainlength` / `spentchainlength` to `outputs`** | set on creation/spend; index `(tokenid, createdchainlength, spentchainlength)` | Fast as-of query; auditable | DB migration; update create/spend/unconfirm paths |
| **C. Snapshot table at record date** | compute once, store `(actionId, addressHash, amount, root)` | Small, fast claims; reproducible | Requires a correct source query; still needs A/B to compute |
| **D. Registrar-supplied list** | registrar signs a list/root | Matches legal register | Trusts registrar; verify against chain where possible |

**Recommendation:** B + C. Add chainlength columns to `outputs`, build an index,
compute the snapshot once, store the entitlement table and Merkle root. Use D as
an additional signature when the chain is not the legal register.

Schema sketch:

```sql
-- optional columns on outputs
ALTER TABLE outputs ADD COLUMN createdchainlength BIGINT;
ALTER TABLE outputs ADD COLUMN spentchainlength BIGINT;
CREATE INDEX outputs_token_chainlength_idx
  ON outputs (tokenid, createdchainlength, spentchainlength);

CREATE TABLE equity_snapshot (
  actionid        TEXT PRIMARY KEY,
  tokenid         TEXT NOT NULL,
  recordchainlength BIGINT NOT NULL,
  blockhash       BYTEA,
  holder_count    BIGINT NOT NULL,
  total_amount    NUMERIC NOT NULL,
  merkle_root     TEXT NOT NULL,
  registrar_sig   TEXT,
  createdtime     BIGINT NOT NULL
);

CREATE TABLE equity_entitlement (
  actionid        TEXT NOT NULL,
  addresshash     TEXT NOT NULL,
  address         TEXT,              -- optional, privacy-sensitive
  amount          NUMERIC NOT NULL,
  proof           TEXT,              -- JSON array of sibling hashes
  claimed         BOOLEAN NOT NULL DEFAULT FALSE,
  claimblockhash  BYTEA,
  claimtxhash     BYTEA,
  PRIMARY KEY (actionid, addresshash)
);

CREATE TABLE equity_corporate_action (
  actionid        TEXT PRIMARY KEY,
  tokenid         TEXT NOT NULL,
  actiontype      TEXT NOT NULL,
  sequence        BIGINT NOT NULL,
  status          TEXT NOT NULL,
  recordchainlength BIGINT,
  effectivechainlength BIGINT,
  paychainlength  BIGINT,
  terms_hash      TEXT NOT NULL,
  legal_doc_hash  TEXT,
  issuer_sigs     TEXT,
  gross_pool      NUMERIC,
  net_pool        NUMERIC,
  tax_pool        NUMERIC,
  payout_tokenid  TEXT,
  successor_tokenid TEXT,
  createdtime     BIGINT NOT NULL,
  updatedtime     BIGINT NOT NULL
);
```

### 10.2 Snapshot algorithm

1. Determine `H = recordChainlength`.
2. Query all outputs with `tokenid`, `createdchainlength <= H`, and
   (`spentchainlength IS NULL OR spentchainlength > H`), `confirmed=true`.
3. Group by `toaddress` (and multisig display address if applicable).
4. Compute `total = sum(amount)`; assert `total == circulatingSupplyAt(H)`.
5. Sort by `addressHash`; build leaves:
   `leaf = SHA256("equity-entitlement-v1" || actionId || addressHash || amount)`.
6. Build a Merkle tree; store root, total, holder count and proof data.
7. Optionally require the registrar's signature over `(root, total, H)`.
8. Commit the root/total/holder count in the stock contract state.

Edge cases:

- Multisig outputs: the "holder" is the multisig address; claims must be signed
  by the M-of-N set.
- Change outputs and dust: group by address; do not include unconfirmed outputs.
- Escrowed order funds: shares in an open order are held by the order escrow
  address or burned into the order. Decide whether the beneficial owner or the
  escrow counts at record date. Recommendation: **the order's beneficiary is
  entitled**, not the escrow; the snapshot must include escrowed order shares
  attributed to the beneficiary. This needs an explicit query of open orders at
  `H` and a rule for orders that match during the record window.
- Treasury/contract vault shares: exclude from entitlements; they are not
  circulating. Keep them in a separate `treasury` bucket.
- Locked/staked shares: if a staking/lending product exists, define entitlement.

### 10.3 Claim validation

A claim event includes:

```json
{
  "v": 1,
  "action": "claim",
  "actionId": "...",
  "addressHash": "...",
  "amount": "100",
  "proof": ["...", "..."],
  "payoutTokenId": "...",
  "nonce": "holder-chosen"
}
```

The executor:

1. Parses and schema-validates.
2. Checks the action is `ENTITLED`/`SETTLING` and not expired.
3. Checks the beneficiary address hash equals `addressHash`.
4. Verifies the Merkle proof against the committed root.
5. Checks the nullifier is unused.
6. Checks the vault/pool has enough payout token.
7. Records the claim and adds the payout to the synthetic transaction.
8. Emits a `FINALIZED` webhook after confirmation.

The claim transaction must be signed by the holder's key. The payout script is
taken from the holder's input (as the prediction executor does), so the payout
goes to an address the holder controls.

### 10.4 Scale and performance

- A 100k-holder snapshot is ~100k rows and a Merkle tree of ~100k leaves; build
  off-chain, commit the root, store proofs on demand.
- The as-of query must be indexed; do not scan all outputs per action.
- Cache `addressHash -> entitlement` proofs; serve via API.
- Limit claim event size (proof depth) and rate-limit.
- If the holder set is too large for one action, split distributions by
  tranche/root; each tranche is independently claimable.

---

## 11. Consensus and implementation mapping

### 11.1 New core models

`bigtangle-core/src/main/java/net/bigtangle/core/`:

- `EquityProfile.java` — parse/validate the `asset.class=equity` key-values.
- `EquityActionType.java` — enum of action types (stable ordinals; persisted by
  name in action JSON).
- `CorporateAction.java` — typed action payload with `toByteArray`/`parse`,
  canonical JSON for `offerSystem`.
- `Entitlement.java` — leaf/proof model and canonical hashing.
- `EquityPolicy.java` — if generalizing `StablecoinPolicy`, an `AssetPolicy`
  base with `assetClass`.
- `SuccessorLink.java` — optional helper for `successorOf`/`predecessorOf`.

Do not change `Token` serialization. If a new enum is needed, append it and keep
ordinals stable.

### 11.2 Server / handlers

`bigtangle-servercore/src/main/java/net/bigtangle/server/equity/` (new):

- `EquityIssuanceHandler` — token-creation pre-confirm checks: profile,
  authorized supply, mint eligibility.
- `EquityPolicySupport` / generalized `AssetPolicySupport` — latest policy,
  eligibility, pause/halt/lock-up.
- `EquityTransferHandler` — or extend `StablecoinTransferHandler` to handle
  both asset classes (one handler per `BLOCKTYPE_TRANSFER`).
- `EquityOrderSupport` — lot/tick/price band/halt checks shared by order open
  and matching.
- `StockConfig.java` — parse the stock contract's key-values.
- `StockState.java` — checkpoint state: balances/actions/entitlements/claims.
- `StockContractExecutor.java` — deterministic corporate-action engine,
  registered under `net.bigtangle.server.service.StockContract`.
- `StockContractRegistrar.java` — `@PostConstruct` registration with
  `ContractExecutorRegistry`.
- `EquityProjectionService` — write `equity_corporate_action`,
  `equity_snapshot`, `equity_entitlement`, `equity_claim` rows from events.
- `EquitySnapshotService` — as-of query, Merkle tree, proofs.
- `EquityReconciliationService` — supply, pool, claim and tax reconciliation.

Existing classes to modify:

- `ServiceBaseCheck`:
  - `checkFullTokenSolidity` → call `EquityIssuanceHandler` after the existing
    token checks;
  - `checkFullOrderOpenSolidity` → equity lot/tick/halt checks;
  - `checkFullTransferSolidity` / `checkFullTypeSpecificSolidity` → route
    through the generalized asset-policy handler;
  - `checkFullContractEventSolidity` → ensure stock events target a valid stock
    contract and are shape-valid (deep validation in the executor).
- `ServiceBaseOrder`:
  - `stablecoinOrderEligible` → generalize to `assetOrderEligible`;
  - matching must skip halted pairs and ineligible beneficiaries;
  - payout/cancel refunds must not pay blocked addresses.
- `TokenCreationHandler.checkPreConfirm` → call both stablecoin and equity mint
  eligibility (or a shared `AssetPolicySupport.mintOutputsEligible`).
- `StablecoinPolicySupport` / `StablecoinTransferHandler` → generalize to
  `AssetPolicySupport` / `AssetPolicyTransferHandler`, or add equity branches.
- `BlockTypeHandlerRegistry` / `ContractExecutorRegistry` → register the stock
  executor; remember one handler per block type.
- `ServiceBaseConfirmation` — ensure stock contract results/claims are
  confirmed/unconfirmed with the same reorg handling as prediction contracts.

### 11.3 Chain params and registration

On `L1-order` (recommended v1):

- `l1-order-server/src/main/java/net/bigtangle/layer1/params/OrderMatchL1Params.java`
  and `OrderMatchL1TestParams.java`:
  - add `BLOCKTYPE_CONTRACT_EVENT`, `BLOCKTYPE_CONTRACTEVENT_CANCEL`;
  - add `BLOCKTYPE_USERDATA` if equity attestations/disclosures need it;
  - keep `BLOCKTYPE_TOKEN_CREATION`, `ORDER_OPEN`, `ORDER_CANCEL`,
    `STABLECOIN_POLICY`.
- `l1-order-server/.../layer1/handler/Layer1HandlerConfiguration.java`:
  - register `ContractEventHandler` / `ContractEventCancelHandler` (copy the
    prediction/contract-chain handler);
  - register the generalized transfer/issuance handlers;
  - register `StockContractRegistrar`.
- `l1-order-server/.../server/DispatcherController.java`:
  - add the equity API endpoints (§12);
  - add admin/registrar endpoints behind a separate auth scope.
- `OrderMatchL1NetworkConfiguration` / test config:
  - add an `equity.active` flag and activation height.

If a dedicated `l1-stock-server` is chosen:

- Copy the `l1-order-server` structure; `StockL1Params` chainId `stock`;
- Include order-book types + contract-event types + policy + UserData;
- Reuse the same executor and handlers;
- Add settlement-cash issuance/bridge before listing.

### 11.4 Store and schema

`bigtangle-servercore/.../store/`:

- `BlockStoreInterface`:
  - `getOutputsAsOf(tokenid, chainlength)` (new);
  - `insertEquityAction`, `updateEquityActionStatus`, `getEquityAction`,
    `listEquityActions`;
  - `insertEquitySnapshot`, `getEquitySnapshot`;
  - `insertEntitlements`, `getEntitlement`, `markClaimed`, `countClaims`;
  - `getEquitySupply`, `getTreasuryBalance`, `getVaultBalance`.
- `PostgreSQLFullBlockStore` / `DatabaseFullBlockStoreBase`:
  - new tables and indexes from §10.1;
  - `outputs.createdchainlength` / `spentchainlength` maintenance;
  - `equity_*` tables;
  - reorg-safe updates: on unconfirm, reverse `spentchainlength` and claim rows.
- Keep v1 compatible with `UserData` rows for action records if a table
  migration must wait; but do not rely on `UserData` for the entitlement set.

### 11.5 Wallet and client

`bigtangle-core/src/main/java/net/bigtangle/wallet/Wallet.java` (and the
`../wallet` client):

- `createEquityToken(...)` — wraps `createToken` with the equity key-values,
  decimals, authorized supply and domain.
- `createEquityPolicyTransaction(...)` — build a policy update; callers add
  M-of-N signatures.
- `createCorporateActionTransaction(...)` — build a `ContractEventInfo` with the
  action JSON and fee; callers add issuer signatures.
- `claimCorporateActionTransaction(...)` — build a claim event with Merkle proof
  and holder signature.
- `subscribeRightsTransaction(...)` — burn rights + pay strike in one event.
- `convertSharesTransaction(...)` — burn old shares and claim successor shares.
- `getEquityPortfolio(...)` — balances, actions, entitlements, claims.

Signing modes: non-custodial (wallet signs), relay (API submits), custodial
(treasury/registrar only, HSM/MPC). Never put issuer keys in the client.

### 11.6 Notifications

Reuse `notify-worker`:

- Event types: `EQUITY_ACTION_DECLARED`, `EQUITY_ACTION_SNAPSHOTTED`,
  `EQUITY_ACTION_ENTITLED`, `EQUITY_CLAIM_PAID`, `EQUITY_ACTION_COMPLETED`,
  `EQUITY_ACTION_CANCELLED`, `EQUITY_ACTION_FAILED`.
- HMAC, at-least-once, `FINALIZED` only.
- Payload includes `actionId`, `tokenId`, `actionType`, `status`, `chainlength`,
  `txHash`, `totals`, and opaque references. No PII.
- Do not add a second webhook system.

---

## 12. API surface

### 12.1 Issuer / registrar (privileged)

```text
POST /v1/equity/assets
  create token/profile (issuer, ISIN, class, authorized supply, decimals, domain)

GET  /v1/equity/assets/{assetId}
GET  /v1/equity/assets/{assetId}/supply
GET  /v1/equity/assets/{assetId}/holders        (privacy-limited/aggregate)

POST /v1/equity/assets/{assetId}/issue
  { amount, to, reference, legalDocHash, signatures }

POST /v1/equity/assets/{assetId}/policy
  { paused, tradingHalted, mode, listRoot, lockupUntil, version, signatures }

POST /v1/equity/assets/{assetId}/corporate-actions
  { type, sequence, recordChainlength, effectiveChainlength, payChainlength,
    ratio, cashPerShare, currencyTokenId, grossPool, withholdingBps,
    successorTokenId, legalDocHash, terms, signatures }

GET  /v1/equity/assets/{assetId}/corporate-actions
GET  /v1/equity/assets/{assetId}/corporate-actions/{actionId}
GET  /v1/equity/assets/{assetId}/corporate-actions/{actionId}/entitlements
GET  /v1/equity/assets/{assetId}/corporate-actions/{actionId}/claims

POST /v1/equity/assets/{assetId}/corporate-actions/{actionId}/snapshot
  { registrarSignature? }

POST /v1/equity/assets/{assetId}/corporate-actions/{actionId}/cancel
  { reason, signatures }
```

### 12.2 Holder

```text
GET  /v1/equity/assets/{assetId}/accounts/{address}/balance
GET  /v1/equity/assets/{assetId}/accounts/{address}/history
GET  /v1/equity/assets/{assetId}/accounts/{address}/actions
GET  /v1/equity/assets/{assetId}/accounts/{address}/entitlements
GET  /v1/equity/assets/{assetId}/accounts/{address}/claims

POST /v1/equity/assets/{assetId}/corporate-actions/{actionId}/claim
  { proof, amount, payoutTokenId, signedTx? }

POST /v1/equity/assets/{assetId}/corporate-actions/{actionId}/vote
  { choice, signedTx? }

POST /v1/equity/assets/{assetId}/corporate-actions/{actionId}/subscribe
  { rightsAmount, signedTx? }

POST /v1/equity/assets/{assetId}/corporate-actions/{actionId}/convert
  { oldAmount, signedTx? }
```

### 12.3 Market / public

```text
GET  /v1/equity/markets
GET  /v1/equity/markets/{pair}/orderbook
GET  /v1/equity/markets/{pair}/trades
GET  /v1/equity/markets/{pair}/ticker
GET  /v1/equity/assets/{assetId}/actions/{actionId}   (public status)
```

### 12.4 Operational requirements

- Idempotency keys on all writes; store `(requestId, actionId, txHash, status)`.
- Issuer endpoints use mTLS/API keys and a separate auth scope from holders.
- Holder endpoints require a wallet signature over the request or a signed
  transaction.
- Rate limits, audit logs, four-eyes approval for issuance/splits/mergers.
- Never trust client-supplied decimals, symbol, supply or entitlement amount;
  resolve from the chain/registry.
- Return unsigned transactions for non-custodial signing; never log private keys
  or full proofs unnecessarily.

---

## 13. Security and threat model

| Threat | Impact | Control |
|---|---|---|
| Issuer key compromise | Unauthorized mint/split/dividend | M-of-N HSM, separation of duties, per-epoch caps, anomaly alerts, timelock for large actions |
| Over-issuance beyond authorized | Dilution/fraud | On-chain authorized-supply check, total-supply reconciliation, independent audit |
| Fake entitlement / forged proof | Theft from dividend pool | Merkle root committed on chain, domain-separated leaves, proof verification, nullifiers |
| Double claim | Pool drained | Nullifier per `(actionId, addressHash)`, atomic state update, reorg-safe rollback |
| Replay of action/claim | Duplicate action/payout | `actionId` includes sequence/terms; chain ID in hash; nullifiers; finality gate |
| Reorg after payout | Inconsistent external records | Wait for finality before external payout; rollback claims with contract result; reconciliation |
| Order-book bypass of policy | Blocked address trades | `checkPreConfirm` on order open/matching/payout/cancel; not just transfers |
| Trading halt bypass | Trading during record date | Consensus-enforced halt in order open + matching, not API-only |
| Dividend pool insolvency | Unpaid entitlements | Fund vault before claims; executor checks balance; fail closed; reserve attestation |
| Wrong snapshot (escrow/treasury) | Misallocation | Explicit snapshot rules; exclude treasury; attribute escrow to beneficiary; reconcile total |
| Registrar/issuer lying about holders | Wrong entitlements | Verify against as-of chain state; require registrar signature; dispute process |
| Price/quantity overflow | Incorrect matching | `BigInteger` math, bounds checks before `long` |
| Privacy leak | Holder addresses exposed | Hashed addresses/Merkle roots, permissioned queries, no PII on chain |
| DoS via huge proof/claim | Block/resource exhaustion | Proof depth/size limits, rate limits, per-action claim caps, fee |
| Successor token confusion | Users trade wrong token | Freeze old token, delist old pair, explicit `successorOf`, UI warnings |
| Upgrade/proxy risk | Rule changes | No proxy in v1; new token/contract for changes; audited release |
| Cross-chain misrepresentation | Users think shares moved | No bridge; explicit "same chain only" UI/disclosure |

Additional controls:

- Independent reserve/custody attestations for dividend and treasury accounts.
- Reconciliation jobs: supply vs outputs, pool vs claims, tax vs withheld.
- Bug bounty and external audit before any real-money pilot.
- Incident runbooks: over-issuance, double claim, pool shortfall, key compromise,
  chain halt, reorg, registrar outage, sanctions hit.
- Circuit breakers: pause issuance, pause transfers, halt trading, pause claims,
  freeze asset, each with an owner and tested procedure.

---

## 14. Testing and acceptance

### 14.1 Unit / property tests

- Equity profile parse/validate: required fields, decimals, authorized supply,
  transfer-restricted/allowlist consistency.
- Reissuance: authorized-supply cap, tokenstop behavior, issuer signatures,
  metadata updates.
- Policy: allowlist/denylist, pause, halt, lock-up, eligible/ineligible
  input/output, order open/matching/payout.
- Order rules: lot, tick, price band, overflow, halted pair.
- Corporate-action state machine: valid/invalid transitions, idempotency,
  cancellation, expiry.
- Ratio math: forward split, reverse split, stock dividend, rights, merger,
  rounding/cash-in-lieu, tax withholding.
- Merkle: leaf encoding, root, proof verify/reject, duplicate leaves, ordering.
- Nullifiers: double claim rejected, reorg rollback.
- Conservation property tests: supply, pool, claims, tax.

### 14.2 Integration / end-to-end

On a local/testnet chain with real beacons and finality:

1. Create equity token + stock contract; issue initial supply.
2. Transfer between eligible holders; reject ineligible/blocked addresses.
3. Place/cancel/match orders; verify atomic DvP and fees.
4. Halt trading; verify new orders are rejected and matching stops.
5. Declare a cash dividend; snapshot; fund pool; claim; verify payout, tax and
   reconciliation.
6. Declare a 2:1 forward split; mint bonus; claim/airdrop; verify supply and
   post-split balances.
7. Declare a 1:10 reverse split; create successor; convert; freeze old; verify
   supply and unclaimed handling.
8. Rights issue: distribute rights; subscribe; receive shares; expire
   unsubscribed rights.
9. Merger: successor + cash; convert; verify old token frozen and consideration.
10. Spin-off: new token claim; no old burn.
11. Tender/buyback: escrow, pro-rata, burn/treasury.
12. Voting: snapshot, weighted votes, quorum, result.
13. Name/symbol change: display/metadata and market-data update.
14. Delisting: halt, cancel/refund, redeem/convert.
15. Reorg across record date and claim; verify rollback and replay.
16. Restart a node mid-action; verify deterministic recomputation.
17. Webhook delivery: `FINALIZED` only, HMAC, retries, ordering.

### 14.3 Adversarial tests

- Forged Merkle proof, wrong action ID, wrong address, wrong amount.
- Replay a claim in a different block/chain.
- Claim after deadline/after cancellation.
- Issuer signature threshold not met; unauthorized action.
- Over-issue beyond authorized; mint to blocked address.
- Match/payout an order through a blocked beneficiary.
- Transfer during pause/halt; order during halt.
- Overflow/large amounts; zero/negative values; malformed JSON.
- Huge holder set/proof; claim spam.
- Successor token with wrong ratio/decimals/supply.
- Dividend pool underfunded/overfunded.
- Treasury/escrow snapshot edge cases.

### 14.4 Performance

- Snapshot 100k/1M outputs; measure query and tree build.
- Claim throughput; proof verification cost; DB index effectiveness.
- Order-book matching with many equity orders; price scaling.
- Reorg rollback of a large entitlement set.

### 14.5 Definition of done (v1)

- Equity token and stock contract issues/transfers/trades on testnet.
- Policy enforcement covers transfer, order open/cancel/matching, issuance.
- Cash dividend and forward split work end-to-end with claim + reconciliation.
- Voting works with weighted snapshot.
- Reorg and restart tests pass.
- No double claim, no over-issue, no policy bypass in adversarial tests.
- Registrar/legal sign-off; external audit of consensus/executor changes.
- Monitoring, alerts and runbooks in place.
- Documented open decisions and deferred actions (reverse split, rights, merger,
  etc.).

---

## 15. Rollout and milestones

`M0` = legal/product decisions and registrar contact. Durations are rough; a
regulated production launch is gated by counsel and audit, not by engineering
alone.

| Phase | Duration | Deliverables | Exit gate |
|---|---|---|---|
| **M0 — Legal/product** | 2–4 weeks | Legal model (A/B/C), issuer/registrar, jurisdiction, licence/exemption, share class, privacy model | Signed legal memo; registrar integration plan |
| **M1 — Asset + issuance** | 4–6 weeks | `EquityProfile`, `EquityIssuanceHandler`, equity token creation, supply/authorized checks, read APIs, wallet builder | Testnet issuance/transfer; supply reconciliation |
| **M2 — Compliance + trading** | 4–6 weeks | Generalized `AssetPolicy`, transfer/order enforcement, halt/lot/tick, listing, market data | Adversarial bypass tests pass; halt/lot/tick enforced |
| **M3 — Snapshot + cash dividend + forward split** | 6–8 weeks | As-of query/index, snapshot service, Merkle entitlements, claim engine, dividend/split actions, reconciliation | End-to-end dividend and 2:1 split on testnet with reorg tests |
| **M4 — Reverse split + successor conversion** | 4–6 weeks | Successor token, freeze/convert, cash-in-lieu, market-data adjustment, delisting/relisting | 1:10 reverse split end-to-end; old token frozen |
| **M5 — Rights, merger, spin-off, tender, voting** | 8–12 weeks | Rights token/subscription, merger conversion, spin-off claim, tender/buyback escrow, voting | Each action type end-to-end; legal sign-off |
| **M6 — Production pilot** | 4–6 weeks | One issuer/one share class, registrar integration, monitoring, audit, incident drills | Pilot with limited holders; regulator/registrar approval |
| **M7 — GA / dedicated chain (optional)** | — | Scale, additional issuers, `l1-stock-server` if required | Production readiness review |

Activation:

- Testnet activation height first; run all integration tests.
- Production activation height with a coordinated validator upgrade.
- Feature flag `equity.active`; reject equity issuance/contracts before the
  height.
- Rollback plan: disable new actions, halt trading, keep claims/redemptions
  available; never roll back a finalized distribution.

---

## 16. Operations and observability

Metrics:

- Supply per token: authorized, issued, circulating, treasury, vault, unclaimed,
  burned.
- Corporate actions by type/status; time in each state.
- Snapshot holder count, total, build time, root mismatch.
- Claims: count, amount, failures, double-claim attempts, proof rejects.
- Dividend pool vs paid + unclaimed + tax.
- Order book: orders, trades, halts, rejected orders by rule.
- Finality latency, reorg depth, contract result rollbacks.
- Webhook delivery rate/lag/failures.
- Policy: blocked addresses, pauses, halts, lock-ups.

Dashboards:

- Supply vs reserve vs registrar statement.
- Action pipeline (declared → snapshot → entitled → settling → completed).
- Claim progress by action.
- Trading halt/auction status.
- Tax withholding totals.

Alerts:

- Supply mismatch; unbacked dividend pool; claim failure streak; root mismatch;
  finality stall; reorg across a record date; unauthorized action signature;
  large issuance; policy bypass attempt; registrar webhook failure.

Runbooks:

- Declare/cancel an action; snapshot a token; fund a pool; resolve a claim
  dispute; handle a shortfall; rotate issuer keys; freeze/seize; reorg recovery;
  delist/relist; tax reporting; regulator request.

---

## 17. Open decisions

1. **Chain placement:** `L1-order` v1 vs dedicated `l1-stock-server` vs
   `L1-evm`. Recommendation: `L1-order` v1 with a pluggable module.
2. **Legal model:** direct registered holder vs beneficial owner via
   registrar/custodian. Recommendation: B until counsel says A.
3. **Chain register authority:** is the chain canonical or a mirror?
4. **Snapshot source:** as-of chain query vs registrar-supplied root. Can be
   both; decide which is authoritative.
5. **Forward split mechanism:** bonus issue vs successor token. Recommendation:
   bonus issue for forward splits; successor for reverse splits/mergers.
6. **Claim model:** issuer batch distribution (v1 pilot) vs Merkle claim
   (production). Recommendation: build the claim engine early; use batch only
   for a pilot.
7. **Cash dividend token:** HKD-X vs BIG vs fiat off-chain. Recommendation:
   HKD-X on the same chain; fiat only via registrar/PSP.
8. **Trading model:** continuous order book vs auctions/market maker; price
   bands; short selling/margin. Recommendation: continuous book with halts and
   no shorting in v1.
9. **Privacy:** public holder register vs hashed/Merkle commitments vs
   permissioned registrar queries.
10. **Name/symbol change:** key-value display override vs successor token.
11. **Policy block type:** generalize `StablecoinPolicy` under the existing
    block type vs append `BLOCKTYPE_ASSET_POLICY`. Decide before the stablecoin
    feature ships.
12. **Registrar integration:** API, file transfer, or on-chain signature; who
    operates it.
13. **Fees:** who pays `bc` for issuance/claims; issuer-sponsored transactions
    vs holder-paid.
14. **Cross-chain:** explicitly out of scope until a bridge/custodian is chosen.
15. **Tax:** on-chain withholding vs off-chain registrar/tax service; who is
    the withholding agent.

---

## 18. Appendix — worked examples

### 18.1 2:1 forward split

- Pre-action: 1,000,000 shares held by 500 holders; `decimals=0`.
- Action: `FORWARD_SPLIT`, numerator=2, denominator=1, record chainlength H.
- Bonus units: `1,000,000 * (2-1)/1 = 1,000,000`.
- Mint 1,000,000 new shares to the stock contract vault.
- Snapshot at H: holder A has 1,000 shares.
- Entitlement: A gets `floor(1000 * 1 / 1) = 1,000` bonus shares.
- A claims 1,000; post-action balance = 2,000.
- Post supply = 2,000,000. Price per share should halve economically; market
  data applies a 2:1 adjustment factor.

### 18.2 Cash dividend

- 1,000,000 shares; dividend HKD 0.10 per share; pool = HKD 100,000.
- Settlement token HKD-X, decimals=2; `dividendPerShare = 10` cents.
- Holder A has 1,000 shares: gross = `1000 * 10 / 1 = 10,000` cents = HKD 100.
- Withholding 10%: tax = 1,000 cents; net = 9,000 cents = HKD 90.
- Pool pays net + tax = 100,000 cents; remainder from floor stays in pool.
- A claims HKD 90; tax authority receives HKD 10; reconciliation:
  `sum(net) + sum(tax) + unclaimed + expired = 100,000`.

### 18.3 1-for-10 reverse split

- Pre-action: 10,000,000 shares; holder A has 1,005 shares.
- Action: `REVERSE_SPLIT`, old:new = 10:1, successor token `NEW`.
- Conversion: A surrenders `1,000` old shares, receives `100` new shares.
- A's remaining 5 old shares: cash-in-lieu at the declared price, or rounded
  down per terms (recommend cash-in-lieu).
- Old token frozen after the deadline; new token listed; supply = 1,000,000
  (assuming all holders convert; unclaimed new shares stay in the vault).

### 18.4 Rights issue

- 1,000,000 shares; 1 right per 2 shares; subscription price HKD 5; 1 right
  buys 1 new share.
- Holder A has 1,000 shares → 500 rights.
- A exercises 500 rights, pays HKD 2,500, receives 500 new shares.
- New supply increases by 500,000 (if fully subscribed); unsubscribed rights
  expire or go to the underwriter per terms.
- Rights token supply = 500,000; each right is burned on exercise.

### 18.5 Merger

- Acquirer `ACQ`; target `TGT`; exchange ratio 0.5 ACQ per TGT + HKD 1 cash per
  TGT.
- Holder A has 1,000 TGT → 500 ACQ + HKD 1,000.
- TGT frozen at effective chainlength; conversion vault holds ACQ + cash.
- Claim: burn 1,000 TGT, receive 500 ACQ + HKD 1,000.
- If ACQ is on another chain, use a custodian/escrow; not atomic.

### 18.6 Voting

- Snapshot: 1,000,000 eligible shares.
- Proposal: elect director; voting window 7 days; quorum 50%.
- Holder A with 1,000 shares votes "FOR"; weight 1,000.
- Tally: FOR 600,000, AGAINST 300,000, abstain 100,000; quorum 100% (if all
  voted); result recorded; binding/advisory per legal terms.

---

## 19. Summary of what to build first

1. `EquityProfile` + `EquityIssuanceHandler` + equity token creation/read APIs.
2. Generalize the stablecoin policy into `AssetPolicy`; enforce transfer,
   order open, matching and payouts.
3. Add `CONTRACT_EVENT` to `L1-order`; register `StockContractExecutor`.
4. Build the as-of snapshot query + `equity_snapshot`/`equity_entitlement`
   tables + Merkle service.
5. Implement cash dividend and 2:1 forward split with claims and reconciliation.
6. Add voting.
7. Harden: reorg tests, adversarial tests, audit, monitoring, legal sign-off.
8. Then reverse split/successor, rights, merger, spin-off, tender, redemption.

The invariant to keep in mind throughout: **the chain may move value, but it
must never create a share, a dividend or a claim that the issuer did not
authorize, that the holder is not entitled to, or that has already been paid.**
