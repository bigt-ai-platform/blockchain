# Plan review baseline: consensus state snapshots and history compaction

Date: 2026-12-27, revised 2026-12-28 (third through eleventh review passes).
Plan under review: `plan/consensus-state-snapshot-history-compaction.md`.
Review document: `plan/consensus-state-snapshot-history-compaction-review.md`
(itself reviewed at `3dfe81826`, 2026-12-23).

## Baselines

- Current implementation / fact-check commit: `bfa404d11ea504f368daeac08558477eedeb699a`
  (2026-12-27, "docs(plan): harden snapshot sync and era-rebase design").
- Final eleventh-pass implementation/plan commit:
  `44a2e3f4bc8ad121f74f78c5c196f61f458c1697`
  (2026-12-28, "docs(plan): resolve eleventh snapshot review findings"),
  directly on top of `0a551a7e0` (tenth pass). The fifth through eleventh
  pass sections below record the tree state at the time of each pass; the
  eleventh pass is fully committed in `44a2e3f4b` and NOT left as a
  working-tree-only edit.
- Plan revision baseline commit: `8ee328db3f9efda54f76fa1048f828af7e65d22b`
  (2026-12-27, "docs(plan): resolve snapshot compaction review blockers").
  The third through tenth review passes (2026-12-28) edit only
  plan/verification documents; the eleventh pass edits the plan and
  verification documents in `44a2e3f4b`.
- Review document baseline commit: `3dfe8182695c6af10a53a57fbffad404bc8c8e7b`
  (2026-12-23, "fix(l0): bound unauthenticated outputsOfTokenid and getAllConfirmedReward responses").
- Working tree at this check also contains unrelated operator-script edits
  (`helper/prod/*`, `layer0-server` genesis test). They were not modified and
  are not part of commit `44a2e3f4b`.

## Code facts verified (line numbers at `bfa404d11`/this tree)

| Fact | Evidence |
|---|---|
| Production `slotsPerEpoch = 8` | `bigt-ai-core/src/main/java/net/bigtai/params/MainNetParams.java:67` (`setSlotsPerEpoch(8)`); default `32` at `NetworkParameters.java:665` |
| `WITHDRAWAL_DELAY_SLOTS = 8192`, `WITHDRAWAL_DELAY_EPOCHS = 256` (32-slot constant), `MAX_SEED_LOOKAHEAD = 4` | `bigt-ai-servercore/src/main/java/net/bigtai/server/service/StakeService.java:69,67,82` |
| `ATTESTATION_LOOKBACK_EPOCHS = 10`, `EVER_FINALIZED_MAX_STEPS = 4096` | `CasperService.java:2942,3394` |
| `BOOTSTRAP_FINALITY_LAG_EPOCHS = 4` | `bigt-ai-servercore/src/main/java/net/bigtai/server/service/base/ServiceBaseCheck.java:2682` |
| Prune keep window = 4096 + 10*slotsPerEpoch + 512 = 4688 on 8-slot chains; default `pruneKeepChainLength = 8192` | `BlockPruneService.java:48-49,67-77`; `ServerConfiguration.java:275` |
| `BlockPruneService` step/floor | `BlockPruneService.java:34-35` (`prune/blocks`), `:52` (`STEP=100`), `:126-149` (`pruneStep`), `:145-146` (byte update then separate floor save), `:188-191` (`prunedChainLength`) |
| `pruneBlockBytes` blanks only TRANSFER and BEACON bodies | `DatabaseFullBlockStore.java:1663-1675`; type filter re-checked at review commit `3dfe81826` line 1660 |
| `AncestryFold.MAX_CONFIRMED_BLOCKS = 200_000`, cumulative confirmed set | `AncestryFold.java:61`, checks at `:385,:408,:520`, `mergePrefix` at `:564` |
| `AncestryFold.MAX_ANCESTRY_WALK = 4096` | `AncestryFold.java:52` |
| `AncestryCheckpointIndex` service/stride/debug skip/clear | `AncestryCheckpointIndex.java:38` (`ancckpt`), `:44` (`CHECKPOINT_STRIDE=1024`), `:182-256` (`ensureSnapshot`), `:253-256` (debug + swallow), `:389-399` (`clearForBeacon`); re-checked at `3dfe81826` (`CHECKPOINT_STRIDE` line 44) |
| `BlockStoreService.cleanUpDo` | `cleanUp` passes `getMaxConfirmedReward` (confirmed tip, also named `confirmedTip` at `:2523`) at `:4462-4464`; `cleanUpDo` at `:4467-4479`; `prunedClosedOrders(rewardblock.getTimeSeconds())` (confirmed tip block time) at `:4471`; `maxRewardblock = rewardblock.getLastMiningRewardBlock() - 500` at `:4474`; `prunedHistoryUTXO(maxRewardblock)` at `:4476`; `prunedPriceTicker` call commented at `:4477-4478` |
| `prunedClosedOrders` block-time + `LIMIT 1000` | `DatabaseFullBlockStore.java:1644-1657` (`validToTime < beforetime - 100 * ORDER_TIMEOUT_MAX`, `beforetime` is the confirmed tip block time, not wall-clock) |
| `prunedHistoryUTXO` deletes spent outputs first then `spend_index` | `DatabaseFullBlockStore.java:1694-1720`: outputs delete `:1696-1703`, spend_index delete `:1707-1714`; same spender-chainlength predicate |
| `prunedPriceTicker` deletes `matching` rows by 60-day wall time | `DatabaseFullBlockStore.java:1722-1750` |
| P2P floor static env, captured at P2P node construction | `P2PRelayService.java:91-92` (`p2p.prunedBelow:0`), `:169-170` service bits, `:178` `new P2PNode(..., services, prunedBelow)`; re-checked at `3dfe81826` line 91 |
| HTTP path reports real prune floor | `BlockService.java:570` |
| `ConsensusHistoryPreflight` re-parses stored bodies and skips blanked ones | `ConsensusHistoryPreflight.java:59,70`; skip at `:51-54,75-76`; called at `layer0-server/.../BeforeStartup.java:50` and `l1-order-server/.../OrderMatchBeforeStartup.java:38` |
| Attestation signing covers `AttestationData.signingHash` (message fields include `beaconBlockHash`, source/target checkpoints); `BeaconCommitment` signs whole beacon | `AttestationData.java:67-96,139-155,179-227`; `BeaconCommitment.java:50-55,141-175`; beacon identity hashes the SlotData tx with proposer signature zeroed |
| `BeaconCommitment` uses `SlotDataCodec.toTransaction(params, sd.copyWithoutProposerSignature()).getHash()` | `BeaconCommitment.java:182-184` (`slotDataTxHash`); it does not call `SlotData.getMessageHash()` |
| `SlotData.getMessageHash()` and copy touchpoints | `SlotData.java:38-61` (hash fields incl. `attestationRoot`), `:101-115` (`copyWithoutProposerSignature` copies every field, currently no snapshot commitment) |
| `SlotDataCodec` compact layout and structural readers | `SlotDataCodec.java:21` (`VERSION=5`), `:81-126` (`proposerReveal` reads version, 4 longs, 3 hashes, then roots count), `:151-159` (`slotOf` delegates to `proposerReveal`), `:237-304` (`canonicalizeWithZeroProposerSignature` copies 3 hashes at `:256-258` then roots), `:339-383` (`encodeCompact`), `:385+` (`decodeCompact`) |
| Finality anchor helpers | `CasperService.java:3190-3230` (`finalizedAnchorOnAncestry` passes `epoch = tipChainlength / slots` at `:3199`); `:3236-3250` (`finalityOnAncestry` caps `highestEpoch = min(chainEpoch, (chainlength - 1) / slots)`); `:3135` `ChainFinalityAnchor`; `:988` `epochBoundaryHash` (package-private static) |
| Node-local wall-clock columns discovered in DDL/code review | `blocks.inserttime`/`chainlengthlastupdate` from `BlockEvaluation` (`BlockEvaluation.java:55-57`, `DatabaseFullBlockStoreBase.java:961-962`); `outputs.spendpending*` + additive `spendpendingtxhash` (`OrderPostgreSQLFullBlockStore.java:149-150`); `attestation_votes.inserted` (`PostgreSQLFullBlockStore.java:298`); `security_snapshot.createdtime = System.currentTimeMillis()/1000` (`SecuritySnapshotService.java:90`); `actionadmission.owner/inserttime` wall-clock lease (`OrderPostgreSQLFullBlockStore.java:201,235,294,318`) |
| `accountBalance` is a derived aggregate of outputs | `DatabaseFullBlockStore.java:3049,3144,3181` (insert/delete from view path) |
| `payoutscan` is a resumable scan cursor over contract event history | `PredictionContractExecutor.java:1611-1636` |
| 47 distinct DDL tables; additive `outputs.spendpendingtxhash`; 35 baseline `pos_state` services + planned Node-local `snapfloor` = 36 | see `coverage-manifest.md`; generated by parsing every `CREATE TABLE`/`ALTER TABLE ADD COLUMN` in main store modules and `pos_state` service constants/literals; `snapfloor` is planned (R24/A.10) |
| `SlotData.dagStateRoot` and canonical message hash | `SlotData.java:14,38-61` |
| `SlotDataCodec` compact class/version | `SlotDataCodec.java:17` (`SlotData2`), `:21` (`VERSION=5`), version checks `:87,:155,:247,:388`, write `:339` |
| `NetworkParameters` canonical digest groups and digest | `NetworkParameters.java:1322-1353` (`consensusParameterGroupDigests`), `:1355` (`consensusDigest`) |
| `StakeWeights.MAX_ACTIVE_VALIDATORS = 1024` | `StakeWeights.java:42` |
| ML-DSA-87 pubkey 2592 bytes, signature 4627 bytes | `PQConstants.java:34,48` |
| P2P default max message 32 MiB | `P2PNodeConfig.java:34-35`; `P2PRelayService.java:79-80` |
| Strict supermajority `voted * 3 > total * 2` | `CasperService.java:2992-3004`; `isEpochFinalized` at `:3419-3460` |
| Epoch-start predicate is slot-based (`slot % slotsPerEpoch == 0`) | `SlotService.java:675-695` (`isEpochStartBeacon` at `:679`) |
| `SlotService.prunePosState` wall/chain floors | `SlotService.java:2287-2324`; `wallFloor` at `:2297`, list at `:2299-2324`, `pruneAttestationKeys` at `:2339`, `pruneLeakKeys` at `:2436` |
| `CasperService` equivocation/checkpoint pruning | `CasperService.java:2612-2630`, `:1093-1098` |
| `NotificationStore` nonce/subscription deletes | `NotificationStore.java:439-447`, `:276` |
| Vault and anchor tables | `PostgreSQLFullBlockStore.java:455-465` (`vault`), `:441-453` (`anchor`) |
| Node-local output columns | `PostgreSQLFullBlockStore.java:60-84` (`spendpending`, `spendpendingtime`); `OrderPostgreSQLFullBlockStore.java:149-150` (`spendpendingtxhash`) |
| Table count (distinct `CREATE TABLE` names in main modules) | 47 (see `coverage-manifest.md`) |
| `pos_state` service count (constants + literal call arguments) | 35 baseline + planned `snapfloor` = 36 (see `coverage-manifest.md`); A.8 has 47 tables + 36 services + 7 synthetic entries = 90 entries |

### Re-checked at review commit `3dfe81826`

- `MAX_CONFIRMED_BLOCKS = 200_000` (line 61), checks at 385/408/520.
- `CHECKPOINT_STRIDE = 1024` (line 44).
- `MainNetParams.setSlotsPerEpoch(8)` (line 67).
- `pruneBlockBytes` type filter TRANSFER/BEACON (line 1660).
- `p2p.prunedBelow:0` (line 91).
- `BlockPruneService.FINALITY_WALK_STEPS = 4096` (line 48).
- `KAFKA_RETENTION_MS="${KAFKA_RETENTION_MS:-259200000}"` (line 92 at the
  review commit; line 97 at `bfa404d11` after comment growth).
- `FINALITY_WALK_STEPS` and `MAX_ANCESTRY_WALK` values are unchanged.

## Kafka retention facts

- Deployed/default setting: 3 days.
  `KAFKA_RETENTION_MS="${KAFKA_RETENTION_MS:-259200000}"` at
  `helper/prod/kafka/prod-kafka.sh:95-97`, applied at `:519` and `:528-532`.
- Docs stating 3 days: `helper/prod/prod.md:155,613,993`.
- Stale helper comments claiming a negative or unbounded retention:
  `helper/prod/l0-reset.md:52`,
  `helper/prod/prod-order.sh:414,2577,2588,2600`,
  `helper/prod/prod-social.sh:1535`.
- The plan treats these as documentation drift and defines DB-floor vs Kafka
  offset bootstrap and pre-floor replay suppression in R9 and §5.3.

## Housekeeping: `.gitignore`

At `bfa404d11`, `.gitignore:11-12` contains both:

```
helper/prod/order-reset-snapshots/
helper/prod/reset-snapshots/
```

`helper/prod/big-snapshots/` is at `.gitignore:9`. At the review commit
`3dfe81826` these entries were not yet present; the item is satisfied now.

## Third review pass (2026-12-28)

The latest review findings 1-8 and the minor floor-inversion wording are
dispositioned in `plan/consensus-state-snapshot-history-compaction.md` §16.4
and `latest-review-findings.md`:

1. Snapshot QC has its own signing path (R14): snapshot votes over
   `SHA256("BIGT-FSS-VOTE-V1" || snapshotCommitment)`, off-consensus duty,
   anchor-set validation, supermajority bitmap and size cap. Existing beacon
   attestations certify only the beacon's `snapshotCommitment`.
2. Selector enforces `anchor.epoch < e` using `e-1`/new helper and a
   non-multiple-chainlength test (`CasperService.java:3246-3250`).
3. `snapshotId` excludes QC and is deterministic over `snapshotBodyHash`;
   the fourth pass removes `prevCheckpoint` from the body entirely because a
   predecessor is not deterministic from `C`.
4. `validatorSetRoot`/`lookbackRoot` are module entries covered by
   `stateRoot`; no duplicate top-level body fields.
5. `SlotData` copy/codec/structural-reader touchpoints are explicit; the
   `BeaconCommitment` path uses copy+codec, not `getMessageHash()`.
6. Appendix A and `coverage-manifest.md` now list every table column/type,
   leaf key, included/excluded column and every service key/value encoding.
7. Appendix B B3 and `cleanup-inventory.md` require one transaction (or a
   documented split retry), with crash outcome an orphan `spend_index` row,
   never a spent output missing its index.
8. Phase 3c accepts only `C == A`; `C != A` (including `C > A`) is refused.
   A future `C > A` path requires an independently specified `AnchorChain`
   protocol with test vectors; it is not promised by prose.
   Minor: §5.1 step 5 now rejects peer ranges below (not above) the floor.

## Artifacts in this directory

- `README.md` (this file): baseline and verified facts.
- `coverage-manifest.md`: generated per-table/per-service column and key
  manifest with completeness check (0 unclassified, 0 duplicates).
- `cleanup-inventory.md`: cleanup/retention path inventory.
- `acceptance-checks.md`: acceptance criteria AC1-AC10 plus third- through tenth-pass checks.
- `latest-review-findings.md`: latest review findings and dispositions (third through eleventh passes).

## Fourth review pass facts (2026-12-28)

Re-checked in the working tree against `bfa404d11` line numbers:

| Fact | Evidence |
|---|---|
| `evm_receipt.inserttime` is wall clock | `ContractStoreBase.java:311` (`Utils.currentTimeSeconds()`); `bigt-ai-core/.../Utils.java:526-532` |
| `matching.inserttime` is block time | `OrderMatchingConfirmation.java:66` passes `block.getTimeSeconds()`; `ServiceBaseOrder.java:228-238`; `DatabaseFullBlockStore.java:1958` |
| `contractresult.inserttime` is block time | `ContractEngine.java:130-134,213-215` passes `block.getTimeSeconds()`/`winnerBlock.getTimeSeconds()`; `ContractStoreBase.java:291` |
| `orderresult.inserttime` has no in-tree main producer | `OrderPostgreSQLFullBlockStore.java:745` writes `record.getTime()`; no main-source constructor call for `OrderExecutionResult`; excluded from root |
| `SlotDataCodec.slotOf` returns -1 without a body | `SlotDataCodec.java:135-159`; body blanking at `DatabaseFullBlockStore.java:1663-1671` |
| `blocks` has no slot column; `BeaconFact` has no slot | `PostgreSQLFullBlockStore.java:40-57`; `BranchFacts.java:71-73` |
| `AncestryFold`/`finalityOnAncestry` terminate at `ancckpt` fold or genesis | `AncestryFold.java:443-449,552-562`; `CasperService.java:3270-3288`; debug-swallow at `AncestryCheckpointIndex.java:253-256` |
| `cleanUp` uses the confirmed tip | `BlockStoreService.java:4462-4468` (`getMaxConfirmedReward`), `confirmedTip` at `:2523`; bounds at `:4471` (confirmed tip block time) and `:4474` (`lastMiningRewardBlock - 500`) |
| `pruneJustificationStatesBelow` | `CasperService.java:5639-5665`, called at `:5404`; node-local `highestPersistedFinalizedEpoch` floor |
| `pruneLeakKeys` exceptions | `SlotService.java:2436-2450`; skips `delta_*`, retains `pending_*` and pending basis rows |
| `pruneAttestationKeys` uses wall-clock slot | `SlotService.java:2339-2340` (`getCurrentSlot()`) |
| `SlotService.prunePosState` floors | `SlotService.java:2287-2324` (wall floor for `posvalidators`/`pos`/`slotmap`, chain floor for `chainlen`/`casper`/`withdraw`/`leak`) |

## Fourth review pass resolutions

All ten findings from the fourth review are dispositioned in plan §16.5 and
`latest-review-findings.md`:

1. `evm_receipt.inserttime` removed from the leaf (excluded); `orderresult.inserttime`
   also excluded; `matching`/`contractresult` block-time inserttimes checked
   and kept.
2. Retained `blocks.slot` header column and snapshot floor metadata supply
   `checkpointSlot`; missing state defers, never commits -1.
3. `prevCheckpoint` removed from the signed FSS body (lineage deferred to a
   future `AnchorChain`).
4. R15 deterministic root/cleanup windows (`W_confirmed=4688`, `W_epoch=15`,
   `W_slot=120` at 8 slots) added in Appendix A.4 and mirrored in the
   coverage manifest; attestation prune uses `C.slot`.
5. TrustAnchor is explicitly operator-trusted as finalized; fields add
   `schemaVersion`/`ruleVersion`; equality includes `checkpointSlot` and
   versions; `validatorSetRoot` recomputed from the pinned sorted set.
6. `cleanUpDo` wording corrected to confirmed-tip-relative (`getMaxConfirmedReward`
   = confirmed tip; `rewardblock.getTimeSeconds()` is block time, not wall time).
7. Snapshot import seeds an `ancckpt` fold/floor terminator at `C`; readers
   terminate at the verified floor; tests added.
8. Appendix B adds B7a, B14, B15 (`pruneAttestationKeys`,
   `pruneJustificationStatesBelow`, `pruneLeakKeys`) and the cleanup inventory
   mirrors them.
9. `plan/consensus-era-rebase.md` entry criterion 1 no longer promises
   `A -> C`; `C == A` only, `C != A` refused.
10. QC bitmap is LSB-first with signature order by validator index; §4.1
    defines the exact mapping and rejects non-canonical encodings.

## Fifth review pass facts (2026-12-28)

Re-checked in the working tree on top of `4e6e3dad5`:

| Fact | Evidence |
|---|---|
| `pruneEpochVotes` floor `finalizedEpoch - 1`, call with `parent.epoch` | `CasperService.java:2279-2287`, called `:7652` |
| `pruneStaleEpochVotes` floor `currentEpoch - INACTIVITY_WINDOW_EPOCHS - 1` (= epoch-9), call with evaluation epoch | `CasperService.java:2297-2309`, called `:7441`; `INACTIVITY_WINDOW_EPOCHS = 8` at `:2908` |
| Both call `pruneEquivocationState`, which deletes `casper` `eq_`/`ceq_` rows below the caller floor | `CasperService.java:2611-2634` (`deletePosStateByServiceKeyRange` at `:2622-2626`) |
| `pruneLeakKeys` parses `owner_` by its value epoch and never deletes `leakburn_` rows | `SlotService.java:2436-2478` (`owner_` parse `:2465-2472`, key loop ends `:2476-2478`) |
| `isEpochStartBeacon` decodes SlotData and catches every exception as `false` | `SlotService.java:679-696` |
| `SlotDataCodec.decodeCompact` throws `PubkeyLookupException` on missing `ValidatorPubkeyIndex` | `SlotDataCodec.java:429-438` |
| `BridgeValidatorSetCommitment` domain and flat `{pubkey, weight}` encoding, no `activationIndex` | `BridgeValidatorSetCommitment.java:23-24,97-120` |
| `AncestryCheckpointIndex.Fold` carries cumulative `beacons`, `confirmed`, `confirmingBeacons`, `events` | `AncestryCheckpointIndex.java:68-72` |
| `walkFacts`/`finalityOnAncestry` stop at `load(store, cursor)` `fold_` | `AncestryFold.java:443-449,552-562`; `CasperService.java:3270-3288` |
| `SHA256("BIGT-SMT-EMPTY-V1")` golden constant | `1dbb21b7874475c45b1dc25b6e1fc31b3450160a8ff156dade8cd849dd4cfcfa` |

### Fifth review pass resolutions

All four findings from the fifth review are dispositioned in plan §16.6 and
`latest-review-findings.md`:

1. Persisted `casper` `eq_`/`ceq_` deletion is fixed at `E_chain(C) - W_epoch`
   regardless of the caller; in-memory maps (`pruneEpochVotes`,
   `pruneStaleEpochVotes`, `pruneCheckpointsBelow`) are node-local and
   separate; Appendix B adds B8a/B8b/B8c and fixes B7; B15 adds block-keyed
   `owner_`/`leakburn_` handling and the missing `leakburn_` deletion.
2. Selector uses retained `blocks.slot`/validated SlotData and
   `slot % slotsPerEpoch == 0`; `isEpochStartBeacon` is forbidden because it
   turns missing pubkey/body state into `false`/`NONE`; missing state defers.
3. R16 and Appendix A.5 define the exact validator-module SMT leaf encoding,
   golden vector, empty root, and explicit separation from
   `BridgeValidatorSetCommitment`.
4. `brfact` is a windowed Include (A.4/B16); R17/§5.2 define the
   `floor_<C>` `V|2` terminator record, `loadFloor`, and the reader path in
   `walkFacts`/`AncestryFold.walk`/`finalityOnAncestry`; below-window reads
   prune/defer deterministically.

## Sixth review pass facts (2026-12-28)

Re-checked in the working tree on top of `4e6e3dad5`:

| Fact | Evidence |
|---|---|
| `casper` vote maps are first-seen gossip caches | `CasperService.java:1993-2002` (`vote_`/`src_`/`tgt_`/`beacon_`), `:2315-2331` (`eq_`), `:752` (`ckpt_`), `:2481-2520` (`ceq_`), `:5580-5595` (`jstate_`) |
| `evotes_` persisted from node-local maps with local finality floor | `CasperService.java:2252-2272`, reload `:238-254` |
| `attestation` is a gossip receive cache pruned by wall-clock slot | `CasperService.java:2691-2722`; `SlotService.java:2339-2355` |
| `pos` `slotsight_` is a local proposal-sighting registry | `StakeService.java:4947-4970`; `SlotService.java:2303-2304`; bridge prefixes `L1CrosstangleHandler.java:80-88,439-487,657-699` |
| `duty` is validator-local slashing protection | `ValidatorDutyService.java:215-295` (`proposed_slot`/`attested`), `:604-686` (`attestation_guard_*`), `:562,1217-1232` (`bridge_sidecar_*`) |
| `attestation_votes` is a gossip LMD view | `GhostService.java:258-303` (delete on head change `:283`), reload `:219-255` |
| Social tables are submission-time admission cache | `SocialGroupStore.java:38-44,86-190` |
| `subtangle_permission` is HTTP-managed | `BaseDispatcherController.java:777,791`; `SubtanglePermissionService.java:25-40` |
| Mutable local validation flags in Include tables | `PostgreSQLFullBlockStore.java:40-57` (`blocks.confirmed`/`solid`), `:60-84` (`outputs.confirmed`), `:95` (`txreward.confirmed`), `:104` (`orders.confirmed`), `:140` (`ordercancel.confirmed`), `:197` (`tokens.confirmed`), `:441` (`anchor.confirmed`); `ContractStoreBase.java:583,601,611` (`contract*.confirmed`); `OrderPostgreSQLFullBlockStore.java:56` (`orderresult.confirmed`) |
| `matching` has no baseline block owner link | `PostgreSQLFullBlockStore.java:149` |

### Sixth review pass resolutions

All three findings from the sixth review are dispositioned in plan §16.7 and
`latest-review-findings.md`:

1. `casper` is Node-local (all prefixes), excluded from the root and A.4
   window; import resets the cache and rebuilds derived prefixes from
   canonical `lookback` entries; two-node/different-finality/gossip root
   equality test added.
2. `attestation`, `duty`, `pos` `slotsight_`/`usedslot_`, `attestation_votes`,
   social and subtangle tables are Node-local; `pos` bridge prefixes remain
   Include under R18. `duty` uses a per-validator out-of-band guard import and
   fails closed; snapshots carry no guard/cache rows.
3. R18 and Appendix A.6 add the state-at-C predicate (`ancestry(C)` at
   `<= C.cl`, canonical spend/claim/burn/lifecycle, mutable flags excluded)
   for every Include table and planned `matching.blockhash`/`chainlength`;
   R15 windows apply after R18; manifest/cleanup/acceptance updated.


## Seventh review pass facts (2026-12-28)

Re-checked in the working tree on top of `4e6e3dad5`:

| Fact | Evidence |
|---|---|
| `slash` vote history key has no on-ancestry owner; local prune and cap | `SlashingService.java:47-48` (`PRUNE_LOOKBACK_EPOCHS=20`, `MAX_VOTE_HISTORY=4096`), `:259-277` (`persistAttestation`/`deleteAttestation`), `:286-291` (`voteKey` `attv_...`), `:315-358` (`recordVote` chain-epoch cut and `MAX_VOTE_HISTORY` trim), `:952-1047` (gossip equivocation checks) |
| `valkey` is written lazily and for stored side-branch STAKE blocks | `ValidatorPubkeyStore.java:36-60` (`remember` fallback on lookup miss calls `remember`), `StakeService.java:695-715` (`rememberStakeKey` for any stored STAKE block, including competing branch) |
| `randao` `withheld_*` is diagnostic and failure-swallowed | `RandaoService.java:100-101,532-534,626-639` (write failures debug-logged; comment: "never read by consensus") |
| `randao` `fseed`/`fsep` are persisted local finality values | `RandaoService.java:143-150,168-180` |
| `stake_bonds` service marker is `seeded_at_epoch` = `"1"` from a local scan | `StakeService.java:2141-2142,2157-2193` |
| `leak` `pending_<epoch>` is a local deferral marker | `CasperService.java:3785-3882,3995,6935` (write `:3859-3869`, deletes `:3788,3882,3995,6935`) |
| `consensusinvalid` is a durable invalid-block verdict cache matching `reject` | `BlockStoreService.java:1185-1198,1206-1268,1297,1341-1376` (key formats `:1206-1228`; `reject` at `:1191,1341-1376`) |
| `withdraw/cursor` has no main writer or caller | `StakeService.java:106` (`WITHDRAW_CURSOR_KEY`), `:8793-8806` (`withdrawalCursor` reader; no callers in main) |
| `fee` row is written only for positive surplus | `BlockSaveService.java:500-505` (returns early when `feeSurplus <= 0`) |

### Seventh review pass resolutions

All five findings from the seventh review are dispositioned in plan §16.8 and
`latest-review-findings.md`:

1. `slash` → Node-local, `valkey` → Derived-recompute, `randao` → Mixed
   (`fseed`/`fsep` Include, `withheld_*` Derived), `stake_bonds` service →
   Node-local, `leak` → Mixed (`pending_*` Node-local). A.3/A.4/§4.3/R6/R7
   updated; root-equality and import tests added.
2. Appendix A.7 added: canonical position/membership for every Include
   `pos_state` service/prefix (22 rows), including canonical singletons
   `fee` and `randao` `fseed`/`fsep` derived from `ancestry(C)` and always
   materialized; `withdraw/cursor` Node-local legacy; `posslash`/`posexit`
   positions mapped from value chainlength; `pos` bridge prefixes owned by
   the confirming L1 block hash in the value.
3. `consensusinvalid` → Node-local matching `reject`, Appendix B B22.
4. Appendix B B20/B21/B22 added for `SlashingService` vote-history prune,
   `CasperService` `pending_<epoch>` writes/deletes, and verdict caches;
   B15 updated; R7 names `SlashingService` and B20-B22.
5. Corrected the sixth-pass claim; regenerated class counts (services
   Derived 5, Include 18, Node-local 8, Mixed 4; tables 47 unchanged).


## Eighth review pass facts (2026-12-28)

Re-checked in the working tree on top of `c2fb1a7ae`:

| Fact | Evidence |
|---|---|
| `posslash`/`posexit` branch-keyed rows are written for the confirming beacon | `StakeService.java:4023-4038` (`recordBranchPosition` saves `service`, key `Utils.HEX.encode(pubkey) + ":" + confirmingBeaconHash.toString()`, value `ledgerValue(position, generation)`); `ledgerValue` `:4041-4044` writes `Long.toString(position) + ":" + generation`; callers `:3034` (`recordSlashConfirmedAt`), `:3066` (`recordExitConfirmedAt`) |
| Ancestry ledger lookups prefer branch rows over the legacy row | `StakeService.java:4206-4240` (`slashChainlengthOnAncestry` prefix `Utils.HEX.encode(pubkey) + ":"`, `sawBranchRecord` returns `best` at `:4236-4238`); `:4261-4292` (`ledgerHasPositionOnAncestry` prefix same, legacy fallback only when `!sawBranchRecord` at `:4290-4292`); `generationMatches` `:4068-4074`; `parsePosition` `:2122-2137` |
| Branch-ledger unwind delete path | `StakeService.java:4077-4100` (`clearBranchLedgersForBeacon` deletes `posslash`/`posexit` keys ending in `":" + beaconHash`); called from `PosTransitionService.java:343-349` during unconfirm (`clearStakeConfirmationsForBeacon`, `clearBranchLedgersForBeacon`, `clearBranchEffectFactsForBeacon`); `clearBranchEffectFactsForBeacon` at `StakeService.java:4108-4175` |
| `branchGenerationForExit` resolves the branch-derived generation | `StakeService.java:3070-3100` (`latestBranchGeneration` `:6380`, genesis-seed identity fallback `:3097-3099`) |

### Eighth review pass resolutions

Both findings from the eighth review are dispositioned in plan §16.9 and
`latest-review-findings.md`:

1. A.3, A.7 and `coverage-manifest.md` now list both `posslash`/`posexit`
   key forms: legacy `<pubkeyHex>` and branch `<pubkeyHex>:<confirmingBeaconHash>`
   with value `<position>:<generation>`. A.7 requires the branch row's
   confirming beacon on `ancestry(C)` at `<= C.cl`, `<position>` equal to the
   confirmed slash/exit block on that ancestry, and `<generation>` equal to
   the on-ancestry generation; sibling-branch/other-generation rows are
   excluded and the legacy row is a member only without an on-ancestry branch
   row. §16.3 adds the branch-key membership test.
2. Appendix B B10 and `cleanup-inventory.md` B10 add
   `StakeService.java:4077-4100` (`clearBranchLedgersForBeacon`,
   `:<beaconHash>` suffix delete for unconfirmed beacons, called from
   `PosTransitionService.java:343-349`) and the `clearBranchEffectFactsForBeacon`
   `:4108-4175` row; the A.4 full-state paragraph names the suffix delete as
   the explicit branch-rollback exception that must refuse at or below
   finalized `C`.

## Ninth review pass facts (2026-12-28)

Re-checked in the working tree on top of `f18e109a7`:

| Fact | Evidence |
|---|---|
| Branch-rollback unwind methods and the rows they delete | `StakeService.clearStakeConfirmationsForBeacon` `:1692-1719` deletes `stakeconf` branch rows (`STAKE_CONFIRMATION_SERVICE`) and `stakeact` rows when no other confirmation remains; `clearBranchLedgersForBeacon` `:4077-4100` deletes `posslash`/`posexit` keys ending in `:` + beacon; `clearBranchEffectFactsForBeacon` `:4108-4175` clears `BranchFacts` (`brfact`), `refout`, `bridge_confirm`, `ancckpt`, `withdraw`, `slashout`, `slashprogress`, `posslash_ev`; all three called at `PosTransitionService.java:343-349` |
| `sawBranchRecord` suppresses legacy for any branch row | `StakeService.java:4206-4240` (`sawBranchRecord = true` at `:4217`, return at `:4236-4238`), `:4261-4292` (`sawBranchRecord = true` at `:4271`, legacy only if `!sawBranchRecord` at `:4290-4292`); `blockOnAncestry` is checked only after the generation check (`:4232,4286`) |

### Ninth review pass resolutions

Both findings from the ninth review are dispositioned in plan §16.10 and
`latest-review-findings.md`:

1. A.4's exclusivity wording is removed; A.4, B10 and `cleanup-inventory.md`
   B10 list all three branch-rollback unwind paths (`clearStakeConfirmationsForBeacon`,
   `clearBranchLedgersForBeacon`, `clearBranchEffectFactsForBeacon`) as the
   explicit non-time-based exceptions on full-state Include rows, all refused
   at or below finalized `C`; §16.9 row 2 updated; §16.3 covers all three.
2. A.7 keeps the deterministic at-C legacy-row rule but replaces the
   "matching" citation with current-code `sawBranchRecord` behavior and the
   requirement to canonicalize to the on-ancestry criterion; A.3 distinguishes
   current local behavior from the A.7 criterion; manifest and §16.3 updated
   with the sibling-branch-row/legacy-only case.

## Tenth review pass facts (2026-12-28)

Re-checked in the working tree on top of `f18e109a7`:

| Fact | Evidence |
|---|---|
| `P2PServices` service bits and next free bit | `bigt-ai-core/src/main/java/net/bigtai/p2p/wire/P2PServices.java:9` (`NODE_NETWORK_LIMITED = 1L << 10`); `NODE_SNAPSHOT = 1L << 11` is the next free bit (A.11/R26) |
| P2P message max is 32 MiB | `bigt-ai-core/src/main/java/net/bigtai/p2p/wire/P2PNodeConfig.java:34-35` (default 33554432) and `bigt-ai-servercore/src/main/java/net/bigtai/server/service/P2PRelayService.java:79-80` (`p2p.maxMessageBytes:33554432`) |
| `SlotService` canonical `_chain` snapshot key and chain-scoped flag | `SlotService.java:982-984` `boundarySnapshotKey` appends `_chain` to `legacyBoundarySnapshotKey`; legacy key `:987-989`; `chainScopedSnapshot` returns true `:995-997`; writer saves boundary key `:1184`; readers `:1205,1284`; legacy delete `:1234` |
| `blocks` has no baseline `slot` column and `SlotDataCodec.slotOf` is body-dependent | `PostgreSQLFullBlockStore.java:40-57`; `SlotDataCodec.java:135-159`; `pruneBlockBytes` blanks BEACON bodies `DatabaseFullBlockStore.java:1663-1671` |
| Settings version chain is `08`; FSS `schemaVersion` is not the mutable string | `PostgreSQLFullBlockStore.java:626` (`dbupdateversion("08")`) |
| `evm_receipt.inserttime` writer is wall clock | `ContractStoreBase.java:311` (`Utils.currentTimeSeconds()`) |
| P2P factory receives services/prunedBelow at construction; floor changes need re-advertise/reconnect | `P2PRelayService.java:169-170,178` |
| `AncestryFold`/`finalityOnAncestry` terminate only at `fold_`/genesis | `AncestryFold.java:443-449,552-562`; `CasperService.java:3270-3288` |
| `CasperService` finality/checkpoint helpers (code facts for floor/lookback derivation) | `CasperService.java:3190-3250,3270-3288,3419-3460` (selector strict below-e and canonical finality derivation) |

### Tenth review pass resolutions

All twelve findings C1-C12 are dispositioned in plan §16.11 and
`latest-review-findings.md`, with the coverage manifest, cleanup inventory
and acceptance checks updated:

1. C1: `blocks`/`txreward` are windowed Include (R20/A.4) with pre-window
   history committed by the canonical `lookback:hdrchain` / `hdrchain_anchor`
   digest (A.9); permanently-carried full-state tables (`userdata`,
   `evm_receipt`, `security_snapshot`, `anchor`, `stake_bond_burns`) are
   explicitly named and measured in the Phase 0.5 baseline; Appendix B B23
   defines header/txreward window cleanup.
2. C2: R21 defines floor-membership membership below the verified floor;
   floor record + membership index + `floor_<F>` terminate ancestry walks;
   missing/extra below-floor rows defer/exclude; tests added.
3. C3: R19 domain tags and `keyMaterial = u16(len(domainTag)) || domainTag ||
   keyBytes`; A.8 gives a unique namespace/module/domain tag for all 47
   tables + 36 services + 7 synthetic entries (90 total); collision and
   unclassified-entry tests added.
4. C4: R22/A.13 define the canonical `coverageManifestBytes` layout,
   `stateCoverageDigest`, version composition (`schemaVersion = 0x00010001`,
   settings version `08`/core version 1 plus probes), per-module versions and
   a golden layout fixture (291 bytes, digest
   `017dda3eedfc6c225714af9fa96d61a738ef56f40cfe0c74daa88891ab7c118a`).
5. C5: A.9 gives full key/value/domain/class/at-C/window definitions for
   `lookback:ckpt`, `lookback:just`, `lookback:eq`, `lookback:finality` and
   `lookback:hdrchain`, with golden tests and unknown-kind fail-closed.
6. C6: R24/A.10 define the planned Node-local `snapfloor` service (`floor`,
   `journal`), exact `SnapshotFloor`/`ImportJournal` encodings, selector/R21
   read path, `floor_<C>` cross-check, clear/replace rules and B17/B24.
7. C7: R26/A.11 distinguish the 1 MiB leaf-chunk cap from control frames:
   QC 8 MiB, manifest 8 MiB, proof 8 MiB, body 1 MiB, rejection 1 KiB; QC
   worst case 4,738,294 bytes fits the 8 MiB cap.
8. C8: R26/A.11 define the versioned wire catalogue
   (`snapreq`/`snapoff`/`snapbod`/`snapmnf`/`snapchnk`/`snapprf`/`snapabs`/
   `snapqc`/`snaprej`), `NODE_SNAPSHOT = 1L << 11`, addressing, manifest
   pagination + SMT inclusion proofs, chunk/proof verification, resume and
   timeouts, duplicates/malformed rejection and capability-bit semantics.
9. C9: R25/A.12 define durable `duty/snapshot_vote_<sha256(pubkey)>_<epoch>`
   with exact bytes, atomic check/write before signing, conflict refusal,
   fail-closed unreadable behavior, restart survival, import reset and
   out-of-band acknowledgement; B18 updated.
10. C10: R27/A.12 fix canonical `blocks.slot` (BEACON signed slot, non-BEACON
    `-1`, BEACON `-1`/legacy defer, migration/backfill) and canonical
    `posvalidators` `_chain` membership (shared/legacy/sibling excluded,
    missing `_chain` defers).
11. C11: R24/A.10 define cross-store two-phase staging (`PREPARED`,
    `COMMITTED`, per-store idempotent swap + applied marker, `floor`+`ACTIVE`)
    with crash/recovery matrix and crash-injection tests; B24 added.
12. C12: R12/§9.13/§13.1/§15 record the L0 release boundary: v6/parameter
    change requires explicit L0 approval + fresh L0 genesis; ORDER proving
    ground uses a pinned pre-v6 L0 image/core artifact or coordinated L0
    fresh-genesis cut; no mixed v5/v6 mesh; `helper/check-layer-deps.sh` does
    not enforce codec version.

## Tenth review pass checks (2026-12-28)

- Appendix A.8 namespace/module/domain map: 90 unique entries (47 table + 36
  service + 7 synthetic), 0 duplicates, every entry has a non-empty
  namespace/module/domain tag.
- Appendix A.9-A.13 present and cross-referenced from R19-R27, §16.3 and
  §16.11.
- Coverage manifest recomputed: 47/47 tables, 36/36 services, 90/90 A.8
  entries; golden fixture 291 bytes and digest
  `017dda3eedfc6c225714af9fa96d61a738ef56f40cfe0c74daa88891ab7c118a`;
  `schemaVersion = 0x00010001`.
- Verification commands: `helper/check-layer-deps.sh` exit 0; `mvn -q
  -DskipTests package` exit 0; `mvn -B verify` exit 0 (BUILD SUCCESS, all 8
  modules, 31:07).
- Plan remains design-only; no production code changed; unrelated helper/test
  working-tree changes preserved.

## Eleventh review pass (2026-12-28)

Review target: `plan/consensus-state-snapshot-history-compaction.md` at plan
revision commit `0a551a7e0` plus the eleventh-pass changes committed as
`44a2e3f4bc8ad121f74f78c5c196f61f458c1697` ("docs(plan): resolve eleventh
snapshot review findings"). All six findings are dispositioned in plan §16.12
and covered by §16.3 tests; `latest-review-findings.md` carries the same
disposition table.

### Eleventh review pass facts checked

| Fact | Evidence |
|---|---|
| A.4 window predicates for `outputs`/`orders` (unspent always, spent `spender.cl >= C.cl - W_confirmed`), `spend_index` (`confirmedchainlength >= C.cl - W_confirmed`), `posvalidators`/`slotmap` (epoch/slot windows) | plan Appendix A.4 window table; A.8 previously marked all five `full-state`, contradicting A.4/R15 and A.13's `windowPolicy` mapping |
| A.13 golden manifest fixture A | independent SHA-256 recomputation: 291 bytes, `stateCoverageDigest = 017dda3eedfc6c225714af9fa96d61a738ef56f40cfe0c74daa88891ab7c118a`; unchanged by this pass |
| A.13 golden manifest fixture B (new) | independent recomputation: 634 bytes, `stateCoverageDigest = 352b4d572ae98ae7e91701ff74f6ee94a1c6c87d2ff6e69f43b0bb9e6b84f5a3` (ROW_HASH table `matching`, service `fee`, container `table:pos_state`) |
| `floor_<C>` format previously had `D\|` without `snapshotCommitment` | plan §5.2/R17 before this pass; A.10 required matching `snapshotCommitment` against it, so the cross-check was not computable |
| Local floor (`floorSource=0`, Phase 3b) has no snapshot body/chunk manifest | plan §4/§5.2/Phase 3b design; `SnapshotFloor` required `snapshotId`/`snapshotCommitment`/`chunkManifestRoot`/chunk counters unconditionally |
| ML-DSA-87 signature size for `snapvote` cap | `PQConstants.java:48` (4627 bytes; corroborated in the page-4 facts table above) |
| P2P default max frame 32 MiB | `P2PNodeConfig.java:34-35`; `P2PRelayService.java:79-80` (as recorded above) |
| Tables/services before this pass | 47 baseline tables + planned `snapfloor` service = 36 services; this pass adds two planned Node-local tables `snapshot_staging` and `snapshot_apply_state` -> 49 tables / 36 services / 92 A.8 entries |
| Prior implementation/plan commit named for tenth pass | `0a551a7e0` ("docs(plan): resolve tenth snapshot review findings"), parent of `44a2e3f4b` |

### Eleventh review pass resolutions

1. **A.8/A.4 window-policy contradiction.** A.8 now marks `outputs`/`orders`
   `partial-window` and `spend_index`/`posvalidators`/`slotmap`
   `R15-windowed`; A.13 adds `windowPolicy` code 5 `partial-window` and the
   exact label map; A.8 adds an A.4-equivalence paragraph and mandatory
   consistency check (6) asserting every A.8 policy equals the A.4 derivation
   (no A.8 `full-state` row in the A.4 window table); `coverage-manifest.md`
   and §16.3 updated.
2. **Floor contract incomplete/inconsistent.** A.10 adds
   `snapfloor/membership` (`FloorMembership`) and `snapfloor/mtree_<module>`
   (`FloorSmtImage`) with exact encodings, verification (`moduleRoot`/
   `keySetDigest`/counts) and R21 keyHash membership proof; conditional
   `floorSource` semantics fix `floorSource=0` to `snapshotId =
   snapshotCommitment = ZERO_HASH`, `chunkManifestRoot = ZERO_HASH`,
   `chunkCount = 0`, local `leafCount` and `floorSource=1` to non-zero
   imported values; R17/§5.2 `D|` line becomes
   `D|<stateRoot>|<snapshotId>|<snapshotCommitment>|<coverageDigest>` (both
   ZERO for local floors) so the floor/`floor_<C>` cross-check is computable;
   B17/B24/lifecycle/tests updated.
3. **A.11 request/response and vote transport.** Added common
   `(u16 version, u8 frameKind, u32 requestId, 32 snapshotId)` header and exact
   REQUEST/RESPONSE payloads for `snapreq`/`snapoff`/`snapbod`/`snapmnf`/
   `snapchnk`/`snapprf`/`snapabs`/`snapqc`/`snaprej`; `snapprf` leaves carry
   `keyMaterial` + `valueBytes` + siblings (recompute `keyHash`/`leafHash`);
   `snapabs` request/response carry full R19 `keyMaterial`; new `snapvote`
   frame (`signerPubkeyHash`, commitment, digest, epoch, checkpoint hash,
   4627-byte signature, `snapshot.maxVoteBytes = 8192`) with validation,
   idempotent duplicate, conflict code 9 and QC assembly in R14 order; §4.2
   proof inputs updated to `keyMaterial` and manifest leaf value size fixed to
   108 bytes; negative tests added.
4. **Staging storage and pre-`PREPARED` recovery.** Added planned Node-local
   tables `snapshot_staging` (`snapshot_id`, `store_name`, `domain`,
   `row_ordinal`, `leaf_key`, `leaf_value`, `row_hash`, PK
   `(snapshot_id, store_name, domain, leaf_key)`) and `snapshot_apply_state`
   (`store_name` PK, `applied_snapshot_id`, `applied_checkpoint_hash`,
   `applied_checkpoint_chainlength`) with exact `row_hash`/`stagedHash`
   serialization, A.2/A.8 classification and B24 lifecycle; pre-`PREPARED`
   recovery enumerates `SELECT DISTINCT snapshot_id FROM snapshot_staging` in
   every store, deletes all staging rows and validates markers against
   `snapfloor/floor` (mismatch is a fatal defer); crash matrix and tests
   updated; counts 47->49 tables, 90->92 A.8 entries.
5. **A.13 manifest reproducibility.** Defined `keyColumns` rules (column-keyed
   table; `ROW_HASH` table = included columns with `keyBytes = ROW_HASH`;
   service = `["key"]` raw key string with service identity only in
   `pos_state:<service>`; container `table:pos_state` = `["key"]`; synthetic
   empty); `table:pos_state` now uses concrete domain tag `pos_state`, a
   container class note and `mixed (A.4/A.7)` window policy; added exact
   `ModuleSelectionManifest` encoding, ML-DSA-87 signature by the
   genesis-pinned `moduleSetAuthorityPubkey`, Node-local
   `settings/moduleSelection` persistence and `moduleSetVersion`/
   `MODULE_SCHEMA_SET_VERSION` derivation; golden fixture B added.
6. **Review evidence.** This README now names the final implementation/plan
   commit `44a2e3f4bc8ad121f74f78c5c196f61f458c1697`, the exact commands/exit
   codes, artifact SHA-256 hashes and changed-file list; earlier pass sections
   remain historical records.

### Eleventh review pass verification

Commands run on the final tree (commit
`44a2e3f4bc8ad121f74f78c5c196f61f458c1697`; code unchanged by the docs-only
commit):

- `helper/check-layer-deps.sh` -> exit **0** (`layer-dependency guard: OK`).
- `mvn -q -DskipTests package` -> exit **0** (2026-12-28, 102 s).
- `mvn -B verify` -> exit **0** (`BUILD SUCCESS`, all 8 modules,
  32:20 min, finished 2026-12-28T11:38:53+01:00).

Artifact SHA-256 hashes (computed from the committed tree at
`44a2e3f4bc8ad121f74f78c5c196f61f458c1697`; this README is not self-hashed):

| Artifact | SHA-256 |
|---|---|
| `plan/consensus-state-snapshot-history-compaction.md` | `265a1f4b489e70ffe42b8ea78b5081f65ac6a32760718c71e49745b00c4bc35f` |
| `plan/verification/2026-12-27-plan-review/coverage-manifest.md` | `e6008ec04a25c5dbc7d814f7fd22a9b5b45af2d30bf4f8a97a14c25aaa5c705b` |
| `plan/verification/2026-12-27-plan-review/cleanup-inventory.md` | `8c6bdd9135c528ee0f04edfa30ca8787213100335097fe6df2b6699ec83bff61` |
| `plan/verification/2026-12-27-plan-review/acceptance-checks.md` | `943143818944b163739b9879562005b356b324dfc96bfeced0b2df1347241388` |
| `plan/verification/2026-12-27-plan-review/latest-review-findings.md` | `2a00f8f22bfd6f1c19f72904729770d9f076f4f5d6d70cc68061e2a4391516bf` |

Changed files in `44a2e3f4b` (relative to `0a551a7e0`; this README evidence
update is committed immediately after it):

- `plan/consensus-state-snapshot-history-compaction.md`
- `plan/verification/2026-12-27-plan-review/acceptance-checks.md`
- `plan/verification/2026-12-27-plan-review/cleanup-inventory.md`
- `plan/verification/2026-12-27-plan-review/coverage-manifest.md`
- `plan/verification/2026-12-27-plan-review/latest-review-findings.md`

Final eleventh-pass status: **PASS** - all six findings resolved in the plan
and verification artifacts; consistency checks (tables 49/49, services 36/36,
A.8 entries 92/92, markdown table columns, golden fixture digests) pass; plan
remains design-only; unrelated working-tree changes (`helper/prod/*`,
`layer0-server` genesis test) were preserved and are not part of the commit.
