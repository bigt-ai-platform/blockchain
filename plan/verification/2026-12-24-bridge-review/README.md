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

## Deployed L0 + L1 bridge drill

Run for real on the local `helper/fulltest/remote.sh` harness with both chains on
the light-client path (`BRIDGE_LIGHT_CLIENT=1`, `BridgeBootstrapTool` bootstrap
specs, and `DUTY_MIGRATE_ARGS` so the fresh-chain validator signs its first
vote): L0 on :24089 (`info`), L1 `ordermatch` on :24086 (`info_order`).
Test: `RemoteBridgeDrillIT` (`-Dbridge.drill=true`), opt-in.

Legs and observed results (2026-12-24, UTC, single-validator chains):

| Leg | Result |
|---|---|
| lock (`processPegIn`, 1e14 sat to the vault) | txid `40cce845...` submitted 18:15:53 |
| mint on L1 (L0 finalized-checkpoint proof) | confirmed 18:42:26, L1 balance 1.2e15 -> 1.3e15, L1 trusted L0 epoch 16 -> 19 |
| burn on L1 (`BridgeBurnInfo`, the minted output) | txid `873201f6...` submitted 18:42:26, confirmed 18:42:42, L1 balance back to 1.2e15 |
| anchor to L0 (embeds the burn) | posted 19:04:01, confirmed on L0, L0 light client of `ordermatch` epoch 22 -> 23 |
| release on L0 (peg-out to the burn recipient) | scheduled 19:37:36, confirmed 19:38:14, L0 balance 5.0e15 -> 5.1e15, L0 light client of `ordermatch` epoch 23 -> 26 |

The full round trip therefore completed on the deployed harness: 1e14 sat locked
on L0, minted as wrapped `bc` on L1, burned back on L1, anchored to L0 with the
burn embedded, and released from the vault to the burn recipient on L0, with the
L1 and L0 light clients advancing across it. The drill log is
`bridge-drill-run5.log` plus the anchor/release resume leg
`bridge-drill-run5-resume2.log` (scratch); run5 reached the anchor leg and
failed there on a test bug (`getAnchors` returns a JSON array, parsed as an
object), which is fixed and covered by the resume leg.

### Bugs the drill found (all fixed)

1. **Binary bridge endpoints answer with a JSON envelope.** `getBridgeState`,
   `getBridgeProof` and `getBridgeUpdate` are written by
   `outPointBinaryArray` as `{"dataHex":"..."}`, but the clients fed that JSON
   to the binary parsers, so no proof or light-client update ever verified and no
   mint happened. New `BridgeHttp.postBinary` decodes `dataHex` (the `String`
   overload of `OkHttp3Util.post`) with per-endpoint failover; `BridgeService`
   (`getBridgeProof`, `getBridgeUpdate`), `AnchorService` (`getBridgeState`) and
   `AnchorWatcherService` (`getBridgeProof`) use it. Test: `BridgeHttpTest`.
2. **Standalone light-client update block rejected for no fee.**
   `BridgeLightClientUpdate` is a data-only protocol message (no inputs, no
   outputs), so it has no input to pay a fee from and hit
   `NoFeeException [1000:bc]`. `ServiceBaseCheck.isSoleBridgeUpdateMessage`
   exempts it exactly like a sole `LayerAnchor`. Test:
   `CrosstangleFeeExemptionTest`.
3. **Burning the wrapped native token was rejected.** `BridgeBurnInfo` required a
   64-char token id, but the native BIG token id is the 1-byte `bc`. The id is
   now any 2..64 lowercase hex (`([0-9a-f]{2}){1,32}`). Tests:
   `L1BridgeBurnValidationTest`.
4. **ORDER funding rule deferred blocks whose funding predates the ancestry
   window.** `SettlementReferences` walks only `CHAINLENGTH_CUTOFF` (40) beacons
   back from the reward parent, so a block spending an output confirmed earlier
   was deferred forever and no beacon ever referenced it: the drill's first burn
   spent a wrapped output minted at chainlength 95 and stayed `BATCHED` until the
   cutoff passed it. `AncestryIndex` now records the window floor and accepts a
   canonical reward position strictly below it (durable reward rows, not the
   node-local `confirmed` flag); a canonical position inside the window that the
   walk did not see still defers. Tests:
   `SettlementReferencesTest#aFundingBlockConfirmedBeforeTheAncestryWindowStillSettles`
   and `#aFundingBlockCanonicalInsideTheWindowButAbsentFromTheWalkDefers`.
   Debug diagnostics for deferred/vetoed references were added to
   `SettlementReferences`.
5. **Harness: fresh-chain validator never attested.** Without
   `-Dpos.duty.migrateLegacy=true -Dpos.duty.migrateLegacyFloorEpoch=0` the
   genesis-seed validator refuses to sign its first vote and L0 finality never
   advances, so no proof can ever be built. `helper/fulltest/remote.sh` now
   passes those flags in `POS_ARGS`.
6. **Duplicate burn reference logged a misleading warning.** A later anchor that
   repeats an already-released burn found no UNSPENT vault record and warned
   that the token was never issued via an L0 peg-in. `BridgeService` now reports
   the spent vault record as already released instead (no double release either
   way: the record is spent).

Harness cadence note: on these single-validator chains finality advances about
one epoch every 7-10 minutes (the epoch-boundary reorg makes the validator
abstain on a link it already signed), so lock -> mint took 26 minutes and the
anchor waited for L1 finality to pass the L0 light-client state. The drill
timeouts (`bridge.drill.mintTimeoutSec`, `burnTimeoutSec`,
`releaseTimeoutSec`) are sized for that. An L1 burn is batched and confirmed
from L1's own chain state (the batching path and `L1CrosstangleHandler` never
consult L0, and L1 votes' bridge sidecars are derived from L1's own
boundaries), so the C2 step can pause L0 while the burn confirms and
finalizes.

### Verification run (third pass)

- `mvn -o -pl bigt-ai-servercore test` (PostgreSQL) -> 1309 tests, 0 failures.
- `mvn -o -pl bigt-ai-bridge test` -> 106 tests, 0 failures.
- `mvn -o -B -pl layer0-server,l1-order-server verify` (PostgreSQL) -> BUILD
  SUCCESS: layer0-server 243 tests (8 skipped), l1-order-server 243 tests plus
  the 3 failsafe ITs, 0 failures.
- `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`;
  `git diff --check` -> clean.

## Production cut — state and handover (2026-12-24)

Per the policy added to `AGENTS.md` the same day, agent work does not deploy to
production: the remaining steps are the operator's. This section records what
was executed before the policy landed, the defects it exposed, and exactly
where the production mesh stands.

### What was executed

1. **Images.** `0.6.126` built from `main` and pushed for `layer0-server`,
   `l1-order-server`, `l1-social-server` (release bump `ad0898341`).
2. **Backups.** All nine production chain databases dumped and gzip-verified
   under `/data/db-backup/precut-20261224/` on s1001, s2001, hk1003, hk1004
   (L0 `layer0` ×3, ORDER `ordermatch` ×3, SOCIAL `social` ×3).
3. **L0 re-cut** (`prod.sh reset --yes`, `IMAGE_TAG=0.6.126`): 17,470
   addresses / 99,999,999,999,834,880 sat snapshot of the live BIG ledger as
   `GENESIS_CSV` (sha256 `a72c8b9960eb3d1692d63d913a53570426fec9c4b5e871a2fc66ee02ca00e578`),
   `GENESIS_VALIDATORS` = the three live validator pubkeys (32,999,999,000
   each), L0 Kafka topics purged and recreated, bridge enabled with the
   genesis-fixed `ordermatch` 2-of-3 vault. Fresh genesis
   `f404fc2eaf6b42f6a5fb89f631523000ea863eb5b918a7b7306c7896dbb4c8c0`, vault
   `3N333Rm1Hv2V3CUWwdStHuG8zqutXveDun`
   (`a914df2bc4cc81cc03e08426ea3bb400708dd1c2185787`), bootstrap spec
   `0:f404fc2e…:<15787-char validator set>` identical on all three nodes.
4. **ORDER re-cut** (`prod-order.sh reset --yes`): BIG carry-over of the three
   ORDER addresses (98,999,997,000 sat), `BRIDGE_BOOTSTRAP_STATES=L0=<L0
   spec>` on every node, `ANCHOR_L0URLS` = eu1/eu2/hk1, bridge vault
   `ordermatch` 2-of-3, issuance keys carried over. Fresh chain running on all
   three nodes and finalizing.
5. **Not done.** SOCIAL is still on `0.6.112` with its own chain. The L0 nodes
   do not yet carry `BRIDGE_BOOTSTRAP_STATES=ordermatch=…` (needs the ORDER
   spec), and the production bridge drill was not run.

### Defects the cut exposed (fixed on `main`)

| Defect | Fix |
|---|---|
| `prod-order.sh` BIG snapshot read `outputs.confirmed`, which the store does not maintain for non-coinbase outputs (confirmation is the output's block). The production ORDER ledger snapshotted as 0 addresses / 0 sat — an empty carry-over would have destroyed 99 BIG. | `97e85701b` joins `blocks` and uses `b.confirmed`, de-duplicates by `(hash, outputindex)`. |
| `query_big_ledger` ran `pg_container_of` (a remote `docker ps`) before consuming its stdin, so the ssh call swallowed the piped SQL and psql saw EOF: every ledger read came back empty. | `3c979b234` reads the SQL first; the snapshot now fails closed when the ledger is empty on a chain with confirmed blocks. |
| `capture_live_node_config` expanded `HOSTS[$idx]` in the same `local` that assigns `idx`; under `set -u` the reset aborted before touching anything. | `97e85701b` splits the two assignments. |
| The fresh-chain finality gate required chainLength progress after each restarted node, but the first node of a fresh 3-validator chain has no quorum until a peer is up: the reset aborted after node 0 and left two ORDER nodes down. | `7e95ad705` continues the bootstrap while no peer answers. |
| **Genesis validators never sign their first vote.** `ValidatorDutyService` refuses ("missing duty history on a live chain") because a genesis seed has `activatedEpoch=0 <= chainEpoch`, so no chain finalizes after a fresh cut until every node runs with `-Dpos.duty.migrateLegacy=true -Dpos.duty.migrateLegacyFloorEpoch=0`. | Operational: both fresh chains were restarted with those properties (`L0_JAVA_OPTS`, `JAVA_OPTS`); L0 finalized epoch 19, ORDER epoch 8. The properties are not in `prod.sh`/`prod-order.sh` defaults and are missing from `l0-reset.md`/`reset-order.md` — the runbooks need them before the next cut. |

### Operator handover for the rest of the cut

1. `BRIDGE_BOOTSTRAP_STATES` on L0: read the ORDER spec
   (`getBridgeBootstrapState` on `https://ordereu1.bigtangle.org`) and restart
   every L0 node with `BRIDGE_BOOTSTRAP_STATES=ordermatch=<spec>` and the
   duty-migration `L0_JAVA_OPTS` above.
2. Verify `getBridgeState` on both chains.
3. Run the lock -> mint -> burn -> anchor -> release drill
   (`helper/prod/prod-social-fund.sh` with `WALLET` = a funded validator
   keystore, `CHAIN_ID=ordermatch`; the vault script comes from L0
   `getBridgeInfo`).
4. Decide SOCIAL: it still runs `0.6.112`; a v5 re-cut is required before it
   can take the new image, and its old anchor signer keys are no longer
   authorized by the fresh L0.

### Triage of the 22:04 UTC `chainscheck` alert (8 FAIL / 32 WARN)

The alert landed in the middle of the cut and every item traces to the cut
window or to the local harness, not to a live fault. Verified 22:50 UTC:

| Alert item | Cause |
|---|---|
| `ordereu1` / `ordereu2` / `orderhk1`: ≥20 error lines in the last hour | The ORDER reset was running 22:02–22:07 UTC (local 23:02–23:07 CET). Before it, the old ORDER chains were still anchoring into an L0 that had just been re-genesised (21:39–21:55 UTC), so their bridge/anchor polling errored; the reset then replaced the containers. |
| `socialeu1` / `socialeu2` / `socialhk1`: 25 error lines | Same cause, no re-cut: SOCIAL's L0 anchor was re-genesised underneath it. |
| `hk1004.bigt.ai` disk 91% | The pre-cut database dumps written by this cut (5.1 GB: `ordermatch-social-pg.dump.gz` 2.56 GB, `social-social-pg.dump.gz` 2.68 GB) plus 11.6 GB of unused docker images (52 images, 2.3 GB reclaimable). The dumps were moved to `s2001:/data/db-backup/precut-20261224-hk1004/` with matching sha256; hk1004 went 91% → **80%** (14 GB free), containers all healthy. |
| `local chain logs: 297 error lines` | The local two-node harness logs (`/tmp/l0-server.log`, `/tmp/l1-order-server-debug.log`, last written 22:05 UTC). No local chain process is running. |
| WARN `eu1 optimistic finality: no supermajority (0/96000000000)` | The fresh L0 before the duty-migration restart (22:18 UTC). It now finalizes (epoch 20 at 22:48 UTC). |
| WARN `found 4 argument placeholders, but provided 5` (346 in 30 min on `s1001`) | A real but log-only defect: `CasperService`'s "Checkpoint not justified" debug line passed `target.blockHash` into a 4-placeholder pattern, so the message printed a block hash where the voted stake belongs. Fixed on `main` (`d6da9dfcb`); the noise disappears with the next image. |

State at 22:50 UTC, after the alert: **0 `ERROR` lines in the last 20 minutes
on all nine chain nodes** (3× L0, 3× ORDER, 3× SOCIAL). ORDER: chain length
117/117/118, finalized epoch 10 (finalized chain length 80), identical head on
`s1001`/`s2001`, `hk1004` one block ahead; BIG ledger 3 × 32,999,999,000 sat
identical on all three nodes. SOCIAL: untouched, still finalizing its own chain
(chain length 350,139, finalized epoch 43,766); its bridge to the fresh L0 is
down until item 4 is decided.

## Remaining operational actions (not run on this host)

- **Re-cut every L0 and L1 chain from a fresh genesis.** The codec version 5
  change makes a version-4 store unreadable to the current replay preflight.
  This is a deliberate consequence of the H1 fix, not a deployable upgrade.
- **Run the drill on the coordinated production mesh.** The deployed round trip
  above ran on the local two-node harness; a production run needs the same
  `BRIDGE_LIGHT_CLIENT` configuration, bootstrap specs on every node, and the
  new image on every node.
- **Roll out the new image to every node.** A mixed mesh forks.
