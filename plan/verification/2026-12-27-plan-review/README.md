# Plan review baseline: consensus state snapshots and history compaction

Date: 2026-12-27, revised 2026-12-28 (third review pass).
Plan under review: `plan/consensus-state-snapshot-history-compaction.md`.
Review document: `plan/consensus-state-snapshot-history-compaction-review.md`
(itself reviewed at `3dfe81826`, 2026-12-23).

## Baselines

- Current implementation / fact-check commit: `bfa404d11ea504f368daeac08558477eedeb699a`
  (2026-12-27, "docs(plan): harden snapshot sync and era-rebase design").
- Plan revision commit: `8ee328db3f9efda54f76fa1048f828af7e65d22b`
  (2026-12-27, "docs(plan): resolve snapshot compaction review blockers").
  The third review pass (2026-12-28) edits only plan/verification documents on
  top of this commit and re-checks the code facts in this tree.
- Review document baseline commit: `3dfe8182695c6af10a53a57fbffad404bc8c8e7b`
  (2026-12-23, "fix(l0): bound unauthenticated outputsOfTokenid and getAllConfirmedReward responses").
- Working tree at this check also contains unrelated operator-script edits
  (`helper/prod/*`, `layer0-server` genesis test). They were not modified.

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
| `BlockStoreService.cleanUpDo` | `BlockStoreService.java:4467-4479`; `prunedClosedOrders(rewardblock.getTimeSeconds())` at `:4471`; `maxRewardblock = rewardblock.getLastMiningRewardBlock() - 500` at `:4474`; `prunedHistoryUTXO(maxRewardblock)` at `:4476`; `prunedPriceTicker` call commented at `:4477-4478` |
| `prunedClosedOrders` wall-time + `LIMIT 1000` | `DatabaseFullBlockStore.java:1644-1657` (`validToTime < beforetime - 100 * ORDER_TIMEOUT_MAX`) |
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
| 47 distinct DDL tables; additive `outputs.spendpendingtxhash`; 35 `pos_state` services | see `coverage-manifest.md`; generated by parsing every `CREATE TABLE`/`ALTER TABLE ADD COLUMN` in main store modules and `pos_state` service constants/literals |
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
| `pos_state` service count (constants + literal call arguments) | 35 (see `coverage-manifest.md`) |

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
   `prevCheckpoint` chains on that id.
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
- `acceptance-checks.md`: acceptance criteria AC1-AC10 plus third-pass checks.
- `latest-review-findings.md`: latest review findings and dispositions.
