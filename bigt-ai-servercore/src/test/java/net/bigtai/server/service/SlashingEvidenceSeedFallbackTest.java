package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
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
import net.bigtai.store.BlockStoreInterface;

/**
 * M8 (2026-12-01 review): a proposal-equivocation proof must be authenticated
 * with the CHAIN seed from the evidence container's ancestry. When that seed
 * cannot be derived, the evidence must fail closed — it must not fall back to
 * this node's {@code randao/fseed}/{@code fsep} checkpoint or its confirmed
 * tip, because two nodes at different local finality would then authenticate
 * different (or no) proposers for the same offence.
 */
class SlashingEvidenceSeedFallbackTest {

    private NetworkParameters params;
    private long spe;
    private PQKeyHolder validator;

    @BeforeEach
    void setUp() {
        params = TestParams.get();
        spe = params.getSlotsPerEpoch();
        validator = new PQKeyHolder();
    }

    @Test
    void aMissingChainSeedDoesNotAuthenticateFromTheLocalSeed() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        // Container in epoch 3 whose reward parent is NOT stored: the ancestry
        // walk cannot reach the epoch-1 seed boundary.
        Block container = beacon(genesis, 3 * spe + 1,
                Sha256Hash.of("missing-parent".getBytes()));

        FakeStore store = new FakeStore();
        store.blocks.put(genesis.getHash(), genesis);
        store.blocks.put(container.getHash(), container);
        StakeRecord active = new StakeRecord(validator.key,
                net.bigtai.core.StakeWeights.MIN_STAKE, null);
        active.setActivatedEpoch(0L);
        store.validators.add(active);
        // The shared evidence snapshot row IS present (so the test reaches the
        // seed step), and the node-local seed is set too. The old code used the
        // local seed; the chain-seed requirement must refuse instead.
        store.pos.put("posvalidators/validators_1", encoded(validator.key));
        store.pos.put("randao/fseed", "local-seed".getBytes(StandardCharsets.UTF_8));

        org.junit.jupiter.api.Assertions.assertThrows(
                net.bigtai.server.data.TransientCheckException.class,
                () -> StakeService.expectedProposerPubkeyForEvidence(container, 3 * spe + 1,
                        store.proxy(), spe),
                "without the chain seed the evidence must defer, not use randao/fseed");
    }

    @Test
    void theChainSeedStillAuthenticatesTheProposerWhenItIsDerivable() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block boundary = beacon(genesis, 1 * spe, genesis.getHash());
        Block container = beacon(boundary, 3 * spe + 1, boundary.getHash());

        FakeStore store = new FakeStore();
        store.blocks.put(genesis.getHash(), genesis);
        store.blocks.put(boundary.getHash(), boundary);
        store.blocks.put(container.getHash(), container);
        store.chainlengths.put(boundary.getHash(), 1 * spe);
        StakeRecord active = new StakeRecord(validator.key,
                net.bigtai.core.StakeWeights.MIN_STAKE, null);
        active.setActivatedEpoch(0L);
        store.validators.add(active);
        store.pos.put("posvalidators/validators_1", encoded(validator.key));
        // A different local seed must not matter: the ancestry names the boundary.
        store.pos.put("randao/fseed", "local-seed".getBytes(StandardCharsets.UTF_8));

        long idx = SlotService.selectProposerForSlot(3 * spe + 1, store.validators,
                boundary.getHash().getBytes());
        byte[] expected = store.validators.get((int) idx).getPubkey();
        byte[] elected = StakeService.expectedProposerPubkeyForEvidence(container, 3 * spe + 1,
                store.proxy(), spe);

        assertNotNull(elected, "a derivable chain seed must authenticate the evidence proposer");
        assertArrayEquals(expected, elected,
                "the evidence proposer must follow the container's ancestry seed, not the local one");
    }

    // ---- fixture -------------------------------------------------------------

    private Block beacon(Block parent, long slot, Sha256Hash prevRewardHash) throws Exception {
        Block b = Block.createBlock(params, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        b.setHeight(slot / Math.max(1, spe));
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(slot / Math.max(1, spe));
        ri.setPrevRewardHash(prevRewardHash);
        ri.setBlocks(new HashSet<>());
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        SlotData sd = new SlotData(slot, slot / Math.max(1, spe), 0, parent.getHash());
        b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        return b;
    }

    private static byte[] encoded(byte[] pubkey) {
        return (Utils.HEX.encode(pubkey) + ":" + net.bigtai.core.StakeWeights.MIN_STAKE + "::")
                .getBytes(StandardCharsets.UTF_8);
    }

    /** Small holder so the PQ key is created once per test without a field clash. */
    private static final class PQKeyHolder {
        final byte[] key;

        PQKeyHolder() {
            this.key = net.bigtai.core.PQKey.createNew().getPubKey();
        }
    }

    private static final class FakeStore implements InvocationHandler {
        final Map<Sha256Hash, Block> blocks = new HashMap<>();
        final Map<Sha256Hash, Long> chainlengths = new HashMap<>();
        final Map<String, byte[]> pos = new HashMap<>();
        final List<StakeRecord> validators = new ArrayList<>();

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            switch (method.getName()) {
                case "get":
                    return blocks.get(args[0]);
                case "getActiveStakeDeposits":
                case "getActiveStakeDepositsOnAncestry":
                    return new ArrayList<>(validators);
                case "getRewardChainLength": {
                    Long cl = chainlengths.get(args[0]);
                    return cl == null ? -1L : cl;
                }
                case "getMaxConfirmedReward":
                    return null;
                case "getPosState":
                    return pos.get(args[0] + "/" + args[1]);
                case "savePosState":
                    pos.put(args[0] + "/" + args[1], (byte[]) args[2]);
                    return null;
                case "deletePosState":
                    pos.remove(args[0] + "/" + args[1]);
                    return null;
                case "getPosStateByServicePrefix":
                case "getPosStateKeysByServicePrefix":
                    return new HashMap<String, byte[]>();
                case "deletePosStateByServiceKeyRange":
                    return null;
                case "toString":
                    return "FakeStore";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                default:
                    return defaultValue(method.getReturnType());
            }
        }
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive() || type == void.class) {
            return null;
        }
        if (type == boolean.class) {
            return Boolean.FALSE;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == double.class) {
            return 0d;
        }
        if (type == float.class) {
            return 0f;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == char.class) {
            return (char) 0;
        }
        return null;
    }
}
