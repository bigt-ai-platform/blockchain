# L0 consensus review 2026-12-01 — Phase 5 design pass

Status: **design only**. This note covers the three items the review marked
"design — Phase 5": H10 (bootstrap window), H11 (grindable election seed) and
K9 (fork-choice weight vs finality weight). No consensus rule is changed here.
The lower-priority list is also recorded at the end; its finding text was not
supplied with this review.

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

### Rollout and why not implemented in this pass

Fresh genesis, same image, followed by the 4–5 node Docker drill with an
induced finality stall (stop attestations on two of five nodes for > 4 epochs,
then restart). The drill must show that the window does not reopen and that the
chain resumes election after finality recovers. The design changes the
authentication rule at the exact boundary the network bootstraps through, so it
needs the drill and a cold-replay test before it ships; that is why this pass
stops at the design.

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

### Why not implemented in this pass

It is a wire-format and slashing change, not a local hardening: it needs a new
payload, commitment coverage, a reveal-deadline rule, an evidence form, and a
staging drill that includes a validator that withholds its reveal. The review
explicitly asked for the design note first. A production PQ threshold VRF is out
of scope for this release.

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

### Rollout

Fresh genesis, same image. Changing `shouldAdoptBranch` changes the tip every
node follows, so it needs the 4–5 node drill with a validator-heavy,
stake-light coalition before shipping. Until then K9 stays an accepted risk in
`bug.md`.

---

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

- H10: design above; implementation and staging drill remain.
- H11: design above; wire-format change, fresh genesis, and staging drill
  remain. Do not implement it as part of a local-hardening pass.
- K9: hybrid-gate design above; accepted risk until the drill.
- Lower-priority list: text unavailable; recorded, not guessed.
- H3: stays disabled; the value-real leak is a separate piece of work.
- No consensus code, schema, wire format or test assertion was changed in this
  phase. `mvn -B verify` is unaffected by this documentation-only change; the
  Phase 4 run remains the last code verification (BUILD SUCCESS, servercore 468,
  layer0 204, layer-deps OK).
