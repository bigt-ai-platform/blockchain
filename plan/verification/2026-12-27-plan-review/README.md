# Plan review baseline: consensus state snapshots and history compaction

Date: 2026-12-27.
Plan under review: `plan/consensus-state-snapshot-history-compaction.md`.
Review document: `plan/consensus-state-snapshot-history-compaction-review.md`
(itself reviewed at `3dfe81826`, 2026-12-23).

## Baselines

- Current implementation / fact-check commit: `bfa404d11ea504f368daeac08558477eedeb699a`
  (2026-12-27, "docs(plan): harden snapshot sync and era-rebase design").
- Review document baseline commit: `3dfe8182695c6af10a53a57fbffad404bc8c8e7b`
  (2026-12-23, "fix(l0): bound unauthenticated outputsOfTokenid and getAllConfirmedReward responses").
- Working tree at this check also contains unrelated operator-script edits
  (`helper/prod/*`, `layer0-server` genesis test). They were not modified.

## Code facts verified (line numbers at `bfa404d11`)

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
| `prunedHistoryUTXO` deletes spent outputs and `spend_index` with the same spender-chainlength predicate | `DatabaseFullBlockStore.java:1694-1720` |
| `prunedPriceTicker` deletes `matching` rows by 60-day wall time | `DatabaseFullBlockStore.java:1722-1750` |
| P2P floor static env, captured at P2P node construction | `P2PRelayService.java:91-92` (`p2p.prunedBelow:0`), `:169-170` service bits, `:178` `new P2PNode(..., services, prunedBelow)`; re-checked at `3dfe81826` line 91 |
| HTTP path reports real prune floor | `BlockService.java:570` |
| `ConsensusHistoryPreflight` re-parses stored bodies and skips blanked ones | `ConsensusHistoryPreflight.java:59,70`; skip at `:51-54,75-76`; called at `layer0-server/.../BeforeStartup.java:50` and `l1-order-server/.../OrderMatchBeforeStartup.java:38` |
| `SlotData.dagStateRoot` and canonical message hash | `SlotData.java:14,38-61` |
| `SlotDataCodec` compact class/version | `SlotDataCodec.java:17` (`SlotData2`), `:21` (`VERSION=5`), version checks `:87,:155,:247,:388`, write `:337` |
| `NetworkParameters` canonical digest groups and digest | `NetworkParameters.java:1322-1353` (`consensusParameterGroupDigests`), `:1355` (`consensusDigest`) |
| `StakeWeights.MAX_ACTIVE_VALIDATORS = 1024` | `StakeWeights.java:42` |
| ML-DSA-87 pubkey 2592 bytes, signature 4627 bytes | `PQConstants.java:34,48` |
| P2P default max message 32 MiB | `P2PNodeConfig.java:34-35`; `P2PRelayService.java:79-80` |
| Strict supermajority `voted * 3 > total * 2` | `CasperService.java:2992-3004`; `isEpochFinalized` at `:3419-3460` |
| Chain-derived finality anchor helpers | `CasperService.java:3190` (`finalizedAnchorOnAncestry`), `:3236` (`finalityOnAncestry`), `:988` (`epochBoundaryHash`); in-memory map `getLastFinalizedCheckpoint` at `:1158` |
| Epoch-start predicate is slot-based (`slot % slotsPerEpoch == 0`) | `SlotService.java:675-695` (`isEpochStartBeacon` at `:679`) |
| `SlotService.prunePosState` wall/chain floors | `SlotService.java:2287-2324`; `wallFloor` at `:2297`, list at `:2299-2324`, `pruneAttestationKeys` at `:2339`, `pruneLeakKeys` at `:2436` |
| `CasperService` equivocation/checkpoint pruning | `CasperService.java:2612-2630`, `:1093-1098` |
| `NotificationStore` nonce/subscription deletes | `NotificationStore.java:439-447`, `:276` |
| Vault and anchor tables | `PostgreSQLFullBlockStore.java:455-465` (`vault`), `:441-453` (`anchor`) |
| Node-local output columns | `PostgreSQLFullBlockStore.java:60-84` (`spendpending`, `spendpendingtime`) |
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

## Artifacts in this directory

- `README.md` (this file): baseline and verified facts.
- `coverage-manifest.md`: generated table/service manifest and completeness
  check (0 unclassified, 0 duplicates).
- `cleanup-inventory.md`: cleanup/retention path inventory.
- `acceptance-checks.md`: acceptance criteria AC1-AC10 commands and results.
