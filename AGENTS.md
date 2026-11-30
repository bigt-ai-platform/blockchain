# AGENTS.md

## L0/L1 separation is a hard architecture constraint

This repository runs two chain layers:

- **L0 (`layer0-server`)** — production settlement/consensus deployment.
- **L1 (`l1-order-server` and the chains built on it)** — application chains.

`bigt-ai-servercore` must stay chain-agnostic. See
`plan/l0-l1-core-separation.md` for the full rationale and history.

**Do not change L0 deployment behaviour on a running chain.** Any change that
touches L0 consensus, storage, schema, block acceptance, reward selection,
startup, or deployment must be treated as high risk. Prefer an L1-only or
extension-based change. If a requirement cannot be met without affecting L0,
stop and confirm with the user before implementing it.

### Activation policy: epoch-0 is allowed on a fresh chain

The L0 consensus fixes are epoch-gated (`L0_CONSENSUS_FIX_*_EPOCH` in
`L0ConsensusFixGate`). The gates exist so that replaying pre-reset history
stays byte-identical — they are not a permanent freeze. When L0 and ORDER are
re-cut from genesis (`plan/fresh-reset-l0-order.md`), that replay constraint no
longer applies:

- A gated fix **may ship active at epoch 0**, and a new fix may be
  unconditional, provided the whole mesh starts from the same genesis.
- A gate at `0` must be correct from the genesis block: no legacy-path
  fallback, and tests must cover genesis activation.
- Every node must carry the same gate values and the same image; a mixed mesh
  forks.
- Flipping a gate default on an **existing** chain, or activating a gate at a
  non-zero epoch during a rolling rollout, still needs explicit user
  confirmation.

The ownership, store and extension rules below are unchanged.

## Ownership rules

| Code | Home |
|---|---|
| `BlockType`, `DataClassName`, `NetworkParameters`, wire payloads (`Order*Info`, `Contract*Info`, `Security*Info`, `StablecoinPolicy`, `EVMTransactionInfo`) | `bigt-ai-core` |
| Consensus, conflict resolution, MCMC, reward verification, handler SPI, `ServiceBase*` seams, Kafka/notify/p2p, chain-agnostic store | `bigt-ai-servercore` |
| L0 parameters, L0 handlers, L0 config, `CorePostgreSQLFullBlockStore` | `layer0-server` |
| Order validation, order/prediction confirmation, security, order store schema | `l1-order-server` |
| Contract/EVM execution, contract store schema | `l1-order-server` (`l1-contract-server` / `l1-evm-server` consume it) |
| Stablecoin policy and `DataClassName` → `BlockType` classification | `bigt-ai-servercore` (shared/protocol) |

Dependency directions:

- `layer0-server` must not import `net.bigtai.l1.*`.
- `l1-order-server` must not import `net.bigtai.layer0.server.*`.
- `bigt-ai-servercore` must not import `net.bigtai.l1.*`.
- `l1-contract-server` / `l1-evm-server` may depend on `l1-order-server`.
- `l1-social-server`, `l1-payment-server`, `l1-nft-server` stay independent of
  order/contract feature code.

Run the guard after boundary-related changes:

```bash
helper/check-layer-deps.sh
```

## Store rules

- `BlockStoreInterface` is chain-agnostic; do not add order-, contract-,
  security-, EVM-, or prediction-specific methods to it.
- Module capabilities live in `OrderBlockStore` and `ContractBlockStore`.
- Module schema/DDL lives in module store subclasses
  (`OrderPostgreSQLFullBlockStore`, `ContractStoreBase`), not in shared
  `PostgreSQLFullBlockStore` / `DatabaseFullBlockStore`.
- Runtime stores are selected through `StoreFactory`; L0 uses
  `CoreStoreFactory`, order uses `OrderMatchStoreFactory`, contract/EVM uses
  `ContractStoreFactory`.
- Do not reintroduce the retired `PREDICTION` store domain.
- Keep table and column names stable; migrations must be idempotent.
- A new column for an existing database belongs in `updateDatabse()` behind a
  per-column `ensure*` probe (see `PostgreSQLFullBlockStore.ensureAdditiveColumns`).
  `getCreateTablesSQL()` runs only when the `settings` table is absent, so a
  column added there alone never reaches a running store.

## Extension rules

- L1-specific validation/confirmation/connect logic belongs behind the
  existing seams: block-type handlers, `OrderConfirmationExtension`,
  `ContractExecutionExtension`, `TokenCreationPolicy`, and
  `TransactionDataValidator`.
- Do not add new L1 block-type arms to core `switch` statements. Register a
  handler/extension instead.
- Module-specific executor lookups (EVM, prediction) must use exact classname
  lookup and must not fall back to the generic default executor.
- Registry registrations must be idempotent per class, because multiple
  Spring contexts can share a JVM in tests.

## Explicitly do not move

- `ServiceBaseOrder.generateOrderMatching`: L0 reward generation uses it.
- Order tables needed by the L0 reward pipeline (`orders`, `matching`, etc.).
- `StablecoinPolicySupport` and stablecoin transfer/policy logic.
- `DataClassName` → `BlockType` classification in `BlockSaveService` /
  `MempoolService`; moving it can let L0 accept an L1 payload as TRANSFER.
- Block-size/group metadata in `BlockWrap`.

## Verification

After boundary, store, validation, or reward changes:

```bash
mvn -q -DskipTests package
mvn -B verify
helper/check-layer-deps.sh
```

Full verification requires PostgreSQL (`DB_HOSTNAME`, `DB_PORT`,
`DB_USERNAME`, `DB_PASSWORD`). L0 scoping, reward, and store-schema tests must
pass before any change is considered complete.
