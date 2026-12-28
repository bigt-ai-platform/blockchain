# Snapshot/history-compaction implementation evidence (2026-12-28)

Plan: `plan/consensus-state-snapshot-history-compaction.md`.
Implementation commit: `5dca0a651` (`feat(snapshot): implement phases 0.5-3c snapshot state, schema, wire and import`).
Test-harness follow-up: `6f41ebd6a` (`test(order): accept pruned-body preflight downgrade in shared L1 test DB`).
Branch: `consensus-reset`.

This evidence records what was implemented, the tests that were run, and the
gates that are **not yet satisfied**. Nothing in this change was deployed,
pushed as an image, or applied to a running chain.

## Landed in this commit

### `bigt-ai-core` (`net.bigtai.state`) — canonical FSS primitives

- `StateCodec`: canonical u16/u32/u64/i64/str/raw reader/writer with strict
  finish/range checks.
- `StateTree`: 256-depth SMT over domain-separated key material; key/value
  encoding, proofs, chunking, module manifest root, `stateRoot` over module
  roots, `rootFromKeyMaterialsAndValueHashes`, `keyHash(namespace, ...)`.
- `CoverageEntry`/`CoverageEntries`/`CoverageManifest`: Appendix A.2/A.8/A.13
  coverage manifest (49 tables, 36 services, 7 synthetics, 86 prefixes),
  `schemaVersion` composition and golden fixtures A (432 B, `2f78330d...`),
  B (645 B, `4dd0cc72...`), C (1260 B, `997ab9a5...`).
- `SnapshotConstants`: R15 window constants and `expectedHeaderAnchorChainlength`.
- `LookbackCodec`: Appendix A.9 lookback module leaves/root rebuild.
- `SnapshotRecords`: A.10 `SnapshotFloor`, `FloorMembership`,
  `FloorMembershipImage` (leaf-only, O(N) size), `HeaderChainAnchor`,
  `ImportJournal` (staged hashes / store counts), `FloorTerminator` (`V|2`).
- `ValidatorModule` (R16), `SnapshotVoteCodec` (R14 vote/QC with LSB-first
  bitmap, ascending signatures, worst-case QC 4,738,294 B), `TrustAnchorCodec`
  (R3), `ModuleSelectionManifest` (A.13), `SnapshotSelector` (R4 helper,
  strict-below-epoch selection, boundary commitment allowance), `SnapshotBody`
  (canonical body encode/decode, `snapshotBodyHash`, `snapshotCommitment`,
  `snapshotId`), `StateSnapshotBuilder` (deterministic FSS from module leaves),
  `SnapshotVoteGuardRecord`, `SnapshotWireCodec` (A.11 commands/frames/caps),
  `SnapshotFloorVerifier` (complete A.10 validation checklist: identity,
  source-conditional snapshot fields, `stateRoot` reconstruction, membership +
  image `keySetDigest`/sorted keys/SMT rebuild/size caps, durable anchor,
  `floor_<C>` terminator agreement), `NODE_SNAPSHOT` P2P service bit.

### Phase 0.5 operational hardening (already in `e28417ec0`)

- `p2p.prunedBelow` dynamic from persisted prune floor with re-advertise
  (`P2PNode`, `P2PRelayService`).
- Finalized-checkpoint-bounded `cleanUpDo` (`BlockStoreService`,
  `BlockStoreInterface`, `DatabaseFullBlockStore`).
- `ConsensusHistoryPreflight` downgrade/archive-report policy
  (`bigtai.preflight.pruneDowngrade`, `bigtai.preflight.archiveReport`).
- prune coverage and preflight policy tests; Kafka retention doc corrections
  (`helper/prod/l0-reset.md`, `prod-order.sh`, `prod-social.sh`).

### Phase 1 schema additions

- `blocks.slot` (`DEFAULT -1`, populated at admission from signed `SlotData`,
  BEACON slot or canonical `-1`; `headerSlotOf` in
  `DatabaseFullBlockStoreBase`; never reads a non-BEACON body).
- `matching.blockhash` / `matching.chainlength` appended to DDL and the matching
  insert; populated at confirm in `OrderMatchingConfirmation`/`MatchResult`.
- `snapshot_staging` and `snapshot_apply_state` tables created idempotently by
  `PostgreSQLFullBlockStore.ensureSnapshotTables()` (called from shared
  `updateDatabse()`), also in `getCreateTablesSQL()` and test reset drops.
- `SnapfloorState`: typed `snapfloor` service accessors (`floor`, `journal`,
  `membership`, `mtree_<module>`, `hdranchain_<anchorChainlength>`).

### Phase 2 wire/consensus parameters

- `SlotData.snapshotCommitment` (fixed 32 bytes, ZERO default) included in
  `getMessageHash`, `copy`, `copyWithoutProposerSignature`, and
  `SlotDataCodec` v6 (v5 rejected) in compact encode/decode, structural
  readers (`proposerReveal`, `slotOf`) and zero-proposer canonicalization.
- `NetworkParameters`: `SNAPSHOT_RULE_VERSION = 2`, genesis-pinned
  2592-byte `moduleSetAuthorityPubkey` (validating setter, zero default) and
  both fields in `consensusDigest()` / `rule-activation-and-block-rules`.
- `ServiceBaseCheck`: only epoch-start boundary beacons may carry a non-zero
  snapshot commitment (checked from the signed slot); `DeferredSelectionException`
  maps to transient defer, never Invalid.

### Phase 3a cleanup and unwind guards

- `SlotService.prunePosState`: Include cleanup across `posvalidators`,
  `slotmap`, `withdraw`, `leak` and block-keyed `leak` `owner_`/`leakburn_`
  bounded by finalized `C` (R15 windows); node-local cache prunes retained as
  documented exceptions.
- `StakeService`: all three B10 branch-rollback paths refuse to unwind at or
  below the finalized checkpoint with `TransientCheckException`.
- `BlockStoreInterface`/`DatabaseFullBlockStoreBase`: chain-agnostic
  `getBlockSlot` retained-header accessor (no module-specific methods).

### Phase 3b/3c floor read path and import staging

- `AncestryCheckpointIndex.loadFloor`: reads `floor_<hex>` from `ancckpt`,
  defers on corrupt/mismatch/unverified finality.
- `AncestryFold.fromFloor` + `checkpointFold` floor path (window bound;
  deterministic `PrunedAncestryException` below `C.cl - W_confirmed`);
  `CasperService.finalityOnAncestry` terminates on the floor terminator.
- `SnapshotVoteGuard`: durable per-validator/per-epoch vote guard
  (NEW/IDENTICAL/conflict refusal, restored-validator fail-closed).
- `SnapshotImportStore` capability seam, `PostgreSQLSnapshotImportStore`,
  `SnapfloorCoreJournal`, `SnapshotImportCoordinator`: two-phase
  `PREPARED` → `COMMITTED` staging/swap/completion protocol, `refusesReadsWhileJournalPreparedOrCommitted`,
  and crash-matrix `recover()` (`NO_JOURNAL_CLEANUP`, `CLEARED_ACTIVE_JOURNAL`,
  `DISCARDED_PREPARED_IMPORT`, `ROLLED_FORWARD_COMMITTED_IMPORT`).

### Test harness follow-up (`6f41ebd6a`)

- `L1OrderIntegrationTest` declares `bigtai.preflight.pruneDowngrade=true`
  for the shared L1 test database: a pruning test can leave a blanked block
  body that the next Spring context's replay preflight would otherwise
  reject. Production keeps the R10 fail-closed default; the harness accepts
  the reduced audit explicitly.

## Tests run

All commands were run in `/home/jcui/git/blockchain` on `5dca0a651`
(working tree clean at test time except this evidence file).

| Command | Result |
|---|---|
| `mvn -q -pl bigt-ai-core test` | exit 0 (full core suite, including `CoverageManifestTest`, `StateTreeTest`, `SnapshotVoteCodecTest`, `LookbackCodecTest`, `SnapshotRecordsTest`, `StateSnapshotBuilderTest`, `SnapshotFloorVerifierTest`, `SnapshotSelectorTest`, `SlotDataCodecTest`, `ConsensusParameterDigestTest`) |
| `mvn -q -pl bigt-ai-servercore test -Dtest='FloorTerminatorReadTest,SnapshotVoteGuardTest,CoreStoreSchemaTest,SnapfloorStateTest,ConsensusHistoryPreflightPolicyTest,P2PPrunedBelowAdvertiseTest,CleanUpFinalityBoundTest,PruneBlockBytesCoverageTest,Phase3aPruneWindowsTest,FinalizedUnwindGuardTest,SnapshotImportCoordinatorTest,SnapshotImportStoreDbTest,AdditiveSchemaMigrationDbTest,StakeActivationFactUnwindTest,LeakTopUpSlashTest'` | exit 0 after fixing one test fixture: `FloorTerminatorReadTest` used `confirmingChainlength = cl - 1` for a row confirmed by the checkpoint at `cl`; corrected fixture to `cl` and asserted `E|` rows via `AncestryCheckpointIndex.loadFloor` (plain `walk` intentionally does not expose fact events). 67 tests, 0 failures |
| `mvn -q -pl l1-order-server test -Dtest='OrderStoreSchemaTest,*MatchingConfirmation*' -DfailIfNoTests=false` | exit 0 |
| `mvn -q -DskipTests install` (all modules) | exit 0 |
| `helper/check-layer-deps.sh` | exit 0 (`layer-dependency guard: OK`) |
| `mvn -B verify` (first full run) | servercore modules passed; `l1-order-server` failed 49 Spring-context tests because the local test database `ordermatch` (localhost:5432) still held blocks encoded with compact `SlotData` v5. The v5 codec is removed by R12, so the replay preflight correctly refused that store. The local DB was backed up as `ordermatch_v5_backup_20261228` and recreated. |
| `mvn -B verify -rf :l1-order-server` (after DB reset) | one remaining error: `OrderEpochStartProposalReferenceBoundTest` startup preflight found 1 blanked body left by a pruning test in the shared `ordermatch` DB and correctly failed closed (R10). Fixed by the test-harness downgrade in `6f41ebd6a`; the single test then passed (exit 0). |
| `mvn -B verify -rf :l1-order-server` (after `6f41ebd6a`) | exit 0, `BUILD SUCCESS`, 5:05 min (log: `/tmp/mvn-verify-snapshot-order2.log`) |
| `mvn -B verify` (final full run on `6f41ebd6a`) | exit 0, `BUILD SUCCESS`, 45:50 min, 753 test classes, all 8 modules SUCCESS (see `mvn-verify.exit`; log: `/tmp/mvn-verify-snapshot-final.log`) |

## Gates not yet satisfied (honest accounting)

The plan's Phase 1/3b/3c delivery is broader than the primitives and seams
landed here. The following are **not** complete and must not be treated as
verified by this evidence:

1. **Live state-at-C root collector/exporter.** The canonical leaf codecs,
   coverage manifest, SMT and floor verifier exist, but no production code
   yet walks the 49 Include tables / 36 `pos_state` services under the
   Appendix A.6/A.7 predicates and R15 windows to build the live state root
   at `C`, nor an incremental root update on confirm/unconfirm. The
   `StateSnapshotBuilder` is an in-memory assembler over module leaves, not a
   database collector. Two independent PostgreSQL stores have therefore not
   been shown to compute identical live roots.
2. **P2P snapshot sync/serving end-to-end.** `SnapshotWireCodec`,
   `SnapshotBody`, `TrustAnchorCodec`, `SnapshotVoteCodec`,
   `ModuleSelectionManifest` and `SnapshotVoteGuard` exist, but there is no
   node service that serves snapshot chunks, handles `snapbod`/proof pages,
   collects snapshot votes into a QC, drives `SnapshotImportCoordinator` from
   the network, or resets node-local caches on import. The coordinator is
   exercised by unit/DB tests, not by a live sync path.
3. **Kafka offset bootstrap / pre-floor replay suppression** code: only helper
   documentation corrections landed in Phase 0.5; no runtime offset-bootstrap
   implementation was added.
4. **Deterministic RPC/API pruned-history errors** and archive preflight
   artifact production are not implemented; only the preflight downgrade
   policy exists.
5. **R20 `blocks`/`txreward` window cleanup** and `brfact` window cleanup are
   not implemented; `floor_<C>` is read but not written by any production
   producer other than the import coordinator's completion payload.
6. **Operational gates:** `helper/fulltest/run-tests.sh`,
   `fault-drill-5.sh`, `seed-outage-drill.sh`, `leak-drill-5.sh`, a
   fresh-genesis two-node mesh, a PostgreSQL run against a production-like
   dataset (the local `mvn -B verify` did exercise the local test PostgreSQL
   at `localhost:5432`, and the local `ordermatch` DB had to be recreated
   from a v5-era fixture as recorded above), and the Phase 0.5 baseline
   measurements/benchmarks (`baseline.sql`, `baseline-kafka.txt`,
   `baseline-timing.txt`, `snapshot-size.md`) were not produced.
7. **L0 release boundary (R12):** no pinned pre-v6 L0 image/artifact or
   `l0-release-pin.md` evidence was produced; the parameter digest changed
   (`snapshotRuleVersion` and `moduleSetAuthorityPubkey`), so any L0 mesh
   remains gated on the documented release decision.
