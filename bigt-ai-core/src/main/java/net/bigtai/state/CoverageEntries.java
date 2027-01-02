package net.bigtai.state;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The complete Appendix A.8 state-coverage map (tables, services, synthetic
 * entries) and its derived A.13 kind-4 prefix entries.
 *
 * <p>Generated from plan/consensus-state-snapshot-history-compaction.md
 * Appendix A.2/A.8. Every name appears exactly once and every entry carries
 * exactly one namespace, module and domain tag. A modification here without a
 * matching plan revision fails the A.13 golden vector tests.</p>
 */
public final class CoverageEntries {

    private CoverageEntries() {
    }

    /** One A.8 base entry with its A.2 column classification. */
    public record Base(int kind, String name, int classCode, String namespace, String module,
            String domainTag, int windowPolicy, String keyEncoding, String valueEncoding,
            String atCPredicate, List<String> keyColumns, List<String> includedColumns,
            List<String> excludedColumns, List<String> prefixes) {
    }

    private static Base b(int kind, String name, int classCode, String namespace, String module,
            String domainTag, int windowPolicy, String keyEncoding, String valueEncoding,
            String atCPredicate, List<String> keyColumns, List<String> includedColumns,
            List<String> excludedColumns, List<String> prefixes) {
        return new Base(kind, name, classCode, namespace, module, domainTag, windowPolicy,
                keyEncoding, valueEncoding, atCPredicate, keyColumns, includedColumns,
                excludedColumns, prefixes);
    }

    /** All base entries in plan order (49 tables, 36 services, 7 synthetic). */
    public static List<Base> baseEntries() {
        return List.of(
            b(1, "access_grant", 3, "core", "core", "access_grant", 2, "none", "none", "A.3", List.of(), List.of(), List.of("address", "createTime"), List.of()),
            b(1, "access_permission", 3, "core", "core", "access_permission", 2, "none", "none", "A.3", List.of(), List.of(), List.of("accessToken", "pubKey", "refreshTime"), List.of()),
            b(1, "accountBalance", 2, "core", "core", "accountBalance", 2, "none", "none", "A.3", List.of(), List.of(), List.of("id", "address", "tokenid", "coinvalue", "time", "lastblockhash", "address_tokenid_md5"), List.of()),
            b(1, "actionadmission", 3, "module:orders", "orders", "actionadmission", 2, "none", "none", "A.3", List.of(), List.of(), List.of("txhash", "owner", "inserttime", "blockhash"), List.of()),
            b(1, "anchor", 1, "bridge", "bridge", "anchor", 0, "A.1", "A.1", "A.6", List.of("blockHash"), List.of("chainId", "eventId", "l1RewardHeadHash", "l1Height", "confirmedRoot", "signatureHex", "signatureHexList", "spvProofHex", "burnJson"), List.of("confirmed", "R18"), List.of()),
            b(1, "attestation_votes", 3, "core", "core", "attestation_votes", 2, "none", "none", "A.3", List.of(), List.of(), List.of("blockhash", "pubkey", "weight", "slot", "id", "inserted", "pubkey_blockhash_md5"), List.of()),
            b(1, "batchblock", 3, "core", "core", "batchblock", 2, "none", "none", "A.3", List.of(), List.of(), List.of("hash", "block", "inserttime"), List.of()),
            b(1, "blocks", 1, "core", "core", "blocks", 1, "A.1 + A.4", "A.1", "A.6/A.4/R27", List.of("hash"), List.of("height", "prevblockhash", "prevbranchblockhash", "blocktype", "chainlength", "confirmingbeacon", "slot"), List.of("block", "chainlengthlastupdate", "confirmed", "solid", "inserttime"), List.of()),
            b(1, "chainblockqueue", 3, "core", "core", "chainblockqueue", 2, "none", "none", "A.3", List.of(), List.of(), List.of("hash", "block", "chainlength", "orphan", "inserttime", "parent", "source", "qpriority"), List.of()),
            b(1, "contractevent", 1, "module:contract", "contract", "contractevent", 0, "A.1", "A.1", "A.6", List.of("blockhash", "collectinghash"), List.of("contracttokenid", "targetcoinvalue", "targettokenid", "beneficiaryaddress", "spent", "spenderblockhash"), List.of("confirmed"), List.of()),
            b(1, "contracteventcancel", 1, "module:contract", "contract", "contracteventcancel", 0, "A.1", "A.1", "A.6", List.of("blockhash"), List.of("eventblockhash", "spent", "spenderblockhash", "time"), List.of("confirmed"), List.of()),
            b(1, "contractresult", 1, "module:contract", "contract", "contractresult", 0, "A.1", "A.1", "A.6", List.of("blockhash"), List.of("contracttokenid", "contractresult", "prevblockhash", "spent", "spenderblockhash", "rewardchainlength", "chainlength", "inserttime"), List.of("confirmed"), List.of()),
            b(1, "evm_receipt", 1, "module:contract", "contract", "evm_receipt", 0, "A.1", "A.1", "A.6", List.of("blockhash"), List.of("contracttokenid", "receipt"), List.of("inserttime", "ContractStoreBase.java:311", "excluded"), List.of()),
            b(1, "lockobject", 3, "core", "core", "lockobject", 2, "none", "none", "A.3", List.of(), List.of(), List.of("lockobjectid", "locktime"), List.of()),
            b(1, "matching", 1, "module:orders", "orders", "matching", 0, "A.1+ROW_HASH", "A.1", "A.6", List.of("txhash", "tokenid", "basetokenid", "price", "executedQuantity", "inserttime", "blockhash", "chainlength"), List.of("txhash", "tokenid", "basetokenid", "price", "executedQuantity", "inserttime", "blockhash", "chainlength"), List.of("id"), List.of()),
            b(1, "matchingdaily", 2, "module:orders", "orders", "matchingdaily", 2, "none", "none", "A.3", List.of(), List.of(), List.of("id", "matchday", "tokenid", "basetokenid", "avgprice", "totalQuantity", "highprice", "lowprice", "open", "close", "matchinterval", "inserttime"), List.of()),
            b(1, "matchinglast", 2, "module:orders", "orders", "matchinglast", 2, "none", "none", "A.3", List.of(), List.of(), List.of("id", "txhash", "tokenid", "basetokenid", "price", "executedQuantity", "inserttime", "token_basetoken_md5"), List.of()),
            b(1, "matchinglastday", 2, "module:orders", "orders", "matchinglastday", 2, "none", "none", "A.3", List.of(), List.of(), List.of("txhash", "tokenid", "basetokenid", "price", "executedQuantity", "inserttime"), List.of()),
            b(1, "multisign", 1, "module:payment", "payment", "multisign", 0, "A.1", "A.1", "A.6", List.of("id"), List.of("tokenid", "tokenindex", "address", "blockhash", "sign"), List.of(), List.of()),
            b(1, "multisignaddress", 1, "module:payment", "payment", "multisignaddress", 0, "A.1+ROW_HASH", "A.1", "A.6", List.of("blockhash", "tokenid", "address", "pubKeyHex", "posIndex", "tokenHolder"), List.of("blockhash", "tokenid", "address", "pubKeyHex", "posIndex", "tokenHolder"), List.of("id"), List.of()),
            b(1, "myserverblocks", 3, "core", "core", "myserverblocks", 2, "none", "none", "A.3", List.of(), List.of(), List.of("prevhash", "hash", "inserttime"), List.of()),
            b(1, "notification_delivery", 3, "module:notification", "notification", "notification_delivery", 2, "none", "none", "A.3", List.of(), List.of(), List.of("id", "subscriptionid", "txhash", "eventid", "event", "payload", "state", "attempts", "nextattempt", "lasterror", "createdtime", "deliveredtime", "claimedat", "claimedby"), List.of()),
            b(1, "notification_nonce", 3, "module:notification", "notification", "notification_nonce", 2, "none", "none", "A.3", List.of(), List.of(), List.of("nonce", "createdtime"), List.of()),
            b(1, "notification_subscription", 3, "module:notification", "notification", "notification_subscription", 2, "none", "none", "A.3", List.of(), List.of(), List.of("id", "address", "txhash", "tokenid", "callbackurl", "event", "finality", "active", "consecutivefailures", "createdtime", "lastsuccesstime", "lastscannedtime", "cursorchainlength", "cursorhash", "pubkey"), List.of()),
            b(1, "ordercancel", 1, "module:orders", "orders", "ordercancel", 0, "A.1", "A.1", "A.6", List.of("blockhash"), List.of("orderblockhash", "spent", "spenderblockhash", "time"), List.of("confirmed"), List.of()),
            b(1, "orderresult", 1, "module:orders", "orders", "orderresult", 0, "A.1", "A.1", "A.6", List.of("blockhash"), List.of("orderresult", "prevblockhash", "spent", "spenderblockhash", "rewardchainlength", "chainlength"), List.of("confirmed", "OrderPostgreSQLFullBlockStore.java:745", "so"), List.of()),
            b(1, "orders", 1, "module:orders", "orders", "orders", 5, "A.1", "A.1", "A.6", List.of("blockhash", "collectinghash"), List.of("offercoinvalue", "offertokenid", "targetcoinvalue", "targettokenid", "side", "beneficiaryaddress", "beneficiarypubkey", "validToTime", "validFromTime", "orderbasetoken", "tokendecimals", "price", "spent", "spenderblockhash"), List.of("confirmed"), List.of()),
            b(1, "outputs", 1, "core", "core", "outputs", 5, "A.1", "A.1", "A.6", List.of("hash", "outputindex", "blockhash"), List.of("coinvalue", "scriptbytes", "toaddress", "addresstargetable", "coinbase", "tokenid", "fromaddress", "memo", "minimumsign", "time", "spent", "spenderblockhash"), List.of("spendpending", "spendpendingtime", "spendpendingtxhash", "confirmed"), List.of()),
            b(1, "outputsmulti", 1, "module:payment", "payment", "outputsmulti", 0, "A.1", "A.1", "A.6", List.of("hash", "outputindex", "toaddress"), List.of(), List.of(), List.of()),
            b(1, "paymultisign", 1, "module:payment", "payment", "paymultisign", 0, "A.1", "A.1", "A.6", List.of("orderid"), List.of("tokenid", "toaddress", "blockhash", "amount", "minsignnumber", "outputHashHex", "outputindex"), List.of(), List.of()),
            b(1, "paymultisignaddress", 1, "module:payment", "payment", "paymultisignaddress", 0, "A.1+ROW_HASH", "A.1", "A.6", List.of("orderid", "pubKey", "sign", "signIndex", "signInputData"), List.of("orderid", "pubKey", "sign", "signIndex", "signInputData"), List.of("id"), List.of()),
            b(1, "pos_state", 1, "core", "core", "pos_state", 3, "A.1/A.3 + A.7", "A.1/A.3", "A.3/A.7 (per service)", List.of("service", "key"), List.of("value"), List.of("id", "service_key_md5"), List.of()),
            b(1, "security_entitlement", 1, "module:security", "security", "security_entitlement", 0, "A.1", "A.1", "A.6", List.of("actionid", "addresshash"), List.of("address", "amount", "proof", "claimed", "claimblockhash", "claimtxhash"), List.of(), List.of()),
            b(1, "security_snapshot", 1, "module:security", "security", "security_snapshot", 0, "A.1", "A.1", "A.6", List.of("actionid"), List.of("tokenid", "recordchainlength", "blockhash", "holdercount", "totalamount", "merkleroot", "registrarsignature"), List.of("createdtime"), List.of()),
            b(1, "settings", 3, "core", "core", "settings", 2, "none", "none", "A.3", List.of(), List.of(), List.of("name", "settingvalue"), List.of()),
            b(1, "snapshot_apply_state", 3, "core", "core", "snapshot_apply_state", 2, "none", "none", "A.10/A.3", List.of(), List.of(), List.of("store_name", "applied_snapshot_id", "applied_checkpoint_hash", "applied_checkpoint_chainlength"), List.of()),
            b(1, "snapshot_staging", 3, "core", "core", "snapshot_staging", 2, "none", "none", "A.10/A.3", List.of(), List.of(), List.of("snapshot_id", "store_name", "domain", "row_ordinal", "leaf_key", "leaf_value", "row_hash", "PRIMARY"), List.of()),
            b(1, "social_group_members", 2, "module:social", "social", "social_group_members", 2, "none", "none", "A.3", List.of(), List.of(), List.of("group_id", "member_hash", "member_did", "role", "status"), List.of()),
            b(1, "social_group_ops", 1, "module:social", "social", "social_group_ops", 0, "A.1", "A.1", "A.6", List.of("blockhash", "txindex"), List.of("chainlength", "op_type", "from_did", "to_ref", "group_id", "policy"), List.of(), List.of()),
            b(1, "social_group_projection", 3, "module:social", "social", "social_group_projection", 2, "none", "none", "A.3", List.of(), List.of(), List.of("id", "ops_count", "ops_chainlength_sum", "ops_txindex_sum"), List.of()),
            b(1, "social_groups", 2, "module:social", "social", "social_groups", 2, "none", "none", "A.3", List.of(), List.of(), List.of("group_id", "owner_did", "policy"), List.of()),
            b(1, "spend_index", 1, "core", "core", "spend_index", 1, "A.1", "A.1", "A.6", List.of("hash", "outputindex", "blockhash", "confirmingbeacon"), List.of("spenderblockhash", "confirmedchainlength"), List.of(), List.of()),
            b(1, "stake_bond_burns", 1, "stake", "stake", "stake_bond_burns", 0, "A.1", "A.1", "A.6", List.of("blockhash", "txhash", "outputindex", "burned_by"), List.of("burned_at"), List.of(), List.of()),
            b(1, "stake_bonds", 1, "stake", "stake", "stake_bonds", 0, "A.1", "A.1", "A.6", List.of("blockhash", "txhash", "outputindex"), List.of("pubkey", "amount", "activated_epoch", "burned_at", "burned_by"), List.of(), List.of()),
            b(1, "stake_deposits", 1, "stake", "stake", "stake_deposits", 0, "A.1", "A.1", "A.6", List.of("pubkey"), List.of("amount", "withdrawal_credentials", "activated_epoch", "slashed", "exiting", "withdrawable_epoch", "blockhash", "txhash", "refund_lock", "randao_commitment"), List.of("id", "pubkey_md5"), List.of()),
            b(1, "subtangle_permission", 3, "core", "core", "subtangle_permission", 2, "none", "none", "A.3", List.of(), List.of(), List.of("pubkey", "userdataPubkey", "status"), List.of()),
            b(1, "tokens", 1, "token", "token", "tokens", 0, "A.1", "A.1", "A.6", List.of("blockhash"), List.of("tokenid", "tokenindex", "amount", "tokenname", "description", "domainname", "signnumber", "tokentype", "tokenstop", "prevblockhash", "spent", "spenderblockhash", "tokenkeyvalues", "revoked", "language", "classification", "domainpredblockhash", "decimals"), List.of("confirmed"), List.of()),
            b(1, "transactionstatus", 3, "core", "core", "transactionstatus", 2, "none", "none", "A.3", List.of(), List.of(), List.of("txhash", "status", "blockhash", "chainlength", "address", "createdtime", "updatedtime"), List.of()),
            b(1, "txreward", 1, "core", "core", "txreward", 1, "A.1 + A.4", "A.1", "A.6/A.4", List.of("blockhash"), List.of("spent", "spenderblockhash", "prevblockhash", "chainlength"), List.of("confirmed"), List.of()),
            b(1, "userdata", 1, "module:payment", "payment", "userdata", 0, "A.1+ROW_HASH", "A.1", "A.6", List.of("blockhash", "dataclassname", "data", "pubKey", "blocktype"), List.of("blockhash", "dataclassname", "data", "pubKey", "blocktype"), List.of("id"), List.of()),
            b(1, "vault", 1, "bridge", "bridge", "vault", 0, "A.1", "A.1", "A.6", List.of("chainId", "utxoBlockHash", "utxoIndex"), List.of("pegInBlockHash", "amount", "tokenIdHex", "ownerAddress", "spent"), List.of(), List.of()),
            b(2, "ancckpt", 2, "lookback", "lookback", "pos_state:ancckpt", 2, "none", "none", "A.10/A.3", List.of("key"), List.of(), List.of(), List.of("floor_", "fold_", "idx_", "osum_")),
            b(2, "attestation", 3, "core", "core", "pos_state:attestation", 2, "none", "none", "A.3", List.of("key"), List.of(), List.of(), List.of("att_")),
            b(2, "brfact", 1, "lookback", "lookback", "pos_state:brfact", 1, "A.1/A.3 + A.7 + A.4", "A.1/A.3 (A.7 singleton rules)", "A.7/A.4", List.of("key"), List.of(), List.of(), List.of("a_", "b_", "ti_", "tx_", "xi_", "xn_")),
            b(2, "bridge_certificate", 3, "bridge", "bridge", "pos_state:bridge_certificate", 2, "none", "none", "A.3", List.of("key"), List.of(), List.of(), List.of()),
            b(2, "bridge_confirm", 1, "bridge", "bridge", "pos_state:bridge_confirm", 0, "A.1/A.3 + A.7", "A.1/A.3 (A.7 singleton rules)", "A.7", List.of("key"), List.of(), List.of(), List.of("cs2|", "cs|", "c|")),
            b(2, "bridge_light_client", 3, "bridge", "bridge", "pos_state:bridge_light_client", 2, "none", "none", "A.3", List.of("key"), List.of(), List.of(), List.of()),
            b(2, "casper", 3, "lookback", "lookback", "pos_state:casper", 2, "none", "none", "A.3", List.of("key"), List.of(), List.of(), List.of("beacon_", "ceq_", "ckpt_", "eq_", "evotes_", "jstate_", "src_", "tgt_", "vote_")),
            b(2, "chainlen", 2, "lookback", "lookback", "pos_state:chainlen", 2, "none", "none", "A.10/A.3", List.of("key"), List.of(), List.of(), List.of("cl_")),
            b(2, "consensusinvalid", 3, "core", "core", "pos_state:consensusinvalid", 2, "none", "none", "A.3", List.of("key"), List.of(), List.of(), List.of()),
            b(2, "duty", 3, "validator", "validator", "pos_state:duty", 2, "none", "none", "A.3", List.of("key"), List.of(), List.of(), List.of("attestation_guard_", "attested", "bridge_sidecar_", "proposed_slot", "snapshot_vote_")),
            b(2, "exitnonce", 1, "stake", "stake", "pos_state:exitnonce", 0, "A.1/A.3 + A.7", "A.1/A.3 (A.7 singleton rules)", "A.7", List.of("key"), List.of(), List.of(), List.of("<pubkeyHex>:")),
            b(2, "fee", 1, "core", "core", "pos_state:fee", 0, "A.1/A.3 + A.7", "A.1/A.3 (A.7 singleton rules)", "A.7", List.of("key"), List.of(), List.of(), List.of()),
            b(2, "genesis", 2, "core", "core", "pos_state:genesis", 2, "none", "none", "A.10/A.3", List.of("key"), List.of(), List.of(), List.of("validators_digest")),
            b(2, "genseed", 1, "stake", "stake", "pos_state:genseed", 0, "A.1/A.3 + A.7", "A.1/A.3 (A.7 singleton rules)", "A.7", List.of("key"), List.of(), List.of(), List.of("p_")),
            b(2, "leak", 5, "stake", "stake", "pos_state:leak", 3, "A.3/A.7 (Include prefixes); A.3 (Node-local prefix)", "A.3/A.7", "A.7 (Include prefixes); A.3 (Node-local prefix)", List.of("key"), List.of(), List.of(), List.of("applied_epoch_", "base_", "baseupto_", "brevert_", "cover_", "delta_", "done_", "fstate_", "leakb_", "leakburn_", "owner_", "pending_", "revert_")),
            b(2, "ordersettle", 1, "module:orders", "orders", "pos_state:ordersettle", 0, "A.1/A.3 + A.7", "A.1/A.3 (A.7 singleton rules)", "A.7", List.of("key"), List.of(), List.of(), List.of()),
            b(2, "payoutscan", 2, "module:predictions", "predictions", "pos_state:payoutscan", 2, "none", "none", "A.10/A.3", List.of("key"), List.of(), List.of(), List.of("<chainId>:")),
            b(2, "pos", 5, "bridge", "bridge", "pos_state:pos", 3, "A.3/A.7 (Include prefixes); A.3 (Node-local prefix)", "A.3/A.7", "A.7 (Include prefixes); A.3 (Node-local prefix)", List.of("key"), List.of(), List.of(), List.of("bridgeburn_", "issuedlock_", "issuedlockinfo_", "slotsight_", "usedslot_")),
            b(2, "posexit", 1, "stake", "stake", "pos_state:posexit", 0, "A.1/A.3 + A.7", "A.1/A.3 (A.7 singleton rules)", "A.7", List.of("key"), List.of(), List.of(), List.of("<pubkeyHex>:")),
            b(2, "pospreimg", 1, "stake", "stake", "pos_state:pospreimg", 0, "A.1/A.3 + A.7", "A.1/A.3 (A.7 singleton rules)", "A.7", List.of("key"), List.of(), List.of(), List.of()),
            b(2, "posslash", 1, "stake", "stake", "pos_state:posslash", 0, "A.1/A.3 + A.7", "A.1/A.3 (A.7 singleton rules)", "A.7", List.of("key"), List.of(), List.of(), List.of("<pubkeyHex>:")),
            b(2, "posslash_ev", 1, "stake", "stake", "pos_state:posslash_ev", 0, "A.1/A.3 + A.7", "A.1/A.3 (A.7 singleton rules)", "A.7", List.of("key"), List.of(), List.of(), List.of("a_", "a_b_", "c_", "v_")),
            b(2, "postx", 1, "stake", "stake", "pos_state:postx", 0, "A.1/A.3 + A.7", "A.1/A.3 (A.7 singleton rules)", "A.7", List.of("key"), List.of(), List.of(), List.of("b_", "p_", "x_")),
            b(2, "posvalidators", 1, "lookback", "lookback", "pos_state:posvalidators", 1, "A.1/A.3 + A.7", "A.1/A.3 (A.7 singleton rules)", "A.7", List.of("key"), List.of(), List.of(), List.of("validators_")),
            b(2, "prune", 3, "core", "core", "pos_state:prune", 2, "none", "none", "A.3", List.of("key"), List.of(), List.of(), List.of("blocks")),
            b(2, "randao", 5, "stake", "stake", "pos_state:randao", 3, "A.3/A.7 (Include prefixes); A.3 (Derived-recompute prefix)", "A.3/A.7", "A.7 (Include prefixes); A.3 (Derived-recompute prefix)", List.of("key"), List.of(), List.of(), List.of("fseed", "fsep", "withheld_")),
            b(2, "refout", 1, "lookback", "lookback", "pos_state:refout", 0, "A.1/A.3 + A.7", "A.1/A.3 (A.7 singleton rules)", "A.7", List.of("key"), List.of(), List.of(), List.of("<beaconHex>|", "sum|")),
            b(2, "reject", 3, "core", "core", "pos_state:reject", 2, "none", "none", "A.3", List.of("key"), List.of(), List.of(), List.of()),
            b(2, "slash", 3, "stake", "stake", "pos_state:slash", 2, "none", "none", "A.3", List.of("key"), List.of(), List.of(), List.of("attv_")),
            b(2, "slashout", 1, "stake", "stake", "pos_state:slashout", 0, "A.1/A.3 + A.7", "A.1/A.3 (A.7 singleton rules)", "A.7", List.of("key"), List.of(), List.of(), List.of("<confirmingAnchorHex>|")),
            b(2, "slashprogress", 1, "stake", "stake", "pos_state:slashprogress", 0, "A.1/A.3 + A.7", "A.1/A.3 (A.7 singleton rules)", "A.7", List.of("key"), List.of(), List.of(), List.of("<confirmingAnchorHex>|")),
            b(2, "slotmap", 1, "lookback", "lookback", "pos_state:slotmap", 1, "A.1/A.3 + A.7", "A.1/A.3 (A.7 singleton rules)", "A.7", List.of("key"), List.of(), List.of(), List.of("beacon_")),
            b(2, "snapfloor", 3, "core", "core", "pos_state:snapfloor", 2, "none", "none", "A.10/A.3", List.of("key"), List.of(), List.of(), List.of("floor", "hdranchain_", "journal", "membership", "mtree_")),
            b(2, "stake_bonds", 3, "stake", "stake", "pos_state:stake_bonds", 2, "none", "none", "A.3", List.of("key"), List.of(), List.of(), List.of("seeded_at_epoch")),
            b(2, "stakeact", 1, "stake", "stake", "pos_state:stakeact", 0, "A.1/A.3 + A.7", "A.1/A.3 (A.7 singleton rules)", "A.7", List.of("key"), List.of(), List.of(), List.of("<stakeBlockHash>:")),
            b(2, "stakeconf", 1, "stake", "stake", "pos_state:stakeconf", 0, "A.1/A.3 + A.7", "A.1/A.3 (A.7 singleton rules)", "A.7", List.of("key"), List.of(), List.of(), List.of("<stakeBlockHash>:")),
            b(2, "valkey", 2, "validator", "validator", "pos_state:valkey", 2, "none", "none", "A.10/A.3", List.of("key"), List.of(), List.of(), List.of()),
            b(2, "withdraw", 5, "stake", "stake", "pos_state:withdraw", 3, "A.3/A.7 (Include prefixes); A.3 (Node-local prefix)", "A.3/A.7", "A.7 (Include prefixes); A.3 (Node-local prefix)", List.of("key"), List.of(), List.of(), List.of("bondrel_", "brel_", "cursor", "rel_", "relb_", "wep_", "wrel_")),
            b(3, "lookback:ckpt", 1, "lookback", "lookback", "lookback:ckpt", 1, "A.9", "A.9", "A.9", List.of(), List.of(), List.of(), List.of()),
            b(3, "lookback:eq", 1, "lookback", "lookback", "lookback:eq", 1, "A.9", "A.9", "A.9", List.of(), List.of(), List.of(), List.of()),
            b(3, "lookback:finality", 1, "lookback", "lookback", "lookback:finality", 0, "A.9", "A.9", "A.9", List.of(), List.of(), List.of(), List.of()),
            b(3, "lookback:floorterm", 1, "lookback", "lookback", "lookback:floorterm", 1, "R17/A.10", "R17/A.10", "R17/A.10", List.of(), List.of(), List.of(), List.of()),
            b(3, "lookback:hdrchain", 1, "lookback", "lookback", "lookback:hdrchain", 0, "A.9", "A.9", "A.9", List.of(), List.of(), List.of(), List.of()),
            b(3, "lookback:just", 1, "lookback", "lookback", "lookback:just", 1, "A.9", "A.9", "A.9", List.of(), List.of(), List.of(), List.of()),
            b(3, "manifest:<module>", 1, "manifest:<module>", "<module>", "manifest:<module>", 4, "A.11", "A.11", "A.11", List.of(), List.of(), List.of(), List.of()),
            b(3, "validator:leaf", 1, "validator", "validator", "validator-module", 0, "A.5", "A.5", "A.5", List.of(), List.of(), List.of(), List.of())
        );
    }

    /**
     * Kind-4 prefix entries derived from the A.8 {@code Key prefixes} column.
     * Mixed services use the exact A.13 per-prefix class/window table; a
     * non-Mixed service copies its own class/window. Prefix entries inherit
     * namespace, module, domain tag and the three encoding labels from their
     * parent service and carry no column/prefix lists.
     */
    public static List<CoverageEntry> prefixEntries() {
        List<CoverageEntry> out = new ArrayList<>();
        for (Base s : baseEntries()) {
            if (s.kind() != 2 || s.prefixes().isEmpty()) {
                continue;
            }
            for (String prefix : s.prefixes()) {
                int[] cw = prefixClassAndWindow(s, prefix);
                out.add(new CoverageEntry(4, s.name() + "/" + prefix, cw[0], s.namespace(),
                        s.module(), s.domainTag(), cw[1], s.keyEncoding(), s.valueEncoding(),
                        s.atCPredicate(), List.of(), List.of(), List.of(), List.of()));
            }
        }
        return out;
    }

    private static int[] prefixClassAndWindow(Base service, String prefix) {
        String name = service.name();
        if (name.equals("leak")) {
            return prefix.equals("pending_") ? new int[] {3, 2} : new int[] {1, 1};
        }
        if (name.equals("pos")) {
            if (prefix.equals("slotsight_") || prefix.equals("usedslot_")) {
                return new int[] {3, 2};
            }
            if (prefix.equals("bridgeburn_") || prefix.equals("issuedlock_")
                    || prefix.equals("issuedlockinfo_")) {
                return new int[] {1, 0};
            }
            throw new IllegalStateException("unknown pos prefix " + prefix);
        }
        if (name.equals("randao")) {
            if (prefix.equals("withheld_")) {
                return new int[] {2, 2};
            }
            if (prefix.equals("fseed") || prefix.equals("fsep")) {
                return new int[] {1, 0};
            }
            throw new IllegalStateException("unknown randao prefix " + prefix);
        }
        if (name.equals("withdraw")) {
            return prefix.equals("cursor") ? new int[] {3, 2} : new int[] {1, 1};
        }
        if (service.classCode() == 5 || service.windowPolicy() == 3) {
            throw new IllegalStateException("Mixed service without prefix rule: " + name + "/" + prefix);
        }
        return new int[] {service.classCode(), service.windowPolicy()};
    }

    /** Base entries plus derived prefix entries, sorted by (kind, UTF-8 name). */
    public static List<CoverageEntry> allEntries() {
        List<CoverageEntry> out = new ArrayList<>();
        for (Base x : baseEntries()) {
            out.add(new CoverageEntry(x.kind(), x.name(), x.classCode(), x.namespace(), x.module(),
                    x.domainTag(), x.windowPolicy(), x.keyEncoding(), x.valueEncoding(),
                    x.atCPredicate(), x.keyColumns(), x.includedColumns(), x.excludedColumns(),
                    x.prefixes()));
        }
        out.addAll(prefixEntries());
        out.sort(CoverageEntry.ORDER);
        Set<String> seen = new HashSet<>();
        for (CoverageEntry e : out) {
            if (!seen.add(e.kind() + ":" + e.name())) {
                throw new IllegalStateException("duplicate coverage entry " + e.kind() + ":" + e.name());
            }
        }
        return List.copyOf(out);
    }
}
