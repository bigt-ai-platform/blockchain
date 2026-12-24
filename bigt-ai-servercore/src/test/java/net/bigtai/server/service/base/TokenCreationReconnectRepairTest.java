package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Token;
import net.bigtai.core.TokenInfo;
import net.bigtai.core.Transaction;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.handler.TokenCreationHandler;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.store.BlockStoreInterface;

/**
 * F1: a solid=2 TOKEN_CREATION re-delivery reconstructs the missing token row
 * from the block bytes, and a second re-delivery is a no-op.
 */
class TokenCreationReconnectRepairTest {

    private static final TestParams PARAMS = new TestParams();

    private static Block tokenBlock() {
        Token token = new Token("token-repair", "TokenRepair");
        token.setTokenindex(1);
        token.setDecimals(2);
        token.setDomainName("");
        token.setAmount(java.math.BigInteger.TEN);
        TokenInfo info = new TokenInfo();
        info.setToken(token);
        Transaction tx = new Transaction(PARAMS);
        tx.setDataClassName("TokenInfo");
        tx.setData(info.toByteArray());
        Block block = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TOKEN_CREATION.name(), 0, 0);
        block.addTransaction(tx);
        return block;
    }

    @Test
    void solidTwoReDeliveryRebuildsMissingTokenRowAndIsIdempotent() throws Exception {
        Block block = tokenBlock();
        BlockEvaluation eval = BlockEvaluation.build(block.getHash(), 0L, 1L, 0L, 0L, 2L, true);
        Map<Sha256Hash, Token> tokenRows = new LinkedHashMap<>();
        Map<String, Integer> outputRows = new LinkedHashMap<>();
        BlockStoreInterface store = (BlockStoreInterface) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getBlockEvaluationsByhashs":
                            return eval;
                        case "insertToken":
                            // Mirrors the database primary key on blockhash.
                            tokenRows.putIfAbsent((Sha256Hash) args[0], (Token) args[1]);
                            return null;
                        case "addUnspentTransactionOutput": {
                            for (Object o : (java.util.List<?>) args[0]) {
                                net.bigtai.core.UTXO u = (net.bigtai.core.UTXO) o;
                                outputRows.putIfAbsent(u.getBlockHash() + ":" + u.getTxHash() + ":"
                                        + u.getIndex(), 1);
                            }
                            return null;
                        }
                        case "toString":
                            return "TokenRepairStore";
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        default:
                            return null;
                    }
                });

        ServiceBaseCheck checker = new ServiceBaseCheck(null, PARAMS, mock(CacheBlockService.class), null);
        checker.handlerRegistry().register(BlockType.BLOCKTYPE_TOKEN_CREATION, new TokenCreationHandler());

        checker.solidifyBlock(block, SolidityState.getSuccessState(), false, store);
        assertEquals(1, tokenRows.size(), "re-delivery must rebuild exactly one missing token row");

        checker.solidifyBlock(block, SolidityState.getSuccessState(), false, store);
        assertEquals(1, tokenRows.size(), "a second re-delivery must be a no-op");
        assertEquals(1, tokenRows.get(block.getHash()).getTokenindex());
    }
}
