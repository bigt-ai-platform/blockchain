package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.StakeWeights;
import net.bigtai.core.Transaction;
import net.bigtai.params.TestParams;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.SlotService;

/**
 * C2/Medium (2026-12-23 review) regressions for the confirm-path chain state:
 * the boundary snapshot write must not be a no-op (the old 3-arg call passed a
 * null boundary beacon and returned early), and the inactivity-leak anchor must
 * be the canonical epoch-crossing beacon, not whichever beacon the batch
 * happened to contain.
 */
class ConfirmSnapshotLeakDomainTest {

    private final TestParams params = new TestParams();
    private final long spe = params.getSlotsPerEpoch();

    @Test
    void confirmPathWritesTheBoundarySnapshotAndNormalizesTheLeakAnchor() throws Exception {
        FakeStore store = new FakeStore();
        Block genesis = net.bigtai.core.UtilGeneseBlock.createGenesis(params);
        store.blocks.put(genesis.getHash(), genesis);
        long startChainlength = 3L * spe;
        long laterChainlength = 3L * spe + spe - 1L;
        Block crossing = beacon(genesis.getHash(), startChainlength, 4L * spe);
        Block later = beacon(crossing.getHash(), laterChainlength, 5L * spe);
        store.blocks.put(crossing.getHash(), crossing);
        store.blocks.put(later.getHash(), later);

        RecordingCasper casper = new RecordingCasper();
        set(casper, "networkParameters", params);

        List<Object[]> batch = new ArrayList<>();
        batch.add(new Object[] { laterChainlength, wrap(later) });
        BlockStoreService.applyConfirmedBeaconChainState(batch, spe, casper, store.proxy());

        // Snapshot: keyed by the slot election epoch (writer/reader contract)
        // and by the real boundary beacon; the active-set query used the
        // beacon's CHAIN epoch.
        String key = "posvalidators/" + SlotService.boundarySnapshotKey(
                (5L * spe) / spe - 1L, later.getHash());
        assertNotNull(store.pos.get(key),
                "the confirm-path snapshot write must not be a no-op");
        assertEquals(3L, store.queriedActiveEpoch,
                "the frozen validator set must be queried at the boundary's chain epoch");

        // Leak: the later beacon in the batch resolves to the canonical
        // crossing beacon at 3*spe, not to itself.
        assertEquals(List.of(2L), casper.leakEpochs);
        assertEquals(List.of(crossing.getHash()), casper.leakAnchors,
                "the leak must be anchored at the canonical epoch-crossing beacon");
    }

    private Block beacon(Sha256Hash prevReward, long chainlength, long slot) throws Exception {
        Block block = Block.setBlock7(params, prevReward, prevReward,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction reward = new Transaction(params);
        reward.setDataClassName("RewardInfo");
        reward.setData(new RewardInfo(prevReward, new HashSet<>(), chainlength).toByteArray());
        block.addTransaction(reward);
        SlotData sd = new SlotData(slot, slot / spe, 0L, prevReward);
        block.addTransaction(SlotDataCodec.toTransaction(params, sd));
        return block;
    }

    private BlockWrap wrap(Block block) {
        return new BlockWrap(block,
                BlockEvaluation.build(block.getHash(), 0, -1, 0, 0, 1, false), params);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                java.lang.reflect.Field f = type.getDeclaredField(name);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (NoSuchFieldException e) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static final class RecordingCasper extends CasperService {
        final List<Long> leakEpochs = new ArrayList<>();
        final List<Sha256Hash> leakAnchors = new ArrayList<>();

        @Override
        public void applyInactivityLeak(long epoch, Block boundaryBeacon, BlockStoreInterface store) {
            leakEpochs.add(epoch);
            leakAnchors.add(boundaryBeacon.getHash());
        }
    }

    private static final class FakeStore implements java.lang.reflect.InvocationHandler {
        final Map<String, byte[]> pos = new HashMap<>();
        final Map<Sha256Hash, Block> blocks = new HashMap<>();
        long queriedActiveEpoch = Long.MIN_VALUE;

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] arguments) {
            switch (method.getName()) {
                case "getActiveStakeDeposits":
                case "getActiveStakeDepositsOnAncestry": {
                    queriedActiveEpoch = (Long) arguments[0];
                    StakeRecord r = new StakeRecord(new byte[] { 0x11 },
                            StakeWeights.MIN_STAKE, null);
                    r.setActivatedEpoch(0);
                    return new ArrayList<>(List.of(r));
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
                case "getRewardChainLength":
                    return -1L;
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
