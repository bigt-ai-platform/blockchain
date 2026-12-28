# Acceptance checks (2026-12-27, revised 2026-12-28 fifteenth pass)

Generated against `plan/consensus-state-snapshot-history-compaction.md` and `plan/verification/2026-12-27-plan-review/` at the tenth review pass (earlier per-pass results below are historical).

- **stale-claim grep returns nothing**: PASS - []
- **Kafka cites prod-kafka.sh and 3-day default**: PASS
- **Kafka phrase distinguishes stale helper comments**: PASS
- **normative rule R1 present once**: PASS - count=1
- **normative rule R2 present once**: PASS - count=1
- **normative rule R3 present once**: PASS - count=1
- **normative rule R4 present once**: PASS - count=1
- **normative rule R5 present once**: PASS - count=1
- **normative rule R6 present once**: PASS - count=1
- **normative rule R7 present once**: PASS - count=1
- **normative rule R8 present once**: PASS - count=1
- **normative rule R9 present once**: PASS - count=1
- **normative rule R10 present once**: PASS - count=1
- **normative rule R11 present once**: PASS - count=1
- **normative rule R12 present once**: PASS - count=1
- **normative rule R13 present once**: PASS - count=1
- **normative rule R14 present once**: PASS - count=1
- **normative rule R15 present once**: PASS - count=1
- **normative rule R16 present once**: PASS - count=1
- **normative rule R17 present once**: PASS - count=1
- **normative rule R18 present once**: PASS - count=1
- **rule term present: operator-trusted as finalized**: PASS
- **rule term present: checkpointSlot**: PASS
- **rule term present: validatorSetRoot` recompute**: PASS
- **rule term present: Deterministic root window and cleanup boundary**: PASS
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
- **ancckpt classified once as Derived-recompute**: PASS
- **brfact classified once as Include (windowed R15)**: PASS
- **spend_index classified once as Include**: PASS
- **settings classified once as Node-local**: PASS
- **selector strict below e enforced**: PASS
- **C > A refused and not required prose chain**: PASS
- **no prevCheckpoint field row in FSS table**: PASS
- **prevCheckpoint explicitly absent from body**: PASS
- **spec token: selectSnapshotCheckpoint**: PASS
- **spec token: snapshotVoteDigest**: PASS
- **spec token: snapshotCommitment**: PASS
- **spec token: SlotData2**: PASS
- **spec token: v5 decoder is removed**: PASS
- **spec token: snapshotRuleVersion**: PASS
- **spec token: snapshotBodyHash**: PASS
- **spec token: snapshotId**: PASS
- **spec token: retainedSlot**: PASS
- **spec token: signerBitmap**: PASS
- **spec token: LSB-first**: PASS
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
- **all DDL tables classified**: PASS - 47
- **plan and manifest table sets equal**: PASS - plan=47 manifest=47 diff=[]
- **no duplicate table rows**: PASS
- **evm_receipt excludes inserttime from included columns**: PASS
- **orderresult excludes inserttime from included columns**: PASS
- **blocks planned slot column documented**: PASS
- **manifest carries same inserttime exclusions**: PASS
- **all services classified**: PASS - 36 (35 baseline + planned `snapfloor`)
- **plan and manifest service sets equal**: PASS - []
- **no duplicate service rows**: PASS
- **A.4 window section present in both**: PASS
- **window entry present: W_confirmed**: PASS
- **window entry present: W_epoch**: PASS
- **window entry present: W_slot**: PASS
- **window entry present: posvalidators**: PASS
- **window entry present: slotmap**: PASS
- **window entry present: leak**: PASS
- **window entry present: orders**: PASS
- **window entry absent: attestation (Node-local)**: PASS
- **window entry absent: casper (Node-local)**: PASS
- **window entry absent: pos sightings (Node-local)**: PASS
- **cleanup path present: cleanUpDo**: PASS
- **cleanup path present: prunedClosedOrders**: PASS
- **cleanup path present: prunedHistoryUTXO**: PASS
- **cleanup path present: prunedPriceTicker**: PASS
- **cleanup path present: pruneBlockBytes**: PASS
- **cleanup path present: pruneStep**: PASS
- **cleanup path present: prunePosState**: PASS
- **cleanup path present: pruneAttestationKeys**: PASS
- **cleanup path present: pruneJustificationStatesBelow**: PASS
- **cleanup path present: pruneLeakKeys**: PASS
- **cleanup path present: pruneEquivocationState**: PASS
- **cleanup path present: pruneCheckpointsBelow**: PASS
- **no incorrect tip-relative cleanup wording**: PASS
- **confirmed tip wording restored**: PASS
- **prunedClosedOrders block-time noted**: PASS
- **B3 crash outcome corrected to orphan spend_index**: PASS
- **prunedHistoryUTXO order cited outputs then spend_index**: PASS
- **cleanup inventory mirrors new rows**: PASS
- **fourth finding 1 dispositioned in 16.5**: PASS
- **fourth finding 2 dispositioned in 16.5**: PASS
- **fourth finding 3 dispositioned in 16.5**: PASS
- **fourth finding 4 dispositioned in 16.5**: PASS
- **fourth finding 5 dispositioned in 16.5**: PASS
- **fourth finding 6 dispositioned in 16.5**: PASS
- **fourth finding 7 dispositioned in 16.5**: PASS
- **fourth finding 8 dispositioned in 16.5**: PASS
- **fourth finding 9 dispositioned in 16.5**: PASS
- **fourth finding 10 dispositioned in 16.5**: PASS
- **resolved rows link artifact/test**: PASS
- **latest-review-findings artifact has fourth pass**: PASS
- **phase/verification token: helper/fulltest/run-tests.sh**: PASS
- **phase/verification token: fault-drill-5.sh**: PASS
- **phase/verification token: seed-outage-drill.sh**: PASS
- **phase/verification token: leak-drill-5.sh**: PASS
- **phase/verification token: mvn -q -DskipTests package**: PASS
- **phase/verification token: mvn -B verify**: PASS
- **phase/verification token: helper/check-layer-deps.sh**: PASS
- **phase/verification token: **0. Decisions**: PASS
- **phase/verification token: **0.5.**: PASS
- **phase/verification token: **1. Canonical**: PASS
- **phase/verification token: **2. Consensus**: PASS
- **phase/verification token: **3a.**: PASS
- **phase/verification token: **3b.**: PASS
- **phase/verification token: **3c.**: PASS
- **phase/verification token: **4. Option B**: PASS
- **phase/verification token: pg_total_relation_size**: PASS
- **phase/verification token: kafka-log-dirs**: PASS
- **phase/verification token: retention.ms**: PASS
- **phase/verification token: fullpruned**: PASS
- **phase/verification token: ConsensusHistoryPreflight**: PASS
- **phase/verification token: bandwidth**: PASS
- **phase/verification token: throughput**: PASS
- **phase/verification token: 14-day**: PASS
- **phase/verification token: plan/verification/**: PASS
- **phase 3c restricts to C == A and refuses C != A**: PASS
- **phase 2 names bitmap/order/anchor tests**: PASS
- **## 2. Feasibility verdict mentions B deferred/separate**: PASS
- **## 2. Feasibility verdict mentions approval/fresh genesis gate**: PASS
- **## 6. Option B mentions B deferred/separate**: PASS
- **## 6. Option B mentions approval/fresh genesis gate**: PASS
- **## 8. Phased delivery mentions B deferred/separate**: PASS
- **## 8. Phased delivery mentions approval/fresh genesis gate**: PASS
- **## 10. Rough order mentions B deferred/separate**: PASS
- **## 10. Rough order mentions approval/fresh genesis gate**: PASS
- **## 15. Risk matrix mentions B deferred/separate**: PASS
- **## 15. Risk matrix mentions approval/fresh genesis gate**: PASS
- **## 16. Review findings mentions B deferred/separate**: PASS
- **## 16. Review findings mentions approval/fresh genesis gate**: PASS
- **A+B target withdrawn**: PASS
- **era-rebase doc no A -> C promise**: PASS
- **citation/fact present: slotsPerEpoch = 8**: PASS
- **citation/fact present: 4688**: PASS
- **citation/fact present: 200_000**: PASS
- **citation/fact present: CHECKPOINT_STRIDE = 1024**: PASS
- **citation/fact present: p2p.prunedBelow:0**: PASS
- **citation/fact present: TRANSFER**: PASS
- **citation/fact present: BEACON**: PASS
- **citation/fact present: ContractStoreBase.java:311**: PASS
- **citation/fact present: OrderPostgreSQLFullBlockStore.java:745**: PASS
- **citation/fact present: CasperService.java:5639-5665**: PASS
- **citation/fact present: SlotService.java:2436**: PASS
- **code fact evm_receipt inserttime**: PASS
- **code fact contractresult inserttime**: PASS
- **code fact orderresult inserttime**: PASS
- **code fact prune justifications**: PASS
- **code fact prune leak keys**: PASS
- **code fact attestation prune uses currentSlot**: PASS
- **code fact MAX_CONFIRMED_BLOCKS**: PASS
- **code fact CHECKPOINT_STRIDE**: PASS
- **code fact slotsPerEpoch8**: PASS
- **code fact prunedBelow0**: PASS
- **code fact pruneTypes**: PASS
- **code fact cleanUp confirmed tip**: PASS
- **code fact cleanUpDo bounds**: PASS
- **only plan/verification files changed by this task (plus allowed untracked artifacts)**: PASS - 11 unrelated
- **unrelated changes preserved**: PASS
- **plan remains design-only; no production code changed**: PASS

## Fifth review pass checks (2026-12-28)

- **R16 validator-module leaf rule present once**: PASS - count=1
- **R17 floor terminator rule present once**: PASS - count=1
- **Appendix A.5 validator leaf encoding present**: PASS
- **validator leaf golden vector present (weight=1000, activationIndex=7)**: PASS
- **empty-set root constant present**: PASS - `1dbb21b7874475c45b1dc25b6e1fc31b3450160a8ff156dade8cd849dd4cfcfa`
- **BridgeValidatorSetCommitment explicitly not used for validatorSetRoot**: PASS
- **selector uses retained blocks.slot / validated SlotData**: PASS
- **selector does not call isEpochStartBeacon**: PASS - only prohibitions/tests mention it; pseudocode has no call
- **PubkeyLookupException / SlotDataCodec.java:429-438 cited for defer**: PASS
- **brfact windowed Include row in A.3 and A.4**: PASS
- **brfact absent from full-state list**: PASS
- **persisted casper eq_/ceq_ reclassified Node-local (no root floor)**: PASS
- **B8/B8a/B8b/B8c rows recorded as node-local casper cache exceptions**: PASS
- **B7 uses E_chain(C) - W_epoch and C.cl - W_confirmed for Include rows**: PASS
- **B15 covers block-keyed owner_/leakburn_ and missing leakburn_ deletion**: PASS
- **B16 brfact cleanup row present**: PASS
- **B17 floor_<C> seed/clear row present**: PASS
- **floor_<C> V|2 record format defined**: PASS
- **loadFloor reader path defined**: PASS
- **walkFacts/AncestryFold.walk/finalityOnAncestry termination at floor_<C>**: PASS
- **below-window positionBound pruned/deferred**: PASS
- **cleanup-inventory mirrors B rows**: PASS
- **coverage-manifest mirrors ancckpt/brfact/A.4 rows**: PASS
- **fifth findings dispositioned in 16.6**: PASS - 4/4
- **latest-review-findings artifact has fifth pass**: PASS
- **latest-review-findings artifact has sixth pass**: PASS

## Sixth review pass checks (2026-12-28)

- **R18 state-at-C predicate present once**: PASS - count=1
- **Appendix A.6 per-table state-at-C predicate table present**: PASS - 27 Include tables
- **ancestry(C) definition present in A.6**: PASS
- **casper reclassified Node-local in plan/manifest/cleanup**: PASS
- **attestation reclassified Node-local in plan/manifest/cleanup**: PASS
- **duty reclassified Node-local with out-of-band per-validator guard path**: PASS
- **pos reclassified Mixed (slotsight_/usedslot_ Node-local; bridge prefixes Include)**: PASS
- **attestation_votes/social_groups/social_group_members/subtangle_permission Node-local**: PASS
- **mutable flags (blocks.confirmed/solid, outputs.confirmed, txreward.confirmed, orders/orderresult/ordercancel/tokens/contract*/anchor confirmed) excluded from leaves**: PASS
- **unconfirmed/orphan/side-branch/above-C.cl rows excluded by R18**: PASS
- **matching gets planned blockhash/chainlength owner columns under A.6**: PASS
- **R15 window applies after R18**: PASS
- **sixth-pass class counts matched 47 tables / 35 services (Include 27/25, Node-local 16/5, Mixed 0/1, Derived 4/4)**: PASS at sixth pass; superseded by seventh-pass counts below
- **cleanup inventory B7/B7a/B8/B8a/B8b/B8c/B14 are node-local exceptions**: PASS
- **cleanup inventory B18 duty guard and B19 attestation_votes rows present**: PASS
- **two-node/different-finality/gossip root equality and duty reconstruction tests in 16.3**: PASS
- **sixth review finding disposition table 16.7 present**: PASS - 3/3
- **plan remains design-only; no production code changed**: PASS

**Overall: PASS**

## Seventh review pass checks (2026-12-28)

- **35/35 services in plan and manifest with equal class maps**: PASS - plan=35 manifest=35, class diffs=[]
- **service class counts: Derived 5, Include 18 (17 + windowed 1), Node-local 8, Mixed 4**: PASS - 5+18+8+4=35
- **valkey classified Derived-recompute**: PASS
- **slash classified Node-local**: PASS
- **stake_bonds service classified Node-local**: PASS - value `1`, not activation epoch
- **consensusinvalid classified Node-local (matching reject)**: PASS
- **randao classified Mixed (fseed/fsep Include, withheld_* Derived)**: PASS
- **leak classified Mixed (pending_* Node-local, other keys Include)**: PASS
- **withdraw classified Mixed (cursor Node-local, other keys Include)**: PASS
- **A.4 window no longer lists pending_<epoch> as Include**: PASS
- **A.6 pos_state row references A.7 and drops stake_bonds marker/cursor singletons**: PASS
- **A.7 has 22 Include membership/position rows**: PASS - 22 rows
- **A.7 defines canonical singletons fee and randao fseed/fsep from ancestry(C)**: PASS
- **A.7 covers Mixed Include prefixes withdraw/leak/pos**: PASS
- **A.7 pos bridge prefixes owned by confirming L1 block hash in value**: PASS
- **A.3 stake_bonds service value is `1` (no activation epoch marker claim)**: PASS
- **Appendix B has B20/B21/B22 in plan and cleanup-inventory**: PASS
- **cleanup-inventory B15 marks pending_* marker Node-local (B21)**: PASS
- **R7 names SlashingService and B20-B22**: PASS
- **R6 lists reclassified services and A.7 reference**: PASS
- **§16.8 seventh-pass disposition table present with 5 findings**: PASS
- **seventh-pass root-equality/import/A.7 membership tests in §16.3**: PASS
- **latest-review-findings.md has seventh review pass section**: PASS
- **README.md has seventh review pass facts and resolutions**: PASS
- **coverage-manifest.md has seventh-pass header and class counts**: PASS
- **plan/manifest table counts unchanged**: PASS - 47/47
- **plan/manifest service counts unchanged**: PASS - 35/35
- **no stale Include classification for slash/valkey/consensusinvalid/stake_bonds service**: PASS
- **plan remains design-only; no production code changed**: PASS
- **unrelated helper/test working-tree changes preserved**: PASS

**Overall: PASS**

## Eighth review pass checks (2026-12-28)

- **A.3 posslash row lists branch key form**: PASS - `<pubkeyHex>:<confirmingBeaconHash>` and `StakeService.java:4023-4038`
- **A.3 posexit row lists branch key form**: PASS - `<pubkeyHex>:<confirmingBeaconHash>` and `StakeService.java:4023-4038`
- **A.7 posslash row covers branch membership**: PASS - confirming beacon on `ancestry(C)` at `<= C.cl`, on-ancestry slash position and generation, legacy fallback only without branch row
- **A.7 posexit row covers branch membership**: PASS - confirming beacon on `ancestry(C)` at `<= C.cl`, on-ancestry exit position and generation, legacy fallback only without branch row
- **coverage-manifest.md posslash/posexit rows list branch key form**: PASS - both rows updated; root-window note updated
- **A.4 full-state paragraph names clearBranchLedgersForBeacon exception**: PASS - `StakeService.java:4077-4100`, B10
- **Appendix B B10 includes 4077-4100 and clearBranchLedgersForBeacon**: PASS
- **cleanup-inventory.md B10 mirrors 4077-4100 and clearBranchLedgersForBeacon**: PASS
- **§16.3 branch-key posslash/posexit membership test present**: PASS
- **§16.9 eighth-pass disposition table present with 2 findings**: PASS
- **latest-review-findings.md has eighth review pass section**: PASS
- **README.md has eighth review pass facts and resolutions**: PASS
- **plan/manifest table and service counts unchanged**: PASS - 47/47, 35/35
- **plan remains design-only; no production code changed**: PASS
- **unrelated helper/test working-tree changes preserved**: PASS

**Overall: PASS**

## Ninth review pass checks (2026-12-28)

- **A.4 no longer claims a single exception**: PASS - single-exception / exclusivity wording absent from the plan
- **A.4 names all three B10 branch-rollback unwind paths**: PASS - `clearBranchLedgersForBeacon`, `clearStakeConfirmationsForBeacon`, `clearBranchEffectFactsForBeacon`
- **A.4 requires all three paths refused at or below finalized C**: PASS
- **R7 names all three branch-rollback unwind paths**: PASS
- **B10 lists clearStakeConfirmationsForBeacon 1692-1719**: PASS
- **B10 lists clearBranchLedgersForBeacon 4077-4100 and clearBranchEffectFactsForBeacon 4108-4175**: PASS
- **B10 and cleanup-inventory B10 cite PosTransitionService 343-349**: PASS
- **A.7 posslash/posexit drop "matching" attribution of the legacy rule**: PASS - states current `sawBranchRecord` behavior and canonicalization requirement
- **A.3 posslash/posexit distinguish current local behavior from the A.7 criterion**: PASS
- **coverage-manifest posslash/posexit and root-window note updated**: PASS
- **§16.3 covers sibling-branch-row/legacy-only case**: PASS
- **§16.3 covers all three unwind paths and refusal at/below C**: PASS
- **§16.9 rows 1-2 updated to match**: PASS
- **§16.10 ninth-pass disposition table present with 2 findings**: PASS
- **latest-review-findings.md has ninth review pass section**: PASS
- **README.md has ninth review pass facts and resolutions**: PASS
- **plan/manifest table and service counts unchanged**: PASS - 47/47, 35/35
- **plan remains design-only; no production code changed**: PASS
- **unrelated helper/test working-tree changes preserved**: PASS

**Overall: PASS**

## Tenth review pass checks (2026-12-28)

- **R19-R27 normative rules present once each**: PASS - counts 1/1/1/1/1/1/1/1/1
- **Appendix A.8 namespace/module/domain map present**: PASS - 90 unique entries: 47 tables + 36 services + 7 synthetic; 0 duplicates; every entry has non-empty namespace, module and domain tag
- **A.8 table/service sets equal A.2/A.3**: PASS - 47/47 tables, 36/36 services (35 baseline + planned `snapfloor`), diff=[]
- **A.8 prefixes all appear in A.3 key patterns**: PASS - 0 extra/missing meaningful prefixes
- **A.2/A.3 Namespace columns match A.8 (container `pos_state` note explicit)**: PASS
- **A.9-A.13 present and cross-referenced**: PASS - lookback leaves, `snapfloor/floor`+`journal`, wire catalogue, vote guard/slot/posvalidators, coverage manifest/golden vector
- **lookback leaf entries defined**: PASS - `lookback:ckpt`, `lookback:just`, `lookback:eq`, `lookback:finality`, `lookback:hdrchain`
- **`snapfloor` planned Node-local service in A.2/A.3/A.8/manifest/cleanup**: PASS - `floor`/`journal`, never root/imported
- **`duty` snapshot-vote guard durable key defined**: PASS - `snapshot_vote_<sha256(pubkey)>_<epoch>` in R25/A.3/A.12/B18
- **canonical `blocks.slot` and `posvalidators` `_chain` rules defined**: PASS - R27/A.12; shared/legacy/sibling exclusion and missing-`_chain` defer
- **cross-store import journal/two-phase protocol and crash matrix**: PASS - R24/A.10; B24 added in plan and cleanup-inventory
- **header/txreward window cleanup and `lookback:hdrchain` anchor**: PASS - R20/A.9/B23; permanently-carried full-state list explicit
- **coverage manifest golden fixture verified independently**: PASS (historical eleventh-pass value; superseded by twelfth-pass fixture A 432 bytes / `2f78330d...` - see `Twelfth review pass checks`) - 291 bytes, `schemaVersion = 0x00010001`, digest `017dda3eedfc6c225714af9fa96d61a738ef56f40cfe0c74daa88891ab7c118a`
- **coverage-manifest.md mirrored**: PASS - 47/47 tables, 36/36 services, 90/90 A.8 entries, class counts tables 4/27/16 and services 5/18/9/4
- **cleanup-inventory.md mirrored**: PASS - B17/B18 updated, B23/B24 added, `snapfloor` exception listed
- **latest-review-findings.md and README.md have tenth-pass sections**: PASS - C1-C12 dispositions and code facts
- **plan/manifest table and service counts**: PASS - 47/47 tables, 36/36 services
- **layer dependency guard**: PASS - `helper/check-layer-deps.sh` exit 0
- **package build**: PASS - `mvn -q -DskipTests package` exit 0
- **full verification**: PASS - `mvn -B verify` exit 0, BUILD SUCCESS (8 modules, 31:07)
- **markdown table column consistency across all six updated docs**: PASS - 0 inconsistent table blocks
- **plan remains design-only; no production code changed**: PASS
- **unrelated helper/test working-tree changes preserved**: PASS

**Overall: PASS**

## Eleventh review pass checks (2026-12-28)

- **A.8 window policies equal A.4 derivation**: PASS - `orders`/`outputs` = `partial-window`; `spend_index`/`posvalidators`/`slotmap`/`blocks`/`txreward`/`brfact` = `R15-windowed`; no A.8 full-state entry in the A.4 window table; A.8 consistency check (6) asserts equality
- **A.13 windowPolicy code 5 defined**: PASS (fixture A/B values historical; superseded by twelfth-pass 432/645-byte fixtures) - `partial-window` -> 5 with exact label map; golden fixture A (291 bytes) and fixture B (634 bytes) digests re-verified at eleventh pass
- **Floor membership index defined**: PASS (historical; twelfth pass replaces `FloorSmtImage`/`nodeCount` with compact leaf-only `FloorMembershipImage`/`imageBytes`) - `snapfloor/membership` (`FloorMembership`: root/coverage/chainlength + sorted module roots `leafCount`/`nodeCount`/`keySetDigest`) and `snapfloor/mtree_<module>` (`FloorSmtImage`: sorted leaf/internal node image) with R21 membership proof
- **SnapshotFloor conditional `floorSource` fields defined**: PASS - `floorSource=0` uses `snapshotId=snapshotCommitment=ZERO_HASH`, `chunkManifestRoot=ZERO_HASH`, `chunkCount=0`, local `leafCount`; `floorSource=1` requires non-zero imported values; mismatches fail closed
- **`floor_<C>` D| cross-check computable**: PASS - R17/§5.2/A.10/B17/B24 use `D|<stateRoot>|<snapshotId>|<snapshotCommitment>|<coverageDigest>`, both ZERO for local floors
- **A.11 request/response protocol complete**: PASS - common `(version, frameKind, requestId, snapshotId)` header; REQUEST/RESPONSE payloads for `snapreq`/`snapoff`/`snapbod`/`snapmnf`/`snapchnk`/`snapprf`/`snapabs`/`snapqc`/`snaprej`; `snapprf` leaf `keyMaterial`+`valueBytes`+siblings; `snapabs` full `keyMaterial`; wrong frameKind/requestId/snapshotId rejected code 4/10
- **Snapshot vote transport/QC assembly defined**: PASS - `snapvote` frame (`signerPubkeyHash`, commitment, digest, epoch, checkpoint hash, 4627-byte signature), cap 8192 B, validation/duplicate/conflict code 9/QC assembly in R14 order
- **Staging storage classified and encoded**: PASS - planned Node-local tables `snapshot_staging` (PK/columns/row_hash/stagedHash) and `snapshot_apply_state` (marker columns) in A.2/A.8/A.10; counts 49 tables, 92 A.8 entries
- **Pre-PREPARED recovery defined**: PASS - enumerates `SELECT DISTINCT snapshot_id FROM snapshot_staging` in every store when no durable journal exists, deletes all staging rows, validates markers against `snapfloor/floor` (mismatch fatal defer); crash matrix updated
- **A.13 `keyColumns` rules defined**: PASS - column-keyed table; `ROW_HASH` table = included columns; service = `["key"]`; container `table:pos_state` = `["key"]`; synthetic empty
- **`table:pos_state` concrete domain tag**: PASS - literal `pos_state` container tag (no placeholder); leaf tags `pos_state:<service>` from service rows
- **Signed module-selection manifest defined**: PASS - exact `ModuleSelectionManifest` bytes, ML-DSA-87 authority signature via genesis-pinned `moduleSetAuthorityPubkey`, Node-local `settings/moduleSelection` persistence, `moduleSetVersion` derivation
- **Golden fixture B added**: PASS (historical eleventh-pass digest; superseded by twelfth-pass 645-byte fixture B with `service` key column) - ROW_HASH table `matching`, service `fee`, container `table:pos_state`; 634 bytes; digest `352b4d572ae98ae7e91701ff74f6ee94a1c6c87d2ff6e69f43b0bb9e6b84f5a3`
- **§16.3 regression tests added for all eleventh-pass findings**: PASS
- **§16.12 eleventh-pass disposition table present with 6 findings**: PASS
- **latest-review-findings.md has eleventh review pass section**: PASS
- **README.md names final commit, commands/exit codes, artifact SHA-256 hashes, changed files**: updated in final evidence commit (see README)
- **plan/manifest counts**: PASS - 49/49 tables (47 baseline + 2 planned), 36/36 services, 92/92 A.8 entries
- **layer dependency guard**: PASS - `helper/check-layer-deps.sh` exit 0
- **plan remains design-only; no production code changed**: PASS
- **unrelated helper/test working-tree changes preserved**: PASS

**Overall: PASS**


## Twelfth review pass checks (2026-12-28)

- **Fixture A consistent with A.2/A.8 and digest regenerated**: PASS - 432 bytes, digest `2f78330d6073700e0f0040f19138523ac3b3cb3cdaa168e28b8ef8b84b681045`; `blocks` keyEncoding `A.1 + A.4`, atC `A.6/A.4/R27`, seven included and five excluded columns in DDL order; generated field-by-field fixture-vs-A.2/A.8 check added (A.8 check 7, §16.3)
- **Fixture B pos_state service column classified and digest regenerated**: PASS - 645 bytes, digest `4dd0cc7230501963388adb873d140f0a09a548f52555abbc203600bf291a0ddc`; `keyColumns ["service","key"]`; all five `pos_state` DDL columns classified exactly once
- **Independent Python recomputation matches pinned fixture A/B**: PASS - canonical `coverageManifestBytes` prior to edits verified at 291/634 bytes and post-edit at 432/645 bytes with SHA-256 prefixes `BIGT-COVERAGE-V1`
- **Floor membership image compact (no depth-256 node image)**: PASS - A.10 `FloorMembershipImage` stores sorted `(keyMaterial, valueHash)` leaves only; exact formula `42 + sum(36 + keyMaterialLen_i)`; caps `snapshot.maxFloorImageBytes = 512 MiB`, `snapshot.maxFloorImageLeaves = 8,000,000`; 1M-leaf scale test/benchmark assigned to Phase 0.5/3b
- **R21 floor-distance bound reconciled with AncestryFold**: PASS - minimum `F.cl >= C.cl - W_confirmed`, max 4687-hop R18 walk; `MAX_ANCESTRY_WALK=4096` per-segment with `MAX_ANCESTRY_SEGMENTS=1024` (total 4,194,304 at `AncestryFold.java:439`); boundary tests added
- **Oversize leaf rule and caps defined**: PASS - canonical leaf record, `MAX_KEY_MATERIAL_BYTES=64 KiB`, `MAX_CANONICAL_LEAF_BYTES=24 MiB`, single-leaf chunk <=24 MiB + 4 KiB, single-leaf proof page <=24 MiB + 16 KiB, >24 MiB export fails closed; all below 32 MiB P2P default; tests added
- **Local-floor marker consistency fixed**: PASS - markers equal current floor identity (`snapshotId=ZERO_HASH` for `floorSource=0`), local floor advance upserts markers before core floor commit, non-ACTIVE-absent recovery reconciles idempotently (no stale-marker fatal defer); import-then-local-floor-advance crash tests added
- **Fresh-node ModuleSelectionManifest source defined**: PASS - mandatory genesis bundle + authenticated `snapbod` carrier (64 KiB cap, total 1,118,208 bytes), signature/chain/body/installed-module verification and persistence; forged/missing/body-mismatch tests added
- **snapvote aligns with §4.1 SnapshotVote**: PASS - canonical SnapshotVote payload (full 2592-byte pubkey + checkpointChainlength, 7305 payload / 7344 frame <= 8192), digest recomputed, body/anchor field reconstruction, mismatch/conflict rejection; tests updated
- **Durable headerChainDigest anchor tied to B23**: PASS - `snapfloor/hdranchain_<anchorChainlength>` `HeaderChainAnchor` (82 bytes) seeded with floor and committed before B23 delete; missing/mismatched anchor refuses deletion/defers restoration; crash recovery tests added
- **A.8 `snapfloor` prefix list includes `hdranchain_`**: PASS
- **A.2 `blocks` excluded columns in DDL order; A.2 `snapshot_apply_state` marker semantics updated**: PASS
- **A.10/A.11/A.13/B23/B24 mirrored in coverage-manifest.md, cleanup-inventory.md, latest-review-findings.md**: PASS
- **§16.13 twelfth-pass disposition table present with 9 findings**: PASS
- **§16.3 tests updated for all nine twelfth-pass findings**: PASS
- **§13.1 gate checklist includes fixture digests, compact image, manifest carrier, oversize caps, durable anchor**: PASS
- **plan remains design-only; no production code changed**: PASS
- **unrelated helper/test working-tree changes preserved**: PASS
- **layer dependency guard**: PASS - `helper/check-layer-deps.sh` exit 0 (see README twelfth-pass verification)

**Overall: PASS**


## Thirteenth review pass checks (2026-12-28)

- **Journal lifecycle defined and stale-journal paths closed**: PASS - A.10 completion transaction clears `journal` (or writes a transient `ACTIVE` equal to the floor); `PREPARED`/`COMMITTED` refuse reads/duty; a matching `ACTIVE` is cleared by recovery before serving; a local floor advance requires no `PREPARED`/`COMMITTED` journal and deletes a matching `ACTIVE` in the same core transaction as the new floor; the no-journal recovery row clears a matching `ACTIVE` and deletes all orphan `snapshot_staging` rows; R24/§5.1/§5.2/B24/§16.3 updated; no `non-ACTIVE`/`before ACTIVE`/`outside ACTIVE` wording remains (note: the `coverage-manifest.md` mirror retained `non-ACTIVE`/rollback wording until the fifteenth pass; see the fifteenth-pass section)
- **Mixed-service per-prefix classification committed**: PASS - A.13 canonical kind-4 `<service>/<prefix>` entries, one per A.8 service prefix (86), concrete non-Mixed class + non-mixed windowPolicy, Mixed per-prefix table for `leak`/`pos`/`randao`/`withdraw`, A.8 consistency check (8), R22 updated
- **Fixture C recomputed independently**: PASS (historical; superseded by the fourteenth-pass 1260-byte fixture C with the parent `pos` `prefixes` list) - `pos` service + 5 prefix entries = 1184 bytes, digest `aefd043516fcf81bfe23ae4b0f1926a0bac6d325c9e3804fedd2abf7417b1ba9`; fixtures A/B reproduce unchanged at 432/`2f78330d...` and 645/`4dd0cc72...`
- **`H|` derivation defined**: PASS (historical; superseded by the fourteenth-pass `lookback:finality`-derived `H|`) - `highestFinalizedEpoch = checkpointEpoch`, finality flag `1` from `SnapshotFloor.flags` bit 0 (bit 0 clear defers), `lookback:finality` agreement required when present, derived-field mismatch defers; §16.3 tests added
- **`snapabs` request cap fits `MAX_KEY_MATERIAL_BYTES`**: PASS - `snapshot.maxAbsRequestBytes = MAX_KEY_MATERIAL_BYTES + 4096 = 69,632`; >64 KiB key material rejected code 3/4; §4.2/R26/§5.3/Phase 3c/§16.3 updated (boundary test added)
- **`snapprf` proof page format consistent**: PASS - §4.2 now specifies the A.11 per-leaf `keyMaterial` + `valueBytes` + `256 * 32` siblings layout, whole-leaf 8 MiB packing with actual `leafCount`, single-leaf cap `MAX_CANONICAL_LEAF_BYTES + 16384`, no sibling deduplication in schema v1
- **`moduleSetAuthorityPubkey` in L0 release boundary**: PASS - named in R12, §5.1, §7 rows, §8 Phase 2/3c, §9.13, §13.1, §15, A.13, §16.3; genesis supply rule and release-manifest pin defined; missing key/manifest in the genesis bundle rejected
- **`FloorMembership` validation complete and module-root comparison fixed**: PASS - exact header equality with `floor`, module-set equality, `floor.stateRoot` recomputed as `SHA256("BIGT-STATE-V1" || sorted (moduleName, module.root))`, per-module root/leafCount/imageBytes/keySetDigest, exactly one `mtree_` per module, image header equality, A.8 namespace leaf hashing, sorted unique key hashes, linear size formula; negative tests for every mismatch
- **`snapoff` snapshotId semantics defined**: PASS - header carries `SHA256("BIGT-FSS-ID-V1" || snapshotBodyHash)` (not an echo of the zero request id), client recomputes/validates it (mismatch code 2 no writes), follow-up requests use it; echo rule explicitly exempted for `snapoff`; §16.3 transition test added
- **Stale review evidence removed**: PASS - duplicate obsolete `posvalidators` row deleted from `coverage-manifest.md`; §16.3 `snapvote` test validates the full 2592-byte `validatorPubkey` lookup (signer identity `SHA-256(pubkey)`) not a `signerPubkeyHash` field
- **Normative rules R1-R27 present once each**: PASS
- **A.2 49 unique tables; A.3 36 unique services; A.8 92 unique entries; 86 A.8 service prefixes**: PASS
- **Markdown table column consistency across plan and review artifacts**: PASS
- **Plan remains design-only; no production code changed**: PASS
- **Unrelated helper/test working-tree changes preserved**: PASS
- **Build verification**: PASS - `mvn -q -DskipTests package` exit 0 (2 min 06 s); `mvn -B verify` exit 0 (`BUILD SUCCESS`, all 8 modules; see README thirteenth-pass verification); `git diff --check` exit 0
- **Layer dependency guard**: PASS - `helper/check-layer-deps.sh` exit 0
- **Review evidence names commit `4f815fc1f`**: PASS (recorded in the fourteenth pass) - README baselines, thirteenth-pass verification and artifact hashes now name the committed thirteenth pass

**Overall: PASS**

## Fourteenth review pass checks (2026-12-28)

- **`H|` derivation consistent with A.9/A.10 and code**: PASS - A.10 derives `H|` `highestFinalizedEpoch` from `lookback:finality.highestFinalizedEpoch` (`finalityOnAncestry(C.cl, E_chain(C))`), removes the `== checkpointEpoch` equality, requires `flags` bit 0 and `finalityComplete == 1`; `CasperService.java:988-1065` (`epochBoundaryHash` first beacon `cl <= epoch * slotsPerEpoch`) and `:3246-3250` (`(cl - 1) / slotsPerEpoch` cap) bound it at `<= checkpointEpoch - 1`; §5.2 and §16.3 tests aligned
- **CoverageManifest `prefixes` rule and fixture C reproducible**: PASS - A.13 defines kind-2 `prefixes` as the sorted A.8 `Key prefixes` (empty for non-service/none) and requires equality with its kind-4 children; fixture C parent `pos` carries `["bridgeburn_","issuedlock_","issuedlockinfo_","slotsight_","usedslot_"]`; independently recomputed 1260 bytes / `997ab9a5d686a4d9cb79016ca74113324d47e42b9c25e965e88a6add9bfc4a3c`; fixtures A (432) and B (645) unchanged
- **A.8 `randao` prefix label accurate**: PASS - `withheld_` is labelled `A.3 (Derived-recompute prefix)` rather than Node-local
- **Floor clearance and seeding wording consistent with two-phase protocol**: PASS - R17/R24/§5.2/A.10/B17/B24 state the floor records are never cleared by a failed/discarded pre-`COMMITTED` import or by time cleanup, are replaced only atomically by a strictly higher verified floor (old `floor_<old>` terminator removed), and cleared only by operator full-DB reset; B17 seeds `floor_<C>` in the atomic completion transaction (A.10 step 5), not staging; `ACTIVE` is only the transient completion marker; §16.3 tests added (note: the `coverage-manifest.md` mirror was aligned in the fifteenth pass; see the fifteenth-pass section)
- **Thirteenth-pass review evidence names its commit**: PASS - README baselines and thirteenth-pass verification/hash block name `4f815fc1f` and the hashes match that commit; acceptance adds package/verify/layer-deps rows and `Overall: PASS`
- **Normative rules R1-R27 present once each**: PASS
- **A.2 49 unique tables; A.3 36 unique services; A.8 92 unique entries; 86 A.8 service prefixes**: PASS
- **Golden fixtures A/B/C independently recomputed**: PASS - A 432 / `2f78330d6073700e0f0040f19138523ac3b3cb3cdaa168e28b8ef8b84b681045`, B 645 / `4dd0cc7230501963388adb873d140f0a09a548f52555abbc203600bf291a0ddc`, C 1260 / `997ab9a5d686a4d9cb79016ca74113324d47e42b9c25e965e88a6add9bfc4a3c`
- **Markdown table column consistency across plan and review artifacts**: PASS
- **Plan remains design-only; no production code changed**: PASS
- **Unrelated helper/test working-tree changes preserved**: PASS
- **Build verification**: PASS - `mvn -q -DskipTests package` exit 0 (2 min 35 s, 2026-12-28); `mvn -B verify` exit 0 (`BUILD SUCCESS`, all 8 modules, 41:12 min, finished 2026-12-28T15:53:35+01:00); `git diff --check` exit 0 (see README fourteenth-pass verification)
- **Layer dependency guard**: PASS - `helper/check-layer-deps.sh` exit 0

**Overall: PASS**

## Fifteenth review pass checks (2026-12-28)

- **`coverage-manifest.md` floor-clearance row matches R17/R24/A.10/B17/B24**: PASS - `snapfloor` row states `floor`/`membership`/`mtree_<module>`/`hdranchain_<anchorChainlength>` are never cleared by a failed or discarded pre-`COMMITTED` import or by time cleanup, are replaced atomically (old `floor_<old>` terminator removed) only by a strictly higher verified floor, and are cleared only by operator full-DB reset; the superseded "explicit rollback/operator reset" wording is gone
- **`coverage-manifest.md` journal wording matches A.10/§5.1/B24**: PASS - `snapshot_apply_state` row says reconciled idempotently "when no `PREPARED`/`COMMITTED` journal exists (A.10)"; the superseded "non-ACTIVE journal" wording is gone
- **No stale floor/journal wording remains in the manifest**: PASS - `grep -n 'non-ACTIVE\|explicit rollback' plan/verification/2026-12-27-plan-review/coverage-manifest.md` returns `[]`
- **Artifact revision headers advanced to the fifteenth pass**: PASS - `coverage-manifest.md:1` and its re-check list, `cleanup-inventory.md:1` and its re-check list, `acceptance-checks.md:1`, and `README.md:3` ("third through fifteenth review passes") agree
- **§16.15 row 3 names `coverage-manifest.md`; §16.16 added**: PASS - the fourteenth-pass floor-clearance row now lists the manifest mirror, and §16.16 dispositions both fifteenth-pass findings
- **Normative rules R1-R27 present once each**: PASS
- **A.2 49 unique tables; A.3 36 unique services; A.8 92 unique entries; 86 A.8 service prefixes**: PASS
- **Golden fixtures A/B/C unchanged**: PASS - A 432 / `2f78330d6073700e0f0040f19138523ac3b3cb3cdaa168e28b8ef8b84b681045`, B 645 / `4dd0cc7230501963388adb873d140f0a09a548f52555abbc203600bf291a0ddc`, C 1260 / `997ab9a5d686a4d9cb79016ca74113324d47e42b9c25e965e88a6add9bfc4a3c`
- **Markdown table column consistency across plan and review artifacts**: PASS
- **Plan remains design-only; no production code changed**: PASS
- **Unrelated helper/test working-tree changes preserved**: PASS
- **Build verification**: PASS - `helper/check-layer-deps.sh` exit 0; `mvn -q -DskipTests package` exit 0; `mvn -B verify` exit 0; `git diff --check` exit 0 (see README fifteenth-pass verification)
- **Layer dependency guard**: PASS - `helper/check-layer-deps.sh` exit 0

**Overall: PASS**
