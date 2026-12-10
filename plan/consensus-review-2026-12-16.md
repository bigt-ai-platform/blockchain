# Consensus review — 2026-12-16 (code at `43204ceb3`)

Read-only review follow-up. The 2026-12-15 record overclaimed completion of
R-4, R-5, R-9, C7, FIN-N9 and FC-N6; this record is authoritative for the
findings below.

## User decisions (2026-12-16)

1. **Approve all four rule changes** — R5-REG, STK-N30, STK-N31 and R4-VETO —
   for the same coordinated fresh-genesis image. R5-REG is implemented as the
   **ancestry-scoped spent check**, not by removing the check.
2. **The 2026-12-15 image has not been cut or deployed.** The repo's reset plan
   still says “not executed”; only local harness images exist. These changes go
   into the same fresh-genesis cut.
3. **FIN-N12 uses chain-derived finality only.** No operator-configured trusted
   peers for deep-anchor adoption.

## Findings and status

| ID | Kind | Status | Implementation / test |
|---|---|---|---|
| **R5-REG** | rule | **Fixed** | Bond weight ignores this node's local spent flag; only a real spender confirmed on the anchor ancestry removes it. |
| **STK-N30** | rule | **Fixed** | Withdrawals record `ZERO_HASH` as a global final burn; a bond with no recorded burner is never owned by a slash; only current-generation bonds are seized. `StakeBondBurnOwnershipTest`. |
| **R4-VETO** | rule | **Fixed** | Funding closure is checked against the beacon's **accepted** reference set, not its listed set. |
| **STK-N31** | rule | **Fixed** | Proposal evidence uses the evidence beacons' reward chainlength, not a wall-clock slot. |
| **R4-WALK** | local | **Fixed** | Funding walk stops at the funding block's position, uses the canonical shortcut, and defers on a pruned/unavailable source instead of this node's confirmed flag. `SettlementReferencesTest`. |
| **R9-BEACON** | local | **Fixed** | Keeping the earliest position also keeps the original confirming beacon. `ChainlengthReconfirmationDbTest`. |
| **REORG-KEPT** | local | **Fixed** | The whole losing interval is unconfirmed; reconnect confirms the winning position again. |
| **SLS-N1** | local | **Fixed** | Slot floor is in wall-clock units; vote history is one append-only row per vote (O(1)), with pruning deletes. |
| **FC-N17** | local | **Fixed** | Advertised chainlength is bounded and the sync range is capped per pass. |
| **FIN-N12** | local | **Fixed** | Deep-anchor adoption requires `finalityOnAncestry(tip)` to cover the epoch. `AdoptAnchorTest.aDeepAnchorWithoutChainFinalityIsNotAdopted`. |
| **FIN-N9** | local | **Fixed** | Anchor adoption and weak-subjectivity roll back the in-memory flags on a failed checkpoint write. |
| **FC-N6** | local | **Fixed** | Transient read errors propagate; only genuine decisions refuse the reorg. |
| **B2** | local | **Fixed** | Reconcile-path veto now tests the candidate's reward parent, matching the connect path. |

## Verification

- `mvn -q -DskipTests package` — pass.
- Full servercore suite with `-Dsurefire.excludes='**/benchmark/**'` — 0
  failures/errors.
- `mvn -B verify -Dsurefire.excludes='**/benchmark/**'` — **BUILD SUCCESS**
  (servercore, layer0 unit and failsafe/IT, l1-order and l1-contract/social).
- `helper/check-layer-deps.sh` — OK.
- 5-node `helper/fulltest/run-tests.sh` — pass on image
  `layer0-server:review-2026-12-16`.
- `helper/fulltest/fault-drill-5.sh` — pass on the same image: finality
  resumed epoch 1 -> 3, all five nodes agreed on
  `fa98ce151bc7f2e4…`.

Benchmarks are excluded because they require a live external mesh; the 5-node
harness is run separately.
