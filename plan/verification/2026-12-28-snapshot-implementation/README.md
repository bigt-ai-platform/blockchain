# Snapshot/history-compaction implementation evidence (2026-12-28)

Plan: `plan/consensus-state-snapshot-history-compaction.md`.
Implementation commit: `5dca0a651` (`feat(snapshot): implement phases 0.5-3c snapshot state, schema, wire and import`).
Test-harness follow-up: `6f41ebd6a` (`test(order): accept pruned-body preflight downgrade in shared L1 test DB`).
Phase 1 root/collector follow-ups: `540ca1ed3`, `de0b6334a`, `2cecc029c`.
Follow-through commits: `5d066c997` (Kafka pre-floor guard + two-store root
parity test) and the canonical-rules/sync-service commit recorded below.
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

### Phase 1 root/collector follow-ups (`540ca1ed3`, `de0b6334a`, `2cecc029c`)

- `bigt-ai-core` `StateRows`: A.1 key/value column encoding (fixed-width
  integers, raw BYTEA/hash keys, length-prefixed UTF-8 text, nullable
  presence tags, `ROW_HASH` leaves, R19 domain tags).
- `bigt-ai-servercore` `SnapshotStateRowSource` /
  `PostgreSQLSnapshotStateRowSource`: JDBC capability seam reading the
  manifest's Include tables with metadata-derived column kinds; unknown
  tables/columns fail closed.
- `SnapshotStateCollector`: state-at-C leaf collection for the A.6 Include
  SQL tables with R18 ancestry/floor-membership filtering, R15 windows,
  canonical unspent/unclaimed normalization and mutable-column exclusion;
  `pos_state` Include services with A.7 window/ancestry filters and
  canonical `randao`/`fee` singleton handling. Unimplemented canonical rules
  are recorded in explicit `deferred` diagnostics (never silently included):
  this currently includes `fee` surplus materialization, `posslash_ev`
  container canonicalization, legacy/branch `posslash`/`posexit`
  earliest-generation rules, `exitnonce` EXIT-block membership, `genseed`
  seed replacement, block-keyed `leak` processing result, `vault` spent
  canonicalization (no release column), and `stake_deposits` lifecycle
  columns (raw columns preserved only after owner filter). A non-empty
  `deferred` list makes `SnapshotComputation` throw defer (fail closed)
  rather than emit a root with uncertain bytes.
- `LookbackStateBuilder` (A.9 `ckpt`/`just`/`eq`/`finality`/`hdrchain`
  leaves and the R20 header chain digest walk with durable floor anchor
  checks) and `ValidatorModuleBuilder` (A.5 active-set ordering, activation
  index leaves and root).
- `SnapshotFloorAssembler`: builds and verifies the complete A.10 bundle
  (floor, membership, leaf-only `mtree_<module>` images, durable
  `HeaderChainAnchor`, `floor_<C>` terminator, coordinator completion) from
  the built body and leaf sets; commits through `SnapfloorCoreJournal`.
- `SnapshotComputation`: end-to-end wiring of collector + lookback +
  validator + body builder + floor assembler, with fail-closed deferral.
- `SnapshotRecords.stateRoot` now matches the `StateTree.stateRoot`
  canonical layout (u32 module count + sorted `(str(name)||root)`); core
  tests updated.

### Follow-through: canonical A.7 rules, sync service and Kafka guard

- `SnapshotFeeAccounting` and `SnapshotCanonicalPosRules`: canonical A.7/A.6
  rules for `fee` (from local cumulative fee minus post-C contributions when
  provable, else explicit defer), `posslash_ev`, `posslash`/`posexit`
  branch/legacy earliest-position and generation rules, `exitnonce`,
  `genseed`, block-keyed `leak` ancestry/window checks, `vault` `spent`, and
  `stake_deposits` lifecycle/`refund_lock` values. Remaining fail-closed
  defers: verified-floor fee baseline availability, canonical leak processing
  result, incomplete slash/vault-release indices, and unreadable/missing
  ancestry facts or bodies.
- `SnapshotStateCollectorCanonicalTest` (10 tests) covers accepted, excluded
  and deferred cases for each rule.
- `SnapshotStateRootParityDbTest`: two independent PostgreSQL scratch stores
  with different cleanup/side-branch residue compute identical state-at-C
  leaves and state root.
- `KafkaFloorReplayGuard` + `BlockService.addConnectedFromKafka` wiring: R9
  deterministic pre-floor Kafka replay suppression against the persisted
  `prune/blocks` floor; `KafkaFloorReplayGuardTest` covers below/equal/above
  floor, absent floor, unknown chainlength and transient-store-failure
  cases.
- `SnapshotServingSource`, `SnapshotSyncService`, `SnapshotVoteCollector`
  (Phase 3c service layer): A.11 cap-enforcing serving of body/manifest/
  selection/chunks/proofs/absence/QC, pinned-anchor/coverage/manifest/body/
  chunk/proof/QC verification with two-phase import and fallback outcomes,
  and canonical vote collection/QC assembly with durable vote guard.
  `SnapshotSyncServiceTest` (17) and `SnapshotVoteCollectorTest` (7) pass.
  Deferred: real `P2PNode`/`P2PRelayService`/`NODE_SNAPSHOT` transport
  wiring, timeouts/rate-limits/resume/peer rotation, full derivation of
  windowed `B|/C|/E|` terminator rows from lookback/brfact state, and live
  readiness/post-import hooks into the real core store.
- `StateTree.verifyAbsence` now handles empty subtrees correctly (ZERO_32 at
  skipped levels, EMPTY_ROOT for an empty tree); `SnapshotServingSource`
  delegates to it.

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
| `mvn -q -pl bigt-ai-core test -Dtest='StateRowsTest,SnapshotRecordsTest,SnapshotFloorVerifierTest,StateTreeTest,StateSnapshotBuilderTest'` | exit 0 |
| `mvn -q -pl bigt-ai-servercore test -Dtest='LookbackStateBuilderTest,ValidatorModuleBuilderTest,SnapshotStateCollectorTest,SnapshotStateCollectorDbTest,SnapshotFloorAssemblerTest,SnapshotComputationTest,FloorTerminatorReadTest'` | exit 0 (23 + 4 + related tests; 8 collector unit tests, 2 DB-optional collector tests, 5 lookback, 5 validator, 3 floor assembler, 4 computation) |
| `helper/check-layer-deps.sh` | exit 0 after Phase 1 follow-ups |
| `mvn -B verify` (Phase 1 follow-up on `2cecc029c`) | see `/tmp/mvn-verify-phase1.log` |
| `mvn -q -pl bigt-ai-core test -Dtest='StateTreeTest'` | exit 0 after absence-proof fix |
| `mvn -q -pl bigt-ai-servercore test -Dtest='SnapshotStateCollectorCanonicalTest,SnapshotSyncServiceTest,SnapshotVoteCollectorTest,SnapshotStateCollectorTest,SnapshotStateCollectorDbTest,SnapshotStateRootParityDbTest,SnapshotFloorAssemblerTest,SnapshotComputationTest,LookbackStateBuilderTest,ValidatorModuleBuilderTest,KafkaFloorReplayGuardTest,KafkaRecordBoundTest'` | exit 0 (all snapshot/canonical/sync/parity/Kafka tests) |
| `helper/check-layer-deps.sh` | exit 0 after follow-through |

## Gates not yet satisfied (honest accounting)

The plan's Phase 1/3b/3c delivery is broader than the primitives and seams
landed here. The following are **not** complete and must not be treated as
verified by this evidence:

1. **Live state-at-C root collector/exporter.** `SnapshotStateCollector`,
   `LookbackStateBuilder`, `ValidatorModuleBuilder`, `SnapshotComputation`
   and `SnapshotFloorAssembler` now build the state-at-C leaves/body/floor
   bundle. However several A.7 `pos_state` canonical value rules still fail
   closed with `deferred` diagnostics (listed above), notably the `fee`
   canonical surplus singleton, so `SnapshotComputation` refuses to emit a
   root on a chain that exercises them until those rules are implemented.
   The two-store parity test compares collector leaf sets and a built body
   root over synthetic PostgreSQL fixtures, not two full live chains; no
   incremental root update on confirm/unconfirm exists and full
   `SnapshotComputation` over a real chain has not been run end-to-end.
2. **P2P snapshot sync/serving end-to-end.** `SnapshotServingSource`,
   `SnapshotSyncService` and `SnapshotVoteCollector` implement the
   transport-agnostic serving/verification/import/vote layer and pass unit
   tests, but there is no `P2PNode`/`P2PRelayService`/`NODE_SNAPSHOT`
   transport wiring, rate-limit/timeout/resume/peer-rotation logic, live
   readiness/post-import hook into the real core store, or full
   `B|/C|/E|` floor-terminator derivation from lookback/behavior state yet.
   The coordinator is exercised by unit/DB tests, not by a live sync path.
3. **Kafka offset bootstrap** code: `KafkaFloorReplayGuard` + the
   `BlockService.addConnectedFromKafka` hook deterministically suppress
   pre-floor block replays against the persisted `prune/blocks` floor, but no
   explicit Kafka-offset-to-floor bootstrap record/seek procedure exists;
   offsets advance only by consuming/skipping records and no transactional
   offset marker is written with the floor.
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
