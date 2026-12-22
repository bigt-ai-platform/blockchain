# 2026-12-23 re-review fixes (baseline `799348cc4`)

PostgreSQL-backed red tests were written and run first for all five findings.
Local-hardening C-2 and M-1 are merged on `main`; the three acceptance-rule
repairs C-1, H-1 and H-2 are implemented with their tests on
`consensus/2026-12-23-review-pending-approval` and are NOT merged because
`AGENTS.md` requires explicit user approval for a consensus rule change on an
existing chain.

| Item | Status | Commit | Red log | Green log |
|---|---|---|---|---|
| C-2 GHOST local stake/tip/clock | Merged `main` | `6e8e39c7e` | `red-c2-m1.log` | `green-c2-m1.log`, `green-related.log` |
| M-1 raw-store confirmation reads | Merged `main` | `b78448322`, `91cb32fb7` | `red-c2-m1.log` | `green-c2-m1.log`, `green-related.log`, `green-m1-followup.log` |
| C-1 unconfirmed security token | Pending approval branch | `799afb3e9` | `red-c1-h1.log` | `pending-branch-targeted-green.log`, `pending-branch-related-green.log`, `pending-branch-rebased-green.log` |
| H-1 claim pay gate at chainlength 0 | Pending approval branch | `e2e591cdf` | `red-c1-h1.log` | `pending-branch-targeted-green.log`, `pending-branch-related-green.log`, `pending-branch-rebased-green.log` |
| H-2 policy continuity vs delayed binding | Pending approval branch | `3436b5f01` | `red-h2.log` | `pending-branch-targeted-green.log`, `pending-branch-related-green.log`, `pending-branch-rebased-green.log` |

Red assertions (baseline `799348cc4` or pending branch without the fix):

- C-1 `SecurityUnconfirmedTokenPreConfirmDbTest`: `accepted expected: <[]> but was: <[85df126d...]>`.
- C-2 `GhostForkChoiceLocalStateDbTest`: `expected childB head ... but was: branchA head` (node X with a local unconfirmed STAKE row, different confirmed tip and wall-clock slotsight chose A).
- H-1 `SecurityClaimPayChainlengthZeroDbTest`: `expected: <false> but was: <true>` at chainlength 0.
- H-2 `StablecoinPolicyDelayContinuityDbTest`: `expected: <true> but was: <false>` for v2 naming confirmed v1 while v1 is not yet binding.
- M-1 `RawStoreConsensusReadGuardDbTest`: `accepted expected: <[policy-accepted]> but was: <[]>` (node X's local confirmed policy row vetoed a transfer that node Y accepted).

Fixes:

- **C-2:** `GhostService.executeGhost` derives LMD votes from the stored reward
  DAG below the chain-derived fork-choice root instead of the node's confirmed
  tip, weights each vote by the active stake of the branch its target names
  instead of the local stake row, uses the same branch-derived authority in
  `processAttestation`/`observeBeacon`, and no longer applies the wall-clock
  `slotsight` proposer boost. The confirmed-tip read remains only as a
  readability probe (FC-N7). No activation gate.
- **M-1:** `ReferenceVerdicts.effectiveStore` now exposes only branch-confirmed
  facts: local confirmed/Invalid flags for blocks not accepted on the branch are
  normalized away, branch-accepted references derive their confirming
  chainlength from the cumulative branch summary, and direct
  `preConfirmAllows` calls wrap raw stores in the same overlay using the branch
  summary at the ancestry anchor. Follow-up `91cb32fb7` preserves the previous
  raw-store read for legacy callers that supply no ancestry anchor. No
  activation gate.
- **C-1 (pending):** `SecurityActionSupport.latestToken` returns only a
  confirmed token; the unconfirmed local-row fallback is removed.
- **H-1 (pending):** `SecurityClaimHandler.validate` applies the pay-chainlength
  gate for every non-negative chainlength, including 0.
- **H-2 (pending):** `StablecoinPolicyHandler.checkPreConfirm` compares
  `previousPolicyHash`/version against the highest confirmed policy on the
  ancestry (`activePolicy(..., Long.MAX_VALUE, ...)`), while transfer
  enforcement keeps the delayed binding view.

Verification:

- Related servercore suites: 79 tests, 0 failures (`green-related.log`).
- Pending branch (rebased onto the verified `main`): targeted 4 tests incl.
  `RawStoreConsensusReadGuardDbTest`, 0 failures (`pending-branch-rebased-green.log`);
  related suites 31 tests, 0 failures (`pending-branch-related-green.log`).
- `helper/check-layer-deps.sh`: `layer-dependency guard: OK`.
- `mvn -q -DskipTests package`: exit 0 (`package.exit`, `package.log`).
- `mvn -B -ntp clean verify` on `main` (`91cb32fb7`): **BUILD SUCCESS**, exit 0,
  all 8 modules (`mvn-verify.exit`, `mvn-verify.log.gz`). Executable jar SHA-256
  `81acea483616a1cd11705bf9b34c4ddb9205345b7a9f6fd9abebfa105ff3b04c`
  (`jar-sha256.txt`). The intermediate red full verify that exposed the
  unanchored `VetoReferenceParityIT` regression is retained in
  `failed-full-verify-before-m1-followup.log.gz`.
- Docker acceptance gates (`helper/fulltest/run-tests.sh`,
  `fault-drill-5.sh`, `seed-outage-drill.sh`, `leak-drill-5.sh`) were NOT run:
  Docker daemon is unavailable on this host. They remain open acceptance items.
  C-2/M-1 touch the shared L0/ORDER image and require one coordinated image on
  every node; no activation epoch/height was added.
