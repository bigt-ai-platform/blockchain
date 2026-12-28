# Latest review findings and dispositions (2026-12-28)

Review target: `plan/consensus-state-snapshot-history-compaction.md` at plan
revision commit `8ee328db3`. Code facts were re-checked in the same tree.

All eight findings plus the minor wording item are addressed in the plan.
Evidence is recorded here and in `README.md`; the plan §16.4 carries the
same dispositions.

| # | Finding | Code evidence checked | Plan resolution |
|---|---|---|---|
| 1 | FSS QC had no signing path; plan conflated existing beacon attestations with a `snapshotBodyHash` QC | `BeaconCommitment.java:182-184` uses `SlotDataCodec.toTransaction(params, sd.copyWithoutProposerSignature()).getHash()`; `AttestationData.java:67-96,139-155` signs `AttestationData.signingHash` (slot/epoch/head/checkpoints), not `snapshotBodyHash` | R14 defines a separate snapshot vote: `snapshotVoteDigest = SHA256("BIGT-FSS-VOTE-V1" \|\| snapshotCommitment)`, ML-DSA-87 signature by validators in the active set at `C`, off-consensus duty, at most one digest per checkpoint, validation against the anchor set (for `C == A`), supermajority bitmap and size cap. §4.1 states existing attestations certify only the boundary beacon's committed `snapshotCommitment`, not the snapshot QC. Tests added in §16.3 and Phase 2. |
| 2 | Selector did not enforce `C.epoch < e`; helper can return epoch `e` when `chainlength % slots != 0` | `CasperService.java:3199` passes `tipChainlength / slots`; `:3246-3250` caps at `min(chainEpoch, (chainlength - 1) / slots)`, which equals `e` when `chainlength % slots != 0` | R4 and §4.1 compute `finalityOnAncestry(..., e - 1)` or a new `finalizedAnchorOnAncestryBelow(..., maxExclusiveEpoch = e)`, require `anchor.epoch < e` defensively, and require a non-multiple-chainlength test (in addition to a multiple). |
| 3 | `snapshotId` hashed QC (non-canonical across signer subsets), breaking `prevCheckpoint` and `A -> C` chain | QC allows `S <= N` signers with variable bitmap/signature count (plan §4.1) | R13 defines `snapshotId = SHA256("BIGT-FSS-ID-V1" \|\| snapshotBodyHash)`, excluding QC entirely; the fourth pass removes `prevCheckpoint` from the signed body. §4.1 verification never signs/uses `snapshotId`; tests require identical `snapshotId` for different valid signer subsets. |
| 4 | `validatorSetRoot`/`lookbackRoot` were both inside and outside `stateRoot` | Plan field table listed them as top-level and "also covered by `stateRoot`"; prose said they were not children of `stateRoot` | R13 and §4 field table remove the duplicate top-level fields. Both are ordinary `modules` entries (`modules["validator"].root`, `modules["lookback"].root`) covered by `stateRoot`; `snapshotCommitment` derives from `snapshotBodyHash`, so no separate field formula can drift. Single arrangement; test requires no duplicate top-level fields. |
| 5 | `SlotData` signing/parsing updates incomplete; R12 claimed `getMessageHash()` feeds `BeaconCommitment` | `SlotData.java:101-115` copy method; `SlotDataCodec.java:81-126` `proposerReveal`, `:151-159` `slotOf`, `:237-304` canonicalizer, `:339` encode, `:385` decode; `BeaconCommitment.java:182-184` uses codec+copy, not `getMessageHash()` | R12 and §4.1 name every touchpoint: `SlotData.getMessageHash`, `SlotData.copyWithoutProposerSignature`, `SlotDataCodec.encodeCompact`/`decodeCompact`, `proposerReveal`, `slotOf`, `canonicalizeWithZeroProposerSignature`; explicitly correct the `BeaconCommitment` path to `toTransaction(copyWithoutProposerSignature())`, not `getMessageHash()`. v6 only; v5 removed. Tests added. |
| 6 | Coverage manifest class-level only; no per-table/per-service column and key manifest | DDL parsing found 47 tables (including additive `outputs.spendpendingtxhash`); wall-clock/surrogate columns found in `BlockEvaluation.java:55-57`, `SecuritySnapshotService.java:90`, `OrderPostgreSQLFullBlockStore.java:149-150,201,235,294`; 35 `pos_state` services with key/value patterns from call sites | Appendix A and `coverage-manifest.md` regenerated with all 47 tables' columns/types, leaf key, included value columns, excluded columns, and all 35 services' key patterns/value encodings. Class refinements recorded: `accountBalance`/matching analytics Derived-recompute, `actionadmission` Node-local, `payoutscan` Derived-recompute. §16.1 row for Gap 2 updated by this artifact. |
| 7 | Appendix B B3 crash-order statement inverted | `DatabaseFullBlockStore.java:1696-1703` deletes `outputs` first, `:1707-1714` deletes `spend_index` second; a crash between them leaves an orphan `spend_index` row | Appendix B B3 and `cleanup-inventory.md` require one PostgreSQL transaction (`autoCommit=false`, both deletes, commit); if a split retry is unavoidable, floor must not advance and retry completes both with the same predicate; crash after outputs delete leaves an orphan `spend_index` row (retry removes it), never a spent output missing its index. |
| 8 | `C > A` anchor verification chain remained prose | Existing code only derives validator sets for a specific ancestry (`CasperService.java:3190-3230`, `:3419-3460`); no header/rotation proof message exists | R3/§5.1/§13.1/§15 restrict Phase 3c to `C == A`; `C != A` (including `C > A`) is refused. §5.1 documents that a future `C > A` path requires a separately versioned `AnchorChain` message (ordered boundary headers, validator-set rotation proofs, finality certificates) with an exact algorithm and negative tests, and is not assumed by Phase 3c. |
| Minor | §5.1 step 5 said "reject peer ranges above the retained floor" | Correct direction is ranges below the floor | §5.1 step 5 now says reject peer ranges **below** the retained floor. |

## Checks run

- `grep -n` on the plan for stale phrases: no "above the retained floor",
  no "QC signs `snapshotBodyHash`", no "snapshotId ... canonical(QC)".
- Appendix A / `coverage-manifest.md` completeness: 47/47 tables, 35/35
  services, no duplicate table or service rows; every DDL column appears
  exactly once as included/excluded/not-in-root for its table.
- Manifest conformance: key columns are present in each table's DDL; excluded
  columns are disjoint from key and included columns; `pos_state` includes
  only Include services in the root.
- Cleanup matrix: B3 wording matches `DatabaseFullBlockStore.java:1696-1714`.
- Code citations for signing, codec, selector, DDL and cleanup re-checked in
  the working tree; see `README.md`.

## Fourth review pass (2026-12-28)

Review target: `plan/consensus-state-snapshot-history-compaction.md` at plan
revision commit `8ee328db3` plus the third-pass working-tree edits; code facts
were re-checked in the same working tree. All ten findings are dispositioned
in the plan §16.5 and covered by §16.3 tests.

| # | Finding | Code evidence checked | Plan resolution |
|---|---|---|---|
| 1 | `evm_receipt.inserttime` is wall-clock in the signed root leaf | `ContractStoreBase.java:311` writes `Utils.currentTimeSeconds()`; `Utils.java:526-532`; DDL `ContractStoreBase.java:626-631`. Other included `inserttime`: `matching` gets block time (`OrderMatchingConfirmation.java:66`, `ServiceBaseOrder.java:228-238`, `DatabaseFullBlockStore.java:1958`); `contractresult` gets block time (`ContractEngine.java:130-134,213-215`, `ContractStoreBase.java:291`); `orderresult` gets `record.getTime()` (`OrderPostgreSQLFullBlockStore.java:745`) with no in-tree main producer proving block time | Appendix A removes `inserttime` from `evm_receipt` (excluded) and also excludes `orderresult.inserttime`; `matching`/`contractresult` block-time inserttimes retained; §4.0/§8/§16.3 tests |
| 2 | Selector `checkpointSlot` unavailable after pruning or snapshot import | `SlotDataCodec.slotOf` returns -1 without a body (`SlotDataCodec.java:135-159`); `pruneBlockBytes` blanks BEACON bodies (`DatabaseFullBlockStore.java:1663-1671`); `blocks` DDL has no slot (`PostgreSQLFullBlockStore.java:40-57`); `BranchFacts.BeaconFact` has no slot (`BranchFacts.java:71-73`) | R4/§4.1 add retained `blocks.slot` (additive header column populated at admission from signed SlotData) and snapshot floor metadata; selector uses retained slot or defers on missing state; never commits -1; pruned-body and missing-slot tests |
| 3 | `prevCheckpoint` is not deterministic from C | Finality stalls repeat C; historical snapshot bodies are pruned; R13 previously made it a hashed body field | Removed `prevCheckpoint` from the signed FSS body and field table; R13/§4/§4.1 state lineage is out of scope for `C == A` and belongs to a future `AnchorChain`; golden/id tests |
| 4 | State-at-C conflicts with cleanup and include window | `prunedHistoryUTXO` deletes `spend_index` below bound (`DatabaseFullBlockStore.java:1694-1720`); `SlotService.prunePosState` deletes Include rows by wall-clock/chain floors (`SlotService.java:2287-2324`) and `pruneAttestationKeys` uses `getCurrentSlot()` (`:2340`) | Added R15 deterministic C-derived root windows (`W_confirmed=4688`, `W_epoch=15`, `W_slot=120` at 8 slots); Appendix A.4 lists every windowed Include table/service and cleanup predicate; root filters lagging cleanup rows; cleanup is a function of finalized C; fresh snapshot carries only filtered rows; tests across cleanup stages |
| 5 | Trust anchor validity not verifiable; equality omits slot/versions; no validator-set-root recompute | `TrustAnchor` had no finality certificate or slot/version fields; `R3` compared only four fields; §4.1 defines canonical validator-set entries | R3/§5.1 state the anchor is operator-trusted as finalized, add `schemaVersion`/`ruleVersion`, compare all identity fields incl. `checkpointSlot`, recompute `validatorSetRoot` from the pinned sorted validator set (reject unsorted/duplicate/oversized), and require tests |
| 6 | `cleanUpDo` correction wrongly denied the confirmed-tip reference and called block time wall time | `cleanUp` passes `getMaxConfirmedReward` (`BlockStoreService.java:4462-4464`), also called `confirmedTip` (`:2523`); `cleanUpDo` uses `rewardblock.getTimeSeconds()` (`:4471`) and `rewardblock.getLastMiningRewardBlock() - 500` (`:4474-4476`) | §3.2/§12/Appendix B B1/B2/cleanup inventory restore accurate confirmed-tip wording: both bounds are confirmed-tip-relative, `prunedClosedOrders` uses the confirmed tip block's time (not wall-clock), and both must be rebound to finalized C per R15 |
| 7 | Snapshot-synced node cannot rebuild `ancckpt`; walk does not terminate | `AncestryFold.walkFacts` terminates only at an `ancckpt` fold or genesis (`AncestryFold.java:443-449,552-562`); `finalityOnAncestry` uses the same fold shortcut (`CasperService.java:3270-3288`); `AncestryCheckpointIndex` writes are best-effort and debug-swallowed (`:253-256`) | R6/§4.4/§5.2/§5.1 step 4 require snapshot import to seed a deterministic `ancckpt` fold/floor terminator at C derived from imported signed lookback state; readers accept the verified floor; tests require termination with no pre-C bodies/brfact; `ancckpt` stays Derived |
| 8 | Cleanup inventory omits `pruneJustificationStatesBelow` and `pruneLeakKeys` | `CasperService.pruneJustificationStatesBelow` (`CasperService.java:5639-5665`, called `:5404`); `SlotService.pruneLeakKeys` (`SlotService.java:2436-2450`, skips `delta_*`, retains pending basis) | Appendix B adds B14/B15 (and B7a for attestation prune) with bounds, explicit exceptions and transaction notes; cleanup-inventory.md mirrors them |
| 9 | `plan/consensus-era-rebase.md` still promises `A -> C` verification | Entry criterion 1 at line 23 of `plan/consensus-era-rebase.md` | Updated to parent R3/§5.1: operator-trusted anchor, `C == A` only, `C != A` (both `<` and `>`) refused, future `C > A` needs its own approved `AnchorChain` protocol; no `A -> C` chain promised |
| 10 | Snapshot QC bitmap/signature canonical ordering unspecified | `SnapshotQC` field definitions in §4.1 had bitmap/signature list without bit numbering or mapping | R14/§4.1 define validator index order (raw pubkey sort), LSB-first bit `i` in byte `i/8` (`(bitmap[i/8] >> (i%8)) & 1`), zero padding bits, signatures ascending by validator index with k-th signature to k-th set bit, and byte-identical re-encoding; negative tests |

## Fifth review pass (2026-12-28)

Review target: `plan/consensus-state-snapshot-history-compaction.md` at the
fifth-pass working tree on top of `4e6e3dad5`. Code facts re-checked in the
same tree. All four findings are addressed in the plan §16.6.

| # | Finding | Code evidence checked | Plan resolution |
|---|---|---|---|
| 1 | Casper-state pruning contradicted R15/A.4 and omitted active cleanup paths; block-keyed leak rows incomplete | `CasperService.pruneEpochVotes` (`CasperService.java:2279-2287`, floor `finalizedEpoch - 1`, called `:7652`); `pruneStaleEpochVotes` (`:2297-2309`, floor `currentEpoch - INACTIVITY_WINDOW_EPOCHS - 1`, `INACTIVITY_WINDOW_EPOCHS = 8` at `:2908`, called `:7441`); both call `pruneEquivocationState` (`:2611-2634`, deletes `eq_`/`ceq_` rows via `deletePosStateByServiceKeyRange`). `SlotService.pruneLeakKeys` (`SlotService.java:2436-2478`) parses `owner_` by its value epoch and never deletes `leakburn_` rows | R7/R15/Appendix A.4: persisted `eq_`/`ceq_` delete floor is exactly `E_chain(C) - W_epoch`, independent of caller; in-memory maps separated (B8/B8a/B8b/B8c). B7 uses `E_chain(C) - W_epoch` and `C.cl - W_confirmed`, not `E_chain(C)`. B15 splits epoch keys (`E_chain(C) - W_epoch`) from block-keyed `owner_`/`leakburn_` (key block header chainlength boundary `C.cl - W_confirmed`) and adds the missing `leakburn_` deletion. Tests added §16.3 |
| 2 | Selector still called body-parsing `isEpochStartBeacon` and returned non-boundary instead of deferring | `SlotService.isEpochStartBeacon` (`SlotService.java:679-696`) decodes `SlotDataCodec.decode` and catches every exception as `false`; `SlotDataCodec.decodeCompact` throws `PubkeyLookupException` on missing `ValidatorPubkeyIndex` (`SlotDataCodec.java:429-438`); blanked body yields no SlotData -> false | R4/§4.1 selector uses retained `blocks.slot` (or already-validated `SlotData.getSlot()`) with `slot % slotsPerEpoch == 0` and explicitly forbids `isEpochStartBeacon`; missing slot/body/pubkey state is `TransientCheckException` (defer). Added pruned-body and missing-pubkey-index tests (§16.3) |
| 3 | `validatorSetRoot` required recomputation without a canonical encoding; Appendix A had no validator-module leaf | `BridgeValidatorSetCommitment` uses `DOMAIN = "bigtai/validator-set/v1"` and encodes flat `{pubkey, weight}` only (`BridgeValidatorSetCommitment.java:23-24,97-120`), with no `activationIndex` and no SMT namespace | Added R16 and Appendix A.5 exact SMT leaf encoding (namespace `validator`, `keyBytes = pubkey` 2592 bytes, `valueBytes = u32(len(wb)) \|\| wb \|\| u64(activationIndex)`, `wb = weight.toByteArray()`, empty root `SHA256("BIGT-SMT-EMPTY-V1")`), golden vector (`weight=1000`, `activationIndex=7`), explicit rejection of `BridgeValidatorSetCommitment` substitution, and negative tests |
| 4 | `brfact` full-state Include contradicted the no-pre-floor-`brfact` terminator requirement; cumulative `Fold` terminator unspecified | Appendix A.4 previously classified `brfact` full-state while R6/§5.2/§16.3 required no pre-floor `brfact`; `AncestryCheckpointIndex.Fold` carries cumulative `beacons`, `confirmed`, `confirmingBeacons`, `events` (`AncestryCheckpointIndex.java:68-72`); `AncestryFold.walkFacts`/`finalityOnAncestry` load `fold_` (`AncestryFold.java:443-449,552-562`; `CasperService.java:3270-3288`) | Reclassified `brfact` as windowed Include (key block header chainlength >= `C.cl - W_confirmed`; pre-window rows not imported; B16 cleanup). Defined distinct `floor_<C>` `V\|2` terminator record (R17, §5.2; `loadFloor`, not `Fold`), exact line format, reader path in `walkFacts`/`AncestryFold.walk`/`finalityOnAncestry`, below-window `positionBound` pruned/deferred result, and `floor_<C>` seed/clear row B17. Tests updated (§16.3) |

Checks run for the fifth pass:

- Normative rules R1-R17 each appear exactly once; R16 (validator leaf) and
  R17 (floor terminator) added.
- `isEpochStartBeacon` is named only to forbid using it in the selector;
  selector pseudocode uses retained `blocks.slot`.
- `brfact` has one class (`Include (windowed R15)`) and one window/cleanup row
  in Appendix A.4 and B16; cumulative `Fold` is not used as the floor record.
- Appendix B now lists `pruneEpochVotes`, `pruneStaleEpochVotes`,
  `pruneEquivocationState`, `pruneCheckpointsBelow`, `pruneLeakKeys`
  block-keyed rows, `brfact` cleanup, and `floor_<C>` seed/clear.
- `cleanup-inventory.md` regenerated from Appendix B; `coverage-manifest.md`
  updated for the `ancckpt`/`brfact` rows and A.4 windows.

## Sixth review pass (2026-12-28)

Review target: `plan/consensus-state-snapshot-history-compaction.md` at the
sixth-pass working tree on top of `4e6e3dad5`. Code facts re-checked in the
same tree. All three findings are addressed in the plan §16.7, with the
coverage manifest, cleanup inventory and acceptance checks updated.

| # | Finding | Code evidence checked | Plan resolution |
|---|---|---|---|
| 1 | `casper` node-local vote caches (`vote_`/`src_`/`tgt_`/`beacon_`/`evotes_`, plus `eq_`/`ckpt_`/`ceq_`/`jstate_`) were full-state Include, so roots differ across finality/gossip/restart stages | `CasperService.java:752,1993-2002,2252-2272,238-254,2315-2331,2407-2445,2481-2520,5580-5595,7696`; deterministic finality/justification/equivocation facts live in canonical `lookback` entries (plan A.3) | Reclassified the entire `casper` service as **Node-local** and removed it from the root and A.4 window. `vote_`/`src_`/`tgt_`/`beacon_` are first-seen gossip; `evotes_` is persisted from node-local maps with local finality floor; `eq_` is gossip evidence; `ckpt_`/`ceq_`/`jstate_` are best-effort derived caches. Import resets the cache and rebuilds `ckpt_`/`ceq_`/`jstate_` from canonical `lookback` entries. Two-node/different-finality/gossip root equality test added (§16.3). `coverage-manifest.md` and `cleanup-inventory.md` B8/B8a/B8b/B8c/B14 updated. |
| 2 | `attestation`, `pos` `slotsight_`, and `duty` (`proposed_slot`/`attested`/`attestation_guard_*`) were Include though node/validator-local; a snapshot from validator A cannot carry validator B's guard | `CasperService.java:2691-2722` persists gossip attestations; `SlotService.java:2339-2355` prunes by wall-clock slot; `StakeService.java:4935-4971` writes proposal sightings; `ValidatorDutyService.java:215-227,293-297,604-686,1217-1232` maintains per-validator guards; `GhostService.java:258-303` writes gossip LMD votes; `SocialGroupStore.java:38-44,86-190` is an optimistic admission cache; `BaseDispatcherController.java:777,791`/`SubtanglePermissionService.java:25-40` read HTTP-managed permissions | `attestation` reclassified Node-local (gossip receive cache, reset on import, no snapshot carry, B7a). `pos` split: `slotsight_`/`usedslot_` Node-local, chain-derived `issuedlock_`/`issuedlockinfo_`/`bridgeburn_` Include full-state under R18; A.4 window row removed. `duty` Node-local validator guard reset on import, rebuilt from committed history or per-validator out-of-band import, fail closed (B18). `attestation_votes`, `social_groups`/`social_group_members`, `subtangle_permission` also Node-local (B19). §16.3 tests added. |
| 3 | Full-state Include tables lacked a confirmed-ancestry/upper-bound filter and included mutable local columns (`blocks.confirmed`, `blocks.solid`, `outputs.confirmed`); unconfirmed/orphan/tip-ahead rows changed the root | `PostgreSQLFullBlockStore.java:40-57` (`blocks.confirmed`/`solid`), `:60-84` (`outputs.confirmed`), `:95` (`txreward.confirmed`), `:104` (`orders.confirmed`), `:140` (`ordercancel.confirmed`), `:197` (`tokens.confirmed`), `:441` (`anchor.confirmed`); `ContractStoreBase.java:583,601,611` (`contract*.confirmed`); `OrderPostgreSQLFullBlockStore.java:56` (`orderresult.confirmed`); `matching` has no owner link (`PostgreSQLFullBlockStore.java:149`) | Added R18 and Appendix A.6: every Include table has an explicit owner/position predicate on `ancestry(C)` at `<= C.cl`, canonical `spent`/`spenderblockhash`/`claimed`/`burn`/lifecycle values, mutable flags excluded from leaves, and unconfirmed/orphan/side-branch/above-`C.cl` rows excluded. Planned additive `matching.blockhash`/`chainlength` (alongside `blocks.slot`) gives `matching` an R18 position. R15 window applies after R18. §16.3 adds the unconfirmed/side-branch/mutable-flag matrix and two-store parity. Appendix A.2/A.6, `coverage-manifest.md`, and the A.4 window notes updated. |

Checks run for the sixth pass:

- Normative rules R1-R18 each appear once; R18 (state-at-C predicate) added.
- Appendix A.6 has one predicate row per Include table (27 tables) and defines
  `ancestry(C)`; every R15 windowed row is evaluated after R18.
- Node-local services `casper`, `attestation`, `duty` and the `pos`
  `slotsight_`/`usedslot_` prefixes appear in no root window; `pos` bridge
  prefixes remain Include under R18.
- Class counts: tables 4 Derived + 27 Include + 16 Node-local = 47; services
  4 Derived + 25 Include + 5 Node-local + 1 Mixed (`pos`) = 35.
- Mutable flags (`blocks.confirmed`/`solid`, `outputs.confirmed`,
  `txreward.confirmed`, table `confirmed` columns) are excluded in A.2 and
  absent from included columns; `spent`/`spenderblockhash`/`claimed` are
  canonical at `C`.
- `cleanup-inventory.md` B7/B7a/B8/B8a/B8b/B8c/B14 are node-local exceptions;
  B18/B19 added for duty guard and `attestation_votes`; B7/B15 still bound
  Include rows by R18+R15.

## Seventh review pass (2026-12-28)

Review target: `plan/consensus-state-snapshot-history-compaction.md` at the
seventh-pass working tree on top of `4e6e3dad5`. Code facts re-checked in the
same tree. All five findings are addressed in the plan §16.8, with the
coverage manifest, cleanup inventory and acceptance checks updated. The
sixth-pass statement that "no stale Include classifications remain" was
incorrect for the rows below and is corrected here and in §16.8.

| # | Finding | Code evidence checked | Plan resolution |
|---|---|---|---|
| 1 | Include still contained node-local/derived `pos_state` rows whose presence depends on local events (`slash`, `valkey`, `randao` `withheld_*`, `stake_bonds` `seeded_at_epoch`, `leak` `pending_*`) | `SlashingService.java:47-48` (`PRUNE_LOOKBACK_EPOCHS=20`, `MAX_VOTE_HISTORY=4096`), `:259-290` (persist/voteKey/delete), `:315-358` (recordVote prune/trim), `:952-1047` (gossip checks call recordVote); `ValidatorPubkeyStore.java:36-60` (lazy fallback `remember` on lookup); `StakeService.java:695-715` (rememberStakeKey on any stored STAKE block, including competing branch); `RandaoService.java:100-101,532-534,626-639` (withheld diagnostic writes, never read by consensus, failures swallowed at debug); `StakeService.java:2141-2142,2157-2193` (`seeded_at_epoch` value `"1"`, local STAKE-block scan); `CasperService.java:3785-3882,3995,6935` (`pending_<epoch>` local deferral marker writes/deletes) | `slash` → **Node-local** (gossip vote history; no on-ancestry owner; pruned by local chain epoch/capped); `valkey` → **Derived-recompute** from on-ancestry `stake_deposits`; `randao` → **Mixed** (`fseed`/`fsep` Include canonical singletons; `withheld_*` Derived-recompute from included boundary attestations); `stake_bonds` service → **Node-local** (`seeded_at_epoch`=`1` local scan marker); `leak` → **Mixed** (`pending_*` Node-local; remaining keys Include windowed R15). R6/R7/R18, §4.3, Appendix A.3/A.4/A.7, Appendix B B20/B21, §16.3 updated |
| 2 | R18/A.6 predicate cannot be evaluated for Include `pos_state` keys with no block/beacon/epoch (`valkey`, `stake_bonds` marker, `randao` `fseed`/`fsep`, `fee`, `withdraw/cursor`) | `RandaoService.java:143-150,168-180` (`fseed`/`fsep` persisted finality values); `BlockSaveService.java:500-505` (fee row written only when surplus > 0); `StakeService.java:106,8793-8806` (`withdraw` `cursor` read-only legacy, no main writer/caller); `ValidatorPubkeyStore.java:36-60`; `StakeService.java:2141-2192` | Added Appendix A.7: every Include service/prefix has an explicit canonical position/membership source; `fee`, `randao` `fseed`/`fsep` are canonical singletons computed from `ancestry(C)` and always materialized (`fee` zero=`{0x00}`, `fseed` 32 zero bytes, `fsep` `0` when none), local values ignored; `withdraw/cursor` Node-local legacy; `valkey`/`stake_bonds` service removed from Include; A.6 `pos_state` row points to A.7; §16.3 membership tests added |
| 3 | `consensusinvalid` misclassified as Include although invalid blocks are never on confirmed ancestry; `reject` counterpart is Node-local; would accumulate forever | `BlockStoreService.java:1185-1198` (`reject`/`consensusinvalid` service constants, rejectionKey), `:1206-1268` (`consensusInvalidKey`/value, `markConsensusInvalid`), `:1297` (read), `:1341-1376` (`reject` marks/reads) | Reclassified `consensusinvalid` **Node-local**, matching `reject`; documented both key forms; excluded from root/import; deterministic revalidation remains authority; Appendix B B22 adds local retention/clear exception for both caches; §16.3 tests added |
| 4 | Appendix B cleanup inventory omitted Include `pos_state` delete paths (`SlashingService` `slash` deletes, `CasperService` `leak/pending_*` deletes) and contradicted the no-delete rule | `SlashingService.java:259-290,315-358` (persistAttestation/deleteAttestation/recordVote prune); `CasperService.java:3788,3862-3868,3882,3995,6935` (`pending_<epoch>` writes/deletes) | Added B20 (`SlashingService` local chain-epoch prune, Node-local exception since `slash` is no longer Include), B21 (`CasperService` `pending_<epoch>` writes/deletes, Node-local deferral marker), B22 (`reject`/`consensusinvalid` caches); B15 updated so `pending_*` is Node-local while Include `leak` rows keep R18/R15 bounds; R7 now names `SlashingService` and B20-B22; `cleanup-inventory.md` mirrored |
| 5 | Sixth-pass claim "no stale Include classifications remain" unsupported | Sixth-pass report and Appendix A.3 before this pass | Recorded correction in §16.7 note/§16.8 and this artifact; regenerated class counts (services: Derived 5, Include 18, Node-local 8, Mixed 4; tables 47 unchanged); plan/manifest/cleanup/acceptance all agree |

Checks run for the seventh pass:

- Plan/coverage-manifest service rows agree class-for-class: `valkey`
  Derived-recompute; `slash`, `consensusinvalid`, `stake_bonds` service and
  `withdraw/cursor` Node-local; `randao` and `leak` Mixed; the other 18
  services Include.
- `slash`, `valkey`, `stake_bonds` service, `consensusinvalid`,
  `leak/pending_` and `withdraw/cursor` appear in no Include list, no A.4
  window row, and no root-carry sentence.
- Appendix A.7 has a canonical membership/position row for all 18 Include
  services plus the Include prefixes of the three Mixed services (`randao`
  `fseed`/`fsep`, `leak` non-`pending_`, `withdraw` non-`cursor`, `pos` bridge
  prefixes are listed as a row).
- Appendix B has B20/B21/B22 and `cleanup-inventory.md` mirrors them; B15
  marks `pending_*` Node-local.
- §16.8 dispositions all five seventh-pass findings with artifacts.

## Eighth review pass (2026-12-28)

Review target: `plan/consensus-state-snapshot-history-compaction.md` at the
eighth-pass working tree on top of `c2fb1a7ae`. Code facts re-checked in the
same tree. Both findings are addressed in the plan §16.9, with the coverage
manifest, cleanup inventory and acceptance checks updated.

| # | Finding | Code evidence checked | Plan resolution |
|---|---|---|---|
| 1 | Include `posslash`/`posexit` branch-keyed rows (`<pubkeyHex>:<confirmingBeaconHash>`) were missing from A.3, A.7 and the manifest; under R6/A.6 an unknown key fails closed | `StakeService.java:4023-4038` (`recordBranchPosition` writes `Utils.HEX.encode(pubkey) + ":" + confirmingBeaconHash.toString()` with `ledgerValue(position, generation)` = `<position>:<generation>`, `:4041-4044`); callers `:3034` (`recordSlashConfirmedAt`) and `:3066` (`recordExitConfirmedAt`); `slashChainlengthOnAncestry` `:4206-4240` and `ledgerHasPositionOnAncestry` `:4261-4292` read prefix `Utils.HEX.encode(pubkey) + ":"` and prefer branch rows over the legacy `<pubkeyHex>` row (`:4236-4238`, `:4290-4292`); `generationMatches` `:4068-4074`; `parsePosition` `:2122-2137` | A.3 `posslash`/`posexit` rows now list both key forms: legacy `<pubkeyHex>` and branch `<pubkeyHex>:<confirmingBeaconHash>`, with value `<position>:<generation>`; A.7 requires for the branch form the confirming beacon on `ancestry(C)` at `<= C.cl`, the value `<position>` matching the confirmed slash/exit block on that ancestry, and `<generation>` equal to the on-ancestry branch-derived generation (sibling-branch/other-generation rows excluded), and makes the legacy row a member only when no on-ancestry branch row exists; `coverage-manifest.md` rows and root-window note updated; §16.3 adds a branch-key membership test |
| 2 | Appendix B omitted the unwind delete path `StakeService.clearBranchLedgersForBeacon` (`StakeService.java:4077-4099`) for those branch rows, while A.4 says full-state Include rows have no cleanup path | `StakeService.java:4077-4100` (`clearBranchLedgersForBeacon` enumerates `posslash`/`posexit` keys and deletes keys ending in `":" + beaconHash`), called from `PosTransitionService.java:343-349` during unconfirm (`clearStakeConfirmationsForBeacon`, `clearBranchLedgersForBeacon`, `clearBranchEffectFactsForBeacon`) | Appendix B B10 now lists `StakeService.java:4077-4100` and names `clearBranchLedgersForBeacon` (and `clearBranchEffectFactsForBeacon` `:4108-4175`); A.4 full-state paragraph names the suffix delete as the explicit branch-rollback exception that must refuse at or below finalized `C`; `cleanup-inventory.md` B10 mirrored; §16.3 test asserts the delete never changes the root at `C` |

Checks run for the eighth pass:

- `posslash`/`posexit` appear in A.3, A.7 and `coverage-manifest.md` with both
  `<pubkeyHex>` and `<pubkeyHex>:<confirmingBeaconHash>` key forms.
- `clearBranchLedgersForBeacon` and `StakeService.java:4077-4100` appear in
  Appendix B B10 and `cleanup-inventory.md` B10.
- §16.3 contains the branch-key `posslash`/`posexit` membership test and the
  `clearBranchLedgersForBeacon` root-invariance assertion.
- §16.9 dispositions both eighth-pass findings with artifacts.

## Ninth review pass (2026-12-28)

Review target: `plan/consensus-state-snapshot-history-compaction.md` at the
ninth-pass working tree on top of `f18e109a7`. Code facts re-checked in the
same tree. Both findings are addressed in plan §16.10, with the coverage
manifest, cleanup inventory and acceptance checks updated.

| # | Finding | Code evidence checked | Plan resolution |
|---|---|---|---|
| 1 | A.4's exception sentence named only `clearBranchLedgersForBeacon` as the branch-rollback exception on full-state Include rows, contradicting B10/R7 | `StakeService.clearBranchEffectFactsForBeacon` (`StakeService.java:4108-4175`) deletes `refout`, `bridge_confirm`, `withdraw`, `slashout`, `slashprogress`, `posslash_ev` (plus `brfact`/`ancckpt`); `clearStakeConfirmationsForBeacon` (`:1692-1719`) deletes `stakeconf`/`stakeact` branch rows; all three called at `PosTransitionService.java:343-349` | A.4 now names all three B10 branch-rollback unwind paths as the explicit non-time-based exceptions and requires all to refuse to unwind at or below finalized `C`; removed the exclusivity wording; B10 and `cleanup-inventory.md` B10 add `StakeService.java:1692-1719` and `PosTransitionService.java:343-349`; §16.3 covers all three; §16.9 row 2 updated |
| 2 | A.7 attributed the legacy-row rule to `slashChainlengthOnAncestry`/`ledgerHasPositionOnAncestry`, which set `sawBranchRecord = true` for any key under prefix `<pubkeyHex>:` before generation/ancestry checks | `StakeService.java:4206-4240` (`sawBranchRecord` set `:4217`, early return `:4236-4238`); `:4261-4292` (set `:4271`, legacy only when `!sawBranchRecord` `:4290-4292`); `blockOnAncestry` only checked after generation (`:4232`,`:4286`) | A.7 keeps the deterministic at-C rule (legacy member only when no **on-ancestry** branch row) and replaces the "matching" citation with the current-code `sawBranchRecord` behavior plus the explicit requirement to canonicalize it to the on-ancestry criterion; A.3 distinguishes current local behavior from the A.7 criterion; manifest updated; §16.3 adds the sibling-branch-row/legacy-only case and asserts the canonicalized result |

Checks run for the ninth pass:

- A.4 contains no single-exception or exclusivity wording
  and names `clearBranchLedgersForBeacon`, `clearStakeConfirmationsForBeacon`
  and `clearBranchEffectFactsForBeacon`, all refused at or below finalized `C`.
- B10 and `cleanup-inventory.md` B10 list all three methods with
  `StakeService.java:1692-1719,4077-4100,4108-4175` and
  `PosTransitionService.java:343-349`.
- A.7 `posslash`/`posexit` rows no longer claim current code matches the
  on-ancestry legacy rule; they state the `sawBranchRecord` behavior and the
  canonicalization requirement.
- §16.3 includes the sibling-branch-row/legacy-only case and all three unwind
  paths.
- §16.9 rows 1-2 and §16.10 dispositions are consistent with A.4/A.7/B10.
- Plan/manifest table and service counts remain 47/47 and 35/35.

## Tenth review pass (2026-12-28)

Review target: `plan/consensus-state-snapshot-history-compaction.md` at the
tenth-pass working tree on top of `f18e109a7`. Code facts re-checked in the
same tree. All twelve findings C1-C12 are dispositioned in plan §16.11, with
Appendix A.8-A.13, Appendix B B17/B18/B23/B24, `coverage-manifest.md`,
`cleanup-inventory.md` and `acceptance-checks.md` updated.

| # | Finding | Code evidence checked | Plan resolution |
|---|---|---|---|
| C1 | Rooted state was unbounded because `blocks`/`txreward` were full-state; header root/snapshot O(chain length); full-state growth of `userdata`/`evm_receipt`/`security_snapshot`/`anchor`/`stake_bond_burns` | `blocks`/`txreward` DDL in `PostgreSQLFullBlockStore.java:40-57,95`; `pruneBlockBytes` only blanks TRANSFER/BEACON bodies (`DatabaseFullBlockStore.java:1663-1675`); `evm_receipt.inserttime` wall clock (`ContractStoreBase.java:311`); `security_snapshot.createdtime` wall clock (`SecuritySnapshotService.java:90`); anchors/vault DDL `PostgreSQLFullBlockStore.java:441-465`; no header/txreward window prune exists | R20/A.4 make `blocks` headers and `txreward` windowed Include (`chainlength >= C.cl - W_confirmed`), with pre-window history committed by one canonical `lookback:hdrchain` / `hdrchain_anchor` leaf (R23/A.9); `userdata`/`evm_receipt`/`security_snapshot`/`anchor`/`stake_bond_burns` are explicitly permanently-carried full-state with Phase 0.5 baseline bytes/rows and explicit 25% target re-ratification; Appendix B B23 defines header/txreward cleanup; manifest/acceptance updated |
| C2 | R18 `ancestry(C)` undefined below the snapshot floor; pre-floor tokens/UTXOs/stake rows are full-state Include but walks stop at `floor_<C0>`/`MAX_ANCESTRY_WALK` | `AncestryFold.walkFacts`/`finalityOnAncestry` terminate only at `fold_`/genesis (`AncestryFold.java:443-449,552-562`; `CasperService.java:3270-3288`); `checkpoint` index is Derived/best-effort; `prunedHistoryUTXO` deletes spent outputs below the window (`DatabaseFullBlockStore.java:1694-1720`) | R21 adds floor-membership semantics: owner > `F.cl` uses bounded R18 walk; owner <= `F.cl`/below header window is floor-member iff present in verified floor baseline and canonical transitions in `(F.cl, C.cl]` apply; missing floor/membership proof defers; floor must be within `C.cl - W_confirmed` or node defers/advances; floor membership index + `floor_<F>` replace ancestry proof below `F`; below-floor token/UTXO/stake/sibling tests added |
| C3 | Leaf keys lacked table identity and the table/service→namespace/module map was missing; same-width keys can collide | DDL key columns: `blocks.hash`, `txreward.blockhash`, `tokens.blockhash`, `anchor.blockHash`, `contractevent.blockhash` all hash-width; no namespace/domain column existed in A.2/A.3 | R19 defines domain-separated `keyMaterial = u16(len(domainTag)) \|\| domainTag \|\| keyBytes` and table/service/module/lookback/manifest domain tags; A.8 assigns exactly one namespace/module/domain for all 47 tables + 36 services + 7 synthetic entries (90 total); A.2/A.3 carry Namespace columns; same-width collision, unknown/unclassified and duplicate-entry tests added; `stateCoverageDigest` commits the map |
| C4 | `stateCoverageDigest` canonical encoding and `schemaVersion` composition/version source undefined | PostgreSQL `settings` version chain reaches `"08"` (`PostgreSQLFullBlockStore.java:626`); no compiled coverage manifest bytes/golden vector existed | R22/A.13 define canonical `coverageManifestBytes` (sorted entries with class/namespace/module/domain/window/key/value/at-C/predicate/column/prefix lists plus schema/version map), `stateCoverageDigest = SHA256("BIGT-COVERAGE-V1" \|\| coverageManifestBytes)`, `schemaVersion = (1 << 16) \| MODULE_SCHEMA_SET_VERSION` (baseline `0x00010001`), `coreSchemaVersion=1` mapped to `settings.version=="08"` plus additive probes, per-module compiled versions, and golden fixture (291 bytes; digest `017dda3eedfc6c225714af9fa96d61a738ef56f40cfe0c74daa88891ab7c118a`); tests added |
| C5 | Canonical `lookback` module entries had no schema/class/at-C predicate | `CasperService` checkpoint/vote/justification caches (`CasperService.java:752,1993-2002,2252-2272,2481-2520,5580-5595`); no canonical lookback leaf table existed | R23/A.9 define `lookback:ckpt`, `lookback:just`, `lookback:eq`, `lookback:finality`, `lookback:hdrchain` with exact key/value bytes, namespace/module/domain tag, class Include, at-C derivation from `ancestry(C)`, R15 window, golden vectors and unknown-kind fail-closed; included in A.8/A.13 and §16.3 |
| C6 | Snapshot floor metadata record undefined (service/key/class/clear rule/read path/relationship to `floor_<C>`) | `floor_` is a Derived `ancckpt` key (`AncestryCheckpointIndex.java:39`); index writes are best-effort/debug-swallowed; no `snapfloor` service or authoritative floor record exists | R24/A.10 define planned Node-local `snapfloor` service (`floor`, `journal`), exact `SnapshotFloor`/`ImportJournal` encodings, authoritative selector/R21 read path, `floor_<C>` cross-check, no-cleanup/higher-floor-only replacement, missing/corrupt/mismatch defer and tests; B17/B24 updated |
| C7 | 1 MiB chunk cap contradicted 4,738,294-byte worst-case QC; manifest/QC transport caps ambiguous | QC worst-case budget in plan §4.1 is 4,738,294 bytes; P2P default max frame is 32 MiB (`P2PNodeConfig.java:34-35`; `P2PRelayService.java:79-80`) | R26/A.11 clarify 1 MiB (`CHUNK_MAX_BYTES`) is the leaf-chunk cap only; separate caps: QC 8 MiB, manifest pages 8 MiB, proof pages 8 MiB, body 1 MiB, request 4 KiB, rejection 1 KiB, all below the 32 MiB P2P default; QC worst case fits 8 MiB; Phase 3c target and tests updated |
| C8 | Snapshot transfer protocol/manifest transport/versioning/resume/capability bits under-specified | `P2PServices.java:9` last defined bit is `NODE_NETWORK_LIMITED = 1L << 10`; `P2PRelayService` captures `services`/`prunedBelow` at construction (`:169-170,178`); no snapshot P2P commands exist | R26/A.11 define versioned wire catalogue (`snapreq`/`snapoff`/`snapbod`/`snapmnf`/`snapchnk`/`snapprf`/`snapabs`/`snapqc`/`snaprej`), `NODE_SNAPSHOT = 1L << 11`, `(snapshotId,module,chunkIndex)` addressing, manifest pagination + SMT inclusion proofs, chunk/proof verification modes, resume/timeouts/rate limits, duplicate/conflicting/malformed rejection and capability-bit advertisement/re-advertise semantics; negative tests listed |
| C9 | "signs at most one snapshot-vote digest per checkpoint" had no durable guard or classification/restore rule | `ValidatorDutyService` guards only `proposed_slot`/`attested`/`attestation_guard_*`/`bridge_sidecar_*` (`ValidatorDutyService.java:215-295,562,604-686,1217-1232`); no snapshot-vote guard existed | R25/A.12 add Node-local `duty` key `snapshot_vote_<sha256(pubkey)>_<epoch>` with exact guard bytes, atomic check/write before signature, same-digest idempotence, conflict refusal/logging, unreadable fail-closed, restart survival, import reset and out-of-band acknowledgement rule; B18 lifecycle; tests added |
| C10 | `blocks.slot` non-BEACON/legacy values and legacy `posvalidators` at-C membership non-deterministic | `blocks` DDL has no `slot` (`PostgreSQLFullBlockStore.java:40-57`); `SlotDataCodec.slotOf` returns `-1` after body blanking (`SlotDataCodec.java:135-159`; `DatabaseFullBlockStore.java:1663-1671`); `SlotService.boundarySnapshotKey` appends `_chain` (`SlotService.java:982-984`), legacy key `:987-989`, `chainScopedSnapshot` true `:995-997`, writer `:1184`, readers `:1205,1284` | R27/A.12 fix canonical `blocks.slot` (signed slot for BEACON, exactly `-1` for non-BEACON, BEACON `-1`/legacy defer, migration default/backfill) and canonical `posvalidators` `_chain` membership (boundary on `ancestry(C)`, shared/legacy/sibling excluded, missing `_chain` defers); tests added |
| C11 | Cross-store snapshot "atomic swap" had no crash/journal protocol | Module stores may use separate PostgreSQL schemas/databases; no cross-store transaction exists; reset scripts drop DBs (`helper/prod/prod-order.sh`, `helper/prod/prod.sh`) | R24/A.10 add two-phase staging: per-store `SnapshotImportStore` staging, journal `PREPARED`, single `COMMITTED` commit point, per-store single-transaction idempotent swap + local applied marker, atomic `floor` + `ACTIVE`; reads/duty refuse outside `ACTIVE`; pre-`COMMITTED` crash discards staging (live untouched), post-`COMMITTED` crash rolls forward; crash-injection matrix/tests; B24 |
| C12 | Shared `bigt-ai-core` v6 codec/`snapshotRuleVersion` change vs L0 isolation and ORDER-first proving ground | `bigt-ai-core` is shared by `layer0-server`; `SlotDataCodec.VERSION=5` and parameter digest are common code; `helper/check-layer-deps.sh` is import-boundary only and does not gate codec versions | R12/§9.13/§13.1/§15 record the L0 release boundary: v6 codec/parameter change must not reach a running L0 chain without explicit L0 approval and fresh L0 genesis; ORDER proving ground uses a pinned pre-v6 L0 image/core artifact or coordinated L0 fresh-genesis cut; no mixed v5/v6 L0 mesh; release manifest pins L0 image digest/commit/parameter digest; §16.3 test evidence |

Checks run for the tenth pass:

- Appendix A.8 namespace/module/domain map: 47 tables + 36 services + 7
  synthetic entries = 90 unique entries, 0 duplicates; every entry has one
  non-empty namespace, module and domain tag.
- Appendix A.9-A.13 present and cross-referenced by R19-R27 and §16.3/§16.11;
  golden fixture is 291 bytes with `schemaVersion = 0x00010001` and digest
  `017dda3eedfc6c225714af9fa96d61a738ef56f40cfe0c74daa88891ab7c118a`.
- Coverage manifest: 47/47 tables, 36/36 services (35 baseline + `snapfloor`),
  90/90 A.8 entries, class counts tables 4 Derived + 27 Include + 16 Node-local,
  services 5 Derived + 18 Include + 9 Node-local + 4 Mixed.
- Cleanup inventory mirrors B17/B18 updates and adds B23/B24; plan remains
  design-only and unrelated helper/test working-tree changes are preserved.

## Eleventh review pass (2026-12-28)

Review target: `plan/consensus-state-snapshot-history-compaction.md` at plan
revision commit `0a551a7e0` plus the eleventh-pass working-tree edits. Code
facts re-checked in the same tree. All six findings are dispositioned in plan
§16.12 and covered by §16.3 tests.

| # | Finding | Code evidence checked | Plan resolution |
|---|---|---|---|
| 1 | A.8 window policies contradicted A.4/R15 (`outputs`, `orders`, `spend_index`, `posvalidators`, `slotmap` marked `full-state`) and A.13 commits A.8 labels into `stateCoverageDigest` | A.4 window table rows for `outputs`/`orders` (unspent always, spent `spender.cl >= C.cl - W_confirmed`), `spend_index` (`confirmedchainlength >= C.cl - W_confirmed`), `posvalidators`/`slotmap` (epoch/slot windows); A.13 maps A.8 labels to `windowPolicy` codes | A.8 now marks `outputs`/`orders` `partial-window` and `spend_index`/`posvalidators`/`slotmap` `R15-windowed`; A.13 defines code 5 `partial-window` and exact label map; A.8 adds the A.4-equivalence paragraph and mandatory consistency check (6) (no A.8 `full-state` row in the A.4 window table, unknown label/mismatch fails closed); `coverage-manifest.md` root-window note and §16.3 test added; golden fixture A/B digests unchanged/re-verified |
| 2 | Floor contract incomplete: R21 membership index undefined in `snapfloor`; `SnapshotFloor` required snapshot fields for `floorSource=0` local floors; `snapshotCommitment` cross-checked against `floor_<C>` `D\|` line that lacked it | `AncestryCheckpointIndex`/plan R17 `floor_<C>` format `H\|`/`D\|`; `snapfloor` had only `floor`/`journal`; Phase 3b local floor has no snapshot body | A.10 adds `snapfloor/membership` (`FloorMembership`: floor root/coverage/chainlength, sorted module roots `leafCount`/`nodeCount`/`keySetDigest`) and `snapfloor/mtree_<module>` (`FloorSmtImage`: sorted leaf/internal nodes verifying to module root); R21 gives the exact keyHash-membership proof; conditional `floorSource` field semantics (`0`: ZERO snapshotId/snapshotCommitment/chunkManifestRoot/chunkCount=0/local leafCount; `1`: non-zero/imported) fail closed; R17/§5.2 `D\|` line becomes `D\|<stateRoot>\|<snapshotId>\|<snapshotCommitment>\|<coverageDigest>` (both ZERO for local floors); B17/B24/§16.3 updated |
| 3 | A.11 had no client request frames/request-response discriminator, proof inputs (`snapprf` only siblings, `snapabs` only keyBytes), and no P2P message for R14 snapshot votes | `PQConstants.java:48` ML-DSA-87 signature = 4627 bytes; R14 snapshot vote digest; A.11 previously described server/page payloads without request forms | A.11 adds common `(u16 version, u8 frameKind, u32 requestId, 32 snapshotId)` header and exact REQUEST/RESPONSE payloads for all commands; `snapprf` leaves carry `keyMaterial` + `valueBytes` + siblings (keyHash/leafHash recompute), `snapabs` request/response carry full R19 `keyMaterial`; new `snapvote` frame (`signerPubkeyHash`, commitment, digest, epoch, checkpoint hash, 4627-byte signature, cap 8192 B) with validation/duplicate/conflict code 9/QC assembly in R14 order; R26 updated; negative tests added |
| 4 | A.10 staging storage (`(snapshotId, storeName)` staging, store-local `applied_snapshot_id` marker) had no table/columns/classification, and pre-`PREPARED` recovery had no recorded `snapshotId` to enumerate | Store rules (`AGENTS.md`) and R6 require every created table classified; existing stores are separate PostgreSQL schemas/databases; journal is absent before `PREPARED` | Added planned Node-local tables `snapshot_staging` (`snapshot_id`, `store_name`, `domain`, `row_ordinal`, `leaf_key`, `leaf_value`, `row_hash`, PK `(snapshot_id, store_name, domain, leaf_key)`) and `snapshot_apply_state` (`store_name` PK, `applied_snapshot_id`, `applied_checkpoint_hash`, `applied_checkpoint_chainlength`) with `row_hash`/`stagedHash` serialization; A.2/A.8 classification; pre-`PREPARED` recovery enumerates `SELECT DISTINCT snapshot_id FROM snapshot_staging` in every store, deletes all staging rows, validates markers against `snapfloor/floor` (mismatch fatal defer); crash matrix/§16.3/B24 updated; counts 47→49 tables, 90→92 A.8 entries |
| 5 | A.13 manifest not mechanically reproducible: `keyColumns` undefined for `ROW_HASH` tables/services; `table:pos_state` placeholder domain tag `pos_state:<service> (per-service)`; `MODULE_SCHEMA_SET_VERSION` from an undefined signed module-selection manifest | A.2 ROW_HASH tables `matching`/`multisignaddress`/`paymultisignaddress`/`userdata`; A.8 `table:pos_state` row; A.13 says "signed module-selection manifest" with no encoding/signer/persistence/version derivation | A.13 defines `keyColumns` rules (column-keyed table; ROW_HASH table = included columns with `keyBytes=ROW_HASH`; service = `["key"]` raw key string; container `table:pos_state` = `["key"]`; synthetic empty); A.8 `table:pos_state` uses concrete container domain tag `pos_state`, class container note and `mixed (A.4/A.7)` window policy; added exact `ModuleSelectionManifest` encoding, ML-DSA-87 authority signature with genesis-pinned `moduleSetAuthorityPubkey`, Node-local `settings/moduleSelection` persistence and `moduleSetVersion`/`MODULE_SCHEMA_SET_VERSION` derivation; golden fixture B (ROW_HASH `matching`, service `fee`, container `table:pos_state`) = 634 bytes, digest `352b4d572ae98ae7e91701ff74f6ee94a1c6c87d2ff6e69f43b0bb9e6b84f5a3`; fixture A 291 bytes unchanged |
| 6 | Review evidence failed the acceptance criterion: README did not name implementation commit `0a551a7e0`, lacked artifact SHA-256 hashes, and still described later passes as working-tree edits on `f328db3`/`f18e109a7` | `plan/verification/2026-12-27-plan-review/README.md` baselines and pass sections; `git log --oneline` shows `0a551a7e0` | README updated with the final implementation commit, exact verification commands and exit codes, artifact SHA-256 hashes, changed-file list and final eleventh-pass status; baseline wording clarified |

Checks run for the eleventh pass:

- A.8/A.4 window-policy consistency: `outputs`/`orders` = `partial-window`;
  `spend_index`/`posvalidators`/`slotmap`/`blocks`/`txreward`/`brfact` =
  `R15-windowed`; no A.8 `full-state` row appears in the A.4 window table;
  A.13 mapping includes code 5.
- Golden fixtures re-computed independently: fixture A 291 bytes,
  `017dda3eedfc6c225714af9fa96d61a738ef56f40cfe0c74daa88891ab7c118a`; fixture
  B 634 bytes,
  `352b4d572ae98ae7e91701ff74f6ee94a1c6c87d2ff6e69f43b0bb9e6b84f5a3`.
- Tables/services/entries: 49/49 tables (47 baseline + `snapshot_staging`,
  `snapshot_apply_state`), 36/36 services, 92/92 A.8 entries; class counts
  tables 4 Derived + 27 Include + 18 Node-local.
- Floor contract: `snapfloor` keys `floor`/`journal`/`membership`/`mtree_*`;
  `floorSource` conditional values; `D|` line includes
  `snapshotId`/`snapshotCommitment`; membership image/keyset verify to module
  root; pre-`PREPARED` orphan enumeration defined.
- A.11: request/response forms for every command, `snapvote` defined,
  `snapprf`/`snapabs` proof inputs defined, caps consistent with the 32 MiB
  P2P default and the leaf-chunk-only 1 MiB cap.
- Plan remains design-only; no production code changed; unrelated
  helper/test working-tree changes preserved.

## Twelfth review pass (2026-12-28)

Review target: `plan/consensus-state-snapshot-history-compaction.md` at plan
revision commit `4e77ef96b` plus the twelfth-pass working-tree edits. Code
facts were re-checked in the same tree. All nine findings (3 High, 6 Medium)
are dispositioned in plan §16.13 and covered by §16.3 tests. This section
supersedes the eleventh-pass fixture A/B byte counts/digests and the
`FloorSmtImage`/`nodeCount` description recorded in earlier historical
sections.

| # | Finding | Code evidence checked | Plan resolution |
|---|---|---|---|
| 1 (High) | A.13 fixture A was not derivable from Appendix A: fixture used `keyEncoding A.1`, `atCPredicate A.6/A.4`, `includedColumns ["chainlength","slot"]`, `excludedColumns ["confirmed","solid"]`, while A.8 has `A.1 + A.4`/`A.6/A.4/R27` and A.2 has seven included/five excluded `blocks` columns; README/acceptance claimed fixture A unchanged/verified | plan A.2 `blocks` row vs A.8 `table:blocks` row vs A.13 fixture A before this pass; canonical generator reproduced old 291-byte digest from the inconsistent fixture only | A.2 `blocks` excluded columns reordered to DDL order (`block`, `chainlengthlastupdate`, `confirmed`, `solid`, `inserttime`); fixture A uses exact A.8 labels (`A.1 + A.4`, `A.1`, `A.6/A.4/R27`, windowPolicy 1) and A.2 seven included/five excluded columns; regenerated fixture A = 432 bytes, digest `2f78330d6073700e0f0040f19138523ac3b3cb3cdaa168e28b8ef8b84b681045`; A.8 consistency check (7) and §16.3 add a generated field-by-field fixture-vs-source comparison and digest pin; acceptance/README/coverage updated |
| 2 (High) | `snapfloor/mtree_<module>` stored a depth-256 sparse Merkle tree node image (`nodeCount`) whose size is quadratic in practical state size (~`N*(256-log2 N)` nodes, ~236M nodes/~15 GB at 1M leaves) in one `pos_state` value atomically with every floor change | A.10 before this pass (`FloorSmtImage`, `nodeCount`, depth-256 `INTERNAL` entries); §4.2 depth-256 tree; R21 membership by stored path | A.10 replaces `FloorSmtImage` with compact leaf-only `FloorMembershipImage` (`u16 version`, `32 moduleRoot`, `u64 leafCount`, sorted leaves `u32 keyMaterialLen \|\| keyMaterial \|\| 32 valueHash`; no internal nodes); exact linear size formula `42 + sum(36 + keyMaterialLen_i)` bytes; caps `snapshot.maxFloorImageBytes = 512 MiB` and `snapshot.maxFloorImageLeaves = 8,000,000`; `FloorMembership` commits `imageBytes`, `leafCount`, `keySetDigest`, `moduleRoot`; validation recomputes keyHash/sort/keySetDigest/SMT root; R21 membership is binary search in verified sorted leaves; Phase 0.5/3b benchmark and 1M-leaf scale test added; R21/R24/§4.3/§5.2/A.3/A.10/§16.3/manifest/acceptance updated |
| 3 (High) | No oversize-leaf rule; `CHUNK_MAX_BYTES = 1 MiB`, `snapchnk = CHUNK_MAX_BYTES + 4096`, `snapprf` cap 8 MiB cannot carry included values near `MAX_DEFAULT_BLOCK_SIZE = 20 MiB` (`userdata.data`, `evm_receipt.receipt`) | `NetworkParameters.java:624` (`20 * 1024 * 1024`); plan A.2 `userdata.data`/`evm_receipt.receipt`; §4.2 chunk and proof-page rules | Added canonical leaf record `u32 keyMaterialLen \|\| keyMaterial \|\| u32 valueLen \|\| valueBytes`, `MAX_KEY_MATERIAL_BYTES = 64 KiB`, `MAX_CANONICAL_LEAF_BYTES = 24 MiB`; leaf > cap fails snapshot export closed; leaf >1 MiB and <=24 MiB is a single-leaf chunk (`leafCount=1`, never mixed); `snapshot.maxChunkMessageBytes = MAX_CANONICAL_LEAF_BYTES + 4096`; `snapchnk`/`snapprf` rows updated; `snapprf` packs whole leaves to 8 MiB with actual `leafCount` and single-leaf proof page cap `MAX_CANONICAL_LEAF_BYTES + 16384`; over-cap/truncated/duplicate tests and Phase 3c targets updated |
| 4 (Medium) | `snapshot_apply_state` markers became permanently inconsistent when local `snapfloor/floor` advanced (`floorSource=0`, `snapshotId=ZERO_HASH`) after an import: markers kept imported id/checkpoint and pre-`PREPARED` recovery treated mismatch as fatal defer | A.10 marker rules before this pass; A.10 local-floor commit paragraph wrote floor/membership/mtree with `snapshotId=ZERO_HASH` without updating markers; crash matrix pre-`PREPARED` row | R24/A.10/§5.1/§5.2/B24 define marker identity as current floor (`(snapshotId, checkpointHash, checkpointChainlength)`, `snapshotId=ZERO_HASH` for `floorSource=0`); local floor advance upserts every store's marker before the core floor transaction; when no non-ACTIVE journal exists, marker mismatches are reconciled idempotently to current floor (never fatal stale-marker defer); pre-`PREPARED` crash row and §16.3 add import-then-local-floor-advance crash tests before/after core floor commit |
| 5 (Medium) | Fresh snapshot-sync node had no defined authenticated source for `ModuleSelectionManifest`: A.13 persisted it in `settings/moduleSelection` and said maybe supplied from genesis config; TrustAnchor/FSS/A.11 carried neither | A.13 persistence bullet before this pass; A.11 wire rows had no manifest message; §5.1 step 3 verified coverage digest against local manifest only | A.13 makes signed `ModuleSelectionManifest` mandatory in the genesis/chain-parameter bundle and carries it authenticated in `snapbod` (`u32 manifestLen + bytes`, `snapshot.maxModuleSelectionBytes = 64 KiB`, `snapbod` cap `1,118,208`); fresh node with no local `settings/moduleSelection` obtains/verifies signature with genesis-pinned `moduleSetAuthorityPubkey`, chain/era/genesis/parameters binding, equality with body `modules` map and installed modules, persists; missing/forged/conflicting rejects no writes; §5.1 step 3/Phase 3c/A.11/§16.3 tests updated |
| 6 (Medium) | A.13 container `table:pos_state` left `service` DDL column unclassified (`keyColumns ["key"]`, excluded only `id`/`service_key_md5`) | A.2 `pos_state` DDL (`id`, `service`, `key`, `value`, `service_key_md5`); A.13 fixture B before this pass | A.13 container rule sets `keyColumns = ["service","key"]` (A.2 composite leaf key order; `service` classified as key/tag-source), included `["value"]`, excluded `["id","service_key_md5"]`; A.8/§16.3 assert every `pos_state` DDL column classified exactly once; fixture B regenerated = 645 bytes, digest `4dd0cc7230501963388adb873d140f0a09a548f52555abbc203600bf291a0ddc` |
| 7 (Medium) | A.11 `snapvote` frame disagreed with §4.1 `SnapshotVote`/`SnapshotQC`: carried `signerPubkeyHash`, `snapshotVoteDigest`, no `validatorPubkey`, no `checkpointChainlength`; assembler reconstruction undefined | §4.1 `SnapshotVote` (`version`, `snapshotCommitment`, `checkpointHash`, `checkpointChainlength`, `checkpointEpoch`, `validatorPubkey u32 len + 2592`, signature 4627); A.11 `snapvote` row before this pass | A.11 `snapvote` payload is now exact canonical `SnapshotVote` after common frame header (version, commitment, checkpoint hash, `checkpointChainlength`, epoch, `validatorPubkeyLen=2592` + pubkey, 4627-byte signature; 7305-byte payload, 7344-byte frame <= 8192); `snapshotVoteDigest` recomputed, signer looked up by full pubkey in pinned anchor set, checkpoint fields reconstructed/validated against verified body/anchor (mismatch code 7/8), `snapshotId` bound, conflict code 9; §4.1/A.11/§16.3 tests updated |
| 8 (Medium) | `headerChainDigest` maintenance had no durable anchor tied to B23 deletion; floor copy is at floor checkpoint `F` only; crash between computing root at C and writing floor at/above C leaves headers needed for `lookback:hdrchain` deleted | A.10 `SnapshotFloor` header anchor fields; B23 before this pass allowed deletion once in-root `hdrchain_anchor`/fold covered range; §5.2/R20 only described in-root digest | Added immutable durable `HeaderChainAnchor` records at `snapfloor/hdranchain_<anchorChainlength>` (82 bytes: version, checkpointChainlength, checkpointHash, anchorChainlength, headerChainDigest); seeded atomically with floor on import/local floor commit; B23 deletes require record committed in a durable core transaction before the delete transaction; missing/mismatched record refuses deletion and defers restoration; R20/§5.2/A.3/A.4/A.8/A.10/B23/B24/coverage/cleanup/§16.3 updated with crash-after-root-compute tests |
| 9 (Medium) | R21 said R18 walk is bounded by `MAX_ANCESTRY_WALK = 4096` and called `W_confirmed = 4688` larger; code has 4096 per segment with `MAX_ANCESTRY_SEGMENTS = 1024` (total 4,194,304 at `AncestryFold.java:439`), and a true 4096 bound cannot prove retained owners in `(F.cl, C.cl-4096]` even with `F.cl >= C.cl-4688` | `AncestryFold.java:52` `MAX_ANCESTRY_WALK=4096`, `:54` `MAX_ANCESTRY_SEGMENTS=1024`, `:332-338` segment reset, `:439` total cap; `BlockPruneService.java:48-49` keep window 4688 | R21/A.6 define the real floor-distance rule: minimum `F.cl >= C.cl - W_confirmed`; walk covers at most `W_confirmed - 1 = 4687` hops from C to highest owner `> F.cl`; `MAX_ANCESTRY_WALK` is per-segment with 1024 segments = 4,194,304 total, not the R21 bound; R18 walk MUST support full 4687-hop boundary or defer on missing header; §16.3 adds boundary tests at `F.cl = C.cl - W_confirmed` (`F.cl+1` owner succeeds across >4096 hops, `F.cl` floor member, `C.cl-W-1` floor defers, missing header defers) |

### Twelfth review pass checks run

- Independent Python recomputation of the canonical coverage manifest from the
  A.13 specification: fixture A = 432 bytes / `2f78330d6073700e0f0040f19138523ac3b3cb3cdaa168e28b8ef8b84b681045`
  (was 291 / `017dda3e...`); fixture B = 645 bytes / `4dd0cc7230501963388adb873d140f0a09a548f52555abbc203600bf291a0ddc`
  (was 634 / `352b4d57...`); fixture A `blocks` labels/columns now equal A.2/A.8 exactly, fixture B `pos_state` keyColumns include `service`.
- Compact image size formula: `FloorMembershipImage` has no internal-node
  entries and `imageBytes = 42 + sum(36 + keyMaterialLen_i)`; 1M leaves with
  32-byte keyMaterial is ~68 MB linear (no depth-256 node table). A.10 caps
  `snapshot.maxFloorImageBytes = 512 MiB`, `snapshot.maxFloorImageLeaves = 8,000,000`.
- Oversize leaf arithmetic: worst-case 20 MiB state value fits
  `MAX_CANONICAL_LEAF_BYTES = 24 MiB`; single-leaf chunk frame <=
  24 MiB + 4 KiB, single-leaf proof page <= 24 MiB + 16 KiB, both below the
  32 MiB P2P default; worst-case QC remains 4,738,294 bytes <= 8 MiB.
- Wire `snapvote` arithmetic: canonical `SnapshotVote` payload 7305 bytes +
  39-byte common header = 7344 <= 8192; includes full 2592-byte
  `validatorPubkey` and `checkpointChainlength`.
- Marker/local-floor lifecycle: `snapshot_apply_state` identity equals current
  floor for both `floorSource=0/1`; local-floor marker upsert precedes core
  floor commit; no non-ACTIVE journal -> idempotent reconciliation; tests
  added for crash before/after core commit after an import.
- Durable anchor ordering: `hdranchain_<anchorChainlength>` defined with exact
  82-byte layout, key suffix check, formula
  `max(0, checkpointChainlength - W_confirmed) - 1`, seeded with floor, and
  required committed before B23 delete; B23/B24 updated.
- Floor-distance boundary: `W_confirmed=4688`, permitted floor
  `F.cl >= C.cl - 4688`, max needed R18 walk = 4687 hops (>4096 per-segment but
  supported by 1024-segment walk); tests cover boundary and missing-header
  defer.
- Manifest/fixture/source consistency and markdown table checks run after
  edits (see `acceptance-checks.md` twelfth-pass section and `README.md`).
