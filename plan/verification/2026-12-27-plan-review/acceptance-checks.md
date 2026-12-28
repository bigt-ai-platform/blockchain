# Acceptance checks (2026-12-27, revised 2026-12-28)

Generated against `plan/consensus-state-snapshot-history-compaction.md` at plan revision commit `8ee328db3` (third review pass).

## AC1 - No stale claims
- **stale-claim grep returns nothing**: PASS - []
- **Kafka cites prod-kafka.sh and 3-day default**: PASS

## AC2 - No contradictory rules
- **normative rules R1-R14 present once each**: PASS - ['R1', 'R2', 'R3', 'R4', 'R5', 'R6', 'R7', 'R8', 'R9', 'R10', 'R11', 'R12', 'R13', 'R14']
- **rule term present: anchor is mandatory always**: PASS
- **rule term present: Anchor validity, freshness and scope**: PASS
- **rule term present: Checkpoint selector**: PASS
- **rule term present: Invalid vs defer**: PASS
- **rule term present: Coverage rule**: PASS
- **rule term present: Snapshot artifact identity**: PASS
- **rule term present: Snapshot QC signing duty**: PASS
- **absent: anchor is optional**: PASS
- **absent: anchor only needed**: PASS
- **absent: only to bound long-range trust**: PASS
- **absent: at or before the anchor**: PASS
- **absent: A-local is safe without a fresh genesis**: PASS
- **absent: wrong root defers**: PASS
- **absent: C == A or verified**: PASS
- **absent: A -> C chain**: PASS
- **absent: A->C chain**: PASS
- **absent: reject peer ranges above the retained floor**: PASS
- **absent: QC signs `snapshotBodyHash`**: PASS
- **ancckpt classified once as Derived-recompute**: PASS - ['Derived-recompute']
- **brfact classified once as Include**: PASS - ['Include']
- **spend_index classified once as Include**: PASS - ['Include']
- **settings classified once as Node-local**: PASS - ['Node-local']
- **selector strict below e enforced**: PASS
- **C > A refused and not required prose chain**: PASS

## AC3 - Exact protocol spec exists
- **spec token: selectSnapshotCheckpoint**: PASS
- **spec token: snapshotVoteDigest**: PASS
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
- **spec token: copyWithoutProposerSignature**: PASS
- **spec token: proposerReveal**: PASS
- **spec token: slotOf**: PASS
- **spec token: canonicalizeWithZeroProposerSignature**: PASS
- **spec token: is computed from deterministic body fields only**: PASS
- **spec token: never includes the QC**: PASS
- **no top-level validatorSetRoot/lookbackRoot body rows**: PASS
- **snapshotId excludes QC in manifest/plan**: PASS

## AC4 - Coverage manifest complete
- **all DDL tables classified**: PASS - missing=[] extra=[]
- **no duplicate table rows**: PASS - 47 rows
- **every DDL column appears once as key/included/excluded/not-in-root**: PASS - []
- **all services classified**: PASS - missing=[] extra=[]
- **no duplicate service rows**: PASS - 35 rows
- **counts: tables 47, services 35**: PASS - 47, 35
- **manifest has leaf key and value columns**: PASS
- **plan Appendix A carries the same full manifest**: PASS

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
- **B3 crash outcome corrected to orphan spend_index**: PASS
- **prunedHistoryUTXO ordering cited (outputs then spend_index)**: PASS

## AC6 - Review findings fully dispositioned
- **all original/gap/addendum/C findings referenced in section 16**: PASS - []
- **latest finding 1 dispositioned in 16.4**: PASS
- **latest finding 2 dispositioned in 16.4**: PASS
- **latest finding 3 dispositioned in 16.4**: PASS
- **latest finding 4 dispositioned in 16.4**: PASS
- **latest finding 5 dispositioned in 16.4**: PASS
- **latest finding 6 dispositioned in 16.4**: PASS
- **latest finding 7 dispositioned in 16.4**: PASS
- **latest finding 8 dispositioned in 16.4**: PASS
- **minor floor finding dispositioned in 16.4**: PASS
- **resolved rows link artifact/test**: PASS
- **latest-review-findings artifact exists with 8 findings**: PASS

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
- **phase 3c restricts to C == A and refuses C != A**: PASS
- **phase 2 names snapshot vote/QC tests**: PASS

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
- **code fact MAX_CONFIRMED_BLOCKS**: PASS - 61: public static final int MAX_CONFIRMED_BLOCKS = 200_000;
- **code fact CHECKPOINT_STRIDE**: PASS - 44: public static final long CHECKPOINT_STRIDE = 1024L;
- **code fact slotsPerEpoch8**: PASS - 67: setSlotsPerEpoch(8);
- **code fact prunedBelow0**: PASS - 91: @Value("${p2p.prunedBelow:0}")
- **code fact pruneTypes**: PASS - 1666: + BlockType.BLOCKTYPE_TRANSFER.name() + "', '" + BlockType.BLOCKTYPE_BEACON.name() + "')"
- **code fact withdrawal**: PASS - 69: public static final long WITHDRAWAL_DELAY_SLOTS = 8192L;
- **code fact keep4688**: PASS - 48: public static final long FINALITY_WALK_STEPS = 4096;
- **code fact kafka3d**: PASS - 95: # Mirror keeps 3 days of chain data (259200000 ms); set -1 for infinite (bounds
- **code fact BC-uses-copy-codec**: PASS - 184: return SlotDataCodec.toTransaction(params, sd.copyWithoutProposerSignature()).getHash();
- **code fact SlotData-hash**: PASS - 24: * part of the SlotData JSON but NOT hashed into {@link #getMessageHash()} —
- **code fact SlotData-copy**: PASS - 101: public SlotData copyWithoutProposerSignature() {
- **code fact Codec-proposerReveal**: PASS - 81: public static byte[] proposerReveal(byte[] data) throws IOException {
- **code fact Codec-slotOf**: PASS - 151: public static long slotOf(byte[] data) throws IOException {
- **code fact Codec-canonicalizer**: PASS - 176: byte[] zeroed = canonicalizeWithZeroProposerSignature(data);
- **code fact Casper-cap**: PASS - 3246: long lastBoundaryEpoch = (beaconChainlength - 1) / slotsPerEpoch;
- **code fact prunedHistoryUTXO-outputs-first**: PASS - 1697: .prepareStatement(" delete FROM outputs WHERE  spent=true AND "
- **code fact prunedHistoryUTXO-index-second**: PASS - 1708: .prepareStatement(" delete FROM spend_index WHERE spenderblockhash in "
- **code fact additive-outputs-column**: PASS - 150: "ALTER TABLE outputs ADD COLUMN IF NOT EXISTS spendpendingtxhash BYTEA";
- **prunedHistoryUTXO code order outputs then spend_index**: PASS - 1697 < 1708

## AC10 - Clean handoff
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
  - ` M plan/consensus-state-snapshot-history-compaction.md`
  - ` M plan/verification/2026-12-27-plan-review/README.md`
  - ` M plan/verification/2026-12-27-plan-review/acceptance-checks.md`
  - ` M plan/verification/2026-12-27-plan-review/cleanup-inventory.md`
  - ` M plan/verification/2026-12-27-plan-review/coverage-manifest.md`
  - `?? plan/verification/2026-12-27-plan-review/latest-review-findings.md`
- Changes under `plan/`: 6
- Unrelated working-tree changes: 11
- **only plan/verification files changed by this task (plus allowed untracked artifacts)**: PASS
- **unrelated changes preserved**: PASS - ['helper/prod/genesis-hash.sh', 'helper/prod/genesis-payout.sh', 'helper/prod/initprodtest.sh', 'helper/prod/l0-reset-test.sh', 'helper/prod/l0-reset.md', 'helper/prod/prod-order.sh', 'helper/prod/prod-social.sh', 'helper/prod/prod.sh', 'helper/prod/reset-guards-test.sh', 'helper/prod/reset-order.md', 'layer0-server/src/test/java/net/bigtai/layer0/server/tools/GenesisHashToolTest.java']
- **plan remains design-only; no production code changed**: PASS

**Overall: PASS**
