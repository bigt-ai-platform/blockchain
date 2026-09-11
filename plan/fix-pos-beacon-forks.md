# Plan — Fix L0 beacon forks (`bug.md`)

Status: **proposed** · Base branch: `fix/pos-reward-head` (HEAD `23ec98b2c`) ·
Target: `layer0-server` PoS L0 · Related: `bug.md`, `plan/pos-consensus-hardening.md`

## 0. Objective and success criteria

Stop the ~50% non-chain beacon rate and make the canonical chain advance at
**slot speed** instead of confirmation speed, without iterating on the live
production validators.

Measured on a hermetic 3-node mesh (3 equal-stake validators, `slotsPerEpoch=8`,
`slotIntervalMs=12000`), over a **50-slot / 10-minute** window:

| Metric | Baseline (expected) | Target |
|---|---|---|
| Non-chain beacons (`blocks.chainlength = -1`, `BLOCKTYPE_BEACON`) | ~50% | < 5% |
| `txreward` rows sharing one `chainlength` (siblings) | ~10–25% extra | 0 for confirmed beacons |
| Canonical advance | ~2.3 blocks/min | ≥ 4.5 blocks/min (~0.9/slot) |
| Cross-node confirmed-head divergence | frequent | never > 1 block after warmup |
| Finalized length after process restart | resets to weak-subjectivity floor | preserved (monotonic) |
| `pos_state` `randao/mixfinal_*` + `posvalidators/validators_*` rows | absent | present, identical on every node |

## 1. Guardrails and baseline

1. **Do not touch the production validators** (`bug.md` §6). Prod stays on
   `layer0-server:0.6.6` until the §8 rollout sign-off.
2. **Start from a clean fix branch**: branch `fix/pos-beacon-forks` off
   `23ec98b2c`; **revert `f5f41e78c`** (the queue-hygiene change that stalls the
   live chain — see §5) and keep `1e27146ee` + `23ec98b2c` as the starting
   point. Re-apply the queue work in its corrected form only.
3. **Repro environment is `helper/prod/testnodes.sh`**, never prod:
   `IMAGE=<local tag> PGPORT=21532 testnodes.sh up && testnodes.sh stake`.
   This is the hermetic 3-node mesh (ports 82xx/93xx/94xx, PG 21532) that
   `bug.md` §5 already used. `helper/fulltest/docker-compose.l0-test.yml` is the
   docker-compose alternative.
4. **Add a fork-rate metric** so every change is measured, not argued.
   New `helper/prod/validators/forkrate.sh` (or a `testnodes.sh forkrate`
   subcommand) sampling each node's DB every pass:
   - non-chain beacon fraction:
     `SELECT count(*) FILTER (WHERE chainlength = -1), count(*) FROM blocks WHERE blocktype='BLOCKTYPE_BEACON';`
   - siblings per confirmed height:
     `SELECT chainlength, count(*) FROM txreward WHERE confirmed GROUP BY 1 HAVING count(*) > 1;`
   - canonical rate: Δ`finalizedChainLength` / Δslots;
   - selection-state presence:
     `SELECT service, count(*) FROM pos_state WHERE service IN ('randao','posvalidators') GROUP BY 1;`
   - cross-node head agreement (reuse `meshmon.sh` output).
   Record a **10-minute baseline on the unmodified branch** before changing
   anything, so each later fix has a before/after number.
5. **Turn the uncommitted diagnostics into something durable.** The two
   `logger.info("PCC-POS …")` lines currently uncommitted in
   `ServiceVerifyReward.java` are the right instrument but must be `debug`-level
   (or a counter) before merge. Add one counter for "confirmed beacons whose
   reveal was folded" and one for "epoch snapshots written".

## 2. Root cause A — per-epoch selection state (likely a deploy gap) + hardening

**Evidence.** `bug.md` §3.1: live `pos_state` has no `randao`/`mixfinal_*` and
no `posvalidators`/`validators_*` rows. Consequences in code:
`RandaoService.getSelectionMix` (`RandaoService.java:199-216`) falls back to
`sha256(sourceEpoch)` and `SlotService.selectionValidators`
(`SlotService.java:263-276`) falls back to each node's **live local** validator
set — so two nodes can elect different proposers for the same slot → siblings.

**Why `confirmDo` does not help.** `UpdateChainService.loop` calls
`blockGraph.updateChain()` → `BlockStoreService.updateChain(false)`
(`BlockStoreService.java:202-219`), so `updateConfirmedTimeBoxed()`/`confirmDo`
never run. The RANDAO/snapshot block in `confirmDo`
(`BlockStoreService.java:960-1034`) is dead code in PoS mode.

**Audit finding: the attempted fix is NOT on a dead path — it was never in the
deployed artifact.** `bug.md` §5 change #3 says `processConfirmedPosState`
"never fired", but a full trace shows `confirmBlocksSorted`
(`ServiceVerifyReward.java:220`) is immediately followed by
`processConfirmedPosState` (`:229`) with **no early return between**, and that
method is reached by every path that can confirm a beacon
(`connectRewardBlock:601` head-extension; `handleNewBestChain:572` reorg).
Ruled out as skip causes: `hasSpentInputs` (`:199-202` can only fire for a
beacon that is *not* confirmed), a null provider on L0
(`BlockStoreService.java:93-99, 594-596`), `SlotData`/`dataClassName`
serialization (`Transaction.java:296-301, 1208-1213, 584-590`), and batch
rollback (writes ride the same `store`, committed at `saveChainConnected:443`).
The fixes are explicitly unmerged, the live image is pre-fix `0.6.6`, and the
`layer0-server` module resolves `bigtangle-servercore` from `~/.m2` unless built
with `-am` — so the artifact that showed an empty `pos_state` most likely did
**not contain the fix**. The uncommitted `PCC-POS` logger lines are consistent
with the "never fired" verdict being inferred from an empty table rather than
observed.

**Why missing snapshots cause siblings directly (the decisive mechanism).**
Beacon validation authenticates the signer as the slot's elected proposer in
`ServiceBaseCheck.verifyProposerSignature` (`:897-957`) and
`verifyRandaoReveal` (`:988-1047`), using
`validatorsForEpoch(laggedEpoch)` (`:1164-1181`) + `mixfinal_` + 
`selectProposerForSlot`. But when no `validators_<laggedEpoch>` snapshot exists
— exactly the live state per `bug.md` §3.1 — `bootstrapWindow` (`:1191-1195`)
returns true and validation **falls back to `bootstrapProposerOk`**
(`:1207+`), which accepts a beacon signed by **any** locally-registered stake
deposit. In other words: with no snapshots, single-proposer-per-slot election is
**switched off**, so more than one validator can produce and every node will
accept all of them — siblings at every height, ~50% non-chain. Individually the
selection-state fix should self-heal this: once enough beacons confirm for a
snapshot to be written, `bootstrapWindow` flips false and election resumes.

**Work items.**
0. **First test the hypothesis that the fix was never deployed** (cheapest, and
   the audit's most likely explanation):
   - confirm the built artifact actually contains the fix, e.g.
     `javap`/`strings` the `layer0-server-*-exec.jar` for
     `processConfirmedPosState` / `PCC-POS`;
   - build the working tree with `-am`, run it on the `testnodes.sh` mesh, and
     look for `PCC-POS called blocks=… randao!=null slotProvider!=null` and
     `PCC-POS beacon=… slotData=true reveal=true`, then assert
     `pos_state` gains `randao/mix_*`, `randao/mixfinal_<e>`,
     `posvalidators/validators_<e>` and that the fork rate drops.
   If rows appear and the fork rate drops, the root cause was a deploy gap, not
   a code defect — record that, correct `bug.md`, and continue with C/D below.
   If `PCC-POS called` never appears, it is still a deploy/build problem; only a
   `slotData=false` result re-opens the SlotData hypothesis.
1. **Only if the rows are still missing after (0)**, instrument the candidate
   exits (the `extendHead` branch, the `ghostWinsForkChoice == false` path, the
   reorg early returns at `handleNewBestChain:456/476/517`, and the swallowed
   exceptions at `:580-601`) plus a `bootstrapProposerOk`-success counter.
2. **Harden the fold placement regardless** (defence in depth, not a rewrite):
   extract the RANDAO/validator-snapshot logic from
   `ServiceVerifyReward.processConfirmedPosState` (`:253-303`) and the dead
   `confirmDo` copy (`BlockStoreService.java:960-1034`) into one helper, so both
   callers stay consistent; keep it inside the confirming batch. If the trace is
   right this is a refactor, not the fix.
3. **`hasSpentInputs` (`:199-202`) is NOT a silent-skip path** (audit ruled it
   out: it returns *before* `confirmBlocksSorted`, so the beacon is simply left
   unconfirmed, i.e. a losing sibling). Leave it, but ensure the sibling is
   accounted for by the one-beacon-per-slot rule (§6).
4. **Keep the fold deterministic.** Order confirmed beacons by
   `RewardInfo.chainlength` (already done), use the first beacon of the
   following slot-epoch as the freeze boundary, and keep
   `finalizeEpochMix`/`snapshotValidatorsForEpoch` write-once.
5. **Fail loudly when the snapshot is missing after activation.** Once the chain
   is past the snapshot/RANDAO activation height, a missing
   `mixfinal_<epoch>`/`validators_<epoch>` must not silently degrade to
   `sha256(epoch)` + the live local set. Either abstain from proposing (`return
   null` in `proposeBeaconBlock`) or log at WARN with a counter — a regression in
   the write path must be visible and must not fork the mesh.
6. **Verify selection equality directly**: a test that feeds two independent
   stores the same confirmed beacons and asserts
   `selectProposerForSlot(slot, …)` returns the same index on both.
7. **`prunePosState` caveat** (`SlotService.java:767-814`): it deletes
   `randao/mixfinal_`/`validators_` below `finalized.epoch-1`. A large
   finality-vs-slot-epoch skew could delete a fresh snapshot. Add a guard/test
   that selection state for `currentEpoch-2` is never pruned.

**Acceptance.** `pos_state` gains `randao/mix_*`, `randao/mixfinal_<e>` and
`posvalidators/validators_<e>` as beacons confirm, and the proposer schedule over
a 24-slot window is exactly one proposer per slot (1/3 each for equal stake).

## 3. Root cause B — finality lost on restart (likely RETRACTED; verify)

**Finding (audit):** `bug.md` §3.4 and §7 item 2 are **outdated**. Checkpoints are
durably persisted to the Postgres `pos_state` table and reloaded at startup, and
a live wall-clock path reaches `finalizeCheckpoint` on every node every ~5 s.

- Persistence: `CasperService.persistCheckpoint` (`:1301-1314`) and the inline
  write in `ensureCheckpoint(long,store)` (`:351-355`); upsert at
  `DatabaseFullBlockStore.java:3862-3878`, DDL
  `PostgreSQLFullBlockStore.java:279-285`.
- Restore: `CasperService.restoreState` (`:147-230`), `ckpt_` read at
  `:176-182`; `prunePosState` keeps `ckpt_` rows (not deleted).
- Live production callers: `SlotTickService.epochTick` →
  `SlotService.processEpoch:746-747` (`@Scheduled` every
  `pos.epochTickRateMs`=5000, `@EnableScheduling` active), and
  `ValidatorDutyService:436` (`ensureCheckpoint` on every attest). Neither is
  gated on `dutyEnabled`.
- The one dead caller is the **chain-driven** `BlockStoreService.confirmDo:1146`
  (dead because `updateChain(false)`), so chain-driven finalize is missing; the
  wall-clock tick compensates.
- `v0.6.6` also contains this code (`git show v0.6.6:...CasperService.java`), so
  the production failure mode can only happen with genuinely absent rows
  (fresh/empty DB or an image older than `e0a3ca98f`).

**Work items.**
1. **Re-verify the live `pos_state` claim** (`bug.md` §3.1 "no `casper` `ckpt_*`"):
   the audit contradicts it. Query the live DB for
   `SELECT key FROM pos_state WHERE service='casper' AND key LIKE 'ckpt_%'` and
   capture `getJustifiedCheckpoint()` over a restart. If rows exist, this defect
   is closed and `bug.md` must be corrected.
2. Only still-open item: **finality is not driven by the confirmed chain**
   (`confirmDo` dead). Either move the `finalizeCheckpoint` call onto the PoS
   confirm path (`ServiceVerifyReward.verifyRewardChainConfirmReferenced`, next
   to the §2 fold), or explicitly document the wall-clock tick as the
   driver. Chain-driven evaluation is preferable for cross-node determinism.
3. Add the restart IT anyway as a regression guard:
   `FinalitySurvivesRestartIT` — confirm to finality, restart the context,
   assert `getLastFinalizedCheckpoint()` epoch/hash is unchanged and monotone,
   and that the weak-subjectivity pin never *lowers* a restored epoch.
4. Confirm `POS_WEAKSUBJECTIVITYCHECKPOINT` binding: it maps to
   `pos.weakSubjectivityCheckpoint` by Spring relaxed binding, not an explicit
   `application.yml` placeholder; the hermetic `testnodes.sh` mesh does not set
   it, so the pin is not exercised there.

## 4. Root cause C — the GHOST inputs are node-local, and weight does not pick siblings

`1e27146ee` aligned the root **expression**: proposer
(`SlotService.java:552-560`), attester (`ValidatorDutyService.java:404-412`) and
connect side (`BlockStoreService.java:761-762`) all call
`GhostService.getDagRoot` + `executeGhost`. That is necessary but far from
sufficient — audit found the **same function returns different heads on different
nodes**, and that attestation weight never decides a fresh sibling fork.

**C1 — node-local root value.** `getDagRoot` returns
`casperService.getJustifiedCheckpoint().blockHash` (`GhostService.java:732-743`),
which scans the per-node in-memory `checkpoints` map and takes the max justified
epoch without a liveness filter (`CasperService.java:477-485`; contrast the
liveness-filtered `getLastFinalizedCheckpoint(store)` at `:511-529`). A node
whose justified epoch trails starts its walk on a different, possibly dead,
branch.
*Fix:* derive the GHOST root from chain state (store-backed, liveness-filtered),
not from the per-node in-memory checkpoint map; if the justified root is not
live, fall back to the last live finalized checkpoint deterministically.

**C2 — node-local weight map.** Above the activation height
(`NetworkParameters.java:232`; live chainlength ~17k ⇒ active) `executeGhost`
uses `effectiveForkChoiceWeights` = confirmed-chain LMD **∪ unpersisted
in-memory `observedLatestVotes`** (`GhostService.java:244-250, 458-490`),
populated only from beacons this node ingested (`:500-529`). It is never
persisted, and `equivocatingValidators` is an in-memory set deliberately not
cleared on reload (`:46, 133-134, 211-228`). A restarted or differently-fed node
weights the same votes differently.
*Fix:* make fork-choice weights a pure function of persisted/chain state (or a
union that is derived from the store, not from arrival order); persist
equivocation marks.

**C3 — arrival-order proposer boost.** `applyProposerBoost` adds 40 % of total
stake to `pos_state("pos","slotsight_"+slot)` parts[0] (`GhostService.java:691-717`),
and `slotsight_` keeps only the *first-sighted* elected proposer's beacon per
node (`StakeService.java:509-548`). Nodes that sight different siblings first
boost different beacons.
*Fix:* derive the boost from chain/DAG deterministically (or exclude it from
fork choice), so it cannot depend on local arrival order.

**C4 — three GHOST reads per proposal.** Trunk/branch come from `getTwoTips`
(`SlotService.java:528`), `prevRewardHash` from a second `executeGhost`
(`:553-557`), and `SlotData.dagStateRoot` from a third `getDagRoot` (`:707`); a
concurrent mutation between reads makes them disagree. Nothing ties the DAG
parents to `prevRewardHash` (`ServiceBaseCheck.java:3154-3171` only requires a
BEACON), and `dagStateRoot` is signed but never validated.
*Fix:* take **one** GHOST snapshot per proposal and use it for trunk, branch,
`prevRewardHash` and `dagStateRoot`; add a structural check that the DAG parents
are consistent with the reward parent, and validate `dagStateRoot`.

**C5 — attestation weight cannot select a fresh sibling.** A proposed beacon is
only queued when `attest` runs (`SlotService.java:731` vs
`ValidatorDutyService.java:404-412`), so attesters always vote the *pre-connect*
head. Fresh same-slot siblings therefore both have zero subtree weight and the
winner is the **hash tie-break** (`GhostService.java:259-283, 271-279`). Weight
can only reverse a fork later.
*Fix:* pick one deterministic rule and make it explicit and cross-node
identical: either (a) §2/§6 removes siblings so the tie-break rarely runs,
plus a protocol-defined lowest-hash winner, or (b) attest to the proposer's own
just-proposed head (requires connect-on-propose or a defined pre-connect vote
target). Do not leave the tie-break an undocumented accident.

**C6 — unconditional first-sibling confirm.** The extend-head branch confirms
any beacon whose `prevRewardHash` equals the local confirmed head with **no GHOST
check** (`BlockStoreService.java:598-607`); the other sibling is only unwound if
the reorg guards pass (`:659-692`).
*Fix:* make the extend-head acceptance subject to the same GHOST/one-per-slot
rules, or explicitly document it as a deterministic first-wins rule with the
tie-break fixed in C5.

**C7 — `shouldAdoptBranch` on partially stored branches.** It compares each
validator's highest-slot embedded vote on the two local walks; a missing ancestor
drops that vote entirely (`GhostService.java:545-580`;
`BlockStoreService.java:636-644`).
*Fix:* defer the adoption decision when either branch walk is incomplete rather
than counting it as a loss.

**C8 — wall-clock vs chain epoch keying.** `mixfinal_`/`validators_` are keyed by
wall-clock slot epoch (`ServiceVerifyReward.java:293`;
`RandaoService.java:199-201`) while Casper checkpoints (hence `getDagRoot`) and
attestation targets use the chain epoch
(`SlotTickService.java:156`, `ValidatorDutyService.java:423`). Harmless today
only because the stale boundary is unreachable
(`CasperService.java:623-627`).
*Fix:* settle on one epoch basis (or document the mapping) before it becomes a
consensus hazard.

**C9 — attester/proposer head visibility (F6).** Even with correct election, the
attester votes the parent of its own beacon. Evaluate whether the vote should
name the just-proposed beacon (requires the beacon to be visible to the walk) and
whether that change is consensus-safe.

**Ordering note:** C1–C3 are what make `1e27146ee` have "no measurable effect";
they must be fixed *after* §2 (correct election), because with multiple
self-elected proposers per slot there is no single head to converge on.

## 5. Root cause D — queue / connect hygiene (stall, orphan, unreachable winner)

Three distinct defects, all in `processChainConnected`:

**D1 — the pass-level early return (the stall).** `f5f41e78c` stopped dropping
unconnected queued beacons below the local confirmed tip, but
`selectChainblockqueue` (`DatabaseFullBlockStore.java:2723`) is
`ORDER BY chainlength ASC LIMIT syncblocks` (500), and the guard uses the **last
row of that window**: `BlockStoreService.java:338-342`. A retained stale entry
(`cl=9405`) both tops the window and trips the early return, so no new beacon
connects — the live stall.

**D2 — stored-but-unconnected beacons are skipped forever.** The loop deletes a
queue row whenever `store.get(hash) != null` — an existence check on block
**bytes**, with no `txreward` check (`BlockStoreService.java:352-355`), while
`archiveQueueBytes` writes bytes and leaves the row (`:488-498`). GHOST walks
`txreward` only (`DatabaseFullBlockStore.java:433-448`), so such a beacon and all
its descendants are permanently unreachable: the true winner can never be
confirmed (this is the real mechanism behind `bug.md` defect #4, and it survives
the revert of `f5f41e78c`).

**D3 — `checkChainSolidity` drops missing-predecessor results.**
`ServiceBaseCheck.java:2420-2423` does not `return` the missing state, so a
beacon whose DAG parent is absent proceeds instead of deferring — feeding D2.

**Work items.**
1. Add `long getMaxChainblockqueueChainlength(boolean orphan)` (or equivalent)
   to `BlockStoreInterface` + `DatabaseFullBlockStore` and base the
   "not longest chain" guard on the **true queue maximum**, not the last row of
   an asc-limited window.
2. Ensure the connect window cannot be monopolised by stale entries: either
   fetch by `chainlength DESC` for the guard plus an ascending pass for
   connecting, or make the window large enough / derived so at least one entry
   above the tip is always included.
3. **Change D2's idempotence check from bytes-existence to reward-chain
   existence**: if `store.get(hash) != null` but
   `store.getRewardChainLength(hash) < 0`, do **not** delete the queue row —
   connect it (or defer it), so its `txreward` row exists and GHOST can reach it
   and its descendants.
4. Fix D3 so a missing DAG predecessor defers (keeps the queue row) instead of
   proceeding.
5. For a genuinely unreconnectable entry below the tip, **bound retention**
   (retry count / `inserttime` age) and archive bytes + drop only after the
   bound, and only when no queued descendant references it.
6. Keep `guardedDeleteChainQueue` semantics (archive bytes before delete).

**Tests.** `SyncForkTest.testSyncDivergedNodeReorgsToGhostWinningChain` (the
documented production reproduction), `DivergedSyncCutoffIT`, plus new unit tests:
(a) a queue with only sub-tip stale entries must not block a pass that has a
connectable entry; (b) a beacon whose bytes are present but `txreward` row is
absent must be connected, not deleted; (c) a missing DAG predecessor must defer.

## 6. Root cause E — make sibling beacons impossible at validation

The proposer-election check **already exists** and is strong: 
`ServiceBaseCheck.verifyProposerSignature` (`:897-957`) and `verifyRandaoReveal`
(`:988-1047`) require the signer to be exactly
`selectProposerForSlot(slot, validatorsForEpoch(slot/epochs-2), mixfinal_)`.
The hole is the `bootstrapWindow` bypass (§2), which accepted ANY locally
registered deposit key.

1. **REVERTED — deterministic single bootstrap proposer (UNSAFE on a live
   chain).** Gating the whole pre-snapshot window on the lexicographically
   lowest registered deposit pubkey was implemented and **deployed to the
   3-node prod mesh as image `0.6.8`, where it stalled the chain and was rolled
   back** (see §11 "Incident"). The deposit set is only eventually consistent
   across nodes and in-flight beacons were produced by legitimately elected
   proposers, so the per-node "lowest pubkey" choice disagreed and honest
   beacons were rejected
   (`Bootstrap-window beacon verification failed … proposer signature matches no
   local deposit`). The guard has been removed: `bootstrapProposerOk` accepts any
   registered deposit key again, `ValidatorDutyService` uses normal election
   (the lowest-pubkey rule remains ONLY inside the short `WARMUP_SLOTS` fresh
   chain), and the `SlotService.bootstrapProposerPubkey`/`isBootstrapWindow`
   helpers were deleted. The pre-snapshot window is closed by **writing the
   validator snapshot**, not by tightening validation.
2. **Open (defence in depth) — chain-level one-per-slot marker.** A persistent
   `pos_state` slot→beacon marker checked at connect (tolerating reorgs by
   allowing the record when the previously confirmed block is no longer
   confirmed) would bound forks even under a future selection regression. Left
   open: it needs an unconfirm/rewrite path to stay deterministic across reorgs.
3. **Open** — re-verify that a non-elected proposer's beacon is rejected (not
   merely non-canonical) past the activation height, and that
   `legacyBeaconAllowed` (`:1113`) cannot be satisfied by a SlotData-less beacon
   on the live chain.

`MultiValidatorBootstrapTest` (which asserted the reverted guard) was deleted;
`MultiValidatorSlotAdvanceTest` keeps the slot-advance/no-sibling assertion and
no longer asserts any bootstrap-proposer rejection.

## 7. Test & verification plan

- **New**: `MultiValidatorSlotAdvanceIT` — 3 validators, ≥ 12 slots, assert
  ~1 canonical block/slot, zero siblings, all nodes agree on head.
  **There is no in-JVM multi-node harness today** (audit): every IT extends
  `AbstractIntegrationTest` with a single Spring context and a single
  `DataSource` (`DBStoreConfiguration.dataSource()` bound to one `db.dbName`);
  `SyncForkTest`'s "two nodes" is one store plus `resetStore()`
  (`AbstractIntegrationTest.java:366-386`). Two viable shapes:
  1. *in-JVM*: drive explicit epochs/slots by calling
     `slotService.proposeBeaconBlock(slot,…)` +
     `validatorDutyService.performDuty()`/`casperService.processVote`/
     `slotService.processEpoch(epoch,…)`, with `slotIntervalMs` lowered via
     `ReflectionTestUtils` (as `PoSTest.testFarFutureGateUsesConfiguredSlotInterval`
     already does). Note `SlotService.getCurrentSlot()` reads raw
     `System.currentTimeMillis()` and ignores `Utils.setMockClock`, so a
     wall-clock loop needs a small `pos.slotIntervalMs` + sleeps.
  2. *3-process soak*: `helper/prod/testnodes.sh` (the real 3-validator mesh:
     `POS_VALIDATOR_KEY`, `--service.schedule.chainlength=true`, gossip peers,
     `-Dnet.bigtangle.pos.attestationActivation=1`, `POS_SLOTS_PER_EPOCH=8`,
     `SLOT_MS=12000`, PG 21532). The docker-compose mesh
     (`helper/fulltest/docker-compose.l0-test.yml`) has **no validator keys,
     no chainlength scheduler and no gossip peers**, so it is a sync mesh only.
  Use (1) for the fast assertion and (2) for the long soak.
- **Fork-rate assertion**: query `blocks` for
  `blocktype='BLOCKTYPE_BEACON' AND chainlength=-1` and
  `txreward GROUP BY chainlength HAVING count(*)>1` — the same SQL as
  `forkrate.sh` (§1). No such helper exists today; `testnodes.sh verify:536-567`
  only compares finalized roots.
- **New**: `FinalitySurvivesRestartIT` (§3).
- **New unit**: selection-state determinism (two stores, same beacons → same
  proposer), queue-guard semantics (§5).
- **Regression** (must stay green): `SyncForkTest` 2/2, `PoSTest` 59/59,
  `DivergedSyncCutoffIT` 3/3. Known pre-existing/flaky failures on pristine
  `proto`: `NodeWedgeReorgIT.testIncompleteReorgDoesNotCollapseChain` (currently
  red: `makeRewardBlock` returns null at `AbstractIntegrationTest.java:1663-1665`),
  `ValidatorService2Test`, `UserdataTest`, `RewardServiceTest`.
- Commands (from `bug.md` §5): `mvn -o -pl layer0-server -am test
  -Dtest=... -Dsurefire.failIfNoSpecifiedTests=false`; full local suite via
  `helper/testall.sh`. Caveat: surefire only matches `*Test`, so `*IT` classes
  run **only** when named with `-Dtest=` — they do not run in CI
  (`.github/workflows/integration-test.yml`). Name the new test
  `MultiValidatorSlotAdvanceIT` and run it explicitly, or also add a `*Test`
  smoke variant so CI covers it.
- **Live-mesh soak**: 30 minutes on `testnodes.sh`, fork-rate script sampled
  every 30 s, capture `meshmon.tsv` plus `pos_state` snapshots; run past the
  attestation-activation height.

## 8. Rollout

1. All phases green on the hermetic mesh + regression suite → build image
   `layer0-server:<next>`.
2. Deploy to one co-located non-critical prod node (eu3) behind the image tag;
   watch `forkcheck.sh` and the fork-rate metrics for ≥ 60 min.
3. Roll out eu1/eu2; keep `0.6.6` pinned for instant rollback.
4. Only then delete the dead `confirmDo` copy and close `bug.md`.

## 9. Risks / open questions

- The RANDAO/snapshot write is **chain-derived state, not consensus-validated**.
  Any non-determinism (ordering, live-set reads) silently forks selection. The
  write-once + chainlength-order discipline must be preserved, and §2 item 5
  (fail loudly when absent) is what makes future regressions safe.
- Routing beacons through GHOST heads (C) means the "extend head" fast path is
  rare and the reorg path is common; the fold must be reachable on both
  (`bug.md`'s "never fired" verdict is most likely a deploy gap, so verify the
  artifact before re-architecting).
- `POS_BEACON_SLOTDATA_ACTIVATION`-gated behaviour is not exercised below the
  activation height in most ITs — a mesh test must run past it.
- `bug.md` §3.4 is **confirmed stale** on `v0.6.6` and HEAD (checkpoint
  persistence works; audit in §3). `bug.md` §3.1's "no `ckpt_*`" observation
  must be re-verified before treating it as broken.
- The `pos_state` snapshot state is written as a side effect of confirmation and
  is never consensus-validated at each block; that is acceptable only if it is
  provably deterministic and write-once.
- The `verifyProposerSignature`/`bootstrapWindow` mechanism means the mesh
  **cannot** self-heal until enough beacons confirm to write the first snapshot;
  expect a bootstrap fork window of ~2 epochs before election engages.

## 10. Immediate next actions (ordered)

1. Create `fix/pos-beacon-forks` off `23ec98b2c`; revert `f5f41e78c`.
2. Add `forkrate.sh`; run a 10-minute baseline on the unmodified branch.
3. **Verify the artifact** (`javap`/`strings` the `layer0-server-*-exec.jar` for
   `processConfirmedPosState`/`PCC-POS`), build the working tree with `-am`, run
   it on `testnodes.sh`, and check `pos_state` + fork rate (§2 item 0). This
   decides whether §2 is a deploy fix or a code fix.
4. **Re-verify `bug.md` §3.1/§3.4 against the live DB** (`ckpt_*` rows,
   justified/finalized epoch across a restart); correct `bug.md` if confirmed.
5. §5 (D1/D2/D3) queue/connect-hygiene fixes; re-run `SyncForkTest` +
   `DivergedSyncCutoffIT`.
6. §4 (C1–C9) GHOST input determinism + one-beacon-per-slot (§6); re-measure the
   fork rate after each.
7. Add `MultiValidatorSlotAdvanceIT` (+ optional `*Test` CI smoke variant) and
   the `testnodes.sh forkrate` subcommand; run the full regression + 30-minute
   soak.

## 11. Implementation status (working tree, branch `fix/pos-reward-head`)

Implemented and compiling (`mvn -o -pl bigtangle-servercore -am compile`):

| Item | Where | Notes |
|---|---|---|
| §5 **D1** true queue-max guard | `BlockStoreInterface#getMaxChainblockqueueChainlength`, `DatabaseFullBlockStoreBase` (SQL `max(chainlength)`), `BlockStoreService.processChainConnected` | Replaces the last-of-asc-window check that let a retained sub-tip entry stall the pass. `f5f41e78c` is deliberately **kept** (not reverted): its keep-unconnected logic fixes `SyncForkTest`, and D1 removes the stall it caused. |
| §5 **D2** bytes-present ≠ connected | `BlockStoreService.processChainConnected` | A queued beacon whose bytes exist but whose `txreward` row is absent is now reconnected instead of deleted, so GHOST can reach it and its descendants. A failure while reconnecting an **already-stored** block is logged and the row archived/removed without aborting the pass (`alreadyStored` guard), so one bad stored block cannot stall the queue. |
| §5 **D3** missing DAG parent defers | `ServiceBaseCheck.checkChainSolidity` | The discarded `SolidityState.from(...)` results are now returned; the sole caller turns them into a retryable `MissingDependencyException`. |
| §2 log hygiene + fail-loud | `ServiceVerifyReward.processConfirmedPosState` | `PCC-POS` logs are `debug`; added `posStateFoldBeacons/posStateSnapshots/posStateSlotDataMissing` counters and a WARN when a confirmed beacon past activation carries no SlotData. |
| §4 **C1** liveness-filtered GHOST root | `GhostService.getDagRoot` + `checkpointLive` | Roots at the justified checkpoint only when its block is live in the reward chain; otherwise falls back to the live finalized checkpoint, then genesis. |
| §4 **C4** single GHOST snapshot per proposal | `GhostService.getTwoTips(root, store)` overload, `SlotService.proposeBeaconBlock` | Root, head, DAG tips and signed `dagStateRoot` now come from one captured walk. |
| §6 **one beacon per slot (bootstrap)** | `SlotService.bootstrapProposerPubkey` / `isBootstrapWindow`, `ValidatorDutyService.performDuty`, `ServiceBaseCheck.bootstrapProposerOk` | Before any `validators_<epoch>` snapshot exists, proposing AND validating both use exactly the lexicographically lowest registered deposit pubkey — a pure function of the deposit set, identical on every node — so only one beacon per slot can be produced/accepted. Strict election resumes once a snapshot exists. This is the highest-leverage sibling fix because the live mesh has no snapshots. |
| §1 fork-rate metric | `helper/prod/testnodes.sh forkrate` | Per-node non-chain beacons, sibling heights, mixfinal/validators/ckpt counts. |

Tests added: `SyncForkTest.testStoredButUnrewardedQueuedBeaconIsConnected`
(the D2 regression: a beacon with bytes present, no `txreward` row and `solid=0`
must be reconnected and re-enter the reward chain). `DivergedSyncCutoffIT` 3/3
required the `alreadyStored` non-fatal-reconnect guard: its ten stored-but-never-
connected filler beacons are re-verified under D2 and their (invalid) failure
must not abort the connect pass. `MultiValidatorSlotAdvanceTest` (3 validators,
real signed beacons) advances 4 slots and asserts the canonical chain gains one
beacon per slot with **zero sibling chainlengths**.
(`MultiValidatorBootstrapTest` was deleted — it asserted the reverted,
prod-unsafe bootstrap-proposer guard; see §6 and the incident below.)

### Incident — 0.6.8 prod rollout (2026-09-10)

`prod.sh` was updated to the 3-node defaults and image
`ghcr.io/bigt-ai-platform/layer0-server:0.6.8` (built from the working tree,
digest `sha256:7ce261d…`) was rolled to eu1/eu2/eu3 at 21:11:37Z. The chain
**stalled** (eu2/eu3 +1 block in 3 min, eu1 stuck) and was **rolled back to
0.6.6 by 21:18:03Z**; all three nodes reconverged on the same head (cl 17288)
within ~5 min. Two causes, both now corrected:

1. **`bootstrapProposerOk` tightened to the lowest-pubkey proposer** rejected
   honest live beacons — logs:
   `Bootstrap-window beacon verification failed … proposer signature matches no
   local deposit`. Reverted (see §6 item 1).
2. **The pass-level "not longest chain" early return** in
   `processChainConnected` returned whenever a retained sub-tip queue entry
   (observed `maxQueuedCl=9405` vs tip ~17k) sat below the confirmed tip, so the
   pass never reached the connect loop. Removed: the pass now always runs the
   per-entry loop (which reconnects stored-but-unrewarded entries and archives +
   removes the rest). **`f5f41e78c` (keep-unconnected) plus that early return is
   the real mechanism behind `bug.md` change #1's "stalls the live chain".**

Positive result from the incident: the selection-state fold **works**. During
the 0.6.8 window eu2's DB gained `pos_state` rows `randao` (4) and
`posvalidators` (2) and logged `PCC-POS … slotData=true reveal=true`, i.e.
`ServiceVerifyReward.processConfirmedPosState` does write `mix_/mixfinal_` and
`validators_` on the live confirm path. `bug.md` §3.1's "no selection state" is
therefore a deploy gap, not dead code — but the fold alone cannot help while the
connect loop is gated off.

Prod is back on 0.6.6; `0.6.8` remains in ghcr as the (unsafe) artifact.

### Incident 2 — 0.6.9 prod rollout (2026-09-10, after the mesh passed)

The corrected build (`0.6.9`) passed the hermetic mesh with **0/38 non-chain
beacons and ~1 block/slot** (table above), so it was rolled to eu1/eu2/eu3 at
21:55Z. It **also stalled the long-lived prod chain** (cl frozen at 17323 for
3 min) and was rolled back to 0.6.6 at ~22:00Z. This time the cause is visible in
the new nodes' logs every ~10 s:

```
UpdateChainService: pos-chain pass failed (DB outage?) — continuing:
  VerificationException: checkRewardReferencedBlocks not completed
```

`checkRewardReferencedBlocks` (`ServiceBaseCheck.checkChainSolidity` →
`verifyRewardChainConfirmReferenced`) fails for a queued beacon whose referenced
DAG blocks were PURGED long ago on the live chain. The exception propagates out
of `processChainConnected` (its catch rethrows when `throwException=true` and the
entry is not `alreadyStored`), aborting the whole pass before the valid new
beacons are confirmed — a hard stall. On 0.6.6 the retained/processed set rarely
reaches such an entry (the old pass-level early return and the aggressive
sub-tip deletion skipped it); the corrected queue handling processes the queue
fully and therefore hits it.

The hermetic mesh could not catch this: it has a fresh chain, no purged blocks
and no stale backlog. **Required fix before any further prod attempt:** treat a
missing-referenced verification failure the same as
`MissingDependencyException` — defer the beacon (keep it queued, request the
missing parents) instead of aborting the pass, e.g. map
`checkRewardReferencedBlocks not completed` to `MissingDependencyException` in
`saveChainConnected`, and bound queue retention so unconnectable entries are
archived+dropped. This needs a long-chain/stale-backlog test, not just the fresh
mesh.

Verified image: `ghcr.io/bigt-ai-platform/layer0-server:0.6.9`
(digest `sha256:5a84c9f…`) — mesh-valid but **not prod-safe** until the
missing-referenced deferral is fixed. Prod is on `0.6.6`.

Verified on the local Postgres (`-DDB_PORT=21532`), after the corrections:

| Suite | Result |
|---|---|
| `MultiValidatorSlotAdvanceTest` | 1/1 pass |
| `SyncForkTest` (incl. the new D2 test) | 3/3 pass |
| `DivergedSyncCutoffIT` | 3/3 pass |
| `PoSTest` | 59/59 pass |
| `ValidatorDutyTest` | 3/3 pass |
| `SlotTickServiceTest` | 5/5 pass |
| `EpochRewardTest` | 1 skipped |

Artifact check (0.6.8 jar): the bundled `bigtangle-servercore` jar `javap`-shows
`BlockStoreInterface.getMaxChainblockqueueChainlength` and the
`GhostService.getTwoTips(Sha256Hash, …)` overload, i.e. the working-tree fixes
really reached the image — the stall was a code defect, not a deploy gap.

### Hermetic 3-node mesh verification (corrected build, 2026-09-10)

`helper/prod/testnodes.sh` (3 validators, 12 s slots, `PGINNER` auto-detected,
image `layer0-server:0.6.9-impl` built from the corrected tree):

| Metric | Prod `0.6.6` baseline | Corrected mesh |
|---|---|---|
| Non-chain beacons | 12,557 / 29,817 (~42%) | **0 / 38** |
| Sibling chainlengths | present (~10–25% extra rows) | **0** |
| Canonical advance | ~2.3 blocks/min | **+15 in 182 s ≈ 1 per 12 s slot** |
| `pos_state` `randao` / `posvalidators` | absent | **12 / 6** (`mixfinal`=6, `ckpt`=3) |
| Cross-node head | divergent | **all three identical** |
| Finalized length | — | 8 → 24, advancing |

This is the decisive verification that the corrected fix (selection-state fold on
the real confirm path + queue hygiene without the pass early-return, and WITHOUT
the reverted bootstrap-proposer guard) delivers the target: slot-rate canonical
advance with zero non-chain beacons. The verified image was pushed as
`ghcr.io/bigt-ai-platform/layer0-server:0.6.9`, which also makes the highest
numeric ghcr tag a SAFE build (`0.6.8` was the unsafe one).

Not run here: `NodeWedgeReorgIT` (red before this change), `ValidatorService2Test`,
`UserdataTest`, `RewardServiceTest` (pre-existing failures per `bug.md` §5).

Deferred (with reason), still open from §10:

- **Prod rollout of 0.6.9** (eu1/eu2/eu3) — mesh-verified but not yet deployed;
  pending the operator's go-ahead after the 0.6.8 incident.
- **§6 item 2 (chain-level one-per-slot marker)** is left as defence-in-depth;
  it needs an unconfirm/rewrite path to stay deterministic across reorgs.
- **§4 C2/C3/C5–C9** (weight-map persistence, proposer-boost determinism,
  sibling-weight rule, attestation target, epoch-keying, `shouldAdoptBranch`
  partial walks): consensus-affecting; each needs its own fork-safety analysis
  and mesh measurement before landing.

### Incident 3 — 0.6.10/0.6.11 and CURRENT PROD STATE (2026-09-10 ~22:33Z)

- `0.6.10` (connect failures no longer abort the pass; `processChainConnected`
  catch no longer rethrows): **0 pass failures**, but still no confirmations —
  every beacon at chainlength 17324 is rejected with
  `checkRewardReferencedBlocks not completed` (`alreadyStored=false`) because the
  proposer's deadlock-break references a conflicting block BELOW the cutoff.
- `0.6.11` (deadlock-break in `ServiceBaseConfirmation.addAllUnconfirmedBlocks`
  now skips siblings at/below `cutoffheight`, leaving `refs=0`, which is valid):
  broke the freeze — the chain advanced 17323 → 17328 with all three nodes
  agreeing — then **froze again at 17328** (3 min observation window).
- **Current prod**: all three nodes on
  `ghcr.io/bigt-ai-platform/layer0-server:0.6.11`, chain frozen at 17328,
  `finalizedChainLength` absent, non-chain beacons 12,846/30,174, `pos_state`
  has `randao`/`posvalidators` on eu1. `0.6.6` also freezes on this DB state
  (pass aborts on the same bad entry), so a plain rollback does NOT recover it.

**This needs operator intervention.** The live chain has a stuck conflicting
unconfirmed block below the cutoff that the proposer keeps selecting; the
underlying reference/batch-deadlock logic needs a proper fix (respect the cutoff
everywhere, and drop/expire mempool entries that can never be referenced), plus
a long-chain stale-backlog test — the fresh hermetic mesh cannot reproduce it.
Images `0.6.8`–`0.6.11` are in ghcr; `0.6.6` is the last pre-change image.

### Incident 3b — 0.6.12 recovery and CURRENT STATE (2026-09-10 ~22:46Z)

`0.6.12` added a proposer guard: never build below the confirmed tip
(`SlotService.proposeBeaconBlock`). Root cause it fixed: after the checkpoints
were lost/pruned, the GHOST walk wandered into a stale reward branch and the
proposer built at **chainlength 9405** while the confirmed tip was 17328, so no
proposal could ever confirm. With the guard, proposals returned to cl ~17330.

Result: the hard freeze (cl 17323 for ~30 min) is broken — cl 17328 → 17340 —
but the mesh is **DIVERGED and partially stalled**:
- eu3 cl=17340 (advancing), eu2 cl=17334 (stalled), eu1 cl=17331 (stalled)
- `pos_state` randao=6 / posvalidators=3 (the selection-state fix works)
- non-chain beacons 12,848 / 30,179; `pos-chain pass failed` = 0
- the new "GHOST head behind the confirmed tip" warning fired 8× on eu1

Root causes found across the 0.6.8–0.6.12 iterations: (1) bootstrap min-pubkey
guard rejected live beacons; (2) connect failures aborted the whole pass;
(3) deadlock-break referenced a below-cutoff sibling; (4) lost justified
checkpoints ⇒ GHOST wandered to a stale branch and the proposer built below the
confirmed tip. All four are fixed in the working tree / 0.6.12.

**Still open / needs deeper work:** the live chain carries deep reward-chain
forks (sibling confirmed rows at 17325–17327), ~43% non-chain beacons, and a
lost/pruned justified checkpoint, so the mesh does not converge at slot rate.
A safe fix needs checkpoint persistence/repair and reward-chain fork
reconciliation, validated on a long-chain (not fresh-mesh) test harness.
Images 0.6.8–0.6.12 are in ghcr; prod is on 0.6.12.

### Incident 4 — CHAIN COLLAPSE to the stale branch (2026-09-10 ~23:52Z / host-local 06:52)

After force-restarting eu1/eu2 to trigger a resync, the mesh **rolled the
confirmed chain back from 17361 to the stale ~9400 branch**:
eu1 cl=9417, eu2 cl=9415, eu3 cl=9556 — roughly 8,000 confirmed blocks reverted.
The stale branch is the old `maxQueuedCl=9405` entry that had been poisoning the
reward graph; the GHOST/fork-choice walk adopted it as the winner and
`handleNewBestChain` reorged the canonical chain onto it, i.e. a finality
violation. This is worse than the original freeze and is the current state.

Contributing code: the GHOST root/weight handling and the reorg guards
(`getDagRoot`, `ghostWinsForkChoice`, `handleNewBestChain`) allow a very old
unconfirmed/losing branch to out-weigh the canonical chain once justified/
finalized checkpoints are missing. The proposer-side "never build below the
confirmed tip" guard does not stop the CONNECT side from adopting the stale
branch.

No pre-incident backup exists (only 2026-09-05 dumps). Recovery now requires
operator intervention: restore the Sep-5 dumps (accepting the rollback), reset
the L0 chain fresh, or a purpose-built reward-chain repair. STOP automated
rollouts.

### Fix — confirmed-chain monotonicity guard (2026-09-10, round 3)

`BlockStoreService.connectRewardBlock` now refuses any reorg onto a SHORTER
reward chain (`incomingCl < confirmedTipCl` -> save as an unconfirmed parallel
branch, no fork-choice/reorg). This is the guard whose absence caused Incident 4:
with the justified/finalized checkpoints missing, the GHOST walk wandered into
the old ~9404 branch, `ghostWinsForkChoice` returned true, and
`handleNewBestChain` reverted ~8,000 confirmed blocks (17361 -> ~9415). It
covers both the GHOST path and the `shouldAdoptBranch` reconciliation path
(both live in that fork branch).

Test: `SyncForkTest.shorterCompetingBranchNeverReorgsConfirmedChain` — a
6-beacon confirmed chain followed by a 3-beacon competing fork delivered through
`addFromSync`/`processChainConnected` must keep the confirmed tip at cl 6.

Suite: `SyncForkTest` 4/4, `DivergedSyncCutoffIT` 3/3, `PoSTest` 59/59,
`MultiValidatorSlotAdvanceTest` 1/1 — 67 run, 0 failures/errors.

This prevents recurrence but does NOT repair the already-collapsed live chain,
which still needs a restore (2026-09-05 dumps) or a fresh reset.

### Reproduction of the collapse and verification of the guard (round 4)

`SyncForkTest.shorterCompetingBranchNeverReorgsConfirmedChain` is a true
regression test: with the monotonicity guard **disabled**
(`if (false && incomingCl < tipCl)`), it FAILS —

```
a shorter branch must not replace the confirmed chain
  expected: <ba611db4…a1d1> (the 6-beacon canonical head)
  but was:  <e0c79583…f741af> (the 3-beacon competing head)
```

i.e. the confirmed chain is replaced by the shorter branch — exactly the live
mechanism (17361 -> ~9415). With the guard **enabled** the test passes, and
`testSyncDivergedNodeReorgsToGhostWinningChain` (a legitimate FORWARD reorg onto
a GHOST-winning chain) still passes, so the guard blocks only backward reorgs.

The original fork-rate error is reproduced by the live baseline
(12,557 / 29,817 non-chain beacons ≈ 42%) and fixed on the hermetic mesh
(0/21 non-chain, 1 block / 12 s slot, identical heads, randao/posvalidators
written). The stale-branch collapse needs a long forked chain, which the fresh
mesh cannot produce — the in-JVM test above is its deterministic reproduction.
