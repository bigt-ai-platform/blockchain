package net.bigtai.server.stablecoin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.BlockType;
import net.bigtai.core.KeyValue;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StablecoinPolicy;
import net.bigtai.core.StablecoinPolicyMode;
import net.bigtai.core.Token;
import net.bigtai.core.TokenKeyValues;
import net.bigtai.core.UserData;
import net.bigtai.layer0.params.Layer0Params;
import net.bigtai.layer0.params.Layer0TestParams;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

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
    void stablecoinClassificationIsFrozenAtTheConfirmedFirstIssuance() throws Exception {
        Token first = tokenWithClass(StablecoinPolicySupport.ASSET_CLASS_STABLECOIN);
        first.setTokenindex(0);
        first.setConfirmed(true);
        first.setBlockHash(Sha256Hash.of("first".getBytes()));

        // A later reissue that drops asset.class must not disable enforcement.
        Token reissue = tokenWithClass("utility");
        reissue.setTokenindex(1);
        reissue.setConfirmed(true);
        reissue.setBlockHash(Sha256Hash.of("reissue".getBytes()));

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTokenID("token")).thenReturn(List.of(reissue, first));
        assertTrue(StablecoinPolicySupport.isStablecoinTokenId(store, "token"));
        assertEquals(first, StablecoinPolicySupport.firstIssuanceToken(store, "token"));
        assertEquals(reissue, StablecoinPolicySupport.latestToken(store, "token"));
    }

    @Test
    void unconfirmedFirstIssuanceDoesNotActivateClassification() throws Exception {
        Token first = tokenWithClass(StablecoinPolicySupport.ASSET_CLASS_STABLECOIN);
        first.setTokenindex(0);
        first.setConfirmed(false);
        first.setBlockHash(Sha256Hash.of("unconfirmed".getBytes()));
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTokenID("token")).thenReturn(List.of(first));
        assertNull(StablecoinPolicySupport.firstIssuanceToken(store, "token"));
        assertFalse(StablecoinPolicySupport.isStablecoinTokenId(store, "token"));
    }

    @Test
    void policyDelayIsAChainParameter() {
        TestParams params = new TestParams();
        assertEquals(1, StablecoinPolicySupport.policyDelay(params));
        params.setStablecoinPolicyDelay(16);
        assertEquals(16, StablecoinPolicySupport.policyDelay(params));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> params.setStablecoinPolicyDelay(0));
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

    /**
     * A PQ key has two literal encodings (script address and PQAddress hex).
     * Legacy eligibility took the first eligible encoding, so a denylist entry
     * on one form could be overridden by the other while paying the denied
     * script. Hardened eligibility makes that denial final.
     */
    @Test
    void denylistVerdictIsFinalAcrossBothAddressEncodings() {
        String scriptAddress = "1BoatSLRHtKNngkdXEeobR76b53LETtpyT";
        String pqHex = "00" + "01" + "01" + "ab".repeat(32);

        StablecoinPolicy denyScript = policy(StablecoinPolicyMode.DENYLIST, List.of(scriptAddress));
        assertTrue(StablecoinPolicySupport.payoutEligible(denyScript,
                List.of(pqHex, scriptAddress), false), "legacy: the second encoding rescued a denied first one");
        assertFalse(StablecoinPolicySupport.payoutEligible(denyScript,
                List.of(pqHex, scriptAddress), true), "hardened: a denial on either encoding is final");
        assertFalse(StablecoinPolicySupport.payoutEligible(denyScript,
                List.of(scriptAddress, pqHex), true), "order must not matter");

        StablecoinPolicy denyHex = policy(StablecoinPolicyMode.DENYLIST, List.of(pqHex));
        assertFalse(StablecoinPolicySupport.payoutEligible(denyHex,
                List.of(scriptAddress, pqHex), true), "the hex form must deny the same key");

        StablecoinPolicy allowOnlyHex = policy(StablecoinPolicyMode.ALLOWLIST, List.of(pqHex));
        assertTrue(StablecoinPolicySupport.payoutEligible(allowOnlyHex,
                List.of(scriptAddress, pqHex), true), "an allowlist entry in either form still admits the key");

        StablecoinPolicy empty = policy(StablecoinPolicyMode.ALLOWLIST, List.of());
        assertFalse(StablecoinPolicySupport.payoutEligible(empty, List.of(scriptAddress), true),
                "an empty allowlist denies everyone");

        StablecoinPolicy clean = policy(StablecoinPolicyMode.DENYLIST, List.of());
        assertTrue(StablecoinPolicySupport.payoutEligible(clean, List.of(scriptAddress, pqHex), true));
        assertFalse(StablecoinPolicySupport.payoutEligible(clean, List.of(), true),
                "no derivable encoding must fail closed");
    }

    private StablecoinPolicy policy(StablecoinPolicyMode mode, List<String> entries) {
        StablecoinPolicy policy = new StablecoinPolicy();
        policy.setModeEnum(mode);
        policy.setEntries(entries.stream().map(StablecoinPolicy::addressHash).toList());
        policy.setListRoot(StablecoinPolicy.computeListRoot(policy.getEntries()));
        return policy;
    }

    private UserData row(String tokenid, Sha256Hash blockHash) {        StablecoinPolicy policy = new StablecoinPolicy();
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
