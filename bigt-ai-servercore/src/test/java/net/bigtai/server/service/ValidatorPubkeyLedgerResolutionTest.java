package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.core.ValidatorPubkeyIndex;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * VAL-4 (review of d843bc856): a confirmed STAKE's deposit key is indexed at
 * confirmation, so attestations resolve without a per-miss ledger scan that
 * junk gossip could force for every random hash.
 */
class ValidatorPubkeyLedgerResolutionTest {

    @AfterEach
    void tearDown() {
        ValidatorPubkeyIndex.clear();
        ValidatorPubkeyIndex.setFallback(null);
    }

    @Test
    void aConfirmedStakeKeyIsIndexedAtConfirmation() throws Exception {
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

        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getPosState":
                            return pos.get(args[0] + "/" + args[1]);
                        case "savePosState":
                            pos.put(args[0] + "/" + args[1], (byte[]) args[2]);
                            return null;
                        case "toString":
                            return "pos-store";
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        default:
                            return null;
                    }
                });

        Method remember = PosTransitionService.class.getDeclaredMethod("rememberStakeKey",
                Block.class, BlockStoreInterface.class);
        remember.setAccessible(true);
        remember.invoke(null, stake, store);

        assertArrayEquals(validator.getPubKey(),
                ValidatorPubkeyIndex.resolve(Utils.sha256hash160(validator.getPubKey())),
                "the confirmed STAKE key must resolve without a fallback scan");
    }
}
