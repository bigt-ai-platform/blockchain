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
- Canonical-rule hardening: `SnapshotCanonicalPosRules`
  now derives the canonical leak boundary beacon per epoch from the ancestry
  fold (`leakb_<epoch>` must name it; `owner_<boundary>`'s epoch must resolve
  to it; uncrossed/future epochs are excluded; lower-case/prefix key shapes and
  slashprogress value shapes fail closed). `SnapshotStateCollector` validates
  `slashout` values bind the key's slashing block and treats below-floor or
  deferred slashout owners as an incomplete refund-lock index; the vault
  release index now defers every vault row when any release block is
  unreadable/missing instead of optimistically including unspent rows, and
  preserves a floor baseline's `spent` flag for floor-member rows so the floor
  value-hash check verifies it. `SnapshotFeeAccounting` still explicitly
  defers a verified-floor fee baseline (the fixed A.10 `SnapshotFloor` layout
  and leaf-only membership image have no raw baseline value), with a test
  proving the deferral rather than fabrication.
- `SnapshotStateCollectorCanonicalTest` (14 tests) covers accepted, excluded,
  and deferred cases for each rule including the fee floor-baseline deferral,
  leak canonical-boundary membership, slashout value binding, and vault
  floor-baseline `spent` preservation.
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

### Follow-up: P2P transport, Kafka offset marker and canonical hardening

- `KafkaFloorOffsetMarker` (node-local `settings` row
  `kafka_floor_offset_marker`, 25 chars; no new `pos_state` service): encodes
  `(floorCheckpointHash, floorChainlength, kafkaPartition, kafkaOffset)` with
  idempotent write, no-downgrade/no-rewind rules, fail-closed
  malformed/floor-mismatched handling, and a pre-floor/post-floor/fallback
  decision (`offset <= recorded` => skip, `offset > recorded` => process,
  absent/malformed/mismatched/unbound => fall back to the chainlength
  `KafkaFloorReplayGuard`). `BlockStoreInterface`/`DatabaseFullBlockStore`
  gain an idempotent `saveSettingValue` upsert.
- `SnapfloorCoreJournal.writeCompletion` writes the marker inside the floor
  completion transaction, with an optional `OffsetResolver` for the real Kafka
  position (default unbound). `BlockService.addConnectedFromKafka` gains a
  partition/offset overload and consults the marker additively;
  `BlockStreamHandler` now uses the Processor API to pass source
  partition/offset (and preserves them in the retry buffer).
- `SnapshotComputation` now derives the R17 `B|`/`C|`/`E|` terminator rows from
  the canonical `AncestryFold` (beacons/confirmed/brfact lifecycle events),
  filters them to the R15 window `windowStart <= position <= C.cl` and sorts
  them deterministically (previously full-fold/unordered).
- Tests: `KafkaFloorOffsetMarkerTest`, `BlockServiceKafkaMarkerTest`,
  `SnapshotFloorTerminatorDerivationTest` (boundary chainlength/slot/epoch,
  anchor boundary, windowing/ordering), plus `KafkaRecordBoundTest` adapted to
  the Processor API.
- P2P transport wiring: `P2PCommands` snapshot constants
  (`snapreq`/`snapoff`/`snapbod`/`snapmnf`/`snapchnk`/`snapprf`/`snapabs`/
  `snapqc`/`snapvote`/`snaprej`), `SnapshotTransport` seam and optional
  `P2PNode` dispatch (`sendSnapshotMessage`, deterministic `snaprej` code 5
  when no handler, code 4 on handler failure, `NODE_SNAPSHOT` advertised only
  while a transport reports an indexed snapshot), and
  `SnapshotP2PHandler` + `P2PRelayService` wiring (A.11 caps through
  `SnapshotWireCodec`, request/response validation, fixed-window per-peer
  rate limit code 6, serving/vote dispatch, no-write rejects).
  `P2PNodeSnapshotTransportTest` and `SnapshotP2PHandlerTest` cover the
  dispatch/cap/rate-limit/reject paths. Deferred: binding the verified
  snapshot source lifecycle into `P2PRelayService.installSnapshotSource` on
  floor index/clear/import/rebuild, a P2PNode-backed
  `SnapshotSyncService.Transport` with timeouts and peer rotation, and live
  readiness/post-import hooks.

### Follow-up: runtime wiring, local floor, R20/B16 cleanup, pruned-history RPC

- Canonical closeout: `SnapshotFeeAccounting` accepts a fee baseline candidate
  only when its canonical `pos_state:fee` leaf hash matches the verified floor
  membership image (otherwise explicit defer); leak epoch-key shape and
  `applied_epoch_`/`cover_`/`done_`/`brevert_`/`delta_`/`revert_`/`base_`/
  `baseupto_`/`fstate_` checks, crossed-boundary membership and `leakburn_`
  canonical-boundary/stake-output binding; slashout verifying-anchor/
  applied-pubkey/generation/withdrawable/stake binding and slashprogress
  penalty bound. Still deferred: exact leak `delta_`/`done_`/`base_`/
  `baseupto_`/`applied_epoch_`/`cover_`/`revert_`/`brevert_` value replay and
  leakburn actual-burn outcome, plus slashout exact `seized`/correlated
  `penalty` (need CasperService leak finality/voter replay and canonical
  bond-set/slash-window-weight replay).
- P2P/sync lifecycle: `SnapshotServingLifecycle` (floor index/clear/import/
  rebuild hooks and NODE_SNAPSHOT re-advertise), `SnapshotLiveReadiness`
  (refuses serving/reads/signing while journal PREPARED/COMMITTED or floor
  rebuilding), `SnapshotPostImportHooks` (ordered hooks plus in-memory cache
  resets), `SnapshotP2PSyncTransport` (requestId correlation, per-request
  timeout, bounded retries, round-robin peer rotation), and
  `SnapshotRuntimeCoordinator`/`SnapshotRuntimeService` binding them to a real
  store/relay with `recoverAndBind`/`refreshFromPersistedFloor`. Tests:
  `SnapshotServingLifecycleTest`, `SnapshotLiveReadinessTest`,
  `SnapshotP2PSyncTransportTest`, `SnapshotRuntimeCoordinatorTest`.
- Kafka bootstrap: `KafkaFloorOffsetMarker` v2 bounded per-partition map with
  v1 migration/no-rewind/merge rules, `KafkaFloorOffsetTracker` shared
  `OffsetResolver` observing consumed/retry positions, `KafkaFloorOffsetBootstrap`
  (fake Admin/seeker seams) resetting new/lagging consumer offsets to
  `floorOffset + 1`, logging `KAFKA FLOOR OFFSET RESET`, and refusing on
  below-floor committed offsets/policy failure; wired through
  `BlockStreamHandler`/`AbstractStreamHandler`/`BlockService`. Tests:
  `KafkaFloorOffsetMarkerTest`, `KafkaFloorOffsetTrackerTest`,
  `KafkaFloorOffsetBootstrapTest`, `BlockStreamHandlerFloorOffsetTest`.
- R20/B23 + B16 pruning: `HistoryWindowPruner` deletes pre-window
  `brfact` rows only under a covering fold/floor and pre-window
  `blocks`/`txreward` rows only under a matching durable
  `snapfloor/hdranchain_<len>` anchor; bounded/idempotent/resumable, wired into
  `BlockStoreService.cleanUpDo` and `BlockPruneService`. Added
  `BlockStoreInterface.pruneHeaderRowsBelow`/`pruneRewardRowsBelow` default
  chain-agnostic primitives. Tests: `HistoryWindowPruneUnitTest`,
  `HistoryWindowPruneDbTest`.
- Local floor: `LocalFloorService` validates floorSource=0 bundles, refuses
  PREPARED/COMMITTED/mismatched journals and downgrades/conflicts, upserts
  `snapshot_apply_state` markers, and persists floor/membership/images/durable
  `HeaderChainAnchor`/`floor_<C>` terminator atomically through
  `SnapfloorCoreJournal.writeCompletion`; explicit entry points only
  (`advance`, `computeAndAdvance`, `synchronizeApplyMarkers`). Test:
  `LocalFloorServiceTest`.
- Pruned-history RPC/archive: `PrunedHistoryException` +
  `ErrorResponse.PRUNED_HISTORY=121`/`HISTORY_DEFERRED=122` +
  `PrunedHistoryContract`; floor checks added to block/hash/list/range,
  output, transaction-status, reward, header-height, order-ticker and EVM
  receipt routes; `ArchivePreflightReport` canonical
  `BIGT-ARCHIVE-PREFLIGHT-V1` artifact, `ConsensusHistoryPreflightPolicy`,
  `ArchivePreflightCommand`, and `ConsensusHistoryPreflight` startup
  validation/downgrade handling. Tests: `PrunedHistoryContractTest`,
  `PrunedHistoryContractFloorPositionTest`, `PrunedHistoryControllerErrorTest`,
  `PrunedHistoryReadRoutesTest`, `ArchivePreflightReportTest`,
  `ConsensusHistoryPreflightArchiveTest`, `OrderTickerPrunedHistoryTest`.

### Follow-up: startup wiring, exact leak/slash helpers, remaining RPC selectors

- Startup/import wiring: `SnapshotRuntimeSettings`/
  `SnapshotRuntimeStoreProvider`/`SnapshotRuntimeBootstrap` (optional
  dependencies, `snapshot.enabled=false` default) attach
  `SnapshotRuntimeService`, run `recoverAndBind`/`refreshFromPersistedFloor`
  on `ApplicationReadyEvent`, and expose explicit floor/import hooks.
  `KafkaConfiguration.floorOffsetBootstrapMode` defaults to `DISABLED`
  (`DRY_RUN`/`ENFORCE`); `BlockStreamHandler` performs no admin work when
  disabled and aborts only when enforce refuses. `LocalFloorAdvanceHook`
  (opt-in `snapshot.localFloorAdvanceEnabled=false`) is called from
  `SlotTickService.epochTick()` after finality evaluation.
- Read-only canonical helpers on `CasperService`/`StakeService` expose
  chain-anchored epoch boundaries, leak finality/outcome and slashout
  seized/penalty replay without mutating store rows; used by
  `SnapshotCanonicalPosRules`/`SnapshotStateCollector`.
  Tests: `SnapshotStateCollectorCanonicalTest` (26),
  `SnapshotRuntimeBootstrapTest` (6), `LocalFloorAdvanceHookTest` (5),
  `BlockStreamHandlerBootstrapModeTest` (4), `PrunedHistoryReadRoutesTest` (28).
- Remaining RPC selector coverage: bridge-bootstrap epoch/latestFinalized,
  omitted-height block evaluation/retry, bridge-proof lock/epoch selectors,
  and L1 payment/social attestation slot selectors now return deterministic
  pruned/deferred errors. Full-state security reads still use local
  `blocks.confirmed` pending the R20/B23 below-floor review.

### Follow-up: epoch-boundary commitment production/validation and exact A.7 replay

The user explicitly approved the remaining consensus/fresh-genesis code change
on 2026-12-29 (AGENTS.md L0 gate). This follow-up is code and tests only: no
fresh-genesis cut, production deployment, image push or L0 mesh change was
performed.

- `SnapshotCommitmentService` (servercore) implements the shared R4/R12/R13
  selector and commitment path. `expectedCommitmentForCandidate` uses the
  validated `SlotData` slot (or retained `blocks.slot`, falling back to a
  verified `snapfloor/floor` with matching checkpoint hash) and the beacon's
  reward ancestry; `expectedCommitmentForStored` reads a retained beacon hash;
  `SnapshotSelector.select`/`CasperService.finalizedAnchorOnAncestryBelow`
  enforce strict-below-epoch selection. Missing/unreadable ancestry, retained
  slot/floor, or state raises `TransientCheckException` (defer), never a
  fabricated value. Commitments are cached per checkpoint (bounded 64-entry
  LRU). The default provider calls `SnapshotComputation.compute` against a
  real PostgreSQL row source; tests inject a deterministic provider seam.
- Proposal wiring: `SlotService` assigns the boundary commitment when
  `moduleSetAuthorityPubkey` is configured (the genesis-pinned authority key);
  an all-zero key is the documented unconfigured/pre-protocol default and
  keeps `ZERO_HASH` so existing chains and test harnesses preserve their
  behaviour. A production deferral skips that proposal rather than emitting a
  value validation will reject. Non-boundary and pre-first-finality beacons
  carry `ZERO_HASH`.
- Validation wiring: `ServiceBaseCheck.verifySnapshotCommitment` recomputes
  the expected commitment on configured-authority chains and compares it to
  `SlotData.snapshotCommitment`; a mismatch (wrong value, or nonzero when
  NONE is expected, or zero when nonzero is expected) is Invalid, while
  missing/unreadable state defers. It never calls `isEpochStartBeacon` or
  decodes a pruned body. Unconfigured chains keep the prior boundary-only
  zero-commitment rule.
- Exact A.7 replay: `CasperService.CanonicalLeakOutcome` now carries exact
  per-validator `CanonicalLeakDelta` record bytes (`delta_`) and burned-bond
  outpoints (`leakburn_`) replayed from the canonical leak boundary with the
  same arithmetic as `applyInactivityLeak` (`InactivityLeakMath.delta`, clamp,
  read-only bond-swap plan); `SnapshotStateCollector` compares exact bytes and
  requires a canonical delta for `done_`, deterministically excludes basis and
  revert markers, and validates `fstate_` against the canonical outcome.
  `StakeService.canonicalSlashOutcome` derives exact `seized` from
  ancestry-filtered bond burn/spend state and `penalty` from the canonical
  slash-window/generation fold; `SnapshotCanonicalPosRules.slashProgress`
  replays `seized|penalty|true` for `slashprogress` (superseded containers are
  the deterministic `0|0|true` no-op). Missing boundary/ancestry/stake/bond
  inputs still defer explicitly; no R15/R18 filtering was weakened.
- Conservative selector note: on a candidate whose `chainlength` is exactly a
  multiple of `slotsPerEpoch`, the not-yet-signed beacon's own epoch boundary
  is unavailable on the parent reward ancestry, so the candidate path excludes
  that epoch and selects at most `e - 2`; non-boundary chainlengths use the
  latest provable finalized epoch below `e`. This is deterministic between
  proposer and validator but is more conservative than the stored-beacon
  selector at exact boundaries.

#### Targeted test evidence (2026-12-29)

| Command | Result |
|---|---|
| `mvn -q -DskipTests package -am -pl bigt-ai-core,bigt-ai-servercore` | exit 0 after the worker fixes to `StakeService`/test import |
| `mvn -B -pl bigt-ai-servercore -am test -Dtest=SnapshotCommitmentServiceTest,SlotServiceSnapshotCommitmentTest,BeaconSnapshotCommitmentValidationTest,SnapshotStateCollectorCanonicalTest` | exit 0, 46 tests (27 canonical + 9 commitment service + 6 validation + 4 slot proposal), 0 failures |
| `mvn -B -pl bigt-ai-servercore -am test -Dtest='Slot*Test,Casper*Test,Stake*Test,Beacon*Test,Snapshot*Test'` | exit 0, 257 tests, 0 failures |
| `helper/check-layer-deps.sh` | exit 0 (`layer-dependency guard: OK`) |
| `mvn -B -pl bigt-ai-servercore -am test -Dtest=SnapshotCommitmentDbTest,SnapshotCommitmentServiceTest,SlotServiceSnapshotCommitmentTest,BeaconSnapshotCommitmentValidationTest` | exit 0, 20 tests (1 real-PostgreSQL `SnapshotCommitmentDbTest` + 9 + 4 + 6), 0 failures. The new DB test was added after the detached full verify and touches test code only; it was run targeted and the layer guard was re-run. |
| `SnapshotCommitmentDbTest` real-PostgreSQL parity | builds two independent scratch PostgreSQL stores with a 24-beacon chain, verifies the default provider equals independent `SnapshotComputation` on both stores, checks stored/candidate selector and proposal assignment parity, checks a different checkpoint changes the commitment, checks missing state defers with `TransientCheckException`, and runs `LocalFloorService.computeAndAdvance` |

### Follow-up: live serving scheduling, bounded root cache and populated module DB coverage

- Serving registration/scheduling: `LocalFloorService` now returns the single
  computed `SnapshotComputation.Result` alongside the committed local floor
  (`computeAndAdvanceWithResult`). `LocalFloorAdvanceHook` builds
  `SnapshotServingSource.fromComputation(result)` from that same result and
  registers it through `SnapshotRuntimeService.onFloorIndexed` (or an explicit
  registrar seam) after the floor commit; registration/build failures are
  logged and never roll back or lose the committed floor. A production
  startup rebuild path (`SnapshotServingSourceRebuilder`) is wired through
  `SnapshotRuntimeBootstrap`/`SnapshotRuntimeCoordinator` to rebuild serving
  state from a persisted verified floor. Defaults stay opt-in/safe:
  `snapshot.enabled=false`, local floor compute requires
  `snapshot.localFloorAdvanceEnabled=true`, and serving registration/rebuild
  additionally requires `snapshot.enabled=true` (startup rebuild also requires
  `recoverOnStartup=true`). Locally computed serving sources currently carry
  an empty manifest and null QC (no signing authority path); the rebuild/live
  serving path has not been exercised against real PostgreSQL + P2P peers.
- Bounded root cache / practical incremental reuse: new `SnapshotRootCache`
  provides configurable bounded LRU entries/bytes with single-flight
  computation, fail-closed dirty/invalidation boundaries
  (`invalidateAll`/`invalidateCheckpoint`/`invalidateAtOrBelowChainlength`/
  `invalidateFromChainlength`/`invalidateOnUnconfirmFrom`) and
  content-addressed per-module SMT root/chunk/manifest reuse keyed by module
  name/version/canonical sorted-leaf digest. `SnapshotComputation` gained an
  optional `BodyBuilder` seam whose default path is byte-identical.
  `SnapshotCommitmentService`'s default provider now uses the shared cache,
  and live post-commit unconfirm/reorg invalidation is wired through
  `ServiceVerifyReward.deferredMempoolAction` (earliest unwind chainlength,
  conservative `invalidateAll` when position is unavailable) plus the legacy
  `BlockStoreService.unconfirmDo` path. Reuse granularity is the full immutable
  `SnapshotComputation.Result` per finalized checkpoint and per-module SMT
  artifacts for unchanged module leaf sets; leaf collection, lookback,
  validator, finality and floor derivation still run per checkpoint. There is
  still no persisted/patchable mutation-incremental authenticated tree across
  confirm/unconfirm state mutations.
- Populated real-PostgreSQL fixture: `SnapshotCommitmentDbTest` now creates
  the 7 module tables a bare core store does not (`contractevent`,
  `contracteventcancel`, `contractresult`, `evm_receipt`, `orderresult`,
  `security_snapshot`, `security_entitlement`) and populates representative
  Include rows in those plus `orders`, `matching`, `userdata`, `stake_bonds`,
  `stake_bond_burns` and canonical mutable `pos_state:ordersettle`. Controls
  cover node-local `transactionstatus`, node-local `pos_state:duty`, excluded
  `confirmed` columns and unconfirmed side-branch Include rows. The test
  verifies provider parity with independent `SnapshotComputation` on two
  scratch stores, determinism, Include-row mutation sensitivity, node-local/
  excluded/side-branch invariance, stored selector parity and cleanup-residue
  independence.

#### Targeted test evidence (remaining gaps)

| Command | Result |
|---|---|
| `mvn -q -DskipTests package -am -pl bigt-ai-core,bigt-ai-servercore` | exit 0 |
| `mvn -B -pl bigt-ai-servercore -am test -Dtest='SnapshotRootCacheTest,SnapshotServingSourceRebuilderTest,LocalFloorAdvanceHookTest,SnapshotRuntimeBootstrapTest,SnapshotRuntimeCoordinatorTest,SnapshotCommitmentDbTest,SnapshotCommitmentServiceTest,SlotServiceSnapshotCommitmentTest,BeaconSnapshotCommitmentValidationTest,SnapshotComputationTest,SnapshotStateRootParityDbTest,LocalFloorServiceTest,ServiceVerifyRewardRetryableTest'` | exit 0, 88 tests, 0 failures (includes 11 `SnapshotRootCacheTest`, 4 `SnapshotServingSourceRebuilderTest`, 11 `LocalFloorAdvanceHookTest`, 10 `SnapshotRuntimeBootstrapTest`, 12 `SnapshotRuntimeCoordinatorTest`, 2 `SnapshotCommitmentDbTest`) |
| `helper/check-layer-deps.sh` | exit 0 (`layer-dependency guard: OK`) |

### Follow-up: signed serving credentials, persisted root cache and L1 store provider

- Operator out-of-band serving credentials: new `SnapshotServingCredentials`
  loads/validates a signed `ModuleSelectionManifest` and `SnapshotQC` from
  `snapshot.serving.manifestPath`/`snapshot.serving.qcPath` (or inline
  `snapshot.serving.manifestBase64`/`qcBase64`), returning `ABSENT`/`VALID`/
  `REFUSED` without throwing. Manifest validation checks the cap, canonical
  re-encode equality, ML-DSA-87 signature against the genesis-pinned
  `moduleSetAuthorityPubkey`, chain/era/genesis/parameters/schema/rule/module
  selection/coverage equality with the computed body; QC validation checks the
  cap, canonical equality, body/commitment/checkpoint binding, validator-set
  reconstruction/equality and full `SnapshotVoteCodec.verify` (signatures,
  bitmap, strict supermajority). `LocalFloorAdvanceHook` and
  `SnapshotServingSourceRebuilder` attach valid bytes to
  `SnapshotServingSource.fromComputation(result, manifest, qc)`, preserve
  absent-credential behavior and fail closed when configured credentials are
  refused. No authority private key field exists in node config; operator
  tooling to generate the signed files and operational docs for these
  properties are not included. QC verification uses the computed validator set
  or an explicit override seam; automatic lookup of a persisted
  `TrustAnchorCodec.TrustAnchor` validator set is not wired.
- Persisted root cache: new `SnapshotRootCachePersistence` stores finalized
  snapshot bodies and content-addressed per-module SMT artifacts in one
  node-local `settings` row (`snaprootcache`, the same non-consensus mechanism
  as the Kafka offset marker; no `pos_state`, coverage-manifest or state-root
  change). Defaults: 16 bodies/16 MiB total and 64 module artifacts/16 MiB
  module bytes; oldest bodies evict and unreferenced modules prune. The
  single-row upsert is the atomic write boundary; bundle SHA-256, magic,
  version, parameter/key context, chunk hashes, canonical chunking, manifests,
  leaf-set digests and state roots are validated on load, and corrupt or
  mismatched bundles are never served (the row is cleared). Startup restore is
  wired into `SnapshotRuntimeBootstrap` only when snapshot runtime is enabled
  or explicitly wired; shutdown detaches the shared backing. Invalidation
  deletes affected persisted bodies and prunes unreferenced modules on all
  `SnapshotRootCache` invalidation boundaries; module artifacts are pure
  functions of the leaf set and survive reorgs. Cross-restart reuse covers
  finalized bodies/commitments and unchanged module SMT artifacts, but leaf
  collection, lookback/validator derivation, floor assembly and full
  `SnapshotComputation.Result` reconstruction still run per checkpoint: there
  is still no persisted mutation-incremental authenticated tree across
  confirm/unconfirm state mutations.
- L1 shared-store provider: L1 is single-database per node (`StoreService`
  wraps one shared dataSource connection; `OrderPostgreSQLFullBlockStore` and
  `ContractPostgreSQLFullBlockStore` both extend `ContractStoreBase` ->
  `PostgreSQLFullBlockStore` and hold all order/contract/security/stake/core
  tables in that one DB; payment/social use the same generic store).
  `L1SharedSnapshotRuntimeStoreProvider` (Spring bean scanned by order and
  contract runtimes) therefore enumerates exactly one
  `PostgreSQLSnapshotImportStore` named `core`, failing closed for null/non-PG
  stores or opener failures and remaining idempotent without duplicate core
  application. If L1 later splits module databases the provider must be
  extended; `PostgreSQLSnapshotImportStore` still has no table-domain
  `LiveDomainWriter` registrations for L1 (unknown domains fail closed).
- Real PostgreSQL fixture: `SnapshotCommitmentDbTest` gained an
  on-ancestry included `stake_deposits` row (deterministic STAKE block
  confirmed at position 10, `C|`/`E|` ancestry folds, full schema columns with
  deliberately non-canonical raw lifecycle flags) and verifies inclusion count,
  commitment sensitivity/determinism, canonicalized flags ignored, and
  off-ancestry row exclusion.

#### Targeted test evidence (signed credentials, persisted cache, L1 provider)

| Command | Result |
|---|---|
| `mvn -q -DskipTests package -am -pl bigt-ai-core,bigt-ai-servercore,l1-order-server` and `mvn -q -DskipTests -Pcontract -pl l1-contract-server -am package` | exit 0 |
| `mvn -B -pl bigt-ai-servercore -am test -Dtest='SnapshotServingCredentialsTest,SnapshotRootCachePersistenceTest,SnapshotRuntimeBootstrapRootCacheTest,SnapshotRootCacheTest,SnapshotRuntimeBootstrapTest,SnapshotRuntimeCoordinatorTest,LocalFloorAdvanceHookTest,SnapshotServingSourceRebuilderTest,SnapshotCommitmentDbTest,SnapshotCommitmentServiceTest,SnapshotServingLifecycleTest,SnapshotP2PHandlerTest,SnapshotComputationTest,LocalFloorServiceTest'` | exit 0, 112 tests, 0 failures (7 credentials, 12 persistence, 3 bootstrap root-cache, 3 commitment DB) |
| `mvn -B -pl l1-order-server -am test -Dtest='L1SharedSnapshotRuntimeStoreProviderTest,OrderOmittedReferenceSummaryTest,OrderMatchStoreFactoryTest'` | exit 0, 9 tests, 0 failures |
| `helper/check-layer-deps.sh` | exit 0 (`layer-dependency guard: OK`) |

### Follow-up: generic A.8 table-domain snapshot import writers

- `PostgreSQLSnapshotImportStore.swapStaged` previously handled only
  `pos_state:<service>` domains and failed closed on every table domain, so a
  real snapshot import could not apply table rows. New
  `SnapshotTableDomainWriter` strictly decodes canonical A.8 table-domain
  staged rows using `CoverageEntries`/`StateRows` metadata and applies
  delete/replace/insert operations inside the same swap transaction. Supported
  Include/Mixed table domains cover all 26 non-container entries (`anchor`,
  `blocks`, `contractevent`, `contracteventcancel`, `contractresult`,
  `evm_receipt`, `matching`, `multisign`, `multisignaddress`, `ordercancel`,
  `orderresult`, `orders`, `outputs`, `outputsmulti`, `paymultisign`,
  `paymultisignaddress`, `security_entitlement`, `security_snapshot`,
  `spend_index`, `stake_bond_burns`, `stake_bonds`, `stake_deposits`, `tokens`,
  `txreward`, `userdata`, `vault`).
- Fail-closed decoding rejects unknown domains, absent live tables, unaccounted
  physical columns, trailing bytes, malformed/non-canonical UTF-8 text,
  non-canonical decimal/BigInteger encodings, bad nullable presence tags,
  malformed keys, malformed `ROW_HASH` key/value pairs and duplicate decoded
  keys; the whole swap pre-validates every domain before any live mutation and
  writes the apply marker only after all replacements succeed. `ROW_HASH`
  tables (`matching`, `multisignaddress`, `paymultisignaddress`, `userdata`)
  are handled explicitly; serial `id` columns are omitted only when the DB has
  a default/identity; `stake_deposits.pubkey_md5` is derived canonically.
- Excluded-column rules are explicit and justified (no consensus state
  invented): `confirmed = true` for the confirmed-flag tables, `blocks.block =
  empty` (pruned-body marker)/`solid = 2`/`chainlengthlastupdate = 0`/
  `inserttime = 0`, `outputs.spendpending = false` with null pending fields,
  `evm_receipt.inserttime`/`orderresult.inserttime`/`security_snapshot.createdtime`
  = 0, and serial ids omitted. Any NOT NULL excluded column with no justified
  rule fails closed. `snapshot_staging`/`snapshot_apply_state` and
  `pos_state:` behavior are unchanged.
- Tests: `SnapshotImportTableSwapDbTest` 6/6 passed (real PostgreSQL swap of
  `blocks`, `outputs`, `orders`, `contractevent`, `userdata`, `stake_deposits`
  and `pos_state:demo`; idempotent rerun; unknown domain, trailing bytes,
  non-canonical BIGINT, bad ROW_HASH key and extra NOT NULL column fail with
  sentinels and marker unchanged). Targeted import/collector suite: 60 tests,
  0 failures. `mvn -q -DskipTests package -am -pl bigt-ai-core,bigt-ai-servercore`
  passed; `helper/check-layer-deps.sh` OK.

### Follow-up: credential tooling/trust anchor, real-DB end-to-end sync and import fixes

- Operator credential tooling: new `SnapshotServingCredentialTool` plus
  `helper/snapshot/snapshot-serving-credentials.sh` provide operator-only
  `manifest` and `qc` commands. They read the authority/validator private keys
  only from explicit operator-supplied files, zero key material after use,
  refuse invalid/missing inputs, never log or persist private keys, write
  canonical bytes atomically and are never invoked by node startup.
- Trust-anchor-pinned QC validation: `SnapshotRuntimeSettings` adds
  `snapshot.serving.trustAnchorPath`/`trustAnchorBase64` (no private key in
  node config). `SnapshotServingCredentials` validates a canonical
  `TrustAnchor` (R3/R16: sorted unique raw validator pubkeys, <=1024,
  validator-set-root recomputation, exact `C == A` body/checkpoint/parameters
  binding) and verifies the serving QC against the anchor's pinned validator
  set when configured; missing/bad/mismatched anchor fails closed, and the
  computed-validator-set behavior is preserved when no anchor is configured.
  The operator tool does not generate TrustAnchor files.
- Real-PostgreSQL end-to-end test: `SnapshotSyncDbTest` (DB-optional) builds
  real source/target scratch stores with a deterministic finalized chain and
  populated Include tables, computes real `SnapshotComputation`/
  `SnapshotServingSource` artifacts, signs manifest/QC/anchor fixtures with
  ML-DSA test keys, and drives `SnapshotSyncService`/`SnapshotImportCoordinator`
  through verify/stage/commit/swap. It verifies floor/membership/anchor/
  terminator/marker/readiness/serving, imported table and pos_state rows,
  idempotent rerun/recovery, and negative bad-QC/wrong-authority/tampered-
  chunk refusals with the target untouched.
- Main-source fixes found by that test: (a) `PostgreSQLSnapshotImportStore`
  now decodes the canonical nullable BYTEA framing of `pos_state:<service>`
  leaf values into the live raw `pos_state.value` (or SQL NULL) instead of
  writing the framed bytes verbatim; existing import DB tests were updated to
  stage canonical framed values. (b) `SnapshotSyncService` now accepts A.8
  Include/Mixed `pos_state:` leaf domains belonging to the `lookback` module
  (`brfact`, `posvalidators`, `refout`, `slotmap`) alongside the synthetic
  lookback codec leaves, so a real snapshot with windowed `brfact` rows
  verifies instead of refusing the lookback module.

#### Targeted test evidence (credential tooling, trust anchor, real-DB e2e)

| Command | Result |
|---|---|
| `mvn -q -DskipTests package -am -pl bigt-ai-core,bigt-ai-servercore` | exit 0 |
| `mvn -B -pl bigt-ai-servercore -am test -Dtest='SnapshotSyncDbTest,SnapshotImportTableSwapDbTest,SnapshotImportStoreDbTest,SnapshotSyncServiceTest,SnapshotServingCredentialsTest,SnapshotServingCredentialToolTest,SnapshotRootCachePersistenceTest,SnapshotRuntimeBootstrapRootCacheTest,SnapshotServingSourceRebuilderTest,LocalFloorAdvanceHookTest,SnapshotRuntimeBootstrapTest,SnapshotRuntimeCoordinatorTest'` | exit 0, 90 tests, 0 failures (2 e2e DB, 6 table swap, 1 import store DB, 18 sync service, 8 credentials, 3 credential tool, 12 persistence, 3 bootstrap cache, 4 rebuilder, 11 floor hook, 10 bootstrap, 12 coordinator) |
| `helper/check-layer-deps.sh` | exit 0 (`layer-dependency guard: OK`) |

### Follow-up: canonical floor-aware security reads and action visibility

- Gap 4's remaining local `blocks.confirmed` security reads are replaced by a
  shared `CanonicalSecurityRowFilter` used by `SecurityQueryService`
  (`actions`/`action`/`claims`) and `SecurityActionSupport`
  (`confirmedAction`/`latestConfirmedAction`/`isNullifierUsed`). A security
  `userdata` row is included when its owning block is canonically confirmed on
  the current branch, when it is queued for confirmation in the current
  confirm pass (preserving same-pass duplicate sequence/nullifier prevention),
  or when its owning block is pruned/absent at or below a verified snapshot
  floor and its canonical `userdata` ROW_HASH leaf matches the verified floor
  membership image (floor/terminator/membership/image agreement is checked;
  mismatches or unreadable state defer/fail closed with the canonical
  pruned/deferred errors). Unconfirmed, side-branch and orphan rows are
  excluded; rows below a retained prune floor without a verified floor proof
  raise `PrunedHistoryException` instead of silently disappearing.
- Tests: new/updated `SecurityQueryServiceTest` (7), `SecurityActionSupportTest`
  (8), `SecurityHandlerTest` (9), `SecuritySnapshotStoreDbTest` (1) and
  `OrderMatchDispatcherPredictionTest` (7): 32 tests, 0 failures; package
  compile for core/servercore/order and the layer guard pass. Full verify
  `SecurityClaimPayChainlengthZeroDbTest` required its fixture to seed a
  canonical confirmed action beacon (not only `blocks.confirmed`); the updated
  fixture passes, and the full clean verify is recorded above.

### Follow-up: review-fix closure (commit `be27e87ec`)

- **Chain-parameter floor verification (P0-1):** `SnapshotFloorAssembler`,
  `SnapshotComputation`, `SnapshotFloorVerifier`, `SnapshotImportCoordinator`,
  `SnapshotSyncService` and startup wiring now carry the configured
  `slotsPerEpoch` instead of pinning the 8-slot baseline; floor assembly
  records the chain-derived anchor, import verifies with the configured value,
  and mismatches are refused. Tests cover 8, 32, 6 and mismatch rejection.
- **Canonical floorterm rows (P0-2):** `SnapshotComputation` persists the
  windowed `B|/C|/E|` rows as an authenticated `lookback:floorterm` leaf in the
  snapshot body; `SnapshotSyncService` imports the verified rows into the
  `floor_<C>` terminator instead of empty lists; `SnapshotFloorVerifier`
  validates window bounds, epoch derivation, strict canonical ordering,
  duplicate identity and verifies header round-trip; `SnapshotSyncDbTest`
  compares imported and locally computed terminator bytes and compares a
  floor-prefixed fold at a later checkpoint against the full-node fold.
- **Floor membership routing (P0-3):** `SnapshotStateCollector` routes an
  owner with no retained header, or an owner at/below the floor, through
  `FloorCheck` when a verified floor exists; tests cover matching, absent and
  value-mismatch leaves with a complete floor fold.
- **Empty modules/domains (P0-4/P1-5):** zero-leaf selected modules are
  canonical (`EMPTY_ROOT`, empty manifest root, `chunkCount=0`) through
  computation, serving, sync, floor assembly/verification and import;
  `PostgreSQLSnapshotImportStore.swapStaged` clears every source-empty
  Include table and `pos_state:<service>` domain for the store. End-to-end
  tests cover a zero-leaf `bridge` module in real PostgreSQL sync at 8 and 32
  slots and a zero-leaf module in the in-memory sync test.
- **Unconfigured commitment / QC / reset docs (P1-6/P2-7/P2-8):**
  `ServiceBaseCheck` requires a ZERO snapshot commitment when no module-set
  authority is configured; `SnapshotVoteCodec` enforces canonical QC encoding
  in verify/sync; `helper/prod/l0-reset.md` documents snapshot runtime
  disablement and serving credential regeneration for a fresh genesis.
- **Latest review closure:** `txreward` prev-link validation accepts a known
  ancestry position at/below the floor (`chainlengthOfOnAncestry(prev) ==
  cl - 1`) and defers only when the position is truly unknown, unblocking
  snapshot computation after a floor; `SnapshotSyncDbTest` exercises 8 and 32
  slots in PostgreSQL (80-beacon fixture, checkpoint 16/64) and asserts a
  zero-leaf module plus post-import fold parity at beacon 80;
  `SnapshotSyncServiceTest` covers zero-leaf modules at 8 and 32 slots;
  `lookback:floorterm` and `SnapshotRecords.FloorTerminator.EventRow`
  canonicalize null event amounts to zero, reject the non-canonical null
  amount on decode, and the verifier enforces canonical terminator round-trip.
- Targeted evidence: `SnapshotStateCollectorTest` (10 tests),
  `SnapshotSyncServiceTest` (21 tests), `SnapshotSyncDbTest` (3 real-PostgreSQL
  runs at 8/32 slots including the zero-leaf and later-fold parity checks),
  `LookbackCodecTest`, `SnapshotRecordsTest`, `SnapshotFloorVerifierTest`,
  `mvn -q -DskipTests package`, `helper/check-layer-deps.sh` and full
  `mvn -B verify` (exit 0, `BUILD SUCCESS`, 35:22 min, 795 unique test
  classes, all 8 modules SUCCESS; log
  `/tmp/jcui/mvn-verify-final14.log`).

### Follow-up: floor-baseline secondary reference closure (commit `2a576d0d3`)

- **Secondary owner references (High):** `normalizeSpent`,
  `spendIndexPredicate`, `stakeBondBurnsPredicate`, `stakeBondsPredicate` and
  `securityEntitlementPredicate` no longer turn a verified floor-baseline
  (`FLOOR_BASELINE`) spender/burner/claim reference into `DEFER` before
  `floorCheck`. They preserve the canonical stored `spent`/`spenderblockhash`,
  `burned_at`/`burned_by`, `claimed`/`claimblockhash`/`claimtxhash` fields and
  return `FLOOR` so the verified floor membership image validates the leaf
  (matching leaf included, absent leaf excluded, mismatching value deferred).
  A reference on retained ancestry above the floor is a proven post-floor
  transition and is included directly (`INCLUDE`), so a pre-floor row whose
  mutable field changed above the floor does not defer against the at-F value.
- **`txreward` prev position (Medium):** `txrewardPredicate` now returns
  `EXCLUDE` when `chainlengthOfOnAncestry(prev)` is known but is not
  `cl - 1`, and keeps `DEFER` only when the position is genuinely unknown
  (`prevCl == null`).
- **Tests:** `SnapshotStateCollectorTest` gains four tests: floor membership
  handling for spent outputs and `spend_index` (including an absent floor leaf
  and a post-floor spend), burned `stake_bonds`/`stake_bond_burns` rows (floor
  membership, post-floor burn, absent leaf), claimed `security_entitlement`
  rows (floor membership, post-floor claim, absent leaf), and `txreward` known
  non-matching (`EXCLUDE`), unknown (`DEFER`) and valid previous-member rows.
- Targeted evidence: `SnapshotStateCollectorTest` (14 tests),
  `SnapshotStateCollectorCanonicalTest` (27 tests) plus the snapshot
  computation/sync/import/DB-parity set (135 tests at 0 failures), `mvn -q
  -DskipTests package`, `helper/check-layer-deps.sh` and full
  `mvn -B verify` (exit 0, `BUILD SUCCESS`, 37:23 min, 795 unique test
  classes, all 8 modules SUCCESS; log
  `/goal-home/.jcode/scratch/mvn-verify-final15.log`).

### Follow-up: floor-baseline `pos_state` services and vault release (commit `63109763a`)

- **Floor-baseline `pos_state` service references (High):**
  `ServiceDecision` now distinguishes `FLOOR` (verified floor baseline) and
  `POST_FLOOR` (proven transition from a reference on retained ancestry above
  the floor). `serviceDecisionFromOwner` maps `FLOOR_BASELINE` to `FLOOR`
  instead of `DEFER`; `combine` yields `POST_FLOOR` when one owner is
  floor-baseline and another is above the floor; `toRowDecision` routes
  `FLOOR` through `processPosState`/`floorCheck` and `POST_FLOOR` to
  `INCLUDE`. `brfact`, `postx`, `slotmap`, `bridge_confirm`, `refout`,
  `stakeact`/`stakeconf`, `ownerHashRow`/`ordersettle`/`pospreimg`,
  `posvalidators`, `pos` and the leak/withdraw paths preserve the canonical
  key/value bytes and keep `DEFER` only for genuinely unknown ancestry.
  `brfact`, `slotmap`, `bondrel_` and block-keyed leak rows use
  `chainlengthForBlock` so an in-window floor baseline reaches floor
  membership instead of requiring a retained header; `posvalidators` returns
  `FLOOR` before deriving the epoch boundary; explicit boundary/freeze leak
  references resolve floor membership before canonical leak derivation; and
  withdraw release epochs distinguish on-ancestry, floor-baseline and
  deferred `relb_` markers so `rel_` rows resolve through floor membership or
  an above-floor release transition.
- **Post-floor vault release (High):** `VaultReleaseIndex` records releases
  proven on retained ancestry above the verified floor
  (`releasedAboveFloorRefs`). `vaultPredicate` now includes a floor-baseline
  vault row with an above-floor `VaultReleaseInfo` as a `spent=true`
  post-floor transition (`INCLUDE`) instead of routing it through
  `floorCheck` against the stale at-floor `spent=false` image; pre-floor
  releases still preserve the stored baseline flag and pass through
  `floorCheck`.
- **Tests:** `SnapshotStateCollectorTest` gains a combined floor test covering
  `brfact`, `postx` (floor baseline, above-floor marker and mixed
  floor+above transition), `slotmap`, `bridge_confirm`, leak boundary rows and
  every withdraw prefix for floor-baseline, above-floor and absent floor
  leaves. `SnapshotStateCollectorCanonicalTest` gains a floor-baseline vault
  leaf `spent=false` plus an above-floor `VaultReleaseInfo` block test.
- Targeted evidence: `SnapshotStateCollectorTest` (15 tests, 0 failures),
  `SnapshotStateCollectorCanonicalTest` (28 tests, 0 failures), `mvn -q
  -DskipTests package` (exit 0), `helper/check-layer-deps.sh` (OK). Full
  `mvn -B verify` on committed tree `63109763a` ran twice: both runs passed
  `bigt-ai`, `bigt-ai-core`, `bigt-ai-servercore`, `bigt-ai-bridge`,
  `layer0-server`, `l1-order-server` and `l1-payment-server`, and both failed
  only on the pre-existing `l1-social-server` `UserdataL1Test.testSaveUserDataWithECKey`
  NPE under full-build load (`contactInfo1` null before the async userdata
  save settles). The isolated test and the standalone
  `mvn -B verify -rf :l1-social-server` after `mvn -q -DskipTests install`
  pass all 66 `l1-social-server` tests. Logs: `logs/mvn-verify-final16.log`,
  `logs/mvn-verify-final17.log`,
  `logs/mvn-verify-final17-social-resume.log`.

### Follow-up: pre-floor stake generation resolution from floor baseline (commit `60366a16d`)

- **Above-floor `slashout` with a pre-floor generation (High):**
  `SnapshotCanonicalPosRules.slashOutcomeGeneration` no longer returns a
  `FLOOR` row decision for a pre-floor generation reference, which made
  `SnapshotStateCollector` validate the newly created above-floor outcome leaf
  against the floor image and drop it. The generation is resolved through the
  new `FloorBaselineStakeResolver`: the validator's `stake_deposits` row must
  authenticate its at-floor baseline leaf against the verified floor
  membership image and name the same generation pubkey/credentials/tx hash.
  Authenticated pre-floor stake records are passed as a fallback to
  `StakeService.canonicalSlashOutcome`, so exact seized/penalty replay works
  when the old STAKE body/facts are pruned. Missing, mismatched or tampered
  baselines fail closed with an explicit defer instead of an exclusion.
- **Above-floor `posexit`/`posslash` branch rows for pre-window stakes
  (High):** `SnapshotCanonicalPosRules.slashOrExit` resolves the expected
  generation from the same authenticated floor-baseline stake row when the
  windowed branch fold has no accepted STAKE generation, and keeps a genuine
  above-floor branch row instead of classifying it off-ancestry solely
  because the origin stake predates `W_confirmed`.
- **Floor-baseline `stake_deposits` lifecycle authentication (High):**
  `SnapshotStateCollector` authenticates the at-floor baseline leaf for every
  `FLOOR` owner before emitting a changed leaf. It derives baseline lifecycle
  candidates from retained windowed events at/below the floor (plus a
  stripped-stored candidate for pre-window offences), requires an exact floor
  membership value-hash match, returns `FLOOR` only when the canonical leaf
  still equals that baseline, includes proven above-floor exit/slash
  transitions, defers on a real baseline/value mismatch and excludes absent
  keys. This applies both to in-window STAKE generations and to the
  `gens.isEmpty()` pre-window branch.
- **Tests:** `SnapshotStateCollectorCanonicalTest` gains
  `slashoutAboveFloorOldStakeGenerationResolvesFromFloorBaseline`,
  `branchExitAndSlashAboveFloorOldStakeResolveFromFloorBaseline` and
  `stakeInFloorWindowWithAboveFloorExitDoesNotDeferAndMatchesFullNode`:
  an old stake outside the floor window with an above-floor applied slashout
  and branch exit/slash, plus a floor 4900 / stake 4800 in-window stake with an
  above-floor exit. Each compares full-node and floor-node row leaves and adds
  a tampered-baseline negative asserting deferral rather than inclusion.
- **Targeted evidence:** `SnapshotStateCollectorCanonicalTest` (34 tests, 0
  failures), the snapshot collector/computation/import/floor/sync/DB suite
  (127 test methods across 14 classes at 0 failures, including
  `SnapshotSyncDbTest` 3, `SnapshotCommitmentDbTest` 3,
  `SnapshotStateRootParityDbTest` 1 and `SnapshotStateCollectorDbTest` 2),
  `mvn -q -DskipTests package` (exit 0) and
  `helper/check-layer-deps.sh` (exit 0, `layer-dependency guard: OK`). The
  targeted suite intentionally compares row leaves without the fixture's
  finality-dependent `pos_state:randao`/`pos_state:fee` singletons, which a
  vote-less unit fixture cannot derive identically for full vs floor folds.
  Full `mvn -B verify` on committed tree `60366a16d` passed in 35:34 min
  (`BUILD SUCCESS`, 806 test-run records / 7008 tests, 0 failures, 0 errors,
  52 skipped, 795 unique test classes, all 8 modules SUCCESS; log
  `logs/mvn-verify-final19.log`, `mvn-verify.exit`).

### Follow-up: above-floor stake top-ups and genesis-seed floor rows (commit `67880e6c1`)

- **Above-floor stake top-ups on floor baselines (High):**
  `SnapshotStateCollector` now reconstructs the pre-top-up floor baseline
  amount for every floor-baseline `stake_deposits` candidate by subtracting
  the proven above-floor `S` top-up amounts from the live row, then requires
  that reconstructed baseline leaf to match the verified floor membership
  image. The updated leaf keeps the origin `blockhash`/`txhash`/`activation`
  identity, so the emitted `stake_deposits` leaf matches a full node, the
  slashout generation resolves against the authenticated origin baseline
  (using the stored total amount for exact seized/penalty replay), and the
  same validator's above-floor branch rows resolve to the origin generation.
  `SnapshotCanonicalPosRules.slashOrExit` maps a floor-fold top-up generation
  back to the authenticated origin baseline generation when the baseline is
  active and no earlier above-floor exit/slash ended it. Unreadable top-up
  facts, malformed baseline amounts and tampered present floor leaves fail
  closed with explicit defers; pubkeys absent from floor membership and
  above-floor stake generations resolve as absent baselines instead of
  deferring.
- **Genesis-seed floor baseline rows (Medium):** `resolveFloorBaselineStake`
  recognizes an unreplaced genesis seed (`StakeService.isGenesisSeed`: null
  blockhash with the synthetic seed-marker tx hash) as a seed identity and
  reports no bonded floor baseline, so `slashOrExit`'s configured-seed
  generation fallback (`Sha256Hash.of(pubkey)`) runs on floor nodes exactly as
  on full nodes.
- **Tests:** `SnapshotStateCollectorCanonicalTest` gains
  `aboveFloorStakeTopUpAuthenticatesFloorBaselineAndMatchesFullNode`
  (in-window and pre-window origin stakes topped up above the floor, with the
  updated leaf, applied slashout and above-floor `posslash` branch row
  compared between full and floor nodes) and
  `unreplacedGenesisSeedBranchRowDoesNotDeferOnFloorNode` (real seed
  `stake_deposits` row, seed-less floor membership image and above-floor
  `posexit`/`posslash` branch rows carrying the synthetic seed generation).
- **Targeted evidence:** `SnapshotStateCollectorCanonicalTest` (36 tests, 0
  failures), the combined snapshot/collector/import/sync/parity DB suite
  (129 tests across 14 classes, 0 failures, including
  `SnapshotStateCollectorDbTest` 2, `SnapshotSyncDbTest` 3,
  `SnapshotCommitmentDbTest` 3 and `SnapshotStateRootParityDbTest`),
  `mvn -q -DskipTests package` (exit 0), `helper/check-layer-deps.sh`
  (`layer-dependency guard: OK`) and full `mvn -B verify` on committed tree
  `67880e6c1` (exit 0, `BUILD SUCCESS`, 39:02 min, 3506 tests, 0 failures,
  0 errors, 27 skipped, all 8 modules SUCCESS; log
  `logs/mvn-verify-final20.log`, `mvn-verify.exit`).

### Follow-up: above-floor inactivity-leak floor baselines (commit `02384b345`)

- **Above-floor inactivity-leak reductions on floor baselines (High):**
  `SnapshotStateCollector` now reconstructs a floor-baseline
  `stake_deposits` amount with the applied above-floor inactivity-leak
  reductions in addition to subtracting proven above-floor `S` top-ups
  (`baseline = stored - topUps + leakApplied`). The applied reductions come
  from the canonical `SnapshotCanonicalPosRules.leakEpochOutcome`/
  `leakEpochScheduled` processing outcomes for leak epochs whose canonical
  boundary sits above the verified floor. Unavailable or ambiguous boundaries,
  schedules, processing outcomes and per-pubkey `deltaDeferReasons` fail
  closed with explicit defers. Authenticated baseline candidates compare
  against the reconstructed pre-leak floor leaf, while the emitted stake
  candidate keeps its stored post-leak amount so it matches a full node. The
  floor-baseline `StakeRecord` used by pre-floor slashout generations carries
  the nominal full-generation STAKE amount (`baseline + topUps`) so
  above-floor slashout seized/penalty replay matches the full node.
- **Tests:** `SnapshotStateCollectorCanonicalTest` gains
  `aboveFloorLeakReductionAuthenticatesFloorBaselineAndMatchesFullNode`,
  covering a floor-baseline validator leaked above the floor with and without
  an above-floor top-up and with and without an above-floor slash/`posslash`
  branch row, in-window and pre-window. It asserts no deferrals, matching
  `stake_deposits`/`slashout`/`posslash` leaves and a fail-closed defer when
  the canonical leak delta for the pubkey is unavailable.
- **Targeted evidence:** `SnapshotStateCollectorCanonicalTest` (37 tests, 0
  failures), the combined snapshot/collector/import/sync/parity DB suite (130
  tests across 14 classes, 0 failures, including
  `SnapshotStateCollectorDbTest` 2, `SnapshotSyncDbTest` 3,
  `SnapshotCommitmentDbTest` 3 and `SnapshotStateRootParityDbTest`),
  `mvn -q -DskipTests package` (exit 0), `helper/check-layer-deps.sh`
  (`layer-dependency guard: OK`) and full `mvn -B verify` on committed tree
  `02384b345` (exit 0, `BUILD SUCCESS`, 35:27 min, 3507 tests, 0 failures,
  0 errors, 26 skipped, 795 unique test classes, all 8 modules SUCCESS; log
  `logs/mvn-verify-final21.log`, `mvn-verify.exit`).

### Follow-up: consecutive above-floor leak epoch replay (commit `44780fb6b`)

- **Consecutive above-floor inactivity-leak epochs (High):**
  `CasperService.canonicalLeakDelta` now replays each leak epoch from the
  canonical epoch basis `pre` (the chain-derived active weight at the leak
  boundary) instead of clamping `applied` against the mutable C-tip
  `stake_deposits` row. With several consecutive above-floor leak epochs, the
  old C-tip clamp reduced earlier epochs' recorded `applied` to the final
  post-leak amount, so `SnapshotStateCollector.resolveAboveFloorLeaks`
  under-counted and reconstructed `stored - topUps + leakApplied` above the
  verified floor leaf, deferring the stake row and the pre-floor
  slashout/`posslash` references. Canonical leak bond replay also excludes
  replacement bonds minted by the current or a later leak boundary, so each
  epoch's burn list, bonded total and minted replacement reflect the bond set
  that existed when that leak applied.
- **Tests:** `SnapshotStateCollectorCanonicalTest` gains
  `consecutiveAboveFloorLeakEpochsAuthenticateFloorBaselineAndMatchFullNode`,
  covering three consecutive above-floor leak epochs (32 slots, delays 5/6/7)
  with and without an above-floor top-up and with and without an above-floor
  slash/`posslash` branch row. It asserts each epoch's historical
  `applied`/`minted` delta and single prior-bond burn, no deferral on either
  node, and identical `stake_deposits`/`slashout`/`posslash` leaves between
  the full and floor collectors.
- **Targeted evidence:** `SnapshotStateCollectorCanonicalTest` (38 tests, 0
  failures), the combined snapshot/collector/import/sync/parity plus leak
  replay DB suite (156 tests across 17 classes, 0 failures, including
  `SnapshotStateCollectorDbTest` 2, `SnapshotSyncDbTest` 3,
  `SnapshotCommitmentDbTest` 3, `SnapshotStateRootParityDbTest`, and
  `InactivityLeakReplayTest`/`LeakDeferralOrderTest`/`LeakTopUpSlashTest`),
  `mvn -q -DskipTests package` (exit 0), `helper/check-layer-deps.sh`
  (`layer-dependency guard: OK`) and full `mvn -B verify` on committed tree
  `44780fb6b` (exit 0, `BUILD SUCCESS`, 35:32 min, 3508 tests, 0 failures,
  0 errors, 26 skipped, 795 unique test classes, all 8 modules SUCCESS; log
  `logs/mvn-verify-final22.log`, `mvn-verify.exit`).

### Follow-up: canonical leak boundary transitions and branch-confirmed bonds (commit `527dc1bd2`)

- **Boundary top-up/slash application-time current (High):** `CasperService`
  now replays the canonical STAKE/SLASHING/EXIT transitions confirmed on the
  boundary ancestry between the epoch-end basis bound `(epoch+1)*slots-1`
  and the leak boundary, in the same `(chainlength, blockHash)` order as
  `PosTransitionService` (transitions before the leak at the same
  chainlength). `canonicalLeakDelta` therefore derives the leak's
  application-time current row (for example `A+T` for a boundary-confirmed
  top-up, or the slash-materialized generation amount) while the quadratic
  delta is still computed from the canonical epoch basis `pre`. A boundary
  slash materializes the canonical generation at the confirming beacon's
  parent position, with a branch-confirmed STAKE-bond fallback for pre-floor
  generations.
- **Later top-up bonds excluded from earlier leak boundaries (High):**
  `canonicalLeakBondsAtBoundary` now resolves a STAKE bond's existence with
  the branch-keyed `StakeService.stakeConfirmedOnAncestry(..., boundaryHash,
  boundaryChainlength, ...)` check instead of the legacy single-key
  `stakeConfirmingChainlength` reader. A top-up bond confirmed after an
  earlier leak boundary (production writes only
  `<stakeHash>:<beaconHash>`) can no longer enter that earlier epoch's burn
  list, bonded total, minted replacement or `delta_` record bytes.
- **Tests:** `SnapshotStateCollectorCanonicalTest` gains
  `aboveFloorLeakReplayExcludesTopUpConfirmedAfterEarlierBoundary` (a top-up
  confirmed between leak epochs 5 and 6: epoch 5's exact v4 record excludes
  it while epoch 6 burns both the replacement and top-up bonds) and
  `sameBoundaryLeakTransitionsRecordApplicationTimeCurrentAndFloorBaseline`
  (a boundary-confirmed top-up and a boundary-confirmed slash, each with
  exact `delta_` record bytes and full-vs-floor `stake_deposits`/`slashout`/
  `posslash` parity after pre-window stake trim). The canonical fixture
  `recordConfirmed` now writes the production branch-keyed `stakeconf` row
  for accepted STAKE blocks.
- **Targeted evidence:** `SnapshotStateCollectorCanonicalTest` (40 tests, 0
  failures), the combined snapshot/collector/import/sync/parity plus leak
  replay DB suite (158 tests across 17 classes, 0 failures, including
  `SnapshotStateCollectorDbTest` 2, `SnapshotSyncDbTest` 3,
  `SnapshotCommitmentDbTest` 3, `SnapshotStateRootParityDbTest`, and
  `InactivityLeakReplayTest`/`LeakDeferralOrderTest`/`LeakTopUpSlashTest`),
  `mvn -q -DskipTests package` plus `helper/check-layer-deps.sh`
  (`layer-dependency guard: OK`), and full `mvn -B verify` on committed tree
  `527dc1bd2` (exit 0, `BUILD SUCCESS`, 35:31 min, 3510 tests, 0 failures,
  0 errors, 27 skipped, 796 test classes, all 8 modules SUCCESS; log
  `logs/mvn-verify-final23.log`, `mvn-verify.exit`).

### Follow-up: canonical leak basis identity and pruned bond creation (commit `6edfa2064`)

- **Application-time row from the epoch basis (High):**
  `CasperService.canonicalLeakOutcome` now builds the leak replay row from
  the epoch-basis `StakeRecord` (`activeByPubkey`) and replays the
  same-boundary STAKE/SLASHING/EXIT transitions, instead of seeding it from
  the C-tip `stake_deposits` row. A post-boundary slash/exit flag or a
  replaced seed identity no longer skips a boundary top-up or turns a seed
  replacement into an addition; the `delta_` record bytes match the live
  application-time record.
- **Missing slash outcome fails closed (High):**
  `canonicalLeakDelta` now defers (throws `TransientCheckException`) when a
  boundary slashing transition has no recorded branch outcome
  (`slashAppliedOnBranch` returns `null`) instead of fabricating an applied
  slash from incomplete state. A recorded `noop` remains a skip.
- **Pruned bond creation resolved from branch facts/ledger (High):**
  `bondExistsAtBoundary` resolves a missing creating block from
  `BranchFacts` action/beacon facts, the self-confirmation row written for
  leak replacement bonds (`StakeService.selfStakeConfirmationPosition`) and
  the branch-keyed `stakeconf` ledger. A top-up confirmed after an earlier
  leak boundary can no longer enter that epoch's burn list even when its
  STAKE block is pruned; replacement beacons must sit strictly below and on
  the boundary's reward ancestry; an unresolvable creation kind/confirmation
  defers via `TransientCheckException` instead of admitting the bond.
- **Tests:** `SnapshotStateCollectorCanonicalTest` gains
  `boundaryTopUpReplaysWhenCTipRowIsSlashedOrExiting` (slashed and exiting
  C-tip variants, exact `recordValue` and collector `delta_` inclusion),
  `boundarySeedReplacementReplaysFromBasisNotCTipIdentity` (seed replacement
  exact record bytes and collector inclusion),
  `boundarySlashWithoutRecordedOutcomeDefersInsteadOfApplying` (delta defer
  reason and collector deferral), plus pruned-block and unresolvable-creation
  assertions in `aboveFloorLeakReplayExcludesTopUpConfirmedAfterEarlierBoundary`.
- **Targeted evidence:** `SnapshotStateCollectorCanonicalTest` 43/43 passed;
  the full verify run exercised the real-PostgreSQL snapshot DB suite
  (`SnapshotStateCollectorDbTest` 2/2, `SnapshotStateRootParityDbTest` 1/1,
  `SnapshotImportStoreDbTest` 1/1, `SnapshotImportTableSwapDbTest` 6/6,
  `SnapshotSyncDbTest` 3/3); `mvn -q -DskipTests package` and
  `helper/check-layer-deps.sh` passed; full `mvn -B verify` on committed tree
  `6edfa2064` was SUCCESS through all modules except the pre-existing
  `l1-social-server` `UserdataL1Test.testSaveUserDataWithECKey` NPE flake
  (35:27 min, 3513 tests, 0 failures, 1 error, 26 skipped, 796 per-class
  records/795 unique classes), and the standalone `l1-social-server` rerun
  passed 66/66 (`logs/mvn-verify-final24.log`,
  `logs/mvn-verify-final24-social-resume.log`, `mvn-verify.exit`).

### Follow-up: validator snapshot basis identity and fallback lifecycle (commit `481e74e77`)

- **Encoded validator snapshot identity (High):** `SlotService`
  `encodeValidatorSnapshot` now persists withdrawal credentials, the STAKE tx
  hash (or synthetic genesis-seed marker), the activation epoch and an explicit
  seed flag alongside the election fields; `decodeSnapshot` restores them and
  still accepts legacy 4/5-field rows. The canonical leak replay no longer
  receives a credential-less `activatedEpoch = -1` basis from a frozen
  boundary row, so value-real `delta_` bytes and seed-replacement arithmetic
  match a live apply.
- **Authoritative epoch-basis replay row (High):** `CasperService`
  `canonicalLeakOutcome` walks and derives the boundary ancestry once, builds
  each validator's application-time basis row from the stake generation active
  at the epoch basis bound or the configured/seeded genesis identity, hydrates
  missing legacy immutable fields only from matching identity sources, and
  clears mutable slashed/exiting flags. `canonicalLeakDelta` also starts from a
  plain active basis rather than trusting raw seat columns, so a validator
  slashed/exited after the boundary still receives a same-boundary top-up.
- **Non-snapshot fallback lifecycle (High):** when no boundary snapshot is
  available, `SlotService.seatValidatorsForEpoch` now wraps the ancestry read
  in `chainMembershipCopies`, clearing node-local `slashed`/`exiting` columns
  while preserving immutable identity. Mutated post-boundary fallback identity
  is repaired from the active generation or configured seed configuration.
- **Tests:** `SnapshotStateCollectorCanonicalTest` gains
  `encodedValidatorSnapshotRestoresBasisIdentityForValueRealLeakRecord`,
  `encodedValidatorSnapshotPreservesSeedIdentityForBoundaryReplacement`,
  `fallbackSeatRowClearsPostBoundaryLifecycleFlagsForBoundaryTopUp` and
  `fallbackSeatRowHydratesSeedIdentityReplacedAfterBasis`, all driving
  `SlotService.seatValidatorsForEpoch` and asserting exact `recordValue()`
  bytes and seed-replacement arithmetic.
  `ValidatorSnapshotRevealCommitmentTest` gains
  `legacyFiveFieldBoundarySnapshotStillDecodes` for the backward-compatible
  read.
- **Verification evidence:** `SnapshotStateCollectorCanonicalTest` 47/47,
  `ValidatorSnapshotRevealCommitmentTest` 4/4, targeted snapshot/election/leak
  unit suite 128 tests across 10 classes, PostgreSQL-backed snapshot/leak/fold
  suite 26 tests across 12 classes (including `SnapshotSyncDbTest` 3/3,
  `SnapshotStateCollectorDbTest` 2/2, `SnapshotCommitmentDbTest` 3/3,
  `SnapshotStateRootParityDbTest` 1/1, `ValueRealLeakDigestDbTest` 1/1 and
  `LeakTopUpSlashDbTest` 3/3), 0 failures; `mvn -q -DskipTests package` exit 0;
  `helper/check-layer-deps.sh` `layer-dependency guard: OK`; full
  `mvn -B verify` on committed tree `481e74e77` exit 0, `BUILD SUCCESS`,
  35:34 min, 3518 tests, 0 failures, 0 errors, 27 skipped, 796 test classes,
  all 8 modules SUCCESS (log
  `/goal-home/.jcode/scratch/mvn-verify-leakbasis.log`,
  `mvn-verify.exit`).

## Tests run

Commands in `/home/jcui/git/blockchain` were run across `5dca0a651` and the
follow-up commits listed in this file; each row states the scope it covered.
The final full verify ran on code commit `dfe91d5f9`; the approved consensus
commitment and exact A.7 follow-up ran on code commit `f9885c130`; the
remaining-gap follow-up (serving scheduling/root cache/populated module
fixture) ran on code commit `2a19f0759` with a two-part verification: the first
full run stopped at `layer0-server` on the pre-existing
`ParallelBranchReconcileTest.lowerHashSameChainlengthSiblingIsRefused`
hash-lottery flake (its 64-candidate search can miss a very low marker; it
passed 6/6 on immediate rerun), and the resumed
`mvn -B verify -rf :layer0-server` passed all remaining modules. The latest
full verify (signed serving credentials, persisted root cache and L1 store
provider) ran cleanly in one run on code commit `76a781181`; the generic
table-domain import-writer follow-up ran cleanly in one run on code commit
`103365fc8`; the credential-tooling/trust-anchor/real-DB-e2e and pos_state/
lookback import-fix follow-up ran cleanly in one run on code commit
`bb20d9435`. The canonical floor-aware security visibility follow-up first ran
`mvn -B verify` on `c9827ea46`: all modules through `layer0-server` passed and
the only failure was `SecurityClaimPayChainlengthZeroDbTest`, whose fixture
made an action visible only through the node-local `blocks.confirmed` flag
that the follow-up intentionally stops trusting; the fixture now seeds a
canonical confirmed action beacon in `ef233a353`, and a full `mvn -B verify`
on `ef233a353` ran cleanly in one run. The review-fix closure commit
`be27e87ec` ran cleanly in one full `mvn -B verify` (35:22 min, 795 unique
test classes) with the targeted PostgreSQL-backed sync/collector/codec checks
also passing. The floor-baseline secondary-reference follow-up commit
`2a576d0d3` ran cleanly in one full `mvn -B verify` (37:23 min, 795 unique
test classes) with the collector, canonical, snapshot sync and PostgreSQL
parity tests also passing. The floor-baseline `pos_state`/vault follow-up
`63109763a` ran the full `mvn -B verify` twice (36:45 min and 36:54 min):
all modules through `l1-payment-server` passed in both, and both stopped only
at the pre-existing `l1-social-server` `UserdataL1Test.testSaveUserDataWithECKey`
NPE under full-build load; the isolated test and standalone
`l1-social-server` verify pass 66/66 (logs
`logs/mvn-verify-final16.log`, `logs/mvn-verify-final17.log`,
`logs/mvn-verify-final17-social-resume.log`).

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
| `mvn -q -DskipTests install` (all modules) | exit 0 after P2P/Kafka/canonical follow-up |
| `mvn -q -pl bigt-ai-core test -Dtest='P2PNodeSnapshotTransportTest,P2PNodeTest,StateTreeTest,StateRowsTest,SnapshotRecordsTest,SnapshotWireCodecTest'` | exit 0 (after correcting `StateRowsTest` to the canonical big-endian `i64` offsets and the `u32(1)` length prefix on the zero BigInteger) |
| `mvn -q -pl bigt-ai-servercore test -Dtest='SnapshotP2PHandlerTest,SnapshotSyncServiceTest,SnapshotVoteCollectorTest,KafkaFloorOffsetMarkerTest,BlockServiceKafkaMarkerTest,SnapshotFloorTerminatorDerivationTest,KafkaRecordBoundTest,KafkaFloorReplayGuardTest,SnapshotStateCollectorCanonicalTest,SnapshotStateCollectorTest,SnapshotStateCollectorDbTest,SnapshotStateRootParityDbTest,SnapshotFloorAssemblerTest,SnapshotComputationTest,LookbackStateBuilderTest,ValidatorModuleBuilderTest,SnapshotImportCoordinatorTest'` | exit 0 |
| `helper/check-layer-deps.sh` | exit 0 after P2P/Kafka/canonical follow-up |
| `mvn -B verify` (final integrated run on `18d612e8b`) | exit 0, `BUILD SUCCESS`, 35:53 min, 758 test classes, all 8 modules SUCCESS (see `mvn-verify.exit`; log: `/tmp/mvn-verify-final3.log`) |
| `mvn -q -DskipTests install` (all modules) | exit 0 after P2P/Kafka/prune/RPC/local-floor follow-up |
| `mvn -q -pl bigt-ai-servercore test -Dtest='SnapshotStateCollectorCanonicalTest,SnapshotStateCollectorTest,SnapshotComputationTest,SnapshotFloorAssemblerTest,SnapshotImportCoordinatorTest,SnapshotServingLifecycleTest,SnapshotLiveReadinessTest,SnapshotP2PSyncTransportTest,SnapshotRuntimeCoordinatorTest,LocalFloorServiceTest,HistoryWindowPruneUnitTest,HistoryWindowPruneDbTest,PrunedHistoryContractTest,PrunedHistoryContractFloorPositionTest,PrunedHistoryControllerErrorTest,PrunedHistoryReadRoutesTest,ArchivePreflightReportTest,ConsensusHistoryPreflightArchiveTest,KafkaFloorOffsetMarkerTest,KafkaFloorOffsetTrackerTest,KafkaFloorOffsetBootstrapTest,BlockStreamHandlerFloorOffsetTest'` | exit 0 |
| `mvn -q -pl l1-order-server test -Dtest='OrderTickerPrunedHistoryTest'` | exit 0 |
| `mvn -q -Pcontract -pl l1-contract-server -am test -Dtest='EVMControllerPrunedHistoryTest' -Dsurefire.failIfNoSpecifiedTests=false` | exit 0 (`EVMControllerPrunedHistoryTest`: 3 tests) |
| `helper/check-layer-deps.sh` | exit 0 after P2P/Kafka/prune/RPC/local-floor follow-up |
| `mvn -B verify` (final integrated run on `2f0ff7746`) | exit 0, `BUILD SUCCESS`, 40:37 min, 775 test classes, all 8 modules SUCCESS (see `mvn-verify.exit`; log: `/tmp/mvn-verify-final4.log`) |
| `mvn -q -DskipTests install` (all modules) | exit 0 after startup wiring/exact replay/RPC selector follow-up |
| `mvn -q -pl bigt-ai-servercore test -Dtest='SnapshotStateCollectorCanonicalTest,SnapshotStateCollectorTest,SnapshotComputationTest,SnapshotRuntimeBootstrapTest,LocalFloorAdvanceHookTest,BlockStreamHandlerBootstrapModeTest,BlockStreamHandlerFloorOffsetTest,KafkaFloorOffsetBootstrapTest,SnapshotRuntimeCoordinatorTest,SnapshotServingLifecycleTest,SnapshotLiveReadinessTest,PrunedHistoryReadRoutesTest,PrunedHistoryContractFloorPositionTest,PrunedHistoryContractTest,BridgeBootstrapSupportTest'` | exit 0 |
| `mvn -q -pl l1-order-server,l1-payment-server,l1-social-server test -Dtest='OrderTickerPrunedHistoryTest,BridgeProofPrunedHistoryTest,DispatcherControllerPrunedHistoryTest'` | exit 0 |
| `helper/check-layer-deps.sh` | exit 0 after third follow-up |
| `mvn -B verify` (final integrated run on `dfe91d5f9`) | exit 0, `BUILD SUCCESS`, 33:55 min, 781 test classes, all 8 modules SUCCESS (see `mvn-verify.exit`; log: `/tmp/mvn-verify-final5.log`) |
| `mvn -B verify` (final integrated run on `f9885c130`) | exit 0, `BUILD SUCCESS`, 34:17 min, 783 test classes, all 8 modules SUCCESS (see `mvn-verify.exit`; log: `/tmp/jcui/mvn-verify-final6.log`) |
| `mvn -B verify` (commit `2a19f0759`, first full run) | exit 1 at `layer0-server`: core/servercore/bridge modules SUCCESS, 1 failure in pre-existing `ParallelBranchReconcileTest.lowerHashSameChainlengthSiblingIsRefused` (64-candidate hash-lottery flake: 64 siblings built, no lower hash found; unrelated to snapshot changes); immediate targeted rerun `-pl layer0-server -Dtest=ParallelBranchReconcileTest` passed 6/6 |
| `mvn -B verify -rf :layer0-server` (commit `2a19f0759`, resumed) | exit 0, `BUILD SUCCESS`, 20:18 min, `layer0-server`/`l1-order-server`/`l1-payment-server`/`l1-social-server` all SUCCESS; combined with the first run all 8 modules passed on the same code commit, 786 unique test classes (see `mvn-verify.exit`; logs: `/tmp/jcui/mvn-verify-final7.log`, `/tmp/jcui/mvn-verify-final7b.log`) |
| `mvn -B verify` (commit `76a781181`) | exit 0, `BUILD SUCCESS`, 41:17 min, 790 test classes, all 8 modules SUCCESS (see `mvn-verify.exit`; log: `/tmp/jcui/mvn-verify-final8.log`) |
| `mvn -B verify` (commit `103365fc8`) | exit 0, `BUILD SUCCESS`, 35:08 min, 791 test classes, all 8 modules SUCCESS (see `mvn-verify.exit`; log: `/tmp/jcui/mvn-verify-final9.log`) |
| `mvn -B verify` (commit `bb20d9435`) | exit 0, `BUILD SUCCESS`, 36:41 min, 793 test classes, all 8 modules SUCCESS (see `mvn-verify.exit`; log: `/tmp/jcui/mvn-verify-final10.log`) |
| `mvn -B verify` (commit `c9827ea46`, security visibility follow-up) | exit 1 at `l1-order-server`: `bigt-ai-core`/`bigt-ai-servercore`/`bigt-ai-bridge`/`layer0-server` SUCCESS; 1 failure `SecurityClaimPayChainlengthZeroDbTest` because the fixture seeded only node-local `blocks.confirmed` for the action (log: `/tmp/jcui/mvn-verify-final11.log`) |
| `mvn -q -pl l1-order-server -Dtest=SecurityClaimPayChainlengthZeroDbTest test` (after fixture fix `ef233a353`) | exit 0, 1 test, 0 failures |
| `mvn -B verify` (commit `ef233a353`, full clean run) | exit 0, `BUILD SUCCESS`, 36:20 min, 795 test classes, all 8 modules SUCCESS (see `mvn-verify.exit`; log: `/tmp/jcui/mvn-verify-final12.log`) |
| `mvn -q -pl bigt-ai-servercore -am -Dtest=SnapshotSyncDbTest,SnapshotStateCollectorTest,SnapshotSyncServiceTest -Dsurefire.failIfNoSpecifiedTests=false test` (review-fix closure) | exit 0, 3 real-PostgreSQL sync runs (8/32 slots, zero-leaf module, later-fold parity), 10 collector tests, 21 sync-service tests, 0 failures |
| `mvn -q -pl bigt-ai-core -Dtest=SnapshotRecordsTest,LookbackCodecTest,SnapshotFloorVerifierTest test` (review-fix closure) | exit 0 |
| `helper/check-layer-deps.sh` | exit 0 (`layer-dependency guard: OK`) |
| `mvn -q -DskipTests package` | exit 0 |
| `mvn -B verify` (commit `be27e87ec`, review-fix closure) | exit 0, `BUILD SUCCESS`, 35:22 min, 795 unique test classes, all 8 modules SUCCESS (see `mvn-verify.exit`; log: `/tmp/jcui/mvn-verify-final14.log`) |
| `mvn -B -pl bigt-ai-servercore -am test -Dtest='SnapshotStateCollectorTest,SnapshotStateCollectorCanonicalTest,SnapshotStateCollectorDbTest,SnapshotComputationTest,SnapshotFloorAssemblerTest,SnapshotFloorTerminatorDerivationTest,SnapshotImportCoordinatorTest,SnapshotRootCacheTest,SnapshotRootCachePersistenceTest,SnapshotSyncServiceTest,SnapshotSyncDbTest,SnapshotServingSourceRebuilderTest,SnapshotStateRootParityDbTest,LocalFloorAdvanceHookTest' -Dsurefire.failIfNoSpecifiedTests=false` (floor-baseline follow-up) | exit 0, 135 tests, 0 failures (14 collector, 27 canonical, 3 real-PostgreSQL sync runs, snapshot computation/import/root-cache/parity/floor-hook) |
| `helper/check-layer-deps.sh` (floor-baseline follow-up) | exit 0 (`layer-dependency guard: OK`) |
| `mvn -q -DskipTests package` (floor-baseline follow-up) | exit 0 |
| `mvn -B verify` (commit `2a576d0d3`, floor-baseline follow-up) | exit 0, `BUILD SUCCESS`, 37:23 min, 795 unique test classes, all 8 modules SUCCESS (see `mvn-verify.exit`; log: `/goal-home/.jcode/scratch/mvn-verify-final15.log`) |
| `mvn -B verify` (commit `63109763a`, floor-baseline `pos_state`/vault follow-up) | two full runs: all modules through `l1-payment-server` SUCCESS, both STOP at pre-existing `l1-social-server` `UserdataL1Test.testSaveUserDataWithECKey` NPE under full-build load; isolated test and `-rf :l1-social-server` standalone verify pass 66/66 (logs `logs/mvn-verify-final16.log`, `logs/mvn-verify-final17.log`, `logs/mvn-verify-final17-social-resume.log`) |
| `mvn -B -pl bigt-ai-servercore -am test -Dtest='SnapshotStateCollectorTest,SnapshotStateCollectorCanonicalTest,SnapshotStateCollectorDbTest,SnapshotComputationTest,SnapshotFloorAssemblerTest,SnapshotImportCoordinatorTest,SnapshotStateRootParityDbTest,SnapshotSyncServiceTest,SnapshotSyncDbTest,SnapshotFloorTerminatorDerivationTest,FloorTerminatorReadTest' -Dsurefire.failIfNoSpecifiedTests=false` (floor-baseline pos-rule/stake follow-up) | exit 0, 107 tests, 0 failures, including real-PostgreSQL sync/parity/collector DB tests and 31 canonical collector tests |
| `mvn -q -pl bigt-ai-servercore -am -Dtest=SnapshotStateCollectorCanonicalTest -Dsurefire.failIfNoSpecifiedTests=false test` (final absent-floor assertions) | exit 0, 31 tests, 0 failures |
| `mvn -q -DskipTests package` (floor-baseline pos-rule/stake follow-up) | exit 0 |
| `helper/check-layer-deps.sh` (floor-baseline pos-rule/stake follow-up) | exit 0 (`layer-dependency guard: OK`) |
| `mvn -B verify` (commit `690280bd0`, floor-baseline pos-rule/stake lifecycle follow-up) | exit 0, `BUILD SUCCESS`, 36:08 min, 806 test-run records / 7002 tests, 0 failures, 54 skipped, all 8 modules SUCCESS (see `mvn-verify.exit`; log: `logs/mvn-verify-final18.log`) |
| `mvn -B -pl bigt-ai-servercore -am test -Dtest='SnapshotStateCollectorCanonicalTest' -Dsurefire.failIfNoSpecifiedTests=false` (pre-floor stake generation follow-up) | exit 0, 34 tests, 0 failures |
| `mvn -B -pl bigt-ai-servercore -am test -Dtest='SnapshotStateCollectorTest,SnapshotStateCollectorCanonicalTest,SnapshotStateCollectorDbTest,SnapshotComputationTest,SnapshotFloorAssemblerTest,SnapshotImportCoordinatorTest,SnapshotStateRootParityDbTest,SnapshotSyncServiceTest,SnapshotSyncDbTest,SnapshotFloorTerminatorDerivationTest,FloorTerminatorReadTest,AncestryFoldTest,AncestryFoldReleaseFinalityTest,SnapshotCommitmentDbTest' -Dsurefire.failIfNoSpecifiedTests=false` (pre-floor stake generation follow-up) | exit 0, 127 tests, 0 failures, including real-PostgreSQL sync/commitment/parity/collector DB tests and 34 canonical collector tests |
| `mvn -q -DskipTests package` (pre-floor stake generation follow-up) | exit 0 |
| `helper/check-layer-deps.sh` (pre-floor stake generation follow-up) | exit 0 (`layer-dependency guard: OK`) |
| `mvn -B verify` (commit `60366a16d`, pre-floor stake generation from floor baseline follow-up) | exit 0, `BUILD SUCCESS`, 35:34 min, 806 test-run records / 7008 tests, 0 failures, 0 errors, 52 skipped, 795 unique test classes, all 8 modules SUCCESS (see `mvn-verify.exit`; log: `logs/mvn-verify-final19.log`) |
| `mvn -q -pl bigt-ai-servercore -am -Dtest=SnapshotStateCollectorCanonicalTest -Dsurefire.failIfNoSpecifiedTests=false test` (above-floor top-up and seed floor-row follow-up) | exit 0, 36 tests, 0 failures |
| `mvn -B -pl bigt-ai-servercore -am test -Dtest='SnapshotStateCollectorTest,SnapshotStateCollectorCanonicalTest,SnapshotStateCollectorDbTest,SnapshotComputationTest,SnapshotFloorAssemblerTest,SnapshotImportCoordinatorTest,SnapshotStateRootParityDbTest,SnapshotSyncServiceTest,SnapshotSyncDbTest,SnapshotFloorTerminatorDerivationTest,FloorTerminatorReadTest,AncestryFoldTest,AncestryFoldReleaseFinalityTest,SnapshotCommitmentDbTest' -Dsurefire.failIfNoSpecifiedTests=false` (above-floor top-up and seed floor-row follow-up) | exit 0, 129 tests, 0 failures, including real-PostgreSQL collector/sync/commitment/parity DB tests |
| `mvn -q -DskipTests package` (above-floor top-up and seed floor-row follow-up) | exit 0 |
| `helper/check-layer-deps.sh` (above-floor top-up and seed floor-row follow-up) | exit 0 (`layer-dependency guard: OK`) |
| `mvn -B verify` (commit `67880e6c1`, above-floor stake top-ups and genesis-seed floor rows follow-up) | exit 0, `BUILD SUCCESS`, 39:02 min, 3506 tests, 0 failures, 0 errors, 27 skipped, all 8 modules SUCCESS (see `mvn-verify.exit`; log: `logs/mvn-verify-final20.log`) |
| `mvn -q -pl bigt-ai-servercore -am -Dtest=SnapshotStateCollectorCanonicalTest -Dsurefire.failIfNoSpecifiedTests=false test` (above-floor inactivity-leak floor-baseline follow-up) | exit 0, 37 tests, 0 failures |
| `mvn -B -pl bigt-ai-servercore -am test -Dtest='SnapshotStateCollectorTest,SnapshotStateCollectorCanonicalTest,SnapshotStateCollectorDbTest,SnapshotComputationTest,SnapshotFloorAssemblerTest,SnapshotImportCoordinatorTest,SnapshotStateRootParityDbTest,SnapshotSyncServiceTest,SnapshotSyncDbTest,SnapshotFloorTerminatorDerivationTest,FloorTerminatorReadTest,AncestryFoldTest,AncestryFoldReleaseFinalityTest,SnapshotCommitmentDbTest' -Dsurefire.failIfNoSpecifiedTests=false` (above-floor inactivity-leak floor-baseline follow-up) | exit 0, 130 tests, 0 failures, including real-PostgreSQL collector/sync/commitment/parity DB tests |
| `mvn -q -DskipTests package` (above-floor inactivity-leak floor-baseline follow-up) | exit 0 |
| `helper/check-layer-deps.sh` (above-floor inactivity-leak floor-baseline follow-up) | exit 0 (`layer-dependency guard: OK`) |
| `mvn -B verify` (commit `02384b345`, above-floor inactivity-leak floor-baseline follow-up) | exit 0, `BUILD SUCCESS`, 35:27 min, 3507 tests, 0 failures, 0 errors, 26 skipped, all 8 modules SUCCESS (see `mvn-verify.exit`; log: `logs/mvn-verify-final21.log`) |
| `mvn -q -pl bigt-ai-servercore -am -Dtest=SnapshotStateCollectorCanonicalTest -Dsurefire.failIfNoSpecifiedTests=false test` (consecutive above-floor leak epoch replay follow-up) | exit 0, 38 tests, 0 failures |
| `mvn -B -pl bigt-ai-servercore -am test -Dtest='SnapshotStateCollectorTest,SnapshotStateCollectorCanonicalTest,SnapshotStateCollectorDbTest,SnapshotComputationTest,SnapshotFloorAssemblerTest,SnapshotImportCoordinatorTest,SnapshotStateRootParityDbTest,SnapshotSyncServiceTest,SnapshotSyncDbTest,SnapshotFloorTerminatorDerivationTest,FloorTerminatorReadTest,AncestryFoldTest,AncestryFoldReleaseFinalityTest,SnapshotCommitmentDbTest,InactivityLeakReplayTest,LeakDeferralOrderTest,LeakTopUpSlashTest' -Dsurefire.failIfNoSpecifiedTests=false` (consecutive above-floor leak epoch replay follow-up) | exit 0, 156 tests across 17 classes, 0 failures, including real-PostgreSQL collector/sync/commitment/parity DB tests and leak replay tests |
| `mvn -q -DskipTests package` (consecutive above-floor leak epoch replay follow-up) | exit 0 |
| `helper/check-layer-deps.sh` (consecutive above-floor leak epoch replay follow-up) | exit 0 (`layer-dependency guard: OK`) |
| `mvn -B verify` (commit `44780fb6b`, consecutive above-floor leak epoch replay follow-up) | exit 0, `BUILD SUCCESS`, 35:32 min, 3508 tests, 0 failures, 0 errors, 26 skipped, 795 unique test classes, all 8 modules SUCCESS (see `mvn-verify.exit`; log: `logs/mvn-verify-final22.log`) |
| `mvn -B -pl bigt-ai-servercore -am test -Dtest='SnapshotStateCollectorTest,SnapshotStateCollectorCanonicalTest,SnapshotStateCollectorDbTest,SnapshotComputationTest,SnapshotFloorAssemblerTest,SnapshotImportCoordinatorTest,SnapshotStateRootParityDbTest,SnapshotSyncServiceTest,SnapshotSyncDbTest,SnapshotFloorTerminatorDerivationTest,FloorTerminatorReadTest,AncestryFoldTest,AncestryFoldReleaseFinalityTest,SnapshotCommitmentDbTest,InactivityLeakReplayTest,LeakDeferralOrderTest,LeakTopUpSlashTest' -Dsurefire.failIfNoSpecifiedTests=false` (canonical leak boundary transitions follow-up) | exit 0, 158 tests across 17 classes, 0 failures, including real-PostgreSQL collector/sync/commitment/parity DB tests and leak replay tests (log: `logs/mvn-targeted-leak-fix.log`) |
| `mvn -q -DskipTests package` (canonical leak boundary transitions follow-up) | exit 0 |
| `helper/check-layer-deps.sh` (canonical leak boundary transitions follow-up) | exit 0 (`layer-dependency guard: OK`) |
| `mvn -B verify` (commit `527dc1bd2`, canonical leak boundary transitions follow-up) | exit 0, `BUILD SUCCESS`, 35:31 min, 3510 tests, 0 failures, 0 errors, 27 skipped, 796 test classes, all 8 modules SUCCESS (see `mvn-verify.exit`; log: `logs/mvn-verify-final23.log`) |
| `mvn -q -pl bigt-ai-servercore -am -Dtest=SnapshotStateCollectorCanonicalTest -Dsurefire.failIfNoSpecifiedTests=false test` (leak basis identity and pruned bond creation follow-up) | exit 0, 43 tests, 0 failures (includes C-tip slash/exit flag replay, boundary seed replacement, missing slash-outcome deferral, and pruned between-boundary top-up bond exclusion) |
| `mvn -q -DskipTests package` (leak basis identity and pruned bond creation follow-up) | exit 0 |
| `helper/check-layer-deps.sh` (leak basis identity and pruned bond creation follow-up) | exit 0 (`layer-dependency guard: OK`) |
| `mvn -B verify` (commit `6edfa2064`, leak basis identity and pruned bond creation follow-up) | exit 1 only on the pre-existing `l1-social-server` `UserdataL1Test.testSaveUserDataWithECKey` flake; bigt-ai, bigt-ai-core, bigt-ai-servercore, bigt-ai-bridge, layer0-server, l1-order-server and l1-payment-server SUCCESS, 35:27 min, 3513 tests, 0 failures, 1 error, 26 skipped, 796 per-class records/795 unique classes; snapshot DB tests passed in the full run (`SnapshotStateCollectorDbTest` 2/2, `SnapshotStateRootParityDbTest` 1/1, `SnapshotImportStoreDbTest` 1/1, `SnapshotImportTableSwapDbTest` 6/6, `SnapshotSyncDbTest` 3/3); standalone `l1-social-server` rerun 66/66 passed (see `mvn-verify.exit`; logs: `logs/mvn-verify-final24.log`, `logs/mvn-verify-final24-social-resume.log`) |

## Gates not yet satisfied (honest accounting)

The plan's Phase 1/3b/3c delivery is broader than the primitives and seams
landed here. The following are **not** complete and must not be treated as
verified by this evidence:

1. **Live state-at-C root/commitment production.** `SnapshotStateCollector`,
   `LookbackStateBuilder`, `ValidatorModuleBuilder`, `SnapshotComputation`
   and `SnapshotFloorAssembler` build the state-at-C leaves/body/floor bundle
   and `LocalFloorService` can persist an explicit local floor.
   `SnapshotCommitmentService` now provides the production R4/R12/R13
   selector + `SnapshotComputation`-based commitment, `SlotService` assigns it
   to configured-authority epoch-boundary proposals, and `ServiceBaseCheck`
   validates it (wrong/nonzero-when-NONE/zero-when-expected-nonzero is
   Invalid; missing state defers). Exact canonical A.7 replay now covers leak
   `delta_`/`done_`/`leakburn_`/`fstate_` and slashout `seized`/`penalty` plus
   `slashprogress`; basis/revert markers are deterministically excluded.
   Remaining gaps: `SnapshotCommitmentDbTest` now exercises the default
   PostgreSQL provider, stored/candidate selector, proposal assignment and
   `LocalFloorService` against two real scratch PostgreSQL stores with 7
   populated module tables and representative Include/control rows, including
   an on-ancestry included `stake_deposits` row with off-ancestry exclusion;
   a production-like multi-DB/fresh-genesis mesh remains unverified. Opt-in
   local-floor serving registration/startup rebuild and the bounded
   `SnapshotRootCache` with post-commit unconfirm invalidation now exist;
   operator-supplied signed manifest/QC credentials, optional
   `snapshot.serving.trustAnchorPath` validator-set pinning and a persisted
   node-local `settings` cache of finalized bodies/module artifacts now exist
   (cross-restart reuse and fail-closed validation), but locally computed
   serving requires those out-of-band credentials, there is still no persisted
   mutation-incremental authenticated tree across confirm/unconfirm (leaf
   collection, lookback/validator derivation and module hashing still run per
   new checkpoint/leaf set), and there is no benchmark evidence for the plan's
   root-time targets;
   genuinely unavailable ancestry/stake/fee-baseline inputs still fail closed
   with explicit `deferred` diagnostics. The earlier candidate selector's exact-boundary
   `e-2` choice was removed by the 2026-12-30 review (C2): both candidate and stored
   paths now use the single `e-1` rule; see
   `../2026-12-30-consensus-reset-review/README.md`. A configured genesis-pinned
   `moduleSetAuthorityPubkey` is required for nonzero commitments; an
   all-zero/unconfigured key retains the pre-protocol ZERO behavior, so an
   operator must supply the real key at a fresh genesis.
2. **P2P snapshot sync/serving end-to-end.** `SnapshotServingSource`,
   `SnapshotSyncService` and `SnapshotVoteCollector` implement the
   transport-agnostic serving/verification/import/vote layer, and
   `P2PNode`/`P2PRelayService`/`SnapshotP2PHandler` now carry the snapshot
   command frames with A.11 caps, deterministic rejects and a per-peer
   fixed-window rate limit. The lifecycle/readiness/post-import/P2P-sync
   transport seams and `SnapshotRuntimeCoordinator`/`SnapshotRuntimeService`
   now exist and are unit-tested. `SnapshotRuntimeBootstrap` provides
   opt-in startup/import wiring (`snapshot.enabled=false` default; it calls
   `attach`/`recoverAndBind`/`refreshFromPersistedFloor` on the enabled path),
   explicit hooks, local-floor serving registration via
   `LocalFloorAdvanceHook`, and startup serving-source rebuild via
   `SnapshotServingSourceRebuilder`; L1 has a single-store
   `L1SharedSnapshotRuntimeStoreProvider` (correct for the current
   single-database topology), generic A.8 table-domain swap writers and
   operator-signed serving credentials can be attached, and
   `SnapshotSyncDbTest` now exercises the full verify/stage/commit/swap import
   path against two real PostgreSQL scratch stores over an in-process
   transport, but multi-DB module splitting, real-network P2P serving/import
   drills and an actual fresh-genesis snapshot sync run remain incomplete.
3. **Kafka offset bootstrap: implemented with live-wiring caveat.** The
   node-local `KafkaFloorOffsetMarker` v2 per-partition map, tracker,
   startup bootstrap reset/refusal, and handler/retry observation are
   implemented and unit-tested with fake Kafka seams. Remaining gaps: no
   real-broker integration drill; the production snapshot import wiring must
   construct `SnapshotImportCoordinator` after the Spring
   `KafkaFloorOffsetTracker` bean installs the shared resolver, and
   admin-reset latency/real consumer-group behavior is not measured. The
   bootstrap mode defaults to `DISABLED`; enabling `DRY_RUN`/`ENFORCE` is
   operator configuration.
4. **Pruned-history RPC/API and archive artifact: implemented with minor
   gaps.** Error codes 121/122 and the canonical archive artifact are
   implemented and tested across the named routes; legacy non-canonical
   archive report text is still accepted with a warning for compatibility.
   Full-state security reads/actions now use the canonical confirmation plus
   verified-floor membership/terminator predicate (no local `blocks.confirmed`
   gate remains in L1 security code); a broader audit of any remaining
   `blocks.confirmed` consumers outside security/RPC routes is still prudent.
5. **R20/B16 cleanup: implemented with explicit local-floor caller.** The
   cleanup runs after spent-output/order cleanup and requires the durable
   anchor or covering fold/floor; `LocalFloorService` can persist the local
   floor/anchor; `LocalFloorAdvanceHook` wires an opt-in call from
   `SlotTickService.epochTick()` (`snapshot.localFloorAdvanceEnabled=false`
   default), so R20 header deletion remains deferred unless an operator
   enables that flag or a snapshot import exists. `SlotData.snapshotCommitment`
   now has a configured-authority producer/validator path. `txreward` cleanup
   relies on the reward-ledger
   chainlength under the anchor guard; orphan-ledger rows are not separately
   re-checked against a header row.
6. **Operational gates:** `helper/fulltest/run-tests.sh`,
   `fault-drill-5.sh`, `seed-outage-drill.sh`, `leak-drill-5.sh`, a
   fresh-genesis two-node mesh, a PostgreSQL run against a production-like
   dataset (the local `mvn -B verify` did exercise the local test PostgreSQL
   at `localhost:5432`, and the local `ordermatch` DB had to be recreated
   from a v5-era fixture as recorded above), and the Phase 0.5 baseline
   measurements/benchmarks (`baseline.sql`, `baseline-kafka.txt`,
   `baseline-timing.txt`, `snapshot-size.md`) were not produced.
   The operator-only procedure and required evidence names are written in
   `operator-handover.md`; it is a checklist, not evidence of a passing run.
7. **L0 release boundary (R12):** no pinned pre-v6 L0 image/artifact or
   `l0-release-pin.md` evidence was produced; the parameter digest changed
   (`snapshotRuleVersion` and `moduleSetAuthorityPubkey`), so any L0 mesh
   remains gated on the documented release decision.
