# Consensus reset snapshot review T1-T6, 2026-12-30

Scope: follow-up review of the consensus-reset snapshot/floor/import work on
branch `consensus-reset` after commit `151f59520`
(`docs(verification): record S1-S5 snapshot review fixes`). The review was
read-only and identified T1-T6. Implementation and verification evidence:
`plan/verification/2026-12-30-consensus-reset-review-followup5/README.md`.
Plan disposition: `plan/consensus-state-snapshot-history-compaction.md` §16.22.
Implementation commit (code and tests, T1-T5): `1657f7393`
(`fix(snapshot): close T1-T5 review findings`), followed by `d97f4650e`
(`test(snapshot): align fixtures with verified floor baseline`) for the
existing collector and bootstrap fixtures. T6 documentation is committed with
this record.

Result: T1-T5 are resolved in code and tests; T6 is resolved in documentation.
No consensus rule, consensus gate, genesis rule, production script, image,
chain reset or deployment was changed, and no L0 deployment behaviour was
altered. All fixes are validation-only and chain-agnostic.

| # | Severity | Finding | Status | Resolution |
|---|---|---|---|---|
| T1 | High | `COMMITTED` import recovery had no production completion source (`CompletionResolver` was passed `null`; recovery could not finish after restart). | resolved | `SnapshotImportCoordinator.CoreJournal` gained pending-completion save/load/clear hooks; `importSnapshot` persists the verified completion before the PREPARED/COMMITTED journal, recovery clears it on discard/cleanup paths, and `SnapfloorCoreJournal` writes it atomically with completion. Added canonical `SnapshotCompletionRecord` codec with strict re-validation and `SnapfloorState` `pendingcompletion` persistence. `SnapshotRuntimeBootstrap` wires `journalWriter::loadPendingCompletion`-style resolution, and `SnapshotImportCoordinatorTest` covers configured-resolver roll-forward and fail-closed recovery without resolver/artifact while preserving floor/journal/staging/markers/live stores. `SnapfloorStateTest` covers pending-completion round-trip, clear and corrupt bytes. |
| T2 | High | `SnapshotStateCollector.FloorView.load/check` and `SnapshotFeeAccounting` trusted a persisted floor with only partial validation (no chainId/genesis/parameters/schema/rule/era, no ancestry, image/anchor/terminator checks). | resolved | Added centralized fail-closed `VerifiedFloorBaseline.load` (chainId, parameters digest, schema/rule/era, genesis via height-0 reward or deterministic genesis, floor/membership/images/anchor/terminator bundle verification, missed-slot boundary witness, and reward-chain ancestry walk from C to the floor; rejects floor above C or older than `W_confirmed`). `FloorView` and fee accounting use it, and `SnapshotStateCollector` threads the configured era. `SnapshotFloorVerifier.verifyStoredFloorBundle` validates the stored bundle; `VerifiedFloorBaselineTest` covers identity mismatches, off-ancestry/above-C/older-than-window floors, tampered image leaf/root/keySetDigest/leafCount, missing membership/anchor/terminator, missed-slot witness failures, and asserts no live-store writes on rejected paths. |
| T3 | Medium | `LookbackCodec.CkptEntry` accepted negative `boundaryChainlength`; `SnapshotFloorVerifier` did not validate the highest-finalized boundary or zero floor/anchor/terminator hashes, and duplicate/conflicting `ckpt`/`just` leaves were unchecked. | resolved | Negative boundary chainlength is rejected at `CkptEntry` construction/decode. `SnapshotFloorVerifier` validates highest-finalized boundary range and floor/anchor/terminator non-zero hashes, rejects duplicate/non-canonical/negative `lookback:ckpt`/`lookback:just` leaves, and binds stored floor/anchor/terminator records. Tests added in `SnapshotFloorVerifierTest` and `LookbackCodecTest`. |
| T4 | Medium | A floor claiming `derivedEpoch + 1` was accepted without a witness/canonical-boundary proof. | resolved | `SnapshotFloorVerifier.BoundaryProof` (reward-ancestry witness crossing the boundary or an explicit operator-pinned `C == A` anchor expectation) is now required for one-epoch-forward claims; witness must cross the boundary, be non-zero and not equal the floor hash. `SnapshotFloorAssembler`, `SnapshotImportCoordinator`, `SnapshotComputation`, `LocalFloorService`, `SnapshotSyncService` and `VerifiedFloorBaseline` thread the proof; assembler/coordinator/verifier/floor-baseline tests cover accept/reject paths. |
| T5 | Medium | `SnapshotRuntimeBootstrap.resolveChainExpectation` and `LocalFloorAdvanceHook` hardcoded era 0/schema/rule and could disagree with `SnapshotSyncService`. | resolved | `SnapshotRuntimeSettings` now carries `eraId`, `schemaVersion` and `ruleVersion` (with compiled/params defaults); bootstrap derives the chain expectation from those settings plus local parameters/genesis and validates the configured trust anchor identity against them. `LocalFloorAdvanceHook` gains an `EraAdvancer` seam and propagates the configured era; legacy `Advancer` remains compatible. `SnapshotRuntimeBootstrapTest` asserts bootstrap/sync expectation parity for default and configured eras with default/equal schema and rule values, fail-closed handling of anchor disagreement/absence, and fail-fast rejection of unsupported non-default schema/rule overrides; `LocalFloorAdvanceHookTest` asserts era propagation and unsupported-override refusal. See second-pass finding 2 for the protocol-version disposition. |
| T6 | Medium (docs) | `plan/fresh-reset-l0-order.md` was stale/unsafe (removed gate env vars, manual reset procedure, stale ORDER carry-over status, missing fixed-100B staking/bridge genesis rules). | resolved | Marked the document superseded as an operating procedure, added a stale-section §2–§8 disposition table and authoritative-source links (`helper/prod/l0-reset.md`, `helper/prod/reset-order.md`, `AGENTS.md`, `plan/staking-economics-100b.md`, `plan/staking-bridge-committee-design.md`), and called out the mandatory 100B supply/staking/bridge genesis inputs missing from the old text. Added this review record, plan §16.22 and the followup5 verification record. |

## Latest review follow-up (second pass, 2026-12-30)

The follow-up review of the T1-T6 implementation raised four remaining
critiques. All four are resolved in the current tree; no consensus-rule,
genesis-rule, production-script or deployment change is involved.

| # | Severity | Finding | Status | Resolution |
|---|---|---|---|---|
| 1 | High | `SnapshotFloorVerifier.verifyStoredFloorBundle` verified only the bundle structure, never binding the stored terminator/header-chain anchor to the authenticated lookback membership leaves or requiring the finality/checkpoint leaves. | resolved | `verifyStoredFloorBundle` now runs `verifyLookbackEpochLeaves`, requires exactly one `lookback:finality`, `lookback:hdrchain`, `lookback:floorterm`, checkpoint-epoch `lookback:ckpt` and checkpoint-epoch `lookback:just` leaf, rejects all-zero leaf value hashes, recomputes `FloorTermEntry`/`HdrchainEntry` canonical value hashes and compares them with the authenticated image leaves. `VerifiedFloorBaselineTest` builds coherent lookback images and rejects tampered terminator rows, tampered floor/anchor header-chain digests, missing required leaves and missing lookback image with zero store writes. |
| 2 | High | Non-default `schemaVersion`/`ruleVersion` settings were compared for expectation parity but never threaded into floor production/verification, so configured non-default values could never match a produced or imported floor. | resolved (fail-fast) | The coverage schema version is compiled/fixed by `CoverageManifest` and the snapshot rule version is committed in `NetworkParameters.consensusDigest()`, so conflicting overrides are not representable. `SnapshotRuntimeSettings.validateSupportedProtocolVersions` accepts defaults/explicit equal values and rejects unsupported overrides; `SnapshotRuntimeBootstrap.wireAndRecover` validates before reading/mutating floor or journal state and fails closed with `FAILED` and zero writes; `LocalFloorAdvanceHook` refuses before invoking any advancer. Tests cover supported default/explicit equality, fail-fast schema/rule rejection at bootstrap and hook, and a floor round trip with a non-default `NetworkParameters` rule version; no floor production code silently ignores the configured identity. |
| 3 | Medium (docs) | `plan/fresh-reset-l0-order.md` still contained operative-styled stale gate tables, manual reset steps and stale §0 carry-over/decision rows despite the superseded banner. | resolved | Rewrote the file as an explicitly historical decision record: removed the gate matrix and manual procedure, reversed D5/D6 and the gate/G4/open-decision rows to current dispositions, removed the retired carry-over enabling setting, and points to the current `helper/prod/l0-reset.md`, `helper/prod/reset-order.md`, `AGENTS.md` and 100B staking/bridge records. |
| 4 | Medium (tests) | Duplicate/non-canonical lookback-leaf tests rebuilt only the image count, so they failed at image-header checks without exercising the duplicate-epoch branch; `SnapfloorStateTest` did not cover corrupt `pendingcompletion` bytes. | resolved | Coherent full bundle fixtures now exercise non-canonical and negative epoch-key rejection through `SnapshotFloorVerifier.verify`; duplicate `ckpt`/`just` epoch leaves assert the specific duplicate error through the package-private epoch validator; the incoherent duplicate fixtures were removed. `SnapfloorStateTest.corruptStoredBytesAreReportedNotTreatedAsAbsent` now covers corrupt `pendingcompletion` bytes. |

## Verification summary

Targeted snapshot/floor/import/validator tests, `mvn -q -DskipTests package`,
`mvn -B verify`, `helper/check-layer-deps.sh` and `git diff --check` were run
on the implementation and test-alignment trees; `mvn -B verify` was run on
`d97f4650e`. The full run passed every module up to and including
`l1-payment-server` and failed only on the pre-existing full-run timing flake
`UserdataL1Test.testSaveUserDataWithECKey`; the `l1-social-server` test set was
rerun and passed 66/66. Commands, exit codes, test totals and artifact SHA-256
hashes are recorded in
`plan/verification/2026-12-30-consensus-reset-review-followup5/README.md`.

## Cross-cutting rule after T1-T5

A locally persisted floor is only trusted through the centralized fail-closed
`VerifiedFloorBaseline` validation (chain/genesis/parameters/schema/rule/era,
bundle consistency, ancestry and missed-slot proof), never by its `FLAG_VERIFIED`
bit alone. A `COMMITTED` import recovery must have an explicit trusted chain
expectation plus either a configured persisted completion or fail closed
without mutating floor/journal/staging/markers/live stores. A floor claiming
`derivedEpoch + 1` requires an authenticated crossing witness or a pinned
anchor proof. Bootstrap/hook configuration must derive schema/rule/era from the
same configured values as snapshot sync, and explicit schema/rule overrides
that cannot be produced or verified fail fast at startup/hook invocation.
