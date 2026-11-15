# L0 / L1 server-core separation — plan

Status: **Implemented (Phases 0–7).**

Implemented:

- L0 handler duplicates removed; `TokenCreationHandler` is shared from
  `net.bigtangle.server.handler`; `CorePostgreSQLFullBlockStore` lives in
  `layer0-server`.
- Security handlers/policy/store moved to `l1-order-server`; the
  `OrderBlockStore` capability owns the security schema and methods.
- Order validation/connect/confirmation moved to `l1-order-server`; the core
  calls a registered `OrderConfirmationExtension`.
- Contract/EVM/prediction confirmation moved to `l1-order-server` behind a
  `ContractExecutionExtension`; contract/EVM validation and mempool validators
  moved there too.
- `ContractExecutor` / registry moved to `l1-order-server`.
- Reward block-type selection derives from the chain allow-set through one
  shared helper used by both reward building and PoS proposal. BEACON and NFT
  remain explicit exclusions to preserve historical reward sets.
- Runtime stores are selected by module-provided `StoreFactory` hooks
  (order/contract), with security DDL owned by the order store.
- The deprecated `PREDICTION` store domain is removed; the order domain owns
  the merged prediction tables.
- Contract/EVM **store methods and schema** moved to `ContractStoreBase` and
  `ContractBlockStore` in `l1-order-server`; `Contractresult`/`Orderresult`
  moved there too. The shared `BlockStoreInterface` has no contract or order
  execution methods.
- Order/contract **conflict dependency** checks moved behind
  `OrderConfirmationExtension` / `ContractExecutionExtension`. Core conflict
  resolution and token-sum auditing call the extensions; they never read the
  order or contract result schema directly.
- Dead L1 fallback arms removed from beacon confirmation, and token creation is
  registered on the contract/EVM shell so every allowed type has a handler.
- Order execution-result storage moved to `OrderBlockStore`; only the order
  tables the L0 reward pipeline reads remain in the shared store.
- Security token creation keeps the core capability gate
  (`SecurityProfile.securityCreationAllowed`, like the stablecoin gate) so a
  chain without typed security blocks rejects the token before module policy;
  the profile and authorized-supply rules live in `SecurityTokenPolicy`.
- Layer-dependency guard added at `helper/check-layer-deps.sh` and run in CI.

Deliberate protocol metadata (kept in servercore, not L1 service logic):

- `DataClassName` → `BlockType` classification remains in
  `BlockSaveService`/`MempoolService` so L0 rejects an L1 payload instead of
  downgrading it to TRANSFER.
- Block-size/group metadata remains in `BlockWrap`.

Goal: make `bigtangle-servercore` chain-agnostic again. L0-only code should
live in `layer0-server`; L1-order-only code should live in `l1-order-server`
(or a small shared L1 module if other L1 runtimes are kept). Protocol data
(`bigtangle-core`) stays shared.

This plan is deliberately incremental: every phase is a behaviour-preserving
move, followed by the existing unit, scoping and full remote tests. No block
format, serialization, table name or consensus rule changes.

---

## 1. Assumptions and decision point

Assumption for this plan: **`l1-order-server` is the L1 base and the
long-term home for L1-only code**. `l1-contract-server` and `l1-evm-server`
now depend on it; `l1-pai-server` has been removed. `l1-social`,
`l1-payment` and `l1-nft` remain independent thin runtimes and do not use the
order/contract feature code.

Because contract/EVM nodes are built on `l1-order-server`, shared
contract/EVM code can move into `l1-order-server` without a dependency
inversion. The [shared-L1] markers below are retained only for code that
`l1-social` / `l1-payment` / `l1-nft` might also need.

Do not change the `BlockType` ordinals or the `DataClassName` wire values.

---

## 2. Current state

```
bigtangle-core          protocol data, BlockType, NetworkParameters, wallet
bigtangle-servercore    consensus + validation + storage + kafka/notify/p2p + L0/L1 leftovers
bigtangle-bridge        L0<->L1 anchors, peg vault, issuance keys
layer0-server           L0 runnable node + L0 handlers
l1-order-server         L1 base: order + prediction + security
l1-contract-server      generic contract chain (depends on l1-order-server)
l1-evm-server           EVM chain (depends on l1-order + l1-contract-server)
nft / payment / social  other independent L1 runtimes
```

Problems found in the current tree:

1. **L1-order-only feature code in servercore**
   - `net.bigtangle.server.security.*` (5 classes) is imported only by
     `l1-order-server`.
   - security store methods and `security_snapshot` / `security_entitlement`
     DDL still live in the shared store.
   - security token issuance checks are hard-coded in
     `ServiceBaseCheck.checkFullTokenSolidity`.

2. **L1 order logic in shared service classes**
   - `ServiceBaseCheck`: order-open/cancel and contract-event validation,
     plus order-helper methods.
   - `ServiceBaseConnect`: `connectOrder`, `connectCancelOrder`,
     `connectContractEvent`, `connectContractEventCancel`.
   - `ServiceBaseConfirmation`: order-matching confirmation, contract/EVM
     execution, prediction execution, order/contract conflict checks.
   - `MempoolService`: order/contract/EVM single-transaction validators.
   - `ServiceBaseReward`: a hard-coded list of all L1 block types.

3. **L0-only code in servercore**
   - `server.layer0.handler.NoOpConfirmHandler` and `RewardHandler` are
     duplicated in `servercore` and `layer0-server` under the same FQN.
   - `TokenCreationHandler` is duplicated (same FQN) and `servercore`'s copy is
     actually used by `l1-order-server`.
   - `UserDataHandler` in `servercore` is unused.
   - `CorePostgreSQLFullBlockStore` is used only by `layer0-server`.

4. **Dead L1 fallback arms in core switches**
   Handler registration already exists (`BlockTypeHandlerRegistry`), and L1
   modules register handlers. The in-class `switch` arms for L1 block types in
   `ServiceBaseCheck`, `ServiceBaseConnect`, `ServiceBaseConfirmation`,
   `ServiceBaseOrder` and `ServiceBase` are therefore unreachable on L1 and
   unreachable on L0 (block types are rejected by the allow-set). They can be
   deleted after the handlers own the logic.

5. **Per-module duplicated shell code**
   `BeforeStartup`, `DispatcherController`, schedule services and
   `Layer1HandlerConfiguration` are duplicated across L1 modules. This is
   module shell code, not servercore core code; consolidate only if the other
   L1 runtimes are retired.

---

## 3. Ownership rules

| Code | Home | Rationale |
|---|---|---|
| `BlockType`, `DataClassName`, `NetworkParameters`, block/tx payloads (`Order*Info`, `Contract*Info`, `Security*Info`, `StablecoinPolicy`, `EVMTransactionInfo`) | `bigtangle-core` | Wire/protocol format used by wallets, nodes and block serialization |
| Consensus core, conflict resolution, MCMC, reward verification, store base, Kafka/notify/p2p | `bigtangle-servercore` | Chain-agnostic |
| `BlockTypeHandler`, `SolidityContext`, handler registry, `ServiceBase*` base classes | `bigtangle-servercore` | Extension seams shared by every chain |
| L0 params, L0 handlers, L0 network config, `CorePostgreSQLFullBlockStore` | `layer0-server` | L0 runtime only |
| Order open/cancel validation, order confirmation, order APIs, order/prediction params | `l1-order-server` | L1-order only |
| Security actions/claims/snapshots and security token policy | `l1-order-server` | Only L1-order accepts security block types |
| Prediction engine and prediction confirmation | `l1-order-server` | Only L1-order registers the prediction executor |
| Contract event/EVM execution SPI | `l1-order-server` (or servercore until moved) | l1-contract / l1-evm are built on l1-order |
| Stablecoin policy support | `bigtangle-servercore` (shared) | Used by L0Test and `bigtangle-bridge`, not L1-only |
| `DataClassName` → `BlockType` classification | `bigtangle-servercore` | Protocol classification; moving it can let L0 accept a misclassified L1 tx as TRANSFER |

### Explicitly do **not** move

- `ServiceBaseOrder.generateOrderMatching`: the L0 reward pipeline calls it
  from `ServiceBase.calculateBlockOrderMatchingResult` on beacons. Only the
  **confirmation** part is L1-order-only.
- Order table persistence and `getAllOpenOrdersSorted` etc.: order tables are
  created on every layer for the reward pipeline.
- `StablecoinPolicySupport` and stablecoin handler/transfer logic: shared
  between L0Test, L1-order and the bridge.
- `BlockType`/`DataClassName` classification in `BlockSaveService` /
  `MempoolService`: keep central unless an equivalent deny/classification
  guard is added first.

---

## 4. Target shape

```
bigtangle-core
  BlockType, payloads, params, wallet

bigtangle-servercore
  consensus, conflict, reward verification, handler SPI, generic store
  no L1-order-only feature packages
  no L0-only handlers

bigtangle-bridge
  anchors, SPV, vault

layer0-server
  L0 handlers, L0 config, L0 store, L0 shell

l1-order-server
  order handlers/validation/confirmation
  prediction engine
  security handlers/store/API/policy
  order store schema/migration
```

Optional, only if other L1 runtimes stay:

```
bigtangle-l1core
  ContractExecutor SPI + generic contract/EVM validation
  shared L1 store interfaces
```

---

## 5. Phased implementation

### Phase 0 — Boundary guardrails (no production code change)

1. Add `helper/check-layer-deps.sh` that fails if:
   - `layer0-server` imports any `net.bigtangle.l1.*` class;
   - `l1-order-server` imports any `net.bigtangle.layer0.server.*` class;
   - `bigtangle-servercore` contains `net.bigtangle.server.security.*`;
   - `bigtangle-servercore` imports `net.bigtangle.l1.*`.
2. Wire it into the normal test/build helper (`helper/testall.sh` or Maven
   `validate` phase).
3. Add the script to CI.
4. Record baseline test results (full `mvn test` with PostgreSQL).

Exit: the guard exists and passes on the current tree (security/package
exceptions listed explicitly until moved).

### Phase 1 — Remove dead duplicates and L0-only leftovers (safe)

1. Delete the unused servercore copies:
   - `net.bigtangle.server.layer0.handler.NoOpConfirmHandler`
   - `net.bigtangle.server.layer0.handler.RewardHandler`
   - `net.bigtangle.server.layer0.handler.UserDataHandler`
2. Keep one canonical `TokenCreationHandler`:
   - move the shared implementation from `net.bigtangle.server.layer0.handler`
     to `net.bigtangle.server.handler` (servercore);
   - delete the duplicate in `layer0-server`;
   - update `TokenCreationService` and `Layer1HandlerConfiguration`.
3. Move `CorePostgreSQLFullBlockStore` from servercore to
   `layer0-server/src/main/java/net/bigtangle/store/` and update `BeforeStartup`.
4. Keep `Layer0Params` / `Layer0TestParams` in `bigtangle-core` (or servercore)
   because L1 modules use `Layer0TestParams` for the optional `server.chain=L0`
   mode. Do not move them to `layer0-server`.

Tests: full unit suite + layer0 scoping tests.

Exit: no duplicate FQN in `servercore`/`layer0-server`; layer0 store/Hander
ownership is clear.

### Phase 2 — Move the security feature to l1-order

1. Move `net.bigtangle.server.security.*` to
   `l1-order-server/src/main/java/net/bigtangle/l1/order/security/`:
   - `SecurityActionHandler`
   - `SecurityClaimHandler`
   - `SecurityActionSupport`
   - `SecurityActivation`
   - `SecuritySnapshotService`
2. Move `SecurityHandlerTest` and `SecuritySnapshotStoreDbTest` to
   `l1-order-server` tests.
3. Update `Layer1HandlerConfiguration` and `DispatcherController` imports.
4. Replace the hard-coded security gate in
   `ServiceBaseCheck.checkFullTokenSolidity` with a generic token-creation
   policy seam:
   - define `TokenCreationPolicy` in servercore (e.g.
     `validate(TokenInfo, NetworkParameters, store)`);
   - register `SecurityTokenPolicy` from l1-order;
   - keep the existing `SecurityProfile` data helpers in `bigtangle-core`.
5. Keep the security store methods in place for this phase; move them with
   the store split in Phase 3.

Tests: security handler tests, security snapshot DB test, token creation
tests on L0 and L1, full suite.

Exit: servercore has no `net.bigtangle.server.security` package and no
security-specific token check.

### Phase 3 — Store capability split + domain schema hooks

Goal: `BlockStoreInterface` contains only chain-agnostic storage, and each
module owns its schema.

1. Introduce capability interfaces in core/servercore:
   - `OrderBlockStore` for order/security/prediction store methods;
   - **[shared-L1]** `ContractBlockStore` for contract/EVM methods.
2. Change `OrderPostgreSQLFullBlockStore` to implement `OrderBlockStore` and
   move the security methods there:
   - `insertSecuritySnapshot`, `getSecuritySnapshot`;
   - `insertSecurityEntitlements`, `getSecurityEntitlements`,
     `getSecurityEntitlement`;
   - `markSecurityEntitlementClaimed`, `unmarkSecurityEntitlementClaimed`.
3. Move security table DDL/indexes and `ensureContractTables` migration into
   the order store (or a shared domain-store base):
   - table names/columns unchanged;
   - migration remains idempotent;
   - existing order databases must gain `security_snapshot` /
     `security_entitlement` on startup.
4. Remove security methods from `BlockStoreInterface` and
   `DatabaseFullBlockStore`; update `SecurityQueryService` and handlers to use
   `OrderBlockStore`.
5. Replace `StoreDomain`/`hasOrderDomain`/`hasContractDomain` with
   capability checks (`instanceof`) or domain hooks:
   - `PostgreSQLFullBlockStore` keeps only core/order tables needed by the
     reward pipeline;
   - each module's store subclass contributes its domain tables/indexes.
6. If other L1 runtimes remain, keep contract/EVM store methods in the
   shared-L1 capability interface rather than in `OrderBlockStore`.

Tests: `StoreDomainTest`, `CoreStoreSchemaTest`, security snapshot DB test,
fresh-DB and existing-DB migration tests, full suite.

Exit: `BlockStoreInterface` has no security methods; L0/order/contract stores
are provisioned by their own subclasses.

### Phase 4 — Move order validation/connect/confirm to l1-order

1. Move order validation from `ServiceBaseCheck` into an l1-order helper
   (`OrderValidationSupport`):
   - `checkFullOrderOpenSolidity`
   - `checkFormalOrderOpenSolidity`
   - `checkFullOrderOpSolidity`
   - `checkFormalOrderOpSolidity`
   - `checkOrderBaseToken`
2. `OrderOpenHandler` / `OrderCancelHandler` call the new helper directly.
3. Move the connect logic out of `ServiceBaseConnect` into the handlers:
   - `connectOrder` → `OrderOpenHandler.connect`
   - `connectCancelOrder` → `OrderCancelHandler.connect`
4. Move order confirmation out of `ServiceBaseConfirmation`:
   - `confirmOrderMatching`, `unconfirmOrderMatching`;
   - order-specific conflict check (`checkOrderSpent`) behind an optional
     extension/hook.
5. Delete the now-dead order arms from the core switches:
   - `ServiceBaseCheck` full/formal switches;
   - `ServiceBaseConnect.connectTypeSpecificUTXOs`;
   - `ServiceBaseOrder.calculateBlockOrderMatchingResult` order arms
     (keep the BEACON → generation path);
   - `ServiceBaseConfirmation` order block arms.
6. Delete the order-specific single-tx validators from `MempoolService`; move
   them behind a module-registered `TransactionDataValidator` seam.

Tests: order remote IT, order handler/params tests, `OrderPayoutConservation`,
mempool tests, L0/L1 scoping tests, full suite.

Exit: no order validation/connect/confirmation method in servercore; L0 still
rejects order block types and produces the same reward-chain behavior.

### Phase 5 — Move prediction and contract execution confirmation

1. Move `ServiceBaseConfirmation.confirmPredictionExecution` to l1-order
   (prediction is only registered there).
2. Introduce a chain extension seam for beacon confirmation, e.g.
   `BeaconExecutionExtension`:
   - core `ServiceBaseConfirmation` calls registered extensions on BEACON;
   - l1-order registers order matching + prediction extensions;
   - l1-contract registers generic contract/EVM extensions.
3. Move generic contract/EVM execution behind the same seam into l1-order.
   `l1-contract` and `l1-evm` already depend on l1-order, so this does not
   create a new dependency direction.
4. Move contract event validation and connect logic into l1-order as well;
   keep only the generic handler SPI in servercore.
5. Delete `hasContractDomain()`/`hasOrderDomain()` branches from core
   confirmation; extension registration becomes the capability signal.

Tests: prediction engine/ITs, contract/EVM tests, L0 beacon tests, full
remote suite.

Exit: core has no prediction-specific code; BEACON confirmation is driven by
registered modules.

### Phase 6 — Remove L1 block-type knowledge from core switches

1. `ServiceBaseReward.getListedBlockOfType`:
   - derive reward-eligible types from
     `networkParameters.getAllowedBlockTypes()` instead of a hard-coded list;
   - keep the core-only exclusions (`BEACON`, etc.) explicit;
   - add a test proving L0 and L1 collect the same sets as before.
2. `ServiceBase.dagBlockHashesFrom`:
   - remove L1-only arms; require the remaining type-specific requirements
     through handler metadata or a small requirement hook.
3. `MempoolService` / `BlockSaveService`:
   - keep the central `DataClassName` → `BlockType` classification (security
     reason: L0 must reject L1 data classes, not downgrade them to TRANSFER);
   - move only payload validation to a module-registered validator seam.
4. `BlockWrap` switch:
   - keep block-type size/group metadata in core; it is protocol metadata, not
     L1 service logic.
5. Audit remaining `switch (blockType)` sites; each L1 arm must be either
   replaced by a handler/extension or documented as protocol metadata.

Tests: reward tests, mempool dedup/validation tests, block-size tests, L0/L1
scoping tests, full suite.

Exit: no L1 service logic in core switches.

### Phase 7 — Optional shared-L1 consolidation

L1-order is now the L1 base:

- Move `ContractExecutor*`, contract/EVM validation, `Contractresult`, and the
  contract store methods into `l1-order-server`; `l1-contract` / `l1-evm`
  continue to consume them through their existing dependency.
- Keep the `l1-social` / `l1-payment` / `l1-nft` runtimes independent; they do
  not need order/contract feature code.
- Finish by deleting the `PREDICTION` store-domain compatibility path and any
  remaining L1-only constants from `servercore`.

---

## 6. Risks and mitigations

| Risk | Impact | Mitigation |
|---|---|---|
| Moving validation changes consensus decisions | chain fork | Pure move + delegate; keep assertions/tests; never alter validation order |
| Moving DDL breaks existing databases | node cannot start | Keep table/column names; idempotent `IF NOT EXISTS` / existence probes; test against an existing order DB |
| L0 accepts a misclassified L1 tx | consensus/security | Keep `DataClassName` → `BlockType` classification in core; add deny/allow-set tests |
| L1 modules accidentally depend on l1-order | cyclic/module inversion | Boundary check script; use `bigtangle-l1core` for shared-L1 |
| Handler registration order changes | different validation path | One handler per block type; registry already enforces replacement; add startup assertion |
| Spring component scanning changes bean set | missing beans at startup | Keep packages under `net.bigtangle` scanned by the L1 app; add context-start smoke test |
| Reward list changes | missing/extra reward references | Compare old/new block-type sets in a unit test; run remote order tests |

---

## 7. Verification

After every phase:

```bash
mvn -q -DskipTests package
# targeted module tests
mvn -q -pl l1-order-server -am -Dtest='PredictionEngineTest,DispatcherControllerPredictionTest,OrderMatchL1ParamsTest,OrderCrosstangleHandlerTest,StoreDomainTest,CoreStoreSchemaTest' -Dsurefire.failIfNoSpecifiedTests=false test
# full suite (requires local PostgreSQL on 5432, root/test1234)
mvn test
```

For store phases, also run:
- a fresh empty database;
- a copy of an existing `ordermatch` database (verify the migration adds
  security/contract tables once and is idempotent on restart).
For the remote harness: `helper/fulltest/remote.sh` (L0 + order + prediction
ITs).

---

## 8. Acceptance criteria

- `bigtangle-servercore` contains no `net.bigtangle.server.security` package.
- `bigtangle-servercore` contains no prediction engine/confirmation code.
- `bigtangle-servercore` contains no order-open/cancel validation, connect or
  confirmation methods.
- `BlockStoreInterface` contains no security/contract/order-domain-specific
  methods beyond what L0's reward pipeline needs.
- `layer0-server` does not import any `net.bigtangle.l1.*` class.
- `l1-order-server` does not import `net.bigtangle.layer0.server.*`.
- No duplicate FQN between `bigtangle-servercore` and `layer0-server`.
- L0 still rejects every L1 block type; L1-order still accepts its old set.
- Full `mvn test` and the remote harness pass.
