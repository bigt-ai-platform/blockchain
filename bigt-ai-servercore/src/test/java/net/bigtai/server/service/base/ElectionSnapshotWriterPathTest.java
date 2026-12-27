package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import com.fasterxml.jackson.databind.ObjectMapper;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.SlotService;
import net.bigtai.store.BlockStoreInterface;

/**
 * K4/K6 (second review): drive the REAL writer used by the confirm path
 * ({@link ServiceVerifyReward#processConfirmedPosState}) instead of calling
 * {@code snapshotValidatorsForEpoch} directly. A boundary beacon carrying a
 * non-null RewardInfo and SlotData must write the {@code _chain} row, and a
 * deposit still inside its activation delay must not be frozen into it.
 */
class ElectionSnapshotWriterPathTest {

    private NetworkParameters params;
    private long spe;
    private ServiceVerifyReward verifier;
    private FakeStore store;

    @BeforeEach
    void setUp() throws Exception {
        params = TestParams.get();
        spe = params.getSlotsPerEpoch();
        SlotService slotService = new SlotService();
        @SuppressWarnings("unchecked")
        ObjectProvider<SlotService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(slotService);
        verifier = new ServiceVerifyReward(null, params, null, new ObjectMapper());
        verifier.setSlotServiceProvider(provider);
        store = new FakeStore();
    }

    @AfterEach
    void tearDown() {
    }

    @Test
    void theConfirmWriterFreezesTheChainDerivedBoundaryRow() throws Exception {
        // The boundary at chain epoch 2 feeds the first G2 epoch (3).
        store.activationEpoch = 10; // the only NEW deposit joins at chain epoch 10
        StakeRecord base = new StakeRecord(new byte[] { 0x11 },
                net.bigtai.core.StakeWeights.MIN_STAKE, null);
        base.setActivatedEpoch(0L);
        byte[] future = new byte[] { 0x5A };
        store.future = new StakeRecord(future, net.bigtai.core.StakeWeights.MIN_STAKE, null);
        store.future.setActivatedEpoch(0L);
        store.active.add(base);
        store.active.add(store.future);

        Block beacon = beacon(2 * spe, 6 * spe);
        store.put(beacon);
        invokeWriter(beacon);

        String key = "posvalidators/" + SlotService.boundarySnapshotKey(5L, beacon.getHash());
        byte[] frozen = store.pos.get(key);
        assertNotNull(frozen, "the real writer must write the boundary-keyed _chain row");
        assertFalse(new String(frozen, java.nio.charset.StandardCharsets.UTF_8)
                .contains(Utils.HEX.encode(future)),
                "a deposit activated at chain epoch 10 must not enter the epoch-2 boundary set");

        // C2 follow-up: prove the wall-slot key convention is not a dangling
        // duplicate domain. A real reader on the next epoch's ancestry resolves
        // the exact boundary row this writer produced and selects the frozen
        // validator, not the later-activating deposit.
        Block anchor = beacon(beacon.getHash(), 2 * spe + 1, 7 * spe);
        store.put(anchor);
        org.junit.jupiter.api.Assertions.assertEquals(beacon.getHash(),
                net.bigtai.server.service.RandaoService.boundaryHashForSnapshot(
                        anchor, 7 * spe, spe, store.proxy()),
                "the reader must resolve the same boundary beacon the writer keyed");
        List<StakeRecord> selected = SlotService.getValidatorSnapshot(5L,
                net.bigtai.server.service.RandaoService.boundaryHashForSnapshot(
                        anchor, 7 * spe, spe, store.proxy()),
                store.proxy(), spe);
        assertNotNull(selected, "the reader must load the frozen boundary row");
        assertTrue(new String(frozen, java.nio.charset.StandardCharsets.UTF_8)
                        .contains(Utils.HEX.encode(base.getPubkey())),
                "the frozen set must contain the active validator");

        // At the deposit's activation epoch the same writer freezes it.
        Block later = beacon(10 * spe, 12 * spe);
        store.put(later);
        invokeWriter(later);
        byte[] included = store.pos.get("posvalidators/"
                + SlotService.boundarySnapshotKey(11L, later.getHash()));
        assertNotNull(included);
        assertTrue(new String(included, java.nio.charset.StandardCharsets.UTF_8)
                .contains(Utils.HEX.encode(future)),
                "at its activation epoch the deposit may enter the snapshot");
    }

    private void invokeWriter(Block beacon) throws Exception {
        Method m = ServiceVerifyReward.class.getDeclaredMethod("processConfirmedPosState",
                java.util.Collection.class, BlockStoreInterface.class);
        m.setAccessible(true);
        List<BlockWrap> wraps = new ArrayList<>();
        wraps.add(new BlockWrap(beacon,
                BlockEvaluation.build(beacon.getHash(), 0, 0, 0, 0, 0, true), params));
        m.invoke(verifier, wraps, store.proxy());
    }

    private Block beacon(long chainlength, long slot) throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        return beacon(genesis.getHash(), chainlength, slot);
    }

    private Block beacon(Sha256Hash prevReward, long chainlength, long slot) throws Exception {
        Block parent = store.blocks.get(prevReward);
        Block b = Block.createBlock(params, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(prevReward);
        ri.setBlocks(new java.util.HashSet<>());
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        SlotData sd = new SlotData(slot, slot / spe, 1, prevReward);
        b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        return b;
    }

    private static final class FakeStore implements java.lang.reflect.InvocationHandler {
        final Map<String, byte[]> pos = new HashMap<>();
        final Map<Sha256Hash, Block> blocks = new HashMap<>();
        final List<StakeRecord> active = new ArrayList<>();
        long activationEpoch = 0;
        StakeRecord future;

        void put(Block b) {
            blocks.put(b.getHash(), b);
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] arguments) {
            switch (method.getName()) {
                case "getActiveStakeDeposits":
                case "getActiveStakeDepositsOnAncestry": {
                    long epoch = (Long) arguments[0];
                    List<StakeRecord> out = new ArrayList<>();
                    for (StakeRecord r : active) {
                        if (r == future && epoch < activationEpoch) {
                            continue; // still inside its activation delay
                        }
                        out.add(r);
                    }
                    return out;
                }
                case "getPosState":
                    return pos.get(arguments[0] + "/" + arguments[1]);
                case "savePosState":
                    pos.put(arguments[0] + "/" + arguments[1], (byte[]) arguments[2]);
                    return null;
                case "deletePosState":
                    pos.remove(arguments[0] + "/" + arguments[1]);
                    return null;
                case "get":
                    return blocks.get(arguments[0]);
                case "getMaxConfirmedReward":
                    return null;
                case "toString":
                    return "FakeStore";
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
