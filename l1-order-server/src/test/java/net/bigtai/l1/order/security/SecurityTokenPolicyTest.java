package net.bigtai.l1.order.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import net.bigtai.core.BlockType;
import net.bigtai.core.KeyValue;
import net.bigtai.core.SecurityProfile;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Token;
import net.bigtai.core.TokenInfo;
import net.bigtai.core.TokenKeyValues;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.SolidityState;
import net.bigtai.store.BlockStoreInterface;

/**
 * H-C: the security supply cap must be a function of the issuance chain, not
 * of this node's current unspent outputs, and a reissue may not raise the
 * charter's authorized amount.
 */
class SecurityTokenPolicyTest {

    private static final String TOKENID = "aa11";

    private static final TestParams PARAMS = new TestParams() {
        @Override
        public java.util.EnumSet<BlockType> getAllowedBlockTypes() {
            return java.util.EnumSet.allOf(BlockType.class);
        }
    };

    private static Token issuance(long index, long amount, long authorized, Sha256Hash prev) {
        Token t = new Token(TOKENID, "ACME");
        t.setTokenindex(index);
        t.setAmount(BigInteger.valueOf(amount));
        t.setPrevblockhash(prev);
        t.setBlockHash(Sha256Hash.of(("issuance-" + index + "-" + amount + "-" + authorized)
                .getBytes(StandardCharsets.UTF_8)));
        TokenKeyValues values = new TokenKeyValues();
        put(values, SecurityProfile.ASSET_CLASS_KEY, SecurityProfile.EQUITY);
        put(values, "asset.issuer", "issuer");
        put(values, "asset.legalDocHash", "legal");
        put(values, "asset.authorizedShares", Long.toString(authorized));
        t.setTokenKeyValues(values);
        return t;
    }

    private static void put(TokenKeyValues values, String key, String value) {
        KeyValue kv = new KeyValue();
        kv.setKey(key);
        kv.setValue(value);
        values.addKeyvalue(kv);
    }

    private static SolidityState.State validate(Token token, BlockStoreInterface store) throws Exception {
        TokenInfo info = new TokenInfo();
        info.setToken(token);
        return new SecurityTokenPolicy().validate(info, PARAMS, store, false).getState();
    }

    @Test
    void theCapBindsCumulativeIssuanceNotTheCurrentUnspentSupply() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        Token first = issuance(0, 40, 100, null);
        Token second = issuance(1, 40, 100, first.getBlockHash());
        when(store.getTokenByBlockHash(first.getBlockHash())).thenReturn(first);
        when(store.getTokenByBlockHash(second.getBlockHash())).thenReturn(second);
        // Nothing is unspent any more (all moved into escrow): the old check
        // would have seen an empty supply and admitted any reissue.

        assertEquals(SolidityState.State.Success, validate(issuance(2, 20, 100, second.getBlockHash()), store));
        assertEquals(SolidityState.State.Invalid, validate(issuance(2, 21, 100, second.getBlockHash()), store));
    }

    @Test
    void aReissueCannotRaiseTheChartersAuthorizedAmount() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        Token charter = issuance(0, 100, 100, null);
        when(store.getTokenByBlockHash(charter.getBlockHash())).thenReturn(charter);

        assertEquals(SolidityState.State.Invalid, validate(issuance(1, 50, 1000, charter.getBlockHash()), store));
    }

    @Test
    void aMissingEarlierIssuanceDefers() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        Sha256Hash absent = Sha256Hash.of("absent".getBytes(StandardCharsets.UTF_8));

        assertEquals(SolidityState.State.MissingPredecessor, validate(issuance(1, 1, 100, absent), store));
    }
}
