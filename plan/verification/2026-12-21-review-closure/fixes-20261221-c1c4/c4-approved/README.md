# C4 approval and re-application - 2026-12-21

## Approval record

The user explicitly approved re-merging the pending C4 slot-ordering rule on
2026-12-21T19:14:30Z, in direct response to the request to re-merge
`consensus/c4-slot-order-pending-approval` with a fresh L0/ORDER genesis and one
coordinated node image. This satisfies the `AGENTS.md` requirement for
explicit confirmation of a consensus rule change. The earlier application
(`307f9c558`) had been reverted in `94cfba6bc` because that explicit approval
was missing.

The approved rule is a consensus rule active from genesis. It has no
activation epoch or height and no legacy fallback. Deployment still requires a
fresh L0/ORDER genesis and one coordinated image on every node; an existing
chain cannot adopt it without that reset.

## Code commits on `main`

- `6a391778f` - `fix(consensus): order equal-length forks by proposal slot, not hash (C4)`
  (cherry-pick of pending branch commit `2a1e94c57`, itself the net change of
  the reverted `307f9c558`).
- `5fa2392d3` - `fix(consensus): defer same-slot forks instead of breaking ties by block time (C4)`
  (cherry-pick of `4446b6de0`).
- `4f4083ccf` - `test(consensus): expect slot-less siblings to defer in pending C4 rule`
  (cherry-pick of `b00df0ea0`).

The pending branch also carried `18e388f06` (public override signature fix),
already present on `main` as `6bd9d5b80`; it was not duplicated.

## Rule

`GhostService.compareProposalOrder` orders two equal-length reward siblings by
the consensus-bound proposal slot carried in `SlotData` (earlier slot wins).
Same-slot siblings, and siblings whose slot metadata is missing or unreadable,
are indistinguishable and defer. Block hash and proposer-controlled block time
are never consulted. `executeGhost` and `preferCandidate`/`shouldAdoptBranch`
share the comparator, so GHOST and the proposer/verifier fork order cannot
disagree. Existing target-vs-head vote and stake attribution still decides
before the tie-break. Indistinguishable same-slot siblings defer
(`AdoptDecision.UNKNOWN`; GHOST stays at the parent) instead of letting a
re-hash or a timestamp change force a one-block reorg.

## Tests and gates

- Targeted C4 tests on `main` at `4f4083ccf`: `IntraEpochHeadVoteForkChoiceTest`
  2 tests, 0 failures, 0 errors, 0 skipped; `RejectionHistoryForkChoiceTest`
  7 tests, 0 failures, 0 errors, 0 skipped (`targeted-c4.log`,
  `targeted-c4.exit`, `targeted-c4-counts.txt`).
- Full clean `mvn -B verify` on code HEAD `4f4083ccf`: **BUILD SUCCESS**,
  exit 0, all 8 modules (`mvn-verify.log.gz`, `mvn-verify.exit`).
- Exact artifact parity: host jar SHA-256
  `f7e0341ac65ccf61941cf7076ce40d641ba1ae7d591761b3e7cfad9db819ca08`
  (`jar-sha256.txt`); Docker image `layer0-server:review-2026-12-21-c4`, id
  `sha256:7a8517e00efb6e8ccdafdc21e5c13e9ea1ea7ec44567430f20b1e4182fdcdd96`;
  container `/app/app.jar` SHA-256 matches the host jar
  (`docker-image-parity.txt`).
- `helper/check-layer-deps.sh`: `layer-dependency guard: OK`
  (`check-layer-deps.log`, `.exit`).
- `run-tests.sh` on the exact image: exit 0, `All tests passed.`
  (`docker-run-tests.log.gz`, `docker-run-tests.exit`).
- `fault-drill-5.sh`: exit 0 (`docker-fault-drill-5.log`, `.exit`).
- `seed-outage-drill.sh`: exit 0 with `PRE_FINALITY_ATTEMPTS=400`,
  `RESUME_ATTEMPTS=800`, `CONVERGE_ATTEMPTS=400` (`docker-seed-outage-drill.log`,
  `.exit`): finality resumed epoch 1 -> 5 and all five nodes agreed on
  `c0ea97abce70090d...`.
- `leak-drill-5.sh`: exit 0 with `PRE_FINALITY_ATTEMPTS=400`,
  `LEAK_MAX_WAIT=7200`, `CONVERGE_MAX_WAIT=3600`
  (`docker-leak-drill-5.log`, `.exit`): pre-outage cl=98 finalizedEpoch=1;
  2/5 offline; the leak restored finality epoch 1 -> 8 and all five nodes
  agreed on `7fde811a4000fc02...` after restart. The first leak attempt
  (`docker-leak-drill-5-attempt1-midrun-script-change.log`, `.exit`) failed
  with a shell syntax error because concurrent commit `a6e145fb6` replaced
  `helper/fulltest/leak-drill-5.sh` while it was running; the rerun uses that
  updated harness and passed.

## Scope note

All Maven and Docker evidence above is for the C4 code tree `4f4083ccf`. While
the gates were running, two concurrent commits landed on `main`:
`a6e145fb6` (test harness CPU/IO and drill progress; used by the passing leak
rerun) and `d93813943` (unrelated stablecoin policy hardening). They are not
part of this C4 evidence, and the recorded jar/image SHA-256 is for
`4f4083ccf`. Re-cut the final shipping image from the eventual branch head and
re-gate the combined tree before deployment.

## Deployment requirement

Every L0 and ORDER node must run the same image built from this tree, starting
from a fresh L0/ORDER genesis. Do not deploy this build onto an existing chain:
the fork-choice rule changes from genesis and a mixed image mesh forks.

## Evidence files

- `code-head.txt`, `targeted-c4.log`, `targeted-c4.exit`, `targeted-c4-counts.txt`.
- `mvn-verify.log.gz`, `mvn-verify.exit`, `check-layer-deps.log`,
  `check-layer-deps.exit`.
- `jar-sha256.txt`, `docker-build.log`, `docker-build.exit`,
  `docker-image-parity.txt`.
- `docker-run-tests.log.gz`, `docker-run-tests.exit`.
- `docker-fault-drill-5.log`, `docker-fault-drill-5.exit`.
- `docker-seed-outage-drill.log`, `docker-seed-outage-drill.exit`.
- `docker-leak-drill-5.log`, `docker-leak-drill-5.exit`, and the failed
  concurrent-edit attempt `docker-leak-drill-5-attempt1-midrun-script-change.log`,
  `.exit`.
