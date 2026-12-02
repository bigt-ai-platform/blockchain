# bigt-ai bug log

State of record for chain-incident investigations and their fixes across the
L0 settlement chain, the L1 chains (ORDER / SOCIAL), and the mempool. One entry
per incident, newest first, each with root cause, evidence, fix references and
validation. Consolidated 2026-10-03; superseded narratives and intermediate
live-check logs were folded into the summaries below.

Companion document: `bug1.md` (L0 fork-convergence investigation and the
length-first / material-lead fork-order fixes).

---

## Current status (2026-10-03)

| Chain / area | State | Version | Open items |
|---|---|---|---|
| ORDER (ordermatch L1) | **healthy** — recovered 2026-10-03 | `l1-order-server:0.6.73` on all 5 nodes | watch: cumulative non-chain beacon metric (24% history) and fork-rate sampling |
| L0 (layer0-server) | **healthy** — upgraded 2026-10-03; fork-rate fix ported | `layer0-server:0.6.73` on all 5 nodes | watch: cumulative non-chain history (21%); resource isolation on s1001 |
| SOCIAL (l1-social-server) | **healthy** — upgraded 2026-10-03 | `l1-social-server:0.6.73` on both nodes | — |
| Mempool twin-transfer | **resolved** (commits below) | ≥0.6.64 | — |
| ordermatch 2026-09-20 wedge | **resolved** (0e038c9f5 + resync) | ≥0.6.17 | resource isolation recommendation stands |

Deployed safety stack (all in `main`, images pushed to GHCR, rolled out to ORDER,
L0 and SOCIAL on 2026-10-03; L0/SOCIAL duty records migrated before the rollout —
5 guard rows per L0 DB, 2 per SOCIAL DB):

| Tag | Commit(s) | Purpose |
|---|---|---|
| 0.6.65 | `b2d3301f3` | reconcile parallel branches by vote direction, not embed-copy freshness |
| 0.6.66 | `23cc4b392`, `36594aead` | bind finality to hashes; durable signing guard (duty-record migration); FFG equivocation exclusion (fail-closed) |
| 0.6.67 | `fcc5227a3` | refuse degenerate `sourceEpoch >= targetEpoch` links, abstain instead |
| 0.6.68 | `c4e084e01` | pre-screen same-epoch guard conflicts; one throttled log, not per-slot errors |
| 0.6.69 | `4f1e88b6e` | pre-screen the FULL guard predicate (epoch regressions included) |
| 0.6.70 | `3e43ae798` | attribute reconciliation votes by TARGET CHECKPOINT, not volatile head |
| 0.6.71 | `2b71a7a3b` | ingest self-heal: re-queue stored rowless beacons / verification-failed parallel beacons |
| 0.6.72 / 0.6.73 | `93d6a5e70`, `f4f3b2705` | bounded proposal serialization while a pending child waits to confirm (queue-covered) |

## Operational rules

- **Finalized history is never rewritten unilaterally.** Repairing a
  conflicting finalized history requires an explicitly agreed recovery
  checkpoint, verified backups, and preserved evidence. The 2026-10-03 ORDER
  recovery below was explicitly operator-authorized. A majority of node
  processes is not a certificate.
- **Deploy gates** (`helper/prod/upgrade.sh`): numeric image tags only; rolling
  one node at a time with pre/post chainlength and finalized-height catch-up;
  finalized-root agreement across the mesh after each chain; L1 chains with no
  exposed finalized root are gated on chainlength only.
- **Consensus-state edits** (pos_state casper/duty rows) require a gzipped
  `pos_state` dump of every affected database first, stored on the host
  (`/data/recovery-backup-<date>/`).
- **Adoption stalls**: a restart is the last-resort mitigation. Root fixes for
  the ORDER stalls are in 0.6.70 (reconciliation) and 0.6.71 (ingest self-heal).
- Layer0-server tests resolve `bigt-ai-servercore` from the local repo unless
  built with `-am`; run as
  `mvn -o -pl layer0-server -am test -Dtest=… -Dsurefire.failIfNoSpecifiedTests=false`
  with the test DB on port 21532 (`root`/`test1234`).

---

## OPEN — layer0 `@Disabled` test re-check (2026-11-08)

### Scope

The nine layer0-server tests disabled with `@Disabled("Pre-existing…")`
(`RewardServiceTest`, `TokenTest`, `ValidatorServiceTest`,
`ValidatorService2Test`). Each annotation was temporarily removed and the test
run in isolation; passing tests were then re-enabled for full-suite and
class-level runs. None of these tests exercise stablecoin code.

### Fixed and re-enabled (6)

The whole token-predecessor family now passes:

- `ValidatorService2Test#testSolidityTokenPredecessorWrongTokenid`
- `ValidatorService2Test#testSolidityTokenWrongTokenindex`
- `ValidatorService2Test#testSolidityTokenPredecessorStopped`
- `ValidatorService2Test#testSolidityTokenPredecessorConflictingType`
- `ValidatorService2Test#testSolidityTokenPredecessorConflictingName`
- `ValidatorServiceTest#testUnsolidMissingToken`

Root cause: `saveTokenUnitTest` returns the block object built before the
issuer signatures were added. Signing changes the block hash the server stores,
so a later issuance that used `block1.getHash()` referenced a block that does
not exist and was rejected as `MissingPredecessor` before the token rule under
test ran (the generic `checkRequiredAndOk` reports the missing hash as `0x0`).
The expected exceptions (`InvalidDependencyException` for wrong token
ID/index, `PreviousTokenDisallowsException` for name/type/stopped) were correct
all along; changing them would have hidden the real defect.

Fix (test-only, no production change): resolve the canonical stored token block
hash from the store after `saveTokenUnitTest`
(`ValidatorService2Test#canonicalTokenBlockHash`), instead of reusing the
pre-sign object.

Validation: full `layer0-server` suite with all six enabled —
**242 tests, 0 failures, 0 errors, 15 skipped**.

### Still disabled (3 documented)

| Test | Status |
|---|---|
| `RewardServiceTest#testReorgMiningRewardShuffle` | Still fails in isolation: `expected: <true> but was: <false>` — GHOST/fork-choice expectation no longer matches the PoS confirmation path. |
| `ValidatorServiceTest#testSolidityTXDoubleSpend` | Flaky in isolation (1/3 passes). When block 1 is not confirmed before block 2 is added, `getTransactionOutputSpender` records block 2's hash instead of block 1's. Needs deterministic confirmation ordering before the second spend, not an assertion change. |
| `TokenTest#testCreateDomainToken` (now `TokenL1Test#testCreateDomainToken`) | Passes in a class-level run, but enabling it in the full suite coincided with `TokenTest#testCreateTokenMulti` failing (`expected: <true> but was: <false>`) — cross-class shared token/domain state. |
| `TokenL1Test#testCreateTokenMulti` (2026-11-30 re-check) | Still order-dependent: passes with `-Dtest=TokenL1Test#testCreateTokenMulti`, fails inside the full class at `outputsOfTokenid` being empty. Disabled with the same reason; unrelated to the consensus work. |
| `UserdataL1Test#testSaveUserData` (2026-11-30 re-check) | Passed alone but returned no user-data row after a sibling method ran. The class now uses deterministic method-name ordering; no production change. |

The remaining 12 skips are plain `@Disabled` with no reason (PoW-era tests and
platform conversions), unchanged.

### L0 test surface aligned with production (2026-11-08)

`Layer0Params` and `Layer0TestParams` now return the same minimal set:
`INITIAL, TRANSFER, BEACON, CROSSTANGLE, STAKE, SLASHING, EXIT`. `USERDATA`,
`FILE`, `GOVERNANCE`, `TOKEN_CREATION` and `STABLECOIN_POLICY` are not allowed
on L0, including the test chain.

27 legacy L0 integration tests that create tokens or userdata in-process were
quarantined (method-level `@Disabled`, reason recorded) because they need a
chain that accepts those block types:

- `TokenTest`: 9 — **moved** to `l1-order-server` (`TokenL1Test`, in-process
  `L1OrderIntegrationTest`; bootstrap funds the token fees)
- `ValidatorService2Test`: 11 — **moved** to `l1-order-server` (14 tests)
- `UserdataTest`: 2 — **moved** to `l1-social-server` (`UserdataL1Test`,
  fee-free; `USERDATA` added to the social allowed block types)
- `FullPrunedBlockGraphTest`: 2 — **moved** to `l1-order-server` (8 tests)
- `RewardService2Test`: 2 — **moved** to `l1-order-server` (4 tests)
- `BridgeServiceTest#testPerTokenPegOutNeverExceedsPegIn`: 1 — still
  quarantined: the other 19 bridge tests are L0-specific and fail on the L1
  harness, so the class cannot move wholesale.

The shared integration harness (`AbstractServerIntegrationTest`,
`RewardService`/`TipsService`/`MCMCService` test doubles) now lives in the
`bigt-ai-servercore` test-jar so L1 modules can run the same block/wallet
helpers. `helper/testl1.sh` runs the L1-order and L1-social suites; the L1
surefire config forks a fresh JVM per class to keep the shared token/domain
static state independent.

---

## RESOLVED — ORDER conflicting finalized roots (2026-10-02 → 2026-10-03)

### Symptom

Finality froze at epoch 2528 (cl 20224). The 5 validators split: ordereu1/2/4
finalized root `9a89f5d9…` (Q) vs ordereu3/5 finalized `2cd905fd…` (P); Q kept
advancing. Casper logged `votedStake=64000000/160000000 (need 106666666)`; sync
refused the conflicting finalized root; restarts could not heal it.

### Forensics — neither root was a genuine certificate

Read-only `pos_state` service `attestation` queries on all nodes showed **all
five validators signed targetEpoch=2528 attestations for 13 different target
hashes** (P `2cd905fd…`, Q `9a89f5d9…`, `34893d2f`, `894a1826`, `9d845c6d`, …),
flip-flopping every ~10–40 slots, sourceEpoch mostly 2527. Tallies per branch
reached ≥4/5 validators simultaneously (P=5/278, Q=5/209, 894a1826=5/170, …).
`pos_state service='slash'` held 5 rows on every node — all five validators
double-voted (slots 21504799/21504800). `repairStaleCheckpoint` history
transfer, the node-local vote review, and the write ordering (pos_state ids;
`ckpt_2527` identical everywhere, `ckpt_2528`: eu3 P first, then eu2 Q, eu1 Q)
were all cross-checked.

Mechanism: while finality stalled, `targetEpoch` stayed 2528 and each sibling
race re-rooted `targetCheckpoint` via `ensureCheckpoint(chainEpoch)`;
`finalizeCheckpoint` counted each branch's latest embedded vote from its OWN
confirmed branch (`collectIncludedAttestations`, memoized per tip), so every
branch self-certified. The two component defects were fixed in 23cc4b392
(hash-bound finality; a finalized checkpoint is retained for its own hash) and
36594aead (equivocators are excluded from every count). Neither root was
selected as "valid": the recovery returned the mesh to the last
unanimously-agreed checkpoint and let the majority chain win.

### Recovery (Option A, operator-authorized)

1. `pos_state` backups on all five databases (`/data/recovery-backup-20261003/`
   on s1001 and s2001, gzip-verified). Evidence rows archived to
   `/tmp/opencode/optionA-prechange-eu3.txt` and `-eu5.txt` (the competing
   `ckpt_2528` rows).
2. eu3 and eu5 (P side): stop container → `DELETE FROM pos_state WHERE
   service='casper' AND key='ckpt_2528'` → start. The deleted row is the
   disputed certificate; `ckpt_2527` (`0a72b848…`, the last common finalized
   root) was left untouched.
3. eu3 reorged onto Q in ~17 min. eu5 looped once and needed a second restart,
   then unwound to Q and rebuilt.
4. eu1/2/4 kept their Q `ckpt_2528` per Option A. Finality resumed via the
   consecutive-epoch link rule and advanced past 20224 to real time.
5. Phase 2 (same day): seeded the signing guard (`duty/attestation_guard_<sha256(pubkey)>`)
   from each validator's latest verified attestation using
   `/tmp/opencode/migrate-duty-guard.py` (plan:
   `/tmp/opencode/phase2-duty-migration-plan.md`), then rolled 0.6.66–0.6.73.

### Live detections after deployment (working as designed)

- **Epoch 2528 was never re-justifiable** — all five equivocated there and the
  exclusion applies. Recovery therefore went through the majority's retained
  Q certificate plus the link rule, not by re-counting 2528.
- **Epoch 2656** (during the 0.6.66 rollout churn): validators `…b8324e` and
  `…ce001d` signed conflicting targets `74aa5ec4…` vs `c46dc4f2…`; detected,
  logged, persisted, and excluded from all counts (evidence:
  `/tmp/opencode/equivocation-2656-20261003.txt`). No further epoch has
  equivocated.

### Validation and live metrics (0.6.73)

- servercore suite 149/149; ORDER-relevant ITs
  (`VoteDirectionReconcileTest`, `StaleBacklogIT`, `MultiValidatorSlotAdvanceTest`,
  `FinalitySurvivesRestartIT`, `AttestationStallReproIT`)
  and `EquivocationExclusionTest`/`StaleCheckpointRepairTest` green.
- `RemoteOrderIT` (token issuance → sell order → matching → payout) passes
  against production (`helper/prod/prodtest.sh`, funding wallet seed 0x01).
- All five nodes converge with identical heads and real-time finality; the log
  monitors are clean (`checkchains.sh` crit=0).
- Fork overhead dropped from 28.9% (cl 24005–24049) to **6.8%** (cl 24050–24137)
  after proposal serialization (0.6.73).

### Key artifacts

- Recovery evidence: `/tmp/opencode/optionA-prechange-eu3.txt`, `-eu5.txt`;
  backups as above.
- Equivocation evidence: `/tmp/opencode/equivocation-2656-20261003.txt`.
- Duty migration: `/tmp/opencode/migrate-duty-guard.py`,
  `/tmp/opencode/phase2-duty-migration-plan.md`.
- Registry/keys: `/config/keys/validators/` (order/l0/social keystores,
  `pass.txt`, `PUBKEYS.env`, `SERVER_APIKEY`).
- Historical audit trail (2026-10-02, j0904's evidence): signed conflicting-vote
  pair `/tmp/order-conflicting-votes-735a9853.json` + validator records
  `/tmp/order-registered-validators-735a9853.json`; five-node check
  `/tmp/order-five-node-check-735a9853.log`; local safety-patch mesh
  `test-finality-735a9853` (retained under `/tmp/finality-mesh-735a9853`).

### Signing-guard contract (for future operators)

`reserveAttestation` durably records the full unsigned message keyed by
validator identity (`duty/attestation_guard_<sha256(pubkey)>`) and refuses:
target changes within an epoch, source/target epoch regressions, changed
content in a reused slot, inconsistent source roots, and storage failures.
Legacy validators with only a slot-level `duty/attested` record fail closed and
must be migrated (the script above). Do not erase duty records to bypass this.
Multiple processes sharing one validator key are not supported.

---

## RESOLVED — L0 forks ~50% of beacons (non-chain `BLOCKTYPE_BEACON` / `depth=-1`)

Status: **resolved 2026-10-03** — the chain-agnostic ORDER fix stack (notably
0.6.70 target-checkpoint reconciliation and 0.6.72/0.6.73 bounded proposal
serialization) was ported to L0 together with the rest of the safety stack.
The historical investigation is retained below. Deep fork-convergence detail
lives in `bug1.md`.

### Resolution (2026-10-03)

- Built/pushed `layer0-server:0.6.73` and `l1-social-server:0.6.73`; `pos_state`
  backups for all 7 DBs (`/data/recovery-backup-20261003/`); duty-guard records
  migrated per chain (L0: 5 validators, SOCIAL: 2), so no validator stopped
  signing when the 0.6.66+ signing guard activated.
- Rolling upgrade with the finalized-root agreement gates: L0 0.6.64 → 0.6.73
  on all 5 nodes (roots agreed, converged, zero guard refusals);
  SOCIAL 0.6.64 → 0.6.73 on both nodes (roots agreed, forks 0/100).
- **Fork overhead on L0: 36% (cl 41903–42002, 136 rows/100 heights) → 2.6%
  (cl 42003–42040, 39/38, one sibling height)** — the same-parent sibling fan
  was the dominant source; see the 0.6.72/0.6.73 entries in the stack table.
- Remaining watch: the cumulative non-chain beacon history metric (21%) drains
  slowly as the new rate dominates; the s1001 co-location (four validators +
  bigt-ai + mysql on 8 cores) remains a standing overload co-factor.

### Symptom

- Canonical chain advances ~1 block per ~2.5 slots; `txreward` has 10–25% extra
  rows (siblings at the same chainlength); roughly half of all beacons are
  non-chain in the explorer.
- Live (2026-09-25, image 0.6.6, 3 equal-stake validators, `slotsPerEpoch=8`,
  12 s slots): proposer schedule skewed (over 13 slots eu1 proposed 8);
  `pos_state` had no `randao`/`posvalidators` rows and no `ckpt_*`.

### Root cause

Proposer selection had no per-epoch RANDAO mix and no immutable active-validator
snapshot on the live mesh (`getSelectionMix()` fell back to `sha256(sourceEpoch)`;
`selectionValidators()` to the live deposit set), combined with
proposer/attester/GHOST walks rooting at different heads. Same-parent sibling
fan: proposers repeatedly built beacons on the same confirmed parent while an
unconfirmed child waited (GHOST ignores zero-weight children).

Related defects: `confirmDo` never ran in PoS mode (selection state not written
on the real confirm path); `ckpt_*` restart persistence; queue hygiene
(archived-but-unconnected beacons).

### Fixes landed (multiple images)

- **0.6.14**: monotone-finality guard compares reward-chainlength to
  reward-chainlength (not DAG height) — see the 2026-09-11 wedge below.
- **0.6.15**: deterministic store-derived epoch boundary and
  `highestConfirmableEpoch`; liveness-filtered justified checkpoint — see the
  2026-09-19 split below.
- **0.6.39/0.6.40**: length-first fork order + material-length-lead override
  (`pos.forkOrderLengthLead`, default 128).
- Selection state (`randao`/`posvalidators`) is present on current deployments
  (verified on ORDER).
- **ORDER fix stack (candidate port to L0)**: 0.6.70 target-checkpoint
  reconciliation and 0.6.72/0.6.73 bounded proposal serialization target the
  same-parent fan directly and cut ORDER fork overhead from ~29% to ~7%.

### Remaining follow-ups (post-port)

1. Watch the fork/non-chain metrics over the coming days; the 0.6.73 port cut
   fork overhead to ~3% but the cumulative history drains slowly.
2. If forks recur around epoch boundaries, add the selection-state write-path
   IT (`mixfinal_`/`validators_` on the real confirm path) and align the GHOST
   root used by proposer, attester and `ghostWinsForkChoice`.
3. Add a multi-node IT asserting ~1 canonical block per slot with no siblings.
4. Resource isolation on s1001 (four validators + bigt-ai + mysql on 8 cores)
   — a standing overload co-factor.

---

## RESOLVED — L0 wedge 2026-09-11 (DAG height vs reward chainlength)

Chain froze at cl 2274 / finalized epoch 283 for ~40 min while a 150-block
unconfirmed branch kept growing; every node logged
`Reorg REFUSED: split at height 2263 would unwind finalized checkpoint`. The
guard compared `splitPoint.getHeight()` (DAG height) against `finLen` (reward
chainlength); DAG height lags chainlength on stale-tip beacons, so a reorg
splitting ABOVE finality in reward terms was refused forever.

Fix (image 0.6.14, `ServiceVerifyReward.handleNewBestChain`): compare
`getExecuteChainlength(splitPoint)` against `finLen`, DAG height only for
non-beacon splits. Tests: `SyncForkTest.testReorgAboveFinalityAllowedDespiteLowSplitDagHeight`
(red → green), `testReorgAtOrBelowFinalityStillRefused`; SyncForkTest 6/6,
PoSTest 59/59, DivergedSyncCutoffIT 3/3.

Follow-ups fixed with it: `getRewardPrevBlockHash` null-safe on missing rows;
`solidifyBlock`'s `solid==2` short-circuit no longer skips reward-row rebuilds
(`StaleBacklogIT.testRowlessBeaconReplayReconnectsAndRebuildsRewardRow`).
`FinalitySurvivesRestartIT` covers restart preservation and exposed (then fixed)
a swallowed `IllegalStateException` for conflicting weak-subjectivity anchors.
`StaleBacklogIT` covers the 150-block branch shape at production scale.

## RESOLVED — L0 epoch-boundary split 2026-09-19 (node-local attestation target)

Image 0.6.15: 3-way split from cl 48430 after a 99-min stall; each node counted
only its own `32000000/96000000`. Root cause: target epoch came from the live
store tip but the boundary hash from the memoized `CacheBlockService` tip; on an
exact epoch boundary the fallback used the node-local checkpoint cache, so
validators signed different `targetCheckpoint` values.

Fix: `epochBoundaryHash` reads the store tip; new
`highestConfirmableEpoch(store, maxEpoch)`; liveness-filtered
`getJustifiedCheckpoint(store)` used for advertisement/fork choice. Tests:
`PosConsensusHardeningTest.highestConfirmableEpochIsZeroCappedAndStoreSafe`,
`AttestationStallReproIT.confirmableEpochIsDeterministicFromStoreTip`.

---

## RESOLVED — twin TRANSFER blocks from one submit (mempool)

Symptom (2026-09-11, eu2): one payment produced two `BLOCKTYPE_TRANSFER` blocks
~10 s apart, each holding the byte-identical tx (`83ad7b0e…` in `55463c23…` and
`7b4d6d90…`); the client submitted once. Re-admission bypassed the mempool
dedup (`reSubmit` reorg recovery / `requeue` on batch-save failure / seen-set
loss).

Fix (shipped, in `main` before 0.6.64): `MempoolService.reSubmit` refuses
still-sealed txs, `requeue` skips already-pending txs; atomic batch admission
and failed-save requeue; reorg recovery re-admits orphaned no-fee transactions.
Commits: `47878c765`, `a178c63b7`, `fb5417f7f`, `efb9ed365`. Tests:
`MempoolDedupTest`, `DoubleBatchStatusIT` additions.

---

## RESOLVED — ordermatch eu3 fork/wedge 2026-09-20 (cl 37340)

eu3 confirmed a sibling at cl 37340 and wedged; the reorg guard refused the
backward reorg while `verifyRewardChainConfirmReferenced` classified the
canonical beacon as `SolidityState[Invalid]` (not a missing dependency), so the
reward reconnect looped at 53 s/attempt (~374% CPU) and finality froze at 37336.

Resolution: upstream `0e038c9f5` reclassifies `MissingCalculation` /
non-directly-missing states as retryable `MissingDependencyException`; it is in
`main` and in every image since. The operational mitigation remains targeted
resync (`helper/prod/prod-order.sh resync <node>`, runbook
`helper/prod/resync-order-node.md`): drop ONE node's database and rebuild from
peers; never resync when all nodes diverge.

The 2026-10-03 stack additionally addresses the surrounding failure family:
0.6.70 (deterministic within-epoch reconciliation), 0.6.71 (ingest self-heal
for rowless / verification-failed beacons), 0.6.72/0.6.73 (proposal
serialization). Remaining recommendation: stop co-locating four validators,
bigt-ai and mysql on the 8-core s1001 — the overload is a standing co-factor
in every wedge.

---

## RESOLVED — duplicate `outputs` rows inflating balances 2026-10-03/04

`outputs` was the only table in the schema without a primary key, so
`PostgreSQLFullBlockStore.duplicateInsert()`'s "ON CONFLICT DO NOTHING" was a
silent no-op there: every re-connect of an already-indexed block (beacon
solid=1 then solid=2, MissingCalculation then Success, fork
unconfirm/re-confirm, batch re-ingest) appended another copy of the same
outpoint, and every balance/spend-candidate query (`getAccountBalanceInfo` →
`getOpenTransactionOutputs`) summed the copies. Prod audit: ORDER `ordermatch`
871k rows with 62,132 duplicated outpoints (up to 204 copies) and 13,944 extra
spendable BC rows; every L0 node carried ~350 duplicate groups. First symptom
was the strict `RemoteOrderIT` buyer assertion (`held == orderAmount`):
matched payouts doubled.

Fix (0.6.74, `642d520c7`): unique index
`outputs_hash_outputindex_blockhash_uniq ON outputs (hash, outputindex, blockhash)`
in the fresh schema, plus `ensureOutputsUniqueIndex()` in `updateDatabse()` —
keyed off `pg_indexes`, not the one-step settings version chain, so a
half-applied migration retries on the next start; it dedupes first, keeping
the copy that shows the outpoint consumed (`spent DESC, spendpending DESC,
spender known`) so no spent output can be resurrected (prod copies were
otherwise byte-identical: 62,131 of 62,132 groups). `addUnspentTransactionOutput`
filters already-indexed outpoints before writing — necessary for the
USE_PG_COPY path (COPY aborts on a unique violation and has no conflict
clause), with re-filter + conflict-tolerant batch fallback. Tests:
`OutputsUniqueIndexTest`, `OutputsIdempotencyDbTest` (batch, COPY, and the
prod-shaped 3-copies migration on a scratch PG).

Rollout 2026-10-04: 11/11 containers ORDER(5)+L0(5)+SOCIAL(2) on 0.6.74; every
chain DB now 0 duplicate groups + unique index (ORDER ~66.4k rows, L0 ~520,
SOCIAL 3). The migration runs per node at startup via
`BeforeStartup`→`updateDatabse`. Validation: `RemoteOrderIT` on prod passed
`order.count=1` and `order.count=5` (all buyers hold exactly the bought
amount, issuer payout 995,000 = baseline + 500k − fees), then
`helper/prod/prodorderloop.sh` 10×5 PASS (10/10, ~2 min/iter). Finalized roots
agreed at rollout end: ORDER 26032, L0 43600, SOCIAL 82920. Note: the initial
roll covered only the 3 nodes in the `prod-order.sh`/`prod.sh` defaults; the
four extra live nodes (ORDER eu4/eu5, L0 eu4/eu5) were rolled with their exact
live container config (image swap only), then the defaults were extended to
the full 5-node meshes (`prod-order.sh` pins containers/ports/P2P ports,
`prod.sh` pins containers/P2P ports and derives DB names) so `upgrade.sh`
covers every node.

---

## RESOLVED — wallet chart "1m" window broke on PostgreSQL 2026-10-04

The chart's 30-day interval (interval=43200) routes to
`OrderTickerService.getTimeAVBGBetweenMatchingEvents` →
`getTimeAVGBetweenMatchingEvents`, whose SQL aggregated `matchingdaily` with
MySQL-only `datediff(curdate(), str_to_date(matchday,'%Y-%m-%d'))` — on
PostgreSQL this fails with `function curdate() does not exist` and the wallet
rendered "no data"/error 101. `matchingdaily` also has no writer in this
server (`batchAddAvgPrice` has no callers), so even valid SQL returned empty.
The shorter intervals (1d/1w) aggregate the raw `matching` table and worked;
the chart also only shows tokens with a match inside the selected window, so
stale tokens look empty on the default 1d view.

Fix (0.6.75, `bfb270e92`): `PostgreSQLFullBlockStore` overrides
`getTimeAVGBetweenMatchingEvents` to aggregate the raw `matching` rows per UTC
day over the trailing 30 days (avg price, summed quantity), same result shape.
Test `MatchingMonthlyAggregateDbTest`. Rolled to all five ORDER nodes
2026-10-04 (`ordereu1..5` on 0.6.75, roots agreeing); verified live: the
month endpoint returns points and the chart's "1m" button renders a polyline
for a token whose last match is two days old.

Separate open gap found while probing the wallet: the Order/exchange page
calls `POST /l0/euN/getMarketPrices`, but `ReqCmd` has no `getMarketPrices`
(only `getOrders`/`getOrdersTicker`), so the page shows "No order data
available" after 5 x HTTP 400. Not addressed here — needs a decision whether
to implement the L0 command or move the wallet to the ticker endpoint.

---

## Consensus findings — accepted risks and sixth-review fixes

Review: `plan/l0-consensus-review-2026-11-29.md`. The accepted risks (K9, K10,
K12, the weight-only leak and the G4 enablement decision) are documented so the
decision is explicit; K8 was fixed in the sixth review and is recorded here for
continuity.

- **H10 — FIXED (2026-12-01, `fix/l0-residuals-h10-k9`).** The bootstrap
  window now closes permanently at the first finalized epoch on the beacon's
  ancestry and never reopens on a finality lag; a post-finality beacon with a
  missing boundary snapshot is deferred, not authenticated by membership.
  Evidence and residual risks: `plan/l0-consensus-review-2026-12-01-phase5-design.md`
  (H10 section). A local 5-node prodsim drill passed: stopping 2 of 5 (60%
  stake) stalled finality with no fork, and restarting converged all 5;
  a production 4–5 node drill on the real host topology is still recommended
  before genesis.
- **H11 — FIXED (2026-12-02, `fix/l0-residuals-h11-commit-reveal`), real
  commit–reveal RANDAO.** Validators carry a nullable commitment (for the next
  target epoch) and reveal (for the current target epoch) inside the existing
  signed attestation; both are length-framed into
  `AttestationData.getMessageHash()` and the compact SlotData codec (v3), so the
  ML-DSA signature and the C-9 beacon commitment cover them. For slot `S` with
  boundary `B = S/E - 2`, the seed is
  `H("randao-cr" || checkpoint(B) || sorted framed(pubkey, commitment, reveal))`
  read from the boundary's reward parent (never the boundary block), so a
  boundary proposer cannot grind its own block into the seed. A reveal must match
  its prior commitment; a missing/invalid reveal contributes the commitment only
  (empty reveal frame) and cannot move the seed to a chosen value. With no
  commit/reveal set the documented chain-boundary hash fallback remains. This is
  a fresh-genesis wire-format change; there is no activation gate or legacy path.
  Residual: omission/withholding bias (a proposer can censor attestations), the
  bootstrap window before the first commitments, and the required production
  drill. Evidence:
  `plan/l0-consensus-review-2026-12-01-phase5-design.md` (H11 section).
  **Missing-reveal penalty — FIXED (2026-12-02, operator-approved full slash).**
  `RandaoService.isWithholding(prev, cur)` proves the offence from the two
  signed attestations alone: `prev` carries a commitment for `cur`'s target
  epoch and `cur` omits, or corrupts, the matching reveal. It needs no chain
  walk, so it routes through the existing `BLOCKTYPE_SLASHING` path
  (`ServiceBaseCheck` + `StakeService.applySlashingBlock` accept the pair) and
  therefore reuses the confiscate/eject and reorg-revert machinery; the
  slashing-state record persists the commit/reveal fields so evidence survives
  a restart. The seed derivation still persists
  `randao/withheld_<epoch>_<pubkey>` (`"empty"`/`"invalid"`) as an operator
  signal (`RandaoService.withheldAtBoundary` / `withholdingCount`), and those
  rows remain diagnostic only. **Risk:** a client bug that commits but omits
  the reveal is a full bond loss for every validator running it — the
  commit/reveal drill is required before deployment. Evidence:
  `plan/consensus-review-2026-12-02.md` (F12).
- **K9 / F-10 — FIXED (2026-12-01, `fix/l0-residuals-h10-k9`; split
  tie-break 2026-12-02).**
  `GhostService.shouldAdoptBranch` applies the hybrid gate: adoption needs
  BOTH a strict majority of validators AND a strict majority of the branch's
  effective stake (H12 chain-derived read), and a candidate that does not
  descend from the finalized checkpoint is refused. A one-dimensional majority
  cannot be adopted through the fork order when the other branch has no
  majority. The 2026-12-02 follow-up closes the deadlock where the current
  branch held the validator majority and the candidate held the stake majority:
  that split now converges deterministically on the stake-majority branch,
  because finality is stake-weighted and both nodes compute the same winner.
  The material length lead is restricted to a pass where neither branch holds
  any majority. The 4-node prodsim drill passed (convergence, 50% finality
  stall, restart convergence); a validator-heavy / stake-light coalition drill
  is still recommended. Evidence:
  `plan/l0-consensus-review-2026-12-01-phase5-design.md` (K9 section) and
  `plan/consensus-review-2026-12-02.md` (F2).
- **K10 / F-08 — FIXED (2026-12-02, fresh-genesis rule): target equivocation
  is excluded AND slashed.** `SlashingService.isDoubleVote` form (b) — same
  validator, same target epoch, two different non-zero target checkpoints — is
  now slashable. The predicate is shared by the receive path, the
  `BLOCKTYPE_SLASHING` validator in `ServiceBaseCheck` and the applier in
  `StakeService.applySlashingBlock`, so every node verifies the same evidence;
  `CasperService.noteVoteTarget` still excludes the validator from fork choice
  and every vote sum until the container confirms. Safe only because the duty
  service now attests the cached canonical checkpoint (it abstains on a
  transient one) and the signing guard refuses a second target for the same
  epoch. **Requires a new genesis:** a pre-reset chain contains honest
  same-epoch target pairs from the epoch-2528 race that this rule would
  retroactively slash. Evidence and drill requirements:
  `plan/consensus-review-2026-12-02.md` (F11).
- **K8 — far-future receive filtering and the persistence ceiling are
  NODE-LOCAL and ungated (fixed in the sixth review pass).** `processVote`
  compares `targetEpoch` with the CHAIN epoch and rejects a target more than
  `FAR_FUTURE_TARGET_SLACK_EPOCHS` ahead; `persistEpochVotes` applies the same
  chain-domain ceiling unconditionally, and `pruneStaleEpochVotes` drops
  in-memory entries above it. The bound is deliberately wide (the inactivity /
  attestation window), so a node that legitimately lags the signer still
  accepts live votes. `FarFutureTargetDomainTest` proves the bound and the
  bounded `casper/evotes_<pubkey>` row with G5 unset, and `PoSTest` no longer
  enables G5 to exercise the rejection.
- **K12 — FIXED (2026-12-02).** `CasperService`'s equivocation registries are
  now partitioned by store identity instead of being JVM-static: DB stores use
  catalog/schema (stable across the per-call store wrapper), other stores use
  the instance. `restoreState()` and pruning touch only the current store's
  partition. A conflict observed by one Spring context can no longer condemn a
  validator in another, and `resetEquivocationState()` remains only as an
  explicit global test reset. Evidence:
  `TwoContextEquivocationIsolationTest` (a conflict in store A does not condemn
  store B; resetting A leaves B intact) and the unchanged
  `EquivocationExclusionTest`. See `plan/consensus-review-2026-12-02.md` (F6).
- **K3/K7 — FIXED (2026-12-02, `fix/l0-residuals-h3`): the inactivity leak is
  VALUE-REAL and enabled.** A leaked validator's bonded output(s) are burned
  with the C1 `ZERO_HASH` spender marker and a replacement bond of the REDUCED
  value is minted at a deterministic store-level outpoint keyed to
  `(leak epoch, pubkey)` — the slashing-refund mint pattern — to the same
  chain-recorded withdrawal credentials (the burned bond's output script when
  the row carries none, never output 0 of the STAKE tx). The replacement is
  written to `stake_bonds`, announced in the stake-confirmation ledger so the
  ancestry-derived election weight reads the reduced value, and is the only
  value the validator can withdraw at exit; the aggregate is reduced by the
  same delta, so the recorded weight and the bonded value agree. Value
  conservation: the reduction is clamped to `sum(bonds)` and nothing is minted
  that the bond did not hold; a genesis/config base in the aggregate is not
  leaked; a row whose bonded output cannot be read is NOT leaked (reducing
  weight without reducing value is the bug). The leak record (`v3:...`) carries
  the full swap plan, so a crash between burn and mint retries idempotently and
  the revert restores the exact original bond rows/UTXOs and credits the
  recorded delta exactly once. Leak reverts must arrive in descending epoch
  order (the live unwind path guarantees it); an out-of-order revert is
  detected and fails SAFE by leaving the bonded value untouched. Evidence:
  `ValueRealLeakExitTest`, `LeakRevertRestoresBondTest`,
  `ValueRealLeakDigestDbTest` (two PostgreSQL stores) and the re-enabled
  `LeakTopUpSlashTest`/`LeakTopUpSlashDbTest`/`LeakDeferralOrderTest`/
  `LeakFinalityDeterminismTest`/`PoSTest.testInactivityLeakRestoresFinality`.
  The leak's finality delay is derived from the CANONICAL crossing beacon's
  reward ancestry (`leak/fstate_<epoch>`); the bootstrap seed is read from the
  PERSISTED `casper/ckpt_<epoch>` rows (with `randao/fseed`+`fsep` as a second
  persisted anchor), never from the in-memory checkpoint map. A store with no
  persisted finality DEFERS (`leak/pending_<epoch>`, boundary-keyed basis
  retained) and converges through the retry once the checkpoint is persisted
  — it never freezes a guessed delay. Deferred epochs are drained in ascending
  order inside the chainlength-ordered confirm stream, each from its recorded
  `leak/base_<epoch>_<boundary>` snapshot, so an intervening top-up or slash
  does not change the result and a losing sibling cannot clobber the winner's
  basis; `leak/pending_<epoch>` is never pruned. Target equivocators are
  excluded from the leak's online set, so they are drained like finality
  already excludes them. A leak row whose current amount is below the nominal
  delta records the **applied** reduction (which may be smaller, down to the
  clamped zero), so a revert can never credit more weight than was deducted.
  See the fourth-, fifth-, sixth- and seventh-review sections of
  `plan/l0-consensus-review-2026-11-29.md` and the H3 section of
  `plan/l0-consensus-review-2026-12-01.md`.
- **K5 residual — the election hot path is lazy; the vote path reads the chain
  epoch once for K8.** `SlotService.selectionValidators` resolves the ancestry
  anchor only when G2 is configured, so proposer/validation call sites no
  longer issue `getMaxConfirmedReward()` with the gate off. `processVote`
  reads the chain epoch once to enforce K8 and passes it to
  `persistEpochVotes`, so the vote path does not query it twice.
- **Activation gates removed (2026-11-30).** The fresh L0/ORDER re-cut made
  every gated consensus fix unconditional: election, C6/C1b/C5/C9, L9/L10,
  G1 strict finality, G2 election snapshots, G3 per-epoch withdrawals, G4
  inactivity leak, G5 bootstrap window, the P1–P5 height fixes and L1 P7.
  `L0ConsensusFixGate`/`TokenCreationFixGate` and all `L0_CONSENSUS_FIX_*` /
  `L1_TOKEN_CREATION_FIX_*` configuration are deleted. The N2 topology caveat
  below is therefore a documented operational risk, not a switch: a host
  outage on the 5-validator/2-host mesh halts finality until the topology
  changes.
- **Inactivity leak fixed value-real (2026-12-02, `fix/l0-residuals-h3`).**
  The leak no longer only rewrites `stake_deposits.amount`: it burns the bonded
  output(s) and re-bonds the reduced value to the same credentials, so a leaked
  validator exits with the reduced bond. `CasperService.INACTIVITY_LEAK_ENABLED
  = true`, `PosTransitionService` schedules leak operations unconditionally, and
  the `Leak*Test` classes plus `PoSTest.testInactivityLeakRestoresFinality` are
  enabled. See the K3/K7 entry above and the H3 section of
  `plan/l0-consensus-review-2026-12-01.md`.
- **N2/D4 — strict finality is unconditional; the host-outage risk is
  ACCEPTED (2026-12-02).** The gate is gone, so every chain requires strictly
  more than 2/3 of votes. The default mesh puts eu1/eu4 on s1001 and
  eu2/eu3/eu5 on s2001; losing s1001 leaves 3/5 on L0 (2/5 on ORDER), which is
  below the bar: finality halts — withdrawals stall — but the chain does not
  fork. The operator accepted that risk for this cut. Revisit after the re-cut:
  at least four hosting domains with no host holding more than 1/3 of stake
  (for example 8 equal validators on 4 hosts) removes it.
  `StrictFinalityThresholdIT` documents 3-of-5. See
  `plan/fresh-reset-l0-order.md §0, §3.1`.
- **N1/N3/N4 — deployment and ancestry-derived election fixes.** The P1–P5 height
  gate is now forwarded by `prod.sh` and every compose file (default `-1`), and
  the fresh cut sets it to `0`. Under the height gate the confirm path also runs
  a transaction-signature-only check on each referenced block, because a batch
  save takes the producer shortcut and is remembered as validated; a
  garbage-signature **or empty/unsigned** transfer is therefore skipped instead
  of being confirmed (`ConfirmedReferenceConflictIT`). Under G5/G2 the bootstrap
  window derives finality ONLY from the embedded attestations on the beacon's
  reward ancestry (`CasperService.finalizedEpochOnAncestry`); it no longer reads
  a local `ckpt_<epoch>` row or `randao/fsep`, and with G2 active the reader
  never falls back to the shared `validators_<epoch>` row. The empty-snapshot
  fallback reads only deposits confirmed by a beacon on the anchor's ancestry
  (`getActiveStakeDepositsOnAncestry`), with no unconfirmed fallback and no
  `blocks.confirmed` read. That query is now **unfiltered**: activation is
  re-derived from the STAKE block's parent position, slashing comes from the
  `posslash` position ledger, and exit from the `posexit` ledger, so the set is
  a function of block positions rather than this node's
  `activated_epoch`/`slashed`/`exiting` columns. The bounded walk no longer uses
  a DAG-height "settled by depth" guess; a candidate outside it is included only
  when the `stakeconf` ledger proves it was confirmed at or below the anchor's
  reward position.
- **Genesis bootstrap requires configured validators (third review, finding 1).**
  A seedless fresh chain cannot author its first beacon, and the first beacon is
  what confirms the first STAKE blocks; the only pre-existing block-less stake
  row was written by a test helper. `L0_GENESIS_VALIDATORS`
  (`l0.genesis.validators`) now seeds the configured identities on a brand-new
  database only. A reset that forgets to set it on every node cannot start
  producing beacons: a fresh store with G5 active and no seed rows now fails
  fast, and the fulltest scripts refuse to start without the list. Gate-off/
  running-chain behaviour is unchanged because the default is empty and
  `seed()` refuses a store that already has stake rows or a confirmed tip. See
  `plan/fresh-reset-l0-order.md §3` and §8.3–§8.4.
- **Latest review (2026-11-30): seed re-stake, branch ledgers, configuration.**
  A genesis seed that submits its first real STAKE in epoch ≥1 now keeps
  activation epoch 0, so a seed-only mesh keeps a proposer; a reorg of that
  STAKE restores the seed row from the `genseed` marker. `stakeconf`,
  `posslash` and `posexit` are branch-keyed by the confirming beacon, and the
  ancestry reader accepts a record only when that beacon is an ancestor of the
  anchor; election weights come from the bond rows confirmed on that branch.
  The genesis seed digest is persisted and checked on startup, and malformed
  seed entries fail fast. The remaining residual is that the seed set is still
  configuration (the digest is compared, not committed into the genesis block),
  so every node must be configured identically before the cut. See
  `plan/fresh-reset-l0-order.md §8.4`.
- **A re-staked genesis seed keeps its genesis identity off the confirmation
  branch.** The replacement row points at the STAKE block, so an anchor that
  predates that block's confirmation (or a sibling branch) used to filter the
  validator out entirely. Seed membership and the seed amount are now read from
  the configured genesis set (or the deterministic `genseed` marker), so such an
  anchor counts the seed at its genesis amount; the confirming branch still uses
  the real bond. This removes the node-local verdict the latest review found.
  `AnchorStakeReadDbTest#aReStakedSeedKeepsItsGenesisIdentityOffTheConfirmationBranch`
  covers the pre-confirmation and sibling cases with two real stores. The
  stale/unconfirmed reconciliation now restores the configured seed instead of
  releasing the replacement row, so a replacement STAKE that never confirms
  cannot remove the only bootstrap proposer either. See
  `plan/fresh-reset-l0-order.md §8.6`.

## References

- Code: `bigt-ai-servercore/.../store/BlockStoreService.java` (`updateChain`,
  `processChainConnected`, `saveChainConnected`, `addBlock`, `addFromSync`),
  `.../server/service/BlockService.java` (`addConnectedBlock`),
  `.../server/service/SlotService.java` (`proposeBeaconBlock`,
  `shouldSerializeProposal`), `.../server/service/ValidatorDutyService.java`
  (`reserveAttestation`, `attest`, `guardWouldRefuse`),
  `.../server/service/GhostService.java` (`shouldAdoptBranch`, `getDagRoot`,
  `getTwoTips`), `.../server/service/CasperService.java`
  (`finalizeCheckpoint`, `votedStakeFor`, `noteVoteTarget`),
  `.../server/service/base/ServiceVerifyReward.java`
  (`verifyRewardChainConfirmReferenced`, `handleNewBestChain`),
  `.../server/service/MempoolService.java`.
- Tests: `EquivocationExclusionTest`, `StaleCheckpointRepairTest`,
  `PosConsensusHardeningTest` (servercore); `VoteDirectionReconcileTest`,
  `StaleBacklogIT`, `MultiValidatorSlotAdvanceTest`, `FinalitySurvivesRestartIT`,
  `AttestationStallReproIT`, `StaleBacklogIT`, `SyncForkTest`, `PoSTest` (layer0).
- Tooling: `helper/prod/upgrade.sh` (rolling gates), `helper/prod/prodtest.sh`
  (prod Remote*IT), `helper/prod/fund-test-wallets.sh`,
  `helper/prod/prod-order.sh resync`, `helper/prod/resync-order-node.md`,
  bigtai `check/checkchains.sh`.
- Registry: `ghcr.io/bigt-ai-platform/{l1-order-server,layer0-server,l1-social-server}`
  tags `0.6.65`–`0.6.75`; 0.6.75 order
  `sha256:08fdb2f372ae5f8b14d1da64ebf0ec41202d9e0295c19879f1d0d0714508f533`;
  0.6.74: order
  `sha256:4c76135c6c3b37a0a8ee769933e713954815ddd5ecf911abeed75e080dd91321`,
  L0 `sha256:9eaddf317c838d3bdce7f36026e0da181a4537b286b9e240478f107bcf217d6b`,
  social `sha256:cd1a3c9d2c3eb4efee08b2dd6ff06c2f86f9d4a02bcb1bcc189252450992f909`.
- Version map: ORDER on 0.6.75 (2026-10-04, chart monthly-window fix); L0 and
  SOCIAL on 0.6.74 (unique-outputs fix only).
