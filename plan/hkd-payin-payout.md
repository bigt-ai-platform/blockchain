# HKD Pay-In / Pay-Out (Multi-Rail) — Plan

Status: **Draft — design only, no code yet.**
Parent: [`plan/hkd.md`](hkd.md).
Reference model: Binance's Capital API (`/sapi/v1/capital/...`) — coin + network
selection, per-network deposit/withdraw enablement, min/max, fees,
confirmations, memo/tag, address regex, contract address, busy status and
travel-rule handling.

Goal: one HKD pay-in / pay-out experience across rails, the way Binance lets a
user deposit or withdraw the same coin on Ethereum, BSC, Tron, etc. For HKD the
rails are different assets/issuers, so the design must be explicit about when a
"network switch" is really a **conversion**.

---

## 1. The critical distinction: same ticker ≠ same asset

Binance can show one USDT balance across networks because it treats the coin as
one liability and custodies the per-network tokens. HKD is not one token:

| Rail | Asset | Issuer / custodian | What a deposit really is |
|---|---|---|---|
| `hkdap-ethereum` | HKDAP ERC-20 on Ethereum | Anchorpoint (via authorised distributor) | An HKDAP token held on Ethereum |
| `hkd-x-l1` | Native HKD on `L1-order` | Us / our licensed entity | Our token on our chain |
| `redcoin-psp` | RedCoin on HSBC/PSP rails | HSBC / PSP | A PSP ledger claim |
| `hkd-fps` | Fiat HKD | Bank | Bank money via FPS |

So there are three possible product models:

| Model | What the user sees | What it requires |
|---|---|---|
| **A. Per-rail balances** | `HKDAP (Ethereum)`, `HKD (L1)`, `RedCoin`, `HKD (FPS)` separately | No conversion, no unified treasury. Safest, least Binance-like. |
| **B. Unified HKD balance, custodial conversion** | One `HKD` balance; deposit/withdraw on any rail | Licensed custody, per-rail treasury, 1:1 conversion/reconciliation, reserve proof, disclosure. Binance-like UX. |
| **C. Hybrid** | One display balance, per-rail settlement; conversion only where explicitly enabled | A ledger with per-rail sub-accounts and conversion rules. |

**Recommendation:** start with **A** for Track B native HKD + FPS, then add **B**
only when the custody/treasury/legal structure is in place. Do not silently
credit HKDAP as native HKD or vice versa; that is a conversion, not a network
switch.

### 1.1 An Ethereum rail does not automatically include HKDAP

There are two separate layers:

- **Chain rail:** Ethereum RPC, addresses, gas, nonce management, `finalized`
  tracking, ERC-20 event indexing.
- **Asset adapter:** HKDAP specifically — official contract address, decimals,
  issuer/distributor access, allowlist, redemption, accounting and compliance.

Supporting “Ethereum deposit/withdraw” means you can receive ETH and whichever
ERC-20s you have explicitly indexed. HKDAP is included only if you:

1. add an `hkdap-ethereum` asset/rail entry with the **verified** official
   contract address;
2. onboard with an authorised distributor (or have a custodian that holds
   HKDAP for you) and get your deposit/custody addresses allowlisted;
3. index the HKDAP contract’s `Transfer` events and handle its permissioned
   behaviour (allowlist, freeze, pause, possible upgradeable proxy);
4. decide the accounting: a separate `HKDAP` balance, or a unified HKD balance
   backed by a custodial conversion;
5. hold enough HKDAP treasury / redemption access to support withdrawals;
6. apply travel-rule, sanctions and wrong-asset handling.

If you only implement a generic ETH/ERC-20 deposit address, a user may send
HKDAP to it; the token contract may reject the transfer if the address is not
allowlisted, or the funds may arrive as a **wrong deposit** that you cannot
credit. Either way, that is not HKDAP support.

The reverse is also true: if you integrate HKDAP through a distributor/
custodian API, you may support HKDAP **without** exposing a general Ethereum
deposit rail. Do not describe that as “Ethereum deposit/withdraw”.

---

## 2. Rail registry (Binance `networkList` analog)

One registry entry per deposit/withdraw rail:

```text
Rail {
  railId              // hkdap-ethereum | hkd-x-l1 | redcoin-psp | hkd-fps
  assetId             // hkdap | hkd-x | redcoin | hkd-fiat
  displayName         // "HKDAP (Ethereum)", "HKD (L1)", ...
  chainType           // ethereum | bigtangle-l1 | psp | bank
  network             // mainnet / chain id / PSP id
  tokenId             // bigtangle token id, or null
  contractAddress     // ERC-20 contract, verified from issuer
  decimals            // authoritative
  depositEnabled
  withdrawEnabled
  depositMin
  withdrawMin
  withdrawMax
  withdrawFee
  minConfirm          // deposit confirmations
  unlockConfirm       // confirmations before spendable
  memoRequired        // tag/memo required?
  addressRegex
  memoRegex
  estimatedArrivalMin
  busy
  travelRuleRequired
  complianceProfile   // KYC tier, allowlist, sanctions
  conversion          // none | 1:1 to hkd-x | explicit quote
}
```

Binance exposes similar fields in `GET /sapi/v1/capital/config/getall`
(`depositEnable`, `withdrawEnable`, `withdrawFee`, `withdrawMin/Max`,
`depositDust`, `minConfirm`, `unLockConfirm`, `addressRegex`, `memoRegex`,
`withdrawTag`, `contractAddress`, `estimatedArrivalTime`, `busy`).

Example registry for HKD:

| railId | Asset | Deposit | Withdraw | Finality / confirmations | Memo | Fee |
|---|---|---|---|---|---|---|
| `hkdap-ethereum` | HKDAP ERC-20 | Distributor/custodian or direct allowlisted wallet | Same | Ethereum `finalized` (~12.8 min) | No | Gas + distributor fee |
| `hkd-x-l1` | Native HKD on `L1-order` | Chain address | Chain address | Casper FFG finality | Optional | `bc` fee, sponsored or user-paid |
| `redcoin-psp` | RedCoin | PSP ledger | PSP ledger | PSP-final | PSP ref | PSP fee |
| `hkd-fps` | Fiat HKD | Bank/FPS | Bank/FPS | Bank cut-off | Reference | Bank fee |

`hkdap-ethereum` specifics (verify against the official contract before
integration):

- Mainnet proxy `0x87622385F960fcCB3121d6D0A9513bd1D9Bed6cA`, implementation
  `ControllableAHKD` behind an EIP-1967 upgradeable proxy.
- **6 decimals** (reported; read `decimals()` and store it in the registry; do
  not hardcode 2).
- Controlled ERC-20: mint, burn, pause, forced-destroy, blacklist, freezing,
  KYC activation, deposit/redemption whitelists.
- Every holder wallet must be whitelisted by an authorised distributor; a
  transfer to a non-whitelisted address can revert.
- Custom ERC-20 logic, not standard OpenZeppelin; handle pause/freeze/permission
  reverts explicitly and monitor proxy upgrades.

---

## 3. Pay-in (deposit) flow

Modeled on Binance's deposit address + history APIs:

```text
GET  /v1/capital/config
GET  /v1/capital/deposit/address?assetId=&railId=
GET  /v1/capital/deposit/history?assetId=&railId=&status=&startTime=&endTime=
```

Flow:

1. User selects asset + rail.
2. API returns a **rail-specific deposit address** (and memo/tag if required),
   expiry, QR payload and warnings ("only send HKDAP on Ethereum to this
   address").
3. User sends from an external wallet/exchange.
4. Watcher detects the deposit:
   - Ethereum: ERC-20 `Transfer` to the address, wait for `finalized`.
   - L1-order: UTXO output to the address, wait for Casper finality.
   - PSP: PSP webhook/API credit.
   - FPS: bank statement reference.
5. Status machine:

```text
PENDING -> CONFIRMING -> CREDITED_LOCKED -> SUCCESS
                    \-> WRONG_DEPOSIT
                    \-> REJECTED
                    \-> WAITING_USER_CONFIRM
```

6. Credit policy:
   - below `depositMin` → dust / no credit;
   - wrong asset/network → `WRONG_DEPOSIT`, manual return;
   - missing memo/tag → hold, contact user;
   - travel rule required → collect originator/beneficiary data before credit;
   - `CREDITED_LOCKED` until `unlockConfirm` / finality;
   - idempotency by `(railId, txid, outpoint/index)` so a reorg/replay cannot
     double-credit.

---

## 4. Pay-out (withdrawal) flow

Modeled on Binance's withdraw apply/history and travel-rule APIs:

```text
POST /v1/capital/withdraw/quote
  { assetId, railId, amount }
POST /v1/capital/withdraw/apply
  { assetId, railId, address, memo?, amount, clientWithdrawId, travelRule? }
GET  /v1/capital/withdraw/history?assetId=&railId=&status=&startTime=&endTime=
POST /v1/capital/withdraw/confirm
  { withdrawId, otp/approval }
```

Flow:

1. Quote: fee, min/max, estimated arrival, rail availability (`busy`),
   conversion rate if the requested rail differs from the held asset.
2. Address validation: regex + checksum/contract verification; memo/tag rules.
3. Risk/compliance: withdrawal whitelist, new-address cooling period, velocity
   limits, sanctions, travel rule questionnaire.
4. Approval: 2FA/HSM/policy approval for large amounts.
5. Broadcast:
   - Ethereum: gas/nonce management, `finalized` tracking, replacement if
     stuck.
   - L1-order: UTXO selection, `bc` fee, memo, policy check.
   - PSP: PSP withdrawal API.
   - FPS: bank payment instruction.
6. Status machine:

```text
REQUESTED -> AWAITING_APPROVAL -> PROCESSING -> SENT -> COMPLETED
                                      \-> FAILED
                                      \-> CANCELLED
```

7. Idempotency: `clientWithdrawId` unique per user; a retry must not send twice.
8. Failure handling: stuck tx, dropped mempool, insufficient hot-wallet
   liquidity, PSP/bank rejection; each has a retry/refund runbook.

---

## 5. Unified balance vs per-rail (decision)

If the product must show one HKD balance:

- Maintain a **customer ledger** with `available`, `locked`, `pending`.
- Maintain a **treasury sub-account per rail**.
- Every deposit credits the ledger only after the rail asset is actually held;
  every withdrawal debits the ledger and sends from the rail treasury.
- `sum(customer HKD liabilities) <= sum(rail treasury HKD value)` at all times,
  per conversion policy.
- A conversion between HKDAP, native HKD, RedCoin and fiat is an explicit
  ledger operation with a rate (1:1 only if the business/legal structure
  guarantees it), fee, disclosure and audit record.
- Reserve proof and daily reconciliation are mandatory. This is a custodial
  money-transmitter/stored-value activity in most jurisdictions; do not launch
  it as a UI feature only.

If per-rail balances are acceptable:

- No conversion, no unified treasury, no 1:1 claim across issuers.
- UI shows the rail; withdrawals can only go back to the same rail.
- Much smaller legal/operational scope.

---

## 6. API surface (Binance-like)

```text
GET  /v1/capital/config
  -> assets[] { assetId, symbol, name, rails[] { railId, network, ... } }

GET  /v1/capital/deposit/address?assetId=&railId=
  -> { address, memo?, tag?, expiresAt, qr, warnings[] }

GET  /v1/capital/deposit/history
  -> { deposits[] { id, assetId, railId, amount, address, txId, status,
                    confirmations, creditedAt, travelRuleStatus } }

POST /v1/capital/withdraw/quote
  -> { fee, min, max, estimatedArrivalMin, conversion? }

POST /v1/capital/withdraw/apply
  -> { withdrawId, status }

GET  /v1/capital/withdraw/history
  -> { withdrawals[] { id, assetId, railId, amount, fee, address, txId,
                       status, appliedAt, completedAt } }

POST /v1/capital/withdraw/confirm
  -> { withdrawId, status }
```

Webhooks (reuse `notify-worker` where possible):

```text
deposit.detected
deposit.credited
deposit.wrong_asset
withdrawal.approved
withdrawal.sent
withdrawal.completed
withdrawal.failed
```

---

## 7. Rails and adapters

| Rail | Deposit adapter | Withdraw adapter | Notes |
|---|---|---|---|
| `hkdap-ethereum` | Ethereum RPC / distributor API; ERC-20 `Transfer` logs; `finalized` tag | Distributor/custodian or allowlisted Ethereum wallet | HKDAP is external; no mint/burn by us; gas and allowlist |
| `hkd-x-l1` | `L1-order` RPC; `getOutputsHistory` / `notify-worker`; Casper finality | `submitTransaction` via `asset-api` | We control issuance and policy |
| `redcoin-psp` | HSBC-internal/PSP ledger API (path A/B); **not** public PayMe | HSBC-internal/PSP withdrawal API (path A/B) | Public PayMe for Business is merchant-collection only; if only path C, disable deposit/withdraw and use FPS/bank for on/off-ramp |
| `hkd-fps` | Bank/FPS statement/reference | FPS/bank payment instruction | Off-chain, cut-off times, reconciliation |

Adapters should share the same status model and idempotency keys, so the
`capital` API is uniform while the rail-specific behaviour stays isolated.

### 7.1 PayMe capability matrix

“Deposit and withdraw of PayMe” is **not okay through the public PayMe for
Business API**. That API covers merchant payment requests and refunds, not a
consumer wallet.

| Capability | PayMe for Business (public) | HSBC-internal / licensed PSP (path A/B) |
|---|---|---|
| Merchant payment collection | Yes | Yes |
| Refund | Yes | Yes |
| Consumer top-up / deposit | **No** | Yes |
| Consumer withdrawal | **No** | Yes |
| Consumer ledger debit/credit | **No** | Yes |
| Consumer KYC / limits | **No** | Yes |
| Settlement report | Merchant-level | Full ledger/settlement |

So:

- **Path A/B:** model `redcoin-psp` as a deposit/withdraw rail through the
  HSBC/PSP API. PayMe is the front-end; the ledger/API is the rail.
- **Path C (merchant-only):** mark `redcoin-psp` deposit/withdraw as **disabled**.
  PayMe is a checkout rail only; fiat on/off-ramp goes through `hkd-fps`
  (bank/FPS), and refunds use the PayMe for Business API.
- Do not expose a “PayMe deposit/withdraw” button to consumers unless the
  HSBC-internal or licensed-PSP API is contractually available.

---

## 8. Compliance and security

- **Travel rule:** collect originator/beneficiary data where required; mirror
  Binance's `travel_rule_status` and questionnaire flow.
- **Address whitelist:** withdrawal address book, new-address cooling period,
  optional IP/2FA binding.
- **Sanctions/AML:** screen deposit sources and withdrawal destinations;
  freeze via the asset policy (Track B) or PSP/issuer request (A/C).
- **Withdrawal approval:** large amounts require 2FA + four-eyes/HSM approval.
- **Idempotency/replay:** unique `clientWithdrawId`; deposit dedupe by
  `(railId, txid, outpoint/index)`.
- **Wrong deposits:** do not auto-convert; hold and return per runbook.
- **Hot-wallet limits:** per-rail treasury caps; cold storage; rebalancing.
- **Reorg/finality:** credit only after the rail's finality source; Ethereum
  `finalized`, L1 Casper FFG, PSP settlement report, bank value date.
- **Address poisoning/memo errors:** exact regex/checksum; show network and
  memo warnings; never reuse a deposit address across rails.

---

## 9. Reconciliation

Per rail, daily:

```text
deposits credited      == on-chain/ledger receipts (net of returns)
withdrawals completed  == on-chain/ledger sends + fees
customer liabilities   <= treasury value per conversion policy
unclaimed/wrong deposits == held balance + open cases
```

Alerts: deposit not credited after N confirmations, withdrawal stuck, treasury
below threshold, duplicate credit, wrong-asset deposit, rail `busy`.

---

## 10. Rollout phases

| Phase | Scope | Exit gate |
|---|---|---|
| **P1** | `hkd-x-l1` deposits/withdrawals + FPS fiat | End-to-end deposit, withdraw and reconcile on testnet |
| **P2** | `hkdap-ethereum` via distributor/custodian | Deposit/withdraw HKDAP, Ethereum `finalized`, statement reconciliation |
| **P3** | `redcoin-psp` | PSP deposit/withdraw, travel rule, settlement report |
| **P4** | Unified HKD balance/conversion (only if approved) | Custody/treasury/reserve proof, legal sign-off, daily reconciliation |

Do not launch P4 as a cosmetic "network switch"; it is a custodial conversion
product.

---

## 11. Open decisions

1. Unified HKD balance (B) or per-rail balances (A)?
2. If unified: who is the custodian/issuer of the unified claim, and what is the
   reserve/trust structure?
3. HKDAP access: distributor API vs direct Ethereum allowlisted wallet?
4. Conversion policy: 1:1 across HKDAP/native HKD/RedCoin, or explicit quote?
5. Deposit credit timing: at confirmation vs finality vs unlock confirmations.
6. Withdrawal approval thresholds and travel-rule provider.
7. Fiat rails: FPS only, or also bank transfer/SWIFT for B2B?
8. Address model: one deposit address per user per rail, or per-deposit
   addresses with expiry? (Binance uses per-user/per-network addresses; our
   UTXO chain may prefer per-deposit addresses for exact matching.)
9. Fee sponsorship: who pays `bc`/gas for retail withdrawals?
10. Which rails are exposed to retail vs institutional users?
