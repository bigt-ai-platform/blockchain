# Generated coverage manifest (2026-12-27, revised 2026-12-28, fourth pass)

Generated from every `CREATE TABLE` in the store modules and every
`pos_state` service used in main code. Baseline: plan revision commit
`8ee328db3`, re-checked in the working tree at the fourth review pass
(2026-12-28). The complete
manifest also appears in `plan/consensus-state-snapshot-history-compaction.md`
Appendix A. Every table and service has exactly one class (R6).
The planned additive `blocks.slot` header column (R4) is not in the baseline
DDL yet; it is listed as a planned included column and is excluded from the
baseline DDL completeness count until implemented.

Completeness: **47/47 tables** present, 0 missing, 0 extra, 0 duplicates;
**35/35 services** present, 0 missing, 0 extra, 0 duplicates. Unknown
table, service, column or schema version fails closed.

Canonical leaf rule: leaf key = the listed key columns in the order shown
(big-endian fixed-width for integers, raw bytes for BYTEA/hash columns,
UTF-8 length-prefixed for text); `ROW_HASH` = `SHA256("BIGT-ROW-V1" ||
canonical(included columns))`; leaf value = canonical encoding of the
listed included value columns in DDL order, using §4.2. Key columns are
not repeated in the value. No DDL column is unlisted: each is either
included, excluded, or the table is not in the root.

## SQL tables (47)

| Table | Defined at | Class | Leaf key | Included value columns (types) | Excluded / not in root | Notes |
|---|---|---|---|---|---|---|
| `access_grant` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:419` | Node-local | n/a (not in root) | n/a | `address` varchar(255), `createTime` bigint |  |
| `access_permission` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:412` | Node-local | n/a (not in root) | n/a | `accessToken` varchar(255), `pubKey` TEXT, `refreshTime` bigint |  |
| `accountBalance` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:261` | Derived-recompute | n/a (not in root) | n/a | `id` SERIAL PRIMARY KEY, `address` varchar(255), `tokenid` TEXT, `coinvalue` BYTEA NOT NULL, `time` bigint, `lastblockhash` BYTEA NOT NULL, `address_tokenid_md5` UUID NOT NULL | View aggregate of outputs; rebuilt after import, never in the immutable root. |
| `actionadmission` | `l1-order-server/src/main/java/net/bigtai/store/OrderPostgreSQLFullBlockStore.java:142` | Node-local | n/a (not in root) | n/a | `txhash` BYTEA PRIMARY KEY, `owner` VARCHAR(16) NOT NULL, `inserttime` BIGINT NOT NULL, `blockhash` BYTEA | Mempool/action-admission lease; owner and inserttime are wall-clock and node-local. |
| `anchor` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:441` | Include | `blockHash` | `chainId` varchar(255) NOT NULL, `eventId` varchar(255), `l1RewardHeadHash` varchar(255) NOT NULL, `l1Height` bigint NOT NULL, `confirmedRoot` varchar(255), `signatureHex` TEXT, `signatureHexList` TEXT, `spvProofHex` TEXT, `burnJson` TEXT, `confirmed` boolean NOT NULL DEFAULT false | none | Bridge anchor rows. |
| `attestation_votes` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:292` | Include | `blockhash`, `pubkey`, `slot` | `weight` BIGINT NOT NULL | `id` SERIAL PRIMARY KEY, `inserted` TIMESTAMP DEFAULT CURRENT_TIMESTAMP, `pubkey_blockhash_md5` UUID NOT NULL | Persisted vote weights for finality lookback; inserted timestamp and md5 helper excluded. |
| `batchblock` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:375` | Node-local | n/a (not in root) | n/a | `hash` BYTEA NOT NULL, `block` BYTEA NOT NULL, `inserttime` TIMESTAMP NOT NULL |  |
| `blocks` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:40` | Include | `hash` | `height` bigint NOT NULL, `prevblockhash` BYTEA NOT NULL, `prevbranchblockhash` BYTEA NOT NULL, `blocktype` VARCHAR(50) NOT NULL, `chainlength` bigint NOT NULL, `confirmed` boolean NOT NULL, `solid` bigint NOT NULL, `confirmingbeacon` BYTEA, `slot` bigint NOT NULL DEFAULT -1 (planned additive deterministic header column from signed SlotData; R4; not in baseline DDL) | `block` BYTEA NOT NULL, `chainlengthlastupdate` bigint NOT NULL, `inserttime` bigint NOT NULL | Headers/metadata only; body bytes are optional archive/pruned data and never hashed into the state root. `slot` is the retained selector source; `-1` is never accepted by the selector (defer). |
| `chainblockqueue` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:426` | Node-local | n/a (not in root) | n/a | `hash` BYTEA NOT NULL, `block` BYTEA NOT NULL, `chainlength` bigint NOT NULL, `orphan` boolean, `inserttime` bigint NOT NULL, `parent` BYTEA, `source` BYTEA, `qpriority` integer DEFAULT 1 |  |
| `contractevent` | `l1-order-server/src/main/java/net/bigtai/store/ContractStoreBase.java:583` | Include | `blockhash`, `collectinghash` | `contracttokenid` TEXT NOT NULL, `targetcoinvalue` BYTEA, `targettokenid` TEXT, `beneficiaryaddress` varchar(255) NOT NULL, `confirmed` boolean NOT NULL, `spent` boolean NOT NULL, `spenderblockhash` BYTEA | none |  |
| `contracteventcancel` | `l1-order-server/src/main/java/net/bigtai/store/ContractStoreBase.java:601` | Include | `blockhash` | `eventblockhash` BYTEA NOT NULL, `confirmed` boolean NOT NULL, `spent` boolean NOT NULL, `spenderblockhash` BYTEA, `time` bigint NOT NULL | none |  |
| `contractresult` | `l1-order-server/src/main/java/net/bigtai/store/ContractStoreBase.java:611` | Include | `blockhash` | `contracttokenid` TEXT NOT NULL, `contractresult` BYTEA NOT NULL, `prevblockhash` BYTEA NOT NULL, `confirmed` boolean NOT NULL, `spent` boolean NOT NULL, `spenderblockhash` BYTEA, `rewardchainlength` bigint NOT NULL, `chainlength` bigint NOT NULL, `inserttime` bigint NOT NULL | none |  |
| `evm_receipt` | `l1-order-server/src/main/java/net/bigtai/store/ContractStoreBase.java:626` | Include | `blockhash` | `contracttokenid` TEXT NOT NULL, `receipt` BYTEA NOT NULL | `inserttime` bigint NOT NULL (writer `Utils.currentTimeSeconds()`, `ContractStoreBase.java:311`; wall-clock, excluded from root) | EVM receipt per EVM transaction; EVM world state is in contractresult. |
| `lockobject` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:436` | Node-local | n/a (not in root) | n/a | `lockobjectid` varchar(255) NOT NULL, `locktime` bigint NOT NULL |  |
| `matching` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:149` | Include | ROW_HASH (content-addressed row) | `txhash` varchar(255) NOT NULL, `tokenid` TEXT NOT NULL, `basetokenid` TEXT NOT NULL, `price` __MONEY__ NOT NULL, `executedQuantity` __MONEY__ NOT NULL, `inserttime` bigint NOT NULL | `id` SERIAL | Order matching event analytics; row key is content hash because id is SERIAL and not deterministic. |
| `matchingdaily` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:160` | Derived-recompute | n/a (not in root) | n/a | `id` SERIAL, `matchday` varchar(255) NOT NULL, `tokenid` TEXT NOT NULL, `basetokenid` TEXT NOT NULL, `avgprice` __MONEY__ NOT NULL, `totalQuantity` __MONEY__ NOT NULL, `highprice` __MONEY__ NOT NULL, `lowprice` __MONEY__ NOT NULL, `open` __MONEY__ NOT NULL, `close` __MONEY__ NOT NULL, `matchinterval` varchar(255) NOT NULL, `inserttime` bigint NOT NULL | OHLC analytics derived from matching events. |
| `matchinglast` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:176` | Derived-recompute | n/a (not in root) | n/a | `id` SERIAL PRIMARY KEY, `txhash` varchar(255) NOT NULL, `tokenid` TEXT NOT NULL, `basetokenid` TEXT NOT NULL, `price` __MONEY__ NOT NULL, `executedQuantity` __MONEY__ NOT NULL, `inserttime` bigint NOT NULL, `token_basetoken_md5` UUID NOT NULL | Latest-price analytics derived from matching events. |
| `matchinglastday` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:187` | Derived-recompute | n/a (not in root) | n/a | `txhash` varchar(255) NOT NULL, `tokenid` TEXT NOT NULL, `basetokenid` TEXT NOT NULL, `price` __MONEY__ NOT NULL, `executedQuantity` __MONEY__ NOT NULL, `inserttime` bigint NOT NULL | Daily summary derived from matching events. |
| `multisign` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:233` | Include | `id` | `tokenid` TEXT NOT NULL, `tokenindex` bigint NOT NULL, `address` varchar(255), `blockhash` BYTEA NOT NULL, `sign` int NOT NULL | none |  |
| `multisignaddress` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:220` | Include | ROW_HASH (content-addressed row) | `blockhash` BYTEA NOT NULL, `tokenid` TEXT NOT NULL, `address` varchar(255), `pubKeyHex` TEXT, `posIndex` int, `tokenHolder` int NOT NULL DEFAULT 0 | `id` SERIAL PRIMARY KEY |  |
| `myserverblocks` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:402` | Node-local | n/a (not in root) | n/a | `prevhash` BYTEA NOT NULL, `hash` BYTEA NOT NULL, `inserttime` bigint |  |
| `notification_delivery` | `bigt-ai-servercore/src/main/java/net/bigtai/notify/NotificationStore.java:73` | Node-local | n/a (not in root) | n/a | `id` BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, `subscriptionid` VARCHAR(64) NOT NULL, `txhash` VARCHAR(128) NOT NULL, `eventid` VARCHAR(64) NOT NULL, `event` VARCHAR(64) NOT NULL, `payload` TEXT NOT NULL, `state` VARCHAR(16) NOT NULL, `attempts` INTEGER NOT NULL, `nextattempt` BIGINT NOT NULL, `lasterror` VARCHAR(1024), `createdtime` BIGINT NOT NULL, `deliveredtime` BIGINT, `claimedat` BIGINT, `claimedby` VARCHAR(64) |  |
| `notification_nonce` | `bigt-ai-servercore/src/main/java/net/bigtai/notify/NotificationStore.java:99` | Node-local | n/a (not in root) | n/a | `nonce` VARCHAR(128) PRIMARY KEY, `createdtime` BIGINT NOT NULL |  |
| `notification_subscription` | `bigt-ai-servercore/src/main/java/net/bigtai/notify/NotificationStore.java:44` | Node-local | n/a (not in root) | n/a | `id` VARCHAR(64) PRIMARY KEY, `address` VARCHAR(255), `txhash` VARCHAR(128), `tokenid` VARCHAR(128), `callbackurl` VARCHAR(2048) NOT NULL, `event` VARCHAR(64) NOT NULL, `finality` VARCHAR(16) NOT NULL, `active` BOOLEAN NOT NULL, `consecutivefailures` INTEGER NOT NULL, `createdtime` BIGINT NOT NULL, `lastsuccesstime` BIGINT, `lastscannedtime` BIGINT, `cursorchainlength` BIGINT NOT NULL, `cursorhash` VARCHAR(128), `pubkey` TEXT NOT NULL |  |
| `ordercancel` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:140` | Include | `blockhash` | `orderblockhash` BYTEA NOT NULL, `confirmed` boolean NOT NULL, `spent` boolean NOT NULL, `spenderblockhash` BYTEA, `time` bigint NOT NULL | none |  |
| `orderresult` | `l1-order-server/src/main/java/net/bigtai/store/OrderPostgreSQLFullBlockStore.java:56` | Include | `blockhash` | `orderresult` BYTEA NOT NULL, `prevblockhash` BYTEA NOT NULL, `confirmed` boolean NOT NULL, `spent` boolean NOT NULL, `spenderblockhash` BYTEA, `rewardchainlength` bigint NOT NULL, `chainlength` bigint NOT NULL | `inserttime` bigint NOT NULL (writer `record.getTime()`, `OrderPostgreSQLFullBlockStore.java:745`; no in-tree main producer proves block time, so excluded from root) |  |
| `orders` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:104` | Include | `blockhash`, `collectinghash` | `offercoinvalue` __MONEY__ NOT NULL, `offertokenid` TEXT, `targetcoinvalue` __MONEY__, `targettokenid` TEXT, `side` varchar(255), `beneficiaryaddress` TEXT, `beneficiarypubkey` BYTEA, `validToTime` bigint, `validFromTime` bigint, `orderbasetoken` TEXT, `tokendecimals` int, `price` __MONEY__, `confirmed` boolean NOT NULL, `spent` boolean NOT NULL, `spenderblockhash` BYTEA | none | Order book state; spent-order pruning is Appendix B. |
| `outputs` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:60` | Include | `hash`, `outputindex`, `blockhash` | `coinvalue` BYTEA NOT NULL, `scriptbytes` BYTEA NOT NULL, `toaddress` varchar(255), `addresstargetable` bigint, `coinbase` boolean, `tokenid` TEXT, `fromaddress` varchar(255), `memo` TEXT, `minimumsign` bigint NOT NULL, `time` bigint, `spent` boolean NOT NULL, `spenderblockhash` BYTEA, `confirmed` boolean NOT NULL | `spendpending` boolean NOT NULL, `spendpendingtime` bigint, `spendpendingtxhash` BYTEA (ALTER TABLE in OrderPostgreSQLFullBlockStore) | Consensus UTXO fields; pending-spend columns are node-local and excluded. |
| `outputsmulti` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:87` | Include | `hash`, `outputindex`, `toaddress` | (none; key alone) | none | Multisig output index tied to UTXO state. |
| `paymultisign` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:242` | Include | `orderid` | `tokenid` TEXT NOT NULL, `toaddress` varchar(255) NOT NULL, `blockhash` BYTEA NOT NULL, `amount` BYTEA, `minsignnumber` bigint, `outputHashHex` varchar(255), `outputindex` bigint | none |  |
| `paymultisignaddress` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:252` | Include | ROW_HASH (content-addressed row) | `orderid` varchar(255) NOT NULL, `pubKey` TEXT, `sign` int NOT NULL, `signIndex` int NOT NULL, `signInputData` BYTEA | `id` SERIAL PRIMARY KEY |  |
| `pos_state` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:283` | Include | `service`, `key` | `value` BYTEA | `id` SERIAL PRIMARY KEY, `service_key_md5` UUID NOT NULL | Container; only Include services (A.2) are copied; Node-local/Derived services are not in the root. |
| `security_entitlement` | `l1-order-server/src/main/java/net/bigtai/store/OrderPostgreSQLFullBlockStore.java:80` | Include | `actionid`, `addresshash` | `address` TEXT, `amount` BYTEA NOT NULL, `proof` TEXT, `claimed` boolean NOT NULL DEFAULT false, `claimblockhash` BYTEA, `claimtxhash` BYTEA | none |  |
| `security_snapshot` | `l1-order-server/src/main/java/net/bigtai/store/OrderPostgreSQLFullBlockStore.java:68` | Include | `actionid` | `tokenid` TEXT NOT NULL, `recordchainlength` BIGINT NOT NULL, `blockhash` BYTEA, `holdercount` BIGINT NOT NULL, `totalamount` BYTEA NOT NULL, `merkleroot` TEXT NOT NULL, `registrarsignature` TEXT | `createdtime` BIGINT NOT NULL | createdtime is System.currentTimeMillis()/1000 (node-local) and excluded. |
| `settings` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:33` | Node-local | n/a (not in root) | n/a | `name` varchar(32) NOT NULL, `settingvalue` BYTEA |  |
| `social_group_members` | `l1-social-server/src/main/java/net/bigtai/l1/social/SocialGroupStore.java:44` | Include | `group_id`, `member_hash` | `member_did` TEXT NOT NULL, `role` VARCHAR(8) NOT NULL DEFAULT 'member', `status` VARCHAR(16) NOT NULL DEFAULT 'active' | none | Module state when social module is selected; Drop if module is declared unselected. |
| `social_groups` | `l1-social-server/src/main/java/net/bigtai/l1/social/SocialGroupStore.java:38` | Include | `group_id` | `owner_did` TEXT NOT NULL, `policy` VARCHAR(8) NOT NULL DEFAULT 'open' | none | Module state when social module is selected; Drop if module is declared unselected. |
| `spend_index` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:348` | Include | `hash`, `outputindex`, `blockhash`, `confirmingbeacon` | `spenderblockhash` BYTEA NOT NULL, `confirmedchainlength` bigint NOT NULL | none | Same prune predicate as outputs; proves spent/absence and no resurrection. |
| `stake_bond_burns` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:366` | Include | `blockhash`, `txhash`, `outputindex`, `burned_by` | `burned_at` bigint NOT NULL | none |  |
| `stake_bonds` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:325` | Include | `blockhash`, `txhash`, `outputindex` | `pubkey` BYTEA NOT NULL, `amount` bigint NOT NULL, `activated_epoch` bigint NOT NULL DEFAULT -1, `burned_at` bigint DEFAULT NULL, `burned_by` bytea DEFAULT NULL | none |  |
| `stake_deposits` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:303` | Include | `pubkey` | `amount` BIGINT NOT NULL, `withdrawal_credentials` BYTEA, `activated_epoch` BIGINT DEFAULT -1, `slashed` BOOLEAN DEFAULT FALSE, `exiting` BOOLEAN DEFAULT FALSE, `withdrawable_epoch` BIGINT DEFAULT -1, `blockhash` BYTEA, `txhash` BYTEA, `refund_lock` BOOLEAN DEFAULT FALSE, `randao_commitment` BYTEA | `id` SERIAL PRIMARY KEY, `pubkey_md5` UUID NOT NULL | Validator deposit/activation/slash/exit state; id and md5 helper excluded. |
| `subtangle_permission` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:391` | Include | `pubkey` | `userdataPubkey` varchar(255) NOT NULL, `status` varchar(255) NOT NULL | none | Chain-created permission state. |
| `tokens` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:197` | Include | `blockhash` | `confirmed` boolean NOT NULL, `tokenid` TEXT NOT NULL, `tokenindex` bigint NOT NULL, `amount` BYTEA, `tokenname` varchar(100), `description` varchar(5000), `domainname` varchar(100), `signnumber` bigint NOT NULL, `tokentype` int, `tokenstop` boolean, `prevblockhash` BYTEA, `spent` boolean NOT NULL, `spenderblockhash` BYTEA, `tokenkeyvalues` BYTEA, `revoked` boolean, `language` char(2), `classification` varchar(255), `domainpredblockhash` varchar(255) NOT NULL, `decimals` int | none |  |
| `transactionstatus` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:381` | Node-local | n/a (not in root) | n/a | `txhash` BYTEA NOT NULL, `status` varchar(20) NOT NULL, `blockhash` BYTEA, `chainlength` bigint, `address` varchar(64), `createdtime` bigint NOT NULL, `updatedtime` bigint NOT NULL |  |
| `txreward` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:95` | Include | `blockhash` | `confirmed` boolean NOT NULL, `spent` boolean NOT NULL, `spenderblockhash` BYTEA, `prevblockhash` BYTEA NOT NULL, `chainlength` bigint NOT NULL | none | Reward/confirmation chain ledger. |
| `userdata` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:273` | Include | ROW_HASH (content-addressed row) | `blockhash` BYTEA NOT NULL, `dataclassname` varchar(255) NOT NULL, `data` BYTEA NOT NULL, `pubKey` TEXT, `blocktype` bigint | `id` SERIAL PRIMARY KEY | Chain-created user data; serial id excluded and content-hash row key used. |
| `vault` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:455` | Include | `chainId`, `utxoBlockHash`, `utxoIndex` | `pegInBlockHash` varchar(255), `amount` bigint NOT NULL, `tokenIdHex` TEXT, `ownerAddress` varchar(255), `spent` boolean NOT NULL DEFAULT false | none | Bridge vault rows (peg-in/replay/peg-out state). |

**Drop and retired names.** `multisignby` and `tipsqueue` appear only in the
legacy `DROP TABLE` list (`DatabaseFullBlockStoreBase.java:102,123`), are not
created by current DDL, and are Drop if ever found. A module table on a chain
where that module is explicitly declared not selected is covered by the signed
module-selection manifest as Drop. No silent absence is allowed.

## `pos_state` services (35)

| Service | Class | Key patterns | Value encoding | Notes |
|---|---|---|---|---|
| `ancckpt` | Derived-recompute | `idx_<beaconHex>`, `fold_<beaconHex>`, `osum_<beaconHex>` | UTF-8 text index/fold/outcome summary (`AncestryCheckpointIndex.java:39-41,79,87`) | Best-effort cache; write failures debug-skipped, cleared on unwind; never in root. Snapshot import MUST seed a deterministic floor terminator at `C` derived from the imported signed lookback state; `walkFacts`/`finalityOnAncestry` terminate at the verified floor and never walk below `C` over missing bodies/brfact |
| `brfact` | Include | `b_<beaconHex>`, `a_<blockHex>`, `xn_<blockHex>`, `xi_<pubkeyHex>:<nonce>:<blockHex>`, `ti_<blockHex>`, `tx_<sha256(identity)>_<blockHex>` | fact/action/nonce text or 32-byte block hash bytes (`BranchFacts.java:42,92-95,101,384,387`) | Consensus branch facts and lifecycle facts |
| `postx` | Include | `x_<blockHex>`, `b_<beaconHex>_<blockHex>`, `p_<confirmingBeaconHex>_<blockHex>` | kind UTF-8 (`BLOCKTYPE[\|applyEpoch]`); pending = 89-byte binary 3×i64 + 2×32-byte hash + boolean byte (legacy 80 bytes) (`PosTransitionService.java:51,59,725,1103,1349`) | Pending/deferred transitions and `x_` applied markers |
| `valkey` | Include | `<hex160(sha256hash160(pubkey))>` | raw ML-DSA validator pubkey bytes (2592) (`ValidatorPubkeyStore.java:39-48`) | Compact-beacon pubkey lookup; rebuildable from included stake rows but carried for decode |
| `ordersettle` | Include | `<beaconHashHex>` (`beacon.toString()`) | concatenated sorted 32-byte reference hashes (`ServiceBaseOrder.java:82,151,200-213`) | Module: orders settlement references |
| `posslash_ev` | Include | `a_<evidenceHex>`, `a_b_<beaconHex>_<evidenceHex>`, `c_<evidenceHex>_<blockHash>`, `v_<pubkeyHex>_<blockHash>` | applied/candidate/validator marker = 32-byte block hash bytes (`StakeService.java:4606-4612,5591-5622,6115-6143`) | Slash evidence ownership/applied markers |
| `posslash` | Include | `<pubkeyHex>` | UTF-8 `<position>[:<generation>]` (`StakeService.java:2850,2859,2120`) | Earliest slash position ledger |
| `slashout` | Include | `<confirmingAnchorHex>\|<slashingBlockHash>` (or `<slashingBlockHash>`) | UTF-8 pipe-separated outcome fields (`StakeService.java:5343,5425-5445`) | Per-confirming-block slash outcome |
| `slashprogress` | Include | `<confirmingAnchorHex>\|<slashingBlockHash>` (or `<slashingBlockHash>`) | UTF-8 `seized\|penalty\|minted` (`StakeService.java:5979-5998,6032`) | Resume record for deferred slash mint |
| `slash` | Include | `attv_<pubkeyHex>_<slot>_<targetEpoch>_<targetCheckpoint>` | UTF-8 pipe-separated serialized AttestationData (`SlashingService.java:52,234-256,289`) | Persisted equivocation votes |
| `slotmap` | Include | `beacon_<slot>` | 32-byte beacon hash bytes (`ServiceVerifyReward.java:255,413,1293`) | Lookback-scoped per-slot confirmed beacon marker |
| `stakeact` | Include | `<stakeBlockHash>`, `<stakeBlockHash>:<confirmingBeaconHash>` | UTF-8 activation epoch decimal (`StakeService.java:1356-1374,1524,1648-1650`) | Churn-adjusted activation fact |
| `stakeconf` | Include | `<stakeBlockHash>`, `<stakeBlockHash>:<confirmingBeaconHash>` | UTF-8 confirming chainlength decimal (`StakeService.java:1347-1358,1583,1654`) | Per-branch confirmation ledger |
| `pospreimg` | Include | `<hex(blockHash)>` | UTF-8 `slashed\|exiting\|withdrawableEpoch` (`StakeService.java:7505-7547`) | Exact lifecycle pre-image for unwind |
| `withdraw` | Include | `cursor`, `rel_<epoch>`, `relb_<branchKey>_<epoch>`, `brel_<pubkeyHex>:<generationHex>:<anchorHash>`, `wrel_<beaconHex>_<pubkeyHex>`, `bondrel_<blockHash>_<txHash>_<index>`, `wep_<beaconHex>_<epoch>` | empty marker, UTF-8 epoch/CSV, `v2\|...` pipe fields, UTF-8 release epoch (`StakeService.java:95-106,2356,3137-3145,7790-8060,8840-8870`) | Lookback-scoped withdrawal/churn release state |
| `randao` | Include | `fseed`, `fsep`, `withheld_<010d boundaryEpoch>_<pubkeyHex>` | `fseed` 32-byte finalized checkpoint hash; `fsep` UTF-8 epoch; withholding marker UTF-8 `empty`/`invalid` (`RandaoService.java:100-101,143-150,532-534,620-635`) | Selection seed and withholding evidence |
| `stake_bonds` | Include | `seeded_at_epoch` | UTF-8 activation epoch marker (`StakeService.java:2141-2188`) | Bond-set seeding marker |
| `bridge_confirm` | Include | `c\|<beaconHex>`, `cs2\|<beaconHex>`, legacy `cs\|<beaconHex>` | binary framed int/count/32-byte hashes (`BridgeLightClientCommitments.java:54-69,285-305,405-432`) | Confirmed-reference delta and cumulative snapshot |
| `consensusinvalid` | Include | `<blockHash>\|<prevRewardHash>\|<chainlength>` | UTF-8 `wire=<artifactKey>;reason=<reason>` (`BlockStoreService.java:1196,1206-1230`) | Context-bound consensus-invalid verdict |
| `posexit` | Include | `<pubkeyHex>` | UTF-8 `<position>[:<generation>]` (`StakeService.java:2900,2907-2916,2120`) | Earliest exit position ledger |
| `exitnonce` | Include | `<pubkeyHex>:<nonce>` | 32-byte block hash bytes (`StakeService.java:295,7608,7704`) | Per-validator exit nonce binding |
| `casper` | Include | `ckpt_<epoch>`, `vote_<vkey>`, `src_<vkey>`, `tgt_<vkey>`, `beacon_<vkey>`, `evotes_<vkey>`, `eq_<010d epoch>_<vkey>`, `ceq_<010d epoch>_[<anchor>_]<vkey>`, `jstate_<epoch>_<freeze>` | UTF-8 checkpoint `hash,justified,finalized`; BigInteger slot bytes; 32-byte hashes; UTF-8 `epoch:target:source;...`; UTF-8 `chain` marker; UTF-8 justification `freeze,csv` (`CasperService.java:752,1993-2002,2272,2315-2331,5580-5595`) | Finality/justification lookback and equivocation markers |
| `leak` | Include | `pending_<epoch>`, `leakb_<epoch>`, `owner_<boundaryHash>`, `delta_<epoch>_<pubkey>`, `done_<epoch>_<pubkey>`, `revert_<...>`, `brevert_<epoch>_<pubkey>`, `base_<epoch>_<boundaryHash>`, `baseupto_<epoch>_<boundaryHash>`, `applied_epoch_<epoch>`, `cover_<epoch>`, `fstate_<epoch>_<freeze>`, `leakburn_<blockHash>_<txHash>_<index>` | boundary hash 32 bytes; markers `{1}`; UTF-8 epochs/fields; leak record binary `encodeLeakRecord`; UTF-8 `pubkey\|amount\|position` (`CasperService.java:3605-3650,3776-3985,4005-4085,4495-4505,6483-6492`) | In-flight inactivity leak state; hard-forked at the cut |
| `refout` | Include | `sum\|<beaconHex>`, `<beaconHex>\|<W\|L>\|<keyHash>\|<blockHash>` | framed UTF-8 summary `B\|1\n...E\|<sha256>\n`; 32-byte block hash (`ReferenceVerdicts.java:617-627,940-970,1018-1026`) | Branch-indexed deterministic reference outcomes |
| `payoutscan` | Derived-recompute | `<chainId>:<startResultHash>:<contractid>:<beneficiaryLower>` | 32-byte cursor hash (ZERO_HASH = complete) or absent (`PredictionContractExecutor.java:1611-1636`) | Payout scan progress cursor; rebuildable from included contract events; never in root |
| `reject` | Node-local | `<hex(sha256.twice(wireBytes))>` | UTF-8 reason (`BlockStoreService.java:1191,1198,1346-1373`) | Exact-wire admission rejection cache; deterministic revalidation still rejects |
| `genseed` | Include | `<stakeBlockHash>`, `p_<pubkeyHex>` | UTF-8 seed amount; UTF-8 `<amount>\|<stakeBlockHash>` (`StakeService.java:453-467`) | Genesis seed replacement state |
| `duty` | Include | `proposed_slot`, `attested`, `attestation_guard_<sha256(pubkey)>`, `bridge_sidecar_<sha256(pubkey)>_<chainIdHex>_<targetEpoch>` | UTF-8 slot/text; JSON AttestationData; UTF-8 bridge digest (`ValidatorDutyService.java:215-295,562,604-686,1217-1232`) | Slashing-protection / duty guard; must be carried |
| `posvalidators` | Include | `validators_<epoch>`, `validators_<epoch>_<boundaryBeacon>_chain`, legacy `validators_<epoch>_<boundaryBeacon>` | UTF-8 `;`-joined `pubkeyHex:amount:blockHashHex:randaoCommitmentHex:leaseEndEpoch` (`SlotService.java:982-988,1056-1075,1182-1191`) | Lookback-scoped election validator snapshots |
| `pos` | Include | `slotsight_<slot>`, `usedslot_<slot>` (legacy/pruned range) | UTF-8 comma-joined block hash hex sightings (`StakeService.java:4947-4970`; `SlotService.java:2303-2304`) | Lookback-scoped proposal sighting/slot bindings |
| `attestation` | Include | `att_<020d slot>_<pubkeyHex>` | JSON AttestationData (`CasperService.java:2691-2720`) | Full signed attestations for lookback/embedding |
| `fee` | Include | `<chainId>` | BigInteger.toByteArray() of chain fee surplus (`BlockSaveService.java:500-505`) | Consensus fee accounting state |
| `genesis` | Derived-recompute | `validators_digest` | UTF-8 genesis-validator-set digest (`GenesisValidatorSeeds.java:157,190,242`) | Validated against configured seeds at startup |
| `chainlen` | Derived-recompute | `cl_<chainlength>` | 32-byte beacon hash marker (`ServiceVerifyReward.java:538-541,1301-1302`) | One-confirmed-beacon-per-chainlength marker; rebuilt from headers/lookback |
| `prune` | Node-local | `blocks` | 8-byte big-endian chainlength floor (`BlockPruneService.java:34-35,146,188-191`) | Floor carried in snapshot header, not in state root |

## Class counts

- tables: Derived-recompute: 4, Include: 31, Node-local: 12
- services: Derived-recompute: 4, Include: 29, Node-local: 2

## Root window at checkpoint C (R15)

All constants are protocol constants (not local retention config or wall
clock): `W_confirmed = FINALITY_WALK_STEPS + ATTESTATION_LOOKBACK_EPOCHS *
slotsPerEpoch + PRUNE_KEEP_MARGIN` (= 4688 at 8 slots); `W_epoch =
ATTESTATION_LOOKBACK_EPOCHS + BOOTSTRAP_FINALITY_LAG_EPOCHS + 1` (= 15);
`W_slot = W_epoch * slotsPerEpoch` (= 120 at 8 slots); `E_chain(C) =
C.checkpointEpoch`; `E_slot(C) = C.checkpointSlot / slotsPerEpoch`; `C.cl =
C.checkpointChainlength`; `C.slot = C.checkpointSlot`.

The root at `C` includes a windowed row iff its predicate is true; cleanup
deletes only rows for which the same predicate is false. Every Include entry
not listed below is full-state.

| Table / service | Position function | Root window at C | Cleanup bound / exception |
|---|---|---|---|
| `outputs` (spent rows) | spender block chainlength | unspent always; spent iff `spender.cl >= C.cl - W_confirmed` | delete spent `< C.cl - W_confirmed`; never unspent |
| `spend_index` | spender block chainlength / `confirmedchainlength` | `confirmedchainlength >= C.cl - W_confirmed` | same predicate as spent `outputs`; one transaction (B3) |
| `orders` (spent rows) | spender block chainlength | unspent always; spent iff `spender.cl >= C.cl - W_confirmed` | delete spent `< C.cl - W_confirmed`; never unspent |
| `posvalidators` | wall-clock epoch from key | `epoch >= E_slot(C) - W_epoch` | delete `< E_slot(C) - W_epoch` |
| `pos` | slot from key | `slot >= C.slot - W_slot` | delete `< C.slot - W_slot` |
| `slotmap` | slot from key | `slot >= C.slot - W_slot` | delete `< C.slot - W_slot` |
| `attestation` | slot from key | `slot >= C.slot - W_slot` | delete `< C.slot - W_slot`; replace `getCurrentSlot()` with `C.slot` |
| `casper` epoch prefixes (`ckpt_`, `eq_`, `ceq_`, `jstate_`) | chain epoch from key | `epoch >= E_chain(C) - W_epoch` | delete `< E_chain(C) - W_epoch`; other keys full-state |
| `withdraw` (`rel_`, `relb_`, `wep_`, `brel_`, `wrel_`, `bondrel_`) | chain epoch or block chainlength | epoch `>= E_chain(C) - W_epoch` or block chainlength `>= C.cl - W_confirmed`; `cursor` full-state | delete below the same boundary; never `cursor` |
| `leak` (epoch keys and `owner_`/`leakburn_`) | chain epoch or block chainlength | epoch `>= E_chain(C) - W_epoch` or block chainlength `>= C.cl - W_confirmed` | delete below boundary EXCEPT `delta_*` and `pending_*`/basis while pending (B15) |

`matching` is full-state while `prunedPriceTicker` stays disabled (B4).
`blocks` is full-state (headers retained); its planned `slot` column is
deterministic header data.

Checks run (AC4): table names extracted from every `CREATE TABLE` and
`ALTER TABLE ... ADD COLUMN` in the main store modules compare equal to the
47 names above; service names derived from `pos_state` service constants and
literal first arguments compare equal to the 35 names above; no table or
service appears twice.
