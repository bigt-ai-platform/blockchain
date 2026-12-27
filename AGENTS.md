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

### Consensus fixes are unconditional

The L0 consensus fixes (election, state transitions, fork choice, election
snapshots, per-epoch withdrawals, bootstrap window, inactivity leak, strict
finality, P1–P5 and L1 P7) **no longer have activation epochs or heights**.
They were removed when L0 and ORDER were re-cut from genesis
(`plan/fresh-reset-l0-order.md`); the old `L0_CONSENSUS_FIX_*` /
`L1_TOKEN_CREATION_FIX_*` configuration is gone.

- A consensus change must be correct from the genesis block: there is no
  legacy-path fallback to hide behind.
- Every node must run the same image. A mixed mesh forks.
- Changing a consensus rule on an **existing** chain still needs explicit user
  confirmation and a new genesis (or a new, explicitly-designed mechanism).

The ownership, store and extension rules below are unchanged.

## No production deployment from agent work — hotfixes only

**Agent work does not deploy to production.** Code fixes, reviews, refactors
and feature work stop at a verified tree and a merged commit; the operator
runs the production cut, upgrade and drill. Do not run `helper/prod/*.sh`
`up`/`reset`/`upgrade.sh`, do not push images for production, and do not
re-cut a production chain from genesis as part of a fix — not even when the
change is a fresh-genesis rule change that "needs" the cut to take effect.

Production work is limited to **hotfixes**: a defect that is live on a
production chain and cannot wait for the next planned release. Even then:
- confirm with the operator first, and state the exact commands and blast
  radius (chains, nodes, databases, Kafka topics) before running them;
- take a database backup of every chain database the change can touch;
- roll one node at a time and stop on the first divergence.

Everything else (re-cuts, consensus-rule changes, image bumps, bridge
drills) is handed over as a written procedure plus the evidence that the
tree is ready: see `helper/prod/l0-reset.md`, `helper/prod/reset-order.md` and
`helper/prod/upgrade.sh`.

## Ownership rules

| Code | Home |
|---|---|
| `BlockType`, `DataClassName`, `NetworkParameters`, wire payloads (`Order*Info`, `Contract*Info`, `Security*Info`, `StablecoinPolicy`, `EVMTransactionInfo`) | `bigt-ai-core` |
| Consensus, conflict resolution, MCMC, reward verification, handler SPI, `ServiceBase*` seams, Kafka/notify/p2p, chain-agnostic store | `bigt-ai-servercore` |
| L0 parameters, L0 handlers, L0 config, `CorePostgreSQLFullBlockStore` | `layer0-server` |
| Order validation, order/prediction confirmation, security, order store schema | `l1-order-server` |
| Contract/EVM execution, contract store schema | `l1-order-server` (`l1-contract-server` consumes it) |
| Stablecoin policy and `DataClassName` → `BlockType` classification | `bigt-ai-servercore` (shared/protocol) |

Dependency directions:

- `layer0-server` must not import `net.bigtai.l1.*`.
- `l1-order-server` must not import `net.bigtai.layer0.server.*`.
- `bigt-ai-servercore` must not import `net.bigtai.l1.*`.
- `l1-contract-server` may depend on `l1-order-server`.
- `l1-social-server`, `l1-payment-server` stay independent of order/contract
  feature code.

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
