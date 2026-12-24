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

### Review fixes (2026-12-24)

- **C1 finality:** a certificate is a real source-to-target supermajority
  link. A checkpoint E is only treated as final when the proof carries a
  further link out of E (`BridgeLightClientStore.verifyFinalizedChain`); a
  justified-only checkpoint is rejected by L1 mint and L0 anchor validation.
- **C2 liveness:** links may skip epochs, and each link that reaches 2/3 is
  persisted in `bridge_certificate` before the vote log is pruned
  (`BridgeProofService.captureLinkCertificates`, called by the anchor
  scheduler).
- **C3 size:** signers are encoded by validator-set index, an unchanged
  validator set is omitted, and the chain is capped at
  `MAX_CERTIFICATE_CHAIN_BYTES`. Longer gaps are posted as intermediate
  anchors (state updates) before the final anchor.
- **C4 burns:** anchor burn collection scans confirmed blocks by burn identity
  and excludes only burns already committed by an anchor, never by the height
  of the latest anchor.
- **C5 determinism:** L0 anchor/vault validation replays the branch's own
  confirmed anchors (`BridgeLightClientStore.branchStates`) instead of reading
  mutable local light-client rows; failed reads defer and deterministic rule
  failures are `BlockInvalidException`.
- **H1 sidecar:** the bridge checkpoint signature is bounded, covered by the
  vote signature, and verified in vote processing.
- **H2 root:** the checkpoint confirmed-block root is derived from the
  boundary beacon's reward ancestry, not local `confirmed` flags.
- **H3 bootstrap:** bootstrap states are part of the P2P consensus handshake
  digest (`bridge-bootstrap` group), not the genesis hash.
- **M1 rollback:** an out-of-order rollback leaves a later active state
  intact.
- **H4 remaining trust point:** vault releases still spend a genesis-fixed
  2-of-3 P2SH vault script, so those vault keys remain a custody trust point
  even though bridge authority itself no longer depends on a fixed operator
  set. Removing them requires a separate keyless vault design.

### Review fixes (2026-12-24, second pass)

- **H1 codec regression:** `AttestationData.getMessageHash` binds the bridge
  sidecar signature, and `SlotDataCodec` now carries it through every compact
  path (`encodeCompact`, `decodeCompact`, `proposerReveal`,
  `canonicalizeWithZeroProposerSignature`; format version 5).
  `SlashingService` persists/restores it too. Tests:
  `SlotDataCodecTest#bridgeCheckpointSidecarSignatureSurvivesCompactEncoding`
  and `BeaconBridgeSidecarVoteValidationTest`.
- **C1 finality link:** a checkpoint E is final only through the consecutive
  link E -> E + 1, matching `CasperService.isEpochFinalized`. Both
  `BridgeLightClientStore.verifyFinalizedFrom` and
  `BridgeProofService.findFinalityLink` enforce it;
  `BridgeLightClientStoreTest#skippedLinkIsNotAProofOfFinality` is the negative
  test.
- **C5 branch replay:** branch anchors/mints are replayed in checkpoint-epoch
  order and a transition is skipped only after its verified target does not
  advance the latest state (the old `checkpointEpoch <= latest` filter dropped
  the normal E -> E + 1 continuation). Tests:
  `threeConsecutiveAnchorsReplayInEpochOrder` and
  `threeConsecutiveMintProofsReplayRegardlessOfProofOrder`.
- **L0 confirmation order:** `L0AnchorHandler.applyLightClientState` treats an
  older or already-applied verified target as a no-op, so two valid anchors in
  one beacon confirm in either order (`L0AnchorHandlerLightClientOrderTest`).
- **C2 idle gaps:** `BridgeProofService.buildFurthestCertificateChain` searches
  from the trusted epoch for the furthest finalizable checkpoint within the
  byte budget. It is used by L1 -> L0 anchors, the L0 `getBridgeProof`
  endpoint (which also accounts for the lock block and the full 1 MiB issuance
  transaction), and the new standalone L1 light-client update
  (`BridgeLightClientUpdate`, `getBridgeUpdate`, `postLightClientUpdate` called
  by `PegInWatcherService`, validated/applied/replayed by
  `L1CrosstangleHandler` and `BridgeLightClientStore`).
- **C2 capture:** `AnchorPostService` captures link certificates on every
  light-client chain regardless of `anchor.active`, and capture failures are
  logged.
- **C3 burn/mint size:** anchor burns are batched by `LayerAnchor.MAX_BURNS`
  and the final serialized anchor transaction size; the issuance path checks
  the full serialized mint transaction against `MAX_TX_BYTES` and the proof
  builder reserves space for the lock block and proofs.
- **M1 rollback:** journals carry an active flag; `rollback` rebuilds the
  current state and trusted history from the journals still applied, so an
  out-of-order rollback of both anchors returns to the bootstrap state.

### Deployed drill (2026-12-24, third pass)

The opt-in `RemoteBridgeDrillIT` round trip ran on the local two-node harness
with both chains on the light-client path (lock on L0, mint on L1, burn on L1,
anchor to L0, release on L0). It found and fixed:

- **binary endpoints:** `getBridgeState` / `getBridgeProof` / `getBridgeUpdate`
  answer with the `{"dataHex": ...}` envelope; `BridgeHttp.postBinary` decodes
  it with per-endpoint failover (no proof or light-client update verified
  before this).
- **standalone update fee:** a data-only `BridgeLightClientUpdate` block has no
  input to pay a fee from; `ServiceBaseCheck.isSoleBridgeUpdateMessage` exempts
  it like a sole `LayerAnchor`.
- **native-token burn:** `BridgeBurnInfo` required a 64-char token id, which
  rejected burning the wrapped native `bc` token (1-byte id).
- **ORDER funding window:** `SettlementReferences.AncestryIndex` walks only
  `CHAINLENGTH_CUTOFF` (40) beacons, so a block spending an output confirmed
  earlier was deferred forever and never referenced. The index now records the
  window floor and accepts a canonical reward position strictly below it.
- **harness:** `remote.sh` passes the fresh-chain duty-migration floor
  (`pos.duty.migrateLegacy*`) so the genesis validator signs its first vote and
  finality advances.

Details and timings: `plan/verification/2026-12-24-bridge-review/README.md`.

**Rollout (Phase 7):** production chains must use a fresh genesis and configure
`BRIDGE_BOOTSTRAP_STATES` (or `-Dbridge.bootstrapStates`) identically on every
node: on L0, one `chainId=L1-spec` entry per source L1 chain; on L1,
`L0=<L0-spec>`. Each spec is `0:<genesisHashHex>:<validatorSetHex>` from the
source chain's `getBridgeBootstrapState` endpoint (or derived by
`BridgeProofService.buildBootstrapSpec`). The production scripts forward the
variable when set. Until deployment supplies it, bridge validation fails
closed. Old chains with `bridgeLightClientEnabled=false` keep the legacy path;
production parameters enable light client from a fresh genesis.
