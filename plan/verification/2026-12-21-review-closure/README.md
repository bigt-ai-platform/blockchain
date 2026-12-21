# Review closure verification — 2026-12-21

Code commit: `157dbd56f` ("Fix forward range sync and confirm-path chain state").
Baseline before this pass: `56be54eaa`.

## What changed

- **C1 (seed-outage finality stall root cause):** the diagnostic artifacts in
  `plan/verification/2026-12-20-anchor-fix/docker-seed-outage-drill-diagnostic.log`
  show the failing node at `my chain length 210` and remote `213` logging
  `range sync ... starts at local finalized chainlength 32 instead of 210`,
  then spending `27 s` on page `32 of 212` while the chain advanced. Every
  forward sync re-fetched and re-queued the whole chain from the finalized
  anchor, so a rejoined validator missed the epoch's attestation slot and
  finality could not resume. `SyncBlockService.rangeSyncStart` now starts a
  strictly longer remote at the local head and only uses the finalized anchor
  for equal-length/shorter preferred branches or as a one-shot retry when the
  head-anchored first page fails local-chain validation.
- **C2 (confirm-path snapshot no-op):** `BlockStoreService.applyConfirmedBeaconChainState`
  called the 3-argument `SlotService.snapshotValidatorsForEpoch`, which passed a
  null boundary beacon and returned early. It now uses the real boundary beacon,
  the slot-election key domain shared by the live writer (`ServiceVerifyReward`)
  and reader (`RandaoService.boundaryHashForSnapshot`), and queries the active
  set at the boundary beacon's CHAIN epoch. `ElectionSnapshotWriterPathTest`
  now resolves the written row through the real reader.
- **Medium (confirm-path leak anchor):** the confirm-path leak now normalizes to
  `CasperService.canonicalLeakBoundary` before calling `applyInactivityLeak`,
  matching `PosTransitionService`.
- **C3 (adversarial coverage):** added a real leak-voter-fold case for a
  canonical target with an UNJUSTIFIED source checkpoint and the missing n=4
  two-equal-low sync-target case.

## Regressions

- `SyncPageLocalChainValidationTest` 13/13; the new
  `aForwardSyncAboveTheFinalizedAnchorStartsAtTheLocalHead` failed on baseline
  with `expected: <210> but was: <32>`.
- `ConfirmLeakEpochDomainDbTest` 2/2 against PostgreSQL; asserts the real
  `posvalidators/validators_<slotEpoch-1>_<boundary>_chain` row.
- `ConfirmSnapshotLeakDomainTest` 1/1: snapshot row write and canonical leak
  anchor (fails on pre-fix code because the snapshot write was a no-op and the
  leak received the later batch beacon).
- `ElectionSnapshotWriterPathTest` 1/1 including writer/reader boundary match.
- `LeakVoterWindowTest` 6/6; `SyncTargetSelectionTest` 9/9.
- `helper/check-layer-deps.sh`: `layer-dependency guard: OK`.

## Local production-parameter mesh (`local-mesh/`)

Built jar SHA-256:
`e057ac2a3c01ee6f2e74ff4b571f577eb9c9dfda43d2e7a6b194f30e7c0472f7`.
The five-node Mainnet-parameter drill (`run-local-mesh-drill.sh`) ran on this
exact jar. Stages 1-4 and 6 passed:
- stage1 fresh finality: all five at cl40, justified 4, finalized 3;
- stage2 kill -9/restart node 3: all five converged in 11s at cl44;
- stage3 2/5 outage: live nodes advanced 44 -> 46, finalized checkpoint fixed;
- stage4 rejoin: all five converged at cl72, justified 7, finalized 6;
- stage6 equal-length competing branches: all five healed at cl90, justified
  10, finalized 9 (`205f968ca1ec...` finalized hash).

The first run of the full script on `157dbd56f` exited 1 at the final
clean-snapshot assertion because `stake_deposits.slashed` was 1 after stage5.
Stage5 drops node 5's database while node 5 is a validator; during fresh replay
node 5 had no per-key duty guard row and signed a conflicting vote for an
already-signed target epoch (double vote at wall slot `22078957`, logged
`SLASHING: double vote`). That was the pre-existing `pos.duty` fresh-database
guard hazard that the follow-up review C1 fix (`26d3df661`, recorded in
`fixes-20261221/`) closed. On the final packaged jar
`03ce5ec0f1b86b8a53554cf288fd0b1b809ebd081613e3c5164580ea4b363b09`, the full
script rerun exits 0: stage5 fresh replay converges all five nodes at finalized
epoch 3, chainlength 52, `slashed = 0`; stage6 heals equal-length branches at
finalized epoch 6 (`036a5481...`), `slashed total: 0`. Evidence:
`fixes-20261221/local-mesh-final/`. The C1 forward-sync path is also covered by
the red unit regression above.

## Docker gate

At the time of this pass Docker was unavailable on this host (`docker info`
fails; no `/var/run/docker.sock`), so `run-tests.sh`, `fault-drill-5.sh`,
`leak-drill-5.sh`, `seed-outage-drill.sh` and jar/image `/app/app.jar` parity
were unrun here. That gap was subsequently closed on the re-review jar and
image: `run-tests.sh`, `fault-drill-5.sh`, `seed-outage-drill.sh` and
`leak-drill-5.sh` all exit 0, and `/app/app.jar` matches the host jar
SHA-256. See `fixes-20261221-c1c4/re-review/README.md` for the evidence.

Follow-up review fixes C1-C5 are recorded in `fixes-20261221/README.md`:
`26d3df661` (C1 reconstructed duty replay guard), `715577b40` (C2 typed
response-cap signal), `5ae1936d1` (C3 over-budget peer quarantine),
`7f27fcdfd` (C5 retired selector). C4 stays approval-gated. On the final
packaged jar the local production-parameter mesh now passes all stages,
including stage 5 fresh-database replay and stage 6 equal-length branches,
with `slashed = 0` on all five nodes.

The re-review closure (C1 incomplete/missing-duty fail-closed, the revert of
the unrelated `5a241a649` harness commit, and refreshed exact-final-jar
evidence) is in `fixes-20261221-c1c4/README.md`. The C4 equal-length fork rule
that a first pass applied to `main` was reverted in `94cfba6bc` because the
explicit user approval required by `AGENTS.md` was not obtained; it was
preserved on branch `consensus/c4-slot-order-pending-approval`. The user then
explicitly approved the rule on 2026-12-21T19:14:30Z and it was re-applied to
`main` (see `fixes-20261221-c1c4/c4-approved/README.md`), still requiring a
fresh L0/ORDER genesis and one coordinated image. Local gate on the prior
re-review tree: `mvn -B verify` exit 0; Docker acceptance gate passed on jar
`4a73a8df…` and image `layer0-server:review-2026-12-21-c1c4`
(`fixes-20261221-c1c4/re-review/`).

## Full Maven verify

`mvn -B verify` on the final tree (`157dbd56f`): **BUILD SUCCESS**, exit 0,
26:15 min (`mvn-verify.log.gz`, `mvn-verify.exit`):
`bigt-ai-core` 529 (8 skipped), `bigt-ai-servercore` 1165 surefire + 16
failsafe, `bigt-ai-bridge` 26, `layer0-server` 234 surefire (10 skipped) + 97
failsafe (1 skipped), `l1-order-server` 218 (8 skipped) + 3 failsafe,
`l1-payment-server` 3, `l1-social-server` 61; failures 0, errors 0.
Named C3/C2 drive-through regressions ran green in that run:
`ReleasedValidatorSlashIT` 2/2, `AnchorCopyBranchTest` 2/2,
`TokenReissueReplayDbTest` 3/3, `AttestationByteBoundsPathsTest` 4/4,
`ConfirmLeakEpochDomainDbTest` 2/2, `ConfirmSnapshotLeakDomainTest` 1/1,
`ElectionSnapshotWriterPathTest` 1/1, `SeedOutageFinalityRecoveryDbTest` 1/1,
`SyncPageLocalChainValidationTest` 13/13, `LeakVoterWindowTest` 6/6,
`SyncTargetSelectionTest` 9/9.
