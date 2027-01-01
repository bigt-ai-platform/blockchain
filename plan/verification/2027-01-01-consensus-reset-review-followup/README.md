# Consensus reset review follow-up W1-W7 verification (`2027-01-01`)

Baseline commit: `1dcba0e6f` (`docs(consensus): record V-1 to V-8 verification
and M-7 defer decision`) on branch `consensus-reset`.
Implementation commit (code and tests): `d03ab42e7`
(`fix(consensus): close W-1 to W-7 on the imported-floor duty gate and
diagnostics`).
Evidence commit (records and verification): `0491ba17f`
(`docs(consensus): record W-1 to W-7 evidence and correct stale review
records`).

Review record: `plan/consensus-review-2027-01-01-followup.md`.

Scope: validation-only fail-closed fixes for W-1 to W-7. No production reset,
upgrade, deployment, image push, chain re-cut, consensus-rule change or
running-chain mutation was performed. All code changes are chain-agnostic
(`bigt-ai-core` / `bigt-ai-servercore`); M-7 remains **defer** and no
block-acceptance change was made.

## Findings fixed

### W-1. A transient failure still consumes the slot

- `ImportedFloorValidatorGate` now returns retryable live-read deferrals with a
  bounded per-slot probe budget (`MAX_PROBES_PER_SLOT = 3`) and keeps the
  failure memo only for the producing slot.
- `ValidatorDutyService.performDuty` keeps `lastDutySlot` open for retryable
  enforced-read deferrals and consumes the slot only on the terminal failure;
  the schedule read is attributed to `ATTEST`.
- Tests: `w1TransientAttestReadIsRetriedInTheAssignedSlot`,
  `w1ControlNoFloorRetriesAttestationInTheSameSlot`,
  `w1TransientTipMissIsRetriedInTheProposerSlot`,
  `w1ProbeRetriesStopAtTheSlotLimit`,
  `w1PersistentEnforcedReadDeferralConsumesTheSlotAfterTheLimit`,
  `w1RetryAfterProposalNeverProposesTwice`,
  `failedProbeRunsAtMostThreePerSlot`.

### W-2. An attestation refusal is hidden by the next proposer "allow"

- `ImportedFloorValidatorGate` keeps the latest decision and logged state per
  role and prefers any role's refusal in `lastDecision()`;
  `ValidatorDutyService` publishes `validatorDutyAllowed = false` and the
  decision role while a refusal is visible.
- Tests: `w2AttestRefusalStaysVisibleAfterProposeAllow`,
  `ValidatorKeyDiagnosticTest`.

### W-3. Schedule deferrals are not published

- `ValidatorDutyService` replaced the boolean read phase with `ReadPhase`
  carrying the active role and call name; the attestation schedule read is
  `ATTEST` / `AttestationScheduleService.forSlot`, so its deferral publishes an
  attestation refusal.
- Tests: `w3ScheduleDeferralAfterProposeAllowIsPublished`.

### W-4. Probe cost grew and is not measured

Measured on PostgreSQL (snapshot floor epoch 1, 32 slots, cumulative fold
checkpoint at chainlength 8192, tip at 9200, near-worst stride distance 1008):

| Case | Before/after W-4 |
|---|---:|
| First evaluation (includes baseline verification) | 788 ms |
| Same-tip cached evaluation | 8 ms |
| Same-epoch tip extension after the fix | 3 ms |
| Full re-probe (tip change across an epoch boundary) | 640-652 ms (~5.4% of the 12 s slot) |

The gate remembers the proven tip and reuses its proof only while the new tip
strictly descends from it in the same floor checkpoint, chain epoch, slot
epoch, slotsPerEpoch and era; a reorg or epoch change fails the ancestry check
and re-probes fully. The tip hash remains in the memo key.

Test: `w4ExtensionReusesTheProvenTipAndAReorgReProbes`.

Fast in-memory mock check (added by the X-6 follow-up and labelled as a mock by
Y-5; it is a relative regression check, **not** the PostgreSQL production cost):

```bash
bash helper/gate-timing.sh
```

Current-tree mock result on the deterministic in-memory fixture
(`ImportedFloorValidatorGateTest#x6W4GateTimingIsRepeatableFromTheTestTree`,
chainlength 10000):

```text
GATE_TIMING_MOCK chainlength=10000 firstMs=48.056306 cachedMs=6.24622 extensionMs=1.186786 fullReprobeMs=4.253326
```

The mock timing is in-memory and JVM-dependent; it must not be compared to the
PostgreSQL figures above. The PostgreSQL timing test records PROPOSE and BUILD
separately in the X/Y follow-up record.

### W-5. Builder failures lost their log line

- `isCurrentBlockBuilder` logs every failure at debug before the enforced
  deferral publish call, so a node without a floor or with a non-transient
  failure keeps a trace.

### W-6. The M-7 decision lacks reproducible evidence

- The V-5 experiment is committed as `ImportedFollowerActiveSetDbTest` (4
  real-PostgreSQL cases, 0 failures, 0 skipped).
- `SnapshotSyncDbTest.realPostgresSnapshotSyncPreservesAPreFloorStakeconfRow`
  exports and imports a real snapshot with a pre-floor deposit and proves its
  `stakeconf` and `stakeact` rows survive.
- The tested valid path does not produce the absent-row truncation state; it
  remains reachable only if the source/import lacks the row. The X-5 follow-up
  adds deposits below the confirmed window to settle that scope. Defer remains
  the operator's selected direction for M-7; no block-acceptance change was
  made.

### W-7. Stale records

- Corrected the CR-8 test name and diagnostic description, removed
  `getDagRoot` / `executeGhost` from the M-3 probe records and cited
  `ghostHeadReadDeferralIsToleratedByTheGate`, added the tip hash and W-4 reuse
  to the M-5 record, added membership images to the M-6 baseline key record,
  and replaced the stale "Do not commit" opening in
  `plan/consensus-review-2027-01-01.md`.

## Commands and results

All commands were run from the repository root on the committed W tree
(`0491ba17f`, with code at `d03ab42e7`).

| Command | Exit | Result |
|---|---:|---|
| `mvn -q -DskipTests package` | 0 | package succeeded (6.34 s) |
| `mvn -B verify` (with PostgreSQL) | 0 | `BUILD SUCCESS`: all 8 modules SUCCESS, reactor total 44:08 (command elapsed 44:10); 0 failures, 0 errors |
| `mvn -B -pl bigt-ai-servercore -am -Dtest=ImportedFloorValidatorGateTest -Dsurefire.failIfNoSpecifiedTests=false test` | 0 | 58 tests, 0 failures, 0 errors, 0 skipped |
| `mvn -B -pl bigt-ai-servercore -am -Dtest=ValidatorKeyDiagnosticTest -Dsurefire.failIfNoSpecifiedTests=false test` | 0 | 4 tests, 0 failures, 0 errors, 0 skipped |
| `mvn -B -pl bigt-ai-servercore -am -Dtest=ImportedFollowerActiveSetDbTest -Dsurefire.failIfNoSpecifiedTests=false test` | 0 | 4 PostgreSQL tests, 0 failures, 0 errors, 0 skipped |
| `mvn -B -pl bigt-ai-servercore -am -Dtest=SnapshotSyncDbTest -Dsurefire.failIfNoSpecifiedTests=false test` | 0 | 4 PostgreSQL tests, 0 failures, 0 errors, 0 skipped |
| `helper/check-layer-deps.sh` | 0 | OK |
| `git diff --check` | 0 | OK |
