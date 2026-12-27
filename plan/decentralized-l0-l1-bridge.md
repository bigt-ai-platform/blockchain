# Decentralized L0/L1 bridge plan

## Goal

Remove the two remaining bridge trust anchors:

1. `bridge.trustedL0Source=true` and L0 HTTP endpoints for peg-in lock existence/finality and anchor adoption.
2. Genesis-fixed anchor signer and issuance key quorums as the authority for cross-chain value.

After this work, a bridge action is accepted only when it carries a verifiable proof that the source-chain event is on a finalized source-chain checkpoint and that the destination light-client state can advance from a previously trusted checkpoint. Endpoints remain availability relays only.

## Trust model

Every chain keeps its own validator set and consensus. The bridge relies on each source chain's honest-validator supermajority for source-chain safety and liveness, and on genesis-fixed light-client bootstrap data. There is no node-local trusted endpoint and no fixed bridge operator key set.

## Protocol

### Light-client state

For each source chain, the destination stores:

- `chainId`
- `epoch`
- `checkpointHash`
- `nextValidatorSetHash`
- `nextValidatorSet` snapshot (validator public keys and effective weights)

A checkpoint transition certificate contains:

- previous epoch and checkpoint hash
- target epoch and checkpoint hash
- next validator set hash and the snapshot matching that hash
- signatures by the validator set stored at the previous checkpoint

The verifier requires:

- exact one-epoch advancement and matching previous checkpoint
- valid chain-domain-separated signatures, no duplicate signers
- strict supermajority of the previous validator-set weight (`3 * signed > 2 * total`)
- `hash(nextValidatorSet) == target.nextValidatorSetHash`

The destination records the new checkpoint only after the transition verifies. A fork or replayed certificate cannot advance the state because epoch and previous checkpoint are both bound and monotonic.

### Validator-set commitments

Consensus blocks must commit the validator set that validates the next checkpoint. The implementation uses the beacon reward metadata/header commitment and consensus validation of the next-epoch snapshot. A node cannot choose a validator set in a proof without the previous trusted set signing the transition.

### L1 -> L0 peg-out

1. Burn transaction on L1 is included in a finalized L1 block. The proof carries the transaction, its Merkle branch to the block merkle root, the confirmation provenance to the finalized checkpoint, and the L1 checkpoint transition certificate chain.
2. `LayerAnchor` carries the checkpoint proof and burn proofs instead of relying on anchor signer keys.
3. `L0AnchorHandler` verifies the transition against the stored L1 light-client state and verifies every burn inclusion proof before releasing vault value.
4. Multiple burns remain batched per anchor by committing a Merkle root of burn events in the finalized checkpoint or by carrying multiple inclusion proofs under the same checkpoint.

### L0 -> L1 peg-in

1. Lock transaction on L0 is included in a finalized L0 block. The mint transaction carries the L0 checkpoint proof, transaction inclusion proof, and declaration of destination chain/vault/amount/token/beneficiary.
2. `L1CrosstangleHandler` verifies the L0 light-client transition and the lock output directly, then authorizes the chain-scoped mint. The fixed issuance key signature is no longer required once the light-client rule is active.
3. Replay protection remains the issued-lock key derived from the locked outpoint and destination chain.

### Anchor adoption on L1

`AnchorWatcherService` accepts an L0 anchor record only with an L0 finalized-block inclusion proof and advances the L0 light-client state. The endpoint is only used to fetch candidate proofs.

## Implementation phases

1. **Proof core (implemented in this change)**: canonical validator-set snapshot, chain-bound checkpoint digest, weighted certificate verifier, one-epoch monotonic transition, and tests.
2. **Consensus commitments**: add and validate the next-validator-set commitment in beacon metadata on L0 and L1; add compact beacon/header proof reconstruction for transaction/event inclusion.
3. **Persistent light clients**: store per-source-chain light-client state in consensus state, apply transitions atomically with confirmation, and restore on reorg.
4. **L1 -> L0 anchor integration**: produce and verify finality/inclusion proofs in `AnchorService` and `L0AnchorHandler`; retire anchor signer quorum authority for enabled chains.
5. **L0 -> L1 issuance integration**: produce and verify L0 proofs in peg-in issuance; retire fixed issuance-key authority for enabled chains.
6. **Anchor watcher integration**: verify L0 finality/inclusion before adopting/unconfirming anchors; remove `bridge.trustedL0Source` dependency.
7. **Rollout**: fresh genesis with light-client bootstrap checkpoints and validator-set hashes, coordinated image rollout, then remove trusted endpoint fallback.

## Verification

- Unit tests for certificate threshold, signature domain binding, duplicate/unauthorized signers, checkpoint linkage, epoch monotonicity, validator-set rotation, and snapshot canonicalization.
- Targeted bridge/L0/L1 tests for proof generation and verification.
- Full `mvn -B verify`, contract profile, `helper/check-layer-deps.sh`.

## Status

2026-12-24: Phases 1-6 are implemented behind
`NetworkParameters.isBridgeLightClientEnabled()`:

- Consensus boundary commitments (`RewardInfo.validatorSetHash`, validated by
  `ServiceBaseCheck`) and validator sidecar signatures over
  `BridgeCheckpointDigest`; certificate construction in `BridgeProofService`.
- Persistent per-source-chain light-client state and reorg journals in
  `pos_state` (`BridgeLightClientStore`, keyed by source chain and confirming
  block, with multi-transition rollback).
- Self-contained L0 lock proofs (`BridgeProofBundle`, `BridgeBlockProof`) and
  L0 endpoints `getBridgeState`, `getBridgeProof`, `getBridgeBootstrapState`.
- L1 issuance validation/settlement (`L1CrosstangleHandler`) and anchor
  validation/settlement (`AnchorService`, `L0AnchorHandler`) verify transition
  chains and inclusion proofs without issuance/anchor signer authority when
  enabled. `AnchorWatcherService` verifies L0 finalized inclusion before
  adoption; untrusted unconfirmed claims no longer rewrite locally adopted
  state in light-client mode.
- Validator weights use the shared `StakeWeights.effectiveBalance` cap so
  consensus finality and bridge snapshots weight validators identically.

### Review fixes (2026-12-24)

- **C1 finality:** a certificate is a real source-to-target supermajority
  link. A checkpoint E is only treated as final when the proof carries a
  further link out of E (`BridgeLightClientStore.verifyFinalizedChain`); a
  justified-only checkpoint is rejected by L1 mint and L0 anchor validation.
- **C2 liveness:** links may skip epochs, and each link that reaches 2/3 is
  persisted in `bridge_certificate` before the vote log is pruned
  (`BridgeProofService.captureLinkCertificates`, called by the anchor
  scheduler).
- **C3 size:** signers are encoded by validator-set index, an unchanged
  validator set is omitted, and the chain is capped at
  `MAX_CERTIFICATE_CHAIN_BYTES`. Longer gaps are posted as intermediate
  anchors (state updates) before the final anchor.
- **C4 burns:** anchor burn collection scans confirmed blocks by burn identity
  and excludes only burns already committed by an anchor, never by the height
  of the latest anchor.
- **C5 determinism:** L0 anchor/vault validation replays the branch's own
  confirmed anchors (`BridgeLightClientStore.branchStates`) instead of reading
  mutable local light-client rows; failed reads defer and deterministic rule
  failures are `BlockInvalidException`.
- **H1 sidecar:** the bridge checkpoint signature is bounded, covered by the
  vote signature, and verified in vote processing.
- **H2 root:** the checkpoint confirmed-block root is derived from the
  boundary beacon's reward ancestry, not local `confirmed` flags.
- **H3 bootstrap:** bootstrap states are part of the P2P consensus handshake
  digest (`bridge-bootstrap` group), not the genesis hash.
- **M1 rollback:** an out-of-order rollback leaves a later active state
  intact.
- **H4 remaining trust point:** vault releases still spend a genesis-fixed
  2-of-3 P2SH vault script, so those vault keys remain a custody trust point
  even though bridge authority itself no longer depends on a fixed operator
  set. Removing them requires a separate keyless vault design.

### Review fixes (2026-12-24, second pass)

- **H1 codec regression:** `AttestationData.getMessageHash` binds the bridge
  sidecar signature, and `SlotDataCodec` now carries it through every compact
  path (`encodeCompact`, `decodeCompact`, `proposerReveal`,
  `canonicalizeWithZeroProposerSignature`; format version 5).
  `SlashingService` persists/restores it too. Tests:
  `SlotDataCodecTest#bridgeCheckpointSidecarSignatureSurvivesCompactEncoding`
  and `BeaconBridgeSidecarVoteValidationTest`.
- **C1 finality link:** a checkpoint E is final only through the consecutive
  link E -> E + 1, matching `CasperService.isEpochFinalized`. Both
  `BridgeLightClientStore.verifyFinalizedFrom` and
  `BridgeProofService.findFinalityLink` enforce it;
  `BridgeLightClientStoreTest#skippedLinkIsNotAProofOfFinality` is the negative
  test.
- **C5 branch replay:** branch anchors/mints are replayed in checkpoint-epoch
  order and a transition is skipped only after its verified target does not
  advance the latest state (the old `checkpointEpoch <= latest` filter dropped
  the normal E -> E + 1 continuation). Tests:
  `threeConsecutiveAnchorsReplayInEpochOrder` and
  `threeConsecutiveMintProofsReplayRegardlessOfProofOrder`.
- **L0 confirmation order:** `L0AnchorHandler.applyLightClientState` treats an
  older or already-applied verified target as a no-op, so two valid anchors in
  one beacon confirm in either order (`L0AnchorHandlerLightClientOrderTest`).
- **C2 idle gaps:** `BridgeProofService.buildFurthestCertificateChain` searches
  from the trusted epoch for the furthest finalizable checkpoint within the
  byte budget. It is used by L1 -> L0 anchors, the L0 `getBridgeProof`
  endpoint (which also accounts for the lock block and the full 1 MiB issuance
  transaction), and the new standalone L1 light-client update
  (`BridgeLightClientUpdate`, `getBridgeUpdate`, `postLightClientUpdate` called
  by `PegInWatcherService`, validated/applied/replayed by
  `L1CrosstangleHandler` and `BridgeLightClientStore`).
- **C2 capture:** `AnchorPostService` captures link certificates on every
  light-client chain regardless of `anchor.active`, and capture failures are
  logged.
- **C3 burn/mint size:** anchor burns are batched by `LayerAnchor.MAX_BURNS`
  and the final serialized anchor transaction size; the issuance path checks
  the full serialized mint transaction against `MAX_TX_BYTES` and the proof
  builder reserves space for the lock block and proofs.
- **M1 rollback:** journals carry an active flag; `rollback` rebuilds the
  current state and trusted history from the journals still applied, so an
  out-of-order rollback of both anchors returns to the bootstrap state.

### Deployed drill (2026-12-24, third pass)

The opt-in `RemoteBridgeDrillIT` round trip ran on the local two-node harness
with both chains on the light-client path (lock on L0, mint on L1, burn on L1,
anchor to L0, release on L0). It found and fixed:

- **binary endpoints:** `getBridgeState` / `getBridgeProof` / `getBridgeUpdate`
  answer with the `{"dataHex": ...}` envelope; `BridgeHttp.postBinary` decodes
  it with per-endpoint failover (no proof or light-client update verified
  before this).
- **standalone update fee:** a data-only `BridgeLightClientUpdate` block has no
  input to pay a fee from; `ServiceBaseCheck.isSoleBridgeUpdateMessage` exempts
  it like a sole `LayerAnchor`.
- **native-token burn:** `BridgeBurnInfo` required a 64-char token id, which
  rejected burning the wrapped native `bc` token (1-byte id).
- **ORDER funding window:** `SettlementReferences.AncestryIndex` walks only
  `CHAINLENGTH_CUTOFF` (40) beacons, so a block spending an output confirmed
  earlier was deferred forever and never referenced. The index now records the
  window floor and accepts a canonical reward position strictly below it.
- **harness:** `remote.sh` passes the fresh-chain duty-migration floor
  (`pos.duty.migrateLegacy*`) so the genesis validator signs its first vote and
  finality advances.

Details and timings: `plan/verification/2026-12-24-bridge-review/README.md`.

**Rollout (Phase 7):** production chains must use a fresh genesis and configure
`BRIDGE_BOOTSTRAP_STATES` (or `-Dbridge.bootstrapStates`) identically on every
node: on L0, one `chainId=L1-spec` entry per source L1 chain; on L1,
`L0=<L0-spec>`. Each spec is `0:<genesisHashHex>:<validatorSetHex>` from the
source chain's `getBridgeBootstrapState` endpoint (or derived by
`BridgeProofService.buildBootstrapSpec`). The production scripts forward the
variable when set. Until deployment supplies it, bridge validation fails
closed. Old chains with `bridgeLightClientEnabled=false` keep the legacy path;
production parameters enable light client from a fresh genesis.

### Review fixes (2026-12-25, fourth pass)

Phase 1 fixes that leave consensus acceptance rules unchanged are implemented:

- **F6 expired/rejected releases:** `BridgeService` rebuilds a pending release
  when its stored block is below the reward reference cutoff
  (`RewardCutoff`), dropped, or no longer solid, instead of rebroadcasting a
  block that can never be referenced. Both candidate releases spend the same
  vault outpoint, so only one can confirm, including after a reorg. Tests:
  `VaultPendingReleaseTest`.
- **F7 burn exclusion:** `AnchorService` excludes a local-anchor burn only when
  the local anchor row is confirmed, and excludes an L0-confirmed burn claim
  only when its anchor record verifies a finalized L0 inclusion proof. A false
  "confirmed" claim or failed L0 post cannot drop a burn from later anchors.
  Tests: `BurnAnchorInclusionTest`, `C4EmptyAnchorBurnRetentionTest`.
- **F4 bounded snapshot/root cost:** branch snapshots link to the last
  state-changing beacon with periodic full snapshots and a bounded LRU cache
  keyed by chain and beacon hash; confirmed-reference roots use periodic
  cumulative snapshots plus a bounded cache keyed by chain and boundary hash.
  Reconstructed states and roots are exact. Tests:
  `BridgeSnapshotScaleTest`, `BridgeConfirmedRootScaleTest`.
- **F3a capture before prune:** `SlotService` calls the
  `BridgeVoteRetentionHook` before pruning persisted attestations;
  `BridgeProofService.captureLinkCertificatesBeforePrune` captures every
  supermajority link certificate first and retains the votes for any
  uncaptured link (with an `ALERT` log) until capture resumes. Tests:
  `BridgeCertificateBudgetAndRetentionTest`.
- **F5a minimal quorum and certificate budget:** the builder verifies candidate
  sidecars, sorts deterministically by weight then index, and includes only
  the minimum signers needed for a strict supermajority. At the documented
  64-validator builder maximum a rotating certificate fits the 380 KiB chain
  budget; larger sets fail with a clear error. Tests:
  `BridgeCertificateBudgetAndRetentionTest`.

**Phase 2 remains pending explicit operator approval** because these rules
change consensus acceptance and require a fresh genesis with the same image on
every node: F1 (recent-start window/conflict rejection and one shared verifier
for mints, updates, anchors and confirmation), F2 (reject vault-script spends
outside a valid `VaultReleaseInfo` CROSSTANGLE), F3b (require a valid bridge
sidecar signature on votes that count toward finality on light-client chains),
and F5b (enforce a supported validator maximum or split certificates at the
verifier/consensus layer).

### Remaining limits

- **Vault keys can withhold releases.** The genesis-fixed vault script can
  refuse to sign a valid release, so the bridge cannot guarantee liveness for
  peg-outs. The keys cannot bypass a burn proof once F2 is enabled.
- **A light client idle beyond the validator withdrawal delay needs a fresh
  trusted checkpoint.** Once the trusted checkpoint is older than the
  withdrawal delay, a proof can no longer safely start from it; the operator
  must supply a new bootstrap/checkpoint instead of an unbounded chain walk.
  Since the twenty-eighth pass (C5) the source chain's
  `getBridgeBootstrapState` derives a recovery checkpoint spec in the existing
  format with `{"latestFinalized":true}` or `{"epoch":N}`
  (`epoch:checkpointHash:validatorSetHex`). Receiver bootstrap root semantics
  are unchanged (`ZERO_HASH`): a proof starting at the bootstrap checkpoint
  must finalize a later epoch, never the bootstrap epoch itself. Since the
  thirtieth pass the startup preflight also accepts that strictly newer
  recovery spec on an existing stale store when it conflicts with no stored
  current/history/branch-snapshot state; same-epoch forks, backward moves and
  recovery epochs behind a proven state remain refused. Since the thirty-second
  pass `getBridgeBootstrapState` with
  `{"sourceChainId":"<id>","retained":true}` returns every retained
  bootstrap checkpoint pipe-separated oldest
  first, and the store keeps all of them as trusted starts; an operator
  configures that complete list (never dropping an intermediate recovery
  checkpoint) identically on existing and fresh nodes. Operator procedure:
  `helper/prod/l0-reset.md` "Recovery bootstrap advance" (complete retained spec
  list on every node, restart together).

### Review fixes (2026-12-25, fifth pass — partial, pending decisions)

Two findings were fixed inside the uncommitted fourth-pass feature set. They
change no consensus acceptance rule and no state a running chain already has:

- **C3 partial cumulative snapshot:** `BridgeLightClientCommitments` versions
  the cumulative confirmed-reference key (`cs2|`; a legacy `cs|` row is
  ignored and cleared on rollback), falls back to the full deterministic
  reward-ancestry walk on a missing per-beacon delta, and **never** persists a
  partial snapshot. When the full-walk fallback is unavailable, root
  derivation defers instead of guessing. Tests:
  `BridgeCumulativeSnapshotIntegrityTest`.
- **H1 retention bound:** `captureLinkCertificatesBeforePrune` now verifies
  bridge sidecar signatures before retaining votes for an uncaptured link. A
  link with a voting supermajority but no certifiable bridge sidecar
  supermajority is alerted and allowed to prune; a link whose target boundary
  is not readable keeps the conservative retention. Test:
  `BridgeCertificateBudgetAndRetentionTest#votesWithoutBridgeSidecarSupermajorityAreNotRetainedForever`.

**Decisions 1 and 2 were approved and implemented (2026-12-25):**

- **Decision 1 (Phase 1 L0 storage): H3** — `BridgeService` resolves the
  genesis vault script per destination chain id (`vaultScriptForChain`) for
  `validatePegIn`, `processPegOutBurn`, `restoreVaultsForBlock` and
  `vaultPaymentValue`. Duplicate or invalid genesis vault scripts fail startup.
  `backfillVaultFromPegInBlock` idempotently reconstructs a missing vault row
  from the confirmed peg-in block named by a burn. Tests:
  `BridgePerChainVaultTest`.
- **Decision 2 (Phase 2 consensus rules + fresh genesis):** **C1** one shared
  `BridgeLightClientStore.verifyFinalizedFromStates` verifier for mint, update,
  anchor, confirmation and branch replay, with a recent-start window of one
  validator withdrawal delay behind the target and branch-checkpoint conflict
  rejection; **C2** chain-agnostic `VaultSpendPolicy` servercore hook
  (`BridgeVaultSpendPolicy`) rejects vault spends outside a valid
  `VaultReleaseInfo` CROSSTANGLE in every block type; **H1 votes**
  `CasperService.bridgeSidecarVerdict` accepts and counts only a vote with a
  valid bridge sidecar on light-client chains (missing/unreadable sidecar votes
  are rejected at intake); **H2** one shared
  consensus limit (`BridgeValidatorSetCommitment.MAX_VALIDATORS = 64`) for
  commitments, snapshots, certificates, builder and activation. Regression
  tests: `BridgeLightClientStoreTest`, `BridgeVaultSpendPolicyTest`,
  `VaultSpendPolicyEnforcementTest`, `CasperBridgeSidecarFinalityTest`,
  `BridgeValidatorLimitTest`.

**Phase 3 C4 implemented (2026-12-25, approved):** the decentralized
vault-custody design in `plan/bridge-vault-custody-design-2026-12-25.md` is
implemented: deterministic release builder, `VaultReleaseRequest` /
`VaultReleasePartialSignature` wire protocol and L0 operator endpoints,
per-request partial-signature store and ordered P2SH combiner, coordinator
collection from `bridge.vaultOperatorUrls`, and a production startup guard
against a node holding `>= vaultM` matching private keys
(`bridge.allowColocatedVaultKeys=true` is dev/test only). Tests:
`VaultReleaseCustodyTest`. Production `prod.sh` supports per-host
`BRIDGE_VAULT_OPERATOR_PRIKEYS` and `BRIDGE_VAULT_OPERATOR_URLS`. The M
operators can still withhold a release (documented liveness limit); no L0
consensus rule changed.

### Review fixes (2026-12-25, sixth pass)

Critical/high findings F1-F4, F6 implemented on the working tree (F5 is design
only pending review). All consensus rules here are from genesis; every L0 and
L1 node must run the same image.

- **F1 old-proof replay (critical):** the recent-start window is now measured
  from `max(target epoch, branch latest epoch)` instead of the proof's own
  target, so a validly signed `0 -> 3 -> 4` chain is rejected once the branch is
  far ahead. The same rule is enforced by the local proof-fetch path
  (`verifyFinalizedChain`, used by `verifyL0AnchorRecord` and
  `fetchVerifiedL0Proof`). Re-validating an already-confirmed anchor for a
  delayed vault release uses `verifyConfirmedFromStates`, which keeps conflict
  rejection and finality linkage but skips the window so the release cannot be
  stranded. Full-history branch replay now walks reward beacons one at a time
  in ancestry order, matching the incremental snapshot path exactly; a parity
  test builds both paths on the same branch and asserts identical states.
  Tests: `BridgeLightClientStoreTest`, `AnchorServiceBranchStateTest`,
  `L1CrosstangleLightClientProofTest`.
- **F3 update validation/confirmation divergence (high):**
  `validateLightClientUpdate` now uses the shared `verifyFinalizedFromStates`
  verifier (window + conflict rejection) while keeping the must-advance check,
  so an update accepted by `checkFull` cannot be rejected at confirmation.
  Test: `L1CrosstangleLightClientProofTest#updateValidationEnforcesTheConfirmationWindowAndConflictRules`.
- **F2 65th validator halt (critical):** the shared active-stake derivation caps
  the eligible set at `BridgeValidatorSetCommitment.MAX_VALIDATORS` (64) via
  `StakeWeights.capActiveValidators`. Both the confirmed-tip and ancestry reads
  use the same cap and deterministic queue (activation epoch, then public key);
  an exit or slash activates the next queued validator and a reorg restores the
  same set. Proposer election, finality weights, rewards, slashing correlation
  and bridge boundary commitments all read this same set. Tests:
  `ActiveValidatorCapTest`, `ActiveValidatorCapDbTest`.
- **F4 sidecar read divergence (high):** unreadable target commitments or a
  failed sidecar read now raise `TransientCheckException` at vote intake and
  counting instead of silently excluding the vote; only a provably invalid
  sidecar is skipped. Test: `CasperBridgeSidecarFinalityTest`; the ORDER
  bootstrap fixture now attaches valid sidecars and re-signs after attaching
  them (`OrderGenesisBootstrapDbTest`).
- **F6 release-block spam (medium):** the pending-release check is extracted to
  `BridgeService.handlePendingRelease` and used by both `processPegOutBurn` and
  `submitVaultReleasePartial`, under a per-vault release lock that spans the
  check and pending-marker write. Repeated or concurrent submissions rebroadcast
  the one live release block; an obsolete release is still rebuilt. Test:
  `VaultReleaseCustodyTest#repeatedPartialSubmissionsAfterThresholdCreateOneLiveReleaseBlock`.
- **F5 bridge sidecar slashing (high, design):**
  `plan/bridge-sidecar-slashing-design-2026-12-25.md` specifies evidence for two
  conflicting bridge digests by one key or one digest contradicting a finalized
  checkpoint, plus the honest re-signing guard. Implementation follows review
  and a fresh-genesis cut.

### Follow-up fixes (2026-12-25, seventh pass)

- **F4 ordering and pruned canonical target:** `CasperService.foldVotes` now
  performs the canonical source/target boundary checks before the bridge sidecar
  gate, so an invented or losing-fork target vote is skipped without deferring
  the fold. For a canonical target whose block body was pruned,
  `bridgeSidecarVerdict` reconstructs the validator-set hash from the durable
  reward row and ancestry stake set; only genuinely unreadable durable data
  remains `UNAVAILABLE` and defers. Tests: `CasperBridgeSidecarFoldTest`
  (invented target, unknown fork target, pruned canonical target, deferral then
  convergence with an archive peer).
- **F2 zero-weight cap:** `StakeWeights.capActiveValidators` filters
  zero-effective-balance records before sorting and capping, so no zero-weight
  record holds one of the 64 active places or shrinks the bridge commitment.
  Tests: `ActiveValidatorCapTest#zeroWeightValidatorsDoNotHoldPlacesInTheCap`,
  and DB acceptance `ActiveValidatorCapFinalityDbTest` (65 deposits still
  commit a 64-validator boundary and advance finality).
- **F6 concurrent evidence:** `VaultReleaseCustodyTest#oneHundredConcurrentPartialSubmissionsCreateOneLiveReleaseBlock`
  runs 100 parallel submissions on 16 workers and asserts one persisted release
  block and 99 rebroadcasts.
- Mutation checks for the F4 ordering, F2 zero-weight filter and F6 per-vault
  lock all fail their regression tests when reverted; see
  `plan/verification/2026-12-25-bridge-review/README.md`.
- F5 slashing remains design-only pending operator review; no production
  deployment or multi-node drill was run.

### Review fixes (2026-12-25, eighth pass: N1–N4; F5 remains design only)

These four fixes close the 2026-12-25 eighth-pass bridge review. N1, N2 and
N4 change confirmation/acceptance behaviour and are from-genesis rules: every
L0 and L1 node must run the same image on a fresh cut. No production deployment
was run from agent work.

- **N1 anchor confirmation used node-local history (critical):**
  `L0AnchorHandler.confirm` now derives the confirming beacon's branch
  light-client states from its reward parent and passes them through
  `AnchorService.processReceivedAnchor` / `validateAndSaveAnchor`. Anchor
  validation, recording and light-client apply all use those branch states;
  a missing branch state fails closed instead of falling back to this node's
  mutable current/history rows. Newer-first and older-first confirmations of
  anchors in the same beacon, plus rollback, are covered end to end through
  `confirm()` in `L0AnchorHandlerLightClientOrderTest`.
- **N2 L1 self-anchor check read node-local checkpoint (critical):**
  `L1CrosstangleHandler` derives every checkpoint from the block's own branch
  anchor by walking reward ancestry (`prevRewardHash`) to the requested
  chainlength; epoch 0 uses the deterministic genesis. Missing block/header or
  incomplete ancestry throws `MissingDependencyException` (defer); a completed
  ancestry that proves a different checkpoint throws `BlockInvalidException`.
  No `getRewardConfirmedAtHeight` read remains in self-anchor checkpoint
  validation. Tests: `L1SelfAnchorBranchCheckpointTest` (two local forks, forged
  checkpoint, missing ancestry, epoch-0 local row ignored).
- **N3 L0 endpoint failover censorship (high):** `AnchorService` queries each
  L0 endpoint independently, collects every decodable state for the source
  chain, and `selectL0AnchorPlan` tries each candidate against locally
  buildable certificate chains and checkpoint fields, skipping lying/unusable
  candidates. `BridgeService.getRemoteBalances` queries every endpoint,
  unions lock candidates by outpoint, and still runs the existing block/value/
  destination/proof validation on each lock. Tests:
  `AnchorL0StateFailoverTest`, `BridgeBalanceEndpointMergeTest`.
- **N4 peg-out work ran inside L0 confirmation (high):** consensus confirmation
  now only records/confirms the anchor; it never calls `getAnchorByBlockHash`
  or `BridgeService.processPegOut`, so operator HTTP failures and release-block
  construction cannot abort confirmation. `PegOutRetryService` settles the
  confirmed anchor afterwards and repeated retries reuse the one pending release
  block. Tests: `AnchorConfirmRetryTest`,
  `PegOutRetrySettlementTest`.
- **F5 conflicting bridge signatures (high):** remains design-only per
  `plan/bridge-sidecar-slashing-design-2026-12-25.md`; no slashing code was
  added in this pass.

Verification (PostgreSQL available): `mvn -q -DskipTests package`,
`helper/check-layer-deps.sh`, `git diff --check`, all targeted N1–N4
regression tests, and mutation checks where reverting each N1–N4 fix makes its
new regression test fail. Full `mvn -B verify` passes `bigt-ai-core`,
`bigt-ai-servercore` and `bigt-ai-bridge` but remains red in `layer0-server`
on the pre-existing, unrelated
`AttestationStallReproIT#laggardVoteFarBelowChainEpochMustStillCount`: the
inactivity-leak v2 delta is subtracted from the already-updated stake row,
driving a bondless validator to zero weight so the F2 cap removes it. The
failing code is untouched by this pass and fixing it changes L0 consensus
weight derivation, so it requires explicit approval and the shared fresh
genesis cut. See `plan/verification/2026-12-25-bridge-review/README.md` for
counts and evidence.

### N3 failover follow-up (2026-12-25, ninth pass)

- `AnchorService.postAnchor` now posts each anchor independently to every
  configured L0 endpoint, so a lying first endpoint answering `200 {}` cannot
  swallow the anchor.
- `selectL0AnchorPlans` returns one plan per distinct usable L0 state (bounded
  to 8), and `postAnchor` builds and submits an anchor for each plan, so a
  stale first state or a real-but-too-new checkpoint cannot stop the honest
  state from being offered to L0.
- `BridgeService.getRemoteBalances` retains all per-endpoint lock candidates
  (no first-reply-by-outpoint shadowing), and `processPegInFromL0` stops after
  the first issued candidate per outpoint. `getRemoteBlock` verifies each
  endpoint's block independently and fails over on a wrong hash or missing
  `dataHex`.
- Tests: `AnchorL0StateFailoverTest` (independent posting, stale-first and
  too-new-first plans), `BridgeBalanceEndpointMergeTest` (false confirmed,
  wrong value, wrong block). Mutations to first-success posting, first-plan
  selection and first-reply-per-outpoint all fail these tests.
- N4 inactivity-leak double subtraction (approved): `DatabaseFullBlockStore`
  tracks bondless active rows whose weight base is the mutable stake row (no
  block hash, no configured genesis seed) and skips re-subtracting the `v2`
  weight-only leak delta that `applyInactivityLeak` already applied to that
  row. Configured genesis seeds keep subtracting their deltas from the genesis
  amount. Test: `BondlessLeakOnceDbTest`; `AttestationStallReproIT` passes
  (4/4) and full `mvn -B verify` is green including L1. This changes L0
  consensus weight derivation from genesis and requires the shared fresh-genesis
  cut on every node.

### Review fixes (2026-12-25, tenth pass: R1–R6)

- **R1 anchor behind an empty anchor:** `AnchorService.validateNewAnchorPosition`
  (shared by validation and confirmation) allows an anchor behind the latest
  light-client epoch only when it carries at least one burn; empty lagging
  anchors and same-epoch checkpoint forks remain invalid. Existing recent-start,
  branch-conflict and finality checks are unchanged.
- **R2 L0 endpoint merge:** `L0AnchorFetcher` queries/pages every endpoint
  independently, dedupes exact rows by value, keeps conflicting copies and
  sorts deterministically. `AnchorService.fetchConfirmedL0BurnIdentities` and
  `AnchorWatcherService` use it.
- **R3 orphaned trusted state fallback:** `BridgeLightClientStore.recentTrustedStates`
  (bounded newest-first current/history/bootstrap) is exposed through
  `ReqCmd.getBridgeStates` on L0/L1 dispatchers and used by L0 state fetching,
  anchor verification, lock-proof fetch and light-client update; out-of-window
  starts still fail.
- **R4 snapshot splitting:** snapshot rows no longer truncate history; oversized
  state lists are split into linked chunks under synthetic keys and
  reconstructed identically, so old burn releases remain valid.
- **R5 F5 slashing implementation:** `BridgeSigningRecord` + `SlashingService`
  predicates + `ServiceBaseCheck`/`StakeService` evidence acceptance/apply +
  `submitSlashingProof` support + honest signing guard in
  `ValidatorDutyService`. This is a consensus acceptance change from genesis.
- **R6 custody liveness and abuse limits:** operator signatures are collected
  outside the vault lock with a bounded parallel deadline and early threshold
  return, pending release is rechecked under the lock, balance candidates are
  capped per endpoint, and the `processPegOut` endpoint is admin-gated plus
  single-flight/rate-limited.

Tests: `L0AnchorFetcherTest`, `BridgeLightClientStoreTest` R3/R4 cases,
`BridgeSidecarSlashingTest`, `VaultReleaseCustodyTest` hanging-operator case;
existing bridge/layer0/servercore targets pass. R1/R5 require the shared
fresh-genesis, identical-image cut; no production deployment or multi-node
drill was run from agent work.

### Review fixes (2026-12-26, thirteenth pass: C1-C3)

The review found three critical defects. Phase 1 (C2), the Phase 2
script/doc guard plus L0/L1 startup bootstrap refusal, and Phase 3 (C1
genesis-committed lock list) are implemented. Phase 4 (side-by-side
per-L1-generation bootstraps bound to the L1 genesis hash for historical-anchor
replay) remains the only approval-gated item and is **not** implemented;
L1-only resets remain refused, so the coordinated cut is the supported path.

- **C2 (implemented, L1 producer only):** on light-client chains `AnchorService`
  no longer saves a self-anchor on L1 (`saveBlockPermissive` is skipped) and no
  longer consults L1 branch conflict winners or reposts a saved anchor. The
  anchor is built from fresh L0 state and posted straight to every configured
  L0 endpoint on each pass. An HTTP 200 is never treated as settlement proof:
  no `anchor_post_pending` row is written, and a legacy pending row is retired
  at the start of `postAnchor`. The burn remains eligible until L0 proves it
  `VERIFIED`. Tests: `AnchorLightClientRebuildTest` (hostile confirmed L1
  self-anchor with the burn conflict key is not reposted; HTTP 200 plus drop
  rebuilds a fresh anchor carrying the burn; lying plus honest endpoint still
  delivers; rebuilt anchor is accepted by L0 validation, releases the vault
  exactly once and a repeat release is rejected) and updated
  `AnchorL0StateFailoverTest`. Reverting only `AnchorService` makes these
  tests fail.
- **Phase 2 script/doc guard (implemented, no consensus change):**
  `prod-order.sh reset`, `prod-order-reset.sh reset` and `prod-social.sh reset`
  refuse an L1-only reset with a clear error before touching any container,
  database or topic, because the light-client bridge is genesis-enabled and an
  L1-only reset double-mints carried-over locks and strands L0 anchors. A
  coordinated L0+L1 cut must explicitly acknowledge it with
  `ORDER_RESET_WITH_L0=true` or `SOCIAL_RESET_WITH_L0=true`.
  `reset-order.md` and `l0-reset.md` now state that L0's stored L1 bootstrap must
  never be changed on a running L0 and that both chains are reset together.
- **C1 (implemented, L1 consensus and genesis):** `BridgeGenesisLock` plus
  `BIGT_AI_GENESIS_L1_BRIDGE_LOCKS` commits the pre-reset L1 lock list
  (`outpoint,amount,token,status` = `carried`/`consumed`) into the L1 genesis
  hash and handshake digest. `L1CrosstangleHandler.validateIssuance` rejects
  any mint of a listed lock (and `BridgeService` skips it in the producer);
  `validateBurnAgainstIssuedLock` allows one burn of a `carried` lock for its
  exact amount/token and rejects a `consumed` lock. Unlisted locks still mint
  once from a valid proof. Tests: `BridgeGenesisLockGenesisTest` and
  `C1GenesisLockConsensusTest`; malformed/duplicate lock files fail startup.
- **C3 (startup guard implemented; per-generation replay pending approval):**
  `BridgeLightClientStore.assertStoredBootstrapMatches` runs from every
  `BeforeStartup`/`OrderMatchBeforeStartup`. A changed bootstrap on a store
  with a persisted bootstrap marker, stored current state or full branch
  snapshot is refused with `bridge bootstrap preflight FAILED` naming both
  checkpoints; `loadSnapshotStates` also refuses to prepend a conflicting
  bootstrap instead of creating two epoch-0 checkpoints. Tests:
  `BridgeBootstrapStartupTest`. Keeping old and new source-L1 generations side
  by side for historical-anchor replay is an approval-gated L0 consensus
  change (Phase 4) and is not implemented; L1-only resets remain refused.
- **Still pending explicit approval:** Phase 4 C3 per-L1-generation bootstraps
  bound to the L1 genesis hash with old-generation replay. Until it lands,
  L1-only resets remain refused and every reset is a coordinated L0+L1 fresh
  cut.

### Review fixes (2026-12-26, fourteenth pass: closed findings 1-7)

Baseline: `4d461e04e` (thirteenth-pass C1/C2/C3 implementation). No
production deployment, fresh-genesis cut or multi-node drill was run from
agent work.

- **Finding 1 (stale bootstrap pinned by a coordinated reset):** `prod.sh
  reset` refuses a non-empty `BRIDGE_BOOTSTRAP_STATES` before any destructive
  step, so a fresh L0 store starts with no L1 specs and the new specs are
  added only after the L1 cuts. `prod-order.sh reset` and `prod-social.sh
  reset` fetch the fresh L0 spec from `getBridgeBootstrapState` and pass
  exactly that to every fresh L1 node (never an old exported value).
  `l0-reset.md` and `reset-order.md` now state the unset/record/clear sequence.
- **Finding 2 (ORDER old-genesis check when the container was gone):** the
  previous L0 hash now comes from `ORDER_PREVIOUS_L0_GENESIS` or the live
  container, never from `BRIDGE_BOOTSTRAP_STATES` (which carries the new
  spec). The script compares the live L0 spec's genesis hash against that
  recorded hash and refuses while L0 still serves the old genesis.
- **Finding 3 (missing bootstrap bypassed the guard and rejected valid
  mints):** `assertStoredBootstrapMatches` scans `bridge_light_client`
  keys for persisted state/markers/logs and refuses startup when a stored
  source chain has no configured bootstrap (empty or partly configured
  config). `prod.sh`, `prod-order.sh` and `prod-social.sh` inherit
  `BRIDGE_BOOTSTRAP_STATES` from the live container (then a peer) on restart.
  `branchStatesInternal` now throws `MissingDependencyException` when no
  bootstrap exists, so validation defers instead of returning a permanent
  fail state. Tests: `BridgeBootstrapStartupTest` (8 tests, including fresh
  empty store, stored snapshot missing config, dropped source chain and
  branch-replay deferral) and `L1CrosstangleLightClientProofTest` (valid mint
  defers after bootstrap loss).
- **Finding 4 (unsound collateral override and incomplete lock list):**
  `ORDER_L0_COLLATERAL_PRESERVED` is removed from all scripts and docs; a
  coordinated reset always requires `ORDER_RESET_KEEP_BIG=0`. The genesis
  lock list now merges the previous staged lock list (re-applying confirmed
  burns) with the current `vault` rows, so locks carried by an earlier
  genesis keep their C1 protection. A non-BIG lock whose value is not carried
  is refused unless the caller also carries the non-BIG tokens
  (`ORDER_RESET_TOKENS_CARRIED=true`, set by `prod-order-reset.sh` after its
  token snapshot).
- **Finding 5 (SOCIAL reset guard was only an assertion):**
  `prod-social.sh reset` now fetches L0's live bootstrap spec, compares its
  genesis hash against `SOCIAL_PREVIOUS_L0_GENESIS` (or the live container),
  refuses an unchanged L0, and passes the fresh `L0=<spec>` to the nodes.
- **Finding 6 (verification record contradicted implementation):** corrected
  in `plan/verification/2026-12-25-bridge-review/README.md`; results and gaps
  for this pass are recorded there.
- **Finding 7 (`reset-order.md` mixed procedures):** the coordinated cut and
  the legacy carry-over/token-recreation procedures are separated; the
  coordinated sequence no longer references a snapshot it never took, and
  `big-report` is required only for legacy carry-over.
- **Open owner actions (unchanged):** Phase 4 (per-generation bootstrap replay
  bound to L1 genesis) remains approval-gated and is not implemented; L1-only
  resets remain refused. The deployed-stack `RemoteBridgeDrillIT` with the C2
  attack is still required before the bridge opens; agent work did not run a
  deployment.

### Review fixes (2026-12-26, fifteenth pass: closed findings 1-7)

Baseline: `29708f3a9` plus the fifteenth-pass working tree. No production
deployment, fresh-genesis cut or multi-node drill was run from agent work.

- **Finding 1 (reset config loss before `cmd_down`):** `prod.sh`,
  `prod-order.sh` and `prod-social.sh` now capture and validate the full
  per-node configuration from the live containers before `cmd_down`: API key,
  DB password, bridge vault and per-chain/per-node custody keys, issuance
  pair, trusted L0 source, notifier, validator key and keystores staged to
  `/data`, plus the L1 genesis bootstrap. (The weak-subjectivity checkpoint is
  deliberately not captured; corrected in the sixteenth pass: a fresh genesis
  never inherits the old chain's finality pin.) All
  three refuse a missing bridge vault configuration before stopping
  containers, dropping databases or purging topics. `BRIDGE_BOOTSTRAP_STATES`
  is forwarded by `start_one` even when no vault is configured (social/order
  moved out of the `bridge_env` conditional and appends to the L1 bootstrap
  env rather than overwriting it). `l0-reset.md` says not to run `down` first and
  lists required exports. Fixture: `helper/prod/reset-guards-test.sh`.
- **Finding 2 (unknown-chain deferral):** `AnchorService.requireKnownBridgeSourceChain`
  rejects chains absent from the genesis-fixed `getBridgeVaultScripts()` map
  as `BlockInvalidException`; only a known chain with a missing bootstrap
  defers. Test: `L0AnchorUnknownChainTest` (unknown Invalid, known missing
  MissingCalculation).
- **Finding 3 (KEEP_BIG=0 non-BIG locks):** the carried non-BIG lock refusal
  in `snapshot_big` applies only when `ORDER_RESET_KEEP_BIG=1` and
  `ORDER_RESET_CARRYOVER=1`. Also fixed the bridge lock-list header redirect
  that dropped `outpoint,amount,token,status`; fixture verifies the header and
  first lock row.
- **Finding 4 (dead legacy reset):** `prod-order-reset.sh reset` (including
  `--dry-run`) exits immediately with a retired message; `prod-order.sh`
  removed unreachable carry-over branches and refuses `ORDER_RESET_KEEP_BIG=1`
  unconditionally; `reset-order.md` replaces the legacy procedure with
  retirement text and read-only diagnostics.
- **Finding 5 (verification):** added `BridgeBootstrapStartupDbTest` on real
  PostgreSQL for the empty-prefix `pos_state` scan. Full
  `mvn -B -Pcontract verify` passed with PostgreSQL 16.4 and `DB_NAME=layer0`:
  2898 tests, 0 failures, 0 errors, 27 skipped; package builds, layer guard,
  script syntax and `helper/prod/reset-guards-test.sh` (11 passed) also pass.
- **Finding 6 (docs):** `l0-reset.md` §3a states the node checks only its own
  configured value against persisted state and cannot see the live container;
  the verification README records separate status for the L0 startup check
  and C1 genesis approval instead of treating a general instruction as
  item-specific approval.
- **Finding 7 (open owner actions):** Phase 4 per-generation bootstrap replay
  remains approval-gated and unimplemented; L1-only resets remain refused.
  `RemoteBridgeDrillIT` with the C2 attack still must pass on a deployed stack
  before the bridge opens.

### Review fixes (2026-12-26, sixteenth pass: closed findings 1-5)

Baseline: `3f020116c` plus the sixteenth-pass working tree. No production
deployment, fresh-genesis cut or multi-node drill was run from agent work.

- **Finding 1 (L0 reset `start_one` unbound `pk` and undefined `ssh_run`):**
  `prod.sh start_one` initializes `local pk=""` and probes the host-staged
  keystore with `remote` (not the undefined `ssh_run`), so a keystore-only L0
  validator starts instead of aborting after the databases are dropped.
  Fixture: `t_prod_start_one_keystore_no_hex`.
- **Finding 2 (old weak-subjectivity pin carried into a fresh L0 genesis):**
  `prod.sh reset` refuses an exported `POS_WEAKSUBJECTIVITYCHECKPOINT` before
  any container, database or topic work, and `capture_live_node_config` no
  longer copies the live container's pin. `l0-reset.md` records the pin as unset
  for a coordinated reset; the capture fixture expects an empty pin and the
  reset fixture proves the refusal.
- **Finding 3 (documented SOCIAL reset deployed the old default image):**
  `prod-social.sh` now requires an explicit `IMAGE_TAG` for `up`, `up-one` and
  `reset` (the baked-in `0.6.87` default is gone) and pulls the pinned image on
  every host before `cmd_down`; `cmd_up`/`start_one` reuse that per-host pull
  and a later registry failure falls back to the cached pinned tag only when
  present. `l0-reset.md` and `reset-order.md` include `IMAGE_TAG` in the SOCIAL
  reset commands.
- **Finding 4 (SOCIAL reset lost a non-default DB password):**
  `prod-social.sh` passes `DB_PASSWORD` as `-e DB_PASSWORD` (env, never
  `--db.password` on the command line), and `capture_live_node_config`
  recovers the password from the live env or a legacy `--db.password=...`
  argument. If a live container cannot be read and `DB_PASSWORD` was not
  exported, `reset` refuses before `cmd_down`; `start_one` also inherits a live
  DB password on a restart. Fixtures cover env, legacy args, refusal and the
  env forwarding.
- **Finding 5 (SOCIAL reset accepted a missing API key):** `cmd_reset` checks
  `SERVER_APIKEY` per node on Mainnet after capture and before `cmd_down`
  (with the `ALLOW_NO_APIKEY=true` opt-out), matching the L0/ORDER gate.
  Fixture: `t_social_missing_api_key_refused`.
- **Verification:** `helper/prod/reset-guards-test.sh` -> 19 passed, 0 failed
  (eight new fixtures); nine mutation checks reverting each fix make the
  matching fixture fail; `bash -n`, `helper/check-layer-deps.sh`,
  `git diff --check` and `mvn -q -DskipTests package` pass. PostgreSQL is not
  available in this environment, so `mvn -B -Pcontract verify` was not rerun in
  this pass; the fifteenth-pass PostgreSQL run remains the last full-suite
  record.
- **Open owner actions (unchanged):** Phase 4 per-generation bootstrap replay
  remains approval-gated and unimplemented; L1-only resets remain refused.
  `RemoteBridgeDrillIT` with the C2 attack still must pass on a deployed stack
  before the bridge opens.

### Review fixes (2026-12-27, twenty-eighth pass: connect review C1-C5 fixed; C6-C8 open)

Baseline: `9e21ac25d` plus this pass's working tree. No production
deployment, fresh-genesis cut, image push or node reset was run from agent
work. No consensus acceptance rule or schema changed.

| Finding | Fix | Tests / mutation evidence |
|---|---|---|
| **C1** endpoint `confirmed` flags gated light-client verification | `AnchorWatcherService.watchAnchors` verifies every candidate in light-client mode (confirmed rows first, then unconfirmed newest-first, bounded to 16 unconfirmed checks per pass with a rotation cursor), adopts only on `VERIFIED`, and records the verified row as locally confirmed. `BridgeService.processPegInFromL0` skips `!output.isConfirmed()` only on the legacy path; light-client mints are gated by `fetchVerifiedL0Proof` plus the existing block/value/chain checks. | `AnchorWatcherLightClientTest` (3), `BridgeLightClientProducerTest` C1 cases (3). Mutations: restoring the watcher skip fails 2/3; restoring the peg-in skip fails 3/5. |
| **C2** producers verified against node-local state | `BridgeService` derives `branchIssuanceStates` at the current confirmed beacon (`bridgeBranchStates`) and verifies `postLightClientUpdate` / `fetchVerifiedL0Proof` candidates with the shared `verifyFinalizedFromStates` (recent-start window + branch-conflict rejection), bounded newest-first candidate starts inside the window. An update must strictly advance the branch latest; the local `current` row is no longer consulted. | `BridgeLightClientProducerTest` orphaned-local-current cases: update and mint both pass L1 `checkFull`. Mutation reverting `bridgeBranchStates` to `recentTrustedStates` fails 2/5. |
| **C3** `verifyChainTo` empty-chain path ignored `expectedRoot` | Empty-chain matches (current/bootstrap/history) now go through `requireExpectedRoot`; a non-zero expected root must equal the matched state's `confirmedBlocksRoot`. The non-empty path shares the helper. Audit: `verifyFinalizedFrom`, `verifyFinalizedFromStates`, `verifyConfirmedFromStates` and `verifyFinalizedChain` enforce the supplied root on the finality link. | `BridgeLightClientStoreTest#emptyChainVerificationStillBindsTheExpectedConfirmedRoot` (history, current, bootstrap; zero-root compatibility). Mutation removing the empty-path check fails it. |
| **C4** bootstrap spec derivation differed from consensus | `BridgeBootstrapSupport.currentChainSpec(params, store)` reads the store-backed genesis active set (`getActiveStakeDepositsOnAncestryAtPosition` at genesis) and encodes it via `BridgeValidatorSetCommitment.fromStakeRecords`; the config-only fallback builds seed records and applies `StakeWeights.capActiveValidators` before encoding. `BaseDispatcherController.getBridgeBootstrapState` passes the store. | `BridgeBootstrapSupportTest`: 65 configured validators match the consensus-capped 64 set; the store-backed set follows consensus, not raw configuration; the existing raw-weight test is unchanged. Mutations: dropping the cap throws `too many validators: 65`; ignoring the store fails the store-backed case. |
| **C5** no recovery bootstrap beyond epoch 0 | `BridgeBootstrapSupport.checkpointSpec` derives `epoch:checkpointHash:validatorSetHex` for an existing checkpoint from the boundary reward and `activeValidatorsForBoundary`, verifying the committed `validatorSetHash`. `specForRequest` keeps `{}`/empty body as the epoch-0 genesis spec and accepts `{"epoch":N}` or `{"latestFinalized":true}` (`CasperService.finalizedAnchorOnAncestry`). Receivers keep zero-root bootstrap semantics; proofs starting there finalize a later epoch. | `BridgeBootstrapSupportTest#checkpointSpecDerivesCheckpointHashAndValidatorSetInExistingFormat`; `BridgeCheckpointBootstrapRecoveryTest` (fresh light client verifies a proof starting at epoch 5, bootstrap root is zero, finalizing the bootstrap epoch itself fails). Mutation reverting epoch > 0 to the genesis spec fails the derivation test. |

**C6/C7/C8 remain open (not changed in this pass):** Phase 4
per-L1-generation bootstrap replay is still approval-gated and unimplemented;
L1-only resets remain refused. The deployed-stack `RemoteBridgeDrillIT` with
the C2 attack has not been run (no agent deployment). Vault M-of-N operators
can still withhold releases (liveness limit; separate keyless vault design).

Verification: see `plan/verification/2026-12-25-bridge-review/README.md`
(twenty-eighth pass).

### Review fixes (2026-12-27, twenty-ninth pass: latest review findings 1-4)

Baseline: `fb605256a` plus this pass's working tree. No production
deployment, fresh-genesis cut, image push or node reset was run from agent
work. No consensus acceptance rule or schema changed.

| Finding | Fix | Tests / mutation evidence |
|---|---|---|
| **1 (high)** C1 anchor verification: confirmed-row flood consumed the budget and changing-hash flood reset the rotation | `AnchorWatcherService` uses ONE bounded, rotated budget (16) over ALL light-client rows regardless of the endpoint `confirmed` flag; rotation resumes after the last checked row hash and falls back to the saved sorted position when hashes change every pass. | `AnchorWatcherLightClientTest` (5). Mutations: disabling the budget fails 3/5; resetting the absent-hash cursor fails the changing-hash flood test. |
| **2 (high)** C1 peg-in: endpoint-ordered candidates let a lying first endpoint consume the poll budget | `BridgeService.getRemoteBalances` round-robin interleaves candidates with source endpoint tags (rotating the lead endpoint each poll); `processPegInFromL0` charges each candidate to its source endpoint's fair work share and bounds the candidate deadline. | `BridgeBalanceEndpointMergeTest#lyingEndpointFakeFloodDoesNotStarveTheHonestLock` (1000 fake UTXOs + slow block replies). Mutation reverting the interleave + work share fails with timeout. |
| **3 (medium)** C5 zero-root finalization at a recovery bootstrap | `BridgeLightClientStore.verifyFinalizedFromInternal` rejects null/`ZERO_HASH` finalized confirmed-block roots; `verifyChainTo` keeps ZERO-as-absent. `BridgeLightClientDrillDbTest` fixture now finalizes a later epoch with a real root. | `BridgeCheckpointBootstrapRecoveryTest#updateCannotClaimZeroRootFinalizationAtTheRecoveryBootstrapEpoch` (shared verifier + L1 update `checkFull`); DB drill. Mutation removing the zero-root check fails the new test. |
| **4 (medium)** C5 explicit `{"epoch":N}` bootstrap was not required to be finalized | `BridgeBootstrapSupport.checkpointSpec` requires epoch > 0 to be at/below `latestFinalizedEpoch`; epoch 0 and `{"latestFinalized":true}` unchanged. | `BridgeBootstrapSupportTest#explicitEpochBootstrapRejectsAnUnfinalizedCheckpoint`; mutation removing the gate fails its message assertion. |

**C6/C7/C8 remain open (not changed in this pass):** Phase 4
per-L1-generation bootstrap replay is still approval-gated and unimplemented;
L1-only resets remain refused. The deployed-stack `RemoteBridgeDrillIT` with
the C2 attack has not been run (no agent deployment). Vault M-of-N operators
can still withhold releases (liveness limit; separate keyless vault design).

Verification: see `plan/verification/2026-12-25-bridge-review/README.md`
(twenty-ninth pass).

### Review fixes (2026-12-27, thirtieth pass: latest review findings 1-2)

Baseline: `71e4de2a4` plus unrelated working-tree changes and this pass's
bridge edits. No production deployment, fresh-genesis cut, image push or node
reset was run from agent work. No consensus acceptance rule or schema changed.

| Finding | Fix | Tests / mutation evidence |
|---|---|---|
| **1 (high)** C1 anchor starvation: promoting the last checked hash to the front each pass defeated the rotation and foreign-chain rows entered the budget | `AnchorWatcherService` no longer orders by the endpoint-controlled `l1Height` or resets rotation from a last-checked hash. Rows are filtered to this chain id, then scheduled by own attempt state: established identities before brand-new ones, then last-attempted pass, first-seen pass and a stable per-row identity key. A promoted/replaced row is a new identity behind established rows; a stable set rotates fairly. | `AnchorWatcherLightClientTest` (7: new promoted-last-checked-hash and foreign-chain filter regressions; existing flood/changing-hash cases now assert bounded adoption). Mutations: restoring l1Height ordering fails the promoted-hash test; dropping the chain filter fails the foreign-chain test. |
| **2 (medium)** C5 recovery bootstrap was only usable on a fresh store because the startup preflight refused every changed bootstrap marker/current/snapshot | `BridgeLightClientStore.assertStoredBootstrapMatches` accepts a strictly newer recovery bootstrap on an existing store when no state at its epoch conflicts and no proven state is ahead of it; same-epoch forks, backward moves after an advance, and recovery epochs behind a proven state are refused. The new marker is pinned after startup. Operator procedure documented in `helper/prod/l0-reset.md` "Recovery bootstrap advance" and `helper/prod/reset-order.md`. | `BridgeBootstrapStartupTest` (11: stale store starts with a newer recovery spec and verifies a proof from it; same-epoch fork/backward advance refused; branch-state conflict refused; bootstrap behind proven state refused). Mutation: restoring the old marker refusal fails the stale-store recovery test. |

**C6/C7/C8 remain open (not changed in this pass):** Phase 4
per-L1-generation bootstrap replay is still approval-gated and unimplemented;
L1-only resets remain refused. The deployed-stack `RemoteBridgeDrillIT` with
the C2 attack has not been run (no agent deployment). Vault M-of-N operators
can still withhold releases (liveness limit; separate keyless vault design).

Verification: see `plan/verification/2026-12-25-bridge-review/README.md`
(thirtieth pass).

### Review fixes (2026-12-27, thirty-first pass: latest review findings 1-3)

Baseline: `575284c43` plus unrelated working-tree changes and this pass's
bridge edits. No production deployment, fresh-genesis cut, image push or node
reset was run from agent work. No consensus acceptance rule or schema changed.

| Finding | Fix | Tests / mutation evidence |
|---|---|---|
| **1 (high)** C5 recovery-bootstrap advance discarded pre-recovery ancestry, so historical anchors, delayed `VaultReleaseInfo` releases and historical issuance blocks stopped validating | `BridgeLightClientStore` now keeps every trusted bootstrap: configured specs (pipe-separated `0:<hash>:<set>|N:<hash>:<set>`, oldest first), the persisted marker, and a `bootstrap_history:` row written before a recovery marker replaces the old one. `trustedBootstraps` merges them ascending by epoch and rejects conflicts. Replay starts from the earliest trusted checkpoint, snapshot loading keeps earlier trusted bootstraps in front of later snapshots, and `verifyFromStates`/`verifyChain`/`verifyFinalizedChain` search all trusted starts. `AnchorService`, `L0AnchorHandler`, `L1CrosstangleHandler` and `BridgeService` candidate starts pass the trusted set. The advance still refuses a recovery epoch behind any proven state. Operator guidance in `helper/prod/l0-reset.md` and `helper/prod/reset-order.md`: existing stores retain the old bootstrap automatically; fresh nodes need both checkpoints in one entry. | `BridgeRecoveryHistoryReplayTest` (2: advance keeps epoch-0 base, historical anchors/issuance blocks replay, recovery proofs still verify, fresh node with multi-spec syncs), `BridgeBootstrapStartupTest#recoveryAdvancePreservesPreRecoveryBootstrapForHistoricalReplay`, `L0VaultReleaseRecoveryHistoryTest` (delayed vault release against a pre-recovery L0 anchor). Mutation: disabling `bootstrap_history:` persistence failed all 3 recovery tests (`BridgeRecoveryHistoryReplayTest` 2, `BridgeBootstrapStartupTest` 1). |
| **2 (medium)** `StoredBootstrapCheck.unresolvedConflict` let `matchingAtConfiguredEpoch` short-circuit the `aheadState` refusal | `unresolvedConflict` now refuses whenever the configured recovery epoch is greater than 0 and any proven state is ahead of it, regardless of a matching historical checkpoint. Genesis epoch 0 keeps its legacy behavior. | `BridgeBootstrapStartupTest#recoveryBootstrapBehindProvenStateWithMatchingHistoryIsRefused`. Mutation: restoring the `matchingAtConfiguredEpoch ||` short-circuit failed that test. |
| **3 (medium)** global contract verification was not clean on this tree | `mvn -B -Pcontract verify` with PostgreSQL was rerun against the current tree. `bigt-ai-core` passed (590 tests, 8 skipped); `bigt-ai-servercore` then failed on unrelated concurrent staking work (`ConfirmSnapshotLeakDomainTest`, `SlashConfirmingPositionTwoStoreDbTest`, `AnchorStakeReadDbTest`, `LeakedSeedWeightStoreDbTest`, `ConfirmLeakEpochDomainDbTest`; the staking files changed while the run was active). `mvn -B -Pcontract -rf :bigt-ai-bridge verify` then passed `bigt-ai-bridge` (292 tests) before `layer0-server` hit unrelated staking slash failures in `PoSTest`. | See `plan/verification/2026-12-25-bridge-review/README.md` (thirty-first pass). The global 0-failure criterion remains open until the concurrent staking changes settle. |

**C6/C7/C8 remain open (not changed in this pass):** Phase 4
per-L1-generation bootstrap replay is still approval-gated and unimplemented;
L1-only resets remain refused. The deployed-stack `RemoteBridgeDrillIT` with
the C2 attack has not been run (no agent deployment). Vault M-of-N operators
can still withhold releases (liveness limit; separate keyless vault design).

Verification: see `plan/verification/2026-12-25-bridge-review/README.md`
(thirty-first pass).

### Review fixes (2026-12-27, thirty-second pass: latest review findings 1-3)

Baseline: `7791e5ebe` plus unrelated working-tree changes and this pass's
bridge edits. No production deployment, fresh-genesis cut, image push or node
reset was run from agent work. No consensus acceptance rule or schema changed.

| Finding | Fix | Tests / mutation evidence |
|---|---|---|
| **1 (high)** global contract verification not cleanly recorded | Full `mvn -B -Pcontract verify` with isolated PostgreSQL rerun on this tree, together with `mvn -q -DskipTests package`, `helper/check-layer-deps.sh`, `git diff --check` and `helper/prod/reset-guards-test.sh`. The run completed all 10 modules (3019 tests, 2 failures, 1 error, 27 skipped, with `-Dmaven.test.failure.ignore=true` to reach downstream modules); the three failing tests are outside the bridge code and trace to the concurrent staking active-set/leak changes plus one l1-social full-run flake that passes in isolation. | See `plan/verification/2026-12-25-bridge-review/README.md` (thirty-second pass) for counts and results. The global all-green criterion remains open on the unrelated staking failures. |
| **2 (medium)** repeated recovery advances left fresh nodes unable to reproduce the retained trusted-start list (`0\|10` missing epoch 5) | `BridgeLightClientStore.bootstrapSpecList` emits every retained bootstrap checkpoint (configured segments, pinned marker and `bootstrap_history`) pipe-separated oldest first; `recentTrustedStates` also includes every trusted bootstrap so the fallback proof builders see each trusted start. The bridge module registers a servercore `BridgeRetainedBootstrapProvider` so `getBridgeBootstrapState` with `{"sourceChainId":"<id>","retained":true}` returns that full list, and `BridgeBootstrapSupport.specForRequest` accepts that retained request only with a `sourceChainId` (rejecting epoch/latestFinalized combinations). `helper/prod/l0-reset.md` and `helper/prod/reset-order.md` now require listing every retained checkpoint oldest first and setting the exact full value on every node. | `BridgeBootstrapStartupTest#repeatedRecoveryAdvancesRetainEveryCheckpointAndFreshNodeVerifiesIntermediateProof` (two advances, retained list `[0,5,10]`, endpoint output, fresh node configured from it verifies a proof starting at epoch 5, `0\|10` fails the same proof, recent trusted states carry epochs `[10,5,0]`) and `BridgeBootstrapSupportTest#retainedBootstrapRequestListsSegmentsAndValidatesArguments`. Mutation: emitting only the active bootstrap segment failed the new test. |
| **3 (low)** `bootstrap()` returns the highest configured segment but L1 epoch-0 validation used it as the genesis set | Added `BridgeLightClientStore.genesisBootstrap` (explicit epoch-0 segment selector) and `L1CrosstangleHandler.chainValidatorSetAt` epoch 0 fallback uses it; `bootstrap()` is documented as the active (highest-epoch) trust anchor. | `L1SelfAnchorBranchCheckpointTest#epochZeroValidatorSetFallsBackToGenesisSegmentNotARecoveryCheckpoint`. Mutation: reverting to `bootstrap()` failed the new test. |

**C6/C7/C8 remain open (not changed in this pass):** Phase 4
per-L1-generation bootstrap replay is still approval-gated and unimplemented;
L1-only resets remain refused. The deployed-stack `RemoteBridgeDrillIT` with
the C2 attack has not been run (no agent deployment). Vault M-of-N operators
can still withhold releases (liveness limit; separate keyless vault design).

Verification: see `plan/verification/2026-12-25-bridge-review/README.md`
(thirty-second pass).
