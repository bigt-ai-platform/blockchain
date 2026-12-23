# Review: consensus-state-snapshot-history-compaction.md

Date: 2026-12-23. Reviewed against `3dfe81826`. Method: code reading only, no
tests or measurements were run. The plan itself was not edited.

**Verdict: right direction (A before B, ORDER before L0), not ready to
implement.** Four blockers need a design answer. Several "missing" items already
exist in some form, and one existing limit is more urgent than the plan.

## Blockers

### B1. The state at checkpoint C does not exist in the store
§4.1 has validators compute `stateRoot` at a finalized checkpoint, but the
store only holds state at the confirmed tip. `outputs` has current
`spent`/`confirmed` flags, not versions, and the tip is always ahead of C.

`BlockStoreService.cleanUpDo` also deletes spent outputs and `spend_index` rows
more than 500 reward blocks below the **tip**, with no check against finality.
If finality stalls longer than that, the state at C cannot be rebuilt by undoing
blocks. The plan does not mention this pruning.

Fix: choose the mechanism in Phase 0. Preferred: an authenticated structure
updated incrementally in the confirm/unconfirm paths and versioned per beacon.
Bound `prunedHistoryUTXO` by the finalized checkpoint as well.

### B2. The rule for a wrong root contradicts itself
- §4.1 and §14: a wrong root defers.
- Phase 2: a wrong root rejects.
- Phase 0 item 7: undecided.

A wrong root that defers is retried forever. Fix: root computed and different =
Invalid. Local state missing or unreadable = defer.

### B3. The quorum certificate is circular for a new node
§5.1 step 2 verifies the QC, but the validator set that signed it comes from the
same snapshot (`validatorSetRoot`). An attacker with old keys can supply both.
§11 and Phase 0 item 6 recognise this, but the sync procedure and the acceptance
criteria do not.

Fix: make the external trusted checkpoint a mandatory first step of §5.1, with
refusal when it is absent or stale. Add a forged-validator-set test.

### B4. Option A-local is promised but never scheduled
§2 says A-local is additive and needs no fresh genesis. But §5.2 accepts a floor
only when it matches the stored commitment (A-sync), and §9 item 2 gates Phase 3
on Phases 1 and 2. As written, nothing ships without a fresh genesis.

Fix: split Phase 3 into 3a (local floor, no wire change) and 3b (snapshot sync),
and remove the commitment requirement from 3a.

## More urgent than this plan: the 200,000 confirmed-block cap

`AncestryFold.MAX_CONFIRMED_BLOCKS = 200_000` counts confirmed references
**cumulatively from genesis**, because each checkpoint fold carries its whole
prefix. Beyond the cap `walk` throws `TransientCheckException`. From the code:

- Validating a beacon whose parent is still unconfirmed calls
  `validationLifecycle` -> `AncestryFold.walk`, so it would defer permanently.
  Confirmed parents skip this path.
- `AncestryCheckpointIndex.ensureSnapshot` uses the same walk and logs the
  failure at debug level, so new checkpoints would silently stop.
- Each `fold_` row repeats all earlier entries at roughly 140 bytes per
  confirmed block. That is near 28 MB per row at the cap, every 1024 beacons.

One beacon may reference up to 5,000 blocks, so the cap is a throughput
question, not a distant one. Next step: reproduce it with a lowered cap, then
check the live chains' confirmed counts. A compact floor (active set plus
lifecycle state, not the full confirmed list) fixes this and gives 3a its
purpose. Any change here touches L0 consensus reads and needs approval.

## Corrections to the plan's facts

| Plan | Code |
|---|---|
| §12: 32 slots per epoch | `MainNetParams` sets **8**, and the L0, ORDER and SOCIAL params extend it |
| §12: withdrawal delay is 256 epochs | Derived from 8192 slots, so **1024 epochs** at 8 slots. At 12 s that is about 27 h (the `StakeService` Javadoc says 7.6 h, also wrong) |
| §12: prune keep window | Evaluates to 4096 + 80 + 512 = **4688** on these chains |
| §1: `DROP DATABASE` is the only way to stop growth | `fullpruned` and `prunedHistoryUTXO` exist, as §3 partly says |
| §3 item 4: no snapshot floor for ancestry readers | Partly stale. `BranchFacts` and `AncestryCheckpointIndex` already let the fold run without bodies. Missing: a compact, authenticated floor |
| §5.2: seed the fold and the readers follow | The fold-first active-set reader is switched off. Confirmed anchors read `stake_deposits` plus the confirmation ledgers, so a snapshot must carry those too |
| §15: "decisions in §10" | They are in §8 Phase 0 |

The 27 h window matters: almost any practical snapshot is older than unbonding,
so the external anchor in B3 is the normal case, not an edge case.

## Gaps

1. **Cheaper wire shape.** Let the epoch-boundary beacon commit the root of the
   latest checkpoint finalized *on its own ancestry*. Existing attestations
   already sign beacon hashes, so finalizing that beacon certifies the root. No
   new vote type is needed. The QC must still ship the individual ML-DSA
   signatures, so budget its size.
2. **Node-local columns.** The codec must exclude fields such as
   `spendpending` and `spendpendingtime`. List included columns per table.
3. **Pruning coverage.** `pruneBlockBytes` blanks only TRANSFER and BEACON
   bodies. Order, token and contract bodies stay, so ORDER may shrink little.
4. **P2P floor is static.** `p2p.prunedBelow` is an env value defaulting to 0,
   unrelated to the real prune floor. A `fullpruned` node therefore advertises
   full history over P2P, while the HTTP path reports the real floor. This is an
   existing bug, fixable independently.
5. **Startup cost.** `ConsensusHistoryPreflight` re-parses every stored body on
   each start. Include it in the motivation and the measurements.
6. **No baseline.** There are no table or topic sizes, so the benefit cannot be
   judged. Kafka has infinite retention and may dominate.

## Recommended order

1. Reproduce and resolve the 200,000 cap.
2. Measure table and Kafka sizes, and what `fullpruned` saves today.
3. Fix the P2P floor and bound spent-output pruning by finality.
4. Phase 3a: compact local floor, no wire change.
5. Resolve B1 to B3, then specify the root and snapshot sync for ORDER.
6. Drop Option B from this document until a need beyond history size appears.

Housekeeping: `helper/prod/order-reset-snapshots/` and
`helper/prod/reset-snapshots/` are untracked but not ignored, and their
`local-test.env` files contain a `local_api_key` entry. Add both to `.gitignore`.
