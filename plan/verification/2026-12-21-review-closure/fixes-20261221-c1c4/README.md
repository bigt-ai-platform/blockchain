# Consensus review closure follow-up - 2026-12-21 (C1 fail-closed and C4 fork rule)

Evidence for the re-review findings after `fixes-20261221/`.

Code commits on `main` (unconditional from genesis, no activation epoch or
height):

- `97f52b046` - C1 fail closed on incomplete or missing duty history
- `307f9c558` - C4 order equal-length forks by proposal slot, not hash
- `4f4c46300` - opt `PoSTest#testDutyProtectionAcrossRestart` into the C1
  operator migration floor (the test is about post-signing restart protection)
- `40c7574aa` - refine the fresh-activation window to the first signable epoch
- `82f311003` - allow configured genesis seeds a narrow epoch-1/2 first-vote
  bootstrap window (found by the production mesh stalling when a validator's
  first wall-clock slot landed after chain epoch 1)
- `9b80877cb` - revert `5a241a649` ("Finish prod/test local ORDER reset
  rehearsal harness") so the unrelated harness changes are no longer on the
  consensus branch; the original working-tree changes (`.gitignore`,
  `helper/prod/prod-order-reset.sh`, `helper/prod/reset-order.md`) are preserved
  uncommitted and are not part of any consensus or verification commit.

## Findings

| ID | Status | Change and evidence |
|---|---|---|
| C1 | Fixed | `ValidatorDutyService.reserveAttestation` no longer treats a missing per-key duty row on a live chain as a fresh validator. A missing row is only seeded without a floor for a genuinely fresh activation: a future/current activation epoch, the first signable epoch after activation, or a configured genesis seed within the narrow epoch-0/1/2 bootstrap window (its first wall-clock slot can land after the chain has crossed epoch 1; after epoch 2 a missing row fails closed). Otherwise the guard walks the confirmed reward chain within the attestation lookback: a conflict refuses (existing), and now an incomplete walk (pruned/unconfirmed/missing block, cycle, missing parent, or lookback bound) and a complete walk with no visible vote for an already-active validator both fail closed. Refusal installs nothing and requires the existing `pos.duty.migrateLegacy=true` plus `pos.duty.migrateLegacyFloorEpoch` authorization. **Red:** `DutyRestoredDatabaseReplayDbTest.aPriorVoteOnlyInAnUnconfirmedBeaconStillFailsClosed` failed (`expected: <false> but was: <true>`) and `PosConsensusHardeningTest.prunedDutyHistoryWalkFailsClosed` failed (`expected: <false> but was: <true>`) on baseline `9b80877cb`. **Green:** `DutyRestoredDatabaseReplayDbTest` 4/4 (real PostgreSQL; includes unconfirmed/losing-branch history, explicit operator floor, and genuinely fresh activation), `PosConsensusHardeningTest` 49/49, and the production-parameter mesh reaches finality with no duty refusals. |
| C4 | Implemented (rule change, unconditional from genesis) | `GhostService.preferCandidate` no longer falls back to `candidateSibling.hash > currentSibling.hash`. The shared `compareProposalOrder` rule orders equal-length siblings by the consensus-bound proposal slot (earlier wins), then block time (earlier wins), and returns no preference when indistinguishable. The same comparator replaces the hash-descending tie-break in `executeGhost`. Existing target-vs-head vote attribution in `shouldAdoptBranch` still decides first; the hash is never consulted. Indistinguishable same-slot/same-time siblings (proposer equivocation) defer (`UNKNOWN` in fork order; GHOST stays at the parent) instead of a hash-picked one-block reorg. **Red:** `IntraEpochHeadVoteForkChoiceTest.equalLengthTieWithoutDistinguishingVotesUsesEarlierSlotNotHash` failed (`the earlier-slot sibling tipA must win over tipB ==> expected: <true> but was: <false>`) on baseline where the pre-condition forces the losing later-slot sibling to have the higher hash. **Green:** `IntraEpochHeadVoteForkChoiceTest` 2/2, `RejectionHistoryForkChoiceTest` 7/7, `ParallelBranchReconcileTest` 6/6, `VoteDirectionReconcileTest` 3/3. **Approval record:** this session's task ("address every outstanding review finding") directed implementation of the approval-gated C4 rule. Because a consensus rule changed, deployment still requires a fresh L0/ORDER genesis and one coordinated image at the recorded SHA-256; no activation height/fallback was added. |
| G1 | Local gate green; Docker gate still blocked | `mvn -q -DskipTests package` exit 0; `helper/check-layer-deps.sh` prints `layer-dependency guard: OK`; `mvn -B verify` on final code HEAD `82f311003` is **BUILD SUCCESS** (exit 0, 26:53 min, all 8 modules, `mvn-verify.log.gz`). Final jar SHA-256 `5057cb12844f4063c759d8b095c61feb3de2fd4893770ded12a3480d3321c3fa` (`jar-sha256.txt`). Local production-parameter 5-node mesh on that exact jar: **PASS** (stages 1-6, all five on finalized epoch 9 / `57138ef3b2f2…`, `slashed total: 0`; `local-mesh-driver.log`, `local-mesh/`). Docker is unavailable on this host (`docker-unavailable.log`), so `helper/fulltest/run-tests.sh`, `fault-drill-5.sh`, `leak-drill-5.sh`, `seed-outage-drill.sh`, and container `/app/app.jar` SHA-256 parity remain unrun acceptance items. |
| Unreported commit | Fixed | `5a241a649` was confirmed to contain only the pre-existing unrelated harness files (`.gitignore`, `helper/prod/prod-order-reset.sh`, `helper/prod/reset-order.md`). `9b80877cb` reverts it and the original diff was reapplied uncommitted, preserving the working-tree changes without including them in the consensus branch or verification scope. |

## Evidence files

- `c1-c4-red.log` - new regressions run against the pre-fix baseline worktree.
- `targeted-green.log` - targeted fork-choice/GHOST/C1 suite after fixes.
- `mvn-package.log`, `mvn-package.exit` - final package gate.
- `check-layer-deps.log`, `check-layer-deps.exit` - layer dependency guard.
- `mvn-verify.log.gz`, `mvn-verify.exit` - full verify gate on the final tree.
- `jar-sha256.txt` - exact final executable jar SHA-256.
- `local-mesh-driver.log`, `local-mesh/` - exact-final-jar production-parameter
  mesh run summary, snapshots, API/DB assertions and `node-logs.tar.gz`.
- `docker-unavailable.log` - Docker unavailability on this host.
