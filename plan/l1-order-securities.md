# Equity + Bonds on L1-order — Integration Plan

Status: **Draft — first typed-block slice implemented; remaining slices design.**
Parents:

- [`plan/stock-equity-token.md`](stock-equity-token.md)
- [`plan/bond-token.md`](bond-token.md)

Purpose: answer "can we add all this for `l1-order`?" and define the exact
integration work, conflicts, activation and rollout.

### Implementation status

Implemented in the current tree:

- `BLOCKTYPE_SECURITY_ACTION` and `BLOCKTYPE_SECURITY_CLAIM` appended to
  `BlockType`.
- Core payloads: `SecurityActionInfo`, `SecurityClaimInfo`,
  `SecurityActionType`, `SecurityClaimType`, `SecurityProfile`,
  `SecurityMerkle`, `SecurityMath`, `SecurityActionRules`,
  `SecurityActionCalculator`, `SecuritySnapshot`, `SecurityEntitlement`.
- Handlers: `SecurityActionHandler`, `SecurityClaimHandler`,
  `SecurityActionSupport`, `SecurityActivation` in
  `bigt-ai-servercore/.../server/security`.
- Persistence: actions/claims as `UserData` rows keyed by action id / claim
  nullifier; snapshots/entitlements in `security_snapshot` /
  `security_entitlement` tables.
- As-of holder query: `BlockStoreInterface.getOutputsAsOf(tokenid,
  chainlength)` with `SecuritySnapshotService` Merkle tree/proof generation.
- Claim payout enforcement: a claim must spend an input owned by the entitled
  address and pay at least the claimed amount of the payout token to that
  address; the entitlement row is marked claimed/unclaimed on
  confirm/unconfirm.
- Action math/rules: splits, cash/stock dividends, coupons, amortization,
  calls/puts, rights, mergers, conversions and haircuts.
- API: `getSecurityActions`, `getSecurityAction`, `getSecurityClaims`,
  `getSecuritySnapshot`, `getSecurityEntitlements`, `getSecuritySupply`,
  `createSecuritySnapshot` on `l1-order`.
- Activation gate: `SecurityActivation.ACTIVATION_CHAINLENGTH`, a consensus
  constant compiled into the release (no JVM property — two validators with
  different `-D` values used to disagree on block validity).
- `Wallet.createSecurityActionTransaction(...)` builder.
- Tests: payload serialization, action id/signing hash, Merkle proofs
  (including generated proofs), security-profile validation, action rules,
  action/claim handler validation, action math, snapshot/entitlement DB
  round-trip, and L1-order allowed block types.

Remaining before a public production launch:

- External security audit and formal regulator/trustee/registrar sign-off.
- Operations runbooks and monitoring dashboards.
- Legal review of the specific issuer/asset terms.
- Production activation height decision and coordinated validator upgrade.

---

**Short answer: yes, but it is a coordinated hard fork and must be delivered in
stages.** The domain plans are intentionally chain-agnostic; this document maps
them onto `l1-order-server` and identifies the parts that are *not* already
present.

---

## 1. Verdict and recommendation

### 1.1 What "yes" means

`L1-order` already has most of the hard parts:

- native token creation and reissuance (`BLOCKTYPE_TOKEN_CREATION`);
- the order book, matching engine and synthetic payout transactions;
- the stablecoin policy model and `checkPreConfirm` enforcement;
- PoS beacons, finality and reorg handling;
- HKD-X (Track B stablecoin) as a same-chain settlement asset;
- the shared `ContractExecutor` / `ContractExecutorRegistry` machinery in
  `bigt-ai-servercore`;
- a working domain-contract template, formerly `l1-prediction-server` and now
  merged into `l1-order-server`.

The contract-executor plumbing is now in place on `L1-order` (the prediction
server was merged into it): `OrderMatchL1Params` allows
`BLOCKTYPE_CONTRACT_EVENT` / `BLOCKTYPE_CONTRACTEVENT_CANCEL`, the ORDER store
domain creates the contract tables (`contractevent`, `contracteventcancel`,
`contractresult`), and the prediction contract-event handlers/executor are
registered. The remaining work for equities/bonds is:

1. Add stock/bond executors alongside the prediction executor.
2. Generalize the compliance policy and order-book checks from
   stablecoin-specific to equities/bonds.

**None of 1–3 is a protocol requirement for equity/bonds.** They are only
needed if you implement corporate actions through the generic contract-event
executor. If L1-order cannot host the contract execution chain, use the typed
security-block model in §12 instead; it needs its own block types and handlers
but no `Contractresult` chain.

### 1.2 Recommended shape

Do **not** try to ship the full equity and bond action catalogues in one change.
Land the platform in this order:

1. **Refactor-only PR:** generalize the stablecoin policy to `AssetPolicy`
   without changing stablecoin behavior. No new chain features.
2. **Execution-model PR:** choose one:
   - **A. Contract-event model:** add contract-event types to `L1-order`, create
     the contract tables/domain, register generic contract handlers and prove a
     no-op executor works; or
   - **B. Typed security blocks (recommended if contract execution chain is not
     allowed):** add `SECURITY_ACTION` / `SECURITY_CLAIM` block types, handlers
     and store tables; no `Contractresult` chain.
   Implement only one model; do not build both.
3. **Asset PR:** add `asset.class=equity` and `asset.class=bond` profiles,
   issuance checks, policy enforcement and read APIs. No corporate actions yet.
4. **Snapshot PR:** add the as-of holder query, entitlement tables and Merkle
   service.
5. **Equity actions PR:** cash dividend + forward split + voting.
6. **Bond actions PR:** fixed coupon + accrued + maturity + amortization.
7. **Advanced actions PR:** reverse split/successor, calls/puts, sinking funds,
   rights, merger, conversion, default/restructuring.
8. **Activation PR:** set the production activation height and enable trading.

Each step is independently reviewable and testable. The hard fork is only at the
activation step; the code can merge earlier behind `securities.active=false`.

### 1.3 What not to do

- Do **not** add new fields to `Token`; use `TokenKeyValues`.
- Do **not** add a new `TokenType` ordinal in v1.
- Do **not** register a second `BlockTypeHandler` for `BLOCKTYPE_TRANSFER` or
  `BLOCKTYPE_TOKEN_CREATION`; the registry is one handler per type.
- Do **not** make `L1-order` depend on `l1-contract-server`; the prediction
  contract handlers/engine now live in `l1-order-server` itself.
- Do **not** enable securities before counsel/trustee/registrar sign-off.
- Do **not** route equity/bond tokens through `CROSSTANGLE`; they are not
  bridgeable.

### 1.4 Is the contract execution chain required?

**No.** The "contract execution chain" in `bigt-ai-core` is a per-contract
sequence of `ContractExecutionResult` / `Contractresult` checkpoints:

- each result links to the previous via `prevblockhash`;
- `chainlength` increments per execution and `rewardchainlength` records the
  beacon that confirmed it;
- the previous result is marked `spent` by the next one, so each contract has a
  linear execution history;
- the chain is anchored to the beacon/reward chain, not a separate fork-choice
  chain.

This is an implementation mechanism used by the prediction/EVM engines to keep
deterministic state between event batches. It is **not** part of the token or
UTXO protocol, and equity/bond corporate actions do not require it.

What corporate actions actually require:

1. an authoritative, signed action record with terms and record date;
2. a deterministic snapshot of holders as of a chainlength;
3. a committed entitlement set (e.g. Merkle root) and double-claim protection;
4. a funded payout/redemption path with value conservation;
5. policy enforcement and reorg-safe confirmation.

You can satisfy all five with normal typed blocks and store tables (§12). The
cost is more `BlockType` plumbing; the benefit is no per-contract execution
chain, no generic contract-event surface, and first-class auditable actions.

The rest of this document describes **both** models. §3.3, §3.4 and §3.7 apply
only to the contract-event model; §12 replaces them for the typed-block model.

---

## 2. Current L1-order state

### 2.1 Chain parameters

`l1-order-server/src/main/java/net/bigtai/layer1/params/OrderMatchL1Params.java`
currently allows:

```text
INITIAL, TRANSFER, BEACON, CROSSTANGLE, TOKEN_CREATION,
ORDER_OPEN, ORDER_CANCEL, STAKE, SLASHING, EXIT,
STABLECOIN_POLICY
```

It does **not** allow:

```text
CONTRACT_EVENT, CONTRACTEVENT_CANCEL, USERDATA
```

`OrderMatchL1TestParams` delegates to the production params.

### 2.2 Handlers

`l1-order-server/.../layer1/handler/Layer1HandlerConfiguration.java` registers:

```text
ORDER_OPEN       -> OrderOpenHandler
ORDER_CANCEL     -> OrderCancelHandler
TOKEN_CREATION   -> TokenCreationHandler
STABLECOIN_POLICY -> StablecoinPolicyHandler
TRANSFER         -> StablecoinTransferHandler
CROSSTANGLE      -> ChainIssuanceKey handler
```

It does **not** register contract-event handlers or any stock/bond executor.

### 2.3 Store domain

`l1-order-server/.../store/OrderPostgreSQLFullBlockStore.java` sets:

```java
setStoreDomain(BlockStoreInterface.StoreDomain.ORDER);
```

`PostgreSQLFullBlockStore.getCreateTablesSQL2()` only creates
`contractevent`, `contracteventcancel`, `contractresult` and `evm_receipt` when
`hasContractDomain()` is true. `ORDER` is not a contract domain, so an
L1-order database has **no contract tables**. This is the biggest hidden
blocker.

`StoreDomain` today:

```java
CORE, ORDER, CONTRACT, PREDICTION, ALL
```

`PREDICTION` = order + contract, but the name is wrong for securities. Add a
neutral domain rather than reusing `PREDICTION`.

### 2.4 Contract execution path

`ServiceBaseConfirmation.confirmPredictionExecution(...)` is called for every
beacon and is effectively generic:

- it collects `CONTRACT_EVENT` / `CONTRACTEVENT_CANCEL` blocks from
  `RewardInfo.getBlocks()`;
- groups them by `contractTokenid`;
- reads the contract token's `classname` key-value;
- dispatches to the registered `ContractExecutor`;
- persists `ContractExecutionResult` and confirms the synthetic payout tx.

It returns early when there are no contract events, so it does not add cost to
ordinary L1-order beacons. It is named "prediction" but is not
prediction-specific; the name should be generalized (or a neutral alias added).

There is also `confirmContractExecution(...)` (inline path) which requires
`RewardInfo.contractResult` and iterates all contract tokens. It is not the path
to rely on for L1-order unless that field is wired.

### 2.5 Order book

`OrderOpenHandler` and `OrderCancelHandler` already call
`StablecoinTransferHandler.isTransactionEligibleAt(...)` in `checkPreConfirm`.
`ServiceBaseOrder.generateOrderMatching(...)` has
`stablecoinOrderEligible(...)` and `payoutEligible(...)`. These are the right
seams, but they only know stablecoins.

`checkFullOrderOpenSolidity(...)` has no lot, tick, price-band or trading-halt
checks.

### 2.6 API

`l1-order-server/.../server/DispatcherController.java` extends
`BaseDispatcherController` and handles order/payment/validator commands via
`handleLayerSpecific`. New client commands require new `ReqCmd` enum values and
a handler branch, or a separate Spring controller.

### 2.7 What is already reusable

- `ContractExecutor`, `ContractExecutorRegistry`, `ContractConnectSupport`,
  `SolidityContext`, `BlockTypeHandler` in `bigt-ai-servercore`.
- `PredictionContractExecutor` / `PredictionState` as the template for a
  deterministic state machine and synthetic payout tx.
- `StablecoinPolicyHandler` / `StablecoinPolicySupport` /
  `StablecoinTransferHandler` as the template for `AssetPolicy`.
- `TokenCreationHandler.checkPreConfirm` for mint eligibility.
- `getOpenAllOutputs(tokenid)` for a current holder set.
- `notify-worker` for `FINALIZED` webhooks.

---

## 3. Required changes

### 3.1 Chain params

`OrderMatchL1Params` and `OrderMatchL1TestParams`:

- Add `BLOCKTYPE_CONTRACT_EVENT`.
- Add `BLOCKTYPE_CONTRACTEVENT_CANCEL`.
- Add `BLOCKTYPE_USERDATA` if equity/bond attestations, disclosures or
  regulator hashes are stored on chain.
- Keep `BLOCKTYPE_STABLECOIN_POLICY` (see §3.5) or add
  `BLOCKTYPE_ASSET_POLICY` if the stablecoin type has already shipped.
- Do **not** add equity/bond-specific block types. Actions go through
  `CONTRACT_EVENT`.

Risk: adding allowed types is a hard fork. Old nodes reject blocks they do not
allow, so activation must be height-gated.

### 3.2 Store domain and tables

Add a new store domain, e.g. `ORDER_CONTRACT` (or `SECURITIES`):

```java
enum StoreDomain {
    CORE, ORDER, ORDER_CONTRACT, CONTRACT, PREDICTION, ALL
}
```

- `hasOrderDomain()`: `ORDER`, `ORDER_CONTRACT`, `PREDICTION`, `ALL`.
- `hasContractDomain()`: `ORDER_CONTRACT`, `CONTRACT`, `PREDICTION`, `ALL`.
- `hasEVMReceiptDomain()`: only `CONTRACT`, `ALL` (or accept the extra table).
- `OrderPostgreSQLFullBlockStore` sets `ORDER_CONTRACT`.
- `PostgreSQLFullBlockStore.getCreateTablesSQL2()` creates the contract tables
  for `ORDER_CONTRACT`.
- Add a DB migration/version step for existing L1-order databases:
  `contractevent`, `contracteventcancel`, `contractresult`, plus the new
  security tables/indexes.
- Add the equity/bond snapshot/entitlement tables from the domain plans, or a
  shared `security_*` family:
  `security_corporate_action`, `security_snapshot`, `security_entitlement`,
  `security_claim`, `security_action_seq`, and bond-specific
  `bond_coupon`, `bond_principal`, `bond_rate_reset`, `bond_selection`.
- Add `outputs.createdchainlength` / `spentchainlength` for as-of snapshots
  (or an equivalent indexed history table).

Risk: `ORDER` currently does not create contract tables; if the code starts
using them without the migration, contract execution fails at runtime. Test a
fresh DB and an upgraded DB.

### 3.3 Contract handlers on L1-order

Add local handlers (copy the small classes from `l1-contract-server` or move
them to `bigt-ai-servercore`):

- `ContractEventHandler`
- `ContractEventCancelHandler`

Register them in `Layer1HandlerConfiguration`:

```java
ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_CONTRACT_EVENT, ContractEventHandler::new);
ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL, ContractEventCancelHandler::new);
```

Also register `UserDataHandler` if `BLOCKTYPE_USERDATA` is allowed.

Do not add a second handler for an existing type. The registry replaces, not
composes.

### 3.4 Stock/bond executors

Put the engines in `bigt-ai-servercore` so L1-order can register them without
depending on a runnable module:

- `net.bigtai.server.equity.StockConfig`
- `net.bigtai.server.equity.StockState`
- `net.bigtai.server.equity.StockContractExecutor`
- `net.bigtai.server.equity.StockContractRegistrar`
- `net.bigtai.server.bond.BondConfig`
- `net.bigtai.server.bond.BondState`
- `net.bigtai.server.bond.BondContractExecutor`
- `net.bigtai.server.bond.BondContractRegistrar`

Register only on L1-order (and the test chain), not on L0/every L1:

```java
@PostConstruct
public void registerSecurities() {
    ContractExecutorRegistry.register(
        "net.bigtai.server.service.StockContract",
        new StockContractExecutor());
    ContractExecutorRegistry.register(
        "net.bigtai.server.service.BondContract",
        new BondContractExecutor());
}
```

Alternatively, make the registrars `@Component` and exclude them from other
servers; verify the classpath/component scan does not accidentally enable them
on L0 or other L1s.

The contract token is `TokenType.contract`; the share/bond token is
`TokenType.token` with `asset.class=equity|bond`. The executor reads its config
from the contract token key-values, as `PredictionConfig` does.

### 3.5 Generalize the compliance policy

Do this as a **behavior-preserving refactor first**:

- `AssetPolicy` (or an `assetClass` field on `StablecoinPolicy`) with
  `stablecoin`, `equity`, `bond`, `equity-right`.
- `AssetPolicySupport` with the same latest-policy/eligibility/commitment logic
  as `StablecoinPolicySupport`.
- `AssetPolicyTransferHandler` replacing/extending
  `StablecoinTransferHandler` for `BLOCKTYPE_TRANSFER`.
- `TokenCreationHandler.checkPreConfirm` calls a shared
  `AssetPolicySupport.mintOutputsEligible(...)` for all asset classes.
- `OrderOpenHandler` / `OrderCancelHandler` call the shared eligibility method.
- `ServiceBaseOrder` generalizes `stablecoinOrderEligible` to
  `assetOrderEligible`, and `payoutEligible` to `assetPayoutEligible`.

Policy block type:

- If `BLOCKTYPE_STABLECOIN_POLICY` is not yet in production, extend its payload
  with `assetClass` and keep the wire name.
- If it is already frozen in production, append `BLOCKTYPE_ASSET_POLICY` and
  keep reading the stablecoin type for existing policies.
- Do not maintain two parallel policy engines.

Risk: the current stablecoin handler runs on every transfer pre-confirm; the
generalized version must return `null` quickly for non-asset tokens (BIG,
ordinary tokens) to avoid a DB query on the hot path.

### 3.6 Order-book rules on L1-order

Add to the order path (consensus, not just API):

- Trading halt for a security (`AssetPolicy.tradingHalted` or
  `asset.haltedUntilChainlength`).
- Lot size / denomination: `targetValue`/`offerValue` multiple of `lotSize`.
- Tick size: `price` multiple of `tickSize`.
- Price band: optional, per venue policy.
- Max order/account size.
- Issuer/affiliate flags and blackout windows.
- Bond clean/dirty price: v1 order price is dirty (all-in); API derives clean +
  accrued. Halt around coupon record dates if needed.

Enforcement points:

| Path | Change |
|---|---|
| `checkFullOrderOpenSolidity` | lot/tick/price band/halt |
| `OrderOpenHandler.checkPreConfirm` | policy eligibility + halt |
| `OrderCancelHandler.checkPreConfirm` | beneficiary eligibility |
| `ServiceBaseOrder.generateOrderMatching` | skip halted pairs/ineligible beneficiaries |
| `ServiceBaseOrder.payoutCancelledOrders` | no refund to blocked addresses |
| `assertPayoutConservation` | unchanged; existing invariant still applies |

Risk: order matching is on the critical path of every beacon. Keep the new
checks O(1) and cache policy lookups; do not scan all outputs per order.

### 3.7 Contract execution path

Reuse `confirmPredictionExecution` (rename to `confirmContractExecution` or add
a neutral alias):

- It already returns early when no contract events exist.
- It groups by contract token and dispatches by `classname`.
- It persists `ContractExecutionResult` and confirms the synthetic payout tx.
- It must be reorg-safe: unconfirm must roll back contract results, claims,
  nullifiers and payouts with the reward chain.

Confirm that `OrderPostgreSQLFullBlockStore` supports the `Contractresult`/event
methods used by the path once the `ORDER_CONTRACT` domain is enabled.

Risk: the method name is misleading and there is a second, unused inline
`confirmContractExecution` with the same name. Rename carefully to avoid
ambiguity.

### 3.8 `TokenCreationHandler` and issuance

`TokenCreationHandler` is registered for `BLOCKTYPE_TOKEN_CREATION` on L1-order.
Extend its pre-confirm check:

1. existing stablecoin mint eligibility;
2. equity issuance: `asset.class=equity`, authorized shares, mint outputs
   eligible;
3. bond issuance: `asset.class=bond`, authorized principal, coupon/maturity
   profile, mint outputs eligible;
4. ordinary tokens: no change.

Do not add a separate handler for `TOKEN_CREATION`; one handler per type.

Risk: the current `checkFullTokenSolidity` runs on L0 too. L0 now allows
stablecoins (and their policy block since 2026-12-27); keep asset-class
filtering so L0 still rejects/ignores equity and bond tokens.

### 3.9 API and `ReqCmd`

Two options:

1. Add commands to `ReqCmd` and branches in
   `l1-order-server/.../server/DispatcherController.handleLayerSpecific`.
2. Add a dedicated `SecuritiesController` in `l1-order-server` with
   `/v1/securities/...` REST endpoints, while adding minimal `ReqCmd` commands
   for wallet/client compatibility.

Recommended: do both.

`ReqCmd` additions (append at the end):

```text
getEquityAsset, getEquityAssets, getEquityActions, getEquityEntitlements,
getEquityClaims, getBondAsset, getBondAssets, getBondActions,
getBondEntitlements, getBondClaims, getSecuritySupply, getSecurityPolicy
```

Write commands can remain REST-only (`POST /v1/...`) to keep the legacy
command protocol small. The wallet uses unsigned-transaction builders and
`submitTransaction`.

Risk: `ReqCmd` values are part of the client protocol; append only.

### 3.10 Wallet and client

Reuse the builders from the domain plans:

- `createEquityToken`, `createBondToken`
- `createCorporateActionTransaction` / `createBondActionTransaction`
- `claimCorporateActionTransaction` / `claimCouponTransaction` /
  `redeemPrincipalTransaction`
- `createAssetPolicyTransaction`
- `convertSharesTransaction` / `convertBondTransaction`

The L1-order node only validates and stores; the wallet builds and signs.
Never put issuer/trustee keys in the client.

### 3.11 Notifications

Reuse `notify-worker`:

- `EQUITY_*` and `BOND_*` event types from the domain plans.
- HMAC, at-least-once, `FINALIZED` only.
- No PII; opaque references and totals only.

No second webhook system.

### 3.12 Activation and feature flag

Add a consensus constant (not an operator setting):

```text
SecurityActivation.ACTIVATION_CHAINLENGTH = <testnet/prod height>
```

Two validators running the same jar must derive the same verdict; a JVM
property made that depend on each node's launch flags. Enabling the block
types on a chain stays in `NetworkParameters.getAllowedBlockTypes()`.

At confirmation:

- before activation, reject equity/bond token creation, contract tokens and
  security actions;
- at/after activation, enable;
- old nodes that have not upgraded must not be validators at activation.

Activation is a coordinated validator upgrade. Test on a scratch/test chain
first, then testnet, then production.

---

## 4. Change map

| Area | File / module | Change | Risk |
|---|---|---|---|
| Chain params | `l1-order-server/.../params/OrderMatchL1Params.java`, `OrderMatchL1TestParams.java` | add contract event/cancel, optional UserData | hard fork |
| Handlers | `l1-order-server/.../layer1/handler/Layer1HandlerConfiguration.java` | register contract handlers, executors | missing handler = block rejection |
| Contract handlers | `l1-order-server/.../layer1/handler/ContractEventHandler.java`, `ContractEventCancelHandler.java` | copy from `l1-contract-server` | low |
| Store domain | `bigt-ai-servercore/.../store/BlockStoreInterface.java`, `PostgreSQLFullBlockStore.java`, `l1-order-server/.../store/OrderPostgreSQLFullBlockStore.java` | add `ORDER_CONTRACT`; create contract/security tables | existing DB migration |
| Contract execution | `bigt-ai-servercore/.../service/base/ServiceBaseConfirmation.java` | rename/generalize prediction path; ensure reorg rollback | consensus-critical |
| Policy | `bigt-ai-servercore/.../server/stablecoin/*` | generalize to `AssetPolicy`/`AssetPolicyTransferHandler` | regression on HKD-X |
| Issuance | `bigt-ai-servercore/.../layer0/handler/TokenCreationHandler.java` | add equity/bond mint eligibility | affects all chains unless filtered |
| Order book | `l1-order-server/.../handler/OrderOpenHandler.java`, `OrderCancelHandler.java`, `bigt-ai-servercore/.../service/base/ServiceBaseOrder.java`, `ServiceBaseCheck.java` | halt/lot/tick/eligibility | performance/critical path |
| Snapshot | `bigt-ai-servercore/.../store/*`, new `server/security/*` | as-of query, snapshot, Merkle | DB migration/perf |
| Equity engine | new `bigt-ai-servercore/.../server/equity/*` | profile/config/state/executor/registrar | new consensus logic |
| Bond engine | new `bigt-ai-servercore/.../server/bond/*` | profile/config/state/executor/registrar | new consensus logic |
| API | `bigt-ai-core/.../params/ReqCmd.java`, `l1-order-server/.../server/DispatcherController.java`, new `SecuritiesController` | new commands/endpoints | client compatibility |
| Wallet | `bigt-ai-core/.../wallet/Wallet.java`, `../wallet` | builders | client release |
| Notifications | `notify-worker` | `FINALIZED` security events | webhook schema |
| Build | `l1-order-server/pom.xml` | no new runnable-module dependency; servercore already available | low |

---

## 5. Handler composition detail

Because `BlockTypeHandlerRegistry` is one handler per type, the L1-order
handlers become multi-asset:

```text
BLOCKTYPE_TRANSFER
  AssetPolicyTransferHandler
    - if token has AssetPolicy -> enforce stablecoin/equity/bond policy
    - else -> return success (do not query policy for ordinary tokens)

BLOCKTYPE_TOKEN_CREATION
  TokenCreationHandler
    - existing token checks
    - stablecoin mint eligibility
    - equity issuance eligibility
    - bond issuance eligibility

BLOCKTYPE_ORDER_OPEN
  OrderOpenHandler
    - existing order checks
    - asset policy eligibility
    - halt/lot/tick/price band
    - bond dirty-price rules

BLOCKTYPE_ORDER_CANCEL
  OrderCancelHandler
    - existing checks
    - beneficiary/refund eligibility

BLOCKTYPE_CONTRACT_EVENT
  ContractEventHandler
    - formal check
    - connect event
    - confirmation

BLOCKTYPE_CONTRACTEVENT_CANCEL
  ContractEventCancelHandler

BLOCKTYPE_STABLECOIN_POLICY (or ASSET_POLICY)
  AssetPolicyHandler
    - validate, store, evict mempool

BLOCKTYPE_USERDATA (optional)
  UserDataHandler
```

Do not create `EquityTransferHandler`/`BondTransferHandler` as separate
registrations for `TRANSFER`; they will overwrite each other. Put the asset
class dispatch inside one handler.

---

## 6. Order book and settlement specifics

### 6.1 Equity

- Pair vs HKD-X or BIG.
- Lot/tick/price band; halt around record dates and corporate actions.
- DvP atomic on the same chain.
- No shorting/margin in v1.
- Affiliate/issuer order flags for buybacks/tenders.

### 6.2 Bond

- Pair vs HKD-X or BIG.
- v1 price is **dirty (all-in)**; API shows clean + accrued + yield.
- Halt around coupon record dates if the dirty-price convention would be
  ambiguous.
- Amortization/principal factor must be reflected in price/yield display and in
  order validation; do not let an order use a stale factor.
- Calls/puts/tenders may require a trading halt; enforce in `checkPreConfirm`.

### 6.3 Settlement

- Both legs on L1-order → atomic.
- Fiat legs remain off-chain.
- No cross-L1/cross-chain claim; do not route security tokens through
  `CROSSTANGLE`.

---

## 7. Snapshot and entitlement on L1-order

Reuse the domain plans' engine:

- `getOpenAllOutputs` for the current set; add as-of query with
  `createdchainlength`/`spentchainlength`.
- Store `security_snapshot`, `security_entitlement`, `security_claim`.
- Weight:
  - equity: share base units;
  - bond: `balanceBonds * faceValue * principalFactor`.
- Merkle root committed in the contract state; claims via `CONTRACT_EVENT`.
- Claims are confirmed/unconfirmed with the reward chain.

L1-order-specific concern: the order book escrows tokens. Decide whether the
order beneficiary or the escrow is entitled at record date. Recommendation:
**beneficiary**, and include escrowed amounts in the snapshot; otherwise a
holder who has an open sell order loses the dividend/coupon. This needs an
explicit query of open orders at the record chainlength.

---

## 8. Rollout and PR sequence

| PR | Scope | Activation |
|---|---|---|
| **1** | `AssetPolicy` refactor; no behavior change for stablecoins; add regression tests | none |
| **2** | `ORDER_CONTRACT` store domain + contract tables + DB migration; contract handlers; prove no-op contract event on testnet | behind flag |
| **3** | `asset.class=equity|bond` profiles; issuance checks; policy enforcement; read APIs | testnet only |
| **4** | As-of snapshot, `security_*` tables, Merkle service; no payouts yet | testnet only |
| **5** | Equity: cash dividend, forward split, voting | testnet |
| **6** | Bond: fixed coupon, accrued, maturity, amortization | testnet |
| **7** | Advanced actions: reverse split/successor, calls/puts, sinking funds, rights, merger, conversion, default/restructuring | testnet |
| **8** | Production activation height; validator upgrade; pilot | production |

Each PR must keep the existing order-book/stablecoin tests green. Do not merge
PR 2+ until the store migration is tested on a copy of a real L1-order DB.

---

## 9. Test plan for the L1-order integration

### 9.1 Regression

- Existing order open/cancel/match tests.
- Existing stablecoin issuance/policy/transfer tests.
- Existing token creation tests on L1-order and L0.
- Existing PoS/finality/reorg tests.
- Existing bridge/CROSSTANGLE tests (securities must not be bridgeable).
- Existing `notify-worker` webhook tests.

### 9.2 New platform tests

- L1-order DB created from scratch has contract/security tables.
- Upgraded L1-order DB gets the new tables and indexes.
- A no-op contract executor registers, receives an event, persists a result and
  unconfirms on reorg.
- A stock/bond contract token can be created and queried.
- Contract events are rejected before activation and accepted after.
- Contract event spam/DoS limits.
- Contract execution does not run when there are no contract events.
- Order-book policies do not add a DB query for ordinary tokens.

### 9.3 Domain tests

Run the equity/bond test matrices from the domain plans:

- equity: issuance, policy, dividend, split, reverse split, voting;
- bond: coupon math, accrual, amortization, call/put, sinking fund, conversion,
  default/restructuring.

### 9.4 Fork/activation

- Mixed-version network: old nodes reject new types; new nodes do not confirm
  pre-activation security blocks.
- Activation height boundary.
- Reorg across activation and across a record date/claim.
- Restart mid-action; deterministic recomputation.

---

## 10. Risks and mitigations

| Risk | Impact | Mitigation |
|---|---|---|
| Hard fork / mixed validators | Chain split or stalled finality | Height-gated activation; coordinated upgrade; testnet rehearsal |
| Contract tables missing on existing L1-order DB | Runtime failure on first security event | `ORDER_CONTRACT` domain + migration + startup check |
| Handler overwrite (one per type) | Stablecoin or order validation silently replaced | Extend existing handlers; add regression tests; no duplicate registration |
| Policy regression on HKD-X | Existing stablecoin transfers rejected | Refactor-only PR; asset-class filter; full stablecoin regression |
| Order-book hot-path cost | Slower matching/beacon production | O(1) checks, cache policy, no full scans |
| Contract state bloat | Large checkpoints, slow sync | Store only roots/totals in checkpoint; entitlements/proofs in SQL; cap action size |
| Snapshot cost | Slow record-date processing | Indexed as-of query; build snapshot off-chain; commit root |
| Reorg after payout | Double pay/lost funds | Finality gate for external payouts; rollback claims with contract result |
| Security token bridged | Supply/legal violation | Reject securities in CROSSTANGLE/bridge handlers |
| Order escrow vs entitlement | Holders lose dividends/coupons | Explicit snapshot rule for open orders; test |
| Legal/regulatory | Unlicensed securities offering | Counsel/trustee/registrar sign-off before activation |
| Key management | Issuer/trustee compromise | M-of-N HSM, separation of duties, caps, audit |
| API/protocol break | Wallet incompatibility | Append `ReqCmd`; versioned REST; keep legacy commands |

---

## 11. Readiness checklist

Before production activation:

- [ ] `AssetPolicy` refactor merged with stablecoin regression green.
- [ ] `ORDER_CONTRACT` domain and DB migration tested on a real DB copy.
- [ ] Contract handlers registered; no-op contract event test passes.
- [ ] Stock/bond executors registered only on L1-order/test.
- [ ] Equity/bond issuance + policy enforcement tested.
- [ ] As-of snapshot + Merkle claim tested at scale.
- [ ] Order-book halt/lot/tick/eligibility tests pass.
- [ ] CROSSTANGLE rejects security tokens.
- [ ] Reorg/restart tests pass.
- [ ] `notify-worker` security events tested.
- [ ] Monitoring/alerting/runbooks ready.
- [ ] Legal/trustee/registrar sign-off.
- [ ] External audit of consensus/executor changes.
- [ ] Activation height agreed and validator upgrade scheduled.

---

## 12. Alternative without a contract execution chain

If L1-order cannot host the `Contractresult` chain, use **typed security
blocks** instead of generic contract events. This is a first-class consensus
feature, not an off-chain workaround.

### 12.1 Block types

Append to `BlockType` (the enum is persisted by name; append to keep derived
ordinals stable):

```text
BLOCKTYPE_SECURITY_ACTION
BLOCKTYPE_SECURITY_CLAIM
```

Optionally add `BLOCKTYPE_SECURITY_POLICY` instead of generalizing
`BLOCKTYPE_STABLECOIN_POLICY`; see §3.5.

Do **not** add one block type per corporate action. One `SECURITY_ACTION` block
carries a typed `SecurityActionInfo` payload whose `actionType` is
`CASH_DIVIDEND`, `FORWARD_SPLIT`, `COUPON`, `AMORTIZATION`, `CALL`, `PUT`,
`MERGER`, `RESTRUCTURING`, etc. One `SECURITY_CLAIM` block carries a typed
`SecurityClaimInfo` payload (`COUPON`, `PRINCIPAL`, `DIVIDEND`, `CONVERSION`,
`VOTE`, ...).

Why one action type instead of many:

- fewer `BlockType` switch-list updates;
- one action state machine, one handler, one store table;
- action-specific rules live in a typed parser/validator, not in consensus
  switch statements;
- the block payload is still explicit and auditable.

### 12.2 Payloads

`SecurityActionInfo` (serialized like `OrderOpenInfo` / `ContractEventInfo`):

```text
version
actionType
actionId            // hash(tokenId, type, sequence, termsHash)
assetClass          // equity | bond
tokenId
sequence
recordChainlength
exChainlength
payChainlength
termsHash
legalDocHash
entitlementRoot
entitlementTotal
payoutTokenId
payoutPool
successorTokenId
issuerSignatures
trusteeSignatures
```

`SecurityClaimInfo`:

```text
version
actionId
claimType
addressHash
amount
payoutTokenId
payoutAmount
proof
nullifier
```

Serialization must be deterministic and versioned. Do not use an unordered JSON
map as the canonical signed payload; sign a canonical byte encoding.

### 12.3 Handlers

Add in `bigt-ai-servercore/.../server/security/`:

- `SecurityActionInfo` / `SecurityClaimInfo` — typed payloads.
- `SecurityActionHandler` — `checkFull`, `checkFormal`, `checkPreConfirm`,
  `confirm`, `connect`.
- `SecurityClaimHandler` — the same hooks.
- `SecurityActionSupport` — latest action, sequence/nullifier checks, snapshot
  root lookup, vault balance lookup.
- `SecuritySnapshotService` — as-of holder set + Merkle tree.
- `SecurityProjectionService` — SQL rows for actions, snapshots, entitlements,
  claims.

Register in `l1-order-server/.../layer1/handler/Layer1HandlerConfiguration.java`:

```java
ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_SECURITY_ACTION, SecurityActionHandler::new);
ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_SECURITY_CLAIM, SecurityClaimHandler::new);
```

### 12.4 Action validation (consensus)

`SecurityActionHandler.checkFull` / `checkPreConfirm` must verify:

1. exactly one action transaction and one canonical payload;
2. `tokenId` exists and has `asset.class=equity|bond`;
3. the action type is legal for the asset class and the token profile
   (e.g. coupon only for bonds; split only for equity; call only if a call
   schedule exists);
4. issuer/trustee M-of-N signatures over the canonical payload meet the profile
   threshold;
5. `sequence` is the next action sequence for the token; `actionId` is unique;
6. record/ex/pay chainlengths are ordered and not in the past;
7. `termsHash`/`legalDocHash` are present; the legal reference is well-formed;
8. entitlement root/total are consistent with the declared pool/ratio;
9. the payout/principal/coupon vault is funded if the action requires funding
   at declaration (or the terms say funding happens before claims);
10. no conflicting active action for the same `(tokenId, actionType,
    recordChainlength)`;
11. for a successor/conversion action, the successor token exists and its
    metadata links back via `successorOf`.

Errors must be rejected, not silently skipped. A block that fails these checks
is invalid.

### 12.5 Claim validation (consensus)

`SecurityClaimHandler.checkFull` / `checkPreConfirm` must verify:

1. the action exists, is confirmed, and is in `ENTITLED`/`SETTLING`;
2. the claim type is allowed for the action;
3. `addressHash` matches an entitled leaf and the Merkle proof verifies against
   the committed root;
4. the nullifier `hash(actionId, addressHash, claimType)` is unused;
5. the payout token/amount matches the entitlement and the action terms;
6. the claim transaction's outputs conserve value (normal UTXO checks) or the
   claim handler creates a deterministic payout from a funded vault;
7. the policy allows the claimant and the payout token;
8. the claim window/deadline is respected.

### 12.6 Payout options

**A. Normal transfer from a claim vault (recommended v1).**

- The action block funds a claim vault (issuer/registrar M-of-N).
- A claim block contains the Merkle proof and spends a vault UTXO, paying the
  holder and returning change.
- The handler validates the proof/nullifier; the normal UTXO checks enforce
  conservation.
- The issuer/registrar/claim agent signs the claim transaction. This is
  operational, but simple and does not need a synthetic payout engine.
- For dividends/coupons, the claim agent can batch claims into one transaction.

**B. Synthetic payout transaction.**

- The claim handler records the entitlement and a payout instruction; the
  beacon confirmation path creates one synthetic transaction per action window,
  similar to order matching.
- This is closer to the contract executor but still has no `Contractresult`
  chain; the payout state lives in `security_claim`/`security_action` tables.
- It needs a deterministic ordering rule and careful reorg handling. Use only
  if the number of claims makes option A impractical.

**C. Off-chain batch distribution (pilot only).**

- The action block commits a payout root; the issuer sends normal transfers
  from a treasury/registrar account.
- No trustless claim enforcement; use only for a controlled pilot with a
  registrar/trustee.

### 12.7 Store

Add tables:

```text
security_action
security_action_seq
security_snapshot
security_entitlement
security_claim
security_policy          (if not reusing stablecoin policy)
security_vault           (or use normal UTXOs + an address convention)
```

Key constraints/indexes:

- `security_action(actionId)` unique;
- `security_action(tokenId, sequence)` unique;
- `security_snapshot(actionId)` unique;
- `security_entitlement(actionId, addressHash)` unique;
- `security_claim(actionId, addressHash, claimType)` unique;
- index `security_action(tokenId, recordChainlength)`;
- index `security_claim(nullifier)` unique.

These tables are confirmed/unconfirmed with the block that created them. A claim
row must be marked spent/unspent and its nullifier released on reorg. Do not use
the `contractresult` table.

### 12.8 BlockType switch-list work

Adding a block type is not just the enum. Update the lists the stablecoin plan
already enumerates (`plan/stablecoin-policy.md` §2, "Several block-type switch
lists must be updated"):

- `ServiceBase.getAllRequiredBlockHashes`
- `BlockWrap`
- `SlotService`
- `ServiceBaseReward`
- `ServiceBaseConfirmation`
- `ServiceBaseOrder`
- `BlockSaveService`
- `MempoolService`
- `ServiceBaseCheck.checkFullTypeSpecificSolidity`
- `ServiceBaseConnect.connectTypeSpecificUTXOs`
- `OrderMatchL1Params` / `OrderMatchL1TestParams`

This is the main cost of the typed-block model. Budget for it and add a test
that fails if a new block type is missing from any required list.

### 12.9 Reorg, finality and activation

- `SECURITY_ACTION` and `SECURITY_CLAIM` confirm/unconfirm exactly like other
  blocks; no separate execution chain to roll back.
- Claims/payouts wait for finality before external settlement.
- Append the block types at the end of `BlockType`; height-gate activation with
  the `SecurityActivation.ACTIVATION_CHAINLENGTH` constant shipped in the
  release (never a per-node JVM property).
- Old nodes reject the new block types before activation; do not enable until
  the validator set is upgraded.

### 12.10 Trade-off

| Dimension | Contract-event model | Typed security-block model |
|---|---|---|
| Per-contract execution chain | Required (`Contractresult`) | Not used |
| Contract tables/domain | Required | Not required |
| New block types | None | 2 (action + claim) |
| Switch-list plumbing | Low | Medium/high |
| First-class audit/query | Action stored as contract event + projection | Native block/table |
| Generic contract surface | Larger | Smaller |
| Reuse prediction executor | Direct | None |
| Determinism | Executor checkpoint | Block handler + tables |
| Recommendation if contract chain is unavailable | No | **Yes** |

If the constraint is firm ("no contract execution chain on L1-order"), the typed
security-block model is the correct design. The rest of this document's policy,
order-book, snapshot and rollout sections still apply; replace §3.3, §3.4 and
§3.7 with this section.

---

## 13. Summary

`L1-order` is the right first home for both equity and bonds because it already
has issuance, trading and HKD-X. The work is **not** a single feature toggle:
the chain must gain contract-event support, the contract tables, generalized
asset policy and security-specific order rules. Delivered in the staged order
above, with the existing stablecoin/order tests as a regression gate, it is
feasible without changing the `Token` wire format or adding a block type per
action.
