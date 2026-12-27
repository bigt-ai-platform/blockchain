# Bridge Full-Set Commitment and Committee Design

Companion to `plan/staking-economics-100b.md` section 6. Status: **core
primitives implemented in the tree; not activated.** The commitment cap is
1,024, `BridgeValidatorSetTree` provides the Merkle-sum full-set root and
weighted point sortition, and `BridgeCommitteeCertificate` verifies a bounded
point-sortition certificate against that root. Still pending: replacing the
bridge light-client/sidecar certificate wire format (the legacy full-list
path stays fail-closed at 64 signers), the proof-budget/`K` operator choice,
and any optional bridge double-sign slashing rule.

The 1,024-validator consensus set cannot keep the current
`BridgeValidatorSetCommitment.MAX_VALIDATORS = 64`; that constant is the
consensus active-validator cap today (`StakeWeights.MAX_ACTIVE_VALIDATORS`).
The 64 cap exists because a bridge certificate is a list of individual
ML-DSA-87 signatures (4,627 bytes each) plus public keys, and 43 of 64
signatures is about the 380 KiB bridge proof budget. This note decouples the
consensus set from the bridge signer committee while keeping the certificate
bounded.

## 1. Why the naive options fail

- **Keep the 64-validator bridge set as a FIFO/top-64 subset of 1,024.**
  Bridge security would be the stake of 64 chosen validators or a cheap
  top-64/earliest-64 capture, not the 20B–30B consensus stake; an attacker
  could control the bridge for a small fraction of the cost of controlling
  consensus. Rejected.
- **Certify all 1,024 validators with individual signatures.** A 2/3 quorum
  is about 683 signatures. Each certificate entry needs the ML-DSA public key
  (2,592 B), signature (4,627 B) and membership proof; roughly 7.5–8 KiB per
  signer, so the certificate is about 5–6 MB per checkpoint. That is far over
  the 380 KiB budget and expensive for light clients, relays and L1 anchor
  blocks. Rejected for v1 (a future recursive/aggregate PQ proof could make it
  viable).
- **`MAX_VALIDATORS` raised without changing the certificate.** Only changes
  which 64 entries are encoded; it does not make 2/3 of 1,024 fit. Rejected.

## 2. Recommended model: full-set root + stake-weighted point sortition

The checkpoint commits to the **full** active set as a 32-byte root, and a
light client-verifiable sortition chooses a small set of signing points from
that root. The light client never needs the full 1,024-entry list.

### 2.1 Set commitment (Merkle-sum tree)

Build a deterministic **Merkle-sum tree** over the active set sorted by
public-key bytes:

- Each leaf commits to `(validatorPubkey, effectiveWeight)`; internal nodes
  commit to `(leftRoot, rightRoot, sumWeights)`.
- The root `validatorSetRoot` commits to the ordered leaves and the total
  effective stake `E` (the root's sum). `E` is also carried in the checkpoint
  header.
- A leaf proof yields the leaf weight and the sum of all preceding leaves,
  so a verifier can compute the validator's cumulative interval
  `[prefix, prefix + weight)` in `[0, E)`. No full list is required.
- The root is derived by the same shared active-set derivation as consensus
  (the seat set, not a separate list). A checkpoint with a different root
  cannot be certified by honest signers.

### 2.2 Point selection

From a public, unpredictable **sortition seed** for the checkpoint epoch
(derived from the finalized L0 checkpoint/election seed; never wall time and
never local state):

```text
for j = 1..K:
    p_j = int(SHA256(seed || j)) mod E       # integer in [0, E)
    selected(j) = the unique validators whose cumulative interval contains p_j
```

Every validator's chance of covering a random point is proportional to its
effective weight; points are sampled with replacement, so one validator can
cover several points. The light client can recompute all `K` points from the
seed and `E` without knowing the full set. It only needs, for each claimed
point, a signer's Merkle leaf proof and the interval containment check.

### 2.3 Support and signature certificate

For each checkpoint, signers provide:

```text
header:
  chain ids, checkpoint epoch/hash, source/target roots
  validatorSetRoot, totalEffectiveStake E, sortitionSeed, K, quorumRule
entries (one per signing validator):
  pubkey, Merkle-sum leaf proof, covered point indices [j...],
  ML-DSA-87 signature over
    domain || header || point indices
```

Quorum: the union of covered points must contain at least
`q = floor(2*K/3) + 1` distinct points, and every entry's interval must
contain every point index it claims. A point covered by two entries is
counted once; an invalid entry invalidates the certificate. A validator
covering several points signs their list once, so certificate entries are
bounded by `q` distinct signers, not by `K` signatures duplicated.

The certificate must verify against the committed `validatorSetRoot`, `E`,
`seed` and the `header`. The seed is bound to the checkpoint epoch so a
certificate cannot be replayed at another epoch.

### 2.4 Size and security

Certificate entry size is roughly 2,592 (pubkey) + 4,627 (ML-DSA signature)
+ 384 (about 12 SHA-256 path nodes) + framing, about **7.6 KiB/signer**.
At most `q` entries, so:

| K points | quorum q | cert KiB | P(capture / checkpoint) at 25% | 30% | 33.3% | 40% | P at 33.3% / year | P at 40% / year |
|---|---|---|---|---|---|---|---|---|
| 64 | 43 | 320 | 1.50e-12 | 9.43e-10 | 3.28e-08 | 1.01e-05 | 1.08e-02 | 3.32 |
| 80 | 54 | 402 | 1.58e-15 | 5.24e-12 | 4.55e-10 | 6.15e-07 | 1.49e-04 | 2.02e-01 |
| 96 | 65 | 484 | 1.70e-18 | 2.97e-14 | 6.42e-12 | 3.81e-08 | 2.11e-06 | 1.25e-02 |
| 128 | 86 | 641 | 1.27e-23 | 4.79e-18 | 5.55e-15 | 4.78e-10 | 1.82e-09 | 1.57e-04 |
| 192 | 129 | 961 | 1.25e-34 | 2.80e-26 | 1.08e-21 | 2.59e-14 | 3.55e-16 | 8.50e-09 |

Probabilities are Binomial(`K`, adversarial stake share) per checkpoint,
assuming stake-weighted points with replacement; without-replacement
(hypergeometric) is slightly lower. `K = 64` is only about 1%/year at a 1/3
adversary and is unusable against a 40% adversary (over three forged
checkpoints per year); 320 KiB also sits at the current budget. The 380 KiB
budget therefore cannot fund a safe sampled bridge at 1,024 consensus
validators.

**Recommendation:** raise the bridge-certificate budget to at least **~650
KiB** and use **`K = 128`** (`q = 86`, ~641 KiB): about 1.8e-9 forged
checkpoints/year at a 1/3 adversary and 1.6e-4/year at a 40% adversary. For a
harder 40% target, budget **~1 MiB** with **`K = 192`** (`q = 129`, ~961 KiB),
about 8.5e-9/year at 40%. These sizes still fit a 20 MB block; the cost is
relay/anchor bandwidth and light-client proof verification, not consensus
block capacity. Do not ship `K = 64` on the 380 KiB budget for a 1,024-seat
network.

Liveness: the quorum is 2/3 of sampled points, not a fixed count of online
validators. At an online honest share of 70%/75%/80%, the probability of a
certificate in a single checkpoint is about 79%/98%/99.98% for `K = 128`
(83%/99%/100% for `K = 192`). Retry at the next epoch/checkpoint handles the
tail; if a bridge release requires one-shot liveness at exactly the 2/3
threshold, bigger `K` or multiple attempts are needed. This is the same
liveness boundary as consensus strict finality (strictly more than 2/3), not
additional safety.

### 2.5 Why this is light-client verifiable

The light client needs only:

1. the committed 32-byte `validatorSetRoot` and total stake `E` (from the
   checkpoint or trusted bootstrap);
2. the sortition seed (from the same finalized chain state);
3. the certificate header + entries.

For each entry it verifies the Merkle-sum leaf proof, computes the interval,
checks every claimed point is inside it, verifies the ML-DSA signature over
the header + points, and sums distinct covered points to `q`. No full list
and no non-PQ crypto is added. The set root itself can be updated across
checkpoints only when the commitment is anchored by the previous checkpoint or
a trusted bootstrap; bootstrap already has a trusted-root path in the bridge
light client, and that path must carry the full-set root instead of the old
64-entry list.

## 3. Alternative options (if the budget cannot grow)

- **Dedicated bridge custodian set.** Keep a separate 64-validator bridge
  signer set (certificate fits 380 KiB), decoupled from the 1,024 consensus
  set. Each custodian must bond a large amount (for example 100M BIG each,
  6.4B total, 1/3 attack cost 2.13B BIG = 2.13% of supply) and be slashed for
  bridge misbehavior. This adds a second trust/economic system and does not
  scale consensus security to the bridge; use only with explicit operator
  approval and a dedicated bond/slashing design.
- **Raise the cert budget but keep full weighted signatures.** 2/3 of 1,024
  (or ~625 signers at a 32M cap and 30B staked) is about 4.7–5.5 MB per
  checkpoint; technically possible in a 20 MB block but expensive for every
  bridge release. Prefer the sortition certificate at 641 KiB / 961 KiB.
- **Aggregate/recursive PQ proofs.** Ideal long-term: prove 2/3 of the full
  set signed in a small recursive proof. No production-ready PQ aggregation
  exists in this tree today; keep as a research path, not a v1 dependency.

## 4. Integration and consensus touch points

- Replace the `BridgeValidatorSetCommitment` 64-entry list cap with the full
  set root/weight tree; keep a bounded on-chain/light-client encoding. The
  consensus active-set derivation and the bridge tree must be the same set
  at the same anchor (`BridgeLightClientCommitments.activeValidatorsForBoundary`,
  `BridgeBootstrapSupport`, `SlashingService`/`CasperService` sidecar reads).
- `StakeWeights.MAX_ACTIVE_VALIDATORS` becomes 1,024 independent of any
  bridge constant; do not reintroduce a bridge-size cap in stake selection.
- `BridgeProofService` certificate builder selects `K` points from the seed,
  asks signers for sidecars/signatures, and emits entries with leaf proofs.
  It must stop building when it has `q` distinct covered points; it must not
  include a point covered by an invalid entry. Prune/capture retention rules
  must account for the larger certificate size.
- Checkpoint seed: use the same chain-derived finalized seed as election;
  seed for epoch `E` must be known to the light client from the previous
  finalized checkpoint. No local randomness.
- Bridge bootstrap/recovery (`BridgeCheckpointBootstrapRecoveryTest` path)
  carries the full-set root and total stake; an idle light client that has
  lost the seed needs the existing trusted-checkpoint recovery, not a guess.
- Optional slashing: if a validator signs two conflicting bridge checkpoints
  at the same epoch, make it slashable evidence like consensus double votes.
  Today the sidecar signature is not itself a bond-slashable form; add it if
  bridge safety is to have the same economic penalty as consensus safety.
- Certificate verification must bound proof size and depth before parsing
  (`K` points, at most `q` entries, valid tree depth), and fail closed on
  malformed proofs.

## 5. Tests

1. **Tree/range proofs:** ordered leaf insertion, subtree weight sums,
   prefix interval extraction for first/middle/last leaves, total equals E,
   duplicate weights and tie ordering, tampered proof rejection.
2. **Sortition:** points from seed cover intervals; one point maps to exactly
   one validator; multiple points may map to one validator; signer coverage
   counting distinct points; no double counting; wrong-point rejection;
   seed/checkpoint binding.
3. **Certificate:** `q` covered points passes; `q-1` fails; overlapping
   entries count once; bad interval/signature/pubkey/proof fails; oversized
   or deep proof fails closed; certificate size stays under the configured
   budget at K=128/192 worst case.
4. **Set root:** bridge root equals the shared active-set tree for the
   boundary anchor; reorg restores the prior root; bootstrap carries root and
   E; a 64-entry legacy certificate is rejected on the new chain.
5. **Security/liveness arithmetic:** K/quorum/size table matches the model
   script; committee changes per seed; signature/seed replay across epochs
   rejected; bridge builder retries when fewer than `q` points are covered.
6. **Integration:** light client verifies an L0 anchor with a K=128
   certificate, then one epoch with a different seed/committee; a 64-entry
   fixture fails; a validator set change at the boundary updates the root and
   invalidates a stale certificate.

## 6. Open decisions

1. Bridge proof budget: ~650 KiB and `K = 128`, or ~1 MiB and `K = 192`.
2. If the budget must stay 380 KiB, choose a dedicated bonded bridge
   custodian set (explicit second security system) rather than a sampled
   64-point certificate.
3. Whether bridge-sidecar double signing becomes a slashable offence.
4. Certificate size/latency cost: one certificate per finality link vs a
   batched/multi-link certificate.
5. Long-term aggregate/recursive PQ proof research budget.
6. Whether the bridge may require a checkpoint already finalized by the full
   consensus set (which could relax committee size, at the cost of bridge
   latency).

This is a consensus-visible, fresh-genesis design. No bridge, stake or
production rule is changed by this document; operator approval and the
`AGENTS.md` fresh-genesis rules apply before any implementation.
