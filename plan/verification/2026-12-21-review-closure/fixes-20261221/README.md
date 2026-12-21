# Consensus review fixes - 2026-12-21

Follow-up re-review closure (C1 partial fail-closed completion, C4
equal-length fork rule, and the unrelated-commit cleanup) is recorded in
`../fixes-20261221-c1c4/README.md`.

Code commits on `main` (no activation epoch or height added, no consensus rule
changed, unrelated working-tree files preserved):

- `26d3df661` - C1 restored-database duty replay
- `715577b40` - C2 typed local response-cap signal
- `5ae1936d1` - C3 over-budget peer quarantine
- `7f27fcdfd` - C5 retire `supportedChainLength`

C4 remains approval-gated and was not implemented (see below).

## Findings

| ID | Status | Change / evidence |
|---|---|---|
| C1 | Fixed | On a live chain (`getMaxConfirmedReward().chainlength > 0`) a missing per-key duty row is no longer treated as a fresh validator. `ValidatorDutyService.reconstructChainVisibleLastVote` walks the confirmed reward chain within the attestation lookback and recovers the validator's last signature-valid embedded attestation. A conflicting same-target/regressing candidate is refused unless the operator sets `pos.duty.migrateLegacy=true` plus a floor strictly below the candidate target epoch. A validator with no chain-visible prior vote (fresh bootstrap) still signs. `DutyRestoredDatabaseReplayDbTest` (PostgreSQL, 3/3): signs and embeds a vote in a confirmed beacon, deletes the duty rows, replays the same target epoch, asserts refusal and zero slash rows; covers explicit floor and fresh-validator bootstrap. Baseline red: `aRestoredDatabaseOnALiveChainRefusesToReplayTheSameTargetEpoch` and the floor test both failed (`expected: <false> but was: <true>`). |
| C2 | Fixed | `OkHttp3Util.readBodyCapped` throws the new typed `ResponseTooLargeException`; `SyncBlockService.isResponseCapFailure` matches only that type. A peer error envelope whose message contains `response from ... is too large` is now recorded as a peer failure and sync falls through to the honest peer instead of aborting paged sync. `SyncResponseCapSpoofTest` (2/2) uses real local HTTP stubs (spoofed error envelope + honest peer) and asserts fallback, range completion, quarantine at 3 failures, and typed classification. Baseline red: spoof test threw `ServerErrorException`; typed classification test expected false but was true. |
| C3 | Fixed | A paged response is no longer recorded as a peer success inside `fetchChainRangePageWithFallbackValidated` before the caller's cumulative block/byte budget check. `fetchChainRangePagedValidated` records success only after the page is accepted; the fallback also rejects a page exceeding the byte cap. Dense-window bounds are overridable for tests. `SyncOverBudgetPeerQuarantineTest` (1/1) returns a valid but over-budget page each cycle and asserts the hostile peer reaches the threshold, is skipped, and the honest peer serves the whole range. Baseline red: the over-budget test failed before quarantine (repeated `recordSuccess` reset the score). |
| C4 | Blocked on explicit approval | Equal-length inside-epoch fork choice still falls back to `candidateSibling.hash` when no latest vote names either branch. The existing head-vote fallback (`GhostService.java:975`) attributes votes whose head is on a branch, including votes whose target checkpoint is shared; the remaining grind case is an equal-length split where all latest votes name the split/shared history, so the tie is hash-based. Changing that is a consensus rule change and requires explicit user approval plus a fresh genesis and one coordinated image. Not applied. |
| C5 | Fixed | Removed the retired `SyncBlockService.supportedChainLength` selector, its unused `advertised` list/log, and the obsolete low-quorum vectors. `SyncTargetSelectionTest` keeps the requester-host dedup coverage. No production call site depends on the removed behavior. |

## Verification

- Red evidence: `c1-c2-c3-red.log`; final targeted green run: `targeted-green.log`.
- `mvn -B verify` on the code tree: **BUILD SUCCESS**, exit 0, 25:56 min, all
 8 modules, failures 0, errors 0 (`mvn-verify.log.gz`, `mvn-verify.exit`).
  Named regressions: `DutyRestoredDatabaseReplayDbTest` 3/3,
  `SyncResponseCapSpoofTest` 2/2, `SyncOverBudgetPeerQuarantineTest` 1/1,
  `PosConsensusHardeningTest` 48/48, `SyncTargetSelectionTest` 1/1.
- `mvn -q -DskipTests package`: exit 0 (`mvn-package.exit`).
- `helper/check-layer-deps.sh`: `layer-dependency guard: OK`
  (`check-layer-deps.log`).
- Local production-parameter 5-node mesh on the exact final packaged jar
  `03ce5ec0…` (`local-mesh-final/`, exit 0, `local-mesh-final-driver.log`):
  - stage 1 fresh finality: all five finalized epoch 2, chainlength 32;
  - stage 2 kill -9/restart: all five converged at chainlength 33;
  - stage 3 2/5 outage: live nodes advanced 33 -> 35 with finalized checkpoint
    fixed;
  - stage 4 rejoin: all five converged at finalized epoch 3, chainlength 48;
  - stage 5 node-5 empty-database replay: all five converged at finalized
    epoch 3, chainlength 52, `slashed = 0`;
  - stage 6 equal-length branches (`cl53` heads `2c798a48…` / `d811dafe…`):
    all five healed at finalized epoch 6, chainlength 64, head `c2bc0285…`,
    finalized `036a5481…`, `slashed total: 0`;
  - final snapshot: all five agreed on head `c2bc0285…`, finalized
    `036a5481…` (epoch 6), 5 deposits, 0 slashed, total bond `160000000000`.
  - `node-logs.tar.gz` is retained; regenerable `runtime/` jars were removed.
- A first local mesh run on the earlier verify-built jar `3c1b4ad…` also passed
  all stages with `slashed total: 0` (`local-mesh-driver.log`). The repackage
  after that run changed only the zip hash (timestamp-bearing build); the final
  mesh run above is on the exact final package jar `03ce5ec0…`.
- Docker is unavailable on this host (`docker-unavailable.log`,
  `docker-exit:1`). Therefore `helper/fulltest/run-tests.sh`,
  `fault-drill-5.sh`, `leak-drill-5.sh`, `seed-outage-drill.sh`, and container
  `/app/app.jar` SHA-256 parity remain **unrun** acceptance items (G1 gap).
  The local production-parameter mesh covers the stage-5 fresh-database replay
  and 2/5 outage/rejoin paths, but not the Docker image harness.
