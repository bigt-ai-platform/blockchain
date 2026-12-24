# 2026-12-24 decentralized L0/L1 bridge review fixes

Baseline: `main` at `b6bf634d9` (uncommitted working tree; see `git status`).

## Findings and fixes

| Finding | Fix | Tests |
|---|---|---|
| **H1** codec dropped `bridgeCheckpointSignature`, so the vote signature did not bind the bridge sidecar | `SlotDataCodec` format version 5 writes/reads the sidecar signature in `encodeCompact`, `decodeCompact`, `proposerReveal` and the canonical copy path. `AttestationData.getMessageHash` binds it, and `SlashingService` persists/restores it. | `SlotDataCodecTest#bridgeCheckpointSidecarSignatureSurvivesCompactEncoding`, `BeaconBridgeSidecarVoteValidationTest` |
| **C1** skipped-epoch link accepted as finality | `BridgeLightClientStore.verifyFinalizedFrom` and `BridgeProofService.findFinalityLink` require `target == epoch + 1`, matching `CasperService.isEpochFinalized`. | `BridgeLightClientStoreTest#skippedLinkIsNotAProofOfFinality` |
| **C5** branch replay order/epoch comparison | `branchStates`/`branchIssuanceStates` replay anchors/mints sorted by checkpoint epoch and skip only when the verified target does not advance the latest state (the old `checkpointEpoch <= latest` filter dropped the normal E -> E + 1 continuation). | `BridgeLightClientStoreTest#threeConsecutiveAnchorsReplayInEpochOrder`, `#threeConsecutiveMintProofsReplayRegardlessOfProofOrder` |
| L0 older-anchor rollback abort | `L0AnchorHandler.applyLightClientState` treats an older or already-applied verified target as a no-op before `apply`, so two valid anchors in one beacon confirm in either order. | `L0AnchorHandlerLightClientOrderTest` |
| **C2** idle-gap stalls (peg-in cert budget, peg-out 64-epoch search) | `BridgeProofService.buildFurthestCertificateChain` searches from the trusted epoch for the furthest finalizable checkpoint within the byte budget. Used by L1 -> L0 anchors, L0 `getBridgeProof` (budget accounts for the lock block and the 1 MiB issuance tx), and the new standalone L1 update (`BridgeLightClientUpdate`, `getBridgeUpdate`, `BridgeService.postLightClientUpdate` called by `PegInWatcherService`, validated/applied/replayed by `L1CrosstangleHandler` and `BridgeLightClientStore`). | `BridgeFurthestChainTest`, `L1CrosstangleLightClientProofTest`, `BridgeLightClientDrillDbTest` |
| Missing certificate capture before pruning | `AnchorPostService` runs capture on every light-client chain regardless of `anchor.active`; failures are logged (debug/warn) instead of ignored. | `AnchorServiceLightClientValidationTest`, `BridgeFurthestChainTest` |
| **C3/C4** burn backlog and 1 MiB tx cap | `AnchorService` batches confirmed burns by `LayerAnchor.MAX_BURNS` and the final serialized anchor transaction size; `BridgeService` checks the full serialized mint transaction against `MAX_TX_BYTES`; the proof builder reserves space for the lock block and proofs. | `C4EmptyAnchorBurnRetentionTest`, `BridgeCertificateCompactnessTest`, `LayerAnchorTest` |
| **M1** out-of-order rollback | Journals carry an `active` flag (`JOURNAL_FORMAT_VERSION = 2`, backward compatible). `rollback` rebuilds the current state and trusted history from the journals still applied, so an out-of-order rollback returns to the last active state (bootstrap when none remain). | `BridgeLightClientStoreTest`, `BridgeLightClientDrillDbTest` |
| Missing verification | `mvn -B verify` with PostgreSQL, layer-dependency guard, two-node bridge light-client drill and the 5-node L0 fault drill. | this document |

## Fresh genesis required

`SlotDataCodec` version 5 changes the compact beacon wire/storage encoding (the
H1 fix). A store written with version 4 is rejected by the replay preflight
(`ConsensusHistoryPreflight`), so every L0 and L1 chain built from this tree
must be re-cut from genesis. This matches the `AGENTS.md` rule that consensus
changes are correct from genesis with no legacy-path fallback.

## Verification run

- `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`.
- `git diff --check` -> clean.
- Targeted bridge suites: `BridgeLightClientStoreTest`, `BridgeFurthestChainTest`,
  `L1CrosstangleLightClientProofTest`, `AnchorServiceLightClientValidationTest`,
  `AnchorServiceBranchStateTest`, `C4EmptyAnchorBurnRetentionTest`,
  `BridgeCertificateCompactnessTest`, `LayerAnchorTest` -> all pass.
- Targeted core/servercore/L0 suites: `SlotDataCodecTest`,
  `BeaconBridgeSidecarVoteValidationTest`, `BeaconCanonicalSlotDataTest`,
  `L0AnchorHandlerLightClientOrderTest`,
  `L0AnchorHandlerFailureClassificationTest`,
  `VerificationCacheContextIsolationTest` -> all pass.
- `mvn -B verify` with PostgreSQL (`DB_HOSTNAME=localhost DB_PORT=5432
  DB_USERNAME=root DB_PASSWORD=test1234`) on fresh `ordermatch`, `payment` and
  `layer0` databases -> **BUILD SUCCESS**: 2500 tests, 0 failures, 0 errors,
  0 skipped, all eight modules (`bigt-ai-core`, `bigt-ai-servercore`,
  `bigt-ai-bridge`, `layer0-server`, `l1-order-server`, `l1-payment-server`,
  `l1-social-server`). Log: `verify4.log` (scratch).
  The first full run failed only in `bigt-ai-bridge`
  (`BridgeProofBundleTest#bundleAndBurnBlockProofVerifyAndRejectTampering`:
  `Leaf not found in leaf list`) because the test sorted its Merkle leaves by
  `Sha256Hash.toString()` while `MerkleProof.buildProofFor` binary-searches
  with `Sha256Hash.compareTo` (reversed-byte order). The test now sorts
  naturally; the bridge suite (100 tests) and the resumed verify
  (`-rf :bigt-ai-bridge`: bridge, layer0-server, l1-order-server,
  l1-payment-server, l1-social-server) both passed.
- Two-node bridge light-client drill (`BridgeLightClientDrillDbTest`):
  - advances across a long idle gap in 3-certificate budget steps (C2),
  - stalls at epoch 9 while links 9 -> 10 and 10 -> 11 are missing (validator
    outage) and resumes when they return,
  - unconfirms anchors out of order on the lagging node and in reverse order on
    the advancing node, restoring the exact previous state each time (M1),
  - converges two independent PostgreSQL-backed nodes to the same trusted
    checkpoint.
- 5-node L0 fault drill (`helper/fulltest/fault-drill-5.sh` with
  `L0_IMAGE=layer0-server:review-2026-12-24`): stop 2 of 5 validators, prove
  the 3 live nodes keep producing and do not move the finalized checkpoint,
  restart the 2 and prove all 5 converge and finality resumes. Result:
  `pre-outage: cl=98 finalizedEpoch=1`, the 3 live nodes advanced (cl 100 ->
  101) without moving the finalized checkpoint, and after rejoin finality
  resumed (epoch 1 -> 2) with all 5 nodes agreeing (`5-node fault drill
  passed`, exit 0).

## Remaining operational actions (not run on this host)

- **Re-cut every L0 and L1 chain from a fresh genesis.** The codec version 5
  change makes a version-4 store unreadable to the current replay preflight.
  This is a deliberate consequence of the H1 fix, not a deployable upgrade.
- **Run the deployed L0 + L1 bridge drill** (lock, mint, burn, release and a
  long idle gap across real L0 validators and a real L1 order node). This host
  has no coordinated L0+L1 bridge compose; the repository's `helper/fulltest`
  harness is L0-only and `helper/prod` targets production hosts. The
  functional legs are covered by the real-DB tests listed above
  (`BridgeServiceTest`, `CrosstangleIssuanceReplayDbTest`,
  `L1CrosstangleLightClientProofTest`, `AnchorRoundTripTest`) and the
  two-node light-client drill.
- **Roll out the new image to every node.** A mixed mesh forks.
