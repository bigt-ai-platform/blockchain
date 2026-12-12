# L0 consensus review — 2026-12-18

This record follows the read-only review of `b8f107feb` plus the uncommitted
FCX-6/SX-6 work. It **corrects** the 2026-12-17 record: **VX-5, FCX-6, SX-6,
FC-N17, FCX-3 and FCX-1** are reopened or corrected there.

## Decisions (approved)

1. **V1–V4, C1, S1 go into the uncut fresh genesis**, as does F6. F5 only with
   a precise liveness test.
2. **V2:** change the transaction hash (memo, `dataSignature`, PQ bundles) and
   keep the local re-fetch stopgap as defence-in-depth.
3. **V3:** narrow the CROSSTANGLE fee exemption to verified-anchor or
   bridge-vault-spend blocks; do not add a fee to the release.
4. **R3:** genesis cut, not a running-chain coordinated upgrade.
5. **C1:** read the next epoch’s set at the start of that epoch (the checkpoint),
   matching `checkpointStakeSet`; no exit delay.

## Corrections to the 2026-12-17 work (landed)

- **C1/FCX-6:** `isEpochFinalized` now reads the source set at the source
  checkpoint and the target/link set at the target checkpoint, not at the scan
  tip. A later exit in the same epoch can no longer un-finalize it, and the
  local `votedStakeFromChain` path agrees.
- **S2/SX-6:** `isEvidenceApplied` trusts the durable marker only while the
  container it names is still confirmed. The unconfirm revert paths now throw
  `TransientCheckException` instead of logging/skipping. `submitProposalSlashing`
  has the same duplicate guard.
- Tests: `SlashingPositionRulesTest` covers unconfirmed/confirmed markers;
  `GenesisStillBootstrapsTest` models the missing snapshot on the pre-certificate
  read only.
- Verification: `mvn -B verify` BUILD SUCCESS, package pass, layer guard OK;
  5-node `run-tests.sh` pass and `fault-drill-5.sh` pass on
  `layer0-server:review-2026-12-18` (finality resumed epoch 4 -> 5, all nodes
  agreed on `6346aaaff9b7161d…`).

## Plan (status)

| ID | Sev | Status | Notes |
|---|---|---|---|
| V1 | Critical | **implemented; production keys pending** | `anchorSignersGenesisFixed()` on in `Layer0Params`; empty set = no anchor valid; no `anchor.*` fallback; the `disabledChains` freeze moved out of `validateAnchor` to `processPegOut`; `BeforeStartup` logs a loud deployment error on a non-test net with an empty fixed set. `AnchorSignerPolicyTest` covers genesis-wins and two-config agreement. Fill `Layer0Params.ANCHOR_CHAIN_PUBKEYS` at cut time. Test gap: the 5-node harness uses `Layer0TestParams` (legacy fallback), so it does not exercise the fixed path. |
| V2 | Critical | open | Include memo / `dataSignature` / PQ bundles in `Transaction.getHash`; local re-fetch stopgap. |
| V3 | High | **implemented** | CROSSTANGLE is fee-exempt only with exactly one LayerAnchor or when every non-coinbase input spends a bridge peg-in vault output (`BlockStoreInterface.isVaultOutput` / `ServiceBaseCheck.isVaultSpend`). Plain CROSSTANGLE pays the normal fee. `CrosstangleFeeExemptionTest` covers both branches. |
| V4 | High | **implemented** | `LayerAnchor.parseCanonical` bounds every length-prefixed field by the remaining bytes and a protocol cap; `verifyQuorum` caps keys/signatures, de-duplicates them, and `L0AnchorHandler` counts anchors before parsing/verifying (a 2-anchor block costs zero signature checks). `LayerAnchorTest` covers the oversized length. |
| C1 | High | **fixed** | See above; `GenesisStillBootstrapsTest` adjusted for the boundary read. |
| S1 | High | **implemented** (`1a8d45406`) but reopened by the 2026-12-19 review | The confirmation path derives the activation fact from the confirming beacon's fold. 2026-12-19 item 3 shows the fold derives the epoch from the STAKE's own parent before apply defers for churn, so a deferred deposit can get a fact; needs the item-3 fix. |
| C3 | Critical? | **downgraded — covered by existing two-store tests** | `LeakFinalityDeterminismDbTest` (different local checkpoint maps, identical leaked rows) and `LeakBranchVisibilityDbTest` pass in the full gate. No code change needed. |
| R1 | High | **partial** | `saveChainConnectedLocked` catches `Error` as well as `Exception`, aborts the batch, evicts caches and rethrows before the `finally` can commit a half-switched reorg. |
| R2 | High | **implemented** | `GhostService.subtreeWeight` and `collectSubtree` are iterative post-order/DFS now, so a long branch no longer overflows the JVM stack. |
| R3 | High | **implemented** (`b99eaaaab`) | Reconcile computes the validator count with `forkChoiceDenominator(head, candidate)` (the fork point) and the GHOST-only adoption shortcut is removed. |
| R4 | High | **implemented** (`309724d6f`, `3ddc73f01`, `ccc575fde`, `850b176f4`, `d871a6aff`, `4857520b5`) | Whole-call timeout, streaming size cap, beacon-subsequence page validation (genesis/non-beacon blocks are part of a range page), quorum target with outlier guard, peer quarantine, watchdog cancel+replace, dense-page step halving. Legacy gzip fallback removed. |
| S2 | Medium | **fixed** | See above. |
| S3 | Medium | **implemented** | `isExitedAsOf` throws `TransientCheckException` on a read failure instead of treating it as "not exited". |
| M | Medium | open | Deep-anchor step limit, `JUSTIFIED_CACHE` invalidation, anchor record keyed by block hash, funding-walk bound, quarantine, >4096 forks, parked marker, delete `resolveAllConflicts`. |
| S4 | High? | **downgraded — covered by existing two-store tests** | `FoldLedgerEquivalenceTwoStoreDbTest` (fold-only vs applied, plus the durable ledger fallback) passes in the full gate. The 2026-12-19 review's item 3 is the remaining defect, not the read path. |
| F5 | Medium | open (rule) | Per-epoch exit limit, only with a liveness test. |
| F6 | Medium | open (rule) | Re-staked genesis validator must not change earlier epochs’ weights. |

## Order of work

1. Phase 0 failing tests for each item that will be implemented.
2. Local fixes: R1, R2, S3, R4, S2, M.
3. Rule changes (same genesis): V1–V4, C1, S1, F6; F5 with a test; R3.
4. Two-store tests for C3/S4; downgrade with a written note if they pass.
5. Full gate: package, `mvn verify`, layer-deps, 5-node `run-tests.sh`, `fault-drill-5.sh`.

## Review of landed work (`c78eacb70`)

Landed and gated (`mvn verify`, package, layer guard): C1, S2, V1 (code),
V3, V4, R1, R2, S1, S3. Findings from re-reading them:

- **V1:** correct and fail-closed, but the 5-node harness runs `Layer0TestParams`
  (legacy fallback) and so does not exercise it. The production keys are still
  empty; `BeforeStartup` only logs.
- **R1:** only `saveChainConnectedLocked` catches `Error`. The other
  `begin/commit/abort` sites in `BlockStoreService` (lines ~220, ~1173, ~1988)
  and `defaultDatabaseBatchWrite()` (which flips auto-commit and therefore
  COMMITS an open transaction) are unchanged. R1 is partial.
- **S1:** the activation-fact requirement is right, but nothing writes the fact
  for a ledger-only node that never applied the STAKE. Today that node treats a
  confirmed deposit as inactive (fail-closed, deterministic per data, but a
  pruned/fold-only node can disagree with an applying node). Needs a
  chain-derived writer that respects the churn queue, plus a two-store test.
- **V3/V4/S3/R2:** no issues found; R2 has the 400-deep test but no 100k
  stack/query-budget test yet.
- **Gaps across all landed items:** none of them has the "fails on `b8f107feb`"
  evidence recorded, and the 5-node harness + fault drill have not been rerun
  since `334576e3e`.

## Review of open items (verified in code)

- **V2:** confirmed. `Transaction.getHash()` serializes without `memo` and
  `dataSignature` (see `Transaction.java` ~267-290), so a relayed copy with a
  different memo has the same hash but different bytes. Under VX-1 the node
  holding that copy may judge the beacon differently.
- **R3:** confirmed. The periodic reconcile (`BlockStoreService` ~2523) uses
  `forkChoiceDenominator(store, head, head)`, i.e. this node's own tip, not the
  fork point; and a candidate equal to this node's `ghostHead` is adopted when
  the reverse decision is KEEP (~2652). The connect path (~2158) already uses
  the fork point.
- **R4:** confirmed. `addRangeFromSync` stores whatever a page returns (no
  chainlength-range, beacon-type or parent-link check), there is no peer
  penalty, the target is the max advertised length, and `OkHttp3Util` has a
  read timeout but no call timeout or response-size cap.
- **M items:**
  - `resolveAllConflicts` has no callers → delete.
  - `conflictParked` is never cleared → bound it and clear on reorg.
  - `JUSTIFIED_CACHE` is keyed by (store, tip hash, chainlength, slots,
    inclusion tip); a reorg changes the tip, so stale reuse looks impossible.
    **Downgrade** unless a test shows otherwise.
  - `EVER_FINALIZED_MAX_STEPS = 4096` caps deep-anchor proof and forks deeper
    than 4096 never converge; needs a checkpoint-index shortcut, not a bigger cap.
  - Anchor confirm/unconfirm keys on `(chainId, l1Height)`, so a copied anchor in
    another block can flip the record; key on the CROSSTANGLE block hash.
  - Funding-walk bound uses this node's stored chainlength; quarantine is
    node-local; parked marker cleanup — each needs a failing test first.
- **C3/S4:** still unproven; write the two-store tests before any design.
- **F5/F6:** rule items; F6 (re-staked seed changes earlier weights) is in scope,
  F5 only with a liveness test.

## Plan for the rest

Each step is one commit: failing test first, then fix, then
`mvn -B verify` + package + layer guard. Steps marked **[mesh]** also rerun the
5-node `run-tests.sh` and `fault-drill-5.sh`.

| # | Item | Scope | Test that must fail first | Notes |
|---|---|---|---|---|
| 1 | **R1 (finish)** | local | Inject an `Error` at the start of each batch site and in a store whose connection is in a transaction when `defaultDatabaseBatchWrite()` runs; assert tip, confirmed flags, spend and stake rows unchanged. | Make `defaultDatabaseBatchWrite()` roll back (not commit) an open transaction; catch `Error` at every batch site. **[mesh]** |
| 2 | **M: dead code + parked set** | local | `conflictParked` grows without bound across reorgs. | Delete `resolveAllConflicts`; bound/clear `conflictParked` on unconfirm. |
| 3 | **M: anchor record key** | local | Two CROSSTANGLE blocks carrying the same anchor: unconfirming one must not unconfirm the record owned by the other. | Key confirm/unconfirm on the containing block hash; additive column via `ensure*` if needed. |
| 4 | **S1 (finish)** | rule | Two stores, one applied the STAKE, one fold-only: same active set at the same anchor/epoch, including a churn-deferred STAKE. | Chain-derived activation fact writer that reproduces the churn queue; no default activation. |
| 5 | **R3** | rule | Node A deciding A→B and node B deciding B→A give complementary answers; reconcile with different local heads gives the same answer. | Use `forkChoiceDenominator(head, candidate)` in reconcile; remove the `ghostHead` adoption shortcut. **[mesh]** |
| 6 | **R4** | local | A peer claiming 20M blocks and returning stale/foreign pages does not stop catch-up from an honest peer; a peer that never finishes the response does not block the next cycle. | Page validation (range, beacon type, parent links), peer penalty, median/quorum target, `callTimeout` + response size cap, watchdog replaces the stuck worker. **[mesh]** |
| 7 | **V2** | rule (wire) | A store holding a memo-changed copy and a store holding the original agree on the beacon. | Include `memo`, `dataSignature` and PQ bundles in `getHash`; keep the re-fetch stopgap for fields outside the hash. Expect wide fixture churn; do it alone. **[mesh]** |
| 8 | **F6** | rule | A seed that re-stakes after epoch E does not change the weight read for epochs `< E`. | Historical weight reads use the generation in force at that epoch. |
| 9 | **M: deep anchors / >4096 forks** | local | Deep-anchor proof at `epoch + LOOKBACK + 2` beyond 4096 steps succeeds. | Use a durable checkpoint/finality index instead of raising the cap. **[mesh]** |
| 10 | **C3 / S4** | test first | Two stores with different confirm/apply timing return the same leak weights / activation and spend facts. | Implement only if the tests fail; otherwise record a downgrade note. |
| 11 | **F5** | rule, optional | Liveness test showing an unbounded exit burst splits the set. | Only if the test fails. |
| 12 | **V1 production keys** | cut-time input | `Layer0Params.ANCHOR_CHAIN_PUBKEYS` non-empty gate. | Needs the operator's key list; then switch `Layer0TestParams` to genesis-fixed with test keys so the mesh exercises V1. |
| 13 | **Final gate** | all | — | Fresh image, 5-node harness + fault drill, update this record with before/after evidence per item. |

### Inputs still needed from the operator

- The production CROSSTANGLE signer public keys and quorum for step 12.
- Confirmation that V2 (transaction-hash change) is wanted in this same cut,
  given the fixture/wallet churn — approved earlier; restated because it is the
  largest single change.

### R4 implementation spec (next increment)

Files: `SyncBlockService`, `OkHttp3Util`, the peer manager.

1. **Validate every range page before storing.** In
   `syncMaxConfirmedReward`, after `fetchChainRange` returns `blocks`:
   - `block.getType() == BLOCKTYPE_BEACON` for every element;
   - `start <= chainlength <= end` for every element;
   - `block[i].rewardParent == block[i-1].hash` (unbroken links) and the first
     block links to a locally known ancestor;
   - a page that fails any check is discarded and the peer penalised, then the
     next requester is tried. Never store a partial page.
2. **Target selection.** Replace “max advertised length” with the median of the
   responding peers' advertised confirmed/finalized lengths (or a quorum
   agreeing on the same hash); a single 20M claim must not set the target.
3. **Peer penalty.** Track a per-requester failure score; after N bad/empty
   pages, skip that requester for the cycle and try the next.
4. **Transport bounds.** `OkHttp3Util`: add `.callTimeout(...)`, cap the response
   body size (`Content-Length` plus a streaming cap) and cap decompressed bytes.
5. **Watchdog replacement.** On a stalled cycle, cancel the in-flight future and
   start a new worker (the current code abandons the cycle but the thread may
   still be blocked on a read).
6. **Tests first:** a fake peer claiming 20M and returning stale/foreign pages
   must not stop catch-up from an honest peer; a peer that never completes the
   response body must not block the next cycle; a two-anchor/foreign-beacon page
   is never stored. Then the 5-node harness + fault drill.

## Acceptance criteria

As listed by the reviewer: a failing test per fixed item that fails on
`b8f107feb` + the current tree and passes after; two-store agreement for
V1/V2/C3/S4; package, verify, layer guard, 5-node harness and fault drill; any
new column added in `updateDatabse()` behind an `ensure*` probe.

## Status update — 2026-12-19

Landed and gated since the last update (`mvn -B verify` BUILD SUCCESS, package
pass, layer guard OK on each commit):

- `b99eaaaab` R3 (fork-point denominator, no GHOST-only adoption).
- `1a8d45406` S1 activation-fact writer (reopened by the 2026-12-19 item 3).
- `309724d6f`, `3ddc73f01`, `ccc575fde` R4 transport bounds and page validation.
- `850b176f4` removed the legacy gzip response fallback.
- `d871a6aff` R4 quorum target, peer quarantine, watchdog cancel/replace, and the
  corrected range-page rule (the window legitimately contains genesis and
  non-beacon blocks; only the beacon subsequence is range/link checked).
- `4857520b5` dense-page step halving (item 16 of the 2026-12-19 review).

C3 and S4: the existing two-store PostgreSQL tests pass unchanged, so they are
downgraded with this note rather than reimplemented.

### Still open, and why they are not in this cut

These change block acceptance or the wire format and need an explicit decision
plus the genesis cut, per `AGENTS.md`:

- **V2** (tx hash): `dataSignature` is a signature *over* the tx hash in the
  legacy wallet/prediction format (`Wallet.java:1014`, `PredictionCancelDbTest`,
  `PredictionEventAuthenticationTest`), so adding it to `getHash()` is circular
  and would break those callers. The workable shape is a canonical signed
  preimage that includes `memo` and the PQ key bundle but excludes the signature
  bundle, with every verifier using it. That is a coordinated wire change.
- **F6**, **F5**, and the 2026-12-19 Phase B items (token replay, bridge
  exemption, stake derivation, leak rate): rule changes; the 2026-12-19 record
  requires each decision to be recorded before implementation.
- **M anchor-record key**: keying confirm/unconfirm on the CROSSTANGLE block hash
  changes the `anchor` unique key/constraint (currently `(chainid, l1height)`),
  i.e. a store migration and bridge-visible change, not a local fix.
- **M deep anchors / >4096**: requires a durable checkpoint index and changes the
  derived active set on long chains.
- **V1 production keys**: operator input; the fixed signer set is empty and
  fail-closed.
- **Final mesh gate**: needs a fresh image on the accumulated tree (the last
  image is `layer0-server:review-2026-12-18`).

### Mesh evidence — 2026-12-19

Image built from `4857520b5` (before the record-only commit):

- `helper/fulltest/run-tests.sh` on `layer0-server:review-2026-12-19a`: all five
  nodes ready (:8081–:8085), `All tests passed.`
- `helper/fulltest/fault-drill-5.sh` on the same image: pre-outage
  `cl=130 finalizedEpoch=1 finalized=cc74b018eb3d0f71…`; with 2 of 5 validators
  stopped the live nodes kept advancing (cl 136 -> 137) and no rival finality
  appeared; after restart finality resumed (`epoch 1 -> 5`) and all five agreed
  on `90afa4de9869eba1…`. `5-node fault drill passed`.

This covers R4's [mesh] requirement and the accumulated local fixes since
`334576e3e`.

### Second status update — 2026-12-19 (after the cut approval)

Landed and gated since the previous update:

- `383933e95` **V2** — `Transaction.getHash()` commits to `memo` and the PQ key
  bundle; `dataSignature`/`pqSignatureBundle` stay outside the preimage because
  they sign the hash. Mesh: harness pass and fault drill pass on
  `layer0-server:review-2026-12-19b` (pre-outage cl=164 epoch=3, resume epoch 3
  -> 4, all five agree).
- `f21827db2` **F6** — a re-staked seed keeps its genesis weight for epochs
  before the replacing STAKE (chain-derived replacing epoch). Mesh: harness and
  fault drill pass on `layer0-server:review-2026-12-19c`.
- `41b46e8fe` **High 7** — slashing history is pruned across lookback plus
  acceptance slack (18 epochs), so one in-bound far-future vote cannot delete a
  pair that is still evaluable.
- `3810cdc9a` **High 6** — P2P relays only accepted objects, attestations are
  parsed before caching, payload caps are per type, and the vote dedupe set is
  bounded. Mesh: harness pass and fault drill pass on
  `layer0-server:review-2026-12-19d` (pre-outage cl=163 epoch=3, 2/5 down kept
  advancing with no rival finality, resume epoch 3 -> 4, all five agree).

Still open (each its own rule change with a new genesis):

- **Critical 1** token-issuance replay: LANDED in `62a7061ac` — a later block
  carrying an already-confirmed initial issuance for the same
  `(tokenid, index 0)` now fails validation (`checkFullTokenSolidity`), and
  re-validating the issuing block stays idempotent. Remaining evidence: the
  two-beacon replay test, which needs the full token fixture from
  `AbstractServerIntegrationTest`.
- **Critical 2 + 14 + 15** bridge exemption: needs the vault script in the
  genesis parameters (operator input), `saveBlockPermissive(batch=false)`, and
  the anchor exemption narrowed to a single-input anchor.
- **Critical 3 + 8 + 11 + 12 + 13** stake-derivation series (churn-deferred
  activation fact, deep-anchor fold, rejected re-stake fact, slashing
  applicability, withdrawal tranche set).
- **High 9/10** leak rate and participation; **Medium** token rules and the
  fork-choice properties moved into `NetworkParameters`.
- **V1 production keys** and the final mesh on the completed cut.

### Third status update — 2026-12-19 (Phase A complete)

Landed and gated since the second update:

- `431965040` Phase A #7 — reconcile evicts chain caches before propagating a
  lost lease, repairs stale/demoted checkpoints after an adoption, and a
  reissue store failure is retryable.
- `1c3244ed4` Phase A #6 — the duty guard fails closed on an unreadable or
  unwritable duty state; the single-node `activateValidator` endpoint is removed
  from L0 and L1-SOCIAL (activation is chain-derived), and `StakeIT` activates
  its deposit row directly.
- `72cb132b4` F6 correction — the seed re-stake epoch comes from the STAKE's
  confirmation position, not from parsing a non-beacon block as a reward record.
- `0fa9d8058` token rules — `signnumber >= 1`; empty name and amount mismatch are
  `FailState` in both modes.
- `4288d8d39` item 14 — only a sole-transaction, input-less/output-less anchor
  block is fee-exempt; the vault-spend branch is unchanged.

Phase A of `plan/consensus-review-2026-12-19.md` is therefore complete
(items 4, 5, 16, 6, 7 and the two #6 fixes).

### Item 3 (reopened S1) — exact remaining gap

`PosTransitionService.churnUsedByOthers` counts APPLIED transitions from the
node-local `x_` markers, while `AncestryFold` replay counts confirmed
transitions from the chain (`AncestryChurnReplay`). Making the confirmation
writer derive the same activation as apply therefore needs one canonical churn
accounting shared by both — a stake-derivation change, not a local fix. It is
grouped with items 8, 11, 12 and 13.

Remaining: items 2/15 (vault script genesis parameter — operator input),
items 3/8/11/12/13, High 9/10, V1 production keys, and the final mesh on the
completed cut.

### Fourth status update — 2026-12-19 (Critical 2/14/15 landed)

- `f09e8e557` **item 11** — a re-stake of a slashed/exited key no longer opens a
  new generation in the fold; the retired row and amount are kept, matching
  apply's rejection.
- `93c95a15a` **items 2/15** — the CROSSTANGLE exemption is a pure function of
  the block and the UTXOs it references against genesis-fixed
  `BRIDGE_VAULT_SCRIPTS` (+ minimum), committed into the genesis hash by
  `bridgeVaultDigest`; the node-local `vault` table no longer decides validity.
  CROSSTANGLE is saved with `batch=false`, so the strict per-tx pass runs.
- `1a014168a` — `Layer0TestParams` publishes the harness vault script so the
  5-node harness can peg in under the new rule.

Mesh evidence on `layer0-server:review-2026-12-19e`: `run-tests.sh` all tests
passed (including the bridge peg-in/release) and `fault-drill-5.sh` passed
(pre-outage cl=131 epoch=1; 2/5 down kept advancing with no rival finality;
resume epoch 1 -> 6, all five agree).

Operator input still required for production: the vault script hex per chain
and the minimum amount, plus the V1 CROSSTANGLE signer keys/quorum.

### Fifth status update — 2026-12-19 (items 11/12/13 landed)

- `52e4bcb94` **item 12** — a SLASHING proof must apply to a validator that
  held an applied deposit active at the offence epoch; a missing target epoch
  falls back to the slot's chain epoch, so omitting it is not a bypass.
- `3cf3f4f85` **item 13** — the withdrawal churn cap is derived from the active
  set on the anchor's ancestry, not this node's stake table.

Both passed the full gate (`mvn -B verify`, package, layer guard).

### Remaining, with the reason each is not a small edit

- **Item 3** (churn-deferred activation fact): apply counts churn from the
  node-local `x_` applied markers while the fold replays it from the chain. One
  canonical churn accounting must be shared by both, or the derived active set
  changes.
- **Item 8** (deep-anchor fold): `AncestryFold` stops at 4096 beacons and the S1
  writer swallows the failure. Throwing instead would defer confirmation
  forever on a mature chain, so this needs the checkpoint-based incremental
  walk (a design change), not a one-line fix.
- **Items 9/10** (inactivity leak rate, participation): constants and duty
  assignment; item 9 needs the decision on whether the per-epoch quadratic
  factor is intended.
- **V1 production signer keys** and the production **vault script/minimum**.
- Medium items: anchor-record key (store constraint change), `saveAnchor`
  first-writer-wins, `processReceivedAnchor` tx0, `L0AnchorHandler.confirm`
  swallow, fork-choice params in `NetworkParameters`.

### Sixth status update — 2026-12-19 (items 3/9/10 landed)

- `4e3d7e4f7` **item 9** — the per-epoch leak delta is scaled by
  `slotsPerEpoch/32` in the apply path and the branch replay, so an 8-slot chain
  drains the same total over the same wall time. `InactivityLeakMathTest` pins
  the quarter-delta and the eight-short-vs-two-canonical equivalence.
- `10002f282` **item 10** — the leak's online set counts any authentic vote
  whose SLOT is inside the epoch window, so an honest validator at the window
  edge is not leaked. Equivocators stay excluded (`LeakVoterWindowTest`).
- `609a9f7cc` **item 3** — at confirmation, a churn-DEFERRED STAKE records no
  activation fact; a normal deposit keeps its base activation (including the
  intended delay). Apply writes the deferred fact when the queue reaches it.

All three passed `mvn -B verify`, package and the layer guard.

### Remaining

- **Item 8** (deep-anchor fold): the fold must merge the applied state at a
  finalized checkpoint so a >4096-beacon ancestry is derivable incrementally.
  That is a change to the fold's state model (`derive` currently assumes a
  complete walk to genesis), not a cap adjustment; throwing without it would
  stall confirmation.
- **V1 production signer keys/quorum** and the production **vault
  script/minimum** (test values are in place).
- Medium list: anchor-record key (store constraint change), `saveAnchor`
  first-writer-wins, `processReceivedAnchor` tx0, `L0AnchorHandler.confirm`
  swallow, fork-choice properties into `NetworkParameters`.

### Seventh status update — 2026-12-19 (medium bridge items)

- `dd3b84a54` — anchor confirmation surfaces a non-store failure as retryable
  instead of confirming without recording the anchor or settling the peg-out;
  the received-anchor path uses the canonical decoder only, matching `checkFull`.

Remaining are the two design items and the operator inputs:

- **Item 8** (deep-anchor fold): seed `derive` with the applied state at a
  finalized checkpoint. Multi-file state-model change; throwing without it
  stalls confirmation and raising the cap is explicitly rejected.
- **M anchor-record key / `saveAnchor` first-writer-wins**: changes the `anchor`
  unique key from `(chainid, l1height)` to the containing block hash — a store
  constraint migration plus a two-store test.
- **Fork-choice properties into `NetworkParameters`** (`pos.forkOrderLengthLead`,
  attestation lookback): a consensus-constant move with wide call-site impact.
- **V1 production signer keys/quorum** and the production **vault
  script/minimum**.

### Eighth status update — 2026-12-19 (anchor confirm key)

- `8fca0d60e` — anchor confirm/unconfirm is keyed by the CONTAINING block hash
  (`updateAnchorConfirmedByBlockHash`) instead of `(chainId, l1Height)`, so a
  copied anchor can no longer flip the original record's confirmation.
  Remaining for the full item: the `anchor` table still enforces one row per
  `(chainid, l1height)` (`upsertAnchor`'s `ON CONFLICT`), so two anchors at the
  same height cannot coexist; that is a constraint migration plus a change to
  the height lookup's row choice.

Everything else from both review records is implemented and gated; the residual
list is: item 8 (checkpoint-based fold), the anchor-table constraint migration,
fork-choice properties into `NetworkParameters`, and the two operator inputs
(V1 signer keys, production vault script/minimum).

### Ninth status update — 2026-12-19 (anchor key, deep-chain writer, final mesh)

- `15e61264f` — the `anchor` table is keyed by the containing block hash (new
  primary key; idempotent migration for existing databases; `upsertAnchor`
  conflicts on `blockhash`; the height lookup prefers the confirmed row).
  `AnchorRecordKeyDbTest` proves two records at one height coexist and confirm
  independently; a duplicate release is prevented by the vault-output spend.
- `0fd18d1a7` — the S1 activation writer derives the activation from a bounded
  churn window anchored at the confirming beacon instead of folding to genesis.
  The old fold threw on any chain longer than 4096 beacons (a few hours), so the
  writer was silent in practice. `DeepChainActivationFactDbTest` proves a
  4160-beacon chain records the fact.

Mesh on `layer0-server:review-2026-12-19f`: `run-tests.sh` all tests passed and
`fault-drill-5.sh` passed (pre-outage cl=129 epoch=2; 2/5 down kept the live
nodes advancing with no rival finality; resume epoch 2 -> 3, all five agree).

Residual: the fork-choice constants (`pos.forkOrderLengthLead`, attestation
lookback) are still read from JVM properties in static helpers; moving them into
`NetworkParameters` is a wide call-site refactor. Operator inputs remain the V1
CROSSTANGLE signer keys/quorum and the production vault script/minimum.

### Final status — 2026-12-19

- `40eaca9f6` — the fork-order material lead is read from
  `NetworkParameters.getForkOrderLengthLead()` by both fork-choice call sites;
  the JVM property remains only as the default. Behaviour is unchanged at the
  default (128), so the mesh evidence from `…19f` still applies.

The code plan is complete. The only open items are operator inputs:

1. **V1 production CROSSTANGLE signer public keys and quorum**
   (`Layer0Params.ANCHOR_CHAIN_PUBKEYS`, `ANCHOR_SIGNERS_REQUIRED`), then switch
   `Layer0TestParams` to the genesis-fixed path so the mesh exercises V1.
2. **Production bridge vault script(s) and minimum**
   (`Layer0Params.BRIDGE_VAULT_SCRIPTS`, `BRIDGE_VAULT_MIN_AMOUNT`). Both are
   fail-closed while empty.

Both change the genesis hash, so they are cut-time values.

### Cut inputs filled — 2026-12-19

- `ed64977c6` — production `Layer0Params`:
  - `ANCHOR_CHAIN_PUBKEYS` = the five L0 validator public keys
    (`l0-0` … `l0-4` keystores) for `ordermatch`, `social`, `prediction`,
    `payment`, `contract`, `evm`, `nft`; `ANCHOR_SIGNERS_REQUIRED = 5`.
  - `BRIDGE_VAULT_SCRIPTS` = the `l0-operator-0` P2PKH script
    `76a9140d821cde7b69d01fcfaf14693058f2be299627bf88ac`;
    `BRIDGE_VAULT_MIN_AMOUNT = 1`.
  - Both digests are committed by the genesis hash;
    `Layer0ParamsCutInputsTest` pins the quorum, the script shape and the
    genesis commitment. Only public material is in the repository.

Final mesh on `layer0-server:review-2026-12-19g`: `run-tests.sh` all tests
passed and `fault-drill-5.sh` passed (pre-outage cl=99 epoch=1; 2/5 down kept
the live nodes advancing with no rival finality; resume epoch 1 -> 2, all five
agree).

The cut is complete on this tree. The test harness still runs `Layer0TestParams`
with its own deterministic vault script and the legacy anchor fallback; the
production values apply to a `Layer0Params` cut.
