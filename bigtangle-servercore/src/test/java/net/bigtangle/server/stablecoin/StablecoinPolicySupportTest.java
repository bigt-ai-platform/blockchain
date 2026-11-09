package net.bigtangle.server.stablecoin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtangle.core.BlockType;
import net.bigtangle.core.KeyValue;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.StablecoinPolicy;
import net.bigtangle.core.StablecoinPolicyMode;
import net.bigtangle.core.Token;
import net.bigtangle.core.TokenKeyValues;
import net.bigtangle.core.UserData;
import net.bigtangle.layer0.params.Layer0Params;
import net.bigtangle.layer0.params.Layer0TestParams;
import net.bigtangle.params.TestParams;
import net.bigtangle.store.BlockStoreInterface;

class StablecoinPolicySupportTest {

    @Test
    void detectsStablecoinProfile() {
        Token token = new Token("token", "HKD-X");
        assertFalse(StablecoinPolicySupport.isStablecoinToken(token));

        TokenKeyValues values = new TokenKeyValues();
        KeyValue kv = new KeyValue();
        kv.setKey(StablecoinPolicySupport.ASSET_CLASS_KEY);
        kv.setValue(StablecoinPolicySupport.ASSET_CLASS_STABLECOIN);
        values.addKeyvalue(kv);
        token.setTokenKeyValues(values);

        assertTrue(StablecoinPolicySupport.isStablecoinToken(token));
    }

    @Test
    void nonStablecoinClassIsRejected() {
        Token token = new Token("token", "OTHER");
        TokenKeyValues values = new TokenKeyValues();
        KeyValue kv = new KeyValue();
        kv.setKey(StablecoinPolicySupport.ASSET_CLASS_KEY);
        kv.setValue("utility");
        values.addKeyvalue(kv);
        token.setTokenKeyValues(values);

        assertFalse(StablecoinPolicySupport.isStablecoinToken(token));
    }

    @Test
    void l0RejectsStablecoinCreationOnProductionAndTestParams() {
        Token stablecoin = tokenWithClass(StablecoinPolicySupport.ASSET_CLASS_STABLECOIN);
        Token utility = tokenWithClass("utility");

        // Neither production L0 nor the L0 test chain lists
        // BLOCKTYPE_STABLECOIN_POLICY.
        assertFalse(StablecoinPolicySupport.stablecoinCreationAllowed(new Layer0Params(), stablecoin));
        assertFalse(StablecoinPolicySupport.stablecoinCreationAllowed(new Layer0TestParams(), stablecoin));
        // Default/test params accept every block type (L1-order uses the same
        // policy type explicitly).
        assertTrue(StablecoinPolicySupport.stablecoinCreationAllowed(new TestParams(), stablecoin));
        // A non-stablecoin token is unaffected on every chain.
        assertTrue(StablecoinPolicySupport.stablecoinCreationAllowed(new Layer0Params(), utility));
    }

    private Token tokenWithClass(String assetClass) {
        Token token = new Token("token", "T");
        TokenKeyValues values = new TokenKeyValues();
        KeyValue kv = new KeyValue();
        kv.setKey(StablecoinPolicySupport.ASSET_CLASS_KEY);
        kv.setValue(assetClass);
        values.addKeyvalue(kv);
        token.setTokenKeyValues(values);
        return token;
    }

    @Test
    void sameVersionTieBreaksByBlockHash() throws Exception {
        String tokenid = "aa";
        Sha256Hash h1 = Sha256Hash.of(new byte[] { 1 });
        Sha256Hash h2 = Sha256Hash.of(new byte[] { 2 });
        Sha256Hash expected = h1.compareTo(h2) < 0 ? h1 : h2;

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        // Deliberately return the higher hash first: selection must not depend
        // on row order.
        when(store.getUserDataListWithBlocktypePubKeyList(anyInt(), anyList()))
                .thenReturn(List.of(row(tokenid, h2), row(tokenid, h1)));

        StablecoinPolicy picked = StablecoinPolicySupport.latestPolicy(store, tokenid, false);
        assertNotNull(picked);
        assertNotNull(picked.getListRoot());
        assertEquals(expected, picked.getListRoot());
    }

    private UserData row(String tokenid, Sha256Hash blockHash) {
        StablecoinPolicy policy = new StablecoinPolicy();
        policy.setTokenid(tokenid);
        policy.setTokenBlockHash(blockHash);
        policy.setPolicyversion(2);
        policy.setModeEnum(StablecoinPolicyMode.DENYLIST);
        policy.setEntries(List.of());
        policy.setListRoot(blockHash);

        UserData row = new UserData();
        row.setBlockhash(blockHash);
        row.setData(policy.toByteArray());
        row.setPubKey(tokenid);
        row.setDataclassname(StablecoinPolicy.DATA_CLASS_NAME);
        row.setBlocktype(BlockType.BLOCKTYPE_STABLECOIN_POLICY.ordinal());
        return row;
    }
}
