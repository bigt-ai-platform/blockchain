package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * H-6 (phase-2 review): unconfirming a duplicate EXIT must restore the state
 * from BEFORE that EXIT, not clear the validator's lifecycle. The old revert
 * always called {@code clearStakeExit}, so the first EXIT's
 * {@code exiting=true} and its withdrawable epoch were wiped when a second
 * (duplicate) EXIT was reorged away.
 */
class ExitPreimageRevertTest {

    @Test
    void unconfirmingADuplicateExitRestoresThePriorExitState() throws Exception {
        NetworkParameters params = TestParams.get();
        byte[] pubkey = new byte[] { 4, 2 };
        RecordingStore store = new RecordingStore(params, pubkey);
        StakeService stake = new StakeService();
        set(stake, "networkParameters", params);

        long delay = StakeService.withdrawalDelayEpochs(params.getSlotsPerEpoch());
        Block first = exitBlock(params, store.genesis, pubkey, 1);
        Block duplicate = exitBlock(params, store.genesis, pubkey, 2);

        stake.applyExitBlock(first, store.proxy());
        stake.applyExitConfirmed(first, 5L, store.proxy());
        boolean exitingAfterFirst = store.exiting;
        long withdrawableAfterFirst = store.withdrawable;
        assertTrue(exitingAfterFirst, "precondition: the first EXIT marks the validator exiting");
        assertEquals(5L + delay, withdrawableAfterFirst);

        stake.applyExitBlock(duplicate, store.proxy());
        stake.applyExitConfirmed(duplicate, 7L, store.proxy());
        assertEquals(7L + delay, store.withdrawable, "precondition: the duplicate moved its own value");

        stake.revertExitBlock(duplicate, store.proxy());

        assertTrue(store.exiting,
                "H-6: the first EXIT still stands, so exiting must stay true");
        assertEquals(withdrawableAfterFirst, store.withdrawable,
                "H-6: the duplicate's revert must restore the first EXIT's withdrawable epoch");
    }

    private static Block exitBlock(NetworkParameters params, Block genesis, byte[] pubkey, long timeOffset)
            throws Exception {
        Block b = Block.createBlock(params, genesis, genesis);
        b.setBlockType(BlockType.BLOCKTYPE_EXIT);
        b.setTime(genesis.getTimeSeconds() + timeOffset);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.EXIT_DATA_CLASS);
        tx.setData(Json.jsonmapper().writeValueAsBytes(
                Map.of("pubkey", net.bigtai.core.Utils.HEX.encode(pubkey))));
        b.addTransaction(tx);
        return b;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static final class RecordingStore implements InvocationHandler {
        final Map<String, byte[]> pos = new HashMap<>();
        final Block genesis;
        final byte[] pubkey;
        final StakeRecord record;
        boolean exiting;
        boolean slashed;
        long withdrawable = -1L;

        RecordingStore(NetworkParameters params, byte[] pubkey) throws Exception {
            this.pubkey = pubkey;
            this.genesis = UtilGeneseBlock.createGenesis(params);
            this.record = new StakeRecord(pubkey, BigInteger.TEN, null);
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] arguments) {
            switch (method.getName()) {
                case "getStakeDeposit":
                    return java.util.Arrays.equals((byte[]) arguments[0], pubkey) ? record : null;
                case "updateStakeExit":
                    exiting = true;
                    withdrawable = (Long) arguments[1];
                    record.setExiting(true);
                    record.setWithdrawableEpoch(withdrawable);
                    return null;
                case "clearStakeExit":
                    exiting = false;
                    withdrawable = -1L;
                    record.setExiting(false);
                    record.setWithdrawableEpoch(-1L);
                    return null;
                case "setStakeLifecycleState":
                    slashed = (Boolean) arguments[1];
                    exiting = (Boolean) arguments[2];
                    withdrawable = (Long) arguments[3];
                    record.setSlashed(slashed);
                    record.setExiting(exiting);
                    record.setWithdrawableEpoch(withdrawable);
                    return null;
                case "savePosState":
                    pos.put(arguments[0] + "/" + arguments[1], (byte[]) arguments[2]);
                    return null;
                case "getPosState":
                    return pos.get(arguments[0] + "/" + arguments[1]);
                case "deletePosState":
                    pos.remove(arguments[0] + "/" + arguments[1]);
                    return null;
                case "get":
                    return genesis.getHash().equals(arguments[0]) ? genesis : null;
                case "getBlockEvaluationsByhashs":
                    return null;
                case "toString":
                    return "RecordingStore";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == arguments[0];
                default:
                    throw new UnsupportedOperationException(method.getName());
            }
        }
    }
}
