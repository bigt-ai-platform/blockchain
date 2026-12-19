# RANDAO mandatory proposer reveal — design (2026-12-09)

**Status: implemented by the approved 2026-12-23 review rule changes. Still
requires a coordinated image and a fresh L0/ORDER genesis before the cut.**

This addresses review item **H8**: the election seed can be steered by a proposer
choosing which attestations (and therefore which reveals) to include.

## 1. Problem

The current election seed is derived from the reward ancestry's commit–reveal
set (`RandaoService.commitRevealSeedAtBoundary`). A commitment for epoch `E` is
carried by attestations whose target epoch is `E - 1`; the matching reveal is
carried by attestations whose target epoch is `E`. One attestation is selected
per validator (latest slot, byte tie-break), the set is sorted, and every field
is framed and mixed.

A proposer builds the beacon's embedded attestation list. By choosing **which**
eligible votes to include, the proposer can choose which reveals enter the set
for that boundary. The commitment set is fixed before `E`, so withholding cannot
remove a commitment, but it can remove a reveal and shift the mixed value. Over
several slots a determined proposer can bias the next proposer election.

This is a grinding/steering surface, not a correctness bug: every node derives
the same seed from the same included set. The fix must make the proposer's own
entropy mandatory and independent of its inclusion choices.

## 2. Goal

Every beacon contributes exactly one mandatory proposer reveal to the next
epoch's seed, whether or not any attestation is included, and a missing/invalid
reveal is a consensus failure (or a deterministic, slashable omission), not a
silent seed change.

## 3. Proposed mechanism

### 3.1 Proposer commitment at registration

Each validator publishes a RANDAO commitment `C_i = H(r_i)` when it stakes /
activates. The commitment is part of the on-chain stake record, so the chain
knows it before the validator can propose.

### 3.2 Mandatory per-beacon reveal

For a beacon at slot `s`, the elected proposer includes `r_i` (or a
per-slot derived reveal `r_{i,s} = H(r_i || s)`) in the signed `SlotData`:

- `proposerReveal` (new field), covered by `BeaconCommitment` and the proposer
  signature.
- Validation: the elected proposer's `r_i` must satisfy
  `H(r_i) == C_i` (or the agreed per-slot derivation), and must not have been
  used before (replay guard by `(pubkey, slot)` or a monotone counter).

### 3.3 Seed construction

For the boundary, mix in **one reveal per beacon on the ancestry**, independent
of attestation inclusion:

```
seed = H( domain || boundaryHash
          || for each beacon b on the ancestry at/below the boundary:
                 pubkey(b) || reveal(b) )
```

Attestation-carried commit–reveal can remain as additional entropy, but the
proposer reveal is the part that cannot be withheld by choosing an inclusion
set. Ordering is by chain position, then pubkey, so the fold is deterministic.
The reveal set is a function of the chain, not of any proposer's candidate pool.

### 3.4 Missing / invalid reveal

Two options, to be decided:

- **Strict:** a beacon without a valid, fresh proposer reveal is invalid. No
  proposer can skip its contribution. Risk: a single proposer bug stalls the
  slot; mitigated by the existing slot-skip/next-proposer rules.
- **Deterministic omission + slash:** the beacon is accepted, the seed uses a
  fixed `H(domain || pubkey || slot || "missing")` placeholder, and the
  proposer is slashable for withholding. This preserves liveness but needs a
  slashing proof and a reward/penalty path.

Recommendation: **strict** at genesis, because a fresh chain has no legacy
proposers and strictness gives the strongest guarantee. Revisit if liveness
evidence requires the omission path.

## 4. Wire and state changes

- `SlotData`: add `proposerReveal`; include it in `BeaconCommitment` and the
  signed payload. Bump the codec/format version.
- `StakeRecord` / stake registration: add the RANDAO commitment; validate it at
  STAKE/activation and reject a key with an existing incompatible commitment.
- Seed derivation: replace/extend `RandaoService` to fold per-beacon reveals.
- Slashing (if the omission option is chosen): add a missing-reveal proof type
  and a penalty path; reuse the existing SLASHING container machinery.
- Fork choice / finality: the seed change is genesis-wide; no activation epoch
  (the chain is re-cut from genesis).

## 5. Determinism and replay

- The reveal set is a pure function of the chain prefix; every node derives the
  same seed for the same ancestry.
- Replays do not need the old seed path (fresh genesis).
- A reorg removes the beacons whose reveals were reverted; the seed returns to
  the surviving prefix. Tests must cover a two-branch case.
- The RANDAO cache (if retained) must be keyed by the boundary AND the reveal
  set, exactly like the justification cache.

## 6. Test plan

- **Unit:** commitment/reveal derivation; wrong reveal rejected; replayed reveal
  rejected; strict missing-reveal rejected; seed is order-independent.
- **Two-store PostgreSQL:** two branches with different reveal sets derive
  different seeds; two stores with the same branch derive identical seeds and
  identical proposer entries.
- **Proposer adversary:** a proposer that tries to steer by including/omitting
  attestations produces the same seed as one that does not, given the same
  mandatory reveal.
- **Mesh:** 5-node `run-tests.sh` at the baseline; fault and seed-outage drills
  still resume finality; a "withholding proposer" drill where one proposer
  omits its reveal behaves as the chosen policy specifies.
- **Genesis:** fresh L0/ORDER genesis; all nodes one image.

## 7. Open questions

1. Strict vs deterministic-omission (section 3.4).
2. Per-slot derivation (`H(r_i || s)`) vs one reveal per validator per epoch;
   the former prevents cross-slot reuse, the latter is simpler.
3. Whether attestation commit–reveal stays as extra entropy or is removed to
   keep one seed source.
4. Stake-record migration: the commitment is genesis-time, so a fresh genesis
   avoids a live migration.
5. Interaction with H7 (deriving membership for unadopted branches): the reveal
   set must be derivable from the branch's own beacons, like membership.

## 8. Release

This is a protocol change. It ships only with the coordinated image and a fresh
L0/ORDER genesis, and is gated on the mesh tests in section 6. It is **not**
part of the 2026-12-09 implementation pass.

## 9. Implementation (2026-12-23 review)

- **Commitment and reveal:** each validator has a deterministic proposer root
  `r_i = H("randao-proposer-secret" || validatorSeedMaterial || pubkey)` and
  publishes `C_i = H("randao-proposer-commit" || r_i || pubkey)` in its STAKE
  payload/`StakeRecord`. The commitment is persisted on the stake row and a
  later STAKE cannot replace it (the verifier enforces the same rule as apply).
- **Every beacon:** `SlotData` carries `proposerReveal` (32 bytes), covered by
  `BeaconCommitment` and the signed SlotData transaction; compact codec v4.
  `SlotService` emits it for every proposal. A committed validator reveals
  `r_i`; an uncommitted genesis seed reveals the deterministic
  `H("randao-proposer-bootstrap" || pubkey || slot)`. Missing or arbitrary
  reveals are invalid (strict option, section 3.4).
- **Seed fold:** the boundary seed mixes one contribution per beacon in the
  fixed chain-position window `[B*S, (B+1)*S)` ordered by chainlength, using
  the structural SlotData reveal extractor so derivation never depends on a
  node-local attester-pubkey index. Attestation commit-reveal remains as
  additional entropy. All beacons in the window contribute whether or not any
  attestation is included.
- **Reorg:** a reverted seed-replacement STAKE clears the commitment column;
  otherwise a node that saw the losing branch would validate reveals
  differently from a fresh node.
- **Regression:** `RandaoProposerRevealTest`, the existing `Randao*` suites,
  `ElectionSeedIndependentIT` and `ProductionParamsConsensusIT`.
- **Fresh genesis:** required. This changes the beacon identity, SlotData wire
  format and election seed; no activation height or legacy fallback exists.
