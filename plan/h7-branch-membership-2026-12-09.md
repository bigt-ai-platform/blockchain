# H7 — branch-derived membership and attester keys (design)

**Status: design only. No code. `[rule]`; requires the coordinated image and a
fresh L0/ORDER genesis.**

This addresses review item **H7**: a node that never adopted a branch still
judges that branch's beacons using its LOCAL membership/attester tables, so it
permanently rejects a heavier branch it did not see first.

## 1. Problem

Membership and attester identity are read from node-local tables:

- `ValidatorPubkeyIndex` (pubkey → attester key material),
- `stakeconf` (stake confirmation ledger),
- the local `stake_deposits` / `stake_bonds` rows.

For a branch this node never confirmed, those tables may not contain the
branch's validators at all (or contain a different key for a re-staked one). The
beacon's proposer/attester then fails membership or signature checks on this
node only. The node rejects the branch even when it is heavier, so it cannot
converge.

`getActiveStakeDepositsOnAncestry` already adds ledger-derived candidates
(R1), but only for pubkeys the ledger names; it does not derive the **attester
key material** for a branch's validators, and `verifyEmbeddedAttestations` /
`validatorsForEpoch` still consult the local index.

## 2. Goal

For any beacon, membership and attester keys must be a pure function of that
beacon's own ancestry:

- the set of validators active at the relevant epoch, and
- each validator's attester key material (the key that signs attestations),

derived from the branch's STAKE blocks and their embedded identity, never from
this node's local index. A STAKE block that cannot be decoded is a **missing
dependency** (defer), not an invalid vote.

## 3. Design

### 3.1 Branch-scoped stake index

Add a read API on the store:

```
List<BranchValidator> validatorsOnAncestry(long epoch, Sha256Hash anchor)
```

where `BranchValidator` carries `pubkey`, `attesterKey`, `amount`,
`activatedEpoch`, and the originating STAKE block hash. The implementation:

1. Walk the anchor's reward ancestry (bounded by the existing
   `MAX_ANCESTRY_WALK`), collecting confirmed STAKE blocks at/below the epoch
   boundary (`activeSetPositionBound`).
2. Decode each STAKE deposit's pubkey, withdrawal credentials, and attester key
   (see 3.2). Deduplicate by pubkey; earliest bond wins identity, latest
   activation applies.
3. Apply slashed/exited-at-position and leak deltas exactly as the current
   ancestry reader does.
4. Cache per `(store, anchor, epoch)` in a bounded exact-key map, like the
   justification cache.

The existing `getActiveStakeDepositsOnAncestry` becomes a thin wrapper that
returns the pubkey/amount view; the attester key is added alongside for
verification.

### 3.2 Attester key derivation

The STAKE deposit must carry (or commit to) the attester key. If the current
STAKE payload only carries the pubkey and credentials, extend it with the
attester key (or a commitment to it) and validate at STAKE acceptance. A key
that cannot be derived from the branch's STAKE block is a missing dependency:
defer the beacon, do not reject it.

`ValidatorPubkeyIndex` is then a **cache/index**, not the source of truth:
`verifyEmbeddedAttestations` and `validatorsForEpoch` take the branch-derived
key when available and fall back to the index only for legacy/genesis rows that
have no STAKE block.

### 3.3 Where it plugs in

- `ServiceBaseCheck.validatorsForEpoch` / `verifyEmbeddedAttestations`: use the
  branch-derived attester key for membership and signature verification.
- `SlotService.selectionValidators`: use the same set for election, so proposer
  and verifier agree on a branch the node never confirmed.
- `ServiceBaseCheck.bootstrapProposerOk` / genesis seeds: unchanged; a genesis
  seed has no STAKE block and remains a genesis fact.
- `GhostService.branchStake`: already chain-derived; switch to the same API so
  fork choice and validation share one reader.

### 3.4 Failure semantics

- STAKE block present but undecodable → `TransientCheckException` (defer).
- STAKE block absent from the store → missing dependency (defer/request).
- Validator not on the branch at that epoch → not a member (verdict), as today.
- Attester key present but does not match the signature → invalid vote
  (verdict), because the branch itself names the key.

## 4. Determinism and replay

- The set is a function of the anchor's ancestry; two nodes with the same
  branch derive the same membership and keys.
- A reorg removes the reverted STAKE blocks; the set follows the surviving
  prefix.
- The cache is exact-key and bounded; a store/reorg change invalidates by key,
  never by eviction of a different anchor.
- Genesis seeds remain a genesis fact; no live migration (fresh genesis).

## 5. Test plan

- **Unit:** a branch's STAKE block yields its attester key; a missing/undecodable
  key defers; a wrong key is rejected.
- **Two-store PostgreSQL:** node A confirms branch X then reorgs to Y; node B
  only ever sees Y. Both must derive the same membership/keys for Y's beacons
  and accept them.
- **Non-adopted branch:** a node that never confirmed branch Y can validate Y's
  beacons (the H7 acceptance).
- **Re-stake generation:** a key that re-staked on Y (if allowed) is resolved to
  the branch's bond generation.
- **Mesh:** 5-node suite at baseline; a drill where one node is held on the
  minority branch and must still validate the majority branch's beacons.

## 6. Open questions

1. Does the STAKE payload already commit to the attester key, or does the wire
   format need a new field? (Determines whether this is a wire change.)
2. Should `ValidatorPubkeyIndex` be removed for branch-derived validators, or
   kept as a read-through cache?
3. Interaction with H6 (retired keys) and H8 (proposer reveal): the branch
   validator record should carry the reveal commitment too.
4. Bounded-walk behavior for a very long unadopted branch: defer at the bound,
   or derive from the checkpoint snapshot?

## 7. Release

`[rule]`. Ships only with the coordinated image and a fresh L0/ORDER genesis,
and is gated on the two-store and mesh tests above. Not part of the 2026-12-09
pass.
