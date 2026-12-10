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
| S1 | High | **implemented** | The ancestry reader now requires an applied activation fact (`stakeActivationOf >= 0`) for a LEDGER-only stake, and uses that fact; a churn-queued deposit is no longer counted as active from genesis. `FoldFirstActiveSetDbTest` provides the fact. |
| C3 | Critical? | open | Two-store test first; derive leak/ledger effects from the chain if confirmed. |
| R1 | High | **implemented** | `saveChainConnectedLocked` catches `Error` as well as `Exception`, aborts the batch, evicts caches and rethrows before the `finally` can commit a half-switched reorg. |
| R2 | High | **implemented** | `GhostService.subtreeWeight` and `collectSubtree` are iterative post-order/DFS now, so a long branch no longer overflows the JVM stack. |
| R3 | High | open (rule) | Reconcile validator count at the fork point; drop GHOST-only adoption. |
| R4 | High | open | Validate sync pages, peer penalty, median/quorum target, timeouts/size caps, watchdog replacement. |
| S2 | Medium | **fixed** | See above. |
| S3 | Medium | **implemented** | `isExitedAsOf` throws `TransientCheckException` on a read failure instead of treating it as "not exited". |
| M | Medium | open | Deep-anchor step limit, `JUSTIFIED_CACHE` invalidation, anchor record keyed by block hash, funding-walk bound, quarantine, >4096 forks, parked marker, delete `resolveAllConflicts`. |
| S4 | High? | open | Two-store test for node-local activation/spend facts. |
| F5 | Medium | open (rule) | Per-epoch exit limit, only with a liveness test. |
| F6 | Medium | open (rule) | Re-staked genesis validator must not change earlier epochs’ weights. |

## Order of work

1. Phase 0 failing tests for each item that will be implemented.
2. Local fixes: R1, R2, S3, R4, S2, M.
3. Rule changes (same genesis): V1–V4, C1, S1, F6; F5 with a test; R3.
4. Two-store tests for C3/S4; downgrade with a written note if they pass.
5. Full gate: package, `mvn verify`, layer-deps, 5-node `run-tests.sh`, `fault-drill-5.sh`.

## Acceptance criteria

As listed by the reviewer: a failing test per fixed item that fails on
`b8f107feb` + the current tree and passes after; two-store agreement for
V1/V2/C3/S4; package, verify, layer guard, 5-node harness and fault drill; any
new column added in `updateDatabse()` behind an `ensure*` probe.
