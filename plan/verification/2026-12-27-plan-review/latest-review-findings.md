# Latest review findings and dispositions (2026-12-28)

Review target: `plan/consensus-state-snapshot-history-compaction.md` at plan
revision commit `8ee328db3`. Code facts were re-checked in the same tree.

All eight findings plus the minor wording item are addressed in the plan.
Evidence is recorded here and in `README.md`; the plan §16.4 carries the
same dispositions.

| # | Finding | Code evidence checked | Plan resolution |
|---|---|---|---|
| 1 | FSS QC had no signing path; plan conflated existing beacon attestations with a `snapshotBodyHash` QC | `BeaconCommitment.java:182-184` uses `SlotDataCodec.toTransaction(params, sd.copyWithoutProposerSignature()).getHash()`; `AttestationData.java:67-96,139-155` signs `AttestationData.signingHash` (slot/epoch/head/checkpoints), not `snapshotBodyHash` | R14 defines a separate snapshot vote: `snapshotVoteDigest = SHA256("BIGT-FSS-VOTE-V1" \|\| snapshotCommitment)`, ML-DSA-87 signature by validators in the active set at `C`, off-consensus duty, at most one digest per checkpoint, validation against the anchor set (for `C == A`), supermajority bitmap and size cap. §4.1 states existing attestations certify only the boundary beacon's committed `snapshotCommitment`, not the snapshot QC. Tests added in §16.3 and Phase 2. |
| 2 | Selector did not enforce `C.epoch < e`; helper can return epoch `e` when `chainlength % slots != 0` | `CasperService.java:3199` passes `tipChainlength / slots`; `:3246-3250` caps at `min(chainEpoch, (chainlength - 1) / slots)`, which equals `e` when `chainlength % slots != 0` | R4 and §4.1 compute `finalityOnAncestry(..., e - 1)` or a new `finalizedAnchorOnAncestryBelow(..., maxExclusiveEpoch = e)`, require `anchor.epoch < e` defensively, and require a non-multiple-chainlength test (in addition to a multiple). |
| 3 | `snapshotId` hashed QC (non-canonical across signer subsets), breaking `prevCheckpoint` and `A -> C` chain | QC allows `S <= N` signers with variable bitmap/signature count (plan §4.1) | R13 defines `snapshotId = SHA256("BIGT-FSS-ID-V1" \|\| snapshotBodyHash)`, excluding QC entirely; `prevCheckpoint` is the previous `snapshotId`. §4.1 verification never signs/uses `snapshotId`; tests require identical `snapshotId` for different valid signer subsets. |
| 4 | `validatorSetRoot`/`lookbackRoot` were both inside and outside `stateRoot` | Plan field table listed them as top-level and "also covered by `stateRoot`"; prose said they were not children of `stateRoot` | R13 and §4 field table remove the duplicate top-level fields. Both are ordinary `modules` entries (`modules["validator"].root`, `modules["lookback"].root`) covered by `stateRoot`; `snapshotCommitment` derives from `snapshotBodyHash`, so no separate field formula can drift. Single arrangement; test requires no duplicate top-level fields. |
| 5 | `SlotData` signing/parsing updates incomplete; R12 claimed `getMessageHash()` feeds `BeaconCommitment` | `SlotData.java:101-115` copy method; `SlotDataCodec.java:81-126` `proposerReveal`, `:151-159` `slotOf`, `:237-304` canonicalizer, `:339` encode, `:385` decode; `BeaconCommitment.java:182-184` uses codec+copy, not `getMessageHash()` | R12 and §4.1 name every touchpoint: `SlotData.getMessageHash`, `SlotData.copyWithoutProposerSignature`, `SlotDataCodec.encodeCompact`/`decodeCompact`, `proposerReveal`, `slotOf`, `canonicalizeWithZeroProposerSignature`; explicitly correct the `BeaconCommitment` path to `toTransaction(copyWithoutProposerSignature())`, not `getMessageHash()`. v6 only; v5 removed. Tests added. |
| 6 | Coverage manifest class-level only; no per-table/per-service column and key manifest | DDL parsing found 47 tables (including additive `outputs.spendpendingtxhash`); wall-clock/surrogate columns found in `BlockEvaluation.java:55-57`, `SecuritySnapshotService.java:90`, `OrderPostgreSQLFullBlockStore.java:149-150,201,235,294`; 35 `pos_state` services with key/value patterns from call sites | Appendix A and `coverage-manifest.md` regenerated with all 47 tables' columns/types, leaf key, included value columns, excluded columns, and all 35 services' key patterns/value encodings. Class refinements recorded: `accountBalance`/matching analytics Derived-recompute, `actionadmission` Node-local, `payoutscan` Derived-recompute. §16.1 row for Gap 2 updated by this artifact. |
| 7 | Appendix B B3 crash-order statement inverted | `DatabaseFullBlockStore.java:1696-1703` deletes `outputs` first, `:1707-1714` deletes `spend_index` second; a crash between them leaves an orphan `spend_index` row | Appendix B B3 and `cleanup-inventory.md` require one PostgreSQL transaction (`autoCommit=false`, both deletes, commit); if a split retry is unavoidable, floor must not advance and retry completes both with the same predicate; crash after outputs delete leaves an orphan `spend_index` row (retry removes it), never a spent output missing its index. |
| 8 | `C > A` anchor verification chain remained prose | Existing code only derives validator sets for a specific ancestry (`CasperService.java:3190-3230`, `:3419-3460`); no header/rotation proof message exists | R3/§5.1/§13.1/§15 restrict Phase 3c to `C == A`; `C != A` (including `C > A`) is refused. §5.1 documents that a future `C > A` path requires a separately versioned `AnchorChain` message (ordered boundary headers, validator-set rotation proofs, finality certificates) with an exact algorithm and negative tests, and is not assumed by Phase 3c. |
| Minor | §5.1 step 5 said "reject peer ranges above the retained floor" | Correct direction is ranges below the floor | §5.1 step 5 now says reject peer ranges **below** the retained floor. |

## Checks run

- `grep -n` on the plan for stale phrases: no "above the retained floor",
  no "QC signs `snapshotBodyHash`", no "snapshotId ... canonical(QC)".
- Appendix A / `coverage-manifest.md` completeness: 47/47 tables, 35/35
  services, no duplicate table or service rows; every DDL column appears
  exactly once as included/excluded/not-in-root for its table.
- Manifest conformance: key columns are present in each table's DDL; excluded
  columns are disjoint from key and included columns; `pos_state` includes
  only Include services in the root.
- Cleanup matrix: B3 wording matches `DatabaseFullBlockStore.java:1696-1714`.
- Code citations for signing, codec, selector, DDL and cleanup re-checked in
  the working tree; see `README.md`.
