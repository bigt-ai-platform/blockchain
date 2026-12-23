package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * Regression for the 2026-10-02 epoch-2528 dual-certificate race: every
 * validator signed conflicting target checkpoints for the SAME target epoch
 * while finality was stalled, and because each branch counted the
 * equivocators' latest embedded vote toward its own hash, BOTH siblings
 * reached ≥2/3 — two mutually exclusive "finalized" certificates, with the
 * 2/3 gate satisfied on each side by the same five validators.
 *
 * <p>K10 (2026-12-02) makes the same-target-epoch form slashable too. The
 * sequential first-valid-copy fold counts the first valid vote and treats a
 * later conflicting target as slash evidence only; it never removes already
 * counted first-vote weight. These tests pin that sequential rule and the
 * retained conflict evidence.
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
    public void theSameValidatorIsRecordedForEveryBranchAnchor() {
        String vkey = Utils.HEX.encode(new byte[] { 7, 7, 7 });
        Sha256Hash branchA = h(101);
        Sha256Hash branchB = h(202);
        Map<Long, Set<String>> evidence = Map.of(3L, Set.of(vkey));

        CasperService.recordChainEquivocators(evidence, branchA, bs);
        CasperService.recordChainEquivocators(evidence, branchB, bs);

        assertEquals(Set.of(vkey), CasperService.chainEquivocatorsForBranch(3, branchA, bs));
        assertEquals(Set.of(vkey), CasperService.chainEquivocatorsForBranch(3, branchB, bs),
                "F7: the per-epoch dedup must not suppress a second branch's row");
    }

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

    // ---- counting: later conflicts are slash evidence; first valid votes stay counted

    @Test
    public void laterConflictingTargetDoesNotRemoveCountedFirstValidVotes() throws Exception {
        // The exact production shape, visible ON THE CHAIN: all five validators
        // cast a clean vote in the same beacon window AND signed at least one
        // other target for the same epoch.
        List<PQKey> validators = withFiveValidatorStakes();
        setUpJustifiableEpoch3OnChain("eqall", validators);
        Sha256Hash source = cp2().getBlockHash();
        SlotData sd = new SlotData(3 * spe - 1, 2, 0, h(1));
        List<AttestationData> atts = new ArrayList<>();
        for (int i = 0; i < validators.size(); i++) {
            atts.add(signedVote(validators.get(i), 3 * spe - 5 + i, 3, h(61),
                    targetBoundary3(), source));
            atts.add(signedVote(validators.get(i), 3 * spe - 10 + i, 3, h(62), h(900 + i), source));
        }
        sd.setAttestations(atts);
        sd.setAttestationRoot(CasperService.computeAttestationRoot(atts));
        embedSlotData(store.tipHash, sd);

        casper.finalizeCheckpoint(3L, bs);

        assertTrue(casper.ensureCheckpoint(3L, bs).justified,
                "the first valid copy of every vote still certifies; later conflicts are slash evidence only");
    }

    @Test
    public void laterConflictingCopiesDoNotRemoveCountedFirstValidVotes() throws Exception {
        List<PQKey> validators = withFiveValidatorStakes();
        setUpJustifiableEpoch3OnChain("eqpart", validators);
        Sha256Hash source = cp2().getBlockHash();
        SlotData sd = new SlotData(3 * spe - 1, 2, 0, h(1));
        List<AttestationData> atts = new ArrayList<>();
        for (int i = 0; i < validators.size(); i++) {
            atts.add(signedVote(validators.get(i), 3 * spe - 5 + i, 3, h(61),
                    targetBoundary3(), source));
        }
        // Three of five later embed a conflicting target; all five first valid
        // votes already counted, so the epoch stays justified.
        for (int i = 0; i < 3; i++) {
            atts.add(signedVote(validators.get(i), 3 * spe - 10 + i, 3, h(62), h(800 + i), source));
        }
        sd.setAttestations(atts);
        sd.setAttestationRoot(CasperService.computeAttestationRoot(atts));
        embedSlotData(store.tipHash, sd);

        casper.finalizeCheckpoint(3L, bs);

        assertTrue(casper.ensureCheckpoint(3L, bs).justified,
                "first valid copies stay counted; later conflicting targets are slash evidence only");
    }

    @Test
    public void chainEvidenceMarkerIsSlashEvidenceNotACountingExclusionAfterRestart() throws Exception {
        List<PQKey> validators = embedCleanVotes("eqmark");
        // CHAIN-EVIDENCE markers persisted by a previous run (no in-memory
        // detection this time). Gossip (`eq_`) markers must not exclude here.
        for (int i = 0; i < 3; i++) {
            String hex = vkey(validators.get(i));
            // Production writes the branch-keyed row (used by the vote count)
            // and the legacy epoch-only row (used by the non-finality reader).
            store.posState.put("casper/" + CasperService.chainEquivocatorKey(3, targetBoundary3(), hex),
                    "chain".getBytes(StandardCharsets.UTF_8));
            store.posState.put("casper/" + CasperService.chainEquivocatorKey(3, hex),
                    "chain".getBytes(StandardCharsets.UTF_8));
            store.posState.put("casper/" + CasperService.equivocatorKey(3, hex),
                    "[gossip-only]".getBytes(StandardCharsets.UTF_8));
        }
        CasperService.resetEquivocationState();

        assertTrue(CasperService.isChainEquivocator(3, vkey(validators.get(0)), bs),
                "lazy load reads the durable CHAIN evidence marker");
        assertFalse(CasperService.isChainEquivocator(3, vkey(validators.get(3)), bs));

        casper.finalizeCheckpoint(3L, bs);

        assertTrue(casper.ensureCheckpoint(3L, bs).justified,
                "store-loaded conflict evidence must not remove already counted first valid votes");
    }

    /**
     * 2026-12-09 review: chain-equivocation evidence is keyed by the branch
     * anchor, so a losing sibling's marker cannot exclude a validator here.
     */
    @Test
    public void chainEvidenceIsScopedToItsBranch() {
        Sha256Hash branchA = Sha256Hash.of("branch-a".getBytes());
        Sha256Hash branchB = Sha256Hash.of("branch-b".getBytes());
        String vA = "validator-a";
        String vB = "validator-b";
        store.posState.put("casper/" + CasperService.chainEquivocatorKey(3, branchA, vA),
                "chain".getBytes(StandardCharsets.UTF_8));
        store.posState.put("casper/" + CasperService.chainEquivocatorKey(3, branchB, vB),
                "chain".getBytes(StandardCharsets.UTF_8));

        assertEquals(java.util.Set.of(vA), CasperService.chainEquivocatorsForBranch(3, branchA, bs));
        assertEquals(java.util.Set.of(vB), CasperService.chainEquivocatorsForBranch(3, branchB, bs));
    }

    /**
     * M1 (2026-12-01 review): a conflict observed only on the gossip/mempool
     * path is not a chain fact. Two nodes with different gossip histories must
     * still agree on whether a checkpoint is justified.
     */
    @Test
    public void gossipOnlyEquivocationCannotStopJustification() throws Exception {
        List<PQKey> validators = embedCleanVotes("gossiponly");
        // Two validators signed a conflicting target that reached ONLY this
        // node's receive path; no beacon carries it.
        for (int i = 0; i < 2; i++) {
            assertFalse(CasperService.noteVoteTarget(3, vkey(validators.get(i)), h(880 + i), bs));
            assertTrue(CasperService.noteVoteTarget(3, vkey(validators.get(i)), h(890 + i), bs),
                    "precondition: the node believes it saw a conflict");
        }

        casper.finalizeCheckpoint(3L, bs);

        assertTrue(casper.ensureCheckpoint(3L, bs).justified,
                "gossip-only conflicts must not remove stake from the chain-derived count");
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
    public void chainPathKeepsFirstValidVotesWhenLaterConflictingCopiesExist() throws Exception {
        List<PQKey> validators = withFiveValidatorStakes();
        setUpJustifiableEpoch3OnChain("ceq", validators);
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

        assertTrue(casper.ensureCheckpoint(3L, bs).justified,
                "chain-read counting treats later conflicting targets as slash evidence, not removal of counted weight");
    }

    @Test
    public void chainPathJustifiesWhenVotesAreClean() throws Exception {
        List<PQKey> validators = withFiveValidatorStakes();
        setUpJustifiableEpoch3OnChain("cclean", validators);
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
    }

    // ---- fixture -------------------------------------------------------------

    /**
     * Epoch 2 justified by ON-CHAIN votes on a uniquely named branch. The old
     * fixture wrote {@code cp2().justified = true} directly; that node-local
     * shortcut is gone (C4 latest review), so the justification is embedded in
     * the ancestry the counters actually read.
     */
    private void setUpJustifiableEpoch3OnChain(String branch, List<PQKey> validators) throws Exception {
        store.useBranch(branch, 2 * spe, 4 * spe);
        Sha256Hash epoch0Boundary = Sha256Hash.of(("parent-of-" + (2 * spe)).getBytes());
        // Epoch 1: target and source are both the epoch-0/1 floor (the branch
        // starts at 2*spe, so the walk stops there).
        embedJustificationVotes(branch, 2 * spe, validators, 1, 0, epoch0Boundary, epoch0Boundary);
        // Epoch 2: target is the 2*spe boundary, source is the epoch-1 floor.
        embedJustificationVotes(branch, 3 * spe, validators, 2, 1, hashOf(branch, 2 * spe), epoch0Boundary);
    }

    private void embedJustificationVotes(String branch, long carrierChainlength, List<PQKey> validators,
            long targetEpoch, long sourceEpoch, Sha256Hash target, Sha256Hash source) throws Exception {
        long slot = targetEpoch * spe + 1;
        SlotData sd = new SlotData(slot, slot / Math.max(1, spe), 0, h(1));
        List<AttestationData> atts = new ArrayList<>();
        for (PQKey key : validators) {
            atts.add(signedVoteWithSource(key, slot, targetEpoch, sourceEpoch, h(41), target, source));
        }
        sd.setAttestations(atts);
        sd.setAttestationRoot(CasperService.computeAttestationRoot(atts));
        embedSlotData(hashOf(branch, carrierChainlength), sd);
    }

    private CasperService.Checkpoint cp2() {
        return casper.ensureCheckpoint(2L, bs);
    }

    private Sha256Hash targetBoundary3() {
        return hashOf(store.branchName, 3 * spe);
    }

    private static String vkey(PQKey key) {
        return Utils.HEX.encode(key.getPubKey());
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

    /** Five validators' clean embedded votes for the epoch-3 boundary on a fresh branch. */
    private List<PQKey> embedCleanVotes(String branch) throws Exception {
        List<PQKey> validators = withFiveValidatorStakes();
        setUpJustifiableEpoch3OnChain(branch, validators);
        Sha256Hash source = cp2().getBlockHash();
        SlotData sd = new SlotData(3 * spe - 1, 2, 0, h(1));
        List<AttestationData> atts = new ArrayList<>();
        for (int i = 0; i < validators.size(); i++) {
            atts.add(signedVote(validators.get(i), 3 * spe - 5 + i, 3, h(61), targetBoundary3(), source));
        }
        sd.setAttestations(atts);
        sd.setAttestationRoot(CasperService.computeAttestationRoot(atts));
        embedSlotData(store.tipHash, sd);
        return validators;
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
        return signedVoteWithSource(key, slot, targetEpoch, 2, head, target, source);
    }

    private AttestationData signedVoteWithSource(PQKey key, long slot, long targetEpoch, long sourceEpoch,
            Sha256Hash head, Sha256Hash target, Sha256Hash source) {
        AttestationData a = new AttestationData();
        a.setSlot(slot);
        a.setEpoch(slot / Math.max(1, spe));
        a.setSourceEpoch(sourceEpoch);
        a.setTargetEpoch(targetEpoch);
        a.setBeaconBlockHash(head);
        a.setTargetCheckpoint(target);
        a.setSourceCheckpoint(source);
        a.setValidatorPubkey(key.getPubKey());
        // Consensus counts only authentic votes: at the validator's assigned slot.
        a.setSlot(net.bigtai.core.AttestationData.assignedSlot(a.getValidatorPubkey(),
                a.getSlot() / params.getSlotsPerEpoch(), params.getSlotsPerEpoch()));
        net.bigtai.server.service.CasperService.useAttestationPolicy(params);
        AttestationSigner.sign(a, key, params);
        return a;
    }

    private void embedSlotData(Sha256Hash blockHash, SlotData sd) throws Exception {
        Block b = store.blocks.get(blockHash);
        assertNotNull(b, "tip block must exist to embed attestations");
        for (AttestationData a : sd.getAttestations()) {
            net.bigtai.core.ValidatorPubkeyIndex.register(a.getValidatorPubkey());
        }
        b.addTransaction(net.bigtai.core.SlotDataCodec.toTransaction(params, sd));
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
            // The justification walk now defers on a missing reward parent
            // instead of accepting a partial answer. Model the branch floor as
            // an INITIAL block (the same boundary epochBoundaryHash derives
            // when it cannot read the parent).
            Block floor = Block.setBlock7(params, Sha256Hash.ZERO_HASH,
                    Sha256Hash.of(branch.getBytes()), BlockType.BLOCKTYPE_INITIAL.name(), 0, 0);
            Transaction floorTx = new Transaction(params);
            floorTx.setDataClassName("RewardInfo");
            floorTx.setData(new RewardInfo(Sha256Hash.ZERO_HASH, new HashSet<>(), from).toByteArray());
            floor.addTransaction(floorTx);
            blocks.put(prev, floor);
            blocks.put(floor.getHash(), floor);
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
                case "getRewardConfirmedAtHeight": {
                    long cl = ((Number) args[0]).longValue();
                    for (Map.Entry<Sha256Hash, Long> e : chainLengths.entrySet()) {
                        if (e.getValue() != null && e.getValue() == cl
                                && confirmed.contains(e.getKey())) {
                            return new TXReward(e.getKey(), true, false, Sha256Hash.ZERO_HASH,
                                    Sha256Hash.ZERO_HASH, cl);
                        }
                    }
                    return null;
                }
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
                case "getPosStateKeysByServicePrefix": {
                    String service = (String) args[0];
                    String prefix = (String) args[1];
                    java.util.Set<String> out = new java.util.LinkedHashSet<>();
                    String svc = service + "/";
                    for (String key : posState.keySet()) {
                        if (key.startsWith(svc) && key.substring(svc.length()).startsWith(prefix)) {
                            out.add(key.substring(svc.length()));
                        }
                    }
                    return out;
                }
                case "getActiveStakeDeposits":
                case "getActiveStakeDepositsOnAncestry":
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
