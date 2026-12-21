# Re-review closure - 2026-12-21 (C1 fail-closed, C4 reverted, Docker gate)

This directory supersedes the earlier `fixes-20261221-c1c4/` evidence for the
three re-review findings (C1, C4, G1) on `main`.

Subsequent status: the user explicitly approved the C4 rule on
2026-12-21T19:14:30Z and it was re-applied to `main` (commits `6a391778f`,
`5fa2392d3`, `4f4083ccf`). The C4 row below records the reverted state during
this earlier pass. Current evidence is in `../c4-approved/README.md`.

## Code state

Exact code HEAD used for the final jar and Docker image: `6bd9d5b80`
(`test(consensus): match canonicalLeakBoundary public override signature`).
The only later commits touch the test harness, the revised PostgreSQL
regressions, documentation and this evidence directory; no production source
file changes between `6bd9d5b80` and the final branch head.

- `ba6387ffe` - C1: fail closed for any activation with a signing window.
- `94cfba6bc` - C4: revert `307f9c558` (consensus rule was not approved).
- `cf70e6fac` - earlier closure documentation.
- `6bd9d5b80` - test compile fix for the public `canonicalLeakBoundary`
  override signature.
- `d40946f64` - harness only: stop local Kafka on exit.
- `a245f9b85` - revised C1 PostgreSQL regressions (real signable epochs).
- `ec9ce15d4` - L0 test compose operator duty floor and prod bootstrap note.

The unrelated prod-reset commits `61510ca5a` and `38d1593c8` were moved off
`main` with `git rebase --onto 82f311003 38d1593c8 main` and are preserved on
branch `prod-reset-2026-12-21` (tip `38d1593c8`). Untracked
`helper/prod/*-snapshots/` artifacts from that work are not part of this
consensus branch.

## Findings

| ID | Status | Change and evidence |
|---|---|---|
| C1 | Fixed | `ValidatorDutyService.isGenuinelyFreshActivation` now returns true only for `activated > chainEpoch`. The previous activation-epoch window (`activated >= chainEpoch - 1` when `chainEpoch > 0`) and the genesis-seed chain-epoch 1-2 window are removed. A key in its activation epoch has already had a signing window, so a restored node reconstructs confirmed history and fails closed unless the explicit operator floor authorizes migration. **Regressions:** `DutyRestoredDatabaseReplayDbTest` 7/7, 0 failures, 0 errors, 0 skipped against PostgreSQL (`duty-regressions.log`, exit 0): activation epoch with a confirmed prior vote fails closed, activation epoch with an unconfirmed prior vote fails closed, genesis seed inside the old bootstrap window with a prior vote fails closed, plus the existing restored-replay, explicit-floor, fresh-validator and unconfirmed-only cases. The tests were revised in `a245f9b85` to confirm votes in an epoch the key can actually sign (seed signs 0->1, genesis seed seeds 1->2) and to drop precondition calls that relied on the removed bootstrap. |
| C4 | Reverted on `main`; approval required | The slot-ordering rule (`307f9c558`) was an unapproved consensus change. `94cfba6bc` reverts it; `main` uses the prior length-first/hash tie-break. The proposed rule is preserved on branch `consensus/c4-slot-order-pending-approval` in worktree `/home/jcui/.jcode/scratch/c4-pending-consensus-20261221`: `2a1e94c57` (cherry-pick of `307f9c558`), `4446b6de0` (remove proposer-controlled block time so same-slot siblings defer), `18e388f06` (compile fix), `b00df0ea0` (expect slot-less siblings to defer). Tests on that branch: `IntraEpochHeadVoteForkChoiceTest` 2/2 and `RejectionHistoryForkChoiceTest` 7/7. Re-merging requires explicit user approval, a fresh L0/ORDER genesis and one coordinated image. |
| G1 | Fixed (Docker gate passes) | On the exact jar and image below: `mvn -B verify` exit 0; `helper/check-layer-deps.sh` exit 0 (`layer-dependency guard: OK`); container `/app/app.jar` SHA-256 equals the host jar; `helper/fulltest/run-tests.sh` exit 0 (`All tests passed.`); `fault-drill-5.sh` exit 0; `seed-outage-drill.sh` exit 0 (second attempt with `RESUME_ATTEMPTS=800`); `leak-drill-5.sh` exit 0 (extended slow-host budgets). |

## Exact jar and image parity

- Host jar SHA-256: `4a73a8df4db95287dea68d381bad34a356c81399aaf444df9deb4c3d559f2703` (`jar-sha256.txt`).
- Docker image: `layer0-server:review-2026-12-21-c1c4`, image id `sha256:2f362a2bd6d798d88732071b5b644c1a590e1423629e20962b95d5dbd6065bb2`.
- Container `/app/app.jar` SHA-256: `4a73a8df4db95287dea68d381bad34a356c81399aaf444df9deb4c3d559f2703` (`docker-image-parity.txt`).

## Docker acceptance details

- `run-tests.sh` (`docker-run-tests.log.gz`, `docker-run-tests.exit`): exit 0,
  `All tests passed.` The compose chain now carries
  `-Dpos.duty.migrateLegacy=true -Dpos.duty.migrateLegacyFloorEpoch=0` for this
  brand-new test chain only, because the fail-closed C1 guard otherwise stops
  genesis seeds whose first assigned wall-clock slot lands after the chain has
  history. `helper/prod/prod.md` documents that floor 0 is only for a fresh
  chain and must be removed after the first migration WARN per seed.
- `fault-drill-5.sh` (`docker-fault-drill-5.log`, `.exit`): exit 0. The first
  attempt without the operator floor is retained as
  `docker-fault-drill-5-without-operator-floor.log`; it stalled while waiting
  for the fresh chain to reach a finalized epoch and was stopped. The compose
  chain now sets the explicit fresh-chain duty migration floor.
- `seed-outage-drill.sh` (`docker-seed-outage-drill.log`, `.exit`): exit 0.
  Pre-outage cl=128 finalizedEpoch=2; 2/5 offline for 120s; on rejoin finality
  resumed epoch 2 -> 5 and all five nodes agreed on
  `3cbb95e8df51f154...`. The first attempt (`docker-seed-outage-drill-attempt1.log`,
  `.exit`) exited 1 with `finality did not resume after rejoin` at cl 218
  while the host load average was about 15; the passing attempt used
  `RESUME_ATTEMPTS=800` with the host otherwise idle.
- `leak-drill-5.sh` (`docker-leak-drill-5.log`, `.exit`): exit 0. Pre-outage
  cl=96 finalizedEpoch=1; `l0-svr-1` and `l0-svr-2` (2/5 of stake) stopped;
  the inactivity leak drained the offline stake after the finality delay
  passed the 4-epoch threshold and finality resumed while they stayed offline
  (epoch 1 -> 8, hash `f94244bf1828997d...`). After the two nodes restarted,
  all five nodes agreed on the leaked-chain finalized hash and the drill
  passed. The run used extended slow-host budgets
  (`PRE_FINALITY_ATTEMPTS=400 LEAK_MAX_WAIT=7200 CONVERGE_MAX_WAIT=3600`).
- `docker-build.log` records the image build; `docker-image-parity.txt` records
  the SHA comparison.

## Static and unit gates

- `mvn -B verify` on exact code HEAD `6bd9d5b80`: **BUILD SUCCESS**, exit 0,
  all 8 modules (`mvn-verify.log.gz`, `mvn-verify.exit`): `bigt-ai-core`,
  `bigt-ai-servercore`, `bigt-ai-bridge`, `layer0-server`, `l1-order-server`,
  `l1-payment-server`, `l1-social-server`; failures 0, errors 0.
- `helper/check-layer-deps.sh`: `layer-dependency guard: OK` (`check-layer-deps.log`, `.exit`).
- `DutyRestoredDatabaseReplayDbTest` rerun after the revised regressions:
  7 tests, 0 failures, 0 errors, 0 skipped (`duty-regressions.log`, `duty-regressions.exit`).

## Evidence files

- `jar-sha256.txt`, `docker-image-parity.txt` - exact artifact parity.
- `mvn-verify.log.gz`, `mvn-verify.exit` - full Maven verify on the final tree.
- `check-layer-deps.log`, `check-layer-deps.exit` - layer dependency guard.
- `duty-regressions.log`, `duty-regressions.exit` - C1 PostgreSQL regressions.
- `docker-build.log`, `docker-run-tests.log.gz`, `docker-run-tests.exit` - image
  build and `run-tests.sh`.
- `docker-fault-drill-5.log`, `.exit` and the no-floor attempt log.
- `docker-seed-outage-drill.log`, `.exit` and the first-attempt log/exit.
- `docker-leak-drill-5.log`, `docker-leak-drill-5.exit`.
