# Consensus review closure follow-up - 2026-12-21 (C1 fail-closed and C4 fork rule)

This closure is superseded by the re-review remediation in `re-review/README.md`.
The original pass below implemented C4 on `main` without the explicit user
approval required by `AGENTS.md`; that consensus change was reverted in
`94cfba6bc` and preserved on branch `consensus/c4-slot-order-pending-approval`.
The user then explicitly approved the rule on 2026-12-21T19:14:30Z, and it was
re-applied to `main` in `6a391778f`, `5fa2392d3`, `4f4083ccf` (see
`c4-approved/README.md`; deployment still requires a fresh L0/ORDER genesis
and one coordinated image). C1 was kept and tightened further (only
`activated > chainEpoch` may seed a missing duty guard). The Docker acceptance
gate was subsequently run on the exact prior jar and image and passes; see
`re-review/README.md` for that evidence and `c4-approved/README.md` for the
current approved-C4 run.

Final state on `main`:

- C1 fix: `ba6387ffe`, plus the test compile fix `6bd9d5b80` and revised
  PostgreSQL regressions `a245f9b85`. `ValidatorDutyService` now fails closed
  for every activation with a signing window; only `activated > chainEpoch`
  may seed without an explicit operator floor. `DutyRestoredDatabaseReplayDbTest`
  is 7/7 against PostgreSQL.
- C4: `94cfba6bc` reverted `307f9c558` while approval was missing. After
  explicit user approval on 2026-12-21T19:14:30Z the time-free slot-ordering
  rule was re-applied in `6a391778f`, `5fa2392d3`, `4f4083ccf`. Deployment
  requires a fresh L0/ORDER genesis and one coordinated image.
- Harness/doc: `ec9ce15d4` adds the explicit duty migration floor for the
  disposable L0 test chain and documents the fresh-chain bootstrap rule.
- The unrelated prod-reset commits were moved off `main` to branch
  `prod-reset-2026-12-21`; untracked `helper/prod/*-snapshots/` artifacts are
  not part of the consensus branch.
- The branch also contains the test-harness commit `d40946f64` (stop local
  Kafka on exit). No production source change was made after `6bd9d5b80`.

## Earlier pass (historical, before the C4 revert)

Code commits at that time:

- `97f52b046` - C1 fail closed on incomplete or missing duty history.
- `307f9c558` - C4 order equal-length forks by proposal slot, not hash
  (reverted by `94cfba6bc`).
- `4f4c46300` - opt `PoSTest#testDutyProtectionAcrossRestart` into the C1
  operator migration floor (the test is about post-signing restart protection).
- `40c7574aa` - refine the fresh-activation window to the first signable epoch.
- `82f311003` - allow configured genesis seeds a narrow epoch-1/2 first-vote
  bootstrap window (later removed by `ba6387ffe` because it was fail-open for
  any key with a signing window).
- `9b80877cb` - revert `5a241a649` ("Finish prod/test local ORDER reset
  rehearsal harness") so unrelated harness changes were not on the consensus
  branch.

Historical C1 details: `ValidatorDutyService.reserveAttestation` stopped
treating a missing per-key duty row on a live chain as a fresh validator and
walked the confirmed reward chain, failing closed on conflict, incomplete walk
or no visible vote unless the explicit operator migration floor was supplied.
Red evidence: `DutyRestoredDatabaseReplayDbTest.aPriorVoteOnlyInAnUnconfirmedBeaconStillFailsClosed`
and `PosConsensusHardeningTest.prunedDutyHistoryWalkFailsClosed` failed on
baseline `9b80877cb`. That closure was tightened by `ba6387ffe` and the
regressions revised by `a245f9b85`.

Historical C4 details (now reverted): `GhostService.preferCandidate` stopped
falling back to `candidateSibling.hash > currentSibling.hash` and used a
shared `compareProposalOrder` by proposal slot; the follow-up worktree commit
`4446b6de0` removes block time from that comparator as well. Red/green:
`IntraEpochHeadVoteForkChoiceTest` and `RejectionHistoryForkChoiceTest` passed
on the pending branch (2/2 and 7/7); on `main` the original hash tie-break is
restored.

Historical G1 state: local `mvn -B verify` and the local production-parameter
mesh passed on the then-final jar
`5057cb12844f4063c759d8b095c61feb3de2fd4893770ded12a3480d3321c3fa`, while
Docker was unavailable. The Docker gate was later completed on the re-review
jar `4a73a8df4db95287dea68d381bad34a356c81399aaf444df9deb4c3d559f2703`
(`re-review/`), including `/app/app.jar` parity, `run-tests.sh`,
`fault-drill-5.sh`, `seed-outage-drill.sh` and `leak-drill-5.sh`.

## Evidence files in this directory

- `c1-c4-red.log`, `targeted-green.log`, `c1c4-targeted.log` - historical
  red/green runs before the C4 revert.
- `mvn-package.log`, `mvn-package.exit`, `mvn-verify.log.gz`,
  `mvn-verify.exit` - historical local gates on `82f311003`.
- `check-layer-deps.log`, `check-layer-deps.exit` - historical guard.
- `local-mesh-driver.log`, `local-mesh/` - historical production-parameter mesh.
- `docker-unavailable.log` - historical Docker unavailability on this host.
- `re-review/` - current re-review evidence, exact final jar/image parity,
  refreshed gates and Docker acceptance runs.
