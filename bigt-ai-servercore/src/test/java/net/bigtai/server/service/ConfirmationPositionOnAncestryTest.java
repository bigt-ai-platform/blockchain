package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.base.SettlementReferences;

/**
 * VAL-7 (review 2026-12-05): the slashing-refund release epoch must be the
 * position at which the SPENDING block's ancestry confirmed the container, not
 * this node's local confirmation row.
 */
class ConfirmationPositionOnAncestryTest {

    @Test
    void theConfirmingBeaconPositionIsReturnedFromTheAncestry() throws Exception {
        NetworkParameters params = TestParams.get();
        long slots = params.getSlotsPerEpoch();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Sha256Hash container = Sha256Hash.of("slashing-container".getBytes());
        Set<Sha256Hash> refs = new HashSet<>();
        refs.add(container);
        Block anchor = beacon(params, genesis, 4 * slots, refs);

        assertEquals(4 * slots, SettlementReferences.confirmationChainlengthOnAncestry(
                container, anchor.getHash(), store(genesis, anchor, container)),
                "the confirming beacon's own chainlength is the release position");
        assertEquals(-1, SettlementReferences.confirmationChainlengthOnAncestry(
                Sha256Hash.of("other-container".getBytes()), anchor.getHash(), store(genesis, anchor, container)),
                "an unconfirmed container has no position on this ancestry");
    }

    private static Block beacon(NetworkParameters params, Block parent, long chainlength,
            Set<Sha256Hash> refs) throws Exception {
        Block b = Block.createBlock(params, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(parent.getHash(), refs, chainlength).toByteArray());
        b.addTransaction(tx);
        return b;
    }

    private static net.bigtai.store.BlockStoreInterface store(Block genesis, Block anchor, Sha256Hash container) {
        return (net.bigtai.store.BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                ConfirmationPositionOnAncestryTest.class.getClassLoader(),
                new Class<?>[] { net.bigtai.store.BlockStoreInterface.class },
                (proxy, method, args) -> {
                    if (method.getName().equals("get")) {
                        if (anchor.getHash().equals(args[0])) {
                            return anchor;
                        }
                        if (genesis.getHash().equals(args[0])) {
                            return genesis;
                        }
                        return null;
                    }
                    if (method.getName().equals("getPosState")
                            && "refout".equals(args[0])
                            && ("sum|" + net.bigtai.core.Utils.HEX.encode(anchor.getHash().getBytes()))
                                    .equals(args[1])) {
                        return net.bigtai.server.service.base.ReferenceVerdicts.frameSummary(
                                "B|1\nA|" + container + "\n");
                    }
                    if (method.getName().equals("toString")) {
                        return "confirmation-position-store";
                    }
                    if (method.getName().equals("hashCode")) {
                        return System.identityHashCode(proxy);
                    }
                    if (method.getName().equals("equals")) {
                        return proxy == args[0];
                    }
                    return null;
                });
    }
}
