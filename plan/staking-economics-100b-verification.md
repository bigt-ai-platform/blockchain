# Staking 100B Plan Verification

Status: working-tree verification only. No production activation, no genesis
cut, and no image rollout was performed.

This document records the checks run for the partial implementation described
in `plan/staking-economics-100b.md` section 11.

## 1. Test coverage

Core economics and scheduling (`bigt-ai-core`):

- `StakePlanParametersTest`: constants (1024 seats, 1M BIG bond, 32M BIG
  effective cap, 256-epoch lease, 500 bps hysteresis, churn 4), ranked
  admission, minimum-bond filtering, duplicate-key canonicalisation, lease
  expiry/grace, hysteresis-only ranking, and displaced-incumbent re-entry.
- `StakeSeatSelectionTest`: bootstrap staggering and deterministic seat
  transitions.
- `ActiveValidatorCapTest`: cap selection and ordering.
- `AttestationScheduleTest`: exact round-robin balance when seats are a
  multiple of slots per epoch, deterministic permutation, sparse-set
  compatibility, and edge cases.
- `AttestationScheduleServiceTest`: server resolver uses the frozen seat view,
  balances a full 8-seat/8-slot set exactly, binds authenticity to the
  scheduled slot, and derives deterministic boundary/epoch seeds.
- `BridgeValidatorSetTreeTest`: full-set Merkle-sum root, quorum/recommended
  `k` constants, and weighted point sortition.
- `BridgeCommitteeCertificateTest`: quorum certificate verification and
  fail-closed behavior for missing points, duplicate signers, wrong points,
  tampered proofs, and bad ML-DSA signatures.

Fixed-supply penalty transfer (`bigt-ai-servercore` / `bigt-ai-store`):
- `PenaltySinkTest`: deterministic chain-derived reserve address and P2PKH
  script.
- `ValueRealLeakExitTest`: the reduced replacement bond plus the protocol
  reserve output equal the burned bond value, and the reserve receives exactly
  the leaked weight reduction.
- `SlashConfirmingPositionTwoStoreDbTest`: refund, whistleblower reward and
  reserve remainder sum to the seized bond value.
- `SpentBondNotConfiscatedDbTest` and `UnwindAncestryReadFailureDbTest`:
  no reserve output is minted for a zero seizure, and unwind removes the
  reserve output alongside the refund and reporter rows.

Server integration (`bigt-ai-servercore`):

- `ActivationChurnLimitTest`, `AncestryChurnReplayTest`,
  `RejectedStakeJoinSlotTest`, `PosConsensusHardeningTest`: unified churn and
  correlation windows.
- `ElectionSnapshotDomainTest`, `ElectionSnapshotReadPathTest`,
  `ValidatorSnapshotRevealCommitmentTest`: snapshot fields including
  `leaseEndEpoch`, seat snapshots, and lazy derived snapshots with lease
  state.
- `BridgeBootstrapSupportTest`: genesis validator weights and bridge bootstrap
  fixtures.
- Vote intake, embedded-attestation, duty, and slashing paths:
  `AttestationByteBoundsPathsTest`, `BridgeSidecarVoteIntakeTest`,
  `CasperFutureSlotVoteTest`, `CasperVoteFloodTest`, `P2PRelayVoteKeyTest`,
  `EmbeddableAttestationsTest`, `EmbeddedAttestationAgeTest`,
  `EmbeddedAttestationCacheTest`, `EmbeddedAttestationListCollisionTest`,
  `BeaconBridgeSidecarVoteValidationTest`, `BlockInvalidVerdictEndToEndTest`,
  `BridgeSidecarLifecycleTest`, `BridgeSidecarSlashAnchorParityTest`,
  `ChainEquivocatorBranchScopeTest`, `IntraBeaconLifecycleConflictTest`,
  `NoopSlashLifecycleFactTest`, `PrunedAnchorSeedWeightTest`,
  `StoreReadFailureDefersSolidityTest`, `TransitionRetryDurabilityTest`,
  `VerificationCacheContextIsolationTest`.
- `ActiveValidatorCapFinalityDbTest`, `ActiveValidatorCapDbTest`,
  `BootstrapProposerCapDbTest`, `SlashConfirmingPositionTwoStoreDbTest`,
  `SlashRefundClampTest`, `RefundPayeeTest`, `SpentBondNotConfiscatedDbTest`,
  `TwoNodeConvergenceDbTest`: database-backed admission, finality, slashing,
  refund and convergence checks with the new minimum bond.

The database fixtures were rebased from legacy small amounts to
`StakeWeights.MIN_STAKE` (and from the old one-join/one-exit churn cap to the
shared minimum churn of 4) so the tests exercise the implemented 100B seat
economics instead of silently producing empty active sets.

Layer 0 integration fixtures (`layer0-server`) were rebased to the same seat
rules:

- `GenesisGateMatrixIT`: epoch-0 joins are bounded by the minimum churn limit
  of 4, so all four real STAKE blocks apply immediately alongside the genesis
  seed and none is deferred.
- `AttestationStallReproIT` and the shared test harness
  `RewardService.ensureTestProposer`: the 10-epoch, no-attestation chains run
  the inactivity leak, so bootstrap and test validators are funded at
  `StakeWeights.MAX_EFFECTIVE_BALANCE`; a minimum-sized deposit is leaked
  below the active-set minimum and loses the only proposer mid-test.

Bridge fail-closed behavior (`bigt-ai-bridge`):

- `BridgeValidatorLimitTest`: commitment limit raised to 1024 while the
  full-list certificate path stays fail-closed at 64 signers.
- `BridgeCertificateBudgetAndRetentionTest`: certificate budget and retention
  with the new commitment constant.

## 2. Commands run

Clean targeted server/core run:

```bash
mvn -q -Dsurefire.failIfNoSpecifiedTests=false \
  -pl bigt-ai-servercore -am clean test \
  -Dtest=StakePlanParametersTest,ActivationChurnLimitTest,AncestryChurnReplayTest,RejectedStakeJoinSlotTest,PosConsensusHardeningTest,ElectionSnapshotDomainTest,ElectionSnapshotReadPathTest,ValidatorSnapshotRevealCommitmentTest,BridgeBootstrapSupportTest,StakeSeatSelectionTest,ActiveValidatorCapTest,AttestationScheduleTest,BridgeValidatorSetTreeTest
```

Result: passed.

Clean targeted bridge run:

```bash
mvn -q -Dsurefire.failIfNoSpecifiedTests=false \
  -pl bigt-ai-bridge -am clean test \
  -Dtest=BridgeValidatorLimitTest,BridgeCertificateBudgetAndRetentionTest
```

Result: passed.

Full core unit suite:

```bash
mvn -q -pl bigt-ai-core test
```

Result: passed.

Full servercore suite after migrating finality, leak, reward, slashing,
churn-count and fork-choice consumers to `SlotService.seatValidatorsForEpoch`:

```bash
DB_HOSTNAME=127.0.0.1 DB_PORT=55432 DB_USERNAME=root DB_PASSWORD=test1234 \
  mvn -B -pl bigt-ai-servercore \
  -Dgossip.port=29193 -Dpeer.udpPort=29403 -Dpeer.tcpPort=29404 test
```

Result: passed (1,388 tests, 0 failures, 0 errors). The suite includes
`ElectionSnapshotReadPathTest` cases proving frozen-seat lookup across a
slot/chain epoch lag, the GHOST fork-choice weight read from that frozen
snapshot, and the slashing-denominator immunity to local exit columns.

Targeted fixed-supply penalty sink run:

```bash
DB_HOSTNAME=127.0.0.1 DB_PORT=55432 DB_USERNAME=root DB_PASSWORD=test1234 \
  mvn -q -pl bigt-ai-servercore -am \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=PenaltySinkTest,ValueRealLeakExitTest,LeakRevertRestoresBondTest,LeakRecordDomainTest,SlashConfirmingPositionTwoStoreDbTest,SpentBondNotConfiscatedDbTest,UnwindAncestryReadFailureDbTest,SlashRefundClampTest,LeakBondHistoricalWeightTest \
  test
```

Result: passed.

Targeted server/core run after the balanced-schedule integration and bridge
certificate addition:

```bash
mvn -q -Dsurefire.failIfNoSpecifiedTests=false \
  -pl bigt-ai-servercore -am test \
  -Dtest=BridgeCommitteeCertificateTest,BridgeValidatorSetTreeTest,AttestationScheduleTest,AttestationScheduleServiceTest,ElectionSnapshotReadPathTest,BridgeSidecarVoteIntakeTest,EmbeddedAttestationCacheTest,EmbeddableAttestationsTest
```

Result: passed.

Repo guards:

```bash
helper/check-layer-deps.sh
mvn -q -DskipTests package
```

Result: passed.

Full `mvn -B verify` with PostgreSQL-backed tests:

```bash
DB_HOSTNAME=127.0.0.1 DB_PORT=55432 DB_USERNAME=root DB_PASSWORD=test1234 \
  mvn -B -Dgossip.port=29093 -Dpeer.udpPort=29303 -Dpeer.tcpPort=29304 verify
```

Result: passed. All reactor modules succeeded (`bigt-ai-core`,
`bigt-ai-servercore`, `bigt-ai-bridge`, `layer0-server`,
`l1-order-server`, `l1-payment-server`, `l1-social-server`). A dedicated
PostgreSQL instance and distinct gossip/P2P ports isolated this run from other
verification jobs sharing the host; the default ports and database names are
unchanged for the committed tree. The same command was rerun after the
frozen-seat consumer migration: **1,388 servercore tests, 0 failures, 0
errors** and all reactor modules passed (18:04 min). It was rerun again after
the fixed-supply penalty-sink transfer: **1,389 servercore unit tests plus 16
servercore integration tests, 0 failures, 0 errors**; all eight reactor
modules succeeded (22:39 min; `bigt-ai-core` 590 tests with 8 skipped,
`bigt-ai-bridge` 294, `layer0-server` 287 unit with 10 skipped plus 98
integration with 1 skipped, `l1-order-server` 245 unit with 8 skipped plus 3
integration, `l1-payment-server` 4, `l1-social-server` 62).

## 3. Not verified / intentionally deferred

- Live consensus paths use the balanced schedule; a multi-node network test
  and activation drill are still required before any production cut.
- Real-store end-to-end reorg/branch verification of seat-snapshot evolution
  is still required before activation. Finality, inactivity, reward,
  slashing-denominator, churn-count and fork-choice consumers now read the
  frozen seat snapshot (unit tests cover chain-vs-slot epoch lookup, the
  GHOST consumer, and local-exit immunity of the slashing denominator).
- Bridge full-list certificate wire/light-client integration is not switched
  to `BridgeCommitteeCertificate` yet; the certificate budget and `K` choice
  remain operator decisions.
- The 0.5 BIG base fee is already in `MainNetParams`; the fixed-supply
  penalty sink is implemented as a deterministic protocol-reserve transfer for
  slashing and inactivity leaks. The optional 85/15 voter/proposer split is
  still not implemented. Penalty-sink and fee-base changes still require
  operator approval and a fresh genesis before production activation.
- Delegation and pools are not implemented.
- Fresh-genesis and production rollout procedures are operator work and were
  not exercised.
