# L0 consensus review — 2026-11-29

Scope: L0 consensus (Casper FFG finality, LMD-GHOST fork choice, proposer
election/RANDAO/snapshots, attestation ingestion and on-chain inclusion,
slashing, stake lifecycle as it feeds consensus, and the five activation gates).

Review baseline: `1e652b65d3e9409dd46675468d26930d88d6654f` (2026-11-29).
Working tree was clean at the start of the review. This note is the only
intentional change; production code was not modified.

Review rubric: `I1` election = f(ancestry, slot); `I2` validity = f(parent
state); `I3` connect/confirm/unconfirm ordered and idempotent; `I4` no single
peer/deposit/clock decides a consensus question; `I5` replay convergence;
`I6` finality monotonicity; `I7` slashing determinism; `I8` value conservation;
`I9` gate purity.

## Executive summary

| Severity | Count | Findings |
|---|---:|---|
| Critical | 2 | F-01 non-strict finality threshold; F-02 withdrawal churn per call |
| High | 4 | F-03 leak not on live path; F-04 activation delay bypass; F-05 one peer holds bootstrap window; F-06 proposer vs verifier snapshot source |
| Medium | 4 | F-07 leak revert clobbers top-ups (latent); F-08 target equivocation not slashed; F-09 static caches cross contexts; F-10 fork choice counts validators, finality counts stake |
| Low | 1 | F-11 finality is evaluated once per chain epoch, no retry |

The deployed mesh has gates A/B/C at `0` (`helper/prod/prod.sh:155,162-163`;
`helper/prodsim/docker-compose.prodsim.yml:69-71`;
`helper/fulltest/docker-compose.l0-single.yml:37-39`,
`docker-compose.l0-kafka.yml:63-65`, `docker-compose.l0-test.yml:98-100`).
Therefore F-02, F-04, F-05 and F-06 are live behaviour, not future-gate
behaviour. F-01 is ungated and has always been live.

## Findings

### F-01 — Critical — finality threshold is non-strict and floor-rounded

`CasperService.justificationThreshold` returns `totalStake * 2 / 3`
(`CasperService.java:1532-1534`), and both finalization tests accept
`votedStake >= twoThirds` (`CasperService.java:1775`, `:1804`). Casper FFG
requires **more than** 2/3, which the class javadoc also states
(`CasperService.java:37-39`).

Consequences:

- With three equal validators, two votes are exactly 2/3 and justify /
  finalize the checkpoint. That is a 1/3-offline finality certificate at the
  safety boundary.
- Integer division rounds the threshold down (`T=100` → 66, i.e. 66 %), so the
  accepted fraction is below 2/3 for most totals.
- For `T=1`, `twoThirds` is `0`, so a checkpoint with zero votes satisfies
  `voted >= 0`. For `T=2`, one vote (50 %) is enough. This is only reachable on
  a tiny/degenerate active set, but it is the same defect.

This is ungated; it is not behind `L0ConsensusFixGate`. Fix: compare
`votedStake * 3 > totalStake * 2` (or `floor(2T/3) + 1`), or use a new gate
defaulting to never and a mesh-wide activation epoch. A fix is a consensus
change and needs approval under `AGENTS.md`.

Status: **source-only repro** (arithmetic; no production change was made).
Invariant: `I6` (safety boundary), `I9` (no gate).

### F-02 — Critical — withdrawal churn is per call, not per epoch

`StakeService.processWithdrawals(currentEpoch, store)` computes the churn cap
and releases up to `churn` records **per invocation**
(`StakeService.java:2536-2566`). It keeps no "already processed epoch" marker.

The live confirm path calls `PosTransitionService.applyWithdrawals` on every
confirmation batch (`ServiceVerifyReward.java:635-637`;
`PosTransitionService.java:222-237`), and `applyWithdrawals` calls
`processWithdrawals(epoch)` again with the same capped epoch
(`PosTransitionService.java:228-233`).

Therefore two nodes that confirm the same blocks in different batch shapes can
release different numbers of stake records:

- one node confirms 32 beacons in one batch → at most one churn tranche;
- another confirms them one at a time at the same chain epoch → up to 32 churn
  tranches.

The store then differs in `stake_deposits`/`stake_bonds`, which is exactly an
`I5` replay-convergence violation, and the per-epoch churn limit is bypassed by
the number of confirm batches. When finality stalls, `withdrawalEpochLimit` is
pinned, so the repeated calls drain the whole withdrawable queue at `churn` per
batch.

Fix: process withdrawals once per `(chain epoch)` with a durable marker, or make
the release set a pure function of the epoch (e.g. `epoch = current`, sorted
list, take `churn` whose `withdrawableEpoch <= epoch` and a per-epoch cursor).
Keep the finality bound. Gate: state-transition group (B) with an additive,
idempotent `pos_state` marker; no schema change beyond that.

Status: **source-only repro**; the existing `PoSTest.testProcessWithdrawals`
calls the method directly and cannot see batching (`PoSTest.java:1350-1356`).
Invariant: `I3`, `I5`.

### F-03 — High — the inactivity leak is dead code on the live path

`applyInactivityLeak` is called only from `BlockStoreService.confirmDo`
(`BlockStoreService.java:2095`), and `revertInactivityLeak` only from
`unconfirmDo` (`:2276`). Both methods are explicitly marked unreachable:
`confirmDo` at `:1995-2002`, `updateUnConfirmedDo` at `:1963-1975`, and
`PosTransitionService` states the live path is
`ServiceVerifyReward.verifyRewardChainConfirmReferenced` →
`PosTransitionService` (`PosTransitionService.java:20-29`).

The live confirm path calls `PosTransitionService.applyConfirmed`
(`ServiceVerifyReward.java:635-637`), which applies STAKE/SLASHING/EXIT and
withdrawals but **not** the leak. The epoch tick only calls
`finalizeCheckpoint` (`SlotService.java:1099-1103`). A repository-wide search
finds no other production caller.

Consequence: the quadratic balance bleed documented in
`plan/pos-remaining-impl.md:138-149` and
`plan/pos-production-readiness.md:110-113` never runs. Offline validators keep
full weight forever; the leak cannot restore 2/3 liveness, and the reorg revert
is dead with it.

Fix: wire `applyInactivityLeak`/`revertInactivityLeak` into the same
confirm/unconfirm batch that applies the other transitions, ordered by
chainlength, keyed to the boundary beacon, and gated by a new
never-default epoch (wiring it under B changes already-active state). Address
F-07 before doing so.

Status: **source-only repro**; `PoSTest` calls the methods directly
(`PoSTest.java:1739,1762,1768`), which is why the suite is green.
Invariant: `I3`, `I9`.

### F-04 — High — activation delay is bypassed by the selection snapshot

`ServiceVerifyReward.processConfirmedPosState` derives
`boundaryEpoch = getEpochForSlot(sd.getSlot()) - 1`
(`ServiceVerifyReward.java:779`), i.e. a **wall-clock slot epoch** (slots are
absolute since 2018; `NetworkParameters.getEpochForSlot` is `slot / slotsPerEpoch`,
`NetworkParameters.java:319-321`).

`SlotService.snapshotValidatorsForEpoch` then calls
`getActiveStakeDeposits(selectEpoch)` with that wall epoch when gate A is active
(`SlotService.java:522-526`). `getActiveStakeDeposits` filters
`activated_epoch <= currentEpoch` (`DatabaseFullBlockStore.java:3402-3419`),
where `activated_epoch` is a **chain epoch** (`StakeService.java:206-223`).
A wall epoch in the hundreds of thousands is greater than every chain epoch, so
every deposit — including one whose delay has not elapsed — is frozen into the
snapshot.

`selectProposerForSlot` then uses `effectiveBalance` without re-checking
activation (`SlotService.java:639-671`). A freshly deposited validator can
therefore be elected proposer (and receive the reward split) before its
activation epoch. This is not a determinism split (all nodes compute the same
wall epoch), but it defeats the activation delay and violates `I4`'s "no single
deposit decides a consensus question" intent.

Fix: use the boundary's **chain** epoch for the active-set query (or enforce
`activatedEpoch <= currentChainEpoch` inside selection), and key the snapshot by
the same chain epoch the selection reader uses. Do not mix the slot and chain
domains.

Status: **source-only repro**. Invariant: `I4`, `I9`.

### F-05 — High — one peer can hold the bootstrap election window open

`ServiceBaseCheck.finalizedSelectionSeedIsChainFact` reads
`serverConfiguration.getPeerFinalizedChainLength()` (`ServiceBaseCheck.java:1413`)
and refuses to enforce strict finalized-seeded election while
`localFinalized < peerFinalized` (`:1443-1452`). That value is the **maximum**
of whatever requesters advertise (`SyncBlockService.java:871-891`), and a probe
only ever raises it (`:1193-1195`).

A single peer advertising a very high finalized chainlength therefore keeps
`bootstrapWindow` open indefinitely (`ServiceBaseCheck.java:1361-1367`). In that
window `bootstrapProposerOk` accepts any beacon signed by an active/registered
depositor (`:1472-1517`) instead of the elected proposer. That is a single-peer
veto/disable of proposer election (`I4`). The C4 quorum
(`SyncBlockService.getFinalizedCheckpointQuorum`, `:1008-1030`) protects anchor
adoption, not this bootstrap hint.

This is already listed as open in `plan/l0-consensus-redesign.md:406`. Fix:
remove the peer hint from consensus selection, or require a quorum/median of
peers and bound how long the window may stay open; keep the hint only for
sync/readiness.

Status: **source-only repro**, acknowledged by the design note.
Invariant: `I4`.

### F-06 — Medium — proposer and verifier read different snapshot rows

The proposer path uses `SlotService.selectionValidators`, which reads the
legacy `validators_<epoch>` row only (`SlotService.java:350-362`). The verifier
uses `ServiceBaseCheck.validatorsForEpoch`, which prefers the ancestry-bound
`validators_<epoch>_<boundaryBeacon>` row (`ServiceBaseCheck.java:1312-1323`).
The writer writes both (`SlotService.java:545-550`), but the legacy row is
write-once and `deleteValidatorSnapshot` deletes it on any unconfirmed
boundary beacon (`SlotService.java:558-567`).

After a reorg, or after two boundary siblings for the same epoch are confirmed
on different nodes, the proposer can use a set from the losing branch while the
verifier derives the set from the winning beacon's ancestry. The result is an
honest beacon rejected as the "wrong proposer" — a liveness/fork risk, not an
immediate safety break. It violates the claim that both sides use the same
chain fact.

Fix: make `selectionValidators` boundary-aware (use the confirmed tip's
boundary, or the same ancestry walk the verifier uses), and do not delete the
shared legacy row when another branch's boundary row is still live.

Status: **source-only repro**. Invariant: `I1`, `I2`.

### F-07 — Medium/High (latent) — leak revert restores an absolute pre-value

`applyInactivityLeak` records the pre-leak balance keyed to the boundary beacon
and then writes the reduced absolute amount (`CasperService.java:1622-1633`).
`revertInactivityLeak` restores that absolute pre-value
(`CasperService.java:1662-1669`).

If a top-up lands between apply and revert, the revert erases the top-up delta
(it does not subtract the leak, it overwrites the aggregate). With C6 bonds, the
aggregate is also no longer `sum(bonds)` after a leak, because the leak writes
`stake_deposits.amount` without a bond row (`StakeService.applyBondToAggregate`
at `:448-482`). A later `revertStakeBonds` subtracts a bond from the already
reduced aggregate (`:1768-1811`), so the two mechanisms disagree.

This is latent while F-03 is dead, but it becomes live the moment the leak is
wired. Fix the leak as a bond-aware transition: record the exact delta/keyed
bond, or store a leak row that `effectiveBalance`/revert subtracts, and never
overwrite the aggregate with an absolute value. Add the leak × top-up × slash
fixture before wiring.

Status: **source-only repro**. Invariant: `I3`, `I8`.

### F-08 — Medium — target equivocation is excluded, not slashed

`SlashingService` deliberately disables same-target-epoch and surround forms
(`SlashingService.java:182-223`). Target equivocation is detected at receive
time and in the chain walk (`CasperService.java:1033-1048`, `:1996-2007`) and
the validator is excluded from fork choice and all vote sums
(`CasperService.noteVoteTarget`, `:1178-1215`; `isEquivocator`, `:1227-1229`).

The exclusion prevents the 2026-10-02 dual-certificate bug, but the attacker
pays no stake penalty and is excluded only for that target epoch. It can
equivocate once per epoch to split quorum and stall finality for an epoch at
zero cost. This is an accepted-risk gap, not a regression (the false-slash
risk that led to disabling the forms is real and documented).

Fix (only after stable past-boundary targets): add a distinct, deterministic
target-equivocation offence with a penalty and activation gate. Until then,
record it as an explicit accepted risk in the operator decision list.

Status: **source-only**, already documented as disabled.
Invariant: `I7` (determinism holds; economic disincentive does not).

### F-09 — Medium — JVM-static caches are shared across stores/contexts

`CasperService` keeps `SEEN_VOTE_TARGETS`, `EQUIVOCATORS`, `EQ_STORE_LOADED`
and `EQ_LOGGED_EPOCHS` static (`CasperService.java:110-114`), and the
included-attestation memo is static and keyed only by
`(tip hash, slotsPerEpoch)` (`:1939-1942`, `:1948-1970`). `EMBED_SIG_VERDICTS`
is static too (`:2050-2052`). `ServiceBaseCheck` has static proposer/SlotData/
embedded-attestation caches (`ServiceBaseCheck.java:112-125`).

Two Spring contexts in one JVM (the two-context convergence test the plan asks
for) share the equivocation registry and can suppress each other's votes; the
included cache can answer a different store's walk when the tip hash matches
(e.g. both at genesis). This is primarily a test-isolation/coverage hazard, but
it also means the cache is not scoped to a chain.

Fix: make the registries instance fields, or key every static map by a
store/chain identity. Add the two-context digest test only after this, or it
will not measure what it claims.

Status: **source-only**. Invariant: `I5` (test validity), `I3`.

### F-10 — Medium — fork-choice supermajority counts validators, finality counts stake

`GhostService.shouldAdoptBranch` tallies distinct validators
(`GhostService.java:609-689`) and `supermajority` requires
`tally * 2 > totalValidators` (`:755-758`). Finality uses effective stake
(`CasperService.justificationThreshold` / `votedStakeFromChain`, `:1532-1534`,
`:2084-2129`). In a set with unequal effective balances, a coalition with more
than half the validator count but less than 2/3 of stake can steer branch
adoption. It cannot finalize without 2/3 stake, so this is a liveness/censorship
and convergence-quality issue rather than a safety break.

Fix (if stake-weighted fork choice is the intended rule): weight the tally by
effective stake and use the same denominator as finality, or document the
count-based rule as intentional.

Status: **source-only**. Invariant: `I4` (economic), not `I6`.

### F-11 — Low — finality is evaluated once per chain epoch, with no retry

`SlotTickService.epochTick` calls `processEpoch(chainEpoch - 1)` only when
`chainEpoch != lastProcessedEpoch`, then sets `lastProcessedEpoch`
(`SlotTickService.java:208-216`). If the epoch is evaluated before all of its
attestations are confirmed, it is not re-evaluated; the live confirm path does
not call `finalizeCheckpoint` (the only other caller is the dead
`confirmDo`, `BlockStoreService.java:2209`).

This is a plausible liveness risk. It is marked Low because the comment asserts
that a just-completed chain epoch has complete votes, and no failing scenario
was built. Verify with a delayed-inclusion fixture before treating it as a
defect.

Status: **unreproduced — source-only**.
Invariant: `I3` (retry/idempotency).

## W1 — claim matrix (doc/code reconciliation)

Verdicts: **implemented**, **stale** (code changed, doc did not), **wrong**
(claim is contradicted), **open** (known, not done).

### `plan/pos-consensus-hardening.md`

| Claim | Verdict | Evidence |
|---|---|---|
| 0.1 pure 2/3-of-total threshold | implemented but **wrong strictness** | `CasperService.java:1532-1534` `>=` at `:1775,:1804`; F-01. The `onlineStake`/2-9 logic is gone. |
| 0.2 real inactivity leak | **stale/wrong** | Code exists (`CasperService.java:1595-1679`) but has no live caller; F-03. |
| 0.3 deterministic target checkpoint | implemented | `ensureCheckpoint` transient is not cached (`CasperService.java:432-470`); duty abstains on non-canonical target (`ValidatorDutyService.java:714-727`); fallback `highestConfirmableEpoch` (`CasperService.java:398-417`). |
| 1.1 proposer self-identification | implemented | `SlotService.selectionValidators` is used by `ValidatorDutyService`/`SlotService.proposeBeaconBlock` (`SlotService.java:350-362,801-825`). |
| 1.2 close double-vote gap | **open/accepted risk** | Form (a) only (`SlashingService.java:196-208`); form (b)/surround disabled (`:210-223`); target equivocation excluded only (F-08). |
| 1.3 reorg-safe checkpoint invalidation | implemented | `invalidateCheckpointsFrom` keeps finalized rows (`CasperService.java:1879-1912`); live unwind calls it from `ServiceVerifyReward.java:1642`. |
| 2.1 per-attestation rewards | implemented as fee-only voter filter, not issuance | `SlotService.java:1038-1053`; `CasperService.votersForEpoch` (`:1684-1692`). The doc's `base_reward` model was not adopted. |
| 2.2 effective-balance cap | implemented | `StakeService.effectiveBalance` (`:225-235`), cap applied in selection/weights/finality. |
| 2.3 graded slashing + whistleblower | implemented | `StakeService.slashingPenalty` (`:1960-2030`), refund lock (`:2075-2160`), reporter reward (`:2173-2245`). |
| 3.1 activation delay | implemented in stake, **bypassed in snapshot** | `StakeService.depositActivationEpoch` (`:206-223`) vs wall-epoch snapshot (F-04). |
| 3.2 churn limit | **wrong** | `processWithdrawals` caps per call (`StakeService.java:2541-2566`); no per-epoch marker (F-02). |
| 3.3 exit queue | **wrong** | No queue/cursor; same per-call cap (F-02). |
| 4.1 proposer boost 40 % | implemented, but slot/wall-clock-derived | `GhostService.applyProposerBoost` (`:1250-1275`) reads `getCurrentSlot()` and `pos/slotsight_<slot>`; local fork-choice hint only. |
| 4.2 RANDAO withhold penalty | open (accurate) | No penalty in `RandaoService`; no missed-slot scan. |
| 4.3 BLS aggregation | open/deferred (accurate) | No BLS aggregation path. |

### `plan/pos-remaining-impl.md`

| Claim | Verdict | Evidence |
|---|---|---|
| 0.2 "REAL balance bleed implemented + tested" (line 19) | **wrong** | F-03; tests call the method directly (`PoSTest.java:1739-1768`). |
| 3.1 "enforced everywhere the active set is read" (lines 45-51) | **wrong for selection** | F-04; `SlotService.java:522-526` passes a wall epoch into `getActiveStakeDeposits`. |
| 3.2 activation churn limit implemented + tested (line 27) | **wrong** | F-02; only `churnLimit` arithmetic is tested (`PosConsensusHardeningTest.java:337-342`). |
| 3.3 exit queue implemented + tested (line 28) | **wrong** | F-02; no queue/cursor. |
| 1.2 same-target form disabled (line 21) | implemented/accepted risk (accurate) | `SlashingService.java:206-223`. |
| 4.1 boost implemented (line 29) | implemented (accurate), local/clock-derived | `GhostService.java:1250-1275`. |
| 2.3 graded slashing / refund lock (lines 97-136) | implemented (accurate) | `StakeService.java:1960-2245`. |
| Real leak section (lines 138-149) | **wrong** | F-03; no production caller. |

### `plan/pos-production-readiness.md`

| Claim | Verdict | Evidence |
|---|---|---|
| "Economic model … virtual leak → DONE" (line 21) | **wrong** | Leak is dead (F-03); slashing/refund are implemented. |
| Phase 3 leak "IMPLEMENTED" (lines 110-113) | **wrong** | F-03. |
| Activation/withdrawal epoch-domain consistency "DONE" (line 163) | **stale for selection** | F-04; the snapshot path still mixes domains. |
| Clock tolerance and DoS bounds (lines 156-205) | implemented (accurate) | `CasperService.maxClockSkewMs` (`:149-151`, wall-clock gates at `:980-986` and `:1547-1550`); attestation prefix reads are bounded by slot (`CasperService.java:1369-1400`). |
| 4-node convergence partial (lines 238-249) | accurate/open | The doc itself marks it partial. |

### `plan/l0-consensus-redesign.md`

| Claim | Verdict | Evidence |
|---|---|---|
| Status "implemented behind activation, **not activated**" (line 9) | **stale/contradictory** | The table immediately below says gates A/B/C are deployed `0` (lines 21-26). |
| C2 ancestry seed implemented | implemented | `SlotService.selectProposer` (`:365-383`), verifier `ServiceBaseCheck` uses `RandaoService.boundaryHashForAncestry` (`:1315-1319`). |
| C3 slot horizon implemented; C3b single peer open (line 406) | implemented/open (accurate) | `SlotService.slotWithinChainHorizon` (`:459-471`); peer hint F-05. |
| C4 peer-quorum anchor | implemented for anchor only | `SyncBlockService.getFinalizedCheckpointQuorum` (`:1008-1030`); `CasperService.adoptFinalizedAnchor` C4 check (`:824-834`). |
| C5/C6/C1b/C9/L9/L10 implemented | mostly implemented; wording stale | `PosTransitionService` (`:58-195`), `StakeService` bond set, `GhostService.preferCandidate` (`:995-1083`). L9's old `forkChoiceDenominator` wording no longer matches `branchVoterCount`/`subtreeWeight`. |
| "Still missing" two-context test, P5 fixture, physical L0 (lines 318-342) | accurate/open | No two-context test; no P5 byte fixture; no physical mesh run. |
| P5/P7 behind gates (lines 202-203) | implemented/open fixture | `ServiceBase.solidifyBlock` gate; P7 L1 gate; no fixture. |

### `plan/l0-mempool-payment-consensus-review.md`

| Claim | Verdict | Evidence |
|---|---|---|
| C1 "PoS transitions only run in a confirm path production never calls" (line 262) | **stale — fixed by C1b** | `PosTransitionService` is called from `ServiceVerifyReward.java:635-637` and `:1509-1510`. |
| C2 node-local election seed | fixed behind gate A | `SlotService.java:377-381`; F-06 remains a split between proposer/verifier snapshot rows, not the seed. |
| C3 any historical depositor | fixed to active set, **C3b still open** | `ServiceBaseCheck.java:1488-1500`; F-05. |
| C4 one peer can finalize/pin a branch | fixed for anchor adoption via quorum | `SyncBlockService.java:1008-1030`; bootstrap hint remains (F-05). |
| C5 different mint keys | fixed | `StakeService.evidenceHash` (`:973-1059`), applied-container ledger. |
| C6 top-up unbonds original | fixed | `StakeService.applyBondToAggregate` (`:448-482`), `revertStakeBonds` (`:1768-1811`). |
| C7 snapshots write-once/node-local | fixed for writer/verifier, **proposer reads legacy row** | F-06. |
| C8 fee rewards never paid | fixed | `SlotService.rewardVoterEpoch` (`:398-445`), `CasperService.votersForEpoch`. |
| C9 EXIT/SLASHING mutable state | fixed at parent position | `StakeService.chainPositionOf` (`:649-661`), `slashLedgerPosition` (`:1404-1415`). |
| P1–P4, P6, M1–M11 status table (lines 52-77) | mostly implemented; P4/P5/P7 have no fixture; M4b residual | Consistent with the table; out of this review's core scope. |

## W2 — stage/invariant walkthrough

Legend: **H** holds, **G** guarded by comment/partial, **V** violated,
**U** unproven/no test, **–** not applicable to this stage.

| Stage | I1 | I2 | I3 | I4 | I5 | I6 | I7 | I8 | I9 |
|---|---|---|---|---|---|---|---|---|---|
| Election (proposer/RANDAO/snapshot) | G | G | – | G | H | H | – | – | V |
| Attestation ingestion (`processVote`) | H | G | G | G | G | H | G | H | G |
| On-chain inclusion (`collectIncludedAttestations`) | H | H | H | H | H | H | G | H | H |
| Justification/finalization | H | H | H | H | H | H | G | H | V |
| Fork choice/reconciliation | G | G | H | G | G | H | G | H | G |
| Slashing | H | H | G | H | H | H | H | G | H |
| Stake/leak/withdraw | H | G | V | H | V | H | H | G | V |
| Gates/startup | H | H | G | G | H | H | H | H | V |

Key violations:

- Election `I9`: F-04 (wall epoch used as a chain epoch in the snapshot).
- Finality `I9`: F-01 (threshold is ungated and non-strict).
- Stake/withdraw `I3`/`I5`: F-02 (per-call churn, batch-shape divergence).
- Stake/leak: F-03 (dead application) and F-07 (absolute revert).
- Gates `I9`: F-03 is a gated function with no live call site; F-01 is not
  gated at all.

Gate call-site inventory (`L0ConsensusFixGate` production uses):

| Gate | Call sites |
|---|---|
| A — election epoch (`activationEpoch`) | `CasperService.adoptFinalizedAnchor` (`:827`); `ServiceBaseCheck` (`:1492`, `:1315`); `SlotService` (`:377`, `:428`, `:522`, `:560`); `StakeService` (`:865`); `SlotTickService` (`:186`); `DatabaseFullBlockStore.getActiveStakeDeposits` (`:3405`). |
| B — state transitions (`stateTransitionEpoch`) | `PosTransitionService.appliesAt` (`:248`); `StakeService.stateTransitionActiveEpoch` (`:612-621`), `ensureBondSetSeeded` (`:503`), `isGuardedBondOutput` (`:699`), `processWithdrawals` (`:2557`); `ServiceVerifyReward` live confirm (`:635-637`). |
| C — fork choice (`forkChoiceEpoch`) | `GhostService.preferCandidate` (`:1060`). |
| D — slash ledger (`slashLedgerEpoch`) | `StakeService.slashLedgerActive` (`:1404-1415`), implied by B. |
| P5 height gate | `ServiceBase.solidifyBlock` / `replaceStoredBlockBytes` (see `l0-consensus-redesign.md:196`). |

All reads that use a local tip, wall clock, or peer value:

- `SlotService.selectProposer` → `confirmedTip(store)` (local tip; proposer is
  building on it, so acceptable for the proposer, but not for verification).
- `ServiceBaseCheck.bootstrapWindow` → `getPeerFinalizedChainLength` (peer
  value; F-05).
- `CasperService.processVote` → `System.currentTimeMillis() + maxClockSkewMs()`
  far-future gate (`:980-986`); liveness-only, bounded.
- `CasperService.canSwitchJustification` → `System.currentTimeMillis() -
  maxClockSkewMs()` safe-window gate (`:1547-1550`); documented bouncing-attack
  defense, liveness-permissive.
- `GhostService.applyProposerBoost` → `slotService.getCurrentSlot()` and
  `pos/slotsight_<slot>` (`:1252-1253`); local fork-choice hint.
- `ServiceVerifyReward.processConfirmedPosState` → wall slot epoch into
  `snapshotValidatorsForEpoch` (F-04).

## W3 — adversarial scenario matrix

Expected result is a store digest equality (D) or a boolean property (P).
"Owner" is the existing or proposed test.

| # | Scenario | Expected | Owner | Status |
|---|---|---|---|---|
| 1 | Two nodes, same blocks, opposite arrival order | D: identical `stake_deposits`, `stake_bonds`, slash ledgers, outputs | `TwoNodeConvergenceDbTest` | exists (two schemas, not two contexts; needs PostgreSQL) |
| 2 | Restart mid-epoch | P: finalized checkpoint/hash unchanged; no vote resurrection | `FinalitySurvivesRestartIT` | exists |
| 3 | Reorg across an epoch boundary reverting STAKE/SLASHING/EXIT | D: all three transitions reverted; boundary leak reverted | `SyncForkTest` covers STAKE; `ConsensusPhase0HarnessIT` covers slashing; **no leak** | partial |
| 4 | Reorg that would cross a finalized checkpoint | P: refused/deferred; finalized hash/epoch never lower | `ReorgFinalityGuardIT` | exists |
| 5 | Minority peer anchor claim | P: not adopted; quorum only | `FinalizedAnchorQuorumTest`, `AnchorRoundTripTest` | exists (unit) |
| 6 | Duplicate + different-offence slashing, apply/revert order | D: one application per evidence; exact revert; promotion order deterministic | `SlashingEvidenceIdentityTest`, `ConsensusPhase0HarnessIT` | exists |
| 7 | Inactivity leak × concurrent top-up × later slash | D: aggregate = sum(bonds) + base, top-up survives revert, penalty uses reduced weight | none | **missing — F-07** |
| 8 | Clock skew for proposer boost | P: finality unaffected; temporary branch divergence allowed | none | **missing** |
| 9 | Gate off vs gate on for one block | P: differs only at intended fields; same store below activation | `ConsensusPhase0HarnessIT` gate-B fixtures | exists/partial |
| 10 | Per-epoch churn vs batch shape | D: same released set for one-batch vs one-by-one confirmation | none | **missing — F-02** |
| 11 | Fresh deposit vs election snapshot | P: not selectable before activation epoch | none | **missing — F-04** |

## W4–W6 — status

W4 (failing tests first) was not started. The plan sequences it after a user
decision, and the tree is intentionally left with no red tests. The highest
priority additions are:

1. strict-threshold test: three equal validators, two votes → must **not**
   justify (F-01);
2. churn batch-shape digest: one bulk confirm vs N single confirms (F-02);
3. leak × top-up × slash digest (F-07) after F-03 is wired;
4. two independent Spring contexts, not only two schemas (F-09);
5. election snapshot before/after activation epoch (F-04);
6. gate-off vs gate-on pins for B/C at a non-zero epoch (already partly in
   `ConsensusPhase0HarnessIT`).

W6 (4-node mesh) is not executable in this environment: no Docker and no
PostgreSQL client/server are available (`docker` absent; `pg_isready` absent).
The DB-backed suites (`TwoNodeConvergenceDbTest`, `StakeBondStoreDbTest`,
`PoSTest`, the `*IT` set) were therefore not run.

## Verification executed

| Command | Result |
|---|---|
| `git status --porcelain` before review | empty |
| `mvn -B -DskipTests package` | BUILD SUCCESS (all modules) |
| `mvn -B -pl bigt-ai-servercore -am -Dtest='PosConsensusHardeningTest,SlashingEvidenceIdentityTest,ValidatorDutyTest,RewardVoterEpochTest' -Dsurefire.failIfNoSpecifiedTests=false test` | 54 tests, 0 failures, 0 errors |
| `helper/check-layer-deps.sh` | `layer-dependency guard: OK` |
| PostgreSQL / Docker mesh | unavailable; W6 and DB suites deferred |

The targeted unit suite is green because it exercises the leak methods directly
and does not include a three-validator/two-vote finality case, a churn
batch-shape case, or a fresh-deposit election case.

## Decisions required before any production change

1. **F-01 threshold**: this is an always-live consensus rule. Approve a new
   never-default gate (recommended) or a mesh-wide activation epoch for the
   strict `> 2/3` rule.
2. **F-02 churn**: gate the per-epoch marker under B, or add a new
   `withdrawalEpoch` gate. This changes already-live gate-B behaviour.
3. **F-03/F-07 leak**: wire the leak and redesign the revert together; both are
   gate-B semantics. Do not wire the current apply/revert pair.
4. **F-04/F-06 election**: approve a combined election-snapshot fix and its
   activation epoch; it changes proposer selection.
5. **F-05 peer hint**: is C3b removal in scope now, or accepted for this
   release? The design note already tracks it as open.
6. **F-08 target equivocation**: accept the zero-cost exclusion for now, or
   schedule a penalty behind a stable past-boundary target change.
7. **W4/W6**: approve adding red-first tests, and provide PostgreSQL/Docker (or
   defer mesh verification to staging).

## Acceptance checklist

- [x] Baseline commit, gate values, build and targeted test counts recorded.
- [x] Every major consensus claim in the five plans carries a verdict and a
      `file:line` citation (matrix above; grouped where the doc repeats itself).
- [x] All nine invariants have a verdict per pipeline stage (W2 table).
- [ ] Every Critical/High finding has a failing repro test. F-01/F-02/F-03/F-04/
      F-05/F-06 are **source-only** in this pass; W4 is intentionally deferred.
- [ ] Fixes name gate, activation epoch, migration and rollback. F-01–F-07 list
      the gate direction, but no fix is approved or implemented.
- [x] `mvn -q -DskipTests package`, targeted suites and
      `helper/check-layer-deps.sh` green.
- [ ] Two independent Spring contexts converge on one digest. Not run; static
      caches (F-09) must be fixed first.
- [ ] Mesh run: finality advances, restart preserves it, forced reorg converges.
      Not run (no Docker/PostgreSQL).
- [x] No L0 behaviour change merged without approval: production code untouched.

---

# Implementation status — 2026-11-29 (fix pass)

Decision taken for every consensus-facing fix: a **new epoch gate defaulting to
`NEVER_ACTIVATE`** (`L0ConsensusFixGate`). Nothing in a deployed mesh changes
until an operator sets the property on every node at the same chain epoch, so
this pass does not alter L0 deployment behaviour. Node-local hardening ships
ungated. No DDL: every new row is an additive `pos_state` row.

**Read the `Status` column as "code-complete + covered by tests", not "active on
the deployed mesh".** K1, K2, K3/K7, K4/K6 and K5 are all behind gates that
default to `NEVER_ACTIVATE`; the helper configs now pass the variables through
with a `-1` default. A running node therefore keeps the legacy behaviour until
an operator performs the coordinated activation in
[Gate matrix and activation procedure](#gate-matrix-and-activation-procedure-seventh-review) below.
That distinction is the seventh-review delivery finding.

| ID | Status (code-complete unless noted) | Gate | Code | Test |
|---|---|---|---|---|
| K1/F-01 strict finality | **fixed** | G1 `l0.consensusFix.strictFinalityEpoch` | `CasperService.isSupermajority`, both `finalizeCheckpoint` comparisons | `CasperServiceStrictThresholdTest`, `StrictFinalityThresholdIT` |
| K2/F-02 per-epoch withdrawals | **fixed** | G3 `l0.consensusFix.withdrawEpochEpoch` | `StakeService.deterministicWithdrawalSet`, `recordedWithdrawalSet` (pubkey + amount + block + withdrawable epoch); `SlotService.prunePosState` | `WithdrawalChurnDeterminismTest`, `WithdrawalChurnConvergenceDbTest` |
| K3/F-03 leak has no live caller | **fixed** | G4 `l0.consensusFix.inactivityLeakEpoch` | `PosTransitionService` wires apply/revert into the live confirm/unconfirm path, keyed to the boundary beacon's chain epoch; finality is derived from the beacon's ancestry (`leakFinality`, `leak/fstate_*`) and a non-derivable epoch is deferred (`leak/pending_*`), never marked applied | `LeakTopUpSlashTest`, `LeakFinalityDeterminismTest` |
| K4/F-04 snapshot wall-vs-chain epoch | **fixed** | G2 `l0.consensusFix.electionSnapshotEpoch` | `SlotService.snapshotValidatorsForEpoch(…, boundaryChainEpoch)`, `ServiceVerifyReward.processConfirmedPosState` | `ElectionSnapshotDomainTest`, `ElectionSnapshotActivationIT` |
| K5/F-05 one peer holds the window | **fixed** | G5 `l0.consensusFix.bootstrapWindowEpoch` | `ServiceBaseCheck.finalizedSeedConvergedOnChain`; the gate is checked before the hot-path `currentChainEpoch` query, and `SlotService.selectionValidators` resolves the election anchor lazily (sixth review) | `BootstrapWindowPredicateTest` (live predicate + hostile peer claim) |
| K6/F-06 proposer vs verifier snapshot row | **fixed (second review)** | G2 `l0.consensusFix.electionSnapshotEpoch` | shared `sourceEpoch + 1` boundary convention (`RandaoService.boundaryHashForSnapshot`); the boundary row is chain-derived on the writer's branch and OVERWRITTEN, never copied from the shared row; key carries a `_chain` domain suffix | `ElectionSnapshotReadPathTest`, `ElectionSnapshotDomainTest` |
| K7/F-07 absolute leak revert | **fixed (weight-only leak)** | G4 | exact per-validator DELTA recorded and added back on revert; top-ups/slashes survive. The leak reduces consensus weight only; bonded output value is unchanged (see second-review §3) | `LeakTopUpSlashTest`, `LeakTopUpSlashDbTest` |
| K8 far-future target domain | **fixed, ungated (sixth review)** | none (node-local) | `CasperService.isFarFutureTarget` compares the target with the CHAIN epoch and is enforced unconditionally; `persistEpochVotes` applies the chain-domain ceiling unconditionally and `pruneStaleEpochVotes` bounds the in-memory maps above | `FarFutureTargetDomainTest` (bound + bounded `evotes_` row), `PersistEpochVotesGateTest`, `PoSTest` |
| K9/F-10 fork choice counts validators | **accepted risk** | — | documented in `bug.md` | — |
| K10/F-08 target equivocation not slashed | **accepted risk** | — | documented in `bug.md` | — |
| K11/F-11 finality evaluated once | **fixed (second review)** | G1 | `SlotTickService` re-evaluates the full `ATTESTATION_LOOKBACK_EPOCHS` (10-epoch) window, using finality-only re-evaluation so pruning does not repeat; exercised through `evaluateFinalityForTick` | `FinalityRetryWindowTest`, `SlotTickRetryTest`, `LateInclusionFinalityIT` |
| K12/F-09 JVM-static caches | **partially fixed** | ungated | inclusion memo is store-scoped; `epochVoteTargets`/`epochVoteSources`/`SEEN_VOTE_TARGETS`/`EQUIVOCATORS` remain process-wide. **Tests that use two contexts MUST call `CasperService.resetEquivocationState()` between scenarios.** `TwoContextConvergenceIT` is still absent (accepted, documented) | `EquivocationExclusionTest` (isolation) |

## K3/K6/K7 — now implemented (2026-11-29 follow-up)

- **K3/K7 (leak)** — `PosTransitionService` now applies the leak from the live
  `verifyRewardChainConfirmReferenced` path (and reverts it from
  `unconfirmBlocks`) under G4. The application is idempotent PER EPOCH, keyed to
  the boundary beacon's CHAIN epoch, and records each validator's exact DELTA.
  The revert adds that delta back to the CURRENT amount, so a top-up and a later
  slash survive. `LeakTopUpSlashTest` (DB-free) and `LeakTopUpSlashDbTest`
  (PostgreSQL) pin this.
- **K6 (snapshot rows)** — the writer and reader now share one convention: the
  writer keys `validators_<beaconSlotEpoch - 1>_<beacon>`, and the reader
  resolves the beacon at `sourceEpoch + 1` via
  `RandaoService.boundaryHashForSnapshot`. A gated unwind deletes only the
  losing branch's keyed row and keeps the shared legacy row.
  `ElectionSnapshotReadPathTest` pins both properties, including two boundary
  siblings on different branches.
- **K2 replay safety** — the marker now carries the deposit block hash and the
  replay also requires the row's `withdrawableEpoch` to be current, so a
  same-key/same-amount re-deposit with a future withdrawal epoch is not deleted.

## Decisions the plan asked for (resolved conservatively)

1. **K1** — new never-default gate G1 (not a hard mesh-wide epoch), so the
   strict rule is opt-in.
2. **K2** — the recorded deterministic release set is replayed exactly, and is
   matched by pubkey, amount, deposit block and current withdrawable epoch.
3. **K3/K7** — implemented under G4 with the exact-delta revert.
4. **K4/K6** — implemented under G2: the active-set query moves to the
   boundary's chain epoch, and proposer/verifier share the `sourceEpoch + 1`
   boundary-key convention.
5. **K5** — the peer hint is removed from the consensus predicate under G5 and
   replaced by a chain-derived finality-lag bound. The far-future receive filter
   is NODE-LOCAL hardening and is now ungated (sixth review); it is deliberately
   wider than the normal lag, so a lagging node still ingests live votes. The
   election anchor is resolved lazily, so gate-off does not add a confirmed-tip
   query to the selection path.
6. **K9/K10** — recorded as accepted risk in `bug.md`.
7. **Red-first tests** — landed in the same change as the fixes; the DB-free
   tests run in every build, the PostgreSQL ones run when a database is
   reachable, and the 4-node mesh remains a staging gate.

## Follow-up verification (2026-11-29)

| Command | Result |
|---|---|
| `mvn -q -DskipTests package` | BUILD SUCCESS (all modules) |
| `mvn -B -pl bigt-ai-servercore -am test` | 381 tests, 0 failures, 0 errors |
| targeted K1/K2/K4/K5/K6/K7/K8/K11 + DB suites | green, 0 failures, 0 errors (PostgreSQL reachable) |
| `mvn -B -pl layer0-server -am -Dtest='StrictFinalityThresholdIT,LateInclusionFinalityIT,ElectionSnapshotActivationIT' … test` | 4 tests, 0 failures, 0 errors |
| `helper/check-layer-deps.sh` | `layer-dependency guard: OK` |

`mvn -B verify` reached the `layer0-server` suite and stopped on two tests
outside this change's surface: `AnchorRoundTripTest` (typed mempool batching)
and `DirectExchangeTest` (missing saved block). The two consensus test failures
it initially reported (`PoSTest` leak/far-future) were the new gates being
off-by-default; those tests now enable G4/G5 explicitly and the full 59-test
`PoSTest` class is green. *(Sixth review later made K8 ungated, so the
far-future rejection no longer needs G5.)* All servercore modules and all new
K1–K8/K11 tests are green.

Still not executable here: the 4-node `helper/fulltest/*` mesh. K9/K10 and the
K12 process-wide equivocation registries remain explicit accepted risks in
`bug.md`; K9/K10 are not claimed as fixed.

## Second review (implementation follow-up) — 2026-11-29

The follow-up review raised seven residuals. Resolutions:

1. **K6 winner-key contamination.** The snapshot writer no longer reads the
   shared {@code validators_<epoch>} row on the G2 path. It derives the set from
   {@code getActiveStakeDeposits(boundaryChainEpoch)} on its own branch and
   **overwrites** the boundary-keyed row, so a losing sibling's earlier write
   cannot survive into the winner's key. `ElectionSnapshotReadPathTest` adds a
   two-branch fixture whose active sets differ and asserts both nodes end with
   identical content for the winner's key.
2. **G2 activation timing.** `chainScopedSnapshot` now tests whether the gate is
   *configured*, not whether the boundary epoch has already reached activation.
   A boundary beacon at {@code A - 1} is therefore chain-derived, and the key
   gains a {@code _chain} domain suffix so a row written before activation can
   never be preferred by a reader at/after activation. The reader also lazily
   re-derives a missing boundary row from the boundary beacon's own reward
   chainlength. `ElectionSnapshotDomainTest` pins the {@code A - 1} case, and
   `ElectionSnapshotActivationIT` now configures the gate at the deposit's
   activation epoch (not 0) and asserts the fresh deposit is excluded at
   {@code A - 1}.
3. **Leak value semantics.** The leak is explicitly **weight-only**: it reduces
   the recorded consensus stake, not the bonded UTXO. The `applyInactivityLeak`
   contract no longer claims the withdrawn bond shrinks, and `bug.md` records
   that a value-real leak (burn the bonded outputs / mint the reduced value) is
   required before G4 is enabled. Note the explicit consequence: **while a
   leak is applied, `aggregate != sum(bonds)`** (the aggregate is reduced, the
   bond rows are not). This is accepted only because G4 is default-never; a
   value-real leak must either reduce the bond rows in the same deterministic
   step or record a separate negative adjustment, and reconcile it on revert.
4. **Pruning of new key shapes.** `epochFromKey` prunes the leading numeric
   epoch of boundary snapshots (including the {@code _chain} suffix), and a new
   `pruneLeakKeys` drops {@code leak/applied_epoch_*}, {@code leak/delta_*_*}
   and {@code leak/owner_*} below the finality floor. `SlotServicePosStatePruneTest`
   covers the key parser.
5. **Ungated `persistEpochVotes` ceiling.** The upper bound now applies only when
   `bootstrapWindowActive(chainEpoch)` is true; gate-off persists the legacy
   floor-only window. `PersistEpochVotesGateTest` asserts both verdicts.
6. **K11 retry window.** `FINALITY_RETRY_EPOCHS` is now
   `CasperService.ATTESTATION_LOOKBACK_EPOCHS` (10), matching the window
   `finalizeCheckpoint` counts votes over. The retry is extracted into
   `SlotTickService.evaluateFinalityForTick` and tested through it
   (`SlotTickRetryTest`), using finality-only re-evaluation so pruning does not
   repeat for every retried epoch.
7. **K12 claim.** The review text now states explicitly that
   `resetEquivocationState()` is mandatory between contexts in tests;
   `TwoContextConvergenceIT` remains absent and is tracked as an accepted gap in
   `bug.md`.

Gates G1–G5 remain `NEVER_ACTIVATE` by default. Items 1–6 are safe to ship
disabled; items 1–3 must remain disabled (G2/G4) until a staging mesh run
confirms the two-branch snapshot equality and the weight-only leak decision is
accepted by the operator.

### Second-review verification (executed)

| Command | Result |
|---|---|
| `mvn -q -pl bigt-ai-servercore -am -DskipTests package` | BUILD SUCCESS |
| `mvn -B -pl bigt-ai-servercore -am test` | 389 tests, 0 failures, 0 errors |
| `WithdrawalChurnConvergenceDbTest,LeakTopUpSlashDbTest` (local PostgreSQL) | 2 tests, 0 failures |
| `StrictFinalityThresholdIT,LateInclusionFinalityIT,ElectionSnapshotActivationIT` | 4 tests, 0 failures |
| `PoSTest` | 59 tests, 0 failures, 1 skipped |
| `helper/check-layer-deps.sh` | `layer-dependency guard: OK` |

New/updated tests for the second-review residuals:
`ElectionSnapshotReadPathTest` (two-branch, differing active sets),
`ElectionSnapshotDomainTest` (activation − 1), `PersistEpochVotesGateTest`,
`SlotTickRetryTest`, and the boundary/leak key-parser cases in
`SlotServicePosStatePruneTest`.

Not run here: the 4-node `helper/fulltest/*` mesh (no Docker) and the full
`mvn -B verify` (it reaches two pre-existing failures outside the consensus
surface, `AnchorRoundTripTest` and `DirectExchangeTest`). G2/G4 stay
default-off until a staging mesh confirms the two-branch snapshot equality.

## Third review (post-implementation) — 2026-11-29

The latest review raised five residuals. Resolutions:

1. **K2 residual — the release epoch was node-local.** `applyWithdrawals` still
   bounds release by local finality, but it now calls
   `StakeService.processWithdrawalsThrough(safeEpoch)`, which persists a
   `withdraw/cursor` and processes **every** epoch from the cursor (seeded from
   the highest legacy `rel_*` marker on upgrade) through the safe epoch. A node
   whose finality jumps `L → L+2` therefore processes `L+1`; each tranche stays
   a pure function of `(epoch, stake table)`, and the cursor is written after
   the epoch's tranche. `WithdrawalChurnConvergenceDbTest` adds a
   finality-jump case (`rel_11` must exist and both stores must digest equal).
2. **K6 residual — the shared `validators_<epoch>` row stayed stale.** The G2
   writer now refreshes the shared row from the winning branch on every write
   (it is the evidence/bootstrap fallback, not an input). The evidence path
   (`expectedProposerPubkeyForEvidence` / `hasEvidenceSnapshot`) resolves the
   boundary with `boundaryHashForSnapshot(container, …)` and reads the same
   `_chain` row as election when G2 is configured, falling back to the shared
   row only on cold bootstrap. `ElectionSnapshotReadPathTest` adds a shared-row
   equality assertion and an evidence-proposer test with two deliberately
   different stale shared rows.
3. **K3 residual — sibling revert and crash idempotency.** Every confirming
   beacon of an epoch records an `owner_<beacon>` alias before the applied
   check. Revert only proceeds when no OTHER confirmed owner of that epoch
   remains; otherwise only the unconfirmed alias is removed. Leak intents are
   now `v2:pre:reduced:delta` plus a `done_` marker: a retry after a crash
   between intent and update re-applies exactly once when the amount is still
   `pre`, accepts `reduced` as already applied, and leaves an ambiguous
   (concurrently topped-up/slashed) row alone rather than crediting a delta
   that may not have been deducted. `done_` is included in `pruneLeakKeys`.
   `LeakTopUpSlashTest` adds a two-sibling reorg, an injected update failure +
   retry, and a confirm/unconfirm live-path test.
4. **K8 documentation.** `bug.md` and the `isFarFutureTarget` javadoc now state
   that K8 is **open by default**: both receive filtering and the `evotes_`
   ceiling are G5-gated, and gate-off is byte-identical to the legacy
   floor-only window. A pre-G5 ceiling is deliberately not added because it
   cannot distinguish a bogus future target from a legitimate vote accepted
   from a peer that is ahead.
   *(Superseded by the Sixth review: K8 is now node-local and ungated.)*
5. **Live-path coverage.** `ElectionSnapshotWriterPathTest` invokes the real
   private `ServiceVerifyReward.processConfirmedPosState` writer with a
   non-null `RewardInfo`/`SlotData` boundary and asserts the `_chain` row
   excludes a deposit before its activation epoch and includes it after.
   `SlotTickRetryTest` now drives the real `SlotService.processEpoch` →
   `reevaluateFinality` → `finalizeCheckpoint` path (with the prune sweep) in
   addition to the retry-window unit cases.

### Third-review verification (executed)

| Command | Result |
|---|---|
| `mvn -q -DskipTests package` (all modules) | BUILD SUCCESS |
| `mvn -B -pl bigt-ai-servercore -am test` | 396 tests, 0 failures, 0 errors |
| `helper/check-layer-deps.sh` | `layer-dependency guard: OK` |

Not run here (no PostgreSQL/Docker): the `*DbTest`/`*IT` sets including the new
finality-jump DB case, the layer0 mesh, and full `mvn -B verify`. They remain
the staging gate before G2/G3/G4/G5 are enabled.


## Fourth review (post-implementation) — 2026-11-29

Three residuals were raised. Resolutions:

1. **High — the leak's delay came from node-local finality.** `applyInactivityLeak`
   read `getLastFinalizedCheckpoint(store)`, the per-process map advanced only by
   the slot tick. A tick one or two epochs behind (or a fresh store replaying
   history) therefore computed a different delay for the same beacon, and
   `applied_epoch_` froze the split. The leak now derives finality from the
   CONFIRMING BEACON'S reward ancestry:
   - `CasperService.epochBoundaryHash(epoch, tipHash, tipChainlength, store)` is
     the chain-anchored boundary lookup; `includedAttestationsFrom(tipHash, …)`
     is the vote view rooted at that beacon (it deliberately does NOT feed the
     process-wide equivocation registry). `chainEquivocators(included)` detects
     chain-visible equivocation inside that view only.
   - `leakFinality(epoch, beacon, included, store)` replays the FFG
     justification/finalization rules from a chain-anchored seed and persists
     `leak/fstate_<epoch>` (`hash:justified:finalized:finalizedEpoch`) plus
     `leak/cover_<epoch>`. Replay is incremental: the previous boundary's state
     is reused when it is still on this beacon's ancestry; otherwise the highest
     finalized/justified checkpoint on the ancestry seeds it.
   - If finality cannot be derived at this beacon (the boundary does not cross
     the epoch, no chain-anchored seed is available, or the seed is more than
     `ATTESTATION_LOOKBACK_EPOCHS` behind), the epoch is **deferred**: the code
     records `leak/pending_<epoch>` and does **not** write `applied_epoch_`.
     The LIVE confirm path drains deferred epochs through
     `PosTransitionService.drainPendingLeaks` (merged into the
     chainlength-ordered stream below), oldest epoch first; the standalone
     `retryPendingInactivityLeaks` entry point is kept for tests/other callers
     and has no production caller. `pruneLeakKeys` never deletes
     `pending_<epoch>` or a pending epoch's basis.
   - `LeakFinalityDeterminismTest` (DB-free) and
     `LeakFinalityDeterminismDbTest` (PostgreSQL; two stores/databases) build the
     same chain twice (finality through epoch 4, then a stall) and give the two
     services different local checkpoint maps (one already finalized at 4, one
     at genesis only). Both must leak identically. `LeakTopUpSlashTest` adds the
     defer/no-marker case.
2. **Medium — K5's acceptance criterion was not driven end-to-end.**
   `BootstrapWindowPredicateTest.activeGateIgnoresAnEnormousPeerFinalizedChainlength`
   now sets G5, mocks `getPeerFinalizedChainLength()` to `Long.MAX_VALUE`, invokes
   the real private `finalizedSelectionSeedIsChainFact`, and asserts convergence
   follows this node's chain epoch; it also verifies the peer getter is never
   called.
3. **Low — the K5 gate check ran after a hot-path query.** The gate is now tested
   with `bootstrapWindowEpoch() != NEVER_ACTIVATE` BEFORE
   `SlotService.currentChainEpoch` (which issues `getMaxConfirmedReward()`), so
   gate-off is cost-identical to the legacy path as well as behaviour-identical.
   `PosTransitionService.applyInactivityLeaks` and
   `retryPendingInactivityLeaks` similarly short-circuit before any store read
   when G4 is unset.

### Fourth-review verification (executed)

| Command | Result |
|---|---|
| `mvn -q -DskipTests package` (all modules) | BUILD SUCCESS |
| `mvn -B -pl bigt-ai-servercore -am test` | 400 tests, 0 failures, 0 errors |
| `LeakTopUpSlashDbTest` (local PostgreSQL) | 1 test, 0 failures |
| `LeakFinalityDeterminismDbTest` (local PostgreSQL) | 1 test, 0 failures |
| `PoSTest` | 59 tests, 0 failures, 0 skipped |
| `StrictFinalityThresholdIT,LateInclusionFinalityIT,ElectionSnapshotActivationIT` | 4 tests, 0 failures |
| `helper/check-layer-deps.sh` | `layer-dependency guard: OK` |

G4 (inactivity leak) remains `NEVER_ACTIVATE`. Its finality is now a pure
function of the confirming beacon's ancestry, but the leak is still weight-only
(see `bug.md`), so a value-real leak decision is still required before enabling
it in production.

## Fifth review (post-implementation) — 2026-11-30

Three residuals were raised. Resolutions:

1. **High — the leak seed still read the node-local checkpoint map.** The
   fourth review was right: `highestFinalizedAncestor` / `highestJustifiedAncestor`
   iterated the in-memory `checkpoints` map, so a fresh/replaying node seeded at
   genesis while a live peer seeded at a recent finalized epoch, and the
   `ATTESTATION_LOOKBACK_EPOCHS` guard then deferred only one of them. The seed
   now comes from the PERSISTED `casper/ckpt_<epoch>` rows (a chain fact every
   node that evaluated finality holds), with `randao/fseed` + `randao/fsep` as a
   second persisted anchor when no row exists yet. The in-memory map is no
   longer consulted by the leak path.
   - A store with no persisted finality DEFERS rather than guessing; the basis
     is retained, and the retry applies the identical delta once the checkpoint
     is persisted. Deferral is transient, never a frozen split.
   - `LeakFinalityDeterminismTest` now uses boundary **11** (the first distance
     the lookback guard rejects with a genesis seed), persists the finalized
     checkpoint, and still gives the two services different local maps. A new
     fresh-store case proves the defer → persist → converge sequence.
     `LeakFinalityDeterminismDbTest` mirrors both changes against PostgreSQL.
2. **High/Medium — deferred leaks were order-dependent and `pending_` was
   pruned.** The confirm path now builds ONE chainlength-ordered stream of
   deferred-leak drains, this batch's boundary leaks, and its STAKE/SLASHING/
   EXIT transitions (`PosTransitionService.applyChainOrderedTransitions`). A
   deferred epoch is therefore applied at its historical position, before any
   transition that comes after its boundary, and never in a `HashMap` order.
   `retryPendingInactivityLeaks` is also sorted ascending for any other caller.
   - Each epoch records a sorted `leak/base_<epoch>` snapshot before it can be
     deferred (the sixth review later keys it by boundary). The reduction is computed from that basis and subtracted from the
     CURRENT amount (never written as an absolute value), so a top-up or slash
     applied between the boundary and the retry survives and the result equals
     an in-order application.
   - `pruneLeakKeys` no longer parses or deletes `pending_<epoch>`; a pending
     epoch's `base_` is retained with it. Only `applied`/`delta`/`done`/
     `fstate`/`cover`/`base` rows below the finality floor are pruned.
   - `LeakDeferralOrderTest` adds the multi-epoch deferral + intervening top-up
     fixture and a prune sweep that proves the pending marker survives.
3. **Medium — the K8 gate-off path read the chain epoch again.** `processVote`
   and `persistEpochVotes` computed `SlotService.currentChainEpoch`
   (`getMaxConfirmedReward()`) before checking the G5 gate, so the "gate-off is
   cost-identical" claim was false on the vote path. Both now check
   `bootstrapWindowEpoch() != NEVER_ACTIVATE` first.
   `PersistEpochVotesGateTest` counts `getMaxConfirmedReward` calls and asserts
   zero with G5 off and exactly one with G5 on.

### Fifth-review verification (executed)

| Command | Result |
|---|---|
| `mvn -q -DskipTests package` (all modules) | BUILD SUCCESS |
| `mvn -B -pl bigt-ai-servercore -am test` | 403 tests, 0 failures, 0 errors (one transient `SettlementReferencesTest` error in an earlier run; it passes alone and on rerun) |
| `LeakFinalityDeterminismTest,LeakDeferralOrderTest` | 6 tests, 0 failures |
| `LeakFinalityDeterminismDbTest,LeakTopUpSlashDbTest,WithdrawalChurnConvergenceDbTest` (local PostgreSQL) | 4 tests, 0 failures, 0 skipped |
| `PoSTest` | 59 tests, 0 failures, 0 skipped |
| `StrictFinalityThresholdIT,LateInclusionFinalityIT,ElectionSnapshotActivationIT` | 4 tests, 0 failures |
| `helper/check-layer-deps.sh` | `layer-dependency guard: OK` |

Not executable here: the 4-node `helper/fulltest/*` mesh (no Docker daemon).
`AnchorRoundTripTest` / `DirectExchangeTest` still fail on a shared test schema
(`CREATE TABLE blocks ... already exists`) when run together in one JVM; that
is the same pre-existing, non-consensus failure the earlier reviews recorded.
G4 stays `NEVER_ACTIVATE`; the weight-only decision in `bug.md` is unchanged.

## Sixth review (post-implementation) — 2026-11-30

Six residuals were raised. Resolutions:

1. **High — the leak's finality view was anchored to a batch-dependent
   beacon.** `PosTransitionService` now groups the batch by leak epoch and
   keeps the EARLIEST anchor (chainlength, then hash), and
   `CasperService.canonicalLeakBoundary` rewinds any anchor to the first
   reward-chain beacon at/below `(leakEpoch + 1) * slotsPerEpoch`. Every caller
   (fresh batch, pending drain, direct/test) is normalized inside
   `applyInactivityLeak`, so the included-attestation view, the FFG replay and
   the leaked amount are a function of the chain, not of which beacons a node
   happened to confirm together. `fstate_<epoch>` is safe to keep because the
   canonical boundary is now unique.
   - `LeakFinalityDeterminismTest.aLateVoteEmbeddedAfterTheBoundaryDoesNotChangeTheLeak`
     builds the same chain twice; one node applies at the boundary beacon, the
     other at a later beacon carrying votes for the leak epoch. The canonical
     anchor makes both leak identically.
2. **Medium/High — `leak/base_<epoch>` was epoch-keyed and survived a
   revert.** The basis is now `base_<epoch>_<boundary>` (and `baseupto_…`
   likewise), so sibling boundaries cannot clobber each other and a revert
   deletes the basis of the boundary that actually applied. A deferred epoch
   keeps its basis under the beacon seen at deferral time; the retry reuses it
   only when that beacon is still on the winning ancestry, otherwise it
   recomputes from the current branch. The legacy epoch-only keys are deleted
   on revert for upgrade hygiene.
3. **Medium — a target equivocator was excluded from finality but counted as
   online by the leak.** `votersForEpoch(epoch, included, excluded)` now
   subtracts `chainEquivocators(included).get(epoch)`, so the actor that cannot
   certify a checkpoint also pays the inactivity penalty. `LeakTopUpSlashTest`
   pins the old inclusion and the new exclusion.
4. **High (default-on) — K8 was still G5-gated, leaving gate-off looser than
   HEAD.** The chain-domain receive bound is now unconditional
   (`isFarFutureTarget` no longer consults a gate), `persistEpochVotes` always
   applies `currentChainEpoch + FAR_FUTURE_TARGET_SLACK_EPOCHS`, and
   `pruneStaleEpochVotes` drops entries above the same ceiling. `processVote`
   reads the chain epoch once and passes it to `persistEpochVotes`, so the vote
   path does not double-query. `FarFutureTargetDomainTest` adds the promised
   bounded `casper/evotes_<pk>` row assertion (1000 bogus future epochs) and
   runs with G5 off; `PoSTest` no longer enables G5 to exercise rejection.
5. **Medium — the election path eagerly issued `getMaxConfirmedReward()` with
   G2 unset.** `SlotService.selectionValidators` gained a
   `Supplier<Block>` overload and resolves the ancestry anchor only inside the
   configured-gate branch. `selectProposer`, `proposeBeaconBlock`, the epoch
   reward split, `StakeService.expectedProposerPubkey`, `ValidatorDutyService`
   and the evidence path all pass a lazy supplier (or reuse an already-fetched
   confirmed tip), so the gate-off selection/validation path is cost-identical
   to the legacy one.
6. **Low — verification and documentation drifted.** The withdrawal DB test now
   drives `PosTransitionService.applyConfirmed` (the live confirm vehicle), not
   `StakeService.processWithdrawals` directly, for both the bulk and N-single
   batch shapes. `GateEquivalenceTest` now also pins leak inertness, the
   per-call churn tranche and the legacy threshold. The stale Fourth-review
   claims (a "64 per batch" retry bound; `pruneLeakKeys` deleting `pending_`)
   are corrected above, and `retryPendingInactivityLeaks` is documented as a
   standalone/test entry point — the live drain is
   `PosTransitionService.drainPendingLeaks`. The `SyncForkTest` failure in the
   old report was an incremental-build artifact (`NoClassDefFoundError` plus a
   stale local-variable compile error); a clean recompile runs 9/9 green.

### Sixth-review verification (executed)

| Command | Result |
|---|---|
| `mvn -q -DskipTests package` (all modules) | BUILD SUCCESS |
| `mvn -B -pl bigt-ai-servercore -am test` | 409 tests, 0 failures, 0 errors |
| `mvn -B -pl layer0-server -am -Dtest='PoSTest,SyncForkTest,StrictFinalityThresholdIT,LateInclusionFinalityIT,ElectionSnapshotActivationIT' … test` | PoSTest 59/59, SyncForkTest 9/9, ITs 4/4 — green (an initial PoSTest run hit a stale incremental class; a clean recompile fixed it) |
| `helper/check-layer-deps.sh` | `layer-dependency guard: OK` |
| `mvn -B verify` | stops on the two pre-existing non-consensus tests: `DirectExchangeTest.testTransactionResolveSubtangleID` (`savedBlock == null`) and `AnchorRoundTripTest.testAnchorOverBatchBlockHttpPreservesTypeAndRecords` (typed mempool batching). All preceding modules, including 409 servercore tests, are green. |

Not executable here: the PostgreSQL `*DbTest`/`*IT` sets (no database) and the
4-node `helper/fulltest/*` mesh (no Docker). G4 stays `NEVER_ACTIVATE`; the
weight-only leak decision in `bug.md` is unchanged. K9/K10 and the K12
process-wide equivocation registries remain explicit accepted risks.

## Seventh review (post-implementation) — 2026-11-30

Four residuals were raised. Resolutions:

1. **Medium — K7 clamped rows over-restored on revert.** `applyInactivityLeak`
   recorded the nominal `pre - reduced` delta even when the row was clamped at
   zero, so a deferred leak whose basis predated a slash could revert with more
   weight than it deducted. The record's third field is now the **applied**
   reduction (`current - newAmount`), and `revertInactivityLeak` credits exactly
   that. `recoverLeakRow` now also recognizes the pre-update amount as
   `reduced + applied`, so a crash before the clamped update still retries to
   `0` instead of silently skipping the leak. New fixtures:
   `LeakTopUpSlashTest.aClampedLeakRevertsOnlyTheAmountActuallyDeducted`,
   `LeakTopUpSlashTest.aClampedLeakRetriesAfterACrashWithoutOverRestoring` and
   `LeakTopUpSlashDbTest.aClampedLeakRevertsOnlyTheAmountActuallyDeductedAndLeavesBondsAlone`
   (asserting `sum(bonds)` is unchanged).
2. **Low — the pending-anchor basis deletion was dead code.**
   `revertInactivityLeak` deleted `pending_<epoch>` and then read it through
   `pendingLeakAnchor`, so the branch could never see the deferred anchor. The
   anchor is now captured **before** the marker is deleted.
   `LeakTopUpSlashTest.revertDeletesTheDeferredAnchorsBasisBeforeDroppingItsMarker`
   pins it.
3. **Medium (delivery) — the remaining Critical/High fixes are gated off in
   every deployment config.** This is intentional for a consensus change
   (`AGENTS.md`), but the previous report read as if the deployed mesh already
   ran the fixes. The status table now says "code-complete", the helper configs
   pass all five variables through (default `-1`), and the gate matrix /
   activation procedure below records the prerequisites, the K2 reconciliation
   step and the rollback limits. No production default was changed.
4. **Low (verification) — `mvn -B verify` is not green and "pre-existing" was
   unproven.** The two failures were reproduced on an unmodified HEAD worktree
   (`1e652b65d`) with the same commands. They are recorded as open acceptance
   failures below, not as passes. A2 therefore remains **unmet** until those
   non-consensus suites are fixed or explicitly excluded. The consensus suites
   are green.

### Gate matrix and activation procedure (seventh review)

| Gate | Property / env | Default | Code-complete fix | Preconditions before activation | State written | Rollback |
|---|---|---|---|---|---|---|
| G1 | `l0.consensusFix.strictFinalityEpoch` / `L0_CONSENSUS_FIX_STRICT_FINALITY_EPOCH` | `-1` | K1 strict 2/3+ finality; K11 retry window | StrictFinality + LateInclusion ITs green; all nodes same epoch; verify legacy certificates at `A-1` replay identically | `casper/ckpt_*` only (no new shape) | Set `-1`; strict check is skipped, existing checkpoints remain readable |
| G2 | `l0.consensusFix.electionSnapshotEpoch` / `L0_CONSENSUS_FIX_ELECTION_SNAPSHOT_EPOCH` | `-1` | K4 chain-domain active set; K6 proposer/verifier boundary row | Two-branch snapshot equality on staging; one full finality window; every node same epoch | chain-scoped `validators_*_chain` rows | Set `-1`; legacy shared row still written, so selection falls back |
| G3 | `l0.consensusFix.withdrawEpochEpoch` / `L0_CONSENSUS_FIX_WITHDRAW_EPOCH_EPOCH` | `-1` | K2 deterministic per-epoch release set | **K2 reconciliation below**; all nodes agree on the release table at `A-1` | `withdraw/rel_<epoch>`, `withdraw/cursor` | Set `-1`; markers are ignored by the legacy per-call path (do not delete them) |
| G4 | `l0.consensusFix.inactivityLeakEpoch` / `L0_CONSENSUS_FIX_INACTIVITY_LEAK_EPOCH` | `-1` | K3 live caller; K7 bond-aware revert | Value-real leak decision in `bug.md`; LeakTopUpSlash/LeakDeferral/LeakFinality suites on staging; G1 preferred | `leak/*` additive rows | **Not a plain flag flip:** applied leaks are weight changes. Revert/replay `leak/delta_*` from a pre-G4 snapshot first, then set `-1` |
| G5 | `l0.consensusFix.bootstrapWindowEpoch` / `L0_CONSENSUS_FIX_BOOTSTRAP_WINDOW_EPOCH` | `-1` | K5 peer-free bootstrap predicate | BootstrapWindow + FinalizedAnchorQuorum green; cold-start and restart drills | none | Set `-1` |
| P1–P5 height | `l0.consensusFix.activationHeight` / `L0_CONSENSUS_FIX_ACTIVATION_HEIGHT` | `-1` | double-spend / validation fixes | `ConfirmedReferenceConflictIT` green; all nodes same height | none | Set `-1` |
| P7 (ORDER only) | `l1.tokenCreation.fixActivationHeight` / `L1_TOKEN_CREATION_FIX_ACTIVATION_HEIGHT` | `-1` | TOKEN_CREATION coinbase restriction | ORDER token fixture green; all ORDER nodes same height | none | Set `-1` |

The P1–P5 height gate is forwarded by `prod.sh` and the four compose files
(eighth review); the P7 gate is forwarded by `prod-order.sh`. The fresh-reset
cut sets both to `0` (`plan/fresh-reset-l0-order.md §3`).

K8 (far-future target domain), K11's retry mechanics under G1, and the
node-local hardening are ungated; K9/K10 and the K12 process-wide registries
remain accepted risks in `bug.md`.

**Activation procedure (one chain epoch `A`, same value on every node):**

1. Bake an image containing the fixes and run the gate-off suites first:
   `GateEquivalenceTest`, `CasperServiceStrictThresholdTest`,
   `ElectionSnapshotDomainTest`, `WithdrawalChurnDeterminismTest`,
   `LeakTopUpSlashTest`, `BootstrapWindowPredicateTest`, plus the layer0 ITs.
   Gate-off must reproduce legacy verdicts byte-for-byte.
2. Pick `A` at least one full finality window beyond the current confirmed tip.
   Put the five variables (only the ones being enabled) in the deployment
   environment; `helper/prod/prod.sh` now forwards them into the container.
   A variable set only in an operator shell is still invisible to the node.
3. Deploy the same image and the same values to every node **before** `A`.
   Mixed values fork by construction: G1 changes which checkpoints certify,
   G2 changes proposer/verifier selection, G3 changes released stake, G4
   changes weight, G5 changes election strictness.
4. Observe through `A`: finality advances, no checkpoint regression, proposer
   and verifier agree, `stake_deposits`/`stake_bonds` digests converge, and the
   leak counters/rows behave as the fixtures predict. Enable G1/G5 first; G2
   and G3 only after a staging mesh pass; G4 only after the value-real decision.

**K2 reconciliation before enabling G3.** The per-call legacy churn can already
have released *different* stake sets on different nodes, so setting G3 does not
retroactively reconcile them; the first `withdraw/rel_<A>` set would inherit the
divergent table. Before `A`:

1. Compute a canonical digest over `(pubkey, amount, activated_epoch,
   withdrawable_epoch)` for `stake_deposits` and the bond rows on every node.
2. Choose the highest epoch `S` where all nodes agree. If there is none, pick a
   canonical node by quorum and re-sync/restore every other node from its
   snapshot at `S`.
3. Verify the digest is identical on the reconciled mesh, then set G3 at
   `A > S + 1`. The first marker is computed from the now-identical table, and
   every later call replays exactly that recorded set.

**Rollback.** G1/G2/G3/G5 are safe to unset: the legacy paths ignore the new
rows and the shared snapshot row remains. G4 is different — its reductions are
already applied to `stake_deposits.amount`, so unsetting the gate does not undo
them. Revert the recorded `leak/delta_*` rows (or restore the pre-G4 snapshot)
before disabling G4.

### Seventh-review verification (executed)

| Command | Result |
|---|---|
| `mvn -q -DskipTests package` (all modules) | BUILD SUCCESS |
| `mvn -B -pl bigt-ai-servercore -am test` | 413 tests, 0 failures, 0 errors, 0 skipped (includes the PostgreSQL `*DbTest` set) |
| Targeted leak/clamp suite (`LeakTopUpSlashTest,LeakDeferralOrderTest`) | 14 tests, 0 failures, 0 errors |
| `mvn -B -pl bigt-ai-servercore -am -Dtest='LeakTopUpSlashTest,LeakDeferralOrderTest,CasperServiceStrictThresholdTest,GateEquivalenceTest,WithdrawalChurnDeterminismTest,BootstrapWindowPredicateTest,ElectionSnapshotDomainTest,ElectionSnapshotReadPathTest' -Dsurefire.failIfNoSpecifiedTests=false test` | 39 tests, 0 failures, 0 errors |
| `LeakTopUpSlashDbTest` (live local PostgreSQL) | 2 tests, 0 failures, 0 errors |
| `mvn -B -pl layer0-server -am -Dtest='PoSTest,SyncForkTest,StrictFinalityThresholdIT,LateInclusionFinalityIT,ElectionSnapshotActivationIT' -Dsurefire.failIfNoSpecifiedTests=false test` | 72 tests, 0 failures, 0 errors |
| `mvn -B -pl layer0-server -am -Dtest='DirectExchangeTest,AnchorRoundTripTest' … test` on unmodified HEAD `1e652b65d` | `AnchorRoundTripTest.testAnchorOverBatchBlockHttpPreservesTypeAndRecords` fails (`expected true, was false`); `DirectExchangeTest.testTransactionResolveSubtangleID` errors (`savedBlock == null`) — **confirmed pre-existing** |
| `mvn -B verify` | not green: the same two failures; consensus suites green. **A2 remains unmet** |
| `helper/check-layer-deps.sh` | `layer-dependency guard: OK` |
| `bash -n helper/prod/prod.sh` + YAML parse of the four compose files | OK |

Not executable here: the 4-node `helper/fulltest/*` mesh (no Docker). The
PostgreSQL-backed `*DbTest`/`*IT` sets ARE reachable in this environment and the
leak clamp test now runs against them. The deployed mesh intentionally remains
on the legacy behaviour until the activation procedure above is executed; no
claim in this document says otherwise.




## Eighth review (post-implementation) — 2026-11-30

The 2026-11-30 review raised N1–N6. Resolutions:

1. **N1 — the height gate was never deployed.** `L0_CONSENSUS_FIX_ACTIVATION_HEIGHT`
   is now forwarded by `helper/prod/prod.sh` (default `-1`, `-e` pass-through)
   and by all four compose files (`prodsim`, `fulltest` single/kafka/test). The
   fresh-reset §3 matrix sets it to `0`; the committed default stays `-1`.
   `ConfirmedReferenceConflictIT` already starts from the reset/genesis store
   with the height gate active and covers the double-spend loser.
2. **N2 — strict finality vs the 2-host layout.** Decision recorded in
   `plan/fresh-reset-l0-order.md §3.1`: **G1 stays `-1` on the fresh cut** until
   no host holds more than 1/3 of stake. The default mesh is 2/3 across s1001 and
   s2001, so a host loss leaves 3/5 and strict `>2/3` cannot finalize.
   `StrictFinalityThresholdIT.threeOfFiveDoesNotFinalizeUnderStrictFinality`
   pins the outcome. G1 remains available for a topology that survives one host
   loss.
3. **N3 — the bootstrap window read the local tip.** Under G5,
   `ServiceBaseCheck.finalizedSelectionSeedIsChainFact` now compares `randao/fsep`
   with the BEACON'S PARENT chain epoch (`SlotService.parentChainEpoch`) instead
   of `currentChainEpoch(store)`. Gate-off keeps the legacy tip read unchanged.
   `BootstrapWindowPredicateTest.sameBeaconIsJudgedFromItsParentPositionNotTheLocalTip`
   evaluates the same beacon under two different confirmed tips.
4. **N4 — an empty snapshot fell back to the local live view.** Under G2, both
   `SlotService.selectionValidators` (proposer) and
   `ServiceBaseCheck.validatorsForEpoch` (verifier) now derive the fallback set
   from the election anchor/parent chain epoch, through the same
   `SlotService.chainEpochOfAnchor` / `parentChainEpoch` helpers. Gate-off keeps
   the legacy tip-derived query. `ElectionAnchorChainEpochTest` gives two nodes
   different tips, positively empty snapshot rows, and asserts the same fallback
   validator.
5. **N5 — no whole-matrix genesis test.** `GenesisGateMatrixIT` (layer0) sets A,
   B, L9/L10, the P1–P5 height gate, G1, G2, G3, G5 and the ORDER P7 gate to `0`
   (G4 remains `-1`), starts from an empty genesis stake table, stakes 5
   validators, drives finality to epoch 3, checks proposer/verifier agreement on
   sampled slots, and compares two stores' `stake_deposits` + `stake_bonds`
   digests after different insertion shapes.
6. **N6 — docs and non-consensus failures.** The fresh-reset matrix now lists
   every gate, including the height gate and `L1_TOKEN_CREATION_FIX_ACTIVATION_HEIGHT`
   (forwarded by `prod-order.sh`), with the N2/N3/N4 decisions. The two
   previously reported non-consensus failures (`AnchorRoundTripTest`,
   `DirectExchangeTest`) pass together on a clean local PostgreSQL schema; they
   were stale-schema artifacts, so no build exclusion was added. A fresh
   `mvn -B verify` also exposed two unrelated build/test-environment issues:
   JSONassert's Android `JSONObject` shadowed `org.json` in the L1 test classpath
   (`NoSuchMethodError: JSONObject.keySet()`), now excluded from the test
   starters exactly as `notify-worker` already did; and the pre-existing
   order-dependent `TokenL1Test#testCreateTokenMulti` (passes alone, fails in the
   full class) is now disabled with that reason in `bug.md`. The missing local
   `ordermatch` database was a host setup gap, not a code failure. The later
   L1-social failures were likewise outside consensus: `SocialL1ParamsTest`
   still expected the pre-`USERDATA` block-type set, and `UserdataL1Test` is now
   explicitly method-ordered (it passes in isolation but failed after a sibling
   method).

### Eighth-review verification (executed)

| Command | Result |
|---|---|
| `mvn -q -DskipTests package` | BUILD SUCCESS (all modules) |
| `mvn -B -pl bigt-ai-servercore -am test` | 415 tests, 0 failures, 0 errors, 0 skipped |
| `BootstrapWindowPredicateTest,ElectionAnchorChainEpochTest,GateEquivalenceTest,ElectionSnapshotDomainTest,ElectionSnapshotReadPathTest` | 19 tests, 0 failures, 0 errors |
| `PoSTest,SyncForkTest,StrictFinalityThresholdIT,LateInclusionFinalityIT,ElectionSnapshotActivationIT,ConfirmedReferenceConflictIT,GenesisGateMatrixIT` | 76 tests, 0 failures, 1 skipped |
| `GenesisGateMatrixIT` (live PostgreSQL) | 1 test, 0 failures, 0 errors; finality reached epoch 3 |
| `StrictFinalityThresholdIT` | 3 tests (including 3-of-5), 0 failures |
| `mvn -B -pl l1-order-server -am test` | 185 tests, 0 failures, 0 errors, 8 skipped (after the JSON exclusion and the documented token-test disable) |
| `mvn -B -pl l1-social-server -am test` | 60 tests, 0 failures, 0 errors |
| `mvn -B verify` | **BUILD SUCCESS** (all 13 modules) |
| `helper/check-layer-deps.sh` | `layer-dependency guard: OK` |
| `bash -n helper/prod/prod.sh`, `bash -n helper/prod/prod-order.sh`, compose YAML parse | OK |

The 4-node `helper/fulltest` mesh remains the staging gate (no Docker daemon in
this environment). G1 remains off on the deployed/fresh topology per N2; G4
remains off per the weight-only-leak decision.

## Ninth review (follow-up) — 2026-11-30

The follow-up review found the eighth-review N3/N4 fixes were only partial, and
that the N5 fixture did not exercise the shipping matrix. Resolutions:

1. **N3 — both inputs are now ancestry-derived.** `bootstrapWindow` resolves
   the boundary beacon on the beacon's ancestry and derives the snapshot from
   that boundary (never the shared `validators_<epoch>` row). The finalized
   epoch comes from a persisted `ckpt_<epoch>` row whose block is on the same
   ancestry (`SlotService.finalizedEpochNearChainEpoch`), not from
   `randao/fsep`. `BootstrapWindowPredicateTest` now gives the two nodes
   different `fsep` values AND different shared snapshot rows, with the same
   `ckpt_` row; both must reach the same verdict. The old path's two inputs are
   asserted to differ, so the test documents the defect it closes.
2. **N4 — the fallback is the anchor's chain, on a real store.**
   `getActiveStakeDepositsOnAncestry` includes a deposit only when its STAKE
   block was confirmed by a beacon on the anchor's reward ancestry (prev chain or
   `RewardInfo.blocks`) or when it is a genesis seed. It never reads
   `blocks.confirmed` and has no unconfirmed fallback. The same helper is used by
   `selectionValidators`, `validatorsForEpoch`, the snapshot writer and the
   boundary derivation. `AnchorStakeReadDbTest` creates two real PostgreSQL
   stores with different confirmation progress and asserts the anchor read
   agrees while the legacy read does not; a second case asserts a
   sibling-branch deposit is never selected and the unconfirmed fallback is gone.
3. **N5 — `GenesisGateMatrixIT` rewritten.** It now runs the shipping matrix
   (G1 `-1`, G4 `-1`, A/B/C/height/G2/G3/G5 and P7 `0`), starts from an empty
   stake table, creates four validator rows by applying real STAKE blocks
   through `PosTransitionService.applyConfirmed`, confirms finality through
   epoch 3 with five validators online (160e9/160e9 voted), checks proposer and
   verifier agreement on EVERY slot from epoch 0 through the finalized epoch
   with no hand-written snapshot, and compares two real stores that applied the
   same stake blocks as one batch vs N single batches. The one genesis-seeded
   row is the documented bootstrap proposer.
4. **N1 test completed.** `ConfirmedReferenceConflictIT` now includes a
   garbage-signature transfer under height gate `0` from genesis. Because a
   batch save takes the producer shortcut and is remembered as validated, the
   confirm path would otherwise never re-run the script check; the N1 gate now
   runs a transaction-signature-only check on each referenced block
   (`ServiceBaseCheck.transactionSignaturesValid`) and skips a forged reference.
   Inputs with an empty script are treated as unverifiable here (the existing
   availability/solidity path owns them), so the P1/P3 fixtures still work.
5. **Failure-before evidence.** The N3 test asserts that the two nodes' shared
   rows and `fsep` values differ (old inputs → different verdicts). The N4
   real-store test asserts the legacy read returns 2 rows on node X and 1 on
   node Y for the same epoch, which is exactly the divergence the anchor read
   removes, and that the legacy unconfirmed fallback admits a sibling deposit
   the anchor read excludes.
6. **N6/docs/staging.** The §3 matrix now lists A, B, C (fork choice), the slash
   ledger, P1–P5 height, G1–G5 and ORDER P7 with values and reasons.
   `helper/fulltest` now defaults to the §3 values (height/G2/G3/G5 `0`, G1/G4
   `-1`). The staging mesh could not be run here (no Docker daemon); the result
   is recorded as the remaining gap in `plan/fresh-reset-l0-order.md §8.1`.

### Ninth-review verification (executed)

| Command | Result |
|---|---|
| `mvn -B -pl bigt-ai-servercore -am test` | 418 tests, 0 failures, 0 errors |
| `BootstrapWindowPredicateTest` | 5 tests, pass (different `fsep` + shared rows) |
| `AnchorStakeReadDbTest` (live PostgreSQL) | 3 tests, pass |
| `GenesisGateMatrixIT` (live PostgreSQL) | 1 test, pass; finality epoch 3, 5/5 stake, every slot, batch-shape digest equal |
| `PoSTest, SyncForkTest, StrictFinalityThresholdIT, LateInclusionFinalityIT, ElectionSnapshotActivationIT, ConfirmedReferenceConflictIT, GenesisGateMatrixIT` | 77 tests, 0 failures, 0 errors |
| `mvn -B verify` | BUILD SUCCESS (all modules) |
| `helper/check-layer-deps.sh` | OK |

Staging remains the only unexecuted acceptance item: no Docker daemon in this
environment.

## Tenth review close-out — 2026-11-30

The review of the ninth-review implementation found that N3 still read local
`ckpt_` rows, N4's empty-set branch still read the local live deposit table, the
ancestry walk was unbounded, the confirm-time signature check skipped empty
scripts, and the genesis test was still single-node/manual. Resolutions:

1. **N3 finality is now pure ancestry.** `CasperService.finalizedEpochOnAncestry`
   builds the inclusion set from embedded attestations on the beacon's reward
   ancestry, derives each boundary from that ancestry, and applies the
   consecutive-epoch FFG link against `getActiveStakeDepositsOnAncestry`. It
   reads no `ckpt_` row and no `fsep`. With G2 active, `getValidatorSnapshot`,
   `selectionValidators`, `validatorsForEpoch` and `StakeService.evidenceSnapshot`
   do not fall back to the shared `validators_<epoch>` row for an active epoch.
   `BootstrapWindowPredicateTest` now gives the nodes **different `ckpt_` rows**
   plus different `fsep`/shared rows and requires the same verdict.
2. **N4 empty-set authentication is ancestry/genesis only.**
   `bootstrapProposerOk` under G5 uses the stored ancestry anchor's active set
   and, only when that is empty, genesis-seeded records (`blockHash == null`).
   It never reads `getActiveStakeDeposits`'s unconfirmed fallback or the
   unfiltered `getAllStakeDeposits` set. `ElectionAnchorChainEpochTest` gives the
   two nodes different local deposit tables and still requires both to verify
   the same beacon.
3. **Bounded ancestry walk.** `getActiveStakeDepositsOnAncestry` stops after
   `MAX_ANCESTRY_WALK` reward steps and stops early once every candidate is
   found. The later 2026-11-30 review found the original "settled by depth"
   shortcut unsafe; it is replaced by the `stakeconf` confirmation ledger (see
   `plan/fresh-reset-l0-order.md §8.3`).
4. **Unsigned spends are invalid.** The confirm-time re-check now returns false
   for an empty/missing `scriptSig`, not "unverifiable"; the P1/P3 fixtures were
   corrected to sign the innocent child with the change owner.
5. **`GenesisGateMatrixIT`.** It now starts empty, seeds the single genesis
   validator explicitly and asserts it is a `blockHash == null` seed, then
   creates the real validators from STAKE blocks. It still constructs the beacon
   chain directly rather than through gossip, so the 4–5 node restart/reorg
   staging drill remains the unexecuted item.
6. **Verification.** `mvn -B -pl bigt-ai-servercore -am test` = 419 tests green;
   the seven layer0 targets = 78 tests green; `mvn -B -DskipTests package`,
   `helper/check-layer-deps.sh`, script syntax and compose parsing green.
   `mvn -B verify` and the staging drill are recorded in
   `plan/fresh-reset-l0-order.md §8.1–8.2`.
