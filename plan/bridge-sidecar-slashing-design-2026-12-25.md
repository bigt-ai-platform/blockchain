# Bridge sidecar slashing design (F5, 2026-12-25)

Status: **design for review**. No consensus rule is changed by this document
alone. Implementation follows the same fresh-genesis, same-image rollout as the
other Phase 2 rules (see `plan/decentralized-l0-l1-bridge.md`).

## Problem

A bridge checkpoint certificate is a set of ML-DSA signatures over

```
BridgeCheckpointDigest.signingDigest(chainId, previousEpoch, previousCheckpoint,
        epoch, checkpoint, nextValidatorSetHash, confirmedBlocksRoot)
```

collected from each validator's `AttestationData.bridgeCheckpointSignature`
sidecar. The sidecar is bound to the attestation message hash, but certificate
verification only keeps the index-addressed sidecar signatures. A light client
(or another chain) can therefore see two valid, conflicting certificates signed
by the same key while the source chain's slashing rules only compare
`AttestationData` pairs. In particular:

- a validator can sign sidecars for two conflicting target checkpoints at the
  same epoch (or different roots/validator-set commitments) whose matching full
  attestations are never gossiped, so `SlashingService` never sees a pair;
- a validator can sign a sidecar contradicting an already-finalized checkpoint
  and no attestation-level comparison catches a single signature;
- certificate-only observers (L0/L1 light clients) can present the conflict as
  evidence without the original attestation records.

The existing double-vote rule remains necessary, but it is not sufficient for
bridge signing.

## What must be slashable

Let a **bridge signing record** be the full preimage plus signature:

- `chainId` (source chain being checkpointed)
- `previousEpoch`, `previousCheckpoint`
- `epoch`, `checkpoint`
- `nextValidatorSetHash`
- `confirmedBlocksRoot`
- `signerPubkey`
- `signature` (ML-DSA over the canonical digest of the fields above)

Two predicates, both pure functions of the records and branch facts:

1. **Conflicting bridge digests.** Two records signed by the same
   `signerPubkey` on the same `chainId` where the recomputed digests are
   byte-wise different and `epoch` is the same, and at least one of
   `checkpoint`, `confirmedBlocksRoot` or `nextValidatorSetHash` (the TARGET
   commitment) differs. Equivalently: a validator may sign at most ONE target
   commitment per target epoch on a chain. Source-only differences
   (`previousEpoch`, `previousCheckpoint`) are NOT a conflict (see "Not
   slashable" below). Different `chainId` (L0 vs an L1) is never a conflict,
   because the digest is chain-bound and a validator key may legitimately
   validate two chains.
2. **Self-contradiction with a finalized checkpoint.** One record whose
   `epoch` is at or below the branch's finalized checkpoint epoch, evaluated at
   the SLASHING block's own chain position (its chain/reward parent, never the
   later confirming beacon), is slashable when it names the canonical finalized
   boundary at that epoch but commits a different `confirmedBlocksRoot` or
   `validatorSetHash` (a chain fact derived from branch facts, never from a
   local `confirmed` flag). A single record naming a DIFFERENT checkpoint at a
   finalized epoch is NOT slashable: that is an honest losing-fork vote signed
   before the epoch finalized. Two conflicting signed records are predicate 1.

Not slashable:

- re-signing the identical digest (byte-identical preimage/signature or a
  deterministic re-signature over the same digest) — evidence requires two
  distinct digests or a canonical contradiction;
- a malformed, unverifiable or wrong-key signature (it is not evidence of
  validator misbehaviour, only of a bad relay);
- two different `chainId`s;
- an honest source-checkpoint regression after a reorg for the same target
  epoch when the target checkpoint and root are unchanged. The signing guard
  (below) prevents this in normal operation; only a differing target commitment
  at the same target epoch is slashable. (F3, 2026-12-26 review: the predicate
  now compares ONLY the target fields, so this holds even for a validator
  restored from a snapshot or moved to an HA peer without its local guard row.)
- a structurally inconsistent record that does not advance its epoch
  (`previousEpoch >= epoch`); it is rejected as evidence.

## Evidence format

Extend the existing `SlashingProof` transaction JSON (no new block type, no
schema change) with a third evidence shape:

```json
{
  "bridgeSigning1": {
    "chainId": "...",
    "previousEpoch": 0,
    "previousCheckpoint": "<hex>",
    "epoch": 1,
    "checkpoint": "<hex>",
    "validatorSetHash": "<hex>",
    "confirmedBlocksRoot": "<hex>",
    "signerPubkey": "<hex>",
    "signature": "<hex>"
  },
  "bridgeSigning2": {
    "...": "same fields, second record"
  }
}
```

For predicate 2 the transaction carries `"bridgeSigning1"` (any
`"finalizedEpoch"` field is ignored: the verifier derives the finalized anchor
from the SLASHING block's own chain ancestry, so admission, sweep, confirmation
and application reach the same verdict). The source chain is the chain the
slashing block is on; evidence naming another `chainId` is rejected. Proofs are
capped by the existing per-transaction byte ceiling and sidecar signature length
bound.

The verifier recomputes the digest from the fields (never trusts a digest
field in the JSON), checks `PQScriptUtils.verifyPQ(signer, signature, digest)`
for every supplied record, then evaluates predicate 1 or 2 using branch facts.

## Consensus and lifecycle integration

The change is an additional deterministic `SlashingProof` arm, implemented in
the same places that already validate slashable attestation pairs:

- `SlashingService`: add `isSlashableBridgeSidecar(record1, record2, store, params)`
  and `contradictsFinalizedCheckpoint(record, chainFinalityAnchor, store, params)`,
  with the anchor derived from the SLASHING block's own chain position.
- `StakeService` / `ServiceBaseCheck`: parse the new fields, resolve the signer
  key from the evidence, require it to have been in the active validator set at
  the record's target `epoch` (a chain fact, using the shared capped active
  set), and route it through the existing slash-outcome recording path
  (`recordSlashOutcome`, `applyRecordedSlashOutcome`) so confirmation/reorg
  behaviour is identical to an attestation double vote.
- Apply the existing validator penalty and whistleblower split; do not add a
  new withdrawal delay.
- Evidence replay is prevented by the existing `evidenceHash` consumption
  marker. Evidence for an already-slashed generation is a deterministic no-op
  (recorded outcome), matching the current double-vote path.
- Honest signing guard: `ValidatorDutyService.signBridgeCheckpoint` records the
  signed digest per `(chainId, targetEpoch)` and refuses to sign a second,
  different digest for the same target epoch (the same guard pattern already
  used for attestations). This makes predicate 1 safe without false positives
  on an honest validator running through a reorg.

Decision to confirm at review: whether predicate 2 needs a source-chain
`finalizedEpoch` proof in the evidence or can rely on the slashing block's
own branch position. This design uses the branch position of the slash block
(deterministic and already available to confirmation), so a validator cannot
manufacture a lower finalized epoch to frame an honest signer.

## Tests to add when approved

1. Two valid conflicting sidecar records for the same key and target epoch are
   slashable; the same evidence twice is rejected/consumed once.
2. Re-signing the identical digest, or identical fields with a fresh signature,
   is NOT slashable.
3. Different `chainId` records for the same key are NOT slashable.
4. One valid record contradicting the canonical finalized checkpoint is
   slashable; a record matching the finalized checkpoint is not.
5. A malformed/unverifiable signature is rejected as evidence, never treated as
   a slashable offence.
6. A block carrying the new evidence is accepted on the source chain and the
   signer is removed from the active set from the next epoch; a reorg restores
   the validator and the evidence can be re-submitted.

## Rollout

Predicate 1 and 2 change consensus acceptance of slashing blocks. They ship in
the same fresh genesis and identical image as the other 2026-12-25 Phase 2
rules. Existing chains keep the legacy path until re-cut; production is not
affected by this design alone.
