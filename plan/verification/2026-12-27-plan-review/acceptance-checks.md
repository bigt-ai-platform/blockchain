# Acceptance checks (2026-12-27)

Generated against `plan/consensus-state-snapshot-history-compaction.md` at `bfa404d11`.


## AC1 - No stale claims

- **stale-claim grep returns nothing**: PASS - []
- **Kafka cites prod-kafka.sh and 3-day default**: PASS

## AC2 - No contradictory rules

- **normative rules present once each**: PASS - ['R1', 'R2', 'R3', 'R4', 'R5', 'R6', 'R7', 'R8', 'R9', 'R10', 'R11', 'R12', 'R13']
- **rule term present: anchor is mandatory always**: PASS
- **rule term present: A-local classification**: PASS
- **rule term present: Invalid vs defer**: PASS
- **rule term present: Coverage rule**: PASS
- **absent: anchor is optional**: PASS
- **absent: anchor only needed**: PASS
- **absent: only to bound long-range trust**: PASS
- **absent: at or before the anchor**: PASS
- **absent: A-local is safe without a fresh genesis**: PASS
- **absent: wrong root defers**: PASS
- **ancckpt classified once as Derived-recompute**: PASS
- **brfact classified once as Include**: PASS
- **spend_index classified once as Include**: PASS
- **settings classified once as Node-local**: PASS

## AC3 - Exact protocol spec exists

- **spec token: selectSnapshotCheckpoint**: PASS
- **spec token: snapshotCommitment**: PASS
- **spec token: SlotData2**: PASS
- **spec token: v5 decoder is removed**: PASS
- **spec token: snapshotRuleVersion**: PASS
- **spec token: snapshotBodyHash**: PASS
- **spec token: snapshotId**: PASS
- **spec token: prevCheckpoint**: PASS
- **spec token: signerBitmap**: PASS
- **spec token: 4627**: PASS
- **spec token: 4,738,294**: PASS
- **spec token: chunkManifestRoot**: PASS
- **spec token: absence proof**: PASS
- **spec token: CHUNK_MAX_BYTES**: PASS
- **spec token: getMessageHash**: PASS
- **spec token: consensusDigest**: PASS
- **spec token: Invalid**: PASS
- **spec token: defer/retry**: PASS
- **spec token: stateRoot**: PASS
- **spec token: validatorSetRoot**: PASS
- **spec token: lookbackRoot**: PASS
- **spec token: Merkle**: PASS
- **spec token: membership proof**: PASS

## AC4 - Coverage manifest complete

- **all tables classified**: PASS - missing=[] extra=[]
- **all services classified**: PASS - missing=[] extra=[]
- **no duplicate table rows**: PASS - 47 rows
- **no duplicate service rows**: PASS - 35 rows
- Counts: tables 47, services 35

## AC5 - Cleanup inventory complete

- **cleanup path present: cleanUpDo**: PASS
- **cleanup path present: prunedClosedOrders**: PASS
- **cleanup path present: prunedHistoryUTXO**: PASS
- **cleanup path present: prunedPriceTicker**: PASS
- **cleanup path present: pruneBlockBytes**: PASS
- **cleanup path present: pruneStep**: PASS
- **cleanup path present: savePosState**: PASS
- **no 'tip - 500' wording**: PASS
- **prunedClosedOrders wall-time noted**: PASS
- **separate floor persist noted**: PASS
- **commit/transaction rule present**: PASS

## AC6 - Review findings fully dispositioned

- **all review findings referenced in section 16**: PASS - missing=[]
- **resolved rows link artifact/test**: PASS - missing=[]

## AC7 - Phase verification executable

- **script/command named: helper/fulltest/run-tests.sh**: PASS
- **script/command named: fault-drill-5.sh**: PASS
- **script/command named: seed-outage-drill.sh**: PASS
- **script/command named: leak-drill-5.sh**: PASS
- **script/command named: mvn -q -DskipTests package**: PASS
- **script/command named: mvn -B verify**: PASS
- **script/command named: helper/check-layer-deps.sh**: PASS
- **phase row present: **0. Decisions**: PASS
- **phase row present: **0.5.**: PASS
- **phase row present: **1. Canonical**: PASS
- **phase row present: **2. Consensus**: PASS
- **phase row present: **3a.**: PASS
- **phase row present: **3b.**: PASS
- **phase row present: **3c.**: PASS
- **phase row present: **4. Option B**: PASS
- **baseline/target metric present: pg_total_relation_size**: PASS
- **baseline/target metric present: kafka-log-dirs**: PASS
- **baseline/target metric present: retention.ms**: PASS
- **baseline/target metric present: fullpruned**: PASS
- **baseline/target metric present: ConsensusHistoryPreflight**: PASS
- **baseline/target metric present: bandwidth**: PASS
- **baseline/target metric present: throughput**: PASS
- **baseline/target metric present: 14-day**: PASS
- **baseline/target metric present: plan/verification/**: PASS

## AC8 - Option B disposition consistent

- **section 2 mentions separate design/deferred**: PASS
- **section 2 mentions approval/fresh genesis gate**: PASS
- **section 6 mentions separate design/deferred**: PASS
- **section 6 mentions approval/fresh genesis gate**: PASS
- **section 8 mentions separate design/deferred**: PASS
- **section 8 mentions approval/fresh genesis gate**: PASS
- **section 10 mentions separate design/deferred**: PASS
- **section 10 mentions approval/fresh genesis gate**: PASS
- **section 15 mentions separate design/deferred**: PASS
- **section 15 mentions approval/fresh genesis gate**: PASS
- **section 16 mentions separate design/deferred**: PASS
- **section 16 mentions approval/fresh genesis gate**: PASS
- **A+B target withdrawn**: PASS

## AC9 - Fact-check citations

- **fact present: slotsPerEpoch = 8**: PASS
- **fact present: 4688**: PASS
- **fact present: 200_000**: PASS
- **fact present: CHECKPOINT_STRIDE = 1024**: PASS
- **fact present: p2p.prunedBelow:0**: PASS
- **fact present: TRANSFER**: PASS
- **fact present: BEACON**: PASS
- **code fact MAX_CONFIRMED_BLOCKS**: PASS - 61:    public static final int MAX_CONFIRMED_BLOCKS = 200_000;
- **code fact CHECKPOINT_STRIDE**: PASS - 44:    public static final long CHECKPOINT_STRIDE = 1024L;
- **code fact slotsPerEpoch8**: PASS - 67:        setSlotsPerEpoch(8);
- **code fact prunedBelow0**: PASS - 91:    @Value("${p2p.prunedBelow:0}")
- **code fact pruneTypes**: PASS - 1666:				+ BlockType.BLOCKTYPE_TRANSFER.name() + "', '" + BlockType.BLOCKTYPE_BEACON.name() + "')"
- **code fact withdrawal**: PASS - 69:    public static final long WITHDRAWAL_DELAY_SLOTS = 8192L;
- **code fact keep4688**: PASS - 48:    public static final long FINALITY_WALK_STEPS = 4096;
- **code fact kafka3d**: PASS - 95:# Mirror keeps 3 days of chain data (259200000 ms); set -1 for infinite (bounds

## AC10 - Clean handoff

- Working tree status:
  - ` M helper/prod/genesis-hash.sh`
  - ` M helper/prod/genesis-payout.sh`
  - ` M helper/prod/initprodtest.sh`
  - ` M helper/prod/l0-reset-test.sh`
  - ` M helper/prod/l0-reset.md`
  - ` M helper/prod/prod-order.sh`
  - ` M helper/prod/prod-social.sh`
  - ` M helper/prod/prod.sh`
  - ` M helper/prod/reset-guards-test.sh`
  - ` M helper/prod/reset-order.md`
  - ` M layer0-server/src/test/java/net/bigtai/layer0/server/tools/GenesisHashToolTest.java`
  - ` M plan/consensus-state-snapshot-history-compaction-review.md`
  - ` M plan/consensus-state-snapshot-history-compaction.md`
  - `?? plan/consensus-era-rebase.md`
  - `?? plan/verification/2026-12-27-plan-review/`
- Changes under `plan/`: 4
- Unrelated working-tree changes preserved: 11
- **only plan files changed by this task**: PASS
- **unrelated changes are the pre-existing helper/prod and layer0-server edits**: PASS - [' M helper/prod/genesis-hash.sh', ' M helper/prod/genesis-payout.sh', ' M helper/prod/initprodtest.sh', ' M helper/prod/l0-reset-test.sh', ' M helper/prod/l0-reset.md', ' M helper/prod/prod-order.sh', ' M helper/prod/prod-social.sh', ' M helper/prod/prod.sh', ' M helper/prod/reset-guards-test.sh', ' M helper/prod/reset-order.md', ' M layer0-server/src/test/java/net/bigtai/layer0/server/tools/GenesisHashToolTest.java']

**Overall: PASS**
