package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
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
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * Review finding (4th pass, High): the inactivity leak's delay was read from
 * {@code getLastFinalizedCheckpoint()}, the per-process map advanced by the slot
 * tick. A node whose tick had finalized epoch 4 and a peer whose tick was still
 * behind therefore leaked DIFFERENT amounts for the same beacon, and
 * {@code applied_epoch_} froze the split.
 *
 * <p>This fixture builds the same chain twice (boundaries 1..11, finality
 * through epoch 4, then a stall), PERSISTS the finalized checkpoint as a chain
 * fact, and gives the two services DIFFERENT local checkpoint maps: one is
 * already finalized at 4, the other still has only genesis. Both must derive
 * finality from the persisted checkpoint / confirming beacon's ancestry and leak
 * identically.
 *
 * <p>Fourth review: the old fixture used epoch 10, the largest distance the
 * {@code > ATTESTATION_LOOKBACK_EPOCHS} guard accepts with a genesis seed, so it
 * could not see the map fallback at all. Epoch 11 does.
 */
class LeakFinalityDeterminismTest {

    private static final long FINALIZED_EPOCH = 4;
    private static final long LEAK_EPOCH = 11;

    private NetworkParameters params;
    private long slots;
    private PQKey v1;
    private PQKey v2;
    private PQKey v3;
    private Block boundaryBeacon;

    @BeforeEach
    void setUp() throws Exception {
        params = TestParams.get();
        slots = params.getSlotsPerEpoch();
        v1 = PQKey.createNew();
        v2 = PQKey.createNew();
        v3 = PQKey.createNew();
        // The initial reconstructed chain is shared by both fixtures.
        boundaryBeacon = buildChain(true).beacon;
    }

    @AfterEach
    void tearDown() {
    }

    @Test
    void aNodeAlreadyFinalizedAndALaggingNodeLeakTheSameAmount() throws Exception {
        // Node A: genesis-only in-memory map (the tick has not finalized epoch 4).
        ChainStore lagging = buildChain(true);
        CasperService laggingCasper = newCasper(lagging, -1);
        laggingCasper.applyInactivityLeak(LEAK_EPOCH, lagging.beacon, lagging.proxy());

        // Node B: already finalized epoch 4 in memory, as a live tick would be.
        ChainStore caughtUp = buildChain(true);
        CasperService caughtUpCasper = newCasper(caughtUp, FINALIZED_EPOCH);
        caughtUpCasper.applyInactivityLeak(LEAK_EPOCH, caughtUp.beacon, caughtUp.proxy());

        for (PQKey key : List.of(v1, v2, v3)) {
            assertEquals(caughtUp.amount(key), lagging.amount(key),
                    "the persisted finalized checkpoint must make local tick progress irrelevant");
        }
    }

    /**
     * Fourth-review finding 1, fresh-store case: a store with no persisted
     * checkpoint yet must DEFER (never freeze a wrong delay). Once the same
     * chain fact is persisted — as the live finality evaluation would — the
     * retry applies the identical amount.
     */
    /**
     * 2026-12-02: the seed is the chain's own finalized history, so a fresh
     * store with NO persisted {@code ckpt_} rows derives the same seed (and the
     * same leak) as a node that had already persisted the row. The old rule
     * deferred until a local row appeared, which made the leak depend on this
     * node's finality bookkeeping.
     */
    @Test
    void aFreshStoreSeedsFromTheAncestryWithoutPersistedCheckpoints() throws Exception {
        ChainStore fresh = buildChain(false);
        CasperService freshCasper = newCasper(fresh, -1);
        freshCasper.applyInactivityLeak(LEAK_EPOCH, fresh.beacon, fresh.proxy());

        ChainStore reference = buildChain(true);
        newCasper(reference, FINALIZED_EPOCH).applyInactivityLeak(LEAK_EPOCH, reference.beacon,
                reference.proxy());

        for (PQKey key : List.of(v1, v2, v3)) {
            assertEquals(reference.amount(key), fresh.amount(key),
                    "the ancestry, not a persisted ckpt row, decides the leak seed");
        }
        assertNotNull(fresh.pos.get(CasperService.LEAK_SERVICE + "/applied_epoch_" + LEAK_EPOCH),
                "a chain that proves finality applies without waiting for a local row");
        assertNull(fresh.pos.get(CasperService.LEAK_SERVICE + "/pending_" + LEAK_EPOCH),
                "an applied epoch must not also be pending");
    }

    @Test
    void aLateVoteEmbeddedAfterTheBoundaryDoesNotChangeTheLeak() throws Exception {
        long slotsPerEpoch = slots;
        // Reference: the batch contains only the canonical crossing beacon.
        ChainStore reference = buildChain(true);
        CasperService referenceCasper = newCasper(reference, FINALIZED_EPOCH);
        referenceCasper.applyInactivityLeak(LEAK_EPOCH, reference.beacon, reference.proxy());

        // Same chain, but the node's batch also contains a LATER beacon of the
        // same epoch carrying votes for epochs 5..11. A naive "anchor at whichever
        // beacon this batch contained" would see those votes, advance finality to
        // 11 and leak nothing; the canonical boundary must ignore content that
        // was not yet on the chain when epoch 11 ended.
        ChainStore late = buildChain(true);
        List<AttestationData> lateVotes = new ArrayList<>();
        for (long e = FINALIZED_EPOCH + 1; e <= LEAK_EPOCH; e++) {
            lateVotes.add(vote(v1, e, late.blockAt(e), late.blockAt(e - 1)));
            lateVotes.add(vote(v2, e, late.blockAt(e), late.blockAt(e - 1)));
        }
        // Embed the replay far enough after the target epochs that the
        // inclusion-age rule rejects it (the same shape an attacker would use).
        Block later = beacon(late.beacon,
                (LEAK_EPOCH + 1 + CasperService.ATTESTATION_LOOKBACK_EPOCHS + 1) * slotsPerEpoch + 1,
                lateVotes);
        late.put(later);
        CasperService lateCasper = newCasper(late, FINALIZED_EPOCH);
        lateCasper.applyInactivityLeak(LEAK_EPOCH, later, late.proxy());

        for (PQKey key : List.of(v1, v2, v3)) {
            assertEquals(reference.amount(key), late.amount(key),
                    "a vote embedded after the canonical boundary must not change the leak");
        }
    }

    private CasperService newCasper(ChainStore store, long finalizedEpoch) throws Exception {
        CasperService casper = new CasperService();
        set(casper, "networkParameters", params);
        @SuppressWarnings("unchecked")
        Map<Long, CasperService.Checkpoint> checkpoints =
                (Map<Long, CasperService.Checkpoint>) field(casper, "checkpoints");
        CasperService.Checkpoint genesis = new CasperService.Checkpoint(
                UtilGeneseBlock.createGenesis(params).getHash(), 0);
        genesis.justified = true;
        genesis.finalized = true;
        checkpoints.put(0L, genesis);
        if (finalizedEpoch > 0) {
            CasperService.Checkpoint fin = new CasperService.Checkpoint(
                    store.blockAt(finalizedEpoch).getHash(), finalizedEpoch);
            fin.justified = true;
            fin.finalized = true;
            checkpoints.put(finalizedEpoch, fin);
        }
        return casper;
    }

    /**
     * genesis &lt;- b1 &lt;- ... &lt;- b11 &lt;- beacon(cl 12*slots). Votes for epochs 1..4
     * (two of three validators) are embedded in the beacon, so finality reaches
     * 4 and then stalls.
     *
     * @param persistFinality persist the finalized checkpoint as the chain fact a
     *                        node that evaluated finality would hold
     */
    private ChainStore buildChain(boolean persistFinality) throws Exception {
        ChainStore store = new ChainStore();
        Block prev = UtilGeneseBlock.createGenesis(params);
        store.genesis = prev;
        store.put(prev);
        // Votes for epoch e are embedded in the NEXT beacon, inside the 10-epoch
        // inclusion window. ALL three validators vote: strict finality needs
        // strictly more than 2/3 of stake, and 2-of-3 is exactly 2/3.
        List<AttestationData> pendingVotes = new ArrayList<>();
        for (long e = 1; e <= 11; e++) {
            Block b = beacon(prev, e * slots, pendingVotes);
            store.put(b);
            store.blocksByEpoch.put(e, b);
            prev = b;
            pendingVotes = new ArrayList<>();
            if (e <= FINALIZED_EPOCH) {
                pendingVotes.add(vote(v1, e, store.blockAt(e), store.blockAt(e - 1)));
                pendingVotes.add(vote(v2, e, store.blockAt(e), store.blockAt(e - 1)));
                pendingVotes.add(vote(v3, e, store.blockAt(e), store.blockAt(e - 1)));
            }
        }
        Block beacon = beacon(prev, 12 * slots, pendingVotes);
        store.put(beacon);
        store.beacon = beacon;
        if (persistFinality) {
            store.persistCheckpoint(0);
            store.persistCheckpoint(FINALIZED_EPOCH);
        }
        return store;
    }

    private Block beacon(Block prev, long chainlength, List<AttestationData> attestations) throws Exception {
        Block b = Block.createBlock(params, prev, prev);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction rtx = new Transaction(params);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(prev.getHash());
        ri.setBlocks(new HashSet<>());
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        if (attestations != null && !attestations.isEmpty()) {
            for (AttestationData a : attestations) {
                net.bigtai.core.ValidatorPubkeyIndex.register(a.getValidatorPubkey());
            }
            SlotData sd = new SlotData(chainlength, chainlength / slots, 0, prev.getHash());
            sd.setAttestations(attestations);
            sd.setAttestationRoot(CasperService.computeAttestationRoot(attestations));
            b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        }
        return b;
    }

    private AttestationData vote(PQKey key, long targetEpoch, Block target, Block source) {
        AttestationData a = new AttestationData();
        a.setSlot(targetEpoch * slots);
        a.setEpoch(targetEpoch);
        a.setSourceEpoch(targetEpoch - 1);
        a.setTargetEpoch(targetEpoch);
        a.setBeaconBlockHash(target.getHash());
        a.setSourceCheckpoint(source.getHash());
        a.setTargetCheckpoint(target.getHash());
        a.setValidatorPubkey(key.getPubKey());
        // Consensus counts only authentic votes: at the validator's assigned slot.
        a.setSlot(net.bigtai.core.AttestationData.assignedSlot(a.getValidatorPubkey(),
                a.getSlot() / params.getSlotsPerEpoch(), params.getSlotsPerEpoch()));
        net.bigtai.server.service.CasperService.useAttestationPolicy(params);
        a.setSignature(key.sign(a.signingHash(params)).serialize());
        return a;
    }

    private static Object field(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private final class ChainStore implements java.lang.reflect.InvocationHandler {
        final List<StakeRecord> deposits = new ArrayList<>();
        final Map<String, byte[]> pos = new HashMap<>();
        final Map<Sha256Hash, Block> blocks = new HashMap<>();
        final Map<Long, Block> blocksByEpoch = new HashMap<>();
        Block genesis;
        Block beacon;

        ChainStore() {
            deposits.add(deposit(v1));
            deposits.add(deposit(v2));
            deposits.add(deposit(v3));
        }

        StakeRecord deposit(PQKey key) {
            StakeRecord record = new StakeRecord(key.getPubKey(), StakeService.MIN_STAKE, null);
            record.setActivatedEpoch(0);
            return record;
        }

        BigInteger amount(PQKey key) {
            for (StakeRecord d : deposits) {
                if (java.util.Arrays.equals(d.getPubkey(), key.getPubKey())) {
                    return d.getAmount();
                }
            }
            return BigInteger.ZERO;
        }

        Block blockAt(long epoch) {
            return epoch == 0 ? genesis : blocksByEpoch.get(epoch);
        }

        /** Persists a finalized checkpoint exactly as {@code persistCheckpoint} does. */
        void persistCheckpoint(long epoch) {
            Block b = blockAt(epoch);
            if (b == null) {
                return;
            }
            String value = b.getHash().toString() + ",true,true";
            pos.put("casper/ckpt_" + epoch,
                    value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }

        void put(Block block) {
            blocks.put(block.getHash(), block);
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] arguments) {
            switch (method.getName()) {
                case "getStakeBonds":
                    // H3 fixture: these rows carry no bonded output, so the
                    // value-real leg is a no-op and the weight-only path applies.
                    return new java.util.ArrayList<net.bigtai.core.StakeBond>();
                case "getActiveStakeDeposits":
                case "getActiveStakeDepositsOnAncestry":
                    return new ArrayList<>(deposits);
                case "getStakeDeposit":
                    for (StakeRecord d : deposits) {
                        if (java.util.Arrays.equals(d.getPubkey(), (byte[]) arguments[0])) {
                            return d;
                        }
                    }
                    return null;
                case "updateStakeDepositAmount":
                    for (StakeRecord d : deposits) {
                        if (java.util.Arrays.equals(d.getPubkey(), (byte[]) arguments[0])) {
                            d.setAmount(BigInteger.valueOf((Long) arguments[1]));
                            return null;
                        }
                    }
                    return null;
                case "getPosState":
                    return pos.get(arguments[0] + "/" + arguments[1]);
                case "savePosState":
                    pos.put(arguments[0] + "/" + arguments[1], (byte[]) arguments[2]);
                    return null;
                case "deletePosState":
                    pos.remove(arguments[0] + "/" + arguments[1]);
                    return null;
                case "getPosStateByServicePrefix": {
                    String prefix = arguments[0] + "/" + arguments[1];
                    Map<String, byte[]> out = new HashMap<>();
                    for (Map.Entry<String, byte[]> e : pos.entrySet()) {
                        if (e.getKey().startsWith(prefix)) {
                            out.put(e.getKey().substring((arguments[0] + "/").length()), e.getValue());
                        }
                    }
                    return out;
                }
                case "getPosStateByService": {
                    String prefix = arguments[0] + "/";
                    Map<String, byte[]> out = new HashMap<>();
                    for (Map.Entry<String, byte[]> e : pos.entrySet()) {
                        if (e.getKey().startsWith(prefix)) {
                            out.put(e.getKey().substring(prefix.length()), e.getValue());
                        }
                    }
                    return out;
                }
                case "getBlockEvaluationsByhashs":
                    return null;
                case "get":
                    return blocks.get(arguments[0]);
                case "getRewardConfirmed":
                    return false;
                case "getMaxConfirmedReward":
                    return null;
                case "toString":
                    return "ChainStore";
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
