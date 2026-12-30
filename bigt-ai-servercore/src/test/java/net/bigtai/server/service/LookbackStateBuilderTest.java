package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.state.LookbackCodec;
import net.bigtai.state.SnapshotSelector;
import net.bigtai.state.LookbackCodec.CkptEntry;
import net.bigtai.state.LookbackCodec.EqEntry;
import net.bigtai.state.LookbackCodec.FinalityEntry;
import net.bigtai.state.LookbackCodec.HdrchainEntry;
import net.bigtai.state.LookbackCodec.JustEntry;
import net.bigtai.state.StateCodec;
import net.bigtai.state.StateTree;
import net.bigtai.store.BlockStoreInterface;

/** A.9/R20 lookback module leaves: headers, ckpt, just, eq and finality. */
class LookbackStateBuilderTest {

    private static NetworkParameters paramsWithSlots(long slots) {
        NetworkParameters params = new TestParams();
        params.setSlotsPerEpoch(slots);
        return params;
    }

    private static byte[] hash(int seed) {
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) (seed * 17 + i);
        }
        return out;
    }

    private static AttestationData vote(byte[] pubkey, long targetEpoch, byte[] target) {
        AttestationData att = new AttestationData();
        att.setValidatorPubkey(pubkey);
        att.setSlot(0);
        att.setEpoch(0);
        att.setSourceEpoch(0);
        att.setTargetEpoch(targetEpoch);
        att.setSourceCheckpoint(Sha256Hash.ZERO_HASH);
        att.setTargetCheckpoint(Sha256Hash.wrap(target));
        return att;
    }

    @BeforeEach
    void clearCaches() {
        CasperService.clearJustifiedOnAncestryCache();
    }

    @Test
    void hdrchainEmptyAnchorVector() {
        NetworkParameters params = paramsWithSlots(8);
        FakeChainStore store = new FakeChainStore(params);
        store.buildChain(0, Map.of());
        String checkpointHex = store.hashAt(0).toString();

        LookbackStateBuilder.Result result = LookbackStateBuilder.build(store.proxy(), params,
                store.hashAt(0), 0L, 0L, 0L);

        HdrchainEntry hdr = single(result.entries(), HdrchainEntry.class);
        assertEquals(-1L, hdr.anchorChainlength);
        assertArrayEquals(LookbackCodec.emptyHeaderChainDigest(), hdr.headerChainDigest);
        assertArrayEquals(StateTree.EMPTY_HEADER_CHAIN, hdr.headerChainDigest);
        assertEquals(0, hdr.keyBytes().length);

        // Lookback leaf key material uses the exact A.9 domain tag.
        StateTree.Leaf leaf = result.lookbackLeaves().stream()
                .filter(l -> java.util.Arrays.equals(l.valueBytes(), hdr.valueBytes()))
                .findFirst().orElseThrow();
        assertArrayEquals(StateTree.keyMaterial("lookback:hdrchain", new byte[0]),
                leaf.keyMaterial());
        assertTrue(result.entries().size() == result.lookbackLeaves().size());
        assertFalse(result.diagnostics().isEmpty());
        assertNotNull(checkpointHex);
    }

    @Test
    void headerChainDigestOverOneTwoAndThreeHeaders() {
        NetworkParameters params = paramsWithSlots(8);
        FakeChainStore store = new FakeChainStore(params);
        store.buildChain(2, Map.of());

        byte[] h0 = store.hashAt(0).getBytes();
        byte[] h1 = store.hashAt(1).getBytes();
        byte[] h2 = store.hashAt(2).getBytes();

        byte[] expected1 = LookbackCodec.headerChainDigest(List.of(h0));
        byte[] expected2 = LookbackCodec.headerChainDigest(List.of(h0, h1));
        byte[] expected3 = LookbackCodec.headerChainDigest(List.of(h0, h1, h2));

        assertArrayEquals(expected1, LookbackStateBuilder.computeHeaderChainDigest(
                store.proxy(), store.hashAt(0), 0L, 0L));
        assertArrayEquals(expected2, LookbackStateBuilder.computeHeaderChainDigest(
                store.proxy(), store.hashAt(1), 1L, 1L));
        assertArrayEquals(expected3, LookbackStateBuilder.computeHeaderChainDigest(
                store.proxy(), store.hashAt(2), 2L, 2L));

        // The digest starts from headerChainDigest(-1), not from zero.
        assertFalse(java.util.Arrays.equals(expected1, LookbackCodec.emptyHeaderChainDigest()));
    }

    @Test
    void ckptJustAndFinalityRoundTripThroughLookbackCodec() {
        NetworkParameters params = paramsWithSlots(8);
        FakeChainStore store = new FakeChainStore(params);
        store.buildChain(9, Map.of());
        Sha256Hash checkpoint = store.hashAt(9);

        LookbackStateBuilder.Result result = LookbackStateBuilder.build(store.proxy(), params,
                checkpoint, 9L, 72L, 1L);

        List<CkptEntry> ckpts = entries(result.entries(), CkptEntry.class);
        List<JustEntry> justs = entries(result.entries(), JustEntry.class);
        finalityRoundTrip(result);
        assertEquals(2, ckpts.size());
        assertEquals(2, justs.size());

        CkptEntry ck0 = ckpts.get(0);
        assertEquals(0L, ck0.epoch);
        assertArrayEquals(store.hashAt(0).getBytes(), ck0.checkpointHash);
        assertEquals(0L, ck0.boundaryChainlength);
        assertTrue(ck0.justified);
        assertTrue(ck0.finalized);
        CkptEntry decoded0 = CkptEntry.decode(ck0.keyBytes(), ck0.valueBytes());
        assertEquals(0L, decoded0.epoch);
        assertArrayEquals(ck0.checkpointHash, decoded0.checkpointHash);

        CkptEntry ck1 = ckpts.get(1);
        assertEquals(1L, ck1.epoch);
        assertArrayEquals(store.hashAt(8).getBytes(), ck1.checkpointHash);
        assertEquals(8L, ck1.boundaryChainlength);
        assertFalse(ck1.justified);
        assertFalse(ck1.finalized);
        assertArrayEquals(ck1.valueBytes(),
                CkptEntry.decode(ck1.keyBytes(), ck1.valueBytes()).valueBytes());

        JustEntry j0 = justs.get(0);
        assertEquals(0L, j0.epoch);
        assertEquals(-1L, j0.sourceEpoch);
        assertArrayEquals(new byte[32], j0.sourceCheckpointHash);
        assertEquals(0L, j0.targetEpoch);
        assertArrayEquals(store.hashAt(0).getBytes(), j0.targetCheckpointHash);
        assertTrue(j0.justified);
        JustEntry decodedJ0 = JustEntry.decode(j0.keyBytes(), j0.valueBytes());
        assertEquals(j0.sourceEpoch, decodedJ0.sourceEpoch);
        assertArrayEquals(j0.targetCheckpointHash, decodedJ0.targetCheckpointHash);

        JustEntry j1 = justs.get(1);
        assertEquals(1L, j1.epoch);
        assertEquals(0L, j1.sourceEpoch);
        assertArrayEquals(store.hashAt(0).getBytes(), j1.sourceCheckpointHash);
        assertEquals(1L, j1.targetEpoch);
        assertArrayEquals(store.hashAt(8).getBytes(), j1.targetCheckpointHash);
        assertFalse(j1.justified);
        assertArrayEquals(j1.valueBytes(),
                JustEntry.decode(j1.keyBytes(), j1.valueBytes()).valueBytes());

        // Leaf bytes match the canonical codec bytes for every entry.
        for (int i = 0; i < result.entries().size(); i++) {
            LookbackCodec.Entry entry = result.entries().get(i);
            StateTree.Leaf leaf = result.lookbackLeaves().get(i);
            assertArrayEquals(StateTree.keyMaterial(entry.domainTag(), entry.keyBytes()),
                    leaf.keyMaterial());
            assertArrayEquals(entry.valueBytes(), leaf.valueBytes());
        }
    }

    @Test
    void eqEntrySortsDistinctTargetsAndUsesValidatorKeyHash() {
        NetworkParameters params = paramsWithSlots(8);
        byte[] validatorA = new byte[64];
        byte[] validatorB = new byte[64];
        java.util.Arrays.fill(validatorA, (byte) 0x11);
        java.util.Arrays.fill(validatorB, (byte) 0x22);
        byte[] tA = hash(1);
        byte[] tB = hash(2);
        byte[] tC = hash(3);

        FakeChainStore store = new FakeChainStore(params);
        Map<Long, List<AttestationData>> votes = new HashMap<>();
        List<AttestationData> atTip = new ArrayList<>();
        // Deliberately unsorted targets, plus a zero target that must be ignored.
        atTip.add(vote(validatorA, 1L, tC));
        atTip.add(vote(validatorA, 1L, tA));
        atTip.add(vote(validatorA, 1L, tB));
        atTip.add(vote(validatorA, 1L, new byte[32]));
        atTip.add(vote(validatorB, 1L, tA));
        votes.put(9L, atTip);
        store.buildChain(9, votes);

        LookbackStateBuilder.Result result = LookbackStateBuilder.build(store.proxy(), params,
                store.hashAt(9), 9L, 72L, 1L);

        List<EqEntry> eqs = entries(result.entries(), EqEntry.class);
        assertEquals(1, eqs.size());
        EqEntry eq = eqs.get(0);
        assertEquals(1L, eq.epoch);
        assertArrayEquals(StateCodec.sha256(validatorA), eq.validatorKeyHash);
        assertEquals(3, eq.targetHashes.size());
        assertArrayEquals(tA, eq.targetHashes.get(0));
        assertArrayEquals(tB, eq.targetHashes.get(1));
        assertArrayEquals(tC, eq.targetHashes.get(2));
        EqEntry decoded = EqEntry.decode(eq.keyBytes(), eq.valueBytes());
        assertEquals(3, decoded.targetHashes.size());
        assertArrayEquals(tA, decoded.targetHashes.get(0));
        assertArrayEquals(tC, decoded.targetHashes.get(2));
    }

    @Test
    void buildDefersWhenRequiredHeaderIsMissing() {
        NetworkParameters params = paramsWithSlots(8);
        FakeChainStore store = new FakeChainStore(params);
        Sha256Hash missingParent = Sha256Hash.of("missing-parent".getBytes(StandardCharsets.UTF_8));
        Sha256Hash checkpoint = Sha256Hash.of("checkpoint".getBytes(StandardCharsets.UTF_8));
        store.putFact(checkpoint, 4689L, missingParent, List.of());

        assertThrows(TransientCheckException.class, () -> LookbackStateBuilder.build(
                store.proxy(), params, checkpoint, 4689L, 0L, 0L));
    }

    private static void finalityRoundTrip(LookbackStateBuilder.Result result) {
        FinalityEntry fin = single(result.entries(), FinalityEntry.class);
        assertEquals(-1L, fin.highestFinalizedEpoch);
        assertArrayEquals(new byte[32], fin.highestFinalizedCheckpointHash);
        assertTrue(fin.finalityComplete);
        FinalityEntry decoded = FinalityEntry.decode(fin.keyBytes(), fin.valueBytes());
        assertEquals(-1L, decoded.highestFinalizedEpoch);
        assertArrayEquals(new byte[32], decoded.highestFinalizedCheckpointHash);
        assertTrue(decoded.finalityComplete);
    }

    @SuppressWarnings("unchecked")
    private static <T> List<T> entries(List<LookbackCodec.Entry> entries, Class<T> type) {
        List<T> out = new ArrayList<>();
        for (LookbackCodec.Entry entry : entries) {
            if (type.isInstance(entry)) {
                out.add((T) entry);
            }
        }
        return out;
    }

    private static <T> T single(List<LookbackCodec.Entry> entries, Class<T> type) {
        List<T> matches = entries(entries, type);
        assertEquals(1, matches.size(), "expected exactly one " + type.getSimpleName());
        return matches.get(0);
    }

    /**
     * Minimal fact-backed chain store: blocks are absent, canonical reward
     * headers and embedded votes are supplied through durable {@code brfact}
     * rows, and pos_state is held in memory.
     */
    private static final class FakeChainStore implements java.lang.reflect.InvocationHandler {
        final NetworkParameters params;
        final Map<String, byte[]> pos = new HashMap<>();
        final Map<Long, Sha256Hash> chain = new LinkedHashMap<>();
        final Map<Sha256Hash, Long> chainlengthByHash = new HashMap<>();
        List<StakeRecord> active = List.of();
        final List<Long> activeEpochReads = new ArrayList<>();

        FakeChainStore(NetworkParameters params) {
            this.params = params;
        }

        /**
         * Adds a successor block above the head that skips the intermediate
         * chainlengths (a missed-slot witness): its reward parent is the block
         * at {@code prevChainlength}.
         */
        Sha256Hash addSuccessor(long chainlength, long prevChainlength) {
            Sha256Hash hash = Sha256Hash.of(("lookback-header-" + chainlength)
                    .getBytes(StandardCharsets.UTF_8));
            chain.put(chainlength, hash);
            chainlengthByHash.put(hash, chainlength);
            putFact(hash, chainlength, hashAt(prevChainlength), List.of());
            return hash;
        }

        void buildChain(long maxChainlength, Map<Long, List<AttestationData>> votesByChainlength) {
            Sha256Hash prev = null;
            for (long cl = 0; cl <= maxChainlength; cl++) {
                Sha256Hash hash = Sha256Hash.of(("lookback-header-" + cl)
                        .getBytes(StandardCharsets.UTF_8));
                chain.put(cl, hash);
                chainlengthByHash.put(hash, cl);
                putFact(hash, cl, prev, votesByChainlength.getOrDefault(cl, List.of()));
                prev = hash;
            }
        }

        Sha256Hash hashAt(long chainlength) {
            return chain.get(chainlength);
        }

        void putFact(Sha256Hash hash, long chainlength, Sha256Hash prev,
                List<AttestationData> votes) {
            StringBuilder sb = new StringBuilder();
            sb.append("C|1\n");
            sb.append("R|").append(chainlength).append("|0|")
                    .append(prev == null ? "-" : prev).append('\n');
            for (AttestationData att : votes) {
                try {
                    String json = net.bigtai.utils.Json.jsonmapper().writeValueAsString(att);
                    sb.append("V|").append(Base64.getEncoder().encodeToString(
                            json.getBytes(StandardCharsets.UTF_8))).append('\n');
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            }
            pos.put("brfact/" + BranchFacts.key(hash),
                    sb.toString().getBytes(StandardCharsets.UTF_8));
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
            switch (method.getName()) {
                case "getParams":
                    return params;
                case "getPosState":
                    return pos.get(args[0] + "/" + args[1]);
                case "savePosState":
                    pos.put(args[0] + "/" + args[1], (byte[]) args[2]);
                    return null;
                case "deletePosState":
                    pos.remove(args[0] + "/" + args[1]);
                    return null;
                case "getPosStateKeysByServicePrefix": {
                    String svc = args[0] + "/";
                    String prefix = (String) args[1];
                    Set<String> out = new HashSet<>();
                    for (String k : new ArrayList<>(pos.keySet())) {
                        if (k.startsWith(svc)
                                && k.substring(svc.length()).startsWith(prefix)) {
                            out.add(k.substring(svc.length()));
                        }
                    }
                    return out;
                }
                case "getPosStateByServicePrefix": {
                    String svc = args[0] + "/";
                    String prefix = (String) args[1];
                    Map<String, byte[]> out = new HashMap<>();
                    for (Map.Entry<String, byte[]> e : pos.entrySet()) {
                        if (e.getKey().startsWith(svc)
                                && e.getKey().substring(svc.length()).startsWith(prefix)) {
                            out.put(e.getKey().substring(svc.length()), e.getValue());
                        }
                    }
                    return out;
                }
                case "getRewardChainLength":
                    return chainlengthByHash.getOrDefault(args[0], -1L);
                case "getActiveStakeDepositsOnAncestry":
                    activeEpochReads.add((Long) args[0]);
                    return new ArrayList<>(active);
                case "isBlockPruned":
                    return false;
                case "getBlockSlot":
                    return -1L;
                case "blocksFromChainLength":
                    return new ArrayList<>();
                case "getRewardConfirmedAtHeight":
                case "getRewardConfirmed":
                case "getMaxConfirmedReward":
                case "get":
                case "getBlockWrap":
                case "getBlockType":
                    return null;
                case "toString":
                    return "lookback-fake-chain";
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
                    if (method.getReturnType() == int.class) {
                        return 0;
                    }
                    if (method.getReturnType() == List.class) {
                        return new ArrayList<>();
                    }
                    if (method.getReturnType() == Set.class) {
                        return new HashSet<>();
                    }
                    if (method.getReturnType() == Map.class) {
                        return new HashMap<>();
                    }
                    return null;
            }
        }
    }

    // ------------------------------------------------------------------
    // Finding 8: the lookback builder resolves the missed-slot logical
    // checkpoint epoch boundary deterministically and only with a proof.
    // ------------------------------------------------------------------

    @Test
    void missedSlotCheckpointEpochCkptRequiresAWitness() {
        NetworkParameters params = paramsWithSlots(8);
        FakeChainStore store = new FakeChainStore(params);
        // The reward chain is contiguous up to chainlength 103 (epoch 12's
        // range) and its next block skips the epoch-13 boundary at chainlength
        // 104: block 103 is therefore the first block at/below that boundary
        // and the canonical logical epoch-13 boundary, while chainlength/8 is
        // only 12.
        store.buildChain(103L, Map.of());
        Sha256Hash successor = store.addSuccessor(105L, 103L);
        Sha256Hash checkpoint = store.hashAt(103);
        SnapshotSelector.Witness witness = new SnapshotSelector.Witness(
                successor.getBytes(), 105L);

        // Without a witness the missed-slot epoch cannot be proven: the builder
        // defers instead of omitting the checkpoint-epoch ckpt leaf or guessing.
        assertThrows(TransientCheckException.class, () -> LookbackStateBuilder.build(
                store.proxy(), params, checkpoint, 103L, 103L, 13L));
        // A witness that has not crossed the boundary proves nothing.
        assertThrows(TransientCheckException.class, () -> LookbackStateBuilder.build(
                store.proxy(), params, checkpoint, 103L, 103L, 13L,
                new SnapshotSelector.Witness(checkpoint.getBytes(), 103L)));
        // R1 self-witness forgery: the checkpoint claiming a chainlength above
        // the epoch boundary must be refused against its actual chain-state
        // chainlength (103), not trusted at the claimed 105.
        assertThrows(TransientCheckException.class, () -> LookbackStateBuilder.build(
                store.proxy(), params, checkpoint, 103L, 103L, 13L,
                new SnapshotSelector.Witness(checkpoint.getBytes(), 105L)),
                "a self-witness with a forged chainlength must be refused");

        LookbackStateBuilder.Result result = LookbackStateBuilder.build(store.proxy(), params,
                checkpoint, 103L, 103L, 13L, witness);
        CkptEntry own = null;
        CkptEntry derived = null;
        for (CkptEntry entry : entries(result.entries(), CkptEntry.class)) {
            if (entry.epoch == 13L) {
                own = entry;
            } else if (entry.epoch == 12L) {
                derived = entry;
            }
        }
        assertNotNull(own, "the checkpoint's own logical epoch must carry a ckpt entry");
        assertArrayEquals(checkpoint.getBytes(), own.checkpointHash,
                "the ckpt entry must bind the checkpoint hash");
        assertEquals(103L, own.boundaryChainlength,
                "the missed-slot boundary chainlength is the checkpoint's own chainlength");
        assertNotNull(derived);
        assertArrayEquals(store.hashAt(96).getBytes(), derived.checkpointHash,
                "the derived epoch's boundary is its exact chainlength block");
        assertEquals(96L, derived.boundaryChainlength);
    }
}
