# Generated coverage manifest (2026-12-27, revised 2026-12-28, fifteenth pass)

> **Superseded counts (2027-01-02).** This artifact is the 2026-12-27/28 snapshot.
> Since then the manifest gained the L1 SOCIAL chain-derived state
> (`social_group_ops` Include log + `social_group_projection` Node-local marker,
> §16.35) and the two Node-local bridge `pos_state` services
> (`bridge_light_client`, `bridge_certificate`, §16.36). Current totals are
> **51 tables, 38 services, 8 synthetic entries, 86 kind-4 prefix entries**;
> the authoritative source is `bigt-ai-core`
> `net.bigtai.state.CoverageEntries` and plan Appendix A, and the counts are
> asserted by `CoverageManifestTest`. The per-row detail below is otherwise
> unchanged for every table and service it lists.

Generated from every `CREATE TABLE` in the store modules and every
`pos_state` service used in main code. Baseline: plan revision commit
`8ee328db3`, at the fourth-pass commit `4e6e3dad5`, and re-checked in the
fifth-, sixth-, seventh-, eighth-, ninth-, tenth-, eleventh-, twelfth-, thirteenth-, fourteenth- and fifteenth-pass working trees (2026-12-28). The complete
manifest also appears in `plan/consensus-state-snapshot-history-compaction.md`
Appendix A. Every table and service (or key prefix when a service is split)
has exactly one class (R6). Every Include `pos_state` service/prefix has its
canonical position/membership at C (including canonical singletons) in plan
Appendix A.7; a service/prefix with no A.7 row is not Include.
The planned additive `blocks.slot` header column (R4) and `matching.blockhash`/
`matching.chainlength` owner columns (R18/A.6) are not in the baseline DDL
yet; they are listed as planned included columns and are excluded from the
baseline DDL completeness count until implemented.

Completeness: **49/49 tables** present (47 baseline + planned Node-local
`snapshot_staging`/`snapshot_apply_state`), 0 missing, 0 extra, 0 duplicates;
**36/36 services** present (35 baseline + planned `snapfloor`), 0 missing, 0 extra, 0 duplicates; **92/92 A.8 entries** (49 tables + 36 services + 7 synthetic entries), 0 missing/extra/duplicates. Unknown
table, service, column or schema version fails closed.

Canonical leaf rule: `leafKey = u16(len(domainTag)) || domainTag || keyBytes`
(R19), where the A.8 namespace/module/domain map assigns exactly one domain
tag per table/service/prefix/synthetic entry; leaf `keyBytes` = the listed key
columns in the order shown (big-endian fixed-width for integers, raw bytes for
BYTEA/hash columns, UTF-8 length-prefixed for text); `ROW_HASH` =
`SHA256("BIGT-ROW-V1" || canonical(included columns))`; leaf value = canonical
encoding of the listed included value columns in DDL order, using §4.2. Key
columns are not repeated in the value. No DDL column is unlisted: each is
either included, excluded, or the table is not in the root. `stateCoverageDigest`
(A.13) commits this manifest and the namespace/domain map; the golden layout
fixture A is 432 bytes with `schemaVersion = 0x00010001` and
`stateCoverageDigest = 2f78330d6073700e0f0040f19138523ac3b3cb3cdaa168e28b8ef8b84b681045`
(superseding the earlier 291-byte abbreviated fixture); fixture B (ROW_HASH
`matching`, service `fee`, container `pos_state` with `keyColumns
["service","key"]`) is 645 bytes with digest
`4dd0cc7230501963388adb873d140f0a09a548f52555abbc203600bf291a0ddc`; fixture C
(Mixed service `pos` with parent `prefixes
["bridgeburn_","issuedlock_","issuedlockinfo_","slotsight_","usedslot_"]` plus
its five kind-4 prefix entries `pos/bridgeburn_`,
`pos/issuedlock_`, `pos/issuedlockinfo_` = Include/full-state and
`pos/slotsight_`, `pos/usedslot_` = Node-local/not-in-root) is 1260 bytes with
digest
`997ab9a5d686a4d9cb79016ca74113324d47e42b9c25e965e88a6add9bfc4a3c`.
Every A.8 service prefix is also emitted as a canonical kind-4 `<service>/<prefix>`
entry with a concrete non-Mixed class and non-mixed window policy, so the
digest commits per-prefix classification of `leak`, `pos`, `randao` and
`withdraw`. Kind-2 service entries carry their A.8 `Key prefixes` sorted
ascending UTF-8 in `prefixes` (empty when the A.8 cell is `none`); the list
must equal the sorted suffix list of the service's kind-4 children.

## SQL tables (49)

| Table | Defined at | Class | Leaf key | Included value columns (types) | Excluded / not in root | Notes |
|---|---|---|---|---|---|---|
| `access_grant` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:419` | Node-local | n/a (not in root) | n/a | `address` varchar(255), `createTime` bigint |  |
| `access_permission` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:412` | Node-local | n/a (not in root) | n/a | `accessToken` varchar(255), `pubKey` TEXT, `refreshTime` bigint |  |
| `accountBalance` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:261` | Derived-recompute | n/a (not in root) | n/a | `id` SERIAL PRIMARY KEY, `address` varchar(255), `tokenid` TEXT, `coinvalue` BYTEA NOT NULL, `time` bigint, `lastblockhash` BYTEA NOT NULL, `address_tokenid_md5` UUID NOT NULL | View aggregate of outputs; rebuilt after import, never in the immutable root. |
| `actionadmission` | `l1-order-server/src/main/java/net/bigtai/store/OrderPostgreSQLFullBlockStore.java:142` | Node-local | n/a (not in root) | n/a | `txhash` BYTEA PRIMARY KEY, `owner` VARCHAR(16) NOT NULL, `inserttime` BIGINT NOT NULL, `blockhash` BYTEA | Mempool/action-admission lease; owner and inserttime are wall-clock and node-local. |
| `anchor` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:441` | Include | `blockHash` | `chainId` varchar(255) NOT NULL, `eventId` varchar(255), `l1RewardHeadHash` varchar(255) NOT NULL, `l1Height` bigint NOT NULL, `confirmedRoot` varchar(255), `signatureHex` TEXT, `signatureHexList` TEXT, `spvProofHex` TEXT, `burnJson` TEXT | `confirmed` boolean NOT NULL DEFAULT false (local confirmation flag; canonical at-C confirmation derived from `blockHash` on `ancestry(C)`, R18) | Bridge anchor rows; `blockHash` on `C` ancestry (plan A.6). Permanently carried full-state (R20): no time/chain window; growth in Phase 0.5 baseline. |
| `attestation_votes` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:292` | Node-local | n/a (not in root) | n/a | `blockhash` BYTEA NOT NULL, `pubkey` BYTEA NOT NULL, `weight` BIGINT NOT NULL, `slot` BIGINT NOT NULL, `id` SERIAL PRIMARY KEY, `inserted` TIMESTAMP DEFAULT CURRENT_TIMESTAMP, `pubkey_blockhash_md5` UUID NOT NULL | GHOST LMD fork-choice vote view written from gossip on receipt (`GhostService.java:258-303`, `reloadForkChoiceFromStore` `:219-255`), not chain-confirmed; node-local views differ. Reset on import; not in root. |
| `batchblock` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:375` | Node-local | n/a (not in root) | n/a | `hash` BYTEA NOT NULL, `block` BYTEA NOT NULL, `inserttime` TIMESTAMP NOT NULL |  |
| `blocks` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:40` | Include (windowed R15, R20) | `hash` | `height` bigint NOT NULL, `prevblockhash` BYTEA NOT NULL, `prevbranchblockhash` BYTEA NOT NULL, `blocktype` VARCHAR(50) NOT NULL, `chainlength` bigint NOT NULL, `confirmingbeacon` BYTEA, `slot` bigint NOT NULL DEFAULT -1 (planned additive deterministic header column; R4/R27: signed SlotData slot for BEACON, canonical `-1` for non-BEACON; not in baseline DDL) | `block` BYTEA NOT NULL, `chainlengthlastupdate` bigint NOT NULL, `confirmed` boolean NOT NULL (mutable local validation flag; excluded R18), `solid` bigint NOT NULL (mutable local validation flag; excluded R18), `inserttime` bigint NOT NULL | Headers/metadata only; body bytes are optional archive/pruned data and never hashed into the state root. Root/snapshot includes only rows on `ancestry(C)`/floor membership with `C.cl - W_confirmed <= chainlength <= C.cl` (R20/A.6); pre-window history is committed by A.9 `lookback:hdrchain` (`hdrchain_anchor`); cleanup B23. `slot` canonical per R27 (BEACON `-1` defers; never accepted as selector slot). |
| `chainblockqueue` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:426` | Node-local | n/a (not in root) | n/a | `hash` BYTEA NOT NULL, `block` BYTEA NOT NULL, `chainlength` bigint NOT NULL, `orphan` boolean, `inserttime` bigint NOT NULL, `parent` BYTEA, `source` BYTEA, `qpriority` integer DEFAULT 1 |  |
| `contractevent` | `l1-order-server/src/main/java/net/bigtai/store/ContractStoreBase.java:583` | Include | `blockhash`, `collectinghash` | `contracttokenid` TEXT NOT NULL, `targetcoinvalue` BYTEA, `targettokenid` TEXT, `beneficiaryaddress` varchar(255) NOT NULL, `spent` boolean NOT NULL, `spenderblockhash` BYTEA | `confirmed` boolean NOT NULL (mutable local flag; excluded R18) | `blockhash` on `ancestry(C)`; canonical spent/spender at C (plan A.6). |
| `contracteventcancel` | `l1-order-server/src/main/java/net/bigtai/store/ContractStoreBase.java:601` | Include | `blockhash` | `eventblockhash` BYTEA NOT NULL, `spent` boolean NOT NULL, `spenderblockhash` BYTEA, `time` bigint NOT NULL | `confirmed` boolean NOT NULL (legacy row-validity flag; excluded R18) | `blockhash` on `ancestry(C)`; canonical spent at C (plan A.6). |
| `contractresult` | `l1-order-server/src/main/java/net/bigtai/store/ContractStoreBase.java:611` | Include | `blockhash` | `contracttokenid` TEXT NOT NULL, `contractresult` BYTEA NOT NULL, `prevblockhash` BYTEA NOT NULL, `spent` boolean NOT NULL, `spenderblockhash` BYTEA, `rewardchainlength` bigint NOT NULL, `chainlength` bigint NOT NULL, `inserttime` bigint NOT NULL | `confirmed` boolean NOT NULL (mutable local flag; excluded R18) | `blockhash` on `ancestry(C)` with `chainlength <= C.cl`; canonical spent at C (plan A.6). |
| `evm_receipt` | `l1-order-server/src/main/java/net/bigtai/store/ContractStoreBase.java:626` | Include | `blockhash` | `contracttokenid` TEXT NOT NULL, `receipt` BYTEA NOT NULL | `inserttime` bigint NOT NULL (writer `Utils.currentTimeSeconds()`, `ContractStoreBase.java:311`; wall-clock, excluded from root) | EVM receipt per EVM transaction; EVM world state is in contractresult. |
| `lockobject` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:436` | Node-local | n/a (not in root) | n/a | `lockobjectid` varchar(255) NOT NULL, `locktime` bigint NOT NULL |  |
| `matching` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:149` | Include | ROW_HASH (content-addressed row) | `txhash` varchar(255) NOT NULL, `tokenid` TEXT NOT NULL, `basetokenid` TEXT NOT NULL, `price` __MONEY__ NOT NULL, `executedQuantity` __MONEY__ NOT NULL, `inserttime` bigint NOT NULL, `blockhash` BYTEA (planned additive owner column, R18/A.6; not in baseline DDL), `chainlength` bigint (planned additive, A.6) | `id` SERIAL | Order matching event analytics; row key is content hash because id is SERIAL and not deterministic. Row has no block link in the baseline DDL; Phase 1 adds owner `blockhash`/`chainlength` at confirm; a row without an owner link on `ancestry(C)` is not included. |
| `matchingdaily` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:160` | Derived-recompute | n/a (not in root) | n/a | `id` SERIAL, `matchday` varchar(255) NOT NULL, `tokenid` TEXT NOT NULL, `basetokenid` TEXT NOT NULL, `avgprice` __MONEY__ NOT NULL, `totalQuantity` __MONEY__ NOT NULL, `highprice` __MONEY__ NOT NULL, `lowprice` __MONEY__ NOT NULL, `open` __MONEY__ NOT NULL, `close` __MONEY__ NOT NULL, `matchinterval` varchar(255) NOT NULL, `inserttime` bigint NOT NULL | OHLC analytics derived from matching events. |
| `matchinglast` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:176` | Derived-recompute | n/a (not in root) | n/a | `id` SERIAL PRIMARY KEY, `txhash` varchar(255) NOT NULL, `tokenid` TEXT NOT NULL, `basetokenid` TEXT NOT NULL, `price` __MONEY__ NOT NULL, `executedQuantity` __MONEY__ NOT NULL, `inserttime` bigint NOT NULL, `token_basetoken_md5` UUID NOT NULL | Latest-price analytics derived from matching events. |
| `matchinglastday` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:187` | Derived-recompute | n/a (not in root) | n/a | `txhash` varchar(255) NOT NULL, `tokenid` TEXT NOT NULL, `basetokenid` TEXT NOT NULL, `price` __MONEY__ NOT NULL, `executedQuantity` __MONEY__ NOT NULL, `inserttime` bigint NOT NULL | Daily summary derived from matching events. |
| `multisign` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:233` | Include | `id` | `tokenid` TEXT NOT NULL, `tokenindex` bigint NOT NULL, `address` varchar(255), `blockhash` BYTEA NOT NULL, `sign` int NOT NULL | none |  |
| `multisignaddress` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:220` | Include | ROW_HASH (content-addressed row) | `blockhash` BYTEA NOT NULL, `tokenid` TEXT NOT NULL, `address` varchar(255), `pubKeyHex` TEXT, `posIndex` int, `tokenHolder` int NOT NULL DEFAULT 0 | `id` SERIAL PRIMARY KEY |  |
| `myserverblocks` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:402` | Node-local | n/a (not in root) | n/a | `prevhash` BYTEA NOT NULL, `hash` BYTEA NOT NULL, `inserttime` bigint |  |
| `notification_delivery` | `bigt-ai-servercore/src/main/java/net/bigtai/notify/NotificationStore.java:73` | Node-local | n/a (not in root) | n/a | `id` BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, `subscriptionid` VARCHAR(64) NOT NULL, `txhash` VARCHAR(128) NOT NULL, `eventid` VARCHAR(64) NOT NULL, `event` VARCHAR(64) NOT NULL, `payload` TEXT NOT NULL, `state` VARCHAR(16) NOT NULL, `attempts` INTEGER NOT NULL, `nextattempt` BIGINT NOT NULL, `lasterror` VARCHAR(1024), `createdtime` BIGINT NOT NULL, `deliveredtime` BIGINT, `claimedat` BIGINT, `claimedby` VARCHAR(64) |  |
| `notification_nonce` | `bigt-ai-servercore/src/main/java/net/bigtai/notify/NotificationStore.java:99` | Node-local | n/a (not in root) | n/a | `nonce` VARCHAR(128) PRIMARY KEY, `createdtime` BIGINT NOT NULL |  |
| `notification_subscription` | `bigt-ai-servercore/src/main/java/net/bigtai/notify/NotificationStore.java:44` | Node-local | n/a (not in root) | n/a | `id` VARCHAR(64) PRIMARY KEY, `address` VARCHAR(255), `txhash` VARCHAR(128), `tokenid` VARCHAR(128), `callbackurl` VARCHAR(2048) NOT NULL, `event` VARCHAR(64) NOT NULL, `finality` VARCHAR(16) NOT NULL, `active` BOOLEAN NOT NULL, `consecutivefailures` INTEGER NOT NULL, `createdtime` BIGINT NOT NULL, `lastsuccesstime` BIGINT, `lastscannedtime` BIGINT, `cursorchainlength` BIGINT NOT NULL, `cursorhash` VARCHAR(128), `pubkey` TEXT NOT NULL |  |
| `ordercancel` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:140` | Include | `blockhash` | `orderblockhash` BYTEA NOT NULL, `spent` boolean NOT NULL, `spenderblockhash` BYTEA, `time` bigint NOT NULL | `confirmed` boolean NOT NULL (legacy row-validity flag; excluded R18) | `blockhash` on `ancestry(C)`; canonical spent at C (plan A.6). |
| `orderresult` | `l1-order-server/src/main/java/net/bigtai/store/OrderPostgreSQLFullBlockStore.java:56` | Include | `blockhash` | `orderresult` BYTEA NOT NULL, `prevblockhash` BYTEA NOT NULL, `spent` boolean NOT NULL, `spenderblockhash` BYTEA, `rewardchainlength` bigint NOT NULL, `chainlength` bigint NOT NULL | `confirmed` boolean NOT NULL (mutable local flag; excluded R18); `inserttime` bigint NOT NULL (writer `record.getTime()`, `OrderPostgreSQLFullBlockStore.java:745`; no in-tree main producer proves block time, so excluded from root) | `blockhash` on `ancestry(C)` with `chainlength <= C.cl`; canonical spent at C (plan A.6). |
| `orders` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:104` | Include | `blockhash`, `collectinghash` | `offercoinvalue` __MONEY__ NOT NULL, `offertokenid` TEXT, `targetcoinvalue` __MONEY__, `targettokenid` TEXT, `side` varchar(255), `beneficiaryaddress` TEXT, `beneficiarypubkey` BYTEA, `validToTime` bigint, `validFromTime` bigint, `orderbasetoken` TEXT, `tokendecimals` int, `price` __MONEY__, `spent` boolean NOT NULL, `spenderblockhash` BYTEA | `confirmed` boolean NOT NULL (mutable local flag; excluded R18) | `blockhash` on `ancestry(C)`; unspent always, spent iff spender on `ancestry(C)` with `spender.cl >= C.cl - W_confirmed`; canonical spent/spender at C (plan A.6). Spent-order pruning is Appendix B. |
| `outputs` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:60` | Include | `hash`, `outputindex`, `blockhash` | `coinvalue` BYTEA NOT NULL, `scriptbytes` BYTEA NOT NULL, `toaddress` varchar(255), `addresstargetable` bigint, `coinbase` boolean, `tokenid` TEXT, `fromaddress` varchar(255), `memo` TEXT, `minimumsign` bigint NOT NULL, `time` bigint, `spent` boolean NOT NULL, `spenderblockhash` BYTEA | `spendpending` boolean NOT NULL, `spendpendingtime` bigint, `spendpendingtxhash` BYTEA (ALTER TABLE in OrderPostgreSQLFullBlockStore), `confirmed` boolean NOT NULL (mutable local flag; excluded R18) | Consensus UTXO fields; pending-spend and local confirmation columns excluded. `blockhash` on `ancestry(C)`; canonical spent/spender at C; spent rows windowed (plan A.6). |
| `outputsmulti` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:87` | Include | `hash`, `outputindex`, `toaddress` | (none; key alone) | none | Multisig output index tied to UTXO state. |
| `paymultisign` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:242` | Include | `orderid` | `tokenid` TEXT NOT NULL, `toaddress` varchar(255) NOT NULL, `blockhash` BYTEA NOT NULL, `amount` BYTEA, `minsignnumber` bigint, `outputHashHex` varchar(255), `outputindex` bigint | none |  |
| `paymultisignaddress` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:252` | Include | ROW_HASH (content-addressed row) | `orderid` varchar(255) NOT NULL, `pubKey` TEXT, `sign` int NOT NULL, `signIndex` int NOT NULL, `signInputData` BYTEA | `id` SERIAL PRIMARY KEY |  |
| `pos_state` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:283` | Include | `service`, `key` | `value` BYTEA | `id` SERIAL PRIMARY KEY, `service_key_md5` UUID NOT NULL | Container; only Include services (A.3/A.7) are copied; Node-local/Derived services are not in the root. Each Include service leaf uses its own A.3/A.8 namespace and domain tag `pos_state:<service>`; the container's `core` namespace is not the leaf namespace. |
| `security_entitlement` | `l1-order-server/src/main/java/net/bigtai/store/OrderPostgreSQLFullBlockStore.java:80` | Include | `actionid`, `addresshash` | `address` TEXT, `amount` BYTEA NOT NULL, `proof` TEXT, `claimed` boolean NOT NULL DEFAULT false, `claimblockhash` BYTEA, `claimtxhash` BYTEA | none |  |
| `security_snapshot` | `l1-order-server/src/main/java/net/bigtai/store/OrderPostgreSQLFullBlockStore.java:68` | Include | `actionid` | `tokenid` TEXT NOT NULL, `recordchainlength` BIGINT NOT NULL, `blockhash` BYTEA, `holdercount` BIGINT NOT NULL, `totalamount` BYTEA NOT NULL, `merkleroot` TEXT NOT NULL, `registrarsignature` TEXT | `createdtime` BIGINT NOT NULL | createdtime is System.currentTimeMillis()/1000 (node-local) and excluded. Permanently carried full-state (R20): no time/chain window; growth in Phase 0.5 baseline. |
| `settings` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:33` | Node-local | n/a (not in root) | n/a | `name` varchar(32) NOT NULL, `settingvalue` BYTEA |  |
| `snapshot_apply_state` | planned (A.10; every `SnapshotImportStore` store) | Node-local | n/a (not in root) | n/a | `store_name` VARCHAR(64) PRIMARY KEY, `applied_snapshot_id` BYTEA NOT NULL, `applied_checkpoint_hash` BYTEA NOT NULL, `applied_checkpoint_chainlength` BIGINT NOT NULL | Store-local applied-floor marker written in the `swapStaged` transaction or local-floor marker update; equals current `snapfloor/floor` identity (`snapshotId=ZERO_HASH` for `floorSource=0`) and reconciled idempotently when no `PREPARED`/`COMMITTED` journal exists (A.10); never root/imported; B24 |
| `snapshot_staging` | planned (A.10; every `SnapshotImportStore` store) | Node-local | n/a (not in root) | n/a | `snapshot_id` BYTEA NOT NULL, `store_name` VARCHAR(64) NOT NULL, `domain` VARCHAR(64) NOT NULL, `row_ordinal` BIGINT NOT NULL, `leaf_key` BYTEA NOT NULL, `leaf_value` BYTEA NOT NULL, `row_hash` BYTEA NOT NULL, PRIMARY KEY (`snapshot_id`, `store_name`, `domain`, `leaf_key`) | Per-store import staging area `(snapshotId, storeName)`; `row_hash` and `stagedHash` per A.10; orphan rows enumerated by `snapshot_id` on recovery; never root/imported; B24 |
| `social_group_members` | `l1-social-server/src/main/java/net/bigtai/l1/social/SocialGroupStore.java:44` | Node-local | n/a (not in root) | n/a | `group_id` VARCHAR(64) NOT NULL, `member_hash` VARCHAR(64) NOT NULL, `member_did` TEXT NOT NULL, `role` VARCHAR(8) NOT NULL DEFAULT 'member', `status` VARCHAR(16) NOT NULL DEFAULT 'active' | Optimistic submission-time admission cache (`SocialGroupStore.apply` `:86-190`), not block-confirmed; node-local. Reset on import; not in root. |
| `social_groups` | `l1-social-server/src/main/java/net/bigtai/l1/social/SocialGroupStore.java:38` | Node-local | n/a (not in root) | n/a | `group_id` VARCHAR(64) PRIMARY KEY, `owner_did` TEXT NOT NULL, `policy` VARCHAR(8) NOT NULL DEFAULT 'open' | Optimistic submission-time admission cache (`SocialGroupStore.apply` `:86-190`), not block-confirmed; node-local. Reset on import; not in root. |
| `spend_index` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:348` | Include | `hash`, `outputindex`, `blockhash`, `confirmingbeacon` | `spenderblockhash` BYTEA NOT NULL, `confirmedchainlength` bigint NOT NULL | none | Same prune predicate as outputs; proves spent/absence and no resurrection. |
| `stake_bond_burns` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:366` | Include | `blockhash`, `txhash`, `outputindex`, `burned_by` | `burned_at` bigint NOT NULL | none |  |
| `stake_bonds` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:325` | Include | `blockhash`, `txhash`, `outputindex` | `pubkey` BYTEA NOT NULL, `amount` bigint NOT NULL, `activated_epoch` bigint NOT NULL DEFAULT -1, `burned_at` bigint DEFAULT NULL, `burned_by` bytea DEFAULT NULL | none |  |
| `stake_deposits` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:303` | Include | `pubkey` | `amount` BIGINT NOT NULL, `withdrawal_credentials` BYTEA, `activated_epoch` BIGINT DEFAULT -1, `slashed` BOOLEAN DEFAULT FALSE, `exiting` BOOLEAN DEFAULT FALSE, `withdrawable_epoch` BIGINT DEFAULT -1, `blockhash` BYTEA, `txhash` BYTEA, `refund_lock` BOOLEAN DEFAULT FALSE, `randao_commitment` BYTEA | `id` SERIAL PRIMARY KEY, `pubkey_md5` UUID NOT NULL | Validator deposit/activation/slash/exit state; id and md5 helper excluded. |
| `subtangle_permission` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:391` | Node-local | n/a (not in root) | n/a | `pubkey` varchar(255) NOT NULL, `userdataPubkey` varchar(255) NOT NULL, `status` varchar(255) NOT NULL | HTTP-managed local permission (`BaseDispatcherController.java:777,791`, `SubtanglePermissionService.java:25-40`), not written by block confirmation; reset/reinitialise on import; not in root. |
| `tokens` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:197` | Include | `blockhash` | `tokenid` TEXT NOT NULL, `tokenindex` bigint NOT NULL, `amount` BYTEA, `tokenname` varchar(100), `description` varchar(5000), `domainname` varchar(100), `signnumber` bigint NOT NULL, `tokentype` int, `tokenstop` boolean, `prevblockhash` BYTEA, `spent` boolean NOT NULL, `spenderblockhash` BYTEA, `tokenkeyvalues` BYTEA, `revoked` boolean, `language` char(2), `classification` varchar(255), `domainpredblockhash` varchar(255) NOT NULL, `decimals` int | `confirmed` boolean NOT NULL (mutable local flag; excluded R18) | `blockhash` on `ancestry(C)`; canonical spent/spender at C (plan A.6). |
| `transactionstatus` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:381` | Node-local | n/a (not in root) | n/a | `txhash` BYTEA NOT NULL, `status` varchar(20) NOT NULL, `blockhash` BYTEA, `chainlength` bigint, `address` varchar(64), `createdtime` bigint NOT NULL, `updatedtime` bigint NOT NULL |  |
| `txreward` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:95` | Include (windowed R15, R20) | `blockhash` | `spent` boolean NOT NULL, `spenderblockhash` BYTEA, `prevblockhash` BYTEA NOT NULL, `chainlength` bigint NOT NULL | `confirmed` boolean NOT NULL (mutable local flag; excluded R18) | Reward/confirmation chain ledger; root/snapshot includes rows on `ancestry(C)`/floor membership with `C.cl - W_confirmed <= chainlength <= C.cl` (R20/A.6); pre-window history is in A.9 `lookback:hdrchain`; canonical spent at C; cleanup B23. |
| `userdata` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:273` | Include | ROW_HASH (content-addressed row) | `blockhash` BYTEA NOT NULL, `dataclassname` varchar(255) NOT NULL, `data` BYTEA NOT NULL, `pubKey` TEXT, `blocktype` bigint | `id` SERIAL PRIMARY KEY | Chain-created user data; serial id excluded and content-hash row key used. |
| `vault` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java:455` | Include | `chainId`, `utxoBlockHash`, `utxoIndex` | `pegInBlockHash` varchar(255), `amount` bigint NOT NULL, `tokenIdHex` TEXT, `ownerAddress` varchar(255), `spent` boolean NOT NULL DEFAULT false | none (spent is canonical at C from confirming release block on `ancestry(C)`) | Bridge vault rows (peg-in/replay/peg-out state). `pegInBlockHash` on `ancestry(C)` at `<= C.cl`; unconfirmed tip-ahead rows excluded; canonical spent at C (plan A.6). |

**Drop and retired names.** `multisignby` and `tipsqueue` appear only in the
legacy `DROP TABLE` list (`DatabaseFullBlockStoreBase.java:102,123`), are not
created by current DDL, and are Drop if ever found. A module table on a chain
where that module is explicitly declared not selected is covered by the signed
module-selection manifest as Drop. No silent absence is allowed.

## `pos_state` services (36)

| Service | Class | Key patterns | Value encoding | Notes |
|---|---|---|---|---|
| `ancckpt` | Derived-recompute | `idx_<beaconHex>`, `fold_<beaconHex>`, `osum_<beaconHex>`, `floor_<checkpointHashHex>` | UTF-8 text index/fold/outcome summary; `floor_` is the R17 `V\|2` terminator record (`AncestryCheckpointIndex.java:39-41,79,87`) | Best-effort cache; write failures debug-skipped, cleared on unwind; never in root. Snapshot import MUST seed the deterministic `floor_<C>` terminator (R17, §5.2) derived from the imported signed lookback state and windowed `brfact` rows; `walkFacts`/`finalityOnAncestry` consume it and stop at `C`, never walking below `C` over missing bodies or pre-window `brfact` rows |
| `brfact` | Include (windowed R15) | `b_<beaconHex>`, `a_<blockHex>`, `xn_<blockHex>`, `xi_<pubkeyHex>:<nonce>:<blockHex>`, `ti_<blockHex>`, `tx_<sha256(identity)>_<blockHex>` | fact/action/nonce text or 32-byte block hash bytes (`BranchFacts.java:42,92-95,101,384,387`) | Consensus branch facts and lifecycle facts. Windowed Include: position is the `blocks` header chainlength of the block hash embedded in the key; root includes only `position >= C.cl - W_confirmed` (Appendix A.4); pre-window rows are not imported and may be deleted (B16) |
| `postx` | Include | `x_<blockHex>`, `b_<beaconHex>_<blockHex>`, `p_<confirmingBeaconHex>_<blockHex>` | kind UTF-8 (`BLOCKTYPE[\|applyEpoch]`); pending = 89-byte binary 3×i64 + 2×32-byte hash + boolean byte (legacy 80 bytes) (`PosTransitionService.java:51,59,725,1103,1349`) | Pending/deferred transitions and `x_` applied markers |
| `valkey` | Derived-recompute | `<hex160(sha256hash160(pubkey))>` | raw ML-DSA validator pubkey bytes (2592) (`ValidatorPubkeyStore.java:36-60`) | Compact-beacon pubkey lookup; rebuilt after import from `stake_deposits` rows on `ancestry(C)` at `<= C.cl`; lazy lookup fallback (`:36-40,57`) and side-branch `rememberStakeKey` writes (`StakeService.java:695-715`) ignored; not in root |
| `ordersettle` | Include | `<beaconHashHex>` (`beacon.toString()`) | concatenated sorted 32-byte reference hashes (`ServiceBaseOrder.java:82,151,200-213`) | Module: orders settlement references |
| `posslash_ev` | Include | `a_<evidenceHex>`, `a_b_<beaconHex>_<evidenceHex>`, `c_<evidenceHex>_<blockHash>`, `v_<pubkeyHex>_<blockHash>` | applied/candidate/validator marker = 32-byte block hash bytes (`StakeService.java:4606-4612,5591-5622,6115-6143`) | Slash evidence ownership/applied markers |
| `posslash` | Include | `<pubkeyHex>` (legacy) and `<pubkeyHex>:<confirmingBeaconHash>` (branch-keyed, preferred; `StakeService.java:4023-4038`) | UTF-8 `<position>:<generation>` (`ledgerValue` `StakeService.java:4041-4044`; legacy parse accepts bare `<position>`, `:2122-2137`) | Earliest slash position ledger. Branch-keyed rows are written for the confirming beacon by `recordSlashConfirmedAt` (`:3027-3039`, call `:3034`) and are what `slashChainlengthOnAncestry` (`:4206-4240`) and `ledgerHasPositionOnAncestry` (`:4261-4292`) read under prefix `<pubkeyHex>:`; in current local code `sawBranchRecord` suppresses the legacy row when any branch row exists on the prefix (`:4236-4238`) regardless of ancestry, while plan A.7 defines the canonical at-C criterion (legacy member only when no **on-ancestry** branch row exists) and requires implementation to canonicalize this check. Plan A.7 defines at-C membership of both key forms; branch rows of an unconfirmed beacon are removed by the unwind path `clearBranchLedgersForBeacon` (`:4077-4100`, B10) |
| `slashout` | Include | `<confirmingAnchorHex>\|<slashingBlockHash>` (or `<slashingBlockHash>`) | UTF-8 pipe-separated outcome fields (`StakeService.java:5343,5425-5445`) | Per-confirming-block slash outcome |
| `slashprogress` | Include | `<confirmingAnchorHex>\|<slashingBlockHash>` (or `<slashingBlockHash>`) | UTF-8 `seized\|penalty\|minted` (`StakeService.java:5979-5998,6032`) | Resume record for deferred slash mint |
| `slash` | Node-local | `attv_<pubkeyHex>_<slot>_<targetEpoch>_<targetCheckpoint>` | UTF-8 pipe-separated serialized AttestationData (`SlashingService.java:48,259-290,315-358`) | Gossip-recorded equivocation vote history for local slashing detection; recorded from every received gossip attestation including stale/conflicting votes (`:952-1047,315-358`); pruned by node-local chain epoch (`PRUNE_LOOKBACK_EPOCHS=20`, `:47,297,336-347`) and capped by `MAX_VOTE_HISTORY=4096` (`:48,352-354`); no on-ancestry owner; never in root/imported; reset on import; cleanup exception B20 |
| `slotmap` | Include | `beacon_<slot>` | 32-byte beacon hash bytes (`ServiceVerifyReward.java:255,413,1293`) | Lookback-scoped per-slot confirmed beacon marker |
| `stakeact` | Include | `<stakeBlockHash>`, `<stakeBlockHash>:<confirmingBeaconHash>` | UTF-8 activation epoch decimal (`StakeService.java:1356-1374,1524,1648-1650`) | Churn-adjusted activation fact |
| `stakeconf` | Include | `<stakeBlockHash>`, `<stakeBlockHash>:<confirmingBeaconHash>` | UTF-8 confirming chainlength decimal (`StakeService.java:1347-1358,1583,1654`) | Per-branch confirmation ledger |
| `pospreimg` | Include | `<hex(blockHash)>` | UTF-8 `slashed\|exiting\|withdrawableEpoch` (`StakeService.java:7505-7547`) | Exact lifecycle pre-image for unwind |
| `withdraw` | Mixed (prefix-split) | Node-local: `cursor`. Include: `rel_<epoch>`, `relb_<branchKey>_<epoch>`, `brel_<pubkeyHex>:<generationHex>:<anchorHash>`, `wrel_<beaconHex>_<pubkeyHex>`, `bondrel_<blockHash>_<txHash>_<index>`, `wep_<beaconHex>_<epoch>` | empty marker, UTF-8 epoch/CSV, `v2\|...` pipe fields, UTF-8 release epoch (`StakeService.java:95-106,2356,3137-3145,7790-8060,8840-8870`) | Include prefixes are lookback-scoped withdrawal/churn release state (plan A.4/A.7). `cursor` is legacy local progress with no main-code writer or caller (`StakeService.java:106,8793-8806`): Node-local, never in root/imported |
| `randao` | Mixed (prefix-split) | Include: `fseed`, `fsep`. Derived-recompute: `withheld_<010d boundaryEpoch>_<pubkeyHex>` | `fseed` 32-byte finalized checkpoint hash; `fsep` UTF-8 epoch; withholding marker UTF-8 `empty`/`invalid` (`RandaoService.java:100-101,143-150,532-534,626-639`) | `fseed`/`fsep` is canonical singleton derived from latest finalized checkpoint on `ancestry(C)` (plan A.7), always materialized; `withheld_*` is diagnostic evidence derived from included boundary attestations, never read by consensus, write failures swallowed at debug (`:626-639`); not in root; rebuilt/reset on import |
| `stake_bonds` | Node-local | `seeded_at_epoch` | UTF-8 `1` (`StakeService.java:2141-2142,2157-2193`) | Local bond-set migration marker written as `1` after a node-local scan of stored STAKE blocks; not an activation epoch value; never in root/imported; reset on import (scan re-runs). Distinct from the `stake_bonds` SQL table (Include) |
| `bridge_confirm` | Include | `c\|<beaconHex>`, `cs2\|<beaconHex>`, legacy `cs\|<beaconHex>` | binary framed int/count/32-byte hashes (`BridgeLightClientCommitments.java:54-69,285-305,405-432`) | Confirmed-reference delta and cumulative snapshot |
| `consensusinvalid` | Node-local | `<blockHash>\|<prevRewardHash>\|<chainlength>` (or DAG fallback `<blockHash>\|<prevBlockHash>\|<prevBranchBlockHash>\|<height>`) | UTF-8 `wire=<artifactKey>;reason=<reason>` (`BlockStoreService.java:1196,1206-1268`) | Durable exact-context verdict cache for invalid blocks, matching `reject` (`:1191,1341-1376`); invalid block is never on any confirmed ancestry so no R18 owner exists; deterministic revalidation still rejects; never in root/imported; cleanup/retention exception B22 |
| `posexit` | Include | `<pubkeyHex>` (legacy) and `<pubkeyHex>:<confirmingBeaconHash>` (branch-keyed, preferred; `StakeService.java:4023-4038`) | UTF-8 `<position>:<generation>` (`ledgerValue` `StakeService.java:4041-4044`; legacy parse accepts bare `<position>`, `:2122-2137`) | Earliest exit position ledger. Branch-keyed rows are written for the confirming beacon by `recordExitConfirmedAt` (`:3042-3068`, call `:3066`) and are what `ledgerHasPositionOnAncestry` (`:4261-4292`) reads under prefix `<pubkeyHex>:`; in current local code `sawBranchRecord` suppresses the legacy row when any branch row exists on the prefix (`:4290-4292`) regardless of ancestry, while plan A.7 defines the canonical at-C criterion (legacy member only when no **on-ancestry** branch row exists) and requires implementation to canonicalize this check. Plan A.7 defines at-C membership of both key forms; branch rows of an unconfirmed beacon are removed by the unwind path `clearBranchLedgersForBeacon` (`:4077-4100`, B10) |
| `exitnonce` | Include | `<pubkeyHex>:<nonce>` | 32-byte block hash bytes (`StakeService.java:295,7608,7704`) | Per-validator exit nonce binding |
| `casper` | Node-local | `ckpt_<epoch>`, `vote_<vkey>`, `src_<vkey>`, `tgt_<vkey>`, `beacon_<vkey>`, `evotes_<vkey>`, `eq_<010d epoch>_<vkey>`, `ceq_<010d epoch>_[<anchor>_]<vkey>`, `jstate_<epoch>_<freeze>` | UTF-8 checkpoint `hash,justified,finalized`; BigInteger slot bytes; 32-byte hashes; UTF-8 `epoch:target:source;...`; UTF-8 `chain` marker; UTF-8 justification `freeze,csv` (`CasperService.java:752,1993-2002,2272,2315-2331,5580-5595`) | Finality/justification/equivocation **caches only; never in the root**. `vote_`/`src_`/`tgt_`/`beacon_` are first-seen gossip (`CasperService.java:1993-2002`), `evotes_` is persisted from node-local maps with local finality floor (`:2252-2272`, reload `:238-254`), `eq_` is gossip evidence (`:2407-2445`), `ckpt_`/`ceq_`/`jstate_` are best-effort derived caches (`:752,7696,2481-2520,5580-5595`). Nodes at different finality/gossip/restart stages differ. Reset on import; rebuild `ckpt_`/`ceq_`/`jstate_` from canonical `lookback` entries; gossip prefixes repopulate live. Cleanup is node-local (B8/B8a/B8b/B14/B18/B19), not a root boundary. |
| `leak` | Mixed (prefix-split) | Node-local: `pending_<epoch>`. Include (windowed R15): `leakb_<epoch>`, `owner_<boundaryHash>`, `delta_<epoch>_<pubkey>`, `done_<epoch>_<pubkey>`, `revert_<...>`, `brevert_<epoch>_<pubkey>`, `base_<epoch>_<boundaryHash>`, `baseupto_<epoch>_<boundaryHash>`, `applied_epoch_<epoch>`, `cover_<epoch>`, `fstate_<epoch>_<freeze>`, `leakburn_<blockHash>_<txHash>_<index>` | boundary hash 32 bytes; markers `{1}`; UTF-8 epochs/fields; leak record binary `encodeLeakRecord`; UTF-8 `pubkey\|amount\|position` (`CasperService.java:3605-3650,3776-3985,4005-4085,4495-4505,6483-6492`) | Include keys are in-flight inactivity leak state (plan A.4/A.7); `pending_<epoch>` is a Node-local deferral marker (`CasperService.java:3859-3869` write, `:3788,3882,3995,6935` delete), never in root/imported; cleanup exception B21 |
| `refout` | Include | `sum\|<beaconHex>`, `<beaconHex>\|<W\|L>\|<keyHash>\|<blockHash>` | framed UTF-8 summary `B\|1\n...E\|<sha256>\n`; 32-byte block hash (`ReferenceVerdicts.java:617-627,940-970,1018-1026`) | Branch-indexed deterministic reference outcomes |
| `payoutscan` | Derived-recompute | `<chainId>:<startResultHash>:<contractid>:<beneficiaryLower>` | 32-byte cursor hash (ZERO_HASH = complete) or absent (`PredictionContractExecutor.java:1611-1636`) | Payout scan progress cursor; rebuildable from included contract events; never in root |
| `reject` | Node-local | `<hex(sha256.twice(wireBytes))>` | UTF-8 reason (`BlockStoreService.java:1191,1198,1346-1373`) | Exact-wire admission rejection cache; deterministic revalidation still rejects |
| `genseed` | Include | `<stakeBlockHash>`, `p_<pubkeyHex>` | UTF-8 seed amount; UTF-8 `<amount>\|<stakeBlockHash>` (`StakeService.java:453-467`) | Genesis seed replacement state |
| `duty` | Node-local | `proposed_slot`, `attested`, `attestation_guard_<sha256(pubkey)>`, `bridge_sidecar_<sha256(pubkey)>_<chainIdHex>_<targetEpoch>`, `snapshot_vote_<sha256(pubkey)>_<epoch>` | UTF-8 slot/text; JSON AttestationData; UTF-8 bridge digest (`ValidatorDutyService.java:215-295,562,604-686,1217-1232`); `snapshot_vote_*` A.12 guard record | Validator-local slashing-protection guard; **not in root, never carried in a snapshot**. Reset on import; a validator using key K reconstructs K's chain-visible history from committed lookback or fails closed requiring a per-validator out-of-band guard import for K only (local, logged, never FSS/root). `snapshot_vote_<sha256(pubkey)>_<epoch>` is the R25/A.12 atomic one-digest-per-checkpoint guard. |
| `posvalidators` | Include | canonical `validators_<epoch>_<boundaryBeacon>_chain` only; shared `validators_<epoch>` and legacy `validators_<epoch>_<boundaryBeacon>` excluded (R27) | UTF-8 `;`-joined `pubkeyHex:amount:blockHashHex:randaoCommitmentHex:leaseEndEpoch` (`SlotService.java:982-988,1056-1075,1182-1191`) | Lookback-scoped election validator snapshots; canonical on-ancestry boundary `_chain` only; shared/legacy/sibling rows excluded, missing canonical `_chain` defers |
| `pos` | Mixed (prefix-split) | Node-local: `slotsight_<slot>`, `usedslot_<slot>` (legacy/pruned range). Include: `issuedlock_<lockKey>`, `issuedlockinfo_<lockKey>`, `bridgeburn_<burnKey>` (bridge replay state) | Node-local: UTF-8 comma-joined block hash hex sightings (`StakeService.java:4947-4970`; `SlotService.java:2303-2304`). Include: 32-byte block hash / pipe-fields (`L1CrosstangleHandler.java:80-88,439-487,657-699`) | `slotsight_` is a local proposal-sighting registry (evidence only, never reorged; excluded from root, reset on import); `usedslot_` has no current main writer (legacy Node-local). Bridge prefixes are chain-derived confirmed replay state written on confirm/rolled back on unconfirm and Include full-state under R18. |
| `attestation` | Node-local | `att_<020d slot>_<pubkeyHex>` | JSON AttestationData (`CasperService.java:2691-2720`) | Gossip receive cache persisted on accept (`CasperService.java:2717-2722`) and pruned by wall clock (`SlotService.java:2339-2355`); node subsets differ. **Never in root and not carried by a snapshot**; reset on import; cleanup is node-local (B7a). |
| `fee` | Include | `<chainId>` | BigInteger.toByteArray() of chain fee surplus (`BlockSaveService.java:500-505`) | Consensus fee accounting state |
| `genesis` | Derived-recompute | `validators_digest` | UTF-8 genesis-validator-set digest (`GenesisValidatorSeeds.java:157,190,242`) | Validated against configured seeds at startup |
| `chainlen` | Derived-recompute | `cl_<chainlength>` | 32-byte beacon hash marker (`ServiceVerifyReward.java:538-541,1301-1302`) | One-confirmed-beacon-per-chainlength marker; rebuilt from headers/lookback |
| `snapfloor` | Node-local | `floor`, `journal`, `membership`, `mtree_<moduleName>`, `hdranchain_<anchorChainlength>` (planned; R24/A.10) | `SnapshotFloor` / `ImportJournal` / `FloorMembership` / compact leaf-only `FloorMembershipImage` (O(N), `imageBytes`, no node image) / `HeaderChainAnchor` canonical bytes (A.10) | Authoritative selector/R21 floor metadata (`floor`), cross-store import journal (`journal`), R21 floor-membership index (`membership` + compact `mtree_<moduleName>`, written atomically with `floor`) and durable B23 header-chain anchors (`hdranchain_<n>`, written before header/`txreward` deletion); conditional `floorSource` values per A.10; never in root/imported; `floor`/`membership`/`mtree_<module>`/`hdranchain_<anchorChainlength>` are never cleared by a failed or discarded pre-`COMMITTED` import or by time cleanup, are replaced atomically (old `floor_<old>` terminator removed) only by a strictly higher verified floor, and are cleared only by operator full-DB reset; local-floor marker reconciliation per A.10; B24; NB: separate from `prune` (`BlockPruneService` body floor) |
| `prune` | Node-local | `blocks` | 8-byte big-endian chainlength floor (`BlockPruneService.java:34-35,146,188-191`) | Block-body prune floor carried in snapshot header; separate from `snapfloor/floor` and not in state root |

## Synthetic module entries (7)

These entries are not `pos_state` services and not SQL tables; they are in the
A.8 map and A.13 coverage manifest exactly once (each has one namespace, module,
domain tag and class):

| Entry | Class | Namespace / module | Domain tag | Encoding |
|---|---|---|---|---|
| `validator:leaf` | Include | `validator` / `validator` | `validator-module` | A.5 leaf (`keyBytes=pubkey`, `valueBytes=u32(len(wb))\|\|wb\|\|u64(activationIndex)`) |
| `lookback:ckpt` | Include | `lookback` / `lookback` | `lookback:ckpt` | A.9 (windowed R15) |
| `lookback:just` | Include | `lookback` / `lookback` | `lookback:just` | A.9 (windowed R15) |
| `lookback:eq` | Include | `lookback` / `lookback` | `lookback:eq` | A.9 (windowed R15) |
| `lookback:finality` | Include | `lookback` / `lookback` | `lookback:finality` | A.9 (full-state singleton) |
| `lookback:hdrchain` | Include | `lookback` / `lookback` | `lookback:hdrchain` | A.9 (full-state singleton; R20 header anchor) |
| `manifest:<module>` | Include (artifact metadata) | `manifest:<module>` / `<module>` | `manifest:<module>` | A.11 manifest chunk leaf |

A.8 totals: **49 tables + 36 services + 7 synthetic entries = 92 unique
entries**, 0 missing, 0 extra, 0 duplicates. Namespace/module map: core tables
and services use `core`; bridge tables/services use `bridge`; module tables use
`module:<name>`; validator service data uses `validator`; lookback entries use
`lookback`; manifest leaves use `manifest:<module>`; per-service leaves use
domain `pos_state:<service>` (table leaves use their table name). The full
92-row namespace/module/domain map is plan Appendix A.8.

## Class counts

- tables: Derived-recompute: 4, Include: 27, Node-local: 16
- services: Derived-recompute: 5, Include: 18, Node-local: 9 (8 baseline + planned `snapfloor`), Mixed (prefix-split): 4

Total: 49 tables (4 + 27 + 18) and 36 services (5 + 18 + 9 + 4; 35 baseline + `snapfloor`), plus **86 kind-4 `<service>/<prefix>` entries** (one per A.8 service prefix; concrete non-Mixed class and non-mixed windowPolicy; Mixed per-prefix table in plan A.13) and 7 synthetic entries.
`pos` is Mixed (`slotsight_`/`usedslot_` Node-local; `issuedlock_`/
`issuedlockinfo_`/`bridgeburn_` Include); `randao` is Mixed (`fseed`/`fsep`
Include; `withheld_*` Derived-recompute); `leak` is Mixed (`pending_*`
Node-local; remaining keys Include windowed R15). Tenth-pass
reclassifications/updates: `snapfloor` added as planned Node-local service;
`posvalidators` canonical `_chain`; `duty` snapshot-vote guard. Seventh-pass
reclassifications: `valkey` → Derived-recompute; `slash`, `consensusinvalid`,
the `stake_bonds` service and `withdraw/cursor` → Node-local. Earlier:
`attestation_votes`, `social_groups`, `social_group_members`,
`subtangle_permission` → Node-local; `casper`, `attestation`, `duty` →
Node-local; `pos` → Mixed.

## Root window at checkpoint C (R15)

All constants are protocol constants (not local retention config or wall
clock): `W_confirmed = FINALITY_WALK_STEPS + ATTESTATION_LOOKBACK_EPOCHS *
slotsPerEpoch + PRUNE_KEEP_MARGIN` (= 4688 at 8 slots); `W_epoch =
ATTESTATION_LOOKBACK_EPOCHS + BOOTSTRAP_FINALITY_LAG_EPOCHS + 1` (= 15);
`W_slot = W_epoch * slotsPerEpoch` (= 120 at 8 slots); `E_chain(C) =
C.checkpointEpoch`; `E_slot(C) = C.checkpointSlot / slotsPerEpoch`; `C.cl =
C.checkpointChainlength`; `C.slot = C.checkpointSlot`.

The root at `C` includes a windowed row iff R18 (owner block on `ancestry(C)` at `<= C.cl`, no unconfirmed/orphan/side-branch rows, canonical mutable fields; plan A.6/A.7) and the window predicate are true; cleanup deletes only rows for which both are false. Node-local services (`casper`, `attestation`, `duty`, `slash`, `consensusinvalid`, `stake_bonds` service, `snapfloor`, `prune`, `pos` `slotsight_`/`usedslot_`, `leak` `pending_*`, `withdraw` `cursor`, `reject`) and Derived-recompute services (`valkey`, `randao` `withheld_*`, `ancckpt`, `payoutscan`, `genesis`, `chainlen`) are excluded from the root and have no window row; their cleanup is an explicit Node-local exception (B7a/B8*/B14/B18/B19/B20/B21/B22). `pos` bridge prefixes (`issuedlock_`, `issuedlockinfo_`, `bridgeburn_`) and `randao` `fseed`/`fsep` are full-state Include under R18/A.7. Every Include entry not listed below is full-state under R18.

| Table / service | Position function | Root window at C | Cleanup bound / exception |
|---|---|---|---|
| `outputs` (spent rows) | spender block chainlength | unspent always; spent iff `spender.cl >= C.cl - W_confirmed` | delete spent `< C.cl - W_confirmed`; never unspent |
| `spend_index` | spender block chainlength / `confirmedchainlength` | `confirmedchainlength >= C.cl - W_confirmed` | same predicate as spent `outputs`; one transaction (B3) |
| `orders` (spent rows) | spender block chainlength | unspent always; spent iff `spender.cl >= C.cl - W_confirmed` | delete spent `< C.cl - W_confirmed`; never unspent |
| `brfact` | key block header chainlength; key block on `ancestry(C)` <= `C.cl` | `header.chainlength >= C.cl - W_confirmed` | delete below `C.cl - W_confirmed` only after a verified fold/`floor_<C>` covers the range (B16); never import pre-window rows; missing header = defer/keep |
| `blocks` (headers) | key block on `ancestry(C)`/floor membership at `<= C.cl` | `C.cl - W_confirmed <= chainlength <= C.cl`; pre-window history in A.9 `lookback:hdrchain` | delete below `C.cl - W_confirmed` only after `lookback:hdrchain`/fold and the durable `snapfloor/hdranchain_<max(0,C.cl-W_confirmed)-1>` record cover range (B23); never delete anchor; missing header/anchor = defer/keep |
| `txreward` | key block on `ancestry(C)`/floor membership at `<= C.cl`; `prevblockhash` previous member | `C.cl - W_confirmed <= chainlength <= C.cl`; pre-window history in `lookback:hdrchain` | delete below `C.cl - W_confirmed` using same predicate and durable `snapfloor/hdranchain_<n>` anchor (B23); never above boundary; missing header/anchor = defer/keep |
| `lookback` (`lookback:ckpt`/`just`/`eq`/`finality`/`hdrchain`) | canonical `ancestry(C)` epoch/header derivation (A.9) | epoch entries `>= E_chain(C) - W_epoch`; `finality`/`hdrchain` singleton full-state with `hdrchain` anchor `max(0,C.cl-W_confirmed)-1` | canonical derived leaves; never local `casper` caches; no time cleanup; missing/mismatch defers |
| `posvalidators` | canonical epoch-boundary beacon on `ancestry(C)` | canonical `validators_<epoch>_<boundaryBeacon>_chain` only, `epoch >= E_slot(C) - W_epoch`; shared/legacy/sibling excluded | delete canonical rows `< E_slot(C) - W_epoch`; missing canonical `_chain` defers |
| `slotmap` | slot from key; beacon on `ancestry(C)` | `slot >= C.slot - W_slot` | delete `< C.slot - W_slot` |
| `withdraw` (`rel_`, `relb_`, `wep_`, `brel_`, `wrel_`, `bondrel_`) | chain epoch or block/beacon chainlength; branch/block key on `ancestry(C)` | epoch `>= E_chain(C) - W_epoch` or block chainlength `>= C.cl - W_confirmed` | delete below the same boundary; `cursor` is Node-local legacy (never in root/imported; no cleanup path) |
| `leak` (epoch keys and block-keyed `owner_<boundaryHash>`/`leakburn_<blockHash>_<txHash>_<index>`; `pending_<epoch>` is Node-local) | epoch key chain epoch; block-keyed `owner_`/`leakburn_` = key block header chainlength (not the `owner_` value epoch), key block on `ancestry(C)` | epoch `>= E_chain(C) - W_epoch`; block-keyed `header.chainlength >= C.cl - W_confirmed` | delete epoch keys below `E_chain(C) - W_epoch`; delete block-keyed `owner_` and `leakburn_` below `C.cl - W_confirmed` (B15; current code never deletes `leakburn_` and treats `owner_` by value epoch); EXCEPT `delta_*` retained locally (still root-filtered) and `pending_*`/basis while pending (Node-local, B21); missing header = keep/defer |

A.8 `Window policy` labels match this table exactly: `outputs`/`orders` are
`partial-window` (unspent always, spent R15-windowed; A.13 code 5), while
`spend_index`, `posvalidators`, `slotmap`, `blocks`, `txreward` and `brfact`
are `R15-windowed`; no A.8 `full-state` entry appears in this window table
(R6/A.8 consistency check 6). `matching` is full-state while
`prunedPriceTicker` stays disabled (B4).
`blocks` headers and `txreward` are windowed Include under R20 (`chainlength >=
C.cl - W_confirmed`) with pre-window header history committed by the A.9
`lookback:hdrchain` (`hdrchain_anchor`) singleton; `userdata`, `evm_receipt`,
`security_snapshot`, `anchor` and `stake_bond_burns` are permanently carried
full-state (no time/chain window; growth measured in Phase 0.5 baseline).
`blocks.slot` is deterministic header data (R27). Include `pos_state` canonical membership and
singleton rules (plan A.7): `fee` and `randao` `fseed`/`fsep` are canonical
singletons computed from `ancestry(C)` and always materialized; `posslash`,
`posexit` locate legacy `<pubkeyHex>` rows from the value chainlength mapped to an
on-ancestry slash/exit block and branch `<pubkeyHex>:<confirmingBeaconHash>` rows
from the confirming beacon on `ancestry(C)` plus the confirmed slash/exit
position and the on-ancestry generation (plan A.7). The legacy `<pubkeyHex>` row
is a member only when the pubkey has no **on-ancestry** branch-keyed row; an
off-ancestry/sibling-branch row must not suppress it. Current local
`sawBranchRecord` in `slashChainlengthOnAncestry`/`ledgerHasPositionOnAncestry`
(`StakeService.java:4217,4236-4238,4271,4290-4292`) is set for any prefix row
and must be canonicalized to the on-ancestry criterion during implementation;
`posslash_ev`, `genseed`, `exitnonce` use block
hashes in key/value on `ancestry(C)`; `pos` bridge prefixes use the confirming
L1 block hash stored in the value; `leak` `pending_*` and `withdraw` `cursor`
are Node-local and not rooted.

Validator module leaf (R16, Appendix A.5): `modules["validator"].root` is the
SMT root (namespace `validator`) over the active set sorted by raw pubkey:
`keyBytes = pubkey` (2592 bytes), `valueBytes = u32(len(wb)) || wb ||
u64(activationIndex)` with `wb = weight.toByteArray()`, empty root
`SHA256("BIGT-SMT-EMPTY-V1")`. `BridgeValidatorSetCommitment` is a different
commitment and is not accepted. Golden vector: weight=1000, activationIndex=7
-> value bytes `00 00 00 02 03 e8 00 00 00 00 00 00 00 07`.

Checks run (AC4): table names extracted from every `CREATE TABLE` and
`ALTER TABLE ... ADD COLUMN` in the main store modules compare equal to the
49 names above (47 baseline + planned `snapshot_staging`/`snapshot_apply_state`);
service names derived from `pos_state` service constants and
literal first arguments compare equal to the 36 names above (35 baseline +
`snapfloor`); A.8 has 49 table + 36 service + 7 synthetic entries = 92 unique
entries and no duplicates; the coverage-manifest byte fixtures (A 432, B 645,
C 1260 bytes) and golden digests match A.13; every A.8 service prefix has
exactly one kind-4 entry (86 total) with a concrete non-Mixed class and
non-mixed window policy.
