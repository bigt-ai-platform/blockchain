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
  multiple of slots per epoch, deterministic permutation, and edge cases.
- `BridgeValidatorSetTreeTest`: full-set Merkle-sum root, quorum/recommended
  `k` constants, and weighted point sortition.

Server integration (`bigt-ai-servercore`):

- `ActivationChurnLimitTest`, `AncestryChurnReplayTest`,
  `RejectedStakeJoinSlotTest`, `PosConsensusHardeningTest`: unified churn and
  correlation windows.
- `ElectionSnapshotDomainTest`, `ElectionSnapshotReadPathTest`,
  `ValidatorSnapshotRevealCommitmentTest`: snapshot fields including
  `leaseEndEpoch` and seat snapshots.
- `BridgeBootstrapSupportTest`: genesis validator weights and bridge bootstrap
  fixtures.
- `ActiveValidatorCapFinalityDbTest`, `ActiveValidatorCapDbTest`,
  `BootstrapProposerCapDbTest`: database-backed admission and finality checks.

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

Repo guards:

```bash
helper/check-layer-deps.sh
mvn -q -DskipTests package
```

Result: passed.

`mvn -B verify` with PostgreSQL-backed tests is not claimed here; it requires
the database environment described in `AGENTS.md` and must be run before any
activation decision.

## 3. Not verified / intentionally deferred

- Live consensus paths still use the legacy assigned-slot rule and legacy
  full-list bridge certificates. Their balanced-schedule and full-set-tree
  integrations have no end-to-end network test yet.
- Reorg/branch behavior of seat snapshots against a real store is not yet
  covered end to end.
- Fee/reward policy changes (0.5 BIG base fee, 85/15 split, sink behavior)
  are not implemented, so there is nothing to verify for them.
- Delegation and pools are not implemented.
- Fresh-genesis and production rollout procedures are operator work and were
  not exercised.
