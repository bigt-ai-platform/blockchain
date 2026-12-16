package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
 * Follow-up review finding 1 (2026-12-08): the justification walk started at
 * the inclusion tip even when that tip was a strict ANCESTOR of the target.
 *
 * <p>{@code justifiedOnAncestry} is called from the slot-tick finality path
 * with {@code currentInclusionTip(store, target.blockHash)}, which is the
 * highest CONFIRMED reward. That block can be below an unconfirmed checkpoint
 * beacon. Starting the walk there recorded the ancestor as
 * {@code boundary(e)} for every epoch above its chainlength and skipped every
 * vote embedded between the ancestor and the target. The justified set then
 * depended on how far this node's confirmed tip lagged, and frozen seeds were
 * saved under the wrong (lower) freeze block.
 *
 * <p>This test builds the same chain in two stores and queries the target with
 * (a) a strict-ancestor inclusion tip and (b) the target itself. Both the
 * justified set and every persisted {@code jstate_} row must agree.
 */
class JustificationInclusionTipBelowTargetTest {

    private NetworkParameters params;
    private CasperService casper;
    private long spe;
    private PQKey validator;
    private AttestationData vote;
    private Sha256Hash epochBoundary;
    private Sha256Hash genesis;

    @BeforeEach
    void setUp() throws Exception {
        params = TestParams.get();
        spe = params.getSlotsPerEpoch();
        casper = new CasperService();
        Field field = CasperService.class.getDeclaredField("networkParameters");
        field.setAccessible(true);
        field.set(casper, params);
        validator = PQKey.createNew();
        CasperService.useAttestationPolicy(params);
        CasperService.clearJustifiedOnAncestryCache();

        // Build the vote from a template chain. Blocks below the embedding
        // position are identical in every later store, so these hashes hold.
        FakeStore template = new FakeStore();
        template.buildChain(25L * spe, -1L, null);
        epochBoundary = template.blockAt(15L * spe).getHash();
        genesis = template.blockAt(0L).getHash();
        vote = signedVote(15L, 0L, epochBoundary, genesis);
    }

    @Test
    void anInclusionTipBelowTheTargetGivesTheSameAnswerAsTheTargetItself()
            throws Exception {
        FakeStore store = new FakeStore();
        store.buildChain(25L * spe, 20L * spe, vote);
        Sha256Hash targetHash = store.blockAt(25L * spe).getHash();
        Sha256Hash ancestorInclusionTip = store.blockAt(14L * spe).getHash();

        // Query 1: the confirmed tip is a strict ancestor of the target.
        Set<Long> justifiedWithAncestor = CasperService.justifiedOnAncestry(
                targetHash, 25L * spe, new CasperService.IncludedVotes(), ancestorInclusionTip, spe,
                store.proxy());
        Map<String, byte[]> seedsWithAncestor = snapshot(store.posState);

        // Query 2: the same chain, no saved seeds, inclusion tip at the target.
        store.posState.clear();
        CasperService.clearJustifiedOnAncestryCache();
        Set<Long> justifiedWithTarget = CasperService.justifiedOnAncestry(
                targetHash, 25L * spe, new CasperService.IncludedVotes(), targetHash, spe,
                store.proxy());
        Map<String, byte[]> seedsWithTarget = snapshot(store.posState);

        assertTrue(justifiedWithTarget.contains(15L),
                "the in-window vote above the old inclusion tip must justify epoch 15");
        assertEquals(justifiedWithTarget, justifiedWithAncestor,
                "a confirmed tip below the target must not change the justified set");
        assertEquals(seedsWithTarget.keySet(), seedsWithAncestor.keySet(),
                "frozen seeds must be keyed by the epoch's real freeze block");
        assertSeedsEqual(seedsWithTarget, seedsWithAncestor);
        assertTrue(seedsWithAncestor.keySet().stream()
                        .anyMatch(key -> key.startsWith("casper/jstate_14_")),
                "the frozen epoch must have been persisted");
        String seed14 = seedsWithAncestor.keySet().stream()
                .filter(key -> key.startsWith("casper/jstate_14_"))
                .findFirst().orElse("");
        assertFalse(seed14.endsWith("_" + ancestorInclusionTip),
                "epoch 14 freezes above the stale inclusion tip; its seed must use "
                        + "the real freeze block");
    }

    @Test
    void anInclusionTipOnAnotherBranchIsDeferred() throws Exception {
        FakeStore other = new FakeStore();
        other.buildChain(25L * spe, 20L * spe, vote);
        other.fork(1L, 14L * spe, "sibling");
        Sha256Hash targetHash = other.blockAt(25L * spe).getHash();
        Sha256Hash siblingTip = other.blockAt("sibling", 14L * spe).getHash();

        net.bigtai.server.data.TransientCheckException thrown =
                org.junit.jupiter.api.Assertions.assertThrows(
                        net.bigtai.server.data.TransientCheckException.class,
                        () -> CasperService.justifiedOnAncestry(targetHash, 25L * spe,
                                new CasperService.IncludedVotes(), siblingTip, spe, other.proxy()));
        assertTrue(thrown.getMessage().contains("is not on"),
                "a sibling inclusion tip is deferred as a competing chain view");
    }

    private void assertSeedsEqual(Map<String, byte[]> expected, Map<String, byte[]> actual) {
        for (Map.Entry<String, byte[]> entry : expected.entrySet()) {
            byte[] other = actual.get(entry.getKey());
            assertTrue(other != null, "missing seed " + entry.getKey());
            assertEquals(new String(entry.getValue(), StandardCharsets.UTF_8),
                    new String(other, StandardCharsets.UTF_8),
                    "seed contents must not depend on the inclusion tip: "
                            + entry.getKey());
        }
    }

    private Map<String, byte[]> snapshot(Map<String, byte[]> posState) {
        Map<String, byte[]> out = new HashMap<>();
        for (Map.Entry<String, byte[]> entry : posState.entrySet()) {
            out.put(entry.getKey(), entry.getValue().clone());
        }
        return out;
    }

    private AttestationData signedVote(long targetEpoch, long sourceEpoch,
            Sha256Hash target, Sha256Hash source) {
        AttestationData a = new AttestationData();
        a.setEpoch(targetEpoch);
        a.setSourceEpoch(sourceEpoch);
        a.setTargetEpoch(targetEpoch);
        a.setBeaconBlockHash(target);
        a.setTargetCheckpoint(target);
        a.setSourceCheckpoint(source);
        a.setValidatorPubkey(validator.getPubKey());
        a.setSlot(AttestationData.assignedSlot(validator.getPubKey(), targetEpoch,
                params.getSlotsPerEpoch()));
        AttestationSigner.sign(a, validator, params);
        net.bigtai.core.ValidatorPubkeyIndex.register(validator.getPubKey());
        return a;
    }

    /** Minimal reward chain + pos_state + stake view. */
    private final class FakeStore implements InvocationHandler {
        final Map<Sha256Hash, Block> blocks = new HashMap<>();
        final Map<String, Block> byPosition = new HashMap<>();
        final Map<String, byte[]> posState = new HashMap<>();
        final List<StakeRecord> stakes = new ArrayList<>();

        FakeStore() {
            stakes.add(new StakeRecord(validator.getPubKey(), BigInteger.TEN, new byte[] { 4 }));
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, this);
        }

        void buildChain(long toChainlength, long voteChainlength, AttestationData embedded)
                throws Exception {
            Block genesis = Block.setBlock7(params, Sha256Hash.ZERO_HASH,
                    Sha256Hash.of("inclusion-tip-genesis".getBytes(StandardCharsets.UTF_8)),
                    BlockType.BLOCKTYPE_INITIAL.name(), 0, 0);
            genesis.setTime(1_600_000_000L);
            RewardInfo genesisRi = new RewardInfo(Sha256Hash.ZERO_HASH, new HashSet<>(), 0);
            Transaction genesisTx = new Transaction(params);
            genesisTx.setDataClassName("RewardInfo");
            genesisTx.setData(genesisRi.toByteArray());
            genesis.addTransaction(genesisTx);
            put("chain", 0L, genesis);
            Block prev = genesis;
            for (long cl = 1L; cl <= toChainlength; cl++) {
                Block b = Block.setBlock7(params, prev.getHash(), prev.getHash(),
                        BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
                b.setTime(1_600_000_000L + cl);
                RewardInfo ri = new RewardInfo(prev.getHash(), new HashSet<>(), cl);
                Transaction tx = new Transaction(params);
                tx.setDataClassName("RewardInfo");
                tx.setData(ri.toByteArray());
                b.addTransaction(tx);
                if (embedded != null && cl == voteChainlength) {
                    SlotData sd = new SlotData(embedded.getSlot(), embedded.getEpoch(), 0L,
                            prev.getHash());
                    sd.setAttestations(new ArrayList<>(List.of(embedded)));
                    sd.setAttestationRoot(
                            CasperService.computeAttestationRoot(sd.getAttestations()));
                    b.addTransaction(SlotDataCodec.toTransaction(params, sd));
                }
                b.invalidateTransactionHashes();
                put("chain", cl, b);
                prev = b;
            }
        }

        private void put(String name, long chainlength, Block block) {
            blocks.put(block.getHash(), block);
            byPosition.put(name + ":" + chainlength, block);
        }

        /** Build a sibling branch off the shared genesis prefix. */
        void fork(long fromChainlength, long toChainlength, String name) throws Exception {
            Block prev = blockAt(fromChainlength - 1L);
            for (long cl = fromChainlength; cl <= toChainlength; cl++) {
                Block b = Block.setBlock7(params, prev.getHash(), prev.getHash(),
                        BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
                b.setTime(1_700_000_000L + cl);
                RewardInfo ri = new RewardInfo(prev.getHash(), new HashSet<>(), cl);
                Transaction tx = new Transaction(params);
                tx.setDataClassName("RewardInfo");
                tx.setData(ri.toByteArray());
                b.addTransaction(tx);
                b.invalidateTransactionHashes();
                put(name, cl, b);
                prev = b;
            }
        }

        Block blockAt(long chainlength) {
            return blockAt("chain", chainlength);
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
                        return new RewardInfo().parseChecked(
                                b.getTransactions().get(0).getData()).getChainlength();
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
                    return "FakeStore(inclusion-tip)";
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
