# Stablecoin Policy & Seize — Implementation Plan (Track B)

Status: **Testnet-only core slice on `L1-order`; not consensus-safe for production until the blockers in §12 are fixed.**
Parent: [`plan/hkd.md`](hkd.md) §6.4 (Track B native HKD on `L1-order`).

Implemented in this slice:

- `bigt-ai-core/.../core/StablecoinPolicy.java` — policy model, address hashing,
  list commitment, allow/deny eligibility.
- `bigt-ai-core/.../core/StablecoinPolicyMode.java`.
- `BLOCKTYPE_STABLECOIN_POLICY` appended to `BlockType`.
- `bigt-ai-servercore/.../server/stablecoin/StablecoinPolicySupport.java` —
  latest confirmed policy lookup, authority M-of-N verification.
- `bigt-ai-servercore/.../server/stablecoin/StablecoinPolicyHandler.java` —
  validation + persistence as a `UserData` row.
- `bigt-ai-servercore/.../server/stablecoin/StablecoinTransferHandler.java` —
  input-owner and output-recipient enforcement for stablecoin transfers.
- L1-order registration and `OrderMatchL1Params`/`TestParams` allow the new
  block type.
- `Wallet.createStablecoinPolicyTransaction(...)` — one-signature builder;
  callers add the remaining M-of-N signatures.
- `Wallet.createStablecoinToken(...)` — creates/reissues a `TokenType.currency`
  token with the `asset.class=stablecoin`, HKD, decimals, issuer, profile and
  reserve-attestation metadata.
- `StablecoinPolicyTest` and `StablecoinPolicySupportTest` — serialization,
  list commitment, allow/deny behavior, profile detection.
- `StablecoinPolicyHandlerTest` — valid first policy, wrong signer, paused
  policy, blocked input owner, allowed input owner (mocked store; Mockito is
  a test-scope dependency in `bigt-ai-servercore`).
- `StablecoinPolicyStoreDbTest` — PostgreSQL scratch-DB integration for
  `userdata` persistence and confirmed-only latest-policy lookup; skipped when
  no local PostgreSQL is reachable (same pattern as `OutputsIdempotencyDbTest`).

Not yet implemented (see §12): dedicated SQL tables (v1 uses `userdata`),
same-version conflict detection, height-gated activation, seize, policy admin
API/UI, token-profile issuance tooling, live-token integration test, and a
policy cache.

Goal: make issuer address blocking **consensus-enforced** for Track B native
HKD, with an optional seizure path. This is a hard-fork feature: old nodes do
not understand the new block types, so it must be height-gated and rolled out
with a coordinated validator upgrade.

---

## 1. Scope

In scope:

- `StablecoinPolicy` state: `paused`, `mode` (allowlist/denylist), list
  commitment, issuer M-of-N authority, version.
- `BLOCKTYPE_STABLECOIN_POLICY` to create/update policy.
- Transfer validation for every stablecoin input owner and output recipient.
- Optional `BLOCKTYPE_STABLECOIN_SEIZE` with legal-order hash and timelock.
- Store schema, handler registration, activation height, tests, rollout.

Out of scope:

- Track A HKDAP (Anchorpoint's Ethereum contract) and Track C RedCoin (PSP
  ledger). Their issuers control blocking; we cannot enforce it on-chain.
- A general-purpose permissioning system for every token. This is scoped to
  tokens with `asset.class=stablecoin` and only on `L1-order`.
- Privacy-preserving set membership (ZK proofs). v1 uses hashed addresses and
  a Merkle root.

---

## 2. Current state (why this is needed)

From the current code:

- `Token.revoked` is documented as **informational, not consensus**; it is not
  checked in transfer validation.
- `Token.tokenstop` only stops future reissuance; transfers continue.
- `server.permissioned` / `access_grant` is a **node-local API gate** in
  `BaseDispatcherController.checkPermission`; it cannot freeze UTXOs or stop
  direct P2P transfers.
- `ServiceBaseCheck.checkFullTypeSpecificSolidity` has
  `case BLOCKTYPE_TRANSFER: break;` — there is no per-address policy.
- The transfer path is UTXO-based: an issuer cannot invalidate a UTXO without a
  consensus rule that allows it.
- **Block type is persisted by name, not ordinal.** The wire format writes
  `BlockType.name()` and reads `BlockType.valueOf(...)` (`Block.java`), and
  `blocks.blocktype` is `VARCHAR(50)` in `PostgreSQLFullBlockStore`. Existing
  blocks are therefore safe when a new constant is added. Some
  derived/display/queue paths still use `ordinal()` (`BlockEvaluationDisplay`,
  `DatabaseFullBlockStoreBase.blockTypeFromDB`, `ServiceBaseConfirmation`,
  `P2PRelayService`), so append at the end to keep those stable. Old nodes
  still cannot resolve an unknown name, so activation is still required.
- Several block-type switch lists must be updated when a new type is added:
  `ServiceBase.getAllRequiredBlockHashes`, `BlockWrap`, `SlotService`,
  `ServiceBaseReward`, `ServiceBaseConfirmation`, `ServiceBaseOrder`,
  `BlockSaveService`, `MempoolService`, and
  `ServiceBaseCheck.checkFullTypeSpecificSolidity` (its `default:` throws
  `RuntimeException("No Implementation")` when no handler is registered).
- **Value does not only move via `BLOCKTYPE_TRANSFER` on `L1-order`.**
  `ORDER_OPEN` spends the offered token; order-matching payouts are a virtual
  transaction built in `ServiceBaseOrder.generateOrderMatching` and paid to
  `beneficiaryAddress` at beacon time (`ServiceBaseConnect`); order cancel
  refunds; `CROSSTANGLE` peg-in/peg-out mints or burns wrapped value. A
  transfer-only check is bypassable through the order book or the bridge.
- **Receive paths are fail-open.** `BlockStoreService.addNonChain` is called
  with `allowUnsolid=true` on gossip/Kafka/batch paths and swallows solidity
  exceptions (only `CROSSTANGLE` is fail-closed). `batch=true` skips
  `checkFullTransactionalSolidity` entirely, trusting the local mempool, and
  `saveBatchBlock` calls `markTxValidated` so beacon connect skips re-checks.
- **Handlers replace, not extend, the built-in check.**
  `BlockTypeHandlerRegistry` is one handler per type (`handlers.put`), and
  `checkFullTypeSpecificSolidity` returns the handler result instead of the
  switch. A handler for an existing type must call the old check itself.
- **There is no fee-exempt list.** The only exemptions are the epoch-start
  beacon mint and zero-input `CROSSTANGLE` peg-ins
  (`ServiceBaseCheck.checkFullTransactionalSolidity`, `crossChainMint`/
  `mintTx`). Any other zero-input tx fails value conservation, script
  verification and `NoFeeException`.

So today: **the issuer cannot block an address on-chain.** This plan adds the
missing consensus rule.

---

## 3. Design

### 3.1 `StablecoinPolicy` (consensus data)

New `bigt-ai-core` class, serialized like `TokenInfo`/`RewardInfo` (extends
`DataClass`, `toByteArray`/`parse`/`parseChecked`):

```text
StablecoinPolicy {
  tokenId                 // on-chain token id (pubkey hex)
  policyVersion           // monotonic, starts at 1
  previousPolicyHash      // hash of the previous policy block (null for v1)
  paused                  // global transfer pause
  mode                    // ALLOWLIST | DENYLIST
  listRoot                // 32-byte Merkle root of hashed addresses
  entries[]               // hashed addresses (sorted, unique)
  authorityPubKeys[]      // issuer M-of-N keys
  threshold               // signatures required
  legalRefHash            // optional policy/legal reference
}
```

Rules:

- `tokenId` must resolve to a token with `asset.class=stablecoin`; reject for
  other tokens.
- `policyVersion = latest.policyVersion + 1`; reject gaps, rollback or replay.
- `previousPolicyHash` must equal the latest confirmed policy block hash.
- `entries` must be sorted, unique, and hash to `listRoot`.
- Address hash = `SHA-256(hash160)`, where `hash160` is derived from the
  **connected output script** (never the stored `UTXO.fromaddress`):
  P2PKH → its hash160; P2PK (incl. PQ keys) → `hash160(pubkey)`, so the same
  key maps to the same entry regardless of script form. Do not store raw
  addresses on chain.
- Scripts that cannot be normalized to one hash160 (bare multisig, P2SH,
  unknown) are **rejected** for stablecoin inputs and outputs once a policy
  exists; otherwise a denylisted holder escapes by moving to such a script.
- `asset.class=stablecoin` lives in `TokenKeyValues`, which is
  issuer-supplied. The classification of the **first** issuance (tokenindex
  0) is authoritative and immutable; reissuances cannot drop it.
- Authority keys and threshold must match the issuer's policy authority. For
  v1, derive them from the token's `multisignaddress` set and `signnumber`, or
  store a separate policy authority on the first policy block. Pick one and
  document it; do not allow arbitrary keys to install a policy.
- `paused=true` blocks stablecoin transfers. Decide explicitly whether
  redemption/burn remains allowed (recommended: yes, so holders can exit).
- `paused`, `mode`, `listRoot` and `entries` are consensus state; everything
  else is metadata.
- **Effective height.** A policy takes effect at
  `effectiveHeight = confirming beacon chainlength + policyDelay`. Every check
  resolves "the policy for token T at height H" (the highest confirmed
  version with `effectiveHeight <= H`), mirroring
  `getRewardConfirmedAtHeight` / `chainlength <= ?` queries. Never validate
  against "latest confirmed" or a node-local cache keyed only by token, or
  nodes that see policy and transfer in different orders diverge.

**Scope of the lock — per asset, not global.** The policy is keyed by
`tokenId`, so it only affects that issuer's stablecoin. A blocked address can
still use `bc`, other tokens, and other issuers' assets. This is deliberate:
it scopes the issuer's authority to its own asset and avoids a global
censorship primitive. A chain-wide block (e.g., a sanctions list applied to
every asset) is a separate governance policy, not this one.

Consequences to make explicit:

- A multi-token transaction fails as a whole if any stablecoin leg violates the
  policy; the other assets are not individually “blocked”, but the transaction
  cannot settle.
- `bc` fee/change outputs are unaffected, so a blocked address can still spend
  `bc` for fees. It cannot move the blocked stablecoin.
- Seizure is also per `tokenId`; it cannot seize other assets.
- Decide whether token creation/mint outputs are checked. Recommended: apply
  the same eligibility check to mint outputs, unless the issuer explicitly
  allows mint-to-blocked and records it as an issuer action. Otherwise a
  blocked address can receive the asset via a mint.
- Decide whether redemption/burn from a blocked address is allowed. Recommended:
  allow it as an exit path, or require a separate issuer approval.

### 3.2 Block types

Append to the **end** of `BlockType` (wire/DB persist the enum `name()`, but
ordinal-based derived paths exist):

```java
BLOCKTYPE_STABLECOIN_POLICY(false, NetworkParameters.MAX_DEFAULT_BLOCK_SIZE, false),
BLOCKTYPE_STABLECOIN_SEIZE(false, NetworkParameters.MAX_DEFAULT_BLOCK_SIZE, false)
```

- Both are non-coinbase, no reward.
- Policy block: one transaction carrying `dataClassName="StablecoinPolicy"`
  plus a `bc` fee input/change output. Fee policy:
  - **Decided:** require the normal `bc` fee, like `TOKEN_CREATION`. There is
    no fee exemption and no script-check exemption; the existing conservation,
    script and fee checks apply unchanged, so the fee is a spam bound.
  - The authority signs `sha256("StablecoinPolicy" || chainId ||
    policy.toByteArray())`, deliberately excluding the transaction
    inputs/outputs. The issuer can sign first and any funded wallet can pay
    the fee. The handler requires every input and output to be BIG, so a
    policy transaction cannot move the stablecoin.
- **Do not batch policy/seize blocks.** `checkFullTransactionalSolidity` has a
  `batch` shortcut that returns success without running transaction checks.
  Policy and seize blocks must be validated individually (add them to the
  non-batchable set in `BlockSaveService`), or the batch path must still run
  the type-specific handler. Otherwise the policy/seize checks can be
  bypassed.
- **Fail-closed ingestion.** Add both types to the `CROSSTANGLE`-style
  fail-closed guard in `BlockStoreService.addNonChain` and
  `BlockSaveService.saveBlockPermissive`, so a gossip/Kafka block that fails
  validation is rejected rather than saved solid.
- Seize block: one transaction carrying `dataClassName="StablecoinSeize"`,
  inputs are the seized stablecoin UTXOs, outputs go to a burn/treasury
  address, plus a `bc` fee input/output. It is a value transaction with special
  authorization.

### 3.3 Policy update validation

Add `StablecoinPolicyHandler implements BlockTypeHandler`:

- `checkFormal`/`checkFull`: parse data, validate authority signatures
  (chain-scoped payload hash), token profile, entries/root, size limits, and
  that every input/output is BIG. Do **not** consult "latest confirmed
  policy" for version continuity: that verdict depends on how far a node's
  confirmation has progressed (see §3.4).
- `checkPreConfirm`: at confirming chainlength `L`, require
  `previousPolicyHash` to equal the policy in force at `L - policyDelay`
  (highest version confirmed at or before that height) and
  `policyversion == inForce.version + 1`. This is the binding continuity
  check; a v2 that arrives before v1 is not permanently invalid, it is vetoed
  until v1 is in force and is re-evaluated by invalid-block rehabilitation.
- `connect`: insert the policy and entries into the store, mark the previous
  version superseded (keep all versions for audit).
- `confirm`: update confirmation state, emit an event, invalidate the policy
  cache.
- Signatures: reuse the token-creation multi-sign format
  (`MultiSignByRequest` in `tx.getDataSignature()`), verified with
  `PQScriptUtils.verifyPQ` against the policy authority set. Do not reuse
  `Token.revoked`.
- Block size: 100k entries × 32 bytes ≈ 3.2 MB, which must fit
  `MAX_DEFAULT_BLOCK_SIZE`. Prefer **diff updates** (`added[]`, `removed[]`,
  resulting `listRoot`) over resending the full set; cap entries per block.
  This is a DoS bound as well as a propagation bound.
- Conflicts: add `ConflictType.POLICYISSUANCE` in `BlockWrap` keyed by
  `(tokenId, version)` (same pattern as token reissuance), so two competing
  policies for the same version cannot both confirm. The confirmed lookup is
  `StablecoinPolicySupport.confirmedPolicyBlockHash`.

### 3.4 Transfer enforcement

Add `StablecoinTransferHandler implements BlockTypeHandler` and register it
for `BLOCKTYPE_TRANSFER` on `L1-order`:

- **Enforcement is confirmation-time, not receive-time.** `checkFormal` and
  `checkFull` are policy-free (stateless); otherwise a node whose confirmed
  view lags marks a block invalid that another node accepts. The binding check
  is `checkPreConfirm` at the confirming chainlength `L`.
- Effective rule: a transfer confirmed at `L` is checked against the highest
  version policy confirmed at or before `L - policyDelay`
  (`StablecoinPolicySupport.activePolicy`). `policyDelay` is the consensus
  constant `StablecoinPolicySupport.POLICY_DELAY_BLOCKS` (1 block). It used to
  be a `-D` system property; that let two validators compute different
  policy-in-force heights from the same beacon, so changing it now requires a
  coordinated release. The policy row's confirmation chainlength comes from
  the block evaluation; no schema change is needed.
- No policy in force: allow (non-stablecoin transfer, or pre-activation).
- For each transaction, determine the stablecoin token ids present in inputs
  and outputs. Resolve each token's own policy; never apply issuer A's policy
  to issuer B's asset.
- Mempool admission keeps the same eligibility check as a **best-effort early
  filter**, not consensus. When a policy confirms, pending transactions of
  that token are evicted (`MempoolService.evictTokenTransactions`) so they are
  not batched under the old rules.
- Batch isolation: stablecoin transfers are grouped separately per token (and
  policy transactions one per block), so one veto cannot sink unrelated
  transactions in a 250-transaction batch (`BlockSaveService.groupTransfersByToken`).
- Orders: `OrderOpenHandler`/`OrderCancelHandler` run the same eligibility
  check in `checkPreConfirm` (inputs and refund outputs). Order matching skips
  a payout leg whose beneficiary is ineligible or whose stablecoin is paused
  (`ServiceBaseOrder.filterStablecoinPayouts`); the order's funds stay locked
  instead of rejecting the beacon.
- Bridge: v1 rejects any `CROSSTANGLE` transaction whose value carries a
  Track B stablecoin on **L1-order** (`L1CrosstangleHandler`), where the
  wrapped value would be minted or burned. L0 does not carry user-issued
  tokens, so the L0 anchor handler does not need (and no longer has) this
  check.
- Chain scoping: a stablecoin token may only be created on a chain whose
  `getAllowedBlockTypes()` contains `BLOCKTYPE_STABLECOIN_POLICY`
  (`StablecoinPolicySupport.stablecoinCreationAllowed`, enforced in
  `checkFormalTokenSolidity`/`checkFullTokenSolidity`). Production L0 and every
  L1 except L1-order reject the creation itself; the L0 test chain keeps
  allowing it for the e2e.
- L0 handler registration is conditional: the stablecoin transfer/policy
  handlers are registered only when the node's parameters allow the policy
  block type (today `Layer0TestParams`); production L0 keeps
  `NoOpConfirmHandler` for TRANSFER.
- Mint: `TokenCreationHandler.checkPreConfirm` vetoes a paused stablecoin mint
  and any ineligible mint recipient (`mintOutputsEligible`). The first issuance
  has no policy yet and passes; reissuance is checked against the policy in
  force.
- Token creation/mint is a separate block type, not `BLOCKTYPE_TRANSFER`.
  Decide whether to apply the same eligibility check to mint outputs in
  `StablecoinIssuanceHandler`; recommended yes, or explicitly allow
  issuer-mint-to-blocked and log it.
- If `paused`: reject any transfer that creates a stablecoin output; decide
  whether spending-only (burn/redeem) is allowed.
- For every **input** of a stablecoin token: resolve the owner address from the
  previous output script and require eligibility.
- For every **output** of a stablecoin token: resolve the recipient address and
  require eligibility.
- Check both directions. If only outputs are checked, the address can still
  spend existing UTXOs; if only inputs are checked, it can still receive.
- Eligibility:
  - ALLOWLIST: hash(address) must be in the policy set.
  - DENYLIST: hash(address) must not be in the policy set.
- `bc` fee/change outputs are unaffected.
- Cache policies keyed by `(tokenId, effectiveHeight range)`, never by
  `tokenId` alone; invalidate on policy confirm/unconfirm.
- Error types: `StablecoinPausedException`,
  `StablecoinAddressBlockedException` (or `VerificationException` with a
  stable message/code).

Other value paths on `L1-order` (same eligibility rule, same policy-at-height):

- `ORDER_OPEN`: input owners and `beneficiaryAddress` must be eligible for
  the offered and the target stablecoin.
- Order-matching payouts (`generateOrderMatching`): a payout of a stablecoin
  to an ineligible beneficiary at the beacon's height must be deterministic —
  recommended: the order is skipped by matching and refunded on cancel only
  if the refund address is eligible, else stays frozen. Decide and document.
- `ORDER_CANCEL` refunds: same rule as payouts.
- `CROSSTANGLE` peg-in/peg-out of a stablecoin: recipient/owner must be
  eligible.
- `TOKEN_CREATION` mint outputs (see §3.1).

Where checks run:

- **Solidity** (`checkFull`): early reject for well-behaved nodes.
- **Confirmation** (`checkPreConfirm`, evaluated at the confirming beacon's
  height): the authoritative check. Solidity alone is insufficient because
  receive paths are fail-open and policy may change between receipt and
  confirmation.
- **Mempool admission** (`MempoolService`): run the same check, since batch
  blocks skip transactional solidity. Do not `markTxValidated` a batch block
  that contains stablecoin legs, so beacon connect re-checks it.

Hook points:

- `ServiceBaseCheck.checkFullTypeSpecificSolidity` and
  `checkFormalTypeSpecificSolidity` delegate to a registered handler
  **instead of** the switch, and the registry holds one handler per type. On
  `L1-order` the default `TRANSFER` case is a no-op, so a
  `StablecoinTransferHandler` is safe there. For `ORDER_OPEN`/`ORDER_CANCEL`
  (already handled by `OrderOpenHandler`/`OrderCancelHandler`) and
  `TOKEN_CREATION` (falls back to `checkFullTokenSolidity`), wrap or extend
  the existing handler/check; do not register a second handler that silently
  replaces it.
- Keep `ServiceBaseCheck.checkBlockBeforeSave` allowed-type gating in mind:
  add the new block types to `OrderMatchL1Params.getAllowedBlockTypes()`.
- `ServiceBaseConfirmation`/`ServiceBaseConnect` use handlers first; add
  `confirm`/`connect` where state must be written. The fallback switch still
  needs cases for the new types if a handler is not registered.

### 3.5 Seizure (optional, separate activation)

Do **not** ship seizure in v1 unless the licensing regime requires it.

Preferred alternative — **freeze + burn-and-reissue**: the policy marks
specific outpoints (or the address) frozen, making them permanently
unspendable by consensus; the issuer then mints a replacement amount to
treasury via normal issuance and records the legal reference. Supply
accounting treats frozen-and-replaced outpoints as burned. This reaches the
same legal outcome without any bypass of owner-signature verification.

If a true seize is still required:

```text
StablecoinSeize {
  tokenId
  legalRefHash
  reason
  authoritySignatures
  destinations[]        // burn/treasury
}
```

Consensus rules:

- The token has a policy and the affected address is currently blocked
  (denylisted or not allowlisted).
- Inputs are stablecoin UTXOs owned by the blocked address and are unspent.
- Authority M-of-N signatures cover the exact transaction hash, outpoints and
  destinations.
- `blockHeight >= policy.updatedAtHeight + seizeDelay` (timelock), with a
  per-policy or per-chain delay. This gives an appeal window.
- `legalRefHash` is present and signed; store it with the event. Optionally
  require a pre-registered court/regulator reference.
- Outputs go to a burn address or issuer treasury; no output to the original
  owner or an arbitrary third party.
- Normal owner signature verification is bypassed for these inputs **only**;
  every other check (double-spend, value conservation, fee) still applies.
  This requires a special case in the script `Verifier` path of
  `checkFullTransactionalSolidity` — the highest-risk change in this plan;
  it needs a dedicated security review.
- Emit `Seized(tokenId, from, amount, legalRefHash, txid, height)`.
- Replay: each outpoint can be seized once; the normal spent-state check
  covers this, plus a seize-event table for audit.
- Guardrail: separate activation height from the policy activation; require
  governance sign-off and a documented runbook.

### 3.6 Activation and hard fork

- Add a chain-level activation height, following the existing
  `NetworkParameters.getPqSuiteActivationHeight` pattern, e.g.
  `OrderMatchL1Params.getStablecoinPolicyActivationHeight()`:
  - testnet: `0` (or a low height);
  - mainnet: a scheduled height, default `Long.MAX_VALUE` (never) until the
    fork is approved.
- Before activation:
  - reject the new block types in `checkBlockBeforeSave`;
  - do not enforce policy on transfers;
  - existing stablecoin tokens behave as today.
- At activation:
  - all validators must already run the new code;
  - existing stablecoin tokens without a policy default to `paused=false`,
    `mode=DENYLIST`, empty list (allow all) until the issuer publishes one;
  - or require policy creation in the same upgrade window for tokens flagged
    stablecoin. Document the migration choice.
- Old nodes: an old node receiving a new block-type **name** will fail
  `BlockType.valueOf(...)` and may fork. The activation height must be after
  the validator upgrade is complete. Publish
  the height, monitor, and have a pre-activation rollback plan (after
  activation, rollback is a chain split and must be a governance decision).
- Gate: the allowed-type check already runs on every ingestion path in
  `BlockStoreService.addNonChain` (`checkAllowedBlockType`) and in
  `checkBlockBeforeSave`; add `height < activationHeight` → reject there.
  Transfer/order enforcement is likewise skipped for heights below
  activation.

---

## 4. Store and schema

Add to `BlockStoreInterface` and `DatabaseFullBlockStore` /
`PostgreSQLFullBlockStore`:

```sql
CREATE TABLE stablecoin_policy (
  tokenid        VARCHAR NOT NULL,
  version        BIGINT  NOT NULL,
  previoushash   VARCHAR,
  paused         BOOLEAN NOT NULL,
  mode           VARCHAR NOT NULL,
  listroot       BYTEA   NOT NULL,
  authority      BYTEA   NOT NULL,   -- serialized key list
  threshold      INT     NOT NULL,
  legalrefhash   VARCHAR,
  blockhash      VARCHAR NOT NULL,
  chainlength    BIGINT,
  confirmed      BOOLEAN NOT NULL DEFAULT FALSE,
  PRIMARY KEY (tokenid, version)
);
CREATE INDEX stablecoin_policy_latest ON stablecoin_policy (tokenid, version DESC);

CREATE TABLE stablecoin_policy_entry (
  tokenid        VARCHAR NOT NULL,
  version        BIGINT  NOT NULL,
  addresshash    BYTEA   NOT NULL,
  PRIMARY KEY (tokenid, version, addresshash)
);
CREATE INDEX stablecoin_policy_entry_lookup ON stablecoin_policy_entry (tokenid, addresshash);

CREATE TABLE stablecoin_seize (
  tokenid        VARCHAR NOT NULL,
  txhash         VARCHAR NOT NULL,
  blockhash      VARCHAR NOT NULL,
  amount         NUMERIC NOT NULL,
  legalrefhash   VARCHAR,
  status         VARCHAR NOT NULL,
  PRIMARY KEY (tokenid, txhash)
);
```

Store methods:

- `insertStablecoinPolicy(policy, blockhash, chainlength)`
- `getLatestStablecoinPolicy(tokenid)`
- `getStablecoinPolicy(tokenid, version)`
- `insertStablecoinPolicyEntries(tokenid, version, entries)`
- `isStablecoinAddressEligible(tokenid, addressHash, mode)` (or load the set)
- `updateStablecoinPolicyConfirmed(...)`
- `insertStablecoinSeize(...)`, `getStablecoinSeize(...)`

Migration:

- DDL is additive; existing chains create empty tables.
- No backfill: absence of a policy = allow all until the issuer publishes one.
- Store `confirmed` and use the same confirm/unconfirm pattern as other
  records so reorgs do not leave a stale policy active.
- Cache: per-node policy cache keyed by `(tokenid, version)`, invalidated by
  policy connect/confirm/unconfirm. Do not cache a policy beyond its
  confirmed status.

---

## 5. Consensus integration points (exact files)

| File | Change |
|---|---|
| `bigt-ai-core/.../core/BlockType.java` | Append `STABLECOIN_POLICY`, `STABLECOIN_SEIZE` at the end |
| `bigt-ai-core/.../core/StablecoinPolicy.java` (new) | Data model + serialization |
| `bigt-ai-core/.../core/StablecoinSeize.java` (new) | Seize data model |
| `bigt-ai-servercore/.../service/base/ServiceBaseCheck.java` | Optional `policyTx` fee exemption; switch `default` cases; activation gate; seize `Verifier` exception (if seize ships) |
| `bigt-ai-servercore/.../store/BlockStoreService.java` | Fail-closed ingestion for policy/seize blocks; activation gate in `checkAllowedBlockType` |
| `bigt-ai-servercore/.../service/base/ServiceBaseOrder.java` | Eligibility in `generateOrderMatching` payouts and cancel refunds |
| `l1-order-server/.../handler/OrderOpenHandler.java`, `OrderCancelHandler` | Extend with eligibility checks (do not replace) |
| `bigt-ai-servercore/.../service/base/ServiceBase.java` | Add new types to `getAllRequiredBlockHashes` (policy references previous policy hash) |
| `bigt-ai-servercore/.../server/core/BlockWrap.java` | Add conflict candidates: policy version conflict; seize outpoint conflict |
| `bigt-ai-servercore/.../service/SlotService.java` | Add new types to `ordertypes` so they are rewardable |
| `bigt-ai-servercore/.../service/base/ServiceBaseReward.java` | Add new types to `getListedBlockOfType` |
| `bigt-ai-servercore/.../service/base/ServiceBaseConfirmation.java` | Add fallback cases / handler confirmation |
| `bigt-ai-servercore/.../service/base/ServiceBaseOrder.java` | Add no-op cases |
| `bigt-ai-servercore/.../service/BlockSaveService.java` | Map `"StablecoinPolicy"`/`"StablecoinSeize"` data classes to block types; exclude both from batch grouping; fail-closed in `saveBlockPermissive`; no `markTxValidated` for batches with stablecoin legs |
| `bigt-ai-servercore/.../service/MempoolService.java` | Same mapping for mempool classification; eligibility check at admission |
| `bigt-ai-servercore/.../layer0/handler/` (or a new `stablecoin` package) | `StablecoinPolicyHandler`, `StablecoinTransferHandler`, `StablecoinSeizeHandler` |
| `l1-order-server/.../layer1/handler/Layer1HandlerConfiguration.java` | Register the handlers |
| `l1-order-server/.../params/OrderMatchL1Params.java` | Allow new block types; expose activation height |
| `bigt-ai-servercore/.../store/BlockStoreInterface.java` | New store methods |
| `bigt-ai-servercore/.../store/DatabaseFullBlockStore.java` | Implement policy/entry/seize persistence |
| `bigt-ai-servercore/.../store/PostgreSQLFullBlockStore.java` | DDL + indexes |
| `bigt-ai-core/.../wallet/Wallet.java` | Build policy/seize blocks (issuer tooling) |
| `../wallet/packages/bigtangle-ts` | TS builders for policy/seize (operator tooling) |
| `../wallet/services/asset-api` | Policy admin endpoints + blocked-address checks |

---

## 6. API / operator surface

Issuer-only endpoints (separate auth scope, mTLS/HSM; not consumer API):

```text
POST /v1/issuance/assets/{assetId}/policy
  { mode, paused, entries[], authoritySignatures[], legalRefHash }
  -> { policyVersion, blockHash }

GET  /v1/assets/{assetId}/policy
  -> { version, paused, mode, listRoot, updatedAtHeight }

POST /v1/issuance/assets/{assetId}/seize
  { outpoints[], destinations[], legalRefHash, authoritySignatures[] }
  -> { txId, status }
```

The consumer transfer API (`POST /v1/assets/{assetId}/transfers`) returns a
stable error code/message when blocked or paused. Do not leak the full policy
list to unauthenticated callers.

Operations:

- Policy changes require four-eyes approval and HSM-backed M-of-N signatures.
- Publish an audit event for every policy version and every block/unblock.
- Provide a reconciliation export: policy versions, list diffs, blocked
  addresses (hashed), freeze/unfreeze events, seize events.

---

## 7. Security, privacy, and legal

- **Authority compromise:** policy/seize keys are as powerful as mint keys. Use
  separate roles, HSMs, M-of-N, rotation, and a timelock for unblock/seize.
- **Seizure is a consensus bypass of ownership.** Do not ship it without a
  legal basis, court/regulator order reference, appeal window, and governance.
  Many regulated stablecoins only blacklist; seizure is optional.
- **Privacy:** store hashed addresses. A raw denylist leaks holder addresses.
  The Merkle root commits to the set; the entries can be stored hashed. For
  large sets, consider proofs instead of full lists.
- **DoS:** cap policy block size and entry count; rate-limit policy updates;
  cache lookups; avoid O(n) scans per transfer.
- **Policy rollback/replay:** enforce monotonic versions and
  `previousPolicyHash`; reject duplicate versions.
- **Reorgs:** policies and entries must participate in the normal
  confirm/unconfirm flow; a policy block below the finalized checkpoint is
  final, above it can revert.
- **Liveness:** decide whether redemption/burn is allowed while paused. A
  global pause that also blocks redemption can trap holders and may be
  unacceptable.
- **External tracks:** for HKDAP/RedCoin, blocking is the issuer/PSP's power;
  our API can only refuse to service an address or request a freeze.

---

## 8. Test plan

### Unit / property

- `StablecoinPolicy` serialization round-trip; unknown fields/version rejected.
- Entries: sorted, unique, hash-to-root; address canonicalization.
- Policy version monotonicity, previous-hash chaining, replay/rollback.
- Authority threshold: too few, wrong keys, duplicate signatures, valid M-of-N.
- Transfer: allowed address, blocked input, blocked output, both, pause,
  redeem-during-pause, non-stablecoin unaffected, multi-token transaction,
  change/fee output.
- Fee exemption for policy blocks; fee enforcement for seize blocks.
- Seize: blocked address required, timelock, legal ref, authority signatures,
  outputs to burn/treasury, replay, partial seizure.
- Activation: pre-activation rejected; post-activation accepted; default
  no-policy behavior.
- Address normalization: P2PK vs P2PKH of the same key hit the same entry;
  multisig/P2SH/unknown scripts rejected for stablecoin legs.
- Policy-at-height: transfer at `effectiveHeight-1` uses old policy, at
  `effectiveHeight` uses new.
- Competing v(n+1) policies with the same `previousPolicyHash` conflict.

### Integration / end-to-end

- Create Track B token → publish policy → transfer allowed → block address →
  transfer rejected (send and receive) → unblock → transfer allowed.
- Pause → transfers rejected, redemption behavior as designed → unpause.
- Policy update version 2 → old version no longer active → reorg/unconfirm.
- Seize (if enabled) → UTXOs spent to burn/treasury → supply/audit updated.
- Existing non-stablecoin transfers and L0 flows unaffected.
- Blocked address: `ORDER_OPEN` rejected; as beneficiary, receives no match
  payout; cancel refund follows the documented rule.
- Address blocked while it has an open order.
- Peg-in/peg-out of the stablecoin to/from a blocked address rejected.
- Two nodes receive the policy update and a transfer in opposite orders and
  reach the same confirmed state.
- Gossip-received invalid policy block is rejected, not saved solid.
- Batch block built from a stale mempool containing a now-violating tx is not
  confirmed.
- Wallet/asset-api: policy admin, blocked error code, idempotent transfer.

### Fork / rollout

- Old-node simulation: pre-activation block accepted; post-activation new block
  rejected by old code; new nodes converge.
- Activation-height boundary: height-1 vs height; mempool does not include new
  types before activation.
- Reorg across activation height (testnet only).

### Performance / adversarial

- 100k-entry policy lookup per transfer; cache hit ratio; block propagation.
- Huge/duplicate/malformed policy blocks rejected without DoS.
- Forged authority signatures, replayed seize, double-spend of seized UTXO.
- Fuzz the policy parser and entry list.

---

## 9. Rollout phases

| Phase | Duration | Deliverables | Exit gate |
|---|---|---|---|
| **P0 — Spec & sign-off** | 1–2 weeks | Freeze data model, fee policy, default mode, pause/redeem semantics, seize go/no-go, activation plan | Architecture + legal/compliance sign-off |
| **P1 — Core model + store** | 2–3 weeks | `StablecoinPolicy`, `StablecoinSeize`, DDL, store methods, migrations | Unit tests green; no consensus wiring yet |
| **P2 — Block types + handlers** | 2–3 weeks | Enum append, handlers, registration, fee/activation gating, all block-type switch lists | Blocks accepted/rejected correctly on a dev chain |
| **P3 — Transfer enforcement** | 2 weeks | `StablecoinTransferHandler`, policy cache, errors, tests | Allowed/blocked send+receive tests green |
| **P4 — Policy API + wallet** | 2 weeks | Issuer endpoints, `asset-api` policy view, TS/Java builders | Operator can publish a policy end-to-end |
| **P5 — Seize (optional)** | 3–4 weeks | Seize block, timelock, legal ref, audit export | Only if legally required; security review |
| **P6 — Testnet activation** | 2 weeks | Activation height, old-node test, load/DoS, runbooks | Testnet fork clean; rollback drill |
| **P7 — Mainnet activation** | 1 week + soak | Coordinated upgrade, monitoring, incident runbook | All validators upgraded; activation height reached; no divergence |

Critical path: **P1 → P2 → P3 → P4 → P6 → P7.** P5 can run in parallel but must
not delay P6; ship it behind a separate activation height.

---

## 10. Definition of done

- A stablecoin policy can be published, updated and read on `L1-order`.
- Transfers to and from a blocked address are rejected by consensus, not by a
  node-local API.
- Pausing stops transfers with documented redemption semantics.
- Policy versions are monotonic, signed by the issuer authority, and auditable.
- If enabled, seizure requires a blocked address, M-of-N authority, a legal
  reference and a timelock; it cannot seize arbitrary UTXOs.
- Activation is height-gated, tested with old/new node simulations, and
  documented in a runbook.
- Non-stablecoin transfers and all other chains are unaffected.

---

## 11. Open decisions

1. **Fee (decided):** require a normal `bc` fee with no exemption; the
   authority signature is chain-scoped and excludes the fee inputs/outputs.
2. **Set representation:** full hashed list in the block vs Merkle root +
   per-transfer proofs. v1 recommendation: bounded full list.
3. **Default mode:** allowlist (permissioned) vs denylist (open). Recommendation:
   denylist with empty initial set for Track B; allowlist for institutional
   deployments.
4. **Pause semantics:** allow redemption/burn while paused? Recommendation: yes.
5. **Seize:** is it legally required? Is freeze + burn-and-reissue
   sufficient (recommended) or is a signature-bypassing seize required? What
   timelock and authority threshold?
6. **Authority:** reuse the token's `multisignaddress`/`signnumber`, or a
   separate policy authority? Recommendation: separate, explicitly registered
   in the first policy block.
7. **Activation:** exact mainnet height and upgrade window.
8. **Privacy:** hashed entries vs a commitment-only design with proofs.
9. **Cross-chain:** policy applies only to Track B on `L1-order`; external
   assets remain issuer/PSP-controlled.
10. **Orders of a newly blocked address:** skip in matching and freeze, or
    allow fill/refund? Must be deterministic at the beacon height.
11. **`policyDelay`:** blocks between policy confirmation and effect
    (trade-off: responsiveness vs. determinism margin and user notice).

---

## 12. Implementation status and remaining work

Status: **testnet-only. Do not enable on a production chain until the
consensus blockers below are fixed.**

### Done

- Policy data model and serialization; address hashing/eligibility and list
  commitment.
- Policy block type, handler, authority signature verification.
- Persistence as `UserData` rows (version history retained; confirmed filter).
- Transfer enforcement for stablecoin inputs and outputs, at block validation
  and at mempool admission (`StablecoinTransferHandler`).
- L1-order handler registration and block-type plumbing (plus L0-test, so the
  remote e2e can use its stable transfer path).
- One-signature policy transaction builder in `Wallet`.
- Batch-block validation: only `Success` blocks are `markTxValidated`.
  `MissingCalculation` is no longer marked (it is returned before the full
  type-specific check runs), and an `Invalid` batch block is never promoted, so
  a policy-rejected block cannot connect its outputs at confirmation.
- Policy transactions are saved one per block (singleton groups); they are
  never packed into a shared batch that the one-transaction handler rejects.
- A later policy version **defers** (`MissingCalculation`) while the referenced
  previous policy is unconfirmed, instead of hard-failing — fixes the
  v2-before-v1 split.
- Deterministic same-version tie-break: `latestPolicy` selects the lowest
  policy block hash. This is a convergence stopgap, not a substitute for
  conflict points.
- Unit tests for the core model, handler (including deferral), mempool
  admission, same-version tie-break, and a PostgreSQL store-integration test.
- `RemoteStablecoinIT` live e2e: token creation, allowlist policy, rejected
  issuer transfer, allowed holder transfer.
- **Confirmation-time enforcement:** transfers are policy-free in
  `checkFormal`/`checkFull`; the binding check is `checkPreConfirm` against the
  policy in force at `confirmingChainlength - policyDelay`.
- **Policy continuity at confirmation:** `previousPolicyHash` must match the
  policy in force at `L - policyDelay`; a v2 seen before v1 is vetoed at
  confirmation and re-evaluated later, not permanently invalid.
- **`ConflictType.POLICYISSUANCE`** keyed by `(tokenid, version)`, wired into
  `ConflictPoint`/`ConflictCandidate`, `BlockWrap`, and the confirmation
  conflict switches. The hash tie-break is now only a defensive fallback.
- **Fee:** policy transactions pay the normal BIG fee; the handler requires
  every input/output to be BIG, and the authority signs the chain-scoped
  payload hash.
- **Mempool eviction** of a token's pending transfers when a policy confirms.
- **Orders / bridge / mint enforcement:** order open/cancel confirmation-time
  checks, pre-match exclusion of ineligible order beneficiaries (funds stay
  locked; cancels for ineligible beneficiaries are ignored), CROSSTANGLE
  stablecoin rejection on L1-order, and mint-output eligibility.
- **Chain scoping:** stablecoin token creation is rejected when the chain does
  not allow `BLOCKTYPE_STABLECOIN_POLICY`; production L0 registers no
  stablecoin handlers.
- **Per-token transfer batching** so a confirmation veto cannot sink unrelated
  transfers.

### Remaining — production readiness

1. **Production tuning / ordering tests.** `policyDelay` defaults to 1 block;
   set it at least to the finality depth in production. Add tests for two nodes
   observing policy/transfer events in opposite order and for the
   effective-height boundary.
2. **Adversarial review of the new confirmation path.** Exercise reorg across
   a policy height, a policy that confirms while a matching payout is being
   built, and a stablecoin order that is cancelled while paused.
3. **Policy cache / performance.** Each confirmation check re-reads policy rows
   and block evaluations; add a per-block cache keyed by
   `(tokenid, maxChainlength)`.

### Remaining — hardening / operational

5. **Formal checks read the database.** `checkFormal` performs the full policy
   lookup, so the same work runs twice and a "formal" (stateless) check depends
   on DB state. Keep `checkFormal` to parsing/ordering/authority-shape checks
   and enforce store-dependent policy only in `checkFull`.
6. **Performance/DoS.** Every stablecoin transfer re-reads all policy versions,
   calls `getBlockWrap` per row, parses every entry, and `isEligible` rebuilds a
   `HashSet` per call (O(n) per input and output). Add a per-block policy cache
   and build the eligibility set once per policy.
7. **Token lookup consistency.** `latestToken` falls back to an unconfirmed
   token while policies are read confirmed-only; a reissue that drops
   `asset.class` would silently disable enforcement. Freeze the stablecoin flag
   on the first issuance and read it confirmed-only.
8. **Activation height.** The block type is allowed on `L1-order` immediately;
   add a chain-level activation height and reject pre-activation blocks.
9. **Storage hardening.** Replace `UserData` rows with dedicated
   `stablecoin_policy`/`stablecoin_policy_entry` tables when the schema is
   frozen; keep the confirmed filter and add a policy cache.
10. **Token creation tooling.** `Wallet.createStablecoinToken(...)` sets the
    metadata; still add the operator/API flow that publishes the first policy.
11. **M-of-N builder.** `Wallet.createStablecoinPolicyTransaction` adds one
    signature; add a merge/sign flow for the issuer threshold.
12. **Redemption/pause semantics.** Define whether burn/redeem is allowed while
    paused.
13. **Seize.** Optional `BLOCKTYPE_STABLECOIN_SEIZE` with legal ref, timelock,
    and burn/treasury outputs.
14. **Remote e2e hardening.** Run the same flow on L1-order once its
    transfer-block fork/confirmation instability is fixed, add policy v2, and
    promote the test from `-Dbigtangle.stablecoin.e2e=true` to a required gate.
    Run with:

    ```bash
    STABLECOIN_E2E=true SKIP_PREDICTION=1 \
      helper/fulltest/remote.sh net.bigtai.server.remote.RemoteStablecoinIT
    ```

15. **API/operator surface.** Issuer-only policy endpoints and audit export.
