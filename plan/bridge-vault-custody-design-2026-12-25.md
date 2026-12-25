# Decentralized bridge vault custody design (C4, 2026-12-25 review)

## Problem

The genesis-fixed bridge vault is an M-of-N P2SH script, but the current
`BridgeService` release path requires **one** node to hold M private keys
(`bridge.vaultPriKeyHexList`) and build the complete `scriptSig` locally. That
makes the vault custody centralized: whichever node operates the bridge can
release alone, and the other key holders only exist as offline backups. A
single compromised bridge host moves all collateral.

The release *authority* is already the confirmed L1 burn anchor
(`VaultReleaseInfo` + `LayerAnchor`), not the vault keys. The remaining task is
to remove the co-located-key trust point without weakening that rule.

## Goals

- No single bridge node holds enough vault private keys to release alone.
- Every operator runs independently with one vault key.
- Any node can combine independent operator signatures into the existing
  M-of-N P2SH vault spend; no new script type is required.
- Two competing releases can never both confirm.
- A release is only signed for a burn anchor that is confirmed and finalized
  on L0 and whose exact vault output is still unspent.

## Non-goals / remaining limits

- The M operators can still **withhold** a release (liveness censorship). They
  cannot create a release without a valid burn anchor, cannot redirect funds,
  cannot double-release, and cannot forge a different amount/recipient.
- Key rotation is not covered by this design; changing the vault script still
  requires a new genesis vault configuration (or a future migration
  transaction that moves collateral to a new vault).

## Protocol

### 1. Deterministic release transaction

Every operator must sign exactly the same sighash, so the release transaction
is constructed from chain facts only, with no node-local values:

- inputs: exactly the vault output named by the burn (`vaultRef` =
  `pegInBlockHash:0`), sequence fixed (`0xffffffff`), locktime fixed;
- outputs: exactly one, the burn recipient and the burn amount/token
  (all-or-nothing vault spend, no change);
- data: `VaultReleaseInfo(chainId, anchorBlockHash, vaultRef, recipient,
  amount, tokenIdHex)` exactly as today;
- version/other header fields fixed.

The sighash uses the existing P2SH redeem script and the chain's transaction
verification flags (`tx.hashForSignature(0, redeemProgram, SigHash.ALL,
false)`). Because every field comes from the confirmed anchor + burn, all
operators derive the same transaction digest.

### 2. Operator key provisioning

Denote the vault redeem pubkeys (sorted) as `P1..PN`, threshold `M`. Each
operator `i` is configured with:

- the vault redeem script / public key set (chain parameter, genesis-fixed);
- **one** private key `sk_i` matching `P_i` (its operator identity);
- an operator endpoint (or peer-to-peer message handler) accepting a signed
  `VaultReleaseRequest` for a confirmed burn.

No node holds M keys. A node with no vault key can still relay requests,
combine signatures, and submit the release transaction.

### 3. Request and partial signature

A coordinator (any L0 node, including one without a key) detects a confirmed
finalized anchor burn and builds the deterministic release transaction. It
publishes:

```
VaultReleaseRequest {
  chainId, anchorBlockHash, vaultRef, recipient, amount, tokenIdHex,
  txDigest            // sighash of the deterministic release tx
}
```

The request is itself checked by each operator against chain state before
signing:

1. the anchor block is confirmed and finalized on L0;
2. the anchor's `LayerAnchor` carries a burn matching the request fields;
3. the named vault output is still unspent;
4. the request fields reconstruct the same `txDigest` under the vault redeem
   script.

If all hold, the operator signs `txDigest` with `sk_i` and returns
`PartialSignature { operatorPubkey, signature }`. Signatures are ordinary
ML-DSA signatures; they are **independent signatures**, not a threshold
aggregate, and combine by ordering them by the signer's index in the sorted
redeem script.

### 4. Combination and broadcast

Any node that has collected M valid `PartialSignature` values (each verified
against the corresponding redeem pubkey and `txDigest`) assembles the standard
P2SH multisig `scriptSig` (`OP_0 <sig...> <redeemScript>`), ordered as
`OP_CHECKMULTISIG` requires, wraps the deterministic transaction in a
CROSSTANGLE block, and submits it.

Because the transaction is deterministic:

- every operator signature is over the same transaction, so any M collected
  signatures form one valid spend;
- if the burn is reorged out before the release confirms, the anchor ceases to
  be confirmed/final and operators stop signing; the pending block can be
  replaced by the existing `BridgeService` retry logic (which already rebuilds
  obsolete pending releases);
- two different release blocks can only differ in their block wrapper, never
  in the spending transaction; the single vault UTXO means at most one can be
  confirmed, and the deterministic transaction prevents a second, distinct
  spend from being combined.

### 5. Replay and reorg handling

- The vault record is marked spent only on confirmation (existing rule).
- A pending release is tracked per vault as today. Partial signatures are
  cacheable keyed by `(chainId, anchorBlockHash, vaultRef, txDigest)`; an
  operator drops its partial signature once the vault is spent or the anchor
  is no longer finalized.
- An operator must not sign a request whose anchor is not yet confirmed and
  finalized (same finality gate as `BridgeService.processPegOut`).

### 6. Production startup guard

In production mode (`bridge.active=true` and a genesis-fixed vault):

- count the operator keys configured on this node that match the active vault
  redeem script;
- if the node holds `>= M` matching keys, **refuse to start** (or refuse to
  enable vault release) and log the requirement to split keys across nodes.

Development/test harnesses may opt out explicitly via a separate property so
single-node drills still work; the production scripts must not set it.

### 7. Acceptance criteria (from the review)

- three nodes with one key each complete a release;
- one node alone cannot (its collected partial signatures never reach M);
- two competing releases never both confirm (deterministic tx + single vault
  output);
- a burn without a confirmed finalized anchor cannot gather M signatures.

## Implementation slices

1. **Deterministic release builder** shared by `BridgeService` and operators
   (extract from `processPegOutBurn`, no node-local block fields in the tx).
2. **Operator signing endpoint and request validation** (confirmed finalized
   anchor, matching burn, unspent vault, digest match).
3. **Partial-signature store and combiner** (verify, dedupe by operator pubkey,
   assemble P2SH scriptSig at threshold M).
4. **Startup guard** against co-located threshold keys in production.
5. **Tests:** 3-operator happy path, 2-signature refusal, competing request
   conflict, non-final anchor refusal, withheld-key liveness failure documented.

This design does not change L0 consensus rules: the release transaction and
consensus validation (`L0AnchorHandler.validateVaultRelease`) are unchanged.
Slices 1-3 change the bridge signing workflow; slice 4 changes production
startup behaviour and was approved together with the other L0 startup changes.

## Implementation (2026-12-25, approved)

| Slice | Implementation | Tests |
|---|---|---|
| 1 deterministic release builder | `VaultReleaseTransactionBuilder` fixes version/locktime/sequence, builds the single-input/single-output release transaction from the anchor burn and locked vault output, and computes the exact P2SH/P2PKH release sighash. `BridgeService.processPegOutBurn` now builds through it. | `VaultReleaseCustodyTest#threeIndependentOperatorsProduceOneDeterministicRelease` |
| 2 operator endpoint and validation | `VaultReleaseRequest` + `VaultReleasePartialSignature` wire payloads. `BridgeService.buildVaultReleaseRequest`, `signVaultReleaseRequest` and `acceptVaultReleasePartial` validate confirmed finalized anchor, matching anchor burn, unspent named vault output, chain vault script and deterministic digest before signing. L0 endpoints `signVaultReleaseRequest` and `submitVaultReleasePartial` expose the protocol. | `VaultReleaseCustodyTest` (request validation, finality, spent output, wire round trip) |
| 3 partial store and combiner | `VaultReleaseSignatureStore` verifies and deduplicates partials by operator public key. `VaultReleaseCombiner` verifies each signature against the redeem key set and assembles the ordered P2SH `scriptSig` (OP_0 + M signatures + redeem script). `BridgeService.tryCombineVaultRelease` collects local and configured `bridge.vaultOperatorUrls` partials and submits once threshold is met. | `VaultReleaseCustodyTest` (3-operator happy path, 2-signature refusal, competing request, 3-of-3 withheld key) |
| 4 startup guard | `BridgeService.validateColocatedVaultKeys` refuses to start an active M-of-N vault node holding `>= vaultM` matching private keys unless `bridge.allowColocatedVaultKeys=true` (dev/test drills only). Production `prod.sh` accepts per-host `BRIDGE_VAULT_OPERATOR_PRIKEYS` and `BRIDGE_VAULT_OPERATOR_URLS`. | `VaultReleaseCustodyTest#startupGuardRefusesThresholdKeysOnOneNodeUnlessDevOptOut` |

### Operator rollout

- Each L0 operator node configures the chain's `bridge.vaultPubKeyHexList` +
  `bridge.vaultM` (genesis-fixed public configuration) and exactly one matching
  private key in `bridge.vaultPriKeyHexList` (or one entry of
  `BRIDGE_VAULT_OPERATOR_PRIKEYS` on its host).
- Every release node also configures `bridge.vaultOperatorUrls` (or
  `BRIDGE_VAULT_OPERATOR_URLS`) with the L0 operator API bases. A coordinator
  with no private key still works if it has the public vault configuration.
- Production must not set `bridge.allowColocatedVaultKeys`. Existing deployments
  that currently hand the full `BRIDGE_VAULT_PRIKEYS` list to one host will be
  refused at startup until the keys are split across nodes.
- The M operators can still withhold a release (liveness censorship); this is
  the documented remaining limit.
