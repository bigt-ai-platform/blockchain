# Decentralized L0/L1 bridge plan

## Goal

Remove the two remaining bridge trust anchors:

1. `bridge.trustedL0Source=true` and L0 HTTP endpoints for peg-in lock existence/finality and anchor adoption.
2. Genesis-fixed anchor signer and issuance key quorums as the authority for cross-chain value.

After this work, a bridge action is accepted only when it carries a verifiable proof that the source-chain event is on a finalized source-chain checkpoint and that the destination light-client state can advance from a previously trusted checkpoint. Endpoints remain availability relays only.

## Trust model

Every chain keeps its own validator set and consensus. The bridge relies on each source chain's honest-validator supermajority for source-chain safety and liveness, and on genesis-fixed light-client bootstrap data. There is no node-local trusted endpoint and no fixed bridge operator key set.

## Protocol

### Light-client state

For each source chain, the destination stores:

- `chainId`
- `epoch`
- `checkpointHash`
- `nextValidatorSetHash`
- `nextValidatorSet` snapshot (validator public keys and effective weights)

A checkpoint transition certificate contains:

- previous epoch and checkpoint hash
- target epoch and checkpoint hash
- next validator set hash and the snapshot matching that hash
- signatures by the validator set stored at the previous checkpoint

The verifier requires:

- exact one-epoch advancement and matching previous checkpoint
- valid chain-domain-separated signatures, no duplicate signers
- strict supermajority of the previous validator-set weight (`3 * signed > 2 * total`)
- `hash(nextValidatorSet) == target.nextValidatorSetHash`

The destination records the new checkpoint only after the transition verifies. A fork or replayed certificate cannot advance the state because epoch and previous checkpoint are both bound and monotonic.

### Validator-set commitments

Consensus blocks must commit the validator set that validates the next checkpoint. The implementation uses the beacon reward metadata/header commitment and consensus validation of the next-epoch snapshot. A node cannot choose a validator set in a proof without the previous trusted set signing the transition.

### L1 -> L0 peg-out

1. Burn transaction on L1 is included in a finalized L1 block. The proof carries the transaction, its Merkle branch to the block merkle root, the confirmation provenance to the finalized checkpoint, and the L1 checkpoint transition certificate chain.
2. `LayerAnchor` carries the checkpoint proof and burn proofs instead of relying on anchor signer keys.
3. `L0AnchorHandler` verifies the transition against the stored L1 light-client state and verifies every burn inclusion proof before releasing vault value.
4. Multiple burns remain batched per anchor by committing a Merkle root of burn events in the finalized checkpoint or by carrying multiple inclusion proofs under the same checkpoint.

### L0 -> L1 peg-in

1. Lock transaction on L0 is included in a finalized L0 block. The mint transaction carries the L0 checkpoint proof, transaction inclusion proof, and declaration of destination chain/vault/amount/token/beneficiary.
2. `L1CrosstangleHandler` verifies the L0 light-client transition and the lock output directly, then authorizes the chain-scoped mint. The fixed issuance key signature is no longer required once the light-client rule is active.
3. Replay protection remains the issued-lock key derived from the locked outpoint and destination chain.

### Anchor adoption on L1

`AnchorWatcherService` accepts an L0 anchor record only with an L0 finalized-block inclusion proof and advances the L0 light-client state. The endpoint is only used to fetch candidate proofs.

## Implementation phases

1. **Proof core (implemented in this change)**: canonical validator-set snapshot, chain-bound checkpoint digest, weighted certificate verifier, one-epoch monotonic transition, and tests.
2. **Consensus commitments**: add and validate the next-validator-set commitment in beacon metadata on L0 and L1; add compact beacon/header proof reconstruction for transaction/event inclusion.
3. **Persistent light clients**: store per-source-chain light-client state in consensus state, apply transitions atomically with confirmation, and restore on reorg.
4. **L1 -> L0 anchor integration**: produce and verify finality/inclusion proofs in `AnchorService` and `L0AnchorHandler`; retire anchor signer quorum authority for enabled chains.
5. **L0 -> L1 issuance integration**: produce and verify L0 proofs in peg-in issuance; retire fixed issuance-key authority for enabled chains.
6. **Anchor watcher integration**: verify L0 finality/inclusion before adopting/unconfirming anchors; remove `bridge.trustedL0Source` dependency.
7. **Rollout**: fresh genesis with light-client bootstrap checkpoints and validator-set hashes, coordinated image rollout, then remove trusted endpoint fallback.

## Verification

- Unit tests for certificate threshold, signature domain binding, duplicate/unauthorized signers, checkpoint linkage, epoch monotonicity, validator-set rotation, and snapshot canonicalization.
- Targeted bridge/L0/L1 tests for proof generation and verification.
- Full `mvn -B verify`, contract profile, `helper/check-layer-deps.sh`.

## Status

2026-12-24: Phases 1-6 are implemented behind
`NetworkParameters.isBridgeLightClientEnabled()`:

- Consensus boundary commitments (`RewardInfo.validatorSetHash`, validated by
  `ServiceBaseCheck`) and validator sidecar signatures over
  `BridgeCheckpointDigest`; certificate construction in `BridgeProofService`.
- Persistent per-source-chain light-client state and reorg journals in
  `pos_state` (`BridgeLightClientStore`, keyed by source chain and confirming
  block, with multi-transition rollback).
- Self-contained L0 lock proofs (`BridgeProofBundle`, `BridgeBlockProof`) and
  L0 endpoints `getBridgeState`, `getBridgeProof`, `getBridgeBootstrapState`.
- L1 issuance validation/settlement (`L1CrosstangleHandler`) and anchor
  validation/settlement (`AnchorService`, `L0AnchorHandler`) verify transition
  chains and inclusion proofs without issuance/anchor signer authority when
  enabled. `AnchorWatcherService` verifies L0 finalized inclusion before
  adoption; untrusted unconfirmed claims no longer rewrite locally adopted
  state in light-client mode.
- Validator weights use the shared `StakeWeights.effectiveBalance` cap so
  consensus finality and bridge snapshots weight validators identically.

**Rollout (Phase 7):** production chains must use a fresh genesis and configure
`BRIDGE_BOOTSTRAP_STATES` (or `-Dbridge.bootstrapStates`) identically on every
node: on L0, one `chainId=L1-spec` entry per source L1 chain; on L1,
`L0=<L0-spec>`. Each spec is `0:<genesisHashHex>:<validatorSetHex>` from the
source chain's `getBridgeBootstrapState` endpoint (or derived by
`BridgeProofService.buildBootstrapSpec`). The production scripts forward the
variable when set. Until deployment supplies it, bridge validation fails
closed. Old chains with `bridgeLightClientEnabled=false` keep the legacy path;
production parameters enable light client from a fresh genesis.
