# L0/ORDER consensus review follow-up — 2026-12-05

Implementation pass over the findings in
`plan/consensus-review-2026-12-03.md` and `-12-04.md` (reviewed tip
`334592de3`). Nothing here has been deployed. Production code changes are in
`bigt-ai-servercore` plus the L0 proof endpoint (`DispatcherController`); no
`net.bigtai.l1.*` imports and no new methods on `BlockStoreInterface`.

## Status summary

| Finding | State | Change |
|---|---|---|
| **K1** surround false-slash | **Fixed (rule change)** | `SLASHING` block validation, apply, gossip proposal and the HTTP proof endpoint all use `SlashingService.isSlashableAttestationPair`: double vote or missing reveal only. Strict epoch containment is no longer an offence until the source-binding rule (K3/C3) lands. `ServiceBaseCheck`, `StakeService.applySlashingBlock`, `CasperService.slashIfConflicting`, `DispatcherController`. |
| **K2** overloaded epoch beacon cannot confirm | **Partially fixed (rule change)** | The producer emits `SettlementReferences.selectOldest` (≤ `MAX_PER_CYCLE` = 40) and pays fees only for that set. Validation rejects a declared set above the limit in both the reward-mint path and `checkRewardReferencedBlocks`. The F1 confirm check can therefore no longer see a declared 120-block payout against a 40-block settlement. A reference that is later dropped by the conflict gate still produces a non-retryable confirm error; it is not converted to a deterministic validation verdict yet. |
| **K3** conflicting checkpoints finalize | **Fixed (source binding)** | A counted vote's source must be on the TARGET's ancestry and its declared epoch must equal the source block's chain epoch; the local-justified-map shortcut is removed. **Decision:** exact canonical-boundary binding is rejected — the justified checkpoint is a derived object and the clean-vote fixtures show a legitimate source that is not the highest block at that epoch, so requiring it would reject (and, with surround, false-slash) honest votes. Surround therefore stays disabled by decision, not by omission. `SourceBindingTest`. |
| **A2** unreadable source vote | **Fixed** | `CasperService.sourceEpochMatches` returns false when the source chain epoch is unknown. |
| **A4 / M1** stale `isTxValidated` | **Fixed (node-local)** | The parallel solidify path always re-runs `checkSolidity`; the in-memory shortcut was removed. |
| **A5 / H9** observed-vote DoS | **Partial (node-local)** | `GhostService.observeBeacon` ignores an embedded attestation whose slot is after the carrying beacon (the vector that pinned `observedMaxSlot`). Signature-count ordering and connect-queue tie expiry are still open. |
| **H1** GHOST hides side branches | **Fixed (rule change)** | `GhostService.getChildren`, the reconcile seed walk and `walkBranchTip` no longer filter `solid < 2`. Reward-row presence is the "proposer proven" marker, and an unproven-proposer beacon has no row. `GhostSolidChildTest` was updated to the corrected semantics. |
| **H4 / B10** reward-split snapshot key | **Fixed** | `SlotService.selectionValidators` has an explicit-source-epoch overload; the proposer now passes `rewardVoterEpoch` (parent-chainlength domain), the same key the verifier already used. |
| **H6** transient store errors become Invalid | **Partial (node-local)** | The epoch-reward recipient read no longer falls back to genesis seeds/empty on error. A penalty derived from an unreadable bond set now raises a retryable error instead of minting a different value; `validatorsForEpoch` already defers on an empty read. `confiscateBond` remains best-effort. |
| **H7** L0 reorg winner quarantined | **Fixed (node-local)** | A missing referenced block/prerequisite is retryable on every chain, not only ORDER. Only a genuine Invalid is returned to fork choice for quarantine. |
| **H8 / B2** gossip equivocators in fork choice | **Fixed (rule change)** | `GhostService.shouldAdoptBranch` consults `CasperService.isChainEquivocator` per validator, not the gossip-filled `equivocatorsForEpoch` set. |
| **M2** finality order | **Fixed** | `SlotTickService.finalityRetryEpochs` returns oldest-first so a newer justified epoch cannot make an older one permanently ineligible. |
| **M3** slashing report marker | **Fixed** | The `slashingReported` key is per (validator, target epoch), so a lost proposal no longer suppresses every later conflict; `clearSlashingReport` still clears it. |
| **H2 / H3 / H5 (B0)** churn and branch stake | **Fixed** | H2: a churn/retry marker written by an unconfirmed beacon is dropped with the unwind. H3/H5: `stake_bonds.burned_at` marks a burn position instead of deleting the row; the live read filters `burned_at IS NULL` and uses the branch confirmation ledger (the node-local `confirmed` flag is only a fast path); historical reads include a burned row for anchors before its position. The additive column is ensured AFTER the table create. Fixtures updated. |
| **C2 conflicting reference** | **Fixed** | A referenced block whose input is already spent by a different block is rejected at validation (`hasConflictingInput`), not left to fail at confirm. |
| **C6 embedded attestation slot** | **Fixed** | Ingest drops future-slot attestations AND `verifyEmbeddedAttestations` rejects `att.slot > beacon.slot`. |

## Verification run

- `mvn -q -DskipTests package` — pass.
- `mvn -pl bigt-ai-servercore -am test` — pass (592 tests after K3/C2/H2 and again after the H3/H5/C6/H6 follow-up).
- `mvn -pl layer0-server -am test` — 20 failures + 1 error, all reproduced on
  `334592de3` in a clean worktree (`PoSTest`, `SyncForkTest`,
  `EcToPqMigrationTest`, `PaymentServiceTest`, `CrossChainFlowTest`,
  `RewardServiceTest`, `BridgeServiceTest`). They are pre-existing and
  environment-dependent, not caused by this pass.
- `helper/check-layer-deps.sh` — pass.

New/updated tests:

- `FfgAccountableSafetyTest#aSurroundPairIsNotSlashableButADoubleVoteIs` (K1)
- `FfgAccountableSafetyTest#anUnreadableSourceIsNotCounted` (A2)
- `SettlementReferencesTest#l0SelectionIsBoundedOldestFirstAndDeterministic` (K2)
- `GhostSolidChildTest` (H1 semantics)
- `FinalityRetryWindowTest` (M2 oldest-first)
- `SlashingReportPerEvidenceTest` (M3)

## Release boundary

K1, K2, H1, H4 and H8 change what a node accepts, proposes or weights; they
belong in the coordinated new image/genesis, not a mixed-version mesh. A2, A4,
H6 (recipient read), H7 and M1–M3 are node-local. No deployment was performed
and no genesis was changed by this pass.

## Remaining work

1. K3/C3: bind a vote's source to the justified checkpoint recomputed on the
   target's ancestry; then re-enable surround with a store-aware proof where a
   missing source is a retryable dependency.
2. K2/C2: validate the deterministic conflict-free selection, not just its
   size, and make a conflicting reference a validation verdict.
3. H2/H3/H5: churn reorg scope and the branch-keyed bond/leak ledger
   (`burned_at`, no `b.confirmed` join, seed leak visibility).
4. H6 remainder and H9 remainder (signature cap before verification, connect
   queue tie expiry) plus the C6 validation rule.
