# L0 consensus review 2026-12-01 — Phase 5 design pass

Status: **H10, H11 and K9 implemented (with tests and local verification).**
This note covers the three items the review marked "design — Phase 5": H10
(bootstrap window), H11 (grindable election seed) and K9 (fork-choice weight vs
finality weight). All three were implemented with red-before-green tests. H11 is
now implemented as a real **commit–reveal RANDAO** carried in the signed
attestations (a fresh-genesis wire-format change); the earlier
finalized-attestation signature mix is removed.

Decisions already in force (do not re-litigate here):

- L0/ORDER are re-cut from genesis. Consensus changes are unconditional — no
  activation gate and no legacy path. Every node must run the same image.
- The inactivity leak stays disabled (`CasperService.INACTIVITY_LEAK_ENABLED =
  false`) until it reduces the bonded value itself. H3 is outside this pass.

---

## H10 — the bootstrap window reopens whenever finality lags

### Current behaviour

`ServiceBaseCheck.bootstrapWindow` is `!bootstrapWindowClosedOnAncestry(...)`.
The window closes only when ALL of these hold on the beacon's ancestry:

1. a non-empty validator snapshot exists at the slot's boundary
   (`getValidatorSnapshot(sourceEpoch, boundary, ...)`);
2. an ancestry-derived finalized epoch is known (`finalizedEpochNearChainEpoch`);
3. that epoch is within `BOOTSTRAP_FINALITY_LAG_EPOCHS = 4` of the chain epoch.

While the window is open, `bootstrapProposerOk` authenticates the beacon against
the ancestry's active set, or — when that set is empty — against the genesis
seed deposits. It checks **membership**, not slot election.

### Failure mode

Finality lag is not a property of the chain's history; it is a property of the
moment and of the local node's attestation view. An adversary (or an ordinary
stall) that keeps finality more than four epochs behind therefore **reopens** a
window that the chain had already left. In that window:

- any active-set key can propose, not only the slot's elected proposer;
- if the ancestry active set is empty (or the node has not caught up), any
  genesis seed can propose;
- honest nodes accept those beacons because bootstrap membership passes.

The attacker still cannot finalize without 2/3 stake, so this is primarily a
liveness/censorship and convergence-quality hazard, not a direct safety break.
It also makes the "strict election" boundary dependent on a peer-influenced
quantity, which is exactly what the 2026-11-30 N3/N4 work tried to remove.

### Design options

| Option | Shape | Cost / risk |
|---|---|---|
| A. Bound by history, not lag | Close the window permanently once the **ancestry** contains any finalized epoch (`finalizedEpochOnAncestry > 0`) and the boundary snapshot exists. | Small, chain-derived, matches N3. Relies on the ancestry walk; a cold node replaying the history closes at the same point as everyone else. |
| B. Genesis-only fallback | Remove the genesis-seed fallback once the ancestry's active set is non-empty; genesis seeds authenticate only before the first active-set beacon. | Needed regardless: the fallback is currently reachable again whenever the active set reads empty. |
| C. Defer instead of authenticate | If the boundary snapshot is missing after bootstrap, defer the beacon (missing chain fact) instead of falling back to membership. | Correct but needs a liveness path for a node that is genuinely behind; pair with the sync/replay work. |
| D. Keep the lag window | Only acceptable if the window is a pure function of finalized history AND cannot reopen after the first finality. | D is A+B; a lag-based reopening is rejected. |

### Recommended design

Adopt **A + B**, with **C** as the deferral rule for a missing snapshot:

1. **Never reopen.** Compute `everFinalized = finalizedEpochOnAncestry(anchor) >
   0` (the embedded-attestation walk, not the local `ckpt_`/`randao/fsep` and
   not the lag test). Once `everFinalized`, the bootstrap window is closed for
   that ancestry forever, even if the current tip's finality is far behind.
2. **Snapshot required.** After `everFinalized`, a beacon whose boundary
   snapshot is missing is deferred (the same "cannot decide yet" rule used by
   C2 in this review), not authenticated by membership.
3. **Genesis escape hatch.** The window is open only while the ancestry has no
   finalized epoch. In that region, the ancestry active set is used; the genesis
   seed fallback applies only when that set is empty (first beacons that confirm
   the STAKE deposits).
4. **Keep `finalizedSeedConvergedOnChain`** for the seed-derived election, but do
   not let it reopen the authentication window. It remains a separate
   "is the seed a chain fact yet" guard.

The two facts are deliberately separate:

- *authentication* (who may author a beacon) closes at the first finalized
  epoch on the ancestry;
- *election* (which member is the slot's proposer, seed-bound) closes when the
  boundary snapshot and the finalized seed both exist.

### Acceptance tests (to write with the implementation)

- `BootstrapWindowFinalityLagTest` — ancestry contains a finalized epoch, the
  local finality view lags by 20 epochs: the window is CLOSED; a non-elected
  active key is rejected. (Red against the current lag rule.)
- `BootstrapNeverReopensTest` — finalize, then present a stale/forked marker
  that makes the lag large again: the window stays closed.
- `GenesisStillBootstrapsTest` — before any finalized epoch, the genesis seeds
  can confirm the first STAKE beacons, then the window closes at the first
  finality (one-way transition).
- `ColdStartReplayClosesOnAncestryTest` — a node replaying from genesis with
  local finality parked accepts exactly the elected proposer once the replayed
  ancestry is finalized.
- `MissingSnapshotAfterFinalityDefersTest` — a post-finality beacon with no
  boundary snapshot is deferred, not accepted by membership.

### Implementation (H10)

Implemented unconditionally (fresh genesis, same image) in
`ServiceBaseCheck` + `CasperService`:

- `bootstrapWindow` is `!everFinalizedOnAncestry(anchor)`. `everFinalized` first
  asks the existing lag-bounded reader
  (`finalizedEpochOnAncestry(anchor, store, spe, chainEpoch,
  BOOTSTRAP_FINALITY_LAG_EPOCHS) > 0`) — the cheap healthy path — and, only when
  that finds nothing, falls back to
  `CasperService.finalizedEpochAnywhereOnAncestry(anchor, store, spe,
  chainEpoch) > 0`: one bounded ancestry walk that collects the embedded
  (signature-valid) attestations and the epoch-boundary map together, then
  tests only the epochs the collected votes name. It deliberately reads no
  local `casper/ckpt_*` row and no `randao/fsep` marker.
- After `everFinalized`, `bootstrapBoundarySnapshotMissing(...)` defers a
  beacon whose boundary snapshot is missing (returns false; negatives are not
  cached). `verifyProposerSignature` and `verifyBeaconSlotData` both take that
  branch before the membership/fallback election path.
- The genesis-seed fallback in `bootstrapProposerOk` is reachable only while
  the window is open (`everFinalized` false); the ancestry active set is used
  first, as before.
- `finalizedSeedConvergedOnChain` and `BOOTSTRAP_FINALITY_LAG_EPOCHS` are
  kept (the seed-derived election guard and its unit test), but they no longer
  open or close authentication.

#### Test evidence (H10)

New tests, all in `bigt-ai-servercore/src/test/java/net/bigtai/server/service/base/`:

| Test | Red on the old rule | Green after |
|---|---|---|
| `BootstrapWindowFinalityLagTest` | fails (window open at lag 20) | passes |
| `BootstrapNeverReopensTest` | fails (reopened at epoch 7) | passes |
| `GenesisStillBootstrapsTest` | passes (pre-finality behaviour unchanged) | passes |
| `ColdStartReplayClosesOnAncestryTest` | fails (window open) | passes |
| `MissingSnapshotAfterFinalityDefersTest` post-finality case | fails (accepted by membership) | passes |

Red run with the main-code change stashed (`mvn -B -pl bigt-ai-servercore
-Dtest=... test`), exact result:

```
Tests run: 6, Failures: 4, Errors: 0, Skipped: 0
[ERROR] BootstrapNeverReopensTest.staleAndForkedLocalMarkersWithALargeLagCannotReopenTheWindow:58
  the window must stay closed at epoch 7 ... expected: <false> but was: <true>
[ERROR] BootstrapWindowFinalityLagTest.aTwentyEpochFinalityLagDoesNotReopenTheWindow:64
  an ancestry that finalized epoch 1 stays out of the bootstrap window even 20 epochs later ... expected: <false> but was: <true>
[ERROR] ColdStartReplayClosesOnAncestryTest.replayAcceptsExactlyTheElectedProposerWithLocalFinalityParked:64
  the replayed ancestry is finalized, so the window is closed ... expected: <false> but was: <true>
[ERROR] MissingSnapshotAfterFinalityDefersTest.postFinalityBeaconWithNoBoundarySnapshotIsDeferred:65
  a finalized ancestry with no boundary snapshot must DEFER ... expected: <false> but was: <true>
```

Green after the fix: `Tests run: 6, Failures: 0, Errors: 0, Skipped: 0`,
plus the pre-existing `BootstrapWindowPredicateTest`,
`ElectionAnchorChainEpochTest`, `GenesisFallbackBranchSlashExitTest`,
`ElectionSnapshotReadPathTest` and `SnapshotReadDoesNotWriteTest` (11 tests,
all green).

#### Residual risks (H10)

- The ever-finalized walk is bounded by `EVER_FINALIZED_MAX_STEPS = 4096`
  reward-chain blocks (the same guard convention as `FORK_POINT_MAX_STEPS` /
  `MAX_ANCESTRY_WALK`). A chain that keeps producing blocks for longer than
  that without ever re-embedding finality evidence is outside the bounded
  replay path; the inactivity leak is disabled, so such a chain already has a
  separate liveness problem.
- A store that cannot read the ancestry (throws/null) makes `everFinalized`
  false, i.e. the window stays open. That is the historical behaviour for an
  unreadable store; it is not a new fail-open path.
- The 4–5 node staging drill with an induced finality stall is still required
  before shipping; this pass is local verification only.

---

## H11 — the election seed is grindable (real RANDAO)

### Current behaviour

`RandaoService.selectionMixForSlot` returns `randao/fseed`, the last FINALIZED
checkpoint's block hash, else `SHA256(epoch - 2)`. `seedForAncestry` prefers the
boundary beacon's hash on the beacon ancestry, and `CasperService` persists
`fseed`/`fsep` when finality advances.

Both inputs are block-hash-derived. A proposer who controls the boundary block
(contents, transaction order, timestamp within the allowed window, or a nonce)
can evaluate candidate hashes locally and choose the one that makes the next
slot's elected proposer favourable — classic RANDAO grinding. With a small
validator set the search is cheap. The fallback seed is public and predictable,
which is worse: before the first finality it is not a random value at all.

### Failure mode

Grinding is a bias on proposer selection, not a signature forgery: the biasing
proposer still has to produce a valid block and cannot finalize alone. The
review rates it High because proposer selection is the root of the reward and
censorship surface, and because a validator can repeat the bias every boundary.

### Design options

| Option | Shape | Cost / risk |
|---|---|---|
| A. Commit–reveal RANDAO | Each validator commits `H(secret)` for epoch E during E-1, reveals in E; seed = hash/XOR of all reveals included by the boundary. Missing/duplicate reveals are slashable. | Fits the existing PQ signature/wire stack (hashes and ML-DSA signatures; no threshold crypto). Needs a commit/reveal carrier, slashing rules, and a reveal window. |
| B. Threshold VRF / BLS | Validators produce a threshold signature over the epoch; combine t-of-n. | Strongest randomness, but the chain uses ML-DSA; a production PQ threshold signature is not available here. Not a fit for this release. |
| C. VDF / delay mix | Mix the finalized hash with a verifiable delay function. | Removes last-revealer bias but adds a new primitive and hardware assumptions. |
| D. Keep block-hash seed | Status quo. | Accepted only as a temporary risk; it is the finding. |

### Recommended design

**A, commit–reveal, with a fixed reveal window and slashing**, and keep the
finalized checkpoint hash as one *input* to the mix (not the whole seed):

1. **Carrier.** Reuse the existing PoS data carrier rather than a new block
   type: `RandaoCommitInfo {epoch, commitment}` and
   `RandaoRevealInfo {epoch, secret}` in the beacon's transaction data, both
   covered by the C-9 whole-beacon commitment signature. `DataClassName`
   classification belongs in the shared classifier, not a new L1 switch arm.
2. **Commit.** In epoch E-1 a validator includes `commitment =
   H(secret || validatorPubKey || epoch)`. A second commitment for the same
   (epoch, validator) is invalid.
3. **Reveal.** In epoch E the validator includes `secret`; any node checks it
   against the stored commitment. A missing reveal by the reveal deadline is an
   equivocation-class offence (slashable by the same evidence path as M8), and
   the validator is excluded from the next election. A duplicate/invalid reveal
   is ignored and slashable.
4. **Seed.** `seed(E) = H(sorted(reveals(E)) || finalizedCheckpointHash(E-2))`.
   The checkpoint term prevents a last-revealer from choosing the entire mix;
   the reveal set is fixed by commitments before the epoch starts. If the reveal
   set is empty (bootstrap), fall back to the existing ancestry seed and stay in
   the bootstrap window — never to a wall-clock or local value.
5. **Persistence.** `randao/commit_<epoch>_<pubkey>`, `randao/reveal_<epoch>_<pubkey>`
   rows keyed by epoch, written idempotently; the derived `fseed` stays the
   seed used by `RandaoService.selectionMixForSlot` so existing election code
   does not fork.
6. **Boundary.** The seed used for slot S is the seed of epoch `S/E - 2` (the
   existing boundary), so a reveal in epoch E can only influence epochs after
   the reveal set is committed.

### Wire/consensus impact

- New data payloads and their `DataClassName` classification; the beacon
  commitment must cover them (C-9 already covers header + reward hash).
- New slashing evidence form (missing reveal) with the same ancestry-bound,
  chain-seed-only verification as M8; no node-local fallback.
- Fresh genesis only. This changes the election seed for every slot, so it
  cannot be activated on the running chain.

### Acceptance tests (implemented)

- `RandaoCommitRevealDeterminismTest` — all nodes with the same blocks derive
  the same seed; a node with a different local tip derives the same seed.
- `RandaoCommitmentIsInTheSignatureTest` — changing either field changes
  `AttestationData.getMessageHash()` and the C-9 attestation root, and
  invalidates the attestation signature.
- `RandaoRevealMustMatchCommitmentTest` — a reveal that does not match its
  commitment contributes nothing and cannot move the seed; a valid reveal does.
- `RandaoBoundaryProposerCannotChooseSeedTest` — two candidate boundary blocks
  with different hashes/contents but the same parent ancestry cannot select a
  chosen seed.
- `RandaoMissingCommitRevealFallbackTest` — before any commit/reveal (and on a
  finalized ancestry with none), the documented chain-boundary fallback is used.
- `RandaoSeedNotTheBoundaryHashTest` / `RandaoSeedBootstrapFallbackTest` — the
  commit/reveal seed is not the bare boundary hash, and the no-set fallback
  ignores node-local `randao/fseed`.
- The review's slashing/exclusion half (`RandaoMissingRevealSlashesAndExcludesTest`)
  is **not** implemented in this pass: a missing reveal is handleable as a bias
  (commitment-only) but there is no new slashing evidence form yet.

### Implementation (H11) — implemented as commit–reveal RANDAO

H11 is now a real commit–reveal RANDAO. The finalized-attestation signature mix
from the previous pass is **removed** (including
`CasperService.finalizedVotesOnAncestry` and the `randao-mix` derivation); the
seed is derived from validators' committed and revealed per-epoch secrets.

#### Wire-format change (fresh genesis, no activation gate)

The commit/reveal pair rides inside the existing signed attestation — there is no
new transaction or block type, and no `DataClassName` change:

| Field | Type | Meaning |
|---|---|---|
| `AttestationData.randaoCommitment` | nullable `byte[]` | `H("randao-commit" || secret(E+1) || pubkey || E+1)`, carried by an attestation whose target epoch is `E` |
| `AttestationData.randaoReveal` | nullable `byte[]` | `secret(E)`, carried by an attestation whose target epoch is `E` |

- Both fields are length-framed (`-1` = absent) in
  `AttestationData.getMessageHash()`, so the existing ML-DSA attestation
  signature covers them. They are also length-framed in the compact
  `SlotDataCodec` (version bumped 2 → 3, fields written after the signature) and
  round-trip through the JSON persistence used for gossip and the signing guard.
- The C-9 beacon commitment already covers the whole beacon, including the
  attestation root. Because the root hashes each attestation's message hash, it
  commits to the new fields without another signature or root change.
- No activation epoch and no legacy path: L0/ORDER are re-cut from genesis and
  every node must run the same image, so an old/new mix is simply incompatible.

#### Secret, commitment and reveal

`RandaoService` derives everything from the configured validator key:

```
secret(E)     = H("randao-secret" || validatorSeed || E)
commitment(E) = H("randao-commit" || secret(E) || pubkey || E)
```

`validatorSeed` is the compact private-key seed when the key has one (the normal
`pos.validatorKey`/keystore path) and the ML-DSA private key otherwise. It is
never persisted or broadcast; only `secret(E)` and `commitment(E)` enter the
chain. The secret is deterministic per `(key, epoch)`, so a validator cannot
choose a different value at reveal time. An attestation whose target epoch is
`E` carries `randaoReveal = secret(E)` and
`randaoCommitment = commitment(E + 1)`. The RANDAO epoch is the attestation's
**target (chain) epoch**, not the wall-clock slot epoch, so every node agrees
even while the chain epoch lags.

#### Seed derivation

For slot `S`, boundary `B = S / slotsPerEpoch - 2` (unchanged C2 semantics):

1. Resolve the boundary beacon on the consuming block's reward ancestry
   (`boundaryHashForAncestry`, unchanged).
2. Read the boundary's **reward parent** — the pre-boundary ancestry — and
   collect its embedded, signature-valid attestations
   (`CasperService.includedAttestationsFrom`). The boundary block itself is
   never read.
3. Commitments for `B` come from attestations targeting `B - 1`; reveals for
   `B` come from attestations targeting `B`. One attestation is selected per
   validator (latest slot; byte tie-break).
4. `checkpoint(B)` is the canonical epoch-`B` boundary derived from the
   pre-boundary ancestry (`CasperService.epochBoundaryHash`), falling back to the
   pre-boundary anchor hash when it is not definable. Never the boundary block.
5. Sort the committing validators by public key and hash:

```
seed = H("randao-cr" ||
         checkpoint(B) ||
         for each validator with a commitment:
             frame(pubkey) || frame(commitment) || frame(reveal-or-empty))
```

6. If the ancestry has no commitment for `B`, use the documented chain fallback:
   the boundary beacon's hash. If even the boundary is unreachable (deep cold
   start), use the existing deterministic `SHA256(epoch - 2)` seed. Neither
   fallback reads `randao/fseed`, `randao/fsep`, or a wall clock.
7. Before reading the set, walk the boundary's reward ancestry down past epoch
   `B - 1` and fail closed to the chain-boundary fallback if any link is
   missing. This prevents deriving (or memoizing) a seed from a partial
   attestation set on a node that has not yet synced the pre-boundary blocks.
   The derived seed is memoized by `(boundary epoch, boundary hash,
   slotsPerEpoch)` because the boundary hash commits to the ancestry it reads;
   only a complete ancestry is ever cached.

`StakeService.expectedProposerPubkeyForEvidence` keeps using the strict
`electionSeedForAncestry`, which returns `null` when no chain seed exists, so
slashing evidence still fails closed instead of selecting a node-local proposer.

#### Missing / invalid reveal rule

A commitment without a matching reveal still contributes to the set: its reveal
frame is empty. A reveal that is not the preimage of its prior commitment is
ignored, logged, and counted (`RandaoService.invalidRevealCount()`), and also
contributes the empty frame. The commitment set is fixed by the boundary's
pre-boundary ancestry before the seed is consumed two epochs later, so a
withholder can remove its own entropy but cannot remove itself from the set or
choose the resulting value.

#### Anti-grind argument

- **The boundary proposer cannot choose the seed.** All inputs are read from the
  boundary's reward parent, not from the boundary block. Varying the boundary
  hash, transaction order, timestamp, or attestation inclusion leaves every
  input unchanged. Two candidate boundary blocks with the same parent therefore
  produce the same seed.
- **A validator cannot choose its revealed value after seeing the set.** The
  reveal is derived deterministically from the validator key and epoch, and the
  commitment was recorded in an earlier target epoch. Finding a different
  `secret(E)` that matches the on-chain commitment is a SHA-256 preimage search.
- **The set is chain-fixed.** Only signature-valid embedded attestations are
  read, one per validator, sorted by pubkey with length framing; every node that
  holds the boundary's ancestry derives the same bytes.
- **Available early enough.** The boundary is two epochs before the slot, and
  the commitment/reveal window is entirely below it, so the proposing/validating
  node can compute the seed from confirmed ancestry before proposing.

#### Test evidence (H11)

New/replaced tests, all in
`bigt-ai-servercore/src/test/java/net/bigtai/server/service/base/` (shared
`BootstrapWindowTestSupport` fixture, real per-slot ancestry and signed votes):

| Test | Red on the old rule | Green after |
|---|---|---|
| `RandaoCommitRevealDeterminismTest` (two stores; different local tip) | fails (seed == boundary hash) | passes |
| `RandaoCommitmentIsInTheSignatureTest` (commitment/reveal in the message hash and attestation root) | fails (message hash unchanged) | passes |
| `RandaoRevealMustMatchCommitmentTest` (mismatch == withheld, valid reveal moves the seed) | fails (signature mix/boundary hash differences) | passes |
| `RandaoBoundaryProposerCannotChooseSeedTest` (two candidate boundaries, same parent) | fails (two boundary-derived seeds) | passes |
| `RandaoMissingCommitRevealFallbackTest` (pre-first-epoch, finalized-but-empty-set, missing pre-boundary block) | fails (signature mix instead of the boundary hash) | passes |
| `RandaoSeedNotTheBoundaryHashTest` (commit/reveal seed is not the boundary hash; committed set is an input) | fails | passes |
| `RandaoSeedBootstrapFallbackTest` (no set; local `fseed` ignored) | passes (documented fallback) | passes |

Red run before the seed change (`mvn -B -pl bigt-ai-servercore -am
-Dtest='Randao*' test`):

```
Tests run: 16, Failures: 8, Errors: 0, Skipped: 0
[ERROR] RandaoBoundaryProposerCannotChooseSeedTest...:66
  H11: the boundary block's bytes must not select the seed
[ERROR] RandaoCommitRevealDeterminismTest...:51
  H11: a commit/reveal set exists, so the seed must not be the bare boundary hash
[ERROR] RandaoCommitmentIsInTheSignatureTest...:64/81/96
  H11: the commitment/reveal must be part of the signed message
[ERROR] RandaoMissingCommitRevealFallbackTest...:80
  H11: no commit/reveal set must fall back to the chain boundary hash
[ERROR] RandaoRevealMustMatchCommitmentTest...:70
  H11: a reveal that does not match its commitment must contribute nothing
[ERROR] RandaoSeedNotTheBoundaryHashTest...:50
  H11: a commit/reveal ancestry must not use the boundary block hash as the seed
```

Green after (`mvn -B -pl bigt-ai-servercore -am -Dtest='Randao*' test`):
`Tests run: 14, Failures: 0, Errors: 0, Skipped: 0`. The full servercore suite
is `501` tests with `0` failures/skips, and the existing election/finality/beacon
suites (`BootstrapWindowFinalityLagTest`, `ColdStartReplayClosesOnAncestryTest`,
`MissingSnapshotAfterFinalityDefersTest`, `EvidenceSeedFromContainerTest`,
`ConsensusPhase0HarnessIT`, `ElectionSnapshotActivationIT`,
`FinalitySurvivesRestartIT`, `AttestationStallReproIT`, `GenesisGateMatrixIT`)
stay green.

#### Residual risks (H11)

- **Censorship / omission.** A proposer can omit a validator's attestation from
  the blocks on the boundary's pre-boundary ancestry, removing that commitment
  (if omitted everywhere in epochs B-1/B) or reveal. This is a liveness/bias
  vector, not a value-selection one: the remaining set still cannot be steered
  to a chosen seed.
- **Last-attester withholding.** A validator can withhold its reveal; the
  commitment stays in the set with an empty reveal frame, so it can only delete
  its own entropy. With a small validator set this is still a measurable bias on
  proposer selection. **Fixed 2026-12-02 (operator-approved full slash):** a
  commitment followed by that epoch's attestation with no matching reveal is
  proven by the two signatures alone (`RandaoService.isWithholding`) and routed
  through `BLOCKTYPE_SLASHING`, giving the existing confiscate/eject and
  reorg-revert behaviour. A censored reveal leaves no signed empty-reveal
  attestation, so a proposer cannot manufacture evidence. The build also
  persists a diagnostic set (`randao/withheld_<epoch>_<pubkey>`,
  `RandaoService.withheldAtBoundary`); no consensus rule reads those rows. See
  `plan/consensus-review-2026-12-02.md` (F12) and `bug.md` (H11).
- **Bootstrap window.** Before validators have carried commitments for the
  boundary epoch (roughly the first three epochs, and after a deep cold start),
  the seed is the documented boundary hash. That window is still grindable, as
  it was before.
- **Attestation lookback.** `includedAttestationsFrom` is bounded by
  `ATTESTATION_LOOKBACK_EPOCHS`; a stall longer than that on the boundary's own
  ancestry yields the boundary-hash fallback rather than a fabricated set.
- **Production drill.** A 4–5 node drill with a reveal-withholding validator, a
  censorship proposer, and an induced finality stall is still required before
  shipping. This pass is local verification only.
- **Pseudorandomness assumption.** The construction is a hash of key-derived
  secrets, not a threshold VRF. A coalition that knows all validators' key
  material can predict the seed; that is outside the honest-validator threat
  model.

---

## K9 — fork choice counts validators, finality counts stake

### Current behaviour

`GhostService.shouldAdoptBranch` / `supermajority` count distinct validators;
`CasperService` certifies finality with effective stake. A coalition with more
than half the validators but less than 2/3 of the stake can steer branch
adoption (and therefore the observed tip and reward ancestry) while being
unable to finalize.

This is recorded as an accepted risk in `bug.md` (K9/F-10). It is a
liveness/convergence-quality risk, not a safety break: the coalition cannot
finalize, and an honest majority of stake can still out-vote it on the finalized
branch.

### Design options

| Option | Shape | Cost / risk |
|---|---|---|
| A. Stake-weight fork choice | `supermajority` sums effective stake of the branch's voters, not validator count. | Consistent with finality; needs a branch-stake snapshot and a deterministic read of each validator's weight at the branch's epoch. |
| B. Hybrid gate | Adopt only when BOTH > 1/2 validators AND > 1/2 stake support the branch. | Conservative, smaller change than A; keeps a validator-count floor while adding the stake floor. |
| C. Keep accepted risk | Status quo, documented. | Acceptable until a branch-adoption incident or a larger validator set makes the mismatch material. |

### Recommended design

**B as the near-term rule, with A as the target once H12's branch-stake read is
the single source of truth.** B is a pure fork-choice rule change and can reuse
the H12 side-branch weight reader; it does not touch finality. A should follow
when the per-branch stake snapshot is available for every voter without a local
fallback.

### Acceptance tests (to write with the implementation)

- `ForkChoiceHybridGateTest` — a branch with > 1/2 validators but < 1/2 stake is
  not adopted; > 1/2 stake but < 1/2 validators is not adopted; both is
  adopted. (Red against the current validator-only rule.)
- `ForkChoiceStakeSnapshotDeterminismTest` — two stores with the same blocks
  compute the same branch stake (reuse the H12 fixture).
- `ForkChoiceFinalityStillSafeTest` — the hybrid gate never adopts a branch the
  finality rule would contradict.

### Implementation (K9)

Implemented unconditionally in `GhostService.shouldAdoptBranch`:

- After the per-validator latest-vote tallies, the method also accumulates
  effective stake per side using `branchStake(store, tip)` — the H12
  chain-derived reader (`getActiveStakeDepositsOnAncestry` at the branch tip's
  own chain epoch, weighted with `StakeService.effectiveBalance`). No
  node-local totals and no gossip-derived weights.
- Adoption rules:
  - candidate has BOTH a strict validator majority and a strict stake
    majority → adopt;
  - current has BOTH → keep;
  - either side holds a one-dimensional majority (validators only, or stake
    only) → do NOT adopt; the deterministic fork order cannot rescue it;
  - neither side holds either majority (a genuine tie) → the existing
    deterministic fork order still decides, so the mesh can converge.
- The finality rule is untouched. The gate additionally refuses a candidate
  that does not descend from this node's last finalized checkpoint, mirroring
  the connect path's FINALITY veto (`BlockStoreService`), so a hybrid vote win
  cannot adopt a branch finality would contradict.
- `decideAdopt` and `stakeMajority` remain as the pure primitives; the
  material length lead/shortfall rules are unchanged (they are length-based
  liveness escapes, not vote-majority decisions).

#### Test evidence (K9)

| Test | Red on the old rule | Green after |
|---|---|---|
| `ForkChoiceHybridGateTest` validator-majority / 1.5% stake | fails (adopted) | passes |
| `ForkChoiceHybridGateTest` stake-majority / 40% validators | passes (already refused via the vote tally) | passes |
| `ForkChoiceHybridGateTest` both majorities | passes | passes |
| `ForkChoiceFinalityStillSafeTest` | fails (adopted over finality) | passes |
| `ForkChoiceStakeSnapshotDeterminismTest` (H12 PG fixture) | n/a (new reader) | passes |

Red run with the `GhostService` change stashed:

```
Tests run: 4, Failures: 2, Errors: 0, Skipped: 0
[ERROR] ForkChoiceFinalityStillSafeTest.aHybridMajorityCannotOverturnFinality:57
  a branch finality would contradict must never be adopted ... expected: <false> but was: <true>
[ERROR] ForkChoiceHybridGateTest.validatorMajorityWithoutStakeMajorityIsNotAdopted:68
  a validator majority with a stake MINORITY must not steer the branch ... expected: <false> but was: <true>
```

Green after the fix: `Tests run: 5, Failures: 0, Errors: 0, Skipped: 0`
(the determinism test needs PostgreSQL; it ran, not skipped). The existing
layer0 fork-choice suites (`SyncForkTest`, `VoteDirectionReconcileTest`,
`ParallelBranchReconcileTest`) stay green, including the zero-vote tie case
where the fork order must still adopt (`candStake=0/… curStake=0/… →
forkOrder=true → adopt=true`).

#### Residual risks (K9)

- The material length lead (`forkOrderLengthLead`, default 128) still adopts a
  materially longer candidate regardless of votes. It is a liveness escape for
  self-referential post-split vote tallies, not a hybrid-majority decision, and
  was deliberately left unchanged. If the review wants the hybrid gate to
  cover it too, that is a follow-up with its own drill.
- If a branch cannot be weighed (missing tip block or a store read failure),
  `branchStake` returns total 0, so no stake majority exists and the branch is
  not adopted. This is fail-closed for adoption (a liveness retry), not a
  safety change.
- The 4–5 node drill with a validator-heavy / stake-light coalition is still
  required before shipping; the validator/stake counts in production should be
  monitored because the gate can now keep a stale tip while the stake majority
  is censored.

## Lower-priority list

The 2026-12-01 review's lower-priority list was not supplied with actionable
finding text in this workspace. Per the prior convention (do not invent a
finding), it is recorded here as:

| Item | Status |
|---|---|
| Lower-priority list | **text unavailable — not guessed.** |
| K10 / F-08 target equivocation excluded but not slashed | **fixed 2026-12-02 as a fresh-genesis rule** — `SlashingService.isDoubleVote` form (b) now slashes; see `plan/consensus-review-2026-12-02.md` (F11). Requires the new genesis and the duplicate-key drill. |
| K12 process-wide registries | **fixed 2026-12-02** — per-store partitions + two-context isolation test; see `plan/consensus-review-2026-12-02.md`. |

If the list is supplied later, each item gets the same one-commit treatment: a
red-before-green test, a minimal fix, and this table updated.

---

## Phase 5 close-out

- H10: **implemented** in `ServiceBaseCheck` + `CasperService` with the five
  acceptance tests above (red-before-green evidence recorded in the H10
  section); staging finality-stall drill remains.
- H11: **implemented** as a real commit–reveal RANDAO in `RandaoService`,
  `ValidatorDutyService`, `AttestationData` and `SlotDataCodec` (+ the evidence
  reader in `StakeService`), with the seven acceptance/regression tests above;
  red-before-green evidence recorded in the H11 section. The old
  finalized-attestation signature mix is removed. The staging drill (withholding
  validator, censoring proposer, finality stall) remains.
- K9: **implemented** hybrid gate in `GhostService` with the three tests above
  (red-before-green evidence recorded in the K9 section); coalition drill
  remains.
- Lower-priority list: text unavailable; recorded, not guessed.
- H3: stays disabled; the value-real leak is a separate piece of work.
- Local verification for this phase:
  - `mvn -q clean -DskipTests install` — success.
  - `mvn -B verify` — **BUILD SUCCESS** (final rerun, exact tree).
    Servercore 501 tests (0 skipped; was 494 before the commit–reveal
    replacement — the net +7 are the H11 commit–reveal tests), layer0 204 unit +
    92 failsafe IT (9/2 skipped), core 471 (8 skipped), order 185 (8 skipped),
    bridge 16, evm 27, contract 5, payment 3, social 60. Zero failures/errors.
  - The first full run hit the timing-sensitive `SyncForkTest`
    (`branchLocalJustifiedCheckpointDoesNotPinTheShorterNode`: a beacon could
    not be created after a wall-clock second boundary). It passes in isolation
    and in the clean full rerun; it is a pre-existing timing dependency, not an
    H11 assertion.
  - `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- No activation gate or legacy fallback was added: L0/ORDER are fresh-genesis
  chains and every node must run the same image.
