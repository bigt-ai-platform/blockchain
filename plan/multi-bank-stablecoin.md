# Multi-Bank and Multi-Company Fiat-Backed Stablecoins

Status: **Draft design only. No code, deployment or consensus change in this
document.** Implementation requires bank partner agreements, licensing review,
and explicit operator approval for any consensus additions and fresh-genesis
rollout.

> **2026-12-27 update:** `Layer0Params` now allows
> `BLOCKTYPE_TOKEN_CREATION` and `BLOCKTYPE_STABLECOIN_POLICY`. This plan still
> targets `L1-order` first and adds no L0 stablecoin vault, redeem or
> attestation block; L0 can host stablecoin token/policy blocks if operators
> choose a fresh-genesis L0 issuance.

Related plans:

- [`plan/hkd.md`](hkd.md): Track B native HKD issuance, reserve attestation and
  asset API.
- [`plan/stablecoin-policy.md`](stablecoin-policy.md): transfer allowlist,
  denylist, pause, freeze and policy block design.
- [`plan/bank-deposit.md`](bank-deposit.md): tokenized bank deposits, a
  separate product from stablecoins.
- [`AGENTS.md`](../AGENTS.md): L0/L1 separation and no-production-change rules.

## 1. Goal

Let several independent banks, licensed financial institutions and approved
companies issue their own fiat-backed stablecoin on `L1-order` (or `L0` on a
fresh genesis), with:

1. One on-chain token per issuer, currency and product, using the issuer's own
   M-of-N keys and the issuer's own transfer policy. Issuer A cannot pause,
   freeze, mint or burn issuer B's token.
2. A 1:1 reserve relationship: every issued stablecoin unit is backed by one
   unit of the same fiat currency held in a segregated external bank account
   controlled by the issuer or its trustee bank.
3. A direct fiat path: a customer stablecoin account is linked to an external
   bank account or virtual bank account reference, so a fiat deposit can mint
   the stablecoin and a stablecoin redemption can pay fiat directly to that
   account.
4. A single asset API and wallet UX that resolves the correct issuer, token,
   currency, reserve account and bank adapter without trusting ticker symbols
   or client-supplied decimals.
5. Complete auditability from bank statement or payment rail event to on-chain
   mint/burn, and vice versa, without publishing customer PII on chain.

Non-goals for v1:

- Letting a bank or company create a stablecoin without legal onboarding,
  issuer approval and a verified reserve account.
- Fractional reserves, rehypothecation, lending against reserves, or a
  multi-currency reserve pool that hides insolvency.
- Automatic FX conversion between two issuers' stablecoins. Two stablecoins
  are different liabilities of different issuers, even when both claim the
  same currency.
- Trustless verification of a bank balance. A chain cannot read a bank core
  system. The design uses signed bank or auditor attestations, explicit trust
  in the chosen attestor set, and reconciliation, not an on-chain oracle that
  pretends fiat is trustless.
- Routing native `L1-order` stablecoins through the existing L0 BIG vault or
  cross-chain bridge. That bridge is for BIG on L0 and L1, not issuer tokens.

### 1.1 Decentralization position

This design is **not a decentralized stablecoin** in the crypto-native sense.
It is a federated, permissioned, fiat-backed stablecoin or tokenized fiat on a
shared settlement ledger. Do not market it as trustless or decentralized money.

What is decentralized or federated:

- Multiple independent issuers use a common `L1-order` ledger without a global
  issuer admin key. One issuer cannot pause or freeze another issuer's token.
- Customers can self-custody an address, verify their token balance and verify
  supply and transfers on chain.
- Each issuer keeps a separate reserve, token id, key set and policy. There is
  no shared reserve pool that lets one issuer spend another issuer's backing.
- `L0` remains the neutral BIG settlement chain and does not gain a global
  stablecoin admin role. It can host per-issuer token creation and policy
  blocks (`TOKEN_CREATION` and `STABLECOIN_POLICY` are allowed since
  2026-12-27) without gaining a vault or bridge path for issuer tokens.

What remains centralized or trusted:

- The fiat reserve is a bank balance. A bank or trustee can freeze, close or
  delay it, and the issuer may fail or refuse redemption despite the terms.
- The issuer is a legal entity with a licence, KYC/AML obligations, HSM keys
  and policy authority. It can pause or freeze under its registered policy.
- The address-to-bank binding and payout rails are off-chain bank operations.
  A customer cannot redeem trustlessly without the bank and issuer cooperating.
- Reserve attestations trust a bank, auditor or attestor set. The chain cannot
  independently verify a bank balance.
- Issuer onboarding is permissioned. An anonymous company cannot create a
  recognised stablecoin in this model.

Strengths for a regulated product:

- Clear 1:1 reserve and redemption obligations, per-issuer audit and direct
  fiat deposit and payout.
- Issuer isolation and self-custody balances are meaningful improvements over a
  single operator's internal ledger.
- A bank consortium can issue competing EUR tokens on one settlement layer
  without giving one bank control over another bank's liabilities.

Weaknesses if the goal is crypto-native decentralization:

- Fiat-backed issuance always depends on a legal issuer and a bank rail. Those
  are trusted, permissioned and censorable components.
- Policy freeze, pause, KYC allowlists and issuer suspension are built in.
- Multiple EUR tokens fragment liquidity. Merchants must accept specific
  issuers or use a swap and clearing layer, and the tokens are not fungible by
  currency code alone.
- A public transaction graph plus bank KYC can expose customer payment
  relationships unless a privacy design is added.

If the real goal is a decentralized stablecoin, design it separately with
on-chain collateral, permissionless mint and redeem, decentralized price feeds
and governance, and no issuer freeze key. A fiat-backed bank stablecoin and a
crypto-collateralized stablecoin are different products with different risk
and regulatory profiles. This plan is the regulated fiat-backed product.

### 1.2 Options to reduce the centralization problem

There is no way to make a 1:1 bank-backed EUR token fully trustless. The reserve
is a bank balance, the issuer is a legal entity and fiat payout uses a bank
rail. Those are trusted components by definition. The realistic choices are:

**Option A: federated fiat-backed stablecoin with minimized discretion.**

This is the best fit for banks and companies that need regulated EUR payments.
It reduces centralization without pretending the fiat link is trustless:

- Keep per-issuer keys, reserves and policies. Never add a platform-wide mint,
  freeze or seizure key.
- Enforce supply, mint cap and burn in consensus with an explicit redemption
  block and signed reserve attestation. Do not let an off-chain admin mint at
  will.
- Make policy changes transparent and timelocked. Pause or freeze only under
  published rules or a legal order, with an independent threshold where
  possible. Do not keep a hidden operator override.
- Give customers a direct legal redemption right, a bankruptcy-remote reserve
  trust and portability to another issuer. Multiple independent attestors and
  published statements reduce information asymmetry.
- Use objective, published issuer onboarding rules with licence credentials and
  appeal, rather than discretionary platform approval. Keep wallets and APIs
  open source and allow multiple RPC, indexer and bank adapter providers.

The result is still permissioned fiat. It is federated control among issuers,
not trustless money.

**Option B: on-chain collateralized stablecoin.**

This is the actual decentralized route and should be a separate token product:

- A user locks `BIG` or another approved crypto asset in an on-chain vault and
  mints a stablecoin against it, for example with a minimum 150% collateral
  ratio.
- Mint and redeem are permissionless. Anyone can liquidate an
  undercollateralized vault and receive a liquidation reward. No issuer can
  freeze a balance.
- Collateral prices come from a threshold of independent price feeds. Governance
  is minimal and timelocked, or the core parameters are immutable.
- Risks are overcollateralization cost, collateral volatility, oracle
  manipulation, liquidation cascades, contract bugs and regulatory
  classification. There is no direct fiat redemption unless someone builds a
  separate off-ramp.
- This is not a bank-issued EUR token. It is a crypto-collateralized asset that
  happens to target a EUR price.

**Option C: algorithmic or synthetic stablecoin.**

Not recommended for this plan. It relies on reflexive incentives, has no
reliable 1:1 reserve and has repeatedly failed in stress. Regulatory treatment
is also hostile in many jurisdictions.

**Option D: central bank money or tokenized central bank reserves.**

If the bank partner can settle in central bank money or a wholesale CBDC, that
removes commercial bank credit risk from the reserve. Settlement is still
centralized by the central bank. It improves safety and finality, not
decentralization.

Recommendation: run two separate products if both goals matter:

1. A regulated, federated multi-bank EUR stablecoin for fiat payments. Use
   on-chain redeem, attestations, timelocked policy and independent attestors
   to minimize discretion.
2. A crypto-collateralized stablecoin on `L1-order` for permissionless use,
   with independent oracles, overcollateralized vaults and no issuer freeze
   key.

Do not merge the two claims. A bank-issued, redeemable EUR token can be safe,
plural and auditable, but it cannot be a fully decentralized stablecoin.

## 2. Current facts that shape the design

The repository already has useful building blocks and some gaps:

- `L0` and `L1-order` allow token creation and stablecoin policy (L0 enabled
  2026-12-27). L0 remains the BIG, settlement, anchor and finality chain and
  has no issuer-token vault or bridge path.
- `L1-order` allows `BLOCKTYPE_TOKEN_CREATION` and
  `BLOCKTYPE_STABLECOIN_POLICY`. Token reissuance is already an issuer M-of-N
  operation through the previous token index, `multisignaddress` and
  `signnumber`.
- `StablecoinPolicy` is keyed by `tokenid`. A policy carries pause, mode
  (allowlist or denylist), hashed address list, authority signatures and a
  version. Policy enforcement is scoped to that one token.
- `StablecoinTransferHandler`, order-open/cancel checks and the L0/L1 token
  capability gate already prevent using a stablecoin where policy cannot be
  enforced. The L0 bridge is not a stablecoin bridge.
- A typed `StablecoinProfile` parser/validator, an issuer registry, a
  first-class redeem/burn block and reserve attestation anchoring are **not yet
  production-complete**. `plan/hkd.md` describes them for one issuer; this plan
  generalizes them to many issuers and adds bank account mapping and fiat
  rails.
- Token creation checks currently enforce chain capability for
  `asset.class=stablecoin`, but do not prove that an issuer is a licensed bank
  or an approved company, and do not enforce a unique legal issuer identity.
  Multi-bank support must fix that at the registry and, where consensus needs
  it, at the chain policy boundary.

## 3. Actors and legal boundaries

| Actor | Responsibility |
|---|---|
| Issuer bank or company | Legal issuer of the stablecoin liability, KYC/AML on its customers, reserve account ownership, HSM-held mint/redeem keys, issuer policy authority |
| Reserve bank or trustee | Holds customer or reserve fiat in a segregated account, sends statements or API balance confirmations, executes payouts |
| Platform operator | Runs `L1-order` infrastructure, asset API, bank adapters, reconciliation and wallets. Does not claim to be the issuer unless separately licensed |
| Customer | Verified wallet or account holder; owns a chain address or a custodial sub-account; links a bank account for deposits and redemptions |
| Attestor or auditor | Independent signer of reserve attestations when the issuer bank's own signature is not considered sufficient |
| Validators | Order and finalize L1 transactions. They cannot mint, freeze or seize issuer assets outside the registered policy rules |
| Regulator or auditor | Receives exports and, where required, legal freeze or disclosure requests through the issuer, not through a hidden platform admin key |

Before implementation, each issuer needs:

- A licence or permitted activity analysis for issuing a fiat-referenced
  stablecoin in each target jurisdiction. In Hong Kong this includes the
  Stablecoins Ordinance regime. Do not describe a company token as a
  licensed stablecoin without that analysis.
- A segregated reserve account agreement and a written 1:1 redemption right.
- A signed issuer platform agreement covering mint/redeem authority, data
  protection, audit, incident response, key custody and termination.
- KYB on the issuer legal entity, UBO checks, sanctions screening and
  technical key registration.

### 3.1 Participation model: not every company or person becomes a bank

No. This design lets approved licensed institutions, and approved companies
working under a licensed issuer or sponsor bank, offer branded payment and
stablecoin services. It does not make every company or person a bank or issuer.

| Participant | What they can do | What they cannot do |
|---|---|---|
| Licensed bank or e-money institution | Issue the token, hold reserve, mint, burn, redeem, execute payouts | Avoid reserve, capital, AML or consumer protection rules |
| Approved company or merchant | Accept prepayment, accept the issuer's token, run a branded wallet or programme, settle to fiat | Issue a redeemable token or hold unprotected customer funds without its own licence or bank/EMI sponsor |
| Sponsor bank or EMI | Sponsor a company programme, safeguard funds, perform KYC/AML and payouts | Let the company or agent act without due diligence, limits and agency oversight |
| Individual or corporate customer | Hold an address, pay on chain, receive fiat to a verified bank account | Mint or redeem token supply, act as issuer or bank |
| Platform operator | Provide chain, asset API, bank adapter, wallet and reconciliation software | Call itself a bank, hold customer funds or execute payments without a licence |
| Auditor or attestor | Verify reserves and sign attestations | Become the issuer or take custody of customer funds |

Becoming an issuer requires a legal entity, the relevant banking, e-money,
payment or stablecoin licence, a reserve bank or trustee, segregated accounts, a
bankruptcy-remote trust, HSM keys, AML/KYC and sanctions controls, consumer
redemption terms, independent attestation, audits and regulator engagement. A
natural person or ordinary company cannot satisfy that by creating a token.

A permissionless chain may let anyone create a token technically. That token is
not a recognised stablecoin, has no bank reserve, no redemption right and no
bank account binding. Wallets and the asset API must reject it or label it
unverified. Allowing anyone to mint a token called EUR with no reserve would
create fraud and consumer harm, not bank services.

What the platform can offer is banking-as-a-service for approved participants:
a company gets a branded wallet, virtual accounts and payment flows while the
licensed bank or EMI remains the issuer and safeguarded-funds provider. The
sponsor must approve the company, monitor it, set limits and remain responsible
for KYC/AML and payouts. That is a supervised partnership, not every person
running a bank.

If the real goal is permissionless issuance, that is a separate product. A
crypto-collateralized token can allow anyone to open a vault and mint against
collateral, but it has no 1:1 bank reserve, no direct bank account binding and
no fiat redemption right. It is not a bank service.

## 4. What "1:1 mapped to an external bank" means

Use three distinct mappings. Do not collapse them into one account number on
chain.

### 4.1 Reserve mapping: supply to segregated fiat

For each `(issuerId, currency, productId)`:

```text
reserve_balance_minor_units >= circulating_supply_minor_units
circulating_supply = total_minted - total_burned
```

- The reserve is held at the issuer's designated reserve bank or trustee in
  one or more segregated accounts, in the same currency and minor units.
- A stablecoin token must never change its issuer, currency, decimals or
  reserve account identity through reissuance.
- A mint is allowed only after the bank confirms the matching fiat deposit,
  or within a signed reserve capacity that is still unutilized. A bank
  confirmation is matched by bank reference and idempotency key before mint.
- A redemption is paid only after the burn is final on `L1-order`. The payout
  amount is the burned amount, at par, unless the issuer's disclosed terms
  explicitly define a fee.
- Reserve statements are reconciled daily or at a cadence agreed with the
  issuer and auditor. A mismatch freezes new minting and opens an incident;
  it does not silently reduce customer balances.

### 4.2 Customer mapping: the on-chain address is the account

In the primary model the customer's stablecoin account **is an `L1-order`
address**. For example, the customer holds `100 USD` of issuer A's token at
address `A`. That address is the customer-facing account. There is no separate
platform ledger account required for a self-custody customer.

One address maps to one external bank account for one asset:

```text
(chain_address A, asset A-USD) <-> external bank account handle
```

Recommended rule: use a dedicated deposit address per issuer and currency, so
the mapping is literally one address to one bank account. If a wallet reuses
one address for several assets, the binding key must still include `assetId`.
A single address must never have one bank binding that silently applies to a
different issuer's token.

How the binding is created:

1. The customer opens or uses address `A` in the wallet for issuer A's USD
   stablecoin.
2. The issuer or its bank partner creates a dedicated virtual account, virtual
   IBAN or bank reference for that exact address. The bank stores the bank
   account details and links them to `A`.
3. The wallet shows the deposit instructions and a masked bank account label.
   The customer does not manage a separate mapping screen for every payment.

On chain, only an optional commitment is needed:

```text
bindingHash = SHA-256(chain_address || asset_id || bank_adapter_id ||
                      bank_account_token || nonce)
```

Raw IBANs, account numbers, names and KYC data cannot be published on a public
chain. They are permanent, visible to everyone and conflict with banking
secrecy and data protection law. The bank or issuer therefore keeps the real
account details in its vault. The binding is enforced by the bank adapter and
issuer: deposits for `A` mint to `A`, and a redemption burned at `A` pays only
the external account bound to `A`.

The customer sees only a normal token balance, for example `100 USD` at
address `A`. The bank account is the cash-in and cash-out endpoint of that
on-chain account, not a second balance the customer has to operate.

Binding rules:

- The bank account is bound to the address, not to whoever currently holds the
  tokens. If the customer transfers tokens from `A` to `B`, address `B` must
  have its own bank binding before it can redeem to fiat.
- Changing or unlinking a bank account requires fresh consent and blocks new
  payouts until verified. Existing pending payouts keep their original binding.
- A signed bank binding receipt can be shown to the customer and verified by
  the issuer. Storing the binding hash on chain is optional and is not needed
  for consensus to validate token ownership.
- A shared reserve account with a payment reference is a fallback when the bank
  cannot issue virtual accounts. It is weaker UX because deposits need manual
  or statement reference matching. Dedicated virtual accounts are the target.

A full on-chain mapping of external bank account numbers is not feasible for an
external bank. The chain can own the token and address. The bank owns the fiat
account and the bank rail. The binding is the interface between them.

### 4.3 Accounting and optional custodial mode

The asset API still keeps double-entry accounting for reconciliation, but the
accounting record is not the customer's primary stablecoin account:

```text
entry(deposit): debit bank_reserve_account(issuer, currency), credit
                outstanding_stablecoin_liability(issuer, token, address A)
entry(redeem):  debit outstanding_stablecoin_liability(issuer, token, address A),
                credit bank_payout_pending(issuer, currency, address A)
entry(payout):  debit bank_payout_pending, credit bank_reserve_account
```

For a self-custody address, the on-chain balance at `A` is authoritative and the
accounting entry mirrors it. A separate custodial sub-ledger is optional only
for a bank's own app or an explicitly custodial product. If offered, it must be
labelled custodial and reconciled to the same reserve. It must not be presented
as the default account when the customer actually holds tokens at an address.

The chain is the authoritative settlement record for addresses. The accounting
records and bank statements are the reconciliation evidence. An issuer or
platform cannot use one side to hide a supply or reserve mismatch on the other.

## 5. Target architecture

```text
 Customer wallet / bank app
          │
          ▼
   Stablecoin asset API
   ├─ issuer registry and asset registry
   ├─ address-to-bank binding (encrypted, bank-side details)
   ├─ mint / redeem orchestrator
   ├─ fiat deposit and payout orchestrator
   ├─ reserve attestation service
   └─ reconciliation and audit export
          │                         │
          ▼                         ▼
   Bank adapter (per bank)     L1-order chain gateway
   - virtual accounts          - TOKEN_CREATION / reissue mint
   - statements and balances   - transfer and policy transactions
   - payout and webhooks       - STABLECOIN_REDEEM burn (when approved)
   - idempotency keys          - reserve attestation anchor (when approved)
          │                         │
          ▼                         ▼
 External bank / payment rail   notify-worker FINALIZED webhooks
```

### 5.1 Responsibility split

- `L1-order`: issuer token issuance, reissuance mint, stablecoin transfers,
  issuer transfer policy and redeem burn. It never holds fiat and never stores
  customer bank details.
- `asset API`: issuer KYB state, asset registry, address-to-bank bindings,
  encrypted bank references, fiat orchestration, idempotency, reconciliation
  and operator controls.
- Bank adapter: one implementation per bank and rail. It isolates bank API
  dialects, credentials, webhook formats and payout retries.
- Reserve attestor: pulls bank or trustee statements, verifies account
  ownership, signs the reserve statement and publishes the attestation
  reference.
- Wallet: displays only assets verified by the registry, shows issuer legal
  name and currency, and never treats a ticker as proof of issuer identity.

### 5.2 Why not a single global stablecoin policy

A single policy or admin key for all banks would let one bank or a compromised
platform operator pause or freeze another bank's liabilities. It would also
break the legal requirement that each issuer controls its own token. Keep
policy authority per token, derived from that token's issuer multisig and
separate issuer policy roles, and make the issuer registry authoritative for
legal identity.

## 6. Multi-issuer identity and on-chain profile

### 6.1 Issuer identity

The issuer registry has at least:

```text
issuer_id              stable UUID, never reused
legal_name             bank or company legal entity
legal_name_hash        on-chain commitment, not the full legal document
jurisdiction           legal jurisdiction
licence_ref_hash       hash of licence or permission document
status                 pending | active | suspended | wind_down
token_ids[]            one per currency/product
reserve_accounts[]     bank adapter and reserve account references
mint_keys[]            HSM-backed issuer M-of-N keys
policy_keys[]          separate policy authority keys if required
attestation_keys[]     bank or auditor attestation signer set and threshold
capabilities[]         mint | redeem | freeze | pause | fiat_deposit |
                       fiat_payout | virtual_accounts
```

Two issuers must not claim the same legal identity. A symbol such as `USD` or
`HKD` is not unique and must never be used for lookup. Wallets resolve an
asset by `assetId`, then `issuerId`, `tokenId`, currency and chain.

For a pilot, the registry can be an off-chain signed manifest. For production,
add a governance-approved on-chain issuer allowlist or registry commitment so
consensus can reject a token that claims `asset.class=stablecoin` without an
active issuer. The on-chain form can be an extension of the existing policy
block or a new block type appended to `BlockType`. It is a consensus change and
needs activation and fresh-genesis approval.

### 6.2 `StablecoinProfile` metadata

Do not add fields to the `Token` wire format. Add a typed parser and validator
in `bigt-ai-core`, for example `net.bigtai.core.StablecoinProfile`, backed by
`TokenKeyValues`. A profile is immutable for the first issuance of a token.
Later reissuance may update only fields explicitly listed as mutable, such as
the latest attestation reference. It must reject any change to class, issuer,
currency, decimals or token identity.

Minimum keys:

```text
asset.class                     stablecoin
asset.schema                    1
asset.issuerId                  registry issuer id
asset.issuerNameHash            hash of legal entity name document
asset.currency                  ISO 4217 code, for example HKD or USD
asset.decimals                  2 for HKD cents, must match issuance
asset.jurisdiction              issuer jurisdiction
asset.productId                 issuer product or programme id
asset.bankAdapterId             registry bank adapter id
asset.reserveAccountRefHash     hash of the reserve account reference
asset.redemptionMode            bank-payout
asset.termsHash                 hash of terms and redemption policy
asset.policyHash                hash of the current issuer policy document
asset.reserveAttestation        latest attestation id or hash
asset.issuerRegistryVersion     registry manifest version
```

Rules:

- `asset.class=stablecoin` is valid only on a chain that allows the policy
  block. `L1-order` is the first venue. Keep the existing
  `stablecoinCreationAllowed` gate and add a stablecoin
  `TokenCreationPolicy` implementation so malformed profiles are rejected
  during token creation.
- `asset.currency` must be a three-letter ISO code on the issuer registry
  allowlist. No empty or free-form currency claims.
- `asset.decimals` must match the token amount scale and cannot change on
  reissue.
- The initial issuance must reference an active issuer registry entry and a
  verified reserve account. Testnet may use a test registry but must use
  non-production labels.
- A token that claims `asset.class=stablecoin` without a valid profile is
  rejected on `L1-order`. A token without the profile is not a stablecoin and
  cannot use stablecoin policy or redemption features.

## 7. Mint, transfer, redeem and reserve attestation

### 7.1 Mint

Reuse the existing token reissuance mints on `L1-order`:

1. Customer or bank transfers fiat to the virtual account or reserve account
   bound to the customer's address.
2. Bank adapter confirms the credit with an immutable bank reference, the
   resolved address and an idempotency key.
3. Asset API verifies the issuer, reserve capacity, active address binding and
   recipient address. The mint order records `recipient_address`. A custodial
   product may also credit an internal customer record, but that is optional.
4. Issuer HSM signs the reissuance block with its M-of-N mint keys. The block
   references the bank confirmation hash in `TokenKeyValues` or an approved
   attestation memo.
5. Wait for `L1-order` finality. `notify-worker` emits a FINALIZED event.
6. Reconciliation joins bank reference, mint tx, recipient address and supply
   delta.

A bank confirmation must never be reused for a second mint. Store
`(issuer_id, bank_reference, idempotency_key)` as unique. A bank webhook
duplicate returns the original mint status. A mint without bank confirmation
is allowed only within an explicit signed reserve capacity, and that capacity
is reduced atomically in the issuance ledger.

### 7.2 Transfer

Use existing `L1-order` native transfers and `StablecoinPolicy`:

- Every token has its own allowlist or denylist, pause flag and policy version.
- The issuer of token A cannot block token B. A multi-token transaction fails
  as a whole if one stablecoin leg violates its own issuer policy.
- Order book, order cancel and any other value path must use the same
  `StablecoinPolicySupport` check. Do not add a second bypass path for fiat
  accounts.
- Mempool admission is an early filter. Confirmation-time policy at the
  confirming height is authoritative.

For direct fiat usability, the bank or company can also offer a custodial
account mode where the asset API moves internal sub-ledger balances instantly
and settles net movements on chain. That mode is an API ledger obligation of
the operator or issuer. It must be explicitly named as custodial, fully
backed, and reconciled to the same reserve. Do not describe an internal ledger
transfer as a self-custody chain transaction.

### 7.3 Redeem and direct fiat payout

Recommended production design is a first-class burn block on `L1-order`,
appended to the end of `BlockType` and activation-gated:

```text
BLOCKTYPE_STABLECOIN_REDEEM
```

Rules:

- Inputs are stablecoin UTXOs of one token, signed by the holder or an
  explicitly authorized custodian. No stablecoin output is allowed; only a
  `bc` fee or change output may remain.
- The burned amount is `sum(inputs) - sum(outputs)` for that token. Every
  other token and `bc` conserves value as usual.
- The block carries an opaque redemption reference and bank account mapping
  reference hash. It carries no bank account number or PII.
- The burn is final before a fiat payout is sent. The asset API maps a
  FINALIZED burn tx to one payout intent with a unique idempotency key.
- A payout retry after a bank timeout reuses the same payout key and checks
  the bank status first. A burn cannot be paid twice.
- If a payout fails permanently, the issuer may credit a replacement address
  or mint back only under a documented dispute process. Do not let a failed
  bank API call silently destroy the customer's claim.
- For the first pilot, if the consensus burn block cannot ship, an
  issuer-controlled redemption address can be used as a temporary fallback.
  Supply must then be computed as issued minus redemption-address balance and
  flagged as pilot-only. The production target remains the explicit burn block.

Direct fiat payout to a third party other than the linked account requires
separate payment instructions, KYC/AML review and limits. The default mapping
is customer-owned account redemption. Third-party payment is a separate
capability and should not be silently enabled by the same endpoint.

### 7.4 Reserve attestations

Add a typed signed attestation, either as `USERDATA` on `L1-order` once
enabled or as a new activation-gated block type. At minimum:

```text
StablecoinReserveAttestation {
  issuerId
  tokenId
  currency
  decimals
  periodStart
  periodEnd
  reserveBalanceMinorUnits
  circulatingSupplyMinorUnits
  reserveAccountRefHash
  statementHash
  attestorKeys[]
  threshold
  signatures[]
}
```

Rules:

- The attestor key set and threshold are fixed in the issuer registry or
  profile, not chosen by the attestation payload.
- The attestation covers the exact period and issuer. A stale attestation
  cannot authorize a new mint after `validUntil` or expiry.
- Mint validation uses an on-chain or consensus-visible attestation only if
  that rule is approved. In the v1 pilot, the asset API and issuer service
  enforce the reserve cap off-chain and record the attestation reference in
  the mint memo. Be explicit that this is an operational trust model, not a
  trustless consensus guarantee.
- A reserve shortfall, missing attestation, failed bank confirmation, or
  issuer suspension freezes new mint capability. Existing holder transfers
  continue unless the issuer policy or legal order requires otherwise.
  Redemption remains available unless a legal freeze applies.

## 8. Bank adapter contract

Implement one adapter per external bank or payment rail, behind a stable
interface:

```text
BankAdapter {
  createVirtualAccount(issuerId, assetId, chainAddress, currency)
  getAccountBalance(reserveAccountRef)
  getStatement(reserveAccountRef, period)
  verifyDeposit(bankReference)
  createPayout(beneficiaryToken, amount, currency, idempotencyKey)
  getPayout(idempotencyKey)
  handleWebhook(headers, body)
  reconcile(period)
}
```

Operational requirements:

- Store bank credentials in a secrets vault or HSM, never in chain config,
  source code or logs.
- Verify webhook HMAC or mTLS plus timestamp and replay window. Deduplicate
  every webhook by provider event id.
- Use explicit currency minor units. Never use floating point for money.
- Treat bank references as immutable. A correction is a new adjustment
  event, not an edit of the original deposit.
- Pull periodic statements in addition to webhooks. Webhooks are hints;
  statements are reconciliation evidence.
- Support a sandbox and a bank-certified test suite before a real customer.
- Expose bank outage, payout pending and statement delay states in the asset
  API. Do not mint on a failed or ambiguous confirmation.

## 9. Asset API surface and data model

Extend the generic asset API from `plan/hkd.md`; do not create one API per
bank.

### 9.1 Endpoints

```text
# Issuer and registry
POST /v1/issuers                          issuer KYB application
GET  /v1/issuers/{issuerId}
POST /v1/issuers/{issuerId}/keys         register or rotate HSM public keys
POST /v1/issuers/{issuerId}/reserve-accounts
GET  /v1/issuers/{issuerId}/attestations
POST /v1/issuers/{issuerId}/attestations  signed bank or auditor attestation

# Assets
GET  /v1/assets?issuer=                   registry-verified assets only
GET  /v1/assets/{assetId}
GET  /v1/assets/{assetId}/supply

# Customer address and bank binding
GET  /v1/assets/{assetId}/addresses/{address}
GET  /v1/assets/{assetId}/addresses/{address}/history
POST /v1/assets/{assetId}/addresses/{address}/bank-binding
GET  /v1/assets/{assetId}/addresses/{address}/bank-binding
DELETE /v1/assets/{assetId}/addresses/{address}/bank-binding

# Issuer-only operations
POST /v1/issuance/assets/{assetId}/mint
POST /v1/issuance/assets/{assetId}/redeem
POST /v1/issuance/assets/{assetId}/policy
POST /v1/issuance/assets/{assetId}/pause

# Fiat rails
POST /v1/assets/{assetId}/fiat/deposit-instructions
POST /v1/assets/{assetId}/fiat/payouts
GET  /v1/assets/{assetId}/fiat/payouts/{payoutId}
POST /v1/assets/{assetId}/fiat/webhooks/{bankAdapterId}
```

All mutation endpoints accept an idempotency key. Issuer endpoints require
issuer mTLS or issuer-scoped auth and a signed request. The consumer endpoints
never expose raw bank details in responses. The internal admin console uses a
separate scope and audit log.

### 9.2 Off-chain schema

At minimum:

```text
stablecoin_issuer
  issuer_id PK, legal_name, legal_name_hash, jurisdiction, licence_ref_hash,
  status, created_at, updated_at

stablecoin_asset
  asset_id PK, issuer_id FK, token_id UNIQUE, chain_id, currency, decimals,
  product_id, bank_adapter_id, reserve_account_ref_hash, status,
  profile_hash, created_at, updated_at

address_bank_binding
  mapping_id PK, issuer_id, asset_id, chain_address UNIQUE per active binding,
  currency, bank_adapter_id, bank_reference_token, bank_reference_hash,
  status, consent_ref, created_at, updated_at

reserve_account
  reserve_account_id PK, issuer_id, bank_adapter_id, currency,
  external_reference_token, status, verified_at

reserve_attestation
  attestation_id PK, issuer_id, token_id, period_start, period_end,
  reserve_balance_minor, circulating_supply_minor, statement_hash,
  signatures, status, created_at

mint_order
  mint_order_id PK, issuer_id, token_id, bank_reference, idempotency_key,
  amount_minor, recipient_address, chain_tx_hash, status, created_at,
  finalized_at

redemption_order
  redemption_order_id PK, issuer_id, token_id, burn_tx_hash,
  idempotency_key, amount_minor, source_address, binding_id, payout_id,
  status, created_at, finalized_at

fiat_payout
  payout_id PK, redemption_order_id, bank_adapter_id, idempotency_key,
  amount_minor, currency, bank_reference_token, external_payout_id, status,
  failure_reason, created_at, updated_at
```

Store bank reference tokens and encrypted payloads in the adapter vault.
Database uniqueness constraints enforce one mint per bank reference and one
payout per burn. Audit tables are append-only.

## 10. Main flows

### 10.1 Issuer onboarding and token creation

1. Issuer submits legal entity, licence, UBO, KYB, reserve bank and currency.
2. Platform compliance approves the issuer and records registry status.
3. Issuer generates HSM-backed mint keys and policy keys; registers public keys.
4. Bank adapter verifies or opens the segregated reserve account and registers
   the account reference hash.
5. Issuer creates the token on `L1-order` with `TokenType.currency`, issuer
   token id and `StablecoinProfile` metadata, then publishes the first
   `StablecoinPolicy` version.
6. Wallet and asset API resolve the new asset by registry id, issuer and
   token id. A symbol alone is never accepted.

### 10.2 Fiat deposit and mint to an address

1. The wallet has a target address `A` for asset A-USD. The customer binds `A`
   to a bank account or is issued a dedicated virtual account for `A`.
2. Customer sends fiat to the virtual account or reference shown for `A`.
3. Bank adapter receives a webhook or statement credit, verifies that the
   reference resolves to `A`, and deduplicates the event.
4. Asset API creates a mint order with `recipient_address = A` and checks the
   active binding, issuer status, reserve capacity and policy eligibility.
5. Issuer HSM signs the reissuance block. Chain gateway submits and waits for
   FINALIZED.
6. The customer sees the token balance at `A`, for example `100 USD` at that
   address. Reconciliation proves the bank credit and the mint to `A` match.

### 10.3 Customer transfer and redemption ownership

- The customer signs an `L1-order` transfer from `A` to another address `B`.
  The issuer's policy checks both input owners and output recipients at
  confirmation.
- The bank binding belongs to the address, not to the token. Tokens received at
  `B` can be redeemed only after `B` has its own verified bank binding. This
  prevents someone who receives stolen or transferred tokens from paying fiat
  to another person's bank account.
- A custodial mode is optional. If a bank operates an omnibus account, it must
  be explicitly labelled custodial and reconciled to the reserve. It is not the
  primary on-chain address model.

### 10.4 Redemption and direct fiat payout

1. Customer signs a redemption from address `A` to the external bank account
   bound to `A`.
2. Asset API validates the active binding for `(assetId, A)`, KYC state, issuer
   status and policy.
3. Customer signs the burn transaction from `A`, or the custodian burns from
   the custodial treasury after debiting the customer balance.
4. Chain gateway waits for FINALIZED burn and records `burn_tx_hash`.
5. Asset API creates one payout with an idempotency key derived from the burn
   tx. Bank adapter sends fiat to the external account bound to `A`.
6. Bank webhook and statement reconcile the payout. A retry checks existing
   payout status before resending.
7. Customer sees the burn and bank payout reference in one history view.

### 10.5 Reserve reconciliation

1. Attestor fetches bank statement or balance for every reserve account.
2. Reconciler sums on-chain circulating supply per issuer, token and currency.
3. It compares reserve balance, outstanding mint orders, burn pending payouts,
   on-chain address balances and any optional custodial sub-ledger.
4. A difference above tolerance freezes new mint, raises an incident and keeps
   redemption processing unless a legal restriction applies.
5. Daily or weekly signed attestation is published to the asset API and, when
   approved, anchored on `L1-order` through the attestation mechanism.

### 10.6 Worked example: two banks, two companies, EUR

Four independent issuers issue EUR stablecoins. They share a currency code but
not issuer identity, token id, reserve account, keys or policy. The token ids
below are illustrative; the real value is the issuer's token id.

| Issuer | Legal role | Token / asset id | Reserve account | Mint and policy keys | Bank rail |
|---|---|---|---|---|---|
| Bank Atlas | Licensed bank | `ATL-EUR` / `asset-atlas-eur` | `RSV-ATLAS-EUR-1` at Bank Atlas | Atlas 2-of-3 | Bank Atlas virtual accounts |
| Bank Borealis | Licensed bank | `BOR-EUR` / `asset-borealis-eur` | `RSV-BOREALIS-EUR-1` at Bank Borealis | Borealis 3-of-5 | Bank Borealis virtual accounts |
| MeridianPay Ltd | Approved payment company | `MER-EUR` / `asset-meridian-eur` | `RSV-ATLAS-MERIDIAN-EUR-1` at Bank Atlas | Meridian 2-of-3 | Bank Atlas adapter under the Meridian program |
| HeliosTrade GmbH | Approved company | `HEL-EUR` / `asset-helios-eur` | `RSV-BOREALIS-HELIOS-EUR-1` at Bank Borealis | Helios 2-of-3 | Bank Borealis adapter under the Helios program |

MeridianPay and HeliosTrade can issue only if the pilot's licence analysis and
issuer agreements permit them. A company cannot become an issuer just because
it has a bank account. If they use Bank Atlas or Bank Borealis as reserve and
payout bank, that bank must route each program to a separate reserve account.

Customer Alice has one external bank account, shown only as a fictional
reference `EXT-ALICE-4411`. Her raw IBAN stays in the bank vault. She has four
separate on-chain EUR addresses:

| Alice's address | Asset held there | Bound virtual account | Payout beneficiary |
|---|---|---|---|
| `addr_atlas` | `ATL-EUR` | `VA-ATLAS-ALICE-1` | `EXT-ALICE-4411` |
| `addr_borealis` | `BOR-EUR` | `VA-BOREALIS-ALICE-1` | `EXT-ALICE-4411` |
| `addr_meridian` | `MER-EUR` | `VA-ATLAS-MERIDIAN-ALICE-1` | `EXT-ALICE-4411` |
| `addr_helios` | `HEL-EUR` | `VA-BOREALIS-HELIOS-ALICE-1` | `EXT-ALICE-4411` |

Deposits:

1. Alice sends 100 EUR from `EXT-ALICE-4411` to `VA-ATLAS-ALICE-1`. Bank Atlas
   credits `RSV-ATLAS-EUR-1` and sends a signed credit event that resolves to
   `addr_atlas`. Atlas signs the reissuance. After finality Alice sees
   `100 ATL-EUR` at `addr_atlas`.
2. Alice sends 100 EUR to `VA-ATLAS-MERIDIAN-ALICE-1`. Bank Atlas credits
   `RSV-ATLAS-MERIDIAN-EUR-1` and identifies the Meridian program. Meridian
   signs the reissuance. Alice sees `100 MER-EUR` at `addr_meridian`. Bank
   Atlas cannot sign a Meridian mint.
3. Alice sends 250 EUR to `VA-BOREALIS-ALICE-1`. Borealis signs the reissuance.
   Alice sees `250 BOR-EUR` at `addr_borealis`.
4. Alice sends 50 EUR to `VA-BOREALIS-HELIOS-ALICE-1`. Helios signs the
   reissuance. Alice sees `50 HEL-EUR` at `addr_helios`.

Redemption:

1. Alice burns `40 ATL-EUR` from `addr_atlas`. After finality Bank Atlas pays
   40 EUR from `RSV-ATLAS-EUR-1` to `EXT-ALICE-4411`, the beneficiary bound to
   `addr_atlas`.
2. Alice burns `100 MER-EUR` from `addr_meridian`. After finality Meridian
   pays 100 EUR from `RSV-ATLAS-MERIDIAN-EUR-1` through the Bank Atlas rail to
   `EXT-ALICE-4411`.
3. If Alice transfers `10 ATL-EUR` to Bob's address `addr_bob_atlas`, Bob needs
   his own binding `VA-ATLAS-BOB-1` to redeem. Alice's binding does not follow
   the tokens.

The reserve invariant is checked per issuer, not across all EUR tokens:

```text
ATL-EUR: supply 100 - 40 = 60;  RSV-ATLAS-EUR-1 = 60
MER-EUR: supply 100 - 100 = 0;  RSV-ATLAS-MERIDIAN-EUR-1 = 0
BOR-EUR: supply 250;             RSV-BOREALIS-EUR-1 = 250
HEL-EUR: supply 50;              RSV-BOREALIS-HELIOS-EUR-1 = 50
```

Isolation:

- If Bank Atlas pauses `ATL-EUR` or freezes `addr_atlas`, `MER-EUR`, `BOR-EUR`
  and `HEL-EUR` are unaffected. Atlas cannot freeze another issuer's token.
- If Meridian misses a reserve attestation, only new `MER-EUR` minting stops.
  Other issuers continue. Meridian redemptions continue unless legally frozen.
- Bank Atlas cannot use Meridian's reserve to pay an `ATL-EUR` redemption.
  Each program has its own segregated account and reconciliation line.
- A wallet shows four separate balances, for example after the redemptions
  above: `60 ATL-EUR`, `0 MER-EUR`, `250 BOR-EUR` and `50 HEL-EUR`. It never
  combines them into one `EUR` balance. Converting `ATL-EUR` to `BOR-EUR` is a
  separate swap or FX product, not a transfer.

On chain, Alice's address and token balances are visible. The bank account
binding may be committed as an optional hash such as
`H(addr_atlas || asset-atlas-eur || atlas || VA-ATLAS-ALICE-1 || nonce)`, but the
real virtual account reference, beneficiary IBAN and KYC stay in the bank and
issuer vault.

### 10.7 Bank-to-company EUR transfer example

Using the four-issuer example: Bank Atlas issues `ATL-EUR`; MeridianPay issues
`MER-EUR`; Alice holds `100 ATL-EUR` at `addr_atlas` and wants to pay
MeridianPay 100 EUR. The answer depends on which token the company accepts.

**Case 1: the company accepts Bank Atlas's token.**

1. MeridianPay opens an `ATL-EUR` address `addr_company_atlas` and binds it to
   its own bank authority.
2. Alice signs an `L1-order` transfer of `100 ATL-EUR` from `addr_atlas` to
   `addr_company_atlas`.
3. The Atlas policy checks Alice's input and MeridianPay's output address. If
   the company is not allowed by the Atlas allowlist or denylist, the transfer
   fails and Case 2 or a policy change is needed.
4. After finality the company sees `100 ATL-EUR` at `addr_company_atlas`. It can
   hold it, transfer it onward or burn it for a Bank Atlas EUR payout to its
   bound bank account.

This is a same-issuer token transfer. Atlas is still the issuer and the Atlas
reserve backs the company's `100 ATL-EUR` balance. The company has taken Bank
Atlas credit risk, not MeridianPay risk.

**Case 2: the company insists on its own `MER-EUR` token.**

`ATL-EUR` and `MER-EUR` have different token ids and different issuers. A plain
`L1-order` transfer cannot change one into the other. The safe route is redeem
and mint:

1. Alice burns `100 ATL-EUR` at `addr_atlas` (or transfers it to her own
   redemption address and burns from there).
2. Chain gateway waits for `L1-order` FINALIZED burn.
3. Bank Atlas pays 100 EUR from `RSV-ATLAS-EUR-1` to Alice's bound external
   account. A direct payment to MeridianPay's bank account is a third-party
   payout and needs separate payment instructions and AML limits.
4. Alice's bank or MeridianPay sends 100 EUR to the Meridian virtual account
   `VA-ATLAS-MERIDIAN-COMPANY-1`, which is bound to the company's `MER-EUR`
   address `addr_meridian`.
5. Bank Atlas confirms the EUR credit to Meridian's reserve account
   `RSV-ATLAS-MERIDIAN-EUR-1`. Meridian signs the reissuance and, after
   finality, the company has `100 MER-EUR` at `addr_meridian`.

Reserve accounting after both legs:

```text
Bank Atlas:  ATL-EUR supply 100 -> 0,   RSV-ATLAS-EUR-1 100 -> 0
MeridianPay: MER-EUR supply 0 -> 100,   RSV-ATLAS-MERIDIAN-EUR-1 0 -> 100
```

The two reserves do not net against each other. Bank Atlas cannot sign the
Meridian mint, and Meridian cannot spend Atlas's reserve. Each leg is
idempotent: a duplicate burn payout or duplicate deposit webhook must not mint
`MER-EUR` twice.

**Case 3: a swap or liquidity provider.**

A bank, market maker or exchange can swap `ATL-EUR` for `MER-EUR` at an agreed
rate, usually at par minus a fee for two EUR stablecoins. This is a separate
DvP or swap workflow, not a native `L1-order` transfer. It needs both parties to
sign, settlement of both legs, and clear issuer credit-risk disclosure. It is
not part of the v1 plan.

If MeridianPay only wants EUR fiat, the simpler path is a normal bank payment to
its EUR account. Stablecoins add value only when the company wants the token,
programmable settlement or on-chain auditability. Do not force a two-issuer
redeem-and-mint cycle when one EUR bank transfer is enough.

### 10.8 Why normal EUR bank transfers do not have this problem

Today, a EUR transfer from a customer at Bank Atlas to a company at MeridianPay
is a normal interbank payment, not a swap between two assets. The payer bank
debits the customer, sends a SEPA credit transfer or an RTGS payment, and the
beneficiary bank credits the company. SEPA Instant settles through the euro
settlement infrastructure, and standard SEPA or large-value payments settle
through clearing and central bank money. EUR deposits at different banks are
fungible claims denominated in the same euro unit.

Traditional EUR payments still have real friction:

- cut-off times, bank holidays and settlement calendars;
- SEPA standard versus instant fees and limits;
- sanctions and AML screening holds and rejected or returned payments;
- IBAN, BIC and beneficiary-data errors;
- correspondent-bank fees and delays for non-SEPA or cross-border routes;
- bank credit risk and settlement timing in the interbank process.

But they do not have the token-identity problem. There is no `ATL-EUR` versus
`MER-EUR` choice. The euro is the unit of account and banks settle through a
common central bank/clearing system under scheme rules. A EUR balance at Bank
Atlas can pay a EUR balance at another bank because the payment system moves
the same currency claim.

In this plan, each issuer token is a separate liability of a separate legal
entity with a separate reserve. `ATL-EUR` and `MER-EUR` are not the same token
and Bank Atlas does not guarantee MeridianPay's redemption. That is why a
cross-issuer payment needs a clearing layer. The options are:

1. **Use the bank rail for the cross-issuer leg.** Redeem `ATL-EUR` to EUR,
   send SEPA or RTGS to the company's bank or virtual account, then mint
   `MER-EUR`. This is reliable but has two legs and the bank-rail delays above.
2. **Use a common settlement bank or clearing house.** If Meridian keeps its
   reserve at Bank Atlas, Bank Atlas can agree a programme-level clearing
   instruction that debits Atlas's reserve and credits Meridian's reserve after
   both issuers authorize their ledger entries. This can be fast, but it still
   needs legal agreements, separate reserve accounting and Meridian's signature.
   Bank Atlas still cannot mint Meridian's token on its own.
3. **Settle in central bank money or wholesale CBDC.** If the participating
   banks can settle token obligations in central bank reserves, the stablecoin
   layer gains a common settlement asset. This reduces interbank credit and
   settlement risk but is centralized at the central bank.
4. **Interbank swap or clearing network.** Banks and market makers provide
   bilateral or multilateral `ATL-EUR`/`MER-EUR` swaps, netting and liquidity.
   This restores user-level interchangeability at par minus fees, but adds
   counterparty credit risk and requires swap contracts or DvP settlement.
5. **One shared consortium token.** If every bank must use exactly the same EUR
   token, a single issuer or consortium issues one token with shared governance
   and a shared reserve. That removes token fragmentation but also removes the
   per-issuer isolation that this plan is trying to preserve.

So the answer is: the problem already has a working market solution in the
banking system, but only because banks share a currency settlement rail. A
multi-issuer stablecoin does not inherit that rail automatically. Build or
connect to a EUR clearing layer, or keep the normal SEPA/RTGS path as the
cross-issuer fallback.

### 10.9 Dual-rail payments from a virtual bank customer account

Yes, a virtual bank customer can have a payment selector with two rails. Keep
the rails, the accounting and the legal balance separate.

| Recipient | Rail | What moves | Who acts |
|---|---|---|---|
| Another platform customer or external wallet holding the same token | On-chain token transfer | `ATL-EUR` at source address to recipient address | Customer signs; issuer policy checks |
| Another platform customer holding a platform fiat balance | Internal bank or e-money transfer | Platform fiat balance | Licensed bank or e-money operator debit and credit |
| External real bank account | Fiat payout | Token burned, then EUR sent by SEPA or RTGS | Issuer or bank signs burn and executes payout |
| Customer of another issuer | Redeem and mint, or swap and clearing | `ATL-EUR` to `MER-EUR` through a clearing leg | Both issuers or a clearing provider |

**On-chain transfer.** The customer sees `100 ATL-EUR` at `addr_atlas`. To pay
Bob, who has an `ATL-EUR` address `addr_bob_atlas`, Alice signs a transfer of
`100 ATL-EUR` to `addr_bob_atlas`. Bob gets the token after `L1-order`
finality. The Atlas policy checks Alice's input and Bob's output. Bob can hold
the token, transfer it again or redeem it to his bound bank account.

**Fiat transfer to a real bank account.** Alice wants Bob to receive EUR in
his external bank account, not a token. Alice creates a payment order with
Bob's beneficiary details and signs a burn of `100 ATL-EUR`. After finality the
issuer or bank adapter sends 100 EUR through SEPA or RTGS to Bob's verified
bank account. Bob does not need a wallet. Alice's token supply and Atlas's
reserve both fall by 100 EUR. The bank payment carries a payment reference and
an idempotency key.

**Customer account and virtual bank balance.** A virtual bank customer account
may show a fiat balance as well as token balances. Those are different
liabilities:

- A customer fiat balance is a bank or e-money claim. Paying it to another bank
  account is a normal SEPA/RTGS payment executed by the licensed bank or
  e-money operator.
- A stablecoin balance is an issuer token backed by the issuer reserve. Paying
  it to an external bank account is a redemption/burn followed by a bank payout.
- Moving customer fiat into a stablecoin debits the customer fiat account,
  credits the issuer reserve and mints the token. Moving back burns the token,
  debits the reserve and credits the fiat account.

Do not show both the customer fiat balance and the stablecoin balance as claims
on the same euro reserve. That would double-count the backing. The platform
must label which balance is debited and which legal entity owes the customer.

**Own-account withdrawal versus third-party fiat payment.** A withdrawal to the
bank account bound to the customer's address is a redemption. It can be
low-friction because the beneficiary is already verified. Paying a different
person's real bank account is a third-party payment: collect beneficiary name,
IBAN or rail details, purpose, sanctions and AML checks, limits and step-up
authentication. This capability requires a payment licence or a partner bank
that is permitted to execute it. Do not let one `redeem` endpoint silently pay
an arbitrary third-party account.

**Which balance does Alice use?**

- If Alice pays Bob's wallet `addr_bob_atlas`, use Alice's `ATL-EUR` token.
- If Alice pays Bob's real bank account directly from her virtual bank fiat
  balance, use the licensed bank/e-money SEPA rail. No token is burned because
  no token was held for that payment.
- If Alice holds only `ATL-EUR` tokens and wants Bob to receive fiat, burn the
  tokens and let the issuer bank pay Bob's verified account.
- If Bob is another platform customer with a platform fiat balance, the
  platform may credit his fiat account internally and net-settle the banks. That
  is a custodial platform transfer, not an on-chain token transfer, and must be
  reconciled to the reserve.

No rail should silently switch custody. A self-custody token at `addr_atlas`
can move on-chain by Alice's signature or be burned to fiat after her
authorization. A platform fiat balance can move by the platform's licensed
bank/e-money instruction. A bank adapter must never debit one customer's token
or fiat balance without the corresponding signed authorization or approved
payment order.

### 10.10 Prepayment use case: company collects EUR, customer uses either rail

Use case: a company receives an upfront payment from a customer, and the
customer can later use that value either on chain or as fiat to a real bank
account. This is a regulated prepaid or e-money-like product when the value is
redeemable for fiat and transferable. It is not just an internal loyalty point.

Recommended structure: the licensed bank or e-money issuer holds the reserve
and issues the stablecoin. The company is a merchant or programme partner, not
the holder of unrestricted customer cash. If the company itself issues the
token, it must have the appropriate licence and a bankruptcy-remote reserve
trust. Otherwise it may be taking customer funds and issuing e-money without
permission.

Setup:

1. The issuer approves the company as a merchant or programme. The company has
a collection virtual account or reference at the bank.
2. The customer pays 1,000 EUR to the company's virtual account with an invoice
   or customer reference.
3. The bank confirms the credit into the segregated reserve account. The issuer
   mints 1,000 EUR of its token to the customer's bound address `addr_alice`.
4. The company records deferred revenue or a settlement receivable. It does not
   book the 1,000 EUR as unrestricted operating cash while the customer token
   is outstanding. The reserve remains 1:1 against the token supply.

Use option 1, on-chain spend:

1. The customer sends the token from `addr_alice` to the company's address
   `addr_company` (or another approved customer address) on `L1-order`.
2. The issuer policy checks both sides, including allowlist or denylist rules.
   A company can require an allowlist of KYB-approved merchant or customer
   addresses if the programme is closed-loop.
3. After finality the company has the token. It can hold it, apply the invoice
   or prepayment credit, or redeem it to its own bank account. If the customer
   sends to another person's address, that person needs their own verified
   bank binding before redeeming to fiat.

Use option 2, fiat to a real bank account:

1. The customer requests payout from `addr_alice` to a verified external bank
   account. The customer signs a burn of the token.
2. After finality the issuer bank pays EUR from the reserve to the bound
   beneficiary account. Third-party beneficiaries require the payout controls
   above.
3. Token supply and reserve fall together. The customer cannot keep the token
   and also receive the fiat.

Example with split use:

```text
Customer pays 1,000 EUR -> 1,000 ATL-EUR minted to addr_alice
Customer spends 600 ATL-EUR to company address -> company holds 600
Customer burns remaining 400 ATL-EUR -> 400 EUR paid to customer's bank
After company redeems 600: supply 0, reserve 0
```

If the customer instead transfers 400 ATL-EUR to a friend, that friend's
address must bind a bank account before redeeming. Supply remains 1,000 and
the reserve remains 1,000 until the friend or company redeems or burns.

Important legal and accounting rules:

- If the customer can cash out to a real bank account and transfer the token to
  other people, treat it as e-money or a regulated stablecoin, not as a
  non-refundable store credit. Check whether redemption at par, safeguarding,
  disclosure, complaints handling and capital rules apply.
- The company should not spend the prepayment reserve as working capital while
  customer tokens remain outstanding. If it needs liquidity, use a separate
  credit facility and disclose it. Releasing the reserve without burning the
  token breaks the 1:1 backing.
- If the product is closed-loop and only spendable at the company, it may avoid
  some cash-out rules but it also cannot be marketed as a redeemable stablecoin.
  Decide the legal product before writing the wallet UI.
- KYC/AML, sanctions, source of funds and transaction monitoring are needed for
  company collection, on-chain transfers and external payouts. Prepaid value is
  attractive to fraud and money mule schemes.
- Confirm the customer understands whether unused prepayment is refundable, how
  long it lasts, what fees apply and what happens if the company or issuer
  fails. Consumer protection terms must match the actual reserve and legal
  claim.
- The company receiving a token payment should not create a second claim on
  the same reserve. The token it receives is a claim on the issuer; its
  redemption removes supply and the matching reserve. The customer's prepayment
  receivable and the token balance must be reconciled, not double counted.

## 11. Chain changes by phase

L0 already allows `TOKEN_CREATION` and `STABLECOIN_POLICY` as of 2026-12-27.
This plan does not add a stablecoin vault, redeem or attestation block on L0;
Track B issuance stays on `L1-order` unless the operator makes an explicit
fresh-genesis placement decision.

### Phase A: no new block type

- `bigt-ai-core`: add typed `StablecoinProfile` and validation helpers; do not
  change `Token` wire format.
- `bigt-ai-servercore`: add `StablecoinTokenPolicy` for
  `TokenCreationPolicyRegistry`; verify profile, immutable fields on reissue,
  issuer registry commitment and decimals. Extend tests for two issuers and
  cross-issuer isolation.
- `l1-order-server`: keep `TOKEN_CREATION` and `STABLECOIN_POLICY`; no new
  block type; verify existing policy authority is per token.
- Off-chain asset API and bank adapter are separate services; no chain
  deployment is needed for a sandbox pilot.

### Phase B: redemption and reserve attestation on L1-order, after approval

- Append `BLOCKTYPE_STABLECOIN_REDEEM` and, if chosen,
  `BLOCKTYPE_STABLECOIN_ATTESTATION` at the end of `BlockType`.
- Add handlers and consensus validation at confirmation height, conflict keys
  for burn outpoints and attestation version, and store tables.
- Allow the new block types only on `L1-order` via its parameter allow-set.
- Add an activation chainlength and a fresh-genesis or coordinated validator
  upgrade process. Old nodes must not receive an unknown block type name.
- Add L0 negative tests proving production L0 still rejects redeem and
  attestation blocks and has no stablecoin vault path.

Exact file list after approval:

| Area | Files |
|---|---|
| Core profile | `bigt-ai-core/.../core/StablecoinProfile.java` |
| Core attestation | `bigt-ai-core/.../core/StablecoinReserveAttestation.java` |
| Block types | `bigt-ai-core/.../core/BlockType.java` append only |
| Token policy | `bigt-ai-servercore/.../server/stablecoin/StablecoinTokenPolicy.java` |
| Transfer policy | `StablecoinPolicySupport.java`, `StablecoinPolicyHandler.java`, `StablecoinTransferHandler.java` |
| Redeem | new `StablecoinRedeemHandler.java` and registration on `L1-order` |
| Store | store interface, schema and confirmation handlers in servercore |
| Chain allow-set | `l1-order-server/.../OrderMatchL1Params.java` |
| Audit events | `notify-worker` FINALIZED events and reconciliation exports |
| Off-chain | `../wallet/services/asset-api` and a new bank adapter service |

## 12. Phased delivery plan

| Phase | Scope | Exit criteria |
|---|---|---|
| 0. Legal and bank partner design | Select jurisdictions, licence model, issuer agreements, reserve structure, KYC/AML, data protection, 1:1 redemption terms, attestation trust model | Signed sandbox bank partner, approved issuer/legal model, written reserve and payout procedure |
| 1. Multi-issuer profile and registry | Typed `StablecoinProfile`, issuer registry, immutable profile on reissue, two-issuer unit tests, fake bank adapter contract | Two test issuers create two distinct tokens on `L1-order` testnet; cross-issuer policy isolation tests pass; fake tokens rejected by registry |
| 2. Bank adapter and account mapping | Asset API issuer/asset/account/bank-link endpoints, encrypted bank mapping, virtual account support, deposit webhook and statement pull, idempotency tables | Sandbox fiat deposit produces exactly one mint order; duplicate webhook is idempotent; PII never appears on chain or logs |
| 3. Mint and payout orchestration | HSM issuer signing, finality wait, mint ledger, redemption payout, failure retry and reconciliation worker | Deposit, mint, transfer, burn, payout, statement reconciliation all pass against bank sandbox; no double mint or double payout |
| 4. Reserve attestation and production consensus | Signed attestation verification, mint cap enforcement, on-chain anchor if approved, redeem activation/fresh-genesis approval | Independent audit and operator approval; attestation mismatch freezes mint; L0 negative tests pass |
| 5. Pilot and multi-issuer onboarding | One bank and one company, two currencies or products, limits, monitoring, key rotation, incident drill | Successful pilot with full audit export; onboarding checklist for second and third issuer; rollback plan approved |
| 6. Hardening and optional extensions | HSM key rotation, phishing and fake-asset UX, regulator export, optional cross-issuer FX or bridge design | Security review, penetration test and operational runbooks approved |

## 13. Acceptance and test plan

Unit and property tests:

- Profile serialization and validation; unknown schema rejected; immutable
  issuer/currency/class/decimals on reissue.
- Two issuers with different keys, tokens and currencies cannot read, pause,
  freeze, mint or burn each other's token.
- Issuer authority threshold, duplicate signatures, wrong signer and key
  rotation.
- Policy version continuity, effective height, pause, allowlist and denylist
  on input and output sides, order book and cross-token transaction behavior.
- Redeem conservation: token burn amount, `bc` fee conservation, no stablecoin
  output, replay and double-spend rejection.
- Reserve invariant: mint cap, stale attestation, reserve shortfall, duplicate
  bank reference, duplicate webhook and idempotency key replay.
- Bank mapping: encryption at rest, authorization, unlink behavior, failed
  payout retry, wrong currency and closed account.
- Reorg: burn below finality cannot trigger payout; a reorged mint cannot be
  counted in supply; policy unconfirm restores previous policy.
- L0 negative: production L0 rejects redeem and attestation blocks and has no
  stablecoin vault path. Token creation and stablecoin policy are allowed.

Integration and acceptance tests:

1. Bank A and company B each create a token with separate reserve accounts and
   policies. Customer deposits fiat into the virtual account for address `A`
   and sees A's token at `A`. Another customer receives B's token from a
   separate deposit at address `B`.
2. A's issuer freezes address `A` under A policy. B's token transfers continue.
   A cannot freeze B's token.
3. Customer transfers token from `A` to a new address `C`. Confirmation checks
   both sides. `C` must create its own bank binding before redeeming.
4. Customer redeems from `A`. The burn is FINALIZED before payout, and fiat
   goes only to the bank account bound to `A`. A duplicate payout request does
   not pay twice.
5. Bank statement reconciliation matches deposits, mint supply, burns and
   payouts per issuer and currency.
6. Operator suspends issuer A for a missing attestation. Mint stops, existing
   transfers and redemptions remain available per policy and legal rules.
7. L0 continues to run its existing deployment and rejects issuer token paths.

## 14. Decisions required before implementation

1. **Issuer permission model:** off-chain registry only for the pilot, or an
   on-chain issuer allowlist that consensus enforces from a fresh genesis?
2. **Custody model:** the primary model is decided: the customer holds tokens
   at an `L1-order` address and that address is the account. Is a separate
   custodial account product needed for a bank's own app, or can v1 be
   address-only?
3. **Address-to-bank mapping:** does the bank partner provide a dedicated
   virtual account per `(assetId, address)`, or only a shared account with a
   payment reference? How many active addresses per customer are allowed?
4. **Currencies and rails:** which currencies, banks and rails are in the
   first pilot? Do not promise multi-currency until per-currency reserves and
   reconciliation exist.
5. **Reserve attestation:** bank-signed statements, independent auditor
   signatures, or both? What cadence and expiry?
6. **Redemption:** ship consensus `BLOCKTYPE_STABLECOIN_REDEEM` before external
   customers, or use the redemption-address pilot fallback with explicit risk
   acceptance?
7. **Fees and FX:** zero-fee par redemption in v1? Cross-issuer FX is out of
   scope unless a separate regulated product is designed.
8. **Legal freeze and seizure:** if required by an issuer's jurisdiction, add
   the policy freeze and legal-order process; do not add a hidden platform
   seizure key.

## 15. Risks and controls

| Risk | Control |
|---|---|
| Issuer mints without fiat or over reserve | Bank confirmation before mint, unique bank reference, reserve cap, attestation expiry, reconciliation and automatic mint freeze |
| Customer loses access to fiat after burn | Payout intent created before or atomically with burn request, burn finality gate, idempotent retry, issuer dispute runbook |
| Raw bank details leak | Tokenized bank references, encrypted vault, hash-only chain commitments, log redaction, retention policy |
| Fake issuer or fake token | Registry-verified issuer identity, exact `assetId`/`tokenId` resolution, no ticker trust, on-chain allowlist when approved |
| Cross-issuer policy abuse | Per-token authority derived from issuer keys, separate registry entries, policy isolation tests |
| Platform or bank key compromise | HSM, M-of-N, separate mint and policy roles, rotation, rate limits, emergency pause only by that issuer |
| Bank webhook replay or duplicate | Event id deduplication, mTLS or HMAC, timestamp window, unique bank reference and idempotency keys |
| Reserve currency mismatch | Exact currency and minor-unit comparison; reject cross-currency netting; issuer-level segregation |
| Not enough liquidity at bank for payouts | Maintain payout reserve above circulating supply; monitor bank account balance and payout pipeline; issuer liquidity agreement |
| Regulatory change | Issuer registry status, jurisdiction and capability gates; legal review before each new issuer or product |

## 16. Critique, missing pieces and advantages

### 16.1 Hard criticisms

1. **It is not decentralized money.** The bank reserve, issuer licence, KYC,
   bank payout rails and attestor are trusted. Calling it a decentralized
   stablecoin is inaccurate and could create legal or marketing risk.
2. **A reserve at the issuer itself is weak isolation.** In the EUR example,
   `RSV-ATLAS-EUR-1` at Bank Atlas is a claim on Bank Atlas, not a
   bankruptcy-remote asset outside Bank Atlas. If Bank Atlas fails, `ATL-EUR`
   holders lose the bank and may still hold the token. Meridian's reserve at
   Bank Atlas means Bank Atlas failure also hits `MER-EUR`. Legal segregation
   and a third-party trustee or central bank account are required for real
   isolation.
3. **Token fragmentation is a business blocker.** Four EUR tokens are not
   interchangeable. Merchants and users must accept specific issuers or use a
   swap and clearing layer. Network effects may push users back to one issuer,
   undoing the multi-bank benefit.
4. **Attestation is evidence, not truth.** A bank or auditor signature shows
   what the signer claims at one point in time. It does not prove the account is
   unencumbered, not pledged, not a demand deposit subject to set-off, or
   sufficient for liabilities the issuer has not disclosed.
5. **Compliance powers remain central.** Issuers can pause, freeze or reject
   transfers under policy. That is required for regulated payments but is the
   opposite of censorship resistance.
6. **Public chain privacy is weak.** Balances and payment relationships are
   visible. Once a bank links an address to a customer, the customer's payment
   graph is exposed. A privacy design is missing.
7. **Retail custody is unresolved.** A virtual bank customer will not manage
   UTXO keys and seed phrases. Self-custody gives control but loses funds on
   key loss. A custodial wallet gives recovery but needs a licence and creates
   a central operator. The plan cannot promise both without choosing.
8. **A multi-leg fiat path is not a payment network.** Burn, bank payout,
   deposit and mint are separate irreversible steps. Each step can fail, be
   delayed or be reversed. The design is complex compared with one SEPA
   transfer.

### 16.2 Missing pieces before implementation

Priority P0, required before external users:

- **Legal classification and licensing.** Decide whether each token is an
  e-money token, a bank deposit claim, a payment instrument or another
  regulated asset in each target jurisdiction. Resolve MiCA, payment services,
  AML, sanctions, consumer protection, accounting and tax treatment. A company
  needs its own licence or a permitted issuer/bank structure.
- **Reserve trust structure.** Define a bankruptcy-remote reserve trust,
  account control agreement, eligible reserve assets, liquidity policy,
  custody, interest ownership, audit rights, redemption priority and resolution
  if the issuer or reserve bank fails. Do not treat a bank's own deposit as
  safe collateral without legal analysis.
- **Concentration limits.** Limit how much of one issuer's reserve can sit at
  one bank, and limit cross-issuer exposure to the same bank. Publish related
  party and reserve-bank concentration risk.
- **Issuer registry governance.** Decide who approves issuers, how legal
  identity is verified (LEI, BIC, incorporation number, licence), how keys are
  rotated and revoked, how the registry is governed and how disputes work. A
  discretionary registry becomes a central chokepoint. An on-chain allowlist
  needs a concrete block format, activation and fresh-genesis plan.
- **Finality and reorg rule.** Fiat payout is effectively irreversible. Define
  the exact finality condition before burning and paying: L1-order finality
  plus L0 anchor or an explicit confirmation depth. Handle a reorg that removes
  a mint after fiat receipt or removes a burn after fiat payout.
- **Compensation state machine.** Specify what happens when a burn is final
  but the bank payout is delayed or permanently fails, when a bank deposit is
  recalled or reversed after mint, when an issuer HSM is unavailable after a
  deposit, and when two webhooks arrive out of order. A failed payout may need
  a controlled re-mint or reserve refund with fresh authorization. A recalled
  deposit needs a documented recovery or loss rule. Idempotency alone is not
  enough.
- **Reserve attestation protocol.** Define the signed payload, attestor keys
  and threshold, expiry, statement format, period, reserve account mapping,
  liabilities, conflict rules, key rotation and how consensus or the asset API
  enforces a mint cap. Define declared reserve asset composition and haircuts.
- **Redeem block protocol.** Specify UTXO selection, change, `bc` fee, multi-token
  transactions, policy checks on inputs and outputs, replay protection, block
  size limits, store schema and activation. Confirm how the existing
  `plan/stablecoin-policy.md` testnet only labels and §12 blockers affect this.
- **Address and bank binding lifecycle.** Require proof of control of the chain
  address and proof of ownership of the bank account. Define nonce, binding
  version, cooldown, 2FA or step-up, closure, status changes, address reuse,
  migration to a new address and old deposit references. A stolen address
  binding must not redirect someone else's redemption.
- **AML, sanctions and Travel Rule.** Define screening for on-chain transfers,
  third-party payouts, self-hosted addresses, high-risk jurisdictions and
  frozen addresses. Define who screens, who can freeze, how legal orders are
  evidenced, false-positive appeals and data retention. If transfer is limited
  to an allowlist, say so and design the onboarding.
- **Third-party payout controls.** Confirm beneficiary name matching
  (Confirmation of Payee or equivalent), SEPA/RTGS return handling, payment
  limits, cooling periods, fraud/APP scam checks, purpose codes, refund rules
  and who bears loss.
- **Bank adapter specification.** Map ISO 20022 `pain` and `camt` messages,
  SEPA Instant, RTGS, statements, returns, bank holidays, cutoffs, webhook
  signatures, replay windows, idempotency and status codes. Confirm each
  partner bank really offers virtual accounts or a usable reference model.
- **Clearing decision for same-currency issuers.** Pick the v1 cross-issuer
  path: SEPA/RTGS redeem and mint, a clearing house, a swap network or one
  consortium token. Without this, two EUR issuers produce a poor payment UX.
- **Custody and recovery model.** Decide self-custody wallet with recovery and
  guardians, custodial wallet under a licence, or both. Specify lost-key,
  inheritance, mistaken-transfer, wrong-token and victim-recovery policies.
- **Standards and UX.** Define payment URIs or QR payloads with chain, issuer,
  token id and amount, wallet labels, masked bank details, deposit instructions
  and history. Avoid one-ticker display and address-copy mistakes.
- **Operational architecture.** Define high availability of the asset API,
  signer, bank adapter and reconciliation worker. Specify SLOs, alerting,
  reconciliation before status changes, manual review queues, backup, disaster
  recovery, incident response and a bank sandbox with duplicate, delayed and
  out-of-order events.

Priority P1, before scaling to many issuers:

- **Privacy design.** Off-chain or selective-disclosure attestations, zero
  knowledge address credentials, customer graph protection and data retention
  policy. Reconcile this with Travel Rule and audit duties.
- **Formal money model.** Use integer minor units, restrict EUR to two decimals
  and define fee denomination, rounding, maximum supply, overflow and negative
  balance handling.
- **Multi-issuer registry uniqueness.** Use legal entity identifiers and
  licence proof to prevent two issuers claiming the same name or market.
- **Ecosystem and economics.** Define reserve interest ownership, issuer,
  bank, attestor, platform, chain and redemption fees, market-maker incentives,
  merchant acceptance and deposit protection messaging.
- **Formal state model and tests.** Model deposit, mint, transfer, burn, payout,
  failure and reversal as explicit states. Test reorgs, double events, partial
  failures, bank outages, statement mismatch and issuer key compromise.
- **Security review and audit.** Threat-model issuer keys, platform admin,
  bank adapter, webhook forgery, HSM compromise, internal fraud and privacy
  leakage. Pen-test before real money.
- **Scope of L1-order features.** Decide whether stablecoins can be used in
  order matching, contracts or other value paths. Any bypass of issuer policy
  is a critical bug.

### 16.3 Advantages

- **Federated control.** No single issuer or platform key controls all banks.
  One issuer's policy failure does not automatically freeze another issuer's
  token.
- **Clear identity and audit.** Issuer, token id, currency, reserve and policy
  are explicit. Supply and transfers are verifiable on chain, and bank
  statements can be reconciled per issuer.
- **Self-custody option.** A customer can hold and transfer the token without
  relying on one platform's internal balance ledger.
- **Direct fiat mapping.** Dedicated virtual accounts per address give a clear
  cash-in and cash-out path for non-crypto users. Real bank details stay off
  chain.
- **Dual rail.** Customers can send same-token value on chain or pay fiat to an
  external bank account, with each rail clearly identified.
- **Regulatory fit if designed honestly.** 1:1 segregated reserves, issuer
  licensing, KYC/AML, attested statements and direct redemption are closer to
  regulated payment and e-money rules than an uncollateralized token.
- **Incremental chain path.** Reuses token creation (available on `L0` and
  `L1-order`), issuer M-of-N reissuance and `StablecoinPolicy`, keeps L0 free
  of new vault/redeem features, and can run a pilot before adding consensus
  redeem or attestation blocks.
- **Competition and risk pricing.** Multiple issuers can compete on service,
  transparency and fees. Merchants can choose issuers with acceptable
  reserve and credit risk.
- **Bank consortium model.** Banks can share a settlement and audit layer
  without giving one bank control over another bank's liabilities.

### 16.4 Verdict

The idea is good for a **regulated multi-bank EUR payment or tokenized fiat
network**, not for a decentralized stablecoin. Its biggest blockers are not the
solidity of the chain code. They are reserve bankruptcy remoteness, license and
stablecoin classification, same-currency clearing across issuers, irreversible
fiat finality versus chain reorg, fraud/AML and privacy, and retail custody UX.
Do not start external customer onboarding until the P0 legal, bank partner,
reserve trust and failure-compensation decisions are written down and funded.

## 17. Comparison with USDT and USDC

USDT (Tether) and USDC (Circle) are the two dominant fiat-backed stablecoins.
They are the right benchmark for the fiat-backed parts of this plan, not for
the decentralization question. Both are centralized issuer liabilities, not
decentralized stablecoins. This plan is a multi-bank EUR token network, so the
currency and issuer model differ as well.

| Dimension | USDT | USDC | Multi-bank EUR plan |
|---|---|---|---|
| Issuer model | One issuer, Tether | One issuer, Circle | Many banks/companies, each a separate issuer |
| Token identity | One fungible USD token across chains | One fungible USD token across chains | Separate token per issuer and currency; `ATL-EUR` is not `MER-EUR` |
| Backing | Treasury bills, cash equivalents and other reserve assets | Cash and short-dated US Treasuries in regulated custody | Segregated bank deposits per issuer; can add central bank or T-bill rules |
| Reserve risk | Issuer, custodian and reserve composition risk; periodic attestations and regulatory scrutiny | Issuer and custodian risk; more frequent public attestations and audited reports; still exposed to bank failures, as in the 2023 SVB depeg | Issuer bank credit risk and possible concentration if several issuers use one bank; direct bank deposits can be riskier than T-bills unless trust-protected |
| Redemption | Issuer and exchange redemption, business onboarding, minimums and fees | Issuer and exchange redemption, regulated channels, business onboarding | Designed for direct virtual bank account deposit and payout, but bank partner and legal licence are mandatory |
| Freeze and pause | Issuer can blacklist addresses | Issuer can blacklist addresses | Each issuer can pause or freeze its own token; no global platform key, but each issuer remains centralized |
| Liquidity and network | Very deep, multi-chain, accepted by exchanges and merchants | Deep, multi-chain, strong regulated and institutional adoption | Starts with fragmented EUR tokens and no network, liquidity or merchant acceptance |
| DeFi composability | Widely integrated as ERC-20 and on many chains | Widely integrated, standard contracts | Native `L1-order` UTXO token; needs wrapped assets or bridges for EVM DeFi, adding risk |
| Transparency | Historically criticized for reserve transparency; periodic attestations | More frequent attestations and audited reserve reporting | Per-issuer attestations could be more granular, but many small issuers may be less credible than one large audited issuer |
| Regulation | Strong regulatory scrutiny and some EU delisting pressure under MiCA | Actively pursues MiCA and payment regulation; still centralized | Each issuer needs its own licence or bank/EMI structure; compliance is per issuer and per jurisdiction |
| Technical maturity | Years of operation at large scale | Years of operation at large scale | Unbuilt redeem and attestation blocks, unproven bank adapter, new consensus changes and fresh-genesis rollout |
| Decentralization | Low | Low | Low; federated issuer control, still trusted banks and legal issuers |
| Direct bank-account mapping | Not per address; fiat on/off-ramp through issuer, bank or exchange | Similar, not per-address virtual account by default | Core feature: dedicated virtual account per address, but operationally heavy and must be supported by each bank |

What this plan can do better than USDT and USDC:

- A regulated EUR bank consortium can give direct named-bank deposit and payout
  rails instead of relying only on an issuer or exchange. That is valuable for
  B2B payments and corporate treasury.
- Multiple issuers reduce single-issuer and single-jurisdiction dependence.
  One issuer's policy failure does not freeze another issuer's token.
- Per-issuer reserves and statements can be more transparent to a local
  regulator or bank partner than one global reserve report.
- A bank or company can keep its own customer relationship and compliance
  programme instead of ceding it to one global stablecoin issuer.

What USDT and USDC do better today:

- They are one fungible unit per currency. Merchants, exchanges and wallets
  need only one integration. The multi-issuer plan needs swaps, clearing or a
  shared consortium token.
- They have deep liquidity, market makers, exchange listings, merchant
  acceptance and multi-chain reach. A new chain token starts with none of that.
- They have years of operational history, incident response, audits and legal
  precedent. This plan has no production deployment yet.
- Their reserve assets are largely short-dated government securities and cash
  equivalents. A bank deposit reserve is a credit claim on a commercial bank,
  which can fail, as the 2023 USDC depeg showed when Circle disclosed SVB
  exposure.
- Their compliance and regulatory positioning, especially USDC in the EU and
  US, is more developed than a new multi-issuer registry with unproven issuer
  oversight.

What USDT and USDC do not solve:

- They are still single-issuer, centralized, freeze-capable, KYC-gated and
  dependent on banks and reserve custodians. They are not decentralized money.
- USDT has had repeated criticism over reserve transparency and regulatory
  enforcement. USDC is more transparent but still has issuer, bank and
  regulatory risk.
- Neither gives a customer a dedicated external bank account bound to a
  self-custody chain address as the default cash-in and cash-out path.

Competitive conclusion: do not try to beat USDT and USDC at being a global
fungible USD trading token. That is a liquidity and network-effects game they
already win. The defensible niche is a regulated EUR payment network for banks
and companies: direct virtual bank accounts, bank-grade redemption, local
licensing, per-issuer reserve reporting and B2B settlement. For that niche, the
main design choice is whether to offer a single shared consortium EUR token for
liquidity or many per-bank tokens with a clearing layer. The current plan
favors many tokens for issuer isolation, but that is weaker for merchant and
wallet adoption.

### 17.1 Is this the best model for one bank to collect and control payments?

Usually no. If one bank collects customer money and controls both the payment
and payout, the existing banking rail is simpler and stronger than a new
on-chain token:

- A normal bank account or e-money wallet already has an IBAN or payment
  address, SEPA and RTGS connectivity, KYC/AML controls, statements, dispute
  handling, deposit protection or safeguarding rules and regulator oversight.
- A token adds a new consensus dependency, wallet and key custody, reserve
  attestation, smart-contract or redeem-block work, bank adapter development,
  reconciliation, incident response and a new legal classification discussion.
  Those costs are justified only when the token enables something the bank
  account does not, such as multi-institution settlement, self-custody,
  transferability across merchants or programmable escrow.
- A single bank that controls mint, reserve, payout, policy, attestor and
  wallet is just a centralized ledger with extra steps. It does not gain
  decentralization, and it may add operational and regulatory risk.

There is also a conflict of interest in the phrase "the bank regulates itself."
A bank can set its own operational controls, but it cannot exempt itself from
banking, e-money, stablecoin, AML or consumer protection law. The reserve bank,
issuer, attestor, auditor and payment operator should not all be the same
unchecked legal entity.

For a single bank, prefer this order:

1. **Bank account or e-money account plus SEPA/RTGS.** Best for collecting
   customer prepayments and paying merchants or external bank accounts. No token
   is needed. The customer account is the regulated balance.
2. **Tokenized deposit under the bank's existing deposit rules.** Use only if
   the bank needs programmability or 24/7 internal settlement. Reserve and
   accounting must follow deposit, capital, liquidity and resolution rules; do
   not call it a stablecoin if it is a bank deposit.
3. **Bank-issued e-money token or stablecoin under a specific licence.** Reserve
   must sit in a bankruptcy-remote segregated trust or central bank account,
   with independent attestation and clear redemption rights. The issuer cannot
   spend the reserve as working capital. This is justified mainly for a product
   with external transferability or a multi-merchant network.
4. **Federated multi-bank token.** Use only when several banks or companies must
   share a network and no single bank should control the others. Even then, a
   neutral clearing and governance layer is needed; letting one bank control
   the whole network recreates the original centralization problem.

For the prepayment use case, a bank can simply hold customer funds in a
safeguarding or escrow account, let the customer pay the company through its
normal account, and pay out to external bank accounts through SEPA/RTGS. A
stablecoin is justified only if the customer needs a transferable on-chain
balance or the programme needs multiple issuers, self-custody or programmable
settlement. The decision should start from the legal product and customer
rights, not from the token.

### 17.2 "USDC for every bank as issuer"

That is structurally what the multi-issuer plan describes. Each bank becomes
the issuer of its own USDC-like token: Bank Atlas issues `ATL-EUR`, Bank
Borealis issues `BOR-EUR`, MeridianPay issues `MER-EUR` and so on. Each has its
own reserve, mint keys, policy and legal liability.

It is not the same product as USDC:

- USDC is one issuer, one token, one reserve, one brand and one liquidity pool.
  Every exchange, wallet and merchant integrates the same unit.
- "USDC for every bank" is many issuers, many tokens, many reserves and many
  separate credit claims. A customer holding `ATL-EUR` cannot pay a merchant
  that accepts only `BOR-EUR` without a swap, clearing or redemption.
- Each bank's token is still centralized inside that bank. The federation
  removes a single global issuer, not the central control of each token.
- A bank-issued token is closer to a tokenized deposit or e-money token than to
  a single multi-bank currency. The legal treatment depends on whether it is a
  deposit, e-money or a stablecoin under local law.

If the goal is one seamless token accepted by every bank's customers, there are
three alternatives:

1. **One shared consortium token.** A jointly owned issuer or clearing house
   issues one EUR token, with banks as distribution, reserve and redemption
   participants. This gives USDC-like network effects but requires shared
   governance and a shared reserve, so it loses per-issuer isolation.
2. **One global token with banks as redemption agents.** Banks integrate an
existing token such as a EUR stablecoin, hold customer accounts and act as
   on/off-ramp agents. This is simpler for users but cedes the customer
   relationship, brand and economics to the external issuer.
3. **Many bank tokens plus a clearing layer.** Banks keep their own issuance but
   connect through a clearing house, swaps, netting or settlement in central
   bank money. This preserves issuer isolation and local control, but the
   clearing layer must be built, regulated and funded.

The plan currently chooses many bank issuers. That is good for bank autonomy,
local compliance and direct virtual accounts. It is weak for user simplicity and
liquidity. Choose one shared token if network effect matters more than issuer
isolation; choose per-bank tokens only if a clearing layer is part of the
product, not an afterthought.

### 17.3 Is it superior to USDT and USDC?

It can be superior for one specific job, but not as a general global stablecoin.
The dual transfer feature is a real differentiator: a customer has a balance at
an address that can be spent on chain to a company or another customer, or
burned to pay fiat to a real bank account. That is stronger than USDT or USDC
for a closed or regulated bank/company prepayment network with direct virtual
accounts.

It is not automatically superior. It becomes superior only if all of these are
true:

- Every issuer is properly licensed and has a bankruptcy-remote reserve trust,
  not a self-attested deposit at the issuer itself.
- The same-currency tokens are interchangeable for users through a clearing
  house, swap network, consortium settlement or central bank money. Without
  this, `ATL-EUR` and `MER-EUR` fragment the experience.
- A bank partner actually supports dedicated virtual accounts or reliable
  payment references per address at acceptable cost and scale.
- Direct fiat payout works reliably, with clear legal redemption rights, failure
  compensation, AML controls and consumer protection.
- The chain, redeem block, attestation, registry and bank adapters are audited
  and operated at production reliability.
- The target customers value bank relationships, local licensing and B2B
  settlement more than open DeFi composability or 24/7 global exchange
  liquidity.

It loses to USDT and USDC on:

- network effects, liquidity, market makers, exchange listings and merchant
  acceptance;
- ERC-20, EVM and multi-chain composability;
- years of operational history, incident response and legal precedent;
- reserve asset quality if the bank tokens hold commercial bank deposits rather
  than central bank money or short-dated government securities;
- regulatory clarity, especially for USDC in major regulated markets;
- user simplicity if a wallet shows four EUR tokens instead of one.

The honest positioning is: **a regulated multi-bank EUR payment and prepayment
network with direct bank rails**, not "USDC for every bank." That phrase sets
the wrong expectation because it implies one global fungible token. If the
product is sold as one seamless EUR balance, the user experience must hide the
issuer choice while still showing issuer risk, and the clearing layer must be
funded and operational. If that is not built, the multi-bank model is weaker
than one USDC-like issuer.

### 17.4 USDT and USDC as the one-issuer special case

Yes. USDT and USDC are the `N = 1` special case of this model: one issuer, one
token, one reserve, one policy and one brand. Several banks are the `N > 1`
general case.

At `N = 1`:

- There is one fungible unit, so there is no token fragmentation and no
  cross-issuer clearing problem.
- The issuer is still centralized and can freeze, refuse or fail. The
  multi-issuer federation has no role when only one bank is allowed to issue.
- A single bank does not need the registry, per-issuer isolation or clearing
  layer. It can use a USDC-like token or, more simply, its normal bank/e-money
  account and SEPA rails.
- Direct virtual account mapping and dual transfer can still be useful
  features, but they are product features, not decentralization.

If only one bank can create a token, treat it as a single-issuer stablecoin
programme. Do not sell it as a multi-bank network. A single-issuer pilot can
still be the first phase if the registry and token profile are designed so a
second issuer can be added later without changing the first token. Add the
second issuer only when the clearing layer and governance are ready.

For USDT and USDC, the difference from a one-bank version of this plan is not
the token model. It is scale, reserve composition, legal structure, compliance
history and network effects. A single bank's token does not become decentralized
because it uses a chain. It only becomes a regulated bank-issued token.

### 17.5 Exchange on L1-order as the interoperability layer

A native exchange on `L1-order` materially reduces the main weakness of the
multi-issuer model. If `ATL-EUR` and `MER-EUR` can be traded atomically on the
same chain, the user or merchant can convert between issuer tokens without a
separate clearing house or bank leg. A company can accept its preferred EUR
token, and a customer holding another issuer's token can trade into it before
paying. This is a real benefit for the prepayment and merchant use case.

The exchange is a liquidity layer, not a guarantee of par:

- An order book lets the market price issuer risk. Two 1:1 EUR tokens may trade
  at a small spread or a discount if one issuer's reserve, bank or legal
  position is weaker. The exchange does not force 1:1 convertibility. A protocol
  that guarantees par needs a shared reserve, a clearing guarantee or central
  bank settlement.
- Liquidity must be seeded by banks, market makers or the programme operator.
  A thin token can have wide spreads or no buyer. In stress, liquidity can
  disappear exactly when a holder wants to exit. Do not promise that every
  issuer token is always sellable at par.
- If the exchange is a custodial operator or the same platform controls the
  order book, matching, wallets and validators, it becomes a new central
  chokepoint. Prefer non-custodial on-chain order matching and settlement, with
  transparent listing, market-making and delisting rules.
- Stablecoin policy must apply to both legs of an exchange trade. Check inputs
  and outputs at order open, order match and settlement, including allowlist,
  denylist and pause. The exchange must not create a policy bypass.
- Multi-token atomic trades need explicit rules for partial fills, cancellation,
  price-time priority, replay, block size and conflict handling. Verify that
  the matching engine and conflict resolver can settle two issuer tokens without
  one leg succeeding alone.
- The exchange does not replace direct fiat redemption. A holder still needs
  the issuer bank, a bankruptcy-remote reserve and a payout rail to turn the
  token into EUR in a real bank account.
- Wallet UX must show issuer and token, not only `EUR`. Users can choose to
  trade, but they must understand that the resulting token is a different
  issuer's liability.

If the exchange is deep, non-custodial and policy-aware, it can make the
multi-bank model usable without building a separate clearing house first. If it
is thin or operator-controlled, it becomes a single point of liquidity and
control. Add market-maker commitments, listing rules, issuer-risk disclosure
and policy-bypass tests before treating it as the interoperability solution.

## 18. Recommendation

Start with a **closed pilot on `L1-order`**:

- one licensed bank issuer and one approved company issuer, each with its own
  token, HSM M-of-N keys and policy authority;
- one fiat currency per issuer first, with a segregated reserve account and a
  dedicated virtual bank account for each on-chain stablecoin address;
- the customer's `L1-order` address is the stablecoin account, with the `100
  USD` token balance visible at that address and the external bank account
  bound as its cash-in and cash-out endpoint;
- profile/registry validation and the bank adapter first, no new consensus
  block type yet;
- reserve attestations off-chain and reconciliation enforced by the asset API
  for the pilot;
- add the explicit redeem burn block and reserve attestation block only after
  legal approval, operator consensus approval and a fresh-genesis plan.

That ordering proves the multi-bank account mapping and direct fiat flow with
real bank APIs before changing consensus, while keeping L0 untouched.
