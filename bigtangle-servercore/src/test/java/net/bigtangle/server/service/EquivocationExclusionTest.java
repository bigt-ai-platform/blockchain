package net.bigtangle.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtangle.core.AttestationData;
import net.bigtangle.core.Block;
import net.bigtangle.core.BlockType;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.RewardInfo;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.SlotData;
import net.bigtangle.core.StakeRecord;
import net.bigtangle.core.TXReward;
import net.bigtangle.core.Transaction;
import net.bigtangle.core.Utils;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.params.TestParams;
import net.bigtangle.store.BlockStoreInterface;

/**
 * Regression for the 2026-10-02 epoch-2528 dual-certificate race: every
 * validator signed conflicting target checkpoints for the SAME target epoch
 * while finality was stalled, and because each branch counted the
 * equivocators' latest embedded vote toward its own hash, BOTH siblings
 * reached ≥2/3 — two mutually exclusive "finalized" certificates, with the
 * 2/3 gate satisfied on each side by the same five validators.
 *
 * <p>SlashingService deliberately does not slash the same-target-epoch form
 * (honest transient boundary targets can differ during the first confirmed
 * position of an epoch), so the conflict passes the slashing gate untouched.
 * These tests pin the missing consensus guard: detect the conflict at receive
 * time and in the chain walk, persist it, and exclude the validator from
 * EVERY justification/finalization count — fail closed.
 */
public class EquivocationExclusionTest {

    private NetworkParameters params;
    private CasperService casper;
    private FakeStore store;
    private BlockStoreInterface bs;
    private long spe;

    @BeforeEach
    public void setUp() throws Exception {
        CasperService.resetEquivocationState();
        params = TestParams.get();
        spe = params.getSlotsPerEpoch();
        casper = new CasperService();
        setField(casper, "networkParameters", params);
        store = new FakeStore();
        bs = store.proxy();
    }

    // ---- detection: two distinct targets for one epoch condemn the validator

    @Test
    public void conflictingTargetMarksEquivocatorAndPersistsMarker() {
        Sha256Hash first = h(11);
        Sha256Hash second = h(22);
        Sha256Hash third = h(33);
        String vkey = Utils.HEX.encode(new byte[] { 9, 9, 9 });

        assertFalse(CasperService.noteVoteTarget(50, vkey, first, bs), "first target is not evidence");
        assertFalse(CasperService.noteVoteTarget(50, vkey, first, bs), "a duplicate is not evidence");
        assertFalse(CasperService.isEquivocator(50, vkey, bs), "a single target is honest");

        assertTrue(CasperService.noteVoteTarget(50, vkey, second, bs), "a second distinct target is the conflict");
        assertTrue(CasperService.isEquivocator(50, vkey, bs), "conflict detected in memory");
        assertNotNull(store.posState.get("casper/" + CasperService.equivocatorKey(50, vkey)),
                "the conflict must be persisted durably");

        // A third distinct target stays condemned and does not double-log/persist-fail.
        assertTrue(CasperService.noteVoteTarget(50, vkey, third, bs));
        assertTrue(CasperService.isEquivocator(50, vkey, bs));

        // Malformed targets are never evidence.
        assertFalse(CasperService.noteVoteTarget(51, vkey, null, bs));
        assertFalse(CasperService.noteVoteTarget(51, vkey, Sha256Hash.ZERO_HASH, bs));
        assertFalse(CasperService.isEquivocator(51, vkey, bs), "an unrelated epoch is unaffected");

        // Restart: the in-memory registry is wiped, the marker is not — the
        // lazy store load must re-condemn the validator.
        CasperService.resetEquivocationState();
        assertTrue(CasperService.isEquivocator(50, vkey, bs), "durable marker survives a restart");
        assertFalse(CasperService.isEquivocator(51, vkey, bs));
    }

    // ---- counting (gossip path): a clean supermajority justifies, an
    //      equivocating one never does, at any stake share

    @Test
    public void cleanSupermajorityJustifiesCheckpoint() throws Exception {
        setUpJustifiableEpoch3();
        for (int i = 1; i <= 5; i++) {
            castGossipVote(i, 3, targetBoundary3(), cp2().getBlockHash());
        }

        casper.finalizeCheckpoint(3L, bs);

        assertTrue(casper.ensureCheckpoint(3L, bs).justified,
                "five clean votes at 2/3+ must justify (positive control)");
    }

    @Test
    public void equivocatorsCannotJustifyCheckpoint() throws Exception {
        setUpJustifiableEpoch3();
        // The exact production shape: all five validators cast a clean vote AND
        // signed at least one other target for the same epoch.
        for (int i = 1; i <= 5; i++) {
            castGossipVote(i, 3, targetBoundary3(), cp2().getBlockHash());
            assertTrue(CasperService.noteVoteTarget(3, vkey(i), h(900 + i), bs));
        }

        casper.finalizeCheckpoint(3L, bs);

        assertFalse(casper.ensureCheckpoint(3L, bs).justified,
                "an all-equivocating supermajority must not certify anything");
    }

    @Test
    public void partialEquivocationFallsBelowThreshold() throws Exception {
        setUpJustifiableEpoch3();
        for (int i = 1; i <= 5; i++) {
            castGossipVote(i, 3, targetBoundary3(), cp2().getBlockHash());
        }
        // Three of five equivocate: 2 clean × 10 = 20 < 33 (2/3 of 50).
        for (int i = 1; i <= 3; i++) {
            assertTrue(CasperService.noteVoteTarget(3, vkey(i), h(800 + i), bs));
        }

        casper.finalizeCheckpoint(3L, bs);

        assertFalse(casper.ensureCheckpoint(3L, bs).justified,
                "equivocators' stake must not be counted, whatever their latest target says");
    }

    @Test
    public void markerLoadsFromStoreAndExcludesAfterRestart() throws Exception {
        setUpJustifiableEpoch3();
        // Markers persisted by a previous run (no in-memory detection this time).
        for (int i = 1; i <= 3; i++) {
            store.posState.put("casper/" + CasperService.equivocatorKey(3, vkey(i)),
                    "[stale, current]".getBytes(StandardCharsets.UTF_8));
        }
        CasperService.resetEquivocationState();

        assertTrue(CasperService.isEquivocator(3, vkey(1), bs), "lazy load reads the durable marker");
        assertFalse(CasperService.isEquivocator(3, vkey(4), bs));

        for (int i = 1; i <= 5; i++) {
            castGossipVote(i, 3, targetBoundary3(), cp2().getBlockHash());
        }
        casper.finalizeCheckpoint(3L, bs);

        assertFalse(casper.ensureCheckpoint(3L, bs).justified,
                "store-loaded exclusions must apply to counting after a restart");
    }

    // ---- chain path: the confirmed-branch count must apply the same rule

    @Test
    public void chainWalkDetectsConflictingEmbeddedVotes() throws Exception {
        PQKey honest = PQKey.createNew();
        PQKey equiv = PQKey.createNew();

        store.useBranch("walk", 2 * spe, 4 * spe);
        SlotData sd = new SlotData(2 * spe + 5, 2, 0, h(1));
        List<AttestationData> atts = new ArrayList<>();
        // One validator votes two different targets for epoch 3 in the same window.
        atts.add(signedVote(equiv, 2 * spe + 4, 3, h(71), h(711), h(70)));
        atts.add(signedVote(equiv, 2 * spe + 5, 3, h(72), h(722), h(70)));
        // A second validator votes a single target — must stay clean.
        atts.add(signedVote(honest, 2 * spe + 6, 3, h(71), h(711), h(70)));
        sd.setAttestations(atts);
        sd.setAttestationRoot(CasperService.computeAttestationRoot(atts));
        embedSlotData(store.tipHash, sd);

        CasperService.collectIncludedAttestations(bs, spe);

        String equivKey = Utils.HEX.encode(equiv.getPubKey());
        String honestKey = Utils.HEX.encode(honest.getPubKey());
        assertTrue(CasperService.isEquivocator(3, equivKey, bs),
                "the walk must flag a conflict that only exists on-chain");
        assertNotNull(store.posState.get("casper/" + CasperService.equivocatorKey(3, equivKey)),
                "the conflict must be persisted durably");
        assertFalse(CasperService.isEquivocator(3, honestKey, bs),
                "a single-target voter is not condemned");
    }

    @Test
    public void chainPathExcludesEquivocatorsFromJustification() throws Exception {
        String activation = System.setProperty("net.bigtangle.pos.attestationActivation", "1");
        try {
            List<PQKey> validators = withFiveValidatorStakes();
            setUpJustifiableEpoch3OnChain("ceq");
            Sha256Hash source = cp2().getBlockHash();

            SlotData sd = new SlotData(3 * spe - 1, 2, 0, h(1));
            List<AttestationData> atts = new ArrayList<>();
            for (int i = 0; i < validators.size(); i++) {
                atts.add(signedVote(validators.get(i), 3 * spe - 5 + i, 3, h(61),
                        targetBoundary3(), source));
            }
            // Three of them ALSO endorsed a rival boundary for the same epoch —
            // embedded on this very branch, unseen by any gossip path.
            for (int i = 0; i < 3; i++) {
                atts.add(signedVote(validators.get(i), 3 * spe - 10 + i, 3, h(62), h(999), source));
            }
            sd.setAttestations(atts);
            sd.setAttestationRoot(CasperService.computeAttestationRoot(atts));
            embedSlotData(store.tipHash, sd);

            casper.finalizeCheckpoint(3L, bs);

            assertFalse(casper.ensureCheckpoint(3L, bs).justified,
                    "chain-read counting must exclude on-chain equivocators (2 clean × 10 < 33)");
        } finally {
            restoreProperty("net.bigtangle.pos.attestationActivation", activation);
        }
    }

    @Test
    public void chainPathJustifiesWhenVotesAreClean() throws Exception {
        String activation = System.setProperty("net.bigtangle.pos.attestationActivation", "1");
        try {
            List<PQKey> validators = withFiveValidatorStakes();
            setUpJustifiableEpoch3OnChain("cclean");
            Sha256Hash source = cp2().getBlockHash();

            SlotData sd = new SlotData(3 * spe - 1, 2, 0, h(1));
            List<AttestationData> atts = new ArrayList<>();
            for (int i = 0; i < validators.size(); i++) {
                atts.add(signedVote(validators.get(i), 3 * spe - 5 + i, 3, h(61),
                        targetBoundary3(), source));
            }
            sd.setAttestations(atts);
            sd.setAttestationRoot(CasperService.computeAttestationRoot(atts));
            embedSlotData(store.tipHash, sd);

            casper.finalizeCheckpoint(3L, bs);

            assertTrue(casper.ensureCheckpoint(3L, bs).justified,
                    "positive control: clean embedded votes still justify on the chain path");
        } finally {
            restoreProperty("net.bigtangle.pos.attestationActivation", activation);
        }
    }

    // ---- fixture -------------------------------------------------------------

    /** Epoch 2 justified on the confirmed branch; epoch 3 boundary derivable. */
    private void setUpJustifiableEpoch3() {
        store.useBranch("b", 2 * spe, 4 * spe);
        for (int i = 1; i <= 5; i++) {
            store.stakes.add(new StakeRecord(new byte[] { (byte) i }, BigInteger.TEN, new byte[] { 4 }));
        }
        cp2().justified = true;
    }

    /** Same, but under a unique branch name (the inclusion cache is keyed by tip hash). */
    private void setUpJustifiableEpoch3OnChain(String branch) {
        store.useBranch(branch, 2 * spe, 4 * spe);
        cp2().justified = true;
    }

    private CasperService.Checkpoint cp2() {
        return casper.ensureCheckpoint(2L, bs);
    }

    private Sha256Hash targetBoundary3() {
        return hashOf(store.branchName, 3 * spe);
    }

    private void castGossipVote(int index, long epoch, Sha256Hash target, Sha256Hash source)
            throws Exception {
        // Mirror processVote: every received vote passes through the
        // equivocation detector before it is recorded.
        CasperService.noteVoteTarget(epoch, vkey(index), target, bs);
        epochMap("epochVoteTargets", vkey(index)).put(epoch, target);
        epochMap("epochVoteSources", vkey(index)).put(epoch, source);
    }

    @SuppressWarnings("unchecked")
    private ConcurrentHashMap<Long, Sha256Hash> epochMap(String field, String vkey) throws Exception {
        Field f = CasperService.class.getDeclaredField(field);
        f.setAccessible(true);
        Map<String, ConcurrentHashMap<Long, Sha256Hash>> all =
                (Map<String, ConcurrentHashMap<Long, Sha256Hash>>) f.get(casper);
        return all.computeIfAbsent(vkey, k -> new ConcurrentHashMap<>());
    }

    private static String vkey(int index) {
        return Utils.HEX.encode(new byte[] { (byte) index });
    }

    private static Sha256Hash h(int b) {
        return Sha256Hash.of(new byte[] { (byte) b, (byte) (b >> 8), 7 });
    }

    private static Sha256Hash hashOf(String branch, long chainlength) {
        return Sha256Hash.of(("block-" + branch + "-" + chainlength).getBytes());
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static void restoreProperty(String key, String previous) {
        if (previous == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previous);
        }
    }

    /** Five fresh PQ-keyed validators; their stakes back the chain-path counts. */
    private List<PQKey> withFiveValidatorStakes() {
        List<PQKey> keys = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            PQKey key = PQKey.createNew();
            keys.add(key);
            store.stakes.add(new StakeRecord(key.getPubKey(), BigInteger.TEN, new byte[] { 4 }));
        }
        return keys;
    }

    private AttestationData signedVote(PQKey key, long slot, long targetEpoch,
            Sha256Hash head, Sha256Hash target, Sha256Hash source) {
        AttestationData a = new AttestationData();
        a.setSlot(slot);
        a.setEpoch(slot / Math.max(1, spe));
        a.setSourceEpoch(2);
        a.setTargetEpoch(targetEpoch);
        a.setBeaconBlockHash(head);
        a.setTargetCheckpoint(target);
        a.setSourceCheckpoint(source);
        a.setValidatorPubkey(key.getPubKey());
        a.setBlsPubkey(RandaoService.blsPubkey(key));
        a.setSignature(RandaoService.blsSign(key, a.getMessageHash().getBytes()));
        return a;
    }

    private void embedSlotData(Sha256Hash blockHash, SlotData sd) throws Exception {
        Block b = store.blocks.get(blockHash);
        assertNotNull(b, "tip block must exist to embed attestations");
        Transaction tx = new Transaction(params);
        tx.setDataClassName("SlotData");
        tx.setData(net.bigtangle.utils.Json.jsonmapper().writeValueAsBytes(sd));
        b.addTransaction(tx);
    }

    /**
     * Minimal in-memory reward chain: sibling branches sharing every
     * chainlength, plus the pos_state map the durable markers live in.
     */
    private final class FakeStore implements InvocationHandler {
        final Map<Sha256Hash, Block> blocks = new HashMap<>();
        final Set<Sha256Hash> confirmed = new HashSet<>();
        final Map<Sha256Hash, Long> chainLengths = new HashMap<>();
        final Map<String, byte[]> posState = new HashMap<>();
        final List<StakeRecord> stakes = new ArrayList<>();
        String branchName;
        Sha256Hash tipHash;
        long tipCl = -1;

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, this);
        }

        void useBranch(String branch, long from, long to) {
            branchName = branch;
            confirmed.clear();
            Sha256Hash prev = Sha256Hash.of(("parent-of-" + from).getBytes());
            for (long cl = from; cl <= to; cl++) {
                Sha256Hash self = hashOf(branch, cl);
                Block b = Block.setBlock7(params, prev, Sha256Hash.of(branch.getBytes()),
                        BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
                RewardInfo ri = new RewardInfo(prev, new HashSet<>(), cl);
                Transaction tx = new Transaction(params);
                tx.setDataClassName("RewardInfo");
                tx.setData(ri.toByteArray());
                b.addTransaction(tx);
                blocks.put(self, b);
                chainLengths.put(self, cl);
                confirmed.add(self);
                prev = self;
            }
            tipHash = hashOf(branch, to);
            tipCl = to;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            switch (method.getName()) {
                case "getMaxConfirmedReward":
                    return tipHash == null ? null
                            : new TXReward(tipHash, true, false, Sha256Hash.ZERO_HASH,
                                    Sha256Hash.ZERO_HASH, tipCl);
                case "get":
                    return blocks.get(args[0]);
                case "getRewardConfirmed":
                    return confirmed.contains(args[0]);
                case "getRewardChainLength": {
                    Long cl = chainLengths.get(args[0]);
                    return cl == null ? -1L : cl;
                }
                case "savePosState":
                    posState.put(args[0] + "/" + args[1], (byte[]) args[2]);
                    return null;
                case "getPosState":
                    return posState.get(args[0] + "/" + args[1]);
                case "getPosStateByServicePrefix": {
                    String service = (String) args[0];
                    String prefix = (String) args[1];
                    Map<String, byte[]> out = new HashMap<>();
                    String svc = service + "/";
                    for (Map.Entry<String, byte[]> e : posState.entrySet()) {
                        if (e.getKey().startsWith(svc)
                                && e.getKey().substring(svc.length()).startsWith(prefix)) {
                            out.put(e.getKey().substring(svc.length()), e.getValue());
                        }
                    }
                    return out;
                }
                case "deletePosStateByServiceKeyRange": {
                    String service = (String) args[0];
                    String from = (String) args[1];
                    String before = (String) args[2];
                    String svc = service + "/";
                    posState.keySet().removeIf(k -> k.startsWith(svc)
                            && k.substring(svc.length()).compareTo(from) >= 0
                            && k.substring(svc.length()).compareTo(before) < 0);
                    return null;
                }
                case "getActiveStakeDeposits":
                    return stakes;
                case "toString":
                    return "FakeStore(tip=" + tipCl + ")";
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
