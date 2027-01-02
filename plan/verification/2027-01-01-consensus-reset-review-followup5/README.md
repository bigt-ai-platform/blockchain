# Consensus reset fifth follow-up AA-1 to AA-4 verification (working tree, `2027-01-01`)

Baseline commit: `5779d5874` (`docs(consensus): record X-1 to X-6 and Y-1 to Y-5
evidence and correct X-5`) on branch `consensus-reset`. This record covers the
AA-1 to AA-4 corrections applied on top of the uncommitted Z-series work.
Status: **working tree only, not committed** per the operator's instruction.
Review record: `plan/consensus-review-2027-01-01-followup5.md`.
Z record: `plan/verification/2027-01-01-consensus-reset-review-followup4/README.md`.

Scope: AA-1, AA-2, AA-3 and the AA-4 record corrections. Z-1 part 2, Z-3 item 1
and M-7 remain open for the operator's decision; they were not implemented.
No production deployment, image push, chain reset/re-cut, consensus-rule,
block-acceptance, export-rule, genesis, fold-format or schema change was made.
`snapshot.localFloorAdvanceEnabled` and the snapshot authority key remain off by
default; with both off none of these findings affect a node.

## Implemented

### AA-1. Failed ATTEST retries no longer repeat the PROPOSE probe

- `ValidatorDutyService` now marks the proposer part done for a slot after the
  proposal was attempted or the node was found not to be the proposer, and keeps
  the last allowed PROPOSE decision for that slot. Later ticks in the same slot
  check the ATTEST retry budget first, return before opening a store while ATTEST
  is delayed, and otherwise go straight to `attest` with its own ATTEST gate
  evaluation. The allowed PROPOSE decision is restored solely so a failed
  schedule read is still counted and published as an ATTEST refusal.
- `mayPropose`/`recordProposed` still guard against signing twice; the new marker
  only avoids repeated work and is not a safety check. Cache clearing after a
  deferred read is unchanged.
- Tests in `ImportedFloorValidatorGateTest`:
  - `aa1AttestRetryGapDoesNotRepeatTheProposeProbe` (Appendix A) prints
    `AA1 t=0s:threw,probes=1,stores=2 t=1s:quiet,probes=1,stores=2 t=2s:quiet,probes=1,stores=2 t=3s:threw,probes=1,stores=3 t=4s:quiet,probes=1,stores=3 t=5s:quiet,probes=1,stores=3 t=6s:threw,probes=1,stores=4 t=7s:quiet,probes=1,stores=4 t=8s:quiet,probes=1,stores=4`:
    one PROPOSE probe, the three ATTEST failures are spaced, and only the
    ATTEST retries open a store. The old code printed three PROPOSE probes and
    ten store openings.
  - New `aa1FailingAttestReadStillProposesExactlyOnce`: with a failing
    attestation schedule read, `proposeBeaconBlock` is called exactly once in
    the slot.
  - New `aa1SkippedProposeStillCountsAndPublishesAttestScheduleRefusal`: after
    the proposer part, each spaced schedule failure is counted and published as
    an ATTEST refusal with the correct role; the third consumes the slot; PROPOSE
    is probed once.

### AA-2. Queued work with an unknown position holds the floor

- Moved pending-transition decoding into
  `PosTransitionService.decodePendingTransition` with a public
  `PendingTransition` record and a public `PENDING_PREFIX`; both the replay
  drain and the local-floor hold use the shared decoder. Malformed rows are
  still skipped because the drain never applies them.
- `LocalFloorService.requireNoQueuedFloorWork` now:
  - holds when a queued transition has unknown chainlength (`< 0`) or at/below
    the checkpoint;
  - parses `leak/pending_<epoch>` rows, uses the reward row, then the block
    evaluation, then the drain's `(epoch + 1) * slotsPerEpoch` fallback, and
    holds when the position stays unknown, slots-per-epoch is unusable, or the
    fallback overflows.
- Tests in `LocalFloorServiceTest`: `aa2PendingLeakWithUnresolvedBoundaryHoldsTheFloor`
  and `aa2QueuedTransitionWithUnknownPositionHoldsTheFloor` pass; existing floor
  hold tests still pass (20 total).
- PostgreSQL seeded test `SnapshotSyncDbTest#aa3HeldFloorIsBuiltAfterTheDrainAndKeepsTheCommitment`
  prints `AA3 queued: local floor advance deferred: queued PoS transition
  p_... names block at 10 at or below checkpoint 4704`, then records the no-floor
  commitments before/after the drain (`87ef2cd1ceee746a` / `c0f6158572b35fa3`)
  and proves the checkpoint commitment is byte-identical with and without the
  floor (`AA3 none=aaa37f7fba1d33bc with=aaa37f7fba1d33bc deferred=[]`). It
  passes. In the full verify run it printed
  `AA3 none=dcdbdbd73e3a8078 with=dcdbdbd73e3a8078 deferred=[]` (same equality;
  hash input differs with test run state).

### AA-3. A held floor records why/how long and warns once

- `LocalFloorAdvanceHook` records the hold reason and the finalized epoch when a
  floor advance is first held (`TransientCheckException` or
  `BlockStoreException`), updates the latest reason, and logs one `WARN` once the
  hold has lasted `snapshot.floorHoldWarnEpochs` finalized epochs (default 8).
  The marker clears on advance and reset. This is observability only; there is
  no timeout and the floor is never built while held.
- `helper/prod/l0-reset.md` documents the hold, the one-warning behavior and the
  recovery path (let the normal retry/drain clear the queue or leak; never
  hand-write a floor; keep both flags off if snapshot serving is not needed).
- `LocalFloorAdvanceHookTest#aa3HeldFloorTracksReasonEpochAndWarnsOnceAfterEightEpochs`
  passes; all 14 hook tests pass.

### AA-4. Record corrections

- `plan/verification/2027-01-01-consensus-reset-review-followup4/README.md` now
  records the missing required test, the seeded coverage in `aa3...`, the still
  missing combined real-queue + floor-build + commitment test (the real-queue
  `z1RealQueueHoldsDepositsPastTheFinalityLag` only proves refusal), the Z-3
  item 1 duty-availability test waiting for that decision, and the accepted
  logging change (quiet ticks reset `SlotTickService` failure state; actual
  failed reads log a WARN with stack trace up to three times per role per slot;
  no test asserts log volume).

## Deferred (awaiting operator approval)

- **Z-1 part 2**: snapshot computation must defer/wait when queued deposits or
  a missing bond exist. No failing Z-1 commitment test was added to the tree.
- **Z-3 item 1**: verify a new floor in the background and keep using the prior
  verified floor; changes when a floor node may sign. Its missing
  duty-availability test stays open with it.
- **Z-3 items 2-4**: image digest change check, batched per-beacon reads and
  production-shaped measurement.
- **M-7**: remains **defer**.

## Commands and results (working tree based on `5779d5874`)

| Command | Exit | Result |
|---|---:|---|
| `mvn -B -pl bigt-ai-servercore -am -Dtest='ImportedFloorValidatorGateTest,LocalFloorServiceTest,LocalFloorAdvanceHookTest' -Dsurefire.failIfNoSpecifiedTests=false test` | 0 | 112 tests: gate 78, LocalFloorService 20, LocalFloorAdvanceHook 14; 0 failures, 0 errors, 0 skipped |
| `mvn -B -pl bigt-ai-servercore -am -Dtest='SnapshotSyncDbTest#aa3HeldFloorIsBuiltAfterTheDrainAndKeepsTheCommitment' -Dsurefire.failIfNoSpecifiedTests=false test` | 0 | 1 PostgreSQL test in 95.77 s, 0 failures/errors; output above |
| `mvn -q -DskipTests package` | 0 | package succeeded |
| `helper/check-layer-deps.sh` | 0 | layer-dependency guard: OK |
| `git diff --check` | 0 | OK |
| `mvn -B verify` (with PostgreSQL) | 0 | `BUILD SUCCESS`, all 8 modules SUCCESS, reactor total 55:02; 0 failures, 0 errors; SnapshotSyncDbTest 10/563.0 s, ChurnReplayEquivalenceDbTest 2/123.9 s, gate 78, LocalFloorService 20, LocalFloorAdvanceHook 14, builder gate 2 |
