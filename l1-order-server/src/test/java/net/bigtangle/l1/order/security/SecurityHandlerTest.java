package net.bigtangle.l1.order.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtangle.core.Block;
import net.bigtangle.core.BlockType;
import net.bigtangle.core.Coin;
import net.bigtangle.core.KeyValue;
import net.bigtangle.core.MultiSignAddress;
import net.bigtangle.core.MultiSignBy;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.SecurityActionInfo;
import net.bigtangle.core.SecurityActionType;
import net.bigtangle.core.SecurityClaimInfo;
import net.bigtangle.core.SecurityClaimType;
import net.bigtangle.core.SecurityMerkle;
import net.bigtangle.core.SecurityProfile;
import net.bigtangle.core.Token;
import net.bigtangle.core.TokenKeyValues;
import net.bigtangle.core.TokenType;
import net.bigtangle.core.Transaction;
import net.bigtangle.core.UTXO;
import net.bigtangle.core.UserData;
import net.bigtangle.core.Utils;
import net.bigtangle.crypto.pq.SignatureBundle;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.params.TestParams;
import net.bigtangle.response.MultiSignByRequest;
import net.bigtangle.server.data.SolidityState;
import net.bigtangle.server.service.base.ServiceBase;
import net.bigtangle.server.service.base.handler.SolidityContext;
import net.bigtangle.store.BlockStoreInterface;
import net.bigtangle.utils.Json;

class SecurityHandlerTest {

    private static final class SecurityTestParams extends TestParams {
        @Override
        public java.util.EnumSet<BlockType> getAllowedBlockTypes() {
            return java.util.EnumSet.allOf(BlockType.class);
        }
    }

    private final NetworkParameters params = new SecurityTestParams();

    private Token equityToken(String tokenid, Sha256Hash tokenBlockHash) {
        Token token = new Token(tokenid, "ACME");
        token.setTokentype(TokenType.token.ordinal());
        token.setDecimals(0);
        token.setSignnumber(1);
        token.setConfirmed(true);
        token.setBlockHash(tokenBlockHash);
        TokenKeyValues values = new TokenKeyValues();
        KeyValue kv = new KeyValue();
        kv.setKey(SecurityProfile.ASSET_CLASS_KEY);
        kv.setValue(SecurityProfile.EQUITY);
        values.addKeyvalue(kv);
        token.setTokenKeyValues(values);
        return token;
    }

    private SecurityActionInfo action(String tokenid, long sequence) {
        SecurityActionInfo a = new SecurityActionInfo();
        a.setActionType(SecurityActionType.CASH_DIVIDEND.name());
        a.setAssetClass(SecurityProfile.EQUITY);
        a.setTokenId(tokenid);
        a.setSequence(sequence);
        a.setRecordChainlength(10);
        a.setExChainlength(9);
        a.setPayChainlength(11);
        a.setTermsHash("terms");
        a.setLegalDocHash("legal");
        Sha256Hash leaf = SecurityMerkle.leafHash("placeholder", "addr", BigInteger.TEN);
        a.setEntitlementRoot(Utils.HEX.encode(leaf.getBytes()));
        a.setEntitlementTotal(BigInteger.TEN);
        a.setPayoutTokenId("payout-token");
        a.setPayoutPool(BigInteger.TEN);
        a.setAmountPerUnit(BigInteger.ONE);
        return a;
    }

    private Block actionBlock(SecurityActionInfo action, PQKey signer, String chainId) throws Exception {
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_SECURITY_ACTION.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(SecurityActionInfo.DATA_CLASS_NAME);
        tx.setData(action.toByteArray());
        SignatureBundle signature = signer.sign(SecurityActionInfo.signingHash(chainId, action));
        MultiSignBy by = new MultiSignBy();
        by.setTokenid(action.getTokenId());
        by.setAddress(signer.toAddress(params).toBase58());
        by.setPublickey(Utils.HEX.encode(signer.getPubKey()));
        by.setSignature(Utils.HEX.encode(signature.serialize()));
        tx.setDataSignature(Json.jsonmapper().writeValueAsBytes(MultiSignByRequest.create(List.of(by))));
        block.addTransaction(tx);
        return block;
    }

    private SolidityContext context(Block block, BlockStoreInterface store, ServiceBase base) {
        return SolidityContext.builder().block(block).store(store).height(1)
                .chainlength(20).confirmation(true)
                .throwExceptions(false).base(base).build();
    }

    private ServiceBase base() {
        ServiceBase base = mock(ServiceBase.class);
        when(base.getNetworkParameters()).thenReturn(params);
        return base;
    }

    @Test
    void validEquityActionPasses() throws Exception {
        PQKey issuer = PQKey.createNew();
        String tokenid = Utils.HEX.encode(issuer.getPubKey());
        Sha256Hash tokenBlockHash = Sha256Hash.of("equity-token".getBytes(StandardCharsets.UTF_8));
        Token token = equityToken(tokenid, tokenBlockHash);
        SecurityActionInfo action = action(tokenid, 1);
        Block block = actionBlock(action, issuer, params.getChainId());

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTokenID(tokenid)).thenReturn(List.of(token));
        when(store.getMultiSignAddressListByTokenidAndBlockHashHex(eq(tokenid), eq(tokenBlockHash)))
                .thenReturn(List.of(new MultiSignAddress(tokenid, "", Utils.HEX.encode(issuer.getPubKey()))));
        when(store.getUserDataListByBlocktype(anyInt())).thenReturn(List.of());
        when(store.getUserDataListWithBlocktypePubKeyList(anyInt(), anyList())).thenReturn(List.of());

        SolidityState state = new SecurityActionHandler().checkFull(context(block, store, base()));
        assertEquals(SolidityState.State.Success, state.getState());
    }

    @Test
    void wrongSignerFails() throws Exception {
        PQKey issuer = PQKey.createNew();
        PQKey attacker = PQKey.createNew();
        String tokenid = Utils.HEX.encode(issuer.getPubKey());
        Sha256Hash tokenBlockHash = Sha256Hash.of("equity-token-2".getBytes(StandardCharsets.UTF_8));
        Token token = equityToken(tokenid, tokenBlockHash);
        SecurityActionInfo action = action(tokenid, 1);
        Block block = actionBlock(action, attacker, params.getChainId());

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTokenID(tokenid)).thenReturn(List.of(token));
        when(store.getMultiSignAddressListByTokenidAndBlockHashHex(eq(tokenid), eq(tokenBlockHash)))
                .thenReturn(List.of(new MultiSignAddress(tokenid, "", Utils.HEX.encode(issuer.getPubKey()))));
        when(store.getUserDataListByBlocktype(anyInt())).thenReturn(List.of());
        when(store.getUserDataListWithBlocktypePubKeyList(anyInt(), anyList())).thenReturn(List.of());

        SolidityState state = new SecurityActionHandler().checkFull(context(block, store, base()));
        assertEquals(SolidityState.State.Invalid, state.getState());
    }

    @Test
    void wrongSequenceIsRejectedAtConfirmation() throws Exception {
        PQKey issuer = PQKey.createNew();
        String tokenid = Utils.HEX.encode(issuer.getPubKey());
        Sha256Hash tokenBlockHash = Sha256Hash.of("equity-token-3".getBytes(StandardCharsets.UTF_8));
        Token token = equityToken(tokenid, tokenBlockHash);
        SecurityActionInfo action = action(tokenid, 2);
        Block block = actionBlock(action, issuer, params.getChainId());

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTokenID(tokenid)).thenReturn(List.of(token));
        when(store.getMultiSignAddressListByTokenidAndBlockHashHex(eq(tokenid), eq(tokenBlockHash)))
                .thenReturn(List.of(new MultiSignAddress(tokenid, "", Utils.HEX.encode(issuer.getPubKey()))));
        when(store.getUserDataListByBlocktype(anyInt())).thenReturn(List.of());
        when(store.getUserDataListWithBlocktypePubKeyList(anyInt(), anyList())).thenReturn(List.of());

        boolean ok = new SecurityActionHandler().checkPreConfirm(context(block, store, base()));
        assertEquals(false, ok);
    }

    @Test
    void validClaimPassesAndBadProofFails() throws Exception {
        PQKey issuer = PQKey.createNew();
        PQKey holder = PQKey.createNew();
        String tokenid = Utils.HEX.encode(issuer.getPubKey());
        Sha256Hash tokenBlockHash = Sha256Hash.of("equity-token-4".getBytes(StandardCharsets.UTF_8));
        Token token = equityToken(tokenid, tokenBlockHash);

        String address = net.bigtangle.core.Address.fromHash160(params,
                Utils.sha256hash160(holder.getPubKey())).toBase58();
        String addressHash = SecurityActionSupport.addressHash(address);
        BigInteger amount = BigInteger.valueOf(100);
        SecurityActionInfo action = action(tokenid, 1);
        action.setPayoutTokenId(tokenid);
        action.setAmountPerUnit(BigInteger.ONE);
        action.setPayoutPool(amount);
        Sha256Hash leaf = SecurityMerkle.leafHash(action.computeActionId(), addressHash, amount);
        action.setEntitlementRoot(Utils.HEX.encode(leaf.getBytes()));
        action.setEntitlementTotal(amount);

        Sha256Hash actionBlockHash = Sha256Hash.of("action-block".getBytes(StandardCharsets.UTF_8));
        UserData actionRow = new UserData();
        actionRow.setBlockhash(actionBlockHash);
        actionRow.setDataclassname(SecurityActionSupport.ACTION_DATA_CLASS);
        actionRow.setData(action.toByteArray());
        actionRow.setPubKey(action.computeActionId());
        actionRow.setBlocktype(BlockType.BLOCKTYPE_SECURITY_ACTION.ordinal());

        SecurityClaimInfo claim = new SecurityClaimInfo();
        claim.setActionId(action.computeActionId());
        claim.setClaimType(SecurityClaimType.DIVIDEND.name());
        claim.setAddressHash(addressHash);
        claim.setAmount(amount);
        claim.setPayoutTokenId(tokenid);
        claim.setPayoutAmount(amount);
        claim.setProof(List.of());
        claim.computeNullifier();

        Block claimBlock = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_SECURITY_CLAIM.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(SecurityClaimInfo.DATA_CLASS_NAME);
        tx.setData(claim.toByteArray());
        Sha256Hash inputTx = Sha256Hash.of("holder-input".getBytes(StandardCharsets.UTF_8));
        tx.addInput(Sha256Hash.ZERO_HASH, inputTx, 0, new net.bigtangle.script.Script(new byte[] {}));
        tx.addOutput(new Coin(amount, Utils.HEX.decode(tokenid)),
                net.bigtangle.core.Address.fromBase58(params, address));
        claimBlock.addTransaction(tx);

        UTXO utxo = new UTXO();
        utxo.setAddress(address);
        utxo.setValue(new Coin(1, Utils.HEX.decode(tokenid)));

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTokenID(tokenid)).thenReturn(List.of(token));
        when(store.isBlockConfirmed(actionBlockHash)).thenReturn(true);
        when(store.getUserDataListByBlocktype(BlockType.BLOCKTYPE_SECURITY_ACTION.ordinal()))
                .thenReturn(List.of(actionRow));
        when(store.getUserDataListByBlocktype(BlockType.BLOCKTYPE_SECURITY_CLAIM.ordinal()))
                .thenReturn(List.of());
        when(store.getTransactionOutput(any(), eq(inputTx), anyLong())).thenReturn(utxo);

        SolidityState ok = new SecurityClaimHandler().checkFull(context(claimBlock, store, base()));
        assertEquals(SolidityState.State.Success, ok.getState());

        claim.setProof(List.of(Utils.HEX.encode(Sha256Hash.of("wrong".getBytes()).getBytes())));
        claimBlock.getTransactions().get(0).setData(claim.toByteArray());
        SolidityState bad = new SecurityClaimHandler().checkFull(context(claimBlock, store, base()));
        assertEquals(SolidityState.State.Invalid, bad.getState());
    }
}
