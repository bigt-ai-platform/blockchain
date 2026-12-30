# Snapshot follow-up review F1-F8 verification evidence (2026-12-30)

Plan: `plan/consensus-state-snapshot-history-compaction.md` (disposition history
§16.18; it supersedes the C1 "matching canonical boundary hash" detail in
§16.17 with the reward-ancestry witness rule).

Review record: `plan/consensus-review-2026-12-30-followup.md`.

Baseline commit: `9e7da9352` (`docs(snapshot): record C1-C7 review
disposition`) on branch `consensus-reset`.
Implementation commit: `dce5dfa62` (`fix(snapshot): close F1-F8 follow-up
snapshot review findings`). All commands below ran against a tree whose
code/test content equals that commit; only these plan/review/evidence documents
were added afterwards.

Scope: code and tests for the eight follow-up snapshot review findings F1-F8,
plus the plan/review/evidence artifacts. Nothing here was deployed, pushed as
an image, or applied to a running chain. No production reset, upgrade or
fresh-genesis re-cut was performed, and no multi-node mesh was started.

## What changed

- **F1 missed-slot logical epoch witness.** `SnapshotStateCollector.collect`
  accepts a `SnapshotSelector.Witness`. `resolveContext` now accepts the
  canonical logical epoch only when (a) `chainlength == logicalEpoch *
  slotsPerEpoch` (exact boundary), (b) `logicalEpoch == chainlength /
  slotsPerEpoch` (ordinary or mid-epoch checkpoint, asserting no boundary above
  the checkpoint) or (c) it is a missed-slot boundary proven by
  `CasperService.canonicalEpochBoundaryHash` walking back from a witness whose
  chainlength is above the boundary. The previous check compared the checkpoint
  with itself and accepted any block at or below the boundary. Absent proof, the
  claim defers with `TransientCheckException`. `SnapshotComputation` threads
  the witness into the collector, the lookback builder and every consumer of the
  canonical epoch, and the broken 7-argument PostgreSQL convenience overload now
  passes the default body builder instead of a null one.
- **F2 validator seats use the canonical epoch.**
  `ValidatorModuleBuilder.build(..., logicalCheckpointEpoch)` validates the
  epoch against the checkpoint chainlength and seats validators through
  `SlotService.seatValidatorsForEpoch` for that epoch; `SnapshotComputation`
  passes the collector's canonical epoch so the validator module agrees with
  the lookback entries and the floor.
- **F3 authenticated terminator and finality evidence.**
  `SnapshotFloorVerifier.verify` now requires `LookbackEvidence` (the decoded
  `lookback:finality`, `lookback:floorterm` and checkpoint-epoch
  `lookback:ckpt` entries), recomputes each value hash and requires exactly one
  matching leaf per entry in the authenticated leaf-only `lookback` membership
  image (missing, duplicate and value-tampered leaves are refused). The
  `floor_<C>` terminator rows must equal the authenticated `lookback:floorterm`
  rows, the finality expectations must equal `lookback:finality`, the ckpt entry
  must bind the floor's logical epoch boundary position, and the ckpt finality
  flag must match the verified finality epoch. `SnapshotFloorAssembler` decodes
  and checks the same leaves, and `Completion`, `ImportRequest`,
  `LocalFloorService` and `SnapshotSyncService` carry the evidence.
- **F4 recovery ordering.** `SnapshotImportCoordinator.recover()` validates
  `SnapfloorCoreJournal.validateFloorMonotonic` and staged-row integrity before
  any staging discard, store swap or marker write, so a refused roll-forward
  leaves every live store, marker, journal and the installed floor untouched.
- **F5 staged-row and journal binding.** Added `validateStagedStoreNames`
  (unowned store keys refused), `validateStagedRowsMatchMembership` (staged rows
  must equal the floor membership images exactly: coverage domain to module
  mapping, recomputed key material and value hash, no missing, extra or
  duplicate row), durable staging must equal the request rows before PREPARED,
  and `verifyStagedRowsMatchJournal` re-hashes every store's staging against the
  `COMMITTED` journal's `stagedRowCount`/`stagedHash` before any swap.
  `cleanupPreCommitted` now clears the journal before discarding staging, and
  keeps staging plus the verified completion when the journal is `COMMITTED` or
  unreadable.
- **F6 canonical local terminator load.**
  `AncestryCheckpointIndex.loadFloor(store, checkpoint, slotsPerEpoch)`
  validates through `SnapshotFloorVerifier.verifyTerminator` (canonical
  round-trip, mandatory hashes, header/epoch/chainlength ranges, R15 window
  bounds, strict row order, duplicate identities) and fails closed with
  `TransientCheckException`; mandatory fields are non-null checked; `B|` rows
  sort by the canonical `BEACON_ORDER` (chainlength then unsigned beacon hash)
  rather than chainlength alone. `CasperService`, `AncestryFold`,
  `HistoryWindowPruner` and `LookbackStateBuilder` pass `slotsPerEpoch`, and the
  lookback builder cross-checks the terminator chainlength and finality against
  the lookback finality it derives.
- **F7 selector cap off-by-one.** `SnapshotSelector.select` passes `epoch` as
  the exclusive cap so the latest finalized epoch `epoch - 1` is selectable and
  matches `SnapshotCommitmentService.defaultSelector`; `Selection` carries the
  witness (`SnapshotSelectorTest` and a new parity test in
  `SnapshotCommitmentServiceTest`).
- **F8 lookback boundary cache.** `LookbackStateBuilder` accepts the witness and
  the logical checkpoint epoch. `BoundaryCache.resolve` returns the checkpoint
  itself for its own logical epoch only at an exact boundary or when a witness
  proves the missed-slot boundary, returns null for an unreached epoch, and
  defers when a boundary cannot be proven.
- **Fixtures and tests.** `LookbackCodec.FinalityEntry.toLeaf()` and
  `CkptEntry.toLeaf()` were added for fixtures; every floor/snapshot fixture
  that assembles a floor now carries authenticated lookback evidence
  (`SnapshotFloorVerifierTest`, `SnapshotFloorAssemblerTest`,
  `SnapshotImportCoordinatorTest`, `LocalFloorServiceTest`,
  `SnapshotFloorTerminatorDerivationTest`, `SnapshotSyncServiceTest`,
  `SnapshotServingCredentialsTest`, `SnapshotServingSourceRebuilderTest`,
  `SnapshotCommitmentDbTest`, `SnapshotStateCollectorCanonicalTest`). New
  `AncestryCheckpointIndexFloorTest` covers the canonical terminator load.

## Commands and results

| Command | Tree | Exit | Result |
|---|---|---|---|
| `mvn -B verify` | `dce5dfa62` code/test content | 0 | `BUILD SUCCESS`, all 8 modules SUCCESS, 34:50 min (10:25:08Z-10:59:58Z), 3562 tests, 0 failures, 0 errors, 27 skipped, 797 test-record entries / 796 unique classes |
| `mvn -q -DskipTests package` | `dce5dfa62` | 0 | package succeeded |
| `mvn -B -pl bigt-ai-servercore -am test -Dtest='SnapshotFloorVerifierTest,SnapshotSelectorTest,LookbackCodecTest,SnapshotRecordsTest,StateTreeTest,SnapshotStateCollectorTest,SnapshotStateCollectorCanonicalTest,SnapshotStateCollectorDbTest,SnapshotStateRootParityDbTest,SnapshotComputationTest,SnapshotFloorAssemblerTest,SnapshotFloorTerminatorDerivationTest,SnapshotImportCoordinatorTest,SnapshotImportStoreDbTest,SnapshotImportTableSwapDbTest,SnapshotSyncServiceTest,SnapshotSyncDbTest,SnapshotRootCacheTest,SnapshotRootCachePersistenceTest,LocalFloorServiceTest,SnapshotCommitmentServiceTest,SnapshotCommitmentDbTest,SlotServiceSnapshotCommitmentTest,BeaconSnapshotCommitmentValidationTest,ValidatorModuleBuilderTest,LookbackStateBuilderTest,AncestryCheckpointIndexFloorTest,FloorTerminatorReadTest,SnapshotServingCredentialsTest,SnapshotServingCredentialToolTest,SnapshotServingSourceRebuilderTest' -Dsurefire.failIfNoSpecifiedTests=false` | `dce5dfa62` | 0 | 294 tests across 31 classes (54 in `bigt-ai-core`, 240 in `bigt-ai-servercore`), 0 failures, 0 errors, 0 skipped |
| `helper/check-layer-deps.sh` | `dce5dfa62` | 0 | `layer-dependency guard: OK` |
| `git diff --check` | `dce5dfa62` + these docs | 0 | no whitespace errors |

Full verify module totals:

- `bigt-ai-core`: 675 tests, 0 failures/errors, 8 skipped
- `bigt-ai-servercore`: 1836 surefire tests + 16 failsafe tests, 0 failures/errors
- `bigt-ai-bridge`: 294 tests, 0 failures/errors
- `layer0-server`: 292 surefire tests (10 skipped) + 98 failsafe tests (1 skipped), 0 failures/errors
- `l1-order-server`: 274 surefire tests (8 skipped) + 3 failsafe tests, 0 failures/errors
- `l1-payment-server`: 8 tests, 0 failures/errors
- `l1-social-server`: 66 tests, 0 failures/errors

Targeted classes of interest (all passing):

- `SnapshotFloorVerifierTest` 17, `SnapshotSelectorTest` 8, `LookbackCodecTest` 8,
  `SnapshotRecordsTest` 11, `StateTreeTest` 10
- `SnapshotStateCollectorCanonicalTest` 50, `SnapshotStateCollectorTest` 15,
  `SnapshotStateCollectorDbTest` 2, `SnapshotStateRootParityDbTest` 1
- `SnapshotComputationTest` 4, `SnapshotFloorAssemblerTest` 5,
  `SnapshotFloorTerminatorDerivationTest` 4, `SnapshotRootCacheTest` 11,
  `SnapshotRootCachePersistenceTest` 12
- `SnapshotImportCoordinatorTest` 26, `SnapshotImportStoreDbTest` 2,
  `SnapshotImportTableSwapDbTest` 6
- `LocalFloorServiceTest` 12, `SnapshotCommitmentServiceTest` 11,
  `SnapshotCommitmentDbTest` 4
- `SnapshotSyncServiceTest` 21, `SnapshotSyncDbTest` 3
- `ValidatorModuleBuilderTest` 6, `LookbackStateBuilderTest` 6,
  `AncestryCheckpointIndexFloorTest` 9, `FloorTerminatorReadTest` 5
- `SlotServiceSnapshotCommitmentTest` 4, `BeaconSnapshotCommitmentValidationTest` 6
- `SnapshotServingCredentialsTest` 8, `SnapshotServingCredentialToolTest` 3,
  `SnapshotServingSourceRebuilderTest` 4

Interim runs (recorded because they drove fixes):

- First full verify attempt (`/tmp/verify-followup.log`, 10:11:12Z-10:24:06Z)
  exited non-zero in `bigt-ai-servercore`: 1836 tests, 3 failures and 17 errors,
  all fixture-related, no production-code failure: `SnapshotSyncServiceTest`
  (3, missing checkpoint-epoch `lookback:ckpt` leaf), `SnapshotServingCredentialsTest`
  (8) and `SnapshotServingCredentialToolTest` (3) (no lookback evidence in the
  fixture), `SnapshotFloorTerminatorDerivationTest` (2, hand-written placeholder
  `lookback:finality` bytes), `SnapshotServingSourceRebuilderTest` (4, no
  lookback evidence). All five fixtures were completed with real authenticated
  lookback entries and the classes pass above.
- Two mid-epoch regressions surfaced while wiring the witness rule and were
  fixed in production code, not just tests: `SnapshotStateCollector.resolveContext`
  and `SnapshotFloorVerifier.verifyLookbackEvidence` now treat an ordinary
  mid-epoch checkpoint as asserting no boundary above itself (the ckpt entry
  binds the ancestor at `epoch * slotsPerEpoch`, and refuses a self-boundary
  claim above it). `SnapshotCommitmentDbTest.realPostgresProviderParitySelectorProposalAndDefer`
  covers that mid-epoch path against a real PostgreSQL store.

## Verification environment

- DB-backed classes ran against the local PostgreSQL test instance on
  `127.0.0.1:5432` (no `DB_*` overrides were needed).
- No Kafka broker or multi-node mesh was started; Kafka classes ran against
  their in-process test doubles.
- Full verify log: `/tmp/verify-followup2.log` (this sandbox scratch space; the
  equivalent records are summarized in `mvn-verify.exit` in this directory).
- Targeted suite log: `/tmp/t-final.log`.
- Package log: `/tmp/pkg2.log`.

## Artifact SHA-256 hashes (commit `dce5dfa62`)

| File | SHA-256 |
|---|---|
| `bigt-ai-core/src/main/java/net/bigtai/state/LookbackCodec.java` | `72c189914f272ff1829e35b72d50344815a096755232e8cd4e70083fb0ce6f14` |
| `bigt-ai-core/src/main/java/net/bigtai/state/SnapshotFloorVerifier.java` | `2c17c44f7727b8368a110751b364fb7a1427482a17469762b9c94a04e5beb6e8` |
| `bigt-ai-core/src/main/java/net/bigtai/state/SnapshotSelector.java` | `963ce213378b690e048b1d06db6b1dd950521f99fd66a5c9cc07f50f671531e5` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/AncestryCheckpointIndex.java` | `d9a4d2824d48945100351d5c2674ae4e7b96b86362857f2789bcae8dff944a31` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/AncestryFold.java` | `fb84e9b49a0898d55ea890619f5cf51565d1b9dcdad7e34a87a3d0f5ec152e2d` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/CasperService.java` | `e0b9c79b2a2f01e34f0b1903fedf095ddd5db5e9af9466aa384998b89fabbc4b` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/HistoryWindowPruner.java` | `3d40f5960ab7fc6070941f5213be1455e504d51f1278646d98e67160ccba80f2` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/LookbackStateBuilder.java` | `d4d43b9af04272dbb48591e23df922b769f44432a3312679491d9fe41954a43a` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/SnapshotCommitmentService.java` | `f2838724c341cc566b65df5177a9d080b5a1532a2df65cc638bb1a971659c2fb` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/SnapshotSyncService.java` | `95447bc4dda3ddca0f63c7437221552467349fcd63e010a0f2aa6cad6b5cbac1` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/ValidatorModuleBuilder.java` | `b980aa9271bdc8f3970ef74fc2f401f8ce8142362218f3cfbc2ff5fec41553c4` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/LocalFloorService.java` | `68fb11b1b8ef2b2d52b66492eb07a6ca461e9ec230e283faf85c2af46f585ddd` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotComputation.java` | `caabef14301527727cc228b7d077a0b480c665f982dae6c1f59a21db4c7b853a` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotFloorAssembler.java` | `93aa3e6504bcd6ca3588e455d110c50c0f31eb83e0e1a63e4506ae69ffc83e73` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotImportCoordinator.java` | `6d4ed23039c3406888d7a2757f205322d4d3fefefdf784922a068c13dad307e4` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotRootCache.java` | `952d7b2bc80ef1e055430c9b15147638ce5af6a8c02e25e3e833ca83641d56a7` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotStateCollector.java` | `2a3250e0a2327dab8eedc1a22734067d8c8c29c6657f135668c20fdc0a258725` |

## Gaps and limits

- This is local build, unit, DB-backend and failsafe evidence only. It is not a
  multi-node fresh-genesis mesh, not a production drill, and not a production
  deployment, upgrade or reset.
- **Phase 5 optional monotonic ancestry hardening was not implemented.** The
  suggestion was to require, for a higher-chainlength floor, that it descend
  from the current floor checkpoint. `SnapfloorCoreJournal.validateFloorMonotonic`
  is a static floor-to-floor check with no chain access, and on the snapshot
  import path the pre-floor ancestry is by design absent (that is what the floor
  is), so an ancestry proof cannot be constructed there; local advances are
  computed from the local chain tip, so their descent is structural. The rule
  stays chainlength-monotonic with the identical-rewrite and conflict rules from
  C6. Adding a store-backed ancestry proof would need a separate design for the
  import path.
- **Phase 4 "cross-check the terminator against the current verified floor
  identity when available" is covered by binding, not by a live floor compare.**
  The terminator is written in the same core completion transaction as the floor
  (A.10), is loaded only by its `floor_<checkpointHash>` key, and is now
  canonically validated plus cross-checked against the lookback finality
  (chainlength, `highestFinalizedEpoch`, `finalityComplete`) and the floor
  verification (`floor_<C>` header/digest equality). A direct terminator-to-floor
  field compare at load time was not added.
- A mid-epoch floor checkpoint asserts no epoch boundary above itself, so the
  authenticated `lookback:ckpt` entry for that epoch binds the *ancestor* at
  `epoch * slotsPerEpoch`. The verifier can check the epoch, the boundary
  chainlength and that the checkpoint is not claimed as its own boundary, but it
  has no store and therefore cannot walk the reward ancestry to recompute that
  ancestor's hash; that hash stays a collection-time guarantee. At or below the
  boundary the checkpoint hash itself is required, and the missed-slot case
  additionally requires the reward-ancestry witness at collection time.
- `ValidatorModuleBuilder.build` trusts the epoch it is handed (it validates it
  against the checkpoint chainlength but does not re-run the witness proof);
  production reaches it only through `SnapshotComputation` after the collector
  has proven the epoch.
- Existing operator handover gaps in
  `plan/verification/2026-12-28-snapshot-implementation/README.md` remain
  unchanged, including real-network P2P snapshot serving/import, multi-DB
  module splitting, live Kafka broker integration and the L0 release-boundary
  evidence decision.
