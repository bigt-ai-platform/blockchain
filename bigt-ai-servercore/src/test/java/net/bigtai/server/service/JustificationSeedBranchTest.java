package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * C-B follow-up (2026-12-08 review): a seed keyed only by {@code boundary(E)}
 * still collides for two branches that share the epoch boundary but diverge
 * inside the vote-inclusion window.
 *
 * <p>Branch A embeds a valid vote for epoch 1 at chainlength
 * {@code (1 + W) * slotsPerEpoch} (the last position that may count). Branch B
 * shares the same {@code boundary(1)} but carries no vote. If the seed were
 * keyed by {@code boundary(1)}, B's "not justified" row would overwrite A's and
 * A would stop seeing its own vote after a reorg. The seed is now keyed by the
 * block where epoch 1 freezes, so the two branches cannot share a row.
 */
class JustificationSeedBranchTest {

    private NetworkParameters params;
    private CasperService casper;
    private FakeStore store;
    private BlockStoreInterface bs;
    private long spe;
    private PQKey validator;

    @BeforeEach
    void setUp() throws Exception {
        params = TestParams.get();
        spe = params.getSlotsPerEpoch();
        casper = new CasperService();
        Field field = CasperService.class.getDeclaredField("networkParameters");
        field.setAccessible(true);
        field.set(casper, params);
        store = new FakeStore();
        bs = store.proxy();
        validator = PQKey.createNew();
        store.stakes.add(new StakeRecord(validator.getPubKey(), BigInteger.TEN, new byte[] { 4 }));
        CasperService.useAttestationPolicy(params);
    }

    @Test
    void branchesThatShareBoundaryOneDoNotShareItsFrozenSeed() throws Exception {
        long sharedThrough = 1L * spe;
        long tipChainlength = 12L * spe;
        long freezeChainlength = (1L + CasperService.JUSTIFICATION_INCLUSION_WINDOW_EPOCHS) * spe;

        store.buildSharedPrefix(sharedThrough);
        Block genesis = store.blockAt("shared", 0L);
        Block epochOneBoundary = store.blockAt("shared", sharedThrough);
        AttestationData vote = signedVote(validator, 1L, 0L,
                epochOneBoundary.getHash(), genesis.getHash());
        store.buildBranch("A", sharedThrough + 1L, tipChainlength, freezeChainlength, vote);
        store.buildBranch("B", sharedThrough + 1L, tipChainlength, -1L, null);
        Block tipA = store.blockAt("A", tipChainlength);
        Block tipB = store.blockAt("B", tipChainlength);

        // Query the branch WITHOUT the vote first. Under the old boundary key
        // this write was the one a later branch A read.
        Set<Long> justifiedB = CasperService.justifiedOnAncestry(tipB.getHash(),
                tipChainlength, new CasperService.IncludedVotes(), tipB.getHash(), spe, bs);
        Set<Long> justifiedA = CasperService.justifiedOnAncestry(tipA.getHash(),
                tipChainlength, new CasperService.IncludedVotes(), tipA.getHash(), spe, bs);

        assertFalse(justifiedB.contains(1L), "branch B has no vote for epoch 1");
        assertTrue(justifiedA.contains(1L),
                "branch A's own in-window vote must not be hidden by branch B's seed");

        Sha256Hash freezeA = casper.boundaryOnAncestry(tipA, 1L
                + CasperService.JUSTIFICATION_INCLUSION_WINDOW_EPOCHS, bs);
        Sha256Hash freezeB = casper.boundaryOnAncestry(tipB, 1L
                + CasperService.JUSTIFICATION_INCLUSION_WINDOW_EPOCHS, bs);
        assertNotEquals(freezeA, freezeB, "the branches freeze epoch 1 at different blocks");
        assertNotEquals(epochOneBoundary.getHash(), freezeA,
                "the freeze block is after boundary(1), not boundary(1) itself");
        assertTrue(store.posState.containsKey("casper/jstate_1_" + freezeA));
        assertTrue(store.posState.containsKey("casper/jstate_1_" + freezeB));
    }

    private AttestationData signedVote(PQKey key, long targetEpoch, long sourceEpoch,
            Sha256Hash target, Sha256Hash source) {
        AttestationData a = new AttestationData();
        a.setEpoch(targetEpoch);
        a.setSourceEpoch(sourceEpoch);
        a.setTargetEpoch(targetEpoch);
        a.setBeaconBlockHash(target);
        a.setTargetCheckpoint(target);
        a.setSourceCheckpoint(source);
        a.setValidatorPubkey(key.getPubKey());
        a.setSlot(AttestationData.assignedSlot(key.getPubKey(), targetEpoch, params.getSlotsPerEpoch()));
        AttestationSigner.sign(a, key, params);
        net.bigtai.core.ValidatorPubkeyIndex.register(key.getPubKey());
        return a;
    }

    /** Minimal reward-chain + pos_state + stake view with a shared prefix. */
    private final class FakeStore implements InvocationHandler {
        final Map<Sha256Hash, Block> blocks = new HashMap<>();
        final Map<String, Block> byPosition = new HashMap<>();
        final Map<String, byte[]> posState = new HashMap<>();
        final List<StakeRecord> stakes = new ArrayList<>();
        Sha256Hash sharedTip;

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, this);
        }

        void buildSharedPrefix(long toChainlength) throws Exception {
            Block genesis = Block.setBlock7(params, Sha256Hash.ZERO_HASH,
                    Sha256Hash.of("shared-genesis".getBytes(StandardCharsets.UTF_8)),
                    BlockType.BLOCKTYPE_INITIAL.name(), 0, 0);
            RewardInfo genesisRi = new RewardInfo(Sha256Hash.ZERO_HASH, new HashSet<>(), 0);
            Transaction genesisTx = new Transaction(params);
            genesisTx.setDataClassName("RewardInfo");
            genesisTx.setData(genesisRi.toByteArray());
            genesis.addTransaction(genesisTx);
            put("shared", 0L, genesis);
            Block prev = genesis;
            for (long cl = 1L; cl <= toChainlength; cl++) {
                Block b = block(prev, "shared", 0L, cl, -1L, null);
                put("shared", cl, b);
                prev = b;
            }
            sharedTip = prev.getHash();
        }

        void buildBranch(String name, long fromChainlength, long toChainlength,
                long voteChainlength, AttestationData vote) throws Exception {
            Block prev = blocks.get(sharedTip);
            for (long cl = fromChainlength; cl <= toChainlength; cl++) {
                Block b = block(prev, name, name.hashCode(), cl, voteChainlength, vote);
                put(name, cl, b);
                prev = b;
            }
        }

        private Block block(Block prev, String name, long branchSalt, long chainlength,
                long voteChainlength, AttestationData vote) throws Exception {
            Block b = Block.setBlock7(params, prev.getHash(), prev.getHash(),
                    BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
            // Keep sibling branches distinct even when their content matches.
            b.setTime(1_600_000_000L + branchSalt * 100_000L + chainlength);
            RewardInfo ri = new RewardInfo(prev.getHash(), new HashSet<>(), chainlength);
            Transaction tx = new Transaction(params);
            tx.setDataClassName("RewardInfo");
            tx.setData(ri.toByteArray());
            b.addTransaction(tx);
            if (vote != null && chainlength == voteChainlength) {
                SlotData sd = new SlotData(vote.getSlot(), vote.getEpoch(), 0L, prev.getHash());
                sd.setAttestations(new ArrayList<>(List.of(vote)));
                sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
                b.addTransaction(SlotDataCodec.toTransaction(params, sd));
            }
            b.invalidateTransactionHashes();
            return b;
        }

        private void put(String name, long chainlength, Block block) {
            blocks.put(block.getHash(), block);
            byPosition.put(name + ":" + chainlength, block);
        }

        Block blockAt(String name, long chainlength) {
            return byPosition.get(name + ":" + chainlength);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            switch (method.getName()) {
                case "get":
                    return blocks.get(args[0]);
                case "getRewardChainLength": {
                    Block b = blocks.get(args[0]);
                    if (b == null) {
                        return -1L;
                    }
                    try {
                        return new RewardInfo().parseChecked(b.getTransactions().get(0).getData())
                                .getChainlength();
                    } catch (Exception e) {
                        return -1L;
                    }
                }
                case "getRewardConfirmed":
                    return blocks.containsKey(args[0]);
                case "getMaxConfirmedReward":
                    return null;
                case "savePosState":
                    posState.put(args[0] + "/" + args[1], (byte[]) args[2]);
                    return null;
                case "getPosState":
                    return posState.get(args[0] + "/" + args[1]);
                case "getPosStateByServicePrefix": {
                    String svc = args[0] + "/";
                    String prefix = (String) args[1];
                    Map<String, byte[]> out = new HashMap<>();
                    for (Map.Entry<String, byte[]> e : posState.entrySet()) {
                        if (e.getKey().startsWith(svc)
                                && e.getKey().substring(svc.length()).startsWith(prefix)) {
                            out.put(e.getKey().substring(svc.length()), e.getValue());
                        }
                    }
                    return out;
                }
                case "getPosStateKeysByServicePrefix": {
                    String svc = args[0] + "/";
                    String prefix = (String) args[1];
                    Set<String> out = new LinkedHashSet<>();
                    for (String key : posState.keySet()) {
                        if (key.startsWith(svc)
                                && key.substring(svc.length()).startsWith(prefix)) {
                            out.add(key.substring(svc.length()));
                        }
                    }
                    return out;
                }
                case "getActiveStakeDeposits":
                case "getActiveStakeDepositsOnAncestry":
                    return stakes;
                case "toString":
                    return "FakeStore(seed-branch)";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                default:
                    return defaultValue(method.getReturnType());
            }
        }

        private Object defaultValue(Class<?> type) {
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
}
