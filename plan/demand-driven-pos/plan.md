# Demand-Driven Beacon and PoS Plan

Date: 2026-11-02
Status: Implemented on `ondemandpos`, disabled by default; production rollout pending.

## Goal and Decision

Create beacon blocks and perform PoS duties only while non-beacon work needs
consensus. Historical blocks alone must not keep the chain running forever.

Implemented interpretation: allow beacon-only continuation to finish consensus
for previously accepted non-beacon work, then stop proposing and attesting.
This is NOT a rule that every beacon must reference a new non-beacon block.
That stricter rule would require a separate finality/reward protocol redesign:
the current implementation needs later beacons to advance checkpoints, embed
votes, and pay fees. The user requested branch creation and implementation,
then explicitly approved activation-gated consensus fixes for sparse-chain
rewards and proposer recovery.

This is a standalone proposal based on the user request and nearby source.
No formal feature spec, constitution, topology, or upstream design artifacts
were supplied. The requirements below are the task-local specification;
the original planning checkpoints are not production certification.

## Requirements

| ID | Proposed requirement |
| --- | --- |
| REQ-001 | Wake for eligible non-beacon work, not genesis, old settled history, stale beacon siblings, or unusable blocks. |
| REQ-002 | Continue PoS until the outstanding workload and its required settlement are finalized. |
| REQ-003 | Once settled, stop local beacon proposals and attestation signing/publication. |
| REQ-004 | Keep ingestion, non-beacon block building, validation, synchronization, and recovery available during idle. |
| REQ-005 | Preserve proposer election, signing safety, finality, reward accounting, and restart/reorg correctness. |
| REQ-006 | Make idle state observable and roll out without rejecting peers based on local work visibility. |

## Original Code Anchors

Paths in this section are relative to the repository root.

- `bigtangle-servercore/src/main/java/net/bigtangle/server/service/ValidatorDutyService.java`:
  `performDuty()` elects the proposer, reserves the proposal slot, calls
  `proposeBeaconBlock()`, and then attests. `isCurrentBlockBuilder()` also uses
  proposer election and must remain usable while consensus is idle.
- `bigtangle-servercore/src/main/java/net/bigtangle/server/service/SlotService.java`:
  `proposeBeaconBlock()` collects references but permits an empty reference set;
  collection errors also currently fall back to an empty set. Epoch-start
  beacons can include already-confirmed but not-yet-rewarded blocks.
- `bigtangle-servercore/src/main/java/net/bigtangle/server/service/base/ServiceBaseConfirmation.java`:
  `addAllUnconfirmedBlocks()` is the existing candidate-selection entry point.
  Reuse its eligibility decisions rather than defining work as a raw row count.
- `bigtangle-servercore/src/main/java/net/bigtangle/server/service/CasperService.java`:
  `epochBoundaryHash()` derives checkpoints from confirmed beacon chain length,
  not elapsed idle time. Votes are embedded by the beacon proposal path.

Original hypothesis: a shared activity decision around proposal and attestation
could suppress settled idle-chain output without changing block validity.
Discriminating check: an isolated non-beacon block must cause wake-up, reach
finality and settlement, and then stop further local proposals and attestations.
The stability review found that scheduling alone was insufficient: wall-clock
reward epochs and missing election snapshots required the approved protocol
changes described under Activation and Settlement below.

## Activity States

| State | Condition | Local action |
| --- | --- | --- |
| ACTIVE | At least one eligible non-beacon block needs inclusion | Propose and attest under existing slot/election rules. |
| DRAINING | No new eligible blocks, but prior workload still needs finality, fees, or lifecycle settlement | Allow necessary beacon-only continuation and attestations. |
| IDLE | No eligible work and all tracked obligations are settled | Skip proposals and attestations; retain lightweight wake checks. |
| UNKNOWN | Work or settlement state cannot be read reliably | Run guarded duties conservatively and retry; never classify an error as idle. |

Work is chain-local and excludes genesis/INITIAL roots and beacon blocks.
It includes supported application, stake, exit, and slashing blocks when they
satisfy the existing reference-selection rules. Missing dependencies, conflicts,
and expired/cutoff candidates must not create a permanent false ACTIVE state.
A candidate skipped only because of a sweep deadline is not proven ineligible.

Track the canonical beacons that include outstanding work and required payouts;
idle requires those anchors to be covered by canonical finalized ancestry, plus
completion of the explicitly tracked lifecycle obligations. Do not require the
latest beacon tip to be finalized: the draining beacons would move that target
forever. Beacon-only descendants and repeated attestations are not new work.

If quorum is absent, draining may remain blocked. Report the cause; a timeout
must not pretend settlement succeeded or silently discard unfinished work.

## Implementation Steps

### P1: Define Activity and Settlement (REQ-001, REQ-002, REQ-005)

- [x] T001 [Plan:P1] Approve draining and activation-gated consensus fixes. Keep delayed stake lifecycle obligations draining until maturity and finalize their release beacon before idling.
- [x] T002 [Plan:P1] Implement `PosActivityService` using existing candidate eligibility, scan completeness, canonical workload ancestry, and persisted lifecycle anchors. Scan afresh rather than caching IDLE; recheck the confirmed head.

### P2: Gate Local Duties (REQ-003, REQ-004, REQ-005)

- [x] T003 [Plan:P2] Gate `ValidatorDutyService` proposal and attestation paths before consuming slots or signing. Keep block building operational.
- [x] T004 [Plan:P2] Gate direct `SlotService.proposeBeaconBlock()` calls, verify election against the actual parent, and persist the activated per-key proposal reservation before signing. Keep schedulers and inbound consensus running; repair skipped-tick backoff counters.

### P3: Recovery and Rollout (REQ-004, REQ-005, REQ-006)

- [ ] T005 [Plan:P3] Code and focused recovery tests implemented. Complete activated multi-node reorg, lifecycle crash/replay, and restart-during-drain coverage before production rollout.
- [ ] T006 [Plan:P3] Opt-in configuration and state/reason diagnostics implemented. Coordinated deployment and external chain-health monitoring changes remain pending.

## Verification Criteria

Use the existing test surfaces when implementing:
`layer0-server/src/test/java/net/bigtangle/server/test/ValidatorDutyTest.java`,
`PoSTest.java`, `SlotTickServiceTest.java`, and `MultiValidatorSlotAdvanceTest.java`.
Added tests reuse `PoSTest` and include dependency-free activity/backoff units.

- After the activation boundary, fully settled chains emit no local beacons or attestations. Bootstrap before activation remains continuous.
- One new eligible block wakes consensus, settles, and returns to idle.
- Several workload bursts, including arrival after an idle check in the same
  slot, do not lose work or cause duplicate proposals/signatures.
- Empty references, stale siblings, missing dependencies, and conflicts do not
  falsely activate the chain; read errors do not falsely declare it idle.
- The last workload finalizes and fees are paid exactly once; no endless drain
  is caused by tracking the newest beacon rather than the workload anchors.
- Restart during ACTIVE, DRAINING, and IDLE reconstructs the correct state.
  Reorgs reopen affected unfinished work without moving finalized anchors.
- Long idle gaps preserve election, checkpoint, reward, and lifecycle behavior.
- A node missing another node's workload still accepts valid received beacons
  and resumes duties when chain evidence shows unfinished work.
- Quorum loss is visible as blocked draining, not successful idle completion.

## Compatibility and Constraints

Local activity is not a block-validity rule. Never reject an
incoming beacon because the receiving node has no local pending blocks: nodes
can have different arrival times. Mixed deployments may continue producing empty
beacons; chain-wide silence requires coordinated adoption.

There is no database schema or wire-format change; snapshots, lifecycle undo,
and signing records use existing `pos_state`. Preserve signed slot
ordering and slashing guards. Do not equate confirmation with finality.
No framework migration guidelines apply; existing Java service conventions apply.

## Activation and Settlement

Defaults (no live configuration was changed):

```properties
pos.onDemand=false
pos.onDemandActivationChainLength=-1
```

Choose a coordinated FUTURE beacon chain length H, at least 2. All validating
nodes must use the same H and run this code before confirming H-1, when the first
parent snapshot is frozen. Only then opt local validators into `pos.onDemand=true`.
Do not retroactively choose an already-passed height or disable the protocol
height after activation. Turning off only `pos.onDemand` restores continuous
local duties without reverting the activated validation rules.

Activated behavior:

- Election uses the persisted validator snapshot keyed by the exact parent
  beacon hash, with that hash as the selection seed. Missing snapshots defer
  validation and prevent signing; there is no live-validator fallback.
- Every activated beacon pays the eligible fees of its references, including
  newly confirmed work. Rewarded references are excluded from later payouts.
  Exact totals, the signed fee commitment, and recipient shares are validated.
- Fee recipients are active parent-snapshot validators with signed embedded
  votes in bounded parent history. If that set is empty, the elected proposer
  receives the pool. This is a consensus/economic change, not just scheduling.
- Stake lifecycle maturation uses chain epochs. Activated confirmation applies
  exits, slashing, and withdrawals, with per-beacon deposit undo records.
  A withdrawal release remains a drain anchor until its beacon is finalized.
- Existing finality quorum is unchanged. No quorum, no active validator, missing
  history, or incomplete scans may prevent idle; elapsed time does not settle work.
- Historical preactivation rules remain unchanged. This does not repair legacy
  fees already lost outside the existing reference/reward window.

## Verification Results

Final clean Maven reactor run: **99 tests, 0 failures, 0 errors, 0 skipped**.
The selected set has 85 servercore tests and 14 layer0 tests. It is not the full
repository suite.

The four new database-backed scenarios cover exact fee payment and omitted-fee
rejection, a long slot gap without duplicate payout, work through actual Casper
finality to IDLE and wake after state reload, matured withdrawal processing with
undo, and immutable parent/sibling snapshots with missing-state failure.
Existing election, finality guards, reorg retry, multi-validator slot advance,
duty safety, scheduler, and pruning tests also passed. The existing multi-validator
test is a compatibility check, not an activated multi-node deployment test.

Reproduce with local PostgreSQL available on port 21532:

```sh
mvn -q -pl layer0-server -am \
  '-Dtest=PosActivityServiceTest,SlotTickBackoffTest,SlotEpochParameterTest,PosConsensusHardeningTest,SlotServicePosStatePruneTest,SlotServiceAttestationPruneTest,ServiceVerifyRewardRetryableTest,SameChainlengthGateTest,FinalizedSelectionSeedGuardTest,ValidatorDutyTest,SlotTickServiceTest,MultiValidatorSlotAdvanceTest,PoSTest#testOnDemand*' \
  -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-Ddb.port=21532 clean test
```

Operational limits: on-demand snapshots and undo records are retained without
pruning, preserving historical validation at a storage cost. Snapshot construction
across multi-beacon replay and lifecycle crash recovery need dedicated deployment
testing. IDE diagnostics currently report missing dependency types despite a
successful clean Maven build; incremental runs have encountered stale IDE-produced
class files. No production rollout, monitoring deployment, commit, or push was done.

## Requirement Mapping

| Requirement | Plan items | Tasks | Expected evidence |
| --- | --- | --- | --- |
| REQ-001 | P1 | T001, T002 | Candidate eligibility and activity decision |
| REQ-002 | P1 | T001, T002 | Finite, canonical settlement condition |
| REQ-003 | P2 | T003, T004 | Both proposal and attestation gates |
| REQ-004 | P2, P3 | T003, T004, T005, T006 | Live ingestion, block building, sync, and wake-up |
| REQ-005 | P1, P2, P3 | T001, T002, T003, T004, T005 | Signing safety and idle/resume correctness |
| REQ-006 | P3 | T006 | Opt-in rollout and idle/draining diagnostics |