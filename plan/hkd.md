# HKD Stablecoin Strategy — Plan (HKDAP + RedCoin + Native L1 HKD)

Status: **Draft — design only, no code yet.**
Revised for `main` @ `6850a824b`, where production L0 rejects token creation
(`334761b72 fix(l0): reject token creation on production Layer 0`).

> **2026-12-27 update:** `Layer0Params` now allows `BLOCKTYPE_TOKEN_CREATION`
> and `BLOCKTYPE_STABLECOIN_POLICY`, so L0 can host native stablecoin issuance
> and policy. The Track B placement below is the pre-change design record;
> `L1-order` remains supported, and issuing Track B on L0 requires a
> fresh-genesis cut and the same licensing/reserve review.
Revised to remove `L1-payment`, the wrapper token and the PSP float bridge.
Revised to add **Track B**: a native HKD token issued on `L1-order`, with a
transfer/mint/redeem API in `../wallet`.

Scope: three distinct tracks, not one asset:

- **Track A — HKDAP (HKD At Par)** — external asset issued by Anchorpoint on
  Ethereum mainnet, HKMA-licensed, institution-only via authorised
  distributors. We **integrate**, we do not issue it.
- **Track B — Native HKD (working name `HKD-X`)** — our own HKD token issued on
  `L1-order`, with 1:1 reserve backing, mint/redeem and a wallet transfer API.
  This is **not HKDAP** and must not be branded as such.
- **Track C — HSBC RedCoin** — external consumer asset embedded in PayMe. We
  **integrate** via the PSP/PayMe API; we do not issue it.

The platform is the technology and settlement layer for A and C. For B, the
platform is also the issuer/operator, subject to the HK stablecoin licensing
regime. The licensed issuer/distributor remains the mint/redeem authority for
A and C; the PSP (PayMe channel) operator remains the licensed custodian of
retail balances.

---

## 1. Goal

Make the three HKD rails usable without weakening the platform's core
invariants:

1. **Track A (HKDAP):** an institution can access HKDAP through an authorised
   distributor, hold it in an allowlisted wallet, settle B2B/RWA flows, and
   reconcile to the issuer's transparency reports.
2. **Track B (Native HKD):** we issue our own HKD token on `L1-order`, backed
   1:1 by an HKD reserve, with auditable mint/redeem and a wallet transfer API
   that can move the token to other users and, where a bridge exists, to other
   systems.
3. **Track C (RedCoin):** a consumer can use RedCoin through PayMe/PSP rails,
   with ledger balances backed by the PSP's own RedCoin/reserve arrangements
   and settlement reconciled to the issuer/PSP.
4. Every on-chain unit is **1:1 backed** by an off-chain HKD reserve, with
   periodic on-chain attestations.
5. Mint and redeem are **auditable end-to-end** (chain event ↔ bank movement).
6. On-chain settlement and redemption are **finality-gated**; retail ledger
   payments are PSP-guaranteed and backed by the PSP's own holdings.

Non-goals for v1: re-issuing HKDAP or RedCoin on our chain, holding customer
fiat, operating a separate retail chain, or providing a public permissionless
DeFi money market. Track B is our own token, not a rebrand of HKDAP.

---

## 2. Chain placement (L0 stablecoin issuance enabled 2026-12-27)

Production `Layer0Params` now allows `BLOCKTYPE_TOKEN_CREATION` and
`BLOCKTYPE_STABLECOIN_POLICY`, so L0 can host native stablecoin issuance and
policy while remaining the BIG settlement/anchor chain. `L1-order` also allows
both block types. The three tracks do **not** share an issuance venue:

| Track | Asset | Issuer | Where the asset lives | Our role |
|---|---|---|---|---|
| **A** | HKDAP (HKD At Par) | Anchorpoint Financial (HKMA-licensed) | Ethereum mainnet; Solana planned | Integrate via authorised distributor/custodian; **no issuance** |
| **B** | Native HKD (`HKD-X`) | Us / our licensed entity | `L1-order`, or `L0` after an operator fresh-genesis choice | Issue, mint/redeem, transfer API, reserve attestation |
| **C** | HSBC RedCoin | HSBC | External HSBC/PSP rails; PayMe channel | Integrate via PSP/PayMe API; **no issuance** |

Why this plan still uses `L1-order` for Track B: the earlier hard blocker
(production L0 rejected token creation) is gone, but L0 still has no issuer
token vault or bridge path. The L0 bridge explicitly treats L1-native tokens
as **not redeemable on L0** (`BridgeService`: a peg-out burn with no L0
`VaultRecord` is ignored). Moving Track B issuance to L0 is now technically
possible but needs a separate operator decision and a fresh genesis; our
native HKD never enters the L0 vault path.

Why `L1-order` for Track B: it already allows `BLOCKTYPE_TOKEN_CREATION` and
hosts the order book, so it supports issuance, transfers and DvP without a new
chain. `L1-evm` also allows token creation but is reserved for an optional
future ERC-20 adapter; `L1-contract` has no token creation.

### 2.1 The three tracks at a glance

| Dimension | A — HKDAP (B2B) | B — Native HKD (ours) | C — RedCoin (retail) |
|---|---|---|---|
| Primary users | Banks, corporates, custodians, RWA platforms | Institutions, merchants, our wallet users | Consumers, merchants, PayMe users |
| First use case | Cross-border trade, tokenized RWA DvP | B2B settlement, wallet transfers, treasury | P2M / P2P everyday payments |
| Canonical chain | Ethereum mainnet | `L1-order` | External HSBC/PSP |
| Issuance | Anchorpoint only | Us | HSBC only |
| Our interface | Distributor/custodian API | Chain RPC + wallet API | PSP/PayMe API |
| Ticket size | Large, batched | Large and small | Small, high volume |
| Finality need | Ethereum `finalized` (~12.8 min) | `L1-order` Casper FFG finality | PSP-final UX; settlement finality where on-chain |
| Compliance | Distributor KYC, allowlist, travel rule | Our licence, reserve, allowlist/freeze | PSP KYC, merchant onboarding, sanctions |
| Availability | Institution beta now | Buildable now | Limited pilot end-2026, GA after |

Tracks A and C are **external assets**; we integrate. Track B is **our asset**;
we issue and operate it. The asset model in §6 applies to Track B (and to any
token we issue), not to A or C.

### 2.2 Track B — Native HKD on `L1-order` + wallet transfer API

This is the track we control end-to-end. It is **not HKDAP** and must not be
marketed as HKDAP.

#### Issuance

Create a token on `L1-order` with:

- `TokenType.currency`
- `decimals=2` (HKD cents)
- `tokenid` = issuer public key
- `signnumber` = issuer M-of-N threshold
- `tokenstop=false` while minting is allowed
- `TokenKeyValues`:
  - `asset.class=stablecoin`
  - `asset.currency=HKD`
  - `asset.issuer=<our licensed entity>`
  - `asset.jurisdiction=HK`
  - `asset.decimals=2`
  - `asset.reserveAttestation=<latest attestation>`
  - `asset.policyHash=<signed policy hash>`

Mint = reissuance (`tokenindex=n+1`) signed by the issuer's permissioned
addresses. Burn = the new `BLOCKTYPE_STABLECOIN_REDEEM` on `L1-order`, or a
treasury redemption address as a pilot fallback. The reserve, trustee and
attestation model must be real before any “1:1” claim is made.

#### Asset API (generic, not `hkd`-specific)

Put the server API in a **separate service**, not in the Expo app:
`../wallet/services/asset-api` (Fastify + Postgres, same style as
`p2p-engine`). A single generic API serves Track B HKD-X, the Track A HKDAP
adapter and the Track C RedCoin adapter. The service is generic; the **asset
registry** decides which backend/adapter handles each asset.

```text
GET  /v1/assets
GET  /v1/assets/{assetId}

POST /v1/assets/{assetId}/transfers
  { from, to, amount, memo, idempotencyKey, signedTx? }
GET  /v1/assets/{assetId}/transfers/{transferId}
GET  /v1/assets/{assetId}/accounts/{address}/balance
GET  /v1/assets/{assetId}/accounts/{address}/history

# Issuer-only, capability-gated; separate auth scope or service
POST /v1/issuance/assets/{assetId}/mint
POST /v1/issuance/assets/{assetId}/redeem
POST /v1/issuance/assets/{assetId}/attestation
GET  /v1/assets/{assetId}/supply
GET  /v1/assets/{assetId}/attestations
```

Asset registry entry (minimum):

```text
assetId        stable internal id: hkd-x | hkdp | redcoin
rail           l1-order | ethereum | psp
tokenId        on-chain token id (null for external assets)
symbol/name    display only; never trusted for accounting
decimals       authoritative, from chain/issuer metadata
issuer         entity id
adapter        native-l1 | hkdap-distributor | redcoin-psp
capabilities   transfer, mint, redeem, allowlist, freeze, webhook
status         active | pilot | disabled
```

#### Why `/v1/assets/{assetId}` and not `/v1/{token}`

- **`{token}` is ambiguous.** It could mean a ticker (`HKD`), a tokenid (long
  hex pubkey), or an internal asset id. Tickers collide and are spoofable —
  Anchorpoint explicitly warns about fake “HKDAP” tokens. Always resolve
  through an asset registry to an authoritative `tokenId`/contract.
- **Not every asset is a bigt-ai `Token`.** HKDAP is an Ethereum ERC-20;
  RedCoin is an external PSP asset. `assetId` decouples the API from the chain
  representation and lets one API route to different adapters.
- **A bare top-level `/{token}` collides** with other resources (`/health`,
  `/transfers`, `/assets`). `/v1/assets/{assetId}/...` is unambiguous and
  extensible.
- **Generic `mint`/`redeem` is dangerous.** Put privileged operations under
  `/v1/issuance/assets/{assetId}/...`, gated by capability and issuer auth.
  Do not let a generic token path imply every asset can be minted.
- **Never trust client-supplied decimals/symbol.** Resolve them from the
  registry/chain before computing amounts.

Signing modes:

- **Non-custodial (best for users):** API builds the unsigned transaction; the
  wallet signs; API broadcasts. Keys never leave the device.
- **Relay:** user signs, API submits to `L1-order` and tracks finality.
- **Custodial (treasury/PSP only):** API signs with HSM/MPC keys; strict access
  control, audit log and separation of duties. Never put these keys in
  `expo-app`.

Operational requirements:

- Idempotency on `idempotencyKey`; store `(assetId, transferId, txId, from, to,
  amount, status)`.
- Wait for the asset's finality source: `L1-order` Casper FFG for HKD-X,
  Ethereum `finalized` for HKDAP, PSP settlement report for RedCoin.
- UTXO selection, change, `bc` fee and consolidation for `l1-order`; HKDAP/PSP
  adapters use their own accounting.
- Allowlist/freeze policy per asset capability; issuer multi-sig for
  mint/redeem.
- Rate limits, mTLS/API keys.
- **Webhooks: reuse `notify-worker`** (`/notify/register`, HMAC, `FINALIZED`
  only). Do not add a second webhook system to the asset API.

Existing code to reuse:

| Need | Existing code |
|---|---|
| Create/mint token | `../wallet/packages/bigtangle-ts/.../wallet/Wallet.ts` `createToken` / `saveToken` |
| Build/sign/submit transfer | `Wallet.payFromList` / `payToList` / `submitTransaction` |
| Client-side L1 transfer | `../wallet/expo-app/sources/services/transaction.ts` `payOnLayer1` |
| Consensus validation | `../blockchain` `TokenCreationService`, `ServiceBaseCheck` |
| Finality webhook | `../blockchain/notify-worker` |

#### “Transfer into other” matrix

| Destination | Feasible? | How |
|---|---|---|
| Other users/wallets on the same `L1-order` | **Yes** | Native transfer via `asset-api` |
| Other L1 chains (`L1-contract`, `L1-evm`, etc.) | **No, not directly** | No L1↔L1 bridge; needs a custodian or a new bridge |
| L0 | **No** | L1-native tokens are not redeemable on L0 |
| Ethereum / Solana | **No, not directly** | Custodial bridge or issue separately on each chain; manage supply |
| Off-chain PSP/PayMe ledger | **Yes** | Ledger transfer + periodic net settlement on `L1-order` |

#### Cross-chain options

- **Custodial bridge (v1 if needed):** an M-of-N operator holds native HKD on
  `L1-order` and issues/mints a representation elsewhere; `floatRef`-style
  idempotency and continuous reconciliation.
- **Trustless bridge (later):** light client/SPV proofs, vaults on both chains,
  replay protection. This is a separate project, not a wallet API change.
- **Do not** describe same-chain transfers as “cross-chain”; they are not.

#### Legal and naming

- Do not call Track B “HKDAP”, “HSBC RedCoin”, or imply HKMA licensing.
- Issuing a HKD-referenced stablecoin in Hong Kong is a regulated activity
  under the Stablecoins Ordinance; confirm the licence/issuer structure before
  minting.
- If it is a closed-loop utility/loyalty token, the legal analysis differs.
- Publish reserve attestations and redemption terms; otherwise it is an
  unbacked token.

#### Acceptance

- Mint/transfer/burn/allowlist/freeze tests green on `L1-order` testnet.
- `asset-api` transfer is idempotent, waits for `FINALIZED`, and reconciles to
  the chain.
- Wallet client can send/receive Track B HKD to another user on `L1-order`.
- Cross-chain is explicitly out of scope until a bridge/custodian is chosen.

---

## 3. Where this fits in the current architecture

| Existing component | Role in this integration |
|---|---|
| `bigt-ai-core` `Token`, `TokenType`, `TokenKeyValues` | Native asset record; `TokenType.currency`; metadata for the stablecoin profile |
| `layer0-server` | BIG mint, settlement, anchors, PoS finality; stablecoin token/policy blocks allowed; **no issuer vault or bridge route** |
| `l1-order-server` | **Track B** native HKD issuance, transfers, order book, RWA DvP, net settlement |
| `l1-contract-server` | Contract events; not an issuance chain in v1 |
| `l1-evm-server` / `bigt-ai-evm` | Optional ERC-20 representation (requires a cross-L1 bridge; not v1) |
| `bigt-ai-bridge` | L0↔L1 BIG vault/peg; **not used for stablecoins or external chains** |
| `notify-worker` | Signed, at-least-once `FINALIZED` webhooks for on-chain settlement and redemptions |
| Ethereum mainnet | **Track A** HKDAP (Anchorpoint); access via authorised distributor/custodian, not our issuance |
| PSP ledger (PayMe channel) | **Track C** RedCoin retail balances, payment intents, merchant settlement. PayMe for Business is merchant-collection only; a consumer ledger requires HSBC-internal or licensed-PSP integration (§8.2) |
| `../wallet` (`packages/bigtangle-ts`, `expo-app`, `services`) | **Track B** wallet client, transaction building/signing, `asset-api` transfer service |
| PoS / Casper FFG | The only source of "final" for on-chain value movement |

### 3.1 Facts that constrain the design

These are taken from the current code and drive the decisions below:

- **L0 and `L1-order` allow token creation and stablecoin policies.** Since
  2026-12-27 `Layer0Params` includes `BLOCKTYPE_TOKEN_CREATION` and
  `BLOCKTYPE_STABLECOIN_POLICY`; `L1-order` already allows both. Other chains
  reject stablecoin creation when the policy block type is absent.
- **The L0 bridge does not handle L1-native assets.** A peg-out burn with no
  L0 `VaultRecord` is ignored. Stablecoins must not be routed through the L0
  vault.
- **There is no L1↔L1 bridge and no external-chain bridge.** Track B stays on
  `L1-order`; Track A stays on Ethereum via a distributor; Track C stays on
  HSBC/PSP rails. Cross-chain movement is a separate bridge/custodian project.
- **`L1-order` supports token creation and the order book**, but not
  `BLOCKTYPE_USERDATA` or `BLOCKTYPE_CONTRACT_EVENT` today. Add `USERDATA` for
  reserve attestations and `BLOCKTYPE_STABLECOIN_REDEEM` for burns.
- **HKDAP is an external Ethereum asset.** Anchorpoint issues it on Ethereum
  mainnet, institution-only via authorised distributors. We cannot re-issue it
  on `L1-order`; we integrate through a distributor/custodian or a bridge.
- **The wallet repo is a client + TS port, not the protocol source of truth.**
  Track B's transfer API belongs in a server service under `../wallet/services`;
  consensus changes stay in the Java `../blockchain` repo.
- **`Token.tokenstop` is permanent**, not a freeze switch: setting it to `true`
  blocks every future reissuance. `Token.revoked` is explicitly
  *informational, not consensus*. A regulated stablecoin needs a reversible
  freeze control separate from both.
- **Reissuance (mint) is already multi-sig controlled.** The permissioned
  address list of the previous token index and its `signnumber` authorize the
  next issuance, which also gives issuer key rotation for free.
- **`notify-worker` only reports `FINALIZED`**, which is the level at which an
  on-chain settlement or redemption may be treated as final.
- **Fees are paid in `bc`.** Retail ledger transfers are off-chain and need no
  `bc`; on-chain settlement/withdrawal transactions pay `bc`, sponsored by the
  PSP or merchant.

---

## 4. Non-negotiable invariants

These become consensus checks (or PSP reconciliation checks where marked):

- **I1 — Supply conservation.** `minted − burned = canonical circulating
  supply` on `L1-order`. Every mint is a reissuance block; every burn is a
  redeem block; the sum is derivable from chain history and reconciled against
  the reserve attestation.
- **I2 — No unbacked mint.** Only the issuer's permissioned multi-sig can
  mint. The mint amount must be covered by the reserve attestation in force at
  the mint's finality height (or by an explicit treasury limit).
- **I2b — PSP ledger conservation (Track C).** `PSP customer claims ≤ the
  PSP's RedCoin/reserve backing on its own rails`. The PSP is responsible for
  the 1:1 backing of ledger balances; we reconcile the settlement references it
  provides. We do not hold a canonical RedCoin treasury on `L1-order`.
- **I3 — Finality-gated on-chain movement.** On-chain settlement, withdrawal
  and redemption are triggered only by a `FINALIZED` chain event. Off-chain
  PSP ledger payments are PSP-guaranteed and must be fully backed (I2b); they
  do not claim chain finality.
- **I4 — Holder eligibility.** If a stablecoin profile declares an allowlist
  domain, both the spender (inputs) and the recipient (outputs) must be
  eligible at validation time. Removing an address freezes its ability to
  spend, which is the enforcement point for sanctions and account closure.
  Retail users who never self-custody are onboarded by the PSP and do not need
  an on-chain address.
- **I5 — Issuer authority is separable from validator authority.** Validators
  order and finalize; they cannot mint. The issuer cannot rewrite history.
- **I6 — Key compromise is survivable.** Track B mint/redeem requires an M-of-N
  issuer key set held in HSMs; no single config key can move supply or
  reserves. Any Track C PSP treasury is also M-of-N, not a single hot key.
- **I7 — Auditability.** Every mint, burn, freeze, reserve attestation and
  net settlement is a chain event with a stable ID, exportable to the regulator
  and reconcilable to the bank statement and PSP ledger.
- **I8 — No PII on chain.** On-chain data is limited to addresses, amounts,
  asset IDs and opaque references. KYC data stays in the issuer/PSP system.

---

## 5. Target architecture

```
  Track A — HKDAP (external)          Track B — Native HKD (ours)
  Anchorpoint on Ethereum             L1-order token (HKD-X)
  authorised distributor/custodian    mint/redeem + reserve attestation
        │                                   │
        │ distributor API                   │ chain RPC + asset-api
        ▼                                   ▼
  B2B/RWA settlement                 wallet users / merchants / treasury
        │                                   │
        └───────────────┬───────────────────┘
                        ▼
                 notify-worker
          FINALIZED webhooks (HMAC, retries)

  Track C — RedCoin (external)
  HSBC/PSP rails + PayMe channel
        │
        │ PSP/PayMe API (merchant-collection only; consumer ledger requires
        │ HSBC-internal or licensed-PSP integration)
        ▼
  retail ledger / merchant settlement

  L0 settlement  ── BIG mint · settlement · anchors · PoS finality
                    (no issuer tokens; no stablecoin vault)
```

### 5.1 Deployment profiles

- **Track A — HKDAP** — external ERC-20 on Ethereum mainnet. We do not issue
  it. Access is through an authorised distributor/custodian (e.g. HashKey,
  Standard Chartered); the token lives in an allowlisted institutional wallet.
  Settlement is Ethereum `finalized` (~12.8 min) and gas applies.
- **Track B — Native HKD** — our own token on `L1-order`, `decimals=2`,
  issuer M-of-N, reserve attestations, `asset-api` transfer service and wallet
  client. The order book can support RWA DvP where both legs are on
  `L1-order`.
- **Track C — RedCoin** — external HSBC/PSP asset. The PSP operates the retail
  ledger (PayMe channel); we integrate via the PSP/PayMe API. The consumer
  ledger is an HSBC-internal or licensed-PSP service; the public PayMe for
  Business API only covers merchant collection (§8.2).
- **No stablecoin vault or bridge route on L0.** L0 can host stablecoin token
  creation and per-token policy blocks since 2026-12-27, but it has no
  issuer-token vault or bridge route. The L0 vault bridge is not used for any
  HKD track.

### 5.2 Track C retail model (no second chain)

PayMe is already a custodial stored-value wallet. Keep the retail ledger
custodial, but note that only an HSBC-internal or licensed-PSP integration can
expose consumer ledger operations to us (§8.2):

- **Retail balances are PSP ledger entries** (instant, cheap, private).
- **The PSP holds the RedCoin/reserve backing on its own rails**; we do not
  mint RedCoin or hold a canonical RedCoin treasury on `L1-order`.
- **Top-up:** user pays HKD via FPS/bank to the PSP; the PSP credits the
  ledger according to its own RedCoin arrangements.
- **Payment:** ledger-to-ledger transfer inside PayMe; no chain transaction.
- **Withdrawal/settlement:** PSP debits the ledger and settles on its own
  rails; if it exposes an on-chain representation, that is a PSP feature we
  consume, not an asset we issue.
- **Merchant settlement:** PSP nets merchant receipts and pays HKD via FPS or
  its own settlement rail.
- **Audit anchor:** the PSP periodically publishes a Merkle root of its ledger
  liabilities (or a net-settlement batch hash); we can anchor the hash on
  `L1-order` via `USERDATA` if the PSP provides it.

This avoids a wrapper token, a float bridge and a second chain. The trade-off
is that retail payments are **not per-payment on-chain**; they are
PSP-guaranteed ledger entries. If per-payment on-chain settlement is required
later, that is a separate PSP/bridge project.

---

## 6. Workstream A — Track B asset model, mint, redeem, controls

**This section applies to Track B (our native HKD on `L1-order`) and to any
token we issue. It does not apply to HKDAP (Track A, external Ethereum) or
RedCoin (Track C, external HSBC/PSP).**

### 6.1 `StablecoinProfile`

Do **not** add fields to the `Token` wire format in v1. `Token` is serialized
into blocks and the store; changing it is a hard fork with migration cost.
Instead:

- Keep `TokenType.currency` as the on-chain type (no new enum value; persisted
  ordinals must not shift).
- Store the profile in the already-serialized `TokenKeyValues`:

```text
asset.class              = "stablecoin"
asset.schema             = "1"
asset.issuer             = "<licensed entity id>"
asset.currency           = "HKD"
asset.jurisdiction       = "HK"
asset.profile            = "HKDAP" | "REDCOIN"
asset.decimals           = "2"
asset.issuanceChain      = "ordermatch"
asset.allowlistDomain    = "<domain token name>" | ""
asset.redemptionMode     = "issuer-treasury" | "psp-ledger"
asset.reserveAttestation = "<latest attestation tx id>"
asset.policyHash         = "<hash of the signed legal/risk policy>"
```

- Add a typed `StablecoinProfile` parser/validator in `bigt-ai-core`
  (`net.bigtai.core.StablecoinProfile`) so consensus code does not parse
  raw strings ad hoc.
- `tokenid` remains the issuer public key (existing model). `signnumber` is the
  issuer M-of-N threshold. `domainName` is the regulated permissioned domain.
- `decimals=2` for HKD cents; reject any other value for a stablecoin profile.

### 6.2 Mint = reissuance on `L1-order`

No new mint primitive is needed. The existing `BLOCKTYPE_TOKEN_CREATION` path
on `L1-order` already supports:

- initial issuance (`tokenindex=0`) with domain signature,
- reissuance (`tokenindex=n+1`) authorized by the previous index's
  permissioned addresses and `signnumber`,
- key rotation by issuing a new index with a new multi-sign address set.

Add a **stablecoin policy check** on top (in
`ServiceBaseCheck.checkFullTokenSolidity` or a dedicated
`StablecoinIssuanceHandler`):

1. `asset.class=stablecoin` and profile fields are well-formed.
2. `tokenstop` must remain `false` for a live stablecoin (a permanent stop is
   only allowed as a terminal wind-down action, explicitly flagged in
   governance).
3. The mint amount is within the reserve/treasury limit carried by the latest
   finalized attestation.
4. The mint references the custody/bank reference in a `TokenKeyValues` memo
   so reconciliation can join chain and bank records.
5. All issuer signatures are valid and from the current permissioned set.

### 6.3 Redeem = explicit burn (new consensus block)

The native model has no burn: a transfer must conserve token value. Sending
coins to a burn address would keep them in the UTXO set and make supply
accounting ambiguous.

Add **`BLOCKTYPE_STABLECOIN_REDEEM`** at the **end** of the `BlockType` enum
(the wire format and `blocks.blocktype` persist the enum **name**, so existing
data is safe; append anyway because some derived/display paths use `ordinal()`)
and allow it on `L1-order`:

- Inputs: stablecoin UTXOs owned by the redeemer (normal signature check).
- Outputs: at most one `bc` fee/change output; **no output of the burned
  token**.
- Consensus rule: for the stablecoin token only,
  `sum(token inputs) ≥ sum(token outputs)`, and the difference is the burn
  amount. All other tokens and `bc` must balance exactly as today.
- The burn is recorded as a first-class event with `(txid, tokenid, amount,
  redeemer, reference)` so `notify-worker` and the issuer's payout service can
  act on it.
- Restrict the block to tokens with a stablecoin profile; do not widen burn
  semantics to every token in v1.
- Activation: height-gated governance flag, same pattern as other consensus
  upgrades, with a testnet activation height and a production activation
  height.

**Fallback if the consensus change cannot ship in the target window:** use a
transfer to an issuer-controlled redemption address and account for
`circulating = issued − redemptionAddressBalance`. This is operationally
simpler but weaker for I1/I7 (it depends on the issuer never re-issuing the
redeemed float). Treat it as a temporary pilot mechanism, not the production
design.

### 6.4 Allowlist, denylist, pause, freeze, seize

On Ethereum, “the issuer can block an asset” is a **token-contract feature**,
not part of ERC-20:

| Ethereum pattern | How it works | Effect |
|---|---|---|
| Denylist / blacklist | `mapping(address => bool)` checked in `_beforeTokenTransfer`; issuer role adds/removes | Blocks send/receive; the balance stays on-chain |
| Allowlist / permissioned token | Only verified addresses can hold/transfer (ERC-3643/T-REX, ERC-1400) | Remove address = freeze both directions |
| Pausable | `Pausable` + role; all transfers revert | Global emergency stop |
| Per-account freeze | `freeze(address)` flag | Blocks that account |
| Seize / burn | Privileged `burnFrom` / `forceTransfer` / `destroyBlackFunds` | Moves/removes the balance |
| Upgradeable proxy | Change logic behind a proxy | Can change rules, but is the riskiest option |

**Blacklist ≠ seizure.** A blacklisted balance remains in the address unless
the contract has an explicit privileged function to burn or force-transfer it.
USDC-style blacklisting blocks transfers but does not seize; USDT-style
`destroyBlackFunds` does.

On bigt-ai, none of this exists by default:

- `Token.revoked` is **informational, not consensus**.
- `Token.tokenstop` only stops future reissuance; it does not stop transfers.
- `server.permissioned` / `access_grant` is a **node-local API gate**, not
  consensus; it cannot freeze UTXOs or stop direct P2P transfers.
- `BLOCKTYPE_TRANSFER` validation currently has no per-address policy; the
  issuer cannot invalidate someone else's UTXO.
- UTXO transfer validation has no per-address policy.

Track B therefore needs a consensus-enforced policy:

- `StablecoinPolicy` record: `tokenId`, `paused`, `mode`
  (`allowlist` | `denylist`), `listRoot` (Merkle root of hashed addresses),
  `authority` M-of-N, `version`, `updatedAtHeight`, `legalRefHash`.
- Policy updates via a new **`BLOCKTYPE_STABLECOIN_POLICY`** (append to the
  enum), signed by the authority; versioned and emitted as an event. Reusing
  `USERDATA` is possible but consensus needs typed data; a dedicated block type
  is safer.
- Transfer check in `ServiceBaseCheck.checkFullTransferSolidity` or a dedicated
  `StablecoinTransferHandler`:
  - if `paused`, reject all stablecoin transfers;
  - for **every input owner and every output recipient**, check eligibility
    (allowlist: must be in the set; denylist: must not be in the set);
  - check both spend and receive. If you only check outputs, a blocked address
    can still spend existing UTXOs; if you only check inputs, it can still
    receive.
- **Granularity:** Ethereum is account-based, so it can block an address or
  pause the contract, but not a specific fungible unit — an ERC-20 balance is
  indistinguishable. Bigt-ai is UTXO-based, so it can block at two levels:
  - **address-level** — every input owner/output recipient (compliance freeze);
  - **outpoint-level** — `blockedOutpoints` (`txid:index`) for surgical cases
    such as stolen funds or a disputed settlement.
  Outpoint-level blocking alone does not stop new outputs to the address, so
  combine it with address-level policy for compliance. Address-level is the
  default; outpoint-level is optional.
- Removing an address = freeze both directions; re-adding = unfreeze. This is
  stronger than `Token.revoked`.
- **Seizure/burn is a separate power.** If the licensing regime requires it,
  add `BLOCKTYPE_STABLECOIN_SEIZE` with authority M-of-N, a legal/court order
  hash, and an optional timelock; it spends blocked UTXOs to a burn/treasury
  output and emits an event. Do not build it unless legally required, and do
  not hide it behind a generic admin flag.
- Roles/keys: separate issuer admin, pauser and blocklister roles; HSM-backed
  M-of-N; two-person approval; audit events. No single hidden admin key.
- Privacy: publish hashed addresses/Merkle root rather than a raw blocklist,
  or use an allowlist domain; a public denylist leaks holder addresses.

For Track A (HKDAP) and Track C (RedCoin), the **issuer/PSP controls
blocking**, not us. We can only block at our custodian/API layer or request a
freeze from the distributor/PSP.

Implementation plan for the Track B policy, block types, store, transfer
checks, seize option and activation: [`plan/stablecoin-policy.md`](stablecoin-policy.md).

### 6.5 Reserve attestations

`L1-order` does not currently allow `BLOCKTYPE_USERDATA`. Add it to
`OrderMatchL1Params.getAllowedBlockTypes()` (it is already a core block type,
so no new enum value is needed). The issuer publishes a signed attestation at
a fixed cadence (daily or weekly):

- total reserve balance, custodial account reference, period,
- hash of the supporting bank statement,
- issuer signatures.

Store only the attestation metadata/hash on chain; never the statement
contents. For Track C, if the PSP publishes a periodic ledger-liability root
and backing proof, we can anchor the hash via `USERDATA`; the PSP remains
responsible for its own backing.

### 6.6 Key ceremony and custody

- **Track B** issuer mint/redeem signers: at least 3-of-5, HSMs, geographically
  split, separate from validator keys and from any Track C PSP key.
- **Track C** PSP treasury: a separate M-of-N key set in HSMs, with documented
  rotation and segregation from our keys (we do not hold it).
- Document rotation (new token index with new multi-sign addresses), recovery,
  and disaster scenarios. Test a full rotation on testnet before production.
- The platform never stores issuer or PSP private keys in application config
  for production. Signing is an out-of-process HSM call.

---

## 7. Workstream B — HKDAP (Track A: external Ethereum integration)

**HKDAP is issued by Anchorpoint on Ethereum mainnet and is institution-only
via authorised distributors. We do not issue or redeem it on `L1-order`; the
mint/redeem flow in §6 does not apply. Our role is distributor/custodian
integration and settlement.**

### 7.1 Access and onboarding

- HKDAP is **institution-only** and available through authorised distributors
  (HashKey Exchange, Standard Chartered, and others as published by
  Anchorpoint). Onboard with a distributor: account opening, KYC/AML, legal
  agreement, allowlisted wallet.
- We do not create the token or a domain on `L1-order` for HKDAP. We create an
  integration account/custody wallet with the distributor.
- Per-institution limits and controls live at the distributor/API layer. Our
  side enforces its own allowlist, approval and reconciliation.
- Verify the official HKDAP contract address per chain through Anchorpoint or
  the distributor; fake “HKDAP” tokens exist.

**Technical facts (verify against the official contract before integration):**

- HKDAP is an **ERC-20 on Ethereum mainnet**, but a **controlled/permissioned
  ERC-20**, not a plain vanilla token.
- Mainnet proxy: `0x87622385F960fcCB3121d6D0A9513bd1D9Bed6cA`; implementation
  `ControllableAHKD` behind an EIP-1967 upgradeable proxy. Treat the proxy
  address as the asset; monitor implementation upgrades.
- Reported decimals: **6** (not 2). Read `decimals()` from the contract and
  store it in the asset registry; never hardcode 2 for HKDAP.
- Contract features include mint, burn, pause, forced-destroy, blacklist,
  freezing, KYC activation, and deposit/redemption whitelists.
- Every holder wallet must be **whitelisted by an authorised distributor**
  before it can transact. A transfer to a non-whitelisted address can revert.
- The ERC-20 logic is custom, not the standard OpenZeppelin implementation.
  Do not assume standard `transfer`/`transferFrom` behavior; handle
  permissioned and pause/freeze reverts explicitly.
- Verify the contract address from Anchorpoint/distributor channels; do not
  trust the symbol or a token list alone.

### 7.2 Integration options

| Option | What it means | Complexity |
|---|---|---|
| **Distributor/custodian API** (recommended) | Hold HKDAP with the distributor; call their API for balances, transfers, mint/redeem and statements | Low–moderate; no direct chain custody |
| **Direct Ethereum** | Allowlisted institutional wallet, HSM/MPC, gas/nonce management, `finalized` tag, `SafeERC20`, reorg handling | Moderate–hard; only if we are an institution/distributor |
| **Bridge/wrap to `L1-order`** | Custodial or trustless bridge, supply invariant, replay protection, redemption path | Hard; separate project, not v1 |
| **Merchant-only** | Use HKDAP/PayMe as a checkout rail without holding the token | Low; but not a B2B settlement position |

### 7.3 Settlement and RWA DvP

- **Ethereum-only DvP:** if the RWA token is also on Ethereum, use an atomic
  swap/escrow contract; wait for Ethereum `finalized` (~12.8 min); account for
  gas and public visibility of amounts.
- **Hybrid HKDAP + `L1-order` RWA:** cross-chain DvP is **not atomic**. Use a
  custodian/escrow with a timeout/refund path, or keep both legs on one chain.
  Do not claim atomic cross-chain settlement.
- **B2B transfers:** execute through the distributor API, batch where possible,
  and reconcile each transfer to the distributor statement.
- **Complex RWA logic:** if it needs general contract execution, decide whether
  Ethereum or `L1-contract`/`L1-evm` is the home; a bridge is required either
  way.

### 7.4 Cross-border and fiat rails

- **ISO 20022 adapter** (off-chain service): map `pacs.008` / `pacs.009` /
  `camt.053` to transfer and redemption references. Store only the opaque
  end-to-end ID and a hash; PII stays in the bank/PSP system.
- **FPS** for HKD on/off-ramp and redemption via the distributor/issuer.
- **Correspondent bank / SWIFT** for cross-border fiat legs; do not put SWIFT
  messages on chain.
- Idempotency: every fiat instruction carries a unique `endToEndId`; the
  payout service is idempotent on `(chainTxId, endToEndId)`.

### 7.5 Reserve attestation and reporting

- Use Anchorpoint's transparency reports and the distributor's statements as
  the reserve source of truth.
- Reconcile our positions: `distributor balance` vs `our ledger` vs `bank
  statement`. Do not anchor HKDAP reserve attestations on `L1-order` as if we
  issued the asset; we may anchor a reference/hash for audit.
- Provide regulator/auditor export: transfers, redemptions, statements and the
  mapping to the distributor references.

---

## 8. Workstream C — HSBC RedCoin (Track C: external/PSP integration)

**RedCoin is HSBC's external asset. We do not issue or redeem it on
`L1-order`; the mint/redeem flow in §6 is Track B only. Our role is PSP/PayMe
API integration and settlement.**

### 8.1 Model

- RedCoin is **HSBC's external asset**; we do not mint it or hold a canonical
  RedCoin treasury on `L1-order`.
- The **PSP ledger** (PayMe channel; path A or B in §8.2) holds customer
  balances; the PSP is responsible for the 1:1 backing of those balances on its
  own rails.
- Consumers and merchants transact in the ledger. The PSP settles net positions
  on its own rails and handles redemption through HSBC.
- Our platform integrates via the PSP/PayMe API and can record settlement
  references/anchors on `L1-order` for audit.
- No retail user needs `bc`, an on-chain address, or direct interaction with
  `L1-order`.

### 8.2 What PayMe actually exposes

**PayMe for Business is a merchant-collection API, not a consumer wallet/ledger
API.** The HSBC Developer Portal issues credentials to a registered business so
it can create payment requests/PayCodes, send customers to PayMe to confirm,
receive payment status, and perform refunds. It does not expose third-party
debit/credit of consumer PayMe balances, a general ledger, or a P2P transfer
API. Self-service onboarding is currently limited to HSBC Business Internet
Banking customers, and the programme is described as working with selected
partners.

So "PSP/PayMe ledger" is an **architectural role and a P0 partnership
assumption**, not an existing public API. One of these must be true:

| Path | What it means | What we build |
|---|---|---|
| **A. HSBC-internal integration** (most likely for "HSBC RedCoin in PayMe") | HSBC is issuer and PayMe operator; the RedCoin ledger is an internal HSBC service | We expose chain APIs and settlement; HSBC integrates internally. No consumer ledger API is exposed to us. |
| **B. Licensed PSP/SVF integration** | A licensed stored-value/wallet operator provides the retail ledger API; PayMe may be a channel | A PSP adapter + merchant settlement service; the PSP holds customer balances and treasury backing. |
| **C. Merchant-only PayMe integration** | Use PayMe for Business to collect HKD at checkout | A payment-gateway adapter; consumers pay with their existing PayMe balance, not RedCoin. No consumer RedCoin ledger. |
| **D. Pilot fallback** | Manual/CSV reconciliation with the PSP | Temporary only; not GA. |

The API surface to confirm in P0, whichever path applies:

- partner/sandbox access, credential model and expiry;
- payment request/intent create, status, refund and webhook signature;
- settlement report and reconciliation fields;
- consumer ledger debit/credit (only internal or licensed PSP; **not** public PayMe);
- FPS/bank payout API for merchant fiat;
- rate limits, idempotency and error codes.

If the answer is path C, the plan changes materially: PayMe is a fiat
checkout rail, not a RedCoin retail ledger, and the "consumer-first RedCoin
embedded in PayMe" goal is not achievable without an HSBC-internal or licensed
PSP integration.

**Deposit/withdraw of PayMe:** the public PayMe for Business API does **not**
expose consumer top-up or withdrawal; it covers merchant payment requests and
refunds. A `redcoin-psp` deposit/withdraw rail is therefore only available under
path A or B. Under path C, mark deposit/withdraw **disabled** and use
`hkd-fps` (bank/FPS) for fiat on/off-ramp. See
[`plan/hkd-payin-payout.md`](hkd-payin-payout.md) §7.1.

### 8.3 PayMe integration shape (assuming path A or B)

- Payment intent: merchant/PSP creates an intent with amount, currency,
  reference, expiry, and a merchant settlement account.
- Wallet: the PayMe/PSP side moves the ledger balance inside its own systems;
  keys for ledger authorization stay in the PSP's HSM/wallet infrastructure.
- Status: ledger payment is instant and PSP-final for UX; on-chain settlement
  and withdrawal are separate, finality-gated steps.
- Refunds: a reverse ledger entry referencing the original intent ID.
- Recurring/standing instructions: off-chain scheduler creates a new intent
  per period; the chain stays stateless.
- QR: encode the payment intent ID, not a reusable static address.

### 8.4 Payment and settlement lifecycle

```text
create intent ──► PSP ledger debit/credit (instant, PSP-final)
      │                              │
      │                              ▼
      │                     merchant ledger balance
      │                              │
      ▼                              ▼
  expiry/refund            periodic PSP settlement
                                 │
                                 ▼
                    PSP settlement on its own rails
                         (or fiat payout via FPS)
                                 │
                                 ▼
                    settlement report → notify-worker → ERP
```

- Ledger payments are not chain transactions; they are PSP-guaranteed and
  backed by the PSP's own reserves/holdings.
- Net settlement: the PSP batches merchant/consumer net positions and settles
  on its own rails (or on a chain it controls); if it exposes an on-chain
  settlement, that is a PSP feature we consume.
- Withdrawal/self-custody: PSP's own process; we do not mint or transfer
  canonical RedCoin on `L1-order`.
- Reconciliation: daily `PSP liabilities` vs `PSP backing` vs `bank reserve`
  inside the PSP; our platform reconciles the settlement references it
  receives.

### 8.5 Merchant settlement and redemption

- Merchant receives a ledger balance or a fiat payout through the PSP.
- Any on-chain RedCoin representation is a PSP/HSBC feature; we do not burn or
  release canonical RedCoin on `L1-order`.
- Settlement cadence (T+0/T+1) is a business configuration, not a chain
  parameter.
- Chargebacks and disputes are off-chain; our platform only records the
  settlement references it is given.

### 8.6 Fees, throughput and privacy

- **Fees:** ledger transfers are free/cheap and need no `bc`; the PSP bears its
  own rail costs.
- **Throughput:** the PSP ledger handles retail volume; `L1-order` is not in the
  retail payment path.
- **Privacy:** retail payments stay in the PSP ledger; no PII on chain.
- **Tiered KYC:** small-value wallets with capped balance/velocity; full KYC
  for higher limits; sanctions screening at the PSP.
- **Audit anchor:** if the PSP publishes a periodic ledger-liability Merkle
  root, we can anchor the hash on `L1-order` via `USERDATA`; otherwise we store
  it off-chain.

---

## 9. Workstream D — Interop and liquidity

- **Track A (HKDAP):** Ethereum mainnet; move it only through the distributor
  or a future bridge. Do not pretend it is native on `L1-order`.
- **Track B (Native HKD):** `L1-order` is its home. Same-chain transfers are
  native; cross-chain movement requires a bridge/custodian (not v1).
- **Track C (RedCoin):** lives on HSBC/PSP rails; our integration is the API,
  not a chain deployment.
- **L0:** can host stablecoin issuance and policy blocks, but has no
  stablecoin custody, vault or bridge route. L0 continues to mint BIG, anchor
  L1 checkpoints and settle BIG.
- **ERC-20 representation (deferred):** only relevant to Track B if we later
  bridge it to an EVM chain. It must normalize `decimals` (2 → 18) and
  mint/burn only through the bridge authority.
- **Order book / DEX:** list Track B HKD against `bc` on `L1-order`. HKDAP or
  RedCoin can be listed only if a wrapped/bridged representation exists; do not
  list a ticker that is not actually held.
- **Market making:** contract a market maker for the Track B pair so users can
  move between HKD and `bc` without large slippage.
- **Fiat on/off-ramp:** FPS for HKD; correspondent banking for cross-border;
  ISO 20022 for corporate messages. All fiat legs are off-chain and
  idempotent against chain IDs.

### 9.1 Pay-in / pay-out (Binance-style multi-rail)

We need the same deposit/withdraw experience Binance provides across networks:
select asset + rail, get a deposit address, wait for confirmations, credit;
select rail + address, quote fee/min/max, approve, send, track status.

For HKD the rails are **different assets**, not one token on several chains:

- `hkdap-ethereum` — HKDAP ERC-20 on Ethereum (Anchorpoint, via distributor).
- `hkd-x-l1` — our native HKD on `L1-order`.
- `redcoin-psp` — RedCoin on HSBC/PSP rails.
- `hkd-fps` — fiat HKD via FPS/bank.

So decide up front:

- **A. Per-rail balances** — no conversion; `HKDAP (Ethereum)` and `HKD (L1)`
  are separate. Safest, smallest legal scope.
- **B. Unified HKD balance** — one balance, custodial treasury/conversion
  across rails. Binance-like UX, but it is a licensed custody/money-transmission
  product with reserve proof and daily reconciliation.
- **C. Hybrid** — unified display, per-rail settlement, conversion only where
  explicitly enabled.

Do not present HKDAP and native HKD as a “network switch” unless B is approved;
that is a conversion, not the same asset.

Reference API shape (modeled on Binance `/sapi/v1/capital/...`):

```text
GET  /v1/capital/config                 # assets + rails (networkList analog)
GET  /v1/capital/deposit/address        # address + memo/tag + expiry + QR
GET  /v1/capital/deposit/history        # status, confirmations, travel rule
POST /v1/capital/withdraw/quote         # fee, min/max, ETA, rail busy
POST /v1/capital/withdraw/apply         # address, memo, amount, client ID
GET  /v1/capital/withdraw/history       # status, txid, fee
POST /v1/capital/withdraw/confirm       # 2FA/approval
```

Statuses follow Binance's model:

- Deposit: `PENDING → CONFIRMING → CREDITED_LOCKED → SUCCESS`, plus
  `WRONG_DEPOSIT`, `WAITING_USER_CONFIRM`, `REJECTED`.
- Withdrawal: `REQUESTED → AWAITING_APPROVAL → PROCESSING → SENT → COMPLETED`,
  plus `FAILED`, `CANCELLED`.

Full design: [`plan/hkd-payin-payout.md`](hkd-payin-payout.md).

---

## 10. Workstream E — Compliance, risk and security

### 10.1 Regulatory

- **Track A:** Anchorpoint is the issuer; we are a distributor/custodian user.
  Confirm the distributor agreement and our regulatory status.
- **Track B:** we are the issuer/operator. Issuing a HKD-referenced stablecoin
  is a regulated activity under the Stablecoins Ordinance; confirm the licence
  or licensed-partner structure, reserve custody/trustee, redemption at par,
  disclosure, audit, governance and incident reporting **before** minting.
- **Track C:** HSBC is the issuer; the PSP (PayMe channel) operator is the
  licensed custodian of retail balances. Map the stored-value-facility /
  e-money safeguarding rules to the PSP ledger.
- Define the legal entity that operates each chain deployment and the data
  processing agreement for KYC data.

### 10.2 AML / KYC / sanctions

- Onboarding: identity verification, beneficial ownership, sanctions/PEP
  screening, risk rating.
- Ongoing: transaction monitoring rules (velocity, structuring, counterparty
  risk), sanctions rescreening, and travel-rule data exchange for transfers
  above the applicable threshold.
- Enforcement: allowlist removal freezes on-chain receipt/spend; PSP ledger
  freeze blocks retail balances. Document the escalation path and customer
  communication.
- Record keeping: retain KYC and transaction records per HK requirements;
  exportable audit log.

### 10.3 Security

- Threat model by track:
  - **A:** distributor/custodian compromise, Ethereum contract risk, gas/MEV,
    reorg/finality, allowlist errors.
  - **B:** issuer key compromise, mint/burn abuse, reserve mismatch, validator
    collusion, replay, double-spend, reorg, webhook spoofing, API abuse.
  - **C:** PSP ledger compromise, reconciliation failure, PayMe API scope,
    merchant fraud, chargebacks.
- Controls: HSM-backed multi-sig, separation of duties, four-eyes approval
  for mint/redeem, rate limits, mTLS for institutional APIs, HMAC for
  webhooks, replay protection, and a bug bounty/pen-test before GA.
- **Track B:** per-epoch mint caps, independent reserve reconciliation,
  emergency freeze, and a tested wind-down that can stop minting, burn/redeem,
  and settle to fiat.
- **Track A:** verify the official contract address, use `finalized`, monitor
  distributor statements and on-chain balance drift.
- **Track C:** per-epoch settlement caps, independent PSP reconciliation, and
  an emergency pause.
- Chain: monitor for consensus divergence, unexpected reorgs, and stalled
  finality; page on-call.

### 10.4 Privacy and data residency

- No PII on chain (I8); only opaque references.
- HK PDPO compliance for off-chain data; data residency in HK where required.
- Minimize linkage: retail payments stay off-chain; use separate merchant
  accounts and no unnecessary memo fields.

### 10.5 Incident response

- Runbooks: mint incident, redemption backlog, reserve mismatch, ledger/chain
  shortfall, key compromise, chain halt, webhook outage, sanctions hit.
- Communication: regulator, issuer, PSP, merchants, and counterparties.
- Circuit breakers: pause mint, pause redeem, pause on-chain transfers, pause
  ledger payments, freeze asset; each with an owner and a tested procedure.

---

## 11. Workstream F — Operations and observability

- **Environments:** local/dev → shared testnet → issuer/PSP staging →
  production pilot → GA. No production data on testnets.
- **Metrics:** canonical supply per asset, mint/burn volume, on-chain transfer
  count, net settlement volume, PSP ledger liabilities, treasury balance,
  finality latency, failed transactions, webhook delivery rate and lag, reserve
  mismatch, allowlist changes, frozen addresses.
- **Dashboards:** canonical supply vs reserve; PSP liabilities vs treasury;
  issuer/PSP key health; HSM availability.
- **Alerting:** supply/reserve delta, ledger/treasury shortfall, finality
  stall, settlement without a matching ledger batch, webhook failure streak,
  unexpected mint authority use.
- **Runbooks:** issuance, redemption, net settlement, key rotation, freeze,
  unfreeze, chain upgrade, reserve attestation, disaster recovery.
- **On-call:** chain team + issuer ops + PSP ops with a shared escalation
  matrix.

---

## 12. Phased delivery and milestones

`T0` = plan approval and issuer/PSP technical contacts in place. Durations are
working estimates; the end-2026 retail target is **very tight** (roughly eight
weeks from the date of this plan) and should be treated as a limited pilot, not
general availability.

| Phase | Duration | Deliverables | Exit gate |
|---|---|---|---|
| **P0 — Discovery & legal** | 2–3 weeks | Track A distributor agreement; Track B licensing/reserve/trustee; Track C PSP/PayMe API scope (merchant-only vs internal/PSP ledger); data-processing terms; threat model | Signed architecture + compliance sign-off |
| **P1 — Track B asset model** | 3–4 weeks | `StablecoinProfile`, policy validation, mint via reissuance, allowlist/freeze, `USERDATA` enabled on L1-order, key ceremony on testnet | Testnet mint/transfer/freeze tests green |
| **P2 — Track B redeem/burn** | 3–4 weeks | `BLOCKTYPE_STABLECOIN_REDEEM`, activation height, reconciliation events, payout idempotency | Burn supply accounting + payout tests green |
| **P3 — Track B asset API + pilot** | 3–5 weeks | `../wallet/services/asset-api`, asset registry, client `payOnLayer1`, issuer mint/redeem endpoints, idempotency, `notify-worker` finality, allowlist/freeze | Two wallet users transfer HKD-X end-to-end; API reconciliation exact |
| **P3b — Track A HKDAP pilot** | 4–6 weeks | Distributor/custodian onboarding, allowlisted wallet, transfer/redemption, reconciliation to distributor statements | Two institutions settle a real (or shadow) trade end-to-end |
| **P4 — Track C RedCoin pilot** | 4–6 weeks | PSP/PayMe adapter (path A/B confirmed in P0), payment intents, merchant settlement, audit references | Closed pilot with a small merchant set; PSP reconciliation exact |
| **P5 — Hardening & GA** | 4–6 weeks | Pen test, DR drill, regulator/auditor export, runbooks, on-call | Security + compliance + ops sign-off |

Critical path for **Track B**: **P1 → P2 → P3**. It is the track we control and
the fastest to a working end-to-end transfer. **Track A** depends on the
distributor (P0/P3b) and is mostly integration, not chain engineering. **Track C**
depends on the PSP/PayMe API scope (P0/P4) and is the least controllable. The
burn primitive (P2) is on the critical path for Track B production redemption;
the fallback redemption-address mechanism can unblock a pilot but not GA.

---

## 13. Test plan and acceptance gates

### 13.1 Unit / property tests

- **Track B** `StablecoinProfile` parsing and rejection of malformed/unknown
  fields.
- **Track B** mint: initial issuance, reissuance, wrong signer, wrong threshold,
  amount over reserve/treasury limit, `tokenstop` violation, decimals
  violation.
- **Track B** burn: conservation (`minted − burned`), no token output, fee
  handling, wrong token type, replay.
- **Track B** allowlist/freeze: eligible/ineligible input and output, removal
  freezes spend, re-add restores, freeze/unfreeze authority signature.
- **Track B** wallet API: idempotency, retry after broadcast, UTXO selection,
  change, `bc` fee, finality wait.
- **Track A**: contract address verification, `finalized` polling, reorg
  handling, distributor statement reconciliation.
- **Track C**: PSP ledger debit/credit idempotency, refund, settlement report
  parsing, liability root changes.

### 13.2 Integration / end-to-end

- **Track A (HKDAP):** distributor onboarding → allowlisted wallet → transfer
  → Ethereum `finalized` → reconciliation to distributor statement. No mint or
  burn on `L1-order`.
- **Track B (Native HKD):** issuer mint → wallet API transfer to another user →
  finality → webhook → balance update; redeem/burn → FPS payout →
  reconciliation.
- **Track C (RedCoin):** PayMe top-up → ledger payment → merchant settlement →
  PSP reconciliation.
- Reorg/finality: Track B on-chain transfers/settlements are reported only
  after `FINALIZED`; Track A uses Ethereum `finalized`; a reorg below the
  finalized checkpoint is refused.
- Webhook: HMAC verification, retries, at-least-once dedupe, disabled after
  repeated failures.

### 13.3 Performance / resilience

- Track B transfer throughput, batching, UTXO consolidation and wallet API
  latency p50/p95/p99.
- Track B DB growth and index behavior for transfer/redemption volume.
- Track A Ethereum gas/confirmation latency and distributor API limits.
- Track C PSP ledger throughput and settlement report volume.
- Failure injection: validator down, wallet API down, notify-worker down, HSM
  unavailable, distributor/PSP API down, DB failover.

### 13.4 Security / compliance

- Pen test of the Track B wallet API, issuer signing service, webhook receiver.
- Key ceremony rehearsal and rotation drill for Track B issuer keys and any
  Track A custody keys.
- Sanctions/freeze drill with a test address (Track B) and a test ledger
  account (Track C).
- Auditor walkthrough of the export and reconciliation for each track.

### 13.5 Acceptance gates

- **G1 (Track B):** supply reconciliation is exact across `L1-order`, issuer
  ledger and bank statement for 30 consecutive days.
- **G2 (Track B):** wallet API transfers are idempotent and reported only after
  `FINALIZED`.
- **G3 (Track A):** holdings and transfers reconcile to the distributor
  statement; contract address verified.
- **G4 (Track C):** PSP liabilities reconcile to the PSP's backing and
  settlement reports.
- **G5:** freeze/unfreeze and key-rotation drills pass.
- **G6:** security and compliance sign-off for each track that goes live.
- **G7:** rollback/DR drill passes within the agreed RTO/RPO.

---

## 14. Risks and open questions

| # | Risk / question | Track | Impact | Mitigation / decision needed |
|---|---|---|---|---|
| 1 | Who is the issuer/operator for each track, and what is our legal role? | A/B/C | Blocks licensing and liability | Legal sign-off in P0 |
| 2 | Track B has no HKMA licence or reserve/trustee structure | B | Cannot legally issue a stablecoin | Licence or licensed partner; trust account; attestations; legal review |
| 3 | Track B is branded like HKDAP | B | Misrepresentation / regulatory breach | Clear `HKD-X` branding; no HKDAP/HSBC claims; legal review |
| 4 | HKDAP is external Ethereum; no native issuance on our chain | A | Architecture mismatch | Distributor/custodian integration; bridge only as a separate project |
| 5 | **PayMe for Business is merchant-collection only** — no public API to debit/credit consumer PayMe balances | C | Blocks the retail ledger model | P0 partner confirmation; require HSBC-internal integration or a licensed PSP ledger; otherwise PayMe is a fiat checkout rail |
| 6 | No L1↔L1 or external-chain bridge | B | “Transfer into other” limited to same-chain | Build a custodian/bridge as a separate project; do not overpromise |
| 7 | Track B burn consensus change ships late | B | Redemption GA | Start P2 early; fallback redemption address for pilot only |
| 8 | Track B wallet API key custody | B | Theft/loss | Non-custodial signing by default; HSM/MPC for treasury; no keys in app |
| 9 | `tokenstop` is permanent and `revoked` is informational | B | No emergency freeze | Add reversible policy freeze (§6.4) |
| 10 | `L1-order` has no contract events; DvP is order-book only | B | Complex RWA blocked | Keep v1 to order-book DvP; future contract-chain work |
| 11 | Public UTXO graph vs privacy expectations | B | Regulatory/customer risk | One-time addresses for users; no PII; disclose pseudonymity |
| 12 | Track A gas/finality/privacy | A | Settlement UX and confidentiality | Distributor batching; Ethereum `finalized`; consider permissioned rails |
| 13 | Track C PSP custody/safeguarding | C | Trust and audit risk | Licensed PSP, M-of-N, daily proof, disclosure |
| 14 | Reserve attestation trust model (issuer-signed vs third-party audited) | B | Credibility | Independent auditor/trustee; anchor hash on chain |
| 15 | Liquidity for Track B HKD/`bc` pairs | B | User experience | Market-maker agreement before launch |
| 16 | End-2026 retail target | C | Delivery risk | Scope a limited pilot; GA in 2027 |

---

## 15. File-level change map

| Area | Track | File / module | Change |
|---|---|---|---|
| Profile model | B | `bigt-ai-core/.../core/StablecoinProfile.java` (new) | Typed schema, parser, validation |
| Metadata keys | B | `bigt-ai-core/.../core/Token.java` | Constants for `asset.*` keys; no wire-format change |
| Block type | B | `bigt-ai-core/.../core/BlockType.java` | Append `BLOCKTYPE_STABLECOIN_REDEEM`; optionally `STABLECOIN_POLICY` and `STABLECOIN_SEIZE` at the end |
| Policy checks | B | `bigt-ai-servercore/.../service/base/ServiceBaseCheck.java` | Stablecoin issuance/transfer/redeem validation; allowlist/denylist/pause; optional seize |
| Redeem handler | B | `bigt-ai-servercore/.../layer0/handler/StablecoinRedeemHandler.java` (new) | Burn validation and confirmation |
| Issuance handler | B | `bigt-ai-servercore/.../layer0/handler/StablecoinIssuanceHandler.java` (new) | Mint policy on top of token creation |
| Issuance chain params | B | `l1-order-server/.../params/OrderMatchL1Params.java` | Allow `STABLECOIN_REDEEM` and `USERDATA`; keep `TOKEN_CREATION` |
| Asset API | A/B/C | `../wallet/services/asset-api` (new) | Generic `/v1/assets/{assetId}` API + registry; transfer/balance/history; per-asset adapter; issuer endpoints separate; reuse `notify-worker` for webhooks |
| Wallet client | B | `../wallet/packages/bigtangle-ts`, `../wallet/expo-app/sources/services/transaction.ts` | `createToken`/`saveToken`, `payOnLayer1`, `payFromList`, `submitTransaction`; UI for HKD-X |
| HKDAP adapter | A | `../wallet/services/hkdap-adapter` (new) or distributor SDK | Distributor/custodian API client, allowlisted wallet, Ethereum `finalized` polling, statement reconciliation |
| PSP adapter / merchant settlement | C | `../wallet/services/psp-settlement` (new) or an issuer-operated service | PSP API adapter, payment intents/refunds, settlement reports, liability-proof ingestion. The consumer ledger stays inside HSBC/PSP |
| Notifications | B/C | `notify-worker` | `transfer.finalized`, `mint.finalized`, `redeem.finalized`, `settlement.finalized`, `supply.attested` |
| EVM (deferred) | B | `bigt-ai-evm/`, `l1-evm-server/` | ERC-20 adapter only after a bridge exists |
| Ops | A/B/C | `helper/prod/` | Runbooks: mint, redeem, freeze, key rotation, wallet API, distributor reconciliation, PSP settlement |
| Docs | A/B/C | `docs/stablecoin-integration.md` (new) | API, sequence diagrams, reconciliation spec, trust model per track |
| Policy/seize plan | B | `plan/stablecoin-policy.md` (new) | Detailed consensus policy, block types, store, transfer checks, activation, tests |
| Pay-in/pay-out plan | A/B/C | `plan/hkd-payin-payout.md` (new) | Binance-style capital API, rail registry, deposit/withdraw status machines, treasury/reconciliation |

---

## Appendix A — Integration API sketch

```text
# Asset registry
GET  /v1/assets
GET  /v1/assets/{assetId}

# Transfers (all assets; adapter chosen by assetId)
POST /v1/assets/{assetId}/transfers
  { from, to, amount, memo, idempotencyKey, signedTx? }
GET  /v1/assets/{assetId}/transfers/{transferId}
GET  /v1/assets/{assetId}/accounts/{address}/balance
GET  /v1/assets/{assetId}/accounts/{address}/history

# Issuer-only, capability-gated; separate auth scope
POST /v1/issuance/assets/{assetId}/mint
  { amount, reference, bankEndToEndId, signatures[] }
POST /v1/issuance/assets/{assetId}/redeem
  { amount, reference, payoutAccount, signatures[] }
POST /v1/issuance/assets/{assetId}/attestation
  { reserveAmount, statementHash, periodStart, periodEnd, signatures[] }
GET  /v1/assets/{assetId}/supply
GET  /v1/assets/{assetId}/attestations

# Track A adapter (assetId=hkdp; external Ethereum)
GET  /v1/assets/hkdp/statement?period=...
# transfer/redeem use the generic endpoints; no mint.

# Track C adapter (assetId=redcoin; external PSP)
POST /v1/assets/redcoin/topup
  { customerId, amount, fiatReference }
POST /v1/assets/redcoin/pay
  { payerId, payeeId, amount, intentId }
POST /v1/assets/redcoin/settlements
  { merchantIds[], period, fiat | pspRail }
GET  /v1/assets/redcoin/liabilities
POST /v1/assets/redcoin/liability-proof
  { period, merkleRoot, backingBalance, signatures[] }

# Shared
POST /orders/open
  { sellTokenId, sellAmount, buyTokenId, buyAmount, reference }

# Webhooks: reuse the existing notify-worker
POST /notify/register
# events: transfer.finalized, mint.finalized, redeem.finalized,
#         settlement.finalized, supply.attested
```

## Appendix B — Key sequence flows

### B.1 Track B — Native HKD wallet transfer

```text
User A ── asset-api / wallet ──► build transfer (L1-order)
                                  │ sign (user key or HSM)
                                  ▼
                            submitTransaction
                                  │
                            CONFIRMED (UI)
                                  │
                            Casper FINALIZED
                                  ▼
                    notify-worker → User B / ERP
                                  │
                                  ▼
                    reconciliation: tx ↔ API record
```

### B.2 Track B — Native HKD redemption

```text
Holder ── asset-api redeem ──► burn (STABLECOIN_REDEEM) on L1-order
                                  │
                              FINALIZED
                                  │
                                  ▼
                     issuer pays HKD (FPS/bank)
                                  │
                                  ▼
              reconciliation: burn ↔ payout ↔ bank statement
```

### B.3 Track A — HKDAP via distributor (Ethereum)

```text
Institution ── distributor API ──► HKDAP transfer on Ethereum
                                  │
                          Ethereum finalized
                                  │
                                  ▼
                    distributor statement / reconciliation
                                  │
                                  ▼
                    our ledger / settlement reference
```

### B.4 Track C — RedCoin retail payment (PSP ledger)

```text
Merchant/PSP ── intent ──► PSP ledger (PayMe channel)
                              │ debit payer / credit payee
                              ▼
                     instant PSP-final payment
                              │
                     PSP settlement on its own rails
                              ▼
             notify-worker → merchant/PSP settlement
```

---

## 16. Definition of done

- **Track A (HKDAP):** an institution is onboarded through an authorised
  distributor, holds HKDAP in an allowlisted wallet, transfers/redeems it on
  Ethereum (or via the distributor), and reconciles to the distributor
  statement. We do not mint HKDAP on `L1-order`.
- **Track B (Native HKD):** we issue `HKD-X` on `L1-order`, mint/redeem against
  a real reserve, transfer it to another user through `asset-api`, report only
  after `FINALIZED`, and reconcile supply to the bank statement. It is clearly
  branded as our token, not HKDAP.
- **Track C (RedCoin):** a consumer can top up and pay a merchant through the
  PSP ledger (PayMe channel; path A or B in §8.2), the PSP settles on its own
  rails, and the merchant receives a `FINALIZED`/PSP-final settlement exactly
  once.
- Supply/position reconciliation is exact for 30 consecutive days per track.
- PSP liabilities reconcile to the PSP's backing; Track B supply reconciles to
  the reserve.
- Freeze, unfreeze, key rotation and disaster-recovery drills pass.
- Regulator/auditor export is complete and reproducible.
- No track claims to be another track's asset (especially Track B vs HKDAP).
