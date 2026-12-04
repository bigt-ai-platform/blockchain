package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeBond;
import net.bigtai.core.Transaction;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * P2 (2026-12-08 review) stake freeze: the weight used to re-derive an earlier
 * epoch must be the weight as of that epoch's end, derived from the CHAIN.
 *
 * <p>The stored {@code burned_at} value is whichever confirmation this node
 * applied first; it is not a consensus fact. These tests store a deliberately
 * EARLY position in the bond row and prove the reader ignores it: only the
 * burning block's position on the requested ancestry decides visibility.
 */
class StakeBurnPositionBoundTest {

    private final NetworkParameters params = TestParams.get();
    private final Map<Sha256Hash, Block> blocks = new HashMap<>();
    private final Sha256Hash genesisHash;
    private final Sha256Hash earlyHash;
    private final Sha256Hash burnHash;

    StakeBurnPositionBoundTest() throws Exception {
        Block genesis = block(Sha256Hash.ZERO_HASH, BlockType.BLOCKTYPE_INITIAL, 0);
        Block early = block(genesis.getHash(), BlockType.BLOCKTYPE_BEACON, 50);
        Block burn = block(early.getHash(), BlockType.BLOCKTYPE_BEACON, 100);
        genesisHash = genesis.getHash();
        earlyHash = early.getHash();
        burnHash = burn.getHash();
        blocks.put(genesisHash, genesis);
        blocks.put(earlyHash, early);
        blocks.put(burnHash, burn);
    }

    @Test
    void aBurnAfterTheEpochBoundaryIsNotVisibleOnThatEpoch() throws Exception {
        // The bond row claims cl 40 (before the bound), but the burning block is
        // at cl 100. The row must not win: the burn is after cl 50.
        assertFalse(StakeService.burnVisibleOnAncestry(bond(), earlyHash, 50L, store()),
                "a burn at cl 100 must not reduce the weight at cl 50");
    }

    @Test
    void aBurnAtOrBeforeTheBoundIsVisible() throws Exception {
        assertTrue(StakeService.burnVisibleOnAncestry(bond(), burnHash, 100L, store()),
                "a burn at the bound is part of that epoch");
        assertTrue(StakeService.burnVisibleOnAncestry(bond(), burnHash, 150L, store()),
                "a later anchor still sees an earlier burn");
    }

    @Test
    void aMissingAncestryBlockDefers() {
        assertThrows(net.bigtai.server.data.TransientCheckException.class,
                () -> StakeService.burnVisibleOnAncestry(bond(),
                        Sha256Hash.of("missing".getBytes()), 50L, store()),
                "missing chain data must defer, not guess a burn position");
    }

    private StakeBond bond() {
        StakeBond bond = new StakeBond();
        bond.setBlockHash(Sha256Hash.of("stake-block".getBytes()));
        bond.setTxHash(Sha256Hash.of("stake-tx".getBytes()));
        bond.setOutputIndex(0);
        bond.setPubkey(new byte[] { 1, 2, 3 });
        bond.setAmount(java.math.BigInteger.TEN);
        // Deliberately wrong/early: the reader must use the chain position.
        bond.setBurnedAt(40L);
        bond.setBurnedBy(burnHash);
        return bond;
    }

    private Block block(Sha256Hash prev, BlockType type, long chainlength) throws Exception {
        Block block = Block.setBlock7(params, prev,
                Sha256Hash.of(("branch-" + chainlength).getBytes()),
                type.name(), 0, 0);
        RewardInfo ri = new RewardInfo(prev, new HashSet<>(), chainlength);
        Transaction tx = new Transaction(params);
        tx.setDataClassName("RewardInfo");
        tx.setData(ri.toByteArray());
        block.addTransaction(tx);
        return block;
    }

    private BlockStoreInterface store() {
        InvocationHandler handler = new InvocationHandler() {
            @Override
            public Object invoke(Object proxy, Method method, Object[] args) {
                switch (method.getName()) {
                    case "get":
                        return blocks.get(args[0]);
                    case "getStakeBondBurns":
                        return new java.util.ArrayList<Sha256Hash>();
                    case "getStakeBondBurnPosition":
                        // P2 must not consult this node-local hint.
                        throw new AssertionError("burn position hint must not be read");
                    case "toString":
                        return "BurnPositionStore";
                    case "hashCode":
                        return System.identityHashCode(proxy);
                    case "equals":
                        return proxy == args[0];
                    default:
                        if (method.getReturnType() == boolean.class) {
                            return false;
                        }
                        if (method.getReturnType() == long.class) {
                            return -1L;
                        }
                        return null;
                }
            }
        };
        return (BlockStoreInterface) Proxy.newProxyInstance(
                StakeBurnPositionBoundTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class }, handler);
    }
}
