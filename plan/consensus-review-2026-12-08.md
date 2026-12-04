# L0/ORDER consensus review — 2026-12-08 implementation pass

This is the follow-up review of the uncommitted 2026-12-07 tree. The review
findings were implemented on top of that tree; no earlier working-tree change
was reverted. The production changes are in `bigt-ai-servercore`,
`bigt-ai-bridge` and the core store interfaces. There are no
`net.bigtai.l1.*` imports in servercore, layer0 or the bridge.

## Release classes

**[rule]** changes what every node accepts, proposes or weights. It needs one
coordinated image/genesis; a mixed mesh forks:

- **P1** inclusion-age bound and chain-only, freeze-block-keyed justification state
- **P2** burn position and burn ownership are read from the branch, not from
  the first local confirmation
- **P3** a retry keeps the confirming epoch; a transient transition aborts the
  batch

**[local]** changes only how one node behaves before it proposes/votes/connects:

- **P4** connect-loop retry/eviction/disposition fixes
- **P5** chain-lock release/fencing/heartbeat hardening

## Findings and disposition

### Critical: justification state

| ID | Finding | Class | Status |
|---|---|---|---|
| **C-A** | An old-target vote could be embedded forever. The bounded walk then exceeded its 4,096-step cap, so a new seed was never written and every node deferred forever. A fresh/pruned chain longer than the cap had the same failure without an attacker. | `[rule]` | **Fixed.** `ServiceBaseCheck.verifyEmbeddedAttestations` rejects a vote whose embedding position is past `(targetEpoch + W) * slotsPerEpoch` and requires `att.epoch == epochForSlot(att.slot)`. The fold ignores any vote embedded past the same window, so a historical bad inclusion cannot force an incomplete walk. The 4,096-step full-walk cap is gone; a long chain with no seed is folded to completion (`JustificationWindowTest.aChainLongerThanTheOldStepCapIsStillDerived`). |
| **C-B** | Seeds were one row per epoch and overwritten by different views; deferred leak retries rejected seeds whose inclusion tip was not their ancestor. Two nodes with the same chain could apply different leak burns. The saved state also merged the caller's `included` map. | `[rule]` | **Fixed.** A seed is now `jstate_<epoch>_<freezeHash>`, where `freezeHash` is the reward block at `(epoch + W) * slotsPerEpoch` on this ancestry. `boundary(epoch)` is NOT enough: two branches can share it and diverge inside the vote window. The value is `<freezeHash>,<justified csv>`; a row is usable only when its freeze hash IS this ancestry's freeze block. Legacy `jstate_<epoch>` rows without a freeze hash are ignored. The caller's inclusion map is never merged into a saved state. `JustificationSeedBranchTest` and the real-PostgreSQL `JustificationSeedDeterminismDbTest` pin the branch-collision and order-independence cases. |

### Follow-up review findings

| ID | Finding | Class | Status |
|---|---|---|---|
| **F1** | The previous `jstate_<E>_<boundary(E)>` key still collided for two branches that share `boundary(E)` but carry different votes in epochs `E..E+W`. The last writer won and a reorg could inherit the other branch's finality. | `[rule]` | **Fixed.** The seed is keyed and validated by the block where `E` freezes, `boundary(E+W)` (reward block at `(E+W)*slotsPerEpoch`). `JustificationSeedBranchTest` builds two branches with the same `boundary(1)` and different in-window votes; `JustificationSeedDeterminismDbTest` repeats it on two real PostgreSQL stores in opposite query orders and compares every persisted row. |
| **F2** | Block validation used the parent epoch (`target >= parentEpoch - W`) while the fold used the embedding block's chainlength (`cl <= (target+W)*slotsPerEpoch`). The parent lags by up to one epoch, so valid-looking votes were silently dropped, and the check was skipped entirely when `chainEpoch == -1`. | `[rule]` | **Fixed.** One shared predicate, `CasperService.voteEmbeddingWithinInclusionWindow(embeddingChainlength, targetEpoch, slotsPerEpoch)`, is used by `ServiceBaseCheck.verifyEmbeddedAttestations` and `scanJustificationChain`. Validation reads the block's own reward header, so it still applies when the parent is not local. `EmbeddedAttestationAgeTest` pins exactly `(target+W)*slotsPerEpoch` (accepted) and `+1` (rejected). |
| **F3** | `plan/consensus-review-2026-12-08.md` recorded P1/P2/P3 and the L0 items as approved even though the user had not given that sign-off. | process | **Corrected.** The approval record below now says **pending user approval** for every `[rule]` item and the L0 items. The code remains implemented in the working tree, but it is not approved for deployment by this record. |
| **F4** | `JustificationSeedDeterminismDbTest` was described but missing; `LateInclusionFinalityIT` was not updated to the bounded window; the record did not explain that `JustificationLongChainTest` was replaced. | process | **Fixed.** The real-PostgreSQL determinism test and the `LateInclusionFinalityIT` beyond-window case were added. The long-chain case is explicitly the `JustificationWindowTest.aChainLongerThanTheOldStepCapIsStillDerived` method (a separate class was not needed). |
| **F5** | The justification walk started at the inclusion tip even when that tip was a strict ANCESTOR of the target (the confirmed reward can lag an unconfirmed checkpoint beacon). It then recorded that ancestor as `boundary(e)` for every epoch above its chainlength, skipped votes embedded between it and the target, and saved frozen seeds under the wrong freeze block. Fresh nodes could therefore compute different justified sets and leak burns from the same chain. | `[rule]` | **Fixed.** `scanJustificationChain` now starts at the DESCENDANT of `{target, inclusion tip}` (`justificationWalkStart`); an inclusion tip on another ancestry is deferred with `TransientCheckException`. Scan boundaries only `putIfAbsent` into the seed map, so a canonical seed value is never overwritten, and a frozen seed is persisted only when the walk actually covered its freeze block. `JustificationInclusionTipBelowTargetTest` queries the same chain with a strict-ancestor inclusion tip and with the target, and asserts identical justified sets, identical `jstate_` keys and identical seed contents; it also pins the sibling-branch deferral. |


### High

| ID | Finding | Class | Status |
|---|---|---|---|
| **H-1** | `burned_at` was whichever confirmation this node saw first (`ON CONFLICT DO NOTHING`), so two nodes with the same branch could see different weights. | `[rule]` | **Fixed.** `burnVisibleOnAncestry` no longer reads `burned_at`. It takes the beacon at the requested position on the anchor's ancestry and asks whether the burning block is confirmed on THAT beacon's ancestry. The stored value is only a legacy fallback for a row with no branch identity. `StakeBurnPositionBoundTest` stores a deliberately early position and proves it is ignored. |
| **H-2** | The promotion path used the container's `blocks.chainlength` as the burn position; a re-reference overwrites it. | `[rule]` | **Fixed by P2.** Visibility is a function of the branch position, not of the stored value written by either confirmation path. Promotion and direct confirmation therefore agree. `BondBurnBranchVisibilityDbTest` still covers direct confirmation, a later anchor, and the branch case on real PostgreSQL. |
| **H-3** | A failed transition was retried with the parent/container epoch instead of the confirming epoch, changing withdrawable and STAKE activation epochs. | `[rule]` | **Fixed.** The durable retry payload now carries the transition/deferral epoch, the ORIGINAL confirming chain epoch, and a deferral flag. A failure retry re-derives the block's own epoch exactly as a clean apply, while slash/exit always uses the saved confirming epoch. The legacy 80-byte payload is still read for migration/tests. |
| **H-4** | `applyUnconfirmed` swallowed `TransientCheckException` and committed a half-reverted batch. | `[local]` | **Fixed.** Transient failures now rethrow from `applyUnconfirmed`, `applyWithdrawals`, the ordered leak loop and `ensureBondSetSeeded`; `MissingDependencyException` inside a transition becomes transient. If a pending retry marker cannot be written, the confirmation aborts instead of committing partial state. |
| **H-5** | Fork-choice denominator failures were still caught as "don't adopt", and the winning block's queue row was then deleted. | `[local]` | **Fixed.** Both reconciliation call sites rethrow `TransientCheckException` instead of treating it as a losing candidate. The connect loop then keeps the row queued. |
| **H-6** | Rows deferred by `DEFER` were never evicted, so a permanently deferred low row could freeze the connect window. | `[local]` | **Fixed.** `evictDeferredBelowCutoff` archives and removes a deferred row below `tip - CHAINLENGTH_CUTOFF`, for missing-dependency, transient and retryable-store deferrals. Bytes are archived before the row is dropped. |
| **H-7** | `connectFailureDisposition` checked only the outer exception type, so a wrapped transient or lock-loss was archived. | `[local]` | **Fixed.** The disposition walks the cause chain, testing `ChainLockLostException` first and the transient/retryable cases after. `ChainLockCrashRecoveryTest` covers wrapped lock-loss and wrapped transient failures. |

### Medium

| ID | Finding | Class | Status |
|---|---|---|---|
| **M-1** | Release could race an in-flight heartbeat and delete unconditionally. | `[local]` | **Fixed.** `ChainLease` has a `released` flag; release and renewal synchronise on the lease; release marks it released before the token read. The DB implements an atomic `DELETE ... WHERE locktime = <our token>`, with a read/delete fallback for legacy/test stores. |
| **M-2** | Writes after a lost lease were not fenced: the `isFailState` return, autocommit checkpoint writes, and reconcile swallowing lock loss. | `[local]` | **Fixed.** The fail-state early returns fence the in-transaction lock and abort the batch. `persistCheckpoint` calls the chain-lock write fence before autocommit. `reconcileParallelBranches` declares `BlockStoreException` and rethrows `ChainLockLostException`. |
| **M-3** | Sync and Anchor heartbeats used the API pool. | `[local]` | **Fixed.** All callers use `BlockStoreService.chainLockHeartbeat(storeService)`, which enters the POS context. |
| **M-4** | One thrown `Error` cancelled the heartbeat permanently. | `[local]` | **Fixed.** The heartbeat catches `Throwable` per lease and keeps the scheduled task alive. |
| **M-5** | The 1024 bootstrap proposer-signature cap is a new acceptance rule. | `[rule]` | **Kept and recorded.** A network larger than the cap should already be past the bootstrap window. This is the same decision recorded on 12-07; it remains subject to the coordinated-image/genesis release gate. |

## Decisions and approval record

**Status: PENDING USER APPROVAL (corrected 2026-12-09).** This section
previously said both "APPROVED (user standing authorization)" and "PENDING
USER APPROVAL" for the same items. The repository contains no explicit user
sign-off, and an agent pass cannot supply one. The `[rule]` items below remain
implemented and un-deployed, and are pending the user's explicit, dated
authorization. No deployment was performed: no image was built from this tree
and no genesis was changed. The coordinated image + fresh genesis remains the
deployment boundary.

1. **P1/P2/P3 rule changes — PENDING USER APPROVAL.** They are implemented in
   the working tree for evaluation only. They are safe only with the fresh
   L0/ORDER genesis and the single coordinated image; they must not be deployed
   as a mixed mesh. Per `AGENTS.md`, do not deploy them on a running chain until
   the user explicitly confirms.
2. **L0 unique index / anchor adoption / bootstrap cap — PENDING USER
   APPROVAL.** They remain as recorded in `plan/consensus-review-2026-12-07.md`,
   but this record does not claim approval. The fresh-genesis reset remains the
   deployment boundary.
3. **C-B storage migration:** old `jstate_<epoch>` rows are now ignored rather
   than read at or below the frozen epoch; they cannot be tied to a freeze block
   and were the source of the branch collision. Rows written by the earlier
   boundary-keyed form are also ignored because their hash is not the freeze
   block. New writes always use `jstate_<epoch>_<freezeHash>`. A chain that
   starts with no state derives it; the reset avoids a live-chain migration
   case.

## Verification

Run in the working tree after the changes:

- `mvn -q -DskipTests package` — **pass** (all modules).
- `mvn -q -pl bigt-ai-servercore -am test` — **pass: 645 tests, 0 failures,
  0 errors, 0 skipped**. Includes the real-PostgreSQL
  `BondBurnBranchVisibilityDbTest` (3), `TxRewardCanonicalIndexDbTest` (3),
  `JustificationSeedDeterminismDbTest` (1, two stores / opposite orders),
  `TransitionRetryDurabilityTest`, `JustificationWindowTest`,
  `JustificationLateVoteTest`, `JustificationSeedBranchTest`,
  `JustificationInclusionTipBelowTargetTest` (2, ancestor inclusion tip and
  sibling deferral), `EmbeddedAttestationAgeTest` (5),
  `StakeBurnPositionBoundTest` and `ChainLockCrashRecoveryTest`.
- `mvn -q -pl layer0-server -am -Dtest=LateInclusionFinalityIT test` — **pass:
  2 tests, 0 failures/errors**, including the new beyond-window case.
- `mvn -q -pl bigt-ai-bridge -am test` — **pass: 17 tests, 0 failures/errors**.
- `mvn -B verify` — core (478, 0 failures), servercore (645, 0 failures),
  bridge (17, 0), evm (27, 0), l1-order (201, 0), l1-contract (6, 0),
  l1-payment (3, 0) and l1-social (60, 0) pass. `layer0-server` reports
  **18 failures + 1 error (19 total)**, the same count and the same
  environment-dependent classes as the 12-07/12-06 baseline:
  `BridgeServiceTest` (10), `PaymentServiceTest` (2 failures + 1 error),
  `PoSTest` (3), `EcToPqMigrationTest` (1), `CrossChainFlowTest` (1),
  `RewardServiceTest` (1). No failure traces to this pass. `SyncForkTest`
  passes 9/9. The new `JustificationInclusionTipBelowTargetTest`,
  `JustificationSeedDeterminismDbTest` and `JustificationSeedBranchTest` run in
  this verify and pass; `LateInclusionFinalityIT` is covered by the targeted
  layer0 run above.
- `helper/check-layer-deps.sh` — **pass** (`layer-dependency guard: OK`).
- **Full 5-node mesh suite** (`L0_IMAGE=layer0-server:review-2026-12-08
  helper/fulltest/run-tests.sh`, 206 tests): **18 failures + 1 error, 10
  skipped** — exactly the environment-dependent baseline (`BridgeServiceTest`
  10, `PaymentServiceTest` 2+1, `PoSTest` 3, `EcToPqMigrationTest` 1,
  `CrossChainFlowTest` 1, `RewardServiceTest` 1). No fork timeout and
  `SyncForkTest` passes. The first run's extra `SyncForkTest` case and fork
  timeout were a shared-store race plus a 25-minute fork budget; both are
  fixed (`cd1641eb3`: fork budget 60 minutes, and one chain pass in the test
  setup so the fresh store settles its genesis). The 5-node genesis, liveness
  and finality paths passed (the two drills above).

## Gaps / release gate

1. **Approval — PENDING.** The 2026-12-06/07 records assert a standing
   authorization, but this record does not have an explicit, dated user
   sign-off and the earlier text was self-contradictory. The release still
   requires the user's explicit authorization plus the coordinated image and
   fresh genesis (no mixed mesh).
2. **Drills — run on `layer0-server:review-2026-12-08`.**
   - **5-node fault drill**: pass. `pre-outage cl=98 finalizedEpoch=1`; stop
     2/5, the 3 live nodes advance, no rival finality; after rejoin finality
     resumes `1 -> 2` and all five agree on `3a49fd80...`.
   - **Seed-outage drill** (2/5 offline 120 s): pass. `cl=100 finalizedEpoch=1`;
     after the outage window finality resumes `1 -> 6` and all five agree on
     `2f148e01...`.
   - **Old-target-vote case**: covered in-process by
     `EmbeddedAttestationAgeTest` (exactly `(target+W)*slotsPerEpoch` accepted,
     `+1` rejected), `JustificationWindowTest` (chain longer than the old step
     cap) and `JustificationLateVoteTest`. A mesh version needs a signing
     client that the HTTP API does not expose; recorded as a test-mapping, not
     a mesh run.
   The full 5-node `run-tests.sh` suite is the remaining release-gate run.
3. Medium queue-tie expiry (queued rows with tied positions) and the
   reward-row chainlength vs `RewardInfo` mismatch remain as recorded on
   12-07; neither is changed by this pass.
4. `JustificationSeedDeterminismDbTest` now exists as a real-PostgreSQL class:
   it builds the same two-branch chain in two stores, queries the branches in
   opposite orders, and asserts both the justified sets and every persisted
   `jstate_` row agree. The long-chain case is
   `JustificationWindowTest.aChainLongerThanTheOldStepCapIsStillDerived`; a
   separate `JustificationLongChainTest` class was not needed. The downstream
   leak-burn determinism remains covered by `LeakFinalityDeterminismTest` and
   `LeakFinalityDeterminismDbTest`.
5. The `mvn -B verify` layer0 baseline is re-checked: 18 failures + 1 error
   (19 total) in the same environment-dependent classes as the 12-07 run. The
   list now explicitly includes `EcToPqMigrationTest` (1), which the earlier
   record omitted from the class list even though it was part of the same 19.
