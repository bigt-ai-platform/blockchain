# Consensus review — 2026-12-14 (code at `9eadb7867`)

Reviewed the four newest areas in parallel: the deep-double-spend index
(VAL-N12), the branch-derived active-set reader (Phase 6a/6b), staking/slashing
(STK-N15/N16/N17/N20), and fork choice/finality/RANDAO. Findings N1–N26 below.
No files were edited during the review.

## User decisions (2026-12-14)

1. **Approve all P0 L0 changes** (`N1/N7`, `N2/N6`, `N18`) for the same
   not-yet-cut fresh-genesis image.
2. **Churn N11:** match the replay to the live per-type counters; do not change
   the live rule.
3. **Active-set reader:** switch fold-first reading **off** (ledger only) until
   `N3/N10–N15` and 6c land; fix `N2/N6` regardless.
4. **Spend index N7:** re-key to `(output, confirming beacon)`.

## Status

| ID | Severity | Status |
|---|---|---|
| N1 (VAL-N12-R1) | Critical | **Fixed.** `SettlementReferences.validateDeclared` reads the per-beacon index; a same-branch row is a conflict even beyond the 40-beacon window, a sibling-branch row is not, and a spent output with no row defers. Test: `DeepDoubleSpendTwoStoreDbTest`. |
| N2 | Critical | **Fixed.** Generation is supplied by the caller (`generationOf(row)`), not the local row; the reader passes the candidate's own STAKE block; genesis seeds use a stable synthetic id. |
| N3 | Critical | **Partially fixed.** The fold iterates confirmed blocks in deterministic `(position, hash)` order; generation grouping for a re-stake is still pending before re-enable. Fold reader remains off. |
| N4 | High | **Fixed.** Unwind hash order descending within a position. |
| N5 | High | **Fixed.** `stakeTransitionPending` scans the `p_<beacon>_<block>` suffix (legacy `p_<block>` accepted). Test mock updated. |
| N6 | High | **Fixed.** Ledger writes require a generation (bare rows are never written and match nothing); old evidence predating the generation is ignored; duplicate containers no longer write the ledger (recording moved to the applying confirm path). |
| N7 | High | **Fixed.** `spend_index` is keyed `(outpoint, confirming beacon)`, written only with a resolved beacon; the reader checks every row's beacon against the claimant's ancestry. |
| N8 | High | **Fixed.** The reader considers all index rows on the branch (a different spender is still a conflict); the unconfirm path matches the spender. |
| N9 | High | **Fixed.** A `blocks.confirmingbeacon` column tells a same-branch re-reference (keep earliest, VAL-N13) from a reorg re-confirmation on the winning branch (take the new position). Test added to `ChainlengthReconfirmationDbTest`. |
| N10 | High | **Fixed.** `AncestryFold` slash/exit positions use `L-1`, matching the stored records. Fold reader remains off. |
| N11 | High | **Partially fixed.** Replay now uses per-type STAKE/EXIT counters; active-set-size and deferred ordering still to align. |
| N12 | High | **Fixed.** `clearStakeConfirmationsForBeacon` deletes the `stakeact` facts with the beacon confirmation, so a reorged-out STAKE cannot contribute a stale fact. |
| N13 | Medium | Open (fall back only on real pruning). Fold reader remains off. |
| N14 | Medium | Open (a local row can hide the anchor's STAKE). Fold reader remains off. |
| N15 | High | Open (read budget / single pass). Fold reader remains off. |
| N16 | High | **Fixed.** Re-promoted slash burns at `L-1`, matching the live path. |
| N17 | High | **Fixed.** `slashingRefundReleaseEpoch` and the release reader use `L-1`. |
| N18 | High | **Fixed.** A scheduled release whose tranche is unrecorded throws `TransientCheckException` (defer), not a permanent FAIL. |
| N19 | High | **Fixed.** A valid STAKE block's key is indexed at block save (`StakeService.rememberStakeKey`). |
| N20 | Medium | **Fixed.** Spend-index pruning uses the same predicate as the output delete, with no independent `LIMIT` that could pick a different row set. |
| N21 | Medium | **Fixed.** `releaseSpendsByBlock` clears a pruned spender's outputs and index rows during the unwind. Test in `SpendIndexDbTest`. |
| N22 | Medium | **Fixed.** RANDAO pubkey lookup failure defers instead of falling back to the boundary hash. |
| N23 | Medium | **Fixed.** No branch order + no majority returns UNKNOWN, not KEEP. |
| N24 | Medium | **Fixed.** Ledger write/delete failures defer (unsupported key enumeration is not a failure). |
| N25 | Medium | **Mitigated.** New writes skip an unknown position; only a legacy row can carry -1, and a spend with no resolvable position defers rather than guessing. |
| N26 | Medium | **Partially fixed.** `InactivityLeakReplay` compounds branch-derived leak epochs in order (tested). Not wired: the live reader is ledger-only (decision 3), so it has no branch-only validators to reduce; wiring belongs to re-enabling the fold after N3/N10–N15. |

## Verification for this batch

- `mvn -B -pl bigt-ai-servercore -am test` — **785 tests, 0 failures / 0 errors / 0 skipped**.
- `mvn -B verify` — **BUILD SUCCESS** on the N9/N21 tree (servercore 783; layer0 208 + 97 failsafe; l1-order 201). The subsequent additive 6c helper is covered by the 785-test servercore run.
- `helper/check-layer-deps.sh` — OK; `mvn -q -DskipTests package` — pass.

## Next

1. **N13/N14/N15** — fall back only on real pruning; prefer the anchor's
   generation over a local row; single-pass read budget.
2. **N3 generation grouping** and **N26 wiring** (the replay helper exists).
3. Re-enable the fold reader and run the two-store equivalence plus the
   5-node mesh drill — the release gate.

## 5-node mesh results (2026-12-07, image `layer0-server:review-2026-12-14`)

- `helper/fulltest/run-tests.sh` — 5-node L0 network + layer0 integration
  suite: **All tests passed** (exit 0).
- `helper/fulltest/fault-drill-5.sh` — stop 2 of 5 validators: the 3 live
  nodes advance (cl 202 -> 203), finality does not move during the outage,
  after rejoin finality resumes (epoch 4 -> 5) and **all 5 nodes agree on the
  same finalized hash** (`efe68c7778eb92de...`). **5-node fault drill passed.**

This mesh run is on the ledger-only reader (the fold is still off), so it
covers Phase 5, N1/N7, N9, N21 and the rest of this batch. The fold re-enable
still needs its own mesh run after N13/N14/N15 and the 6c wiring.
