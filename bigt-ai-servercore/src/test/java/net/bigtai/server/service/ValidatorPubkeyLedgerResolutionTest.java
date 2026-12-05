package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * VAL-4/H7 (review 2026-12-05): attester keys must be resolvable from a branch's
 * confirmed STAKE blocks even when this node never applied that branch, so its
 * local stake table is not the source of identity.
 */
class ValidatorPubkeyLedgerResolutionTest {

    @Test
    void aConfirmedStakeBlockResolvesItsAttesterKeyWithoutALocalRow() throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        PQKey validator = PQKey.createNew();

        Block stake = Block.createBlock(params, genesis, genesis);
        stake.setBlockType(BlockType.BLOCKTYPE_STAKE);
        Transaction tx = new Transaction(params);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(validator.getPubKey().length);
            out.write(validator.getPubKey());
            out.writeInt(0);
        }
        tx.setData(bytes.toByteArray());
        stake.addTransaction(tx);

        Map<String, byte[]> ledger = new HashMap<>();
        ledger.put(stake.getHash() + ":" + Sha256Hash.of("confirming-beacon".getBytes()), new byte[] { 1 });

        BlockStoreInterface store = (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    if (method.getName().equals("getPosStateKeysByServicePrefix")) {
                        return ledger.keySet();
                    }
                    if (method.getName().equals("get")) {
                        return stake.getHash().equals(args[0]) ? stake : null;
                    }
                    if (method.getName().equals("toString")) {
                        return "ledger-store";
                    }
                    if (method.getName().equals("hashCode")) {
                        return System.identityHashCode(proxy);
                    }
                    if (method.getName().equals("equals")) {
                        return proxy == args[0];
                    }
                    return null;
                });

        assertArrayEquals(validator.getPubKey(),
                ValidatorPubkeyStore.lookupConfirmedStakeKey(store,
                        net.bigtai.core.Utils.sha256hash160(validator.getPubKey())),
                "the branch's STAKE block names the attester key");
        assertNull(ValidatorPubkeyStore.lookupConfirmedStakeKey(store,
                net.bigtai.core.Utils.sha256hash160(new byte[] { 1, 2, 3 })),
                "a different hash does not resolve");
    }
}
