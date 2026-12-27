package net.bigtai.server.layer0.handler;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.KeyValue;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Token;
import net.bigtai.core.TokenKeyValues;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockInvalidException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.stablecoin.StablecoinPolicySupport;
import net.bigtai.store.BlockStoreInterface;

/**
 * L0 can create stablecoins since 2026-12-27, so the L0 side of the BIG bridge
 * must reject stablecoin value in CROSSTANGLE messages just like L1 does.
 */
class L0StablecoinBridgeGuardTest {

    private static final TestParams PARAMS = new TestParams();

    @Test
    void stablecoinOnEitherSideOfAnL0CrosstangleMessageIsRejected() throws Exception {
        String tokenid = Utils.HEX.encode(Sha256Hash.of("l0-bridge-stablecoin".getBytes()).getBytes());
        Sha256Hash tokenHash = Sha256Hash.of("l0-bridge-stablecoin-issuance".getBytes());
        Token first = tokenWithClass(tokenid, StablecoinPolicySupport.ASSET_CLASS_STABLECOIN, 0, tokenHash);
        Block anchor = anchorWithToken(tokenHash);
        Sha256Hash anchorHash = anchor.getHash();
        BlockStoreInterface store = branchStore(tokenid, anchor, first);

        Method reject = L0AnchorHandler.class.getDeclaredMethod("rejectStablecoinValue",
                byte[].class, BlockStoreInterface.class, Sha256Hash.class);
        reject.setAccessible(true);
        L0AnchorHandler handler = new L0AnchorHandler(null, null);

        InvocationTargetException thrown = assertThrows(InvocationTargetException.class,
                () -> reject.invoke(handler, Utils.HEX.decode(tokenid), store, anchorHash));
        assertTrue(thrown.getCause() instanceof BlockInvalidException,
                () -> {
                    Throwable cause = thrown.getCause();
                    StringBuilder message = new StringBuilder("stablecoin bridge value must be an Invalid verdict: ")
                            .append(cause);
                    while (cause != null) {
                        message.append(" <- ").append(cause.getClass().getName())
                                .append(": ").append(cause.getMessage());
                        cause = cause.getCause();
                    }
                    return message.toString();
                });
        assertTrue(thrown.getCause().getMessage().contains("cannot cross the bridge"));

        // Native BIG is always bridgeable.
        assertDoesNotThrow(() -> reject.invoke(handler,
                NetworkParameters.BIGT_AI_TOKENID, store, anchorHash));
    }

    private static Block anchorWithToken(Sha256Hash tokenHash) {
        Block anchor = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction rewardTx = new Transaction(PARAMS);
        rewardTx.setData(new net.bigtai.core.RewardInfo(Sha256Hash.ZERO_HASH,
                new HashSet<>(List.of(tokenHash)), 7L).toByteArray());
        anchor.addTransaction(rewardTx);
        anchor.invalidateTransactionHashes();
        return anchor;
    }

    private static BlockStoreInterface branchStore(String tokenid, Block anchor, Token... tokens)
            throws Exception {
        Sha256Hash anchorHash = anchor.getHash();
        Sha256Hash tokenHash = tokens[0].getBlockHash();
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTokenID(tokenid)).thenReturn(List.of(tokens));
        when(store.get(anchorHash)).thenReturn(anchor);
        when(store.getPosState(eq(ReferenceVerdicts.OUTCOME_SERVICE),
                eq("sum|" + Utils.HEX.encode(anchorHash.getBytes()))))
                .thenReturn(ReferenceVerdicts.frameSummary("B|1\nA|" + tokenHash + "\n"));
        return store;
    }

    private static Token tokenWithClass(String tokenid, String assetClass, long index,
            Sha256Hash blockHash) {
        Token token = new Token(tokenid, "T");
        token.setTokenindex(index);
        token.setAmount(BigInteger.TEN);
        token.setBlockHash(blockHash);
        token.setConfirmed(false);
        TokenKeyValues values = new TokenKeyValues();
        KeyValue kv = new KeyValue();
        kv.setKey(StablecoinPolicySupport.ASSET_CLASS_KEY);
        kv.setValue(assetClass);
        values.addKeyvalue(kv);
        token.setTokenKeyValues(values);
        return token;
    }
}
