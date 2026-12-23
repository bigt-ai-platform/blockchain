package net.bigtai.server.stablecoin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.KeyValue;
import net.bigtai.core.MultiSignAddress;
import net.bigtai.core.MultiSignBy;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.crypto.pq.SignatureBundle;
import net.bigtai.core.StablecoinPolicy;
import net.bigtai.core.StablecoinPolicyMode;
import net.bigtai.core.Token;
import net.bigtai.core.TokenKeyValues;
import net.bigtai.core.TokenType;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.TXReward;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.response.MultiSignByRequest;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ServiceBase;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

class StablecoinPolicyHandlerTest {

    private final NetworkParameters params = TestParams.get();

    private Token stablecoin(String tokenid, Sha256Hash tokenBlockHash) {
        Token token = new Token(tokenid, "HKD-X");
        token.setTokentype(TokenType.currency.ordinal());
        token.setDecimals(2);
        token.setSignnumber(1);
        token.setConfirmed(true);
        token.setBlockHash(tokenBlockHash);
        TokenKeyValues values = new TokenKeyValues();
        KeyValue kv = new KeyValue();
        kv.setKey(StablecoinPolicySupport.ASSET_CLASS_KEY);
        kv.setValue(StablecoinPolicySupport.ASSET_CLASS_STABLECOIN);
        values.addKeyvalue(kv);
        token.setTokenKeyValues(values);
        return token;
    }

    private Block policyBlock(StablecoinPolicy policy, PQKey signer) throws Exception {
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_STABLECOIN_POLICY.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StablecoinPolicy.DATA_CLASS_NAME);
        tx.setData(policy.toByteArray());

        SignatureBundle signature = signer.sign(StablecoinPolicy.signingHash(params.getChainId(), policy));
        MultiSignBy by = new MultiSignBy();
        by.setTokenid(policy.getTokenid());
        by.setAddress(signer.toAddress(params).toBase58());
        by.setPublickey(Utils.HEX.encode(signer.getPubKey()));
        by.setSignature(Utils.HEX.encode(signature.serialize()));
        tx.setDataSignature(Json.jsonmapper().writeValueAsBytes(
                MultiSignByRequest.create(List.of(by))));
        block.addTransaction(tx);
        return block;
    }

    private SolidityContext context(Block block, BlockStoreInterface store, ServiceBase base) {
        return SolidityContext.builder().block(block).store(store).height(1)
                .chainlength(2).confirmation(true)
                .throwExceptions(false).base(base).build();
    }

    private Block transferBlock(PQKey owner, PQKey recipient, String tokenid) throws Exception {
        Block transfer = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Transaction tx = new Transaction(params);
        Address recipientAddress = Address.fromHash160(params, Utils.sha256hash160(recipient.getPubKey()));
        tx.addInput(Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH, 0, new net.bigtai.script.Script(new byte[] {}));
        tx.addOutput(TransactionOutput.fromAddress(params, tx,
                new Coin(100, Utils.HEX.decode(tokenid)), recipientAddress));
        transfer.addTransaction(tx);
        return transfer;
    }

    private BlockStoreInterface storeForPolicy(Token token, StablecoinPolicy policy, Block policyBlock,
            String ownerAddress) throws Exception {
        net.bigtai.core.UserData row = new net.bigtai.core.UserData();
        row.setBlockhash(policyBlock.getHash());
        row.setData(policy.toByteArray());
        row.setPubKey(policy.getTokenid());
        row.setDataclassname(StablecoinPolicy.DATA_CLASS_NAME);
        row.setBlocktype(BlockType.BLOCKTYPE_STABLECOIN_POLICY.ordinal());

        UTXO utxo = new UTXO();
        utxo.setAddress(ownerAddress);
        utxo.setValue(new Coin(100, Utils.HEX.decode(policy.getTokenid())));

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTokenID(policy.getTokenid())).thenReturn(List.of(token));
        when(store.getUserDataListWithBlocktypePubKeyList(anyInt(), anyList())).thenReturn(List.of(row));
        when(store.getBlockWrap(policyBlock.getHash())).thenReturn(new BlockWrap(policyBlock,
                BlockEvaluation.build(policyBlock.getHash(), 0, 1, 0, 0, 0, true), params));
        when(store.getBlockEvaluationsByhashs(policyBlock.getHash()))
                .thenReturn(BlockEvaluation.build(policyBlock.getHash(), 0, 1, 0, 0, 0, true));
        when(store.getTransactionOutput(any(), any(), anyLong())).thenReturn(utxo);
        confirmedByBeacon(store, policyBlock.getHash(), 1L);
        confirmedByBeacon(store, token.getBlockHash(), 1L);
        return store;
    }

    private static void confirmedByBeacon(BlockStoreInterface store, Sha256Hash blockHash, long chainlength)
            throws Exception {
        Sha256Hash beacon = Sha256Hash.of("test-confirming-beacon".getBytes(StandardCharsets.UTF_8));
        when(store.getConfirmingBeacon(blockHash)).thenReturn(beacon);
        when(store.getRewardChainLength(beacon)).thenReturn(chainlength);
        when(store.getRewardConfirmedAtHeight(chainlength)).thenReturn(
                new TXReward(beacon, true, false, Sha256Hash.ZERO_HASH, null, chainlength));
    }

    @Test
    void blockedAddressFails() throws Exception {
        PQKey issuer = PQKey.createNew();
        PQKey owner = PQKey.createNew();
        PQKey recipient = PQKey.createNew();
        String tokenid = Utils.HEX.encode(issuer.getPubKey());
        Sha256Hash tokenBlockHash = Sha256Hash.of("token-block-4".getBytes(StandardCharsets.UTF_8));
        Token token = stablecoin(tokenid, tokenBlockHash);
        Address ownerAddress = Address.fromHash160(params, Utils.sha256hash160(owner.getPubKey()));

        StablecoinPolicy policy = new StablecoinPolicy();
        policy.setTokenid(tokenid);
        policy.setTokenBlockHash(tokenBlockHash);
        policy.setPolicyversion(1);
        policy.setModeEnum(StablecoinPolicyMode.DENYLIST);
        policy.setEntries(List.of(StablecoinPolicy.addressHash(ownerAddress.toBase58())));
        policy.setListRoot(StablecoinPolicy.computeListRoot(policy.getEntries()));
        Block policyBlock = policyBlock(policy, issuer);

        Block transfer = transferBlock(owner, recipient, tokenid);
        BlockStoreInterface store = storeForPolicy(token, policy, policyBlock, ownerAddress.toBase58());
        ServiceBase base = mock(ServiceBase.class);
        when(base.getNetworkParameters()).thenReturn(params);

        assertFalse(new StablecoinTransferHandler().checkPreConfirm(context(transfer, store, base)),
                "denylisted owner must be vetoed at confirmation");
    }

    @Test
    void allowedAddressPasses() throws Exception {
        PQKey issuer = PQKey.createNew();
        PQKey owner = PQKey.createNew();
        PQKey recipient = PQKey.createNew();
        String tokenid = Utils.HEX.encode(issuer.getPubKey());
        Sha256Hash tokenBlockHash = Sha256Hash.of("token-block-5".getBytes(StandardCharsets.UTF_8));
        Token token = stablecoin(tokenid, tokenBlockHash);
        Address ownerAddress = Address.fromHash160(params, Utils.sha256hash160(owner.getPubKey()));

        StablecoinPolicy policy = new StablecoinPolicy();
        policy.setTokenid(tokenid);
        policy.setTokenBlockHash(tokenBlockHash);
        policy.setPolicyversion(1);
        policy.setModeEnum(StablecoinPolicyMode.DENYLIST);
        policy.setEntries(List.of());
        policy.setListRoot(StablecoinPolicy.computeListRoot(policy.getEntries()));
        Block policyBlock = policyBlock(policy, issuer);

        Block transfer = transferBlock(owner, recipient, tokenid);
        BlockStoreInterface store = storeForPolicy(token, policy, policyBlock, ownerAddress.toBase58());
        ServiceBase base = mock(ServiceBase.class);
        when(base.getNetworkParameters()).thenReturn(params);

        assertTrue(new StablecoinTransferHandler().checkPreConfirm(context(transfer, store, base)),
                "eligible owner/recipient must pass confirmation");
    }

    @Test
    void validFirstPolicyPasses() throws Exception {
        PQKey issuer = PQKey.createNew();
        String tokenid = Utils.HEX.encode(issuer.getPubKey());
        Sha256Hash tokenBlockHash = Sha256Hash.of("token-block".getBytes(StandardCharsets.UTF_8));
        Token token = stablecoin(tokenid, tokenBlockHash);

        StablecoinPolicy policy = new StablecoinPolicy();
        policy.setTokenid(tokenid);
        policy.setTokenBlockHash(tokenBlockHash);
        policy.setPolicyversion(1);
        policy.setModeEnum(StablecoinPolicyMode.DENYLIST);
        policy.setEntries(List.of());
        policy.setListRoot(StablecoinPolicy.computeListRoot(policy.getEntries()));

        Block block = policyBlock(policy, issuer);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        ServiceBase base = mock(ServiceBase.class);
        when(base.getNetworkParameters()).thenReturn(params);
        when(store.getTokenID(tokenid)).thenReturn(List.of(token));
        when(store.getUserDataListWithBlocktypePubKeyList(anyInt(), anyList())).thenReturn(List.of());
        when(store.getMultiSignAddressListByTokenidAndBlockHashHex(eq(tokenid), eq(tokenBlockHash)))
                .thenReturn(List.of(new MultiSignAddress(tokenid, "", Utils.HEX.encode(issuer.getPubKey()))));
        confirmedByBeacon(store, tokenBlockHash, 1L);

        SolidityState state = new StablecoinPolicyHandler().checkFull(context(block, store, base));
        assertEquals(SolidityState.State.Success, state.getState());
    }

    @Test
    void formalCheckIsStateless() throws Exception {
        PQKey issuer = PQKey.createNew();
        String tokenid = Utils.HEX.encode(issuer.getPubKey());
        Sha256Hash tokenBlockHash = Sha256Hash.of("token-block-formal".getBytes(StandardCharsets.UTF_8));
        StablecoinPolicy policy = new StablecoinPolicy();
        policy.setTokenid(tokenid);
        policy.setTokenBlockHash(tokenBlockHash);
        policy.setPolicyversion(1);
        policy.setEntries(List.of());
        policy.setListRoot(StablecoinPolicy.computeListRoot(policy.getEntries()));
        Block block = policyBlock(policy, issuer);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        ServiceBase base = mock(ServiceBase.class);
        when(base.getNetworkParameters()).thenReturn(params);
        SolidityState state = new StablecoinPolicyHandler().checkFormal(context(block, store, base));
        assertEquals(SolidityState.State.Success, state.getState());
        verifyNoInteractions(store);
    }

    @Test
    void wrongSignerFails() throws Exception {
        PQKey issuer = PQKey.createNew();
        PQKey attacker = PQKey.createNew();
        String tokenid = Utils.HEX.encode(issuer.getPubKey());
        Sha256Hash tokenBlockHash = Sha256Hash.of("token-block-2".getBytes(StandardCharsets.UTF_8));
        Token token = stablecoin(tokenid, tokenBlockHash);

        StablecoinPolicy policy = new StablecoinPolicy();
        policy.setTokenid(tokenid);
        policy.setTokenBlockHash(tokenBlockHash);
        policy.setPolicyversion(1);
        policy.setModeEnum(StablecoinPolicyMode.DENYLIST);
        policy.setEntries(List.of());
        policy.setListRoot(StablecoinPolicy.computeListRoot(policy.getEntries()));

        Block block = policyBlock(policy, attacker);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        ServiceBase base = mock(ServiceBase.class);
        when(base.getNetworkParameters()).thenReturn(params);
        when(store.getTokenID(tokenid)).thenReturn(List.of(token));
        when(store.getUserDataListWithBlocktypePubKeyList(anyInt(), anyList())).thenReturn(List.of());
        when(store.getMultiSignAddressListByTokenidAndBlockHashHex(eq(tokenid), eq(tokenBlockHash)))
                .thenReturn(List.of(new MultiSignAddress(tokenid, "", Utils.HEX.encode(issuer.getPubKey()))));
        confirmedByBeacon(store, tokenBlockHash, 1L);

        SolidityState state = new StablecoinPolicyHandler().checkFull(context(block, store, base));
        assertEquals(SolidityState.State.Invalid, state.getState());
    }

    @Test
    void laterVersionRequiresPreviousPolicyInForceAtConfirmation() throws Exception {
        PQKey issuer = PQKey.createNew();
        String tokenid = Utils.HEX.encode(issuer.getPubKey());
        Sha256Hash tokenBlockHash = Sha256Hash.of("token-block-defer".getBytes(StandardCharsets.UTF_8));
        Token token = stablecoin(tokenid, tokenBlockHash);

        // v1 is confirmed at chainlength 1.
        StablecoinPolicy v1 = new StablecoinPolicy();
        v1.setTokenid(tokenid);
        v1.setTokenBlockHash(tokenBlockHash);
        v1.setPolicyversion(1);
        v1.setModeEnum(StablecoinPolicyMode.DENYLIST);
        v1.setEntries(List.of());
        v1.setListRoot(StablecoinPolicy.computeListRoot(v1.getEntries()));
        Block v1Block = policyBlock(v1, issuer);

        StablecoinPolicy v2 = new StablecoinPolicy();
        v2.setTokenid(tokenid);
        v2.setTokenBlockHash(tokenBlockHash);
        v2.setPolicyversion(2);
        v2.setPreviousPolicyHash(v1Block.getHash());
        v2.setModeEnum(StablecoinPolicyMode.DENYLIST);
        v2.setEntries(List.of());
        v2.setListRoot(StablecoinPolicy.computeListRoot(v2.getEntries()));
        Block v2Block = policyBlock(v2, issuer);

        net.bigtai.core.UserData v1Row = new net.bigtai.core.UserData();
        v1Row.setBlockhash(v1Block.getHash());
        v1Row.setData(v1.toByteArray());
        v1Row.setPubKey(tokenid);
        v1Row.setDataclassname(StablecoinPolicy.DATA_CLASS_NAME);
        v1Row.setBlocktype(BlockType.BLOCKTYPE_STABLECOIN_POLICY.ordinal());

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        ServiceBase base = mock(ServiceBase.class);
        when(base.getNetworkParameters()).thenReturn(params);
        when(store.getTokenID(tokenid)).thenReturn(List.of(token));
        when(store.getUserDataListWithBlocktypePubKeyList(anyInt(), anyList())).thenReturn(List.of(v1Row));
        when(store.getBlockEvaluationsByhashs(v1Block.getHash()))
                .thenReturn(BlockEvaluation.build(v1Block.getHash(), 0, 1, 0, 0, 0, true));
        confirmedByBeacon(store, v1Block.getHash(), 1L);
        confirmedByBeacon(store, tokenBlockHash, 1L);
        when(store.getMultiSignAddressListByTokenidAndBlockHashHex(eq(tokenid), eq(tokenBlockHash)))
                .thenReturn(List.of(new MultiSignAddress(tokenid, "", Utils.HEX.encode(issuer.getPubKey()))));

        StablecoinPolicyHandler handler = new StablecoinPolicyHandler();
        // Arrival checks pass: continuity is chain-derived, not decided here.
        assertEquals(SolidityState.State.Success,
                handler.checkFull(context(v2Block, store, base)).getState());
        // Confirmation at chainlength 2 with delay 1 -> v1 (cl 1) is in force.
        assertTrue(handler.checkPreConfirm(context(v2Block, store, base)));

        // Without a confirmed v1 in force, the same v2 is vetoed at confirmation
        // and can be re-evaluated after v1 confirms (rehabilitation), instead of
        // being permanently invalid on nodes that saw v2 first.
        BlockStoreInterface noPolicyStore = mock(BlockStoreInterface.class);
        when(noPolicyStore.getTokenID(tokenid)).thenReturn(List.of(token));
        when(noPolicyStore.getUserDataListWithBlocktypePubKeyList(anyInt(), anyList())).thenReturn(List.of());
        when(noPolicyStore.getMultiSignAddressListByTokenidAndBlockHashHex(eq(tokenid), eq(tokenBlockHash)))
                .thenReturn(List.of(new MultiSignAddress(tokenid, "", Utils.HEX.encode(issuer.getPubKey()))));
        assertFalse(handler.checkPreConfirm(context(v2Block, noPolicyStore, base)));
    }

    @Test
    void mempoolAdmissionRejectsBlockedOwner() throws Exception {
        PQKey issuer = PQKey.createNew();
        PQKey owner = PQKey.createNew();
        PQKey recipient = PQKey.createNew();
        String tokenid = Utils.HEX.encode(issuer.getPubKey());
        Sha256Hash tokenBlockHash = Sha256Hash.of("token-block-mempool-1".getBytes(StandardCharsets.UTF_8));
        Token token = stablecoin(tokenid, tokenBlockHash);
        Address ownerAddress = Address.fromHash160(params, Utils.sha256hash160(owner.getPubKey()));

        StablecoinPolicy policy = new StablecoinPolicy();
        policy.setTokenid(tokenid);
        policy.setTokenBlockHash(tokenBlockHash);
        policy.setPolicyversion(1);
        policy.setModeEnum(StablecoinPolicyMode.DENYLIST);
        policy.setEntries(List.of(StablecoinPolicy.addressHash(ownerAddress.toBase58())));
        policy.setListRoot(StablecoinPolicy.computeListRoot(policy.getEntries()));
        Block policyBlock = policyBlock(policy, issuer);
        BlockStoreInterface store = storeForPolicy(token, policy, policyBlock, ownerAddress.toBase58());

        Transaction tx = transferBlock(owner, recipient, tokenid).getTransactions().get(0);
        assertFalse(StablecoinTransferHandler.isTransactionEligible(tx, store, params),
                "mempool admission must reject an ineligible owner");
    }

    @Test
    void mempoolAdmissionAllowsEligibleTransfer() throws Exception {
        PQKey issuer = PQKey.createNew();
        PQKey owner = PQKey.createNew();
        PQKey recipient = PQKey.createNew();
        String tokenid = Utils.HEX.encode(issuer.getPubKey());
        Sha256Hash tokenBlockHash = Sha256Hash.of("token-block-mempool-2".getBytes(StandardCharsets.UTF_8));
        Token token = stablecoin(tokenid, tokenBlockHash);
        Address ownerAddress = Address.fromHash160(params, Utils.sha256hash160(owner.getPubKey()));

        StablecoinPolicy policy = new StablecoinPolicy();
        policy.setTokenid(tokenid);
        policy.setTokenBlockHash(tokenBlockHash);
        policy.setPolicyversion(1);
        policy.setModeEnum(StablecoinPolicyMode.DENYLIST);
        policy.setEntries(List.of());
        policy.setListRoot(StablecoinPolicy.computeListRoot(policy.getEntries()));
        Block policyBlock = policyBlock(policy, issuer);
        BlockStoreInterface store = storeForPolicy(token, policy, policyBlock, ownerAddress.toBase58());

        Transaction tx = transferBlock(owner, recipient, tokenid).getTransactions().get(0);
        assertTrue(StablecoinTransferHandler.isTransactionEligible(tx, store, params),
                "mempool admission must allow an eligible transfer");
    }

    @Test
    void pausedPolicyBlocksTransfer() throws Exception {
        PQKey issuer = PQKey.createNew();
        String tokenid = Utils.HEX.encode(issuer.getPubKey());
        Sha256Hash tokenBlockHash = Sha256Hash.of("token-block-3".getBytes(StandardCharsets.UTF_8));
        Token token = stablecoin(tokenid, tokenBlockHash);

        StablecoinPolicy policy = new StablecoinPolicy();
        policy.setTokenid(tokenid);
        policy.setTokenBlockHash(tokenBlockHash);
        policy.setPolicyversion(1);
        policy.setPaused(true);
        policy.setModeEnum(StablecoinPolicyMode.DENYLIST);
        policy.setEntries(List.of());
        policy.setListRoot(StablecoinPolicy.computeListRoot(policy.getEntries()));
        Block policyBlock = policyBlock(policy, issuer);
        Sha256Hash policyBlockHash = policyBlock.getHash();

        Block transfer = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Transaction tx = new Transaction(params);
        PQKey owner = PQKey.createNew();
        PQKey recipient = PQKey.createNew();
        Address ownerAddress = Address.fromHash160(params, Utils.sha256hash160(owner.getPubKey()));
        Address recipientAddress = Address.fromHash160(params, Utils.sha256hash160(recipient.getPubKey()));
        tx.addInput(Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH, 0, new net.bigtai.script.Script(new byte[] {}));
        tx.addOutput(TransactionOutput.fromAddress(params, tx,
                new Coin(100, Utils.HEX.decode(tokenid)), recipientAddress));
        transfer.addTransaction(tx);

        UTXO utxo = new UTXO();
        utxo.setAddress(ownerAddress.toBase58());
        utxo.setValue(new Coin(100, Utils.HEX.decode(tokenid)));

        net.bigtai.core.UserData row = new net.bigtai.core.UserData();
        row.setBlockhash(policyBlockHash);
        row.setData(policy.toByteArray());
        row.setPubKey(tokenid);
        row.setDataclassname(StablecoinPolicy.DATA_CLASS_NAME);
        row.setBlocktype(BlockType.BLOCKTYPE_STABLECOIN_POLICY.ordinal());

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        ServiceBase base = mock(ServiceBase.class);
        when(base.getNetworkParameters()).thenReturn(params);
        when(store.getTokenID(tokenid)).thenReturn(List.of(token));
        when(store.getUserDataListWithBlocktypePubKeyList(anyInt(), anyList())).thenReturn(List.of(row));
        when(store.getBlockWrap(policyBlockHash)).thenReturn(new BlockWrap(policyBlock,
                BlockEvaluation.build(policyBlockHash, 0, 1, 0, 0, 0, true), params));
        when(store.getBlockEvaluationsByhashs(policyBlockHash))
                .thenReturn(BlockEvaluation.build(policyBlockHash, 0, 1, 0, 0, 0, true));
        when(store.getTransactionOutput(any(), any(), anyLong())).thenReturn(utxo);
        confirmedByBeacon(store, policyBlockHash, 1L);
        confirmedByBeacon(store, tokenBlockHash, 1L);

        assertFalse(new StablecoinTransferHandler().checkPreConfirm(context(transfer, store, base)),
                "paused token must be vetoed at confirmation");
    }
}
