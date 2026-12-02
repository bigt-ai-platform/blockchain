# L0 consensus review 2026-12-01 — Phase 5 design pass

Status: **H10, H11 and K9 implemented (with tests and local verification).**
This note covers the three items the review marked "design — Phase 5": H10
(bootstrap window), H11 (grindable election seed) and K9 (fork-choice weight vs
finality weight). All three were implemented with red-before-green tests. H11 is
implemented as the review's acceptable fallback (finalized-attestation signature
mix); full commit–reveal remains a documented future wire-format change.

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

### Acceptance tests (to write with the implementation)

- `RandaoCommitRevealDeterminismTest` — all nodes with the same blocks derive
  the same seed; a node with a different local tip derives the same seed.
- `RandaoLastRevealCannotChooseTheMixTest` — changing the last reveal changes
  the seed but not to an attacker-chosen value once commitments are fixed.
- `RandaoMissingRevealSlashesAndExcludesTest` — a missing reveal is provable
  from chain data, slashable, and excludes the validator from the next epoch.
- `RandaoInvalidRevealIgnoredTest` — a reveal that does not match its commitment
  is ignored (and slashable) and does not move the seed.
- `RandaoEmptySetFallsBackToAncestryTest` — before any reveal, the ancestry seed
  is used and the bootstrap window rules still apply.

### Implementation (H11) — implemented as finalized-attestation signature mix

Full commit–reveal (option A) is **not** implemented in this pass. It is a
beacon wire-format change — a new `RandaoCommitInfo`/`RandaoRevealInfo` payload,
its `DataClassName` classification, commitment coverage under the C-9 beacon
signature, a reveal deadline, a new slashing/evidence form, and a staging drill
with a withholding validator. Shipping half of that would be less safe than the
chain-fixed signature mix, so this pass implements the **acceptable fallback**
from the review: an unbiasable mix of the finalized checkpoint and the signatures
that finalized it. Commit–reveal remains the target for an explicit
commit/reveal/withhold policy and stays a future wire-format change.

Implemented unconditionally (fresh genesis, same image) in `RandaoService`,
`CasperService` and the slashing-evidence seed reader in `StakeService`:

1. **Fixed boundary.** For slot `S` the boundary is still
   `B = S/slotsPerEpoch - 2` on the consuming block's reward ancestry
   (`boundaryHashForAncestry`, unchanged C2 semantics). The seed is a function of
   that boundary, so it is stable for the slot and reproducible by every node
   from any descendant.
2. **Read strictly before the boundary.** The finalized-attestation mix is read
   from the boundary block's REWARD PARENT, never from the boundary block (and
   never from the tip). A boundary proposer therefore cannot change the seed by
   choosing its block hash, transaction order, timestamp, or which attestations
   to include.
3. **Mix construction.** `CasperService.finalizedVotesOnAncestry` resolves the
   highest finalized epoch `e` on that ancestry, its checkpoint hash
   (`epochBoundaryHash(e)`), and the embedded votes. The healthy path is the
   lag-bounded `finalizedEpochOnAncestry` plus `includedAttestationsFrom`
   (`ATTESTATION_LOOKBACK_EPOCHS`); when finality is older than that lookback (a
   stall) the bounded ever-finalized walk (`scanAncestryFinality`, the same walk
   H10 uses) supplies the same facts, so a finality stall does not silently fall
   back to a grindable block hash. The seed is
   `H("randao-mix" || checkpointHash || canonical(validator, signature)...)`
   over the attestations whose target epoch is `e + 1` (the supermajority link
   that finalized `e`), one latest attestation per validator, sorted by hex
   public key, with every public key and signature length-framed.
4. **Bootstrap fallback.** If the pre-boundary ancestry has no finalized epoch,
   the seed is the boundary beacon's hash — still a chain fact. If the walk
   cannot reach the boundary at all (deep cold start) the deterministic
   `SHA256(epoch - 2)` seed is used. `seedForAncestry` no longer reads
   `randao/fseed`/`randao/fsep` or any wall-clock value. (The legacy
   `selectionMixForSlot` reader and the persisted rows remain for the
   persisted-checkpoint fallback, but they are not election inputs.)
5. **Evidence path.** `StakeService.expectedProposerPubkeyForEvidence` uses the
   same seed through the strict `RandaoService.electionSeedForAncestry`, which
   returns `null` when no chain seed exists, preserving M8's fail-closed rule
   instead of falling back to a node-local seed.

#### Security argument against the acceptance requirement

- **The proposer cannot choose the seed from its boundary block.** The mix is
  read from the boundary's parent ancestry, so varying the boundary hash or
  contents (including attestation inclusion) does not change any input.
- **The seed contains other validators' secrets/signatures.** It hashes the
  ML-DSA signatures that certified the finalized epoch; a single proposer cannot
  predict or produce them.
- **The set is chain-fixed.** Only signature-valid embedded attestations are
  read (`embeddedAttestationsOf`), and the set is the finalized link the ancestry
  already carries; every honest node holding the same ancestry derives the same
  seed.
- **Available early enough.** The boundary is two epochs before the slot and its
  parent's finality is fixed before the boundary is produced, so the proposer of
  the slot can compute the seed before proposing.
- **Bootstrap is chain-derived.** Before finality the boundary hash is used; H10
  closes the bootstrap authentication window at the first finalized epoch.

#### Test evidence (H11)

New tests, all in `bigt-ai-servercore/src/test/java/net/bigtai/server/service/base/`
(shared `BootstrapWindowTestSupport` fixture, real ancestry reads):

| Test | Red on the old rule | Green after |
|---|---|---|
| `RandaoSeedNotTheBoundaryHashTest.finalizedAncestrySeedIsTheSignatureMixNotTheBoundaryHash` | fails (seed == boundary hash) | passes |
| `RandaoSeedNotTheBoundaryHashTest.changingAnAttestationSignatureChangesTheSeed` | not red (the boundary hash already differed); guards the mix | passes |
| `RandaoSeedDeterministicTest` (two stores, blocks above the boundary) | n/a (passes; regression guard) | passes |
| `RandaoSeedUnpredictableToProposerTest.twoCandidateBoundaryBlocksCannotChooseTheSeed` | fails (the two boundary hashes are the two seeds) | passes |
| `RandaoSeedBootstrapFallbackTest` (pre-finality, local fseed ignored) | passes (documented fallback preserved) | passes |

Red run before the implementation (`mvn -B -pl bigt-ai-servercore -Dtest=... test`):

```
Tests run: 7, Failures: 2, Errors: 0, Skipped: 0
[ERROR] RandaoSeedNotTheBoundaryHashTest.finalizedAncestrySeedIsTheSignatureMixNotTheBoundaryHash:51
  H11: a finalized ancestry must not use the boundary block hash as the seed
  ==> expected: not equal but was: <ace1fb0a6d8b67185e6f288bdb6cdc9f2b4f2074a400d04724a03d49cb9a7074>
[ERROR] RandaoSeedUnpredictableToProposerTest.twoCandidateBoundaryBlocksCannotChooseTheSeed:67
  H11: the boundary block's bytes must not select the seed
  ==> array contents differ at index [0], expected: <43> but was: <-77>
```

Green after the fix: `Tests run: 7, Failures: 0, Errors: 0, Skipped: 0`. The full
servercore suite is `494` tests with `0` failures, and the existing election /
finality / beacon suites (`BootstrapWindowFinalityLagTest`,
`ColdStartReplayClosesOnAncestryTest`, `MissingSnapshotAfterFinalityDefersTest`,
`EvidenceSeedFromContainerTest`, layer0 `PoS*`, `ConsensusPhase0HarnessIT`,
`ElectionSnapshotActivationIT`, `FinalitySurvivesRestartIT`,
`AttestationStallReproIT`, `GenesisGateMatrixIT`) stay green.

#### Residual risks (H11)

- **Post-first-finality tail.** For roughly two epochs after the first finalized
  epoch the boundary's *parent* ancestry may not yet contain the certifying
  votes, so those slots use the documented boundary-hash fallback. The
  grindable-hash window is therefore not removed at the exact first-finality
  block; it closes one to two epochs later. Read strictly before the boundary is
  required for stability and to keep the boundary proposer from choosing the
  mix.
- **Bounded ancestry walk.** The stall path is bounded by
  `EVER_FINALIZED_MAX_STEPS = 4096` blocks (the same convention as H10). A chain
  that runs longer than that without re-embedding finality evidence already has
  a separate liveness problem.
- **Colluding signer.** A validator that hands two different valid signatures
  over the same attestation to a proposer could let that proposer pick among
  them. The mix still depends on every other validator's signature; removing
  this last choice needs the explicit commit/reveal (or threshold) design.
- **Staging drill.** A 4–5 node drill with a withheld attestation set and an
  induced finality stall is still required before shipping; this pass is local
  verification only.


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
| K10 / F-08 target equivocation excluded but not slashed | accepted risk in `bug.md`; unchanged. |
| K12 process-wide registries | accepted risk in `bug.md`; unchanged. |

If the list is supplied later, each item gets the same one-commit treatment: a
red-before-green test, a minimal fix, and this table updated.

---

## Phase 5 close-out

- H10: **implemented** in `ServiceBaseCheck` + `CasperService` with the five
  acceptance tests above (red-before-green evidence recorded in the H10
  section); staging finality-stall drill remains.
- H11: **implemented** as the finalized-attestation signature mix in
  `RandaoService` + `CasperService` (+ the evidence reader in `StakeService`)
  with the four acceptance tests above; red-before-green evidence recorded in the
  H11 section. Full commit–reveal remains the target wire-format change, and the
  staging drill (withholding validator + finality stall) remains.
- K9: **implemented** hybrid gate in `GhostService` with the three tests above
  (red-before-green evidence recorded in the K9 section); coalition drill
  remains.
- Lower-priority list: text unavailable; recorded, not guessed.
- H3: stays disabled; the value-real leak is a separate piece of work.
- Local verification for this phase:
  - `mvn -q clean -DskipTests install` — success.
  - `mvn -B verify` — **BUILD SUCCESS** (final rerun).
    Servercore 494 tests (0 skipped; was 487 before H11 — the +7 are the H11
    tests), layer0 204 unit + 92 failsafe IT (10/2 skipped), core 471
    (8 skipped), order 185 (8 skipped), bridge 16, evm 27, contract 5,
    payment 3, social 60. Zero failures/errors.
  - The first full run hit the timing-sensitive `SyncForkTest`
    (`branchLocalJustifiedCheckpointDoesNotPinTheShorterNode`: a beacon could
    not be created after a wall-clock second boundary). It passes in isolation
    and in the clean full rerun; it is a pre-existing timing dependency, not an
    H11 assertion.
  - `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- No activation gate or legacy fallback was added: L0/ORDER are fresh-genesis
  chains and every node must run the same image.
